package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobResult;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The bank verification email ({@code docs/payments.md}, "The bank verification email"): two jobs per payment,
 * scheduled once, each sending only while the payment still waits on the payer's bank.
 */
public class BankVerifyMailTest {
    /** 17:00 UTC: 9:00 in the default zone (Los Angeles), so a nudge at the run hour today is already past. */
    private static final Instant NOW = Instant.parse("2027-03-03T17:00:00Z");

    private final PaymentMailer mailer = Mockito.mock(PaymentMailer.class);

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    private BankVerifyMail handler() {
        Mockito.reset(mailer);
        Mockito.when(mailer.sendBankVerify(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(true);
        return new BankVerifyMail(() -> mailer, new ConfigCommands(), () -> NOW);
    }

    private static Payment waiting(final LocalDate depositsBy) throws IOException {
        return waiting(depositsBy, FakeData.FAKE2_TRIP_ID, Person.Id.newInstance());
    }

    private static Payment waiting(final LocalDate depositsBy, final String tripId, final Person.Id payerId)
            throws IOException {
        final Payment payment = Payment.builder().paymentId(UUID.randomUUID().toString())
                .tripId(tripId).orgId(FakeData.CFPW_ORG_ID).payerId(payerId)
                .totalChargedCents(25000L).status(Payment.Status.CREATED).build();
        payment.setWaitingOn(Payment.WaitingOn.VERIFY_BANK);
        payment.setDepositsBy(depositsBy);
        assertTrue(DAO.getInstance().createPayment(payment));
        return payment;
    }

    private static Payment stored(final Payment.Status status, final Payment.WaitingOn waitingOn) throws IOException {
        final Payment payment = Payment.builder().paymentId(UUID.randomUUID().toString())
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(Person.Id.newInstance())
                .totalChargedCents(25000L).status(status).build();
        payment.setWaitingOn(waitingOn);
        payment.setDepositsBy(LocalDate.of(2027, 3, 10));
        assertTrue(DAO.getInstance().createPayment(payment));
        return payment;
    }

    private static Job job(final Payment payment, final String which) {
        return DAO.getInstance().getJob(BankVerifyMail.TYPE + ":" + which + ":" + payment.getPaymentId())
                .orElse(null);
    }

    @Test
    public void aWaitingPaymentGetsTheMailNowAndANudgeTwoDaysBeforeTheDeadline() throws IOException {
        final Payment payment = waiting(LocalDate.of(2027, 3, 10));
        final BankVerifyMail handler = handler();
        handler.scheduleFor(payment);

        final Job first = job(payment, BankVerifyMail.FIRST);
        assertEquals(first.getRunAt(), NOW);
        assertEquals(first.getType(), "payment.bank-verify", "Stored in the job row: never renamed");
        final Job nudge = job(payment, BankVerifyMail.NUDGE);
        // Arrives Mar 10, so the payer has until Mar 20: the nudge is two days before, at 9:00 Pacific (daylight).
        assertEquals(nudge.getRunAt(), Instant.parse("2027-03-18T16:00:00Z"), "two days before the last day");
        assertEquals(nudge.getNotAfter(), Instant.parse("2027-03-21T07:00:00Z"), "not after the last day");

        // Noted waiting again (its deadline moved): the jobs are the payment's, so nothing new is scheduled.
        payment.setDepositsBy(LocalDate.of(2027, 3, 12));
        handler.scheduleFor(payment);
        assertEquals(job(payment, BankVerifyMail.NUDGE).getRunAt(), nudge.getRunAt());

        assertEquals(handler.run(first).kind(), JobResult.Kind.DONE);
        Mockito.verify(mailer).sendBankVerify(ArgumentMatchers.argThat(p -> payment.getPaymentId()
                        .equals(p.getPaymentId())), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.endsWith("/trip/payment.jsf?trip=" + FakeData.FAKE2_TRIP_ID + "&payment="
                        + payment.getPaymentId()), ArgumentMatchers.any());
    }

    /** The payment flow's hook: a payment the processor says waits on the bank schedules the first mail. */
    @Test
    public void aPaymentThatStartsWaitingOnTheBankSchedulesTheMail() {
        final Person payer = TestPeople.save(Person.builder().first("Bea").last("Bank")
                .email("bea." + RandomData.genAlpha(10) + "@example.com").build());
        final PrivilegeCommands none = Mockito.mock(PrivilegeCommands.class);
        final Supplier<Caller> caller = () -> new Caller(payer.getId(), false,
                new AuditActor(payer.getEmail(), payer.getId().getValue()), none);
        final PaymentCommands commands = new PaymentCommands(caller, new OrgCommands(caller), new AuditCommands(),
                new PaymentRecorder(), PaymentProcessors::forConfig, () -> mailer, () -> new CheckoutCommands(caller),
                () -> new StoreOrders(caller));
        final PaymentCommands.Start started = commands.startPayment(
                DAO.getInstance().getTrip(FakeData.FAKE2_TRIP_ID, Cached.NO).orElseThrow(),
                Map.of(payer.getId().getValue(), "30"), null, false, "http://localhost/trip/payment.jsf");
        assertTrue(commands.fakeMarkVerify(started.getClientSecret()));
        assertEquals(commands.completePayment(started.getPaymentId(), null).getKind(), PaymentResults.VERIFY_BANK);
        assertTrue(DAO.getInstance().getJob(BankVerifyMail.TYPE + ":" + BankVerifyMail.FIRST + ":"
                + started.getPaymentId()).isPresent(), "the first bank verification mail is scheduled");
    }

    /** The live wiring, as the ticker runs it: its own mailer (no request, so no CDI), local mode's mail. */
    @Test
    public void theRegisteredHandlerMailsThroughItsOwnMailer() throws IOException {
        final Person payer = TestPeople.save(Person.builder().first("Lou").last("Live")
                .email("lou." + RandomData.genAlpha(10) + "@example.com").build());
        final Payment payment = waiting(LocalDate.of(2027, 3, 10), FakeData.FAKE2_TRIP_ID, payer.getId());
        final Job live = Job.builder().jobId("live").type(BankVerifyMail.TYPE)
                .payload(Map.of(BankVerifyMail.PAYMENT_ID, payment.getPaymentId())).build();
        assertEquals(BankVerifyMail.create().run(live).kind(), JobResult.Kind.DONE);

        // A trip deleted meanwhile, and a mail that could not go: both done, neither retried.
        final Payment tripGone = waiting(LocalDate.of(2027, 3, 10), "no-such-trip", payer.getId());
        assertEquals(handler().run(Job.builder().jobId("y").type(BankVerifyMail.TYPE)
                .payload(Map.of(BankVerifyMail.PAYMENT_ID, tripGone.getPaymentId())).build()).kind(),
                JobResult.Kind.DONE);
        Mockito.verifyNoInteractions(mailer);
        final BankVerifyMail refused = handler();
        Mockito.when(mailer.sendBankVerify(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(false);
        assertEquals(refused.run(Job.builder().jobId("x").type(BankVerifyMail.TYPE)
                .payload(Map.of(BankVerifyMail.PAYMENT_ID, payment.getPaymentId())).build()).kind(),
                JobResult.Kind.DONE);
    }

    @Test
    public void aPayerWhoConfirmedHearsNothingMore() throws IOException {
        final Payment payment = waiting(LocalDate.of(2027, 3, 10));
        final BankVerifyMail handler = handler();
        handler.scheduleFor(payment);
        final Payment confirmed = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        assertTrue(BankVerifyMail.stillWaiting(confirmed));
        confirmed.setWaitingOn(null);
        assertFalse(BankVerifyMail.stillWaiting(confirmed));
        confirmed.setWaitingOn(Payment.WaitingOn.VERIFY_BANK);
        confirmed.setStatus(Payment.Status.RECORDED);
        assertFalse(BankVerifyMail.stillWaiting(confirmed), "paid: the deposit was confirmed");
        assertFalse(BankVerifyMail.stillWaiting(null));

        // Through run(): the job re-reads the payment, and one that has moved on (the bank confirmed and the debit is
        // settling, or it is paid) mails nothing.
        for (final Payment movedOn : List.of(stored(Payment.Status.CREATED, Payment.WaitingOn.SETTLING),
                stored(Payment.Status.CAPTURED, null), stored(Payment.Status.RECORDED, null))) {
            handler.scheduleFor(movedOn);
            assertEquals(handler.run(job(movedOn, BankVerifyMail.FIRST)).kind(), JobResult.Kind.DONE);
        }
        final Job gone = Job.builder().jobId("x").type(BankVerifyMail.TYPE)
                .payload(Map.of(BankVerifyMail.PAYMENT_ID, "no-such-payment")).build();
        handler.run(gone);
        Mockito.verifyNoInteractions(mailer);
    }

    @Test
    public void noNudgeWhenTheDeadlineIsTooCloseOrUnknownAndNoMailForSandboxOrStore() throws IOException {
        final BankVerifyMail handler = handler();
        // Arrived Feb 23: the last day is Mar 5, so its nudge falls on Mar 3 at 9:00, exactly NOW: not after it.
        final Payment close = waiting(LocalDate.of(2027, 2, 23));
        handler.scheduleFor(close);
        assertTrue(job(close, BankVerifyMail.FIRST) != null);
        assertNull(job(close, BankVerifyMail.NUDGE), "its nudge time (9:00 today) has passed");
        final Payment unknown = waiting(null);
        handler.scheduleFor(unknown);
        assertNull(job(unknown, BankVerifyMail.NUDGE));
        assertNull(handler.nudgeAt(null));

        final Payment sandbox = waiting(LocalDate.of(2027, 3, 10));
        sandbox.setSandbox(true);
        handler.scheduleFor(sandbox);
        assertNull(job(sandbox, BankVerifyMail.FIRST), "a sandbox payment gets no trip mail");
        final Payment noTrip = waiting(LocalDate.of(2027, 3, 10));
        noTrip.setTripId(null);
        handler.scheduleFor(noTrip);
        assertNull(job(noTrip, BankVerifyMail.FIRST));
        handler.scheduleFor(null);
    }
}
