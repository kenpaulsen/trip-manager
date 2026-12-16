package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.Airport;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/** The airport list's store and cache ({@code docs/airports.md}). */
public class AirportDAOTest {

    /**
     * A row written behind this cache's back (the seed script, a hand correction) is unknown to a cache already
     * marked loaded, which answers "not listed". A create refused because the row exists must cache the stored
     * row, or the editor's next read keeps saying "not listed" until the cache rebuilds.
     */
    @Test
    public void aLostCreateCachesTheStoredRow() throws IOException {
        final InMemoryPersistence store = new InMemoryPersistence();
        final InMemoryCacheClient ourCache = new InMemoryCacheClient();
        final AirportDAO ours = new AirportDAO(DAO.getInstance().getMapper(), store, ourCache);
        final AirportDAO theirs = new AirportDAO(DAO.getInstance().getMapper(), store, new InMemoryCacheClient());
        ourCache.putValue(CacheKeys.AIRPORT_LOADED, "1", Duration.ofHours(1));
        assertTrue(theirs.addAirport(new Airport("QZA", "Stored First", "Europe/Rome", "p1", Instant.now())));
        assertTrue(ours.getAirport("QZA").isEmpty(), "our loaded cache has not seen their row");

        assertFalse(ours.addAirport(new Airport("QZA", "Second", "Asia/Tokyo", "p2", Instant.now())));

        final Airport cached = ours.getAirport("QZA").orElseThrow();
        assertEquals(cached.name(), "Stored First", "the stored row, not the refused one");
        assertEquals(cached.zone(), "Europe/Rome");
    }
}
