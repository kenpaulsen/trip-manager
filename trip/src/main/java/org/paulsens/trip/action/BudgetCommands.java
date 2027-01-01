package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.BudgetViews.BudgetPage;
import org.paulsens.trip.action.BudgetViews.Choice;
import org.paulsens.trip.action.BudgetViews.InputsForm;
import org.paulsens.trip.action.BudgetViews.LineForm;
import org.paulsens.trip.action.BudgetViews.LineRow;
import org.paulsens.trip.action.BudgetViews.LodgingLineForm;
import org.paulsens.trip.action.BudgetViews.LodgingRow;
import org.paulsens.trip.action.BudgetViews.OfferChoice;
import org.paulsens.trip.action.BudgetViews.OtherRow;
import org.paulsens.trip.action.BudgetViews.PayeeRow;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Accommodation;
import org.paulsens.trip.model.BudgetLine;
import org.paulsens.trip.model.BudgetLineKind;
import org.paulsens.trip.model.BudgetLodgingLine;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.RatePlan;
import org.paulsens.trip.model.ReservationOffer;
import org.paulsens.trip.model.SpendCategories;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripBudget;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.pay.BudgetMath;
import org.paulsens.trip.pay.BudgetMath.LodgingFigures;
import org.paulsens.trip.pay.BudgetMath.OtherItem;
import org.paulsens.trip.pay.BudgetMath.PayeeTotal;
import org.paulsens.trip.pay.LodgingPricing;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.MoneyForms.bps;
import static org.paulsens.trip.action.MoneyForms.cents;
import static org.paulsens.trip.action.MoneyForms.choice;
import static org.paulsens.trip.action.MoneyForms.dollars;
import static org.paulsens.trip.action.MoneyForms.dollarsProblem;
import static org.paulsens.trip.action.MoneyForms.money;
import static org.paulsens.trip.action.MoneyForms.parse;
import static org.paulsens.trip.action.MoneyForms.putAt;
import static org.paulsens.trip.action.MoneyForms.tooLong;
import static org.paulsens.trip.action.PageFeedback.info;
import static org.paulsens.trip.action.PageFeedback.refuse;
import static org.paulsens.trip.action.PageFeedback.refuseInto;

/**
 * A trip's planning budget, exposed to pages as {@code #{budget}} ({@code docs/budget.md}): the four typed
 * inputs, SHARED and INDIVIDUAL lines, and lodging lines that read one of the trip's lodging options LIVE.
 * The arithmetic is {@link BudgetMath}'s; this bean gates, validates, applies forms to a fresh read of the one
 * {@link TripBudget} row, saves it with one versioned put, audits, and renders {@link BudgetViews} rows.
 *
 * <p>Gates: edit = site admin, {@code tripMgr@trip} or {@code tripFinAdmin@trip}; view = an editor,
 * {@code tripFinView@trip} or {@code viewFinances} in the trip's organization. Offers are read straight from the
 * DAO rather than through {@link LodgingCommands}, whose gates are the lodging tab's, not the budget's.
 */
@Slf4j
@Named("budget")
@ApplicationScoped
public class BudgetCommands {
    static final int MAX_LINES = 200;
    static final int MAX_LODGING_LINES = 50;
    static final int MAX_PEOPLE = 10_000;
    static final int MAX_NIGHTS = 365;
    static final int MAX_NAME = 120;
    static final int MAX_NOTE = 500;
    static final int MAX_PAYEE = 80;
    // These two are the English the unit tests pin; the page reads the bundle's keys
    // (feedback.budgetCommands.deletedOption and .noBudget), whose English is the same.
    static final String DELETED_OPTION = "(deleted option)";
    static final String NO_BUDGET = "No budget yet";
    private static final String SEP = " · ";

    private final Supplier<Caller> callerSource;
    private final Supplier<TripCommands> tripSource;
    private final Supplier<AuditCommands> auditSource;
    private final TripFinanceGate gate;

    public BudgetCommands() {
        this(Caller::current);
    }

    /** Test seam (the LodgingCommands pattern): {@code Caller.current()} needs a FacesContext tests lack. */
    public BudgetCommands(final Supplier<Caller> callerSource) {
        this(callerSource, () -> new TripCommands(() -> new OrgCommands(callerSource)), AuditCommands::new);
    }

    BudgetCommands(final Supplier<Caller> callerSource, final Supplier<TripCommands> tripSource,
            final Supplier<AuditCommands> auditSource) {
        this.callerSource = callerSource;
        this.tripSource = tripSource;
        this.auditSource = auditSource;
        this.gate = new TripFinanceGate(callerSource, tripSource);
    }

    // ================================================================== gates

    /** May edit the budget: site admin, the trip's managers or its finance admins ({@link TripFinanceGate}). */
    public boolean canEditBudget(final String tripId) {
        return gate.canEdit(tripId);
    }

    /** May read the budget: an editor, the trip's finance viewers, or a finance viewer of its organization. */
    public boolean canViewBudget(final String tripId) {
        return gate.canView(tripId);
    }

    private Trip knownTrip(final String tripId) {
        return gate.knownTrip(tripId);
    }

    // ================================================================== reads

    /** The roster's head count: the people on the trip. */
    public int tripPeople(final String tripId) {
        final Trip trip = knownTrip(tripId);
        return (trip == null) ? 0 : trip.getPeople().size();
    }

    /** The nights between the trip's start and end dates. */
    public int tripNights(final String tripId) {
        final Trip trip = knownTrip(tripId);
        return (trip == null) ? 0 : nightsOf(trip);
    }

    private static int nightsOf(final Trip trip) {
        if (trip.getStartDate() == null || trip.getEndDate() == null) {
            return 0;
        }
        return Math.min(MAX_NIGHTS, LodgingPricing.nights(trip.getStartDate(), trip.getEndDate()));
    }

    /** The stored budget, else the pre-filled defaults (roster head count, trip-date nights) at version 0. */
    private TripBudget budgetOrDefault(final Trip trip, final Cached cached) {
        final TripBudget stored = DAO.getInstance().getTripBudget(trip.getId(), cached).orElse(null);
        if (stored != null) {
            return stored;
        }
        return TripBudget.builder().tripId(trip.getId()).orgId(trip.getOrgId()).people(trip.getPeople().size())
                .tripNights(nightsOf(trip)).build();
    }

    /** Everything the page renders; an empty page for a caller who may not view the budget. */
    public BudgetPage budgetPage(final String tripId) {
        final BudgetPage page = new BudgetPage();
        if (!canViewBudget(tripId)) {
            return page;
        }
        final Trip trip = knownTrip(tripId);
        final TripBudget budget = budgetOrDefault(trip, Cached.YES);
        final Map<String, ReservationOffer> offers = offersById(tripId);
        page.setExists(budget.getVersion() > 0L);
        page.setVersion(budget.getVersion());
        page.setPeople(budget.getPeople());
        page.setTripNights(budget.getTripNights());
        page.setTripPeople(trip.getPeople().size());
        page.setTripNightsFromDates(nightsOf(trip));
        page.setPeopleDiffers(page.getTripPeople() != budget.getPeople());
        page.setNightsDiffers(page.getTripNightsFromDates() != budget.getTripNights());
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        page.setSharedRows(rowsOf(budget, categories, budget.sharedLines(), trip.getKind()));
        page.setUnsplitLines(page.getSharedRows().stream().anyMatch(LineRow::isUnsplit));
        page.setSharedTotal(money(BudgetMath.sharedTotal(budget)));
        page.setIndividualRows(rowsOf(budget, categories, budget.individualLines(), trip.getKind()));
        page.setIndividualExtras(money(BudgetMath.individualExtras(budget)));
        final long estimate = BudgetMath.estimatedPerPerson(budget);
        page.setEstimatedPerPerson(money(estimate));
        page.setPerPersonBudget(money(budget.getPerPersonBudgetCents()));
        page.setBudgetAboveEstimate(budget.getPerPersonBudgetCents() >= estimate);
        page.setToBill(money(budget.getToBillCents()));
        page.setToBillDollars(dollars(budget.getToBillCents()));
        fillLodging(page, budget, offers, trip.getKind());
        final long leftOver = BudgetMath.budgetLeftOver(budget);
        page.setBudgetLeftOver(money(leftOver));
        page.setLeftOverNegative(leftOver < 0);
        final Function<BudgetLodgingLine, LodgingFigures> figures =
                line -> BudgetMath.lodging(line, offers.get(line.getOfferId()));
        final Function<BudgetLodgingLine, String> hotel = line -> hotelName(offers.get(line.getOfferId()));
        fillToBill(page, budget, figures);
        final List<PayeeTotal> payees = BudgetMath.payeeTotals(budget, categories, figures, hotel);
        for (final PayeeTotal payee : payees) {
            page.getPayees().add(payeeRow(payee, trip.getKind()));
        }
        final List<OtherItem> others = BudgetMath.otherItems(budget, categories, figures,
                line -> lodgingLabel(line, offers.get(line.getOfferId())), hotel);
        for (final OtherItem item : others) {
            page.getOtherRows().add(otherRow(item, trip.getKind()));
        }
        long revenue = 0L;
        for (final BudgetLodgingLine line : budget.getLodging()) {
            revenue += figures.apply(line).revenue();
        }
        page.setMoneyToCollect(money(BudgetMath.moneyToCollect(budget, revenue)));
        final long onSite = BudgetMath.grandTotal(payees);
        final long other = BudgetMath.otherTotal(others);
        page.setOnSiteTotal(money(onSite));
        page.setOtherTotal(money(other));
        page.setTripTotal(money(onSite + other));
        return page;
    }

    /**
     * The basic ground budget card: the typed figure, as a range up to + the largest single-room add-on +
     * the per-person extras when either can raise what one participant pays, and below it what the budget has
     * to cover per person ((shared costs + lodging hotel cost) / people).
     */
    private static void fillToBill(final BudgetPage page, final TripBudget budget,
            final Function<BudgetLodgingLine, LodgingFigures> figures) {
        final long floor = budget.getToBillCents();
        final long ceiling = floor + BudgetMath.maxSingleAddOn(budget, figures) + BudgetMath.individualExtras(budget);
        page.setToBillRange((ceiling > floor) ? money(floor) + " to " + money(ceiling) : money(floor));
        long lodgingCost = 0L;
        for (final BudgetLodgingLine line : budget.getLodging()) {
            lodgingCost += figures.apply(line).hotelCost();
        }
        page.setEstimatedGroundPerPerson(money(BudgetMath.estimatedGroundPerPerson(budget, lodgingCost)));
    }

    private static PayeeRow payeeRow(final PayeeTotal payee, final TripKind kind) {
        final PayeeRow row = new PayeeRow();
        row.setName(payee.name());
        row.setCategory(payee.categories());
        row.setItems(payee.items());
        row.setAmount(money(payee.cents()));
        row.setFullNote(fullNote(payee.cents(), payee.fullCents(), kind));
        return row;
    }

    private static OtherRow otherRow(final OtherItem item, final TripKind kind) {
        final OtherRow row = new OtherRow();
        row.setName(item.name());
        row.setCategory(item.category());
        row.setPayee(item.payee());
        row.setAmount(money(item.cents()));
        row.setFullNote(fullNote(item.cents(), item.fullCents(), kind));
        return row;
    }

    /** "including shared trip costs: $1,850.00" for an amount a split line made smaller; null otherwise. */
    private static String fullNote(final long cents, final long fullCents, final TripKind kind) {
        return (fullCents == cents) ? null
                : Text.forKind(kind, "feedback.budgetCommands.includingSharedTripCosts", money(fullCents));
    }

    private void fillLodging(final BudgetPage page, final TripBudget budget,
            final Map<String, ReservationOffer> offers, final TripKind kind) {
        long revenue = 0L;
        long cost = 0L;
        for (final BudgetLodgingLine line : budget.getLodging()) {
            final ReservationOffer offer = offers.get(line.getOfferId());
            final LodgingFigures figures = BudgetMath.lodging(line, offer);
            revenue += figures.revenue();
            cost += figures.hotelCost();
            final LodgingRow row = lodgingRow(budget, line, offer, figures);
            page.getLodgingRows().add(row);
            if (row.isDeletedOption()) {
                page.getWarnings().add(
                        Text.forKind(kind, "feedback.budgetCommands.warnOptionGone", row.getLabel()));
            } else {
                if (row.isPriceMissing()) {
                    page.getWarnings().add(Text.get("feedback.budgetCommands.warnNoPrice", row.getLabel()));
                }
                if (row.isCostMissing()) {
                    page.getWarnings().add(Text.get("feedback.budgetCommands.warnNoCost", row.getLabel()));
                }
            }
        }
        page.setHasLodging(budget.hasLodging());
        if (!budget.hasLodging()) {
            page.getWarnings().add(0, Text.get("feedback.budgetCommands.warnNoLodging"));
        }
        page.setLodgingRevenue(money(revenue));
        page.setLodgingCost(money(cost));
        page.setLodgingMargin(money(revenue - cost));
        page.setMarginNegative(revenue - cost < 0);
        page.setMarginPositive(revenue - cost > 0);
        final long overall = BudgetMath.overall(budget, revenue - cost);
        page.setOverall(money(overall));
        page.setOverallNegative(overall < 0);
        page.setOverallLabel((overall < 0) ? Text.get("feedback.budgetCommands.overallDeficit")
                : Text.get("feedback.budgetCommands.overallSurplus"));
        page.setOverallAmount(money(Math.abs(overall)));
    }

    private LodgingRow lodgingRow(final TripBudget budget, final BudgetLodgingLine line,
            final ReservationOffer offer, final LodgingFigures figures) {
        final LodgingRow row = new LodgingRow();
        row.setId(line.getId());
        row.setDeletedOption(offer == null);
        row.setLabel(lodgingLabel(line, offer));
        row.setRatePlanName((offer == null) ? null : ratePlanName(offer));
        row.setOnSite(line.isOnSite());
        row.setQuantities(quantities(line, offer));
        row.setPriceLabel((offer == null) ? "" : OfferSchedules.pricingLabel(offer));
        row.setCostLabel((offer == null) ? "" : OfferSchedules.costLabel(offer));
        row.setPayee((line.getPayee() != null) ? line.getPayee() : hotelName(offer));
        row.setNote(line.getNote());
        row.setRevenue(money(figures.revenue()));
        row.setHotelCost(money(figures.hotelCost()));
        row.setMargin(money(figures.margin()));
        row.setMarginNegative(figures.margin() < 0);
        row.setPerPersonPrice(money(figures.perPersonPrice()));
        row.setPerPersonCost(money(figures.perPersonCost()));
        row.setSingleAddOn(figures.singleAddOnApplies() ? money(figures.singleAddOn())
                : Text.get("feedback.budgetCommands.singleAddOnNone"));
        row.setTotalPerPersonGround(money(BudgetMath.totalPerPersonGround(budget, figures)));
        final long reference = BudgetMath.toBillReference(budget, figures);
        row.setToBillReference(money(reference));
        row.setBillAbove(budget.getToBillCents() > reference);
        row.setBillBelow(budget.getToBillCents() < reference);
        row.setPriceMissing(offer != null && figures.priceMissing());
        row.setCostMissing(offer != null && figures.costMissing());
        return row;
    }

    /** What a lodging line is called in a list: the live option's name, else its captured label, flagged. */
    static String lodgingLabel(final BudgetLodgingLine line, final ReservationOffer offer) {
        return lodgingLabel(line, offer, RequestContext.currentLocale());
    }

    /** {@link #lodgingLabel(BudgetLodgingLine, ReservationOffer)} in an explicit language (a mailed report). */
    static String lodgingLabel(final BudgetLodgingLine line, final ReservationOffer offer, final Locale locale) {
        return (offer == null) ? deletedLabel(line, locale) : offerName(offer);
    }

    private static String deletedLabel(final BudgetLodgingLine line, final Locale locale) {
        return (line.getLabel() == null) ? Text.forLocale(locale, "feedback.budgetCommands.deletedOption")
                : Text.forLocale(locale, "feedback.budgetCommands.labelDeletedOption", line.getLabel());
    }

    /** "10 nights × 46 people, 28 rooms, 10 single": rooms and singles only when they count. */
    static String quantities(final BudgetLodgingLine line, final ReservationOffer offer) {
        final StringBuilder sb = new StringBuilder();
        sb.append(line.getNights()).append(line.getNights() == 1 ? " night × " : " nights × ")
                .append(line.getPeople()).append(line.getPeople() == 1 ? " person" : " people");
        if (line.getRooms() > 0 || BudgetMath.needsRooms(offer)) {
            sb.append(", ").append(line.getRooms()).append(line.getRooms() == 1 ? " room" : " rooms");
        }
        if (line.getSingles() > 0 || BudgetMath.needsSingles(offer)) {
            sb.append(", ").append(line.getSingles()).append(" single");
        }
        return sb.toString();
    }

    private static List<LineRow> rowsOf(final TripBudget budget, final SpendCategories categories,
            final List<BudgetLine> lines, final TripKind kind) {
        final int tripNights = budget.getTripNights();
        final List<LineRow> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            final BudgetLine line = lines.get(i);
            final LineRow row = new LineRow();
            row.setId(line.getId());
            row.setName(line.getName());
            row.setCategory(categoryLabel(line, categories));
            row.setNote(line.getNote());
            row.setPayee(line.getPayee());
            row.setAmount(money(line.getAmountCents()));
            row.setPercentLabel(percentLabel(budget, line));
            if (line.isSplit()) {
                row.setIndividualLabel(Text.get("feedback.budgetCommands.individualCosts",
                        money(line.payableCents())));
                row.setSharedTripLabel(Text.forKind(kind, "feedback.budgetCommands.sharedTripCosts",
                        money(line.getSharedTripCents())));
            }
            row.setUnsplit(couldBeSplit(line, categories));
            row.setOnSite(line.isOnSite());
            row.setPerNight(line.isPerNight());
            row.setTotal(line.isPerNight()
                    ? money(line.getAmountCents()) + " × " + tripNights + " nights = "
                            + money(line.totalCents(tripNights))
                    : money(line.getAmountCents()));
            row.setFirst(i == 0);
            row.setLast(i == lines.size() - 1);
            rows.add(row);
        }
        return rows;
    }

    /**
     * The Category a line's own table shows: "Leader : Airfare" for a shared line with a sub-category, the
     * category alone without one, and nothing for a per-person line filed under none (or under an id its
     * organization's list does not know, which would otherwise read as the catch-all it was never given).
     */
    private static String categoryLabel(final BudgetLine line, final SpendCategories categories) {
        if (line.isShared()) {
            return categories.label(line.getCategory(), line.getCategoryPart());
        }
        return (categories.get(line.getCategory()) == null) ? "" : categories.label(line.getCategory());
    }

    /** Whether a line could be entered as two parts and is not: it counts in full, and the pages say so. */
    static boolean couldBeSplit(final BudgetLine line, final SpendCategories categories) {
        return !line.isSplit() && BudgetLine.canSplit(line.getKind(), line.isPercent())
                && categories.twoPart(line.getCategory());
    }

    /** "10% of Guide" for a percent line; null for a typed amount. */
    static String percentLabel(final TripBudget budget, final BudgetLine line) {
        if (!line.isPercent()) {
            return null;
        }
        final BudgetLine base = budget.line(line.getPercentOf());
        final String percent = percentText(line.getPercentBps());
        return (base == null) ? Text.get("feedback.budgetCommands.percentOfDeletedLine", percent)
                : Text.get("feedback.budgetCommands.percentOf", percent, base.getName());
    }

    /** Basis points as a percentage with no trailing zeros: 1000 is "10%", 1250 is "12.5%". */
    static String percentText(final int bps) {
        return BigDecimal.valueOf(bps).movePointLeft(2).stripTrailingZeros().toPlainString() + "%";
    }

    /** The inputs dialog's form: the stored inputs, else the pre-filled defaults. */
    public InputsForm inputsFormFor(final String tripId) {
        final InputsForm form = new InputsForm();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return form;
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.YES);
        form.setPeople(budget.getPeople());
        form.setTripNights(budget.getTripNights());
        form.setPerPersonBudget(dollars(budget.getPerPersonBudgetCents()));
        form.setToBill(dollars(budget.getToBillCents()));
        return form;
    }

    /**
     * A fresh line form of this kind and category (the page's "Add" buttons pass both). A SHARED line with no
     * category named starts on the catch-all; a per-person one starts on None, since its category is optional
     * (owner, 2026-12-24).
     */
    public LineForm newLineForm(final String kind, final String category) {
        final LineForm form = new LineForm();
        form.setKind((kind == null || kind.isBlank()) ? BudgetLineKind.SHARED.name() : kind);
        final boolean named = category != null && !category.isBlank();
        final String unnamed = BudgetLineKind.INDIVIDUAL.name().equals(form.getKind()) ? "" : SpendCategories.GENERAL;
        form.setCategory(named ? category : unnamed);
        return form;
    }

    /** The line dialog's form for an existing line; a fresh SHARED form when the line is gone. */
    public LineForm lineFormFor(final String tripId, final String lineId) {
        final Trip trip = gate.viewableTrip(tripId);
        final BudgetLine line = (trip == null) ? null
                : budgetOrDefault(trip, Cached.YES).line(lineId);
        return (line == null) ? newLineForm(null, null) : formOf(line, SpendCategoryCommands.of(trip));
    }

    /**
     * The line as a form. A shared line's category that its organization's list does not know opens as the
     * catch-all, and a per-person line's as None; a sub-category the list does not know is left out. The
     * sub-category is the one the line STORES, never the category's default: a line saved before sub-categories
     * existed opens on None, so editing its amount cannot re-file it.
     */
    private static LineForm formOf(final BudgetLine line, final SpendCategories categories) {
        final LineForm form = new LineForm();
        form.setId(line.getId());
        form.setKind(line.getKind().name());
        final boolean known = categories.get(line.getCategory()) != null;
        form.setCategory(line.isShared() ? categories.known(line.getCategory()) : (known ? line.getCategory() : ""));
        form.setCategoryPart((known && categories.get(line.getCategoryPart()) != null) ? line.getCategoryPart()
                : null);
        form.setName(line.getName());
        form.setAmount(dollars(line.getAmountCents()));
        form.setPerNight(line.isPerNight());
        form.setNote(line.getNote());
        form.setPayee(line.getPayee());
        form.setPercentMode(line.isPercent());
        form.setPercentOf(line.getPercentOf());
        form.setPercent(line.isPercent() ? BigDecimal.valueOf(line.getPercentBps()).movePointLeft(2).doubleValue()
                : null);
        form.setOffSite(line.isOffSite());
        form.setSplit(line.isSplit());
        if (line.isSplit()) {
            form.setSharedTrip(dollars(line.getSharedTripCents()));
            form.setIndividual(dollars(line.payableCents()));
        }
        return form;
    }

    /**
     * Whether the dialog offers "two parts" for this form: a line that may have them ({@link BudgetLine#canSplit})
     * of a category the trip's organization marks Split, or a line already saved in two parts under the same
     * category, which keeps them after its category is made one-part (an edit never quietly merges them).
     */
    public boolean splittable(final String tripId, final LineForm form) {
        return form != null
                && mayHaveParts(SpendCategoryCommands.forTripId(tripId), form, () -> storedLine(tripId, form));
    }

    /**
     * {@link #splittable} against the list and the stored line a caller already holds: a save judges the category
     * by the one copy of the list it files the line under, and reads neither again. The stored line is asked for
     * only when the category alone does not answer.
     */
    private boolean mayHaveParts(final SpendCategories categories, final LineForm form,
            final Supplier<BudgetLine> stored) {
        if (!BudgetLine.canSplit(parse(BudgetLineKind.class, form.getKind()), form.isPercentMode())) {
            return false;
        }
        final FiledUnder filed = SpendCategoryCommands.filedAs(categories, form.getCategory());
        final String category = (filed == null) ? null : filed.category();
        return categories.twoPart(category) || (category != null && keepsItsParts(stored.get(), category));
    }

    private static boolean keepsItsParts(final BudgetLine stored, final String category) {
        return stored != null && stored.isSplit() && category.equals(stored.getCategory());
    }

    /** The line a form edits, as the page's cached budget holds it; null for a new line or an unknown trip. */
    private BudgetLine storedLine(final String tripId, final LineForm form) {
        final Trip trip = (form.getId() == null) ? null : knownTrip(tripId);
        return (trip == null) ? null : budgetOrDefault(trip, Cached.YES).line(form.getId());
    }

    /**
     * Whether the form is saved as two parts: ticked AND still allowed. A form left ticked by an earlier
     * category (or a body naming parts on a line that cannot have them) is one amount.
     */
    private boolean savesAsParts(final SpendCategories categories, final LineForm form, final BudgetLine stored) {
        return form.isSplit() && mayHaveParts(categories, form, () -> stored);
    }

    /** The two typed parts added up, for the dialog's Amount row ("$1,850.00"). */
    public String partsTotal(final LineForm form) {
        return (form == null) ? money(0L) : money(cents(form.getSharedTrip()) + cents(form.getIndividual()));
    }

    /**
     * Every typed line as a form (the REST GET). A line with a sub-category gives its category as ONE value,
     * {@code LEADER:AIRFARE}, the form a write takes too, so what a client reads it can send back.
     */
    public List<LineForm> lineFormsFor(final String tripId) {
        final List<LineForm> forms = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return forms;
        }
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        for (final BudgetLine line : budgetOrDefault(trip, Cached.YES).getLines()) {
            final LineForm form = formOf(line, categories);
            form.setCategory(SpendCategoryCommands.joined(form.getCategory(), form.getCategoryPart()));
            form.setCategoryPart(null);
            forms.add(form);
        }
        return forms;
    }

    /**
     * The shared line dialog's Category menu: the trip's organization's categories in menu order, Split ones
     * included, value = the id. A hidden one is offered only when it is the form's own.
     */
    public List<Choice> categoryChoices(final String tripId, final String current) {
        return SpendCategoryCommands.topChoices(SpendCategoryCommands.forTripId(tripId), current, true);
    }

    /**
     * The per-person line dialog's Category menu, after the page's own "None": the categories that are not Split
     * (owner, 2026-12-24: an extra every participant pays is never one person's covered cost).
     */
    public List<Choice> extraCategoryChoices(final String tripId, final String current) {
        return SpendCategoryCommands.topChoices(SpendCategoryCommands.forTripId(tripId), current, false);
    }

    /**
     * The Category just chosen in the dialog sets the Sub-category: a Split category's default, none for any
     * other. Only a choice made in the dialog does this, never opening a saved line.
     */
    public void pickCategory(final String tripId, final LineForm form) {
        if (form != null) {
            final SpendCategories categories = SpendCategoryCommands.forTripId(tripId);
            form.setCategoryPart(categories.defaultSub(categories.idOf(form.getCategory())));
        }
    }

    /**
     * Puts an open line form right after the category list was saved under it: a sub-category the list no longer
     * allows is dropped, and a per-person line's category that was just made Split goes back to None. What the
     * line already STORES is left alone, as its own save leaves it.
     */
    public void afterCategories(final String tripId, final LineForm form) {
        final Trip trip = (form == null) ? null : gate.viewableTrip(tripId);
        if (trip == null) {
            return;
        }
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        final BudgetLine stored = (form.getId() == null) ? null : budgetOrDefault(trip, Cached.YES).line(form.getId());
        final String storedCategory = (stored == null) ? null : stored.getCategory();
        final FiledUnder filed = SpendCategoryCommands.filedAs(categories, form.getCategory(),
                form.getCategoryPart());
        if (BudgetLineKind.INDIVIDUAL.name().equals(form.getKind())) {
            final boolean allowed = filed != null
                    && SpendCategoryCommands.extraAllowed(categories, filed, storedCategory);
            form.setCategory(allowed ? filed.category() : "");
            form.setCategoryPart(null);
        } else if (filed == null) {
            form.setCategory(SpendCategories.GENERAL);
            form.setCategoryPart(null);
        } else if (!SpendCategoryCommands.partAllowed(categories, filed, storedCategory,
                (stored == null) ? null : stored.getCategoryPart())) {
            form.setCategoryPart(null);
        }
    }

    /**
     * The lines a percent line of {@code kind} may follow: every line of the same kind except {@code lineId}
     * itself, labelled with its current amount ("Guide ($1,440.00)"). Lines that already depend on
     * {@code lineId} are listed too; choosing one is refused on save as a cycle, with the reason.
     */
    public List<Choice> percentChoices(final String tripId, final String kind, final String lineId) {
        final List<Choice> choices = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        final BudgetLineKind wanted = parse(BudgetLineKind.class, kind);
        if (trip == null || wanted == null) {
            return choices;
        }
        for (final BudgetLine line : budgetOrDefault(trip, Cached.YES).getLines()) {
            if (line.getKind() == wanted && !line.getId().equals(lineId)) {
                choices.add(choice(line.getId(), line.getName() + " (" + money(line.getAmountCents()) + ")"));
            }
        }
        return choices;
    }

    // ================================================================== clone

    /** How many recent trips the clone menu looks through for the organization's budgets. */
    static final int CLONE_SCAN = 400;

    /** Whether "Clone budget from..." is offered: an editor, on a budget with no lines of any kind yet. */
    public boolean canClone(final String tripId) {
        if (!canEditBudget(tripId)) {
            return false;
        }
        final TripBudget budget = DAO.getInstance().getTripBudget(tripId, Cached.YES).orElse(null);
        return budget == null || (budget.getLines().isEmpty() && budget.getLodging().isEmpty());
    }

    /**
     * The budgets this trip may be cloned from: other trips of the SAME organization (the tenancy boundary;
     * never another org's) whose budget the caller may read and that has at least one line, newest first.
     */
    public List<Choice> cloneChoices(final String tripId) {
        final List<Choice> choices = new ArrayList<>();
        final Trip trip = knownTrip(tripId);
        if (trip == null || trip.getOrgId() == null || !canEditBudget(tripId)) {
            return choices;
        }
        for (final Trip source : DAO.getInstance().listTrips(OrgSet.ofTrip(trip, callerSource.get()),
                TripWindow.recent(CLONE_SCAN), Cached.YES)) {
            if (cloneable(trip, source)) {
                final TripBudget budget = DAO.getInstance().getTripBudget(source.getId(), Cached.YES).orElse(null);
                if (budget != null && !budget.getLines().isEmpty()) {
                    choices.add(choice(source.getId(), source.getTitle() + " (" + budget.getLines().size()
                            + (budget.getLines().size() == 1 ? " line)" : " lines)")));
                }
            }
        }
        return choices;
    }

    private boolean cloneable(final Trip target, final Trip source) {
        return !source.getId().equals(target.getId()) && target.getOrgId().equals(source.getOrgId())
                && canViewBudget(source.getId());
    }

    /**
     * Fills this trip's EMPTY budget from another of the organization's budgets: every typed line (fresh ids,
     * percent links re-pointed at the copies), the per-person shared budget and the basic ground budget.
     * People and nights stay this trip's, and lodging lines are not copied, because they point at the source
     * trip's own lodging options; the growl says so.
     */
    public boolean cloneBudget(final String tripId, final String fromTripId) {
        final Trip trip = editableTrip(tripId, fromTripId, PageFeedback::refuse);
        if (trip == null) {
            return false;
        }
        if (!canClone(tripId)) {
            return refuse(Text.get("feedback.budgetCommands.cloneNeedsEmpty"));
        }
        final Trip source = knownTrip(fromTripId);
        if (source == null || trip.getOrgId() == null || !cloneable(trip, source)) {
            return refuse(Text.get("feedback.budgetCommands.cloneChooseAnother"));
        }
        final TripBudget from = DAO.getInstance().getTripBudget(fromTripId, Cached.NO).orElse(null);
        if (from == null || from.getLines().isEmpty()) {
            return refuse(Text.forKind(source.getKind(), "feedback.budgetCommands.cloneNothing"));
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.NO);
        budget.setPerPersonBudgetCents(from.getPerPersonBudgetCents());
        budget.setToBillCents(from.getToBillCents());
        budget.getLines().addAll(copies(from.getLines()));
        final String done = from.hasLodging()
                ? Text.forKind(trip.getKind(), "feedback.budgetCommands.clonedWithoutLodging", source.getTitle())
                : Text.forKind(source.getKind(), "feedback.budgetCommands.cloned", source.getTitle());
        return persist(trip, budget, PageFeedback::refuse, "cloned " + from.getLines().size() + " lines from '"
                + source.getTitle() + "'", done);
    }

    /** Copies of the lines with fresh ids, each percent link re-pointed at the copy of the line it followed. */
    private static List<BudgetLine> copies(final List<BudgetLine> lines) {
        final Map<String, String> ids = new LinkedHashMap<>();
        for (final BudgetLine line : lines) {
            ids.put(line.getId(), UUID.randomUUID().toString());
        }
        final List<BudgetLine> out = new ArrayList<>();
        for (final BudgetLine line : lines) {
            out.add(BudgetLine.builder().id(ids.get(line.getId())).kind(line.getKind()).category(line.getCategory())
                    .categoryPart(line.getCategoryPart()).name(line.getName()).amountCents(line.getAmountCents())
                    .perNight(line.isPerNight()).note(line.getNote()).payee(line.getPayee())
                    .percentOf(line.isPercent() ? ids.get(line.getPercentOf()) : null)
                    .percentBps(line.getPercentBps()).offSite(line.isOffSite())
                    .sharedTripCents(line.getSharedTripCents()).build());
        }
        return out;
    }

    /** The trip's offered lodging options for the lodging dialog's menu, by hotel then option name. */
    public List<OfferChoice> lodgingChoices(final String tripId) {
        final List<OfferChoice> choices = new ArrayList<>();
        if (!canViewBudget(tripId)) {
            return choices;
        }
        final List<ReservationOffer> offers = new ArrayList<>();
        for (final ReservationOffer offer : DAO.getInstance().getReservationOffers(tripId, Cached.YES)) {
            if (offer.isEnabled()) {
                offers.add(offer);
            }
        }
        offers.sort(Comparator.comparing(BudgetCommands::sortKey));
        for (final ReservationOffer offer : offers) {
            choices.add(choiceOf(offer));
        }
        return choices;
    }

    private static String sortKey(final ReservationOffer offer) {
        return (Objects.toString(hotelName(offer), "") + "\u0000" + offer.getName()).toLowerCase(Locale.ROOT);
    }

    private OfferChoice choiceOf(final ReservationOffer offer) {
        final OfferChoice choice = new OfferChoice();
        choice.setOfferId(offer.getId().getValue());
        final String plan = ratePlanName(offer);
        final String price = OfferSchedules.pricingLabel(offer);
        final String cost = OfferSchedules.costLabel(offer);
        choice.setLabel((plan == null)
                ? Text.get("feedback.budgetCommands.choiceLabel", hotelName(offer), offer.getName(), price, cost)
                : Text.get("feedback.budgetCommands.choiceLabelWithPlan", hotelName(offer), offer.getName(), plan,
                        price, cost));
        choice.setNeedsRooms(BudgetMath.needsRooms(offer));
        choice.setNeedsSingles(BudgetMath.needsSingles(offer));
        choice.setPriceMissing(!offer.isPriced());
        choice.setCostMissing(offer.getCost() == null);
        return choice;
    }

    /** A fresh lodging-line form: people from the budget (else the roster), nights from the trip dates. */
    public LodgingLineForm newLodgingForm(final String tripId) {
        final LodgingLineForm form = new LodgingLineForm();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return form;
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.YES);
        form.setPeople(budget.getPeople());
        form.setNights(budget.getTripNights());
        return form;
    }

    /** The lodging dialog's form for an existing line; a fresh form when the line is gone. */
    public LodgingLineForm lodgingFormFor(final String tripId, final String lineId) {
        final Trip trip = gate.viewableTrip(tripId);
        final BudgetLodgingLine line = (trip == null) ? null
                : budgetOrDefault(trip, Cached.YES).lodgingLine(lineId);
        if (line == null) {
            return newLodgingForm(tripId);
        }
        final LodgingLineForm form = formOf(line);
        refreshFlags(form, offersById(tripId).get(line.getOfferId()));
        return form;
    }

    private static LodgingLineForm formOf(final BudgetLodgingLine line) {
        final LodgingLineForm form = new LodgingLineForm();
        form.setId(line.getId());
        form.setOfferId(line.getOfferId());
        form.setNights(line.getNights());
        form.setPeople(line.getPeople());
        form.setRooms(line.getRooms());
        form.setSingles(line.getSingles());
        form.setPayee(line.getPayee());
        form.setNote(line.getNote());
        form.setOffSite(line.isOffSite());
        return form;
    }

    /** Every lodging line as a form (the REST GET). */
    public List<LodgingLineForm> lodgingFormsFor(final String tripId) {
        final List<LodgingLineForm> forms = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return forms;
        }
        for (final BudgetLodgingLine line : budgetOrDefault(trip, Cached.YES).getLodging()) {
            forms.add(formOf(line));
        }
        return forms;
    }

    /**
     * The dialog's option menu changed: nights follow the option's default stay (else the trip dates) and the
     * rooms / single fields show only when the option needs them.
     */
    public void pickOffer(final String tripId, final LodgingLineForm form) {
        if (form == null) {
            return;
        }
        final ReservationOffer offer = (form.getOfferId() == null) ? null : offersById(tripId).get(form.getOfferId());
        refreshFlags(form, offer);
        if (offer == null) {
            return;
        }
        final int stay = (offer.getDefaultStart() == null || offer.getDefaultEnd() == null) ? 0
                : LodgingPricing.nights(offer.getDefaultStart(), offer.getDefaultEnd());
        form.setNights((stay > 0) ? Math.min(MAX_NIGHTS, stay) : tripNights(tripId));
    }

    private static void refreshFlags(final LodgingLineForm form, final ReservationOffer offer) {
        form.setNeedsRooms(BudgetMath.needsRooms(offer));
        form.setNeedsSingles(BudgetMath.needsSingles(offer));
        form.setDefaultPayee((offer == null) ? null : hotelName(offer));
    }

    /** The Reports dashboard card's number: the overall surplus (signed), or "No budget yet". */
    public String budgetHeadline(final String tripId) {
        if (!canViewBudget(tripId)) {
            return "";
        }
        final TripBudget budget = DAO.getInstance().getTripBudget(tripId, Cached.YES).orElse(null);
        if (budget == null) {
            return Text.get("feedback.budgetCommands.noBudget");
        }
        final Map<String, ReservationOffer> offers = offersById(tripId);
        long margin = 0L;
        for (final BudgetLodgingLine line : budget.getLodging()) {
            margin += BudgetMath.lodging(line, offers.get(line.getOfferId())).margin();
        }
        return money(BudgetMath.overall(budget, margin));
    }

    /** The budget as a PDF ({@link BudgetPdf}), or null for a caller who may not read it. */
    public byte[] budgetPdf(final String tripId) {
        if (!canViewBudget(tripId)) {
            return null;
        }
        final Trip trip = knownTrip(tripId);
        final Organization org = trip.getOrganization();
        return BudgetPdf.render(budgetPage(tripId), trip.getTitle(), (org == null) ? null : org.getName(),
                trip.getKind());
    }

    // ================================================================== writes

    /** Saves the four typed inputs; refusals growl. */
    public boolean saveInputs(final String tripId, final InputsForm form) {
        final Trip trip = editableTrip(tripId, form, PageFeedback::refuse);
        if (trip == null) {
            return false;
        }
        final String problem = inputsProblem(form, trip.getKind());
        if (problem != null) {
            return refuse(problem);
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.NO);
        budget.setPeople(form.getPeople());
        budget.setTripNights(form.getTripNights());
        budget.setPerPersonBudgetCents(cents(form.getPerPersonBudget()));
        budget.setToBillCents(cents(form.getToBill()));
        return persist(trip, budget, PageFeedback::refuse, "saved the inputs",
                Text.get("feedback.budgetCommands.inputsSaved"));
    }

    private static String inputsProblem(final InputsForm form, final TripKind kind) {
        if (form.getPeople() < 0 || form.getPeople() > MAX_PEOPLE) {
            return Text.get("feedback.budgetCommands.peopleFromZero", String.valueOf(MAX_PEOPLE));
        }
        if (form.getTripNights() < 0 || form.getTripNights() > MAX_NIGHTS) {
            return Text.forKind(kind, "feedback.budgetCommands.tripNightsRange", MAX_NIGHTS);
        }
        final String budget = dollarsProblem("feedback.moneyForms.perPersonBudgetRange", form.getPerPersonBudget());
        return (budget != null) ? budget : dollarsProblem("feedback.moneyForms.toBillRange", form.getToBill());
    }

    /** Creates or edits a typed line; refusals land on {@code form.problem}, a new line's id on {@code form.id}. */
    public boolean saveLine(final String tripId, final LineForm form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : form::setProblem;
        final Trip trip = editableTrip(tripId, form, refusal);
        if (trip == null) {
            return false;
        }
        final BudgetLineKind kind = parse(BudgetLineKind.class, form.getKind());
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        final FiledUnder filed = SpendCategoryCommands.filedAs(categories, form.getCategory(),
                form.getCategoryPart());
        // Read before the form is judged (the checks keep their order): whether a line may be typed as two parts
        // depends on what it already stores.
        final TripBudget budget = budgetOrDefault(trip, Cached.NO);
        final boolean adding = form.getId() == null || form.getId().isBlank();
        final BudgetLine existing = adding ? null : budget.line(form.getId());
        final String problem = lineProblem(categories, existing, form, kind, filed);
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        if (!adding && existing == null) {
            return refuseInto(refusal, Text.get("feedback.budgetCommands.lineGone"));
        }
        final String filing = filingProblem(categories, kind, filed, existing);
        if (filing != null) {
            return refuseInto(refusal, filing);
        }
        if (adding && budget.getLines().size() >= MAX_LINES) {
            return refuseInto(refusal, Text.get("feedback.budgetCommands.tooManyLines", MAX_LINES));
        }
        final boolean split = savesAsParts(categories, form, existing);
        final BudgetLine line = BudgetLine.builder().id(adding ? null : existing.getId()).kind(kind)
                .category((filed == null) ? null : filed.category())
                .categoryPart((filed == null || kind != BudgetLineKind.SHARED) ? null : filed.part())
                .name(form.getName())
                .amountCents(amountCentsOf(form, split))
                .sharedTripCents(split ? Long.valueOf(cents(form.getSharedTrip())) : null)
                .percentOf(form.isPercentMode() ? form.getPercentOf() : null)
                .percentBps(form.isPercentMode() ? bps(form.getPercent()) : 0)
                .perNight(form.isPerNight()).note(form.getNote()).payee(form.getPayee()).offSite(form.isOffSite())
                .build();
        putAt(budget.getLines(), existing, line);
        // Checked against the budget WITH this line in place: a cycle runs through the line being saved.
        final String percent = BudgetMath.percentProblem(budget, line);
        if (percent != null) {
            return refuseInto(refusal, percent);
        }
        if (!adding && line.getKind() != existing.getKind() && !budget.linesFollowing(line.getId()).isEmpty()) {
            return refuseInto(refusal, Text.get("feedback.budgetCommands.kindLocked"));
        }
        if (!persist(trip, budget, refusal, (adding ? "added" : "edited") + " line '" + line.getName() + "'",
                Text.get("feedback.budgetCommands.lineSaved"))) {
            return false;
        }
        form.setId(line.getId());
        form.setProblem(null);
        return true;
    }

    private String lineProblem(final SpendCategories categories, final BudgetLine existing, final LineForm form,
            final BudgetLineKind kind, final FiledUnder filed) {
        if (kind == null) {
            return Text.get("feedback.budgetCommands.chooseKind");
        }
        // A shared line always names a category; a per-person one may name none, but never one nobody knows.
        final boolean unnamed = kind == BudgetLineKind.INDIVIDUAL && Util.trimToNull(form.getCategory()) == null;
        if (filed == null && !unnamed) {
            return Text.get("feedback.expenseCommands.chooseCategory");
        }
        if (form.getName() == null || form.getName().isBlank()) {
            return Text.get("feedback.budgetCommands.nameMissing");
        }
        if (form.getName().trim().length() > MAX_NAME) {
            return Text.get("feedback.budgetCommands.nameTooLong", MAX_NAME);
        }
        final String amount = amountProblem(categories, existing, form);
        return (amount != null) ? amount : textProblem(form.getNote(), form.getPayee());
    }

    /**
     * Why the line cannot be filed as asked, or null. A shared line's sub-category must be one its category
     * allows ({@link SpendCategoryCommands#partAllowed}); a per-person line takes no sub-category and no Split
     * category ({@link SpendCategoryCommands#extraAllowed}). What the line already stores is always allowed, so a
     * later change to the organization's list never blocks an edit of something else.
     */
    private static String filingProblem(final SpendCategories categories, final BudgetLineKind kind,
            final FiledUnder filed, final BudgetLine existing) {
        if (filed == null) {
            return null;
        }
        final String storedCategory = (existing == null) ? null : existing.getCategory();
        if (kind == BudgetLineKind.SHARED) {
            return SpendCategoryCommands.partAllowed(categories, filed, storedCategory,
                    (existing == null) ? null : existing.getCategoryPart()) ? null
                    : Text.get("feedback.expenseCommands.chooseCategory");
        }
        return (filed.part() != null || !SpendCategoryCommands.extraAllowed(categories, filed, storedCategory))
                ? Text.get("feedback.budgetCommands.extraCategorySplit") : null;
    }

    /** The amount a form saves: none for a percent line (derived on save), the two parts' sum, or as typed. */
    private static long amountCentsOf(final LineForm form, final boolean split) {
        if (form.isPercentMode()) {
            return 0L;
        }
        return split ? cents(form.getSharedTrip()) + cents(form.getIndividual()) : cents(form.getAmount());
    }

    /** Why the form's amount cannot be saved, or null, by the way it is entered. */
    private String amountProblem(final SpendCategories categories, final BudgetLine existing, final LineForm form) {
        if (form.isPercentMode()) {
            return percentProblem(form);
        }
        return savesAsParts(categories, form, existing) ? partsProblem(form)
                : dollarsProblem("feedback.moneyForms.amountRange", form.getAmount());
    }

    /** Why the two typed parts cannot be saved, or null: either out of range, or their sum is. */
    private static String partsProblem(final LineForm form) {
        for (final Double part : new Double[] {form.getSharedTrip(), form.getIndividual()}) {
            final String problem = dollarsProblem("feedback.moneyForms.amountRange", part);
            if (problem != null) {
                return problem;
            }
        }
        return dollarsProblem("feedback.moneyForms.amountRange",
                dollars(cents(form.getSharedTrip()) + cents(form.getIndividual())));
    }

    private static String percentProblem(final LineForm form) {
        if (form.getPercentOf() == null || form.getPercentOf().isBlank()) {
            return Text.get("feedback.budgetCommands.choosePercentOf");
        }
        final Double percent = form.getPercent();
        if (percent == null || percent.isNaN() || percent.isInfinite() || percent <= 0
                || bps(percent) > BudgetLine.MAX_PERCENT_BPS) {
            return Text.get("feedback.budgetCommands.percentRange", percentText(BudgetLine.MAX_PERCENT_BPS));
        }
        return null;
    }

    /** Deletes a typed line; refusals growl. Deleting a line that is already gone succeeds quietly. */
    public boolean deleteLine(final String tripId, final String lineId) {
        final Trip trip = editableTrip(tripId, lineId, PageFeedback::refuse);
        if (trip == null) {
            return false;
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.NO);
        final BudgetLine line = budget.line(lineId);
        if (line == null) {
            return true;
        }
        final List<BudgetLine> following = budget.linesFollowing(lineId);
        if (!following.isEmpty()) {
            return refuse(Text.get("feedback.budgetCommands.lineFollowed", following.get(0).getName(), line.getName()));
        }
        budget.getLines().remove(line);
        return persist(trip, budget, PageFeedback::refuse, "deleted line '" + line.getName() + "'",
                Text.get("feedback.budgetCommands.lineDeleted"));
    }

    /**
     * Moves a typed line one place up ({@code dir < 0}) or down within its own table (same kind): the shared
     * and per-person lines are listed apart, so a swap across them would look like nothing happened.
     */
    public boolean moveLine(final String tripId, final String lineId, final int dir) {
        final Trip trip = editableTrip(tripId, lineId, PageFeedback::refuse);
        if (trip == null) {
            return false;
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.NO);
        final BudgetLine line = budget.line(lineId);
        if (line == null) {
            return refuse(Text.get("feedback.budgetCommands.lineGone"));
        }
        final List<BudgetLine> lines = budget.getLines();
        final int from = lines.indexOf(line);
        final int step = (dir < 0) ? -1 : 1;
        for (int i = from + step; i >= 0 && i < lines.size(); i += step) {
            final BudgetLine other = lines.get(i);
            if (other.getKind() == line.getKind()) {
                Collections.swap(lines, from, i);
                return persist(trip, budget, PageFeedback::refuse, "moved line '" + line.getName() + "'", null);
            }
        }
        return true;
    }

    /** Creates or edits a lodging line; refusals land on {@code form.problem}, a new line's id on {@code form.id}. */
    public boolean saveLodgingLine(final String tripId, final LodgingLineForm form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : form::setProblem;
        final Trip trip = editableTrip(tripId, form, refusal);
        if (trip == null) {
            return false;
        }
        final ReservationOffer offer = (form.getOfferId() == null) ? null
                : offersById(tripId).get(form.getOfferId());
        if (offer == null) {
            return refuseInto(refusal, Text.forKind(trip.getKind(), "feedback.budgetCommands.chooseLodgingOption"));
        }
        refreshFlags(form, offer);
        final String problem = lodgingProblem(form);
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.NO);
        final boolean adding = form.getId() == null || form.getId().isBlank();
        final BudgetLodgingLine existing = adding ? null : budget.lodgingLine(form.getId());
        if (!adding && existing == null) {
            return refuseInto(refusal, Text.get("feedback.budgetCommands.lodgingLineGone"));
        }
        if (adding && budget.getLodging().size() >= MAX_LODGING_LINES) {
            return refuseInto(refusal, Text.get("feedback.budgetCommands.tooManyLodgingLines", MAX_LODGING_LINES));
        }
        final BudgetLodgingLine line = BudgetLodgingLine.builder().id(adding ? null : existing.getId())
                .offerId(offer.getId().getValue()).label(offerName(offer)).nights(form.getNights())
                .people(form.getPeople()).rooms(form.isNeedsRooms() ? form.getRooms() : 0)
                .singles(form.isNeedsSingles() ? form.getSingles() : 0).payee(form.getPayee()).note(form.getNote())
                .offSite(form.isOffSite())
                .build();
        putAt(budget.getLodging(), existing, line);
        if (!persist(trip, budget, refusal, (adding ? "added" : "edited") + " lodging line '" + line.getLabel()
                + "'", Text.get("feedback.budgetCommands.lodgingLineSaved"))) {
            return false;
        }
        form.setId(line.getId());
        form.setProblem(null);
        return true;
    }

    private static String lodgingProblem(final LodgingLineForm form) {
        if (form.getNights() < 1 || form.getNights() > MAX_NIGHTS) {
            return Text.get("feedback.budgetCommands.nightsRange", MAX_NIGHTS);
        }
        if (form.getPeople() < 1 || form.getPeople() > MAX_PEOPLE) {
            return Text.get("feedback.budgetCommands.peopleFromOne", String.valueOf(MAX_PEOPLE));
        }
        if (form.isNeedsRooms() && (form.getRooms() < 1 || form.getRooms() > MAX_PEOPLE)) {
            return Text.get("feedback.budgetCommands.roomsNeeded");
        }
        if (form.isNeedsSingles() && (form.getSingles() < 0 || form.getSingles() > form.getPeople())) {
            return Text.get("feedback.budgetCommands.singlesRange");
        }
        return textProblem(form.getNote(), form.getPayee());
    }

    /** Deletes a lodging line; refusals growl. Deleting a line that is already gone succeeds quietly. */
    public boolean deleteLodgingLine(final String tripId, final String lineId) {
        final Trip trip = editableTrip(tripId, lineId, PageFeedback::refuse);
        if (trip == null) {
            return false;
        }
        final TripBudget budget = budgetOrDefault(trip, Cached.NO);
        final BudgetLodgingLine line = budget.lodgingLine(lineId);
        if (line == null) {
            return true;
        }
        budget.getLodging().remove(line);
        return persist(trip, budget, PageFeedback::refuse, "deleted lodging line '" + line.getLabel() + "'",
                Text.get("feedback.budgetCommands.lodgingLineDeleted"));
    }

    // ================================================================== write plumbing

    /** The gate, the form, and the trip read for edit; null (after refusing) when any of them fails. */
    private Trip editableTrip(final String tripId, final Object form, final Consumer<String> refusal) {
        return gate.editableTrip(tripId, form, refusal,
                Text.get("feedback.budgetCommands.notAllowed"));
    }

    /** Stamps a new budget, saves it with one versioned put, audits, and growls {@code done} when non-null. */
    private boolean persist(final Trip trip, final TripBudget budget, final Consumer<String> refusal,
            final String what, final String done) {
        // Every save re-derives the percent lines, so an edit of the line they follow reaches them too.
        BudgetMath.resolvePercents(budget);
        if (budget.getVersion() == 0L) {
            budget.setTripId(trip.getId());
            budget.setOrgId(trip.getOrgId());
            budget.setCreatedBy(caller().personId());
            budget.setCreated(LocalDateTime.now());
        }
        try {
            if (!DAO.getInstance().saveTripBudget(budget)) {
                return refuseInto(refusal, Text.get("feedback.budgetCommands.notSaved"));
            }
        } catch (final ConditionalCheckFailedException ex) {
            return refuseInto(refusal, Text.get("feedback.shared.savedBySomeoneElse"));
        } catch (final IllegalArgumentException ex) {
            return refuseInto(refusal, Text.get("feedback.budgetCommands.tooLarge"));
        } catch (final IOException ex) {
            log.error("Unable to save the budget of trip {}", trip.getId(), ex);
            return refuseInto(refusal, Text.get("feedback.budgetCommands.notSaved"));
        }
        auditSource.get().budget(trip.getId(), trip.getOrgId(), "Budget of '" + trip.getTitle() + "': " + what,
                caller().auditActor());
        if (done != null) {
            info(done);
        }
        return true;
    }

    private static String textProblem(final String note, final String payee) {
        final String tooLongNote = tooLong("feedback.moneyForms.noteTooLong", note, MAX_NOTE);
        return (tooLongNote != null) ? tooLongNote : tooLong("feedback.moneyForms.payeeTooLong", payee, MAX_PAYEE);
    }

    // ================================================================== offers and names

    /** The trip's lodging options by id, enabled or not: a line keeps reading an option that stopped selling. */
    static Map<String, ReservationOffer> offersById(final String tripId) {
        final Map<String, ReservationOffer> byId = new LinkedHashMap<>();
        for (final ReservationOffer offer : DAO.getInstance().getReservationOffers(tripId, Cached.YES)) {
            byId.put(offer.getId().getValue(), offer);
        }
        return byId;
    }

    private static String hotelName(final ReservationOffer offer) {
        if (offer == null || offer.getAccommodationId() == null) {
            return null;
        }
        return DAO.getInstance().getAccommodation(offer.getAccommodationId(), Cached.YES)
                .map(Accommodation::getName).orElse("(deleted hotel)");
    }

    /** "Pansion · Double room": what a lodging line is called, and what it keeps once the option is gone. */
    private static String offerName(final ReservationOffer offer) {
        final String hotel = hotelName(offer);
        return (hotel == null) ? offer.getName() : hotel + SEP + offer.getName();
    }

    /** The rate plan the option follows, by name; null for a standalone option. */
    private static String ratePlanName(final ReservationOffer offer) {
        if (!offer.isLinked() || offer.getAccommodationId() == null) {
            return null;
        }
        return DAO.getInstance().getRatePlan(offer.getAccommodationId().getValue(),
                RatePlan.Id.from(offer.getRatePlanId()), Cached.YES).map(RatePlan::getName)
                .orElse(Text.get("feedback.budgetCommands.deletedPlan"));
    }

    Caller caller() {
        return callerSource.get();
    }
}
