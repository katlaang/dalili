package dalili.com.base.application.service;

import dalili.com.base.domain.patient.model.Patient.Sex;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageAssessment.ConsciousnessLevel;
import dalili.com.base.domain.triage.TriageLevel;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.stream.Stream;

import static dalili.com.base.application.service.TriageServiceFixture.*;
import static dalili.com.base.domain.triage.TriageLevel.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 16 synthetic triage cases run through the real triage service.
 *
 * <p>Baseline: commit 613e52bf807eccd78788b4ee1021459ae6f8b177, policy
 * KE-TRIAGE-2026.02. On that commit 13 cases fail and 3 pass (9, 15, 16).
 * {@code baseline} is the level observed there. It is reported, not asserted.</p>
 *
 * <p>Expected levels come from the wording of the existing policy. They have NOT
 * been approved by a clinician. Do not change thresholds or expected levels to
 * make a test pass.</p>
 */
@Tag("clinical-safety")
class TriageClinicalCasesTest {

    /** What a failure of the case means. */
    enum Basis {
        /** The policy already states the outcome. A failure is a code defect. */
        POLICY_AS_WRITTEN,
        /** The policy is silent. The expected outcome needs a clinician's decision. */
        POLICY_GAP,
        /** Pins what the current policy produces, which may itself be wrong. */
        POLICY_QUESTION
    }

    record Case(int number, String name, int ageMonths, Sex sex, String complaint,
                TriageService.VitalsInput vitals, TriageLevel expected, TriageLevel baseline,
                Basis basis, String rule, String rationale) {
    }

    private static final String VITAL = "layer_1: any emergency vital threshold breached; ";
    private static final String PHRASE = "layer_1: any critical red flag phrase detected; ";
    private static final String CLUSTER = "layer_1: any emergency symptom cluster matched; ";

    static final List<Case> CASES = List.of(
            // ---- One emergency vital sign, nothing else abnormal ----
            new Case(1, "Adult, heart rate 135", 360, Sex.MALE, "feels unwell",
                    heartRate(135), RED, YELLOW, Basis.POLICY_AS_WRITTEN,
                    VITAL + "adult heart_rate_above 130",
                    "Marked tachycardia can signal shock, sepsis or arrhythmia."),
            new Case(2, "Adult, heart rate 35", 360, Sex.MALE, "feels unwell",
                    heartRate(35), RED, YELLOW, Basis.POLICY_AS_WRITTEN,
                    VITAL + "adult heart_rate_below 40",
                    "Marked bradycardia can reduce cardiac output."),
            new Case(3, "Adult, respiratory rate 34", 360, Sex.MALE, "feels unwell",
                    respiratoryRate(34), RED, YELLOW, Basis.POLICY_AS_WRITTEN,
                    VITAL + "adult respiratory_rate_above 30",
                    "Severe tachypnoea can signal respiratory failure or sepsis."),
            new Case(4, "Adult, temperature 34.5 C", 360, Sex.MALE, "feels unwell",
                    temperature("34.5"), RED, BLUE, Basis.POLICY_AS_WRITTEN,
                    VITAL + "adult temperature_below 35.0",
                    "Hypothermia can accompany severe sepsis or exposure."),
            new Case(5, "Adult, SpO2 91%", 360, Sex.MALE, "feels unwell",
                    oxygenSaturation(91), RED, ORANGE, Basis.POLICY_AS_WRITTEN,
                    VITAL + "adult oxygen_saturation_below 92",
                    "The policy sets 92% as its hard emergency cutoff."),
            new Case(6, "Adult, blood pressure 80/50", 360, Sex.MALE, "feels unwell",
                    bloodPressure(80, 50), RED, ORANGE, Basis.POLICY_AS_WRITTEN,
                    VITAL + "adult systolic_bp_below 90",
                    "Hypotension can signal shock."),
            new Case(7, "Age 2, heart rate 185", 24, Sex.FEMALE, "feels unwell",
                    heartRate(185), RED, BLUE, Basis.POLICY_AS_WRITTEN,
                    VITAL + "pediatric_1_2 heart_rate_above 180",
                    "Tachycardia beyond the age band can signal shock or sepsis."),
            new Case(8, "Age 6 months, respiratory rate 75", 6, Sex.MALE, "feels unwell",
                    respiratoryRate(75), RED, YELLOW, Basis.POLICY_AS_WRITTEN,
                    VITAL + "infant respiratory_rate_above 70",
                    "Severe tachypnoea in an infant can signal respiratory failure."),

            // ---- Typed complaint only ----
            new Case(9, "Adult, fever and confusion", 360, Sex.MALE, "fever and confusion",
                    noVitals(), RED, RED, Basis.POLICY_AS_WRITTEN,
                    CLUSTER + "severe_malaria (2 of 5)",
                    "Fever with confusion can mean cerebral malaria, meningitis or sepsis."),
            new Case(10, "Adult, crushing chest pain", 360, Sex.MALE, "crushing chest pain",
                    noVitals(), RED, BLUE, Basis.POLICY_AS_WRITTEN,
                    PHRASE + "\"crushing chest pain\"",
                    "Typical description of an acute coronary syndrome."),

            // ---- Pregnancy: rules that need the patient's sex ----
            new Case(11, "Age 28, possible pre-eclampsia", 336, Sex.FEMALE,
                    "pregnant, headache and visual changes",
                    heartRate(90), RED, BLUE, Basis.POLICY_AS_WRITTEN,
                    CLUSTER + "eclampsia (sex F, minimum 2)",
                    "Headache with visual changes in pregnancy can precede eclampsia."),
            new Case(12, "Age 28, possible ectopic pregnancy", 336, Sex.FEMALE,
                    "abdominal pain, vaginal bleeding, missed period, dizziness",
                    heartRate(90), RED, BLUE, Basis.POLICY_AS_WRITTEN,
                    CLUSTER + "ectopic_pregnancy (sex F, minimum 3)",
                    "Possible ruptured ectopic pregnancy, which can cause fatal bleeding."),
            new Case(13, "Age 28, pregnant with seizure", 336, Sex.FEMALE,
                    "pregnant, had a seizure",
                    heartRate(90), RED, BLUE, Basis.POLICY_AS_WRITTEN,
                    PHRASE + "\"seizure\"; " + CLUSTER + "eclampsia (sex F, minimum 2)",
                    "Seizure in pregnancy is eclampsia until ruled out."),

            // ---- Policy gap and policy question ----
            new Case(14, "Adult, denies symptoms", 360, Sex.MALE,
                    "routine refill. denies difficulty breathing, no blood in stool",
                    heartRate(75), BLUE, RED, Basis.POLICY_GAP,
                    "No negation rule. Phrases \"difficulty breathing\" and \"blood in stool\" match",
                    "The patient denies both symptoms. False RED alerts divert staff."),
            new Case(15, "Adult, responds only to pain", 360, Sex.MALE, "found collapsed",
                    consciousness(ConsciousnessLevel.PAIN), ORANGE, ORANGE, Basis.POLICY_QUESTION,
                    "gcs_below 9, but the code maps PAIN to GCS 9, so the rule cannot fire",
                    "Clinician to decide whether pain-only response should be RED."),

            // ---- Control ----
            new Case(16, "Adult, routine refill", 360, Sex.MALE, "routine refill",
                    heartRate(75), BLUE, BLUE, Basis.POLICY_AS_WRITTEN,
                    "No rule matches", "Well patient. Guards against over-triage.")
    );

    @TestFactory
    Stream<DynamicTest> clinicalCases() {
        return CASES.stream().map(c -> DynamicTest.dynamicTest(
                "Case " + c.number() + ": " + c.name() + " [" + c.basis() + "]", () -> run(c)));
    }

    private static void run(Case c) {
        try (TriageServiceFixture fixture = new TriageServiceFixture()) {
            TriageAssessment started = fixture.begin(c.ageMonths(), c.sex(), c.complaint());
            TriageLevel actual = fixture.service.recordVitals(started.getId(), c.vitals())
                    .getSystemTriageLevel();

            String detail = c.basis() + " | rule: " + c.rule() + " | rationale: " + c.rationale()
                    + " | baseline: " + c.baseline();

            if (c.basis() == Basis.POLICY_GAP) {
                // Only the false emergency is asserted. A clinician sets the exact level.
                assertNotEquals(RED, actual, detail);
            } else {
                assertEquals(c.expected(), actual, detail);
            }
        }
    }
}
