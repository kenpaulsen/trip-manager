package org.paulsens.trip.action;

import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.site.SiteContext;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.siteOf;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * {@code siteRoles}, the doors the org-site roles open (docs/org-admin.md, "Org-site roles"): Org Editor, Org Web Dev
 * (which implies Org Editor) and Documents Admin, each together with the organization's admins where the owner kept
 * them in, and the "here" forms that read the request's site.
 */
public class OrgSiteRolesTest {

    private String orgId;
    private String otherOrgId;
    private Person orgAdmin;
    private Person.Id editor;
    private Person.Id webDev;
    private Person.Id docAdmin;
    private Person.Id mailer;
    private Person.Id nobody;

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        orgAdmin = savedPerson();
        orgId = orgWithAdmin(orgAdmin).getId().getValue();
        otherOrgId = orgWithAdmin(savedPerson()).getId().getValue();
        editor = TestCallers.grant(PrivilegeCommands.EDITOR, orgId);
        webDev = TestCallers.grant(PrivilegeCommands.WEBDEV, orgId);
        docAdmin = TestCallers.grant(PrivilegeCommands.DOC_ADMIN, orgId);
        mailer = TestCallers.grant(PrivilegeCommands.EMAIL_ADMIN, orgId);
        nobody = Person.Id.newInstance();
    }

    private static OrgSiteRoles rolesOf(final Caller caller) {
        final OrgSiteRoles roles = new OrgSiteRoles();
        roles.setCallerSource(() -> caller);
        roles.setOrgs(new OrgCommands(() -> caller));
        return roles;
    }

    /** A caller holding one GLOBAL grant, over a mocked store: the shared rows stay other tests' to assert. */
    private static Caller holdingGlobal(final String base) {
        final Person.Id who = Person.Id.newInstance();
        final PrivilegeCommands privs = TestCallers.grantsNothing();
        Mockito.when(privs.check(base, null, who)).thenReturn(true);
        return new Caller(who, false, new AuditActor(who.getValue() + "@example.com", who.getValue()), privs);
    }

    private static OrgSiteRoles rolesOf(final Person.Id who) {
        return rolesOf(TestCallers.person(who));
    }

    @Test
    public void theRolesOfAnOrganization() {
        assertTrue(rolesOf(editor).isEditor(orgId));
        assertFalse(rolesOf(editor).isWebDev(orgId), "an Org Editor is no web dev");
        assertTrue(rolesOf(webDev).isEditor(orgId), "webdev implies Org Editor");
        assertTrue(rolesOf(webDev).isWebDev(orgId));
        assertFalse(rolesOf(docAdmin).isEditor(orgId), "Documents Admin edits no page");
        assertFalse(rolesOf(editor).isEditor(otherOrgId), "another organization's");
        assertFalse(rolesOf(webDev).isWebDev(otherOrgId));
        assertFalse(rolesOf(nobody).isEditor(orgId));
        assertFalse(rolesOf(editor).isEditor(null));
        assertTrue(rolesOf(TestCallers.siteAdmin()).isWebDev(otherOrgId), "a site admin holds every role");
    }

    @Test
    public void eachDoorAdmitsItsRoleAndNotTheOrgsAdmins() {
        final OrgSiteRoles admin = rolesOf(TestCallers.person(orgAdmin.getId()));
        assertFalse(admin.canManageDocuments(orgId), "an org admin opens no door by being admin");
        assertFalse(admin.canEditSitePages(orgId));
        assertFalse(admin.canConfigureSite(orgId));
        assertFalse(admin.isEditor(orgId));

        assertTrue(rolesOf(docAdmin).canManageDocuments(orgId));
        assertFalse(rolesOf(docAdmin).canEditSitePages(orgId));
        assertFalse(rolesOf(docAdmin).canConfigureSite(orgId));
        assertFalse(rolesOf(docAdmin).canManageDocuments(otherOrgId));

        assertTrue(rolesOf(editor).canEditSitePages(orgId));
        assertFalse(rolesOf(editor).canConfigureSite(orgId), "the settings tabs are a web dev's");
        assertFalse(rolesOf(editor).canManageDocuments(orgId));

        assertTrue(rolesOf(webDev).canEditSitePages(orgId));
        assertTrue(rolesOf(webDev).canConfigureSite(orgId));
        assertFalse(rolesOf(webDev).canConfigureSite(otherOrgId));

        for (final String blank : new String[] {null, "", " "}) {
            assertFalse(rolesOf(docAdmin).canManageDocuments(blank));
            assertFalse(rolesOf(webDev).canEditSitePages(blank));
            assertFalse(rolesOf(webDev).canConfigureSite(blank));
        }
        assertFalse(rolesOf(nobody).canManageDocuments(orgId));
        assertTrue(rolesOf(TestCallers.siteAdmin()).canManageDocuments(otherOrgId));
    }

    /** The "here" forms: the org's roles count on its own site only; the global grants count everywhere. */
    @Test
    public void theHereFormsReadTheRequestsSite() {
        final SiteContext own = siteOf(orgId);
        final SiteContext other = siteOf(otherOrgId);
        final SiteContext shared = SiteContext.shared("visitqueenofpeace.com");

        assertTrue(onSite(own, () -> rolesOf(editor).mediaEditorHere()));
        assertTrue(onSite(own, () -> rolesOf(editor).contentEditorHere()));
        assertTrue(onSite(own, () -> rolesOf(editor).anyEditorHere()));
        assertFalse(onSite(own, () -> rolesOf(editor).webDevHere()), "an Org Editor builds no templates");
        assertTrue(onSite(own, () -> rolesOf(webDev).webDevHere()));
        assertTrue(onSite(own, () -> rolesOf(webDev).anyEditorHere()));
        assertFalse(onSite(other, () -> rolesOf(editor).anyEditorHere()), "another organization's site");
        assertFalse(onSite(other, () -> rolesOf(webDev).webDevHere()));
        assertFalse(onSite(shared, () -> rolesOf(editor).anyEditorHere()), "an org role on a shared site: nothing");
        assertFalse(onSite(shared, () -> rolesOf(webDev).webDevHere()));
        assertFalse(onSite(own, () -> rolesOf(nobody).anyEditorHere()));

        assertTrue(onSite(own, () -> rolesOf(mailer).emailAdminHere()));
        assertFalse(onSite(other, () -> rolesOf(mailer).emailAdminHere()));
        assertFalse(onSite(shared, () -> rolesOf(mailer).emailAdminHere()));
        assertFalse(onSite(own, () -> rolesOf(webDev).emailAdminHere()), "email is the emailAdmin's");
        final Caller siteWideMailer = holdingGlobal(PrivilegeCommands.EMAIL_ADMIN);
        assertFalse(onSite(own, () -> rolesOf(siteWideMailer).emailAdminHere()),
                "a site-wide emailAdmin row opens no organization's templates page");
        assertFalse(onSite(shared, () -> rolesOf(siteWideMailer).emailAdminHere()), "nor a shared host's");
        assertTrue(onSite(shared, () -> rolesOf(TestCallers.siteAdmin()).emailAdminHere()), "a site admin passes");

        assertTrue(onSite(shared, () -> rolesOf(holdingGlobal(PrivilegeCommands.MEDIA_ADMIN)).mediaEditorHere()),
                "the global mediaAdmin");
        assertTrue(onSite(other, () -> rolesOf(holdingGlobal(PrivilegeCommands.MEDIA_ADMIN)).anyEditorHere()),
                "everywhere");
        assertFalse(onSite(shared, () -> rolesOf(holdingGlobal(PrivilegeCommands.MEDIA_ADMIN)).webDevHere()),
                "media is not templates");
        assertTrue(onSite(shared, () -> rolesOf(holdingGlobal(PrivilegeCommands.CONTENT_ADMIN)).webDevHere()),
                "the global contentAdmin authors the shared site's templates");
        assertTrue(onSite(other, () -> rolesOf(holdingGlobal(PrivilegeCommands.CONTENT_ADMIN)).contentEditorHere()));
        assertTrue(onSite(shared, () -> rolesOf(TestCallers.siteAdmin()).webDevHere()));
    }

    @Test
    public void theCdiBeanReadsTheBoundCallerOffARequest() {
        final OrgSiteRoles bean = new OrgSiteRoles();
        bean.setOrgs(new OrgCommands(Caller::bound));
        assertFalse(bean.isEditor(orgId), "off a request, nobody");
        assertFalse(bean.anyEditorHere());
        assertFalse(bean.canConfigureSite(orgId));
    }
}
