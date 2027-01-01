package dalili.com.base.application.service;

import dalili.com.base.ambient.session.SessionContext;
import dalili.com.base.domain.escalation.EscalationResponse;
import dalili.com.base.domain.patient.model.Patient;
import dalili.com.base.domain.queue.QueueTicket;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageCalculator;
import dalili.com.base.domain.triage.TriageLevel;
import dalili.com.base.infra.audit.AuditService;
import dalili.com.base.interfaces.security.AuditGuard;
import dalili.com.base.repository.queue.QueueTicketRepository;
import dalili.com.base.repository.triage.TriageAssessmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Service for managing triage assessments.
 *
 * <p>This service handles the complete triage workflow:
 * <ul>
 *   <li>Creating new triage assessments</li>
 *   <li>Recording vital signs and clinical observations</li>
 *   <li>Calculating suggested triage levels</li>
 *   <li>Processing nurse overrides with documentation</li>
 *   <li>Updating queue priorities based on triage results</li>
 *   <li>Performing reassessments for waiting patients</li>
 * </ul>
 * </p>
 *
 * <p>All triage actions are audited for clinical governance and quality review.</p>
 *
 * @see TriageAssessment
 * @see TriageCalculator
 * @see QueueService
 */
@Service
public class TriageService {

    private static final Logger log = LoggerFactory.getLogger(TriageService.class);

    private final TriageAssessmentRepository triageRepository;
    private final QueueTicketRepository queueRepository;
    private final PatientService patientService;
    private final QueueService queueService;
    private final TriageCalculator triageCalculator;
    private final AuditService auditService;
    private final AuditGuard auditGuard;
    private final SessionContext sessionContext;
    private final PolicyEscalationService policyEscalationService;
    private final ApplicationEventPublisher eventPublisher;

    public TriageService(
            TriageAssessmentRepository triageRepository,
            QueueTicketRepository queueRepository,
            PatientService patientService,
            QueueService queueService,
            TriageCalculator triageCalculator,
            AuditService auditService,
            AuditGuard auditGuard,
            SessionContext sessionContext,
            PolicyEscalationService policyEscalationService,
            ApplicationEventPublisher eventPublisher
    ) {
        this.triageRepository = triageRepository;
        this.queueRepository = queueRepository;
        this.patientService = patientService;
        this.queueService = queueService;
        this.triageCalculator = triageCalculator;
        this.auditService = auditService;
        this.auditGuard = auditGuard;
        this.sessionContext = sessionContext;
        this.policyEscalationService = policyEscalationService;
        this.eventPublisher = eventPublisher;
    }

    // ==================== ASSESSMENT CREATION ====================

    @Transactional
    public TriageAssessment beginAssessment(UUID queueTicketId, String chiefComplaint) {
        auditGuard.assertSessionActive();
        log.info("Beginning triage assessment queueTicketId={}", queueTicketId);

        QueueTicket ticket = queueRepository.findById(queueTicketId)
                .orElseThrow(() -> new TriageException("Queue ticket not found"));

        Optional<Patient> patientOpt = Optional.ofNullable(patientService.findById(ticket.getPatientId()));
        if (patientOpt.isEmpty()) {
            throw new TriageException("Patient not found");
        }
        Patient patient = patientOpt.get();

        String staffId = sessionContext.username();
        String staffName = sessionContext.username();

        TriageAssessment assessment = TriageAssessment.create(
                patient.getId(),
                queueTicketId,
                patient.getDateOfBirth(),
                chiefComplaint,
                staffId,
                staffName
        );
        requireManualTriageIfPolicyOutOfDate(assessment);

        assessment = triageRepository.save(assessment);

        auditService.record("TRIAGE_STARTED", patient.getId(),
                String.format("Triage assessment started for ticket %s", ticket.getTicketNumber()));
        log.info("Triage assessment created assessmentId={} patientId={} queueTicketId={}",
                assessment.getId(), assessment.getPatientId(), queueTicketId);

        eventPublisher.publishEvent(
                new SafetyEvents.ComplaintReported(patient.getId(), queueTicketId, chiefComplaint));
        return assessment;
    }

    @Transactional
    public TriageAssessment beginReassessment(UUID queueTicketId) {
        auditGuard.assertSessionActive();
        log.info("Beginning triage reassessment queueTicketId={}", queueTicketId);

        TriageAssessment previous = triageRepository.findTopByQueueTicketIdOrderByAssessedAtDesc(queueTicketId)
                .orElseThrow(() -> new TriageException("No previous assessment found"));

        String staffId = sessionContext.username();
        String staffName = sessionContext.username();

        TriageAssessment reassessment = TriageAssessment.createReassessment(previous, staffId, staffName);
        requireManualTriageIfPolicyOutOfDate(reassessment);
        reassessment = triageRepository.save(reassessment);

        auditService.record("TRIAGE_REASSESSMENT_STARTED", previous.getPatientId(),
                "Reassessment started for waiting patient");
        log.info("Triage reassessment created assessmentId={} patientId={} queueTicketId={}",
                reassessment.getId(), reassessment.getPatientId(), queueTicketId);

        return reassessment;
    }

    // ==================== SUGGESTED LEVEL ====================

    /**
     * Sets the suggested level, or asks for a manual one when the policy is out of date.
     */
    private void applySuggestedTriage(TriageAssessment assessment) {
        TriageLevel suggested = triageCalculator.calculate(assessment);

        if (!policyEscalationService.isAutomatedTriageActive()) {
            applyManualTriage(assessment, suggested);
            return;
        }

        assessment.setSystemTriageLevel(suggested);

        // Policy engine evaluation - may escalate to emergency
        EscalationResponse escalation = policyEscalationService.evaluate(assessment, recordedSex(assessment));
        if (escalation.isEmergency()) {
            assessment.setSystemTriageLevel(TriageLevel.RED);
            auditService.record("TRIAGE_ESCALATED", assessment.getPatientId(),
                    String.format("Policy engine escalated to RED. Incident: %s",
                            escalation.incidentId()));
        }
    }

    /**
     * Notes can raise the suggestion to RED but never lower it. A level the nurse has set
     * is kept, and the safety alert tells staff instead.
     */
    private boolean raiseIfNotesDescribeEmergency(TriageAssessment assessment) {
        if (!policyEscalationService.isAutomatedTriageActive()
                || assessment.getSystemTriageLevel() == TriageLevel.RED) {
            return false;
        }
        EscalationResponse escalation = policyEscalationService.evaluate(assessment, recordedSex(assessment));
        if (!escalation.isEmergency()) {
            return false;
        }
        assessment.setSystemTriageLevel(TriageLevel.RED);
        auditService.record("TRIAGE_ESCALATED", assessment.getPatientId(),
                String.format("Nursing notes raised the suggestion to RED. Incident: %s", escalation.incidentId()));
        return true;
    }

    private static boolean hasText(String text) {
        return text != null && !text.isBlank();
    }

    private Patient.Sex recordedSex(TriageAssessment assessment) {
        Patient patient = patientService.findById(assessment.getPatientId());
        return patient != null ? patient.getSex() : null;
    }

    /**
     * Out-of-date policy: only the calculator's own RED danger signs, such as an
     * unresponsive patient or a ticked stroke box, are still raised. They do not come
     * from the policy. A lower level is never suggested, because it could reassure staff
     * without the policy's checks.
     */
    private void applyManualTriage(TriageAssessment assessment, TriageLevel calculated) {
        String status = policyEscalationService.status().message();
        if (calculated == TriageLevel.RED) {
            assessment.setSystemTriageLevel(TriageLevel.RED);
            auditService.record("TRIAGE_ESCALATED", assessment.getPatientId(),
                    "Built-in danger sign raised RED. " + status);
        } else {
            assessment.requireManualTriage();
            auditService.record("TRIAGE_MANUAL_REQUIRED", assessment.getPatientId(), status);
        }
    }

    /** A new assessment starts at GREEN, which must not be usable as a suggestion. */
    private void requireManualTriageIfPolicyOutOfDate(TriageAssessment assessment) {
        if (!policyEscalationService.isAutomatedTriageActive()) {
            assessment.requireManualTriage();
        }
    }

    public PolicyEscalationService.PolicyStatus getPolicyStatus() {
        return policyEscalationService.status();
    }

    // ==================== VITAL SIGNS RECORDING ====================

    @Transactional
    public TriageAssessment recordVitals(UUID assessmentId, VitalsInput vitals) {
        auditGuard.assertSessionActive();
        log.info("Recording triage vitals assessmentId={}", assessmentId);

        TriageAssessment assessment = triageRepository.findById(assessmentId)
                .orElseThrow(() -> new TriageException("Assessment not found"));

        // Record all vital signs
        if (vitals.temperatureCelsius() != null) {
            assessment.recordTemperature(vitals.temperatureCelsius());
        }
        if (vitals.heartRateBpm() != null) {
            assessment.recordHeartRate(vitals.heartRateBpm());
        }
        if (vitals.bloodPressureSystolic() != null && vitals.bloodPressureDiastolic() != null) {
            assessment.recordBloodPressure(vitals.bloodPressureSystolic(), vitals.bloodPressureDiastolic());
        }
        if (vitals.respiratoryRate() != null) {
            assessment.recordRespiratoryRate(vitals.respiratoryRate());
        }
        if (vitals.oxygenSaturation() != null) {
            assessment.recordOxygenSaturation(vitals.oxygenSaturation());
        }
        if (vitals.weightKg() != null || vitals.heightCm() != null) {
            assessment.recordBodyMeasurements(vitals.weightKg(), vitals.heightCm());
        }
        if (vitals.painScore() != null) {
            assessment.recordPainScore(vitals.painScore());
        }
        if (vitals.bloodGlucoseMmol() != null) {
            assessment.recordBloodGlucose(vitals.bloodGlucoseMmol());
        }
        if (vitals.consciousnessLevel() != null) {
            assessment.recordConsciousnessLevel(vitals.consciousnessLevel());
        }
        if (vitals.supplementalOxygen() != null) {
            assessment.recordSupplementalOxygen(vitals.supplementalOxygen());
        }
        if (vitals.newConfusion() != null) {
            assessment.recordNewConfusion(vitals.newConfusion());
        }

        // Calculate and set system suggested triage
        applySuggestedTriage(assessment);

        assessment = triageRepository.save(assessment);

        auditService.record("TRIAGE_VITALS_RECORDED", assessment.getPatientId(),
                assessment.isManualTriageRequired()
                        ? "Vitals recorded. No automated suggestion. Nurse must set the level."
                        : String.format("Vitals recorded. System suggests: %s", assessment.getSystemTriageLevel()));
        log.info("Triage vitals recorded assessmentId={} patientId={} suggestedLevel={}",
                assessment.getId(), assessment.getPatientId(), assessment.getSystemTriageLevel());

        eventPublisher.publishEvent(new SafetyEvents.TriageLevelChanged(assessment.getId()));
        return assessment;
    }

    @Transactional
    public TriageAssessment recordRedFlags(UUID assessmentId, RedFlagsInput redFlags) {
        auditGuard.assertSessionActive();
        log.info("Recording triage red flags assessmentId={}", assessmentId);

        TriageAssessment assessment = triageRepository.findById(assessmentId)
                .orElseThrow(() -> new TriageException("Assessment not found"));

        assessment.recordRedFlags(
                redFlags.chestPain(),
                redFlags.difficultyBreathing(),
                redFlags.strokeSymptoms(),
                redFlags.severebleeding(),
                redFlags.allergicReaction(),
                redFlags.alteredMentalStatus(),
                redFlags.pregnancyConcern(),
                redFlags.severeAbdominalPain()
        );

        // Recalculate triage with red flags
        applySuggestedTriage(assessment);

        assessment = triageRepository.save(assessment);

        if (assessment.hasRedFlags()) {
            auditService.record("TRIAGE_RED_FLAGS", assessment.getPatientId(),
                    "Red flags identified: " + triageCalculator.generateTriageSummary(assessment));
        }
        log.info("Triage red flags recorded assessmentId={} patientId={} hasRedFlags={} suggestedLevel={}",
                assessment.getId(), assessment.getPatientId(), assessment.hasRedFlags(), assessment.getSystemTriageLevel());

        eventPublisher.publishEvent(new SafetyEvents.TriageLevelChanged(assessment.getId()));
        return assessment;
    }

    @Transactional
    public TriageAssessment recordClinicalObservations(UUID assessmentId, ClinicalObservationsInput observations) {
        auditGuard.assertSessionActive();
        log.info("Recording clinical observations assessmentId={}", assessmentId);

        TriageAssessment assessment = triageRepository.findById(assessmentId)
                .orElseThrow(() -> new TriageException("Assessment not found"));

        if (observations.historyOfPresentIllness() != null) {
            assessment.recordHistoryOfPresentIllness(observations.historyOfPresentIllness());
        }
        if (observations.allergies() != null) {
            assessment.recordAllergies(observations.allergies());
        }
        if (observations.currentMedications() != null) {
            assessment.recordCurrentMedications(observations.currentMedications());
        }
        if (observations.pastMedicalHistory() != null) {
            assessment.recordPastMedicalHistory(observations.pastMedicalHistory());
        }
        if (observations.nursingNotes() != null) {
            assessment.recordNursingNotes(observations.nursingNotes());
        }
        if (observations.emergencyContactName() != null || observations.emergencyContactPhone() != null) {
            assessment.recordEmergencyContact(
                    observations.emergencyContactName(),
                    observations.emergencyContactPhone()
            );
            patientService.updateEmergencyContact(
                    assessment.getPatientId(),
                    observations.emergencyContactName(),
                    observations.emergencyContactPhone()
            );
        }
        if (observations.pregnancyStatus() != null
                || observations.vulnerabilityIndicators() != null
                || observations.vulnerabilityNotes() != null) {
            assessment.recordVulnerabilityProfile(
                    observations.pregnancyStatus(),
                    observations.vulnerabilityIndicators(),
                    observations.vulnerabilityNotes()
            );
        }
        if (observations.pregnancyStatus() != null
                || observations.lastMenstrualPeriodDate() != null
                || observations.remembersLastMenstrualPeriod() != null
                || observations.pregnancyTestStatus() != null
                || observations.fetalHealthCheckRequired()
                || observations.fetalHealthNotes() != null) {
            assessment.recordPregnancyScreening(
                    observations.pregnancyStatus(),
                    observations.lastMenstrualPeriodDate(),
                    observations.remembersLastMenstrualPeriod(),
                    observations.pregnancyTestStatus(),
                    observations.fetalHealthCheckRequired(),
                    observations.fetalHealthNotes()
            );
        }
        if (observations.manualRedFlag() || observations.manualRedFlagReason() != null) {
            assessment.recordManualRedFlag(
                    observations.manualRedFlag(),
                    observations.manualRedFlagReason()
            );
        }

        boolean raised = hasText(observations.nursingNotes()) && raiseIfNotesDescribeEmergency(assessment);

        assessment = triageRepository.save(assessment);

        auditService.record("TRIAGE_OBSERVATIONS_RECORDED", assessment.getPatientId(),
                "Clinical observations recorded");
        log.info("Clinical observations recorded assessmentId={} patientId={}",
                assessment.getId(), assessment.getPatientId());

        if (hasText(observations.nursingNotes())) {
            eventPublisher.publishEvent(new SafetyEvents.NursingNotesRecorded(
                    assessment.getPatientId(), assessment.getQueueTicketId(), observations.nursingNotes()));
        }
        if (raised) {
            eventPublisher.publishEvent(new SafetyEvents.TriageLevelChanged(assessment.getId()));
        }

        return assessment;
    }

    // ==================== TRIAGE FINALIZATION ====================

    @Transactional
    public TriageAssessment acceptSystemTriage(UUID assessmentId) {
        auditGuard.assertSessionActive();
        log.info("Accepting system triage assessmentId={}", assessmentId);

        TriageAssessment assessment = triageRepository.findById(assessmentId)
                .orElseThrow(() -> new TriageException("Assessment not found"));

        if (assessment.isManualTriageRequired()) {
            throw new TriageException("Automated triage is off, so there is no suggestion to accept. "
                    + "Set the triage level manually.");
        }

        assessment.acceptSystemTriage();
        assessment = triageRepository.save(assessment);

        updateQueueAfterTriage(assessment);

        auditService.record("TRIAGE_ACCEPTED", assessment.getPatientId(),
                String.format("System triage accepted: %s", assessment.getFinalTriageLevel()));
        log.info("System triage accepted assessmentId={} patientId={} finalLevel={}",
                assessment.getId(), assessment.getPatientId(), assessment.getFinalTriageLevel());

        return assessment;
    }

    @Transactional
    public TriageAssessment overrideTriage(UUID assessmentId, TriageLevel newLevel, String reason) {
        auditGuard.assertSessionActive();
        log.info("Overriding triage assessmentId={} newLevel={}", assessmentId, newLevel);

        if (reason == null || reason.isBlank()) {
            throw new TriageException("Override reason is required");
        }

        TriageAssessment assessment = triageRepository.findById(assessmentId)
                .orElseThrow(() -> new TriageException("Assessment not found"));

        TriageLevel systemLevel = assessment.getSystemTriageLevel();
        String staffId = sessionContext.username();

        assessment.overrideTriage(newLevel, reason, staffId);
        assessment = triageRepository.save(assessment);

        updateQueueAfterTriage(assessment);

        auditService.record("TRIAGE_OVERRIDDEN", assessment.getPatientId(),
                systemLevel == null
                        ? String.format("Triage level set manually: %s. Reason: %s", newLevel, reason)
                        : String.format("Triage overridden: %s → %s. Reason: %s",
                                systemLevel, newLevel, reason));
        log.info("Triage overridden assessmentId={} patientId={} systemLevel={} finalLevel={}",
                assessment.getId(), assessment.getPatientId(), systemLevel, assessment.getFinalTriageLevel());

        eventPublisher.publishEvent(new SafetyEvents.TriageLevelChanged(assessment.getId()));
        return assessment;
    }

    // ==================== RETRIEVAL ====================

    public Optional<TriageAssessment> findById(UUID assessmentId) {
        return triageRepository.findById(assessmentId);
    }

    public TriageAssessment getAssessmentForTicket(UUID queueTicketId) {
        return triageRepository.findTopByQueueTicketIdOrderByAssessedAtDesc(queueTicketId)
                .orElseThrow(() -> new TriageException("No assessment found for ticket"));
    }

    public Optional<TriageAssessment> findAssessmentForTicket(UUID queueTicketId) {
        return triageRepository.findTopByQueueTicketIdOrderByAssessedAtDesc(queueTicketId);
    }

    public List<TriageAssessment> getAssessmentHistoryForTicket(UUID queueTicketId) {
        return triageRepository.findByQueueTicketIdOrderByAssessedAtDesc(queueTicketId);
    }

    public List<TriageAssessment> getAssessmentHistoryForPatient(UUID patientId) {
        return triageRepository.findByPatientIdOrderByAssessedAtDesc(patientId);
    }

    public String getTriageSummary(UUID assessmentId) {
        TriageAssessment assessment = triageRepository.findById(assessmentId)
                .orElseThrow(() -> new TriageException("Assessment not found"));
        return triageCalculator.generateTriageSummary(assessment);
    }

    // ==================== PRIVATE HELPERS ====================

    private void updateQueueAfterTriage(TriageAssessment assessment) {
        queueService.updateTriageLevel(
                assessment.getQueueTicketId(),
                assessment.getFinalTriageLevel(),
                assessment.getId()
        );
    }

    // ==================== INPUT RECORDS ====================

    public record VitalsInput(
            BigDecimal temperatureCelsius,
            Integer heartRateBpm,
            Integer bloodPressureSystolic,
            Integer bloodPressureDiastolic,
            Integer respiratoryRate,
            Integer oxygenSaturation,
            BigDecimal weightKg,
            BigDecimal heightCm,
            Integer painScore,
            BigDecimal bloodGlucoseMmol,
            TriageAssessment.ConsciousnessLevel consciousnessLevel,
            Boolean supplementalOxygen,
            Boolean newConfusion
    ) {
        public VitalsInput(
                BigDecimal temperatureCelsius, Integer heartRateBpm, Integer bloodPressureSystolic,
                Integer bloodPressureDiastolic, Integer respiratoryRate, Integer oxygenSaturation,
                BigDecimal weightKg, BigDecimal heightCm, Integer painScore, BigDecimal bloodGlucoseMmol,
                TriageAssessment.ConsciousnessLevel consciousnessLevel
        ) {
            this(temperatureCelsius, heartRateBpm, bloodPressureSystolic, bloodPressureDiastolic, respiratoryRate,
                    oxygenSaturation, weightKg, heightCm, painScore, bloodGlucoseMmol, consciousnessLevel, null, null);
        }
    }

    public record RedFlagsInput(
            boolean chestPain,
            boolean difficultyBreathing,
            boolean strokeSymptoms,
            boolean severebleeding,
            boolean allergicReaction,
            boolean alteredMentalStatus,
            boolean pregnancyConcern,
            boolean severeAbdominalPain
    ) {
    }

    public record ClinicalObservationsInput(
            String historyOfPresentIllness,
            String allergies,
            String currentMedications,
            String pastMedicalHistory,
            String nursingNotes,
            String emergencyContactName,
            String emergencyContactPhone,
            TriageAssessment.PregnancyStatus pregnancyStatus,
            java.util.Set<TriageAssessment.VulnerabilityIndicator> vulnerabilityIndicators,
            String vulnerabilityNotes,
            java.time.LocalDate lastMenstrualPeriodDate,
            Boolean remembersLastMenstrualPeriod,
            TriageAssessment.PregnancyTestStatus pregnancyTestStatus,
            boolean fetalHealthCheckRequired,
            String fetalHealthNotes,
            boolean manualRedFlag,
            String manualRedFlagReason
    ) {
    }

    public static class TriageException extends RuntimeException {
        public TriageException(String message) {
            super(message);
        }
    }
}

