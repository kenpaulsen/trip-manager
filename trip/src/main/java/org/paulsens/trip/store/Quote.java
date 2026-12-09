package org.paulsens.trip.store;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.TaxMode;

/**
 * THE price of a cart ({@link StoreQuotes#quote}): what the cart panel, the cart page, the checkout page and the
 * REST quote all show, and what checkout start snapshots onto the pending order. Request-scoped by design (it
 * holds catalog copies) and deliberately not {@code Serializable}: a page keeps the cart TEXT and the total it
 * showed, and asks again.
 *
 * <p>The amounts cover the lines that can be bought ({@link QuoteLine#ok}); a line with a problem counts for
 * nothing, and the quote is not {@link #payable} while any problem stands, so a total is never charged that
 * includes, or silently leaves out, something the buyer still sees in the cart.
 *
 * @param lines         the cart's lines in cart order, problem lines included.
 * @param problems      what is wrong with the order as a whole; empty for nothing.
 * @param subtotalCents the buyable lines before tax.
 * @param taxCents      their tax; 0 while {@code taxKnown} is false.
 * @param totalCents    {@code subtotalCents + taxCents}.
 * @param itemCount     the quantities of the buyable lines added up.
 * @param pickup        the chosen pickup location as an order would snapshot it; null until one is chosen.
 * @param taxMode       the calculator that produced {@code taxCents}.
 * @param taxKnown      whether {@code taxCents} is final: false while the store collects tax and no pickup
 *                      location is chosen yet (the cart then says tax is worked out at checkout).
 * @param closesAt      the earliest "order by" among the lines, in the store's zone; null when none closes.
 * @param taxLevels     {@code taxCents} by level of the pickup location's rate (state, local), adding up to it
 *                      exactly; empty when the location names no levels, and while the tax is not final.
 */
public record Quote(List<QuoteLine> lines, List<QuoteProblem> problems, long subtotalCents, long taxCents,
        long totalCents, int itemCount, PickupSnapshot pickup, TaxMode taxMode, boolean taxKnown,
        LocalDateTime closesAt, List<TaxResult.LevelTax> taxLevels) {

    private static final Quote NO_LINES = new Quote(List.of(), List.of(QuoteProblem.of(QuoteProblem.Code.EMPTY_CART)),
            0L, 0L, 0L, 0, null, TaxMode.NONE, true, null);

    public Quote {
        lines = (lines == null) ? List.of() : List.copyOf(lines);
        problems = (problems == null) ? List.of() : List.copyOf(problems);
        taxMode = (taxMode == null) ? TaxMode.NONE : taxMode;
        taxLevels = (taxLevels == null) ? List.of() : List.copyOf(taxLevels);
    }

    /** A quote with no tax by level: the shape the quote had before levels were reported. */
    public Quote(final List<QuoteLine> lines, final List<QuoteProblem> problems, final long subtotalCents,
            final long taxCents, final long totalCents, final int itemCount, final PickupSnapshot pickup,
            final TaxMode taxMode, final boolean taxKnown, final LocalDateTime closesAt) {
        this(lines, problems, subtotalCents, taxCents, totalCents, itemCount, pickup, taxMode, taxKnown, closesAt,
                List.of());
    }

    /** The quote of a cart with nothing in it. Not "empty": a name EL reads as its operator. */
    public static Quote none() {
        return NO_LINES;
    }

    public boolean hasLines() {
        return !lines.isEmpty();
    }

    /** Whether anything is wrong, with the order or with any line. */
    public boolean hasProblems() {
        return !problems.isEmpty() || lines.stream().anyMatch(line -> !line.ok());
    }

    /** Whether Pay may start: lines, no problem anywhere, and the tax final. */
    public boolean payable() {
        return !lines.isEmpty() && !hasProblems() && taxKnown;
    }

    /** Whether the store collects tax on this order: a tax line is shown, even at $0.00. */
    public boolean taxed() {
        return taxMode != TaxMode.NONE;
    }

    /** This quote with one more order-level problem: how a bean adds what the pure code cannot know. */
    public Quote withProblem(final QuoteProblem problem) {
        final List<QuoteProblem> all = new ArrayList<>(problems);
        all.add(problem);
        return new Quote(lines, all, subtotalCents, taxCents, totalCents, itemCount, pickup, taxMode, taxKnown,
                closesAt, taxLevels);
    }
}
