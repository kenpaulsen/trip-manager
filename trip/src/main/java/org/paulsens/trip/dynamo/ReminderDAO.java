package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.NearCacheContext;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.TripReminderPlan;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * {@code trip_reminders} (PK tripId, SK sk): a trip's scheduled messages and the record of what was sent
 * (see {@code docs/reminders.md}). Two kinds of item share the trip's partition:
 *
 * <ul>
 *   <li>{@code PLAN}: the one {@link TripReminderPlan}, saved by the {@link BudgetDAO} conditional put (version 0
 *       only creates, any other version only replaces that exact stored version; a lost race throws with the
 *       version restored).</li>
 *   <li>{@code SEND#...}: one {@link ReminderSend} per traveler, reminder and send date. {@link #claimSend} is
 *       WRITE-ONCE ({@code attribute_not_exists}): that put is what makes a reminder go out at most once.</li>
 * </ul>
 *
 * <p>Deliberately UNCACHED, like the audit table: the plan decides whether mail may go out, so a stale
 * approval must never be read, and a send claim has no business living in a cache whose local-mode twin IS the
 * store. The reads are one small partition per trip, on one admin page and the quarter-hour sweep.
 *
 * <p>The one thing the cache is told is that a trip has NOTHING to send ({@link #getPlanToSend}): the sweep asks
 * about every current trip four times an hour and most have no messages. A plan, an approval or a send is never
 * read from it.
 */
public class ReminderDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String REMINDERS_TABLE = "trip_reminders";
    static final String TRIP_ID = "tripId";
    static final String ITEM = "sk";
    static final String VERSION_ATTR = VersionedWrites.VERSION;
    private static final String CONTENT = "content";
    /** Below DynamoDB's 400 KB item cap with room for the key attributes. */
    static final int MAX_PLAN_BYTES = 350_000;
    /**
     * How long "this trip has nothing to send" is believed before the table is asked again. A save replaces that
     * answer at once, so this bounds only the case where the save could not say so: the cache refused that one
     * write, or a task of the release before this one made the save during a deploy. A message saved then is
     * first seen by the sweep up to this much later, which is inside a dated message's one day of catch-up and a
     * flight message's 24-hour window, so it is late and never lost.
     */
    static final Duration NOTHING_TO_SEND_TTL = Duration.ofHours(1);
    /** The remembered answer: the trip's row was read and held no message. */
    static final String NOTHING_TO_SEND = "none";
    /** What a save leaves in its place, so an answer read before the save cannot be written after it. */
    static final String SAVED_SINCE = "saved";

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final CacheClient cache;

    protected ReminderDAO(final ObjectMapper mapper, final Persistence persistence, final CacheClient cache) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.cache = cache;
    }

    // ================================================================== the plan

    /**
     * Conditionally persists the plan and, on success, leaves its version bumped. On a version conflict the
     * version is restored and the exception propagates.
     *
     * @throws IllegalArgumentException when the serialized row would not fit the item cap.
     */
    protected Boolean savePlan(final TripReminderPlan plan) throws IOException {
        // Sized before the bump so a refused row keeps the version it was loaded with.
        VersionedWrites.requireFits(mapper.writeValueAsString(plan), MAX_PLAN_BYTES,
                size -> "The messages for trip " + plan.getTripId() + " are too large to store (" + size
                        + " bytes; max " + MAX_PLAN_BYTES + ").");
        final long expected = plan.getVersion();
        plan.setVersion(expected + 1);
        final Map<String, AttributeValue> item = key(plan.getTripId(), TripReminderPlan.SORT_KEY);
        item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(plan)));
        item.put(VERSION_ATTR, AttributeValue.builder().n(Long.toString(plan.getVersion())).build());
        try {
            final boolean saved = persistence.putItem(
                    b -> VersionedWrites.conditionalPut(b, REMINDERS_TABLE, item, ITEM, expected))
                    .sdkHttpResponse().isSuccessful();
            if (!saved) {
                plan.setVersion(expected);
                return false;
            }
            // Written OVER whatever the sweep remembered, never removed: a sweep that read "no messages" just
            // before this put writes its answer only if the key is absent, so it cannot land after this one.
            // This method is the only writer of the row, so every save says so.
            cache.putValue(CacheKeys.reminderNoPlanKey(plan.getTripId()), SAVED_SINCE, NOTHING_TO_SEND_TTL);
            return true;
        } catch (final ConditionalCheckFailedException ex) {
            plan.setVersion(expected);
            throw ex;
        }
    }

    /**
     * The quarter-hour sweep's read of a trip's plan: {@link #getPlan}, except that a trip found with nothing to
     * send is not read again for {@link #NOTHING_TO_SEND_TTL} or until its plan is saved. Only that one answer is
     * remembered; a plan that holds a message is read fresh every time, drafts and approvals included. A cache
     * that is down, refuses the write or remembers nothing means the row is read, exactly as before.
     */
    protected Optional<TripReminderPlan> getPlanToSend(final String tripId) {
        if (tripId == null || tripId.isBlank()) {
            return Optional.empty();
        }
        final String key = CacheKeys.reminderNoPlanKey(tripId);
        // Asked of the shared cache itself, never of this task's own copy of it: another task may have saved.
        final Optional<String> remembered = NearCacheContext.call(Cached.NO, () -> cache.getValue(key));
        if (remembered.filter(NOTHING_TO_SEND::equals).isPresent()) {
            return Optional.empty();
        }
        final Optional<TripReminderPlan> plan = getPlan(tripId);
        if (plan.isEmpty() || plan.get().getReminders().isEmpty()) {
            cache.putValueIfAbsent(key, NOTHING_TO_SEND, NOTHING_TO_SEND_TTL);
        }
        return plan;
    }

    protected Optional<TripReminderPlan> getPlan(final String tripId) {
        if (tripId == null || tripId.isBlank()) {
            return Optional.empty();
        }
        final Map<String, AttributeValue> key = key(tripId, TripReminderPlan.SORT_KEY);
        return Optional.ofNullable(rows.get(persistence, REMINDERS_TABLE, key, TripReminderPlan.class));
    }

    // ================================================================== an organization's outreach

    /**
     * Saves an organization's outreach message, expecting the version it was read with: a lost race answers
     * false (no exception), so the page can say "saved by someone else". Never sized: one message is far below
     * the cap, and the page refuses an over-long body before this.
     */
    protected boolean saveOutreach(final OrgOutreach outreach) throws IOException {
        final long expected = outreach.getVersion();
        final OrgOutreach next = outreach.withVersion(expected + 1);
        final Map<String, AttributeValue> item =
                key(TripReminderPlan.orgKey(outreach.getOrgId()), OrgOutreach.SORT_KEY);
        item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(next)));
        item.put(VERSION_ATTR, AttributeValue.builder().n(Long.toString(next.getVersion())).build());
        try {
            return persistence.putItem(b -> VersionedWrites.conditionalPut(b, REMINDERS_TABLE, item, ITEM, expected))
                    .sdkHttpResponse().isSuccessful();
        } catch (final ConditionalCheckFailedException ex) {
            return false;
        }
    }

    protected Optional<OrgOutreach> getOutreach(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return Optional.empty();
        }
        final Map<String, AttributeValue> key = key(TripReminderPlan.orgKey(orgId), OrgOutreach.SORT_KEY);
        return Optional.ofNullable(rows.get(persistence, REMINDERS_TABLE, key, OrgOutreach.class));
    }

    /**
     * Writes a person's stop row only when they have none, so the code a mail already carries is never replaced.
     *
     * @return true when this call wrote it.
     */
    protected boolean createStop(final OutreachStop stop) throws IOException {
        final Map<String, AttributeValue> item = stopItem(stop);
        try {
            return persistence.putItem(b -> b.tableName(REMINDERS_TABLE).item(item)
                    .conditionExpression("attribute_not_exists(#i)")
                    .expressionAttributeNames(Map.of("#i", ITEM)))
                    .sdkHttpResponse().isSuccessful();
        } catch (final ConditionalCheckFailedException ex) {
            return false;
        }
    }

    protected boolean saveStop(final OutreachStop stop) throws IOException {
        final Map<String, AttributeValue> item = stopItem(stop);
        return persistence.putItem(b -> b.tableName(REMINDERS_TABLE).item(item)).sdkHttpResponse().isSuccessful();
    }

    protected Optional<OutreachStop> getStop(final String orgId, final Person.Id personId) {
        if (orgId == null || orgId.isBlank() || personId == null) {
            return Optional.empty();
        }
        final Map<String, AttributeValue> key = key(TripReminderPlan.orgKey(orgId), OutreachStop.sortKey(personId));
        return Optional.ofNullable(rows.get(persistence, REMINDERS_TABLE, key, OutreachStop.class));
    }

    /** Every stop row of an organization, stopped or not. */
    protected List<OutreachStop> getStops(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return List.of();
        }
        return partition(TripReminderPlan.orgKey(orgId)).stream()
                .filter(item -> item.get(ITEM).s().startsWith(OutreachStop.SORT_PREFIX))
                .map(item -> item.get(CONTENT))
                .filter(Objects::nonNull)
                .map(content -> rows.parse(OutreachStop.class, content.s()))
                .filter(Objects::nonNull)
                .toList();
    }

    /** Account deletion: a person's stop row goes; it holds nothing but their id and a code. */
    protected boolean deleteStop(final String orgId, final Person.Id personId) {
        return deleteItem(TripReminderPlan.orgKey(orgId), OutreachStop.sortKey(personId));
    }

    private Map<String, AttributeValue> stopItem(final OutreachStop stop) throws IOException {
        final Map<String, AttributeValue> item =
                key(TripReminderPlan.orgKey(stop.getOrgId()), OutreachStop.sortKey(stop.getPersonId()));
        item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(stop)));
        return item;
    }

    // ================================================================== the send ledger

    /**
     * Claims one send, once. A second claim of the same traveler, reminder and date is refused by the store.
     *
     * @return true when this call created the row (the caller may send), false when one already existed.
     */
    protected boolean claimSend(final ReminderSend send) throws IOException {
        final Map<String, AttributeValue> item = sendItem(send);
        try {
            return persistence.putItem(b -> b.tableName(REMINDERS_TABLE).item(item)
                    .conditionExpression("attribute_not_exists(#i)")
                    .expressionAttributeNames(Map.of("#i", ITEM)))
                    .sdkHttpResponse().isSuccessful();
        } catch (final ConditionalCheckFailedException ex) {
            return false;
        }
    }

    /**
     * Takes over a send row that exists, for a facilitator's send to ONE traveler: a row nothing went out under
     * ({@link ReminderSend.Outcome#isOpen}), or (a deliberate second copy) one already sent. The put succeeds only
     * if the stored row is still byte for byte the one read here AND still has the outcome the caller was shown,
     * so two clicks, or a click racing the schedule, write one claim and send one mail. The row is never deleted
     * first: while it was gone, "has this date run?" would answer no.
     *
     * @param mayTake which stored outcomes this send may take over.
     * @return true when {@code claim} now holds the row (the caller may send).
     */
    protected boolean takeOverSend(final ReminderSend claim, final Predicate<ReminderSend.Outcome> mayTake)
            throws IOException {
        final Map<String, AttributeValue> key = key(claim.getTripId(), claim.getSortKey());
        final AttributeValue stored = persistence.getItem(b -> b.key(key).consistentRead(true)
                .tableName(REMINDERS_TABLE)).item().get(CONTENT);
        final ReminderSend current = (stored == null) ? null : rows.parse(ReminderSend.class, stored.s());
        if (current == null || !mayTake.test(current.getOutcome())) {
            return false;
        }
        final Map<String, AttributeValue> item = sendItem(claim);
        try {
            return persistence.putItem(b -> b.tableName(REMINDERS_TABLE).item(item)
                    .conditionExpression("#c = :expected")
                    .expressionAttributeNames(Map.of("#c", CONTENT))
                    .expressionAttributeValues(Map.of(":expected", stored)))
                    .sdkHttpResponse().isSuccessful();
        } catch (final ConditionalCheckFailedException ex) {
            return false;
        }
    }

    /**
     * Rewrites a send row. Unconditional. Two callers: the claim's holder, recording how its send ended, and
     * account deletion's {@link #scrubPerson}, which reads a row and writes it back without a name or address.
     * The scrub can therefore overwrite an outcome recorded between its read and its write; that window is the
     * few milliseconds of one put during an account deletion, and the cost is a history row that says "Sending".
     */
    protected boolean saveSend(final ReminderSend send) throws IOException {
        final Map<String, AttributeValue> item = sendItem(send);
        return persistence.putItem(b -> b.tableName(REMINDERS_TABLE).item(item)).sdkHttpResponse().isSuccessful();
    }

    /** Removes one send row, so the traveler can be sent that reminder again (the page's Resend). */
    protected boolean deleteSend(final ReminderSend send) {
        return deleteItem(send.getTripId(), send.getSortKey());
    }

    /** Every send recorded on a trip, newest first. */
    protected List<ReminderSend> getSends(final String tripId) {
        return partition(tripId).stream()
                .filter(item -> item.get(ITEM).s().startsWith(ReminderSend.SORT_PREFIX))
                .map(item -> item.get(CONTENT))
                .filter(Objects::nonNull)
                .map(content -> rows.parse(ReminderSend.class, content.s()))
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(ReminderSend::getAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    /**
     * Erases one person from a trip's send history (account deletion): their own rows lose the name and every
     * address, and a row that mailed THEIR address for someone else (a family manager's, for a dependent) loses
     * that one address and keeps the others. Addresses are compared whole, never as a substring: "ann@" must not
     * erase "joann@". The rows themselves stay, with their outcome, so "this reminder already ran" still holds.
     *
     * @return the number of rows rewritten.
     */
    protected int scrubPerson(final String tripId, final Person.Id personId, final String email,
            final String erasedName) throws IOException {
        final String address = (email == null) ? "" : email.trim();
        int rewritten = 0;
        for (final ReminderSend send : getSends(tripId)) {
            final boolean theirs = personId != null && personId.equals(send.getPersonId());
            final String to = (send.getToEmail() == null) ? "" : send.getToEmail();
            final String kept = theirs ? "" : without(to, address);
            if (theirs || !kept.equals(to)) {
                saveSend(send.withPersonName(theirs ? erasedName : send.getPersonName()).withToEmail(kept));
                rewritten++;
            }
        }
        return rewritten;
    }

    /** The comma-joined addresses of {@code to} minus {@code address}, compared whole and without case. */
    private static String without(final String to, final String address) {
        if (address.isEmpty() || to.isBlank()) {
            return to;
        }
        final List<String> kept = new ArrayList<>();
        boolean removed = false;
        for (final String one : to.split(",")) {
            if (one.trim().equalsIgnoreCase(address)) {
                removed = true;
            } else {
                kept.add(one.trim());
            }
        }
        return removed ? String.join(", ", kept) : to;
    }

    // ================================================================== trip delete

    /** The trip-delete cascade's one call: the plan and every send row. Deleting twice is idempotent. */
    protected Boolean deleteTrip(final String tripId) {
        boolean deleted = true;
        for (final Map<String, AttributeValue> item : partition(tripId)) {
            deleted &= deleteItem(tripId, item.get(ITEM).s());
        }
        return deleted;
    }

    // ================================================================== plumbing

    private List<Map<String, AttributeValue>> partition(final String tripId) {
        if (tripId == null || tripId.isBlank()) {
            return List.of();
        }
        return persistence.queryPartition(REMINDERS_TABLE, TRIP_ID, tripId);
    }

    private boolean deleteItem(final String tripId, final String sortKey) {
        final Map<String, AttributeValue> key = key(tripId, sortKey);
        return persistence.deleteItem(b -> b.tableName(REMINDERS_TABLE).key(key)).sdkHttpResponse().isSuccessful();
    }

    private Map<String, AttributeValue> sendItem(final ReminderSend send) throws IOException {
        final Map<String, AttributeValue> item = key(send.getTripId(), send.getSortKey());
        item.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(send)));
        return item;
    }

    private Map<String, AttributeValue> key(final String tripId, final String sortKey) {
        final Map<String, AttributeValue> key = new HashMap<>();
        key.put(TRIP_ID, persistence.toStrAttr(tripId));
        key.put(ITEM, persistence.toStrAttr(sortKey));
        return key;
    }
}
