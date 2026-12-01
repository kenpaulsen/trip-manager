package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.model.Address;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Passport;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Person.Sex;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.TodoItem;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Transaction.Type;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.TestRandom;
import org.paulsens.trip.util.TestWaits;
import org.paulsens.trip.web.CacheInvalidationListener;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class DAOTest {
    private static DAO dbUtils;
    private static final long MONTH_IN_MILLIS = 86_400L * 31L * 1_000L;

    @BeforeClass
    public void initTests() {
        dbUtils = DAO.getInstance();
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void setupTest() {
        dbUtils.clearAllCaches();
    }

    /**
     * A whole-cache clear, this instance's or another's by broadcast, drops the people search's reusable load: a
     * load reused after it would hide the out-of-band edits the clear was for (review F27).
     */
    @Test
    public void aWholeCacheClearDropsThePeopleSearchLoadHereAndByBroadcast() throws Exception {
        final long before = dbUtils.peopleSearchClears();
        dbUtils.invalidate(DAO.CacheScope.TRIP);
        Assert.assertEquals(dbUtils.peopleSearchClears(), before, "a clear of other keys leaves the search alone");
        dbUtils.invalidate(DAO.CacheScope.ALL);
        Assert.assertEquals(dbUtils.peopleSearchClears(), before + 1, "this instance's whole-cache clear reaches it");

        final CacheInvalidationListener listener = new CacheInvalidationListener();
        listener.contextInitialized(null);
        try {
            dbUtils.getCacheClient().publish(org.paulsens.trip.cache.CacheKeys.CACHE_INVAL_CHANNEL,
                    "{\"origin\":\"another-jvm\",\"prefixes\":[\"t1:\"]}");
            TestWaits.awaitTrue(() -> dbUtils.peopleSearchClears() == before + 2, "another instance's clear does too");
        } finally {
            listener.contextDestroyed(null);
            FakeData.addFakeData();
        }
    }

    /** Scope invalidation clears the owning DAO's namespaces and broadcasts exactly one event. */
    @Test
    public void invalidateClearsTheScopeAndBroadcastsOnce() throws Exception {
        final CacheClient client = dbUtils.getCacheClient();
        final List<String> events = new ArrayList<>();
        try (AutoCloseable ignored = client.subscribe(
                List.of(org.paulsens.trip.cache.CacheKeys.CACHE_INVAL_CHANNEL), (ch, p) -> events.add(p))) {
            final List<String> cleared = dbUtils.invalidate(DAO.CacheScope.TRIP);
            assertTrue(cleared.contains(org.paulsens.trip.cache.CacheKeys.TRIP_PREFIX), "cleared: " + cleared);
            assertEquals(events.size(), 1, "exactly one broadcast per invalidation");
            assertTrue(events.get(0).contains(org.paulsens.trip.cache.CacheKeys.TRIP_PREFIX));
        }
    }

    /** Every scope answers a non-empty prefix list -- a scope that clears nothing is a wiring bug. */
    @Test
    public void everyScopeClearsSomething() {
        for (final DAO.CacheScope scope : DAO.CacheScope.values()) {
            assertTrue(!dbUtils.invalidate(scope).isEmpty(), "scope " + scope + " cleared nothing");
        }
    }

    @Test
    public void testSavePerson() throws IOException {
        final Person.Id id = Person.Id.from(RandomData.genAlpha(7));
        final String first = RandomData.genAlpha(5);
        final String last = RandomData.genAlpha(9);
        final Person person = new Person(id, null, first, null, last, null,
                null, null, null, null, null, null, null, null, null, null, null);
        assertTrue(dbUtils.savePerson(person));
        final Person samePerson = dbUtils.getPerson(id, Cached.NO).orElse(null);
        assertEquals(samePerson, person);
    }

    @Test
    public void testGetPeople() throws IOException {
        final Person person1 = new Person(Person.Id.from("1"), "nick", "n1", "middle", "la1", Sex.Male, LocalDate.now(),
                "cell", "email", "tsa", new Address(), new Passport(), "notes", null, null, null, null);
        final Person person2 = new Person(Person.Id.from("2"), null, "n2", null, "la2", null, null,
                null, null, null, null, null, null, null, null, null, null);
        final Person person3 = new Person(Person.Id.from("3"), "n3", "n3", null, "la3", null, null,
                null, null, null, null, null, null, null, null, null, null);
        assertTrue(dbUtils.savePerson(person2));
        assertTrue(dbUtils.savePerson(person1));
        assertTrue(dbUtils.savePerson(person3));
        // No list-all anymore: find them via prefix search (last names all start with "la"; a search needs two
        // characters)
        final List<Person> people = dbUtils.searchPeople("la", 10, Cached.NO);
        assertEquals(people.size(), 3);
        final Person person = people.stream().filter(p -> Person.Id.from("1").equals(p.getId())).findAny().orElse(null);
        assertEquals(person, person1);
    }

    @Test
    public void testGetTrips() throws IOException {
        final String id = RandomData.genAlpha(7);
        final String title = RandomData.genAlpha(5);
        final String desc = RandomData.genAlpha(9);
        final LocalDateTime start = LocalDateTime.now();
        final LocalDateTime end = LocalDateTime.now().plusDays(2);
        final Map<Person.Id, String> peopleTripEventStatus = Collections.singletonMap(
                Person.Id.from("admin"), "Conf #abc123");
        final List<TripEvent> te = Collections.singletonList(new TripEvent(UUID.randomUUID().toString(),
                TripEvent.Type.FLIGHT, "NY Flight", "description", start, end, null, peopleTripEventStatus));
        final Trip trip = Trip.builder()
                .id(id)
                .orgId(FakeData.CFPW_ORG_ID)
                .title(title)
                .openToPublic(true)
                .description(desc)
                .startDate(start)
                .endDate(end)
                .tripEvents(te)
                .regOptions(FakeData.getDefaultOptions())
                .build();

        final int before = cfpwTrips().size();
        assertTrue(dbUtils.saveTrip(trip));
        assertEquals(cfpwTrips().size(), before + 1, "Expected 1 to be added.");
        assertTrue(dbUtils.saveTrip(trip)); // Verify idempotency, should still be 1
        assertEquals(cfpwTrips().size(), before + 1, "Expected only 1 still.");
        trip.setId(RandomData.genAlpha(10));
        assertTrue(dbUtils.saveTrip(trip)); // Verify idempotency, should still be 1
        assertEquals(cfpwTrips().size(), before + 2, "Expected 2 now.");
        final Trip newTrip = dbUtils.getTrip(trip.getId(), Cached.NO).orElse(null);
        assertEquals(newTrip, trip, "Getting trip should be equal.");
        // Reads return the saved snapshot, not a shared mutable instance: the original id still resolves to the
        // trip as it was saved under that id (before setId() above).
        final Trip origTrip = dbUtils.getTrip(id, Cached.NO).orElse(null);
        assertNotNull(origTrip, "The original id should still resolve to its own trip.");
        assertEquals(origTrip.getId(), id, "The original trip snapshot keeps its own id.");
    }

    /** Every CFPW trip, uncached (no request is bound in a test: the platform's own authority). */
    private List<Trip> cfpwTrips() {
        final Caller admin = new Caller(Person.Id.from("dao-test-admin"), true, AuditActor.system(),
                new PrivilegeCommands());
        return dbUtils.listTrips(OrgSet.one(FakeData.CFPW_ORG_ID, admin, OrgSet.Need.VIEW_TRIPS), TripWindow.recent(0),
                Cached.NO);
    }

    @Test
    public void canSaveAndRetrieveTodo() throws IOException {
        final TodoItem todo = TodoItem.builder()
                .tripId(RandomData.genAlpha(17))
                .dataId(DataId.newInstance())
                .description(RandomData.genAlpha(19))
                .build();
        assertTrue(dbUtils.saveTodo(todo));
        final TodoItem restoredItem = dbUtils.getTodoItem(todo.getTripId(), todo.getDataId(), Cached.NO).orElse(null);
        assertEquals(restoredItem, todo);
    }

    @Test
    public void canRetreiveMultipleTodos() {
        final int todoInsertSize = 25;
        final String tripId = RandomData.genAlpha(13);
        final List<TodoItem> goodValues = new ArrayList<>();
        Stream.generate(() -> TodoItem.builder()
                        .tripId(RandomData.genAlpha(22))
                        .dataId(DataId.newInstance())
                        .description(RandomData.genAlpha(19))
                        .moreDetails(RandomData.genAlpha(59))
                        .created(LocalDateTime.now())
                        .build())
                .limit(3)
                .peek(this::saveTodo)
                .forEach(todo -> {});
        Stream.generate(() -> TodoItem.builder()
                        .tripId(tripId)
                        .dataId(DataId.newInstance())
                        .description(RandomData.genAlpha(12))
                        .moreDetails(RandomData.genAlpha(29))
                        .build())
                .limit(todoInsertSize)
                .peek(this::saveTodo)
                .forEach(goodValues::add);
        assertEquals(goodValues.size(), todoInsertSize);
        final List<TodoItem> result = dbUtils.getTodoItems(tripId, Cached.NO);
        assertEquals(goodValues.size(), result.size());
        for (int idx = 0; idx < todoInsertSize; idx++) {
            assertTrue(goodValues.contains(result.get(idx)));
        }
    }

    @Test
    public void canSaveAndRetrievePersonDataValue() throws IOException {
        final PersonDataValue pdv = PersonDataValue.builder()
                .dataId(DataId.newInstance())
                .userId(Person.Id.newInstance())
                .type(RandomData.genAlpha(13))
                .content(Map.of(RandomData.genAlpha(3), RandomData.genAlpha(33)))
                .build();
        assertEquals(dbUtils.getPersonDataValue(pdv.getUserId(), pdv.getDataId(), Cached.NO), Optional.empty());
        dbUtils.savePersonDataValue(pdv);
        final PersonDataValue restoredPDV = dbUtils.getPersonDataValue(pdv.getUserId(), pdv.getDataId(), Cached.NO)
                .orElse(null);
        assertEquals(restoredPDV, pdv);
    }

    @Test
    public void canRetreiveMultiplePersonDataValues() {
        final int pdvInsertSize = 13;
        final Person.Id pid = Person.Id.newInstance();
        final List<PersonDataValue> goodValues = new ArrayList<>();
        Stream.generate(() -> PersonDataValue.builder()
                        .dataId(DataId.newInstance())
                        .userId(Person.Id.newInstance())
                        .type(RandomData.genAlpha(3))
                        .content(RandomData.genAlpha(29))
                        .build())
                .limit(3)
                .peek(this::savePersonDataValue)
                .forEach(pdv -> {});
        Stream.generate(() -> PersonDataValue.builder()
                        .dataId(DataId.newInstance())
                        .userId(pid)
                        .type(RandomData.genAlpha(12))
                        .content(RandomData.genAlpha(29))
                        .build())
                .limit(pdvInsertSize)
                .peek(this::savePersonDataValue)
                .forEach(goodValues::add);
        assertEquals(goodValues.size(), pdvInsertSize);
        final Map<DataId, PersonDataValue> result = dbUtils.getPersonDataValues(pid, Cached.NO);
        assertEquals(goodValues.size(), result.size());
        for (final PersonDataValue good : goodValues) {
            assertTrue(result.containsKey(good.getDataId()));
        }
    }

    @Test
    public void nullEmailOrPassReturnsNothing() {
        assertNull(dbUtils.getCredsByEmailAndPass(null, RandomData.genAlpha(5), Cached.NO));
        assertNull(dbUtils.getCredsByEmailAndPass(RandomData.genAlpha(5), null, Cached.NO));
        assertNull(dbUtils.getCredsByEmailAndPass(null, null, Cached.NO));
        assertNull(dbUtils.getCredsByEmailAndPass(RandomData.genAlpha(5), RandomData.genAlpha(4), Cached.NO));
    }

    @Test
    public void adminCanLogin() {
        final String adminUN = "admin" + RandomData.genAlpha(8);
        final Creds creds = dbUtils.getCredsByEmailAndPass(adminUN, "admin", Cached.NO);
        assertEquals(creds.getPriv(), "admin");
    }

    @Test
    public void userCanLogin() {
        final String userUN = "user" + RandomData.genAlpha(8);
        final Creds creds = dbUtils.getCredsByEmailAndPass(userUN, "user", Cached.NO);
        assertEquals(creds.getPriv(), "user");
    }

    @Test
    public void adminPasswordIsChecked() {
        final String adminUN = "admin" + RandomData.genAlpha(8);
        final String adminPW = RandomData.genAlpha(4);
        assertNull(dbUtils.getCredsByEmailAndPass(adminUN, adminPW, Cached.NO));
    }

    @Test
    public void userPasswordIsChecked() {
        final String userUN = "user" + RandomData.genAlpha(8);
        final String userPW = RandomData.genAlpha(4);
        assertNull(dbUtils.getCredsByEmailAndPass(userUN, userPW, Cached.NO));
    }

    @Test
    public void testGetTransactions() throws IOException {
        final String id = RandomData.genAlpha(7);
        final Person.Id userId = Person.Id.from(RandomData.genAlpha(8));
        final String groupId = RandomData.genAlpha(17);
        final String category = RandomData.genAlpha(9);
        final String note = RandomData.genAlpha(6);
        final LocalDateTime txDate = LocalDateTime.now();
        final Transaction tx = new Transaction(
                id, userId, groupId, Type.Shared, Transaction.TransactionType.Bill, txDate, 0.45f, category, note);
        final Transaction tx2 = new Transaction(userId, groupId, Type.Shared);
        assertEquals(dbUtils.getTransactions(userId, Cached.NO).size(), 0, "Should start w/ no txs.");
        assertTrue(dbUtils.saveTransaction(tx));
        assertEquals(dbUtils.getTransactions(userId, Cached.NO).size(), 1, "Expected 1 to be added.");
        assertTrue(dbUtils.saveTransaction(tx)); // Verify idempotency, should be 1
        assertEquals(dbUtils.getTransactions(userId, Cached.NO).size(), 1, "Expected only 1 still.");
        assertTrue(dbUtils.saveTransaction(tx2)); // Now should be 2
        assertEquals(dbUtils.getTransactions(userId, Cached.NO).size(), 2, "Expected 2 now.");
        final Transaction sameTx = dbUtils.getTransaction(userId, id, Cached.NO).orElse(null);
        assertEquals(sameTx, tx, "Getting tx should be equal.");
    }

    @Test
    public void transactionsAreReturnedInAscDateOrder() {
        final Person.Id person = Person.Id.from(RandomData.genAlpha(8));
        final Map<String, Transaction> txs = new HashMap<>();
        Stream.generate(() -> createRandomTx(person))
                .limit(20)
                .peek(this::saveTransaction)
                .forEach(tx -> txs.put(tx.getTxId(), tx));
        final List<Transaction> sortedTxs = dbUtils.getTransactions(person, Cached.NO);
        assertEquals(sortedTxs.size(), 20, "Should have 20 txs.");
        for (int idx = 0; idx < sortedTxs.size() - 1; idx++) {
            final Transaction currTx = sortedTxs.get(idx);
            assertTrue(currTx.getTxDate().isBefore(sortedTxs.get(idx + 1).getTxDate()), "Not in order.");
            assertEquals(currTx, txs.get(currTx.getTxId()));
            txs.remove(currTx.getTxId());
        }
        assertEquals(txs.size(), 1);
        assertEquals(txs.values().iterator().next(), sortedTxs.get(sortedTxs.size() - 1));
    }

    private void saveTodo(final TodoItem todo) {
        try {
            dbUtils.saveTodo(todo);
        } catch (final IOException ex) {
            throw new RuntimeException("failed to save TodoItem: " + todo, ex);
        }
    }

    private void savePersonDataValue(final PersonDataValue pdv) {
        try {
            dbUtils.savePersonDataValue(pdv);
        } catch (final IOException ex) {
            throw new RuntimeException("failed to save PersonDataValue: " + pdv, ex);
        }
    }

    private void saveTransaction(final Transaction tx) {
        try {
            dbUtils.saveTransaction(tx);
        } catch (final IOException ex) {
            throw new RuntimeException("failed to save tx", ex);
        }
    }

    @Test
    public void saveAllTripEventsWritesEveryEventOnTheTrip() {
        final TripEvent one = new TripEvent();
        final TripEvent two = new TripEvent();
        final Trip trip = Trip.builder()
                .id("all-te-" + RandomData.genAlpha(6)).title("All Events")
                .tripEvents(new ArrayList<>(List.of(one, two)))
                .build();
        assertTrue(dbUtils.saveAllTripEvents(trip));
        assertEquals(dbUtils.getTripEvent(one.getId(), Cached.NO).getId(), one.getId());
        assertEquals(dbUtils.getTripEvent(two.getId(), Cached.NO).getId(), two.getId());
    }

    /** The near-cache tuning reader: a stored value parses (trimmed); garbage falls back to the default. */
    @Test
    public void nearCacheTuningParsesSettingsAndFallsBackOnGarbage() {
        final SettingDef ttl = KnownSettings.CACHE_NEAR_TTL_SECONDS;
        final Optional<Config> original = dbUtils.getConfig(ttl.getName(), Cached.NO);
        try {
            assertTrue(dbUtils.saveConfig(new Config(ttl.getName(), " 123 ", Config.Type.INT,
                    null, null, null)));
            assertEquals(DAO.settingSeconds(ttl), 123L, "A stored value wins, whitespace tolerated");
            assertTrue(dbUtils.saveConfig(new Config(ttl.getName(), "not-a-number", Config.Type.INT,
                    null, null, null)));
            assertEquals(DAO.settingSeconds(ttl), ttl.longDefault(),
                    "Unparseable settings fall back to the declared default, never throw");
            final long[] tuning = DAO.readNearCacheTuning();
            assertEquals(tuning.length, 2);
            assertEquals(tuning[0], ttl.longDefault());
            assertEquals(tuning[1], DAO.settingSeconds(KnownSettings.CACHE_NEAR_CHECK_SECONDS));
        } finally {
            // Put the row back so no later test reads this test's garbage.
            dbUtils.saveConfig(original.orElse(new Config(ttl.getName(), ttl.getDefaultValue(),
                    Config.Type.INT, null, null, null)));
        }
    }

    /**
     * The template/content cache-clear escape hatches, on an ISOLATED facade instance (never the shared
     * singleton -- a clear here must not disturb the suite's seeded stores). The two DAOs deliberately
     * differ after a clear with soft revalidate off (the in-memory client): getAllTemplates re-SCANS the
     * store (its explicit not-authoritative guard), while a content SECTION listing answers empty until
     * rows are re-put -- the trap behind "never press Refresh from database in a webtest". Point lookups
     * heal either way (record fall-back / direct record read).
     */
    @Test
    public void cacheClearEscapeHatchesEmptyTheListingsButPointReadsHeal() throws Exception {
        final Constructor<DAO> ctor = DAO.class.getDeclaredConstructor(Persistence.class, CacheClient.class);
        ctor.setAccessible(true);
        final DAO dao = ctor.newInstance(new InMemoryPersistence(), new InMemoryCacheClient());

        final String id = "dao-clear-" + RandomData.genAlpha(6);
        final String section = "sec-" + id;
        assertTrue(dao.saveTemplate(new ContentTemplate(id, 1, "Name", "Desc", "<p>{{body}}</p>",
                null, LocalDateTime.now(), "test"), 3));
        assertTrue(dao.saveContent(new ContentInstance(id, section, "Title", id, 1,
                null, null, 0, 1, LocalDateTime.now(), "test"), 3));
        assertEquals(dao.getAllTemplates(Cached.NO).size(), 1);
        assertEquals(dao.getContentForSection(section, Cached.NO).size(), 1);

        dao.clearTemplateCache();
        dao.clearContentCache();
        assertEquals(dao.getAllTemplates(Cached.NO).size(), 1,
                "The template listing re-scans the store when the cleared cache is not authoritative");
        assertTrue(dao.getContentForSection(section, Cached.NO).isEmpty(),
                "A content SECTION listing has no rebuild path: empty until rows are re-put");
        assertTrue(dao.getTemplate(id, Cached.NO).isPresent(),
                "A template point lookup falls back to the persistence record and heals");
        assertTrue(dao.getContent(id, Cached.NO).isPresent(),
                "A content point lookup reads the persistence record directly");
    }

    private Transaction createRandomTx(final Person.Id personId) {
        final String id = RandomData.genAlpha(7);
        final Person.Id userId = personId == null ? Person.Id.from(RandomData.genAlpha(8)) : personId;
        final String groupId = RandomData.genAlpha(17);
        final Transaction.Type type = TestRandom.randomEnum(Transaction.Type.class);
        final Transaction.TransactionType txType = TestRandom.randomEnum(Transaction.TransactionType.class);
        final LocalDateTime txDate = LocalDateTime.now()
                .plus(TestRandom.randomLong(MONTH_IN_MILLIS) - MONTH_IN_MILLIS, ChronoUnit.MILLIS);
        final float amount = TestRandom.randomFloat(1_000_000f);
        final String category = RandomData.genAlpha(9);
        final String note = RandomData.genAlpha(6);
        return new Transaction(id, userId, groupId, type, txType, txDate, amount, category, note);
    }
}
