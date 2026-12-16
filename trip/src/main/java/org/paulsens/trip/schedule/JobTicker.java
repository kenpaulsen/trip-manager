package org.paulsens.trip.schedule;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.JobDAO;

/**
 * Takes work OFF the schedule ({@code docs/scheduler.md}): once a minute it asks the store what is due, takes
 * each job with a conditional write, runs its handler and records how that ended. One per JVM, on one virtual
 * timer thread; each job runs on a virtual thread of its own, so a long job never holds up the next tick.
 *
 * <p>Where "once" comes from: every task (blue and green during a deploy, or any later second task) runs its
 * own ticker against the same rows, and the claim is a put conditional on the row's version, so exactly one of
 * them gets a given attempt. A claim is a LEASE: it ends by itself, so a job whose runner died is picked up
 * again. That makes delivery at-least-once, which is why handlers must be safe to run twice.
 *
 * <p>What it never does: run a job late (past {@code notAfter} it is skipped or given up, with the reason
 * kept), drop one silently, or touch a job whose type this task has no handler for (a newer task's work,
 * during a rolling deploy).
 */
@Slf4j
public final class JobTicker {
    static final Duration TICK = Duration.ofMinutes(1);
    /**
     * How long one claim holds. Long enough for an ordinary run; a run that outlives it may be started again by
     * ANOTHER task, which handlers tolerate. This task never does that to itself ({@link #inFlight}). Longer
     * than the ten-minute cache locks the first two handlers take, so a run taken over from a dead runner is
     * not turned away by that runner's own lock.
     */
    public static final Duration LEASE = Duration.ofMinutes(15);
    static final Duration RETRY_BASE = Duration.ofMinutes(5);
    /** Spread, so several tasks retrying the same kind of thing do not wake in step. */
    static final Duration RETRY_JITTER = Duration.ofMinutes(2);
    /** Jobs this task runs at once. With none free a due job simply waits for the next tick. */
    static final int MAX_RUNNING = 4;
    /** How long a finished job's row is kept for reading before the store may drop it. */
    static final Duration KEEP_FINISHED = Duration.ofDays(30);

    /** Guards start and stop. A private lock, not the class's own, which any code holding the class could take. */
    private static final Object LIFECYCLE = new Object();
    private static final ThreadFactory JOB_THREADS = Thread.ofVirtual().name("trip-job-", 1).factory();
    private static ScheduledExecutorService timer;

    private final JobHandlers handlers;
    private final Scheduler scheduler;
    private final Supplier<Instant> clock;
    private final Consumer<Runnable> spawner;
    private final Semaphore permits = new Semaphore(MAX_RUNNING);
    /** Jobs this task is running now. The lease is for a runner that DIED; a live one must not be doubled. */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    JobTicker(final JobHandlers handlers, final Supplier<Instant> clock, final Consumer<Runnable> spawner) {
        this.handlers = handlers;
        this.scheduler = new Scheduler(clock);
        this.clock = clock;
        this.spawner = spawner;
    }

    /**
     * Starts the ticker once per JVM; later calls do nothing. It touches no store here, on purpose: startup must
     * not be able to fail because a table is slow or missing. The recurring rows are made sure of on every tick.
     */
    public static void start(final JobHandlers handlers) {
        synchronized (LIFECYCLE) {
            if (timer != null) {
                return;
            }
            final JobTicker ticker = new JobTicker(handlers, Instant::now, JobTicker::startJobThread);
            timer = Executors.newSingleThreadScheduledExecutor(JobTicker::timerThread);
            timer.scheduleAtFixedRate(ticker::tick, millisToNextMinute(System.currentTimeMillis()), TICK.toMillis(),
                    TimeUnit.MILLISECONDS);
        }
        log.info("Job ticker started for {}", handlers.types());
    }

    public static void stop() {
        synchronized (LIFECYCLE) {
            if (timer == null) {
                return;
            }
            timer.shutdownNow();
            timer = null;
        }
        log.info("Job ticker stopped");
    }

    static Thread timerThread(final Runnable body) {
        // Virtual, so a thread that mostly sleeps costs no carrier, and always daemon. Deliberately NOT a
        // TripThreads thread: those ride the background cache lane, which sheds early, and a handler may depend
        // on the cache to send once.
        return Thread.ofVirtual().name("trip-jobs").unstarted(body);
    }

    private static void startJobThread(final Runnable body) {
        JOB_THREADS.newThread(body).start();
    }

    /** On the minute, so a job due at 9:00 starts at 9:00 and not at some point in the minute after. */
    static long millisToNextMinute(final long nowMillis) {
        return TICK.toMillis() - Math.floorMod(nowMillis, TICK.toMillis());
    }

    /**
     * One pass. Never throws: this is the top of the only thread that can ever run a scheduled job again, and an
     * exception out of a fixed-rate task cancels every later run.
     */
    void tick() {
        try {
            ScopedValue.where(RequestContext.SCOPE, RequestContext.system()).run(this::boundTick);
        } catch (final RuntimeException ex) {
            if (JobDAO.isNotDeployed(ex)) {
                // No stack trace: this line repeats every minute until the infrastructure deploy lands.
                log.error("The scheduled_jobs table is missing, lacks an index, or is not granted to this task "
                        + "(cdk deploy TripApp creates all three). Until then NOTHING scheduled runs: {} ({})",
                        handlers.types(), ex.getMessage());
            } else {
                log.error("The job tick failed; trying again in a minute. Waiting: {}", handlers.types(), ex);
            }
        }
    }

    private void boundTick() {
        final Instant now = clock.get();
        handlers.recurring().forEach(this::ensure);
        for (final Job job : DAO.getInstance().getDueJobs(now.plusMillis(1))) {
            if (!dispatchSafely(job, now)) {
                log.warn("{} jobs are already running here; the rest of what is due waits a minute", MAX_RUNNING);
                return;
            }
        }
    }

    /**
     * On every tick, for one small read each: a row that was never created (the store was down at the first
     * tick) is created at the next, and a row waiting for a time its handler no longer names follows a changed
     * hour or zone setting within a minute, not at the next restart.
     */
    private void ensure(final RecurringJobHandler handler) {
        try {
            scheduler.ensureRecurring(handler);
        } catch (final RuntimeException ex) {
            if (JobDAO.isNotDeployed(ex)) {
                // Not this handler's trouble: nothing can run, and the tick says so once.
                throw ex;
            }
            // One handler's bad setting must not keep every other job from running.
            log.error("Unable to make sure of the recurring job '{}'; trying again in a minute", handler.type(), ex);
        }
    }

    /** @return false when no more jobs can be started on this tick. */
    private boolean dispatchSafely(final Job job, final Instant now) {
        try {
            return dispatch(job, now);
        } catch (final RuntimeException ex) {
            log.error("Job {} ({}) could not be dispatched; it is looked at again in a minute", job.getJobId(),
                    job.getType(), ex);
            return true;
        }
    }

    private boolean dispatch(final Job job, final Instant now) {
        final JobHandler handler = handlers.find(job.getType()).orElse(null);
        if (handler == null || inFlight.contains(job.getJobId()) || !job.getStatus().isClaimable()) {
            return true;
        }
        if (now.isAfter(job.getNotAfter())) {
            expire(job, handler, now);
            return true;
        }
        if (!permits.tryAcquire()) {
            return false;
        }
        boolean started = false;
        try {
            final Optional<Job> claimed = DAO.getInstance().saveJob(job.claimed(now.plus(LEASE)));
            if (claimed.isPresent()) {
                inFlight.add(job.getJobId());
                spawner.accept(() -> runClaimed(claimed.get(), handler));
                started = true;
            }
        } finally {
            if (!started) {
                // Lost the claim to another task, or the run could not start (its own cleanup then never will,
                // and the lease brings the job back). Either way this slot is free again.
                release(job.getJobId());
            }
        }
        return true;
    }

    /** Past its time. Never started: skipped. Started and never finished (its runner died): given up. */
    private void expire(final Job job, final JobHandler handler, final Instant now) {
        if (job.getAttempts() == 0) {
            conclude(job, handler, JobStatus.SKIPPED, "Not started by " + job.getNotAfter() + ", so not run", now);
        } else {
            conclude(job, handler, JobStatus.FAILED, "Not finished by " + job.getNotAfter() + " after "
                    + job.getAttempts() + " attempt(s). Last: " + job.getLastError(), now);
        }
    }

    private void runClaimed(final Job job, final JobHandler handler) {
        try {
            ScopedValue.where(RequestContext.SCOPE, RequestContext.system()).run(() -> runBound(job, handler));
        } catch (final RuntimeException ex) {
            log.error("The outcome of job {} ({}) could not be recorded; its lease brings it back", job.getJobId(),
                    job.getType(), ex);
        } finally {
            release(job.getJobId());
        }
    }

    private void release(final String jobId) {
        inFlight.remove(jobId);
        permits.release();
    }

    private void runBound(final Job job, final JobHandler handler) {
        record(job, handler, resultOf(job, handler), clock.get());
    }

    private static JobResult resultOf(final Job job, final JobHandler handler) {
        try {
            return Objects.requireNonNull(handler.run(job), "a handler must answer");
        } catch (final RuntimeException ex) {
            log.error("Job {} ({}) failed on attempt {}", job.getJobId(), job.getType(), job.getAttempts(), ex);
            return JobResult.retry(ex.toString());
        }
    }

    private void record(final Job job, final JobHandler handler, final JobResult result, final Instant now) {
        switch (result.kind()) {
            case DONE -> conclude(job, handler, JobStatus.DONE, null, now);
            case FAILED -> conclude(job, handler, JobStatus.FAILED, result.reason(), now);
            case AGAIN_AT -> save(job, job.rearmed(result.at(), job.startWindow(), null));
            default -> retry(job, handler, result.reason(), now);
        }
    }

    private void retry(final Job job, final JobHandler handler, final String reason, final Instant now) {
        // The jitter only keeps several tasks from retrying in step, so the clock's low bits are plenty.
        final long jitterMs = Math.floorMod(System.nanoTime(), RETRY_JITTER.toMillis() + 1);
        final Instant next = now.plus(RETRY_BASE).plusMillis(jitterMs);
        if (next.isAfter(job.getNotAfter())) {
            conclude(job, handler, JobStatus.FAILED, "Gave up after " + job.getAttempts() + " attempt(s). Last: "
                    + reason, now);
        } else {
            save(job, job.retryAt(next, reason));
        }
    }

    /** The end of an occurrence. A recurring job goes round again; anything else is over. */
    private void conclude(final Job job, final JobHandler handler, final JobStatus end, final String note,
            final Instant now) {
        if (end == JobStatus.DONE) {
            log.debug("Job {} ({}) done", job.getJobId(), job.getType());
        } else {
            log.error("Job {} ({}) for {} {}: {}", job.getJobId(), job.getType(), job.getRunAt(), end, note);
        }
        if (job.isRecurring() && handler instanceof RecurringJobHandler recurring) {
            final Instant next = recurring.nextRun(now);
            // Once per occurrence, at INFO: the one line that shows from the log that the scheduler is alive.
            log.info("Recurring job {} {} for {}; next run {}", job.getJobId(), end, job.getRunAt(), next);
            save(job, job.rearmed(next, recurring.startWithin(), note));
        } else {
            save(job, job.finished(end, note, now.plus(KEEP_FINISHED)));
        }
    }

    private static void save(final Job held, final Job next) {
        if (DAO.getInstance().saveJob(next).isEmpty()) {
            // Our lease ran out mid-run and another task took the job. Its record stands, not ours.
            log.warn("Job {} ({}) was taken over by another task before this one recorded its outcome",
                    held.getJobId(), held.getType());
        }
    }
}
