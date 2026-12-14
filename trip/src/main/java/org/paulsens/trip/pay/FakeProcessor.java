package org.paulsens.trip.pay;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;

/**
 * The local-mode processor: drives the full page &rarr; approve &rarr; capture &rarr; ledger flow with zero
 * network, so webtests and laptop runs exercise the REAL payment machinery. Two shapes, picked per config:
 * REDIRECT (the default) sends the payer to {@code trip/fakeCheckout.xhtml}, which just bounces to the return
 * or cancel URL like PayPal; INLINE ({@code publicConfig.inline=true}) answers a client secret like Stripe,
 * and the page mounts {@code trip-js/fakeStripe.js} in place of Stripe.js. The fake checkout page doubles as
 * the fake processor's back end for the inline flow: "pay as bank" marks the order async (a settling PENDING,
 * what a US bank debit looks like) and "settle" is the stand-in for Stripe's webhook.
 *
 * <p>Orders live in a static map (one per JVM/webapp classloader, like the local photo store); fees mirror
 * PayPal so the math on screen is realistic.
 */
public final class FakeProcessor implements PaymentProcessor {
    /** orderRef -> the order as created; consulted at capture like a real processor would. */
    private static final Map<String, Order> ORDERS = new ConcurrentHashMap<>();
    /** The orders whose capture reports one cent less than the order was for (see {@link #captureShort}). */
    private static final Set<String> SHORT_CAPTURES = ConcurrentHashMap.newKeySet();
    /** The orders whose every cancel answers UNKNOWN (see {@link #refuseCancel}). */
    private static final Set<String> REFUSED_CANCELS = ConcurrentHashMap.newKeySet();
    /** The orders paid "with Klarna" (see {@link #markKlarna}). */
    private static final Set<String> KLARNA_ORDERS = ConcurrentHashMap.newKeySet();
    /** The orders paid with Link's own button (see {@link #markLink}). */
    private static final Set<String> LINK_ORDERS = ConcurrentHashMap.newKeySet();
    /** The orders whose processor fee comes in $3.00 over the fake's rate (see {@link #markHighFee}). */
    private static final Set<String> HIGH_FEE_ORDERS = ConcurrentHashMap.newKeySet();
    /** The orders whose next capture comes back with no fee yet (see {@link #markFeeLater}). */
    private static final Set<String> FEE_LATER_ORDERS = ConcurrentHashMap.newKeySet();
    /** What a high-fee order's fee is over the rate: a foreign card's 1.5% on $200, near enough. */
    static final long HIGH_FEE_EXTRA_CENTS = 300L;

    /**
     * {@code bank} = the payer paid "as bank" (the fake checkout's async door) at any point; {@code verify} = the
     * bank account still waits on micro-deposit verification (the fake checkout's verify door).
     */
    private record Order(long cents, String paymentId, boolean async, long refundedCents, boolean bank,
            boolean verify) {
        Order(final long cents, final String paymentId) {
            this(cents, paymentId, false, 0L, false, false);
        }

        Order with(final boolean newAsync, final long newRefunded, final boolean newVerify) {
            return new Order(cents, paymentId, newAsync, newRefunded, bank || newAsync || newVerify, newVerify);
        }

        /**
         * What paid, as Stripe's test data names it: Stripe's test bank, Klarna THROUGH LINK (as Stripe reports a
         * Klarna payment on an account where Klarna reaches the form through Link: {@code link}, nothing of
         * Klarna), or the 4242 test Visa. The inline (Stripe-shaped) fake says so; the redirect one stands in for
         * PayPal, which names no method, so says nothing.
         */
        Payment.PaidBy paidBy(final String orderRef) {
            if (bank) {
                return new Payment.PaidBy(BANK, null, "6789", null, "STRIPE TEST BANK");
            }
            return KLARNA_ORDERS.contains(orderRef) || LINK_ORDERS.contains(orderRef)
                    ? Payment.PaidBy.ofType(PricedMethod.LINK.type())
                    : new Payment.PaidBy("card", "visa", "4242", null, null);
        }
    }

    /** What separates the order ref from the offered types in an inline client secret, as in Stripe's. */
    static final String SECRET_MARK = "_secret_";
    /** Stripe's name for a US bank debit: the one method the fake's bank pricing is for. */
    private static final String BANK = "us_bank_account";
    /** The methods the inline fake's stand-in dashboard has on ({@link #offeredFor}), in Stripe's order. */
    private static final List<String> DASHBOARD = List.of("card", "link", BANK, "affirm", "klarna");
    /** The fake's stand-in for Stripe's hosted verification page (the token is appended). */
    private static final String VERIFY_PAGE = "/trip/fakeCheckout.jsf?verifyBank=1&token=";

    private final boolean inline;

    /** The redirect-shaped fake (the PayPal stand-in). */
    public FakeProcessor() {
        this(false);
    }

    public FakeProcessor(final boolean inline) {
        this.inline = inline;
    }

    /** Whether a FAKE config asks for the inline (Stripe-shaped) fake: {@code publicConfig.inline=true}. */
    public static boolean isInline(final PaymentProcessorConfig config) {
        return config != null && "true".equalsIgnoreCase(config.getPublicConfig().get("inline"));
    }

    @Override
    public ProcessorType type() {
        return ProcessorType.FAKE;
    }

    @Override
    public CreatedOrder createOrder(final Payment payment, final String description,
            final String returnUrl, final String cancelUrl) {
        final String orderRef = "FAKE-" + UUID.randomUUID();
        ORDERS.put(orderRef, new Order(payment.getTotalChargedCents(), payment.getPaymentId()));
        if (inline) {
            // The order ref doubles as the "client secret"; null script = the page's own fake Stripe.js.
            return CreatedOrder.inline(orderRef, "pk_fake", clientSecretOf(orderRef, payment), null,
                    offeredFor(payment));
        }
        // The fake checkout page carries the real return/cancel URLs through as query params.
        final String url = "/trip/fakeCheckout.jsf?token=" + orderRef
                + "&return=" + java.net.URLEncoder.encode(returnUrl, java.nio.charset.StandardCharsets.UTF_8)
                + "&cancel=" + java.net.URLEncoder.encode(cancelUrl, java.nio.charset.StandardCharsets.UTF_8);
        return CreatedOrder.redirect(orderRef, url);
    }

    /**
     * The inline fake's client secret: its order ref, and for a payment narrowed to ONE method (the web pages' step
     * 1, docs/payments.md, "Step 1 lists Stripe's methods") {@code _secret_} and the types its
     * intent offers, comma-joined, as Stripe's secret is the intent's id and more. It is how fakeStripe.js learns
     * what Stripe learns from the intent, and draws only those methods. Any other payment's secret is its order ref
     * alone, and the fake form offers everything it always did.
     */
    public static String clientSecretOf(final String orderRef, final Payment payment) {
        final List<String> offered = payment.getAllowedMethodTypes();
        return PricedMethod.startedFor(payment) == null ? orderRef
                : orderRef + SECRET_MARK + String.join(",", offered);
    }

    @Override
    public CaptureResult capture(final String orderRef) {
        final Order order = ORDERS.get(orderRef);
        if (order == null) {
            return CaptureResult.failed();
        }
        if (order.verify()) {
            // Like Stripe's requires_action + verify_with_microdeposits; the "hosted page" is the fake checkout's.
            return CaptureResult.waiting(NextStep.verifyBank(VERIFY_PAGE + orderRef,
                    LocalDate.now(ZoneOffset.UTC).plusDays(2), "descriptor_code"));
        }
        if (order.async()) {
            return CaptureResult.pending("FAKE-PI-" + orderRef.substring(5));
        }
        // The processor's own fee, as Stripe reports it: by what paid the order, since a payer-pays credit follows
        // it. Klarna's for a Klarna order (its charge names only Link, so the fee is what tells it apart), Stripe's
        // bank rate for a bank debit, else the fake's card rate.
        final PricedMethod.MethodFee price = feeOf(order, orderRef);
        final long fee = MoneyMath.processorFeeCents(order.cents(), price.bps(), price.fixedCents(),
                price.capCents()) + (HIGH_FEE_ORDERS.contains(orderRef) ? HIGH_FEE_EXTRA_CENTS : 0L);
        final long gross = SHORT_CAPTURES.contains(orderRef) ? order.cents() - 1 : order.cents();
        // A fee-later order answers its first capture as Stripe's automatic_async does before the fee is posted.
        final OptionalLong posted = FEE_LATER_ORDERS.remove(orderRef) ? OptionalLong.empty() : OptionalLong.of(fee);
        return new CaptureResult(CaptureResult.Status.COMPLETED, "CAP-" + orderRef.substring(5),
                gross, posted, inline ? order.paidBy(orderRef) : null, null);
    }

    /**
     * Like Stripe: a debit in flight cannot be canceled; anything else is released. An order marked by
     * {@link #refuseCancel} answers UNKNOWN and stays as it was.
     */
    @Override
    public OrderState cancel(final String orderRef) {
        if (orderRef != null && REFUSED_CANCELS.contains(orderRef)) {
            return OrderState.UNKNOWN;
        }
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        if (order != null && order.async()) {
            return OrderState.SETTLING;
        }
        // An order still waiting on verification has moved no money: it is released, as Stripe cancels it.
        if (order != null) {
            ORDERS.remove(orderRef);
        }
        return OrderState.OPEN;
    }

    /** What the processor charges for {@code order}, by what paid it. */
    private static PricedMethod.MethodFee feeOf(final Order order, final String orderRef) {
        if (KLARNA_ORDERS.contains(orderRef)) {
            return PricedMethod.KLARNA.defaultFee();
        }
        if (order.bank()) {
            return PricedMethod.BANK.defaultFee();
        }
        return new PricedMethod.MethodFee(ProcessorType.FAKE.getDefaultFeeBps(),
                ProcessorType.FAKE.getDefaultFeeFixedCents(), 0);
    }

    /** "Pay as bank": the order is accepted but settling; captures answer the settling PENDING until settled. */
    public static boolean markAsync(final String orderRef) {
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        if (order == null) {
            return false;
        }
        ORDERS.put(orderRef, order.with(true, order.refundedCents(), false));
        return true;
    }

    /**
     * "Pay with Link": the order's capture reports {@code link} at the card's fee, as Stripe reports a payment made
     * with the Express Checkout Element's Link button (a card through Link). Answers false for an unknown order.
     */
    public static boolean markLink(final String orderRef) {
        if (orderRef == null || !ORDERS.containsKey(orderRef)) {
            return false;
        }
        LINK_ORDERS.add(orderRef);
        return true;
    }

    /**
     * "Pay with Klarna": the order's capture reports Klarna through Link (method {@code link}, Klarna's fee; it pays
     * at once, like a card), so the Klarna price and its capture check can be walked locally. Answers false for an
     * unknown order.
     */
    public static boolean markKlarna(final String orderRef) {
        if (orderRef == null || !ORDERS.containsKey(orderRef)) {
            return false;
        }
        KLARNA_ORDERS.add(orderRef);
        return true;
    }

    /**
     * "Pay with a card that costs more": the order's capture reports a fee {@link #HIGH_FEE_EXTRA_CENTS} over the
     * fake's rate, as a foreign card's does at Stripe, so a credit short by the difference (docs/payments.md, "A fee
     * higher than quoted is the payer's") can be walked locally. Answers false for an unknown order.
     */
    public static boolean markHighFee(final String orderRef) {
        if (orderRef == null || !ORDERS.containsKey(orderRef)) {
            return false;
        }
        HIGH_FEE_ORDERS.add(orderRef);
        return true;
    }

    /**
     * "The fee comes a moment later": the order's NEXT capture succeeds with no fee, as Stripe's does when it posts
     * the fee after the charge (automatic_async), and every capture after it carries the fee. So the payer's
     * {@code recording} result, and its reload into "received", can be walked locally. False for an unknown order.
     */
    public static boolean markFeeLater(final String orderRef) {
        if (orderRef == null || !ORDERS.containsKey(orderRef)) {
            return false;
        }
        FEE_LATER_ORDERS.add(orderRef);
        return true;
    }

    /** "Pay as a bank account that needs verifying": captures answer the verify step until {@link #verifyBank}. */
    public static boolean markVerify(final String orderRef) {
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        if (order == null) {
            return false;
        }
        ORDERS.put(orderRef, order.with(false, order.refundedCents(), true));
        return true;
    }

    /**
     * The fake hosted verification page's answer. Verified: the order settles like any bank debit (what Stripe's
     * {@code processing} is). Not verified: the order is dropped, as Stripe fails the intent. Answers the payment id,
     * or null for an order that is not waiting on verification.
     */
    public static String verifyBank(final String orderRef, final boolean verified) {
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        if (order == null || !order.verify()) {
            return null;
        }
        if (verified) {
            ORDERS.put(orderRef, order.with(true, order.refundedCents(), false));
        } else {
            ORDERS.remove(orderRef);
        }
        return order.paymentId();
    }

    /**
     * A processor that captures a different amount than it was asked for: from now on this order's capture
     * reports one cent less, so completing it takes the HELD path (the reconciliation page's "Held:" line) the way
     * a real gross-vs-expected mismatch does. Answers false for an unknown order.
     */
    public static boolean captureShort(final String orderRef) {
        if (orderRef == null || !ORDERS.containsKey(orderRef)) {
            return false;
        }
        SHORT_CAPTURES.add(orderRef);
        return true;
    }

    /**
     * A processor that cannot be reached to cancel: from now on every cancel of this order answers UNKNOWN and
     * leaves it as it was, so a payment still waiting on verification keeps its "Cancel and pay another way"
     * button and the refused path behind it can be walked. Every cancel, not the next one: the button's give-up
     * and the cancel return it then opens each ask. Answers false for an unknown order.
     */
    public static boolean refuseCancel(final String orderRef) {
        if (orderRef == null || !ORDERS.containsKey(orderRef)) {
            return false;
        }
        REFUSED_CANCELS.add(orderRef);
        return true;
    }

    /** The webhook stand-in: the bank debit cleared. Answers the payment id to complete, or null. */
    public static String settle(final String orderRef) {
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        if (order == null) {
            return null;
        }
        ORDERS.put(orderRef, order.with(false, order.refundedCents(), false));
        return order.paymentId();
    }

    /**
     * The refund stand-in (what a dashboard refund plus Stripe's {@code charge.refunded} event amount to):
     * the order's CUMULATIVE refunded total becomes {@code cents}. Answers the payment id, or null.
     */
    public static String refund(final String orderRef, final long cents) {
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        if (order == null || cents < 0 || cents > order.cents()) {
            return null;
        }
        ORDERS.put(orderRef, order.with(order.async(), cents, order.verify()));
        return order.paymentId();
    }

    @Override
    public OptionalLong refundedCents(final String orderRef) {
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        return (order == null) ? OptionalLong.empty() : OptionalLong.of(order.refundedCents());
    }

    /**
     * What the inline fake "offers" for a payment, as Stripe's computed list would: its stand-in for an
     * organization's dashboard ({@link #DASHBOARD}: card, Link, the bank debit, Affirm, Klarna) within what the
     * payment may be paid by, the wallets riding on the card as they do at Stripe.
     */
    static List<String> offeredFor(final Payment payment) {
        final List<String> allowed = payment.getAllowedMethodTypes();
        return DASHBOARD.stream().filter(type -> allowed == null || allowed.contains(type)).toList();
    }

    /** The inline fake's stand-in dashboard ({@link #DASHBOARD}); the redirect fake, like PayPal, says nothing. */
    @Override
    public List<String> enabledTypes() {
        return inline ? DASHBOARD : null;
    }

    /**
     * Step 1's pick: the order re-priced; what it offers is the page's (the client secret,
     * {@link #clientSecretOf}).
     */
    @Override
    public Repriced narrow(final String orderRef, final long cents, final Collection<String> keepTypes) {
        return reprice(orderRef, cents);
    }

    /**
     * Re-prices like Stripe does: the amount only. Nothing stops a card from paying a bank-priced total, as at
     * Stripe, so the capture's method check is what holds one (docs/payments.md, "A method at another method's
     * price is held at capture").
     */
    @Override
    public Repriced reprice(final String orderRef, final long cents) {
        final Order order = (orderRef == null) ? null : ORDERS.get(orderRef);
        if (order == null || cents <= 0) {
            throw new ProcessorException("The test processor could not re-price the payment.");
        }
        ORDERS.put(orderRef, new Order(cents, order.paymentId(), order.async(), order.refundedCents(),
                order.bank(), order.verify()));
        return Repriced.REPRICED;
    }
}
