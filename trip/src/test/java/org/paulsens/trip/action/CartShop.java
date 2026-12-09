package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.store.GoldenStore;

import static org.testng.Assert.assertTrue;

/**
 * The {@link GoldenStore} as a SAVED store of an organization of its own, for the cart bean's tests: the cases
 * the seeded stores do not have (a product with a minimum, a draft, two open pickup locations, a store that is
 * closed) without changing a row another test class reads. A new organization per call.
 *
 * <p>The store is available, has a processor and the golden shelf; its trip shirt is gear of a real trip of the
 * organization, on which {@link #traveler} travels. {@link #SECOND_DESK} is a second open pickup location at 7%,
 * so a buyer who names none has not chosen. Its hoodie has two pictures, the second being the small size's own.
 */
final class CartShop {

    static final String SECOND_DESK = "PKGDN00003";
    static final int SECOND_RATE_PPM = 70_000;
    /** {@link GoldenStore#NOW} as the instant it is in the golden store's zone (Chicago, UTC-6 in February). */
    static final Instant NOW = Instant.parse("2027-02-10T18:00:00Z");

    static final TripPicture COVER = new TripPicture("storePictures/golden/hoodie-front", "Front", 960, 960, "#1f2a44");
    static final TripPicture SMALL_PICTURE = new TripPicture("storePictures/golden/hoodie-small", "Small", 960, 960,
            "#b8bcc4");

    private final String orgId;
    private final Person traveler;

    private CartShop(final String orgId, final Person traveler) {
        this.orgId = orgId;
        this.traveler = traveler;
    }

    /** A store that is selling. */
    static CartShop open(final String tag) {
        return saved(tag, true);
    }

    /** A store its site administrator turned on and its own admin has not opened: available, not open. */
    static CartShop closed(final String tag) {
        return saved(tag, false);
    }

    String orgId() {
        return orgId;
    }

    /** A member of the organization who travels on the trip the shirt is gear of. */
    Person traveler() {
        return traveler;
    }

    /** Nobody signed in. */
    static Caller anonymous() {
        return new Caller(null, false, AuditActor.system(), new PrivilegeCommands());
    }

    /** The cart bean as {@code caller} drives it, at the golden store's present. */
    static StoreCartCommands cartOf(final Caller caller) {
        return new StoreCartCommands(new StoreAccess(() -> caller), () -> NOW);
    }

    private static CartShop saved(final String tag, final boolean enabled) {
        final Person traveler = TenancyFixtures.savedPerson(tag + "traveler");
        final Organization org = TenancyFixtures.org(tag, traveler);
        final String orgId = org.getId().getValue();
        final Trip trip = TenancyFixtures.tripOwnedBy(org, traveler);
        assertTrue(new StoreAccess(TestCallers::siteAdmin).setStoreAvailable(orgId, true));
        final PaymentProcessorConfig processor = PaymentProcessorConfig.builder()
                .id(PaymentProcessorConfig.Id.newInstance()).orgId(org.getId()).label("Cart shop test processor")
                .type(ProcessorType.FAKE).mode(PaymentProcessorConfig.ProcessorMode.SANDBOX).enabled(true)
                .publicConfig(Map.of()).createdBy(TestCallers.SITE_ADMIN_ID).created(LocalDateTime.now()).build();
        final StoreSettings settings = GoldenStore.settings();
        settings.setOrgId(orgId);
        settings.setEnabled(enabled);
        settings.setProcessorConfigId(processor.getId().getValue());
        settings.getPickupLocations().add(PickupLocation.builder().id(SECOND_DESK).name("Airport Gate")
                .jurisdictionLabel("Elsewhere sales tax").ratePpm(SECOND_RATE_PPM).build());
        try {
            assertTrue(DAO.getInstance().savePaymentProcessorConfig(processor));
            assertTrue(DAO.getInstance().saveStoreSettings(settings));
            for (final StoreProduct product : shelfOf(orgId, trip.getId())) {
                assertTrue(DAO.getInstance().saveStoreProduct(product));
            }
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return new CartShop(orgId, traveler);
    }

    /** The golden shelf as this organization's own, its trip gear tied to the organization's real trip. */
    static List<StoreProduct> shelfOf(final String orgId, final String tripId) {
        final List<StoreProduct> shelf = GoldenStore.catalog();
        for (final StoreProduct product : shelf) {
            product.setOrgId(orgId);
            if (product.isTripGear()) {
                product.setTripIds(List.of(tripId));
            }
            if (product.variant(GoldenStore.HOODIE_S) != null) {
                // The one product with pictures: a cover, and the small size's own.
                product.setPictures(List.of(COVER, SMALL_PICTURE));
                product.variant(GoldenStore.HOODIE_S).setPictureIndex(1);
            }
        }
        return shelf;
    }
}
