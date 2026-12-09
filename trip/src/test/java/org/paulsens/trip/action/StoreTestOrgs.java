package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Map;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.store.StoreSettings;

import static org.testng.Assert.assertTrue;

/**
 * Stores for the tests of who has one and who may run it. Each belongs to an organization the test made itself
 * ({@link TenancyFixtures#org}): the suite shares ONE store, and the two seeded stores (CFPW's and Acme's,
 * {@code FakeStore}) are what every other store test reads, so nothing here ever switches, closes or re-prices
 * them. Everything is written through the real switch and the real DAO.
 */
public final class StoreTestOrgs {

    private StoreTestOrgs() {
    }

    /** The store's questions as a site administrator asks them: the only caller the switch obeys. */
    public static StoreAccess asSiteAdmin() {
        return new StoreAccess(TenancyFixtures::siteAdminCaller);
    }

    /** The store's questions as this stored person asks them, with whatever privilege rows they hold. */
    public static StoreAccess accessFor(final Person person) {
        return new StoreAccess(() -> TenancyFixtures.callerFor(person));
    }

    /** A site administrator turns the organization's store on. */
    public static void turnOn(final Organization org) {
        assertTrue(asSiteAdmin().setStoreAvailable(org.getId().getValue(), true), "test setup: store on");
    }

    /** A site administrator turns the organization's store off again. */
    public static void turnOff(final Organization org) {
        assertTrue(asSiteAdmin().setStoreAvailable(org.getId().getValue(), false), "test setup: store off");
    }

    /**
     * Makes the organization's store OPEN: turned on, switched on by its own settings, and paid through a new
     * FAKE processor the settings name (so the organization's payment defaults are left as they were).
     *
     * @return the settings as stored, for a test that changes them next.
     */
    public static StoreSettings open(final Organization org) {
        turnOn(org);
        final String orgId = org.getId().getValue();
        final StoreSettings settings = DAO.getInstance().getStoreSettings(orgId, Cached.NO)
                .orElseGet(() -> StoreSettings.blank(orgId));
        settings.setEnabled(true);
        settings.setProcessorConfigId(processor(org, true).getId().getValue());
        return saved(settings);
    }

    /** The store's own switch, as its admin flips it: the settings row saved with {@code enabled} as given. */
    public static StoreSettings enable(final Organization org, final boolean enabled) {
        final String orgId = org.getId().getValue();
        final StoreSettings settings = DAO.getInstance().getStoreSettings(orgId, Cached.NO)
                .orElseGet(() -> StoreSettings.blank(orgId));
        settings.setEnabled(enabled);
        return saved(settings);
    }

    /** Saves a settings row the test built or changed, failing the test if the store refuses it. */
    public static StoreSettings saved(final StoreSettings settings) {
        try {
            assertTrue(DAO.getInstance().saveStoreSettings(settings), "test setup: save store settings");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return settings;
    }

    /** A saved FAKE processor config of the organization, enabled or not. */
    public static PaymentProcessorConfig processor(final Organization org, final boolean enabled) {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder()
                .id(PaymentProcessorConfig.Id.newInstance())
                .orgId(org.getId())
                .label("Store test processor " + TenancyFixtures.unique())
                .type(ProcessorType.FAKE)
                .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX)
                .enabled(enabled)
                .publicConfig(Map.of())
                .created(LocalDateTime.now())
                .build();
        try {
            assertTrue(DAO.getInstance().savePaymentProcessorConfig(config), "test setup: save processor");
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return config;
    }

    /** Whether the stored organization row says its store is on, past every cache. */
    public static boolean storedAsOn(final Organization org) {
        return TenancyFixtures.reread(org).hasFeature(Organization.FEATURE_STORE);
    }
}
