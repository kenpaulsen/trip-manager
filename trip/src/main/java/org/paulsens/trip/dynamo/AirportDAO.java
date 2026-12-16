package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheSupport;
import org.paulsens.trip.cache.PartitionScanCache;
import org.paulsens.trip.model.Airport;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * {@code airports} (PK {@code code}): the one airport list ({@code docs/airports.md}). Small (one row per airport
 * anyone has flown from, hundreds at most) and read by every flight editor's picker and by the message sweep, so
 * the whole table lives in ONE cache hash, the way organizations do.
 *
 * <p>A row is only ever CREATED here (a put conditional on the code being new): two people adding the same airport
 * at once keep the first, and nothing in the app rewrites an airport, so a zone someone checked can never be
 * changed under the flights that rely on it. A correction is an out-of-band write followed by
 * {@code DAO.invalidate(CacheScope.AIRPORT)}.
 */
public class AirportDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String AIRPORTS_TABLE = "airports";
    static final String CODE = "code";
    private static final String CONTENT = "content";

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final PartitionScanCache<Airport> cache;
    /** False in local mode, where the cache never rebuilds and so may hold only the rows saved since a clear. */
    private final boolean rebuilds;

    protected AirportDAO(final ObjectMapper mapper, final Persistence persistence, final CacheClient cacheClient) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.rebuilds = CacheSupport.softRevalidateEnabled(cacheClient);
        this.cache = PartitionScanCache.<Airport>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.AIRPORT_PREFIX)
                .loadedKey(CacheKeys.AIRPORT_LOADED)
                .softRevalidate(rebuilds)
                .loader(this::loadAll)
                .partitioner(airport -> CacheKeys.AIRPORT_PARTITION)
                .fielder(Airport::code)
                // A lambda, not rows::toJson: a method reference null-checks rows here, a throw SpotBugs flags.
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(Airport.class, json))
                .build();
    }

    /**
     * Stores a NEW airport and writes it through the cache.
     *
     * @return true when stored; false when that code is already in the list (the stored row is kept).
     */
    protected boolean addAirport(final Airport airport) throws IOException {
        final Map<String, AttributeValue> item = Map.of(
                CODE, AttributeValue.builder().s(airport.code()).build(),
                CONTENT, AttributeValue.builder().s(mapper.writeValueAsString(airport)).build());
        try {
            final boolean saved = persistence.putItem(b -> b.tableName(AIRPORTS_TABLE).item(item)
                    .conditionExpression("attribute_not_exists(#c)").expressionAttributeNames(Map.of("#c", CODE)))
                    .sdkHttpResponse().isSuccessful();
            if (saved) {
                cache.put(airport);
            }
            return saved;
        } catch (final ConditionalCheckFailedException taken) {
            // The code is listed, perhaps by a script the cache has not seen yet: cache the stored row, so the
            // caller's next read finds it rather than "not listed" until the next rebuild.
            VersionedWrites.recacheStored(persistence, AIRPORTS_TABLE, Map.of(CODE, item.get(CODE)),
                    json -> rows.parse(Airport.class, json), cache::put);
            return false;
        }
    }

    protected Optional<Airport> getAirport(final String code) {
        if (!Airport.isCode(code)) {
            return Optional.empty();
        }
        final String key = Airport.codeOf(code);
        return cache.getOne(CacheKeys.AIRPORT_PARTITION, key, () -> pointRead(key));
    }

    /**
     * Every airport, unsorted. Where the cache cannot rebuild itself and is not marked complete (local mode after a
     * cache clear) the table is read instead, as {@link OrganizationDAO#getOrganizations} does.
     */
    protected List<Airport> getAirports() {
        if (!rebuilds && !cache.isAuthoritative()) {
            return loadAll();
        }
        return cache.getPartition(CacheKeys.AIRPORT_PARTITION);
    }

    public void clearCache() {
        cache.invalidate();
    }

    private Optional<Airport> pointRead(final String code) {
        return rows.tryGet(persistence, AIRPORTS_TABLE,
                Map.of(CODE, AttributeValue.builder().s(code).build()), Airport.class);
    }

    private List<Airport> loadAll() {
        return rows.scanAll(persistence, AIRPORTS_TABLE, Airport.class);
    }
}
