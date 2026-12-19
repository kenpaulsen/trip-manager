package org.paulsens.trip.model;

import java.util.Locale;

/**
 * Where a {@link TripExpenseReport} stands, DERIVED from its stamps, payments and balance and never stored
 * ({@code pay/ExpenseMath.status}): Settled (the constant is still {@code PAID}) once nothing is due either
 * way on a submitted or paid report; with payments and a balance left, Overpaid or Partly paid; before any
 * payment Submitted once someone has submitted it, else Draft. Editing stays open in every state.
 */
public enum ExpenseStatus {
    DRAFT,
    SUBMITTED,
    PARTLY_PAID,
    OVERPAID,
    PAID;

    public String getLabel() {
        return EnumLabels.of(this);
    }

    /** The label in an explicit language: a mail or PDF whose reader is not the one making the request. */
    public String getLabel(final Locale locale) {
        return EnumLabels.of(this, locale);
    }
}
