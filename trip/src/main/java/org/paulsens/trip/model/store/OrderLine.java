package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.Data;

/**
 * One line of an order, a SNAPSHOT of what was sold: the title, options, price and tax treatment as the buyer
 * saw them, so a later edit of the product changes no order, confirmation or tax report. Money is long cents.
 *
 * <p>The tax fields are the record a seller must keep: the category, how much of the line was taxable and how
 * much exempt (and why), the rate, and the tax itself as the calculator allocated it to this line (the lines'
 * tax adds up to the order's exactly). {@link #getLineCents()} is always {@code taxableCents + exemptCents}.
 */
@Data
public final class OrderLine implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private String productId;
    private String variantId;
    private String title;
    /** Option name to chosen value, in the product's option order ("Size" to "L"); empty for none. */
    private Map<String, String> options;
    private String sku;
    /** The product's store category when sold: what the sales journal groups by. */
    private String category;
    private long unitCents;
    private int quantity;
    private TaxCategory taxCategory;
    private long taxableCents;
    private long exemptCents;
    /**
     * Why {@link #exemptCents} was not taxed: a stable code the calculator wrote ({@code store/TaxResult}:
     * {@code CATEGORY_EXEMPT}, {@code NOT_COLLECTED}), worded by whoever displays it; null when none was exempt.
     */
    private String exemptReason;
    /** The rate applied to {@link #taxableCents}, in parts per million (82500 = 8.25%); 0 when none. */
    private int ratePpm;
    private long taxCents;
    private boolean finalSale;
    /** The trips the product named when sold: the sales-by-trip report's key. Never a ledger binding. */
    private List<String> tripIds;
    private String pickupNote;
    /** The stem of the picture shown for the line ({@code TripPicture.key}); null for none. */
    private String pictureKey;

    @Builder
    @JsonCreator
    public OrderLine(
            @JsonProperty("productId") final String productId,
            @JsonProperty("variantId") final String variantId,
            @JsonProperty("title") final String title,
            @JsonProperty("options") final Map<String, String> options,
            @JsonProperty("sku") final String sku,
            @JsonProperty("category") final String category,
            @JsonProperty("unitCents") final long unitCents,
            @JsonProperty("quantity") final int quantity,
            @JsonProperty("taxCategory") final TaxCategory taxCategory,
            @JsonProperty("taxableCents") final long taxableCents,
            @JsonProperty("exemptCents") final long exemptCents,
            @JsonProperty("exemptReason") final String exemptReason,
            @JsonProperty("ratePpm") final int ratePpm,
            @JsonProperty("taxCents") final long taxCents,
            @JsonProperty("finalSale") final boolean finalSale,
            @JsonProperty("tripIds") final List<String> tripIds,
            @JsonProperty("pickupNote") final String pickupNote,
            @JsonProperty("pictureKey") final String pictureKey) {
        this.productId = productId;
        this.variantId = variantId;
        this.title = title;
        this.options = (options == null) ? new LinkedHashMap<>() : new LinkedHashMap<>(options);
        this.sku = sku;
        this.category = category;
        this.unitCents = unitCents;
        this.quantity = quantity;
        this.taxCategory = (taxCategory == null) ? TaxCategory.GENERAL : taxCategory;
        this.taxableCents = taxableCents;
        this.exemptCents = exemptCents;
        this.exemptReason = exemptReason;
        this.ratePpm = ratePpm;
        this.taxCents = taxCents;
        this.finalSale = finalSale;
        this.tripIds = (tripIds == null) ? new ArrayList<>() : new ArrayList<>(tripIds);
        this.pickupNote = pickupNote;
        this.pictureKey = pictureKey;
    }

    public OrderLine() {
        this(null, null, null, null, null, null, 0L, 0, null, 0L, 0L, null, 0, 0L, false, null, null, null);
    }

    /** The line before tax: unit price times quantity. */
    @JsonIgnore
    public long getLineCents() {
        return unitCents * quantity;
    }

    /** The chosen values as one label ("L / Navy"); "" for a product without options. */
    @JsonIgnore
    public String getOptionLabel() {
        return options == null ? "" : String.join(" / ", options.values());
    }
}
