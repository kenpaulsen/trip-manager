package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.util.Util;

/**
 * The names of the organization's own bookkeeping accounts, as its QuickBooks chart of accounts spells them.
 * The journal-entry export ({@code docs/store.md}, "Reports") writes these names, and QuickBooks matches an
 * imported line to an account BY NAME, so they are the organization's to edit; a blank reads as the default.
 */
@Data
public final class StoreAccounts implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    public static final String DEFAULT_CLEARING = "Payment Processor Clearing";
    public static final String DEFAULT_SALES = "Merchandise Sales";
    public static final String DEFAULT_SALES_TAX_PAYABLE = "Sales Tax Payable";
    public static final String DEFAULT_REFUNDS = "Sales Refunds";

    /** Debited for what the processor collected (and credited for what it gave back). */
    private String clearing;
    /** Credited for the goods sold: ONE line per day (the category detail is the order-lines export). */
    private String sales;
    /** Credited for the tax collected, by jurisdiction. */
    private String salesTaxPayable;
    /** Debited for refunded sales. */
    private String refunds;

    @Builder
    @JsonCreator
    public StoreAccounts(
            @JsonProperty("clearing") final String clearing,
            @JsonProperty("sales") final String sales,
            @JsonProperty("salesTaxPayable") final String salesTaxPayable,
            @JsonProperty("refunds") final String refunds) {
        this.clearing = orDefault(clearing, DEFAULT_CLEARING);
        this.sales = orDefault(sales, DEFAULT_SALES);
        this.salesTaxPayable = orDefault(salesTaxPayable, DEFAULT_SALES_TAX_PAYABLE);
        this.refunds = orDefault(refunds, DEFAULT_REFUNDS);
    }

    public StoreAccounts() {
        this(null, null, null, null);
    }

    private static String orDefault(final String value, final String fallback) {
        final String clean = Util.trimToNull(value);
        return (clean == null) ? fallback : clean;
    }
}
