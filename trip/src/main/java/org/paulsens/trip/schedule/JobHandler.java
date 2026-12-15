package org.paulsens.trip.schedule;

/**
 * The code behind one {@link Job#getType type} of job. Registered by hand at startup ({@link JobHandlers}).
 *
 * <p>Delivery is AT LEAST once: a runner can die after doing the work and before saying so, and a run that
 * outlives its lease can be started again by another task. So every handler must be safe to run twice, and must
 * re-check its own conditions when it runs (is this still wanted, still approved, still unpaid) instead of
 * trusting what was true when the job was scheduled.
 */
public interface JobHandler {
    /** The key jobs name this handler by. It is stored in every job row, so it is never renamed. */
    String type();

    /**
     * Runs the job on the calling (virtual) thread, with the system identity bound. Throwing is the same as
     * answering {@link JobResult#retry}.
     */
    JobResult run(Job job);
}
