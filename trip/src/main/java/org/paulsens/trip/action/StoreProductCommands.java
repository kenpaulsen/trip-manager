package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.io.IOException;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.BudgetViews.Choice;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.ProductKind;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.store.StoreIds;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * A store's products as its staff manage them ({@code docs/store.md}, "StoreProductCommands"), exposed as
 * {@code #{storeProducts}}: the product list's commands (status, order, duplicate, delete), which act on a product
 * id, and the product editor, which works on a heap draft ({@link StoreProductDrafts}) named by a token.
 *
 * <p><b>Who.</b> {@code StoreAccess.canManageItems}, asked by every method; a product is read by
 * {@code (orgId, productId)}, so another organization's id finds nothing, and a draft is bound to the
 * organization and the person it was opened for.
 *
 * <p><b>The editor.</b> Its inputs bind straight into {@link #draft}, tab by tab. {@link #saveDraft} validates
 * ({@link #problems} is the same list, for the page to show before Save), cleans the description, and makes ONE
 * versioned put from the version the draft was opened at, so two editors of one product cannot silently overwrite
 * each other. The draft never owns the pictures: {@code StorePictureCommands} writes them to the stored row, and
 * a save always takes the stored picture list and picture references, whatever the draft holds.
 *
 * <p><b>The variant grid.</b> A product's variants are every combination of its options' values. Changing the
 * options regenerates the grid ({@link StoreVariantGrid}) and KEEPS the id, price, SKU and active flag of each
 * combination that survives, because carts and orders name a variant by its id.
 *
 * <p>A command answers false after saying why through {@link PageFeedback}; a true answer says nothing (the
 * page says its own "Saved"). Audit lines are English, in the organization's trail as {@code product:{id}}.
 */
@Slf4j
@Named("storeProducts")
@ApplicationScoped
public class StoreProductCommands {

    /** The editor's tabs, as {@link Problem#tab} names them. */
    public static final String TAB_DETAILS = "details";
    public static final String TAB_PICTURES = "pictures";
    public static final String TAB_VARIANTS = "variants";
    public static final String TAB_AVAILABILITY = "availability";
    public static final String TAB_TRIPS = "trips";

    static final int MAX_TITLE = 120;
    static final int MAX_SUBTITLE = 160;
    static final int MAX_DESCRIPTION = 20_000;
    static final int MAX_PICKUP_NOTE = 200;
    static final int MAX_TAGS = 20;
    static final int MAX_TAG = 30;
    static final int MAX_SLUG = 60;
    /** The most of one variant a cart line holds ({@code docs/store.md}, "The cart"). */
    static final int MAX_LINE_QUANTITY = 99;
    /** How many price changes one audit line spells out before it only counts the rest. */
    private static final int MAX_AUDITED_CHANGES = 20;
    /** How many of the organization's most recent trips the editor's Trips tab offers. */
    private static final int MAX_TRIP_CHOICES = 200;
    private static final String TRIPS_MEMO = "storeProducts.trips:";
    private static final Pattern NOT_SLUG = Pattern.compile("[^a-z0-9]+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    private final Supplier<Caller> callerSource;
    private final StoreAccess access;
    private final Supplier<AuditCommands> auditSource;
    private final StoreProductDrafts drafts = StoreProductDrafts.shared();

    @Inject
    private StorePictureCommands pictureCommands;

    public StoreProductCommands() {
        this(Caller::bound);
    }

    /** Test and REST seam: the caller every gate is asked for. */
    public StoreProductCommands(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
        this.access = new StoreAccess(callerSource);
        this.auditSource = AuditCommands::new;
    }

    void setPicturesForTest(final StorePictureCommands pictures) {
        this.pictureCommands = pictures;
    }

    /**
     * One thing that keeps a draft from being saved: the whole sentence, and the editor tab it belongs to (for
     * the tab's validity dot). Called as methods from EL: {@code #{p.tab()}}, {@code #{p.message()}}.
     */
    public record Problem(String tab, String message) {
    }

    /**
     * One row of the editor's variants table: the draft's own variant, plus its two prices as the dollars a money
     * input binds ({@code p:inputNumber}); the setters write through to the draft in cents. Made per request and
     * never kept: the variant inside is the heap draft's, so what an input writes accumulates there.
     */
    public static final class VariantRow {
        private final StoreVariant variant;

        VariantRow(final StoreVariant variant) {
            this.variant = variant;
        }

        public StoreVariant getVariant() {
            return variant;
        }

        public String getVariantId() {
            return variant.getVariantId();
        }

        /** "M / Navy"; blank for the one variant of a product without options. */
        public String getLabel() {
            return variant.getOptionLabel();
        }

        public BigDecimal getPriceDollars() {
            return StoreMoney.dollars(variant.getPriceCents());
        }

        /** Blank reads as $0.00; an amount out of range is stored as typed and refused by the save. */
        public void setPriceDollars(final BigDecimal dollars) {
            variant.setPriceCents(StoreMoney.cents(dollars));
        }

        /** Null (an empty input) for a variant with no "was" price. */
        public BigDecimal getCompareAtDollars() {
            return variant.getCompareAtCents() == null ? null : StoreMoney.dollars(variant.getCompareAtCents());
        }

        public void setCompareAtDollars(final BigDecimal dollars) {
            variant.setCompareAtCents(dollars == null ? null : Long.valueOf(StoreMoney.cents(dollars)));
        }
    }

    // ------------------------------------------------------------------ the product list

    /**
     * The organization's products for its staff, every status or one ({@code ACTIVE}, {@code DRAFT},
     * {@code ARCHIVED}; blank = all), in display order. Read uncached: this is the list a command just changed.
     * Empty for a caller who may not manage items.
     */
    public List<StoreProduct> products(final String orgId, final String status) {
        if (!access.canManageItems(orgId)) {
            return List.of();
        }
        final ProductStatus wanted = MoneyForms.parse(ProductStatus.class, status);
        return DAO.getInstance().getStoreProducts(orgId, Cached.NO).stream()
                .filter(product -> wanted == null || product.getStatus() == wanted)
                .toList();
    }

    /**
     * Puts a product on sale, back to draft, or into the archive. Going ACTIVE is refused while the stored product
     * has a {@link #problems problem}, and stamps {@code firstActiveAt} the first time.
     */
    public boolean setStatus(final String orgId, final String productId, final String status) {
        final StoreProduct fresh = forWrite(orgId, productId);
        if (fresh == null) {
            return false;
        }
        final ProductStatus wanted = MoneyForms.parse(ProductStatus.class, status);
        if (wanted == null) {
            return PageFeedback.refuse(Text.get("feedback.storeProducts.statusUnknown"));
        }
        if (fresh.getStatus() == wanted) {
            return true;
        }
        final ProductStatus was = fresh.getStatus();
        fresh.setStatus(wanted);
        final List<Problem> found = problemsOf(orgId, fresh, fresh.getPictures(), fresh.getTripIds());
        if (wanted == ProductStatus.ACTIVE && !found.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.shared.notSaved"), found.get(0).message());
        }
        final String dropped = dropLostTrips(orgId, fresh);
        stampFirstActive(fresh);
        return put(fresh, "Product '" + fresh.getTitle() + "': status " + was + " -> " + wanted + dropped);
    }

    /**
     * A DRAFT copy of a product: new product and variant ids, no pictures (their objects belong to the original),
     * never offered, at the end of the list.
     */
    public boolean duplicate(final String orgId, final String productId) {
        final StoreProduct source = forWrite(orgId, productId);
        if (source == null) {
            return false;
        }
        final List<StoreProduct> all = DAO.getInstance().getStoreProducts(orgId, Cached.NO);
        final StoreProduct copy = StoreProductDrafts.copyOf(source);
        copy.setProductId(newProductId(all));
        copy.setTitle(cut(Text.get("feedback.storeProducts.copyTitle", source.getTitle()), MAX_TITLE));
        copy.setStatus(ProductStatus.DRAFT);
        copy.setFirstActiveAt(null);
        copy.setFeatured(false);
        copy.setPictures(new ArrayList<>());
        copy.getVariants().forEach(StoreProductCommands::forgetIdentity);
        assignVariantIds(copy, null, all);
        copy.setSlug(uniqueSlug(copy.getTitle(), copy.getProductId(), all));
        copy.setSortOrder(lastSortOrder(all) + 1);
        final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        copy.setCreated(now);
        copy.setCreatedBy(callerSource.get().personId());
        copy.setVersion(0L);
        return put(copy, "Product '" + copy.getTitle() + "' created as a copy of product:" + productId);
    }

    /**
     * Deletes a product for good, with its stored pictures: only one that was never offered
     * ({@link StoreProduct#isDeletable()}), since anything an order may name is archived instead.
     */
    public boolean delete(final String orgId, final String productId) {
        final StoreProduct fresh = forWrite(orgId, productId);
        if (fresh == null) {
            return false;
        }
        if (!fresh.isDeletable()) {
            return PageFeedback.refuse(Text.get("feedback.storeProducts.notDeletable"));
        }
        if (!deleteRow(orgId, productId)) {
            return PageFeedback.refuse(Text.get("feedback.storeProducts.notDeleted"));
        }
        // After the row stopped naming them, so a failure leaves an unreferenced object, never a broken picture.
        final int objects = pictureCommands == null ? 0 : pictureCommands.deleteAllFor(fresh);
        auditSource.get().store(orgId, "product:" + productId, true,
                "Product '" + fresh.getTitle() + "' deleted (never offered; " + objects + " picture objects removed)");
        return true;
    }

    /**
     * Moves a product {@code delta} places in the list (negative = earlier). Products may share a sort order
     * (every new one used to start at 0), so the whole list is renumbered 1..n in its new order and each row whose
     * number changed is saved: after the first move the numbers are distinct and a move writes two rows.
     */
    public boolean move(final String orgId, final String productId, final int delta) {
        if (forWrite(orgId, productId) == null) {
            return false;
        }
        final List<StoreProduct> ordered = new ArrayList<>(DAO.getInstance().getStoreProducts(orgId, Cached.NO));
        final int from = indexOfProduct(ordered, productId);
        final int to = Math.max(0, Math.min(from + delta, ordered.size() - 1));
        if (from < 0 || from == to) {
            return from >= 0;
        }
        ordered.add(to, ordered.remove(from));
        for (int i = 0; i < ordered.size(); i++) {
            final StoreProduct row = ordered.get(i);
            if (row.getSortOrder() != i + 1 && !renumber(row, i + 1)) {
                return false;
            }
        }
        auditSource.get().store(orgId, "product:" + productId, true,
                "Product moved to position " + (to + 1) + " of " + ordered.size());
        return true;
    }

    // ------------------------------------------------------------------ menus

    /** {@link TaxCategory} names, for a select. */
    public List<String> taxCategories() {
        return Arrays.stream(TaxCategory.values()).map(Enum::name).toList();
    }

    /** {@link ProductVisibility} names, for a select. */
    public List<String> visibilities() {
        return Arrays.stream(ProductVisibility.values()).map(Enum::name).toList();
    }

    /** {@link ProductStatus} names, for a select and the list's filter. */
    public List<String> statuses() {
        return Arrays.stream(ProductStatus.values()).map(Enum::name).toList();
    }

    /** The {@link ProductKind} names a store may choose today: DIGITAL is reserved. */
    public List<String> kinds() {
        return List.of(ProductKind.PHYSICAL.name(), ProductKind.SERVICE.name());
    }

    /** What a menu calls a {@link TaxCategory} name; blank for an unknown one. */
    public String taxCategoryLabel(final String name) {
        final TaxCategory value = MoneyForms.parse(TaxCategory.class, name);
        return value == null ? "" : value.getLabel();
    }

    /** What a menu calls a {@link ProductVisibility} name; blank for an unknown one. */
    public String visibilityLabel(final String name) {
        final ProductVisibility value = MoneyForms.parse(ProductVisibility.class, name);
        return value == null ? "" : value.getLabel();
    }

    /** What a menu calls a {@link ProductStatus} name; blank for an unknown one. */
    public String statusLabel(final String name) {
        final ProductStatus value = MoneyForms.parse(ProductStatus.class, name);
        return value == null ? "" : value.getLabel();
    }

    /** What a menu calls a {@link ProductKind} name; blank for an unknown one. */
    public String kindLabel(final String name) {
        final ProductKind value = MoneyForms.parse(ProductKind.class, name);
        return value == null ? "" : value.getLabel();
    }

    /** The store's categories, in settings order: what the editor's Category menu offers. */
    public List<String> categoryChoices(final String orgId) {
        return access.canManageItems(orgId) ? List.copyOf(access.settingsOf(orgId).getCategories()) : List.of();
    }

    /**
     * THIS organization's trips a product may name (id and title), the ones still ahead first (soonest first),
     * then the past ones (latest first). One read of the organization's own trip index: never another
     * organization's trip, whatever the caller can see elsewhere. Empty for a caller who may not manage items.
     */
    public List<Choice> tripChoices(final String orgId) {
        if (!access.canManageItems(orgId)) {
            return List.of();
        }
        return RequestMemo.get(TRIPS_MEMO + orgId, () -> readTripChoices(orgId));
    }

    private List<Choice> readTripChoices(final String orgId) {
        // MEMBER admits whoever the org hub admits, which a store grant does: the list is the org's own trips.
        final OrgSet own = OrgSet.one(orgId, callerSource.get(), OrgSet.Need.MEMBER);
        final LocalDateTime now = LocalDateTime.now();
        final List<Trip> trips = new ArrayList<>(
                DAO.getInstance().listTrips(own, TripWindow.recent(MAX_TRIP_CHOICES), Cached.YES));
        trips.sort(Comparator.comparing((Trip trip) -> isPast(trip, now))
                .thenComparingLong(trip -> tripSortKey(trip, now)));
        return trips.stream().map(trip -> MoneyForms.choice(trip.getId(), trip.getTitle())).toList();
    }

    private static boolean isPast(final Trip trip, final LocalDateTime now) {
        return trip.getEndDate() != null && trip.getEndDate().isBefore(now);
    }

    /** Seconds from now to the trip's start, as a distance: the nearest trip first on either side of today. */
    private static long tripSortKey(final Trip trip, final LocalDateTime now) {
        return trip.getStartDate() == null ? Long.MAX_VALUE
                : Math.abs(Duration.between(now, trip.getStartDate()).getSeconds());
    }

    // ------------------------------------------------------------------ the editor's draft

    /**
     * Opens the editor's draft: a working copy of the stored product, or a new DRAFT product for a blank id
     * (which gets its id at its first save).
     *
     * @return the draft's token, for the view to keep; null after saying why not.
     */
    public String openDraft(final String orgId, final String productId) {
        final Person.Id owner = callerSource.get().personId();
        if (owner == null || !access.canManageItems(orgId)) {
            PageFeedback.error(Text.get("feedback.storeProducts.notAllowed"));
            return null;
        }
        if (productId == null || productId.isBlank()) {
            return drafts.open(orgId, owner, blankProduct(orgId));
        }
        final StoreProduct stored = DAO.getInstance().getStoreProduct(orgId, productId.trim(), Cached.NO)
                .orElse(null);
        if (stored == null) {
            PageFeedback.error(Text.get("feedback.storeProducts.productGone"));
            return null;
        }
        final StoreProduct working = StoreProductDrafts.copyOf(stored);
        StoreVariantGrid.ensureOne(working);
        return drafts.open(orgId, owner, working);
    }

    /**
     * The draft's working copy, the SAME object every request, for the editor's inputs to bind into; null when
     * the draft expired, is another person's or organization's, or the caller may no longer manage items (the
     * page then starts over with {@link #openDraft}).
     */
    public StoreProduct draft(final String orgId, final String token) {
        return access.canManageItems(orgId) ? drafts.get(orgId, token, callerSource.get().personId()) : null;
    }

    /** The id of the draft's product: null for a new product until its first save, and for no draft. */
    public String productId(final String orgId, final String token) {
        return access.canManageItems(orgId) ? drafts.productIdOf(orgId, token, callerSource.get().personId()) : null;
    }

    /** Whether the draft holds changes that are not saved; false for no draft. */
    public boolean isDirty(final String orgId, final String token) {
        return access.canManageItems(orgId) && drafts.isDirty(orgId, token, callerSource.get().personId());
    }

    /** Ends the draft without saving (Cancel, or leaving after a save); false when there was none. */
    public boolean discardDraft(final String orgId, final String token) {
        return drafts.discard(orgId, token, callerSource.get().personId());
    }

    /**
     * What keeps the draft from being saved, as whole sentences with the tab each belongs to; empty when it is
     * ready, and for no draft. The same list {@link #saveDraft} refuses on.
     */
    public List<Problem> problems(final String orgId, final String token) {
        final StoreProduct product = draft(orgId, token);
        return product == null ? List.of() : problemsOf(orgId, product, product.getPictures(),
                drafts.openedTripIds(orgId, token, callerSource.get().personId()));
    }

    /** Whether one editor tab has a {@link #problems problem}: its validity dot. */
    public boolean tabHasProblem(final String orgId, final String token, final String tab) {
        return problems(orgId, token).stream().anyMatch(problem -> problem.tab().equals(tab));
    }

    /**
     * The stored pictures of the draft's product, for the Pictures tab (URLs through
     * {@code storePictures.url(picture, width)}); empty for a new product, which takes pictures once saved.
     */
    public List<TripPicture> pictures(final String orgId, final String token) {
        final String id = productId(orgId, token);
        return (id == null || pictureCommands == null) ? List.of() : pictureCommands.picturesOf(orgId, id);
    }

    /** The draft's variants as the rows of the editor's table, in grid order; empty for no draft. */
    public List<VariantRow> variantRows(final String orgId, final String token) {
        final StoreProduct product = draft(orgId, token);
        return product == null ? List.of() : product.getVariants().stream().map(VariantRow::new).toList();
    }

    /**
     * Saves the draft: validated, the description cleaned, the slug made unique, new ids checked against the
     * whole organization, then one versioned put. The draft stays open on the saved row (its id, version and
     * cleaned text), so the page may go on editing or leave with {@link #discardDraft}.
     */
    public boolean saveDraft(final String orgId, final String token) {
        final StoreProduct working = draft(orgId, token);
        if (working == null) {
            return PageFeedback.refuse(Text.get("feedback.storeProducts.draftExpired"));
        }
        final String id = productId(orgId, token);
        final StoreProduct stored = (id == null) ? null
                : DAO.getInstance().getStoreProduct(orgId, id, Cached.NO).orElse(null);
        if (id != null && stored == null) {
            return PageFeedback.refuse(Text.get("feedback.storeProducts.productGone"));
        }
        if (stored != null && stored.getVersion() != working.getVersion()) {
            return PageFeedback.refuse(Text.get("feedback.shared.savedBySomeoneElse"));
        }
        // Judged as typed, before the copy: a row's own reader would quietly turn a negative price into zero.
        final List<Problem> found = problemsOf(orgId, working, stored == null ? List.of() : stored.getPictures(),
                stored == null ? List.of() : stored.getTripIds());
        if (!found.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.shared.notSaved"), found.get(0).message());
        }
        final StoreProduct toSave = StoreProductDrafts.copyOf(working);
        final String description = RichTextHtml.clean(toSave.getDescriptionHtml());
        toSave.setDescriptionHtml(description.isBlank() ? null : description);
        final String dropped = dropLostTrips(orgId, toSave);
        prepare(orgId, toSave, stored);
        if (!put(toSave, changes(stored, toSave) + dropped)) {
            return false;
        }
        drafts.saved(token, toSave);
        return true;
    }

    // ------------------------------------------------------------------ the editor's commands

    /**
     * Adds an option ("Size") with its values, one per line or separated by commas, and regenerates the variant
     * grid: each variant there was becomes its combination with the FIRST new value (same id, price and SKU) and
     * is copied, under a new id and without the SKU, for each other value.
     */
    public boolean addOption(final String orgId, final String token, final String name, final String values) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        return product != null && said(StoreVariantGrid.addOption(product, name, values));
    }

    /**
     * Removes an option and regenerates the grid: the variants that differed only in that option collapse into
     * one, which keeps the id, price and SKU of the first of them.
     */
    public boolean removeOption(final String orgId, final String token, final int optionIndex) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        return product != null && said(StoreVariantGrid.removeOption(product, optionIndex));
    }

    /**
     * Renames an option or changes its list of values, and regenerates the grid: every combination whose values
     * are all still listed keeps its variant whole; a new value's combinations are new variants at the product's
     * first price. To change how a value is spelled without losing its variants, use {@link #renameOptionValue}.
     */
    public boolean updateOption(final String orgId, final String token, final int optionIndex, final String name,
            final String values) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        return product != null && said(StoreVariantGrid.updateOption(product, optionIndex, name, values));
    }

    /** Respells one value of an option ("Navy" to "Navy Blue") on the option and on every variant that has it. */
    public boolean renameOptionValue(final String orgId, final String token, final int optionIndex,
            final String from, final String to) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        return product != null && said(StoreVariantGrid.renameValue(product, optionIndex, from, to));
    }

    /** Draws a value as a color swatch (a hex color such as {@code #1f2a44}); a blank color makes it a pill again. */
    public boolean setSwatch(final String orgId, final String token, final int optionIndex, final String value,
            final String color) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        return product != null && said(StoreVariantGrid.setSwatch(product, optionIndex, value, color));
    }

    /** Marks one combination as sold or not sold (shown struck on the product page). */
    public boolean setVariantActive(final String orgId, final String token, final String variantId,
            final boolean active) {
        final StoreVariant variant = variantOrRefuse(orgId, token, variantId);
        if (variant != null) {
            variant.setActive(active);
        }
        return variant != null;
    }

    /** Sets EVERY variant's price, in cents: the variants table's "Set all prices". */
    public boolean setAllPrices(final String orgId, final String token, final long cents) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        if (product == null || !said(amountProblem(cents))) {
            return false;
        }
        product.getVariants().forEach(variant -> variant.setPriceCents(cents));
        return true;
    }

    /** Sets EVERY variant's "was" price, in cents; 0 clears it. */
    public boolean setAllCompareAt(final String orgId, final String token, final long cents) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        if (product == null || !said(amountProblem(cents))) {
            return false;
        }
        final Long value = (cents == 0L) ? null : Long.valueOf(cents);
        product.getVariants().forEach(variant -> variant.setCompareAtCents(value));
        return true;
    }

    /** One variant's price from a dollars input; blank is $0.00. */
    public boolean setPriceDollars(final String orgId, final String token, final String variantId,
            final BigDecimal dollars) {
        final StoreVariant variant = variantOrRefuse(orgId, token, variantId);
        if (variant == null || !said(amountProblem(StoreMoney.cents(dollars)))) {
            return false;
        }
        variant.setPriceCents(StoreMoney.cents(dollars));
        return true;
    }

    /** One variant's "was" price from a dollars input; blank clears it. */
    public boolean setCompareAtDollars(final String orgId, final String token, final String variantId,
            final BigDecimal dollars) {
        final StoreVariant variant = variantOrRefuse(orgId, token, variantId);
        if (variant == null || !said(amountProblem(StoreMoney.cents(dollars)))) {
            return false;
        }
        variant.setCompareAtCents(dollars == null ? null : Long.valueOf(StoreMoney.cents(dollars)));
        return true;
    }

    /** A variant's price as the dollars a money input shows. */
    public BigDecimal priceDollars(final StoreVariant variant) {
        return variant == null ? BigDecimal.ZERO : StoreMoney.dollars(variant.getPriceCents());
    }

    /** A variant's "was" price as dollars; null for none. */
    public BigDecimal compareAtDollars(final StoreVariant variant) {
        return (variant == null || variant.getCompareAtCents() == null) ? null
                : StoreMoney.dollars(variant.getCompareAtCents());
    }

    /** Dollars from a money input as cents, half up; 0 for blank. For the "set all" inputs. */
    public long dollarsToCents(final BigDecimal dollars) {
        return StoreMoney.cents(dollars);
    }

    /**
     * Names the trips this product is gear for. Only this organization's trips are kept: another organization's
     * trip is dropped and said so, while an id the product has lost (its trip was deleted, or the stored product
     * named it before the trip left this organization) is dropped without a word; an empty list makes it an
     * ordinary product.
     */
    public boolean setTripIds(final String orgId, final String token, final List<String> tripIds) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        if (product == null) {
            return false;
        }
        final Set<String> asked = new LinkedHashSet<>(tripIds == null ? List.<String>of() : tripIds);
        product.setTripIds(new ArrayList<>(StoreCatalog.liveTripIds(orgId, List.copyOf(asked))));
        final List<String> opened = drafts.openedTripIds(orgId, token, callerSource.get().personId());
        return asked.stream().noneMatch(id -> isForeignTrip(orgId, id) && !opened.contains(id))
                || PageFeedback.refuse(Text.get("feedback.storeProducts.tripNotOurs"));
    }

    // ------------------------------------------------------------------ validation

    /**
     * Every reason {@code product} cannot be saved as it is, in tab order. {@code storedTripIds} are the trips the
     * STORED row names (all of them for a row judged as it is stored, none for a new product): an id among them
     * was not typed by whoever saves now ({@link #tripProblems}).
     */
    private List<Problem> problemsOf(final String orgId, final StoreProduct product,
            final List<TripPicture> pictures, final List<String> storedTripIds) {
        final List<Problem> found = new ArrayList<>();
        detailProblems(orgId, product, found);
        pictureProblems(product, pictures, found);
        variantProblems(product, found);
        availabilityProblems(product, found);
        tripProblems(orgId, product, storedTripIds, found);
        return found;
    }

    private void detailProblems(final String orgId, final StoreProduct product, final List<Problem> found) {
        if (product.getTitle() == null || product.getTitle().isBlank()) {
            found.add(new Problem(TAB_DETAILS, Text.get("feedback.storeProducts.titleNeeded")));
        }
        if (tooLong(product.getTitle(), MAX_TITLE)) {
            found.add(new Problem(TAB_DETAILS,
                    Text.get("feedback.storeProducts.titleTooLong", MAX_TITLE)));
        }
        if (tooLong(product.getSubtitle(), MAX_SUBTITLE)) {
            found.add(new Problem(TAB_DETAILS,
                    Text.get("feedback.storeProducts.subtitleTooLong", MAX_SUBTITLE)));
        }
        if (tooLong(product.getDescriptionHtml(), MAX_DESCRIPTION)) {
            found.add(new Problem(TAB_DETAILS,
                    Text.get("feedback.storeProducts.descriptionTooLong", MAX_DESCRIPTION)));
        }
        if (tooLong(product.getPickupNote(), MAX_PICKUP_NOTE)) {
            found.add(new Problem(TAB_DETAILS,
                    Text.get("feedback.storeProducts.pickupNoteTooLong", MAX_PICKUP_NOTE)));
        }
        final String category = product.getCategory();
        if (category != null && !category.isBlank()
                && !access.settingsOf(orgId).getCategories().contains(category.trim())) {
            found.add(new Problem(TAB_DETAILS, Text.get("feedback.storeProducts.categoryUnknown")));
        }
    }

    private static void pictureProblems(final StoreProduct product, final List<TripPicture> pictures,
            final List<Problem> found) {
        final long undescribed = pictures.stream()
                .filter(picture -> picture.getAlt() == null || picture.getAlt().isBlank())
                .count();
        if (product.getStatus() == ProductStatus.ACTIVE && undescribed > 0) {
            found.add(new Problem(TAB_PICTURES, Text.get("feedback.storeProducts.altNeeded", undescribed)));
        }
    }

    private static void variantProblems(final StoreProduct product, final List<Problem> found) {
        final List<StoreVariant> variants = product.getVariants();
        final String largest = MoneyMath.formatCents(MoneyForms.MAX_CENTS);
        if (variants.stream().anyMatch(variant -> amountProblem(variant.getPriceCents()) != null)) {
            found.add(new Problem(TAB_VARIANTS, Text.get("feedback.storeProducts.priceOutOfRange", largest)));
        }
        if (variants.stream().anyMatch(variant -> variant.getCompareAtCents() != null
                && amountProblem(variant.getCompareAtCents()) != null)) {
            found.add(new Problem(TAB_VARIANTS, Text.get("feedback.storeProducts.compareAtOutOfRange", largest)));
        }
        if (product.getStatus() == ProductStatus.ACTIVE && variants.stream().noneMatch(StoreVariant::isActive)) {
            found.add(new Problem(TAB_VARIANTS, Text.get("feedback.storeProducts.noActiveVariant")));
        }
        final String repeated = repeatedSku(variants);
        if (repeated != null) {
            found.add(new Problem(TAB_VARIANTS, Text.get("feedback.storeProducts.duplicateSku", repeated)));
        }
        if (product.getOptions().size() > StoreProduct.MAX_OPTIONS) {
            found.add(new Problem(TAB_VARIANTS,
                    Text.get("feedback.storeProducts.tooManyOptions", StoreProduct.MAX_OPTIONS)));
        }
        if (variants.size() > StoreProduct.MAX_VARIANTS) {
            found.add(new Problem(TAB_VARIANTS,
                    Text.get("feedback.storeProducts.tooManyVariants", variants.size(), StoreProduct.MAX_VARIANTS)));
        }
    }

    private static void availabilityProblems(final StoreProduct product, final List<Problem> found) {
        if (product.getAvailableFrom() != null && product.getAvailableUntil() != null
                && !product.getAvailableUntil().isAfter(product.getAvailableFrom())) {
            found.add(new Problem(TAB_AVAILABILITY, Text.get("feedback.storeProducts.windowOrder")));
        }
        if (product.getMinPerOrder() < 1 || product.getMinPerOrder() > MAX_LINE_QUANTITY) {
            found.add(new Problem(TAB_AVAILABILITY,
                    Text.get("feedback.storeProducts.minOutOfRange", MAX_LINE_QUANTITY)));
        }
        if (product.getMaxPerOrder() < 0) {
            found.add(new Problem(TAB_AVAILABILITY, Text.get("feedback.storeProducts.maxNegative")));
        }
        if (product.getMaxPerOrder() > 0 && product.getMinPerOrder() > product.getMaxPerOrder()) {
            found.add(new Problem(TAB_AVAILABILITY, Text.get("feedback.storeProducts.minOverMax")));
        }
    }

    /**
     * A product is judged by the trips it names that still ARE this organization's ({@link StoreCatalog#liveTripIds}).
     * Nothing rewrites a product when a trip is deleted, or moved to another organization, so an id the product
     * has LOST (its trip is gone, or the stored row named it before the trip left) is not a mistake of whoever
     * saves next: it is ignored here and dropped by the save ({@link #dropLostTrips}). What it leaves behind is
     * said plainly: a product for travelers only whose every trip is lost can be seen by nobody, and says so.
     * Another organization's trip that somebody ADDS is still refused as that.
     */
    private static void tripProblems(final String orgId, final StoreProduct product,
            final List<String> storedTripIds, final List<Problem> found) {
        final List<String> named = product.getTripIds();
        final boolean travelersOfNoTrip = product.getVisibility() == ProductVisibility.TRAVELERS
                && StoreCatalog.liveTripIds(orgId, named).isEmpty();
        final boolean addedForeign = named.stream()
                .anyMatch(id -> isForeignTrip(orgId, id) && !storedTripIds.contains(id));
        final boolean lost = named.stream().anyMatch(
                id -> StoreCatalog.isTripGone(id) || isForeignTrip(orgId, id) && storedTripIds.contains(id));
        if (travelersOfNoTrip && lost) {
            found.add(new Problem(TAB_TRIPS, Text.get("feedback.storeProducts.travelersTripGone")));
        } else if (travelersOfNoTrip) {
            found.add(new Problem(TAB_TRIPS, Text.get("feedback.storeProducts.travelersNeedTrip")));
        }
        if (addedForeign) {
            found.add(new Problem(TAB_TRIPS, Text.get("feedback.storeProducts.tripNotOurs")));
        }
    }

    // Every sentence above is read by a key written out whole, so BundlePolicyTest proves each exists: a key
    // built from a suffix would render ???key??? for a typo and pass every test.

    private static boolean tooLong(final String text, final int max) {
        return text != null && text.trim().length() > max;
    }

    /** Why an amount in cents is not a price, or null: below zero or above the site's largest amount. */
    private static String amountProblem(final long cents) {
        return (cents < 0 || cents > MoneyForms.MAX_CENTS)
                ? Text.get("feedback.storeProducts.amountOutOfRange", MoneyMath.formatCents(MoneyForms.MAX_CENTS))
                : null;
    }

    /** A SKU two variants share, compared without case; null when each is its own. */
    private static String repeatedSku(final List<StoreVariant> variants) {
        final Set<String> seen = new HashSet<>();
        for (final StoreVariant variant : variants) {
            final String sku = variant.getSku() == null ? "" : variant.getSku().trim();
            if (!sku.isEmpty() && !seen.add(sku.toLowerCase(Locale.ROOT))) {
                return sku;
            }
        }
        return null;
    }

    /** Whether a trip id names a trip that exists and is ANOTHER organization's: never a product's to name. */
    private static boolean isForeignTrip(final String orgId, final String tripId) {
        return !StoreCatalog.isTripGone(tripId) && !StoreCatalog.isTripOf(orgId, tripId);
    }

    /**
     * Takes off a row about to be stored every trip id that is not a trip of this organization any more (its trip
     * was deleted, or moved to another organization), each id once, and answers the audit line's note of it
     * (blank for none). Both stored writes of a product's own fields go through here, after the validation that
     * refuses another organization's trip somebody added, so a lost id lasts only until the product's next save.
     */
    private static String dropLostTrips(final String orgId, final StoreProduct row) {
        final List<String> named = new ArrayList<>(new LinkedHashSet<>(row.getTripIds()));
        final List<String> live = StoreCatalog.liveTripIds(orgId, named);
        row.setTripIds(new ArrayList<>(live));
        final int lost = named.size() - live.size();
        return lost == 0 ? "" : "; " + lost + " trip(s) no longer this organization's taken off";
    }

    // ------------------------------------------------------------------ what a save makes of the draft

    /**
     * Turns the validated copy into the row to store: what the draft may never decide is taken from the stored
     * row (pictures, picture references, who created it and when, when it first went on sale), and what must be
     * unique in the organization is made so (the product id, new variant ids, the slug).
     */
    private void prepare(final String orgId, final StoreProduct toSave, final StoreProduct stored) {
        final List<StoreProduct> all = DAO.getInstance().getStoreProducts(orgId, Cached.NO);
        final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        toSave.setOrgId(orgId);
        if (stored == null) {
            toSave.setProductId(newProductId(all));
            toSave.setPictures(new ArrayList<>());
            toSave.getVariants().forEach(variant -> variant.setPictureIndex(null));
            toSave.setFirstActiveAt(null);
            toSave.setCreated(now);
            toSave.setCreatedBy(callerSource.get().personId());
            toSave.setSortOrder(lastSortOrder(all) + 1);
            toSave.setVersion(0L);
        } else {
            toSave.setProductId(stored.getProductId());
            toSave.setFirstActiveAt(stored.getFirstActiveAt());
            toSave.setCreated(stored.getCreated());
            toSave.setCreatedBy(stored.getCreatedBy());
            StoreProductDrafts.carryPictures(stored, toSave);
        }
        StoreVariantGrid.ensureOne(toSave);
        assignVariantIds(toSave, stored, all);
        toSave.setTags(cleanTags(toSave.getTags()));
        final String wanted = (toSave.getSlug() == null) ? toSave.getTitle() : toSave.getSlug();
        toSave.setSlug(uniqueSlug(wanted, toSave.getProductId(), all));
        stampFirstActive(toSave);
        toSave.setUpdated(now);
    }

    /** The first time a product goes on sale is kept for good: from then on it is archived, never deleted. */
    private static void stampFirstActive(final StoreProduct product) {
        if (product.getStatus() == ProductStatus.ACTIVE && product.getFirstActiveAt() == null) {
            product.setFirstActiveAt(LocalDateTime.now(ZoneOffset.UTC));
        }
    }

    /**
     * Gives every variant an id that is its own in the whole ORGANIZATION (a cart line names a variant by its id
     * alone). A variant the stored row already has keeps its id whatever it looks like; any other id is replaced
     * when it is not an id's shape, is another product's, or repeats within this product.
     */
    private static void assignVariantIds(final StoreProduct product, final StoreProduct stored,
            final List<StoreProduct> all) {
        final Set<String> taken = new HashSet<>();
        for (final StoreProduct other : all) {
            if (!other.getProductId().equals(product.getProductId())) {
                other.getVariants().forEach(variant -> taken.add(variant.getVariantId()));
            }
        }
        final Set<String> mine = new HashSet<>();
        for (final StoreVariant variant : product.getVariants()) {
            final String id = variant.getVariantId();
            final boolean kept = stored != null && stored.variant(id) != null;
            final boolean usable = kept || StoreIds.isId(id) && !taken.contains(id);
            if (!usable || !mine.add(id)) {
                variant.setVariantId(freshId(taken, mine));
            }
        }
    }

    /** A new id that is neither another product's nor already this product's; it joins {@code mine}. */
    private static String freshId(final Set<String> taken, final Set<String> mine) {
        String id = StoreIds.newId();
        while (taken.contains(id) || !mine.add(id)) {
            id = StoreIds.newId();
        }
        return id;
    }

    private static String newProductId(final List<StoreProduct> all) {
        String id = StoreIds.newId();
        while (indexOfProduct(all, id) >= 0) {
            id = StoreIds.newId();
        }
        return id;
    }

    /** A copy's variant is a new variant: no SKU or barcode (each is one item's), no picture, a new id later. */
    private static void forgetIdentity(final StoreVariant variant) {
        variant.setVariantId(null);
        variant.setSku(null);
        variant.setBarcode(null);
        variant.setPictureIndex(null);
    }

    /**
     * The address segment made from {@code text} (lowercase letters, digits and dashes; the product id when
     * nothing is left), with a number appended while another product of the organization has the same one.
     */
    static String uniqueSlug(final String text, final String productId, final List<StoreProduct> all) {
        final String plain = MARKS.matcher(Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFD))
                .replaceAll("").toLowerCase(Locale.ROOT);
        final String dashed = NOT_SLUG.matcher(plain).replaceAll("-").replaceAll("^-+|-+$", "");
        final String base = dashed.isEmpty() ? productId.toLowerCase(Locale.ROOT) : cut(dashed, MAX_SLUG);
        String slug = base;
        for (int n = 2; slugTaken(slug, productId, all); n++) {
            slug = base + "-" + n;
        }
        return slug;
    }

    private static boolean slugTaken(final String slug, final String productId, final List<StoreProduct> all) {
        return all.stream().anyMatch(other -> !other.getProductId().equals(productId)
                && slug.equals(other.getSlug()));
    }

    /** Tags as stored: trimmed, each once whatever its case, at most {@value #MAX_TAGS} of {@value #MAX_TAG}. */
    private static List<String> cleanTags(final List<String> tags) {
        final Map<String, String> kept = new LinkedHashMap<>();
        for (final String tag : tags) {
            final String clean = (tag == null) ? "" : cut(tag.trim(), MAX_TAG);
            if (!clean.isEmpty() && kept.size() < MAX_TAGS) {
                kept.putIfAbsent(clean.toLowerCase(Locale.ROOT), clean);
            }
        }
        return new ArrayList<>(kept.values());
    }

    private static int lastSortOrder(final List<StoreProduct> all) {
        return all.stream().mapToInt(StoreProduct::getSortOrder).max().orElse(0);
    }

    private static int indexOfProduct(final List<StoreProduct> all, final String productId) {
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).getProductId().equals(productId)) {
                return i;
            }
        }
        return -1;
    }

    private static String cut(final String text, final int max) {
        return text.length() > max ? text.substring(0, max) : text;
    }

    /** A new product as the editor first shows it: a draft with the one variant every product has. */
    private static StoreProduct blankProduct(final String orgId) {
        final StoreProduct product = StoreProduct.builder().orgId(orgId).minPerOrder(1).build();
        StoreVariantGrid.ensureOne(product);
        return product;
    }

    // ------------------------------------------------------------------ the audit line

    /** What a save changed, for the trail: the status, and each price with its old and new value. */
    private static String changes(final StoreProduct before, final StoreProduct after) {
        final String name = "Product '" + after.getTitle() + "'";
        if (before == null) {
            return name + " created: status " + after.getStatus() + ", " + after.getVariants().size()
                    + " variant(s) from " + MoneyMath.formatCents(lowestPrice(after));
        }
        final List<String> notes = new ArrayList<>();
        if (before.getStatus() != after.getStatus()) {
            notes.add("status " + before.getStatus() + " -> " + after.getStatus());
        }
        int more = 0;
        for (final StoreVariant now : after.getVariants()) {
            final StoreVariant was = before.variant(now.getVariantId());
            final String change = (was == null) ? added(now) : priceChange(was, now);
            if (change != null && notes.size() < MAX_AUDITED_CHANGES) {
                notes.add(change);
            } else if (change != null) {
                more++;
            }
        }
        final long removed = before.getVariants().stream()
                .filter(was -> after.variant(was.getVariantId()) == null).count();
        if (removed > 0) {
            notes.add(removed + " variant(s) removed");
        }
        if (more > 0) {
            notes.add("and " + more + " more price change(s)");
        }
        return notes.isEmpty() ? name + " saved" : name + " saved: " + String.join("; ", notes);
    }

    private static String added(final StoreVariant now) {
        return "variant [" + now.getOptionLabel() + "] added at " + MoneyMath.formatCents(now.getPriceCents());
    }

    private static String priceChange(final StoreVariant was, final StoreVariant now) {
        final List<String> parts = new ArrayList<>();
        if (was.getPriceCents() != now.getPriceCents()) {
            parts.add("price " + MoneyMath.formatCents(was.getPriceCents()) + " -> "
                    + MoneyMath.formatCents(now.getPriceCents()));
        }
        if (!Objects.equals(was.getCompareAtCents(), now.getCompareAtCents())) {
            parts.add("compare-at " + money(was.getCompareAtCents()) + " -> " + money(now.getCompareAtCents()));
        }
        return parts.isEmpty() ? null : "[" + now.getOptionLabel() + "] " + String.join(", ", parts);
    }

    private static String money(final Long cents) {
        return cents == null ? "none" : MoneyMath.formatCents(cents);
    }

    private static long lowestPrice(final StoreProduct product) {
        return product.getVariants().stream().mapToLong(StoreVariant::getPriceCents).min().orElse(0L);
    }

    // ------------------------------------------------------------------ plumbing

    /** The stored product for a by-id command, read fresh; null after saying why (not allowed, or gone). */
    private StoreProduct forWrite(final String orgId, final String productId) {
        if (!access.canManageItems(orgId)) {
            PageFeedback.error(Text.get("feedback.storeProducts.notAllowed"));
            return null;
        }
        final StoreProduct fresh = (productId == null || productId.isBlank()) ? null
                : DAO.getInstance().getStoreProduct(orgId, productId.trim(), Cached.NO).orElse(null);
        if (fresh == null) {
            PageFeedback.error(Text.get("feedback.storeProducts.productGone"));
        }
        return fresh;
    }

    private StoreProduct draftOrRefuse(final String orgId, final String token) {
        final StoreProduct product = draft(orgId, token);
        if (product == null) {
            PageFeedback.error(Text.get("feedback.storeProducts.draftExpired"));
        }
        return product;
    }

    private StoreVariant variantOrRefuse(final String orgId, final String token, final String variantId) {
        final StoreProduct product = draftOrRefuse(orgId, token);
        final StoreVariant variant = (product == null) ? null : product.variant(variantId);
        if (product != null && variant == null) {
            PageFeedback.error(Text.get("feedback.storeProducts.variantGone"));
        }
        return variant;
    }

    /** Growls a refusal sentence; true for none. */
    private static boolean said(final String refusal) {
        return refusal == null || PageFeedback.refuse(refusal);
    }

    private boolean renumber(final StoreProduct row, final int sortOrder) {
        row.setSortOrder(sortOrder);
        row.setUpdated(LocalDateTime.now(ZoneOffset.UTC));
        return store(row);
    }

    /** One versioned put and its audit line; false after saying why. */
    private boolean put(final StoreProduct row, final String auditLine) {
        row.setUpdated(LocalDateTime.now(ZoneOffset.UTC));
        if (!store(row)) {
            return false;
        }
        auditSource.get().store(row.getOrgId(), "product:" + row.getProductId(), true, auditLine);
        return true;
    }

    private boolean store(final StoreProduct row) {
        try {
            return Boolean.TRUE.equals(DAO.getInstance().saveStoreProduct(row))
                    || PageFeedback.refuse(Text.get("feedback.storeProducts.notSaved"));
        } catch (final ConditionalCheckFailedException ex) {
            return PageFeedback.refuse(Text.get("feedback.shared.savedBySomeoneElse"));
        } catch (final IllegalArgumentException ex) {
            // The DAO's row-size refusal: its byte counts are the log's, not the page's.
            log.warn("Product {} of {} not saved: {}", row.getProductId(), row.getOrgId(), ex.getMessage());
            return PageFeedback.refuse(Text.get("feedback.storeProducts.tooLarge"));
        } catch (final IOException | RuntimeException ex) {
            log.error("Saving product {} of {} failed", row.getProductId(), row.getOrgId(), ex);
            return PageFeedback.refuse(Text.get("feedback.storeProducts.notSaved"));
        }
    }

    private static boolean deleteRow(final String orgId, final String productId) {
        try {
            return Boolean.TRUE.equals(DAO.getInstance().deleteStoreProduct(orgId, productId));
        } catch (final RuntimeException ex) {
            log.error("Deleting product {} of {} failed", productId, orgId, ex);
            return false;
        }
    }
}
