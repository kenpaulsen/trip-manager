package org.paulsens.trip.store;

/**
 * Something worth telling the buyer about a cart line that does NOT stop the purchase: what the page shows as a
 * badge or a line of small print. A code, worded by the bean ({@code storeCart.noticeText}).
 *
 * @param code   which notice.
 * @param detail the one value the sentence needs (a date as ISO text, a count), or null.
 */
public record QuoteNotice(Code code, String detail) {

    /** The notices a quote can carry. */
    public enum Code {
        /** Ordering closes at a set time; {@code detail} is when ("Order by March 1"). */
        ORDER_BY,
        /** The product is a final sale: no return or exchange. */
        FINAL_SALE,
        /** The product is trip gear. */
        TRIP_GEAR,
        /** The product has its own pickup note; {@code detail} is the note, the organization's own words. */
        PICKUP_NOTE,
        /** The inventory module reports few left; {@code detail} is how many. */
        LOW_STOCK
    }

    public static QuoteNotice of(final Code code) {
        return new QuoteNotice(code, null);
    }

    public static QuoteNotice of(final Code code, final Object detail) {
        return new QuoteNotice(code, detail == null ? null : detail.toString());
    }
}
