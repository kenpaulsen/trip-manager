package org.paulsens.trip.action;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.mockito.Mockito;
import org.paulsens.trip.content.ProgrammaticContentTemplate;
import org.paulsens.trip.content.ProgrammaticTypes;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.PartnerPicks;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.org;
import static org.paulsens.trip.action.TenancyFixtures.reread;
import static org.paulsens.trip.action.TenancyFixtures.unique;

/**
 * Trip partners end to end on the store ({@code docs/org-admin.md}, "Trip partners"): the receiving org's own Trip
 * Listings section lists what it picked of a granting partner's public trips, and nothing else on that host --
 * the menus, the site-wide listing, a trip page -- lists or serves the partner's trips.
 */
public class TripPartnerSiteTest {

    private final TripCommands trips = new TripCommands();
    private Organization grantor;
    private Organization receiver;
    private SiteContext receiverSite;
    private Trip shared1;
    private Trip shared2;
    private Trip unlisted;
    private Trip own;

    @BeforeMethod
    public void twoPartners() throws IOException {
        grantor = hosted("cfpw");
        receiver = hosted("receiver");
        receiverSite = SiteContext.org(receiver.getId(), receiver.getSlug(), receiver.getSlug() + ".localhost");
        shared1 = publicTrip(grantor, "Men's Retreat", 30, true);
        shared2 = publicTrip(grantor, "Fall Retreat", 60, true);
        unlisted = publicTrip(grantor, "Staff Retreat", 45, false);
        own = publicTrip(receiver, "Women's Retreat", 40, true);
        grant(grantor, receiver);
    }

    private static Organization hosted(final String tag) throws IOException {
        final Organization org = reread(org(tag));
        org.setSlug(tag + unique().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""));
        Assert.assertTrue(DAO.getInstance().saveOrganization(org));
        return reread(org);
    }

    private static void grant(final Organization from, final Organization to) throws IOException {
        final Organization fresh = reread(from);
        fresh.setTripPartnerIds(to == null ? null : List.of(to.getId().getValue()));
        Assert.assertTrue(DAO.getInstance().saveOrganization(fresh));
    }

    private static Trip publicTrip(final Organization owner, final String title, final int inDays,
            final boolean listed) throws IOException {
        final LocalDateTime start = LocalDateTime.now().plusDays(inDays);
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title(title + " " + unique())
                .startDate(start).endDate(start.plusDays(3)).openToPublic(listed).people(new ArrayList<>()).build();
        trip.setOrgId(owner.getId().getValue());
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    private static ContentInstance listing(final String picks) {
        final Map<String, String> values = new HashMap<>();
        values.put("language", TripCommands.ANY_LANGUAGE);
        if (picks != null) {
            values.put(PartnerPicks.PROPERTY, picks);
        }
        return new ContentInstance("tl-" + unique(), null, "", "pilgrimages", 0, values, null, 0, 0, null, null);
    }

    private List<String> listed(final String picks) {
        return onSite(receiverSite, () -> trips.getPublicTripsFor(listing(picks))).stream().map(Trip::getId).toList();
    }

    private String grantorId() {
        return grantor.getId().getValue();
    }

    @Test
    public void theSectionListsWhatItPickedOfAGrantingPartner() {
        Assert.assertEquals(listed(null), List.of(own.getId()), "nothing from a partner until picked");
        Assert.assertEquals(listed("org:" + grantorId()), List.of(shared1.getId(), own.getId(), shared2.getId()),
                "all of the partner's public trips, merged in date order");
        Assert.assertEquals(listed("trip:" + shared2.getId()), List.of(own.getId(), shared2.getId()),
                "a single trip pick lists that trip only");
        Assert.assertFalse(listed("org:" + grantorId() + ",trip:" + unlisted.getId()).contains(unlisted.getId()),
                "a trip not shown on its own homepage is never listed, even picked by id");
    }

    /**
     * A grant never covers a conference. A section that lists conferences lists its OWN site's, and a partner's
     * stays out even when the section picked every trip of that partner or that conference by id.
     */
    @Test
    public void aPartnersConferenceIsNeverListedEvenWhenTheSectionListsConferences() throws IOException {
        final Trip theirs = conference(grantor, "Partner Conference", 20);
        final Trip ours = conference(receiver, "Own Conference", 25);
        final ContentInstance section = listing("org:" + grantorId() + ",trip:" + theirs.getId());
        section.getValues().put(TripCommands.LISTING_CONFERENCES, "true");

        final List<String> shown = onSite(receiverSite, () -> trips.getPublicTripsFor(section)).stream()
                .map(Trip::getId).toList();
        Assert.assertTrue(shown.contains(ours.getId()), "the site's own conference is listed when asked");
        Assert.assertFalse(shown.contains(theirs.getId()), "a partner's conference never is");
        Assert.assertTrue(shown.contains(shared1.getId()), "the partner's other trips are still listed");
        Assert.assertFalse(listed("org:" + grantorId()).contains(ours.getId()), "and none at all unless asked");
    }

    private static Trip conference(final Organization owner, final String title, final int inDays)
            throws IOException {
        final Trip trip = publicTrip(owner, title, inDays, true);
        trip.setKind(TripKind.CONFERENCE);
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    @Test
    public void aWithdrawnGrantEmptiesThePicksAtOnce() throws IOException {
        grant(grantor, null);
        Assert.assertEquals(listed("org:" + grantorId() + ",trip:" + shared1.getId()), List.of(own.getId()));
    }

    @Test
    public void aGrantToAnotherOrganizationListsNothingHere() throws IOException {
        grant(grantor, hosted("other"));
        Assert.assertEquals(listed("org:" + grantorId()), List.of(own.getId()));
    }

    /** A listing exception only: menus, the site-wide listing and every trip page still answer own trips only. */
    @Test
    public void nothingElseOnTheReceivingHostListsOrServesAPartnersTrip() {
        TenancyFixtures.runOnSite(receiverSite, this::assertOnlyOwnTripsAreServed);
    }

    private void assertOnlyOwnTripsAreServed() {
        Assert.assertFalse(ListingScope.reachable(grantorId()), "no page about a partner's trip here");
        Assert.assertNull(trips.getTrip(shared1.getId()).getTitle(), "the blank trip, as for a bad id");
        Assert.assertFalse(trips.getPublicTrips().stream().anyMatch(trip -> grantorId().equals(trip.getOrgId())),
                "the site-wide listing (sidebar, countdown, open listing) keeps its own trips");
        Assert.assertFalse(trips.getMenuTrips(7, null, false).stream()
                .anyMatch(trip -> grantorId().equals(trip.getOrgId())), "the Trips menu too");
    }

    @Test
    public void theReceivingSitesPromptOffersEachGrantorWholeAndTripByTrip() {
        final ProgrammaticContentTemplate type = ProgrammaticTypes.byId("pilgrimages").orElseThrow();
        final List<String> offered = onSite(receiverSite, () -> type.choicesFor(PartnerPicks.PROPERTY)).stream()
                .map(ProgrammaticContentTemplate.Choice::value).toList();
        Assert.assertEquals(offered, List.of(PartnerPicks.orgChoice(grantorId()),
                PartnerPicks.tripChoice(shared1.getId()), PartnerPicks.tripChoice(shared2.getId())));
        Assert.assertTrue(type.showsOn(receiverSite, PartnerPicks.PROPERTY));

        final SiteContext grantorSite = SiteContext.org(grantor.getId(), grantor.getSlug(), "g.localhost");
        Assert.assertFalse(type.showsOn(grantorSite, PartnerPicks.PROPERTY), "nobody grants the grantor");
        Assert.assertTrue(onSite(grantorSite, () -> type.choicesFor(PartnerPicks.PROPERTY)).isEmpty());
        Assert.assertFalse(type.showsOn(SiteContext.shared("localhost"), PartnerPicks.PROPERTY),
                "a shared site curates with includeOrgs");
        Assert.assertTrue(type.showsOn(SiteContext.shared("localhost"), ListingScope.INCLUDE_ORGS_PROPERTY));
        Assert.assertFalse(type.showsOn(receiverSite, ListingScope.INCLUDE_ORGS_PROPERTY),
                "includeOrgs stays shared-site-only");
        Assert.assertFalse(ProgrammaticTypes.byId("photo-albums").orElseThrow().getProperties().stream()
                .anyMatch(ph -> PartnerPicks.PROPERTY.equals(ph.getName())), "albums never list partners");
    }

    /**
     * A menu posts back only what it offers: a pick the prompt no longer offers (grant withdrawn, trip taken off
     * its homepage) is still a choice, so saving the section for any other reason keeps it for a renewed grant.
     */
    @Test
    public void aSectionKeepsPicksTheGrantNoLongerOffers() throws IOException {
        final ProgrammaticContentTemplate type = ProgrammaticTypes.byId("pilgrimages").orElseThrow();
        final String held = PartnerPicks.orgChoice(grantorId()) + "," + PartnerPicks.tripChoice(unlisted.getId());
        grant(grantor, null);
        final List<ProgrammaticContentTemplate.Choice> choices = onSite(receiverSite,
                () -> type.choicesFor(PartnerPicks.PROPERTY, listing(held)));
        Assert.assertEquals(choices.stream().map(ProgrammaticContentTemplate.Choice::value).toList(),
                List.of(PartnerPicks.orgChoice(grantorId()), PartnerPicks.tripChoice(unlisted.getId())));
        Assert.assertTrue(choices.stream().allMatch(choice -> choice.label().equals(
                "A partner pick no longer shared (kept; shows again if shared again)")), "named by neither org");
        Assert.assertEquals(listed(held), List.of(own.getId()), "kept, yet it lists nothing without the grant");

        grant(grantor, receiver);
        final List<String> offered = onSite(receiverSite,
                () -> type.choicesFor(PartnerPicks.PROPERTY, listing(held))).stream()
                .map(ProgrammaticContentTemplate.Choice::value).toList();
        Assert.assertEquals(offered.subList(0, 3), List.of(PartnerPicks.orgChoice(grantorId()),
                PartnerPicks.tripChoice(shared1.getId()), PartnerPicks.tripChoice(shared2.getId())));
        Assert.assertEquals(offered.subList(3, offered.size()), List.of(PartnerPicks.tripChoice(unlisted.getId())),
                "only what is not offered is added, once");
        Assert.assertEquals(onSite(receiverSite, () -> type.choicesFor("language", listing(held))),
                onSite(receiverSite, () -> type.choicesFor("language")), "other menus are untouched");
    }

    /**
     * What the section's author may put in order: the site's own organization, then each partner that shares with
     * it, by id and labeled by name. With nobody sharing there is one organization and nothing to order.
     */
    @Test
    public void theSitesOwnOrganizationAndItsPartnersAreWhatAnAuthorPutsInOrder() throws IOException {
        final ProgrammaticContentTemplate type = ProgrammaticTypes.byId("pilgrimages").orElseThrow();
        final List<ProgrammaticContentTemplate.Choice> offered = onSite(receiverSite,
                () -> type.choicesFor(TripCardCommands.PROP_ORG_ORDER_LIST, listing(null)));
        Assert.assertEquals(offered, List.of(
                new ProgrammaticContentTemplate.Choice(receiver.getId().getValue(), receiver.getName()),
                new ProgrammaticContentTemplate.Choice(grantorId(), grantor.getName())));
        Assert.assertTrue(type.showsOn(receiverSite, TripCardCommands.PROP_ORG_ORDER));
        Assert.assertTrue(type.showsOn(receiverSite, TripCardCommands.PROP_ORG_ORDER_LIST));

        grant(grantor, null);
        Assert.assertFalse(type.showsOn(receiverSite, TripCardCommands.PROP_ORG_ORDER),
                "one organization: nothing to put in order");
        Assert.assertFalse(type.showsOn(receiverSite, TripCardCommands.PROP_ORG_ORDER_LIST));
        Assert.assertFalse(type.showsOn(null, TripCardCommands.PROP_ORG_ORDER_LIST), "no site, no organizations");

        final SiteContext shared = SiteContext.shared("www.visitqueenofpeace.com");
        final List<String> onShared = onSite(shared, () -> type.choicesFor(TripCardCommands.PROP_ORG_ORDER_LIST))
                .stream().map(ProgrammaticContentTemplate.Choice::value).toList();
        Assert.assertTrue(onShared.containsAll(List.of(receiver.getId().getValue(), grantorId())),
                "a shared site orders the organizations its sections choose among");
        Assert.assertTrue(type.showsOn(shared, TripCardCommands.PROP_ORG_ORDER_LIST));
    }

    /** The order reaches the page: the site's own organization ahead of a partner whose trip leaves sooner. */
    @Test
    public void theAuthorsOrderDecidesWhichOrganizationsBlockComesFirst() {
        final TripCardCommands cards = new TripCardCommands(() -> trips,
                () -> Mockito.mock(RegistrationCommands.class), () -> Mockito.mock(TripPageCommands.class),
                () -> Mockito.mock(TripPictureCommands.class), org -> null, () -> receiverSite, LocalDateTime::now,
                HashMap::new, org -> null, org -> "https://" + org.getSlug() + ".example/");
        final ContentInstance bySoonest = listing("org:" + grantorId());
        bySoonest.getValues().put(TripCardCommands.PROP_LAYOUT, TripCardCommands.LAYOUT_ORGANIZATIONS);
        Assert.assertEquals(namesOf(cards, bySoonest), List.of(grantor.getName(), receiver.getName()),
                "the partner's trip leaves first, so by default its block leads");

        final ContentInstance chosen = listing("org:" + grantorId());
        chosen.getValues().put(TripCardCommands.PROP_LAYOUT, TripCardCommands.LAYOUT_ORGANIZATIONS);
        chosen.getValues().put(TripCardCommands.PROP_ORG_ORDER, TripCardCommands.ORDER_CHOSEN);
        chosen.getValues().put(TripCardCommands.PROP_ORG_ORDER_LIST,
                receiver.getId().getValue() + "," + grantorId());
        Assert.assertEquals(namesOf(cards, chosen), List.of(receiver.getName(), grantor.getName()));
    }

    private List<String> namesOf(final TripCardCommands cards, final ContentInstance section) {
        return onSite(receiverSite, () -> cards.organizations(section, null)).stream()
                .map(TripCardCommands.OrgGroup::getName).toList();
    }

    @Test
    public void aPartnersCardSaysWhoseItIsAndLinksThere() {
        final TripCardCommands cards = new TripCardCommands(() -> trips,
                () -> Mockito.mock(RegistrationCommands.class), () -> Mockito.mock(TripPageCommands.class),
                () -> Mockito.mock(TripPictureCommands.class), org -> null, () -> receiverSite, LocalDateTime::now,
                HashMap::new);
        final List<TripCardCommands.Card> drawn = onSite(receiverSite,
                () -> cards.cards(listing("trip:" + shared1.getId()), null));
        final TripCardCommands.Card partnerCard = drawn.stream()
                .filter(card -> card.getTrip().getId().equals(shared1.getId())).findFirst().orElseThrow();
        Assert.assertTrue(partnerCard.isPartner());
        Assert.assertEquals(partnerCard.getOrgName(), grantor.getName());
        Assert.assertEquals(partnerCard.getUrl(), SiteCommands.orgSiteUrl(grantor.getSlug(), (HttpServletRequest) null)
                + "trip/tripDetails.jsf?trip=" + shared1.getId(), "the trip's page on its own organization's site");
        final TripCardCommands.Card ownCard = drawn.stream()
                .filter(card -> card.getTrip().getId().equals(own.getId())).findFirst().orElseThrow();
        Assert.assertFalse(ownCard.isPartner());
        Assert.assertNull(ownCard.getOrgName(), "the site's own trips name nobody, as before");
    }
}
