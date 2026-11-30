package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class PointCacheTest {
    @Test
    public void missLoadsAndHitServes() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final PointCache<String> cache = point(clock);
        final Function<String, String> loader = CountingLoaders.function(loads, id -> "val-" + id);

        assertEquals(cache.get("e1", loader), Optional.of("val-e1"));
        assertEquals(loads.get(), 1);
        assertEquals(cache.get("e1", loader), Optional.of("val-e1"));
        Thread.sleep(50);
        assertEquals(loads.get(), 1);
    }

    @Test
    public void softStaleHitReturnsImmediatelyAndReloadsInBackground() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch secondLoad = new CountDownLatch(1);
        final PointCache<String> cache = point(clock);
        final Function<String, String> loader = id -> v1ThenSignalled(loads, secondLoad, "v2");

        assertEquals(cache.get("e1", loader), Optional.of("v1"));
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        assertEquals(cache.get("e1", loader), Optional.of("v1"));
        assertTrue(secondLoad.await(3, TimeUnit.SECONDS));
        Thread.sleep(100);
        assertEquals(cache.get("e1", loader), Optional.of("v2"));
        Thread.sleep(50);
        assertEquals(loads.get(), 2);
    }

    @Test
    public void backgroundRevalidateRemovesDeletedEntity() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch secondLoad = new CountDownLatch(1);
        final PointCache<String> cache = point(clock);
        final Function<String, String> loader = id -> v1ThenSignalled(loads, secondLoad, null);

        assertEquals(cache.get("e1", loader), Optional.of("v1"));
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        assertEquals(cache.get("e1", loader), Optional.of("v1"));
        assertTrue(secondLoad.await(3, TimeUnit.SECONDS));
        Thread.sleep(100);
        // Miss path reloads again after remove
        assertEquals(cache.get("e1", loader), Optional.empty());
        assertTrue(loads.get() >= 3);
    }

    /**
     * The 2026-08-04 incident regression test: when the cache is too unhealthy to accept a SET, the old
     * code UNLINKed the (healthy, merely stale) entry -- during a brown-out that evicted good data and
     * turned a slow cache into a DynamoDB miss-stampede. A failed put must leave the entry alone.
     */
    @Test
    public void aFailedPutMustNotEvictTheExistingEntry() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final FailingPutClient client = new FailingPutClient();
        final PointCache<String> cache = point(clock, client);
        final CountDownLatch refreshTried = new CountDownLatch(1);
        final Function<String, String> loader = id -> signalled(refreshTried, "fresh");

        assertEquals(cache.get("e1", id -> "v1"), Optional.of("v1"));
        client.failPuts = true;
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        assertEquals(cache.get("e1", loader), Optional.of("v1"));
        assertTrue(refreshTried.await(3, TimeUnit.SECONDS), "the background refresh must have run");
        Thread.sleep(100);
        assertEquals(client.dataKeyRemovals.get(), 0,
                "a failed refresh put must never remove the entry it could not replace");
        assertEquals(cache.get("e1", loader), Optional.of("v1"),
                "the stale-but-present entry must still serve");
    }

    /** With every refresh permit taken, a soft-stale read serves the hit and schedules NOTHING. */
    @Test
    public void atTheGlobalRefreshCapAStaleReadSkipsTheRefresh() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final PointCache<String> cache = point(clock);
        final Function<String, String> loader = CountingLoaders.function(loads, id -> "v" + loads.get());

        assertEquals(cache.get("e1", loader), Optional.of("v1"));
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        final int drained = drainAllPermits();
        try {
            assertEquals(cache.get("e1", loader), Optional.of("v1"));
            Thread.sleep(150);
            assertEquals(loads.get(), 1, "no refresh may run while the cap is exhausted");
        } finally {
            releasePermits(drained);
        }
        // With permits back, the next stale read refreshes normally.
        assertEquals(cache.get("e1", loader), Optional.of("v1"));
        awaitLoads(loads, 2);
    }

    /**
     * The 2026-08-18 incident regression test: a FRESH hit must cost exactly one cache read and spawn
     * nothing. The old design probed a sibling {@code :at} key from a spawned thread on EVERY hit, ahead
     * of every gate, so probe volume scaled with hit rate and overran the shared connection's queue.
     */
    @Test
    public void aFreshHitIssuesExactlyOneCacheReadAndSpawnsNothing() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountingCacheClient client = new CountingCacheClient();
        final PointCache<String> cache = point(clock, client);

        assertEquals(cache.get("e1", countingLoader(loads)), Optional.of("v1"));
        client.reads.set(0);
        client.readLog.clear();

        assertEquals(cache.get("e1", countingLoader(loads)), Optional.of("v1"));
        Thread.sleep(100);
        assertEquals(client.reads.get(), 1, "a fresh hit is exactly one GET; saw: " + client.readLog);
        assertEquals(loads.get(), 1, "a fresh hit must not schedule any background work");
    }

    /** Pre-envelope entries serve as-is, count as stale-once, and heal to the enveloped format. */
    @Test
    public void aLegacyPlainValueServesOnceStaleAndIsRewrittenEnveloped() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PointCache<String> cache = point(clock, client);
        client.putValue("te:e1", "legacy", Duration.ofMinutes(5));

        assertEquals(cache.get("e1", countingLoader(loads)), Optional.of("legacy"),
                "a pre-envelope value must still serve");
        awaitLoads(loads, 1);
        assertTrue(awaitEnveloped(client, "te:e1").matches("\\d+\\|v1"),
                "the background refresh must rewrite the entry enveloped");
        assertEquals(cache.get("e1", countingLoader(loads)), Optional.of("v1"));
        Thread.sleep(100);
        assertEquals(loads.get(), 1, "an enveloped fresh entry must not refresh again");
    }

    @Test
    public void putWritesASingleEnvelopedKeyAndNoSibling() {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PointCache<String> cache = point(clock, client);

        assertTrue(cache.put("e1", "v1"));
        assertEquals(client.getValue("te:e1"), Optional.of("1000000|v1"));
        assertEquals(client.getValue("te:e1:at"), Optional.empty(), "no :at sibling may be written");
    }

    /** Jitter bounds: 0.0 makes the effective TTL 0.9x (stale sooner), 1.0 makes it 1.1x (stale later). */
    @Test
    public void ttlJitterWidensAndNarrowsTheStalenessLine() throws Exception {
        final AtomicInteger earlyLoads = new AtomicInteger();
        final AtomicInteger lateLoads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final PointCache<String> early = pointWithJitter(clock, 0.0, "early:");
        final PointCache<String> late = pointWithJitter(clock, 1.0, "late:");

        assertEquals(early.get("e1", countingLoader(earlyLoads)), Optional.of("v1"));
        assertEquals(late.get("e1", countingLoader(lateLoads)), Optional.of("v1"));
        clock.addAndGet(Duration.ofSeconds(57).toMillis()); // 0.95x of the 60s softTtl

        assertEquals(early.get("e1", countingLoader(earlyLoads)), Optional.of("v1"));
        assertEquals(late.get("e1", countingLoader(lateLoads)), Optional.of("v1"));
        awaitLoads(earlyLoads, 2); // 57s >= 54s effective: stale, refresh runs
        Thread.sleep(100);
        assertEquals(lateLoads.get(), 1, "57s < 66s effective TTL: still fresh, no refresh");
    }

    private static Function<String, String> countingLoader(final AtomicInteger loads) {
        return id -> countLoad(loads);
    }

    private static String countLoad(final AtomicInteger loads) {
        loads.incrementAndGet();
        return "v1";
    }

    private static void awaitLoads(final AtomicInteger loads, final int expected) throws InterruptedException {
        for (int i = 0; i < 40 && loads.get() < expected; i++) {
            Thread.sleep(50);
        }
        assertEquals(loads.get(), expected);
    }

    private static String awaitEnveloped(final CacheClient client, final String key) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            final String raw = client.getValue(key).orElse("");
            if (raw.matches("\\d+\\|.*")) {
                return raw;
            }
            Thread.sleep(50);
        }
        return client.getValue(key).orElse("");
    }

    private static int drainAllPermits() {
        int drained = 0;
        while (RefreshPermits.tryAcquire()) {
            drained++;
        }
        return drained;
    }

    private static void releasePermits(final int count) {
        for (int i = 0; i < count; i++) {
            RefreshPermits.release();
        }
    }

    /**
     * A write that lands while the background reload is reading must not be overwritten by it: the reload's
     * read is older than the write. Likewise a removal must not be undone.
     */
    @Test
    public void aBackgroundReloadNeverOverwritesAWriteThatLandedWhileItLoaded() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch entered = new CountDownLatch(2);
        final CountDownLatch release = new CountDownLatch(1);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PointCache<String> cache = point(clock, client);
        final Function<String, String> loader = id -> storedBeforeTheWrites(loads, entered, release);

        assertEquals(cache.get("edited", loader), Optional.of("v1"));
        assertEquals(cache.get("removed", loader), Optional.of("v1"));
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        assertEquals(cache.get("edited", loader), Optional.of("v1"));   // stale hit: schedules the reload
        assertEquals(cache.get("removed", loader), Optional.of("v1"));
        assertTrue(entered.await(3, TimeUnit.SECONDS), "both reloads are reading");
        cache.put("edited", "v2");
        cache.remove("removed");
        release.countDown();
        Thread.sleep(200);

        assertTrue(client.getValue("te:edited").orElseThrow().endsWith("|v2"), "the write survives the reload");
        assertTrue(client.getValue("te:removed").isEmpty(), "the removal survives the reload");
    }

    /**
     * What the store held when a load read it: before the test's writes. The first two loads are the warm-up;
     * every later one (a background reload) waits between its read and its return.
     */
    private static String storedBeforeTheWrites(final AtomicInteger loads, final CountDownLatch entered,
            final CountDownLatch release) {
        if (loads.incrementAndGet() <= 2) {
            return "v1";
        }
        entered.countDown();
        try {
            assertTrue(release.await(3, TimeUnit.SECONDS));
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return "v1";
    }

    private static PointCache<String> point(final AtomicLong clock) {
        return point(clock, new InMemoryCacheClient());
    }

    private static PointCache<String> point(final AtomicLong clock, final CacheClient client) {
        return PointCache.<String>builder()
                .cache(client)
                .keyPrefix("te:")
                .softTtl(Duration.ofMinutes(1))
                .serializer(v -> v)
                .deserializer(v -> v)
                .clock(clock::get)
                .ttlJitter(() -> 0.5) // pins the effective soft TTL to exactly softTtl (no test flake)
                .build();
    }

    private static PointCache<String> pointWithJitter(
            final AtomicLong clock, final double jitter, final String prefix) {
        return PointCache.<String>builder()
                .cache(new InMemoryCacheClient())
                .keyPrefix(prefix)
                .softTtl(Duration.ofMinutes(1))
                .serializer(v -> v)
                .deserializer(v -> v)
                .clock(clock::get)
                .ttlJitter(() -> jitter)
                .build();
    }

    /** Delegates to the in-memory client but can refuse data-key SETs and counts data-key removals. */
    private static final class FailingPutClient extends ForwardingCacheClient {
        volatile boolean failPuts;
        final AtomicInteger dataKeyRemovals = new AtomicInteger();

        FailingPutClient() {
            super(new InMemoryCacheClient());
        }

        @Override
        public boolean putValue(final String key, final String value, final Duration ttl) {
            if (failPuts) {
                return false;
            }
            return super.putValue(key, value, ttl);
        }

        @Override
        public boolean removeKey(final String key) {
            if (!key.contains("refresh:")) {
                dataKeyRemovals.incrementAndGet();
            }
            return super.removeKey(key);
        }
    }

    /** The first load answers v1; every later one signals {@code reloaded} and answers {@code later}. */
    private static String v1ThenSignalled(final AtomicInteger loads, final CountDownLatch reloaded,
            final String later) {
        if (loads.incrementAndGet() == 1) {
            return "v1";
        }
        reloaded.countDown();
        return later;
    }

    private static String signalled(final CountDownLatch latch, final String answer) {
        latch.countDown();
        return answer;
    }
}
