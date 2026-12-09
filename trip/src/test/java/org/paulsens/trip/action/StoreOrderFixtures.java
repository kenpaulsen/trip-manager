package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.WaiverVersion;
import org.paulsens.trip.model.store.OrderAcceptance;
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
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;

/**
 * Stores, their staff and their orders for the tests of the staff side of the store (the order list, the reports,
 * both REST resources, the tenancy walk). Every store here belongs to an organization of the test's OWN: orders are
 * never deleted and the suite shares one DAO, so a test that counts or pages the orders of a seeded organization
 * would also count whatever another class sold there.
 *
 * <p>Everything is written through the real switch, the real grant path and the DAO, so the gates under test are
 * the genuine ones.
 */
public final class StoreOrderFixtures {

    /** The combined rate of {@link #TEXAS}: 8.25%, as State 6.25 and Local 2.00. */
    public static final int TEXAS_PPM = 82_500;
    /** The rate of {@link #PENNSYLVANIA}: 6%, with no levels. */
    public static final int PENNSYLVANIA_PPM = 60_000;
    public static final String TEXAS_LABEL = "Texas state and local sales tax";
    public static final String PENNSYLVANIA_LABEL = "Pennsylvania sales tax";
    /**
     * Written into every field an anonymous or cross-tenant answer must never carry (a SKU, a notify address, an
     * account name, a hidden product's title): a test serializes the answer and looks for it.
     */
    public static final String SENTINEL = "SENTINEL";
    /** The one category of an open shop that holds a product everyone may buy. */
    public static final String GIFTS = "Gifts";
    /** A category holding only a signed-in product: listing it would say that such a product exists. */
    public static final String MEMBERS_ONLY = "Members";

    private StoreOrderFixtures() {
    }

    /**
     * A store of the test's own.
     *
     * @param orgId its organization.
     * @param admin a member holding Store Admin there.
     * @param zone  the store's zone.
     */
    public record Shop(String orgId, Person admin, ZoneId zone) {

        /** The store's admin as a signed-in caller holding the stored grant. */
        public Caller staff() {
            return TenancyFixtures.callerFor(admin);
        }
    }

    // ------------------------------------------------------------------ stores

    /**
     * A new organization whose store is AVAILABLE and closed (its own switch is off, and it has no processor): all a
     * staff page needs. Its one member holds Store Admin.
     */
    public static Shop shop(final String tag, final String zone) {
        return shopWith(tag, zone, false);
    }

    /**
     * {@link #shop} switched on: an OPEN store paid through a FAKE processor, collecting tax at its one open pickup
     * location ({@link #texasLocation}, id {@link #pickupId}); it also holds a retired location.
     */
    public static Shop openShop(final String tag, final String zone) {
        return shopWith(tag, zone, true);
    }

    private static Shop shopWith(final String tag, final String zone, final boolean open) {
        final Person admin = TenancyFixtures.savedPerson(tag + "Staff");
        final Organization org = TenancyFixtures.org(tag, admin);
        final String orgId = org.getId().getValue();
        makeAvailable(orgId, true);
        final StoreSettings settings = StoreSettings.builder()
                .orgId(orgId)
                .enabled(open)
                .name(tag + " Store")
                .timeZone(zone)
                .categories(List.of(GIFTS, MEMBERS_ONLY, "Backroom"))
                .collectsTax(open)
                .taxMode(open ? TaxMode.MANUAL : TaxMode.NONE)
                .pickupLocations(open ? List.of(texasLocation(pickupId(tag)), retiredLocation()) : List.of())
                .processorConfigId(open ? fakeProcessor(orgId, admin.getId()) : null)
                .notifyEmails(List.of(SENTINEL + "-notify@example.com"))
                .accounts(StoreAccounts.builder().clearing(SENTINEL + " Clearing").build())
                .updatedBy(admin.getId())
                .updated(LocalDateTime.now())
                .build();
        settings.setSellerAddress("100 Example Street\nSpringfield, TX 75000");
        saveSettings(settings);
        grant(orgId, admin, PrivilegeCommands.STORE_ADMIN);
        return new Shop(orgId, admin, ZoneId.of(zone));
    }

    /** The id of an open shop's one open pickup location. */
    public static String pickupId(final String tag) {
        return "PK" + tag.toUpperCase(Locale.ROOT);
    }

    private static PickupLocation retiredLocation() {
        return PickupLocation.builder().id("PKRETIRED1").name(SENTINEL + " Old Hall").address("1 Closed Road")
                .jurisdictionLabel("Old county tax").ratePpm(70_000).retired(true).build();
    }

    /** The site administrator's switch, through the real door. */
    public static void makeAvailable(final String orgId, final boolean on) {
        Assert.assertTrue(new StoreAccess(TenancyFixtures::siteAdminCaller).setStoreAvailable(orgId, on),
                "test setup: the store switch of " + orgId);
    }

    /** An org-scoped privilege for a MEMBER of the organization, through the real grant path. */
    public static void grant(final String orgId, final Person person, final String base) {
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(orgId, person.getId(), base),
                "test setup: grant " + base + " at " + orgId);
    }

    /** A new saved member of the organization, holding nothing. */
    public static Person member(final String orgId, final String tag) {
        final Person person = TenancyFixtures.savedPerson(tag);
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().addMember(orgId, person.getId()));
        return person;
    }

    /**
     * Everyone who is close to a store and still may NOT manage it, by what they are: a holder of the items grant
     * alone, the organization's admin without the store grant, a reader of its finances, a plain member, the
     * admin of {@code neighbor}'s store, and nobody at all. Each is a saved member with exactly that standing.
     */
    public static Map<String, Supplier<Caller>> outsiders(final Shop shop, final Shop neighbor) {
        final Person itemsOnly = member(shop.orgId(), "Items");
        grant(shop.orgId(), itemsOnly, PrivilegeCommands.STORE_ITEMS);
        final Person orgAdmin = member(shop.orgId(), "OrgAdmin");
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().setOrgAdmin(shop.orgId(), orgAdmin.getId(), true));
        final Person finance = member(shop.orgId(), "Finance");
        grant(shop.orgId(), finance, PrivilegeCommands.VIEW_FINANCES);
        final Person plain = member(shop.orgId(), "Plain");
        final Map<String, Supplier<Caller>> outsiders = new LinkedHashMap<>();
        outsiders.put("the items grant", () -> TenancyFixtures.callerFor(itemsOnly));
        outsiders.put("the organization's admin", () -> TenancyFixtures.callerFor(orgAdmin));
        outsiders.put("a finance viewer", () -> TenancyFixtures.callerFor(finance));
        outsiders.put("a member", () -> TenancyFixtures.callerFor(plain));
        outsiders.put("another store's admin", neighbor::staff);
        outsiders.put("nobody", StoreOrderFixtures::nobody);
        return outsiders;
    }

    private static Caller nobody() {
        return new Caller(null, false, AuditActor.system(), new PrivilegeCommands());
    }

    /**
     * Publishes the store's Terms of Sale and Refund Policy (version 1 of each), as a checkout requires: a buyer
     * assents to both as published at that moment.
     */
    public static void publishPolicies(final Shop shop) {
        for (final AdminDocKind kind : List.of(AdminDocKind.STORE_TERMS, AdminDocKind.STORE_REFUND)) {
            final String body = "<p>" + kind + " of " + shop.orgId() + "</p>";
            final LocalDateTime when = LocalDateTime.now().minusDays(1);
            try {
                Assert.assertTrue(DAO.getInstance().saveWaiverDocument(WaiverDocument.builder()
                        .id(UUID.randomUUID().toString())
                        .orgId(shop.orgId())
                        .title(kind.name())
                        .kind(kind)
                        .createdBy(shop.admin().getId())
                        .created(when)
                        .versions(List.of(WaiverVersion.builder().number(1).title(kind.name()).bodyHtml(body)
                                .sha256(WaiverHtml.sha256(body)).publishedBy(shop.admin().getId()).publishedAt(when)
                                .build()))
                        .build()), "test setup: policy " + kind);
            } catch (final IOException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    /** Saves settings as a versioned put, failing the test when refused. */
    public static StoreSettings saveSettings(final StoreSettings settings) {
        try {
            Assert.assertTrue(DAO.getInstance().saveStoreSettings(settings), "test setup: store settings");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return settings;
    }

    /** The store's settings as the table holds them now. */
    public static StoreSettings settingsOf(final String orgId) {
        return DAO.getInstance().getStoreSettings(orgId, Cached.NO).orElseThrow();
    }

    private static String fakeProcessor(final String orgId, final Person.Id by) {
        final String id = UUID.randomUUID().toString();
        try {
            Assert.assertTrue(DAO.getInstance().savePaymentProcessorConfig(PaymentProcessorConfig.builder()
                    .id(PaymentProcessorConfig.Id.from(id))
                    .orgId(Organization.Id.from(orgId))
                    .label("Test Processor")
                    .type(ProcessorType.FAKE)
                    .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX)
                    .enabled(true)
                    .publicConfig(Map.of())
                    .createdBy(by)
                    .created(LocalDateTime.now())
                    .build()));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return id;
    }

    // ------------------------------------------------------------------ pickup locations

    /** A location taxed at 8.25% in two levels, every category at its default. */
    public static PickupLocation texasLocation(final String id) {
        return PickupLocation.builder()
                .id(id)
                .name("Parish Hall Welcome Desk")
                .address("100 Example Street\nSpringfield, TX 75000")
                .instructions("Sundays after the service.")
                .jurisdictionLabel(TEXAS_LABEL)
                .ratePpm(TEXAS_PPM)
                .levels(List.of(new TaxLevel("State", 62_500), new TaxLevel("Local", 20_000)))
                .build();
    }

    /** The snapshot an order keeps of {@link #texasLocation}. */
    public static PickupSnapshot texas() {
        return PickupSnapshot.of(texasLocation("PKTEXAS001"));
    }

    /** A location taxed at 6% with no levels, where clothing is exempt by the location's own override. */
    public static PickupSnapshot pennsylvania() {
        return PickupSnapshot.of(PickupLocation.builder()
                .id("PKPENN0001")
                .name("Riverside Chapel Office")
                .address("200 Sample Avenue\nRiverton, PA 19000")
                .instructions("Weekdays, 9 to 5.")
                .jurisdictionLabel(PENNSYLVANIA_LABEL)
                .ratePpm(PENNSYLVANIA_PPM)
                .taxableOverrides(Map.of(TaxCategory.CLOTHING, Boolean.FALSE))
                .build());
    }

    // ------------------------------------------------------------------ products

    /**
     * One product of every kind a storefront must tell apart.
     *
     * @param mug       ACTIVE, for everyone, one variant: the plain case.
     * @param candle    ACTIVE, for everyone, featured, with pictures, two options and one variant NOT sold.
     * @param members   ACTIVE, for signed-in people only.
     * @param gear      ACTIVE, for the travelers of {@code trip} only.
     * @param draft     never offered.
     * @param archived  once sold, no longer.
     * @param unsold    ACTIVE and for everyone, but with no variant on sale: no catalog lists it.
     * @param trip      a trip of the shop's organization.
     * @param traveler  a member on that trip's roster.
     */
    public record Shelf(StoreProduct mug, StoreProduct candle, StoreProduct members, StoreProduct gear,
            StoreProduct draft, StoreProduct archived, StoreProduct unsold, Trip trip, Person traveler) {

        /** Every product an anonymous visitor must be told NOTHING about. */
        public List<StoreProduct> hidden() {
            return List.of(members, gear, draft, archived, unsold);
        }
    }

    /** Stocks {@code shop} with a {@link Shelf}. Every hidden product's title holds {@link #SENTINEL}. */
    public static Shelf shelf(final Shop shop) {
        final String orgId = shop.orgId();
        final Person traveler = TenancyFixtures.savedPerson("Traveler");
        final Organization org = DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.NO)
                .orElseThrow();
        final Trip trip = TenancyFixtures.tripOwnedBy(org, traveler);
        final StoreProduct mug = saved(base(orgId, "Travel Mug").category(GIFTS).sortOrder(2)
                .variants(List.of(variant(1500L, true))).build());
        final StoreProduct candle = saved(base(orgId, "Beeswax Candle").category(GIFTS).sortOrder(5).featured(true)
                .subtitle("Hand poured").finalSale(true).pickupNote("Wrapped at the desk").maxPerOrder(4)
                .availableUntil(LocalDateTime.now().plusMonths(2).withNano(0))
                .pictures(List.of(new TripPicture("storePictures/" + orgId + "/candle/1700000000000", "A candle", 1920,
                        1920, "#f4e2b0")))
                .options(List.of(ProductOption.builder().name("Size").values(List.of("Small", "Large"))
                        .swatches(Map.of("Small", "#fff8e1")).build()))
                .variants(List.of(
                        StoreVariant.builder().variantId(StoreIds.newId()).optionValues(List.of("Small"))
                                .priceCents(900L).compareAtCents(1200L).pictureIndex(0).sku(SENTINEL + "-sku-small")
                                .barcode(SENTINEL + "-barcode").weightGrams(321).build(),
                        StoreVariant.builder().variantId(StoreIds.newId()).optionValues(List.of("Large"))
                                .priceCents(1600L).sku(SENTINEL + "-sku-large").active(false).build()))
                .build());
        final StoreProduct members = saved(base(orgId, SENTINEL + " Members Tee").category(MEMBERS_ONLY)
                .visibility(ProductVisibility.SIGNED_IN).variants(List.of(variant(2100L, true))).build());
        final StoreProduct gear = saved(base(orgId, SENTINEL + " Trip Gear Cap").category(GIFTS)
                .visibility(ProductVisibility.TRAVELERS).tripIds(List.of(trip.getId()))
                .variants(List.of(variant(2200L, true))).build());
        final StoreProduct draft = saved(base(orgId, SENTINEL + " Draft Scarf").category(GIFTS)
                .status(ProductStatus.DRAFT).variants(List.of(variant(2300L, true))).build());
        final StoreProduct archived = saved(base(orgId, SENTINEL + " Archived Pin").category(GIFTS)
                .status(ProductStatus.ARCHIVED).variants(List.of(variant(2400L, true))).build());
        final StoreProduct unsold = saved(base(orgId, SENTINEL + " Unsold Poster").category(GIFTS)
                .variants(List.of(variant(2500L, false))).build());
        return new Shelf(mug, candle, members, gear, draft, archived, unsold, trip, traveler);
    }

    /** What every fixture product shares: ACTIVE, for everyone, and stamped with what must never leave. */
    private static StoreProduct.StoreProductBuilder base(final String orgId, final String title) {
        return StoreProduct.builder()
                .orgId(orgId)
                .productId(StoreIds.newId())
                .title(title)
                .descriptionHtml("<p>" + title + "</p><script>alert('" + SENTINEL + "')</script>")
                .status(ProductStatus.ACTIVE)
                .visibility(ProductVisibility.EVERYONE)
                .taxCategory(TaxCategory.GENERAL)
                .tags(List.of(SENTINEL + "-tag"))
                .slug(title.toLowerCase(Locale.ROOT).replace(' ', '-'))
                .createdBy(Person.Id.from(SENTINEL + "-creator"))
                .created(LocalDateTime.now())
                .updated(LocalDateTime.now());
    }

    private static StoreVariant variant(final long priceCents, final boolean active) {
        return StoreVariant.builder().variantId(StoreIds.newId()).priceCents(priceCents)
                .sku(SENTINEL + "-sku-" + TestPeople.unique()).active(active).build();
    }

    public static StoreProduct saved(final StoreProduct product) {
        try {
            Assert.assertTrue(DAO.getInstance().saveStoreProduct(product), "test setup: product");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return product;
    }

    // ------------------------------------------------------------------ order lines

    /**
     * A TAXED line: the whole line is taxable at {@code ratePpm} and owes {@code taxCents} (the caller's own
     * figure: an order stores its tax, nothing here works it out).
     *
     * @param options option name, value, name, value... in the product's option order.
     */
    public static OrderLine taxed(final String productId, final String title, final TaxCategory category,
            final long unitCents, final int quantity, final int ratePpm, final long taxCents,
            final String... options) {
        return OrderLine.builder().productId(productId).variantId("V" + productId).title(title)
                .options(optionsOf(options)).sku("SKU-" + productId).category("Store").unitCents(unitCents)
                .quantity(quantity).taxCategory(category).taxableCents(unitCents * quantity).ratePpm(ratePpm)
                .taxCents(taxCents).build();
    }

    /** A line no tax was collected on, for {@code reason} (a {@code TaxResult} code). */
    public static OrderLine exempt(final String productId, final String title, final TaxCategory category,
            final long unitCents, final int quantity, final String reason, final String... options) {
        return OrderLine.builder().productId(productId).variantId("V" + productId).title(title)
                .options(optionsOf(options)).sku("SKU-" + productId).category("Store").unitCents(unitCents)
                .quantity(quantity).taxCategory(category).exemptCents(unitCents * quantity).exemptReason(reason)
                .build();
    }

    private static Map<String, String> optionsOf(final String... pairs) {
        final Map<String, String> options = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            options.put(pairs[i], pairs[i + 1]);
        }
        return options;
    }

    // ------------------------------------------------------------------ orders

    /**
     * An order placed at {@code createdAtUtc}, NOT saved: its totals are its lines added up, its id and number are
     * the real ones for that instant ({@code StoreIds}), and it carries the assent and seller snapshot a paid order
     * has, so "nothing else changed" has something to compare.
     */
    public static StoreOrder order(final String orgId, final ZoneId zone, final LocalDateTime createdAtUtc,
            final Person.Id buyerId, final String buyerName, final String buyerEmail, final PickupSnapshot pickup,
            final TaxMode taxMode, final OrderLine... lines) {
        final String paymentId = "pay-" + UUID.randomUUID();
        final long subtotal = List.of(lines).stream().mapToLong(OrderLine::getLineCents).sum();
        final long tax = List.of(lines).stream().mapToLong(OrderLine::getTaxCents).sum();
        return StoreOrder.builder()
                .orderId(StoreIds.orderId(createdAtUtc, paymentId))
                .orderNumber(StoreIds.orderNumber(createdAtUtc, zone, paymentId))
                .paymentId(paymentId)
                .orgId(orgId)
                .buyerId(buyerId)
                .buyerName(buyerName)
                .buyerEmail(buyerEmail)
                .sellerName("Demo Seller")
                .sellerAddress("100 Example Street\nSpringfield, TX 75000")
                .sellerEmail("seller@example.com")
                .lines(List.of(lines))
                .pickup(pickup)
                .subtotalCents(subtotal)
                .taxCents(tax)
                .totalCents(subtotal + tax)
                .taxMode(taxMode)
                .acceptance(OrderAcceptance.builder().termsDocId("terms-doc").termsVersion(2)
                        .termsSha256("sha-terms").refundDocId("refund-doc").refundVersion(1)
                        .refundSha256("sha-refund").acceptedAt(createdAtUtc.minusMinutes(1)).ip("203.0.113.9")
                        .userAgent("TestBrowser/1.0").build())
                .status(OrderStatus.NEW)
                .createdAt(createdAtUtc)
                .build();
    }

    /** A one-line untaxed order of a store that collects nothing: all a list or a gate test needs. */
    public static StoreOrder simpleOrder(final Shop shop, final LocalDateTime createdAtUtc, final Person.Id buyerId,
            final String buyerName, final String buyerEmail) {
        return order(shop.orgId(), shop.zone(), createdAtUtc, buyerId, buyerName, buyerEmail, null, TaxMode.NONE,
                exempt("PRDMUG0001", "Travel Mug", TaxCategory.GENERAL, 1500L, 1, "NOT_COLLECTED"));
    }

    /** {@code order} refunded {@code cents} (of which {@code taxCents} tax) at {@code atUtc}, with the status. */
    public static StoreOrder refunded(final StoreOrder order, final LocalDateTime atUtc, final long cents,
            final long taxCents) {
        order.setRefundedCents(order.getRefundedCents() + cents);
        order.setRefundedTaxCents(order.getRefundedTaxCents() + taxCents);
        order.addRefund(atUtc, cents, taxCents);
        order.setStatus(order.getRefundedCents() >= order.getTotalCents() ? OrderStatus.REFUNDED
                : OrderStatus.PARTIALLY_REFUNDED);
        return order;
    }

    /** Writes a new order row, failing the test when it already existed. Returns it at its stored version. */
    public static StoreOrder create(final StoreOrder order) {
        try {
            Assert.assertTrue(DAO.getInstance().createStoreOrder(order), "test setup: order " + order.getOrderId());
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return order;
    }

    /** The order as the table holds it now. */
    public static StoreOrder stored(final StoreOrder order) {
        return DAO.getInstance().getStoreOrder(order.getOrgId(), order.getOrderId()).orElseThrow();
    }
}
