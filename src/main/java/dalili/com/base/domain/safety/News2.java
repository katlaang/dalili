package dalili.com.base.domain.safety;

import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageAssessment.ConsciousnessLevel;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * The National Early Warning Score 2, which adds up how far vital signs are from normal.
 *
 * <p>Source: Royal College of Physicians. National Early Warning Score (NEWS) 2: Standardising the
 * assessment of acute-illness severity in the NHS. London: RCP, 2017. Chart 1.</p>
 *
 * <p>It is not for patients under 16 or who are pregnant. Oxygen saturation always uses Scale 1.
 * Scale 2 needs a clinician's decision for that patient, which is not recorded here.</p>
 *
 * <p>The report does not say how to score a missing measurement. Here it is listed as missing and
 * adds nothing, so an incomplete score is the lowest the patient can have.</p>
 *
 * @param score   null when the score must not be used
 * @param notUsed why the score must not be used, otherwise null
 */
public record News2(Integer score, Band band, List<String> points, List<String> missing, String notUsed) {

    /** In order of urgency. The names come from the report's trigger thresholds. */
    public enum Band {
        LOW("low"),
        SINGLE_RED("one measurement in the red range"),
        MEDIUM("medium"),
        HIGH("high");

        private final String label;

        Band(String label) {
            this.label = label;
        }

        /** Starts every alert text, so that a later alert can tell which band was already raised. */
        public String alertPrefix() {
            return "NEWS2 " + label + ":";
        }
    }

    private static final int MINIMUM_AGE = 16;

    public static News2 of(TriageAssessment a) {
        if (a.getPatientDateOfBirth() == null) return notUsed("The patient's age is not known.");
        if (a.getPatientAgeYears() < MINIMUM_AGE) return notUsed("NEWS2 is not for patients under 16.");
        if (a.isPregnant()) return notUsed("NEWS2 is not for pregnant patients.");

        Tally t = new Tally();
        t.add("respiratory rate", a.getRespiratoryRate(), respiratoryRate(a.getRespiratoryRate()));
        t.add("oxygen saturation", a.getOxygenSaturation(), oxygenSaturation(a.getOxygenSaturation()));
        t.add("extra oxygen", a.getSupplementalOxygen(), Boolean.TRUE.equals(a.getSupplementalOxygen()) ? 2 : 0);
        t.add("systolic blood pressure", a.getBloodPressureSystolic(), systolic(a.getBloodPressureSystolic()));
        t.add("heart rate", a.getHeartRateBpm(), heartRate(a.getHeartRateBpm()));
        t.add("temperature", a.getTemperatureCelsius(), temperature(a.getTemperatureCelsius()));

        boolean confused = Boolean.TRUE.equals(a.getNewConfusion());
        ConsciousnessLevel level = a.getConsciousnessLevel();
        t.add("consciousness", confused ? "new confusion" : level,
                confused || (level != null && level != ConsciousnessLevel.ALERT) ? 3 : 0);

        return new News2(t.total, band(t.total, t.highest), List.copyOf(t.points), List.copyOf(t.missing), null);
    }

    public boolean needsReview() {
        return band != null && band != Band.LOW;
    }

    /** For staff. Says so when a measurement is missing. */
    public String describe() {
        return band.alertPrefix() + " score " + (missing.isEmpty() ? "" : "at least ") + score
                + (points.isEmpty() ? "" : " (" + String.join(", ", points) + ")")
                + (missing.isEmpty() ? "" : ". Not recorded: " + String.join(", ", missing));
    }

    private static News2 notUsed(String reason) {
        return new News2(null, null, List.of(), List.of(), reason);
    }

    private static Band band(int total, int highest) {
        if (total >= 7) return Band.HIGH;
        if (total >= 5) return Band.MEDIUM;
        return highest == 3 ? Band.SINGLE_RED : Band.LOW;
    }

    private static int respiratoryRate(Integer v) {
        if (v == null) return 0;
        return v <= 8 ? 3 : v <= 11 ? 1 : v <= 20 ? 0 : v <= 24 ? 2 : 3;
    }

    private static int oxygenSaturation(Integer v) {
        if (v == null) return 0;
        return v <= 91 ? 3 : v <= 93 ? 2 : v <= 95 ? 1 : 0;
    }

    private static int systolic(Integer v) {
        if (v == null) return 0;
        return v <= 90 ? 3 : v <= 100 ? 2 : v <= 110 ? 1 : v <= 219 ? 0 : 3;
    }

    private static int heartRate(Integer v) {
        if (v == null) return 0;
        return v <= 40 ? 3 : v <= 50 ? 1 : v <= 90 ? 0 : v <= 110 ? 1 : v <= 130 ? 2 : 3;
    }

    /** The chart uses one decimal place. Fahrenheit readings arrive with more, so round first. */
    private static int temperature(BigDecimal celsius) {
        if (celsius == null) return 0;
        int tenths = celsius.setScale(1, RoundingMode.HALF_UP).movePointRight(1).intValueExact();
        return tenths <= 350 ? 3 : tenths <= 360 ? 1 : tenths <= 380 ? 0 : tenths <= 390 ? 1 : 2;
    }

    private static final class Tally {
        private int total;
        private int highest;
        private final List<String> points = new ArrayList<>();
        private final List<String> missing = new ArrayList<>();

        void add(String name, Object recorded, int value) {
            if (recorded == null) {
                missing.add(name);
                return;
            }
            total += value;
            highest = Math.max(highest, value);
            if (value > 0) points.add(name + " +" + value);
        }
    }
}
