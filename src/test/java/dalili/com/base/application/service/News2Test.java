package dalili.com.base.application.service;

import dalili.com.base.domain.patient.model.Patient.Sex;
import dalili.com.base.domain.safety.News2;
import dalili.com.base.domain.safety.News2.Band;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageAssessment.ConsciousnessLevel;
import dalili.com.base.domain.triage.TriageAssessment.PregnancyStatus;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

/** Expected points are copied from Chart 1 of the Royal College of Physicians' 2017 NEWS2 report. */
@Tag("clinical-safety")
class News2Test {

    /** Both edges of every range: value, points. */
    private static final int[][] RESPIRATORY_RATE = {{8, 3}, {9, 1}, {11, 1}, {12, 0}, {20, 0}, {21, 2}, {24, 2}, {25, 3}};
    private static final int[][] SATURATION = {{91, 3}, {92, 2}, {93, 2}, {94, 1}, {95, 1}, {96, 0}, {100, 0}};
    private static final int[][] SYSTOLIC = {{90, 3}, {91, 2}, {100, 2}, {101, 1}, {110, 1}, {111, 0}, {219, 0}, {220, 3}};
    private static final int[][] HEART_RATE = {{40, 3}, {41, 1}, {50, 1}, {51, 0}, {90, 0}, {91, 1}, {110, 1}, {111, 2}, {130, 2}, {131, 3}};
    private static final int[][] TEMPERATURE_TENTHS = {{350, 3}, {351, 1}, {360, 1}, {361, 0}, {380, 0}, {381, 1}, {390, 1}, {391, 2}};

    @Test
    void everyRangeMatchesTheOfficialChart() {
        check(RESPIRATORY_RATE, TriageAssessment::recordRespiratoryRate);
        check(SATURATION, TriageAssessment::recordOxygenSaturation);
        check(SYSTOLIC, (a, v) -> a.recordBloodPressure(v, 60));
        check(HEART_RATE, TriageAssessment::recordHeartRate);
        check(TEMPERATURE_TENTHS, (a, v) -> a.recordTemperature(BigDecimal.valueOf(v, 1)));
    }

    @Test
    void oxygenConfusionAndConsciousnessAddPoints() {
        assertEquals(2, score(a -> a.recordSupplementalOxygen(true)).score());
        assertEquals(3, score(a -> a.recordNewConfusion(true)).score());
        for (ConsciousnessLevel level : List.of(ConsciousnessLevel.VOICE, ConsciousnessLevel.PAIN, ConsciousnessLevel.UNRESPONSIVE)) {
            assertEquals(3, score(a -> a.recordConsciousnessLevel(level)).score(), level.name());
        }
    }

    @Test
    void bandsFollowTheReportThresholds() {
        assertEquals(Band.LOW, score(a -> { }).band());
        // 4 points without a red measurement
        assertEquals(Band.LOW, score(a -> { a.recordHeartRate(111); a.recordRespiratoryRate(21); }).band());
        assertEquals(Band.SINGLE_RED, score(a -> a.recordHeartRate(131)).band());
        // 5, 6 and 7 points
        assertEquals(Band.MEDIUM, score(a -> { a.recordHeartRate(111); a.recordRespiratoryRate(25); }).band());
        assertEquals(Band.MEDIUM, score(a -> { a.recordHeartRate(131); a.recordRespiratoryRate(25); }).band());
        assertEquals(Band.HIGH, score(a -> { a.recordHeartRate(131); a.recordRespiratoryRate(25); a.recordOxygenSaturation(95); }).band());
    }

    @Test
    void temperatureFromFahrenheitIsRounded() {
        assertEquals(0, score(a -> a.recordTemperature(new BigDecimal("38.0444"))).score());
        assertEquals(1, score(a -> a.recordTemperature(new BigDecimal("38.0556"))).score());
    }

    @Test
    void missingMeasurementsAreListedAndNeverCalledNormal() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(480, Sex.MALE, "feels unwell");
            a.recordHeartRate(131);
            News2 news2 = News2.of(a);

            assertEquals(6, news2.missing().size());
            assertTrue(news2.needsReview());
            assertTrue(news2.describe().contains("at least 3"), news2.describe());
            assertTrue(news2.describe().contains("Not recorded: respiratory rate"), news2.describe());
        }
    }

    @Test
    void notUsedForChildrenOrInPregnancy() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            assertNull(News2.of(f.begin(15 * 12 + 11, Sex.MALE, "feels unwell")).score());
            assertNotNull(News2.of(f.begin(16 * 12, Sex.MALE, "feels unwell")).score());

            TriageAssessment pregnant = f.begin(336, Sex.FEMALE, "feels unwell");
            pregnant.recordVulnerabilityProfile(PregnancyStatus.PREGNANT, null, null);
            pregnant.recordHeartRate(140);
            assertNull(News2.of(pregnant).score());
            assertNotNull(News2.of(pregnant).notUsed());
            assertFalse(News2.of(pregnant).needsReview());
        }
    }

    private static void check(int[][] rows, BiConsumer<TriageAssessment, Integer> record) {
        for (int[] row : rows) {
            assertEquals(row[1], score(a -> record.accept(a, row[0])).score(), "value " + row[0]);
        }
    }

    /** A complete, normal set of measurements with one change. */
    private static News2 score(java.util.function.Consumer<TriageAssessment> change) {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(480, Sex.MALE, "feels unwell");
            a.recordRespiratoryRate(16);
            a.recordOxygenSaturation(98);
            a.recordSupplementalOxygen(false);
            a.recordBloodPressure(120, 80);
            a.recordHeartRate(75);
            a.recordTemperature(new BigDecimal("37.0"));
            a.recordConsciousnessLevel(ConsciousnessLevel.ALERT);
            a.recordNewConfusion(false);
            change.accept(a);
            News2 news2 = News2.of(a);
            assertEquals(List.of(), news2.missing());
            return news2;
        }
    }
}
