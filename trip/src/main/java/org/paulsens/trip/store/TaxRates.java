package org.paulsens.trip.store;

import java.math.BigDecimal;

/**
 * A sales tax rate as it is stored and as it is read. A rate is a whole number of PARTS PER MILLION of the
 * taxable amount ({@code 82500} is 8.25%), so a percent with up to four decimals is exact: real combined US rates
 * run to three (8.375%, 8.875%) and a few to four (6.3125%). Basis points, the first unit, could not hold them,
 * and a store must never charge a rate nobody entered.
 *
 * <p>This is the ONE spelling of "a rate as percent text": every page, mail, ledger line and file shows a rate
 * through {@link #percentText}, with no trailing zeros and a dot in every language (it is a figure on a tax
 * record, like a CSV's). The percent sign and the words around it belong to whoever shows it: bundle text takes
 * the answer as an argument. {@code BigDecimal} appears only here, at the boundary with what a person types or
 * reads; the tax arithmetic itself is {@code long} ({@link ManualTax}).
 */
public final class TaxRates {

    /** What a rate is a part of: {@code taxable x ratePpm / PPM} is the tax. */
    public static final long PPM = 1_000_000L;
    /** The most decimals a percent may carry and still be a whole number of parts per million. */
    public static final int PERCENT_DECIMALS = 4;
    /**
     * The highest rate accepted, 25%. No US combined sales tax rate comes near it, so anything above is a typing
     * mistake (825 for 8.25), and the bound keeps the arithmetic far inside a {@code long}.
     */
    public static final int MAX_PPM = 250_000;

    private TaxRates() {
    }

    /** A rate as the percent a form binds: {@code 82500} is 8.25, {@code 83750} is 8.375, {@code 100000} is 10. */
    public static BigDecimal percent(final int ratePpm) {
        final BigDecimal percent = BigDecimal.valueOf(ratePpm, PERCENT_DECIMALS).stripTrailingZeros();
        // Stripping 10.0000 leaves 1E+1, which would print as an exponent on a form.
        return percent.scale() < 0 ? percent.setScale(0) : percent;
    }

    /** A rate as percent text with no trailing zeros and no sign: "8.25", "8.375", "6.3125", "10", "0". */
    public static String percentText(final int ratePpm) {
        return percent(ratePpm).toPlainString();
    }

    /**
     * A typed percent as parts per million, or null when it cannot be a rate: missing, negative, over
     * {@link #MAX_PPM}, or finer than four decimals. Refused, never rounded. Trailing zeros are fine (8.2500).
     */
    public static Integer ppm(final BigDecimal percent) {
        if (percent == null || percent.signum() < 0) {
            return null;
        }
        final BigDecimal ppm = percent.movePointRight(PERCENT_DECIMALS).stripTrailingZeros();
        if (ppm.scale() > 0 || ppm.compareTo(BigDecimal.valueOf(MAX_PPM)) > 0) {
            return null;
        }
        return ppm.intValueExact();
    }
}
