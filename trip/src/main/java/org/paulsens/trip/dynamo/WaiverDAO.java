package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheSupport;
import org.paulsens.trip.cache.PartitionCache;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.WaiverDocument;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * The two waiver tables (see {@code docs/waivers.md}).
 *
 * <ul>
 *   <li>{@code org_waivers} (PK orgId, SK id): an organization's documents, every published version inline,
 *       behind a per-org {@link PartitionCache} -- the {@link PaymentProcessorDAO} shape, the partition being
 *       the tenancy boundary. Saves are the {@link FamilyDAO} conditional put (version 0 only creates, any other
 *       version only replaces that exact stored version; a lost race throws with the version restored) and
 *       refuse a row over {@link #MAX_DOCUMENT_BYTES} before the store does.</li>
 *   <li>{@code waiver_acceptances} (PK tripId, SK personId#waiverId#version): the signatures, behind a per-trip
 *       {@link PartitionCache} (field = the sort key). WRITE-ONCE ({@code attribute_not_exists}), never updated
 *       and never deleted, so the app has no write that could leave a cached row stale: a new signature is
 *       written through only once the store accepted it, and a lost put leaves the first row standing. The
 *       store stays the record (the fake backs the table in local mode, so the cache is never the only copy);
 *       an out-of-band write is made visible with the {@code WAIVER} cache scope.</li>
 * </ul>
 */
public class WaiverDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the tables for local mode. */
    static final String WAIVERS_TABLE = "org_waivers";
    static final String ACCEPTANCES_TABLE = "waiver_acceptances";
    static final String ORG_ID = "orgId";
    static final String ID = "id";
    static final String TRIP_ID = "tripId";
    static final String SK = "sk";
    static final String VERSION_ATTR = VersionedWrites.VERSION;
    private static final String CONTENT = "content";
    /** Below DynamoDB's 400 KB item cap with room for the key attributes; every version counts toward it. */
    static final int MAX_DOCUMENT_BYTES = 350_000;

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final PartitionCache<String, WaiverDocument> cache;
    private final PartitionCache<String, WaiverAcceptance> acceptances;

    protected WaiverDAO(final ObjectMapper mapper, final Persistence persistence, final CacheClient cacheClient) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.cache = PartitionCache.<String, WaiverDocument>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.WAIVER_PREFIX)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .idGetter(WaiverDocument::getId)
                .idFormatter(id -> id)
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(WaiverDocument.class, json))
                .order(Comparator.comparing(WaiverDAO::sortTitle))
                .build();
        this.acceptances = PartitionCache.<String, WaiverAcceptance>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.WAIVER_ACCEPT_PREFIX)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .idGetter(WaiverAcceptance::getSortKey)
                .idFormatter(id -> id)
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(WaiverAcceptance.class, json))
                // Person, document, version: the order the uncached partition read always answered.
                .order(Comparator.comparing(WaiverAcceptance::getSortKey))
                .build();
    }

    // ================================================================== documents

    /**
     * Conditionally persists the document and, on success, leaves its version bumped and writes through the
     * cache. On a version conflict the version is restored, the STORED row is put into the cache
     * ({@link VersionedWrites#recacheStored}) and the exception propagates.
     *
     * @throws IllegalArgumentException when the serialized row would not fit the item cap.
     */
    protected Boolean saveDocument(final WaiverDocument doc) throws IOException {
        // Sized before the bump so a refused row keeps the version it was loaded with.
        VersionedWrites.requireFits(mapper.writeValueAsString(doc), MAX_DOCUMENT_BYTES,
                size -> "The document '" + doc.getTitle() + "' is too large to store (" + size
                        + " bytes with every version; max " + MAX_DOCUMENT_BYTES + ").");
        final long expected = doc.getVersion();
        doc.setVersion(expected + 1);
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(ORG_ID, persistence.toStrAttr(doc.getOrgId()));
        item.put(ID, persistence.toStrAttr(doc.getId()));
        item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(doc)));
        item.put(VERSION_ATTR, AttributeValue.builder().n(Long.toString(doc.getVersion())).build());
        try {
            final boolean saved = persistence.putItem(
                    b -> VersionedWrites.conditionalPut(b, WAIVERS_TABLE, item, ID, expected))
                    .sdkHttpResponse().isSuccessful();
            if (saved) {
                cache.put(doc.getOrgId(), doc);
            } else {
                doc.setVersion(expected);
            }
            return saved;
        } catch (final ConditionalCheckFailedException ex) {
            doc.setVersion(expected);
            VersionedWrites.recacheStored(persistence, WAIVERS_TABLE,
                    Map.of(ORG_ID, item.get(ORG_ID), ID, item.get(ID)), json -> rows.parse(WaiverDocument.class, json),
                    stored -> cache.put(doc.getOrgId(), stored));
            throw ex;
        }
    }

    protected List<WaiverDocument> getDocuments(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return List.of();
        }
        return cache.getAll(orgId, () -> loadDocuments(orgId));
    }

    /** The {@code (orgId, id)} composite read IS the tenancy check: a foreign id simply misses. */
    protected Optional<WaiverDocument> getDocument(final String orgId, final String id) {
        if (orgId == null || orgId.isBlank() || id == null || id.isBlank()) {
            return Optional.empty();
        }
        return cache.getOne(orgId, id, () -> loadDocuments(orgId));
    }

    private List<WaiverDocument> loadDocuments(final String orgId) {
        return rows.parseAll(WaiverDocument.class,
                persistence.queryPartition(WAIVERS_TABLE, ORG_ID, orgId));
    }

    private static String sortTitle(final WaiverDocument doc) {
        return (doc.getTitle() == null) ? "" : doc.getTitle().toLowerCase(java.util.Locale.ROOT);
    }

    // ================================================================== acceptances

    /**
     * Writes one acceptance, once, and writes it through the cache only when the store took it. A second write
     * of the same traveler, document and version is refused by the store; the caller treats that as "already
     * signed" (answers the stored row), never as an overwrite. The loser is never cached: the STORED row is
     * re-read and cached instead, so a cache that somehow lacks the first signature heals on the retry rather
     * than showing the traveler unsigned while every attempt to sign answers "already signed".
     *
     * @return true when this call created the row, false when one already existed.
     */
    protected boolean saveAcceptance(final WaiverAcceptance acceptance) throws IOException {
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(TRIP_ID, persistence.toStrAttr(acceptance.getTripId()));
        item.put(SK, persistence.toStrAttr(acceptance.getSortKey()));
        item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(acceptance)));
        try {
            final boolean saved = persistence.putItem(b -> b.tableName(ACCEPTANCES_TABLE).item(item)
                    .conditionExpression("attribute_not_exists(#s)")
                    .expressionAttributeNames(Map.of("#s", SK)))
                    .sdkHttpResponse().isSuccessful();
            if (saved) {
                acceptances.put(acceptance.getTripId(), acceptance);
            }
            return saved;
        } catch (final ConditionalCheckFailedException ex) {
            VersionedWrites.recacheStored(persistence, ACCEPTANCES_TABLE,
                    Map.of(TRIP_ID, item.get(TRIP_ID), SK, item.get(SK)),
                    json -> rows.parse(WaiverAcceptance.class, json),
                    stored -> acceptances.put(acceptance.getTripId(), stored));
            return false;
        }
    }

    /** Every acceptance on a trip, in sort-key order (person, document, version). */
    protected List<WaiverAcceptance> getAcceptances(final String tripId) {
        if (tripId == null || tripId.isBlank()) {
            return List.of();
        }
        return acceptances.getAll(tripId, () -> loadAcceptances(tripId));
    }

    /**
     * The trip's partition, read STRONGLY CONSISTENTLY, unlike the other partition loaders. A soft revalidate
     * removes every cached field its load did not return, and an eventually consistent query just after a
     * signature can miss that row: the traveler would then read as unsigned, and be refused registration, until
     * the next reload hours later. A trip's signatures are few and reloaded once per soft TTL, so the doubled
     * read units cost nothing.
     */
    private List<WaiverAcceptance> loadAcceptances(final String tripId) {
        return rows.parseAll(WaiverAcceptance.class, persistence.queryAll(q -> q.tableName(ACCEPTANCES_TABLE)
                .keyConditionExpression("#p = :p")
                .expressionAttributeNames(Map.of("#p", TRIP_ID))
                .expressionAttributeValues(Map.of(":p", persistence.toStrAttr(tripId)))
                .consistentRead(true)));
    }

    /** One traveler's acceptances on a trip. */
    protected List<WaiverAcceptance> getAcceptances(final String tripId, final Person.Id personId) {
        if (personId == null) {
            return List.of();
        }
        return getAcceptances(tripId).stream().filter(a -> personId.equals(a.getPersonId())).toList();
    }
}
