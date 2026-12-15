package org.paulsens.trip.schedule;

import java.time.Instant;
import java.util.Objects;

/** What a {@link JobHandler} answers for one run. A handler that throws is answered for as {@link #retry}. */
public record JobResult(Kind kind, Instant at, String reason) {

    /** The four things a run can come to. */
    public enum Kind {
        DONE,
        RETRY,
        AGAIN_AT,
        FAILED
    }

    /** Finished. A recurring job waits for its next occurrence; any other job is over. */
    public static JobResult done() {
        return new JobResult(Kind.DONE, null, null);
    }

    /** Not finished, try again shortly: the same occurrence, for as long as its time allows. */
    public static JobResult retry(final String reason) {
        return new JobResult(Kind.RETRY, null, reason);
    }

    /** Finished for now, and wanted again at {@code at}: a new occurrence of the same job. */
    public static JobResult againAt(final Instant at) {
        return new JobResult(Kind.AGAIN_AT, Objects.requireNonNull(at, "at"), null);
    }

    /** Cannot be done and trying again will not help. */
    public static JobResult failed(final String reason) {
        return new JobResult(Kind.FAILED, null, reason);
    }
}
