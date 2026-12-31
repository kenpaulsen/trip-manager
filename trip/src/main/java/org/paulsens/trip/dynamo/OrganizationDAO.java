package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheSupport;
import org.paulsens.trip.cache.PartitionScanCache;
import org.paulsens.trip.model.Organization;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * Organizations: the tenancy roots. The table is small (tens, someday low hundreds of rows) and org pickers
 * render on ordinary admin pages, so the whole table lives in ONE cache hash the way {@link MediaDAO}'s does --
 * a list is one HGETALL, and a save is visible to every instance at once.
 *
 * <p>Saves carry {@link FamilyDAO}-style optimistic versioning: version 0 may only CREATE, any other version
 * may only replace that exact stored version, and a lost race throws for the command layer to surface -- two
 * admins editing the same org serialize at this row. There is deliberately no delete: an organization with
 * historical trips and transactions must never vanish (deactivation can come later as a flag).
 */
public class OrganizationDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String ORG_TABLE = "organizations";
    static final String VERSION_ATTR = VersionedWrites.VERSION;
    private static final String ID = "id";
    private static final String CONTENT = "content";

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final PartitionScanCache<Organization> cache;
    /** False in local mode, where the cache never rebuilds and so may hold only the rows saved since a clear. */
    private final boolean rebuilds;

    protected OrganizationDAO(final ObjectMapper mapper, final Persistence persistence,
            final CacheClient cacheClient) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.rebuilds = CacheSupport.softRevalidateEnabled(cacheClient);
        this.cache = PartitionScanCache.<Organization>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.ORG_PREFIX)
                .loadedKey(CacheKeys.ORG_LOADED)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .loader(this::loadAllOrganizations)
                // One partition: pickers and the admin page want the whole (small) table.
                .partitioner(org -> CacheKeys.ORG_PARTITION)
                .fielder(org -> org.getId().getValue())
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(Organization.class, json))
                .build();
    }

    /**
     * Conditionally persist this organization and, on success, bump the object's version in place and write
     * through the cache. On a version conflict the object is left at its original version (so the caller can
     * re-read and retry) and the {@link ConditionalCheckFailedException} propagates.
     */
    protected Boolean saveOrganization(final Organization org) throws IOException {
        final long expected = org.getVersion();
        org.setVersion(expected + 1);
        final Map<String, AttributeValue> map = new HashMap<>();
        map.put(ID, AttributeValue.builder().s(org.getId().getValue()).build());
        map.put(CONTENT, AttributeValue.builder().s(mapper.writeValueAsString(org)).build());
        map.put(VERSION_ATTR, AttributeValue.builder().n(Long.toString(org.getVersion())).build());
        try {
            final boolean saved = persistence.putItem(
                    b -> VersionedWrites.conditionalPut(b, ORG_TABLE, map, ID, expected))
                    .sdkHttpResponse().isSuccessful();
            if (saved) {
                cache.put(org);
            } else {
                org.setVersion(expected);
            }
            return saved;
        } catch (final ConditionalCheckFailedException ex) {
            org.setVersion(expected);
            VersionedWrites.recacheStored(persistence, ORG_TABLE, Map.of(ID, map.get(ID)),
                    json -> rows.parse(Organization.class, json), cache::put);
            throw ex;
        }
    }

    protected Optional<Organization> getOrganization(final Organization.Id id) {
        if (id == null) {
            return Optional.empty();
        }
        return cache.getOne(CacheKeys.ORG_PARTITION, id.getValue(), () -> pointReadOrganization(id));
    }

    /**
     * Every organization, unsorted (the command layer orders for display). Callers need the WHOLE registry (a
     * trip list across every organization reads each one's keys), so where the cache cannot rebuild itself and
     * is not marked complete (local mode after a cache clear, which a later save refills with that one row) the
     * table is read instead ({@code isAuthoritative}).
     */
    protected List<Organization> getOrganizations() {
        if (!rebuilds && !cache.isAuthoritative()) {
            return loadAllOrganizations();
        }
        return cache.getPartition(CacheKeys.ORG_PARTITION);
    }

    public void clearCache() {
        cache.invalidate();
    }

    /**
     * The organization's row read from the table itself, past the cache, and a store failure PROPAGATES. For a
     * caller that must tell "there is no such organization" from "it could not be read" (the rule that takes a
     * grant out of effect): {@link #getOrganization} answers both as empty.
     */
    protected Optional<Organization> readOrganizationOrThrow(final Organization.Id id) {
        final Map<String, AttributeValue> key = Map.of(ID, AttributeValue.builder().s(id.getValue()).build());
        return Optional.ofNullable(rows.get(persistence, ORG_TABLE, key, Organization.class));
    }

    private Optional<Organization> pointReadOrganization(final Organization.Id id) {
        final Map<String, AttributeValue> key = Map.of(ID, AttributeValue.builder().s(id.getValue()).build());
        return rows.tryGet(persistence, ORG_TABLE, key, Organization.class);
    }

    private List<Organization> loadAllOrganizations() {
        return rows.scanAll(persistence, ORG_TABLE, Organization.class);
    }
}
