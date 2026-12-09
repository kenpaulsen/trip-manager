package org.paulsens.trip.api.dto;

import java.util.List;

/**
 * A cart priced by the store's one pricing function ({@code StoreQuotes.quote}): what the cart page shows, and
 * the total a checkout must echo back ({@code expectedTotalCents}). A line whose product the caller may not be
 * shown, or that is not in the catalog, carries its {@code variantId}, {@code qty} and problems and nothing else.
 *
 * @param problems  what is wrong with the order as a whole; each line carries its own.
 * @param taxKnown  false while the store collects tax and no pickup location is chosen: the total is not final.
 * @param payable   whether a checkout of exactly this cart would start.
 * @param taxMode   {@code TaxMode} by name.
 * @param pickup    the pickup location the quote is for, or null.
 * @param closesAt  when the first order window among the lines closes (ISO local date-time, the store's zone).
 */
public record StoreQuoteDto(List<Line> lines, List<Problem> problems, long subtotalCents, long taxCents,
        long totalCents, int itemCount, boolean taxKnown, boolean payable, String taxMode, StorePickupDto pickup,
        String closesAt) {

    /**
     * Why a line or the order cannot be bought: the code to branch on, the one value its sentence needs, and
     * that sentence in the caller's language.
     */
    public record Problem(String code, String detail, String message) {
    }

    /** Something a buyer should know about a line that does not stop the order ({@code QuoteNotice} by name). */
    public record Notice(String code, String detail) {
    }

    /** One cart line, priced. {@code pictureUrl} is the variant's picture, else the product's cover, or null. */
    public record Line(String variantId, int qty, String productId, String title, String optionLabel,
            long unitCents, long lineCents, long taxCents, String pictureUrl, List<Problem> problems,
            List<Notice> notices) {
    }
}
