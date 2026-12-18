package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;

/**
 * Read-through/write-through template for the "query by partition key" access shape (registrations by trip,
 * transactions by user, ...): one shared-cache hash per partition, field = entity id, value = entity JSON, plus a
 * {@link CacheKeys#LOADED_SENTINEL} field marking the hash as fully loaded from the database and
 * {@link CacheKeys#LOADED_AT} for soft stale-while-revalidate. Blocking since the virtual-threads port;
 * background refreshes run on spawned virtual threads.
 *
 * <p>Contract highlights:</p>
 * <ul>
 *     <li>Only a hash carrying the sentinel may answer "list all" or "not found". A hash without it may still hold
 *     valid write-through entries (read-your-writes across instances).</li>
 *     <li>Full loads <em>overlay</em> loader fields, then <em>reconcile-delete</em> entity fields that were present
 *     in a pre-load snapshot, are absent from the loader result, and still equal the snapshot value — so out-of-band
 *     Dynamo deletes heal on soft revalidate without wiping concurrent write-through of new or updated ids.</li>
 *     <li>After {@link CacheKeys#SOFT_TTL} from the last full load only (when {@code softRevalidate} is enabled),
 *     hits still return immediately and a background reload may run. Write-through does not refresh
 *     {@link CacheKeys#LOADED_AT}. Soft revalidate is read-triggered: idle keys can stay soft-stale until next
 *     access (admin clear for immediate reload). Disable soft revalidate when the cache is the sole store
 *     (local {@code InMemoryCacheClient} + empty FakeData loaders).</li>
 *     <li>{@link CacheKeys#GC_TTL} hard expire is hygiene for abandoned keys only.</li>
 *     <li>Duplicate background refreshes are safe by design (overlay + snapshot reconcile; {@code LOADED_AT} LWW).</li>
 *     <li>Cache failures never fail the operation: DynamoDB is the source of truth.</li>
 *     <li>With {@code singleFlight} (opt-in, 2026-12-17), the reads that find one partition cold in this JVM wait
 *     for ONE load of it ({@link ColdLoad}, one per partition) instead of each running the loader.</li>
 * </ul>
 *
 * @param <K> The entity id type (hash field).
 * @param <V> The entity type.
 */
@Slf4j
@Builder
public class PartitionCache<K, V> {
    private final CacheClient cache;
    /** Full cache-key prefix for a partition's hash, e.g. {@code t1:reg:} (partition id is appended). */
    private final String keyPrefix;
    /** Soft revalidate age; after this, hits still serve cache and may trigger background reload. */
    @Builder.Default
    private final Duration softTtl = CacheKeys.SOFT_TTL;
    /**
     * When false, never background-revalidate (used when the cache is the sole store, e.g. local InMemory +
     * empty FakeData loaders — soft revalidate would wipe seeded data after {@link #softTtl}).
     */
    @Builder.Default
    private final boolean softRevalidate = true;
    /** Idle hygiene TTL applied after successful full loads and write-through. */
    @Builder.Default
    private final Duration gcTtl = CacheKeys.GC_TTL;
    /**
     * The hygiene TTL of a partition a load found EMPTY: that answer is a "not found", and when partition names come
     * from callers (the media albums: a photo key names its trip) a made-up name must not cost a key for the whole
     * {@link #gcTtl}. The media albums use {@link CacheKeys#MISS_GC_TTL}, as {@code PointCache} does for its misses;
     * the first write-through gives the partition {@link #gcTtl} again. Null (the default) is {@link #gcTtl}.
     */
    private final Duration emptyGcTtl;
    /** Extracts the entity id used as the hash field. */
    private final Function<V, K> idGetter;
    /** Renders the entity id as a hash field name. */
    private final Function<K, String> idFormatter;
    /** Serializes an entity to its cache JSON; must return null (never throw) on failure. */
    private final Function<V, String> serializer;
    /** Parses cache JSON back to an entity; must return null (never throw) on failure. */
    private final Function<String, V> deserializer;
    /** Caller-visible ordering of {@link #getAll}. */
    private final Comparator<V> order;
    /** Injectable clock for tests (epoch millis). */
    @Builder.Default
    private final Supplier<Long> clock = System::currentTimeMillis;
    /** Injectable jitter source in [0,1) for tests; production uses {@link Revalidator#randomJitter()}. */
    @Builder.Default
    private final Supplier<Double> ttlJitter = Revalidator::randomJitter;

    /**
     * Whether the reads that find a partition cold share one load of it in this JVM. Off by default: the media
     * albums turn it on (a cold album after a deploy or a Clear caches is read by every visitor of its page at
     * once), and the other users keep the behavior their tests pin. One {@link ColdLoad} per partition, never one
     * shared or striped: a reader may reuse a finished load's rows, which must be rows of ITS partition.
     */
    @Builder.Default
    private final boolean singleFlight = false;

    /** In-process single-flight for background refresh (complements distributed locks). */
    private final ConcurrentHashMap<String, Boolean> refreshing = new ConcurrentHashMap<>();
    /**
     * The cold-load single-flight of each partition key being read cold in this JVM ({@link #singleFlight}), held
     * only while a reader holds or waits for it ({@link #sharedColdLoad}).
     */
    private final ConcurrentHashMap<String, ColdLoad<List<V>>> coldLoads = new ConcurrentHashMap<>();

    /**
     * Returns every entity in the partition, loading (and caching) from the database on a cache miss.
     *
     * @param partition The partition id (appended to the key prefix).
     * @param loader    Runs the database query; its result list must already be filtered as callers expect.
     */
    public List<V> getAll(final String partition, final Supplier<List<V>> loader) {
        final String key = keyPrefix + partition;
        final Map<String, String> hash = cache.getHash(key);
        if (!hash.containsKey(CacheKeys.LOADED_SENTINEL)) {
            return singleFlight ? sharedColdLoad(key, loader) : loadAndMerge(key, loader);
        }
        maybeScheduleRefresh(key, hash.get(CacheKeys.LOADED_AT), loader);
        return toValues(hash);
    }

    /**
     * The ids (hash fields) the partition holds now, loaded or not: no meta field, no load. For a loader that must
     * not lose a row its own source has not caught up with yet (the media albums' index query): it reads these
     * AFTER the load's snapshot, so every row the snapshot holds is offered to it.
     */
    public Set<String> cachedIds(final String partition) {
        final Set<String> ids = new HashSet<>(cache.getHash(keyPrefix + partition).keySet());
        ids.removeIf(PartitionCache::isMetaField);
        return ids;
    }

    /**
     * A cold read through the partition's single-flight, which is dropped again once no reader holds or waits for it:
     * a partition name can come from anyone (a photo key names its trip), and a map that kept one per name ever read
     * would grow without bound. A reader that took the instance just before the drop loads on its own, beside the
     * next reader's new one: one extra load, never another partition's rows (each instance only ever loads its own).
     */
    private List<V> sharedColdLoad(final String key, final Supplier<List<V>> loader) {
        try {
            return coldLoads.computeIfAbsent(key, k -> new ColdLoad<>())
                    .read(() -> loadedValues(key), () -> loadAndMerge(key, loader), Function.identity());
        } finally {
            coldLoads.computeIfPresent(key, (k, load) -> load.idle() ? null : load);
        }
    }

    /** How many partitions have a single-flight in this JVM now: a test's view of the pruning. */
    int coldLoadsHeld() {
        return coldLoads.size();
    }

    /** A partition's rows when a load has left it loaded; null while it is still cold (the {@link ColdLoad} probe). */
    private List<V> loadedValues(final String key) {
        final Map<String, String> hash = cache.getHash(key);
        return hash.containsKey(CacheKeys.LOADED_SENTINEL) ? toValues(hash) : null;
    }

    /** A write to the partition: a cold load it overlaps no longer stands for it, so no waiter may reuse its rows. */
    private void forgetColdLoad(final String key) {
        final ColdLoad<List<V>> load = coldLoads.get(key);
        if (load != null) {
            load.forget();
        }
    }

    /**
     * Returns one entity by id. A loaded hash answers both hits and authoritative "not found" without blocking on
     * the database; an unloaded hash can still answer a hit from a write-through entry.
     */
    public Optional<V> getOne(final String partition, final K id, final Supplier<List<V>> loader) {
        final String key = keyPrefix + partition;
        final String field = idFormatter.apply(id);
        final Map<String, String> found =
                cache.getHashFields(key, List.of(CacheKeys.LOADED_SENTINEL, CacheKeys.LOADED_AT, field));
        final boolean loaded = found.containsKey(CacheKeys.LOADED_SENTINEL);
        if (loaded) {
            maybeScheduleRefresh(key, found.get(CacheKeys.LOADED_AT), loader);
        }
        final String json = found.get(field);
        if (json != null) {
            final V value = deserializer.apply(json);
            if (value != null) {
                return Optional.of(value);
            }
        }
        if (loaded) {
            return Optional.empty();
        }
        return findById(getAll(partition, loader), id);
    }

    private Optional<V> findById(final List<V> list, final K id) {
        return list.stream().filter(value -> id.equals(idGetter.apply(value))).findAny();
    }

    /** Writes one entity through to the cache (call only after the database write succeeded). */
    public boolean put(final String partition, final V value) {
        final String key = keyPrefix + partition;
        forgetColdLoad(key);
        final String json = serializer.apply(value);
        if (json == null) {
            return invalidate(partition);
        }
        final String field = idFormatter.apply(idGetter.apply(value));
        afterWriteThrough(key, cache.putHashField(key, field, json));
        return true;
    }

    /** Removes one entity from the cache (soft-deletes that callers filter out). */
    public boolean remove(final String partition, final K id) {
        final String key = keyPrefix + partition;
        forgetColdLoad(key);
        return afterWriteThrough(key, cache.removeHashField(key, idFormatter.apply(id)));
    }

    /** Drops the partition's hash entirely (next read reloads from the database). */
    public boolean invalidate(final String partition) {
        forgetColdLoad(keyPrefix + partition);
        return cache.removeKey(keyPrefix + partition);
    }

    private boolean afterWriteThrough(final String key, final boolean ok) {
        if (!ok) {
            return recover(key);
        }
        // Slide GC idle clock only — does not update LOADED_AT (soft revalidate age).
        cache.expire(key, gcTtl);
        return true;
    }

    private void maybeScheduleRefresh(final String key, final String loadedAtRaw, final Supplier<List<V>> loader) {
        final Revalidator revalidator = new Revalidator(cache, softTtl, clock, ttlJitter);
        if (!softRevalidate || !revalidator.isSoftStale(loadedAtRaw)) {
            return;
        }
        // Duplicate refreshes after lock TTL are safe: overlay + snapshot reconcile; LOADED_AT is LWW.
        revalidator.schedule(refreshing, key, key, "partition", () -> loadAndMerge(key, loader));
    }

    private List<V> loadAndMerge(final String key, final Supplier<List<V>> loader) {
        // Snapshot before Dynamo so concurrent write-through of new fields is not reconcile-deleted.
        // Reconcile-delete only when the hash was already fully loaded (sentinel present); a first load over
        // write-through-only fields must overlay without HDEL (local FakeData / empty scan must not wipe cache).
        final Snapshot snapshot = markedSnapshot(key);
        return mergeLoaderResult(key, loader.get(), snapshot);
    }

    private Map<String, String> entitySnapshot(final Map<String, String> hash) {
        final Map<String, String> snapshot = new HashMap<>();
        for (final Map.Entry<String, String> entry : hash.entrySet()) {
            if (!isMetaField(entry.getKey())) {
                snapshot.put(entry.getKey(), entry.getValue());
            }
        }
        return snapshot;
    }

    private static boolean isMetaField(final String field) {
        return CacheKeys.LOADED_SENTINEL.equals(field) || CacheKeys.LOADED_AT.equals(field)
                || field.startsWith(LOAD_MARK_PREFIX);
    }

    /**
     * Prefix of the field a COLD load plants (prefix plus a fresh id) before it reads the store, so a drop of the
     * whole key during that load can be told from single rows going away (see {@link #droppedDuringLoad}). A
     * loaded hash needs none: its sentinel is the tell. Meta, so no reader takes it for a row. It is never removed:
     * it goes when the key goes, which is the event it exists to show, like {@code PartitionScanCache}'s epoch.
     */
    static final String LOAD_MARK_PREFIX = "__load_mark__:";

    /** What a load compares against: the mark field it relies on (null when none), and the hash as it read it. */
    private record Snapshot(String mark, Map<String, String> fields) {
    }

    /**
     * The snapshot a load compares against. For a COLD load over written-through rows the hash must hold a mark
     * BEFORE the snapshot is read: a drop before the mark landed is then already in the snapshot (it holds no
     * rows, or no mark), and a drop after it removes the mark, which is the tell. Snapshotting first and marking
     * after let a drop in between recreate the key holding only the mark, which looked like no drop at all while
     * the snapshot still held the vanished rows.
     */
    private Snapshot markedSnapshot(final String key) {
        final Map<String, String> first = cache.getHash(key);
        if (first.containsKey(CacheKeys.LOADED_SENTINEL) || first.isEmpty()) {
            // Loaded: the sentinel tells a drop. Empty: nothing in it can be mistaken for a removed row.
            return new Snapshot(null, first);
        }
        // A mark already there (another cold load's, running or failed) is reused, as PartitionScanCache reuses
        // its epoch: a drop takes it with every load relying on it, and nothing short of a drop removes it, so
        // no load has to clean one up. One shared field COMPARED BY VALUE was the bug this replaced: a second
        // load overwrote it, the first read that as a drop, and its merge onto an empty baseline put back a row
        // removed during the load.
        final Optional<String> existing = first.keySet().stream()
                .filter(field -> field.startsWith(LOAD_MARK_PREFIX)).findAny();
        if (existing.isPresent()) {
            return new Snapshot(existing.get(), first);
        }
        // A fresh id rather than one fixed name: two loads planting at once each find their own field afterward.
        final String mark = LOAD_MARK_PREFIX + UUID.randomUUID();
        if (!cache.putHashFields(key, Map.of(mark, "1"))) {
            return new Snapshot(null, first);
        }
        // A load that fails after the mark must not leave a key that never expires.
        cache.expire(key, gcTtl);
        return new Snapshot(mark, cache.getHash(key));
    }

    private List<V> mergeLoaderResult(final String key, final List<V> list, final Snapshot snapshot) {
        // Read again AFTER the load: a field that is no longer what the pre-load snapshot saw was written
        // through (or removed) while the eventually consistent load ran, so the cache's copy is the newer one
        // and the loader's must not replace it. Until 2026-11 the overlay was unconditional, and a save that
        // triggered its own reload (its Cached.NO read is the stale hit) had its write put back.
        final Map<String, String> postHash = cache.getHash(key);
        final Map<String, String> preHash =
                droppedDuringLoad(snapshot, postHash) ? Map.of() : snapshot.fields();
        final boolean wasFullyLoaded = preHash.containsKey(CacheKeys.LOADED_SENTINEL);
        final Map<String, String> preSnapshot = wasFullyLoaded ? entitySnapshot(preHash) : Map.of();
        final Map<String, String> fields = new HashMap<>();
        fields.put(CacheKeys.LOADED_SENTINEL, CacheKeys.LOADED_VALUE);
        fields.put(CacheKeys.LOADED_AT, String.valueOf(clock.get()));
        final Map<String, String> loaderFields = new HashMap<>();
        for (final V value : list) {
            final String json = serializer.apply(value);
            if (json != null) {
                final String field = idFormatter.apply(idGetter.apply(value));
                if (Objects.equals(preHash.get(field), postHash.get(field))) {
                    fields.put(field, json);
                }
                loaderFields.put(field, json);
            }
        }
        boolean ok = cache.putHashFields(key, fields);
        if (ok) {
            ok = maybeReconcileDeletes(key, wasFullyLoaded, preSnapshot, loaderFields);
        } else {
            cache.removeKey(key);
        }
        if (!ok) {
            return sorted(list);
        }
        final Map<String, String> merged = cache.getHash(key);
        final boolean empty = merged.keySet().stream().allMatch(PartitionCache::isMetaField);
        cache.expire(key, empty && emptyGcTtl != null ? emptyGcTtl : gcTtl);
        return merged.containsKey(CacheKeys.LOADED_SENTINEL) ? toValues(merged) : sorted(list);
    }

    /**
     * Whether the whole key went away while the loader ran: a failed write-through's {@link #recover}, an
     * {@link #invalidate}, the admin Clear caches. Every field is then missing, which the per-field compare
     * would read as "each of these rows was removed during the load": it would skip them all and still mark
     * the partition loaded, an authoritative "nothing here" until the soft TTL. The sentinel is the tell (no
     * single-row removal touches it), and for a cold load over write-through-only rows the
     * {@link #LOAD_MARK_PREFIX} field it relies on is. The load is then merged as the cold load it has become:
     * onto an empty snapshot, so every loader row is put unless a write-through has already landed in its field.
     */
    private static boolean droppedDuringLoad(final Snapshot snapshot, final Map<String, String> now) {
        final Map<String, String> before = snapshot.fields();
        // The mark this load relies on, by name: gone means the key was dropped, whatever marks other loads
        // planted since.
        return before.containsKey(CacheKeys.LOADED_SENTINEL) && !now.containsKey(CacheKeys.LOADED_SENTINEL)
                || snapshot.mark() != null && before.containsKey(snapshot.mark()) && !now.containsKey(snapshot.mark());
    }

    private boolean maybeReconcileDeletes(
            final String key,
            final boolean wasFullyLoaded,
            final Map<String, String> preSnapshot,
            final Map<String, String> loaderFields) {
        if (!wasFullyLoaded) {
            return true;
        }
        return reconcileDeletes(key, preSnapshot, loaderFields);
    }

    /**
     * HDEL entity fields that were in the pre-load snapshot, are absent from the loader result, and still hold the
     * snapshot value (so concurrent write-through of the same id is not deleted).
     */
    private boolean reconcileDeletes(
            final String key,
            final Map<String, String> preSnapshot,
            final Map<String, String> loaderFields) {
        final List<String> candidates = new ArrayList<>();
        for (final String field : preSnapshot.keySet()) {
            if (!loaderFields.containsKey(field)) {
                candidates.add(field);
            }
        }
        if (candidates.isEmpty()) {
            return true;
        }
        final Map<String, String> current = cache.getHashFields(key, candidates);
        for (final String field : candidates) {
            final String cur = current.get(field);
            if (cur != null && Objects.equals(preSnapshot.get(field), cur)) {
                cache.removeHashField(key, field);
            }
        }
        return true;
    }

    private List<V> toValues(final Map<String, String> hash) {
        final List<V> result = new ArrayList<>(hash.size());
        for (final Map.Entry<String, String> entry : hash.entrySet()) {
            appendEntityField(entry.getKey(), entry.getValue(), result);
        }
        result.sort(order);
        return result;
    }

    private void appendEntityField(final String field, final String json, final List<V> result) {
        if (isMetaField(field)) {
            return;
        }
        final V value = deserializer.apply(json);
        if (value != null) {
            result.add(value);
        }
    }

    private List<V> sorted(final List<V> list) {
        final List<V> result = new ArrayList<>(list);
        result.sort(order);
        return result;
    }

    private boolean recover(final String key) {
        log.error("Cache write-through failed for '{}'; dropping the key as a precaution.", key);
        cache.removeKey(key);
        // Always true, faithfully: a cache-side failure never fails the operation (DynamoDB already has it).
        return true;
    }
}
