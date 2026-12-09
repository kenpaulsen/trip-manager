package org.paulsens.trip.store;

import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;

/**
 * Where a sale is taxed, as a {@link TaxCalculator} needs it: the jurisdiction, its combined rate and what it
 * treats differently from the categories' defaults. Today it is always a pickup location (a pickup sale is
 * taxed where it is handed over); a shipping module's options carry the buyer's address resolved to one of
 * these, which is why the calculator takes this and not a {@link PickupLocation}.
 *
 * @param id                the pickup location's id (or a later module's own key).
 * @param jurisdictionLabel who the tax is remitted to, as the tax report groups it.
 * @param ratePpm           the combined rate in parts per million of the taxable amount (82500 = 8.25%).
 * @param levels            an optional breakdown of the rate; empty for none.
 * @param taxableOverrides  category to "is it taxed here", only where it differs from the default.
 */
public record TaxDestination(String id, String jurisdictionLabel, int ratePpm, List<TaxLevel> levels,
        Map<TaxCategory, Boolean> taxableOverrides) {

    public TaxDestination {
        levels = (levels == null) ? List.of() : List.copyOf(levels);
        taxableOverrides = (taxableOverrides == null) ? Map.of() : Map.copyOf(taxableOverrides);
    }

    /** The destination a pickup location is; null for null. */
    public static TaxDestination of(final PickupLocation location) {
        return (location == null) ? null : new TaxDestination(location.getId(), location.getJurisdictionLabel(),
                location.getRatePpm(), location.getLevels(), location.getTaxableOverrides());
    }

    /** Whether a sale in {@code category} is taxed here: this destination's own answer, else the default. */
    public boolean taxes(final TaxCategory category) {
        final TaxCategory asked = (category == null) ? TaxCategory.GENERAL : category;
        final Boolean own = taxableOverrides.get(asked);
        return (own == null) ? asked.taxableByDefault() : own;
    }
}
