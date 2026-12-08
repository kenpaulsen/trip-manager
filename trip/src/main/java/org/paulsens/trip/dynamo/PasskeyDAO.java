package org.paulsens.trip.dynamo;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;

/**
 * The {@code passkeys} table: registered WebAuthn credentials, keyed by credential id.
 *
 * <p>Uncached like {@link CredentialsDAO} (rows authenticate; a stale read is a security bug). The by-user and
 * by-email lookups query two GSIs, {@code by-user} (PK {@code userId}) and {@code by-email} (PK {@code email},
 * SK {@code rpId}), both projecting every attribute: they run inside sign-in ceremonies, and a whole-table scan
 * per sign-in grows with every key anyone registers. GSI reads are eventually consistent, so a lookup straight
 * after a write can briefly miss or misname a key. That can refuse a sign-in or leave a re-stamp for the next
 * one ({@code PasskeyService.finishAssertion} re-stamps on use), but never sign in the wrong person: who signs
 * in comes from the credential's own row, a point read by credential id.
 *
 * <p>Rollout: the FIRST CDK deploy (the one that creates {@code by-user}) must land before this code. Until the
 * table has an index the task role has no grant on {@code table/passkeys/index/*}, and DynamoDB refuses with an
 * {@code AccessDeniedException}, which propagates: no scan fallback. CloudFormation adds the indexes one table
 * update at a time, so after that first deploy a query can still name {@code by-email} before it exists or while
 * it backfills. DynamoDB answers that with a {@code ValidationException} naming the index, and only that answer
 * falls back to the old scan (warned once per index, not per sign-in); every other failure propagates as before.
 * Each call tries the index again, so the scans stop on their own once it is readable.
 */
@Slf4j
public class PasskeyDAO {
    static final String PASSKEY_TABLE = "passkeys";
    static final String BY_USER = "by-user";
    static final String BY_EMAIL = "by-email";
    private static final String VALIDATION_EXCEPTION = "ValidationException";
    static final String CREDENTIAL_ID = "credentialId";
    static final String USER_ID = "userId";
    static final String EMAIL = "email";
    static final String USER_HANDLE = "userHandle";
    static final String PUBLIC_KEY = "publicKeyCose";
    static final String SIGN_COUNT = "signCount";
    static final String TRANSPORTS = "transports";
    static final String LABEL = "label";
    static final String RP_ID = "rpId";
    static final String CREATED = "created";
    static final String LAST_USED = "lastUsed";

    private final Persistence persistence;

    /** Indexes already reported unreadable: a rollout window logs one warning per index, not one per sign-in. */
    private final Set<String> warnedIndexes = ConcurrentHashMap.newKeySet();

    protected PasskeyDAO(final Persistence persistence) {
        this.persistence = persistence;
    }

    protected Optional<PasskeyCredential> getPasskey(final String credentialId) {
        if (credentialId == null || credentialId.isEmpty()) {
            return Optional.empty();
        }
        final GetItemResponse item = persistence.getItem(b -> b.tableName(PASSKEY_TABLE)
                .key(Map.of(CREDENTIAL_ID, AttributeValue.builder().s(credentialId).build())).build());
        // Emptiness, not hasItem(): the in-memory fake answers a miss with an explicit empty map.
        return (item.hasItem() && !item.item().isEmpty())
                ? Optional.of(fromItem(item.item())) : Optional.empty();
    }

    protected List<PasskeyCredential> getPasskeysForUser(final Person.Id userId) {
        // Empty is refused up front, not sent: DynamoDB rejects an empty key value with a ValidationException
        // that names no index, and the user id here can come from a client-supplied WebAuthn user handle.
        if (userId == null || userId.getValue() == null || userId.getValue().isEmpty()) {
            return List.of();
        }
        final String user = userId.getValue();
        return queryOrScan(BY_USER,
                qb -> qb.tableName(PASSKEY_TABLE)
                        .indexName(BY_USER)
                        .keyConditionExpression("#u = :u")
                        .expressionAttributeNames(Map.of("#u", USER_ID))
                        .expressionAttributeValues(Map.of(":u", AttributeValue.builder().s(user).build())),
                row -> user.equals(str(row, USER_ID)));
    }

    /** The credentials offered/excluded during a ceremony -- domain-scoped, like the browser itself. */
    protected List<PasskeyCredential> getPasskeysForEmailAndRp(final String email, final String rpId) {
        if (email == null || email.isEmpty() || rpId == null || rpId.isEmpty()) {
            return List.of();
        }
        final String lowEmail = email.toLowerCase(Locale.ROOT);
        return queryOrScan(BY_EMAIL,
                qb -> qb.tableName(PASSKEY_TABLE)
                        .indexName(BY_EMAIL)
                        .keyConditionExpression("#e = :e AND #r = :r")
                        .expressionAttributeNames(Map.of("#e", EMAIL, "#r", RP_ID))
                        .expressionAttributeValues(Map.of(
                                ":e", AttributeValue.builder().s(lowEmail).build(),
                                ":r", AttributeValue.builder().s(rpId).build())),
                row -> lowEmail.equals(str(row, EMAIL)) && rpId.equals(str(row, RP_ID)));
    }

    protected Boolean savePasskey(final PasskeyCredential passkey) {
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(CREDENTIAL_ID, AttributeValue.builder().s(passkey.getCredentialId()).build());
        item.put(USER_ID, AttributeValue.builder().s(passkey.getUserId().getValue()).build());
        item.put(EMAIL, AttributeValue.builder().s(passkey.getEmail()).build());
        item.put(USER_HANDLE, AttributeValue.builder().s(passkey.getUserHandle()).build());
        item.put(PUBLIC_KEY, AttributeValue.builder().s(passkey.getPublicKeyCose()).build());
        item.put(SIGN_COUNT, AttributeValue.builder().n(String.valueOf(passkey.getSignCount())).build());
        if (passkey.getTransports() != null) {
            item.put(TRANSPORTS, AttributeValue.builder().s(passkey.getTransports()).build());
        }
        if (passkey.getLabel() != null) {
            item.put(LABEL, AttributeValue.builder().s(passkey.getLabel()).build());
        }
        item.put(RP_ID, AttributeValue.builder().s(passkey.getRpId()).build());
        item.put(CREATED, AttributeValue.builder().n(String.valueOf(passkey.getCreated())).build());
        item.put(LAST_USED, AttributeValue.builder().n(String.valueOf(passkey.getLastUsed())).build());
        try {
            return persistence.putItem(b -> b.tableName(PASSKEY_TABLE).item(item))
                    .sdkHttpResponse().isSuccessful();
        } catch (final RuntimeException ex) {
            log.error("Failed to save passkey.", ex);
            return false;
        }
    }

    /**
     * Re-stamps this person's keys with the address their login just moved to. The row's email is a snapshot
     * taken at registration, and a snapshot that outlives the address it names is how a key ends up pointing
     * at somebody else's account -- so an email change re-stamps it rather than leaving it to rot.
     *
     * @return how many rows were rewritten.
     */
    protected int updateEmailForUser(final Person.Id userId, final String newEmail) {
        if (userId == null || newEmail == null || newEmail.isEmpty()) {
            return 0;
        }
        final String lowEmail = newEmail.toLowerCase(Locale.ROOT);
        int moved = 0;
        for (final PasskeyCredential passkey : getPasskeysForUser(userId)) {
            if (!lowEmail.equals(passkey.getEmail())) {
                passkey.setEmail(lowEmail);
                if (Boolean.TRUE.equals(savePasskey(passkey))) {
                    moved++;
                }
            }
        }
        return moved;
    }

    /** Owner-checked: the id names whose keys may be deleted, whatever the page sent. */
    protected Boolean deletePasskey(final String credentialId, final Person.Id owner) {
        final PasskeyCredential existing = getPasskey(credentialId).orElse(null);
        if (existing == null || owner == null || !owner.equals(existing.getUserId())) {
            return false;
        }
        try {
            return persistence.deleteItem(b -> b.tableName(PASSKEY_TABLE)
                            .key(Map.of(CREDENTIAL_ID, AttributeValue.builder().s(credentialId).build())))
                    .sdkHttpResponse().isSuccessful();
        } catch (final RuntimeException ex) {
            log.error("Failed to delete passkey.", ex);
            return false;
        }
    }

    /**
     * The index's rows for {@code query}; while that index is unreadable, the scan the lookups made before it
     * existed, filtered by {@code keep} (which must select exactly what the query would).
     */
    private List<PasskeyCredential> queryOrScan(final String index, final Consumer<QueryRequest.Builder> query,
            final Predicate<Map<String, AttributeValue>> keep) {
        return indexRowsOrScan(index, query, keep).stream()
                .map(PasskeyDAO::fromItem)
                .toList();
    }

    private List<Map<String, AttributeValue>> indexRowsOrScan(final String index,
            final Consumer<QueryRequest.Builder> query, final Predicate<Map<String, AttributeValue>> keep) {
        try {
            return persistence.queryAll(query);
        } catch (final DynamoDbException ex) {
            if (!isIndexNotReadable(ex, index)) {
                throw ex;
            }
            if (warnedIndexes.add(index)) {
                log.warn("Index {} on {} is not readable yet ({}); scanning the table until it is.",
                        index, PASSKEY_TABLE, ex.awsErrorDetails().errorMessage());
            }
            return persistence.scanAll(b -> b.tableName(PASSKEY_TABLE)).stream()
                    .filter(keep)
                    .toList();
        }
    }

    /**
     * Whether DynamoDB refused a query because {@code index} does not exist yet ("The table does not have the
     * specified index: by-user") or is still backfilling ("Cannot read from backfilling global secondary index:
     * by-user"). The SDK models no ValidationException class, so this matches the error code, and the message
     * must name the index: any other ValidationException (a bad key condition, an empty key value) is a bug
     * that must still surface, not be papered over by a scan.
     */
    static boolean isIndexNotReadable(final DynamoDbException ex, final String index) {
        final AwsErrorDetails details = ex.awsErrorDetails();
        if (details == null || !VALIDATION_EXCEPTION.equals(details.errorCode())) {
            return false;
        }
        final String message = (details.errorMessage() == null) ? ex.getMessage() : details.errorMessage();
        return message != null && message.contains(index)
                && message.toLowerCase(Locale.ROOT).contains("index");
    }

    private static PasskeyCredential fromItem(final Map<String, AttributeValue> item) {
        return new PasskeyCredential(
                str(item, CREDENTIAL_ID),
                Person.Id.from(str(item, USER_ID)),
                str(item, EMAIL),
                str(item, USER_HANDLE),
                str(item, PUBLIC_KEY),
                numberOrZero(item.get(SIGN_COUNT)),
                str(item, TRANSPORTS),
                str(item, LABEL),
                str(item, RP_ID),
                numberOrNull(item.get(CREATED)),
                numberOrNull(item.get(LAST_USED)));
    }

    private static String str(final Map<String, AttributeValue> item, final String name) {
        final AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static long numberOrZero(final AttributeValue value) {
        return (value == null || value.n() == null) ? 0L : Long.parseLong(value.n());
    }

    private static Long numberOrNull(final AttributeValue value) {
        return (value == null || value.n() == null) ? null : Long.valueOf(value.n());
    }
}
