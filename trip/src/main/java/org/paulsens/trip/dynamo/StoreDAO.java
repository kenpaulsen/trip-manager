package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheSupport;
import org.paulsens.trip.cache.PartitionCache;
import org.paulsens.trip.cache.PointCache;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

/**
 * The three store tables (see {@code docs/store.md}). The organization is the partition key of every one, so the
 * partition IS the tenancy boundary: no read here answers across organizations except {@link #ordersOfBuyer},
 * which the command layer narrows to the organizations its caller's site reaches.
 *
 * <ul>
 *   <li>{@code store_settings} (PK orgId): ONE {@link StoreSettings} row per organization behind a
 *       {@link PointCache} that also remembers "none": the menu asks whether the store is open on every page
 *       view, of organizations that mostly have no store.</li>
 *   <li>{@code store_products} (PK orgId, SK productId): the catalog, options, variants and pictures inline,
 *       behind a per-org {@link PartitionCache} (the {@link WaiverDAO} shape).</li>
 *   <li>{@code store_orders} (PK orgId, SK orderId; sparse GSI {@code by-buyer}, PK buyerId, SK orderId):
 *       UNCACHED, like payments: an order is created once from whichever door finishes its payment, and a stale
 *       read would refund or hand over twice. The sort key starts with the order's UTC second, so a period is ONE
 *       {@code BETWEEN} key query; the partition grows for ever and is never read whole. There is NO delete: a
 *       seller keeps its sales and tax records, and the table's grant has none either.</li>
 * </ul>
 *
 * <p>Settings, products and an order's later changes are the {@link FamilyDAO} conditional put: version 0 only
 * creates, any other version only replaces that exact stored version, and a lost race throws
 * {@link ConditionalCheckFailedException} with the object's version restored, for the command layer to refuse as
 * "saved by someone else". No JVM lock anywhere: two tasks run during a deploy.
 */
public class StoreDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the tables for local mode. */
    static final String SETTINGS_TABLE = "store_settings";
    static final String PRODUCTS_TABLE = "store_products";
    static final String ORDERS_TABLE = "store_orders";
    static final String ORG_ID = "orgId";
    static final String PRODUCT_ID = "productId";
    static final String ORDER_ID = "orderId";
    /** The {@code by-buyer} GSI's partition key, promoted out of the order's JSON. */
    static final String BUYER_ID = "buyerId";
    static final String BY_BUYER = "by-buyer";
    private static final String CONTENT = "content";
    /** Below DynamoDB's 400 KB item cap with room for the key attributes and the version. */
    static final int MAX_ROW_BYTES = 350_000;
    /** The most orders one page read answers: the staff order list's page (public for its bean). */
    public static final int MAX_PAGE = 200;

    /** An order id's leading stamp: the UTC second, so ids sort by time as text. */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT);
    /** Bounds no order id reaches: every id starts with a digit of a four-digit year. */
    private static final String FIRST = "0";
    private static final String LAST = "9";

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final PointCache<StoreSettings> settings;
    private final PartitionCache<String, StoreProduct> products;

    protected StoreDAO(final ObjectMapper mapper, final Persistence persistence, final CacheClient cacheClient) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.settings = PointCache.<StoreSettings>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.STORE_SETTINGS_PREFIX)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .cacheMisses(true)
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(StoreSettings.class, json))
                .build();
        this.products = PartitionCache.<String, StoreProduct>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.STORE_PRODUCT_PREFIX)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .idGetter(StoreProduct::getProductId)
                .idFormatter(id -> id)
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(StoreProduct.class, json))
                .order(Comparator.comparingInt(StoreProduct::getSortOrder).thenComparing(StoreDAO::sortTitle)
                        .thenComparing(StoreProduct::getProductId))
                .build();
    }

    // ================================================================== settings

    protected Optional<StoreSettings> getSettings(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return Optional.empty();
        }
        return settings.get(orgId, this::loadSettings);
    }

    /**
     * Conditionally persists the organization's settings and writes them through the cache.
     *
     * @throws ConditionalCheckFailedException on a lost race, the version restored.
     * @throws IllegalArgumentException        when the row would not fit the item cap.
     */
    protected Boolean saveSettings(final StoreSettings row) throws IOException {
        requireFits(row, "The store settings are");
        final Map<String, AttributeValue> key = Map.of(ORG_ID, persistence.toStrAttr(row.getOrgId()));
        return versionedPut(SETTINGS_TABLE, key, Map.of(), ORG_ID, row, row.getVersion(), row::setVersion,
                StoreSettings.class, stored -> settings.put(row.getOrgId(), stored));
    }

    private StoreSettings loadSettings(final String orgId) {
        return rows.get(persistence, SETTINGS_TABLE, Map.of(ORG_ID, persistence.toStrAttr(orgId)),
                StoreSettings.class);
    }

    // ================================================================== products

    /** The organization's whole catalog, every status, in display order (sort order, then title). */
    protected List<StoreProduct> getProducts(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return List.of();
        }
        return products.getAll(orgId, () -> loadProducts(orgId));
    }

    /** The {@code (orgId, productId)} composite read IS the tenancy check: a foreign id simply misses. */
    protected Optional<StoreProduct> getProduct(final String orgId, final String productId) {
        if (orgId == null || orgId.isBlank() || productId == null || productId.isBlank()) {
            return Optional.empty();
        }
        return products.getOne(orgId, productId, () -> loadProducts(orgId));
    }

    /**
     * Conditionally persists a product and writes it through the cache.
     *
     * @throws ConditionalCheckFailedException on a lost race, the version restored.
     * @throws IllegalArgumentException        when the row would not fit the item cap.
     */
    protected Boolean saveProduct(final StoreProduct row) throws IOException {
        requireFits(row, "The product '" + row.getTitle() + "' is");
        final Map<String, AttributeValue> key = productKey(row.getOrgId(), row.getProductId());
        return versionedPut(PRODUCTS_TABLE, key, Map.of(), PRODUCT_ID, row, row.getVersion(), row::setVersion,
                StoreProduct.class, stored -> products.put(row.getOrgId(), stored));
    }

    /**
     * Removes a product row for good. The DAO asks nothing: whether a product MAY go (a draft never offered,
     * {@link StoreProduct#isDeletable}) is the command layer's rule, since anything an order names is archived.
     */
    protected Boolean deleteProduct(final String orgId, final String productId) {
        if (orgId == null || orgId.isBlank() || productId == null || productId.isBlank()) {
            return false;
        }
        final Map<String, AttributeValue> key = productKey(orgId, productId);
        final boolean deleted = persistence.deleteItem(b -> b.tableName(PRODUCTS_TABLE).key(key))
                .sdkHttpResponse().isSuccessful();
        return deleted && products.remove(orgId, productId);
    }

    private List<StoreProduct> loadProducts(final String orgId) {
        return rows.parseAll(StoreProduct.class, persistence.queryPartition(PRODUCTS_TABLE, ORG_ID, orgId));
    }

    private Map<String, AttributeValue> productKey(final String orgId, final String productId) {
        return Map.of(ORG_ID, persistence.toStrAttr(orgId), PRODUCT_ID, persistence.toStrAttr(productId));
    }

    private static String sortTitle(final StoreProduct product) {
        return (product.getTitle() == null) ? "" : product.getTitle().toLowerCase(Locale.ROOT);
    }

    // ================================================================== orders

    /**
     * Writes a new order, once: the idempotent half of finalizing a paid order, whichever door runs it. The row
     * is stored at version 1, so every later change is a versioned replace.
     *
     * @return true when this call created the row; false when the order already existed, which the caller
     *         treats as "already finalized" (it reads the stored row), never as an overwrite.
     */
    protected boolean createOrder(final StoreOrder order) throws IOException {
        final long before = order.getVersion();
        order.setVersion(1L);
        final Map<String, AttributeValue> item = new HashMap<>(orderKey(order.getOrgId(), order.getOrderId()));
        item.putAll(buyerIndex(order));
        item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(order)));
        item.put(VersionedWrites.VERSION, AttributeValue.builder().n("1").build());
        try {
            return persistence.putItem(b -> b.tableName(ORDERS_TABLE).item(item)
                            .conditionExpression("attribute_not_exists(#o)")
                            .expressionAttributeNames(Map.of("#o", ORDER_ID)))
                    .sdkHttpResponse().isSuccessful();
        } catch (final ConditionalCheckFailedException ex) {
            order.setVersion(before);
            return false;
        }
    }

    /** One order, read STRONGLY CONSISTENTLY: finalize, pickup and refund each decide on what is stored now. */
    protected Optional<StoreOrder> getOrder(final String orgId, final String orderId) {
        if (orgId == null || orgId.isBlank() || orderId == null || orderId.isBlank()) {
            return Optional.empty();
        }
        final Map<String, AttributeValue> key = orderKey(orgId, orderId);
        return Optional.ofNullable(rows.parseItem(StoreOrder.class,
                persistence.getItem(b -> b.tableName(ORDERS_TABLE).key(key).consistentRead(true)).item()));
    }

    /**
     * Replaces an existing order (its status, pickup and refund fields), conditioned on the version it was read
     * at.
     *
     * @throws ConditionalCheckFailedException on a lost race, the version restored: re-read and decide again.
     */
    protected Boolean saveOrder(final StoreOrder order) throws IOException {
        return versionedPut(ORDERS_TABLE, orderKey(order.getOrgId(), order.getOrderId()), buyerIndex(order),
                ORDER_ID, order, order.getVersion(), order::setVersion, StoreOrder.class, null);
    }

    /**
     * Every order of the organization created in {@code [fromInclusive, toExclusive)} (UTC), oldest first: the
     * reports' read. ONE key query bounded on the sort key and paginated to its end, so name a period: a null
     * bound is open, and both null is the whole partition, which only an export should ever ask for. A range
     * that ends before it starts is empty.
     */
    protected List<StoreOrder> queryOrders(final String orgId, final LocalDateTime fromInclusive,
            final LocalDateTime toExclusive) {
        if (orgId == null || orgId.isBlank()) {
            return List.of();
        }
        final String low = lowKey(fromInclusive);
        final String high = highKey(toExclusive);
        if (isEmptyRange(low, high)) {
            return List.of();
        }
        final Map<String, AttributeValue> values = rangeValues(orgId, low, high);
        return rows.parseAll(StoreOrder.class, persistence.queryAll(q -> q.tableName(ORDERS_TABLE)
                .keyConditionExpression("#o = :o AND #s BETWEEN :lo AND :hi")
                .expressionAttributeNames(Map.of("#o", ORG_ID, "#s", ORDER_ID))
                .expressionAttributeValues(values)));
    }

    /**
     * At most {@code limit} orders of the organization in the same range, NEWEST first, older than
     * {@code beforeOrderId} when one is given: the staff list's page, whose next page passes the last id it was
     * shown. Never more than {@link #MAX_PAGE}. A page shorter than {@code limit} is the end of the range.
     */
    protected List<StoreOrder> queryOrdersPage(final String orgId, final LocalDateTime fromInclusive,
            final LocalDateTime toExclusive, final String beforeOrderId, final int limit) {
        if (orgId == null || orgId.isBlank()) {
            return List.of();
        }
        final int want = Math.max(1, Math.min(limit, MAX_PAGE));
        final String cursor = (beforeOrderId == null || beforeOrderId.isBlank()) ? null : beforeOrderId;
        final String bound = highKey(toExclusive);
        // BETWEEN is inclusive, so the cursor's own row comes back first: one more is asked for, and it is dropped.
        final String high = (cursor != null && cursor.compareTo(bound) < 0) ? cursor : bound;
        final String low = lowKey(fromInclusive);
        if (isEmptyRange(low, high)) {
            // Also a cursor from before the range's start: nothing in the range is older than it.
            return List.of();
        }
        final Map<String, AttributeValue> values = rangeValues(orgId, low, high);
        final List<StoreOrder> page = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            final QueryResponse answer = newestFirst(values, want + 1, startKey);
            rows.parseAll(StoreOrder.class, answer.items()).stream()
                    .filter(order -> !order.getOrderId().equals(cursor))
                    .forEach(page::add);
            startKey = answer.hasLastEvaluatedKey() ? answer.lastEvaluatedKey() : null;
        } while (page.size() < want && startKey != null && !startKey.isEmpty());
        return page.size() > want ? new ArrayList<>(page.subList(0, want)) : page;
    }

    /** One bounded page of the range, newest first; {@code startKey} continues a page DynamoDB cut at 1 MB. */
    private QueryResponse newestFirst(final Map<String, AttributeValue> values, final int limit,
            final Map<String, AttributeValue> startKey) {
        return persistence.query(q -> q.tableName(ORDERS_TABLE)
                .keyConditionExpression("#o = :o AND #s BETWEEN :lo AND :hi")
                .expressionAttributeNames(Map.of("#o", ORG_ID, "#s", ORDER_ID))
                .expressionAttributeValues(values)
                .scanIndexForward(false)
                .limit(limit)
                .exclusiveStartKey(startKey));
    }

    /**
     * Every order one person placed, newest first, with EVERY organization: the index is keyed by the buyer
     * alone. The caller keeps the organizations it may show (one on a store page; a site's reach on a list) and
     * drops the rest; nothing may render this list as it is. Eventually consistent, like any index.
     */
    protected List<StoreOrder> ordersOfBuyer(final Person.Id buyerId) {
        if (buyerId == null) {
            return List.of();
        }
        return rows.parseAll(StoreOrder.class, persistence.queryAll(q -> q.tableName(ORDERS_TABLE)
                .indexName(BY_BUYER)
                .keyConditionExpression("#b = :b")
                .expressionAttributeNames(Map.of("#b", BUYER_ID))
                .expressionAttributeValues(Map.of(":b", persistence.toStrAttr(buyerId.getValue())))
                .scanIndexForward(false)));
    }

    /**
     * Whether no order id can lie in {@code [low, high]}: a range that ends before it starts. Answered here and
     * never asked of the table, because DynamoDB REFUSES a {@code BETWEEN} whose upper bound is below its lower
     * one (a 400 ValidationException, not an empty answer).
     */
    private static boolean isEmptyRange(final String low, final String high) {
        return low.compareTo(high) > 0;
    }

    private Map<String, AttributeValue> rangeValues(final String orgId, final String low, final String high) {
        return Map.of(":o", persistence.toStrAttr(orgId), ":lo", persistence.toStrAttr(low),
                ":hi", persistence.toStrAttr(high));
    }

    private static String lowKey(final LocalDateTime fromInclusive) {
        return (fromInclusive == null) ? FIRST : fromInclusive.format(STAMP);
    }

    /** The bare stamp sorts BEFORE every id of that second ("...00" is below "...00-{paymentId}"): exclusive. */
    private static String highKey(final LocalDateTime toExclusive) {
        return (toExclusive == null) ? LAST : toExclusive.format(STAMP);
    }

    private Map<String, AttributeValue> orderKey(final String orgId, final String orderId) {
        return Map.of(ORG_ID, persistence.toStrAttr(orgId), ORDER_ID, persistence.toStrAttr(orderId));
    }

    /** The index key of an order; none for an order with no buyer, which then stays out of the sparse index. */
    private Map<String, AttributeValue> buyerIndex(final StoreOrder order) {
        return (order.getBuyerId() == null) ? Map.of()
                : Map.of(BUYER_ID, persistence.toStrAttr(order.getBuyerId().getValue()));
    }

    // ================================================================== plumbing

    private void requireFits(final Object row, final String what) throws IOException {
        VersionedWrites.requireFits(mapper.writeValueAsString(row), MAX_ROW_BYTES,
                size -> what + " too large to store (" + size + " bytes; max " + MAX_ROW_BYTES + ").");
    }

    /**
     * The one versioned put of this class: the row is serialized AT its next version and stored only where the
     * table still holds the version it was read at ({@link VersionedWrites#conditionalPut}). A cached table
     * hands in its write-through, which also receives the STORED row after a lost race
     * ({@link VersionedWrites#recacheStored}); the uncached orders hand in none.
     *
     * @param key        the row's primary key.
     * @param indexed    the attributes a secondary index reads, beside the key.
     * @param createAttr the key attribute whose absence means "no such row yet".
     */
    private <T> Boolean versionedPut(final String table, final Map<String, AttributeValue> key,
            final Map<String, AttributeValue> indexed, final String createAttr, final T row, final long expected,
            final LongConsumer version, final Class<T> type, final Consumer<T> writeThrough) throws IOException {
        final Map<String, AttributeValue> item = new HashMap<>(key);
        item.putAll(indexed);
        item.put(VersionedWrites.VERSION, AttributeValue.builder().n(Long.toString(expected + 1)).build());
        version.accept(expected + 1);
        boolean stored = false;
        try {
            item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(row)));
            stored = persistence.putItem(b -> VersionedWrites.conditionalPut(b, table, item, createAttr, expected))
                    .sdkHttpResponse().isSuccessful();
        } catch (final ConditionalCheckFailedException ex) {
            if (writeThrough != null) {
                VersionedWrites.recacheStored(persistence, table, key, json -> rows.parse(type, json), writeThrough);
            }
            throw ex;
        } finally {
            if (!stored) {
                version.accept(expected);
            }
        }
        if (stored && writeThrough != null) {
            writeThrough.accept(row);
        }
        return stored;
    }
}
