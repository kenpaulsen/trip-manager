package org.paulsens.trip.model.store;

import org.paulsens.trip.model.EnumLabels;

/**
 * Where a {@link StoreProduct} is in its life. Only an ACTIVE product is sold; a DRAFT has never been offered
 * (or was taken back before a sale), and an ARCHIVED one is kept because orders name it.
 */
public enum ProductStatus {
    DRAFT,
    ACTIVE,
    ARCHIVED;

    public String getLabel() {
        return EnumLabels.of(this);
    }
}
