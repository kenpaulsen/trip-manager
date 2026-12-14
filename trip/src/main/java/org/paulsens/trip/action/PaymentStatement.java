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
 * <p>The lines always add up to the total charged: the fee line is what is left after the credits and the donation,
 * so a fee higher than quoted (the credit short) shows in the fee and the smaller credits, never as a gap.
 */
@Named("payStatement")
@RequestScoped
public class PaymentStatement {
    private static final String KEY = "feedback.paymentResult.statement.";

    /**
     * The statement. {@code lines} are the credits (each with its trip, and whether it is the reader's own);
     * {@code donation} and {@code refunded} are null when there is none; {@code fee} is the fee the payment carried
     * ("$0.00" when the organization covered it) and {@code feeNote} says whose it was; {@code paidBy} names the
     * payer when the reader is someone else. The references are fixed slots, since each has its own copy field on
     * the page: {@code orderRef} the processor's own (null for an offline payment), {@code captureRef} PayPal's
     * transaction id (null for any other processor) and {@code ours} our payment id. {@code lookupUrl} and
     * {@code stripeUrl} are for staff only (null for a payer, and {@code stripeUrl} for anything but Stripe).
     */
    public record Statement(List<Line> lines, String donation, String fee, String feeNote, String total,
            String refunded, String paidBy, Ref orderRef, Ref captureRef, Ref ours, String stripeUrl,
            String lookupUrl) {
        public Statement {
            lines = List.copyOf(lines);
        }

        /** Whether the staff links show. */
        public boolean staff() {
            return lookupUrl != null;
        }
    }

    /** One person's credit: their name, the trip it is on (null for none), the amount, and whether it is the reader. */
    public record Line(String name, String trip, String amount, boolean you) {
    }

    /** One reference: its label key and the value. */
    public record Ref(String labelKey, String value) {
        /**
         * The reference's kind for the apps, which label it themselves: the key's last segment
         * ({@code stripePaymentId}, {@code paypalOrderId}, {@code processorReference}, {@code paypalTransactionId},
         * {@code ourPaymentId}).
         */
        public String kind() {
            return labelKey.substring(labelKey.lastIndexOf('.') + 1);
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
        final List<Line> lines = PaymentRecorder.creditedAllocations(payment).stream()
                .map(allocation -> lineOf(allocation, payment, reader))
                .toList();
        final long donation = payment.getDonationCents();
        final long fee = payment.getTotalChargedCents() - payment.getCreditedCents() - donation;
        final String feeNote = fee > 0L ? Text.get(KEY + "feeAdded")
                : Text.get(KEY + "feeCovered", PaymentLookup.orgNameOf(payment));
        final boolean readerPaid = reader != null && reader.equals(payment.getPayerId());
        return new Statement(lines, donation > 0L ? MoneyMath.formatCents(donation) : null,
                MoneyMath.formatCents(Math.max(0L, fee)), feeNote,
                MoneyMath.formatCents(payment.getTotalChargedCents()),
                payment.getRefundedCents() > 0L ? MoneyMath.formatCents(payment.getRefundedCents()) : null,
                readerPaid || payment.getPayerId() == null ? null : PaymentLookup.nameOf(payment.getPayerId()),
                orderRefOf(payment), captureRefOf(payment),
                new Ref("pay.lookup.ourPaymentId", payment.getPaymentId()),
                staff ? PaymentLookup.refsOf(payment).stripeUrl() : null,
                staff ? lookupUrlOf(payment) : null);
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
                : new Ref(PaymentLookup.orderRefKeyOf(type), payment.getOrderRef());
    }

    /**
     * PayPal's transaction id (its capture id), which PayPal's activity and the payer's PayPal receipt show. A Stripe
     * capture id is not shown: Stripe is searched by Payment ID.
     */
    private static Ref captureRefOf(final Payment payment) {
        return payment.getProcessorType() != ProcessorType.PAYPAL || blank(payment.getCaptureId()) ? null
                : new Ref("pay.result.paypalTransactionId", payment.getCaptureId());
    }

    /** The staff payment lookup, opened on this payment. */
    private static String lookupUrlOf(final Payment payment) {
        return "/admin/paymentLookup.jsf?q=" + URLEncoder.encode(payment.getPaymentId(), StandardCharsets.UTF_8);
    }

    private static boolean blank(final String value) {
        return value == null || value.isBlank();
    }
}
