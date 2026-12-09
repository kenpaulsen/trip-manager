package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.WaiverVersion;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.store.StorePaths;
import org.paulsens.trip.store.TaxRates;
import org.paulsens.trip.store.Viewer;
import org.paulsens.trip.util.Util;

/**
 * What a store's buyers read ({@code docs/store.md}, "StoreCatalog"), exposed as {@code #{store}}: the catalog,
 * one product, its options and order window, the published policies, and the addresses of the store's pages.
 * Read-only and stateless, so the storefront stays anonymous: every answer is the DAO caches' and is worked out
 * for the request's caller ({@code StoreAccess.viewer}).
 *
 * <p><b>One organization, always.</b> Every method starts from an organization id (or a product, which carries
 * its own) and reads that organization's partition alone. Nothing here lists, counts or mixes across
 * organizations, on any host: that is the rule that keeps each organization the seller of its own store.
 *
 * <p><b>Who sees what</b> is {@link Viewer#maySee} and nothing else; a product the viewer may not see is not in
 * any list and reads as unknown. Whether a store is OPEN gates the lists ({@link #catalog} is empty for a closed
 * store, except for whoever manages its items, who previews the shelf they are stocking); a single product is
 * still answered for a closed store, so its page can say the store is closed.
 *
 * <p>An order window is written in the STORE's zone ({@link StoreSettings#zone()}) and judged against that
 * zone's clock, exactly as the quote judges it: open from {@code availableFrom}, closed at
 * {@code availableUntil}.
 */
@Named("store")
@ApplicationScoped
public class StoreCatalog {

    /** What {@link #windowState} answers. */
    public static final String WINDOW_OPEN = "OPEN";
    public static final String WINDOW_NOT_YET = "NOT_YET";
    public static final String WINDOW_CLOSED = "CLOSED";

    /** What {@link #badges} answers, in the order a card shows them. */
    public static final String BADGE_SALE = "SALE";
    public static final String BADGE_ORDER_BY = "ORDER_BY";
    public static final String BADGE_TRIP_GEAR = "TRIP_GEAR";
    public static final String BADGE_FINAL_SALE = "FINAL_SALE";

    /** The request memo of the products a viewer sees, before the org id. */
    private static final String VISIBLE_MEMO = "store.visible:";

    private final StoreAccess access;
    private final WaiverCommands waivers;

    public StoreCatalog() {
        this(Caller::bound);
    }

    /** Test and REST seam: the caller the catalog is read for. */
    public StoreCatalog(final Supplier<Caller> callerSource) {
        this.access = new StoreAccess(callerSource);
        this.waivers = new WaiverCommands(callerSource);
    }

    // ------------------------------------------------------------------ the store

    /** The ONE organization a store page of this request is about, or null (the page answers 404). */
    public String orgIdFor(final String paramOrg) {
        return access.orgIdFor(paramOrg);
    }

    /** The organization's store settings as the cache holds them; the blank settings for none; never null. */
    public StoreSettings settings(final String orgId) {
        return access.settingsOf(orgId);
    }

    /** What the storefront is titled: the settings' name, else the organization's name; never null. */
    public String storeName(final String orgId) {
        final String own = access.settingsOf(orgId).getName();
        return (own == null || own.isBlank()) ? sellerName(orgId) : own;
    }

    /** The seller's name, for "Sold by ...": the organization's; blank for an unknown organization. */
    public String sellerName(final String orgId) {
        final Organization org = (orgId == null || orgId.isBlank()) ? null
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.YES).orElse(null);
        return (org == null || org.getName() == null) ? "" : org.getName();
    }

    /**
     * The seller's postal address as the store's settings hold it, lines separated by newlines; blank for none
     * and for a store that is not available. Answered for a closed store too: who the seller is does not depend
     * on whether it is selling today.
     */
    public String sellerAddress(final String orgId) {
        return access.isAvailable(orgId) ? blankForNull(access.settingsOf(orgId).getSellerAddress()) : "";
    }

    /**
     * How a buyer writes to the seller: the settings' own address, else the organization's contact email, else
     * blank (and blank for a store that is not available). Answered for a closed store too: it is the contact the
     * "store is closed" panel shows.
     */
    public String sellerEmail(final String orgId) {
        if (!access.isAvailable(orgId)) {
            return "";
        }
        return sellerEmailOf(access.settingsOf(orgId),
                DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.YES).orElse(null));
    }

    /**
     * The seller's contact email from the two rows that can name one: the ONE spelling of the fallback, shared
     * with the order's snapshot ({@code StoreOrders}), so an order names the address its buyer was shown. Blank
     * for none; never null.
     */
    public static String sellerEmailOf(final StoreSettings settings, final Organization org) {
        final String own = (settings == null) ? null : settings.getSellerEmail();
        if (own != null && !own.isBlank()) {
            return own;
        }
        return (org == null) ? "" : blankForNull(Util.trimToNull(org.getContactEmail()));
    }

    /** The seller's phone number as the settings hold it; blank for none and for a store that is not available. */
    public String sellerPhone(final String orgId) {
        return access.isAvailable(orgId) ? blankForNull(access.settingsOf(orgId).getSellerPhone()) : "";
    }

    private static String blankForNull(final String text) {
        return text == null ? "" : text;
    }

    /**
     * The store's intro, cleaned again on the way out: it is written cleaned, and an unescaped output still
     * never trusts a stored row. Blank for none.
     */
    public String introHtml(final String orgId) {
        final String stored = access.settingsOf(orgId).getIntroHtml();
        return stored == null ? "" : RichTextHtml.clean(stored);
    }

    // ------------------------------------------------------------------ the catalog

    /**
     * The products this viewer may buy from, one category or all (blank): ACTIVE, visible to them, with at least
     * one variant sold; featured first, then the store's order, then by title. A product outside its order
     * window IS listed (its card says so). Empty while the store is not open, except for whoever manages its
     * items ({@code StoreAccess.canManageItems}): they get the real shelf of a closed store, to preview it
     * (the page says "Preview: your store is closed" above it).
     */
    public List<StoreProduct> catalog(final String orgId, final String category) {
        final List<StoreProduct> all = visible(orgId);
        if (category == null || category.isBlank()) {
            return all;
        }
        return all.stream().filter(product -> category.trim().equals(product.getCategory())).toList();
    }

    /**
     * The store's categories in settings order, only those with a product this viewer sees; empty for a closed
     * store, like {@link #catalog}, and answered to its managers like it.
     */
    public List<String> categories(final String orgId) {
        final List<StoreProduct> all = visible(orgId);
        return access.settingsOf(orgId).getCategories().stream()
                .filter(category -> all.stream().anyMatch(product -> category.equals(product.getCategory())))
                .toList();
    }

    /**
     * One product by its id (or its slug) for its page: null when the store is not available, the product is
     * unknown or another organization's, not ACTIVE, or not visible to this viewer. A closed store's product is
     * still answered; the page shows the closed panel.
     */
    public StoreProduct product(final String orgId, final String productId) {
        if (productId == null || productId.isBlank() || !access.isAvailable(orgId)) {
            return null;
        }
        final StoreProduct found = DAO.getInstance().getStoreProduct(orgId, productId.trim(), Cached.YES)
                .orElseGet(() -> bySlug(orgId, productId.trim()));
        final boolean shown = found != null && found.getStatus() == ProductStatus.ACTIVE
                && access.viewer(orgId).maySee(found);
        return shown ? found : null;
    }

    /**
     * The first featured product this viewer sees whose order window is open, for the storefront's hero; null
     * for none.
     */
    public StoreProduct featured(final String orgId) {
        return visible(orgId).stream()
                .filter(product -> product.isFeatured() && WINDOW_OPEN.equals(windowState(product)))
                .findFirst().orElse(null);
    }

    /** The products tied to a trip THIS viewer travels on ("Gear for your trip"); empty for an anonymous one. */
    public List<StoreProduct> tripGear(final String orgId) {
        final Viewer viewer = access.viewer(orgId);
        return visible(orgId).stream().filter(product -> viewer.travelsOnAny(product.getTripIds())).toList();
    }

    private List<StoreProduct> visible(final String orgId) {
        // A closed store shows customers nothing. Its managers preview it: canManageItems is false for a store
        // that is not available, so this never answers for a store a site administrator has not turned on.
        if (!access.isOpen(orgId) && !access.canManageItems(orgId)) {
            return List.of();
        }
        return RequestMemo.get(VISIBLE_MEMO + orgId, () -> readVisible(orgId));
    }

    private List<StoreProduct> readVisible(final String orgId) {
        final Viewer viewer = access.viewer(orgId);
        return DAO.getInstance().getStoreProducts(orgId, Cached.YES).stream()
                .filter(product -> product.getStatus() == ProductStatus.ACTIVE && viewer.maySee(product)
                        && !product.getActiveVariants().isEmpty())
                .sorted(Comparator.comparing((StoreProduct product) -> !product.isFeatured())
                        .thenComparingInt(StoreProduct::getSortOrder)
                        .thenComparing(StoreCatalog::titleKey))
                .toList();
    }

    private static StoreProduct bySlug(final String orgId, final String slug) {
        return DAO.getInstance().getStoreProducts(orgId, Cached.YES).stream()
                .filter(product -> slug.equalsIgnoreCase(product.getSlug())).findFirst().orElse(null);
    }

    private static String titleKey(final StoreProduct product) {
        return product.getTitle() == null ? "" : product.getTitle().toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ one product's variants

    /** The named variant when the product has it; else its first variant on sale; null for a product with none. */
    public StoreVariant variantFor(final StoreProduct product, final String variantId) {
        if (product == null) {
            return null;
        }
        final StoreVariant named = product.variant(variantId);
        return named != null ? named : product.getActiveVariants().stream().findFirst().orElse(null);
    }

    /**
     * The variant reached from {@code selected} by changing option {@code optionIndex} to {@code value}; null
     * when the product has no such combination. A pill is unavailable when this is null or not active.
     */
    public StoreVariant variantWith(final StoreProduct product, final StoreVariant selected, final int optionIndex,
            final String value) {
        if (product == null || selected == null || optionIndex < 0
                || optionIndex >= selected.getOptionValues().size()) {
            return null;
        }
        final List<String> wanted = new ArrayList<>(selected.getOptionValues());
        wanted.set(optionIndex, value);
        return product.getVariants().stream().filter(variant -> wanted.equals(variant.getOptionValues()))
                .findFirst().orElse(null);
    }

    /**
     * The variant with exactly these option values, in option order, for the order sheet's grid (the first option
     * down the side, the second across the top); {@code second} is blank for a product with one option, and both
     * are for a product with none. Null when the store has no such combination, and for a product with more
     * options than two. Whether the cell can be ordered is the variant's own {@code active}.
     */
    public StoreVariant variantAt(final StoreProduct product, final String first, final String second) {
        if (product == null) {
            return null;
        }
        final List<String> wanted = new ArrayList<>();
        if (first != null && !first.isEmpty()) {
            wanted.add(first);
        }
        if (second != null && !second.isEmpty()) {
            wanted.add(second);
        }
        return product.getVariants().stream().filter(variant -> wanted.equals(variant.getOptionValues()))
                .findFirst().orElse(null);
    }

    /** The values of one of the product's options, in the order its pills are drawn; empty for no such option. */
    public List<String> optionValues(final StoreProduct product, final int optionIndex) {
        final ProductOption option = optionOf(product, optionIndex);
        return option == null ? List.of() : List.copyOf(option.getValues());
    }

    /** Whether {@code selected} has {@code value} for option {@code optionIndex}: the pressed pill. */
    public boolean isSelected(final StoreVariant selected, final int optionIndex, final String value) {
        return selected != null && optionIndex >= 0 && optionIndex < selected.getOptionValues().size()
                && Objects.equals(selected.getOptionValues().get(optionIndex), value);
    }

    /** Whether choosing {@code value} from {@code selected} lands on a variant that is sold. */
    public boolean isOptionAvailable(final StoreProduct product, final StoreVariant selected, final int optionIndex,
            final String value) {
        final StoreVariant reached = variantWith(product, selected, optionIndex, value);
        return reached != null && reached.isActive();
    }

    /** The swatch color of one option value ({@code #1f2a44}); blank when it is drawn as a text pill. */
    public String swatch(final StoreProduct product, final int optionIndex, final String value) {
        final ProductOption option = optionOf(product, optionIndex);
        final String color = (option == null) ? null : option.swatchOf(value);
        return color == null ? "" : color;
    }

    /** The picture a variant shows: the one it points at, else the product's cover; null for none. */
    public TripPicture pictureFor(final StoreProduct product, final StoreVariant variant) {
        if (product == null) {
            return null;
        }
        final Integer index = (variant == null) ? null : variant.getPictureIndex();
        return (index != null && index >= 0 && index < product.getPictures().size())
                ? product.getPictures().get(index) : product.getCover();
    }

    /** A product's description, cleaned again on the way out (see {@link #introHtml}); blank for none. */
    public String descriptionHtml(final StoreProduct product) {
        return (product == null || product.getDescriptionHtml() == null) ? ""
                : RichTextHtml.clean(product.getDescriptionHtml());
    }

    private static ProductOption optionOf(final StoreProduct product, final int optionIndex) {
        return (product == null || optionIndex < 0 || optionIndex >= product.getOptions().size()) ? null
                : product.getOptions().get(optionIndex);
    }

    // ------------------------------------------------------------------ price and window

    /** The price a card shows: the lowest among the variants on sale ("From $18.00" when they differ). */
    public long priceLabelCents(final StoreProduct product) {
        return product == null ? 0L : product.getFromCents();
    }

    /** Whether the variants on sale differ in price, so the card says "From". */
    public boolean hasPriceRange(final StoreProduct product) {
        return product != null
                && product.getActiveVariants().stream().mapToLong(StoreVariant::getPriceCents).distinct().count() > 1;
    }

    /**
     * The "was" price a card strikes through: the compare-at price of the cheapest variant on sale, when it is
     * above that variant's price; 0 for none (ask {@link #isOnSale} first).
     */
    public long compareAtCents(final StoreProduct product) {
        final StoreVariant cheapest = cheapest(product);
        return (cheapest == null || !cheapest.isOnSale()) ? 0L : cheapest.getCompareAtCents();
    }

    /** Whether the card shows a sale: its cheapest variant has a "was" price above its price. */
    public boolean isOnSale(final StoreProduct product) {
        final StoreVariant cheapest = cheapest(product);
        return cheapest != null && cheapest.isOnSale();
    }

    private static StoreVariant cheapest(final StoreProduct product) {
        return product == null ? null : product.getActiveVariants().stream()
                .min(Comparator.comparingLong(StoreVariant::getPriceCents)).orElse(null);
    }

    /**
     * Where the product's order window stands on the store's clock: {@value #WINDOW_OPEN},
     * {@value #WINDOW_NOT_YET} (before {@code availableFrom}) or {@value #WINDOW_CLOSED} (at or after
     * {@code availableUntil}). A product with no window is always open.
     */
    public String windowState(final StoreProduct product) {
        if (product == null) {
            return WINDOW_CLOSED;
        }
        final LocalDateTime now = storeNow(product);
        if (product.getAvailableFrom() != null && now.isBefore(product.getAvailableFrom())) {
            return WINDOW_NOT_YET;
        }
        return (product.getAvailableUntil() != null && !now.isBefore(product.getAvailableUntil())) ? WINDOW_CLOSED
                : WINDOW_OPEN;
    }

    /**
     * The day ordering closes, as the reader's language writes a month and day ("Mar 1"), for "Order by ...";
     * null for a product with no closing time. The day is the store's own: the window is written in its zone.
     */
    public String closesLabel(final StoreProduct product) {
        return (product == null || product.getAvailableUntil() == null) ? null
                : Formats.format(product.getAvailableUntil(), "MMMd", RequestContext.currentLocale());
    }

    /** The day ordering opens, for "Available ..." on a product that is not on sale yet; null for none. */
    public String opensLabel(final StoreProduct product) {
        return (product == null || product.getAvailableFrom() == null) ? null
                : Formats.format(product.getAvailableFrom(), "MMMd", RequestContext.currentLocale());
    }

    /**
     * Whole calendar days until ordering closes, on the store's calendar: 0 on the closing day itself; null for
     * a product with no closing time or one already closed.
     */
    public Integer daysLeft(final StoreProduct product) {
        if (product == null || product.getAvailableUntil() == null || WINDOW_CLOSED.equals(windowState(product))) {
            return null;
        }
        return (int) ChronoUnit.DAYS.between(storeNow(product).toLocalDate(),
                product.getAvailableUntil().toLocalDate());
    }

    /**
     * What a card flags, as codes the page words: {@value #BADGE_SALE}, {@value #BADGE_ORDER_BY} (an open window
     * with a closing time), {@value #BADGE_TRIP_GEAR} (it names a trip of its organization that still exists),
     * {@value #BADGE_FINAL_SALE}. A closed or not-yet window is {@link #windowState}'s to say, not a badge.
     */
    public List<String> badges(final StoreProduct product) {
        final List<String> badges = new ArrayList<>();
        if (product == null) {
            return badges;
        }
        if (isOnSale(product)) {
            badges.add(BADGE_SALE);
        }
        if (product.getAvailableUntil() != null && WINDOW_OPEN.equals(windowState(product))) {
            badges.add(BADGE_ORDER_BY);
        }
        if (!liveTripIds(product.getOrgId(), product.getTripIds()).isEmpty()) {
            badges.add(BADGE_TRIP_GEAR);
        }
        if (product.isFinalSale()) {
            badges.add(BADGE_FINAL_SALE);
        }
        return badges;
    }

    /**
     * The trips among {@code tripIds} that ARE trips of {@code orgId} right now, in the order given. A product
     * keeps the ids of the trips it was made gear for, and nothing rewrites it when one of them is deleted, so
     * every reader goes through here (or through the viewer's own trips, which hold no deleted trip either): a
     * trip that is gone names nothing, and never another organization's trip.
     */
    static List<String> liveTripIds(final String orgId, final List<String> tripIds) {
        return tripIds == null ? List.of() : tripIds.stream().filter(id -> isTripOf(orgId, id)).toList();
    }

    /** Whether a trip exists and is THIS organization's: the row itself says whose it is. */
    static boolean isTripOf(final String orgId, final String tripId) {
        return orgId != null && tripId != null && !tripId.isBlank()
                && DAO.getInstance().getTrip(tripId, Cached.YES).map(trip -> orgId.equals(trip.getOrgId()))
                        .orElse(false);
    }

    /** Whether a trip id names no trip at all any more: its trip was deleted (or it never was one). */
    static boolean isTripGone(final String tripId) {
        return tripId == null || tripId.isBlank() || DAO.getInstance().getTrip(tripId, Cached.YES).isEmpty();
    }

    private LocalDateTime storeNow(final StoreProduct product) {
        return LocalDateTime.now(access.settingsOf(product.getOrgId()).zone());
    }

    /** US dollars in US format in every language: "$1,234.56". */
    public String money(final long cents) {
        return MoneyMath.formatCents(cents);
    }

    /**
     * A sales tax rate as percent text, for every place a page shows one: a rate is stored in parts per million
     * ({@code PickupLocation.ratePpm}, an order line's, a report row's), and 82500 reads "8.25", 83750 "8.375",
     * with no trailing zeros and no sign. The page's own bundle text takes it as an argument and adds the "%".
     * Never divide a rate on a page: a double shows 8.375 as 8.38.
     */
    public String ratePercent(final int ratePpm) {
        return TaxRates.percentText(ratePpm);
    }

    // ------------------------------------------------------------------ policies

    /**
     * The published version of a store policy ({@code STORE_TERMS} or {@code STORE_REFUND}); null when the
     * organization has published none, its store is not available, or the kind is neither. Public text: no
     * caller is asked.
     */
    public WaiverVersion policy(final String orgId, final String kind) {
        final AdminDocKind asked = AdminDocKind.named(kind);
        return (asked == null || !asked.isStorePolicy()) ? null : waivers.publishedPolicy(orgId, asked).orElse(null);
    }

    /** {@link #policy}'s text through the page cleaner, for an unescaped output; blank when unpublished. */
    public String policyHtml(final String orgId, final String kind) {
        final AdminDocKind asked = AdminDocKind.named(kind);
        final String html = (asked == null || !asked.isStorePolicy()) ? null : waivers.policyHtml(orgId, asked);
        return html == null ? "" : html;
    }

    /** Whether both store policies are published: what checkout's agreement box links to. */
    public boolean hasPolicies(final String orgId) {
        return policy(orgId, AdminDocKind.STORE_TERMS.name()) != null
                && policy(orgId, AdminDocKind.STORE_REFUND.name()) != null;
    }

    // ------------------------------------------------------------------ addresses (context-relative)

    public String storeUrl(final String orgId) {
        return StorePaths.index(orgId);
    }

    public String categoryUrl(final String orgId, final String category) {
        return StorePaths.category(orgId, category);
    }

    /** A product's page; blank for no product. */
    public String productUrl(final StoreProduct product) {
        return product == null ? "" : StorePaths.product(product.getOrgId(), product.getProductId());
    }

    /** A product's page opened on its order sheet (a group order's grid of quantities); blank for no product. */
    public String sheetUrl(final StoreProduct product) {
        return product == null ? "" : StorePaths.sheet(product.getOrgId(), product.getProductId());
    }

    /** A product's page with one variant chosen; blank for no product. */
    public String variantUrl(final StoreProduct product, final String variantId) {
        return product == null ? "" : StorePaths.variant(product.getOrgId(), product.getProductId(), variantId);
    }

    public String cartUrl(final String orgId) {
        return StorePaths.cart(orgId);
    }

    public String checkoutUrl(final String orgId) {
        return StorePaths.checkout(orgId);
    }

    public String ordersUrl(final String orgId) {
        return StorePaths.orders(orgId);
    }

    public String orderUrl(final String orgId, final String orderId) {
        return StorePaths.order(orgId, orderId);
    }

    public String policyUrl(final String orgId) {
        return StorePaths.policy(orgId);
    }

    /** The staff area on one of its tabs ({@code products}, {@code orders}, {@code reports}, {@code settings}). */
    public String adminUrl(final String orgId, final String tab) {
        return StorePaths.admin(orgId, tab);
    }

    /** The product editor; a blank product id opens a new product. */
    public String productEditUrl(final String orgId, final String productId) {
        return StorePaths.adminProduct(orgId, productId);
    }
}
