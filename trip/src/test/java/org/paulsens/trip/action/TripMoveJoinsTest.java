package org.paulsens.trip.action;

import java.util.List;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.orgsFor;
import static org.paulsens.trip.action.TenancyFixtures.savedPerson;
import static org.paulsens.trip.action.TenancyFixtures.tripOwnedBy;

/**
 * The refusals and the read-back of a move's roster joins; the moves themselves are driven through
 * {@code TripCommands.saveTrip} in {@code OrgTripListingTest}.
 */
public class TripMoveJoinsTest {

    /** Joining people into an org is that org's admins' call: anyone else stops at the first traveler. */
    @Test
    public void aCallerWhoDoesNotManageTheNewOrgJoinsNobody() {
        final Organization org = orgWithAdmin(savedPerson("tmj"));
        final Person rider = savedPerson("tmr");
        final Trip trip = tripOwnedBy(org);
        trip.getPeople().add(rider.getId());

        final TripMoveJoins.Result result = TripMoveJoins.joinRoster(trip, orgsFor(savedPerson("tms")));

        Assert.assertEquals(result.failed(), rider.getId());
        Assert.assertTrue(result.joined().isEmpty());
        Assert.assertTrue(DAO.getInstance().getOrgMember(org.getId(), rider.getId(), Cached.NO).isEmpty());
    }

    /**
     * A traveler who is already a member (a stale isMember answer, or one who joined another way meanwhile) is no
     * join of the move's, so an undo can never take that membership away.
     */
    @Test
    public void anExistingMembershipIsNotCountedAsAJoin() {
        final Organization org = orgWithAdmin(savedPerson("tmj"));
        final Person rider = savedPerson("tmr");
        TenancyFixtures.addMember(org, rider);
        final Trip trip = tripOwnedBy(org, rider);
        final OrgCommands stale = new OrgCommands(TenancyFixtures::siteAdminCaller) {
            @Override
            public boolean isMember(final String orgId, final Person.Id personId) {
                return false;
            }
        };

        final TripMoveJoins.Result result = TripMoveJoins.joinRoster(trip, stale);

        Assert.assertNull(result.failed());
        Assert.assertTrue(result.joined().isEmpty(), "nothing to take back");
    }

    /** An organization that does not exist joins nobody, and there is nothing to take back from it. */
    @Test
    public void anUnknownOrgJoinsNobodyAndUndoesNothing() {
        final Person rider = savedPerson("tmr");
        final Trip trip = tripOwnedBy(orgWithAdmin(savedPerson("tmj")));
        trip.setOrgId(Organization.Id.newInstance().getValue());
        trip.getPeople().add(rider.getId());

        Assert.assertEquals(TripMoveJoins.joinRoster(trip, TenancyFixtures.asSiteAdmin()).failed(), rider.getId());
        TripMoveJoins.undo(TenancyFixtures.asSiteAdmin(), trip, List.of(rider.getId()));
    }

    /** Landed means the stored row already names the trip's new org; a trip with no row has not landed. */
    @Test
    public void landedReadsTheStoredRowsOrg() {
        final Organization from = orgWithAdmin(savedPerson("tmj"));
        final Organization to = orgWithAdmin(savedPerson("tmk"));
        final Trip trip = tripOwnedBy(from);

        Assert.assertTrue(TripMoveJoins.landed(trip), "the stored row is in its org");
        trip.setOrgId(to.getId().getValue());
        Assert.assertFalse(TripMoveJoins.landed(trip), "the stored row is still in the old org");
        trip.setId(UUID.randomUUID().toString());
        Assert.assertFalse(TripMoveJoins.landed(trip), "no row at all");
    }

    /**
     * The undo decision: only a failed save that joined somebody and did not land takes the joins back. A save
     * that answered false after writing the row (a failed index write) keeps them.
     */
    @Test
    public void onlyAFailedSaveThatDidNotLandUndoes() {
        final Organization from = orgWithAdmin(savedPerson("tmj"));
        final Organization to = orgWithAdmin(savedPerson("tmk"));
        final Trip trip = tripOwnedBy(from);
        final TripMoveJoins.Result joined = new TripMoveJoins.Result(List.of(Person.Id.newInstance()), null);

        Assert.assertFalse(TripMoveJoins.undoes(true, joined, trip), "saved");
        Assert.assertFalse(TripMoveJoins.undoes(false, TripMoveJoins.Result.NONE, trip), "joined nobody");
        Assert.assertFalse(TripMoveJoins.undoes(false, joined, trip), "the row is in the trip's org: it landed");
        trip.setOrgId(to.getId().getValue());
        Assert.assertTrue(TripMoveJoins.undoes(false, joined, trip), "the row is still in the old org");
    }

    /** A row that cannot be read back counts as landed, so the joins stay rather than strand the roster. */
    @Test
    public void aFailedReadBackKeepsTheJoins() {
        final Trip trip = tripOwnedBy(orgWithAdmin(savedPerson("tmj")));

        Assert.assertTrue(TripMoveJoins.landed(trip, id -> {
            throw new IllegalStateException("read failed");
        }));
    }

    /** A membership that cannot be deleted stays, with its edge: the undo takes back only what it removed. */
    @Test
    public void aFailedDeleteLeavesTheMembership() {
        final Organization org = orgWithAdmin(savedPerson("tmj"));
        final Person rider = savedPerson("tmr");
        TenancyFixtures.addMember(org, rider);
        final Trip trip = tripOwnedBy(org);

        TripMoveJoins.undo(TenancyFixtures.asSiteAdmin(), trip, List.of(rider.getId()), (orgId, personId) -> false);

        Assert.assertTrue(DAO.getInstance().getOrgMember(org.getId(), rider.getId(), Cached.NO).isPresent());
        Assert.assertTrue(TenancyFixtures.reload(rider).getOrgIds().contains(org.getId()));
    }
}
