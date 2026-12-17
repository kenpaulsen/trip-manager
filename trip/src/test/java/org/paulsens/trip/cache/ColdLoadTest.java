package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The cold load is single-flight in the JVM: after a deploy or a cache clear, twenty requests that found a scan cache
 * cold ran twenty table scans (measured 2026-12-17). Now the readers that arrive while one load runs wait for it.
 */
public class ColdLoadTest {

    @Test
    public void readersThatWaitShareTheOneLoadWhenTheCacheStaysCold() throws InterruptedException {
        // The cache never warms (its writes fail, or it is off): the waiters answer from the load they waited on.
        final ColdLoad<List<String>> cold = new ColdLoad<>();
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();

        final List<Integer> answers = readers.burst(10, () -> cold.read(() -> null,
                CountingLoaders.supplier(loads, readers.held(() -> List.of("a", "b"))), List::size));

        Assert.assertEquals(loads.get(), 1, "one scan for every reader that waited");
        Assert.assertEquals(answers, List.of(2, 2, 2, 2, 2, 2, 2, 2, 2, 2));
    }

    @Test
    public void readersThatWaitAnswerFromTheCacheTheLoadWarmed() throws InterruptedException {
        final ColdLoad<String> cold = new ColdLoad<>();
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();

        final List<String> answers = readers.burst(5, () -> cold.read(() -> loads.get() > 0 ? "cache" : null,
                CountingLoaders.supplier(loads, readers.held(() -> "scan")), rows -> rows));

        Assert.assertEquals(loads.get(), 1);
        Assert.assertEquals(answers.stream().filter("scan"::equals).count(), 1L, "the loader answers its scan");
        Assert.assertEquals(answers.stream().filter("cache"::equals).count(), 4L,
                "a waiter reads the cache, which holds any write made since the load");
    }

    @Test
    public void aWriteDuringTheLoadMakesTheNextWaiterLoadAgain() throws InterruptedException {
        // The rows the first load read may predate the write, so the first waiter loads again; the last waiter then
        // reuses THAT load, which began after the write.
        final ColdLoad<String> cold = new ColdLoad<>();
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();

        readers.burst(3, () -> cold.read(() -> null,
                CountingLoaders.supplier(loads, readers.held(() -> loads.get() == 1 ? forgetThen(cold) : "rows")),
                rows -> rows));

        Assert.assertEquals(loads.get(), 2);
    }

    /**
     * A throttled scan that fails: the readers that waited on it fail with it, at once, instead of each retrying
     * the failing scan under the lock in turn (the last of twenty failing only after its whole wait).
     */
    @Test
    public void readersThatWaitedOnAFailedLoadFailWithItInsteadOfScanningAgain() throws InterruptedException {
        final ColdLoad<String> cold = new ColdLoad<>();
        final AtomicInteger loads = new AtomicInteger();
        final ColdReaders readers = new ColdReaders();

        final List<String> outcomes = readers.burst(5, () -> outcome(() -> cold.read(() -> null,
                CountingLoaders.supplier(loads, readers.held(ColdLoadTest::throttled)), rows -> rows)));

        Assert.assertEquals(loads.get(), 1, "one failing scan, not one per waiter");
        Assert.assertEquals(outcomes, Collections.nCopies(5, "throttled"));
        Assert.assertEquals(cold.read(() -> null, () -> "recovered", rows -> rows), "recovered",
                "a reader that arrives after the failure scans again");
    }

    private static String throttled() {
        throw new IllegalStateException("throttled");
    }

    private static String outcome(final Supplier<String> read) {
        try {
            return read.get();
        } catch (final IllegalStateException ex) {
            return ex.getMessage();
        }
    }

    private static String forgetThen(final ColdLoad<String> cold) {
        cold.forget();
        return "rows";
    }

    @Test
    public void aReaderThatWaitsTooLongOrIsInterruptedLoadsOnItsOwn() throws InterruptedException {
        // A scan that hangs must not line every request up behind it: past the wait, a reader scans as before.
        final ColdLoad<String> cold = new ColdLoad<>(Duration.ofMillis(20));
        final AtomicInteger loads = new AtomicInteger();
        final CountDownLatch inLoad = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = Thread.ofVirtual().start(() -> cold.read(() -> null,
                CountingLoaders.supplier(loads, () -> hold(inLoad, release)), rows -> rows));
        Assert.assertTrue(inLoad.await(5, TimeUnit.SECONDS));

        Assert.assertEquals(cold.read(() -> null, CountingLoaders.supplier(loads, () -> "own"), rows -> rows), "own");
        final AtomicReference<String> interrupted = new AtomicReference<>();
        final Thread impatient = Thread.ofVirtual().start(() -> interrupted.set(readInterrupted(cold, loads)));
        impatient.join();
        release.countDown();
        holder.join();

        Assert.assertEquals(interrupted.get(), "own:true", "an interrupted wait loads and keeps its interrupt");
        Assert.assertEquals(loads.get(), 3);
    }

    private static String hold(final CountDownLatch inLoad, final CountDownLatch release) {
        inLoad.countDown();
        try {
            release.await(5, TimeUnit.SECONDS);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return "held";
    }

    private static String readInterrupted(final ColdLoad<String> cold, final AtomicInteger loads) {
        Thread.currentThread().interrupt();
        final String rows = cold.read(() -> null, CountingLoaders.supplier(loads, () -> "own"), answer -> answer);
        return rows + ":" + Thread.currentThread().isInterrupted();
    }

    @Test
    public void aLoadIsReusedOnlyByThoseWhoWaitedAndNeverAfterAWrite() {
        final ColdLoad<String> cold = new ColdLoad<>();
        final AtomicInteger loads = new AtomicInteger();

        Assert.assertEquals(cold.read(() -> null, CountingLoaders.supplier(loads, () -> "first"), rows -> rows),
                "first");
        // A reader that arrives after the load finished did not wait on it: still cold, so it loads.
        Assert.assertEquals(cold.read(() -> null, CountingLoaders.supplier(loads, () -> "second"), rows -> rows),
                "second");
        cold.forget();
        Assert.assertEquals(cold.read(() -> null, CountingLoaders.supplier(loads, () -> "third"), rows -> rows),
                "third");
        Assert.assertEquals(loads.get(), 3);
    }
}
