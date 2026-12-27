package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.util.TestWaits.awaitTrue;

/**
 * {@link TripIndex}, the per-organization sorted sets every trip list is read from.
 *
 * <p>Two things matter most. A cold, stale or partly lost index must rebuild from the loader rather than answer
 * "no trips": an index that fails empty is indistinguishable from an org with no data, which is how a listing
 * silently loses rows. And no read may ever answer from an organization it was not asked about.
 */
public class TripIndexTest {

    private static final String ORG_A = "org-a";
    private static final String ORG_B = "org-b";
    private static final List<String> A = List.of(ORG_A);
    private static final List<String> B = List.of(ORG_B);
    private static final List<String> BOTH = List.of(ORG_A, ORG_B);

    private InMemoryCacheClient cache;
    private AtomicInteger loads;
    private AtomicLong now;
    private List<TripIndex.Entry> entries;

    @BeforeMethod
    public void setUp() {
        cache = new InMemoryCacheClient();
        loads = new AtomicInteger();
        now = new AtomicLong(1_000_000L);
        entries = List.of(
                new TripIndex.Entry("past", ORG_A, 500_000L, Set.of("alice")),
                new TripIndex.Entry("future", ORG_A, 2_000_000L, Set.of("alice", "bob")),
                new TripIndex.Entry("further", ORG_A, 3_000_000L, Set.of("bob")),
                new TripIndex.Entry("b-trip", ORG_B, 2_500_000L, Set.of("alice")));
    }

    private TripIndex index() {
        return index(() -> entries);
    }

    private TripIndex index(final Supplier<List<TripIndex.Entry>> scan) {
        return TripIndex.builder()
                .cache(cache)
                .clock(now::get)
                .ttlJitter(() -> 0.5) // pins the effective soft TTL to exactly softTtl (no test flake)
                .loader(CountingLoaders.supplier(loads, scan))
                .build();
    }

    /**
     * Concurrent cold reads share one build (2026-12-17): before, only the cache-lock winner wrote back and every
     * loser ran a full scan of its own. Each reader that waited answers from the index the build wrote.
     */
    @Test
    public void concurrentColdReadsShareOneBuild() throws InterruptedException {
        final ColdReaders readers = new ColdReaders();
        final TripIndex index = index(readers.held(() -> entries));

        final List<List<String>> answers = readers.burst(8, () -> index.activeTripIds(A, 1_000_000L, 50));

        Assert.assertEquals(loads.get(), 1, "one scan, however many readers found the index cold");
        Assert.assertEquals(answers, Collections.nCopies(8, List.of("future", "further")));
        Assert.assertTrue(index.ensureLoaded());
        Assert.assertEquals(loads.get(), 1, "the health probe finds it loaded");
    }

    /** With the cache off (it grants every lock and keeps nothing), the readers that waited share the one scan. */
    @Test
    public void concurrentColdReadsShareOneScanWithTheCacheOff() throws InterruptedException {
        final ColdReaders readers = new ColdReaders();
        final TripIndex index = TripIndex.builder().cache(new NoopCacheClient())
                .loader(CountingLoaders.supplier(loads, readers.held(() -> entries))).build();

        final List<List<String>> answers = readers.burst(6, () -> index.activeTripIds(A, 1_000_000L, 50));

        Assert.assertEquals(loads.get(), 1, "NoopCacheClient grants every cache lock; the JVM lock still holds");
        Assert.assertEquals(answers, Collections.nCopies(6, List.of("future", "further")));
    }

    /** A cold index rebuilds from the loader instead of answering "nothing". */
    @Test
    public void aColdIndexIsBuiltFromTheLoader() {
        final List<String> active = index().activeTripIds(A, 1_000_000L, 50);

        Assert.assertEquals(loads.get(), 1, "the loader must run for a cold index");
        Assert.assertEquals(active, List.of("future", "further"), "soonest-ending first, org A only");
        Assert.assertTrue(cache.getValue(CacheKeys.ORG_TRIPS_LOADED).isPresent(), "the build marks loaded");
    }

    @Test
    public void aWarmIndexIsAnsweredFromTheCache() {
        final TripIndex index = index();
        index.activeTripIds(A, 1_000_000L, 50);
        final int afterFirst = loads.get();

        Assert.assertEquals(index.activeTripIds(A, 1_000_000L, 50), List.of("future", "further"));

        Assert.assertEquals(loads.get(), afterFirst, "a warm index must not reload");
    }

    /** The boundary: org A's list never holds org B's trip, cold or warm. */
    @Test
    public void anOrgsListNeverHoldsAnotherOrgsTrip() {
        final TripIndex index = index();
        Assert.assertFalse(index.allTripIds(A, 0).contains("b-trip"), "cold");
        Assert.assertFalse(index.allTripIds(A, 0).contains("b-trip"), "warm");
        Assert.assertEquals(index.allTripIds(B, 0), List.of("b-trip"));
        Assert.assertEquals(Set.copyOf(index.tripIdsForUser(A, "alice")), Set.of("past", "future"));
        Assert.assertEquals(index.tripIdsForUser(B, "alice"), List.of("b-trip"));
    }

    @Test
    public void inactiveIsTheComplementOfActiveNewestFirst() {
        Assert.assertEquals(index().inactiveTripIds(A, 1_000_000L, 50), List.of("past"));
    }

    @Test
    public void aCrossOrgReadMergesByEndDateAndLimitsTheMerge() {
        final TripIndex index = index();
        index.allTripIds(A, 0); // warm
        Assert.assertEquals(index.allTripIds(BOTH, 0), List.of("further", "b-trip", "future", "past"),
                "newest-ending first across both orgs");
        Assert.assertEquals(index.allTripIds(BOTH, 2), List.of("further", "b-trip"));
        Assert.assertEquals(index.activeTripIds(BOTH, 1_000_000L, 2), List.of("future", "b-trip"));
    }

    @Test
    public void noOrgsNoTrips() {
        Assert.assertEquals(index().allTripIds(List.of(), 0), List.of());
        Assert.assertEquals(index().tripIdsForUser(null, "alice"), List.of());
        Assert.assertEquals(index().tripIdsForUser(A, null), List.of());
        Assert.assertEquals(loads.get(), 0, "an empty question reads nothing");
    }

    /** The window regression: a busy org never pushes another org's oldest trip out of that org's list. */
    @Test
    public void aBusyOrgNeverCrowdsAnotherOrgsOldTripOut() {
        final List<TripIndex.Entry> many = new ArrayList<>();
        for (int i = 0; i < 1200; i++) {
            many.add(new TripIndex.Entry("b" + i, ORG_B, 5_000_000L + i, Set.of()));
        }
        many.add(new TripIndex.Entry("a-old", ORG_A, 1L, Set.of()));
        entries = many;
        final TripIndex index = index();
        index.allTripIds(B, 1); // build

        Assert.assertEquals(index.allTripIds(A, 100), List.of("a-old"));
        Assert.assertEquals(index.allTripIds(B, 0).size(), 1200);
    }

    /** An org that never had a trip reads as empty under the marker, without a rebuild. */
    @Test
    public void anOrgWithNoTripsReadsAsEmptyWithoutRebuilding() {
        final TripIndex index = index();
        index.allTripIds(A, 0);
        final int afterWarm = loads.get();

        Assert.assertEquals(index.allTripIds(List.of("org-empty"), 0), List.of());

        Assert.assertEquals(loads.get(), afterWarm, "an org the orgs set does not name has no trips");
    }

    /** An org's key lost on its own (eviction, GC) while the set still names it rebuilds, never reads empty. */
    @Test
    public void aLostOrgKeyRebuildsRatherThanReadingEmpty() {
        final TripIndex index = index();
        index.allTripIds(A, 0);
        final int afterWarm = loads.get();
        cache.removeKey(CacheKeys.orgTripsByDate(ORG_A));
        cache.removeKey(CacheKeys.orgTripsByPerson(ORG_A));

        Assert.assertEquals(index.allTripIds(A, 0), List.of("further", "future", "past"));
        Assert.assertEquals(loads.get(), afterWarm + 1, "the lost key must be rebuilt");
        Assert.assertEquals(index.allTripIds(A, 0), List.of("further", "future", "past"), "and stay rebuilt");
        Assert.assertEquals(loads.get(), afterWarm + 1);
    }

    @Test
    public void aLostPersonKeyRebuildsToo() {
        final TripIndex index = index();
        index.allTripIds(A, 0);
        final int afterWarm = loads.get();
        cache.removeKey(CacheKeys.orgTripsByPerson(ORG_A));

        Assert.assertEquals(Set.copyOf(index.tripIdsForUser(A, "alice")), Set.of("past", "future"));
        Assert.assertEquals(loads.get(), afterWarm + 1);
    }

    /** The orgs set lost on its own (the marker still there) rebuilds: "not named" is no longer "no trips". */
    @Test
    public void aLostOrgsSetRebuildsRatherThanReadingEmpty() {
        final TripIndex index = index();
        index.allTripIds(A, 0);
        final int afterWarm = loads.get();
        cache.removeKey(CacheKeys.ORG_TRIPS_ORGS);
        index.update(null, new TripIndex.Entry("fresh", ORG_B, 9_000_000L, Set.of()), false);

        Assert.assertEquals(index.allTripIds(A, 0), List.of("further", "future", "past"));
        Assert.assertEquals(loads.get(), afterWarm + 1, "the lost set must be rebuilt");
    }

    /**
     * A rebuild of a lost orgs set whose scan fails leaves the set untrusted, so the next read rebuilds again
     * instead of trusting a set that names only the orgs saved since the loss.
     */
    @Test
    public void aFailedRebuildOfALostOrgsSetRebuildsAgain() {
        final AtomicBoolean fail = new AtomicBoolean();
        final TripIndex index = TripIndex.builder().cache(cache).clock(now::get).ttlJitter(() -> 0.5)
                .loader(() -> failingOnce(fail)).build();
        index.allTripIds(A, 0);
        cache.removeKey(CacheKeys.ORG_TRIPS_ORGS);
        index.update(null, new TripIndex.Entry("fresh", ORG_B, 9_000_000L, Set.of()), false);
        fail.set(true);

        Assert.expectThrows(IllegalStateException.class, () -> index.allTripIds(A, 0));
        Assert.assertEquals(index.allTripIds(A, 0), List.of("further", "future", "past"));
    }

    private List<TripIndex.Entry> failingOnce(final AtomicBoolean fail) {
        if (fail.getAndSet(false)) {
            throw new IllegalStateException("scan failed");
        }
        return entries;
    }

    /** A trip saved with its first organization indexes its whole roster there, not only the new names. */
    @Test
    public void aTripGainingItsFirstOrgIndexesItsWholeRoster() {
        final TripIndex index = index();
        index.allTripIds(A, 0);
        final TripIndex.Entry orgless = new TripIndex.Entry("legacy", null, 2_000_000L, Set.of("carol", "dan"));
        final TripIndex.Entry owned = new TripIndex.Entry("legacy", ORG_A, 2_000_000L, Set.of("carol", "dan"));

        Assert.assertTrue(index.update(orgless, owned, false));

        Assert.assertEquals(index.tripIdsForUser(A, "carol"), List.of("legacy"));
        Assert.assertEquals(index.tripIdsForUser(A, "dan"), List.of("legacy"));
    }

    /** An org with trips but nobody on any roster still has a person key: its sentinel. */
    @Test
    public void anOrgWithoutTravelersIsNotMistakenForALostOne() {
        entries = List.of(new TripIndex.Entry("lonely", ORG_A, 2_000_000L, Set.of()));
        final TripIndex index = index();
        index.allTripIds(A, 0);
        final int afterWarm = loads.get();

        Assert.assertEquals(index.tripIdsForUser(A, "alice"), List.of());

        Assert.assertEquals(loads.get(), afterWarm, "present but empty is not lost");
    }

    @Test
    public void addingATripPutsItInItsOrgsIndexesAndTheOrgsSet() {
        final TripIndex index = index();
        index.allTripIds(A, 50); // warm

        Assert.assertTrue(index.update(null, new TripIndex.Entry("added", "org-c", 4_000_000L,
                Set.of("carol")), false));

        Assert.assertEquals(index.allTripIds(List.of("org-c"), 50), List.of("added"));
        Assert.assertEquals(index.tripIdsForUser(List.of("org-c"), "carol"), List.of("added"));
        Assert.assertTrue(cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS).contains("org-c"));
        Assert.assertFalse(index.allTripIds(A, 50).contains("added"));
    }

    @Test
    public void aTripWithNoOrgIsRefusedByTheWriteThrough() {
        Assert.assertFalse(index().update(null, new TripIndex.Entry("orphan", " ", 1L, Set.of()), false));
    }

    /** Dropping somebody from a trip must remove the person entry, or their listing keeps the trip. */
    @Test
    public void droppingAMemberRemovesTheirPersonEntry() {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final TripIndex.Entry before = new TripIndex.Entry("future", ORG_A, 2_000_000L, Set.of("alice", "bob"));
        final TripIndex.Entry after = new TripIndex.Entry("future", ORG_A, 2_000_000L, Set.of("alice"));

        Assert.assertTrue(index.update(before, after, false));

        Assert.assertFalse(index.tripIdsForUser(A, "bob").contains("future"));
        Assert.assertTrue(index.tripIdsForUser(A, "alice").contains("future"));
    }

    /** A move, seen from the stored row's org: the trip leaves A's two keys and joins B's. */
    @Test
    public void aMoveLeavesTheOldOrgAndJoinsTheNew() {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final TripIndex.Entry inA = new TripIndex.Entry("future", ORG_A, 2_000_000L, Set.of("alice", "bob"));
        final TripIndex.Entry inB = new TripIndex.Entry("future", ORG_B, 2_000_000L, Set.of("alice", "bob"));

        Assert.assertTrue(index.update(inA, inB, false));

        Assert.assertFalse(index.allTripIds(A, 0).contains("future"));
        Assert.assertFalse(index.tripIdsForUser(A, "bob").contains("future"));
        Assert.assertTrue(index.allTripIds(B, 0).contains("future"));
        Assert.assertEquals(index.tripIdsForUser(B, "bob"), List.of("future"));
    }

    /** An org whose last trip leaves comes out of the orgs set, so its absence reads as empty, not lost. */
    @Test
    public void anOrgsLastTripLeavingRetiresTheOrg() {
        final TripIndex index = index();
        index.allTripIds(B, 50);
        final int afterWarm = loads.get();
        final TripIndex.Entry last = new TripIndex.Entry("b-trip", ORG_B, 2_500_000L, Set.of("alice"));

        Assert.assertTrue(index.update(last, null, true));

        Assert.assertFalse(cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS).contains(ORG_B));
        cache.removeKey(CacheKeys.orgTripsByDate(ORG_B));
        Assert.assertEquals(index.allTripIds(B, 0), List.of());
        Assert.assertEquals(loads.get(), afterWarm, "a retired org reads as empty without a rebuild");
    }

    @Test
    public void removingATripTakesItOutOfEveryIndex() {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final TripIndex.Entry existing = new TripIndex.Entry("future", ORG_A, 2_000_000L, Set.of("alice", "bob"));

        Assert.assertTrue(index.update(existing, existing, true));

        Assert.assertFalse(index.allTripIds(A, 50).contains("future"));
        Assert.assertFalse(index.tripIdsForUser(A, "alice").contains("future"));
        Assert.assertTrue(cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS).contains(ORG_A), "A still has trips");
    }

    @Test
    public void anUpdateWithNothingToIdentifyIsANoop() {
        Assert.assertTrue(index().update(null, null, true));
        Assert.assertTrue(index().update(null, new TripIndex.Entry("x", null, 1L, Set.of()), true));
    }

    /** Invalidating drops the index so the next read rebuilds -- for rows written behind the cache's back. */
    @Test
    public void invalidateForcesTheNextReadToReload() {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final int afterFirst = loads.get();

        Assert.assertTrue(index.invalidate());
        Assert.assertTrue(cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS).isEmpty());
        index.allTripIds(A, 50);

        Assert.assertTrue(loads.get() > afterFirst, "an invalidated index must rebuild");
    }

    @Test
    public void aTripThatEndsExactlyOnTheCutoffCountsAsActive() {
        entries = List.of(new TripIndex.Entry("edge", ORG_A, 1_000_000L, Set.of("alice")));

        Assert.assertEquals(index().activeTripIds(A, 1_000_000L, 50), List.of("edge"));
        Assert.assertEquals(index().inactiveTripIds(A, 1_000_000L, 50), List.of());
    }

    /** The scan skips a row with no organization (it is listed nowhere) and lists the rest. */
    @Test
    public void theBuildSkipsATripWithNoOrganization() {
        entries = List.of(new TripIndex.Entry("orphan", null, 2_000_000L, Set.of("alice")),
                new TripIndex.Entry("kept", ORG_A, 2_000_000L, Set.of("alice")));

        Assert.assertEquals(index().allTripIds(A, 0), List.of("kept"));
        Assert.assertEquals(index().tripIdsForUser(A, "alice"), List.of("kept"));
    }

    /** The health page's question: a cold index is built once, a warm one is not. */
    @Test
    public void ensureLoadedBuildsOnlyWhenTheMarkerIsMissing() {
        final TripIndex index = index();
        Assert.assertTrue(index.ensureLoaded());
        Assert.assertEquals(loads.get(), 1);
        Assert.assertTrue(index.ensureLoaded());
        Assert.assertEquals(loads.get(), 1);
    }

    /**
     * A cache that fails fast keeps the health page healthy: here the lock reads as held (as a refused lock call
     * does), so the scan answers from the table without writing, and the task can still serve. Cycling it would
     * turn a degraded site into a down one.
     */
    @Test
    public void ensureLoadedStaysHealthyWhenTheRebuildCannotWrite() {
        final TripIndex index = index();
        Assert.assertTrue(cache.tryAcquireLock(CacheKeys.refreshLockKey(CacheKeys.ORG_TRIPS_LOADED),
                CacheKeys.REFRESH_LOCK_TTL));

        Assert.assertTrue(index.ensureLoaded());
        Assert.assertEquals(loads.get(), 1, "it did scan");
        Assert.assertTrue(cache.getValue(CacheKeys.ORG_TRIPS_LOADED).isEmpty(), "and wrote nothing");
    }

    /**
     * A rebuild of a lost orgs set whose write of the scanned orgs fails plants no epoch, so the set is not
     * trusted and the next read rebuilds, rather than trusting a set that names only the orgs saved since.
     */
    @Test
    public void aFailedAddOfTheScannedOrgsPlantsNoEpoch() {
        final OrgsAddFailing failing = new OrgsAddFailing(cache);
        final TripIndex index = TripIndex.builder().cache(failing).clock(now::get).ttlJitter(() -> 0.5)
                .loader(CountingLoaders.supplier(loads, () -> entries)).build();
        index.allTripIds(A, 0);
        cache.removeKey(CacheKeys.ORG_TRIPS_ORGS);
        failing.armed = true;

        Assert.assertEquals(index.allTripIds(A, 0), List.of("further", "future", "past"), "the scan answers");
        Assert.assertTrue(cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS).stream()
                .noneMatch(member -> member.startsWith("~epoch:")), "no epoch without the orgs");
        final int before = loads.get();
        Assert.assertEquals(index.allTripIds(A, 0), List.of("further", "future", "past"));
        Assert.assertEquals(loads.get(), before + 1, "the next read rebuilds");
    }

    /** Fails the first add of the scanned orgs to the orgs set once armed (an epoch add goes through). */
    private static final class OrgsAddFailing extends ForwardingCacheClient {
        private boolean armed;

        OrgsAddFailing(final CacheClient delegate) {
            super(delegate);
        }

        @Override
        public boolean addSetMembers(final String key, final Collection<String> members) {
            if (armed && CacheKeys.ORG_TRIPS_ORGS.equals(key)
                    && members.stream().noneMatch(member -> member.startsWith("~epoch:"))) {
                armed = false;
                return false;
            }
            return super.addSetMembers(key, members);
        }
    }

    /** Local mode (soft revalidate off): the cache is the store, so nothing ever rebuilds. */
    @Test
    public void localModeNeverRebuilds() {
        final TripIndex index = TripIndex.builder().cache(cache).softRevalidate(false)
                .loader(CountingLoaders.supplier(loads, () -> entries)).build();
        Assert.assertTrue(index.ensureLoaded());
        index.update(null, new TripIndex.Entry("local", ORG_A, 2_000_000L, Set.of("alice")), false);
        cache.removeKey(CacheKeys.orgTripsByDate(ORG_B));

        Assert.assertEquals(index.allTripIds(BOTH, 0), List.of("local"));
        Assert.assertEquals(loads.get(), 0);
    }

    /**
     * Local mode after a cache clear: nothing rebuilds, and the stored row still has the same roster, so the next
     * save must put the whole roster back in the person index, not only who it adds.
     */
    @Test
    public void aSaveAfterAClearRelistsTheWholeRoster() {
        final TripIndex index = TripIndex.builder().cache(cache).softRevalidate(false)
                .loader(CountingLoaders.supplier(loads, () -> entries)).build();
        final TripIndex.Entry trip = new TripIndex.Entry("kept", ORG_A, 2_000_000L, Set.of("alice"));
        index.update(null, trip, false);
        index.invalidate();

        index.update(trip, trip, false);

        Assert.assertEquals(index.tripIdsForUser(A, "alice"), List.of("kept"));
        Assert.assertEquals(loads.get(), 0);
    }

    // --- soft-stale background rebuild ---

    /**
     * A soft-stale index rebuilds in the background and reconciles BOTH structures: a trip deleted behind the
     * cache's back leaves the date index, and its members' person entries go with it.
     */
    @Test
    public void aSoftStaleRebuildReconcilesBothIndexes() throws Exception {
        final TripIndex index = index();
        index.allTripIds(A, 50); // warm
        entries = List.of(
                new TripIndex.Entry("future", ORG_A, 2_000_000L, Set.of("alice", "bob")),
                new TripIndex.Entry("further", ORG_A, 3_000_000L, Set.of("bob")),
                new TripIndex.Entry("b-trip", ORG_B, 2_500_000L, Set.of("alice")));
        now.addAndGet(Duration.ofHours(25).toMillis());

        Assert.assertTrue(index.allTripIds(A, 50).contains("past"),
                "the read that noticed staleness still answers from the (old) index");

        now.addAndGet(-Duration.ofHours(25).toMillis());
        // Both awaited (the same gap as in the move below): the date index is written before the person index.
        awaitTrue(() -> !index.allTripIds(A, 50).contains("past")
                && !index.tripIdsForUser(A, "alice").contains("past"),
                "the deleted trip must leave the date index, and the person index too, or alice's listing keeps it");
    }

    /** A move made behind the cache's back is found by the rebuild: out of A, into B. */
    @Test
    public void aRebuildSeesAMoveAndReconcilesBothOrgs() throws Exception {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        entries = List.of(
                new TripIndex.Entry("past", ORG_A, 500_000L, Set.of("alice")),
                new TripIndex.Entry("future", ORG_B, 2_000_000L, Set.of("alice", "bob")),
                new TripIndex.Entry("further", ORG_A, 3_000_000L, Set.of("bob")),
                new TripIndex.Entry("b-trip", ORG_B, 2_500_000L, Set.of("alice")));
        now.addAndGet(Duration.ofHours(25).toMillis());
        index.allTripIds(A, 50);
        now.addAndGet(-Duration.ofHours(25).toMillis());

        // All four together: the rebuild writes one org's keys after the other's, and within an org the date
        // index before the person index. Awaiting the dates alone and then reading the travelers could land
        // between an org's two writes (it did, once in a loaded build, 2026-12-27: bob still listed in A).
        awaitTrue(() -> index.allTripIds(B, 0).contains("future") && !index.allTripIds(A, 0).contains("future")
                && Set.copyOf(index.tripIdsForUser(B, "bob")).equals(Set.of("future"))
                && !index.tripIdsForUser(A, "bob").contains("future"),
                "the moved trip must join B and leave A, in the date index and in bob's own");
    }

    /**
     * The compare-and-set: a save that lands DURING the rebuild's scan is never undone by the scan's older copy.
     * The loader here writes a newer end date through, the way a concurrent save would, before it answers.
     */
    @Test
    public void aSaveDuringTheScanIsNotUndone() throws Exception {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final TripIndex.Entry stored = new TripIndex.Entry("future", ORG_A, 2_000_000L, Set.of("alice", "bob"));
        final TripIndex.Entry saved = new TripIndex.Entry("future", ORG_A, 9_000_000L, Set.of("alice", "bob", "eve"));
        final List<TripIndex.Entry> scanned = entries;
        final TripIndex racing = TripIndex.builder()
                .cache(cache)
                .clock(now::get)
                .ttlJitter(() -> 0.5)
                .loader(() -> saveThenScan(index, stored, saved, scanned))
                .build();
        now.addAndGet(Duration.ofHours(25).toMillis());
        racing.allTripIds(A, 50);
        now.addAndGet(-Duration.ofHours(25).toMillis());

        // Both halves are awaited: the save writes the date index, then the person index, so a check of the
        // traveler right after the date appeared could land between the two writes.
        awaitTrue(() -> racing.allTripIds(A, 1).equals(List.of("future"))
                && racing.tripIdsForUser(A, "eve").contains("future"),
                "the save's newer end date and its new traveler stand");
        Assert.assertTrue(racing.tripIdsForUser(A, "eve").contains("future"), "and its new traveler");
    }

    /** A cache dropped while the scan ran is merged as onto an empty cache, never read as "remove everything". */
    @Test
    public void aCacheDroppedDuringTheScanIsAColdLoad() throws Exception {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final List<TripIndex.Entry> scanned = entries;
        final TripIndex dropping = TripIndex.builder()
                .cache(cache)
                .clock(now::get)
                .ttlJitter(() -> 0.5)
                .loader(() -> dropThenScan(index, scanned))
                .build();
        now.addAndGet(Duration.ofHours(25).toMillis());
        dropping.allTripIds(A, 50);
        now.addAndGet(-Duration.ofHours(25).toMillis());

        awaitTrue(() -> dropping.allTripIds(A, 0).size() == 3, "every scanned trip is written back");
    }

    /** A loader that lets a save land while it scans, then answers with the scan's (older) copy. */
    private static List<TripIndex.Entry> saveThenScan(final TripIndex index, final TripIndex.Entry stored,
            final TripIndex.Entry saved, final List<TripIndex.Entry> scanned) {
        index.update(stored, saved, false);
        return scanned;
    }

    /** A loader during whose scan the cache is dropped (an admin Clear caches). */
    private static List<TripIndex.Entry> dropThenScan(final TripIndex index, final List<TripIndex.Entry> scanned) {
        index.invalidate();
        return scanned;
    }

    @Test
    public void anUnparseableLoadedMarkerCountsAsStale() throws Exception {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final int afterWarm = loads.get();
        cache.putValue(CacheKeys.ORG_TRIPS_LOADED, "garbage", Duration.ofMinutes(5));

        index.allTripIds(A, 50);

        awaitTrue(() -> loads.get() > afterWarm, "a garbage marker must trigger a rebuild");
    }

    /** Losing the refresh lock means another node is rebuilding: serve the index, do nothing. */
    @Test
    public void losingTheRefreshLockSkipsTheRebuild() throws Exception {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        final int afterWarm = loads.get();
        now.addAndGet(Duration.ofHours(25).toMillis());
        Assert.assertTrue(cache.tryAcquireLock(
                CacheKeys.refreshLockKey(CacheKeys.ORG_TRIPS_LOADED), Duration.ofMinutes(5)));

        Assert.assertEquals(index.allTripIds(A, 50).size(), 3);

        Thread.sleep(200);
        Assert.assertEquals(loads.get(), afterWarm, "the lock loser must not rebuild");
    }

    /** A loader failure during the background rebuild is logged and swallowed, never thrown at a reader. */
    @Test
    public void aFailingBackgroundRebuildIsSwallowed() throws Exception {
        final TripIndex index = index();
        index.allTripIds(A, 50);
        entries = null; // the next load blows up inside the scan
        now.addAndGet(Duration.ofHours(25).toMillis());

        Assert.assertEquals(index.allTripIds(A, 50).size(), 3);

        now.addAndGet(-Duration.ofHours(25).toMillis());
        Thread.sleep(200);
        Assert.assertEquals(index.allTripIds(A, 50).size(), 3, "a failed rebuild must leave the index serving");
    }

    /** A cold-build lock loser still answers -- from its own loader snapshot -- and must not mark loaded. */
    @Test
    public void aColdBuildLockLoserStillAnswersFromItsSnapshot() {
        Assert.assertTrue(cache.tryAcquireLock(
                CacheKeys.refreshLockKey(CacheKeys.ORG_TRIPS_LOADED), Duration.ofMinutes(5)));

        Assert.assertEquals(index().allTripIds(A, 50).size(), 3);

        Assert.assertTrue(cache.getValue(CacheKeys.ORG_TRIPS_LOADED).isEmpty(),
                "the loser must not mark loaded: it did not populate");
    }
}
