package org.paulsens.trip.site;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.content.V2PageBootstrap;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.Test;

/** The one rule behind every public listing: own-only on an org site, double-gated on a shared site. */
public class ListingScopeTest {

    private static final String HOSTED = "11111111-1111-4111-8111-111111111111";      // has a subdomain
    private static final String SHARED_ONLY = "22222222-2222-4222-8222-222222222222"; // no site of its own
    private static final String OPTED_OUT = "33333333-3333-4333-8333-333333333333";   // hosted, opted out
    private static final String UNKNOWN = "44444444-4444-4444-8444-444444444444";

    private final Map<String, Organization> orgs = new HashMap<>();

    public ListingScopeTest() {
        orgs.put(HOSTED, org(HOSTED, "acme", null));
        orgs.put(SHARED_ONLY, org(SHARED_ONLY, null, null));
        orgs.put(OPTED_OUT, org(OPTED_OUT, "quiet", Boolean.FALSE));
    }

    private static Organization org(final String id, final String slug, final Boolean allowShared) {
        final Organization org = new Organization();
        org.setId(Organization.Id.from(id));
        org.setName(id.substring(0, 4));
        org.setSlug(slug);
        org.setAllowSharedSites(allowShared);
        return org;
    }

    private ListingScope scope(final SiteContext site, final List<String> include) {
        return new ListingScope(site, include, id -> Optional.ofNullable(orgs.get(id.getValue())));
    }

    @Test
    public void anOrgSiteListsOnlyItsOwnContent() {
        final ListingScope acme = scope(SiteContext.org(Organization.Id.from(HOSTED), "acme", "acme.x"), null);
        Assert.assertTrue(acme.shows(HOSTED));
        Assert.assertFalse(acme.shows(SHARED_ONLY));
        Assert.assertFalse(acme.shows(null), "org-less legacy content belongs to nobody");
        // Curation lists are a shared-site concept; they never widen an org site.
        Assert.assertFalse(scope(SiteContext.org(Organization.Id.from(HOSTED), "acme", "acme.x"),
                List.of(SHARED_ONLY)).shows(SHARED_ONLY));
    }

    @Test
    public void aSharedSiteWithoutACurationListShowsTheOrgsThatHaveNoSiteOfTheirOwn() {
        final ListingScope shared = scope(SiteContext.shared("www.visitqueenofpeace.com"), null);
        Assert.assertTrue(shared.shows(null), "legacy org-less content keeps listing");
        Assert.assertTrue(shared.shows(SHARED_ONLY), "today's tenants keep listing");
        Assert.assertFalse(shared.shows(HOSTED), "a newly hosted org is off the shared site until picked");
        Assert.assertFalse(shared.shows(UNKNOWN), "an unknown org id is listed only by explicit pick");
        Assert.assertFalse(shared.shows(OPTED_OUT));
        Assert.assertTrue(scope(SiteContext.marketing("unitetrip.com"), List.of()).shows(SHARED_ONLY),
                "an empty list is no list");
    }

    @Test
    public void aCurationListIsTheSiteSideOfTheDoubleGate() {
        final ListingScope picked = scope(SiteContext.shared("localhost"), List.of(HOSTED, OPTED_OUT, UNKNOWN));
        Assert.assertTrue(picked.shows(HOSTED), "picked by the site admin");
        Assert.assertFalse(picked.shows(SHARED_ONLY), "a list is exhaustive: unpicked orgs drop off");
        Assert.assertFalse(picked.shows(OPTED_OUT), "the org side wins: opted out is never shown");
        Assert.assertTrue(picked.shows(UNKNOWN), "an explicit pick lists even an org the cache cannot read");
        Assert.assertTrue(picked.shows(null), "legacy org-less content is unaffected by curation");
    }

    private ListingScope reach(final SiteContext site, final List<String> pageCuration) {
        return new ListingScope(site, null, id -> Optional.ofNullable(orgs.get(id.getValue())), () -> pageCuration);
    }

    /** The app's home host: an API client on the marketing host reaches every org; a page there does not. */
    @Test
    public void anApiClientOnTheMarketingHostReachesEveryOrganization() {
        final ListingScope page = reach(SiteContext.marketing("unitetrip.com"), List.of());
        Assert.assertFalse(page.reaches(HOSTED), "a page on the marketing host keeps the double gate");
        Assert.assertFalse(page.reaches(OPTED_OUT));
        final ListingScope app = reach(SiteContext.marketing("unitetrip.com").forApiClient(), List.of());
        Assert.assertTrue(app.reaches(HOSTED) && app.reaches(OPTED_OUT) && app.reaches(UNKNOWN)
                && app.reaches(null), "membership, not curation, scopes the app's trips");
        // Only the product's own host: an org's site and the shared site answer the app as they answer pages.
        final ListingScope acmeApp = reach(SiteContext.org(Organization.Id.from(HOSTED), "acme", "acme.x")
                .forApiClient(), List.of());
        Assert.assertTrue(acmeApp.reaches(HOSTED));
        Assert.assertFalse(acmeApp.reaches(SHARED_ONLY));
        Assert.assertFalse(reach(SiteContext.shared("localhost").forApiClient(), List.of()).reaches(HOSTED));
        final SiteContext once = SiteContext.marketing("m").forApiClient();
        Assert.assertSame(once.forApiClient(), once, "idempotent");
        // The open-trips listing (getPublicTrips -> shows) must not keep the curation the page keeps: with
        // it, an organization that opted out of shared sites had no open trips in the app's Find a Trip.
        Assert.assertFalse(page.shows(OPTED_OUT), "the page still curates");
        Assert.assertTrue(app.shows(OPTED_OUT) && app.shows(HOSTED) && app.shows(UNKNOWN),
                "the app's open listing lists every organization's public trips");
        Assert.assertFalse(acmeApp.shows(SHARED_ONLY), "an org site still lists only its own");
    }

    @Test
    public void whatASiteDoesNotListItDoesNotReach() {
        // Off a bound request there is no host to draw a boundary from: everything is reachable.
        final ListingScope unbound = reach(SiteContext.shared(null), List.of());
        Assert.assertTrue(unbound.reaches(HOSTED) && unbound.reaches(OPTED_OUT) && unbound.reaches(null)
                && unbound.reaches(UNKNOWN), "the system context reaches every organization");
        // An org's own site reaches only its own.
        final ListingScope acme = reach(SiteContext.org(Organization.Id.from(HOSTED), "acme", "acme.x"),
                List.of(SHARED_ONLY));
        Assert.assertTrue(acme.reaches(HOSTED));
        Assert.assertFalse(acme.reaches(SHARED_ONLY), "a page curation never widens an org site");
        Assert.assertFalse(acme.reaches(null), "org-less legacy content is not the org's");
        // A shared site reaches its sharing tenants and legacy content, and a hosted org only while its
        // page's sections curate that org in (the org side of the gate still holding).
        final ListingScope uncurated = reach(SiteContext.shared("localhost"), List.of());
        Assert.assertTrue(uncurated.reaches(SHARED_ONLY) && uncurated.reaches(null));
        Assert.assertFalse(uncurated.reaches(HOSTED), "a hosted org is off the shared site until curated");
        Assert.assertFalse(uncurated.reaches(UNKNOWN));
        final ListingScope curated = reach(SiteContext.shared("localhost"), List.of(HOSTED, OPTED_OUT));
        Assert.assertTrue(curated.reaches(HOSTED), "curated by a section of the shared page");
        Assert.assertTrue(curated.reaches(SHARED_ONLY), "curating a hosted org drops nobody else");
        Assert.assertTrue(curated.reaches(null));
        Assert.assertFalse(curated.reaches(OPTED_OUT), "the org side wins: opted out is never reached");
        Assert.assertFalse(curated.reaches(UNKNOWN));
    }

    @Test
    public void siteWideSurfacesListACuratedHostedOrgOnASharedSiteOnly() {
        final SiteContext shared = SiteContext.shared("visitqueenofpeace.com");
        final ListingScope menus = new ListingScope(shared, List.of(),
                id -> Optional.ofNullable(orgs.get(id.getValue())), () -> List.of(HOSTED, OPTED_OUT));
        Assert.assertTrue(menus.listsSiteWide(HOSTED), "curated by the page: the menus list it too");
        Assert.assertFalse(menus.shows(HOSTED), "while shows() keeps its uncurated default");
        Assert.assertFalse(menus.listsSiteWide(OPTED_OUT), "the org side of the gate still holds");
        Assert.assertTrue(menus.listsSiteWide(SHARED_ONLY));
        Assert.assertTrue(menus.listsSiteWide(null));
        Assert.assertFalse(menus.listsSiteWide(UNKNOWN));

        final ListingScope uncurated = new ListingScope(shared, List.of(),
                id -> Optional.ofNullable(orgs.get(id.getValue())), List::of);
        Assert.assertFalse(uncurated.listsSiteWide(HOSTED), "nobody curated it: it stays off");
        final ListingScope section = new ListingScope(shared, List.of(SHARED_ONLY),
                id -> Optional.ofNullable(orgs.get(id.getValue())), () -> List.of(HOSTED));
        Assert.assertFalse(section.listsSiteWide(HOSTED), "a section's own pick list stays exhaustive");
        final ListingScope orgSite = new ListingScope(SiteContext.org(Organization.Id.from(SHARED_ONLY), "s", "s.x"),
                List.of(), id -> Optional.ofNullable(orgs.get(id.getValue())), () -> List.of(HOSTED));
        Assert.assertFalse(orgSite.listsSiteWide(HOSTED), "an org site lists its own content only");
    }

    @Test
    public void theSharedPagesCurationIsReadFromItsStoredSections() throws Exception {
        DAO.getInstance();
        final SiteContext shared = SiteContext.shared("localhost");
        final String sectionId = "lst-" + java.util.UUID.randomUUID();
        final String childId = "lst-child-" + java.util.UUID.randomUUID();
        final Map<String, String> values = new HashMap<>(Map.of(ListingScope.INCLUDE_ORGS_PROPERTY,
                FakeData.ACME_ORG_ID + "," + HOSTED));
        final Map<String, String> childValues = new HashMap<>(Map.of(ListingScope.INCLUDE_ORGS_PROPERTY,
                SHARED_ONLY));
        try {
            Assert.assertFalse(ListingScope.curatedOnPageOf(shared).contains(FakeData.ACME_ORG_ID),
                    "the seeded shared page curates no hosted org");
            Assert.assertFalse(reachableOn(shared, FakeData.ACME_ORG_ID),
                    "Acme (hosted) is off the shared site until a section curates it");
            Assert.assertTrue(DAO.getInstance().saveContent(new ContentInstance(sectionId,
                    V2PageBootstrap.PAGE_KEY, "Trips", "pilgrimages", 1, values, null, 99, 0, null, null), 1));
            Assert.assertTrue(DAO.getInstance().saveContent(new ContentInstance(childId,
                    sectionId, "Child", "pilgrimages", 1, childValues, null, 0, 0, null, null), 1));
            final List<String> curated = ListingScope.curatedOnPageOf(shared);
            Assert.assertTrue(curated.containsAll(List.of(FakeData.ACME_ORG_ID, HOSTED, SHARED_ONLY)),
                    "top-level sections and container children both count: " + curated);
            Assert.assertTrue(reachableOn(shared, FakeData.ACME_ORG_ID), "curated in: reachable on the shared site");
            Assert.assertFalse(reachableOn(SiteContext.org(Organization.Id.from(FakeData.BETA_ORG_ID), "beta",
                    "beta.localhost"), FakeData.ACME_ORG_ID), "never on another org's site");
        } finally {
            DAO.getInstance().deleteContent(childId);
            DAO.getInstance().deleteContent(sectionId);
        }
        Assert.assertFalse(reachableOn(shared, FakeData.ACME_ORG_ID), "the curation left with the section");
        Assert.assertTrue(reachableOn(shared, FakeData.CFPW_ORG_ID));
        Assert.assertTrue(ListingScope.reachable(FakeData.ACME_ORG_ID), "unbound: everything is reachable");
        // A read that blows up (here: a site whose page key cannot even be formed) curates nothing.
        Assert.assertEquals(ListingScope.curatedOnPageOf(SiteContext.org(null, "x", "x.localhost")), List.of());
    }

    /**
     * A home page's language version decides what THAT version shows, never what the site reaches
     * ({@code docs/i18n.md}, "Language versions of a page"): its Trip Listings curation is not the site's, so a
     * Spanish version picking a hosted organization lists nothing new and opens no door to its trips, whatever
     * language the request is in.
     */
    @Test
    public void aLanguageVersionOfTheHomePageDoesNotChangeWhatTheSiteLists() throws Exception {
        DAO.getInstance();
        final SiteContext shared = SiteContext.shared("localhost");
        final String sectionId = "lst-es-" + java.util.UUID.randomUUID();
        final Map<String, String> values = new HashMap<>(Map.of(ListingScope.INCLUDE_ORGS_PROPERTY,
                FakeData.ACME_ORG_ID));
        final List<String> before = ListingScope.curatedOnPageOf(shared);
        Assert.assertTrue(DAO.getInstance().saveContent(new ContentInstance(sectionId,
                V2PageBootstrap.PAGE_KEY + "@es", "Viajes", "pilgrimages", 1, values, null, 99, 0, null, null), 1));
        try {
            Assert.assertEquals(ListingScope.curatedOnPageOf(shared), before, "only the unmarked page curates");
            for (final Locale locale : List.of(Locale.ENGLISH, Locale.of("es"))) {
                final Boolean reached = ScopedValue.where(RequestContext.SCOPE,
                        RequestContext.of(null, null, shared).withLocale(locale))
                        .call(() -> ListingScope.reachable(FakeData.ACME_ORG_ID));
                Assert.assertFalse(reached, "Acme stays off the shared site for a reader in " + locale);
            }
        } finally {
            DAO.getInstance().deleteContent(sectionId);
        }
    }

    private static boolean reachableOn(final SiteContext site, final String orgId) throws Exception {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site))
                .call(() -> ListingScope.reachable(orgId));
    }

    @Test
    public void theRequestBoundFactoryReadsTheSiteAndTheCachedOrgs() throws Exception {
        DAO.getInstance();
        // Unbound = the shared site: CFPW (no site of its own) lists by default, hosted Acme does not.
        Assert.assertTrue(ListingScope.forSite().shows(null));
        Assert.assertTrue(ListingScope.forSite().shows(FakeData.CFPW_ORG_ID));
        Assert.assertFalse(ListingScope.forSite().shows(FakeData.ACME_ORG_ID));
        Assert.assertEquals(ListingScope.parseIds(" a, b ,,c b "), List.of("a", "b", "c"));
        Assert.assertEquals(ListingScope.parseIds(null), List.of());
        Assert.assertFalse(ListingScope.forInstance(Map.of("other", "x")).shows(FakeData.ACME_ORG_ID));
        Assert.assertTrue(ListingScope.forInstance(Map.of(ListingScope.INCLUDE_ORGS_PROPERTY,
                FakeData.ACME_ORG_ID)).shows(FakeData.ACME_ORG_ID));
        Assert.assertFalse(ListingScope.forInstance(null).shows(FakeData.ACME_ORG_ID));
        final Organization.Id acme = Organization.Id.from(FakeData.ACME_ORG_ID);
        final Boolean onAcme = ScopedValue.where(RequestContext.SCOPE,
                RequestContext.of(null, null, SiteContext.org(acme, "acme", "acme.localhost")))
                .call(() -> ListingScope.forSite(List.of(FakeData.CFPW_ORG_ID)).shows(FakeData.CFPW_ORG_ID));
        Assert.assertFalse(onAcme, "on Acme's site, CFPW's content never lists, list or no list");
        Assert.assertTrue(ListingScope.forSite(List.of(FakeData.ACME_ORG_ID)).shows(FakeData.ACME_ORG_ID),
                "the shared site lists Acme once a site admin picks it (Acme allows shared sites)");
        Assert.assertFalse(ListingScope.forSite().shows("not-a-real-org-id"));
    }

    // ------------------------------------------------------------------ discoverable (medjugorje#155)

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 17);

    /** A public trip of {@code orgId} running from {@code startInDays} to {@code endInDays} after TODAY. */
    private static Trip publicTrip(final String orgId, final int startInDays, final int endInDays) {
        final Trip trip = Trip.builder()
                .openToPublic(true)
                .startDate(TODAY.plusDays(startInDays).atTime(9, 0))
                .endDate(TODAY.plusDays(endInDays).atTime(18, 0))
                .build();
        trip.setOrgId(orgId);
        return trip;
    }

    private Optional<Organization> ownerOf(final Trip trip) {
        return Optional.ofNullable(orgs.get(trip.getOrgId()));
    }

    private boolean discoverable(final Trip trip) {
        return ListingScope.discoverable(trip, ownerOf(trip), TODAY);
    }

    /** The rule's three conditions, each alone able to refuse: shown on the homepage, an org that allows, not ended. */
    @Test
    public void discoverNeedsAPublicTripAnAllowingOrgAndAFutureEnd() {
        Assert.assertTrue(discoverable(publicTrip(HOSTED, 30, 40)), "public, the org allows, upcoming");
        Assert.assertTrue(discoverable(publicTrip(SHARED_ONLY, 30, 40)), "an org with no site of its own too");

        final Trip unlisted = publicTrip(HOSTED, 30, 40);
        unlisted.setOpenToPublic(false);
        Assert.assertFalse(discoverable(unlisted), "Show on homepage off");
        final Trip neverSet = publicTrip(HOSTED, 30, 40);
        neverSet.setOpenToPublic(null);
        Assert.assertFalse(discoverable(neverSet), "a row with no openToPublic at all was never made public");

        Assert.assertFalse(discoverable(publicTrip(OPTED_OUT, 30, 40)), "the org turned Shared sites off");
        Assert.assertFalse(discoverable(publicTrip(HOSTED, -20, -1)), "ended yesterday");
    }

    /** Owner decision 2026-11-17: a Shared sites value nobody ever touched counts as ON, as the checkbox shows it. */
    @Test
    public void aNeverTouchedSharedSitesValueCountsAsOn() {
        Assert.assertNull(orgs.get(HOSTED).getAllowSharedSites(), "the fixture: never set");
        Assert.assertTrue(discoverable(publicTrip(HOSTED, 30, 40)));
        final Organization explicit = org(HOSTED, "acme", Boolean.TRUE);
        Assert.assertTrue(ListingScope.discoverable(publicTrip(HOSTED, 30, 40), Optional.of(explicit), TODAY));
    }

    /**
     * No organization (a legacy row), an organization that cannot be read, and somebody else's organization all
     * refuse: there is nobody to consent, to name or to join. The reverse of {@code shows}, which keeps org-less
     * content on the shared sites.
     */
    @Test
    public void aTripWithNoOrgOrAnUnknownOrgIsNotDiscoverable() {
        Assert.assertFalse(discoverable(publicTrip(null, 30, 40)), "no org");
        Assert.assertFalse(discoverable(publicTrip(" ", 30, 40)), "a blank org id is no org");
        Assert.assertFalse(discoverable(publicTrip(UNKNOWN, 30, 40)), "an org id no organization answers to");
        Assert.assertFalse(ListingScope.discoverable(publicTrip(UNKNOWN, 30, 40), null, TODAY), "no lookup result");
        Assert.assertFalse(ListingScope.discoverable(publicTrip(OPTED_OUT, 30, 40),
                Optional.of(orgs.get(HOSTED)), TODAY), "another org's consent is not this one's");
        Assert.assertFalse(ListingScope.discoverable(publicTrip(null, 30, 40),
                Optional.of(orgs.get(HOSTED)), TODAY), "an org handed in does not give an org-less trip one");
    }

    /** "Not ended" is by DATE: a trip is listed through its last day, and by its start when it has no end. */
    @Test
    public void aTripIsDiscoverableThroughItsLastDay() {
        Assert.assertTrue(discoverable(publicTrip(HOSTED, -5, 0)), "under way, ending today");
        Assert.assertTrue(discoverable(publicTrip(HOSTED, -5, 3)), "under way");
        Assert.assertFalse(discoverable(publicTrip(HOSTED, -5, -1)), "ended yesterday");

        final Trip noEnd = publicTrip(HOSTED, 0, 0);
        noEnd.setEndDate(null);
        Assert.assertTrue(discoverable(noEnd), "no end date: its start stands in, and that is today");
        noEnd.setStartDate(TODAY.minusDays(1).atTime(9, 0));
        Assert.assertFalse(discoverable(noEnd), "no end date and it started yesterday");
        noEnd.setStartDate(null);
        Assert.assertFalse(discoverable(noEnd), "no dates at all: neither upcoming nor sortable");

        Assert.assertFalse(ListingScope.discoverable(null, Optional.of(orgs.get(HOSTED)), TODAY), "no trip");
        Assert.assertFalse(ListingScope.discoverable(publicTrip(HOSTED, 30, 40), ownerOf(publicTrip(HOSTED, 1, 2)),
                null), "no day to compare with");
    }

    /**
     * The rule never asks which site the request is for: bound to the one host that reaches everything, an
     * opted-out organization's trip is still refused.
     */
    @Test
    public void noHostWidensTheRule() throws Exception {
        final SiteContext everything = SiteContext.marketing("unitetrip.com").forApiClient();
        Assert.assertTrue(everything.reachesEverything(), "the fixture: the app on the product's own host");
        final Trip optedOut = publicTrip(OPTED_OUT, 30, 40);
        final Boolean listed = ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, everything))
                .call(() -> discoverable(optedOut));
        Assert.assertFalse(listed);
    }

    /** The consent half alone: everything {@code discoverable} asks except the dates. */
    @Test
    public void sharedAcrossOrgsIsDiscoverableWithoutItsDates() {
        Assert.assertTrue(ListingScope.sharedAcrossOrgs(publicTrip(HOSTED, -20, -1), ownerOf(publicTrip(HOSTED, 1, 2))),
                "ended yesterday: still shared");
        final Trip undated = publicTrip(HOSTED, 1, 2);
        undated.setStartDate(null);
        undated.setEndDate(null);
        Assert.assertTrue(ListingScope.sharedAcrossOrgs(undated, ownerOf(undated)), "no dates at all");

        final Trip unlisted = publicTrip(HOSTED, 30, 40);
        unlisted.setOpenToPublic(false);
        Assert.assertFalse(ListingScope.sharedAcrossOrgs(unlisted, ownerOf(unlisted)), "Show on homepage off");
        final Trip optedOut = publicTrip(OPTED_OUT, -20, -1);
        Assert.assertFalse(ListingScope.sharedAcrossOrgs(optedOut, ownerOf(optedOut)), "Shared sites off");
        Assert.assertFalse(ListingScope.sharedAcrossOrgs(publicTrip(null, 1, 2), Optional.empty()), "no org");
        Assert.assertFalse(ListingScope.sharedAcrossOrgs(publicTrip(UNKNOWN, 1, 2), null), "no lookup result");
        Assert.assertFalse(
                ListingScope.sharedAcrossOrgs(publicTrip(OPTED_OUT, 1, 2), ownerOf(publicTrip(HOSTED, 1, 2))),
                "another organization's consent is not this one's");
        Assert.assertFalse(ListingScope.sharedAcrossOrgs(null, ownerOf(publicTrip(HOSTED, 1, 2))), "no trip");
    }

    /** The album's rule on the product host differs from the listing's in exactly one thing: an ended trip. */
    @Test
    public void anEndedTripLeavesTheListingButKeepsItsAlbumAcrossOrgs() throws IOException {
        final LocalDateTime ended = LocalDateTime.now().minusDays(1);
        final Trip over = Trip.builder().openToPublic(true).startDate(ended.minusDays(5)).endDate(ended).build();
        over.setOrgId(savedOrg(null));
        final Trip overOptedOut =
                Trip.builder().openToPublic(true).startDate(ended.minusDays(5)).endDate(ended).build();
        final String optedOutOrg = savedOrg(Boolean.FALSE);
        overOptedOut.setOrgId(optedOutOrg);
        final Trip orgless = Trip.builder().openToPublic(true).startDate(ended.minusDays(5)).endDate(ended).build();

        Assert.assertFalse(ListingScope.listedAcrossOrgs(over, Set.of()), "the listing drops an ended trip");
        Assert.assertTrue(ListingScope.albumAcrossOrgs(over, Set.of()), "its album stays");
        Assert.assertTrue(ListingScope.sharedAcrossOrgsNow(over));
        Assert.assertFalse(ListingScope.albumAcrossOrgs(overOptedOut, Set.of()), "never without the org's consent");
        Assert.assertFalse(ListingScope.sharedAcrossOrgsNow(overOptedOut));
        Assert.assertTrue(ListingScope.albumAcrossOrgs(overOptedOut, Set.of(optedOutOrg)), "its own member");
        Assert.assertFalse(ListingScope.albumAcrossOrgs(orgless, Set.of()),
                "a trip with no organization belongs to nobody the caller is in, and has no consent to give");
        Assert.assertFalse(ListingScope.sharedAcrossOrgsNow(orgless));
        Assert.assertFalse(ListingScope.sharedAcrossOrgsNow(null));
    }

    /** The request-path form reads the cached organization (this test's own two, one of them opted out). */
    @Test
    public void discoverableNowReadsTheCachedOrganization() throws IOException {
        final LocalDateTime soon = LocalDateTime.now().plusDays(10);
        final Trip allowed = Trip.builder().openToPublic(true).startDate(soon).endDate(soon.plusDays(5)).build();
        allowed.setOrgId(savedOrg(null));
        final Trip optedOut = Trip.builder().openToPublic(true).startDate(soon).endDate(soon.plusDays(5)).build();
        optedOut.setOrgId(savedOrg(Boolean.FALSE));
        final Trip orgless = Trip.builder().openToPublic(true).startDate(soon).endDate(soon.plusDays(5)).build();
        final Trip blankOrg = Trip.builder().openToPublic(true).startDate(soon).endDate(soon.plusDays(5)).build();
        blankOrg.setOrgId(" ");

        Assert.assertTrue(ListingScope.discoverableNow(allowed));
        Assert.assertFalse(ListingScope.discoverableNow(optedOut), "its organization keeps off shared surfaces");
        Assert.assertFalse(ListingScope.discoverableNow(orgless));
        Assert.assertFalse(ListingScope.discoverableNow(blankOrg));
        Assert.assertFalse(ListingScope.discoverableNow(null));
    }

    /**
     * The one rule every signed-in read on the product's own host asks: a trip crosses to a caller when it is not
     * crossing an organization for them (no organization, or one of theirs) or when Discover would list it.
     */
    @Test
    public void onTheProductHostATripCrossesOnlyToItsOwnOrgsMembersUnlessDiscoverable() throws IOException {
        final LocalDateTime soon = LocalDateTime.now().plusDays(10);
        final String optedOutOrg = savedOrg(Boolean.FALSE);
        final Trip optedOut = Trip.builder().openToPublic(true).startDate(soon).endDate(soon.plusDays(5)).build();
        optedOut.setOrgId(optedOutOrg);
        final Trip allowed = Trip.builder().openToPublic(true).startDate(soon).endDate(soon.plusDays(5)).build();
        allowed.setOrgId(savedOrg(null));
        final Trip orgless = Trip.builder().openToPublic(true).startDate(soon).endDate(soon.plusDays(5)).build();
        final Trip ended = Trip.builder().openToPublic(true).startDate(soon.minusDays(40))
                .endDate(soon.minusDays(30)).build();
        ended.setOrgId(allowed.getOrgId());

        Assert.assertFalse(ListingScope.listedAcrossOrgs(optedOut, List.of()), "a stranger to an opted-out org");
        Assert.assertFalse(ListingScope.listedAcrossOrgs(optedOut, List.of("some-other-org")));
        Assert.assertTrue(ListingScope.listedAcrossOrgs(optedOut, List.of(optedOutOrg)), "its own member");
        Assert.assertTrue(ListingScope.listedAcrossOrgs(allowed, List.of()), "discoverable: anyone");
        Assert.assertFalse(ListingScope.listedAcrossOrgs(orgless, List.of()),
                "no organization: nobody's to show (every trip has one since 2026-12-01)");
        Assert.assertFalse(ListingScope.listedAcrossOrgs(ended, List.of()), "ended: not discoverable any more");
        Assert.assertTrue(ListingScope.listedAcrossOrgs(ended, List.of(allowed.getOrgId())), "but still its members'");
    }

    private static String savedOrg(final Boolean allowShared) throws IOException {
        final Organization org = Organization.builder().name("Listing scope org " + System.nanoTime()).build();
        org.setAllowSharedSites(allowShared);
        Assert.assertTrue(DAO.getInstance().saveOrganization(org));
        return org.getId().getValue();
    }
}
