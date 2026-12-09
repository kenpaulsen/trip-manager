package org.paulsens.trip.api;

import jakarta.ws.rs.core.Response;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.PaymentCommands;
import org.paulsens.trip.action.StoreOrderFixtures;
import org.paulsens.trip.action.StoreOrderFixtures.Shelf;
import org.paulsens.trip.action.StoreOrderFixtures.Shop;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.api.dto.StoreCartRequest;
import org.paulsens.trip.api.dto.StoreOrderDto;
import org.paulsens.trip.api.dto.StoreQuoteDto;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.store.StoreIds;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.StoreOrderFixtures.SENTINEL;
import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * {@link StoreResource}, the signed-in store API, over the real beans, the real gates and the FAKE processor: a
 * quote priced for THIS caller, the checkout that starts a payment (each refusal as its own code), and the
 * caller's own orders. The checkout's rules are {@code StoreCheckoutCommands}' and are tested with it; what
 * carries risk HERE is the HTTP edge: the same-origin header, the return-URL allow-list (without it the approval
 * flow is an open redirect), the coded refusals, and that an order answers its buyer and the store's staff and is
 * the same 404 to everyone else.
 */
public class StoreResourceTest extends StoreApiSupport {

    private static final String RETURN_URL = "https://visitqueenofpeace.com/store/return.jsf";

    private Shop counter;
    private Shelf shelf;
    private StoreProduct freebie;
    private Shop rival;
    private Shop dark;
    private Person buyer;
    private Person stranger;
    private StoreOrder older;
    private StoreOrder newer;
    private StoreOrder elsewhere;
    private StoreOrder someoneElses;

    private StoreResource resource;

    @BeforeClass
    public void openTheStoresAndPlaceSomeOrders() {
        FakeData.initFakeData();
        FakeData.addFakeData();
        counter = StoreOrderFixtures.openShop("Counter", "America/Chicago");
        StoreOrderFixtures.publishPolicies(counter);
        shelf = StoreOrderFixtures.shelf(counter);
        freebie = StoreOrderFixtures.saved(StoreProduct.builder().orgId(counter.orgId())
                .productId(StoreIds.newId()).title("Free Bookmark").status(ProductStatus.ACTIVE)
                .visibility(ProductVisibility.EVERYONE)
                .variants(List.of(StoreVariant.builder().variantId(StoreIds.newId()).priceCents(0L).build()))
                .build());
        rival = StoreOrderFixtures.openShop("Rival", "America/Chicago");
        StoreOrderFixtures.publishPolicies(rival);
        dark = StoreOrderFixtures.shop("Dark", "America/Chicago");
        buyer = shelf.traveler();
        stranger = TenancyFixtures.savedPerson("Stranger");

        final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        older = StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(counter, now.minusDays(2), buyer.getId(),
                "Buyer One", buyer.getEmail()));
        newer = StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(counter, now.minusDays(1), buyer.getId(),
                "Buyer One", buyer.getEmail()));
        elsewhere = StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(rival, now.minusHours(5), buyer.getId(),
                "Buyer One", buyer.getEmail()));
        someoneElses = StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(counter, now.minusHours(3),
                Person.Id.from(SENTINEL + "-other-buyer"), SENTINEL + " Other Buyer",
                SENTINEL + "-other@example.com"));
    }

    @BeforeMethod
    public void bindTheBeansARequestNeeds() {
        aStoreRequestFrom("203.0.113.77");
        bindWhatACheckoutFetches();
        Mockito.when(request.getHeader("User-Agent")).thenReturn("StoreResourceTest/1.0");
        resource = as(buyer);
    }

    /** A fresh resource for {@code person}: one instance serves one caller. */
    private StoreResource as(final Person person) {
        signedInAs(person.getId());
        // anonymous() takes the session away for good: hand it back for whoever signs in after it.
        Mockito.when(request.getSession(false)).thenReturn(session);
        return resource(new StoreResource());
    }

    private StoreResource asNobody() {
        anonymous();
        return resource(new StoreResource());
    }

    private static String variantOf(final StoreProduct product) {
        return product.getVariants().get(0).getVariantId();
    }

    private static StoreCartRequest cart(final StoreProduct... products) {
        return new StoreCartRequest(List.of(products).stream()
                .map(product -> new StoreCartRequest.Line(variantOf(product), 1)).toList(), null, null, null, null,
                null, null);
    }

    private static StoreCartRequest checkout(final long expectedTotalCents, final Boolean acceptTerms,
            final String returnUrl, final StoreProduct... products) {
        return new StoreCartRequest(cart(products).lines(), null, null, expectedTotalCents, acceptTerms, null,
                returnUrl);
    }

    private StoreQuoteDto quote(final StoreResource caller, final String orgId, final StoreCartRequest body) {
        final Response response = caller.quote(orgId, body);
        assertOk(response);
        return (StoreQuoteDto) response.getEntity();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(final Response response) {
        return (Map<String, Object>) response.getEntity();
    }

    @SuppressWarnings("unchecked")
    private static List<StoreOrderDto> orders(final Response response) {
        return (List<StoreOrderDto>) response.getEntity();
    }

    /** The one miss of this API: the storefront's own words, so the two never differ on what is not there. */
    private void assertTheMiss(final Response response) {
        assertError(response, 404, ApiErrors.NOT_FOUND);
        Assert.assertEquals(response.getEntity(), Map.of("error", "NOT_FOUND", "message", "Not found."));
    }

    // ------------------------------------------------------------------ the quote

    @Test
    public void theQuoteIsPricedForTheCallerWhoMayBeShownWhatTheStorefrontWithholds() {
        final StoreCartRequest cart = cart(shelf.mug(), shelf.members(), shelf.gear());

        // The trip's traveler: all three are theirs to buy. 15.00 + 21.00 + 22.00 = 58.00, and 4.785 tax is 4.79.
        final StoreQuoteDto mine = quote(resource, counter.orgId(), cart);
        Assert.assertEquals(mine.lines().stream().map(StoreQuoteDto.Line::title).toList(),
                List.of("Travel Mug", SENTINEL + " Members Tee", SENTINEL + " Trip Gear Cap"));
        Assert.assertEquals(mine.subtotalCents(), 5800L);
        Assert.assertEquals(mine.taxCents(), 479L);
        Assert.assertEquals(mine.totalCents(), 6279L);
        Assert.assertTrue(mine.payable());
        Assert.assertEquals(mine.lines().get(2).notices().stream().map(StoreQuoteDto.Notice::code).toList(),
                List.of("TRIP_GEAR"));

        // Signed in, but on no trip: the members' product is theirs, the trip gear is withheld.
        final StoreQuoteDto strangers = quote(as(stranger), counter.orgId(), cart);
        Assert.assertEquals(strangers.lines().get(1).title(), SENTINEL + " Members Tee");
        Assert.assertEquals(strangers.lines().get(2), new StoreQuoteDto.Line(variantOf(shelf.gear()), 1, null, null,
                null, 0L, 0L, 0L, null, strangers.lines().get(2).problems(), List.of()));
        Assert.assertEquals(strangers.lines().get(2).problems().get(0).code(), "NOT_VISIBLE");
        Assert.assertEquals(strangers.subtotalCents(), 3600L);
        Assert.assertFalse(strangers.payable());

        // Nobody signed in (the filter refuses that before the resource; the bean's own answer is the anonymous one).
        final StoreQuoteDto nobodys = quote(asNobody(), counter.orgId(), cart);
        Assert.assertEquals(nobodys.lines().stream().map(StoreQuoteDto.Line::title).toList(),
                Arrays.asList("Travel Mug", null, null));
    }

    @Test
    public void theQuoteReadsItsLinesElseItsCartTextAndNeverAPriceFromTheClient() {
        final String mug = variantOf(shelf.mug());
        final List<StoreCartRequest.Line> lines = new ArrayList<>(List.of(new StoreCartRequest.Line(mug, 2),
                new StoreCartRequest.Line(null, 1), new StoreCartRequest.Line(mug, null),
                new StoreCartRequest.Line(mug, 500), new StoreCartRequest.Line("<script>", 1)));
        lines.add(null);

        final StoreQuoteDto byLines = quote(resource, counter.orgId(), new StoreCartRequest(lines,
                "v1|" + variantOf(shelf.candle()) + ":1", StoreOrderFixtures.pickupId("Counter"), null, null, null,
                null));
        Assert.assertEquals(byLines.lines().size(), 1, "the lines win over the text; junk lines are dropped");
        Assert.assertEquals(byLines.lines().get(0).qty(), 99, "merged and clamped like the cookie's");
        Assert.assertEquals(byLines.lines().get(0).unitCents(), 1500L);

        final StoreQuoteDto byText = quote(resource, counter.orgId(), new StoreCartRequest(List.of(),
                "v1|" + mug + ":3", null, null, null, null, null));
        Assert.assertEquals(byText.subtotalCents(), 4500L);
        Assert.assertEquals(byText.pickup().id(), StoreOrderFixtures.pickupId("Counter"));
        Assert.assertEquals(quote(resource, counter.orgId(), new StoreCartRequest(null, "garbage", null, null, null,
                null, null)).problems().get(0).code(), "EMPTY_CART");
        Assert.assertEquals(quote(resource, counter.orgId(), null).problems().get(0).code(), "EMPTY_CART");
    }

    @Test
    public void aQuoteOfAStoreThatIsNotThereOrNotOnThisHostIsTheMiss() {
        for (final String absent : new String[] {dark.orgId(), UUID.randomUUID().toString(), "", " ", null,
                FakeData.BETA_ORG_ID}) {
            assertTheMiss(resource.quote(absent, cart(shelf.mug())));
            assertTheMiss(resource.checkout(absent, CSRF_OK, checkout(1624L, true, RETURN_URL, shelf.mug())));
        }
        final SiteContext rivalsHost = TenancyFixtures.siteOf(rival.orgId()).forApiClient();
        assertTheMiss(onSite(rivalsHost, () -> resource.quote(counter.orgId(), cart(shelf.mug()))));
        assertTheMiss(onSite(rivalsHost,
                () -> resource.checkout(counter.orgId(), CSRF_OK, checkout(1624L, true, RETURN_URL, shelf.mug()))));
        assertOk(onSite(TenancyFixtures.siteOf(counter.orgId()).forApiClient(),
                () -> resource.quote(counter.orgId(), cart(shelf.mug()))));
    }

    // ------------------------------------------------------------------ checkout: the refusals

    @Test
    public void checkoutNeedsTheSameOriginHeaderBeforeAnythingElse() {
        for (final String header : new String[] {null, "", "0", "true"}) {
            assertError(resource.checkout(counter.orgId(), header, checkout(1624L, true, RETURN_URL, shelf.mug())),
                    403, ApiErrors.CSRF);
            // Before the organization is even looked at: a missing header says nothing about a store.
            assertError(resource.checkout(dark.orgId(), header, null), 403, ApiErrors.CSRF);
        }
    }

    @Test
    public void checkoutRefusesABodyWithoutATotalAndAReturnUrlThePaymentsRuleRejects() {
        assertError(resource.checkout(counter.orgId(), CSRF_OK, null), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.checkout(counter.orgId(), CSRF_OK, cart(shelf.mug())), 400, ApiErrors.BAD_REQUEST);

        // The open-redirect guard is the payments API's own rule, not a copy of it.
        for (final String url : new String[] {null, "", "https://evil.example/return",
                "https://visitqueenofpeace.com.evil.example/store/return.jsf", "//visitqueenofpeace.com/x",
                "javascript:alert(1)", "http://visitqueenofpeace.com/store/return.jsf"}) {
            Assert.assertFalse(url != null && PaymentsResource.isAllowed(url), String.valueOf(url));
            final Response refused = resource.checkout(counter.orgId(), CSRF_OK,
                    checkout(1624L, true, url, shelf.mug()));
            assertError(refused, 400, ApiErrors.BAD_REQUEST);
            Assert.assertEquals(body(refused).get("message"), "returnUrl must start with a configured allowed prefix.",
                    String.valueOf(url));
        }
        Assert.assertTrue(PaymentsResource.isAllowed(RETURN_URL));
        Assert.assertTrue(DAO.getInstance().getStoreOrdersOfBuyer(buyer.getId()).stream()
                .allMatch(order -> List.of(older, newer, elsewhere).stream()
                        .anyMatch(known -> known.getOrderId().equals(order.getOrderId()))
                        || order.getCreatedAt().isAfter(newer.getCreatedAt())), "a refused start wrote no order");
    }

    @Test
    public void eachRefusedStartIsACodedProblem() {
        // Nobody signed in.
        final Response anonymous = asNobody().checkout(counter.orgId(), CSRF_OK,
                checkout(1624L, true, RETURN_URL, shelf.mug()));
        assertError(anonymous, 401, ApiErrors.NOT_AUTHENTICATED);
        Assert.assertEquals(body(anonymous).get("message"), "Sign in to place your order.");

        // The terms were not ticked: no assent is built at all.
        for (final Boolean unticked : new Boolean[] {null, Boolean.FALSE}) {
            assertError(as(buyer).checkout(counter.orgId(), CSRF_OK, checkout(1624L, unticked, RETURN_URL,
                    shelf.mug())), 400, "TERMS_REQUIRED");
        }
        // The total the buyer saw is not the total now: 15.00 + 1.24 is 16.24.
        final Response moved = as(buyer).checkout(counter.orgId(), CSRF_OK,
                checkout(1500L, true, RETURN_URL, shelf.mug()));
        assertError(moved, 409, "TOTAL_CHANGED");
        Assert.assertTrue(String.valueOf(body(moved).get("message")).contains("$16.24"), "the sentence names it");
        // The cart has a problem: empty, or a line this buyer may not be shown.
        assertError(as(buyer).checkout(counter.orgId(), CSRF_OK, checkout(0L, true, RETURN_URL)), 400,
                "NOT_PAYABLE");
        final Response withheld = as(stranger).checkout(counter.orgId(), CSRF_OK,
                checkout(3812L, true, RETURN_URL, shelf.mug(), shelf.gear()));
        assertError(withheld, 400, "NOT_PAYABLE");
        Assert.assertFalse(String.valueOf(body(withheld).get("message")).contains(SENTINEL),
                "the sentence names no product the buyer may not be shown");
        // A dry run on the sandbox is the store's staff's alone.
        final StoreCartRequest sandbox = new StoreCartRequest(cart(shelf.mug()).lines(), null, null, 1624L, true,
                true, RETURN_URL);
        assertError(as(buyer).checkout(counter.orgId(), CSRF_OK, sandbox), 403, ApiErrors.FORBIDDEN);
    }

    /**
     * The store was open as far as the cached answer knew and is closed on the fresh read the start makes: money
     * is about to move, so the start refuses with its own code and the client quotes again.
     */
    @Test
    public void aStoreThatClosedSinceTheCachedAnswerIsA409() {
        final StoreSettings closed = StoreOrderFixtures.settingsOf(counter.orgId());
        closed.setEnabled(false);
        final DAO stale = Mockito.spy(DAO.getInstance());
        Mockito.doReturn(Optional.of(closed)).when(stale).getStoreSettings(counter.orgId(), Cached.NO);
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(stale);

            final Response refused = resource.checkout(counter.orgId(), CSRF_OK,
                    checkout(1624L, true, RETURN_URL, shelf.mug()));

            assertError(refused, 409, "STORE_CLOSED");
            Assert.assertEquals(body(refused).get("message"), "This store is not taking orders right now.");
        }
    }

    @Test
    public void aPickupLocationMustBeNamedWhenTheStoreHasSeveral() {
        final Shop twin = StoreOrderFixtures.openShop("Twin", "America/Chicago");
        StoreOrderFixtures.publishPolicies(twin);
        final StoreSettings settings = StoreOrderFixtures.settingsOf(twin.orgId());
        final List<PickupLocation> locations = new ArrayList<>(settings.getPickupLocations());
        locations.add(StoreOrderFixtures.texasLocation("PKTWIN2"));
        settings.setPickupLocations(locations);
        settings.setCollectsTax(false);
        settings.setTaxMode(TaxMode.NONE);
        StoreOrderFixtures.saveSettings(settings);
        final StoreProduct mug = StoreOrderFixtures.shelf(twin).mug();

        assertError(resource.checkout(twin.orgId(), CSRF_OK, checkout(1500L, true, RETURN_URL, mug)), 400,
                "PICKUP_REQUIRED");
        final StoreCartRequest named = new StoreCartRequest(cart(mug).lines(), null, "PKTWIN2", 1500L, true, null,
                RETURN_URL);
        assertOk(as(buyer).checkout(twin.orgId(), CSRF_OK, named));
    }

    // ------------------------------------------------------------------ checkout: the start

    @Test
    public void checkoutAnswersThePaymentsStartBodyAndItsCompletionWritesTheOrder() {
        final Response started = resource.checkout(counter.orgId(), CSRF_OK,
                checkout(1624L, true, RETURN_URL, shelf.mug()));

        assertOk(started);
        final Map<String, Object> start = body(started);
        Assert.assertEquals(new ArrayList<>(start.keySet()), List.of("paymentId", "approvalUrl", "publishableKey",
                "clientSecret", "merchantName", "orderId", "orderNumber"), "the payments API's start, then the order");
        final String paymentId = (String) start.get("paymentId");
        final String orderId = (String) start.get("orderId");
        Assert.assertNotNull(paymentId);
        Assert.assertTrue(start.get("approvalUrl") != null
                || (start.get("clientSecret") != null && start.get("publishableKey") != null),
                "an approval address, or what the native sheet needs: " + start);
        Assert.assertTrue(orderId.endsWith("-" + paymentId), orderId);
        Assert.assertTrue(String.valueOf(start.get("orderNumber")).matches("\\d{4}-[0-9A-HJKMNP-TV-Z]{4}"));
        // The buyer is charged exactly the quote's total: the store adds no fee.
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElseThrow();
        Assert.assertEquals(payment.getOrgId(), counter.orgId());
        Assert.assertEquals(payment.getPayerId(), buyer.getId());
        Assert.assertEquals(payment.getOrder().getTotalCents(), 1624L);
        Assert.assertEquals(payment.getOrder().getAcceptance().getIp(), "203.0.113.77");
        Assert.assertEquals(payment.getOrder().getAcceptance().getUserAgent(), "StoreResourceTest/1.0");
        assertTheMiss(resource.order(counter.orgId(), orderId));

        // Completed exactly like any payment; the completion writes the order.
        Assert.assertEquals(new PaymentCommands(this::buyerCaller).completePayment(paymentId, null).getStatus(),
                "recorded");
        final Response read = as(buyer).order(counter.orgId(), orderId);
        assertOk(read);
        final StoreOrderDto order = (StoreOrderDto) read.getEntity();
        Assert.assertEquals(order.orderNumber(), start.get("orderNumber"));
        Assert.assertEquals(order.status(), "NEW");
        Assert.assertEquals(List.of(order.subtotalCents(), order.taxCents(), order.totalCents()),
                List.of(1500L, 124L, 1624L));
        Assert.assertEquals(order.lines().get(0).title(), "Travel Mug");
        Assert.assertEquals(order.pickup().id(), StoreOrderFixtures.pickupId("Counter"));
        final List<String> listed = orders(as(buyer).orders(counter.orgId())).stream().map(StoreOrderDto::orderId)
                .toList();
        Assert.assertTrue(listed.contains(orderId), "the new order is among the buyer's own");
        Assert.assertEquals(listed, listed.stream().sorted(Comparator.reverseOrder()).toList(),
                "newest first: an order id starts with its instant");
    }

    private Caller buyerCaller() {
        return TenancyFixtures.callerFor(buyer);
    }

    @Test
    public void anOrderThatCostsNothingIsRecordedAtOnceAndAnswersItsCompletion() {
        final Response started = resource.checkout(counter.orgId(), CSRF_OK,
                checkout(0L, true, RETURN_URL, freebie));

        assertOk(started);
        final Map<String, Object> done = body(started);
        Assert.assertEquals(new ArrayList<>(done.keySet()),
                List.of("status", "message", "paymentId", "orderId", "orderNumber"), "nothing to approve");
        Assert.assertEquals(done.get("status"), "recorded");
        final Response read = as(buyer).order(counter.orgId(), (String) done.get("orderId"));
        assertOk(read);
        Assert.assertEquals(((StoreOrderDto) read.getEntity()).totalCents(), 0L);
    }

    // ------------------------------------------------------------------ the caller's orders

    @Test
    public void theOrderListHoldsOnlyTheCallersOrdersWithThatOrganization() {
        final Response mine = resource.orders(counter.orgId());
        assertOk(mine);
        final List<String> ids = orders(mine).stream().map(StoreOrderDto::orderId).toList();

        Assert.assertTrue(ids.containsAll(List.of(newer.getOrderId(), older.getOrderId())), ids.toString());
        Assert.assertTrue(ids.indexOf(newer.getOrderId()) < ids.indexOf(older.getOrderId()), "newest first");
        Assert.assertFalse(ids.contains(someoneElses.getOrderId()), "another buyer's order of the same store");
        Assert.assertFalse(ids.contains(elsewhere.getOrderId()), "the caller's own order with ANOTHER organization");
        Assert.assertTrue(orders(mine).stream().allMatch(order -> counter.orgId().equals(order.orgId())));
        Assert.assertEquals(orders(resource.orders(rival.orgId())).stream().map(StoreOrderDto::orderId).toList(),
                List.of(elsewhere.getOrderId()));
        Assert.assertEquals(orders(resource.orders(dark.orgId())), List.of(), "a closed store's orders stay readable");
        Assert.assertFalse(DAO.getInstance().getMapper().valueToTree(mine.getEntity()).toString().contains(SENTINEL));

        // The store's own admin has bought nothing: the list is a buyer's, never the staff's.
        Assert.assertEquals(orders(as(counter.admin()).orders(counter.orgId())), List.of());
        Assert.assertEquals(orders(as(stranger).orders(counter.orgId())), List.of());
        Assert.assertEquals(orders(asNobody().orders(counter.orgId())), List.of());
    }

    @Test
    public void theOrderListNeedsAnOrganizationThisHostReaches() {
        for (final String blank : new String[] {null, "", "  "}) {
            assertError(resource.orders(blank), 400, ApiErrors.BAD_REQUEST);
        }
        final SiteContext rivalsHost = TenancyFixtures.siteOf(rival.orgId()).forApiClient();
        assertTheMiss(onSite(rivalsHost, () -> resource.orders(counter.orgId())));
        Assert.assertEquals(orders(onSite(rivalsHost, () -> resource.orders(rival.orgId()))).size(), 1);
    }

    @Test
    public void anOrderAnswersItsBuyerAndTheStoresStaffAndIsTheSameMissToEveryoneElse() {
        final String orderId = newer.getOrderId();

        final Response mine = resource.order(counter.orgId(), orderId);
        assertOk(mine);
        final StoreOrderDto dto = (StoreOrderDto) mine.getEntity();
        Assert.assertEquals(dto.orderId(), orderId);
        Assert.assertEquals(dto.orderNumber(), newer.getOrderNumber());
        Assert.assertEquals(dto.orgId(), counter.orgId());
        Assert.assertEquals(dto.status(), OrderStatus.NEW.name());
        Assert.assertEquals(dto.createdAt(), newer.getCreatedAt().toString());
        Assert.assertEquals(dto.totalCents(), 1500L);
        Assert.assertTrue(dto.pageUrl().startsWith("http") && dto.pageUrl().contains("order=" + orderId));
        // The store's staff read any order of THEIR store; a site administrator manages any available store.
        Assert.assertEquals(as(counter.admin()).order(counter.orgId(), orderId).getEntity(), dto);
        signedInAsSiteAdmin(Person.Id.from("store-resource-site-admin"));
        Mockito.when(request.getSession(false)).thenReturn(session);
        Assert.assertEquals(resource(new StoreResource()).order(counter.orgId(), orderId).getEntity(), dto);

        final List<Response> misses = new ArrayList<>(List.of(
                as(stranger).order(counter.orgId(), orderId),
                as(rival.admin()).order(counter.orgId(), orderId),
                as(dark.admin()).order(counter.orgId(), orderId),
                asNobody().order(counter.orgId(), orderId),
                // Another buyer's order of the same store, to a buyer of that store.
                as(buyer).order(counter.orgId(), someoneElses.getOrderId()),
                // The right id under the wrong organization, for its buyer and for that organization's staff.
                as(buyer).order(rival.orgId(), orderId),
                as(rival.admin()).order(rival.orgId(), orderId),
                as(buyer).order(counter.orgId(), "20260101000000-no-such-payment"),
                as(buyer).order(counter.orgId(), ""),
                as(buyer).order("", orderId),
                as(buyer).order(null, null)));
        final SiteContext rivalsHost = TenancyFixtures.siteOf(rival.orgId()).forApiClient();
        misses.add(onSite(rivalsHost, () -> as(buyer).order(counter.orgId(), orderId)));
        misses.add(onSite(rivalsHost, () -> as(counter.admin()).order(counter.orgId(), orderId)));
        final Response missing = as(buyer).order(counter.orgId(), "20260101000000-" + UUID.randomUUID());
        for (final Response miss : misses) {
            assertTheMiss(miss);
            Assert.assertEquals(miss.getEntity(), missing.getEntity());
            Assert.assertEquals(miss.getHeaders(), missing.getHeaders());
        }
    }

    @Test
    public void anAnswerEchoesTheStoreMediaTypeWhenAskedForIt() {
        assertPlainJsonType(resource.orders(counter.orgId()));
        accepting(ApiMediaTypes.STORE_V1);
        final StoreResource versioned = as(buyer);
        assertVersionedType(versioned.orders(counter.orgId()), ApiMediaTypes.STORE_V1);
        assertVersionedType(versioned.quote(counter.orgId(), cart(shelf.mug())), ApiMediaTypes.STORE_V1);
        assertVersionedType(versioned.order(counter.orgId(), "nothing"), ApiMediaTypes.STORE_V1);
        assertVersionedType(versioned.checkout(counter.orgId(), null, null), ApiMediaTypes.STORE_V1);
    }
}
