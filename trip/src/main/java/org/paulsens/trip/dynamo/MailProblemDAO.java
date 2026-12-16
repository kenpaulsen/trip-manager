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
import org.paulsens.trip.model.MailProblem;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * {@code mail_problems} (PK {@code address}): the addresses our mail cannot reach ({@code docs/mail-problems.md}).
 * Small (a handful of rows; an address is removed again when someone presses "Try again") and read on EVERY send,
 * so the whole table lives in ONE cache hash, the way airports and organizations do, and a send's lookup is one
 * hash read.
 *
 * <p>A later report for the same address overwrites the earlier one: what a person is shown is the latest thing
 * the mail service said.
 */
public class MailProblemDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String MAIL_PROBLEMS_TABLE = "mail_problems";
    static final String ADDRESS = "address";
    private static final String CONTENT = "content";

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final PartitionScanCache<MailProblem> cache;
    /** False in local mode, where the cache never rebuilds and so may hold only the rows saved since a clear. */
    private final boolean rebuilds;

    protected MailProblemDAO(final ObjectMapper mapper, final Persistence persistence,
            final CacheClient cacheClient) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.rebuilds = CacheSupport.softRevalidateEnabled(cacheClient);
        this.cache = PartitionScanCache.<MailProblem>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.MAIL_PROBLEM_PREFIX)
                .loadedKey(CacheKeys.MAIL_PROBLEM_LOADED)
                .softRevalidate(rebuilds)
                .loader(this::loadAll)
                .partitioner(problem -> CacheKeys.MAIL_PROBLEM_PARTITION)
                .fielder(MailProblem::address)
                // A lambda, not rows::toJson: a method reference null-checks rows here, a throw SpotBugs flags.
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(MailProblem.class, json))
                .build();
    }

    /** Stores (or replaces) the problem for its address and writes it through the cache. */
    protected boolean saveMailProblem(final MailProblem problem) throws IOException {
        final Map<String, AttributeValue> item = Map.of(
                ADDRESS, AttributeValue.builder().s(problem.address()).build(),
                CONTENT, AttributeValue.builder().s(mapper.writeValueAsString(problem)).build());
        final boolean saved = persistence.putItem(b -> b.tableName(MAIL_PROBLEMS_TABLE).item(item))
                .sdkHttpResponse().isSuccessful();
        if (saved) {
            cache.put(problem);
        }
        return saved;
    }

    /** Removes the address's problem, if any. Through {@code removeOne}: a whole-cache clear is a wipe locally. */
    protected void removeMailProblem(final String address) {
        final String key = MailProblem.addressOf(address);
        if (key == null) {
            return;
        }
        persistence.deleteItem(b -> b.tableName(MAIL_PROBLEMS_TABLE)
                .key(Map.of(ADDRESS, AttributeValue.builder().s(key).build())));
        cache.removeOne(CacheKeys.MAIL_PROBLEM_PARTITION, key);
    }

    /**
     * The problem for {@code address}, if any. Almost every address has none, so "not found" is the normal answer
     * here (for airports it is rare), and the hash can say it only once the whole table is loaded: an unloaded
     * hash sends each miss to the table, one read per recipient of every send. So the first lookup loads the
     * table (one consistent scan of a handful of rows) and marks the hash complete.
     */
    protected Optional<MailProblem> getMailProblem(final String address) {
        final String key = MailProblem.addressOf(address);
        if (key == null) {
            return Optional.empty();
        }
        if (rebuilds && !cache.isAuthoritative()) {
            cache.getPartition(CacheKeys.MAIL_PROBLEM_PARTITION);
        }
        return cache.getOne(CacheKeys.MAIL_PROBLEM_PARTITION, key, () -> pointRead(key));
    }

    /** Every stored problem, unsorted; read as {@link AirportDAO#getAirports} is. */
    protected List<MailProblem> getMailProblems() {
        if (!rebuilds && !cache.isAuthoritative()) {
            return loadAll();
        }
        return cache.getPartition(CacheKeys.MAIL_PROBLEM_PARTITION);
    }

    public void clearCache() {
        cache.invalidate();
    }

    private Optional<MailProblem> pointRead(final String address) {
        return rows.tryGet(persistence, MAIL_PROBLEMS_TABLE,
                Map.of(ADDRESS, AttributeValue.builder().s(address).build()), MailProblem.class);
    }

    private List<MailProblem> loadAll() {
        return rows.scanAll(persistence, MAIL_PROBLEMS_TABLE, MailProblem.class);
    }
}
