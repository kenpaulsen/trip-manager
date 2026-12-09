package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.util.Util;

/**
 * One buyable form of a {@link StoreProduct}, inline in its row: a value for each of the product's options (none
 * for a product without options, which has exactly one variant) and the price. A cart line names a variant by
 * {@link #variantId} alone, so the id is unique within the ORGANIZATION, not just the product.
 *
 * <p>Weight and dimensions are collected now for a later shipping module and read by nothing yet.
 */
@Data
public final class StoreVariant implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** {@code StoreIds.newId()}; never reused, because orders and carts name it. */
    private String variantId;
    /** One value per {@link StoreProduct#getOptions() option}, in the options' order. */
    private List<String> optionValues;
    private long priceCents;
    /** The "was" price shown struck through; null for none. Only one above the price is a sale. */
    private Long compareAtCents;
    private String sku;
    private String barcode;
    private Integer weightGrams;
    private Integer lengthMm;
    private Integer widthMm;
    private Integer heightMm;
    /** The index in {@link StoreProduct#getPictures()} of the picture showing this variant; null for none. */
    private Integer pictureIndex;
    /** False for a combination the store does not sell (shown struck, with the reason); true when absent. */
    private boolean active;

    @Builder
    @JsonCreator
    public StoreVariant(
            @JsonProperty("variantId") final String variantId,
            @JsonProperty("optionValues") final List<String> optionValues,
            @JsonProperty("priceCents") final long priceCents,
            @JsonProperty("compareAtCents") final Long compareAtCents,
            @JsonProperty("sku") final String sku,
            @JsonProperty("barcode") final String barcode,
            @JsonProperty("weightGrams") final Integer weightGrams,
            @JsonProperty("lengthMm") final Integer lengthMm,
            @JsonProperty("widthMm") final Integer widthMm,
            @JsonProperty("heightMm") final Integer heightMm,
            @JsonProperty("pictureIndex") final Integer pictureIndex,
            @JsonProperty("active") final Boolean active) {
        this.variantId = Util.trimToNull(variantId);
        this.optionValues = (optionValues == null) ? new ArrayList<>() : new ArrayList<>(optionValues);
        this.priceCents = Math.max(0L, priceCents);
        this.compareAtCents = compareAtCents;
        this.sku = Util.trimToNull(sku);
        this.barcode = Util.trimToNull(barcode);
        this.weightGrams = weightGrams;
        this.lengthMm = lengthMm;
        this.widthMm = widthMm;
        this.heightMm = heightMm;
        this.pictureIndex = pictureIndex;
        // Sold unless said otherwise: a builder that never mentions it and a row from before the flag are active.
        this.active = active == null || active;
    }

    public StoreVariant() {
        this(null, null, 0L, null, null, null, null, null, null, null, null, null);
    }

    /** Whether the variant shows a struck-through "was" price: a compare-at price above its price. */
    @JsonIgnore
    public boolean isOnSale() {
        return compareAtCents != null && compareAtCents > priceCents;
    }

    /** The option values as one label ("L / Navy"); "" for a product without options. */
    @JsonIgnore
    public String getOptionLabel() {
        return optionValues == null ? "" : String.join(" / ", optionValues);
    }
}
