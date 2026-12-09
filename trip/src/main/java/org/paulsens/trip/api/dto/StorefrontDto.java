package org.paulsens.trip.api.dto;

import java.util.List;

/**
 * One organization's storefront: what it is called, where orders are picked up, and its catalog as the caller
 * may see it. An allow-list like its parts: the store's settings hold who is notified of orders and which
 * processor is charged, and none of that is here.
 *
 * @param name       the store's name, else the organization's.
 * @param sellerName the organization's name ("Sold by ...").
 * @param introHtml  cleaned rich text; blank for none.
 * @param timeZone   the zone the products' order windows are written in.
 * @param taxMode    {@code TaxMode} by name: {@code NONE}, or a tax line is shown on every quote.
 * @param categories in the store's order, only those with a product listed here.
 * @param pickups    the open pickup locations.
 * @param policyUrl  the page with the store's Terms of Sale and Refund policy.
 * @param storeUrl   the storefront's page on the organization's own site.
 */
public record StorefrontDto(String orgId, String name, String sellerName, String introHtml, String timeZone,
        String taxMode, List<String> categories, List<StorePickupDto> pickups, List<StoreProductDto> products,
        String policyUrl, String storeUrl) {
}
