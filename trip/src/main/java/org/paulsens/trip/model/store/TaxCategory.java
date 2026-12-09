package org.paulsens.trip.model.store;

import org.paulsens.trip.model.EnumLabels;

/**
 * How a product is treated for sales tax. The category alone decides nothing: a pickup location's rate applies
 * to every category but {@link #NON_TAXABLE} unless that location overrides one
 * ({@link PickupLocation#isTaxable}), because whether clothing, books or food are taxed differs by state and is
 * the organization's accountant's call, never an assumption of this code.
 */
public enum TaxCategory {
    GENERAL,
    CLOTHING,
    BOOK,
    FOOD,
    DIGITAL,
    SERVICE_ADMISSION,
    NON_TAXABLE;

    /** Whether a sale in this category is taxed where a pickup location says nothing about it. */
    public boolean taxableByDefault() {
        return this != NON_TAXABLE;
    }

    public String getLabel() {
        return EnumLabels.of(this);
    }
}
