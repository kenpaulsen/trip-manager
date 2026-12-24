package org.paulsens.trip.action;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The scalar shapes the expense report page binds to, by the {@link BudgetViews} rules: edit FORMS a dialog's
 * inputs hold in viewScope, and ROWS rendered per request. Money in a form is {@code Double} (dollars, or the
 * line's own currency); in a row it is already formatted text, with a {@code *Negative} flag wherever the page
 * colors a sign. Every save re-reads the report fresh and applies the form; nothing here is a domain object.
 *
 * <p>All mutable POJOs with a no-arg constructor (Kryo runs none), every one with a pinned
 * {@code serialVersionUID}; {@code ModelSerializationTest} round-trips each nested class.
 */
public final class ExpenseViews {
    /** The currency menu's "Add a currency..." entry: the line dialog then asks for the code and the rate. */
    public static final String NEW_CURRENCY = "__new";

    private ExpenseViews() {
    }

    // ================================================================== forms (viewScope)

    /** The report's own fields: who it is from and how to pay it (the cash advanced is the worksheet). */
    @Data
    @NoArgsConstructor
    public static final class HeaderForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String submittedBy;
        private String paymentInstructions;
        /** Why the last save was refused. */
        private String problem;
    }

    /** The currency dialog: a code and its rate, foreign units per ONE dollar ("1 USD = 0.83 EUR"). */
    @Data
    @NoArgsConstructor
    public static final class CurrencyForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String code;
        private Double rate;
        private String note;
        /** True when editing a currency the report already has: the code is then fixed. */
        private boolean existing;
        /** Why the rate cannot change (submitted, or a paid expense uses it); null while it can. */
        private String rateLocked;
        /** Why the last save was refused, shown inside the dialog. */
        private String problem;
    }

    /**
     * The expense dialog. {@code currency} is a code, or {@link #NEW_CURRENCY} with {@code newCode} and
     * {@code newRate} filled in, in which case the save adds that currency and the line in one put.
     */
    @Data
    @NoArgsConstructor
    public static final class ExpenseForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private LocalDate date;
        private String category = "GENERAL";
        /**
         * The sub-category under a Split category; blank for none. The expense dialog's own field: the REST API
         * reads and writes ONE value, {@code category} as {@code LEADER:AIRFARE}, so this stays off the wire.
         */
        @JsonIgnore
        private String categoryPart;
        private String description;
        private String currency = "USD";
        private Double amount;
        private String budgetLineId;
        private String note;
        private String newCode;
        private Double newRate;
        /** An {@code ExpensePaidStatus} name: Not paid, or settled outside the report. */
        private String paidStatus = "NOT_PAID";
        /** Why the last save was refused, shown inside the dialog. */
        private String problem;

        /** Whether the dialog shows the new-currency fields. */
        public boolean isAddingCurrency() {
            return NEW_CURRENCY.equals(currency);
        }
    }

    /**
     * The payment dialog: the lines it settles (ticked from the unpaid ones), the amount (signed, prefilled
     * from the ticked lines), how and when it was paid, and a note saying why the amount differs from the lines.
     */
    @Data
    @NoArgsConstructor
    public static final class PaymentForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private LocalDate date;
        private Double amount;
        private String method;
        private String note;
        private List<String> lineIds = new ArrayList<>();
        /** Why the last save was refused, shown inside the dialog. */
        private String problem;
    }

    /**
     * The cash-advance worksheet dialog, one entry of one {@code AdvanceType}: the type's "who" answer
     * ({@code party}, or the people picked for a participant entry), the amount as a positive magnitude in
     * {@code currency} (the type carries the sign; {@code NEW_CURRENCY} adds one as the expense dialog does),
     * an optional date and a note. {@code recordTransaction} asks for a Payment transaction for the ONE person
     * picked; {@code transactionLine} reads back the one already recorded.
     */
    @Data
    @NoArgsConstructor
    public static final class AdvanceForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        /** An {@code AdvanceType} name. */
        private String type = "CASH";
        private LocalDate date;
        private String currency = "USD";
        private Double amount;
        private String party;
        private List<String> personIds = new ArrayList<>();
        private boolean recordTransaction;
        private String note;
        private String newCode;
        private Double newRate;
        /** "A payment of $100.00 was recorded for Ken Paulsen on Oct 30, 2026."; null until one is. */
        private String transactionLine;
        /** The id of that transaction; null until one is. */
        private String transactionId;
        /** Why the last save was refused, shown inside the dialog. */
        private String problem;

        /** Whether the dialog shows the new-currency fields. */
        public boolean isAddingCurrency() {
            return NEW_CURRENCY.equals(currency);
        }

        /** Exactly one participant picked: the only case the report records a transaction for. */
        public boolean isOnePerson() {
            return personIds != null && personIds.size() == 1;
        }
    }

    // ================================================================== rows (requestScope)

    /** One line of the cash-advance worksheet, numbered as the page prints it. */
    @Data
    @NoArgsConstructor
    public static final class AdvanceRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private int number;
        private String typeLabel;
        /** "Sep 20, 2026", or blank for an entry without a date. */
        private String dateText;
        /** Who gave it, where it came from, who it went to, or the participants' names. */
        private String party;
        /** "500.00 EUR", or "$1,000.00" for a dollar entry. */
        private String amount;
        /** Signed: "-$300.00" for money returned. */
        private String usd;
        private boolean negative;
        private boolean rateMissing;
        private String note;
        /** The Payment transaction this entry recorded; null when none. */
        private String transactionLine;
    }

    /** One currency the report uses: its rate both ways, how many lines use it, and their totals. */
    @Data
    @NoArgsConstructor
    public static final class CurrencyRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String code;
        /** "1 USD = 0.83 EUR". */
        private String rateText;
        /** "1 EUR = $1.2048". */
        private String inverseText;
        private String note;
        private int lines;
        /** "340.00 EUR". */
        private String foreignTotal;
        private String usdTotal;
        private boolean rateMissing;
    }

    /**
     * One row of the budget-versus-actual table: a budget line (shared, per person, or lodging) with what it
     * planned, what the matched expenses spent and what remains; or the "Not in budget" row ({@code notInBudget},
     * spent only).
     */
    @Data
    @NoArgsConstructor
    public static final class BudgetRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        /** "Shared", "Per person" or "Lodging". */
        private String section;
        private String label;
        private String category;
        private String budget;
        private String spent;
        private String remaining;
        private boolean remainingNegative;
        private boolean notInBudget;
        /** "plus $1,000.00 in shared trip costs" under a split budget line's name; null otherwise. */
        private String note;
        /** True for a budget line that could be entered as two parts and is not: it counts in full. */
        private boolean unsplit;
    }

    /** One expense. {@code first}/{@code last} drive the move buttons; the paid fields drive its chip. */
    @Data
    @NoArgsConstructor
    public static final class ExpenseRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        /** "Sep 20, 2026", or "Various" for a line without a date. */
        private String dateText;
        /** "Transportation", or "Leader : Airfare" for an expense that names a sub-category. */
        private String category;
        /** The category's accounting code, shown under it; null when it has none. */
        private String categoryCode;
        private String description;
        /** "23.00 EUR", or "$255.83" for a dollar line. */
        private String amountText;
        private String usd;
        private boolean foreign;
        private boolean rateMissing;
        /** The matched budget line's name; null when unmatched. */
        private String budgetLabel;
        private int receiptCount;
        private String note;
        /** "org", "reimbursed" or "paid" for the chip's style; "not_paid" when there is no chip. */
        private String paidKey;
        /** "Paid separately", or the settling payment's {@code ref} ("P1"); null for a claimed expense in none. */
        private String paidChip;
        /** The payment that settles it; null while none does. */
        private String paymentId;
        private boolean first;
        private boolean last;
    }

    /** One recorded payment. */
    @Data
    @NoArgsConstructor
    public static final class PaymentRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        /** "P1", "P2": its place in the payments table, which an expense's chip points at. */
        private String ref;
        private String dateText;
        /** Signed: "-$500.00" is the submitter paying the organization back. */
        private String amount;
        private boolean negative;
        private String method;
        private String note;
        /** "Taxi, Stamps", or "No specific expenses". */
        private String lines;
        private int lineCount;
        /** "Recorded by Ken Paulsen on Oct 7, 2026". */
        private String recordedLine;
    }

    /**
     * One line of the totals: the trip cost worked down to the balance. The page, the PDF and the treasurer's
     * mail all print these rows, so the three cannot tell different stories.
     */
    @Data
    @NoArgsConstructor
    public static final class TotalRow implements Serializable {
        /** The {@link #getStyle style} of the starting figure. */
        public static final String STYLE_HEAD = "head";
        /** The {@link #getStyle style} of a row taken off the figure above it. */
        public static final String STYLE_LESS = "less";
        /** The {@link #getStyle style} of a subtotal. */
        public static final String STYLE_SUB = "sub";
        /** The {@link #getStyle style} of the balance row, which the PDF and the mail print apart from the rest. */
        public static final String STYLE_FINAL = "final";
        /** The {@link #getTone tone} of a balance owed to the submitter. */
        public static final String TONE_NEG = "neg";
        /** The {@link #getTone tone} of any other balance. */
        public static final String TONE_POS = "pos";
        @Serial
        private static final long serialVersionUID = 1L;
        /** "Total", "PaidSeparately", "Claimed", "Advance", "Payments" or "Balance": the page's element id. */
        private String key;
        /** One of the {@code STYLE_} names; the page's style class is built from it. */
        private String style;
        /** The bar part this row is the legend of (a {@link BarPart} key); null when it has none. */
        private String swatch;
        private String label;
        /** A smaller line under the label; null when there is nothing to add. */
        private String hint;
        /** Formatted, with its operator: "$33,627.35", "\u2212 $3,738.12", "+ $3,000.00". */
        private String amount;
        /** {@link #TONE_NEG} or {@link #TONE_POS} on the balance row; null elsewhere. */
        private String tone;
    }

    /** One part of the totals bar; the parts' cents are their relative widths. */
    @Data
    @NoArgsConstructor
    public static final class BarPart implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        /**
         * The part keys, which are also the legend swatches of the totals' rows: named once here because the rows
         * and the bar are built apart, and a key spelled differently on one side draws a part with no legend. The
         * page's style classes are built from the same words.
         */
        public static final String SEPARATELY = "sep";
        public static final String ADVANCE = "adv";
        public static final String PAYMENTS = "pay";
        public static final String DUE = "due";
        /** Money out beyond the trip cost; the other four ARE the trip cost, in that order. */
        public static final String BACK = "back";
        /** One of the keys above. */
        private String key;
        private long cents;
    }

    /** One receipt: what to call it and the two app URLs that serve it (never the media CDN). */
    @Data
    @NoArgsConstructor
    public static final class ReceiptRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String mediaId;
        private String title;
        private String url;
        /** A small image to show; null for a PDF, which the page shows as a chip. */
        private String thumbUrl;
        private boolean pdf;
        private String size;
        /** In how many OTHER places the report holds this receipt (0 = only where it is listed). */
        private int otherCount;
        /** Those places by name, "Report receipts, Guide": where a receipt offered for attaching already is. */
        private String usedBy;
        /** Listed under an expense a payment settles: it may not be taken off it, so the page offers no Delete. */
        private boolean locked;
        /** Another expense that a payment settles holds it too: "Delete everywhere" is not offered. */
        private boolean lockedElsewhere;
    }

    /** Everything the page renders. */
    @Data
    @NoArgsConstructor
    public static final class ExpensePage implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private boolean exists;
        private long version;
        private String status;
        /** "draft", "submitted", "partly_paid" or "paid", for the chip's style. */
        private String statusKey;
        private String tripTitle;
        private String tripDates;
        private String orgName;
        private String submittedBy;
        /** "Submitted by Ken Paulsen on Oct 7, 2026"; null while a draft. */
        private String submittedLine;
        private boolean submitted;
        /** The cash advanced: the worksheet's signed total. */
        private String cashAdvance;
        private boolean advanceNegative;
        private List<AdvanceRow> advanceRows = new ArrayList<>();
        private int advanceCount;
        private String paymentInstructions;
        private List<CurrencyRow> currencyRows = new ArrayList<>();
        private boolean hasBudget;
        private List<BudgetRow> budgetRows = new ArrayList<>();
        private String budgetTotal;
        private String spentTotal;
        private String remainingTotal;
        private boolean remainingNegative;
        private List<ExpenseRow> lineRows = new ArrayList<>();
        private List<ReceiptRow> reportReceipts = new ArrayList<>();
        /** The trip cost: everything spent. */
        private String total;
        /** What was paid outside the report (by the organization directly, or already reimbursed). */
        private String paidSeparately;
        /** What is claimed on the report: the trip cost less {@link #paidSeparately}. */
        private String claimed;
        private List<PaymentRow> paymentRows = new ArrayList<>();
        /** The payments added up, signed. */
        private String paymentsTotal;
        /** "Due to CFPW", "Still due to Ken Paulsen", "Overpaid. Due back to CFPW", or "Settled". */
        private String balanceLabel;
        /** What is due, unsigned: "$0.00" once settled. */
        private String balance;
        /** Whether the balance is owed to the submitter (the page draws it red) rather than the organization. */
        private boolean balanceToSubmitter;
        /** Nothing is due either way on a submitted or paid report; the status chip reads the same answer. */
        private boolean settled;
        /** "No payments outstanding" once settled, so "$0.00 Settled" is not read as nothing paid; else null. */
        private String balanceHint;
        /** How the balance got there, one sentence: "1 payment recorded, $5,000.00 so far."; null for none. */
        private String balanceNote;
        /** The trip cost worked down to the balance, top to bottom. */
        private List<TotalRow> totalRows = new ArrayList<>();
        /** How the trip cost was covered; empty when there is nothing to draw. */
        private List<BarPart> barParts = new ArrayList<>();
        /** Whether this caller may record payments (site admin or the trip's finance admins). */
        private boolean canRecordPayments;
        /** How many expenses are still to be paid: out of pocket and in no payment. */
        private int unpaidCount;
        private int linesWithoutReceipt;
        /** The organization's treasurer address the report can be emailed to; null when none is set. */
        private String treasurerEmail;
        /** "Emailed to treasurer@example.com on Oct 7, 2026"; null until it has been. */
        private String emailedLine;
        private List<String> warnings = new ArrayList<>();
    }
}
