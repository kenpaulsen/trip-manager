package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/** The trip navigation lists a page exactly when that page's own rule admits the person. */
public class TripNavCommandsTest {

    private static final String TRIP_ID = "11111111-2222-3333-4444-555555555555";

    private Person me;
    private Trip trip;
    private FakeReach reach;
    private TripNavCommands nav;

    @BeforeMethod
    public void setUp() {
        me = new Person();
        trip = Trip.builder().id(TRIP_ID).people(List.of(me.getId())).build();
        trip.setOrgId("org-1");
        reach = new FakeReach();
        reach.me = me.getId();
        nav = new TripNavCommands(() -> reach, () -> null);
    }

    @Test
    public void aSignedOutVisitorGetsNothingAndNoRuleIsAsked() {
        reach.me = null;
        reach.failOnAnyRule = true;
        Assert.assertTrue(nav.of(trip, null).isEmpty());
    }

    @Test
    public void noTripIsEmpty() {
        Assert.assertTrue(nav.of(null, null).isEmpty());
        Assert.assertFalse(nav.of(null, null).isShown());
    }

    @Test
    public void aTravelerGetsTheTripPagesAndNoManageGroup() {
        reach.member = true;
        reach.chats = true;
        reach.onLedger = true;
        final TripNavCommands.Nav result = nav.of(trip, null);
        Assert.assertEquals(ids(result),
                List.of("overview", "details", "itinerary", "people", "todos", "chat", "photos", "balance"));
        Assert.assertEquals(result.getGroups().size(), 1);
        Assert.assertEquals(result.getGroups().get(0).getId(), TripNavCommands.GROUP_TRIP);
    }

    @Test
    public void theItineraryFollowsThePersonBeingShown() {
        reach.member = true;
        final Person child = new Person();
        reach.subject = child.getId();
        reach.managed.add(child.getId());
        Assert.assertNull(nav.of(trip, child.getId().getValue()).find("itinerary"), "the child is not on the trip");

        Assert.assertNull(nav.of(trip, child.getId().getValue()).find("todos"),
                "the To-dos page resolves the trip for the person it shows, and the child has no part in it");

        trip = Trip.builder().id(TRIP_ID).people(List.of(child.getId())).build();
        reach.otherMembers.add(child.getId());
        final TripNavCommands.Entry itinerary = nav.of(trip, child.getId().getValue()).find("itinerary");
        Assert.assertEquals(itinerary.getUrl(),
                "/trip/itinerary.jsf?trip=" + TRIP_ID + "&id=" + child.getId().getValue());
        Assert.assertTrue(nav.of(trip, child.getId().getValue()).find("todos").getUrl().endsWith(
                "&id=" + child.getId().getValue()), "To-dos keep the person too");
        Assert.assertFalse(nav.of(trip, child.getId().getValue()).find("details").getUrl().contains("&id="));
        Assert.assertNull(nav.of(trip, child.getId().getValue()).find("people"),
                "the parent has no seat: the People page admits the roster, not whoever manages someone on it");
    }

    @Test
    public void anInvitedChatGuestGetsChatAndPhotosOnly() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.chats = true;
        reach.readsChat = true;
        Assert.assertEquals(ids(nav.of(trip, null)), List.of("chat", "photos"));
    }

    @Test
    public void chatIsHiddenWhenTheTripTurnedItOff() {
        reach.member = true;
        reach.chats = true;
        trip.setChatEnabled(false);
        Assert.assertNull(nav.of(trip, null).find("chat"));
    }

    @Test
    public void theChatEntryCarriesItsMarker() {
        reach.member = true;
        reach.chats = true;
        reach.chatMarker = TripNavCommands.MARKER_UNREAD;
        Assert.assertEquals(nav.of(trip, null).find("chat").getMarker(), TripNavCommands.MARKER_UNREAD);
        Assert.assertNull(nav.of(trip, null).find("details").getMarker());
    }

    @Test
    public void anOrgAdminWithNoTripRoleGetsTheEditorForItsRolesAndNoTripPage() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        trip.setOrgId("org-1");
        reach.managedOrgs.add("org-1");
        Assert.assertEquals(ids(nav.of(trip, null)), List.of("edit"),
                "the Trip roles panel is theirs; Details and People take a role on the trip");
        reach.managedOrgs.clear();
        reach.managedOrgs.add("org-2");
        Assert.assertTrue(nav.of(trip, null).isEmpty(), "another organization's admin gets nothing");
    }

    @Test
    public void aRegistrationAdminGetsRegistrationsAndTheEditorThatHoldsItsRows() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.held.add(PrivilegeCommands.REGISTRATION_ADMIN);
        Assert.assertEquals(ids(nav.of(trip, null)), List.of("edit", "registrations"),
                "registration options, pricing and documents are rows of the editor");
    }

    @Test
    public void aFinanceViewerGetsTheTripBalanceAndReports() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.seesMoney = true;
        Assert.assertEquals(ids(nav.of(trip, null)), List.of("ledger", "reports"));
    }

    @Test
    public void whoeverManagesTheMessagesGetsCommunicationsAndReports() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.managesMessages = true;
        Assert.assertEquals(ids(nav.of(trip, null)), List.of("communications", "reports"));
    }

    @Test
    public void checkInIsAConferencesEntryOnly() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.viewsCheckin = true;
        Assert.assertTrue(nav.of(trip, null).isEmpty(), "a pilgrimage has no Check-in entry");

        trip.setKind(TripKind.CONFERENCE);
        Assert.assertEquals(ids(nav.of(trip, null)), List.of("checkin"));
    }

    @Test
    public void aTripManagerGetsEditAndReports() {
        reach.member = true;
        reach.held.add(PrivilegeCommands.TRIP_MGR);
        reach.assignsRooms = true;
        final TripNavCommands.Nav result = nav.of(trip, null);
        Assert.assertEquals(result.getGroups().get(1).getId(), TripNavCommands.GROUP_MANAGE);
        Assert.assertEquals(result.getGroups().get(1).getEntries().stream().map(TripNavCommands.Entry::getId).toList(),
                List.of("edit", "lodging", "reports"));
    }

    @Test
    public void aSiteAdminGetsEveryPageButAnotherPersonsBalance() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.siteAdmin = true;
        reach.subject = null;
        final List<String> found = ids(nav.of(trip, null));
        Assert.assertTrue(found.containsAll(List.of("overview", "details", "people", "todos", "chat", "photos",
                "edit", "registrations", "reports")), found.toString());
        Assert.assertFalse(found.contains("balance"), "not on the trip's ledger");
        Assert.assertFalse(found.contains("itinerary"), "nobody on the trip is being shown");
    }

    @Test
    public void aPhonesBarHoldsTheFavoredFourAndMoreHoldsTheRest() {
        reach.member = true;
        reach.chats = true;
        reach.onLedger = true;
        reach.seesMoney = true;
        final TripNavCommands.Nav result = nav.of(trip, null);
        Assert.assertEquals(result.getBar().stream().map(TripNavCommands.Entry::getId).toList(),
                List.of("overview", "itinerary", "chat", "people"));
        Assert.assertEquals(result.getMore().stream().flatMap(group -> group.getEntries().stream())
                .map(TripNavCommands.Entry::getId).toList(),
                List.of("details", "todos", "photos", "balance", "ledger", "reports"));
        Assert.assertTrue(result.moreHolds("ledger"));
        Assert.assertFalse(result.moreHolds("chat"));
    }

    @Test
    public void staffWithFewFavoredPagesGetTheirOwnFirstFourOnThePhonesBar() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.seesMoney = true;
        final TripNavCommands.Nav result = nav.of(trip, null);
        Assert.assertEquals(result.getBar().stream().map(TripNavCommands.Entry::getId).toList(),
                List.of("ledger", "reports"));
        Assert.assertTrue(result.getMore().isEmpty());
    }

    @Test
    public void theListIsBuiltOncePerRequest() {
        final Map<String, Object> requestMap = new HashMap<>();
        nav = new TripNavCommands(() -> reach, () -> requestMap);
        reach.member = true;
        final TripNavCommands.Nav first = nav.of(trip, null);
        reach.member = false;
        Assert.assertSame(nav.of(trip, ""), first, "a blank id is the same request's answer");
        Assert.assertNotSame(nav.of(trip, "someone-else"), first, "another person is another answer");
    }

    @Test
    public void theOverviewUrlNamesTheTrip() {
        Assert.assertEquals(nav.overviewUrl(TRIP_ID), "/trip/overview.jsf?trip=" + TRIP_ID);
    }

    @Test
    public void aTripLandsOnItsOverviewForAMember() {
        Assert.assertEquals(nav.landingUrl(null), "/");
        reach.member = true;
        Assert.assertEquals(nav.landingUrl(trip), "/trip/overview.jsf?trip=" + TRIP_ID);
    }

    @Test
    public void aTripLandsOnDetailsForItsOrganizationsAdminWithNoSeat() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        trip.setOrgId("org-1");
        reach.managedOrgs.add("org-1");
        Assert.assertEquals(nav.landingUrl(trip), "/trip/tripDetails.jsf?trip=" + TRIP_ID,
                "neither member page admits an admin as such, and Details refuses nobody");
    }

    /** People refuses a trip manager who holds nothing else: the save worked, so the landing must open. */
    @Test
    public void aTripLandsOnItsPublicDetailsForAManagerNoMemberPageAdmits() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.held.add(PrivilegeCommands.TRIP_MGR);
        Assert.assertNull(nav.of(trip, null).find("people"), "test setup: People is not theirs");
        Assert.assertEquals(nav.landingUrl(trip), "/trip/tripDetails.jsf?trip=" + TRIP_ID);
    }

    /** The editor's leave dialog posts an entry's id: only an entry of this person's own navigation answers. */
    @Test
    public void anEntrysIdLeadsWhereTheEntryDoesAndAnythingElseToTheLanding() {
        reach.member = true;
        Assert.assertEquals(nav.urlOf(trip, "details"), "/trip/tripDetails.jsf?trip=" + TRIP_ID);
        Assert.assertNull(nav.of(trip, null).find("registrations"), "test setup: not a registration admin");
        Assert.assertEquals(nav.urlOf(trip, "registrations"), nav.landingUrl(trip), "an entry that is not theirs");
        Assert.assertEquals(nav.urlOf(trip, "https://elsewhere.example/"), nav.landingUrl(trip),
                "a posted address is never a destination");
        Assert.assertEquals(nav.urlOf(trip, null), nav.landingUrl(trip));
        Assert.assertEquals(nav.urlOf(null, "details"), "/");
    }

    // ------------------------------------------------------------------ an entry only where its page admits

    /** A parent who manages a traveler and has no seat: the member pages admit them, the People page does not. */
    @Test
    public void aManagerOfATravelerWithNoSeatIsNotOfferedPeople() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.member = true;
        final List<String> found = ids(nav.of(trip, null));
        Assert.assertEquals(found, List.of("overview", "details", "todos"), found.toString());
    }

    /** {@code tripView} opens the roster pages and not To-dos, which counts no role but a site admin's. */
    @Test
    public void aTripViewerWithNoSeatIsNotOfferedToDos() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.held.add(PrivilegeCommands.TRIP_VIEW);
        final List<String> found = ids(nav.of(trip, null));
        Assert.assertEquals(found, List.of("overview", "details", "people", "chat", "photos", "reports"),
                found.toString());
    }

    /** Rows on the trip's books outlive a seat; the Balance page still refuses whoever cannot see the trip. */
    @Test
    public void aTravelerWhoWithdrewIsNotOfferedTheirBalance() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.onLedger = true;
        Assert.assertTrue(nav.of(trip, null).isEmpty(), "paid a deposit, left the roster");
    }

    @Test
    public void theBalanceIsAskedOfThePersonThePageShows() {
        reach.member = true;
        reach.onLedger = true;
        final Person child = new Person();
        reach.subject = child.getId();
        reach.managed.add(child.getId());
        Assert.assertNull(nav.of(trip, child.getId().getValue()).find("balance"),
                "the parent is on the trip's books; the child being shown is not");

        reach.othersOnLedger.add(child.getId());
        final TripNavCommands.Entry balance = nav.of(trip, child.getId().getValue()).find("balance");
        Assert.assertEquals(balance.getUrl(),
                "/trip/transactions.jsf?trip=" + TRIP_ID + "&id=" + child.getId().getValue());
        Assert.assertEquals(balance.getLabelKey(), "common.balance", "the child's, so not My balance");
    }

    /**
     * A page's {@code ?id=} may name anybody (a fellow traveler's shared itinerary does). To-dos and Balance refuse
     * a viewer who does not act for that person, so their entries stay the viewer's own and carry no id.
     */
    @Test
    public void aFellowTravelersPageLeavesToDosAndBalanceTheViewersOwn() {
        reach.member = true;
        reach.onLedger = true;
        final Person fellow = new Person();
        trip = Trip.builder().id(TRIP_ID).people(List.of(me.getId(), fellow.getId())).build();
        reach.otherMembers.add(fellow.getId());
        reach.othersOnLedger.add(fellow.getId());
        final String fellowId = fellow.getId().getValue();
        reach.subjectByParam.put(fellowId, fellow.getId());
        final TripNavCommands.Nav result = nav.of(trip, fellowId);
        Assert.assertEquals(result.find("todos").getUrl(), "/trip/todo.jsf?trip=" + TRIP_ID);
        Assert.assertEquals(result.find("balance").getUrl(), "/trip/transactions.jsf?trip=" + TRIP_ID);
        Assert.assertEquals(result.find("balance").getLabelKey(), "trip.nav.myBalance");
        Assert.assertTrue(result.find("itinerary").getUrl().endsWith("&id=" + fellowId),
                "the Itinerary entry still names the fellow traveler: that page shows them their shared view");

        reach.opensLedger = true;
        Assert.assertTrue(nav.of(trip, fellowId).find("balance").getUrl().endsWith("&id=" + fellowId),
                "this trip's Finance Viewer does open the fellow traveler's balance");
        Assert.assertEquals(nav.of(trip, fellowId).find("todos").getUrl(), "/trip/todo.jsf?trip=" + TRIP_ID,
                "and still not their to-dos");
    }

    /** The trip's Finance Viewer opens a traveler's page with no seat of their own. */
    @Test
    public void whoeverOpensTravelersLedgersGetsTheBalanceOfTheTravelerShown() {
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        reach.opensLedger = true;
        final Person traveler = new Person();
        reach.subject = traveler.getId();
        reach.othersOnLedger.add(traveler.getId());
        Assert.assertNotNull(nav.of(trip, traveler.getId().getValue()).find("balance"));
        reach.subject = null;
        Assert.assertNull(nav.of(trip, null).find("balance"), "not on the books themselves");
    }

    // ------------------------------------------------------------------ the Trips menu

    /** A trip nobody chose to show yet, with nobody on its roster, in an organization the person belongs to. */
    private Trip unlisted() {
        final Trip result = Trip.builder().id(TRIP_ID).people(List.of()).build();
        result.setOrgId("org-1");
        reach.memberOrgs.add("org-1");
        return result;
    }

    @Test
    public void aPublicTripIsListedForEverybodyAndAVisitorIsAskedNoRule() {
        trip = unlisted();
        trip.setOpenToPublic(true);
        reach.me = null;
        reach.failOnAnyRule = true;
        Assert.assertTrue(nav.showsInMenu(trip));
        Assert.assertEquals(nav.menuUrl(trip), "public:" + TRIP_ID);
    }

    @Test
    public void anUnlistedTripIsNotListedForAVisitorOrForSomebodyWithNoPartInIt() {
        trip = unlisted();
        Assert.assertFalse(nav.showsInMenu(trip), "signed in, a member of its organization, nothing on this trip");
        Assert.assertFalse(nav.showsInMenu(null));
        Assert.assertEquals(nav.menuUrl(null), "/");
        reach.me = null;
        reach.failOnAnyRule = true;
        Assert.assertFalse(nav.showsInMenu(trip), "a visitor, answered before any rule is asked");
    }

    /** Why the rule exists: somebody running a trip that is not public yet, and not on its roster. */
    @Test
    public void anUnlistedTripIsListedForAHolderOfAnyTripRole() {
        for (final String role : PrivilegeCommands.TRIP_SCOPED_BASES) {
            trip = unlisted();
            reach.held.clear();
            reach.held.add(role);
            Assert.assertTrue(nav.showsInMenu(trip), role);
        }
    }

    /** A role held by somebody who is not a member of the trip's organization lists nothing. */
    @Test
    public void aRoleCountsOnlyForAMemberOfTheTripsOrganization() {
        trip = unlisted();
        trip.setOrgId("org-3");
        reach.held.add(PrivilegeCommands.TRIP_MGR);
        reach.held.add(PrivilegeCommands.TRIP_VIEW);
        Assert.assertFalse(nav.showsInMenu(trip), "a member of another organization only");
        Assert.assertEquals(nav.menuUrl(trip), "public:" + TRIP_ID, "and the entry is the public address");
        Assert.assertEquals(reach.roleReads, 0, "membership is asked before the trip's roles are read");

        reach.memberOrgs.add("org-3");
        Assert.assertTrue(nav.showsInMenu(trip), "the same role, held by a member");
        Assert.assertEquals(nav.menuUrl(trip), "/trip/overview.jsf?trip=" + TRIP_ID);
    }

    /** The surrounding rules count nothing on a trip with no organization; neither does this one. */
    @Test
    public void aTripWithNoOrganizationCountsNoRole() {
        trip = unlisted();
        trip.setOrgId(null);
        reach.held.add(PrivilegeCommands.TRIP_MGR);
        Assert.assertFalse(nav.showsInMenu(trip));
        trip.setOrgId(" ");
        Assert.assertFalse(nav.showsInMenu(trip));
        Assert.assertEquals(reach.roleReads, 0);
        reach.member = true;
        Assert.assertTrue(nav.showsInMenu(trip), "its roster still sees it");
    }

    @Test
    public void membershipIsAskedOncePerOrganizationForTheRequest() {
        final Map<String, Object> requestMap = new HashMap<>();
        nav = new TripNavCommands(() -> reach, () -> requestMap);
        for (final Trip each : threeUnlistedTrips()) {
            Assert.assertFalse(nav.showsInMenu(each));
        }
        Assert.assertEquals(reach.memberReads, 1, "three trips of one organization");
    }

    @Test
    public void anUnlistedTripIsNotListedForAnOrganizationsAdminUntilTheyHoldARoleOnIt() {
        trip = unlisted();
        reach.managedOrgs.add("org-2");
        Assert.assertFalse(nav.showsInMenu(trip), "an admin of another organization has no part in this trip");
        reach.managedOrgs.add("org-1");
        Assert.assertFalse(nav.showsInMenu(trip), "nor has its own organization's admin, by being one");
        Assert.assertEquals(nav.menuUrl(trip), "public:" + TRIP_ID);
        reach.memberOrgs.add("org-1");
        reach.held.add(PrivilegeCommands.TRIP_VIEW);
        Assert.assertTrue(nav.showsInMenu(trip), "a role on the trip is a part in it");
        Assert.assertEquals(nav.menuUrl(trip), "/trip/overview.jsf?trip=" + TRIP_ID);
    }

    @Test
    public void theRosterAndASiteAdminAreSettledWithoutReadingTheTripsRoles() {
        trip = unlisted();
        reach.member = true;
        Assert.assertTrue(nav.showsInMenu(trip));
        Assert.assertEquals(nav.menuUrl(trip), "/trip/overview.jsf?trip=" + TRIP_ID);
        reach.member = false;
        reach.siteAdmin = true;
        Assert.assertTrue(nav.showsInMenu(trip));
        Assert.assertEquals(nav.menuUrl(trip), "/trip/overview.jsf?trip=" + TRIP_ID);
        Assert.assertEquals(reach.roleReads, 0, "the menu is on every page: no read the roster already settles");
    }

    @Test
    public void aViewerOpensTheOverviewAndARoleThatOpensNeitherMemberPageOpensDetails() {
        trip = unlisted();
        reach.held.add(PrivilegeCommands.TRIP_VIEW);
        Assert.assertEquals(nav.menuUrl(trip), "/trip/overview.jsf?trip=" + TRIP_ID);
        reach.held.clear();
        reach.held.add(PrivilegeCommands.CHECKIN_STAFF);
        Assert.assertEquals(nav.menuUrl(trip), "/trip/tripDetails.jsf?trip=" + TRIP_ID, "Details refuses nobody");
    }

    /** The menu does not build the navigation, so this is what keeps its link from drifting off the landing's. */
    @Test
    public void theMenuEntryLeadsWhereTheLandingDoes() {
        for (final String role : PrivilegeCommands.TRIP_SCOPED_BASES) {
            trip = unlisted();
            reach.held.clear();
            reach.held.add(role);
            Assert.assertEquals(nav.menuUrl(trip), nav.landingUrl(trip), role);
        }
        reach.held.clear();
        reach.member = true;
        Assert.assertEquals(nav.menuUrl(trip), nav.landingUrl(trip), "whoever the member pages admit");
        reach.member = false;
        reach.siteAdmin = true;
        Assert.assertEquals(nav.menuUrl(trip), nav.landingUrl(trip), "a site admin");
    }

    @Test
    public void onAPublicTripSomebodyWithNoPartGetsThePublicAddressAndStaffGetTheirOwnPage() {
        trip = unlisted();
        trip.setOpenToPublic(true);
        Assert.assertEquals(nav.menuUrl(trip), "public:" + TRIP_ID);
        reach.held.add(PrivilegeCommands.TRIP_MGR);
        Assert.assertEquals(nav.menuUrl(trip), "/trip/tripDetails.jsf?trip=" + TRIP_ID);
    }

    @Test
    public void aTripsRolesAreReadOnceForTheRequest() {
        final Map<String, Object> requestMap = new HashMap<>();
        nav = new TripNavCommands(() -> reach, () -> requestMap);
        trip = unlisted();
        reach.held.add(PrivilegeCommands.TRIP_MGR);
        Assert.assertTrue(nav.showsInMenu(trip));
        Assert.assertEquals(nav.menuUrl(trip), "/trip/tripDetails.jsf?trip=" + TRIP_ID);
        Assert.assertTrue(nav.showsInMenu(trip), "the trips list page asks about the same trip again");
        Assert.assertEquals(reach.roleReads, 1);
    }

    /**
     * With the shared cache off, or a read that fails, one trip's roles cost a scan of the whole privilege table
     * (or a failure) and the next trip's would too. The menu asks once, then lists by roster and organization for
     * the rest of the request.
     */
    @Test
    public void rolesThatCannotBeReadCheaplyAreAskedForOnceInARequest() {
        final Map<String, Object> requestMap = new HashMap<>();
        nav = new TripNavCommands(() -> reach, () -> requestMap);
        reach.rolesUnreadable = true;
        reach.held.add(PrivilegeCommands.TRIP_MGR);
        final List<Trip> trips = threeUnlistedTrips();
        for (final Trip each : trips) {
            Assert.assertFalse(nav.showsInMenu(each), "a role the menu could not read lists nothing");
            Assert.assertEquals(nav.menuUrl(each), "public:" + each.getId());
        }
        Assert.assertEquals(reach.roleReads, 1, "one expensive read for the page, not one per trip");

        final Trip elsewhere = Trip.builder().id("trip-of-a-second-org").people(List.of()).build();
        elsewhere.setOrgId("org-2");
        reach.memberOrgs.add("org-2");
        Assert.assertFalse(nav.showsInMenu(elsewhere), "nor does a role on a second organization's trip");
        Assert.assertEquals(reach.memberReads, 1, "no membership is read for roles that will not be asked for");
        Assert.assertEquals(reach.roleReads, 1);

        trips.get(0).setOpenToPublic(true);
        Assert.assertTrue(nav.showsInMenu(trips.get(0)), "a public trip is listed whatever the roles' store does");
        reach.managedOrgs.add("org-1");
        final Map<String, Object> nextRequest = new HashMap<>();
        nav = new TripNavCommands(() -> reach, () -> nextRequest);
        Assert.assertFalse(nav.showsInMenu(trips.get(1)), "the organization's admin is no more listed than anyone");
        Assert.assertEquals(reach.roleReads, 2, "the next request asks again, once");
    }

    private List<Trip> threeUnlistedTrips() {
        reach.memberOrgs.add("org-1");
        final List<Trip> trips = new ArrayList<>();
        for (final String id : List.of("trip-a", "trip-b", "trip-c")) {
            final Trip each = Trip.builder().id(id).people(List.of()).build();
            each.setOrgId("org-1");
            trips.add(each);
        }
        return trips;
    }

    private static List<String> ids(final TripNavCommands.Nav result) {
        return result.getGroups().stream().flatMap(group -> group.getEntries().stream())
                .map(TripNavCommands.Entry::getId).toList();
    }

    /** Every rule answers no until a test says otherwise. */
    private static final class FakeReach implements TripNavReach {
        private Person.Id me;
        private Person.Id subject;
        private boolean siteAdmin;
        private boolean member;
        private boolean chats;
        private boolean readsChat;
        private boolean onLedger;
        private boolean opensLedger;
        private boolean assignsRooms;
        private boolean seesMoney;
        private boolean managesMessages;
        private boolean viewsCheckin;
        private boolean failOnAnyRule;
        /** The roles' store is off or failing: {@link #rolesOn} answers that it could not read them cheaply. */
        private boolean rolesUnreadable;
        private int roleReads;
        private int memberReads;
        private String chatMarker;
        /** Others the member pages admit, and others on the trip's books: {@code member} and {@code onLedger}
         *  answer for the signed-in person alone. */
        private final Set<Person.Id> otherMembers = new HashSet<>();
        private final Set<Person.Id> othersOnLedger = new HashSet<>();
        /** The person an explicit {@code ?id=} names, for a test that needs it to differ from a link with none. */
        private final Map<String, Person.Id> subjectByParam = new HashMap<>();
        /** Others the signed-in person manages. */
        private final Set<Person.Id> managed = new HashSet<>();
        private final Set<String> held = new HashSet<>();
        private final Set<String> managedOrgs = new HashSet<>();
        /** The organizations the signed-in person is a member of. */
        private final Set<String> memberOrgs = new HashSet<>();

        private boolean asked(final boolean answer) {
            Assert.assertFalse(failOnAnyRule, "a rule was asked for a signed-out visitor");
            return answer;
        }

        @Override
        public Person.Id me() {
            return me;
        }

        @Override
        public boolean siteAdmin() {
            return asked(siteAdmin);
        }

        @Override
        public boolean holds(final String privilege, final String tripId) {
            return asked(held.contains(privilege));
        }

        @Override
        public Optional<Set<String>> rolesOn(final String tripId) {
            asked(true);
            roleReads++;
            return rolesUnreadable ? Optional.empty() : Optional.of(held.stream()
                    .filter(PrivilegeCommands.TRIP_SCOPED_BASES::contains).collect(Collectors.toUnmodifiableSet()));
        }

        @Override
        public boolean memberOf(final String orgId) {
            memberReads++;
            return asked(memberOrgs.contains(orgId));
        }

        /** Not a rule: a visitor is sent there too. */
        @Override
        public String publicUrl(final Trip trip) {
            return "public:" + trip.getId();
        }

        @Override
        public boolean seesMemberPages(final Trip trip, final Person.Id person) {
            return asked(person != null && (person.equals(me) ? member : otherMembers.contains(person)));
        }

        @Override
        public boolean managesOrg(final String orgId) {
            return asked(managedOrgs.contains(orgId));
        }

        @Override
        public Person.Id subject(final String idParam) {
            asked(true);
            if (subjectByParam.containsKey(idParam)) {
                return subjectByParam.get(idParam);
            }
            return subject == null && idParam.isEmpty() ? me : subject;
        }

        @Override
        public boolean actsFor(final Person.Id person) {
            return asked(siteAdmin || person != null && (person.equals(me) || managed.contains(person)));
        }

        @Override
        public boolean chats(final String tripId) {
            return asked(chats);
        }

        @Override
        public String chatMarker(final String tripId) {
            asked(true);
            return chatMarker;
        }

        @Override
        public boolean readsChat(final String tripId) {
            return asked(readsChat);
        }

        @Override
        public boolean onLedger(final Trip trip, final Person.Id person) {
            return asked(person != null && (person.equals(me) ? onLedger : othersOnLedger.contains(person)));
        }

        @Override
        public boolean opensLedger(final String tripId) {
            return asked(opensLedger);
        }

        @Override
        public boolean assignsRooms(final String tripId) {
            return asked(assignsRooms);
        }

        @Override
        public boolean seesMoney(final String tripId) {
            return asked(seesMoney);
        }

        @Override
        public boolean managesMessages(final String tripId) {
            return asked(managesMessages);
        }

        @Override
        public boolean viewsCheckin(final String tripId) {
            return asked(viewsCheckin);
        }
    }
}
