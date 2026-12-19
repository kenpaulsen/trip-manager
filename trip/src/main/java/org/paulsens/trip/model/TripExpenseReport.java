package org.paulsens.trip.model;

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
import org.paulsens.trip.pay.ExpenseMath;
import org.paulsens.trip.util.Util;

/**
 * A trip's expense report: what was actually spent, against the cash advanced for it. ONE row per trip in
 * {@code trip_expense_reports} (PK tripId), shared by everyone who may edit the trip's finances, its
 * currencies and lines inline and saved by one versioned conditional put ({@code ExpenseReportDAO}), the
 * budget's shape and for the budget's reason: a lost race refuses the whole report instead of merging half of
 * it. See {@code docs/expense-report.md}.
 *
 * <p>Every dollar figure is derived when the page renders ({@code pay/ExpenseMath}); the row holds only what
 * people type, the receipt ids, and the submit stamp.
 */
@Data
public final class TripExpenseReport implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private String tripId;
    private String orgId;
    /** The name on the report (the sheet's "Name"), free text; pre-filled with whoever started it. */
    private String submittedBy;
    private Person.Id submittedById;
    /** When it was submitted; null while it is a draft. */
    private LocalDateTime submittedOn;
    private String paymentInstructions;
    /** Who the report was last emailed to (the treasurer), and when; null until it is. */
    private String emailedTo;
    private LocalDateTime emailedOn;
    /** The cash-advance worksheet, in the order entered; the cash advanced is their signed sum. */
    private List<AdvanceEntry> advances;
    private List<CurrencyRate> currencies;
    private List<ExpenseLine> lines;
    /** What the treasurer paid against the report, in the order recorded. */
    private List<ExpensePayment> payments;
    /** Receipts that belong to no single line (a cash-advance slip, a statement). */
    private List<String> receiptIds;
    private Person.Id createdBy;
    private LocalDateTime created;
    private long version;

    @Builder
    @JsonCreator
    public TripExpenseReport(
            @JsonProperty("tripId") final String tripId,
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("submittedBy") final String submittedBy,
            @JsonProperty("submittedById") final Person.Id submittedById,
            @JsonProperty("submittedOn") final LocalDateTime submittedOn,
            @JsonProperty("paymentInstructions") final String paymentInstructions,
            @JsonProperty("emailedTo") final String emailedTo,
            @JsonProperty("emailedOn") final LocalDateTime emailedOn,
            @JsonProperty("advances") final List<AdvanceEntry> advances,
            @JsonProperty("currencies") final List<CurrencyRate> currencies,
            @JsonProperty("lines") final List<ExpenseLine> lines,
            @JsonProperty("payments") final List<ExpensePayment> payments,
            @JsonProperty("receiptIds") final List<String> receiptIds,
            @JsonProperty("createdBy") final Person.Id createdBy,
            @JsonProperty("created") final LocalDateTime created,
            @JsonProperty("version") final long version) {
        this.tripId = tripId;
        this.orgId = orgId;
        this.submittedBy = Util.trimToNull(submittedBy);
        this.submittedById = submittedById;
        this.submittedOn = submittedOn;
        this.paymentInstructions = Util.trimToNull(paymentInstructions);
        this.emailedTo = Util.trimToNull(emailedTo);
        this.emailedOn = emailedOn;
        this.advances = (advances == null) ? new ArrayList<>() : new ArrayList<>(advances);
        this.currencies = (currencies == null) ? new ArrayList<>() : new ArrayList<>(currencies);
        this.lines = (lines == null) ? new ArrayList<>() : new ArrayList<>(lines);
        this.payments = (payments == null) ? new ArrayList<>() : new ArrayList<>(payments);
        this.receiptIds = (receiptIds == null) ? new ArrayList<>() : new ArrayList<>(receiptIds);
        this.createdBy = createdBy;
        this.created = created;
        this.version = version;
    }

    public TripExpenseReport() {
        this(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, 0L);
    }

    /** The line with this id; null when there is none. */
    public ExpenseLine line(final String id) {
        for (final ExpenseLine line : lines) {
            if (line.getId().equals(id)) {
                return line;
            }
        }
        return null;
    }

    /** The worksheet entry with this id; null when there is none. */
    public AdvanceEntry advance(final String id) {
        for (final AdvanceEntry entry : advances) {
            if (entry.getId().equals(id)) {
                return entry;
            }
        }
        return null;
    }

    /** The worksheet entries in this currency: what a delete of the currency would orphan, with the lines. */
    public List<AdvanceEntry> advancesUsing(final String code) {
        final List<AdvanceEntry> out = new ArrayList<>();
        for (final AdvanceEntry entry : advances) {
            if (entry.getCurrency().equals(code)) {
                out.add(entry);
            }
        }
        return out;
    }

    /** The rate row for this currency code; null for USD or a code the report does not use. */
    public CurrencyRate currency(final String code) {
        for (final CurrencyRate rate : currencies) {
            if (rate.getCode() != null && rate.getCode().equals(code)) {
                return rate;
            }
        }
        return null;
    }

    /** The lines in this currency: what a delete of the currency would orphan. */
    public List<ExpenseLine> linesUsing(final String code) {
        final List<ExpenseLine> out = new ArrayList<>();
        for (final ExpenseLine line : lines) {
            if (line.getCurrency().equals(code)) {
                out.add(line);
            }
        }
        return out;
    }

    /**
     * The lines holding this receipt, in order. One receipt may be on several (a card statement with three
     * expenses circled) and at report level too, so nothing may assume a receipt has one home.
     */
    public List<ExpenseLine> linesWithReceipt(final String mediaId) {
        final List<ExpenseLine> out = new ArrayList<>();
        for (final ExpenseLine line : lines) {
            if (line.getReceiptIds().contains(mediaId)) {
                out.add(line);
            }
        }
        return out;
    }

    /** Whether this receipt is on the report, at report level or on any line. */
    public boolean holdsReceipt(final String mediaId) {
        return receiptIds.contains(mediaId) || !linesWithReceipt(mediaId).isEmpty();
    }

    /** Whether a receipt holder's {@code lineId} names the report itself: a blank one does, by the dialog's rule. */
    public static boolean isReportLevel(final String lineId) {
        return lineId == null || lineId.isBlank();
    }

    /** The ids a holder keeps: the report's own when {@link #isReportLevel}, that line's, or null when it is gone. */
    public List<String> receiptIdsOf(final String lineId) {
        if (isReportLevel(lineId)) {
            return receiptIds;
        }
        final ExpenseLine line = line(lineId);
        return (line == null) ? null : line.getReceiptIds();
    }

    /** Every receipt id the report holds, report level first, then line by line. */
    @JsonIgnore
    public List<String> allReceiptIds() {
        final List<String> out = new ArrayList<>(receiptIds);
        for (final ExpenseLine line : lines) {
            out.addAll(line.getReceiptIds());
        }
        return out;
    }

    /** The payment with this id; null when there is none. */
    public ExpensePayment payment(final String id) {
        for (final ExpensePayment payment : payments) {
            if (payment.getId().equals(id)) {
                return payment;
            }
        }
        return null;
    }

    /** The payment that settles this line; null while none does. */
    public ExpensePayment paymentFor(final String lineId) {
        for (final ExpensePayment payment : payments) {
            if (payment.getLineIds().contains(lineId)) {
                return payment;
            }
        }
        return null;
    }

    /** Whether a recorded payment settles this line. */
    public boolean isPaid(final String lineId) {
        return paymentFor(lineId) != null;
    }

    /** The lines still to be paid: out of pocket and in no payment. */
    @JsonIgnore
    public List<ExpenseLine> unpaidLines() {
        final List<ExpenseLine> out = new ArrayList<>();
        for (final ExpenseLine line : lines) {
            if (line.isOutOfPocket() && !isPaid(line.getId())) {
                out.add(line);
            }
        }
        return out;
    }

    /** Where the report stands; the rule is the money's, {@code pay/ExpenseMath.status}. */
    @JsonIgnore
    public ExpenseStatus getStatus() {
        return ExpenseMath.status(this);
    }
}
