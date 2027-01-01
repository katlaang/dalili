package dalili.com.base.application.service;

import dalili.com.base.domain.patient.model.Patient.Sex;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageAssessment.ConsciousnessLevel;
import dalili.com.base.domain.triage.TriageLevel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static dalili.com.base.application.service.TriageServiceFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards for the emergency override: it must not fire on ordinary patients, and
 * sex-specific rules must run unless a different sex is recorded.
 */
@Tag("clinical-safety")
class EmergencyOverrideTest {

    private static final String PRE_ECLAMPSIA = "pregnant, headache and visual changes";

    /** Age in months, heart rate, systolic, diastolic, respiratory rate. Typical resting values. */
    private static final int[][] HEALTHY = {
            {0, 145, 70, 40, 45}, {9, 130, 85, 50, 35}, {18, 120, 90, 55, 30},
            {48, 105, 95, 60, 24}, {84, 95, 100, 65, 22}, {144, 85, 108, 68, 18},
            {360, 75, 120, 78, 16}, {900, 72, 132, 78, 17}};

    @Test
    void ordinaryVitalsAreNeverRedAtAnyAge() {
        for (int[] h : HEALTHY) {
            try (TriageServiceFixture f = new TriageServiceFixture()) {
                TriageAssessment a = f.begin(h[0], Sex.FEMALE, "check up");
                f.service.recordVitals(a.getId(), new TriageService.VitalsInput(
                        new BigDecimal("36.8"), h[1], h[2], h[3], h[4], 98,
                        null, null, null, null, ConsciousnessLevel.ALERT));
                assertNotEquals(TriageLevel.RED, a.getSystemTriageLevel(), "age in months: " + h[0]);
            }
        }
    }

    @Test
    void valuesExactlyOnAnEmergencyCutoffAreNotOverridden() {
        assertNotEquals(TriageLevel.RED, level(Sex.MALE, "feels unwell", heartRate(130)), "heart rate 130");
        assertEquals(TriageLevel.RED, level(Sex.MALE, "feels unwell", heartRate(131)));
    }

    @Test
    void sexSpecificRuleRunsWhenSexIsNotKnown() {
        assertEquals(TriageLevel.RED, level(Sex.FEMALE, PRE_ECLAMPSIA, heartRate(90)));
        assertEquals(TriageLevel.RED, level(Sex.UNKNOWN, PRE_ECLAMPSIA, heartRate(90)));
        assertEquals(TriageLevel.RED, level(Sex.OTHER, PRE_ECLAMPSIA, heartRate(90)));
    }

    /** Current policy behaviour. A clinician should confirm it, since records can be wrong. */
    @Test
    void sexSpecificRuleIsSkippedWhenAnotherSexIsRecorded() {
        assertNotEquals(TriageLevel.RED, level(Sex.MALE, PRE_ECLAMPSIA, heartRate(90)), "recorded male");
    }

    private static TriageLevel level(Sex sex, String complaint, TriageService.VitalsInput vitals) {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(336, sex, complaint);
            return f.service.recordVitals(a.getId(), vitals).getSystemTriageLevel();
        }
    }
}
