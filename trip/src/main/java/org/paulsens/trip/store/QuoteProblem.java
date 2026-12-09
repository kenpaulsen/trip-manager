package org.paulsens.trip.store;

/**
 * Why a cart line, or the order as a whole, cannot be bought as it stands. A code and nothing else: the pure
 * code never words anything, so the bean that shows a quote turns each into a sentence in the reader's language
 * ({@code storeCart.problemText}), and REST sends the code beside it.
 *
 * <p>Any problem anywhere makes a quote not {@link Quote#payable}. A line with a problem still shows in the cart
 * (with what is known of it) until the buyer removes it: the cart cookie is never rewritten on a GET.
 *
 * @param code   which problem.
 * @param detail the one value the sentence needs (a limit, a date as ISO text), or null.
 */
public record QuoteProblem(Code code, String detail) {

    /** The problems a quote can report; a line's first, then the order's. */
    public enum Code {
        /** The variant is not in this organization's catalog any more (or never was: an edited cookie). */
        UNKNOWN_ITEM,
        /** The product is not ACTIVE. */
        NOT_FOR_SALE,
        /** The variant is switched off: a combination the store does not sell. */
        VARIANT_UNAVAILABLE,
        /** The viewer may not buy it: sign in, or it is for a trip's travelers only. */
        NOT_VISIBLE,
        /** Ordering has not opened yet; {@code detail} is the opening time. */
        NOT_OPEN_YET,
        /** Ordering has closed; {@code detail} is the closing time. */
        ORDERING_CLOSED,
        /** Fewer than the product's minimum per order; {@code detail} is the minimum. */
        BELOW_MINIMUM,
        /** More than the product's maximum per order, over all its variants; {@code detail} is the maximum. */
        ABOVE_MAXIMUM,
        /** The inventory module has fewer than asked; {@code detail} is what is left. */
        OUT_OF_STOCK,
        /** ORDER: the cart has no line. */
        EMPTY_CART,
        /** ORDER: the store is not open ({@code StoreAccess.isOpen}); the bean adds this, the pure code cannot. */
        STORE_CLOSED,
        /** ORDER: the store has no open pickup location, so nothing can be handed over. */
        NO_PICKUP_LOCATION,
        /** ORDER: the pickup location asked for is unknown or retired; the buyer chooses again. */
        PICKUP_UNAVAILABLE
    }

    public static QuoteProblem of(final Code code) {
        return new QuoteProblem(code, null);
    }

    public static QuoteProblem of(final Code code, final Object detail) {
        return new QuoteProblem(code, detail == null ? null : detail.toString());
    }
}
