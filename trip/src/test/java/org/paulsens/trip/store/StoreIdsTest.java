package org.paulsens.trip.store;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The store's identifiers ({@code docs/store.md}, "Tables"): a ten-character Crockford base32 id, an order id
 * that sorts by time, and the short order number people read out.
 */
public class StoreIdsTest {

    private static final String CROCKFORD = "[0-9A-HJKMNP-TV-Z]";
    private static final int DRAWS = 20_000;
    private static final ZoneId CHICAGO = ZoneId.of("America/Chicago");

    @Test
    public void aNewIdIsTenCharactersOfCrockfordBase32() {
        final Set<Character> seen = new HashSet<>();
        for (int i = 0; i < DRAWS; i++) {
            final String id = StoreIds.newId();
            assertEquals(id.length(), StoreIds.ID_LENGTH);
            assertTrue(id.matches(CROCKFORD + "{10}"), id);
            assertTrue(StoreIds.isId(id), id);
            id.chars().forEach(c -> seen.add((char) c));
        }
        assertEquals(seen.size(), 32, "every character of the alphabet turns up, and no I, L, O or U: " + seen);
    }

    /** Fifty random bits: twenty thousand draws collide about once in six million runs. */
    @Test
    public void newIdsDoNotRepeat() {
        final Set<String> ids = new HashSet<>();
        for (int i = 0; i < DRAWS; i++) {
            ids.add(StoreIds.newId());
        }
        assertEquals(ids.size(), DRAWS);
    }

    @Test
    public void onlyTheShapeOfANewIdIsAnId() {
        assertTrue(StoreIds.isId("0123456789"));
        assertTrue(StoreIds.isId("ABCDEFGHJK"));
        assertTrue(StoreIds.isId("MNPQRSTVWX"));
        assertTrue(StoreIds.isId("YZ00000000"));
        assertFalse(StoreIds.isId(null));
        assertFalse(StoreIds.isId(""));
        assertFalse(StoreIds.isId("012345678"), "nine");
        assertFalse(StoreIds.isId("01234567890"), "eleven");
        for (final String outside : new String[] {"I", "L", "O", "U", "a", "z", " ", "-", "_", "|", ":", ";", "%",
            "É", "١"}) {
            assertFalse(StoreIds.isId("012345678" + outside), "'" + outside + "' is outside the alphabet");
        }
    }

    @Test
    public void anOrderIdIsItsUtcSecondThenItsPayment() {
        final LocalDateTime placed = LocalDateTime.of(2026, 12, 9, 3, 30, 7);
        assertEquals(StoreIds.orderId(placed, "pay-123"), "20261209033007-pay-123");
        assertEquals(StoreIds.orderId(placed, "pay-123"), StoreIds.orderId(placed, "pay-123"),
                "decided once: finalizing twice names one row");
        assertTrue(StoreIds.orderId(placed, "zzz").compareTo(StoreIds.orderId(placed.plusSeconds(1), "aaa")) < 0,
                "a partition sorts by time as text");
        assertTrue(StoreIds.orderId(LocalDateTime.of(2026, 12, 31, 23, 59, 59), "p")
                .compareTo(StoreIds.orderId(LocalDateTime.of(2027, 1, 1, 0, 0, 0), "p")) < 0);
    }

    /** 03:30 UTC on December 9 is still the evening of December 8 at a store in Chicago. */
    @Test
    public void anOrderNumberIsTheStoresDateAndFourCharactersOfThePayment() {
        final LocalDateTime placedUtc = LocalDateTime.of(2026, 12, 9, 3, 30, 7);
        assertEquals(StoreIds.orderNumber(placedUtc, CHICAGO, "pay-123"), "1208-ADCW");
        assertEquals(StoreIds.orderNumber(placedUtc, ZoneOffset.UTC, "pay-123"), "1209-ADCW");
        assertEquals(StoreIds.orderNumber(placedUtc, CHICAGO, "pay-124"), "1208-0791");
        assertEquals(StoreIds.orderNumber(placedUtc, CHICAGO, "7c1e9b52-3f04-4d8a-b6e1-0a2c4e6f8b13"), "1208-8CPS");
        assertEquals(StoreIds.orderNumber(placedUtc, CHICAGO, ""), "1208-7C64");
        assertEquals(StoreIds.orderNumber(placedUtc, CHICAGO, null), "1208-7C64", "no payment id reads as a blank one");
        assertEquals(StoreIds.orderNumber(placedUtc.plusHours(5), CHICAGO, "pay-123"), "1209-ADCW",
                "the same payment, the same four characters");
    }

    @Test
    public void everyOrderNumberHasTheShapePeopleReadOut() {
        final LocalDateTime placedUtc = LocalDateTime.of(2027, 2, 28, 12, 0);
        for (int i = 0; i < 2000; i++) {
            final String number = StoreIds.orderNumber(placedUtc.plusHours(i), CHICAGO, "payment-" + i);
            assertTrue(number.matches("(0[1-9]|1[0-2])[0-3][0-9]-" + CROCKFORD + "{4}"), number);
        }
    }
}
