package org.paulsens.trip.store;

import java.util.List;

/**
 * What a {@link TaxCalculator} answers: the order's tax and how it divides over the lines. The lines are index
 * for index the input's, each split into a taxable and an exempt part that add up to the line, and their tax
 * adds up to {@link #taxCents} EXACTLY (the calculator allocates the rounded order total; it never rounds each
 * line and hopes). An order line stores these figures as they are ({@code OrderLine}).
 *
 * @param taxCents          the order's tax.
 * @param lines             one per input line, in order.
 * @param jurisdictionLabel who the tax is for; null when none was computed.
 * @param ratePpm           the combined rate applied, in parts per million; 0 when none.
 * @param levels            the order's tax by level of the rate (state, local), adding up to {@code taxCents}
 *                          exactly; empty when the destination names no levels, or names levels that do not add
 *                          up to its rate.
 */
public record TaxResult(long taxCents, List<LineTax> lines, String jurisdictionLabel, int ratePpm,
        List<LevelTax> levels) {

    /** {@link LineTax#exemptReason}: the store collects no sales tax. */
    public static final String NOT_COLLECTED = "NOT_COLLECTED";
    /** {@link LineTax#exemptReason}: where the sale is taxed is not known yet, so nothing is computed. */
    public static final String NO_DESTINATION = "NO_DESTINATION";
    /** {@link LineTax#exemptReason}: the line's category is not taxed at this destination. */
    public static final String CATEGORY_EXEMPT = "CATEGORY_EXEMPT";
    /** {@link LineTax#exemptReason}: the product itself is not taxable ({@code TaxCategory.NON_TAXABLE}). */
    public static final String NON_TAXABLE = "NON_TAXABLE";

    public TaxResult {
        lines = (lines == null) ? List.of() : List.copyOf(lines);
        levels = (levels == null) ? List.of() : List.copyOf(levels);
    }

    /** A result with no breakdown by level: the shape every calculator answered before levels were reported. */
    public TaxResult(final long taxCents, final List<LineTax> lines, final String jurisdictionLabel,
            final int ratePpm) {
        this(taxCents, lines, jurisdictionLabel, ratePpm, List.of());
    }

    /**
     * One line's share.
     *
     * @param taxableCents the part of the line the rate applied to.
     * @param exemptCents  the part it did not; with {@code taxableCents}, the whole line.
     * @param exemptReason why the exempt part was not taxed: one of this class's codes, stored as written and
     *                     worded by whoever displays it; null when nothing was exempt.
     * @param ratePpm      the rate applied to the taxable part, in parts per million.
     * @param taxCents     the line's allocated tax.
     */
    public record LineTax(long taxableCents, long exemptCents, String exemptReason, int ratePpm, long taxCents) {
    }

    /**
     * One level's share of the order's tax ("State" 6.25%), for the tax report.
     *
     * @param label    the level as the store's admin named it.
     * @param ppm      the level's rate in parts per million.
     * @param taxCents the level's allocated tax.
     */
    public record LevelTax(String label, int ppm, long taxCents) {
    }

    /** No tax on anything: every line wholly exempt for {@code reason}. */
    public static TaxResult untaxed(final TaxInput input, final String reason) {
        return new TaxResult(0L, input.lines().stream()
                .map(line -> new LineTax(0L, line.amountCents(), reason, 0, 0L)).toList(), null, 0);
    }
}
