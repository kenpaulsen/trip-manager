package org.paulsens.trip.action;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.callerFor;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.orgsFor;
import static org.paulsens.trip.action.TenancyFixtures.savedPerson;
import static org.paulsens.trip.action.TenancyFixtures.tripOwnedBy;

/**
 * Trips are listed BY ORGANIZATION (owner, 2026-12-01): a list names its organizations through an {@link OrgSet},
 * which only a permission-checked factory builds, and no list answers a trip of an organization it did not name.
 */
public class OrgTripListingTest {

    private Person adminA;
    private Person adminB;
    private Person traveler;
    private Organization orgA;
    private Organization orgB;
    private Trip tripA;
    private Trip tripB;

    @BeforeClass
    public void tenants() {
        adminA = savedPerson("ota");
        adminB = savedPerson("otb");
        traveler = savedPerson("otp");
        orgA = orgWithAdmin(adminA);
        orgB = orgWithAdmin(adminB);
        TenancyFixtures.addMember(orgA, traveler);
        tripA = tripOwnedBy(orgA, traveler);
        tripB = tripOwnedBy(orgB);
    }

    private String a() {
        return orgA.getId().getValue();
    }

    private String b() {
        return orgB.getId().getValue();
    }

    private static List<String> ids(final List<Trip> trips) {
        return trips.stream().map(Trip::getId).toList();
    }

    /** Runs {@code body} as {@code person}'s own request: not the platform's background authority. */
    private static <T> T asRequestOf(final Person person, final Callable<T> body) throws Exception {
        return ScopedValue.where(RequestContext.SCOPE,
                RequestContext.of(new AuditActor(person.getEmail(), person.getId().getValue()))).call(body::call);
    }

    @Test
    public void anOrgsTripsPageNeverListsAnotherOrgsTrip() {
        final TripCommands asA = new TripCommands(() -> orgsFor(adminA), () -> callerFor(adminA));

        final List<String> listed = ids(asA.getTripsForOrg(a(), 100));

        Assert.assertTrue(listed.contains(tripA.getId()));
        Assert.assertFalse(listed.contains(tripB.getId()), "org B's trip must never list on org A's page");
        Assert.assertEquals(asA.getTripsForOrg(b(), 100), List.of(), "and A's admin cannot open B's list at all");
    }

    @Test
    public void oneAsksItsNeed() {
        Assert.assertEquals(OrgSet.one(a(), callerFor(adminA), OrgSet.Need.VIEW_TRIPS).ids(), Set.of(a()));
        Assert.assertTrue(OrgSet.one(b(), callerFor(adminA), OrgSet.Need.VIEW_TRIPS).isEmpty());
        Assert.assertTrue(OrgSet.one(b(), callerFor(adminA), OrgSet.Need.MANAGE).isEmpty());
        Assert.assertTrue(OrgSet.one(b(), callerFor(adminA), OrgSet.Need.MAIL).isEmpty());
        Assert.assertTrue(OrgSet.one(b(), callerFor(adminA), OrgSet.Need.MEMBER).isEmpty());
        Assert.assertTrue(OrgSet.one(b(), callerFor(adminA), OrgSet.Need.MEDIA).isEmpty());
        Assert.assertEquals(OrgSet.one(a(), callerFor(traveler), OrgSet.Need.MEMBER).ids(), Set.of(a()),
                "a member works in their own org");
        Assert.assertTrue(OrgSet.one(" ", callerFor(adminA), OrgSet.Need.VIEW_TRIPS).isEmpty());
        Assert.assertTrue(OrgSet.one(a(), (Caller) null, OrgSet.Need.VIEW_TRIPS).isEmpty());
        Assert.assertEquals(OrgSet.one(b(), TenancyFixtures.siteAdminCaller(), OrgSet.Need.MAIL).ids(), Set.of(b()));
    }

    /** A list over a refused set is empty: the refusal is fail-closed, not "everything". */
    @Test
    public void aRefusedSetListsNothing() {
        final OrgSet refused = OrgSet.one(b(), callerFor(adminA), OrgSet.Need.VIEW_TRIPS);
        Assert.assertEquals(DAO.getInstance().listTrips(refused, TripWindow.recent(0), Cached.NO), List.of());
        Assert.assertEquals(DAO.getInstance().listTripsForPerson(OrgSet.none(), traveler.getId(), Cached.NO),
                List.of());
    }

    @Test
    public void aPersonsTripsComeFromTheirOwnOrgs() throws Exception {
        Assert.assertEquals(asRequestOf(traveler, () -> OrgSet.ofPerson(traveler.getId(), callerFor(traveler)))
                .ids(), Set.of(a()));
        final List<Trip> own = asRequestOf(traveler, () -> DAO.getInstance().listTripsForPerson(
                OrgSet.ofPerson(traveler.getId(), callerFor(traveler)), traveler.getId(), Cached.NO));
        Assert.assertEquals(ids(own), List.of(tripA.getId()));
    }

    /** A stranger reading someone's trips gets none: only the person, their household or the org's staff may. */
    @Test
    public void aStrangerCannotReadAPersonsTrips() throws Exception {
        Assert.assertTrue(asRequestOf(adminB, () -> OrgSet.ofPerson(traveler.getId(), callerFor(adminB)))
                .isEmpty(), "B's admin has no standing in A, the traveler's org");
        Assert.assertTrue(asRequestOf(adminA, () -> OrgSet.ofPerson(traveler.getId(), callerFor(adminA)))
                .isEmpty(), "A's admin holds no privilege there, so reads none by being its admin");
        final Person staff = savedPerson("ots");
        TenancyFixtures.addMember(orgA, staff);
        TenancyFixtures.grantPeopleAdmin(orgA, staff);
        Assert.assertEquals(asRequestOf(staff, () -> OrgSet.ofPerson(traveler.getId(), callerFor(staff))).ids(),
                Set.of(a()), "A's People Admin reads the traveler's trips in A");
    }

    /** An org's finance viewer reads a member's trips there (a member's Balance page), and only there. */
    @Test
    public void aFinanceViewerReadsAMembersTripsInTheirOrgOnly() throws Exception {
        final Person viewer = savedPerson("otf");
        TenancyFixtures.addMember(orgA, viewer);
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(a(), viewer.getId(),
                PrivilegeCommands.VIEW_FINANCES));
        // A member of BOTH orgs, so an answer that ignored which org the viewer holds the grant in would show.
        final Person subject = savedPerson("ots");
        TenancyFixtures.addMember(orgA, subject);
        TenancyFixtures.addMember(orgB, subject);
        Assert.assertEquals(asRequestOf(viewer, () -> OrgSet.ofPerson(subject.getId(), callerFor(viewer))).ids(),
                Set.of(a()));
    }

    /** Someone managing the person (the legacy managedUsers edge, or the same family) reads all of theirs. */
    @Test
    public void aManagerReadsTheManagedPersonsTrips() throws Exception {
        final Person manager = savedPerson("otm");
        manager.setManagedUsers(new java.util.ArrayList<>(List.of(traveler.getId())));
        Assert.assertTrue(DAO.getInstance().savePerson(manager));
        Assert.assertEquals(asRequestOf(manager, () -> OrgSet.ofPerson(traveler.getId(), callerFor(manager))).ids(),
                Set.of(a()));
        final Trip own = asRequestOf(manager, () -> new TripCommands(() -> orgsFor(manager),
                () -> callerFor(manager)).getTripsForUser(traveler.getId())).getFirst();
        Assert.assertEquals(own.getId(), tripA.getId(), "the bean's list reads the same set");
    }

    /** A membership row whose person edge went missing is repaired by the next (idempotent) add. */
    @Test
    public void anAddRepairsAMissingOrgEdge() throws Exception {
        final Person drifted = savedPerson("otd");
        TenancyFixtures.addMember(orgA, drifted);
        final Person stored = DAO.getInstance().getPerson(drifted.getId(), Cached.NO).orElseThrow();
        stored.getOrgIds().remove(orgA.getId());
        Assert.assertTrue(DAO.getInstance().savePerson(stored));

        TenancyFixtures.addMember(orgA, drifted);

        Assert.assertTrue(DAO.getInstance().getPerson(drifted.getId(), Cached.NO).orElseThrow().getOrgIds()
                .contains(orgA.getId()), "the edge is back");
    }

    /** From the editor too, a move needs an admin of BOTH orgs (REST already asked). */
    @Test
    public void aMoveFromTheEditorNeedsAnAdminOfBothOrgs() throws Exception {
        final Trip moving = tripOwnedBy(orgA);
        final TripCommands asA = new TripCommands(() -> orgsFor(adminA), () -> callerFor(adminA));
        moving.setOrgId(b());

        Assert.assertFalse(asA.saveTrip(moving), "A's admin is not B's");
        Assert.assertEquals(DAO.getInstance().getTrip(moving.getId(), Cached.NO).orElseThrow().getOrgId(), a());
    }

    /** A move takes its travelers along: whoever is not yet a member of the new org joins it (owner, 2026-12-01). */
    @Test
    public void aMoveJoinsItsTravelersToTheNewOrg() throws Exception {
        final Person rider = savedPerson("otr");
        TenancyFixtures.addMember(orgA, rider);
        final Trip moving = tripOwnedBy(orgA, rider);
        final TripCommands admin = new TripCommands(TenancyFixtures::asSiteAdmin,
                TenancyFixtures::siteAdminCaller);
        moving.setOrgId(b());

        Assert.assertTrue(admin.saveTrip(moving));
        Assert.assertTrue(DAO.getInstance().getOrgMember(orgB.getId(), rider.getId(), Cached.NO).isPresent(),
                "the rider joined B");
        Assert.assertTrue(DAO.getInstance().getPerson(rider.getId(), Cached.NO).orElseThrow().getOrgIds()
                .contains(orgB.getId()), "with the edge a person's trips are read from");
        Assert.assertTrue(asRequestOf(rider, () -> DAO.getInstance().listTripsForPerson(
                OrgSet.ofPerson(rider.getId(), callerFor(rider)), rider.getId(), Cached.NO)).stream()
                .anyMatch(trip -> trip.getId().equals(moving.getId()) && b().equals(trip.getOrgId())),
                "listed under B now");
    }

    /**
     * Nobody joins an org the move is refused into: the both-admins check comes first. B's admin could join the
     * rider to B, so only the order keeps them out.
     */
    @Test
    public void aRefusedMoveJoinsNobody() throws Exception {
        final Person rider = savedPerson("otr");
        TenancyFixtures.addMember(orgA, rider);
        final Trip moving = tripOwnedBy(orgA, rider);
        moving.setOrgId(b());

        Assert.assertFalse(new TripCommands(() -> orgsFor(adminB), () -> callerFor(adminB)).saveTrip(moving));
        Assert.assertTrue(DAO.getInstance().getOrgMember(orgB.getId(), rider.getId(), Cached.NO).isEmpty());
    }

    /** The same for a move refused for the money on its books: an admin of both orgs, not a site admin. */
    @Test
    public void aMoveRefusedForItsLedgerJoinsNobody() throws Exception {
        final Person both = savedPerson("otl");
        final Organization from = orgWithAdmin(both);
        final Organization to = orgWithAdmin(both);
        final Person rider = savedPerson("otr");
        TenancyFixtures.addMember(from, rider);
        final Trip moving = tripOwnedBy(from, rider);
        Assert.assertTrue(DAO.getInstance().saveBinding(moving.getId(), BindingType.TRIP,
                rider.getId().getValue() + "," + UUID.randomUUID(), BindingType.TRANSACTION, true));
        moving.setOrgId(to.getId().getValue());

        Assert.assertFalse(new TripCommands(() -> orgsFor(both), () -> callerFor(both)).saveTrip(moving));
        Assert.assertTrue(DAO.getInstance().getOrgMember(to.getId(), rider.getId(), Cached.NO).isEmpty());
    }

    /**
     * A join that fails part-way takes back the ones before it, so nobody is left in an org the trip never moved
     * to. The second traveler is an id with no person behind it, which the join refuses.
     */
    @Test
    public void aFailedJoinTakesBackTheJoinsBeforeIt() throws Exception {
        final Person rider = savedPerson("otr");
        TenancyFixtures.addMember(orgA, rider);
        final Trip moving = tripOwnedBy(orgA, rider);
        moving.getPeople().add(Person.Id.newInstance());
        moving.setOrgId(b());

        Assert.assertFalse(new TripCommands(TenancyFixtures::asSiteAdmin, TenancyFixtures::siteAdminCaller)
                .saveTrip(moving));
        Assert.assertTrue(DAO.getInstance().getOrgMember(orgB.getId(), rider.getId(), Cached.NO).isEmpty(),
                "the rider's join was taken back");
        Assert.assertFalse(DAO.getInstance().getPerson(rider.getId(), Cached.NO).orElseThrow().getOrgIds()
                .contains(orgB.getId()), "with its edge");
        Assert.assertEquals(DAO.getInstance().getTrip(moving.getId(), Cached.NO).orElseThrow().getOrgId(), a());
    }

    /**
     * A legacy trip's first organization joins its roster too ({@code changesOrg}, not {@code movesOrg}): the
     * stored row is read back with no organization, as one from before every trip had one.
     */
    @Test
    public void aLegacyTripsFirstOrgJoinsItsRoster() throws Exception {
        final Person rider = savedPerson("otr");
        TenancyFixtures.addMember(orgA, rider);
        final Trip moving = tripOwnedBy(orgA, rider);
        final Trip orgless = DAO.getInstance().getTrip(moving.getId(), Cached.NO).orElseThrow();
        orgless.setOrgId(null);
        final TripCommands admin = new TripCommands(TenancyFixtures::asSiteAdmin, TenancyFixtures::siteAdminCaller) {
            @Override
            PreRead preRead(final String tripId) {
                return new PreRead(orgless, true);
            }
        };
        moving.setOrgId(b());

        Assert.assertTrue(admin.saveTrip(moving));
        Assert.assertTrue(DAO.getInstance().getOrgMember(orgB.getId(), rider.getId(), Cached.NO).isPresent());
    }

    /** That first organization is a site administrator's to give: B's own admin may not, and nobody joins B. */
    @Test
    public void aLegacyTripsFirstOrgIsASiteAdminsToGive() throws Exception {
        final Person rider = savedPerson("otr");
        TenancyFixtures.addMember(orgA, rider);
        final Trip moving = tripOwnedBy(orgA, rider);
        final Trip orgless = DAO.getInstance().getTrip(moving.getId(), Cached.NO).orElseThrow();
        orgless.setOrgId(null);
        final TripCommands asB = new TripCommands(() -> orgsFor(adminB), () -> callerFor(adminB)) {
            @Override
            PreRead preRead(final String tripId) {
                return new PreRead(orgless, true);
            }
        };
        moving.setOrgId(b());

        Assert.assertFalse(asB.saveTrip(moving));
        Assert.assertTrue(DAO.getInstance().getOrgMember(orgB.getId(), rider.getId(), Cached.NO).isEmpty());
        Assert.assertEquals(DAO.getInstance().getTrip(moving.getId(), Cached.NO).orElseThrow().getOrgId(), a());
    }

    /** A legacy row's first organization is a change of org too, as TripDAO judges it (the whole roster). */
    @Test
    public void aLegacyTripsFirstOrgCountsAsAChangeOfOrg() {
        final Trip stored = Trip.builder().build();
        stored.setOrgId(null);
        final Trip saved = Trip.builder().build();
        saved.setOrgId(a());

        Assert.assertTrue(TripCommands.changesOrg(saved, stored), "none -> A");
        stored.setOrgId(" ");
        Assert.assertTrue(TripCommands.changesOrg(saved, stored), "blank -> A");
        stored.setOrgId(a());
        Assert.assertFalse(TripCommands.changesOrg(saved, stored), "A -> A");
        Assert.assertFalse(TripCommands.changesOrg(saved, null), "a new trip is not a change");
    }

    @Test
    public void ofTripNamesTheTripsOrgToWhoeverWorksOnIt() throws Exception {
        Assert.assertEquals(asRequestOf(adminA, () -> OrgSet.ofTrip(tripA, callerFor(adminA))).ids(), Set.of(a()));
        Assert.assertTrue(asRequestOf(adminB, () -> OrgSet.ofTrip(tripA, callerFor(adminB))).isEmpty());
        Assert.assertTrue(OrgSet.ofTrip(null, callerFor(adminA)).isEmpty());
    }

    /** Every organization is the platform's alone: a person's request never reaches it, a site admin's does. */
    @Test
    public void everyOrgIsUnobtainableFromAnOrdinaryRequest() throws Exception {
        Assert.assertTrue(asRequestOf(adminA, SystemAuthority::background).isEmpty());
        Assert.assertTrue(SystemAuthority.siteAdmin(callerFor(adminA)).isEmpty());
        Assert.assertTrue(SystemAuthority.siteAdmin(null).isEmpty());
        Assert.assertTrue(SystemAuthority.siteAdmin(TenancyFixtures.siteAdminCaller()).isPresent());
        Assert.assertTrue(SystemAuthority.background().isPresent(), "a test thread has no request: background");
        Assert.assertTrue(OrgSet.all(null).isEmpty());
        final OrgSet all = OrgSet.all(SystemAuthority.background().orElseThrow());
        Assert.assertTrue(all.contains(a()) && all.contains(b()));
        Assert.assertEquals(OrgSet.background().ids(), all.ids(), "the background helper is the same set");
        Assert.assertTrue(asRequestOf(adminA, OrgSet::background).isEmpty(), "and nothing on a request");
    }

    @Test
    public void narrowingAndJoiningNeedNoNewProof() {
        final OrgSet onlyA = OrgSet.one(a(), callerFor(adminA), OrgSet.Need.VIEW_TRIPS);
        final OrgSet onlyB = OrgSet.one(b(), callerFor(adminB), OrgSet.Need.VIEW_TRIPS);
        Assert.assertEquals(onlyA.union(onlyB).ids(), Set.of(a(), b()));
        Assert.assertTrue(onlyA.intersect(onlyB).isEmpty());
        Assert.assertEquals(onlyA.union(onlyB).filter(a()::equals).ids(), Set.of(a()));
        Assert.assertTrue(onlyA.toString().contains(a()));
        Assert.assertFalse(onlyA.contains(null));
    }

    /** A cross-org list is a merge of each named org's own window, newest-ending first. */
    @Test
    public void aCrossOrgListMergesTheNamedOrgsOnly() {
        final OrgSet both = OrgSet.all(SystemAuthority.background().orElseThrow())
                .filter(id -> id.equals(a()) || id.equals(b()));
        final List<String> listed = ids(DAO.getInstance().listTrips(both, TripWindow.recent(0), Cached.NO));
        Assert.assertEquals(Set.copyOf(listed), Set.of(tripA.getId(), tripB.getId()));
    }
}
