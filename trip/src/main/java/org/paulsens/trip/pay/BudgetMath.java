package org.paulsens.trip.pay;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.BudgetLine;
import org.paulsens.trip.model.BudgetLodgingLine;
import org.paulsens.trip.model.CostExtra;
import org.paulsens.trip.model.RateSchedule;
import org.paulsens.trip.model.ReservationOffer;
import org.paulsens.trip.model.SpendCategories;
import org.paulsens.trip.model.TripBudget;

/**
 * The arithmetic of a {@link TripBudget}, pure and deterministic like {@link LodgingPricing}: long cents
 * throughout, every division HALF_UP to the cent. The formulas and the two oracles they reproduce (the
 * Google Sheet the budget replaced, and one lodging line on the seeded rate plan's shape) are in
 * {@code docs/budget.md}.
 *
 * <p>A lodging line reads its option's schedules LIVE and uses the flat {@code nightlyCents} only: per-date
 * overrides are ignored, because a budget plans a stay in aggregate and has no nights to look them up by.
 */
public final class BudgetMath {
    private BudgetMath() {
    }

    /**
     * One lodging line's figures. {@code perPersonPrice} is what one participant is CHARGED; {@code perPersonCost}
     * is what one participant COSTS at the hotel (the line's hotel cost, extras and cost-side supplements
     * included, over its people). {@code singleAddOn} is meaningful only when {@code singleAddOnApplies} (a
     * PER_PERSON price): under PER_ROOM a single occupant pays the whole room, so there is no add-on.
     */
    public record LodgingFigures(long revenue, long hotelCost, long margin, long perPersonPrice, long perPersonCost,
            long singleAddOn, boolean singleAddOnApplies, boolean priceMissing, boolean costMissing) {
        static final LodgingFigures NONE = new LodgingFigures(0L, 0L, 0L, 0L, 0L, 0L, false, true, true);
    }

    /**
     * One payee's total: what is handed to them during the trip, from how many lines. {@code name} is the first
     * spelling seen; {@code categories} names the lines' categories, distinct and in first-seen order.
     * {@code fullCents} is {@code cents} with the shared trip costs of any split line put back: equal to
     * {@code cents} unless one of the lines is split.
     */
    public record PayeeTotal(String name, int items, long cents, String categories, long fullCents) {
    }

    /**
     * One line paid BEFORE the trip (an Other Payment), with what is paid for it; {@code payee} may be null.
     * {@code fullCents} is the same amount with a split line's shared trip costs put back: equal to
     * {@code cents} unless the line is split.
     */
    public record OtherItem(String name, String category, String payee, long cents, long fullCents) {
    }

    /** The Category a lodging line shows in the payment tables. */
    public static final String LODGING_CATEGORY = "Lodging";
    /** The Category a per-person (INDIVIDUAL) line with no category of its own shows in the payment tables. */
    public static final String PER_PERSON_CATEGORY = "Per-person extra";

    /** How deep a chain of percent lines may go before it is treated as broken (a cycle, in practice). */
    static final int MAX_PERCENT_DEPTH = 20;

    // ================================================================== one lodging line

    /** The line's figures on its option; a null (deleted) option is all zeros with both "missing" flags set. */
    public static LodgingFigures lodging(final BudgetLodgingLine line, final ReservationOffer offer) {
        if (line == null || offer == null) {
            return LodgingFigures.NONE;
        }
        final RateSchedule price = offer.getPrice();
        final long revenue = scheduleTotal(price, line);
        long hotelCost = scheduleTotal(offer.getCost(), line);
        if (offer.getCost() != null) {
            final int guestNights = line.getPeople() * line.getNights();
            final int roomNights = line.getRooms() * line.getNights();
            for (final CostExtra extra : offer.getCostExtras()) {
                hotelCost += CostExtras.amountCents(extra, guestNights, roomNights, line.getRooms());
            }
        }
        final boolean perPerson = price != null && price.isPerPerson();
        final long perPersonPrice;
        if (price == null) {
            perPersonPrice = 0L;
        } else if (perPerson) {
            perPersonPrice = line.getNights() * price.getNightlyCents();
        } else {
            perPersonPrice = divide(revenue, line.getPeople());
        }
        final long singleAddOn = perPerson ? line.getNights() * price.getSingleSupplementCents() : 0L;
        return new LodgingFigures(revenue, hotelCost, revenue - hotelCost, perPersonPrice,
                divide(hotelCost, line.getPeople()), singleAddOn, perPerson, price == null, offer.getCost() == null);
    }

    /** What one schedule charges for the line: per person (plus single supplements) or per room; 0 when null. */
    static long scheduleTotal(final RateSchedule schedule, final BudgetLodgingLine line) {
        if (schedule == null) {
            return 0L;
        }
        if (schedule.isPerPerson()) {
            return (long) line.getPeople() * line.getNights() * schedule.getNightlyCents()
                    + (long) line.getSingles() * line.getNights() * schedule.getSingleSupplementCents();
        }
        return (long) line.getRooms() * line.getNights() * schedule.getNightlyCents();
    }

    /** Whether planning on this option needs a room count: either side per room, or a per-room/per-stay extra. */
    public static boolean needsRooms(final ReservationOffer offer) {
        if (offer == null) {
            return false;
        }
        if (perRoom(offer.getPrice()) || perRoom(offer.getCost())) {
            return true;
        }
        if (offer.getCost() == null) {
            return false;
        }
        for (final CostExtra extra : offer.getCostExtras()) {
            if (extra.getBasis() == CostExtra.Basis.PER_ROOM_NIGHT || extra.getBasis() == CostExtra.Basis.PER_STAY) {
                return true;
            }
        }
        return false;
    }

    /** Whether planning on this option needs a single-room count: a per-person side with a single supplement. */
    public static boolean needsSingles(final ReservationOffer offer) {
        return offer != null && (hasSupplement(offer.getPrice()) || hasSupplement(offer.getCost()));
    }

    private static boolean perRoom(final RateSchedule schedule) {
        return schedule != null && !schedule.isPerPerson();
    }

    private static boolean hasSupplement(final RateSchedule schedule) {
        return schedule != null && schedule.isPerPerson() && schedule.getSingleSupplementCents() > 0;
    }

    // ================================================================== percent lines

    /**
     * Recomputes every percent line's {@code amountCents} from the line it follows (recursively, so a percent
     * of a percent works), HALF_UP to the cent. A line whose base is gone, or that sits on a cycle, resolves to
     * 0; {@link #percentProblem} keeps a save from creating either.
     */
    public static void resolvePercents(final TripBudget budget) {
        for (final BudgetLine line : budget.getLines()) {
            if (line.isPercent()) {
                line.setAmountCents(effectiveCents(budget, line, 0));
            }
        }
    }

    private static long effectiveCents(final TripBudget budget, final BudgetLine line, final int depth) {
        if (!line.isPercent()) {
            return line.getAmountCents();
        }
        final BudgetLine base = budget.line(line.getPercentOf());
        if (base == null || depth >= MAX_PERCENT_DEPTH) {
            return 0L;
        }
        return BigDecimal.valueOf(effectiveCents(budget, base, depth + 1)).multiply(BigDecimal.valueOf(
                line.getPercentBps())).divide(BigDecimal.valueOf(10_000), 0, RoundingMode.HALF_UP).longValueExact();
    }

    /**
     * Why {@code line} (already in the budget) may not follow the line it names, or null when it may: the base
     * must exist, be another line of the same kind, and not lead back to {@code line}.
     */
    public static String percentProblem(final TripBudget budget, final BudgetLine line) {
        if (!line.isPercent()) {
            return null;
        }
        final BudgetLine base = budget.line(line.getPercentOf());
        if (base == null || base.getId().equals(line.getId())) {
            return Text.get("server.budget.percentNeedsOtherLine");
        }
        if (base.getKind() != line.getKind()) {
            return Text.get("server.budget.percentSameKind");
        }
        BudgetLine step = base;
        for (int depth = 0; step != null && step.isPercent(); depth++) {
            if (step.getPercentOf().equals(line.getId()) || depth >= MAX_PERCENT_DEPTH) {
                return Text.get("server.budget.percentCircle", base.getName());
            }
            step = budget.line(step.getPercentOf());
        }
        return null;
    }

    // ================================================================== the whole budget

    /** The SHARED lines of one category, summed. */
    public static long sharedTotal(final TripBudget budget, final String category) {
        long sum = 0L;
        for (final BudgetLine line : budget.sharedLines(category)) {
            sum += line.getAmountCents();
        }
        return sum;
    }

    /** Every SHARED line, summed: the sheet's "Ground Cost (excluding lodging)". */
    public static long sharedTotal(final TripBudget budget) {
        long sum = 0L;
        for (final BudgetLine line : budget.getLines()) {
            if (line.isShared()) {
                sum += line.getAmountCents();
            }
        }
        return sum;
    }

    /** The shared costs divided across the budget's head count; 0 when nobody is counted. */
    public static long estimatedPerPerson(final TripBudget budget) {
        return divide(sharedTotal(budget), budget.getPeople());
    }

    /** Every INDIVIDUAL line per person: per-night lines times the budget's trip nights. */
    public static long individualExtras(final TripBudget budget) {
        long sum = 0L;
        for (final BudgetLine line : budget.individualLines()) {
            sum += line.totalCents(budget.getTripNights());
        }
        return sum;
    }

    /**
     * What one participant on this lodging line actually COSTS: the shared share + the per-person HOTEL cost +
     * individual extras. The hotel cost, never the participant price: a price is what is charged, not a cost.
     */
    public static long totalPerPersonGround(final TripBudget budget, final LodgingFigures figures) {
        return estimatedPerPerson(budget) + figures.perPersonCost() + individualExtras(budget);
    }

    /** The computed to-bill figure for this lodging line: per-person budget + lodging price + individual extras. */
    public static long toBillReference(final TripBudget budget, final LodgingFigures figures) {
        return budget.getPerPersonBudgetCents() + figures.perPersonPrice() + individualExtras(budget);
    }

    /** The sheet's "Budget left over": what the per-person budget raises minus the shared costs. Signed. */
    public static long budgetLeftOver(final TripBudget budget) {
        return budget.getPerPersonBudgetCents() * budget.getPeople() - sharedTotal(budget);
    }

    /** {@link #budgetLeftOver} plus the lodging margin across every lodging line. Signed. */
    public static long overall(final TripBudget budget, final long lodgingMargin) {
        return budgetLeftOver(budget) + lodgingMargin;
    }

    /**
     * What is handed to whom during the trip: every line marked as paid during the trip (stored as NOT
     * {@code offSite}). A lodging line contributes its HOTEL COST under its payee (default: the hotel's name,
     * which {@code defaultPayee} supplies); a SHARED line its amount, less a split line's shared trip costs; an
     * INDIVIDUAL line its per-person total times the head count ({@link #payableCents}). A line with no payee is
     * listed under its own name in brackets ("[Badges]"), so nothing paid during the trip goes missing from the
     * list. Grouped case-insensitively on the trimmed payee, in first-seen order (lodging first, then the lines).
     */
    public static List<PayeeTotal> payeeTotals(final TripBudget budget, final SpendCategories categories,
            final Function<BudgetLodgingLine, LodgingFigures> figures,
            final Function<BudgetLodgingLine, String> defaultPayee) {
        final Map<String, PayeeTotal> totals = new LinkedHashMap<>();
        for (final BudgetLodgingLine line : budget.getLodging()) {
            if (line.isOnSite()) {
                final long cost = figures.apply(line).hotelCost();
                add(totals, lodgingPayee(line, defaultPayee), cost, cost, LODGING_CATEGORY);
            }
        }
        for (final BudgetLine line : budget.getLines()) {
            if (line.isOnSite()) {
                add(totals, (line.getPayee() != null) ? line.getPayee() : bracketed(line.getName()),
                        payableCents(budget, line), tripCents(budget, line), categoryOf(line, categories));
            }
        }
        return new ArrayList<>(totals.values());
    }

    /**
     * Every line paid BEFORE the trip (the Other Payments), in budget order (lodging first), each with what it
     * costs the trip: the other half of the estimated trip total.
     */
    public static List<OtherItem> otherItems(final TripBudget budget, final SpendCategories categories,
            final Function<BudgetLodgingLine, LodgingFigures> figures,
            final Function<BudgetLodgingLine, String> labeler,
            final Function<BudgetLodgingLine, String> defaultPayee) {
        final List<OtherItem> items = new ArrayList<>();
        for (final BudgetLodgingLine line : budget.getLodging()) {
            if (!line.isOnSite()) {
                final long cost = figures.apply(line).hotelCost();
                items.add(new OtherItem(labeler.apply(line), LODGING_CATEGORY, lodgingPayee(line, defaultPayee),
                        cost, cost));
            }
        }
        for (final BudgetLine line : budget.getLines()) {
            if (!line.isOnSite()) {
                items.add(new OtherItem(line.getName(), categoryOf(line, categories), line.getPayee(),
                        payableCents(budget, line), tripCents(budget, line)));
            }
        }
        return items;
    }

    /**
     * The Category a typed line shows where payments are listed: its organization's name for the category (the
     * same in every language: an admin types it), with its sub-category when it names one ("Leader : Airfare").
     * A per-person line shows the category it was given, and {@link #PER_PERSON_CATEGORY} when it has none.
     */
    public static String categoryOf(final BudgetLine line, final SpendCategories categories) {
        if (line.isShared()) {
            return categories.label(line.getCategory(), line.getCategoryPart());
        }
        return (categories.get(line.getCategory()) == null) ? PER_PERSON_CATEGORY
                : categories.label(line.getCategory());
    }

    /**
     * The money to collect from the participants: (the per-person shared budget + the per-person extras) ×
     * people, plus what they are charged for lodging (the lodging REVENUE: per person, people × nights × the
     * nightly price + singles × nights × the single supplement; per room, rooms × nights × the room price). The
     * extras count whether they are paid during the trip or before it: the participants pay them either way.
     * Less the shared trip costs of every split line (owner, 2026-12-19): that is the bill of someone on a
     * scholarship or a leader whose trip the group covers, counted among the people but never collected. Without
     * it, the estimated trip total (which leaves those costs out) and this figure disagreed with the overall
     * figure by exactly that much.
     */
    public static long moneyToCollect(final TripBudget budget, final long lodgingRevenue) {
        return (budget.getPerPersonBudgetCents() + individualExtras(budget)) * budget.getPeople() + lodgingRevenue
                - coveredTripCents(budget);
    }

    /** The shared trip costs of every split line: what the group covers for the people those lines pay for. */
    public static long coveredTripCents(final TripBudget budget) {
        long sum = 0L;
        for (final BudgetLine line : budget.getLines()) {
            if (line.isSplit()) {
                sum += line.getSharedTripCents();
            }
        }
        return sum;
    }

    /** What a typed line costs the whole trip: a SHARED amount as is, an INDIVIDUAL per-person total × people. */
    public static long tripCents(final TripBudget budget, final BudgetLine line) {
        return line.isShared() ? line.getAmountCents() : line.totalCents(budget.getTripNights()) * budget.getPeople();
    }

    /**
     * What is actually paid to someone for a typed line: {@link #tripCents}, less the shared trip costs of a
     * split line (those are paid through the lines that list the coach, the guide and the lodging). The payment
     * tables, the estimated trip total and the expense report's budget use this; the per-person figures do not.
     */
    public static long payableCents(final TripBudget budget, final BudgetLine line) {
        return line.isShared() ? line.payableCents() : tripCents(budget, line);
    }

    /** The other items' total. */
    public static long otherTotal(final List<OtherItem> items) {
        long sum = 0L;
        for (final OtherItem item : items) {
            sum += item.cents();
        }
        return sum;
    }

    /** The largest single-room add-on across the lodging lines; 0 when none has one. */
    public static long maxSingleAddOn(final TripBudget budget,
            final Function<BudgetLodgingLine, LodgingFigures> figures) {
        long max = 0L;
        for (final BudgetLodgingLine line : budget.getLodging()) {
            max = Math.max(max, figures.apply(line).singleAddOn());
        }
        return max;
    }

    /** The estimated basic ground cost per person: (shared costs + lodging hotel cost) / people; 0 for nobody. */
    public static long estimatedGroundPerPerson(final TripBudget budget, final long lodgingCost) {
        return divide(sharedTotal(budget) + lodgingCost, budget.getPeople());
    }

    private static String lodgingPayee(final BudgetLodgingLine line,
            final Function<BudgetLodgingLine, String> defaultPayee) {
        if (line.getPayee() != null) {
            return line.getPayee();
        }
        final String hotel = defaultPayee.apply(line);
        return (hotel != null) ? hotel : bracketed(line.getLabel());
    }

    private static String bracketed(final String name) {
        return "[" + ((name == null) ? "unnamed" : name) + "]";
    }

    /** The grand "total to bring": every payee total. */
    public static long grandTotal(final List<PayeeTotal> payees) {
        long sum = 0L;
        for (final PayeeTotal payee : payees) {
            sum += payee.cents();
        }
        return sum;
    }

    private static void add(final Map<String, PayeeTotal> totals, final String payee, final long cents,
            final long fullCents, final String category) {
        if (payee == null || payee.isBlank()) {
            return;
        }
        final String name = payee.trim();
        final String key = name.toLowerCase(Locale.ROOT);
        final PayeeTotal before = totals.get(key);
        totals.put(key, (before == null) ? new PayeeTotal(name, 1, cents, category, fullCents)
                : new PayeeTotal(before.name(), before.items() + 1, before.cents() + cents,
                        withCategory(before.categories(), category), before.fullCents() + fullCents));
    }

    /** "Guide, Tips": the distinct categories of a payee's lines, in first-seen order. */
    private static String withCategory(final String categories, final String category) {
        for (final String seen : categories.split(", ")) {
            if (seen.equals(category)) {
                return categories;
            }
        }
        return categories + ", " + category;
    }

    /** {@code cents / ways} HALF_UP to the cent; 0 when {@code ways} is not positive. */
    static long divide(final long cents, final int ways) {
        if (ways <= 0) {
            return 0L;
        }
        return BigDecimal.valueOf(cents).divide(BigDecimal.valueOf(ways), 0, RoundingMode.HALF_UP).longValueExact();
    }
}
