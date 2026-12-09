package org.paulsens.trip.action;

import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The cart cookie's one reader and writer ({@code docs/store.md}, "The cart"): one cookie per organization, with
 * the attributes a cart needs and no others, read from what the request wrote before what the browser sent, and
 * never written by a read.
 */
public class StoreCartCookiesTest {

    private static final String ORG_A = "5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1";
    private static final String ORG_B = "a17c3b52-2e84-4d0b-9c66-08d94f2e6b73";
    private static final String ONE_ROSARY = "v1|VRSY000001:1";
    private static final String TWO_JOURNALS = "v1|VJRN000001:2";
    private static final List<CartLine> ROSARY_LINE = List.of(new CartLine("VRSY000001", 1));

    @Test
    public void outsideAPageRequestThereIsNoCartAndNothingIsWritten() {
        TestFaces.clear();
        assertNull(StoreCartCookies.text(ORG_A));
        assertTrue(StoreCartCookies.lines(ORG_A).isEmpty());
        assertFalse(StoreCartCookies.write(ORG_A, ONE_ROSARY));
        assertFalse(StoreCartCookies.store(ORG_A, ROSARY_LINE));
        assertFalse(StoreCartCookies.clear(ORG_A));
    }

    @Test
    public void theCartIsTheCookieTheBrowserSent() {
        try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY)) {
            assertEquals(StoreCartCookies.text(ORG_A), ONE_ROSARY);
            assertEquals(StoreCartCookies.lines(ORG_A), ROSARY_LINE);
            assertTrue(request.written().isEmpty(), "a read never writes");
            assertTrue(request.attributes().isEmpty(), "and remembers nothing");
        }
        try (CartRequest request = CartRequest.open()) {
            assertNull(StoreCartCookies.text(ORG_A));
            assertTrue(StoreCartCookies.lines(ORG_A).isEmpty());
            assertTrue(request.written().isEmpty());
        }
    }

    /** The value is the visitor's to edit: it is handed on as it came and reads as an empty cart. */
    @Test
    public void aCookieSomebodyEditedReadsAsAnEmptyCart() {
        try (CartRequest request = CartRequest.sending(ORG_A, "v9|<script>:1")) {
            assertEquals(StoreCartCookies.text(ORG_A), "v9|<script>:1");
            assertTrue(StoreCartCookies.lines(ORG_A).isEmpty());
            assertTrue(request.written().isEmpty(), "a stale or broken cookie is not rewritten by reading it");
        }
    }

    @Test
    public void aCartIsWrittenWithTheAttributesACartNeedsAndNoOthers() {
        try (CartRequest request = CartRequest.open()) {
            assertTrue(StoreCartCookies.write(ORG_A, ONE_ROSARY));
            final Cookie cookie = request.onlyWritten();
            assertEquals(cookie.getName(), "trip_cart_" + ORG_A);
            assertEquals(cookie.getValue(), ONE_ROSARY);
            assertEquals(cookie.getPath(), "/");
            assertEquals(cookie.getMaxAge(), 30 * 24 * 60 * 60, "thirty days");
            assertTrue(cookie.isHttpOnly(), "no script reads a cart");
            assertEquals(cookie.getAttribute("SameSite"), "Lax", "Strict would drop it on the processor's return");
            assertNull(cookie.getDomain(), "host-only: the container widens it on the platform's own hosts");
            assertFalse(cookie.getSecure(), "plain http on a local host: a Secure cookie would never come back");
        }
    }

    /** Local mode follows the request; outside it every cookie is Secure ({@code SecureCookiesTest}). */
    @Test
    public void aCartWrittenOverTlsIsSecure() {
        try (CartRequest request = CartRequest.open().overTls()) {
            assertTrue(StoreCartCookies.write(ORG_A, ONE_ROSARY));
            assertTrue(request.onlyWritten().getSecure());
        }
    }

    @Test
    public void writingNoCartDeletesTheCookie() {
        for (final String none : Arrays.asList(null, "", "   ")) {
            try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY)) {
                assertTrue(StoreCartCookies.write(ORG_A, none));
                final Cookie cookie = request.onlyWritten();
                assertEquals(cookie.getName(), "trip_cart_" + ORG_A);
                assertEquals(cookie.getValue(), "");
                assertEquals(cookie.getMaxAge(), 0, "expired at once");
                assertEquals(cookie.getPath(), "/", "the same path, or the browser keeps the old cookie");
                assertTrue(cookie.isHttpOnly());
                assertEquals(cookie.getAttribute("SameSite"), "Lax");
                assertNull(cookie.getDomain());
            }
        }
    }

    @Test
    public void whatARequestWroteIsWhatTheRestOfItReads() {
        try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY)) {
            assertTrue(StoreCartCookies.write(ORG_A, TWO_JOURNALS));
            assertEquals(StoreCartCookies.text(ORG_A), TWO_JOURNALS, "not the header, which still holds the old one");
            assertEquals(StoreCartCookies.lines(ORG_A), List.of(new CartLine("VJRN000001", 2)));
            assertEquals(request.written().size(), 1);
        }
    }

    /**
     * The request's own cookie header still holds the old cart, so an emptied cart has to be REMEMBERED as empty:
     * a request's attribute map cannot hold a null, and forgetting would bring the old cart back for the page
     * drawn by the very command that emptied it.
     */
    @Test
    public void aCartARequestEmptiedStaysEmptyForTheRestOfIt() {
        try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY)) {
            assertTrue(StoreCartCookies.clear(ORG_A));
            assertNull(StoreCartCookies.text(ORG_A));
            assertTrue(StoreCartCookies.lines(ORG_A).isEmpty());
            assertEquals(request.onlyWritten().getMaxAge(), 0);
        }
        try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY)) {
            assertTrue(StoreCartCookies.store(ORG_A, List.of()));
            assertTrue(StoreCartCookies.lines(ORG_A).isEmpty());
            assertTrue(StoreCartCookies.write(ORG_A, TWO_JOURNALS), "and a later write of the same request wins");
            assertEquals(StoreCartCookies.text(ORG_A), TWO_JOURNALS);
            assertEquals(request.written().size(), 2);
        }
    }

    @Test
    public void storingLinesWritesTheirText() {
        try (CartRequest request = CartRequest.open()) {
            assertTrue(StoreCartCookies.store(ORG_A, List.of(new CartLine("VRSY000001", 1),
                    new CartLine("VJRN000001", 250), new CartLine("VRSY000001", 2))));
            assertEquals(request.onlyWritten().getValue(), "v1|VRSY000001:3|VJRN000001:99");
            assertEquals(StoreCartCookies.text(ORG_A), "v1|VRSY000001:3|VJRN000001:99");
        }
        try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY)) {
            assertTrue(StoreCartCookies.store(ORG_A, null));
            assertEquals(request.onlyWritten().getMaxAge(), 0, "no lines is no cart");
        }
    }

    @Test
    public void theBrowsersNextRequestCarriesWhatThisOneWrote() {
        try (CartRequest first = CartRequest.open()) {
            assertTrue(StoreCartCookies.store(ORG_A, ROSARY_LINE));
            try (CartRequest second = first.next()) {
                assertEquals(StoreCartCookies.lines(ORG_A), ROSARY_LINE);
                assertTrue(StoreCartCookies.clear(ORG_A));
                try (CartRequest third = second.next()) {
                    assertNull(StoreCartCookies.text(ORG_A));
                    assertTrue(third.written().isEmpty());
                }
            }
        }
    }

    /** The organization is in the cookie's NAME: one organization's cart is not another's, on any host. */
    @Test
    public void oneOrganizationsCartIsInvisibleToAnother() {
        try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY)) {
            assertNull(StoreCartCookies.text(ORG_B));
            assertTrue(StoreCartCookies.lines(ORG_B).isEmpty());
            assertTrue(StoreCartCookies.write(ORG_B, TWO_JOURNALS));
            assertEquals(request.onlyWritten().getName(), "trip_cart_" + ORG_B);
            assertEquals(StoreCartCookies.text(ORG_A), ONE_ROSARY, "A's cart is untouched by B's write");
            assertEquals(StoreCartCookies.text(ORG_B), TWO_JOURNALS);
            assertTrue(StoreCartCookies.clear(ORG_B));
            assertEquals(StoreCartCookies.text(ORG_A), ONE_ROSARY, "and by B's clear");
        }
    }

    @Test
    public void onceTheResponseIsCommittedNothingIsWrittenOrRemembered() {
        try (CartRequest request = CartRequest.sending(ORG_A, ONE_ROSARY).committed()) {
            assertFalse(StoreCartCookies.write(ORG_A, TWO_JOURNALS));
            assertFalse(StoreCartCookies.clear(ORG_A));
            assertTrue(request.written().isEmpty());
            assertEquals(StoreCartCookies.text(ORG_A), ONE_ROSARY, "the cart is still what the browser holds");
        }
    }

    /** A cookie's name is a token: an id that could not be one names no cookie, read or written. */
    @Test
    public void anOrganizationIdNoCookieCouldBeNamedForHasNoCart() {
        for (final String unnameable : Arrays.asList(null, "", " ", "org 1", "org;1", "org=1", "org,1", "a/b",
                "café", "x".repeat(65))) {
            try (CartRequest request = CartRequest.open()) {
                assertNull(StoreCartCookies.text(unnameable));
                assertTrue(StoreCartCookies.lines(unnameable).isEmpty());
                assertFalse(StoreCartCookies.write(unnameable, ONE_ROSARY), String.valueOf(unnameable));
                assertFalse(StoreCartCookies.clear(unnameable));
                assertTrue(request.written().isEmpty());
                assertTrue(request.attributes().isEmpty());
            }
        }
        try (CartRequest request = CartRequest.open()) {
            assertTrue(StoreCartCookies.write("Org_1-" + "x".repeat(58), ONE_ROSARY), "sixty-four characters fit");
            assertEquals(request.written().size(), 1);
        }
    }

    /** A Faces request that is not a servlet's (nothing the app runs on) has no response to set a cookie on. */
    @Test
    public void aRequestThatIsNoServletRequestIsNotWrittenTo() {
        installBare("not a servlet request", new HashMap<>());
        try {
            assertFalse(StoreCartCookies.write(ORG_A, ONE_ROSARY));
            assertNull(StoreCartCookies.text(ORG_A));
        } finally {
            TestFaces.clear();
        }
    }

    @Test
    public void aCookieMapEntryThatIsNoCookieIsNoCart() {
        final Map<String, Object> cookies = new HashMap<>();
        cookies.put(CartCodec.cookieName(ORG_A), ONE_ROSARY);
        installBare(null, cookies);
        try {
            assertNull(StoreCartCookies.text(ORG_A), "the map holds Cookie objects; anything else is not one");
        } finally {
            TestFaces.clear();
        }
    }

    /** A Faces request with a request map and these cookies, whose underlying request is {@code request}. */
    private static void installBare(final Object request, final Map<String, Object> cookies) {
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequestMap()).thenReturn(new HashMap<>());
        Mockito.when(external.getRequestCookieMap()).thenReturn(cookies);
        Mockito.when(external.getRequest()).thenReturn(request);
        final FacesContext ctx = Mockito.mock(FacesContext.class);
        Mockito.when(ctx.getExternalContext()).thenReturn(external);
        TestFaces.install(ctx);
    }
}
