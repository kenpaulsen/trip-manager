package org.paulsens.trip.api.dto;

import java.util.List;

/**
 * A paid store order as its BUYER reads it. An allow-list: the order row also holds the buyer's assent with the
 * address and browser it came from, who handed the order over, and the dated refund entries the reports use,
 * and none of those leave here.
 *
 * @param status           {@code OrderStatus} by name.
 * @param createdAt        ISO local date-time, UTC, like {@code readyAt} and {@code pickedUpAt}.
 * @param refundedCents    everything refunded so far, tax included.
 * @param refundedTaxCents the part of that which was tax.
 * @param taxMode          {@code TaxMode} by name.
 * @param pageUrl          the order's page on the organization's own site.
 */
public record StoreOrderDto(String orderId, String orderNumber, String orgId, String sellerName, String status,
        String createdAt, List<Line> lines, StorePickupDto pickup, long subtotalCents, long taxCents,
        long totalCents, long refundedCents, long refundedTaxCents, String taxMode, String readyAt,
        String pickedUpAt, String pageUrl) {

    /** One line as the order kept it at the moment of sale; the catalog is never read for it again. */
    public record Line(String productId, String variantId, String title, String optionLabel, long unitCents,
            int quantity, long lineCents, long taxCents, boolean finalSale, String pickupNote, String pictureUrl) {
    }
}
