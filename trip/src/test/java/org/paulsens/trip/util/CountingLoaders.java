package org.paulsens.trip.util;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Cache loaders that count their calls, for tests asserting how often a cache went to "the database". Shared
 * because a dozen cache tests each spelled the same two-statement lambda, which the single-expression lambda
 * rule (checkstyle {@code blockLambda}) refuses.
 */
public final class CountingLoaders {

    private CountingLoaders() {
    }

    /** A supplier that counts each call in {@code calls}, then answers {@code answer}, read after the count. */
    public static <T> Supplier<T> supplier(final AtomicInteger calls, final Supplier<T> answer) {
        return () -> countThen(calls, answer);
    }

    /** A function that counts each call in {@code calls}, then answers {@code answer} for the key. */
    public static <K, V> Function<K, V> function(final AtomicInteger calls, final Function<K, V> answer) {
        return key -> countThen(calls, () -> answer.apply(key));
    }

    private static <T> T countThen(final AtomicInteger calls, final Supplier<T> answer) {
        calls.incrementAndGet();
        return answer.get();
    }
}
