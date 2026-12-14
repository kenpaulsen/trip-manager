package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import org.mockito.Mockito;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PricedMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The amounts step's fee range ({@link PayFeeRange}): the card's fee and every enabled method's, under the trip's
 * fee rule, with one figure whenever the method makes no difference.
 */
public class PayFeeRangeTest {
    private static final long CREDIT = 10_000L;
    private static final Trip TRIP = Trip.builder().id("t1").title("Rome 2027").people(new ArrayList<>()).build();

    @Test
    public void theRangeRunsFromTheCheapestEnabledMethodToTheDearest() {
        final PaymentProcessorConfig config = stripe(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        final PayFeeRange.Range range = range(payerPays(false), config,
                List.of("card", "link", "us_bank_account", "klarna")).forTrip(TRIP, CREDIT, 0L, false);
        assertEquals(range.lowFeeCents(), fee(config, PricedMethod.BANK), "the bank debit is the cheapest");
        assertEquals(range.highFeeCents(), fee(config, PricedMethod.KLARNA), "Klarna the dearest");
        assertTrue(range.varies());
        assertTrue(range.totalIsCards(), "the total, the card's, says so");
        assertFalse(range.cardOnly());
        assertEquals(range.lowFeeFormatted(), "$" + String.format("%.2f", fee(config, PricedMethod.BANK) / 100.0));
    }

    @Test
    public void aCoveredBankDebitCostsThePayerNothing() {
        final PayFeeRange.Range range = range(payerPays(true), stripe(PaymentProcessorConfig.ProcessorMode.SANDBOX),
                List.of("card", "us_bank_account")).forTrip(TRIP, CREDIT, 0L, false);
        assertEquals(range.lowFeeCents(), 0L);
        assertEquals(range.lowFeeFormatted(), "$0.00");
        assertTrue(range.varies());
    }

    @Test
    public void methodsPricedAsTheCardMakeOneFigureAndNoLabel() {
        final PaymentProcessorConfig config = stripe(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        final PayFeeRange.Range range = range(payerPays(false), config,
                List.of("card", "link", "apple_pay", "amazon_pay", "something_new")).forTrip(TRIP, CREDIT, 0L, false);
        assertEquals(range.lowFeeCents(), fee(config, PricedMethod.CARD));
        assertEquals(range.highFeeCents(), fee(config, PricedMethod.CARD),
                "unpriced and unknown types are not counted");
        assertFalse(range.varies());
        assertFalse(range.totalIsCards());
    }

    @Test
    public void theCardIsAlwaysCountedSoTheQuotedFigureIsInsideTheRange() {
        final PaymentProcessorConfig config = stripe(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        final PayFeeRange.Range range = range(payerPays(false), config, List.of("klarna"))
                .forTrip(TRIP, CREDIT, 0L, false);
        assertEquals(range.lowFeeCents(), fee(config, PricedMethod.CARD));
        assertEquals(range.highFeeCents(), fee(config, PricedMethod.KLARNA));
    }

    @Test
    public void aStripeThatCouldNotSayLabelsTheCardsFigures() {
        final PaymentProcessorConfig config = stripe(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        final PayFeeRange.Range silent = range(payerPays(false), config, null).forTrip(TRIP, CREDIT, 0L, false);
        assertTrue(silent.cardOnly());
        assertFalse(silent.varies());
        assertTrue(silent.totalIsCards());
        assertEquals(silent.lowFeeCents(), fee(config, PricedMethod.CARD));

        final PayFeeRange.Range unbuilt = new PayFeeRange(trip -> payerPays(false), trip -> config,
                PayFeeRangeTest::unbuildable).forTrip(TRIP, CREDIT, 0L, false);
        assertTrue(unbuilt.cardOnly(), "a processor that cannot be built says nothing either");
    }

    @Test
    public void theInlineFakeAnswersItsDashboardAndTheRedirectFakeNothing() {
        final PaymentProcessorConfig fake = PaymentProcessorConfig.builder().type(ProcessorType.FAKE)
                .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX).build();
        final PayFeeRange.Range inline = new PayFeeRange(trip -> payerPays(false), trip -> fake,
                (c, test) -> new FakeProcessor(true)).forTrip(TRIP, CREDIT, 0L, false);
        assertTrue(inline.varies());
        assertFalse(inline.cardOnly());
        final PayFeeRange.Range redirect = new PayFeeRange(trip -> payerPays(false), trip -> fake,
                (c, test) -> new FakeProcessor()).forTrip(TRIP, CREDIT, 0L, false);
        assertFalse(redirect.varies());
        assertFalse(redirect.totalIsCards(),
                "only Stripe's silence is labeled: the redirect fake is PayPal's stand-in");
    }

    @Test
    public void noRangeWhenTheOrganizationPaysOrNothingIsPriced() {
        final Counting counting = new Counting();
        final PaymentProcessorConfig stripe = stripe(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        final TripPaymentConfig orgPays = TripPaymentConfig.builder().feesPaidBy(FeesPaidBy.ORGANIZATION).build();
        assertFalse(new PayFeeRange(trip -> orgPays, trip -> stripe, counting)
                .forTrip(TRIP, CREDIT, 0L, false).totalIsCards());
        final PaymentProcessorConfig payPal = PaymentProcessorConfig.builder().type(ProcessorType.PAYPAL).build();
        assertFalse(new PayFeeRange(trip -> payerPays(false), trip -> payPal, counting)
                .forTrip(TRIP, CREDIT, 0L, false).totalIsCards());
        assertFalse(new PayFeeRange(trip -> payerPays(false), trip -> null, counting)
                .forTrip(TRIP, CREDIT, 0L, false).totalIsCards());
        assertFalse(new PayFeeRange(trip -> payerPays(false), trip -> stripe, counting)
                .forTrip(null, CREDIT, 0L, false).totalIsCards());
        assertTrue(counting.asked.isEmpty(), "the processor is never asked: " + counting.asked);
    }

    @Test
    public void theKeySetIsTheOneAStartWouldUse() {
        final Counting counting = new Counting();
        final PaymentProcessorConfig live = stripe(PaymentProcessorConfig.ProcessorMode.LIVE);
        final PayFeeRange ranges = new PayFeeRange(trip -> payerPays(false), trip -> live, counting);
        ranges.forTrip(TRIP, CREDIT, 0L, false);
        ranges.forTrip(TRIP, CREDIT, 0L, true);
        assertEquals(counting.asked, List.of(false, true), "a live config's live dashboard; the dry run's test one");
    }

    @Test
    public void theDonationsFeeHasItsOwnRange() {
        final PaymentProcessorConfig config = stripe(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        final PayFeeRange.Range range = range(payerPays(true), config, List.of("card", "us_bank_account", "klarna"))
                .forTrip(TRIP, CREDIT, 5_000L, false);
        assertTrue(range.donationVaries());
        assertEquals(range.lowDonationFeeCents(), PaymentCommands.feesFor(config, true, CREDIT, 5_000L,
                PricedMethod.BANK).donationFeeCents(), "the organization's on the donation, covered or not");
        assertEquals(range.highDonationFeeFormatted(), String.format("$%.2f", PaymentCommands.feesFor(config, true,
                CREDIT, 5_000L, PricedMethod.KLARNA).donationFeeCents() / 100.0));
        assertEquals(range.lowDonationFeeFormatted(), String.format("$%.2f", range.lowDonationFeeCents() / 100.0));
        assertEquals(range.highFeeFormatted(), String.format("$%.2f", range.highFeeCents() / 100.0));
    }

    // ------------------------------------------------------------------ fixtures

    /** A processor builder that records the key set each build asked for (true: the test keys). */
    private static final class Counting implements BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> {
        private final List<Boolean> asked = new ArrayList<>();

        @Override
        public PaymentProcessor apply(final PaymentProcessorConfig config, final Boolean testKeys) {
            asked.add(testKeys);
            return new FakeProcessor(true);
        }
    }

    private static PaymentProcessor unbuildable(final PaymentProcessorConfig config, final Boolean testKeys) {
        throw new PaymentProcessor.ProcessorException("Stripe keys are not configured.");
    }

    private static PayFeeRange range(final TripPaymentConfig effective, final PaymentProcessorConfig config,
            final List<String> enabled) {
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.enabledTypes()).thenReturn(enabled);
        return new PayFeeRange(trip -> effective, trip -> config, (c, test) -> processor);
    }

    private static TripPaymentConfig payerPays(final boolean bankCovered) {
        return TripPaymentConfig.builder().feesPaidBy(FeesPaidBy.PAYER).bankFeeCovered(bankCovered).build();
    }

    private static PaymentProcessorConfig stripe(final PaymentProcessorConfig.ProcessorMode mode) {
        return PaymentProcessorConfig.builder().type(ProcessorType.STRIPE).mode(mode).build();
    }

    private static long fee(final PaymentProcessorConfig config, final PricedMethod method) {
        return PaymentCommands.feesFor(config, true, CREDIT, 0L, method).creditFeeCents();
    }
}
