package org.paulsens.trip.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.StoreAccess;
import org.paulsens.trip.action.StoreCartCommands;
import org.paulsens.trip.action.StoreOrderFixtures;
import org.paulsens.trip.action.StoreOrderFixtures.Shelf;
import org.paulsens.trip.action.StoreOrderFixtures.Shop;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.api.dto.StorePickupDto;
import org.paulsens.trip.api.dto.StoreProductDto;
import org.paulsens.trip.api.dto.StoreQuoteDto;
import org.paulsens.trip.api.dto.StoreVariantDto;
import org.paulsens.trip.api.dto.StorefrontDto;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.site.SiteUrls;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.store.StorePaths;
import org.paulsens.trip.store.Viewer;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.StoreOrderFixtures.SENTINEL;
import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * {@link StorefrontResource}, the store's ANONYMOUS surface, against the real store and the real gates: what it
 * says, and above all what it never says. The acceptance of the tenancy review's "Storefront" section
 * ({@code docs/discover-tenancy-review.md}): one organization per request, only what everyone may see, one miss for
 * everything that is not there, nobody is asked who they are, and a count per address.
 *
 * <p>The stores are this class's own (orders and products are never cleaned up, and the suite shares one DAO): an
 * OPEN one stocked with a product of every kind a storefront must tell apart ({@link Shelf}), a second open one for
 * the host rule, a closed one, one whose store was switched off, and an organization that never had one.
 */
public class StorefrontResourceTest extends StoreApiSupport {

    private static final AtomicInteger ADDRESSES = new AtomicInteger();

    private Shop front;
    private Shelf shelf;
    private Shop other;
    private Shop shut;
    private Shop switchedOff;
    private String storeless;

    private StorefrontResource resource;

    @BeforeClass
    public void openTheStores() {
        FakeData.initFakeData();
        FakeData.addFakeData();
        front = StoreOrderFixtures.openShop("Front", "America/Chicago");
        final StoreSettings settings = StoreOrderFixtures.settingsOf(front.orgId());
        settings.setIntroHtml("<p>Welcome in.</p><script>alert(1)</script><img src=\"x\" onerror=\"alert(2)\">");
        StoreOrderFixtures.saveSettings(settings);
        shelf = StoreOrderFixtures.shelf(front);
        other = StoreOrderFixtures.openShop("Other", "America/Chicago");
        StoreOrderFixtures.shelf(other);
        shut = StoreOrderFixtures.shop("Shut", "America/Chicago");
        StoreOrderFixtures.shelf(shut);
        switchedOff = StoreOrderFixtures.openShop("Gone", "America/Chicago");
        StoreOrderFixtures.shelf(switchedOff);
        StoreOrderFixtures.makeAvailable(switchedOff.orgId(), false);
        storeless = TenancyFixtures.org("Storeless").getId().getValue();
    }

    @BeforeMethod
    public void anAnonymousRequestFromAnAddressOfItsOwn() {
        // Each method its own address: the application's limiter counts in the shared cache.
        aStoreRequestFrom("198.51.100." + (1 + ADDRESSES.incrementAndGet() % 250));
        Mockito.when(request.getRequestURI()).thenReturn("/api/storefront/" + front.orgId());
        anonymous();
        resource = resource(new StorefrontResource());
    }

    private StorefrontDto storefront(final String orgId) {
        final Response response = resource.storefront(orgId);
        assertOk(response);
        return (StorefrontDto) response.getEntity();
    }

    private StoreQuoteDto quote(final String orgId, final String cart, final String pickup) {
        final Response response = resource.quote(orgId, cart, pickup);
        assertOk(response);
        return (StoreQuoteDto) response.getEntity();
    }

    private static String cartOf(final StoreProduct... products) {
        final StringBuilder cart = new StringBuilder("v1");
        for (final StoreProduct product : products) {
            cart.append('|').append(product.getVariants().get(0).getVariantId()).append(":1");
        }
        return cart.toString();
    }

    private static String json(final Object entity) {
        try {
            return DAO.getInstance().getMapper().writeValueAsString(entity);
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // ------------------------------------------------------------------ what it says

    @Test
    public void theStorefrontNamesTheStoreItsOpenPickupsAndOnlyTheProductsForEveryone() {
        final StorefrontDto dto = storefront(front.orgId());

        Assert.assertEquals(dto.orgId(), front.orgId());
        Assert.assertEquals(dto.name(), "Front Store");
        Assert.assertEquals(dto.sellerName(), DAO.getInstance().getOrganization(Organization.Id.from(front.orgId()),
                Cached.NO).orElseThrow().getName(), "sold by the organization");
        Assert.assertTrue(dto.introHtml().startsWith("<p>Welcome in.</p>"), dto.introHtml());
        Assert.assertFalse(dto.introHtml().contains("script") || dto.introHtml().contains("onerror")
                || dto.introHtml().contains("alert"), "cleaned on the way out: " + dto.introHtml());
        Assert.assertEquals(dto.timeZone(), "America/Chicago");
        Assert.assertEquals(dto.taxMode(), "MANUAL");
        Assert.assertEquals(dto.categories(), List.of(StoreOrderFixtures.GIFTS),
                "a category holding only a signed-in product is not named, nor an empty one");
        Assert.assertEquals(dto.pickups(), List.of(new StorePickupDto(StoreOrderFixtures.pickupId("Front"),
                "Parish Hall Welcome Desk", "100 Example Street\nSpringfield, TX 75000", "Sundays after the service.",
                StoreOrderFixtures.TEXAS_LABEL, StoreOrderFixtures.TEXAS_PPM)), "the retired location is not open");
        Assert.assertEquals(dto.products().stream().map(StoreProductDto::productId).toList(),
                List.of(shelf.candle().getProductId(), shelf.mug().getProductId()),
                "ACTIVE and for EVERYONE with a variant on sale, the featured one first");
    }

    @Test
    public void aProductCarriesItsPublicShapeAndAnUnsoldCombinationIsMarkedNotOffered() {
        final StoreProductDto candle = storefront(front.orgId()).products().get(0);
        final StoreProduct stored = shelf.candle();

        Assert.assertEquals(candle.title(), "Beeswax Candle");
        Assert.assertEquals(candle.subtitle(), "Hand poured");
        Assert.assertEquals(candle.slug(), "beeswax-candle");
        Assert.assertEquals(candle.descriptionHtml(), "<p>Beeswax Candle</p>", "cleaned again on the way out");
        Assert.assertEquals(candle.category(), StoreOrderFixtures.GIFTS);
        Assert.assertEquals(candle.kind(), "PHYSICAL");
        Assert.assertEquals(candle.visibility(), "EVERYONE");
        Assert.assertTrue(candle.featured() && candle.finalSale());
        Assert.assertFalse(candle.tripGear());
        Assert.assertEquals(candle.pickupNote(), "Wrapped at the desk");
        Assert.assertEquals(candle.minPerOrder(), 1);
        Assert.assertEquals(candle.maxPerOrder(), 4);
        Assert.assertNull(candle.availableFrom());
        Assert.assertEquals(candle.availableUntil(), stored.getAvailableUntil().toString());
        Assert.assertEquals(candle.fromCents(), 900L, "the lowest price ON SALE, not the unsold variant's");
        Assert.assertEquals(candle.options().size(), 1);
        Assert.assertEquals(candle.options().get(0).name(), "Size");
        Assert.assertEquals(candle.options().get(0).values(), List.of("Small", "Large"));
        Assert.assertEquals(candle.options().get(0).swatches(), Map.of("Small", "#fff8e1"));
        // The contract sends every combination, the unsold one struck: a client draws the whole grid.
        Assert.assertEquals(candle.variants(), List.of(
                new StoreVariantDto(stored.getVariants().get(0).getVariantId(), List.of("Small"), 900L, 1200L, 0,
                        true),
                new StoreVariantDto(stored.getVariants().get(1).getVariantId(), List.of("Large"), 1600L, null, null,
                        false)));
        Assert.assertEquals(candle.pictures().size(), 1);
        Assert.assertEquals(candle.pictures().get(0).alt(), "A candle");
    }

    @Test
    public void everyUrlThatLeavesIsAbsoluteAndAPageIsOnTheOrganizationsOwnSite() {
        final StorefrontDto dto = storefront(front.orgId());
        final String site = SiteUrls.baseUrlForOrgId(front.orgId(), KnownSettings.REG_MAIL_BASE_URL,
                new ConfigCommands());

        Assert.assertTrue(site.startsWith("http"), site);
        Assert.assertEquals(dto.storeUrl(), site + StorePaths.index(front.orgId()));
        Assert.assertEquals(dto.policyUrl(), site + StorePaths.policy(front.orgId()));
        final StoreProductDto candle = dto.products().get(0);
        Assert.assertEquals(candle.pageUrl(), site + StorePaths.product(front.orgId(), candle.productId()));
        final String stem = HOST + "/store-pictures/" + shelf.candle().getPictures().get(0).getKey();
        Assert.assertTrue(candle.pictures().get(0).url().startsWith(stem), candle.pictures().get(0).url());
        Assert.assertTrue(candle.pictures().get(0).url480().startsWith(stem));
        Assert.assertTrue(candle.pictures().get(0).url960().startsWith(stem));
        final StoreQuoteDto quote = quote(front.orgId(), cartOf(shelf.candle(), shelf.mug()), null);
        Assert.assertTrue(quote.lines().get(0).pictureUrl().startsWith(stem), "the variant's own picture, small");
        Assert.assertNull(quote.lines().get(1).pictureUrl(), "a product with no picture has no thumbnail");
    }

    @Test
    public void aProductIsReadByItsIdOrItsSlug() {
        final String id = shelf.mug().getProductId();

        final Response byId = resource.product(front.orgId(), id);
        assertOk(byId);
        Assert.assertEquals(((StoreProductDto) byId.getEntity()).title(), "Travel Mug");
        Assert.assertEquals(byId.getHeaderString("Cache-Control"), "public, max-age=60");
        final Response bySlug = resource.product(front.orgId(), "TRAVEL-mug");
        assertOk(bySlug);
        Assert.assertEquals(bySlug.getEntity(), byId.getEntity());
        Assert.assertEquals(resource.product(other.orgId(), id).getStatus(), 404,
                "a product id belongs to ONE organization: under another's it finds nothing");
    }

    // ------------------------------------------------------------------ the quote

    @Test
    public void theQuoteIsTheCartPagesOwnPricingForAVisitorWhoIsNotSignedIn() {
        final String mugVariant = shelf.mug().getVariants().get(0).getVariantId();
        final String candleVariant = shelf.candle().getVariants().get(0).getVariantId();
        final String cart = "v1|" + mugVariant + ":2|" + candleVariant + ":1";

        final Response response = resource.quote(front.orgId(), cart, null);
        assertOk(response);
        Assert.assertEquals(response.getHeaderString("Cache-Control"), "no-store");
        final StoreQuoteDto dto = (StoreQuoteDto) response.getEntity();

        // 2 x 15.00 + 9.00 = 39.00; at 8.25% that is 3.2175, so 3.22: 2.475 and 0.7425, the odd cent to the mugs.
        Assert.assertEquals(dto.subtotalCents(), 3900L);
        Assert.assertEquals(dto.taxCents(), 322L);
        Assert.assertEquals(dto.totalCents(), 4222L);
        Assert.assertEquals(dto.itemCount(), 3);
        Assert.assertTrue(dto.taxKnown() && dto.payable());
        Assert.assertEquals(dto.taxMode(), "MANUAL");
        Assert.assertEquals(dto.problems(), List.of());
        Assert.assertEquals(dto.pickup().id(), StoreOrderFixtures.pickupId("Front"), "the store's only open location");
        Assert.assertEquals(dto.pickup().ratePpm(), StoreOrderFixtures.TEXAS_PPM);
        Assert.assertEquals(dto.closesAt(), shelf.candle().getAvailableUntil().toString());
        final StoreQuoteDto.Line mugs = dto.lines().get(0);
        Assert.assertEquals(List.of(mugs.variantId(), mugs.productId(), mugs.title(), mugs.optionLabel()),
                List.of(mugVariant, shelf.mug().getProductId(), "Travel Mug", ""));
        Assert.assertEquals(List.of(mugs.qty(), (int) mugs.unitCents(), (int) mugs.lineCents(), (int) mugs.taxCents()),
                List.of(2, 1500, 3000, 248));
        final StoreQuoteDto.Line candle = dto.lines().get(1);
        Assert.assertEquals(candle.optionLabel(), "Small");
        Assert.assertEquals(candle.taxCents(), 74L);
        Assert.assertEquals(candle.notices().stream().map(StoreQuoteDto.Notice::code).toList(),
                List.of("ORDER_BY", "FINAL_SALE", "PICKUP_NOTE"));

        // And it IS the bean's answer for an anonymous viewer, whatever the bean's rules become.
        final Quote priced = new StoreCartCommands(new StoreAccess(StorefrontResourceTest::nobody)).quoteFor(
                front.orgId(), CartCodec.parse(cart), null, Viewer.anonymous());
        Assert.assertEquals(List.of(dto.subtotalCents(), dto.taxCents(), dto.totalCents()),
                List.of(priced.subtotalCents(), priced.taxCents(), priced.totalCents()));
        Assert.assertEquals(dto.payable(), priced.payable());
        Assert.assertEquals(dto.lines().size(), priced.lines().size());
    }

    private static Caller nobody() {
        throw new AssertionError("an anonymous quote never asks who is calling");
    }

    @Test
    public void theQuoteNamesAPickupLocationOnlyWhenItIsOpen() {
        final String cart = cartOf(shelf.mug());

        Assert.assertEquals(quote(front.orgId(), cart, " " + StoreOrderFixtures.pickupId("Front") + " ").totalCents(),
                1624L, "15.00 + 1.24 (1.2375 rounds up)");
        for (final String elsewhere : new String[] {"PKRETIRED1", "PKNOWHERE1", "<script>", "x".repeat(3000)}) {
            final StoreQuoteDto dto = quote(front.orgId(), cart, elsewhere);
            Assert.assertFalse(dto.payable(), elsewhere);
            Assert.assertNull(dto.pickup(), "nothing of a retired location is said");
            Assert.assertEquals(dto.problems().stream().map(StoreQuoteDto.Problem::code).toList(),
                    List.of("PICKUP_UNAVAILABLE"));
        }
    }

    @Test
    public void theQuoteToleratesHostileCartText() {
        final String mugVariant = shelf.mug().getVariants().get(0).getVariantId();
        final List<String> hostile = new ArrayList<>(List.of("", " ", "garbage", "v1", "v1|", "v2|" + mugVariant + ":1",
                "v1|" + mugVariant, "v1|" + mugVariant + ":0", "v1|" + mugVariant + ":-3", "v1|" + mugVariant + ":x",
                "v1|<script>alert(1)</script>:1", "v1|'; DROP TABLE store_orders;--:1", "v1|../../etc/passwd:1",
                "v1|" + "A".repeat(5000) + ":1", "%00%0d%0aSet-Cookie: x=1", "v1|\u0000￿:1"));
        hostile.add(null);

        for (final String cart : hostile) {
            final StoreQuoteDto dto = quote(front.orgId(), cart, null);
            Assert.assertEquals(dto.lines(), List.of(), String.valueOf(cart));
            Assert.assertEquals(dto.problems().stream().map(StoreQuoteDto.Problem::code).toList(),
                    List.of("EMPTY_CART"), String.valueOf(cart));
            Assert.assertEquals(dto.totalCents(), 0L);
            Assert.assertFalse(dto.payable());
        }
        // A quantity no number type holds is still no way to throw, and never more than 99 of anything.
        Assert.assertTrue(quote(front.orgId(), "v1|" + mugVariant + ":999999999999999999999", null).lines().stream()
                .allMatch(line -> line.qty() == 99));
        // A quantity is clamped, never trusted: 99 at most, and a repeated line merges.
        final StoreQuoteDto many = quote(front.orgId(), "v1|" + mugVariant + ":5000|" + mugVariant + ":7", null);
        Assert.assertEquals(many.lines().size(), 1);
        Assert.assertEquals(many.lines().get(0).qty(), 99);
        // A well-formed id nobody ever made is a line that says only that.
        final String never = StoreIds.newId();
        final StoreQuoteDto.Line unknown = quote(front.orgId(), "v1|" + never + ":2", null).lines().get(0);
        Assert.assertEquals(unknown, new StoreQuoteDto.Line(never, 2, null, null, null, 0L, 0L, 0L, null,
                List.of(new StoreQuoteDto.Problem("UNKNOWN_ITEM", null, "This item is no longer in the store.")),
                List.of()));
    }

    @Test
    public void aQuoteLineNamingAHiddenProductIsWithheldWithNoTitleAndNoPrice() {
        final String cart = cartOf(shelf.mug(), shelf.members(), shelf.gear(), shelf.draft(), shelf.archived(),
                shelf.unsold());

        final StoreQuoteDto dto = quote(front.orgId(), cart, null);

        Assert.assertEquals(dto.lines().size(), 6);
        Assert.assertEquals(dto.lines().get(0).title(), "Travel Mug");
        final List<String> codes = List.of("NOT_VISIBLE", "NOT_VISIBLE", "NOT_FOR_SALE", "NOT_FOR_SALE",
                "VARIANT_UNAVAILABLE");
        for (int i = 0; i < shelf.hidden().size(); i++) {
            final StoreQuoteDto.Line line = dto.lines().get(i + 1);
            final String variantId = shelf.hidden().get(i).getVariants().get(0).getVariantId();
            Assert.assertEquals(line.problems().stream().map(StoreQuoteDto.Problem::code).toList(),
                    List.of(codes.get(i)), shelf.hidden().get(i).getTitle());
            // The line says what was asked for and why not, and NOTHING of the product: this surface answers any
            // variant id a caller sends, so a title or a price here would be a catalog of what is hidden.
            Assert.assertEquals(line, new StoreQuoteDto.Line(variantId, 1, null, null, null, 0L, 0L, 0L, null,
                    line.problems(), List.of()), shelf.hidden().get(i).getTitle());
            Assert.assertNull(line.problems().get(0).detail());
        }
        Assert.assertFalse(dto.payable());
        Assert.assertEquals(dto.subtotalCents(), 1500L, "a withheld line counts for nothing");
        Assert.assertEquals(dto.itemCount(), 1);
        Assert.assertFalse(json(dto).contains(SENTINEL), json(dto));
    }

    // ------------------------------------------------------------------ what it never says

    /**
     * By VALUE: every stored field that is not for everyone holds a sentinel (the hidden products' titles, each
     * SKU, barcode and tag, the creator, the notify address, an account name, the retired location), and none
     * of it may come out of any endpoint, whatever a field is called.
     */
    @Test
    public void nothingTheStoreKeepsToItselfIsInAnyAnswer() {
        final StoreSettings settings = StoreOrderFixtures.settingsOf(front.orgId());
        final List<String> secrets = new ArrayList<>(List.of(SENTINEL, settings.getProcessorConfigId(),
                shelf.trip().getId(), shelf.traveler().getId().getValue(), front.admin().getId().getValue(),
                front.admin().getEmail(), "notify", "Clearing", "PKRETIRED1", "<script", "onerror", "\"sku\"",
                "\"barcode\"", "\"weightGrams\"", "\"tags\"", "\"taxCategory\"", "\"status\"", "\"version\"",
                "\"createdBy\"", "\"tripIds\"", "\"levels\"", "\"notifyEmails\"", "\"processorConfigId\"",
                "\"accounts\"", "\"buyer"));
        shelf.hidden().forEach(product -> secrets.add(product.getProductId()));
        final List<String> answers = List.of(
                json(resource.storefront(front.orgId()).getEntity()),
                json(resource.product(front.orgId(), shelf.candle().getProductId()).getEntity()),
                json(resource.product(front.orgId(), shelf.gear().getProductId()).getEntity()),
                json(resource.quote(front.orgId(), cartOf(shelf.candle(), shelf.gear(), shelf.unsold()),
                        "PKRETIRED1").getEntity()),
                json(resource.storefront(shut.orgId()).getEntity()));

        for (final String answer : answers) {
            for (final String secret : secrets) {
                // The quote echoes the pickup id it was ASKED for nowhere, and names no retired location.
                Assert.assertFalse(answer.contains(secret), "'" + secret + "' left in " + answer);
            }
        }
    }

    /**
     * Every miss, whatever its cause, is ONE answer: status, body, headers and media type. Telling two apart
     * would confirm that an organization, a store or a product exists.
     */
    @Test
    public void everyKindOfMissIsTheIdentical404() {
        final Response never = resource.storefront(UUID.randomUUID().toString());
        assertError(never, 404, ApiErrors.NOT_FOUND);
        Assert.assertEquals(never.getEntity(), Map.of("error", "NOT_FOUND", "message", "Not found."));
        Assert.assertNull(never.getHeaderString("Cache-Control"), "a miss is never stamped cacheable");

        final List<String> absent = new ArrayList<>(List.of(UUID.randomUUID().toString(), "", " ", "not-an-id",
                "x".repeat(2048), " " + front.orgId() + " ", "../" + front.orgId(), front.orgId() + "%00",
                front.orgId().toUpperCase(Locale.ROOT), storeless, shut.orgId(), switchedOff.orgId(),
                FakeData.BETA_ORG_ID, FakeData.PLATFORM_ORG_ID));
        absent.add(null);
        final List<Response> misses = new ArrayList<>();
        for (final String orgId : absent) {
            misses.add(resource.storefront(orgId));
            misses.add(resource.product(orgId, shelf.mug().getProductId()));
            misses.add(resource.quote(orgId, cartOf(shelf.mug()), null));
        }
        // An organization this HOST does not answer for: the other store's own site, asked for this one.
        final SiteContext othersHost = TenancyFixtures.siteOf(other.orgId()).forApiClient();
        misses.add(onSite(othersHost, () -> resource.storefront(front.orgId())));
        misses.add(onSite(othersHost, () -> resource.product(front.orgId(), shelf.mug().getProductId())));
        misses.add(onSite(othersHost, () -> resource.quote(front.orgId(), cartOf(shelf.mug()), null)));
        // A product that is not there, and each one that is not for everyone, by id and by slug.
        misses.add(resource.product(front.orgId(), StoreIds.newId()));
        misses.add(resource.product(front.orgId(), ""));
        misses.add(resource.product(front.orgId(), other.orgId()));
        for (final StoreProduct hidden : shelf.hidden()) {
            misses.add(resource.product(front.orgId(), hidden.getProductId()));
            misses.add(resource.product(front.orgId(), hidden.getSlug()));
        }

        Assert.assertEquals(misses.size(), 61);
        for (final Response miss : misses) {
            Assert.assertEquals(miss.getStatus(), 404);
            Assert.assertEquals(miss.getEntity(), never.getEntity(), "the body must not tell them apart");
            Assert.assertEquals(miss.getHeaders().keySet(), never.getHeaders().keySet());
            Assert.assertEquals(miss.getHeaders(), never.getHeaders());
            Assert.assertEquals(miss.getMediaType(), never.getMediaType());
        }
    }

    /** The store that is there is found: the misses above are not this class failing to find anything at all. */
    @Test
    public void theOtherOpenStoreAnswersForItselfAlone() {
        final StorefrontDto dto = storefront(other.orgId());

        Assert.assertEquals(dto.orgId(), other.orgId());
        Assert.assertEquals(dto.name(), "Other Store");
        final List<String> frontIds = storefront(front.orgId()).products().stream().map(StoreProductDto::productId)
                .toList();
        Assert.assertTrue(dto.products().stream().noneMatch(product -> frontIds.contains(product.productId())));
        Assert.assertEquals(quote(other.orgId(), cartOf(shelf.mug()), null).lines().get(0).problems().get(0).code(),
                "UNKNOWN_ITEM", "another organization's variant is no item of this store");
    }

    // ------------------------------------------------------------------ an organization's own host

    @Test
    public void aHostAnswersOnlyForTheOrganizationsItReaches() {
        final SiteContext ownHost = TenancyFixtures.siteOf(front.orgId()).forApiClient();
        final SiteContext sharedHost = SiteContext.shared("shared.example.test").forApiClient();
        final SiteContext homeHost = SiteContext.marketing("home.example.test").forApiClient();

        Assert.assertEquals(onSite(ownHost, () -> resource.storefront(front.orgId())).getStatus(), 200);
        Assert.assertEquals(onSite(ownHost, () -> resource.storefront(other.orgId())).getStatus(), 404,
                "an organization's own host never answers for another organization's store");
        Assert.assertEquals(onSite(ownHost, () -> resource.storefront(FakeData.CFPW_ORG_ID)).getStatus(), 404);
        // A shared host reaches an organization with no site of its own, and never one that has its own.
        Assert.assertEquals(onSite(sharedHost, () -> resource.storefront(front.orgId())).getStatus(), 200);
        Assert.assertEquals(onSite(sharedHost, () -> resource.storefront(FakeData.CFPW_ORG_ID)).getStatus(), 200);
        Assert.assertEquals(onSite(sharedHost, () -> resource.storefront(FakeData.ACME_ORG_ID)).getStatus(), 404,
                "Acme has its own site: its store is not served on a shared host");
        final SiteContext acmeHost = TenancyFixtures.siteOf(FakeData.ACME_ORG_ID).forApiClient();
        Assert.assertEquals(onSite(acmeHost, () -> resource.storefront(FakeData.ACME_ORG_ID)).getStatus(), 200);
        Assert.assertEquals(onSite(acmeHost, () -> resource.storefront(FakeData.CFPW_ORG_ID)).getStatus(), 404);
        Assert.assertEquals(onSite(acmeHost, () -> resource.quote(FakeData.CFPW_ORG_ID, "v1|"
                + FakeStore.ROSARY_VARIANT_ID + ":1", null)).getStatus(), 404);
        // The home site, where the apps call the API, reaches every organization: each still by its own id.
        Assert.assertEquals(onSite(homeHost, () -> resource.storefront(front.orgId())).getStatus(), 200);
        Assert.assertEquals(onSite(homeHost, () -> resource.storefront(FakeData.ACME_ORG_ID)).getStatus(), 200);
    }

    // ------------------------------------------------------------------ nobody is asking

    /** A valid session changes NOTHING here: the traveler the trip gear is for is shown the anonymous shelf. */
    @Test
    public void aSignedInCallerGetsExactlyTheAnonymousAnswer() {
        final String cart = cartOf(shelf.mug(), shelf.gear(), shelf.members());
        final StorefrontDto anonymousShelf = storefront(front.orgId());
        final StoreQuoteDto anonymousQuote = quote(front.orgId(), cart, null);

        for (final boolean siteAdmin : new boolean[] {false, true}) {
            if (siteAdmin) {
                signedInAsSiteAdmin(front.admin().getId());
            } else {
                signedInAs(shelf.traveler().getId());
            }
            Mockito.when(request.getSession(false)).thenReturn(session);
            Mockito.clearInvocations(request, session);
            resource = resource(new StorefrontResource());

            Assert.assertEquals(storefront(front.orgId()), anonymousShelf);
            Assert.assertEquals(quote(front.orgId(), cart, null), anonymousQuote);
            Assert.assertEquals(resource.product(front.orgId(), shelf.gear().getProductId()).getStatus(), 404,
                    "the trip's own traveler is told nothing of the trip gear here");
            Assert.assertEquals(resource.product(front.orgId(), shelf.members().getProductId()).getStatus(), 404);
            Assert.assertEquals(resource.storefront(shut.orgId()).getStatus(), 404);
            Mockito.verify(request, Mockito.never()).getSession();
            Mockito.verify(request, Mockito.never()).getSession(ArgumentMatchers.anyBoolean());
            Mockito.verify(request, Mockito.never()).getAttribute(ArgumentMatchers.anyString());
            Mockito.verify(request, Mockito.never()).getCookies();
            Mockito.verifyNoInteractions(session);
        }
    }

    /**
     * The application's own resource is built on a caller source that THROWS: a read that starts to depend on who
     * is calling fails at once instead of quietly becoming personal on a publicly cached answer.
     */
    @Test
    public void theResourcesOwnStoreGateCannotBeAskedWhoIsCalling() throws ReflectiveOperationException {
        final Field gate = StorefrontResource.class.getDeclaredField("access");
        gate.setAccessible(true);
        final StoreAccess access = (StoreAccess) gate.get(new StorefrontResource());

        Assert.assertTrue(access.isOpen(front.orgId()), "what the storefront asks needs no caller");
        Assert.assertEquals(Assert.expectThrows(IllegalStateException.class,
                () -> access.canManageStore(front.orgId())).getMessage(),
                "The anonymous storefront never asks who is calling");
        Assert.expectThrows(IllegalStateException.class, () -> access.viewer(front.orgId()));
    }

    /** The acceptance line: an anonymous visit creates no server session and sets no cookie. */
    @Test
    public void anAnonymousCallTouchesNoSessionAndSetsNoCookie() {
        final List<Response> answers = List.of(resource.storefront(front.orgId()),
                resource.product(front.orgId(), shelf.mug().getProductId()),
                resource.quote(front.orgId(), cartOf(shelf.mug()), null),
                resource.storefront(shut.orgId()),
                resource.product(front.orgId(), shelf.gear().getProductId()));

        Mockito.verify(request, Mockito.never()).getSession();
        Mockito.verify(request, Mockito.never()).getSession(ArgumentMatchers.anyBoolean());
        Mockito.verify(request, Mockito.never()).getCookies();
        Mockito.verifyNoInteractions(response);
        for (final Response answer : answers) {
            Assert.assertNull(answer.getHeaderString("Set-Cookie"));
            Assert.assertTrue(answer.getCookies().isEmpty());
        }
    }

    /**
     * The filters stand aside only for requests {@code SessionlessPaths} recognizes. One that reached this
     * resource some other way had its session handled as on any API path, so it gets the miss, never a public,
     * cacheable answer.
     */
    @Test
    public void aRequestTheSessionlessRuleDidNotRecognizeIsTheMiss() {
        final Response never = resource.storefront(UUID.randomUUID().toString());
        for (final String elsewhere : new String[] {"/api/store/" + front.orgId(), "/api/storefronts/x",
                "/api/trips/storefront"}) {
            Mockito.when(request.getRequestURI()).thenReturn(elsewhere);
            for (final Response refused : List.of(resource.storefront(front.orgId()),
                    resource.product(front.orgId(), shelf.mug().getProductId()),
                    resource.quote(front.orgId(), cartOf(shelf.mug()), null))) {
                Assert.assertEquals(refused.getStatus(), 404, elsewhere);
                Assert.assertEquals(refused.getEntity(), never.getEntity());
                Assert.assertEquals(refused.getHeaders(), never.getHeaders());
            }
        }
        Mockito.when(request.getRequestURI()).thenReturn("/api/storefront;x/" + front.orgId());
        Assert.assertEquals(resource.storefront(front.orgId()).getStatus(), 200, "a path parameter is still it");
    }

    // ------------------------------------------------------------------ the rate limit

    @Test
    public void theRequestPastTheStoresOwnLimitInAWindowIsRefused() {
        final ConfigCommands config = new ConfigCommands();
        final String address = "192.0.2." + (1 + ADDRESSES.incrementAndGet() % 250);
        Mockito.when(request.getRemoteAddr()).thenReturn(address);
        try {
            // An hour's window, so the count cannot turn over between two lines of this test.
            Assert.assertTrue(config.saveKnown(Map.of(KnownSettings.STORE_RATE_LIMIT.getName(), "3",
                    KnownSettings.STORE_RATE_WINDOW_SECONDS.getName(), "3600"), "test"));
            Assert.assertEquals(resource.storefront(front.orgId()).getStatus(), 200);
            Assert.assertEquals(resource.product(front.orgId(), shelf.mug().getProductId()).getStatus(), 200);
            Assert.assertEquals(resource.quote(front.orgId(), cartOf(shelf.mug()), null).getStatus(), 200,
                    "the three endpoints share one count");

            for (final Response refused : List.of(resource.storefront(front.orgId()),
                    resource.product(front.orgId(), shelf.mug().getProductId()),
                    resource.quote(front.orgId(), "garbage", null),
                    resource.storefront(shut.orgId()), resource.storefront("no-such-organization"))) {
                assertError(refused, 429, ApiErrors.RATE_LIMITED);
                final int retryAfter = Integer.parseInt(refused.getHeaderString("Retry-After"));
                Assert.assertTrue(retryAfter >= 1 && retryAfter <= 3600, "seconds until the window turns");
                Assert.assertEquals(refused.getHeaderString("Cache-Control"), "no-store");
            }
            Mockito.when(request.getRemoteAddr()).thenReturn("192.0.2.251");
            Assert.assertEquals(resource.storefront(front.orgId()).getStatus(), 200, "another address is not held");
            // Its own count: an address refused here has spent nothing of its Discover allowance.
            Assert.assertTrue(new PublicRateLimiter().check(address, Instant.now()).allowed());
            Assert.assertFalse(PublicRateLimiter.forStorefront().check(address, Instant.now()).allowed());
        } finally {
            config.saveKnown(Map.of(KnownSettings.STORE_RATE_LIMIT.getName(), "",
                    KnownSettings.STORE_RATE_WINDOW_SECONDS.getName(), ""), "test");
        }
        Assert.assertEquals(config.getInt(KnownSettings.STORE_RATE_LIMIT), 120, "the shipped default is generous");
        Assert.assertEquals(config.getInt(KnownSettings.STORE_RATE_WINDOW_SECONDS), 60);
    }

    // ------------------------------------------------------------------ media type and language

    @Test
    public void anAnswerEchoesTheVersionAskedForAndVariesOnLanguage() {
        final Response plain = resource.storefront(front.orgId());
        assertPlainJsonType(plain);
        Assert.assertEquals(plain.getHeaderString("Vary"), "Accept, Accept-Language");
        Assert.assertEquals(plain.getHeaderString("Cache-Control"), "public, max-age=60");
        assertPlainJsonType(resource.storefront(shut.orgId()));

        accepting(ApiMediaTypes.STORE_V1);
        resource = resource(new StorefrontResource());
        assertVersionedType(resource.storefront(front.orgId()), ApiMediaTypes.STORE_V1);
        assertVersionedType(resource.product(front.orgId(), shelf.mug().getProductId()), ApiMediaTypes.STORE_V1);
        assertVersionedType(resource.quote(front.orgId(), "", null), ApiMediaTypes.STORE_V1);
        assertVersionedType(resource.storefront(shut.orgId()), ApiMediaTypes.STORE_V1);
        Assert.assertEquals(new StorefrontResource().versionedType(), ApiMediaTypes.STORE_V1);
    }

    @Test
    public void aReaderIsAnsweredInTheirLanguageAndToldWhichItWas() {
        final SiteContext host = SiteContext.shared("shared.example.test").forApiClient();
        final Locale spanish = Locale.forLanguageTag("es");
        final Locale croatian = Locale.forLanguageTag("hr");

        final StoreQuoteDto dto = onSite(host, spanish, () -> quote(front.orgId(), cartOf(shelf.members()), null));
        Assert.assertEquals(dto.lines().get(0).problems().get(0).message(),
                "Este artículo es solo para quienes han iniciado sesión o para los viajeros de un viaje.");
        Assert.assertEquals(dto.lines().get(0).problems().get(0).code(), "NOT_VISIBLE", "a code never changes");
        Assert.assertEquals(onSite(host, spanish, () -> resource.storefront(shut.orgId())).getEntity(),
                Map.of("error", "NOT_FOUND", "message", "No encontrado."));
        Assert.assertEquals(onSite(host, croatian, () -> resource.storefront(shut.orgId())).getEntity(),
                Map.of("error", "NOT_FOUND", "message", "Nije pronađeno."));
        // The stored text is the organization's own and is not translated.
        Assert.assertEquals(onSite(host, spanish, () -> storefront(front.orgId())).name(), "Front Store");
        Assert.assertEquals(onSite(host, spanish, StorefrontResourceTest::contentLanguage), "es");
        Assert.assertEquals(onSite(host, croatian, StorefrontResourceTest::contentLanguage), "hr");
        Assert.assertEquals(contentLanguage(), "en");
    }

    /** What the API's response filter stamps on an answer made in the current request's language. */
    private static String contentLanguage() {
        final MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        final ContainerResponseContext stamped = Mockito.mock(ContainerResponseContext.class);
        Mockito.when(stamped.getHeaders()).thenReturn(headers);
        new ContentLanguageFilter().filter(Mockito.mock(ContainerRequestContext.class), stamped);
        return String.valueOf(headers.getFirst("Content-Language"));
    }
}
