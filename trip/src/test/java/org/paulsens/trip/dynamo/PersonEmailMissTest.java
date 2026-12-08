package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import org.paulsens.trip.cache.AbsentMarker;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CountingCacheClient;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.TestWaits;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/** An email nobody has: one GSI query, then a cached "absent" until a save maps it or a recheck finds it. */
public class PersonEmailMissTest {
    private static final String NOBODY = "nobody-here@example.org";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private RenderPathCacheTest.CountingPersistence store;
    private CacheClient cache;
    private PersonDAO dao;

    @BeforeMethod
    public void setUp() {
        store = new RenderPathCacheTest.CountingPersistence();
        cache = new InMemoryCacheClient();
        dao = new PersonDAO(mapper, store, cache);
    }

    @Test
    public void anUnknownEmailQueriesTheIndexOnce() {
        Assert.assertNull(dao.getPersonByEmail(NOBODY));
        Assert.assertNull(dao.getPersonByEmail(NOBODY));
        Assert.assertNull(dao.getPersonByEmail(NOBODY.toUpperCase(java.util.Locale.ROOT)));
        Assert.assertEquals(store.reads.get(), 1, "a mail to an outside address must not query the GSI every time");
    }

    @Test
    public void savingSomeoneWithTheEmailMakesItFindable() throws IOException {
        Assert.assertNull(dao.getPersonByEmail(NOBODY));
        final Person arrived = Person.builder().first("New").last("Comer").email(NOBODY).build();
        Assert.assertTrue(dao.savePerson(arrived));
        Assert.assertTrue(cache.getValue(CacheKeys.EMAIL_MISS_PREFIX + NOBODY).isEmpty(), "the save drops the marker");
        Assert.assertEquals(dao.getPersonByEmail(NOBODY).getId(), arrived.getId());
    }

    @Test
    public void clearingThePersonCacheDropsTheMarkers() {
        Assert.assertNull(dao.getPersonByEmail(NOBODY));
        dao.clearCache();
        Assert.assertTrue(cache.getValue(CacheKeys.EMAIL_MISS_PREFIX + NOBODY).isEmpty());
    }

    @Test
    public void aStaleMarkerIsRecheckedInTheBackgroundAndRestamped() throws Exception {
        final CountingCacheClient revalidating = new CountingCacheClient();
        final PersonDAO live = new PersonDAO(mapper, store, revalidating);
        final String key = CacheKeys.EMAIL_MISS_PREFIX + NOBODY;
        final long longAgo = System.currentTimeMillis() - CacheKeys.MISS_SOFT_TTL.toMillis() * 3;
        revalidating.putValue(key, AbsentMarker.at(longAgo), null);

        Assert.assertNull(live.getPersonByEmail(NOBODY), "a stale marker still answers");
        TestWaits.awaitTrue(() -> AbsentMarker.loadedAt(revalidating.getValue(key).orElse("")) > longAgo,
                "the background recheck never restamped the marker");
        Assert.assertEquals(store.reads.get(), 1);
    }
}
