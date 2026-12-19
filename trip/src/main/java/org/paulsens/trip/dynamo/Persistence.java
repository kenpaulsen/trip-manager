package org.paulsens.trip.dynamo;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

/**
 * Abstracts the datastore. Since the virtual-threads migration these are plain BLOCKING calls: the caller's
 * (virtual) thread waits for the I/O, errors surface as ordinary thrown exceptions, and no continuation ever
 * runs on an SDK or Netty thread. The defaults implement a benign empty store so fakes only override what
 * they model.
 */
public interface Persistence {
    default PutItemResponse putItem(final Consumer<PutItemRequest.Builder> putItemRequest) {
        final PutItemResponse.Builder builder = PutItemResponse.builder();
        builder.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build());
        return builder.build();
    }

    default ScanResponse scan(final Consumer<ScanRequest.Builder> scanRequest) {
        return ScanResponse.builder().items(new ArrayList<>()).build();
    }

    default QueryResponse query(final Consumer<QueryRequest.Builder> queryRequest) {
        return QueryResponse.builder().items(new ArrayList<>()).build();
    }

    default GetItemResponse getItem(final Consumer<GetItemRequest.Builder> getItemRequest) {
        final GetItemRequest.Builder builder = GetItemRequest.builder();
        getItemRequest.accept(builder); // Populate it from the consumer
        final GetItemRequest giReq = builder.build();
        final Map<String, AttributeValue> attrs = (CredentialsDAO.PASS_TABLE.equals(giReq.tableName()))
                ? FakeData.getTestUserCreds(giReq) : null /*new HashMap<>()*/;
        return GetItemResponse.builder().item(attrs).build();
    }

    default DeleteItemResponse deleteItem(final Consumer<DeleteItemRequest.Builder> deleteItemRequest) {
        final DeleteItemResponse.Builder builder = DeleteItemResponse.builder();
        builder.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build());
        return builder.build();
    }

    /**
     * Scans the <em>entire</em> table, following pagination. The single-page {@link #scan} silently truncates at
     * the 1 MB response limit; loaders that feed the shared cache must use this instead. This default delegates to
     * {@link #scan} (one page) so fakes and tests keep their existing behavior.
     */
    default List<Map<String, AttributeValue>> scanAll(final Consumer<ScanRequest.Builder> scanRequest) {
        return scan(scanRequest).items();
    }

    /**
     * Runs a query, following pagination (see {@link #scanAll}). This default delegates to {@link #query} (one
     * page) so fakes and tests keep their existing behavior.
     *
     * <p><b>This ignores {@code limit}.</b> DynamoDB's {@code limit} caps a single <em>page</em>, not the total,
     * so a paginating read keeps fetching until the partition is exhausted. Use this only when you genuinely want
     * every matching item (a cache warm, an index rebuild). For a bounded read -- anything user-facing, or any
     * partition that grows without bound, such as a chat channel's message log -- call {@link #query} and take
     * the one page.
     */
    default List<Map<String, AttributeValue>> queryAll(final Consumer<QueryRequest.Builder> queryRequest) {
        return query(queryRequest).items();
    }

    /**
     * Every row of one partition: the query nearly every DAO's loader and trip-delete sweep makes. The key
     * name is always aliased, so no caller has to know which attribute names are reserved words. Built on
     * {@link #queryAll}, so it paginates, and deliberately NOT a consistent read (the callers are cache loaders
     * and sweeps, which never were).
     */
    default List<Map<String, AttributeValue>> queryPartition(final String table, final String pkName,
            final String pkValue) {
        return queryAll(qb -> qb.tableName(table)
                .keyConditionExpression("#p = :p")
                .expressionAttributeNames(Map.of("#p", pkName))
                .expressionAttributeValues(Map.of(":p", toStrAttr(pkValue))));
    }

    /** Refuses a key list that names a key twice, in the words DynamoDB's {@code BatchGetItem} uses. */
    static void requireDistinct(final List<Map<String, AttributeValue>> keys) {
        if (new HashSet<>(keys).size() != keys.size()) {
            throw new IllegalArgumentException("ValidationException: Provided list of item keys contains duplicates");
        }
    }

    /**
     * Point reads of many rows of ONE table by their full keys, strongly consistent when asked: one answer per key
     * that names a row, in no particular order (a key with no row is simply absent). This default reads them one at
     * a time through {@link #getItem}, which is all a fake needs; {@code DynamoPersistence} sends them 100 to a
     * {@code BatchGetItem} and retries what the service leaves unprocessed.
     *
     * <p>A key may be named ONCE. {@code BatchGetItem} fails the whole request on a repeated key, so every
     * implementation refuses one first ({@link #requireDistinct}): a default that read the row twice let a caller
     * that never de-duplicates pass every unit test and local run, then throw on each load in production.
     *
     * @throws IllegalArgumentException when {@code keys} names a key twice.
     */
    default List<Map<String, AttributeValue>> getItems(final String table,
            final List<Map<String, AttributeValue>> keys, final boolean consistent) {
        requireDistinct(keys);
        final List<Map<String, AttributeValue>> found = new ArrayList<>(keys.size());
        for (final Map<String, AttributeValue> key : keys) {
            final Map<String, AttributeValue> item =
                    getItem(b -> b.tableName(table).key(key).consistentRead(consistent)).item();
            if (item != null && !item.isEmpty()) {
                found.add(item);
            }
        }
        return found;
    }

    default AttributeValue toStrAttr(final String val) {
        return AttributeValue.builder().s(val).build();
    }

    default <T> List<T> sortList(final Collection<T> list, final Comparator<T> cmp) {
        final ArrayList<T> result = new ArrayList<>(list);
        result.sort(cmp);
        return result;
    }
}
