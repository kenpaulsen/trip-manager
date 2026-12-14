package org.paulsens.trip.pay;

import java.util.List;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class FakeProcessorTest {

    @Test
    public void ordersRoundTripThroughTheFakeCheckout() {
        final FakeProcessor fake = new FakeProcessor();
        assertEquals(fake.type(), ProcessorType.FAKE);

        final Payment payment = Payment.builder()
                .payerId(Person.Id.newInstance()).totalChargedCents(250000L).build();
        final PaymentProcessor.CreatedOrder order = fake.createOrder(payment, "desc",
                "http://localhost/return?trip=t&payment=p", "http://localhost/cancel");
        assertTrue(order.orderRef().startsWith("FAKE-"));
        assertTrue(order.approvalUrl().startsWith("/trip/fakeCheckout.jsf?token=FAKE-"));
        assertTrue(order.approvalUrl().contains("return="), "The checkout page needs both URLs");

        final PaymentProcessor.CaptureResult result = fake.capture(order.orderRef());
        assertEquals(result.status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        assertEquals(result.grossCents(), 250000L, "The capture answers what the ORDER was created for");
        assertTrue(result.captureId().startsWith("CAP-"));
        assertTrue(result.actualFeeCents().isPresent());
    }

    /** "A card that costs more": the capture's fee is $3.00 over the fake's own rate, the order otherwise alike. */
    @Test
    public void aHighFeeOrderReportsAFeeThreeDollarsOverTheRate() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment normal = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(5000L).build();
        final Payment high = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(5000L).build();
        final String normalRef = fake.createOrder(normal, "desc", "http://r", "http://c").orderRef();
        final String highRef = fake.createOrder(high, "desc", "http://r", "http://c").orderRef();
        assertTrue(FakeProcessor.markHighFee(highRef));
        assertFalse(FakeProcessor.markHighFee(null));
        final PaymentProcessor.CaptureResult usual = fake.capture(normalRef);
        final PaymentProcessor.CaptureResult costly = fake.capture(highRef);
        assertEquals(costly.status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        assertEquals(costly.grossCents(), usual.grossCents(), "the same amount collected");
        assertEquals(costly.actualFeeCents().getAsLong(),
                usual.actualFeeCents().getAsLong() + FakeProcessor.HIGH_FEE_EXTRA_CENTS);
    }

    /**
     * What the inline fake offers, as Stripe's computed list would: its stand-in dashboard (card, Link, the bank
     * debit, Affirm, Klarna) within what the payment may be paid by; the redirect fake says nothing. Step 1's pick
     * re-prices the order (the form learns what it offers from the client secret, not the order).
     */
    @Test
    public void theInlineFakeOffersItsDashboardAndAPickRepricesTheOrder() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment payment = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(2124L).build();
        payment.setAllowedMethodTypes(PricedMethod.allowedTypes());
        final PaymentProcessor.CreatedOrder order = fake.createOrder(payment, "desc", "http://r", "http://c");
        assertEquals(order.inline().offeredTypes(), List.of("card", "link", "us_bank_account", "affirm", "klarna"));
        final Payment older = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(2124L).build();
        assertEquals(fake.createOrder(older, "desc", "http://r", "http://c").inline().offeredTypes(),
                List.of("card", "link", "us_bank_account", "affirm", "klarna"), "no list: the dashboard");
        final Payment bank = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(2017L).build();
        bank.setAllowedMethodTypes(PricedMethod.BANK.pickedNames());
        assertEquals(fake.createOrder(bank, "desc", "http://r", "http://c").inline().offeredTypes(),
                List.of("link", "us_bank_account"), "within the payment's own list");
        assertNull(new FakeProcessor().createOrder(payment, "desc", "http://r", "http://c").inline(),
                "the redirect fake has no inline form, so says nothing");

        assertEquals(fake.narrow(order.orderRef(), 2017L, List.of("us_bank_account")),
                PaymentProcessor.Repriced.REPRICED);
        assertEquals(fake.capture(order.orderRef()).grossCents(), 2017L, "the pick's total is what it collects");
    }

    @Test
    public void theInlineFakeAnswersAClientSecretAndCanSettleLater() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment payment = Payment.builder()
                .payerId(Person.Id.newInstance()).totalChargedCents(5000L).build();
        final PaymentProcessor.CreatedOrder order = fake.createOrder(payment, "desc", "http://r", "http://c");
        assertTrue(order.isInline());
        assertEquals(order.inline().publishableKey(), "pk_fake");
        assertEquals(order.inline().clientSecret(), order.orderRef());
        // A payment started for one method tells the fake's form what its intent offers, as Stripe's intent does.
        final Payment bank = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(5000L).build();
        bank.setAllowedMethodTypes(PricedMethod.BANK.pickedNames());
        bank.setStartedForMethod("us_bank_account");
        final PaymentProcessor.CreatedOrder bankOrder = fake.createOrder(bank, "desc", "http://r", "http://c");
        assertEquals(bankOrder.inline().clientSecret(), bankOrder.orderRef() + "_secret_us_bank_account,link");
        assertEquals(order.inline().scriptUrl(), null, "null = the page's own fake Stripe.js");

        assertTrue(FakeProcessor.markAsync(order.orderRef()));
        final PaymentProcessor.CaptureResult settling = fake.capture(order.orderRef());
        assertEquals(settling.status(), PaymentProcessor.CaptureResult.Status.PENDING);
        assertTrue(settling.isSettling());
        assertEquals(FakeProcessor.settle(order.orderRef()), payment.getPaymentId());
        assertEquals(fake.capture(order.orderRef()).status(), PaymentProcessor.CaptureResult.Status.COMPLETED);

        assertEquals(FakeProcessor.settle("FAKE-unknown"), null);
        assertTrue(!FakeProcessor.markAsync(null));
        fake.cancel(order.orderRef());
        assertEquals(fake.capture(order.orderRef()).status(), PaymentProcessor.CaptureResult.Status.FAILED,
                "a cancelled order is gone");
        fake.cancel(null);
    }

    @Test
    public void aBankAccountThatNeedsVerifyingWaitsThenSettlesOrIsDropped() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment payment = Payment.builder()
                .payerId(Person.Id.newInstance()).totalChargedCents(5000L).build();
        final String ref = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertTrue(FakeProcessor.markVerify(ref));
        final PaymentProcessor.CaptureResult waiting = fake.capture(ref);
        assertEquals(waiting.status(), PaymentProcessor.CaptureResult.Status.PENDING);
        assertEquals(waiting.next().kind(), PaymentProcessor.NextStep.Kind.VERIFY_BANK);
        assertTrue(waiting.next().url().startsWith("/trip/fakeCheckout.jsf?verifyBank=1&token=" + ref));
        assertEquals(waiting.next().microdepositType(), "descriptor_code");
        assertTrue(waiting.next().depositsBy() != null);
        assertEquals(fake.cancel(ref), PaymentProcessor.OrderState.OPEN, "nothing moved before verification");

        final String verified = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        FakeProcessor.markVerify(verified);
        assertEquals(FakeProcessor.verifyBank(verified, true), payment.getPaymentId());
        assertTrue(fake.capture(verified).isSettling(), "verified: the debit settles like any bank payment");
        assertEquals(FakeProcessor.verifyBank(verified, true), null, "no longer waiting on verification");
        FakeProcessor.settle(verified);
        assertEquals(fake.capture(verified).methodType(), "us_bank_account");

        final String expired = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        FakeProcessor.markVerify(expired);
        assertEquals(FakeProcessor.verifyBank(expired, false), payment.getPaymentId());
        assertEquals(fake.capture(expired).status(), PaymentProcessor.CaptureResult.Status.FAILED);
        assertTrue(!FakeProcessor.markVerify(null) && !FakeProcessor.markVerify("FAKE-unknown"));
        assertEquals(FakeProcessor.verifyBank(null, true), null);
    }

    @Test
    public void inlineIsAConfigFlag() {
        final org.paulsens.trip.model.PaymentProcessorConfig inline =
                org.paulsens.trip.model.PaymentProcessorConfig.builder().type(ProcessorType.FAKE)
                        .publicConfig(java.util.Map.of("inline", "TRUE")).build();
        assertTrue(FakeProcessor.isInline(inline));
        assertTrue(!FakeProcessor.isInline(new org.paulsens.trip.model.PaymentProcessorConfig()));
        assertTrue(!FakeProcessor.isInline(null));
    }

    @Test
    public void processorExceptionsCarryPayerSafeMessages() {
        assertEquals(new PaymentProcessor.ProcessorException("refused").getMessage(), "refused");
        final PaymentProcessor.ProcessorException chained = new PaymentProcessor.ProcessorException(
                "refused", new IllegalStateException("io"));
        assertEquals(chained.getCause().getMessage(), "io");
    }

    @Test
    public void anUnknownOrderFailsInsteadOfInventingMoney() {
        assertEquals(new FakeProcessor().capture("FAKE-never-created").status(),
                PaymentProcessor.CaptureResult.Status.FAILED);
    }
    /** The refund and re-pricing stand-ins behave like Stripe's: cumulative refunds, re-price only a live order. */
    @Test
    public void refundsAreCumulativeAndRePricingMovesTheOrder() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment payment = Payment.builder()
                .payerId(Person.Id.newInstance()).totalChargedCents(10000L).build();
        final String ref = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertEquals(fake.refundedCents(ref).getAsLong(), 0L, "nothing refunded yet reads as zero, not unknown");
        assertTrue(fake.refundedCents("FAKE-unknown").isEmpty(), "an unknown order is unknown");
        assertEquals(FakeProcessor.refund(ref, 2500L), payment.getPaymentId());
        assertEquals(fake.refundedCents(ref).getAsLong(), 2500L);
        assertEquals(FakeProcessor.refund(ref, 10000L), payment.getPaymentId(), "the full amount replaces it");
        assertEquals(fake.refundedCents(ref).getAsLong(), 10000L);
        assertEquals(FakeProcessor.refund(ref, 10001L), null, "never more than was charged");
        assertEquals(FakeProcessor.refund(ref, -1L), null);
        assertEquals(FakeProcessor.refund("FAKE-unknown", 1L), null);

        assertEquals(fake.reprice(ref, 10100L), PaymentProcessor.Repriced.REPRICED);
        assertEquals(fake.capture(ref).grossCents(), 10100L, "the capture answers the re-priced amount");
        assertEquals(fake.capture(ref).methodType(), "card");
        org.testng.Assert.assertThrows(PaymentProcessor.ProcessorException.class,
                () -> fake.reprice("FAKE-unknown", 5L));
        org.testng.Assert.assertThrows(PaymentProcessor.ProcessorException.class, () -> fake.reprice(ref, 0L));
    }

    /**
     * "Pay with Klarna" (S7): the capture reports Klarna as Stripe does when it comes through Link (method
     * {@code link}, Klarna's fee), and each kind carries the facts the receipt prints (S4).
     */
    @Test
    public void klarnaIsMarkedPerOrderAndEachCaptureSaysWhatPaid() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment payment = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(2160L).build();
        final String klarna = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        final String card = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertTrue(FakeProcessor.markKlarna(klarna));
        assertFalse(FakeProcessor.markKlarna("FAKE-unknown"));
        assertFalse(FakeProcessor.markKlarna(null));
        assertEquals(fake.capture(klarna).paidBy(), Payment.PaidBy.ofType("link"));
        assertEquals(fake.capture(klarna).actualFeeCents().getAsLong(), 159L, "round(2160 x 5.99%) + 30");
        assertEquals(fake.capture(card).paidBy(), new Payment.PaidBy("card", "visa", "4242", null, null));
        assertEquals(fake.capture(card).actualFeeCents().getAsLong(), 124L, "round(2160 x 3.49%) + 49");
        final String link = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertTrue(FakeProcessor.markLink(link));
        assertFalse(FakeProcessor.markLink("FAKE-unknown"));
        assertFalse(FakeProcessor.markLink(null));
        assertEquals(fake.capture(link).paidBy(), Payment.PaidBy.ofType("link"), "Link's own button");
        assertEquals(fake.capture(link).actualFeeCents().getAsLong(), 124L, "a card through Link: the card's fee");
        assertTrue(FakeProcessor.markAsync(card));
        assertEquals(FakeProcessor.settle(card), payment.getPaymentId());
        assertEquals(fake.capture(card).paidBy(),
                new Payment.PaidBy("us_bank_account", null, "6789", null, "STRIPE TEST BANK"));

        final FakeProcessor redirect = new FakeProcessor();
        final String paypalLike = redirect.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertEquals(redirect.capture(paypalLike).status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        org.testng.Assert.assertNull(redirect.capture(paypalLike).paidBy(),
                "the PayPal stand-in names no method, as PayPal does not");
    }

    /**
     * Like Stripe, nothing stops a card from paying a bank price: the capture completes and names "card", so
     * local mode reaches the hold that {@code PaymentCommands} puts on it.
     */
    @Test
    public void aCardCanPayABankPriceAndTheCaptureSaysSo() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment payment = Payment.builder().payerId(Person.Id.newInstance()).totalChargedCents(10349L).build();
        final String ref = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertEquals(fake.reprice(ref, 10081L), PaymentProcessor.Repriced.REPRICED);
        final PaymentProcessor.CaptureResult card = fake.capture(ref);
        assertEquals(card.status(), PaymentProcessor.CaptureResult.Status.COMPLETED, "nothing refuses the card");
        assertEquals(card.grossCents(), 10081L);
        assertEquals(card.methodType(), "card");

        assertTrue(FakeProcessor.markAsync(ref));
        assertEquals(fake.cancel(ref), PaymentProcessor.OrderState.SETTLING, "a debit in flight cannot be canceled");
        assertTrue(fake.capture(ref).isSettling());
        assertEquals(FakeProcessor.settle(ref), payment.getPaymentId());
        final PaymentProcessor.CaptureResult bank = fake.capture(ref);
        assertEquals(bank.status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        assertEquals(bank.grossCents(), 10081L);
        assertEquals(bank.methodType(), "us_bank_account");

        // An open order is released by a cancel.
        final String other = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertEquals(fake.capture(other).status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        assertEquals(fake.cancel(other), PaymentProcessor.OrderState.OPEN);
        assertEquals(fake.capture(other).status(), PaymentProcessor.CaptureResult.Status.FAILED, "released");
        assertEquals(fake.cancel(null), PaymentProcessor.OrderState.OPEN);
    }

    /** A cancel the processor cannot be asked: every one answers UNKNOWN and the order waits as it was. */
    @Test
    public void anOrderWhoseCancelIsRefusedKeepsWaiting() {
        final FakeProcessor fake = new FakeProcessor(true);
        final Payment payment = Payment.builder()
                .payerId(Person.Id.newInstance()).totalChargedCents(4200L).build();
        final String ref = fake.createOrder(payment, "desc", "http://r", "http://c").orderRef();
        assertTrue(FakeProcessor.markVerify(ref));
        assertTrue(FakeProcessor.refuseCancel(ref));
        assertEquals(fake.cancel(ref), PaymentProcessor.OrderState.UNKNOWN);
        assertEquals(fake.cancel(ref), PaymentProcessor.OrderState.UNKNOWN, "every cancel, not only the first");
        assertEquals(fake.capture(ref).next().kind(), PaymentProcessor.NextStep.Kind.VERIFY_BANK,
                "still waiting on verification");
        assertFalse(FakeProcessor.refuseCancel("FAKE-nope"), "an unknown order");
        assertFalse(FakeProcessor.refuseCancel(null));
    }
}
