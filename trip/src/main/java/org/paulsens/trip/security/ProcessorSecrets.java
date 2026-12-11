package org.paulsens.trip.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.util.Env;
import org.paulsens.trip.util.TripThreads;

/**
 * Payment-processor API secrets: ONE Secrets Manager secret holding a JSON object keyed by
 * {@code PaymentProcessorConfig} id, each value a map of that processor's secret fields
 * (e.g. {@code {"<configId>": {"clientSecret": "...", "clientSecretSandbox": "..."}}}).
 *
 * <p>One secret rather than one per config: flat $0.40/mo, a single IAM grant, and org admins can paste
 * credentials through the UI (the task role gets Get + Put on exactly this ARN). Secrets stay OUT of
 * DynamoDB so table readers -- console browsing, PITR snapshots, ops scripts, future analytics grants --
 * never see credential material.
 *
 * <p>Resolution follows {@link Pepper}: sysprop {@value #SECRET_PROP} / env {@value #SECRET_ENV} names the
 * hand-created secret; local mode uses a process-local map (no AWS from tests or laptops, ever). Reads are
 * cached briefly ({@value #CACHE_TTL_MILLIS}ms) -- payment starts are rare and rotation must not need a
 * restart. Stale-while-revalidate: a read that finds the map older than that is answered from it and starts ONE
 * background read of the store (single-flight by a compare-and-set on the stamp, which also paces a failing store
 * to one attempt per TTL), so no payment start waits on Secrets Manager -- the cost is that the first read after a
 * quiet spell still sees the old map. Only a store never read successfully is read INLINE: an empty map is not an
 * old answer but no answer. Writes are read-merge-write; concurrent admin writes are last-write-wins,
 * acceptable for a rare hand-operated action (deliberately NOT guarded with a cache lock:
 * {@code NoopCacheClient} grants every lock, so a lock here would be theater in one deployment mode).
 *
 * <p>A write replaces the WHOLE secret, so it merges into what the store holds NOW, read for that write, and
 * is refused when that read fails. It used to merge into the cached map, which a failed first read (or a
 * hand-edit that broke the JSON) leaves EMPTY: one organization saving its keys then erased every other
 * organization's. The cache is one immutable map swapped in a single assignment, so a reader never sees the
 * half-filled map a clear-then-fill refresh exposed. A background read installs its map under the same lock as
 * {@link #put}, so a read begun before a write can never put the pre-write map back over it.
 */
@Slf4j
public final class ProcessorSecrets {
    static final String SECRET_PROP = "trip.payment.secret";
    static final String SECRET_ENV = "TRIP_PAYMENT_SECRET";
    static final long CACHE_TTL_MILLIS = 60_000L;
    /**
     * Past this age the values are re-read on the caller's thread, not in the background. Payment starts are rare, so
     * the first one after a quiet spell would otherwise be answered with whatever was read before it: after a
     * credential rotated by hand, the OLD credentials, possibly another account's. Between the TTL and this, a stale
     * read is served at once and refreshed behind it.
     */
    static final long MAX_STALE_MILLIS = 5 * CACHE_TTL_MILLIS;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicReference<ProcessorSecrets> INSTANCE = new AtomicReference<>();

    /** Local-mode (and test) storage; also the write-through cache in AWS mode. Immutable; swapped whole. */
    private volatile Map<String, Map<String, String>> current = Map.of();
    /** When the store was last read (or attempted) or written: the TTL and the single-flight stamp. */
    private final AtomicLong loadedAt = new AtomicLong();
    /** Whether a read or a write of the store has ever succeeded: until then, a read goes to the store inline. */
    private volatile boolean everLoaded;
    /** When a read or a write of the store last SUCCEEDED: what {@link #MAX_STALE_MILLIS} is measured from. */
    private volatile long loadedOkAt;
    private final Store store;
    private final Supplier<Long> clock;
    private final Consumer<Runnable> spawner;

    public static ProcessorSecrets getInstance() {
        return INSTANCE.updateAndGet(
                existing -> (existing != null) ? existing
                        : create(LocalMode.isLocal(), Env.setting(SECRET_PROP, SECRET_ENV)));
    }

    /** Package-private so the resolution ladder is testable (LocalMode is fixed for a test JVM). */
    static ProcessorSecrets create(final boolean local, final String secretId) {
        if (local) {
            return new ProcessorSecrets(null);
        }
        if (secretId == null) {
            log.error("No payment secret configured ({} / {} unset); processor credentials will be "
                    + "unavailable until it is set.", SECRET_PROP, SECRET_ENV);
            return new ProcessorSecrets(null);
        }
        return new ProcessorSecrets(new SecretsManagerReader(secretId, null));
    }

    /** Test seam: hand in a fake {@link Store} (or null for pure in-memory). */
    ProcessorSecrets(final Store store) {
        this(store, System::currentTimeMillis, ProcessorSecrets::spawn);
    }

    /** Test seam: a clock, and a spawner a test can hold a background read back with. */
    ProcessorSecrets(final Store store, final Supplier<Long> clock, final Consumer<Runnable> spawner) {
        this.store = store;
        this.clock = clock;
        this.spawner = spawner;
    }

    /** The secret fields for this config id; empty map when none are stored. Never null. */
    public Map<String, String> get(final String configId) {
        refreshIfStale();
        final Map<String, String> found = current.get(configId);
        return (found == null) ? Map.of() : found;
    }

    public boolean hasSecret(final String configId, final String field) {
        final String value = get(configId).get(field);
        return value != null && !value.isBlank();
    }

    /**
     * Merges these fields into the config's secret map (blank values DELETE the field) and persists. Returns
     * false when the backing store could not be read first or rejected the write -- the caller must surface
     * that, silently losing a pasted credential is the worst outcome available here, short of losing everyone
     * else's.
     */
    public synchronized boolean put(final String configId, final Map<String, String> fields) {
        final Map<String, Map<String, String>> stored = (store == null) ? current : readStoreForWrite();
        if (stored == null) {
            return false;
        }
        final Map<String, String> merged = new HashMap<>(stored.getOrDefault(configId, Map.of()));
        for (final Map.Entry<String, String> field : fields.entrySet()) {
            if (field.getValue() == null || field.getValue().isBlank()) {
                merged.remove(field.getKey());
            } else {
                merged.put(field.getKey(), field.getValue().trim());
            }
        }
        final Map<String, Map<String, String>> snapshot = new HashMap<>(stored);
        if (merged.isEmpty()) {
            snapshot.remove(configId);
        } else {
            snapshot.put(configId, Map.copyOf(merged));
        }
        if (store != null && !writeStore(snapshot)) {
            return false;
        }
        current = Map.copyOf(snapshot);
        loadedAt.set(clock.get());
        loadedOkAt = clock.get();
        everLoaded = true;
        return true;
    }

    /** What the store holds right now, or null (logged) when it cannot be read or is not the expected JSON. */
    private Map<String, Map<String, String>> readStoreForWrite() {
        try {
            return parse(store.read());
        } catch (final RuntimeException ex) {
            log.error("Payment secrets could not be read, so nothing was written: a write replaces the whole "
                    + "secret and would have erased every entry this read did not return", ex);
            return null;
        }
    }

    private void refreshIfStale() {
        if (store == null) {
            return;
        }
        final long last = loadedAt.get();
        final long now = clock.get();
        if (now - last < CACHE_TTL_MILLIS) {
            return;
        }
        if (!everLoaded) {
            loadInline();
        } else if (now - loadedOkAt >= MAX_STALE_MILLIS) {
            loadTooStale();
        } else if (loadedAt.compareAndSet(last, now)) {
            startRefresh();
        }
    }

    /**
     * Too old to serve ({@link #MAX_STALE_MILLIS}): re-read on the caller's thread, and concurrent callers wait for
     * it. A read that fails keeps the last values (a store blip must not fail a payment) and is not retried before
     * the TTL, so a store that is down is still read once per TTL, not once per caller.
     */
    private synchronized void loadTooStale() {
        final long now = clock.get();
        if (now - loadedOkAt < MAX_STALE_MILLIS || now - loadedAt.get() < CACHE_TTL_MILLIS) {
            return;
        }
        loadedAt.set(now);
        reload();
    }

    /**
     * The cold read, on the caller's thread: concurrent callers wait for it rather than answering from an empty
     * map, and a failed one is not retried before the TTL, so a store that is down is not read once per caller.
     */
    private synchronized void loadInline() {
        final long now = clock.get();
        if (everLoaded || now - loadedAt.get() < CACHE_TTL_MILLIS) {
            return;
        }
        loadedAt.set(now);
        reload();
    }

    private void startRefresh() {
        try {
            spawner.accept(this::reload);
        } catch (final RuntimeException ex) {
            // The stamp already moved, so the next attempt comes a TTL later: the same pace as a failed read.
            log.error("Unable to start a payment secrets refresh; serving cached values", ex);
        }
    }

    /**
     * Reads the store now, on the caller's thread; false when it could not be read. {@link #get} answers an empty
     * map for a store it cannot read, which a one-shot tool (the key-set migration) must not mistake for "nothing
     * stored": it calls this first and stops on false. Always true with no store (local mode).
     */
    public boolean readNow() {
        return store == null || readInline();
    }

    /** {@link #readNow}'s read, under the instance lock like every other read (a public method may not hold it). */
    private synchronized boolean readInline() {
        loadedAt.set(clock.get());
        return reload();
    }

    /** One read of the store into the map, under {@link #put}'s lock so the two never interleave. */
    private synchronized boolean reload() {
        try {
            current = parse(store.read());
            loadedOkAt = clock.get();
            everLoaded = true;
            return true;
        } catch (final RuntimeException ex) {
            // Keep serving the last-known values: a transient Secrets Manager blip must not fail a payment
            // that yesterday's credentials would have served.
            log.error("Unable to refresh payment secrets; serving cached values", ex);
            return false;
        }
    }

    /** The production spawner: a background thread, under the system's identity (nobody asked for it). */
    private static void spawn(final Runnable task) {
        TripThreads.startAs(AuditActor.system(), task);
    }

    private boolean writeStore(final Map<String, Map<String, String>> snapshot) {
        try {
            store.write(MAPPER.writeValueAsString(snapshot));
            return true;
        } catch (final RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.error("Unable to write payment secrets", ex);
            return false;
        }
    }

    private static Map<String, Map<String, String>> parse(final String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            final Map<String, Map<String, String>> parsed =
                    MAPPER.readValue(json, new TypeReference<Map<String, Map<String, String>>>() { });
            final Map<String, Map<String, String>> frozen = new HashMap<>();
            parsed.forEach((configId, fields) -> frozen.put(configId, Map.copyOf(fields)));
            return Map.copyOf(frozen);
        } catch (final java.io.IOException | RuntimeException ex) {
            throw new IllegalStateException("Payment secret is not the expected JSON object shape", ex);
        }
    }

    /** The persistence behind the map: Secrets Manager in AWS, absent in local mode, fake in tests. */
    interface Store {
        String read();
        void write(String json);
    }
}
