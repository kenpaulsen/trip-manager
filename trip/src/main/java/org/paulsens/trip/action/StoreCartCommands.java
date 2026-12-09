package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.EnumLabels;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.QuoteLine;
import org.paulsens.trip.store.QuoteNotice;
import org.paulsens.trip.store.QuoteProblem;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.store.StoreQuotes;
import org.paulsens.trip.store.Viewer;

/**
 * One organization's cart ({@code docs/store.md}, "The cart" and "Bean contract"): what is in it, what it costs,
 * and the commands that change it. The cart is the visitor's cookie ({@link StoreCartCookies}) and nothing
 * else, so every method works for somebody who is not signed in and none of them creates a session.
 *
 * <p>This bean prices nothing itself: {@link StoreQuotes#quote} does, and a command that adds or raises a
 * quantity runs the cart it is about to write through the same rules, so what the cart refuses is what
 * checkout would refuse. What a store adds AROUND that pure function (the pickup location a buyer with one
 * choice has made, the problem of a store that is not open) is written once, in {@link #priced}: the cart page
 * ({@link #quote}, {@link #quoteAt}), both REST quotes ({@link #quoteOf}, {@link #quoteFor}) and checkout's
 * start all go through it, so they cannot disagree about a price. Each command says what happened in one whole
 * sentence through {@link PageFeedback}, which is what the page's {@code aria-live} status reads out.
 *
 * <p>{@link #count} reads the cookie ALONE: it is drawn in the top bar of every page, and a page that has
 * nothing to do with the store must not pay a catalog read for it.
 */
@Named("storeCart")
@ApplicationScoped
public class StoreCartCommands {

    /** The request memo of a priced cart, before the organization, the viewer, the pickup and the cart text. */
    private static final String QUOTE_MEMO = "storeCart.quote:";
    /** The request memo of what this request added, before the org id. */
    private static final String ADDED_MEMO = "storeCart.added:";
    private static final String PROBLEM_TEXT = "feedback.storeCart.problem";
    private static final String NOTICE_TEXT = "feedback.storeCart.notice";
    private static final String EXEMPT_TEXT = "feedback.storeCart.exempt.";
    /** An order window that closes this late in the day is worded by its day alone ("Order by March 1"). */
    private static final LocalTime END_OF_DAY = LocalTime.of(23, 59);
    /** What {@link #setQty} refuses to RAISE a quantity into; lowering one is how a buyer mends a cart. */
    private static final Set<QuoteProblem.Code> RAISING_REFUSED = Set.of(QuoteProblem.Code.ABOVE_MAXIMUM,
            QuoteProblem.Code.OUT_OF_STOCK);
    /** The most digits of a typed order-sheet quantity that are parsed; any longer number is over every limit. */
    private static final int SHEET_DIGITS = 9;

    private final StoreAccess storeAccess;
    private final Supplier<Instant> clock;

    public StoreCartCommands() {
        this(Caller::bound);
    }

    /** The REST edge's constructor: the caller comes from the request. */
    public StoreCartCommands(final Supplier<Caller> callerSource) {
        this(new StoreAccess(callerSource), Instant::now);
    }

    /**
     * For a caller that already holds the store's gate: the anonymous storefront's is built on a caller source
     * that throws, and its quote must be priced through that same gate ({@link #quoteFor}).
     */
    public StoreCartCommands(final StoreAccess storeAccess) {
        this(storeAccess, Instant::now);
    }

    /** Test seam. */
    StoreCartCommands(final StoreAccess storeAccess, final Supplier<Instant> clock) {
        this.storeAccess = storeAccess;
        this.clock = clock;
    }

    /**
     * What the request just put in the cart, as the product page's "Added to your cart" panel shows it. After an
     * {@link #addAll} of several variants it is their sum: {@code optionLabel} is then blank and
     * {@code unitCents} the first one's.
     *
     * @param variantId   the (first) variant added.
     * @param productId   its product.
     * @param title       the product's title.
     * @param optionLabel the variant's options ("M / Navy"); "" for none, and for several variants.
     * @param qty         how many this request added.
     * @param lineQty     how many of them the cart now holds.
     * @param unitCents   the price of one, now.
     * @param lineCents   what the cart's lines of them come to, before tax.
     * @param pictureKey  the stem of the picture to show (the variant's own, else the product's first); null for
     *                    a product without one.
     * @param picture     that picture, for {@code storePictures.url}; null with {@code pictureKey}.
     */
    public record Added(String variantId, String productId, String title, String optionLabel, int qty, int lineQty,
            long unitCents, long lineCents, String pictureKey, TripPicture picture) {
    }

    // ------------------------------------------------------------------ reads

    /** The cart's lines as the cookie holds them; empty for none. */
    public List<CartLine> lines(final String orgId) {
        return StoreCartCookies.lines(orgId);
    }

    /** The cart as {@link CartCodec} text ({@code v1|variantId:qty|...}); "" for an empty cart. Added by slice B. */
    public String linesText(final String orgId) {
        return CartCodec.format(lines(orgId));
    }

    /** How many things are in the cart: the quantities added up, from the cookie alone (no catalog read). */
    public int count(final String orgId) {
        return total(lines(orgId));
    }

    /** How many of one variant the cart holds ("In your cart: 2"); 0 for none. Added by slice B. */
    public int qtyOf(final String orgId, final String variantId) {
        return qtyIn(lines(orgId), variantId);
    }

    /** How many of one product the cart holds, over all its variants; 0 for none. Added by slice B. */
    public int qtyOfProduct(final String orgId, final String productId) {
        final List<CartLine> lines = lines(orgId);
        if (lines.isEmpty() || productId == null || productId.isBlank()) {
            return 0;
        }
        final Set<String> variantIds = DAO.getInstance().getStoreProduct(orgId, productId, Cached.YES)
                .map(StoreProduct::getVariants).orElse(List.of()).stream()
                .map(StoreVariant::getVariantId).filter(Objects::nonNull).collect(Collectors.toSet());
        return lines.stream().filter(line -> variantIds.contains(line.variantId())).mapToInt(CartLine::qty).sum();
    }

    /**
     * The cart priced with no pickup location named: for the store's only open location when it has exactly
     * one, else with the tax still to come ({@code taxKnown()} false while the store collects tax).
     */
    public Quote quote(final String orgId) {
        return quoteAt(orgId, null);
    }

    /** The cart priced for one pickup location; a blank id is {@link #quote}. */
    public Quote quoteAt(final String orgId, final String pickupId) {
        return quoteOf(orgId, lines(orgId), pickupId);
    }

    /**
     * {@code lines} priced as {@code orgId}'s cart for the CALLER ({@code StoreAccess.viewer}: who is signed in
     * decides which products may be bought), for one pickup location or, with a blank id, for the store's only
     * open one. The cart page's quotes are this over the cookie's lines; the signed-in REST quote is this over
     * the lines its body carries.
     */
    public Quote quoteOf(final String orgId, final List<CartLine> lines, final String pickupId) {
        if (orgId == null || orgId.isBlank()) {
            return closed(Quote.none());
        }
        return quoteFor(orgId, lines, pickupId, storeAccess.viewer(orgId));
    }

    /**
     * {@link #quoteOf} for a viewer handed in instead of worked out from the caller: the anonymous storefront
     * prices as {@code Viewer.anonymous()} whoever is calling, so a signed-in visitor gets exactly the answer
     * everybody gets there. This method and everything under it NEVER ask who the caller is (that resource's
     * caller source throws).
     *
     * <p>Kept for the request under the cart's own TEXT, so a command that rewrites the cart (here, or checkout
     * putting a cart back) is seen by the page drawn after it without anybody having to forget an answer; and
     * under the viewer, since signing in changes what may be bought.
     */
    public Quote quoteFor(final String orgId, final List<CartLine> lines, final String pickupId,
            final Viewer viewer) {
        if (orgId == null || orgId.isBlank()) {
            return closed(Quote.none());
        }
        final List<CartLine> cart = (lines == null) ? List.<CartLine>of() : lines;
        final Viewer asked = (viewer == null) ? Viewer.anonymous() : viewer;
        final String pickup = (pickupId == null) ? "" : pickupId.trim();
        final String who = (asked.personId() == null) ? "" : asked.personId().getValue();
        return RequestMemo.get(QUOTE_MEMO + orgId + ":" + who + ":" + pickup + ":" + CartCodec.format(cart),
                () -> price(orgId, cart, pickup, asked));
    }

    /** {@link #priced} on the cached settings and catalog, which is what every quote but checkout's reads. */
    private Quote price(final String orgId, final List<CartLine> lines, final String pickup, final Viewer viewer) {
        if (!storeAccess.isAvailable(orgId)) {
            // Nobody is told anything about a store that does not exist, the lines of a left-over cookie included.
            return closed(Quote.none());
        }
        // An empty cart is priced without reading its catalog.
        final List<StoreProduct> products = lines.isEmpty() ? List.<StoreProduct>of()
                : DAO.getInstance().getStoreProducts(orgId, Cached.YES);
        return priced(storeAccess.settingsOf(orgId), products, lines, pickup, viewer, clock.get(),
                storeAccess.isOpen(orgId));
    }

    /**
     * THE pricing rule around {@link StoreQuotes#quote}, written once: with no pickup location named, the store's
     * only open one (a buyer with one choice has made it); the store's own clock; and {@code STORE_CLOSED} added
     * to the quote of a store that is not open. It takes the settings and catalog it prices FROM, because the
     * callers differ in exactly that: a page and a REST quote hand in the cached rows ({@link #quoteFor}),
     * checkout's start the rows it has just read fresh ({@code StoreCheckoutCommands}, which has also just
     * re-judged {@code open} on them). Nobody else may call {@code StoreQuotes.quote}.
     */
    static Quote priced(final StoreSettings settings, final List<StoreProduct> products, final List<CartLine> lines,
            final String pickupId, final Viewer viewer, final Instant now, final boolean open) {
        final String pickup = (pickupId == null || pickupId.isBlank()) ? solePickupId(settings) : pickupId.trim();
        final Quote quote = StoreQuotes.quote(settings, products, lines, pickup, viewer,
                LocalDateTime.ofInstant(now, settings.zone()));
        return open ? quote : closed(quote);
    }

    private static Quote closed(final Quote quote) {
        return quote.withProblem(QuoteProblem.of(QuoteProblem.Code.STORE_CLOSED));
    }

    /** The store's only open pickup location: a buyer with one choice has made it. Null with none or several. */
    private static String solePickupId(final StoreSettings settings) {
        final List<PickupLocation> open = settings.getOpenPickups();
        return open.size() == 1 ? open.get(0).getId() : null;
    }

    /**
     * What this request added to the cart, or null when it added nothing: the persistent "Added to your cart"
     * panel renders from it. Priced now, by the quote. Added by slice B.
     */
    public Added lastAdded(final String orgId) {
        final Map<String, Object> request = RequestMemo.facesRequestMap();
        if (request == null || !(request.get(ADDED_MEMO + orgId) instanceof List<?> remembered)) {
            return null;
        }
        final List<CartLine> added = remembered.stream().filter(CartLine.class::isInstance)
                .map(CartLine.class::cast).toList();
        final Quote quote = quote(orgId);
        final List<QuoteLine> shown = added.stream().map(line -> lineOf(quote, line.variantId()))
                .filter(line -> line != null && line.known()).toList();
        if (shown.isEmpty()) {
            return null;
        }
        final QuoteLine first = shown.get(0);
        final TripPicture picture = pictureOf(first);
        return new Added(first.variantId(), first.product().getProductId(), first.product().getTitle(),
                shown.size() == 1 ? first.variant().getOptionLabel() : "",
                added.stream().mapToInt(CartLine::qty).sum(), shown.stream().mapToInt(QuoteLine::qty).sum(),
                first.unitCents(), shown.stream().mapToLong(QuoteLine::lineCents).sum(),
                picture == null ? null : picture.getKey(), picture);
    }

    /** The variant's own picture when it names one the product has, else the product's first; null for none. */
    private static TripPicture pictureOf(final QuoteLine line) {
        final Integer index = line.variant().getPictureIndex();
        final List<TripPicture> pictures = line.product().getPictures();
        return (index != null && pictures != null && index >= 0 && index < pictures.size())
                ? pictures.get(index) : line.product().getCover();
    }

    // ------------------------------------------------------------------ commands

    /**
     * Puts {@code qty} of a variant in the cart, on top of what the cart holds of it (a line never passes
     * {@link CartCodec#MAX_QTY}; the rest is left out and the message says so). Refused, with the reason: a
     * closed store, an unknown or unbuyable variant, a quantity over the product's maximum, and one line more
     * than a cart holds. A quantity under the product's MINIMUM is added with a warning: the buyer is on the
     * way there, and checkout is what refuses it.
     */
    public boolean add(final String orgId, final String variantId, final int qty) {
        if (qty < 1) {
            return PageFeedback.refuse(Text.get("feedback.storeCart.nothingChosen"));
        }
        if (!StoreIds.isId(variantId)) {
            return PageFeedback.refuse(problemText(QuoteProblem.of(QuoteProblem.Code.UNKNOWN_ITEM)));
        }
        return addLines(orgId, List.of(new CartLine(variantId, qty)), true);
    }

    /**
     * Puts several variants in the cart in ONE command, from {@link CartCodec} text ({@code v1|id:qty|id:qty}):
     * the product page's order sheet, a grid of quantities by size and color. All or nothing: when any line
     * would be refused ({@link #add}), or would pass what one cart line holds, nothing is added and one sentence
     * says why. Added by slice B.
     */
    public boolean addAll(final String orgId, final String cartText) {
        final List<CartLine> asked = CartCodec.parse(cartText);
        if (asked.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.storeCart.nothingChosen"));
        }
        return addLines(orgId, asked, false);
    }

    /**
     * The order sheet's ONE add: a product's grid of quantities by size and color, put in the cart in one command.
     * {@code qtyByVariantId} is the grid as the page holds it, variant id to whatever was typed in its cell. Only
     * variants of THIS product are looked at (the map is the browser's, so a foreign id in it is not an order).
     * A cell is read tolerantly, since most of a grid is left empty: null, blank, not a whole number, or below 1
     * is no order for that cell, and more than a line holds is {@link CartCodec#MAX_QTY}. Refused with one
     * sentence when no cell holds a quantity, and when the cells would not all fit in a cart
     * ({@link CartCodec#MAX_LINES} lines); otherwise exactly {@link #addAll}: all or nothing, one sentence,
     * {@link #lastAdded} filled.
     */
    public boolean addSheet(final String orgId, final String productId, final Map<String, Object> qtyByVariantId) {
        if (!storeAccess.isOpen(orgId)) {
            return refuseClosed();
        }
        final List<CartLine> asked = sheetLines(orgId, productId, qtyByVariantId);
        if (asked.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.storeCart.sheetEmpty"));
        }
        // Counted here, where the sentence can say why: the codec would drop a thirty-first line without a word.
        final Set<String> wanted = new HashSet<>(byVariant(lines(orgId)).keySet());
        asked.forEach(line -> wanted.add(line.variantId()));
        if (wanted.size() > CartCodec.MAX_LINES) {
            return PageFeedback.refuse(Text.get("feedback.storeCart.sheetTooManyLines", CartCodec.MAX_LINES));
        }
        return addLines(orgId, asked, false);
    }

    /** The sheet's cells that hold a quantity, as lines, in the PRODUCT's variant order (the grid's own). */
    private static List<CartLine> sheetLines(final String orgId, final String productId,
            final Map<String, Object> qtyByVariantId) {
        if (productId == null || productId.isBlank() || qtyByVariantId == null) {
            return List.of();
        }
        final List<CartLine> asked = new ArrayList<>();
        for (final StoreVariant variant : DAO.getInstance().getStoreProduct(orgId, productId.trim(), Cached.YES)
                .map(StoreProduct::getVariants).orElse(List.of())) {
            final int qty = sheetQty(qtyByVariantId.get(variant.getVariantId()));
            if (qty > 0 && StoreIds.isId(variant.getVariantId())) {
                asked.add(new CartLine(variant.getVariantId(), qty));
            }
        }
        return asked;
    }

    /**
     * One cell of the order sheet as a quantity: 0 for "none ordered" (null, blank, not a whole number, below
     * 1), at most {@link CartCodec#MAX_QTY}. A cell arrives as whatever the page's input bound: text or a number.
     */
    static int sheetQty(final Object cell) {
        if (cell instanceof Number number) {
            // A fraction is not a whole number, as "2.5" typed as text is not: no order, never rounded down to 2.
            final double value = number.doubleValue();
            return value != Math.rint(value) ? 0
                    : (int) Math.max(0L, Math.min(number.longValue(), CartCodec.MAX_QTY));
        }
        final String text = (cell == null) ? "" : cell.toString().trim();
        if (text.isEmpty() || !text.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return 0;
        }
        // All digits: longer than an int could hold is simply "more than a line holds".
        return text.length() > SHEET_DIGITS ? CartCodec.MAX_QTY
                : Math.min(Integer.parseInt(text), CartCodec.MAX_QTY);
    }

    /**
     * The one add. {@code asked} holds one line per variant ({@link CartCodec#normalize}).
     *
     * @param fillLine whether a line that cannot take all of its quantity takes what fits ({@link #add}) instead
     *                 of refusing the whole command ({@link #addAll}).
     */
    private boolean addLines(final String orgId, final List<CartLine> asked, final boolean fillLine) {
        if (!storeAccess.isOpen(orgId)) {
            return refuseClosed();
        }
        final Map<String, Integer> cart = byVariant(lines(orgId));
        final List<CartLine> added = new ArrayList<>(asked.size());
        for (final CartLine line : asked) {
            final int held = cart.getOrDefault(line.variantId(), 0);
            // Counted here, before the cart is formatted: the codec drops a thirty-first line without a word.
            if (held == 0 && cart.size() >= CartCodec.MAX_LINES) {
                return PageFeedback.refuse(Text.get("feedback.storeCart.cartFull", CartCodec.MAX_LINES));
            }
            final int fits = Math.min(line.qty(), CartCodec.MAX_QTY - held);
            if (fits < 1 || (fits < line.qty() && !fillLine)) {
                return PageFeedback.refuse(Text.get("feedback.storeCart.lineFull", CartCodec.MAX_QTY));
            }
            cart.put(line.variantId(), held + fits);
            added.add(new CartLine(line.variantId(), fits));
        }
        final List<CartLine> wanted = linesOf(cart);
        final Quote quote = quoteOf(orgId, wanted, null);
        final QuoteProblem stopper = added.stream().map(line -> lineOf(quote, line.variantId()))
                .map(StoreCartCommands::addStopper).filter(Objects::nonNull).findFirst().orElse(null);
        if (stopper != null) {
            return PageFeedback.refuse(problemText(stopper));
        }
        if (!stored(orgId, wanted)) {
            return false;
        }
        RequestMemo.put(RequestMemo.facesRequestMap(), ADDED_MEMO + orgId, added);
        sayAdded(quote, asked, added, total(wanted));
        return true;
    }

    /** Why a line may not be ADDED; null when it may. Under its product's minimum is not a reason. */
    private static QuoteProblem addStopper(final QuoteLine line) {
        if (line == null) {
            return QuoteProblem.of(QuoteProblem.Code.UNKNOWN_ITEM);
        }
        return line.problems().stream().filter(problem -> problem.code() != QuoteProblem.Code.BELOW_MINIMUM)
                .findFirst().orElse(null);
    }

    private void sayAdded(final Quote quote, final List<CartLine> asked, final List<CartLine> added,
            final int cartCount) {
        final int addedCount = total(added);
        final QuoteLine first = lineOf(quote, added.get(0).variantId());
        final String sentence;
        if (added.size() > 1) {
            sentence = oneProduct(quote, added)
                    ? Text.get("feedback.storeCart.addedSeveral", first.product().getTitle(), addedCount, cartCount)
                    : Text.get("feedback.storeCart.addedItems", addedCount, cartCount);
        } else if (addedCount < total(asked)) {
            sentence = Text.get("feedback.storeCart.addedToLimit", nameOf(first), addedCount, CartCodec.MAX_QTY,
                    cartCount);
        } else {
            sentence = Text.get("feedback.storeCart.added", nameOf(first), addedCount, cartCount);
        }
        final QuoteProblem underMinimum = added.stream().map(line -> lineOf(quote, line.variantId()))
                .flatMap(line -> line.problems().stream()).findFirst().orElse(null);
        if (underMinimum == null) {
            PageFeedback.info(sentence);
        } else {
            PageFeedback.warn(sentence, problemText(underMinimum));
        }
    }

    private static boolean oneProduct(final Quote quote, final List<CartLine> added) {
        return added.stream().map(line -> lineOf(quote, line.variantId()).product().getProductId())
                .distinct().count() == 1;
    }

    /**
     * Sets how many of a variant the cart holds; 0 (or less) removes the line. Raising a quantity past the
     * product's maximum or the stock is refused; lowering one never is, since that is how a buyer mends a cart.
     */
    public boolean setQty(final String orgId, final String variantId, final int qty) {
        if (qty < 1) {
            return remove(orgId, variantId);
        }
        if (!storeAccess.isAvailable(orgId)) {
            return refuseClosed();
        }
        final Map<String, Integer> cart = byVariant(lines(orgId));
        final Integer held = cart.get(variantId);
        if (held == null) {
            return PageFeedback.refuse(Text.get("feedback.storeCart.notInCart"));
        }
        final int target = Math.min(qty, CartCodec.MAX_QTY);
        cart.put(variantId, target);
        final List<CartLine> wanted = linesOf(cart);
        final QuoteLine line = lineOf(quoteOf(orgId, wanted, null), variantId);
        final QuoteProblem stopper = (target <= held || line == null) ? null : line.problems().stream()
                .filter(problem -> RAISING_REFUSED.contains(problem.code())).findFirst().orElse(null);
        if (stopper != null) {
            return PageFeedback.refuse(problemText(stopper));
        }
        if (!stored(orgId, wanted)) {
            return false;
        }
        PageFeedback.info(Text.get("feedback.storeCart.quantitySet", nameOf(line), target, total(wanted)));
        return true;
    }

    /** Takes a variant's line out of the cart. True, and silent, when the cart holds no such line. */
    public boolean remove(final String orgId, final String variantId) {
        if (!storeAccess.isAvailable(orgId)) {
            return refuseClosed();
        }
        final Map<String, Integer> cart = byVariant(lines(orgId));
        if (!cart.containsKey(variantId)) {
            return true;
        }
        // Named from the cart as it still is: once the line is gone, nothing says what it was.
        final String name = nameOf(lineOf(quote(orgId), variantId));
        cart.remove(variantId);
        final List<CartLine> wanted = linesOf(cart);
        if (!stored(orgId, wanted)) {
            return false;
        }
        PageFeedback.info(Text.get("feedback.storeCart.removed", name, total(wanted)));
        return true;
    }

    /**
     * Drops every line the quote flags, whatever the reason: afterwards no line of the cart has a problem.
     * This is how a stale line leaves the cart, since the cookie is never rewritten while a page renders.
     */
    public boolean removeUnavailable(final String orgId) {
        if (!storeAccess.isAvailable(orgId)) {
            return refuseClosed();
        }
        final List<CartLine> lines = lines(orgId);
        final Quote quote = quote(orgId);
        final List<CartLine> wanted = lines.stream().filter(line -> buyable(quote, line.variantId())).toList();
        if (wanted.size() == lines.size()) {
            PageFeedback.info(Text.get("feedback.storeCart.nothingUnavailable"));
            return true;
        }
        if (!stored(orgId, wanted)) {
            return false;
        }
        PageFeedback.info(Text.get("feedback.storeCart.removedUnavailable", lines.size() - wanted.size(),
                total(wanted)));
        return true;
    }

    private static boolean buyable(final Quote quote, final String variantId) {
        final QuoteLine line = lineOf(quote, variantId);
        return line != null && line.ok();
    }

    /** Empties the cart. */
    public boolean clear(final String orgId) {
        if (!storeAccess.isAvailable(orgId)) {
            return refuseClosed();
        }
        if (!stored(orgId, List.of())) {
            return false;
        }
        PageFeedback.info(problemText(QuoteProblem.of(QuoteProblem.Code.EMPTY_CART)));
        return true;
    }

    /** The refusal of a command on a store that is not there for it, in the quote's own words. */
    private boolean refuseClosed() {
        return PageFeedback.refuse(problemText(QuoteProblem.of(QuoteProblem.Code.STORE_CLOSED)));
    }

    /**
     * Writes the cart (an empty one deletes the cookie), saying so when it could not be written: outside a page
     * request, or once the response is committed.
     */
    private static boolean stored(final String orgId, final List<CartLine> lines) {
        return StoreCartCookies.store(orgId, lines)
                || PageFeedback.refuse(Text.get("feedback.storeCart.notSaved"));
    }

    // ------------------------------------------------------------------ words

    /**
     * A problem as one whole sentence in the reader's language, worded to need no product title (the page puts
     * it beside the line, and a withheld line has no title to give). "" for null.
     */
    public String problemText(final QuoteProblem problem) {
        return problem == null ? "" : problemTextIn(RequestContext.currentLocale(), problem);
    }

    /** {@link #problemText} in an explicit language: for a reader who is not the one making the request. */
    public static String problemTextIn(final Locale locale, final QuoteProblem problem) {
        if (problem == null || problem.code() == null) {
            return "";
        }
        return switch (problem.code()) {
            case NOT_OPEN_YET, ORDERING_CLOSED ->
                    EnumLabels.ofIn(locale, PROBLEM_TEXT, problem.code(), whenOf(problem.detail(), locale));
            case BELOW_MINIMUM, ABOVE_MAXIMUM, OUT_OF_STOCK ->
                    EnumLabels.ofIn(locale, PROBLEM_TEXT, problem.code(), numberOf(problem.detail()));
            default -> EnumLabels.ofIn(locale, PROBLEM_TEXT, problem.code());
        };
    }

    /** A notice as the reader's own words: a sentence, a badge's label, or the organization's pickup note. */
    public String noticeText(final QuoteNotice notice) {
        if (notice == null || notice.code() == null) {
            return "";
        }
        final Locale locale = RequestContext.currentLocale();
        return switch (notice.code()) {
            case ORDER_BY -> EnumLabels.ofIn(locale, NOTICE_TEXT, notice.code(), whenOf(notice.detail(), locale));
            case LOW_STOCK -> EnumLabels.ofIn(locale, NOTICE_TEXT, notice.code(), numberOf(notice.detail()));
            // The organization's own words, never translated and never wrapped in ours.
            case PICKUP_NOTE -> notice.detail() == null ? "" : notice.detail();
            default -> EnumLabels.ofIn(locale, NOTICE_TEXT, notice.code());
        };
    }

    /**
     * Why a line (or a part of it) carries no tax, as a sentence: {@code reason} is a {@code TaxResult} code as
     * a quote line or a stored order line holds it. "" for null and for a code this build does not know.
     */
    public String exemptText(final String reason) {
        final String key = (reason == null) ? null : EXEMPT_TEXT + reason.replace("_", "");
        return key != null && Text.has(key) ? Text.forLocale(RequestContext.currentLocale(), key) : "";
    }

    /**
     * A problem's or notice's date for its reader. The quote carries it as ISO text; a window that closes at the
     * end of a day is named by the day, any other by day and time. Text that is no date is shown as it is.
     */
    private static String whenOf(final String detail, final Locale locale) {
        if (detail == null) {
            return "";
        }
        try {
            final LocalDateTime when = LocalDateTime.parse(detail);
            return when.toLocalTime().isBefore(END_OF_DAY) ? Formats.dateTime(when, locale)
                    : Formats.longDate(when, locale);
        } catch (final DateTimeParseException ex) {
            return detail;
        }
    }

    /** A problem's or notice's count as a number (a plural needs one); 0 for none. */
    private static long numberOf(final String detail) {
        try {
            return detail == null ? 0L : Long.parseLong(detail.trim());
        } catch (final NumberFormatException ex) {
            return 0L;
        }
    }

    /**
     * What a line is called in a status sentence: the product's title and the variant's options
     * ("Pilgrim Hoodie, M, Navy"), the organization's own words. A line that shows no product is "Item".
     */
    private static String nameOf(final QuoteLine line) {
        if (line == null || !line.known()) {
            return Text.get("feedback.storeCart.unnamedItem");
        }
        final List<String> parts = new ArrayList<>();
        parts.add(line.product().getTitle());
        parts.addAll(line.variant().getOptionValues());
        return parts.stream().filter(part -> part != null && !part.isBlank()).collect(Collectors.joining(", "));
    }

    // ------------------------------------------------------------------ lines

    private static QuoteLine lineOf(final Quote quote, final String variantId) {
        return quote.lines().stream().filter(line -> line.variantId().equals(variantId)).findFirst().orElse(null);
    }

    private static int qtyIn(final List<CartLine> lines, final String variantId) {
        return lines.stream().filter(line -> line.variantId().equals(variantId)).mapToInt(CartLine::qty).sum();
    }

    /** The quantities of {@code lines} added up: what "Cart: 3 items" counts. */
    private static int total(final List<CartLine> lines) {
        return lines.stream().mapToInt(CartLine::qty).sum();
    }

    /** The cart as a map in line order, for a command to change. */
    private static Map<String, Integer> byVariant(final List<CartLine> lines) {
        final Map<String, Integer> cart = new LinkedHashMap<>();
        for (final CartLine line : lines) {
            cart.put(line.variantId(), line.qty());
        }
        return cart;
    }

    private static List<CartLine> linesOf(final Map<String, Integer> cart) {
        return cart.entrySet().stream().map(entry -> new CartLine(entry.getKey(), entry.getValue())).toList();
    }
}
