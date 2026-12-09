package org.paulsens.trip.store;

import java.math.BigDecimal;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

/**
 * A tax rate between what is stored (whole parts per million) and what a person types or reads (a percent with up
 * to four decimals): exact both ways, refused and never rounded, and written the same everywhere.
 */
public class TaxRatesTest {

    @Test
    public void aRateReadsAsItsPercentWithNoTrailingZeros() {
        assertEquals(TaxRates.percentText(82_500), "8.25");
        assertEquals(TaxRates.percentText(83_750), "8.375");
        assertEquals(TaxRates.percentText(63_125), "6.3125");
        assertEquals(TaxRates.percentText(100_000), "10", "never 1E+1");
        assertEquals(TaxRates.percentText(200_000), "20");
        assertEquals(TaxRates.percentText(TaxRates.MAX_PPM), "25");
        assertEquals(TaxRates.percentText(70_000), "7");
        assertEquals(TaxRates.percentText(1), "0.0001");
        assertEquals(TaxRates.percentText(0), "0");
    }

    @Test
    public void thePercentAFormBindsIsExact() {
        assertEquals(TaxRates.percent(82_500), new BigDecimal("8.25"));
        assertEquals(TaxRates.percent(83_750), new BigDecimal("8.375"));
        assertEquals(TaxRates.percent(63_125), new BigDecimal("6.3125"));
        assertEquals(TaxRates.percent(100_000), new BigDecimal("10"));
        assertEquals(TaxRates.percent(100_000).scale(), 0);
        assertEquals(TaxRates.percent(0).signum(), 0);
    }

    @Test
    public void aTypedPercentBecomesPartsPerMillion() {
        assertEquals(TaxRates.ppm(new BigDecimal("8.25")), Integer.valueOf(82_500));
        assertEquals(TaxRates.ppm(new BigDecimal("8.2500")), Integer.valueOf(82_500), "trailing zeros are fine");
        assertEquals(TaxRates.ppm(new BigDecimal("8.250000000")), Integer.valueOf(82_500));
        assertEquals(TaxRates.ppm(new BigDecimal("8.375")), Integer.valueOf(83_750));
        assertEquals(TaxRates.ppm(new BigDecimal("6.3125")), Integer.valueOf(63_125));
        assertEquals(TaxRates.ppm(new BigDecimal("0.0001")), Integer.valueOf(1));
        assertEquals(TaxRates.ppm(new BigDecimal("10")), Integer.valueOf(100_000));
        assertEquals(TaxRates.ppm(new BigDecimal("1E+1")), Integer.valueOf(100_000));
        assertEquals(TaxRates.ppm(BigDecimal.ZERO), Integer.valueOf(0));
        assertEquals(TaxRates.ppm(new BigDecimal("0.00")), Integer.valueOf(0));
    }

    /** A store must never charge a rate nobody entered: five decimals are refused, not rounded to four. */
    @Test
    public void aPercentFinerThanFourDecimalsIsRefusedNeverRounded() {
        assertNull(TaxRates.ppm(new BigDecimal("8.37501")));
        assertNull(TaxRates.ppm(new BigDecimal("8.25001")));
        assertNull(TaxRates.ppm(new BigDecimal("0.00001")));
        assertNull(TaxRates.ppm(new BigDecimal("0.00009")));
    }

    @Test
    public void theCapIsTwentyFivePercent() {
        assertEquals(TaxRates.MAX_PPM, 250_000);
        assertEquals(TaxRates.ppm(new BigDecimal("25")), Integer.valueOf(TaxRates.MAX_PPM));
        assertEquals(TaxRates.ppm(new BigDecimal("25.0000")), Integer.valueOf(TaxRates.MAX_PPM));
        assertNull(TaxRates.ppm(new BigDecimal("25.0001")));
        assertNull(TaxRates.ppm(new BigDecimal("825")), "8.25 typed without its point");
        assertNull(TaxRates.ppm(new BigDecimal("1E+30")));
    }

    @Test
    public void aMissingOrNegativePercentIsNoRate() {
        assertNull(TaxRates.ppm(null));
        assertNull(TaxRates.ppm(new BigDecimal("-0.0001")));
        assertNull(TaxRates.ppm(new BigDecimal("-8.25")));
    }

    @Test
    public void everyRateSurvivesTheTripThroughItsPercent() {
        for (int ppm = 0; ppm <= TaxRates.MAX_PPM; ppm += 7) {
            assertEquals(TaxRates.ppm(TaxRates.percent(ppm)), Integer.valueOf(ppm));
            assertEquals(TaxRates.ppm(new BigDecimal(TaxRates.percentText(ppm))), Integer.valueOf(ppm));
        }
    }
}
