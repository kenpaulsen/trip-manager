package org.paulsens.trip.model.store;

/**
 * How an order reaches its buyer ({@code store/StoreModules.fulfillment}): picked up at one of the store's
 * pickup locations. Shipping is a second constant with its own module.
 */
public enum FulfillmentMode {
    PICKUP
}
