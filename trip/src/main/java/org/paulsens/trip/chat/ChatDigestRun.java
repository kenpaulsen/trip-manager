package org.paulsens.trip.chat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheProbes;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.schedule.DailyTime;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobResult;
import org.paulsens.trip.schedule.RecurringJobHandler;

/**
 * Sends the daily digest: a recurring job of the generic scheduler ({@code docs/scheduler.md}), coordinated
 * through Valkey so that it is sent once.
 *
 * <p>The scheduler owns the timer, the retry and the give-up, and hands an attempt to one task at a time. But
 * its delivery is AT LEAST once (a runner can die mid-run and the job is started again; during a deploy a task
 * of the previous release may run the same day too), so the coordination below is still the whole guarantee:
 *
 * <ol>
 *   <li><b>A lock per run.</b> One task wins and sends; another asks to be tried again. Keyed by run rather
 *       than globally, so a lock left behind by a crash cannot block tomorrow's digest as well as today's.</li>
 *   <li><b>A progress hash, written before each send.</b> A person's id goes in <em>before</em> their mail is
 *       attempted and is removed only if the attempt fails. So a crash between the two leaves them marked and they
 *       are skipped: <b>missing one summary beats sending it twice.</b> A resuming task therefore continues where the
 *       dead one stopped instead of starting over.</li>
 *   <li><b>A completion flag.</b> Written when the run finishes. A later attempt stops when it sees it -- the
 *       alternative is a straggler concluding nothing ran and mailing everyone again.</li>
 *   <li><b>A hard stop.</b> {@link #startWithin}: two hours after its hour a run that is still not complete is
 *       given up, so a permanently failing run cannot retry until the end of time.</li>
 * </ol>
 *
 * <p>Everything here degrades to "no digest" rather than to duplicates. With the cache unavailable
 * {@code tryAcquireLock} returns false by contract, so no task believes it holds the lock and nothing is sent --
 * which is the correct direction to fail for a daily summary.
 */
@Slf4j
public final class ChatDigestRun implements RecurringJobHandler {
    /** Stored in the job row, so never renamed. */
    public static final String TYPE = "chat.digest";

    /** A run may start, or be retried, for this long after its hour, flag or no flag. */
    private static final Duration START_WITHIN = Duration.ofHours(2);
    /** Long enough for a full run, short enough that a crashed holder frees it within a retry cycle. */
    private static final Duration LOCK_TTL = Duration.ofMinutes(10);

    private static final DateTimeFormatter RUN_ID = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final CacheClient cacheClient;
    private final ConfigCommands config;
    private final ChatDigestSender sender;

    private ChatDigestRun(
            final CacheClient cacheClient, final ConfigCommands config, final ChatDigestSender sender) {
        this.cacheClient = cacheClient;
        this.config = config;
        this.sender = sender;
    }

    /** The handler the application registers. */
    public static ChatDigestRun create() {
        return new ChatDigestRun(DAO.getInstance().getCacheClient(), new ConfigCommands(), new ChatDigestSender());
    }

    /** Test seam: build one without the real cache, settings or sender. */
    static ChatDigestRun forTest(
            final CacheClient cacheClient, final ConfigCommands config, final ChatDigestSender sender) {
        return new ChatDigestRun(cacheClient, config, sender);
    }

    @Override
    public String type() {
        return TYPE;
    }

    /**
     * The next configured send time. Always strictly after {@code after}, so a run finishing exactly on the hour
     * waits until tomorrow rather than firing again a millisecond later.
     */
    @Override
    public Instant nextRun(final Instant after) {
        return DailyTime.nextAfter(after, zone(), config.getInt(KnownSettings.CHAT_DIGEST_HOUR, 0, 23));
    }

    @Override
    public Duration startWithin() {
        return START_WITHIN;
    }

    /** One attempt at the occurrence's run: done, or try again in a few minutes. */
    @Override
    public JobResult run(final Job job) {
        return attemptOnce(runIdOf(job)) ? JobResult.done()
                : JobResult.retry("Another task holds the run, or a send failed");
    }

    /**
     * The run an occurrence is: the day it was SCHEDULED on, never the day an attempt happens to start. Every
     * key of the protocol hangs off this id, so a retry that crossed midnight under a fresh id would find no
     * progress and no completion flag, and mail everyone again.
     */
    String runIdOf(final Job job) {
        return LocalDate.ofInstant(job.getRunAt(), zone()).format(RUN_ID);
    }

    /** @return true when this task is finished with the run -- sent it, saw it done, or cannot coordinate one. */
    boolean attemptOnce(final String runId) {
        if (!config.getBoolean(KnownSettings.CHAT_DIGEST_ENABLED)) {
            // Ships dark. Enabling is a config-table change, not a deploy.
            return true;
        }
        if (isComplete(runId)) {
            return true;
        }
        if (!coordinationAvailable(runId)) {
            // Refuse to send at all. Every safeguard here -- the lock, the progress hash, the completion flag --
            // lives in the cache, so without a working one there is nothing stopping each task from mailing
            // everybody, on every retry. NoopCacheClient in particular GRANTS every lock and remembers nothing, so
            // "no cache" would mean N duplicate digests rather than none.
            log.warn("Chat digest run {} skipped: no usable cache, so a send could not be coordinated", runId);
            return true;
        }
        if (!cacheClient.tryAcquireLock(CacheKeys.chatDigestLockKey(runId), LOCK_TTL)) {
            return false;
        }
        return dispatch(runId);
    }

    /**
     * Holds the lock and works through the candidates.
     *
     * @return true when the run completed and the flag was written
     */
    private boolean dispatch(final String runId) {
        final List<ChatDigestSender.Candidate> candidates = sender.candidates(Instant.now());
        final Map<String, String> alreadyDone = cacheClient
                .getHash(CacheKeys.chatDigestProgressKey(runId));
        int sent = 0;
        int failed = 0;
        for (final ChatDigestSender.Candidate candidate : candidates) {
            final int result = sendOne(runId, candidate, alreadyDone);
            sent += result > 0 ? 1 : 0;
            failed += result < 0 ? 1 : 0;
        }
        if (failed > 0) {
            // Leave the flag unwritten so a later attempt picks up exactly the ones that failed -- the progress hash
            // already excludes everyone who succeeded, so a retry is not a re-send.
            log.warn("Chat digest run {}: {} sent, {} failed; will retry", runId, sent, failed);
            releaseLock(runId);
            return false;
        }
        markComplete(runId);
        releaseLock(runId);
        log.info("Chat digest run {} complete: {} sent", runId, sent);
        return true;
    }

    /** @return 1 sent, 0 skipped, -1 failed */
    private int sendOne(
            final String runId,
            final ChatDigestSender.Candidate candidate,
            final Map<String, String> alreadyDone) {
        final String field = candidate.progressField();
        // Cheap pre-filter only. The snapshot was read once at the top of the dispatch and cannot see a claim made
        // after that, so it must never be the thing that decides.
        if (alreadyDone.containsKey(field)) {
            return 0;
        }
        // The real claim, and the only race-free one: SET-if-absent, so exactly one caller wins even when two
        // tasks dispatch at once -- which the run lock allows the moment its TTL lapses part-way through a long
        // run. Without this, both would consult their own stale snapshots and both would mail the same person.
        final String claimKey = CacheKeys.chatDigestClaimKey(runId, field);
        if (!cacheClient.tryAcquireLock(claimKey, CacheKeys.CHAT_DIGEST_RUN_TTL)) {
            return 0;
        }
        // Recorded BEFORE sending. The window between claim and send is the one place a crash loses a digest, and
        // that is the intended trade: an unrecorded send would be a duplicate on the next attempt.
        cacheClient.putHashField(CacheKeys.chatDigestProgressKey(runId), field,
                Long.toString(System.currentTimeMillis()));
        cacheClient.expire(CacheKeys.chatDigestProgressKey(runId), CacheKeys.CHAT_DIGEST_RUN_TTL);
        if (sender.send(candidate)) {
            return 1;
        }
        // Roll both back so a retry picks this person up again.
        cacheClient.removeHashField(CacheKeys.chatDigestProgressKey(runId), field);
        cacheClient.releaseLock(claimKey);
        return -1;
    }

    /**
     * Whether the cache can actually hold the state this protocol depends on.
     *
     * <p>Checked by writing a value and reading it back, because "a cache is configured" is not the same question.
     * A lock that is granted but not remembered is worse than no lock: it looks like exclusivity and provides none.
     */
    private boolean coordinationAvailable(final String runId) {
        return CacheProbes.remembers(cacheClient, CacheKeys.chatDigestLockKey(runId + ":probe"));
    }

    private boolean isComplete(final String runId) {
        return cacheClient.getValue(CacheKeys.chatDigestCompleteKey(runId)).isPresent();
    }

    private void markComplete(final String runId) {
        cacheClient.putValue(CacheKeys.chatDigestCompleteKey(runId), "1", CacheKeys.CHAT_DIGEST_RUN_TTL);
    }

    private void releaseLock(final String runId) {
        cacheClient.releaseLock(CacheKeys.chatDigestLockKey(runId));
    }

    private ZoneId zone() {
        try {
            return ZoneId.of(config.getString(KnownSettings.CHAT_DIGEST_ZONE));
        } catch (final RuntimeException ex) {
            log.warn("Bad chat.digest.zone; falling back to UTC", ex);
            return ZoneId.of("UTC");
        }
    }
}
