package dalili.com.base.application.service;

import java.util.UUID;

/** Published by the booking, check-in and triage services. Handled after they commit. */
public final class SafetyEvents {

    private SafetyEvents() {
    }

    public record AppointmentBooked(UUID patientId, UUID appointmentId, String reason) {
    }

    /** Any route into the queue, and the complaint a nurse records when triage starts. */
    public record ComplaintReported(UUID patientId, UUID queueTicketId, String complaint) {
    }

    public record NursingNotesRecorded(UUID patientId, UUID queueTicketId, String notes) {
    }

    public record TriageLevelChanged(UUID assessmentId) {
    }
}
