package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.util.Util;

/**
 * One thing a buyer chooses about a product ("Size", "Color") and the values it offers, in the order the
 * product page shows them. A product has at most {@link StoreProduct#MAX_OPTIONS}; each {@link StoreVariant}
 * names one value per option, in the options' order.
 */
@Data
public final class ProductOption implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private String name;
    private List<String> values;
    /**
     * Value to color token, for the values drawn as a swatch instead of a text pill ("Navy" to {@code #1f2a44}).
     * A token is a CSS color the admin page validated; a value with none is a pill.
     */
    private Map<String, String> swatches;

    @Builder
    @JsonCreator
    public ProductOption(
            @JsonProperty("name") final String name,
            @JsonProperty("values") final List<String> values,
            @JsonProperty("swatches") final Map<String, String> swatches) {
        this.name = Util.trimToNull(name);
        this.values = (values == null) ? new ArrayList<>() : new ArrayList<>(values);
        this.swatches = (swatches == null) ? new LinkedHashMap<>() : new LinkedHashMap<>(swatches);
    }

    public ProductOption() {
        this(null, null, null);
    }

    /** The swatch color of {@code value}, or null when it is drawn as a text pill. */
    public String swatchOf(final String value) {
        return (value == null || swatches == null) ? null : swatches.get(value);
    }
}
