package dalili.com.base.application.service;

import dalili.com.base.ambient.session.SessionContext;
import dalili.com.base.domain.user.model.ActorType;
import dalili.com.base.domain.user.model.Role;
import dalili.com.base.infra.audit.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Warns before the triage policy expires and audits that automated triage is off.
 * Runs at startup and shortly after midnight. Never extends a policy.
 */
@Component
public class PolicyExpiryMonitor {

    private static final Logger log = LoggerFactory.getLogger(PolicyExpiryMonitor.class);

    private final PolicyEscalationService policyEscalationService;
    private final AuditService auditService;
    private final SessionContext sessionContext;

    public PolicyExpiryMonitor(
            PolicyEscalationService policyEscalationService,
            AuditService auditService,
            SessionContext sessionContext
    ) {
        this.policyEscalationService = policyEscalationService;
        this.auditService = auditService;
        this.sessionContext = sessionContext;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "0 5 0 * * *")
    public void checkPolicy() {
        PolicyEscalationService.PolicyStatus status = policyEscalationService.status();
        if (!status.automatedTriageActive()) {
            log.error(status.message());
            auditAsSystem(status.message());
        } else if (status.expiringSoon()) {
            log.warn(status.message());
        }
    }

    private void auditAsSystem(String details) {
        sessionContext.bind(UUID.randomUUID(), UUID.randomUUID(), "SYSTEM", Role.SYSTEM, ActorType.SYSTEM, null);
        try {
            auditService.record("TRIAGE_AUTOMATION_OFF", null, details);
        } catch (RuntimeException e) {
            // Care must continue even if this entry fails. Each manual triage is audited too.
            log.error("Could not audit that automated triage is off", e);
        } finally {
            sessionContext.clear();
        }
    }
}
