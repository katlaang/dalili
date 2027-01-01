package dalili.com.base.application.service;

import dalili.com.base.ambient.session.SessionContext;
import dalili.com.base.domain.patient.model.Patient.Sex;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageAssessment.ConsciousnessLevel;
import dalili.com.base.domain.triage.TriageLevel;
import dalili.com.base.infra.audit.AuditService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static dalili.com.base.application.service.TriageServiceFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * An expired triage policy must not stop the application, must not be used for
 * suggestions, and must leave manual triage and urgent escalation working.
 */
@Tag("clinical-safety")
class PolicyExpiryTest {

    private static final LocalDate TODAY = LocalDate.now();

    // ---- Startup and dates ----

    @Test
    void policyIsValidThroughItsExpiryDate() {
        PolicyEscalationService policy = policyExpiring(TODAY);

        assertTrue(policy.isAutomatedTriageActive());
        assertEquals(0L, policy.status().daysUntilExpiry());
    }

    @Test
    void expiredPolicyDoesNotStopStartup() {
        PolicyEscalationService policy = policyExpiring(TODAY.minusDays(1));

        assertFalse(policy.isAutomatedTriageActive());
        assertTrue(policy.status().message().contains("Automated triage is off"));
    }

    @Test
    void runningApplicationStopsUsingThePolicyAfterItExpires() {
        MovableClock clock = new MovableClock();
        PolicyEscalationService policy = loadPolicy(TODAY.plusDays(5), clock);
        try (TriageServiceFixture f = new TriageServiceFixture(policy)) {
            TriageAssessment before = f.begin(360, Sex.MALE, "feels unwell");
            f.service.recordVitals(before.getId(), heartRate(75));
            assertEquals(TriageLevel.BLUE, before.getSystemTriageLevel());

            clock.days = 6;
            TriageAssessment after = f.begin(360, Sex.MALE, "feels unwell");
            f.service.recordVitals(after.getId(), heartRate(75));
            assertTrue(after.isManualTriageRequired());
        }
    }

    @Test
    void expiredPolicyIsNeverEvaluated() {
        PolicyEscalationService policy = policyExpiring(TODAY.minusDays(1));

        assertThrows(IllegalStateException.class, () -> policy.evaluate(null, null));
    }

    /** Levels need a policy that is in date. Calling a nurse does not. */
    @Test
    void emergencyWordsAreStillFoundAfterThePolicyExpires() {
        PolicyEscalationService policy = policyExpiring(TODAY.minusDays(1));

        assertFalse(policy.findEmergencySigns("crushing chest pain", TODAY.minusYears(40), Sex.MALE).isEmpty());
        assertTrue(policy.findEmergencySigns("routine refill", TODAY.minusYears(40), Sex.MALE).isEmpty());
        assertTrue(policy.findEmergencySigns("denies difficulty breathing", TODAY.minusYears(40), Sex.MALE).isEmpty());
    }

    // ---- Manual triage ----

    @Test
    void noLevelIsSuggestedOrShownUntilTheNurseChooses() {
        try (TriageServiceFixture f = expired()) {
            TriageAssessment a = f.begin(24, Sex.FEMALE, "feels unwell");
            f.service.recordVitals(a.getId(), heartRate(185));

            assertNull(a.getSystemTriageLevel());
            assertNull(a.getFinalTriageLevel());
            assertNull(f.levelSentToQueue);
            assertEquals(185, a.getHeartRateBpm());
            assertTrue(f.auditEvents.contains("TRIAGE_MANUAL_REQUIRED"));
        }
    }

    @Test
    void theDefaultLevelCannotBeAccepted() {
        try (TriageServiceFixture f = expired()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "feels unwell");
            assertThrows(TriageService.TriageException.class, () -> f.service.acceptSystemTriage(a.getId()));

            f.service.recordVitals(a.getId(), heartRate(75));
            assertThrows(TriageService.TriageException.class, () -> f.service.acceptSystemTriage(a.getId()));
            assertNull(f.levelSentToQueue);
        }
    }

    @Test
    void reassessmentAlsoNeedsAManualLevel() {
        TriageAssessment previous = TriageAssessment.create(UUID.randomUUID(), UUID.randomUUID(),
                TODAY.minusYears(30), "feels unwell", "test", "test");
        TriageAssessment next = TriageAssessment.createReassessment(previous, "test", "test");
        next.requireManualTriage();

        assertNull(next.getSystemTriageLevel());
        assertThrows(IllegalStateException.class, next::acceptSystemTriage);
    }

    @Test
    void nurseLevelReachesTheQueueAndSurvivesNewVitals() {
        try (TriageServiceFixture f = expired()) {
            TriageAssessment a = f.begin(24, Sex.FEMALE, "feels unwell");
            f.service.recordVitals(a.getId(), heartRate(185));
            f.service.overrideTriage(a.getId(), TriageLevel.RED, "Heart rate 185 at age 2");
            f.service.recordVitals(a.getId(), heartRate(180));

            assertEquals(TriageLevel.RED, f.levelSentToQueue);
            assertEquals(TriageLevel.RED, a.getFinalTriageLevel());
            assertTrue(f.auditEvents.contains("TRIAGE_OVERRIDDEN"));
        }
    }

    // ---- Danger signs that do not come from the policy ----

    @Test
    void unresponsivePatientIsStillRed() {
        try (TriageServiceFixture f = expired()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "found collapsed");
            f.service.recordVitals(a.getId(), consciousness(ConsciousnessLevel.UNRESPONSIVE));
            assertEquals(TriageLevel.RED, a.getSystemTriageLevel());

            f.service.acceptSystemTriage(a.getId());
            assertEquals(TriageLevel.RED, f.levelSentToQueue);
        }
    }

    @Test
    void strokeCheckboxIsStillRed() {
        try (TriageServiceFixture f = expired()) {
            TriageAssessment a = f.begin(720, Sex.FEMALE, "feels unwell");
            f.service.recordRedFlags(a.getId(),
                    new TriageService.RedFlagsInput(false, false, true, false, false, false, false, false));

            assertEquals(TriageLevel.RED, a.getSystemTriageLevel());
            assertTrue(f.auditEvents.contains("TRIAGE_ESCALATED"));
        }
    }

    // ---- Warnings ----

    @Test
    void warningStartsSixtyDaysBeforeExpiry() {
        assertFalse(policyExpiring(TODAY.plusDays(61)).status().expiringSoon());
        assertTrue(policyExpiring(TODAY.plusDays(60)).status().expiringSoon());
        assertFalse(policyExpiring(TODAY.minusDays(1)).status().expiringSoon());
    }

    @Test
    void monitorAuditsOnlyWhenAutomatedTriageIsOff() {
        assertEquals(List.of(), auditedByMonitor(policyExpiring(TODAY.plusDays(5))));
        assertEquals(List.of("TRIAGE_AUTOMATION_OFF by SYSTEM"),
                auditedByMonitor(policyExpiring(TODAY.minusDays(1))));
    }

    // ---- Helpers ----

    private static List<String> auditedByMonitor(PolicyEscalationService policy) {
        List<String> events = new ArrayList<>();
        SessionContext session = new SessionContext();
        AuditService audit = new AuditService(null, null, session) {
            @Override
            public void record(String eventType, UUID patientId, String details) {
                events.add(eventType + " by " + session.username());
            }
        };
        new PolicyExpiryMonitor(policy, audit, session).checkPolicy();
        assertFalse(session.isActive());
        return events;
    }

    private static PolicyEscalationService policyExpiring(LocalDate date) {
        return loadPolicy(date, Clock.systemDefaultZone());
    }

    private static TriageServiceFixture expired() {
        return new TriageServiceFixture(policyExpiring(TODAY.minusDays(1)));
    }

    private static final class MovableClock extends Clock {
        private long days;

        @Override
        public ZoneId getZone() {
            return ZoneId.systemDefault();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.now().plusSeconds(days * 86_400);
        }
    }
}
