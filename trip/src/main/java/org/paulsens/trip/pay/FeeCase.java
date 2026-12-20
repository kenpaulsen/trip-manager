package org.paulsens.trip.pay;

import org.paulsens.trip.model.Payment;

/**
 * Which processor-fee case a payment is in, chosen ONCE here so the confirmation mail ({@code PaymentMailer}), the
 * payment statement ({@code PaymentStatement}) and the result page ({@code PaymentResults}) can never disagree: each
 * maps the case to its own words. They once each carried a copy of this ladder, and the copies drifted (the statement
 * called a fee over the quote "added to the total" when the extra had come out of the credit).
 */
public enum FeeCase {
    /** A bank-priced total the trip covers the fee of, paid some other way: its fee came out of the credit. */
    FROM_CREDIT,
    /** The payer pays the fee, and the processor's fee was over the quote: the extra came out of the credit. */
    OVER_QUOTE,
    /** The payer pays the fee, as quoted: it was added to the total. */
    ADDED,
    /** The organization paid the fee. */
    COVERED,
    /** No fee to speak of. */
    NONE;

    /** The case {@code payment} is in; a credit short of its entered amounts comes first, so it is never hidden. */
    public static FeeCase of(final Payment payment) {
        if (payment.getCreditShortCents() > 0L) {
            return payment.isPayerPaysFee() ? OVER_QUOTE : FROM_CREDIT;
        }
        if (payment.getCreditFeeCents() <= 0L) {
            return NONE;
        }
        return payment.isPayerPaysFee() ? ADDED : COVERED;
    }
}
