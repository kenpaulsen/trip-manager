package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Data;

/**
 * A store order waiting on its payment: the EXACT order to write once the {@code Payment} it rides on
 * ({@code Payment.order}, {@code hasOrder()}) is recorded, the {@code PendingParty} shape. Pay-first: no
 * {@link StoreOrder} exists before then, so an abandoned checkout is just a CREATED payment, and the quote taken
 * at Pay is never recomputed at finalize (the buyer is charged what they saw).
 *
 * <p>{@link #orderId} and {@link #orderNumber} are decided at start ({@code store/StoreIds}), so finalizing is
 * "create this order if absent" from any completion door, and running it twice is harmless. The buyer and the
 * organization are the payment's own ({@code payerId}, {@code orgId}).
 */
@Data
public final class PendingOrder implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** {@code {yyyyMMddHHmmss UTC}-{paymentId}}: deterministic and time-sorted. */
    private String orderId;
    /** What people read and say ({@code 1209-7K3Q}). */
    private String orderNumber;
    private List<OrderLine> lines;
    private PickupSnapshot pickup;
    private long subtotalCents;
    private long taxCents;
    private long totalCents;
    /** The calculator that produced the tax figures; {@link TaxMode#NONE} for a store collecting none. */
    private TaxMode taxMode;
    private OrderAcceptance acceptance;
    /** UTC; the instant {@link #orderId} starts with. */
    private LocalDateTime createdAt;
    /** When the order row was written (UTC); null until then. */
    private LocalDateTime finalizedAt;

    @Builder
    @JsonCreator
    public PendingOrder(
            @JsonProperty("orderId") final String orderId,
            @JsonProperty("orderNumber") final String orderNumber,
            @JsonProperty("lines") final List<OrderLine> lines,
            @JsonProperty("pickup") final PickupSnapshot pickup,
            @JsonProperty("subtotalCents") final long subtotalCents,
            @JsonProperty("taxCents") final long taxCents,
            @JsonProperty("totalCents") final long totalCents,
            @JsonProperty("taxMode") final TaxMode taxMode,
            @JsonProperty("acceptance") final OrderAcceptance acceptance,
            @JsonProperty("createdAt") final LocalDateTime createdAt,
            @JsonProperty("finalizedAt") final LocalDateTime finalizedAt) {
        this.orderId = orderId;
        this.orderNumber = orderNumber;
        this.lines = (lines == null) ? new ArrayList<>() : new ArrayList<>(lines);
        this.pickup = pickup;
        this.subtotalCents = subtotalCents;
        this.taxCents = taxCents;
        this.totalCents = totalCents;
        this.taxMode = (taxMode == null) ? TaxMode.NONE : taxMode;
        this.acceptance = acceptance;
        this.createdAt = createdAt;
        this.finalizedAt = finalizedAt;
    }

    public PendingOrder() {
        this(null, null, null, null, 0L, 0L, 0L, null, null, null, null);
    }

    /** How many items the order holds: the quantities added up. */
    @JsonIgnore
    public int getItemCount() {
        return lines == null ? 0 : lines.stream().mapToInt(OrderLine::getQuantity).sum();
    }
}
