package org.paulsens.trip.store;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;

/**
 * The golden store every quote test prices (docs/store.md, "The quote"): one organization in America/Chicago
 * that collects 8.25% (State 6.25 + Local 2.00) at its Welcome Desk and has one retired pickup location. On its
 * shelf, one product per rule: a hoodie ($42.00, CLOTHING, at most 10 an order over its sizes, final sale, a
 * pickup note, order by March 1, one size not sold), a rosary ($18.00), a journal ($14.95, BOOK), a candle
 * ($5.00, NON_TAXABLE), prayer cards ($0.33, at least 3 an order), a members' mug ($12.00, SIGNED_IN), a trip
 * shirt ($20.00, TRAVELERS of {@link #TRIP}), a preorder with a window at both ends ($30.00), a DRAFT and an
 * ARCHIVED product. Built fresh per call, so a test may change its copy. Public for the cart bean's tests, which
 * price the same shelf through the rule around the quote.
 */
public final class GoldenStore {

    public static final String ORG = "org-golden";
    public static final String TRIP = "trip-golden";
    /** The present of every golden quote, in the store's zone: a Wednesday noon, three weeks before the close. */
    public static final LocalDateTime NOW = LocalDateTime.of(2027, 2, 10, 12, 0);
    public static final LocalDateTime HOODIE_UNTIL = LocalDateTime.of(2027, 3, 1, 23, 59);
    public static final LocalDateTime PREORDER_FROM = LocalDateTime.of(2027, 2, 15, 9, 0);
    public static final LocalDateTime PREORDER_UNTIL = LocalDateTime.of(2027, 2, 20, 17, 0);

    public static final String DESK = "PKGDN00001";
    public static final String RETIRED_DESK = "PKGDN00002";
    public static final int RATE_PPM = 82_500;
    public static final int STATE_PPM = 62_500;
    public static final int LOCAL_PPM = 20_000;

    public static final String HOODIE = "GPHDY00001";
    public static final String HOODIE_M = "GVHDY0000M";
    public static final String HOODIE_S = "GVHDY0000S";
    /** The size the store does not sell. */
    public static final String HOODIE_X = "GVHDY0000X";
    public static final String ROSARY = "GVRSY00001";
    public static final String JOURNAL = "GVJRN00001";
    public static final String CANDLE = "GVCND00001";
    public static final String CARDS = "GVCRD00001";
    public static final String MUG = "GVMEM00001";
    public static final String SHIRT = "GVTEE00001";
    public static final String PREORDER = "GVPRE00001";
    public static final String DRAFT = "GVDRF00001";
    public static final String ARCHIVED = "GVARC00001";
    /** The shape of an id, on nobody's shelf. */
    public static final String NOWHERE = "GVN0WHERE0";

    public static final Person.Id MEMBER = Person.Id.from("golden-member");

    private GoldenStore() {
    }

    public static StoreSettings settings() {
        return StoreSettings.builder().orgId(ORG).enabled(true).name("Golden Store").timeZone("America/Chicago")
                .collectsTax(true).taxMode(TaxMode.MANUAL).pickupLocations(List.of(desk(), retiredDesk())).build();
    }

    public static PickupLocation desk() {
        return PickupLocation.builder().id(DESK).name("Welcome Desk").address("100 Example Street")
                .instructions("Sundays after the service.").jurisdictionLabel("Texas state and local sales tax")
                .ratePpm(RATE_PPM)
                .levels(List.of(new TaxLevel("State", STATE_PPM), new TaxLevel("Local", LOCAL_PPM))).build();
    }

    private static PickupLocation retiredDesk() {
        return PickupLocation.builder().id(RETIRED_DESK).name("Old Office").ratePpm(70_000).retired(true).build();
    }

    /** The whole shelf, every status, in the order the class comment lists it. */
    public static List<StoreProduct> catalog() {
        final List<StoreProduct> shelf = new ArrayList<>();
        shelf.add(active(HOODIE, "Pilgrim Hoodie").taxCategory(TaxCategory.CLOTHING)
                .variants(List.of(sized(HOODIE_M, "M", true), sized(HOODIE_S, "S", true),
                        sized(HOODIE_X, "2XL", false)))
                .availableUntil(HOODIE_UNTIL).maxPerOrder(10).finalSale(true)
                .pickupNote("Handed out at the airport").build());
        shelf.add(single(ROSARY, "Olive Wood Rosary", 1800L).build());
        shelf.add(single(JOURNAL, "Trip Journal", 1495L).taxCategory(TaxCategory.BOOK).build());
        shelf.add(single(CANDLE, "Blessed Candle", 500L).taxCategory(TaxCategory.NON_TAXABLE).build());
        shelf.add(single(CARDS, "Prayer Card", 33L).minPerOrder(3).build());
        shelf.add(single(MUG, "Members' Mug", 1200L).visibility(ProductVisibility.SIGNED_IN).build());
        shelf.add(single(SHIRT, "Spring Trip T-Shirt", 2000L).taxCategory(TaxCategory.CLOTHING)
                .visibility(ProductVisibility.TRAVELERS).tripIds(List.of(TRIP))
                .pickupNote("Handed out at the group meeting").build());
        shelf.add(single(PREORDER, "Jubilee Medal", 3000L).availableFrom(PREORDER_FROM)
                .availableUntil(PREORDER_UNTIL).build());
        shelf.add(single(DRAFT, "Unannounced Scarf", 900L).status(ProductStatus.DRAFT).build());
        shelf.add(single(ARCHIVED, "Last Year's Calendar", 700L).status(ProductStatus.ARCHIVED).build());
        return shelf;
    }

    /** The product on the golden shelf that holds {@code variantId}. */
    public static StoreProduct productOf(final String variantId) {
        return catalog().stream().filter(product -> product.variant(variantId) != null).findFirst().orElseThrow();
    }

    public static StoreVariant variantOf(final String variantId) {
        return productOf(variantId).variant(variantId);
    }

    public static CartLine line(final String variantId, final int qty) {
        return new CartLine(variantId, qty);
    }

    /** Somebody signed in who travels on no trip. */
    public static Viewer member() {
        return new Viewer(MEMBER, Set.of());
    }

    /** Somebody signed in who travels on {@link #TRIP}. */
    public static Viewer traveler() {
        return new Viewer(MEMBER, Set.of(TRIP));
    }

    private static StoreProduct.StoreProductBuilder active(final String productId, final String title) {
        return StoreProduct.builder().orgId(ORG).productId(productId).title(title).status(ProductStatus.ACTIVE);
    }

    /** A product with one variant and no options; its product id is the variant id with a leading P. */
    private static StoreProduct.StoreProductBuilder single(final String variantId, final String title,
            final long cents) {
        return active("P" + variantId.substring(1), title)
                .variants(List.of(StoreVariant.builder().variantId(variantId).priceCents(cents).build()));
    }

    private static StoreVariant sized(final String variantId, final String size, final boolean sold) {
        return StoreVariant.builder().variantId(variantId).optionValues(List.of(size)).priceCents(4200L)
                .active(sold).build();
    }
}
