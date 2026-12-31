package org.paulsens.trip.util;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.StructuredTaskScope;
import java.util.function.Function;

/**
 * Independent READS run side by side, for the work that walks every trip from an operator's machine. There a
 * round trip to the tables costs tens to hundreds of milliseconds, and a walk that asks one question after another
 * (every trip, a handful of reads each) spends most of its time waiting; the same reads at once take a fraction of
 * it. Never for a write: the order of writes is part of what a migration promises.
 *
 * <p>Each read runs on a virtual thread of one {@link StructuredTaskScope}, so a request context bound by the
 * caller is inherited and nothing outlives the call. At most {@code atOnce} of the given reads run together; what
 * one of them forks by itself (a trip's events, {@code Trip.getTripEvents}) is not counted, so callers keep
 * {@code atOnce} small for the sake of the store client's bounded connection pool.
 */
public final class ParallelReads {

    private ParallelReads() {
    }

    /**
     * {@code read} applied to every item, the answers in the items' order. The first read that fails fails the
     * whole call with that failure, loudly: an answer that is missing must never read as "nothing there".
     */
    public static <T, R> List<R> map(final List<T> items, final int atOnce, final Function<T, R> read) {
        final Semaphore slots = new Semaphore(atOnce);
        try (var scope = StructuredTaskScope.open()) {
            final List<StructuredTaskScope.Subtask<R>> tasks = new ArrayList<>(items.size());
            for (final T item : items) {
                tasks.add(scope.fork(() -> limited(slots, item, read)));
            }
            scope.join();
            final List<R> answers = new ArrayList<>(items.size());
            for (final StructuredTaskScope.Subtask<R> task : tasks) {
                answers.add(task.get());
            }
            return answers;
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while reading", ex);
        } catch (final StructuredTaskScope.FailedException ex) {
            throw failure(ex.getCause());
        }
    }

    private static <T, R> R limited(final Semaphore slots, final T item, final Function<T, R> read)
            throws InterruptedException {
        slots.acquire();
        try {
            return read.apply(item);
        } finally {
            slots.release();
        }
    }

    /** The read's own failure, as it was thrown; anything that is no runtime exception is wrapped. */
    private static RuntimeException failure(final Throwable cause) {
        return cause instanceof RuntimeException unchecked ? unchecked
                : new IllegalStateException("A read failed", cause);
    }
}
