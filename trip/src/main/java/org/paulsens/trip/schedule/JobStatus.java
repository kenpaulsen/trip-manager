package org.paulsens.trip.schedule;

/** Where a {@link Job} stands. Only {@link #PENDING} and {@link #RUNNING} jobs are in the {@code due} index. */
public enum JobStatus {
    /** Waiting for its time (or for a retry). */
    PENDING,
    /** Claimed by one task, under a lease; a lease that runs out puts the job back within the ticker's reach. */
    RUNNING,
    DONE,
    /** It ran and could not finish: the handler said so, or it kept failing until its time ran out. */
    FAILED,
    /** It was never started in time. A job is not run late. */
    SKIPPED,
    CANCELED;

    /** Whether the ticker may still pick the job up. */
    public boolean isClaimable() {
        return this == PENDING || this == RUNNING;
    }
}
