package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.LocalObjectStore;
import org.paulsens.trip.media.PhotoProcessor;
import org.paulsens.trip.media.PhotoRejectedException;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * A store product's pictures ({@code docs/store.md}), exposed as {@code #{storePictures}}: one ordered list on
 * {@link StoreProduct#getPictures()}, at most {@link StoreProduct#MAX_PICTURES}, the first being the card's.
 * {@code StorePictureUploadBean} is the upload dialog's side and calls {@link #add}.
 *
 * <p><b>Storage.</b> Each picture is cut SQUARE ({@link #ASPECT}) and stored as three JPEGs
 * ({@link TripPicture#WIDTHS}) under {@code storePictures/{orgId}/{productId}/{millis}-{width}.jpg}
 * ({@link MediaCommands#STORE_PICTURES_PREFIX}, reserved), CDN-served and public by URL like a trip's pictures;
 * {@link PictureStore} is the code the two share. Local mode keeps the bytes in a capped in-memory store behind
 * {@code web/StorePictureServlet}.
 *
 * <p><b>Writes go straight to the stored row, never through the editor's draft.</b> Every write is {@link #write}:
 * a FRESH read, the gate and the limit asked again of that read, one change, and a versioned put, tried up to
 * {@value #ATTEMPTS} times when another write wins the race. There is NO JVM lock (two tasks run during a deploy):
 * the conditional put is the exclusion. An add cuts and stores its renditions FIRST and deletes them again when
 * the row never took them. A successful write is carried into the open editor drafts of that product
 * ({@link StoreProductDrafts#pictureWrite}).
 *
 * <p><b>A variant's picture is a position</b> in the list ({@link StoreVariant#getPictureIndex()}), so every
 * change of the list re-points the variants by the picture's KEY ({@link #changePictures}): a removed picture
 * clears its variants, a moved one keeps them.
 *
 * <p><b>Who.</b> {@code StoreAccess.canManageItems}, asked on every call and again on each retry.
 */
@Slf4j
@Named("storePictures")
@ApplicationScoped
public class StorePictureCommands {

    /** Every product picture is square: the card, the gallery and the cart thumbnail share one shape. */
    public static final double ASPECT = 1.0d;

    /** The longest alt text kept; a screen reader reads every character of it. */
    public static final int MAX_ALT = 200;

    /** Below this side the 1920 rendition is enlarged by the browser: a warning, never a refusal. */
    static final int MIN_GOOD_SIDE = 1200;

    /** How often a write is tried when another write to the same product wins the versioned put. */
    static final int ATTEMPTS = 3;

    /** Same day-long cache as a trip's pictures: safe because a replacement is always a NEW key. */
    static final long CACHE_SECONDS = 86_400L;

    /** Local-store budget: a picture's three renditions are about 600 KB, so this is about a hundred pictures. */
    static final long LOCAL_STORE_MAX_BYTES = 64L * 1024 * 1024;

    /** Where local mode serves the keys from: {@code web/StorePictureServlet}'s mount, before the key. */
    static final String LOCAL_MOUNT = "/store-pictures/";

    /** {@link #picturesOf}'s per-request memo key, followed by the organization and product ids. */
    private static final String MEMO_PREFIX = "storePictures.memo:";

    /** Static: a bean built with {@code new} for an explicit caller must see the same local bytes. */
    private static final LocalObjectStore LOCAL_STORE = new LocalObjectStore(LOCAL_STORE_MAX_BYTES);

    private final PhotoProcessor processor = new PhotoProcessor();
    private final StoreProductDrafts drafts = StoreProductDrafts.shared();
    private final StoreAccess access;
    private final Supplier<AuditCommands> auditSource;

    @Inject
    private MediaCommands media;

    public StorePictureCommands() {
        this(Caller::bound);
    }

    /** Test and REST seam: the caller every gate is asked for. */
    public StorePictureCommands(final Supplier<Caller> callerSource) {
        this.access = new StoreAccess(callerSource);
        this.auditSource = AuditCommands::new;
    }

    void setMediaForTest(final MediaCommands mediaCommands) {
        this.media = mediaCommands;
    }

    /** How an add turned out: the stored picture and an optional low-resolution warning, or why there is none. */
    public record Added(TripPicture picture, String warning, String refusal) {

        public boolean isOk() {
            return picture != null;
        }

        static Added refused(final String why) {
            return new Added(null, null, why);
        }
    }

    // ------------------------------------------------------------------ reads

    /** The URL a browser loads one rendition from (480, 960 or 1920): the CDN, or the local servlet. */
    public String url(final TripPicture picture, final int width) {
        return PictureStore.url(media, this::localBase, picture, width);
    }

    /** The cover's URL at {@code width}; null for a product with no picture (a designed state). */
    public String coverUrl(final StoreProduct product, final int width) {
        return (product == null || product.getCover() == null) ? null : url(product.getCover(), width);
    }

    /** A picture's {@code srcset}: every stored rendition with its real width. */
    public String srcset(final TripPicture picture) {
        return srcsetUpTo(picture, TripPicture.WIDTHS.getLast());
    }

    /** {@link #srcset} without the renditions wider than {@code maxWidth}: a card never needs the 1920 copy. */
    public String srcsetUpTo(final TripPicture picture, final int maxWidth) {
        return PictureStore.srcsetUpTo(picture, maxWidth, width -> url(picture, width));
    }

    /**
     * A picture's alternative text, the one rule for it: its own description, else the product's title, else
     * blank. A product on sale must describe its pictures (the editor's validation), so the fallback is for
     * drafts and for rows written before the rule.
     */
    public String altOf(final TripPicture picture, final StoreProduct product) {
        if (picture != null && picture.getAlt() != null && !picture.getAlt().isBlank()) {
            return picture.getAlt();
        }
        return (product == null || product.getTitle() == null) ? "" : product.getTitle();
    }

    /**
     * The STORED product's pictures, read fresh, for the editor's Pictures tab: what is saved, never the draft's
     * copy. Empty for a caller who may not manage items, a blank product id (a new product) and an unknown one.
     * Kept for the request, and a write of this request puts its saved list there, which is also what the page
     * must show after it (a read right after a write can be stale).
     */
    public List<TripPicture> picturesOf(final String orgId, final String productId) {
        if (productId == null || productId.isBlank() || !access.canManageItems(orgId)) {
            return List.of();
        }
        return RequestMemo.get(memoKey(orgId, productId), () -> storedPictures(orgId, productId));
    }

    /** Whether the product already holds {@link StoreProduct#MAX_PICTURES}, which disables the Add button. */
    public boolean isFull(final String orgId, final String productId) {
        return picturesOf(orgId, productId).size() >= StoreProduct.MAX_PICTURES;
    }

    /** Local-mode read-back, for the store-picture servlet's GET. Empty when remote or unknown. */
    public Optional<byte[]> localGet(final String key) {
        return LOCAL_STORE.get(key);
    }

    // ------------------------------------------------------------------ writes

    /**
     * Adds one picture at the END of the list (the first one is therefore the card's): cut square from the
     * ORIGINAL bytes (null rect = the largest centered square), stored at every width, then appended to the
     * stored row by {@link #write}. The early checks only save seconds of image work; the row that is saved is
     * read after it, and the gate and the limit are asked again of that read.
     */
    public Added add(final String orgId, final String productId, final byte[] original,
            final PhotoProcessor.CropRect rect, final String alt) {
        final String early = addRefusal(orgId, stored(orgId, productId));
        if (early != null) {
            return Added.refused(early);
        }
        final PhotoProcessor.PictureRenditions renditions;
        try {
            renditions = processor.processPicture(original, rect, ASPECT, TripPicture.WIDTHS);
        } catch (final PhotoRejectedException ex) {
            return Added.refused(Text.get("feedback.photoUploadBean.rejected.picture", ex.getMessage()));
        }
        final String stem = MediaCommands.STORE_PICTURES_PREFIX + orgId + "/" + productId + "/"
                + PictureStore.nextStamp();
        final TripPicture picture = PictureStore.pictureOf(stem, PictureStore.cleanAlt(alt, MAX_ALT), renditions);
        if (!PictureStore.storeAll(media, LOCAL_STORE, picture, renditions.jpegs(), CACHE_SECONDS)) {
            PictureStore.removeAll(media, LOCAL_STORE, picture);
            return Added.refused(Text.get("feedback.tripPictureCommands.notStored"));
        }
        final String refusal = write(orgId, productId, fresh -> append(fresh, picture), "Picture added: " + stem);
        if (refusal != null) {
            // The row never named them: nothing else will, so the renditions go again.
            PictureStore.removeAll(media, LOCAL_STORE, picture);
            return Added.refused(refusal);
        }
        return new Added(picture, smallWarning(renditions), null);
    }

    /** Permanently removes one picture: off the stored row first, then out of the store and the CDN. */
    public boolean remove(final String orgId, final String productId, final String key) {
        final TripPicture[] removed = new TripPicture[1];
        final String refusal = write(orgId, productId, fresh -> detach(fresh, key, removed),
                "Picture removed: " + key);
        if (refusal != null) {
            return PageFeedback.refuse(refusal);
        }
        PictureStore.removeAll(media, LOCAL_STORE, removed[0]);
        return true;
    }

    /** Moves one picture {@code delta} places (negative = earlier), clamped into the list; position 0 is the card's. */
    public boolean move(final String orgId, final String productId, final String key, final int delta) {
        return said(write(orgId, productId, fresh -> shift(fresh, key, delta), "Picture moved by " + delta + ": "
                + key));
    }

    /** Sets one picture's description (its alt text), capped at {@value #MAX_ALT} characters; blank clears it. */
    public boolean setAlt(final String orgId, final String productId, final String key, final String alt) {
        return said(write(orgId, productId, fresh -> describe(fresh, key, alt), "Picture described: " + key));
    }

    /** Points a variant at one of the product's pictures; a blank key clears it (the cover is shown). */
    public boolean setVariantPicture(final String orgId, final String productId, final String variantId,
            final String key) {
        return said(write(orgId, productId, fresh -> point(fresh, variantId, key),
                "Variant " + variantId + " shows picture " + (key == null || key.isBlank() ? "(none)" : key)));
    }

    /**
     * Java-only, for the product delete: every object the row names, then a sweep of whatever is left under the
     * product's folder (an upload whose row save failed). No row write and no audit: the row is about to go.
     *
     * @return how many stored objects were removed.
     */
    public int deleteAllFor(final StoreProduct product) {
        int removed = 0;
        for (final TripPicture picture : product.getPictures()) {
            PictureStore.removeAll(media, LOCAL_STORE, picture);
            removed += TripPicture.WIDTHS.size();
        }
        return removed + PictureStore.removeByPrefix(media, LOCAL_STORE,
                MediaCommands.STORE_PICTURES_PREFIX + product.getOrgId() + "/" + product.getProductId() + "/");
    }

    // ------------------------------------------------------------------ the one write

    /**
     * Every picture write: the fresh row, the gate, {@code change} (which answers a refusal or null), a versioned
     * put. A put that loses to another write is tried again from a new read, {@value #ATTEMPTS} times in all;
     * nothing else is retried.
     *
     * @return null when saved, else the sentence saying why not.
     */
    private String write(final String orgId, final String productId, final Function<StoreProduct, String> change,
            final String what) {
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            if (!access.canManageItems(orgId)) {
                return Text.get("feedback.storeProducts.notAllowed");
            }
            final StoreProduct fresh = stored(orgId, productId);
            if (fresh == null) {
                return Text.get("feedback.storeProducts.productGone");
            }
            final String refusal = change.apply(fresh);
            if (refusal != null) {
                return refusal;
            }
            final long before = fresh.getVersion();
            fresh.setUpdated(LocalDateTime.now(ZoneOffset.UTC));
            try {
                if (!Boolean.TRUE.equals(DAO.getInstance().saveStoreProduct(fresh))) {
                    return Text.get("feedback.storeProducts.notSaved");
                }
            } catch (final ConditionalCheckFailedException ex) {
                // Another write (an upload beside this one, the editor's Save) got there first: read again.
                continue;
            } catch (final IllegalArgumentException ex) {
                log.warn("Product {} of {} is too large to take a picture change: {}", productId, orgId,
                        ex.getMessage());
                return Text.get("feedback.storeProducts.tooLarge");
            } catch (final IOException | RuntimeException ex) {
                log.error("Saving the pictures of product {} of {} failed", productId, orgId, ex);
                return Text.get("feedback.storeProducts.notSaved");
            }
            wrote(fresh, before, what);
            return null;
        }
        return Text.get("feedback.storePictures.busy");
    }

    /** After a stored write: the open editors, this request's memo, and the organization's trail. */
    private void wrote(final StoreProduct saved, final long before, final String what) {
        drafts.pictureWrite(saved, before);
        RequestMemo.put(RequestMemo.facesRequestMap(), memoKey(saved.getOrgId(), saved.getProductId()),
                List.copyOf(saved.getPictures()));
        auditSource.get().store(saved.getOrgId(), "product:" + saved.getProductId(), true,
                what + " (product '" + saved.getTitle() + "')");
    }

    private static boolean said(final String refusal) {
        return refusal == null || PageFeedback.refuse(refusal);
    }

    // ------------------------------------------------------------------ the changes

    private String addRefusal(final String orgId, final StoreProduct product) {
        if (!access.canManageItems(orgId)) {
            return Text.get("feedback.storeProducts.notAllowed");
        }
        if (product == null) {
            return Text.get("feedback.storeProducts.productGone");
        }
        return product.getPictures().size() >= StoreProduct.MAX_PICTURES ? limitReached() : null;
    }

    private static String append(final StoreProduct fresh, final TripPicture picture) {
        if (fresh.getPictures().size() >= StoreProduct.MAX_PICTURES) {
            return limitReached();
        }
        fresh.getPictures().add(picture);
        return null;
    }

    private static String detach(final StoreProduct fresh, final String key, final TripPicture[] removed) {
        final int index = indexOf(fresh.getPictures(), key);
        if (index < 0) {
            return Text.get("feedback.storePictures.pictureGone");
        }
        final List<TripPicture> left = new ArrayList<>(fresh.getPictures());
        removed[0] = left.remove(index);
        changePictures(fresh, left);
        return null;
    }

    private static String shift(final StoreProduct fresh, final String key, final int delta) {
        final int index = indexOf(fresh.getPictures(), key);
        if (index < 0) {
            return Text.get("feedback.storePictures.pictureGone");
        }
        final List<TripPicture> moved = new ArrayList<>(fresh.getPictures());
        final TripPicture picture = moved.remove(index);
        moved.add(Math.max(0, Math.min(index + delta, moved.size())), picture);
        changePictures(fresh, moved);
        return null;
    }

    private static String describe(final StoreProduct fresh, final String key, final String alt) {
        final int index = indexOf(fresh.getPictures(), key);
        if (index < 0) {
            return Text.get("feedback.storePictures.pictureGone");
        }
        fresh.getPictures().get(index).setAlt(PictureStore.cleanAlt(alt, MAX_ALT));
        return null;
    }

    private static String point(final StoreProduct fresh, final String variantId, final String key) {
        final StoreVariant variant = fresh.variant(variantId);
        if (variant == null) {
            return Text.get("feedback.storeProducts.variantGone");
        }
        if (key == null || key.isBlank()) {
            variant.setPictureIndex(null);
            return null;
        }
        final int index = indexOf(fresh.getPictures(), key);
        if (index < 0) {
            return Text.get("feedback.storePictures.pictureGone");
        }
        variant.setPictureIndex(index);
        return null;
    }

    /**
     * Replaces the product's picture list and re-points every variant at the SAME picture's new position, found
     * by its key; a variant whose picture is no longer in the list shows none (the cover).
     */
    static void changePictures(final StoreProduct product, final List<TripPicture> changed) {
        final List<TripPicture> old = product.getPictures();
        for (final StoreVariant variant : product.getVariants()) {
            final Integer was = variant.getPictureIndex();
            final int now = (was == null || was < 0 || was >= old.size()) ? -1
                    : indexOf(changed, old.get(was).getKey());
            variant.setPictureIndex(now < 0 ? null : Integer.valueOf(now));
        }
        product.setPictures(changed);
    }

    private static int indexOf(final List<TripPicture> pictures, final String key) {
        for (int i = 0; i < pictures.size(); i++) {
            if (pictures.get(i).getKey() != null && pictures.get(i).getKey().equals(key)) {
                return i;
            }
        }
        return -1;
    }

    /** The sentence for a product that already holds every picture it may. */
    static String limitReached() {
        return Text.get("feedback.storePictures.limitReached", StoreProduct.MAX_PICTURES);
    }

    /** The warning for a cut too small for the widest rendition, or null when it is big enough. */
    private static String smallWarning(final PhotoProcessor.PictureRenditions renditions) {
        if (renditions.width() >= MIN_GOOD_SIDE && renditions.height() >= MIN_GOOD_SIDE) {
            return null;
        }
        return Text.get("feedback.storePictures.lowResolution", String.valueOf(renditions.width()),
                String.valueOf(renditions.height()), String.valueOf(MIN_GOOD_SIDE));
    }

    // ------------------------------------------------------------------ plumbing

    /** The stored product, read fresh by {@code (orgId, productId)}: another organization's id finds nothing. */
    private static StoreProduct stored(final String orgId, final String productId) {
        if (orgId == null || orgId.isBlank() || productId == null || productId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getStoreProduct(orgId, productId, Cached.NO).orElse(null);
    }

    private static List<TripPicture> storedPictures(final String orgId, final String productId) {
        final StoreProduct product = stored(orgId, productId);
        return product == null ? List.of() : List.copyOf(product.getPictures());
    }

    private static String memoKey(final String orgId, final String productId) {
        return MEMO_PREFIX + orgId + ":" + productId;
    }

    private String localBase() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        return (ctx == null ? "" : ctx.getExternalContext().getRequestContextPath()) + LOCAL_MOUNT;
    }
}
