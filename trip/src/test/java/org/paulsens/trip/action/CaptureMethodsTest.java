package org.paulsens.trip.action;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PricedMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * {@link CaptureMethods#shortfallCents} alone (docs/payments.md, "A fee higher than quoted is the payer's"); the
 * capture flows around it are {@code PaymentCommandsTest}'s.
 */
public class CaptureMethodsTest {
    private static final PaymentProcessorConfig PRICES_METHODS = PaymentProcessorConfig.builder()
            .type(ProcessorType.FAKE).build();

    /**
     * The shortfall's bounds, against the stored quote ($0.65 on the credits plus the organization's $17.45 on the
     * donation): a cent over it is rounding; a fee over it by more than the credits shortens them to nothing, never
     * below (a donation's fee is the organization's, so a large one cannot drive a credit row negative); an
     * organization that covers fees, a processor that prices no methods, and a capture with no fee yet short nothing.
     */
    @Test
    public void aShortfallIsRoundingFreeAndNeverMoreThanTheCredits() {
        final Payment payment = Payment.builder().feesPaidBy(FeesPaidBy.PAYER)
                .allocations(List.of(new Payment.Allocation(Person.Id.newInstance(), 1000L)))
                .donationCents(50000L).creditFeeCents(65L).donationFeeCents(1745L).build();
        assertEquals(CaptureMethods.shortfallCents(payment, fee(1810L), PRICES_METHODS), 0L, "the quote itself");
        assertEquals(CaptureMethods.shortfallCents(payment, fee(1811L), PRICES_METHODS), 0L, "a cent is rounding");
        assertEquals(CaptureMethods.shortfallCents(payment, fee(1812L), PRICES_METHODS), 2L);
        assertEquals(CaptureMethods.shortfallCents(payment, fee(6810L), PRICES_METHODS), 1000L,
                "never more than the credits");
        assertEquals(CaptureMethods.shortfallCents(payment, new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_cap", 52065L, OptionalLong.empty(), "card"),
                PRICES_METHODS), 0L, "no fee to judge");
        assertEquals(CaptureMethods.shortfallCents(payment, fee(6810L),
                PaymentProcessorConfig.builder().type(ProcessorType.PAYPAL).build()), 0L, "prices no methods");
        payment.setFeesPaidBy(FeesPaidBy.ORGANIZATION);
        assertEquals(CaptureMethods.shortfallCents(payment, fee(6810L), PRICES_METHODS), 0L,
                "the organization absorbs whatever the processor takes");
    }

    /**
     * A bank debit the trip covers the fee of (the owner, 2026-12-14): the payer was quoted no fee, so whatever the
     * processor takes, the organization's, never shorts the credit; nor does it wait for the fee. The cover follows
     * what PAID (the review of 2026-12-14): anything else paying the bank-priced total keeps its own fee.
     */
    @Test
    public void onlyACoveredBankDebitShortsNothingAndWaitsForNoFee() {
        final Payment payment = Payment.builder().feesPaidBy(FeesPaidBy.PAYER)
                .allocations(List.of(new Payment.Allocation(Person.Id.newInstance(), 2000L)))
                .creditFeeCents(17L).build();
        payment.setBankFeeCovered(Boolean.TRUE);
        payment.setPricedForMethod("us_bank_account");
        assertEquals(CaptureMethods.shortfallCents(payment, paidBy("us_bank_account", OptionalLong.of(90L)),
                PRICES_METHODS), 0L, "a bank debit: the organization's fee");
        assertFalse(CaptureMethods.awaitsFee(payment, paidBy("us_bank_account", OptionalLong.empty()),
                PRICES_METHODS), "nothing a bank debit credits depends on the fee");
        assertEquals(CaptureMethods.shortfallCents(payment, paidBy("link", OptionalLong.of(90L)), PRICES_METHODS),
                73L, "Link at the bank's price: its fee over the quote is the payer's");
        assertTrue(CaptureMethods.awaitsFee(payment, paidBy("link", OptionalLong.empty()), PRICES_METHODS),
                "Link's credit follows its fee");
        assertEquals(CaptureMethods.shortfallCents(payment, fee(90L), PRICES_METHODS), 73L,
                "a card's fee is the payer's");
    }

    private static PaymentProcessor.CaptureResult paidBy(final String type, final OptionalLong feeCents) {
        return new PaymentProcessor.CaptureResult(PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_cap", 2000L,
                feeCents, type);
    }

    /**
     * Stripe's dashboard alone decides what is offered (the owner, 2026-12-14): an older payment that kept no list is
     * judged by whether the method is priced, and a switch an older config still stores ("off") is never read.
     */
    @Test
    public void anOlderPaymentIsJudgedByThePriceListNeverAStoredSwitch() {
        final PaymentProcessorConfig bankOff = PaymentProcessorConfig.builder().type(ProcessorType.STRIPE)
                .methods(Map.of("us_bank_account", new PaymentProcessorConfig.MethodSetting(false, null, null, null)))
                .build();
        final Payment older = Payment.builder().feesPaidBy(FeesPaidBy.PAYER).build();
        assertTrue(CaptureMethods.offers(older, PricedMethod.BANK, bankOff), "the stored switch is not read");
        assertTrue(CaptureMethods.offers(older, PricedMethod.AFFIRM, bankOff), "priced");
        assertFalse(CaptureMethods.offers(older, PricedMethod.CASHAPP, bankOff), "not priced yet");
        assertFalse(CaptureMethods.notAllowed("us_bank_account", older, bankOff));
        assertTrue(CaptureMethods.notAllowed("amazon_pay", older, bankOff));
        older.setAllowedMethodTypes(PricedMethod.CARD.pickedNames());
        assertFalse(CaptureMethods.offers(older, PricedMethod.BANK, bankOff), "a payment's own list wins");
    }

    private static PaymentProcessor.CaptureResult fee(final long feeCents) {
        return new PaymentProcessor.CaptureResult(PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_cap", 52065L,
                OptionalLong.of(feeCents), "card");
    }
}
