package org.paulsens.trip.action;

import jakarta.faces.application.FacesMessage;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.action.StoreCartCommands.Added;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.GoldenStore;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.QuoteLine;
import org.paulsens.trip.store.QuoteProblem;
import org.paulsens.trip.store.QuoteProblem.Code;
import org.paulsens.trip.store.StoreQuotes;
import org.paulsens.trip.store.TaxResult.LevelTax;
import org.paulsens.trip.store.Viewer;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * The cart bean ({@code docs/store.md}, "Bean contract", {@code StoreCartCommands}) over a faked page request
 * that carries the cart cookie: what the cart holds and costs, and every command that changes it, with the
 * sentence each one says. The seeded CFPW and Acme stores are only READ here; the cases they do not have (a
 * minimum, a draft, two pickup locations, a closed store) are a {@link CartShop} of this class's own.
 */
public class StoreCartCommandsTest {

    private static final String CFPW = FakeData.CFPW_ORG_ID;
    private static final String ACME = FakeData.ACME_ORG_ID;
    private static final String HOODIE_M = FakeStore.HOODIE_M_NAVY_VARIANT_ID;
    /** The seed numbers the hoodie's ten variants in order, Navy first: this is Small, Navy. */
    private static final String HOODIE_S = "VHDY000001";
    private static final String UNSOLD = FakeStore.HOODIE_UNSOLD_VARIANT_ID;
    private static final String ROSARY = FakeStore.ROSARY_VARIANT_ID;
    private static final String JOURNAL = FakeStore.JOURNAL_VARIANT_ID;
    /** The shape of an id, on nobody's shelf. */
    private static final String NOWHERE = "VN0WHERE01";
    private static final String GOLDEN_CART = "v1|VHDY000002:2|VRSY000001:1|VJRN000001:1";
    /** A cart gone stale: the unsold hoodie, a variant no store has, a rosary, and forty hoodies. */
    private static final String STALE_CART = "v1|VHDY000010:1|VN0WHERE01:3|VRSY000001:1|VHDY000002:40";
    private static final String STORE_CLOSED = "This store is not taking orders right now.";
    private static final String NOT_IN_STORE = "This item is no longer in the store.";
    private static final String NOT_AVAILABLE = "This option is not available.";
    private static final String OVER_TEN = "The most you can order of this item is 10.";
    private static final String CART_FULL = "Your cart is full: it holds at most 30 different items. Remove one to add"
            + " another.";
    private static final String NOT_SAVED = "Your cart could not be saved. Try again.";

    /** One present for every quote of the seeded stores: their order windows are relative to the seed. */
    private final Instant now = Instant.now();
    /** An anonymous visitor's cart bean on the real gate and the real clock. */
    private final StoreCartCommands cart = new StoreCartCommands(new StoreAccess(CartShop::anonymous), () -> now);
    /** The same visitor at the golden store's present, for the shop's fixed order windows. */
    private final StoreCartCommands shopCart = CartShop.cartOf(CartShop.anonymous());
    private CartShop shop;
    private CartShop closedShop;
    private String noStoreOrg;

    @BeforeClass
    public void seedTheStores() {
        FakeData.addFakeData();
        shop = CartShop.open("cartshop");
        closedShop = CartShop.closed("cartclosed");
        noStoreOrg = TenancyFixtures.org("cartnostore").getId().getValue();
    }

    // ------------------------------------------------------------------ what the cookie alone answers

    /** The top bar draws the count on EVERY page: it must cost no read and ask no gate. */
    @Test
    public void countReadsTheCookieAloneWithNoDaoReadAndNoGate() {
        final StoreAccess gate = Mockito.mock(StoreAccess.class);
        final StoreCartCommands bean = new StoreCartCommands(gate, () -> now);
        final String nobody = "no-such-organization";
        try (CartRequest request = CartRequest.sending(nobody, "v1|VRSY000001:2|VJRN000001:3");
                MockedStatic<DAO> dao = Mockito.mockStatic(DAO.class)) {
            assertEquals(bean.count(nobody), 5);
            assertEquals(bean.lines(nobody), List.of(new CartLine(ROSARY, 2), new CartLine(JOURNAL, 3)));
            assertEquals(bean.linesText(nobody), "v1|VRSY000001:2|VJRN000001:3");
            assertEquals(bean.qtyOf(nobody, ROSARY), 2);
            assertEquals(bean.qtyOf(nobody, NOWHERE), 0);
            assertEquals(bean.count(CFPW), 0, "another organization's cart is not this one's");
            dao.verifyNoInteractions();
            Mockito.verifyNoInteractions(gate);
            assertTrue(request.written().isEmpty());
        }
    }

    @Test
    public void aMissingOrBrokenCookieIsAnEmptyCart() {
        try (CartRequest request = CartRequest.open()) {
            assertEquals(cart.count(CFPW), 0);
            assertEquals(cart.linesText(CFPW), "");
            assertEquals(cart.qtyOfProduct(CFPW, FakeStore.HOODIE_ID), 0);
            assertNull(cart.lastAdded(CFPW));
            assertTrue(request.written().isEmpty());
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v7|VRSY000001:2|;drop")) {
            assertEquals(cart.count(CFPW), 0);
            assertTrue(cart.lines(CFPW).isEmpty());
            assertFalse(cart.quote(CFPW).hasLines());
            assertTrue(request.written().isEmpty(), "and reading it does not rewrite it");
        }
        TestFaces.clear();
        assertEquals(cart.count(CFPW), 0, "outside a page request there is no cookie");
        assertNull(cart.lastAdded(CFPW));
    }

    @Test
    public void qtyOfProductCountsAllTheProductsVariants() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:2|VRSY000001:4|VHDY000001:1")) {
            assertEquals(cart.qtyOfProduct(CFPW, FakeStore.HOODIE_ID), 3);
            assertEquals(cart.qtyOfProduct(CFPW, FakeStore.ROSARY_ID), 4);
            assertEquals(cart.qtyOfProduct(CFPW, FakeStore.JOURNAL_ID), 0);
            assertEquals(cart.qtyOfProduct(CFPW, "PRDN0WHERE"), 0);
            assertEquals(cart.qtyOfProduct(CFPW, " "), 0);
            assertEquals(cart.qtyOfProduct(CFPW, null), 0);
            assertEquals(cart.qtyOfProduct(ACME, FakeStore.HOODIE_ID), 0, "a product is read in its own organization");
            assertTrue(request.written().isEmpty());
        }
    }

    // ------------------------------------------------------------------ the quote

    /** 2 hoodies, a rosary and a journal at CFPW's one pickup location: $116.95 + $9.65 = $126.60. */
    @Test
    public void theSeededCartCostsOneTwentySixSixtyOnEveryDoor() {
        final List<CartLine> lines = CartCodec.parse(GOLDEN_CART);
        final Quote expected = pure(CFPW, lines, FakeStore.CFPW_PICKUP_ID, Viewer.anonymous());
        try (CartRequest request = CartRequest.sending(CFPW, GOLDEN_CART)) {
            final Quote quote = cart.quote(CFPW);
            assertEquals(quote.subtotalCents(), 11_695L);
            assertEquals(quote.taxCents(), 965L);
            assertEquals(quote.totalCents(), 12_660L);
            assertEquals(quote.itemCount(), 4);
            assertEquals(quote.taxLevels(), List.of(new LevelTax("State", 62_500, 731L),
                    new LevelTax("Local", 20_000, 234L)));
            assertEquals(quote.pickup().getLocationId(), FakeStore.CFPW_PICKUP_ID,
                    "a buyer with one pickup location to choose from has chosen it");
            assertTrue(quote.taxKnown());
            assertTrue(quote.payable());
            assertEquals(quote, expected, "the bean prices nothing itself");
            assertSame(cart.quote(CFPW), quote, "kept for the request");
            assertEquals(cart.quoteAt(CFPW, FakeStore.CFPW_PICKUP_ID), expected);
            assertEquals(cart.quoteAt(CFPW, " " + FakeStore.CFPW_PICKUP_ID + " "), expected);
            assertEquals(cart.quoteAt(CFPW, "  "), expected, "a blank id names none");
            assertEquals(cart.quoteOf(CFPW, lines, null), expected);
            assertEquals(cart.quoteFor(CFPW, lines, null, Viewer.anonymous()), expected);
            assertEquals(cart.quoteFor(CFPW, lines, "", null), expected, "no viewer is an anonymous one");
            assertTrue(request.written().isEmpty());
            assertTrue(request.said().isEmpty());
        }
        TestFaces.clear();
        assertEquals(cart.quoteOf(CFPW, lines, null), expected, "and off a page request, as REST calls it");
    }

    /** The page's bean, the REST edge's and the storefront's are one bean behind three constructors. */
    @Test
    public void everyDoorIntoTheBeanPricesTheSame() {
        final List<CartLine> lines = CartCodec.parse(GOLDEN_CART);
        for (final StoreCartCommands door : List.of(new StoreCartCommands(),
                new StoreCartCommands(CartShop::anonymous),
                new StoreCartCommands(new StoreAccess(CartShop::anonymous)))) {
            final Quote quote = door.quoteFor(CFPW, lines, null, Viewer.anonymous());
            assertEquals(quote.totalCents(), 12_660L);
            assertTrue(quote.payable());
            assertEquals(door.count(CFPW), 0, "off a page request there is no cookie");
        }
    }

    @Test
    public void aPickupLocationTheStoreDoesNotHaveIsUnavailable() {
        final List<CartLine> lines = CartCodec.parse(GOLDEN_CART);
        final Quote quote = cart.quoteOf(CFPW, lines, "PKN0WHERE1");
        assertEquals(quote.problems(), List.of(QuoteProblem.of(Code.PICKUP_UNAVAILABLE)));
        assertFalse(quote.payable());
        assertEquals(quote, pure(CFPW, lines, "PKN0WHERE1", Viewer.anonymous()));
    }

    /** The anonymous storefront's caller source throws: its quote must never ask who is calling. */
    @Test
    public void quoteForNeverAsksWhoIsCalling() {
        final StoreCartCommands storefront = new StoreCartCommands(
                new StoreAccess(StoreCartCommandsTest::nobodyMayBeAsked), () -> now);
        final List<CartLine> lines = List.of(new CartLine(ROSARY, 1),
                new CartLine(FakeStore.TRIP_SHIRT_M_VARIANT_ID, 1));
        final Quote quote = storefront.quoteFor(CFPW, lines, null, Viewer.anonymous());
        assertEquals(quote.totalCents(), 1949L, "the rosary and its $1.49 of tax");
        final QuoteLine shirt = quote.lines().get(1);
        assertEquals(shirt.problems(), List.of(QuoteProblem.of(Code.NOT_VISIBLE)));
        assertNull(shirt.product(), "trip gear is not named to a visitor who may not see it");
        assertEquals(shirt.lineCents(), 0L);
        assertThrows(IllegalStateException.class, () -> storefront.quoteOf(CFPW, lines, null));
    }

    @Test
    public void whoIsSignedInDecidesWhatMayBeBought() {
        final List<CartLine> lines = List.of(new CartLine(GoldenStore.MUG, 1), new CartLine(GoldenStore.SHIRT, 1));
        final StoreCartCommands travelers = CartShop.cartOf(TestCallers.person(shop.traveler().getId()));
        final Quote theirs = travelers.quoteOf(shop.orgId(), lines, GoldenStore.DESK);
        assertTrue(theirs.payable(), "a traveler of the trip buys the members' mug and the trip's shirt");
        assertEquals(theirs.subtotalCents(), 3200L);
        final Quote visitors = shopCart.quoteOf(shop.orgId(), lines, GoldenStore.DESK);
        assertEquals(visitors.lines().stream().map(line -> line.problems().get(0).code()).toList(),
                List.of(Code.NOT_VISIBLE, Code.NOT_VISIBLE));
        assertEquals(visitors.totalCents(), 0L);
        assertEquals(travelers.quoteFor(shop.orgId(), lines, GoldenStore.DESK, Viewer.anonymous()), visitors,
                "a viewer handed in is the viewer, whoever is calling");
    }

    @Test
    public void aStoreWithSeveralPickupLocationsLeavesTheChoiceToTheBuyer() {
        final List<CartLine> lines = List.of(new CartLine(GoldenStore.ROSARY, 1));
        final Quote unnamed = shopCart.quoteOf(shop.orgId(), lines, null);
        assertNull(unnamed.pickup());
        assertFalse(unnamed.taxKnown());
        assertFalse(unnamed.payable());
        assertEquals(unnamed.totalCents(), 1800L);
        assertEquals(shopCart.quoteOf(shop.orgId(), lines, GoldenStore.DESK).totalCents(), 1949L);
        final Quote atTheGate = shopCart.quoteOf(shop.orgId(), lines, CartShop.SECOND_DESK);
        assertEquals(atTheGate.taxCents(), 126L, "7% of $18.00");
        assertEquals(atTheGate.pickup().getLocationId(), CartShop.SECOND_DESK);
        assertTrue(atTheGate.payable());
    }

    @Test
    public void aClosedStoreIsPricedAndSaysItIsClosed() {
        final List<CartLine> lines = List.of(new CartLine(GoldenStore.ROSARY, 1));
        final Quote quote = shopCart.quoteOf(closedShop.orgId(), lines, GoldenStore.DESK);
        assertEquals(quote.problems(), List.of(QuoteProblem.of(Code.STORE_CLOSED)));
        assertEquals(quote.totalCents(), 1949L, "the visitor still sees what the cart would cost");
        assertFalse(quote.payable());
        assertTrue(shopCart.quoteOf(shop.orgId(), lines, GoldenStore.DESK).payable(), "the open shop's is payable");
    }

    /** Nobody is told anything about a store that does not exist, the lines of a left-over cookie included. */
    @Test
    public void aStoreThatIsNotAvailableTellsNothing() {
        final List<CartLine> lines = CartCodec.parse(GOLDEN_CART);
        for (final String orgId : Arrays.asList(noStoreOrg, FakeData.BETA_ORG_ID, "no-such-organization", "", " ",
                null)) {
            final Quote quote = cart.quoteOf(orgId, lines, FakeStore.CFPW_PICKUP_ID);
            assertFalse(quote.hasLines(), String.valueOf(orgId));
            assertTrue(quote.problems().contains(QuoteProblem.of(Code.STORE_CLOSED)), String.valueOf(orgId));
            assertEquals(quote.totalCents(), 0L);
            assertNull(quote.pickup());
            assertFalse(quote.payable());
            assertEquals(cart.quoteFor(orgId, lines, null, Viewer.anonymous()), quote);
        }
        try (CartRequest request = CartRequest.sending(noStoreOrg, GOLDEN_CART)) {
            assertFalse(cart.quote(noStoreOrg).hasLines());
            assertEquals(cart.count(noStoreOrg), 4, "the count is the cookie's alone");
            assertTrue(request.written().isEmpty());
        }
    }

    // ------------------------------------------------------------------ THE pricing rule

    @Test
    public void thePricingRuleNamesAStoresOnlyPickupLocationAndAddsTheClosedStore() {
        final List<CartLine> lines = List.of(new CartLine(GoldenStore.HOODIE_M, 2),
                new CartLine(GoldenStore.ROSARY, 1), new CartLine(GoldenStore.JOURNAL, 1));
        final Quote expected = StoreQuotes.quote(GoldenStore.settings(), GoldenStore.catalog(), lines,
                GoldenStore.DESK, Viewer.anonymous(), GoldenStore.NOW);
        assertEquals(expected.totalCents(), 12_660L);
        for (final String unnamed : Arrays.asList(null, "", "  ", " " + GoldenStore.DESK + " ")) {
            assertEquals(golden(lines, unnamed, CartShop.NOW, true), expected, "pickup '" + unnamed + "'");
        }
        final Quote closed = golden(lines, null, CartShop.NOW, false);
        assertEquals(closed, expected.withProblem(QuoteProblem.of(Code.STORE_CLOSED)));
        assertFalse(closed.payable());
        assertEquals(golden(lines, GoldenStore.RETIRED_DESK, CartShop.NOW, true).problems(),
                List.of(QuoteProblem.of(Code.PICKUP_UNAVAILABLE)), "a named location is never swapped for another");
    }

    /** The hoodie closes at 23:59 on March 1 in CHICAGO, which is 05:59 UTC on March 2. */
    @Test
    public void anOrderWindowIsJudgedOnTheStoresOwnClock() {
        final List<CartLine> hoodie = List.of(new CartLine(GoldenStore.HOODIE_M, 1));
        final Instant closing = Instant.parse("2027-03-02T05:59:00Z");
        assertTrue(golden(hoodie, null, closing.minusSeconds(1), true).payable());
        assertEquals(golden(hoodie, null, closing, true).lines().get(0).problems(),
                List.of(QuoteProblem.of(Code.ORDERING_CLOSED, GoldenStore.HOODIE_UNTIL)));

        final List<CartLine> preorder = List.of(new CartLine(GoldenStore.PREORDER, 1));
        final Instant opening = Instant.parse("2027-02-15T15:00:00Z");
        assertEquals(golden(preorder, null, opening.minusSeconds(1), true).lines().get(0).problems(),
                List.of(QuoteProblem.of(Code.NOT_OPEN_YET, GoldenStore.PREORDER_FROM)));
        assertTrue(golden(preorder, null, opening, true).payable());

        // The same instants at a store an hour east: its March 1 ends an hour sooner.
        final StoreSettings eastern = GoldenStore.settings();
        eastern.setTimeZone("America/New_York");
        final Instant anHourBefore = closing.minusSeconds(3600);
        assertFalse(StoreCartCommands.priced(eastern, GoldenStore.catalog(), hoodie, null, Viewer.anonymous(),
                anHourBefore, true).payable());
        assertTrue(golden(hoodie, null, anHourBefore, true).payable());
    }

    // ------------------------------------------------------------------ add

    @Test
    public void addPutsTheLineInTheCartAndSaysSo() {
        try (CartRequest request = CartRequest.open()) {
            assertTrue(cart.add(CFPW, ROSARY, 2));
            assertEquals(request.onlyWritten().getValue(), "v1|VRSY000001:2");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Olive Wood Rosary, 2 added. Cart: 2 items.");
            // What the command wrote is what the rest of its request reads.
            assertEquals(cart.count(CFPW), 2);
            assertEquals(cart.qtyOf(CFPW, ROSARY), 2);
            assertEquals(cart.qtyOfProduct(CFPW, FakeStore.ROSARY_ID), 2);
            assertEquals(cart.linesText(CFPW), "v1|VRSY000001:2");
            assertEquals(cart.lastAdded(CFPW), new Added(ROSARY, FakeStore.ROSARY_ID, "Olive Wood Rosary", "", 2, 2,
                    1800L, 3600L, null, null));
            assertEquals(cart.quote(CFPW).totalCents(), 3897L, "$36.00 and its $2.97 of tax");
            try (CartRequest following = request.next()) {
                assertEquals(cart.count(CFPW), 2, "and what the browser sends back");
                assertNull(cart.lastAdded(CFPW), "the next request added nothing");
                assertTrue(following.written().isEmpty());
            }
        }
    }

    @Test
    public void addingOneIsSaidWithoutANumber() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:1")) {
            assertTrue(cart.add(CFPW, JOURNAL, 1));
            assertEquals(request.onlyWritten().getValue(), "v1|VRSY000001:1|VJRN000001:1");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Trip Journal, added. Cart: 2 items.");
        }
    }

    @Test
    public void addMergesIntoTheLineTheCartAlreadyHolds() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:2|VRSY000001:1")) {
            final Quote before = cart.quote(CFPW);
            assertTrue(cart.add(CFPW, HOODIE_M, 3));
            assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:5|VRSY000001:1");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Pilgrim Hoodie, M, Navy, 3 added. Cart: 6 items.");
            assertEquals(cart.lastAdded(CFPW), new Added(HOODIE_M, FakeStore.HOODIE_ID, "Pilgrim Hoodie", "M / Navy",
                    3, 5, 4200L, 21_000L, null, null));
            assertEquals(before.itemCount(), 3);
            assertEquals(cart.quote(CFPW).itemCount(), 6, "the quote is priced afresh after the write");
        }
    }

    @Test
    public void aLineStopsAtNinetyNineAndTheSentenceSaysSo() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:95")) {
            assertTrue(cart.add(CFPW, ROSARY, 10));
            assertEquals(request.onlyWritten().getValue(), "v1|VRSY000001:99");
            assertSaid(request, FacesMessage.SEVERITY_INFO,
                    "Olive Wood Rosary, 4 added: a cart holds at most 99 of one item. Cart: 99 items.");
            assertEquals(cart.lastAdded(CFPW).qty(), 4);
            assertEquals(cart.lastAdded(CFPW).lineQty(), 99);
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:99")) {
            assertFalse(cart.add(CFPW, ROSARY, 1));
            assertRefused(request, "A cart holds at most 99 of one item, so nothing was added.");
        }
    }

    @Test
    public void aThirtyFirstLineIsRefused() {
        try (CartRequest request = CartRequest.sending(CFPW, cartOfUnknowns(30))) {
            assertFalse(cart.add(CFPW, ROSARY, 1));
            assertRefused(request, CART_FULL);
            assertEquals(cart.count(CFPW), 30);
        }
        try (CartRequest request = CartRequest.sending(CFPW, cartOfUnknowns(29) + "|VRSY000001:1")) {
            assertTrue(cart.add(CFPW, ROSARY, 1), "more of a line the cart holds is no new line");
            assertEquals(cart.lines(CFPW).size(), 30);
            assertEquals(cart.qtyOf(CFPW, ROSARY), 2);
        }
    }

    @Test
    public void whatCannotBeBoughtCannotBeAdded() {
        assertAddRefused(CFPW, ROSARY, 0, "Choose a quantity of at least 1 first.");
        assertAddRefused(CFPW, ROSARY, -3, "Choose a quantity of at least 1 first.");
        assertAddRefused(CFPW, "not an id", 1, NOT_IN_STORE);
        assertAddRefused(CFPW, null, 1, NOT_IN_STORE);
        assertAddRefused(CFPW, NOWHERE, 1, NOT_IN_STORE);
        assertAddRefused(CFPW, FakeStore.ACME_BOTTLE_VARIANT_ID, 1, NOT_IN_STORE);
        assertAddRefused(CFPW, UNSOLD, 1, NOT_AVAILABLE);
        assertAddRefused(CFPW, HOODIE_M, 11, OVER_TEN);
        assertAddRefused(CFPW, FakeStore.TRIP_SHIRT_M_VARIANT_ID, 1,
                "This item is only for people who are signed in or for the travelers of a trip.");
    }

    @Test
    public void theShopsOwnRulesRefuseAnAddToo() {
        try (CartRequest request = CartRequest.open()) {
            assertFalse(shopCart.add(shop.orgId(), GoldenStore.DRAFT, 1));
            assertFalse(shopCart.add(shop.orgId(), GoldenStore.ARCHIVED, 1));
            assertFalse(shopCart.add(shop.orgId(), GoldenStore.PREORDER, 1));
            assertEquals(request.said(), List.of("This item is no longer for sale.", "This item is no longer for sale.",
                    "Ordering opens Feb 15, 2027 9:00 AM."));
            assertTrue(request.written().isEmpty());
        }
    }

    /** Two sizes of one hoodie are one product: 6 in the cart and 5 more of another size pass its 10. */
    @Test
    public void theProductsMaximumCountsWhatTheCartAlreadyHolds() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:6")) {
            assertFalse(cart.add(CFPW, HOODIE_S, 5));
            assertRefused(request, OVER_TEN);
            assertEquals(cart.linesText(CFPW), "v1|VHDY000002:6", "the cart is as it was");
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:6")) {
            assertTrue(cart.add(CFPW, HOODIE_S, 4));
            assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:6|VHDY000001:4");
        }
    }

    /** The buyer is on the way to the minimum: the line goes in with a warning, and checkout is what refuses. */
    @Test
    public void underTheMinimumIsAddedWithAWarning() {
        try (CartRequest request = CartRequest.open()) {
            assertTrue(shopCart.add(shop.orgId(), GoldenStore.CARDS, 2));
            assertEquals(request.onlyWritten().getValue(), "v1|GVCRD00001:2");
            assertSaid(request, FacesMessage.SEVERITY_WARN,
                    "Prayer Card, 2 added. Cart: 2 items. The minimum order of this item is 3.");
            assertFalse(shopCart.quoteAt(shop.orgId(), GoldenStore.DESK).payable());
            try (CartRequest following = request.next()) {
                assertTrue(shopCart.add(shop.orgId(), GoldenStore.CARDS, 1));
                assertSaid(following, FacesMessage.SEVERITY_INFO, "Prayer Card, added. Cart: 3 items.");
                assertTrue(shopCart.quoteAt(shop.orgId(), GoldenStore.DESK).payable());
            }
        }
    }

    @Test
    public void theAddedPanelShowsTheVariantsOwnPictureElseTheCover() {
        try (CartRequest request = CartRequest.open()) {
            assertTrue(shopCart.add(shop.orgId(), GoldenStore.HOODIE_S, 1));
            final Added small = shopCart.lastAdded(shop.orgId());
            assertEquals(small.picture(), CartShop.SMALL_PICTURE);
            assertEquals(small.pictureKey(), "storePictures/golden/hoodie-small");
            assertEquals(small.optionLabel(), "S");
            assertEquals(request.written().size(), 1);
        }
        try (CartRequest request = CartRequest.open()) {
            assertTrue(shopCart.add(shop.orgId(), GoldenStore.HOODIE_M, 1));
            assertEquals(shopCart.lastAdded(shop.orgId()).picture(), CartShop.COVER);
            assertEquals(request.written().size(), 1);
        }
    }

    // ------------------------------------------------------------------ addAll and addSheet

    @Test
    public void addAllPutsSeveralVariantsInAtOnce() {
        try (CartRequest request = CartRequest.open()) {
            assertTrue(cart.addAll(CFPW, "v1|VHDY000002:2|VRSY000001:1"));
            assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:2|VRSY000001:1");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "3 items added. Cart: 3 items.");
            assertEquals(cart.lastAdded(CFPW), new Added(HOODIE_M, FakeStore.HOODIE_ID, "Pilgrim Hoodie", "", 3, 3,
                    4200L, 10_200L, null, null), "their sum, with no one variant's label");
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:1")) {
            assertTrue(cart.addAll(CFPW, "v1|VHDY000001:1|VHDY000002:2"));
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Pilgrim Hoodie: 3 added. Cart: 4 items.");
        }
        try (CartRequest request = CartRequest.open()) {
            assertTrue(cart.addAll(CFPW, "v1|VRSY000001:2"));
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Olive Wood Rosary, 2 added. Cart: 2 items.");
        }
    }

    @Test
    public void addAllIsAllOrNothing() {
        assertAddAllRefused("v1|VRSY000001:1", "v1|VJRN000001:1|VHDY000010:1", NOT_AVAILABLE);
        assertAddAllRefused("v1|VRSY000001:1", "v1|VJRN000001:1|VN0WHERE01:1", NOT_IN_STORE);
        assertAddAllRefused("v1|VRSY000001:98", "v1|VJRN000001:1|VRSY000001:2",
                "A cart holds at most 99 of one item, so nothing was added.");
        assertAddAllRefused("v1|VHDY000002:6", "v1|VJRN000001:1|VHDY000001:5", OVER_TEN);
        assertAddAllRefused(cartOfUnknowns(29), "v1|VRSY000001:1|VJRN000001:1", CART_FULL);
        for (final String nothing : Arrays.asList(null, "", "v1", "garbage", "v1|VRSY000001:0", "v2|VRSY000001:1")) {
            assertAddAllRefused("v1|VRSY000001:1", nothing, "Choose a quantity of at least 1 first.");
        }
    }

    /** The grid as the page holds it: most cells empty, some nonsense, and whatever else the browser sent. */
    @Test
    public void addSheetReadsOnlyThatProductsCellsThatHoldAQuantity() {
        final Map<String, Object> grid = new HashMap<>();
        grid.put("VHDY000009", "-3");
        grid.put("VHDY000008", "0");
        grid.put("VHDY000007", "1.5");
        grid.put("VHDY000006", "abc");
        grid.put("VHDY000005", null);
        grid.put("VHDY000004", "  ");
        grid.put("VHDY000003", "");
        grid.put("VHDY000002", 2);
        grid.put("VHDY000001", " 1 ");
        grid.put(ROSARY, "5");
        grid.put(NOWHERE, "4");
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VJRN000001:1")) {
            assertTrue(cart.addSheet(CFPW, FakeStore.HOODIE_ID, grid));
            assertEquals(request.onlyWritten().getValue(), "v1|VJRN000001:1|VHDY000001:1|VHDY000002:2",
                    "in the product's own variant order, and never another product's variant");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Pilgrim Hoodie: 3 added. Cart: 4 items.");
            assertEquals(cart.lastAdded(CFPW), new Added(HOODIE_S, FakeStore.HOODIE_ID, "Pilgrim Hoodie", "", 3, 3,
                    4200L, 12_600L, null, null));
        }
    }

    @Test
    public void aSheetCellOverNinetyNineIsNinetyNine() {
        for (final Object cell : List.of("250", 1000L, "99999999999")) {
            try (CartRequest request = CartRequest.open()) {
                assertTrue(cart.addSheet(CFPW, " " + FakeStore.ROSARY_ID + " ", Map.of(ROSARY, cell)));
                assertEquals(request.onlyWritten().getValue(), "v1|VRSY000001:99");
                assertSaid(request, FacesMessage.SEVERITY_INFO, "Olive Wood Rosary, 99 added. Cart: 99 items.");
            }
        }
    }

    @Test
    public void aSheetCellIsReadTolerantly() {
        for (final Object none : Arrays.asList(null, "", "  ", "0", "000", "-1", "1.5", "1e2", "abc", "+2", 0, -4, 2.5,
                new BigDecimal("0.9"), Double.NaN)) {
            assertEquals(StoreCartCommands.sheetQty(none), 0, "cell '" + none + "' is no order");
        }
        assertEquals(StoreCartCommands.sheetQty(" 7 "), 7);
        assertEquals(StoreCartCommands.sheetQty("007"), 7);
        assertEquals(StoreCartCommands.sheetQty(3), 3);
        assertEquals(StoreCartCommands.sheetQty(3.0), 3);
        assertEquals(StoreCartCommands.sheetQty(new BigDecimal("12")), 12);
        assertEquals(StoreCartCommands.sheetQty("99"), 99);
        for (final Object many : List.of("100", "999999999", "9999999999", "99999999999999999999", 1000,
                Long.MAX_VALUE)) {
            assertEquals(StoreCartCommands.sheetQty(many), 99, "cell '" + many + "'");
        }
    }

    @Test
    public void aSheetWithNothingEnteredIsRefusedWithASentence() {
        final String empty = "Enter how many you want of at least one option first.";
        final Map<String, Object> blanks = new HashMap<>();
        blanks.put(HOODIE_M, "");
        blanks.put(HOODIE_S, null);
        assertSheetRefused("v1|VRSY000001:1", FakeStore.HOODIE_ID, blanks, empty);
        assertSheetRefused("v1|VRSY000001:1", FakeStore.HOODIE_ID, Map.of(), empty);
        assertSheetRefused("v1|VRSY000001:1", FakeStore.HOODIE_ID, null, empty);
        assertSheetRefused("v1|VRSY000001:1", FakeStore.HOODIE_ID, Map.of(ROSARY, "2"), empty);
        assertSheetRefused("v1|VRSY000001:1", "PRDN0WHERE", Map.of(HOODIE_M, "2"), empty);
        assertSheetRefused("v1|VRSY000001:1", " ", Map.of(HOODIE_M, "2"), empty);
        assertSheetRefused("v1|VRSY000001:1", null, Map.of(HOODIE_M, "2"), empty);
    }

    @Test
    public void aSheetIsAllOrNothing() {
        assertSheetRefused("v1|VRSY000001:1", FakeStore.HOODIE_ID, Map.of(HOODIE_M, "1", UNSOLD, "1"), NOT_AVAILABLE);
        assertSheetRefused("v1|VRSY000001:1", FakeStore.HOODIE_ID, Map.of(HOODIE_M, "6", HOODIE_S, "5"), OVER_TEN);
        assertSheetRefused("v1|VHDY000002:95", FakeStore.HOODIE_ID, Map.of(HOODIE_M, "5", HOODIE_S, "1"),
                "A cart holds at most 99 of one item, so nothing was added.");
    }

    @Test
    public void aSheetThatWouldNotFitInTheCartIsRefusedWithASentence() {
        final Map<String, Object> nineSizes = new HashMap<>();
        for (int i = 1; i <= 9; i++) {
            nineSizes.put("VHDY00000" + i, "1");
        }
        assertSheetRefused(cartOfUnknowns(22), FakeStore.HOODIE_ID, nineSizes, "A cart holds at most 30 different"
                + " items, and these would not all fit, so nothing was added. Enter fewer options, or remove"
                + " something from your cart first.");
        try (CartRequest request = CartRequest.sending(CFPW, cartOfUnknowns(21))) {
            assertTrue(cart.addSheet(CFPW, FakeStore.HOODIE_ID, nineSizes), "thirty lines exactly fit");
            assertEquals(cart.lines(CFPW).size(), 30);
            assertEquals(request.written().size(), 1);
        }
    }

    // ------------------------------------------------------------------ setQty, remove, removeUnavailable, clear

    @Test
    public void setQtySetsWhatTheCartHolds() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:2|VRSY000001:1")) {
            assertTrue(cart.setQty(CFPW, HOODIE_M, 3));
            assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:3|VRSY000001:1");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Pilgrim Hoodie, M, Navy: quantity 3. Cart: 4 items.");
            assertEquals(cart.qtyOf(CFPW, HOODIE_M), 3);
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:1")) {
            assertTrue(cart.setQty(CFPW, ROSARY, 500), "a line holds 99 at most");
            assertEquals(request.onlyWritten().getValue(), "v1|VRSY000001:99");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Olive Wood Rosary: quantity 99. Cart: 99 items.");
        }
    }

    @Test
    public void setQtyRefusesAVariantTheCartDoesNotHold() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:1")) {
            assertFalse(cart.setQty(CFPW, JOURNAL, 2));
            assertFalse(cart.setQty(CFPW, null, 2));
            assertEquals(request.said(), List.of("That item is not in your cart.", "That item is not in your cart."));
            assertTrue(request.written().isEmpty());
        }
    }

    /** Raising past the product's maximum is refused; lowering never is, since that is how a buyer mends a cart. */
    @Test
    public void setQtyRefusesRaisingPastTheMaximumButNeverLowering() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:5")) {
            assertFalse(cart.setQty(CFPW, HOODIE_M, 11));
            assertRefused(request, OVER_TEN);
            assertEquals(cart.qtyOf(CFPW, HOODIE_M), 5);
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:50")) {
            assertTrue(cart.setQty(CFPW, HOODIE_M, 40), "still over the maximum, and still a step the right way");
            assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:40");
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VN0WHERE01:2")) {
            assertTrue(cart.setQty(CFPW, NOWHERE, 5), "an unknown line's quantity is the visitor's to change");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Item: quantity 5. Cart: 5 items.");
        }
    }

    @Test
    public void setQtyOfNoneRemovesTheLine() {
        for (final int none : new int[] {0, -1}) {
            try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:2|VRSY000001:1")) {
                assertTrue(cart.setQty(CFPW, ROSARY, none));
                assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:2");
                assertSaid(request, FacesMessage.SEVERITY_INFO, "Olive Wood Rosary, removed. Cart: 2 items.");
            }
        }
    }

    @Test
    public void removeTakesTheLineOutAndSaysWhatItWas() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VHDY000002:1|VN0WHERE01:3")) {
            assertTrue(cart.remove(CFPW, NOWHERE));
            assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:1");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Item, removed. Cart: 1 item.");
        }
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:1")) {
            assertTrue(cart.remove(CFPW, JOURNAL), "a line that is not there is already gone");
            assertTrue(request.said().isEmpty());
            assertTrue(request.written().isEmpty());
        }
    }

    /** The request's cookie header still names the journal: the page drawn by the command must not. */
    @Test
    public void removingTheLastLineEmptiesTheCartForTheRestOfTheRequest() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VJRN000001:2")) {
            assertEquals(cart.quote(CFPW).itemCount(), 2);
            assertTrue(cart.remove(CFPW, JOURNAL));
            final Cookie cookie = request.onlyWritten();
            assertEquals(cookie.getValue(), "");
            assertEquals(cookie.getMaxAge(), 0, "an empty cart deletes its cookie");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Trip Journal, removed. Your cart is empty.");
            assertEquals(cart.count(CFPW), 0);
            assertEquals(cart.linesText(CFPW), "");
            assertEquals(cart.qtyOf(CFPW, JOURNAL), 0);
            assertFalse(cart.quote(CFPW).hasLines());
            try (CartRequest following = request.next()) {
                assertEquals(cart.count(CFPW), 0);
                assertTrue(following.written().isEmpty());
            }
        }
    }

    @Test
    public void removeUnavailableDropsEveryLineTheQuoteFlags() {
        final String twoStale = "v1|VHDY000002:2|VHDY000010:1|VN0WHERE01:3|VRSY000001:1";
        try (CartRequest request = CartRequest.sending(CFPW, twoStale)) {
            assertFalse(cart.quote(CFPW).payable());
            assertTrue(cart.removeUnavailable(CFPW));
            assertEquals(request.onlyWritten().getValue(), "v1|VHDY000002:2|VRSY000001:1");
            assertSaid(request, FacesMessage.SEVERITY_INFO, "2 unavailable items removed. Cart: 3 items.");
            assertTrue(cart.quote(CFPW).payable(), "afterwards no line of the cart has a problem");
        }
        try (CartRequest request = CartRequest.sending(CFPW, GOLDEN_CART)) {
            assertTrue(cart.removeUnavailable(CFPW));
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Everything in your cart can be ordered.");
            assertTrue(request.written().isEmpty(), "nothing to drop is nothing to write");
        }
        try (CartRequest request = CartRequest.sending(shop.orgId(), "v1|GVCRD00001:2")) {
            assertTrue(shopCart.removeUnavailable(shop.orgId()), "a quantity problem is a flag like any other");
            assertEquals(request.onlyWritten().getMaxAge(), 0);
            assertSaid(request, FacesMessage.SEVERITY_INFO, "1 unavailable item removed. Your cart is empty.");
            assertEquals(shopCart.count(shop.orgId()), 0);
        }
    }

    @Test
    public void clearEmptiesTheCart() {
        try (CartRequest request = CartRequest.sending(CFPW, GOLDEN_CART)) {
            assertTrue(cart.clear(CFPW));
            final Cookie cookie = request.onlyWritten();
            assertEquals(cookie.getName(), "trip_cart_" + CFPW);
            assertEquals(cookie.getMaxAge(), 0);
            assertSaid(request, FacesMessage.SEVERITY_INFO, "Your cart is empty.");
            assertEquals(cart.count(CFPW), 0);
            assertFalse(cart.quote(CFPW).hasLines());
            assertTrue(cart.lines(CFPW).isEmpty());
        }
        try (CartRequest request = CartRequest.open()) {
            assertTrue(cart.add(CFPW, ROSARY, 1));
            assertTrue(cart.clear(CFPW));
            assertNull(cart.lastAdded(CFPW), "what was added and then cleared is not shown as added");
            assertEquals(request.written().size(), 2);
        }
    }

    // ------------------------------------------------------------------ the store's gate

    /** A closed store's visitor may still empty a cart, and may not fill one. */
    @Test
    public void aClosedStoreTakesNothingInAndLetsEverythingOut() {
        final String closed = closedShop.orgId();
        try (CartRequest request = CartRequest.sending(closed, "v1|GVRSY00001:2|GVJRN00001:1")) {
            assertFalse(shopCart.add(closed, GoldenStore.ROSARY, 1));
            assertFalse(shopCart.addAll(closed, "v1|GVRSY00001:1"));
            assertFalse(shopCart.addSheet(closed, "PVRSY00001", Map.of(GoldenStore.ROSARY, "1")));
            assertEquals(request.said(), List.of(STORE_CLOSED, STORE_CLOSED, STORE_CLOSED));
            assertTrue(request.written().isEmpty());
            assertTrue(shopCart.setQty(closed, GoldenStore.ROSARY, 1));
            assertTrue(shopCart.remove(closed, GoldenStore.JOURNAL));
            assertTrue(shopCart.removeUnavailable(closed));
            assertTrue(shopCart.clear(closed));
            assertEquals(shopCart.count(closed), 0);
        }
    }

    @Test
    public void aStoreThatIsNotAvailableRefusesEveryCommand() {
        for (final String orgId : Arrays.asList(noStoreOrg, "no-such-organization", null)) {
            try (CartRequest request = CartRequest.open()) {
                assertFalse(cart.add(orgId, ROSARY, 1));
                assertFalse(cart.addAll(orgId, "v1|VRSY000001:1"));
                assertFalse(cart.addSheet(orgId, FakeStore.ROSARY_ID, Map.of(ROSARY, "1")));
                assertFalse(cart.setQty(orgId, ROSARY, 2));
                assertFalse(cart.setQty(orgId, ROSARY, 0));
                assertFalse(cart.remove(orgId, ROSARY));
                assertFalse(cart.removeUnavailable(orgId));
                assertFalse(cart.clear(orgId));
                assertEquals(request.said(), Collections.nCopies(8, STORE_CLOSED));
                assertTrue(request.written().isEmpty());
            }
        }
    }

    // ------------------------------------------------------------------ the cookie a command writes

    @Test
    public void aCommandsCookieIsHttpOnlyLaxSiteWideThirtyDaysAndHostOnly() {
        try (CartRequest request = CartRequest.open()) {
            assertTrue(cart.add(CFPW, ROSARY, 1));
            final Cookie cookie = request.onlyWritten();
            assertEquals(cookie.getName(), "trip_cart_" + CFPW);
            assertTrue(cookie.isHttpOnly());
            assertEquals(cookie.getAttribute("SameSite"), "Lax");
            assertEquals(cookie.getPath(), "/");
            assertEquals(cookie.getMaxAge(), 2_592_000, "thirty days");
            assertNull(cookie.getDomain(), "no Domain: host-only");
            assertFalse(cookie.getSecure(), "local mode follows the request, and this one is plain http");
            assertTrue(cookie.getValue().matches("[A-Za-z0-9|:]+"), "nothing a cookie value needs quoted");
        }
        try (CartRequest request = CartRequest.open().overTls()) {
            assertTrue(cart.add(CFPW, ROSARY, 1));
            assertTrue(request.onlyWritten().getSecure());
        }
    }

    /** The cookie's name carries the organization: two stores on one host never share a cart or a count. */
    @Test
    public void oneOrganizationsCartIsInvisibleToAnother() {
        final String bottles = "v1|VACM000001:3";
        try (CartRequest request = CartRequest.sending(ACME, bottles).alsoSending(CFPW, "v1|VRSY000001:1")) {
            assertEquals(cart.count(CFPW), 1);
            assertEquals(cart.count(ACME), 3);
            assertEquals(cart.qtyOf(CFPW, FakeStore.ACME_BOTTLE_VARIANT_ID), 0);
            assertTrue(cart.add(CFPW, JOURNAL, 1));
            final Cookie cookie = request.onlyWritten();
            assertEquals(cookie.getName(), "trip_cart_" + CFPW);
            assertEquals(cookie.getValue(), "v1|VRSY000001:1|VJRN000001:1");
            assertEquals(cart.count(ACME), 3, "Acme's cart is as it was");
            final Quote acme = cart.quote(ACME);
            assertEquals(acme.totalCents(), 4500L, "three bottles, and Acme collects no tax");
            assertFalse(acme.taxed());
            assertTrue(acme.payable());
            assertEquals(acme.pickup().getLocationId(), FakeStore.ACME_PICKUP_ID);
        }
        try (CartRequest request = CartRequest.sending(CFPW, bottles)) {
            assertEquals(cart.quote(CFPW).lines().get(0).problems(), List.of(QuoteProblem.of(Code.UNKNOWN_ITEM)),
                    "a neighbor's variant in this store's cart finds nothing");
            assertTrue(request.written().isEmpty());
        }
    }

    /** The deploy's green check fails on a Set-Cookie answered to an anonymous GET: a stale cart is only SHOWN. */
    @Test
    public void aPlainReadNeverWritesTheCookie() {
        try (CartRequest request = CartRequest.sending(CFPW, STALE_CART)) {
            assertFalse(cart.quote(CFPW).payable());
            assertFalse(cart.quoteAt(CFPW, FakeStore.CFPW_PICKUP_ID).payable());
            assertEquals(cart.count(CFPW), 45);
            assertEquals(cart.lines(CFPW).size(), 4);
            assertEquals(cart.qtyOf(CFPW, NOWHERE), 3);
            assertEquals(cart.qtyOfProduct(CFPW, FakeStore.HOODIE_ID), 41);
            assertNull(cart.lastAdded(CFPW));
            assertFalse(cart.linesText(CFPW).isEmpty());
            assertTrue(request.written().isEmpty());
            assertTrue(request.said().isEmpty());
        }
    }

    @Test
    public void aCartThatCannotBeWrittenSaysSo() {
        try (CartRequest request = CartRequest.sending(CFPW, "v1|VRSY000001:2|VN0WHERE01:1").committed()) {
            assertFalse(cart.add(CFPW, JOURNAL, 1));
            assertFalse(cart.setQty(CFPW, ROSARY, 1));
            assertFalse(cart.remove(CFPW, ROSARY));
            assertFalse(cart.removeUnavailable(CFPW));
            assertFalse(cart.clear(CFPW));
            assertEquals(request.said(), Collections.nCopies(5, NOT_SAVED));
            assertTrue(request.written().isEmpty());
            assertEquals(cart.count(CFPW), 3, "the cart is still what the browser holds");
            assertNull(cart.lastAdded(CFPW));
        }
        TestFaces.clear();
        assertFalse(cart.add(CFPW, ROSARY, 1), "off a page request there is no cookie to write");
    }

    // ------------------------------------------------------------------ helpers

    private static Caller nobodyMayBeAsked() {
        throw new IllegalStateException("the anonymous storefront has no caller to ask");
    }

    /** The pure quote of the cached store, at this class's present in the store's own zone. */
    private Quote pure(final String orgId, final List<CartLine> lines, final String pickupId, final Viewer viewer) {
        final StoreSettings settings = DAO.getInstance().getStoreSettings(orgId, Cached.YES).orElseThrow();
        return StoreQuotes.quote(settings, DAO.getInstance().getStoreProducts(orgId, Cached.YES), lines, pickupId,
                viewer, LocalDateTime.ofInstant(now, settings.zone()));
    }

    /** THE pricing rule over the golden store, for an anonymous visitor. */
    private static Quote golden(final List<CartLine> lines, final String pickupId, final Instant at,
            final boolean open) {
        return StoreCartCommands.priced(GoldenStore.settings(), GoldenStore.catalog(), lines, pickupId,
                Viewer.anonymous(), at, open);
    }

    /** A cart of {@code count} id-shaped variants no store sells: what a full, stale cookie looks like. */
    private static String cartOfUnknowns(final int count) {
        final List<CartLine> lines = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            lines.add(new CartLine(String.format("VZZ%07d", i), 1));
        }
        return CartCodec.format(lines);
    }

    /** The request's LAST message: its severity and its one whole sentence. */
    private static void assertSaid(final CartRequest request, final FacesMessage.Severity severity,
            final String sentence) {
        final List<FacesMessage> messages = request.messages();
        assertFalse(messages.isEmpty(), "nothing was said");
        final FacesMessage last = messages.get(messages.size() - 1);
        assertEquals(last.getSummary(), sentence);
        assertEquals(last.getSeverity(), severity);
    }

    /** A refusal: one error sentence, and no cookie. */
    private static void assertRefused(final CartRequest request, final String sentence) {
        assertEquals(request.said(), List.of(sentence));
        assertEquals(request.messages().get(0).getSeverity(), FacesMessage.SEVERITY_ERROR);
        assertTrue(request.written().isEmpty(), "a refused command writes nothing");
    }

    private void assertAddRefused(final String orgId, final String variantId, final int qty, final String sentence) {
        try (CartRequest request = CartRequest.sending(orgId, "v1|VRSY000001:1")) {
            assertFalse(cart.add(orgId, variantId, qty), sentence);
            assertRefused(request, sentence);
            assertNull(cart.lastAdded(orgId));
            assertEquals(cart.linesText(orgId), "v1|VRSY000001:1");
        }
    }

    private void assertAddAllRefused(final String held, final String cartText, final String sentence) {
        try (CartRequest request = CartRequest.sending(CFPW, held)) {
            assertFalse(cart.addAll(CFPW, cartText), sentence);
            assertRefused(request, sentence);
            assertEquals(cart.linesText(CFPW), held, "all or nothing: the cart is as it was");
        }
    }

    private void assertSheetRefused(final String held, final String productId, final Map<String, Object> grid,
            final String sentence) {
        try (CartRequest request = CartRequest.sending(CFPW, held)) {
            assertFalse(cart.addSheet(CFPW, productId, grid), sentence);
            assertRefused(request, sentence);
            assertEquals(cart.linesText(CFPW), held, "all or nothing: the cart is as it was");
        }
    }
}
