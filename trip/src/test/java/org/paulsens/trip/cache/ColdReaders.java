package org.paulsens.trip.cache;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.paulsens.trip.util.TestWaits;

/**
 * Concurrent cold readers for the single-flight tests ({@link ColdLoad}): the load is held open until every reader
 * is parked, so "one load for all of them" is asserted with every reader genuinely waiting, not by timing.
 */
final class ColdReaders {
    private final CountDownLatch release = new CountDownLatch(1);

    /** A load that blocks until {@link #burst} releases it, then answers {@code rows}. */
    <T> Supplier<T> held(final Supplier<T> rows) {
        return () -> awaitThen(rows);
    }

    private <T> T awaitThen(final Supplier<T> rows) {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("never released");
            }
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
        return rows.get();
    }

    /** Runs {@code readers} reads at once, releases the held load once all of them wait, and answers their answers. */
    <R> List<R> burst(final int readers, final Supplier<R> read) throws InterruptedException {
        return burst(readers, read, ColdReaders::nothing);
    }

    /** As {@link #burst(int, Supplier)}, running {@code whileHeld} once every reader waits, before the release. */
    <R> List<R> burst(final int readers, final Supplier<R> read, final Runnable whileHeld)
            throws InterruptedException {
        final List<R> answers = new CopyOnWriteArrayList<>();
        final List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < readers; i++) {
            threads.add(Thread.ofVirtual().start(() -> answers.add(read.get())));
        }
        TestWaits.awaitTrue(() -> threads.stream().allMatch(ColdReaders::parked), "every reader waits");
        whileHeld.run();
        release.countDown();
        for (final Thread thread : threads) {
            thread.join();
        }
        return answers;
    }

    private static void nothing() {
        // No work while the load is held.
    }

    private static boolean parked(final Thread thread) {
        final Thread.State state = thread.getState();
        return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
    }
}
