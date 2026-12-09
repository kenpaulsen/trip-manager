package org.paulsens.trip.dynamo;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.action.StoreAccess;
import org.paulsens.trip.action.WaiverCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.StoreIds;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The local stores ({@code docs/store.md}, "Local data"): what {@code docker run -e TRIP_LOCAL_MODE=true} shows,
 * what the browser tests click, and the fixture every other store test reads. CFPW is an open store with tax
 * and four products, Acme an open one with one product and no tax, and no other organization has a store. The
 * ids are fixed constants, so a test or a bookmark names a product across re-seeds.
 *
 * <p>Read-only: nothing here changes a seeded store, because the suite shares one.
 */
public class FakeStoreTest {

    private static final String CFPW = FakeData.CFPW_ORG_ID;
    private static final String ACME = FakeData.ACME_ORG_ID;

    private final DAO dao = DAO.getInstance();
    /** Nobody signed in: what an anonymous visitor's request asks. */
    private final StoreAccess visitor = new StoreAccess(() -> Caller.of(null));

    @BeforeClass
    public void seed() {
        // Another class may have cleared the caches: the people come back with the seed, the stores were kept.
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ CFPW

    @Test
    public void cfpwsStoreIsOpenAndCollectsTaxAtItsOnePickupLocation() {
        assertTrue(visitor.isAvailable(CFPW), "a site administrator's switch, turned on by the seed");
        assertTrue(visitor.isOpen(CFPW), "enabled, and paid through CFPW's payment default");
        assertEquals(visitor.processorConfig(CFPW).getId().getValue(), FakeData.CFPW_PROCESSOR_ID);
        final StoreSettings settings = dao.getStoreSettings(CFPW, Cached.NO).orElseThrow();

        assertEquals(settings.getName(), "CFPW Store");
        assertTrue(settings.isEnabled());
        assertTrue(settings.isCollectsTax());
        assertEquals(settings.getTaxMode(), TaxMode.MANUAL);
        assertEquals(settings.taxModeInForce(), TaxMode.MANUAL);
        assertNull(settings.getProcessorConfigId(), "no override: the organization's payment default");
        assertEquals(settings.zone().getId(), "America/Chicago");
        assertEquals(settings.getCategories(), List.of("Apparel", "Devotional", "Books", "Trip gear"));
        assertEquals(settings.getNotifyEmails(), List.of("store@example.com"));
        assertEquals(List.of(settings.getSellerAddress(), settings.getSellerEmail(), settings.getSellerPhone()),
                List.of("100 Example Street\nSpringfield, TX 75000", "store@example.com", "555-0100"),
                "the seller's identity a buyer is shown: a store cannot open without the address");

        assertEquals(settings.getPickupLocations().size(), 1);
        final PickupLocation desk = settings.pickup(FakeStore.CFPW_PICKUP_ID);
        assertNotNull(desk, "found by its fixed id");
        assertEquals(settings.getOpenPickups(), List.of(desk));
        assertEquals(desk.getRatePpm(), 82_500, "8.25% in parts per million");
        assertEquals(desk.getLevels(), List.of(new TaxLevel("State", 62_500), new TaxLevel("Local", 20_000)));
        assertEquals(desk.getLevels().stream().mapToInt(TaxLevel::getPpm).sum(), desk.getRatePpm(),
                "the levels add up to the rate, so the tax report can divide it");
        assertEquals(FakeStore.CFPW_STATE_PPM + FakeStore.CFPW_LOCAL_PPM, 82_500);
        assertEquals(desk.getJurisdictionLabel(), "Texas state and local sales tax");
        assertFalse(desk.isRetired());
        assertTrue(desk.taxes(TaxCategory.CLOTHING), "no override: every category but NON_TAXABLE is taxed");
    }

    @Test
    public void cfpwSellsFourActiveProductsUnderTheirFixedIds() {
        final List<StoreProduct> catalog = dao.getStoreProducts(CFPW, Cached.NO);

        assertEquals(catalog.stream().map(StoreProduct::getProductId).toList(), List.of(FakeStore.HOODIE_ID,
                FakeStore.ROSARY_ID, FakeStore.JOURNAL_ID, FakeStore.TRIP_SHIRT_ID), "in their sort order");
        assertEquals(List.of(FakeStore.HOODIE_ID, FakeStore.ROSARY_ID, FakeStore.JOURNAL_ID, FakeStore.TRIP_SHIRT_ID,
                        FakeStore.ACME_BOTTLE_ID),
                List.of("PRDHDY0001", "PRDRSY0001", "PRDJRN0001", "PRDTEE0001", "PRDACM0001"),
                "the constants the browser tests mirror");
        assertEquals(catalog.stream().map(StoreProduct::getTitle).toList(),
                List.of("Pilgrim Hoodie", "Olive Wood Rosary", "Trip Journal", "Spring Demo Trip T-Shirt"));
        assertEquals(catalog.stream().map(StoreProduct::getTaxCategory).toList(),
                List.of(TaxCategory.CLOTHING, TaxCategory.GENERAL, TaxCategory.BOOK, TaxCategory.CLOTHING));
        for (final StoreProduct product : catalog) {
            assertEquals(product.getStatus(), ProductStatus.ACTIVE, product.getTitle());
            assertEquals(product.getOrgId(), CFPW);
            assertNotNull(product.getFirstActiveAt(), "once on sale, so archived and never deleted");
            assertFalse(product.isDeletable());
            assertTrue(product.getPictures().isEmpty(), "no picture is seeded: a designed state");
            assertTrue(settingsOf(CFPW).getCategories().contains(product.getCategory()), product.getCategory());
            assertTrue(StoreIds.isId(product.getProductId()), product.getProductId() + " has the shape of an id");
            for (final StoreVariant variant : product.getVariants()) {
                assertTrue(StoreIds.isId(variant.getVariantId()), "a cart cookie can name " + variant.getVariantId());
            }
        }
    }

    @Test
    public void theHoodieIsOnSaleInTwoOptionsWithOneCombinationNotSoldAndAnOrderByDate() {
        final StoreProduct hoodie = dao.getStoreProduct(CFPW, FakeStore.HOODIE_ID, Cached.NO).orElseThrow();

        assertEquals(hoodie.getOptions().stream().map(option -> option.getName() + option.getValues()).toList(),
                List.of("Size[S, M, L, XL, 2XL]", "Color[Navy, Heather Gray]"));
        assertEquals(hoodie.getOptions().get(1).swatchOf("Navy"), "#1f2a44");
        assertEquals(hoodie.getVariants().size(), 10, "every size in every color");
        final StoreVariant mediumNavy = hoodie.variant(FakeStore.HOODIE_M_NAVY_VARIANT_ID);
        assertEquals(mediumNavy.getOptionValues(), List.of("M", "Navy"));
        assertEquals(mediumNavy.getPriceCents(), 4200L);
        assertEquals(mediumNavy.getCompareAtCents(), Long.valueOf(4800L));
        assertTrue(mediumNavy.isOnSale() && mediumNavy.isActive());
        final StoreVariant unsold = hoodie.variant(FakeStore.HOODIE_UNSOLD_VARIANT_ID);
        assertEquals(unsold.getOptionValues(), List.of("2XL", "Heather Gray"));
        assertFalse(unsold.isActive(), "the one combination the store does not sell");
        assertEquals(hoodie.getActiveVariants().size(), 9);
        assertEquals(hoodie.getFromCents(), 4200L);
        assertTrue(hoodie.isFinalSale() && hoodie.isFeatured());
        assertEquals(hoodie.getPickupNote(), "Handed out at the airport");
        assertEquals(hoodie.getMaxPerOrder(), 10);
        assertEquals(hoodie.getSlug(), "pilgrim-hoodie");
        assertNull(hoodie.getAvailableFrom());
        assertTrue(hoodie.getAvailableUntil().isAfter(LocalDateTime.now().plusMonths(2)),
                "the order window closes three months after the seed: ahead of every run");
        assertEquals(hoodie.getVisibility(), ProductVisibility.EVERYONE);
        assertFalse(hoodie.isTripGear());
    }

    @Test
    public void theOtherThreeAreARosaryAJournalAndTheSpringDemoTripsShirt() {
        final StoreProduct rosary = dao.getStoreProduct(CFPW, FakeStore.ROSARY_ID, Cached.YES).orElseThrow();
        final StoreProduct journal = dao.getStoreProduct(CFPW, FakeStore.JOURNAL_ID, Cached.YES).orElseThrow();
        final StoreProduct shirt = dao.getStoreProduct(CFPW, FakeStore.TRIP_SHIRT_ID, Cached.YES).orElseThrow();

        assertEquals(rosary.getVariants().size(), 1);
        assertEquals(rosary.variant(FakeStore.ROSARY_VARIANT_ID).getPriceCents(), 1800L);
        assertEquals(journal.variant(FakeStore.JOURNAL_VARIANT_ID).getPriceCents(), 1495L);
        assertEquals(journal.getOptions(), List.of(), "one variant, no option");
        assertEquals(shirt.getTripIds(), List.of(FakeData.FAKE_TRIP_ID), "trip gear of the Spring Demo trip");
        assertEquals(shirt.getVisibility(), ProductVisibility.TRAVELERS, "for that trip's travelers only");
        assertTrue(shirt.isTripGear());
        assertEquals(shirt.getVariants().stream().map(StoreVariant::getOptionLabel).toList(),
                List.of("S", "M", "L", "XL"));
        assertEquals(shirt.variant(FakeStore.TRIP_SHIRT_M_VARIANT_ID).getOptionValues(), List.of("M"));
        assertEquals(shirt.getFromCents(), 2000L);
        assertEquals(dao.getTrip(FakeData.FAKE_TRIP_ID, Cached.NO).orElseThrow().getOrgId(), CFPW,
                "the trip it names is CFPW's own");
    }

    @Test
    public void cfpwsTwoPoliciesArePublishedAndItsTwoStorePeopleHoldTheirGrants() {
        final WaiverCommands waivers = new WaiverCommands();
        assertTrue(waivers.publishedPolicy(CFPW, AdminDocKind.STORE_TERMS).orElseThrow().getBodyHtml()
                .contains("Terms of Sale"));
        assertTrue(waivers.publishedPolicy(CFPW, AdminDocKind.STORE_REFUND).orElseThrow().getBodyHtml()
                .contains("Refund Policy"));
        assertEquals(dao.getWaiverDocument(CFPW, FakeStore.CFPW_TERMS_DOC_ID, Cached.NO).orElseThrow().getKind(),
                AdminDocKind.STORE_TERMS);
        assertEquals(dao.getWaiverDocument(CFPW, FakeStore.CFPW_REFUND_DOC_ID, Cached.NO).orElseThrow().getKind(),
                AdminDocKind.STORE_REFUND);
        assertTrue(waivers.publishedPolicy(ACME, AdminDocKind.STORE_TERMS).isEmpty(), "Acme has published none");

        final Person.Id ken = seededHolder(PrivilegeCommands.STORE_ADMIN, CFPW);
        final Person.Id trinity = seededHolder(PrivilegeCommands.STORE_ITEMS, CFPW);
        assertNotEquals(ken, trinity, "two people, one grant each");
        assertSeededAs(ken, "user2");
        assertSeededAs(trinity, "user4");
        assertEquals(mayRun(ken, CFPW), List.of(true, true), "Ken (user2) is CFPW's Store Admin");
        assertEquals(mayRun(trinity, CFPW), List.of(false, true), "Trinity (user4) holds Store Items");
        assertEquals(mayRun(ken, ACME), List.of(false, false), "and neither holds anything at Acme");
        assertEquals(mayRun(trinity, ACME), List.of(false, false));
    }

    // ------------------------------------------------------------------ Acme

    @Test
    public void acmesStoreIsOpenWithOneProductNoTaxAndAProcessorOfItsOwn() {
        assertTrue(visitor.isAvailable(ACME));
        assertTrue(visitor.isOpen(ACME));
        final StoreSettings settings = dao.getStoreSettings(ACME, Cached.NO).orElseThrow();

        assertEquals(settings.getName(), "Acme Store");
        assertFalse(settings.isCollectsTax());
        assertEquals(settings.getTaxMode(), TaxMode.NONE);
        assertEquals(settings.taxModeInForce(), TaxMode.NONE, "Acme collects no tax");
        assertEquals(settings.getProcessorConfigId(), FakeData.ACME_PROCESSOR_ID,
                "named by the store itself: Acme has no payment default");
        assertNull(dao.getOrganization(Organization.Id.from(ACME), Cached.NO).orElseThrow().getPaymentDefaults()
                .getProcessorConfigId());
        assertEquals(visitor.processorConfig(ACME).getId().getValue(), FakeData.ACME_PROCESSOR_ID);
        assertEquals(settings.pickup(FakeStore.ACME_PICKUP_ID).getRatePpm(), 0);
        assertEquals(settings.getOpenPickups().size(), 1);
        assertEquals(settings.getSellerEmail(), "orders@example.org");
        assertNull(settings.getSellerPhone(), "optional, and Acme gives none");

        final List<StoreProduct> catalog = dao.getStoreProducts(ACME, Cached.NO);
        assertEquals(catalog.stream().map(StoreProduct::getProductId).toList(), List.of(FakeStore.ACME_BOTTLE_ID));
        assertEquals(catalog.get(0).variant(FakeStore.ACME_BOTTLE_VARIANT_ID).getPriceCents(), 1500L);
        assertEquals(catalog.get(0).getStatus(), ProductStatus.ACTIVE);
        assertTrue(dao.getStoreProduct(ACME, FakeStore.HOODIE_ID, Cached.NO).isEmpty(),
                "CFPW's hoodie is no product of Acme's: the partition is the boundary");
    }

    /** Acme's allow-list names other privileges and none of the Store's: the feature alone decides. */
    @Test
    public void kevinRunsAcmesStoreAlthoughAcmesAllowListLeavesTheStoreOut() {
        final Organization acme = dao.getOrganization(Organization.Id.from(ACME), Cached.NO).orElseThrow();
        final Person.Id kevin = seededHolder(PrivilegeCommands.STORE_ADMIN, ACME);

        assertNotNull(acme.getGrantablePrivileges(), "Acme is the organization with an allow-list");
        assertFalse(acme.getGrantablePrivileges().contains(PrivilegeCommands.STORE_ADMIN)
                || acme.getGrantablePrivileges().contains(PrivilegeCommands.STORE_ITEMS));
        assertTrue(acme.mayGrant(PrivilegeCommands.STORE_ADMIN) && acme.mayGrant(PrivilegeCommands.STORE_ITEMS));
        assertSeededAs(kevin, "user3");
        assertTrue(acme.isAdmin(kevin), "the person the seed made Acme's org admin");
        assertEquals(mayRun(kevin, ACME), List.of(true, true), "Kevin (user3), Acme's org admin, is its Store Admin");
        assertEquals(mayRun(kevin, CFPW), List.of(false, false), "which is nothing at CFPW");
    }

    // ------------------------------------------------------------------ everyone else

    @Test
    public void noOtherOrganizationHasAStore() {
        final Map<String, String> others = Map.of("Beta", FakeData.BETA_ORG_ID, "Gamma", FakeData.GAMMA_ORG_ID,
                "the platform", FakeData.PLATFORM_ORG_ID, "the external one", FakeData.EXTERNAL_ORG_ID);
        final StoreAccess siteAdmin = new StoreAccess(() -> new Caller(persona("admin").getId(), true,
                AuditActor.system(), new PrivilegeCommands()));
        for (final Map.Entry<String, String> other : others.entrySet()) {
            final String orgId = other.getValue();
            assertFalse(visitor.isAvailable(orgId), other.getKey() + " is not available");
            assertFalse(visitor.isOpen(orgId), other.getKey());
            assertFalse(siteAdmin.canManageStore(orgId), other.getKey() + ": not even for a site administrator");
            assertTrue(dao.getStoreSettings(orgId, Cached.NO).isEmpty(), other.getKey() + " has no settings");
            assertEquals(dao.getStoreProducts(orgId, Cached.NO), List.of(), other.getKey() + " has no product");
            assertEquals(dao.getOrganization(Organization.Id.from(orgId), Cached.NO).orElseThrow()
                    .getOptInFeatures(), Set.of(), other.getKey());
        }
    }

    // ------------------------------------------------------------------ re-seeding

    /** A store that has settings is left alone: a re-seed never undoes what a test or a visitor changed. */
    @Test
    public void seedingAgainChangesNothing() {
        final StoreSettings settings = settingsOf(CFPW);
        final List<StoreProduct> catalog = dao.getStoreProducts(CFPW, Cached.NO);
        final StoreSettings acme = settingsOf(ACME);
        final List<Person.Id> storeAdmins = holders(PrivilegeCommands.STORE_ADMIN, CFPW);

        FakeData.addFakeData();

        assertEquals(settingsOf(CFPW), settings, "the same row at the same version");
        assertEquals(dao.getStoreProducts(CFPW, Cached.NO), catalog);
        assertEquals(settingsOf(ACME), acme);
        assertEquals(holders(PrivilegeCommands.STORE_ADMIN, CFPW), storeAdmins, "and no grant is made twice");
        assertTrue(visitor.isOpen(CFPW) && visitor.isOpen(ACME));
    }

    // ------------------------------------------------------------------ helpers

    private StoreSettings settingsOf(final String orgId) {
        return dao.getStoreSettings(orgId, Cached.NO).orElseThrow();
    }

    private Person persona(final String name) {
        final Person person = dao.getPersonByEmail(FakeData.localEmail(name), Cached.NO);
        assertNotNull(person, "the seeded persona " + name);
        return person;
    }

    private static List<Person.Id> holders(final String base, final String orgId) {
        return List.copyOf(new PrivilegeCommands().getPrivilege(base, orgId).getPeople());
    }

    /** The person the seed granted {@code base} in {@code orgId}: the row's first holder, the seed being first. */
    private static Person.Id seededHolder(final String base, final String orgId) {
        final List<Person.Id> holders = holders(base, orgId);
        assertFalse(holders.isEmpty(), base + "@" + orgId + " has a seeded holder");
        return holders.get(0);
    }

    /**
     * The holder is the persona the doc names, wherever that can still be read. The suite shares one store, and
     * several classes rebuild the fake people ({@code FakeData.initFakeData}), which gives every persona but the
     * admin a NEW id; after a cache clear the person a seed-time grant names is then gone (the fake has no people
     * table). The grant itself, checked by id above and below, is what stands either way. In the application the
     * people are built once, so the ids never move.
     */
    private void assertSeededAs(final Person.Id holder, final String persona) {
        dao.getPerson(holder, Cached.NO).ifPresent(
                person -> assertEquals(person.getEmail(), FakeData.localEmail(persona), "the seeded " + persona));
    }

    /** {@code [canManageStore, canManageItems]} for that person signed in as themselves. */
    private static List<Boolean> mayRun(final Person.Id person, final String orgId) {
        final StoreAccess access = new StoreAccess(() -> new Caller(person, false,
                new AuditActor(person.getValue() + "@example.com", person.getValue()), new PrivilegeCommands()));
        return List.of(access.canManageStore(orgId), access.canManageItems(orgId));
    }
}
