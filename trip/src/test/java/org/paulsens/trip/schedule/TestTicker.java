package org.paulsens.trip.schedule;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.paulsens.trip.dynamo.DAO;

/**
 * A {@link JobTicker} a test drives by hand, with its own clock: {@link #tick} is one pass, run on the calling
 * thread, so a test never waits on real time. Shared, and public, so a handler's own test (in the handler's
 * package) can run it through the real scheduler instead of calling {@code run} and hoping.
 *
 * <p>The job store is the suite's one shared store. Tests stay apart by TYPE: a ticker leaves alone every job
 * whose type its registry does not know, so a test that registers its own type never runs another test's job.
 */
public final class TestTicker {
    private final JobTicker ticker;
    private final List<Runnable> held;

    private TestTicker(final JobHandlers handlers, final Supplier<Instant> clock, final boolean hold) {
        this.held = hold ? new ArrayList<>() : null;
        this.ticker = new JobTicker(handlers, clock, hold ? held::add : Runnable::run);
    }

    /** Runs each claimed job inside {@link #tick}, so the job's outcome is stored when the tick returns. */
    public static TestTicker inline(final JobHandlers handlers, final Supplier<Instant> clock) {
        return new TestTicker(handlers, clock, false);
    }

    /** Claims jobs and runs none of them until {@link #runHeld}: a runner that is still busy, or that died. */
    public static TestTicker holding(final JobHandlers handlers, final Supplier<Instant> clock) {
        return new TestTicker(handlers, clock, true);
    }

    public void tick() {
        ticker.tick();
    }

    /** How many claimed jobs are waiting for {@link #runHeld}. */
    public int held() {
        return held.size();
    }

    public void runHeld() {
        final List<Runnable> runs = List.copyOf(held);
        held.clear();
        runs.forEach(Runnable::run);
    }

    /** Schedules a one-time job of {@code type} under an id of its own, and answers it as stored. */
    public static Job schedule(final String type, final Instant runAt, final Duration startWithin) {
        final Job request = occurrence(type, runAt, startWithin);
        if (!new Scheduler().schedule(request)) {
            throw new IllegalStateException("A fresh job id was already taken: " + request.getJobId());
        }
        return stored(request.getJobId());
    }

    /** A job of {@code type} that is stored nowhere, for calling a handler's {@code run} directly. */
    public static Job occurrence(final String type, final Instant runAt, final Duration startWithin) {
        return Job.builder().jobId("test:" + UUID.randomUUID()).type(type).owner("test:" + type).runAt(runAt)
                .dueAt(runAt).notAfter(runAt.plus(startWithin)).build();
    }

    /**
     * {@code real} under a type of this call's own, and never recurring. A handler's own test runs it through
     * the ticker this way: its jobs are then invisible to every other test's ticker (and theirs to this one),
     * and no shared recurring row is created under the handler's real type.
     */
    public static JobHandler isolated(final JobHandler real) {
        return new Isolated("test." + UUID.randomUUID(), real);
    }

    private record Isolated(String type, JobHandler real) implements JobHandler {
        @Override
        public JobResult run(final Job job) {
            return real.run(job);
        }
    }

    /** The job as the store holds it now. */
    public static Job stored(final String jobId) {
        return DAO.getInstance().getJob(jobId).orElseThrow();
    }
}
