package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * One refund of a {@link StoreOrder}, as it was made: when, how much, and how much of that was tax. The order's
 * {@code refundedCents} and {@code refundedTaxCents} stay the cumulative figures; these entries say WHEN each
 * part was given back, which is what a sales tax return asks (a refund reduces the period it was made in, not
 * the period of the sale). The entries always add up to the cumulative figures, so a refund the processor took
 * BACK (the cumulative figure went down) is an entry with negative amounts, dated when it was taken back.
 */
@Data
public final class OrderRefund implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** UTC, like every stamp on an order. */
    private LocalDateTime at;
    /** What was given back this time, tax included; negative for a refund that was reversed. */
    private long cents;
    /** The part of {@link #cents} that was tax. */
    private long taxCents;

    @JsonCreator
    public OrderRefund(
            @JsonProperty("at") final LocalDateTime at,
            @JsonProperty("cents") final long cents,
            @JsonProperty("taxCents") final long taxCents) {
        this.at = at;
        this.cents = cents;
        this.taxCents = taxCents;
    }

    public OrderRefund() {
        this(null, 0L, 0L);
    }
}
