package org.paulsens.trip.action;

import java.util.HashMap;
import java.util.Map;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * The site-wide pages (the people search over every organization, the site media library, the site audit trail)
 * are a site administrator's alone, from any host ({@link SiteWidePages}). Every caller here holds REAL grants:
 * the refusals are of people a looser rule would admit, a site-wide grant's holder and another organization's
 * admin among them.
 */
public class SiteWidePagesTest {

    private static final SiteContext SHARED = SiteContext.shared("localhost");
    private static final SiteContext ACME_SITE =
            SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID), "acme", "acme.localhost");
    private static final String SITE_ROW = "fake-doc-4";
    private static final String ACME_ROW = "fake-acme-doc";

    private final Map<String, Object> request = new HashMap<>();

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void aNewRequest() {
        request.clear();
        MediaCommands.setSiteLibraryRequest(() -> request);
    }

    @AfterMethod
    public void noRequest() {
        MediaCommands.setSiteLibraryRequest(() -> null);
    }

    private static SiteWidePages doorFor(final Caller caller) {
        final SiteWidePages door = new SiteWidePages();
        door.setCallerSource(() -> caller);
        return door;
    }

    private static MediaCommands mediaFor(final Caller caller) {
        final MediaCommands media = new MediaCommands();
        media.setCallerSource(() -> caller);
        return media;
    }

    private static MediaItem row(final String id) {
        return DAO.getInstance().getAllMedia(org.paulsens.trip.cache.Cached.NO).stream()
                .filter(item -> id.equals(item.getId())).findFirst().orElseThrow();
    }

    @Test
    public void aSiteAdministratorOpensThemAndNoGrantDoes() {
        Assert.assertTrue(doorFor(TestCallers.siteAdmin()).isOpen());
        for (final String siteWide : PrivilegeCommands.GLOBAL_BASES) {
            final Person.Id holder = TestCallers.grant(siteWide, null);
            Assert.assertFalse(doorFor(TestCallers.person(holder)).isOpen(), "site-wide " + siteWide);
        }
        final Person orgAdmin = TenancyFixtures.savedPerson("sitewide-org-admin");
        TenancyFixtures.orgWithAdmin(orgAdmin, PrivilegeCommands.PEOPLE_ADMIN, PrivilegeCommands.AUDIT_ADMIN,
                PrivilegeCommands.WEBDEV);
        Assert.assertFalse(doorFor(TenancyFixtures.callerFor(orgAdmin)).isOpen(),
                "an organization's admin, with its People Admin, Audit Viewer and Org Web Dev grants");
        Assert.assertFalse(doorFor(Caller.bound()).isOpen(), "nobody signed in");
        Assert.assertFalse(SiteWidePages.admits(null));
    }

    @Test
    public void theSiteLibraryOpensOnAnOrganizationsHostForASiteAdministratorOnly() throws Exception {
        final MediaCommands admin = mediaFor(TestCallers.siteAdmin());
        Assert.assertFalse(onSite(ACME_SITE, () -> MediaCommands.discoverable(row(SITE_ROW))),
                "until it is opened, an organization's host shows that organization's rows only");
        Assert.assertTrue(onSite(ACME_SITE, () -> admin.openLibrary(true)));
        Assert.assertTrue(onSite(ACME_SITE, () -> MediaCommands.discoverable(row(SITE_ROW))));
        Assert.assertTrue(onSite(ACME_SITE, () -> admin.mayManage(row(SITE_ROW))));
        Assert.assertNotNull(onSite(ACME_SITE, () -> admin.getManageable(SITE_ROW)));
        Assert.assertFalse(onSite(ACME_SITE, () -> MediaCommands.discoverable(row(ACME_ROW))),
                "the site library is shown INSTEAD of the organization's, never mixed with it");
        Assert.assertNull(onSite(ACME_SITE, MediaCommands::siteOrgId), "an upload there belongs to no organization");
        Assert.assertEquals(admin.listUrl(true), "/admin/media.jsf?library=site");
        Assert.assertEquals(admin.listUrl(false), "/admin/media.jsf");
        Assert.assertEquals(admin.itemUrl("m1", true), "/admin/mediaItem.jsf?id=m1&library=site");
        Assert.assertEquals(admin.itemUrl("m1", false), "/admin/mediaItem.jsf?id=m1");
        Assert.assertTrue(onSite(ACME_SITE, () -> admin.siteLibraryAsked("site")));
        Assert.assertFalse(onSite(ACME_SITE, () -> admin.siteLibraryAsked(null)));
        Assert.assertTrue(onSite(SHARED, () -> admin.siteLibraryAsked(null)), "a shared host has no other library");
    }

    /**
     * The namespace the upload form names ({@code media.siteKeyPrefix}; the page draws the line only for a
     * prefix that is not empty): an organization's library is stored under that organization's prefix, and the
     * site library has none, opened from an organization's host included.
     */
    @Test
    public void theUploadFormNamesAnOrganizationsNamespaceAndNoneForTheSiteLibrary() throws Exception {
        final MediaCommands admin = mediaFor(TestCallers.siteAdmin());
        Assert.assertEquals(onSite(ACME_SITE, admin::getSiteKeyPrefix), "org/" + FakeData.ACME_ORG_ID + "/",
                "the organization's own library on its site");
        Assert.assertEquals(onSite(SHARED, admin::getSiteKeyPrefix), "", "a host that is no organization's");
        Assert.assertTrue(onSite(ACME_SITE, () -> admin.openLibrary(true)));
        Assert.assertEquals(onSite(ACME_SITE, admin::getSiteKeyPrefix), "",
                "the site library opened from an organization's host belongs to no organization");
    }

    @Test
    public void nobodyElseOpensTheSiteLibrary() throws Exception {
        final Person.Id mediaAdmin = TestCallers.grant(PrivilegeCommands.MEDIA_ADMIN, null);
        final Person.Id acmeEditor = TestCallers.grant(PrivilegeCommands.EDITOR, FakeData.ACME_ORG_ID);
        final Person.Id betaWebDev = TestCallers.grant(PrivilegeCommands.WEBDEV, FakeData.BETA_ORG_ID);
        final Person orgAdmin = TenancyFixtures.savedPerson("library-org-admin");
        TenancyFixtures.orgWithAdmin(orgAdmin, PrivilegeCommands.EDITOR);
        for (final Caller caller : new Caller[] {TestCallers.person(mediaAdmin), TestCallers.person(acmeEditor),
            TestCallers.person(betaWebDev), TenancyFixtures.callerFor(orgAdmin), Caller.bound()}) {
            request.clear();
            final MediaCommands media = mediaFor(caller);
            Assert.assertFalse(onSite(ACME_SITE, () -> media.openLibrary(true)));
            Assert.assertFalse(onSite(SHARED, () -> media.openLibrary(true)), "nor on a shared host");
            Assert.assertFalse(onSite(ACME_SITE, () -> MediaCommands.discoverable(row(SITE_ROW))),
                    "a refused ask opens nothing for the rest of the request");
            Assert.assertNull(onSite(ACME_SITE, () -> media.getManageable(SITE_ROW)));
        }
        final MediaCommands editor = mediaFor(TestCallers.person(acmeEditor));
        Assert.assertTrue(onSite(ACME_SITE, () -> editor.openLibrary(false)),
                "an Org Editor still opens the organization's own library on its site");
        Assert.assertNotNull(onSite(ACME_SITE, () -> editor.getManageable(ACME_ROW)));
    }

    @Test
    public void offAPageRequestNothingIsOpened() throws Exception {
        MediaCommands.setSiteLibraryRequest(() -> null);
        final MediaCommands admin = mediaFor(TestCallers.siteAdmin());
        Assert.assertTrue(onSite(ACME_SITE, admin::openSiteLibrary), "a site administrator may, but there is no page");
        Assert.assertFalse(onSite(ACME_SITE, () -> MediaCommands.discoverable(row(SITE_ROW))),
                "so the REST API and the upload servlet keep the host's own library");
    }
}
