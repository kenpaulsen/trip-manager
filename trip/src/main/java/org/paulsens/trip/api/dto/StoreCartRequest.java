package org.paulsens.trip.api.dto;

import java.util.List;

/**
 * A cart sent to the store API, to be priced or checked out. The cart is {@code lines}, else {@code cart} (the
 * cart cookie's own text, {@code v1|variantId:qty|...}); the server prices it, a client's prices are never read.
 *
 * @param pickupId           the pickup location chosen; may be absent while the store has exactly one open.
 * @param expectedTotalCents checkout only: the total of the quote the buyer was shown. Required there.
 * @param acceptTerms        checkout only: the buyer ticked the store's Terms of Sale and Refund policy.
 * @param sandbox            checkout only: a dry run on the processor's sandbox (store staff only).
 * @param returnUrl          checkout only: where the processor sends the buyer back to (an allowed prefix).
 */
public record StoreCartRequest(List<Line> lines, String cart, String pickupId, Long expectedTotalCents,
        Boolean acceptTerms, Boolean sandbox, String returnUrl) {

    /** One cart line: a variant and how many. */
    public record Line(String variantId, Integer qty) {
    }
}
