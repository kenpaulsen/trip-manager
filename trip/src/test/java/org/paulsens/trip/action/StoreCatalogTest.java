package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.WaiverVersion;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.store.StorePaths;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.StoreStaffFixtures.callerOf;
import static org.paulsens.trip.action.StoreStaffFixtures.product;
import static org.paulsens.trip.action.StoreStaffFixtures.saved;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * What a store's buyers read ({@code docs/store.md}, "StoreCatalog"): who sees which product, in what order, a
 * product's options and its order window on the STORE's clock, the policies, the seller's identity and the page
 * addresses. The seeded stores (CFPW, Acme) are only read; every store a test changes is this class's own.
 */
public class StoreCatalogTest {

    private static final String CFPW = FakeData.CFPW_ORG_ID;
    private static final String ACME = FakeData.ACME_ORG_ID;
    private static final String TERMS = "STORE_TERMS";
    private static final String REFUND = "STORE_REFUND";

    /** Ken (user2): CFPW's Store Admin, and a traveler of the Spring Demo trip. */
    private Person ken;
    /** A member of CFPW on no trip. */
    private Person member;
    /** An open store of this class's own, and its Store Items holder. */
    private Organization shelf;
    private String shelfId;
    private Person shelfStaff;

    @BeforeClass
    public void seed() {
        StoreStaffFixtures.reseed();
        ken = StoreStaffFixtures.persona("user2");
        member = TestPeople.savedPerson("Mia");
        TenancyFixtures.members(CFPW, List.of(member.getId()));
        shelf = StoreStaffFixtures.orgWithStore("Shelf");
        shelfId = shelf.getId().getValue();
        StoreStaffFixtures.readyStore(shelf, true);
        shelfStaff = StoreStaffFixtures.memberHolding(shelf, "Stella", PrivilegeCommands.STORE_ITEMS);
    }

    private static StoreCatalog anonymous() {
        return new StoreCatalog(StoreStaffFixtures::anonymous);
    }

    private static StoreCatalog as(final Person person) {
        return new StoreCatalog(() -> callerOf(person));
    }

    private static List<String> titles(final List<StoreProduct> products) {
        return products.stream().map(StoreProduct::getTitle).toList();
    }

    private static StoreProduct hoodie() {
        return anonymous().product(CFPW, FakeStore.HOODIE_ID);
    }

    /** A new organization with an open store in {@code zone}, for a test that needs a shelf to itself. */
    private static String openStoreIn(final String zone) {
        final Organization org = StoreStaffFixtures.orgWithStore("Zone");
        final StoreSettings settings = StoreStaffFixtures.readyStore(org, true);
        settings.setTimeZone(zone);
        StoreStaffFixtures.save(settings);
        return org.getId().getValue();
    }

    /**
     * A zone whose calendar day differs from UTC's right now: fourteen hours ahead from 10:00 UTC on, eleven
     * hours behind before that.
     */
    private static String zoneOnAnotherDay() {
        return LocalDateTime.now(ZoneOffset.UTC).getHour() >= 10 ? "Pacific/Kiritimati" : "Pacific/Niue";
    }

    // ------------------------------------------------------------------ who sees what

    @Test
    public void theTravelersOnlyShirtAppearsOnlyForATravelerOfItsTrip() {
        final List<String> everyone = List.of("Pilgrim Hoodie", "Olive Wood Rosary", "Trip Journal");
        assertEquals(titles(anonymous().catalog(CFPW, null)), everyone, "an anonymous visitor");
        assertEquals(titles(as(member).catalog(CFPW, "")), everyone, "a signed-in member who travels on no trip");
        assertEquals(titles(as(ken).catalog(CFPW, " ")),
                List.of("Pilgrim Hoodie", "Olive Wood Rosary", "Trip Journal", "Spring Demo Trip T-Shirt"),
                "a traveler of the Spring Demo trip");
    }

    @Test
    public void aCategoryNarrowsTheCatalogAndOnlyCategoriesWithAVisibleProductAreListed() {
        assertEquals(titles(anonymous().catalog(CFPW, "Apparel")), List.of("Pilgrim Hoodie"));
        assertEquals(titles(anonymous().catalog(CFPW, " Books ")), List.of("Trip Journal"), "the category is trimmed");
        assertTrue(anonymous().catalog(CFPW, "Trip gear").isEmpty(), "its only product is the travelers'");
        assertTrue(anonymous().catalog(CFPW, "No such category").isEmpty());
        assertEquals(anonymous().categories(CFPW), List.of("Apparel", "Devotional", "Books"),
                "settings order, and no chip for a category whose products this visitor cannot see");
        assertEquals(as(ken).categories(CFPW), List.of("Apparel", "Devotional", "Books", "Trip gear"));
        assertTrue(anonymous().categories(ACME).isEmpty(), "Acme's store has no categories");
    }

    @Test
    public void theCatalogIsFeaturedFirstThenSortOrderThenTitle() {
        final String orgId = openStoreIn("America/Chicago");
        final StoreProduct banana = product(orgId, "Banana bread", ProductStatus.ACTIVE, 500L);
        banana.setSortOrder(2);
        final StoreProduct apple = product(orgId, "apple butter", ProductStatus.ACTIVE, 500L);
        apple.setSortOrder(2);
        final StoreProduct candle = product(orgId, "Candle", ProductStatus.ACTIVE, 500L);
        candle.setSortOrder(1);
        final StoreProduct zither = product(orgId, "Zither", ProductStatus.ACTIVE, 500L);
        zither.setSortOrder(9);
        zither.setFeatured(true);
        List.of(banana, apple, candle, zither).forEach(StoreStaffFixtures::saved);

        assertEquals(titles(anonymous().catalog(orgId, null)),
                List.of("Zither", "Candle", "apple butter", "Banana bread"),
                "featured first, then the store's order, then the title whatever its case");
    }

    @Test
    public void aProductOutsideItsWindowIsListedButADraftAnArchivedOrAnUnsoldOneNeverIs() {
        final String orgId = openStoreIn("America/Chicago");
        final LocalDateTime now = LocalDateTime.now(ZoneId.of("America/Chicago"));
        final StoreProduct closed = product(orgId, "Last season", ProductStatus.ACTIVE, 500L);
        closed.setAvailableUntil(now.minusDays(2));
        final StoreProduct notYet = product(orgId, "Next season", ProductStatus.ACTIVE, 500L);
        notYet.setAvailableFrom(now.plusDays(2));
        final StoreProduct draft = product(orgId, "Still a draft", ProductStatus.DRAFT, 500L);
        final StoreProduct archived = product(orgId, "Archived", ProductStatus.ARCHIVED, 500L);
        final StoreProduct unsold = product(orgId, "Nothing sold", ProductStatus.ACTIVE, 500L);
        unsold.getVariants().get(0).setActive(false);
        List.of(closed, notYet, draft, archived, unsold).forEach(StoreStaffFixtures::saved);

        final StoreCatalog store = anonymous();
        assertEquals(titles(store.catalog(orgId, null)), List.of("Last season", "Next season"),
                "the card of a product outside its window says so; the others are not on the shelf");
        assertEquals(store.windowState(closed), StoreCatalog.WINDOW_CLOSED);
        assertEquals(store.windowState(notYet), StoreCatalog.WINDOW_NOT_YET);
        assertNull(store.product(orgId, draft.getProductId()), "a draft has no page");
        assertNull(store.product(orgId, archived.getProductId()), "nor an archived product");
        assertNotNull(store.product(orgId, unsold.getProductId()),
                "a product with nothing sold is off the shelf but its address still answers");
        assertNull(store.variantFor(unsold, null), "and it has no variant to choose");
        assertNull(new StoreCatalog(TestCallers::siteAdmin).product(orgId, draft.getProductId()),
                "the storefront shows staff no draft either: that is the editor's");
    }

    @Test
    public void aClosedStoreIsEmptyForCustomersAndPreviewedByItsManagers() {
        final Organization org = StoreStaffFixtures.orgWithStore("Closed");
        final String orgId = org.getId().getValue();
        StoreStaffFixtures.readyStore(org, false);
        final Person items = StoreStaffFixtures.memberHolding(org, "Ivy", PrivilegeCommands.STORE_ITEMS);
        final Person admin = StoreStaffFixtures.memberHolding(org, "Ada", PrivilegeCommands.STORE_ADMIN);
        final Person plain = StoreStaffFixtures.member(org, "Pat");
        final StoreProduct lamp = product(orgId, "Lamp", ProductStatus.ACTIVE, 2500L);
        lamp.setFeatured(true);
        lamp.setCategory("Home");
        saved(lamp);
        final StoreSettings settings = StoreStaffFixtures.storedSettings(orgId);
        settings.setCategories(List.of("Home"));
        StoreStaffFixtures.save(settings);

        for (final StoreCatalog customer : List.of(anonymous(), as(plain), as(ken))) {
            assertTrue(customer.catalog(orgId, null).isEmpty(), "a closed store shows a customer nothing");
            assertTrue(customer.categories(orgId).isEmpty());
            assertNull(customer.featured(orgId));
            assertTrue(customer.tripGear(orgId).isEmpty());
            assertNotNull(customer.product(orgId, lamp.getProductId()),
                    "one product is still answered, so its page can say the store is closed");
        }
        for (final StoreCatalog manager : List.of(as(items), as(admin), new StoreCatalog(TestCallers::siteAdmin))) {
            assertEquals(titles(manager.catalog(orgId, null)), List.of("Lamp"), "a manager previews the shelf");
            assertEquals(manager.categories(orgId), List.of("Home"));
            assertEquals(manager.featured(orgId).getTitle(), "Lamp");
        }
        assertEquals(anonymous().sellerAddress(orgId), "1 Example Road\nSpringfield, TX 75000",
                "who the seller is does not depend on whether it sells today");

        StoreStaffFixtures.available(orgId, false);
        for (final StoreCatalog anyone : List.of(anonymous(), as(admin), new StoreCatalog(TestCallers::siteAdmin))) {
            assertTrue(anyone.catalog(orgId, null).isEmpty(), "a store that is not available shows nobody anything");
            assertTrue(anyone.categories(orgId).isEmpty());
            assertNull(anyone.featured(orgId));
            assertNull(anyone.product(orgId, lamp.getProductId()));
            assertNull(anyone.policy(orgId, TERMS), "its published policy is not answered either");
            assertEquals(anyone.policyHtml(orgId, REFUND), "");
            assertFalse(anyone.hasPolicies(orgId));
            assertEquals(anyone.sellerAddress(orgId), "");
            assertEquals(anyone.sellerEmail(orgId), "");
            assertEquals(anyone.sellerPhone(orgId), "");
        }
        StoreStaffFixtures.available(orgId, true);
        assertTrue(anonymous().hasPolicies(orgId), "turned on again, the policies it published are back");
    }

    // ------------------------------------------------------------------ one product

    @Test
    public void aProductIsFoundByItsIdOrItsSlugAndNeverWhenTheViewerMayNotSeeIt() {
        final StoreCatalog store = anonymous();
        assertEquals(store.product(CFPW, FakeStore.HOODIE_ID).getTitle(), "Pilgrim Hoodie");
        assertEquals(store.product(CFPW, " " + FakeStore.HOODIE_ID + " ").getTitle(), "Pilgrim Hoodie");
        assertEquals(store.product(CFPW, "pilgrim-hoodie").getProductId(), FakeStore.HOODIE_ID);
        assertEquals(store.product(CFPW, "Pilgrim-Hoodie").getProductId(), FakeStore.HOODIE_ID);
        assertNull(store.product(CFPW, "no-such-product"));
        assertNull(store.product(CFPW, null));
        assertNull(store.product(CFPW, " "));
        assertNull(store.product(null, FakeStore.HOODIE_ID));
        assertNull(store.product(FakeData.BETA_ORG_ID, FakeStore.HOODIE_ID), "Beta has no store");

        assertNull(store.product(CFPW, FakeStore.TRIP_SHIRT_ID), "the travelers' shirt reads as unknown");
        assertNull(store.product(CFPW, "spring-demo-trip-t-shirt"), "by its slug too");
        assertNull(as(member).product(CFPW, FakeStore.TRIP_SHIRT_ID));
        assertEquals(as(ken).product(CFPW, FakeStore.TRIP_SHIRT_ID).getTitle(), "Spring Demo Trip T-Shirt");
        assertEquals(as(ken).product(CFPW, "spring-demo-trip-t-shirt").getProductId(), FakeStore.TRIP_SHIRT_ID);
    }

    @Test
    public void aSignedInOnlyProductNeedsASignIn() {
        final StoreProduct members = product(shelfId, "Members mug", ProductStatus.ACTIVE, 900L);
        members.setVisibility(ProductVisibility.SIGNED_IN);
        saved(members);
        assertNull(anonymous().product(shelfId, members.getProductId()));
        assertFalse(titles(anonymous().catalog(shelfId, null)).contains("Members mug"));
        assertNotNull(as(ken).product(shelfId, members.getProductId()), "anyone signed in, a member or not");
        assertTrue(titles(as(ken).catalog(shelfId, null)).contains("Members mug"));
    }

    @Test
    public void nothingOfOneOrganizationIsReachableThroughAnothersId() {
        for (final StoreCatalog store : List.of(anonymous(), as(ken), new StoreCatalog(TestCallers::siteAdmin))) {
            assertNull(store.product(CFPW, FakeStore.ACME_BOTTLE_ID), "Acme's product id under CFPW finds nothing");
            assertNull(store.product(CFPW, "acme-water-bottle"), "nor does its slug");
            assertNull(store.product(ACME, FakeStore.HOODIE_ID), "and CFPW's finds nothing under Acme");
            assertNull(store.product(ACME, "pilgrim-hoodie"));
            assertEquals(titles(store.catalog(ACME, null)), List.of("Acme Water Bottle"));
            assertTrue(store.catalog(CFPW, null).stream().allMatch(product -> CFPW.equals(product.getOrgId())));
            assertFalse(titles(store.catalog(CFPW, null)).contains("Acme Water Bottle"));
            assertNull(store.featured(ACME), "CFPW's featured hoodie is not Acme's");
            assertTrue(store.tripGear(ACME).isEmpty(), "CFPW's trip gear is not Acme's, even for its traveler");
        }
        assertNull(anonymous().policy(ACME, TERMS), "CFPW's published terms are not Acme's");
        assertEquals(anonymous().policyHtml(ACME, TERMS), "");
        assertFalse(anonymous().hasPolicies(ACME));
        assertEquals(anonymous().sellerAddress(ACME), "200 Sample Avenue\nRiverton, OR 97000");
        assertEquals(anonymous().storeName(ACME), "Acme Store");
    }

    // ------------------------------------------------------------------ variants and options

    @Test
    public void theNamedVariantIsAnsweredElseTheFirstOneSold() {
        final StoreCatalog store = anonymous();
        final StoreProduct hoodie = hoodie();
        assertEquals(store.variantFor(hoodie, FakeStore.HOODIE_M_NAVY_VARIANT_ID).getOptionLabel(), "M / Navy");
        assertEquals(store.variantFor(hoodie, "no-such-variant").getOptionLabel(), "S / Navy");
        assertEquals(store.variantFor(hoodie, null).getOptionLabel(), "S / Navy");
        assertEquals(store.variantFor(hoodie, FakeStore.ACME_BOTTLE_VARIANT_ID).getOptionLabel(), "S / Navy",
                "another product's variant id names nothing here");
        assertFalse(store.variantFor(hoodie, FakeStore.HOODIE_UNSOLD_VARIANT_ID).isActive(),
                "a variant that is not sold is still answered by its id: its page shows it struck");
        assertNull(store.variantFor(null, FakeStore.HOODIE_M_NAVY_VARIANT_ID));
    }

    @Test
    public void changingOneOptionReachesTheCombinationOrNothing() {
        final StoreCatalog store = anonymous();
        final StoreProduct hoodie = hoodie();
        final StoreVariant mediumNavy = hoodie.variant(FakeStore.HOODIE_M_NAVY_VARIANT_ID);
        assertEquals(store.variantWith(hoodie, mediumNavy, 0, "L").getOptionLabel(), "L / Navy");
        assertEquals(store.variantWith(hoodie, mediumNavy, 1, "Heather Gray").getOptionLabel(), "M / Heather Gray");
        assertTrue(store.isOptionAvailable(hoodie, mediumNavy, 1, "Heather Gray"));

        final StoreVariant bigNavy = store.variantWith(hoodie, mediumNavy, 0, "2XL");
        final StoreVariant unsold = store.variantWith(hoodie, bigNavy, 1, "Heather Gray");
        assertEquals(unsold.getVariantId(), FakeStore.HOODIE_UNSOLD_VARIANT_ID);
        assertFalse(unsold.isActive(), "the combination exists and is not sold");
        assertFalse(store.isOptionAvailable(hoodie, bigNavy, 1, "Heather Gray"));

        assertNull(store.variantWith(hoodie, mediumNavy, 1, "Purple"), "the store has no such combination");
        assertFalse(store.isOptionAvailable(hoodie, mediumNavy, 1, "Purple"));
        assertNull(store.variantWith(hoodie, mediumNavy, 2, "Navy"), "the product has no third option");
        assertNull(store.variantWith(hoodie, mediumNavy, -1, "Navy"));
        assertNull(store.variantWith(hoodie, null, 0, "M"));
        assertNull(store.variantWith(null, mediumNavy, 0, "M"));
        assertEquals(mediumNavy.getOptionValues(), List.of("M", "Navy"), "asking changes nothing on the selected one");
    }

    @Test
    public void theOrderSheetCellIsTheVariantWithExactlyThoseValues() {
        final StoreCatalog store = as(ken);
        final StoreProduct hoodie = hoodie();
        assertEquals(store.variantAt(hoodie, "M", "Navy").getVariantId(), FakeStore.HOODIE_M_NAVY_VARIANT_ID);
        assertFalse(store.variantAt(hoodie, "2XL", "Heather Gray").isActive());
        assertNull(store.variantAt(hoodie, "M", "Purple"));
        assertNull(store.variantAt(hoodie, "M", ""), "half a combination is none");
        assertNull(store.variantAt(null, "M", "Navy"));

        final StoreProduct shirt = store.product(CFPW, FakeStore.TRIP_SHIRT_ID);
        assertEquals(store.variantAt(shirt, "M", "").getVariantId(), FakeStore.TRIP_SHIRT_M_VARIANT_ID,
                "a one-option product has no second value");
        assertEquals(store.variantAt(shirt, "M", null).getVariantId(), FakeStore.TRIP_SHIRT_M_VARIANT_ID);
        final StoreProduct rosary = store.product(CFPW, FakeStore.ROSARY_ID);
        assertEquals(store.variantAt(rosary, "", "").getVariantId(), FakeStore.ROSARY_VARIANT_ID,
                "a product without options is one cell");
        assertEquals(store.variantAt(rosary, null, null).getVariantId(), FakeStore.ROSARY_VARIANT_ID);
    }

    @Test
    public void optionValuesSelectionAndSwatchesAreReadFromTheProduct() {
        final StoreCatalog store = anonymous();
        final StoreProduct hoodie = hoodie();
        final StoreVariant mediumNavy = hoodie.variant(FakeStore.HOODIE_M_NAVY_VARIANT_ID);
        assertEquals(store.optionValues(hoodie, 0), List.of("S", "M", "L", "XL", "2XL"));
        assertEquals(store.optionValues(hoodie, 1), List.of("Navy", "Heather Gray"));
        assertTrue(store.optionValues(hoodie, 2).isEmpty());
        assertTrue(store.optionValues(hoodie, -1).isEmpty());
        assertTrue(store.optionValues(null, 0).isEmpty());

        assertTrue(store.isSelected(mediumNavy, 0, "M"));
        assertTrue(store.isSelected(mediumNavy, 1, "Navy"));
        assertFalse(store.isSelected(mediumNavy, 1, "Heather Gray"));
        assertFalse(store.isSelected(mediumNavy, 2, "Navy"));
        assertFalse(store.isSelected(mediumNavy, -1, "M"));
        assertFalse(store.isSelected(null, 0, "M"));

        assertEquals(store.swatch(hoodie, 1, "Navy"), "#1f2a44");
        assertEquals(store.swatch(hoodie, 1, "Heather Gray"), "#b8bcc4");
        assertEquals(store.swatch(hoodie, 0, "M"), "", "a size is a text pill");
        assertEquals(store.swatch(hoodie, 1, "Purple"), "");
        assertEquals(store.swatch(hoodie, 5, "Navy"), "");
        assertEquals(store.swatch(null, 1, "Navy"), "");
    }

    @Test
    public void aVariantShowsItsOwnPictureElseTheCover() {
        final StoreCatalog store = anonymous();
        final StoreProduct pictured = product(shelfId, "Pictured", ProductStatus.ACTIVE, 500L);
        final TripPicture cover = new TripPicture("storePictures/x/y/1", "Front", 1920, 1920, "#000000");
        final TripPicture back = new TripPicture("storePictures/x/y/2", "Back", 1920, 1920, "#ffffff");
        pictured.setPictures(List.of(cover, back));
        final StoreVariant variant = pictured.getVariants().get(0);
        assertEquals(store.pictureFor(pictured, variant), cover, "a variant pointing at none shows the cover");
        variant.setPictureIndex(1);
        assertEquals(store.pictureFor(pictured, variant), back);
        variant.setPictureIndex(2);
        assertEquals(store.pictureFor(pictured, variant), cover, "a reference past the list falls back to the cover");
        variant.setPictureIndex(-1);
        assertEquals(store.pictureFor(pictured, variant), cover);
        assertEquals(store.pictureFor(pictured, null), cover);
        assertNull(store.pictureFor(hoodie(), null), "a product with no picture is a designed state");
        assertNull(store.pictureFor(null, variant));
    }

    // ------------------------------------------------------------------ price

    @Test
    public void theCardPriceIsTheLowestSoldAndASaleIsJudgedOnThatVariant() {
        final StoreCatalog store = anonymous();
        final StoreProduct hoodie = hoodie();
        assertEquals(store.priceLabelCents(hoodie), 4200L);
        assertFalse(store.hasPriceRange(hoodie), "every size costs the same");
        assertTrue(store.isOnSale(hoodie));
        assertEquals(store.compareAtCents(hoodie), 4800L);

        final StoreProduct mixed = product(shelfId, "Mixed", ProductStatus.ACTIVE, 1000L);
        mixed.getVariants().get(0).setCompareAtCents(900L);
        mixed.getVariants().add(StoreVariant.builder().variantId(StoreIds.newId()).priceCents(2000L)
                .compareAtCents(3000L).build());
        mixed.getVariants().add(StoreVariant.builder().variantId(StoreIds.newId()).priceCents(100L)
                .compareAtCents(500L).active(false).build());
        assertEquals(store.priceLabelCents(mixed), 1000L, "a variant that is not sold sets no price");
        assertTrue(store.hasPriceRange(mixed), "the card says From");
        assertFalse(store.isOnSale(mixed), "a was-price below the price is no sale, and the cheapest decides");
        assertEquals(store.compareAtCents(mixed), 0L);

        assertEquals(store.priceLabelCents(null), 0L);
        assertFalse(store.hasPriceRange(null));
        assertFalse(store.isOnSale(null));
        assertEquals(store.compareAtCents(null), 0L);
        assertEquals(store.money(123456L), "$1,234.56");
        assertEquals(new StoreCatalog().money(1995L), "$19.95", "the bean a page gets formats the same way");
        assertEquals(store.money(0L), MoneyMath.formatCents(0L));
        assertEquals(store.ratePercent(82_500), "8.25");
        assertEquals(store.ratePercent(83_750), "8.375");
        assertEquals(store.ratePercent(63_125), "6.3125");
        assertEquals(store.ratePercent(100_000), "10");
        assertEquals(store.ratePercent(0), "0");
    }

    // ------------------------------------------------------------------ the order window

    @Test
    public void theWindowIsJudgedOnTheStoresClockNotUtc() {
        final String zone = zoneOnAnotherDay();
        final String orgId = openStoreIn(zone);
        final LocalDateTime storeNow = LocalDateTime.now(ZoneId.of(zone));
        final LocalDateTime utcNow = LocalDateTime.now(ZoneOffset.UTC);
        assertFalse(storeNow.toLocalDate().equals(utcNow.toLocalDate()), "the fixture: a store on another day");
        final StoreCatalog store = anonymous();
        final StoreProduct item = product(orgId, "Windowed", ProductStatus.ACTIVE, 500L);
        // One bound that the store's clock and UTC judge differently, whichever side of UTC the zone is on.
        final LocalDateTime between = storeNow.isAfter(utcNow) ? storeNow.minusHours(1) : storeNow.plusHours(1);

        item.setAvailableFrom(between);
        assertEquals(store.windowState(item), storeNow.isAfter(utcNow) ? StoreCatalog.WINDOW_OPEN
                : StoreCatalog.WINDOW_NOT_YET, "opening, on the store's clock");
        item.setAvailableFrom(null);
        item.setAvailableUntil(between);
        assertEquals(store.windowState(item), storeNow.isAfter(utcNow) ? StoreCatalog.WINDOW_CLOSED
                : StoreCatalog.WINDOW_OPEN, "closing, on the store's clock");
    }

    @Test
    public void theWindowOpensAtItsStartAndIsClosedFromItsEndOn() {
        final String zone = zoneOnAnotherDay();
        final String orgId = openStoreIn(zone);
        final LocalDateTime now = LocalDateTime.now(ZoneId.of(zone));
        final StoreCatalog store = anonymous();
        final StoreProduct item = product(orgId, "Boundaries", ProductStatus.ACTIVE, 500L);
        assertEquals(store.windowState(item), StoreCatalog.WINDOW_OPEN, "no window is always open");
        assertEquals(store.windowState(null), StoreCatalog.WINDOW_CLOSED);

        item.setAvailableFrom(now.plusSeconds(30));
        assertEquals(store.windowState(item), StoreCatalog.WINDOW_NOT_YET, "seconds before it opens");
        item.setAvailableFrom(now.minusSeconds(1));
        assertEquals(store.windowState(item), StoreCatalog.WINDOW_OPEN, "open from its start");
        item.setAvailableUntil(now.plusSeconds(30));
        assertEquals(store.windowState(item), StoreCatalog.WINDOW_OPEN, "seconds before it closes");
        item.setAvailableUntil(now.minusSeconds(1));
        assertEquals(store.windowState(item), StoreCatalog.WINDOW_CLOSED, "closed once its end has come");
        item.setAvailableFrom(now.plusDays(1));
        item.setAvailableUntil(now.plusDays(2));
        assertEquals(store.windowState(item), StoreCatalog.WINDOW_NOT_YET);
    }

    @Test
    public void daysLeftCountsTheStoresCalendarDays() {
        final String zone = zoneOnAnotherDay();
        final String orgId = openStoreIn(zone);
        final LocalDate today = LocalDate.now(ZoneId.of(zone));
        final StoreCatalog store = anonymous();
        final StoreProduct item = product(orgId, "Countdown", ProductStatus.ACTIVE, 500L);
        assertNull(store.daysLeft(item), "no closing time, nothing to count");
        assertNull(store.daysLeft(null));
        item.setAvailableUntil(today.atTime(23, 59, 59));
        assertEquals(store.daysLeft(item), Integer.valueOf(0), "the closing day itself, on the store's calendar");
        item.setAvailableUntil(today.plusDays(3).atTime(9, 0));
        assertEquals(store.daysLeft(item), Integer.valueOf(3));
        item.setAvailableUntil(today.minusDays(1).atTime(9, 0));
        assertNull(store.daysLeft(item), "already closed");
    }

    @Test
    public void theClosingAndOpeningDaysAreWrittenInTheReadersLanguage() {
        final StoreCatalog store = anonymous();
        final StoreProduct item = product(shelfId, "Labeled", ProductStatus.ACTIVE, 500L);
        assertNull(store.closesLabel(item));
        assertNull(store.opensLabel(item));
        assertNull(store.closesLabel(null));
        assertNull(store.opensLabel(null));
        item.setAvailableFrom(LocalDateTime.of(2027, 2, 14, 8, 0));
        item.setAvailableUntil(LocalDateTime.of(2027, 3, 1, 23, 59));
        assertEquals(store.closesLabel(item), "Mar 1");
        assertEquals(store.opensLabel(item), "Feb 14");
        final String spanish = TenancyFixtures.onSite(TenancyFixtures.siteOf(shelfId), Locale.forLanguageTag("es"),
                () -> store.closesLabel(item));
        assertTrue(spanish.contains("mar") && spanish.contains("1") && !"Mar 1".equals(spanish), spanish);
        final String croatian = TenancyFixtures.onSite(TenancyFixtures.siteOf(shelfId),
                Locale.forLanguageTag("hr"), () -> store.opensLabel(item));
        assertTrue(croatian.startsWith("14.") && !"Feb 14".equals(croatian), croatian);
    }

    // ------------------------------------------------------------------ hero, trip gear, badges

    @Test
    public void theHeroIsTheFirstFeaturedProductWhoseWindowIsOpen() {
        assertEquals(anonymous().featured(CFPW).getTitle(), "Pilgrim Hoodie");
        final String orgId = openStoreIn("America/Chicago");
        assertNull(anonymous().featured(orgId), "an empty shelf has no hero");
        final LocalDateTime now = LocalDateTime.now(ZoneId.of("America/Chicago"));
        final StoreProduct over = product(orgId, "Featured but over", ProductStatus.ACTIVE, 500L);
        over.setFeatured(true);
        over.setSortOrder(1);
        over.setAvailableUntil(now.minusDays(1));
        saved(over);
        saved(product(orgId, "Plain", ProductStatus.ACTIVE, 500L));
        assertNull(anonymous().featured(orgId), "a featured product whose window closed is no hero");
        final StoreProduct current = product(orgId, "Featured now", ProductStatus.ACTIVE, 500L);
        current.setFeatured(true);
        current.setSortOrder(2);
        saved(current);
        assertEquals(anonymous().featured(orgId).getTitle(), "Featured now");
    }

    @Test
    public void tripGearIsWhatIsTiedToATripThisViewerTravelsOn() {
        assertEquals(titles(as(ken).tripGear(CFPW)), List.of("Spring Demo Trip T-Shirt"));
        assertTrue(as(member).tripGear(CFPW).isEmpty(), "a member on no trip");
        assertTrue(anonymous().tripGear(CFPW).isEmpty());
    }

    @Test
    public void aDeletedTripNoLongerMakesAnythingTripGearOrVisible() {
        final Organization org = StoreStaffFixtures.orgWithStore("Gear");
        final String orgId = org.getId().getValue();
        StoreStaffFixtures.readyStore(org, true);
        final Person traveler = StoreStaffFixtures.member(org, "Tess");
        final Trip trip = TenancyFixtures.tripOwnedBy(org, traveler);
        final StoreProduct mug = product(orgId, "Trip mug", ProductStatus.ACTIVE, 900L);
        mug.setTripIds(List.of(trip.getId()));
        saved(mug);
        final StoreProduct shirt = product(orgId, "Trip shirt", ProductStatus.ACTIVE, 2000L);
        shirt.setTripIds(List.of(trip.getId()));
        shirt.setVisibility(ProductVisibility.TRAVELERS);
        saved(shirt);
        assertEquals(titles(as(traveler).catalog(orgId, null)), List.of("Trip mug", "Trip shirt"));
        assertEquals(titles(as(traveler).tripGear(orgId)), List.of("Trip mug", "Trip shirt"));
        assertEquals(anonymous().badges(mug), List.of(StoreCatalog.BADGE_TRIP_GEAR));

        assertTrue(DAO.getInstance().deleteTrip(trip), "the fixture: the trip is deleted, the products untouched");
        for (final StoreCatalog store : List.of(as(traveler), anonymous(), new StoreCatalog(TestCallers::siteAdmin))) {
            assertEquals(titles(store.catalog(orgId, null)), List.of("Trip mug"),
                    "a product for the travelers of a trip that is gone is nobody's to see");
            assertNull(store.product(orgId, shirt.getProductId()));
            assertTrue(store.tripGear(orgId).isEmpty(), "and nothing is gear for a trip that is gone");
            assertTrue(store.badges(mug).isEmpty(), "nor badged as such");
            assertTrue(store.badges(shirt).isEmpty());
        }
        assertEquals(StoreCatalog.liveTripIds(orgId, List.of(trip.getId(), FakeData.FAKE_TRIP_ID)), List.of());
        assertEquals(StoreCatalog.liveTripIds(orgId, null), List.of());
        assertEquals(StoreCatalog.liveTripIds(null, List.of(FakeData.FAKE_TRIP_ID)), List.of());
        assertEquals(StoreCatalog.liveTripIds(CFPW, List.of(" ", FakeData.FAKE_TRIP_ID, trip.getId())),
                List.of(FakeData.FAKE_TRIP_ID));
        assertTrue(StoreCatalog.isTripGone(trip.getId()));
        assertTrue(StoreCatalog.isTripGone(null));
        assertFalse(StoreCatalog.isTripGone(FakeData.FAKE_TRIP_ID));
    }

    @Test
    public void badgesComeInCardOrder() {
        final StoreCatalog store = as(ken);
        assertEquals(store.badges(hoodie()), List.of(StoreCatalog.BADGE_SALE, StoreCatalog.BADGE_ORDER_BY,
                StoreCatalog.BADGE_FINAL_SALE));
        assertEquals(store.badges(store.product(CFPW, FakeStore.TRIP_SHIRT_ID)),
                List.of(StoreCatalog.BADGE_TRIP_GEAR));
        assertTrue(store.badges(store.product(CFPW, FakeStore.ROSARY_ID)).isEmpty());
        assertTrue(store.badges(null).isEmpty());

        final StoreProduct every = product(shelfId, "Every badge", ProductStatus.ACTIVE, 500L);
        every.getVariants().get(0).setCompareAtCents(900L);
        every.setAvailableUntil(LocalDateTime.now().plusDays(30));
        every.setTripIds(List.of(TenancyFixtures.tripOwnedBy(shelf).getId()));
        every.setFinalSale(true);
        assertEquals(store.badges(every), List.of("SALE", "ORDER_BY", "TRIP_GEAR", "FINAL_SALE"));
        every.setTripIds(List.of(FakeData.FAKE_TRIP_ID, "no-such-trip"));
        assertEquals(store.badges(every), List.of("SALE", "ORDER_BY", "FINAL_SALE"),
                "another organization's trip, or one that does not exist, makes nothing trip gear here");
        every.setTripIds(List.of(TenancyFixtures.tripOwnedBy(shelf).getId()));
        every.setAvailableUntil(LocalDateTime.now().minusDays(30));
        assertEquals(store.badges(every), List.of("SALE", "TRIP_GEAR", "FINAL_SALE"),
                "a closed window is the window's to say, not a badge");
    }

    // ------------------------------------------------------------------ policies

    @Test
    public void aPublishedPolicyIsAnsweredToAnyoneAndAnUnpublishedOneToNobody() {
        final StoreCatalog store = new StoreCatalog(StoreCatalogTest::noCaller);
        final WaiverVersion terms = store.policy(CFPW, TERMS);
        assertEquals(terms.getNumber(), 1);
        assertTrue(terms.getBodyHtml().contains("CFPW is the seller"));
        assertTrue(store.policyHtml(CFPW, TERMS).contains("CFPW is the seller"));
        assertTrue(store.policyHtml(CFPW, REFUND).contains("Final sale"));
        assertTrue(store.hasPolicies(CFPW));

        assertNull(store.policy(CFPW, "PRIVACY"), "only the two store kinds are the store's to answer");
        assertEquals(store.policyHtml(CFPW, "PRIVACY"), "");
        assertNull(store.policy(CFPW, "NO_SUCH_KIND"));
        assertEquals(store.policyHtml(CFPW, null), "");
        assertNull(store.policy(null, TERMS));

        final Organization org = StoreStaffFixtures.orgWithStore("Half");
        final String orgId = org.getId().getValue();
        assertFalse(store.hasPolicies(orgId));
        assertTrue(new WaiverCommands(TestCallers::siteAdmin).createDocument(orgId,
                AdminDocKind.STORE_TERMS, null, StoreStaffFixtures.TERMS_BODY, null).ok());
        assertNotNull(store.policy(orgId, TERMS));
        assertNull(store.policy(orgId, REFUND));
        assertFalse(store.hasPolicies(orgId), "both must be published");
    }

    /** A caller source for a read that must ask no caller at all: the policies are public text. */
    private static Caller noCaller() {
        throw new AssertionError("a public policy read asked who is calling");
    }

    // ------------------------------------------------------------------ text a page writes unescaped

    @Test
    public void theIntroAndADescriptionAreCleanedOnTheWayOut() {
        final Organization org = StoreStaffFixtures.orgWithStore("Hostile");
        final String orgId = org.getId().getValue();
        final StoreCatalog store = anonymous();
        assertEquals(store.introHtml(orgId), "", "no intro is blank, never null");
        final StoreSettings settings = StoreStaffFixtures.storedSettings(orgId);
        settings.setIntroHtml("<p onclick=\"steal()\">Welcome <b>all</b></p><script>alert(1)</script>");
        StoreStaffFixtures.save(settings);
        final String intro = store.introHtml(orgId);
        assertTrue(intro.contains("Welcome <b>all</b>"), intro);
        assertFalse(intro.contains("script"), intro);
        assertFalse(intro.contains("onclick"), intro);
        assertFalse(intro.contains("steal"), intro);

        final StoreProduct stored = product(orgId, "Stored raw", ProductStatus.ACTIVE, 500L);
        stored.setDescriptionHtml("<p>Soft <i>cotton</i></p><script>alert(2)</script>"
                + "<a href=\"#\" onclick=\"steal()\">more</a>");
        final String description = store.descriptionHtml(stored);
        assertTrue(description.contains("Soft <i>cotton</i>"), description);
        assertFalse(description.contains("script"), description);
        assertFalse(description.contains("onclick"), description);
        assertEquals(store.descriptionHtml(product(orgId, "Bare", ProductStatus.ACTIVE, 500L)), "");
        assertEquals(store.descriptionHtml(null), "");
        assertTrue(store.introHtml(CFPW).startsWith("<p>Gear for your trip"));
    }

    // ------------------------------------------------------------------ the seller

    @Test
    public void theSellerIsTheOrganizationWithTheSettingsAddressAndContacts() throws IOException {
        final StoreCatalog store = anonymous();
        final Organization cfpw = DAO.getInstance().getOrganization(Organization.Id.from(CFPW), Cached.YES)
                .orElseThrow();
        assertEquals(store.sellerName(CFPW), cfpw.getName());
        assertEquals(store.storeName(CFPW), "CFPW Store");
        assertEquals(store.settings(CFPW).getName(), "CFPW Store");
        assertEquals(store.sellerAddress(CFPW), "100 Example Street\nSpringfield, TX 75000");
        assertEquals(store.sellerEmail(CFPW), "store@example.com");
        assertEquals(store.sellerPhone(CFPW), "555-0100");
        assertEquals(store.sellerPhone(ACME), "", "Acme names no phone");
        assertEquals(store.sellerEmail(ACME), "orders@example.org");

        final Organization org = StoreStaffFixtures.orgWithStore("Seller");
        final String orgId = org.getId().getValue();
        assertEquals(store.storeName(orgId), org.getName(), "a store with no name of its own is the organization's");
        assertEquals(store.sellerAddress(orgId), "");
        assertEquals(store.sellerPhone(orgId), "");
        assertEquals(store.sellerEmail(orgId), "", "no settings address and no contact address: blank, never null");
        org.setContactEmail("office@example.org");
        assertTrue(DAO.getInstance().saveOrganization(org));
        assertEquals(store.sellerEmail(orgId), "office@example.org", "the organization's contact is the fallback");
        final StoreSettings settings = StoreStaffFixtures.storedSettings(orgId);
        settings.setSellerEmail("shop@example.org");
        StoreStaffFixtures.save(settings);
        assertEquals(store.sellerEmail(orgId), "shop@example.org", "the settings' own address wins");

        assertEquals(store.sellerName("no-such-org"), "");
        assertEquals(store.sellerName(null), "");
        assertEquals(store.sellerName(" "), "");
        assertEquals(store.sellerAddress("no-such-org"), "");
        assertEquals(store.sellerEmail(null), "");
        assertEquals(StoreCatalog.sellerEmailOf(null, null), "");
        assertEquals(StoreCatalog.sellerEmailOf(StoreSettings.blank(orgId), null), "");
        assertEquals(StoreCatalog.sellerEmailOf(null, TenancyFixtures.reread(org)), "office@example.org");
    }

    // ------------------------------------------------------------------ addresses

    @Test
    public void everyAddressNamesTheOrganizationAndIsStorePathsOwn() {
        final StoreCatalog store = anonymous();
        final StoreProduct hoodie = hoodie();
        final List<String> urls = List.of(store.storeUrl(CFPW), store.categoryUrl(CFPW, "Trip gear"),
                store.productUrl(hoodie), store.sheetUrl(hoodie),
                store.variantUrl(hoodie, FakeStore.HOODIE_M_NAVY_VARIANT_ID), store.cartUrl(CFPW),
                store.checkoutUrl(CFPW), store.ordersUrl(CFPW), store.orderUrl(CFPW, "20261209-abc"),
                store.policyUrl(CFPW));
        for (final String url : urls) {
            assertTrue(url.startsWith("/store/") && url.contains("?org=" + CFPW), url);
        }
        assertEquals(store.storeUrl(CFPW), StorePaths.index(CFPW));
        assertEquals(store.categoryUrl(CFPW, "Trip gear"), StorePaths.category(CFPW, "Trip gear"));
        assertTrue(store.categoryUrl(CFPW, "Trip gear").endsWith("&cat=Trip+gear"), "the category is encoded");
        assertEquals(store.categoryUrl(CFPW, " "), StorePaths.index(CFPW));
        assertEquals(store.productUrl(hoodie), StorePaths.product(CFPW, FakeStore.HOODIE_ID));
        assertEquals(store.sheetUrl(hoodie), StorePaths.sheet(CFPW, FakeStore.HOODIE_ID));
        assertEquals(store.sheetUrl(hoodie), store.productUrl(hoodie) + "&sheet=1");
        assertEquals(store.variantUrl(hoodie, FakeStore.HOODIE_M_NAVY_VARIANT_ID),
                StorePaths.variant(CFPW, FakeStore.HOODIE_ID, FakeStore.HOODIE_M_NAVY_VARIANT_ID));
        assertEquals(store.cartUrl(CFPW), StorePaths.cart(CFPW));
        assertEquals(store.checkoutUrl(CFPW), StorePaths.checkout(CFPW));
        assertEquals(store.ordersUrl(CFPW), StorePaths.orders(CFPW));
        assertEquals(store.orderUrl(CFPW, "20261209-abc"), StorePaths.order(CFPW, "20261209-abc"));
        assertEquals(store.policyUrl(CFPW), StorePaths.policy(CFPW));
        assertEquals(store.adminUrl(CFPW, "orders"), StorePaths.admin(CFPW, "orders"));
        assertTrue(store.adminUrl(CFPW, "orders").contains("orgId=" + CFPW));
        assertEquals(store.productEditUrl(CFPW, FakeStore.HOODIE_ID),
                StorePaths.adminProduct(CFPW, FakeStore.HOODIE_ID));
        assertTrue(store.productEditUrl(CFPW, "").endsWith("orgId=" + CFPW), "a blank id opens a new product");
        assertEquals(store.productUrl(null), "");
        assertEquals(store.sheetUrl(null), "");
        assertEquals(store.variantUrl(null, "x"), "");
    }

    @Test
    public void aStorePageOnAnOrganizationsOwnSiteIsThatOrganizations() {
        final StoreCatalog store = anonymous();
        assertEquals(TenancyFixtures.onSite(TenancyFixtures.siteOf(CFPW), () -> store.orgIdFor(ACME)), CFPW,
                "the site decides, whatever the address says");
        assertNull(TenancyFixtures.onSite(TenancyFixtures.siteOf(FakeData.BETA_ORG_ID), () -> store.orgIdFor(CFPW)),
                "a site whose organization has no store has no store page");
    }

    @Test
    public void aManagerPreviewKeepsToWhatTheManagerMaySee() {
        assertTrue(titles(as(shelfStaff).catalog(CFPW, null)).contains("Pilgrim Hoodie"),
                "another store's staff is a customer here");
        assertFalse(titles(as(shelfStaff).catalog(CFPW, null)).contains("Spring Demo Trip T-Shirt"));
    }
}
