package org.paulsens.trip.action;

import java.util.List;
import java.util.OptionalLong;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.PaymentProcessor;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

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

    private static PaymentProcessor.CaptureResult fee(final long feeCents) {
        return new PaymentProcessor.CaptureResult(PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_cap", 52065L,
                OptionalLong.of(feeCents), "card");
    }
}
