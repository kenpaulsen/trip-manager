package org.paulsens.trip.pay;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.OptionalLong;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.ProcessorType;

/**
 * One payment processor integration, instantiated per {@code PaymentProcessorConfig} (credentials injected
 * at construction -- never process-global env vars, which cannot be multi-tenant). Two shapes share the
 * SPI: REDIRECT (PayPal, the fake) -- create an order, send the payer to {@code approvalUrl}, capture on
 * return -- and INLINE (Stripe) -- create a PaymentIntent and hand its client secret to the page's Payment
 * Element or the apps' PaymentSheet, which confirm it in place; the "capture" is then a verification read.
 * A future record-only kind (Zeffy) simply never answers a capture.
 */
public interface PaymentProcessor {

    ProcessorType type();

    /**
     * Creates the processor-side order for {@code payment.getTotalChargedCents()} and answers where to send
     * the payer. Throws {@link ProcessorException} on refusal -- the caller surfaces it, nothing is charged.
     */
    CreatedOrder createOrder(Payment payment, String description, String returnUrl, String cancelUrl);

    /**
     * Verifies and captures the approved order. MUST answer {@link CaptureResult.Status#COMPLETED} only for
     * a verified, completed capture with a real capture id and amount -- a parse failure or a non-completed
     * order is FAILED/PENDING, never a $0 success (the mir2026 gap this interface exists to close).
     */
    CaptureResult capture(String orderRef);

    /**
     * {@link #capture(String)} for a payment that does or does not wait for its fee ({@code waitForFee}: the payer
     * covers fees, so the credit follows the processor's fee). A processor that posts its fee with the charge
     * answers the same either way, the default.
     */
    default CaptureResult capture(final String orderRef, final boolean waitForFee) {
        return capture(orderRef);
    }

    /**
     * Gives up an order the payer walked away from (page Cancel, "Change amounts", the admin's Abandon), and
     * answers where the order stands afterwards. The caller marks its row CANCELLED only on
     * {@link OrderState#OPEN}: the processor released the order, or never held anything for it. Every other
     * answer means it was NOT canceled, because the processor already has the payer's money
     * ({@link OrderState#PAID}), is moving it ({@link OrderState#SETTLING}, a bank debit in flight cannot be
     * recalled), or could not be asked ({@link OrderState#UNKNOWN}). Until 2026-11 this answered nothing and
     * the row was canceled first, so an abandoned bank debit that later cleared left money with no ledger row.
     * Never throws. The default is the answer of a kind with nothing to release and nothing in flight.
     */
    default OrderState cancel(final String orderRef) {
        return OrderState.OPEN;
    }

    /** Where an order stands at the processor when we ask to give it up (see {@link #cancel}). */
    enum OrderState {
        /** Nothing accepted from the payer: released, or never there. Safe to cancel our row. */
        OPEN,
        /** The payer's method was accepted and the money is in flight (a bank debit). */
        SETTLING,
        /** The processor has the money. */
        PAID,
        /** The processor could not be asked right now. */
        UNKNOWN
    }

    /**
     * How much of a captured order the processor has REFUNDED so far (cumulative, cents), re-read from the
     * processor rather than trusted from any event. Empty = unknown right now (the processor could not be
     * reached, or this kind has no refund read), which a caller treats as "ask again later", never as zero.
     * The default is the "no refund read" answer every redirect processor gives today.
     */
    default OptionalLong refundedCents(final String orderRef) {
        return OptionalLong.empty();
    }

    /**
     * The processor's own fee on a captured order (cents), re-read from the processor: Stripe may post it after the
     * charge succeeded (asynchronous capture), and announces it with {@code charge.updated}. Empty = not known right
     * now (not posted yet, the processor could not be reached, or this kind has no fee read), never zero. The default
     * is the "no fee read" answer of every redirect processor.
     */
    default OptionalLong feeCents(final String orderRef) {
        return OptionalLong.empty();
    }

    /**
     * Re-prices a not-yet-confirmed order (the payer picked a payment method whose fee differs, so the
     * grossed-up total changed). Only the amount changes: the methods offered stay whatever the processor's
     * dashboard decides, so nothing here stops a card from paying a bank-priced total. That case is held at
     * capture instead (docs/payments.md, "A method at another method's price is held at capture"). Answers
     * {@link Repriced#UNSUPPORTED} when this kind has no re-pricing (a redirect processor, whose amount is final
     * once the payer is sent off). Throws
     * {@link ProcessorException} when the processor refused or could not be reached, so the caller keeps the
     * old total rather than showing a figure the processor will not charge.
     */
    default Repriced reprice(final String orderRef, final long cents) {
        return Repriced.UNSUPPORTED;
    }

    /**
     * The web pages' pick on step 1 (docs/payments.md, "Step 1 lists Stripe's methods"; the owner, 2026-12-14):
     * the order re-priced to {@code cents} AND narrowed to {@code keepTypes}, every other method the processor could
     * offer excluded, so step 2's form shows only the method picked. A later pick narrows again from scratch (the
     * exclusions are replaced, never added to), so going back to step 1 needs nothing undone. Same answers and
     * throws as {@link #reprice}.
     */
    default Repriced narrow(final String orderRef, final long cents, final Collection<String> keepTypes) {
        return Repriced.UNSUPPORTED;
    }

    /**
     * The method types the processor's account has on for a new payment, or null when this kind does not say (the
     * default: PayPal and the redirect fake). The amounts step prices its fee range over them before any payment
     * exists ({@code PayFeeRange}); step 1 still lists what the started payment offers. Never throws.
     */
    default List<String> enabledTypes() {
        return null;
    }

    /** What a {@link #reprice} did. */
    enum Repriced {
        /** This kind of processor cannot re-price an order. */
        UNSUPPORTED,
        /** The order carries the new amount. */
        REPRICED
    }

    /**
     * The processor order reference plus HOW the payer completes it: {@code approvalUrl} for a redirect
     * processor, {@code inline} for one whose UI runs inside our page or app. Exactly one is non-null.
     */
    record CreatedOrder(String orderRef, String approvalUrl, Inline inline) {
        /** A redirect-shaped order (the original two-argument form every redirect processor uses). */
        public CreatedOrder(final String orderRef, final String approvalUrl) {
            this(orderRef, approvalUrl, null);
        }

        public static CreatedOrder redirect(final String orderRef, final String approvalUrl) {
            return new CreatedOrder(orderRef, approvalUrl, null);
        }

        /** A Stripe-shaped inline order: the page loads Stripe.js from Stripe (never self-hosted, per Stripe). */
        public static CreatedOrder inline(final String orderRef, final String publishableKey,
                final String clientSecret) {
            return new CreatedOrder(orderRef, null, new Inline(publishableKey, clientSecret, Inline.STRIPE_JS));
        }

        /** An inline order whose browser script is {@code scriptUrl}; null = the page's local fake. */
        public static CreatedOrder inline(final String orderRef, final String publishableKey,
                final String clientSecret, final String scriptUrl) {
            return new CreatedOrder(orderRef, null, new Inline(publishableKey, clientSecret, scriptUrl));
        }

        /** An inline order and the method types the processor says it offers for it ({@link Inline#offeredTypes}). */
        public static CreatedOrder inline(final String orderRef, final String publishableKey,
                final String clientSecret, final String scriptUrl, final List<String> offeredTypes) {
            return new CreatedOrder(orderRef, null,
                    new Inline(publishableKey, clientSecret, scriptUrl, offeredTypes));
        }

        public boolean isInline() {
            return inline != null;
        }

        /**
         * What an in-page / in-app payment UI needs: the account's publishable key, the intent's client
         * secret, and the browser script that mounts the form. Neither key is a secret in the API-key sense
         * (both are designed to reach the browser), but the client secret is still per-payment and must only
         * go to the payer who started it. {@code offeredTypes} is what the processor says it offers for the order
         * (Stripe's computed {@code payment_method_types}: the methods on in the organization's dashboard that this
         * amount and currency allow, less the ones excluded), null when it did not say.
         */
        public record Inline(String publishableKey, String clientSecret, String scriptUrl, List<String> offeredTypes) {
            public static final String STRIPE_JS = "https://js.stripe.com/v3/";

            /** An order whose processor did not say what it offers. */
            public Inline(final String publishableKey, final String clientSecret, final String scriptUrl) {
                this(publishableKey, clientSecret, scriptUrl, null);
            }
        }
    }

    /**
     * The capture outcome. {@code grossCents} is the processor-verified captured amount;
     * {@code actualFeeCents} is present when the processor reported its fee (often absent in sandboxes).
     *
     * <p>PENDING has two meanings, told apart by {@code captureId}: with a reference, the payer's payment
     * method was ACCEPTED and settlement is outstanding (a bank debit in flight -- nothing more is needed
     * from the payer, the webhook finishes it); with none, the payer simply has not finished at the
     * processor yet (approved but uncaptured, or the form is still open) and may retry.
     *
     * <p>{@code paidBy} is what the processor says paid: the kind of method ("card", "us_bank_account", "klarna",
     * {@link #methodType()}) with a card's brand and last four or a bank's name and last four, or null when it does not
     * say. The kind is what tells a method that paid another method's price; the rest is the receipt's "Paid with".
     *
     * <p>{@code next} is set only on a PENDING with no reference, when the processor said WHY nothing was
     * accepted yet: the payer owes a step (verify a bank account), the payer did not finish, or the method was
     * declined after the return. A PENDING with no reference and no {@code next} means the processor could not
     * be asked (or a redirect kind has not captured yet): check again.
     */
    record CaptureResult(Status status, String captureId, long grossCents, OptionalLong actualFeeCents,
            Payment.PaidBy paidBy, NextStep next) {
        public enum Status {
            COMPLETED, ALREADY_CAPTURED, PENDING, FAILED
        }

        /** A result from a processor that does not say which kind of method paid (every redirect kind). */
        public CaptureResult(final Status status, final String captureId, final long grossCents,
                final OptionalLong actualFeeCents) {
            this(status, captureId, grossCents, actualFeeCents, null, null);
        }

        /** A result that names the method that paid, with no step owed. */
        public CaptureResult(final Status status, final String captureId, final long grossCents,
                final OptionalLong actualFeeCents, final String methodType) {
            this(status, captureId, grossCents, actualFeeCents, Payment.PaidBy.ofType(methodType), null);
        }

        /** The processor's name for the kind of method that paid, or null when it does not say. */
        public String methodType() {
            return paidBy == null ? null : paidBy.type();
        }

        public static CaptureResult failed() {
            return new CaptureResult(Status.FAILED, null, 0L, OptionalLong.empty());
        }

        /** @param reference the processor's id for the in-flight payment, or null when nothing was accepted yet. */
        public static CaptureResult pending(final String reference) {
            return new CaptureResult(Status.PENDING, reference, 0L, OptionalLong.empty());
        }

        /** Nothing accepted yet, and the processor says why (see the class javadoc). */
        public static CaptureResult waiting(final NextStep next) {
            return new CaptureResult(Status.PENDING, null, 0L, OptionalLong.empty(), null, next);
        }

        /** Whether this is the "accepted, settling" flavor of PENDING (see the class javadoc). */
        public boolean isSettling() {
            return status == Status.PENDING && captureId != null && !captureId.isBlank();
        }
    }

    /**
     * Why a payment the processor holds is not accepted yet, as the processor says it right now. The verification
     * URL is read fresh on every capture and never stored: the processor owns it, and a stored copy could outlive
     * it.
     *
     * @param kind what the payer faces
     * @param url where the payer takes the step (a bank verification page), or null
     * @param depositsBy when the verification deposits should have arrived, or null
     * @param microdepositType the processor's kind of verification deposit ({@code descriptor_code} or
     *         {@code amounts}), or null
     * @param declineMessage the processor's own words for a decline, or null
     */
    record NextStep(Kind kind, String url, LocalDate depositsBy, String microdepositType,
            String declineMessage) {
        /** What the payer faces. */
        public enum Kind {
            /** Verify the bank account with the small deposits the processor sends. */
            VERIFY_BANK,
            /** The payer left a step unfinished (an abandoned bank check, a form never confirmed). */
            UNFINISHED,
            /** The method was declined after the payer came back; nothing was charged. */
            DECLINED
        }

        public static NextStep verifyBank(final String url, final LocalDate depositsBy,
                final String microdepositType) {
            return new NextStep(Kind.VERIFY_BANK, url, depositsBy, microdepositType, null);
        }

        public static NextStep unfinished() {
            return new NextStep(Kind.UNFINISHED, null, null, null, null);
        }

        public static NextStep declined(final String message) {
            return new NextStep(Kind.DECLINED, null, null, null, message);
        }
    }

    /** A processor refusal with a payer-safe message. */
    class ProcessorException extends RuntimeException {
        public ProcessorException(final String message) {
            super(message);
        }

        public ProcessorException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }
}
