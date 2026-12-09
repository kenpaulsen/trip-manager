package org.paulsens.trip.api.dto;

import java.util.List;

/**
 * A store product as a BUYER is told of it: an allow-list record, mapped by hand in {@code StoreDtoMapper} so a
 * field added to {@code StoreProduct} reaches nobody until somebody decides it here. Deliberately absent: status
 * (only ACTIVE products are ever mapped), the tax category, tags, sort order, the ids of the trips the product is
 * gear for ({@code tripGear} says only THAT it is), who created it and when, and the row's version.
 *
 * @param productId      unique within the organization.
 * @param slug           the readable address segment, or null.
 * @param descriptionHtml cleaned rich text; may be null.
 * @param kind           {@code ProductKind} by name.
 * @param pictures       the cover first.
 * @param fromCents      the lowest price among the variants on sale.
 * @param availableFrom  when ordering opens, ISO local date-time in the store's time zone; null for no start.
 * @param availableUntil when ordering closes, the same way; null for no end.
 * @param maxPerOrder    0 for no limit of the product's own.
 * @param visibility     {@code ProductVisibility} by name: who may buy it.
 * @param pageUrl        the product's page on the organization's own site.
 */
public record StoreProductDto(String productId, String slug, String title, String subtitle, String descriptionHtml,
        String category, String kind, List<TripPictureDto> pictures, List<StoreOptionDto> options,
        List<StoreVariantDto> variants, long fromCents, String availableFrom, String availableUntil,
        int minPerOrder, int maxPerOrder, boolean featured, boolean finalSale, boolean tripGear, String pickupNote,
        String visibility, String pageUrl) {
}
