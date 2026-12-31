package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * The trip pickers ({@code admin/batchTx.xhtml}'s Trip menu, {@code admin/editTripPrivs.xhtml}, the trip filter of
 * {@code WEB-INF/selectPeople.xhtml}): which trips they offer whom, and that the trip a picker was opened for stays
 * a choice past the recent cap. Organization is the tenancy boundary and a picker is a read path, so a trip's
 * Finance Admin is offered the trips they hold the privilege on, never the rest of the site.
 */
public class TripPickersTest {

    private static final SiteContext SHARED = SiteContext.shared("localhost");
    private static final String FIN_ADMIN = PrivilegeCommands.TRIP_FIN_ADMIN;

    /** A CFPW trip whose Finance Admin is {@link #finAdmin}. */
    private Trip ownTrip;
    /** Another sharing tenant's trip, reachable on the shared site: what the Finance Admin must never see. */
    private Trip otherOrgTrip;
    private Person.Id finAdmin;
    private Person.Id traveler;

    @BeforeClass
    public void init() throws IOException {
        DAO.getInstance();
        FakeData.addFakeData();
        final Organization other = Organization.builder().name("Picker other org " + RandomData.genAlpha(6)).build();
        Assert.assertTrue(DAO.getInstance().saveOrganization(other));
        // Saved: a person's own trips are read from their organizations, which a bare id has none of.
        traveler = org.paulsens.trip.util.TestPeople.savedPerson("picker").getId();
        ownTrip = saveTrip("Picker own trip", FakeData.CFPW_ORG_ID, 2098);
        otherOrgTrip = saveTrip("Picker other trip", other.getId().getValue(), 2099);
        finAdmin = Person.Id.newInstance();
        final PrivilegeCommands priv = new PrivilegeCommands();
        Assert.assertTrue(priv.savePrivilege(priv.getOrCreate(FIN_ADMIN, ownTrip.getId(), FIN_ADMIN)
                .withNewPerson(finAdmin)));
    }

    private Trip saveTrip(final String title, final String orgId, final int year) throws IOException {
        final Trip trip = Trip.builder().title(title + " " + RandomData.genAlpha(6))
                .startDate(LocalDateTime.of(year, 1, 1, 9, 0))
                .endDate(LocalDateTime.of(year, 1, 2, 17, 0))
                .people(new ArrayList<>(List.of(traveler)))
                .build();
        trip.setOrgId(orgId);
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    private static TripCommands as(final Caller caller) {
        return new TripCommands(() -> null, () -> caller);
    }

    private static List<String> ids(final List<Trip> found) {
        return found.stream().map(Trip::getId).toList();
    }

    @Test
    public void aSiteAdminIsOfferedEveryTripTheSiteReaches() throws Exception {
        final TripCommands admin = as(TestCallers.siteAdmin());
        final List<String> offered = ids(onSite(SHARED, () -> admin.getRecentTripsFor(FIN_ADMIN, 0)));
        Assert.assertTrue(offered.contains(ownTrip.getId()));
        Assert.assertTrue(offered.contains(otherOrgTrip.getId()), "the other tenant's trip is on the shared site");
        Assert.assertEquals(offered, ids(onSite(SHARED, () -> admin.getRecentTrips(0))), "the whole site, unfiltered");
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getRecentTripsFor(null, 0))), offered,
                "a site admin's list does not depend on the page's privilege");
        Assert.assertFalse(ids(onSite(SHARED, () -> admin.getRecentTripsFor(FIN_ADMIN, 0)))
                .contains(FakeData.ACME_TRIP_ID), "and the site gate still holds: a hosted org's trip stays off");
    }

    @Test
    public void aTripFinanceAdminIsOfferedOnlyTheTripsTheyHoldItOn() throws Exception {
        final TripCommands mine = as(TestCallers.person(finAdmin));
        Assert.assertEquals(ids(onSite(SHARED, () -> mine.getRecentTripsFor(FIN_ADMIN, 0))), List.of(ownTrip.getId()),
                "one trip's Finance Admin sees that trip, and no other tenant's");
        Assert.assertEquals(ids(onSite(SHARED, () -> mine.getRecentTripsWith(FIN_ADMIN, 0, otherOrgTrip.getId()))),
                List.of(ownTrip.getId()), "a pinned id the caller does not hold adds nothing");
        // The privilege is the page's: holding tripFinAdmin is no key to a picker gated by another one.
        Assert.assertEquals(onSite(SHARED, () -> mine.getRecentTripsFor(PrivilegeCommands.TRIP_MGR, 0)), List.of());
        Assert.assertEquals(onSite(SHARED, () -> mine.getRecentTripsFor(null, 0)), List.of(), "no privilege, no trips");
        Assert.assertEquals(onSite(SHARED, () -> mine.getRecentTripsFor("noSuchPrivilege", 0)), List.of());
        Assert.assertEquals(onSite(SHARED, () -> mine.getRecentTripsFor(PrivilegeCommands.CONFIG_ADMIN, 0)),
                List.of(), "a site-wide base offers nothing");

        final TripCommands nobody = as(TestCallers.person(Person.Id.newInstance()));
        Assert.assertEquals(onSite(SHARED, () -> nobody.getRecentTripsFor(FIN_ADMIN, 0)), List.of());
    }

    @Test
    public void aPickedTripLoadsOnlyWhenTheCallerMayPickIt() throws Exception {
        final TripCommands mine = as(TestCallers.person(finAdmin));
        final Trip own = onSite(SHARED, () -> mine.getPickableTrip(FIN_ADMIN, ownTrip.getId()));
        Assert.assertEquals(own.getId(), ownTrip.getId());
        Assert.assertEquals(own.getPeople(), List.of(traveler));

        // The batch editor's ajax loads the picked trip's roster through this: another tenant's comes back blank.
        final Trip other = onSite(SHARED, () -> mine.getPickableTrip(FIN_ADMIN, otherOrgTrip.getId()));
        Assert.assertNotEquals(other.getId(), otherOrgTrip.getId());
        Assert.assertNull(other.getTitle());
        Assert.assertEquals(other.getPeople(), List.of(), "no roster of a trip the caller may not pick");
        Assert.assertEquals(other.getTripEvents(), List.of());
        Assert.assertNull(onSite(SHARED, () -> mine.getPickableTrip(FIN_ADMIN, "none")).getTitle());

        final TripCommands admin = as(TestCallers.siteAdmin());
        Assert.assertEquals(onSite(SHARED, () -> admin.getPickableTrip(FIN_ADMIN, otherOrgTrip.getId())).getId(),
                otherOrgTrip.getId());
        Assert.assertNull(onSite(SHARED, () -> admin.getPickableTrip(FIN_ADMIN, FakeData.ACME_TRIP_ID)).getTitle(),
                "out of site is blank for a site admin too");
    }

    @Test
    public void noSiteWidePrivilegeIsOfferedTheSitesTrips() throws Exception {
        // The privilege editors, the one page family whose picker listed every trip for a privilege, are a
        // site admin's alone. A holder of a site-wide row, a leftover Privilege Admin row included, is offered
        // only the trips whose role they hold: none.
        for (final String name : List.of(PrivilegeCommands.CONFIG_ADMIN, PrivilegeCommands.CHAT_ADMIN,
                "privilegeAdmin")) {
            final Person.Id holder = TestCallers.grant(name, null);
            final TripCommands global = as(TestCallers.person(holder));
            Assert.assertEquals(onSite(SHARED, () -> global.getRecentTripsFor(name, 0)), List.of(), name);
            Assert.assertEquals(onSite(SHARED, () -> global.getRecentTripsFor(FIN_ADMIN, 0)), List.of(), name);
            Assert.assertNull(onSite(SHARED, () -> global.getPickableTrip(name, ownTrip.getId())).getTitle(),
                    name + ": and a picked trip comes back blank");
        }
        final TripCommands admin = as(TestCallers.siteAdmin());
        final List<String> offered = ids(onSite(SHARED, () -> admin.getRecentTripsFor(null, 0)));
        Assert.assertTrue(offered.contains(otherOrgTrip.getId()) && offered.contains(ownTrip.getId()),
                "a site admin, whose page passes no privilege, is offered what the site reaches");
    }

    @Test
    public void aTripPickerListsTheTripItWasOpenedForEvenPastTheRecentCap() throws Exception {
        // The group transaction editor opened for a trip older than its menu's recent cap: without the trip
        // among the choices the menu posted its first option ("none") and the group was saved with no trip.
        final Trip old = Trip.builder().title("Picker trip " + RandomData.genAlpha(6))
                .startDate(LocalDateTime.of(2001, 1, 1, 9, 0))
                .endDate(LocalDateTime.of(2001, 1, 2, 17, 0))
                .build();
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(old)));
        final String oldId = old.getId();
        final TripCommands admin = as(TestCallers.siteAdmin());
        final List<String> recent = ids(onSite(SHARED, () -> admin.getRecentTripsFor(FIN_ADMIN, 1)));
        Assert.assertFalse(recent.contains(oldId), "precondition: the 2001 trip is not the most recent one");

        final List<String> choices = ids(onSite(SHARED, () -> admin.getRecentTripsWith(FIN_ADMIN, 1, oldId)));
        Assert.assertEquals(choices.getFirst(), oldId, "the trip the picker was opened for comes first");
        Assert.assertEquals(choices.subList(1, choices.size()), recent, "then the recent trips, unchanged");

        // Already listed, an unknown id, or a trip this site does not reach: just the recent.
        final List<String> all = ids(onSite(SHARED, () -> admin.getRecentTripsFor(FIN_ADMIN, 0)));
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getRecentTripsWith(FIN_ADMIN, 0, oldId))), all,
                "no duplicate");
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getRecentTripsWith(FIN_ADMIN, 1, "no-such-trip"))),
                recent);
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getRecentTripsWith(FIN_ADMIN, 1, FakeData.ACME_TRIP_ID))),
                recent, "a hosted org's trip is never offered on the shared site");
    }

    @Test
    public void aTripFinanceAdminKeepsTheTripTheEditorWasOpenedForPastTheRecentCap() throws Exception {
        // The same past-the-cap pin for a caller who is not a site admin: a trip's Finance Admin opening the
        // group editor for an old trip they hold the role on. Narrowing the pin to site admins would leave
        // their menu on "none", and Save would drop the group's trip binding.
        final Trip old = saveTrip("Picker old trip", FakeData.CFPW_ORG_ID, 2001);
        final String oldId = old.getId();
        final Person.Id oldTripFinAdmin = Person.Id.newInstance();
        final PrivilegeCommands priv = new PrivilegeCommands();
        Assert.assertTrue(priv.savePrivilege(priv.getOrCreate(FIN_ADMIN, oldId, FIN_ADMIN)
                .withNewPerson(oldTripFinAdmin)));

        final TripCommands theirs = as(TestCallers.person(oldTripFinAdmin));
        final List<String> recent = ids(onSite(SHARED, () -> theirs.getRecentTripsFor(FIN_ADMIN, 1)));
        Assert.assertFalse(recent.contains(oldId), "precondition: the recent 1 does not reach the 2001 trip");

        final List<String> choices = ids(onSite(SHARED, () -> theirs.getRecentTripsWith(FIN_ADMIN, 1, oldId)));
        Assert.assertEquals(choices.getFirst(), oldId, "the trip the editor was opened for comes first");
        Assert.assertEquals(choices.subList(1, choices.size()), recent, "then their recent trips, unchanged");
    }

    @Test
    public void noTripAtAllCostsNoLookup() throws Exception {
        // The editor's menu holds "none" once a group has no trip, and every render and every validation of
        // the menu asks again: a lookup of a key that cannot exist is an uncached DynamoDB miss each time.
        final AtomicInteger lookups = new AtomicInteger();
        final TripCommands counting = new TripCommands(() -> null, TestCallers::siteAdmin) {
            @Override
            public Trip getTrip(final String id) {
                lookups.incrementAndGet();
                return super.getTrip(id);
            }
        };
        final List<String> recent = ids(onSite(SHARED, () -> counting.getRecentTripsFor(FIN_ADMIN, 1)));
        for (final String none : new String[] {null, "", " ", "none"}) {
            Assert.assertEquals(ids(onSite(SHARED, () -> counting.getRecentTripsWith(FIN_ADMIN, 1, none))), recent);
            Assert.assertNull(onSite(SHARED, () -> counting.getPickableTrip(FIN_ADMIN, none)).getTitle());
        }
        Assert.assertEquals(lookups.get(), 0, "no trip, no lookup");
    }

    @Test
    public void aPersonsTripMenuPinsTheTripTheirRowWasOpenedOn() throws Exception {
        // The single-person transaction editor: the person's own trips, plus the trip a row is already on when
        // they have left its roster (a withdrawn traveler's payment stays on that trip's books).
        final Trip left = Trip.builder().title("Picker left trip " + RandomData.genAlpha(6))
                .startDate(LocalDateTime.of(2001, 2, 1, 9, 0))
                .endDate(LocalDateTime.of(2001, 2, 2, 17, 0))
                .build();
        left.setOrgId(FakeData.CFPW_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(left)));
        final TripCommands admin = as(TestCallers.siteAdmin());
        final List<String> own = ids(onSite(SHARED, () -> admin.getTripsForUser(traveler)));
        Assert.assertTrue(own.contains(ownTrip.getId()));
        Assert.assertFalse(own.contains(left.getId()), "precondition: the traveler is not on that roster");

        final List<String> pinned =
                ids(onSite(SHARED, () -> admin.getTripsForUserWith(traveler, FIN_ADMIN, left.getId())));
        Assert.assertEquals(pinned.getFirst(), left.getId(), "the trip the row is on comes first");
        Assert.assertEquals(pinned.subList(1, pinned.size()), own, "then the person's trips, unchanged");
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getTripsForUserWith(traveler, FIN_ADMIN, ownTrip.getId()))),
                own, "a trip already listed is not listed twice");
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getTripsForUserWith(traveler, FIN_ADMIN, ""))), own);
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getTripsForUserWith(traveler, FIN_ADMIN, "none"))), own);
        Assert.assertEquals(ids(onSite(SHARED, () -> admin.getTripsForUserWith(null, FIN_ADMIN, left.getId()))),
                List.of(left.getId()), "nobody (a new row before its person resolves): only the pinned trip");
        // The pin follows the picker's own rule: someone who may not pick the trip is not handed it.
        final TripCommands stranger = as(TestCallers.person(finAdmin));
        Assert.assertFalse(ids(onSite(SHARED, () -> stranger.getTripsForUserWith(traveler, FIN_ADMIN, left.getId())))
                .contains(left.getId()));
    }

    @Test
    public void aTripMenuKnowsWhetherItListsItsValue() {
        // What hides the menu's "Choose a trip" row: only a value that is really among the items.
        final TripCommands trips = as(TestCallers.siteAdmin());
        final List<Trip> options = List.of(ownTrip, otherOrgTrip);
        Assert.assertTrue(trips.listsTrip(options, ownTrip.getId()));
        Assert.assertFalse(trips.listsTrip(options, "no-such-trip"), "an omitted trip keeps the placeholder");
        Assert.assertFalse(trips.listsTrip(options, null));
        Assert.assertFalse(trips.listsTrip(options, ""));
        Assert.assertFalse(trips.listsTrip(options, "none"));
        Assert.assertFalse(trips.listsTrip(List.of(), ownTrip.getId()));
        Assert.assertFalse(trips.listsTrip(null, ownTrip.getId()), "a page whose items did not resolve");
    }
}
