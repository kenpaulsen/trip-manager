package org.paulsens.trip.action;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The scalar shapes the budget page binds to (the {@link LodgingViews} rules): edit FORMS a dialog's inputs
 * hold in viewScope, and ROWS rendered per request. Money in a form is {@code Double} dollars; in a row it is
 * already formatted text, with a {@code *Negative} flag wherever the page colors a sign. Every save re-reads
 * the budget fresh and applies the form; nothing here is a domain object.
 *
 * <p>All mutable POJOs with a no-arg constructor (Kryo runs none), every one with a pinned
 * {@code serialVersionUID}; {@code ModelSerializationTest} round-trips each nested class.
 */
public final class BudgetViews {

    private BudgetViews() {
    }

    // ================================================================== forms (viewScope)

    /** The four typed inputs. */
    @Data
    @NoArgsConstructor
    public static final class InputsForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private int people;
        private int tripNights;
        private Double perPersonBudget;
        private Double toBill;
    }

    /**
     * The line dialog: a SHARED line (with a category, and a sub-category under a Split one) or an INDIVIDUAL one
     * (optionally per night, optionally with a category: blank reads "None").
     */
    @Data
    @NoArgsConstructor
    public static final class LineForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String kind = "SHARED";
        private String category = "GENERAL";
        /**
         * The sub-category of a SHARED line under a Split category; blank for none. The line dialog's own field:
         * the REST API reads and writes ONE value, {@code category} as {@code LEADER:AIRFARE}, so this stays off
         * the wire.
         */
        @JsonIgnore
        private String categoryPart;
        private String name;
        private Double amount;
        private boolean perNight;
        private String note;
        private String payee;
        /** True when the amount is a percentage of another line ({@code percent} of {@code percentOf}). */
        private boolean percentMode;
        private Double percent;
        private String percentOf;
        /**
         * True when the amount is typed as two parts, {@code sharedTrip} + {@code individual}; honored only for a
         * typed (not percent) SHARED line of a splittable category, and {@code amount} is then ignored.
         */
        private boolean split;
        /** The part already in the budget's other lines (the coach, the guide, the lodging). */
        private Double sharedTrip;
        /** The part bought only for this person (airfare). */
        private Double individual;
        /** Paid BEFORE the trip; stored inverted (see {@link #isOnSite}) so a revived form reads as during-trip. */
        private boolean offSite;
        /** Why the last save was refused, shown inside the dialog. */
        private String problem;

        /** The dialog's "Payments During Trip" checkbox. */
        public boolean isOnSite() {
            return !offSite;
        }

        public void setOnSite(final boolean onSite) {
            this.offSite = !onSite;
        }
    }

    /** The lodging-line dialog. The two flags hide the fields the chosen option does not need. */
    @Data
    @NoArgsConstructor
    public static final class LodgingLineForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String offerId;
        private int nights;
        private int people;
        private int rooms;
        private int singles;
        private String payee;
        private String note;
        /** Why the last save was refused, shown inside the dialog. */
        private String problem;
        private boolean needsRooms;
        private boolean needsSingles;
        /** The hotel's name, the payee a blank payee falls back to (the field's placeholder). */
        private String defaultPayee;
        /** Paid BEFORE the trip; stored inverted (see {@link #isOnSite}) so a revived form reads as during-trip. */
        private boolean offSite;

        /** The dialog's "Payments During Trip" checkbox. */
        public boolean isOnSite() {
            return !offSite;
        }

        public void setOnSite(final boolean onSite) {
            this.offSite = !onSite;
        }
    }

    // ================================================================== rows (requestScope)

    /** One of the trip's lodging options as the lodging dialog's menu offers it. */
    @Data
    @NoArgsConstructor
    public static final class OfferChoice implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String offerId;
        private String label;
        private boolean needsRooms;
        private boolean needsSingles;
        private boolean priceMissing;
        private boolean costMissing;
    }

    /** A line the percent menu offers, or a budget the clone menu offers: an id and what to call it. */
    @Data
    @NoArgsConstructor
    public static final class Choice implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String label;
    }

    /** A typed line. {@code first}/{@code last} are within its table, for the move buttons. */
    @Data
    @NoArgsConstructor
    public static final class LineRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String name;
        /** The category's label ("Transportation", "Leader : Airfare"); empty for a per-person line with none. */
        private String category;
        private String note;
        private String payee;
        private String amount;
        /** "10% of Guide" for a percent line; null for a typed amount. */
        private String percentLabel;
        /** "$850.00 individual costs" under a split line's amount; null otherwise. */
        private String individualLabel;
        /** "$1,000.00 shared trip costs" under a split line's amount; null otherwise. */
        private String sharedTripLabel;
        /** True for a line that could be entered as two parts and is not: the page hints at it. */
        private boolean unsplit;
        private boolean onSite;
        private boolean perNight;
        /** The per-person total of an INDIVIDUAL line: the amount, or "$10.00 × 10 nights = $100.00". */
        private String total;
        private boolean first;
        private boolean last;
    }

    /** One line paid before the trip, for the Other Payments table. */
    @Data
    @NoArgsConstructor
    public static final class OtherRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String name;
        private String category;
        private String payee;
        private String amount;
        /** "including shared trip costs: $1,850.00" under a split line's amount; null otherwise. */
        private String fullNote;
    }

    /** One lodging line with its live figures. */
    @Data
    @NoArgsConstructor
    public static final class LodgingRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String label;
        private String ratePlanName;
        private String quantities;
        private String priceLabel;
        private String costLabel;
        private String payee;
        private String note;
        private String revenue;
        private String hotelCost;
        private String margin;
        private boolean marginNegative;
        private boolean onSite;
        /** What one participant is charged for lodging. */
        private String perPersonPrice;
        /** What one participant costs at the hotel: the line's hotel cost over its people. */
        private String perPersonCost;
        /** The single-room add-on, or "none" under a per-room price. */
        private String singleAddOn;
        private String totalPerPersonGround;
        private String toBillReference;
        /** The typed to-bill figure is above / below this line's reference. */
        private boolean billAbove;
        private boolean billBelow;
        private boolean priceMissing;
        private boolean costMissing;
        private boolean deletedOption;
    }

    /** One payee's total, paid during the trip. */
    @Data
    @NoArgsConstructor
    public static final class PayeeRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String name;
        /** The categories of the payee's lines ("Guide, Tips"). */
        private String category;
        private int items;
        private String amount;
        /** "including shared trip costs: $1,850.00" when one of the payee's lines is split; null otherwise. */
        private String fullNote;
    }

    /** Everything the budget page renders, computed per request. */
    @Data
    @NoArgsConstructor
    public static final class BudgetPage implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        /** False until the first save: the page then shows the pre-filled defaults. */
        private boolean exists;
        private long version;
        private int people;
        private int tripNights;
        /** Every SHARED line, one table, each row naming its category. */
        private List<LineRow> sharedRows = new ArrayList<>();
        private String sharedTotal;
        private List<LineRow> individualRows = new ArrayList<>();
        private String individualExtras;
        private String estimatedPerPerson;
        private List<LodgingRow> lodgingRows = new ArrayList<>();
        private String lodgingRevenue;
        private String lodgingCost;
        private String lodgingMargin;
        private boolean marginNegative;
        private boolean marginPositive;
        private String perPersonBudget;
        /** The typed per-person budget is at least the estimated per-person cost. */
        private boolean budgetAboveEstimate;
        /** The typed basic ground budget (shared + lodging) per person. */
        private String toBill;
        /**
         * The same figure in dollars: what one participant is billed, which the line dialog's "Use" copies into
         * a split line's shared trip costs (a scholarship covering the whole trip takes on exactly that).
         */
        private Double toBillDollars;
        /** True when a shared line could be entered as two parts and is not: the page explains the chip. */
        private boolean unsplitLines;
        /**
         * The basic ground budget as shown: the typed figure alone, or "$1,000.00 to $1,300.00" when a
         * single-room add-on or per-person extras can raise what one participant pays.
         */
        private String toBillRange;
        /** (shared costs + lodging hotel cost) / people: what the basic ground budget has to cover. */
        private String estimatedGroundPerPerson;
        private String budgetLeftOver;
        private boolean leftOverNegative;
        /** Signed, as the dashboard headline shows it. */
        private String overall;
        private boolean overallNegative;
        /** "Overall surplus" or "Overall deficit", with the unsigned amount beside it. */
        private String overallLabel;
        private String overallAmount;
        private List<PayeeRow> payees = new ArrayList<>();
        /** The payees' total: the Payments During Trip. */
        private String onSiteTotal;
        private List<OtherRow> otherRows = new ArrayList<>();
        private String otherTotal;
        /** Payments During Trip plus Other Payments: the estimated cost of the whole trip. */
        private String tripTotal;
        /** (Per-person shared budget + extras) × people + lodging revenue: what the participants are asked to pay. */
        private String moneyToCollect;
        /** The roster's head count and the trip dates' nights, beside the typed inputs. */
        private int tripPeople;
        private int tripNightsFromDates;
        private boolean peopleDiffers;
        private boolean nightsDiffers;
        private boolean hasLodging;
        private List<String> warnings = new ArrayList<>();
    }
}
