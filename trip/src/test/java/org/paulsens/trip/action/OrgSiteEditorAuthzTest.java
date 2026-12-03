package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * Privilege-only org-site editing (2026-12, docs/org-admin.md, "Org-site roles"): an Org Editor ({@code editor})
 * edits that org's own page sections and media, an Org Web Dev ({@code webdev}, which implies Org Editor) also
 * authors its page templates, its email templates are its {@code emailAdmin}'s -- and nothing shared, nothing of
 * another tenant's. Being an org ADMIN grants none of it, and a leftover org-scoped {@code contentAdmin} row
 * grants nothing either.
 */
public class OrgSiteEditorAuthzTest {

    /** Editor only: the non-technical role, words and media but no templates. */
    private static final Person.Id EDITOR = Person.Id.from("acme-site-editor");
    private static final Person.Id ORG_ADMIN_ONLY = Person.Id.from("acme-org-admin-no-priv");
    private static final Person.Id PLATFORM_EDITOR = Person.Id.from("platform-site-editor");
    private static final Person.Id ACME_MAILER = Person.Id.from("acme-email-admin");
    private static final Person.Id LEGACY_CONTENT = Person.Id.from("acme-legacy-org-content-admin");
    private static final Organization.Id ACME = Organization.Id.from(FakeData.ACME_ORG_ID);
    private static final Organization.Id BETA = Organization.Id.from(FakeData.BETA_ORG_ID);
    private static final SiteContext ACME_SITE = SiteContext.org(ACME, "acme", "acme.localhost");
    private static final SiteContext BETA_SITE = SiteContext.org(BETA, "beta", "beta.localhost");

    private final PrivilegeCommands priv = new PrivilegeCommands();
    /** Matt (user6), local mode's Acme Org Web Dev, read from the seeded row (FakeData re-mints persona ids). */
    private Person.Id matt;

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
        matt = seededHolder(PrivilegeCommands.WEBDEV, FakeData.ACME_ORG_ID);
        grant(PrivilegeCommands.EDITOR, FakeData.ACME_ORG_ID, EDITOR);
        grant(PrivilegeCommands.EDITOR, FakeData.PLATFORM_ORG_ID, PLATFORM_EDITOR);
        grant(PrivilegeCommands.EMAIL_ADMIN, FakeData.ACME_ORG_ID, ACME_MAILER);
        grant(PrivilegeCommands.CONTENT_ADMIN, FakeData.ACME_ORG_ID, LEGACY_CONTENT);
    }

    /**
     * The seeded holder of a row: its FIRST holder, since the seed grants before any test and other classes only
     * append theirs. Read from the row, never looked up by persona: a class that calls {@code initFakeData} mints
     * the fake people new ids (and a later cache clear leaves the old ones unresolvable) while the seeded grant
     * keeps the id it was made for.
     */
    private Person.Id seededHolder(final String base, final String orgId) {
        final List<Person.Id> holders = priv.getPrivilege(base, orgId).getPeople();
        Assert.assertFalse(holders.isEmpty(), "the fixture seeds " + base + "@" + orgId);
        return holders.get(0);
    }

    /** Adds one holder to a row, keeping the seeded ones (a fresh row would drop the fixture's grants). */
    private void grant(final String base, final String orgId, final Person.Id who) {
        Assert.assertTrue(priv.savePrivilege(priv.getOrCreate(base, orgId, base).withNewPerson(who)));
    }

    /**
     * The marketing page is the platform organization's: its own Org Editor edits it (and only it), while
     * another tenant's editor still cannot -- the page key is fixed, the ownership comes from the org that holds
     * the www slug.
     */
    @Test
    public void thePlatformOrgsEditorEditsTheMarketingPage() {
        final ContentCommands editor = contentAs(PLATFORM_EDITOR);
        Assert.assertTrue(editor.canEdit(OrgPageBootstrap.MARKETING_PAGE_KEY, PLATFORM_EDITOR));
        Assert.assertTrue(editor.canEditPage(OrgPageBootstrap.MARKETING_PAGE_KEY, PLATFORM_EDITOR));
        Assert.assertTrue(editor.canEdit("page:unitetrip:board", PLATFORM_EDITOR), "and its named pages");
        Assert.assertFalse(editor.canEdit(FakeData.PAGE_KEY, PLATFORM_EDITOR), "never the shared page");
        Assert.assertFalse(editor.canEdit(OrgPageBootstrap.pageKey(ACME), PLATFORM_EDITOR), "never a tenant's");
        Assert.assertFalse(contentAs(EDITOR).canEdit(OrgPageBootstrap.MARKETING_PAGE_KEY, EDITOR));
        Assert.assertFalse(contentAs(matt).canEdit(OrgPageBootstrap.MARKETING_PAGE_KEY, matt));
    }

    private static ContentCommands contentAs(final Person.Id who) {
        final ContentCommands content = new ContentCommands();
        content.setCallerSource(() -> TestCallers.person(who));
        return content;
    }

    private static TemplateCommands templatesAs(final Person.Id who) {
        final TemplateCommands templates = new TemplateCommands();
        templates.setCallerSource(() -> TestCallers.person(who));
        return templates;
    }

    private static MediaCommands mediaAs(final Person.Id who) {
        final MediaCommands media = new MediaCommands();
        media.setCallerSource(() -> TestCallers.person(who));
        return media;
    }

    private static ContentInstance section(final String key) {
        return new ContentInstance(UUID.randomUUID().toString(), key, "t", "text-only", 1,
                new HashMap<>(Map.of("body", "<p>x</p>")), null, 0, 0, null, "test");
    }

    /** Both org-site roles edit the words of their org's page, and nothing shared or of another tenant's. */
    @Test
    public void anOrgEditorOrWebDevEditsOnlyThatOrgsPage() {
        assertEditsOnlyAcmesPage(EDITOR);
        assertEditsOnlyAcmesPage(matt);
    }

    private void assertEditsOnlyAcmesPage(final Person.Id who) {
        final ContentCommands editor = contentAs(who);
        final String acmePage = OrgPageBootstrap.pageKey(ACME);
        Assert.assertTrue(editor.canEdit(acmePage, who));
        Assert.assertTrue(editor.canEditPage(acmePage, who));
        Assert.assertFalse(editor.canEdit(FakeData.PAGE_KEY, who), "never the shared page");
        Assert.assertFalse(editor.canEdit(OrgPageBootstrap.MARKETING_PAGE_KEY, who), "never the marketing page");
        Assert.assertFalse(editor.canEdit(OrgPageBootstrap.pageKey(BETA), who), "never another tenant's page");
        Assert.assertFalse(editor.canEdit("events", who), "a shared-page container is the shared page's");
        Assert.assertTrue(editor.canEdit(OrgPageBootstrap.pageKey(ACME, "board"), who),
                "every named page of the org, not only its home page");
        Assert.assertFalse(editor.canEdit("page:shared:board", who), "never a shared named page");
        Assert.assertFalse(editor.canEdit(OrgPageBootstrap.pageKey(BETA, "board"), who),
                "never another tenant's named page");

        Assert.assertTrue(editor.saveContent(section(acmePage)), "saves into the org's own page");
        Assert.assertFalse(editor.saveContent(section(FakeData.PAGE_KEY)), "refused on the shared page");
        Assert.assertFalse(editor.saveContent(section("events")), "a forged shared-page container section");
        Assert.assertFalse(editor.saveContent(section(OrgPageBootstrap.pageKey(BETA))));
        Assert.assertFalse(editor.saveContent(section(OrgPageBootstrap.MARKETING_PAGE_KEY)));

        // A container on the org's page: its children (section = the container id) are the org's too.
        final ContentInstance holder = new ContentInstance(UUID.randomUUID().toString(), acmePage, "Holder",
                "container", 1, new HashMap<>(), null, 1, 0, null, "test");
        Assert.assertTrue(DAO.getInstance().saveContent(holder, 5));
        Assert.assertTrue(editor.canEdit(holder.getId(), who));
        Assert.assertTrue(editor.saveContent(section(holder.getId())));
        Assert.assertTrue(editor.canSetAllowedItems(holder.getId()), "an Org Editor sets its Allowed items");
        Assert.assertTrue(editor.canSetAllowedItems(acmePage));
        Assert.assertFalse(editor.canSetAllowedItems(FakeData.PAGE_KEY), "never on the shared page");
        Assert.assertFalse(editor.canSetAllowedItems(OrgPageBootstrap.pageKey(BETA)));
        Assert.assertFalse(editor.canSetAllowedItems(null));
        Assert.assertEquals(ContentCommands.orgOf(holder.getId(), holder), ACME);
        Assert.assertNull(ContentCommands.orgOf("events", DAO.getInstance().getContent("events", Cached.NO)
                .orElse(null)));
    }

    /**
     * Being the org's ADMIN grants nothing: editing is privilege-only. Nor does a leftover org-scoped
     * {@code contentAdmin} row (retired 2026-12): the migration turns those into Org Editor grants.
     */
    @Test
    public void anOrgAdminOrALeftoverOrgContentAdminEditsNothing() {
        final String acmePage = OrgPageBootstrap.pageKey(ACME);
        for (final Person.Id who : List.of(ORG_ADMIN_ONLY, LEGACY_CONTENT, ACME_MAILER)) {
            final ContentCommands content = contentAs(who);
            Assert.assertFalse(content.canEdit(acmePage, who), who.getValue());
            Assert.assertFalse(content.saveContent(section(acmePage)), who.getValue());
            Assert.assertFalse(content.canSetAllowedItems(acmePage), who.getValue());
            Assert.assertFalse(templatesAs(who).saveTemplate(
                    template("x-" + UUID.randomUUID(), FakeData.ACME_ORG_ID)), who.getValue());
        }
        final ContentCommands admin = new ContentCommands();
        admin.setCallerSource(TestCallers::siteAdmin);
        Assert.assertTrue(admin.canSetAllowedItems(FakeData.PAGE_KEY), "a site admin sets them anywhere");
    }

    /** Matt, Acme's Org Web Dev, authors Acme's page templates and nothing shared, Beta's, or Acme's email. */
    @Test
    public void anOrgWebDevAuthorsOnlyThatOrgsPageTemplates() {
        final TemplateCommands webDev = templatesAs(matt);
        final ContentTemplate own = template("acme-own-" + UUID.randomUUID(), FakeData.ACME_ORG_ID);
        Assert.assertTrue(webDev.saveTemplate(own), "an Acme-scoped template");
        Assert.assertFalse(webDev.saveTemplate(template("shared-" + UUID.randomUUID(), null)), "never shared");
        Assert.assertFalse(webDev.saveTemplate(template("beta-" + UUID.randomUUID(), FakeData.BETA_ORG_ID)));
        final ContentTemplate acmeMail = mail("acme-mail-" + UUID.randomUUID(), FakeData.ACME_ORG_ID);
        Assert.assertFalse(webDev.saveTemplate(acmeMail), "an email template is the org's emailAdmin's");

        // Re-scoping is seizure: a stored shared template cannot be saved under the org's scope.
        final ContentTemplate seized = template("text-only", FakeData.ACME_ORG_ID);
        Assert.assertFalse(webDev.saveTemplate(seized), "a shared template may not be pulled into the org");
        Assert.assertNull(DAO.getInstance().getTemplate("text-only", Cached.NO).orElseThrow().getOrgId());

        final List<String> visible = webDev.getTemplates().stream().map(ContentTemplate::getId).toList();
        Assert.assertTrue(visible.contains(own.getId()));
        Assert.assertTrue(visible.contains("text-only"), "shared templates are visible");
        final ContentTemplate betas = template("beta-hidden-" + UUID.randomUUID(), FakeData.BETA_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveTemplate(betas, 5));
        Assert.assertFalse(webDev.getTemplates().stream().anyMatch(t -> t.getId().equals(betas.getId())),
                "another tenant's templates are invisible");
        Assert.assertEquals(webDev.getScopeChoices().stream().map(o -> o.getId().getValue()).toList(),
                List.of(FakeData.ACME_ORG_ID), "the Scope menu offers only the org whose site they build");
        Assert.assertTrue(webDev.deleteTemplate(own.getId()), "deletes its own (unreferenced) template");
        Assert.assertFalse(webDev.deleteTemplate("text-only"), "never a shared one");
        Assert.assertFalse(webDev.installStarterTemplates() > 0, "starters are site staff's");
        Assert.assertFalse(templatesAs(ORG_ADMIN_ONLY).saveTemplate(
                template("x-" + UUID.randomUUID(), FakeData.ACME_ORG_ID)));
    }

    /**
     * An Org Editor writes the words with the templates the org has: it sees the org's page templates, but
     * authors none, customizes none, and gets no Scope menu.
     */
    @Test
    public void anOrgEditorSeesButCannotAuthorTheOrgsTemplates() {
        final ContentTemplate acmes = template("acme-seen-" + UUID.randomUUID(), FakeData.ACME_ORG_ID);
        final ContentTemplate acmeMail = mail("acme-mail-seen-" + UUID.randomUUID(), FakeData.ACME_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveTemplate(acmes, 5));
        Assert.assertTrue(DAO.getInstance().saveTemplate(acmeMail, 5));
        try {
            final TemplateCommands editor = templatesAs(EDITOR);
            final List<String> visible = editor.getTemplates().stream().map(ContentTemplate::getId).toList();
            Assert.assertTrue(visible.contains(acmes.getId()), "the org's page templates are its editor's to use");
            Assert.assertFalse(visible.contains(acmeMail.getId()), "its email templates are not");
            Assert.assertFalse(editor.mayAuthor(acmes), "an Org Editor authors no template");
            Assert.assertFalse(editor.saveTemplate(template("acme-new-" + UUID.randomUUID(), FakeData.ACME_ORG_ID)));
            Assert.assertFalse(editor.deleteTemplate(acmes.getId()));
            Assert.assertTrue(editor.getScopeChoices().isEmpty(), "no scope to author in");

            final TemplateCommands mailer = templatesAs(ACME_MAILER);
            final List<String> mailers = mailer.getTemplates().stream().map(ContentTemplate::getId).toList();
            Assert.assertTrue(mailers.contains(acmeMail.getId()), "the org's email admin sees its emails");
            Assert.assertFalse(mailers.contains(acmes.getId()), "...and not its page templates");
            Assert.assertTrue(mailer.mayAuthor(acmeMail));
            Assert.assertFalse(mailer.mayAuthor(acmes), "a page template is the web dev's");
            Assert.assertFalse(templatesAs(matt).mayAuthor(acmeMail), "an email template is the email admin's");
            Assert.assertEquals(mailer.getScopeChoices().stream().map(o -> o.getId().getValue()).toList(),
                    List.of(FakeData.ACME_ORG_ID));
        } finally {
            DAO.getInstance().deleteTemplate(acmes.getId());
            DAO.getInstance().deleteTemplate(acmeMail.getId());
        }
    }

    /**
     * "Customize": an org's web dev makes a SHARED template their org's own by cloning it into the org's scope
     * -- the original is untouched, the copy is theirs to edit, revert and delete. Refused for an org admin
     * without the grant, for an Org Editor (no templates), for another tenant's org, with no org scope at all,
     * for a template that is not shared, and when the copy already exists.
     *
     * <p>The org is an explicit SCOPE (the {@code ?orgId=} the org hub links with, or the site's own org), not
     * the request's host. The privilege is the boundary, as it always was.
     */
    @Test
    public void anOrgWebDevCustomizesASharedTemplateForTheirOrg() {
        final String sourceId = "copy-src-" + UUID.randomUUID();
        final ContentTemplate source = template(sourceId, null);
        source.setName("Copy Source");
        source.setDescription("shared source");
        Assert.assertTrue(DAO.getInstance().saveTemplate(source, 5));
        final String copyId = sourceId + "-acme";
        final TemplateCommands webDev = templatesAs(matt);
        try {
            Assert.assertFalse(webDev.mayAuthor(source), "a shared row is not the web dev's to edit");
            Assert.assertFalse(webDev.mayCustomize(source, ""), "no organization scope, nothing to customize for");
            Assert.assertEquals(webDev.customize(sourceId, ""), "");
            Assert.assertEquals(webDev.customize(sourceId, null), "");
            Assert.assertFalse(webDev.mayCustomize(source, FakeData.BETA_ORG_ID), "never another tenant's");
            Assert.assertEquals(webDev.customize(sourceId, FakeData.BETA_ORG_ID), "");
            Assert.assertTrue(webDev.mayCustomize(source, FakeData.ACME_ORG_ID));
            Assert.assertEquals(templatesAs(ORG_ADMIN_ONLY).customize(sourceId, FakeData.ACME_ORG_ID), "",
                    "an org admin without the grant copies nothing");
            Assert.assertFalse(templatesAs(ORG_ADMIN_ONLY).mayCustomize(source, FakeData.ACME_ORG_ID));
            Assert.assertFalse(templatesAs(EDITOR).mayCustomize(source, FakeData.ACME_ORG_ID),
                    "an Org Editor authors no template, a copy included");
            Assert.assertEquals(templatesAs(EDITOR).customize(sourceId, FakeData.ACME_ORG_ID), "");

            Assert.assertEquals(webDev.customize(sourceId, FakeData.ACME_ORG_ID), copyId);
            final ContentTemplate copy = DAO.getInstance().getTemplate(copyId, Cached.NO).orElseThrow();
            Assert.assertEquals(copy.getOrgId(), FakeData.ACME_ORG_ID, "scoped to the org");
            Assert.assertEquals(copy.getName(), "Copy Source (Acme Inc)");
            Assert.assertEquals(copy.getDescription(), source.getDescription());
            Assert.assertEquals(copy.getBody(), source.getBody());
            Assert.assertEquals(copy.getPlaceholders(), source.getPlaceholders());
            Assert.assertEquals(copy.getKind(), source.getKind());
            Assert.assertEquals(copy.getVersion(), 1, "a fresh row, not the source's history");
            Assert.assertTrue(webDev.mayAuthor(copy), "the copy is the org's: editable");
            Assert.assertTrue(webDev.isCustomization(copy), "...and badged as a customization");
            Assert.assertEquals(webDev.siteDefault(copy).getId(), sourceId);
            Assert.assertFalse(webDev.mayCustomize(copy, FakeData.ACME_ORG_ID), "an org's row is no source");
            Assert.assertNull(DAO.getInstance().getTemplate(sourceId, Cached.NO).orElseThrow().getOrgId(),
                    "the shared original is untouched");

            Assert.assertEquals(webDev.customize(sourceId, FakeData.ACME_ORG_ID), "", "already copied");
            Assert.assertEquals(webDev.customize(copyId, FakeData.ACME_ORG_ID), "", "an org's template is no source");
            Assert.assertEquals(webDev.customize("no-such-template-" + UUID.randomUUID(),
                    FakeData.ACME_ORG_ID), "");
            Assert.assertEquals(webDev.customize(" ", FakeData.ACME_ORG_ID), "");

            // A site admin may customize for an org too (seeding an org's copy on their behalf).
            final TemplateCommands admin = new TemplateCommands();
            admin.setCallerSource(TestCallers::siteAdmin);
            Assert.assertTrue(admin.mayCustomize(source, FakeData.BETA_ORG_ID));
            Assert.assertTrue(admin.mayAuthor(source), "...while keeping full editing");
            Assert.assertTrue(webDev.deleteTemplate(copyId), "the copy is the org's to delete");
        } finally {
            DAO.getInstance().deleteTemplate(copyId);
            DAO.getInstance().deleteTemplate(sourceId);
        }
    }

    /**
     * MAIL templates are customized like any other kind, by the org's {@code emailAdmin} (not its web dev): the
     * copy is what the org's own mail resolves to, and its NAME carries no "({org})" suffix because a MAIL
     * template's name IS the subject line -- the suffix would ship in every subject.
     */
    @Test
    public void anEmailTemplateIsCustomizedByTheOrgsEmailAdminWithNoOrgSuffixInItsSubject() {
        final TemplateCommands mailer = templatesAs(ACME_MAILER);
        final String copyId = StarterTemplates.ORG_INVITE_ID + "-acme";
        final ContentTemplate shared =
                DAO.getInstance().getTemplate(StarterTemplates.ORG_INVITE_ID, Cached.NO).orElseThrow();
        try {
            Assert.assertFalse(templatesAs(matt).mayCustomize(shared, FakeData.ACME_ORG_ID),
                    "an Org Web Dev authors no email template");
            Assert.assertEquals(templatesAs(matt).customize(StarterTemplates.ORG_INVITE_ID, FakeData.ACME_ORG_ID),
                    "");
            Assert.assertFalse(mailer.mayCustomize(shared, FakeData.BETA_ORG_ID), "never another tenant's");
            Assert.assertTrue(mailer.mayCustomize(shared, FakeData.ACME_ORG_ID), "email templates copy too");
            Assert.assertEquals(mailer.customize(StarterTemplates.ORG_INVITE_ID, FakeData.ACME_ORG_ID), copyId);
            final ContentTemplate copy = DAO.getInstance().getTemplate(copyId, Cached.NO).orElseThrow();
            Assert.assertEquals(copy.getName(), shared.getName(),
                    "a MAIL template's name is its subject line: no organization suffix");
            Assert.assertEquals(copy.getKind(), TemplateKind.MAIL);
            Assert.assertEquals(copy.getOrgId(), FakeData.ACME_ORG_ID);
        } finally {
            DAO.getInstance().deleteTemplate(copyId);
        }
    }

    private static ContentTemplate template(final String id, final String orgId) {
        final ContentTemplate template = new ContentTemplate(id, 0, id, null, "<p>{{msg}}</p>",
                List.of(new Placeholder("msg", Placeholder.Type.TEXT, "Msg", null, true)), LocalDateTime.now(),
                "test");
        template.setOrgId(orgId);
        return template;
    }

    private static ContentTemplate mail(final String id, final String orgId) {
        final ContentTemplate mail = template(id, orgId);
        mail.setKind(TemplateKind.MAIL);
        return mail;
    }

    @Test
    public void anOrgEditorManagesOnlyThatOrgsItemsAndUploadsOnlyOnItsSite() throws Exception {
        final MediaCommands editor = mediaAs(EDITOR);
        final MediaItem siteLevel = DAO.getInstance().getMedia("fake-doc-1", Cached.NO).orElseThrow();
        final MediaItem acmes = DAO.getInstance().getMedia("fake-acme-doc", Cached.NO).orElseThrow();
        // The site half of the write rule first: off Acme's host, not even Acme's own rows are writable.
        Assert.assertFalse(editor.mayManage(acmes), "shared host: nothing, Acme's rows included");
        Assert.assertNull(editor.getManageable("fake-acme-doc"));
        Assert.assertFalse(onSite(BETA_SITE, () -> editor.mayManage(acmes)), "another tenant's host: nothing");
        onSite(ACME_SITE, () -> manageOnlyAcmesRows(editor, acmes, siteLevel));
        Assert.assertTrue(onSite(ACME_SITE, () -> mediaAs(matt).mayManage(acmes)), "a web dev is an editor too");
        Assert.assertFalse(onSite(ACME_SITE, () -> mediaAs(LEGACY_CONTENT).mayManage(acmes)),
                "a leftover org-scoped grant manages nothing");

        // A trip's manager moderates the trip's chat album whoever owns the rows.
        final String tripId = UUID.randomUUID().toString();
        final MediaItem chat = new MediaItem("chat-" + tripId, "chat/" + tripId + "/p.jpg", "p", null,
                "image/jpeg", 1L, "tripChat-" + tripId, 0, LocalDateTime.now(), "x", null, null,
                FakeData.BETA_ORG_ID);
        Assert.assertFalse(editor.mayManage(chat));
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.TRIP_MGR, "mgr", tripId, List.of(EDITOR)));
        Assert.assertTrue(mediaAs(EDITOR).mayManage(chat), "trip managers moderate their own album");

        Assert.assertFalse(editor.mayUploadHere(), "not on the shared site");
        Assert.assertTrue(onSite(ACME_SITE, editor::mayUploadHere), "on the org's own site");
        Assert.assertFalse(onSite(BETA_SITE, editor::mayUploadHere), "never on another tenant's");
        Assert.assertTrue(TestCallers.mediaAsSiteAdmin().mayManage(siteLevel));
        Assert.assertTrue(TestCallers.mediaAsSiteAdmin().mayUploadHere());
    }

    /** Void, not void: {@link #onSite} runs a {@code CallableOp}, which must answer a value. */
    private static Void manageOnlyAcmesRows(final MediaCommands editor, final MediaItem acmes,
            final MediaItem siteLevel) {
        Assert.assertTrue(editor.mayManage(acmes));
        Assert.assertFalse(editor.mayManage(siteLevel), "site-level items are the site's");
        Assert.assertFalse(editor.mayManage(acmes.withOrg(FakeData.BETA_ORG_ID)), "never another tenant's");
        Assert.assertNotNull(editor.getManageable("fake-acme-doc"));
        Assert.assertNull(editor.getManageable("fake-doc-1"), "a foreign row reads as absent");
        Assert.assertFalse(editor.setHidden("fake-doc-1", true, "x"), "writes re-check ownership");
        Assert.assertFalse(editor.update("fake-doc-1", null, "Renamed", null, "home-docs", null, false, "x"));
        Assert.assertFalse(editor.assignToSlot("fake-doc-1", "home-docs", "x"));
        Assert.assertFalse(editor.delete("fake-doc-1", "x"));
        Assert.assertFalse(mediaAs(ORG_ADMIN_ONLY).mayManage(acmes), "an org admin without the grant: nothing");
        return null;
    }

    @Test
    public void theSiteRolesHereAndTheHubFollowTheSameRule() throws Exception {
        final PrivilegeCommands here = new PrivilegeCommands();
        here.setCallerSource(() -> TestCallers.person(matt));
        Assert.assertFalse(here.checkHere(PrivilegeCommands.WEBDEV, matt),
                "shared site: an org grant counts for nothing");
        Assert.assertTrue(onSite(ACME_SITE, () -> here.checkHere(PrivilegeCommands.WEBDEV, matt)));
        Assert.assertFalse(onSite(BETA_SITE, () -> here.checkHere(PrivilegeCommands.WEBDEV, matt)));
        Assert.assertFalse(onSite(ACME_SITE, () -> here.checkHere(PrivilegeCommands.CONTENT_ADMIN, matt)),
                "a web dev holds no contentAdmin, here or anywhere");
        Assert.assertFalse(here.checkHere(null, matt));
        final PrivilegeCommands asAdmin = new PrivilegeCommands();
        asAdmin.setCallerSource(TestCallers::siteAdmin);
        Assert.assertTrue(asAdmin.checkHere("anything", TestCallers.SITE_ADMIN_ID), "a site admin holds everything");
        Assert.assertFalse(asAdmin.checkHere("anything", matt), "...for themselves only");

        // Caller's side: an Org Editor edits here on its org's site only; a web dev also builds there.
        final Caller editor = TestCallers.person(EDITOR);
        Assert.assertFalse(editor.isEditorHere(PrivilegeCommands.MEDIA_ADMIN));
        Assert.assertTrue(onSite(ACME_SITE,
                () -> TestCallers.person(EDITOR).isEditorHere(PrivilegeCommands.MEDIA_ADMIN)));
        Assert.assertFalse(onSite(BETA_SITE,
                () -> TestCallers.person(EDITOR).isEditorHere(PrivilegeCommands.CONTENT_ADMIN)));
        Assert.assertFalse(onSite(ACME_SITE, () -> TestCallers.person(EDITOR).isWebDevHere()),
                "an Org Editor is no web dev");
        Assert.assertTrue(onSite(ACME_SITE, () -> TestCallers.person(matt).isWebDevHere()));
        Assert.assertFalse(TestCallers.person(matt).isWebDevHere(), "never on the shared site");
        Assert.assertFalse(onSite(BETA_SITE, () -> TestCallers.person(matt).isWebDevHere()));
        Assert.assertTrue(TestCallers.person(matt).isOrgEditor(FakeData.ACME_ORG_ID), "webdev implies editor");
        Assert.assertTrue(TestCallers.person(matt).isOrgWebDev(FakeData.ACME_ORG_ID));
        Assert.assertFalse(editor.isOrgWebDev(FakeData.ACME_ORG_ID));
        Assert.assertFalse(editor.isOrgEditor(FakeData.BETA_ORG_ID));
        Assert.assertFalse(editor.isOrgEditor(null));
        Assert.assertFalse(editor.isOrgWebDev(" "));
        Assert.assertFalse(TestCallers.person(LEGACY_CONTENT).isOrgEditor(FakeData.ACME_ORG_ID));

        // The org dashboard opens for an editor too: it is where the org's templates are managed, and the
        // site-wide Templates entry is global-only, so this is their only route to their own work. The hub
        // itself grants nothing -- every card on it is gated separately.
        final OrgCommands orgs = new OrgCommands(() -> TestCallers.person(EDITOR));
        Assert.assertTrue(orgs.canViewOrgHub(FakeData.ACME_ORG_ID));
        Assert.assertFalse(orgs.canViewOrgHub(FakeData.BETA_ORG_ID));
        Assert.assertFalse(orgs.canManageOrg(FakeData.ACME_ORG_ID), "reaching the hub is not managing the org");
        Assert.assertFalse(orgs.canViewOrgPeople(FakeData.ACME_ORG_ID), "and opens no card they lack");
        Assert.assertFalse(new OrgCommands(() -> TestCallers.person(LEGACY_CONTENT))
                .canViewOrgHub(FakeData.ACME_ORG_ID), "a retired org-scoped contentAdmin opens no dashboard");
        Assert.assertTrue(Caller.bound().personId() == null, "off a request, nobody");

        // The audit trail follows the same shape: global rows read every trail, an org-scoped row reads
        // that organization's, and the grant opens the dashboard (its Audit Trail card is the route).
        Assert.assertTrue(PrivilegeCommands.ORG_SCOPED_BASES.contains(PrivilegeCommands.AUDIT_ADMIN));
        Assert.assertTrue(PrivilegeCommands.ORG_HUB_BASES.contains(PrivilegeCommands.AUDIT_ADMIN));
        Assert.assertTrue(PrivilegeCommands.GLOBAL_BASES.contains(PrivilegeCommands.AUDIT_ADMIN));

        // The dashboard's Media card: the org's own editors (web devs included) and site admins, not its admin.
        Assert.assertTrue(orgs.canViewOrgMedia(FakeData.ACME_ORG_ID));
        Assert.assertTrue(new OrgCommands(() -> TestCallers.person(matt)).canViewOrgMedia(FakeData.ACME_ORG_ID));
        Assert.assertFalse(orgs.canViewOrgMedia(FakeData.BETA_ORG_ID), "another tenant's library");
        Assert.assertFalse(orgs.canViewOrgMedia(null));
        Assert.assertFalse(new OrgCommands(() -> TestCallers.person(LEGACY_CONTENT))
                .canViewOrgMedia(FakeData.ACME_ORG_ID));
        Assert.assertTrue(new OrgCommands(TestCallers::siteAdmin).canViewOrgMedia(FakeData.BETA_ORG_ID));
    }

    /**
     * Local mode's fixture: Trinity (user4) is CFPW's non-technical Org Editor and its Documents Admin, beside
     * her People Admin grant; she is no web dev. Read from the rows, as {@link #seed} reads Matt.
     */
    @Test
    public void localModeSeedsTrinityAsCfpwsEditorAndDocumentsAdmin() {
        final Person.Id trinity = seededHolder(PrivilegeCommands.EDITOR, FakeData.CFPW_ORG_ID);
        Assert.assertTrue(priv.check(PrivilegeCommands.DOC_ADMIN, FakeData.CFPW_ORG_ID, trinity));
        Assert.assertTrue(priv.check(PrivilegeCommands.PEOPLE_ADMIN, FakeData.CFPW_ORG_ID, trinity));
        Assert.assertFalse(priv.check(PrivilegeCommands.WEBDEV, FakeData.CFPW_ORG_ID, trinity));
        Assert.assertTrue(priv.isOrgEditor(FakeData.CFPW_ORG_ID, trinity));
        Assert.assertFalse(priv.isOrgEditor(FakeData.ACME_ORG_ID, trinity));
        Assert.assertTrue(priv.isOrgEditor(FakeData.ACME_ORG_ID, matt), "Matt, Acme's web dev, edits Acme");
        Assert.assertFalse(priv.check(PrivilegeCommands.CONTENT_ADMIN, FakeData.ACME_ORG_ID, matt),
                "no retired org-scoped contentAdmin row is seeded");
        Assert.assertFalse(priv.check(PrivilegeCommands.MEDIA_ADMIN, FakeData.ACME_ORG_ID, matt));
    }
}
