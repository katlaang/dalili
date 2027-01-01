package dalili.com.base.application.service;

import dalili.com.base.domain.patient.model.Patient.Sex;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageLevel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static dalili.com.base.application.service.TriageServiceFixture.heartRate;
import static org.junit.jupiter.api.Assertions.*;

/** Only a clear denial may stop an emergency word. Anything unclear must stay RED. */
@Tag("clinical-safety")
class DeniedSymptomsTest {

    private static final String[] CLEAR_DENIALS = {
            "denies difficulty breathing", "No difficulty breathing.", "no seizure or difficulty breathing",
            "without any difficulty breathing", "denies fever, no blood in stool", "ROS: denies vomiting blood",
            "no signs of seizure, sore toe", "no history of seizure", "no seizure but sore toe"};

    private static final String[] STILL_EMERGENCIES = {
            "difficulty breathing",
            "can't breathe",
            "no, difficulty breathing",
            "No. Difficulty breathing",
            "no\ndifficulty breathing",
            "diabetes: no difficulty breathing",
            "no relief from crushing chest pain",
            "no seizure until today",
            "no seizure, until today",
            "no difficulty breathing at rest",
            "never had crushing chest pain before",
            "denies alcohol use had a seizure",
            "denies fever but vomiting blood",
            "denies fever, vomiting blood",
            "denies seizure and passed out",
            "does not deny seizure",
            "not without difficulty breathing",
            "no seizure yesterday, seizure this morning",
            "denies difficulty breathing. Wife says difficulty breathing at night",
            "hana homa, shida ya kupumua"};

    @Test
    void clearDenialsAreNotEmergencies() {
        for (String text : CLEAR_DENIALS) assertNotEquals(TriageLevel.RED, level(text), text);
    }

    @Test
    void unclearWordingStaysRed() {
        for (String text : STILL_EMERGENCIES) assertEquals(TriageLevel.RED, level(text), text);
    }

    /** The box is the nurse's own finding, so what the patient says does not cancel it. */
    @Test
    void tickedBoxStillCounts() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "denies difficulty breathing");
            f.service.recordRedFlags(a.getId(),
                    new TriageService.RedFlagsInput(false, true, false, false, false, false, false, false));

            assertEquals(TriageLevel.RED, a.getSystemTriageLevel());
        }
    }

    private static TriageLevel level(String complaint) {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, complaint);
            return f.service.recordVitals(a.getId(), heartRate(75)).getSystemTriageLevel();
        }
    }
}
