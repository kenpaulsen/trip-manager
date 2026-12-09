package org.paulsens.trip.action;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The store's number conversions between what is stored and what a form binds: long cents and {@code BigDecimal}
 * dollars (a money {@code p:inputNumber}'s own type, so no binary fraction ever touches a price). Half up, as
 * everywhere money is rounded here. A tax rate and the percent a person types are {@code store/TaxRates}.
 */
final class StoreMoney {

    /** Anything at or past this many cents is "too much" to every check, and still fits a long with room. */
    private static final BigDecimal LIMIT = BigDecimal.valueOf(Long.MAX_VALUE / 4);

    private StoreMoney() {
    }

    /** Cents as dollars with two decimals: 4200 is 42.00. */
    static BigDecimal dollars(final long cents) {
        return BigDecimal.valueOf(cents, 2);
    }

    /**
     * Dollars as cents, half up; 0 for null. An absurd amount comes back as a number far over every limit
     * instead of overflowing, so the caller's range check refuses it like any other.
     */
    static long cents(final BigDecimal dollars) {
        if (dollars == null) {
            return 0L;
        }
        final BigDecimal cents = dollars.movePointRight(2).setScale(0, RoundingMode.HALF_UP);
        return cents.abs().compareTo(LIMIT) >= 0 ? LIMIT.longValue() * cents.signum() : cents.longValue();
    }
}
