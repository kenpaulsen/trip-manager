package org.paulsens.trip.action;

import java.util.List;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PricedMethod;

/**
 * What the method that paid a capture means for it: whether it is HELD (a method the processor may not take,
 * docs/payments.md, "The method allow-list"), how much less than the entered amounts it credits when the processor's
 * fee is higher than quoted ("A fee higher than quoted is the payer's"), and whether it waits for that fee. Pure
 * functions of the payment, the capture and the config: {@link PaymentCommands} asks them when a capture comes in,
 * and lives here apart from it only because that class is at checkstyle's length cap.
 */
final class CaptureMethods {
    private CaptureMethods() {
    }

    /**
     * Why a capture must be HELD because of the method that paid; null when it may be recorded. One case
     * (docs/payments.md, "The method allow-list"): the config takes methods in its own form
     * ({@link PricedMethod#appliesTo}) and the one that paid is not on its list, or not allowed by it. The processor
     * was told to exclude it, so its offering it anyway is a fault no price can follow. Held whoever covers fees, for
     * an administrator's Finish or refund.
     *
     * <p>A method paying at a HIGHER fee than the total was priced for is no longer held (the owner, 2026-12-13,
     * reversing the 2026-12-09 and 2026-12-12 holds): it is recorded, and when the payer covers fees the credit is
     * the total paid less the processor's actual fee ({@link #shortfallCents}). Until then a card at the bank price,
     * Klarna at the card estimate and Link funded by a costlier source were held for an administrator.
     */
    static String wrongMethodReason(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config) {
        final String type = result.methodType();
        if (notAllowed(type, payment, config)) {
            return "paid with " + type + ", which this processor's payment methods do not allow: "
                    + MoneyMath.formatCents(result.grossCents()) + " collected";
        }
        return null;
    }

    /**
     * How much less than the entered amounts a capture credits (docs/payments.md, "A fee higher than quoted is the
     * payer's"; the owner, 2026-12-13): when the payer covers fees, the processor's actual fee over the fee the
     * payment was QUOTED when it was priced ({@code creditFeeCents} plus the organization's {@code donationFeeCents},
     * both stored by the pick), a cent being rounding. The quote, not the config read now: a rate an administrator
     * changes while a bank debit settles must not move what the payer agreed to. Never more than the entered
     * amounts, and never negative: a fee the same or LOWER than quoted credits the entered amounts (the organization
     * keeps any saving). Zero when the organization covers fees (it absorbs whatever the processor takes), for a
     * processor that does not price methods, and for a capture with no fee to judge (an answer the processor gave
     * before posting its fee, which {@link #awaitsFee} sends round again on the payer's and the webhook's doors).
     * The fee on a donation's part is the organization's as always: it is inside the quote, so only a fee ABOVE the
     * quote shorts the credit.
     */
    static long shortfallCents(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config) {
        if (!payerPaysFeeOf(payment, result) || config == null || !PricedMethod.appliesTo(config.getType())
                || result.actualFeeCents().isEmpty()) {
            return 0L;
        }
        final long quoted = Math.max(0L, payment.getCreditFeeCents()) + Math.max(0L, payment.getDonationFeeCents());
        final long over = result.actualFeeCents().getAsLong() - quoted;
        return over <= 1L ? 0L : Math.min(over, payment.getCreditTotalCents());
    }

    /** {@code method}'s fee on {@code grossCents} under {@code config}. */
    private static long feeOf(final PricedMethod method, final long grossCents, final PaymentProcessorConfig config) {
        final PricedMethod.MethodFee price = method.feeUnder(config);
        return MoneyMath.processorFeeCents(grossCents, price.bps(), price.fixedCents(), price.capCents());
    }

    /**
     * Whether a capture must wait for the processor's fee before it is recorded: the credit follows the fee when the
     * payer covers fees ({@link #shortfallCents}), and with automatic_async capture Stripe may post the fee after the
     * charge succeeds. Only a COMPLETED answer with no fee, through a processor that prices methods, for a payer-pays
     * payment; an organization that absorbs fees records at once. Never on an administrator's Finish (the caller's
     * door), which records with what it has. Such a payment stays CREATED until the {@code charge.updated} that brings
     * the fee completes it through the webhook's door ({@code PaymentCommands.feeFromWebhook}), or until the payer's
     * page asks again and the charge has its fee by then. Before 2026-12-13 only a Link capture waited, its fee
     * telling what funded it.
     */
    static boolean awaitsFee(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config) {
        return result.status() == PaymentProcessor.CaptureResult.Status.COMPLETED
                && result.actualFeeCents().isEmpty() && payerPaysFeeOf(payment, result)
                && config != null && PricedMethod.appliesTo(config.getType());
    }

    /**
     * Whether the payer covers the fee of what PAID, not of what the total was priced for: on a trip that covers the
     * bank fee only a real bank debit gets that cover, so a card, Link or pay-later method paying a bank-priced total
     * (an app whose intent was not narrowed) keeps its own fee, credited short by what it cost over the quote (the
     * review of 2026-12-14). A capture that does not say what paid is judged by the pick.
     */
    private static boolean payerPaysFeeOf(final Payment payment, final PaymentProcessor.CaptureResult result) {
        final PricedMethod paid = (result.paidBy() == null) ? null : PricedMethod.of(result.paidBy().type());
        return payment.isPayerPaysFeeFor((paid == null) ? payment.getPricedForMethod() : paid.pricedFor());
    }

    /**
     * What a recorded Link capture paid with: the method its total was priced for, through Link, when the fee the
     * processor reported is that method's ("Klarna (via Link)" on the receipt); otherwise what the processor named.
     * A Link charge at a LOWER fee is recorded too (the owner, 2026-12-13), but it was funded by something cheaper,
     * so it is not named as the priced method.
     */
    static Payment.PaidBy throughLink(final Payment payment, final PaymentProcessorConfig config) {
        final Payment.PaidBy paidBy = payment.getPaidBy();
        final PricedMethod pricedAs = PricedMethod.of(payment.getPricedForMethod());
        if (paidBy == null || pricedAs == null || config == null || payment.getActualFeeCents() == null
                || !PricedMethod.LINK.type().equals(paidBy.type())) {
            return paidBy;
        }
        final long expected = feeOf(pricedAs, payment.getCapturedGrossCents(), config);
        if (Math.abs(payment.getActualFeeCents() - expected) > 1) {
            return paidBy;
        }
        return new Payment.PaidBy(pricedAs.type(), null, null, PricedMethod.LINK.type(), null);
    }

    /**
     * Whether {@code type} paid where it may not: a config that takes methods in its own form, a capture that names
     * its method, and a method missing from the list or turned off for this config.
     */
    static boolean notAllowed(final String type, final Payment payment, final PaymentProcessorConfig config) {
        if (type == null || config == null || !PricedMethod.appliesTo(config.getType())) {
            return false;
        }
        final PricedMethod paid = PricedMethod.of(type);
        return paid == null || !offers(payment, paid, config);
    }

    /**
     * Whether {@code payment} may be paid with {@code method}: by the list the payment started with, or, for an
     * older payment that kept none, whether the method is priced at all. The pick
     * ({@code PaymentCommands.selectMethod}) and the capture ({@link #notAllowed}) both ask this, so a method
     * offered when the payment started is not refused at the pick after an administrator turns it off, while the
     * capture would still take it.
     */
    static boolean offers(final Payment payment, final PricedMethod method, final PaymentProcessorConfig config) {
        final List<String> offered = payment.getAllowedMethodTypes();
        return (offered == null) ? method.priced() : offered.contains(method.type());
    }

    /** The payer's words for a capture held by {@link #wrongMethodReason}: a method the processor may not take. */
    static String heldMethodKey() {
        return "feedback.paymentCommands.heldMethodNotAllowed";
    }
}
