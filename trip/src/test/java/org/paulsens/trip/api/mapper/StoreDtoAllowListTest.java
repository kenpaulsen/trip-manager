package org.paulsens.trip.api.mapper;

import com.fasterxml.jackson.databind.JsonNode;
import java.lang.reflect.RecordComponent;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.paulsens.trip.action.StoreOrderFixtures;
import org.paulsens.trip.api.dto.StoreCartRequest;
import org.paulsens.trip.api.dto.StoreOptionDto;
import org.paulsens.trip.api.dto.StoreOrderDto;
import org.paulsens.trip.api.dto.StorePickupDto;
import org.paulsens.trip.api.dto.StoreProductDto;
import org.paulsens.trip.api.dto.StoreQuoteDto;
import org.paulsens.trip.api.dto.StoreVariantDto;
import org.paulsens.trip.api.dto.StorefrontDto;
import org.paulsens.trip.api.dto.TripPictureDto;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreAccounts;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.StoreQuotes;
import org.paulsens.trip.store.Viewer;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The guard on the store's wire shapes ({@code docs/discover-tenancy-review.md}, "Storefront"). The storefront
 * answers callers with no account and an order answers its buyer, so what each may say is pinned three ways:
 * <ol>
 *   <li>by NAME: each record's components must equal the literal list here. Adding a field fails this test until
 *       someone adds it here, which is the moment to ask whether a signed-out visitor already sees it on the
 *       store's pages;</li>
 *   <li>on the WIRE: a fully filled answer is serialized by the API's own mapper and the JSON's field names,
 *       object by object, must equal the same lists, so an annotation or a getter cannot add a name;</li>
 *   <li>by VALUE: the models are mapped holding a sentinel in every field that is NOT in a shape, and no
 *       sentinel may appear in the JSON, whatever a field is called.</li>
 * </ol>
 * Pure: {@code StoreDtoMapper} with hand-made links, no store and no request.
 */
public class StoreDtoAllowListTest {

    private static final String SECRET = StoreOrderFixtures.SENTINEL + "-must-never-leave";
    private static final String ORG = "0b6f2c1d-4e5a-4b7c-8d9e-1f2a3b4c5d6e";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 9, 10, 30);

    private static final List<String> STOREFRONT = List.of("orgId", "name", "sellerName", "introHtml", "timeZone",
            "taxMode", "categories", "pickups", "products", "policyUrl", "storeUrl");
    private static final List<String> PICKUP = List.of("id", "name", "address", "instructions", "taxLabel",
            "ratePpm");
    private static final List<String> PRODUCT = List.of("productId", "slug", "title", "subtitle", "descriptionHtml",
            "category", "kind", "pictures", "options", "variants", "fromCents", "availableFrom", "availableUntil",
            "minPerOrder", "maxPerOrder", "featured", "finalSale", "tripGear", "pickupNote", "visibility",
            "pageUrl");
    private static final List<String> PICTURE = List.of("key", "url", "url480", "url960", "alt", "width", "height",
            "placeholder");
    private static final List<String> OPTION = List.of("name", "values", "swatches");
    private static final List<String> VARIANT = List.of("variantId", "optionValues", "priceCents", "compareAtCents",
            "pictureIndex", "active");
    private static final List<String> QUOTE = List.of("lines", "problems", "subtotalCents", "taxCents",
            "totalCents", "itemCount", "taxKnown", "payable", "taxMode", "pickup", "closesAt");
    private static final List<String> QUOTE_LINE = List.of("variantId", "qty", "productId", "title", "optionLabel",
            "unitCents", "lineCents", "taxCents", "pictureUrl", "problems", "notices");
    private static final List<String> PROBLEM = List.of("code", "detail", "message");
    private static final List<String> NOTICE = List.of("code", "detail");
    private static final List<String> ORDER = List.of("orderId", "orderNumber", "orgId", "sellerName", "status",
            "createdAt", "lines", "pickup", "subtotalCents", "taxCents", "totalCents", "refundedCents",
            "refundedTaxCents", "taxMode", "readyAt", "pickedUpAt", "pageUrl");
    private static final List<String> ORDER_LINE = List.of("productId", "variantId", "title", "optionLabel",
            "unitCents", "quantity", "lineCents", "taxCents", "finalSale", "pickupNote", "pictureUrl");

    private static final StoreDtoMapper.Links LINKS = new StoreDtoMapper.Links(
            picture -> TripPictureDto.of(picture, width -> "https://cdn.example.test/" + picture.keyAt(width)),
            picture -> picture == null ? null : "https://cdn.example.test/" + picture.keyAt(480),
            path -> "https://shop.example.test" + path);

    // ------------------------------------------------------------------ by name

    @Test
    public void everyStoreRecordHasExactlyItsAllowedComponents() {
        final Map<Class<?>, List<String>> allowed = new LinkedHashMap<>();
        allowed.put(StorefrontDto.class, STOREFRONT);
        allowed.put(StorePickupDto.class, PICKUP);
        allowed.put(StoreProductDto.class, PRODUCT);
        allowed.put(TripPictureDto.class, PICTURE);
        allowed.put(StoreOptionDto.class, OPTION);
        allowed.put(StoreVariantDto.class, VARIANT);
        allowed.put(StoreQuoteDto.class, QUOTE);
        allowed.put(StoreQuoteDto.Line.class, QUOTE_LINE);
        allowed.put(StoreQuoteDto.Problem.class, PROBLEM);
        allowed.put(StoreQuoteDto.Notice.class, NOTICE);
        allowed.put(StoreOrderDto.class, ORDER);
        allowed.put(StoreOrderDto.Line.class, ORDER_LINE);
        // What a client SENDS: nothing here is ever read as a price.
        allowed.put(StoreCartRequest.class, List.of("lines", "cart", "pickupId", "expectedTotalCents",
                "acceptTerms", "sandbox", "returnUrl"));
        allowed.put(StoreCartRequest.Line.class, List.of("variantId", "qty"));

        for (final Map.Entry<Class<?>, List<String>> shape : allowed.entrySet()) {
            Assert.assertTrue(shape.getKey().isRecord(), shape.getKey().getSimpleName() + " must stay a record");
            Assert.assertEquals(Arrays.stream(shape.getKey().getRecordComponents()).map(RecordComponent::getName)
                    .toList(), shape.getValue(), shape.getKey().getSimpleName() + " changed. A store field reaches "
                    + "anonymous callers (or a buyer): add it here ONLY once docs/discover-tenancy-review.md says "
                    + "where it is already public.");
        }
    }

    // ------------------------------------------------------------------ the models, every other field a sentinel

    private static StoreSettings settings() {
        final StoreSettings settings = StoreSettings.builder()
                .orgId(ORG)
                .enabled(true)
                .name("Demo Store")
                .introHtml("<p>Welcome.</p>")
                .timeZone("America/Chicago")
                .categories(List.of("Gifts", SECRET + " empty category"))
                .collectsTax(true)
                .taxMode(TaxMode.MANUAL)
                .pickupLocations(List.of(pickup(false), pickup(true)))
                .processorConfigId(SECRET + "-processor")
                .notifyEmails(List.of(SECRET + "@example.com"))
                .accounts(StoreAccounts.builder().clearing(SECRET + " clearing").sales(SECRET + " sales")
                        .salesTaxPayable(SECRET + " tax").refunds(SECRET + " refunds").build())
                .updatedBy(Person.Id.from(SECRET + "-updater"))
                .updated(NOW)
                .version(4242L)
                .build();
        settings.setSellerAddress("100 Example Street");
        settings.setSellerEmail(SECRET + "-seller@example.com");
        settings.setSellerPhone(SECRET + "-phone");
        return settings;
    }

    private static PickupLocation pickup(final boolean retired) {
        return PickupLocation.builder()
                .id(retired ? SECRET + "-retired" : "PKDEMO0001")
                .name(retired ? SECRET + " retired desk" : "Welcome Desk")
                .address("100 Example Street")
                .instructions("Ring the bell.")
                .jurisdictionLabel("Demo sales tax")
                .ratePpm(83_750)
                .levels(List.of(new TaxLevel(SECRET + " level", 83_750)))
                .taxableOverrides(Map.of(TaxCategory.BOOK, Boolean.FALSE))
                .retired(retired)
                .build();
    }

    private static StoreProduct product() {
        return StoreProduct.builder()
                .orgId(ORG)
                .productId("PRDDEMO001")
                .title("Demo Hoodie")
                .subtitle("Midweight")
                .descriptionHtml("<p>Warm.</p>")
                .pictures(List.of(new TripPicture("storePictures/demo/1", "A hoodie", 1920, 1920, "#102030")))
                .status(ProductStatus.ACTIVE)
                .category("Gifts")
                .tags(List.of(SECRET + "-tag"))
                .taxCategory(TaxCategory.CLOTHING)
                .options(List.of(ProductOption.builder().name("Size").values(List.of("M", "L"))
                        .swatches(Map.of("M", "#1f2a44")).build()))
                .variants(List.of(
                        StoreVariant.builder().variantId("VTEST00001").optionValues(List.of("M")).priceCents(4200L)
                                .compareAtCents(4800L).sku(SECRET + "-sku").barcode(SECRET + "-barcode")
                                .weightGrams(7_777_001).lengthMm(7_777_002).widthMm(7_777_003).heightMm(7_777_004)
                                .pictureIndex(0).build(),
                        StoreVariant.builder().variantId("VTEST00002").optionValues(List.of("L")).priceCents(4400L)
                                .sku(SECRET + "-sku-2").active(false).build()))
                .availableFrom(NOW.minusDays(7))
                .availableUntil(NOW.plusDays(30))
                .minPerOrder(1)
                .maxPerOrder(5)
                .featured(true)
                .sortOrder(7_777_005)
                .slug("demo-hoodie")
                .pickupNote("Handed out at the desk")
                .finalSale(true)
                .tripIds(List.of(SECRET + "-trip"))
                .visibility(ProductVisibility.EVERYONE)
                .firstActiveAt(LocalDateTime.of(1999, 1, 2, 3, 4))
                .createdBy(Person.Id.from(SECRET + "-creator"))
                .created(LocalDateTime.of(1999, 1, 2, 3, 5))
                .updated(LocalDateTime.of(1999, 1, 2, 3, 6))
                .version(7_777_006L)
                .build();
    }

    private static StoreOrder order() {
        final OrderLine line = StoreOrderFixtures.taxed("PRDDEMO001", "Demo Hoodie", TaxCategory.CLOTHING, 4200L, 2,
                83_750, 704L, "Size", "M");
        line.setSku(SECRET + "-sku");
        line.setCategory(SECRET + " category");
        line.setTripIds(List.of(SECRET + "-trip"));
        line.setPictureKey("storePictures/demo/1");
        line.setPickupNote("Handed out at the desk");
        line.setFinalSale(true);
        line.setExemptReason(SECRET + "_REASON");
        final StoreOrder order = StoreOrderFixtures.order(ORG, java.time.ZoneId.of("America/Chicago"), NOW,
                Person.Id.from(SECRET + "-buyer"), SECRET + " Buyer", SECRET + "-buyer@example.com",
                PickupSnapshot.of(pickup(false)), TaxMode.MANUAL, line);
        order.setPaymentId(SECRET + "-payment");
        order.setSellerAddress(SECRET + " seller street");
        order.setSellerEmail(SECRET + "-seller@example.com");
        order.getAcceptance().setIp(SECRET + "-ip");
        order.getAcceptance().setUserAgent(SECRET + "-agent");
        order.getAcceptance().setTermsSha256(SECRET + "-terms-hash");
        order.getAcceptance().setRefundSha256(SECRET + "-refund-hash");
        order.getAcceptance().setTermsDocId(SECRET + "-terms-doc");
        order.getAcceptance().setRefundDocId(SECRET + "-refund-doc");
        order.setReadyAt(NOW.plusHours(1));
        order.setPickedUpAt(NOW.plusHours(2));
        order.setPickedUpBy(Person.Id.from(SECRET + "-staff"));
        StoreOrderFixtures.refunded(order, LocalDateTime.of(1999, 1, 2, 3, 7), 100L, 8L);
        order.setStatus(OrderStatus.PARTIALLY_REFUNDED);
        order.setVersion(7_777_007L);
        return order;
    }

    private static JsonNode wire(final Object answer) {
        return DAO.getInstance().getMapper().valueToTree(answer);
    }

    private static List<String> names(final JsonNode object) {
        final List<String> names = new ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** No sentinel, and none of the numbers and dates that stand in for a secret where a field is not text. */
    private static void assertNothingLeft(final JsonNode answer) {
        final String json = answer.toString();
        for (final String secret : List.of(StoreOrderFixtures.SENTINEL, "7777", "1999-01-02", "4242")) {
            Assert.assertFalse(json.contains(secret), "'" + secret + "' left in " + json);
        }
    }

    // ------------------------------------------------------------------ on the wire, and by value

    @Test
    public void theStorefrontOnTheWireHasExactlyItsAllowedFieldsAndNoneOfTheStoresOwn() {
        final JsonNode wire = wire(StoreDtoMapper.storefront(ORG, settings(), "Demo Store", "Demo Seller",
                List.of(product()), LINKS));

        Assert.assertEquals(names(wire), STOREFRONT);
        Assert.assertEquals(wire.get("pickups").size(), 1, "the retired location is not sent");
        Assert.assertEquals(names(wire.get("pickups").get(0)), PICKUP);
        Assert.assertEquals(wire.get("pickups").get(0).get("ratePpm").asInt(), 83_750);
        Assert.assertEquals(wire.get("categories").toString(), "[\"Gifts\"]", "only a category with a product listed");
        final JsonNode product = wire.get("products").get(0);
        Assert.assertEquals(names(product), PRODUCT);
        Assert.assertEquals(names(product.get("pictures").get(0)), PICTURE);
        Assert.assertEquals(names(product.get("options").get(0)), OPTION);
        Assert.assertEquals(names(product.get("variants").get(0)), VARIANT);
        Assert.assertEquals(names(product.get("variants").get(1)), List.of("variantId", "optionValues", "priceCents",
                "active"), "an absent price and picture are absent, never another field");
        Assert.assertTrue(product.get("tripGear").asBoolean(), "THAT it is trip gear, never for which trip");
        Assert.assertEquals(product.get("pageUrl").asText(),
                "https://shop.example.test/store/product.jsf?org=" + ORG + "&id=PRDDEMO001");
        assertNothingLeft(wire);
    }

    @Test
    public void aQuoteOnTheWireHasExactlyItsAllowedFieldsAndAWithheldLineOnlyItsVariantAndProblem() {
        final StoreProduct hidden = product();
        hidden.setProductId("PRDHIDDEN1");
        hidden.setTitle(SECRET + " members hoodie");
        hidden.setVisibility(ProductVisibility.SIGNED_IN);
        hidden.getVariants().get(0).setVariantId("VHDDEN0001");
        hidden.getVariants().get(1).setVariantId("VHDDEN0002");
        final Quote quote = StoreQuotes.quote(settings(), List.of(product(), hidden),
                List.of(new CartLine("VTEST00001", 2), new CartLine("VHDDEN0001", 1), new CartLine("VTEST00002", 1)),
                "PKDEMO0001", Viewer.anonymous(), NOW);

        final JsonNode wire = wire(StoreDtoMapper.quote(quote, Locale.ENGLISH, LINKS));

        Assert.assertEquals(names(wire), QUOTE, wire.toString());
        Assert.assertEquals(names(wire.get("pickup")), PICKUP);
        final JsonNode shown = wire.get("lines").get(0);
        Assert.assertEquals(names(shown), QUOTE_LINE, shown.toString());
        Assert.assertEquals(names(shown.get("notices").get(0)), NOTICE);
        Assert.assertEquals(shown.get("title").asText(), "Demo Hoodie");
        Assert.assertEquals(names(wire.get("lines").get(1)), List.of("variantId", "qty", "unitCents", "lineCents",
                "taxCents", "problems", "notices"), "a withheld line: no product id, no title, no picture");
        Assert.assertEquals(wire.get("lines").get(1).get("unitCents").asLong(), 0L);
        Assert.assertEquals(names(wire.get("lines").get(1).get("problems").get(0)), List.of("code", "message"));
        Assert.assertEquals(wire.get("lines").get(2).get("problems").get(0).get("code").asText(),
                "VARIANT_UNAVAILABLE", "a listed product's unsold size keeps its title: the catalog shows it struck");
        Assert.assertEquals(wire.get("lines").get(2).get("title").asText(), "Demo Hoodie");
        assertNothingLeft(wire);

        // A problem that carries a detail sends all three names.
        final Quote closed = StoreQuotes.quote(settings(), List.of(product()), List.of(new CartLine("VTEST00001", 1)),
                "PKDEMO0001", Viewer.anonymous(), NOW.plusDays(31));
        Assert.assertEquals(names(wire(StoreDtoMapper.quote(closed, Locale.ENGLISH, LINKS)).get("lines").get(0)
                .get("problems").get(0)), PROBLEM);
    }

    @Test
    public void anOrderOnTheWireHasExactlyItsAllowedFieldsAndNothingOfItsBuyerOrItsPayment() {
        final JsonNode wire = wire(StoreDtoMapper.order(order(), LINKS));

        Assert.assertEquals(names(wire), ORDER);
        Assert.assertEquals(names(wire.get("lines").get(0)), ORDER_LINE);
        Assert.assertEquals(names(wire.get("pickup")), PICKUP);
        Assert.assertEquals(wire.get("status").asText(), "PARTIALLY_REFUNDED");
        Assert.assertEquals(wire.get("refundedCents").asLong(), 100L);
        Assert.assertEquals(wire.get("lines").get(0).get("pictureUrl").asText(),
                "https://cdn.example.test/storePictures/demo/1-480.jpg");
        // No buyer name, email or id; no payment id; no assent (address, browser, hashes); who handed it over;
        // when a refund was made; the row's version; the line's SKU, category, tax breakdown and trip ids.
        assertNothingLeft(wire);
        for (final String absent : List.of("buyer", "payment", "acceptance", "pickedUpBy", "refunds", "version",
                "sku", "tripIds", "exempt", "taxable", "ratePpm\":8", "levels", "sellerAddress", "sellerEmail")) {
            Assert.assertFalse(wire.toString().replace("\"ratePpm\":83750", "").contains(absent), absent);
        }

        final StoreOrder bare = order();
        bare.setTaxMode(null);
        bare.setPickup(null);
        bare.getLines().get(0).setPictureKey(null);
        final JsonNode sparse = wire(StoreDtoMapper.order(bare, LINKS));
        Assert.assertFalse(sparse.has("taxMode") || sparse.has("pickup"));
        Assert.assertFalse(sparse.get("lines").get(0).has("pictureUrl"));
        Assert.assertEquals(StoreDtoMapper.thumbnailWidth(), 480);
    }
}
