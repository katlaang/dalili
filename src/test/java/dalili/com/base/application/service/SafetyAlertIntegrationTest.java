package dalili.com.base.application.service;

import dalili.com.base.ambient.session.SessionContext;
import dalili.com.base.application.controller.AppointmentController;
import dalili.com.base.application.controller.SafetyAlertController;
import dalili.com.base.domain.appointment.model.Appointment;
import dalili.com.base.domain.appointment.model.Appointment.VisitType;
import dalili.com.base.domain.patient.model.Patient;
import dalili.com.base.domain.patient.repository.PatientRepository;
import dalili.com.base.domain.queue.QueueTicket;
import dalili.com.base.domain.queue.QueueTicket.QueueCategory;
import dalili.com.base.domain.safety.SafetyAlert.AlertType;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageLevel;
import dalili.com.base.domain.user.model.ActorType;
import dalili.com.base.domain.user.model.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the real booking, check-in and triage services with PostgreSQL. Synthetic patients only. */
@SpringBootTest
class SafetyAlertIntegrationTest {

    private static final Path OVERRIDE = Path.of("data/policies/kenya-triage-policy-current.yaml");
    private static final String EMERGENCY = "crushing chest pain";

    @Autowired SessionContext session;
    @Autowired PatientRepository patients;
    @Autowired QueueService queue;
    @Autowired AppointmentService appointments;
    @Autowired TriageService triage;
    @Autowired SafetyAlertService safety;
    @Autowired SafetyAlertController alertController;
    @Autowired AppointmentController appointmentController;
    @Autowired PolicyEscalationService policy;
    @Autowired JdbcTemplate jdbc;

    private UUID patientId;

    @BeforeEach
    void setUp() throws IOException {
        loadPolicy(LocalDate.now().plusDays(1));
        loginAs(Role.NURSE);
        patientId = patients.save(Patient.register("SYN-" + UUID.randomUUID().toString().substring(0, 8),
                "Synthetic", "Patient", LocalDate.now().minusYears(40), Patient.Sex.MALE)).getId();
    }

    @AfterEach
    void tearDown() {
        session.clear();
    }

    // ---- Booking ----

    @Test
    void urgentBookingReasonAlertsBeforeTheAppointment() {
        Appointment booked = book(Instant.now().plus(5, ChronoUnit.DAYS), EMERGENCY, VisitType.NEW_PROBLEM);

        assertTrue(safety.needsNurseNow(booked.getId(), null));
    }

    @Test
    void ordinaryBookingDoesNotAlert() {
        Appointment booked = book(Instant.now().plus(5, ChronoUnit.DAYS), "routine refill", VisitType.NEW_PROBLEM);

        assertFalse(safety.needsNurseNow(booked.getId(), null));
    }

    @Test
    void frontDeskBookingIsCheckedButTheReasonIsNotStored() {
        loginAs(Role.RECEPTIONIST);
        var response = appointmentController.scheduleAppointment(new AppointmentController.ScheduleRequest(
                patientId, Instant.now().plus(5, ChronoUnit.DAYS), 20, null, null, null, null, null,
                EMERGENCY, VisitType.NEW_PROBLEM));
        var view = (AppointmentController.AppointmentView) response.getBody();

        assertTrue(view.needsNurseNow());
        assertNull(view.reason());
        assertNull(jdbc.queryForObject("select reason from appointments where id = ?", String.class, view.id()));
    }

    // ---- Check-in ----

    @Test
    void walkInEmergencyWordsAlertAtCheckIn() {
        assertEquals(List.of(AlertType.EMERGENCY_SIGN), alerts(walkIn(EMERGENCY)));
    }

    @Test
    void frontDeskSeesOnlyThatANurseIsNeeded() {
        loginAs(Role.RECEPTIONIST);
        QueueTicket ticket = walkIn(EMERGENCY);
        assertNull(ticket.getInitialComplaint());

        var view = alertController.getOpenAlerts().stream()
                .filter(a -> ticket.getId().equals(a.queueTicketId())).findFirst().orElseThrow();
        assertEquals("Needs a nurse now", view.message());
        assertEquals("Synthetic Patient", view.patientName());
        assertNull(view.finding());
        assertNull(view.reportedText());
        assertNull(view.type());
    }

    @Test
    void secondComplaintOnAnOpenTicketIsChecked() {
        QueueTicket first = walkIn("sore throat");
        QueueTicket second = walkIn(EMERGENCY);

        assertEquals(first.getId(), second.getId());
        assertEquals(List.of(AlertType.EMERGENCY_SIGN), alerts(first));
    }

    @Test
    void sameProblemWithin72HoursAlerts() {
        earlierVisit("stomach ache", 48);

        assertEquals(List.of(AlertType.REPEAT_COMPLAINT), alerts(walkIn("belly pain")));
    }

    @Test
    void olderOrDifferentProblemsDoNotAlert() {
        earlierVisit("stomach ache", 80);
        earlierVisit("sore throat", 24);

        assertEquals(List.of(), alerts(walkIn("belly pain")));
    }

    // ---- Appointments and planned follow-ups ----

    @Test
    void appointmentForANewProblemAlertsOnARepeat() {
        earlierVisit("stomach ache", 48);

        assertEquals(List.of(AlertType.REPEAT_COMPLAINT), alerts(checkIn(VisitType.NEW_PROBLEM, "belly pain")));
    }

    @Test
    void appointmentWithoutAVisitTypeIsTreatedAsANewProblem() {
        earlierVisit("stomach ache", 48);

        assertEquals(List.of(AlertType.REPEAT_COMPLAINT), alerts(checkIn(null, "belly pain")));
    }

    @Test
    void plannedFollowUpDoesNotAlertOnARepeat() {
        earlierVisit("stomach ache", 48);

        assertEquals(List.of(), alerts(checkIn(VisitType.FOLLOW_UP, "belly pain")));
    }

    @Test
    void plannedFollowUpStillAlertsOnAnEmergencySign() {
        assertEquals(List.of(AlertType.EMERGENCY_SIGN), alerts(checkIn(VisitType.FOLLOW_UP, EMERGENCY)));
    }

    @Test
    void plannedFollowUpAlertsWhenTheProblemIsWorse() {
        earlierVisit("stomach ache", 24 * 10);
        QueueTicket ticket = checkIn(VisitType.FOLLOW_UP, "belly pain");
        TriageAssessment a = triage.beginAssessment(ticket.getId(), "belly pain");
        triage.overrideTriage(a.getId(), TriageLevel.ORANGE, "Looks much worse");

        assertEquals(List.of(AlertType.WORSE_THAN_LAST_VISIT), alerts(ticket));
    }

    // ---- Triage ----

    @Test
    void nurseSeesEarlierVisitAndAcknowledgedAlertDoesNotReturn() {
        earlierVisit("stomach ache", 48);
        QueueTicket ticket = walkIn(EMERGENCY + " and belly pain");
        var view = safety.getTicketView(ticket.getId());
        assertEquals(75, view.earlierVisits().get(0).heartRateBpm());
        assertTrue(view.emergencyCheckActive());

        UUID alertId = view.alerts().stream().filter(a -> a.getType() == AlertType.EMERGENCY_SIGN)
                .findFirst().orElseThrow().getId();
        assertThrows(SafetyAlertService.SafetyAlertException.class, () -> safety.acknowledge(alertId, " "));
        safety.acknowledge(alertId, "Taken to the emergency room");
        triage.beginAssessment(ticket.getId(), EMERGENCY + " and belly pain");

        assertEquals(2, alerts(ticket).size());
        assertFalse(safety.needsNurseNow(UUID.randomUUID(), ticket.getId()));
    }

    @Test
    void emergencyInNursingNotesAlertsEvenAfterTheNurseSetALevel() {
        QueueTicket ticket = walkIn("feels unwell");
        TriageAssessment a = triage.beginAssessment(ticket.getId(), "feels unwell");
        triage.overrideTriage(a.getId(), TriageLevel.YELLOW, "Seen and stable");
        triage.recordClinicalObservations(a.getId(), notes("vomiting blood"));

        assertEquals(List.of(AlertType.EMERGENCY_SIGN), alerts(ticket));
        assertEquals("YELLOW", jdbc.queryForObject(
                "select triage_level from queue_tickets where id = ?", String.class, ticket.getId()));
    }

    /** NEWS2 is not part of the triage policy, so it must keep working when the policy expires. */
    @Test
    void earlyWarningScoreAlertsWithAnExpiredPolicyAndAgainOnlyIfWorse() throws IOException {
        loadPolicy(LocalDate.now().minusDays(1));
        QueueTicket ticket = walkIn("feels unwell");
        UUID assessment = triage.beginAssessment(ticket.getId(), "feels unwell").getId();

        triage.recordVitals(assessment, TriageServiceFixture.heartRate(135));
        assertEquals(List.of(AlertType.EARLY_WARNING_SCORE), alerts(ticket));
        safety.acknowledge(safety.getTicketView(ticket.getId()).alerts().get(0).getId(), "Doctor told");

        triage.recordVitals(assessment, TriageServiceFixture.heartRate(138));
        assertEquals(1, alerts(ticket).size());

        triage.recordVitals(assessment, TriageServiceFixture.respiratoryRate(28));
        triage.recordVitals(assessment, TriageServiceFixture.oxygenSaturation(90));
        assertEquals(3, alerts(ticket).size());
        assertEquals(9, safety.getTicketView(ticket.getId()).news2().score());
        assertEquals("GREEN", jdbc.queryForObject(
                "select triage_level from queue_tickets where id = ?", String.class, ticket.getId()));

        loginAs(Role.RECEPTIONIST);
        assertTrue(alertController.getOpenAlerts().stream().noneMatch(a -> ticket.getId().equals(a.queueTicketId())));
    }

    @Test
    void deniedEmergencyWordsDoNotAlert() {
        assertEquals(List.of(), alerts(walkIn("routine refill. denies difficulty breathing")));
    }

    @Test
    void alertsNeverChangeTheTriageLevel() {
        QueueTicket ticket = walkIn(EMERGENCY);

        assertEquals("GREEN", jdbc.queryForObject(
                "select triage_level from queue_tickets where id = ?", String.class, ticket.getId()));
    }

    @Test
    void emergencyWordsStillAlertAtCheckInAfterThePolicyExpires() throws IOException {
        loadPolicy(LocalDate.now().minusDays(1));
        loginAs(Role.RECEPTIONIST);
        QueueTicket ticket = walkIn(EMERGENCY);

        assertTrue(alertController.getOpenAlerts().stream().anyMatch(a ->
                ticket.getId().equals(a.queueTicketId()) && "Needs a nurse now".equals(a.message())));

        loginAs(Role.NURSE);
        TriageAssessment a = triage.beginAssessment(ticket.getId(), EMERGENCY);
        assertTrue(a.isManualTriageRequired());
        assertNull(a.getFinalTriageLevel());
    }

    @Test
    void emergencyWordsStillAlertAtBookingAfterThePolicyExpires() throws IOException {
        loadPolicy(LocalDate.now().minusDays(1));

        assertTrue(safety.needsNurseNow(
                book(Instant.now().plus(5, ChronoUnit.DAYS), EMERGENCY, VisitType.NEW_PROBLEM).getId(), null));
        assertFalse(safety.needsNurseNow(
                book(Instant.now().plus(6, ChronoUnit.DAYS), "routine refill", VisitType.NEW_PROBLEM).getId(), null));
    }

    @Test
    void emergencyWordsStillAlertAtAppointmentCheckInAfterThePolicyExpires() throws IOException {
        loadPolicy(LocalDate.now().minusDays(1));
        assertEquals(List.of(AlertType.EMERGENCY_SIGN), alerts(checkIn(VisitType.FOLLOW_UP, EMERGENCY)));
    }

    @Test
    void emergencyInNursingNotesStillAlertsAfterThePolicyExpires() throws IOException {
        loadPolicy(LocalDate.now().minusDays(1));
        QueueTicket ticket = walkIn("feels unwell");
        TriageAssessment a = triage.beginAssessment(ticket.getId(), "feels unwell");
        triage.recordClinicalObservations(a.getId(), notes("vomiting blood"));

        assertEquals(List.of(AlertType.EMERGENCY_SIGN), alerts(ticket));
    }

    // ---- Helpers ----

    private List<AlertType> alerts(QueueTicket ticket) {
        return safety.getTicketView(ticket.getId()).alerts().stream().map(a -> a.getType()).sorted().toList();
    }

    private static TriageService.ClinicalObservationsInput notes(String notes) {
        return new TriageService.ClinicalObservationsInput(null, null, null, null, notes,
                null, null, null, null, null, null, null, null, false, null, false, null);
    }

    private QueueTicket walkIn(String complaint) {
        return queue.issueTicket(patientId, QueueCategory.GENERAL, complaint);
    }

    private QueueTicket checkIn(VisitType type, String complaint) {
        Appointment booked = book(Instant.now(), null, type);
        return appointments.checkInAppointment(patientId, booked.getId(), complaint).queueTicket();
    }

    private Appointment book(Instant at, String reason, VisitType type) {
        return appointments.scheduleAppointment(new AppointmentService.ScheduleInput(
                patientId, at, 20, null, null, null, null, null, reason, type));
    }

    /** A finished, triaged visit in the past. */
    private void earlierVisit(String complaint, int hoursAgo) {
        QueueTicket ticket = walkIn(complaint);
        TriageAssessment a = triage.beginAssessment(ticket.getId(), complaint);
        triage.recordVitals(a.getId(), TriageServiceFixture.heartRate(75));
        Instant then = Instant.now().minus(hoursAgo, ChronoUnit.HOURS);
        jdbc.update("update triage_assessments set assessed_at = ? where id = ?", Timestamp.from(then), a.getId());
        jdbc.update("update queue_tickets set created_at = ?, queue_date = ?, status = 'COMPLETED' where id = ?",
                Timestamp.from(then), java.sql.Date.valueOf(LocalDate.now().minusDays(hoursAgo / 24)), ticket.getId());
    }

    private void loginAs(Role role) {
        session.bind(UUID.randomUUID(), UUID.randomUUID(), "test-" + role.name().toLowerCase(), role,
                ActorType.STAFF, null);
    }

    /** Same rules with other validity dates, so the tests keep working after the policy expires. */
    private void loadPolicy(LocalDate expires) throws IOException {
        assertFalse(Files.exists(OVERRIDE), "A facility policy override exists. Not touching it.");
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("policies/kenya-triage-policy-2026.02.yaml")) {
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceFirst("(?m)^effective_date:.*$", "effective_date: \"" + expires.minusYears(1) + "\"")
                    .replaceFirst("(?m)^expires_date:.*$", "expires_date: \"" + expires + "\"");
            Files.createDirectories(OVERRIDE.getParent());
            Files.writeString(OVERRIDE, yaml);
            policy.reloadPolicy();
        } finally {
            Files.deleteIfExists(OVERRIDE);
        }
    }
}
