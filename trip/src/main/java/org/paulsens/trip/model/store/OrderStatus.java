package org.paulsens.trip.model.store;

import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.EnumLabels;

/**
 * Where a paid {@link StoreOrder} stands. An order exists only once its payment is recorded, so there is no
 * "unpaid" status: NEW is paid and waiting. The two refund statuses follow the refunded amount
 * ({@link StoreOrder#getRefundedCents()}), whatever the pickup status was.
 */
public enum OrderStatus {
    NEW,
    READY_FOR_PICKUP,
    PICKED_UP,
    CANCELLED,
    PARTIALLY_REFUNDED,
    REFUNDED;

    /**
     * The status in the reader's language: {@code labels.enum.OrderStatus.{CONSTANT}} through {@link EnumLabels},
     * like every enum's label, with one exception written out as its own whole key: {@link #CANCELLED} reads
     * {@code labels.enum.OrderStatus.CANCELED}. The constant keeps the spelling {@code Payment.Status} stores and
     * the pages compare with; a bundle KEY is US English like the values, and the pages repo's bundle policy
     * refuses a new key spelled the other way.
     */
    public String getLabel() {
        return (this == CANCELLED)
                ? Text.forLocale(RequestContext.currentLocale(), "labels.enum.OrderStatus.CANCELED")
                : EnumLabels.of(this);
    }
}
