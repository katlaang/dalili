package dalili.com.base.application.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * An expired triage policy must not stop the application from starting.
 *
 * <p>Uses the real facility override path, so the production loading code runs.
 * If an override file already exists, the test is skipped and the file is left
 * alone. Baseline on commit 613e52b: expiredPolicyDoesNotStopStartup fails.</p>
 *
 * <p>Once manual triage mode exists, add tests that an expired policy gives no
 * automated suggestion and that manual escalation still works.</p>
 */
@Tag("clinical-safety")
class PolicyExpiryTest {

    private static final String BUNDLED = "policies/kenya-triage-policy-2026.02.yaml";
    private static final Path OVERRIDE = Path.of("data/policies/kenya-triage-policy-current.yaml");

    private boolean created;

    @Test
    void currentPolicyStarts() throws IOException {
        writeOverrideExpiring(LocalDate.now().plusDays(30));
        PolicyEscalationService service = new PolicyEscalationService();

        assertDoesNotThrow(service::init);
        assertTrue(service.isReady());
    }

    @Test
    void expiredPolicyDoesNotStopStartup() throws IOException {
        writeOverrideExpiring(LocalDate.now().minusDays(1));

        assertDoesNotThrow(() -> new PolicyEscalationService().init());
    }

    @AfterEach
    void removeOverride() throws IOException {
        if (created) Files.deleteIfExists(OVERRIDE);
    }

    private void writeOverrideExpiring(LocalDate date) throws IOException {
        assumeFalse(Files.exists(OVERRIDE), "A facility policy override exists. Not touching it.");
        String yaml;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(BUNDLED)) {
            assertNotNull(in, "Bundled policy not found");
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        yaml = yaml.replaceFirst("(?m)^effective_date:.*$",
                        "effective_date: \"" + LocalDate.now().minusYears(1) + "\"")
                .replaceFirst("(?m)^expires_date:.*$", "expires_date: \"" + date + "\"");
        Files.createDirectories(OVERRIDE.getParent());
        Files.writeString(OVERRIDE, yaml);
        created = true;
    }
}
