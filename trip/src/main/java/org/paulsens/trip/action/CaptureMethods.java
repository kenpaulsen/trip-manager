package org.paulsens.trip.action;

import java.util.List;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PricedMethod;

/**
 * Whether the method that paid a capture may be recorded at the total it paid, and if not, why it is HELD
 * (docs/payments.md, "A method at another method's price is held at capture", "The method allow-list"). Pure
 * functions of the payment, the capture and the config: {@link PaymentCommands} asks them when a capture comes in,
 * and lives here apart from it only because that class is at checkstyle's length cap.
 */
final class CaptureMethods {
    private CaptureMethods() {
    }

    /**
     * Why a capture must be HELD because of the method that paid; null when it may be recorded. Three cases
     * (docs/payments.md, "A method at another method's price is held at capture", "The method allow-list"):
     * <ul>
     * <li>The config takes methods in its own form ({@link PricedMethod#appliesTo}) and the one that paid is not
     * on its list, or not allowed by it: the processor was told to exclude it, so its offering it anyway is a fault
     * no price can follow. Held whoever covers fees.</li>
     * <li>The total is priced for one method ({@code Payment.pricedForMethod}: a bank debit, a pay-later method) and
     * another paid it at a HIGHER fee than the priced method's: a card at the bank price. One whose fee is the same
     * or lower is recorded (the owner, 2026-12-13): a card or a bank debit at the Klarna price. A capture that does
     * not name its method is held too.</li>
     * <li>The total is the card estimate, the payer covers fees, and a method with its own HIGHER price paid it (a
     * pay-later method costs the organization more than a card). A bank debit at the card estimate is NOT held (it
     * costs the organization less, and an app build from before 2026-12 never re-priced it), nor is anything priced
     * when the organization absorbs fees, which is never re-priced.</li>
     * </ul>
     * This check is THE guard: the processor's exclusion and the pick's refusal keep a method away, and the page's
     * word about the picked method is not proof of what pays. Held, never recorded: an administrator's Finish
     * records it (the organization absorbs any difference) or the administrator refunds it (owner's decision
     * 2026-12-09; until then it was recorded as paid and only audited).
     */
    static String wrongMethodReason(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config) {
        final String type = result.methodType();
        if (notAllowed(type, payment, config)) {
            return "paid with " + type + ", which this processor's payment methods do not allow: "
                    + MoneyMath.formatCents(result.grossCents()) + " collected";
        }
        final PricedMethod paid = PricedMethod.of(type);
        if (paid == PricedMethod.LINK && config != null && PricedMethod.appliesTo(config.getType())) {
            return linkReason(payment, result, config);
        }
        if (pricedAsPaid(payment, paid, config) || feeNoHigher(payment, result, paid, config)) {
            return null;
        }
        final String method = (type == null) ? "a method the processor did not name" : type;
        final String priced = "paid with " + method + " at the total priced for " + pricedForName(payment) + ": "
                + MoneyMath.formatCents(result.grossCents()) + " collected";
        // A method the processor did not name is compared with the card estimate, the price nothing claims.
        final PricedMethod compared = (type == null) ? PricedMethod.CARD : paid;
        if (compared == null) {
            return priced;
        }
        final long paidMethodTotal = methodTotal(payment, compared, config);
        final long gap = paidMethodTotal - payment.getTotalChargedCents();
        if (gap == 0) {
            return priced + ", the same figure that method is charged";
        }
        return priced + ", " + MoneyMath.formatCents(Math.abs(gap)) + (gap < 0 ? " more than" : " less than")
                + " the " + MoneyMath.formatCents(paidMethodTotal) + " that method is charged";
    }

    /**
     * Whether the method that paid may pay this total: the one method the total is priced for, or, at the card
     * estimate, any method that does not cost more than was charged ({@link #costsMoreThanCharged}).
     */
    private static boolean pricedAsPaid(final Payment payment, final PricedMethod paid,
            final PaymentProcessorConfig config) {
        final String pricedFor = payment.getPricedForMethod();
        if (pricedFor == null) {
            return !costsMoreThanCharged(payment, paid, config);
        }
        return paid != null && pricedFor.equals(paid.type());
    }

    /**
     * Whether another method paying a total priced for one method cost no more in fees than the priced method would
     * have (the owner, 2026-12-13: "don't hold if the fee is the same or lower than expected"), a cent either way
     * being rounding. The fee is the processor's when it reports one, else the paid method's own rate on what was
     * collected. A bank debit paying a Klarna total is recorded (the payer paid a little more than the debit costs);
     * a card paying a bank total is still held. Only a total priced for a method is judged here: the card estimate
     * has its own rule ({@link #costsMoreThanCharged}).
     */
    private static boolean feeNoHigher(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PricedMethod paid, final PaymentProcessorConfig config) {
        final PricedMethod pricedAs = PricedMethod.of(payment.getPricedForMethod());
        if (pricedAs == null || paid == null || config == null || !PricedMethod.appliesTo(config.getType())) {
            return false;
        }
        final long fee = result.actualFeeCents().isPresent() ? result.actualFeeCents().getAsLong()
                : feeOf(paid, result.grossCents(), config);
        return fee <= feeOf(pricedAs, result.grossCents(), config) + 1;
    }

    /** {@code method}'s fee on {@code grossCents} under {@code config}. */
    private static long feeOf(final PricedMethod method, final long grossCents, final PaymentProcessorConfig config) {
        final PricedMethod.MethodFee price = method.feeUnder(config);
        return MoneyMath.processorFeeCents(grossCents, price.bps(), price.fixedCents(), price.capCents());
    }

    /** The method the stored total is priced for, by its type: the card's for the card estimate. */
    private static String pricedForName(final Payment payment) {
        final String pricedFor = payment.getPricedForMethod();
        return (pricedFor == null) ? PricedMethod.CARD.type() : pricedFor;
    }

    /**
     * Why a Link capture must be HELD; null when it may be recorded. Link pays with whatever funds it (a saved card, a
     * bank account, or a pay-later method such as Klarna, which Link offers on the payment form even when Klarna is
     * off), and the charge then names only {@code link}: its {@code payment_method_details} carry no word of what
     * funded it (Stripe sandbox, 2026-12-12: a Klarna-funded charge read {@code "type": "link"} with an undocumented
     * funding-source group, at Klarna's fee). So a Link capture is judged by the fee the processor reports: at the
     * card estimate it may cost no more than a card would (Klarna's higher fee is held, as Klarna at the card estimate
     * is), and at a total priced for a method it may cost no more than that method does (a Link card paying a Klarna
     * total costs less and is recorded, the owner's 2026-12-13 rule; Link funded by a card paying a bank total is
     * held). Nothing is judged when the organization absorbs fees on a total priced for no method. A payment the web
     * pages started for ONE method is priced for it whoever covers fees, and its list names Link beside that method
     * (Stripe cannot exclude Link, which delivers a bank debit or Klarna as {@code link}): the price follows the
     * payer's pick, so Link funded by that method, or by anything no costlier, records, and Link funded by a costlier
     * source is held (docs/payments.md, "Choosing the method before the payment starts"). A charge
     * with no fee yet is not judged here at all: {@code StripeProcessor} waits for the fee, and a
     * COMPLETED capture still without one answers pending first ({@link #awaitsLinkFee}), so only an
     * ALREADY_CAPTURED answer reaches the no-fee branch (recorded at the card estimate, held at any other price). The
     * owner's decision (2026-12-12), over taking Link at any price or turning Link off, accepting that a foreign card
     * through Link at a payer-pays card estimate is held.
     */
    private static String linkReason(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config) {
        final String pricedFor = payment.getPricedForMethod();
        if (pricedFor == null && !payment.isPayerPaysFee()) {
            // The organization absorbs fees: nothing was priced for any method, so whatever funded Link is its cost,
            // as for any method paying an absorbed total (costsMoreThanCharged).
            return null;
        }
        final PricedMethod pricedAs = (pricedFor == null) ? PricedMethod.CARD : PricedMethod.of(pricedFor);
        final String priced = "paid through link at the total priced for " + pricedForName(payment) + ": "
                + MoneyMath.formatCents(result.grossCents()) + " collected";
        if (result.actualFeeCents().isEmpty() || pricedAs == null) {
            // Only an ALREADY_CAPTURED answer gets here with no fee: a COMPLETED one without its fee waits
            // (awaitsLinkFee) before anything is judged. Nothing tells what funded it, so the card estimate is
            // recorded and a method's price is held.
            return (pricedFor == null) ? null : priced + ", with no processor fee to tell what funded it";
        }
        final long fee = result.actualFeeCents().getAsLong();
        final long expected = feeOf(pricedAs, result.grossCents(), config);
        // A cent of rounding allowed; only a costlier funding source is held. A fee the same or lower than the
        // priced method's records (the owner, 2026-12-13), whether the total is the card estimate or priced for a
        // method: Link funded by a card paying a Klarna total costs the organization less than Klarna would.
        if (fee <= expected + 1) {
            return null;
        }
        return priced + ", the processor's fee " + MoneyMath.formatCents(fee) + " where that method's is "
                + MoneyMath.formatCents(expected);
    }

    /**
     * Whether a Link capture must wait for the processor's fee before it is judged: a Link charge names no funding
     * source, so its fee is what tells Klarna from a card ({@link #linkReason}), and with automatic_async capture
     * Stripe may post the fee after the charge succeeds. Only where the fee decides: a payer-pays total, or one
     * priced for a method. An organization that absorbs fees takes the charge whatever funded it, at once. Such a
     * payment stays CREATED until the {@code charge.updated} that brings the fee completes it through the webhook's
     * door ({@code PaymentCommands.feeFromWebhook}).
     */
    static boolean awaitsLinkFee(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config) {
        return result.status() == PaymentProcessor.CaptureResult.Status.COMPLETED
                && PricedMethod.LINK.type().equals(result.methodType()) && result.actualFeeCents().isEmpty()
                && config != null && PricedMethod.appliesTo(config.getType())
                && (payment.isPayerPaysFee() || payment.getPricedForMethod() != null);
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
     * older payment that kept none, by the config. The pick ({@code PaymentCommands.selectMethod}) and the capture
     * ({@link #notAllowed}) both ask this, so a method offered when the payment started is not refused at the pick
     * after an administrator turns it off, while the capture would still take it.
     */
    static boolean offers(final Payment payment, final PricedMethod method, final PaymentProcessorConfig config) {
        final List<String> offered = payment.getAllowedMethodTypes();
        return (offered == null) ? method.allowedBy(config) : offered.contains(method.type());
    }

    /** Whether a method with its own price paid a payer-pays card estimate that is less than that method costs. */
    private static boolean costsMoreThanCharged(final Payment payment, final PricedMethod paid,
            final PaymentProcessorConfig config) {
        // A bank debit the processor accepted (settling, or waiting on its deposits) was offered at the price shown
        // then; a price changed on the processor page while it settles does not make it the wrong method. Only the
        // debit: any other method completing such a payment is judged as it pays.
        final boolean accepted = paid == PricedMethod.BANK && (payment.getWaitingOn() == Payment.WaitingOn.SETTLING
                || payment.getWaitingOn() == Payment.WaitingOn.VERIFY_BANK);
        return !accepted && payment.isPayerPaysFee() && paid != null && paid.ownPrice() && config != null
                && PricedMethod.appliesTo(config.getType())
                && methodTotal(payment, paid, config) > payment.getTotalChargedCents();
    }

    /** What {@code payment} totals when its payer covers fees by {@code method}. */
    private static long methodTotal(final Payment payment, final PricedMethod method,
            final PaymentProcessorConfig config) {
        return PaymentCommands.feesFor(config, payment.isPayerPaysFee(), payment.getCreditTotalCents(),
                payment.getDonationCents(), method).totalCents();
    }

    /** The payer's words for a capture held by {@link #wrongMethodReason}. */
    static String heldMethodKey(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config) {
        if (notAllowed(result.methodType(), payment, config)) {
            return "feedback.paymentCommands.heldMethodNotAllowed";
        }
        return PricedMethod.BANK.type().equals(payment.getPricedForMethod())
                ? "feedback.paymentCommands.heldWrongMethod" : "feedback.paymentCommands.heldMethodPrice";
    }
}
