package org.paulsens.trip.cache;

import com.github.fppt.jedismock.RedisServer;
import com.github.fppt.jedismock.operations.server.MockExecutor;
import com.github.fppt.jedismock.server.Response;
import com.github.fppt.jedismock.server.ServiceOptions;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * {@link ValkeyCacheClient} when the server MISBEHAVES, via jedis-mock's command interceptor.
 *
 * <p>Every case here pins the same contract from a different angle: a cache error must degrade (read = miss,
 * write = false, feature = off) and never propagate to a caller. These are the paths the 2026-07-26 Valkey
 * outage went through -- the app survived precisely because errors mapped to fallbacks.
 */
public class ValkeyCacheClientFaultTest {

    /** Flipped per-test to make the named command fail while everything else proceeds normally. */
    private static final AtomicBoolean FAIL_EXPIRE = new AtomicBoolean();
    private static final AtomicBoolean FAIL_SCAN = new AtomicBoolean();
    private static final AtomicBoolean FAIL_GET = new AtomicBoolean();
    /** Parks GETs of {@code bg-victim:*} keys so the bulkhead test can occupy one connection. */
    private static final AtomicBoolean PARK_VICTIM_GET = new AtomicBoolean();
    private static final long VICTIM_PARK_MILLIS = 1_500;

    private RedisServer server;
    private ValkeyCacheClient client;

    @BeforeClass
    public void start() throws Exception {
        server = RedisServer.newRedisServer()
                .setOptions(ServiceOptions.withInterceptor(ValkeyCacheClientFaultTest::intercept))
                .start();
        System.setProperty("trip.valkey.uri", "redis://" + server.getHost() + ":" + server.getBindPort());
        client = new ValkeyCacheClient(CacheConfig.resolve());
    }

    private static com.github.fppt.jedismock.datastructures.Slice intercept(
            final com.github.fppt.jedismock.storage.OperationExecutorState state, final String name,
            final List<com.github.fppt.jedismock.datastructures.Slice> params) {
        // NOTE: PING cannot be failed here -- Lettuce's own connection handshake pings, so an
        // erroring PING prevents connect() entirely and the startup log-only path stays untestable.
        if (FAIL_EXPIRE.get() && "expire".equalsIgnoreCase(name)) {
            return Response.error("ERR expire disabled by test");
        }
        if (FAIL_SCAN.get() && "scan".equalsIgnoreCase(name)) {
            return Response.error("ERR scan disabled by test");
        }
        if (FAIL_GET.get() && "get".equalsIgnoreCase(name)) {
            return Response.error("ERR get disabled by test");
        }
        if (PARK_VICTIM_GET.get() && "get".equalsIgnoreCase(name) && isVictimKey(params)) {
            sleepQuietly(VICTIM_PARK_MILLIS);
        }
        return MockExecutor.proceed(state, name, params);
    }

    @AfterClass(alwaysRun = true)
    public void stop() throws Exception {
        System.clearProperty("trip.valkey.uri");
        FAIL_EXPIRE.set(false);
        FAIL_SCAN.set(false);
        FAIL_GET.set(false);
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    /**
     * The bulkhead: a background command parked server-side must not delay a foreground command, because
     * the two lanes ride separate connections (jedis-mock serializes per connection, so sharing one would
     * make the foreground read wait out the park). This is the 2026-08-18 starvation, miniaturized.
     */
    @Test
    public void aParkedBackgroundCommandDoesNotDelayForegroundReads() throws Exception {
        client.putValue("bg-victim:1", "v", null);
        client.putValue("fault-fast", "v", null);
        PARK_VICTIM_GET.set(true);
        try {
            final java.util.concurrent.CountDownLatch bgStarted = new java.util.concurrent.CountDownLatch(1);
            final Thread bg = org.paulsens.trip.util.TripThreads.start(() -> readVictim(bgStarted));
            Assert.assertTrue(bgStarted.await(2, TimeUnit.SECONDS));
            Thread.sleep(100); // let the background GET reach the server and park there

            final long start = System.nanoTime();
            Assert.assertEquals(client.getValue("fault-fast").orElse(null), "v");
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            Assert.assertTrue(elapsedMs < 1_000,
                    "foreground read took " + elapsedMs + "ms behind a parked background command");
            bg.join(5_000);
        } finally {
            PARK_VICTIM_GET.set(false);
        }
    }

    private void readVictim(final java.util.concurrent.CountDownLatch started) {
        started.countDown();
        client.getValue("bg-victim:1");
    }

    private static boolean isVictimKey(final List<com.github.fppt.jedismock.datastructures.Slice> params) {
        return !params.isEmpty() && new String(params.get(0).data()).startsWith("bg-victim");
    }

    private static void sleepQuietly(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** An erroring read is a MISS, never an exception -- the caller falls back to DynamoDB. */
    @Test
    public void anErroringReadDegradesToAMiss() {
        client.putValue("guarded", "v", null);
        FAIL_GET.set(true);
        try {
            Assert.assertTrue(client.getValue("guarded").isEmpty());
        } finally {
            FAIL_GET.set(false);
        }
        Assert.assertEquals(client.getValue("guarded").orElse(null), "v", "recovery is immediate");
    }

    /**
     * The counter TTL is fire-and-forget: when EXPIRE fails the increment itself must still answer -- a missing
     * TTL costs memory hygiene, not correctness, and must never fail the rate-limit check that asked.
     */
    @Test
    public void aFailedCounterTtlDoesNotFailTheIncrement() {
        FAIL_EXPIRE.set(true);
        try {
            Assert.assertEquals(client.increment("fault-counter", 5, Duration.ofSeconds(30)).orElse(-1L),
                    5L);
        } finally {
            FAIL_EXPIRE.set(false);
        }
    }

    @Test
    public void aFailedScanMakesClearNamespaceReportFalse() {
        FAIL_SCAN.set(true);
        try {
            Assert.assertFalse(client.clearNamespace("fault-ns:"));
        } finally {
            FAIL_SCAN.set(false);
        }
    }

    /** After close, a subscribe attempt degrades to a no-op handle -- long-polls ride their timeout instead. */
    @Test
    public void subscribeOnAClosedClientDegradesToANoop() throws Exception {
        final RedisServer own = RedisServer.newRedisServer().start();
        System.setProperty("trip.valkey.uri", "redis://" + own.getHost() + ":" + own.getBindPort());
        final ValkeyCacheClient closed = new ValkeyCacheClient(CacheConfig.resolve());
        System.setProperty("trip.valkey.uri", "redis://" + server.getHost() + ":" + server.getBindPort());
        closed.close();
        own.stop();

        try (AutoCloseable handle = closed.subscribe(List.of("chan"), (c, p) -> { })) {
            Assert.assertNotNull(handle, "a cache problem degrades the feature, never fails the caller");
        }
    }

    // --- input-shape short-circuits (no server round trip at all) ---

    @Test
    public void emptyCollectionsShortCircuitToSuccess() {
        Assert.assertTrue(client.addSortedSetEntries("z", List.of()));
        Assert.assertTrue(client.removeSortedSetEntries("z", List.of()));
        Assert.assertTrue(client.addScoredEntries("z", java.util.Map.of()));
        Assert.assertTrue(client.trimSortedSet("z", 0));
    }

    @Test
    public void subscribeWithNothingToSubscribeToIsANoop() throws Exception {
        try (AutoCloseable none = client.subscribe(List.of(), (c, p) -> { })) {
            Assert.assertNotNull(none);
        }
        try (AutoCloseable nullChannels = client.subscribe(null, (c, p) -> { })) {
            Assert.assertNotNull(nullChannels);
        }
        try (AutoCloseable nullConsumer = client.subscribe(Set.of("chan"), null)) {
            Assert.assertNotNull(nullConsumer);
        }
    }

    @Test
    public void aNullLockTtlStillAcquiresWithTheDefaultExpiry() {
        Assert.assertTrue(client.tryAcquireLock("fault-lock", null));
        Assert.assertFalse(client.tryAcquireLock("fault-lock", Duration.ofSeconds(5)));
    }

    @Test
    public void aZeroTtlWriteUsesPlainSet() {
        Assert.assertTrue(client.putValue("zero-ttl", "v", Duration.ZERO));
        Assert.assertEquals(client.getValue("zero-ttl").orElse(null), "v");
    }
}
