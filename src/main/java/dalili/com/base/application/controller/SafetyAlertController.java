package dalili.com.base.application.controller;

import dalili.com.base.ambient.session.SessionContext;
import dalili.com.base.application.service.SafetyAlertService;
import dalili.com.base.domain.safety.SafetyAlert;
import dalili.com.base.domain.safety.SafetyAlert.AlertType;
import dalili.com.base.domain.user.model.Role;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Safety alerts for staff. Front desk staff learn only that a patient needs a nurse.
 */
@RestController
@RequestMapping("/api/safety-alerts")
@Tag(name = "Safety Alerts", description = "Emergency words, repeat complaints and worsening problems")
public class SafetyAlertController {

    private final SafetyAlertService safetyAlertService;
    private final SessionContext sessionContext;

    public SafetyAlertController(SafetyAlertService safetyAlertService, SessionContext sessionContext) {
        this.safetyAlertService = safetyAlertService;
        this.sessionContext = sessionContext;
    }

    @GetMapping("/open")
    public List<AlertView> getOpenAlerts() {
        boolean frontDesk = sessionContext.role() == Role.RECEPTIONIST;
        return safetyAlertService.getOpenAlerts().stream()
                .filter(a -> !frontDesk || a.getType() == AlertType.EMERGENCY_SIGN)
                .map(a -> AlertView.from(a, !frontDesk))
                .toList();
    }

    @GetMapping("/ticket/{ticketId}")
    public ResponseEntity<?> getTicketView(@PathVariable UUID ticketId) {
        try {
            SafetyAlertService.TicketSafetyView view = safetyAlertService.getTicketView(ticketId);
            return ResponseEntity.ok(new TicketView(
                    view.alerts().stream().map(a -> AlertView.from(a, true)).toList(),
                    view.earlierVisits(), view.emergencyCheckActive()));
        } catch (SafetyAlertService.SafetyAlertException e) {
            return ResponseEntity.badRequest().body(new ErrorResponse(e.getMessage()));
        }
    }

    @PostMapping("/{alertId}/acknowledge")
    public ResponseEntity<?> acknowledge(@PathVariable UUID alertId, @RequestBody AcknowledgeRequest request) {
        try {
            return ResponseEntity.ok(AlertView.from(safetyAlertService.acknowledge(alertId, request.note()), true));
        } catch (SafetyAlertService.SafetyAlertException e) {
            return ResponseEntity.badRequest().body(new ErrorResponse(e.getMessage()));
        }
    }

    /** The clinical fields are null for front desk staff. */
    public record AlertView(
            UUID id, UUID patientId, UUID queueTicketId, UUID appointmentId, String message, Instant createdAt,
            AlertType type, String finding, String reportedText, String status, String acknowledgedBy,
            String acknowledgementNote
    ) {
        static AlertView from(SafetyAlert a, boolean clinical) {
            String message = switch (a.getType()) {
                case EMERGENCY_SIGN -> "Needs a nurse now";
                case REPEAT_COMPLAINT -> "Back with the same problem within 72 hours";
                case WORSE_THAN_LAST_VISIT -> "More urgent than the last visit for this problem";
            };
            return new AlertView(a.getId(), a.getPatientId(), a.getQueueTicketId(), a.getAppointmentId(), message,
                    a.getCreatedAt(), clinical ? a.getType() : null, clinical ? a.getFinding() : null,
                    clinical ? a.getReportedText() : null, a.getStatus().name(),
                    clinical ? a.getAcknowledgedBy() : null, clinical ? a.getAcknowledgementNote() : null);
        }
    }

    public record TicketView(
            List<AlertView> alerts, List<SafetyAlertService.EarlierVisit> earlierVisits, boolean emergencyCheckActive) {
    }

    public record AcknowledgeRequest(String note) {
    }

    public record ErrorResponse(String error) {
    }
}
