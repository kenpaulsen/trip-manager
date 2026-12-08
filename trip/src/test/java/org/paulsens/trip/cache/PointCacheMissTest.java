package org.paulsens.trip.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/** {@link PointCache} with {@code cacheMisses}: a "not found" is cached as an {@link AbsentMarker}. */
public class PointCacheMissTest {
    private static final long START = 5_000_000L;

    @Test
    public void aMissIsCachedSoTheNextReadDoesNotLoad() {
        final AtomicInteger loads = new AtomicInteger();
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PointCache<String> cache = missCaching(client, new AtomicLong(START));
        final Function<String, String> nothing = CountingLoaders.function(loads, id -> null);

        assertEquals(cache.get("gone", nothing), Optional.empty());
        assertEquals(cache.get("gone", nothing), Optional.empty());
        assertEquals(loads.get(), 1, "the second read must be answered by the marker");
        assertEquals(client.getValue("pm:gone").orElse(null), AbsentMarker.at(START));
    }

    @Test
    public void aSaveReplacesTheMarker() {
        final AtomicInteger loads = new AtomicInteger();
        final PointCache<String> cache = missCaching(new InMemoryCacheClient(), new AtomicLong(START));
        final Function<String, String> nothing = CountingLoaders.function(loads, id -> null);

        assertEquals(cache.get("new", nothing), Optional.empty());
        cache.put("new", "created");
        assertEquals(cache.get("new", nothing), Optional.of("created"));
        assertEquals(loads.get(), 1);
    }

    /**
     * The load that finds nothing can race a save: the row is written and written through AFTER the read. The
     * marker must not overwrite that write-through, or the new row would read as absent.
     */
    @Test
    public void aMissNeverOverwritesAWriteThroughThatRacedTheLoad() {
        final AtomicReference<PointCache<String>> ref = new AtomicReference<>();
        ref.set(missCaching(new InMemoryCacheClient(), new AtomicLong(START)));
        final Function<String, String> racedBySave = id -> savedMeanwhile(ref.get(), id);

        assertEquals(ref.get().get("raced", racedBySave), Optional.empty());
        assertEquals(ref.get().get("raced", id -> null), Optional.of("saved"),
                "the write-through that landed during the load must survive");
    }

    @Test
    public void aStaleMarkerAnswersAbsentAtOnceAndFindsANewRowInTheBackground() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(START);
        final AtomicReference<String> row = new AtomicReference<>();
        final PointCache<String> cache = missCaching(new InMemoryCacheClient(), clock);
        final Function<String, String> table = CountingLoaders.function(loads, id -> row.get());

        assertEquals(cache.get("late", table), Optional.empty());
        row.set("appeared");
        clock.addAndGet(Duration.ofMinutes(2).toMillis());

        assertEquals(cache.get("late", table), Optional.empty(), "a stale marker still answers, without waiting");
        awaitLoads(loads, 2);
        assertEquals(awaitValue(cache, "late"), Optional.of("appeared"));
    }

    @Test
    public void aStaleMarkerStillAbsentIsRestamped() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(START);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PointCache<String> cache = missCaching(client, clock);
        final Function<String, String> nothing = CountingLoaders.function(loads, id -> null);

        cache.get("never", nothing);
        clock.addAndGet(Duration.ofMinutes(2).toMillis());
        cache.get("never", nothing);
        awaitLoads(loads, 2);
        for (int i = 0; i < 40 && !AbsentMarker.at(clock.get()).equals(client.getValue("pm:never").orElse("")); i++) {
            Thread.sleep(50);
        }
        assertEquals(client.getValue("pm:never").orElse(null), AbsentMarker.at(clock.get()));
    }

    @Test
    public void aValueWhoseRowWasDeletedBecomesAMarker() throws Exception {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong clock = new AtomicLong(START);
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final AtomicReference<String> row = new AtomicReference<>("there");
        final PointCache<String> cache = missCaching(client, clock);
        final Function<String, String> table = CountingLoaders.function(loads, id -> row.get());

        assertEquals(cache.get("doomed", table), Optional.of("there"));
        row.set(null);
        clock.addAndGet(Duration.ofHours(7).toMillis());
        assertEquals(cache.get("doomed", table), Optional.of("there"));
        awaitLoads(loads, 2);
        for (int i = 0; i < 40 && !AbsentMarker.is(client.getValue("pm:doomed").orElse(null)); i++) {
            Thread.sleep(50);
        }
        assertTrue(AbsentMarker.is(client.getValue("pm:doomed").orElse(null)));
        assertEquals(cache.get("doomed", table), Optional.empty());
        assertEquals(loads.get(), 2);
    }

    /** Off by default: nothing is written for a miss, and a marker some other cache left is not trusted. */
    @Test
    public void withoutCacheMissesAMissIsNeverCachedNorAMarkerTrusted() {
        final AtomicInteger loads = new AtomicInteger();
        final InMemoryCacheClient client = new InMemoryCacheClient();
        final PointCache<String> cache = PointCache.<String>builder()
                .cache(client)
                .keyPrefix("pm:")
                .serializer(v -> v)
                .deserializer(v -> v)
                .build();
        final Function<String, String> nothing = CountingLoaders.function(loads, id -> null);

        assertEquals(cache.get("a", nothing), Optional.empty());
        assertTrue(client.getValue("pm:a").isEmpty());
        client.putValue("pm:b", AbsentMarker.now(), null);
        assertEquals(cache.get("b", id -> "real"), Optional.of("real"));
        assertEquals(cache.get("a", nothing), Optional.empty());
        assertEquals(loads.get(), 2);
    }

    private static String savedMeanwhile(final PointCache<String> cache, final String id) {
        cache.put(id, "saved");
        return null;
    }

    private static void awaitLoads(final AtomicInteger loads, final int expected) throws InterruptedException {
        for (int i = 0; i < 40 && loads.get() < expected; i++) {
            Thread.sleep(50);
        }
        assertEquals(loads.get(), expected);
    }

    private static Optional<String> awaitValue(final PointCache<String> cache, final String id)
            throws InterruptedException {
        for (int i = 0; i < 40 && cache.get(id, x -> null).isEmpty(); i++) {
            Thread.sleep(50);
        }
        return cache.get(id, x -> null);
    }

    private static PointCache<String> missCaching(final CacheClient client, final AtomicLong clock) {
        return PointCache.<String>builder()
                .cache(client)
                .keyPrefix("pm:")
                .softTtl(Duration.ofHours(6))
                .cacheMisses(true)
                .missSoftTtl(Duration.ofMinutes(1))
                .serializer(v -> v)
                .deserializer(v -> v)
                .clock(clock::get)
                .ttlJitter(() -> 0.5)
                .build();
    }
}
