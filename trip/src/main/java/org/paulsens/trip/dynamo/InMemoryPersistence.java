package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

/**
 * The in-memory datastore behind local mode and the tests.
 *
 * <p>Originally audit-only; generalized to a small PK/SK registry so {@link ChatDAO} (and any future table)
 * can round-trip under unit tests with the same honesty rules:
 *
 * <ul>
 *   <li>A conditional put's check and write are ONE atomic step, so of two racing puts with the same condition
 *       exactly one wins.</li>
 *   <li>A conditional put on an existing key FAILS rather than overwriting, and an {@code attribute_exists}
 *       or {@code #attr = :value} put on a MISSING key fails rather than creating it; {@code
 *       attribute_not_exists(#k) OR #attr = :value} creates, or replaces only a row whose attribute matches.</li>
 *   <li>Keys sort as STRINGS, not numbers — zero-padding is load-bearing.</li>
 *   <li>{@code scanIndexForward(false)} returns a partition newest-first.</li>
 *   <li>Unaliased reserved words in expressions are rejected the way DynamoDB would.</li>
 * </ul>
 */
public class InMemoryPersistence implements Persistence {

    /** Serializes fake people the same way PersonDAO does, so the scan looks like the real table. */
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    /**
     * DynamoDB reserved words this table's schema collides with.
     *
     * @see <a href="https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ReservedWords.html">
     *      DynamoDB reserved words</a>
     */
    private static final List<String> RESERVED = List.of("day", "timestamp", "year", "month", "hour", "second",
            "status", "name", "value", "size", "action", "message", "target", "source", "user");

    /**
     * Per-table key attribute names. Tables not listed fall through to the default no-op Persistence (empty
     * reads) so unrelated code paths keep working.
     */
    private static final Map<String, TableKeys> TABLES = Map.ofEntries(
            // People rows round-trip locally: a soft-deleted person is hidden by every lookup and dropped from
            // the cache, so the row is the only place one is, and finishing an old removal reads it back.
            Map.entry(PersonDAO.PERSON_TABLE, new TableKeys(PersonDAO.ID, null,
                    Map.of(PersonDAO.EMAIL_INDEX, new TableKeys(PersonDAO.EMAIL_ATTR, null)))),
            Map.entry(AuditDAO.AUDIT_TABLE, new TableKeys(AuditDAO.PARTITION, AuditDAO.SORT)),
            Map.entry(ChatDAO.CHANNELS_TABLE, new TableKeys(ChatDAO.ATTR_CHANNEL_ID, null)),
            Map.entry(ChatDAO.MEMBERS_TABLE, new TableKeys(ChatDAO.ATTR_CHANNEL_ID, ChatDAO.ATTR_PERSON_ID)),
            Map.entry(ChatDAO.MESSAGES_TABLE, new TableKeys(ChatDAO.ATTR_CHANNEL_ID, ChatDAO.ATTR_MSG_ID)),
            Map.entry(ChatDAO.REACTIONS_TABLE, new TableKeys(ChatDAO.ATTR_CHANNEL_ID, ChatDAO.ATTR_SK)),
            // Invite links must round-trip in local mode: the webtest mints, redeems and revokes them.
            Map.entry(ChatInviteDAO.INVITES_TABLE,
                    new TableKeys(ChatInviteDAO.CHANNEL_ID, ChatInviteDAO.SELECTOR)),
            // Chat photos made this table WRITTEN in local mode (album rows). Without a real fake behind
            // it, the rows lived only in the media cache -- and the first cache invalidation (any media
            // delete does one) silently emptied the whole trip album. The by-album index is real too: every
            // album read loads through it (it holds whole rows here; the DAO reads only their ids).
            Map.entry(MediaDAO.MEDIA_TABLE, new TableKeys(MediaDAO.ID, null, Map.of(
                    MediaDAO.BY_ALBUM, new TableKeys(MediaDAO.ALBUM, null)))),
            // Both content-template tables are written in local mode (admin dialogs + FakeData seeds); same
            // lesson as media -- without a real fake, rows live only in the cache.
            Map.entry(TemplateDAO.TEMPLATES_TABLE, new TableKeys("id", null)),
            Map.entry(ContentDAO.CONTENT_TABLE, new TableKeys("id", null)),
            // Like media, templates and content: privileges and settings (FakeData seeds the org roles; the admin
            // pages edit both). Their scan caches rebuild against this store whenever local mode runs on a real
            // Valkey (the pipeline's integration test), and a rebuild removes what its scan does not return:
            // unregistered, every scan came back empty and the first full read removed every seeded role
            // (pipeline run f3752b04). ScanCachedDAOTest fails for any scan-cached table missing here: it reads
            // through every DAO holding a PartitionScanCache, and counts them so that a new one cannot be left out.
            Map.entry(PrivilegesDAO.PRIVILEGE_TABLE, new TableKeys(PrivilegesDAO.NAME, null)),
            // Trips too, since their lists are per-organization keys a rebuild reconciles against a scan
            // (TripIndex): unregistered, the scan came back empty and the first rebuild on a real Valkey removed
            // every listed trip (the container webtests, 2026-12-01).
            Map.entry(TripDAO.TRIP_TABLE, new TableKeys("id", null)),
            Map.entry(ConfigDAO.CONFIG_TABLE, new TableKeys(ConfigDAO.NAME, null)),
            // Auth tokens (remember-me, API refresh/access) work fully in local mode (the webtest deletes
            // JSESSIONID and expects the cookie to restore the session), so the token rows need a real fake
            // store -- the legacy table too, or the lazy migration is untestable. Same for passkeys: the
            // webtest registers against a virtual authenticator and signs back in with it.
            // Real rows for logins too, so a test can create, read and delete one. A persona (admin*/user*)
            // with no stored row still resolves through FakeData in getItem, which is how local mode signs in.
            Map.entry(CredentialsDAO.PASS_TABLE, new TableKeys(CredentialsDAO.EMAIL, null)),
            Map.entry(AuthTokenDAO.AUTH_TOKENS_TABLE, new TableKeys(AuthTokenDAO.SELECTOR, null)),
            Map.entry(AuthTokenDAO.LEGACY_REMEMBER_TABLE, new TableKeys(AuthTokenDAO.SELECTOR, null)),
            // Both of its GSIs are real too: every sign-in ceremony looks keys up through them, so a fake without
            // them would leave local mode and the passkey webtest unable to sign anyone in.
            Map.entry(PasskeyDAO.PASSKEY_TABLE, new TableKeys(PasskeyDAO.CREDENTIAL_ID, null, Map.of(
                    PasskeyDAO.BY_USER, new TableKeys(PasskeyDAO.USER_ID, null),
                    PasskeyDAO.BY_EMAIL, new TableKeys(PasskeyDAO.EMAIL, PasskeyDAO.RP_ID)))),
            // Families are written in local mode (FakeData seeds one, the family page edits them), and
            // their optimistic-version puts must be honestly rejectable here or the race is untestable.
            Map.entry(FamilyDAO.FAMILY_TABLE, new TableKeys("id", null)),
            // Organizations follow the family rules (seeded + edited locally, version races must be real);
            // membership rows must round-trip so the org pages and the migration tooling are testable.
            Map.entry(OrganizationDAO.ORG_TABLE, new TableKeys("id", null)),
            // Airports: scan-cached like organizations, and written in local mode by the flight editor.
            Map.entry(AirportDAO.AIRPORTS_TABLE, new TableKeys(AirportDAO.CODE, null)),
            // Mail problems: scan-cached the same way, and written locally by the bounce webhook and "Try again".
            Map.entry(MailProblemDAO.MAIL_PROBLEMS_TABLE, new TableKeys(MailProblemDAO.ADDRESS, null)),
            Map.entry(OrgMemberDAO.ORG_MEMBERS_TABLE,
                    new TableKeys(OrgMemberDAO.ORG_ID, OrgMemberDAO.PERSON_ID)),
            // Processor configs round-trip locally (FakeData seeds FAKE configs; orgSettings edits them),
            // and their optimistic-version puts must be honestly rejectable.
            Map.entry(PaymentProcessorDAO.PROCESSORS_TABLE,
                    new TableKeys(PaymentProcessorDAO.ORG_ID, PaymentProcessorDAO.CONFIG_ID)),
            // Payments round-trip locally (the FAKE-processor flow is fully webtestable), and their
            // conditional state transitions must be honestly rejectable or the double-capture race is
            // untestable.
            // The by-payer index too: "Payments in progress" on the Balance page reads it.
            Map.entry(PaymentDAO.PAYMENTS_TABLE, new TableKeys(PaymentDAO.PAYMENT_ID, null, Map.of(
                    PaymentDAO.BY_PAYER, new TableKeys(PaymentDAO.PAYER_ID, PaymentDAO.CREATED_AT)))),
            // Lodging rows round-trip locally (FakeData seeds a hotel, the lodging pages edit them) and their
            // optimistic-version puts must be honestly rejectable: an accommodation's whole inventory is one row.
            Map.entry(LodgingDAO.ACCOMMODATIONS_TABLE, new TableKeys(LodgingDAO.ID, null)),
            Map.entry(LodgingDAO.OFFERS_TABLE, new TableKeys(LodgingDAO.TRIP_ID, LodgingDAO.ID)),
            // The by-accommodation GSI is real here too: the hotel's availability calendar is the only way
            // to see other trips' stays, so a fake that answered nothing would make it untestable.
            Map.entry(LodgingDAO.RESERVATIONS_TABLE, new TableKeys(LodgingDAO.TRIP_ID, LodgingDAO.ID,
                    Map.of(LodgingDAO.BY_ACCOMMODATION, new TableKeys(LodgingDAO.ACC_ID, LodgingDAO.STAY_END)))),
            Map.entry(LodgingDAO.BLOCKS_TABLE, new TableKeys(LodgingDAO.ACC_ID, LodgingDAO.ID)),
            Map.entry(LodgingDAO.RATE_PLANS_TABLE, new TableKeys(LodgingDAO.ACC_ID, LodgingDAO.ID)),
            Map.entry(BudgetDAO.BUDGETS_TABLE, new TableKeys(BudgetDAO.TRIP_ID, null)),
            Map.entry(ExpenseReportDAO.EXPENSES_TABLE, new TableKeys(ExpenseReportDAO.TRIP_ID, null)),
            Map.entry(WaiverDAO.WAIVERS_TABLE, new TableKeys(WaiverDAO.ORG_ID, WaiverDAO.ID)),
            Map.entry(WaiverDAO.ACCEPTANCES_TABLE, new TableKeys(WaiverDAO.TRIP_ID, WaiverDAO.SK)),
            Map.entry(ReminderDAO.REMINDERS_TABLE, new TableKeys(ReminderDAO.TRIP_ID, ReminderDAO.ITEM)),
            // Scheduled jobs: the ticker's claim is a versioned put that must be honestly refusable (two tickers,
            // one run), and both indexes are real because the scheduler reads nothing any other way. The due
            // index is sparse here as in DynamoDB: a finished job carries no "due" and drops out of it.
            Map.entry(JobDAO.JOBS_TABLE, new TableKeys(JobDAO.JOB_ID, null, Map.of(
                    JobDAO.DUE_INDEX, new TableKeys(JobDAO.DUE, JobDAO.DUE_AT),
                    JobDAO.BY_OWNER, new TableKeys(JobDAO.OWNER, JobDAO.RUN_AT)))),
            // The store round-trips locally (FakeData seeds two stores; the store pages edit and sell): settings
            // and products are versioned rows behind caches, and an order's create-once put and its by-buyer
            // index must be real, or a double finalize and "my orders" are untestable.
            Map.entry(StoreDAO.SETTINGS_TABLE, new TableKeys(StoreDAO.ORG_ID, null)),
            Map.entry(StoreDAO.PRODUCTS_TABLE, new TableKeys(StoreDAO.ORG_ID, StoreDAO.PRODUCT_ID)),
            Map.entry(StoreDAO.ORDERS_TABLE, new TableKeys(StoreDAO.ORG_ID, StoreDAO.ORDER_ID,
                    Map.of(StoreDAO.BY_BUYER, new TableKeys(StoreDAO.BUYER_ID, StoreDAO.ORDER_ID)))),
            // Forwarding routes are written in local mode (every organization save reconciles them), and their
            // one-owner-per-address put must be honestly refusable or the takeover guard is untestable.
            Map.entry(MailRouteDAO.MAIL_ROUTES_TABLE, new TableKeys(MailRouteDAO.ADDRESS, null)));

    /** "Create, or replace only my own row": {@code attribute_not_exists(#a) OR #o = :me} (the mail routes' put). */
    private static final java.util.regex.Pattern ABSENT_OR_EQUAL = java.util.regex.Pattern.compile(
            "^\\s*attribute_not_exists\\((#\\w+)\\)\\s+OR\\s+(#\\w+)\\s*=\\s*(:\\w+)\\s*$");

    /** table -> (pk -> (sk -> item)). sk is "" for PK-only tables. */
    private final Map<String, Map<String, Map<String, Map<String, AttributeValue>>>> store =
            new ConcurrentHashMap<>();

    /** Makes a put's condition check and its write one step. One lock for the store: the step is a map lookup. */
    private final Object putLock = new Object();

    /** Counts conditional rejections, so a test can assert a collision actually happened. */
    private final AtomicInteger rejections = new AtomicInteger();

    /** Whether this fake keeps real rows for the table (its scans and reads answer what was written). */
    static boolean isRegistered(final String tableName) {
        return TABLES.containsKey(tableName);
    }

    @Override
    public PutItemResponse putItem(final Consumer<PutItemRequest.Builder> request) {
        final PutItemRequest.Builder builder = PutItemRequest.builder();
        request.accept(builder);
        final PutItemRequest put = builder.build();
        final TableKeys keys = TABLES.get(put.tableName());
        if (keys == null) {
            return Persistence.super.putItem(request);
        }

        final Map<String, AttributeValue> item = put.item();
        final String pk = item.get(keys.pk).s();
        final String sk = keys.sk == null ? "" : item.get(keys.sk).s();
        final Map<String, Map<String, AttributeValue>> partition =
                store.computeIfAbsent(put.tableName(), t -> new ConcurrentHashMap<>())
                        .computeIfAbsent(pk, k -> new ConcurrentHashMap<>());
        // The check and the write are ONE step, as they are in DynamoDB. Unlocked, two threads could both pass
        // the same condition and both store: eight job tickers racing for one claim ran the job twice
        // (2026-12-15), which the real table can never do.
        synchronized (putLock) {
            return putIfConditionHolds(put, partition, sk, item);
        }
    }

    private PutItemResponse putIfConditionHolds(final PutItemRequest put,
            final Map<String, Map<String, AttributeValue>> partition, final String sk,
            final Map<String, AttributeValue> item) {
        final String condition = put.conditionExpression();
        final java.util.regex.Matcher absentOrEqual = ABSENT_OR_EQUAL.matcher(condition == null ? "" : condition);
        if (absentOrEqual.matches()) {
            if (put.expressionAttributeNames() == null
                    || !put.expressionAttributeNames().containsKey(absentOrEqual.group(1))) {
                throw new IllegalArgumentException("ValidationException: unresolved alias in condition: " + condition);
            }
            if (partition.containsKey(sk) && !aliasedEquals(put, partition.get(sk), absentOrEqual.group(2),
                    absentOrEqual.group(3))) {
                rejections.incrementAndGet();
                throw ConditionalCheckFailedException.builder().message("condition failed: " + condition).build();
            }
            return store(partition, sk, item);
        }
        final boolean notExists = condition != null && condition.contains("attribute_not_exists");
        if (notExists && partition.containsKey(sk)) {
            rejections.incrementAndGet();
            throw ConditionalCheckFailedException.builder().message("key exists: " + sk).build();
        }
        // "Only if the row is still there": the write a revocation must be able to beat (an invite's use
        // count). Honored here or a test of that race would pass against a store that recreates the row.
        final boolean mustExist = condition != null && !notExists && condition.contains("attribute_exists");
        if (mustExist && !partition.containsKey(sk)) {
            rejections.incrementAndGet();
            throw ConditionalCheckFailedException.builder().message("no such key: " + sk).build();
        }
        if (condition != null && !notExists && !mustExist && !equalityConditionHolds(put, partition.get(sk))) {
            rejections.incrementAndGet();
            throw ConditionalCheckFailedException.builder().message("condition failed: " + condition).build();
        }
        return store(partition, sk, item);
    }

    private static PutItemResponse store(final Map<String, Map<String, AttributeValue>> partition, final String sk,
            final Map<String, AttributeValue> item) {
        partition.put(sk, new HashMap<>(item));
        final PutItemResponse.Builder response = PutItemResponse.builder();
        response.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build());
        return response.build();
    }

    private static boolean isPersona(final String email) {
        final String low = email == null ? "" : email.toLowerCase(java.util.Locale.ROOT);
        return low.startsWith("admin") || low.startsWith("user");
    }

    @Override
    public GetItemResponse getItem(final Consumer<GetItemRequest.Builder> getItemRequest) {
        final GetItemRequest.Builder builder = GetItemRequest.builder();
        getItemRequest.accept(builder);
        final GetItemRequest giReq = builder.build();
        final TableKeys keys = TABLES.get(giReq.tableName());
        if (keys == null) {
            return Persistence.super.getItem(getItemRequest);
        }
        final Map<String, AttributeValue> key = giReq.key();
        final String pk = key.get(keys.pk).s();
        final String sk = keys.sk == null ? "" : key.get(keys.sk).s();
        final Map<String, AttributeValue> item = store
                .getOrDefault(giReq.tableName(), Map.of())
                .getOrDefault(pk, Map.of())
                .get(sk);
        if (CredentialsDAO.PASS_TABLE.equals(giReq.tableName()) && (item == null || isPersona(pk))) {
            // The local-mode personas (admin*/user*) always come from FakeData, never from a stored row: their
            // passwords are fixed by contract, and the tests share one store, so a test that set a persona's
            // password would otherwise lock every later test out of it.
            return Persistence.super.getItem(getItemRequest);
        }
        return GetItemResponse.builder().item(item == null ? Map.of() : item).build();
    }

    @Override
    public DeleteItemResponse deleteItem(
            final Consumer<DeleteItemRequest.Builder> deleteItemRequest) {
        final DeleteItemRequest.Builder builder = DeleteItemRequest.builder();
        deleteItemRequest.accept(builder);
        final DeleteItemRequest del = builder.build();
        final TableKeys keys = TABLES.get(del.tableName());
        if (keys == null) {
            return Persistence.super.deleteItem(deleteItemRequest);
        }
        final Map<String, AttributeValue> key = del.key();
        final String pk = key.get(keys.pk).s();
        final String sk = keys.sk == null ? "" : key.get(keys.sk).s();
        final Map<String, Map<String, AttributeValue>> partition =
                store.getOrDefault(del.tableName(), Map.of()).get(pk);
        if (partition != null) {
            partition.remove(sk);
        }
        final DeleteItemResponse.Builder response = DeleteItemResponse.builder();
        response.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build());
        return response.build();
    }

    /**
     * Table scans. A registered table reports what was written to it, and the {@code people} table the seeded
     * fake people as well; everything else stays empty (chat loaders do not scan).
     */
    @Override
    public List<Map<String, AttributeValue>> scanAll(
            final Consumer<software.amazon.awssdk.services.dynamodb.model.ScanRequest.Builder> request) {
        final software.amazon.awssdk.services.dynamodb.model.ScanRequest.Builder builder =
                software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder();
        request.accept(builder);
        // Registered tables scan what was actually written. Media needed this first (its cache reloads via
        // scanAll after an invalidation, so an empty answer silently erased the trip photo albums); the
        // template/content tables need it for the same loader shape plus their reference-check scan.
        final String tableName = builder.build().tableName();
        if (TABLES.containsKey(tableName)) {
            final List<Map<String, AttributeValue>> items = new ArrayList<>();
            for (final Map<String, Map<String, AttributeValue>> partition
                    : store.getOrDefault(tableName, Map.of()).values()) {
                items.addAll(partition.values());
            }
            if (PersonDAO.PERSON_TABLE.equals(tableName)) {
                addUnsavedFakePeople(items);
            }
            return items;
        }
        return Persistence.super.scanAll(request);
    }

    /**
     * The seeded fake people that no save has written yet: a store built before the seed ran (or never seeded)
     * still has to show them to the search index's cold scan, or every local search answers nothing.
     */
    private void addUnsavedFakePeople(final List<Map<String, AttributeValue>> items) {
        if (FakeData.getFakePeople() == null) {
            return;
        }
        final Set<String> saved = new HashSet<>();
        for (final Map<String, AttributeValue> item : items) {
            saved.add(item.get(PersonDAO.ID).s());
        }
        for (final org.paulsens.trip.model.Person person : FakeData.getFakePeople()) {
            if (saved.contains(person.getId().getValue())) {
                continue;
            }
            try {
                items.add(Map.of(
                        "id", AttributeValue.builder().s(person.getId().getValue()).build(),
                        "content", AttributeValue.builder().s(MAPPER.writeValueAsString(person)).build()));
            } catch (final com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException("Unable to serialize fake person " + person.getId(), ex);
            }
        }
    }

    /**
     * The whole-partition read. Delegates to {@link #query} because this fake holds everything in memory and so
     * has no 1 MB page limit to paginate around -- one "page" is always the complete answer.
     */
    @Override
    public List<Map<String, AttributeValue>> queryAll(
            final Consumer<QueryRequest.Builder> request) {
        return query(request).items();
    }

    /**
     * The bounded single-page read. This is the one that honors {@code limit}, so callers that must not walk a
     * whole partition (the chat message log) get the same truncation here as they do against real DynamoDB.
     */
    @Override
    public QueryResponse query(final Consumer<QueryRequest.Builder> request) {
        final QueryRequest.Builder builder = QueryRequest.builder();
        request.accept(builder);
        final QueryRequest query = builder.build();
        final TableKeys table = TABLES.get(query.tableName());
        if (table == null) {
            return Persistence.super.query(request);
        }
        final TableKeys keys = table.indexKeys(query.indexName());
        if (keys == null) {
            throw new IllegalArgumentException("ValidationException: The table does not have the specified index: "
                    + query.indexName());
        }
        if (query.indexName() != null && Boolean.TRUE.equals(query.consistentRead())) {
            // DynamoDB refuses it: a global secondary index is only ever eventually consistent.
            throw new IllegalArgumentException(
                    "ValidationException: Consistent reads are not supported on global secondary indexes");
        }

        rejectUnaliasedReservedWords(query.keyConditionExpression());
        rejectTwoConditionsOnTheSortKey(query.keyConditionExpression(), query.expressionAttributeNames(), keys);

        for (final String alias : aliasesIn(query.keyConditionExpression())) {
            if (query.expressionAttributeNames() == null
                    || !query.expressionAttributeNames().containsKey(alias)) {
                throw new IllegalArgumentException("ValidationException: ExpressionAttributeNames contains no "
                        + "entry for " + alias);
            }
        }

        final Map<String, AttributeValue> values = query.expressionAttributeValues();
        final Map<String, String> names = query.expressionAttributeNames() == null
                ? Map.of() : query.expressionAttributeNames();
        final String expr = query.keyConditionExpression();

        // Resolve the partition key value. Audit uses :day; chat uses :c.
        final String pkValue = resolvePk(values, names, expr, keys);
        if (pkValue == null) {
            return QueryResponse.builder().items(List.of()).build();
        }

        final List<Map<String, AttributeValue>> result = (query.indexName() == null)
                ? new ArrayList<>(store.getOrDefault(query.tableName(), Map.of())
                        .getOrDefault(pkValue, Map.of()).values())
                : indexRows(query.tableName(), keys, pkValue);

        applySkBounds(result, keys, values, names, expr);

        final Comparator<Map<String, AttributeValue>> bySk = Comparator.comparing(item -> sortKeyOf(item, keys));
        result.sort(Boolean.FALSE.equals(query.scanIndexForward()) ? bySk.reversed() : bySk);

        final Integer limit = query.limit();
        if (limit != null && limit > 0 && result.size() > limit) {
            return QueryResponse.builder()
                    .items(new ArrayList<>(result.subList(0, limit)))
                    .build();
        }
        return QueryResponse.builder().items(result).build();
    }

    /**
     * A secondary index's view of a table: every row of every partition carrying the index's own keys. Rows
     * missing either key attribute are absent, which is exactly how a SPARSE DynamoDB index behaves -- a
     * reservation with no accommodation is simply not in the hotel's index.
     */
    private List<Map<String, AttributeValue>> indexRows(final String table, final TableKeys keys, final String pk) {
        final List<Map<String, AttributeValue>> rows = new ArrayList<>();
        for (final Map<String, Map<String, AttributeValue>> partition
                : store.getOrDefault(table, Map.of()).values()) {
            for (final Map<String, AttributeValue> item : partition.values()) {
                if (hasIndexKeys(item, keys) && pk.equals(item.get(keys.pk).s())) {
                    rows.add(item);
                }
            }
        }
        return rows;
    }

    private static boolean hasIndexKeys(final Map<String, AttributeValue> item, final TableKeys keys) {
        if (item.get(keys.pk) == null || item.get(keys.pk).s() == null) {
            return false;
        }
        return keys.sk == null || (item.get(keys.sk) != null && item.get(keys.sk).s() != null);
    }

    /**
     * Evaluates a single {@code #attr = :value} equality condition (the optimistic-version guard shape) the way
     * DynamoDB would: the item must exist and the aliased attribute must equal the supplied value. Anything this
     * fake cannot parse fails loudly rather than silently passing -- a test asserting on a condition it does not
     * actually enforce would be worse than no test.
     */
    private static boolean equalityConditionHolds(
            final PutItemRequest put, final Map<String, AttributeValue> existing) {
        final java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("^\\s*(#\\w+)\\s*=\\s*(:\\w+)\\s*$").matcher(put.conditionExpression());
        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    "InMemoryPersistence cannot evaluate condition: " + put.conditionExpression());
        }
        return aliasedEquals(put, existing, matcher.group(1), matcher.group(2));
    }

    /**
     * Whether the existing row's attribute named by {@code nameAlias} equals the value {@code valueAlias} stands
     * for; a missing row never does. An alias the request does not define fails loudly, as DynamoDB would.
     */
    private static boolean aliasedEquals(final PutItemRequest put, final Map<String, AttributeValue> existing,
            final String nameAlias, final String valueAlias) {
        final String attr = put.expressionAttributeNames() == null
                ? null : put.expressionAttributeNames().get(nameAlias);
        final AttributeValue expected = put.expressionAttributeValues() == null
                ? null : put.expressionAttributeValues().get(valueAlias);
        if (attr == null || expected == null) {
            throw new IllegalArgumentException("ValidationException: unresolved alias in condition: "
                    + put.conditionExpression());
        }
        final AttributeValue actual = existing == null ? null : existing.get(attr);
        return actual != null && actual.equals(expected);
    }

    /** The sort key as a comparable string; a table without one, or a missing value, sorts as empty. */
    private static String sortKeyOf(final Map<String, AttributeValue> item, final TableKeys keys) {
        if (keys.sk == null) {
            return "";
        }
        final AttributeValue sk = item.get(keys.sk);
        return sk == null || sk.s() == null ? "" : sk.s();
    }

    private static String resolvePk(
            final Map<String, AttributeValue> values,
            final Map<String, String> names,
            final String expr,
            final TableKeys keys) {
        if (values == null) {
            return null;
        }
        // The placeholder the expression equates the partition key to, READ from the expression rather than
        // guessed at. A query carrying a range condition has several placeholders (the by-accommodation index
        // reads "accommodationId = :a AND stayEnd BETWEEN :lo AND :hi"), and "the first one" was only ever
        // right because every earlier query had exactly one.
        final String named = placeholderFor(expr, names, keys.pk);
        if (named == null || values.get(named) == null) {
            // Loudly, like every other thing this fake cannot evaluate: a silent empty answer would be a
            // test that passes without exercising what it names.
            throw new IllegalArgumentException("ValidationException: Query condition missed key schema element: "
                    + keys.pk + " (expression: " + expr + ")");
        }
        return values.get(named).s();
    }

    /** The {@code :placeholder} the key-condition equates {@code attribute} to, aliased or not; else null. */
    private static String placeholderFor(final String expr, final Map<String, String> names, final String attribute) {
        if (expr == null) {
            return null;
        }
        final java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("([#\\w]+)\\s*=\\s*(:\\w+)").matcher(expr);
        while (matcher.find()) {
            final String attr = matcher.group(1);
            final String resolved = attr.startsWith("#") ? names.get(attr) : attr;
            if (attribute.equals(resolved)) {
                return matcher.group(2);
            }
        }
        return null;
    }

    private static void applySkBounds(
            final List<Map<String, AttributeValue>> result,
            final TableKeys keys,
            final Map<String, AttributeValue> values,
            final Map<String, String> names,
            final String expr) {
        if (keys.sk == null || values == null || expr == null) {
            return;
        }
        // An exact sort key ("#e = :e AND #r = :r"). Until this was honored the whole partition came back, which
        // would have made the passkey by-email lookup answer every domain's keys for one address.
        final String skEquals = placeholderFor(expr, names, keys.sk);
        if (skEquals != null && values.get(skEquals) != null) {
            final String wanted = values.get(skEquals).s();
            result.removeIf(item -> differs(item.get(keys.sk), wanted));
        }
        final AttributeValue before = values.get(":before");
        if (before != null) {
            result.removeIf(item -> atOrAfter(item.get(keys.sk), before.s()));
        }
        final AttributeValue after = values.get(":after");
        if (after != null) {
            result.removeIf(item -> atOrBefore(item.get(keys.sk), after.s()));
        }
        final AttributeValue lo = values.get(":lo");
        final AttributeValue hi = values.get(":hi");
        if (lo != null && hi != null) {
            if (lo.s().compareTo(hi.s()) > 0) {
                // DynamoDB answers 400 here, not an empty page: a store-orders page whose cursor lay before its
                // range's start passed against this fake while it only filtered (2026-12-09).
                throw new IllegalArgumentException("ValidationException: Invalid KeyConditionExpression: The "
                        + "BETWEEN operator requires upper bound to be greater than or equal to lower bound; "
                        + "lower bound operand: " + lo.s() + ", upper bound operand: " + hi.s());
            }
            result.removeIf(item -> outsideRange(item.get(keys.sk), lo.s(), hi.s()));
        }
    }

    // The bound predicates below take the raw attribute so an *absent* sort key stays distinguishable from an
    // empty one: a row with no sort key at all cannot satisfy a range condition and is always dropped.

    /** True when the row falls at or after an exclusive {@code :before} bound, so it must be dropped. */
    private static boolean atOrAfter(final AttributeValue sk, final String before) {
        return sk == null || sk.s() == null || sk.s().compareTo(before) >= 0;
    }

    /** True when the row falls at or before an exclusive {@code :after} bound, so it must be dropped. */
    private static boolean atOrBefore(final AttributeValue sk, final String after) {
        return sk == null || sk.s() == null || sk.s().compareTo(after) <= 0;
    }

    /** True when the row's sort key is anything but exactly {@code wanted}. */
    private static boolean differs(final AttributeValue sk, final String wanted) {
        return sk == null || sk.s() == null || !sk.s().equals(wanted);
    }

    /** True when the row falls outside an inclusive {@code BETWEEN :lo AND :hi} bound. */
    private static boolean outsideRange(final AttributeValue sk, final String lo, final String hi) {
        return sk == null || sk.s() == null || sk.s().compareTo(lo) < 0 || sk.s().compareTo(hi) > 0;
    }

    private static void rejectUnaliasedReservedWords(final String expression) {
        if (expression == null) {
            return;
        }
        for (final String word : RESERVED) {
            if (expression.matches("(?is).*(^|[^#:\\w])" + word + "\\b.*")) {
                throw new IllegalArgumentException("ValidationException: Invalid KeyConditionExpression: "
                        + "Attribute name is a reserved keyword; reserved keyword: " + word
                        + " -- use ExpressionAttributeNames (#" + word + ")");
            }
        }
    }

    /**
     * DynamoDB allows the sort key ONE condition ({@code =}, a comparison, {@code BETWEEN} or
     * {@code begins_with}); "{@code #sk > :a AND #sk < :b}" is a 400. This fake used to evaluate that shape
     * happily, which is how the chat reaction window shipped broken: its unit tests passed and every
     * production read failed.
     */
    private static void rejectTwoConditionsOnTheSortKey(
            final String expression, final Map<String, String> names, final TableKeys keys) {
        if (expression == null || keys.sk == null) {
            return;
        }
        int mentions = 0;
        final java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("(?<![:#\\w])(#?\\w+)").matcher(expression);
        while (matcher.find()) {
            final String token = matcher.group(1);
            final String resolved = token.startsWith("#") && names != null ? names.get(token) : token;
            if (keys.sk.equals(resolved)) {
                mentions++;
            }
        }
        if (mentions > 1) {
            throw new IllegalArgumentException("ValidationException: Invalid KeyConditionExpression: "
                    + "KeyConditionExpressions must only contain one condition per key (expression: "
                    + expression + ")");
        }
    }

    private static List<String> aliasesIn(final String expression) {
        if (expression == null) {
            return List.of();
        }
        final List<String> found = new ArrayList<>();
        final java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("#\\w+").matcher(expression);
        while (matcher.find()) {
            found.add(matcher.group());
        }
        return found;
    }

    /** How many writes were rejected for hitting a taken key. */
    public int getRejectionCount() {
        return rejections.get();
    }

    /** Total rows stored, across every table and partition. */
    public int size() {
        return store.values().stream()
                .flatMap(t -> t.values().stream())
                .mapToInt(Map::size)
                .sum();
    }

    /**
     * A table's (or one index's) key attributes. {@code indexes} maps a secondary index's name to ITS keys;
     * a table with none answers only the base query.
     */
    private record TableKeys(String pk, String sk, Map<String, TableKeys> indexes) {
        TableKeys(final String pk, final String sk) {
            this(pk, sk, Map.of());
        }

        /** This table's own keys for a base query, the named index's for an index query; null when unknown. */
        TableKeys indexKeys(final String indexName) {
            return (indexName == null) ? this : indexes.get(indexName);
        }
    }
}
