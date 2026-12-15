package org.paulsens.trip.schedule;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import lombok.Builder;
import lombok.Value;

/**
 * One piece of work to do at a time: a row of {@code scheduled_jobs} ({@code docs/scheduler.md}). It says WHAT
 * only by its {@link #type}, the key of the {@link JobHandler} that runs it, and a small {@link #payload} of ids
 * and scalars; the scheduler never looks inside either.
 *
 * <p>Three times, kept apart on purpose:
 *
 * <ul>
 *   <li>{@link #runAt}: when this occurrence was meant to run. It does NOT move when a run is retried, so a
 *       handler may derive "which day is this run for" from it and get the same answer on every attempt.</li>
 *   <li>{@link #notAfter}: the latest a run may START. Past it the job is skipped or given up, never run late.</li>
 *   <li>{@link #dueAt}: when the ticker should next look at the job, and the sort key of the {@code due} index.
 *       It is {@code runAt} at first, the retry time after a failed attempt, and while the job is
 *       {@link JobStatus#RUNNING} the end of the runner's lease, which is how a job whose runner died comes back
 *       into reach with no second query.</li>
 * </ul>
 *
 * <p>Immutable: every change is a copy, saved by a conditional put on {@link #version}, so two tasks that both
 * try to take a job cannot both succeed.
 */
@Value
public class Job {
    /** The id prefix of the one row a recurring handler keeps ({@link Scheduler#recurringId}). */
    public static final String RECURRING_PREFIX = "recurring:";
    /** The {@link #owner} of a job that belongs to no trip and no organization. */
    public static final String SITE_OWNER = "site";
    /** A failure reason is kept for a person to read, not as a log: long ones are cut. */
    static final int MAX_ERROR_LENGTH = 500;

    /** The caller's own deterministic key: scheduling the same id twice schedules once. */
    String jobId;
    String type;
    Map<String, String> payload;
    Instant runAt;
    Instant notAfter;
    Instant dueAt;
    JobStatus status;
    /** How many times this occurrence has been started. */
    int attempts;
    /** Why the last attempt (or the last occurrence of a recurring job) did not finish; null after a clean run. */
    String lastError;
    /** The organization the job belongs to, when it belongs to one. */
    String orgId;
    /** {@code trip:<id>}, {@code org:<id>} or {@link #SITE_OWNER}: what "upcoming" lists are read by. */
    String owner;
    /** A recurring job is one row for good: when an occurrence ends, its handler names the next one. */
    boolean recurring;
    /** Epoch seconds after which the store may drop the row (its TTL); set only on a finished job. */
    Long expires;
    long version;

    @Builder(toBuilder = true)
    @JsonCreator
    public Job(
            @JsonProperty("jobId") final String jobId,
            @JsonProperty("type") final String type,
            @JsonProperty("payload") final Map<String, String> payload,
            @JsonProperty("runAt") final Instant runAt,
            @JsonProperty("notAfter") final Instant notAfter,
            @JsonProperty("dueAt") final Instant dueAt,
            @JsonProperty("status") final JobStatus status,
            @JsonProperty("attempts") final int attempts,
            @JsonProperty("lastError") final String lastError,
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("owner") final String owner,
            @JsonProperty("recurring") final boolean recurring,
            @JsonProperty("expires") final Long expires,
            @JsonProperty("version") final long version) {
        this.jobId = jobId;
        this.type = type;
        this.payload = (payload == null) ? Map.of() : Map.copyOf(payload);
        this.runAt = runAt;
        this.notAfter = notAfter;
        this.dueAt = dueAt;
        this.status = (status == null) ? JobStatus.PENDING : status;
        this.attempts = attempts;
        this.lastError = lastError;
        this.orgId = orgId;
        this.owner = owner;
        this.recurring = recurring;
        this.expires = expires;
        this.version = version;
    }

    /** How long after {@link #runAt} a run may still start. */
    public Duration startWindow() {
        return Duration.between(runAt, notAfter);
    }

    /** Taken by one task until {@code leaseUntil}. */
    public Job claimed(final Instant leaseUntil) {
        return toBuilder().status(JobStatus.RUNNING).attempts(attempts + 1).dueAt(leaseUntil).build();
    }

    /** Back to waiting after a failed attempt. Only {@link #dueAt} moves: the occurrence is the same one. */
    public Job retryAt(final Instant when, final String error) {
        return toBuilder().status(JobStatus.PENDING).dueAt(when).lastError(cut(error)).build();
    }

    /** A NEW occurrence at {@code next}, startable for {@code window} after it. */
    public Job rearmed(final Instant next, final Duration window, final String note) {
        return toBuilder().status(JobStatus.PENDING).runAt(next).dueAt(next).notAfter(next.plus(window)).attempts(0)
                .lastError(cut(note)).expires(null).build();
    }

    /** Over, and out of the {@code due} index; the store may drop the row after {@code keepUntil}. */
    public Job finished(final JobStatus end, final String note, final Instant keepUntil) {
        return toBuilder().status(end).dueAt(null).lastError(cut(note)).expires(keepUntil.getEpochSecond()).build();
    }

    private static String cut(final String text) {
        return (text == null || text.length() <= MAX_ERROR_LENGTH) ? text : text.substring(0, MAX_ERROR_LENGTH);
    }
}
