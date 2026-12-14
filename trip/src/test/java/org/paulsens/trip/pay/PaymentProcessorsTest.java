package org.paulsens.trip.pay;

import com.stripe.param.PaymentIntentCreateParams;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.security.ProcessorSecrets;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

public class PaymentProcessorsTest {

    @Test
    public void fakeAndUnbuiltTypesResolveHonestly() {
        assertTrue(PaymentProcessors.forConfig(config(ProcessorType.FAKE), false) instanceof FakeProcessor);
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> PaymentProcessors.forConfig(config(ProcessorType.ZEFFY), false));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> PaymentProcessors.forConfig(null, false));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> PaymentProcessors.forConfig(new PaymentProcessorConfig(), false));
    }

    /** Local mode: a Stripe config on the stand-in's keys pays through the inline fake, never Stripe. */
    @Test
    public void aStripeConfigOnTheLocalStandInPaysThroughTheInlineFake() {
        final PaymentProcessorConfig config = config(ProcessorType.STRIPE);
        assertTrue(ProcessorSecrets.getInstance().put(config.getId().getValue(),
                Map.of("clientSecretSandbox", "sk_test_fake1")));
        assertTrue(PaymentProcessors.forConfig(config, true) instanceof FakeProcessor);
    }

    @Test
    public void payPalBuildsFromConfigAndSecretAndIsMemoized() {
        final PaymentProcessorConfig config = config(ProcessorType.PAYPAL);
        // Local mode: the secret store is the in-memory map, so a test can stage credentials.
        assertTrue(ProcessorSecrets.getInstance().put(config.getId().getValue(),
                Map.of("clientSecret", "live-secret", "clientSecretSandbox", "sb-secret")));

        final PaymentProcessor live = PaymentProcessors.forConfig(config, false);
        assertEquals(live.type(), ProcessorType.PAYPAL);
        assertTrue(live == PaymentProcessors.forConfig(config, false),
                "Same (config, version, sandbox) reuses the built client");
        assertTrue(live != PaymentProcessors.forConfig(config, true),
                "The sandbox toggle builds against the sandbox credential set");

        config.setVersion(config.getVersion() + 1);
        assertTrue(live != PaymentProcessors.forConfig(config, false),
                "A config edit (version bump) rebuilds -- credential rotation without restart");
        assertEquals(live.cancel("ORDER-1"), PaymentProcessor.OrderState.UNKNOWN,
                "these credentials cannot ask PayPal anything, and that is never read as 'released'");
    }

    /** The method types a built Stripe processor's intents exclude, by Stripe's name. */
    private static List<String> excluded(final PaymentProcessor processor) {
        return ((StripeProcessor) processor).excludedTypes().stream()
                .map(PaymentIntentCreateParams.ExcludedPaymentMethodType::getValue).toList();
    }

    @Test
    public void stripeBuildsFromThePublishableKeyAndSecretKeyAndChecksTheirMode() {
        final PaymentProcessorConfig config = config(ProcessorType.STRIPE);
        config.getPublicConfig().put("clientId", "pk_live_1");
        config.getSandboxPublicConfig().put("clientId", "pk_test_1");
        assertTrue(ProcessorSecrets.getInstance().put(config.getId().getValue(),
                Map.of("clientSecret", "sk_live_1", "clientSecretSandbox", "sk_test_1")));

        final PaymentProcessor live = PaymentProcessors.forConfig(config, false);
        assertEquals(live.type(), ProcessorType.STRIPE);
        assertTrue(live instanceof StripeProcessor);
        assertTrue(live == PaymentProcessors.forConfig(config, false), "memoized per config/version/sandbox");
        assertTrue(live != PaymentProcessors.forConfig(config, true), "the sandbox toggle builds on the test keys");
        // Stripe's dashboard alone decides what is offered: only the methods not priced yet are excluded.
        assertTrue(excluded(live).containsAll(List.of("amazon_pay", "cashapp")), "hidden until priced");
        assertFalse(excluded(live).contains("affirm"), "priced, so the dashboard decides");
        assertFalse(excluded(live).contains("us_bank_account"));
        final PaymentProcessorConfig noBank = config(ProcessorType.STRIPE);
        noBank.getPublicConfig().put("clientId", "pk_live_9");
        noBank.setMethods(new HashMap<>(Map.of("us_bank_account",
                new PaymentProcessorConfig.MethodSetting(false, null, null, null))));
        assertTrue(ProcessorSecrets.getInstance().put(noBank.getId().getValue(), Map.of("clientSecret", "sk_live_9")));
        assertFalse(excluded(PaymentProcessors.forConfig(noBank, false)).contains("us_bank_account"),
                "an older config's stored switch is not read");

        final PaymentProcessorConfig mixed = config(ProcessorType.STRIPE);
        mixed.getSandboxPublicConfig().put("clientId", "pk_test_2");
        assertTrue(ProcessorSecrets.getInstance().put(mixed.getId().getValue(),
                Map.of("clientSecretSandbox", "sk_live_2")));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> PaymentProcessors.forConfig(mixed, true));

        // The live set is always live keys, whatever the mode: a test key left there from the old two-pass setup
        // (where a SANDBOX-mode config's primary set took test keys) is refused, never used.
        final PaymentProcessorConfig sandboxMode = config(ProcessorType.STRIPE);
        sandboxMode.setMode(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        sandboxMode.getPublicConfig().put("clientId", "pk_test_3");
        assertTrue(ProcessorSecrets.getInstance().put(sandboxMode.getId().getValue(),
                Map.of("clientSecret", "sk_test_3")));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> PaymentProcessors.forConfig(sandboxMode, false));
    }

    @Test
    public void missingCredentialsRefuseLoudly() {
        final PaymentProcessorConfig config = config(ProcessorType.PAYPAL);
        config.getPublicConfig().clear();    // no client id, and no stored secret for this fresh id
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> PaymentProcessors.forConfig(config, false));
    }

    private static PaymentProcessorConfig config(final ProcessorType type) {
        return PaymentProcessorConfig.builder()
                .orgId(org.paulsens.trip.model.Organization.Id.newInstance())
                .label("Test").type(type)
                .mode(PaymentProcessorConfig.ProcessorMode.LIVE)
                .publicConfig(new java.util.HashMap<>(Map.of("clientId", "live-id")))
                .sandboxPublicConfig(new java.util.HashMap<>(Map.of("clientId", "sb-id")))
                .version(1L)
                .build();
    }

    /** OFFLINE is a payment recorded by hand: it has no processor to build, ping or configure. */
    @org.testng.annotations.Test
    public void anOfflinePaymentHasNoProcessor() {
        final org.paulsens.trip.model.PaymentProcessorConfig offline = org.paulsens.trip.model.PaymentProcessorConfig
                .builder().type(org.paulsens.trip.model.ProcessorType.OFFLINE).build();
        org.testng.Assert.assertThrows(PaymentProcessor.ProcessorException.class,
                () -> PaymentProcessors.forConfig(offline, false));
        org.testng.Assert.assertEquals(new ProcessorPing().ping(offline, false, null),
                "An offline payment has no processor to test.");
        org.testng.Assert.assertFalse(org.paulsens.trip.model.ProcessorType.configurableTypes()
                .contains(org.paulsens.trip.model.ProcessorType.OFFLINE));
        org.testng.Assert.assertFalse(org.paulsens.trip.model.ProcessorType.OFFLINE.isConfigurable());
        org.testng.Assert.assertTrue(org.paulsens.trip.model.ProcessorType.STRIPE.isConfigurable());
        org.testng.Assert.assertFalse(new org.paulsens.trip.action.OrgCommands().getProcessorTypes()
                .contains("OFFLINE"), "an org can never set one up");
        org.testng.Assert.assertFalse(org.paulsens.trip.model.ProcessorType.ZEFFY.isConfigurable(),
                "not offered until it is built");
        org.testng.Assert.assertFalse(new org.paulsens.trip.action.OrgCommands().getProcessorTypes()
                .contains("ZEFFY"), "the processor page's type picker");
    }
}
