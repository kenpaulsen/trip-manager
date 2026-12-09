package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.NoopCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * The three store tables ({@code docs/store.md}, "Tables"): one settings row per organization, a catalog
 * partition per organization, and orders that are created once, changed by versioned puts, read by a key range,
 * and never deleted. Every rule runs TWICE, against the local fake and against a real DynamoDB engine
 * ({@link DynamoLocal}): a conditional put or a key range that the fake accepts and the service refuses is how
 * a store would pass every test and fail on its first sale. Every organization here is a made-up id, so nothing
 * touches the two seeded stores; the last tests go through the {@code DAO} facade the beans call.
 */
public class StoreDAOTest {

    /** The first second of the range the order tests work in: far from today, so no other test's order lands here. */
    private static final LocalDateTime DAY = LocalDateTime.of(2031, 3, 14, 0, 0, 0);

    /** A {@link StoreDAO} over one datastore, with a cache of its own. */
    private record Engine(String name, Persistence persistence, StoreDAO dao) {
        @Override
        public String toString() {
            return name;
        }
    }

    @DataProvider
    public Object[][] engines() {
        return new Object[][] {{engine("the local fake", new InMemoryPersistence())},
                {engine("a real DynamoDB engine", DynamoLocal.persistence())}};
    }

    private static Engine engine(final String name, final Persistence persistence) {
        return new Engine(name, persistence, daoOver(persistence));
    }

    private static StoreDAO daoOver(final Persistence persistence) {
        return new StoreDAO(DAO.getInstance().getMapper(), persistence, new InMemoryCacheClient());
    }

    private static String org() {
        return "org-store-" + RandomData.genAlpha(10).toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ settings

    @Test(dataProvider = "engines")
    public void settingsAreOneRowPerOrganizationBehindAVersionedPut(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        assertTrue(dao.getSettings(org).isEmpty(), "none yet, and the miss is cached");
        final StoreSettings settings = StoreSettings.builder().orgId(org).enabled(true).name("Shop").build();
        settings.setSellerAddress("1 Main Street");

        assertTrue(dao.saveSettings(settings));

        assertEquals(settings.getVersion(), 1L, "version 0 creates the row at 1");
        assertEquals(dao.getSettings(org).orElseThrow(), settings, "the save writes through the cached miss");
        final StoreSettings stale = daoOver(engine).getSettings(org).orElseThrow();
        assertEquals(stale, settings, "what the STORE holds, the setter-populated seller address included");
        assertEquals(stale.getSellerAddress(), "1 Main Street");
        settings.setName("Shop, renamed");
        assertTrue(dao.saveSettings(settings));
        assertEquals(settings.getVersion(), 2L);

        stale.setName("A second editor's name");
        assertThrows(ConditionalCheckFailedException.class, () -> dao.saveSettings(stale));

        assertEquals(stale.getVersion(), 1L, "a lost race puts the object's version back");
        assertEquals(dao.getSettings(org).orElseThrow().getName(), "Shop, renamed",
                "and the cache holds the row that won");
        final StoreSettings again = StoreSettings.blank(org);
        assertThrows(ConditionalCheckFailedException.class, () -> dao.saveSettings(again));
        assertEquals(again.getVersion(), 0L, "version 0 only creates: a second create of the row is refused");
        assertTrue(dao.getSettings(null).isEmpty());
        assertTrue(dao.getSettings(" ").isEmpty());
        assertTrue(dao.getSettings(org()).isEmpty(), "another organization has none");
    }

    /** A second DAO over the same datastore with an EMPTY cache: what it reads is what the store holds. */
    private static StoreDAO daoOver(final Engine engine) {
        return daoOver(engine.persistence());
    }

    // ------------------------------------------------------------------ products

    @Test(dataProvider = "engines")
    public void productsAreAPartitionPerOrganizationInDisplayOrder(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final String other = org();
        final StoreProduct zebra = saved(dao, product(org, "Zebra mug", 1));
        final StoreProduct apple = saved(dao, product(org, "apple pin", 1));
        final StoreProduct first = saved(dao, product(org, "Last by name, first by order", 0));
        final StoreProduct theirs = saved(dao, product(other, "Theirs", 0));

        assertEquals(titles(daoOver(engine).getProducts(org)),
                List.of("Last by name, first by order", "apple pin", "Zebra mug"),
                "sort order, then title without case");
        assertEquals(dao.getProducts(org), List.of(first, apple, zebra), "the cached catalog is the same list");
        assertEquals(dao.getProduct(org, apple.getProductId()).orElseThrow(), apple);
        assertEquals(daoOver(engine).getProduct(org, apple.getProductId()).orElseThrow(), apple);
        assertTrue(dao.getProduct(org, theirs.getProductId()).isEmpty(),
                "the organization and the id together are the read: another organization's id misses");
        assertTrue(dao.getProduct(other, apple.getProductId()).isEmpty());
        assertEquals(titles(dao.getProducts(other)), List.of("Theirs"));
        assertEquals(dao.getProducts(null), List.of());
        assertEquals(dao.getProducts(" "), List.of());
        assertTrue(dao.getProduct(org, null).isEmpty());
        assertTrue(dao.getProduct(org, " ").isEmpty());
        assertTrue(dao.getProduct(null, apple.getProductId()).isEmpty());
        assertTrue(dao.getProduct(" ", apple.getProductId()).isEmpty());
        final StoreProduct untitled = saved(dao, StoreProduct.builder().orgId(org).productId(StoreIds.newId())
                .build());
        assertEquals(dao.getProducts(org).get(0), untitled,
                "a product with no title yet sorts as an empty one, never a failure");
    }

    @Test(dataProvider = "engines")
    public void aLostProductRaceRestoresTheVersionAndRecachesTheStoredRow(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final StoreProduct product = saved(dao, product(org, "Hoodie", 0));
        final StoreDAO otherServer = daoOver(engine);
        final StoreProduct stale = otherServer.getProduct(org, product.getProductId()).orElseThrow();
        product.setTitle("Hoodie, repriced");
        assertTrue(dao.saveProduct(product));
        assertEquals(product.getVersion(), 2L);

        stale.setTitle("Hoodie, the other editor");
        assertThrows(ConditionalCheckFailedException.class, () -> otherServer.saveProduct(stale));

        assertEquals(stale.getVersion(), 1L, "the version it was read at, so a reload can try again");
        assertEquals(otherServer.getProduct(org, product.getProductId()).orElseThrow().getTitle(),
                "Hoodie, repriced", "the loser's cache, which held the stale row, now holds the row that won");
        final StoreProduct twin = StoreProduct.builder().orgId(org).productId(product.getProductId()).build();
        assertThrows(ConditionalCheckFailedException.class, () -> dao.saveProduct(twin));
        assertEquals(twin.getVersion(), 0L, "an id already taken cannot be created again");
    }

    /** The cap is DynamoDB's and it counts BYTES: a row over it is refused here, with the version untouched. */
    @Test(dataProvider = "engines")
    public void anOversizedRowIsRefusedBeforeTheStore(final Engine engine) {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final StoreProduct huge = product(org, "Huge", 0);
        huge.setDescriptionHtml("\u010d".repeat(StoreDAO.MAX_ROW_BYTES / 2 + 1));
        final IllegalArgumentException refusal =
                Assert.expectThrows(IllegalArgumentException.class, () -> dao.saveProduct(huge));
        assertTrue(refusal.getMessage().startsWith("The product 'Huge' is too large to store ("),
                refusal.getMessage());
        assertEquals(huge.getVersion(), 0L);
        assertTrue(dao.getProduct(org, huge.getProductId()).isEmpty());

        final StoreSettings settings = StoreSettings.blank(org);
        settings.setIntroHtml("x".repeat(StoreDAO.MAX_ROW_BYTES + 1));
        assertTrue(Assert.expectThrows(IllegalArgumentException.class, () -> dao.saveSettings(settings))
                .getMessage().startsWith("The store settings are too large to store ("));
        assertEquals(settings.getVersion(), 0L);
    }

    @Test(dataProvider = "engines")
    public void aDeletedProductIsGoneFromTheStoreAndTheCache(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final StoreProduct kept = saved(dao, product(org, "Kept", 0));
        final StoreProduct draft = saved(dao, product(org, "Draft", 1));
        assertEquals(dao.getProducts(org).size(), 2);

        assertTrue(dao.deleteProduct(org, draft.getProductId()));

        assertEquals(dao.getProducts(org), List.of(kept), "the cached catalog");
        assertEquals(daoOver(engine).getProducts(org), List.of(kept), "and the store's");
        assertTrue(dao.getProduct(org, draft.getProductId()).isEmpty());
        assertFalse(dao.deleteProduct(org, null));
        assertFalse(dao.deleteProduct(org, " "));
        assertFalse(dao.deleteProduct(null, draft.getProductId()));
        assertFalse(dao.deleteProduct(" ", draft.getProductId()));
    }

    /** A put the store answers without success (no exception): false, and the row's version as it was. */
    @Test
    public void aPutTheStoreRefusesAnswersFalseWithTheVersionRestored() throws IOException {
        final Persistence refusing = Mockito.mock(Persistence.class, Mockito.CALLS_REAL_METHODS);
        final PutItemResponse failed = (PutItemResponse) PutItemResponse.builder()
                .sdkHttpResponse(SdkHttpResponse.builder().statusCode(500).build()).build();
        Mockito.doReturn(failed).when(refusing).putItem(ArgumentMatchers.any());
        final StoreDAO dao = new StoreDAO(DAO.getInstance().getMapper(), refusing, new NoopCacheClient());
        final StoreSettings settings = StoreSettings.blank("org-x");
        final StoreProduct product = product("org-x", "P", 0);
        final StoreOrder order = order("org-x", DAY, "pay-refused", null);
        order.setVersion(4L);

        assertFalse(dao.saveSettings(settings));
        assertFalse(dao.saveProduct(product));
        assertFalse(dao.saveOrder(order));

        assertEquals(settings.getVersion(), 0L);
        assertEquals(product.getVersion(), 0L);
        assertEquals(order.getVersion(), 4L, "the version the refused replace was asked to replace");
        assertFalse(dao.createOrder(order), "a create the store did not take created nothing");
    }

    // ------------------------------------------------------------------ orders: write once, then versioned

    @Test(dataProvider = "engines")
    public void anOrderIsCreatedOnceAndTheLoserAdoptsTheStoredOne(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final Person.Id buyer = Person.Id.newInstance();
        final StoreOrder first = order(org, DAY.plusHours(9), "pay-once", buyer);
        final StoreOrder second = order(org, DAY.plusHours(9), "pay-once", buyer);
        second.setBuyerName("The second door's copy");

        assertTrue(dao.createOrder(first), "this call created it");
        assertFalse(dao.createOrder(second), "the same order again: already finalized, and no error");

        assertEquals(first.getVersion(), 1L, "stored at version 1, so every later change is a versioned replace");
        assertEquals(second.getVersion(), 0L, "the loser's object is as it was");
        final StoreOrder stored = dao.getOrder(org, first.getOrderId()).orElseThrow();
        assertEquals(stored, first, "the loser adopts what is stored: the first writer's row, never overwritten");
        assertEquals(stored.getBuyerName(), "Buyer of pay-once");
        assertTrue(dao.getOrder(org(), first.getOrderId()).isEmpty(),
                "read by organization and id: another organization finds nothing");
        assertTrue(dao.getOrder(org, "20310314090000-nobody").isEmpty());
        assertTrue(dao.getOrder(null, first.getOrderId()).isEmpty());
        assertTrue(dao.getOrder(" ", first.getOrderId()).isEmpty());
        assertTrue(dao.getOrder(org, null).isEmpty());
        assertTrue(dao.getOrder(org, " ").isEmpty());
    }

    @Test(dataProvider = "engines")
    public void anOrdersLaterChangesAreVersionedPuts(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final StoreOrder order = order(org, DAY.plusHours(10), "pay-versioned", Person.Id.newInstance());
        assertTrue(dao.createOrder(order));
        final StoreOrder desk = dao.getOrder(org, order.getOrderId()).orElseThrow();
        final StoreOrder webhook = dao.getOrder(org, order.getOrderId()).orElseThrow();

        desk.setStatus(OrderStatus.READY_FOR_PICKUP);
        desk.setReadyAt(DAY.plusHours(11));
        assertTrue(dao.saveOrder(desk));
        assertEquals(desk.getVersion(), 2L);

        webhook.setRefundedCents(500L);
        webhook.addRefund(DAY.plusHours(12), 500L, 38L);
        assertThrows(ConditionalCheckFailedException.class, () -> dao.saveOrder(webhook));
        assertEquals(webhook.getVersion(), 1L, "the version is put back: re-read and decide again");

        final StoreOrder fresh = dao.getOrder(org, order.getOrderId()).orElseThrow();
        assertEquals(fresh.getStatus(), OrderStatus.READY_FOR_PICKUP, "the winner's change stands");
        assertEquals(fresh.getRefunds(), List.of(), "and nothing of the loser's was written");
        fresh.setRefundedCents(500L);
        fresh.addRefund(DAY.plusHours(12), 500L, 38L);
        assertTrue(dao.saveOrder(fresh));
        final StoreOrder read = dao.getOrder(org, order.getOrderId()).orElseThrow();
        assertEquals(read, fresh);
        assertEquals(read.getRefunds().size(), 1, "the dated refund rides the versioned put");
        assertEquals(read.getVersion(), 3L);
        final StoreOrder never = order(org, DAY.plusHours(10), "pay-never-created", null);
        never.setVersion(1L);
        assertThrows(ConditionalCheckFailedException.class, () -> dao.saveOrder(never));
        assertTrue(dao.getOrder(org, never.getOrderId()).isEmpty(), "a replace never creates an order");
    }

    // ------------------------------------------------------------------ orders: one BETWEEN on the sort key

    /**
     * {@code [from, to)} exactly: an order in the very second {@code from} names is in, one in the second
     * {@code to} names is out (its id sorts after the bare stamp), and a null bound is open.
     */
    @Test(dataProvider = "engines")
    public void aRangeOfOrdersIsFromInclusiveToExclusiveOldestFirst(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final String before = created(dao, org, DAY.minusSeconds(1), "pay-a");
        final String atFrom = created(dao, org, DAY, "pay-b");
        final String atFromToo = created(dao, org, DAY, "pay-z");
        final String inside = created(dao, org, DAY.plusHours(13), "pay-c");
        final String lastSecond = created(dao, org, DAY.plusDays(1).minusSeconds(1), "pay-d");
        final String atTo = created(dao, org, DAY.plusDays(1), "pay-e");
        created(dao, org(), DAY.plusHours(13), "pay-other-org");

        assertEquals(ids(dao.queryOrders(org, DAY, DAY.plusDays(1))),
                List.of(atFrom, atFromToo, inside, lastSecond), "the day, oldest first, both of its first second");
        assertEquals(ids(dao.queryOrders(org, null, DAY)), List.of(before),
                "an open start; the second the range ends on is not in it");
        assertEquals(ids(dao.queryOrders(org, DAY.plusDays(1), null)), List.of(atTo),
                "an open end; the second the range starts on is in it");
        assertEquals(ids(dao.queryOrders(org, null, null)),
                List.of(before, atFrom, atFromToo, inside, lastSecond, atTo), "both open: the whole partition");
        assertEquals(dao.queryOrders(org, DAY.plusDays(2), DAY.plusDays(3)), List.of());
        assertEquals(dao.queryOrders(org, DAY, DAY), List.of(), "from and to the same second: nothing is in it");
        assertEquals(dao.queryOrders(null, DAY, DAY.plusDays(1)), List.of());
        assertEquals(dao.queryOrders(" ", null, null), List.of());
    }

    /**
     * A range that ends before it starts holds nothing. DynamoDB itself REFUSES such a BETWEEN (a 400, "upper
     * bound must be greater than or equal to lower bound"), so the DAO answers before asking: a page's cursor
     * from before the range's start (a date filter changed between two pages) is the way a person gets there.
     */
    @Test(dataProvider = "engines")
    public void aRangeThatEndsBeforeItStartsHoldsNothingAndAsksTheStoreNothing(final Engine engine)
            throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final String early = created(dao, org, DAY.plusHours(1), "pay-early");
        created(dao, org, DAY.plusHours(5), "pay-late");

        assertEquals(dao.queryOrders(org, DAY.plusDays(1), DAY), List.of());
        assertEquals(dao.queryOrdersPage(org, DAY.plusDays(1), DAY, null, 5), List.of());
        assertEquals(dao.queryOrdersPage(org, DAY.plusHours(3), DAY.plusDays(1), early, 5), List.of(),
                "a cursor older than the range's start: nothing in the range is older than it");
    }

    /** Why the DAO answers first: the service refuses that key condition, and the local fake now says so too. */
    @Test(dataProvider = "engines")
    public void theStoreItselfRefusesABetweenWhoseUpperBoundIsBelowItsLower(final Engine engine) {
        final Map<String, AttributeValue> backwards = Map.of(":o", AttributeValue.builder().s(org()).build(),
                ":lo", AttributeValue.builder().s("20310315000000").build(),
                ":hi", AttributeValue.builder().s("20310314000000").build());

        final RuntimeException refusal = Assert.expectThrows(RuntimeException.class,
                () -> engine.persistence().query(q -> q.tableName(StoreDAO.ORDERS_TABLE)
                        .keyConditionExpression("#o = :o AND #s BETWEEN :lo AND :hi")
                        .expressionAttributeNames(Map.of("#o", StoreDAO.ORG_ID, "#s", StoreDAO.ORDER_ID))
                        .expressionAttributeValues(backwards)));

        assertTrue(refusal.getMessage().contains("BETWEEN operator requires upper bound to be greater than or "
                + "equal to lower bound"), engine + ": " + refusal.getMessage());
    }

    @Test(dataProvider = "engines")
    public void aPageOfOrdersIsNewestFirstAndContinuesBelowTheLastIdShown(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String org = org();
        final List<String> newestFirst = new ArrayList<>();
        for (int hour = 6; hour >= 1; hour--) {
            newestFirst.add(created(dao, org, DAY.plusHours(hour), "pay-" + hour));
        }
        final LocalDateTime to = DAY.plusDays(1);

        final List<StoreOrder> firstPage = dao.queryOrdersPage(org, DAY, to, null, 4);
        assertEquals(ids(firstPage), newestFirst.subList(0, 4), "newest first, no more than asked");
        final List<StoreOrder> secondPage = dao.queryOrdersPage(org, DAY, to, firstPage.get(3).getOrderId(), 4);
        assertEquals(ids(secondPage), newestFirst.subList(4, 6),
                "older than the last id shown, that row itself left out; shorter than asked is the end");
        assertEquals(dao.queryOrdersPage(org, DAY, to, secondPage.get(1).getOrderId(), 4), List.of(),
                "nothing older");

        assertEquals(ids(dao.queryOrdersPage(org, DAY, to, " ", 2)), newestFirst.subList(0, 2),
                "a blank cursor is none");
        assertEquals(ids(dao.queryOrdersPage(org, DAY, to, null, 0)), newestFirst.subList(0, 1),
                "a page holds at least one");
        assertEquals(ids(dao.queryOrdersPage(org, DAY, to, null, -5)), newestFirst.subList(0, 1));
        assertEquals(ids(dao.queryOrdersPage(org, DAY, to, null, Integer.MAX_VALUE)), newestFirst,
                "and never more than MAX_PAGE, which this range does not reach");
        assertEquals(ids(dao.queryOrdersPage(org, DAY.plusHours(3), DAY.plusHours(5), null, 9)),
                newestFirst.subList(2, 4), "the range bounds a page as it bounds a report: from in, to out");
        assertEquals(ids(dao.queryOrdersPage(org, DAY, DAY.plusHours(4), newestFirst.get(0), 9)),
                newestFirst.subList(3, 6),
                "a cursor above the range's end changes nothing: the range still ends where it ends");
        assertEquals(ids(dao.queryOrdersPage(org, null, null, null, 9)), newestFirst);
        assertEquals(dao.queryOrdersPage(null, DAY, to, null, 4), List.of());
        assertEquals(dao.queryOrdersPage(" ", DAY, to, null, 4), List.of());
        assertEquals(StoreDAO.MAX_PAGE, 200);
    }

    /** DynamoDB cuts a page at 1 MB: the read continues from the key it was cut at until the page is full. */
    @Test
    public void aPageDynamoCutShortIsContinuedFromItsLastKey() throws IOException {
        final Persistence store = Mockito.mock(Persistence.class, Mockito.CALLS_REAL_METHODS);
        final StoreDAO dao = new StoreDAO(DAO.getInstance().getMapper(), store, new NoopCacheClient());
        final Map<String, AttributeValue> cutAt = Map.of(StoreDAO.ORDER_ID, AttributeValue.builder().s("k").build());
        final QueryResponse cut = QueryResponse.builder().items(List.of(row("org-p", DAY.plusHours(3), "pay-3")))
                .lastEvaluatedKey(cutAt).build();
        final QueryResponse rest = QueryResponse.builder().items(List.of(row("org-p", DAY.plusHours(2), "pay-2"),
                row("org-p", DAY.plusHours(1), "pay-1"))).build();
        Mockito.doReturn(cut, rest).when(store).query(ArgumentMatchers.any());

        final List<StoreOrder> page = dao.queryOrdersPage("org-p", DAY, DAY.plusDays(1), null, 2);

        assertEquals(ids(page), List.of(StoreIds.orderId(DAY.plusHours(3), "pay-3"),
                StoreIds.orderId(DAY.plusHours(2), "pay-2")), "two reads, cut to the two asked for");
        Mockito.verify(store, Mockito.times(2)).query(ArgumentMatchers.any());
    }

    // ------------------------------------------------------------------ orders: the buyer index

    /**
     * The one read keyed by something other than the organization: a person's orders with EVERY organization.
     * That is why nothing may render it as it is; the bean above it keeps one organization's.
     */
    @Test(dataProvider = "engines")
    public void theBuyerIndexSpansOrganizationsSoItsCallerMustFilter(final Engine engine) throws IOException {
        final StoreDAO dao = engine.dao();
        final String orgA = org();
        final String orgB = org();
        final Person.Id buyer = Person.Id.newInstance();
        final String older = createdFor(dao, orgA, DAY.plusHours(1), "pay-older", buyer);
        final String newer = createdFor(dao, orgB, DAY.plusHours(2), "pay-newer", buyer);
        createdFor(dao, orgA, DAY.plusHours(3), "pay-theirs", Person.Id.newInstance());
        final String guest = createdFor(dao, orgA, DAY.plusHours(4), "pay-nobody", null);

        final List<StoreOrder> mine = dao.ordersOfBuyer(buyer);

        assertEquals(ids(mine), List.of(newer, older), "newest first, across both organizations");
        assertEquals(mine.stream().map(StoreOrder::getOrgId).toList(), List.of(orgB, orgA),
                "two organizations in one answer: narrow it before showing anything");
        assertEquals(ids(mine.stream().filter(order -> orgA.equals(order.getOrgId())).toList()), List.of(older));
        assertEquals(dao.ordersOfBuyer(Person.Id.newInstance()), List.of());
        assertEquals(dao.ordersOfBuyer(null), List.of());
        assertTrue(dao.getOrder(orgA, guest).isPresent(),
                "an order with no buyer is stored, and simply absent from the sparse index");

        final StoreOrder changed = dao.getOrder(orgA, older).orElseThrow();
        changed.setStatus(OrderStatus.PICKED_UP);
        assertTrue(dao.saveOrder(changed));
        assertEquals(dao.ordersOfBuyer(buyer).get(1).getStatus(), OrderStatus.PICKED_UP,
                "a versioned replace keeps the row in the index");
    }

    // ------------------------------------------------------------------ orders are never deleted

    /** A seller keeps its sales and tax records: there is no code path that deletes an order. */
    @Test
    public void nothingDeletesAnOrder() throws IOException {
        assertEquals(removers(StoreDAO.class), List.of("deleteProduct"), "the store DAO deletes products only");
        assertEquals(removers(DAO.class).stream().filter(name -> name.toLowerCase(Locale.ROOT).contains("store"))
                .toList(), List.of("deleteStoreProduct"), "and so does its facade");
        final String source = Files.readString(Path.of("src", "main", "java", "org", "paulsens", "trip", "dynamo",
                "StoreDAO.java"), StandardCharsets.UTF_8);
        final int delete = source.indexOf("deleteItem(");
        assertTrue(delete > 0 && source.indexOf("deleteItem(", delete + 1) < 0, "exactly one delete in the class");
        assertTrue(source.substring(delete, delete + 60).contains("PRODUCTS_TABLE"), "and it names the products");
    }

    private static List<String> removers(final Class<?> type) {
        // Not the compiler's own methods: a lambda inside deleteProduct is named after it.
        return Arrays.stream(type.getDeclaredMethods()).filter(method -> !method.isSynthetic())
                .map(Method::getName)
                .filter(name -> name.toLowerCase(Locale.ROOT).matches(".*(delete|remove|purge).*"))
                .sorted().distinct().toList();
    }

    // ------------------------------------------------------------------ the facade, its cache scope, the fake

    /** What the beans call: every facade method reaches its table, cached reads and uncached ones alike. */
    @Test
    public void theFacadeReadsAndWritesEveryStoreTable() throws IOException {
        final DAO dao = DAO.getInstance();
        final String org = org();
        assertTrue(dao.getStoreSettings(org, Cached.YES).isEmpty());
        final StoreSettings settings = StoreSettings.builder().orgId(org).name("Facade shop").build();
        assertTrue(dao.saveStoreSettings(settings));
        final StoreProduct mug = product(org, "Mug", 0);
        final StoreProduct draft = product(org, "Draft", 1);
        assertTrue(dao.saveStoreProduct(mug));
        assertTrue(dao.saveStoreProduct(draft));
        assertTrue(dao.deleteStoreProduct(org, draft.getProductId()));
        final Person.Id buyer = Person.Id.newInstance();
        final StoreOrder order = order(org, DAY.plusHours(8), "pay-facade", buyer);
        assertTrue(dao.createStoreOrder(order));
        assertFalse(dao.createStoreOrder(order(org, DAY.plusHours(8), "pay-facade", buyer)));
        order.setStatus(OrderStatus.READY_FOR_PICKUP);
        assertTrue(dao.saveStoreOrder(order));

        for (final Cached cached : Cached.values()) {
            assertEquals(dao.getStoreSettings(org, cached).orElseThrow(), settings, cached.name());
            assertEquals(dao.getStoreProducts(org, cached), List.of(mug), cached.name());
            assertEquals(dao.getStoreProduct(org, mug.getProductId(), cached).orElseThrow(), mug, cached.name());
        }
        assertEquals(dao.getStoreOrder(org, order.getOrderId()).orElseThrow(), order);
        assertEquals(dao.queryStoreOrders(org, DAY, DAY.plusDays(1)), List.of(order));
        assertEquals(dao.queryStoreOrdersPage(org, DAY, DAY.plusDays(1), null, 10), List.of(order));
        assertEquals(dao.getStoreOrdersOfBuyer(buyer), List.of(order));
    }

    @Test
    public void theStoreScopeClearsBothCachesAndTheRowsAreStillThere() throws IOException {
        final String org = org();
        final StoreSettings settings = StoreSettings.builder().orgId(org).name("Cached shop").build();
        assertTrue(DAO.getInstance().saveStoreSettings(settings));
        final StoreProduct product = product(org, "Cached", 0);
        assertTrue(DAO.getInstance().saveStoreProduct(product));
        assertEquals(DAO.getInstance().getStoreSettings(org, Cached.YES).orElseThrow(), settings);
        assertEquals(DAO.getInstance().getStoreProducts(org, Cached.YES), List.of(product));

        assertEquals(DAO.getInstance().invalidate(DAO.CacheScope.STORE),
                List.of(CacheKeys.STORE_SETTINGS_PREFIX, CacheKeys.STORE_PRODUCT_PREFIX),
                "settings and catalog; orders are never cached, so there is nothing of theirs to clear");

        // The trap this guards (InMemoryPersistence.TABLES): a cached table the local fake does not back lives in
        // the cache alone, so the first clear would have emptied every store, the two seeded ones included.
        assertEquals(DAO.getInstance().getStoreSettings(org, Cached.YES).orElseThrow(), settings,
                "the rows are in the store, so a cleared cache simply loads them again");
        assertEquals(DAO.getInstance().getStoreProducts(org, Cached.YES), List.of(product));
        assertEquals(DAO.getInstance().getStoreProduct(org, product.getProductId(), Cached.YES).orElseThrow(),
                product);
    }

    @Test
    public void theLocalFakeBacksAllThreeTablesUnderTheNamesTheInfrastructureDeclares() {
        final List<String> tables = List.of(StoreDAO.SETTINGS_TABLE, StoreDAO.PRODUCTS_TABLE, StoreDAO.ORDERS_TABLE);
        assertEquals(tables, List.of("store_settings", "store_products", "store_orders"));
        for (final String table : tables) {
            assertTrue(InMemoryPersistence.isRegistered(table), table + " must be in InMemoryPersistence.TABLES");
            assertTrue(DynamoLocal.tableNames().contains(table), table + " must be in the real-engine harness");
        }
        assertEquals(List.of(StoreDAO.ORG_ID, StoreDAO.PRODUCT_ID, StoreDAO.ORDER_ID, StoreDAO.BUYER_ID,
                StoreDAO.BY_BUYER), List.of("orgId", "productId", "orderId", "buyerId", "by-buyer"));
        assertTrue(CacheKeys.STORE_SETTINGS_PREFIX.endsWith("store_settings:")
                && CacheKeys.STORE_PRODUCT_PREFIX.endsWith("store_product:"));
    }

    /** With the cache off there is nothing to write through: every read is the store's own. */
    @Test
    public void theTablesWorkWithNoCacheAtAll() throws IOException {
        final StoreDAO dao = new StoreDAO(DAO.getInstance().getMapper(), new InMemoryPersistence(),
                new NoopCacheClient());
        final StoreSettings settings = StoreSettings.builder().orgId("org-n").name("No cache").build();
        final StoreProduct product = product("org-n", "Plain", 0);

        assertTrue(dao.saveSettings(settings));
        assertTrue(dao.saveProduct(product));

        assertEquals(dao.getSettings("org-n").orElseThrow(), settings);
        assertEquals(dao.getProducts("org-n"), List.of(product));
        assertEquals(dao.getProduct("org-n", product.getProductId()).orElseThrow(), product);
        assertTrue(daoOver(new InMemoryPersistence()).getSettings("org-n").isEmpty(),
                "a fake of its own: nothing is shared between two of them");
    }

    // ------------------------------------------------------------------ helpers

    private static StoreProduct product(final String org, final String title, final int sortOrder) {
        return StoreProduct.builder().orgId(org).productId(StoreIds.newId()).title(title).sortOrder(sortOrder)
                .variants(List.of(StoreVariant.builder().variantId(StoreIds.newId()).priceCents(1500L).build()))
                .build();
    }

    private static StoreProduct saved(final StoreDAO dao, final StoreProduct product) throws IOException {
        assertTrue(dao.saveProduct(product));
        return product;
    }

    private static StoreOrder order(final String org, final LocalDateTime at, final String paymentId,
            final Person.Id buyer) {
        return StoreOrder.builder().orderId(StoreIds.orderId(at, paymentId)).orderNumber("0314-TEST")
                .paymentId(paymentId).orgId(org).buyerId(buyer).buyerName("Buyer of " + paymentId)
                .totalCents(1500L).createdAt(at).build();
    }

    /** Creates an order of a new buyer; answers its id. */
    private static String created(final StoreDAO dao, final String org, final LocalDateTime at,
            final String paymentId) throws IOException {
        return createdFor(dao, org, at, paymentId, Person.Id.newInstance());
    }

    private static String createdFor(final StoreDAO dao, final String org, final LocalDateTime at,
            final String paymentId, final Person.Id buyer) throws IOException {
        final StoreOrder order = order(org, at, paymentId, buyer);
        assertTrue(dao.createOrder(order));
        return order.getOrderId();
    }

    /** An order as the table holds it: its JSON under {@code content}. */
    private static Map<String, AttributeValue> row(final String org, final LocalDateTime at, final String paymentId)
            throws IOException {
        final String json = DAO.getInstance().getMapper().writeValueAsString(order(org, at, paymentId, null));
        return Map.of("content", AttributeValue.builder().s(json).build());
    }

    private static List<String> ids(final List<StoreOrder> orders) {
        return orders.stream().map(StoreOrder::getOrderId).toList();
    }

    private static List<String> titles(final List<StoreProduct> products) {
        return products.stream().map(StoreProduct::getTitle).toList();
    }
}
