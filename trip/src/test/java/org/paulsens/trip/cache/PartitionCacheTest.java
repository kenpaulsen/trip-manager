package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

public class PartitionCacheTest {
    @Test
    public void missLoadsSyncThenHitServesCache() {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final PartitionCache<String, String> cache = partition(clock);
        final Supplier<List<String>> loader = CountingLoaders.supplier(loads, () -> List.of("a-db", "b-db"));

        assertEquals(cache.getAll("p1", loader), List.of("a-db", "b-db"));
        assertEquals(loads.get(), 1);
        assertEquals(cache.getAll("p1", loader), List.of("a-db", "b-db"));
        assertEquals(loads.get(), 1);
        assertEquals(cache.getOne("p1", "z", loader), Optional.empty());
        assertEquals(loads.get(), 1);
    }

    @Test
    public void writeThroughVisibleWithoutReload() {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final PartitionCache<String, String> cache = partition(clock);
        final Supplier<List<String>> loader = CountingLoaders.supplier(loads, () -> List.of("a-db"));

        cache.getAll("p1", loader);
        assertTrue(cache.put("p1", "c-written"));
        assertEquals(cache.getAll("p1", loader), List.of("a-db", "c-written"));
        assertEquals(loads.get(), 1);
    }

    @Test
    public void softStaleReturnsImmediatelyAndReloadsOnceInBackground() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch secondLoad = new CountDownLatch(1);
        final PartitionCache<String, String> cache = partition(clock);
        final Supplier<List<String>> loader = () -> v1ThenSignalled(loads, secondLoad);

        assertEquals(cache.getAll("p1", loader), List.of("v1"));
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        assertEquals(cache.getAll("p1", loader), List.of("v1"));
        assertTrue(secondLoad.await(3, TimeUnit.SECONDS), "background revalidate should run");

        // Rewind the clock before polling. The loop below reads with the SAME call that triggers a background
        // revalidate when an entry is stale, so with the clock left 2 minutes ahead the test races itself: if
        // the reload has not landed by the first poll, that poll sees a stale entry and fires ANOTHER load,
        // and the "exactly 2 loads" assertion fails. It only showed up under a loaded machine, which is the
        // worst way to find out. Reads are fresh now, so polling observes the reload instead of provoking one.
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());

        List<String> latest = List.of("v1");
        for (int i = 0; i < 100; i++) {
            latest = cache.getAll("p1", loader);
            if (latest.equals(List.of("v2"))) {
                break;
            }
            Thread.sleep(20);
        }
        assertEquals(latest, List.of("v2"));
        assertEquals(loads.get(), 2);
    }

    @Test
    public void concurrentSoftStaleTriggersSingleLoad() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredLoad = new CountDownLatch(1);
        final CountDownLatch releaseLoad = new CountDownLatch(1);
        final PartitionCache<String, String> cache = partition(clock);
        final Supplier<List<String>> loader = () -> firstThenHeld(loads, enteredLoad, releaseLoad, "v1", "v2");

        cache.getAll("p1", loader);
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        final int threads = 8;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            new Thread(() -> loadOnStart(start, cache, loader, done)).start();
        }
        start.countDown();
        assertTrue(done.await(3, TimeUnit.SECONDS));
        assertTrue(enteredLoad.await(3, TimeUnit.SECONDS));
        releaseLoad.countDown();
        Thread.sleep(100);
        assertEquals(loads.get(), 2);
    }

    @Test
    public void writeThroughDoesNotResetSoftAge() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch secondLoad = new CountDownLatch(1);
        final PartitionCache<String, String> cache = partition(clock);
        final Supplier<List<String>> loader = () -> v1SignallingReloads(loads, secondLoad);

        cache.getAll("p1", loader);
        clock.addAndGet(Duration.ofSeconds(30).toMillis());
        cache.put("p1", "v1b"); // must NOT freshen LOADED_AT
        clock.addAndGet(Duration.ofSeconds(40).toMillis()); // 70s from load > 1 min softTtl

        cache.getAll("p1", loader);
        assertTrue(secondLoad.await(3, TimeUnit.SECONDS), "soft revalidate should still run after write-through");
        assertTrue(loads.get() >= 2);
    }

    @Test
    public void revalidateRemovesDeletedRowStillEqualToSnapshot() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final AtomicReference<List<String>> db = new AtomicReference<>(List.of("a-db", "b-db"));
        final AtomicInteger loads = new AtomicInteger();
        final PartitionCache<String, String> cache = partition(clock);
        final Supplier<List<String>> loader = CountingLoaders.supplier(loads, db::get);

        assertEquals(cache.getAll("p1", loader), List.of("a-db", "b-db"));
        db.set(List.of("a-db")); // out-of-band delete of b
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        cache.getAll("p1", loader); // schedules refresh
        List<String> latest = List.of("a-db", "b-db");
        for (int i = 0; i < 100; i++) {
            latest = cache.getAll("p1", loader);
            if (latest.equals(List.of("a-db"))) {
                break;
            }
            Thread.sleep(20);
        }
        assertEquals(latest, List.of("a-db"));
        assertEquals(cache.getOne("p1", "b", loader), Optional.empty());
        assertTrue(loads.get() >= 2);
    }

    @Test
    public void revalidateKeepsWriteThroughAbsentFromStaleLoader() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredSecondLoad = new CountDownLatch(1);
        final CountDownLatch releaseSecondLoad = new CountDownLatch(1);
        final AtomicInteger loads = new AtomicInteger();
        final PartitionCache<String, String> cache = partition(clock);
        // Stale loader: does not include concurrent write-through "c-written"
        final Supplier<List<String>> loader = () -> firstThenHeld(loads, enteredSecondLoad, releaseSecondLoad,
                "a-db", "a-db");

        cache.getAll("p1", loader);
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        cache.getAll("p1", loader); // start background refresh
        assertTrue(enteredSecondLoad.await(3, TimeUnit.SECONDS));
        assertTrue(cache.put("p1", "c-written"));
        releaseSecondLoad.countDown();
        Thread.sleep(150);

        assertTrue(cache.getAll("p1", loader).contains("c-written"),
                "write-through during refresh must not be reconcile-deleted");
        assertEquals(cache.getOne("p1", "c", loader), Optional.of("c-written"));
    }

    /**
     * The audit's case: a save's own Cached.NO read is the stale hit that starts the reload, and the reload's
     * eventually consistent query reads the row BEFORE the save commits. The unconditional overlay then put the
     * pre-save value back over the save's write-through (and a removal came back the same way).
     */
    @Test
    public void revalidateKeepsAWriteThatLandedOnAnExistingRowDuringTheReload() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredSecondLoad = new CountDownLatch(1);
        final CountDownLatch releaseSecondLoad = new CountDownLatch(1);
        final AtomicInteger loads = new AtomicInteger();
        final PartitionCache<String, String> cache = partition(clock);
        final Supplier<List<String>> loader =
                () -> tableBeforeTheWrites(loads, enteredSecondLoad, releaseSecondLoad);

        cache.getAll("p1", loader);
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        cache.getAll("p1", loader); // start background refresh
        assertTrue(enteredSecondLoad.await(3, TimeUnit.SECONDS));
        assertTrue(cache.put("p1", "a-edited"));
        assertTrue(cache.remove("p1", "b"));
        releaseSecondLoad.countDown();
        // The reload stamps a fresh LOADED_AT when it lands; rewind so the polls below are not stale reads.
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        for (int i = 0; i < 100 && loads.get() < 2; i++) {
            Thread.sleep(20);
        }
        Thread.sleep(150);

        assertEquals(cache.getOne("p1", "a", loader), Optional.of("a-edited"), "the edit survives the reload");
        assertEquals(cache.getOne("p1", "b", loader), Optional.empty(), "the removal survives the reload");
        assertEquals(cache.getOne("p1", "c", loader), Optional.of("c-db"), "an untouched row is still refreshed");
    }

    /**
     * A key that goes away while the reload reads (a failed write-through's recover, an invalidate, the admin
     * Clear caches) leaves every field missing. The per-field compare read that as "each row was removed during
     * the load", put none of them back and still marked the partition loaded: an authoritative empty list until
     * the soft TTL. A dropped key is a cold load.
     */
    @Test
    public void aKeyDroppedDuringTheReloadIsLoadedInFull() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredSecondLoad = new CountDownLatch(1);
        final CountDownLatch releaseSecondLoad = new CountDownLatch(1);
        final AtomicInteger loads = new AtomicInteger();
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PartitionCache<String, String> cache = partition(clock, client);
        final Supplier<List<String>> loader =
                () -> tableBeforeTheWrites(loads, enteredSecondLoad, releaseSecondLoad);

        cache.getAll("p1", loader);
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        cache.getAll("p1", loader); // start background refresh
        assertTrue(enteredSecondLoad.await(3, TimeUnit.SECONDS));
        assertTrue(cache.invalidate("p1"));
        releaseSecondLoad.countDown();
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitLoaded(client, "t:p1");

        assertEquals(cache.getAll("p1", loader), List.of("a-db", "b-db", "c-db"), "every loader row is cached");
        assertEquals(loads.get(), 2, "and the list came from the cache the reload filled");
    }

    /** The other half of a cold load: what was written through AFTER the drop is newer than the loader's read. */
    @Test
    public void aWriteThatLandsAfterTheDropSurvivesTheReload() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredSecondLoad = new CountDownLatch(1);
        final CountDownLatch releaseSecondLoad = new CountDownLatch(1);
        final AtomicInteger loads = new AtomicInteger();
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PartitionCache<String, String> cache = partition(clock, client);
        final Supplier<List<String>> loader =
                () -> tableBeforeTheWrites(loads, enteredSecondLoad, releaseSecondLoad);

        cache.getAll("p1", loader);
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        cache.getAll("p1", loader); // start background refresh
        assertTrue(enteredSecondLoad.await(3, TimeUnit.SECONDS));
        assertTrue(client.removeKey("t:p1"));
        assertTrue(cache.put("p1", "c-written"));
        releaseSecondLoad.countDown();
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitLoaded(client, "t:p1");

        assertEquals(cache.getAll("p1", loader), List.of("a-db", "b-db", "c-written"));
        assertEquals(loads.get(), 2);
    }

    /**
     * A COLD load (no sentinel) over a row that was only written through: the drop of the whole key during the
     * load must not read as "that row was removed", or the partition is marked loaded without it.
     */
    @Test
    public void aKeyDroppedDuringAColdLoadIsLoadedInFull() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredLoad = new CountDownLatch(1);
        final CountDownLatch releaseLoad = new CountDownLatch(1);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PartitionCache<String, String> cache = partition(clock, client);
        assertTrue(cache.put("p1", "a-written")); // write-through into a hash nobody has loaded
        final Supplier<List<String>> loader = () -> blockedTable(enteredLoad, releaseLoad);

        final Thread reader = Thread.ofVirtual().start(() -> cache.getAll("p1", loader));
        assertTrue(enteredLoad.await(3, TimeUnit.SECONDS));
        assertTrue(client.removeKey("t:p1")); // a failed write-through's recover, an invalidate, Clear caches
        releaseLoad.countDown();
        reader.join(TimeUnit.SECONDS.toMillis(3));

        assertEquals(cache.getAll("p1", ArrayList::new), List.of("a-db", "b-db", "c-db"),
                "every loader row is cached, the written-through one included");
    }

    /** A drop, then ANOTHER cold load's mark: the first load's own mark is gone, so it is still a drop. */
    @Test
    public void aDropFollowedByAnotherLoadsMarkIsStillADrop() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredLoad = new CountDownLatch(1);
        final CountDownLatch releaseLoad = new CountDownLatch(1);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PartitionCache<String, String> cache = partition(clock, client);
        assertTrue(cache.put("p1", "a-written"));
        final Supplier<List<String>> loader = () -> blockedTable(enteredLoad, releaseLoad);

        final Thread reader = Thread.ofVirtual().start(() -> cache.getAll("p1", loader));
        assertTrue(enteredLoad.await(3, TimeUnit.SECONDS));
        assertTrue(client.removeKey("t:p1"));
        assertTrue(client.putHashFields("t:p1", Map.of(PartitionCache.LOAD_MARK_PREFIX + "second-load", "1")));
        releaseLoad.countDown();
        reader.join(TimeUnit.SECONDS.toMillis(3));

        assertEquals(cache.getAll("p1", ArrayList::new), List.of("a-db", "b-db", "c-db"),
                "every loader row is cached: the drop was seen despite the other load's mark");
    }

    /**
     * Two overlapping cold loads and a removal between them: a REAL second cold load starts after the removal and
     * finishes while the first is still reading. That is not a drop, so the first load still trusts its snapshot
     * and does not put back the row removed while it loaded. One shared mark compared by value read the second
     * load's overwrite as a drop, merged onto an empty baseline, and brought the removed row back.
     */
    @Test
    public void aSecondColdLoadDoesNotBringBackARowRemovedDuringTheFirst() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final CountDownLatch enteredLoad = new CountDownLatch(1);
        final CountDownLatch releaseLoad = new CountDownLatch(1);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PartitionCache<String, String> cache = partition(clock, client);
        assertTrue(cache.put("p1", "a-written"));
        assertTrue(cache.put("p1", "c-written"));
        final Supplier<List<String>> loader = () -> blockedTable(enteredLoad, releaseLoad);
        final AtomicReference<List<String>> secondLoad = new AtomicReference<>();

        final Thread first = Thread.ofVirtual().start(() -> cache.getAll("p1", loader));
        assertTrue(enteredLoad.await(3, TimeUnit.SECONDS));
        assertTrue(cache.remove("p1", "c"));       // deleted while the (stale) first load still returns it
        final Thread second = Thread.ofVirtual()
                .start(() -> secondLoad.set(cache.getAll("p1", () -> List.of("a-db", "b-db"))));
        assertTrue(second.join(Duration.ofSeconds(3)), "the second load finishes while the first is blocked");
        assertEquals(secondLoad.get(), List.of("a-db", "b-db"));
        releaseLoad.countDown();
        assertTrue(first.join(Duration.ofSeconds(3)));

        assertEquals(cache.getAll("p1", ArrayList::new), List.of("a-db", "b-db"),
                "the removed row stays removed");
        assertEquals(markFields(client, "t:p1"), 1L, "the second load relied on the first one's mark");
    }

    /** A cold load that throws leaves its mark behind; the next cold load relies on it rather than adding one. */
    @Test
    public void failedColdLoadsLeaveOneMarkBetweenThem() {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PartitionCache<String, String> cache = partition(clock, client);
        assertTrue(cache.put("p1", "a-written"));
        for (int i = 0; i < 3; i++) {
            assertThrows(IllegalStateException.class, () -> cache.getAll("p1", PartitionCacheTest::outage));
        }

        assertEquals(markFields(client, "t:p1"), 1L);
        assertEquals(cache.getAll("p1", () -> List.of("a-db")), List.of("a-db"), "and the next load succeeds");
    }

    private static List<String> outage() {
        throw new IllegalStateException("DynamoDB is down");
    }

    private static long markFields(final CacheClient client, final String key) {
        return client.getHash(key).keySet().stream()
                .filter(field -> field.startsWith(PartitionCache.LOAD_MARK_PREFIX)).count();
    }

    /**
     * The drop lands BETWEEN the cold load's first look and its mark: the mark write then recreates the key holding
     * only the mark. The snapshot is read after the mark, so it already shows the drop, and every loader row is
     * cached rather than skipped as "removed during the load".
     */
    @Test
    public void aKeyDroppedJustBeforeTheMarkIsLoadedInFull() {
        final AtomicLong clock = new AtomicLong(1_000_000L);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final CacheClient dropsBeforeTheMark = Mockito.mock(CacheClient.class, AdditionalAnswers.delegatesTo(client));
        Mockito.doAnswer(call -> dropThenWrite(client, call)).when(dropsBeforeTheMark).putHashFields(
                ArgumentMatchers.eq("t:p1"), ArgumentMatchers.argThat(PartitionCacheTest::isTheMarkWrite));
        final PartitionCache<String, String> cache = partition(clock, dropsBeforeTheMark);
        assertTrue(cache.put("p1", "a-written")); // a written-through row in a hash nobody has loaded

        cache.getAll("p1", () -> List.of("a-db", "b-db", "c-db"));

        assertEquals(cache.getAll("p1", ArrayList::new), List.of("a-db", "b-db", "c-db"),
                "every loader row is cached, the one dropped before the mark included");
    }

    private static boolean isTheMarkWrite(final Map<String, String> fields) {
        return fields != null
                && fields.keySet().stream().anyMatch(field -> field.startsWith(PartitionCache.LOAD_MARK_PREFIX));
    }

    /** The drop a failed write-through's recover makes, just before the mark write goes through. */
    private static boolean dropThenWrite(final InMemoryCacheClient real, final InvocationOnMock call) {
        real.removeKey("t:p1");
        return real.putHashFields(call.getArgument(0), call.getArgument(1));
    }

    private static List<String> blockedTable(final CountDownLatch entered, final CountDownLatch release) {
        entered.countDown();
        awaitRelease(release);
        return List.of("a-db", "b-db", "c-db");
    }

    /**
     * What the table held when a reload read it, before the test's writes. The SECOND load (the background
     * reload) waits between its read and its return, which is where a test acts "during the reload".
     */
    private static List<String> tableBeforeTheWrites(final AtomicInteger loads, final CountDownLatch entered,
            final CountDownLatch release) {
        if (loads.incrementAndGet() == 2) {
            entered.countDown();
            awaitRelease(release);
        }
        return List.of("a-db", "b-db", "c-db");
    }

    private static void awaitRelease(final CountDownLatch release) {
        try {
            assertTrue(release.await(3, TimeUnit.SECONDS));
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** Waits for a reload to land: the sentinel is the last thing it leaves missing after a drop. */
    private static void awaitLoaded(final CacheClient client, final String key) throws InterruptedException {
        for (int i = 0; i < 250 && !client.getHash(key).containsKey(CacheKeys.LOADED_SENTINEL); i++) {
            Thread.sleep(20);
        }
        assertTrue(client.getHash(key).containsKey(CacheKeys.LOADED_SENTINEL), "the reload never landed");
    }

    /**
     * With {@code singleFlight} (the media albums, 2026-12-17), the reads that find one partition cold share ONE load
     * of it, and each answers from the partition that load left loaded.
     */
    @Test
    public void concurrentColdReadsOfOnePartitionShareOneLoad() throws InterruptedException {
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();
        final PartitionCache<String, String> cache = singleFlight(new InMemoryCacheClient());
        final Supplier<List<String>> loader =
                CountingLoaders.supplier(loads, readers.held(() -> List.of("a-db", "b-db")));

        final List<List<String>> answers = readers.burst(8, () -> cache.getAll("p1", loader));

        assertEquals(loads.get(), 1, "one load, however many readers found the partition cold");
        answers.forEach(answer -> assertEquals(answer, List.of("a-db", "b-db")));
        assertEquals(cache.coldLoadsHeld(), 0, "a single-flight is dropped once nobody holds or waits for it");
    }

    /** With the cache off nothing is ever loaded, so the waiters take the one load's rows instead. */
    @Test
    public void withTheCacheOffTheWaitersShareTheLoadsRows() throws InterruptedException {
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();
        final PartitionCache<String, String> cache = singleFlight(new NoopCacheClient());
        final Supplier<List<String>> loader = CountingLoaders.supplier(loads, readers.held(() -> List.of("a-db")));

        final List<List<String>> answers = readers.burst(6, () -> cache.getAll("p1", loader));

        assertEquals(loads.get(), 1);
        answers.forEach(answer -> assertEquals(answer, List.of("a-db")));
    }

    /**
     * A write to the partition while its load is held: the load no longer stands for the partition, so the waiters
     * (the cache off, so nothing is left loaded) do not reuse it; the next one loads again, and the rest share that.
     */
    @Test
    public void aWriteDuringTheHeldLoadIsNotHiddenByReusingIt() throws InterruptedException {
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();
        final PartitionCache<String, String> cache = singleFlight(new NoopCacheClient());
        final Supplier<List<String>> loader = CountingLoaders.supplier(loads, readers.held(() -> List.of("a-db")));

        readers.burst(4, () -> cache.getAll("p1", loader), () -> cache.put("p1", "c-written"));

        assertEquals(loads.get(), 2, "the load the write overlapped is not reused; the one after it is");
        assertTrue(cache.remove("p1", "c"));
        assertTrue(cache.invalidate("p1"));
    }

    /**
     * One single-flight per partition: readers of two cold partitions at once each wait for their OWN load. With one
     * shared (or striped) single-flight, a reader of p2 would wait on p1's load and, the cache being off, answer p1's
     * rows as p2's: one trip's album as another's.
     */
    @Test
    public void readersOfTwoColdPartitionsAtOnceEachGetTheirOwnRows() throws InterruptedException {
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();
        final PartitionCache<String, String> cache = singleFlight(new NoopCacheClient());
        final Supplier<List<String>> p1 = CountingLoaders.supplier(loads, readers.held(() -> List.of("a-one")));
        final Supplier<List<String>> p2 = CountingLoaders.supplier(loads, readers.held(() -> List.of("b-two")));
        final AtomicInteger turn = new AtomicInteger();

        final List<Map.Entry<String, List<String>>> answers = readers.burst(8,
                () -> readAlternately(cache, turn.getAndIncrement(), p1, p2));

        assertEquals(loads.get(), 2, "one load per partition");
        assertEquals(answers.size(), 8);
        answers.forEach(answer -> assertEquals(answer.getValue(),
                "p1".equals(answer.getKey()) ? List.of("a-one") : List.of("b-two"), answer.getKey()));
        assertEquals(cache.coldLoadsHeld(), 0);
    }

    private static Map.Entry<String, List<String>> readAlternately(final PartitionCache<String, String> cache,
            final int turn, final Supplier<List<String>> p1, final Supplier<List<String>> p2) {
        final String partition = (turn % 2 == 0) ? "p1" : "p2";
        return Map.entry(partition, cache.getAll(partition, "p1".equals(partition) ? p1 : p2));
    }

    /**
     * With {@code emptyGcTtl}, a partition a load found empty (a "not found") expires on that shorter TTL, so names
     * nobody has rows under do not hold keys for the whole GC TTL; a load with rows, and a write-through into the
     * empty partition, get the full one.
     */
    @Test
    public void anEmptyLoadedPartitionExpiresOnTheShortTtl() {
        final CacheClient client =
                Mockito.mock(CacheClient.class, AdditionalAnswers.delegatesTo(new InMemoryCacheClient()));
        final PartitionCache<String, String> cache = PartitionCache.<String, String>builder()
                .cache(client).keyPrefix("e:").idGetter(v -> v.substring(0, 1)).idFormatter(k -> k)
                .serializer(v -> v).deserializer(v -> v).order(Comparator.naturalOrder())
                .gcTtl(Duration.ofDays(7)).emptyGcTtl(Duration.ofHours(1)).build();

        assertEquals(cache.getAll("none", List::of), List.of());
        Mockito.verify(client).expire("e:none", Duration.ofHours(1));
        assertEquals(cache.getAll("some", () -> List.of("a-row")), List.of("a-row"));
        Mockito.verify(client).expire("e:some", Duration.ofDays(7));
        assertTrue(cache.put("none", "b-written"));
        Mockito.verify(client).expire("e:none", Duration.ofDays(7));
    }

    /** The ids a partition holds, loaded or not, without its meta fields and without loading anything. */
    @Test
    public void cachedIdsAreTheRowsHeldNow() {
        final AtomicInteger loads = new AtomicInteger();
        final PartitionCache<String, String> cache = singleFlight(new InMemoryCacheClient());

        assertEquals(cache.cachedIds("p1"), Set.of());
        cache.put("p1", "c-written");
        assertEquals(cache.cachedIds("p1"), Set.of("c"), "a written-through row of a partition never loaded");
        cache.getAll("p1", CountingLoaders.supplier(loads, () -> List.of("a-db")));
        assertEquals(cache.cachedIds("p1"), Set.of("a", "c"), "no sentinel, no loaded-at, no load mark");
    }

    private static PartitionCache<String, String> singleFlight(final CacheClient client) {
        return PartitionCache.<String, String>builder()
                .cache(client)
                .keyPrefix("sf:")
                .singleFlight(true)
                .idGetter(v -> v.substring(0, 1))
                .idFormatter(k -> k)
                .serializer(v -> v)
                .deserializer(v -> v)
                .order(Comparator.naturalOrder())
                .build();
    }

    private static PartitionCache<String, String> partition(final AtomicLong clock) {
        return partition(clock, new InMemoryCacheClient());
    }

    private static PartitionCache<String, String> partition(final AtomicLong clock, final CacheClient client) {
        return PartitionCache.<String, String>builder()
                .cache(client)
                .keyPrefix("t:")
                .softTtl(Duration.ofMinutes(1))
                .idGetter(v -> v.substring(0, 1))
                .idFormatter(k -> k)
                .serializer(v -> v)
                .deserializer(v -> v)
                .order(Comparator.naturalOrder())
                .clock(clock::get)
                .ttlJitter(() -> 0.5) // pins the effective soft TTL to exactly softTtl (no test flake)
                .build();
    }

    /** The first load answers v1; every later one signals {@code reloaded} and answers v2. */
    private static List<String> v1ThenSignalled(final AtomicInteger loads, final CountDownLatch reloaded) {
        if (loads.incrementAndGet() == 1) {
            return List.of("v1");
        }
        reloaded.countDown();
        return List.of("v2");
    }

    /** Always v1; the second and later loads signal {@code reloaded}. */
    private static List<String> v1SignallingReloads(final AtomicInteger loads, final CountDownLatch reloaded) {
        if (loads.incrementAndGet() >= 2) {
            reloaded.countDown();
        }
        return List.of("v1");
    }

    /**
     * The first load answers {@code first} at once; a later one signals {@code entered}, then waits for
     * {@code release} before answering {@code later}, so the test controls when a background reload lands.
     */
    private static List<String> firstThenHeld(final AtomicInteger loads, final CountDownLatch entered,
            final CountDownLatch release, final String first, final String later) {
        if (loads.incrementAndGet() == 1) {
            return List.of(first);
        }
        entered.countDown();
        try {
            assertTrue(release.await(3, TimeUnit.SECONDS));
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return List.of(later);
    }

    private static void loadOnStart(final CountDownLatch start, final PartitionCache<String, String> cache,
            final Supplier<List<String>> loader, final CountDownLatch done) {
        try {
            start.await();
            cache.getAll("p1", loader);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            done.countDown();
        }
    }
}
