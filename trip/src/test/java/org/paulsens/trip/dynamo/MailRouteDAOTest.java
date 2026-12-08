package org.paulsens.trip.dynamo;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * The {@code mail_routes} table against the in-memory fake. Each case builds its OWN store: the status row is the
 * sync Lambda's, and one written into the shared store would hand every later class its static names.
 */
public class MailRouteDAOTest {
    private static final Instant AT = Instant.parse("2026-12-08T17:03:00Z");

    private InMemoryPersistence persistence;
    private MailRouteDAO dao;

    /** TestNG runs every method on ONE instance: each case gets an empty store of its own. */
    @BeforeMethod
    public void freshStore() {
        persistence = new InMemoryPersistence();
        dao = new MailRouteDAO(DAO.createObjectMapper(), persistence, () -> AT);
    }

    private static String address() {
        return RandomData.genAlpha(10).toLowerCase(Locale.ROOT) + "@unitetrip.com";
    }

    private void writeStatus(final String json) {
        persistence.putItem(b -> b.tableName(MailRouteDAO.MAIL_ROUTES_TABLE).item(Map.of(
                MailRouteDAO.ADDRESS, AttributeValue.builder().s(MailRouteDAO.STATUS_ADDRESS).build(),
                "content", AttributeValue.builder().s(json).build())));
    }

    @Test
    public void aRouteRoundTripsAsPlainAttributesAndTheStatusRowIsNotARoute() {
        final MailRouteDAO local = new MailRouteDAO(DAO.createObjectMapper(), new InMemoryPersistence());
        assertTrue(local.putRoute("b@unitetrip.com", "o1", "office@b.example"));
        assertTrue(local.putRoute("a@unitetrip.com", "o2", "office@a.example"));
        assertEquals(local.listRoutes().stream().map(MailRouteDAO.RouteRow::address).toList(),
                List.of("a@unitetrip.com", "b@unitetrip.com"), "sorted by address");

        assertTrue(dao.putRoute("x@unitetrip.com", "o1", "office@x.example"));
        writeStatus("{\"ok\":true}");
        assertEquals(dao.listRoutes(),
                List.of(new MailRouteDAO.RouteRow("x@unitetrip.com", "o1", "office@x.example", AT.toString())));
    }

    @Test
    public void oneOwnerPerAddressTheHolderMayChangeItsTarget() {
        final String address = address();
        assertTrue(dao.putRoute(address, "o1", "one@one.example"));
        assertTrue(dao.putRoute(address, "o1", "desk@one.example"), "its own row");

        assertFalse(dao.putRoute(address, "o2", "two@two.example"), "a refusal, not an exception");
        assertEquals(dao.listRoutes().get(0).orgId(), "o1");
        assertEquals(dao.listRoutes().get(0).target(), "desk@one.example");
        assertEquals(persistence.getRejectionCount(), 1);

        dao.deleteRoute(address);
        assertEquals(dao.listRoutes(), List.of());
        assertTrue(dao.putRoute(address, "o2", "two@two.example"), "a freed address can be claimed");
    }

    @Test
    public void theStatusRowIsNeverWrittenOrDeletedHere() {
        assertThrows(IllegalArgumentException.class,
                () -> dao.putRoute(MailRouteDAO.STATUS_ADDRESS, "o", "t@x.example"));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteRoute(MailRouteDAO.STATUS_ADDRESS));
        assertThrows(IllegalArgumentException.class, () -> dao.putRoute(" ", "o", "t@x.example"));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteRoute(null));
    }

    @Test
    public void theStatusReadsTolerantly() {
        assertEquals(dao.readStatus(), Optional.empty(), "none written yet");

        writeStatus("{\"appliedAt\":\"2026-12-08T17:03:00Z\",\"ok\":false,\"error\":\"too large\","
                + "\"accepted\":[\"a@unitetrip.com\"],\"refused\":{\"paul@unitetrip.com\":\"static\","
                + "\"z@unitetrip.com\":null},\"staticLocalParts\":[\"paul\",null],\"newField\":1}");
        final MailRouteDAO.SyncStatus status = dao.readStatus().orElseThrow();
        assertEquals(status.appliedAt(), "2026-12-08T17:03:00Z");
        assertFalse(status.ok());
        assertEquals(status.error(), "too large");
        assertEquals(status.accepted(), List.of("a@unitetrip.com"));
        assertEquals(status.refused(), Map.of("paul@unitetrip.com", "static", "z@unitetrip.com", ""));
        assertEquals(status.staticLocalParts(), List.of("paul"));

        writeStatus("{\"ok\":true}");
        final MailRouteDAO.SyncStatus bare = dao.readStatus().orElseThrow();
        assertEquals(bare.accepted(), List.of());
        assertEquals(bare.refused(), Map.of());
        assertEquals(bare.staticLocalParts(), List.of());

        writeStatus("not json");
        assertEquals(dao.readStatus(), Optional.empty(), "a report this build cannot read is no report");
    }

    @Test
    public void theFakeRefusesTheOwnerConditionWithAnUndefinedAlias() {
        final String address = address();
        assertThrows(IllegalArgumentException.class, () -> persistence.putItem(b -> b
                .tableName(MailRouteDAO.MAIL_ROUTES_TABLE)
                .item(Map.of(MailRouteDAO.ADDRESS, AttributeValue.builder().s(address).build()))
                .conditionExpression("attribute_not_exists(#a) OR #o = :me")
                .expressionAttributeNames(Map.of("#o", MailRouteDAO.ORG_ID))
                .expressionAttributeValues(Map.of(":me", AttributeValue.builder().s("o").build()))));
        assertTrue(dao.putRoute(address, "o1", "one@one.example"));
        assertThrows(ConditionalCheckFailedException.class, () -> persistence.putItem(b -> b
                .tableName(MailRouteDAO.MAIL_ROUTES_TABLE)
                .item(Map.of(MailRouteDAO.ADDRESS, AttributeValue.builder().s(address).build()))
                .conditionExpression("attribute_not_exists(#a) OR #o = :me")
                .expressionAttributeNames(Map.of("#a", MailRouteDAO.ADDRESS, "#o", MailRouteDAO.ORG_ID))
                .expressionAttributeValues(Map.of(":me", AttributeValue.builder().s("o2").build()))));
    }

    @Test
    public void theFacadeReachesTheSharedTable() {
        final String address = address();
        assertTrue(DAO.getInstance().putMailRoute(address, "o1", "one@one.example"));
        assertFalse(DAO.getInstance().putMailRoute(address, "o2", "two@two.example"));
        assertTrue(DAO.getInstance().listMailRoutes().stream().anyMatch(row -> row.address().equals(address)));
        DAO.getInstance().deleteMailRoute(address);
        assertFalse(DAO.getInstance().listMailRoutes().stream().anyMatch(row -> row.address().equals(address)));
        DAO.getInstance().readMailRouteStatus();
    }
}
