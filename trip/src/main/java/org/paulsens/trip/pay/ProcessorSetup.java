package org.paulsens.trip.pay;

import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.paulsens.trip.model.ProcessorType;

/**
 * The setup checklist of one payment processor config: which steps it has, in order, and how far each is. The
 * processor page draws it, so an organization admin sees what is set, what is missing and what comes next.
 *
 * <p>The steps follow the setup guides ({@code admin/help/stripe.xhtml}, {@code paypal.xhtml}): name and mode,
 * the sandbox (test) keys, for Stripe the sandbox webhook, then the primary keys and webhook. Travelers' payments
 * always use the PRIMARY set; the mode only decides whether that set talks to the live or the test endpoints
 * ({@code PaymentProcessors}). So under {@link ProcessorMode#LIVE} a Stripe config waits on Stripe verifying the
 * account before its live keys exist (a {@code verify} step, and the primary steps are LATER until then), while
 * under {@link ProcessorMode#SANDBOX} the primary set takes test keys and every step can be done now.
 *
 * <p>Pure: the caller supplies which secrets are stored, so this does no I/O and is tested on its own.
 *
 * @param steps            the steps in order, the first TODO one marked NEXT.
 * @param travelersBlocked the config is enabled but its primary key or secret is missing, so trips that use it
 *                         cannot take a traveler's payment yet.
 * @param liveKeyWrongMode a Stripe primary publishable key is stored for the other mode (a {@code pk_test_} key
 *                         under Mode Live, a {@code pk_live_} key under Mode Sandbox): Stripe refuses every
 *                         payment with it, so it counts as missing and the page says why.
 * @param sandboxKeyWrongMode the Stripe sandbox publishable key is not a {@code pk_test_} key.
 */
public record ProcessorSetup(List<Step> steps, boolean travelersBlocked, boolean liveKeyWrongMode,
        boolean sandboxKeyWrongMode) {
    public static final String BASICS = "basics";
    public static final String SANDBOX_KEYS = "sandboxKeys";
    public static final String SANDBOX_WEBHOOK = "sandboxWebhook";
    public static final String VERIFY = "verify";
    public static final String LIVE_KEYS = "liveKeys";
    public static final String LIVE_WEBHOOK = "liveWebhook";
    public static final String WALLETS = "wallets";

    /** How far one step is. */
    public enum State {
        /** Everything the step asks for is stored. */
        DONE,
        /** The first step still to do: the page opens it. */
        NEXT,
        /** Still to do, after the NEXT one. */
        TODO,
        /** Waiting on the processor (Stripe verifying the account); nothing to do here. */
        WAITING,
        /** Cannot be done until a WAITING step is over. */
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

    public ProcessorSetup {
        steps = List.copyOf(steps);
    }

    /**
     * Works out the checklist.
     *
     * @param type          the processor type, or null before one is picked (then only {@code basics}).
     * @param mode          the config's mode; null counts as SANDBOX, the model's own default.
     * @param label         its label.
     * @param livePub       the primary set's public id (Stripe publishable key, PayPal client id).
     * @param sandboxPub    the sandbox set's public id.
     * @param liveSecret    whether the primary secret is stored.
     * @param sandboxSecret whether the sandbox secret is stored.
     * @param liveHook      whether the primary webhook signing secret is stored (Stripe).
     * @param sandboxHook   whether the sandbox webhook signing secret is stored (Stripe).
     * @param enabled       whether the config is enabled.
     * @return the checklist, never null.
     */
    public static ProcessorSetup of(final ProcessorType type, final ProcessorMode mode, final String label,
            final String livePub, final String sandboxPub, final boolean liveSecret,
            final boolean sandboxSecret, final boolean liveHook, final boolean sandboxHook, final boolean enabled) {
        final List<Step> steps = new ArrayList<>();
        final boolean stripe = type == ProcessorType.STRIPE;
        // A Stripe key carries its mode in its prefix, and StripeProcessor refuses one of the other mode: a key
        // that would be refused is no key at all here, or a config could read ready yet take no payment.
        final boolean liveWrong = stripe && wrongMode(livePub, mode != ProcessorMode.LIVE);
        final boolean sandboxWrong = stripe && wrongMode(sandboxPub, true);
        // Filled in counts, saved or not: a new Stripe config's first Save is refused without a publishable key,
        // and the step that key goes in must then be the one that opens, not the name step again.
        steps.add(new Step(BASICS, doneIf(type != null && !blank(label))));
        final boolean liveKeys = !blank(livePub) && !liveWrong && liveSecret;
        if (stripe) {
            steps.add(new Step(SANDBOX_KEYS, doneIf(!blank(sandboxPub) && !sandboxWrong && sandboxSecret)));
            steps.add(new Step(SANDBOX_WEBHOOK, doneIf(sandboxHook)));
            // Live keys appear in the Stripe dashboard only once Stripe has verified the account; a live key
            // pasted is the proof it has. A test key left in the primary set from Mode Sandbox is no such proof,
            // and neither is the secret stored beside it. Under SANDBOX mode the primary set holds test keys:
            // nothing to wait on.
            final boolean waitsOnStripe = mode == ProcessorMode.LIVE
                    && (liveWrong || (blank(livePub) && !liveSecret));
            if (mode == ProcessorMode.LIVE) {
                steps.add(new Step(VERIFY, waitsOnStripe ? State.WAITING : State.DONE));
            }
            final State notYet = waitsOnStripe ? State.LATER : State.TODO;
            steps.add(new Step(LIVE_KEYS, liveKeys ? State.DONE : notYet));
            steps.add(new Step(LIVE_WEBHOOK, liveHook ? State.DONE : notYet));
            steps.add(new Step(WALLETS, State.OPTIONAL));
        } else if (type != null && type != ProcessorType.FAKE) {
            steps.add(new Step(SANDBOX_KEYS, doneIf(!blank(sandboxPub) && sandboxSecret)));
            steps.add(new Step(LIVE_KEYS, doneIf(liveKeys)));
        }
        final int next = firstTodo(steps);
        if (next >= 0) {
            steps.set(next, new Step(steps.get(next).id(), State.NEXT));
        }
        final boolean needsKeys = type != null && type != ProcessorType.FAKE;
        return new ProcessorSetup(steps, enabled && needsKeys && !liveKeys, liveWrong, sandboxWrong);
    }

    private static boolean wrongMode(final String key, final boolean testMode) {
        return !blank(key) && StripeProcessor.keyModeProblem(key, testMode, "publishable") != null;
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

    /** Nothing to do now, but a step waits on the processor. */
    public boolean waiting() {
        return current() == null && steps.stream().anyMatch(s -> s.state() == State.WAITING);
    }

    /** Every required step is done. */
    public boolean ready() {
        return done() == total();
    }

    /** The number of the primary key step, where the travelers-blocked note points (0 when there is none). */
    public int liveKeysNumber() {
        return number(LIVE_KEYS);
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
