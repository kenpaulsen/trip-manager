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
        edited.setAbbreviation("R" + tag.substring(0, 3));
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
        assertTrue(OrgSaveScope.SITE_CONFIG.allows(as(orgAdmin), orgId), "the org's admins");
        assertTrue(OrgSaveScope.SITE_PAGES.allows(as(orgAdmin), orgId));
        assertTrue(OrgSaveScope.SITE_CONFIG.allows(as(webDev), orgId));
        assertTrue(OrgSaveScope.SITE_PAGES.allows(as(webDev), orgId), "a web dev is an Org Editor too");
        assertFalse(OrgSaveScope.SITE_CONFIG.allows(as(editor), orgId), "an Org Editor configures nothing");
        assertTrue(OrgSaveScope.SITE_PAGES.allows(as(editor), orgId));
        for (final OrgSaveScope scope : OrgSaveScope.values()) {
            assertFalse(scope.allows(as(outsider), orgId), scope.name());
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
    public void anOutsiderIsRefusedAndAnAdminSavesTheWholeRow() {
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
        assertTrue(OrgSaveScope.SITE_PAGES.save(as(orgAdmin), edited), "the org's admin saves the whole row");
        final Organization after = stored();
        assertEquals(after.getName(), "Renamed Adm", "SITE_CONFIG's field, through a SITE_PAGES save");
        assertEquals(after.getSitePages(), edited.getSitePages());
        assertFalse(after.allowsSharedSites(), "an admin's whole row includes the shared-sites choice");
        assertTrue(as(orgAdmin).saveOrgEdits(orgId, after.getName(), null, null, null, null, null, true));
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
