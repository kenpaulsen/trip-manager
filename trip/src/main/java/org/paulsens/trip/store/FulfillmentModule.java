package org.paulsens.trip.store;

import java.util.List;
import org.paulsens.trip.model.store.StoreSettings;

/**
 * The delivery seam ({@code docs/store.md}, "Plug-in seams"): how an order can reach its buyer. v1 is pickup
 * only ({@link PickupFulfillment}). A shipping module is one more {@code FulfillmentMode} whose options carry a
 * cost and the destination the sale is taxed at, which is the input {@link TaxCalculator} already takes, so
 * shipping changes neither the quote's shape nor the tax seam.
 *
 * <p>Called from ONE place, {@link StoreQuotes#quote}. Pure: the settings in hand are the whole input.
 */
public interface FulfillmentModule {

    /**
     * The choices open to this cart, in the order the checkout page lists them; empty when the order cannot be
     * fulfilled at all (a store with no open pickup location), which the quote reports as a problem.
     */
    List<FulfillmentOption> options(List<CartLine> cart, StoreSettings settings);
}
