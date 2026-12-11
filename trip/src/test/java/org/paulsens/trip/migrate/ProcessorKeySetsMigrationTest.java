package org.paulsens.trip.migrate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.security.ProcessorSecrets;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The key-set migration on in-memory configs and the local secret store: what apply copies, what a conflict holds
 * back, what cleanup clears, and that verify sees only the migration's own changes. Every config id is fresh, so
 * the shared local store holds nothing of another test's.
 */
public class ProcessorKeySetsMigrationTest {
    private static final ProcessorSecrets SECRETS = ProcessorSecrets.getInstance();

    /**
     * CFPW's shape: Sandbox mode, the same test keys in both sets, the webhook secret only in the primary set. Apply
     * fills the test set (writing nothing the old build reads differently), a second apply writes nothing, cleanup
     * clears the primary set, and verify passes; a LIVE-mode config and a PayPal config with no primary are untouched.
     */
    @Test
    public void theUsualShapeMovesAndCleansUp() {
        final PaymentProcessorConfig cfpw = stripe(ProcessorMode.SANDBOX, "pk_test_same", "pk_test_same");
        secrets(cfpw, "clientSecret", "sk_test_samesamesame1", "clientSecretSandbox", "sk_test_samesamesame1",
                "webhookSecret", "whsec_primary_endpoint");
        final PaymentProcessorConfig live = stripe(ProcessorMode.LIVE, "pk_live_1", "pk_test_1");
        secrets(live, "clientSecret", "sk_live_untouched1234", "webhookSecret", "whsec_live_untouched");
        final PaymentProcessorConfig emptyPayPal = config(ProcessorType.PAYPAL, ProcessorMode.SANDBOX, "", "sb");
        final List<PaymentProcessorConfig> saved = new ArrayList<>();
        final ProcessorKeySetsMigration migration = migration(saved, cfpw, live, emptyPayPal);

        final ProcessorKeySetsMigration.Plan plan = migration.plan();
        assertEquals(plan.conflicts(), 0);
        assertEquals(verdict(plan, cfpw), "MOVE");
        assertEquals(verdict(plan, live), "LIVE_MODE");
        assertEquals(verdict(plan, emptyPayPal), "NOTHING");
        final String printed = String.join("\n", plan.lines());
        assertFalse(printed.contains("whsec_primary_endpoint") || printed.contains("sk_live_untouched1234"),
                "the plan never prints a secret");
        assertTrue(printed.contains("whsec_…oint"), printed);

        assertEquals(migration.apply(Map.of(), true).status(), 0);
        assertNull(SECRETS.get(id(cfpw)).get("webhookSecretSandbox"), "a dry run writes nothing");
        assertEquals(migration.apply(Map.of(), false).status(), 0);
        assertEquals(SECRETS.get(id(cfpw)).get("webhookSecretSandbox"), "whsec_primary_endpoint");
        assertEquals(SECRETS.get(id(cfpw)).get("webhookSecret"), "whsec_primary_endpoint", "apply only adds");
        assertTrue(saved.isEmpty(), "the publishable keys were already equal: no row write");
        assertEquals(migration.apply(Map.of(), false).lines().get(0), id(cfpw) + ": secrets already in place",
                "idempotent");
        assertEquals(migration.verify(plan.snapshot()).status(), 0);

        assertEquals(migration.cleanup(plan.snapshot(), Map.of(), false).status(), 0);
        assertEquals(cfpw.getPublicConfig().get("clientId"), "", "the primary set is live-only now");
        assertNull(SECRETS.get(id(cfpw)).get("clientSecret"));
        assertNull(SECRETS.get(id(cfpw)).get("webhookSecret"));
        assertEquals(SECRETS.get(id(cfpw)).get("clientSecretSandbox"), "sk_test_samesamesame1");
        assertEquals(SECRETS.get(id(live)).get("clientSecret"), "sk_live_untouched1234", "LIVE mode untouched");
        assertEquals(SECRETS.get(id(live)).get("webhookSecret"), "whsec_live_untouched");
        assertEquals(migration.verify(plan.snapshot()).status(), 0, String.join("\n",
                migration.verify(plan.snapshot()).lines()));
    }

    /**
     * Different values in the two sets: apply refuses, writing nothing anywhere, until the config is named. Named
     * {@code =live}, the travelers' keys win and the line names the test endpoint to delete; named {@code =test},
     * the test set is kept and cleanup still clears the primary.
     */
    @Test
    public void aConflictWaitsForTheOwnersChoice() {
        final PaymentProcessorConfig a = stripe(ProcessorMode.SANDBOX, "pk_test_travelers", "pk_test_admins");
        secrets(a, "clientSecret", "sk_test_travelers12345", "webhookSecret", "whsec_travelers_hook",
                "webhookSecretSandbox", "whsec_admins_hook_xyz");
        final PaymentProcessorConfig other = stripe(ProcessorMode.SANDBOX, "pk_test_o", "");
        secrets(other, "clientSecret", "sk_test_other1234567");
        final List<PaymentProcessorConfig> saved = new ArrayList<>();
        final ProcessorKeySetsMigration migration = migration(saved, a, other);
        final ProcessorKeySetsMigration.Plan plan = migration.plan();
        assertEquals(plan.conflicts(), 1);

        final ProcessorKeySetsMigration.Outcome refused = migration.apply(Map.of(), false);
        assertEquals(refused.status(), 2);
        assertTrue(String.join("\n", refused.lines()).contains("REFUSED " + id(a)));
        assertNull(SECRETS.get(id(other)).get("clientSecretSandbox"), "nothing written, not even the clean one");

        final ProcessorKeySetsMigration.Outcome applied = migration.apply(
                Map.of(id(a), ProcessorKeySetsMigration.Prefer.LIVE), false);
        assertEquals(applied.status(), 0);
        assertEquals(a.getSandboxPublicConfig().get("clientId"), "pk_test_travelers");
        assertEquals(saved.size(), 2, "a's and other's publishable keys");
        assertEquals(SECRETS.get(id(a)).get("webhookSecretSandbox"), "whsec_travelers_hook");
        assertTrue(String.join("\n", applied.lines()).contains("replaces whsec_…_xyz: delete the Stripe"),
                String.join("\n", applied.lines()));
        assertEquals(SECRETS.get(id(other)).get("clientSecretSandbox"), "sk_test_other1234567");
        assertEquals(migration.verify(plan.snapshot()).status(), 0);
        assertEquals(migration.cleanup(plan.snapshot(), Map.of(), false).status(), 0);
        assertNull(SECRETS.get(id(a)).get("webhookSecret"));

        final PaymentProcessorConfig b = stripe(ProcessorMode.SANDBOX, "pk_test_travelers", "pk_test_admins");
        secrets(b, "clientSecret", "sk_test_travelers12345");
        final ProcessorKeySetsMigration keepTest = migration(new ArrayList<>(), b);
        final ProcessorKeySetsMigration.Plan planB = keepTest.plan();
        final Map<String, ProcessorKeySetsMigration.Prefer> test = Map.of(id(b), ProcessorKeySetsMigration.Prefer.TEST);
        assertEquals(keepTest.apply(test, false).status(), 0);
        assertEquals(b.getSandboxPublicConfig().get("clientId"), "pk_test_admins", "=test keeps the test set");
        assertEquals(SECRETS.get(id(b)).get("clientSecretSandbox"), "sk_test_travelers12345", "an empty field fills");
        keepTest.cleanup(planB.snapshot(), test, false);
        assertEquals(b.getPublicConfig().get("clientId"), "", "=test: the primary's other key is cleared");
    }

    /**
     * Cleanup touches only what is still as planned: a live key pasted since the plan (on the new page) or a value
     * changed since then stays; and a Stripe primary that already held a live key was never a MOVE at all.
     */
    @Test
    public void cleanupLeavesWhatChangedSinceThePlan() {
        final PaymentProcessorConfig c = config(ProcessorType.PAYPAL, ProcessorMode.SANDBOX, "pp_client", "");
        secrets(c, "clientSecret", "paypal-secret-abcdefgh");
        final PaymentProcessorConfig stagedLive = stripe(ProcessorMode.SANDBOX, "pk_live_staged", "pk_test_x");
        final ProcessorKeySetsMigration migration = migration(new ArrayList<>(), c, stagedLive);
        final ProcessorKeySetsMigration.Plan plan = migration.plan();
        assertEquals(verdict(plan, stagedLive), "LIVE_KEYS");
        migration.apply(Map.of(), false);
        assertEquals(c.getSandboxPublicConfig().get("clientId"), "pp_client", "PayPal moves by mode alone");

        SECRETS.put(id(c), Map.of("clientSecret", "a-new-live-paypal-secret"));
        assertEquals(migration.verify(plan.snapshot()).status(), 3, "a change the migration did not make");
        migration.cleanup(plan.snapshot(), Map.of(), false);
        assertEquals(SECRETS.get(id(c)).get("clientSecret"), "a-new-live-paypal-secret", "changed since: kept");
        assertEquals(c.getPublicConfig().get("clientId"), "", "the unchanged client id was settled and cleared");
        assertEquals(stagedLive.getPublicConfig().get("clientId"), "pk_live_staged");
    }

    @Test
    public void theCommandLineReadsItsChoices() {
        assertEquals(ProcessorKeySetsCli.prefer("a=live, b=TEST"), Map.of("a", ProcessorKeySetsMigration.Prefer.LIVE,
                "b", ProcessorKeySetsMigration.Prefer.TEST));
        assertTrue(ProcessorKeySetsCli.prefer(null).isEmpty());
        assertEquals(ProcessorKeySetsMigration.fingerprint(" x "), ProcessorKeySetsMigration.fingerprint("x"));
        assertEquals(ProcessorKeySetsMigration.fingerprint(null), "");
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        final ProcessorKeySetsCli cli = new ProcessorKeySetsCli(migration(new ArrayList<>()), () -> true,
                new java.io.PrintStream(bytes, true, java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(cli.run(new String[0]), 1);
        assertEquals(cli.run(new String[] {"apply", "--prefer", "nonsense"}), 1);
        assertEquals(cli.run(new String[] {"bogus"}), 1);
        assertEquals(cli.run(new String[] {"apply"}), 0, "nothing to move");
    }

    private static ProcessorKeySetsMigration migration(final List<PaymentProcessorConfig> saved,
            final PaymentProcessorConfig... configs) {
        return new ProcessorKeySetsMigration(() -> List.of(configs), SECRETS, saved::add);
    }

    @SuppressWarnings("unchecked")
    private static String verdict(final ProcessorKeySetsMigration.Plan plan, final PaymentProcessorConfig config) {
        return (String) ((Map<String, Map<String, Object>>) plan.snapshot().get("configs")).get(id(config))
                .get("verdict");
    }

    static PaymentProcessorConfig stripe(final ProcessorMode mode, final String livePub,
            final String testPub) {
        return config(ProcessorType.STRIPE, mode, livePub, testPub);
    }

    private static PaymentProcessorConfig config(final ProcessorType type, final ProcessorMode mode,
            final String livePub, final String testPub) {
        return PaymentProcessorConfig.builder().id(PaymentProcessorConfig.Id.from(UUID.randomUUID().toString()))
                .label(type + " " + mode).type(type).mode(mode)
                .publicConfig(new HashMap<>(Map.of("clientId", livePub)))
                .sandboxPublicConfig(new HashMap<>(Map.of("clientId", testPub))).build();
    }

    static void secrets(final PaymentProcessorConfig config, final String... pairs) {
        final Map<String, String> fields = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            fields.put(pairs[i], pairs[i + 1]);
        }
        assertTrue(SECRETS.put(id(config), fields));
    }

    private static String id(final PaymentProcessorConfig config) {
        return config.getId().getValue();
    }
}
