package org.paulsens.trip.action;

import java.io.IOException;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * The production answers behind the trip navigation: each one is the rule its own page admits by, asked for the
 * caller. {@link TripNavCommandsTest} covers what the navigation lists from these answers, over a fake; this
 * covers that the real ones reach the beans that own the rules.
 */
public class TripNavReachTest {

    private String tripId;
    private Trip trip;
    private Person traveler;
    private Person stranger;

    @BeforeClass
    public void ownTrip() throws IOException {
        traveler = TestPeople.savedPerson();
        stranger = TestPeople.savedPerson();
        tripId = UUID.randomUUID().toString();
        ChatTrips.save(tripId, "Nav reach " + TestPeople.unique(), traveler.getId());
        trip = DAO.getInstance().getTrip(tripId, Cached.YES).orElseThrow();
    }

    private static TripNavReach reachOf(final Caller caller) {
        return TripNavReach.forCaller(() -> caller);
    }

    @Test
    public void aTravelerReachesTheMemberPagesAndNothingStaffOnly() {
        final TripNavReach reach = reachOf(TestCallers.person(traveler.getId()));
        Assert.assertEquals(reach.me(), traveler.getId());
        Assert.assertFalse(reach.siteAdmin());
        Assert.assertTrue(reach.seesMemberPages(trip, reach.me()), "on the roster");
        Assert.assertFalse(reach.seesMemberPages(trip, stranger.getId()), "asked of the person named, not the caller");
        Assert.assertFalse(reach.seesMemberPages(trip, null));
        Assert.assertTrue(reach.chats(tripId), "the roster is in the trip's chat");
        Assert.assertTrue(reach.onLedger(trip, reach.me()), "a traveler's balance names this trip");
        Assert.assertFalse(reach.onLedger(trip, stranger.getId()), "asked of the person the page shows");
        Assert.assertFalse(reach.opensLedger(tripId), "a traveler opens nobody else's ledger");
        Assert.assertNull(reach.chatMarker(tripId), "nothing said yet, nothing typed");
        Assert.assertTrue(reach.actsFor(traveler.getId()), "anybody acts for themself");
        Assert.assertFalse(reach.actsFor(stranger.getId()), "and not for a stranger");
        Assert.assertFalse(reach.actsFor(null));
        Assert.assertEquals(reach.subject(traveler.getId().getValue()), traveler.getId());

        Assert.assertFalse(reach.holds("tripView", tripId));
        Assert.assertFalse(reach.managesOrg(trip.getOrgId()));
        Assert.assertFalse(reach.assignsRooms(tripId));
        Assert.assertFalse(reach.seesMoney(tripId));
        Assert.assertFalse(reach.managesMessages(tripId));
        Assert.assertFalse(reach.viewsCheckin(tripId));
    }

    @Test
    public void somebodyWithNothingOnTheTripReachesNothing() {
        final TripNavReach reach = reachOf(TestCallers.person(stranger.getId()));
        Assert.assertFalse(reach.seesMemberPages(trip, reach.me()));
        Assert.assertFalse(reach.chats(tripId));
        Assert.assertFalse(reach.readsChat(tripId));
        Assert.assertFalse(reach.onLedger(trip, reach.me()));
        Assert.assertTrue(reach.onLedger(trip, traveler.getId()), "the traveler is, whoever asks");
        Assert.assertFalse(reach.seesMoney(tripId));
        Assert.assertNull(reach.chatMarker(tripId));
    }

    @Test
    public void aTripRoleIsReadFromThePrivilegeStoreForThatTripOnly() {
        final Person.Id viewer = TestCallers.grant("tripFinView", tripId);
        final TripNavReach reach = reachOf(TestCallers.person(viewer));
        Assert.assertTrue(reach.holds("tripFinView", tripId));
        Assert.assertTrue(reach.seesMoney(tripId), "the money pages admit a trip finance viewer");
        Assert.assertFalse(reach.holds("tripFinView", UUID.randomUUID().toString()), "another trip's is not this one");
        Assert.assertTrue(reach.opensLedger(tripId), "this trip's Finance Viewer opens a traveler's page");
        Assert.assertFalse(reach.opensLedger(UUID.randomUUID().toString()));
        Assert.assertFalse(reach.seesMemberPages(trip, reach.me()), "a role is not a seat");
    }

    @Test
    public void aSiteAdministratorIsNamedByItsOwnTermNotByEveryPrivilege() {
        final TripNavReach reach = reachOf(TestCallers.siteAdmin());
        Assert.assertTrue(reach.siteAdmin());
        Assert.assertTrue(reach.actsFor(stranger.getId()), "a site admin opens anybody's pages");
        Assert.assertFalse(reach.holds("tripView", tripId), "holds means the privilege row, not the admin's yes");
        Assert.assertTrue(reach.seesMoney(tripId));
        Assert.assertTrue(reach.opensLedger(tripId));
        Assert.assertTrue(reach.assignsRooms(tripId));
        Assert.assertTrue(reach.managesMessages(tripId));
        Assert.assertTrue(reach.managesOrg(trip.getOrgId()));
    }
}
