package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class AbsentMarkerTest {

    @Test
    public void aMarkerIsAStampAndABarAndNothingElseIs() {
        assertEquals(AbsentMarker.at(1234L), "1234|");
        assertTrue(AbsentMarker.is("1234|"));
        assertEquals(AbsentMarker.loadedAt("1234|"), 1234L);
        assertTrue(AbsentMarker.loadedAt(AbsentMarker.now()) > 0);
        for (final String notOne : new String[] {null, "", "|", "{\"a\":1}", "12|{}", "x1|", "0|"}) {
            assertFalse(AbsentMarker.is(notOne), String.valueOf(notOne));
        }
    }

    @Test
    public void aFreshMarkerSchedulesNothing() throws Exception {
        final AtomicInteger reloads = new AtomicInteger();
        AbsentMarker.refreshIfStale(new InMemoryCacheClient(), new ConcurrentHashMap<>(), "d", "k",
                AbsentMarker.now(), reloads::incrementAndGet);
        Thread.sleep(100);
        assertEquals(reloads.get(), 0);
    }

    @Test
    public void aStaleMarkerReloadsInTheBackground() throws Exception {
        final CountDownLatch reloaded = new CountDownLatch(1);
        final String stale = AbsentMarker.at(System.currentTimeMillis() - CacheKeys.MISS_SOFT_TTL.toMillis() * 2);
        AbsentMarker.refreshIfStale(new InMemoryCacheClient(), new ConcurrentHashMap<>(), "d", "k", stale,
                reloaded::countDown);
        assertTrue(reloaded.await(3, TimeUnit.SECONDS));
    }

    /** The in-memory client's NX writes, which local mode and most tests run on. */
    @Test
    public void theInMemoryClientNeverOverwritesOnAnIfAbsentWrite() {
        final InMemoryCacheClient client = new InMemoryCacheClient();
        assertTrue(client.putValueIfAbsent("k", "first", Duration.ofMinutes(1)));
        assertFalse(client.putValueIfAbsent("k", "second", Duration.ofMinutes(1)));
        assertEquals(client.getValue("k").orElse(null), "first");
    }
}
