package org.paulsens.trip.action;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobHandler;
import org.paulsens.trip.schedule.JobResult;
import org.paulsens.trip.schedule.Scheduler;
import org.paulsens.trip.site.SiteUrls;

/**
 * "Please confirm your bank account" ({@code docs/payments.md}, "The bank verification email"): when a trip payment
 * starts waiting on the payer to confirm the processor's small deposit, the payer is mailed where to do it, and mailed
 * once more two days before their time to confirm it runs out ({@link PaymentMailer#verifyLastDay}: the deposit's
 * arrival day plus the processor's window) if they still have not. Before this, the payer saw it once on the
 * result page, and a payment left there simply expired.
 *
 * <p>Both mails are jobs of the generic scheduler ({@code docs/scheduler.md}) keyed by the payment, so a payment
 * noted waiting a second time (its deadline moved) schedules nothing new. Each run re-reads the payment and mails
 * only while it is still open and still waiting on the bank, so a payer who confirmed hears nothing more. Delivery is
 * at least once: a runner that dies between the send and its "done" mails that payer a second copy, which is accepted
 * for a notice (no ledger is kept for it). A sandbox payment and a store order's payment get neither mail, as neither
 * gets a trip confirmation.
 */
@Slf4j
public final class BankVerifyMail implements JobHandler {
    /** Stored in the job row, so never renamed. */
    public static final String TYPE = "payment.bank-verify";
    static final String PAYMENT_ID = "paymentId";
    /** Which of the two mails a job is: {@link #FIRST} or {@link #NUDGE}. Part of the job id, so each is sent once. */
    static final String WHICH = "which";
    static final String FIRST = "first";
    static final String NUDGE = "nudge";
    /** How many days before the last day to confirm the deposit the second mail goes. */
    static final int NUDGE_DAYS_BEFORE = 2;
    /** How long the first mail may still go out after the payment started waiting (the ticker down for a deploy). */
    private static final Duration FIRST_WITHIN = Duration.ofDays(1);
    private static PaymentMailer liveMailer;

    private final Supplier<PaymentMailer> mailer;
    private final ConfigCommands config;
    private final Supplier<Instant> clock;

    BankVerifyMail(final Supplier<PaymentMailer> mailer, final ConfigCommands config, final Supplier<Instant> clock) {
        this.mailer = mailer;
        this.config = config;
        this.clock = clock;
    }

    /** The handler the application registers. */
    public static BankVerifyMail create() {
        return new BankVerifyMail(BankVerifyMail::liveMailer, new ConfigCommands(), Instant::now);
    }

    /**
     * The mailer the ticker's thread uses: its own {@code MailCommands}, made once, as the other background senders
     * do ({@code ReminderSender}, {@code ChatDigestSender}). A CDI lookup is not used: a job runs on no request.
     */
    private static synchronized PaymentMailer liveMailer() {
        if (liveMailer == null) {
            liveMailer = new PaymentMailer(new MailCommands(),
                    id -> DAO.getInstance().getPerson(id, Cached.YES).orElse(null));
        }
        return liveMailer;
    }

    @Override
    public String type() {
        return TYPE;
    }

    /**
     * Schedules both mails for a payment that has just started waiting on the bank. Never throws: a payment must
     * never fail because a notice could not be scheduled.
     */
    static void schedule(final Payment payment) {
        create().scheduleFor(payment);
    }

    void scheduleFor(final Payment payment) {
        if (payment == null || payment.isSandbox() || payment.hasOrder() || payment.getTripId() == null) {
            return;
        }
        try {
            final Scheduler scheduler = new Scheduler();
            final Instant now = clock.get();
            scheduler.schedule(job(payment, FIRST, now, now.plus(FIRST_WITHIN)));
            final LocalDate lastDay = PaymentMailer.verifyLastDay(payment.getDepositsBy());
            final Instant nudge = nudgeAt(lastDay);
            if (nudge != null && nudge.isAfter(now)) {
                scheduler.schedule(job(payment, NUDGE, nudge, endOf(lastDay)));
            }
        } catch (final RuntimeException ex) {
            log.error("Unable to schedule the bank verification mail of payment {}", payment.getPaymentId(), ex);
        }
    }

    /** Two days before the last day to confirm, at the hour scheduled messages go; null without a last day. */
    Instant nudgeAt(final LocalDate lastDay) {
        return (lastDay == null) ? null : lastDay.minusDays(NUDGE_DAYS_BEFORE)
                .atTime(ReminderClock.runHour(config), 0).atZone(ReminderClock.zone(config)).toInstant();
    }

    /** The end of the last day to confirm: a nudge after it would point at a payment that is gone. */
    private Instant endOf(final LocalDate lastDay) {
        return lastDay.plusDays(1).atStartOfDay(ReminderClock.zone(config)).toInstant();
    }

    private static Job job(final Payment payment, final String which, final Instant runAt, final Instant notAfter) {
        return Job.builder().jobId(TYPE + ":" + which + ":" + payment.getPaymentId()).type(TYPE)
                .payload(Map.of(PAYMENT_ID, payment.getPaymentId(), WHICH, which)).runAt(runAt).notAfter(notAfter)
                .owner(Job.SITE_OWNER).orgId(payment.getOrgId()).build();
    }

    /**
     * Mails the payer while the payment still waits on the bank. A mail that cannot go (no From, no address) is
     * logged by the mailer and not retried: a retry would find the same.
     */
    @Override
    public JobResult run(final Job job) {
        final Payment payment = DAO.getInstance().getPayment(job.getPayload().get(PAYMENT_ID)).orElse(null);
        if (stillWaiting(payment)) {
            send(payment);
        }
        return JobResult.done();
    }

    private void send(final Payment payment) {
        final Trip trip = DAO.getInstance().getTrip(payment.getTripId(), Cached.NO).orElse(null);
        if (trip == null) {
            return;
        }
        final boolean sent = mailer.get().sendBankVerify(payment, trip,
                new OrgCommands(Caller::current).effectivePaymentConfig(trip), orgNameOf(payment),
                PaymentCommands.processorNameOf(payment, PaymentCommands.configOf(payment)),
                SiteUrls.baseUrlForTrip(trip, KnownSettings.REG_MAIL_BASE_URL, config)
                        + PaymentCommands.resultUrlOf(payment), AuditActor.system());
        if (sent) {
            new AuditCommands().payment(payment, true, "Mailed the payer where to confirm the bank account",
                    AuditActor.system());
        }
    }

    /** The payment is still open and still waits on the payer's bank: anything else needs no mail. */
    static boolean stillWaiting(final Payment payment) {
        return payment != null && payment.getStatus() == Payment.Status.CREATED
                && payment.getWaitingOn() == Payment.WaitingOn.VERIFY_BANK;
    }

    private static String orgNameOf(final Payment payment) {
        final String orgId = PaymentMailer.orgOf(payment, null);
        return (orgId == null) ? "" : DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                .map(Organization::getName).orElse("");
    }
}
