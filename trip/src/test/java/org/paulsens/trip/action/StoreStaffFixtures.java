package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;

/**
 * Organizations with a store of their own, for the tests of what a store's STAFF do (settings, products,
 * pictures, policies). The seeded stores ({@code FakeStore}: CFPW and Acme) are shared by the whole suite and
 * never re-seeded, so a test that changes a store changes one made here; the seeds are read only.
 *
 * <p>Everything goes through the real switch, the real grant path and the DAO, with real privilege checks: these
 * tests are about who may do what to which organization's rows.
 */
public final class StoreStaffFixtures {

    static final String TERMS_BODY = "<p>Everything is sold by us and picked up in person.</p>";
    static final String REFUND_BODY = "<p>Unused items may be returned within 30 days.</p>";

    private StoreStaffFixtures() {
    }

    /**
     * Seeds the local data again, as a class that reads the seeds does first ({@code .claude/rules/testing.md}).
     * The DAO is touched BEFORE the people are made anew: its first use seeds too, and a seed started inside
     * another would leave the email index naming people who are on no roster.
     */
    public static void reseed() {
        DAO.getInstance();
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    /**
     * A sign-in persona ({@code user2}) as the seeds hold them NOW. Read from the seed's own list, never by
     * address: every re-seed makes the personas anew, and these are the ids the re-saved trip rosters hold.
     */
    public static Person persona(final String name) {
        final String address = name + "@example.com";
        final Person listed = FakeData.getFakePeople().stream()
                .filter(person -> address.equals(person.getEmail())).findFirst().orElseThrow();
        return DAO.getInstance().getPerson(listed.getId(), Cached.NO).orElseThrow();
    }

    /** A new organization whose store a site administrator has turned on: available, closed, nothing saved. */
    public static Organization orgWithStore(final String tag) {
        final Organization org = TenancyFixtures.org(tag);
        Assert.assertTrue(new StoreAccess(TestCallers::siteAdmin).setStoreAvailable(org.getId().getValue(), true),
                "test setup: store on");
        return TenancyFixtures.reread(org);
    }

    /** Turns an organization's store on or off, as a site administrator does. */
    public static void available(final String orgId, final boolean on) {
        Assert.assertTrue(new StoreAccess(TestCallers::siteAdmin).setStoreAvailable(orgId, on),
                "test setup: store switch");
    }

    /** A new member of the organization holding one org-scoped privilege ({@code storeAdmin}, {@code storeItems}). */
    public static Person memberHolding(final Organization org, final String tag, final String privilege) {
        final Person person = TestPeople.savedPerson(tag);
        TenancyFixtures.addMember(org, person);
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(org.getId().getValue(), person.getId(),
                privilege), "test setup: grant " + privilege);
        return person;
    }

    /** A new member of the organization holding nothing. */
    public static Person member(final Organization org, final String tag) {
        final Person person = TestPeople.savedPerson(tag);
        TenancyFixtures.addMember(org, person);
        return person;
    }

    /** The person as an ordinary signed-in caller over the real privilege store. */
    public static Caller callerOf(final Person person) {
        return TestCallers.person(person.getId());
    }

    /** Nobody signed in. */
    public static Caller anonymous() {
        return new Caller(null, false, AuditActor.from(null), new PrivilegeCommands());
    }

    /** A saved processor config of the organization; its id. */
    public static String processor(final String orgId, final String label, final boolean enabled) {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder()
                .id(PaymentProcessorConfig.Id.newInstance())
                .orgId(Organization.Id.from(orgId))
                .label(label)
                .type(ProcessorType.FAKE)
                .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX)
                .enabled(enabled)
                .publicConfig(Map.of())
                .created(LocalDateTime.now())
                .build();
        try {
            Assert.assertTrue(DAO.getInstance().savePaymentProcessorConfig(config), "test setup: processor");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return config.getId().getValue();
    }

    /** Enables or disables a stored processor config. */
    public static void processorEnabled(final String orgId, final String configId, final boolean enabled) {
        final PaymentProcessorConfig config = DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(orgId),
                PaymentProcessorConfig.Id.from(configId), Cached.NO).orElseThrow();
        config.setEnabled(enabled);
        try {
            Assert.assertTrue(DAO.getInstance().savePaymentProcessorConfig(config), "test setup: processor");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Everything a store needs before it may open, written straight to the rows: a processor named in the
     * settings, one pickup location, both policies published and a seller address. The store stays CLOSED unless
     * {@code enabled}.
     *
     * @return the settings as saved.
     */
    public static StoreSettings readyStore(final Organization org, final boolean enabled) {
        final String orgId = org.getId().getValue();
        final StoreSettings settings = storedSettings(orgId);
        settings.setEnabled(enabled);
        settings.setName(org.getName() + " Store");
        settings.setProcessorConfigId(processor(orgId, "Test Processor", true));
        settings.getPickupLocations().add(PickupLocation.builder().id(StoreIds.newId()).name("Front Desk")
                .address("1 Example Road").build());
        settings.setSellerAddress("1 Example Road\nSpringfield, TX 75000");
        save(settings);
        publishPolicies(orgId);
        return settings;
    }

    /** Publishes both store policies as a site administrator; a store must be available to hold them. */
    public static void publishPolicies(final String orgId) {
        final WaiverCommands waivers = new WaiverCommands(TestCallers::siteAdmin);
        final WaiverCommands.Result terms = waivers.createDocument(orgId, AdminDocKind.STORE_TERMS, null, TERMS_BODY,
                null);
        Assert.assertTrue(terms.ok(), terms.message());
        final WaiverCommands.Result refund = waivers.createDocument(orgId, AdminDocKind.STORE_REFUND, null,
                REFUND_BODY, null);
        Assert.assertTrue(refund.ok(), refund.message());
    }

    /** The organization's settings as stored now, or blank ones. */
    public static StoreSettings storedSettings(final String orgId) {
        return DAO.getInstance().getStoreSettings(orgId, Cached.NO).orElseGet(() -> StoreSettings.blank(orgId));
    }

    public static void save(final StoreSettings settings) {
        try {
            Assert.assertTrue(DAO.getInstance().saveStoreSettings(settings), "test setup: settings");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** A product of the organization with one variant at {@code cents}, not saved yet. */
    public static StoreProduct product(final String orgId, final String title, final ProductStatus status,
            final long cents) {
        return StoreProduct.builder()
                .orgId(orgId)
                .productId(StoreIds.newId())
                .title(title)
                .status(status)
                .firstActiveAt(status == ProductStatus.DRAFT ? null : LocalDateTime.now().minusDays(1))
                .variants(List.of(StoreVariant.builder().variantId(StoreIds.newId()).priceCents(cents).build()))
                .minPerOrder(1)
                .created(LocalDateTime.now())
                .build();
    }

    public static StoreProduct saved(final StoreProduct product) {
        try {
            Assert.assertTrue(DAO.getInstance().saveStoreProduct(product), "test setup: product");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return product;
    }

    /** The product as stored now, past the cache; null when it is gone. */
    public static StoreProduct stored(final String orgId, final String productId) {
        return DAO.getInstance().getStoreProduct(orgId, productId, Cached.NO).orElse(null);
    }

    /** What one page request growls: a fresh request map, so nothing memoized leaks between callers. */
    public static List<String> growls(final Runnable call) {
        return TestFaces.growlsOf(new HashMap<>(), call);
    }

    /** {@link #growls} for a reader whose language is {@code locale}, on the organization's own site. */
    public static List<String> growlsIn(final String orgId, final Locale locale, final Runnable call) {
        return TenancyFixtures.onSite(TenancyFixtures.siteOf(orgId), locale, () -> growls(call));
    }

    /** Fails unless some growl line holds {@code sentence}: a refusal's detail is joined into its summary. */
    public static void assertSaid(final List<String> growls, final String sentence) {
        Assert.assertTrue(growls.stream().anyMatch(line -> line.contains(sentence)),
                "expected '" + sentence + "' in " + growls);
    }
}
