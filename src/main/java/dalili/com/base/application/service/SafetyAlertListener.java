package dalili.com.base.application.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Runs the safety checks after a booking, check-in or triage step has been saved, so a
 * failed check can never stop a patient from being checked in.
 */
@Component
public class SafetyAlertListener {

    private static final Logger log = LoggerFactory.getLogger(SafetyAlertListener.class);

    private final SafetyAlertService safetyAlertService;

    public SafetyAlertListener(SafetyAlertService safetyAlertService) {
        this.safetyAlertService = safetyAlertService;
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onBooked(SafetyEvents.AppointmentBooked event) {
        run(() -> safetyAlertService.checkBooking(event));
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onComplaint(SafetyEvents.ComplaintReported event) {
        run(() -> safetyAlertService.checkComplaint(event));
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onNursingNotes(SafetyEvents.NursingNotesRecorded event) {
        run(() -> safetyAlertService.checkNursingNotes(event));
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onTriageLevel(SafetyEvents.TriageLevelChanged event) {
        run(() -> safetyAlertService.checkForWorsening(event));
        run(() -> safetyAlertService.checkEarlyWarningScore(event));
    }

    private void run(Runnable check) {
        try {
            check.run();
        } catch (RuntimeException e) {
            log.error("SAFETY CHECK FAILED. No alert was raised for this step.", e);
        }
    }
}
