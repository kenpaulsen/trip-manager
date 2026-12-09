package org.paulsens.trip.model.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.site.SiteContext;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * The store's models ({@code docs/store.md}, "Models"): each is a row or a part of one, written and read by the
 * app's own mapper, so what matters is what a row reads back as. A builder that names nothing builds the no-arg
 * object, a full object survives the mapper, an empty or newer row reads without failing, and the helpers the
 * pages and the quote lean on answer what the doc says.
 */
public class StoreModelsTest {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 9, 2, 12, 0, 0);
    private static final Person.Id ADA = Person.Id.from("3f0d9c1e-5b7a-4c2d-8e6f-1a2b3c4d5e6f");
    private static final Path SERIALIZED = Path.of("src", "test", "resources", "serialized");

    /** The app's own mapper: a model is stored exactly as this writes it. */
    private final ObjectMapper mapper = DAO.createObjectMapper();

    /** One model: what its builder builds from nothing, its no-arg object, and one with every field set. */
    private record Model(Class<?> type, Supplier<Object> built, Supplier<Object> blank, Supplier<Object> full) {
        @Override
        public String toString() {
            return type.getSimpleName();
        }
    }

    private static Model model(final Class<?> type, final Supplier<Object> built, final Supplier<Object> blank,
            final Supplier<Object> full) {
        return new Model(type, built, blank, full);
    }

    private static final List<Model> MODELS = List.of(
            model(StoreSettings.class, () -> StoreSettings.builder().build(), StoreSettings::new,
                    StoreModelsTest::settings),
            model(StoreAccounts.class, () -> StoreAccounts.builder().build(), StoreAccounts::new,
                    () -> new StoreAccounts("Clearing", "Shop Sales", "Tax Owed", "Refunds Given")),
            model(PickupLocation.class, () -> PickupLocation.builder().build(), PickupLocation::new,
                    StoreModelsTest::location),
            // No builder: a level and a refund are their constructor.
            model(TaxLevel.class, () -> new TaxLevel(null, 0), TaxLevel::new, () -> new TaxLevel("State", 62_500)),
            model(StoreProduct.class, () -> StoreProduct.builder().build(), StoreProduct::new,
                    StoreModelsTest::product),
            model(ProductOption.class, () -> ProductOption.builder().build(), ProductOption::new,
                    StoreModelsTest::colors),
            model(StoreVariant.class, () -> StoreVariant.builder().build(), StoreVariant::new,
                    StoreModelsTest::variant),
            model(OrderLine.class, () -> OrderLine.builder().build(), OrderLine::new, StoreModelsTest::line),
            model(OrderRefund.class, () -> new OrderRefund(null, 0L, 0L), OrderRefund::new,
                    () -> new OrderRefund(AT.plusDays(3), 2500L, 191L)),
            model(PickupSnapshot.class, () -> PickupSnapshot.builder().build(), PickupSnapshot::new,
                    () -> PickupSnapshot.of(location())),
            model(OrderAcceptance.class, () -> OrderAcceptance.builder().build(), OrderAcceptance::new,
                    StoreModelsTest::acceptance),
            model(PendingOrder.class, () -> PendingOrder.builder().build(), PendingOrder::new,
                    StoreModelsTest::pending),
            model(StoreOrder.class, () -> StoreOrder.builder().build(), StoreOrder::new, StoreModelsTest::order));

    @DataProvider
    public Object[][] models() {
        return MODELS.stream().map(model -> new Object[] {model}).toArray(Object[][]::new);
    }

    // ------------------------------------------------------------------ every model

    /** The guard against a builder that zeroes a default: nothing named is the no-arg object. */
    @Test(dataProvider = "models")
    public void aBuilderThatNamesNothingBuildsTheNoArgObject(final Model model) {
        assertEquals(model.built().get(), model.blank().get(), model + ": builder().build() equals new");
        assertEquals(model.built().get().hashCode(), model.blank().get().hashCode());
    }

    @Test(dataProvider = "models")
    public void aFullObjectSurvivesTheAppsMapper(final Model model) throws IOException {
        final Object full = model.full().get();
        assertFalse(full.equals(model.blank().get()), model + ": the full object differs from the blank one");

        final String json = mapper.writeValueAsString(full);
        final Object read = mapper.readValue(json, model.type());

        assertEquals(read, full, model + " reads back as it was written: " + json);
        assertEquals(mapper.writeValueAsString(read), json, "and writes the same row again");
    }

    /** A rolling deploy shares rows with a newer build: a property this build does not know is passed over. */
    @Test(dataProvider = "models")
    public void aPropertyANewerBuildWroteIsIgnored(final Model model) throws IOException {
        final Object full = model.full().get();
        final ObjectNode row = (ObjectNode) mapper.valueToTree(full);
        row.put("someFutureField", "kept by a newer build");
        row.putObject("someFutureObject").put("deep", 1);

        assertEquals(mapper.readValue(mapper.writeValueAsString(row), model.type()), full, model.toString());
    }

    /** A row from before a field existed, down to none at all, reads as the defaults. */
    @Test(dataProvider = "models")
    public void anEmptyRowReadsAsTheNoArgObject(final Model model) throws IOException {
        assertEquals(mapper.readValue("{}", model.type()), model.blank().get(), model.toString());
    }

    @Test(dataProvider = "models")
    public void aBlankObjectSurvivesTheMapperToo(final Model model) throws IOException {
        final Object blank = model.blank().get();
        assertEquals(mapper.readValue(mapper.writeValueAsString(blank), model.type()), blank, model.toString());
    }

    /** Every model here is listed above and has its golden stream, so a new one cannot skip either. */
    @Test
    public void everySerializableStoreModelIsCoveredHereAndHasAGoldenStream() throws IOException {
        final Path sources = Path.of("src", "main", "java", "org", "paulsens", "trip", "model", "store");
        final List<String> expected = new ArrayList<>();
        try (Stream<Path> files = Files.list(sources)) {
            for (final Path file : files.sorted().toList()) {
                final String name = file.getFileName().toString().replace(".java", "");
                final Class<?> type = classOf(name);
                if (!type.isEnum()) {
                    expected.add(name);
                    assertTrue(Serializable.class.isAssignableFrom(type), name + " must be Serializable");
                    assertTrue(Modifier.isFinal(type.getModifiers()), name + " is a final value class");
                    assertTrue(Files.isRegularFile(SERIALIZED.resolve(name + ".ser")),
                            name + " needs a golden stream (SerializationCompatibilityTest)");
                }
            }
        }
        assertEquals(MODELS.stream().map(Model::toString).sorted().toList(), expected,
                "every model of model/store is in MODELS above");
    }

    private static Class<?> classOf(final String simpleName) {
        try {
            return Class.forName(StoreSettings.class.getPackageName() + "." + simpleName);
        } catch (final ClassNotFoundException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** A derived getter is not a stored field: writing one would freeze a rule into every row. */
    @Test
    public void noDerivedAnswerIsWrittenIntoARow() {
        final Map<Object, List<String>> derived = new HashMap<>();
        derived.put(settings(), List.of("openPickups"));
        derived.put(product(), List.of("activeVariants", "fromCents", "tripGear", "cover", "deletable"));
        derived.put(variant(), List.of("onSale", "optionLabel"));
        derived.put(line(), List.of("lineCents", "optionLabel"));
        derived.put(pending(), List.of("itemCount"));
        derived.put(order(), List.of("itemCount", "netCents", "pickedUp"));
        for (final Map.Entry<Object, List<String>> one : derived.entrySet()) {
            final JsonNode row = mapper.valueToTree(one.getKey());
            for (final String name : one.getValue()) {
                assertFalse(row.has(name), one.getKey().getClass().getSimpleName() + " stores " + name);
            }
        }
    }

    // ------------------------------------------------------------------ settings

    @Test
    public void blankSettingsAreAClosedStoreWithEveryDefault() {
        final StoreSettings blank = StoreSettings.blank("org-1");

        assertEquals(blank.getOrgId(), "org-1");
        assertFalse(blank.isEnabled(), "closed until its admin opens it");
        assertFalse(blank.isCollectsTax());
        assertEquals(blank.getTaxMode(), TaxMode.NONE);
        assertEquals(blank.getInventoryMode(), InventoryMode.NONE);
        assertEquals(blank.getFulfillmentMode(), FulfillmentMode.PICKUP);
        assertEquals(blank.getAccounts(), new StoreAccounts());
        assertEquals(blank.getCategories(), List.of());
        assertEquals(blank.getPickupLocations(), List.of());
        assertEquals(blank.getNotifyEmails(), List.of());
        assertNull(blank.getProcessorConfigId(), "none of its own: the organization's payment default");
        assertEquals(blank.getVersion(), 0L, "version 0 only creates");
        assertEquals(blank.zone(), ZoneId.of("America/New_York"));
        blank.getCategories().add("Apparel");
        assertEquals(blank.getCategories(), List.of("Apparel"), "the lists are the row's own and can be edited");
        assertEquals(StoreSettings.blank(null), new StoreSettings());
    }

    @Test
    public void theSettingsKeepTheirOwnCopiesAndTrimTheirText() {
        final List<String> categories = new ArrayList<>(List.of("Apparel"));
        final StoreSettings settings = StoreSettings.builder().name("  CFPW Store ").introHtml(" ").timeZone(" ")
                .processorConfigId("  ").categories(categories).build();

        categories.add("Books");

        assertEquals(settings.getCategories(), List.of("Apparel"), "a caller's list is copied, never shared");
        assertEquals(settings.getName(), "CFPW Store");
        assertNull(settings.getIntroHtml(), "blank is none");
        assertNull(settings.getTimeZone());
        assertNull(settings.getProcessorConfigId(), "a blank override is no override");
    }

    @Test
    public void theStoresZoneFallsBackToTheDefaultForNoneAndForAnUnknownId() {
        assertEquals(StoreSettings.builder().timeZone("America/Chicago").build().zone(), ZoneId.of("America/Chicago"));
        assertEquals(new StoreSettings().zone(), ZoneId.of(StoreSettings.DEFAULT_TIME_ZONE));
        assertEquals(StoreSettings.builder().timeZone("Mars/Olympus_Mons").build().zone(),
                ZoneId.of(StoreSettings.DEFAULT_TIME_ZONE), "a stored id this JVM does not know never throws");
    }

    @Test
    public void theTaxModeInForceIsNoneUntilTheStoreCollectsTax() {
        final StoreSettings settings = StoreSettings.builder().taxMode(TaxMode.MANUAL).build();
        assertEquals(settings.taxModeInForce(), TaxMode.NONE, "a mode alone collects nothing");
        settings.setCollectsTax(true);
        assertEquals(settings.taxModeInForce(), TaxMode.MANUAL);
        settings.setTaxMode(null);
        assertEquals(settings.taxModeInForce(), TaxMode.NONE, "a row with no mode collects nothing either");
        assertEquals(StoreSettings.builder().collectsTax(true).build().taxModeInForce(), TaxMode.NONE);
    }

    @Test
    public void aPickupLocationIsFoundByIdRetiredOrNotAndOnlyOpenOnesAreOffered() {
        final PickupLocation desk = PickupLocation.builder().id("PK1").name("Desk").build();
        final PickupLocation old = PickupLocation.builder().id("PK2").name("Old hall").retired(true).build();
        final StoreSettings settings = StoreSettings.builder().pickupLocations(List.of(desk, old)).build();

        assertSame(settings.pickup("PK1"), desk);
        assertSame(settings.pickup("PK2"), old, "retired: still found, an order may name it");
        assertNull(settings.pickup("PK3"));
        assertNull(settings.pickup(null));
        assertEquals(settings.getOpenPickups(), List.of(desk));
        settings.setPickupLocations(null);
        assertNull(settings.pickup("PK1"));
        assertEquals(settings.getOpenPickups(), List.of());
    }

    /**
     * The seller's identity is set by setters, outside the creator and the builder (the Payment.checkout
     * pattern): trimmed, blank is none, absent from the row when none, and it survives the mapper.
     */
    @Test
    public void theSellersIdentityIsSetterPopulatedTrimmedAndAbsentWhenNone() throws IOException {
        final StoreSettings settings = StoreSettings.blank("org-1");
        final List<String> fields = List.of("sellerAddress", "sellerEmail", "sellerPhone");
        final JsonNode none = mapper.valueToTree(settings);
        for (final String field : fields) {
            assertFalse(none.has(field), field + " is absent from a row that has none");
        }

        settings.setSellerAddress("  100 Example Street\nSpringfield, TX 75000 ");
        settings.setSellerEmail(" store@example.com ");
        settings.setSellerPhone(" 555-0100 ");

        assertEquals(settings.getSellerAddress(), "100 Example Street\nSpringfield, TX 75000", "lines are kept");
        assertEquals(settings.getSellerEmail(), "store@example.com");
        assertEquals(settings.getSellerPhone(), "555-0100");
        final StoreSettings read = mapper.readValue(mapper.writeValueAsString(settings), StoreSettings.class);
        assertEquals(read, settings);
        assertEquals(read.getSellerAddress(), settings.getSellerAddress(), "a setter-populated field is read back");

        settings.setSellerAddress(" ");
        settings.setSellerEmail("");
        settings.setSellerPhone(null);
        assertEquals(settings, StoreSettings.blank("org-1"), "blank is none again");
    }

    @Test
    public void theAccountNamesDefaultToTheQuickBooksNamesAndABlankOneReadsAsItsDefault() {
        final StoreAccounts defaults = new StoreAccounts();
        assertEquals(List.of(defaults.getClearing(), defaults.getSales(), defaults.getSalesTaxPayable(),
                defaults.getRefunds()), List.of("Payment Processor Clearing", "Merchandise Sales",
                "Sales Tax Payable", "Sales Refunds"));
        final StoreAccounts own = StoreAccounts.builder().sales("  Shop Sales ").refunds(" ").build();
        assertEquals(own.getSales(), "Shop Sales");
        assertEquals(own.getRefunds(), StoreAccounts.DEFAULT_REFUNDS, "a blank name is the default, never blank");
        assertEquals(own.getClearing(), StoreAccounts.DEFAULT_CLEARING);
        assertEquals(own.getSalesTaxPayable(), StoreAccounts.DEFAULT_SALES_TAX_PAYABLE);
    }

    // ------------------------------------------------------------------ pickup locations and tax

    @Test
    public void aLocationTaxesACategoryByItsOwnAnswerElseTheCategorysDefault() {
        final Map<TaxCategory, Boolean> overrides = new HashMap<>();
        overrides.put(TaxCategory.FOOD, Boolean.FALSE);
        overrides.put(TaxCategory.NON_TAXABLE, Boolean.TRUE);
        overrides.put(TaxCategory.BOOK, null);
        overrides.put(null, Boolean.TRUE);
        final PickupLocation location = PickupLocation.builder().taxableOverrides(overrides).build();

        assertEquals(location.getTaxableOverrides(),
                Map.of(TaxCategory.FOOD, Boolean.FALSE, TaxCategory.NON_TAXABLE, Boolean.TRUE),
                "only real answers are kept: a null category or a null answer is no override");
        assertFalse(location.taxes(TaxCategory.FOOD), "this location's own answer");
        assertTrue(location.taxes(TaxCategory.BOOK), "no answer here: the category's default");
        assertTrue(location.taxes(TaxCategory.CLOTHING));
        assertTrue(location.taxes(null), "no category reads as general merchandise");
        assertTrue(location.taxes(TaxCategory.NON_TAXABLE),
                "the location's map says what it holds; that NON_TAXABLE stays untaxed is ManualTax's rule");
        assertFalse(new PickupLocation().taxes(TaxCategory.NON_TAXABLE));
        location.setTaxableOverrides(null);
        assertTrue(location.taxes(TaxCategory.FOOD), "with no map at all, every default");
        for (final TaxCategory category : TaxCategory.values()) {
            assertEquals(category.taxableByDefault(), category != TaxCategory.NON_TAXABLE, category.name());
        }
    }

    @Test
    public void aRateIsPartsPerMillionAndNeverNegative() {
        assertEquals(PickupLocation.builder().ratePpm(-1).build().getRatePpm(), 0);
        assertEquals(PickupLocation.builder().ratePpm(83_750).build().getRatePpm(), 83_750, "8.375% exactly");
        assertEquals(new TaxLevel("  State ", -5), new TaxLevel("State", 0));
        assertNull(new TaxLevel(" ", 1).getLabel());
        assertEquals(PickupSnapshot.builder().ratePpm(-9).build().getRatePpm(), 0);
        final PickupLocation trimmed = PickupLocation.builder().id(" PK1 ").name(" Desk ").address(" ")
                .instructions(" Sundays ").jurisdictionLabel(" ").build();
        assertEquals(List.of(trimmed.getId(), trimmed.getName(), trimmed.getInstructions()),
                List.of("PK1", "Desk", "Sundays"));
        assertNull(trimmed.getAddress());
        assertNull(trimmed.getJurisdictionLabel());
    }

    @Test
    public void aSnapshotCopiesTheLocationAsItStandsAndIsNotChangedWithIt() {
        final PickupLocation location = location();

        final PickupSnapshot snapshot = PickupSnapshot.of(location);

        assertEquals(snapshot, new PickupSnapshot(location.getId(), location.getName(), location.getAddress(),
                location.getInstructions(), location.getJurisdictionLabel(), location.getRatePpm(),
                location.getLevels()));
        location.setRatePpm(90_000);
        location.getLevels().clear();
        location.setName("Renamed");
        assertEquals(snapshot.getRatePpm(), 82_500, "the order keeps the rate it was taxed at");
        assertEquals(snapshot.getLevels().size(), 2, "and its own copy of the levels");
        assertEquals(snapshot.getName(), "Welcome Desk");
        assertNull(PickupSnapshot.of(null));
    }

    // ------------------------------------------------------------------ products and variants

    @Test
    public void aProductNormalizesItsLimitsAndDefaults() {
        final StoreProduct product = StoreProduct.builder().productId(" P1 ").title(" Hoodie ").minPerOrder(0)
                .maxPerOrder(-3).slug(" ").build();

        assertEquals(product.getMinPerOrder(), 1, "at least one");
        assertEquals(product.getMaxPerOrder(), 0, "0 is no limit; never negative");
        assertEquals(product.getProductId(), "P1");
        assertEquals(product.getTitle(), "Hoodie");
        assertNull(product.getSlug());
        assertEquals(product.getStatus(), ProductStatus.DRAFT);
        assertEquals(product.getKind(), ProductKind.PHYSICAL);
        assertEquals(product.getTaxCategory(), TaxCategory.GENERAL);
        assertEquals(product.getVisibility(), ProductVisibility.EVERYONE);
        assertEquals(StoreProduct.builder().minPerOrder(3).maxPerOrder(10).build().getMinPerOrder(), 3);
        assertEquals(List.of(StoreProduct.MAX_PICTURES, StoreProduct.MAX_OPTIONS, StoreProduct.MAX_VARIANTS),
                List.of(8, 3, 200));
    }

    @Test
    public void aProductAnswersItsVariantsItsLowestPriceItsCoverAndWhetherItIsTripGear() {
        final StoreVariant small = StoreVariant.builder().variantId("V1").priceCents(2000L).build();
        final StoreVariant unsold = StoreVariant.builder().variantId("V2").priceCents(500L).active(false).build();
        final StoreVariant large = StoreVariant.builder().variantId("V3").priceCents(1800L).build();
        final TripPicture cover = new TripPicture("storePictures/org-1/P1/1", "Front", 1920, 1920, "#1f2a44");
        final StoreProduct product = StoreProduct.builder().variants(List.of(small, unsold, large))
                .pictures(List.of(cover, new TripPicture("storePictures/org-1/P1/2", "Back", 1920, 1920, "#ffffff")))
                .tripIds(List.of("trip-1")).build();

        assertSame(product.variant("V2"), unsold, "found by id, sold or not");
        assertNull(product.variant("V9"));
        assertNull(product.variant(null));
        assertEquals(product.getActiveVariants(), List.of(small, large), "in stored order");
        assertEquals(product.getFromCents(), 1800L, "the lowest price on sale, not the unsold variant's");
        assertSame(product.getCover(), cover, "the first picture");
        assertTrue(product.isTripGear());

        final StoreProduct bare = new StoreProduct();
        assertEquals(bare.getFromCents(), 0L);
        assertEquals(bare.getActiveVariants(), List.of());
        assertNull(bare.getCover(), "no picture is a designed state");
        assertFalse(bare.isTripGear());
        bare.setVariants(null);
        bare.setPictures(null);
        bare.setTripIds(null);
        assertNull(bare.variant("V1"));
        assertEquals(bare.getActiveVariants(), List.of());
        assertNull(bare.getCover());
        assertFalse(bare.isTripGear());
    }

    @Test
    public void onlyADraftThatWasNeverOfferedMayBeDeleted() {
        assertTrue(new StoreProduct().isDeletable());
        assertFalse(StoreProduct.builder().firstActiveAt(AT).build().isDeletable(),
                "a draft that was once on sale may be on an order: archived, never deleted");
        assertFalse(StoreProduct.builder().status(ProductStatus.ACTIVE).build().isDeletable());
        assertFalse(StoreProduct.builder().status(ProductStatus.ARCHIVED).build().isDeletable());
    }

    @Test
    public void aVariantIsSoldUnlessSaidOtherwise() throws IOException {
        assertTrue(StoreVariant.builder().build().isActive(), "a builder that never mentions it");
        assertTrue(new StoreVariant().isActive());
        assertTrue(mapper.readValue("{\"variantId\":\"V1\",\"priceCents\":100}", StoreVariant.class).isActive(),
                "a row from before the flag");
        assertFalse(mapper.readValue("{\"variantId\":\"V1\",\"active\":false}", StoreVariant.class).isActive());
        assertFalse(StoreVariant.builder().active(false).build().isActive());
        assertTrue(mapper.valueToTree(StoreVariant.builder().active(false).build()).has("active"),
                "false is written: absent would read as sold");
    }

    @Test
    public void aVariantIsOnSaleOnlyWithAWasPriceAboveItsPrice() {
        assertTrue(StoreVariant.builder().priceCents(4200L).compareAtCents(4800L).build().isOnSale());
        assertFalse(StoreVariant.builder().priceCents(4200L).compareAtCents(4200L).build().isOnSale());
        assertFalse(StoreVariant.builder().priceCents(4200L).compareAtCents(100L).build().isOnSale());
        assertFalse(StoreVariant.builder().priceCents(4200L).build().isOnSale(), "no was-price, no sale");
        assertEquals(StoreVariant.builder().priceCents(-1L).build().getPriceCents(), 0L, "a price is never negative");
        assertEquals(StoreVariant.builder().optionValues(List.of("M", "Navy")).build().getOptionLabel(), "M / Navy");
        assertEquals(new StoreVariant().getOptionLabel(), "", "a product without options");
        final StoreVariant none = new StoreVariant();
        none.setOptionValues(null);
        assertEquals(none.getOptionLabel(), "");
        assertEquals(StoreVariant.builder().variantId(" V1 ").sku(" ").barcode(" 12 ").build(),
                StoreVariant.builder().variantId("V1").barcode("12").build(), "ids and codes are trimmed");
    }

    @Test
    public void anOptionAnswersASwatchOnlyForAValueDrawnAsOne() {
        final ProductOption option = colors();
        assertEquals(option.swatchOf("Navy"), "#1f2a44");
        assertNull(option.swatchOf("Heather Gray"), "a text pill");
        assertNull(option.swatchOf(null));
        option.setSwatches(null);
        assertNull(option.swatchOf("Navy"));
        assertEquals(ProductOption.builder().name(" Size ").build().getName(), "Size");
    }

    // ------------------------------------------------------------------ orders

    @Test
    public void aLineIsUnitPriceTimesQuantityAndLabelsItsOptionsInOrder() {
        final OrderLine line = line();
        assertEquals(line.getLineCents(), 8400L);
        assertEquals(line.getLineCents(), line.getTaxableCents() + line.getExemptCents(),
                "taxable plus exempt is always the line");
        assertEquals(line.getOptionLabel(), "M / Navy", "in the product's option order");
        assertEquals(new OrderLine().getOptionLabel(), "");
        assertEquals(new OrderLine().getLineCents(), 0L);
        assertEquals(new OrderLine().getTaxCategory(), TaxCategory.GENERAL);
        final OrderLine bare = new OrderLine();
        bare.setOptions(null);
        assertEquals(bare.getOptionLabel(), "");
    }

    @Test
    public void anOrderCountsItsItemsAndNetsItsRefunds() {
        final StoreOrder order = order();
        assertEquals(order.getItemCount(), 3, "the quantities added up, not the lines");
        assertEquals(pending().getItemCount(), 3);
        assertEquals(order.getNetCents(), order.getTotalCents() - order.getRefundedCents());
        assertTrue(order.isPickedUp());

        final StoreOrder fresh = new StoreOrder();
        assertEquals(fresh.getStatus(), OrderStatus.NEW, "an order exists only once it is paid: NEW is paid");
        assertEquals(fresh.getTaxMode(), TaxMode.NONE);
        assertEquals(new PendingOrder().getTaxMode(), TaxMode.NONE);
        assertFalse(fresh.isPickedUp());
        assertEquals(fresh.getItemCount(), 0);
        assertEquals(fresh.getNetCents(), 0L);
        fresh.setLines(null);
        assertEquals(fresh.getItemCount(), 0);
        final PendingOrder none = new PendingOrder();
        none.setLines(null);
        assertEquals(none.getItemCount(), 0);
        fresh.setStatus(OrderStatus.REFUNDED);
        assertFalse(fresh.isPickedUp(), "a refund status says nothing about the hand-over: the timestamp answers");
    }

    /**
     * The dated refunds are setter-populated: never null from the getter, read-only, absent from the row when
     * there are none, and each {@code addRefund} appends without moving the cumulative figures.
     */
    @Test
    public void theDatedRefundsAreNeverNullAbsentWhenEmptyAndAppendedOneAtATime() throws IOException {
        final StoreOrder order = StoreOrder.builder().orderId("o-1").totalCents(9093L).build();

        assertEquals(order.getRefunds(), List.of(), "never null");
        assertFalse(mapper.valueToTree(order).has("refunds"), "absent from the row when empty");
        assertEquals(order, StoreOrder.builder().orderId("o-1").totalCents(9093L).build(),
                "reading the list did not change the row");

        order.addRefund(AT, 2500L, 191L);
        order.addRefund(AT.plusDays(1), -500L, -38L);

        assertEquals(order.getRefunds(), List.of(new OrderRefund(AT, 2500L, 191L),
                new OrderRefund(AT.plusDays(1), -500L, -38L)), "oldest first; a reversed refund is negative");
        assertEquals(order.getRefundedCents(), 0L, "the cumulative figures are the caller's to move beside it");
        assertEquals(order.getRefundedTaxCents(), 0L);
        assertThrows(UnsupportedOperationException.class, () -> order.getRefunds().add(new OrderRefund()));
        final StoreOrder read = mapper.readValue(mapper.writeValueAsString(order), StoreOrder.class);
        assertEquals(read, order);
        assertEquals(read.getRefunds().size(), 2, "the setter-populated list is read back");

        final List<OrderRefund> mine = new ArrayList<>(List.of(new OrderRefund(AT, 1L, 0L)));
        order.setRefunds(mine);
        mine.clear();
        assertEquals(order.getRefunds().size(), 1, "a copy: the row never shares a caller's list");
        assertNotSame(order.getRefunds(), mine);
        order.setRefunds(List.of());
        assertFalse(mapper.valueToTree(order).has("refunds"), "none is stored as absent");
        order.setRefunds(null);
        assertEquals(order.getRefunds(), List.of());
    }

    // ------------------------------------------------------------------ enums

    /** The stored names: a constant renamed or removed would orphan every row that holds it. */
    @Test
    public void theStoredEnumNamesAreFixed() {
        assertEquals(names(TaxMode.values()), List.of("NONE", "MANUAL"));
        assertEquals(names(InventoryMode.values()), List.of("NONE"));
        assertEquals(names(FulfillmentMode.values()), List.of("PICKUP"));
        assertEquals(names(ProductStatus.values()), List.of("DRAFT", "ACTIVE", "ARCHIVED"));
        assertEquals(names(ProductKind.values()), List.of("PHYSICAL", "SERVICE", "DIGITAL"));
        assertEquals(names(ProductVisibility.values()), List.of("EVERYONE", "SIGNED_IN", "TRAVELERS"));
        assertEquals(names(TaxCategory.values()), List.of("GENERAL", "CLOTHING", "BOOK", "FOOD", "DIGITAL",
                "SERVICE_ADMISSION", "NON_TAXABLE"));
        assertEquals(names(OrderStatus.values()), List.of("NEW", "READY_FOR_PICKUP", "PICKED_UP", "CANCELLED",
                "PARTIALLY_REFUNDED", "REFUNDED"));
    }

    @Test
    public void everyLabelIsInTheBundleInEachLanguage() {
        assertEquals(ProductStatus.ACTIVE.getLabel(), "Active");
        assertEquals(ProductKind.PHYSICAL.getLabel(), "Physical item");
        assertEquals(TaxCategory.SERVICE_ADMISSION.getLabel(), "Services and admissions", "underscores left out");
        assertEquals(ProductVisibility.SIGNED_IN.getLabel(), "Anyone signed in");
        assertEquals(OrderStatus.READY_FOR_PICKUP.getLabel(), "Ready for pickup");
        assertEquals(OrderStatus.CANCELLED.getLabel(), "Canceled",
                "the constant keeps the stored spelling; its bundle key and its label are US English");
        for (final String tag : List.of("en", "es", "hr")) {
            final List<String> labels = TenancyFixtures.onSite(SiteContext.shared("labels.example.org"),
                    Locale.forLanguageTag(tag), StoreModelsTest::allLabels);
            for (final String label : labels) {
                assertFalse(label.isBlank() || label.contains("???"),
                        tag + " has no label behind '" + label + "'");
            }
            assertEquals(labels.size(), 22, "five enums' constants, each labeled");
        }
        assertFalse(TenancyFixtures.onSite(SiteContext.shared("labels.example.org"), Locale.forLanguageTag("es"),
                OrderStatus.NEW::getLabel).equals(OrderStatus.NEW.getLabel()), "the reader's language, not English");
    }

    private static List<String> allLabels() {
        final List<String> labels = new ArrayList<>();
        Arrays.stream(ProductStatus.values()).map(ProductStatus::getLabel).forEach(labels::add);
        Arrays.stream(ProductKind.values()).map(ProductKind::getLabel).forEach(labels::add);
        Arrays.stream(TaxCategory.values()).map(TaxCategory::getLabel).forEach(labels::add);
        Arrays.stream(ProductVisibility.values()).map(ProductVisibility::getLabel).forEach(labels::add);
        Arrays.stream(OrderStatus.values()).map(OrderStatus::getLabel).forEach(labels::add);
        return labels;
    }

    private static List<String> names(final Enum<?>[] constants) {
        return Arrays.stream(constants).map(Enum::name).toList();
    }

    // ------------------------------------------------------------------ full objects

    private static PickupLocation location() {
        return PickupLocation.builder().id("PKTEST0001").name("Welcome Desk").address("100 Example Street\nTX")
                .instructions("Sundays after the service").jurisdictionLabel("Texas state and local sales tax")
                .ratePpm(82_500).levels(List.of(new TaxLevel("State", 62_500), new TaxLevel("Local", 20_000)))
                .taxableOverrides(Map.of(TaxCategory.FOOD, Boolean.FALSE)).retired(true).build();
    }

    private static StoreSettings settings() {
        final StoreSettings settings = StoreSettings.builder().orgId("org-test").enabled(true).name("Test Store")
                .introHtml("<p>Welcome.</p>").timeZone("America/Chicago").categories(List.of("Apparel", "Books"))
                .collectsTax(true).taxMode(TaxMode.MANUAL).inventoryMode(InventoryMode.NONE)
                .fulfillmentMode(FulfillmentMode.PICKUP).pickupLocations(List.of(location()))
                .processorConfigId("cfg-1").notifyEmails(List.of("store@example.com"))
                .accounts(new StoreAccounts("Clearing", "Shop Sales", "Tax Owed", "Refunds Given")).updatedBy(ADA)
                .updated(AT).version(7L).build();
        settings.setSellerAddress("100 Example Street\nSpringfield, TX 75000");
        settings.setSellerEmail("store@example.com");
        settings.setSellerPhone("555-0100");
        return settings;
    }

    private static ProductOption colors() {
        return ProductOption.builder().name("Color").values(List.of("Navy", "Heather Gray"))
                .swatches(Map.of("Navy", "#1f2a44")).build();
    }

    private static StoreVariant variant() {
        return StoreVariant.builder().variantId("VTEST00001").optionValues(List.of("M", "Navy")).priceCents(4200L)
                .compareAtCents(4800L).sku("HOODIE-M-NVY").barcode("0123456789012").weightGrams(450).lengthMm(300)
                .widthMm(250).heightMm(40).pictureIndex(1).active(false).build();
    }

    private static StoreProduct product() {
        return StoreProduct.builder().orgId("org-test").productId("PRDTEST001").title("Pilgrim Hoodie")
                .subtitle("Midweight fleece").descriptionHtml("<p>Warm.</p>")
                .pictures(List.of(new TripPicture("storePictures/org-test/PRDTEST001/1", "Hoodie", 1920, 1920,
                        "#1f2a44")))
                .status(ProductStatus.ARCHIVED).kind(ProductKind.SERVICE).category("Apparel")
                .tags(List.of("hoodie")).taxCategory(TaxCategory.CLOTHING).options(List.of(colors()))
                .variants(List.of(variant())).availableFrom(AT).availableUntil(AT.plusDays(90)).minPerOrder(2)
                .maxPerOrder(10).featured(true).sortOrder(4).slug("pilgrim-hoodie").pickupNote("At the airport")
                .finalSale(true).tripIds(List.of("trip-rome")).visibility(ProductVisibility.TRAVELERS)
                .firstActiveAt(AT.minusDays(7)).createdBy(ADA).created(AT.minusDays(8)).updated(AT).version(3L)
                .build();
    }

    private static OrderLine line() {
        final Map<String, String> options = new LinkedHashMap<>();
        options.put("Size", "M");
        options.put("Color", "Navy");
        return OrderLine.builder().productId("PRDTEST001").variantId("VTEST00001").title("Pilgrim Hoodie")
                .options(options).sku("HOODIE-M-NVY").category("Apparel").unitCents(4200L).quantity(2)
                .taxCategory(TaxCategory.CLOTHING).taxableCents(6000L).exemptCents(2400L)
                .exemptReason("CATEGORY_EXEMPT").ratePpm(82_500).taxCents(495L).finalSale(true)
                .tripIds(List.of("trip-rome")).pickupNote("At the airport")
                .pictureKey("storePictures/org-test/PRDTEST001/1").build();
    }

    private static OrderAcceptance acceptance() {
        return OrderAcceptance.builder().termsDocId("doc-terms").termsVersion(2).termsSha256("aa11")
                .refundDocId("doc-refund").refundVersion(1).refundSha256("bb22").acceptedAt(AT).ip("203.0.113.7")
                .userAgent("Test/1.0").build();
    }

    /** Two lines, three items. */
    private static List<OrderLine> lines() {
        return List.of(line(), OrderLine.builder().productId("PRDTEST002").variantId("VTEST00002").title("Rosary")
                .unitCents(1800L).quantity(1).taxableCents(1800L).ratePpm(82_500).taxCents(149L).build());
    }

    private static PendingOrder pending() {
        return PendingOrder.builder().orderId("20260902120000-pay-1").orderNumber("0902-7K3Q").lines(lines())
                .pickup(PickupSnapshot.of(location())).subtotalCents(10_200L).taxCents(644L).totalCents(10_844L)
                .taxMode(TaxMode.MANUAL).acceptance(acceptance()).createdAt(AT).finalizedAt(AT.plusMinutes(1))
                .build();
    }

    private static StoreOrder order() {
        final StoreOrder order = StoreOrder.builder().orderId("20260902120000-pay-1").orderNumber("0902-7K3Q")
                .paymentId("pay-1").orgId("org-test").buyerId(ADA).buyerName("Ada Lovelace")
                .buyerEmail("ada@example.com").sellerName("Test Org").sellerAddress("100 Example Street\nTX")
                .sellerEmail("store@example.com").lines(lines()).pickup(PickupSnapshot.of(location()))
                .subtotalCents(10_200L).taxCents(644L).totalCents(10_844L).taxMode(TaxMode.MANUAL)
                .acceptance(acceptance()).status(OrderStatus.PARTIALLY_REFUNDED).readyAt(AT.plusDays(1))
                .pickedUpAt(AT.plusDays(2)).pickedUpBy(ADA).refundedCents(2500L).refundedTaxCents(191L)
                .createdAt(AT).version(4L).build();
        order.addRefund(AT.plusDays(3), 2500L, 191L);
        return order;
    }
}
