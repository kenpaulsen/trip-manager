package org.paulsens.trip.store;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxMode;

/**
 * The one place a cart is priced ({@code docs/store.md}, "The quote"). Pure: no store, no request, no clock but
 * the {@code now} handed in, so the same inputs give the same quote on a page, in REST, in checkout start and in
 * a golden test. The plug-in seams are called from here and nowhere else ({@link StoreModules}):
 * {@link InventoryModule#availability}, {@link FulfillmentModule#options} and {@link TaxCalculator#compute}.
 */
public final class StoreQuotes {

    /** Stock at or under this many is worth telling the buyer about ({@code LOW_STOCK}). */
    private static final int LOW_STOCK_AT = 5;

    private StoreQuotes() {
    }

    /**
     * Prices {@code lines} against the organization's catalog as it stands.
     *
     * <p>For each line, in cart order: find the variant among {@code products} (none: {@code UNKNOWN_ITEM});
     * the viewer must be allowed ({@link Viewer#maySee}), the product ACTIVE, the variant active, {@code now}
     * inside the product's order window, the inventory module willing, and the product's total quantity over
     * its buyable lines within its minimum and maximum per order. A line with a problem is listed and counts
     * for nothing; one whose product the viewer may not be shown (not visible to them, or a DRAFT) is listed
     * WITHOUT its product ({@link QuoteLine}). Then the order: no line is {@code EMPTY_CART}; the fulfillment
     * module's options must hold {@code pickupId} when one is given ({@code PICKUP_UNAVAILABLE}), and must not
     * be empty ({@code NO_PICKUP_LOCATION}). With a pickup chosen, or a store that collects no tax, the tax
     * calculator runs over the buyable lines and the quote's tax is final ({@code taxKnown}); with none chosen
     * and tax collected, tax is 0 and not final.
     *
     * <p>The lines are read through {@link CartCodec#normalize} first, so a cart that never was a cookie (a REST
     * body) is held to the cookie's rules: one line per variant, quantity 1 to 99, thirty lines.
     *
     * @param settings the organization's store settings; null reads as a store with every default.
     * @param products the organization's WHOLE catalog (every status): the caller reads it once from the cache.
     * @param lines    the cart, as {@link CartCodec#parse} read it.
     * @param pickupId the chosen pickup location's id, or null when the buyer has not chosen yet.
     * @param viewer   who is buying; never null ({@link Viewer#anonymous}).
     * @param now      the present in the STORE's zone ({@code StoreSettings.zone()}), which is what the order
     *                 windows are written in.
     * @return the quote; never null, and never an exception for anything a cart can hold.
     */
    public static Quote quote(final StoreSettings settings, final List<StoreProduct> products,
            final List<CartLine> lines, final String pickupId, final Viewer viewer, final LocalDateTime now) {
        final List<CartLine> cart = CartCodec.normalize(lines);
        if (cart.isEmpty()) {
            return Quote.none();
        }
        final String orgId = (settings == null) ? null : settings.getOrgId();
        final Viewer buyer = (viewer == null) ? Viewer.anonymous() : viewer;
        final Map<String, Match> catalog = variantsOf(products, orgId);
        final InventoryModule inventory = StoreModules.inventory(settings);
        final List<Draft> drafts = new ArrayList<>(cart.size());
        for (final CartLine line : cart) {
            drafts.add(check(line, catalog.get(line.variantId()), buyer, now, inventory, orgId));
        }
        addQuantityProblems(drafts);

        final List<QuoteProblem> orderProblems = new ArrayList<>();
        final FulfillmentOption chosen = chosenOption(
                StoreModules.fulfillment(settings).options(cart, settings), pickupId, orderProblems);

        final TaxMode taxMode = (settings == null) ? TaxMode.NONE : settings.taxModeInForce();
        // A store that collects nothing has a final tax (none) wherever it is picked up.
        final boolean taxKnown = taxMode == TaxMode.NONE || chosen != null;
        final List<Draft> buyable = drafts.stream().filter(Draft::ok).toList();
        final TaxResult tax = taxKnown ? taxOf(settings, buyable, chosen) : null;

        final long subtotalCents = buyable.stream().mapToLong(Draft::lineCents).sum();
        final long taxCents = (tax == null) ? 0L : tax.taxCents();
        // A pickup costs nothing, so the total is the goods and their tax; a shipping module's option brings a
        // cost of its own, and its slice gives the quote a line for it.
        return new Quote(drafts.stream().map(Draft::toLine).toList(), orderProblems, subtotalCents, taxCents,
                subtotalCents + taxCents, buyable.stream().mapToInt(Draft::qty).sum(),
                (chosen == null) ? null : chosen.pickup(), taxMode, taxKnown, earliestClose(buyable),
                (tax == null) ? List.of() : tax.levels());
    }

    // ------------------------------------------------------------------ the catalog

    /** A variant with its product. */
    private record Match(StoreProduct product, StoreVariant variant) {
    }

    /**
     * Every variant of the catalog by id. A product stamped with ANOTHER organization is left out: the caller
     * hands in one organization's catalog, and a mistake there must find nothing, not sell a neighbor's goods.
     */
    private static Map<String, Match> variantsOf(final List<StoreProduct> products, final String orgId) {
        final Map<String, Match> catalog = new HashMap<>();
        if (products == null) {
            return catalog;
        }
        for (final StoreProduct product : products) {
            if (product == null || product.getVariants() == null || foreign(product, orgId)) {
                continue;
            }
            for (final StoreVariant variant : product.getVariants()) {
                if (variant != null && variant.getVariantId() != null) {
                    catalog.putIfAbsent(variant.getVariantId(), new Match(product, variant));
                }
            }
        }
        return catalog;
    }

    private static boolean foreign(final StoreProduct product, final String orgId) {
        return orgId != null && product.getOrgId() != null && !orgId.equals(product.getOrgId());
    }

    // ------------------------------------------------------------------ one line

    /** A cart line while it is being checked: what {@link QuoteLine} holds, still open to change. */
    private static final class Draft {
        private final CartLine line;
        private final List<QuoteProblem> problems = new ArrayList<>();
        private final List<QuoteNotice> notices = new ArrayList<>();
        /** Null while the line's product is unknown or withheld from this viewer. */
        private StoreProduct product;
        private StoreVariant variant;
        private TaxResult.LineTax tax;

        private Draft(final CartLine line) {
            this.line = line;
        }

        private boolean ok() {
            return problems.isEmpty();
        }

        private int qty() {
            return line.qty();
        }

        private long unitCents() {
            return (variant == null) ? 0L : variant.getPriceCents();
        }

        private long lineCents() {
            return unitCents() * line.qty();
        }

        private void problem(final QuoteProblem.Code code, final Object detail) {
            problems.add(QuoteProblem.of(code, detail));
        }

        private Draft refused(final QuoteProblem.Code code) {
            problems.add(QuoteProblem.of(code));
            return this;
        }

        private QuoteLine toLine() {
            return new QuoteLine(line.variantId(), line.qty(), product, variant, unitCents(), lineCents(), tax,
                    problems, notices);
        }
    }

    private static Draft check(final CartLine line, final Match match, final Viewer viewer, final LocalDateTime now,
            final InventoryModule inventory, final String orgId) {
        final Draft draft = new Draft(line);
        if (match == null) {
            return draft.refused(QuoteProblem.Code.UNKNOWN_ITEM);
        }
        final StoreProduct product = match.product();
        // Asked before the product is put on the line: what the viewer may not be shown stays off the quote.
        if (!viewer.maySee(product)) {
            return draft.refused(QuoteProblem.Code.NOT_VISIBLE);
        }
        if (product.getStatus() == ProductStatus.DRAFT) {
            return draft.refused(QuoteProblem.Code.NOT_FOR_SALE);
        }
        draft.product = product;
        draft.variant = match.variant();
        if (product.getStatus() != ProductStatus.ACTIVE) {
            return draft.refused(QuoteProblem.Code.NOT_FOR_SALE);
        }
        if (!match.variant().isActive()) {
            draft.problem(QuoteProblem.Code.VARIANT_UNAVAILABLE, null);
        }
        addWindow(draft, product, now);
        if (draft.ok()) {
            addStock(draft, inventory.availability(orgId, product, match.variant(), line.qty()));
        }
        addProductNotices(draft, product);
        return draft;
    }

    /**
     * The order window, in the store's zone: open from {@code availableFrom}, closed from {@code availableUntil}
     * on (the edges {@code docs/checkout.md} gives a registration window). A window still open is a notice.
     */
    private static void addWindow(final Draft draft, final StoreProduct product, final LocalDateTime now) {
        final LocalDateTime from = product.getAvailableFrom();
        final LocalDateTime until = product.getAvailableUntil();
        if (now != null && from != null && now.isBefore(from)) {
            draft.problem(QuoteProblem.Code.NOT_OPEN_YET, from);
        }
        if (until == null) {
            return;
        }
        if (now != null && !now.isBefore(until)) {
            draft.problem(QuoteProblem.Code.ORDERING_CLOSED, until);
        } else {
            draft.notices.add(QuoteNotice.of(QuoteNotice.Code.ORDER_BY, until));
        }
    }

    private static void addStock(final Draft draft, final InventoryModule.Availability stock) {
        if (stock == null) {
            return;
        }
        if (!stock.available()) {
            draft.problem(QuoteProblem.Code.OUT_OF_STOCK, stock.remaining());
        } else if (stock.remaining() != null && stock.remaining() <= LOW_STOCK_AT) {
            draft.notices.add(QuoteNotice.of(QuoteNotice.Code.LOW_STOCK, stock.remaining()));
        }
    }

    private static void addProductNotices(final Draft draft, final StoreProduct product) {
        if (product.isFinalSale()) {
            draft.notices.add(QuoteNotice.of(QuoteNotice.Code.FINAL_SALE));
        }
        if (product.isTripGear()) {
            draft.notices.add(QuoteNotice.of(QuoteNotice.Code.TRIP_GEAR));
        }
        if (product.getPickupNote() != null) {
            // The organization's own words: the notice IS the note.
            draft.notices.add(QuoteNotice.of(QuoteNotice.Code.PICKUP_NOTE, product.getPickupNote()));
        }
    }

    /**
     * The product's minimum and maximum per order, held against its quantity over ALL its variants in the cart
     * (two sizes of one shirt are one product). Only lines that can otherwise be bought are counted and
     * flagged: a line the buyer has to remove anyway must not push a good one over the limit.
     */
    private static void addQuantityProblems(final List<Draft> drafts) {
        final List<Draft> buyable = drafts.stream().filter(Draft::ok).toList();
        final Map<String, Integer> perProduct = new HashMap<>();
        for (final Draft draft : buyable) {
            perProduct.merge(draft.product.getProductId(), draft.qty(), Integer::sum);
        }
        for (final Draft draft : buyable) {
            final int total = perProduct.get(draft.product.getProductId());
            final int min = draft.product.getMinPerOrder();
            final int max = draft.product.getMaxPerOrder();
            if (total < min) {
                draft.problem(QuoteProblem.Code.BELOW_MINIMUM, min);
            } else if (max > 0 && total > max) {
                draft.problem(QuoteProblem.Code.ABOVE_MAXIMUM, max);
            }
        }
    }

    // ------------------------------------------------------------------ the order

    /**
     * The fulfillment option the buyer named, or null with none named; what is wrong goes into {@code problems}.
     * Naming the store's only pickup location for a buyer who named none is the cart bean's job, not this one's.
     */
    private static FulfillmentOption chosenOption(final List<FulfillmentOption> options, final String pickupId,
            final List<QuoteProblem> problems) {
        if (options == null || options.isEmpty()) {
            problems.add(QuoteProblem.of(QuoteProblem.Code.NO_PICKUP_LOCATION));
            return null;
        }
        if (pickupId == null || pickupId.isBlank()) {
            return null;
        }
        final FulfillmentOption named = options.stream()
                .filter(option -> pickupId.equals(option.id())).findFirst().orElse(null);
        if (named == null) {
            problems.add(QuoteProblem.of(QuoteProblem.Code.PICKUP_UNAVAILABLE));
        }
        return named;
    }

    /** Taxes the buyable lines where {@code chosen} is handed over, and puts each line's share on its draft. */
    private static TaxResult taxOf(final StoreSettings settings, final List<Draft> buyable,
            final FulfillmentOption chosen) {
        final TaxResult tax = StoreModules.tax(settings).compute(new TaxInput(
                buyable.stream().map(StoreQuotes::taxLine).toList(),
                (chosen == null) ? null : chosen.taxDestination()));
        for (int i = 0; i < buyable.size() && i < tax.lines().size(); i++) {
            buyable.get(i).tax = tax.lines().get(i);
        }
        return tax;
    }

    private static TaxInput.Line taxLine(final Draft draft) {
        return new TaxInput.Line(draft.product.getTaxCategory(), draft.lineCents());
    }

    /** The earliest "order by" among the lines that can be bought; null when none of them closes. */
    private static LocalDateTime earliestClose(final List<Draft> buyable) {
        return buyable.stream().map(draft -> draft.product.getAvailableUntil()).filter(Objects::nonNull)
                .min(LocalDateTime::compareTo).orElse(null);
    }
}
