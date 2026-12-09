package org.paulsens.trip.store;

import org.paulsens.trip.model.store.FulfillmentMode;
import org.paulsens.trip.model.store.InventoryMode;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxMode;

/**
 * Resolves a store's plug-in modules from its settings: the {@code PaymentProcessors.forConfig} precedent, an
 * enum switch per seam, so adding a module is a constant, a class and a case, and the compiler names every
 * switch that must learn it. Settings of an organization that has saved none (null) get the modules of a store
 * that does nothing extra.
 */
public final class StoreModules {

    private StoreModules() {
    }

    /** The tax calculator in force: none while the store does not collect tax, whatever mode is stored. */
    public static TaxCalculator tax(final StoreSettings settings) {
        final TaxMode mode = (settings == null) ? TaxMode.NONE : settings.taxModeInForce();
        return switch (mode) {
            case NONE -> new NoTax();
            case MANUAL -> new ManualTax();
        };
    }

    public static InventoryModule inventory(final StoreSettings settings) {
        final InventoryMode mode = (settings == null || settings.getInventoryMode() == null)
                ? InventoryMode.NONE : settings.getInventoryMode();
        return switch (mode) {
            case NONE -> new NoInventory();
        };
    }

    public static FulfillmentModule fulfillment(final StoreSettings settings) {
        final FulfillmentMode mode = (settings == null || settings.getFulfillmentMode() == null)
                ? FulfillmentMode.PICKUP : settings.getFulfillmentMode();
        return switch (mode) {
            case PICKUP -> new PickupFulfillment();
        };
    }
}
