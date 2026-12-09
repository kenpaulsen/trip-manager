package org.paulsens.trip.action;

import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.regex.Pattern;
import org.paulsens.trip.security.SecureCookies;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;

/**
 * The cart cookie's one reader and writer ({@code docs/store.md}, "The cart"): {@code trip_cart_{orgId}}, one
 * per organization, HttpOnly, {@code SameSite=Lax} (Strict would drop it on the processor's return), Secure
 * outside local mode, thirty days. No {@code Domain} is set here: the container's cookie processor widens it on
 * the platform's own hosts as it does every cookie, and elsewhere it is host-only.
 *
 * <p>Here, and not in the cart bean, because two slices write it: the cart's own commands, and checkout, which
 * empties it when a payment starts and puts it back when that payment is cancelled or fails.
 *
 * <p>A page request only. What a command wrote is what the rest of ITS request reads ({@link #text}), since the
 * request's own cookie header still holds the old value. Never call {@link #write} while rendering a GET: the
 * deploy's green check fails on a Set-Cookie answered to an anonymous GET, so stale lines are shown with a
 * notice and taken out by a command.
 */
public final class StoreCartCookies {

    /** The request memo of what this request wrote, before the org id. */
    private static final String WRITTEN_MEMO = "storeCart.written:";
    /**
     * What the memo holds for a cart this request EMPTIED. Never null: the request map is the servlet request's
     * attributes, where storing null removes the attribute, so a remembered null is no memory at all and
     * {@link #text} would answer the cookie the browser sent: the cart the command had just emptied.
     */
    private static final String WRITTEN_NONE = "";
    /** An organization id as it may appear in a cookie NAME: the ids the app mints, nothing that needs quoting. */
    private static final Pattern NAMEABLE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private StoreCartCookies() {
    }

    /**
     * {@code orgId}'s cart as text: what this request wrote, else the cookie the browser sent; null for none,
     * outside a page request, and for an organization id no cookie could be named for.
     */
    public static String text(final String orgId) {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || !nameable(orgId)) {
            return null;
        }
        final ExternalContext ec = ctx.getExternalContext();
        final String key = WRITTEN_MEMO + orgId;
        if (ec.getRequestMap().get(key) instanceof String written) {
            return written.isEmpty() ? null : written;
        }
        final Object sent = ec.getRequestCookieMap().get(CartCodec.cookieName(orgId));
        return (sent instanceof Cookie cookie) ? cookie.getValue() : null;
    }

    /** {@link #text} as cart lines ({@link CartCodec#parse}: never null, a bad value reads as an empty cart). */
    public static List<CartLine> lines(final String orgId) {
        return CartCodec.parse(text(orgId));
    }

    /**
     * Stores {@code cartText} as {@code orgId}'s cart, a null or blank text deleting the cookie. Answers whether
     * it was written: false outside a page request, once the response is committed, and for an unnameable
     * organization id.
     */
    public static boolean write(final String orgId, final String cartText) {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || !nameable(orgId)) {
            return false;
        }
        final ExternalContext ec = ctx.getExternalContext();
        if (!(ec.getRequest() instanceof HttpServletRequest request)
                || !(ec.getResponse() instanceof HttpServletResponse response) || response.isCommitted()) {
            return false;
        }
        final boolean none = cartText == null || cartText.isBlank();
        final Cookie cookie = new Cookie(CartCodec.cookieName(orgId), none ? "" : cartText);
        cookie.setPath("/");
        cookie.setMaxAge(none ? 0 : CartCodec.MAX_AGE_SECONDS);
        cookie.setHttpOnly(true);
        cookie.setSecure(SecureCookies.flagFor(request));
        cookie.setAttribute("SameSite", "Lax");
        response.addCookie(cookie);
        ec.getRequestMap().put(WRITTEN_MEMO + orgId, none ? WRITTEN_NONE : cartText);
        return true;
    }

    /** {@link #write} of cart lines ({@link CartCodec#format}); an empty list deletes the cookie. */
    public static boolean store(final String orgId, final List<CartLine> lines) {
        return write(orgId, lines == null || lines.isEmpty() ? null : CartCodec.format(lines));
    }

    /** Deletes {@code orgId}'s cart: when a payment starts, the pending order on the payment is the record. */
    public static boolean clear(final String orgId) {
        return write(orgId, null);
    }

    private static boolean nameable(final String orgId) {
        return orgId != null && NAMEABLE.matcher(orgId).matches();
    }
}
