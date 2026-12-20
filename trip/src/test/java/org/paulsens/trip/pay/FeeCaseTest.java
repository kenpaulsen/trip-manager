package org.paulsens.trip.pay;

import java.util.List;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

/** The one fee-case choice the mail, the statement and the result page share. */
public class FeeCaseTest {

    @Test
    public void aPayerPaysFeeAsQuotedWasAdded() {
        assertEquals(FeeCase.of(payment(FeesPaidBy.PAYER, 400L, null)), FeeCase.ADDED);
    }

    /** The F4 case: a fee over the quote is not all "added to the total"; part came out of the credit. */
    @Test
    public void aPayerPaysFeeOverTheQuoteIsOverQuote() {
        assertEquals(FeeCase.of(payment(FeesPaidBy.PAYER, 400L, 50L)), FeeCase.OVER_QUOTE);
    }

    @Test
    public void aCoveredBankTotalPaidOtherwiseCameFromTheCredit() {
        final Payment payment = payment(FeesPaidBy.PAYER, 0L, 72L);
        payment.setBankFeeCovered(Boolean.TRUE);
        payment.setPricedForMethod("us_bank_account");
        assertEquals(FeeCase.of(payment), FeeCase.FROM_CREDIT);
    }

    @Test
    public void anOrganizationPaidFeeWasCovered() {
        assertEquals(FeeCase.of(payment(FeesPaidBy.ORGANIZATION, 400L, null)), FeeCase.COVERED);
    }

    @Test
    public void noFeeSaysNothing() {
        assertEquals(FeeCase.of(payment(FeesPaidBy.PAYER, 0L, null)), FeeCase.NONE);
        assertEquals(FeeCase.of(payment(FeesPaidBy.ORGANIZATION, 0L, null)), FeeCase.NONE);
    }

    private static Payment payment(final FeesPaidBy paidBy, final long creditFee, final Long shortfall) {
        final Payment payment = Payment.builder().tripId("trip").orgId("org").feesPaidBy(paidBy)
                .allocations(List.of(new Payment.Allocation(Person.Id.from("p1"), 10_000L))).build();
        payment.setCreditFeeCents(creditFee);
        payment.setFeeShortfallCents(shortfall);
        return payment;
    }
}
