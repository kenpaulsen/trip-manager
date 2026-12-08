package org.paulsens.trip.dynamo;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.LogCapture;
import org.testng.annotations.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

/**
 * {@link PasskeyDAO}'s two lookups read the {@code by-user} and {@code by-email} GSIs, and fall back to the old
 * table scan only while an index is not readable yet (the app can ship before the CDK deploy that creates it).
 * Each test owns its store, so rows from the rest of the suite never leak into an expected answer.
 */
public class PasskeyIndexTest {

    private static final String LOCAL = "localhost";
    private static final String UNITE = "unitetrip.com";
    private static final String VQP = "visitqueenofpeace.com";

    private final Person.Id alice = Person.Id.newInstance();
    private final Person.Id bob = Person.Id.newInstance();
    private final Person.Id carol = Person.Id.newInstance();

    /** A user with keys on two domains, a second key on one of them, and neighbors sharing a domain. */
    private List<PasskeyCredential> seed(final PasskeyDAO dao) {
        final List<PasskeyCredential> all = List.of(
                passkey("a-1", alice, "alice@example.org", LOCAL),
                passkey("a-2", alice, "alice@example.org", UNITE),
                passkey("a-3", alice, "alice@example.org", UNITE),
                passkey("b-1", bob, "bob@example.org", LOCAL),
                passkey("c-1", carol, "carol@example.org", VQP),
                passkey("c-2", carol, "carol@example.org", LOCAL));
        all.forEach(dao::savePasskey);
        return all;
    }

    @Test
    public void theIndexesAnswerWhatTheScanAnswered() {
        final IndexStore store = new IndexStore();
        final PasskeyDAO dao = new PasskeyDAO(store);
        final List<PasskeyCredential> all = seed(dao);

        for (final Person.Id who : List.of(alice, bob, carol, Person.Id.newInstance())) {
            assertEquals(Set.copyOf(dao.getPasskeysForUser(who)), oldScanForUser(all, who));
        }
        for (final String email : List.of("alice@example.org", "bob@example.org", "carol@example.org", "x@y.org")) {
            for (final String rpId : List.of(LOCAL, UNITE, VQP, "example.org")) {
                assertEquals(Set.copyOf(dao.getPasskeysForEmailAndRp(email, rpId)),
                        oldScanForEmail(all, email, rpId), email + " on " + rpId);
            }
        }
        assertEquals(dao.getPasskeysForEmailAndRp("alice@example.org", UNITE).size(), 2,
                "both of alice's keys on one domain, and neither of her other domain's");
        assertEquals(Set.copyOf(dao.getPasskeysForEmailAndRp("Alice@Example.ORG", UNITE)),
                oldScanForEmail(all, "alice@example.org", UNITE), "a mixed-case address finds the stored row");
        assertEquals(store.scans, 0, "no lookup scans once the indexes are readable");
    }

    @Test
    public void theQueriesNameTheIndexAndItsKeys() {
        final IndexStore store = new IndexStore();
        final PasskeyDAO dao = new PasskeyDAO(store);

        dao.getPasskeysForUser(alice);
        final QueryRequest byUser = store.queries.get(0);
        assertEquals(byUser.tableName(), PasskeyDAO.PASSKEY_TABLE);
        assertEquals(byUser.indexName(), PasskeyDAO.BY_USER);
        assertEquals(byUser.keyConditionExpression(), "#u = :u");
        assertEquals(byUser.expressionAttributeNames(), Map.of("#u", PasskeyDAO.USER_ID));
        assertEquals(byUser.expressionAttributeValues().get(":u").s(), alice.getValue());
        assertNull(byUser.consistentRead(), "a GSI refuses a consistent read");

        dao.getPasskeysForEmailAndRp("Alice@Example.org", UNITE);
        final QueryRequest byEmail = store.queries.get(1);
        assertEquals(byEmail.indexName(), PasskeyDAO.BY_EMAIL);
        assertEquals(byEmail.keyConditionExpression(), "#e = :e AND #r = :r");
        assertEquals(byEmail.expressionAttributeNames(),
                Map.of("#e", PasskeyDAO.EMAIL, "#r", PasskeyDAO.RP_ID));
        assertEquals(byEmail.expressionAttributeValues().get(":e").s(), "alice@example.org");
        assertEquals(byEmail.expressionAttributeValues().get(":r").s(), UNITE);
        assertNull(byEmail.consistentRead(), "a GSI refuses a consistent read");
    }

    @Test
    public void emptyKeysAreNeverSent() {
        final IndexStore store = new IndexStore();
        final PasskeyDAO dao = new PasskeyDAO(store);
        assertTrue(dao.getPasskeysForUser(Person.Id.from("")).isEmpty());
        assertTrue(dao.getPasskeysForUser(Person.Id.from(null)).isEmpty());
        assertTrue(dao.getPasskeysForEmailAndRp("a@b.org", "").isEmpty());
        assertTrue(store.queries.isEmpty(), "DynamoDB answers an empty key value with a 400, not an empty list");
    }

    /** The rollout window: an index not created yet, or still backfilling, scans once per call and warns once. */
    @Test
    public void anUnreadableIndexScansInsteadAndWarnsOncePerIndex() {
        final IndexStore store = new IndexStore();
        final PasskeyDAO dao = new PasskeyDAO(store);
        final List<PasskeyCredential> all = seed(dao);
        store.missing.add(PasskeyDAO.BY_USER);
        store.backfilling.add(PasskeyDAO.BY_EMAIL);

        try (LogCapture logged = LogCapture.of(PasskeyDAO.class)) {
            assertEquals(Set.copyOf(dao.getPasskeysForUser(alice)), oldScanForUser(all, alice));
            assertEquals(store.scans, 1, "one scan stands in for one query");
            assertEquals(Set.copyOf(dao.getPasskeysForUser(bob)), oldScanForUser(all, bob));
            assertEquals(Set.copyOf(dao.getPasskeysForEmailAndRp("Alice@example.org", UNITE)),
                    oldScanForEmail(all, "alice@example.org", UNITE));
            assertEquals(Set.copyOf(dao.getPasskeysForEmailAndRp("carol@example.org", VQP)),
                    oldScanForEmail(all, "carol@example.org", VQP));
            assertEquals(store.scans, 4);
            assertEquals(store.queries.size(), 4, "every call tries the index first, so scans stop once it exists");

            final List<String> warnings = logged.lines().stream()
                    .filter(line -> line.level() == Level.WARN)
                    .map(LogCapture.Line::message)
                    .toList();
            assertEquals(warnings.size(), 2, "one warning per index, not per sign-in: " + warnings);
            assertTrue(warnings.get(0).contains(PasskeyDAO.BY_USER), warnings.get(0));
            assertTrue(warnings.get(1).contains(PasskeyDAO.BY_EMAIL), warnings.get(1));
        }

        store.missing.clear();
        store.backfilling.clear();
        assertEquals(Set.copyOf(dao.getPasskeysForUser(alice)), oldScanForUser(all, alice));
        assertEquals(store.scans, 4, "a readable index is read, with no scan");
    }

    @Test
    public void everyOtherFailureStillPropagates() {
        final IndexStore store = new IndexStore();
        final PasskeyDAO dao = new PasskeyDAO(store);

        // A ValidationException about something else (here, a key condition) is a bug, not a rollout window.
        store.failure = validation("Query condition missed key schema element: userId");
        expectThrows(DynamoDbException.class, () -> dao.getPasskeysForUser(alice));
        // The right code naming the OTHER index is not this query's index being missing.
        store.failure = validation("The table does not have the specified index: " + PasskeyDAO.BY_EMAIL);
        expectThrows(DynamoDbException.class, () -> dao.getPasskeysForUser(alice));
        store.failure = ProvisionedThroughputExceededException.builder()
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("ProvisionedThroughputExceededException")
                        .errorMessage("throttled on index " + PasskeyDAO.BY_USER).build())
                .build();
        expectThrows(ProvisionedThroughputExceededException.class, () -> dao.getPasskeysForUser(alice));
        store.failure = DynamoDbException.builder().message("no details: " + PasskeyDAO.BY_EMAIL).build();
        expectThrows(DynamoDbException.class, () -> dao.getPasskeysForEmailAndRp("a@b.org", LOCAL));
        store.failure = new IllegalStateException("store down");
        expectThrows(IllegalStateException.class, () -> dao.getPasskeysForEmailAndRp("a@b.org", LOCAL));
        assertEquals(store.scans, 0, "nothing but an unreadable index may turn into a scan");
    }

    /** The matcher against what a real engine answers, not against a message this test made up. */
    @Test
    public void theRealEngineNamesTheMissingIndexTheWayTheMatcherExpects() {
        // The pass table has no by-user index, which is exactly the shape before the CDK deploy.
        final DynamoDbException refused = expectThrows(DynamoDbException.class,
                () -> DynamoLocal.persistence().queryAll(qb -> qb.tableName("pass")
                        .indexName(PasskeyDAO.BY_USER)
                        .keyConditionExpression("#u = :u")
                        .expressionAttributeNames(Map.of("#u", PasskeyDAO.USER_ID))
                        .expressionAttributeValues(Map.of(":u", AttributeValue.builder().s("x").build()))));
        assertTrue(PasskeyDAO.isIndexNotReadable(refused, PasskeyDAO.BY_USER), String.valueOf(refused));
        assertFalse(PasskeyDAO.isIndexNotReadable(refused, PasskeyDAO.BY_EMAIL), String.valueOf(refused));
    }

    /** Both key conditions are legal DynamoDB, which the fake can only promise. */
    @Test
    public void theLookupsWorkAgainstTheRealEngine() {
        final PasskeyDAO dao = new PasskeyDAO(DynamoLocal.persistence());
        final Person.Id who = Person.Id.from(DynamoLocal.uniqueId("pk-real"));
        final String email = DynamoLocal.uniqueId("pk-real") + "@example.org";
        final PasskeyCredential here = passkey(DynamoLocal.uniqueId("cred-here"), who, email, LOCAL);
        final PasskeyCredential there = passkey(DynamoLocal.uniqueId("cred-there"), who, email, UNITE);
        assertTrue(dao.savePasskey(here));
        assertTrue(dao.savePasskey(there));

        assertEquals(Set.copyOf(dao.getPasskeysForUser(who)), Set.of(here, there));
        assertEquals(dao.getPasskeysForEmailAndRp(email.toUpperCase(Locale.ROOT), LOCAL), List.of(here));
        assertEquals(dao.getPasskeysForEmailAndRp(email, UNITE), List.of(there));
        assertTrue(dao.getPasskeysForEmailAndRp(email, VQP).isEmpty());
    }

    private static Set<PasskeyCredential> oldScanForUser(final List<PasskeyCredential> all, final Person.Id who) {
        return all.stream().filter(pk -> pk.getUserId().equals(who)).collect(Collectors.toSet());
    }

    private static Set<PasskeyCredential> oldScanForEmail(final List<PasskeyCredential> all, final String email,
            final String rpId) {
        return all.stream()
                .filter(pk -> pk.getEmail().equals(email) && pk.getRpId().equals(rpId))
                .collect(Collectors.toSet());
    }

    private static PasskeyCredential passkey(final String credentialId, final Person.Id who, final String email,
            final String rpId) {
        final long now = Instant.now().getEpochSecond();
        return new PasskeyCredential(credentialId, who, email, "h-" + who.getValue(), "cose", 3,
                "internal,hybrid", "Laptop", rpId, now, now);
    }

    private static DynamoDbException validation(final String message) {
        // The cast: awsErrorDetails is declared on the SDK's generic builder, which builds an AwsServiceException.
        return (DynamoDbException) DynamoDbException.builder()
                .message(message)
                .statusCode(400)
                .awsErrorDetails(AwsErrorDetails.builder()
                        .errorCode("ValidationException")
                        .errorMessage(message)
                        .build())
                .build();
    }

    /**
     * The in-memory fake, recording each query and counting scans; it can refuse an index the way DynamoDB
     * does before that index exists or while it backfills, or fail every query with {@link #failure}.
     */
    private static final class IndexStore extends InMemoryPersistence {
        final List<QueryRequest> queries = new ArrayList<>();
        final Set<String> missing = new HashSet<>();
        final Set<String> backfilling = new HashSet<>();
        RuntimeException failure;
        int scans;

        @Override
        public QueryResponse query(final Consumer<QueryRequest.Builder> request) {
            final QueryRequest.Builder builder = QueryRequest.builder();
            request.accept(builder);
            final QueryRequest query = builder.build();
            queries.add(query);
            if (failure != null) {
                throw failure;
            }
            if (missing.contains(query.indexName())) {
                throw validation("The table does not have the specified index: " + query.indexName());
            }
            if (backfilling.contains(query.indexName())) {
                throw validation("Cannot read from backfilling global secondary index: " + query.indexName());
            }
            return super.query(request);
        }

        @Override
        public List<Map<String, AttributeValue>> scanAll(final Consumer<ScanRequest.Builder> request) {
            scans++;
            return super.scanAll(request);
        }
    }
}
