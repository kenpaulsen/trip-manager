package org.paulsens.trip.reminder;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.AuditCommands;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.FlightTimes;
import org.paulsens.trip.action.OrgOutreachSender;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.ReminderClock;
import org.paulsens.trip.action.ReminderRecipients;
import org.paulsens.trip.action.ReminderSender;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheProbes;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobResult;
import org.paulsens.trip.schedule.RecurringJobHandler;

/**
 * Sends each trip's approved messages when their moment comes, every quarter of an hour
 * ({@code docs/reminders.md}). A recurring job of the generic scheduler ({@code docs/scheduler.md}): the
 * scheduler owns the timer, the retry after a failure and the give-up; this class owns what is due at one
 * occurrence. Until 2026-12 this was a once-a-day run; a message now has its own time of day, and a flight
 * message its own moment per traveler, so the question is asked every 15 minutes instead.
 *
 * <p>"Now" is always the occurrence's SCHEDULED time ({@code job.getRunAt()}), never the clock when an attempt
 * starts. That is what makes a retry of a half-finished occurrence finish it (same "now", the ledger skips whoever
 * was reached) and what keeps a LATER occurrence from mailing people who joined a dated message's audience after
 * it went out: a dated message is sent by the occurrence its moment falls in, and afterwards only as a catch-up
 * when its date never ran at all.
 *
 * <p>Where "once" comes from: NOT the scheduler, whose delivery is at-least-once, and which SKIPS occurrences
 * while the ticker is down. It is the send ledger in DynamoDB ({@code ReminderSender}: a write-once claim per
 * traveler, reminder and slot). The cache lock below only saves a second runner the same reads; with no cache at
 * all, or a cache that grants every lock, each message still goes out once.
 *
 * <p>It ships dark: {@code reminders.enabled} is off by default. And on top of that switch nothing is sent that
 * a facilitator did not approve; that check is the sender's, not this class's. A message sent "right away" when
 * someone does something is not this class's either: the action sends it ({@code TripTriggers}).
 */
@Slf4j
public final class ReminderSweep implements RecurringJobHandler {
    /** Stored in the job row, so never renamed. */
    public static final String TYPE = "reminder.sweep";
    /** How often the sweep asks; occurrences sit on the quarter hours. */
    static final Duration EVERY = Duration.ofMinutes(15);
    /**
     * An occurrence may start, be retried, or be taken over for this long after its time. It must be longer than
     * the ticker's lease ({@link org.paulsens.trip.schedule.JobTicker#LEASE}) plus a retry: a runner that dies
     * mid-way (a blue/green deploy stopping the old task) is taken over within the SAME occurrence, whose "now"
     * is still its own time, so a half-sent dated message is finished. A shorter window expired it instead, and
     * every later occurrence then saw the date as run (review F3, 2026-12-15).
     */
    static final Duration START_WITHIN = Duration.ofMinutes(30);
    private static final Duration LOCK_TTL = Duration.ofMinutes(10);
    /**
     * Trips that ended longer ago than this are not read. It is the latest a message may be scheduled after its
     * trip ({@code TripReminder.MAX_DAYS_AFTER_END}, which the editor and the approval enforce) plus the catch-up
     * and a day of slack, so every date a facilitator can approve is a date this sweep reaches.
     */
    static final int ENDED_WITHIN_DAYS = TripReminder.MAX_DAYS_AFTER_END + ReminderClock.CATCH_UP_DAYS + 1;

    private final CacheClient cacheClient;
    private final ConfigCommands config;
    private final ReminderSender sender;
    private final OrgOutreachSender outreach;
    private final Function<LocalDateTime, List<Trip>> tripsEndedAfter;

    private ReminderSweep(final CacheClient cacheClient, final ConfigCommands config,
            final ReminderSender sender, final OrgOutreachSender outreach,
            final Function<LocalDateTime, List<Trip>> tripsEndedAfter) {
        this.cacheClient = cacheClient;
        this.config = config;
        this.sender = sender;
        this.outreach = outreach;
        this.tripsEndedAfter = tripsEndedAfter;
    }

    /** The handler the application registers. */
    public static ReminderSweep create() {
        return new ReminderSweep(DAO.getInstance().getCacheClient(), new ConfigCommands(), new ReminderSender(),
                new OrgOutreachSender(), ReminderSweep::activeTrips);
    }

    /** Test seam: its own cache, settings and sender; organizations' outreach mail goes nowhere. */
    static ReminderSweep forTest(final CacheClient cacheClient, final ConfigCommands config,
            final ReminderSender sender) {
        return forTest(cacheClient, config, sender, OrgOutreachSender.forTest((f, t, r, s, b, w) -> true, null));
    }

    /** {@link #forTest} with the organizations' outreach sender too. */
    static ReminderSweep forTest(final CacheClient cacheClient, final ConfigCommands config,
            final ReminderSender sender, final OrgOutreachSender outreach) {
        return new ReminderSweep(cacheClient, config, sender, outreach, ReminderSweep::activeTrips);
    }

    /** {@link #forTest} with the trip read replaced, for a sweep whose first read fails. */
    static ReminderSweep forTest(final CacheClient cacheClient, final ConfigCommands config,
            final ReminderSender sender, final Function<LocalDateTime, List<Trip>> tripsEndedAfter) {
        return new ReminderSweep(cacheClient, config, sender,
                OrgOutreachSender.forTest((f, t, r, s, b, w) -> true, null), tripsEndedAfter);
    }

    private static List<Trip> activeTrips(final LocalDateTime endedAfter) {
        // Every organization, under the scheduler's own authority: no person's request is behind a sweep.
        final OrgSet everyOrg = OrgSet.background();
        return DAO.getInstance().listTrips(everyOrg, TripWindow.active(endedAfter), Cached.NO);
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** The next quarter hour; always strictly after {@code after}. */
    @Override
    public Instant nextRun(final Instant after) {
        final long every = EVERY.getSeconds();
        return Instant.ofEpochSecond((after.getEpochSecond() / every + 1) * every);
    }

    @Override
    public Duration startWithin() {
        return START_WITHIN;
    }

    /**
     * One try at the occurrence. A sweep that FAILS throws, and the scheduler tries the same occurrence again a
     * few minutes later, with the same "now".
     */
    @Override
    public JobResult run(final Job job) {
        attemptOnce(job.getRunAt());
        return JobResult.done();
    }

    /**
     * One try at the occurrence scheduled for {@code at}. Returning means this task is finished with it: it sent,
     * the switch is off, or another task holds the sweep. A sweep that FAILS throws, after releasing its lock, so
     * the retry a few minutes later is not turned away by this task's own lock.
     */
    void attemptOnce(final Instant at) {
        if (!config.getBoolean(KnownSettings.REMINDERS_ENABLED)) {
            return;
        }
        // Best effort only (see the class comment): the ledger, not this lock, is what prevents a second send.
        // A refused lock means "somebody holds it" only when the cache can hold anything at all: a cache client
        // answers false both for a held lock and for a cache that is not answering, and in the second case the
        // sweep goes ahead unlocked.
        final String lock = CacheKeys.reminderRunLockKey(at.toString());
        if (!cacheClient.tryAcquireLock(lock, LOCK_TTL)
                && CacheProbes.remembers(cacheClient, CacheKeys.reminderRunProbeKey(at.toString()))) {
            return;
        }
        try {
            sweepAt(at);
        } catch (final RuntimeException ex) {
            cacheClient.releaseLock(lock);
            throw ex;
        }
    }

    /** Sends everything due at the occurrence scheduled for {@code at}. Returns the messages sent. */
    int sweepAt(final Instant at) {
        final LocalDate day = ReminderClock.today(config, at);
        int sent = 0;
        final List<Trip> trips = tripsEndedAfter.apply(day.minusDays(ENDED_WITHIN_DAYS).atStartOfDay());
        for (final Trip trip : trips) {
            try {
                sent += sweepTrip(trip, at);
            } catch (final RuntimeException ex) {
                // One trip's bad row must not cost every other trip its messages.
                log.error("Trip messages for trip {} failed at {}", trip.getId(), at, ex);
            }
        }
        // The organizations' "Can we help you?" email rides the same quarter hours, the same switch and the same
        // trip read: whose registrations count is these trips' (docs/reminders.md, "Organization messages").
        sent += outreach.sweep(at, trips);
        if (sent > 0) {
            log.info("Trip message sweep for {}: {} message(s) sent", at, sent);
        }
        return sent;
    }

    private int sweepTrip(final Trip trip, final Instant at) {
        // Most trips have no messages: that one answer is remembered for an hour (ReminderDAO.getPlanToSend), so
        // the quarter hours in between cost such a trip one cache read and no table read.
        final TripReminderPlan plan = DAO.getInstance().getReminderPlanToSend(trip.getId()).orElse(null);
        if (plan == null || plan.getReminders().isEmpty()) {
            return 0;
        }
        final Ledger ledger = new Ledger(trip.getId());
        int sent = 0;
        for (final TripReminder reminder : plan.getReminders()) {
            // A triggered message is never the sweep's: the action sends it, or schedules its own wait.
            final ReminderSender.Summary summary = !reminder.isApprovedFor(trip) ? null
                    : reminder.isDated() ? sendDated(trip, plan, reminder, at, ledger)
                    : reminder.isPerTraveler() ? sendFlights(trip, plan, reminder, at, ledger) : null;
            if (summary != null && summary.isRefused()) {
                // Nothing went and no ledger row was written, so the next quarter hour asks again: a log line, not
                // an audit row every 15 minutes.
                log.warn("Message '{}' of trip {} was not sent: {}", reminder.getName(), trip.getId(),
                        summary.text());
            } else if (summary != null) {
                new AuditCommands().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle()
                        + "': sent '" + reminder.getName() + "'" + (reminder.isDated()
                                ? " for " + reminder.sendDate(trip) : " to the travelers whose time had come")
                        + ". " + summary.text(), AuditActor.system());
                sent += summary.sent();
            }
        }
        return sent;
    }

    /** The trip's send ledger, read at most once per sweep and only when a message is close enough to ask. */
    private static final class Ledger {
        private final String tripId;
        private List<ReminderSend> rows;

        Ledger(final String tripId) {
            this.tripId = tripId;
        }

        private List<ReminderSend> rows() {
            if (rows == null) {
                rows = DAO.getInstance().getReminderSends(tripId);
            }
            return rows;
        }

        /** Whether a dated message's date has run: any row at all for it, even "nobody needed it". */
        boolean ran(final TripReminder reminder, final LocalDate sendDate) {
            return ReminderSend.ran(rows(), reminder.getId(), sendDate);
        }

        /** Whether this traveler has a row in this slot, whatever its outcome. */
        boolean has(final TripReminder reminder, final String slot, final Person.Id personId) {
            final String key = ReminderSend.sortKey(reminder.getId(), slot, personId);
            return rows().stream().anyMatch(send -> key.equals(send.getSortKey()));
        }
    }

    /**
     * A dated message: sent by the occurrence its moment falls in. After that occurrence it is sent only as a
     * catch-up, and only when its date never ran: had it run, sending again would mail people who joined the
     * audience since, late and unannounced.
     *
     * @return what the send did; null when the message is not due at this occurrence.
     */
    private ReminderSender.Summary sendDated(final Trip trip, final TripReminderPlan plan,
            final TripReminder reminder, final Instant at, final Ledger ledger) {
        final LocalDate sendDate = reminder.sendDate(trip);
        final Instant moment = ReminderClock.momentOf(config, trip, reminder);
        final LocalDate day = ReminderClock.dayFor(config, reminder, at);
        if (!isDue(moment, sendDate, day, at) || (!isOnTime(moment, at) && ledger.ran(reminder, sendDate))) {
            return null;
        }
        return sender.sendAll(trip, plan, reminder, sendDate, day, false, AuditActor.system());
    }

    /** Whether a dated message's moment has come and its date is not yet past catching up. */
    static boolean isDue(final Instant moment, final LocalDate sendDate, final LocalDate day, final Instant at) {
        return moment != null && !moment.isAfter(at)
                && !sendDate.isBefore(day.minusDays(ReminderClock.CATCH_UP_DAYS));
    }

    /** Whether {@code moment} falls in the quarter hour that ends at the occurrence {@code at}. */
    static boolean isOnTime(final Instant moment, final Instant at) {
        return moment.isAfter(at.minus(EVERY));
    }

    /**
     * A per-traveler message: the travelers whose own window is open and who have no row yet. Nothing is read for
     * a trip none of whose flights is near.
     *
     * @return what the send did; null when nobody is due at this occurrence.
     */
    private ReminderSender.Summary sendFlights(final Trip trip, final TripReminderPlan plan,
            final TripReminder reminder, final Instant at, final Ledger ledger) {
        if (!FlightTimes.anyWindowOpen(trip, reminder, at)) {
            return null;
        }
        final List<ReminderRecipients.Target> due = new ArrayList<>();
        for (final ReminderRecipients.Target target
                : sender.audience(trip, reminder, ReminderClock.today(config, at))) {
            if (isDue(trip, reminder, target.traveler().getId(), at)
                    && !ledger.has(reminder, ReminderSend.EACH, target.traveler().getId())) {
                due.add(target);
            }
        }
        return due.isEmpty() ? null : sender.sendEach(trip, plan, reminder, due, AuditActor.system());
    }

    private static boolean isDue(final Trip trip, final TripReminder reminder, final Person.Id personId,
            final Instant at) {
        final FlightTimes.First first = FlightTimes.firstFlight(trip, personId);
        return first != null && first.leaves() != null
                && FlightTimes.windowOf(reminder, first.leaves()).isOpenAt(at);
    }

}
