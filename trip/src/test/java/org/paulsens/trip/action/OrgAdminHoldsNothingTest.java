package org.paulsens.trip.action;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.config.OrgSettingsTabs;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * An organization's admin holds nothing by being one ({@code docs/org-admin.md}, "What an org admin holds"). Each
 * gate a privilege opens is asked here of the same cast, with REAL grants: the organization's admin who holds no
 * privilege is refused, a member holding the privilege passes, and somebody who is the admin of ANOTHER
 * organization and holds every one of these privileges there is refused. Then the other half: what an admin
 * keeps, which another organization's admin does not have here.
 */
public class OrgAdminHoldsNothingTest {

    /** One gate: the privilege that opens it, and the question asked of a caller. */
    private record Gate(String name, String base, Predicate<Caller> asks) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final List<String> ORG_BASES = List.of(PrivilegeCommands.WEBDEV, PrivilegeCommands.EDITOR,
            PrivilegeCommands.EMAIL_ADMIN, PrivilegeCommands.DOC_ADMIN, PrivilegeCommands.PAYMENTS_ADMIN,
            PrivilegeCommands.ADD_TRIP, PrivilegeCommands.LODGING_ADMIN, PrivilegeCommands.PEOPLE_ADMIN,
            PrivilegeCommands.VIEW_FINANCES);
    private static final List<String> TRIP_BASES = List.of(PrivilegeCommands.TRIP_MGR,
            PrivilegeCommands.TRIP_FIN_ADMIN);

    private Organization org;
    private String orgId;
    private Trip trip;
    private Person bareAdmin;
    private Person elsewhere;
    private Person member;

    @BeforeClass
    public void cast() {
        DAO.getInstance();
        bareAdmin = TenancyFixtures.savedPerson("bare-admin");
        org = TenancyFixtures.orgWithAdmin(bareAdmin);
        orgId = org.getId().getValue();
        trip = TenancyFixtures.tripOwnedBy(org);
        member = TenancyFixtures.savedPerson("member");
        TenancyFixtures.addMember(org, member);
        elsewhere = TenancyFixtures.savedPerson("elsewhere");
        final Organization other = TenancyFixtures.orgWithAdmin(elsewhere, ORG_BASES.toArray(String[]::new));
        final Trip theirs = TenancyFixtures.tripOwnedBy(other);
        for (final String role : TRIP_BASES) {
            TenancyFixtures.tripRole(theirs, elsewhere, role);
        }
    }

    private static OrgCommands orgs(final Caller caller) {
        return new OrgCommands(() -> caller);
    }

    private static TripCommands trips(final Caller caller) {
        return new TripCommands(() -> orgs(caller), () -> caller);
    }

    private static OrgSiteRoles siteRoles(final Caller caller) {
        final OrgSiteRoles roles = new OrgSiteRoles();
        roles.setCallerSource(() -> caller);
        roles.setOrgs(orgs(caller));
        return roles;
    }

    @DataProvider
    public Object[][] gates() {
        return new Object[][] {
            {new Gate("the site's settings", PrivilegeCommands.WEBDEV,
                    who -> OrgSaveScope.SITE_CONFIG.allows(orgs(who), orgId))},
            {new Gate("the Editable Pages", PrivilegeCommands.EDITOR,
                    who -> OrgSaveScope.SITE_PAGES.allows(orgs(who), orgId))},
            {new Gate("the pages door", PrivilegeCommands.EDITOR, who -> siteRoles(who).canEditSitePages(orgId))},
            {new Gate("the settings door of a web dev", PrivilegeCommands.WEBDEV,
                    who -> siteRoles(who).canConfigureSite(orgId))},
            {new Gate("the media library", PrivilegeCommands.EDITOR,
                    who -> !OrgSet.one(orgId, who, OrgSet.Need.MEDIA).isEmpty())},
            {new Gate("the documents library", PrivilegeCommands.DOC_ADMIN,
                    who -> siteRoles(who).canManageDocuments(orgId))},
            {new Gate("the documents' commands", PrivilegeCommands.DOC_ADMIN,
                    who -> new WaiverCommands(() -> who).canManage(orgId))},
            {new Gate("a member's record", PrivilegeCommands.PEOPLE_ADMIN,
                    who -> orgs(who).canAdminPerson(member.getId()))},
            {new Gate("the documents' trips", PrivilegeCommands.DOC_ADMIN,
                    who -> !OrgSet.one(orgId, who, OrgSet.Need.DOCUMENTS).isEmpty())},
            {new Gate("the sending address", PrivilegeCommands.EMAIL_ADMIN,
                    who -> new OrgSendingAddress().mayChoose(orgs(who), orgId))},
            {new Gate("Org Messages", PrivilegeCommands.EMAIL_ADMIN,
                    who -> new OrgMessageCommands(() -> who).canManage(orgId))},
            {new Gate("the delivery problems", PrivilegeCommands.EMAIL_ADMIN,
                    who -> new MailProblemCommands(() -> who).mayList(orgId))},
            {new Gate("payment processors", PrivilegeCommands.PAYMENTS_ADMIN,
                    who -> new ProcessorSetupCommands(() -> who).mayManage(orgId))},
            {new Gate("creating a trip", PrivilegeCommands.ADD_TRIP, who -> orgs(who).canCreateTripFor(orgId))},
            {new Gate("lodging contacts", PrivilegeCommands.LODGING_ADMIN,
                    who -> orgs(who).canAddLodgingContact(orgId))},
            {new Gate("the people's records", PrivilegeCommands.PEOPLE_ADMIN,
                    who -> PeopleReach.of(orgs(who)).admits(orgId))},
            {new Gate("the people's balances", PrivilegeCommands.VIEW_FINANCES,
                    who -> PeopleReach.ofMoney(orgs(who)).admits(orgId))},
            {new Gate("the trip's rows", PrivilegeCommands.TRIP_MGR, who -> TripEditorDoor.mayEditTrip(who, trip))},
            {new Gate("the stylesheet of the trip's page", PrivilegeCommands.TRIP_MGR,
                    who -> new PageStylesheets(() -> who).mayChoose(OrgPageBootstrap.tripPageKey(trip.getId())))},
            {new Gate("the trip's messages", PrivilegeCommands.TRIP_MGR,
                    who -> new ReminderGate(() -> who, () -> trips(who)).canManage(trip.getId()))},
            {new Gate("the spend categories", PrivilegeCommands.TRIP_FIN_ADMIN,
                    who -> new SpendCategoryCommands(() -> who).canEdit(trip.getId()))},
        };
    }

    /** A member of the organization who holds exactly this privilege: on the trip for a trip role. */
    private Person holderOf(final String base) {
        final Person holder = TenancyFixtures.savedPerson("holder");
        TenancyFixtures.addMember(org, holder);
        if (TRIP_BASES.contains(base)) {
            TenancyFixtures.tripRole(trip, holder, base);
        } else {
            TenancyFixtures.grant(org, holder, base);
        }
        return holder;
    }

    @Test(dataProvider = "gates")
    public void aGrantOpensItAndBeingTheAdminDoesNot(final Gate gate) {
        assertFalse(gate.asks().test(TenancyFixtures.callerFor(bareAdmin)),
                gate + ": the organization's admin, holding no " + gate.base());
        assertTrue(gate.asks().test(TenancyFixtures.callerFor(holderOf(gate.base()))),
                gate + ": a member holding " + gate.base());
        assertFalse(gate.asks().test(TenancyFixtures.callerFor(elsewhere)),
                gate + ": another organization's admin, holding " + gate.base() + " there");
        assertTrue(gate.asks().test(TestCallers.siteAdmin()), gate + ": a site administrator");
    }

    @DataProvider
    public Object[][] kept() {
        return new Object[][] {
            {new Gate("managing the organization", null, who -> orgs(who).canManageOrg(orgId))},
            {new Gate("the dashboard", null, who -> orgs(who).canViewOrgHub(orgId))},
            {new Gate("the Trips page", null, who -> orgs(who).canViewOrgTrips(orgId))},
            {new Gate("the People page", null, who -> orgs(who).canViewOrgPeople(orgId))},
            {new Gate("membership", null, who -> orgs(who).canManageMembers(orgId))},
            {new Gate("the Shared sites box", null, who -> OrgSaveScope.SHARED_SITES.allows(orgs(who), orgId))},
            {new Gate("the trip partners", null, who -> OrgSaveScope.TRIP_PARTNERS.allows(orgs(who), orgId))},
            {new Gate("the trip editor's door", null, who -> TripEditorDoor.mayOpen(who, trip))},
            {new Gate("moving the trip", null, who -> TripEditorDoor.mayMove(who, trip))},
        };
    }

    @Test(dataProvider = "kept")
    public void whatAnAdminKeepsIsTheirOwnOrganizationsOnly(final Gate gate) {
        assertTrue(gate.asks().test(TenancyFixtures.callerFor(bareAdmin)), gate + ": the organization's admin");
        assertFalse(gate.asks().test(TenancyFixtures.callerFor(elsewhere)),
                gate + ": another organization's admin, whatever they hold there");
        assertFalse(gate.asks().test(TenancyFixtures.callerFor(TenancyFixtures.savedPerson("nobody"))),
                gate + ": a stranger");
    }

    /** A People Admin manages the membership without being an admin, and grants nothing. */
    @Test
    public void aPeopleAdminAddsAndRemovesMembersAndGrantsNothing() {
        final Person staff = holderOf(PrivilegeCommands.PEOPLE_ADMIN);
        final OrgCommands asStaff = TenancyFixtures.orgsFor(staff);
        final Person joiner = TenancyFixtures.savedPerson("joiner");
        // A member of another organization already: nobody is removed from their last one.
        TenancyFixtures.org("Joiner's home", joiner);
        assertTrue(asStaff.addMember(orgId, joiner.getId()));
        assertTrue(TenancyFixtures.asSiteAdmin().isMember(orgId, joiner.getId()));
        assertFalse(asStaff.grantOrgPrivilege(orgId, joiner.getId(), PrivilegeCommands.ADD_TRIP),
                "who holds what is the admins'");
        assertFalse(asStaff.setOrgAdmin(orgId, joiner.getId(), true));
        assertFalse(asStaff.canManageOrg(orgId));
        assertTrue(asStaff.removeMember(orgId, joiner.getId()));
        assertFalse(TenancyFixtures.asSiteAdmin().isMember(orgId, joiner.getId()));
        assertFalse(TenancyFixtures.orgsFor(elsewhere).addMember(orgId, joiner.getId()),
                "another organization's admin and People Admin adds nobody here");
        assertFalse(TenancyFixtures.asSiteAdmin().isMember(orgId, joiner.getId()));
    }

    /** The settings page shows each viewer the tabs they own, and opens for nobody who owns none. */
    @Test
    public void theSettingsPageShowsEachViewerTheirOwnTabs() {
        final OrgSettingsDoor door = new OrgSettingsDoor();
        door.setOrgs(TenancyFixtures.orgsFor(bareAdmin));
        assertEquals(door.tabs(orgId),
                List.of(OrgSettingsTabs.PROFILE, OrgSettingsTabs.TRIPS, OrgSettingsTabs.PRIVILEGES));
        assertTrue(door.mayOpen(orgId));
        assertTrue(door.shows(orgId, " trips "));
        assertFalse(door.shows(orgId, OrgSettingsTabs.APPEARANCE));
        assertFalse(door.shows(orgId, null));
        assertEquals(door.tabIndex(orgId, OrgSettingsTabs.PRIVILEGES), 2, "counted among the tabs shown");
        assertEquals(door.tabIndex(orgId, OrgSettingsTabs.EMAIL), 0, "a tab that is not theirs is the first");

        door.setOrgs(TenancyFixtures.orgsFor(holderOf(PrivilegeCommands.EMAIL_ADMIN)));
        assertEquals(door.tabs(orgId), List.of(OrgSettingsTabs.EMAIL), "an Email Admin's route to the address");
        door.setOrgs(TenancyFixtures.orgsFor(holderOf(PrivilegeCommands.WEBDEV)));
        assertEquals(door.tabs(orgId), List.of(OrgSettingsTabs.PROFILE, OrgSettingsTabs.APPEARANCE,
                OrgSettingsTabs.HOME, OrgSettingsTabs.CHAT, OrgSettingsTabs.EMAIL));
        door.setOrgs(TenancyFixtures.orgsFor(holderOf(PrivilegeCommands.EDITOR)));
        assertFalse(door.mayOpen(orgId), "an Org Editor owns no tab");
        door.setOrgs(TenancyFixtures.orgsFor(elsewhere));
        assertEquals(door.tabs(orgId), List.of(), "another organization's admin, web dev and Email Admin");
        assertFalse(door.mayOpen(orgId));
        assertFalse(door.mayOpen(" "));
        door.setOrgs(TenancyFixtures.asSiteAdmin());
        assertEquals(door.tabs(orgId), OrgSettingsTabs.KEYS);
    }

    /** A setting is written by whoever owns its tab, and one key that is not theirs refuses the whole save. */
    @Test
    public void aSettingIsWrittenByTheOwnerOfItsTab() {
        final String money = OrgSettingsTabs.defsFor(OrgSettingsTabs.TRIPS).get(0).getName();
        final String look = KnownSettings.SITE_THEME_PALETTE.getName();
        final OrgCommands asAdmin = TenancyFixtures.orgsFor(bareAdmin);
        final OrgCommands asWebDev = TenancyFixtures.orgsFor(holderOf(PrivilegeCommands.WEBDEV));
        assertTrue(OrgSettingsDoor.mayWrite(asAdmin, orgId, Map.of(money, "")));
        assertFalse(OrgSettingsDoor.mayWrite(asAdmin, orgId, Map.of(look, "green")));
        assertFalse(OrgSettingsDoor.mayWrite(asAdmin, orgId, Map.of(money, "", look, "green")));
        assertTrue(OrgSettingsDoor.mayWrite(asWebDev, orgId, Map.of(look, "green")));
        assertFalse(OrgSettingsDoor.mayWrite(asWebDev, orgId, Map.of(money, "")));
        assertTrue(OrgSettingsDoor.mayWrite(asWebDev, orgId, null), "nothing to write");
        assertFalse(OrgSettingsDoor.mayWrite(TenancyFixtures.orgsFor(elsewhere), orgId, Map.of(look, "green")));
        assertFalse(OrgSettingsDoor.mayWrite(TenancyFixtures.orgsFor(elsewhere), orgId, null));
        assertTrue(OrgSettingsDoor.mayWrite(TenancyFixtures.asSiteAdmin(), orgId, Map.of(money, "", look, "x")));
        assertFalse(asAdmin.saveOrgSettings(orgId, Map.of(look, "green")), "the save asks the same question");
        assertTrue(TenancyFixtures.reread(org).getSettingsOverrides().isEmpty(), "and wrote nothing");
    }
}
