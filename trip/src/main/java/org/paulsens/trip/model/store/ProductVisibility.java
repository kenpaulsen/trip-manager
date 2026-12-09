package org.paulsens.trip.model.store;

import org.paulsens.trip.model.EnumLabels;

/**
 * Who may see and buy a product: anyone, anyone signed in, or only the travelers of the trips the product names
 * ({@link StoreProduct#getTripIds()}). The anonymous storefront API serves EVERYONE products only.
 */
public enum ProductVisibility {
    EVERYONE,
    SIGNED_IN,
    TRAVELERS;

    public String getLabel() {
        return EnumLabels.of(this);
    }
}
