package org.paulsens.trip.schedule;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.logging.log4j.Level;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.util.LogCapture;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The ticker against the in-memory store, with a clock the test moves: what is due runs once, a failure is
 * retried on the same occurrence and then given up, nothing is run late, a dead runner's job comes back, and a
 * recurring job goes round again however its occurrence ended. Every test registers a type of its own, so the
 * shared store's other jobs are never its business.
 */
public class JobTickerTest {
    private static final Instant T0 = Instant.parse("2030-01-15T09:00:00Z");
    private static final Duration WINDOW = Duration.ofHours(2);
    private static final Duration DAY = Duration.ofDays(1);

    private AtomicReference<Instant> now;
    private Scripted handler;
    private JobHandlers handlers;

    @BeforeMethod
    public void setUp() {
        now = new AtomicReference<>(T0);
        handler = new Scripted();
        handlers = new JobHandlers().register(handler);
    }

    /** Runs what it is told to, and remembers every job it was handed. */
    private static class Scripted implements JobHandler {
        private final String type = "test." + RandomData.genAlpha(12);
        private final List<Job> runs = new CopyOnWriteArrayList<>();
        private volatile Function<Job, JobResult> script = Scripted::done;
        private volatile boolean boundAsSystem;

        @Override
        public String type() {
            return type;
        }

        @Override
        public JobResult run(final Job job) {
            runs.add(job);
            boundAsSystem = RequestContext.SCOPE.isBound();
            return script.apply(job);
        }

        List<Job> runs() {
            return runs;
        }

        void script(final Function<Job, JobResult> next) {
            this.script = next;
        }

        private static JobResult done(final Job job) {
            return JobResult.done();
        }
    }

    /** {@link Scripted}, daily at 09:00 UTC unless the hour is moved, each occurrence startable for {@link #WINDOW}. */
    private static final class Daily extends Scripted implements RecurringJobHandler {
        private volatile RuntimeException nextRunFails;
        private volatile int hour = 9;

        @Override
        public Instant nextRun(final Instant after) {
            if (nextRunFails != null) {
                throw nextRunFails;
            }
            return DailyTime.nextAfter(after, ZoneOffset.UTC, hour);
        }

        @Override
        public Duration startWithin() {
            return WINDOW;
        }
    }

    private static JobResult broken(final Job job) {
        throw new IllegalStateException("the store is down");
    }

    private static JobResult tryAgain(final Job job) {
        return JobResult.retry("not yet");
    }

    private static JobResult cannot(final Job job) {
        return JobResult.failed("nothing to send to");
    }

    private static JobResult nothing(final Job job) {
        return null;
    }

    private static void refuse(final Runnable run) {
        throw new IllegalStateException("no thread to run on");
    }

    private TestTicker ticker() {
        return TestTicker.inline(handlers, now::get);
    }

    private Job scheduleAt(final Instant runAt) {
        return TestTicker.schedule(handler.type(), runAt, WINDOW);
    }

    private void later(final Duration by) {
        now.set(now.get().plus(by));
    }

    /** Ticks every eight minutes (past any retry delay) until the job is no longer waiting on a retry. */
    private Job tickUntilSettled(final TestTicker ticker, final String jobId, final Instant occurrence) {
        for (int i = 0; i < 40; i++) {
            ticker.tick();
            final Job stored = TestTicker.stored(jobId);
            if (stored.getStatus() != JobStatus.PENDING || !occurrence.equals(stored.getRunAt())) {
                return stored;
            }
            later(Duration.ofMinutes(8));
        }
        throw new AssertionError("The job never settled");
    }

    // ------------------------------------------------------------------ what runs, and when

    @Test
    public void aDueJobRunsOnceAsTheSystemAndIsDone() {
        final Job job = scheduleAt(T0);
        final TestTicker ticker = ticker();

        ticker.tick();

        assertEquals(handler.runs().size(), 1);
        assertEquals(handler.runs().get(0).getAttempts(), 1, "The handler sees which attempt this is");
        assertTrue(handler.boundAsSystem, "A job runs with the system identity bound");
        final Job stored = TestTicker.stored(job.getJobId());
        assertEquals(stored.getStatus(), JobStatus.DONE);
        assertNull(stored.getDueAt(), "A finished job is out of the due index");
        assertEquals(stored.getExpires(), Long.valueOf(T0.plus(JobTicker.KEEP_FINISHED).getEpochSecond()));

        later(Duration.ofMinutes(1));
        ticker.tick();
        assertEquals(handler.runs().size(), 1, "Once");
    }

    @Test
    public void aJobIsNotRunBeforeItsTime() {
        final Job job = scheduleAt(T0.plus(Duration.ofHours(1)));
        ticker().tick();
        assertTrue(handler.runs().isEmpty());
        assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.PENDING);
    }

    @Test
    public void aJobNeverStartedInTimeIsSkippedAndNeverRunLate() {
        final Job job = scheduleAt(T0);
        later(WINDOW.plusMinutes(1));

        ticker().tick();

        assertTrue(handler.runs().isEmpty(), "Not run late");
        final Job stored = TestTicker.stored(job.getJobId());
        assertEquals(stored.getStatus(), JobStatus.SKIPPED, "And not dropped silently either");
        assertTrue(stored.getLastError().startsWith("Not started by"), stored.getLastError());
        assertNotNull(stored.getExpires());
    }

    @Test
    public void aJobOfATypeThisTaskDoesNotKnowIsLeftAlone() {
        // A newer task's job, during a rolling deploy.
        final Job job = TestTicker.schedule("test.unknown." + RandomData.genAlpha(8), T0, WINDOW);
        later(WINDOW.plus(DAY));

        ticker().tick();

        assertEquals(TestTicker.stored(job.getJobId()), job, "Not claimed, not skipped, not touched");
    }

    // ------------------------------------------------------------------ failures

    @Test
    public void aFailedRunIsRetriedOnTheSameOccurrence() {
        final Job job = scheduleAt(T0);
        handler.script(JobTickerTest::broken);
        final TestTicker ticker = ticker();

        ticker.tick();

        final Job waiting = TestTicker.stored(job.getJobId());
        assertEquals(waiting.getStatus(), JobStatus.PENDING);
        assertEquals(waiting.getAttempts(), 1);
        assertEquals(waiting.getRunAt(), T0, "The occurrence does not move; only when to look again does");
        assertFalse(waiting.getDueAt().isBefore(T0.plus(JobTicker.RETRY_BASE)));
        assertFalse(waiting.getDueAt().isAfter(T0.plus(JobTicker.RETRY_BASE).plus(JobTicker.RETRY_JITTER)));
        assertTrue(waiting.getLastError().contains("the store is down"), waiting.getLastError());

        later(Duration.ofMinutes(1));
        ticker.tick();
        assertEquals(handler.runs().size(), 1, "Not before the retry time");

        handler.script(Scripted::done);
        later(Duration.ofMinutes(7));
        ticker.tick();
        assertEquals(handler.runs().size(), 2);
        assertEquals(handler.runs().get(1).getRunAt(), T0);
        assertEquals(handler.runs().get(1).getAttempts(), 2);
        assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.DONE);
    }

    @Test
    public void aJobThatKeepsFailingIsGivenUpWhenItsTimeRunsOut() {
        final Job job = scheduleAt(T0);
        handler.script(JobTickerTest::tryAgain);

        final Job stored = tickUntilSettled(ticker(), job.getJobId(), T0);

        assertEquals(stored.getStatus(), JobStatus.FAILED);
        assertTrue(stored.getLastError().startsWith("Gave up after"), stored.getLastError());
        assertTrue(stored.getLastError().endsWith("not yet"), stored.getLastError());
        assertTrue(handler.runs().size() > 2, "It was tried for as long as its time allowed");
        final Instant lastStart = now.get();
        assertFalse(lastStart.isAfter(T0.plus(WINDOW)), "And never started past it");
    }

    @Test
    public void aHandlerThatSaysItCannotIsNotRetried() {
        final Job job = scheduleAt(T0);
        handler.script(JobTickerTest::cannot);
        final TestTicker ticker = ticker();

        ticker.tick();
        later(Duration.ofMinutes(10));
        ticker.tick();

        assertEquals(handler.runs().size(), 1);
        final Job stored = TestTicker.stored(job.getJobId());
        assertEquals(stored.getStatus(), JobStatus.FAILED);
        assertEquals(stored.getLastError(), "nothing to send to");
    }

    @Test
    public void aHandlerThatAnswersNothingIsRetried() {
        final Job job = scheduleAt(T0);
        handler.script(JobTickerTest::nothing);
        ticker().tick();
        assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.PENDING);
    }

    @Test
    public void againAtStartsANewOccurrence() {
        final Job job = scheduleAt(T0);
        final Instant next = T0.plus(Duration.ofHours(6));
        handler.script(ignored -> JobResult.againAt(next));

        ticker().tick();

        final Job stored = TestTicker.stored(job.getJobId());
        assertEquals(stored.getStatus(), JobStatus.PENDING);
        assertEquals(stored.getRunAt(), next);
        assertEquals(stored.getDueAt(), next);
        assertEquals(stored.getNotAfter(), next.plus(WINDOW), "The same start window, from the new time");
        assertEquals(stored.getAttempts(), 0);
    }

    // ------------------------------------------------------------------ once, across tasks and crashes

    /**
     * Many rounds, because one round of a race proves little: the in-memory store's conditional put was not
     * atomic at first, and a single round of this test passed twice before it failed.
     */
    @Test
    public void manyTasksTickingAtOnceRunAJobOnce() throws InterruptedException {
        final int rounds = 40;
        for (int round = 0; round < rounds; round++) {
            scheduleAt(T0);
            final List<Thread> tasks = new ArrayList<>();
            final CountDownLatch go = new CountDownLatch(1);
            for (int i = 0; i < 8; i++) {
                final TestTicker ticker = ticker();
                tasks.add(Thread.ofVirtual().start(() -> tickOn(go, ticker)));
            }
            go.countDown();
            for (final Thread task : tasks) {
                task.join();
            }
        }
        assertEquals(handler.runs().size(), rounds, "The claim is one conditional put: one task gets each attempt");
        assertEquals(handler.runs().stream().map(Job::getJobId).distinct().count(), (long) rounds);
    }

    private static void tickOn(final CountDownLatch go, final TestTicker ticker) {
        try {
            go.await();
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        ticker.tick();
    }

    @Test
    public void aRunnersJobIsNotTakenWhileItsLeaseHolds() {
        scheduleAt(T0);
        final TestTicker busy = TestTicker.holding(handlers, now::get);
        busy.tick();
        assertEquals(busy.held(), 1);

        later(Duration.ofMinutes(5));
        ticker().tick();

        assertTrue(handler.runs().isEmpty(), "Another task leaves a leased job alone");
    }

    @Test
    public void aRunnerThatDiedIsTakenOverWhenItsLeaseEnds() {
        final Job job = scheduleAt(T0);
        final TestTicker dead = TestTicker.holding(handlers, now::get);
        dead.tick();

        later(JobTicker.LEASE.plusMinutes(1));
        ticker().tick();

        assertEquals(handler.runs().size(), 1);
        assertEquals(handler.runs().get(0).getAttempts(), 2, "The dead runner's attempt counts");
        final Job done = TestTicker.stored(job.getJobId());
        assertEquals(done.getStatus(), JobStatus.DONE);

        // And if the first runner was only slow: it runs too (at least once), but its record does not replace
        // the one that stands.
        dead.runHeld();
        assertEquals(handler.runs().size(), 2);
        assertEquals(TestTicker.stored(job.getJobId()), done);
    }

    @Test
    public void aTaskNeverDoublesAJobItIsStillRunning() {
        scheduleAt(T0);
        final TestTicker busy = TestTicker.holding(handlers, now::get);
        busy.tick();

        later(JobTicker.LEASE.plusMinutes(1));
        busy.tick();

        assertEquals(busy.held(), 1, "Its own lease running out is not a reason to start the job again");
    }

    @Test
    public void aDeadRunnersJobPastItsTimeIsGivenUpNotRunLate() {
        final Job job = TestTicker.schedule(handler.type(), T0, Duration.ofMinutes(10));
        TestTicker.holding(handlers, now::get).tick();

        later(JobTicker.LEASE.plusMinutes(1));
        ticker().tick();

        assertTrue(handler.runs().isEmpty());
        final Job stored = TestTicker.stored(job.getJobId());
        assertEquals(stored.getStatus(), JobStatus.FAILED);
        assertTrue(stored.getLastError().startsWith("Not finished by"), stored.getLastError());
    }

    @Test
    public void noMoreThanTheLimitRunAtOnce() {
        for (int i = 0; i < JobTicker.MAX_RUNNING + 2; i++) {
            scheduleAt(T0);
        }
        final TestTicker busy = TestTicker.holding(handlers, now::get);

        busy.tick();
        assertEquals(busy.held(), JobTicker.MAX_RUNNING);

        busy.runHeld();
        busy.tick();
        assertEquals(busy.held(), 2, "The rest waited a tick; none was lost");
        busy.runHeld();
        assertEquals(handler.runs().size(), JobTicker.MAX_RUNNING + 2);
    }

    @Test
    public void aRunThatCannotStartFreesItsPlaceAndComesBackWithTheLease() {
        final List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < JobTicker.MAX_RUNNING + 1; i++) {
            jobs.add(scheduleAt(T0));
        }

        new JobTicker(handlers, now::get, JobTickerTest::refuse).tick();

        // Every one was claimed: had a failed start kept its place, the last would have found none free.
        for (final Job job : jobs) {
            assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.RUNNING);
        }
        later(JobTicker.LEASE.plusMinutes(1));
        ticker().tick();
        assertEquals(handler.runs().size(), jobs.size(), "Each ran once after all, on its second attempt");
    }

    // ------------------------------------------------------------------ recurring jobs

    @Test
    public void aRecurringJobGoesRoundAgain() {
        final Daily daily = new Daily();
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(daily), now::get);
        final String jobId = Scheduler.recurringId(daily.type());

        ticker.tick();
        assertTrue(daily.runs().isEmpty(), "The first tick only makes sure the row is there");
        assertEquals(TestTicker.stored(jobId).getRunAt(), T0.plus(DAY), "Strictly after now: tomorrow's 09:00");

        later(DAY);
        ticker.tick();

        assertEquals(daily.runs().size(), 1);
        assertEquals(daily.runs().get(0).getRunAt(), T0.plus(DAY));
        final Job next = TestTicker.stored(jobId);
        assertEquals(next.getStatus(), JobStatus.PENDING);
        assertEquals(next.getRunAt(), T0.plus(DAY).plus(DAY));
        assertEquals(next.getNotAfter(), T0.plus(DAY).plus(DAY).plus(WINDOW));
        assertEquals(next.getAttempts(), 0);
        assertNull(next.getLastError());
        assertNull(next.getExpires(), "A recurring row is never left to expire");
    }

    @Test
    public void aRecurringJobThatMissedItsTimeIsSkippedAndWaitsForTheNext() {
        final Daily daily = new Daily();
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(daily), now::get);
        ticker.tick();

        later(DAY.plus(WINDOW).plusMinutes(1));
        ticker.tick();

        assertTrue(daily.runs().isEmpty(), "A day's run is not started three hours late");
        final Job next = TestTicker.stored(Scheduler.recurringId(daily.type()));
        assertEquals(next.getStatus(), JobStatus.PENDING);
        assertEquals(next.getRunAt(), T0.plus(DAY).plus(DAY));
        assertTrue(next.getLastError().startsWith("Not started by"), "Why yesterday did not run stays readable");
    }

    @Test
    public void aRecurringJobThatKeepsFailingIsGivenUpForTheDayOnly() {
        final Daily daily = new Daily();
        daily.script(JobTickerTest::tryAgain);
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(daily), now::get);
        final String jobId = Scheduler.recurringId(daily.type());
        ticker.tick();
        later(DAY);

        final Job next = tickUntilSettled(ticker, jobId, T0.plus(DAY));

        assertEquals(next.getStatus(), JobStatus.PENDING, "Without this the job would retire for good");
        assertEquals(next.getRunAt(), T0.plus(DAY).plus(DAY));
        assertEquals(next.getAttempts(), 0);
        assertTrue(next.getLastError().startsWith("Gave up after"), next.getLastError());
        for (final Job run : daily.runs()) {
            assertEquals(run.getRunAt(), T0.plus(DAY), "Every retry was the same occurrence");
        }
    }

    @Test
    public void aTickThatFindsTheRecurringRowRightWritesNothing() {
        final Daily daily = new Daily();
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(daily), now::get);
        ticker.tick();
        final Job first = TestTicker.stored(Scheduler.recurringId(daily.type()));

        later(Duration.ofMinutes(1));
        ticker.tick();

        assertEquals(TestTicker.stored(first.getJobId()), first, "Same version: read, not rewritten");
    }

    @Test
    public void aChangedHourMovesTheWaitingRowAtTheNextTick() {
        final Daily daily = new Daily();
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(daily), now::get);
        ticker.tick();
        final String jobId = Scheduler.recurringId(daily.type());
        assertEquals(TestTicker.stored(jobId).getRunAt(), T0.plus(DAY));

        // An admin moves the send hour from 9 to 12 at 9:01. No restart: the next tick follows it.
        daily.hour = 12;
        later(Duration.ofMinutes(1));
        ticker.tick();
        assertEquals(TestTicker.stored(jobId).getRunAt(), T0.plus(Duration.ofHours(3)));

        later(Duration.ofHours(3));
        ticker.tick();
        assertEquals(daily.runs().size(), 1, "And it runs at the new hour, the same day");
    }

    // ------------------------------------------------------------------ the loop itself

    @Test
    public void aTickSurvivesAHandlerWhoseScheduleIsBrokenAndStillRunsTheRest() {
        final Daily badSetting = new Daily();
        badSetting.nextRunFails = new IllegalStateException("bad zone setting");
        final Job job = scheduleAt(T0);
        final TestTicker ticker = TestTicker.inline(handlers.register(badSetting), now::get);

        ticker.tick();
        assertEquals(handler.runs().size(), 1, "One handler's bad setting does not stop every other job");
        assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.DONE);

        // And it is asked again at the next tick, not given up on.
        badSetting.nextRunFails = null;
        ticker.tick();
        assertNotNull(TestTicker.stored(Scheduler.recurringId(badSetting.type())));
    }

    /**
     * An image deployed before its infrastructure meets a missing table, or a table its role may not touch.
     * Either way the operator gets ONE plain line a minute that names the table and what is not running, with no
     * stack trace, and the tick survives to try again.
     */
    @Test
    public void aTableThatIsMissingOrNotGrantedIsSaidPlainlyAndTheTickSurvives() {
        final RuntimeException denied = DynamoDbException.builder().message("not authorized to perform Query")
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException").build()).build();
        final RuntimeException missing =
                ResourceNotFoundException.builder().message("Requested resource not found").build();
        for (final RuntimeException notDeployed : List.of(missing, denied)) {
            final Daily daily = new Daily();
            daily.nextRunFails = notDeployed;
            try (LogCapture log = LogCapture.of(JobTicker.class)) {
                TestTicker.inline(new JobHandlers().register(daily), now::get).tick();
                final List<LogCapture.Line> errors =
                        log.lines().stream().filter(line -> line.level() == Level.ERROR).toList();
                assertEquals(errors.size(), 1, "One line, not one per handler plus one: " + errors);
                assertTrue(errors.get(0).message().contains("scheduled_jobs")
                        && errors.get(0).message().contains(daily.type()), errors.get(0).message());
                assertNull(errors.get(0).thrown(), "It repeats every minute: no stack trace");
            }
        }
    }

    @Test
    public void aTickSurvivesWhateverItsOwnPassThrows() {
        final Supplier<Instant> brokenClock = JobTickerTest::noClock;
        TestTicker.inline(new JobHandlers().register(new Daily()), brokenClock).tick();
    }

    private static Instant noClock() {
        throw new IllegalStateException("no clock");
    }

    @Test
    public void theTimerThreadIsVirtualAndTicksStartOnTheMinute() {
        final Thread thread = JobTicker.timerThread(JobTickerTest::nothingToDo);
        assertTrue(thread.isVirtual(), "It sleeps most of its life; that belongs on a virtual thread");
        assertEquals(thread.getName(), "trip-jobs");
        assertEquals(JobTicker.millisToNextMinute(T0.toEpochMilli()), 60_000L);
        assertEquals(JobTicker.millisToNextMinute(T0.toEpochMilli() + 59_999L), 1L);
    }

    private static void nothingToDo() {
    }

    @Test
    public void startAndStopAreIdempotent() {
        final JobHandlers none = new JobHandlers();
        try {
            JobTicker.start(none);
            JobTicker.start(none);
        } finally {
            JobTicker.stop();
            JobTicker.stop();
        }
    }
}
