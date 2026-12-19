package org.paulsens.trip.dynamo;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;

/**
 * {@link DynamoPersistence#getItems}' handling of the keys a {@code BatchGetItem} leaves unprocessed (throttling, the
 * 16 MB response cap), which DynamoDB Local never does. A batched read answers every row or fails: a cache loader that
 * took part of an album would remember the missing photos as gone.
 */
public class DynamoPersistenceBatchTest {
    private static final String TABLE = "media";

    private static Map<String, AttributeValue> key(final String id) {
        return Map.of("id", AttributeValue.builder().s(id).build());
    }

    private static BatchGetItemResponse answer(final List<Map<String, AttributeValue>> rows,
            final List<Map<String, AttributeValue>> unprocessed) {
        return BatchGetItemResponse.builder()
                .responses(Map.of(TABLE, rows))
                .unprocessedKeys(unprocessed.isEmpty() ? Map.of()
                        : Map.of(TABLE, KeysAndAttributes.builder().keys(unprocessed).build()))
                .build();
    }

    private static DynamoDbClient answering(final BatchGetItemResponse first, final BatchGetItemResponse... rest) {
        final DynamoDbClient client = Mockito.mock(DynamoDbClient.class);
        Mockito.when(client.batchGetItem(ArgumentMatchers.<Consumer<BatchGetItemRequest.Builder>>any()))
                .thenReturn(first, rest);
        return client;
    }

    @Test
    public void theUnprocessedKeysAreSentAgainUntilEveryRowIsRead() {
        final DynamoDbClient client = answering(answer(List.of(key("a")), List.of(key("b"))),
                answer(List.of(key("b")), List.of()));

        final List<Map<String, AttributeValue>> rows =
                new DynamoPersistence(client).getItems(TABLE, List.of(key("a"), key("b")), true);

        Assert.assertEquals(rows, List.of(key("a"), key("b")));
        Mockito.verify(client, Mockito.times(2))
                .batchGetItem(ArgumentMatchers.<Consumer<BatchGetItemRequest.Builder>>any());
    }

    /** The override is the only check that sees a repeat falling in two different 100-key batches. */
    @Test
    public void aKeyNamedTwiceIsRefusedBeforeTheServiceIsCalled() {
        final DynamoDbClient client = Mockito.mock(DynamoDbClient.class);

        Assert.assertThrows(IllegalArgumentException.class,
                () -> new DynamoPersistence(client).getItems(TABLE, List.of(key("a"), key("a")), true));
        Mockito.verifyNoInteractions(client);
    }

    @Test
    public void aBatchStillUnfinishedAfterTheRetriesFailsTheRead() {
        final BatchGetItemResponse stuck = answer(List.of(), List.of(key("a")));
        final DynamoDbClient client = answering(stuck);

        Assert.assertThrows(IllegalStateException.class,
                () -> new DynamoPersistence(client).getItems(TABLE, List.of(key("a")), true));
        Mockito.verify(client, Mockito.times(6))
                .batchGetItem(ArgumentMatchers.<Consumer<BatchGetItemRequest.Builder>>any());
    }

    @Test
    public void anInterruptWhileWaitingToRetryFailsTheReadAndKeepsTheInterrupt() {
        final DynamoDbClient client = answering(answer(List.of(), List.of(key("a"))));
        Thread.currentThread().interrupt();
        try {
            Assert.assertThrows(IllegalStateException.class,
                    () -> new DynamoPersistence(client).getItems(TABLE, List.of(key("a")), false));
            Assert.assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is not swallowed");
        } finally {
            Thread.interrupted();
        }
    }
}
