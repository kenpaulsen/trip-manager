package org.paulsens.trip.action;

import java.math.BigDecimal;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/**
 * The store's money between what is stored (long cents) and what a form binds ({@code BigDecimal} dollars): exact
 * both ways, half up where a typed amount is finer than a cent, and never an overflow.
 */
public class StoreMoneyTest {

    @Test
    public void centsReadAsDollarsWithTwoDecimals() {
        assertEquals(StoreMoney.dollars(4200L), new BigDecimal("42.00"));
        assertEquals(StoreMoney.dollars(1495L), new BigDecimal("14.95"));
        assertEquals(StoreMoney.dollars(5L), new BigDecimal("0.05"));
        assertEquals(StoreMoney.dollars(0L), new BigDecimal("0.00"));
        assertEquals(StoreMoney.dollars(-965L), new BigDecimal("-9.65"));
        assertEquals(StoreMoney.dollars(100_000_000L).toPlainString(), "1000000.00");
        assertEquals(StoreMoney.dollars(4200L).scale(), 2, "a money input shows 42.00, never 42");
    }

    @Test
    public void dollarsReadAsCents() {
        assertEquals(StoreMoney.cents(new BigDecimal("42.00")), 4200L);
        assertEquals(StoreMoney.cents(new BigDecimal("42")), 4200L);
        assertEquals(StoreMoney.cents(new BigDecimal("14.95")), 1495L);
        assertEquals(StoreMoney.cents(new BigDecimal("0.01")), 1L);
        assertEquals(StoreMoney.cents(new BigDecimal("1E+2")), 10_000L);
        assertEquals(StoreMoney.cents(BigDecimal.ZERO), 0L);
        assertEquals(StoreMoney.cents(null), 0L, "an empty input is no amount");
    }

    /** A third decimal is rounded half up, away from zero for a negative amount, as money is everywhere here. */
    @Test
    public void anAmountFinerThanACentIsRoundedHalfUp() {
        assertEquals(StoreMoney.cents(new BigDecimal("14.954")), 1495L);
        assertEquals(StoreMoney.cents(new BigDecimal("14.955")), 1496L);
        assertEquals(StoreMoney.cents(new BigDecimal("14.9549999")), 1495L);
        assertEquals(StoreMoney.cents(new BigDecimal("0.005")), 1L);
        assertEquals(StoreMoney.cents(new BigDecimal("0.004")), 0L);
        assertEquals(StoreMoney.cents(new BigDecimal("-0.005")), -1L);
        assertEquals(StoreMoney.cents(new BigDecimal("-14.954")), -1495L);
    }

    @Test
    public void everyCentAmountSurvivesTheTripThroughDollars() {
        for (long cents = -2500L; cents <= 250_000L; cents += 7L) {
            assertEquals(StoreMoney.cents(StoreMoney.dollars(cents)), cents);
        }
        assertEquals(StoreMoney.cents(StoreMoney.dollars(99_999_999_999L)), 99_999_999_999L);
    }

    /** Far over every limit a caller checks, and still a long with room to add to. */
    @Test
    public void anAbsurdAmountSaturatesInsteadOfOverflowing() {
        final long limit = Long.MAX_VALUE / 4;
        assertEquals(StoreMoney.cents(new BigDecimal("1E+40")), limit);
        assertEquals(StoreMoney.cents(new BigDecimal("-1E+40")), -limit);
        assertEquals(StoreMoney.cents(new BigDecimal(Long.MAX_VALUE)), limit);
        assertEquals(StoreMoney.cents(BigDecimal.valueOf(limit, 2)), limit, "the limit itself is already too much");
        assertEquals(StoreMoney.cents(BigDecimal.valueOf(limit - 1, 2)), limit - 1);
        assertTrue(limit + limit > 0, "two saturated amounts still add up without wrapping");
    }
}
