package dalili.com.base.application.service;

import dalili.com.base.ambient.session.SessionContext;
import dalili.com.base.domain.patient.model.Patient;
import dalili.com.base.domain.queue.PriorityModifier;
import dalili.com.base.domain.queue.QueueTicket;
import dalili.com.base.domain.triage.TriageAssessment;
import dalili.com.base.domain.triage.TriageCalculator;
import dalili.com.base.domain.triage.TriageLevel;
import dalili.com.base.domain.user.model.ActorType;
import dalili.com.base.domain.user.model.Role;
import dalili.com.base.infra.audit.AuditService;
import dalili.com.base.interfaces.security.AuditGuard;
import dalili.com.base.repository.queue.QueueTicketRepository;
import dalili.com.base.repository.triage.TriageAssessmentRepository;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Runs the real TriageService, TriageCalculator and PolicyEscalationService
 * against in-memory substitutes. No database, Spring context or network.
 *
 * <p>REAL: TriageService, TriageCalculator, PolicyEscalationService, the rule
 * engine, the bundled policy YAML, AuditGuard and SessionContext.</p>
 *
 * <p>SUBSTITUTED: repositories (in-memory), AuditService (records event names),
 * PatientService (returns the synthetic patient) and QueueService (records the
 * level it is given).</p>
 *
 * <p>If a fix changes the TriageService constructor, this is the only file that
 * needs updating.</p>
 */
final class TriageServiceFixture implements AutoCloseable {

    private static final String BUNDLED = "policies/kenya-triage-policy-2026.02.yaml";
    private static final Path OVERRIDE = Path.of("data/policies/kenya-triage-policy-current.yaml");

    final List<String> auditEvents = new ArrayList<>();
    final TriageService service;
    TriageLevel levelSentToQueue;

    private final SessionContext session = new SessionContext();
    private final Map<UUID, Object> assessments = new HashMap<>();
    private final Map<UUID, Object> tickets = new HashMap<>();
    private Patient patient;

    TriageServiceFixture() {
        this(loadPolicy(LocalDate.now().plusDays(1), Clock.systemDefaultZone()));
    }

    TriageServiceFixture(PolicyEscalationService policy) {
        session.bind(UUID.randomUUID(), UUID.randomUUID(), "test-nurse", Role.NURSE, ActorType.STAFF, null);

        AuditService audit = new AuditService(null, null, session) {
            @Override
            public void record(String eventType, UUID patientId, String details) {
                auditEvents.add(eventType);
            }
        };
        AuditGuard guard = new AuditGuard(session, null);
        PatientService patients = new PatientService(null, audit, guard) {
            @Override
            public Patient findById(UUID patientId) {
                return patient;
            }
        };
        QueueService queue = new QueueService(null, null, null, patients, null, null, audit, guard, session, event -> {
        }) {
            @Override
            public QueueTicket updateTriageLevel(UUID ticketId, TriageLevel level, UUID assessmentId) {
                levelSentToQueue = level;
                return null;
            }
        };
        service = new TriageService(
                repository(TriageAssessmentRepository.class, assessments),
                repository(QueueTicketRepository.class, tickets),
                patients, queue, new TriageCalculator(), audit, guard, session, policy, event -> {
        });
    }

    /**
     * Loads the bundled policy with only its validity dates moved, so these tests
     * still check clinical rules after the bundled policy expires on 2027-01-01.
     * No clinical content is changed. Uses the real facility override path. If an
     * override file already exists, the test is skipped and the file is left alone.
     */
    static PolicyEscalationService loadPolicy(LocalDate expires, Clock clock) {
        assumeFalse(Files.exists(OVERRIDE), "A facility policy override exists. Not touching it.");
        try (InputStream in = TriageServiceFixture.class.getClassLoader().getResourceAsStream(BUNDLED)) {
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceFirst("(?m)^effective_date:.*$",
                            "effective_date: \"" + expires.minusYears(1) + "\"")
                    .replaceFirst("(?m)^expires_date:.*$",
                            "expires_date: \"" + expires + "\"");
            Files.createDirectories(OVERRIDE.getParent());
            try {
                Files.writeString(OVERRIDE, yaml);
                PolicyEscalationService policy = new PolicyEscalationService(clock);
                policy.init();
                return policy;
            } finally {
                Files.deleteIfExists(OVERRIDE);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Registers a synthetic patient and starts an assessment. */
    TriageAssessment begin(int ageMonths, Patient.Sex sex, String chiefComplaint) {
        patient = Patient.register("SYNTHETIC-0001", "Synthetic", "Patient",
                LocalDate.now().minusMonths(ageMonths), sex);
        setId(patient, UUID.randomUUID());

        QueueTicket ticket = QueueTicket.create(patient.getId(), "T-001",
                QueueTicket.QueueCategory.values()[0], PriorityModifier.values()[0],
                chiefComplaint, "test");
        UUID ticketId = UUID.randomUUID();
        setId(ticket, ticketId);
        tickets.put(ticketId, ticket);

        return service.beginAssessment(ticketId, chiefComplaint);
    }

    @Override
    public void close() {
        session.clear();
    }

    // ---- input helpers -------------------------------------------------

    static TriageService.VitalsInput noVitals() {
        return vitals(null, null, null, null, null, null, null);
    }

    static TriageService.VitalsInput heartRate(int bpm) {
        return vitals(null, bpm, null, null, null, null, null);
    }

    static TriageService.VitalsInput respiratoryRate(int perMinute) {
        return vitals(null, null, null, null, perMinute, null, null);
    }

    static TriageService.VitalsInput temperature(String celsius) {
        return vitals(new BigDecimal(celsius), null, null, null, null, null, null);
    }

    static TriageService.VitalsInput oxygenSaturation(int percent) {
        return vitals(null, null, null, null, null, percent, null);
    }

    static TriageService.VitalsInput bloodPressure(int systolic, int diastolic) {
        return vitals(null, null, systolic, diastolic, null, null, null);
    }

    static TriageService.VitalsInput consciousness(TriageAssessment.ConsciousnessLevel level) {
        return vitals(null, null, null, null, null, null, level);
    }

    private static TriageService.VitalsInput vitals(
            BigDecimal temp, Integer hr, Integer sbp, Integer dbp, Integer rr, Integer spo2,
            TriageAssessment.ConsciousnessLevel avpu) {
        return new TriageService.VitalsInput(temp, hr, sbp, dbp, rr, spo2, null, null, null, null, avpu);
    }

    // ---- in-memory repository ------------------------------------------

    private static <T> T repository(Class<T> type, Map<UUID, Object> store) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> switch (method.getName()) {
                    case "save" -> {
                        Object entity = args[0];
                        if (getId(entity) == null) setId(entity, UUID.randomUUID());
                        store.put(getId(entity), entity);
                        yield entity;
                    }
                    case "findById" -> Optional.ofNullable(store.get((UUID) args[0]));
                    case "toString" -> "InMemory" + type.getSimpleName();
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(
                            "Not implemented in the test fixture: " + method);
                }));
    }

    private static UUID getId(Object entity) {
        try {
            return (UUID) idField(entity).get(entity);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void setId(Object entity, UUID id) {
        try {
            idField(entity).set(entity, id);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Field idField(Object entity) {
        try {
            Field field = entity.getClass().getDeclaredField("id");
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }
}
