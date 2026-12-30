package org.paulsens.trip.dynamo;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.model.Accommodation;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * One seed at a time. {@link DAO#getInstance()} seeds under {@code DAO.class} and answers later callers without
 * waiting, and its first caller can be a background thread, so a test's own seed has to take that lock or it runs
 * beside the first one, where each finds a row missing and the second write is refused.
 */
public class FakeDataReseedTest {
    private static final long PATIENCE_SECONDS = 20;

    @DataProvider
    public Object[][] seeds() {
        return new Object[][] {
            {"reseed", (Runnable) FakeData::reseed},
            {"addFakeData", (Runnable) FakeData::addFakeData},
            {"initFakeData", (Runnable) FakeData::initFakeData},
        };
    }

    /**
     * The thread holding the lock stands for the seed that is running (the shared suite cannot replay a JVM's
     * first seed): a second seed must be held by THAT thread, and finish once it lets go.
     */
    @Test(dataProvider = "seeds")
    public void aSeedWaitsForASeedThatIsRunning(final String name, final Runnable seed) throws Exception {
        DAO.getInstance();
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final Thread first = Thread.ofPlatform().name("a-running-seed").start(() -> holdTheSeedLock(running, finish));
        try {
            assertTrue(running.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "The first seed has the lock");
            final Thread second = Thread.ofPlatform().name("a-second-seed").start(seed);
            TestWaits.awaitTrue(() -> isHeldBy(second, first) || !second.isAlive(), name + " waits or finishes");
            assertTrue(isHeldBy(second, first), name + " waits for the seed that is running");
            finish.countDown();
            second.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            assertFalse(second.isAlive(), name + " finishes once the running seed has");
        } finally {
            finish.countDown();
            first.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        }
    }

    /** Two classes' worth of reseeding at the same moment: both finish, no write refused, the fixtures whole. */
    @Test
    public void twoReseedsAtOnceBothFinish() throws Exception {
        DAO.getInstance();
        final CountDownLatch start = new CountDownLatch(1);
        final List<FutureTask<Void>> seeds = List.of(reseedAt(start), reseedAt(start));
        seeds.forEach(seed -> Thread.ofPlatform().name("a-reseed").start(seed));
        start.countDown();
        for (final FutureTask<Void> seed : seeds) {
            // get() rethrows whatever the seed threw: a refused conditional write fails the test here.
            seed.get(PATIENCE_SECONDS, TimeUnit.SECONDS);
        }
        assertTrue(DAO.getInstance().getAccommodation(Accommodation.Id.from(FakeData.CFPW_ACCOMMODATION_ID),
                Cached.NO).isPresent(), "The seeded place to stay is there");
        assertNotNull(DAO.getInstance().getPersonByEmail(FakeData.localEmail("admin"), Cached.NO),
                "And so is the seeded admin");
    }

    private static FutureTask<Void> reseedAt(final CountDownLatch start) {
        return new FutureTask<>(() -> reseedAfter(start), null);
    }

    private static void reseedAfter(final CountDownLatch start) {
        awaitQuietly(start);
        FakeData.reseed();
    }

    private static void holdTheSeedLock(final CountDownLatch running, final CountDownLatch finish) {
        synchronized (DAO.class) {
            running.countDown();
            awaitQuietly(finish);
        }
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            if (!latch.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Nobody released the latch");
            }
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    /** True while {@code waiter} is blocked on a monitor that {@code owner} holds: any other lock does not count. */
    private static boolean isHeldBy(final Thread waiter, final Thread owner) {
        final ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiter.threadId());
        return info != null && info.getLockOwnerId() == owner.threadId();
    }
}
