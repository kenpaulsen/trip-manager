package org.paulsens.trip.chat;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.NoopCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatSettings;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobHandler;
import org.paulsens.trip.schedule.JobHandlers;
import org.paulsens.trip.schedule.JobStatus;
import org.paulsens.trip.schedule.TestTicker;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The digest's multi-instance coordination.
 *
 * <p>Every ECS task schedules the digest independently, so the interesting behavior is not "does it send" but "do N
 * tasks send it exactly once". These tests drive {@code attemptOnce} directly rather than through the scheduler's
 * clock, so the protocol is asserted without waiting on real time.
 *
 * <p>This was {@code ChatDigestSchedulerTest}, kept test for test when the digest became a job of the generic
 * scheduler. The protocol tests are unchanged; what used to be the class's own timer loop (retry, give up, never
 * throw) is now driven through the real ticker ({@link TestTicker}), and the timer thread and start/stop tests
 * moved to {@code JobTickerTest} with the code.
 */
public class ChatDigestRunTest {

    private static final String RUN = "2026-07-30";
    /** 8 AM Pacific on the run's day: the digest's default hour and zone. */
    private static final Instant RUN_TIME = Instant.parse("2026-07-30T15:00:00Z");
    private static final ZoneId PACIFIC = ZoneId.of("America/Los_Angeles");

    private InMemoryCacheClient cache;
    private RecordingSender sender;
    private ConfigCommands enabled;

    @BeforeMethod
    public void setUp() {
        cache = new InMemoryCacheClient();
        sender = new RecordingSender();
        enabled = new AlwaysEnabledConfig();
    }

    /**
     * A finished run must arm the next one.
     *
     * <p>The scheduler only ever queued a retry, never a following day, so once a run reported "finished" the
     * executor had nothing left to do and the JVM never sent another digest. Worst in the shipped-dark state:
     * disabled reports finished immediately, so the first firing retired the scheduler and later enabling the
     * config did nothing until a restart. Asserted through {@code nextRun}, which is what a finished run
     * consults -- a positive, under-24h delay is the evidence that tomorrow is reachable at all. (That a
     * finished occurrence IS re-armed, however it ended, is the scheduler's own promise: {@code JobTickerTest}.)
     */
    @Test
    public void aFinishedRunArmsTheFollowingDay() {
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);
        final Instant justAfterTodaysRun = RUN_TIME.plusSeconds(30);

        final Duration next = Duration.between(justAfterTodaysRun, scheduler.nextRun(justAfterTodaysRun));

        Assert.assertTrue(next.toMillis() > 0, "the next run must be in the future, not zero or negative");
        Assert.assertTrue(next.compareTo(Duration.ofHours(24)) <= 0, "and no more than a day out: " + next);
    }

    /**
     * Two tasks dispatching at once must not both mail the same person.
     *
     * <p>The run lock has a TTL, so a dispatch that outlives it lets a second task in while the first is still
     * working. Each reads the progress hash once, as a snapshot, and a snapshot cannot contain a claim made after
     * it was taken -- so the claim has to be an atomic set-if-absent, not a look-then-write. Simulated here by
     * letting both instances run with the run lock already expired.
     */
    @Test
    public void aPersonIsClaimedAtomicallySoAConcurrentDispatchCannotDoubleSend() {
        sender.candidates.add(candidate("p1"));
        final ChatDigestRun first = ChatDigestRun.forTest(cache, enabled, sender);
        final ChatDigestRun second = ChatDigestRun.forTest(cache, enabled, sender);

        Assert.assertTrue(first.attemptOnce(RUN));
        // Clear the completion flag and the run lock, leaving only the per-person claim: this is the state a
        // second task walks into when the run lock lapses mid-run.
        cache.removeKey(CacheKeys.chatDigestCompleteKey(RUN));
        cache.releaseLock(CacheKeys.chatDigestLockKey(RUN));

        second.attemptOnce(RUN);
        Assert.assertEquals(sender.sent.size(), 1, "p1 must be mailed once, not twice: " + sender.sent);
    }

    @Test
    public void oneInstanceSendsAndTheOthersStandDown() {
        final ChatDigestRun first = ChatDigestRun.forTest(cache, enabled, sender);
        final ChatDigestRun second = ChatDigestRun.forTest(cache, enabled, sender);
        sender.candidates.add(candidate("p1"));
        sender.candidates.add(candidate("p2"));

        Assert.assertTrue(first.attemptOnce(RUN), "the lock winner finishes the run");
        // The second instance sees the completion flag and is done -- it must NOT send again.
        Assert.assertTrue(second.attemptOnce(RUN));
        Assert.assertEquals(sender.sent.size(), 2, "each person gets exactly one digest: " + sender.sent);
    }

    @Test
    public void aSecondInstanceWithoutTheLockRetriesRatherThanSending() {
        // Take the lock behind the scheduler's back, as a peer mid-run would hold it.
        cache.tryAcquireLock(CacheKeys.chatDigestLockKey(RUN), Duration.ofMinutes(10));
        sender.candidates.add(candidate("p1"));

        final ChatDigestRun loser = ChatDigestRun.forTest(cache, enabled, sender);
        Assert.assertFalse(loser.attemptOnce(RUN), "no lock means retry, not send");
        Assert.assertTrue(sender.sent.isEmpty());
    }

    @Test
    public void progressIsRecordedBeforeSendingSoAResumeDoesNotDuplicate() {
        sender.candidates.add(candidate("p1"));
        sender.candidates.add(candidate("p2"));
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);
        scheduler.attemptOnce(RUN);

        final Map<String, String> progress = cache.getHash(CacheKeys.chatDigestProgressKey(RUN));
        Assert.assertEquals(progress.size(), 2, "every person dealt with is recorded");

        // Now simulate a fresh run id being resumed: clear the completion flag but keep the progress. Nobody should
        // be mailed twice.
        cache.removeKey(CacheKeys.chatDigestCompleteKey(RUN));
        cache.releaseLock(CacheKeys.chatDigestLockKey(RUN));
        sender.sent.clear();
        ChatDigestRun.forTest(cache, enabled, sender).attemptOnce(RUN);
        Assert.assertTrue(sender.sent.isEmpty(), "a resumed run must skip everyone already recorded");
    }

    @Test
    public void aFailedSendIsRolledBackSoItIsRetriedNotSkipped() {
        sender.candidates.add(candidate("good"));
        sender.candidates.add(candidate("bad"));
        sender.failFor.add("bad");

        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);
        Assert.assertFalse(scheduler.attemptOnce(RUN),
                "a run with a failure is not complete, so it must ask to be retried");

        final Map<String, String> progress = cache.getHash(CacheKeys.chatDigestProgressKey(RUN));
        Assert.assertEquals(progress.size(), 1, "only the successful person stays recorded: " + progress);
        Assert.assertFalse(cache.getValue(CacheKeys.chatDigestCompleteKey(RUN)).isPresent(),
                "the completion flag must NOT be written while anyone still needs mail");

        // The retry must pick up exactly the failure -- not re-send to the person who already got theirs.
        sender.failFor.clear();
        sender.sent.clear();
        cache.releaseLock(CacheKeys.chatDigestLockKey(RUN));
        Assert.assertTrue(scheduler.attemptOnce(RUN));
        Assert.assertEquals(sender.sent, List.of("bad"), "retry sends only what failed: " + sender.sent);
    }

    @Test
    public void aRunGivesUpAfterTwoHoursEvenWithNoCompletionFlag() {
        // Otherwise a permanently failing run retries until the process dies -- a slow leak that outlives its cause.
        cache.tryAcquireLock(CacheKeys.chatDigestLockKey(RUN), Duration.ofHours(9));
        sender.candidates.add(candidate("p1"));
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);
        final JobHandler isolated = TestTicker.isolated(scheduler);
        final Job job = TestTicker.schedule(isolated.type(), RUN_TIME, scheduler.startWithin());
        final AtomicReference<Instant> clock = new AtomicReference<>(RUN_TIME);
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(isolated), clock::get);

        int ticks = 0;
        while (TestTicker.stored(job.getJobId()).getStatus() == JobStatus.PENDING) {
            Assert.assertTrue(ticks++ < 40, "past the window it must stop attempting");
            ticker.tick();
            clock.set(clock.get().plus(Duration.ofMinutes(8)));
        }

        final Job stopped = TestTicker.stored(job.getJobId());
        Assert.assertEquals(stopped.getStatus(), JobStatus.FAILED);
        Assert.assertTrue(stopped.getAttempts() > 2, "it kept asking for the lock while its two hours lasted");
        Assert.assertTrue(sender.sent.isEmpty());
        Assert.assertEquals(scheduler.startWithin(), Duration.ofHours(2));
    }

    /**
     * A run late in the evening that is retried after midnight must stay the SAME run. Every key of the protocol
     * hangs off the run id, so a retry under the next day's id would find no progress and no completion flag, and
     * mail everybody a second time.
     */
    @Test
    public void aRetryAcrossMidnightIsStillTheSameRunAndSendsOnce() {
        final Instant lateEvening = Instant.parse("2026-07-31T06:55:00Z"); // 11:55 PM Pacific on July 30
        sender.candidates.add(candidate("good"));
        sender.candidates.add(candidate("bad"));
        sender.failFor.add("bad");
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);
        final JobHandler isolated = TestTicker.isolated(scheduler);
        final Job job = TestTicker.schedule(isolated.type(), lateEvening, scheduler.startWithin());
        final AtomicReference<Instant> clock = new AtomicReference<>(lateEvening);
        final TestTicker ticker = TestTicker.inline(new JobHandlers().register(isolated), clock::get);

        ticker.tick();
        Assert.assertEquals(sender.sent, List.of("good"));
        Assert.assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.PENDING, "one failed: retry");

        sender.failFor.clear();
        clock.set(lateEvening.plus(Duration.ofMinutes(10))); // 12:05 AM on July 31
        ticker.tick();

        Assert.assertEquals(sender.sent, List.of("good", "bad"), "the retry mails only who was missed");
        Assert.assertEquals(TestTicker.stored(job.getJobId()).getStatus(), JobStatus.DONE);
        Assert.assertTrue(cache.getValue(CacheKeys.chatDigestCompleteKey(RUN)).isPresent(), "July 30's run");
        Assert.assertFalse(cache.getValue(CacheKeys.chatDigestCompleteKey("2026-07-31")).isPresent());
        Assert.assertEquals(scheduler.runIdOf(TestTicker.stored(job.getJobId())), RUN);
    }

    @Test
    public void nothingIsSentWhileDisabled() {
        // Ships dark: enabling is a config-table change, not a deploy.
        sender.candidates.add(candidate("p1"));
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, new ConfigCommands(), sender);
        Assert.assertTrue(scheduler.attemptOnce(RUN));
        Assert.assertTrue(sender.sent.isEmpty());
    }

    @Test
    public void withNoUsableCacheNothingIsSentAtAll() {
        // The trap this guards. NoopCacheClient GRANTS every lock and remembers nothing, so without an explicit
        // capability check every task would believe it held the lock, the progress hash would never persist, and the
        // completion flag could never be read -- N tasks would mail everybody, on every retry. Sending nothing is
        // the correct direction to fail for a daily summary.
        sender.candidates.add(candidate("p1"));
        final ChatDigestRun scheduler =
                ChatDigestRun.forTest(new NoopCacheClient(), enabled, sender);
        Assert.assertTrue(scheduler.attemptOnce(RUN),
                "it stops rather than retrying: a missing cache will not fix itself on a 5-minute timer");
        Assert.assertTrue(sender.sent.isEmpty(), "nothing may be sent without coordination");
    }

    @Test
    public void theNextRunIsAlwaysInTheFuture() {
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);
        // Exactly on the hour: must wait until tomorrow rather than fire now and again a millisecond later.
        final Instant onTheHour = ZonedDateTime.of(2026, 7, 30, 8, 0, 0, 0, PACIFIC).toInstant();
        final Duration wait = Duration.between(onTheHour, scheduler.nextRun(onTheHour));
        Assert.assertTrue(wait.toMinutes() > 0, "must be strictly positive, was " + wait);
        Assert.assertEquals(wait.toHours(), 24);

        final Instant midnight = ZonedDateTime.of(2026, 7, 30, 0, 0, 0, 0, PACIFIC).toInstant();
        Assert.assertEquals(Duration.between(midnight, scheduler.nextRun(midnight)).toHours(), 8);
        Assert.assertEquals(scheduler.type(), "chat.digest", "stored in the job row: never renamed");
    }

    // --- helpers ---

    private ChatDigestSender.Candidate candidate(final String personId) {
        final ChatChannel channel = new ChatChannel(
                ChatChannel.Id.forTrip("t1"), "t1", ChatChannel.Kind.TRIP, "Test", null, null,
                ChatSettings.defaults(), Instant.parse("2026-01-01T00:00:00Z"), "admin", null, null);
        return new ChatDigestSender.Candidate(channel, null, Person.Id.from(personId), null, null);
    }

    /** Records what it was asked to send, and can be told to fail for particular people. */
    private static final class RecordingSender extends ChatDigestSender {
        private final List<ChatDigestSender.Candidate> candidates = new ArrayList<>();
        private final List<String> sent = new CopyOnWriteArrayList<>();
        private final List<String> failFor = new CopyOnWriteArrayList<>();

        @Override
        public List<Candidate> candidates(final Instant now) {
            return List.copyOf(candidates);
        }

        @Override
        public boolean send(final Candidate candidate) {
            final String person = candidate.personId().getValue();
            if (failFor.contains(person)) {
                return false;
            }
            sent.add(person);
            return true;
        }
    }

    /** Digests enabled, everything else defaulted. */
    private static final class AlwaysEnabledConfig extends ConfigCommands {
        @Override
        public boolean getBoolean(final String name, final boolean defaultValue) {
            return "chat.digest.enabled".equals(name) || defaultValue;
        }
    }

    // --- through the scheduler's own loop (run / retry / zone) ---

    /** One occurrence of {@code scheduler} alone, on a ticker whose clock stands at the run time. */
    private static Job tickOnce(final ChatDigestRun scheduler) {
        final JobHandler isolated = TestTicker.isolated(scheduler);
        final Job job = TestTicker.schedule(isolated.type(), RUN_TIME, scheduler.startWithin());
        TestTicker.inline(new JobHandlers().register(isolated), () -> RUN_TIME).tick();
        return TestTicker.stored(job.getJobId());
    }

    /** A finished attempt is a finished job, and the run it sent was the scheduled day's. */
    @Test
    public void aSuccessfulAttemptSendsAndArmsTheNextRun() {
        sender.candidates.add(candidate("p1"));
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);

        final Job done = tickOnce(scheduler);

        Assert.assertEquals(sender.sent, List.of("p1"));
        Assert.assertEquals(done.getStatus(), JobStatus.DONE);
        Assert.assertTrue(cache.getValue(CacheKeys.chatDigestCompleteKey(RUN)).isPresent());
    }

    @Test
    public void anAttemptWithoutTheLockReschedulesInsteadOfSending() {
        cache.tryAcquireLock(CacheKeys.chatDigestLockKey(RUN), Duration.ofMinutes(10));
        sender.candidates.add(candidate("p1"));
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, enabled, sender);

        final Job waiting = tickOnce(scheduler);

        Assert.assertTrue(sender.sent.isEmpty(), "no lock means a retry was queued, not a send");
        Assert.assertEquals(waiting.getStatus(), JobStatus.PENDING);
        Assert.assertTrue(waiting.getDueAt().isAfter(RUN_TIME), "and the retry is later, not at once");
    }

    /**
     * A throwing handler must not be the end of the digest: the scheduler answers for it as "try again", and
     * nothing is sent meanwhile.
     */
    @Test
    public void anAttemptSurvivesAThrowingConfig() {
        final ConfigCommands broken = new ConfigCommands() {
            @Override
            public boolean getBoolean(final String name, final boolean defaultValue) {
                throw new IllegalStateException("config table is down");
            }
        };

        final Job waiting = tickOnce(ChatDigestRun.forTest(cache, broken, sender));

        Assert.assertTrue(sender.sent.isEmpty());
        Assert.assertEquals(waiting.getStatus(), JobStatus.PENDING);
        Assert.assertTrue(waiting.getLastError().contains("config table is down"), waiting.getLastError());
    }

    /** A typo'd zone setting falls back to UTC rather than killing the scheduling of every later run. */
    @Test
    public void aBadZoneSettingFallsBackToUtc() {
        final ConfigCommands badZone = new ConfigCommands() {
            @Override
            public String getString(final String name, final String defaultValue) {
                return "chat.digest.zone".equals(name) ? "Not/AZone" : defaultValue;
            }
        };
        final ChatDigestRun scheduler = ChatDigestRun.forTest(cache, badZone, sender);

        // 8 PM Pacific on July 30 is already July 31 in UTC: the run id shows which zone was used.
        final Instant evening = Instant.parse("2026-07-31T03:00:00Z");
        Assert.assertEquals(scheduler.runIdOf(TestTicker.occurrence(scheduler.type(), evening, Duration.ofHours(2))),
                "2026-07-31");
        Assert.assertEquals(scheduler.nextRun(evening), Instant.parse("2026-07-31T08:00:00Z"), "08:00 UTC");
        // Disabled config: the attempt reports finished without sending.
        Assert.assertEquals(tickOnce(scheduler).getStatus(), JobStatus.DONE);
        Assert.assertTrue(sender.sent.isEmpty());
    }

    /** The web.xml listener is just the start/stop bridge; neither direction may abort the container. */
    @Test
    public void theLifecycleListenerStartsAndStopsWithoutTouchingTheEvent() {
        final ChatLifecycleListener listener = new ChatLifecycleListener();
        try {
            listener.contextInitialized(null);
        } finally {
            listener.contextDestroyed(null);
        }
    }
}
