package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.OrgCommands;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.action.StoreAccess;
import org.paulsens.trip.action.WaiverHtml;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.WaiverVersion;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;

/**
 * The local-mode stores ({@code docs/store.md}, "Local data"), seeded with the organizations by {@link FakeData}
 * and written through the real switch, the real grant path and the DAO, so the seeds exercise what the pages do.
 *
 * <ul>
 *   <li><b>CFPW</b>: the store is available and OPEN ("CFPW Store"), collects tax at one pickup location (8.25%),
 *       has its Terms of Sale and Refund policy published, and sells four products: the Pilgrim Hoodie (two
 *       options, a sale price, one combination not sold, an order-by date three months out, a final sale), the
 *       Olive Wood Rosary and the Trip Journal (one variant each), and the Spring Demo Trip T-Shirt (trip gear,
 *       for that trip's travelers only). Ken (user2) is its Store Admin and Trinity (user4) holds Store Items.</li>
 *   <li><b>Acme</b>: available and open with one product and NO tax; Kevin (user3), its org admin, is its Store
 *       Admin. Acme's allow-list leaves the store bases out, as every allow-list does, and the grant still
 *       stands: the feature alone decides. Its store names its processor, since Acme has no payment default.</li>
 *   <li>Every other organization (Beta, Gamma, the platform, the external one) has no store: the fixture for
 *       "not available" (the 404, no menu row, no chip on the People page).</li>
 * </ul>
 *
 * <p>Ids are fixed and have the shape of {@code StoreIds.newId()}, so a browser test names a product, a variant
 * or a cart line across re-seeds. No picture is seeded: a product without one is a designed state.
 */
public final class FakeStore {

    public static final String CFPW_PICKUP_ID = "PKCFPW0001";
    public static final String ACME_PICKUP_ID = "PKACME0001";

    public static final String HOODIE_ID = "PRDHDY0001";
    public static final String ROSARY_ID = "PRDRSY0001";
    public static final String JOURNAL_ID = "PRDJRN0001";
    public static final String TRIP_SHIRT_ID = "PRDTEE0001";
    public static final String ACME_BOTTLE_ID = "PRDACM0001";

    /** The hoodie in Medium, Navy: on sale, buyable. */
    public static final String HOODIE_M_NAVY_VARIANT_ID = "VHDY000002";
    /** The hoodie in 2XL, Heather Gray: the one combination the store does not sell. */
    public static final String HOODIE_UNSOLD_VARIANT_ID = "VHDY000010";
    public static final String ROSARY_VARIANT_ID = "VRSY000001";
    public static final String JOURNAL_VARIANT_ID = "VJRN000001";
    /** The trip shirt in Medium. */
    public static final String TRIP_SHIRT_M_VARIANT_ID = "VTEE000002";
    public static final String ACME_BOTTLE_VARIANT_ID = "VACM000001";

    public static final String CFPW_TERMS_DOC_ID = "6f2d8c41-9b7e-4a53-8d10-2e4c7a9b5f36";
    public static final String CFPW_REFUND_DOC_ID = "d1a7e3b9-5c24-4f80-9e6b-7a3f1c8d2e45";

    /** CFPW's combined rate, 8.25% (82500 parts per million), as its two levels: State 6.25 and Local 2.00. */
    static final int CFPW_STATE_PPM = 62_500;
    static final int CFPW_LOCAL_PPM = 20_000;

    private static final String CFPW_ZONE = "America/Chicago";
    private static final List<String> SHIRT_SIZES = List.of("S", "M", "L", "XL");
    private static final List<String> HOODIE_SIZES = List.of("S", "M", "L", "XL", "2XL");
    private static final List<String> HOODIE_COLORS = List.of("Navy", "Heather Gray");

    private FakeStore() {
    }

    /**
     * Seeds both stores, once: a store that already has settings is left alone, so a re-seed after a cache
     * clear never undoes what a test or a visitor changed.
     *
     * @param commands the org commands of the seeding site administrator ({@code FakeData.seedAdmin}).
     * @param admin    that administrator's person.
     * @param kevin    Acme's org admin (user3).
     */
    static void seed(final OrgCommands commands, final Person admin, final Person kevin) {
        if (DAO.getInstance().getStoreSettings(FakeData.CFPW_ORG_ID, Cached.NO).isPresent()) {
            return;
        }
        final Person ken = DAO.getInstance().getPersonByEmail(FakeData.localEmail("user2"), Cached.NO);
        final Person trinity = DAO.getInstance().getPersonByEmail(FakeData.localEmail("user4"), Cached.NO);
        if (ken == null || trinity == null) {
            throw new IllegalStateException("Fake store seed: user2/user4 personas are missing");
        }
        final StoreAccess access = new StoreAccess(() -> new Caller(admin.getId(), true, AuditActor.system(),
                new PrivilegeCommands()));
        for (final String orgId : List.of(FakeData.CFPW_ORG_ID, FakeData.ACME_ORG_ID)) {
            if (!access.setStoreAvailable(orgId, true)) {
                throw new IllegalStateException("Fake store seed: could not turn the store on for " + orgId);
            }
        }
        final LocalDateTime now = LocalDateTime.now();
        try {
            saved(DAO.getInstance().saveStoreSettings(cfpwSettings(admin.getId(), now)), "CFPW's settings");
            saved(DAO.getInstance().saveStoreSettings(acmeSettings(kevin.getId(), now)), "Acme's settings");
            for (final StoreProduct product : products(admin.getId(), now)) {
                saved(DAO.getInstance().saveStoreProduct(product), product.getTitle());
            }
            saved(DAO.getInstance().saveWaiverDocument(policy(CFPW_TERMS_DOC_ID, AdminDocKind.STORE_TERMS,
                    "Terms of Sale", TERMS_BODY, admin.getId(), now)), "CFPW's Terms of Sale");
            saved(DAO.getInstance().saveWaiverDocument(policy(CFPW_REFUND_DOC_ID, AdminDocKind.STORE_REFUND,
                    "Refund Policy", REFUND_BODY, admin.getId(), now)), "CFPW's Refund Policy");
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake store seed failed", ex);
        }
        grant(commands, FakeData.CFPW_ORG_ID, ken, PrivilegeCommands.STORE_ADMIN);
        grant(commands, FakeData.CFPW_ORG_ID, trinity, PrivilegeCommands.STORE_ITEMS);
        grant(commands, FakeData.ACME_ORG_ID, kevin, PrivilegeCommands.STORE_ADMIN);
    }

    private static void saved(final Boolean result, final String what) {
        if (!Boolean.TRUE.equals(result)) {
            throw new IllegalStateException("Fake store seed: could not save " + what);
        }
    }

    private static void grant(final OrgCommands commands, final String orgId, final Person person,
            final String base) {
        if (!commands.grantOrgPrivilege(orgId, person.getId(), base)) {
            throw new IllegalStateException("Fake store seed: could not grant " + base + "@" + orgId);
        }
    }

    // ------------------------------------------------------------------ settings

    private static StoreSettings cfpwSettings(final Person.Id by, final LocalDateTime now) {
        final StoreSettings settings = StoreSettings.builder()
                .orgId(FakeData.CFPW_ORG_ID)
                .enabled(true)
                .name("CFPW Store")
                .introHtml("<p>Gear for your trip and gifts to bring home. Every order is picked up in person;"
                        + " nothing is shipped.</p>")
                .timeZone(CFPW_ZONE)
                .categories(List.of("Apparel", "Devotional", "Books", "Trip gear"))
                .collectsTax(true)
                .taxMode(TaxMode.MANUAL)
                .pickupLocations(List.of(PickupLocation.builder()
                        .id(CFPW_PICKUP_ID)
                        .name("Parish Hall Welcome Desk")
                        .address("100 Example Street\nSpringfield, TX 75000")
                        .instructions("Sundays after the 10:30 service, or by arrangement.")
                        .jurisdictionLabel("Texas state and local sales tax")
                        .ratePpm(CFPW_STATE_PPM + CFPW_LOCAL_PPM)
                        .levels(List.of(new TaxLevel("State", CFPW_STATE_PPM), new TaxLevel("Local", CFPW_LOCAL_PPM)))
                        .build()))
                .notifyEmails(List.of("store@example.com"))
                .updatedBy(by)
                .updated(now)
                .build();
        // The seller's identity is setter-populated (StoreSettings): the builder does not carry it.
        settings.setSellerAddress("100 Example Street\nSpringfield, TX 75000");
        settings.setSellerEmail("store@example.com");
        settings.setSellerPhone("555-0100");
        return settings;
    }

    private static StoreSettings acmeSettings(final Person.Id by, final LocalDateTime now) {
        final StoreSettings settings = StoreSettings.builder()
                .orgId(FakeData.ACME_ORG_ID)
                .enabled(true)
                .name("Acme Store")
                .pickupLocations(List.of(PickupLocation.builder()
                        .id(ACME_PICKUP_ID)
                        .name("Acme Front Office")
                        .address("200 Sample Avenue\nRiverton, OR 97000")
                        .instructions("Weekdays, 9 to 5.")
                        .build()))
                // Acme has no payment default, so its store names the processor it is paid through.
                .processorConfigId(FakeData.ACME_PROCESSOR_ID)
                .updatedBy(by)
                .updated(now)
                .build();
        settings.setSellerAddress("200 Sample Avenue\nRiverton, OR 97000");
        settings.setSellerEmail("orders@example.org");
        return settings;
    }

    // ------------------------------------------------------------------ products

    private static List<StoreProduct> products(final Person.Id by, final LocalDateTime now) {
        return List.of(hoodie(by, now), rosary(by, now), journal(by, now), tripShirt(by, now), acmeBottle(by, now));
    }

    private static StoreProduct hoodie(final Person.Id by, final LocalDateTime now) {
        final List<StoreVariant> variants = new ArrayList<>();
        for (final String color : HOODIE_COLORS) {
            for (final String size : HOODIE_SIZES) {
                final String id = String.format("VHDY%06d", variants.size() + 1);
                variants.add(StoreVariant.builder()
                        .variantId(id)
                        .optionValues(List.of(size, color))
                        .priceCents(4200L)
                        .compareAtCents(4800L)
                        .sku("HOODIE-" + size + "-" + (color.startsWith("N") ? "NVY" : "GRY"))
                        .active(!HOODIE_UNSOLD_VARIANT_ID.equals(id))
                        .build());
            }
        }
        return base(FakeData.CFPW_ORG_ID, HOODIE_ID, by, now)
                .title("Pilgrim Hoodie")
                .subtitle("Midweight fleece, embroidered crest")
                .descriptionHtml("<p>A warm pullover for early mornings and long flights, with the crest"
                        + " embroidered on the chest.</p><ul><li>80% cotton, 20% polyester</li>"
                        + "<li>Unisex sizing</li></ul>")
                .category("Apparel")
                .tags(List.of("hoodie", "apparel"))
                .taxCategory(TaxCategory.CLOTHING)
                .options(List.of(
                        ProductOption.builder().name("Size").values(HOODIE_SIZES).build(),
                        ProductOption.builder().name("Color").values(HOODIE_COLORS)
                                .swatches(Map.of("Navy", "#1f2a44", "Heather Gray", "#b8bcc4")).build()))
                .variants(variants)
                // Three months out, to the end of that day: the "Order by" state stays ahead of every run.
                .availableUntil(now.plusMonths(3).withHour(23).withMinute(59).withSecond(0).withNano(0))
                .maxPerOrder(10)
                .featured(true)
                .sortOrder(1)
                .slug("pilgrim-hoodie")
                .pickupNote("Handed out at the airport")
                .finalSale(true)
                .build();
    }

    private static StoreProduct rosary(final Person.Id by, final LocalDateTime now) {
        return base(FakeData.CFPW_ORG_ID, ROSARY_ID, by, now)
                .title("Olive Wood Rosary")
                .subtitle("Hand-strung, in a cloth pouch")
                .descriptionHtml("<p>Olive wood beads on a knotted cord, with a small cloth pouch.</p>")
                .category("Devotional")
                .taxCategory(TaxCategory.GENERAL)
                .variants(List.of(StoreVariant.builder().variantId(ROSARY_VARIANT_ID).priceCents(1800L)
                        .sku("ROSARY-OLIVE").build()))
                .sortOrder(2)
                .slug("olive-wood-rosary")
                .build();
    }

    private static StoreProduct journal(final Person.Id by, final LocalDateTime now) {
        return base(FakeData.CFPW_ORG_ID, JOURNAL_ID, by, now)
                .title("Trip Journal")
                .subtitle("Softcover, 120 lined pages")
                .descriptionHtml("<p>A pocket journal with a page for each day and room for notes, sketches and"
                        + " addresses.</p>")
                .category("Books")
                .taxCategory(TaxCategory.BOOK)
                .variants(List.of(StoreVariant.builder().variantId(JOURNAL_VARIANT_ID).priceCents(1495L)
                        .sku("JOURNAL-SC").build()))
                .sortOrder(3)
                .slug("trip-journal")
                .build();
    }

    private static StoreProduct tripShirt(final Person.Id by, final LocalDateTime now) {
        final List<StoreVariant> variants = new ArrayList<>();
        for (final String size : SHIRT_SIZES) {
            variants.add(StoreVariant.builder()
                    .variantId(String.format("VTEE%06d", variants.size() + 1))
                    .optionValues(List.of(size))
                    .priceCents(2000L)
                    .sku("TEE-SPRING-" + size)
                    .build());
        }
        return base(FakeData.CFPW_ORG_ID, TRIP_SHIRT_ID, by, now)
                .title("Spring Demo Trip T-Shirt")
                .subtitle("For the travelers of the Spring Demo trip")
                .descriptionHtml("<p>The group shirt for the Spring Demo trip. Wear it on travel days so the group"
                        + " finds each other.</p>")
                .category("Trip gear")
                .taxCategory(TaxCategory.CLOTHING)
                .options(List.of(ProductOption.builder().name("Size").values(SHIRT_SIZES).build()))
                .variants(variants)
                .sortOrder(4)
                .slug("spring-demo-trip-t-shirt")
                .pickupNote("Handed out at the group meeting before departure")
                .tripIds(List.of(FakeData.FAKE_TRIP_ID))
                .visibility(ProductVisibility.TRAVELERS)
                .build();
    }

    private static StoreProduct acmeBottle(final Person.Id by, final LocalDateTime now) {
        return base(FakeData.ACME_ORG_ID, ACME_BOTTLE_ID, by, now)
                .title("Acme Water Bottle")
                .subtitle("Stainless steel, 20 oz")
                .descriptionHtml("<p>A double-walled bottle with the Acme mark.</p>")
                .taxCategory(TaxCategory.GENERAL)
                .variants(List.of(StoreVariant.builder().variantId(ACME_BOTTLE_VARIANT_ID).priceCents(1500L)
                        .sku("BOTTLE-20").build()))
                .sortOrder(1)
                .slug("acme-water-bottle")
                .build();
    }

    /** What every seeded product shares: on sale since a week ago. */
    private static StoreProduct.StoreProductBuilder base(final String orgId, final String productId,
            final Person.Id by, final LocalDateTime now) {
        return StoreProduct.builder()
                .orgId(orgId)
                .productId(productId)
                .status(ProductStatus.ACTIVE)
                .firstActiveAt(now.minusDays(7))
                .createdBy(by)
                .created(now.minusDays(7))
                .updated(now.minusDays(7));
    }

    // ------------------------------------------------------------------ policies

    private static final String TERMS_BODY = "<h2>Terms of Sale</h2><p>CFPW is the seller of everything in this"
            + " store. Prices are in US dollars and include no shipping: every order is picked up in person.</p>"
            + "<p>You must be 18 or older to order, or have a parent's or guardian's permission.</p>"
            + "<p>We keep your name, email address and order with our sales records, as the law requires of a"
            + " seller.</p>";

    private static final String REFUND_BODY = "<h2>Refund Policy</h2><p>Unworn and unused items may be returned"
            + " within 30 days of pickup for a refund to the original payment method.</p><p>Items marked Final sale"
            + " cannot be returned or exchanged.</p>";

    private static WaiverDocument policy(final String id, final AdminDocKind kind, final String title,
            final String body, final Person.Id by, final LocalDateTime now) {
        return WaiverDocument.builder()
                .id(id)
                .orgId(FakeData.CFPW_ORG_ID)
                .title(title)
                .kind(kind)
                .createdBy(by)
                .created(now.minusDays(7))
                .versions(List.of(WaiverVersion.builder().number(1).title(title).bodyHtml(body)
                        .sha256(WaiverHtml.sha256(body)).publishedBy(by).publishedAt(now.minusDays(7)).build()))
                .build();
    }
}
