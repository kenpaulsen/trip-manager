package org.paulsens.trip.api;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.PaymentCommands;
import org.paulsens.trip.action.StoreAccess;
import org.paulsens.trip.action.StoreCartCommands;
import org.paulsens.trip.action.StoreCheckoutCommands;
import org.paulsens.trip.action.StoreOrders;
import org.paulsens.trip.api.dto.StoreCartRequest;
import org.paulsens.trip.api.mapper.StoreDtoMapper;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.store.OrderAcceptance;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.Quote;

/**
 * The signed-in store API (docs/store.md): a cart priced for THIS caller (who may see products the anonymous
 * storefront withholds), the checkout that starts its payment, and the caller's own orders. Thin on purpose: the
 * rules are {@code StoreCheckoutCommands} and {@code StoreOrders}, the same beans the pages call.
 *
 * <p>A started checkout is an ordinary payment from there on: it is completed and canceled through the payments
 * API ({@code POST /payments/{id}/complete}, {@code .../cancel}), whose completion writes the order.
 *
 * <p>The organization is always named by the caller and always checked: its store must be one this host reaches
 * ({@code ListingScope.reachable}, the rule the anonymous storefront uses), and an order is read by organization
 * AND id for its buyer or the store's staff, so an id of another organization's order finds nothing.
 */
@Path("store")
@TripApi
public class StoreResource extends BaseResource {

    private static final String V1 = ApiMediaTypes.STORE_V1;

    @Override
    protected String versionedType() {
        return V1;
    }

    /** The cart priced for the caller: the body's {@code lines} (else its {@code cart} text) and {@code pickupId}. */
    @POST
    @Path("{orgId}/quote")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response quote(@PathParam("orgId") final String orgId, final StoreCartRequest body) {
        final StoreAccess access = new StoreAccess(this::caller);
        if (!StorefrontResource.served(access, orgId)) {
            return miss();
        }
        // The cart page's own pricing rule, for THIS caller (who may see products the storefront withholds).
        final Quote quote = new StoreCartCommands(access).quoteOf(orgId, linesOf(body),
                body == null ? null : body.pickupId());
        return ok(StoreDtoMapper.quote(quote, RequestContext.currentLocale(),
                StorefrontResource.linksFor(orgId, this)));
    }

    /**
     * Starts the caller's checkout of the cart in the body. Answers the payments API's start body
     * ({@code paymentId} plus {@code approvalUrl}, or {@code clientSecret} and {@code publishableKey} for the
     * native sheet) with the {@code orderId} and {@code orderNumber} the payment will write; an order that costs
     * nothing is recorded at once and answers its completion ({@code status}, {@code message}) with them instead.
     * {@code expectedTotalCents} must be the total of the quote the buyer saw, and {@code acceptTerms} true.
     */
    @POST
    @Path("{orgId}/checkout")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response checkout(@PathParam("orgId") final String orgId, @HeaderParam(CSRF_HEADER) final String csrf,
            final StoreCartRequest body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        if (!StorefrontResource.served(new StoreAccess(this::caller), orgId)) {
            return miss();
        }
        if (body == null || body.expectedTotalCents() == null) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.store.expectedTotalRequired"));
        }
        if (body.returnUrl() == null || !PaymentsResource.isAllowed(body.returnUrl())) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.shared.returnUrlNotAllowed"));
        }
        final StoreCheckoutCommands checkout = new StoreCheckoutCommands(this::caller);
        // Unticked, no assent is built at all, and the start refuses it as TERMS_REQUIRED.
        final OrderAcceptance acceptance = !Boolean.TRUE.equals(body.acceptTerms()) ? null
                : checkout.acceptanceFor(orgId, request.getRemoteAddr(), request.getHeader("User-Agent"));
        final StoreCheckoutCommands.StartOutcome outcome = checkout.startOutcome(orgId, linesOf(body),
                body.pickupId(), body.expectedTotalCents(), acceptance, Boolean.TRUE.equals(body.sandbox()),
                body.returnUrl());
        if (outcome.start() == null) {
            return refused(outcome);
        }
        final Map<String, Object> result = outcome.start().isAlreadyComplete()
                ? completionOf(checkout.complete(orgId, outcome.start().getPaymentId(), null),
                        outcome.start().getPaymentId())
                : PaymentsResource.startBody(outcome.start());
        result.put("orderId", outcome.orderId());
        result.put("orderNumber", outcome.orderNumber());
        return ok(result);
    }

    /** The caller's own orders with one organization ({@code org}, required), newest first. */
    @GET
    @Path("orders")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response orders(@QueryParam("org") final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.store.orgRequired"));
        }
        if (!ListingScope.reachable(orgId)) {
            return miss();
        }
        final StoreDtoMapper.Links links = StorefrontResource.linksFor(orgId, this);
        return ok(new StoreOrders(this::caller).myOrders(orgId).stream()
                .map(order -> StoreDtoMapper.order(order, links)).toList());
    }

    /**
     * One order of an organization, for its buyer (or the store's staff). Anything else is the one 404: an
     * unknown order, another person's, another organization's. Readable while the store is closed or switched
     * off: an order is the record of a sale that happened.
     */
    @GET
    @Path("orders/{orgId}/{orderId}")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response order(@PathParam("orgId") final String orgId, @PathParam("orderId") final String orderId) {
        final StoreOrder order = ListingScope.reachable(orgId)
                ? new StoreOrders(this::caller).order(orgId, orderId) : null;
        return order == null ? miss()
                : ok(StoreDtoMapper.order(order, StorefrontResource.linksFor(orgId, this)));
    }

    /**
     * A refused start as its status: 401 with nobody signed in, 403 for a sandbox run the caller may not make,
     * 409 for what changed under the buyer (the store closed, the total moved, the stock went), 400 for what the
     * request itself lacks. The code is the refusal's own name, so a client can branch on it; the message is the
     * sentence the checkout page shows.
     */
    private Response refused(final StoreCheckoutCommands.StartOutcome outcome) {
        final String message = outcome.message() != null ? outcome.message()
                : Text.get("api.store.checkoutNotStarted");
        return switch (outcome.refusal()) {
            case NOT_SIGNED_IN -> error(401, ApiErrors.NOT_AUTHENTICATED, message);
            case SANDBOX_NOT_ALLOWED -> error(403, ApiErrors.FORBIDDEN, message);
            case STORE_CLOSED, TOTAL_CHANGED, OUT_OF_STOCK -> error(409, outcome.refusal().name(), message);
            case NOT_STARTED -> error(400, ApiErrors.BAD_REQUEST, message);
            default -> error(400, outcome.refusal().name(), message);
        };
    }

    /** The body's cart: its {@code lines}, else its {@code cart} text; normalized like the cookie's. */
    private static List<CartLine> linesOf(final StoreCartRequest body) {
        if (body == null) {
            return List.of();
        }
        if (body.lines() == null || body.lines().isEmpty()) {
            return CartCodec.parse(body.cart());
        }
        return CartCodec.normalize(body.lines().stream()
                .filter(line -> line != null && line.variantId() != null && line.qty() != null)
                .map(line -> new CartLine(line.variantId(), line.qty()))
                .toList());
    }

    private static Map<String, Object> completionOf(final PaymentCommands.Completion completion,
            final String paymentId) {
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", completion.getStatus());
        result.put("message", completion.getMessage());
        result.put("paymentId", paymentId);
        return result;
    }

    /** The store API's one miss; the storefront's wording, so the two never differ on what is not there. */
    private Response miss() {
        return error(404, ApiErrors.NOT_FOUND, Text.get("api.store.notFound"));
    }
}
