package org.paulsens.trip.action;

import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.Serial;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.paulsens.trip.store.CartCodec;

/**
 * A page request as the cart sees it: the cookies the browser sent, the request's own attribute map, a servlet
 * request and response behind the Faces context, and everything the request then wrote (cookies) and said
 * (messages). Open one per test in a try-with-resources: the Faces context is thread-bound and must not leak.
 *
 * <p>The attribute map behaves as a servlet request's does, which a {@code HashMap} does not: storing null
 * REMOVES the attribute ({@code ServletRequest.setAttribute}, which is all Mojarra's request map is), so a null
 * can never be "remembered" there. A cart that was emptied must still read as empty for the rest of its request.
 */
final class CartRequest implements AutoCloseable {

    private final Map<String, Object> attributes = new RequestAttributes();
    private final Map<String, Object> sent = new HashMap<>();
    private final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
    private final HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
    private final FacesContext ctx = Mockito.mock(FacesContext.class);

    private CartRequest() {
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequestMap()).thenReturn(attributes);
        Mockito.when(external.getRequestCookieMap()).thenReturn(sent);
        Mockito.when(external.getRequest()).thenReturn(request);
        Mockito.when(external.getResponse()).thenReturn(response);
        Mockito.when(ctx.getExternalContext()).thenReturn(external);
    }

    /** A request from a browser that holds no cart, installed as the current Faces request. */
    static CartRequest open() {
        final CartRequest opened = new CartRequest();
        TestFaces.install(opened.ctx);
        return opened;
    }

    /** A request whose browser sent {@code cartText} as {@code orgId}'s cart cookie. */
    static CartRequest sending(final String orgId, final String cartText) {
        return open().alsoSending(orgId, cartText);
    }

    CartRequest alsoSending(final String orgId, final String cartText) {
        sent.put(CartCodec.cookieName(orgId), new Cookie(CartCodec.cookieName(orgId), cartText));
        return this;
    }

    /** The browser's next request: it sends back what this one set, and no longer what this one deleted. */
    CartRequest next() {
        final CartRequest following = new CartRequest();
        following.sent.putAll(sent);
        for (final Cookie cookie : written()) {
            if (cookie.getMaxAge() == 0) {
                following.sent.remove(cookie.getName());
            } else {
                following.sent.put(cookie.getName(), cookie);
            }
        }
        TestFaces.install(following.ctx);
        return following;
    }

    CartRequest overTls() {
        Mockito.when(request.isSecure()).thenReturn(true);
        return this;
    }

    /** The response has started: no header, so no cookie, can be added any more. */
    CartRequest committed() {
        Mockito.when(response.isCommitted()).thenReturn(true);
        return this;
    }

    Map<String, Object> attributes() {
        return attributes;
    }

    /** Every cookie the request has set so far, in order. */
    List<Cookie> written() {
        final ArgumentCaptor<Cookie> cookies = ArgumentCaptor.forClass(Cookie.class);
        Mockito.verify(response, Mockito.atLeast(0)).addCookie(cookies.capture());
        return cookies.getAllValues();
    }

    /** The one cookie the request set; fails when it set none or several. */
    Cookie onlyWritten() {
        final List<Cookie> cookies = written();
        if (cookies.size() != 1) {
            throw new AssertionError("expected exactly one Set-Cookie, got " + cookies.size());
        }
        return cookies.get(0);
    }

    /** Every message the request has raised so far, in order: what the page's status line would read out. */
    List<FacesMessage> messages() {
        final ArgumentCaptor<FacesMessage> messages = ArgumentCaptor.forClass(FacesMessage.class);
        Mockito.verify(ctx, Mockito.atLeast(0)).addMessage(Mockito.any(), messages.capture());
        return messages.getAllValues();
    }

    /** The sentences of {@link #messages}. */
    List<String> said() {
        return messages().stream().map(FacesMessage::getSummary).toList();
    }

    @Override
    public void close() {
        TestFaces.clear();
    }

    /** A servlet request's attributes as a map: a null value removes its key. */
    private static final class RequestAttributes extends HashMap<String, Object> {
        @Serial
        private static final long serialVersionUID = 1L;

        @Override
        public Object put(final String key, final Object value) {
            return value == null ? remove(key) : super.put(key, value);
        }
    }
}
