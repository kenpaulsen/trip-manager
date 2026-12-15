package org.paulsens.trip.schedule;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/** Getting work onto the schedule: once per id, the recurring row, cancel and the owner's list. */
public class SchedulerTest {
    private static final Instant T0 = Instant.parse("2030-02-10T08:00:00Z");
    private static final Duration WINDOW = Duration.ofHours(2);

    private AtomicReference<Instant> now;
    private Scheduler scheduler;

    @BeforeMethod
    public void setUp() {
        now = new AtomicReference<>(T0);
        scheduler = new Scheduler(now::get);
    }

    /** Daily at a settable hour, UTC. */
    private static final class Hourly implements RecurringJobHandler {
        private final String type = "test." + RandomData.genAlpha(12);
        private volatile int hour = 9;

        @Override
        public String type() {
            return type;
        }

        @Override
        public JobResult run(final Job job) {
            return JobResult.done();
        }

        @Override
        public Instant nextRun(final Instant after) {
            return DailyTime.nextAfter(after, ZoneOffset.UTC, hour);
        }

        @Override
        public Duration startWithin() {
            return WINDOW;
        }
    }

    private static Job.JobBuilder request() {
        return Job.builder().jobId("test:" + RandomData.genAlpha(16)).type("test.type")
                .owner("trip:" + RandomData.genAlpha(10)).runAt(T0).notAfter(T0.plus(WINDOW));
    }

    private static Job stored(final String jobId) {
        return DAO.getInstance().getJob(jobId).orElseThrow();
    }

    // ------------------------------------------------------------------ schedule

    @Test
    public void aJobIsScheduledOncePerId() {
        final Job request = request().payload(Map.of("tripId", "t1")).orgId("org-1").build();

        assertTrue(scheduler.schedule(request));
        assertFalse(scheduler.schedule(request), "The id is the dedupe key");
        assertFalse(new Scheduler().schedule(request.toBuilder().runAt(T0.plusSeconds(60)).build()),
                "And a second schedule changes nothing");

        final Job job = stored(request.getJobId());
        assertEquals(job.getStatus(), JobStatus.PENDING);
        assertEquals(job.getRunAt(), T0);
        assertEquals(job.getDueAt(), T0);
        assertEquals(job.getPayload(), Map.of("tripId", "t1"));
        assertEquals(job.getOrgId(), "org-1");
        assertEquals(job.getVersion(), 1L);
    }

    @Test
    public void whatTheSchedulerOwnsCannotBeSetByTheRequest() {
        final Job request = request().status(JobStatus.DONE).attempts(7).lastError("x").recurring(true)
                .expires(1L).dueAt(T0.minusSeconds(999)).version(5L).build();
        assertTrue(scheduler.schedule(request));
        final Job job = stored(request.getJobId());
        assertEquals(job.getStatus(), JobStatus.PENDING);
        assertEquals(job.getAttempts(), 0);
        assertNull(job.getLastError());
        assertFalse(job.isRecurring());
        assertNull(job.getExpires());
        assertEquals(job.getDueAt(), T0);
    }

    @Test
    public void aRequestMissingAPartIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> scheduler.schedule(request().jobId(" ").build()));
        assertThrows(IllegalArgumentException.class, () -> scheduler.schedule(request().type(null).build()));
        assertThrows(IllegalArgumentException.class, () -> scheduler.schedule(request().owner("").build()));
        assertThrows(IllegalArgumentException.class, () -> scheduler.schedule(request().runAt(null).build()));
        assertThrows(IllegalArgumentException.class, () -> scheduler.schedule(request().notAfter(null).build()));
        assertThrows(IllegalArgumentException.class,
                () -> scheduler.schedule(request().notAfter(T0.minusSeconds(1)).build()));
    }

    // ------------------------------------------------------------------ ensureRecurring

    @Test
    public void theRecurringRowIsCreatedOnceAndThenLeftAlone() {
        final Hourly handler = new Hourly();
        final String jobId = Scheduler.recurringId(handler.type());

        scheduler.ensureRecurring(handler);
        final Job created = stored(jobId);
        assertEquals(jobId, "recurring:" + handler.type());
        assertTrue(created.isRecurring());
        assertEquals(created.getOwner(), Job.SITE_OWNER);
        assertEquals(created.getRunAt(), T0.plus(Duration.ofHours(1)), "The next 09:00");
        assertEquals(created.getNotAfter(), created.getRunAt().plus(WINDOW));

        now.set(T0.plusSeconds(600));
        scheduler.ensureRecurring(handler);
        new Scheduler(now::get).ensureRecurring(handler);
        assertEquals(stored(jobId), created, "Every task makes sure of it at every start; only the first writes");
    }

    @Test
    public void aWaitingRowFollowsASettingChangedToAnEarlierTime() {
        final Hourly handler = new Hourly();
        now.set(T0.minus(Duration.ofHours(2))); // 06:00
        scheduler.ensureRecurring(handler);
        handler.hour = 7;

        scheduler.ensureRecurring(handler);

        final Job moved = stored(Scheduler.recurringId(handler.type()));
        assertEquals(moved.getRunAt(), T0.minus(Duration.ofHours(1)), "Today's 07:00, not today's 09:00");
        assertEquals(moved.getDueAt(), moved.getRunAt());
        assertEquals(moved.getNotAfter(), moved.getRunAt().plus(WINDOW));
    }

    /**
     * The hour is 9 and it is 08:30. An admin sets the hour to 8: the handler's next time is now TOMORROW's
     * 08:00. Moving the row there would drop today's run without a word; it stays, today runs at 09:00, and the
     * new hour starts tomorrow.
     */
    @Test
    public void aWaitingRowIsNeverMovedLaterSoAnHourChangeCannotCostTodaysRun() {
        final Hourly handler = new Hourly();
        now.set(T0.plus(Duration.ofMinutes(30))); // 08:30
        scheduler.ensureRecurring(handler);
        final String jobId = Scheduler.recurringId(handler.type());
        final Job today = stored(jobId);
        assertEquals(today.getRunAt(), T0.plus(Duration.ofHours(1)), "Today's 09:00");

        handler.hour = 8;
        scheduler.ensureRecurring(handler);
        assertEquals(stored(jobId), today, "Tomorrow's 08:00 is later: today's 09:00 stands");

        handler.hour = 11;
        scheduler.ensureRecurring(handler);
        assertEquals(stored(jobId), today, "Today's 11:00 is later too: 09:00 runs, and 11:00 is the run after it");
    }

    @Test
    public void aRowThatIsDueOrMidRetryIsNotMoved() {
        final Hourly handler = new Hourly();
        scheduler.ensureRecurring(handler);
        final String jobId = Scheduler.recurringId(handler.type());
        final Job due = stored(jobId);

        // Its time has come and no tick has taken it yet: a restart now must not push today's run to tomorrow.
        now.set(due.getRunAt().plusSeconds(30));
        scheduler.ensureRecurring(handler);
        assertEquals(stored(jobId), due);

        // Mid-retry: the occurrence is in progress, whatever the setting says now.
        final Job retrying = DAO.getInstance().saveJob(
                due.claimed(now.get().plusSeconds(900)).retryAt(now.get().plusSeconds(300), "x")).orElseThrow();
        handler.hour = 15;
        scheduler.ensureRecurring(handler);
        assertEquals(stored(jobId), retrying);
    }

    @Test
    public void aRecurringRowThatSomehowFinishedIsPutBackToWork() {
        final Hourly handler = new Hourly();
        scheduler.ensureRecurring(handler);
        final String jobId = Scheduler.recurringId(handler.type());
        DAO.getInstance().saveJob(stored(jobId).finished(JobStatus.CANCELED, "by hand", T0)).orElseThrow();

        scheduler.ensureRecurring(handler);

        final Job back = stored(jobId);
        assertEquals(back.getStatus(), JobStatus.PENDING);
        assertNotNull(back.getDueAt());
        assertNull(back.getExpires());
    }

    // ------------------------------------------------------------------ cancel and list

    @Test
    public void aWaitingJobCanBeCanceledOnce() {
        final Job request = request().build();
        scheduler.schedule(request);

        assertTrue(scheduler.cancel(request.getJobId()));
        assertFalse(scheduler.cancel(request.getJobId()));
        assertFalse(scheduler.cancel("test:no-such-job"));
        assertFalse(scheduler.cancel(null));

        final Job canceled = stored(request.getJobId());
        assertEquals(canceled.getStatus(), JobStatus.CANCELED);
        assertNull(canceled.getDueAt());
        assertEquals(canceled.getExpires(), Long.valueOf(T0.plus(JobTicker.KEEP_FINISHED).getEpochSecond()));
        assertTrue(DAO.getInstance().getDueJobs(T0.plus(WINDOW)).stream()
                .noneMatch(job -> job.getJobId().equals(request.getJobId())), "A canceled job is never due");
    }

    @Test
    public void aRunningJobAndARecurringOneAreNotCanceled() {
        final Job request = request().build();
        scheduler.schedule(request);
        DAO.getInstance().saveJob(stored(request.getJobId()).claimed(T0.plusSeconds(900))).orElseThrow();
        assertFalse(scheduler.cancel(request.getJobId()), "A run in progress is not interrupted");

        final Hourly handler = new Hourly();
        scheduler.ensureRecurring(handler);
        assertFalse(scheduler.cancel(Scheduler.recurringId(handler.type())));
    }

    @Test
    public void anOwnersJobsAreListedSoonestFirst() {
        final String owner = "trip:" + RandomData.genAlpha(10);
        final Job later = request().owner(owner).runAt(T0.plusSeconds(7200)).notAfter(T0.plusSeconds(9000)).build();
        final Job sooner = request().owner(owner).build();
        final Job someoneElses = request().build();
        scheduler.schedule(later);
        scheduler.schedule(sooner);
        scheduler.schedule(someoneElses);
        scheduler.cancel(sooner.getJobId());

        final List<Job> listed = scheduler.listFor(owner);

        assertEquals(listed.stream().map(Job::getJobId).toList(), List.of(sooner.getJobId(), later.getJobId()),
                "Every status is listed (a canceled job too), and nobody else's");
        assertEquals(scheduler.listFor(" "), List.of());
    }
}
