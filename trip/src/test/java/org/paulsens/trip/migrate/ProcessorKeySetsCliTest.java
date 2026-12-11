package org.paulsens.trip.migrate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.paulsens.trip.security.ProcessorSecrets;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The key-set migration's command line end to end on one config: plan writes the snapshot once, apply and cleanup
 * honor --dry-run, verify reads the snapshot back, and an unreadable payment secret stops everything first.
 */
public class ProcessorKeySetsCliTest {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    @Test
    public void theCommandsRunInOrderOnTheSnapshot() throws IOException {
        final PaymentProcessorConfig cfg = ProcessorKeySetsMigrationTest.stripe(ProcessorMode.SANDBOX, "pk_test_cli1",
                "");
        ProcessorKeySetsMigrationTest.secrets(cfg, "clientSecret", "sk_test_cliclicliclicli1");
        final List<PaymentProcessorConfig> saved = new ArrayList<>();
        final ProcessorKeySetsCli cli = cli(new ProcessorKeySetsMigration(() -> List.of(cfg),
                ProcessorSecrets.getInstance(), saved::add), true);
        final Path dir = Files.createTempDirectory("keysets");
        final Path plan = dir.resolve("plan.json");

        assertEquals(cli.run(new String[] {"plan", "--out", plan.toString()}), 0);
        assertTrue(Files.exists(plan));
        assertTrue(text().contains("MOVE"), text());
        assertFalse(text().contains("cliclicli"), "a secret is never printed: " + text());
        assertEquals(cli.run(new String[] {"plan", "--out", plan.toString()}), 1, "never over the first plan");

        assertEquals(cli.run(new String[] {"apply", "--dry-run"}), 0);
        assertTrue(saved.isEmpty(), "a dry run saves nothing");
        assertEquals(cli.run(new String[] {"apply"}), 0);
        assertEquals(saved.size(), 1);
        assertEquals(cli.run(new String[] {"cleanup", "--snapshot", plan.toString(), "--dry-run"}), 0);
        assertEquals(cli.run(new String[] {"cleanup", "--snapshot", plan.toString()}), 0);
        assertEquals(cli.run(new String[] {"verify", "--snapshot", plan.toString()}), 0, text());
        assertTrue(text().contains("Verified"), text());
        assertEquals(cli.run(new String[] {"verify", "--snapshot", dir.resolve("missing.json").toString()}), 1);
    }

    @Test
    public void anUnreadableSecretStopsEveryCommandFirst() {
        final List<PaymentProcessorConfig> saved = new ArrayList<>();
        final ProcessorKeySetsCli cli = cli(new ProcessorKeySetsMigration(() -> {
            throw new AssertionError("no config is read");
        }, ProcessorSecrets.getInstance(), saved::add), false);
        assertEquals(cli.run(new String[] {"apply"}), 1);
        assertTrue(text().contains("could not be read"), text());
        assertTrue(saved.isEmpty());
    }

    @Test
    public void theRealReaderAndSaverGoThroughTheDao() {
        final Organization org = TenancyFixtures.org("keysets-cli");
        final PaymentProcessorConfig cfg = ProcessorKeySetsMigrationTest.stripe(ProcessorMode.SANDBOX, "pk_test_dao1",
                "");
        cfg.setOrgId(org.getId());
        assertTrue(ProcessorKeySetsCli.save(cfg));
        assertTrue(ProcessorKeySetsCli.allConfigs().stream().anyMatch(c -> c.getId().equals(cfg.getId())));
        assertFalse(ProcessorKeySetsCli.save(new PaymentProcessorConfig()), "a refused save is false, not thrown");
    }

    private ProcessorKeySetsCli cli(final ProcessorKeySetsMigration migration, final boolean readable) {
        return new ProcessorKeySetsCli(migration, () -> readable, new PrintStream(bytes, true,
                StandardCharsets.UTF_8));
    }

    private String text() {
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
