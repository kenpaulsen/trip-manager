package org.paulsens.trip.api;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.StoreAccess;
import org.paulsens.trip.action.StoreCartCommands;
import org.paulsens.trip.action.StorePictureCommands;
import org.paulsens.trip.api.dto.TripPictureDto;
import org.paulsens.trip.api.mapper.StoreDtoMapper;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.SiteUrls;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.Viewer;
import org.paulsens.trip.web.SessionlessPaths;

/**
 * One organization's storefront for ANYONE, signed in or not (docs/store.md): its catalog, one product, and a
 * cart priced. The apps' signed-out browse reads here; buying is the signed-in {@code StoreResource}.
 *
 * <p>An anonymous read, so it is built to be unable to say more than it should
 * ({@code docs/discover-tenancy-review.md}, "Storefront"):
 * <ul>
 *   <li><b>One organization per request, named in the path.</b> Unlike Discover nothing here lists across
 *       organizations. The organization must have an OPEN store and be one this host reaches
 *       ({@code ListingScope.reachable}: an organization's own host answers only that organization). Every
 *       miss is the SAME 404, byte for byte: an unknown organization, one with no store, a store switched off
 *       or closed, an organization this host does not serve, an unknown product, and a product that is not for
 *       everyone.</li>
 *   <li><b>Only what everyone may see.</b> Products are read as {@code Viewer.anonymous()}: ACTIVE and of
 *       EVERYONE visibility. A product for signed-in people or for a trip's travelers does not exist here, in
 *       the catalog, by id, or as a quote line (the quote withholds a line it may not show).</li>
 *   <li><b>Allow-list shapes</b>, mapped by hand ({@code StoreDtoMapper}): no model object is serialized.</li>
 *   <li>Deliberately NOT {@code @TripApi}, and it never asks who is calling: no {@code personId()}, no session,
 *       no privilege. Its {@code StoreAccess} is built on a caller source that THROWS, so a change that makes a
 *       read here depend on the caller fails at once instead of quietly becoming personal. A signed-in caller
 *       gets exactly the anonymous answer, which is what lets a response be {@code Cache-Control: public}.
 *       ({@code SessionlessPaths} keeps the filters ahead of it from touching a session, and every endpoint
 *       refuses, as the ordinary miss, a request that rule did not recognize.)</li>
 *   <li>GET only ({@code ApiSurfaceTest}), and rate-limited per address under its own two settings.</li>
 * </ul>
 */
@Path("storefront")
public class StorefrontResource extends BaseResource {

    private static final String V1 = ApiMediaTypes.STORE_V1;
    /** A minute, like Discover: a catalog edit reaches a signed-out visitor about as fast as the cache allows. */
    private static final String CACHE_CONTROL = "public, max-age=60";
    /** A quote says what can be bought NOW (an order window, stock): never stored. */
    private static final String NO_STORE = "no-store";
    /** The media type and the language: nothing personal, since this path is sessionless. */
    private static final String VARY = "Accept, Accept-Language";

    private final StoreAccess access;
    private final PublicRateLimiter limiter;

    public StorefrontResource() {
        this(new StoreAccess(StorefrontResource::noCaller), PublicRateLimiter.forStorefront());
    }

    /** Test seam: the store gate and a limiter of the test's own. */
    StorefrontResource(final StoreAccess access, final PublicRateLimiter limiter) {
        this.access = access;
        this.limiter = limiter;
    }

    @Override
    protected String versionedType() {
        return V1;
    }

    /** The storefront: the store's public settings and every product anyone may buy. */
    @GET
    @Path("{orgId}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response storefront(@PathParam("orgId") final String orgId) {
        final Response refused = refusal(orgId);
        if (refused != null) {
            return refused;
        }
        final StoreSettings settings = access.settingsOf(orgId);
        final String seller = sellerName(orgId);
        final String name = settings.getName() == null || settings.getName().isBlank() ? seller
                : settings.getName();
        return cacheable(StoreDtoMapper.storefront(orgId, settings, name, seller, publicProducts(orgId),
                links(orgId)), CACHE_CONTROL);
    }

    /** One product anyone may buy, by its id or its slug. */
    @GET
    @Path("{orgId}/products/{productId}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response product(@PathParam("orgId") final String orgId,
            @PathParam("productId") final String productId) {
        final Response refused = refusal(orgId);
        if (refused != null) {
            return refused;
        }
        final StoreProduct found = publicProducts(orgId).stream()
                .filter(product -> productId.equals(product.getProductId())
                        || productId.equalsIgnoreCase(product.getSlug()))
                .findFirst().orElse(null);
        return found == null ? miss() : cacheable(StoreDtoMapper.product(found, links(orgId)), CACHE_CONTROL);
    }

    /**
     * A cart priced for a visitor who is not signed in: {@code cart} is the cart cookie's own text
     * ({@code v1|variantId:qty|...}), {@code pickup} a pickup location's id (optional while the store has
     * exactly one open). The same pricing rule as the cart page, the signed-in quote and checkout
     * ({@code StoreCartCommands.quoteFor}), as {@code Viewer.anonymous()}.
     */
    @GET
    @Path("{orgId}/quote")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response quote(@PathParam("orgId") final String orgId, @QueryParam("cart") final String cart,
            @QueryParam("pickup") final String pickup) {
        final Response refused = refusal(orgId);
        if (refused != null) {
            return refused;
        }
        // The cart page's own pricing rule, as the anonymous viewer whoever is calling: quoteFor never asks.
        final Quote quote = new StoreCartCommands(access).quoteFor(orgId, CartCodec.parse(cart), pickup,
                Viewer.anonymous());
        return cacheable(StoreDtoMapper.quote(quote, RequestContext.currentLocale(), links(orgId)), NO_STORE);
    }

    /**
     * The refusals every endpoint makes before it reads anything of the store: a request the sessionless rule
     * did not recognize and an organization with no open store on this host (the one miss), and an address over
     * its rate (429). Null when the request may go on.
     */
    private Response refusal(final String orgId) {
        if (!SessionlessPaths.matches(request)) {
            return miss();
        }
        final PublicRateLimiter.Decision allowance = limiter.check(request.getRemoteAddr(), Instant.now());
        if (!allowance.allowed()) {
            return Response.fromResponse(tooManyRequests(ApiErrors.RATE_LIMITED,
                    Text.get("api.discover.tooManyRequests"), allowance.retryAfterSeconds()))
                    .header("Cache-Control", NO_STORE)
                    .build();
        }
        return served(access, orgId) ? null : miss();
    }

    /**
     * Whether {@code orgId} has a store THIS host may answer for: open, and reached by the request's site. The
     * reach rule is {@code ListingScope.reachable}, the one every page and API read of an organization's things
     * gates on: an organization's own host reaches only itself, the marketing host (where the apps call the
     * API) reaches every organization, and a shared site reaches the organizations it curates. Shared with the
     * signed-in {@code StoreResource}.
     */
    static boolean served(final StoreAccess access, final String orgId) {
        return orgId != null && !orgId.isBlank() && access.isOpen(orgId) && ListingScope.reachable(orgId);
    }

    /** Every miss, whatever its cause: telling two apart would confirm that an organization or a product exists. */
    private Response miss() {
        return error(404, ApiErrors.NOT_FOUND, Text.get("api.store.notFound"));
    }

    /**
     * The products anyone may buy: ACTIVE, of EVERYONE visibility ({@code Viewer.anonymous()}), with a variant on
     * sale; in the catalog page's order (featured first, then the store's order, then by title).
     */
    private static List<StoreProduct> publicProducts(final String orgId) {
        final Viewer anyone = Viewer.anonymous();
        return DAO.getInstance().getStoreProducts(orgId, Cached.YES).stream()
                .filter(product -> product.getStatus() == ProductStatus.ACTIVE && anyone.maySee(product)
                        && !product.getActiveVariants().isEmpty())
                .sorted(Comparator.comparing((StoreProduct product) -> !product.isFeatured())
                        .thenComparingInt(StoreProduct::getSortOrder)
                        .thenComparing(StorefrontResource::titleKey))
                .toList();
    }

    private static String titleKey(final StoreProduct product) {
        return product.getTitle() == null ? "" : product.getTitle().toLowerCase(Locale.ROOT);
    }

    private static String sellerName(final String orgId) {
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                .map(Organization::getName).orElse("");
    }

    /** How this request spells addresses; shared with {@code StoreResource} through {@link #linksFor}. */
    private StoreDtoMapper.Links links(final String orgId) {
        return linksFor(orgId, this);
    }

    /**
     * Pictures absolute on the request (the CDN's are already), and pages on the ORGANIZATION's own site, never
     * the request host: the apps call the API on the marketing host, where a store page of this organization is
     * not served.
     */
    static StoreDtoMapper.Links linksFor(final String orgId, final BaseResource resource) {
        final StorePictureCommands pictures = Beans.get(StorePictureCommands.class);
        final String base = SiteUrls.baseUrlForOrgId(orgId, KnownSettings.REG_MAIL_BASE_URL, new ConfigCommands());
        return new StoreDtoMapper.Links(
                picture -> TripPictureDto.of(picture, width -> resource.absoluteUrl(pictures.url(picture, width))),
                picture -> thumbnail(pictures, picture, resource),
                path -> base + path);
    }

    private static String thumbnail(final StorePictureCommands pictures, final TripPicture picture,
            final BaseResource resource) {
        return picture == null ? null
                : resource.absoluteUrl(pictures.url(picture, StoreDtoMapper.thumbnailWidth()));
    }

    private Response cacheable(final Object entity, final String cacheControl) {
        return Response.ok(entity)
                .type(negotiatedType())
                .header("Vary", VARY)
                .header("Cache-Control", cacheControl)
                .build();
    }

    /** This resource's caller: there is none, by design. See the class comment. */
    private static Caller noCaller() {
        throw new IllegalStateException("The anonymous storefront never asks who is calling");
    }
}
