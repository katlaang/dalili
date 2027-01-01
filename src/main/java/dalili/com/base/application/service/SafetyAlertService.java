package dalili.com.base.application.service;

import dalili.com.base.ambient.session.SessionContext;
import dalili.com.base.domain.appointment.model.Appointment;
import dalili.com.base.domain.appointment.repository.AppointmentRepository;
import dalili.com.base.domain.encounter.repository.EncounterRepository;
import dalili.com.base.domain.patient.model.Patient;
import dalili.com.base.domain.queue.QueueTicket;
import dalili.com.base.domain.safety.ComplaintMatcher;
import dalili.com.base.domain.safety.News2;
import dalili.com.base.domain.safety.SafetyAlert;
import dalili.com.base.domain.safety.SafetyAlert.AlertStatus;
import dalili.com.base.domain.safety.SafetyAlert.AlertType;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageLevel;
import dalili.com.base.infra.audit.AuditService;
import dalili.com.base.interfaces.security.AuditGuard;
import dalili.com.base.repository.queue.QueueTicketRepository;
import dalili.com.base.repository.safety.SafetyAlertRepository;
import dalili.com.base.repository.triage.TriageAssessmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Raises alerts that staff may have missed: emergency words, the same problem coming back,
 * and a problem that is getting worse. It only alerts. It never changes a triage level.
 */
@Service
public class SafetyAlertService {

    /** Both periods need a clinician's approval. */
    static final Duration REPEAT_WINDOW = Duration.ofHours(72);
    static final Duration WORSENING_WINDOW = Duration.ofDays(30);

    private static final Logger log = LoggerFactory.getLogger(SafetyAlertService.class);

    private final SafetyAlertRepository alertRepository;
    private final TriageAssessmentRepository triageRepository;
    private final QueueTicketRepository queueRepository;
    private final AppointmentRepository appointmentRepository;
    private final EncounterRepository encounterRepository;
    private final PatientService patientService;
    private final PolicyEscalationService policyEscalationService;
    private final AuditService auditService;
    private final AuditGuard auditGuard;
    private final SessionContext sessionContext;

    public SafetyAlertService(
            SafetyAlertRepository alertRepository,
            TriageAssessmentRepository triageRepository,
            QueueTicketRepository queueRepository,
            AppointmentRepository appointmentRepository,
            EncounterRepository encounterRepository,
            PatientService patientService,
            PolicyEscalationService policyEscalationService,
            AuditService auditService,
            AuditGuard auditGuard,
            SessionContext sessionContext
    ) {
        this.alertRepository = alertRepository;
        this.triageRepository = triageRepository;
        this.queueRepository = queueRepository;
        this.appointmentRepository = appointmentRepository;
        this.encounterRepository = encounterRepository;
        this.patientService = patientService;
        this.policyEscalationService = policyEscalationService;
        this.auditService = auditService;
        this.auditGuard = auditGuard;
        this.sessionContext = sessionContext;
    }

    // ==================== CHECKS ====================

    /** An urgent reason should not wait for the appointment date. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void checkBooking(SafetyEvents.AppointmentBooked event) {
        if (isBlank(event.reason())) return;
        checkEmergencyWords(event.patientId(), null, event.appointmentId(), event.reason());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void checkComplaint(SafetyEvents.ComplaintReported event) {
        QueueTicket ticket = queueRepository.findById(event.queueTicketId()).orElse(null);
        Appointment appointment = appointmentFor(ticket);
        UUID appointmentId = appointment != null ? appointment.getId() : null;

        String complaint = event.complaint();
        if (isBlank(complaint) && appointment != null) {
            complaint = appointment.getReason();
        }
        if (isBlank(complaint)) return;

        checkEmergencyWords(event.patientId(), event.queueTicketId(), appointmentId, complaint);

        // Coming back for the same problem is expected at a planned follow-up.
        if (appointment == null || !appointment.isPlannedFollowUp()) {
            checkRepeat(event, appointmentId, complaint);
        }
    }

    /** Tells other staff, even when the nurse has already set a lower level. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void checkNursingNotes(SafetyEvents.NursingNotesRecorded event) {
        if (event.queueTicketId() == null || isBlank(event.notes())) return;
        checkEmergencyWords(event.patientId(), event.queueTicketId(), null, event.notes());
    }

    /** Also runs for planned follow-ups, where getting worse is what matters. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void checkForWorsening(SafetyEvents.TriageLevelChanged event) {
        TriageAssessment current = triageRepository.findById(event.assessmentId()).orElse(null);
        if (current == null || current.getFinalTriageLevel() == null) return;

        Instant oldest = Instant.now().minus(WORSENING_WINDOW);
        triageRepository.findByPatientIdOrderByAssessedAtDesc(current.getPatientId()).stream()
                .filter(a -> !Objects.equals(a.getQueueTicketId(), current.getQueueTicketId()))
                .filter(a -> a.getAssessedAt().isAfter(oldest) && a.getFinalTriageLevel() != null)
                .filter(a -> ComplaintMatcher.isSameProblem(a.getChiefComplaint(), current.getChiefComplaint()))
                .findFirst()
                .filter(last -> current.getFinalTriageLevel().getPriority() < last.getFinalTriageLevel().getPriority())
                .ifPresent(last -> raiseOnce(AlertType.WORSE_THAN_LAST_VISIT, current.getPatientId(),
                        current.getQueueTicketId(), null,
                        "Now " + current.getFinalTriageLevel() + ", was " + last.getFinalTriageLevel()
                                + " on " + last.getAssessedAt() + " for \"" + last.getChiefComplaint() + "\"",
                        current.getChiefComplaint()));
    }

    /** Does not use the triage policy, so it also works when the policy is out of date. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void checkEarlyWarningScore(SafetyEvents.TriageLevelChanged event) {
        TriageAssessment current = triageRepository.findById(event.assessmentId()).orElse(null);
        if (current == null || current.getQueueTicketId() == null) return;
        News2 news2 = News2.of(current);
        if (!news2.needsReview()) return;

        // A patient who moves to a more urgent band gets a new alert, even if the first was closed.
        boolean alreadyRaised = alertRepository.findByQueueTicketIdOrderByCreatedAtDesc(current.getQueueTicketId())
                .stream().filter(a -> a.getType() == AlertType.EARLY_WARNING_SCORE)
                .anyMatch(a -> Arrays.stream(News2.Band.values())
                        .filter(band -> band.compareTo(news2.band()) >= 0)
                        .anyMatch(band -> a.getFinding().startsWith(band.alertPrefix())));
        if (!alreadyRaised) {
            raise(AlertType.EARLY_WARNING_SCORE, current.getPatientId(), current.getQueueTicketId(), null,
                    news2.describe(), current.getChiefComplaint());
        }
    }

    private void checkEmergencyWords(UUID patientId, UUID ticketId, UUID appointmentId, String text) {
        if (!policyEscalationService.isAutomatedTriageActive()) {
            log.warn("Emergency word check is off because the triage policy is out of date");
            return;
        }
        Patient patient = patientService.findById(patientId);
        List<String> reasons = policyEscalationService.findEmergencySigns(
                text, patient.getDateOfBirth(), patient.getSex());
        if (!reasons.isEmpty()) {
            raiseOnce(AlertType.EMERGENCY_SIGN, patientId, ticketId, appointmentId,
                    String.join("; ", reasons), text);
        }
    }

    private void checkRepeat(SafetyEvents.ComplaintReported event, UUID appointmentId, String complaint) {
        Instant oldest = Instant.now().minus(REPEAT_WINDOW);
        List<Earlier> earlier = new ArrayList<>();

        for (TriageAssessment a : triageRepository.findByPatientIdOrderByAssessedAtDesc(event.patientId())) {
            earlier.add(new Earlier(a.getQueueTicketId(), a.getAssessedAt(), a.getChiefComplaint()));
        }
        LocalDate today = LocalDate.now();
        for (QueueTicket t : queueRepository.findByPatientIdAndQueueDateBetweenOrderByQueueDateDesc(
                event.patientId(), today.minusDays(4), today)) {
            earlier.add(new Earlier(t.getId(), t.getCreatedAt(), t.getInitialComplaint()));
        }
        encounterRepository.findByPatientIdOrderByStartedAtDesc(event.patientId()).forEach(e ->
                earlier.add(new Earlier(e.getQueueTicketId(), e.getStartedAt(), e.getChiefComplaint())));

        earlier.stream()
                .filter(v -> !event.queueTicketId().equals(v.ticketId()))
                .filter(v -> v.at() != null && v.at().isAfter(oldest))
                .filter(v -> ComplaintMatcher.isSameProblem(v.complaint(), complaint))
                .max(Comparator.comparing(Earlier::at))
                .ifPresent(v -> raiseOnce(AlertType.REPEAT_COMPLAINT, event.patientId(), event.queueTicketId(),
                        appointmentId, "Same problem reported on " + v.at() + ": \"" + v.complaint() + "\"", complaint));
    }

    private record Earlier(UUID ticketId, Instant at, String complaint) {
    }

    /** One alert per finding and visit, so acknowledging it at check-in does not bring it back at triage. */
    private void raiseOnce(
            AlertType type, UUID patientId, UUID ticketId, UUID appointmentId, String finding, String reportedText
    ) {
        List<SafetyAlert> existing = ticketId != null
                ? alertRepository.findByQueueTicketIdOrderByCreatedAtDesc(ticketId)
                : alertRepository.findByAppointmentIdOrderByCreatedAtDesc(appointmentId);
        boolean alreadyRaised = existing.stream().anyMatch(a -> a.getType() == type
                && (type != AlertType.EMERGENCY_SIGN || a.getFinding().equals(SafetyAlert.limit(finding))));
        if (alreadyRaised) return;
        raise(type, patientId, ticketId, appointmentId, finding, reportedText);
    }

    private void raise(
            AlertType type, UUID patientId, UUID ticketId, UUID appointmentId, String finding, String reportedText
    ) {
        alertRepository.save(SafetyAlert.raise(type, patientId, ticketId, appointmentId, finding, reportedText));
        // No clinical detail in the audit text. It stays on the alert.
        auditService.record("SAFETY_ALERT_RAISED", patientId,
                "type=" + type + ", ticket=" + ticketId + ", appointment=" + appointmentId);
    }

    // ==================== STAFF VIEWS ====================

    @Transactional(readOnly = true)
    public List<SafetyAlert> getOpenAlerts() {
        auditGuard.assertSessionActive();
        return alertRepository.findTop200ByStatusOrderByCreatedAtDesc(AlertStatus.OPEN);
    }

    /** True when an unacknowledged emergency sign is linked to the appointment or its ticket. */
    @Transactional(readOnly = true)
    public boolean needsNurseNow(UUID appointmentId, UUID ticketId) {
        List<SafetyAlert> alerts = new ArrayList<>(alertRepository.findByAppointmentIdOrderByCreatedAtDesc(appointmentId));
        if (ticketId != null) alerts.addAll(alertRepository.findByQueueTicketIdOrderByCreatedAtDesc(ticketId));
        return alerts.stream().anyMatch(a ->
                a.getType() == AlertType.EMERGENCY_SIGN && a.getStatus() == AlertStatus.OPEN);
    }

    @Transactional
    public TicketSafetyView getTicketView(UUID ticketId) {
        auditGuard.assertSessionActive();
        QueueTicket ticket = queueRepository.findById(ticketId)
                .orElseThrow(() -> new SafetyAlertException("Queue ticket not found"));

        List<SafetyAlert> alerts = new ArrayList<>(alertRepository.findByQueueTicketIdOrderByCreatedAtDesc(ticketId));
        if (ticket.getAppointmentId() != null) {
            alertRepository.findByAppointmentIdOrderByCreatedAtDesc(ticket.getAppointmentId()).stream()
                    .filter(a -> a.getQueueTicketId() == null)
                    .forEach(alerts::add);
        }

        Instant oldest = Instant.now().minus(WORSENING_WINDOW);
        List<EarlierVisit> visits = triageRepository.findByPatientIdOrderByAssessedAtDesc(ticket.getPatientId()).stream()
                .filter(a -> !ticketId.equals(a.getQueueTicketId()) && a.getAssessedAt().isAfter(oldest))
                .limit(10)
                .map(EarlierVisit::from)
                .toList();

        auditService.record("SAFETY_ALERTS_VIEWED", ticket.getPatientId(), "ticket=" + ticketId);
        News2 news2 = triageRepository.findTopByQueueTicketIdOrderByAssessedAtDesc(ticketId)
                .map(News2::of).orElse(null);
        return new TicketSafetyView(alerts, visits, policyEscalationService.isAutomatedTriageActive(), news2);
    }

    @Transactional
    public SafetyAlert acknowledge(UUID alertId, String note) {
        auditGuard.assertSessionActive();
        SafetyAlert alert = alertRepository.findById(alertId)
                .orElseThrow(() -> new SafetyAlertException("Alert not found"));
        try {
            alert.acknowledge(sessionContext.username(), note);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new SafetyAlertException(e.getMessage());
        }
        auditService.record("SAFETY_ALERT_ACKNOWLEDGED", alert.getPatientId(),
                "alert=" + alertId + ", type=" + alert.getType());
        return alertRepository.save(alert);
    }

    private Appointment appointmentFor(QueueTicket ticket) {
        return Optional.ofNullable(ticket).map(QueueTicket::getAppointmentId)
                .flatMap(appointmentRepository::findById).orElse(null);
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    /**
     * @param emergencyCheckActive false when the policy is out of date. No alert then does
     *                             not mean that no emergency sign was reported.
     * @param news2                null before triage starts
     */
    public record TicketSafetyView(
            List<SafetyAlert> alerts, List<EarlierVisit> earlierVisits, boolean emergencyCheckActive, News2 news2) {
    }

    public record EarlierVisit(
            Instant at, String complaint, TriageLevel level, BigDecimal temperatureCelsius, Integer heartRateBpm,
            Integer bloodPressureSystolic, Integer bloodPressureDiastolic, Integer respiratoryRate,
            Integer oxygenSaturation
    ) {
        static EarlierVisit from(TriageAssessment a) {
            return new EarlierVisit(a.getAssessedAt(), a.getChiefComplaint(), a.getFinalTriageLevel(),
                    a.getTemperatureCelsius(), a.getHeartRateBpm(), a.getBloodPressureSystolic(),
                    a.getBloodPressureDiastolic(), a.getRespiratoryRate(), a.getOxygenSaturation());
        }
    }

    public static class SafetyAlertException extends RuntimeException {
        public SafetyAlertException(String message) {
            super(message);
        }
    }
}
