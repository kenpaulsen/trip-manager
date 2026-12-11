package org.paulsens.trip.pay;

import java.util.List;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.ProcessorSetup.SetState;
import org.paulsens.trip.pay.ProcessorSetup.State;
import org.paulsens.trip.pay.ProcessorSetup.Step;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The processor page's setup checklist, one case per row of its rule: which steps each type has, in order, and
 * when each is done, still to do, or not possible yet. The test set and the live set are each always their own
 * mode's keys; the mode only says which one travelers use, and moves only through Go live.
 */
public class ProcessorSetupTest {
    private static final SetState TEST_KEYS = new SetState("pk_test_1", "sk_test_…abcd", false);
    private static final SetState TEST_ALL = new SetState("pk_test_1", "sk_test_…abcd", true);
    private static final SetState LIVE_KEYS = new SetState("pk_live_1", "sk_live_…wxyz", false);
    private static final SetState LIVE_ALL = new SetState("pk_live_1", "sk_live_…wxyz", true);

    /**
     * The state that prompted the redesign (CFPW, 2026-12): a Stripe config in Sandbox mode with its test keys
     * and test webhook in. Travelers pay with the test keys, so nobody is blocked; the live keys are next, entered
     * while still in Sandbox, and Go live stays locked until they and the live webhook are in.
     */
    @Test
    public void stripeRehearsingInSandboxNextTakesItsLiveKeys() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                TEST_ALL, SetState.NONE, true);
        assertEquals(s.steps(), List.of(
                new Step(ProcessorSetup.BASICS, State.DONE),
                new Step(ProcessorSetup.TEST_KEYS, State.DONE),
                new Step(ProcessorSetup.TEST_WEBHOOK, State.DONE),
                new Step(ProcessorSetup.LIVE_KEYS, State.NEXT),
                new Step(ProcessorSetup.LIVE_WEBHOOK, State.TODO),
                new Step(ProcessorSetup.GO_LIVE, State.LATER),
                new Step(ProcessorSetup.WALLETS, State.OPTIONAL)));
        assertEquals(s.current(), ProcessorSetup.LIVE_KEYS);
        assertFalse(s.travelersBlocked(), "under Sandbox travelers use the complete test set");
        assertFalse(s.goLiveReady());
        assertFalse(s.live());
        assertEquals(s.done(), 3);
        assertEquals(s.total(), 6, "wallets is optional");
        assertFalse(s.ready());
    }

    /** Test keys are entered ONCE: with only them in, the next step is the test webhook, and travelers can pay. */
    @Test
    public void stripeWithTestKeysOnlyNextConnectsTheTestWebhook() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                TEST_KEYS, SetState.NONE, true);
        assertEquals(s.current(), ProcessorSetup.TEST_WEBHOOK);
        assertFalse(s.travelersBlocked());
        assertEquals(s.blockedKeysNumber(), 2, "the test keys step is number 2");
    }

    /** The live steps done, still in Sandbox: Go live is the next step, and pressing it is allowed. */
    @Test
    public void theLiveStepsDoneMakeGoLiveNext() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                TEST_ALL, LIVE_ALL, true);
        assertEquals(s.current(), ProcessorSetup.GO_LIVE);
        assertTrue(s.goLiveReady());
        final ProcessorSetup noHook = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                TEST_ALL, LIVE_KEYS, true);
        assertEquals(noHook.state(ProcessorSetup.GO_LIVE), "LATER", "Stripe needs its live webhook first");
        assertEquals(noHook.current(), ProcessorSetup.LIVE_WEBHOOK);
    }

    /** Live and complete: every counted step is done, the list says Ready, and Go live cannot be pressed again. */
    @Test
    public void aLiveCompleteStripeConfigIsReady() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe",
                TEST_ALL, LIVE_ALL, true);
        assertTrue(s.ready());
        assertTrue(s.live());
        assertNull(s.current());
        assertEquals(s.state(ProcessorSetup.GO_LIVE), "DONE");
        assertFalse(s.goLiveReady());
        assertFalse(s.travelersBlocked());
        assertEquals(s.state(ProcessorSetup.WALLETS), "OPTIONAL");
    }

    /** Under Live, the live set is what travelers use: missing live keys block them, the test set does not help. */
    @Test
    public void underLiveTravelersNeedTheLiveSet() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe",
                TEST_ALL, SetState.NONE, true);
        assertTrue(s.travelersBlocked());
        assertEquals(s.blockedKeysNumber(), 4, "the note points to the Live keys step");
        assertFalse(ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe", TEST_ALL, SetState.NONE,
                false).travelersBlocked(), "a disabled config blocks nobody");
    }

    /**
     * A Stripe key of the other mode is no key: StripeProcessor would refuse it, so it counts as missing and the page
     * says why. That holds for the publishable key and for the secret, judged by its mask's prefix.
     */
    @Test
    public void aStripeKeyOfTheOtherModeCountsAsMissing() {
        final ProcessorSetup testInLive = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                TEST_ALL, new SetState("pk_test_1", "sk_test_…abcd", true), true);
        assertTrue(testInLive.liveKeyWrongMode());
        assertEquals(testInLive.state(ProcessorSetup.LIVE_KEYS), "NEXT");
        assertEquals(testInLive.state(ProcessorSetup.GO_LIVE), "LATER");

        final ProcessorSetup liveSecretInTest = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX,
                "Stripe", new SetState("pk_test_1", "sk_live_…abcd", true), SetState.NONE, true);
        assertTrue(liveSecretInTest.testKeyWrongMode(), "the secret's mask names its mode");
        assertTrue(liveSecretInTest.travelersBlocked());
        assertFalse(liveSecretInTest.liveKeyWrongMode());

        assertFalse(ProcessorSetup.of(ProcessorType.PAYPAL, ProcessorMode.SANDBOX, "PayPal",
                new SetState("id", "…abcd", false), new SetState("pk_test_1", "…wxyz", false), true)
                .liveKeyWrongMode(), "PayPal credentials carry no mode");
    }

    /**
     * A Stripe key with no mode at all (cut short, or a PayPal id left from a type change) counts as missing with its
     * own warning, never as a key of the other mode (review F5): replacing it is the fix, not waiting or swapping.
     */
    @Test
    public void aMalformedStripeKeyIsMissingNotOfTheOtherMode() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe", TEST_ALL,
                new SetState("AbC123", "sk_live_…abcd", true), true);
        assertTrue(s.liveKeyMalformed());
        assertFalse(s.liveKeyWrongMode());
        assertFalse(s.testKeyMalformed());
        assertEquals(s.state(ProcessorSetup.LIVE_KEYS), "NEXT");
        assertTrue(s.travelersBlocked(), "under Live, travelers have no usable key");

        final ProcessorSetup cut = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                new SetState("pk_lvie_1", "…abcd", true), SetState.NONE, true);
        assertTrue(cut.testKeyMalformed(), "a cut-short key, and a secret whose mask has no kind");
        assertFalse(cut.testKeyWrongMode());
        assertFalse(ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                new SetState("pk_test_1", "", true), SetState.NONE, true).testKeyMalformed(),
                "a secret too short to show its kind is not judged");
    }

    /** A new config opens at its name; once named and typed, at the test keys. No type, no key steps. */
    @Test
    public void aNewConfigStartsAtItsNameThenItsTestKeys() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, " ",
                SetState.NONE, SetState.NONE, false);
        assertEquals(s.current(), ProcessorSetup.BASICS);
        assertEquals(ProcessorSetup.of(ProcessorType.STRIPE, null, "Stripe", SetState.NONE, SetState.NONE, false)
                .current(), ProcessorSetup.TEST_KEYS, "a null mode is Sandbox");
        final ProcessorSetup untyped = ProcessorSetup.of(null, null, "Stripe", SetState.NONE, SetState.NONE, true);
        assertEquals(untyped.steps(), List.of(new Step(ProcessorSetup.BASICS, State.NEXT)));
        assertFalse(untyped.travelersBlocked(), "no type, nothing to pay with yet, nobody to block");
        assertEquals(untyped.number(ProcessorSetup.LIVE_KEYS), 0);
        assertEquals(untyped.state(ProcessorSetup.LIVE_KEYS), "");
    }

    /** PayPal: no webhook and no wallets, so Test keys, Live keys, Go live. */
    @Test
    public void payPalHasKeysAndGoLiveOnly() {
        final SetState testSet = new SetState("sb_id", "…abcd", false);
        final SetState liveSet = new SetState("live_id", "…wxyz", false);
        final ProcessorSetup half = ProcessorSetup.of(ProcessorType.PAYPAL, ProcessorMode.SANDBOX, "PayPal",
                testSet, SetState.NONE, true);
        assertEquals(half.steps(), List.of(
                new Step(ProcessorSetup.BASICS, State.DONE),
                new Step(ProcessorSetup.TEST_KEYS, State.DONE),
                new Step(ProcessorSetup.LIVE_KEYS, State.NEXT),
                new Step(ProcessorSetup.GO_LIVE, State.LATER)));
        assertFalse(half.has(ProcessorSetup.TEST_WEBHOOK));
        assertTrue(ProcessorSetup.of(ProcessorType.PAYPAL, ProcessorMode.SANDBOX, "PayPal", testSet, liveSet, true)
                .goLiveReady(), "PayPal goes live on its keys alone");
        final ProcessorSetup live = ProcessorSetup.of(ProcessorType.PAYPAL, ProcessorMode.LIVE, "PayPal",
                SetState.NONE, liveSet, true);
        assertFalse(live.ready(), "the test keys are still a step");
        assertFalse(live.travelersBlocked());
        assertEquals(ProcessorSetup.of(ProcessorType.ZEFFY, ProcessorMode.SANDBOX, "Zeffy", SetState.NONE,
                SetState.NONE, false).current(), ProcessorSetup.TEST_KEYS, "Zeffy is PayPal-shaped");
    }

    /** The local-mode fake needs no credentials: a saved one is ready and blocks nobody. */
    @Test
    public void theFakeProcessorIsReadyOnceSaved() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.FAKE, ProcessorMode.SANDBOX, "Test",
                SetState.NONE, SetState.NONE, true);
        assertEquals(s.steps(), List.of(new Step(ProcessorSetup.BASICS, State.DONE)));
        assertTrue(s.ready());
        assertFalse(s.travelersBlocked());
    }

    /** One rule for which set a payment uses: the toggle or Sandbox mode means TEST; a stamp beats the mode. */
    @Test
    public void theKeySetRule() {
        final PaymentProcessorConfig sandbox = config(ProcessorMode.SANDBOX);
        final PaymentProcessorConfig live = config(ProcessorMode.LIVE);
        assertEquals(KeySet.forStart(false, sandbox), KeySet.TEST, "travelers under Sandbox use the test keys");
        assertEquals(KeySet.forStart(false, live), KeySet.LIVE);
        assertEquals(KeySet.forStart(true, live), KeySet.TEST, "the payments admin's sandbox toggle");
        final Payment stamped = new Payment();
        stamped.setTestKeys(true);
        assertEquals(KeySet.of(stamped, live), KeySet.TEST, "made with the test keys, finished with them");
        final Payment legacy = new Payment();
        assertEquals(KeySet.of(legacy, live), KeySet.LIVE, "an unstamped payment: the old rule, current mode");
        assertEquals(KeySet.of(legacy, sandbox), KeySet.TEST);
        live.getSandboxPublicConfig().put("clientId", "pk_test_9");
        assertEquals(KeySet.TEST.publicId(live), "pk_test_9");
        assertNull(KeySet.LIVE.publicId(null));
        assertEquals(KeySet.LIVE.webhookField(), "webhookSecret");
        assertEquals(KeySet.TEST.secretField(), "clientSecretSandbox");
    }

    private static PaymentProcessorConfig config(final ProcessorMode mode) {
        return PaymentProcessorConfig.builder().type(ProcessorType.STRIPE).mode(mode).build();
    }
}
