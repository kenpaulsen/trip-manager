package org.paulsens.trip.reminder;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.Mockito;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.FlightTimes;
import org.paulsens.trip.action.OrgCommands;
import org.paulsens.trip.action.OrgOutreachSender;
import org.paulsens.trip.action.ReminderClock;
import org.paulsens.trip.action.ReminderSender;
import org.paulsens.trip.action.TestCallers;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.NoopCacheClient;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobHandler;
import org.paulsens.trip.schedule.JobHandlers;
import org.paulsens.trip.schedule.JobStatus;
import org.paulsens.trip.schedule.JobTicker;
import org.paulsens.trip.schedule.TestTicker;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * The sweep with a fixed clock ({@code docs/reminders.md}): each kind of reminder fires once at its moment, a
 * draft never fires, and several servers (or a server with no usable cache) still send once. The clock is
 * 9 AM Pacific on 2027-03-03; every test's trip is its own, and the store is shared with other test classes,
 * so assertions look only at mail to this test's own addresses.
 *
 * <p>This was {@code ReminderDailyRunTest} (and before that {@code ReminderSchedulerTest}), kept test for test
 * when the once-a-day run became a sweep every quarter of an hour: a message with no time of its own still goes
 * out at the site's hour, so "the run of day D" is the occurrence at 9 AM Pacific on D ({@link #nine}). The
 * retry, give-up and never-throw behavior is driven through the real ticker ({@link TestTicker}). The tests
 * from "its own time" down are the sweep's own: a message's time and zone, the occurrence rule, and flights.
 */
public class ReminderSweepTest {
    private static final Instant NOW = Instant.parse("2027-03-03T17:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2027, 3, 3);
    private static final LocalDateTime START = LocalDateTime.of(2027, 6, 1, 8, 0);
    private static final Person.Id APPROVER = Person.Id.from("approver");

    private final List<String> mailedTo = new CopyOnWriteArrayList<>();
    private ConfigCommands enabled;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void setUp() {
        mailedTo.clear();
        enabled = new EnabledConfig();
    }

    private static class EnabledConfig extends ConfigCommands {
        @Override
        public boolean getBoolean(final String name, final boolean defaultValue) {
            return "reminders.enabled".equals(name) || defaultValue;
        }
    }

    private ReminderSender sender() {
        return ReminderSender.forTest((from, to, replyTo, subject, body, who) -> mailedTo.add(to), () -> NOW);
    }

    private ReminderSweep scheduler(final ConfigCommands config) {
        return ReminderSweep.forTest(new InMemoryCacheClient(), config, sender());
    }

    /** Schedules one occurrence at {@code runAt} for {@code run} alone, on a ticker with the clock at NOW. */
    private static Job tickOnce(final ReminderSweep run, final Instant runAt) {
        final JobHandler isolated = TestTicker.isolated(run);
        final Job job = TestTicker.schedule(isolated.type(), runAt, run.startWithin());
        TestTicker.inline(new JobHandlers().register(isolated), () -> NOW).tick();
        return TestTicker.stored(job.getJobId());
    }

    private static Trip newTrip() throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Scheduled trip")
                .startDate(START).endDate(START.plusDays(9)).people(new ArrayList<>()).build();
        trip.setOrgId(FakeData.CFPW_ORG_ID);
        assertTrue(DAO.getInstance().saveTrip(trip));
        return trip;
    }

    /** A confirmed traveler with their own address, which is returned. */
    private static String traveler(final Trip trip) throws IOException {
        return confirmed(trip).getEmail();
    }

    private static Person confirmed(final Trip trip) throws IOException {
        final Person person = new Person();
        person.setFirst("Tess");
        person.setLast("Scheduler");
        person.setEmail("tess." + RandomData.genAlpha(10) + "@example.com");
        assertTrue(DAO.getInstance().savePerson(person));
        assertTrue(DAO.getInstance().saveRegistration(new Registration(trip.getId(), person.getId(),
                START.minusDays(90), Registration.Status.CONFIRMED, new HashMap<>())));
        return person;
    }

    /** A message to everyone confirmed, dated {@code date}; approved for the trip unless {@code draft}. */
    private static TripReminder reminder(final Trip trip, final TripReminder.Kind kind, final LocalDate date,
            final boolean draft) {
        final TripReminder reminder = TripReminder.builder().id(UUID.randomUUID().toString()).kind(kind)
                .name(kind.getLabel()).anchor(TripReminder.Anchor.FIXED_DATE).fixedDate(date)
                .subject("About {{tripTitle}}").body("<p>Hi {{firstName}}</p>").build();
        return draft ? reminder : reminder.approved(trip, APPROVER, NOW);
    }

    private static void plan(final Trip trip, final TripReminder... reminders) throws IOException {
        assertTrue(DAO.getInstance().saveReminderPlan(TripReminderPlan.builder().tripId(trip.getId())
                .orgId(trip.getOrgId()).reminders(List.of(reminders)).build()));
    }

    /** The occurrence a message with no time of its own goes out in on {@code day}: 9 AM Pacific. */
    private static Instant nine(final LocalDate day) {
        return day.atTime(9, 0).atZone(ZoneId.of("America/Los_Angeles")).toInstant();
    }

    private static List<Trip> tripIndexDown(final LocalDateTime endedAfter) {
        throw new IllegalStateException("trip index down");
    }

    private long mails(final String address) {
        return mailedTo.stream().filter(address::equals).count();
    }

    // ------------------------------------------------------------------ what fires

    /**
     * A trip with no messages is remembered as such, so the quarter hours that follow do not read its row; a
     * message saved afterwards is still sent by the very next sweep.
     */
    @Test
    public void aMessageSavedAfterTheTripWasFoundEmptyIsSentByTheNextSweep() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        final ReminderSweep scheduler = scheduler(enabled);
        final String remembered = CacheKeys.reminderNoPlanKey(trip.getId());

        scheduler.sweepAt(nine(TODAY));
        assertEquals(mails(tess), 0);
        assertEquals(DAO.getInstance().getCacheClient().getValue(remembered).orElse(null), "none");
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        assertEquals(DAO.getInstance().getCacheClient().getValue(remembered).orElse(null), "saved");
        scheduler.sweepAt(nine(TODAY));
        assertEquals(mails(tess), 1);
    }

    @Test
    public void anApprovedMessageFiresOnceOnItsDate() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final ReminderSweep scheduler = scheduler(enabled);

        scheduler.sweepAt(nine(TODAY.minusDays(1)));
        assertEquals(mails(tess), 0, "Not before its date");
        scheduler.sweepAt(nine(TODAY));
        assertEquals(mails(tess), 1);
        scheduler.sweepAt(nine(TODAY));
        scheduler.sweepAt(nine(TODAY.plusDays(1)));
        scheduler.sweepAt(nine(TODAY.plusDays(2)));
        assertEquals(mails(tess), 1, "Once, however often the run repeats");
        final List<ReminderSend> history = DAO.getInstance().getReminderSends(trip.getId());
        assertEquals(history.size(), 1);
        assertEquals(history.get(0).getOutcome(), ReminderSend.Outcome.SENT);
        assertFalse(history.get(0).isManual());
    }

    @Test
    public void eachKindFiresOnItsOwnDate() throws IOException {
        final Trip trip = newTrip();
        trip.getCheckout().setDepositCents(100_00L);
        trip.getCheckout().setBalanceDueOn(TODAY.plusDays(14));
        assertTrue(DAO.getInstance().saveTrip(trip));
        final String tess = traveler(trip);
        // The countdown reaches every confirmed traveler; the balance reminder needs a balance, which Tess
        // does not have, so its run records "nobody" and mails no one.
        final TripReminder countdown = TripReminder.builder().id("count").kind(TripReminder.Kind.COUNTDOWN)
                .anchor(TripReminder.Anchor.TRIP_START).offsetDays(-90).subject("s").body("b").build()
                .approved(trip, APPROVER, NOW);
        final TripReminder balance = TripReminder.builder().id("bal").kind(TripReminder.Kind.BALANCE_DUE)
                .anchor(TripReminder.Anchor.BALANCE_DUE_DATE).offsetDays(-14).subject("s").body("b").build()
                .approved(trip, APPROVER, NOW);
        final TripReminder later = TripReminder.builder().id("later").kind(TripReminder.Kind.PASSPORT)
                .anchor(TripReminder.Anchor.TRIP_START).offsetDays(-30).subject("s").body("b").build()
                .approved(trip, APPROVER, NOW);
        assertEquals(countdown.sendDate(trip), TODAY);
        assertEquals(balance.sendDate(trip), TODAY);
        plan(trip, countdown, balance, later);

        scheduler(enabled).sweepAt(nine(TODAY));

        assertEquals(mails(tess), 1, "The countdown only");
        final List<ReminderSend> history = DAO.getInstance().getReminderSends(trip.getId());
        assertEquals(history.stream().filter(s -> s.getReminderId().equals("count")).count(), 1);
        assertEquals(history.stream().filter(s -> s.getReminderId().equals("bal")
                && s.getOutcome() == ReminderSend.Outcome.NOBODY).count(), 1);
        assertEquals(history.stream().filter(s -> s.getReminderId().equals("later")).count(), 0, "Not due yet");
    }

    @Test
    public void aDraftNeverFires() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.CUSTOM, TODAY, true));
        scheduler(enabled).sweepAt(nine(TODAY));
        assertEquals(mails(tess), 0);
        assertTrue(DAO.getInstance().getReminderSends(trip.getId()).isEmpty());
    }

    @Test
    public void anEditedOrRedatedMessageDoesNotFire() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        final TripReminder approved = reminder(trip, TripReminder.Kind.CUSTOM, TODAY, false);
        // The stored status still says APPROVED: only the hash knows the words changed.
        plan(trip, approved.withBody("<p>Words nobody approved</p>"));
        scheduler(enabled).sweepAt(nine(TODAY));
        assertEquals(mails(tess), 0);

        final Trip moving = newTrip();
        final String tom = traveler(moving);
        final TripReminder relative = TripReminder.builder().id("rel").anchor(TripReminder.Anchor.TRIP_START)
                .offsetDays(-90).subject("s").body("b").build().approved(moving, APPROVER, NOW);
        plan(moving, relative);
        moving.setStartDate(START.plusDays(1));
        assertTrue(DAO.getInstance().saveTrip(moving));
        final ReminderSweep scheduler = scheduler(enabled);
        scheduler.sweepAt(nine(TODAY));
        scheduler.sweepAt(nine(TODAY.plusDays(1)));
        assertEquals(mails(tom), 0, "Neither on the old date nor on the new, unapproved one");
    }

    // ------------------------------------------------------------------ once, across servers and outages

    @Test
    public void twoServersSendOnce() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        // Separate caches, so neither sees the other's run lock: the ledger alone has to hold.
        scheduler(enabled).sweepAt(nine(TODAY));
        scheduler(enabled).sweepAt(nine(TODAY));
        assertEquals(mails(tess), 1);
    }

    @Test
    public void aCacheThatGrantsEveryLockStillSendsOnce() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final ReminderSweep first = ReminderSweep.forTest(new NoopCacheClient(), enabled, sender());
        final ReminderSweep second = ReminderSweep.forTest(new NoopCacheClient(), enabled, sender());
        first.attemptOnce(NOW);
        second.attemptOnce(NOW);
        assertEquals(mails(tess), 1);
    }

    @Test
    public void theRunLockKeepsASecondInstanceFromRepeatingTheWork() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final InMemoryCacheClient shared = new InMemoryCacheClient();
        ReminderSweep.forTest(shared, enabled, sender()).attemptOnce(NOW);
        assertEquals(mails(tess), 1);
        mailedTo.clear();
        ReminderSweep.forTest(shared, enabled, sender()).attemptOnce(NOW);
        assertTrue(mailedTo.isEmpty(), "The second instance stood down at the lock");
    }

    /** The retry after a failed run must not be turned away by the lock the failed run took. */
    @Test
    public void aRunThatFailedIsRetriedAndThenSends() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final InMemoryCacheClient shared = new InMemoryCacheClient();
        final ReminderSweep failing = ReminderSweep.forTest(shared, enabled, sender(),
                ReminderSweepTest::tripIndexDown);
        assertThrows(IllegalStateException.class, () -> failing.attemptOnce(NOW));
        assertEquals(mails(tess), 0);
        // The retry, minutes later, on the same cache: the lock was released, so it runs.
        ReminderSweep.forTest(shared, enabled, sender()).attemptOnce(NOW);
        assertEquals(mails(tess), 1);
        // And the whole loop survives the failure without throwing: the occurrence waits for its retry. (A cache
        // of its own, or this run would stand down at the lock the successful run above still holds.)
        final Job waiting = tickOnce(ReminderSweep.forTest(new InMemoryCacheClient(), enabled, sender(),
                ReminderSweepTest::tripIndexDown), NOW);
        assertEquals(waiting.getStatus(), JobStatus.PENDING);
        assertTrue(waiting.getLastError().contains("trip index down"), waiting.getLastError());
    }

    /** A cache that refuses every lock because it is down must not end the day unsent. */
    @Test
    public void aCacheThatCannotHoldALockDoesNotStopTheRun() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        // A mock answers false to every lock and every write: a cache that is not there.
        final CacheClient down = Mockito.mock(CacheClient.class);
        ReminderSweep.forTest(down, enabled, sender()).attemptOnce(NOW);
        assertEquals(mails(tess), 1);
    }

    @Test
    public void aMessageDatedMonthsAfterTheTripEndedIsStillReached() throws IOException {
        final LocalDateTime longAgo = LocalDateTime.of(2026, 9, 1, 8, 0);
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Ended trip")
                .startDate(longAgo).endDate(longAgo.plusDays(9)).people(new ArrayList<>()).build();
        trip.setOrgId(FakeData.CFPW_ORG_ID);
        assertTrue(DAO.getInstance().saveTrip(trip));
        final String tess = traveler(trip);
        // March 3 is about 175 days after this trip ended: past the old 60-day window, inside the year allowed.
        plan(trip, reminder(trip, TripReminder.Kind.CUSTOM, TODAY, false));
        scheduler(enabled).sweepAt(nine(TODAY));
        assertEquals(mails(tess), 1);
        assertTrue(ReminderSweep.ENDED_WITHIN_DAYS > TripReminder.MAX_DAYS_AFTER_END);
    }

    @Test
    public void aMissedDayIsCaughtUpTheNextDayOnly() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY.minusDays(1), false),
                reminder(trip, TripReminder.Kind.CUSTOM, TODAY.minusDays(2), false));
        scheduler(enabled).sweepAt(nine(TODAY));
        assertEquals(mails(tess), 1, "Yesterday's is sent; the one from two days ago waits for the facilitator");
        assertTrue(ReminderSweep.isDue(NOW, TODAY, TODAY, NOW));
        assertTrue(ReminderSweep.isDue(nine(TODAY.minusDays(1)), TODAY.minusDays(1), TODAY, NOW));
        assertFalse(ReminderSweep.isDue(nine(TODAY.minusDays(2)), TODAY.minusDays(2), TODAY, NOW));
        assertFalse(ReminderSweep.isDue(nine(TODAY.plusDays(1)), TODAY.plusDays(1), TODAY, NOW));
        assertFalse(ReminderSweep.isDue(NOW.plusSeconds(1), TODAY, TODAY, NOW), "Not a second before its moment");
        assertFalse(ReminderSweep.isDue(null, TODAY, TODAY, NOW), "No date, never due");
    }

    @Test
    public void aCatchUpDayThatAlreadyRanIsNotRunAgainForNewcomers() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY.minusDays(1), false));
        final ReminderSweep scheduler = scheduler(enabled);
        scheduler.sweepAt(nine(TODAY.minusDays(1)));
        assertEquals(mails(tess), 1);
        // Someone confirmed after the run: mailing them a day late, unannounced, is what catch-up must not do.
        final String late = traveler(trip);
        scheduler.sweepAt(nine(TODAY));
        assertEquals(mails(late), 0);
        assertEquals(mails(tess), 1);
    }

    // ------------------------------------------------------------------ the loop

    @Test
    public void nothingIsSentWhileTheSiteSwitchIsOff() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        scheduler(new ConfigCommands()).attemptOnce(NOW);
        assertEquals(mails(tess), 0);
    }

    /** An occurrence that never got to start in its window is left alone; a later one's catch-up owns it. */
    @Test
    public void anOccurrenceNotStartedInItsWindowIsNotRunLate() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final Job skipped = tickOnce(scheduler(enabled), NOW.minus(Duration.ofHours(3)));
        assertEquals(mails(tess), 0);
        assertEquals(skipped.getStatus(), JobStatus.SKIPPED);
    }

    @Test
    public void anOccurrenceThatKeepsFailingIsAbandonedWhenItsWindowCloses() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final ReminderSweep failing = ReminderSweep.forTest(new InMemoryCacheClient(), enabled, sender(),
                ReminderSweepTest::tripIndexDown);
        final JobHandler isolated = TestTicker.isolated(failing);
        final Job job = TestTicker.schedule(isolated.type(), NOW, failing.startWithin());
        final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(isolated), clock::get);

        int ticks = 0;
        while (TestTicker.stored(job.getJobId()).getStatus() == JobStatus.PENDING) {
            assertTrue(ticks++ < 40, "The occurrence was never given up");
            ticker.tick();
            clock.set(clock.get().plus(Duration.ofMinutes(4)));
        }

        final Job abandoned = TestTicker.stored(job.getJobId());
        assertEquals(abandoned.getStatus(), JobStatus.FAILED);
        assertTrue(abandoned.getAttempts() >= 2, "It was retried inside its window");
        assertFalse(clock.get().isAfter(NOW.plus(failing.startWithin()).plus(Duration.ofMinutes(16))));
        assertEquals(mails(tess), 0);
    }

    @Test
    public void aFullAttemptSendsAndNeverThrows() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final ReminderSweep scheduler = scheduler(enabled);

        final Job done = tickOnce(scheduler, NOW);

        assertEquals(done.getRunAt(), NOW, "The occurrence's own time is the sweep's now");
        assertEquals(done.getStatus(), JobStatus.DONE);
        assertEquals(mails(tess), 1);
        final ConfigCommands throwing = new ConfigCommands() {
            @Override
            public boolean getBoolean(final String name, final boolean defaultValue) {
                throw new IllegalStateException("config store down");
            }
        };
        assertEquals(tickOnce(scheduler(throwing), NOW).getStatus(), JobStatus.PENDING, "Retried, not lost");
    }

    /**
     * A run scheduled late in the evening that fails and is retried after midnight is still the evening's run:
     * the day comes from when the occurrence was scheduled, never from when an attempt happens to start. Read
     * off the trip window each attempt asks for, which is derived from the day.
     */
    @Test
    public void aRetryAcrossMidnightIsStillTheSameDaysRun() {
        final Instant lateEvening = Instant.parse("2027-03-04T07:55:00Z"); // 11:55 PM Pacific on March 3
        final List<LocalDateTime> asked = new CopyOnWriteArrayList<>();
        final ReminderSweep run = ReminderSweep.forTest(new InMemoryCacheClient(), enabled, sender(),
                endedAfter -> failFirst(asked, endedAfter));
        final JobHandler isolated = TestTicker.isolated(run);
        final Job job = TestTicker.schedule(isolated.type(), lateEvening, run.startWithin());
        final AtomicReference<Instant> clock = new AtomicReference<>(lateEvening);
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(isolated), clock::get);

        ticker.tick();
        clock.set(lateEvening.plus(Duration.ofMinutes(10))); // 12:05 AM on March 4
        ticker.tick();

        assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.DONE);
        assertEquals(asked.size(), 2);
        assertEquals(asked.get(1), asked.get(0), "Both attempts ran March 3, not March 3 and then March 4");
        assertEquals(asked.get(0), TODAY.minusDays(ReminderSweep.ENDED_WITHIN_DAYS).atStartOfDay());
    }

    private static List<Trip> failFirst(final List<LocalDateTime> asked, final LocalDateTime endedAfter) {
        asked.add(endedAfter);
        if (asked.size() == 1) {
            throw new IllegalStateException("trip index down");
        }
        return List.of();
    }

    @Test
    public void theNextRunIsAlwaysInTheFuture() {
        final ReminderSweep scheduler = scheduler(enabled);
        final Instant justAfter = Instant.parse("2027-03-03T17:00:30Z");
        assertEquals(scheduler.nextRun(justAfter), Instant.parse("2027-03-03T17:15:00Z"));
        assertEquals(scheduler.nextRun(Instant.parse("2027-03-03T16:59:59Z")), NOW, "The quarter hour ahead");
        assertEquals(scheduler.nextRun(NOW), NOW.plus(Duration.ofMinutes(15)), "On the quarter: the next one");
        // Longer than the lease plus a retry: a runner that dies mid-send is taken over within the SAME occurrence
        // (whose "now" is still its own time), so a half-sent dated message is finished, never left as run.
        assertTrue(scheduler.startWithin().compareTo(JobTicker.LEASE.plus(Duration.ofMinutes(10))) >= 0,
                "the occurrence outlives a dead runner's lease: " + scheduler.startWithin());
        assertEquals(scheduler.type(), "reminder.sweep", "Stored in the job row: never renamed");
    }

    @Test
    public void aBadZoneFallsBackToTheSettingsDefault() {
        final ConfigCommands badZone = new EnabledConfig() {
            @Override
            public String getString(final String name, final String defaultValue) {
                return "reminders.zone".equals(name) ? "Not/AZone" : defaultValue;
            }
        };
        // 6 PM Pacific on March 3 is already March 4 in UTC: the day must be the default zone's.
        assertEquals(ReminderClock.today(badZone, Instant.parse("2027-03-04T02:00:00Z")), LocalDate.of(2027, 3, 3),
                "Pacific, not UTC");
    }

    // ------------------------------------------------------------------ its own time, and the occurrence rule

    @Test
    public void aMessageGoesOutAtItsOwnTimeInItsOwnZone() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        // 2:30 PM in New York on March 3 is 19:30 UTC, two and a half hours after the site's 9 AM Pacific.
        final TripReminder reminder = TripReminder.builder().id(UUID.randomUUID().toString()).name("Afternoon")
                .anchor(TripReminder.Anchor.FIXED_DATE).fixedDate(TODAY).sendTime(LocalTime.of(14, 30))
                .zone("America/New_York").subject("s").body("<p>b</p>").build().approved(trip, APPROVER, NOW);
        plan(trip, reminder);
        final ReminderSweep sweep = scheduler(enabled);

        sweep.sweepAt(NOW);
        sweep.sweepAt(Instant.parse("2027-03-03T19:15:00Z"));
        assertEquals(mails(tess), 0, "Not at the site's hour, and not a quarter hour early");
        sweep.sweepAt(Instant.parse("2027-03-03T19:30:00Z"));
        assertEquals(mails(tess), 1);
        assertFalse(reminder.withSendTime(LocalTime.of(15, 0)).isApprovedFor(trip), "The time was approved too");
        assertFalse(reminder.withZone("America/Chicago").isApprovedFor(trip), "And the zone it is read in");
    }

    /**
     * The occurrence a dated message falls in sends it, however often that occurrence is tried; a later one never
     * does once the date has run. A retry therefore finishes a half-sent message, and nobody who joins the
     * audience afterwards is mailed late and unannounced.
     */
    @Test
    public void aRetryFinishesAHalfSentMessageAndALaterOccurrenceSendsNothing() throws IOException {
        final Trip trip = newTrip();
        final String reached = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        final ReminderSweep sweep = scheduler(enabled);
        sweep.sweepAt(NOW);
        assertEquals(mails(reached), 1);

        // The attempt died before these two: the retry of the SAME occurrence reaches them, and only them.
        final String second = traveler(trip);
        final String third = traveler(trip);
        sweep.sweepAt(NOW);
        assertEquals(mails(second), 1);
        assertEquals(mails(third), 1);
        assertEquals(mails(reached), 1, "The ledger kept the first traveler to one copy");

        final String newcomer = traveler(trip);
        sweep.sweepAt(NOW.plus(ReminderSweep.EVERY));
        sweep.sweepAt(nine(TODAY.plusDays(1)));
        assertEquals(mails(newcomer), 0, "The date has run: a later occurrence is not a second send");
    }

    /** The ticker skips occurrences while it is down, so a moment inside a skipped one is caught up. */
    @Test
    public void aMomentInASkippedOccurrenceIsSentByTheNextOne() throws IOException {
        final Trip trip = newTrip();
        final String tess = traveler(trip);
        plan(trip, reminder(trip, TripReminder.Kind.COUNTDOWN, TODAY, false));
        scheduler(enabled).sweepAt(NOW.plus(Duration.ofMinutes(45)));
        assertEquals(mails(tess), 1);
        assertTrue(ReminderSweep.isOnTime(NOW, NOW));
        assertTrue(ReminderSweep.isOnTime(NOW.minus(Duration.ofMinutes(14)), NOW));
        assertFalse(ReminderSweep.isOnTime(NOW.minus(Duration.ofMinutes(15)), NOW), "That was the one before");
    }

    // ------------------------------------------------------------------ each traveler's first flight

    /** "25 hours before their first flight", approved once for the rule. */
    private static TripReminder flightReminder(final Trip trip) {
        return TripReminder.builder().id(UUID.randomUUID().toString()).name("Flight check-in")
                .anchor(TripReminder.Anchor.FIRST_FLIGHT).offsetHours(-25).subject("Check in")
                .body("<p>Hi {{firstName}}</p>").build().approved(trip, APPROVER, NOW);
    }

    /** A confirmed traveler on a flight leaving at {@code leaves} local time in {@code zone} (null: no zone). */
    private static String flyer(final Trip trip, final LocalDateTime leaves, final String zone) throws IOException {
        final Person person = confirmed(trip);
        final TripEvent flight = trip.getTripEvent(trip.addTripEvent(TripEvent.Type.FLIGHT,
                "PHX -> SPU " + UUID.randomUUID(), null, leaves, leaves.plusHours(11)));
        flight.joinTripEvent(person.getId());
        if (zone != null) {
            flight.setDetails(new HashMap<>(Map.of(TripEvent.Detail.FROM_ZONE.key(), zone)));
        }
        assertTrue(DAO.getInstance().saveTrip(trip));
        return person.getEmail();
    }

    @Test
    public void aFlightMessageGoesToEachTravelerAtTheirOwnMoment() throws IOException {
        final Trip trip = newTrip();
        // 6:15 AM in Phoenix on May 31 is 13:15 UTC; 25 hours before is 12:15 UTC on May 30.
        final String early = flyer(trip, LocalDateTime.of(2027, 5, 31, 6, 15), "America/Phoenix");
        final String late = flyer(trip, LocalDateTime.of(2027, 5, 31, 18, 0), "America/New_York");
        final String unzoned = flyer(trip, LocalDateTime.of(2027, 5, 31, 7, 0), null);
        final String grounded = traveler(trip);
        plan(trip, flightReminder(trip));
        final ReminderSweep sweep = scheduler(enabled);

        sweep.sweepAt(Instant.parse("2027-05-30T12:00:00Z"));
        assertTrue(mailedTo.isEmpty(), "A quarter hour before anyone's moment");
        sweep.sweepAt(Instant.parse("2027-05-30T12:15:00Z"));
        assertEquals(mails(early), 1);
        assertEquals(mails(late), 0, "6 PM in New York is 22:00 UTC: their moment is 21:00 UTC on May 30");
        sweep.sweepAt(Instant.parse("2027-05-30T12:30:00Z"));
        sweep.sweepAt(Instant.parse("2027-05-30T21:00:00Z"));
        assertEquals(mails(early), 1, "Once, however many sweeps their window stays open for");
        assertEquals(mails(late), 1);
        assertEquals(mails(unzoned), 0, "A flight with no time zone has no moment");
        assertEquals(mails(grounded), 0, "Nor has a traveler on no flight");
        final ReminderSend sent = DAO.getInstance().getReminderSends(trip.getId()).get(0);
        assertEquals(sent.getSlot(), ReminderSend.EACH);
        assertNull(sent.getSendDate());
    }

    @Test
    public void aFlightThatMovesMovesTheSendAndNeedsNoNewApproval() throws IOException {
        final Trip trip = newTrip();
        final String flyer = flyer(trip, LocalDateTime.of(2027, 5, 31, 6, 15), "America/Phoenix");
        final TripReminder reminder = flightReminder(trip);
        plan(trip, reminder);
        // The flight moves a day later, and so does the trip: the rule was approved, not a date.
        final TripEvent flight = trip.getTripEvents().get(0);
        flight.setStart(flight.getStart().plusDays(1));
        trip.setStartDate(START.plusDays(1));
        assertTrue(DAO.getInstance().saveTrip(trip));
        assertTrue(reminder.isApprovedFor(trip));
        final ReminderSweep sweep = scheduler(enabled);

        sweep.sweepAt(Instant.parse("2027-05-30T12:15:00Z"));
        assertEquals(mails(flyer), 0, "Not at the old moment");
        sweep.sweepAt(Instant.parse("2027-05-31T12:15:00Z"));
        assertEquals(mails(flyer), 1);

        // And a flight that moves AFTER the send never mails again: the slot is the traveler, not a date.
        flight.setStart(flight.getStart().plusDays(2));
        assertTrue(DAO.getInstance().saveTrip(trip));
        sweep.sweepAt(Instant.parse("2027-06-02T12:15:00Z"));
        assertEquals(mails(flyer), 1);
    }

    @Test
    public void aFlightMessageIsNotSentLatePastItsWindowOrItsFlight() throws IOException {
        final Trip trip = newTrip();
        final String flyer = flyer(trip, LocalDateTime.of(2027, 5, 31, 6, 15), "America/Phoenix");
        plan(trip, flightReminder(trip));
        final Instant leaves = Instant.parse("2027-05-31T13:15:00Z");
        // 25 hours before: the 24-hour late window closes an hour before the flight.
        assertEquals(FlightTimes.windowOf(flightReminder(trip), leaves),
                new FlightTimes.Window(leaves.minus(Duration.ofHours(25)), leaves.minus(Duration.ofHours(1))));
        // 3 hours before: the window closes at the flight itself.
        assertEquals(FlightTimes.windowOf(flightReminder(trip).withOffsetHours(-3), leaves),
                new FlightTimes.Window(leaves.minus(Duration.ofHours(3)), leaves));
        scheduler(enabled).sweepAt(Instant.parse("2027-05-31T12:15:00Z"));
        assertEquals(mails(flyer), 0, "Its window closed: missed, never sent late by itself");
        scheduler(enabled).sweepAt(Instant.parse("2027-05-31T11:45:00Z"));
        assertEquals(mails(flyer), 1, "Inside the window a later sweep still sends (the ticker was down)");
    }

    /** The offset is real elapsed hours, so a clock change between the send and the flight does not move it. */
    @Test
    public void anHourOffsetCountsRealHoursAcrossAClockChange() throws IOException {
        final Trip trip = newTrip();
        // Los Angeles springs forward at 2 AM on March 14, 2027: 8 AM that day is 15:00 UTC (PDT), and 25 hours
        // earlier is 14:00 UTC on March 13, which is 6 AM PST, not 7 AM.
        final String flyer = flyer(trip, LocalDateTime.of(2027, 3, 14, 8, 0), "America/Los_Angeles");
        plan(trip, flightReminder(trip));
        final ReminderSweep sweep = scheduler(enabled);
        sweep.sweepAt(Instant.parse("2027-03-13T13:45:00Z"));
        assertEquals(mails(flyer), 0);
        sweep.sweepAt(Instant.parse("2027-03-13T14:00:00Z"));
        assertEquals(mails(flyer), 1);
    }

    @Test
    public void anEditedFlightRuleDoesNotFire() throws IOException {
        final Trip trip = newTrip();
        final String flyer = flyer(trip, LocalDateTime.of(2027, 5, 31, 6, 15), "America/Phoenix");
        // The stored status still says APPROVED: only the hash knows the rule changed to 24 hours.
        plan(trip, flightReminder(trip).withOffsetHours(-24));
        scheduler(enabled).sweepAt(Instant.parse("2027-05-30T13:15:00Z"));
        assertEquals(mails(flyer), 0);
    }

    // ------------------------------------------------------------------ the organizations' outreach

    @Test
    public void theSweepAlsoSendsAnOrganizationsOutreachUnderTheSameSwitch() throws IOException {
        final Organization org = new OrgCommands(TestCallers::siteAdmin)
                .createOrganization("Sweep outreach " + RandomData.genAlpha(8), null, null);
        final Instant approvedAt = nine(TODAY).minus(Duration.ofDays(2));
        assertTrue(DAO.getInstance().saveOrgOutreach(OrgOutreach.builder().orgId(org.getId().getValue())
                .daysAfterJoining(1).subject("Hi").body("<p>Hello</p>").build().approved(APPROVER, approvedAt)));
        final Person joiner = new Person();
        joiner.setFirst("Jo");
        joiner.setLast("Iner");
        joiner.setEmail("jo." + RandomData.genAlpha(10) + "@example.com");
        assertTrue(DAO.getInstance().savePerson(joiner));
        assertTrue(DAO.getInstance().saveOrgMember(new OrgMember(org.getId(), joiner.getId(),
                LocalDateTime.ofInstant(nine(TODAY).minus(Duration.ofDays(1)), ZoneOffset.UTC))));
        final OrgOutreachSender outreach = OrgOutreachSender.forTest(
                (from, to, replyTo, subject, body, who) -> mailedTo.add(to), "Org <org@example.org>");

        ReminderSweep.forTest(new InMemoryCacheClient(), new ConfigCommands(), sender(), outreach)
                .attemptOnce(nine(TODAY));
        assertEquals(mails(joiner.getEmail()), 0, "Switched off: nothing, the outreach included");

        ReminderSweep.forTest(new InMemoryCacheClient(), enabled, sender(), outreach).sweepAt(nine(TODAY));
        assertEquals(mails(joiner.getEmail()), 1);
    }
}

