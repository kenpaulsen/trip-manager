package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

/**
 * Payment attempts (PK paymentId). Deliberately UNCACHED, like the credentials and remember-me DAOs: every
 * read either authorizes a capture or steers money, and a stale answer here double-charges. Volume is tiny
 * (a handful of rows per trip), so the reconciliation listing is a filtered scan, not an index.
 *
 * <p>Writes encode the state machine: {@link #createPayment} may only CREATE
 * ({@code attribute_not_exists}); {@link #transitionPayment} may only replace the exact stored status it was
 * told to expect. A lost race throws {@link ConditionalCheckFailedException} -- the caller re-reads and
 * discovers the other writer already advanced the payment (the concurrent return-page retry case).
 *
 * <p>One index, {@link #BY_PAYER} (2026-12-10): a payer's payments, so the Balance page and the payment page can
 * list the ones still in progress without a scan.
 */
@Slf4j
public class PaymentDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String PAYMENTS_TABLE = "payments";
    static final String PAYMENT_ID = "paymentId";
    static final String STATUS_ATTR = "paymentStatus";
    /** The payer's person id, top level for the {@link #BY_PAYER} index (2026-12-10). */
    static final String PAYER_ID = "payerId";
    /** When the payment was started (ISO local date-time, UTC), the index's sort key. */
    static final String CREATED_AT = "createdAt";
    /**
     * A payer's payments, newest first: partition {@link #PAYER_ID}, sort {@link #CREATED_AT}, projecting
     * {@link #STATUS_ATTR}. Infrastructure-defined (the pages repo's CDK, setup-instructions.txt).
     */
    static final String BY_PAYER = "payerId-createdAt";
    private static final String CONTENT = "content";

    /** The stored names of the open statuses ({@link Payment.Status#isOpen}), for a raw index row's filter. */
    private static final Set<String> OPEN_STATUSES = Arrays.stream(Payment.Status.values())
            .filter(Payment.Status::isOpen).map(Payment.Status::name).collect(Collectors.toUnmodifiableSet());

    /** Whether the missing-index error was logged already (once per task: every Balance page would repeat it). */
    private volatile boolean indexMissingLogged;
    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;

    protected PaymentDAO(final ObjectMapper mapper, final Persistence persistence) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
    }

    protected Boolean createPayment(final Payment payment) throws IOException {
        final Map<String, AttributeValue> map = itemFor(payment);
        return persistence.putItem(b -> b.tableName(PAYMENTS_TABLE).item(map)
                        .conditionExpression("attribute_not_exists(#i)")
                        .expressionAttributeNames(Map.of("#i", PAYMENT_ID)))
                .sdkHttpResponse().isSuccessful();
    }

    /**
     * Persists the payment's CURRENT state, conditioned on the stored status still being
     * {@code expectedStatus}. The object's status field should already hold the NEW status.
     */
    protected Boolean transitionPayment(final Payment payment, final Payment.Status expectedStatus)
            throws IOException {
        final Map<String, AttributeValue> map = itemFor(payment);
        return persistence.putItem(b -> b.tableName(PAYMENTS_TABLE).item(map)
                        .conditionExpression("#s = :expected")
                        .expressionAttributeNames(Map.of("#s", STATUS_ATTR))
                        .expressionAttributeValues(Map.of(":expected",
                                AttributeValue.builder().s(expectedStatus.name()).build())))
                .sdkHttpResponse().isSuccessful();
    }

    protected Optional<Payment> getPayment(final String paymentId) {
        return getPaymentStored(paymentId).map(Stored::payment);
    }

    /**
     * A payment together with the exact stored JSON it was parsed from -- the token
     * {@link #replacePaymentIfUnchanged} compares against. The raw string, not a re-serialization: a row
     * written by an older build serializes differently today, and the lock must still work on it.
     */
    protected Optional<Stored> getPaymentStored(final String paymentId) {
        if (paymentId == null || paymentId.isBlank()) {
            return Optional.empty();
        }
        final Map<String, AttributeValue> key =
                Map.of(PAYMENT_ID, AttributeValue.builder().s(paymentId).build());
        // Strongly consistent, like the scan below: adoptWinner re-reads straight after losing a conditional put,
        // and a replica that has not caught up would hand it the pre-race row to capture or record a second time.
        final AttributeValue content = persistence.getItem(b -> b.key(key).consistentRead(true)
                .tableName(PAYMENTS_TABLE).build()).item().get(CONTENT);
        if (content == null) {
            return Optional.empty();
        }
        final Payment payment = rows.parse(Payment.class, content.s());
        return (payment == null) ? Optional.empty() : Optional.of(new Stored(payment, content.s()));
    }

    /**
     * An optimistic replace: persists the payment's CURRENT state only if the stored row is still byte-for-byte
     * the {@code expectedContent} it was read as. The compare-and-set for writes that do not change the status
     * (a refund total on a RECORDED payment), where {@link #transitionPayment}'s status condition would let two
     * concurrent writers each believe they won. Throws {@link ConditionalCheckFailedException} on a lost race.
     */
    protected Boolean replacePaymentIfUnchanged(final Payment payment, final String expectedContent)
            throws IOException {
        final Map<String, AttributeValue> map = itemFor(payment);
        return persistence.putItem(b -> b.tableName(PAYMENTS_TABLE).item(map)
                        .conditionExpression("#c = :expected")
                        .expressionAttributeNames(Map.of("#c", CONTENT))
                        .expressionAttributeValues(Map.of(":expected",
                                AttributeValue.builder().s(expectedContent).build())))
                .sdkHttpResponse().isSuccessful();
    }

    /** A payment plus the stored JSON it came from (the optimistic-lock token). */
    public record Stored(Payment payment, String content) {
    }

    /** Every stored payment (tiny table); the command layer filters for the reconciliation view. */
    protected List<Payment> getAllPayments() {
        return rows.scanAll(persistence, PAYMENTS_TABLE, Payment.class);
    }

    /**
     * The ids of a payer's payments that are not finished (CREATED or CAPTURED), newest first, from the
     * {@link #BY_PAYER} index. The index is eventually consistent and carries only the keys and the status, so
     * the caller reads each row strongly before trusting it.
     */
    protected List<String> openPaymentIdsOf(final Person.Id payerId) {
        return idsByPayer(payerId, true);
    }

    /** Every payment id of a payer, whatever its status, newest first (the Balance page's "View payment" links). */
    protected List<String> paymentIdsOf(final Person.Id payerId) {
        return idsByPayer(payerId, false);
    }

    /**
     * One {@link #BY_PAYER} query. A query the table refuses because the index is not there (the app deployed
     * before the infrastructure) answers no ids, logged once; any other failure (throttling, the network, a bad
     * expression) also answers none, but is logged every time, so it is never hidden behind that first line.
     */
    private List<String> idsByPayer(final Person.Id payerId, final boolean openOnly) {
        if (payerId == null || payerId.getValue() == null || payerId.getValue().isBlank()) {
            return List.of();
        }
        final List<Map<String, AttributeValue>> items;
        try {
            items = persistence.queryAll(q -> q.tableName(PAYMENTS_TABLE)
                    .indexName(BY_PAYER)
                    .keyConditionExpression("#p = :p")
                    .expressionAttributeNames(Map.of("#p", PAYER_ID))
                    .expressionAttributeValues(Map.of(":p", persistence.toStrAttr(payerId.getValue())))
                    .scanIndexForward(false));
        } catch (final RuntimeException ex) {
            if (!isMissingIndex(ex)) {
                log.warn("The {} index of {} could not be queried; payments by payer are not listed", BY_PAYER,
                        PAYMENTS_TABLE, ex);
            } else if (!indexMissingLogged) {
                indexMissingLogged = true;
                log.error("The {} index of {} is missing; payments by payer are not listed until it is built",
                        BY_PAYER, PAYMENTS_TABLE, ex);
            }
            return List.of();
        }
        final List<String> ids = new ArrayList<>();
        for (final Map<String, AttributeValue> item : items) {
            final AttributeValue status = item.get(STATUS_ATTR);
            final AttributeValue id = item.get(PAYMENT_ID);
            if (id != null && (!openOnly || (status != null && OPEN_STATUSES.contains(status.s())))) {
                ids.add(id.s());
            }
        }
        return ids;
    }

    /**
     * DynamoDB's answer to a query on an index the table does not have: a ValidationException naming it ("The
     * table does not have the specified index"), or a missing table.
     */
    static boolean isMissingIndex(final RuntimeException ex) {
        if (ex instanceof ResourceNotFoundException) {
            return true;
        }
        return ex instanceof DynamoDbException dynamo && dynamo.getMessage() != null
                && dynamo.getMessage().contains("specified index");
    }

    /**
     * The ONE builder of a stored row, so every put (create, transition, replace) carries the index's top-level
     * attributes: a put is a whole-item replace, and one that left them out would drop the row from the index.
     */
    private Map<String, AttributeValue> itemFor(final Payment payment) throws IOException {
        final Map<String, AttributeValue> map = new HashMap<>();
        map.put(PAYMENT_ID, AttributeValue.builder().s(payment.getPaymentId()).build());
        map.put(STATUS_ATTR, AttributeValue.builder().s(payment.getStatus().name()).build());
        if (payment.getPayerId() != null && payment.getPayerId().getValue() != null
                && payment.getCreatedAt() != null) {
            map.put(PAYER_ID, AttributeValue.builder().s(payment.getPayerId().getValue()).build());
            // The JSON's own spelling (Jackson writes ISO_LOCAL_DATE_TIME), so the backfill script, which copies it
            // from the content, and this put write the same string.
            map.put(CREATED_AT, AttributeValue.builder()
                    .s(DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(payment.getCreatedAt())).build());
        }
        map.put(CONTENT, AttributeValue.builder().s(mapper.writeValueAsString(payment)).build());
        return map;
    }
}
