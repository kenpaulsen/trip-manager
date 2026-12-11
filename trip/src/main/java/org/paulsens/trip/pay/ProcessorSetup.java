package org.paulsens.trip.pay;

import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.paulsens.trip.model.ProcessorType;

/**
 * The setup checklist of one payment processor config: which steps it has, in order, and how far each is. The
 * processor page draws it, so an organization admin sees what is set, what is missing and what comes next.
 *
 * <p>The steps follow the setup guides ({@code admin/help/stripe.xhtml}, {@code paypal.xhtml}): name and type, the
 * TEST keys (and for Stripe the test webhook), the LIVE keys (and live webhook), then Go live. Each key set always
 * talks to its own endpoints ({@link KeySet}); the mode only says which set travelers' payments use. So the live
 * keys can be pasted and tested while the config is still in Sandbox mode, and Go live is its own step: locked
 * (LATER) until the live steps are done, DONE once the mode is LIVE. Nothing here knows whether Stripe has verified
 * the account; live keys being pasted is the proof that it has.
 *
 * <p>Pure: the caller supplies what is stored (the secrets as {@code SecretHints} masks, never the secrets), so
 * this does no I/O and is tested on its own.
 *
 * @param steps            the steps in order, the first TODO one marked NEXT.
 * @param travelersBlocked the config is enabled but the key set travelers' payments use now (TEST under Sandbox,
 *                         LIVE under Live) is incomplete, so trips that use it cannot take a traveler's payment yet.
 * @param testKeyWrongMode a Stripe key in the test set is a LIVE-mode key: it counts as missing, and the page
 *                         says why.
 * @param liveKeyWrongMode a Stripe key in the live set is a TEST-mode key (a {@code pk_test_} key pasted there,
 *                         say): Stripe would refuse every payment with it, so it counts as missing.
 * @param testKeyMalformed a Stripe key in the test set carries no mode at all (cut short, or a PayPal id left
 *                         from a type change): missing too, but with its own warning, since it is no key of the
 *                         other mode and replacing it is the fix.
 * @param liveKeyMalformed the same for the live set.
 * @param live             the config's mode is LIVE.
 */
public record ProcessorSetup(List<Step> steps, boolean travelersBlocked, boolean testKeyWrongMode,
        boolean liveKeyWrongMode, boolean testKeyMalformed, boolean liveKeyMalformed, boolean live) {
    public static final String BASICS = "basics";
    public static final String TEST_KEYS = "testKeys";
    public static final String TEST_WEBHOOK = "testWebhook";
    public static final String LIVE_KEYS = "liveKeys";
    public static final String LIVE_WEBHOOK = "liveWebhook";
    public static final String GO_LIVE = "goLive";
    public static final String WALLETS = "wallets";

    /** How far one step is. */
    public enum State {
        /** Everything the step asks for is stored (Go live: the config is live). */
        DONE,
        /** The first step still to do: the page opens it. */
        NEXT,
        /** Still to do, after the NEXT one. */
        TODO,
        /** Cannot be done until earlier steps are (Go live before the live keys and webhook). */
        LATER,
        /** Worth doing, never required (wallet registration, which nothing records). */
        OPTIONAL
    }

    /**
     * One step.
     *
     * @param id    one of the id constants above.
     * @param state how far it is.
     */
    public record Step(String id, State state) {
    }

    /**
     * What one key set holds, as the page may know it.
     *
     * @param pub        the public id (Stripe publishable key, PayPal client id), or null.
     * @param secretHint the stored API secret's {@code SecretHints} mask, or null when none is stored.
     * @param hook       whether the set's Stripe webhook signing secret is stored.
     */
    public record SetState(String pub, String secretHint, boolean hook) {
        /** Nothing stored. */
        public static final SetState NONE = new SetState(null, null, false);
    }

    public ProcessorSetup {
        steps = List.copyOf(steps);
    }

    /**
     * Works out the checklist.
     *
     * @param type    the processor type, or null before one is picked (then only {@code basics}).
     * @param mode    the config's mode; null counts as SANDBOX, the model's own default.
     * @param label   its label.
     * @param test    what the TEST set holds.
     * @param live    what the LIVE set holds.
     * @param enabled whether the config is enabled.
     * @return the checklist, never null.
     */
    public static ProcessorSetup of(final ProcessorType type, final ProcessorMode mode, final String label,
            final SetState test, final SetState live, final boolean enabled) {
        final List<Step> steps = new ArrayList<>();
        final boolean stripe = type == ProcessorType.STRIPE;
        final boolean isLive = mode == ProcessorMode.LIVE;
        // A Stripe key carries its mode in its prefix, and StripeProcessor refuses one of the other mode: a key
        // that would be refused is no key at all here, or a config could read ready yet take no payment.
        final boolean testWrong = stripe && wrongMode(test, true);
        final boolean liveWrong = stripe && wrongMode(live, false);
        final boolean testBad = stripe && malformed(test);
        final boolean liveBad = stripe && malformed(live);
        final boolean testKeys = complete(test) && !testWrong && !testBad;
        final boolean liveKeys = complete(live) && !liveWrong && !liveBad;
        // Filled in counts, saved or not: a new Stripe config's first Save is refused without a publishable key,
        // and the step that key goes in must then be the one that opens, not the name step again.
        steps.add(new Step(BASICS, doneIf(type != null && !blank(label))));
        final boolean needsKeys = type != null && type != ProcessorType.FAKE;
        if (needsKeys) {
            steps.add(new Step(TEST_KEYS, doneIf(testKeys)));
            if (stripe) {
                steps.add(new Step(TEST_WEBHOOK, doneIf(test.hook())));
            }
            steps.add(new Step(LIVE_KEYS, doneIf(liveKeys)));
            if (stripe) {
                steps.add(new Step(LIVE_WEBHOOK, doneIf(live.hook())));
            }
            final boolean liveReady = liveKeys && (!stripe || live.hook());
            steps.add(new Step(GO_LIVE, isLive ? State.DONE : liveReady ? State.TODO : State.LATER));
            if (stripe) {
                steps.add(new Step(WALLETS, State.OPTIONAL));
            }
        }
        final int next = firstTodo(steps);
        if (next >= 0) {
            steps.set(next, new Step(steps.get(next).id(), State.NEXT));
        }
        final boolean inUse = isLive ? liveKeys : testKeys;
        return new ProcessorSetup(steps, enabled && needsKeys && !inUse, testWrong, liveWrong, testBad, liveBad,
                isLive);
    }

    private static boolean complete(final SetState set) {
        return !blank(set.pub()) && set.secretHint() != null;
    }

    /**
     * A Stripe key of the set (the publishable key, or the secret by its mask's prefix) carries the OTHER mode's
     * marker. A key with neither marker is {@link #malformed}, not this.
     */
    private static boolean wrongMode(final SetState set, final boolean testMode) {
        final String other = testMode ? StripeProcessor.LIVE_MARKER : StripeProcessor.TEST_MARKER;
        return contains(set.pub(), other) || contains(set.secretHint(), other);
    }

    /**
     * A Stripe key of the set carries no mode marker at all. A secret too short to show any of ({@code ""}) is not
     * judged: its mask says nothing.
     */
    private static boolean malformed(final SetState set) {
        return unmarked(set.pub()) || unmarked(set.secretHint());
    }

    private static boolean contains(final String key, final String marker) {
        return !blank(key) && key.contains(marker);
    }

    private static boolean unmarked(final String key) {
        return !blank(key) && !key.contains(StripeProcessor.TEST_MARKER) && !key.contains(StripeProcessor.LIVE_MARKER);
    }

    /** The named step's state as its enum name, or "" for a step this type does not have (EL-friendly). */
    public String state(final String id) {
        return steps.stream().filter(s -> s.id().equals(id)).map(s -> s.state().name()).findFirst().orElse("");
    }

    /** Whether this type has the named step. */
    public boolean has(final String id) {
        return steps.stream().anyMatch(s -> s.id().equals(id));
    }

    /** The named step's 1-based position, or 0 when this type lacks it. */
    public int number(final String id) {
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).id().equals(id)) {
                return i + 1;
            }
        }
        return 0;
    }

    /** The NEXT step's id, or null when nothing is left to do now. */
    public String current() {
        return steps.stream().filter(s -> s.state() == State.NEXT).map(Step::id).findFirst().orElse(null);
    }

    /** Required steps done. */
    public int done() {
        return (int) steps.stream().filter(s -> s.state() == State.DONE).count();
    }

    /** Required steps, the optional ones left out. */
    public int total() {
        return (int) steps.stream().filter(s -> s.state() != State.OPTIONAL).count();
    }

    /** Every required step is done. */
    public boolean ready() {
        return done() == total();
    }

    /** Whether Go live may be pressed: the live steps are done and the config is not live yet. */
    public boolean goLiveReady() {
        final String state = state(GO_LIVE);
        return "TODO".equals(state) || "NEXT".equals(state);
    }

    /**
     * The number of the key step for the set travelers' payments use now (Test keys under Sandbox, Live keys under
     * Live), where the travelers-blocked note points; 0 when there is none.
     */
    public int blockedKeysNumber() {
        return number(live ? LIVE_KEYS : TEST_KEYS);
    }

    private static State doneIf(final boolean done) {
        return done ? State.DONE : State.TODO;
    }

    private static int firstTodo(final List<Step> steps) {
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).state() == State.TODO) {
                return i;
            }
        }
        return -1;
    }

    private static boolean blank(final String s) {
        return s == null || s.isBlank();
    }
}
