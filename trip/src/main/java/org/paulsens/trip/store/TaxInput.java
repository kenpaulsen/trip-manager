package org.paulsens.trip.store;

import java.util.List;
import org.paulsens.trip.model.store.TaxCategory;

/**
 * What a {@link TaxCalculator} is asked: the order's lines, each as an amount in a tax category, and where the
 * sale is taxed. A null destination is "not known yet" (the buyer has not chosen a pickup location): a
 * calculator then answers no tax, and the cart says tax is worked out at checkout.
 *
 * @param lines       the lines in cart order; a {@link TaxResult} answers them index for index.
 * @param destination where the sale is taxed, or null when not chosen yet.
 */
public record TaxInput(List<Line> lines, TaxDestination destination) {

    public TaxInput {
        lines = (lines == null) ? List.of() : List.copyOf(lines);
    }

    /**
     * One line to tax.
     *
     * @param category    the product's tax category.
     * @param amountCents the line before tax: unit price times quantity.
     */
    public record Line(TaxCategory category, long amountCents) {
    }
}
