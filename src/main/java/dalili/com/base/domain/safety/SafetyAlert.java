package dalili.com.base.domain.safety;

import jakarta.persistence.*;
import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

/**
 * Asks staff to look at a patient. An alert never changes a triage level by itself.
 */
@Entity
@Table(name = "safety_alerts", indexes = {
        @Index(name = "idx_safety_alert_status", columnList = "status, createdAt"),
        @Index(name = "idx_safety_alert_ticket", columnList = "queueTicketId"),
        @Index(name = "idx_safety_alert_appointment", columnList = "appointmentId")
})
@Getter
public class SafetyAlert {

    @Id
    @GeneratedValue
    private UUID id;

    @Column(nullable = false)
    private UUID patientId;

    private UUID queueTicketId;

    private UUID appointmentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private AlertType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AlertStatus status;

    /** Why the alert was raised. Clinical detail, so not for front desk staff. */
    @Column(nullable = false, length = 1000)
    private String finding;

    /** What the patient or staff member reported. Clinical detail. */
    @Column(length = 1000)
    private String reportedText;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant acknowledgedAt;

    @Column(length = 120)
    private String acknowledgedBy;

    @Column(length = 1000)
    private String acknowledgementNote;

    protected SafetyAlert() {
    }

    public static SafetyAlert raise(
            AlertType type, UUID patientId, UUID queueTicketId, UUID appointmentId,
            String finding, String reportedText
    ) {
        SafetyAlert alert = new SafetyAlert();
        alert.type = type;
        alert.patientId = patientId;
        alert.queueTicketId = queueTicketId;
        alert.appointmentId = appointmentId;
        alert.finding = limit(finding);
        alert.reportedText = limit(reportedText);
        alert.status = AlertStatus.OPEN;
        alert.createdAt = Instant.now();
        return alert;
    }

    public void acknowledge(String staffId, String note) {
        if (status == AlertStatus.ACKNOWLEDGED) {
            throw new IllegalStateException("Alert has already been acknowledged");
        }
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("Record what was done about the alert");
        }
        this.status = AlertStatus.ACKNOWLEDGED;
        this.acknowledgedBy = staffId;
        this.acknowledgementNote = limit(note.trim());
        this.acknowledgedAt = Instant.now();
    }

    public static String limit(String text) {
        return text == null || text.length() <= 1000 ? text : text.substring(0, 1000);
    }

    public enum AlertType {
        /** The words match an emergency rule in the triage policy. */
        EMERGENCY_SIGN,
        /** The patient has returned with the same problem within 72 hours. */
        REPEAT_COMPLAINT,
        /** Same problem as a visit in the last 30 days, now at a more urgent level. */
        WORSE_THAN_LAST_VISIT,
        /** Vital signs reach a NEWS2 review threshold. */
        EARLY_WARNING_SCORE
    }

    public enum AlertStatus {OPEN, ACKNOWLEDGED}
}
