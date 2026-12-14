package org.paulsens.trip.action;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.action.PaymentCommands.Completion;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.pay.PaymentProcessor;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/** The payer's words for every kind of outcome: each has a headline, a body and a timeline that ends somewhere. */
public class PaymentResultsTest {
    private static final ZoneId PACIFIC = ZoneId.of("America/Los_Angeles");

    private static Payment payment() {
        final Payment payment = Payment.builder().payerId(Person.Id.newInstance()).tripId("trip-1")
                .totalChargedCents(104_113L).createdAt(LocalDateTime.of(2026, 12, 10, 0, 12)).build();
        return payment;
    }

    private static PaymentResults.Facts facts(final boolean mail) {
        return new PaymentResults.Facts("Center for Peace West", "Stripe", List.of("2027 Jan: Guadalupe"), mail,
                PACIFIC);
    }

    private static Completion describe(final Completion outcome, final Payment payment, final boolean mail) {
        return PaymentResults.describe(outcome, payment, facts(mail));
    }

    @Test
    public void everyKindHasWordsATimeAndATimeline() {
        for (final String kind : List.of(PaymentResults.RECEIVED, PaymentResults.SANDBOX, PaymentResults.CANCELED,
                PaymentResults.FAILED, PaymentResults.DECLINED, PaymentResults.SETTLING, PaymentResults.VERIFY_BANK,
                PaymentResults.UNFINISHED, PaymentResults.CHECKING, PaymentResults.HELD, PaymentResults.RECORDING)) {
            final Completion outcome = describe(Completion.of("pending", "Held: why").as(kind), payment(), true);
            assertNotNull(outcome.getHeadline(), kind);
            assertNotNull(outcome.getBody(), kind);
            assertFalse(outcome.getHeadline().startsWith("???"), kind + ": " + outcome.getHeadline());
            assertEquals(outcome.getStartedAt(), "2026-12-10T00:12:00Z", kind);
            assertTrue(outcome.getStartedText().startsWith("Dec 9, 2026 4:12 PM"), outcome.getStartedText());
            assertEquals(outcome.getAmountFormatted(), "$1,041.13");
            assertEquals(outcome.getOrgName(), "Center for Peace West");
            assertEquals(outcome.getTripTitles(), "2027 Jan: Guadalupe");
            assertEquals(outcome.getProcessorName(), "Stripe");
            assertEquals(outcome.getTripId(), "trip-1");
            assertTrue(outcome.isMailExpected());
            assertTrue(outcome.getSteps().size() >= 2, kind);
            assertEquals(outcome.getSteps().get(0).state(), PaymentResults.DONE, kind);
            outcome.getSteps().forEach(step -> assertFalse(step.label().startsWith("???"), step.label()));
        }
    }

    /**
     * A payment the processor has, waiting only on its fee before it goes on the balance: received, in a moment, and
     * a timeline whose last step is on its way.
     */
    @Test
    public void aPaymentWaitingOnItsFeeSaysItWasReceived() {
        final Completion recording = describe(Completion.of("pending", null).as(PaymentResults.RECORDING), payment(),
                true);
        assertEquals(PaymentResults.severityOf(PaymentResults.RECORDING), "info");
        assertEquals(recording.getHeadline(), Text.get("feedback.paymentResult.received.headline"));
        assertEquals(recording.getBody(), Text.get("feedback.paymentResult.recording.body", "Stripe"));
        assertEquals(recording.getNext(), Text.get("feedback.paymentResult.recording.next"));
        assertEquals(recording.getSteps().size(), 3);
        assertEquals(recording.getSteps().get(1).state(), PaymentResults.DONE, "paid");
        assertEquals(recording.getSteps().get(2).state(), PaymentResults.CURRENT, "on the balance, in a moment");
        assertEquals(recording.getSteps().get(2).detail(), Text.get("feedback.paymentResult.detail.inAMoment"));
        assertNull(recording.getPaidAt(), "not on the balance yet");
    }

    /** A payment credited less than entered (its fee was higher than quoted) says by how much, and why. */
    @Test
    public void aShortCreditSaysByHowMuchAndWhy() {
        final Payment payment = payment();
        payment.setAllocations(List.of(new Payment.Allocation(payment.getPayerId(), 10_000L)));
        payment.setFeesPaidBy(FeesPaidBy.PAYER);
        payment.setCreditFeeCents(330L);
        assertEquals(describe(Completion.of("recorded", null), payment, true).getBody(),
                Text.get("feedback.paymentResult.received.body", "Center for Peace West"), "a whole credit");
        payment.setFeeShortfallCents(300L);
        final Completion shortCredit = describe(Completion.of("recorded", null), payment, true);
        assertEquals(shortCredit.getBody(), Text.get("feedback.paymentResult.received.shortBody",
                "Center for Peace West", "$97.00", "$3.00", "$3.30", "$100.00"));
        assertTrue(shortCredit.getBody().startsWith("$97.00 is on your balance with Center for Peace West now, not "
                + "$100.00: the payment method used cost $3.00 more"), shortCredit.getBody());
    }

    /**
     * A bank total the trip covers the fee of, paid some other way: the payer was quoted no fee, so the body says
     * the cover is the bank's only, never a fee "we estimated".
     */
    @Test
    public void aCoveredBankTotalPaidAnotherWaySaysTheCoverIsTheBanks() {
        final Payment payment = payment();
        payment.setAllocations(List.of(new Payment.Allocation(payment.getPayerId(), 2_000L)));
        payment.setFeesPaidBy(FeesPaidBy.PAYER);
        payment.setBankFeeCovered(Boolean.TRUE);
        payment.setPricedForMethod("us_bank_account");
        payment.setCreditFeeCents(17L);
        payment.setFeeShortfallCents(72L);
        assertEquals(describe(Completion.of("recorded", null), payment, true).getBody(),
                Text.get("feedback.paymentResult.received.shortCoveredBody", "Center for Peace West", "$19.28",
                        "$0.72", "$20.00"));
    }

    @Test
    public void theBareStatusesMapToKinds() {
        assertEquals(PaymentResults.kindOf("recorded"), PaymentResults.RECEIVED);
        assertEquals(PaymentResults.kindOf("sandbox"), PaymentResults.SANDBOX);
        assertEquals(PaymentResults.kindOf("cancelled"), PaymentResults.CANCELED);
        assertEquals(PaymentResults.kindOf("failed"), PaymentResults.FAILED);
        assertEquals(PaymentResults.kindOf("notfound"), PaymentResults.NOT_FOUND);
        assertEquals(PaymentResults.kindOf("mismatch"), PaymentResults.HELD);
        assertEquals(PaymentResults.kindOf("pending"), PaymentResults.CHECKING);
        assertEquals(PaymentResults.kindOf(null), PaymentResults.CHECKING);
    }

    /**
     * A finished payment's receipt says when it went on the balance, not when it started, and the timeline's last
     * step carries that moment (owner, 2026-12-10); one still on its way has no paid time.
     */
    @Test
    public void aFinishedPaymentSaysWhenItWasPaid() {
        final Payment payment = payment();
        payment.setRecordedAt(LocalDateTime.of(2026, 12, 11, 5, 35));
        final Completion done = describe(Completion.of("recorded", null), payment, true);
        assertEquals(done.getPaidAt(), "2026-12-11T05:35:00Z");
        assertEquals(done.getPaidText(), "Dec 10, 2026 9:35 PM PST", "in the organization's zone, named");
        assertEquals(done.getSteps().getLast().detail(), "Dec 10, 2026 9:35 PM PST",
                "the moment alone: the next line already promises the receipt");
        assertEquals(done.getSteps().getLast().at(), "2026-12-11T05:35:00Z", "for the reader's clock");
        assertNull(done.getSteps().getFirst().at(), "the start is the receipt's own fact, not a rewritten step");
        assertNull(describe(Completion.of("pending", null).as(PaymentResults.SETTLING), payment, true).getPaidAt(),
                "not finished: the receipt keeps when it started");
        payment.setRecordedAt(null);
        assertEquals(describe(Completion.of("recorded", null), payment, true).getSteps().getLast().detail(),
                "receipt emailed", "no paid time at all: the step says the receipt went out");
        payment.setCapturedAt(LocalDateTime.of(2026, 12, 11, 5, 34));
        assertEquals(describe(Completion.of("recorded", null), payment, true).getPaidAt(), "2026-12-11T05:34:00Z",
                "the capture when the record time is missing");
    }

    /**
     * The timeline's "Paid" step carries when the processor took the money (owner, 2026-12-14), as a moment for the
     * reader's clock; a payment with no capture time keeps a plain step.
     */
    @Test
    public void thePaidStepSaysWhenTheMoneyWasTaken() {
        final Payment payment = payment();
        payment.setCapturedAt(LocalDateTime.of(2026, 12, 11, 5, 34));
        payment.setRecordedAt(LocalDateTime.of(2026, 12, 11, 5, 35));
        for (final String kind : List.of(PaymentResults.RECEIVED, PaymentResults.HELD, PaymentResults.RECORDING)) {
            final PaymentCommands.Step paid = describe(Completion.of("recorded", null).as(kind), payment, true)
                    .getSteps().get(1);
            assertEquals(paid.label(), "Paid", kind);
            assertEquals(paid.detail(), "Dec 10, 2026 9:34 PM PST", kind);
            assertEquals(paid.at(), "2026-12-11T05:34:00Z", kind);
        }
        payment.setRefundedCents(100L);
        assertEquals(describe(Completion.of("recorded", null), payment, true).getSteps().get(1).at(),
                "2026-12-11T05:34:00Z", "a refunded payment's too");
        payment.setCapturedAt(null);
        final PaymentCommands.Step plain = describe(Completion.of("recorded", null), payment, true).getSteps().get(1);
        assertNull(plain.detail(), "no capture time: a plain step");
        assertNull(plain.at());
    }

    @Test
    public void anEmailIsPromisedOnlyWhenOneGoesOut() {
        assertEquals(describe(Completion.of("recorded", null), payment(), true).getNext(),
                "A receipt is on its way to your email.");
        assertNull(describe(Completion.of("recorded", null), payment(), false).getNext());
        assertTrue(describe(Completion.of("pending", null).as(PaymentResults.SETTLING), payment(), true).getNext()
                .startsWith("We will email you"));
        assertFalse(describe(Completion.of("pending", null).as(PaymentResults.SETTLING), payment(), false).getNext()
                .contains("email"), "no From, no template, or a sandbox payment: no promise");
    }

    @Test
    public void verificationSaysWhichDepositsAndWhen() {
        final Completion code = describe(Completion.of("pending", null).as(PaymentResults.VERIFY_BANK)
                .withNext(PaymentProcessor.NextStep.verifyBank("https://v", LocalDate.of(2026, 12, 11),
                        "descriptor_code")), payment(), true);
        assertTrue(code.getBody().contains("one $0.01 deposit"), code.getBody());
        assertTrue(code.getBody().contains("December 11, 2026"), code.getBody());
        assertEquals(code.getSteps().get(1).label(), "Verification deposit arrives");
        assertEquals(code.getSteps().get(1).state(), PaymentResults.CURRENT);
        assertEquals(code.getSteps().get(2).label(), "You enter the code");
        assertEquals(code.getVerifyUrl(), "https://v");

        final Completion amounts = describe(Completion.of("pending", null).as(PaymentResults.VERIFY_BANK)
                .withNext(PaymentProcessor.NextStep.verifyBank("https://v", null, "amounts")), payment(), false);
        assertTrue(amounts.getBody().contains("ACCTVERIFY"), amounts.getBody());
        assertTrue(amounts.getBody().contains("1 to 2 business days"), amounts.getBody());
        assertEquals(amounts.getSteps().get(2).label(), "You enter the amounts");

        final Completion soon = describe(Completion.of("pending", null).as(PaymentResults.VERIFY_BANK)
                .withNext(PaymentProcessor.NextStep.verifyBank("https://v", null, "descriptor_code")), payment(),
                false);
        assertTrue(soon.getBody().contains("1 to 2 business days"), soon.getBody());
        assertTrue(amounts.getBody() != null && amounts.isVerifyBank());
    }

    @Test
    public void aDeclineQuotesTheBankAndTheFailuresSayWhy() {
        final Completion declined = describe(Completion.of("pending", null).as(PaymentResults.DECLINED)
                .withNext(PaymentProcessor.NextStep.declined("Your card was declined.")), payment(), true);
        assertEquals(declined.getNext(), "Your bank said: Your card was declined.");
        assertNull(describe(Completion.of("pending", null).as(PaymentResults.DECLINED)
                .withNext(PaymentProcessor.NextStep.declined(" ")), payment(), true).getNext());
        assertEquals(declined.getSteps().get(1).state(), PaymentResults.FAILED_STEP);

        for (final String[] pair : new String[][] {
                {"payment_method_microdeposit_verification_timeout", "10 days"},
                {"payment_method_microdeposit_verification_attempts_exceeded", "too many tries"},
                {"payment_method_microdeposit_failed", "could not be sent"}}) {
            final Payment failed = payment();
            failed.setStatus(Payment.Status.FAILED);
            failed.setFailureCode(pair[0]);
            final Completion outcome = describe(Completion.of("failed", null), failed, true);
            assertEquals(outcome.getKind(), PaymentResults.VERIFY_FAILED, pair[0]);
            assertTrue(outcome.getBody().contains(pair[1]), outcome.getBody());
        }
        final Payment returned = payment();
        returned.setStatus(Payment.Status.FAILED);
        returned.setFailureCode("insufficient_funds");
        final Completion bank = describe(Completion.of("failed", null), returned, true);
        assertEquals(bank.getKind(), PaymentResults.BANK_RETURNED);
        assertEquals(bank.getNext(), "We emailed you about it.");
        final Payment plain = payment();
        plain.setStatus(Payment.Status.FAILED);
        assertEquals(describe(Completion.of("failed", null), plain, true).getKind(), PaymentResults.FAILED,
                "no code: the plain failure");
    }

    @Test
    public void notFoundHasNoTimelineAndNoReceipt() {
        final Completion none = PaymentResults.describe(Completion.of("notfound", "Unknown payment."), null, null);
        assertEquals(none.getKind(), PaymentResults.NOT_FOUND);
        assertTrue(none.getSteps().isEmpty());
        assertNull(none.getStartedAt());
        final Completion refused = describe(Completion.of("notfound", null), payment(), true);
        assertEquals(refused.getKind(), PaymentResults.NOT_FOUND, "someone else's payment reads the same");
        assertNull(refused.getAmountFormatted(), "and shows nothing of it");
    }

    @Test
    public void aReceiptIsPromisedOnTheVisitThatRecordedItAndReportedAfterThat() {
        assertEquals(describe(Completion.of("recorded", null).recordedEarlier(), payment(), true).getNext(),
                "A receipt was emailed to you when it was recorded.");
        assertNull(describe(Completion.of("recorded", null).recordedEarlier(), payment(), false).getNext());
    }

    @Test
    public void aRefundedPaymentSaysHowMuchCameBack() {
        final Payment part = payment();
        part.setStatus(Payment.Status.RECORDED);
        part.setRefundedCents(4_113L);
        part.setRecordedAt(LocalDateTime.of(2026, 12, 11, 5, 35));
        final Completion partly = describe(Completion.of("recorded", null), part, true);
        assertEquals(partly.getKind(), PaymentResults.REFUNDED);
        assertEquals(partly.getPaidAt(), "2026-12-11T05:35:00Z", "a refund does not undo when it was paid");
        assertEquals(partly.getHeadline(), "Payment received, partly refunded");
        assertEquals(partly.getBody(), "$41.13 of the $1,041.13 you paid was refunded to you.");
        assertNull(partly.getNext());
        assertEquals(partly.getChipSeverity(), "info");
        final Payment all = payment();
        all.setRefundedCents(104_113L);
        assertEquals(describe(Completion.of("recorded", null), all, true).getHeadline(), "This payment was refunded");
    }

    @Test
    public void everyKindHasAChipSeverity() {
        assertEquals(PaymentResults.severityOf(PaymentResults.RECEIVED), "success");
        assertEquals(PaymentResults.severityOf(PaymentResults.VERIFY_BANK), "warning");
        assertEquals(PaymentResults.severityOf(PaymentResults.SETTLING), "info");
        assertEquals(PaymentResults.severityOf(PaymentResults.CANCELED), "");
        assertEquals(PaymentResults.severityOf(PaymentResults.BANK_RETURNED), "danger");
        assertEquals(PaymentResults.severityOf(null), "info");
    }

    @Test
    public void aDepositKindStripeMayAddLaterReadsAsTheCode() {
        final Completion other = describe(Completion.of("pending", null).as(PaymentResults.VERIFY_BANK)
                .withNext(PaymentProcessor.NextStep.verifyBank("https://v", null, "something_new")), payment(), false);
        assertTrue(other.getBody().contains("SM"), "the body and the timeline agree: " + other.getBody());
        assertEquals(other.getSteps().get(2).label(), "You enter the code");
    }

    @Test
    public void theTimeInWordsNamesItsZone() {
        final ZonedDateTime when = ZonedDateTime.of(2026, 7, 4, 18, 30, 0, 0, ZoneId.of("UTC"));
        assertEquals(PaymentResults.inWords(when, PACIFIC, Locale.US), "Jul 4, 2026 11:30 AM PDT");
        assertTrue(PaymentResults.inWords(when, null, Locale.US).endsWith("UTC"));
    }
}
