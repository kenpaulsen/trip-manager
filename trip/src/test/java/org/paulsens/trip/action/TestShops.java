package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.WaiverVersion;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.StoreIds;
import org.testng.Assert;

/**
 * A store of a test's OWN, in an organization made for it, for everything a test must change to see refused: the
 * store's switches, a price, a policy, a pickup location. The seeded stores ({@code FakeStore}) are shared by the
 * whole suite and stay as seeded. Written through the DAO and the real site-administrator switch, like the seed.
 *
 * <p>The shop: available, open, MANUAL tax at one pickup location (10%, "Test County"), paid through its own FAKE
 * processor, both policies published, and two products: a mug at $10.00 (GENERAL) and a leaflet at $0.00.
 */
public final class TestShops {
    /** The mug's price, and what one costs with the shop's 10% tax. */
    public static final long MUG_CENTS = 1000L;
    public static final long MUG_TOTAL_CENTS = 1100L;
    static final int RATE_PPM = 100_000;

    private TestShops() {
    }

    /** One test's shop: the ids a cart, a checkout and an assertion name. */
    public record Shop(String orgId, String orgName, String pickupId, String mugId, String mugVariantId,
            String leafletVariantId, String termsDocId, String refundDocId) {

        /** The shop's settings as stored now. */
        public StoreSettings settings() {
            return DAO.getInstance().getStoreSettings(orgId, Cached.NO).orElseThrow();
        }

        /** Changes the stored settings, as the store's admin page would. */
        public void changeSettings(final Consumer<StoreSettings> change) {
            final StoreSettings settings = settings();
            change.accept(settings);
            saved(() -> DAO.getInstance().saveStoreSettings(settings));
        }

        /** Changes the stored mug, as the product editor would (a new price, a draft). */
        public void changeMug(final Consumer<StoreProduct> change) {
            final StoreProduct mug = DAO.getInstance().getStoreProduct(orgId, mugId, Cached.NO).orElseThrow();
            change.accept(mug);
            saved(() -> DAO.getInstance().saveStoreProduct(mug));
        }

        /** Changes a stored policy document (a retirement, a new version). */
        public void changePolicy(final String docId, final Consumer<WaiverDocument> change) {
            final WaiverDocument doc = DAO.getInstance().getWaiverDocuments(orgId, Cached.NO).stream()
                    .filter(candidate -> docId.equals(candidate.getId())).findFirst().orElseThrow();
            change.accept(doc);
            saved(() -> DAO.getInstance().saveWaiverDocument(doc));
        }

        /** The site administrator's switch: whether this organization has a store at all. */
        public void available(final boolean on) {
            Assert.assertTrue(new StoreAccess(TenancyFixtures::siteAdminCaller).setStoreAvailable(orgId, on));
        }
    }

    /** A write the DAO answers with a Boolean and an IOException. */
    @FunctionalInterface
    private interface Write {
        Boolean run() throws IOException;
    }

    private static void saved(final Write write) {
        try {
            Assert.assertTrue(Boolean.TRUE.equals(write.run()));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** A new organization with an open store; {@code members} join it first. */
    public static Shop open(final String tag, final Person... members) {
        final Organization org = TenancyFixtures.org(tag, members);
        final String orgId = org.getId().getValue();
        mailFrom(org, tag + " Shop <no-reply@example.com>");
        final Shop shop = new Shop(orgId, org.getName(), StoreIds.newId(), StoreIds.newId(), StoreIds.newId(),
                StoreIds.newId(), java.util.UUID.randomUUID().toString(), java.util.UUID.randomUUID().toString());
        final PaymentProcessorConfig.Id configId = PaymentProcessorConfig.Id.newInstance();
        final LocalDateTime now = LocalDateTime.now();
        saved(() -> DAO.getInstance().savePaymentProcessorConfig(PaymentProcessorConfig.builder()
                .id(configId).orgId(org.getId()).label(tag + " Test Processor").type(ProcessorType.FAKE)
                .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX).enabled(true).publicConfig(Map.of())
                .created(now).build()));
        shop.available(true);
        saved(() -> DAO.getInstance().saveStoreSettings(StoreSettings.builder()
                .orgId(orgId).enabled(true).name(tag + " Shop").collectsTax(true).taxMode(TaxMode.MANUAL)
                .pickupLocations(List.of(PickupLocation.builder().id(shop.pickupId()).name("Front Desk")
                        .address("1 Test Way").jurisdictionLabel("Test County").ratePpm(RATE_PPM).build()))
                .processorConfigId(configId.getValue()).updated(now).build()));
        saved(() -> DAO.getInstance().saveStoreProduct(product(orgId, shop.mugId(), "Mug", shop.mugVariantId(),
                MUG_CENTS, now)));
        saved(() -> DAO.getInstance().saveStoreProduct(product(orgId, StoreIds.newId(), "Leaflet",
                shop.leafletVariantId(), 0L, now)));
        saved(() -> DAO.getInstance().saveWaiverDocument(policy(shop.termsDocId(), orgId,
                AdminDocKind.STORE_TERMS, "Terms of Sale", now)));
        saved(() -> DAO.getInstance().saveWaiverDocument(policy(shop.refundDocId(), orgId,
                AdminDocKind.STORE_REFUND, "Refund Policy", now)));
        return shop;
    }

    /** The organization's payment From, which its store's mail is sent from: no From, no mail. */
    private static void mailFrom(final Organization org, final String from) {
        final Organization stored = TenancyFixtures.reread(org);
        stored.getPaymentDefaults().setMailFrom(from);
        saved(() -> DAO.getInstance().saveOrganization(stored));
    }

    private static StoreProduct product(final String orgId, final String productId, final String title,
            final String variantId, final long priceCents, final LocalDateTime now) {
        return StoreProduct.builder().orgId(orgId).productId(productId).title(title)
                .status(ProductStatus.ACTIVE).taxCategory(TaxCategory.GENERAL).firstActiveAt(now.minusDays(1))
                .variants(List.of(StoreVariant.builder().variantId(variantId).priceCents(priceCents).build()))
                .created(now.minusDays(1)).updated(now.minusDays(1)).build();
    }

    private static WaiverDocument policy(final String id, final String orgId, final AdminDocKind kind,
            final String title, final LocalDateTime now) {
        final String body = "<p>" + title + " of a test shop.</p>";
        return WaiverDocument.builder().id(id).orgId(orgId).title(title).kind(kind).created(now.minusDays(1))
                .versions(List.of(WaiverVersion.builder().number(1).title(title).bodyHtml(body)
                        .sha256(WaiverHtml.sha256(body)).publishedAt(now.minusDays(1)).build()))
                .build();
    }
}
