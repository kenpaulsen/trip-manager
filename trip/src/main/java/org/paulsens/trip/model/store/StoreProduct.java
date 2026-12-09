package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.util.Util;

/**
 * Something an organization's store sells: ONE row per product in {@code store_products} (PK orgId, SK
 * productId), its options, variants and pictures inline, so the partition IS the tenancy boundary and a product
 * page is one cached read. DynamoDB is the catalog; nothing about a product lives at the payment processor.
 *
 * <p>The text is the organization's own and is never translated. {@link #descriptionHtml} is stored cleaned
 * ({@code RichTextHtml.clean}). Pictures are {@link TripPicture}s (three widths under one stem, average color,
 * alt text), at most {@link #MAX_PICTURES}, the first being the card's.
 *
 * <p>{@link #availableFrom} and {@link #availableUntil} are an order window in the STORE's zone
 * ({@link StoreSettings#zone()}), either end open: "Order by March 1". {@link #tripIds} makes a product trip
 * gear: it is badged, may be limited to those trips' travelers ({@link ProductVisibility#TRAVELERS}) and feeds
 * the sales-by-trip report; its money still belongs to the store, never to a trip's books.
 *
 * <p>{@link #version} is the optimistic lock (version 0 only creates). See {@code docs/store.md}.
 */
@Data
public final class StoreProduct implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    public static final int MAX_PICTURES = 8;
    public static final int MAX_OPTIONS = 3;
    /** A sanity cap, well inside the item-size guard: three options of a dozen values each is far more. */
    public static final int MAX_VARIANTS = 200;

    private String orgId;
    /** {@code StoreIds.newId()}: unique within the organization. */
    private String productId;
    private String title;
    private String subtitle;
    private String descriptionHtml;
    private List<TripPicture> pictures;
    private ProductStatus status;
    private ProductKind kind;
    /** One of {@link StoreSettings#getCategories()}; null for none. */
    private String category;
    private List<String> tags;
    private TaxCategory taxCategory;
    private List<ProductOption> options;
    private List<StoreVariant> variants;
    private LocalDateTime availableFrom;
    private LocalDateTime availableUntil;
    /** The fewest of this product one order may hold; never under 1. */
    private int minPerOrder;
    /** The most of this product one order may hold, over all its variants; 0 = only the cart's own limit. */
    private int maxPerOrder;
    private boolean featured;
    private int sortOrder;
    /** A readable address segment the organization may give the product; the id always works too. */
    private String slug;
    /** Where and when this product is handed over, when it differs from the pickup location's own words. */
    private String pickupNote;
    private boolean finalSale;
    private List<String> tripIds;
    private ProductVisibility visibility;
    /**
     * When the product first became {@link ProductStatus#ACTIVE}; null while it never has. A product that was
     * never offered cannot be on an order, which is the whole test for a hard delete: a DRAFT with no
     * {@code firstActiveAt} may be deleted, anything else is archived.
     */
    private LocalDateTime firstActiveAt;
    private Person.Id createdBy;
    private LocalDateTime created;
    private LocalDateTime updated;
    private long version;

    @Builder
    @JsonCreator
    public StoreProduct(
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("productId") final String productId,
            @JsonProperty("title") final String title,
            @JsonProperty("subtitle") final String subtitle,
            @JsonProperty("descriptionHtml") final String descriptionHtml,
            @JsonProperty("pictures") final List<TripPicture> pictures,
            @JsonProperty("status") final ProductStatus status,
            @JsonProperty("kind") final ProductKind kind,
            @JsonProperty("category") final String category,
            @JsonProperty("tags") final List<String> tags,
            @JsonProperty("taxCategory") final TaxCategory taxCategory,
            @JsonProperty("options") final List<ProductOption> options,
            @JsonProperty("variants") final List<StoreVariant> variants,
            @JsonProperty("availableFrom") final LocalDateTime availableFrom,
            @JsonProperty("availableUntil") final LocalDateTime availableUntil,
            @JsonProperty("minPerOrder") final int minPerOrder,
            @JsonProperty("maxPerOrder") final int maxPerOrder,
            @JsonProperty("featured") final boolean featured,
            @JsonProperty("sortOrder") final int sortOrder,
            @JsonProperty("slug") final String slug,
            @JsonProperty("pickupNote") final String pickupNote,
            @JsonProperty("finalSale") final boolean finalSale,
            @JsonProperty("tripIds") final List<String> tripIds,
            @JsonProperty("visibility") final ProductVisibility visibility,
            @JsonProperty("firstActiveAt") final LocalDateTime firstActiveAt,
            @JsonProperty("createdBy") final Person.Id createdBy,
            @JsonProperty("created") final LocalDateTime created,
            @JsonProperty("updated") final LocalDateTime updated,
            @JsonProperty("version") final long version) {
        this.orgId = orgId;
        this.productId = Util.trimToNull(productId);
        this.title = Util.trimToNull(title);
        this.subtitle = Util.trimToNull(subtitle);
        this.descriptionHtml = Util.trimToNull(descriptionHtml);
        this.pictures = (pictures == null) ? new ArrayList<>() : new ArrayList<>(pictures);
        this.status = (status == null) ? ProductStatus.DRAFT : status;
        this.kind = (kind == null) ? ProductKind.PHYSICAL : kind;
        this.category = Util.trimToNull(category);
        this.tags = (tags == null) ? new ArrayList<>() : new ArrayList<>(tags);
        this.taxCategory = (taxCategory == null) ? TaxCategory.GENERAL : taxCategory;
        this.options = (options == null) ? new ArrayList<>() : new ArrayList<>(options);
        this.variants = (variants == null) ? new ArrayList<>() : new ArrayList<>(variants);
        this.availableFrom = availableFrom;
        this.availableUntil = availableUntil;
        this.minPerOrder = Math.max(1, minPerOrder);
        this.maxPerOrder = Math.max(0, maxPerOrder);
        this.featured = featured;
        this.sortOrder = sortOrder;
        this.slug = Util.trimToNull(slug);
        this.pickupNote = Util.trimToNull(pickupNote);
        this.finalSale = finalSale;
        this.tripIds = (tripIds == null) ? new ArrayList<>() : new ArrayList<>(tripIds);
        this.visibility = (visibility == null) ? ProductVisibility.EVERYONE : visibility;
        this.firstActiveAt = firstActiveAt;
        this.createdBy = createdBy;
        this.created = created;
        this.updated = updated;
        this.version = version;
    }

    public StoreProduct() {
        this(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, 0, 0, false, 0,
                null, null, false, null, null, null, null, null, null, 0L);
    }

    /** The variant with this id, active or not; null for none. */
    public StoreVariant variant(final String variantId) {
        if (variantId == null || variants == null) {
            return null;
        }
        return variants.stream().filter(one -> variantId.equals(one.getVariantId())).findFirst().orElse(null);
    }

    /** The variants on sale, in stored order. */
    @JsonIgnore
    public List<StoreVariant> getActiveVariants() {
        return variants == null ? List.of() : variants.stream().filter(StoreVariant::isActive).toList();
    }

    /** The lowest price among the active variants ("from $18.00"); 0 for a product with none. */
    @JsonIgnore
    public long getFromCents() {
        return getActiveVariants().stream().mapToLong(StoreVariant::getPriceCents).min().orElse(0L);
    }

    /** Whether the product names a trip: it is trip gear. */
    @JsonIgnore
    public boolean isTripGear() {
        return tripIds != null && !tripIds.isEmpty();
    }

    /** The card's picture: the first one; null for a product with no picture (a designed state). */
    @JsonIgnore
    public TripPicture getCover() {
        return pictures == null || pictures.isEmpty() ? null : pictures.get(0);
    }

    /** Whether a hard delete is safe: a draft that was never offered, so no order can name it. */
    @JsonIgnore
    public boolean isDeletable() {
        return status == ProductStatus.DRAFT && firstActiveAt == null;
    }
}
