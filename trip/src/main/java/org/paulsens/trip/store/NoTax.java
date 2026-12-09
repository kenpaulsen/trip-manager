package org.paulsens.trip.store;

/** The calculator of a store that collects no sales tax: nothing is taxed, and every line says so. */
public final class NoTax implements TaxCalculator {

    @Override
    public TaxResult compute(final TaxInput input) {
        return TaxResult.untaxed(input, TaxResult.NOT_COLLECTED);
    }
}
