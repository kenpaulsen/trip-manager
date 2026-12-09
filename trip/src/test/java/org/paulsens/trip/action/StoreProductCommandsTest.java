package org.paulsens.trip.action;

import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.mockito.Mockito;
import org.paulsens.trip.action.BudgetViews.Choice;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.PhotoFixtures;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.StoreStaffFixtures.assertSaid;
import static org.paulsens.trip.action.StoreStaffFixtures.callerOf;
import static org.paulsens.trip.action.StoreStaffFixtures.growls;
import static org.paulsens.trip.action.StoreStaffFixtures.product;
import static org.paulsens.trip.action.StoreStaffFixtures.saved;
import static org.paulsens.trip.action.StoreStaffFixtures.stored;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * A store's products as its staff manage them ({@code docs/store.md}, "StoreProductCommands"): who may, the
 * editor's heap draft and what a save makes of it, the validation with its sentences and tabs, the list's
 * commands, and the audit trail. Every store here is the test's own; the seeded ones are only read.
 */
public class StoreProductCommandsTest {

    private static final String NOT_ALLOWED = "feedback.storeProducts.notAllowed";
    private static final String EXPIRED = "feedback.storeProducts.draftExpired";
    private static final String LARGEST = MoneyMath.formatCents(MoneyForms.MAX_CENTS);

    /** One store of a test's own, and the Store Items holder who stocks it. */
    private record Shop(Organization org, String orgId, Person staff) {

        StoreProductCommands products() {
            return as(staff);
        }
    }

    @BeforeClass
    public void seed() {
        StoreStaffFixtures.reseed();
    }

    private static Shop newShop() {
        final Organization org = StoreStaffFixtures.orgWithStore("Stock");
        return new Shop(org, org.getId().getValue(),
                StoreStaffFixtures.memberHolding(org, "Ivy", PrivilegeCommands.STORE_ITEMS));
    }

    /** The bean as one person drives it, with a picture bean of the same person over the local picture store. */
    private static StoreProductCommands as(final Person person) {
        final StoreProductCommands bean = new StoreProductCommands(() -> callerOf(person));
        bean.setPicturesForTest(picturesOf(person));
        return bean;
    }

    private static StorePictureCommands picturesOf(final Person person) {
        final MediaCommands media = Mockito.mock(MediaCommands.class);
        Mockito.when(media.isUploadEnabled()).thenReturn(false);
        final StorePictureCommands pictures = new StorePictureCommands(() -> callerOf(person));
        pictures.setMediaForTest(media);
        return pictures;
    }

    private static void assertRefused(final BooleanSupplier command, final String sentence) {
        assertSaid(growls(() -> assertFalse(command.getAsBoolean())), sentence);
    }

    /** A new product's draft with a title: the least that can be saved. */
    private static String titledDraft(final Shop shop, final String title) {
        final String token = shop.products().openDraft(shop.orgId(), "");
        assertNotNull(token);
        shop.products().draft(shop.orgId(), token).setTitle(title);
        return token;
    }

    /** Saves a new product through the editor and answers its id. */
    private static String savedThroughEditor(final Shop shop, final String title, final long cents) {
        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, title);
        assertTrue(bean.setAllPrices(shop.orgId(), token, cents));
        assertTrue(bean.saveDraft(shop.orgId(), token));
        final String id = bean.productId(shop.orgId(), token);
        assertTrue(bean.discardDraft(shop.orgId(), token));
        return id;
    }

    private static Trip trip(final Organization org, final String title, final int startsInDays) {
        final LocalDateTime start = LocalDateTime.now().plusDays(startsInDays);
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title(title).startDate(start)
                .endDate(start.plusDays(5)).build();
        trip.setOrgId(org.getId().getValue());
        try {
            assertTrue(DAO.getInstance().saveTrip(trip));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return trip;
    }

    /** Makes a draft look abandoned: the shared registry has no clock to hand in. */
    private static void idleOut(final String token) throws ReflectiveOperationException {
        final Field entries = StoreProductDrafts.class.getDeclaredField("entries");
        entries.setAccessible(true);
        final Object entry = ((Map<?, ?>) entries.get(StoreProductDrafts.shared())).get(token);
        final Field touched = entry.getClass().getDeclaredField("touched");
        touched.setAccessible(true);
        touched.set(entry, Instant.now().minus(StoreProductDrafts.IDLE_TTL).minusSeconds(60));
    }

    private static List<String> messages(final List<StoreProductCommands.Problem> problems) {
        return problems.stream().map(StoreProductCommands.Problem::message).toList();
    }

    // ------------------------------------------------------------------ who

    @Test
    public void onlyTheStoresStaffManageItsProducts() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final String productId = savedThroughEditor(shop, "Candle", 500L);
        final Person admin = StoreStaffFixtures.memberHolding(shop.org(), "Ada", PrivilegeCommands.STORE_ADMIN);
        final Person orgAdmin = StoreStaffFixtures.member(shop.org(), "Olga");
        TenancyFixtures.makeOrgAdmin(shop.org(), orgAdmin);
        final Shop elsewhere = newShop();
        final String refusal = Text.get(NOT_ALLOWED);
        final String ownToken = shop.products().openDraft(orgId, productId);

        for (final StoreProductCommands may : List.of(shop.products(), as(admin),
                new StoreProductCommands(TestCallers::siteAdmin))) {
            assertEquals(may.products(orgId, "").size(), 1, "Store Items, Store Admin and a site administrator may");
            assertEquals(may.categoryChoices(orgId), List.of());
        }
        final Map<String, StoreProductCommands> refused = Map.of(
                "an org admin without a grant", as(orgAdmin),
                "another organization's staff", as(elsewhere.staff()),
                "nobody signed in", new StoreProductCommands(StoreStaffFixtures::anonymous));
        for (final Map.Entry<String, StoreProductCommands> who : refused.entrySet()) {
            final StoreProductCommands bean = who.getValue();
            assertTrue(bean.products(orgId, null).isEmpty(), who.getKey());
            assertSaid(growls(() -> assertNull(bean.openDraft(orgId, productId))), refusal);
            assertSaid(growls(() -> assertNull(bean.openDraft(orgId, ""))), refusal);
            assertRefused(() -> bean.setStatus(orgId, productId, "ACTIVE"), refusal);
            assertRefused(() -> bean.duplicate(orgId, productId), refusal);
            assertRefused(() -> bean.delete(orgId, productId), refusal);
            assertRefused(() -> bean.move(orgId, productId, 1), refusal);
            assertTrue(bean.tripChoices(orgId).isEmpty());
            assertTrue(bean.categoryChoices(orgId).isEmpty());
            assertNull(bean.draft(orgId, ownToken), "a token is no key to somebody else's draft");
            assertNull(bean.productId(orgId, ownToken));
            assertFalse(bean.isDirty(orgId, ownToken));
            assertTrue(bean.problems(orgId, ownToken).isEmpty());
            assertTrue(bean.variantRows(orgId, ownToken).isEmpty());
            assertTrue(bean.pictures(orgId, ownToken).isEmpty());
            assertRefused(() -> bean.saveDraft(orgId, ownToken), Text.get(EXPIRED));
            assertFalse(bean.discardDraft(orgId, ownToken));
        }
        assertEquals(stored(orgId, productId).getStatus(), ProductStatus.DRAFT);
        assertEquals(shop.products().products(orgId, "").size(), 1, "nothing was copied, deleted or changed");
        assertNotNull(shop.products().draft(orgId, ownToken), "and the owner's draft is untouched");

        StoreStaffFixtures.available(orgId, false);
        assertTrue(shop.products().products(orgId, "").isEmpty(), "a grant on a store that is off is inert");
        assertNull(shop.products().draft(orgId, ownToken));
        assertTrue(new StoreProductCommands(TestCallers::siteAdmin).products(orgId, "").isEmpty());
    }

    @Test
    public void aProductIdOfAnotherOrganizationFindsNothing() {
        final Shop shop = newShop();
        final Shop other = newShop();
        final String theirs = savedThroughEditor(other, "Theirs", 700L);
        final StoreProductCommands bean = shop.products();
        final String gone = Text.get("feedback.storeProducts.productGone");

        assertSaid(growls(() -> assertNull(bean.openDraft(shop.orgId(), theirs))), gone);
        assertRefused(() -> bean.setStatus(shop.orgId(), theirs, "ACTIVE"), gone);
        assertRefused(() -> bean.duplicate(shop.orgId(), theirs), gone);
        assertRefused(() -> bean.delete(shop.orgId(), theirs), gone);
        assertRefused(() -> bean.move(shop.orgId(), theirs, 1), gone);
        assertSaid(growls(() -> assertNull(bean.openDraft(shop.orgId(), FakeStore.HOODIE_ID))), gone);
        assertRefused(() -> bean.setStatus(shop.orgId(), " ", "ACTIVE"), gone);
        assertRefused(() -> bean.delete(shop.orgId(), null), gone);
        assertTrue(bean.products(shop.orgId(), "").isEmpty());
        assertEquals(stored(other.orgId(), theirs).getStatus(), ProductStatus.DRAFT);
        assertNotNull(stored(FakeData.CFPW_ORG_ID, FakeStore.HOODIE_ID), "the seeded hoodie was not touched");
    }

    // ------------------------------------------------------------------ the draft

    @Test
    public void aNewProductsDraftIsADraftWithOneVariantAndNoIdUntilItsFirstSave() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final String token = bean.openDraft(orgId, " ");
        final StoreProduct draft = bean.draft(orgId, token);
        assertSame(bean.draft(orgId, token), draft, "the same object every request, for the inputs to bind into");
        assertEquals(draft.getStatus(), ProductStatus.DRAFT);
        assertEquals(draft.getOrgId(), orgId);
        assertEquals(draft.getMinPerOrder(), 1);
        assertEquals(draft.getVariants().size(), 1, "a product always has a variant to price");
        assertNull(bean.productId(orgId, token));
        assertFalse(bean.isDirty(orgId, token));
        assertTrue(bean.pictures(orgId, token).isEmpty(), "a product takes pictures once it is saved");
        assertEquals(bean.variantRows(orgId, token).size(), 1);
        assertEquals(messages(bean.problems(orgId, token)), List.of(Text.get("feedback.storeProducts.titleNeeded")));
        assertTrue(bean.tabHasProblem(orgId, token, StoreProductCommands.TAB_DETAILS));
        assertFalse(bean.tabHasProblem(orgId, token, StoreProductCommands.TAB_VARIANTS));
        assertRefused(() -> bean.saveDraft(orgId, token), Text.get("feedback.storeProducts.titleNeeded"));
        assertTrue(bean.products(orgId, "").isEmpty(), "a refused save wrote nothing");

        draft.setTitle("  Olive Wood Cross  ");
        draft.setDescriptionHtml("<p onclick=\"steal()\">Carved <b>by hand</b></p><script>alert(1)</script>");
        draft.setTags(new ArrayList<>(List.of(" gift ", "Gift", "", "wood", "t".repeat(40))));
        assertTrue(bean.isDirty(orgId, token));
        assertTrue(bean.setAllPrices(orgId, token, 1800L));
        final String out = TestWaits.captureStdout(() -> assertTrue(bean.saveDraft(orgId, token)));

        final String id = bean.productId(orgId, token);
        assertTrue(StoreIds.isId(id), "the first save gives the product its id");
        final StoreProduct row = stored(orgId, id);
        assertEquals(row.getTitle(), "Olive Wood Cross");
        assertEquals(row.getSlug(), "olive-wood-cross", "the slug is made from the title");
        assertTrue(row.getDescriptionHtml().contains("Carved <b>by hand</b>"), row.getDescriptionHtml());
        assertFalse(row.getDescriptionHtml().contains("script"), "the description is stored cleaned");
        assertFalse(row.getDescriptionHtml().contains("onclick"));
        assertEquals(row.getTags(), List.of("gift", "wood", "t".repeat(StoreProductCommands.MAX_TAG)));
        assertEquals(row.getCreatedBy(), shop.staff().getId());
        assertNotNull(row.getCreated());
        assertNotNull(row.getUpdated());
        assertNull(row.getFirstActiveAt(), "a draft was never offered");
        assertEquals(row.getSortOrder(), 1, "a new product goes to the end of the list");
        assertEquals(row.getVersion(), 1L);
        assertTrue(StoreIds.isId(row.getVariants().get(0).getVariantId()));
        assertTrue(out.lines().anyMatch(line -> line.contains("| STORE | Product 'Olive Wood Cross' created: "
                + "status DRAFT, 1 variant(s) from $18.00") && line.endsWith("target=store:product:" + id
                + " | org=" + orgId)), out);

        final StoreProduct after = bean.draft(orgId, token);
        assertNotSame(after, draft, "the saved draft goes on from a fresh working object");
        assertEquals(after, row, "which is the saved row: its id, version, cleaned text and slug");
        assertFalse(bean.isDirty(orgId, token));
        after.setSubtitle("Second edit");
        assertTrue(bean.saveDraft(orgId, token), "and the editor may go on saving");
        assertEquals(stored(orgId, id).getSubtitle(), "Second edit");
        assertEquals(stored(orgId, id).getCreated(), row.getCreated());

        assertTrue(bean.discardDraft(orgId, token));
        assertNull(bean.draft(orgId, token), "a discarded draft is gone");
        assertFalse(bean.discardDraft(orgId, token));
        assertRefused(() -> bean.saveDraft(orgId, token), Text.get(EXPIRED));
    }

    @Test
    public void anExistingProductsDraftIsACopyAndBelongsToWhoeverOpenedIt() throws ReflectiveOperationException {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final String id = savedThroughEditor(shop, "Journal", 1495L);
        final Person colleague = StoreStaffFixtures.memberHolding(shop.org(), "Cole", PrivilegeCommands.STORE_ITEMS);
        final StoreProductCommands bean = shop.products();

        final String token = bean.openDraft(orgId, " " + id + " ");
        final StoreProduct draft = bean.draft(orgId, token);
        assertEquals(draft, stored(orgId, id));
        assertEquals(bean.productId(orgId, token), id);
        draft.setTitle("Typed and not saved");
        assertEquals(stored(orgId, id).getTitle(), "Journal", "typing changes the draft, never the row");
        assertSame(bean.draft(orgId, token), draft);

        assertNull(as(colleague).draft(orgId, token), "a colleague's request with this token finds no draft");
        assertFalse(as(colleague).isDirty(orgId, token));
        assertFalse(as(colleague).discardDraft(orgId, token));
        assertRefused(() -> as(colleague).saveDraft(orgId, token), Text.get(EXPIRED));
        assertRefused(() -> as(colleague).addOption(orgId, token, "Size", "S,M"), Text.get(EXPIRED));
        assertNull(bean.draft(newShop().orgId(), token), "nor does another organization's page");
        assertEquals(bean.draft(orgId, token).getTitle(), "Typed and not saved", "the owner's draft is whole");

        idleOut(token);
        assertNull(bean.draft(orgId, token), "an abandoned draft expires");
        assertNull(bean.productId(orgId, token));
        assertFalse(bean.isDirty(orgId, token));
        assertRefused(() -> bean.saveDraft(orgId, token), Text.get(EXPIRED));
        assertEquals(stored(orgId, id).getTitle(), "Journal");
    }

    @Test
    public void twoEditorsOfOneProductCannotOverwriteEachOther() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final String id = savedThroughEditor(shop, "Rosary", 1800L);
        final Person colleague = StoreStaffFixtures.memberHolding(shop.org(), "Cole", PrivilegeCommands.STORE_ITEMS);
        final StoreProductCommands first = shop.products();
        final StoreProductCommands second = as(colleague);
        final String firstToken = first.openDraft(orgId, id);
        final String secondToken = second.openDraft(orgId, id);

        first.draft(orgId, firstToken).setSubtitle("Hand-strung");
        second.draft(orgId, secondToken).setPickupNote("At the airport");
        assertTrue(first.saveDraft(orgId, firstToken));
        assertRefused(() -> second.saveDraft(orgId, secondToken), Text.get("feedback.shared.savedBySomeoneElse"));

        final StoreProduct row = stored(orgId, id);
        assertEquals(row.getSubtitle(), "Hand-strung", "the first save stands");
        assertNull(row.getPickupNote(), "the second wrote nothing");
        assertEquals(second.draft(orgId, secondToken).getPickupNote(), "At the airport",
                "and what the second editor typed is still in their draft");
        assertTrue(second.isDirty(orgId, secondToken));

        assertTrue(first.delete(orgId, id));
        assertRefused(() -> second.saveDraft(orgId, secondToken), Text.get("feedback.storeProducts.productGone"));
    }

    @Test
    public void theDraftNeverDecidesWhatTheStoredRowOwns() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProduct original = product(orgId, "Pictured", ProductStatus.DRAFT, 900L);
        original.setPictures(List.of(new TripPicture("storePictures/" + orgId + "/x/1", "Front", 1920, 1920,
                "#101010")));
        original.getVariants().get(0).setPictureIndex(0);
        original.setCreatedBy(Person.Id.from("the-first-author"));
        original.setFirstActiveAt(LocalDateTime.now().minusDays(30));
        saved(original);
        final StoreProductCommands bean = shop.products();
        final String token = bean.openDraft(orgId, original.getProductId());
        final StoreProduct draft = bean.draft(orgId, token);

        draft.setPictures(new ArrayList<>());
        draft.getVariants().get(0).setPictureIndex(null);
        draft.setCreatedBy(shop.staff().getId());
        draft.setCreated(LocalDateTime.now().plusYears(1));
        draft.setFirstActiveAt(null);
        draft.setOrgId(FakeData.CFPW_ORG_ID);
        draft.setProductId(FakeStore.HOODIE_ID);
        draft.setTitle("Renamed");
        assertTrue(bean.saveDraft(orgId, token));

        final StoreProduct row = stored(orgId, original.getProductId());
        assertEquals(row.getTitle(), "Renamed");
        assertEquals(row.getPictures(), original.getPictures(), "the pictures are the picture commands' to write");
        assertEquals(row.getVariants().get(0).getPictureIndex(), Integer.valueOf(0));
        assertEquals(row.getCreatedBy(), Person.Id.from("the-first-author"));
        assertEquals(row.getCreated(), stored(orgId, original.getProductId()).getCreated());
        assertNotNull(row.getFirstActiveAt(), "when it first went on sale is kept for good");
        assertEquals(row.getOrgId(), orgId);
        assertEquals(stored(FakeData.CFPW_ORG_ID, FakeStore.HOODIE_ID).getTitle(), "Pilgrim Hoodie",
                "a draft cannot be saved onto another organization's product");
        assertEquals(bean.pictures(orgId, token), original.getPictures(), "the Pictures tab shows the stored ones");
    }

    // ------------------------------------------------------------------ validation

    @Test
    public void eachProblemHasItsSentenceAndItsTab() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreSettings settings = StoreStaffFixtures.storedSettings(orgId);
        settings.setCategories(List.of("Books"));
        StoreStaffFixtures.save(settings);
        final Trip foreign = trip(newShop().org(), "Somebody else's trip", 30);
        final Trip own = trip(shop.org(), "Our trip", 30);
        final LocalDateTime now = LocalDateTime.now();

        problem(shop, StoreProductCommands.TAB_DETAILS, draft -> draft.setTitle(" "),
                Text.get("feedback.storeProducts.titleNeeded"));
        problem(shop, StoreProductCommands.TAB_DETAILS,
                draft -> draft.setTitle("t".repeat(StoreProductCommands.MAX_TITLE + 1)),
                Text.get("feedback.storeProducts.titleTooLong", StoreProductCommands.MAX_TITLE));
        problem(shop, StoreProductCommands.TAB_DETAILS,
                draft -> draft.setSubtitle("s".repeat(StoreProductCommands.MAX_SUBTITLE + 1)),
                Text.get("feedback.storeProducts.subtitleTooLong", StoreProductCommands.MAX_SUBTITLE));
        problem(shop, StoreProductCommands.TAB_DETAILS,
                draft -> draft.setDescriptionHtml("d".repeat(StoreProductCommands.MAX_DESCRIPTION + 1)),
                Text.get("feedback.storeProducts.descriptionTooLong", StoreProductCommands.MAX_DESCRIPTION));
        problem(shop, StoreProductCommands.TAB_DETAILS,
                draft -> draft.setPickupNote("p".repeat(StoreProductCommands.MAX_PICKUP_NOTE + 1)),
                Text.get("feedback.storeProducts.pickupNoteTooLong", StoreProductCommands.MAX_PICKUP_NOTE));
        problem(shop, StoreProductCommands.TAB_DETAILS, draft -> draft.setCategory("Not on the list"),
                Text.get("feedback.storeProducts.categoryUnknown"));

        problem(shop, StoreProductCommands.TAB_VARIANTS, draft -> draft.getVariants().get(0).setPriceCents(-1L),
                Text.get("feedback.storeProducts.priceOutOfRange", LARGEST));
        problem(shop, StoreProductCommands.TAB_VARIANTS,
                draft -> draft.getVariants().get(0).setPriceCents(MoneyForms.MAX_CENTS + 1),
                Text.get("feedback.storeProducts.priceOutOfRange", LARGEST));
        problem(shop, StoreProductCommands.TAB_VARIANTS,
                draft -> draft.getVariants().get(0).setCompareAtCents(-500L),
                Text.get("feedback.storeProducts.compareAtOutOfRange", LARGEST));
        problem(shop, StoreProductCommands.TAB_VARIANTS, StoreProductCommandsTest::onSaleWithNothingSold,
                Text.get("feedback.storeProducts.noActiveVariant"));
        problem(shop, StoreProductCommands.TAB_VARIANTS, StoreProductCommandsTest::twoVariantsOneSku,
                Text.get("feedback.storeProducts.duplicateSku", "mug-1"));
        problem(shop, StoreProductCommands.TAB_VARIANTS, StoreProductCommandsTest::fourOptions,
                Text.get("feedback.storeProducts.tooManyOptions", StoreProduct.MAX_OPTIONS));
        problem(shop, StoreProductCommands.TAB_VARIANTS, StoreProductCommandsTest::tooManyVariants,
                Text.get("feedback.storeProducts.tooManyVariants", StoreProduct.MAX_VARIANTS + 1,
                        StoreProduct.MAX_VARIANTS));

        final String window = Text.get("feedback.storeProducts.windowOrder");
        problem(shop, StoreProductCommands.TAB_AVAILABILITY, draft -> window(draft, now.plusDays(2), now.plusDays(1)),
                window);
        problem(shop, StoreProductCommands.TAB_AVAILABILITY, draft -> window(draft, now, now), window);
        final String minRange = Text.get("feedback.storeProducts.minOutOfRange",
                StoreProductCommands.MAX_LINE_QUANTITY);
        problem(shop, StoreProductCommands.TAB_AVAILABILITY, draft -> draft.setMinPerOrder(0), minRange);
        problem(shop, StoreProductCommands.TAB_AVAILABILITY,
                draft -> draft.setMinPerOrder(StoreProductCommands.MAX_LINE_QUANTITY + 1), minRange);
        problem(shop, StoreProductCommands.TAB_AVAILABILITY, draft -> draft.setMaxPerOrder(-1),
                Text.get("feedback.storeProducts.maxNegative"));
        problem(shop, StoreProductCommands.TAB_AVAILABILITY, draft -> limits(draft, 5, 4),
                Text.get("feedback.storeProducts.minOverMax"));

        problem(shop, StoreProductCommands.TAB_TRIPS, draft -> draft.setVisibility(ProductVisibility.TRAVELERS),
                Text.get("feedback.storeProducts.travelersNeedTrip"));
        final String notOurs = Text.get("feedback.storeProducts.tripNotOurs");
        problem(shop, StoreProductCommands.TAB_TRIPS, draft -> draft.setTripIds(List.of(foreign.getId())), notOurs);
        problem(shop, StoreProductCommands.TAB_TRIPS, draft -> draft.setTripIds(List.of(FakeData.FAKE_TRIP_ID)),
                notOurs);
        problem(shop, StoreProductCommands.TAB_TRIPS, draft -> travelersOf(draft, foreign.getId()),
                Text.get("feedback.storeProducts.travelersNeedTrip"), notOurs);
        assertTrue(shop.products().products(orgId, "").isEmpty(), "no refused draft was saved");

        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, "Everything in order");
        final StoreProduct draft = bean.draft(orgId, token);
        draft.setCategory(" Books ");
        draft.setVisibility(ProductVisibility.TRAVELERS);
        draft.setTripIds(new ArrayList<>(List.of(own.getId(), "no-such-trip", own.getId(), " ")));
        window(draft, now, now.plusDays(1));
        limits(draft, 4, 4);
        draft.getVariants().get(0).setPriceCents(2000L);
        draft.getVariants().get(0).setCompareAtCents(1500L);
        draft.setStatus(ProductStatus.ACTIVE);
        assertTrue(bean.problems(orgId, token).isEmpty());
        assertTrue(bean.saveDraft(orgId, token), "a was-price below the price is saved as typed: it is just no sale");
        final StoreProduct row = stored(orgId, bean.productId(orgId, token));
        assertEquals(row.getTripIds(), List.of(own.getId()), "each trip once, and an id that names no trip is dropped");
        assertEquals(row.getVariants().get(0).getCompareAtCents(), Long.valueOf(1500L));
        assertFalse(row.getVariants().get(0).isOnSale());
    }

    /** One draft with one thing wrong: {@code problems}, the tab's dot and the save's refusal all say it. */
    private static void problem(final Shop shop, final String tab, final Consumer<StoreProduct> wrong,
            final String sentence, final String... more) {
        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, "Mug");
        wrong.accept(bean.draft(shop.orgId(), token));
        final List<StoreProductCommands.Problem> found = bean.problems(shop.orgId(), token);
        final List<String> expected = new ArrayList<>(List.of(sentence));
        expected.addAll(List.of(more));
        assertEquals(messages(found), expected);
        assertTrue(found.stream().allMatch(one -> one.tab().equals(tab)), sentence);
        for (final String each : List.of(StoreProductCommands.TAB_DETAILS, StoreProductCommands.TAB_PICTURES,
                StoreProductCommands.TAB_VARIANTS, StoreProductCommands.TAB_AVAILABILITY,
                StoreProductCommands.TAB_TRIPS)) {
            assertEquals(bean.tabHasProblem(shop.orgId(), token, each), each.equals(tab), each);
        }
        final List<String> said = growls(() -> assertFalse(bean.saveDraft(shop.orgId(), token)));
        assertSaid(said, sentence);
        assertSaid(said, Text.get("feedback.shared.notSaved"));
        assertTrue(bean.discardDraft(shop.orgId(), token));
    }

    private static void travelersOf(final StoreProduct draft, final String... tripIds) {
        draft.setVisibility(ProductVisibility.TRAVELERS);
        draft.setTripIds(new ArrayList<>(List.of(tripIds)));
    }

    private static void onSaleWithNothingSold(final StoreProduct draft) {
        draft.setStatus(ProductStatus.ACTIVE);
        draft.getVariants().get(0).setActive(false);
    }

    private static void twoVariantsOneSku(final StoreProduct draft) {
        draft.getVariants().get(0).setSku("MUG-1");
        draft.getVariants().add(StoreVariant.builder().variantId(StoreIds.newId()).sku(" mug-1 ").build());
        draft.getVariants().add(StoreVariant.builder().variantId(StoreIds.newId()).sku(" ").build());
        draft.getVariants().add(StoreVariant.builder().variantId(StoreIds.newId()).build());
    }

    private static void fourOptions(final StoreProduct draft) {
        for (final String name : List.of("A", "B", "C", "D")) {
            draft.getOptions().add(ProductOption.builder().name(name).values(List.of("only")).build());
        }
    }

    private static void tooManyVariants(final StoreProduct draft) {
        for (int i = 0; i < StoreProduct.MAX_VARIANTS; i++) {
            draft.getVariants().add(StoreVariant.builder().variantId(StoreIds.newId()).build());
        }
    }

    private static void window(final StoreProduct draft, final LocalDateTime from, final LocalDateTime until) {
        draft.setAvailableFrom(from);
        draft.setAvailableUntil(until);
    }

    private static void limits(final StoreProduct draft, final int min, final int max) {
        draft.setMinPerOrder(min);
        draft.setMaxPerOrder(max);
    }

    @Test
    public void aProductOnSaleNeedsADescriptionForEveryPicture() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProduct pictured = product(orgId, "Pictured", ProductStatus.DRAFT, 900L);
        pictured.setPictures(List.of(new TripPicture("storePictures/" + orgId + "/p/1", "Front", 1920, 1920, "#000000"),
                new TripPicture("storePictures/" + orgId + "/p/2", null, 1920, 1920, "#000000"),
                new TripPicture("storePictures/" + orgId + "/p/3", " ", 1920, 1920, "#000000")));
        saved(pictured);
        final StoreProductCommands bean = shop.products();
        final String needed = Text.get("feedback.storeProducts.altNeeded", 2L);
        assertTrue(needed.contains("2 pictures"), needed);

        final String token = bean.openDraft(orgId, pictured.getProductId());
        assertTrue(bean.problems(orgId, token).isEmpty(), "a draft may wait for its descriptions");
        bean.draft(orgId, token).setStatus(ProductStatus.ACTIVE);
        assertEquals(messages(bean.problems(orgId, token)), List.of(needed));
        assertTrue(bean.tabHasProblem(orgId, token, StoreProductCommands.TAB_PICTURES));
        assertRefused(() -> bean.saveDraft(orgId, token), needed);
        assertRefused(() -> bean.setStatus(orgId, pictured.getProductId(), "ACTIVE"), needed);
        assertEquals(stored(orgId, pictured.getProductId()).getStatus(), ProductStatus.DRAFT);

        final StorePictureCommands pictures = picturesOf(shop.staff());
        assertTrue(pictures.setAlt(orgId, pictured.getProductId(), "storePictures/" + orgId + "/p/2", "Back"));
        assertTrue(pictures.setAlt(orgId, pictured.getProductId(), "storePictures/" + orgId + "/p/3", "Side"));
        assertTrue(bean.saveDraft(orgId, token), "described, it goes on sale: the picture writes reached the draft");
        assertEquals(stored(orgId, pictured.getProductId()).getStatus(), ProductStatus.ACTIVE);
    }

    // ------------------------------------------------------------------ slug and ids

    @Test
    public void theSlugIsMadeFromTheTitleAndIsUniqueWithinTheOrganization() {
        final Shop shop = newShop();
        final Shop other = newShop();
        final String orgId = shop.orgId();
        final String first = savedThroughEditor(shop, "Café Niño: Açaí & Crème!", 500L);
        assertEquals(stored(orgId, first).getSlug(), "cafe-nino-acai-creme");
        final String second = savedThroughEditor(shop, "Cafe Nino Acai Creme", 500L);
        assertEquals(stored(orgId, second).getSlug(), "cafe-nino-acai-creme-2", "a number is appended while taken");
        final String third = savedThroughEditor(shop, "cafe nino acai creme", 500L);
        assertEquals(stored(orgId, third).getSlug(), "cafe-nino-acai-creme-3");
        final String theirs = savedThroughEditor(other, "Cafe Nino Acai Creme", 500L);
        assertEquals(stored(other.orgId(), theirs).getSlug(), "cafe-nino-acai-creme",
                "another organization's products are no part of this one's addresses");

        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, "Typed slug");
        bean.draft(orgId, token).setSlug("  My Own Address!  ");
        assertTrue(bean.saveDraft(orgId, token));
        final String typedId = bean.productId(orgId, token);
        assertEquals(stored(orgId, typedId).getSlug(), "my-own-address");
        bean.draft(orgId, token).setTitle("Renamed later");
        assertTrue(bean.saveDraft(orgId, token));
        assertEquals(stored(orgId, typedId).getSlug(), "my-own-address", "a saved slug does not follow the title");
        bean.draft(orgId, token).setSlug("cafe-nino-acai-creme");
        assertTrue(bean.saveDraft(orgId, token));
        assertEquals(stored(orgId, typedId).getSlug(), "cafe-nino-acai-creme-4", "a typed slug is made unique too");

        final String symbols = savedThroughEditor(shop, "!!!", 500L);
        assertEquals(stored(orgId, symbols).getSlug(), symbols.toLowerCase(Locale.ROOT),
                "a title with no letter or digit leaves the product's id");
        final String longTitle = savedThroughEditor(shop, "word ".repeat(20).trim(), 500L);
        assertTrue(stored(orgId, longTitle).getSlug().length() <= StoreProductCommands.MAX_SLUG);
        assertEquals(StoreProductCommands.uniqueSlug(null, "PRD0000001", List.of()), "prd0000001");
    }

    @Test
    public void everyNewVariantIdIsItsOwnInTheWholeOrganization() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final String otherProduct = savedThroughEditor(shop, "Other product", 500L);
        final String taken = stored(orgId, otherProduct).getVariants().get(0).getVariantId();
        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, "Shirt");
        assertTrue(bean.addOption(orgId, token, "Size", "S\nM\nL\nXL"));
        final List<StoreVariant> typed = bean.draft(orgId, token).getVariants();
        final String kept = typed.get(0).getVariantId();
        typed.get(1).setVariantId(taken);
        typed.get(2).setVariantId("not an id");
        typed.get(3).setVariantId(kept);
        assertTrue(bean.saveDraft(orgId, token));

        final StoreProduct row = stored(orgId, bean.productId(orgId, token));
        final List<String> ids = row.getVariants().stream().map(StoreVariant::getVariantId).toList();
        assertEquals(ids.get(0), kept, "an id that is already its own is kept");
        assertFalse(ids.contains(taken), "a cart line names a variant by its id alone: another product's is replaced");
        assertEquals(new HashSet<>(ids).size(), 4, "a repeated id is replaced");
        assertTrue(ids.stream().allMatch(StoreIds::isId), "and anything that is not an id's shape");

        assertTrue(bean.removeOption(orgId, token, 0));
        assertTrue(bean.saveDraft(orgId, token));
        assertEquals(stored(orgId, row.getProductId()).getVariants().get(0).getVariantId(), kept,
                "a variant the stored row already has keeps its id through every later save");
    }

    // ------------------------------------------------------------------ the editor's commands

    @Test
    public void theVariantGridCommandsChangeTheDraftAndSayWhyWhenTheyDoNot() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, "Hoodie");
        final String firstId = bean.draft(orgId, token).getVariants().get(0).getVariantId();

        assertTrue(bean.addOption(orgId, token, "Size", "S\nM"));
        assertTrue(bean.addOption(orgId, token, "Color", "Navy, Gray"));
        assertEquals(bean.variantRows(orgId, token).stream().map(StoreProductCommands.VariantRow::getLabel).toList(),
                List.of("S / Navy", "S / Gray", "M / Navy", "M / Gray"));
        assertEquals(bean.variantRows(orgId, token).get(0).getVariantId(), firstId);
        assertRefused(() -> bean.addOption(orgId, token, "size", "X"),
                Text.get("feedback.storeProducts.optionDuplicate", "size"));

        assertTrue(bean.updateOption(orgId, token, 1, "Colour", "Navy\nGray\nRed"));
        assertEquals(bean.draft(orgId, token).getVariants().size(), 6);
        assertRefused(() -> bean.updateOption(orgId, token, 5, "Colour", "Navy"),
                Text.get("feedback.storeProducts.optionGone"));
        assertTrue(bean.renameOptionValue(orgId, token, 1, "Gray", "Heather Gray"));
        assertRefused(() -> bean.renameOptionValue(orgId, token, 1, "Gray", "Grey"),
                Text.get("feedback.storeProducts.optionValueGone"));
        assertTrue(bean.setSwatch(orgId, token, 1, "Navy", "#1F2A44"));
        assertEquals(bean.draft(orgId, token).getOptions().get(1).swatchOf("Navy"), "#1f2a44");
        assertRefused(() -> bean.setSwatch(orgId, token, 1, "Navy", "navy"),
                Text.get("feedback.storeProducts.swatchInvalid"));

        final String unsold = bean.variantRows(orgId, token).get(5).getVariantId();
        assertTrue(bean.setVariantActive(orgId, token, unsold, false));
        assertFalse(bean.draft(orgId, token).variant(unsold).isActive());
        assertTrue(bean.setVariantActive(orgId, token, unsold, true));
        assertTrue(bean.setVariantActive(orgId, token, unsold, false));
        final String variantGone = Text.get("feedback.storeProducts.variantGone");
        assertRefused(() -> bean.setVariantActive(orgId, token, "NOSUCHVAR1", false), variantGone);
        assertRefused(() -> bean.setPriceDollars(orgId, token, "NOSUCHVAR1", BigDecimal.ONE), variantGone);
        assertRefused(() -> bean.setCompareAtDollars(orgId, token, null, BigDecimal.ONE), variantGone);

        assertTrue(bean.removeOption(orgId, token, 0));
        assertEquals(bean.variantRows(orgId, token).stream().map(StoreProductCommands.VariantRow::getLabel).toList(),
                List.of("Navy", "Heather Gray", "Red"));
        assertEquals(bean.variantRows(orgId, token).get(0).getVariantId(), firstId, "the first variant's id survives");
        assertRefused(() -> bean.removeOption(orgId, token, 3), Text.get("feedback.storeProducts.optionGone"));

        final String expired = Text.get(EXPIRED);
        assertRefused(() -> bean.addOption(orgId, "no-such-token", "Size", "S"), expired);
        assertRefused(() -> bean.removeOption(orgId, "no-such-token", 0), expired);
        assertRefused(() -> bean.updateOption(orgId, "no-such-token", 0, "Size", "S"), expired);
        assertRefused(() -> bean.renameOptionValue(orgId, "no-such-token", 0, "S", "Small"), expired);
        assertRefused(() -> bean.setSwatch(orgId, "no-such-token", 0, "S", "#fff"), expired);
        assertRefused(() -> bean.setVariantActive(orgId, "no-such-token", firstId, false), expired);
        assertRefused(() -> bean.setAllPrices(orgId, "no-such-token", 100L), expired);
        assertRefused(() -> bean.setAllCompareAt(orgId, "no-such-token", 100L), expired);
        assertRefused(() -> bean.setPriceDollars(orgId, "no-such-token", firstId, BigDecimal.ONE), expired);
        assertRefused(() -> bean.setCompareAtDollars(orgId, "no-such-token", firstId, BigDecimal.ONE), expired);
        assertRefused(() -> bean.setTripIds(orgId, "no-such-token", List.of()), expired);
    }

    @Test
    public void pricesAreSetInCentsOrDollarsAndRefusedOutOfRange() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, "Scarf");
        assertTrue(bean.addOption(orgId, token, "Color", "Red\nBlue"));
        final StoreProduct draft = bean.draft(orgId, token);
        final String red = draft.getVariants().get(0).getVariantId();
        final String blue = draft.getVariants().get(1).getVariantId();
        final String outOfRange = Text.get("feedback.storeProducts.amountOutOfRange", LARGEST);

        assertTrue(bean.setAllPrices(orgId, token, 2500L));
        assertTrue(bean.setAllCompareAt(orgId, token, 3000L));
        assertEquals(draft.variant(red).getPriceCents(), 2500L);
        assertEquals(draft.variant(blue).getCompareAtCents(), Long.valueOf(3000L));
        assertTrue(bean.setAllCompareAt(orgId, token, 0L), "0 clears the was-price");
        assertNull(draft.variant(red).getCompareAtCents());
        assertRefused(() -> bean.setAllPrices(orgId, token, -1L), outOfRange);
        assertRefused(() -> bean.setAllPrices(orgId, token, MoneyForms.MAX_CENTS + 1), outOfRange);
        assertRefused(() -> bean.setAllCompareAt(orgId, token, -1L), outOfRange);
        assertEquals(draft.variant(blue).getPriceCents(), 2500L, "a refused amount changes nothing");

        assertTrue(bean.setPriceDollars(orgId, token, red, new BigDecimal("19.995")));
        assertEquals(draft.variant(red).getPriceCents(), 2000L, "half a cent rounds up");
        assertTrue(bean.setPriceDollars(orgId, token, blue, null));
        assertEquals(draft.variant(blue).getPriceCents(), 0L, "blank is $0.00");
        assertRefused(() -> bean.setPriceDollars(orgId, token, red, new BigDecimal("-0.01")), outOfRange);
        assertTrue(bean.setCompareAtDollars(orgId, token, red, new BigDecimal("24")));
        assertEquals(draft.variant(red).getCompareAtCents(), Long.valueOf(2400L));
        assertRefused(() -> bean.setCompareAtDollars(orgId, token, red, new BigDecimal("-5")), outOfRange);
        assertTrue(bean.setCompareAtDollars(orgId, token, red, null), "blank clears it");
        assertNull(draft.variant(red).getCompareAtCents());

        assertEquals(bean.priceDollars(draft.variant(red)), new BigDecimal("20.00"));
        assertEquals(bean.priceDollars(null), BigDecimal.ZERO);
        assertNull(bean.compareAtDollars(draft.variant(red)));
        assertNull(bean.compareAtDollars(null));
        draft.variant(red).setCompareAtCents(2400L);
        assertEquals(bean.compareAtDollars(draft.variant(red)), new BigDecimal("24.00"));
        assertEquals(bean.dollarsToCents(new BigDecimal("12.345")), 1235L);
        assertEquals(bean.dollarsToCents(null), 0L);

        final StoreProductCommands.VariantRow row = bean.variantRows(orgId, token).get(1);
        assertSame(row.getVariant(), draft.variant(blue), "a row wraps the draft's own variant");
        assertEquals(row.getVariantId(), blue);
        assertEquals(row.getLabel(), "Blue");
        assertNull(row.getCompareAtDollars());
        row.setPriceDollars(new BigDecimal("31.5"));
        row.setCompareAtDollars(new BigDecimal("40"));
        assertEquals(draft.variant(blue).getPriceCents(), 3150L, "what a money input writes lands in the draft");
        assertEquals(row.getPriceDollars(), new BigDecimal("31.50"));
        assertEquals(row.getCompareAtDollars(), new BigDecimal("40.00"));
        row.setCompareAtDollars(null);
        assertNull(draft.variant(blue).getCompareAtCents());
    }

    // ------------------------------------------------------------------ the list's commands

    @Test
    public void goingOnSaleIsValidatedAndStampedOnce() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final String id = savedThroughEditor(shop, "Bookmark", 300L);
        assertTrue(stored(orgId, id).isDeletable());

        assertRefused(() -> bean.setStatus(orgId, id, "ON_SALE"), Text.get("feedback.storeProducts.statusUnknown"));
        assertRefused(() -> bean.setStatus(orgId, id, ""), Text.get("feedback.storeProducts.statusUnknown"));
        final long version = stored(orgId, id).getVersion();
        assertTrue(bean.setStatus(orgId, id, "DRAFT"), "already a draft");
        assertEquals(stored(orgId, id).getVersion(), version, "and nothing written");

        final String out = TestWaits.captureStdout(() -> assertTrue(bean.setStatus(orgId, id, " ACTIVE ")));
        assertTrue(out.contains("| STORE | Product 'Bookmark': status DRAFT -> ACTIVE |"), out);
        final LocalDateTime firstActive = stored(orgId, id).getFirstActiveAt();
        assertNotNull(firstActive, "the first time on sale is stamped");
        assertFalse(stored(orgId, id).isDeletable(), "from then on it is archived, never deleted");

        assertTrue(bean.setStatus(orgId, id, "ARCHIVED"));
        assertTrue(bean.setStatus(orgId, id, "DRAFT"));
        assertEquals(stored(orgId, id).getFirstActiveAt(), firstActive);
        final String token = bean.openDraft(orgId, id);
        bean.draft(orgId, token).setStatus(ProductStatus.ACTIVE);
        assertTrue(bean.saveDraft(orgId, token));
        assertEquals(stored(orgId, id).getStatus(), ProductStatus.ACTIVE);
        assertEquals(stored(orgId, id).getFirstActiveAt(), firstActive, "stamped once, whichever door it goes through");
        assertRefused(() -> bean.delete(orgId, id), Text.get("feedback.storeProducts.notDeletable"));
        assertTrue(bean.setStatus(orgId, id, "DRAFT"));
        assertRefused(() -> bean.delete(orgId, id), Text.get("feedback.storeProducts.notDeletable"));
        assertNotNull(stored(orgId, id), "a product once offered is still there");

        final StoreProduct unsold = product(orgId, "Nothing sold", ProductStatus.DRAFT, 500L);
        unsold.getVariants().get(0).setActive(false);
        saved(unsold);
        assertRefused(() -> bean.setStatus(orgId, unsold.getProductId(), "ACTIVE"),
                Text.get("feedback.storeProducts.noActiveVariant"));
        assertEquals(stored(orgId, unsold.getProductId()).getStatus(), ProductStatus.DRAFT);
        assertNull(stored(orgId, unsold.getProductId()).getFirstActiveAt());
        assertTrue(bean.setStatus(orgId, unsold.getProductId(), "ARCHIVED"), "only going on sale is validated");

        assertEquals(bean.products(orgId, "ACTIVE").size(), 0);
        assertEquals(bean.products(orgId, "DRAFT").size(), 1);
        assertEquals(bean.products(orgId, " ARCHIVED ").size(), 1);
        assertEquals(bean.products(orgId, null).size(), 2);
        assertEquals(bean.products(orgId, "NO_SUCH_STATUS").size(), 2, "an unknown filter is no filter");
    }

    @Test
    public void aDuplicateIsADraftWithNewIdsAndNoPictures() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProduct original = product(orgId, "Pilgrim Mug", ProductStatus.ACTIVE, 1200L);
        original.setPictures(List.of(new TripPicture("storePictures/" + orgId + "/m/1", "Mug", 1920, 1920, "#222222")));
        original.getVariants().get(0).setSku("MUG-1");
        original.getVariants().get(0).setBarcode("0123456789");
        original.getVariants().get(0).setPictureIndex(0);
        original.setFeatured(true);
        original.setSlug("pilgrim-mug");
        original.setSortOrder(4);
        original.setSubtitle("Stoneware");
        saved(original);
        final StoreProductCommands bean = shop.products();

        final String out = TestWaits.captureStdout(() -> assertTrue(bean.duplicate(orgId, original.getProductId())));
        final List<StoreProduct> all = bean.products(orgId, "");
        assertEquals(all.size(), 2);
        final StoreProduct copy = all.get(1);
        assertEquals(copy.getTitle(), Text.get("feedback.storeProducts.copyTitle", "Pilgrim Mug"));
        assertEquals(copy.getTitle(), "Copy of Pilgrim Mug");
        assertEquals(copy.getStatus(), ProductStatus.DRAFT);
        assertNull(copy.getFirstActiveAt(), "the copy was never offered");
        assertTrue(copy.isDeletable());
        assertFalse(copy.isFeatured());
        assertTrue(copy.getPictures().isEmpty(), "the picture objects belong to the original");
        assertNotEquals(copy.getProductId(), original.getProductId());
        assertTrue(StoreIds.isId(copy.getProductId()));
        final StoreVariant variant = copy.getVariants().get(0);
        assertNotEquals(variant.getVariantId(), original.getVariants().get(0).getVariantId());
        assertTrue(StoreIds.isId(variant.getVariantId()));
        assertEquals(variant.getPriceCents(), 1200L);
        assertNull(variant.getSku(), "a SKU and a barcode name one item");
        assertNull(variant.getBarcode());
        assertNull(variant.getPictureIndex());
        assertEquals(copy.getSubtitle(), "Stoneware");
        assertEquals(copy.getSlug(), "copy-of-pilgrim-mug");
        assertEquals(copy.getSortOrder(), 5, "at the end of the list");
        assertEquals(copy.getCreatedBy(), shop.staff().getId());
        assertEquals(copy.getVersion(), 1L);
        assertTrue(out.contains("| STORE | Product 'Copy of Pilgrim Mug' created as a copy of product:"
                + original.getProductId()), out);
        assertEquals(stored(orgId, original.getProductId()), original, "the original is untouched");

        assertTrue(bean.duplicate(orgId, original.getProductId()));
        assertEquals(bean.products(orgId, "").get(2).getSlug(), "copy-of-pilgrim-mug-2");
        final StoreProduct longTitled = product(orgId, "t".repeat(StoreProductCommands.MAX_TITLE),
                ProductStatus.DRAFT, 100L);
        saved(longTitled);
        assertTrue(bean.duplicate(orgId, longTitled.getProductId()));
        assertTrue(bean.products(orgId, "").stream()
                .allMatch(product -> product.getTitle().length() <= StoreProductCommands.MAX_TITLE));
    }

    @Test
    public void onlyAProductNeverOfferedIsDeletedAndItsPictureObjectsGoWithIt() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final StorePictureCommands pictures = picturesOf(shop.staff());
        final String id = savedThroughEditor(shop, "Never offered", 500L);
        final StorePictureCommands.Added added = pictures.add(orgId, id, PhotoFixtures.jpeg(1400, 1400), null, "Front");
        assertTrue(added.isOk(), added.refusal());
        final List<String> keys = added.picture().getKeys();
        assertTrue(keys.stream().allMatch(key -> pictures.localGet(key).isPresent()), "the fixture: stored renditions");

        final String out = TestWaits.captureStdout(() -> assertTrue(bean.delete(orgId, id)));
        assertNull(stored(orgId, id), "the row is gone");
        assertTrue(keys.stream().noneMatch(key -> pictures.localGet(key).isPresent()),
                "and so is every stored rendition of its pictures");
        assertTrue(out.contains("| STORE | Product 'Never offered' deleted (never offered; 3 picture objects "
                + "removed) | outcome=SUCCESS | target=store:product:" + id + " | org=" + orgId), out);
        assertRefused(() -> bean.delete(orgId, id), Text.get("feedback.storeProducts.productGone"));

        final String other = savedThroughEditor(shop, "No picture bean", 500L);
        final StoreProductCommands bare = new StoreProductCommands(() -> callerOf(shop.staff()));
        assertTrue(bare.pictures(orgId, bare.openDraft(orgId, other)).isEmpty());
        assertTrue(bare.delete(orgId, other), "a bean built without the picture bean still deletes the row");

        final String kept = savedThroughEditor(shop, "Kept", 500L);
        final String notDeleted = Text.get("feedback.storeProducts.notDeleted");
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doReturn(Boolean.FALSE).when(dao).deleteStoreProduct(Mockito.any(), Mockito.any()),
                () -> bean.delete(orgId, kept)), notDeleted);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(new IllegalStateException(StoreFailures.STORE_WORDS)).when(dao)
                        .deleteStoreProduct(Mockito.any(), Mockito.any()),
                () -> bean.delete(orgId, kept)), notDeleted);
        assertNotNull(stored(orgId, kept));
    }

    @Test
    public void movingAProductRenumbersTheWholeList() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final List<String> ids = new ArrayList<>();
        for (final String title : List.of("Alpha", "Bravo", "Charlie", "Delta")) {
            // Every one at sort order 0, as rows written before the editor numbered them: title order.
            ids.add(saved(product(orgId, title, ProductStatus.DRAFT, 100L)).getProductId());
        }

        final String out = TestWaits.captureStdout(() -> assertTrue(bean.move(orgId, ids.get(0), 2)));
        assertEquals(titlesInOrder(bean, orgId), List.of("Bravo", "Charlie", "Alpha", "Delta"));
        assertEquals(bean.products(orgId, "").stream().map(StoreProduct::getSortOrder).toList(), List.of(1, 2, 3, 4),
                "products that shared a sort order are numbered 1 to n");
        assertTrue(out.contains("| STORE | Product moved to position 3 of 4 |"), out);

        assertTrue(bean.move(orgId, ids.get(3), -1));
        assertEquals(titlesInOrder(bean, orgId), List.of("Bravo", "Charlie", "Delta", "Alpha"));
        assertTrue(bean.move(orgId, ids.get(0), -99), "a move past the start stops at the start");
        assertEquals(titlesInOrder(bean, orgId), List.of("Alpha", "Bravo", "Charlie", "Delta"));
        final long version = stored(orgId, ids.get(0)).getVersion();
        assertTrue(bean.move(orgId, ids.get(0), -1), "already first: nothing to do");
        assertTrue(bean.move(orgId, ids.get(0), 0));
        assertTrue(bean.move(orgId, ids.get(3), 5), "already last");
        assertEquals(stored(orgId, ids.get(0)).getVersion(), version, "and nothing written");
        assertRefused(() -> bean.move(orgId, "NOSUCHPROD", 1), Text.get("feedback.storeProducts.productGone"));

        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveStoreProduct(Mockito.any()),
                () -> bean.move(orgId, ids.get(0), 1)), Text.get("feedback.storeProducts.notSaved"));
        assertEquals(titlesInOrder(bean, orgId), List.of("Alpha", "Bravo", "Charlie", "Delta"));
    }

    private static List<String> titlesInOrder(final StoreProductCommands bean, final String orgId) {
        return bean.products(orgId, "").stream().map(StoreProduct::getTitle).toList();
    }

    @Test
    public void aSaveThatFailsSaysItsOwnSentenceAndNothingOfTheStores() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final String id = savedThroughEditor(shop, "Fragile", 500L);
        final String notSaved = Text.get("feedback.storeProducts.notSaved");

        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveStoreProduct(Mockito.any()),
                () -> bean.setStatus(orgId, id, "ACTIVE")), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doReturn(Boolean.FALSE).when(dao).saveStoreProduct(Mockito.any()),
                () -> bean.setStatus(orgId, id, "ACTIVE")), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(new IllegalArgumentException(StoreFailures.STORE_WORDS)).when(dao)
                        .saveStoreProduct(Mockito.any()),
                () -> bean.setStatus(orgId, id, "ACTIVE")), Text.get("feedback.storeProducts.tooLarge"));
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(ConditionalCheckFailedException.builder().message(StoreFailures.STORE_WORDS)
                        .build()).when(dao).saveStoreProduct(Mockito.any()),
                () -> bean.duplicate(orgId, id)), Text.get("feedback.shared.savedBySomeoneElse"));
        final String token = bean.openDraft(orgId, id);
        bean.draft(orgId, token).setTitle("Typed before the store went down");
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveStoreProduct(Mockito.any()),
                () -> bean.saveDraft(orgId, token)), notSaved);
        assertEquals(bean.draft(orgId, token).getTitle(), "Typed before the store went down",
                "a failed save keeps the draft as it was typed");
        assertEquals(stored(orgId, id).getStatus(), ProductStatus.DRAFT);
        assertEquals(bean.products(orgId, "").size(), 1);
    }

    // ------------------------------------------------------------------ trips and menus

    @Test
    public void theTripMenuIsThisOrganizationsOwnTripsUpcomingFirst() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final Shop other = newShop();
        final Trip later = trip(shop.org(), "Autumn retreat", 90);
        final Trip sooner = trip(shop.org(), "Spring retreat", 20);
        final Trip longPast = trip(shop.org(), "Two years ago", -700);
        final Trip justPast = trip(shop.org(), "Last month", -40);
        final Trip theirs = trip(other.org(), "Somebody else's trip", 10);
        final StoreProductCommands bean = shop.products();

        final List<Choice> choices = bean.tripChoices(orgId);
        assertEquals(choices.stream().map(Choice::getLabel).toList(),
                List.of("Spring retreat", "Autumn retreat", "Last month", "Two years ago"),
                "the ones still ahead soonest first, then the past ones latest first");
        assertEquals(choices.stream().map(Choice::getId).toList(),
                List.of(sooner.getId(), later.getId(), justPast.getId(), longPast.getId()));
        final Set<String> offered = new HashSet<>(choices.stream().map(Choice::getId).toList());
        assertFalse(offered.contains(theirs.getId()), "never another organization's trip");
        assertFalse(offered.contains(FakeData.FAKE_TRIP_ID));
        assertEquals(other.products().tripChoices(other.orgId()).stream().map(Choice::getId).toList(),
                List.of(theirs.getId()));
        assertTrue(other.products().tripChoices(orgId).isEmpty(), "and nobody reads this organization's from outside");
        final List<String> asSiteAdmin = new StoreProductCommands(TestCallers::siteAdmin).tripChoices(orgId).stream()
                .map(Choice::getId).toList();
        assertEquals(new HashSet<>(asSiteAdmin), offered, "a site administrator gets this organization's too, no more");

        TestFaces.install(new HashMap<>());
        try {
            assertEquals(bean.tripChoices(orgId).size(), 4);
            trip(shop.org(), "Added mid-request", 5);
            assertEquals(bean.tripChoices(orgId).size(), 4, "one answer per request");
        } finally {
            TestFaces.clear();
        }

        final String token = titledDraft(shop, "Trip shirt");
        final StoreProduct draft = bean.draft(orgId, token);
        assertTrue(bean.setTripIds(orgId, token, List.of(sooner.getId(), later.getId(), sooner.getId())));
        assertEquals(draft.getTripIds(), List.of(sooner.getId(), later.getId()));
        assertRefused(() -> bean.setTripIds(orgId, token, List.of(sooner.getId(), theirs.getId(),
                FakeData.FAKE_TRIP_ID)), Text.get("feedback.storeProducts.tripNotOurs"));
        assertEquals(draft.getTripIds(), List.of(sooner.getId()), "only this organization's are kept, and it says so");
        assertTrue(bean.setTripIds(orgId, token, null), "none makes it an ordinary product");
        assertTrue(draft.getTripIds().isEmpty());
    }

    @Test
    public void aDeletedTripsIdIsIgnoredSaidPlainlyAndTakenOffAtTheNextSave() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final Trip going = trip(shop.org(), "Cancelled retreat", 30);
        final Trip staying = trip(shop.org(), "Autumn retreat", 90);
        final String gear = tripProduct(shop, "Retreat mug", ProductVisibility.EVERYONE, ProductStatus.ACTIVE,
                going.getId(), staying.getId());
        final String onSale = tripProduct(shop, "Retreat shirt", ProductVisibility.TRAVELERS, ProductStatus.ACTIVE,
                going.getId());
        final String drafted = tripProduct(shop, "Retreat cap", ProductVisibility.TRAVELERS, ProductStatus.DRAFT,
                going.getId());
        final String rescued = tripProduct(shop, "Retreat tote", ProductVisibility.TRAVELERS, ProductStatus.DRAFT,
                going.getId());

        assertTrue(DAO.getInstance().deleteTrip(going), "the fixture: the trip is deleted, the products untouched");
        assertEquals(stored(orgId, gear).getTripIds(), List.of(going.getId(), staying.getId()));
        assertEquals(bean.tripChoices(orgId).stream().map(Choice::getId).toList(), List.of(staying.getId()),
                "the menu offers no trip that is gone");

        // Gear for two trips, one gone: nothing to say, and the save takes the lost id off.
        final String gearToken = bean.openDraft(orgId, gear);
        assertTrue(bean.problems(orgId, gearToken).isEmpty());
        final String saved = TestWaits.captureStdout(() -> assertTrue(bean.saveDraft(orgId, gearToken)));
        assertEquals(stored(orgId, gear).getTripIds(), List.of(staying.getId()));
        assertTrue(saved.contains("| STORE | Product 'Retreat mug' saved; 1 trip(s) no longer this organization's "
                + "taken off |"), saved);

        // For travelers only, and its only trip is gone: nobody can see it, and it says why.
        final String gone = Text.get("feedback.storeProducts.travelersTripGone");
        assertTrue(gone.contains("no longer exists"), gone);
        assertRefused(() -> bean.setStatus(orgId, drafted, "ACTIVE"), gone);
        for (final Locale locale : List.of(Locale.forLanguageTag("es"),
                Locale.forLanguageTag("hr"))) {
            final String translated = Text.forLocale(locale, "feedback.storeProducts.travelersTripGone");
            assertNotEquals(translated, gone);
            assertFalse(translated.contains("???"), translated);
            assertSaid(StoreStaffFixtures.growlsIn(orgId, locale,
                    () -> assertFalse(bean.setStatus(orgId, drafted, "ACTIVE"))), translated);
        }
        assertEquals(stored(orgId, drafted).getStatus(), ProductStatus.DRAFT);
        assertEquals(stored(orgId, drafted).getTripIds(), List.of(going.getId()), "a refusal writes nothing");

        final String token = bean.openDraft(orgId, drafted);
        assertEquals(messages(bean.problems(orgId, token)), List.of(gone), "the editor shows it");
        assertTrue(bean.tabHasProblem(orgId, token, StoreProductCommands.TAB_TRIPS));
        assertRefused(() -> bean.saveDraft(orgId, token), gone);
        assertTrue(bean.setTripIds(orgId, token, List.of(going.getId(), staying.getId())),
                "choosing another trip drops the lost one without a word");
        assertEquals(bean.draft(orgId, token).getTripIds(), List.of(staying.getId()));
        assertTrue(bean.problems(orgId, token).isEmpty());
        bean.draft(orgId, token).setStatus(ProductStatus.ACTIVE);
        assertTrue(bean.saveDraft(orgId, token));
        assertEquals(stored(orgId, drafted).getTripIds(), List.of(staying.getId()));

        // Or staff change who may see it: the lost id goes with that save, and it is an ordinary product.
        final String rescueToken = bean.openDraft(orgId, rescued);
        bean.draft(orgId, rescueToken).setVisibility(ProductVisibility.EVERYONE);
        assertTrue(bean.problems(orgId, rescueToken).isEmpty());
        assertTrue(bean.saveDraft(orgId, rescueToken));
        assertTrue(stored(orgId, rescued).getTripIds().isEmpty());
        assertTrue(bean.setStatus(orgId, rescued, "ACTIVE"));

        // A status change that is not a sale is not held up, and takes the lost id off as well.
        final String archived = TestWaits.captureStdout(() -> assertTrue(bean.setStatus(orgId, onSale, "ARCHIVED")));
        assertTrue(stored(orgId, onSale).getTripIds().isEmpty());
        assertTrue(archived.contains("status ACTIVE -> ARCHIVED; 1 trip(s) no longer this organization's taken off |"),
                archived);
        assertRefused(() -> bean.setStatus(orgId, onSale, "ACTIVE"),
                Text.get("feedback.storeProducts.travelersNeedTrip"));
    }

    @Test
    public void aTripMovedToAnotherOrganizationIsLostTheSameWayAndStillRefusedWhenSomebodyAddsIt()
            throws IOException {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final Trip moving = trip(shop.org(), "Handed over", 30);
        final Trip staying = trip(shop.org(), "Autumn retreat", 90);
        final String gear = tripProduct(shop, "Retreat mug", ProductVisibility.EVERYONE, ProductStatus.ACTIVE,
                moving.getId(), staying.getId());
        final String drafted = tripProduct(shop, "Retreat cap", ProductVisibility.TRAVELERS, ProductStatus.DRAFT,
                moving.getId());
        final String onSale = tripProduct(shop, "Retreat shirt", ProductVisibility.TRAVELERS, ProductStatus.ACTIVE,
                moving.getId());

        moving.setOrgId(StoreStaffFixtures.orgWithStore("Receiver").getId().getValue());
        assertTrue(DAO.getInstance().saveTrip(moving), "the fixture: the trip is another organization's now");

        // Nobody typed the id the stored row still names: it is not "only this organization's own trips".
        final String gone = Text.get("feedback.storeProducts.travelersTripGone");
        final String notOurs = Text.get("feedback.storeProducts.tripNotOurs");
        assertEquals(growls(() -> assertFalse(bean.setStatus(orgId, drafted, "ACTIVE"))).size(), 1);
        assertRefused(() -> bean.setStatus(orgId, drafted, "ACTIVE"), gone);
        final String token = bean.openDraft(orgId, drafted);
        assertEquals(messages(bean.problems(orgId, token)), List.of(gone));
        assertTrue(bean.setTripIds(orgId, token, List.of(moving.getId(), staying.getId())),
                "the editor's own list posted back with another trip chosen: the lost one goes without a word");
        assertEquals(bean.draft(orgId, token).getTripIds(), List.of(staying.getId()));
        assertTrue(bean.saveDraft(orgId, token));
        assertEquals(stored(orgId, drafted).getTripIds(), List.of(staying.getId()));

        final String gearToken = bean.openDraft(orgId, gear);
        assertTrue(bean.problems(orgId, gearToken).isEmpty());
        final String saved = TestWaits.captureStdout(() -> assertTrue(bean.saveDraft(orgId, gearToken)));
        assertEquals(stored(orgId, gear).getTripIds(), List.of(staying.getId()));
        assertTrue(saved.contains("saved; 1 trip(s) no longer this organization's taken off |"), saved);

        // Once the row no longer names it, the same id is somebody adding another organization's trip.
        assertRefused(() -> bean.setTripIds(orgId, gearToken, List.of(staying.getId(), moving.getId())), notOurs);
        assertEquals(bean.draft(orgId, gearToken).getTripIds(), List.of(staying.getId()));
        bean.draft(orgId, gearToken).setTripIds(new ArrayList<>(List.of(staying.getId(), moving.getId())));
        assertEquals(messages(bean.problems(orgId, gearToken)), List.of(notOurs));
        assertRefused(() -> bean.saveDraft(orgId, gearToken), notOurs);
        assertEquals(stored(orgId, gear).getTripIds(), List.of(staying.getId()), "a refusal writes nothing");

        final String archived = TestWaits.captureStdout(() -> assertTrue(bean.setStatus(orgId, onSale, "ARCHIVED")));
        assertTrue(stored(orgId, onSale).getTripIds().isEmpty());
        assertTrue(archived.contains("status ACTIVE -> ARCHIVED; 1 trip(s) no longer this organization's taken off |"),
                archived);
    }

    /** A stored product tied to trips, written straight to the row as it was before one of them went. */
    private static String tripProduct(final Shop shop, final String title, final ProductVisibility visibility,
            final ProductStatus status, final String... tripIds) {
        final StoreProduct row = product(shop.orgId(), title, status, 1500L);
        row.setVisibility(visibility);
        row.setTripIds(new ArrayList<>(List.of(tripIds)));
        return saved(row).getProductId();
    }

    @Test
    public void theMenusAreTheEnumsNamesAndTheStoresCategories() {
        final Shop shop = newShop();
        final StoreSettings settings = StoreStaffFixtures.storedSettings(shop.orgId());
        settings.setCategories(List.of("Zebra", "Apparel", "Books"));
        StoreStaffFixtures.save(settings);
        final StoreProductCommands bean = shop.products();
        assertEquals(bean.categoryChoices(shop.orgId()), List.of("Zebra", "Apparel", "Books"), "settings order");

        final StoreProductCommands menus = new StoreProductCommands();
        assertEquals(menus.statuses(), List.of("DRAFT", "ACTIVE", "ARCHIVED"));
        assertEquals(menus.kinds(), List.of("PHYSICAL", "SERVICE"), "DIGITAL is reserved");
        assertEquals(menus.visibilities(), List.of("EVERYONE", "SIGNED_IN", "TRAVELERS"));
        assertEquals(menus.taxCategories(), List.of("GENERAL", "CLOTHING", "BOOK", "FOOD", "DIGITAL",
                "SERVICE_ADMISSION", "NON_TAXABLE"));
        for (final String name : menus.taxCategories()) {
            assertFalse(menus.taxCategoryLabel(name).isBlank() || menus.taxCategoryLabel(name).contains("???"), name);
        }
        for (final String name : menus.visibilities()) {
            assertFalse(menus.visibilityLabel(name).isBlank() || menus.visibilityLabel(name).contains("???"), name);
        }
        for (final String name : menus.statuses()) {
            assertFalse(menus.statusLabel(name).isBlank() || menus.statusLabel(name).contains("???"), name);
        }
        for (final String name : menus.kinds()) {
            assertFalse(menus.kindLabel(name).isBlank() || menus.kindLabel(name).contains("???"), name);
        }
        assertEquals(menus.taxCategoryLabel("NO_SUCH"), "");
        assertEquals(menus.visibilityLabel(null), "");
        assertEquals(menus.statusLabel(" "), "");
        assertEquals(menus.kindLabel("NO_SUCH"), "");
    }

    // ------------------------------------------------------------------ the audit trail

    @Test
    public void aSaveIsAuditedNamingEveryPriceAndStatusChange() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreProductCommands bean = shop.products();
        final String token = titledDraft(shop, "Tee");
        assertTrue(bean.addOption(orgId, token, "Size", "S\nM\nL"));
        assertTrue(bean.setAllPrices(orgId, token, 1000L));
        assertTrue(bean.saveDraft(orgId, token));
        final String id = bean.productId(orgId, token);
        final String tail = " | outcome=SUCCESS | target=store:product:" + id + " | org=" + orgId;

        final StoreProduct draft = bean.draft(orgId, token);
        draft.getVariants().get(1).setPriceCents(1200L);
        draft.getVariants().get(2).setCompareAtCents(1500L);
        draft.setStatus(ProductStatus.ACTIVE);
        final String priced = TestWaits.captureStdout(() -> assertTrue(bean.saveDraft(orgId, token)));
        assertTrue(priced.contains("| STORE | Product 'Tee' saved: status DRAFT -> ACTIVE; [M] price $10.00 -> $12.00; "
                + "[L] compare-at none -> $15.00" + tail), priced);

        assertTrue(bean.updateOption(orgId, token, 0, "Size", "M\nL\nXL"));
        bean.draft(orgId, token).getVariants().get(1).setCompareAtCents(null);
        final String regrid = TestWaits.captureStdout(() -> assertTrue(bean.saveDraft(orgId, token)));
        assertTrue(regrid.contains("| STORE | Product 'Tee' saved: [L] compare-at $15.00 -> none; "
                + "variant [XL] added at $10.00; 1 variant(s) removed" + tail), regrid);

        bean.draft(orgId, token).setSubtitle("Cotton");
        final String plain = TestWaits.captureStdout(() -> assertTrue(bean.saveDraft(orgId, token)));
        assertTrue(plain.contains("| STORE | Product 'Tee' saved" + tail), plain);

        final String manyToken = titledDraft(shop, "Many");
        assertTrue(bean.addOption(orgId, manyToken, "Number", numbered(25)));
        assertTrue(bean.saveDraft(orgId, manyToken));
        assertTrue(bean.setAllPrices(orgId, manyToken, 700L));
        final String many = TestWaits.captureStdout(() -> assertTrue(bean.saveDraft(orgId, manyToken)));
        assertTrue(many.contains("[v20] price $0.00 -> $7.00; and 5 more price change(s) |"), many);
        assertFalse(many.contains("[v21] price"), "an audit line spells out twenty changes and counts the rest");
    }

    private static String numbered(final int count) {
        final List<String> values = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            values.add("v" + i);
        }
        return String.join("\n", values);
    }
}
