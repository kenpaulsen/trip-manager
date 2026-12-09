package org.paulsens.trip.store;

import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;

/**
 * The calculator of a store whose admin entered a rate per pickup location ({@code TaxMode.MANUAL}).
 *
 * <p>The rule ({@code ManualTaxTest} is its golden test):
 * <ul>
 *   <li>No destination: {@link TaxResult#untaxed} with {@link TaxResult#NO_DESTINATION}.</li>
 *   <li>A line is taxable in full when its category is not {@code NON_TAXABLE} and the destination taxes that
 *       category ({@link TaxDestination#taxes}); else it is exempt in full, with
 *       {@link TaxResult#NON_TAXABLE} or {@link TaxResult#CATEGORY_EXEMPT}. A destination's override cannot make
 *       a {@code NON_TAXABLE} product taxable: that category says the product is never taxed.</li>
 *   <li>The ORDER's tax is the taxable total times the rate, rounded half up to a cent, once.</li>
 *   <li>That total is then allocated to the taxable lines by largest remainder (each line's exact share rounded
 *       down, the leftover cents going to the largest fractional parts, ties to the earlier line), so the lines
 *       add up to the order exactly and a refund of one line reverses a figure the order really held.</li>
 *   <li>When the destination's levels add up to its rate, the same total is allocated to the levels the same
 *       way ({@link #levelTaxes}); levels that do not add up are ignored, never "corrected": the rate is what
 *       the buyer is charged.</li>
 * </ul>
 *
 * <p>All in {@code long} cents and parts per million ({@link TaxRates}); no floating point, so the same order
 * gives the same cents on every JVM. The one product that could overflow is cents times rate: a $1,000,000.00
 * order (1e8 cents) at the highest rate the settings accept ({@link TaxRates#MAX_PPM}) is 2.5e13, and at ANY
 * {@code int} rate at most 2.2e17, against a {@code long}'s 9.2e18.
 */
public final class ManualTax implements TaxCalculator {

    private static final long SCALE = TaxRates.PPM;

    @Override
    public TaxResult compute(final TaxInput input) {
        final TaxDestination destination = input.destination();
        if (destination == null) {
            return TaxResult.untaxed(input, TaxResult.NO_DESTINATION);
        }
        final int ratePpm = Math.max(0, destination.ratePpm());
        final List<TaxInput.Line> lines = input.lines();
        final String[] exemptReasons = new String[lines.size()];
        final long[] exactShares = new long[lines.size()];
        long taxableCents = 0L;
        for (int i = 0; i < lines.size(); i++) {
            exemptReasons[i] = exemptReason(lines.get(i).category(), destination);
            if (exemptReasons[i] == null) {
                final long amount = Math.max(0L, lines.get(i).amountCents());
                exactShares[i] = amount * ratePpm;
                taxableCents += amount;
            }
        }
        final long orderTax = orderTaxCents(taxableCents, ratePpm);
        final long[] lineTax = allocate(orderTax, exactShares);
        final List<TaxResult.LineTax> answered = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            final long amount = lines.get(i).amountCents();
            answered.add(exemptReasons[i] == null
                    ? new TaxResult.LineTax(amount, 0L, null, ratePpm, lineTax[i])
                    : new TaxResult.LineTax(0L, amount, exemptReasons[i], 0, 0L));
        }
        return new TaxResult(orderTax, answered, destination.jurisdictionLabel(), ratePpm,
                levelTaxes(taxableCents, ratePpm, destination.levels()));
    }

    /**
     * The tax on {@code taxableCents} at {@code ratePpm} (parts per million: 82500 is 8.25%): rounded half up to
     * a cent, once for the order. $100.00 at 83750 is 837.5 cents exactly, so $8.38.
     */
    public static long orderTaxCents(final long taxableCents, final int ratePpm) {
        if (taxableCents <= 0L || ratePpm <= 0) {
            return 0L;
        }
        return (taxableCents * ratePpm + SCALE / 2) / SCALE;
    }

    /**
     * The tax on {@code taxableCents} at {@code ratePpm}, by level: each level's exact share rounded down and the
     * leftover cents handed to the largest fractional parts (ties to the earlier level), so the levels add up to
     * {@link #orderTaxCents} exactly. Empty when there are no levels or they do not add up to {@code ratePpm}.
     * Public for the tax report, which holds an order's taxable amount, rate and levels and nothing else.
     */
    public static List<TaxResult.LevelTax> levelTaxes(final long taxableCents, final int ratePpm,
            final List<TaxLevel> levels) {
        if (levels == null || levels.isEmpty() || levels.stream().mapToLong(TaxLevel::getPpm).sum() != ratePpm) {
            return List.of();
        }
        final long base = Math.max(0L, taxableCents);
        final long[] exactShares = new long[levels.size()];
        for (int i = 0; i < exactShares.length; i++) {
            exactShares[i] = base * levels.get(i).getPpm();
        }
        final long[] levelTax = allocate(orderTaxCents(base, ratePpm), exactShares);
        final List<TaxResult.LevelTax> answered = new ArrayList<>(exactShares.length);
        for (int i = 0; i < exactShares.length; i++) {
            answered.add(new TaxResult.LevelTax(levels.get(i).getLabel(), levels.get(i).getPpm(), levelTax[i]));
        }
        return List.copyOf(answered);
    }

    /** Why a line of {@code category} is not taxed at {@code destination}; null when it is taxed. */
    private static String exemptReason(final TaxCategory category, final TaxDestination destination) {
        if (category == TaxCategory.NON_TAXABLE) {
            return TaxResult.NON_TAXABLE;
        }
        return destination.taxes(category) ? null : TaxResult.CATEGORY_EXEMPT;
    }

    /**
     * Largest remainder. {@code exactShares[i]} is share {@code i} in millionths of a cent (cents times parts
     * per million) and together they are the unrounded total; each share is rounded down to whole cents, and
     * the cents still missing from {@code totalCents} go one each to the largest fractional parts, the earlier
     * share winning a tie. A share of nothing never receives a cent.
     */
    private static long[] allocate(final long totalCents, final long[] exactShares) {
        final long[] cents = new long[exactShares.length];
        final long[] remainders = new long[exactShares.length];
        long leftover = totalCents;
        for (int i = 0; i < exactShares.length; i++) {
            cents[i] = exactShares[i] / SCALE;
            remainders[i] = exactShares[i] % SCALE;
            leftover -= cents[i];
        }
        // At most one cent per share with a fractional part is ever missing, so each pass hands out one.
        int next = largest(remainders);
        while (leftover > 0 && next >= 0) {
            cents[next]++;
            remainders[next] = 0L;
            leftover--;
            next = largest(remainders);
        }
        return cents;
    }

    /** The index of the largest positive remainder, the first of equals; -1 when none is left. */
    private static int largest(final long[] remainders) {
        int best = -1;
        for (int i = 0; i < remainders.length; i++) {
            if (remainders[i] > 0L && (best < 0 || remainders[i] > remainders[best])) {
                best = i;
            }
        }
        return best;
    }
}
