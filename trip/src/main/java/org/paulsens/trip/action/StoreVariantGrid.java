package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.store.StoreIds;

/**
 * A product's options and the variant grid they span, as the editor's draft changes them
 * ({@code StoreProductCommands}). The variants of a product are EVERY combination of its options' values, in the
 * options' order (the first option changes slowest); a product without options has exactly one variant.
 *
 * <p>Carts and orders name a variant by its id, so a change of the options must not mint new ids for what is
 * still the same thing. Every change here says, per option of the NEW grid, which option of the old grid it was
 * ({@code from}, -1 for a new one), and each new combination looks for an old variant that agrees with it on all
 * of those:
 *
 * <ul>
 *   <li>the first combination to find one takes that variant WHOLE: its id, price, compare-at price, SKU,
 *       barcode, size, picture and active flag;</li>
 *   <li>a later combination that finds only an already taken one (an option was added, so one old variant now
 *       has several successors) is a COPY of it under a new id: the price, size, picture and active flag, but
 *       not the SKU or barcode, which name one item;</li>
 *   <li>a combination that finds none (a value nobody sold before) is a new variant at the product's first
 *       price, sold.</li>
 * </ul>
 *
 * So adding an option keeps every existing id on the new option's FIRST value, removing one keeps the first
 * variant of each group that collapses, and editing a list of values keeps every combination that is still
 * listed. Each method answers null when it changed the draft, else the whole sentence saying why it did not.
 */
final class StoreVariantGrid {

    static final int MAX_NAME = 40;
    static final int MAX_VALUE = 40;
    static final int MAX_VALUES = 30;

    private static final Pattern SEPARATORS = Pattern.compile("[\\r\\n,]+");
    /** The only color tokens a swatch takes: they go into a style attribute, so nothing looser. */
    private static final Pattern HEX_COLOR = Pattern.compile("#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})");

    private StoreVariantGrid() {
    }

    /** A product always has a variant to price: one with no variant gets its grid (or its single variant). */
    static void ensureOne(final StoreProduct product) {
        if (product.getVariants().isEmpty()) {
            regrid(product, product.getOptions(), identity(product.getOptions().size()));
        }
    }

    static String addOption(final StoreProduct product, final String name, final String values) {
        final List<ProductOption> options = new ArrayList<>(product.getOptions());
        if (options.size() >= StoreProduct.MAX_OPTIONS) {
            return Text.get("feedback.storeProducts.tooManyOptions", StoreProduct.MAX_OPTIONS);
        }
        final List<String> listed = valuesOf(values);
        final String problem = optionProblem(options, -1, name, listed);
        if (problem != null) {
            return problem;
        }
        final int[] from = identity(options.size() + 1);
        from[options.size()] = -1;
        options.add(ProductOption.builder().name(name.trim()).values(listed).build());
        return regrid(product, options, from);
    }

    static String removeOption(final StoreProduct product, final int index) {
        final List<ProductOption> options = new ArrayList<>(product.getOptions());
        if (index < 0 || index >= options.size()) {
            return Text.get("feedback.storeProducts.optionGone");
        }
        options.remove(index);
        final int[] from = new int[options.size()];
        for (int j = 0; j < from.length; j++) {
            from[j] = j < index ? j : j + 1;
        }
        return regrid(product, options, from);
    }

    static String updateOption(final StoreProduct product, final int index, final String name,
            final String values) {
        final List<ProductOption> options = new ArrayList<>(product.getOptions());
        if (index < 0 || index >= options.size()) {
            return Text.get("feedback.storeProducts.optionGone");
        }
        final List<String> listed = valuesOf(values);
        final String problem = optionProblem(options, index, name, listed);
        if (problem != null) {
            return problem;
        }
        final Map<String, String> swatches = new LinkedHashMap<>(options.get(index).getSwatches());
        swatches.keySet().retainAll(listed);
        options.set(index, ProductOption.builder().name(name.trim()).values(listed).swatches(swatches).build());
        return regrid(product, options, identity(options.size()));
    }

    static String renameValue(final StoreProduct product, final int index, final String from, final String to) {
        if (index < 0 || index >= product.getOptions().size()) {
            return Text.get("feedback.storeProducts.optionGone");
        }
        final ProductOption option = product.getOptions().get(index);
        final String renamed = (to == null) ? "" : to.trim();
        final int at = option.getValues().indexOf(from);
        if (at < 0) {
            return Text.get("feedback.storeProducts.optionValueGone");
        }
        if (renamed.isEmpty() || renamed.length() > MAX_VALUE) {
            return Text.get("feedback.storeProducts.optionValueTooLong", MAX_VALUE);
        }
        if (!renamed.equals(from) && option.getValues().contains(renamed)) {
            return Text.get("feedback.storeProducts.optionValueDuplicate");
        }
        option.getValues().set(at, renamed);
        final String swatch = option.getSwatches().remove(from);
        if (swatch != null) {
            option.getSwatches().put(renamed, swatch);
        }
        product.getVariants().stream()
                .filter(variant -> index < variant.getOptionValues().size()
                        && from.equals(variant.getOptionValues().get(index)))
                .forEach(variant -> variant.getOptionValues().set(index, renamed));
        return null;
    }

    static String setSwatch(final StoreProduct product, final int index, final String value, final String color) {
        if (index < 0 || index >= product.getOptions().size()) {
            return Text.get("feedback.storeProducts.optionGone");
        }
        final ProductOption option = product.getOptions().get(index);
        if (!option.getValues().contains(value)) {
            return Text.get("feedback.storeProducts.optionValueGone");
        }
        final String token = (color == null) ? "" : color.trim();
        if (token.isEmpty()) {
            option.getSwatches().remove(value);
            return null;
        }
        if (!HEX_COLOR.matcher(token).matches()) {
            return Text.get("feedback.storeProducts.swatchInvalid");
        }
        option.getSwatches().put(value, token.toLowerCase(Locale.ROOT));
        return null;
    }

    // ------------------------------------------------------------------ the grid

    /**
     * Replaces the product's options and regenerates its variants as the class comment says, or answers why not
     * (too many combinations) and changes nothing.
     */
    private static String regrid(final StoreProduct product, final List<ProductOption> options, final int[] from) {
        final long count = options.stream().mapToLong(option -> option.getValues().size())
                .reduce(1L, (a, b) -> a * b);
        if (count > StoreProduct.MAX_VARIANTS) {
            return Text.get("feedback.storeProducts.tooManyVariants", count, StoreProduct.MAX_VARIANTS);
        }
        final List<StoreVariant> old = product.getVariants();
        final long firstPrice = old.isEmpty() ? 0L : old.get(0).getPriceCents();
        final Set<StoreVariant> taken = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<StoreVariant> grid = new ArrayList<>();
        for (final List<String> combination : combinations(options)) {
            grid.add(variantFor(combination, likeOf(old, combination, from, taken), taken, firstPrice));
        }
        product.setOptions(new ArrayList<>(options));
        product.setVariants(grid);
        return null;
    }

    private static StoreVariant variantFor(final List<String> combination, final StoreVariant like,
            final Set<StoreVariant> taken, final long firstPrice) {
        if (like == null) {
            return StoreVariant.builder().variantId(StoreIds.newId()).optionValues(combination)
                    .priceCents(firstPrice).build();
        }
        if (taken.add(like)) {
            // The same variant under its new combination: everything a cart, an order or a SKU list knows stays.
            like.setOptionValues(new ArrayList<>(combination));
            return like;
        }
        return StoreVariant.builder().variantId(StoreIds.newId()).optionValues(combination)
                .priceCents(like.getPriceCents()).compareAtCents(like.getCompareAtCents())
                .weightGrams(like.getWeightGrams()).lengthMm(like.getLengthMm()).widthMm(like.getWidthMm())
                .heightMm(like.getHeightMm()).pictureIndex(like.getPictureIndex()).active(like.isActive()).build();
    }

    /** The old variant a new combination continues: one not taken yet if there is one, else any that agrees. */
    private static StoreVariant likeOf(final List<StoreVariant> old, final List<String> combination,
            final int[] from, final Set<StoreVariant> taken) {
        StoreVariant agreeing = null;
        for (final StoreVariant variant : old) {
            if (agrees(variant, combination, from)) {
                if (!taken.contains(variant)) {
                    return variant;
                }
                agreeing = (agreeing == null) ? variant : agreeing;
            }
        }
        return agreeing;
    }

    private static boolean agrees(final StoreVariant variant, final List<String> combination, final int[] from) {
        final List<String> had = variant.getOptionValues();
        for (int j = 0; j < combination.size(); j++) {
            if (from[j] >= 0 && (from[j] >= had.size() || !combination.get(j).equals(had.get(from[j])))) {
                return false;
            }
        }
        return true;
    }

    /** Every combination of the options' values, the first option changing slowest; one empty one for none. */
    private static List<List<String>> combinations(final List<ProductOption> options) {
        List<List<String>> all = List.of(List.of());
        for (final ProductOption option : options) {
            final List<List<String>> longer = new ArrayList<>();
            for (final List<String> head : all) {
                for (final String value : option.getValues()) {
                    final List<String> one = new ArrayList<>(head);
                    one.add(value);
                    longer.add(one);
                }
            }
            all = longer;
        }
        return all;
    }

    private static int[] identity(final int size) {
        final int[] from = new int[size];
        for (int j = 0; j < size; j++) {
            from[j] = j;
        }
        return from;
    }

    // ------------------------------------------------------------------ what was typed

    /** The values typed into the option form: one per line or comma, trimmed, each once, in the order typed. */
    private static List<String> valuesOf(final String typed) {
        final Set<String> values = new LinkedHashSet<>();
        for (final String piece : SEPARATORS.split(typed == null ? "" : typed)) {
            if (!piece.isBlank()) {
                values.add(piece.trim());
            }
        }
        return new ArrayList<>(values);
    }

    /** Why an option cannot be named and listed so, or null; {@code self} is its own index (-1 for a new one). */
    private static String optionProblem(final List<ProductOption> options, final int self, final String name,
            final List<String> listed) {
        final String clean = (name == null) ? "" : name.trim();
        if (clean.isEmpty()) {
            return Text.get("feedback.storeProducts.optionNameNeeded");
        }
        if (clean.length() > MAX_NAME) {
            return Text.get("feedback.storeProducts.optionNameTooLong", MAX_NAME);
        }
        for (int j = 0; j < options.size(); j++) {
            if (j != self && clean.equalsIgnoreCase(options.get(j).getName())) {
                return Text.get("feedback.storeProducts.optionDuplicate", clean);
            }
        }
        if (listed.isEmpty()) {
            return Text.get("feedback.storeProducts.optionValuesNeeded");
        }
        if (listed.size() > MAX_VALUES) {
            return Text.get("feedback.storeProducts.tooManyValues", MAX_VALUES);
        }
        return listed.stream().anyMatch(value -> value.length() > MAX_VALUE)
                ? Text.get("feedback.storeProducts.optionValueTooLong", MAX_VALUE) : null;
    }
}
