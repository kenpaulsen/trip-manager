package org.paulsens.trip.store;

import org.paulsens.trip.model.store.PickupSnapshot;

/**
 * One way an order can reach its buyer, as a {@link FulfillmentModule} offers it: what the buyer chooses at
 * checkout, what it costs, and where the sale is then taxed.
 *
 * @param id             what the page posts back and {@link StoreQuotes#quote} takes as {@code pickupId}: a
 *                       pickup location's id today.
 * @param label          what the buyer reads; the organization's own words, never translated.
 * @param costCents      what this choice adds to the order; 0 for a pickup.
 * @param taxDestination where a sale fulfilled this way is taxed.
 * @param pickup         the pickup location as an order would snapshot it; null for a choice that is not one.
 */
public record FulfillmentOption(String id, String label, long costCents, TaxDestination taxDestination,
        PickupSnapshot pickup) {
}
