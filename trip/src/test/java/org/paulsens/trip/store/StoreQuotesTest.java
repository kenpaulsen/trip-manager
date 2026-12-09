package org.paulsens.trip.store;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.QuoteProblem.Code;
import org.paulsens.trip.store.TaxResult.LevelTax;
import org.paulsens.trip.store.TaxResult.LineTax;
import org.testng.annotations.Test;

import static org.paulsens.trip.store.GoldenStore.ARCHIVED;
import static org.paulsens.trip.store.GoldenStore.CANDLE;
import static org.paulsens.trip.store.GoldenStore.CARDS;
import static org.paulsens.trip.store.GoldenStore.DESK;
import static org.paulsens.trip.store.GoldenStore.DRAFT;
import static org.paulsens.trip.store.GoldenStore.HOODIE_M;
import static org.paulsens.trip.store.GoldenStore.HOODIE_S;
import static org.paulsens.trip.store.GoldenStore.HOODIE_UNTIL;
import static org.paulsens.trip.store.GoldenStore.HOODIE_X;
import static org.paulsens.trip.store.GoldenStore.JOURNAL;
import static org.paulsens.trip.store.GoldenStore.MUG;
import static org.paulsens.trip.store.GoldenStore.NOW;
import static org.paulsens.trip.store.GoldenStore.NOWHERE;
import static org.paulsens.trip.store.GoldenStore.PREORDER;
import static org.paulsens.trip.store.GoldenStore.PREORDER_FROM;
import static org.paulsens.trip.store.GoldenStore.PREORDER_UNTIL;
import static org.paulsens.trip.store.GoldenStore.RATE_PPM;
import static org.paulsens.trip.store.GoldenStore.RETIRED_DESK;
import static org.paulsens.trip.store.GoldenStore.ROSARY;
import static org.paulsens.trip.store.GoldenStore.SHIRT;
import static org.paulsens.trip.store.GoldenStore.catalog;
import static org.paulsens.trip.store.GoldenStore.line;
import static org.paulsens.trip.store.GoldenStore.member;
import static org.paulsens.trip.store.GoldenStore.productOf;
import static org.paulsens.trip.store.GoldenStore.settings;
import static org.paulsens.trip.store.GoldenStore.traveler;
import static org.paulsens.trip.store.GoldenStore.variantOf;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * Golden quotes of the {@link GoldenStore}: THE price of a cart, to the cent and line for line, and every
 * {@link QuoteProblem} code raised by exactly the situation {@code docs/store.md} names for it.
 */
public class StoreQuotesTest {

    private static final List<QuoteNotice> HOODIE_NOTICES = List.of(
            QuoteNotice.of(QuoteNotice.Code.ORDER_BY, HOODIE_UNTIL), QuoteNotice.of(QuoteNotice.Code.FINAL_SALE),
            QuoteNotice.of(QuoteNotice.Code.PICKUP_NOTE, "Handed out at the airport"));

    /** 2 hoodies, a rosary and a journal picked up at the Welcome Desk: $116.95 + $9.65 = $126.60. */
    @Test
    public void theGoldenCartIsPricedToTheCent() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(HOODIE_M, 2), line(ROSARY, 1), line(JOURNAL, 1));
        assertEquals(quote.lines(), List.of(
                new QuoteLine(HOODIE_M, 2, productOf(HOODIE_M), variantOf(HOODIE_M), 4200L, 8400L,
                        new LineTax(8400L, 0L, null, RATE_PPM, 693L), List.of(), HOODIE_NOTICES),
                new QuoteLine(ROSARY, 1, productOf(ROSARY), variantOf(ROSARY), 1800L, 1800L,
                        new LineTax(1800L, 0L, null, RATE_PPM, 149L), List.of(), List.of()),
                new QuoteLine(JOURNAL, 1, productOf(JOURNAL), variantOf(JOURNAL), 1495L, 1495L,
                        new LineTax(1495L, 0L, null, RATE_PPM, 123L), List.of(), List.of())));
        assertTrue(quote.problems().isEmpty());
        assertEquals(quote.subtotalCents(), 11_695L);
        assertEquals(quote.taxCents(), 965L);
        assertEquals(quote.totalCents(), 12_660L);
        assertEquals(quote.itemCount(), 4);
        assertEquals(quote.pickup(), PickupSnapshot.of(GoldenStore.desk()));
        assertEquals(quote.taxMode(), TaxMode.MANUAL);
        assertEquals(quote.closesAt(), HOODIE_UNTIL);
        assertEquals(quote.taxLevels(), List.of(new LevelTax("State", GoldenStore.STATE_PPM, 731L),
                new LevelTax("Local", GoldenStore.LOCAL_PPM, 234L)));
        assertTrue(quote.taxKnown());
        assertTrue(quote.taxed());
        assertTrue(quote.hasLines());
        assertFalse(quote.hasProblems());
        assertTrue(quote.payable());
    }

    @Test
    public void aCartWithNothingInItIsTheQuoteOfNothing() {
        for (final List<CartLine> nothing : Arrays.asList(null, List.<CartLine>of(),
                List.of(line(ROSARY, 0), line("not an id", 2)))) {
            final Quote quote = StoreQuotes.quote(settings(), catalog(), nothing, DESK, Viewer.anonymous(), NOW);
            assertSame(quote, Quote.none());
        }
        final Quote none = Quote.none();
        assertEquals(codes(none.problems()), List.of(Code.EMPTY_CART));
        assertFalse(none.hasLines());
        assertTrue(none.hasProblems());
        assertTrue(none.taxKnown(), "nothing owes nothing, finally");
        assertFalse(none.taxed());
        assertFalse(none.payable());
        assertEquals(none.totalCents(), 0L);
        assertEquals(none.itemCount(), 0);
        assertNull(none.pickup());
        assertNull(none.closesAt());
    }

    // ------------------------------------------------------------------ every line problem

    @Test
    public void aVariantTheCatalogDoesNotHoldIsAnUnknownItem() {
        assertWithheld(quoteAt(DESK, traveler(), line(NOWHERE, 2)).lines().get(0), NOWHERE, 2, Code.UNKNOWN_ITEM);
        assertWithheld(StoreQuotes.quote(settings(), null, List.of(line(ROSARY, 1)), DESK, traveler(), NOW)
                .lines().get(0), ROSARY, 1, Code.UNKNOWN_ITEM);
    }

    /** A catalog handed in by mistake must find nothing, never sell a neighbor's goods. */
    @Test
    public void aProductStampedWithAnotherOrganizationIsAnUnknownItem() {
        final List<StoreProduct> mixed = new ArrayList<>(catalog());
        mixed.replaceAll(StoreQuotesTest::movedNextDoorWhenRosary);
        mixed.add(null);
        final Quote quote = StoreQuotes.quote(settings(), mixed, List.of(line(ROSARY, 1), line(JOURNAL, 1)), DESK,
                Viewer.anonymous(), NOW);
        assertWithheld(quote.lines().get(0), ROSARY, 1, Code.UNKNOWN_ITEM);
        assertTrue(quote.lines().get(1).ok());
        assertEquals(quote.subtotalCents(), 1495L);
    }

    @Test
    public void aProductThatIsNotActiveIsNotForSale() {
        final QuoteLine archived = quoteAt(DESK, Viewer.anonymous(), line(ARCHIVED, 1)).lines().get(0);
        assertEquals(codes(archived.problems()), List.of(Code.NOT_FOR_SALE));
        assertTrue(archived.known(), "an archived product the viewer may see keeps its title");
        assertEquals(archived.product().getTitle(), "Last Year's Calendar");
        assertNull(archived.tax());
        assertFalse(archived.ok());
    }

    /** A DRAFT was never announced: its line says "not for sale" and nothing else about it. */
    @Test
    public void aDraftIsNotForSaleAndIsWithheld() {
        assertWithheld(quoteAt(DESK, traveler(), line(DRAFT, 3)).lines().get(0), DRAFT, 3, Code.NOT_FOR_SALE);
    }

    @Test
    public void aProductTheViewerMayNotSeeIsNotVisibleAndIsWithheld() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(MUG, 1), line(SHIRT, 2));
        assertWithheld(quote.lines().get(0), MUG, 1, Code.NOT_VISIBLE);
        assertWithheld(quote.lines().get(1), SHIRT, 2, Code.NOT_VISIBLE);
        assertEquals(quote.totalCents(), 0L);
        assertNull(quote.closesAt());
        // Not visible is asked before the status: a hidden draft is "not visible", so its status does not leak.
        final List<StoreProduct> hiddenDraft = catalog();
        hiddenDraft.forEach(product -> product.setVisibility(ProductVisibility.SIGNED_IN));
        assertWithheld(StoreQuotes.quote(settings(), hiddenDraft, List.of(line(DRAFT, 1)), DESK, Viewer.anonymous(),
                NOW).lines().get(0), DRAFT, 1, Code.NOT_VISIBLE);
    }

    @Test
    public void aVariantTheStoreDoesNotSellIsUnavailable() {
        final QuoteLine line = quoteAt(DESK, Viewer.anonymous(), line(HOODIE_X, 1)).lines().get(0);
        assertEquals(line.problems(), List.of(QuoteProblem.of(Code.VARIANT_UNAVAILABLE)));
        assertTrue(line.known());
        assertEquals(line.notices(), HOODIE_NOTICES, "what is known of the line is still shown");
        // The variant and the window are two facts, and both are told.
        final QuoteLine late = quote(settings(), HOODIE_UNTIL.plusDays(1), DESK, line(HOODIE_X, 1)).lines().get(0);
        assertEquals(late.problems(), List.of(QuoteProblem.of(Code.VARIANT_UNAVAILABLE),
                QuoteProblem.of(Code.ORDERING_CLOSED, HOODIE_UNTIL)));
    }

    /** Open from {@code availableFrom}, closed from {@code availableUntil} on: the edges, to the second. */
    @Test
    public void theOrderWindowOpensAtItsFirstInstantAndIsClosedAtItsLast() {
        final QuoteLine early = preorderAt(PREORDER_FROM.minusSeconds(1));
        assertEquals(early.problems(), List.of(QuoteProblem.of(Code.NOT_OPEN_YET, PREORDER_FROM)));
        assertEquals(early.problems().get(0).detail(), "2027-02-15T09:00");
        assertEquals(early.notices(), List.of(QuoteNotice.of(QuoteNotice.Code.ORDER_BY, PREORDER_UNTIL)));

        assertTrue(preorderAt(PREORDER_FROM).ok(), "open at the opening instant");
        final QuoteLine lastSecond = preorderAt(PREORDER_UNTIL.minusSeconds(1));
        assertTrue(lastSecond.ok());
        assertEquals(lastSecond.notices(), List.of(QuoteNotice.of(QuoteNotice.Code.ORDER_BY, PREORDER_UNTIL)));
        assertEquals(lastSecond.notices().get(0).detail(), "2027-02-20T17:00");

        final QuoteLine closed = preorderAt(PREORDER_UNTIL);
        assertEquals(closed.problems(), List.of(QuoteProblem.of(Code.ORDERING_CLOSED, PREORDER_UNTIL)));
        assertTrue(closed.notices().isEmpty(), "a closed window is no longer an 'order by'");
        assertEquals(codes(preorderAt(PREORDER_UNTIL.plusYears(1)).problems()), List.of(Code.ORDERING_CLOSED));
        assertTrue(quote(settings(), null, DESK, line(PREORDER, 1)).lines().get(0).ok(),
                "with no clock handed in, no window is judged");
    }

    @Test
    public void fewerThanTheMinimumIsBelowMinimum() {
        final QuoteLine two = quoteAt(DESK, Viewer.anonymous(), line(CARDS, 2)).lines().get(0);
        assertEquals(two.problems(), List.of(QuoteProblem.of(Code.BELOW_MINIMUM, 3)));
        assertEquals(two.problems().get(0).detail(), "3");
        final Quote three = quoteAt(DESK, Viewer.anonymous(), line(CARDS, 3));
        assertTrue(three.payable());
        assertEquals(three.subtotalCents(), 99L);
        assertEquals(three.taxCents(), 8L);
    }

    /** Two sizes of one hoodie are one product: 6 + 5 is over its 10, and both lines say so. */
    @Test
    public void moreThanTheMaximumCountsTheProductsLinesTogether() {
        final Quote over = quoteAt(DESK, Viewer.anonymous(), line(HOODIE_M, 6), line(HOODIE_S, 5), line(ROSARY, 40));
        assertEquals(over.lines().get(0).problems(), List.of(QuoteProblem.of(Code.ABOVE_MAXIMUM, 10)));
        assertEquals(over.lines().get(1).problems(), List.of(QuoteProblem.of(Code.ABOVE_MAXIMUM, 10)));
        assertTrue(over.lines().get(2).ok(), "a product with no maximum has only the cart's own limit");
        assertEquals(over.subtotalCents(), 72_000L, "only the rosaries count");

        final Quote atTheLimit = quoteAt(DESK, Viewer.anonymous(), line(HOODIE_M, 6), line(HOODIE_S, 4));
        assertTrue(atTheLimit.payable());
        assertEquals(atTheLimit.itemCount(), 10);

        // A line the buyer has to remove anyway must not push the good ones over the limit.
        final Quote withUnsold = quoteAt(DESK, Viewer.anonymous(), line(HOODIE_M, 6), line(HOODIE_S, 4),
                line(HOODIE_X, 5));
        assertTrue(withUnsold.lines().get(0).ok());
        assertTrue(withUnsold.lines().get(1).ok());
        assertEquals(codes(withUnsold.lines().get(2).problems()), List.of(Code.VARIANT_UNAVAILABLE));
    }

    /** v1 tracks no stock and {@code StoreModules} offers no other module, so nothing is ever out of stock. */
    @Test
    public void aStoreThatTracksNoStockNeverReportsOutOfStock() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(ROSARY, CartCodec.MAX_QTY));
        assertTrue(quote.payable());
        assertTrue(quote.lines().get(0).notices().isEmpty(), "and never 'only a few left'");
        assertEquals(quote.subtotalCents(), 178_200L);
    }

    // ------------------------------------------------------------------ the order's problems

    @Test
    public void anUnknownOrRetiredPickupLocationIsUnavailable() {
        for (final String pickupId : List.of("PKN0WHERE0", RETIRED_DESK)) {
            final Quote quote = quoteAt(pickupId, Viewer.anonymous(), line(ROSARY, 1));
            assertEquals(quote.problems(), List.of(QuoteProblem.of(Code.PICKUP_UNAVAILABLE)), pickupId);
            assertNull(quote.pickup());
            assertFalse(quote.taxKnown(), "no tax is final until a location that exists is chosen");
            assertEquals(quote.taxCents(), 0L);
            assertNull(quote.lines().get(0).tax());
            assertTrue(quote.lines().get(0).ok(), "the line itself is fine");
            assertFalse(quote.payable());
        }
    }

    @Test
    public void aStoreWithNoOpenPickupLocationCannotHandAnythingOver() {
        final StoreSettings nowhere = settings();
        nowhere.getPickupLocations().forEach(location -> location.setRetired(true));
        final Quote quote = quote(nowhere, NOW, DESK, line(ROSARY, 1));
        assertEquals(quote.problems(), List.of(QuoteProblem.of(Code.NO_PICKUP_LOCATION)));
        assertFalse(quote.payable());

        final Quote noSettings = quote(null, NOW, null, line(ROSARY, 1));
        assertEquals(noSettings.problems(), List.of(QuoteProblem.of(Code.NO_PICKUP_LOCATION)));
        assertEquals(noSettings.taxMode(), TaxMode.NONE, "settings nobody saved are a store with every default");
        assertEquals(noSettings.subtotalCents(), 1800L);
    }

    // ------------------------------------------------------------------ what a problem does to the quote

    @Test
    public void aLineWithAProblemStaysInTheQuoteAndCountsForNothing() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(HOODIE_M, 2), line(NOWHERE, 3), line(PREORDER, 1),
                line(ROSARY, 1));
        assertEquals(quote.lines().stream().map(QuoteLine::variantId).toList(),
                List.of(HOODIE_M, NOWHERE, PREORDER, ROSARY));
        assertEquals(quote.subtotalCents(), 10_200L, "the hoodies and the rosary");
        assertEquals(quote.taxCents(), 842L, "841.5 cents");
        assertEquals(quote.totalCents(), 11_042L);
        assertEquals(quote.itemCount(), 3);
        final QuoteLine preorder = quote.lines().get(2);
        assertEquals(codes(preorder.problems()), List.of(Code.NOT_OPEN_YET));
        assertEquals(preorder.lineCents(), 3000L, "a known line still shows its price");
        assertNull(preorder.tax(), "and is not taxed");
        assertEquals(quote.lines().get(0).tax(), new LineTax(8400L, 0L, null, RATE_PPM, 693L));
        assertEquals(quote.lines().get(3).tax(), new LineTax(1800L, 0L, null, RATE_PPM, 149L));
        assertEquals(quote.closesAt(), HOODIE_UNTIL, "a line that cannot be bought closes nothing");
        assertTrue(quote.problems().isEmpty(), "the order itself is fine");
        assertTrue(quote.hasProblems());
        assertTrue(quote.taxKnown());
        assertFalse(quote.payable());
    }

    @Test
    public void payableNeedsLinesNoProblemAndAFinalTax() {
        assertFalse(Quote.none().payable(), "no lines");
        assertFalse(quoteAt(DESK, Viewer.anonymous(), line(ROSARY, 1), line(NOWHERE, 1)).payable(), "a problem");

        final Quote noPickupNamed = quoteAt(null, Viewer.anonymous(), line(ROSARY, 1));
        assertFalse(noPickupNamed.taxKnown(), "the store collects tax and no pickup location is named");
        assertFalse(noPickupNamed.hasProblems());
        assertFalse(noPickupNamed.payable());
        assertEquals(noPickupNamed.taxCents(), 0L);
        assertEquals(noPickupNamed.totalCents(), 1800L);
        assertTrue(noPickupNamed.taxed(), "a tax line is still shown");
        assertTrue(noPickupNamed.taxLevels().isEmpty());
        assertFalse(quoteAt("  ", Viewer.anonymous(), line(ROSARY, 1)).taxKnown(), "a blank id names none");

        final Quote named = quoteAt(DESK, Viewer.anonymous(), line(ROSARY, 1));
        assertTrue(named.taxKnown());
        assertTrue(named.payable());
        assertEquals(named.totalCents(), 1949L, "148.5 cents of tax is $1.49");
    }

    /** Its tax is final (none) wherever it is handed over, so no pickup location need be named to pay. */
    @Test
    public void aStoreThatCollectsNoTaxIsPayableWithNoPickupNamed() {
        final StoreSettings untaxed = settings();
        untaxed.setCollectsTax(false);
        final Quote quote = quote(untaxed, NOW, null, line(HOODIE_M, 2), line(CANDLE, 1));
        assertEquals(quote.taxMode(), TaxMode.NONE, "whatever mode is stored");
        assertFalse(quote.taxed());
        assertTrue(quote.taxKnown());
        assertTrue(quote.payable());
        assertNull(quote.pickup());
        assertEquals(quote.taxCents(), 0L);
        assertEquals(quote.totalCents(), 8900L);
        assertEquals(quote.lines().get(0).tax(), new LineTax(0L, 8400L, TaxResult.NOT_COLLECTED, 0, 0L));
        assertEquals(quote.lines().get(1).tax(), new LineTax(0L, 500L, TaxResult.NOT_COLLECTED, 0, 0L));
    }

    @Test
    public void aNonTaxableLineIsExemptWithItsReasonWhereTheRestIsTaxed() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(CANDLE, 2), line(ROSARY, 1));
        assertEquals(quote.lines().get(0).tax(), new LineTax(0L, 1000L, TaxResult.NON_TAXABLE, 0, 0L));
        assertEquals(quote.lines().get(1).tax(), new LineTax(1800L, 0L, null, RATE_PPM, 149L));
        assertEquals(quote.taxCents(), 149L);
        assertEquals(quote.totalCents(), 2949L);
    }

    @Test
    public void closesAtIsTheEarliestOrderByAmongTheBuyableLines() {
        final LocalDateTime duringPreorder = PREORDER_FROM.plusDays(1);
        assertEquals(quote(settings(), duringPreorder, DESK, line(HOODIE_M, 1), line(PREORDER, 1), line(ROSARY, 1))
                .closesAt(), PREORDER_UNTIL);
        assertEquals(quote(settings(), duringPreorder, DESK, line(PREORDER, 1), line(HOODIE_M, 1)).closesAt(),
                PREORDER_UNTIL, "whatever the cart's order");
        assertNull(quoteAt(DESK, Viewer.anonymous(), line(ROSARY, 1), line(JOURNAL, 1)).closesAt());
    }

    // ------------------------------------------------------------------ who is looking

    @Test
    public void anAnonymousVisitorSeesEveryoneProductsOnly() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(ROSARY, 1), line(MUG, 1), line(SHIRT, 1));
        assertEquals(problemCodes(quote), Arrays.asList(null, Code.NOT_VISIBLE, Code.NOT_VISIBLE));
        assertEquals(problemCodes(StoreQuotes.quote(settings(), catalog(),
                List.of(line(ROSARY, 1), line(MUG, 1)), DESK, null, NOW)), Arrays.asList(null, Code.NOT_VISIBLE),
                "no viewer at all is an anonymous one");
    }

    @Test
    public void aSignedInMemberSeesSignedInProductsButNoTripGear() {
        final Quote quote = quoteAt(DESK, member(), line(ROSARY, 1), line(MUG, 1), line(SHIRT, 1));
        assertEquals(problemCodes(quote), Arrays.asList(null, null, Code.NOT_VISIBLE));
        assertEquals(quote.subtotalCents(), 3000L);
        final Viewer elsewhere = new Viewer(GoldenStore.MEMBER, Set.of("another-trip"));
        assertEquals(problemCodes(quoteAt(DESK, elsewhere, line(SHIRT, 1))), List.of(Code.NOT_VISIBLE),
                "a traveler of some other trip is not one of this trip's");
    }

    @Test
    public void aTravelerOfTheTripSeesItsGear() {
        final Quote quote = quoteAt(DESK, traveler(), line(ROSARY, 1), line(MUG, 1), line(SHIRT, 1));
        assertTrue(quote.payable());
        assertEquals(quote.subtotalCents(), 5000L);
        assertEquals(quote.lines().get(2).notices(), List.of(QuoteNotice.of(QuoteNotice.Code.TRIP_GEAR),
                QuoteNotice.of(QuoteNotice.Code.PICKUP_NOTE, "Handed out at the group meeting")));
    }

    @Test
    public void theViewerRuleIsVisibilityAlone() {
        final StoreProduct mug = productOf(MUG);
        final StoreProduct shirt = productOf(SHIRT);
        assertFalse(Viewer.anonymous().signedIn());
        assertFalse(Viewer.anonymous().maySee(null));
        assertTrue(Viewer.anonymous().maySee(productOf(ROSARY)));
        assertTrue(Viewer.anonymous().maySee(productOf(DRAFT)), "status is the quote's question, not the viewer's");
        assertFalse(Viewer.anonymous().maySee(mug));
        assertTrue(member().maySee(mug));
        assertFalse(member().maySee(shirt));
        assertTrue(traveler().maySee(shirt));
        assertFalse(new Viewer(null, Set.of(GoldenStore.TRIP)).maySee(shirt), "trips without a person are nobody's");
        assertTrue(new Viewer(GoldenStore.MEMBER, null).tripIds().isEmpty());
        assertFalse(traveler().travelsOnAny(null));
        assertFalse(traveler().travelsOnAny(List.of()));
        assertTrue(traveler().travelsOnAny(List.of("x", GoldenStore.TRIP)));
    }

    // ------------------------------------------------------------------ order and shape

    @Test
    public void theQuotesLinesAreTheCartsInCartOrderOnePerVariant() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(ROSARY, 1), line(NOWHERE, 1), line(HOODIE_M, 1),
                line(ROSARY, 2), line(JOURNAL, 0));
        assertEquals(quote.lines().stream().map(QuoteLine::variantId).toList(), List.of(ROSARY, NOWHERE, HOODIE_M));
        assertEquals(quote.lines().get(0).qty(), 3, "two lines of one variant are one line");
        final List<CartLine> cart = List.of(line(JOURNAL, 2), line(HOODIE_S, 1), line(CANDLE, 4), line(ROSARY, 1));
        assertEquals(StoreQuotes.quote(settings(), catalog(), cart, DESK, traveler(), NOW),
                StoreQuotes.quote(settings(), catalog(), cart, DESK, traveler(), NOW), "the same in, the same out");
    }

    @Test
    public void aQuoteGainsAnOrderProblemWithoutChangingAnythingElse() {
        final Quote quote = quoteAt(DESK, Viewer.anonymous(), line(ROSARY, 1));
        final Quote closed = quote.withProblem(QuoteProblem.of(Code.STORE_CLOSED));
        assertEquals(closed.problems(), List.of(QuoteProblem.of(Code.STORE_CLOSED)));
        assertFalse(closed.payable());
        assertTrue(quote.payable(), "the quote it was made from is untouched");
        assertEquals(closed.lines(), quote.lines());
        assertEquals(closed.totalCents(), quote.totalCents());
        assertEquals(closed.pickup(), quote.pickup());
        assertEquals(closed.taxLevels(), quote.taxLevels());
        assertEquals(closed.closesAt(), quote.closesAt());
    }

    @Test
    public void theQuotesShapesNeverHoldANullList() {
        final Quote bare = new Quote(null, null, 0L, 0L, 0L, 0, null, null, true, null, null);
        assertTrue(bare.lines().isEmpty());
        assertTrue(bare.problems().isEmpty());
        assertTrue(bare.taxLevels().isEmpty());
        assertEquals(bare.taxMode(), TaxMode.NONE);
        assertTrue(new Quote(null, null, 0L, 0L, 0L, 0, null, TaxMode.MANUAL, true, null).taxLevels().isEmpty());
        final QuoteLine line = new QuoteLine(ROSARY, 1, null, null, 0L, 0L, null, null, null);
        assertTrue(line.problems().isEmpty());
        assertTrue(line.notices().isEmpty());
        assertFalse(line.known());
        assertTrue(line.ok());
        assertNull(QuoteProblem.of(Code.BELOW_MINIMUM, null).detail());
        assertNull(QuoteNotice.of(QuoteNotice.Code.LOW_STOCK, null).detail());
        assertEquals(QuoteNotice.of(QuoteNotice.Code.LOW_STOCK, 4), new QuoteNotice(QuoteNotice.Code.LOW_STOCK, "4"));
        assertTrue(new TaxInput(null, null).lines().isEmpty());
    }

    // ------------------------------------------------------------------ helpers

    private static Quote quoteAt(final String pickupId, final Viewer viewer, final CartLine... lines) {
        return StoreQuotes.quote(settings(), catalog(), List.of(lines), pickupId, viewer, NOW);
    }

    private static Quote quote(final StoreSettings settings, final LocalDateTime now, final String pickupId,
            final CartLine... lines) {
        return StoreQuotes.quote(settings, catalog(), List.of(lines), pickupId, traveler(), now);
    }

    private static QuoteLine preorderAt(final LocalDateTime now) {
        return quote(settings(), now, DESK, line(PREORDER, 1)).lines().get(0);
    }

    private static StoreProduct movedNextDoorWhenRosary(final StoreProduct product) {
        if (product.variant(ROSARY) != null) {
            product.setOrgId("org-next-door");
        }
        return product;
    }

    private static List<Code> codes(final List<QuoteProblem> problems) {
        return problems.stream().map(QuoteProblem::code).toList();
    }

    /** Each line's first problem code, null for a line with none. */
    private static List<Code> problemCodes(final Quote quote) {
        return quote.lines().stream().map(StoreQuotesTest::firstCode).toList();
    }

    private static Code firstCode(final QuoteLine line) {
        return line.problems().isEmpty() ? null : line.problems().get(0).code();
    }

    /**
     * A line that tells nothing about its product: no product, no variant, no price, no tax and no notice, only
     * the variant id the cart sent, its quantity and the one problem.
     */
    private static void assertWithheld(final QuoteLine line, final String variantId, final int qty,
            final Code code) {
        assertEquals(line, new QuoteLine(variantId, qty, null, null, 0L, 0L, null, List.of(QuoteProblem.of(code)),
                List.of()));
        assertFalse(line.known());
        assertFalse(line.ok());
    }
}
