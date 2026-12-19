package org.paulsens.trip.dynamo;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.paulsens.trip.metrics.PoolMetricPublisher;
import org.paulsens.trip.util.Env;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

/**
 * The real (deployed) {@link Persistence}: a synchronous DynamoDB client called from virtual threads.
 *
 * <p>Deliberately the SYNC client since the virtual-threads migration: a blocking socket read parks the
 * calling virtual thread (the JDK schedules it off its carrier), so nothing is gained by NIO here -- and
 * with no {@code CompletableFuture} in the path there is no completion thread whose safety anyone has to
 * reason about. The old async client ran DAO continuations (including Jackson parses that joined nested
 * futures) on the SDK's small {@code sdk-async-response} pool, with caller-runs overflow onto the Netty
 * event loop.</p>
 */
class DynamoPersistence implements Persistence {
    /**
     * The connection pool is the DynamoDB admission bound -- the explicit replacement for the implicit cap
     * the old 100-platform-thread Tomcat pool provided. Acquisition beyond the pool queues briefly
     * (better slow...) and then fails fast (...but not a pile-up). 200 since 2026-11-24 (owner): connections open
     * only on demand and close after 60 s idle, so the higher cap costs nothing in steady state and gives
     * headroom for cold-cache bursts (startup, a cache clear) as tables and traffic grow.
     */
    private static final int MAX_CONNECTIONS = 200;
    private static final Duration ACQUISITION_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ATTEMPT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);
    /** DynamoDB's own cap on the keys of one {@code BatchGetItem}. */
    static final int BATCH_GET_KEYS = 100;
    /**
     * How many times one batch's unprocessed keys are sent again (throttling, or the 16 MB response cap) before the
     * read fails: with the backoff below, about 1.5 s in all.
     */
    private static final int BATCH_GET_RETRIES = 5;
    private static final long BATCH_GET_BACKOFF_MILLIS = 50;

    private final DynamoDbClient client;

    DynamoPersistence() {
        this(resolveEndpoint());
    }

    /**
     * @param endpoint a DynamoDB endpoint to talk to instead of the real service, or null for AWS. Used to point
     *                 at DynamoDB Local -- by the test harness, and by anyone running the app against a local
     *                 engine rather than the account's real tables.
     */
    DynamoPersistence(final URI endpoint) {
        final DynamoDbClientBuilder builder = DynamoDbClient.builder()
                .region(Env.awsRegion())
                // Default chain: finds the ECS task role / instance role in AWS, and ~/.aws [default] on a laptop.
                .credentialsProvider(endpoint == null
                        ? DefaultCredentialsProvider.builder().build()
                        // A local engine accepts any credentials and there may be none configured; asking the
                        // default chain would fail before the first request.
                        : StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .httpClientBuilder(ApacheHttpClient.builder()
                        .maxConnections(MAX_CONNECTIONS)
                        .connectionAcquisitionTimeout(ACQUISITION_TIMEOUT))
                // Explicit timeouts rather than inherited defaults; a hung call must release its thread. The
                // publisher keeps the pool's per-minute peaks for the metrics (in memory only, no CloudWatch).
                .overrideConfiguration(o -> o.apiCallAttemptTimeout(ATTEMPT_TIMEOUT).apiCallTimeout(CALL_TIMEOUT)
                        .addMetricPublisher(PoolMetricPublisher.INSTANCE));
        if (endpoint != null) {
            builder.endpointOverride(endpoint);
        }
        this.client = builder.build();
    }

    /** Over a client the caller built: a test's stub, for the paths a real engine never takes (unprocessed keys). */
    DynamoPersistence(final DynamoDbClient client) {
        this.client = client;
    }

    /**
     * An explicit DynamoDB endpoint, or null to use the real service.
     *
     * <p>System property ONLY -- no environment fallback, on purpose, and the precedent is
     * {@code trip.cache.local.useConfigured}: a -D flag has to be typed into the launch command, while an
     * environment variable can arrive ambiently (an exported shell var, a copy-pasted task definition) and
     * silently repoint the production datastore at an endpoint that does not exist. The failure direction has
     * to be "a laptop talks to AWS", never "the deployment talks to nothing". Tests do not use this at all --
     * they pass the endpoint straight to the package-private constructor.
     */
    static URI resolveEndpoint() {
        final String endpoint = System.getProperty("trip.dynamo.endpoint");
        return (endpoint == null || endpoint.isBlank()) ? null : URI.create(endpoint.trim());
    }

    @Override
    public ScanResponse scan(final Consumer<ScanRequest.Builder> scanRequest) {
        return client.scan(scanRequest);
    }

    @Override
    public PutItemResponse putItem(final Consumer<PutItemRequest.Builder> putItemRequest) {
        return client.putItem(putItemRequest);
    }

    @Override
    public QueryResponse query(final Consumer<QueryRequest.Builder> queryRequest) {
        return client.query(queryRequest);
    }

    @Override
    public GetItemResponse getItem(final Consumer<GetItemRequest.Builder> getItemRequest) {
        return client.getItem(getItemRequest);
    }

    @Override
    public DeleteItemResponse deleteItem(final Consumer<DeleteItemRequest.Builder> delItemRequest) {
        return client.deleteItem(delItemRequest);
    }

    @Override
    public List<Map<String, AttributeValue>> scanAll(final Consumer<ScanRequest.Builder> scanRequest) {
        final List<Map<String, AttributeValue>> items = new ArrayList<>();
        for (final ScanResponse page : client.scanPaginator(scanRequest)) {
            items.addAll(page.items());
        }
        return items;
    }

    @Override
    public List<Map<String, AttributeValue>> queryAll(final Consumer<QueryRequest.Builder> queryRequest) {
        final List<Map<String, AttributeValue>> items = new ArrayList<>();
        for (final QueryResponse page : client.queryPaginator(queryRequest)) {
            items.addAll(page.items());
        }
        return items;
    }

    @Override
    public List<Map<String, AttributeValue>> getItems(final String table,
            final List<Map<String, AttributeValue>> keys, final boolean consistent) {
        // The service refuses a repeat only within one batch: checked here, a repeat fails wherever it falls.
        Persistence.requireDistinct(keys);
        final List<Map<String, AttributeValue>> found = new ArrayList<>(keys.size());
        for (int from = 0; from < keys.size(); from += BATCH_GET_KEYS) {
            found.addAll(getBatch(table, keys.subList(from, Math.min(keys.size(), from + BATCH_GET_KEYS)),
                    consistent));
        }
        return found;
    }

    /**
     * One {@code BatchGetItem} of at most {@link #BATCH_GET_KEYS} keys, sending what comes back unprocessed again with
     * a doubling backoff. A batch still unfinished after the retries FAILS the read rather than answer part of it: a
     * cache loader that took a partial answer would remember the missing rows as gone.
     */
    private List<Map<String, AttributeValue>> getBatch(final String table,
            final List<Map<String, AttributeValue>> keys, final boolean consistent) {
        final List<Map<String, AttributeValue>> found = new ArrayList<>(keys.size());
        List<Map<String, AttributeValue>> pending = keys;
        for (int attempt = 0; !pending.isEmpty(); attempt++) {
            if (attempt > BATCH_GET_RETRIES) {
                throw new IllegalStateException("BatchGetItem on " + table + " left " + pending.size()
                        + " keys unprocessed after " + BATCH_GET_RETRIES + " retries");
            }
            if (attempt > 0) {
                pause(BATCH_GET_BACKOFF_MILLIS << (attempt - 1));
            }
            final List<Map<String, AttributeValue>> asked = pending;
            final BatchGetItemResponse response = client.batchGetItem(b -> b.requestItems(Map.of(table,
                    KeysAndAttributes.builder().keys(asked).consistentRead(consistent).build())));
            found.addAll(response.responses().getOrDefault(table, List.of()));
            final KeysAndAttributes left = response.unprocessedKeys().get(table);
            pending = (left == null) ? List.of() : left.keys();
        }
        return found;
    }

    private static void pause(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying a BatchGetItem", ex);
        }
    }
}
