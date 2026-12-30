package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.paulsens.trip.util.TestWaits.awaitTrue;

/**
 * {@link PartitionScanCache}, the whole-table-scan template for data whose partition key is not the database
 * key.
 *
 * <p>The load-bearing behaviours: a cold cache answers from the loader snapshot (correct even when cache
 * writes are discarded), a present {@code loaded} marker makes a point-lookup miss an authoritative "not
 * found" (no database fallback), and a soft-stale marker triggers a background rescan without blocking the
 * read that noticed it.
 */
public class PartitionScanCacheTest {

    /** Values are {@code partition:field}; the serialized form is the value itself. */
    private static final String A1 = "pa:one";
    private static final String A2 = "pa:two";
    private static final String B1 = "pb:one";

    private InMemoryCacheClient cache;
    private AtomicInteger loads;
    private AtomicLong clock;
    private List<String> table;

    @BeforeMethod
    public void setUp() {
        cache = new InMemoryCacheClient();
        loads = new AtomicInteger();
        clock = new AtomicLong(1_000_000L);
        table = List.of(A1, A2, B1);
    }

    private PartitionScanCache<String> scanCache() {
        return scanCache(() -> table);
    }

    private PartitionScanCache<String> scanCache(final Supplier<List<String>> rows) {
        return PartitionScanCache.<String>builder()
                .cache(cache)
                .keyPrefix("scan-test:")
                .loadedKey("scan-test-loaded")
                .softTtl(Duration.ofMinutes(1))
                .clock(clock::get)
                .ttlJitter(() -> 0.5) // pins the effective soft TTL to exactly softTtl (no test flake)
                .loader(CountingLoaders.supplier(loads, rows))
                .partitioner(v -> v.substring(0, v.indexOf(':')))
                .fielder(v -> v.substring(v.indexOf(':') + 1))
                .serializer(v -> v)
                .deserializer(json -> "BAD".equals(json) ? null : json)
                .build();
    }

    @Test
    public void aColdCacheScansAndAnswersFromTheSnapshot() {
        final List<String> pa = scanCache().getPartition("pa");

        Assert.assertEquals(loads.get(), 1);
        Assert.assertEquals(Set.copyOf(pa), Set.of(A1, A2), "answered from the loader snapshot");
    }

    /**
     * Concurrent cold reads share one scan (2026-12-17): before, the loader ran BEFORE the lock, so every request
     * of a cold second scanned the table. Each reader that waited answers from the partition the scan wrote.
     */
    @Test
    public void concurrentColdReadsShareOneScan() throws InterruptedException {
        final ColdReaders readers = new ColdReaders();
        final PartitionScanCache<String> scan = scanCache(readers.held(() -> table));

        final List<List<String>> answers = readers.burst(8, () -> scan.getPartition("pa"));

        Assert.assertEquals(loads.get(), 1, "one scan, however many readers found the cache cold");
        Assert.assertEquals(answers.size(), 8);
        answers.forEach(answer -> Assert.assertEquals(Set.copyOf(answer), Set.of(A1, A2)));
    }

    /** With the cache off (it grants every lock and keeps nothing), the readers that waited share the one scan. */
    @Test
    public void concurrentColdReadsShareOneScanWithTheCacheOff() throws InterruptedException {
        final ColdReaders readers = new ColdReaders();
        final PartitionScanCache<String> scan = cacheOff(readers.held(() -> table));

        final List<List<String>> answers = readers.burst(6, () -> scan.getPartition("pa"));

        Assert.assertEquals(loads.get(), 1, "NoopCacheClient grants every cache lock; the JVM lock still holds");
        answers.forEach(answer -> Assert.assertEquals(Set.copyOf(answer), Set.of(A1, A2)));
    }

    /**
     * A point lookup while the shared load is held, with the cache off, back-fills its row without cancelling the
     * load: before, the back-fill counted as a table write, the load published nothing, and every waiter scanned again.
     */
    @Test
    public void aPointLookupDuringTheHeldLoadDoesNotCostTheWaitersTheirShare() throws InterruptedException {
        final ColdReaders readers = new ColdReaders();
        final PartitionScanCache<String> scan = cacheOff(readers.held(() -> table));
        final List<Optional<String>> lookedUp = new CopyOnWriteArrayList<>();

        final List<List<String>> answers = readers.burst(6, () -> scan.getPartition("pa"),
                () -> lookedUp.add(scan.getOne("pb", "one", () -> Optional.of(B1))));

        Assert.assertEquals(loads.get(), 1, "the back-fill is not a write: the waiters still share the one scan");
        Assert.assertEquals(lookedUp, List.of(Optional.of(B1)));
        answers.forEach(answer -> Assert.assertEquals(Set.copyOf(answer), Set.of(A1, A2)));
    }

    private PartitionScanCache<String> cacheOff(final Supplier<List<String>> rows) {
        return PartitionScanCache.<String>builder().cache(new NoopCacheClient())
                .keyPrefix("off:").loadedKey("off-loaded")
                .loader(CountingLoaders.supplier(loads, rows))
                .partitioner(v -> v.substring(0, v.indexOf(':'))).fielder(v -> v.substring(v.indexOf(':') + 1))
                .serializer(v -> v).deserializer(json -> json).build();
    }

    /**
     * What a caller that reads one partition per row of a long list asks after its first read: a cache that was
     * only cold has been loaded by it, one that is off scans again on every read, and with soft revalidate off
     * (local mode) the hashes are the store.
     */
    @Test
    public void partitionsAreServedFromTheCacheOnceLoadedAndNeverWithTheCacheOff() {
        final PartitionScanCache<String> scan = scanCache();
        Assert.assertFalse(scan.servesPartitions(), "cold: the next read scans");
        scan.getPartition("pa");
        Assert.assertTrue(scan.servesPartitions(), "that read loaded it");
        scan.getPartition("pb");
        Assert.assertEquals(loads.get(), 1);

        loads.set(0);
        final PartitionScanCache<String> off = cacheOff(() -> table);
        off.getPartition("pa");
        Assert.assertFalse(off.servesPartitions(), "nothing was kept: the next read scans again");
        off.getPartition("pb");
        Assert.assertEquals(loads.get(), 2, "a whole-table scan per partition read");

        final PartitionScanCache<String> local = PartitionScanCache.<String>builder().cache(cache)
                .keyPrefix("local-test:").loadedKey("local-test-loaded").softRevalidate(false)
                .loader(CountingLoaders.supplier(loads, () -> table))
                .partitioner(v -> v.substring(0, v.indexOf(':'))).fielder(v -> v.substring(v.indexOf(':') + 1))
                .serializer(v -> v).deserializer(json -> json).build();
        Assert.assertTrue(local.servesPartitions(), "with soft revalidate off the hashes are the store");
    }

    @Test
    public void aWarmCacheAnswersWithoutRescanning() {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        final int afterFirst = loads.get();

        Assert.assertEquals(Set.copyOf(scan.getPartition("pa")), Set.of(A1, A2));
        Assert.assertEquals(scan.getPartition("pb"), List.of(B1),
                "one scan populated every partition, not just the one asked for");
        Assert.assertEquals(loads.get(), afterFirst);
    }

    @Test
    public void aValueTheDeserializerRejectsIsSkippedNotReturnedAsNull() {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa"); // warm
        cache.putHashField("scan-test:pa", "junk", "BAD");

        Assert.assertEquals(Set.copyOf(scan.getPartition("pa")), Set.of(A1, A2),
                "an undeserializable row must vanish from the list, not appear as a null element");
    }

    // --- getOne ---

    @Test
    public void aPointLookupIsServedFromTheWarmPartitionHash() {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");

        final Optional<String> found = scan.getOne("pa", "one",
                () -> {
                    throw new AssertionError("a warm hit must not consult the point loader");
                });

        Assert.assertEquals(found, Optional.of(A1));
    }

    /** The marker makes a miss authoritative: the whole table is cached, so absent means absent. */
    @Test
    public void aMissWithTheMarkerPresentIsAuthoritativeNotFound() {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");

        final Optional<String> found = scan.getOne("pa", "no-such-field",
                () -> {
                    throw new AssertionError("marker present: the database must not be consulted");
                });

        Assert.assertEquals(found, Optional.empty());
    }

    @Test
    public void aColdMissFallsBackToThePointLoaderAndCachesTheResult() {
        final PartitionScanCache<String> scan = scanCache();

        final Optional<String> found = scan.getOne("pa", "one",
                () -> Optional.of(A1));

        Assert.assertEquals(found, Optional.of(A1));
        // The point result was cached: a repeat lookup is a hash hit, no loader involved.
        Assert.assertEquals(scan.getOne("pa", "one",
                () -> {
                    throw new AssertionError("cached by the first lookup");
                }), Optional.of(A1));
    }

    @Test
    public void aColdMissWhereTheDatabaseAlsoMissesStaysEmpty() {
        Assert.assertEquals(scanCache().getOne("pa", "one",
                () -> Optional.empty()), Optional.empty());
    }

    // --- write-through, invalidate ---

    @Test
    public void putWritesThroughToThePartitionHash() {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");

        Assert.assertTrue(scan.put("pa:three"));

        Assert.assertTrue(scan.getPartition("pa").contains("pa:three"));
    }

    @Test
    public void invalidateForcesTheNextReadToRescan() {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        final int afterFirst = loads.get();

        Assert.assertTrue(scan.invalidate());
        scan.getPartition("pa");

        Assert.assertTrue(loads.get() > afterFirst);
    }

    // --- soft-stale background rebuild ---

    @Test
    public void aSoftStaleMarkerTriggersABackgroundRescanWithoutBlockingTheRead() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        table = List.of(A1, A2, B1, "pa:new");
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        // The stale read answers from the (old) cache; the rescan happens behind it.
        Assert.assertEquals(Set.copyOf(scan.getPartition("pa")), Set.of(A1, A2));

        // Rewind before polling so the poll reads do not themselves look stale and race the assert.
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitTrue(() -> scan.getPartition("pa").contains("pa:new"),
                "the background rescan never landed");
    }

    /** A point-lookup hit on a stale cache schedules the same background rescan a partition read would. */
    @Test
    public void aSoftStaleMarkerTriggersARescanOnAGetOneHit() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        final int afterWarm = loads.get();
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        Assert.assertEquals(scan.getOne("pa", "one", Optional::empty), Optional.of(A1));

        awaitTrue(() -> loads.get() > afterWarm, "a stale getOne hit must trigger a background rescan");
    }

    @Test
    public void aFreshMarkerSchedulesNothingOnAGetOneHit() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        final int afterWarm = loads.get();

        Assert.assertEquals(scan.getOne("pa", "one", Optional::empty), Optional.of(A1));

        Thread.sleep(200);
        Assert.assertEquals(loads.get(), afterWarm, "a fresh getOne hit must not scan");
    }

    /** Without the loaded marker a hash holds only write-through entries; a hit must stay schedule-free. */
    @Test
    public void anUnloadedWriteThroughHitSchedulesNothing() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        Assert.assertTrue(scan.put(A1)); // write-through only: no scan ever ran, no marker exists

        Assert.assertEquals(scan.getOne("pa", "one", Optional::empty), Optional.of(A1));

        Thread.sleep(200);
        Assert.assertEquals(loads.get(), 0, "an unloaded hit must not trigger a scan");
    }

    /** A mangled marker reads as stale (rebuild) rather than as fresh (serve stale data forever). */
    @Test
    public void anUnparseableMarkerCountsAsStale() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        final int afterFirst = loads.get();
        cache.putValue("scan-test-loaded", "not-a-number", Duration.ofMinutes(5));

        scan.getPartition("pa");

        awaitTrue(() -> loads.get() > afterFirst, "a garbage marker must trigger a rescan");
    }

    /** Losing the refresh lock means another node is already scanning: serve the cache and do nothing. */
    @Test
    public void losingTheRefreshLockSkipsTheRebuildButStillAnswers() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        final int afterWarm = loads.get();
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        Assert.assertTrue(cache.tryAcquireLock(
                CacheKeys.refreshLockKey("scan-test-loaded"), Duration.ofMinutes(5)));

        Assert.assertEquals(Set.copyOf(scan.getPartition("pa")), Set.of(A1, A2));

        // The loader may be consulted at most once more (the schedule path); the populate must not run.
        Thread.sleep(200);
        Assert.assertEquals(loads.get(), afterWarm, "the lock loser must not scan");
    }

    /** On a cold build the lock loser still answers correctly -- from its own loader snapshot. */
    @Test
    public void aColdBuildLockLoserStillAnswersFromItsSnapshot() {
        Assert.assertTrue(cache.tryAcquireLock(
                CacheKeys.refreshLockKey("scan-test-loaded"), Duration.ofMinutes(5)));

        Assert.assertEquals(Set.copyOf(scanCache().getPartition("pa")), Set.of(A1, A2));

        Assert.assertTrue(cache.getValue("scan-test-loaded").isEmpty(),
                "the loser must not mark loaded: it did not populate");
    }

    /** A loader failure during the background rescan is logged and swallowed, never thrown at a reader. */
    @Test
    public void aFailingBackgroundRescanIsSwallowed() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        table = null; // makes the next loader call blow up inside populate
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        Assert.assertEquals(Set.copyOf(scan.getPartition("pa")), Set.of(A1, A2),
                "the read that noticed staleness must still answer");

        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        Thread.sleep(200);
        Assert.assertEquals(Set.copyOf(scan.getPartition("pa")), Set.of(A1, A2),
                "a failed rescan must leave the cached data untouched");
    }

    // --- a rebuild is a compare-and-set against a pre-scan snapshot (2026-11) ---

    /** Versioned rows, {@code partition:field=version}, so an edit of a row is a different value in the same field. */
    private PartitionScanCache<String> versioned(final java.util.function.Supplier<List<String>> loader) {
        return PartitionScanCache.<String>builder()
                .cache(cache)
                .keyPrefix("scan-test:")
                .loadedKey("scan-test-loaded")
                .softTtl(Duration.ofMinutes(1))
                .clock(clock::get)
                .ttlJitter(() -> 0.5)
                .loader(loader)
                .partitioner(v -> v.substring(0, v.indexOf(':')))
                .fielder(v -> v.substring(v.indexOf(':') + 1, v.indexOf('=')))
                .serializer(v -> v)
                .deserializer(json -> json)
                .build();
    }

    /**
     * The audit's privilege case: the revoke's own read starts the daily rebuild, the scan reads the row before
     * the revoke commits, and the rebuild then put the old holders back over the revoke's write-through, where
     * the next grant read them and wrote the revoked person into the table for good.
     */
    @Test
    public void aRescanNeverOverwritesOrRevivesWhatWasWrittenWhileItScanned() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final PartitionScanCache<String> scan = versioned(() -> tableBeforeTheWrites(2, entered, release));
        scan.getPartition("pa");
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        scan.getPartition("pa");                                   // stale: starts the background rescan
        Assert.assertTrue(entered.await(3, TimeUnit.SECONDS));
        scan.put("pa:edited=v2");
        scan.removeOne("pa", "removed");
        scan.put("pc:born=v1");                                    // a brand-new partition, by write-through
        release.countDown();
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitTrue(() -> loads.get() >= 2 && Long.parseLong(cache.getValue("scan-test-loaded").orElse("0"))
                >= clock.get(), "the rescan never finished");
        Thread.sleep(100);

        Assert.assertEquals(scan.getOne("pa", "edited", Optional::empty), Optional.of("pa:edited=v2"));
        Assert.assertEquals(scan.getOne("pa", "removed", Optional::empty), Optional.empty(),
                "a row removed during the scan is not put back");
        Assert.assertEquals(scan.getOne("pa", "quiet", Optional::empty), Optional.of("pa:quiet=v1"));
        Assert.assertEquals(scan.getPartition("pc"), List.of("pc:born=v1"),
                "a partition created during the scan is not emptied for being absent from it");
    }

    /**
     * A row deleted out of band (or one a racing rebuild had put back) used to live forever: every rebuild only
     * added fields and kept the hash alive. A rebuild now drops what the scan no longer returns.
     */
    @Test
    public void aRescanDropsRowsAndWholePartitionsTheTableNoLongerHas() throws Exception {
        final java.util.concurrent.atomic.AtomicReference<List<String>> db =
                new java.util.concurrent.atomic.AtomicReference<>(
                        List.of("pa:one=v1", "pa:two=v1", "pb:only=v1"));
        final PartitionScanCache<String> scan = versioned(() -> countedScan(db));
        Assert.assertEquals(scan.getPartition("pa").size(), 2);
        db.set(List.of("pa:one=v2"));                              // two deleted, pb emptied, one edited
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        scan.getPartition("pa");
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitTrue(() -> scan.getPartition("pa").equals(List.of("pa:one=v2")), "the deleted row was never dropped");
        awaitTrue(() -> scan.getPartition("pb").isEmpty(), "the emptied partition was never dropped");
        Assert.assertFalse(cache.getSetMembers("scan-test-loaded:parts").contains("scan-test:pb"),
                "and it leaves the registry");
        Assert.assertTrue(cache.getSetMembers("scan-test-loaded:parts").contains("scan-test:pa"));
    }

    /**
     * A partition cached before the registry existed (the first rebuild after this ships) has no snapshot to
     * compare against: it is overwritten outright, exactly as before, and registered for the next rebuild.
     */
    @Test
    public void aPartitionTheRegistryHasNotSeenIsOverwrittenOnceAndThenTracked() throws Exception {
        final java.util.concurrent.atomic.AtomicReference<List<String>> db =
                new java.util.concurrent.atomic.AtomicReference<>(List.of("pa:one=v1", "pa:gone=v1"));
        final PartitionScanCache<String> scan = versioned(() -> countedScan(db));
        scan.getPartition("pa");
        cache.removeKey("scan-test-loaded:parts");                 // as a cache filled by an older build looks
        db.set(List.of("pa:one=v2"));
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        scan.getPartition("pa");
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitTrue(() -> scan.getOne("pa", "one", Optional::empty).equals(Optional.of("pa:one=v2")),
                "an unregistered partition must still be refreshed");
        Assert.assertTrue(scan.getOne("pa", "gone", Optional::empty).isPresent(),
                "nothing is removed without a snapshot to prove it was not just written");
        awaitTrue(() -> cache.getSetMembers("scan-test-loaded:parts").contains("scan-test:pa"),
                "the rebuild registers it");

        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        scan.getPartition("pa");
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitTrue(() -> scan.getOne("pa", "gone", Optional::empty).isEmpty(), "the NEXT rebuild reconciles it");
    }

    /**
     * A cache dropped while the rebuild scans leaves every snapshotted field missing. The per-field compare read
     * that as "each row was removed during the scan", wrote none of them and still marked the cache loaded:
     * every privilege held by nobody for a day. A dropped cache is a cold load, whichever way it was dropped.
     */
    @Test(dataProvider = "drops")
    public void aCacheDroppedDuringARescanIsRepopulatedInFull(final String how, final Runnable drop)
            throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final PartitionScanCache<String> scan = versioned(() -> tableBeforeTheWrites(2, entered, release));
        scan.getPartition("pa");
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        scan.getPartition("pa");                                   // stale: starts the background rescan
        Assert.assertTrue(entered.await(3, TimeUnit.SECONDS));
        drop.run();
        Assert.assertTrue(cache.getHash("scan-test:pa").isEmpty(), how + " dropped the partition");
        release.countDown();
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitTrue(() -> cache.getValue("scan-test-loaded").isPresent(), "the rescan never finished");

        // Read from the cache client: a getPartition would rescan a cache left unmarked and hide the bug.
        Assert.assertEquals(cache.getHash("scan-test:pa"),
                Map.of("edited", "pa:edited=v1", "removed", "pa:removed=v1", "quiet", "pa:quiet=v1"),
                "every scanned row is cached after " + how);
        Assert.assertEquals(loads.get(), 2);
    }

    @DataProvider(name = "drops")
    public Object[][] drops() {
        final Runnable invalidate = () -> scanCache().invalidate();
        final Runnable clearCaches = () -> cache.clearNamespace("scan-test");
        return new Object[][] {{"invalidate()", invalidate}, {"Clear caches", clearCaches}};
    }

    /**
     * The same drop on a COLD build, with a write-through after it that registers the partition again: the
     * registry holding the partition proves nothing, only the epoch the snapshot was read under does. And the
     * row written after the drop is newer than the scan's copy of it.
     */
    @Test
    public void aColdBuildWhoseCacheWasDroppedKeepsWhatWasWrittenAfterTheDrop() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final PartitionScanCache<String> scan = versioned(() -> tableBeforeTheWrites(1, entered, release));
        scan.put("pa:quiet=v1");                                   // write-through only: no marker yet
        final Thread coldRead = Thread.ofVirtual().start(() -> scan.getPartition("pa"));
        Assert.assertTrue(entered.await(3, TimeUnit.SECONDS));
        scan.invalidate();
        scan.put("pa:edited=v2");
        release.countDown();
        coldRead.join(3000);

        Assert.assertEquals(cache.getHash("scan-test:pa"),
                Map.of("edited", "pa:edited=v2", "removed", "pa:removed=v1", "quiet", "pa:quiet=v1"));
        Assert.assertTrue(scan.isAuthoritative());
    }

    /** The epoch is not a partition: a rebuild neither reads it as one nor starts a second one. */
    @Test
    public void theRegistryEpochIsPlantedOnceAndIsNotAPartition() throws Exception {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        final Set<String> afterColdBuild = cache.getSetMembers("scan-test-loaded:parts");
        Assert.assertEquals(afterColdBuild.stream().filter(member -> member.startsWith("epoch#")).count(), 1L);
        final int afterWarm = loads.get();
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        scan.getPartition("pa");
        clock.addAndGet(-Duration.ofMinutes(2).toMillis());
        awaitTrue(() -> loads.get() > afterWarm, "the rescan never ran");
        Thread.sleep(100);

        Assert.assertEquals(cache.getSetMembers("scan-test-loaded:parts"), afterColdBuild,
                "the rescan reuses the epoch it found");
        Assert.assertEquals(Set.copyOf(scan.getPartition("pa")), Set.of(A1, A2));
    }

    /**
     * What the table held when a scan read it, before the test's writes. Scan number {@code parked} waits
     * between its read and its return, which is where a test acts "during the scan".
     */
    private List<String> tableBeforeTheWrites(final int parked, final CountDownLatch entered,
            final CountDownLatch release) {
        if (loads.incrementAndGet() == parked) {
            entered.countDown();
            awaitRelease(release);
        }
        return List.of("pa:edited=v1", "pa:removed=v1", "pa:quiet=v1");
    }

    private static void awaitRelease(final CountDownLatch release) {
        try {
            Assert.assertTrue(release.await(3, TimeUnit.SECONDS));
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** One scan of a table the test can change between scans. */
    private List<String> countedScan(final java.util.concurrent.atomic.AtomicReference<List<String>> db) {
        loads.incrementAndGet();
        return db.get();
    }

    @Test
    public void invalidateAlsoForgetsTheRegistry() {
        final PartitionScanCache<String> scan = scanCache();
        scan.getPartition("pa");
        Assert.assertFalse(cache.getSetMembers("scan-test-loaded:parts").isEmpty());
        scan.invalidate();
        Assert.assertTrue(cache.getSetMembers("scan-test-loaded:parts").isEmpty());
    }
}
