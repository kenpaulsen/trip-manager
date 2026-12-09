package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.store.StoreIds;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * The variant grid ({@code docs/store.md}, "The variant grid"): a product's variants are every combination of its
 * options' values, and a change of the options keeps the id, price, SKU and active flag of every combination that
 * survives, because a cart line and an order name a variant by its id alone.
 */
public class StoreVariantGridTest {

    private static StoreProduct blank() {
        final StoreProduct product = StoreProduct.builder().orgId("org").title("Mug").build();
        StoreVariantGrid.ensureOne(product);
        return product;
    }

    /** A product sold in S and M, each with a price, a SKU and its own active flag. */
    private static StoreProduct sized() {
        final StoreProduct product = blank();
        assertNull(StoreVariantGrid.addOption(product, "Size", "S\nM"));
        final StoreVariant small = product.getVariants().get(0);
        small.setPriceCents(1000L);
        small.setCompareAtCents(1500L);
        small.setSku("MUG-S");
        small.setBarcode("0001");
        small.setPictureIndex(1);
        final StoreVariant medium = product.getVariants().get(1);
        medium.setPriceCents(1200L);
        medium.setSku("MUG-M");
        medium.setActive(false);
        return product;
    }

    private static List<String> labels(final StoreProduct product) {
        return product.getVariants().stream().map(StoreVariant::getOptionLabel).toList();
    }

    private static List<String> ids(final StoreProduct product) {
        return product.getVariants().stream().map(StoreVariant::getVariantId).toList();
    }

    private static StoreVariant labeled(final StoreProduct product, final String label) {
        return product.getVariants().stream().filter(variant -> label.equals(variant.getOptionLabel())).findFirst()
                .orElseThrow();
    }

    private static String numbered(final int count) {
        return IntStream.rangeClosed(1, count).mapToObj(n -> "v" + n).collect(Collectors.joining(","));
    }

    // ------------------------------------------------------------------ the default variant

    @Test
    public void aProductWithoutOptionsHasExactlyOneDefaultVariant() {
        final StoreProduct product = blank();
        assertEquals(product.getVariants().size(), 1);
        final StoreVariant only = product.getVariants().get(0);
        assertTrue(StoreIds.isId(only.getVariantId()), "the default variant has a real id");
        assertTrue(only.getOptionValues().isEmpty());
        assertEquals(only.getPriceCents(), 0L);
        assertTrue(only.isActive());

        StoreVariantGrid.ensureOne(product);
        assertEquals(product.getVariants().size(), 1, "a product that has a variant is left alone");
        assertSame(product.getVariants().get(0), only);
    }

    @Test
    public void aProductWithOptionsButNoVariantsGetsItsWholeGrid() {
        final StoreProduct product = StoreProduct.builder().orgId("org")
                .options(List.of(ProductOption.builder().name("Size").values(List.of("S", "M")).build(),
                        ProductOption.builder().name("Color").values(List.of("Red", "Blue")).build()))
                .build();
        StoreVariantGrid.ensureOne(product);
        assertEquals(labels(product), List.of("S / Red", "S / Blue", "M / Red", "M / Blue"),
                "every combination, the first option changing slowest");
    }

    // ------------------------------------------------------------------ adding an option

    @Test
    public void theFirstOptionKeepsTheDefaultVariantOnItsFirstValueAndCopiesItForTheOthers() {
        final StoreProduct product = blank();
        final StoreVariant only = product.getVariants().get(0);
        only.setPriceCents(1800L);
        only.setCompareAtCents(2000L);
        only.setSku("MUG");
        only.setBarcode("123");
        only.setWeightGrams(300);
        only.setPictureIndex(2);

        assertNull(StoreVariantGrid.addOption(product, " Size ", "S, M\nL,S"));
        assertEquals(product.getOptions().get(0).getName(), "Size", "the name is trimmed");
        assertEquals(product.getOptions().get(0).getValues(), List.of("S", "M", "L"), "each value once, as typed");
        assertEquals(labels(product), List.of("S", "M", "L"));
        assertSame(product.getVariants().get(0), only, "the variant there was is the first value's, whole");
        assertEquals(only.getSku(), "MUG");
        for (final StoreVariant copy : product.getVariants().subList(1, 3)) {
            assertNotEquals(copy.getVariantId(), only.getVariantId());
            assertTrue(StoreIds.isId(copy.getVariantId()));
            assertEquals(copy.getPriceCents(), 1800L, "a copy takes the price");
            assertEquals(copy.getCompareAtCents(), Long.valueOf(2000L));
            assertEquals(copy.getWeightGrams(), Integer.valueOf(300));
            assertEquals(copy.getPictureIndex(), Integer.valueOf(2));
            assertNull(copy.getSku(), "a SKU names one item, so a copy has none");
            assertNull(copy.getBarcode());
            assertTrue(copy.isActive());
        }
        assertEquals(Set.copyOf(ids(product)).size(), 3, "every variant has its own id");
    }

    @Test
    public void aSecondOptionKeepsEveryIdPriceSkuAndActiveFlagOnItsFirstValue() {
        final StoreProduct product = sized();
        final List<String> before = ids(product);

        assertNull(StoreVariantGrid.addOption(product, "Color", "Navy\nGray"));
        assertEquals(labels(product), List.of("S / Navy", "S / Gray", "M / Navy", "M / Gray"));
        final StoreVariant smallNavy = labeled(product, "S / Navy");
        assertEquals(smallNavy.getVariantId(), before.get(0));
        assertEquals(smallNavy.getPriceCents(), 1000L);
        assertEquals(smallNavy.getCompareAtCents(), Long.valueOf(1500L));
        assertEquals(smallNavy.getSku(), "MUG-S");
        assertEquals(smallNavy.getBarcode(), "0001");
        assertTrue(smallNavy.isActive());
        final StoreVariant mediumNavy = labeled(product, "M / Navy");
        assertEquals(mediumNavy.getVariantId(), before.get(1));
        assertEquals(mediumNavy.getPriceCents(), 1200L);
        assertEquals(mediumNavy.getSku(), "MUG-M");
        assertFalse(mediumNavy.isActive(), "a combination that was not sold stays not sold");

        final StoreVariant mediumGray = labeled(product, "M / Gray");
        assertFalse(before.contains(mediumGray.getVariantId()), "a new combination is a new variant");
        assertEquals(mediumGray.getPriceCents(), 1200L, "at the price of the variant it was copied from");
        assertFalse(mediumGray.isActive(), "and as sold, or not, as that one");
        assertNull(mediumGray.getSku());
        assertEquals(labeled(product, "S / Gray").getPictureIndex(), Integer.valueOf(1));
    }

    // ------------------------------------------------------------------ removing an option

    @Test
    public void removingAnOptionKeepsTheFirstVariantOfEachGroupThatCollapses() {
        final StoreProduct product = sized();
        assertNull(StoreVariantGrid.addOption(product, "Color", "Navy\nGray"));
        final StoreVariant smallNavy = labeled(product, "S / Navy");
        final StoreVariant mediumNavy = labeled(product, "M / Navy");
        labeled(product, "S / Gray").setPriceCents(9900L);

        assertNull(StoreVariantGrid.removeOption(product, 1));
        assertEquals(product.getOptions().size(), 1);
        assertEquals(labels(product), List.of("S", "M"));
        assertSame(product.getVariants().get(0), smallNavy);
        assertSame(product.getVariants().get(1), mediumNavy);
        assertEquals(smallNavy.getPriceCents(), 1000L, "the survivor's own price, not the collapsed one's");
        assertEquals(smallNavy.getSku(), "MUG-S");
        assertFalse(mediumNavy.isActive());
    }

    @Test
    public void removingTheFirstOfTwoOptionsKeepsTheVariantsOfItsFirstValue() {
        final StoreProduct product = sized();
        assertNull(StoreVariantGrid.addOption(product, "Color", "Navy\nGray"));
        final StoreVariant smallNavy = labeled(product, "S / Navy");
        final StoreVariant smallGray = labeled(product, "S / Gray");

        assertNull(StoreVariantGrid.removeOption(product, 0));
        assertEquals(product.getOptions().get(0).getName(), "Color");
        assertEquals(labels(product), List.of("Navy", "Gray"));
        assertSame(product.getVariants().get(0), smallNavy);
        assertSame(product.getVariants().get(1), smallGray);
    }

    @Test
    public void removingTheLastOptionLeavesTheOneDefaultVariantWithTheFirstId() {
        final StoreProduct product = sized();
        final String first = ids(product).get(0);

        assertNull(StoreVariantGrid.removeOption(product, 0));
        assertTrue(product.getOptions().isEmpty());
        assertEquals(product.getVariants().size(), 1);
        assertEquals(product.getVariants().get(0).getVariantId(), first);
        assertEquals(product.getVariants().get(0).getSku(), "MUG-S");
        assertTrue(product.getVariants().get(0).getOptionValues().isEmpty());
    }

    @Test
    public void anOptionThatIsNotThereIsRefusedWithASentence() {
        final StoreProduct product = sized();
        final String gone = Text.get("feedback.storeProducts.optionGone");
        assertEquals(StoreVariantGrid.removeOption(product, 1), gone);
        assertEquals(StoreVariantGrid.removeOption(product, -1), gone);
        assertEquals(StoreVariantGrid.updateOption(product, 4, "Size", "S"), gone);
        assertEquals(StoreVariantGrid.updateOption(product, -1, "Size", "S"), gone);
        assertEquals(StoreVariantGrid.renameValue(product, 3, "S", "Small"), gone);
        assertEquals(StoreVariantGrid.renameValue(product, -1, "S", "Small"), gone);
        assertEquals(StoreVariantGrid.setSwatch(product, 2, "S", "#fff"), gone);
        assertEquals(StoreVariantGrid.setSwatch(product, -1, "S", "#fff"), gone);
        assertEquals(labels(product), List.of("S", "M"), "and nothing changed");
    }

    // ------------------------------------------------------------------ changing an option's values

    @Test
    public void changingTheValuesKeepsEveryCombinationStillListedAndPricesANewOneAtTheFirstPrice() {
        final StoreProduct product = sized();
        final List<String> before = ids(product);
        assertNull(StoreVariantGrid.setSwatch(product, 0, "S", "#AABBCC"));
        assertNull(StoreVariantGrid.setSwatch(product, 0, "M", "#123"));

        assertNull(StoreVariantGrid.updateOption(product, 0, "Fit", "L\nS"));
        assertEquals(product.getOptions().get(0).getName(), "Fit");
        assertEquals(labels(product), List.of("L", "S"));
        final StoreVariant small = labeled(product, "S");
        assertEquals(small.getVariantId(), before.get(0), "S is still listed: the same variant");
        assertEquals(small.getSku(), "MUG-S");
        final StoreVariant large = labeled(product, "L");
        assertFalse(before.contains(large.getVariantId()));
        assertEquals(large.getPriceCents(), 1000L, "a value nobody sold before starts at the product's first price");
        assertTrue(large.isActive());
        assertNull(large.getSku());
        assertEquals(product.getOptions().get(0).getSwatches(), Map.of("S", "#aabbcc"),
                "a swatch stays with a value that is still listed and goes with one that is not");
    }

    @Test
    public void respellingAValueLosesNothing() {
        final StoreProduct product = sized();
        final List<String> before = ids(product);
        assertNull(StoreVariantGrid.setSwatch(product, 0, "S", "#1f2a44"));

        assertNull(StoreVariantGrid.renameValue(product, 0, "S", " Small "));
        assertEquals(product.getOptions().get(0).getValues(), List.of("Small", "M"));
        assertEquals(labels(product), List.of("Small", "M"));
        assertEquals(ids(product), before);
        assertEquals(labeled(product, "Small").getSku(), "MUG-S");
        assertEquals(product.getOptions().get(0).swatchOf("Small"), "#1f2a44", "its swatch follows it");
        assertNull(product.getOptions().get(0).swatchOf("S"));

        assertNull(StoreVariantGrid.renameValue(product, 0, "M", "M"), "a value may be respelled as itself");
        assertEquals(StoreVariantGrid.renameValue(product, 0, "XL", "Huge"),
                Text.get("feedback.storeProducts.optionValueGone"));
        assertEquals(StoreVariantGrid.renameValue(product, 0, "M", "Small"),
                Text.get("feedback.storeProducts.optionValueDuplicate"));
        final String tooLong = Text.get("feedback.storeProducts.optionValueTooLong", StoreVariantGrid.MAX_VALUE);
        assertEquals(StoreVariantGrid.renameValue(product, 0, "M", "  "), tooLong);
        assertEquals(StoreVariantGrid.renameValue(product, 0, "M", null), tooLong);
        assertEquals(StoreVariantGrid.renameValue(product, 0, "M", "x".repeat(StoreVariantGrid.MAX_VALUE + 1)),
                tooLong);
        assertEquals(labels(product), List.of("Small", "M"), "a refusal changes nothing");
    }

    @Test
    public void aSwatchIsAHexColorOrNothing() {
        final StoreProduct product = sized();
        final ProductOption size = product.getOptions().get(0);
        assertNull(StoreVariantGrid.setSwatch(product, 0, "S", " #1F2A44 "));
        assertEquals(size.swatchOf("S"), "#1f2a44", "stored trimmed and in lowercase");
        final String invalid = Text.get("feedback.storeProducts.swatchInvalid");
        assertEquals(StoreVariantGrid.setSwatch(product, 0, "S", "red"), invalid);
        assertEquals(StoreVariantGrid.setSwatch(product, 0, "S", "#12"), invalid);
        assertEquals(StoreVariantGrid.setSwatch(product, 0, "S", "#fff;background:url(x)"), invalid,
                "it goes into a style attribute, so nothing looser than a hex color");
        assertEquals(size.swatchOf("S"), "#1f2a44", "a refused color leaves the one there was");
        assertEquals(StoreVariantGrid.setSwatch(product, 0, "XL", "#fff"),
                Text.get("feedback.storeProducts.optionValueGone"));
        assertNull(StoreVariantGrid.setSwatch(product, 0, "S", " "));
        assertNull(size.swatchOf("S"), "a blank color makes it a text pill again");
        assertNull(StoreVariantGrid.setSwatch(product, 0, "M", null));
    }

    // ------------------------------------------------------------------ what is refused

    @Test
    public void anOptionNeedsANameOfItsOwnAndValues() {
        final StoreProduct product = sized();
        assertEquals(StoreVariantGrid.addOption(product, " ", "a,b"),
                Text.get("feedback.storeProducts.optionNameNeeded"));
        assertEquals(StoreVariantGrid.addOption(product, null, "a,b"),
                Text.get("feedback.storeProducts.optionNameNeeded"));
        assertEquals(StoreVariantGrid.addOption(product, "n".repeat(StoreVariantGrid.MAX_NAME + 1), "a,b"),
                Text.get("feedback.storeProducts.optionNameTooLong", StoreVariantGrid.MAX_NAME));
        assertEquals(StoreVariantGrid.addOption(product, "size", "a,b"),
                Text.get("feedback.storeProducts.optionDuplicate", "size"), "names are compared without case");
        assertEquals(StoreVariantGrid.addOption(product, "Color", " \n, "),
                Text.get("feedback.storeProducts.optionValuesNeeded"));
        assertEquals(StoreVariantGrid.addOption(product, "Color", null),
                Text.get("feedback.storeProducts.optionValuesNeeded"));
        assertEquals(StoreVariantGrid.addOption(product, "Color", numbered(StoreVariantGrid.MAX_VALUES + 1)),
                Text.get("feedback.storeProducts.tooManyValues", StoreVariantGrid.MAX_VALUES));
        assertEquals(StoreVariantGrid.addOption(product, "Color", "x".repeat(StoreVariantGrid.MAX_VALUE + 1)),
                Text.get("feedback.storeProducts.optionValueTooLong", StoreVariantGrid.MAX_VALUE));
        assertNull(StoreVariantGrid.updateOption(product, 0, "SIZE", "S\nM"), "an option may keep its own name");
        assertEquals(StoreVariantGrid.updateOption(product, 0, "Size", ""),
                Text.get("feedback.storeProducts.optionValuesNeeded"));
        assertEquals(product.getOptions().size(), 1, "no refusal added an option");
        assertEquals(labels(product), List.of("S", "M"));
    }

    @Test
    public void aProductTakesThreeOptionsAndNoFourth() {
        final StoreProduct product = blank();
        assertNull(StoreVariantGrid.addOption(product, "Size", "S,M"));
        assertNull(StoreVariantGrid.addOption(product, "Color", "Red,Blue"));
        assertNull(StoreVariantGrid.addOption(product, "Fit", "Slim,Wide"));
        assertEquals(product.getVariants().size(), 8);
        final List<String> before = ids(product);

        assertEquals(StoreVariantGrid.addOption(product, "Fabric", "Cotton,Wool"),
                Text.get("feedback.storeProducts.tooManyOptions", StoreProduct.MAX_OPTIONS));
        assertEquals(product.getOptions().size(), StoreProduct.MAX_OPTIONS);
        assertEquals(ids(product), before);
    }

    @Test
    public void moreCombinationsThanTheCapAreRefusedAndChangeNothing() {
        final StoreProduct product = blank();
        assertNull(StoreVariantGrid.addOption(product, "A", numbered(20)));
        assertNull(StoreVariantGrid.addOption(product, "B", numbered(10)));
        assertEquals(product.getVariants().size(), StoreProduct.MAX_VARIANTS, "200 combinations are allowed");
        final List<String> before = new ArrayList<>(ids(product));

        assertEquals(StoreVariantGrid.addOption(product, "C", "x,y"),
                Text.get("feedback.storeProducts.tooManyVariants", 400L, StoreProduct.MAX_VARIANTS));
        assertEquals(StoreVariantGrid.updateOption(product, 1, "B", numbered(11)),
                Text.get("feedback.storeProducts.tooManyVariants", 220L, StoreProduct.MAX_VARIANTS));
        assertEquals(product.getOptions().size(), 2);
        assertEquals(product.getOptions().get(1).getValues().size(), 10);
        assertEquals(ids(product), before, "a refused change leaves the grid as it was");
    }
}
