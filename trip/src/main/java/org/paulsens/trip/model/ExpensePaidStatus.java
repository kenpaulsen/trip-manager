package org.paulsens.trip.model;

import java.util.Locale;

/**
 * Whether an {@link ExpenseLine} is claimed on the report ({@code NOT_PAID}, labeled "Claimed": it counts toward
 * what is due) or was paid separately. A line paid separately still counts as spent against the budget but drops
 * out of what the report says is due ({@code pay/ExpenseMath.outOfPocket}).
 *
 * <p>{@code ORG} (the organization paid directly) and {@code REIMBURSED} (already reimbursed before the report)
 * are two stored values with ONE label, "Paid separately", since 2026-12: nothing computed ever told them apart,
 * and "Already reimbursed" read like the report's own recorded payments. Both names stay for stored rows and REST.
 */
public enum ExpensePaidStatus {
    NOT_PAID,
    ORG,
    REIMBURSED;

    public String getLabel() {
        return EnumLabels.of(this);
    }

    /** The label in an explicit language: a mail or PDF whose reader is not the one making the request. */
    public String getLabel(final Locale locale) {
        return EnumLabels.of(this, locale);
    }

    /** The text on the line's chip, its label; null for a claimed line, which shows none. */
    public String getChip() {
        return isSettled() ? getLabel() : null;
    }

    /** {@link #getChip()} in an explicit language. */
    public String getChip(final Locale locale) {
        return isSettled() ? getLabel(locale) : null;
    }

    /** Whether the line was paid separately, outside the report, so it is not part of what is due. */
    public boolean isSettled() {
        return this != NOT_PAID;
    }
}
