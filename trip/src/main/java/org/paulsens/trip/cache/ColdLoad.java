package org.paulsens.trip.cache;

import java.lang.ref.SoftReference;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * In-JVM single-flight for a whole-table cache's COLD load ({@link PartitionScanCache}, {@link TripIndex}): the
 * reads that find the cache cold together wait for ONE scan instead of each running their own. After a deploy, the
 * admin Clear caches or a {@code TRIP}-scope clear, every request of the first second found the marker missing and
 * scanned the table itself (twenty concurrent reads, twenty scans; measured 2026-12-17), each a strongly consistent
 * scan. The people search's index has done this since 2026-11-24 ({@code SearchIndex.freshLoad},
 * {@code docs/caching.md}).
 *
 * <p>Deliberately a JVM lock, never the cache's distributed lock: {@code NoopCacheClient} grants every lock, so a
 * cache lock excludes nobody when the cache is off ({@code docs/caching.md}, "Gotchas"). The cache's own lock still
 * guards the WRITE-back across servers, inside the load, exactly as before.
 *
 * <p>A reader that waited answers, in this order: from the CACHE, when the load it waited on left it warm (the
 * normal case: the cache's answer includes any write-through since the load); else from that load's rows, when one
 * finished while it waited and nothing was written since ({@link #forget}): the cache's writes failed or the cache
 * is off; else it loads itself. A wait longer than {@link #WAIT} gives up and loads on its own, as every reader did
 * before, so a scan that hangs never lines the requests up behind it. A load that FAILED is published too: a
 * reader that waited on it fails with it instead of retrying the scan under the lock, one reader after another
 * (a throttled scan failing in 3 s would otherwise fail the twentieth reader only after its full wait).
 *
 * @param <T> what one load produces (the scanned rows).
 */
final class ColdLoad<T> {
    /** How long a cold reader waits for the load in flight before it scans on its own. */
    static final Duration WAIT = Duration.ofSeconds(10);

    private final ReentrantLock lock = new ReentrantLock();
    private final Duration wait;
    /** Loads finished so far: a reader reuses only a load that finished after it began to wait. */
    private final AtomicLong finished = new AtomicLong();
    /** Writes so far ({@link #forget}): a load that a write overlapped publishes nothing for reuse. */
    private long writes;
    /** Guards {@link #writes} and {@link #last} together, so a write can never land between check and publish. */
    private final Object publishing = new Object();
    /** The last load's rows. Soft: a big table nobody waits on may be reclaimed (the next reader just scans). */
    private volatile SoftReference<Done<T>> last = new SoftReference<>(null);

    /** A finished load: its rows, or the failure every reader that waited on it fails with. */
    private record Done<T>(long sequence, T rows, RuntimeException failure) {
        T rowsOrThrow() {
            if (failure != null) {
                throw failure;
            }
            return rows;
        }
    }

    ColdLoad() {
        this(WAIT);
    }

    /** With the wait given: a test's, short. */
    ColdLoad(final Duration wait) {
        this.wait = wait;
    }

    /**
     * One cold read.
     *
     * @param cached the cache's own answer once the wait is over, or null while it is still cold
     * @param load the scan and its write-back into the cache
     * @param answer this reader's answer from a load's rows
     */
    <R> R read(final Supplier<R> cached, final Supplier<T> load, final Function<T, R> answer) {
        final long seen = finished.get();
        if (!acquire()) {
            return answer.apply(load.get());
        }
        try {
            final R warm = cached.get();
            if (warm != null) {
                return warm;
            }
            final Done<T> done = last.get();
            if (done != null && done.sequence() > seen) {
                return answer.apply(done.rowsOrThrow());
            }
            final long writesBefore = writesSoFar();
            final T rows = loadOrPublishFailure(load);
            publish(writesBefore, rows);
            return answer.apply(rows);
        } finally {
            lock.unlock();
        }
    }

    private T loadOrPublishFailure(final Supplier<T> load) {
        try {
            return load.get();
        } catch (final RuntimeException ex) {
            // Whatever was written meanwhile, the readers waiting on THIS load learn that it failed.
            synchronized (publishing) {
                last = new SoftReference<>(new Done<>(finished.incrementAndGet(), null, ex));
            }
            throw ex;
        }
    }

    /** Whether no reader is loading or waiting: the moment its owner may drop it (one per partition). */
    boolean idle() {
        return !lock.isLocked() && !lock.hasQueuedThreads();
    }

    /** A write since the last load: its rows no longer stand for the table, so no waiter may reuse them. */
    void forget() {
        synchronized (publishing) {
            writes++;
            last = new SoftReference<>(null);
        }
    }

    private long writesSoFar() {
        synchronized (publishing) {
            return writes;
        }
    }

    /** Offers a load's rows to the readers waiting on it, unless a write overlapped the load. */
    private void publish(final long writesBefore, final T rows) {
        synchronized (publishing) {
            if (writes == writesBefore) {
                last = new SoftReference<>(new Done<>(finished.incrementAndGet(), rows, null));
            }
        }
    }

    private boolean acquire() {
        try {
            return lock.tryLock(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
