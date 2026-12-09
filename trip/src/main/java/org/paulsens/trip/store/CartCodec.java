package org.paulsens.trip.store;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The cart's compact text form, the value of the cookie {@link #cookieName}: {@code v1|variantId:qty|...}, at
 * most {@link #MAX_LINES} lines of quantity 1 to {@link #MAX_QTY} (about 420 characters). A cart is always ONE
 * organization's, which is why the organization is in the cookie's NAME.
 *
 * <p>The text is the visitor's to edit (a cookie, a REST query parameter), so reading it is tolerant and never
 * trusts it. The contract both directions keep ({@code docs/store.md}, "The cart"):
 * <ul>
 *   <li>{@link #parse} never throws and never answers null: null, blank, an unknown version and a value longer
 *       than {@link #MAX_TEXT} read as an EMPTY cart; a line that is not {@code id:quantity}, whose id is not
 *       {@code StoreIds.isId}, or whose quantity is not a whole number of at least 1 is dropped; a quantity
 *       above {@link #MAX_QTY} is clamped to it; two lines of one variant are merged (quantities added, then
 *       clamped); lines keep their order; lines past {@link #MAX_LINES} are dropped.</li>
 *   <li>{@link #format} writes exactly what {@link #parse} reads back, and "" for an empty cart (the caller
 *       then deletes the cookie instead of writing an empty one). It writes letters, digits, {@code |} and
 *       {@code :} only: every one a cookie value may hold unquoted (RFC 6265).</li>
 *   <li>{@link #normalize} is the same rule over lines that never were text (a REST body), so every cart the
 *       quote sees has one line per variant.</li>
 * </ul>
 */
public final class CartCodec {

    public static final String VERSION = "v1";
    public static final int MAX_LINES = 30;
    public static final int MAX_QTY = 99;
    /** The cookie's lifetime: thirty days. */
    public static final int MAX_AGE_SECONDS = 30 * 24 * 60 * 60;
    /**
     * The longest text {@link #parse} looks at; a full cart is under half of it. Checked BEFORE anything is
     * split, so a hostile value costs one length comparison.
     */
    public static final int MAX_TEXT = 1024;

    private static final String COOKIE_PREFIX = "trip_cart_";
    private static final char LINE_SEPARATOR = '|';
    private static final char QTY_SEPARATOR = ':';

    private CartCodec() {
    }

    /** The name of the cookie holding {@code orgId}'s cart: {@code trip_cart_{orgId}}. */
    public static String cookieName(final String orgId) {
        return COOKIE_PREFIX + orgId;
    }

    /** The cart a cookie value holds; see the class comment for what a bad value reads as. */
    public static List<CartLine> parse(final String text) {
        if (text == null || text.length() > MAX_TEXT) {
            return List.of();
        }
        final String[] pieces = text.strip().split("\\" + LINE_SEPARATOR, -1);
        if (!VERSION.equals(pieces[0])) {
            return List.of();
        }
        final List<CartLine> read = new ArrayList<>();
        for (int i = 1; i < pieces.length; i++) {
            final CartLine line = lineOf(pieces[i]);
            if (line != null) {
                read.add(line);
            }
        }
        return normalize(read);
    }

    /** The cookie value of a cart; "" for an empty one. */
    public static String format(final List<CartLine> lines) {
        final List<CartLine> clean = normalize(lines);
        if (clean.isEmpty()) {
            return "";
        }
        final StringBuilder text = new StringBuilder(VERSION);
        for (final CartLine line : clean) {
            text.append(LINE_SEPARATOR).append(line.variantId()).append(QTY_SEPARATOR).append(line.qty());
        }
        return text.toString();
    }

    /**
     * {@code lines} as a cart may hold them: lines with no id-shaped variant or a quantity under 1 dropped, one
     * line per variant (quantities added) in first-seen order, each quantity at most {@link #MAX_QTY}, at most
     * {@link #MAX_LINES} lines. Never null; null reads as an empty cart.
     */
    public static List<CartLine> normalize(final List<CartLine> lines) {
        if (lines == null || lines.isEmpty()) {
            return List.of();
        }
        final Map<String, Integer> merged = new LinkedHashMap<>();
        for (final CartLine line : lines) {
            if (line == null || line.qty() < 1 || !StoreIds.isId(line.variantId())) {
                continue;
            }
            final Integer held = merged.get(line.variantId());
            if (held != null) {
                // Both are at most MAX_QTY, or the sum of two ints could wrap.
                merged.put(line.variantId(), Math.min(MAX_QTY, held + Math.min(MAX_QTY, line.qty())));
            } else if (merged.size() < MAX_LINES) {
                merged.put(line.variantId(), Math.min(MAX_QTY, line.qty()));
            }
        }
        final List<CartLine> clean = new ArrayList<>(merged.size());
        for (final Map.Entry<String, Integer> entry : merged.entrySet()) {
            clean.add(new CartLine(entry.getKey(), entry.getValue()));
        }
        return List.copyOf(clean);
    }

    /** One {@code id:quantity} piece as a line, or null for anything else. */
    private static CartLine lineOf(final String piece) {
        final int colon = piece.indexOf(QTY_SEPARATOR);
        if (colon <= 0 || colon != piece.lastIndexOf(QTY_SEPARATOR)) {
            return null;
        }
        final String variantId = piece.substring(0, colon);
        final int qty = quantityOf(piece.substring(colon + 1));
        return (qty < 1 || !StoreIds.isId(variantId)) ? null : new CartLine(variantId, qty);
    }

    /**
     * A quantity written in ASCII digits, saturating just above {@link #MAX_QTY} so that no run of digits, however
     * long, overflows or throws; 0 for anything that is not all digits (a sign, a space, a decimal point).
     */
    private static int quantityOf(final String digits) {
        if (digits.isEmpty()) {
            return 0;
        }
        int qty = 0;
        for (int i = 0; i < digits.length(); i++) {
            final char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                return 0;
            }
            qty = Math.min(MAX_QTY + 1, qty * 10 + (c - '0'));
        }
        return qty;
    }
}
