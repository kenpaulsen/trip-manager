package org.paulsens.trip.store;

/**
 * One line of a cart as the buyer's cookie holds it: a variant and how many. Nothing else, on purpose: the
 * price, the title and whether it may be bought at all are the server's to say ({@link StoreQuotes#quote}), so
 * a cart someone edited by hand can only ask for things, never set what they cost.
 *
 * @param variantId the variant's id ({@code StoreIds.newId()} shape), unique within the organization.
 * @param qty       how many, 1 to {@link CartCodec#MAX_QTY}.
 */
public record CartLine(String variantId, int qty) {
}
