package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.model.Person;

/**
 * A paid store order: ONE row in {@code store_orders} (PK orgId, SK orderId), written once when its payment is
 * recorded and never deleted (a seller keeps its sales and tax records; the table's grant has no delete). It is
 * the {@link PendingOrder} the payment carried plus who bought and who sold, as snapshots: the buyer's name and
 * email stay on the order after an account deletion, and the seller's name is the organization's as it was.
 *
 * <p>After creation only the pickup status, the refund figures and their timestamps change, each through a
 * versioned conditional put ({@link #version}). A purchase does not make the buyer a member of the organization,
 * so staff read the buyer from this row, never from the People pages.
 */
@Data
public final class StoreOrder implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** {@code {yyyyMMddHHmmss UTC}-{paymentId}}: the sort key, so a period report is one BETWEEN query. */
    private String orderId;
    /** What people read and say ({@code 1209-7K3Q}); unique enough to find an order in a day's list. */
    private String orderNumber;
    private String paymentId;
    private String orgId;
    private Person.Id buyerId;
    private String buyerName;
    private String buyerEmail;
    /** The organization's name when the order was paid: the seller, as the confirmation named it. */
    private String sellerName;
    /**
     * The seller's postal address and contact email when the order was paid ({@code StoreSettings.sellerAddress},
     * {@code StoreCatalog.sellerEmail}): what the buyer was shown before paying, kept because the settings may
     * change afterwards and a receipt must go on naming the seller it named. Null when the store had none.
     */
    private String sellerAddress;
    private String sellerEmail;
    private List<OrderLine> lines;
    private PickupSnapshot pickup;
    private long subtotalCents;
    private long taxCents;
    private long totalCents;
    /** The calculator that produced the tax figures; {@link TaxMode#NONE} for a store collecting none. */
    private TaxMode taxMode;
    private OrderAcceptance acceptance;
    private OrderStatus status;
    private LocalDateTime readyAt;
    private LocalDateTime pickedUpAt;
    /** The staff member who handed the order over. */
    private Person.Id pickedUpBy;
    /** The CUMULATIVE amount refunded, tax included; 0 for none. */
    private long refundedCents;
    /** The part of {@link #refundedCents} that was tax, reversed pro rata: what the tax report subtracts. */
    private long refundedTaxCents;
    /**
     * Each refund as it was made, oldest first: WHEN each part of {@link #refundedCents} was given back, which
     * the reports need because a refund counts in the period it was made in ({@code store/StoreReports}). Added
     * by {@link #addRefund} wherever the two cumulative figures move. Set through the setter, not the creator
     * (the {@code Payment.checkout} additive pattern), and absent from the row when empty; never null via the
     * getter. Code that REBUILDS an order through the builder drops it: change a fresh read instead.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<OrderRefund> refunds;
    /** UTC; the instant {@link #orderId} starts with. */
    private LocalDateTime createdAt;
    private long version;

    @Builder
    @JsonCreator
    public StoreOrder(
            @JsonProperty("orderId") final String orderId,
            @JsonProperty("orderNumber") final String orderNumber,
            @JsonProperty("paymentId") final String paymentId,
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("buyerId") final Person.Id buyerId,
            @JsonProperty("buyerName") final String buyerName,
            @JsonProperty("buyerEmail") final String buyerEmail,
            @JsonProperty("sellerName") final String sellerName,
            @JsonProperty("sellerAddress") final String sellerAddress,
            @JsonProperty("sellerEmail") final String sellerEmail,
            @JsonProperty("lines") final List<OrderLine> lines,
            @JsonProperty("pickup") final PickupSnapshot pickup,
            @JsonProperty("subtotalCents") final long subtotalCents,
            @JsonProperty("taxCents") final long taxCents,
            @JsonProperty("totalCents") final long totalCents,
            @JsonProperty("taxMode") final TaxMode taxMode,
            @JsonProperty("acceptance") final OrderAcceptance acceptance,
            @JsonProperty("status") final OrderStatus status,
            @JsonProperty("readyAt") final LocalDateTime readyAt,
            @JsonProperty("pickedUpAt") final LocalDateTime pickedUpAt,
            @JsonProperty("pickedUpBy") final Person.Id pickedUpBy,
            @JsonProperty("refundedCents") final long refundedCents,
            @JsonProperty("refundedTaxCents") final long refundedTaxCents,
            @JsonProperty("createdAt") final LocalDateTime createdAt,
            @JsonProperty("version") final long version) {
        this.orderId = orderId;
        this.orderNumber = orderNumber;
        this.paymentId = paymentId;
        this.orgId = orgId;
        this.buyerId = buyerId;
        this.buyerName = buyerName;
        this.buyerEmail = buyerEmail;
        this.sellerName = sellerName;
        this.sellerAddress = sellerAddress;
        this.sellerEmail = sellerEmail;
        this.lines = (lines == null) ? new ArrayList<>() : new ArrayList<>(lines);
        this.pickup = pickup;
        this.subtotalCents = subtotalCents;
        this.taxCents = taxCents;
        this.totalCents = totalCents;
        this.taxMode = (taxMode == null) ? TaxMode.NONE : taxMode;
        this.acceptance = acceptance;
        this.status = (status == null) ? OrderStatus.NEW : status;
        this.readyAt = readyAt;
        this.pickedUpAt = pickedUpAt;
        this.pickedUpBy = pickedUpBy;
        this.refundedCents = refundedCents;
        this.refundedTaxCents = refundedTaxCents;
        this.createdAt = createdAt;
        this.version = version;
    }

    public StoreOrder() {
        this(null, null, null, null, null, null, null, null, null, null, null, null, 0L, 0L, 0L, null, null, null,
                null, null, null, 0L, 0L, null, 0L);
    }

    /** The refunds made so far, oldest first; empty for none. The getter never lazy-inits, so equality holds. */
    public List<OrderRefund> getRefunds() {
        return refunds == null ? List.of() : Collections.unmodifiableList(refunds);
    }

    /** A copy, so the row never shares a caller's list; none is stored as absent, null included. */
    public void setRefunds(final List<OrderRefund> made) {
        this.refunds = (made == null || made.isEmpty()) ? null : new ArrayList<>(made);
    }

    /**
     * Records one refund's date and amounts. It does NOT move {@link #refundedCents} or
     * {@link #refundedTaxCents}: whoever changes those calls this beside them, with the same two differences
     * (new figure less old), so the entries always add up to the cumulative figures.
     *
     * @param atUtc    when the refund was made (UTC).
     * @param cents    what was given back this time, tax included; negative when a refund was reversed.
     * @param taxCents the part of it that was tax.
     */
    public void addRefund(final LocalDateTime atUtc, final long cents, final long taxCents) {
        final List<OrderRefund> made = new ArrayList<>(getRefunds());
        made.add(new OrderRefund(atUtc, cents, taxCents));
        this.refunds = made;
    }

    /** How many items the order holds: the quantities added up. */
    @JsonIgnore
    public int getItemCount() {
        return lines == null ? 0 : lines.stream().mapToInt(OrderLine::getQuantity).sum();
    }

    /** What the buyer has paid and kept paying for: the total less everything refunded. */
    @JsonIgnore
    public long getNetCents() {
        return totalCents - refundedCents;
    }

    /** Whether the order was handed over. A refund status says nothing about it, so the timestamp answers. */
    @JsonIgnore
    public boolean isPickedUp() {
        return pickedUpAt != null;
    }
}
