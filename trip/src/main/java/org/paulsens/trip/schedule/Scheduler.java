package org.paulsens.trip.schedule;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.dynamo.DAO;

/**
 * The way work gets ONTO the schedule ({@code docs/scheduler.md}); {@link JobTicker} is what takes it off. It
 * knows jobs, times and handlers' type keys and nothing about what any job does: this package imports nothing
 * from the mail, reminder, chat or action packages ({@code ArchitectureTest}), which is what keeps it usable
 * for work that is not mail.
 *
 * <p>Stateless: build one where it is needed.
 */
@Slf4j
public final class Scheduler {
    private final Supplier<Instant> clock;

    public Scheduler() {
        this(Instant::now);
    }

    Scheduler(final Supplier<Instant> clock) {
        this.clock = clock;
    }

    /** The id of the one row a recurring handler keeps. */
    public static String recurringId(final String type) {
        return Job.RECURRING_PREFIX + type;
    }

    /**
     * Schedules a job once. The request names what and when: {@code jobId}, {@code type}, {@code runAt},
     * {@code notAfter} and {@code owner} are required, {@code payload} and {@code orgId} optional; everything
     * else about the stored job is the scheduler's to set.
     *
     * <p>The {@code jobId} is the caller's dedupe key, so it must be DETERMINISTIC (built from what the job is
     * about, never random): scheduling the same id again changes nothing.
     *
     * @return true when this call scheduled it; false when a job with that id already exists, in any status.
     * @throws IllegalArgumentException for a request missing a required part, or whose window is backwards.
     */
    public boolean schedule(final Job request) {
        require(request.getJobId(), "jobId");
        require(request.getType(), "type");
        require(request.getOwner(), "owner");
        if (request.getRunAt() == null || request.getNotAfter() == null
                || request.getNotAfter().isBefore(request.getRunAt())) {
            throw new IllegalArgumentException("A job needs a runAt and a notAfter that is not before it");
        }
        final Job job = request.toBuilder().status(JobStatus.PENDING).dueAt(request.getRunAt()).attempts(0)
                .lastError(null).recurring(false).expires(null).version(0L).build();
        return DAO.getInstance().saveJob(job).isPresent();
    }

    /**
     * Makes sure a recurring handler has its one job row, waiting for the handler's next time. Safe to call from
     * every task as often as it likes (the ticker does, every minute): the row is created only if it is missing,
     * and a row that is already right costs one read and no write.
     *
     * <p>A waiting row is moved only to an EARLIER time: the handler's hour or zone setting changed and its next
     * time now comes before the one the row is waiting for. It is never moved later. With the hour at 9, an
     * admin who sets it to 8 at 8:30 has named tomorrow's 8:00 as the next time, and moving the row there would
     * silently drop today's 9:00 run; left alone, today still runs and the new hour starts tomorrow. A row that
     * is due, running or mid-retry is left exactly as it is.
     */
    public void ensureRecurring(final RecurringJobHandler handler) {
        final Instant now = clock.get();
        final Instant next = handler.nextRun(now);
        final String jobId = recurringId(handler.type());
        final Job stored = DAO.getInstance().getJob(jobId).orElse(null);
        if (stored == null) {
            final Job fresh = Job.builder().jobId(jobId).type(handler.type()).owner(Job.SITE_OWNER).recurring(true)
                    .runAt(next).dueAt(next).notAfter(next.plus(handler.startWithin())).build();
            final boolean created = DAO.getInstance().saveJob(fresh).isPresent();
            log.info("Recurring job {} {} for {}", jobId, created ? "created" : "was created by another task", next);
        } else if (isStale(stored, now, next)) {
            log.info("Recurring job {} moved from {} to {}", jobId, stored.getRunAt(), next);
            DAO.getInstance().saveJob(stored.rearmed(next, handler.startWithin(), stored.getLastError()));
        }
    }

    /** Finished somehow (a recurring row never should be), or still waiting while an earlier time has come up. */
    private static boolean isStale(final Job stored, final Instant now, final Instant next) {
        if (!stored.getStatus().isClaimable()) {
            return true;
        }
        return stored.getStatus() == JobStatus.PENDING && stored.getAttempts() == 0
                && stored.getDueAt().isAfter(now) && next.isBefore(stored.getRunAt());
    }

    /**
     * Cancels a job that has not started. A running job is not interrupted, and a recurring job is not canceled
     * this way (it would be back at the next start): stop its handler's own switch instead.
     *
     * @return true when this call canceled it.
     */
    public boolean cancel(final String jobId) {
        final Optional<Job> stored = DAO.getInstance().getJob(jobId)
                .filter(job -> job.getStatus() == JobStatus.PENDING && !job.isRecurring());
        return stored.isPresent() && DAO.getInstance().saveJob(stored.get().finished(JobStatus.CANCELED, null,
                clock.get().plus(JobTicker.KEEP_FINISHED))).isPresent();
    }

    /** An owner's jobs ({@code trip:<id>}, {@code org:<id>}, {@link Job#SITE_OWNER}), soonest first. */
    public List<Job> listFor(final String owner) {
        return DAO.getInstance().getJobsOwnedBy(owner).stream()
                .sorted(Comparator.comparing(Job::getRunAt))
                .toList();
    }

    private static void require(final String value, final String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("A job needs a " + name);
        }
    }
}
