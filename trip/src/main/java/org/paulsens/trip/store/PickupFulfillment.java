package org.paulsens.trip.store;

import java.util.List;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.StoreSettings;

/** Pickup: one free option per open pickup location of the store, taxed where it is handed over. */
public final class PickupFulfillment implements FulfillmentModule {

    @Override
    public List<FulfillmentOption> options(final List<CartLine> cart, final StoreSettings settings) {
        return settings == null ? List.of()
                : settings.getOpenPickups().stream().map(PickupFulfillment::optionOf).toList();
    }

    private static FulfillmentOption optionOf(final PickupLocation location) {
        return new FulfillmentOption(location.getId(), location.getName(), 0L, TaxDestination.of(location),
                PickupSnapshot.of(location));
    }
}
