package org.paulsens.trip.model.store;

/**
 * How a store's sales tax is worked out ({@code store/StoreModules.tax}): not at all, or from the rate its
 * admin entered for each pickup location. A later, fee-bearing calculator (Stripe Tax) is one more constant.
 */
public enum TaxMode {
    NONE,
    MANUAL
}
