package org.paulsens.trip.model;

/**
 * What an organization's administrative document ({@link WaiverDocument}) is for (docs/waivers.md, "Kinds"): a
 * TRIP document travelers sign, or the organization's own addition to one of the platform's policy pages
 * (Privacy, Terms, Support), shown below the platform text on that page of its site. A stored row with no kind is
 * a TRIP document: every row written before the kinds existed.
 *
 * <p>The two store kinds (docs/store.md) are policies too, one live each, but they add to no platform page: they
 * are the organization's own Terms of Sale and Refund policy, shown on its store's policy page and accepted at
 * checkout by version and hash. A store's admin manages them, which is {@code WaiverCommands}' gate to open.
 */
public enum AdminDocKind {
    TRIP,
    PRIVACY,
    TERMS,
    SUPPORT,
    STORE_TERMS,
    STORE_REFUND;

    /** Whether this is one of the store's two policies, which a Store Admin manages. */
    public boolean isStorePolicy() {
        return this == STORE_TERMS || this == STORE_REFUND;
    }

    /** Whether this is a policy-page addition: at most one live per organization, its title fixed. */
    public boolean isPolicy() {
        return this != TRIP;
    }

    /** The kind a client named: TRIP for none (blank), null for a name that is no kind (the caller refuses it). */
    public static AdminDocKind named(final String name) {
        if (name == null || name.isBlank()) {
            return TRIP;
        }
        for (final AdminDocKind kind : values()) {
            if (kind.name().equalsIgnoreCase(name.trim())) {
                return kind;
            }
        }
        return null;
    }
}
