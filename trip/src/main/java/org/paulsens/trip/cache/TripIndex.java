package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.StructuredTaskScope;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;

/**
 * The trip lists, kept PER ORGANIZATION in Valkey and rebuilt from the trips themselves (owner, 2026-12-01: "this
 * data should be stored by org"; a read across several orgs reads each org's keys). There is no site-wide list:
 * every query names the organizations it reads, and the caller proves its right to each one ({@code OrgSet}).
 * <ul>
 *   <li><b>Date index</b> ({@link CacheKeys#orgTripsByDate}): sorted set, member = tripId, score = endDate epoch
 *       millis. Serves active (score &ge; cutoff), inactive (most recent below cutoff, capped) and recent.</li>
 *   <li><b>Person index</b> ({@link CacheKeys#orgTripsByPerson}): lexicographic sorted set of {@code userId|tripId}.
 *       Serves a person's trips in that org via a prefix range on {@code userId|}.</li>
 *   <li><b>Orgs set</b> ({@link CacheKeys#ORG_TRIPS_ORGS}): every org that has index keys, plus one epoch member a
 *       rebuild plants to notice a cache drop (the {@link PartitionScanCache} shape).</li>
 *   <li><b>One loaded marker</b> ({@link CacheKeys#ORG_TRIPS_LOADED}) for every org: one table scan builds them
 *       all.</li>
 * </ul>
 *
 * <p><b>Why the orgs set is required.</b> Under the one marker an org with no trips has no keys, and that must read
 * as "empty", not "not loaded". But one org's key can also go on its own (an eviction, {@code GC_TTL}, a hand clear),
 * and the marker would then make an org with trips read as empty. So a missing key is trusted as empty only for an
 * org the set does not name; for one it names, the key was lost and the read rebuilds, as a missing marker does.
 * The set itself can go too: one without its build's epoch member is not trusted, and the read rebuilds.
 * Every org's keys hold a {@link #SENTINEL} member so that "present but empty" is never mistaken for "lost" (Valkey
 * deletes an empty key).
 *
 * <p><b>Rebuilds.</b> A missing marker or a lost key is answered in the foreground from ONE strongly consistent
 * scan, grouped by org, and the same scan is written back under the refresh lock. Once the marker is older than
 * {@link CacheKeys#INDEX_SOFT_TTL} the same scan runs in the background. Both are a compare-and-set against a
 * snapshot taken BEFORE the scan (docs/caching.md): a scanned entry is written, and a cached entry the scan no
 * longer returns is removed, only where the cached value is unchanged since the snapshot, so a save that lands
 * during the scan is never undone. A trip the scan finds in org B while the snapshot holds it in org A is a move
 * seen by the rebuild: it leaves A and joins B under that same compare. The compare is by value, so a trip moved
 * away and back again during one scan can be put in the wrong org until the next rebuild.
 *
 * <p><b>Write-through</b> ({@link #update}) keeps each org current between scans, and sees a move from the stored
 * row's org. Local mode on the in-memory cache ({@code softRevalidate} off) never rebuilds: its keys are put back
 * by each trip's next save, the rows themselves living in {@code InMemoryPersistence}.
 *
 * <p>Callers resolve the returned ids to trips and apply display ordering; ids can be briefly stale between a
 * direct database edit and the next rebuild.</p>
 */
@Slf4j
@Builder
public final class TripIndex {
    /**
     * The member every org's two keys keep, so a key that exists can be told from one that was lost. Never a
     * trip id (those are UUIDs), and in the person index never a prefix match ({@code userId|} is never empty).
     */
    static final String SENTINEL = "~";
    /** The sentinel's date score: below every trip, so a window that ends at a cutoff or a limit drops it last. */
    static final double SENTINEL_SCORE = -1.0e18;
    private static final double ABOVE_SENTINEL = Math.nextUp(SENTINEL_SCORE);
    private static final String PERSON_SENTINEL = String.valueOf(CacheKeys.SEARCH_SEPARATOR);
    private static final String EPOCH_PREFIX = "~epoch:";
    private static final int RECONCILE_FETCH_LIMIT = 1_000_000;
    private static final double NEG_INF = Double.NEGATIVE_INFINITY;
    private static final double POS_INF = Double.POSITIVE_INFINITY;

    private final CacheClient cache;
    @Builder.Default
    private final Duration softTtl = CacheKeys.INDEX_SOFT_TTL;
    @Builder.Default
    private final boolean softRevalidate = true;
    @Builder.Default
    private final Duration gcTtl = CacheKeys.GC_TTL;
    /** Full build from a STRONGLY consistent scan: every live trip's id, org, end date and member ids. */
    private final Supplier<List<Entry>> loader;
    @Builder.Default
    private final Supplier<Long> clock = System::currentTimeMillis;
    /** Injectable jitter source in [0,1) for tests; production uses {@link Revalidator#randomJitter()}. */
    @Builder.Default
    private final Supplier<Double> ttlJitter = Revalidator::randomJitter;

    /** In-process single-flight for the (single) background rebuild. */
    private final ConcurrentHashMap<String, Boolean> refreshing = new ConcurrentHashMap<>();
    /**
     * In-process single-flight for the foreground COLD build: the reads that find the index cold (a deploy, the
     * TRIP-scope clear) wait for one scan. Before it, only the cache-lock winner wrote back and every LOSER ran a
     * full scan of its own, so a cold index cost one strongly consistent scan per concurrent request.
     */
    private final ColdLoad<List<Entry>> coldLoad = new ColdLoad<>();

    /** One trip's contribution to the index. {@code userIds} are the member ids as plain strings. */
    public record Entry(String tripId, String orgId, long endEpochMillis, Set<String> userIds) {
    }

    /** One org's part of a read: its entries with their scores, and how to tell its key was lost. */
    private interface OrgRead {
        Map<String, Double> read(String orgId);

        boolean keyPresent(String orgId);
    }

    /** Trip ids of these orgs ending at or after {@code cutoffMillis} (active), soonest-ending first. */
    public List<String> activeTripIds(final Collection<String> orgIds, final long cutoffMillis, final int limit) {
        return scored(orgIds, cutoffMillis, POS_INF, false, limit);
    }

    /** Most-recent trip ids of these orgs ending before {@code cutoffMillis}, newest first, capped at {@code limit}. */
    public List<String> inactiveTripIds(final Collection<String> orgIds, final long cutoffMillis, final int limit) {
        return scored(orgIds, NEG_INF, cutoffMillis - 1, true, limit);
    }

    /** Every trip id of these orgs, newest-ending first, capped at {@code limit} (non-positive = no cap). */
    public List<String> allTripIds(final Collection<String> orgIds, final int limit) {
        return scored(orgIds, NEG_INF, POS_INF, true, limit);
    }

    /** The ids of these orgs' trips whose roster holds {@code userId}. */
    public List<String> tripIdsForUser(final Collection<String> orgIds, final String userId) {
        if (userId == null || userId.isEmpty()) {
            return List.of();
        }
        final String prefix = userId + CacheKeys.SEARCH_SEPARATOR;
        final OrgRead read = new OrgRead() {
            @Override
            public Map<String, Double> read(final String orgId) {
                return asUnscored(stripPrefixes(
                        cache.getSortedSetByPrefix(CacheKeys.orgTripsByPerson(orgId), prefix, 0)));
            }

            @Override
            public boolean keyPresent(final String orgId) {
                return !cache.getSortedSetByPrefix(CacheKeys.orgTripsByPerson(orgId), "", 1).isEmpty();
            }
        };
        return answer(orgIds,
                entries -> entries.stream().filter(e -> e.userIds().contains(userId)).map(Entry::tripId).toList(),
                read, TripIndex::concat);
    }

    private List<String> scored(final Collection<String> orgIds, final double min, final double max,
            final boolean reverse, final int limit) {
        final OrgRead read = new OrgRead() {
            @Override
            public Map<String, Double> read(final String orgId) {
                return withoutSentinel(cache.getScoredRange(
                        CacheKeys.orgTripsByDate(orgId), min, max, reverse, limit));
            }

            @Override
            public boolean keyPresent(final String orgId) {
                return !cache.getRangeByScore(CacheKeys.orgTripsByDate(orgId), NEG_INF, POS_INF, false, 1).isEmpty();
            }
        };
        return answer(orgIds,
                entries -> byScore(entries, min, max, reverse, limit),
                read, parts -> mergeByScore(parts, reverse, limit));
    }

    /**
     * Write-through: reflects one trip's change. {@code old} is the STORED trip's entry (null for a new trip); when
     * {@code updated} is null or {@code removed}, the trip leaves its org's indexes. When the two name different
     * orgs the trip MOVED: it leaves the old org's keys and joins the new org's. A write that fails leaves the trip
     * in neither org or in both until the next rebuild reconciles it; that is logged at WARN.
     */
    public boolean update(final Entry old, final Entry updated, final boolean removed) {
        coldLoad.forget();
        if (removed || updated == null) {
            final Entry gone = (old != null) ? old : updated;
            if (gone == null || gone.tripId() == null) {
                return true;
            }
            final String orgId = hasOrg(old) ? old.orgId() : (hasOrg(updated) ? updated.orgId() : null);
            if (orgId == null) {
                return true;
            }
            final boolean ok = drop(orgId, gone.tripId(), (old == null) ? Set.of() : old.userIds());
            retireIfEmpty(orgId);
            return warnIfFailed(ok, gone.tripId());
        }
        if (!hasOrg(updated)) {
            log.error("Trip {} has no organization; it is listed nowhere", updated.tripId());
            return false;
        }
        final String orgId = updated.orgId();
        final boolean moved = hasOrg(old) && !old.orgId().equals(orgId);
        boolean ok = true;
        // A trip that had no org (or a new one) puts its whole roster into its org's person index.
        Set<String> priorUsers = hasOrg(old) ? old.userIds() : Set.of();
        if (moved) {
            ok = drop(old.orgId(), updated.tripId(), old.userIds());
            retireIfEmpty(old.orgId());
            priorUsers = Set.of();
        }
        ok &= write(orgId, updated, priorUsers);
        return warnIfFailed(ok, updated.tripId());
    }

    /**
     * The health page's question: the marker is there, or one rebuild (a strongly consistent scan) succeeds. A
     * failing scan throws, which the page turns into an unhealthy answer. A cache that fails FAST stays healthy (the
     * scan answers from DynamoDB, as the pages do), so a task that can still serve is never cycled for it; a cache
     * that HANGS fails the probe on time, as health.xhtml describes. Local mode on the in-memory cache never
     * rebuilds, so it answers loaded: its keys come back with each trip's next save.
     */
    public boolean ensureLoaded() {
        if (softRevalidate && cache.getValue(CacheKeys.ORG_TRIPS_LOADED).isEmpty()) {
            coldLoad.read(this::loadedOrNull, this::buildFromScan, entries -> List.of());
        }
        return true;
    }

    /** Drops every org's keys, the orgs set and the marker (the next read rebuilds). */
    public boolean invalidate() {
        coldLoad.forget();
        cache.clearNamespace(CacheKeys.ORG_TRIPS_PREFIX);
        cache.removeKey(CacheKeys.ORG_TRIPS_ORGS);
        return cache.removeKey(CacheKeys.ORG_TRIPS_LOADED);
    }

    private boolean write(final String orgId, final Entry updated, final Set<String> priorUsers) {
        final String tripId = updated.tripId();
        final Set<String> gone = new HashSet<>(priorUsers);
        gone.removeAll(updated.userIds());
        final Map<String, Double> scores = new HashMap<>();
        scores.put(tripId, (double) updated.endEpochMillis());
        scores.put(SENTINEL, SENTINEL_SCORE);
        boolean ok = cache.addScoredEntries(CacheKeys.orgTripsByDate(orgId), scores);
        if (!gone.isEmpty()) {
            ok &= cache.removeSortedSetEntries(CacheKeys.orgTripsByPerson(orgId), personEntries(gone, tripId));
        }
        // The whole roster, not only who this save adds: an add is idempotent, and an entry lost since the last save
        // (a local-mode cache clear, where nothing rebuilds) comes back with the next one.
        final List<String> entries = new ArrayList<>(personEntries(updated.userIds(), tripId));
        entries.add(PERSON_SENTINEL);
        ok &= cache.addSortedSetEntries(CacheKeys.orgTripsByPerson(orgId), entries);
        ok &= cache.addSetMembers(CacheKeys.ORG_TRIPS_ORGS, List.of(orgId));
        refreshExpiry(orgId);
        cache.expire(CacheKeys.ORG_TRIPS_ORGS, gcTtl);
        cache.expire(CacheKeys.ORG_TRIPS_LOADED, gcTtl);
        return ok;
    }

    private boolean drop(final String orgId, final String tripId, final Set<String> users) {
        final boolean dateOk = cache.removeSortedSetEntries(CacheKeys.orgTripsByDate(orgId), List.of(tripId));
        return cache.removeSortedSetEntries(CacheKeys.orgTripsByPerson(orgId), personEntries(users, tripId))
                && dateOk;
    }

    /**
     * Takes an org that has just lost its last trip out of the orgs set, so its missing keys later read as empty
     * rather than as lost (which would rebuild on every read). Only when its date key is still THERE (the sentinel)
     * and holds no trip: a key that is gone altogether may have been lost with trips in it, which the lost-key rule
     * must still see. A trip saved into the org between the check and the removal puts it back.
     */
    private void retireIfEmpty(final String orgId) {
        final String key = CacheKeys.orgTripsByDate(orgId);
        if (cache.getRangeByScore(key, NEG_INF, POS_INF, false, 1).isEmpty()
                || !cache.getRangeByScore(key, ABOVE_SENTINEL, POS_INF, false, 1).isEmpty()) {
            return;
        }
        cache.removeSetMember(CacheKeys.ORG_TRIPS_ORGS, orgId);
        if (!cache.getRangeByScore(key, ABOVE_SENTINEL, POS_INF, false, 1).isEmpty()) {
            cache.addSetMembers(CacheKeys.ORG_TRIPS_ORGS, List.of(orgId));
        }
    }

    private boolean warnIfFailed(final boolean ok, final String tripId) {
        if (!ok) {
            log.warn("Trip index write-through for trip {} failed; the next rebuild reconciles it", tripId);
        }
        return ok;
    }

    private void refreshExpiry(final String orgId) {
        cache.expire(CacheKeys.orgTripsByDate(orgId), gcTtl);
        cache.expire(CacheKeys.orgTripsByPerson(orgId), gcTtl);
    }

    private List<String> answer(final Collection<String> orgIds, final Function<List<Entry>, List<String>> inMemory,
            final OrgRead read, final Function<List<Map<String, Double>>, List<String>> combine) {
        final Set<String> wanted = wanted(orgIds);
        if (wanted.isEmpty()) {
            return List.of();
        }
        final Function<List<Entry>, List<String>> fromScan =
                entries -> inMemory.apply(entries.stream().filter(e -> wanted.contains(e.orgId())).toList());
        final Supplier<List<String>> indexAnswer = () -> fromIndex(wanted, read, combine);
        final List<String> indexed = indexAnswer.get();
        // Cold: one build for every reader that finds it so (ColdLoad); a reader that waited answers from the
        // index that build left, as this one would have.
        return (indexed != null) ? indexed : coldLoad.read(indexAnswer, this::buildFromScan, fromScan);
    }

    /** The answer from the index keys, or null when the index is cold or lost and must be built first. */
    private List<String> fromIndex(final Set<String> wanted, final OrgRead read,
            final Function<List<Map<String, Double>>, List<String>> combine) {
        final String loadedAt = cache.getValue(CacheKeys.ORG_TRIPS_LOADED).orElse(null);
        if (loadedAt == null && softRevalidate) {
            return null;
        }
        final Set<String> members = cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS);
        if (softRevalidate && members.stream().noneMatch(member -> member.startsWith(EPOCH_PREFIX))) {
            // Every build plants the epoch, and only a drop of the whole set takes it: a set without one was lost
            // (or re-made by a save since), so "not named" cannot be trusted as "no trips".
            log.warn("The trip index's orgs set is missing; rebuilding");
            return null;
        }
        final Set<String> known = registeredOrgs(members);
        // An org the set does not name has no trips (see the class comment).
        final List<OrgPart> parts = readAll(wanted.stream().filter(known::contains).toList(), read);
        if (parts.stream().anyMatch(OrgPart::lost)) {
            log.warn("Trip index keys of an org are missing while the orgs set names it; rebuilding");
            return null;
        }
        // Only AFTER this read: a stale read answers from the index it found, and a rebuild scheduled before the
        // read could land first on a fast background thread (TripIndexTest's soft-stale case, 1 run in many).
        maybeScheduleRebuild(loadedAt);
        return combine.apply(parts.stream().map(OrgPart::scores).toList());
    }

    /** One org's window, and whether its keys were lost (an empty window whose key is gone altogether). */
    private record OrgPart(Map<String, Double> scores, boolean lost) {
    }

    private OrgPart readOrg(final String orgId, final OrgRead read) {
        final Map<String, Double> part = read.read(orgId);
        return new OrgPart(part, part.isEmpty() && softRevalidate && !read.keyPresent(orgId));
    }

    /**
     * Every named org's window, one fork each, so the reads (and any key probe) are in flight together and Lettuce
     * pipelines them, rather than one awaited round trip per org on every page's trip menu.
     */
    private List<OrgPart> readAll(final List<String> orgIds, final OrgRead read) {
        if (orgIds.size() <= 1) {
            return orgIds.stream().map(orgId -> readOrg(orgId, read)).toList();
        }
        try (var scope = StructuredTaskScope.open()) {
            final List<StructuredTaskScope.Subtask<OrgPart>> tasks = new ArrayList<>(orgIds.size());
            for (final String orgId : orgIds) {
                tasks.add(scope.fork(() -> readOrg(orgId, read)));
            }
            scope.join();
            return tasks.stream().map(StructuredTaskScope.Subtask::get).toList();
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while reading the trip index", ex);
        }
    }

    private static Set<String> wanted(final Collection<String> orgIds) {
        final Set<String> wanted = new LinkedHashSet<>();
        if (orgIds != null) {
            for (final String orgId : orgIds) {
                if (orgId != null && !orgId.isBlank()) {
                    wanted.add(orgId);
                }
            }
        }
        return wanted;
    }

    /** {@link #ensureLoaded}'s view of a reader that waited: an empty answer once the marker is there. */
    private List<String> loadedOrNull() {
        return cache.getValue(CacheKeys.ORG_TRIPS_LOADED).isPresent() ? List.of() : null;
    }

    /**
     * The cold build: one strongly consistent scan, written back under the cache's refresh lock (the guard across
     * servers; the in-JVM one is {@link ColdLoad}). Another server holding that lock means this one only scans.
     * Answers the scan, which is right even when the write-back fails.
     */
    private List<Entry> buildFromScan() {
        final String lockKey = CacheKeys.refreshLockKey(CacheKeys.ORG_TRIPS_LOADED);
        if (!cache.tryAcquireLock(lockKey, CacheKeys.REFRESH_LOCK_TTL)) {
            return scan();
        }
        try {
            final Snapshot before = snapshot();
            final List<Entry> entries = scan();
            try {
                apply(entries, before);
            } catch (final RuntimeException ex) {
                log.error("Trip index build failed", ex);
            }
            return entries;
        } finally {
            cache.releaseLock(lockKey);
        }
    }

    private void maybeScheduleRebuild(final String loadedAtRaw) {
        final Revalidator revalidator = new Revalidator(cache, softTtl, clock, ttlJitter);
        if (!softRevalidate || !revalidator.isSoftStale(loadedAtRaw)) {
            return;
        }
        revalidator.schedule(refreshing, CacheKeys.ORG_TRIPS_LOADED, CacheKeys.ORG_TRIPS_LOADED, "trip-index",
                this::rebuildIndexes);
    }

    private void rebuildIndexes() {
        // Snapshot BEFORE the load so a write-through landing during the scan is never undone.
        final Snapshot before = snapshot();
        apply(scan(), before);
    }

    /** The scan, without the trips that have no organization: such a row is listed nowhere, and logged. */
    private List<Entry> scan() {
        final List<Entry> kept = new ArrayList<>();
        for (final Entry entry : loader.get()) {
            if (hasOrg(entry)) {
                kept.add(entry);
            } else {
                log.error("Trip {} has no organization; the trip index lists it nowhere", entry.tripId());
            }
        }
        return kept;
    }

    /** Every org key as the snapshot saw it, and the registry epoch it was read under (null: the set had none). */
    private record Snapshot(String epoch, Map<String, Map<String, Double>> dates, Map<String, Set<String>> people) {
    }

    private Snapshot snapshot() {
        final Map<String, Map<String, Double>> dates = new HashMap<>();
        final Map<String, Set<String>> people = new HashMap<>();
        String epoch = null;
        for (final String member : cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS)) {
            if (member.startsWith(EPOCH_PREFIX)) {
                epoch = member;
            } else {
                dates.put(member, scoresOf(member));
                people.put(member, personEntriesOf(member));
            }
        }
        // No epoch is planted here: the scan that follows may fail, and a set holding a fresh epoch but not yet the
        // scanned orgs would be trusted, answering "no trips" for every org it does not name. apply() plants it.
        return new Snapshot(epoch, dates, people);
    }

    /** A set member, not a key of its own, so it goes exactly when the orgs set goes (a drop). */
    private String plantEpoch() {
        final String epoch = EPOCH_PREFIX + UUID.randomUUID();
        cache.addSetMembers(CacheKeys.ORG_TRIPS_ORGS, List.of(epoch));
        cache.expire(CacheKeys.ORG_TRIPS_ORGS, gcTtl);
        return epoch;
    }

    private void apply(final List<Entry> entries, final Snapshot snapshot) {
        final Map<String, List<Entry>> byOrg = new HashMap<>();
        for (final Entry entry : entries) {
            byOrg.computeIfAbsent(entry.orgId(), k -> new ArrayList<>()).add(entry);
        }
        // No epoch, or it is gone: the set was lost before the snapshot or dropped while the scan ran, and the scan
        // merges as onto an empty cache (an empty baseline, so a save that landed since is not overwritten by the
        // scan's copy).
        final boolean dropped = snapshot.epoch() == null
                || !cache.getSetMembers(CacheKeys.ORG_TRIPS_ORGS).contains(snapshot.epoch());
        final Set<String> orgs = new LinkedHashSet<>(byOrg.keySet());
        orgs.addAll(snapshot.dates().keySet());
        for (final String orgId : orgs) {
            mergeOrg(orgId, byOrg.getOrDefault(orgId, List.of()),
                    dropped ? Map.of() : snapshot.dates().getOrDefault(orgId, Map.of()),
                    dropped ? Set.of() : snapshot.people().getOrDefault(orgId, Set.of()));
        }
        final boolean orgsAdded = byOrg.isEmpty() || cache.addSetMembers(CacheKeys.ORG_TRIPS_ORGS, byOrg.keySet());
        if (dropped && orgsAdded) {
            // Only now, with every scanned org in the set, may readers trust it again. Without the orgs (a failed
            // add) no epoch goes in, so the next read rebuilds rather than trusting a set that names too few.
            plantEpoch();
        }
        cache.expire(CacheKeys.ORG_TRIPS_ORGS, gcTtl);
        for (final String orgId : orgs) {
            if (!byOrg.containsKey(orgId)) {
                retireIfEmpty(orgId);
            }
        }
        cache.putValue(CacheKeys.ORG_TRIPS_LOADED, String.valueOf(clock.get()), gcTtl);
    }

    /** Brings one org's two keys in line with the scan, entry by entry, only where unchanged since the snapshot. */
    private void mergeOrg(final String orgId, final List<Entry> scanned, final Map<String, Double> beforeDates,
            final Set<String> beforePeople) {
        final Map<String, Double> scannedDates = new HashMap<>();
        final Set<String> scannedPeople = new HashSet<>();
        for (final Entry entry : scanned) {
            scannedDates.put(entry.tripId(), (double) entry.endEpochMillis());
            scannedPeople.addAll(personEntries(entry.userIds(), entry.tripId()));
        }
        final String dateKey = CacheKeys.orgTripsByDate(orgId);
        final Map<String, Double> nowDates = scoresOf(orgId);
        final Map<String, Double> writes = new HashMap<>();
        for (final Map.Entry<String, Double> scannedDate : scannedDates.entrySet()) {
            final String tripId = scannedDate.getKey();
            if (Objects.equals(beforeDates.get(tripId), nowDates.get(tripId))) {
                writes.put(tripId, scannedDate.getValue());
            }
        }
        writes.put(SENTINEL, SENTINEL_SCORE);
        cache.addScoredEntries(dateKey, writes);
        final List<String> staleTrips = nowDates.keySet().stream()
                .filter(id -> !scannedDates.containsKey(id))
                .filter(id -> Objects.equals(beforeDates.get(id), nowDates.get(id)))
                .toList();
        cache.removeSortedSetEntries(dateKey, staleTrips);
        final String personKey = CacheKeys.orgTripsByPerson(orgId);
        final Set<String> nowPeople = personEntriesOf(orgId);
        final List<String> adds = new ArrayList<>(scannedPeople.stream()
                .filter(e -> beforePeople.contains(e) == nowPeople.contains(e))
                .toList());
        adds.add(PERSON_SENTINEL);
        cache.addSortedSetEntries(personKey, adds);
        cache.removeSortedSetEntries(personKey, nowPeople.stream()
                .filter(e -> !scannedPeople.contains(e) && beforePeople.contains(e))
                .toList());
        refreshExpiry(orgId);
    }

    /** The org's date index with its scores, the sentinel left out. */
    private Map<String, Double> scoresOf(final String orgId) {
        return withoutSentinel(cache.getScoredRange(
                CacheKeys.orgTripsByDate(orgId), NEG_INF, POS_INF, false, RECONCILE_FETCH_LIMIT));
    }

    /** The org's person index entries, the sentinel left out. */
    private Set<String> personEntriesOf(final String orgId) {
        final Set<String> entries = new HashSet<>(cache.getSortedSetByPrefix(
                CacheKeys.orgTripsByPerson(orgId), "", RECONCILE_FETCH_LIMIT));
        entries.remove(PERSON_SENTINEL);
        return entries;
    }

    private static Set<String> registeredOrgs(final Set<String> members) {
        final Set<String> orgs = new HashSet<>(members);
        orgs.removeIf(member -> member.startsWith(EPOCH_PREFIX));
        return orgs;
    }

    private static boolean hasOrg(final Entry entry) {
        return entry != null && entry.orgId() != null && !entry.orgId().isBlank();
    }

    private static Map<String, Double> withoutSentinel(final Map<String, Double> scores) {
        if (!scores.containsKey(SENTINEL)) {
            return scores;
        }
        final Map<String, Double> kept = new LinkedHashMap<>(scores);
        kept.remove(SENTINEL);
        return kept;
    }

    private static Map<String, Double> asUnscored(final List<String> ids) {
        final Map<String, Double> out = new LinkedHashMap<>();
        ids.forEach(id -> out.put(id, 0.0d));
        return out;
    }

    private static List<String> concat(final List<Map<String, Double>> parts) {
        final Set<String> ids = new LinkedHashSet<>();
        parts.forEach(part -> ids.addAll(part.keySet()));
        return List.copyOf(ids);
    }

    /**
     * The merge of several orgs' windows by score. Each org gave at most {@code limit}, so the first {@code limit}
     * of the merge are exactly the first {@code limit} across all of them, whatever the site's size.
     */
    private static List<String> mergeByScore(final List<Map<String, Double>> parts, final boolean reverse,
            final int limit) {
        // Copied, never the maps' own entries: a map may reuse one entry object as it iterates.
        final List<Map.Entry<String, Double>> all = new ArrayList<>();
        parts.forEach(part -> part.forEach((id, score) -> all.add(Map.entry(id, score))));
        final Comparator<Map.Entry<String, Double>> byScore = Map.Entry.<String, Double>comparingByValue()
                .thenComparing(Map.Entry.comparingByKey());
        return all.stream()
                .sorted(reverse ? byScore.reversed() : byScore)
                .map(Map.Entry::getKey)
                .distinct()
                .limit(limit > 0 ? limit : Long.MAX_VALUE)
                .toList();
    }

    private static List<String> personEntries(final Set<String> users, final String tripId) {
        return users.stream().map(u -> u + CacheKeys.SEARCH_SEPARATOR + tripId).toList();
    }

    private static List<String> stripPrefixes(final List<String> entries) {
        final List<String> ids = new ArrayList<>(entries.size());
        for (final String entry : entries) {
            final int sep = entry.indexOf(CacheKeys.SEARCH_SEPARATOR);
            if (sep >= 0 && sep + 1 < entry.length()) {
                ids.add(entry.substring(sep + 1));
            }
        }
        return ids;
    }

    private static List<String> byScore(
            final List<Entry> entries, final double min, final double max, final boolean reverse, final int limit) {
        final Comparator<Entry> byEnd = Comparator.comparingLong(Entry::endEpochMillis)
                .thenComparing(Entry::tripId);
        return entries.stream()
                .filter(e -> e.endEpochMillis() >= min && e.endEpochMillis() <= max)
                .sorted(reverse ? byEnd.reversed() : byEnd)
                .map(Entry::tripId)
                .limit(limit > 0 ? limit : Long.MAX_VALUE)
                .toList();
    }
}
