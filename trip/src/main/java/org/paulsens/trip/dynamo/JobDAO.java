package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.paulsens.trip.schedule.Job;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * {@code scheduled_jobs} (PK jobId): the generic scheduler's one table ({@code docs/scheduler.md}). A row is the
 * {@link Job} as JSON plus the top-level attributes its two indexes and its TTL read:
 *
 * <ul>
 *   <li>{@link #DUE_INDEX} (PK {@code due}, SK {@code dueAt}), SPARSE: only a job the ticker may still pick up
 *       carries {@code due}, so "what is due now" is one small Query and never a Scan. The sort key is the job's
 *       {@code dueAt}, not its {@code runAt}: while a job runs, {@code dueAt} is the end of its lease, so the same
 *       query also finds a job whose runner died.</li>
 *   <li>{@link #BY_OWNER} (PK {@code owner}, SK {@code runAt}): a trip's or an organization's jobs, for
 *       "upcoming" lists.</li>
 *   <li>{@code expires}: epoch seconds, on finished rows only. Cleanup, never a trigger (a TTL delete can be
 *       days late).</li>
 * </ul>
 *
 * <p>Every write is the versioned conditional put ({@link VersionedWrites#conditionalPut}): a job is created
 * only if its id is free, and changed only by whoever holds its current version. That put IS the lease: two
 * tasks that both try to take a job cannot both succeed.
 *
 * <p>Deliberately UNCACHED, like {@link ReminderDAO}: a claim must never be answered from a cache, and in local
 * mode the cache would be the store.
 */
public class JobDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table and its indexes for local mode. */
    static final String JOBS_TABLE = "scheduled_jobs";
    static final String JOB_ID = "jobId";
    static final String DUE_INDEX = "due";
    static final String DUE = "due";
    static final String DUE_AT = "dueAt";
    static final String BY_OWNER = "by-owner";
    static final String OWNER = "owner";
    static final String RUN_AT = "runAt";
    static final String EXPIRES = "expires";
    private static final String CONTENT = "content";
    /** The one value {@code due} ever has: the index wants a partition key, the query wants every due job. */
    private static final String DUE_FLAG = "1";
    /**
     * Index sort keys compare as STRINGS, so the width is fixed: {@code Instant.toString} drops a zero fraction,
     * and "...00Z" sorts after "...00.500Z".
     */
    private static final DateTimeFormatter SORTABLE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;

    protected JobDAO(final ObjectMapper mapper, final Persistence persistence) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
    }

    /**
     * Stores {@code job} over the version it was read at ({@code job.getVersion()}; 0 creates).
     *
     * @return the stored job, its version bumped; empty when the id was taken (a create) or someone else changed
     *         the job first (anything else). Empty is an ordinary answer, not an error: it is how a second
     *         schedule of the same id, and the loser of a claim, find out.
     */
    protected Optional<Job> save(final Job job) {
        final Job next = job.toBuilder().version(job.getVersion() + 1).build();
        final Map<String, AttributeValue> item = itemFor(next);
        try {
            persistence.putItem(b -> VersionedWrites.conditionalPut(b, JOBS_TABLE, item, JOB_ID, job.getVersion()));
            return Optional.of(next);
        } catch (final ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
    }

    protected Optional<Job> get(final String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(rows.get(persistence, JOBS_TABLE, Map.of(JOB_ID, str(jobId)), Job.class));
    }

    /**
     * Every job the ticker should look at: waiting with its time come, or running on a lease that ended before
     * {@code before}. The index is eventually consistent, which costs nothing here: a row it has not caught up
     * on fails the version check when it is claimed, and is seen again a minute later.
     */
    protected List<Job> due(final Instant before) {
        return rows.parseAll(Job.class, persistence.queryAll(b -> b.tableName(JOBS_TABLE).indexName(DUE_INDEX)
                .keyConditionExpression("#d = :d AND #t < :before")
                .expressionAttributeNames(Map.of("#d", DUE, "#t", DUE_AT))
                .expressionAttributeValues(Map.of(":d", str(DUE_FLAG), ":before", str(sortable(before))))));
    }

    /** One owner's jobs of every status, earliest {@code runAt} first. */
    protected List<Job> ownedBy(final String owner) {
        if (owner == null || owner.isBlank()) {
            return List.of();
        }
        return rows.parseAll(Job.class, persistence.queryAll(b -> b.tableName(JOBS_TABLE).indexName(BY_OWNER)
                .keyConditionExpression("#o = :o")
                .expressionAttributeNames(Map.of("#o", OWNER))
                .expressionAttributeValues(Map.of(":o", str(owner)))));
    }

    /**
     * Whether a failure means the table is not there for this task yet: the table or an index is missing, or the
     * task's role may not use it. Both happen together when an image is deployed before the infrastructure that
     * creates the table and its grant, and both mend themselves when that deploy lands, so the ticker says ONE
     * plain thing for either instead of a stack trace a minute.
     */
    public static boolean isNotDeployed(final RuntimeException ex) {
        if (PaymentDAO.isMissingIndex(ex)) {
            return true;
        }
        return ex instanceof AwsServiceException aws && aws.awsErrorDetails() != null
                && "AccessDeniedException".equals(aws.awsErrorDetails().errorCode());
    }

    static String sortable(final Instant instant) {
        return SORTABLE.format(instant);
    }

    /**
     * The ONE builder of a stored row. A put replaces the whole item, so each one must carry the index
     * attributes again, and must leave {@code due} OUT of a finished job: that absence is what takes it out of
     * the ticker's query.
     */
    private Map<String, AttributeValue> itemFor(final Job job) {
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(JOB_ID, str(job.getJobId()));
        item.put(VersionedWrites.VERSION, AttributeValue.builder().n(Long.toString(job.getVersion())).build());
        item.put(OWNER, str(job.getOwner()));
        item.put(RUN_AT, str(sortable(job.getRunAt())));
        if (job.getStatus().isClaimable() && job.getDueAt() != null) {
            item.put(DUE, str(DUE_FLAG));
            item.put(DUE_AT, str(sortable(job.getDueAt())));
        }
        if (job.getExpires() != null) {
            item.put(EXPIRES, AttributeValue.builder().n(Long.toString(job.getExpires())).build());
        }
        item.put(CONTENT, str(json(job)));
        return item;
    }

    private String json(final Job job) {
        try {
            return mapper.writeValueAsString(job);
        } catch (final JsonProcessingException ex) {
            // A job is strings, instants and a string map: this cannot happen, and a checked exception on every
            // scheduler call for it would be noise.
            throw new UncheckedIOException(ex);
        }
    }

    private AttributeValue str(final String value) {
        return persistence.toStrAttr(value);
    }
}
