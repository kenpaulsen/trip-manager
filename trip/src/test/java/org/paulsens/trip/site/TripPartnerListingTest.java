package org.paulsens.trip.site;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Trip partners ({@code docs/org-admin.md}, "Trip partners"): an organization's own Trip Listings section lists a
 * partner's trip only when the partner grants this organization AND the section picked it, and no other surface
 * of {@link ListingScope} ever lists or reaches a partner's trip.
 */
public class TripPartnerListingTest {

    private static final String RECEIVER = "aaaaaaaa-1111-4111-8111-111111111111";  // the site, receives
    private static final String GRANTOR = "bbbbbbbb-2222-4222-8222-222222222222";   // shares with RECEIVER
    private static final String STRANGER = "cccccccc-3333-4333-8333-333333333333";  // hosted, grants nobody
    private static final String SITELESS = "dddddddd-4444-4444-8444-444444444444";  // grants, but has no site
    private static final String PLATFORM = "eeeeeeee-5555-4555-8555-555555555555";  // the product's org, grants

    private final Map<String, Organization> orgs = new HashMap<>();
    private final SiteContext receiver = SiteContext.org(Organization.Id.from(RECEIVER), "receiver", "receiver.x");

    public TripPartnerListingTest() {
        orgs.put(RECEIVER, org(RECEIVER, "receiver"));
        orgs.put(GRANTOR, org(GRANTOR, "cfpw", RECEIVER));
        orgs.put(STRANGER, org(STRANGER, "other"));
        orgs.put(SITELESS, org(SITELESS, null, RECEIVER));
        orgs.put(PLATFORM, org(PLATFORM, Organization.PLATFORM_SLUG, RECEIVER));
    }

    private static Organization org(final String id, final String slug, final String... partners) {
        final Organization org = new Organization();
        org.setId(Organization.Id.from(id));
        org.setName(id.substring(0, 4));
        org.setSlug(slug);
        org.setTripPartnerIds(partners.length == 0 ? null : List.of(partners));
        return org;
    }

    private static Trip trip(final String id, final String orgId) {
        final Trip trip = Trip.builder().id(id).build();
        trip.setOrgId(orgId);
        return trip;
    }

    private ListingScope listing(final SiteContext site, final String picks) {
        return new ListingScope(site, null, id -> Optional.ofNullable(orgs.get(id.getValue())), List::of,
                PartnerPicks.parse(picks));
    }

    @Test
    public void aWholeOrgPickListsEveryTripOfAGrantingPartner() {
        final ListingScope scope = listing(receiver, "org:" + GRANTOR);
        Assert.assertTrue(scope.listsInTripListing(trip("t1", GRANTOR)));
        Assert.assertTrue(scope.listsInTripListing(trip("t2", GRANTOR)), "new trips appear by themselves");
        Assert.assertTrue(scope.listsInTripListing(trip("own", RECEIVER)), "own trips always show");
    }

    @Test
    public void aTripPickListsThatTripOnly() {
        final ListingScope scope = listing(receiver, "trip:t1");
        Assert.assertTrue(scope.listsInTripListing(trip("t1", GRANTOR)));
        Assert.assertFalse(scope.listsInTripListing(trip("t2", GRANTOR)), "a sibling trip waits until picked");
    }

    @Test
    public void nothingFromAPartnerShowsUntilPicked() {
        final ListingScope scope = listing(receiver, null);
        Assert.assertFalse(scope.listsInTripListing(trip("t1", GRANTOR)), "a grant alone lists nothing");
        Assert.assertTrue(scope.listsInTripListing(trip("own", RECEIVER)));
    }

    @Test
    public void aPickWithoutAGrantListsNothing() {
        final ListingScope scope = listing(receiver, "org:" + STRANGER + ",trip:s1");
        Assert.assertFalse(scope.listsInTripListing(trip("s1", STRANGER)), "a trip pick needs the grant too");
        Assert.assertFalse(scope.listsInTripListing(trip("s2", STRANGER)), "so does a whole-org pick");
    }

    @Test
    public void aWithdrawnGrantTakesBothKindsOfPickOffAtOnce() {
        final ListingScope scope = listing(receiver, "org:" + GRANTOR + ",trip:t9");
        Assert.assertTrue(scope.listsInTripListing(trip("t1", GRANTOR)));
        orgs.get(GRANTOR).setTripPartnerIds(null);
        Assert.assertFalse(scope.listsInTripListing(trip("t1", GRANTOR)));
        Assert.assertFalse(scope.listsInTripListing(trip("t9", GRANTOR)));
    }

    @Test
    public void aGrantorWithoutASiteOrThePlatformOrgNeverLists() {
        final ListingScope scope = listing(receiver, "org:" + SITELESS + ",org:" + PLATFORM);
        Assert.assertFalse(scope.listsInTripListing(trip("n1", SITELESS)), "no site of its own to link to");
        Assert.assertFalse(scope.listsInTripListing(trip("p1", PLATFORM)));
        Assert.assertFalse(ListingScope.partnerShares(null, RECEIVER));
        Assert.assertFalse(ListingScope.partnerShares(orgs.get(GRANTOR), GRANTOR), "never with itself");
        Assert.assertTrue(ListingScope.partnerShares(orgs.get(GRANTOR), RECEIVER));
    }

    @Test
    public void onlyAnOrganizationsOwnSiteListsPartners() {
        final String picks = "org:" + GRANTOR;
        Assert.assertFalse(listing(SiteContext.shared("localhost"), picks).listsInTripListing(trip("t1", GRANTOR)),
                "a shared site curates with includeOrgs, never with partner picks");
        final SiteContext platform = SiteContext.org(Organization.Id.from(PLATFORM), Organization.PLATFORM_SLUG,
                "unitetrip.com");
        Assert.assertNull(ListingScope.partnerReceiver(platform), "the product's own site receives nothing");
        Assert.assertNull(ListingScope.partnerReceiver(SiteContext.shared("localhost")));
        Assert.assertNull(ListingScope.partnerReceiver(null));
        Assert.assertEquals(ListingScope.partnerReceiver(receiver), RECEIVER);
    }

    /** Partners are a LISTING exception: what the site shows elsewhere, and what it serves, is unchanged. */
    @Test
    public void partnerPicksNeverWidenShowsListsSiteWideOrReaches() {
        final ListingScope scope = listing(receiver, "org:" + GRANTOR);
        Assert.assertFalse(scope.shows(GRANTOR), "menus, albums and the open listing ask shows");
        Assert.assertFalse(scope.listsSiteWide(GRANTOR));
        final ListingScope bound = new ListingScope(receiver, null, id -> Optional.ofNullable(orgs.get(id.getValue())),
                List::of, PartnerPicks.parse("org:" + GRANTOR));
        Assert.assertFalse(bound.reaches(GRANTOR), "no page about a partner's trip is served on this host");
        // A stored pick of either kind on another surface's instance does nothing there either.
        Assert.assertFalse(new ListingScope(receiver, List.of(GRANTOR),
                id -> Optional.ofNullable(orgs.get(id.getValue()))).shows(GRANTOR));
    }

    @Test
    public void theRequestBoundFactoriesKeepPartnersToTheTripListing() {
        final Map<String, String> values = Map.of(PartnerPicks.PROPERTY, "org:" + GRANTOR + ",trip:t1");
        Assert.assertEquals(ListingScope.forTripListing(values).partnerPicks(),
                new PartnerPicks(Set.of(GRANTOR), Set.of("t1")));
        Assert.assertTrue(ListingScope.forInstance(values).partnerPicks().isEmpty(),
                "only the Trip Listings scope reads the picks");
        Assert.assertTrue(ListingScope.forTripListing(null).partnerPicks().isEmpty());
    }
}
