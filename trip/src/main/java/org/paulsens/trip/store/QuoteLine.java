package org.paulsens.trip.store;

import java.util.List;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;

/**
 * One cart line, priced: the product and variant as the catalog holds them now (a request-scoped copy; never
 * park one in a view), the unit price, the line total and its tax, with whatever is wrong or worth saying about
 * it. For a variant the catalog no longer has, {@code product} and {@code variant} are null, the amounts are 0
 * and the line carries {@code UNKNOWN_ITEM}; it is still a line, so the cart can show it and offer Remove.
 *
 * <p>The same goes for a product this viewer may not be shown: one they may not see ({@code NOT_VISIBLE}) and a
 * DRAFT ({@code NOT_FOR_SALE}) are WITHHELD, product and variant null and the amounts 0, so a quote never tells
 * anyone the title or price of something the catalog would not show them (the anonymous REST quote answers any
 * variant id a caller sends). The problem's sentence is worded to need no title.
 *
 * @param variantId the cart line's variant, always set: what a row command acts on.
 * @param qty       the quantity asked for.
 * @param product   the variant's product, or null when unknown or withheld.
 * @param variant   the variant, or null when unknown or withheld.
 * @param unitCents the variant's price now.
 * @param lineCents {@code unitCents * qty}.
 * @param tax       the line's share of the order's tax; null until a pickup location is known.
 * @param problems  why this line cannot be bought; empty when it can.
 * @param notices   what to tell the buyer about it; empty for nothing.
 */
public record QuoteLine(String variantId, int qty, StoreProduct product, StoreVariant variant, long unitCents,
        long lineCents, TaxResult.LineTax tax, List<QuoteProblem> problems, List<QuoteNotice> notices) {

    public QuoteLine {
        problems = (problems == null) ? List.of() : List.copyOf(problems);
        notices = (notices == null) ? List.of() : List.copyOf(notices);
    }

    /** Whether this line shows its product: the catalog has the variant and the viewer may be shown it. */
    public boolean known() {
        return product != null && variant != null;
    }

    /** Whether this line can be bought as it stands. */
    public boolean ok() {
        return problems.isEmpty();
    }
}
