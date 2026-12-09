package org.paulsens.trip.api;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.mockito.Mockito;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.action.StoreAccess;
import org.paulsens.trip.action.StoreCartCommands;
import org.paulsens.trip.action.StoreCatalog;
import org.paulsens.trip.action.StoreCheckoutCommands;
import org.paulsens.trip.action.StoreOrderAdminCommands;
import org.paulsens.trip.action.StoreOrderFixtures;
import org.paulsens.trip.action.StoreOrders;
import org.paulsens.trip.action.StorePictureCommands;
import org.paulsens.trip.action.StoreProductCommands;
import org.paulsens.trip.action.StoreReportCommands;
import org.paulsens.trip.action.StoreSettingsCommands;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.action.TestCallers;
import org.paulsens.trip.api.dto.StoreCartRequest;
import org.paulsens.trip.api.dto.StoreOrderDto;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.QuoteProblem;
import org.paulsens.trip.store.StoreReports;
import org.paulsens.trip.store.Viewer;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The regression net for "Organization is THE tenancy boundary" over the whole store: EVERY read of it (the
 * catalog, the cart's quote, a buyer's orders, the staff's lists, the reports, and both REST resources) is asked
 * with one organization's ids under the OTHER organization's id, in both directions, by everyone who could ask,
 * on each kind of host. Nothing may cross: not a product, a variant, a pickup location, an order, a payment, a
 * trip's title or a figure.
 *
 * <p>The two organizations are the seeded pair with the difference that matters in production: Acme has a site
 * of its own (and so is NOT reached on a shared host), CFPW has none (and is). Both stores are open. One buyer
 * has an order with each. The orders are placed 200 days back and already handed over, so they stay off every
 * list another class reads from these shared organizations.
 */
public class StoreTenancyTest extends StoreApiSupport {

    private static final String RETURN_URL = "https://visitqueenofpeace.com/store/return.jsf";

    /** One organization's store, by the ids a request could name. */
    private record Side(String name, String orgId, String productId, String variantId, String pickupId,
            String tripId, String processorId, Person.Id staff, StoreProduct product, StoreOrder order, String day) {

        /** Everything of this side that must never show in an answer about the other. */
        private List<String> marks() {
            return List.of(orgId, productId, variantId, pickupId, product.getTitle(), product.getSlug(),
                    order.getOrderId(), order.getPaymentId());
        }
    }

    /** Somebody who could ask: by what they are, with the person behind them (none for a visitor). */
    private record Who(String name, Person.Id id, boolean siteAdmin, Supplier<Caller> caller) {
    }

    private Side cfpw;
    private Side acme;
    private Person buyer;
    private List<Who> everyone;

    @BeforeClass
    public void seedBothStoresAndOneBuyerOfBoth() {
        FakeData.initFakeData();
        FakeData.addFakeData();
        buyer = TenancyFixtures.savedPerson("TenancyBuyer");
        // Store Admins of the test's own: a re-seed makes the seeded personas anew, without their grants.
        final Person.Id cfpwStaff = TestCallers.grant(PrivilegeCommands.STORE_ADMIN, FakeData.CFPW_ORG_ID);
        final Person.Id acmeStaff = TestCallers.grant(PrivilegeCommands.STORE_ADMIN, FakeData.ACME_ORG_ID);
        cfpw = side("CFPW", FakeData.CFPW_ORG_ID, FakeStore.ROSARY_ID, FakeStore.ROSARY_VARIANT_ID,
                FakeStore.CFPW_PICKUP_ID, FakeData.FAKE_TRIP_ID, FakeData.CFPW_PROCESSOR_ID, cfpwStaff,
                FakeData.ACME_TRIP_ID);
        acme = side("Acme", FakeData.ACME_ORG_ID, FakeStore.ACME_BOTTLE_ID, FakeStore.ACME_BOTTLE_VARIANT_ID,
                FakeStore.ACME_PICKUP_ID, FakeData.ACME_TRIP_ID, FakeData.ACME_PROCESSOR_ID, acmeStaff,
                FakeData.FAKE_TRIP_ID);
        everyone = List.of(
                new Who("a visitor", null, false, StoreTenancyTest::nobody),
                new Who("the buyer of both", buyer.getId(), false, () -> TenancyFixtures.callerFor(buyer)),
                new Who("CFPW's store admin", cfpwStaff, false, () -> TestCallers.person(cfpwStaff)),
                new Who("Acme's store admin", acmeStaff, false, () -> TestCallers.person(acmeStaff)),
                new Who("a site administrator", TestCallers.SITE_ADMIN_ID, true, TestCallers::siteAdmin));
    }

    private static Caller nobody() {
        return new Caller(null, false, AuditActor.system(), new PrivilegeCommands());
    }

    /**
     * One side with an order of the buyer's whose line names a trip of the OTHER organization (as a corrupt or
     * hand-written row could), and the payment that wrote it.
     */
    private Side side(final String name, final String orgId, final String productId, final String variantId,
            final String pickupId, final String tripId, final String processorId, final Person.Id staff,
            final String foreignTripId) {
        final StoreProduct product = DAO.getInstance().getStoreProduct(orgId, productId, Cached.NO).orElseThrow();
        final ZoneId zone = StoreOrderFixtures.settingsOf(orgId).zone();
        final LocalDateTime placedAt = LocalDateTime.now(ZoneOffset.UTC).minusDays(200).withHour(18).withNano(0);
        final OrderLine line = StoreOrderFixtures.exempt(productId, product.getTitle(), TaxCategory.GENERAL, 1500L, 1,
                "NOT_COLLECTED");
        line.setVariantId(variantId);
        line.setTripIds(List.of(foreignTripId));
        final StoreOrder order = StoreOrderFixtures.order(orgId, zone, placedAt, buyer.getId(), "Tess Tenancy",
                "tess.tenancy@example.com", null, TaxMode.NONE, line);
        order.setStatus(OrderStatus.PICKED_UP);
        order.setPickedUpAt(placedAt.plusDays(1));
        order.setPickedUpBy(staff);
        StoreOrderFixtures.create(order);
        final Payment payment = Payment.builder().paymentId(order.getPaymentId()).orgId(orgId)
                .payerId(buyer.getId()).processorType(ProcessorType.FAKE).captureId("cap-" + name)
                .status(Payment.Status.RECORDED).createdAt(placedAt).capturedAt(placedAt).recordedAt(placedAt)
                .allocations(List.of()).totalChargedCents(1500L).build();
        payment.setOrder(PendingOrder.builder().orderId(order.getOrderId()).orderNumber(order.getOrderNumber())
                .lines(order.getLines()).subtotalCents(1500L).totalCents(1500L).taxMode(TaxMode.NONE)
                .createdAt(placedAt).finalizedAt(placedAt).build());
        try {
            Assert.assertTrue(DAO.getInstance().createPayment(payment));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        final String day = placedAt.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDate().toString();
        return new Side(name, orgId, productId, variantId, pickupId, tripId, processorId, staff, product, order, day);
    }

    @BeforeMethod
    public void bindTheBeansARequestNeeds() {
        aStoreRequestFrom("203.0.113.88");
        bindWhatACheckoutFetches();
    }

    // ------------------------------------------------------------------ the walk's frame

    /**
     * What the walk takes for granted about the two SEEDED stores, which every class shares and none restores:
     * said here in so many words, so that a class which closed a seeded store or published Acme a policy reads
     * as a changed fixture and not as a tenancy leak.
     */
    private void assertTheSeededStoresStand() {
        final String changed = "FIXTURE CHANGED, not a leak: another class left the seeded stores altered: ";
        final StoreAccess access = new StoreAccess(StoreTenancyTest::nobody);
        final StoreCatalog catalog = new StoreCatalog(StoreTenancyTest::nobody);
        for (final Side side : List.of(cfpw, acme)) {
            Assert.assertTrue(access.isOpen(side.orgId()), changed + side.name() + "'s store is not open");
            Assert.assertNotNull(catalog.product(side.orgId(), side.productId()),
                    changed + side.name() + "'s product " + side.productId() + " is not listed");
        }
        Assert.assertTrue(catalog.hasPolicies(cfpw.orgId()), changed + "CFPW's policies are not published");
        Assert.assertFalse(catalog.hasPolicies(acme.orgId()), changed + "Acme has published policies");
    }

    /** Both directions: CFPW's store asked with Acme's ids, and Acme's with CFPW's. */
    private List<Side[]> directions() {
        return List.of(new Side[] {cfpw, acme}, new Side[] {acme, cfpw});
    }

    /** The hosts a page is served on: each organization's own, and one that several share. */
    private static List<SiteContext> pageHosts() {
        return List.of(TenancyFixtures.siteOf(FakeData.ACME_ORG_ID), TenancyFixtures.siteOf(FakeData.CFPW_ORG_ID),
                SiteContext.shared("shared.example.test"));
    }

    /** Runs {@code walk} for each direction, on each page host and with no host bound at all. */
    private void everywhere(final BiConsumer<Side, Side> walk) {
        assertTheSeededStoresStand();
        for (final Side[] pair : directions()) {
            walk.accept(pair[0], pair[1]);
            for (final SiteContext host : pageHosts()) {
                TenancyFixtures.runOnSite(host, () -> walk.accept(pair[0], pair[1]));
            }
        }
    }

    private static void assertOwn(final List<StoreProduct> products, final Side mine, final Side theirs,
            final String what) {
        Assert.assertTrue(products.stream().allMatch(product -> mine.orgId().equals(product.getOrgId())), what);
        Assert.assertTrue(products.stream().noneMatch(product -> theirs.productId().equals(product.getProductId())),
                what);
    }

    private static void assertOwnOrders(final List<StoreOrder> orders, final Side mine, final String what) {
        Assert.assertTrue(orders.stream().allMatch(order -> mine.orgId().equals(order.getOrgId())), what);
    }

    private static void assertNoMarkOf(final Side theirs, final Object answer, final String what) {
        final String text = answer instanceof String ? (String) answer
                : DAO.getInstance().getMapper().valueToTree(answer).toString();
        for (final String mark : theirs.marks()) {
            Assert.assertFalse(text.contains(mark), what + " holds " + theirs.name() + "'s '" + mark + "': " + text);
        }
    }

    // ------------------------------------------------------------------ the catalog

    @Test
    public void theCatalogOfOneStoreNeverHoldsAnotherStoresProduct() {
        everywhere(this::walkTheCatalog);
    }

    private void walkTheCatalog(final Side mine, final Side theirs) {
        for (final Who who : everyone) {
            final StoreCatalog catalog = new StoreCatalog(who.caller());
            final String what = who.name() + " in " + mine.name();
            Assert.assertNull(catalog.product(mine.orgId(), theirs.productId()), what + ": a foreign product id");
            Assert.assertNull(catalog.product(mine.orgId(), theirs.product().getSlug()), what + ": a foreign slug");
            final StoreProduct own = catalog.product(mine.orgId(), mine.productId());
            Assert.assertEquals(own.getOrgId(), mine.orgId(), what);
            final List<StoreProduct> shelf = catalog.catalog(mine.orgId(), null);
            Assert.assertFalse(shelf.isEmpty(), what);
            assertOwn(shelf, mine, theirs, what);
            assertOwn(catalog.catalog(mine.orgId(), theirs.product().getCategory()), mine, theirs, what);
            assertOwn(catalog.tripGear(mine.orgId()), mine, theirs, what);
            final StoreProduct featured = catalog.featured(mine.orgId());
            Assert.assertTrue(featured == null || mine.orgId().equals(featured.getOrgId()), what);
            Assert.assertTrue(catalog.settings(mine.orgId()).getCategories().containsAll(
                    catalog.categories(mine.orgId())), what);
            Assert.assertEquals(catalog.settings(mine.orgId()).getOrgId(), mine.orgId(), what);
            Assert.assertNull(catalog.settings(mine.orgId()).pickup(theirs.pickupId()), what);
            Assert.assertTrue(own.getVariants().contains(catalog.variantFor(own, theirs.variantId())),
                    what + ": a foreign variant id falls back to one of the product's own");
            Assert.assertNotEquals(catalog.storeName(mine.orgId()), catalog.storeName(theirs.orgId()), what);
        }
    }

    /** CFPW has published its two policies and Acme none: Acme's store shows no policy, never CFPW's. */
    @Test
    public void aStoresPoliciesAreItsOwnOrganizationsAlone() {
        assertTheSeededStoresStand();
        for (final Who who : everyone) {
            final StoreCatalog catalog = new StoreCatalog(who.caller());
            Assert.assertTrue(catalog.hasPolicies(cfpw.orgId()), who.name());
            Assert.assertFalse(catalog.hasPolicies(acme.orgId()), who.name());
            for (final String kind : List.of("STORE_TERMS", "STORE_REFUND")) {
                Assert.assertNull(catalog.policy(acme.orgId(), kind), who.name());
                Assert.assertEquals(catalog.policyHtml(acme.orgId(), kind), "", who.name());
                Assert.assertFalse(catalog.policyHtml(cfpw.orgId(), kind).isEmpty(), who.name());
                Assert.assertNull(new StoreSettingsCommands(who.caller()).policyDocument(acme.orgId(), kind),
                        who.name());
            }
        }
    }

    /** A traveler of a CFPW trip is a traveler in CFPW's store only: Acme's store sees no trip of theirs. */
    @Test
    public void aViewersTripsAreTheOnesOfTheStoresOwnOrganization() {
        assertTheSeededStoresStand();
        final Person.Id traveler = DAO.getInstance().getTrip(FakeData.FAKE_TRIP_ID, Cached.NO).orElseThrow()
                .getPeople().get(0);
        final StoreAccess access = new StoreAccess(() -> TestCallers.person(traveler));

        final Viewer inCfpw = access.viewer(cfpw.orgId());
        final Viewer inAcme = access.viewer(acme.orgId());

        Assert.assertTrue(inCfpw.tripIds().contains(FakeData.FAKE_TRIP_ID), "the fixture travels with CFPW");
        Assert.assertFalse(inAcme.tripIds().contains(FakeData.FAKE_TRIP_ID));
        Assert.assertEquals(inAcme.personId(), traveler);
        final StoreCatalog catalog = new StoreCatalog(() -> TestCallers.person(traveler));
        Assert.assertTrue(catalog.tripGear(cfpw.orgId()).stream()
                .anyMatch(product -> FakeStore.TRIP_SHIRT_ID.equals(product.getProductId())));
        Assert.assertEquals(catalog.tripGear(acme.orgId()), List.of());
        Assert.assertNull(catalog.product(acme.orgId(), FakeStore.TRIP_SHIRT_ID));
    }

    /** Which store a page is about: an organization's own site is its own store, whatever the address names. */
    @Test
    public void aPageOnAnOrganizationsOwnHostIsAboutThatOrganizationsStoreWhateverIsAsked() {
        assertTheSeededStoresStand();
        final StoreCatalog catalog = new StoreCatalog(StoreTenancyTest::nobody);
        final SiteContext acmeHost = TenancyFixtures.siteOf(acme.orgId());
        final SiteContext cfpwHost = TenancyFixtures.siteOf(cfpw.orgId());
        final SiteContext shared = SiteContext.shared("shared.example.test");

        for (final String asked : new String[] {cfpw.orgId(), acme.orgId(), null, "", "no-such-organization"}) {
            Assert.assertEquals(TenancyFixtures.onSite(acmeHost, () -> catalog.orgIdFor(asked)), acme.orgId());
            Assert.assertEquals(TenancyFixtures.onSite(cfpwHost, () -> catalog.orgIdFor(asked)), cfpw.orgId());
        }
        Assert.assertNull(TenancyFixtures.onSite(shared, () -> catalog.orgIdFor(acme.orgId())),
                "Acme has its own site: a shared host has no page of its store");
        Assert.assertEquals(TenancyFixtures.onSite(shared, () -> catalog.orgIdFor(cfpw.orgId())), cfpw.orgId());
        Assert.assertNotEquals(TenancyFixtures.onSite(shared, () -> catalog.orgIdFor(null)), acme.orgId());
    }

    // ------------------------------------------------------------------ the cart's quote

    @Test
    public void aQuoteOfOneStoreNeverPricesAnotherStoresVariantOrPickup() {
        everywhere(this::walkTheQuote);
    }

    private void walkTheQuote(final Side mine, final Side theirs) {
        final List<CartLine> cart = List.of(new CartLine(theirs.variantId(), 2), new CartLine(mine.variantId(), 1));
        for (final Who who : everyone) {
            final StoreCartCommands carts = new StoreCartCommands(who.caller());
            final String what = who.name() + " in " + mine.name();
            for (final Quote quote : List.of(carts.quoteOf(mine.orgId(), cart, theirs.pickupId()),
                    carts.quoteFor(mine.orgId(), cart, theirs.pickupId(), Viewer.anonymous()))) {
                Assert.assertEquals(quote.lines().size(), 2, what);
                Assert.assertNull(quote.lines().get(0).product(), what + ": a foreign variant is no item here");
                Assert.assertNull(quote.lines().get(0).variant(), what);
                Assert.assertEquals(quote.lines().get(0).problems().get(0).code(), QuoteProblem.Code.UNKNOWN_ITEM,
                        what + ": and is told apart from nothing else");
                Assert.assertEquals(quote.lines().get(0).lineCents(), 0L, what);
                Assert.assertEquals(quote.lines().get(1).product().getOrgId(), mine.orgId(), what);
                Assert.assertEquals(quote.subtotalCents(), quote.lines().get(1).lineCents(), what);
                Assert.assertTrue(quote.pickup() == null || !theirs.pickupId().equals(quote.pickup().getLocationId()),
                        what + ": a foreign pickup location is none of this store's");
            }
        }
    }

    // ------------------------------------------------------------------ a buyer's orders

    @Test
    public void anOrderIsReadOnlyUnderItsOwnOrganization() {
        everywhere(this::walkTheOrders);
    }

    private void walkTheOrders(final Side mine, final Side theirs) {
        for (final Who who : everyone) {
            final StoreOrders orders = new StoreOrders(who.caller());
            final String what = who.name() + " in " + mine.name();
            Assert.assertNull(orders.order(mine.orgId(), theirs.order().getOrderId()), what + ": a foreign order id");
            final boolean mayRead = who.siteAdmin() || Objects.equals(who.id(), buyer.getId())
                    || Objects.equals(who.id(), mine.staff());
            final StoreOrder read = orders.order(mine.orgId(), mine.order().getOrderId());
            Assert.assertEquals(read != null, mayRead, what);
            assertOwnOrders(orders.myOrders(mine.orgId()), mine, what);
            Assert.assertEquals(orders.myOrders(mine.orgId()).stream().map(StoreOrder::getOrderId).toList()
                    .contains(mine.order().getOrderId()), Objects.equals(who.id(), buyer.getId()), what);
            Assert.assertEquals(orders.paidWith(mine.order()).isEmpty(), !mayRead, what);
            // An order row pointing at ANOTHER organization's payment describes nothing of it.
            final StoreOrder forged = StoreOrderFixtures.stored(mine.order());
            forged.setPaymentId(theirs.order().getPaymentId());
            Assert.assertEquals(orders.paidWith(forged), "", what + ": a foreign payment id");
            final StoreCheckoutCommands checkout = new StoreCheckoutCommands(who.caller());
            Assert.assertNull(checkout.orderOfPayment(mine.orgId(), theirs.order().getPaymentId()), what);
            final StoreOrder ofPayment = checkout.orderOfPayment(mine.orgId(), mine.order().getPaymentId());
            Assert.assertEquals(ofPayment != null, Objects.equals(who.id(), buyer.getId()), what);
        }
    }

    // ------------------------------------------------------------------ the staff's lists

    @Test
    public void theStaffListsOfOneStoreNeverHoldAnotherStoresRows() {
        everywhere(this::walkTheStaffLists);
    }

    private void walkTheStaffLists(final Side mine, final Side theirs) {
        for (final Who who : everyone) {
            final boolean manages = who.siteAdmin() || Objects.equals(who.id(), mine.staff());
            final String what = who.name() + " in " + mine.name();
            final StoreAccess access = new StoreAccess(who.caller());
            Assert.assertEquals(access.canManageStore(mine.orgId()), manages, what);
            Assert.assertEquals(access.canManageItems(mine.orgId()), manages, what);
            Assert.assertEquals(new StoreCheckoutCommands(who.caller()).isSandboxAllowed(mine.orgId()), manages, what);

            final StoreOrderAdminCommands desk = new StoreOrderAdminCommands(who.caller());
            final List<StoreOrder> byNumber = desk.orders(mine.orgId(), null, mine.order().getOrderNumber(), null);
            Assert.assertEquals(byNumber.stream().map(StoreOrder::getOrderId).toList()
                    .contains(mine.order().getOrderId()), manages, what);
            assertOwnOrders(byNumber, mine, what);
            final List<StoreOrder> foreignNumber = desk.orders(mine.orgId(), null, theirs.order().getOrderNumber(),
                    null);
            assertOwnOrders(foreignNumber, mine, what);
            Assert.assertTrue(foreignNumber.stream().noneMatch(
                    order -> theirs.order().getOrderId().equals(order.getOrderId())), what);
            assertOwnOrders(desk.orders(mine.orgId(), null, "tess tenancy", null), mine, what);
            assertOwnOrders(desk.orders(mine.orgId(), null, null, null), mine, what);
            assertOwnOrders(desk.orders(mine.orgId(), "PICKED_UP", null, theirs.order().getOrderId()), mine,
                    what + ": a foreign cursor is only a place in this partition");
            assertOwnOrders(desk.pickupList(mine.orgId()), mine, what);
            if (!manages) {
                Assert.assertEquals(desk.orders(mine.orgId(), null, null, null), List.of(), what);
                Assert.assertEquals(desk.pickupList(mine.orgId()), List.of(), what);
                Assert.assertEquals(desk.countToHandOut(mine.orgId()), 0, what);
            }

            final StoreProductCommands products = new StoreProductCommands(who.caller());
            assertOwn(products.products(mine.orgId(), null), mine, theirs, what);
            Assert.assertEquals(products.products(mine.orgId(), null).isEmpty(), !access.canManageItems(mine.orgId()),
                    what);
            Assert.assertTrue(products.tripChoices(mine.orgId()).stream()
                    .noneMatch(choice -> theirs.tripId().equals(choice.getId())), what + ": a foreign trip");
            Assert.assertEquals(new StorePictureCommands(who.caller()).picturesOf(mine.orgId(), theirs.productId()),
                    List.of(), what);

            final StoreSettingsCommands settings = new StoreSettingsCommands(who.caller());
            Assert.assertEquals(settings.forEdit(mine.orgId()) != null, manages, what);
            Assert.assertTrue(!manages || mine.orgId().equals(settings.forEdit(mine.orgId()).getOrgId()), what);
            Assert.assertNull(settings.pickupForEdit(mine.orgId(), theirs.pickupId()), what + ": a foreign pickup");
            Assert.assertEquals(settings.pickupForEdit(mine.orgId(), mine.pickupId()) != null, manages, what);
            Assert.assertTrue(settings.processorChoices(mine.orgId()).stream().noneMatch(
                    config -> theirs.processorId().equals(config.getId().getValue())), what + ": a foreign processor");
            Assert.assertEquals(settings.processorChoices(mine.orgId()).isEmpty(), !manages, what);
            Assert.assertTrue(manages || settings.openProblems(mine.orgId()).isEmpty(), what);
        }
    }

    // ------------------------------------------------------------------ the reports

    @Test
    public void theReportsOfOneStoreNeverCountAnotherStoresOrders() {
        everywhere(this::walkTheReports);
    }

    private void walkTheReports(final Side mine, final Side theirs) {
        final String day = mine.day();
        for (final Who who : everyone) {
            final boolean manages = who.siteAdmin() || Objects.equals(who.id(), mine.staff());
            final String what = who.name() + " in " + mine.name();
            final StoreReportCommands reports = new StoreReportCommands(who.caller());
            final String ordersFile = reports.ordersCsv(mine.orgId(), day, day);
            Assert.assertEquals(ordersFile.contains(mine.order().getOrderId()), manages, what);
            for (final String file : List.of(ordersFile, reports.linesCsv(mine.orgId(), day, day),
                    reports.taxCsv(mine.orgId(), day, day), reports.quickBooksCsv(mine.orgId(), day, day),
                    reports.rosterCsv(mine.orgId(), "", day, day),
                    reports.rosterCsv(mine.orgId(), theirs.productId(), day, day))) {
                Assert.assertFalse(file.contains(theirs.order().getOrderId())
                        || file.contains(theirs.order().getPaymentId()) || file.contains(theirs.productId())
                        || file.contains(theirs.product().getTitle()), what + ": " + file);
                Assert.assertTrue(manages || file.isEmpty(), what);
            }
            Assert.assertEquals(reports.summary(mine.orgId(), day, day).orders() > 0, manages, what);
            Assert.assertEquals(reports.roster(mine.orgId(), theirs.productId(), day, day), List.of(), what);
            Assert.assertTrue(reports.byProduct(mine.orgId(), day, day).stream()
                    .noneMatch(row -> theirs.productId().equals(row.productId())), what);
            final StoreReports.OrderSheet sheet = reports.orderSheet(mine.orgId(), theirs.productId(), day, day);
            Assert.assertEquals(List.of(sheet.title(), sheet.total()), List.of("", 0),
                    what + ": a foreign product has no sheet here, and no name");
            // The order's line names a trip of the OTHER organization: its id is the line's own, its title is not.
            final List<StoreReports.TripRow> trips = reports.byTrip(mine.orgId(), day, day);
            Assert.assertEquals(trips.stream().anyMatch(row -> theirs.tripId().equals(row.tripId())), manages, what);
            Assert.assertTrue(trips.stream().filter(row -> theirs.tripId().equals(row.tripId()))
                    .allMatch(row -> row.tripTitle().isEmpty()), what + ": a foreign trip's title");
        }
    }

    // ------------------------------------------------------------------ the anonymous storefront API

    /** Where a store is served to an API client: [host, CFPW served, Acme served]. */
    private List<Object[]> apiHosts() {
        assertTheSeededStoresStand();
        final List<Object[]> hosts = new ArrayList<>();
        hosts.add(new Object[] {null, true, true});
        hosts.add(new Object[] {TenancyFixtures.siteOf(acme.orgId()).forApiClient(), false, true});
        hosts.add(new Object[] {TenancyFixtures.siteOf(cfpw.orgId()).forApiClient(), true, false});
        hosts.add(new Object[] {SiteContext.shared("shared.example.test").forApiClient(), true, false});
        hosts.add(new Object[] {SiteContext.marketing("home.example.test").forApiClient(), true, true});
        return hosts;
    }

    private static Response on(final SiteContext host, final Supplier<Response> call) {
        return host == null ? call.get() : TenancyFixtures.onSite(host, call::get);
    }

    private static String cartOf(final Side first, final Side second) {
        return "v1|" + first.variantId() + ":2|" + second.variantId() + ":1";
    }

    @Test
    public void theStorefrontApiAnswersOneStoreAtATimeAndOnlyWhereItIsReached() {
        anonymous();
        Mockito.when(request.getRequestURI()).thenReturn("/api/storefront/x");
        for (final Object[] host : apiHosts()) {
            final SiteContext site = (SiteContext) host[0];
            for (final Side[] pair : directions()) {
                final Side mine = pair[0];
                final Side theirs = pair[1];
                final boolean served = (boolean) host[mine == cfpw ? 1 : 2];
                final String what = mine.name() + " on " + (site == null ? "no host" : site.host());
                final StorefrontResource storefront = resource(new StorefrontResource());

                final Response shelf = on(site, () -> storefront.storefront(mine.orgId()));
                Assert.assertEquals(shelf.getStatus(), served ? 200 : 404, what);
                assertNoMarkOf(theirs, shelf.getEntity(), what + ": the storefront");
                for (final String foreign : List.of(theirs.productId(), theirs.product().getSlug())) {
                    final Response product = on(site, () -> storefront.product(mine.orgId(), foreign));
                    assertError(product, 404, ApiErrors.NOT_FOUND);
                    assertNoMarkOf(theirs, product.getEntity(), what);
                }
                Assert.assertEquals(on(site, () -> storefront.product(mine.orgId(), mine.productId())).getStatus(),
                        served ? 200 : 404, what);
                final Response quote = on(site,
                        () -> storefront.quote(mine.orgId(), cartOf(theirs, mine), theirs.pickupId()));
                Assert.assertEquals(quote.getStatus(), served ? 200 : 404, what);
                assertWithheld(quote, mine, theirs, what);
            }
        }
    }

    /** A served quote of [a foreign variant, an own one]: the foreign line is bare, and nothing foreign is named. */
    private static void assertWithheld(final Response quote, final Side mine, final Side theirs, final String what) {
        final JsonNode wire = DAO.getInstance().getMapper().valueToTree(quote.getEntity());
        final String text = wire.toString();
        for (final String mark : List.of(theirs.orgId(), theirs.productId(), theirs.pickupId(),
                theirs.product().getTitle(), theirs.product().getSlug())) {
            Assert.assertFalse(text.contains(mark), what + ": the quote holds '" + mark + "': " + text);
        }
        if (quote.getStatus() != 200) {
            return;
        }
        final JsonNode foreign = wire.get("lines").get(0);
        Assert.assertEquals(foreign.get("variantId").asText(), theirs.variantId(), "the id the caller sent, echoed");
        Assert.assertFalse(foreign.has("productId") || foreign.has("title") || foreign.has("pictureUrl"), what);
        Assert.assertEquals(foreign.get("unitCents").asLong(), 0L, what);
        Assert.assertEquals(foreign.get("problems").get(0).get("code").asText(), "UNKNOWN_ITEM", what);
        Assert.assertEquals(wire.get("lines").get(1).get("productId").asText(), mine.productId(), what);
    }

    // ------------------------------------------------------------------ the signed-in store API

    private StoreResource storeApiFor(final Who who) {
        if (who.id() == null) {
            anonymous();
        } else if (who.siteAdmin()) {
            signedInAsSiteAdmin(who.id());
        } else {
            signedInAs(who.id());
        }
        // anonymous() takes the session away for good: hand it back for whoever signs in after it.
        Mockito.when(request.getSession(false)).thenReturn(who.id() == null ? null : session);
        return resource(new StoreResource());
    }

    @SuppressWarnings("unchecked")
    private static List<StoreOrderDto> ordersIn(final Response response) {
        return (List<StoreOrderDto>) response.getEntity();
    }

    @Test
    public void theStoreApiAnswersOneStoreAtATimeForEveryCallerOnEveryHost() {
        for (final Object[] host : apiHosts()) {
            final SiteContext site = (SiteContext) host[0];
            for (final Side[] pair : directions()) {
                final boolean served = (boolean) host[pair[0] == cfpw ? 1 : 2];
                for (final Who who : everyone) {
                    walkTheStoreApi(site, pair[0], pair[1], who, served);
                }
            }
        }
    }

    private void walkTheStoreApi(final SiteContext site, final Side mine, final Side theirs, final Who who,
            final boolean served) {
        final String what = who.name() + " in " + mine.name() + " on " + (site == null ? "no host" : site.host());
        final StoreResource api = storeApiFor(who);
        final boolean isBuyer = Objects.equals(who.id(), buyer.getId());
        final boolean mayRead = who.siteAdmin() || isBuyer || Objects.equals(who.id(), mine.staff());

        // Another organization's order id names nothing here, for anyone, anywhere.
        final Response foreignOrder = on(site, () -> api.order(mine.orgId(), theirs.order().getOrderId()));
        assertError(foreignOrder, 404, ApiErrors.NOT_FOUND);
        final Response missing = on(site, () -> api.order(mine.orgId(), "20200101000000-no-such-order"));
        Assert.assertEquals(foreignOrder.getEntity(), missing.getEntity(), what + ": the same miss as no order");

        final Response ownOrder = on(site, () -> api.order(mine.orgId(), mine.order().getOrderId()));
        Assert.assertEquals(ownOrder.getStatus(), served && mayRead ? 200 : 404, what);
        assertNoMarkOf(theirs, ownOrder.getEntity(), what + ": the order");

        final Response list = on(site, () -> api.orders(mine.orgId()));
        Assert.assertEquals(list.getStatus(), served ? 200 : 404, what);
        assertNoMarkOf(theirs, list.getEntity(), what + ": the order list");
        if (served) {
            Assert.assertTrue(ordersIn(list).stream().allMatch(order -> mine.orgId().equals(order.orgId())), what);
            Assert.assertEquals(ordersIn(list).stream().map(StoreOrderDto::orderId).toList()
                    .contains(mine.order().getOrderId()), isBuyer, what);
        }

        final StoreCartRequest cart = new StoreCartRequest(null, cartOf(theirs, mine), theirs.pickupId(), null, null,
                null, null);
        final Response quote = on(site, () -> api.quote(mine.orgId(), cart));
        Assert.assertEquals(quote.getStatus(), served ? 200 : 404, what);
        assertWithheld(quote, mine, theirs, what);

        // And a foreign variant cannot be bought through this store, at any total the caller claims.
        final StoreCartRequest buy = new StoreCartRequest(List.of(new StoreCartRequest.Line(theirs.variantId(), 1)),
                null, theirs.pickupId(), theirs.product().getVariants().get(0).getPriceCents(), true, null,
                RETURN_URL);
        final Response refused = on(site, () -> api.checkout(mine.orgId(), CSRF_OK, buy));
        Assert.assertTrue(List.of(400, 401, 404, 409).contains(refused.getStatus()),
                what + ": checkout answered " + refused.getStatus());
        assertNoMarkOf(theirs, refused.getEntity(), what + ": the refusal");
    }
}
