package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;

import static org.paulsens.trip.dynamo.WaiverDAOTest.acceptance;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The per-trip cache in front of {@code waiver_acceptances} ({@code docs/waivers.md}): the rows are write-once, so a
 * trip's signatures are read from the store once and every new one is written through only after the store took it.
 */
public class WaiverAcceptanceCacheTest {
    private RenderPathCacheTest.CountingPersistence store;
    private WaiverDAO dao;
    private String trip;

    @BeforeMethod
    public void setUp() {
        store = new RenderPathCacheTest.CountingPersistence();
        dao = new WaiverDAO(DAO.getInstance().getMapper(), store, new InMemoryCacheClient());
        trip = "trip-" + RandomData.genAlpha(8);
    }

    @Test
    public void theSecondReadOfATripDoesNotTouchTheStore() throws IOException {
        final Person.Id kid = Person.Id.newInstance();
        assertTrue(dao.saveAcceptance(acceptance(trip, kid, 2, "v2")));
        assertTrue(dao.saveAcceptance(acceptance(trip, kid, 1, "v1")));
        assertEquals(store.reads.get(), 0, "a conditional put reads nothing");

        assertEquals(signers(dao.getAcceptances(trip)), List.of("v1", "v2"), "sort-key order: the version");
        assertEquals(store.reads.get(), 1, "the first read loads the trip's partition");
        assertEquals(signers(dao.getAcceptances(trip)), List.of("v1", "v2"));
        assertEquals(signers(dao.getAcceptances(trip, kid)), List.of("v1", "v2"));
        assertEquals(store.reads.get(), 1, "every later read is the cache's");
    }

    @Test
    public void aRecordedAcceptanceIsVisibleWithoutAReload() throws IOException {
        final Person.Id kid = Person.Id.newInstance();
        assertTrue(dao.getAcceptances(trip).isEmpty());
        assertEquals(store.reads.get(), 1);

        assertTrue(dao.saveAcceptance(acceptance(trip, kid, 1, "signed")));
        assertEquals(signers(dao.getAcceptances(trip, kid)), List.of("signed"), "written through");
        assertEquals(store.reads.get(), 1, "the loaded partition answered; nothing was reloaded");
    }

    /** "A second signature of the same version answers the first row": the loser never reaches the cache. */
    @Test
    public void aDuplicateThatLosesThePutDoesNotReplaceTheCachedFirstRow() throws IOException {
        final Person.Id kid = Person.Id.newInstance();
        assertTrue(dao.saveAcceptance(acceptance(trip, kid, 1, "first")));
        assertEquals(signers(dao.getAcceptances(trip)), List.of("first"));

        assertFalse(dao.saveAcceptance(acceptance(trip, kid, 1, "second")));
        assertEquals(signers(dao.getAcceptances(trip)), List.of("first"));
        assertEquals(signers(dao.getAcceptances(trip, kid)), List.of("first"));
    }

    /**
     * A cache that lacks the first row (another server's write-through never reached it, a console write) would
     * show the traveler unsigned while every attempt to sign answers "already signed". The lost put caches the
     * STORED row, so the retry heals it.
     */
    @Test
    public void aLostPutCachesTheStoredFirstRow() throws IOException {
        final Person.Id kid = Person.Id.newInstance();
        assertTrue(dao.getAcceptances(trip).isEmpty(), "loaded, and empty");
        final WaiverDAO elsewhere = new WaiverDAO(DAO.getInstance().getMapper(), store, new InMemoryCacheClient());
        assertTrue(elsewhere.saveAcceptance(acceptance(trip, kid, 1, "first")));
        assertTrue(dao.getAcceptances(trip).isEmpty(), "our cache never saw it");

        assertFalse(dao.saveAcceptance(acceptance(trip, kid, 1, "second")));
        assertEquals(signers(dao.getAcceptances(trip, kid)), List.of("first"), "the stored row, not the loser");
    }

    @Test
    public void thePerPersonReadFiltersTheCachedTrip() throws IOException {
        final Person.Id kid = Person.Id.newInstance();
        final Person.Id other = Person.Id.newInstance();
        assertTrue(dao.saveAcceptance(acceptance(trip, kid, 1, "kid")));
        assertTrue(dao.saveAcceptance(acceptance(trip, other, 1, "other")));
        assertTrue(dao.saveAcceptance(acceptance("trip-" + RandomData.genAlpha(8), kid, 1, "another trip")));

        assertEquals(signers(dao.getAcceptances(trip, kid)), List.of("kid"));
        assertEquals(signers(dao.getAcceptances(trip, other)), List.of("other"));
        assertTrue(dao.getAcceptances(trip, Person.Id.newInstance()).isEmpty());
        assertTrue(dao.getAcceptances(trip, null).isEmpty());
        assertEquals(dao.getAcceptances(trip).size(), 2);
        assertEquals(store.reads.get(), 1, "one partition load served every filter");
    }

    /** The WAIVER scope is how an out-of-band write becomes visible; it must reach the signatures too. */
    @Test
    public void theWaiverScopeClearsTheSignatures() throws IOException {
        final CacheClient shared = DAO.getInstance().getCacheClient();
        final WaiverDAO ours = new WaiverDAO(DAO.getInstance().getMapper(), store, shared);
        final Person.Id kid = Person.Id.newInstance();
        assertTrue(ours.getAcceptances(trip).isEmpty());
        final WaiverDAO outOfBand = new WaiverDAO(DAO.getInstance().getMapper(), store, new InMemoryCacheClient());
        assertTrue(outOfBand.saveAcceptance(acceptance(trip, kid, 1, "console")));
        assertTrue(ours.getAcceptances(trip).isEmpty(), "the loaded partition does not know about it");
        assertEquals(store.reads.get(), 1);

        assertEquals(DAO.getInstance().invalidate(DAO.CacheScope.WAIVER),
                List.of(CacheKeys.WAIVER_PREFIX, CacheKeys.WAIVER_ACCEPT_PREFIX));
        assertEquals(signers(ours.getAcceptances(trip)), List.of("console"));
        assertEquals(store.reads.get(), 2, "the next read reloaded the partition");
    }

    /**
     * A soft revalidate removes cached fields its load did not return, so an eventually consistent load just
     * after a signature could hide it for hours. The in-memory fake is always consistent: only the request shows it.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void theLoaderReadsTheTripConsistently() {
        final InMemoryPersistence spied = Mockito.spy(new InMemoryPersistence());
        final WaiverDAO watched = new WaiverDAO(DAO.getInstance().getMapper(), spied, new InMemoryCacheClient());
        assertTrue(watched.getAcceptances(trip).isEmpty());

        final ArgumentCaptor<Consumer<QueryRequest.Builder>> query = ArgumentCaptor.forClass(Consumer.class);
        Mockito.verify(spied).queryAll(query.capture());
        final QueryRequest.Builder built = QueryRequest.builder();
        query.getValue().accept(built);
        final QueryRequest request = built.build();
        assertEquals(request.tableName(), WaiverDAO.ACCEPTANCES_TABLE);
        assertEquals(request.consistentRead(), Boolean.TRUE);
    }

    private static List<String> signers(final List<WaiverAcceptance> rows) {
        return rows.stream().map(WaiverAcceptance::getSignerName).toList();
    }
}
