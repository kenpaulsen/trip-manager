package org.paulsens.trip.store;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.store.TaxResult.LevelTax;
import org.paulsens.trip.store.TaxResult.LineTax;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Golden sales tax ({@code docs/store.md}, "Tax"): a rate is PARTS PER MILLION, the order's tax is rounded half up
 * once, and the cents are allocated to the lines and to the levels by largest remainder. Every figure here was
 * worked out by hand; the property test at the end holds the sums over a few thousand seeded orders.
 */
public class ManualTaxTest {

    private static final String JURISDICTION = "Texas state and local sales tax";
    private static final int RATE = 82_500;
    private static final List<TaxLevel> LEVELS = List.of(new TaxLevel("State", 62_500), new TaxLevel("Local", 20_000));
    private static final long SEED = 20_261_209L;
    private static final int ORDERS = 4000;

    private final ManualTax tax = new ManualTax();

    /** 2 x $42.00 + $18.00 + $14.95 at 8.25%: $116.95 owes 964.8375 cents, so $9.65. */
    @Test
    public void theGoldenOrderOwesNineSixtyFive() {
        final TaxResult result = tax.compute(input(at(RATE, LEVELS), line(TaxCategory.CLOTHING, 8400L),
                line(TaxCategory.GENERAL, 1800L), line(TaxCategory.BOOK, 1495L)));
        assertEquals(result, new TaxResult(965L, List.of(
                new LineTax(8400L, 0L, null, RATE, 693L),
                // 148.5 cents: the one cent the floors left over goes to the largest fraction.
                new LineTax(1800L, 0L, null, RATE, 149L),
                new LineTax(1495L, 0L, null, RATE, 123L)), JURISDICTION, RATE, List.of(
                new LevelTax("State", 62_500, 731L), new LevelTax("Local", 20_000, 234L))));
        assertEquals(11695L + result.taxCents(), 12660L, "the buyer pays $126.60");
    }

    @Test
    public void theOrderIsRoundedHalfUpOnce() {
        assertEquals(ManualTax.orderTaxCents(10_000L, 83_750), 838L, "837.5 cents is $8.38");
        assertEquals(ManualTax.orderTaxCents(1L, 500_000), 1L, "half a cent rounds up");
        assertEquals(ManualTax.orderTaxCents(1L, 499_999), 0L, "anything under half a cent rounds down");
        final TaxResult result = tax.compute(input(at(83_750, List.of()), line(TaxCategory.GENERAL, 10_000L)));
        assertEquals(result.taxCents(), 838L);
        assertEquals(result.lines(), List.of(new LineTax(10_000L, 0L, null, 83_750, 838L)));
        assertTrue(result.levels().isEmpty(), "a location that names no levels reports none");
    }

    @Test
    public void aSingleCentOwesNothing() {
        final TaxResult result = tax.compute(input(at(RATE, LEVELS), line(TaxCategory.GENERAL, 1L)));
        assertEquals(result.taxCents(), 0L);
        assertEquals(result.lines(), List.of(new LineTax(1L, 0L, null, RATE, 0L)));
        assertEquals(result.levels(), List.of(new LevelTax("State", 62_500, 0L), new LevelTax("Local", 20_000, 0L)));
    }

    /** 99 cents owe 8.1675, so 8; each line's share is 2.7225, and the two cents left go to the EARLIER lines. */
    @Test
    public void threeThirtyThreeCentLinesShareEightCentsThreeThreeTwo() {
        final TaxResult result = tax.compute(input(at(RATE, LEVELS), line(TaxCategory.GENERAL, 33L),
                line(TaxCategory.GENERAL, 33L), line(TaxCategory.GENERAL, 33L)));
        assertEquals(result.taxCents(), 8L);
        assertEquals(result.lines().stream().map(LineTax::taxCents).toList(), List.of(3L, 3L, 2L));
    }

    @Test
    public void aNonTaxableLineContributesNothingAndSaysWhy() {
        final TaxResult result = tax.compute(input(at(RATE, LEVELS), line(TaxCategory.GENERAL, 1000L),
                line(TaxCategory.NON_TAXABLE, 500L)));
        assertEquals(result.taxCents(), 83L, "82.5 cents on the $10.00 alone");
        assertEquals(result.lines(), List.of(new LineTax(1000L, 0L, null, RATE, 83L),
                new LineTax(0L, 500L, TaxResult.NON_TAXABLE, 0, 0L)));
    }

    @Test
    public void aLocationCannotMakeANonTaxableProductTaxable() {
        final TaxDestination eager = new TaxDestination("PK", JURISDICTION, RATE, LEVELS,
                Map.of(TaxCategory.NON_TAXABLE, Boolean.TRUE));
        final TaxResult result = tax.compute(input(eager, line(TaxCategory.NON_TAXABLE, 500L)));
        assertEquals(result.taxCents(), 0L);
        assertEquals(result.lines(), List.of(new LineTax(0L, 500L, TaxResult.NON_TAXABLE, 0, 0L)));
    }

    /** With clothing exempt, $18.00 + $14.95 owe 271.8375 cents: $2.72, as 149 + 123. */
    @Test
    public void aLocationMayExemptClothing() {
        final TaxDestination noClothingTax = new TaxDestination("PK", JURISDICTION, RATE, LEVELS,
                Map.of(TaxCategory.CLOTHING, Boolean.FALSE));
        final TaxResult result = tax.compute(input(noClothingTax, line(TaxCategory.CLOTHING, 8400L),
                line(TaxCategory.GENERAL, 1800L), line(TaxCategory.BOOK, 1495L)));
        assertEquals(result.taxCents(), 272L);
        assertEquals(result.lines(), List.of(
                new LineTax(0L, 8400L, TaxResult.CATEGORY_EXEMPT, 0, 0L),
                new LineTax(1800L, 0L, null, RATE, 149L),
                new LineTax(1495L, 0L, null, RATE, 123L)));
        assertEquals(result.levels(), List.of(new LevelTax("State", 62_500, 206L), new LevelTax("Local", 20_000, 66L)),
                "205.9375 + 65.9 cents: both levels get one of the two cents left over");
    }

    @Test
    public void aStoreThatDoesNotCollectExemptsEverything() {
        final TaxResult result = new NoTax().compute(input(at(RATE, LEVELS), line(TaxCategory.CLOTHING, 8400L),
                line(TaxCategory.GENERAL, 1800L)));
        assertEquals(result, new TaxResult(0L, List.of(
                new LineTax(0L, 8400L, TaxResult.NOT_COLLECTED, 0, 0L),
                new LineTax(0L, 1800L, TaxResult.NOT_COLLECTED, 0, 0L)), null, 0));
        assertTrue(result.levels().isEmpty());
    }

    @Test
    public void withNoDestinationNothingIsComputed() {
        final TaxResult result = tax.compute(input(null, line(TaxCategory.GENERAL, 1800L)));
        assertEquals(result.taxCents(), 0L);
        assertEquals(result.lines(), List.of(new LineTax(0L, 1800L, TaxResult.NO_DESTINATION, 0, 0L)));
        assertNull(result.jurisdictionLabel());
        assertEquals(result.ratePpm(), 0);
    }

    @Test
    public void levelsThatDoNotAddUpToTheRateAreIgnored() {
        final List<TaxLevel> short10 = List.of(new TaxLevel("State", 62_500), new TaxLevel("Local", 10_000));
        final TaxResult result = tax.compute(input(at(RATE, short10), line(TaxCategory.GENERAL, 11_695L)));
        assertEquals(result.taxCents(), 965L, "the rate is what the buyer is charged");
        assertTrue(result.levels().isEmpty());
        assertTrue(ManualTax.levelTaxes(11_695L, RATE, short10).isEmpty());
        assertTrue(ManualTax.levelTaxes(11_695L, RATE, null).isEmpty());
        assertTrue(ManualTax.levelTaxes(11_695L, RATE, List.of()).isEmpty());
    }

    @Test
    public void theLevelsOfAReportAddUpToTheOrdersTax() {
        assertEquals(ManualTax.levelTaxes(11_695L, RATE, LEVELS),
                List.of(new LevelTax("State", 62_500, 731L), new LevelTax("Local", 20_000, 234L)));
        assertEquals(ManualTax.levelTaxes(99L, RATE, List.of(new TaxLevel("County", RATE), new TaxLevel("City", 0))),
                List.of(new LevelTax("County", RATE, 8L), new LevelTax("City", 0, 0L)),
                "a level of nothing never receives a cent");
        assertEquals(ManualTax.levelTaxes(-500L, RATE, LEVELS),
                List.of(new LevelTax("State", 62_500, 0L), new LevelTax("Local", 20_000, 0L)),
                "a refund's negative taxable amount is no tax, not negative tax");
    }

    @Test
    public void aMillionDollarsAtTheCapDoesNotOverflow() {
        final long million = 100_000_000L;
        final TaxResult result = tax.compute(input(at(TaxRates.MAX_PPM, List.of()),
                line(TaxCategory.GENERAL, million)));
        assertEquals(result.taxCents(), 25_000_000L, "$250,000.00");
        assertEquals(result.lines(), List.of(new LineTax(million, 0L, null, TaxRates.MAX_PPM, 25_000_000L)));
        assertEquals(ManualTax.orderTaxCents(million, Integer.MAX_VALUE), 214_748_364_700L,
                "any int rate stays inside a long");
    }

    @Test
    public void nothingTaxableAndNoRateOweNothing() {
        assertEquals(ManualTax.orderTaxCents(0L, RATE), 0L);
        assertEquals(ManualTax.orderTaxCents(-100L, RATE), 0L);
        assertEquals(ManualTax.orderTaxCents(1000L, 0), 0L);
        assertEquals(ManualTax.orderTaxCents(1000L, -RATE), 0L);
        final TaxResult negativeRate = tax.compute(input(at(-RATE, List.of()), line(TaxCategory.GENERAL, 1000L)));
        assertEquals(negativeRate.taxCents(), 0L);
        assertEquals(negativeRate.ratePpm(), 0, "a negative rate reads as none");
        assertEquals(negativeRate.lines(), List.of(new LineTax(1000L, 0L, null, 0, 0L)));
        final TaxResult noLines = tax.compute(new TaxInput(null, at(RATE, LEVELS)));
        assertEquals(noLines.taxCents(), 0L);
        assertTrue(noLines.lines().isEmpty());
    }

    @Test
    public void aResultWithNoBreakdownHasEmptyLevelsNeverNull() {
        assertTrue(new TaxResult(0L, null, null, 0, null).lines().isEmpty());
        assertTrue(new TaxResult(0L, null, null, 0, null).levels().isEmpty());
        assertTrue(new TaxResult(0L, List.of(), null, 0).levels().isEmpty());
    }

    /**
     * Over a few thousand seeded orders: the lines' tax and the levels' tax ALWAYS add up to the order's, a line's
     * taxable and exempt parts are the line, an exempt line carries no tax, and no line is more than a cent away
     * from its exact share.
     */
    @Test
    public void lineAndLevelTaxesAlwaysAddUpToTheOrdersTax() {
        final Random random = new Random(SEED);
        for (int order = 0; order < ORDERS; order++) {
            final int rate = randomRate(random);
            final TaxDestination destination = new TaxDestination("PK", JURISDICTION, rate, split(rate, random),
                    randomOverrides(random));
            final TaxInput input = new TaxInput(randomLines(random), destination);
            final TaxResult result = tax.compute(input);
            final String what = "order " + order + " at " + rate + " ppm: " + input.lines();
            assertEquals(result.lines().size(), input.lines().size(), what);
            long taxable = 0L;
            long lineTax = 0L;
            for (int i = 0; i < result.lines().size(); i++) {
                final LineTax line = result.lines().get(i);
                final long amount = input.lines().get(i).amountCents();
                assertEquals(line.taxableCents() + line.exemptCents(), amount, what);
                // Wholly one or the other: a line with a reason is all exempt, one without is all taxable.
                assertEquals(line.exemptReason() == null ? line.exemptCents() : line.taxableCents(), 0L, what);
                final long floor = line.taxableCents() * rate / TaxRates.PPM;
                assertTrue(line.taxCents() == floor || line.taxCents() == floor + 1, what + " line " + i);
                assertTrue(line.taxableCents() > 0L || line.taxCents() == 0L, what + " line " + i);
                taxable += line.taxableCents();
                lineTax += line.taxCents();
            }
            assertEquals(result.taxCents(), ManualTax.orderTaxCents(taxable, rate), what);
            assertEquals(lineTax, result.taxCents(), what);
            assertEquals(result.levels().size(), destination.levels().size(), what);
            assertEquals(result.levels().stream().mapToLong(LevelTax::taxCents).sum(), result.taxCents(), what);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static TaxDestination at(final int ratePpm, final List<TaxLevel> levels) {
        return new TaxDestination("PK", JURISDICTION, ratePpm, levels, Map.of());
    }

    private static TaxInput.Line line(final TaxCategory category, final long cents) {
        return new TaxInput.Line(category, cents);
    }

    private static TaxInput input(final TaxDestination destination, final TaxInput.Line... lines) {
        return new TaxInput(List.of(lines), destination);
    }

    /** A real combined rate half the time, anything up to the cap otherwise. */
    private static int randomRate(final Random random) {
        final int[] real = {0, 62_500, 82_500, 83_750, 88_750, 63_125, 100_000, TaxRates.MAX_PPM};
        return random.nextBoolean() ? real[random.nextInt(real.length)] : random.nextInt(TaxRates.MAX_PPM + 1);
    }

    /** {@code rate} cut into one to three levels that add up to it. */
    private static List<TaxLevel> split(final int rate, final Random random) {
        final List<TaxLevel> levels = new ArrayList<>();
        int left = rate;
        for (int i = random.nextInt(3); i > 0; i--) {
            final int part = random.nextInt(left + 1);
            levels.add(new TaxLevel("Level " + i, part));
            left -= part;
        }
        levels.add(new TaxLevel("Rest", left));
        return levels;
    }

    private static Map<TaxCategory, Boolean> randomOverrides(final Random random) {
        final Map<TaxCategory, Boolean> overrides = new EnumMap<>(TaxCategory.class);
        for (final TaxCategory category : TaxCategory.values()) {
            if (random.nextInt(4) == 0) {
                overrides.put(category, random.nextBoolean());
            }
        }
        return overrides;
    }

    /** One to eight lines: a few cents, a usual price, or a large one, in any category. */
    private static List<TaxInput.Line> randomLines(final Random random) {
        final long[] ceilings = {5L, 100L, 20_000L, 5_000_000L};
        final TaxCategory[] categories = TaxCategory.values();
        final List<TaxInput.Line> lines = new ArrayList<>();
        for (int i = random.nextInt(8) + 1; i > 0; i--) {
            final long ceiling = ceilings[random.nextInt(ceilings.length)];
            lines.add(line(categories[random.nextInt(categories.length)], random.nextLong(ceiling + 1)));
        }
        return lines;
    }
}
