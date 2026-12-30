package org.paulsens.trip.action;

import jakarta.faces.component.UIViewRoot;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.web.Sessions;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class TripUtilCommandsTest {
    private final TripUtilCommands tripUtil = new TripUtilCommands();

    @Test
    public void testWithTimeZone() {
        final LocalDateTime time = LocalDateTime.of(2022, 7, 14, 5, 0); // This should be 7/13 in PST
        assertEquals(tripUtil.withTimeZone(time, "America/Los_Angeles").getDayOfMonth(), 13);
        assertEquals(tripUtil.withTimeZone(time, "Europe/Paris").getDayOfMonth(), 14);
    }

    /**
     * A top-bar action is a postback, which carries no query string: the view's remembered (or declared)
     * query is what brings the person back to the same trip instead of whichever one a resolver picks.
     */
    @Test
    public void returnUrlPutsTheViewsQueryBackOnItsPage() {
        assertEquals(tripUtil.returnUrl("/trip/tripDetails.jsf", "trip=abc&lang=es"),
                "/trip/tripDetails.jsf?trip=abc&lang=es");
        assertEquals(tripUtil.returnUrl("/trip/tripDetails.jsf", "?trip=abc"), "/trip/tripDetails.jsf?trip=abc",
                "A leading ? on a declared query is tolerated");
        assertEquals(tripUtil.returnUrl("/trip/tripDetails.jsf", null), "/trip/tripDetails.jsf");
        assertEquals(tripUtil.returnUrl("/trip/tripDetails.jsf", ""), "/trip/tripDetails.jsf");
        assertEquals(tripUtil.returnUrl("/", "trip=abc"), "/?trip=abc", "A page may declare another page");
    }

    @Test
    public void returnUrlDropsTheOneShotMessageParameters() {
        assertEquals(tripUtil.returnUrl("/trip/todo.jsf", "error=Nope&trip=abc&info=Saved&infoDetail=x"),
                "/trip/todo.jsf?trip=abc", "A growl parameter would replay its message");
        assertEquals(tripUtil.returnUrl("/trip/todo.jsf", "id=p1&trip=abc"), "/trip/todo.jsf?id=p1&trip=abc",
                "id is kept for everything but the person switcher");
    }

    /** An explicit ?id= outranks the switcher's choice, so by default it is dropped; a page may say otherwise. */
    @Test
    public void switchPersonUrlDropsIdUnlessThePageDeclaredItsOwnQuery() {
        assertEquals(tripUtil.switchPersonUrl("/trip/itinerary.jsf", "trip=abc&id=p1", null),
                "/trip/itinerary.jsf?trip=abc");
        assertEquals(tripUtil.switchPersonUrl("/account/person.jsf", "id=p1&error=x", null), "/account/person.jsf");
        assertEquals(tripUtil.switchPersonUrl("/trip/todo.jsf", "tripid=abc&idx=2", null),
                "/trip/todo.jsf?tripid=abc&idx=2", "Only the parameter NAMED id is dropped");
        assertEquals(tripUtil.switchPersonUrl("/trip/edit.jsf", "id=trip1", "id=trip1"), "/trip/edit.jsf?id=trip1",
                "A page whose id is not a person declares that the switch keeps it");
        assertEquals(tripUtil.switchPersonUrl("/trip/todo.jsf", "trip=abc&id=p1", ""), "/trip/todo.jsf",
                "A declared EMPTY switch query means no parameters, not the default");
    }

    /** What a page's declareReturn keeps of the first load's query: the named parameters and nothing else. */
    @Test
    public void queryKeepingKeepsOnlyTheDeclaredParameters() {
        assertEquals(TripUtilCommands.queryKeeping("trip=abc&token=secret&tab=2", "trip,tab"), "trip=abc&tab=2");
        assertEquals(TripUtilCommands.queryKeeping("trip=abc&token=secret", " tab , trip "), "trip=abc");
        assertEquals(TripUtilCommands.queryKeeping("trip=abc", ""), "", "A page may declare none");
        assertEquals(TripUtilCommands.queryKeeping(null, "trip"), "");
        assertEquals(TripUtilCommands.queryKeeping("trip=abc", null), "");
        assertEquals(TripUtilCommands.queryKeeping("tripId=abc&trip=x", "trip"), "trip=x", "Names match whole");
    }

    /** Off a request (no FacesContext) the declarations are no-ops and the targets fall back to the root. */
    @Test
    public void theReturnDeclarationsAreSafeWithoutARequest() {
        tripUtil.declareReturn("trip");
        tripUtil.declareReturn("trip,id", "*");
        tripUtil.pinReturn("trip", "abc");
        tripUtil.declareReturnPage("/");
        assertEquals(tripUtil.returnTarget(), "/");
        assertEquals(tripUtil.switchTarget(), "/");
    }

    /** A mangled link must not turn the page into a 500: the undecodable pair is dropped, the rest kept. */
    @Test
    public void aMalformedEscapeInAParameterNameIsDroppedNotThrown() {
        assertEquals(TripUtilCommands.queryKeeping("trip=abc&%", "trip"), "trip=abc");
        assertEquals(TripUtilCommands.queryKeeping("50%off=1&trip=abc", "trip"), "trip=abc");
        assertEquals(tripUtil.returnUrl("/trip/todo.jsf", "trip=abc&%zz=1"), "/trip/todo.jsf?trip=abc");
        assertEquals(TripUtilCommands.queryWith("%&show=3", "trip", "abc"), "show=3&trip=abc");
    }

    /** One faked JSF request: a view map, a session map and a query string, signed in or not. */
    private static final class FakeRequest implements AutoCloseable {
        private final MockedStatic<FacesContext> faces = Mockito.mockStatic(FacesContext.class);
        private final FacesContext ctx = Mockito.mock(FacesContext.class);
        private final ExternalContext ext = Mockito.mock(ExternalContext.class);
        private final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        private final UIViewRoot root = Mockito.mock(UIViewRoot.class);
        private final Map<String, Object> view = new HashMap<>();

        FakeRequest(final boolean signedIn) {
            final Map<String, Object> session = new HashMap<>();
            if (signedIn) {
                session.put(PersonCommands.ACTIVE_USER_ID, "someone");
            }
            Mockito.when(ctx.getExternalContext()).thenReturn(ext);
            Mockito.when(ctx.getViewRoot()).thenReturn(root);
            Mockito.when(root.getViewMap(true)).thenReturn(view);
            Mockito.when(root.getViewMap(false)).thenReturn(view);
            Mockito.when(ext.getSession(false)).thenReturn(signedIn ? new Object() : null);
            Mockito.when(ext.getSessionMap()).thenReturn(session);
            Mockito.when(ext.getRequest()).thenReturn(request);
            Mockito.when(request.getRequestURI()).thenReturn("/trip/todo.jsf");
            faces.when(FacesContext::getCurrentInstance).thenReturn(ctx);
        }

        /** The first load of the view: a GET carrying {@code query}. */
        void firstLoad(final String query) {
            Mockito.when(ctx.isPostback()).thenReturn(false);
            Mockito.when(request.getQueryString()).thenReturn(query);
        }

        /** A later click on the same view: a postback, which carries no query string. */
        void postback() {
            Mockito.when(ctx.isPostback()).thenReturn(true);
            Mockito.when(request.getQueryString()).thenReturn(null);
        }

        @Override
        public void close() {
            faces.close();
        }
    }

    /**
     * The whole mechanism as a page drives it: declare on the first load, declare again on the postback (where
     * the request has no query string), then ask for the targets. The top bar reads them from the view; nothing
     * is passed through EL, which would turn a missing value into "".
     */
    @Test
    public void aDeclaredPageReturnsWithItsIdentifyingParametersAfterAPostback() {
        try (FakeRequest req = new FakeRequest(true)) {
            req.firstLoad("trip=abc&id=p1&token=secret&showDetails=false");
            tripUtil.declareReturn("trip,id,showDetails");
            req.postback();
            tripUtil.declareReturn("trip,id,showDetails");

            assertEquals(tripUtil.returnTarget(), "/trip/todo.jsf?trip=abc&id=p1&showDetails=false",
                    "The undeclared token is left behind; everything declared comes back");
            assertEquals(tripUtil.switchTarget(), "/trip/todo.jsf?trip=abc&showDetails=false",
                    "A person switch drops id and nothing else");
        }
    }

    /** A page whose id is not a person keeps it on a switch; a page may also declare that nothing rides. */
    @Test
    public void theSwitchListFollowsTheDeclaration() {
        try (FakeRequest req = new FakeRequest(true)) {
            req.firstLoad("id=trip1&kind=CONFERENCE");
            tripUtil.declareReturn("id,kind", "*");
            assertEquals(tripUtil.switchTarget(), "/trip/todo.jsf?id=trip1&kind=CONFERENCE");

            tripUtil.declareReturn("id,kind", "");
            assertEquals(tripUtil.switchTarget(), "/trip/todo.jsf", "A declared EMPTY list means no parameters");
            assertEquals(tripUtil.returnTarget(), "/trip/todo.jsf?id=trip1&kind=CONFERENCE");
        }
    }

    /** A trip the page resolved (not in the URL) rides both targets, without dropping the declared ones. */
    @Test
    public void aPinnedValueJoinsBothTargets() {
        try (FakeRequest req = new FakeRequest(true)) {
            req.firstLoad("showDetails=false&id=p1");
            tripUtil.declareReturn("trip,id,showDetails");
            tripUtil.pinReturn("trip", "abc");
            tripUtil.pinReturn("trip", "");

            assertEquals(tripUtil.returnTarget(), "/trip/todo.jsf?showDetails=false&id=p1&trip=abc");
            assertEquals(tripUtil.switchTarget(), "/trip/todo.jsf?showDetails=false&trip=abc");
        }
    }

    /** A page that declared nothing keeps the template's whole-query seed, and a switch still drops id. */
    @Test
    public void anUndeclaredPageFallsBackToTheSeededQuery() {
        try (FakeRequest req = new FakeRequest(true)) {
            req.view.put("qs", "trip=abc&id=p1&error=Nope");

            assertEquals(tripUtil.returnTarget(), "/trip/todo.jsf?trip=abc&id=p1");
            assertEquals(tripUtil.switchTarget(), "/trip/todo.jsf?trip=abc");
        }
    }

    /** A page the actions should leave names another page; its query is whatever it declared (here, none). */
    @Test
    public void aDeclaredReturnPageReplacesTheCurrentOne() {
        try (FakeRequest req = new FakeRequest(true)) {
            req.firstLoad("trip=abc&token=secret");
            tripUtil.declareReturn("");
            tripUtil.declareReturnPage("/");

            assertEquals(tripUtil.returnTarget(), "/");
            assertEquals(tripUtil.switchTarget(), "/");
        }
    }

    /** Issue 19: a signed-out visitor's view map is never read or written, so a public page mints no session. */
    @Test
    public void aSignedOutVisitorsViewIsNeverTouched() {
        try (FakeRequest req = new FakeRequest(false)) {
            req.firstLoad("trip=abc");
            tripUtil.declareReturn("trip");
            tripUtil.declareReturn("trip", "*");
            tripUtil.pinReturn("trip", "abc");
            tripUtil.declareReturnPage("/");

            assertTrue(req.view.isEmpty(), "Nothing was stored: " + req.view);
            Mockito.verify(req.root, Mockito.never()).getViewMap(true);
            Mockito.verify(req.root, Mockito.never()).getViewMap();
        }
    }

    /** A page declares the trip it resolved without losing the parameters its URL did carry. */
    @Test
    public void queryWithSetsOneParameterAndKeepsTheRest() {
        assertEquals(TripUtilCommands.queryWith(null, "trip", "abc"), "trip=abc");
        assertEquals(TripUtilCommands.queryWith("show=3&trip=old", "trip", "abc"), "show=3&trip=abc");
        assertEquals(TripUtilCommands.queryWith("trip=abc", "trip", "abc"), "trip=abc",
                "Declaring twice changes nothing");
        assertEquals(TripUtilCommands.queryWith("show=3", "trip", null), "show=3", "No value: nothing to declare");
        assertEquals(TripUtilCommands.queryWith("show=3", "trip", "a b&c"), "show=3&trip=a+b%26c");
    }

    @Test
    public void returnUrlNeverLeavesTheSite() {
        assertEquals(tripUtil.returnUrl("//evil.example.com/phish", "trip=abc"), "/");
        assertEquals(tripUtil.returnUrl("https://evil.example.com/", "trip=abc"), "/");
        assertEquals(tripUtil.returnUrl("/trip/todo.jsf?x=1", "trip=abc"), "/",
                "A declared page carries its query in qs, never inline");
        assertEquals(tripUtil.returnUrl("/trip/todo.jsf", "trip=abc\r\nLocation: //evil"), "/trip/todo.jsf",
                "A query with a line break is dropped whole");
        assertEquals(tripUtil.returnUrl(null, "trip=abc"), "/?trip=abc",
                "Off a request there is no current page: the root");
    }

    /**
     * The post-login return target rides a user-controlled form field, so the normalizer is the entire
     * defense against turning the login page into an open redirect.
     */
    @Test
    public void returnPathNormalizationAcceptsOnlySameSitePaths() {
        assertEquals(TripUtilCommands.normalizeReturnPath("/trip/joinTrip.jsf?trip=x"),
                "/trip/joinTrip.jsf?trip=x", "A same-site path passes through untouched");
        assertEquals(TripUtilCommands.normalizeReturnPath(
                        "https://visitqueenofpeace.com/trip/joinTrip.jsf?trip=x"),
                "/trip/joinTrip.jsf?trip=x", "The legacy absolute stash format is reduced to its path");
        assertEquals(TripUtilCommands.normalizeReturnPath("http://host"), "/",
                "An absolute URL with no path reduces to the root");
        assertNull(TripUtilCommands.normalizeReturnPath(null));
        assertNull(TripUtilCommands.normalizeReturnPath("   "));
        assertNull(TripUtilCommands.normalizeReturnPath("//evil.example.com/phish"),
                "Protocol-relative URLs are browser redirects to another host -- refused");
        assertNull(TripUtilCommands.normalizeReturnPath("/\\evil.example.com"),
                "Backslash tricks (browsers treat \\ as /) are refused");
        assertNull(TripUtilCommands.normalizeReturnPath("ftp://x/y"), "Foreign schemes are refused");
        // Browsers delete tab, CR and LF from a URL before parsing it, so each of these IS "//evil.example".
        for (final String hidden : new String[] {"/\t/evil.example/login", "/\n/evil.example", "/\r/evil.example",
                "/\r\n/evil.example", "https://visitqueenofpeace.com/\t/evil.example", "/trip/x.jsf?a=1\u0000",
                "/a\u007f/b"}) {
            assertNull(TripUtilCommands.normalizeReturnPath(hidden), "A control character hides a redirect");
        }
        assertEquals(TripUtilCommands.normalizeReturnPath("  /trip/joinTrip.jsf?trip=x\n"),
                "/trip/joinTrip.jsf?trip=x", "Whitespace around the value is still just trimmed");
        assertNull(TripUtilCommands.normalizeReturnPath("relative/path"),
                "Only absolute paths can be trusted to stay on this site");
        // 2026-10-09: the topbar Login link on Create Account named that page as the return target, so a
        // successful login landed a registered user on a "not yet registered" form for their own account.
        for (final String signIn : new String[] {"/account/createAccount.jsf", "/account/login.jsf?email=x",
                "/account/login-pass.jsf", "/account/login-code.jsf", "/account/loginHelp.jsf",
                "/account/resetPass.jsf?email=x", "https://visitqueenofpeace.com/account/createAccount.jsf"}) {
            assertNull(TripUtilCommands.normalizeReturnPath(signIn),
                    "A sign-in page is never a post-login landing: " + signIn);
        }
        assertEquals(TripUtilCommands.normalizeReturnPath("/account/person.jsf"), "/account/person.jsf",
                "The other account pages (profile, family) remain valid deep links");
        // No FacesContext in unit tests: the accessors must no-op rather than crash.
        assertNull(tripUtil.getReturnPath());
        tripUtil.setReturnPath("/somewhere");
        assertEquals(tripUtil.currentPathAndQuery(), "/");
        assertTrue(tripUtil.loginUrl().startsWith("/account/login.jsf?to="));
    }

    /** A free-text value that reaches a link: unencoded, an ampersand ENDS the parameter and a plus is a space. */
    @Test
    public void queryValuesAreEncoded() {
        assertEquals(tripUtil.encodeParam("0 & Ground"), "0+%26+Ground");
        assertEquals(tripUtil.encodeParam("1 + Mezz"), "1+%2B+Mezz");
        assertEquals(tripUtil.encodeParam("plain"), "plain");
        assertEquals(tripUtil.encodeParam(null), "");
    }

    /** The with-context halves: the stash round-trip and the current-request path builder. */
    @Test
    public void returnPathStashAndCurrentPathWorkAgainstARealishContext() {
        final Map<String, Object> session = new HashMap<>();
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getRequestURI()).thenReturn("/trip/joinTrip.jsf");
        Mockito.when(request.getQueryString()).thenReturn("trip=pub-en-2");

        try (MockedStatic<FacesContext> faces = Mockito.mockStatic(FacesContext.class)) {
            final FacesContext ctx = Mockito.mock(FacesContext.class);
            final ExternalContext ext = Mockito.mock(ExternalContext.class);
            Mockito.when(ctx.getExternalContext()).thenReturn(ext);
            Mockito.when(ext.getSessionMap()).thenReturn(session);
            Mockito.when(ext.getRequest()).thenReturn(request);
            faces.when(FacesContext::getCurrentInstance).thenReturn(ctx);

            assertEquals(tripUtil.currentPathAndQuery(), "/trip/joinTrip.jsf?trip=pub-en-2");
            assertEquals(tripUtil.loginUrl(),
                    "/account/login.jsf?to=%2Ftrip%2FjoinTrip.jsf%3Ftrip%3Dpub-en-2");

            tripUtil.setReturnPath("https://visitqueenofpeace.com/account.jsf?x=1");
            assertEquals(session.get(Sessions.AFTER_LOGIN_URL), "/account.jsf?x=1",
                    "The setter normalizes before stashing");
            assertEquals(tripUtil.getReturnPath(), "/account.jsf?x=1");

            tripUtil.setReturnPath("//evil.example.com/phish");
            assertEquals(session.get(Sessions.AFTER_LOGIN_URL), "/account.jsf?x=1",
                    "An untrustworthy value must not clobber the stash");
            tripUtil.setReturnPath("");
            assertEquals(session.get(Sessions.AFTER_LOGIN_URL), "/account.jsf?x=1",
                    "An empty submitted hidden field is a no-op, not a wipe");

            // A query string is optional on the current request.
            Mockito.when(request.getQueryString()).thenReturn(null);
            assertEquals(tripUtil.currentPathAndQuery(), "/trip/joinTrip.jsf");

            // A poisoned stash (however it got there) is normalized on the way OUT too.
            session.put(Sessions.AFTER_LOGIN_URL, "//evil.example.com");
            assertNull(tripUtil.getReturnPath());
        }
    }

    /** Save-returns-to-referrer: what counts as a usable "where I came from". */
    @Test
    public void refererPathAnswersUsableSameSiteOriginsOnly() {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getRequestURI()).thenReturn("/account/person.jsf");

        try (MockedStatic<FacesContext> faces = Mockito.mockStatic(FacesContext.class)) {
            final FacesContext ctx = Mockito.mock(FacesContext.class);
            final ExternalContext ext = Mockito.mock(ExternalContext.class);
            Mockito.when(ctx.getExternalContext()).thenReturn(ext);
            Mockito.when(ext.getRequest()).thenReturn(request);
            faces.when(FacesContext::getCurrentInstance).thenReturn(ctx);

            Mockito.when(request.getHeader("Referer"))
                    .thenReturn("https://visitqueenofpeace.com/account/family.jsf");
            assertEquals(tripUtil.refererPath(), "/account/family.jsf",
                    "The linking page, reduced to its same-site path");

            Mockito.when(request.getHeader("Referer"))
                    .thenReturn("https://visitqueenofpeace.com/account/person.jsf?id=x");
            assertNull(tripUtil.refererPath(), "This very page is not a return target (reloads, self-links)");

            Mockito.when(request.getHeader("Referer"))
                    .thenReturn("https://visitqueenofpeace.com/account/login.jsf?to=x");
            assertNull(tripUtil.refererPath(), "Arriving from login must not send Save back to login");

            Mockito.when(request.getHeader("Referer")).thenReturn(null);
            assertNull(tripUtil.refererPath(), "Privacy settings strip the header routinely: null, not a crash");
        }
        assertNull(tripUtil.refererPath(), "No FacesContext: null, not a crash");
    }

    @Test
    public void withInfoEncodesAndJoinsCorrectly() {
        assertEquals(tripUtil.withInfo("/account/family.jsf", "Lucy's profile saved."),
                "/account/family.jsf?info=Lucy%27s+profile+saved.");
        assertEquals(tripUtil.withInfo("/trip/itinerary.jsf?trip=x", "ok"),
                "/trip/itinerary.jsf?trip=x&info=ok", "An existing query string joins with &");
    }

    /** The page-facing helpers are thin, but a page calls them outside a request too (no FacesContext). */
    @Test
    public void pageHelpersAreSafeWithoutAFacesContext() {
        tripUtil.setCallbackParam("goTo", "/x");   // a no-op, never a NullPointerException
        assertEquals(tripUtil.getContextPath(), "", "no context means the root context path");
    }
    /**
     * A signed-in user refused by a page gate goes home with this message, never to login: signing in again
     * grants nothing, so the login bounce looped forever. The message must name what to ask for.
     */
    @Test
    public void notAllowedMessageNamesWhatThePageNeeds() {
        assertEquals(TripUtilCommands.notAllowedMessage("tripFinAdmin"),
                "You don't have permission to open that page. It needs the Trip Finance Admin role on this trip;"
                        + " ask the trip's organizer to add it.",
                "A trip role is named as the trip editor labels it");
        assertEquals(TripUtilCommands.notAllowedMessage("configAdmin"),
                "You don't have permission to open that page. It needs permission to manage site settings,"
                        + " clear caches and choose who reads the support channel.",
                "Any other known privilege is described");
        assertEquals(TripUtilCommands.notAllowedMessage(null),
                "You don't have permission to open that page. Ask a site admin if you need access.",
                "A role-only gate (no privilege) points at a site admin");
        assertEquals(TripUtilCommands.notAllowedMessage("  "), TripUtilCommands.notAllowedMessage(null),
                "EL hands a blank for an unset privilege");
        assertEquals(TripUtilCommands.notAllowedMessage("someCustomPriv"),
                TripUtilCommands.notAllowedMessage(null), "An unknown privilege name is never shown raw");
    }

    @Test
    public void notAllowedUrlGoesHomeWithTheMessageAsAnError() {
        final String url = tripUtil.notAllowedUrl("tripFinAdmin");
        assertTrue(url.startsWith("/?error="), url);
        assertEquals(URLDecoder.decode(url.substring("/?error=".length()), StandardCharsets.UTF_8),
                TripUtilCommands.notAllowedMessage("tripFinAdmin"));
    }
}
