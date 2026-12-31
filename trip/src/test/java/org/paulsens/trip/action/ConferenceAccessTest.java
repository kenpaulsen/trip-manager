package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Who may create a conference (docs/conference.md, "Access"): a separately sold feature. A site administrator
 * turns Conferences on for the organization, a member holds {@code addConference}; org admins are NOT implied;
 * turning the feature off takes effect at once; and a trip editor can neither make a trip a conference nor
 * unmake one.
 */
public class ConferenceAccessTest {
    private Organization org;
    private Person.Id admin;
    private Person.Id holder;

    @BeforeMethod
    public void seed() throws IOException {
        admin = Person.Id.newInstance();
        holder = Person.Id.newInstance();
        org = new Organization(null, "Conference Access " + admin.getValue(), null, null, List.of(admin), null,
                null, 0L);
        assertTrue(DAO.getInstance().saveOrganization(org));
        assertTrue(features().setConferences(orgId(), true), "test setup: a site administrator turned it on");
        final PrivilegeCommands privileges = new PrivilegeCommands();
        assertTrue(privileges.savePrivilege(privileges.getOrCreate(PrivilegeCommands.ADD_CONFERENCE, orgId(),
                "test").withNewPerson(holder), AuditActor.system()));
    }

    @Test
    public void aMemberHoldingTheGrantMayAndAnOrgAdminMayNot() {
        assertTrue(orgs(holder).canCreateConferenceFor(orgId()));
        assertFalse(orgs(admin).canCreateConferenceFor(orgId()), "org admins are not implied");
        assertFalse(orgs(admin).canCreateTripFor(orgId()), "nor are trips: that takes Trip Creator");
        assertFalse(orgs(holder).canCreateTripFor(orgId()), "and the conference grant is not a trip grant");
        assertTrue(orgs(holder).canViewOrgTrips(orgId()), "the New Conference button lives on that page");
        assertTrue(siteAdmin().canCreateConferenceFor(orgId()));
        assertFalse(orgs(holder).canCreateConferenceFor(null));
        assertFalse(orgs(holder).canCreateConferenceFor(Person.Id.newInstance().getValue()), "an unknown org");
        assertTrue(PrivilegeCommands.ORG_SCOPED_BASES.contains(PrivilegeCommands.ADD_CONFERENCE));
    }

    @Test
    public void theFeatureIsASiteAdministratorsSwitchAndTurningItOffTakesEffectAtOnce() {
        final PrivilegeCommands privileges = new PrivilegeCommands();
        assertTrue(features().conferencesOn(orgId()));
        assertTrue(features().setConferences(orgId(), false));
        assertFalse(features().conferencesOn(orgId()));
        assertFalse(orgs(holder).canCreateConferenceFor(orgId()), "the grant stands, the offer does not");
        assertTrue(privileges.holds(PrivilegeCommands.ADD_CONFERENCE, orgId(), holder), "held");
        assertFalse(privileges.check(PrivilegeCommands.ADD_CONFERENCE, orgId(), holder), "and inert");
        assertFalse(siteAdmin().grantOrgPrivilege(orgId(), holder, PrivilegeCommands.ADD_CONFERENCE),
                "nobody grants it while it is off, a site administrator included");
        final OrgCommands.OrgPrivilegeRow offRow = siteAdmin().orgPrivilegeRows(orgId()).stream()
                .filter(row -> PrivilegeCommands.ADD_CONFERENCE.equals(row.base())).findFirst().orElseThrow();
        assertTrue(offRow.inert() && offRow.holders().size() == 1,
                "the add-on is off and its holder is still listed, marked as holding it to no effect");
        assertFalse(siteAdmin().allGrantableBases().contains(PrivilegeCommands.ADD_CONFERENCE),
                "no allow-list box decides it");
        assertTrue(siteAdmin().setGrantablePrivileges(orgId(), null), "and never restricted does not offer it");
        assertFalse(orgs(holder).canCreateConferenceFor(orgId()));

        final OrgFeatures asOrgAdmin = new OrgFeatures(
                () -> new Caller(admin, false, AuditActor.system(), new PrivilegeCommands()));
        assertFalse(asOrgAdmin.setConferences(orgId(), true), "the organization's own admin cannot turn it on");
        assertFalse(features().setConferences(null, true));
        assertFalse(features().setConferences(Person.Id.newInstance().getValue(), true), "an unknown org");
        assertFalse(features().conferencesOn(null));

        assertTrue(features().setConferences(orgId(), true));
        assertTrue(features().setConferences(orgId(), true), "already on: nothing to write");
        // On: the organization's own admin grants it to a member through the People page's path, and it is offered.
        final Person member = TenancyFixtures.savedPerson("conf-member");
        TenancyFixtures.addMember(TenancyFixtures.reread(org), member);
        assertTrue(orgs(admin).addableOrgPrivs(orgId(), member.getId()).stream()
                .anyMatch(def -> PrivilegeCommands.ADD_CONFERENCE.equals(def.get("base"))), "offered while on");
        assertTrue(orgs(admin).grantOrgPrivilege(orgId(), member.getId(), PrivilegeCommands.ADD_CONFERENCE));
        final Organization other = TenancyFixtures.org("Conf other");
        assertTrue(orgs(member.getId()).canCreateConferenceFor(orgId()));
        // Before the add-on is turned off, or a box unticked, the page asks: who holds what would stop.
        final AllowListImpact impact = new AllowListImpact(TestCallers::siteAdmin);
        assertEquals(impact.ofConferencesOff(orgId()), "Conference Creator (2)");
        assertTrue(impact.any(impact.ofConferencesOff(orgId())));
        assertFalse(impact.any(impact.ofConferencesOff(other.getId().getValue())), "off there, nobody holds it");
        assertFalse(impact.any(null));
        final Trip trip = TenancyFixtures.tripOwnedBy(TenancyFixtures.reread(org));
        TestCallers.grant(PrivilegeCommands.TRIP_MGR, trip.getId());
        final List<String> allButManager = PrivilegeCommands.ALLOW_LIST_BASES.stream()
                .filter(base -> !PrivilegeCommands.TRIP_MGR.equals(base)).toList();
        assertEquals(impact.ofUnticking(orgId(), allButManager), "Trip Manager (1)");
        assertEquals(impact.ofUnticking(orgId(), PrivilegeCommands.ALLOW_LIST_BASES), "", "nothing unticked");
        assertEquals(impact.ofUnticking(other.getId().getValue(), List.of()), "", "nobody holds anything there");
        assertEquals(impact.ofUnticking(null, List.of()), "");
        assertEquals(impact.ofUnticking(orgId(), null), "", "no list posted, nothing to compare");
        assertEquals(impact.ofUnticking(" ", List.of()), "");
        assertEquals(impact.ofConferencesOff("no-such-organization"), "", "an id that names nothing");
        assertTrue(new AllowListImpact().any("Trip Manager (1)"), "the page's own bean answers alike");
        assertEquals(impact.ofUnticking(orgId(), null), "");
        assertFalse(orgs(member.getId()).canCreateConferenceFor(other.getId().getValue()),
                "a Conference Creator of one organization creates none for another");
        assertTrue(orgs(holder).canCreateConferenceFor(orgId()), "on again: the same grant works again");
    }

    private static OrgFeatures features() {
        return new OrgFeatures(() -> new Caller(Person.Id.newInstance(), true, AuditActor.system(),
                new PrivilegeCommands()));
    }

    @Test
    public void aNewTripOfEachKindHasItsOwnGate() {
        final Trip conference = trips(holder).createTripFor(orgId(), "conference");
        assertNotNull(conference);
        assertEquals(conference.getKind(), TripKind.CONFERENCE);
        assertNull(trips(holder).createTripFor(orgId(), null), "no trip grant");
        assertNull(trips(admin).createTripFor(orgId(), "CONFERENCE"), "no conference grant");
        assertNull(trips(admin).createTripFor(orgId()), "an admin creates no trip by being one");
        final Person.Id creator = TestCallers.grant(PrivilegeCommands.ADD_TRIP, orgId());
        assertEquals(trips(creator).createTripFor(orgId()).getKind(), TripKind.PILGRIMAGE);
        assertTrue(trips(holder).canCreate(orgId(), "CONFERENCE"));
        assertFalse(trips(holder).canCreate(orgId(), "PILGRIMAGE"));
    }

    @Test
    public void onlyTheGrantMakesOrUnmakesAConference() throws IOException {
        final Trip trip = Trip.builder().title("Access " + orgId()).orgId(orgId())
                .startDate(LocalDateTime.now().plusDays(90)).endDate(LocalDateTime.now().plusDays(92)).build();
        assertTrue(DAO.getInstance().saveTrip(trip));
        assertEquals(trips(admin).tripKindsFor(trip), List.of(TripKind.PILGRIMAGE), "the editor sees its kind only");
        assertEquals(trips(holder).tripKindsFor(trip), List.of(TripKind.values()));
        assertFalse(trips(admin).canChooseKind(trip), "no grant: the editor leaves the Kind row out");
        assertTrue(trips(holder).canChooseKind(trip));
        assertFalse(trips(holder).canChooseKind(null));

        trip.setKind(TripKind.CONFERENCE);
        assertFalse(trips(admin).saveTrip(trip, orgs(admin)), "an org admin may not make one");
        assertEquals(stored(trip).getKind(), TripKind.PILGRIMAGE, "nothing was written");
        assertTrue(trips(holder).saveTrip(trip, orgs(holder)));
        assertEquals(stored(trip).getKind(), TripKind.CONFERENCE);

        trip.setTitle("Renamed by its editor");
        assertTrue(trips(admin).saveTrip(trip, orgs(admin)), "editing a conference needs no grant");
        trip.setKind(TripKind.PILGRIMAGE);
        assertFalse(trips(admin).saveTrip(trip, orgs(admin)), "nor may an editor unmake one");
        assertTrue(trips(admin).saveTrip(trip, siteAdmin()), "a site admin may");
    }

    /**
     * With the add-on OFF (how an organization stands whose conferences a site administrator makes): the site
     * administrator still creates one, makes a trip one and back, and the conferences it has go on being edited
     * by their staff. Only the Conference Creator grant stops.
     */
    @Test
    public void withTheAddOnOffASiteAdministratorStillMakesConferencesAndTheirStaffStillEditThem()
            throws IOException {
        final Trip existing = Trip.builder().title("Standing " + orgId()).orgId(orgId())
                .startDate(LocalDateTime.now().plusDays(90)).endDate(LocalDateTime.now().plusDays(92)).build();
        existing.setKind(TripKind.CONFERENCE);
        assertTrue(DAO.getInstance().saveTrip(existing));
        assertTrue(features().setConferences(orgId(), false));
        final TripCommands asSiteAdmin = new TripCommands(ConferenceAccessTest::siteAdmin);

        assertFalse(trips(holder).canCreate(orgId(), "CONFERENCE"), "the grant is out of effect");
        assertNull(trips(holder).createTripFor(orgId(), "conference"));
        assertTrue(asSiteAdmin.canCreate(orgId(), "CONFERENCE"));
        assertEquals(asSiteAdmin.createTripFor(orgId(), "conference").getKind(), TripKind.CONFERENCE);
        assertTrue(asSiteAdmin.canChooseKind(existing), "the Kind row is theirs");

        existing.setTitle("Renamed by its editor");
        assertTrue(trips(admin).saveTrip(existing, orgs(admin)), "its staff edit it as before");
        assertEquals(stored(existing).getKind(), TripKind.CONFERENCE);
        assertTrue(stored(existing).isConference());

        existing.setKind(TripKind.PILGRIMAGE);
        assertFalse(trips(holder).saveTrip(existing, orgs(holder)), "the former creator may not unmake one");
        assertTrue(asSiteAdmin.saveTrip(existing, siteAdmin()), "a site admin turns it into a trip");
        assertEquals(stored(existing).getKind(), TripKind.PILGRIMAGE);
        existing.setKind(TripKind.CONFERENCE);
        assertTrue(asSiteAdmin.saveTrip(existing, siteAdmin()), "and back");
        assertEquals(stored(existing).getKind(), TripKind.CONFERENCE);
    }

    private String orgId() {
        return org.getId().getValue();
    }

    private static Trip stored(final Trip trip) {
        return DAO.getInstance().getTrip(trip.getId(), Cached.NO).orElseThrow();
    }

    private static OrgCommands orgs(final Person.Id who) {
        return new OrgCommands(() -> new Caller(who, false, AuditActor.system(), new PrivilegeCommands()));
    }

    private static OrgCommands siteAdmin() {
        return new OrgCommands(() -> new Caller(Person.Id.newInstance(), true, AuditActor.system(),
                new PrivilegeCommands()));
    }

    private static TripCommands trips(final Person.Id who) {
        return new TripCommands(() -> orgs(who));
    }
}
