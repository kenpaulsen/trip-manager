package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * The inbound forwarding table ({@code mail_routes}, PK {@code address}): which address on the org-site base domain
 * is forwarded to which organization's Contact Email ({@code mail.MailRoutes} keeps it in step with the
 * organizations; docs/org-admin.md, "The organization's sending address"). The private infrastructure reads it: a
 * sync Lambda on the table's stream rebuilds the SES receipt rule and writes the {@link #STATUS_ADDRESS} row, and
 * the forwarder looks each recipient up here.
 *
 * <p>Deliberately UNCACHED, like the payment and invite DAOs: the rows are written a few times a day, read by a
 * reconcile that must see what is stored, and a stale read would re-put or delete the wrong routes.
 *
 * <p>Route rows are plain attributes, not the usual {@code content} JSON, because the Lambdas read them: {@code
 * orgId}, {@code target} (one bare lowercase address) and {@code updated} (ISO-8601). The app is their only writer;
 * the status row is the sync Lambda's alone and is only ever read here.
 */
@Slf4j
public class MailRouteDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String MAIL_ROUTES_TABLE = "mail_routes";
    static final String ADDRESS = "address";
    static final String ORG_ID = "orgId";
    static final String TARGET = "target";
    static final String UPDATED = "updated";
    /** The sync Lambda's status row: never a route, never written or deleted here. */
    public static final String STATUS_ADDRESS = "#status";

    private final JsonRows rows;
    private final Persistence persistence;
    private final Supplier<Instant> clock;

    protected MailRouteDAO(final ObjectMapper mapper, final Persistence persistence) {
        this(mapper, persistence, Instant::now);
    }

    /** Test seam: the clock that stamps {@code updated}. */
    MailRouteDAO(final ObjectMapper mapper, final Persistence persistence, final Supplier<Instant> clock) {
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.clock = clock;
    }

    /** Every route row, sorted by address, by a consistent scan (a reconcile diffs against it); no status row. */
    protected List<RouteRow> listRoutes() {
        return persistence.scanAll(b -> b.tableName(MAIL_ROUTES_TABLE).consistentRead(true)).stream()
                .map(MailRouteDAO::toRoute)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(RouteRow::address))
                .toList();
    }

    /**
     * Writes the route, only if nobody holds the address or {@code orgId} already does: one owner per address, so
     * a reconcile working from an older view of the organizations can never hand one organization's mail to
     * another. A lost condition is a refusal (logged, false), not an exception: the caller reports it and goes on.
     */
    protected boolean putRoute(final String address, final String orgId, final String target) {
        requireRoute(address);
        final Map<String, AttributeValue> item = Map.of(
                ADDRESS, persistence.toStrAttr(address),
                ORG_ID, persistence.toStrAttr(orgId),
                TARGET, persistence.toStrAttr(target),
                UPDATED, persistence.toStrAttr(clock.get().toString()));
        try {
            return persistence.putItem(b -> b.tableName(MAIL_ROUTES_TABLE).item(item)
                            .conditionExpression("attribute_not_exists(#a) OR #o = :me")
                            .expressionAttributeNames(Map.of("#a", ADDRESS, "#o", ORG_ID))
                            .expressionAttributeValues(Map.of(":me", persistence.toStrAttr(orgId))))
                    .sdkHttpResponse().isSuccessful();
        } catch (final ConditionalCheckFailedException ex) {
            log.warn("The mail route {} belongs to another organization; not given to {}", address, orgId);
            return false;
        }
    }

    /** Removes a route row; the status row is refused. */
    protected void deleteRoute(final String address) {
        requireRoute(address);
        persistence.deleteItem(b -> b.tableName(MAIL_ROUTES_TABLE)
                .key(Map.of(ADDRESS, persistence.toStrAttr(address))));
    }

    /** The sync Lambda's last report, or empty when it has written none (or wrote one this build cannot read). */
    protected Optional<SyncStatus> readStatus() {
        return Optional.ofNullable(rows.get(persistence, MAIL_ROUTES_TABLE,
                Map.of(ADDRESS, persistence.toStrAttr(STATUS_ADDRESS)), SyncStatus.class));
    }

    private static void requireRoute(final String address) {
        if (address == null || address.isBlank() || STATUS_ADDRESS.equals(address)) {
            throw new IllegalArgumentException("Not a mail route address: " + address);
        }
    }

    private static RouteRow toRoute(final Map<String, AttributeValue> item) {
        final String address = text(item, ADDRESS);
        if (address == null || STATUS_ADDRESS.equals(address)) {
            return null;
        }
        return new RouteRow(address, text(item, ORG_ID), text(item, TARGET), text(item, UPDATED));
    }

    private static String text(final Map<String, AttributeValue> item, final String name) {
        final AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    /** One stored route: the address, the organization it belongs to, where its mail goes, and when it was put. */
    public record RouteRow(String address, String orgId, String target, String updated) {
    }

    /**
     * The sync Lambda's report on the receipt rule it last applied: when, whether it worked (and the error when
     * not), the addresses it accepted, those it refused with the reason, and the account's static forwarding names
     * on the base domain (deployment data the app must reserve, never code here). Unknown fields are ignored and
     * a missing list or map reads empty, so the Lambda can add to the shape without breaking a running build.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SyncStatus(String appliedAt, boolean ok, String error, List<String> accepted,
            Map<String, String> refused, List<String> staticLocalParts) {
        public SyncStatus {
            accepted = present(accepted);
            refused = present(refused);
            staticLocalParts = present(staticLocalParts);
        }

        private static List<String> present(final List<String> values) {
            return values == null ? List.of() : values.stream().filter(Objects::nonNull).toList();
        }

        private static Map<String, String> present(final Map<String, String> values) {
            final Map<String, String> kept = new LinkedHashMap<>();
            if (values != null) {
                values.forEach((address, reason) -> kept.put(address, reason == null ? "" : reason));
            }
            return Collections.unmodifiableMap(kept);
        }
    }
}
