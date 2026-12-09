package org.paulsens.trip.store;

/**
 * The sales tax seam ({@code docs/store.md}, "Plug-in seams"): given an order's lines and where it is taxed, the
 * tax. Chosen per store by {@link StoreModules#tax}; called from ONE place, {@link StoreQuotes#quote}. Checkout
 * snapshots that quote on the pending order, and finalizing a paid order never calls a calculator again: the
 * buyer is charged the tax they were shown.
 *
 * <p>An implementation is pure (no store, no clock, no request) unless it says otherwise: a later calculator
 * that asks a service (Stripe Tax) must fail CLOSED, with an exception the quote turns into "tax could not be
 * worked out, try again", never with a silent zero.
 */
public interface TaxCalculator {

    /**
     * The tax for {@code input}. Never null; the result answers the input's lines index for index, and its
     * lines' tax adds up to its total exactly.
     */
    TaxResult compute(TaxInput input);
}
