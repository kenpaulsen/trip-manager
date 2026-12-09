package org.paulsens.trip.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.testng.annotations.Test;

import static org.paulsens.trip.store.GoldenStore.HOODIE_M;
import static org.paulsens.trip.store.GoldenStore.JOURNAL;
import static org.paulsens.trip.store.GoldenStore.ROSARY;
import static org.paulsens.trip.store.GoldenStore.line;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * The cart cookie's text ({@code docs/store.md}, "The cart"): what a cart is written as, and what the visitor's
 * own edit of it reads as. The text is hostile input: reading it never throws, never trusts and never grows.
 */
public class CartCodecTest {

    private static final int COOKIE_LIMIT = 4096;

    @Test
    public void theCookieIsNamedForItsOrganization() {
        assertEquals(CartCodec.cookieName("org-1"), "trip_cart_org-1");
        assertEquals(CartCodec.MAX_AGE_SECONDS, 2_592_000, "thirty days");
    }

    @Test
    public void aCartReadsBackAsItWasWritten() {
        final List<CartLine> cart = List.of(line(HOODIE_M, 2), line(ROSARY, 1), line(JOURNAL, 99));
        assertEquals(CartCodec.format(cart), "v1|GVHDY0000M:2|GVRSY00001:1|GVJRN00001:99");
        assertEquals(CartCodec.parse(CartCodec.format(cart)), cart);
        assertEquals(CartCodec.parse("  v1|GVRSY00001:1\n"), List.of(line(ROSARY, 1)), "edge spaces are no cart's");
        final List<CartLine> full = distinctLines(CartCodec.MAX_LINES, CartCodec.MAX_QTY);
        assertEquals(CartCodec.parse(CartCodec.format(full)), full);
    }

    @Test
    public void anEmptyCartIsNoTextAtAll() {
        assertEquals(CartCodec.format(null), "");
        assertEquals(CartCodec.format(List.of()), "");
        assertEquals(CartCodec.format(List.of(line(ROSARY, 0), line("lowercase1", 2))), "",
                "lines no cart may hold are not written either");
    }

    @Test
    public void aValueThatIsNoCartReadsAsAnEmptyOne() {
        for (final String text : Arrays.asList(null, "", "   ", "v1", "v1|", "v1|||", "|||", ":::", "garbage",
                "v2|GVRSY00001:1", "V1|GVRSY00001:1", "GVRSY00001:1", "|v1|GVRSY00001:1", "v1 |GVRSY00001:1",
                "{\"lines\":[]}", "v1;GVRSY00001:1", "\u0000")) {
            assertEquals(CartCodec.parse(text), List.of(), String.valueOf(text));
        }
    }

    /** The cap is checked before anything is split: one character over, and nothing is read. */
    @Test
    public void textOverTheCapIsNotLookedAt() {
        final String cart = "v1|GVRSY00001:1";
        final String atTheCap = cart + " ".repeat(CartCodec.MAX_TEXT - cart.length());
        assertEquals(atTheCap.length(), CartCodec.MAX_TEXT);
        assertEquals(CartCodec.parse(atTheCap), List.of(line(ROSARY, 1)));
        assertEquals(CartCodec.parse(atTheCap + " "), List.of());
        assertEquals(CartCodec.parse("v1" + "|GVRSY00001:1".repeat(100)), List.of(), "a long run of real lines too");
        assertEquals(CartCodec.parse("v1|GVRSY00001:" + "9".repeat(2000)), List.of());
    }

    @Test
    public void theThirtyFirstLineIsDropped() {
        final List<CartLine> many = distinctLines(35, 1);
        final StringBuilder text = new StringBuilder(CartCodec.VERSION);
        many.forEach(one -> text.append('|').append(one.variantId()).append(":1"));
        assertEquals(CartCodec.parse(text.toString()), many.subList(0, CartCodec.MAX_LINES));
        // A later line of a variant the cart already holds is no new line: it still merges.
        text.append('|').append(many.get(0).variantId()).append(":4");
        assertEquals(CartCodec.parse(text.toString()).get(0), line(many.get(0).variantId(), 5));
        assertEquals(CartCodec.parse(text.toString()).size(), CartCodec.MAX_LINES);
    }

    @Test
    public void aQuantityThatIsNotAWholeNumberOfAtLeastOneDropsItsLine() {
        for (final String qty : List.of("0", "00", "-1", "-99", "+2", "1.5", "1,5", "1e3", "abc", "", " 2", "2 ",
                "0x10", "٣", "２", "2:3")) {
            assertEquals(CartCodec.parse("v1|GVRSY00001:" + qty + "|GVJRN00001:1"), List.of(line(JOURNAL, 1)),
                    "quantity '" + qty + "'");
        }
    }

    @Test
    public void aQuantityOverNinetyNineIsNinetyNine() {
        for (final String qty : List.of("99", "099", "100", "101", "2147483647", "2147483648",
                "99999999999999999999999999999999999999")) {
            assertEquals(CartCodec.parse("v1|GVRSY00001:" + qty), List.of(line(ROSARY, CartCodec.MAX_QTY)), qty);
        }
        assertEquals(CartCodec.parse("v1|GVRSY00001:007"), List.of(line(ROSARY, 7)));
    }

    @Test
    public void anIdOutsideTheAlphabetDropsItsLine() {
        for (final String id : List.of("gvrsy00001", "GVRSY0000I", "GVRSY0000L", "GVRSY0000O", "GVRSY0000U",
                "GVRSY0001", "GVRSY000011", "GVRSY 0001", "GVRSY;0001", "GVRSY=0001", "GVRSY%0001", "GVRSY\"0001",
                "<script>12", "../../etc1", "GVRSYÉ0001", "")) {
            assertEquals(CartCodec.parse("v1|" + id + ":2|GVJRN00001:1"), List.of(line(JOURNAL, 1)), "id '" + id + "'");
        }
    }

    @Test
    public void twoLinesOfOneVariantMergeAndStopAtNinetyNine() {
        assertEquals(CartCodec.parse("v1|GVRSY00001:2|GVJRN00001:1|GVRSY00001:3"),
                List.of(line(ROSARY, 5), line(JOURNAL, 1)), "merged where the variant was first seen");
        assertEquals(CartCodec.parse("v1|GVRSY00001:60|GVRSY00001:60"), List.of(line(ROSARY, 99)));
        assertEquals(CartCodec.parse("v1|GVRSY00001:99|GVRSY00001:99|GVRSY00001:99"), List.of(line(ROSARY, 99)));
    }

    @Test
    public void formatWritesOnlyWhatACookieValueMayHoldUnquoted() {
        final String full = CartCodec.format(distinctLines(40, 1000));
        assertTrue(full.matches("v1(\\|[0-9A-Z]{10}:[1-9][0-9]?){30}"), full);
        assertEquals(full.length(), 422, "v1 and thirty lines of |id:99");
        assertTrue(full.length() < CartCodec.MAX_TEXT / 2, "a full cart is under half of what parse looks at");
        final String header = CartCodec.cookieName("5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1") + "=" + full;
        assertTrue(header.getBytes(StandardCharsets.UTF_8).length < COOKIE_LIMIT / 8, "far inside a cookie's 4096");
        // What never was a clean cart is cleaned on the way out, so no separator can be smuggled into the value.
        assertEquals(CartCodec.format(Arrays.asList(line("GVRSY|0001", 1), null, line("GVJRN00001:9|X", 1),
                line(ROSARY, -4), line(JOURNAL, 3))), "v1|GVJRN00001:3");
    }

    @Test
    public void normalizeHoldsLinesThatNeverWereTextToTheSameRule() {
        assertEquals(CartCodec.normalize(null), List.of());
        assertEquals(CartCodec.normalize(List.of()), List.of());
        assertEquals(CartCodec.normalize(Arrays.asList(line(ROSARY, 2), null, line(null, 1), line("nope", 1),
                line(JOURNAL, 0), line(JOURNAL, -3), line(HOODIE_M, 250), line(ROSARY, 4))),
                List.of(line(ROSARY, 6), line(HOODIE_M, 99)));
        assertEquals(CartCodec.normalize(List.of(line(ROSARY, Integer.MAX_VALUE), line(ROSARY, Integer.MAX_VALUE))),
                List.of(line(ROSARY, 99)), "two huge quantities do not wrap around");
        assertEquals(CartCodec.normalize(distinctLines(31, 1)).size(), CartCodec.MAX_LINES);
        final List<CartLine> clean = CartCodec.normalize(List.of(line(ROSARY, 1)));
        assertThrows(UnsupportedOperationException.class, () -> clean.add(line(JOURNAL, 1)));
    }

    /** Whatever the text, the answer is a cart a cart may hold, and writing it out and reading it back is stable. */
    @Test
    public void noTextMakesParseThrowOrAnswerMoreThanACartHolds() {
        final String[] pieces = {"v1", "v2", "|", "||", ":", "::", "GVRSY00001", "GVJRN00001", "GVHDY0000M", "1",
            "0", "99", "100", "-", "+", " ", "\t", "\n", "%7C", "é", "\"", ";", ",", "=", "A", "z", "9999999999"};
        final Random random = new Random(20_261_209L);
        for (int i = 0; i < 5000; i++) {
            final StringBuilder text = new StringBuilder(random.nextInt(3) == 0 ? "" : "v1|");
            for (int n = random.nextInt(60); n > 0; n--) {
                text.append(pieces[random.nextInt(pieces.length)]);
            }
            final List<CartLine> cart = CartCodec.parse(text.toString());
            assertNotNull(cart, text.toString());
            assertTrue(cart.size() <= CartCodec.MAX_LINES, text.toString());
            assertTrue(cart.stream().allMatch(CartCodecTest::holdable), text + " read as " + cart);
            assertEquals(cart.stream().map(CartLine::variantId).distinct().count(), cart.size(), text.toString());
            assertEquals(CartCodec.parse(CartCodec.format(cart)), cart, text.toString());
        }
    }

    private static boolean holdable(final CartLine one) {
        return StoreIds.isId(one.variantId()) && one.qty() >= 1 && one.qty() <= CartCodec.MAX_QTY;
    }

    /** {@code count} lines of different, id-shaped variants. */
    private static List<CartLine> distinctLines(final int count, final int qty) {
        final List<CartLine> lines = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            lines.add(line(String.format("VAR%07d", i), qty));
        }
        return lines;
    }
}
