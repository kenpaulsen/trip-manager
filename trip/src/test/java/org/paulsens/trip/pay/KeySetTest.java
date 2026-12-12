package org.paulsens.trip.pay;

import java.util.HashMap;
import java.util.Map;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class KeySetTest {

    @Test
    public void aNewPaymentTakesTheTestSetUnlessTheConfigIsLiveAndTheToggleIsOff() {
        assertEquals(KeySet.forStart(false, config(ProcessorMode.LIVE)), KeySet.LIVE);
        assertEquals(KeySet.forStart(true, config(ProcessorMode.LIVE)), KeySet.TEST, "the admin's sandbox toggle");
        assertEquals(KeySet.forStart(false, config(ProcessorMode.SANDBOX)), KeySet.TEST, "travelers under Sandbox");
        assertEquals(KeySet.forStart(false, null), KeySet.TEST, "no config is never live");
    }

    @Test
    public void aStampBeatsTheConfigsCurrentMode() {
        final Payment started = new Payment();
        started.setTestKeys(Boolean.TRUE);
        assertEquals(KeySet.of(started, config(ProcessorMode.LIVE)), KeySet.TEST,
                "a payment begun under test keys finishes with them after Go live");
        started.setTestKeys(Boolean.FALSE);
        assertEquals(KeySet.of(started, config(ProcessorMode.SANDBOX)), KeySet.LIVE);
    }

    @Test
    public void anUnstampedPaymentFallsBackToTheRuleItStartedUnder() {
        final Payment legacy = new Payment();
        assertNull(legacy.getTestKeys());
        assertEquals(KeySet.of(legacy, config(ProcessorMode.LIVE)), KeySet.LIVE);
        assertEquals(KeySet.of(legacy, config(ProcessorMode.SANDBOX)), KeySet.TEST);
        legacy.setSandbox(true);
        assertEquals(KeySet.of(legacy, config(ProcessorMode.LIVE)), KeySet.TEST);
    }

    @Test
    public void eachSetNamesItsOwnFieldsAndPublicIds() {
        final PaymentProcessorConfig config = config(ProcessorMode.SANDBOX);
        config.setPublicConfig(new HashMap<>(Map.of("clientId", "pk_live_a")));
        config.setSandboxPublicConfig(new HashMap<>(Map.of("clientId", "pk_test_a")));
        assertEquals(KeySet.LIVE.publicId(config), "pk_live_a");
        assertEquals(KeySet.TEST.publicId(config), "pk_test_a");
        assertNull(KeySet.TEST.publicId(null));
        assertEquals(KeySet.TEST.secretField(), "clientSecretSandbox");
        assertEquals(KeySet.TEST.webhookField(), "webhookSecretSandbox");
        assertEquals(KeySet.LIVE.secretField(), "clientSecret");
        assertEquals(KeySet.LIVE.webhookField(), "webhookSecret");
        assertTrue(KeySet.of(true).isTest());
        assertFalse(KeySet.of(false).isTest());
        assertEquals(KeySet.named("TEST"), KeySet.TEST);
        assertEquals(KeySet.named("LIVE"), KeySet.LIVE);
        assertEquals(KeySet.named(null), KeySet.LIVE, "anything but TEST is the live set");
    }

    private static PaymentProcessorConfig config(final ProcessorMode mode) {
        final PaymentProcessorConfig config = new PaymentProcessorConfig();
        config.setMode(mode);
        return config;
    }

    /** Delete clears every field both sets keep, the account beside each key included. */
    @Test
    public void clearAllBlanksEveryStoredField() {
        final Map<String, String> cleared = KeySet.clearAll();
        assertEquals(cleared.size(), 6);
        assertTrue(cleared.values().stream().allMatch(String::isEmpty));
        assertTrue(cleared.containsKey(KeySet.TEST.accountField()) && cleared.containsKey(KeySet.LIVE.accountField()));
        assertFalse(KeySet.TEST.accountField().equals(KeySet.LIVE.accountField()));
    }
}
