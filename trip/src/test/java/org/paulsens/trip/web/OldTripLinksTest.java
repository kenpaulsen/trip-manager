package org.paulsens.trip.web;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SharedSiteOrg;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * A link to a trip partner's trip, arriving on the host of the organization whose own site answers on a shared
 * host, goes on to the partner's own site ({@link OldTripLinks}); on every other host, and for every other trip,
 * the request is served as usual, so no host says whether an id is another organization's trip.
 */
public class OldTripLinksTest {

    private static final String HOME = "11111111-0000-4000-8000-000000000001";
    private static final String PARTNER = "22222222-0000-4000-8000-000000000002";
    private static final String STRANGER = "33333333-0000-4000-8000-000000000003";
    private static final String SITELESS = "44444444-0000-4000-8000-000000000004";
    private static final String PAGE = "/trip/tripDetails.jsf";

    private static final SiteContext HOME_SITE = SiteContext.org(Organization.Id.from(HOME), "home", "home.example");
    private static final SiteContext PARTNER_SITE =
            SiteContext.org(Organization.Id.from(PARTNER), "partner", "partner.example");

    private final Map<String, Organization> orgs = new HashMap<>();
    private final Map<String, Trip> trips = new HashMap<>();

    @BeforeMethod
    public void seed() {
        SharedSiteOrg.install("home");
        orgs.clear();
        trips.clear();
        orgs.put(HOME, org(HOME, "home", PARTNER));
        orgs.put(PARTNER, org(PARTNER, "partner", HOME));
        orgs.put(STRANGER, org(STRANGER, "stranger"));
        orgs.put(SITELESS, org(SITELESS, null, HOME));
        trips.put("own", trip("own", HOME));
        trips.put("theirs", trip("theirs", PARTNER));
        trips.put("strangers", trip("strangers", STRANGER));
        trips.put("siteless", trip("siteless", SITELESS));
        trips.put("orgless", trip("orgless", null));
    }

    @AfterMethod
    public void uninstall() {
        SharedSiteOrg.install(null);
    }

    private static Organization org(final String id, final String slug, final String... partners) {
        final Organization org = new Organization();
        org.setId(Organization.Id.from(id));
        org.setSlug(slug);
        org.setTripPartnerIds(partners.length == 0 ? null : List.of(partners));
        return org;
    }

    private static Trip trip(final String id, final String orgId) {
        final Trip trip = Trip.builder().id(id).build();
        trip.setOrgId(orgId);
        return trip;
    }

    private String onward(final String path, final String tripId, final SiteContext site) {
        final Map<String, String> query = new HashMap<>();
        query.put(OldTripLinks.TRIP_PARAM, tripId);
        return onward(path, query, site);
    }

    /** A GET for {@code path} (a page under no context path) with exactly this query. */
    private String onward(final String path, final Map<String, String> query, final SiteContext site) {
        return OldTripLinks.ownerAddress(path, path == null ? null : LegacyPages.canonical(path, null), query::get,
                site, trips::get, orgs::get, owner -> "https://" + owner.getSlug() + ".example");
    }

    /** The owner's address for a link to {@code page} about the partner's trip with these further parameters. */
    private String carried(final String page, final String... pairs) {
        final Map<String, String> query = new HashMap<>();
        query.put(OldTripLinks.TRIP_PARAM, "theirs");
        for (int i = 0; i < pairs.length; i += 2) {
            query.put(pairs[i], pairs[i + 1]);
        }
        final String address = onward(page, query, HOME_SITE);
        Assert.assertNotNull(address, page);
        final String start = "https://partner.example" + page + "?trip=theirs";
        Assert.assertTrue(address.startsWith(start), address);
        return address.substring(start.length());
    }

    @Test
    public void aTicketKeepsItsCode() {
        Assert.assertEquals(carried("/trip/ticket.jsf", "t", "ABCD-EFGH-IJKL-MNOP-QRST-UVWX-YZ"),
                "&t=ABCD-EFGH-IJKL-MNOP-QRST-UVWX-YZ");
        Assert.assertEquals(carried("/trip/ticket.jsf", "t", "ABCD EFGH"), "", "a space is not in a code as linked");
        Assert.assertEquals(carried("/trip/ticket.jsf", "t", "A&to=/x"), "");
        Assert.assertEquals(carried("/trip/ticket.jsf", "token", "sel.val"), "", "not a parameter of this page");
    }

    @Test
    public void aChatInvitationKeepsItsToken() {
        Assert.assertEquals(carried("/trip/chatInvite.jsf", "token", "aaa_-aaa.a_a-a"), "&token=aaa_-aaa.a_a-a");
        Assert.assertEquals(carried("/trip/chatInvite.jsf", "token", "a.b.c"), "", "one selector, one validator");
        Assert.assertEquals(carried("/trip/chatInvite.jsf", "token", "a.b#frag"), "");
        Assert.assertEquals(carried("/trip/chatInvite.jsf", "token", "a%2Eb"), "");
    }

    @Test
    public void aPaymentsReturnKeepsItsPaymentItsReferenceAndItsCancelMark() {
        for (final String page : List.of("/trip/payment.jsf", "/trip/joinTrip.jsf")) {
            Assert.assertEquals(carried(page, "payment", "pay-123", "token", "5O190127TN364715T", "cancelled",
                    "true"), "&cancelled=true&payment=pay-123&token=5O190127TN364715T", page);
            Assert.assertEquals(carried(page, "payment", "pay 123", "cancelled", "yes", "again", "pay-123"), "",
                    "a value of another shape is dropped, and starting over is never carried");
        }
        Assert.assertEquals(carried("/trip/pay.jsf", "org", PARTNER), "",
                "who is paid is the owner's own answer on its site");
    }

    @Test
    public void anAlbumLinkKeepsItsPhoto() {
        final String key = "chat/theirs/20260101-120000000-abc234-small.jpg";
        for (final String page : List.of("/trip/tripMedia.jsf", "/trip/chat.jsf")) {
            Assert.assertEquals(carried(page, "photo", key), "&photo=" + key, page);
            Assert.assertEquals(carried(page, "photo", "chat/theirs/../../org/x/secret.pdf"), "", page);
            Assert.assertEquals(carried(page, "photo", "https://evil.example/a.jpg"), "", page);
            Assert.assertEquals(carried(page, "photo", "chat/theirs/a.jpg&x=1"), "", page);
        }
    }

    @Test
    public void anItineraryKeepsWhoseItIs() {
        for (final String page : List.of("/trip/itinerary.jsf", "/trip/itinerary-print.jsf",
                "/trip/sharedItinerary.jsf")) {
            Assert.assertEquals(carried(page, "id", "9b2f6c1e-0000-4000-8000-00000000abcd"),
                    "&id=9b2f6c1e-0000-4000-8000-00000000abcd", page);
            Assert.assertEquals(carried(page, "id", "someone@example.com"), "", page);
            Assert.assertEquals(carried(page, "id", ""), "", page);
        }
    }

    /** The join page opened for somebody else names them by id: carried in that shape, dropped in any other. */
    @Test
    public void aJoinLinkKeepsWhoIsJoining() {
        final String person = "9b2f6c1e-0000-4000-8000-00000000abcd";
        Assert.assertEquals(carried("/trip/joinTrip.jsf", "id", person), "&id=" + person);
        Assert.assertEquals(carried("/trip/joinTrip.jsf", "id", person, "payment", "pay-123"),
                "&id=" + person + "&payment=pay-123");
        Assert.assertEquals(carried("/trip/joinTrip.jsf", "id", "someone@example.com"), "");
        Assert.assertEquals(carried("/trip/joinTrip.jsf", "id", person + "&to=/x"), "");
        Assert.assertEquals(carried("/trip/payment.jsf", "id", person), "", "not a parameter of the pay return");
    }

    /**
     * The return target of a sign-in, and anything else a page is not listed with, never leaves this host: not on a
     * listed page, not on an unlisted one, and whatever its value looks like.
     */
    @Test
    public void aReturnTargetAndAnUnlistedParameterAreDropped() {
        for (final String page : OldTripLinks.CARRIED.keySet()) {
            Assert.assertEquals(carried(page + ".jsf", "to", "/trip/tripDetails.jsf", "return", "abc", "error", "x",
                    "edit", "true", "lang", "es", "print", "true"), "", page);
            Assert.assertFalse(OldTripLinks.CARRIED.get(page).containsKey("to"), page);
            Assert.assertFalse(OldTripLinks.CARRIED.get(page).containsKey(OldTripLinks.TRIP_PARAM), page);
        }
        Assert.assertEquals(carried(PAGE, "to", "abc", "t", "ABCD", "token", "a.b", "id", "abc", "photo",
                "chat/theirs/a.jpg", "payment", "p1"), "", "a page with no list carries the trip id alone");
        Assert.assertEquals(carried("/trip/ticket.jsf", "t", "ABCD", "to", "abc", "id", "abc"), "&t=ABCD");
    }

    /** Under a context path the list is still found: it is keyed by the page, not by the request's path. */
    @Test
    public void theListIsKeyedByThePageNotByTheContextPath() {
        final Map<String, String> query = Map.of(OldTripLinks.TRIP_PARAM, "theirs", "t", "ABCD");
        Assert.assertEquals(OldTripLinks.ownerAddress("/app/trip/ticket.jsf", "/trip/ticket", query::get, HOME_SITE,
                trips::get, orgs::get, owner -> "https://partner.example"),
                "https://partner.example/app/trip/ticket.jsf?trip=theirs&t=ABCD");
        Assert.assertEquals(OldTripLinks.ownerAddress("/app/trip/ticket.jsf", null, query::get, HOME_SITE,
                trips::get, orgs::get, owner -> "https://partner.example"),
                "https://partner.example/app/trip/ticket.jsf?trip=theirs");
    }

    @Test
    public void aPartnersTripGoesOnToThePartnersOwnSiteWithItsPathAndItsIdOnly() {
        Assert.assertEquals(onward(PAGE, "theirs", HOME_SITE),
                "https://partner.example/trip/tripDetails.jsf?trip=theirs");
        Assert.assertEquals(onward("/trip/joinTrip.jsf", "theirs", HOME_SITE),
                "https://partner.example/trip/joinTrip.jsf?trip=theirs");
    }

    @Test
    public void everythingElseIsServedHere() {
        Assert.assertNull(onward(PAGE, "own", HOME_SITE), "this organization's own trip");
        Assert.assertNull(onward(PAGE, "strangers", HOME_SITE),
                "an organization that grants this one nothing: its trip must read as no trip at all");
        Assert.assertNull(onward(PAGE, "siteless", HOME_SITE), "a grantor with no site has nowhere to send anybody");
        Assert.assertNull(onward(PAGE, "orgless", HOME_SITE));
        Assert.assertNull(onward(PAGE, "no-such-trip", HOME_SITE));
        Assert.assertNull(onward(PAGE, (String) null, HOME_SITE));
        Assert.assertNull(onward(PAGE, "theirs&to=https://evil.example", HOME_SITE), "not an id: never looked up");
        Assert.assertNull(onward("/api/trips", "theirs", HOME_SITE), "pages only");
        Assert.assertNull(onward(null, "theirs", HOME_SITE));
    }

    @Test
    public void aRowThatCannotBeReadIsNoRow() {
        Assert.assertNull(OldTripLinks.read(OldTripLinksTest::storeAway));
        Assert.assertEquals(OldTripLinks.read(() -> java.util.Optional.of("row")), "row");
    }

    private static java.util.Optional<String> storeAway() {
        throw new IllegalStateException("the store is away");
    }

    @Test
    public void aWithdrawnGrantStopsTheRedirect() {
        orgs.get(PARTNER).setTripPartnerIds(null);
        Assert.assertNull(onward(PAGE, "theirs", HOME_SITE));
    }

    @Test
    public void onlyTheNamedOrganizationsHostAnswers() {
        final jakarta.servlet.http.HttpServletRequest request =
                org.mockito.Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
        org.mockito.Mockito.when(request.getMethod()).thenReturn("GET");
        org.mockito.Mockito.when(request.getRequestURI()).thenReturn(PAGE);
        org.mockito.Mockito.when(request.getServletPath()).thenReturn(PAGE);
        org.mockito.Mockito.when(request.getParameter(OldTripLinks.TRIP_PARAM)).thenReturn("own");
        Assert.assertNull(OldTripLinks.ownerAddress(request, PARTNER_SITE),
                "a trip partner's own host: another organization's trip there is no trip, as on every host");
        Assert.assertNull(OldTripLinks.ownerAddress(request, SiteContext.shared("localhost")));
        org.mockito.Mockito.verify(request, org.mockito.Mockito.never()).getParameter(OldTripLinks.TRIP_PARAM);

        SharedSiteOrg.install(null);
        Assert.assertNull(OldTripLinks.ownerAddress(request, HOME_SITE), "a deployment that names no organization");

        SharedSiteOrg.install("home");
        org.mockito.Mockito.when(request.getMethod()).thenReturn("POST");
        Assert.assertNull(OldTripLinks.ownerAddress(request, HOME_SITE), "a postback is never sent elsewhere");
        org.mockito.Mockito.when(request.getMethod()).thenReturn("GET");
        org.mockito.Mockito.when(request.getParameter(OldTripLinks.TRIP_PARAM)).thenReturn("no such trip");
        Assert.assertNull(OldTripLinks.ownerAddress(request, HOME_SITE), "served here: not an id");
    }
}
