package dalili.com.base.application.service;

import dalili.com.base.domain.patient.model.Patient.Sex;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageAssessment.ConsciousnessLevel;
import dalili.com.base.domain.triage.TriageLevel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static dalili.com.base.application.service.TriageServiceFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Follows a patient from the start of triage to the level sent to the queue.
 * Baseline on commit 613e52b: tests 1 and 2 fail, the rest pass.
 */
@Tag("clinical-safety")
class TriageExecutionPathTest {

    /** Same defect as cases 1-8, checked at the point where it affects the queue. */
    @Test
    void emergencyVitalReachesTheQueueAsRed() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(24, Sex.FEMALE, "feels unwell");
            f.service.recordVitals(a.getId(), heartRate(185));
            f.service.acceptSystemTriage(a.getId());

            assertEquals(TriageLevel.RED, f.levelSentToQueue);
            assertTrue(f.auditEvents.contains("TRIAGE_ESCALATED"));
        }
    }

    /**
     * An emergency found while talking to the patient must not be missed because it was
     * typed in the notes. Clinician to confirm.
     */
    @Test
    void emergencyInNursingNotesUpdatesTheLevel() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "feels unwell");
            f.service.recordVitals(a.getId(), heartRate(75));
            TriageAssessment updated = f.service.recordClinicalObservations(
                    a.getId(), nursingNotes("vomiting blood and difficulty breathing"));

            assertEquals(TriageLevel.RED, updated.getSystemTriageLevel());
        }
    }

    /** Notes saved before vital signs must not turn into a "not urgent" suggestion. */
    @Test
    void ordinaryNotesDoNotChangeTheLevel() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "feels unwell");
            TriageLevel before = a.getSystemTriageLevel();

            assertEquals(before, f.service.recordClinicalObservations(
                    a.getId(), nursingNotes("resting, denies difficulty breathing")).getSystemTriageLevel());
        }
    }

    @Test
    void notesDoNotReplaceTheLevelTheNurseChose() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "feels unwell");
            f.service.recordVitals(a.getId(), heartRate(75));
            f.service.overrideTriage(a.getId(), TriageLevel.YELLOW, "Seen and stable");
            TriageAssessment updated = f.service.recordClinicalObservations(
                    a.getId(), nursingNotes("vomiting blood"));

            assertEquals(TriageLevel.RED, updated.getSystemTriageLevel());
            assertEquals(TriageLevel.YELLOW, updated.getFinalTriageLevel());
        }
    }

    /** Control for the test above: the same notes give RED once vitals are saved again. */
    @Test
    void nursingNotesCountWhenVitalsAreSavedAfterwards() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "feels unwell");
            f.service.recordClinicalObservations(
                    a.getId(), nursingNotes("vomiting blood and difficulty breathing"));

            assertEquals(TriageLevel.RED,
                    f.service.recordVitals(a.getId(), heartRate(75)).getSystemTriageLevel());
        }
    }

    @Test
    void unresponsivePatientIsRed() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "found collapsed");

            assertEquals(TriageLevel.RED, f.service.recordVitals(a.getId(),
                    consciousness(ConsciousnessLevel.UNRESPONSIVE)).getSystemTriageLevel());
        }
    }

    @Test
    void strokeCheckboxIsRed() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(720, Sex.FEMALE, "feels unwell");
            TriageAssessment updated = f.service.recordRedFlags(a.getId(),
                    new TriageService.RedFlagsInput(false, false, true, false, false, false, false, false));

            assertEquals(TriageLevel.RED, updated.getSystemTriageLevel());
        }
    }

    @Test
    void nurseOverrideReachesTheQueueAndNeedsAReason() {
        try (TriageServiceFixture f = new TriageServiceFixture()) {
            TriageAssessment a = f.begin(360, Sex.MALE, "feels unwell");
            f.service.recordVitals(a.getId(), heartRate(75));

            assertThrows(TriageService.TriageException.class,
                    () -> f.service.overrideTriage(a.getId(), TriageLevel.RED, " "));
            f.service.overrideTriage(a.getId(), TriageLevel.RED, "Looks critically ill");

            assertEquals(TriageLevel.RED, f.levelSentToQueue);
            assertTrue(f.auditEvents.contains("TRIAGE_OVERRIDDEN"));
        }
    }

    private static TriageService.ClinicalObservationsInput nursingNotes(String notes) {
        return new TriageService.ClinicalObservationsInput(null, null, null, null, notes,
                null, null, null, null, null, null, null, null, false, null, false, null);
    }
}
