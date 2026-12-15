package org.paulsens.trip.reminder;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.AuditCommands;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.ReminderClock;
import org.paulsens.trip.action.ReminderSender;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheProbes;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.schedule.DailyTime;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobResult;
import org.paulsens.trip.schedule.RecurringJobHandler;

/**
 * Sends each trip's approved messages on their send date, once a day ({@code docs/reminders.md}). A recurring
 * job of the generic scheduler ({@code docs/scheduler.md}): the scheduler owns the timer, the retry after a
 * failure and the give-up; this class owns what a day's run IS, and when the next one is due
 * ({@code reminders.hour} in {@code reminders.zone}).
 *
 * <p>Where "once" comes from: NOT the scheduler, whose delivery is at-least-once. It is the send ledger in
 * DynamoDB ({@code ReminderSender}: a write-once claim per traveler, reminder and date), so a day that is run
 * twice, by two tasks or by a retry, still mails each traveler once. The cache lock below only saves a second
 * runner the same reads; with no cache at all, or a cache that grants every lock, each message still goes out
 * once.
 *
 * <p>It ships dark: {@code reminders.enabled} is off by default. And on top of that switch nothing is sent that
 * a facilitator did not approve; that check is the sender's, not this class's.
 */
@Slf4j
public final class ReminderDailyRun implements RecurringJobHandler {
    /** Stored in the job row, so never renamed. */
    public static final String TYPE = "reminder.daily";
    /**
     * A day's run may start, or be retried, for this long after its hour. Past it the day is left alone and
     * tomorrow's run catches it up ({@link #CATCH_UP_DAYS}).
     */
    private static final Duration START_WITHIN = Duration.ofHours(2);
    private static final Duration LOCK_TTL = Duration.ofMinutes(10);
    /**
     * How many earlier days a run still sends for, when that day's run never happened (the server was down, the
     * switch was off). Older than this a message is "Missed" and waits for the facilitator's Send now: a balance
     * reminder that arrives a week late, unannounced, is the confusion this feature exists to prevent.
     */
    static final int CATCH_UP_DAYS = 1;
    /**
     * Trips that ended longer ago than this are not read. It is the latest a message may be scheduled after its
     * trip ({@code TripReminder.MAX_DAYS_AFTER_END}, which the editor and the approval enforce) plus the catch-up
     * and a day of slack, so every date a facilitator can approve is a date this run reaches.
     */
    static final int ENDED_WITHIN_DAYS = TripReminder.MAX_DAYS_AFTER_END + CATCH_UP_DAYS + 1;

    private final CacheClient cacheClient;
    private final ConfigCommands config;
    private final ReminderSender sender;
    private final Function<LocalDateTime, List<Trip>> tripsEndedAfter;

    private ReminderDailyRun(final CacheClient cacheClient, final ConfigCommands config,
            final ReminderSender sender, final Function<LocalDateTime, List<Trip>> tripsEndedAfter) {
        this.cacheClient = cacheClient;
        this.config = config;
        this.sender = sender;
        this.tripsEndedAfter = tripsEndedAfter;
    }

    /** The handler the application registers. */
    public static ReminderDailyRun create() {
        return new ReminderDailyRun(DAO.getInstance().getCacheClient(), new ConfigCommands(), new ReminderSender(),
                ReminderDailyRun::activeTrips);
    }

    /** Test seam: its own cache, settings and sender. */
    static ReminderDailyRun forTest(final CacheClient cacheClient, final ConfigCommands config,
            final ReminderSender sender) {
        return new ReminderDailyRun(cacheClient, config, sender, ReminderDailyRun::activeTrips);
    }

    /** {@link #forTest} with the trip read replaced, for a run whose first read fails. */
    static ReminderDailyRun forTest(final CacheClient cacheClient, final ConfigCommands config,
            final ReminderSender sender, final Function<LocalDateTime, List<Trip>> tripsEndedAfter) {
        return new ReminderDailyRun(cacheClient, config, sender, tripsEndedAfter);
    }

    private static List<Trip> activeTrips(final LocalDateTime endedAfter) {
        // Every organization, under the scheduler's own authority: no person's request is behind a reminder run.
        final OrgSet everyOrg = OrgSet.background();
        return DAO.getInstance().listTrips(everyOrg, TripWindow.active(endedAfter), Cached.NO);
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** The next configured send time ({@link ReminderClock}); always strictly after {@code after}. */
    @Override
    public Instant nextRun(final Instant after) {
        return DailyTime.nextAfter(after, ReminderClock.zone(config), ReminderClock.runHour(config));
    }

    @Override
    public Duration startWithin() {
        return START_WITHIN;
    }

    /**
     * One try at the occurrence's day. A run that FAILS throws, and the scheduler tries the same occurrence
     * again a few minutes later.
     */
    @Override
    public JobResult run(final Job job) {
        attemptOnce(dayOf(job));
        return JobResult.done();
    }

    /**
     * The day a run is for: the day its occurrence was SCHEDULED on ({@link ReminderClock}, the page's own
     * answer), never the day an attempt happens to start, so a retry that crosses midnight is still yesterday's
     * run.
     */
    LocalDate dayOf(final Job job) {
        return ReminderClock.today(config, job.getRunAt());
    }

    /**
     * One try at the day's run. Returning means this task is finished with the day: it sent, the switch is off,
     * or another task holds the run. A run that FAILS throws, after releasing its lock, so the retry a few
     * minutes later is not turned away by this task's own lock.
     */
    void attemptOnce(final LocalDate day) {
        if (!config.getBoolean(KnownSettings.REMINDERS_ENABLED)) {
            return;
        }
        // Best effort only (see the class comment): the ledger, not this lock, is what prevents a second send.
        // A refused lock means "somebody holds it" only when the cache can hold anything at all: a cache client
        // answers false both for a held lock and for a cache that is not answering, and in the second case the
        // run goes ahead unlocked.
        final String lock = CacheKeys.reminderRunLockKey(day.toString());
        if (!cacheClient.tryAcquireLock(lock, LOCK_TTL)
                && CacheProbes.remembers(cacheClient, CacheKeys.reminderRunProbeKey(day.toString()))) {
            return;
        }
        try {
            runFor(day);
        } catch (final RuntimeException ex) {
            cacheClient.releaseLock(lock);
            throw ex;
        }
    }

    /** Sends everything due on {@code day} (and the catch-up days before it). Returns the messages sent. */
    int runFor(final LocalDate day) {
        int sent = 0;
        for (final Trip trip : tripsEndedAfter.apply(day.minusDays(ENDED_WITHIN_DAYS).atStartOfDay())) {
            try {
                sent += runTrip(trip, day);
            } catch (final RuntimeException ex) {
                // One trip's bad row must not cost every other trip its reminders.
                log.error("Trip reminders for trip {} failed on {}", trip.getId(), day, ex);
            }
        }
        log.info("Trip reminder run for {}: {} message(s) sent", day, sent);
        return sent;
    }

    private int runTrip(final Trip trip, final LocalDate day) {
        final TripReminderPlan plan = DAO.getInstance().getReminderPlan(trip.getId()).orElse(null);
        if (plan == null || plan.getReminders().isEmpty()) {
            return 0;
        }
        List<ReminderSend> history = null;
        int sent = 0;
        for (final TripReminder reminder : plan.getReminders()) {
            final LocalDate sendDate = reminder.sendDate(trip);
            if (sendDate == null || !reminder.isApprovedFor(trip) || !isDue(sendDate, day)) {
                continue;
            }
            if (!sendDate.equals(day)) {
                // A catch-up day: only when that day's run never happened. Had it run, sending again today
                // would mail people who joined the audience since, a day late and unannounced.
                history = (history == null) ? DAO.getInstance().getReminderSends(trip.getId()) : history;
                if (alreadyRan(history, reminder, sendDate)) {
                    continue;
                }
            }
            final ReminderSender.Summary summary =
                    sender.sendAll(trip, plan, reminder, sendDate, day, false, AuditActor.system());
            new AuditCommands().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle()
                    + "': sent '" + reminder.getName() + "' for " + sendDate + ". " + summary.text(),
                    AuditActor.system());
            sent += summary.sent();
        }
        return sent;
    }

    static boolean isDue(final LocalDate sendDate, final LocalDate day) {
        return !sendDate.isAfter(day) && !sendDate.isBefore(day.minusDays(CATCH_UP_DAYS));
    }

    static boolean alreadyRan(final List<ReminderSend> history, final TripReminder reminder,
            final LocalDate sendDate) {
        for (final ReminderSend send : history) {
            if (reminder.getId().equals(send.getReminderId()) && sendDate.equals(send.getSendDate())) {
                return true;
            }
        }
        return false;
    }
}
