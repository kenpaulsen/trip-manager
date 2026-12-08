package org.paulsens.trip.cache;

import java.util.concurrent.ConcurrentHashMap;

/**
 * A cached "not found": {@code "<epochMillis>|"}, the {@link PointCache} envelope with nothing after the bar. Without
 * one, every read of a row that does not exist (a trip with no budget, a mail address no person has) went to
 * DynamoDB, every time. A real cached value is JSON and starts with <code>'{'</code>, so it is never mistaken for a
 * marker.
 *
 * <p>A marker is written only where it cannot overwrite a write-through ({@link CacheClient#putValueIfAbsent}): the
 * database read that found nothing may have raced a save, and a plain set would hide the saved row. Freshness is the
 * same stale-while-revalidate as every other cached value, on the shorter {@link CacheKeys#MISS_SOFT_TTL}.</p>
 */
public final class AbsentMarker {

    private AbsentMarker() {
    }

    /** The marker for "looked up at {@code epochMillis} and not found". */
    public static String at(final long epochMillis) {
        return epochMillis + "|";
    }

    /** The marker stamped now. */
    public static String now() {
        return at(System.currentTimeMillis());
    }

    /** Whether a cached raw value is a marker rather than a value. */
    public static boolean is(final String raw) {
        return loadedAt(raw) > 0;
    }

    /** The marker's stamp, or 0 when {@code raw} is not a marker. */
    public static long loadedAt(final String raw) {
        if (raw == null || raw.length() < 2 || raw.charAt(raw.length() - 1) != '|') {
            return 0L;
        }
        try {
            return Long.parseLong(raw.substring(0, raw.length() - 1));
        } catch (final NumberFormatException ex) {
            return 0L;
        }
    }

    /**
     * Schedules {@code reload} in the background when the marker {@code raw} is past {@link CacheKeys#MISS_SOFT_TTL},
     * through the same gates as every other soft revalidate (per-key dedup in {@code refreshing}, the global permit
     * cap, the distributed lock on {@code dataKey}). The caller has already answered "absent" and does not wait.
     * The reload must replace the marker only while it is still {@code raw}: a save may have landed since.
     */
    public static void refreshIfStale(final CacheClient cache, final ConcurrentHashMap<String, Boolean> refreshing,
            final String dedupKey, final String dataKey, final String raw, final Runnable reload) {
        final Revalidator revalidator = new Revalidator(cache, CacheKeys.MISS_SOFT_TTL, System::currentTimeMillis,
                Revalidator::randomJitter);
        if (revalidator.isSoftStale(loadedAt(raw))) {
            revalidator.schedule(refreshing, dedupKey, dataKey, "absent", reload);
        }
    }
}
