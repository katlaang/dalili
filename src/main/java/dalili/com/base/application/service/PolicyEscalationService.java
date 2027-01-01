package dalili.com.base.application.service;

import dalili.com.base.domain.escalation.EscalationOrchestrator;
import dalili.com.base.domain.escalation.EscalationResponse;
import dalili.com.base.domain.patient.model.Patient;
import dalili.com.base.domain.policy.PolicyLoader;
import dalili.com.base.domain.policy.PolicyPackage;
import dalili.com.base.domain.policy.TriageRuleEngine;
import dalili.com.base.domain.policy.VitalSigns;
import dalili.com.base.domain.triage.TriageAssessment;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Service that bridges TriageAssessment to the policy evaluation engine.
 * <p>
 * Loads policy from YAML and provides evaluate() method for TriageService.
 * Uses existing TriageRuleEngine and EscalationOrchestrator.
 * <p>
 * A policy that is out of date never stops the application. It switches automated
 * suggestions off and leaves the level to a nurse. Emergency words still alert staff.
 */
@Service
public class PolicyEscalationService {

    private static final Logger log = LoggerFactory.getLogger(PolicyEscalationService.class);

    private static final String CLASSPATH_POLICY = "policies/kenya-triage-policy-2026.02.yaml";
    private static final String LOCAL_OVERRIDE = "data/policies/kenya-triage-policy-current.yaml";
    private static final int EXPIRY_WARNING_DAYS = 60;

    private final Clock clock;

    private PolicyPackage policy;
    private EscalationOrchestrator orchestrator;
    /** Used only to alert staff, so it keeps working when the policy is out of date. */
    private EscalationOrchestrator alertOrchestrator;

    public PolicyEscalationService() {
        this(Clock.systemDefaultZone());
    }

    /** For tests that need to move the date. */
    PolicyEscalationService(Clock clock) {
        this.clock = clock;
    }

    @PostConstruct
    public void init() {
        loadPolicy();
    }

    private void loadPolicy() {
        PolicyPackage policy = null;
        PolicyLoader loader = new PolicyLoader();

        // Try local override first (facility-specific)
        Path localPath = Path.of(LOCAL_OVERRIDE);
        if (Files.exists(localPath)) {
            try (InputStream is = Files.newInputStream(localPath)) {
                policy = loader.loadFromInputStream(is);
                log.info("Loaded local policy override: {}", policy.version());
            } catch (Exception e) {
                log.warn("Failed to load local policy: {}", e.getMessage());
            }
        }

        // Fall back to classpath
        if (policy == null) {
            try (InputStream is = getClass().getClassLoader().getResourceAsStream(CLASSPATH_POLICY)) {
                if (is != null) {
                    policy = loader.loadFromInputStream(is);
                    log.info("Loaded classpath policy: {}", policy.version());
                } else {
                    throw new IllegalStateException("Policy not found: " + CLASSPATH_POLICY);
                }
            } catch (Exception e) {
                throw new IllegalStateException("Failed to load policy", e);
            }
        }

        synchronized (this) {
            this.policy = policy;
            this.orchestrator = null;
            this.alertOrchestrator = new EscalationOrchestrator(TriageRuleEngine.forAlertsOnly(policy));
        }

        PolicyStatus status = status();
        if (status.automatedTriageActive()) {
            log.info("Policy engine ready: {}", status.policyVersion());
        } else {
            log.error("TRIAGE POLICY NOT IN DATE: {}", status.message());
        }
    }

    /**
     * Whether the loaded policy is in date. When false, no automated suggestion may be
     * made and a nurse sets the level. Checked on every call, so an application that is
     * already running also stops using a policy on the day after it expires.
     */
    public synchronized boolean isAutomatedTriageActive() {
        return policy != null && policy.isActiveOn(LocalDate.now(clock));
    }

    public synchronized PolicyStatus status() {
        if (policy == null) {
            throw new IllegalStateException("Triage policy has not been loaded");
        }
        LocalDate today = LocalDate.now(clock);
        boolean active = policy.isActiveOn(today);
        Long daysLeft = policy.expiresDate() == null
                ? null : ChronoUnit.DAYS.between(today, policy.expiresDate());

        String message;
        if (!active) {
            String reason = today.isBefore(policy.effectiveDate())
                    ? "is not valid until " + policy.effectiveDate()
                    : "expired after " + policy.expiresDate();
            message = "Automated triage is off. Policy " + policy.version() + " " + reason
                    + ". A nurse must set every triage level. Emergency alerts stay on.";
        } else if (daysLeft != null && daysLeft <= EXPIRY_WARNING_DAYS) {
            message = "Triage policy " + policy.version() + " is valid until " + policy.expiresDate()
                    + " (" + daysLeft + " days left). Arrange a clinical review.";
        } else {
            message = "Triage policy " + policy.version() + " is in date.";
        }
        return new PolicyStatus(policy.version(), policy.effectiveDate(), policy.expiresDate(),
                daysLeft, active, message);
    }

    /** Validity of the loaded policy, for staff screens and monitoring. */
    public record PolicyStatus(
            String policyVersion,
            LocalDate effectiveDate,
            LocalDate expiresDate,
            Long daysUntilExpiry,
            boolean automatedTriageActive,
            String message
    ) {
        public boolean expiringSoon() {
            return automatedTriageActive && daysUntilExpiry != null
                    && daysUntilExpiry <= EXPIRY_WARNING_DAYS;
        }
    }

    /**
     * Evaluate a TriageAssessment and return escalation response.
     *
     * @param sex the patient's recorded sex, or null if it is not known
     * @throws IllegalStateException if the policy is not in date. Callers check
     *                               {@link #isAutomatedTriageActive()} first.
     */
    public EscalationResponse evaluate(TriageAssessment assessment, Patient.Sex sex) {
        return orchestratorInDate().evaluate(buildTriageInput(assessment, sex));
    }

    /**
     * The policy rules that make this text an emergency, or an empty list if there are none.
     * Used to alert staff at booking, check-in and in nursing notes. It never sets a level,
     * so it also runs when the policy is out of date.
     */
    public List<String> findEmergencySigns(String text, LocalDate dateOfBirth, Patient.Sex sex) {
        int ageYears = dateOfBirth != null
                ? java.time.Period.between(dateOfBirth, LocalDate.now(clock)).getYears() : 30;
        EscalationResponse response = alertOrchestrator().evaluate(TriageRuleEngine.TriageInput.builder()
                .ageYears(ageYears)
                .sex(policySex(sex))
                .chiefComplaint(text)
                .symptoms(List.of(text))
                .build());
        return response.isEmergency() ? response.reasons() : List.of();
    }

    private synchronized EscalationOrchestrator alertOrchestrator() {
        if (alertOrchestrator == null) {
            throw new IllegalStateException("Triage policy has not been loaded");
        }
        return alertOrchestrator;
    }

    private synchronized EscalationOrchestrator orchestratorInDate() {
        if (!isAutomatedTriageActive()) {
            throw new IllegalStateException("Triage policy is not in date");
        }
        if (orchestrator == null) {
            orchestrator = new EscalationOrchestrator(new TriageRuleEngine(policy));
        }
        return orchestrator;
    }

    private TriageRuleEngine.TriageInput buildTriageInput(TriageAssessment assessment, Patient.Sex sex) {
        TriageRuleEngine.TriageInput.Builder builder = TriageRuleEngine.TriageInput.builder()
                .ageYears(calculateAge(assessment))
                .sex(policySex(sex))
                .chiefComplaint(assessment.getChiefComplaint())
                .nurseNotes(assessment.getNursingNotes());

        if (hasVitals(assessment)) {
            builder.vitals(buildVitalSigns(assessment));
        }

        List<String> symptoms = extractSymptoms(assessment);
        if (!symptoms.isEmpty()) {
            builder.symptoms(symptoms);
        }

        return builder.build();
    }

    /** The policy knows only "M" and "F". Anything else is passed as not known. */
    private String policySex(Patient.Sex sex) {
        if (sex == null) return null;
        return switch (sex) {
            case MALE -> "M";
            case FEMALE -> "F";
            case OTHER, UNKNOWN -> null;
        };
    }

    private VitalSigns buildVitalSigns(TriageAssessment assessment) {
        return VitalSigns.builder()
                .systolicBp(assessment.getBloodPressureSystolic())
                .diastolicBp(assessment.getBloodPressureDiastolic())
                .oxygenSaturation(assessment.getOxygenSaturation())
                .heartRate(assessment.getHeartRateBpm())
                .temperature(
                        assessment.getTemperatureCelsius() != null
                                ? assessment.getTemperatureCelsius().doubleValue()
                                : null
                )
                .respiratoryRate(assessment.getRespiratoryRate())
                .gcs(avpuToGcs(assessment.getConsciousnessLevel()))
                .build();
    }

    private boolean hasVitals(TriageAssessment assessment) {
        return assessment.getBloodPressureSystolic() != null ||
                assessment.getHeartRateBpm() != null ||
                assessment.getRespiratoryRate() != null ||
                assessment.getTemperatureCelsius() != null ||
                assessment.getOxygenSaturation() != null;
    }

    private List<String> extractSymptoms(TriageAssessment assessment) {
        List<String> symptoms = new ArrayList<>();
        if (assessment.isChestPain()) symptoms.add("chest pain");
        if (assessment.isDifficultyBreathing()) symptoms.add("difficulty breathing");
        if (assessment.isStrokeSymptoms()) symptoms.add("stroke symptoms");
        if (assessment.isSeverebleeding()) symptoms.add("severe bleeding");
        if (assessment.isAllergicReaction()) symptoms.add("allergic reaction");
        if (assessment.isAlteredMentalStatus()) symptoms.add("altered mental status");
        if (assessment.isPregnancyConcern()) symptoms.add("pregnancy concern");
        if (assessment.isSevereAbdominalPain()) symptoms.add("severe abdominal pain");

        if (assessment.getChiefComplaint() != null && !assessment.getChiefComplaint().isBlank()) {
            symptoms.add(assessment.getChiefComplaint());
        }
        return symptoms;
    }

    private int calculateAge(TriageAssessment assessment) {
        if (assessment.getPatientDateOfBirth() != null) {
            return java.time.Period.between(
                    assessment.getPatientDateOfBirth(),
                    java.time.LocalDate.now()
            ).getYears();
        }
        if (assessment.getPatientAgeYears() > 0) {
            return assessment.getPatientAgeYears();
        }
        log.warn("Patient age unknown, defaulting to adult");
        return 30;
    }

    /**
     * AVPU to GCS mapping:
     * ALERT=15, VERBAL=13, PAIN=9, UNRESPONSIVE=3
     */
    private Integer avpuToGcs(TriageAssessment.ConsciousnessLevel level) {
        if (level == null) return null;
        return switch (level) {
            case ALERT -> 15;
            case VOICE -> 13;
            case PAIN -> 9;
            case UNRESPONSIVE -> 3;
        };
    }

    public void reloadPolicy() {
        log.info("Reloading policy...");
        loadPolicy();
    }

    public boolean isReady() {
        return isAutomatedTriageActive();
    }
}
