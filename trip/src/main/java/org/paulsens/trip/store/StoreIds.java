package org.paulsens.trip.store;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The store's identifiers ({@code docs/store.md}, "Tables"). Here, not in {@code model.store}: the model sweep
 * requires every class of that package to be {@code Serializable}, and this one is never an object.
 *
 * <ul>
 *   <li>A product, variant or pickup location id is {@link #newId()}: {@value #ID_LENGTH} characters of
 *       Crockford base32 (no I, L, O or U, so an id never reads as a word or a digit), 50 random bits. Short
 *       because a cart cookie holds up to thirty variant ids; unique within the ORGANIZATION, which the saving
 *       bean checks (a variant id alone names a cart line).</li>
 *   <li>An order id is {@link #orderId}: the UTC second, a dash, the payment id. Deterministic, so finalizing a
 *       paid order twice writes one row, and time-sorted as text, so a period is one {@code BETWEEN} key
 *       query.</li>
 *   <li>An order number is {@link #orderNumber}: what people read and say, {@code 1209-7K3Q}.</li>
 * </ul>
 */
public final class StoreIds {

    public static final int ID_LENGTH = 10;

    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int BITS_PER_CHAR = 5;
    private static final int NUMBER_SUFFIX_LENGTH = 4;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT);
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MMdd", Locale.ROOT);

    private StoreIds() {
    }

    /** A fresh id for a product, a variant or a pickup location. */
    public static String newId() {
        final StringBuilder id = new StringBuilder(ID_LENGTH);
        for (int i = 0; i < ID_LENGTH; i++) {
            id.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return id.toString();
    }

    /** Whether {@code text} has the shape of {@link #newId()}: what a cart cookie's variant id must look like. */
    public static boolean isId(final String text) {
        return text != null && text.length() == ID_LENGTH && text.chars().allMatch(c -> ALPHABET.indexOf(c) >= 0);
    }

    /**
     * The id of the order a payment pays for: {@code {yyyyMMddHHmmss}-{paymentId}}, the stamp being
     * {@code createdAtUtc}. Decided ONCE, when the payment starts, and stored on its pending order: finalize
     * reads it from there and never recomputes it.
     */
    public static String orderId(final LocalDateTime createdAtUtc, final String paymentId) {
        return createdAtUtc.format(STAMP) + "-" + paymentId;
    }

    /**
     * The order's short display number: the month and day the order was placed in the STORE's zone (the date its
     * buyer and its staff would name), a dash, and four base32 characters derived from the payment id, so the
     * same payment always gets the same number. Not unique by construction (a million combinations a day); the
     * staff list finds an order by it within a day, and the order id remains the key.
     */
    public static String orderNumber(final LocalDateTime createdAtUtc, final ZoneId storeZone,
            final String paymentId) {
        final LocalDateTime local = createdAtUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(storeZone)
                .toLocalDateTime();
        return local.format(MONTH_DAY) + "-" + suffixOf(paymentId);
    }

    private static String suffixOf(final String paymentId) {
        final byte[] hash = sha256(paymentId == null ? "" : paymentId);
        // Twenty bits of the hash, five at a time.
        final int bits = ((hash[0] & 0xff) << 16) | ((hash[1] & 0xff) << 8) | (hash[2] & 0xff);
        final StringBuilder suffix = new StringBuilder(NUMBER_SUFFIX_LENGTH);
        for (int i = NUMBER_SUFFIX_LENGTH - 1; i >= 0; i--) {
            suffix.append(ALPHABET.charAt((bits >> (i * BITS_PER_CHAR)) & (ALPHABET.length() - 1)));
        }
        return suffix.toString();
    }

    private static byte[] sha256(final String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException ex) {
            // Every Java platform ships SHA-256; this cannot happen.
            throw new IllegalStateException(ex);
        }
    }
}
