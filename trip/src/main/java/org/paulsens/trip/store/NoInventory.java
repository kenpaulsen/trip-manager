package org.paulsens.trip.store;

import java.time.Instant;
import java.util.List;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;

/** The module of a store that tracks no stock: everything is available, and there is nothing to hold. */
public final class NoInventory implements InventoryModule {

    @Override
    public Availability availability(final String orgId, final StoreProduct product, final StoreVariant variant,
            final int qty) {
        return Availability.untracked();
    }

    @Override
    public boolean reserve(final String orgId, final String orderId, final List<CartLine> lines,
            final Instant expiresAt) {
        return true;
    }

    @Override
    public boolean commit(final String orgId, final String orderId) {
        return true;
    }

    @Override
    public void release(final String orgId, final String orderId) {
        // Nothing is ever held.
    }
}
