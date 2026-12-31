package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.NoopCacheClient;
import org.paulsens.trip.cache.PartitionScanCache;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * Who the Trips menu names an unlisted trip to, over the real stores: real privilege rows, real membership rows,
 * a real organization and its admin. {@link TripNavCommandsTest} covers the rule's shape over a fake; this covers
 * that a role is read from the trip's own rows, that it counts only for a member of the trip's organization, that
 * nothing held anywhere else counts, and what the menu costs when the roles' store is off or failing.
 *
 * <p>Why the rule exists: somebody running a trip that is not public yet, and not on its roster, could not find
 * it in the menu.
 */
public class TripMenuListingTest {

    private Organization org;
    private Organization otherOrg;
    private Person orgAdmin;
    private Person otherOrgsAdmin;
    private Person traveler;
    private Trip trip;
    private Trip otherOrgsTrip;

    @BeforeClass
    public void anUnlistedTripInItsOwnOrganization() throws IOException {
        orgAdmin = TenancyFixtures.savedPerson("MenuOrgAdmin");
        otherOrgsAdmin = TenancyFixtures.savedPerson("MenuOtherAdmin");
        traveler = TenancyFixtures.savedPerson("MenuTraveler");
        org = TenancyFixtures.orgWithAdmin(orgAdmin);
        otherOrg = TenancyFixtures.orgWithAdmin(otherOrgsAdmin);
        trip = savedUnlistedTrip(org, traveler.getId());
        otherOrgsTrip = savedUnlistedTrip(otherOrg);
    }

    private static Trip savedUnlistedTrip(final Organization owner, final Person.Id... roster) throws IOException {
        final Trip result = Trip.builder()
                .id(UUID.randomUUID().toString())
                .title("Menu listing " + TenancyFixtures.unique())
                .openToPublic(false)
                .startDate(LocalDateTime.now().plusDays(30))
                .endDate(LocalDateTime.now().plusDays(33))
                .people(new ArrayList<>(List.of(roster)))
                .build();
        result.setOrgId(owner.getId().getValue());
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(result)), "test setup: save the trip");
        return result;
    }

    /** The menu as this caller's request would ask it; no request map, so nothing is memoized between asks. */
    private static TripNavCommands menuOf(final Caller caller) {
        return new TripNavCommands(() -> TripNavReach.forCaller(() -> caller), () -> null);
    }

    /** One request's menu for this caller, over role rows of the test's own. */
    private static TripNavCommands requestMenuOf(final Caller caller, final TripNavReach.RoleRows rows) {
        final HashMap<String, Object> requestMap = new HashMap<>();
        return new TripNavCommands(() -> TripNavReach.forCaller(() -> caller, rows), () -> requestMap);
    }

    private static Caller visitor() {
        return new Caller(null, false, new AuditActor(null, null), new PrivilegeCommands());
    }

    /** A new person holding this role on the trip, and a member of the trip's organization, as a grant requires. */
    private static Person.Id memberHolding(final String role, final Trip on) {
        final Person.Id holder = TestCallers.grant(role, on.getId());
        TenancyFixtures.members(on.getOrgId(), List.of(holder));
        return holder;
    }

    @Test
    public void aMemberHoldingAnyTripRoleSeesTheUnlistedTrip() {
        for (final String role : PrivilegeCommands.TRIP_SCOPED_BASES) {
            final TripNavCommands menu = menuOf(TestCallers.person(memberHolding(role, trip)));
            Assert.assertTrue(menu.showsInMenu(trip), role);
            Assert.assertFalse(menu.showsInMenu(otherOrgsTrip), role + " on one trip is no part in another");
        }
    }

    /** A role held by somebody who is not a member of the trip's organization lists nothing. */
    @Test
    public void aRoleCountsOnlyForAMemberOfTheTripsOrganization() {
        final Person.Id holder = TestCallers.grant(PrivilegeCommands.TRIP_MGR, trip.getId());
        final TripNavReach reach = TripNavReach.forCaller(() -> TestCallers.person(holder));
        Assert.assertEquals(reach.rolesOn(trip.getId()),
                Optional.of(Set.of(PrivilegeCommands.TRIP_MGR, PrivilegeCommands.TRIP_VIEW)),
                "test setup: the role is held, and carries the viewer's");
        Assert.assertFalse(reach.memberOf(trip.getOrgId()), "test setup: by a non-member");
        Assert.assertFalse(menuOf(TestCallers.person(holder)).showsInMenu(trip),
                "a role held from outside the trip's organization lists nothing");

        TenancyFixtures.members(trip.getOrgId(), List.of(holder));
        Assert.assertTrue(menuOf(TestCallers.person(holder)).showsInMenu(trip), "the same role, held by a member");
    }

    @Test
    public void membershipIsAnsweredForTheCallerAndTheOrganizationNamed() {
        final TripNavReach reach = TripNavReach.forCaller(() -> TenancyFixtures.callerFor(orgAdmin));
        Assert.assertTrue(reach.memberOf(org.getId().getValue()), "an organization's admin is a member of it");
        Assert.assertFalse(reach.memberOf(otherOrg.getId().getValue()));
        Assert.assertFalse(reach.memberOf(null));
        Assert.assertFalse(reach.memberOf(" "));
        Assert.assertFalse(TripNavReach.forCaller(TripMenuListingTest::visitor).memberOf(org.getId().getValue()));
    }

    @Test
    public void theRolesAreReadFromTheTripsOwnRowsAndNameOnlyTripRoles() {
        final Person.Id holder = memberHolding(PrivilegeCommands.TRIP_MGR, trip);
        final PrivilegeCommands privileges = new PrivilegeCommands();
        Assert.assertTrue(privileges.savePrivilege(privileges
                .getOrCreate(PrivilegeCommands.CHAT_MGR, trip.getId(), PrivilegeCommands.CHAT_MGR)
                .withNewPerson(holder)));
        final TripNavReach reach = TripNavReach.forCaller(() -> TestCallers.person(holder));
        Assert.assertEquals(reach.rolesOn(trip.getId()),
                Optional.of(Set.of(PrivilegeCommands.TRIP_MGR, PrivilegeCommands.CHAT_MGR,
                        PrivilegeCommands.TRIP_VIEW)), "the roles in effect: a Trip Manager is a Trip Viewer");
        Assert.assertEquals(reach.rolesOn(otherOrgsTrip.getId()), Optional.of(Set.of()));
        Assert.assertEquals(reach.rolesOn(null), Optional.of(Set.of()), "no trip is not the global privileges");
        Assert.assertEquals(reach.rolesOn(" "), Optional.of(Set.of()));
        Assert.assertEquals(TripNavReach.forCaller(TripMenuListingTest::visitor).rolesOn(trip.getId()),
                Optional.of(Set.of()));
        Assert.assertEquals(TripNavReach.forCaller(TestCallers::siteAdmin).rolesOn(trip.getId()),
                Optional.of(Set.of()), "a site admin is named by its own term, never by every role");
    }

    /** A viewer opens the Overview; a role that opens neither member page opens Details, which refuses nobody. */
    @Test
    public void theEntryLeadsToAPageThatAdmitsTheRoleHolder() {
        final Person.Id viewer = memberHolding(PrivilegeCommands.TRIP_VIEW, trip);
        Assert.assertEquals(menuOf(TestCallers.person(viewer)).menuUrl(trip),
                "/trip/overview.jsf?trip=" + trip.getId());
        final Person.Id door = memberHolding(PrivilegeCommands.CHECKIN_STAFF, trip);
        final TripNavCommands menu = menuOf(TestCallers.person(door));
        Assert.assertEquals(menu.menuUrl(trip), "/trip/tripDetails.jsf?trip=" + trip.getId());
        Assert.assertEquals(menu.menuUrl(trip), menu.landingUrl(trip), "the menu and the landing agree");
    }

    @Test
    public void theTripsOwnOrganizationsAdminSeesItAndAnotherOrganizationsAdminDoesNot() {
        final TripNavCommands menu = menuOf(TenancyFixtures.callerFor(orgAdmin));
        Assert.assertTrue(menu.showsInMenu(trip));
        Assert.assertEquals(menu.menuUrl(trip), "/trip/tripContacts.jsf?trip=" + trip.getId());
        Assert.assertFalse(menu.showsInMenu(otherOrgsTrip));
        Assert.assertFalse(menuOf(TenancyFixtures.callerFor(otherOrgsAdmin)).showsInMenu(trip),
                "administering another organization is no part in this one's trip");
    }

    @Test
    public void theRosterAndASiteAdminStillSeeIt() {
        final TripNavCommands mine = menuOf(TenancyFixtures.callerFor(traveler));
        Assert.assertTrue(mine.showsInMenu(trip));
        Assert.assertEquals(mine.menuUrl(trip), "/trip/overview.jsf?trip=" + trip.getId());
        Assert.assertFalse(mine.showsInMenu(otherOrgsTrip));
        Assert.assertTrue(menuOf(TestCallers.siteAdmin()).showsInMenu(trip));
        Assert.assertTrue(menuOf(TestCallers.siteAdmin()).showsInMenu(otherOrgsTrip));
    }

    @Test
    public void somebodyWithNoPartInTheTripDoesNotSeeIt() {
        final Person stranger = TenancyFixtures.savedPerson("MenuStranger");
        TenancyFixtures.addMember(org, stranger);
        Assert.assertFalse(menuOf(TenancyFixtures.callerFor(stranger)).showsInMenu(trip),
                "a member of the organization with nothing on the trip");
        Assert.assertFalse(menuOf(visitor()).showsInMenu(trip), "a visitor");
    }

    /** Payments Admin, Org Editor, People Admin: grants on the organization, and no part in any one trip. */
    @Test
    public void anOrganizationLevelGrantAloneListsNothing() {
        for (final String grant : PrivilegeCommands.ORG_SCOPED_BASES) {
            final Person.Id holder = TestCallers.grant(grant, org.getId().getValue());
            TenancyFixtures.members(org.getId().getValue(), List.of(holder));
            Assert.assertFalse(menuOf(TestCallers.person(holder)).showsInMenu(trip), grant);
        }
        final Person.Id misfiled = memberHolding(PrivilegeCommands.PAYMENTS_ADMIN, trip);
        Assert.assertFalse(menuOf(TestCallers.person(misfiled)).showsInMenu(trip),
                "a row filed under the trip's id is still not a trip role");
    }

    @Test
    public void aTripShownToThePublicIsListedForEverybody() throws IOException {
        final Trip open = savedUnlistedTrip(org);
        open.setOpenToPublic(true);
        Assert.assertTrue(menuOf(visitor()).showsInMenu(open));
        Assert.assertTrue(menuOf(TenancyFixtures.callerFor(otherOrgsAdmin)).showsInMenu(open));
        Assert.assertEquals(menuOf(visitor()).menuUrl(open), "/trip/tripDetails.jsf?trip=" + open.getId(),
                "the public address, for somebody with no part in the trip");
    }

    // ------------------------------------------------------------------ when the roles cannot be read cheaply

    /** The privilege store's own cache template over a cache of the test's choosing, with a counted table scan. */
    private static final class ScannedRows implements TripNavReach.RoleRows {
        private final AtomicInteger scans = new AtomicInteger();
        private final PartitionScanCache<Privilege> cache;

        ScannedRows(final CacheClient client, final Person.Id holder, final List<Trip> trips) {
            final List<Privilege> table = trips.stream()
                    .map(each -> roleRow(Privilege.idFor(PrivilegeCommands.TRIP_MGR, each.getId()), holder))
                    .toList();
            cache = PartitionScanCache.<Privilege>builder().cache(client)
                    .keyPrefix("menu-test-privs:").loadedKey("menu-test-privs-loaded")
                    .loader(CountingLoaders.supplier(scans, () -> table))
                    .partitioner(Privilege::getScopeId).fielder(Privilege::getName)
                    .serializer(Privilege::getId).deserializer(id -> roleRow(id, holder)).build();
        }

        private static Privilege roleRow(final String id, final Person.Id holder) {
            return new Privilege(id, "a role for a test", List.of(holder));
        }

        @Override
        public List<Privilege> of(final String tripId) {
            return cache.getPartition(tripId);
        }

        @Override
        public boolean servedFromCache() {
            return cache.servesPartitions();
        }
    }

    private List<Trip> threeUnlistedTrips() throws IOException {
        return List.of(savedUnlistedTrip(org), savedUnlistedTrip(org), savedUnlistedTrip(org));
    }

    private Person.Id aMember() {
        final Person.Id member = Person.Id.newInstance();
        TenancyFixtures.members(org.getId().getValue(), List.of(member));
        return member;
    }

    /**
     * With the shared cache off, every read of a trip's roles scans the whole privilege table. The menu is on
     * every page and may list a hundred trips: it pays for one scan in a request, then lists by roster and
     * organization for the rest of it.
     */
    @Test
    public void withTheSharedCacheOffAPageScansThePrivilegesOnce() throws IOException {
        final List<Trip> trips = threeUnlistedTrips();
        final Person.Id holder = aMember();
        final ScannedRows rows = new ScannedRows(new NoopCacheClient(), holder, trips);
        final TripNavCommands menu = requestMenuOf(TestCallers.person(holder), rows);
        for (final Trip each : trips) {
            Assert.assertFalse(menu.showsInMenu(each), "a role that cost a table scan to read lists nothing");
        }
        Assert.assertEquals(rows.scans.get(), 1, "one scan for the page, not one for each trip it lists");

        final TripNavCommands adminsMenu = requestMenuOf(TenancyFixtures.callerFor(orgAdmin), rows);
        Assert.assertTrue(adminsMenu.showsInMenu(trips.get(0)), "the organization's admin is still listed");
        trips.get(1).setOpenToPublic(true);
        Assert.assertTrue(menu.showsInMenu(trips.get(1)), "and so is a public trip");
    }

    /** A cache that was only cold is loaded by the first read: one scan, and every role counts. */
    @Test
    public void aColdCacheIsLoadedByTheFirstTripAndEveryRoleCounts() throws IOException {
        final List<Trip> trips = threeUnlistedTrips();
        final Person.Id holder = aMember();
        final ScannedRows rows = new ScannedRows(new InMemoryCacheClient(), holder, trips);
        final TripNavCommands menu = requestMenuOf(TestCallers.person(holder), rows);
        for (final Trip each : trips) {
            Assert.assertTrue(menu.showsInMenu(each));
        }
        Assert.assertEquals(rows.scans.get(), 1);
    }

    /** Role rows whose every read fails, counted. */
    private static final class FailingRows implements TripNavReach.RoleRows {
        private final AtomicInteger reads = new AtomicInteger();

        @Override
        public List<Privilege> of(final String tripId) {
            reads.incrementAndGet();
            throw new IllegalStateException("the privilege store is down (a test)");
        }

        @Override
        public boolean servedFromCache() {
            return true;
        }
    }

    /**
     * A read that fails breaks no page: the roles are unknown, so an unlisted trip is not listed for its role
     * holder, a public trip still is, the roster still sees its own, and the next trip does not retry the read.
     */
    @Test
    public void aFailedReadListsLessAndIsNotRetriedForTheNextTrip() throws IOException {
        final List<Trip> trips = threeUnlistedTrips();
        final Person.Id holder = memberHolding(PrivilegeCommands.TRIP_MGR, trips.get(0));
        final FailingRows rows = new FailingRows();
        Assert.assertEquals(TripNavReach.forCaller(() -> TestCallers.person(holder), rows).rolesOn(trip.getId()),
                Optional.empty(), "the roles could not be read");
        rows.reads.set(0);

        final TripNavCommands menu = requestMenuOf(TestCallers.person(holder), rows);
        for (final Trip each : trips) {
            Assert.assertFalse(menu.showsInMenu(each), "an unlisted trip is not listed on a read that failed");
        }
        Assert.assertEquals(rows.reads.get(), 1, "the failing read is not repeated for every trip of the page");
        trips.get(2).setOpenToPublic(true);
        Assert.assertTrue(menu.showsInMenu(trips.get(2)), "a public trip is listed all the same");
        Assert.assertTrue(requestMenuOf(TenancyFixtures.callerFor(traveler), rows).showsInMenu(trip),
                "and the roster still sees its own trip");
    }
}
