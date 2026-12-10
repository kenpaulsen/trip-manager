package org.paulsens.trip.pay;

import java.util.List;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.ProcessorSetup.State;
import org.paulsens.trip.pay.ProcessorSetup.Step;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The processor page's setup checklist, one case per row of its rule: which steps each type has, in order, and
 * when each is done, still to do, waiting on Stripe or not possible yet.
 */
public class ProcessorSetupTest {

    /**
     * The state that prompted the checklist (CFPW, 2026-12): a Stripe config in Sandbox mode with only the
     * sandbox keys in. The next step is the sandbox webhook, and under Sandbox mode the primary set takes test keys,
     * so nothing waits on Stripe: those steps are plain TODO, and travelers cannot pay through it yet.
     */
    @Test
    public void stripeInSandboxModeWithSandboxKeysOnlyNextConnectsTheSandboxWebhook() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                "", "pk_test_1", false, true, false, false, true);
        assertEquals(s.steps(), List.of(
                new Step(ProcessorSetup.BASICS, State.DONE),
                new Step(ProcessorSetup.SANDBOX_KEYS, State.DONE),
                new Step(ProcessorSetup.SANDBOX_WEBHOOK, State.NEXT),
                new Step(ProcessorSetup.LIVE_KEYS, State.TODO),
                new Step(ProcessorSetup.LIVE_WEBHOOK, State.TODO),
                new Step(ProcessorSetup.WALLETS, State.OPTIONAL)));
        assertEquals(s.current(), ProcessorSetup.SANDBOX_WEBHOOK);
        assertFalse(s.has(ProcessorSetup.VERIFY), "Sandbox mode waits on nothing");
        assertTrue(s.travelersBlocked());
        assertEquals(s.done(), 2);
        assertEquals(s.total(), 5, "wallets are optional");
        assertEquals(s.liveKeysNumber(), 4);
        assertFalse(s.waiting());
    }

    /** The guide's path: Mode Live before Stripe has verified the account, so the live steps wait on it. */
    @Test
    public void stripeInLiveModeBeforeVerificationWaitsForStripe() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe",
                null, "pk_test_1", false, true, false, false, true);
        assertEquals(s.state(ProcessorSetup.SANDBOX_WEBHOOK), "NEXT");
        assertEquals(s.state(ProcessorSetup.VERIFY), "WAITING");
        assertEquals(s.state(ProcessorSetup.LIVE_KEYS), "LATER");
        assertEquals(s.state(ProcessorSetup.LIVE_WEBHOOK), "LATER");
        assertEquals(s.number(ProcessorSetup.VERIFY), 4);
        assertFalse(s.waiting(), "there is still a step to do now");

        final ProcessorSetup hooked = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe",
                null, "pk_test_1", false, true, false, true, true);
        assertNull(hooked.current(), "nothing to do until Stripe verifies the account");
        assertTrue(hooked.waiting());
        assertFalse(hooked.ready());
    }

    /** A live key pasted is the proof Stripe verified the account: the live steps become plain to-dos. */
    @Test
    public void aLiveKeyEndsTheWaitOnStripe() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe",
                "pk_live_1", "pk_test_1", false, true, false, true, true);
        assertEquals(s.state(ProcessorSetup.VERIFY), "DONE");
        assertEquals(s.current(), ProcessorSetup.LIVE_KEYS, "the live secret key is still missing");
        assertEquals(s.state(ProcessorSetup.LIVE_WEBHOOK), "TODO");
        assertTrue(s.travelersBlocked());
    }

    @Test
    public void aFullySetStripeConfigIsReady() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE, "Stripe",
                "pk_live_1", "pk_test_1", true, true, true, true, true);
        assertNull(s.current());
        assertTrue(s.ready());
        assertFalse(s.waiting());
        assertFalse(s.travelersBlocked());
        assertEquals(s.state(ProcessorSetup.WALLETS), "OPTIONAL");
        assertEquals(s.done(), s.total());
    }

    /**
     * A Stripe key of the other mode is no key: Stripe refuses every payment with it. Test keys left in the primary
     * set after switching to Mode Live do not prove Stripe verified the account, and a live key under Mode Sandbox
     * (or in the sandbox set) does not finish its step either.
     */
    @Test
    public void aStripeKeyOfTheOtherModeCountsAsMissing() {
        final ProcessorSetup testKeysUnderLive = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.LIVE,
                "Stripe", "pk_test_1", "pk_test_1", true, true, true, true, true);
        assertEquals(testKeysUnderLive.state(ProcessorSetup.VERIFY), "WAITING");
        assertEquals(testKeysUnderLive.state(ProcessorSetup.LIVE_KEYS), "LATER");
        assertTrue(testKeysUnderLive.travelersBlocked());
        assertTrue(testKeysUnderLive.liveKeyWrongMode());
        assertFalse(testKeysUnderLive.ready());

        final ProcessorSetup liveKeysUnderSandbox = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX,
                "Stripe", "pk_live_1", "pk_live_2", true, true, true, true, true);
        assertEquals(liveKeysUnderSandbox.current(), ProcessorSetup.SANDBOX_KEYS);
        assertEquals(liveKeysUnderSandbox.state(ProcessorSetup.LIVE_KEYS), "TODO");
        assertTrue(liveKeysUnderSandbox.travelersBlocked());
        assertTrue(liveKeysUnderSandbox.liveKeyWrongMode());
        assertTrue(liveKeysUnderSandbox.sandboxKeyWrongMode());

        final ProcessorSetup right = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe",
                "pk_test_1", "pk_test_2", true, true, true, true, true);
        assertTrue(right.ready());
        assertFalse(right.liveKeyWrongMode());
        assertFalse(right.sandboxKeyWrongMode());
        assertFalse(ProcessorSetup.of(ProcessorType.PAYPAL, ProcessorMode.LIVE, "PayPal", "pk_test_1", "x", true,
                true, false, false, true).liveKeyWrongMode(), "only Stripe keys carry a mode");
    }

    /**
     * A new config the page has not saved yet: the name step is next until a label and type are in; then the
     * sandbox keys, because a Stripe config's first Save is refused without a publishable key.
     */
    @Test
    public void aNewConfigStartsAtItsNameThenItsSandboxKeys() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, " ",
                null, null, false, false, false, false, false);
        assertEquals(s.current(), ProcessorSetup.BASICS, "no label yet");
        assertEquals(s.state(ProcessorSetup.SANDBOX_KEYS), "TODO");
        assertFalse(s.travelersBlocked(), "a disabled config blocks nobody");
        assertEquals(ProcessorSetup.of(ProcessorType.STRIPE, ProcessorMode.SANDBOX, "Stripe", null, null, false,
                false, false, false, false).current(), ProcessorSetup.SANDBOX_KEYS);

        final ProcessorSetup untyped = ProcessorSetup.of(null, null, "Stripe", null, null, false, false, false,
                false, false);
        assertEquals(untyped.steps(), List.of(new Step(ProcessorSetup.BASICS, State.NEXT)),
                "no type picked yet: only the name step");
        assertEquals(untyped.state(ProcessorSetup.LIVE_KEYS), "", "a step the type lacks reads blank in EL");
        assertEquals(untyped.number(ProcessorSetup.LIVE_KEYS), 0);
    }

    @Test
    public void payPalHasNoWebhookAndNothingToWaitOn() {
        final ProcessorSetup half = ProcessorSetup.of(ProcessorType.PAYPAL, ProcessorMode.LIVE, "PayPal",
                null, "sb_id", false, true, false, false, true);
        assertEquals(half.steps(), List.of(
                new Step(ProcessorSetup.BASICS, State.DONE),
                new Step(ProcessorSetup.SANDBOX_KEYS, State.DONE),
                new Step(ProcessorSetup.LIVE_KEYS, State.NEXT)));
        assertTrue(half.travelersBlocked());

        final ProcessorSetup full = ProcessorSetup.of(ProcessorType.PAYPAL, ProcessorMode.SANDBOX, "PayPal",
                "live_id", "sb_id", true, true, false, false, true);
        assertTrue(full.ready());
        assertFalse(full.travelersBlocked());
        assertEquals(ProcessorSetup.of(ProcessorType.ZEFFY, ProcessorMode.LIVE, "Zeffy", null, null, false,
                false, false, false, false).current(), ProcessorSetup.SANDBOX_KEYS, "Zeffy is PayPal-shaped");
    }

    /** The local-mode fake needs no credentials: a saved one is ready and blocks nobody. */
    @Test
    public void theFakeProcessorIsReadyOnceSaved() {
        final ProcessorSetup s = ProcessorSetup.of(ProcessorType.FAKE, ProcessorMode.SANDBOX, "Test",
                null, null, false, false, false, false, true);
        assertEquals(s.steps(), List.of(new Step(ProcessorSetup.BASICS, State.DONE)));
        assertTrue(s.ready());
        assertFalse(s.travelersBlocked());
    }
}
