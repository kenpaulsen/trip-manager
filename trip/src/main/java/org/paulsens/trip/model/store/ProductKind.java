package org.paulsens.trip.model.store;

import org.paulsens.trip.model.EnumLabels;

/**
 * What is sold: a thing handed over, or a service. DIGITAL is reserved (no delivery is built), so nothing offers
 * it yet; it is here so a stored row never needs a new constant to say it.
 */
public enum ProductKind {
    PHYSICAL,
    SERVICE,
    DIGITAL;

    public String getLabel() {
        return EnumLabels.of(this);
    }
}
