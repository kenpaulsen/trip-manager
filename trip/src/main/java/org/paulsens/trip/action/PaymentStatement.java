package org.paulsens.trip.action;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Named;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.FeeCase;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentRecorder;

/**
 * The itemized side of the payment result's receipt (docs/payments.md, "After a payment attempt: what the payer
 * sees"): what each person was credited, the donation, the processing fee, the total and any refund, who paid when
 * the reader did not, and the references a payer or staff can search the processor for. Kept apart from
 * {@code PaymentCommands.Completion}, which the apps read and a session may hold: this is resolved per request from
 * the payment, and the page holds only labels.
 *
 * <p>The lines always add up to the total charged: the fee line is {@link Payment#getFeesChargedCents}, what is left
 * after the credits and the donation, so a fee higher than quoted shows in the fee and the smaller credits, never as
 * a gap. Only a payment whose money moved (captured or recorded) is itemized: a canceled, failed, declined or still
 * pending one charged nothing, so its statement carries the references alone.
 */
@Named("payStatement")
@RequestScoped
public class PaymentStatement {
    private static final String KEY = "feedback.paymentResult.statement.";

    /**
     * The statement. {@code itemized} says whether money moved; without it, {@code lines} is empty and the money
     * fields are null. {@code lines} are the credits (each with its trip, and whether it is the reader's own);
     * {@code donation} and {@code refunded} are null when there is none; {@code fee} is the fee the payment carried
     * ("$0.00" when the organization covered it; null for an offline payment, which had no processor) and
     * {@code feeNote} says whose it was (null when nobody's); {@code paidBy} names the payer when the reader is
     * someone else. The references are fixed slots, since each has its own copy field on the page: {@code orderRef}
     * the processor's own (null for an offline payment), {@code captureRef} PayPal's transaction id (null for any
     * other processor) and {@code ours} our payment id. {@code lookupPath} (site-relative) and {@code stripeUrl} are
     * for staff only (null for a payer, and {@code stripeUrl} for anything but Stripe); {@code orgId} is the
     * payment's organization, whose site a link the API hands out is built on.
     */
    public record Statement(boolean itemized, List<Line> lines, String donation, String fee, String feeNote,
            String total, String refunded, String paidBy, Ref orderRef, Ref captureRef, Ref ours, String stripeUrl,
            String lookupPath, String orgId) {
        public Statement {
            lines = List.copyOf(lines);
        }

        /** Whether the staff links show. */
        public boolean staff() {
            return lookupPath != null;
        }
    }

    /** One person's credit: their name, the trip it is on (null for none), the amount, and whether it is the reader. */
    public record Line(String name, String trip, String amount, boolean you) {
    }

    /**
     * What a reference is: its wire name for the apps, which label it themselves (docs/api-contract.md), and the
     * page's label key. Named here, never derived from the key, so a renamed label cannot change the API.
     */
    public enum RefKind {
        STRIPE_PAYMENT_ID("stripePaymentId", "pay.lookup.stripePaymentId"),
        PAYPAL_ORDER_ID("paypalOrderId", "pay.lookup.paypalOrderId"),
        PROCESSOR_REFERENCE("processorReference", "pay.lookup.processorReference"),
        PAYPAL_TRANSACTION_ID("paypalTransactionId", "pay.result.paypalTransactionId"),
        OUR_PAYMENT_ID("ourPaymentId", "pay.lookup.ourPaymentId");

        private final String wire;
        private final String labelKey;

        RefKind(final String wire, final String labelKey) {
            this.wire = wire;
            this.labelKey = labelKey;
        }

        public String wire() {
            return wire;
        }

        public String labelKey() {
            return labelKey;
        }

        /** The kind of a payment's order reference, by its processor. */
        public static RefKind orderRefOf(final ProcessorType type) {
            return switch (type) {
                case STRIPE -> STRIPE_PAYMENT_ID;
                case PAYPAL -> PAYPAL_ORDER_ID;
                case null, default -> PROCESSOR_REFERENCE;
            };
        }
    }

    /** One reference: its kind and the value. */
    public record Ref(RefKind kind, String value) {
        /** The page's label key. */
        public String labelKey() {
            return kind.labelKey();
        }
    }

    private final Supplier<Caller> callerSource;

    public PaymentStatement() {
        this(Caller::current);
    }

    /** The caller handed in: the REST door's own, and the tests'. */
    public PaymentStatement(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
    }

    /**
     * The statement of {@code paymentId}, or null when there is no such payment or the reader may not see it: its
     * payer and whoever may act on it (the result page's own rule, {@code PaymentCommands.mayComplete}), and staff
     * who may look it up ({@link PaymentLookup#mayView}), who also get its lookup and dashboard links.
     */
    public Statement of(final String paymentId) {
        if (paymentId == null || paymentId.isBlank()) {
            return null;
        }
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null) {
            return null;
        }
        final Caller caller = callerSource.get();
        final boolean staff = PaymentLookup.mayView(caller, payment);
        if (!staff && !new PaymentCommands(callerSource).mayComplete(caller, payment)) {
            return null;
        }
        return statementOf(payment, caller, staff);
    }

    private static Statement statementOf(final Payment payment, final Caller caller, final boolean staff) {
        final Person.Id reader = caller.isAuthenticated() ? caller.personId() : null;
        final boolean readerPaid = reader != null && reader.equals(payment.getPayerId());
        final String paidBy = readerPaid || payment.getPayerId() == null ? null
                : PaymentLookup.nameOf(payment.getPayerId());
        final Ref orderRef = orderRefOf(payment);
        final Ref captureRef = captureRefOf(payment);
        final Ref ours = new Ref(RefKind.OUR_PAYMENT_ID, payment.getPaymentId());
        final String stripeUrl = staff ? PaymentLookup.refsOf(payment).stripeUrl() : null;
        final String lookupPath = staff ? lookupPathOf(payment) : null;
        if (!moneyMoved(payment)) {
            return new Statement(false, List.of(), null, null, null, null, null, paidBy, orderRef, captureRef, ours,
                    stripeUrl, lookupPath, payment.getOrgId());
        }
        final List<Line> lines = PaymentRecorder.creditedAllocations(payment).stream()
                .map(allocation -> lineOf(allocation, payment, reader))
                .toList();
        final long donation = payment.getDonationCents();
        final boolean offline = payment.getProcessorType() == ProcessorType.OFFLINE;
        return new Statement(true, lines, donation > 0L ? MoneyMath.formatCents(donation) : null,
                offline ? null : MoneyMath.formatCents(Math.max(0L, payment.getFeesChargedCents())),
                offline ? null : feeNoteOf(payment),
                MoneyMath.formatCents(payment.getTotalChargedCents()),
                payment.getRefundedCents() > 0L ? MoneyMath.formatCents(payment.getRefundedCents()) : null,
                paidBy, orderRef, captureRef, ours, stripeUrl, lookupPath, payment.getOrgId());
    }

    /** Whether the payment's money moved: captured, or recorded (a refund is recorded money taken back after). */
    static boolean moneyMoved(final Payment payment) {
        return payment.getStatus() == Payment.Status.CAPTURED || payment.getStatus() == Payment.Status.RECORDED;
    }

    /**
     * Whose the fee was, by the payment's {@link FeeCase} (the confirmation mail's choice too): a bank-priced total the
     * trip covers the fee of, paid some other way, had its fee taken from the credit; a payer-pays fee over the quote
     * was added to the total as quoted, the rest taken from the credit; one as quoted was added to the total; an
     * organization-paid one was covered by it; and with no fee at all, nothing is said.
     */
    private static String feeNoteOf(final Payment payment) {
        return switch (FeeCase.of(payment)) {
            case FROM_CREDIT -> Text.get(KEY + "feeFromCredit");
            case OVER_QUOTE -> Text.get(KEY + "feeOverQuote", MoneyMath.formatCents(payment.getCreditFeeCents()),
                    MoneyMath.formatCents(payment.getCreditShortCents()));
            case ADDED -> Text.get(KEY + "feeAdded");
            case COVERED -> Text.get(KEY + "feeCovered", PaymentLookup.orgNameOf(payment));
            case NONE -> null;
        };
    }

    private static Line lineOf(final Payment.Allocation allocation, final Payment payment, final Person.Id reader) {
        final String tripId = payment.hasOrder() ? null : allocation.tripOr(payment.getTripId());
        return new Line(PaymentLookup.nameOf(allocation.getPersonId()),
                tripId == null ? null : PaymentMailer.tripTitleOf(tripId),
                MoneyMath.formatCents(allocation.getAmountCents()),
                reader != null && reader.equals(allocation.getPersonId()));
    }

    /**
     * The processor's own reference: Stripe's Payment ID, PayPal's order id, another processor's reference; none for
     * an offline payment (its check number or note is the admin's, on the ledger row).
     */
    private static Ref orderRefOf(final Payment payment) {
        final ProcessorType type = payment.getProcessorType();
        return type == ProcessorType.OFFLINE || blank(payment.getOrderRef()) ? null
                : new Ref(RefKind.orderRefOf(type), payment.getOrderRef());
    }

    /**
     * PayPal's transaction id (its capture id), which PayPal's activity and the payer's PayPal receipt show. A Stripe
     * capture id is not shown: Stripe is searched by Payment ID.
     */
    private static Ref captureRefOf(final Payment payment) {
        return payment.getProcessorType() != ProcessorType.PAYPAL || blank(payment.getCaptureId()) ? null
                : new Ref(RefKind.PAYPAL_TRANSACTION_ID, payment.getCaptureId());
    }

    /** The staff payment lookup, opened on this payment (site-relative). */
    private static String lookupPathOf(final Payment payment) {
        return "/admin/paymentLookup.jsf?q=" + URLEncoder.encode(payment.getPaymentId(), StandardCharsets.UTF_8);
    }

    private static boolean blank(final String value) {
        return value == null || value.isBlank();
    }
}
