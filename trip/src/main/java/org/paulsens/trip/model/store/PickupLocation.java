package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.util.Util;

/**
 * A place a store's orders are picked up, inline in {@link StoreSettings}. A pickup sale is taxed where it is
 * handed over, so the location carries the sales tax: ONE combined rate the store's admin entered
 * ({@link #ratePpm}), the name of the jurisdiction it is remitted to, an optional breakdown by level, and the
 * categories this location treats differently from {@link TaxCategory#taxableByDefault()}.
 *
 * <p>An order snapshots the location it chose ({@link PickupSnapshot}), so editing or retiring one never changes
 * an order already placed. A location is retired, not deleted, once an order may name it.
 */
@Data
public final class PickupLocation implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** {@code StoreIds.newId()}: unique within the organization's settings. */
    private String id;
    private String name;
    /** Free text, as it is printed: lines separated by newlines. */
    private String address;
    /** When and how to pick up ("Sundays after the 10:30 service, at the welcome desk"). */
    private String instructions;
    /** Who the tax is remitted to, as the tax report groups it ("Texas state and local sales tax"). */
    private String jurisdictionLabel;
    /**
     * The combined sales tax rate in parts per million of the taxable amount (82500 = 8.25%, 83750 = 8.375%);
     * never negative. Read as a percent through {@code store/TaxRates}.
     */
    private int ratePpm;
    private List<TaxLevel> levels;
    /** Category to "is it taxed here", only for the categories this location decides differently. */
    private Map<TaxCategory, Boolean> taxableOverrides;
    /** No longer offered at checkout; kept because the settings page lists it and orders snapshot it. */
    private boolean retired;

    @Builder
    @JsonCreator
    public PickupLocation(
            @JsonProperty("id") final String id,
            @JsonProperty("name") final String name,
            @JsonProperty("address") final String address,
            @JsonProperty("instructions") final String instructions,
            @JsonProperty("jurisdictionLabel") final String jurisdictionLabel,
            @JsonProperty("ratePpm") final int ratePpm,
            @JsonProperty("levels") final List<TaxLevel> levels,
            @JsonProperty("taxableOverrides") final Map<TaxCategory, Boolean> taxableOverrides,
            @JsonProperty("retired") final boolean retired) {
        this.id = Util.trimToNull(id);
        this.name = Util.trimToNull(name);
        this.address = Util.trimToNull(address);
        this.instructions = Util.trimToNull(instructions);
        this.jurisdictionLabel = Util.trimToNull(jurisdictionLabel);
        this.ratePpm = Math.max(0, ratePpm);
        this.levels = (levels == null) ? new ArrayList<>() : new ArrayList<>(levels);
        this.taxableOverrides = new EnumMap<>(TaxCategory.class);
        if (taxableOverrides != null) {
            // Only real answers: a null value would read as "no override" anyway, and a copy of the map refuses one.
            for (final Map.Entry<TaxCategory, Boolean> entry : taxableOverrides.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    this.taxableOverrides.put(entry.getKey(), entry.getValue());
                }
            }
        }
        this.retired = retired;
    }

    public PickupLocation() {
        this(null, null, null, null, null, 0, null, null, false);
    }

    /** Whether a sale in {@code category} is taxed here: this location's own answer, else the category's default. */
    public boolean taxes(final TaxCategory category) {
        final TaxCategory asked = (category == null) ? TaxCategory.GENERAL : category;
        final Boolean own = (taxableOverrides == null) ? null : taxableOverrides.get(asked);
        return (own == null) ? asked.taxableByDefault() : own;
    }
}
