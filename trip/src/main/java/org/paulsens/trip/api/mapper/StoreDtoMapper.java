package org.paulsens.trip.api.mapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.paulsens.trip.action.RichTextHtml;
import org.paulsens.trip.action.StoreCartCommands;
import org.paulsens.trip.api.dto.StoreOptionDto;
import org.paulsens.trip.api.dto.StoreOrderDto;
import org.paulsens.trip.api.dto.StorePickupDto;
import org.paulsens.trip.api.dto.StoreProductDto;
import org.paulsens.trip.api.dto.StoreQuoteDto;
import org.paulsens.trip.api.dto.StoreVariantDto;
import org.paulsens.trip.api.dto.StorefrontDto;
import org.paulsens.trip.api.dto.TripPictureDto;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.QuoteLine;
import org.paulsens.trip.store.QuoteNotice;
import org.paulsens.trip.store.QuoteProblem;
import org.paulsens.trip.store.StorePaths;

/**
 * The store's models to their wire shapes, BY HAND and on purpose (not MapStruct): each of these DTOs is an
 * allow-list, and a generated mapper copies by name, so a field added to a model and to a DTO for one audience
 * would start reaching the other without anyone deciding it. Here a field is sent because a line says so.
 * {@code StorefrontResource} answers anyone on the internet from these methods; read
 * {@code docs/discover-tenancy-review.md}, "Storefront", before adding to them.
 *
 * <p>Pure: every address comes from the {@link Links} its caller hands in (the resource knows the request and
 * the picture store; this class knows neither).
 */
public final class StoreDtoMapper {

    /** The rendition an order or cart line's thumbnail is sent at: the smallest stored. */
    private static final int THUMBNAIL = TripPicture.WIDTHS.get(0);

    private StoreDtoMapper() {
    }

    /**
     * How a caller spells addresses.
     *
     * @param pictures  a picture to its wire shape, its URLs absolute.
     * @param thumbnail a picture to the absolute URL of one small rendition; null for no picture.
     * @param page      a path on the organization's own site ({@code StorePaths}) to an absolute URL.
     */
    public record Links(Function<TripPicture, TripPictureDto> pictures, Function<TripPicture, String> thumbnail,
            UnaryOperator<String> page) {
    }

    /** The storefront of {@code orgId}: its settings' public half and {@code products}, already filtered. */
    public static StorefrontDto storefront(final String orgId, final StoreSettings settings, final String name,
            final String sellerName, final List<StoreProduct> products, final Links links) {
        final List<String> categories = settings.getCategories().stream()
                .filter(category -> products.stream().anyMatch(product -> category.equals(product.getCategory())))
                .toList();
        return new StorefrontDto(orgId, name, sellerName,
                settings.getIntroHtml() == null ? "" : RichTextHtml.clean(settings.getIntroHtml()),
                settings.zone().getId(), settings.taxModeInForce().name(), categories,
                settings.getOpenPickups().stream().map(StoreDtoMapper::pickup).toList(),
                products.stream().map(product -> product(product, links)).toList(),
                links.page().apply(StorePaths.policy(orgId)), links.page().apply(StorePaths.index(orgId)));
    }

    /** One product. The caller has already decided that the reader may see it. */
    public static StoreProductDto product(final StoreProduct product, final Links links) {
        return new StoreProductDto(product.getProductId(), product.getSlug(), product.getTitle(),
                product.getSubtitle(),
                product.getDescriptionHtml() == null ? null : RichTextHtml.clean(product.getDescriptionHtml()),
                product.getCategory(), product.getKind().name(),
                product.getPictures().stream().map(links.pictures()).toList(),
                product.getOptions().stream().map(StoreDtoMapper::option).toList(),
                product.getVariants().stream().map(StoreDtoMapper::variant).toList(),
                product.getFromCents(), iso(product.getAvailableFrom()), iso(product.getAvailableUntil()),
                product.getMinPerOrder(), product.getMaxPerOrder(), product.isFeatured(), product.isFinalSale(),
                product.isTripGear(), product.getPickupNote(), product.getVisibility().name(),
                links.page().apply(StorePaths.product(product.getOrgId(), product.getProductId())));
    }

    private static StoreOptionDto option(final ProductOption option) {
        return new StoreOptionDto(option.getName(), option.getValues(), option.getSwatches());
    }

    private static StoreVariantDto variant(final StoreVariant variant) {
        return new StoreVariantDto(variant.getVariantId(), variant.getOptionValues(), variant.getPriceCents(),
                variant.getCompareAtCents(), variant.getPictureIndex(), variant.isActive());
    }

    /** An open pickup location. */
    public static StorePickupDto pickup(final PickupLocation pickup) {
        return new StorePickupDto(pickup.getId(), pickup.getName(), pickup.getAddress(), pickup.getInstructions(),
                pickup.getJurisdictionLabel(), pickup.getRatePpm());
    }

    /** The pickup location a quote is for, or an order kept; null for none. */
    public static StorePickupDto pickup(final PickupSnapshot pickup) {
        return pickup == null ? null : new StorePickupDto(pickup.getLocationId(), pickup.getName(),
                pickup.getAddress(), pickup.getInstructions(), pickup.getJurisdictionLabel(), pickup.getRatePpm());
    }

    /** A quote, its problems worded in {@code locale}. */
    public static StoreQuoteDto quote(final Quote quote, final Locale locale, final Links links) {
        return new StoreQuoteDto(quote.lines().stream().map(line -> line(line, locale, links)).toList(),
                problems(quote.problems(), locale), quote.subtotalCents(), quote.taxCents(), quote.totalCents(),
                quote.itemCount(), quote.taxKnown(), quote.payable(), quote.taxMode().name(),
                pickup(quote.pickup()), iso(quote.closesAt()));
    }

    /**
     * One quote line. A line the quote does not SHOW ({@code QuoteLine.known()} false: not in the catalog, a
     * draft, or a product this reader may not be shown) says nothing of the product, a title included: the quote
     * already withheld it, and this must not put it back. Neither does a line whose product no catalog LISTS
     * ({@link #listed}: an archived one the quote still names for the cart page, and an ACTIVE one with no
     * variant on sale): this API describes only what is for sale, so the anonymous quote can never say more
     * than the anonymous catalog does.
     */
    private static StoreQuoteDto.Line line(final QuoteLine line, final Locale locale, final Links links) {
        final List<StoreQuoteDto.Problem> problems = problems(line.problems(), locale);
        if (!line.known() || !listed(line.product())) {
            return new StoreQuoteDto.Line(line.variantId(), line.qty(), null, null, null, 0L, 0L, 0L, null,
                    problems, List.of());
        }
        final StoreProduct product = line.product();
        return new StoreQuoteDto.Line(line.variantId(), line.qty(), product.getProductId(), product.getTitle(),
                String.join(" / ", line.variant().getOptionValues()), line.unitCents(), line.lineCents(),
                line.tax() == null ? 0L : line.tax().taxCents(),
                links.thumbnail().apply(pictureOf(product, line.variant())), problems,
                line.notices().stream().map(StoreDtoMapper::notice).toList());
    }

    /**
     * Whether a catalog lists the product at all, whoever reads it: ACTIVE with at least one variant on sale, the
     * rule of {@code StorefrontResource.publicProducts} and {@code StoreCatalog.catalog}. A product whose every
     * variant is switched off is on no shelf and a 404 by id, so a quote line for one of its variant ids (which
     * the anonymous quote prices for anybody who sends it) must not be the one place its title and price show.
     */
    private static boolean listed(final StoreProduct product) {
        return product.getStatus() == ProductStatus.ACTIVE && !product.getActiveVariants().isEmpty();
    }

    private static TripPicture pictureOf(final StoreProduct product, final StoreVariant variant) {
        final Integer index = variant.getPictureIndex();
        final List<TripPicture> pictures = product.getPictures();
        return index != null && index >= 0 && index < pictures.size() ? pictures.get(index) : product.getCover();
    }

    private static List<StoreQuoteDto.Problem> problems(final List<QuoteProblem> problems, final Locale locale) {
        return problems.stream().map(problem -> problem(problem, locale)).toList();
    }

    private static StoreQuoteDto.Problem problem(final QuoteProblem problem, final Locale locale) {
        return new StoreQuoteDto.Problem(problem.code().name(), problem.detail(),
                StoreCartCommands.problemTextIn(locale, problem));
    }

    private static StoreQuoteDto.Notice notice(final QuoteNotice notice) {
        return new StoreQuoteDto.Notice(notice.code().name(), notice.detail());
    }

    /** An order as its buyer reads it. The caller has already decided that the reader may. */
    public static StoreOrderDto order(final StoreOrder order, final Links links) {
        return new StoreOrderDto(order.getOrderId(), order.getOrderNumber(), order.getOrgId(),
                order.getSellerName(), order.getStatus().name(), iso(order.getCreatedAt()),
                order.getLines().stream().map(line -> orderLine(line, links)).toList(), pickup(order.getPickup()),
                order.getSubtotalCents(), order.getTaxCents(), order.getTotalCents(), order.getRefundedCents(),
                order.getRefundedTaxCents(), order.getTaxMode() == null ? null : order.getTaxMode().name(),
                iso(order.getReadyAt()), iso(order.getPickedUpAt()),
                links.page().apply(StorePaths.order(order.getOrgId(), order.getOrderId())));
    }

    private static StoreOrderDto.Line orderLine(final OrderLine line, final Links links) {
        final TripPicture picture = line.getPictureKey() == null ? null
                : new TripPicture(line.getPictureKey(), null, 0, 0, null);
        return new StoreOrderDto.Line(line.getProductId(), line.getVariantId(), line.getTitle(),
                line.getOptionLabel(), line.getUnitCents(), line.getQuantity(), line.getLineCents(),
                line.getTaxCents(), line.isFinalSale(), line.getPickupNote(), links.thumbnail().apply(picture));
    }

    /** The rendition width {@link Links#thumbnail} answers. */
    public static int thumbnailWidth() {
        return THUMBNAIL;
    }

    private static String iso(final LocalDateTime when) {
        return when == null ? null : when.toString();
    }
}
