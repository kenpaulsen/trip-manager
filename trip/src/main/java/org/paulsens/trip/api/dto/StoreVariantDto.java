package org.paulsens.trip.api.dto;

import java.util.List;

/**
 * One variant of a store product as a BUYER is told of it: an allow-list, written out by hand
 * ({@code StoreDtoMapper}). The stock-keeping fields a {@code StoreVariant} also holds (SKU, barcode, weight and
 * dimensions) are the store's own and are deliberately not here.
 *
 * @param variantId      what a cart line names.
 * @param optionValues   one value per option of the product, in the options' order.
 * @param priceCents     the price of one.
 * @param compareAtCents the "was" price, or null; only one above the price is a sale.
 * @param pictureIndex   the index in the product's {@code pictures} of this variant's picture, or null.
 * @param active         false for a combination the store does not sell (shown struck).
 */
public record StoreVariantDto(String variantId, List<String> optionValues, long priceCents, Long compareAtCents,
        Integer pictureIndex, boolean active) {
}
