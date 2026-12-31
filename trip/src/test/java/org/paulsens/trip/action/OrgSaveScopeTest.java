package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.BrandColor;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.SitePage;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.asSiteAdmin;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * What an org-site role may save of an organization's row (docs/org-admin.md, "Org-site roles"): its admins the
 * whole row, an Org Web Dev the site's settings ({@link OrgSaveScope#SITE_CONFIG}), an Org Editor its Editable
 * Pages ({@link OrgSaveScope#SITE_PAGES}), and nobody else anything. A role's save starts from the STORED row, so
 * a field its scope does not name never rides along, whatever the posted copy carried.
 */
public class OrgSaveScopeTest {

    private Person orgAdmin;
    private Person webDev;
    private Person editor;
    private Person outsider;
    private String orgId;

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        orgAdmin = savedPerson();
        webDev = savedPerson();
        editor = savedPerson();
        outsider = savedPerson();
        orgId = orgWithAdmin(orgAdmin).getId().getValue();
        assertTrue(asSiteAdmin().addMember(orgId, webDev.getId()));
        assertTrue(asSiteAdmin().addMember(orgId, editor.getId()));
        assertTrue(as(orgAdmin).grantOrgPrivilege(orgId, webDev.getId(), PrivilegeCommands.WEBDEV));
        assertTrue(as(orgAdmin).grantOrgPrivilege(orgId, editor.getId(), PrivilegeCommands.EDITOR));
    }

    private static OrgCommands as(final Person person) {
        return new OrgCommands(() -> TestCallers.person(person.getId()));
    }

    private Organization stored() {
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.NO).orElseThrow();
    }

    /** A posted copy that changes every field either scope names AND every field neither does. */
    private Organization editedEverything(final String tag) {
        final Organization edited = stored();
        edited.setName("Renamed " + tag);
        edited.setAbbreviation("R" + tag.substring(0, Math.min(3, tag.length())));
        edited.setContactEmail(tag + "@example.org");
        edited.setSharedSiteRegisterTarget("ORG_HOME");
        edited.setBrandColors(List.of(new BrandColor("c" + tag, "Accent", "#112233", "#445566")));
        edited.setSitePages(List.of(new SitePage("p" + tag, "Page " + tag, null, null)));
        edited.setSitePagesSeededAt(LocalDateTime.now());
        edited.setPageStylesheets(Map.of("home", "https://cdn.example/" + tag + ".css"));
        // Never a role's: the admins, the allow-list, the subdomain, the shared-sites choice.
        edited.setAdminIds(List.of(orgAdmin.getId(), webDev.getId(), editor.getId()));
        edited.setGrantablePrivileges(List.of(PrivilegeCommands.ADD_TRIP));
        edited.setSlug("seized" + tag.toLowerCase(java.util.Locale.ROOT));
        edited.setSharedSitesAllowed(false);
        return edited;
    }

    private void assertNoAdminFieldMoved(final Organization before, final Organization after) {
        assertEquals(after.getAdminIds(), before.getAdminIds(), "the admins never ride a role's save");
        assertNull(after.getGrantablePrivileges(), "nor the allow-list");
        assertNull(after.getSlug(), "nor the subdomain");
        assertTrue(after.allowsSharedSites(), "nor the shared-sites choice");
    }

    @Test
    public void whoMayMakeEachScopesEdits() {
        assertFalse(OrgSaveScope.SITE_CONFIG.allows(as(orgAdmin), orgId), "an admin holds no role by being one");
        assertFalse(OrgSaveScope.SITE_PAGES.allows(as(orgAdmin), orgId));
        assertFalse(OrgSaveScope.SENDING_ADDRESS.allows(as(orgAdmin), orgId));
        assertTrue(OrgSaveScope.SHARED_SITES.allows(as(orgAdmin), orgId), "the two no privilege covers are theirs");
        assertTrue(OrgSaveScope.TRIP_PARTNERS.allows(as(orgAdmin), orgId));
        assertFalse(OrgSaveScope.SHARED_SITES.allows(as(webDev), orgId), "and a web dev's they are not");
        assertFalse(OrgSaveScope.TRIP_PARTNERS.allows(as(webDev), orgId));
        final Person otherAdmin = savedPerson();
        orgWithAdmin(otherAdmin, PrivilegeCommands.WEBDEV, PrivilegeCommands.EMAIL_ADMIN);
        assertTrue(OrgSaveScope.SITE_CONFIG.allows(as(webDev), orgId));
        assertTrue(OrgSaveScope.SITE_PAGES.allows(as(webDev), orgId), "a web dev is an Org Editor too");
        assertFalse(OrgSaveScope.SITE_CONFIG.allows(as(editor), orgId), "an Org Editor configures nothing");
        assertTrue(OrgSaveScope.SITE_PAGES.allows(as(editor), orgId));
        for (final OrgSaveScope scope : OrgSaveScope.values()) {
            assertFalse(scope.allows(as(outsider), orgId), scope.name());
            assertFalse(scope.allows(as(otherAdmin), orgId), "another organization's admin and holder: " + scope);
            assertFalse(scope.allows(as(webDev), null), scope.name());
            assertFalse(scope.allows(as(webDev), " "), scope.name());
            assertFalse(scope.allows(as(webDev), UUID.randomUUID().toString()), "another org: " + scope);
            assertTrue(scope.allows(new OrgCommands(TestCallers::siteAdmin), orgId), scope.name());
        }
    }

    @Test
    public void aWebDevSavesTheSitesSettingsAndNothingElse() {
        final Organization before = stored();
        final Organization edited = editedEverything("Web");
        assertTrue(OrgSaveScope.SITE_CONFIG.save(as(webDev), edited));
        final Organization after = stored();
        assertEquals(after.getName(), "Renamed Web");
        assertEquals(after.getAbbreviation(), "RWeb");
        assertEquals(after.getContactEmail(), "Web@example.org");
        assertEquals(after.getSharedSiteRegisterTarget(), "ORG_HOME");
        assertEquals(after.getBrandColors(), edited.getBrandColors());
        assertEquals(after.getSitePages(), before.getSitePages(), "the Editable Pages are SITE_PAGES'");
        assertEquals(after.getSitePagesSeededAt(), before.getSitePagesSeededAt());
        assertEquals(after.getPageStylesheets(), before.getPageStylesheets());
        assertNoAdminFieldMoved(before, after);
    }

    @Test
    public void anEditorSavesTheEditablePagesAndNothingElse() {
        final Organization before = stored();
        final Organization edited = editedEverything("Edit");
        assertFalse(OrgSaveScope.SITE_CONFIG.save(as(editor), edited), "the site's settings are a web dev's");
        assertEquals(stored().getName(), before.getName(), "a refused save writes nothing");

        assertTrue(OrgSaveScope.SITE_PAGES.save(as(editor), editedEverything("Edit")));
        final Organization after = stored();
        assertEquals(after.getSitePages(), edited.getSitePages());
        assertEquals(after.getPageStylesheets(), edited.getPageStylesheets());
        assertNotNull(after.getSitePagesSeededAt(), "the seeding mark rides with the pages");
        assertEquals(after.getName(), before.getName(), "the name is SITE_CONFIG's");
        assertEquals(after.getContactEmail(), before.getContactEmail());
        assertEquals(after.getBrandColors(), before.getBrandColors());
        assertNoAdminFieldMoved(before, after);
    }

    @Test
    public void anOutsiderIsRefusedAndOnlyASiteAdminSavesTheWholeRow() {
        final Organization before = stored();
        for (final OrgSaveScope scope : OrgSaveScope.values()) {
            assertFalse(scope.save(as(outsider), editedEverything("Out")), scope.name());
        }
        assertEquals(stored(), before, "nothing written");
        assertFalse(OrgSaveScope.SITE_CONFIG.save(as(webDev), null));
        final Organization idless = stored();
        idless.setId(null);
        // Version 0 as well: saveOrganization reads the id only after its version check.
        idless.setVersion(0L);
        assertFalse(OrgSaveScope.SITE_PAGES.save(as(editor), idless));

        // An org that is not there: a holder of the role for its id still saves nothing.
        final Organization ghost = stored();
        final String ghostId = UUID.randomUUID().toString();
        ghost.setId(Organization.Id.from(ghostId));
        final Person.Id ghostWebDev = TestCallers.grant(PrivilegeCommands.WEBDEV, ghostId);
        assertFalse(OrgSaveScope.SITE_CONFIG.save(new OrgCommands(() -> TestCallers.person(ghostWebDev)), ghost));

        final Organization edited = editedEverything("Adm");
        edited.setSlug(null);
        edited.setAdminIds(before.getAdminIds());
        edited.setGrantablePrivileges(null);
        assertFalse(OrgSaveScope.SITE_PAGES.save(as(orgAdmin), edited), "the org's admin is no Org Editor");
        assertFalse(as(orgAdmin).saveOrganization(edited), "and saves no whole row");
        assertEquals(stored(), before, "nothing written");
        assertTrue(OrgSaveScope.SITE_PAGES.save(new OrgCommands(TestCallers::siteAdmin), edited),
                "a site admin saves the whole row");
        final Organization after = stored();
        assertEquals(after.getName(), "Renamed Adm", "SITE_CONFIG's field, through a SITE_PAGES save");
        assertEquals(after.getSitePages(), edited.getSitePages());
        assertFalse(after.allowsSharedSites(), "the whole row includes the shared-sites choice");
        assertTrue(as(orgAdmin).saveOrgEdits(orgId, "Not theirs", null, null, null, null, null, true),
                "the profile save stores what its caller owns: for an admin, the Shared sites box alone");
        assertTrue(stored().allowsSharedSites());
        assertEquals(stored().getName(), "Renamed Adm", "and nothing else of the form");
    }

    /** What an admin keeps: the Shared sites consent and the trip partners, each alone. */
    @Test
    public void anAdminSavesTheSharedSitesChoiceAndThePartnersAndNothingElse() {
        final Organization before = stored();
        final Organization edited = editedEverything("Keep");
        edited.setSharedSitesAllowed(!before.allowsSharedSites());
        edited.setTripPartnerIds(List.of(UUID.randomUUID().toString()));
        assertTrue(OrgSaveScope.SHARED_SITES.save(as(orgAdmin), edited));
        final Organization shared = stored();
        assertEquals(shared.allowsSharedSites(), !before.allowsSharedSites());
        assertEquals(shared.getName(), before.getName(), "the name is a web dev's");
        assertEquals(shared.tripPartners(), before.tripPartners(), "the partners are their own scope");
        assertEquals(shared.getAdminIds(), before.getAdminIds());

        edited.setVersion(shared.getVersion());
        assertTrue(OrgSaveScope.TRIP_PARTNERS.save(as(orgAdmin), edited));
        final Organization partnered = stored();
        assertEquals(partnered.tripPartners(), edited.tripPartners());
        assertEquals(partnered.getName(), before.getName());
        assertEquals(partnered.getSitePages(), before.getSitePages());
        assertFalse(OrgSaveScope.TRIP_PARTNERS.save(as(webDev), editedEverything("No")), "not a web dev's");
        assertFalse(OrgSaveScope.SHARED_SITES.save(as(editor), editedEverything("No")));
        // This class's tests share one organization: put back what the others read.
        final Organization restored = stored();
        restored.setSharedSitesAllowed(before.allowsSharedSites());
        restored.setTripPartnerIds(before.getTripPartnerIds());
        assertTrue(OrgSaveScope.saveAny(as(orgAdmin), restored, OrgSaveScope.SHARED_SITES,
                OrgSaveScope.TRIP_PARTNERS));
    }

    /** The sending address is the Email Admin's: neither an admin's nor a web dev's. */
    @Test
    public void anEmailAdminSavesTheSendingAddressAndNothingElse() {
        final Person mailer = savedPerson();
        assertTrue(asSiteAdmin().addMember(orgId, mailer.getId()));
        assertTrue(as(orgAdmin).grantOrgPrivilege(orgId, mailer.getId(), PrivilegeCommands.EMAIL_ADMIN));
        final Organization before = stored();
        final Organization edited = editedEverything("Mail");
        edited.setMailFromMode("noreply");
        assertFalse(OrgSaveScope.SENDING_ADDRESS.save(as(orgAdmin), edited), "an admin with no grant");
        assertFalse(OrgSaveScope.SENDING_ADDRESS.save(as(webDev), edited), "a web dev");
        assertEquals(stored(), before, "nothing written");
        assertTrue(OrgSaveScope.SENDING_ADDRESS.save(as(mailer), edited));
        final Organization after = stored();
        assertEquals(after.getMailFromMode(), "noreply");
        assertEquals(after.getName(), before.getName());
        assertEquals(after.getAdminIds(), before.getAdminIds());
        assertFalse(OrgSaveScope.SITE_CONFIG.save(as(mailer), editedEverything("No")), "and no settings");
    }

    /** The profile and Email-tab saves go through SITE_CONFIG: a web dev's post carries only its own fields. */
    @Test
    public void aWebDevsProfileSaveDropsTheAdminsChoices() {
        assertTrue(as(webDev).saveOrgEdits(orgId, "Profile by web dev", "PWD", "web@example.org", null, null,
                "seizedslug", false));
        final Organization after = stored();
        assertEquals(after.getName(), "Profile by web dev");
        assertEquals(after.getContactEmail(), "web@example.org");
        assertNull(after.getSlug(), "a slug is a site admin's");
        assertTrue(after.allowsSharedSites(), "the shared-sites choice is the org admins'");
        assertTrue(as(webDev).saveOrgMailDomains(orgId, List.of("evil.example"), null));
        assertFalse(as(editor).saveOrgEdits(orgId, "Profile by editor", null, null, null, null, null, null),
                "an Org Editor edits no profile");
        assertFalse(as(outsider).saveOrgMailDomains(orgId, null, null));
        assertEquals(stored().getName(), "Profile by web dev");
    }
}
