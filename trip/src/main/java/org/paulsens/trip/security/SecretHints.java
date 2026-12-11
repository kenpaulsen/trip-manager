package org.paulsens.trip.security;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a page may show of a stored processor secret: its kind and its last four characters, the way Stripe's own
 * dashboard shows {@code sk_test_...a1b2}, so an administrator can see a secret IS saved, and which one, without the
 * page ever holding it. The whole secret never leaves the bean that calls this.
 */
public final class SecretHints {
    /**
     * Below this length a secret shows no characters at all: four of a short secret would be a large part of it.
     * Every real Stripe key and signing secret, and every PayPal client secret, is far longer.
     */
    static final int MIN_LENGTH_FOR_CHARS = 16;
    private static final int SHOWN = 4;
    /** Stripe's kind prefixes: secret, restricted and publishable keys with their mode, and webhook secrets. */
    private static final Pattern PREFIX = Pattern.compile("^((?:sk|rk|pk)_(?:test|live)_|whsec_)");
    private static final String ELLIPSIS = "…";

    private SecretHints() {
    }

    /**
     * The hint for {@code secret}: {@code sk_live_…9f3c}, {@code whsec_…77ab}, {@code …a1b2} (a PayPal secret);
     * {@code ""} for a secret too short to show any of; null when nothing is stored.
     */
    public static String mask(final String secret) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        final String value = secret.trim();
        final Matcher prefix = PREFIX.matcher(value);
        final String kind = prefix.find() ? prefix.group(1) : "";
        if (value.length() < MIN_LENGTH_FOR_CHARS) {
            return kind.isEmpty() ? "" : kind + ELLIPSIS;
        }
        return kind + ELLIPSIS + value.substring(value.length() - SHOWN);
    }
}
