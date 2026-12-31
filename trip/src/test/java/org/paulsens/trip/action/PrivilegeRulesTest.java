package org.paulsens.trip.action;

import java.util.List;
import java.util.UUID;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The two rules that decide whether a stored grant is in effect ({@link PrivilegeRules}), driven with real
 * grants: a stronger role carries a weaker one, and a grant the organization may not make is held and inert.
 */
public class PrivilegeRulesTest {

    private final PrivilegeCommands privileges = new PrivilegeCommands();

    @Test
    public void aStrongerRoleCarriesTheWeakerOneOfItsFamilyOnThatTripOnly() {
        final Organization ours = TenancyFixtures.org("Rules ours");
        final Organization theirs = TenancyFixtures.org("Rules theirs");
        final String trip = TenancyFixtures.tripOwnedBy(ours).getId();
        final String otherTrip = TenancyFixtures.tripOwnedBy(theirs).getId();
        final Person.Id manager = TestCallers.grant(PrivilegeCommands.TRIP_MGR, trip);
        final Person.Id finAdmin = TestCallers.grant(PrivilegeCommands.TRIP_FIN_ADMIN, trip);

        assertTrue(privileges.check(PrivilegeCommands.TRIP_VIEW, trip, manager), "a Trip Manager is a Trip Viewer");
        assertFalse(privileges.holds(PrivilegeCommands.TRIP_VIEW, trip, manager), "with no row of its own");
        assertTrue(privileges.check(PrivilegeCommands.TRIP_FIN_VIEW, trip, finAdmin),
                "a Trip Finance Admin is a Trip Finance Viewer");
        assertFalse(privileges.check(PrivilegeCommands.TRIP_FIN_VIEW, trip, manager),
                "managing a trip never opened its money");
        assertFalse(privileges.check(PrivilegeCommands.TRIP_MGR, trip, finAdmin), "and nothing runs upward");
        assertFalse(privileges.check(PrivilegeCommands.TRIP_MGR,
                trip, TestCallers.grant(PrivilegeCommands.TRIP_VIEW, trip)), "a viewer manages nothing");
        assertFalse(privileges.check(PrivilegeCommands.TRIP_VIEW, otherTrip, manager),
                "another organization's trip is not theirs to view");
        assertFalse(privileges.check(PrivilegeCommands.TRIP_FIN_VIEW, otherTrip, finAdmin));
        assertTrue(TestCallers.person(manager).has(PrivilegeCommands.TRIP_VIEW, trip), "the caller's own question");
        assertEquals(PrivilegeRules.carriers(PrivilegeCommands.TRIP_VIEW),
                List.of(PrivilegeCommands.TRIP_VIEW, PrivilegeCommands.TRIP_MGR));
        assertEquals(PrivilegeRules.carriers(PrivilegeCommands.PEOPLE_ADMIN), List.of(PrivilegeCommands.PEOPLE_ADMIN));
    }

    @Test
    public void aGrantTheOrganizationMayNotMakeIsHeldAndInertUntilItMayAgain() {
        final Organization ours = TenancyFixtures.org("Inert ours");
        final Organization theirs = TenancyFixtures.org("Inert theirs");
        final String orgId = ours.getId().getValue();
        final String trip = TenancyFixtures.tripOwnedBy(ours).getId();
        final String theirTrip = TenancyFixtures.tripOwnedBy(theirs).getId();
        final Person.Id emailer = TestCallers.grant(PrivilegeCommands.EMAIL_ADMIN, orgId);
        final Person.Id manager = TestCallers.grant(PrivilegeCommands.TRIP_MGR, trip);
        final Person.Id theirManager = TestCallers.grant(PrivilegeCommands.TRIP_MGR, theirTrip);
        final Person.Id theirEmailer = TestCallers.grant(PrivilegeCommands.EMAIL_ADMIN, theirs.getId().getValue());
        final OrgCommands siteAdmin = TenancyFixtures.asSiteAdmin();

        assertTrue(privileges.check(PrivilegeCommands.EMAIL_ADMIN, orgId, emailer), "never restricted: in effect");
        assertTrue(siteAdmin.setGrantablePrivileges(orgId, List.of(PrivilegeCommands.PEOPLE_ADMIN)));

        assertFalse(privileges.check(PrivilegeCommands.EMAIL_ADMIN, orgId, emailer), "unticked: it does nothing");
        assertTrue(privileges.holds(PrivilegeCommands.EMAIL_ADMIN, orgId, emailer), "but nothing was deleted");
        assertTrue(privileges.isInert(PrivilegeCommands.EMAIL_ADMIN, orgId));
        assertFalse(TestCallers.person(emailer).has(PrivilegeCommands.EMAIL_ADMIN, orgId));
        assertFalse(privileges.check(PrivilegeCommands.TRIP_MGR, trip, manager), "a trip role follows its trip's org");
        assertFalse(privileges.check(PrivilegeCommands.TRIP_VIEW, trip, manager),
                "and an inert role carries nothing weaker");
        assertTrue(privileges.check(PrivilegeCommands.TRIP_MGR, theirTrip, theirManager),
                "another organization's list is its own: nothing of theirs changed");
        assertTrue(privileges.check(PrivilegeCommands.EMAIL_ADMIN, theirs.getId().getValue(), theirEmailer));

        assertTrue(siteAdmin.setGrantablePrivileges(orgId,
                List.of(PrivilegeCommands.PEOPLE_ADMIN, PrivilegeCommands.TRIP_MGR)));
        assertTrue(privileges.check(PrivilegeCommands.TRIP_VIEW, trip, manager),
                "a Trip Manager the organization may have is a Trip Viewer, whether or not Trip Viewer is ticked");
        assertTrue(siteAdmin.setGrantablePrivileges(orgId, null));
        assertTrue(privileges.check(PrivilegeCommands.EMAIL_ADMIN, orgId, emailer), "allowed again");
    }

    /**
     * An organization that cannot be READ is not "no organization": the grant is out of effect until the store
     * answers again, where a scope that names no organization at all stays in effect.
     */
    @Test
    public void aFailedReadOfTheOrganizationTakesTheGrantOutOfEffect() {
        final String orgId = UUID.randomUUID().toString();
        assertNull(PrivilegeRules.ownerOf(PrivilegeCommands.PEOPLE_ADMIN, orgId), "no such organization: none");
        final Organization unreadable = PrivilegeRules.ownerOf(PrivilegeCommands.PEOPLE_ADMIN, orgId,
                PrivilegeRulesTest::storeDown);
        assertFalse(unreadable.mayGrant(PrivilegeCommands.PEOPLE_ADMIN), "it offers nothing");
        assertFalse(unreadable.mayGrant(PrivilegeCommands.TRIP_MGR));
    }

    private static java.util.Optional<Organization> storeDown(final Organization.Id id) {
        throw new IllegalStateException("store down");
    }

    @Test
    public void onlyAnOrganizationThatIsThereAndSaysNoTakesAGrantOutOfEffect() {
        final String nowhere = UUID.randomUUID().toString();
        assertFalse(PrivilegeRules.inert(PrivilegeCommands.CONFIG_ADMIN, null), "a site-wide grant has no list");
        assertFalse(PrivilegeRules.inert(PrivilegeCommands.LODGING_ADMIN, " "), "nor the site-wide form of a base");
        assertFalse(PrivilegeRules.inert(PrivilegeCommands.TRIP_MGR, nowhere), "a trip nobody can read");
        assertFalse(PrivilegeRules.inert(PrivilegeCommands.PEOPLE_ADMIN, nowhere), "an organization nobody can read");
        assertFalse(PrivilegeRules.inert(PrivilegeCommands.PEOPLE_ADMIN, "not-an-id"));
        assertFalse(PrivilegeRules.inert(PrivilegeCommands.ACCOMMODATION_ADMIN, nowhere), "a hotel's grant");
        assertFalse(PrivilegeRules.inert(null, nowhere));
        assertNull(PrivilegeRules.ownerOf(PrivilegeCommands.TRIP_MGR, null));
        final Organization org = TenancyFixtures.org("Inert owner");
        final Trip trip = TenancyFixtures.tripOwnedBy(org);
        assertEquals(PrivilegeRules.ownerOf(PrivilegeCommands.TRIP_MGR, trip.getId()).getId(), org.getId());
        assertEquals(PrivilegeRules.ownerOf(PrivilegeCommands.EDITOR, org.getId().getValue()).getId(), org.getId());
        assertFalse(privileges.check(null, null, Person.Id.newInstance()));
        assertFalse(privileges.holds(PrivilegeCommands.TRIP_MGR, trip.getId(), null));
        assertFalse(privileges.holds(null, trip.getId(), Person.Id.newInstance()));
    }
}
