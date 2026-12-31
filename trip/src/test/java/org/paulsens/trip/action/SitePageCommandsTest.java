package org.paulsens.trip.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.faces.component.UIViewRoot;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.MarketingPageBootstrap;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.PageVersions;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.model.SitePage.Placement;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.reread;
import static org.paulsens.trip.action.TestCallers.grantsNothing;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * An org site's own pages and menu links: the starter pages a new site gets once, the org admins' list (add,
 * retitle, place, reorder within a menu, delete), a page's starter content and its audited deletion, and what the
 * menu and the page host read on each kind of site.
 */
public class SitePageCommandsTest {

    private final DAO dao = DAO.getInstance();

    @Test
    public void aNewSiteGetsTheStarterPagesOnce() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedWithStarters(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);

        assertEquals(names(pages.pagesOf(orgId)), List.of("about", "board", "metrics"),
                "the slug's first save seeds them");
        assertEquals(pages.pageOf(orgId, "metrics").who(), SitePage.Access.SITE_ADMINS, "the metrics dashboard");
        assertEquals(pages.pageOf(orgId, "metrics").where(), Placement.HIDDEN);
        final List<ContentInstance> metrics = content("metrics", org);
        assertTrue(metrics.get(0).getValues().get("body").contains("orgSettings.jsf?orgId=" + orgId),
                "its way back to the hub names this organization");
        assertEquals(metrics.get(1).getTemplateId(), "graph-grid", "the graphs sit on the graph grid");
        assertEquals(dao.getContentForSection(metrics.get(1).getId(), Cached.NO).size(), 9,
                "eight tiles and the focus graph they show in");
        assertEquals(pages.pageOf(orgId, "board"), new SitePage("board", "Board of Directors", null, "ABOUT",
                Map.of("es", "Junta directiva", "hr", "Upravni odbor")), "with its menu titles in each language");
        assertEquals(pages.pageOf(orgId, "about").where(), Placement.ABOUT);
        assertEquals(pages.pageOf(orgId, "about").titleIn("hr"), "Tko smo mi");
        assertNotNull(org.getSitePagesSeededAt(), "the org row records the seeding");
        assertEquals(content("about", org).size(), 1, "each starter page starts with its starter content");
        final List<ContentInstance> board = content("board", org);
        assertEquals(board.size(), 2);
        assertEquals(board.get(1).getAllowedChildTemplateIds(), List.of("person"), "a list of person cards");
        assertTrue(board.get(0).getValues().get("body").contains("Board of Directors"));
        for (final Language language : List.of(Language.Spanish, Language.Croatian)) {
            assertEquals(version("about", org, language), List.of(), "the content is English only: a seeded "
                    + "version would outrank the org's own rewrite of the English page for that language");
            assertEquals(version("board", org, language), List.of());
        }

        assertTrue(pages.removeEntry(orgId, "board"), "an org admin may delete a starter page");
        assertTrue(pages.ensureStarterPages(orgId), "already seeded");
        assertEquals(names(pages.pagesOf(orgId)), List.of("about", "metrics"),
                "a deleted starter page never comes back");
        assertEquals(content("board", org), List.of());
    }

    @Test
    public void theProductsOwnSiteGetsOnlyTheStartersMeantForEverySite() {
        final Organization platform = new Organization();
        platform.setSlug(Organization.PLATFORM_SLUG);
        assertEquals(SitePageCommands.startersFor(platform).stream().map(OrgPageBootstrap.StarterPage::name)
                .toList(), List.of("metrics"), "the dashboard, never About Us or the Board");
        final Organization other = new Organization();
        other.setSlug("pages" + RandomData.genAlpha(10).toLowerCase());
        assertEquals(SitePageCommands.startersFor(other).stream().map(OrgPageBootstrap.StarterPage::name)
                .toList(), List.of("about", "board", "metrics"));
    }

    @Test
    public void aSpanishFirstSiteGetsItsStarterTitlesInSpanishAndKeepsThemThroughAnUnchangedTitle()
            throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization unhosted = orgWithAdmin(orgAdmin, PrivilegeCommands.EDITOR);
        final String orgId = unhosted.getId().getValue();
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).saveOrgSettings(orgId,
                Map.of(KnownSettings.SITE_LANGUAGES.getName(), "es,en,hr")));
        host(unhosted);
        final SitePageCommands pages = commandsFor(orgAdmin);

        final SitePage about = pages.pageOf(orgId, "about");
        assertEquals(about.title(), "Quiénes somos", "the entry's own title is in the site's default language");
        assertEquals(about.titles(), Map.of("en", "About Us", "hr", "Tko smo mi"), "English is one of the others");
        assertEquals(pages.titlesEdit(orgId, about), Map.of("en", "About Us", "hr", "Tko smo mi"),
                "every title is one the panel shows");
        assertEquals(pages.pageOf(orgId, "board").title(), "Junta directiva");

        assertTrue(pages.rename(orgId, "about", about.title()), "the title field left as it was");
        assertTrue(pages.setTitleIn(orgId, "about", "hr", "Tko smo mi"), "and a language's own");
        assertEquals(pages.pageOf(orgId, "about"), about,
                "nothing lost or moved: neither changed anything, so the list is stored as it was");
    }

    @Test
    public void startersAdoptWhatTheSiteAlreadyHas() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin, PrivilegeCommands.EDITOR);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);
        final ContentInstance authored = new ContentInstance("authored-" + RandomData.genAlpha(8).toLowerCase(),
                OrgPageBootstrap.pageKey(org.getId(), "board"), "Board", "text-only", 1,
                new HashMap<>(Map.of("body", "<p>Ours</p>")), null, 0, 0, null, "someone");
        assertTrue(dao.saveContent(authored, 5));
        assertTrue(addPage(pages, orgId, "Who We Are", "about", "HELP"), "prepared before the site exists");
        assertFalse(pages.ensureStarterPages(orgId), "no subdomain, no site to seed");
        assertNull(reread(org).getSitePagesSeededAt());

        host(org);
        assertEquals(pages.pagesOf(orgId), List.of(new SitePage("about", "Who We Are", null, "HELP")
                        .withParent("@help"),
                new SitePage("board", "Board of Directors", null, "ABOUT",
                        Map.of("es", "Junta directiva", "hr", "Upravni odbor")).withParent("@about"),
                new SitePage("metrics", "Metrics", null, "HIDDEN", Map.of("es", "Métricas", "hr", "Metrike"),
                        "SITE_ADMINS", "HIDE").withHidden(true)),
                "the org's own entry is kept as is, and the starters join the tree its first page stored: the"
                        + " dashboard out of the menu, not a new top-level item");
        assertEquals(content("about", org).size(), 1, "its own page, its own content");
        final List<ContentInstance> board = content("board", org);
        assertEquals(board.size(), 1, "the rows already under the key are adopted, never added to");
        assertEquals(board.get(0).getValues().get("body"), "<p>Ours</p>");
    }

    @Test
    public void onlyTheOrgsEditorsSeedTheStarters() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin, PrivilegeCommands.EDITOR);
        final Organization stored = reread(org);
        stored.setSlug("pages" + RandomData.genAlpha(10).toLowerCase());
        assertTrue(dao.saveOrganization(stored), "a slug written behind the commands' back, still unseeded");
        assertFalse(commandsFor(savedPerson()).ensureStarterPages(org.getId().getValue()), "an outsider");
        assertNull(reread(org).getSitePagesSeededAt());
        assertFalse(siteAdmin().ensureStarterPages(null));
        assertTrue(commandsFor(orgAdmin).ensureStarterPages(org.getId().getValue()));
        assertEquals(names(commandsFor(orgAdmin).pagesOf(org.getId().getValue())), List.of("about", "board",
                "metrics"));
    }

    @Test
    public void anOrgAdminAddsAPageWithStarterContentAndALink() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);

        assertTrue(pages.addPageIn(orgId, "  Our Mission ", "Mission", "@about"));
        assertTrue(pages.addLinkIn(orgId, "Donate", "https://example.org/give", "@help"));
        final List<SitePage> stored = pages.pagesOf(orgId);
        assertEquals(stored.size(), 2);
        assertEquals(stored.get(0), new SitePage("mission", "Our Mission", null, "ABOUT").withParent("@about"),
                "trimmed and lowercased");
        assertTrue(stored.get(1).isLink());
        assertTrue(stored.get(1).name().startsWith("link-"), "a link gets a generated, fixed identity");
        assertEquals(pages.pageOf(orgId, "mission").title(), "Our Mission");
        assertNull(pages.pageOf(orgId, null));
        assertEquals(pages.childrenOf(orgId, "@help").get(0), stored.get(1), "above Donate and Make Payment");

        final List<ContentInstance> rows = content("mission", org);
        assertEquals(rows.size(), 1, "a new page is never blank");
        assertEquals(rows.get(0).getValues().get("body"), SitePageCommands.STARTER_BODY);
    }

    @Test
    public void anExistingPageKeyIsAdoptedNotOverwritten() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String key = OrgPageBootstrap.pageKey(org.getId(), "team");
        final ContentInstance authored = new ContentInstance("authored-" + RandomData.genAlpha(8).toLowerCase(), key,
                "Team", "text-only", 1, new HashMap<>(Map.of("body", "<p>Ours</p>")), null, 0, 0, null, "someone");
        assertTrue(dao.saveContent(authored, 5));
        assertTrue(addPage(commandsFor(orgAdmin), org.getId().getValue(), "Team", "team", "ABOUT"));
        final List<ContentInstance> rows = dao.getContentForSection(key, Cached.NO);
        assertEquals(rows.size(), 1, "the rows already there stay as they are");
        assertEquals(rows.get(0).getValues().get("body"), "<p>Ours</p>");
    }

    @Test
    public void badInputIsRefusedAndNothingIsSaved() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);

        assertFalse(addPage(pages, orgId, "Home", "home", "ABOUT"), "home is the home page's own");
        assertFalse(addPage(pages, orgId, "Pay", "pay", "HELP"), "pay is the How to pay page's own");
        assertFalse(addPage(pages, orgId, "Pay", " PAY ", "HELP"), "however it is typed");
        assertTrue(dao.getContentForSection(OrgPageBootstrap.payPageKey(org.getId()), Cached.NO).isEmpty(),
                "a refused page seeds nothing under the pay page's key");
        assertFalse(addPage(pages, orgId, "Bad", "9lives", "ABOUT"));
        assertFalse(addPage(pages, orgId, "Bad", null, "ABOUT"));
        assertFalse(addPage(pages, orgId, " ", "blank", "ABOUT"), "a title is required");
        assertFalse(addPage(pages, orgId, "x".repeat(61), "long", "ABOUT"));
        assertFalse(pages.addLinkIn(orgId, "Bad", "javascript:alert(1)", "@help"));
        assertFalse(pages.addLinkIn(orgId, "Bad", "#top", "@help"));
        assertTrue(addPage(pages, orgId, "One", "one", "ABOUT"));
        assertFalse(addPage(pages, orgId, "Again", "one", "HELP"), "an address is unique within the site");
        assertEquals(pages.pagesOf(orgId).size(), 1);

        assertFalse(addPage(commandsFor(savedPerson()), orgId, "Nope", "nope", "ABOUT"), "an outsider");
        assertFalse(pages.rename(orgId, "missing", "Title"), "an unknown page");
        assertFalse(pages.rename(orgId, "one", ""));
        assertEquals(pages.pagesOf("no-such-org"), List.of());
        assertEquals(pages.pagesOf(null), List.of());
    }

    @Test
    public void anOrgEditorDeletesAPageAndEveryRowIsAudited() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);
        assertTrue(addPage(pages, orgId, "Doomed", "doomed", "ABOUT"));
        assertTrue(addLink(pages, orgId, "Gone", "https://example.org/", "HELP"));
        final String key = OrgPageBootstrap.pageKey(org.getId(), "doomed");
        final String tag = RandomData.genAlpha(10).toLowerCase();
        final String containerId = "box-" + tag;
        assertTrue(dao.saveContent(new ContentInstance(containerId, key, "Box " + tag, "container", 1,
                new HashMap<>(), null, 1, 0, null, "t"), 5));
        assertTrue(dao.saveContent(new ContentInstance("kid-" + tag, containerId, "Kid " + tag, "text-only", 1,
                new HashMap<>(), null, 0, 0, null, "t"), 5));

        final String spanish = PageVersions.keyFor(key, Language.Spanish);
        assertTrue(dao.saveContent(new ContentInstance("es-" + tag, spanish, "Es " + tag, "text-only", 1,
                new HashMap<>(), null, 0, 0, null, "t"), 5));

        // The audit trail as the console sink prints it: synchronous, and present whichever sinks this JVM built.
        final PrintStream original = System.out;
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        final boolean deleted;
        try {
            deleted = pages.removeEntry(orgId, "doomed");
        } finally {
            System.setOut(original);
        }
        assertTrue(deleted, "...but deleting the page deletes them");
        assertEquals(dao.getContentForSection(key, Cached.NO), List.of());
        assertEquals(dao.getContentForSection(spanish, Cached.NO), List.of(),
                "its Spanish version went too: a new page of the same name must not serve it");
        assertEquals(dao.getContentForSection(containerId, Cached.NO), List.of());
        final List<String> lines = captured.toString(StandardCharsets.UTF_8).lines()
                .filter(line -> line.contains(orgAdmin.getEmail() + " | CONTENT | Deleted '"))
                .filter(line -> Character.isDigit(line.charAt(0))) // not a sink's prefixed fallback copy
                .toList();
        assertEquals(lines.size(), 4, "one CONTENT line per deleted row, the Spanish version's too: " + lines);
        assertTrue(lines.stream().anyMatch(line -> line.contains("'Introduction' from " + key)), "the starter text");
        assertTrue(lines.stream().anyMatch(line -> line.contains("'Box " + tag + "' from " + key)), "the container");
        assertTrue(lines.stream().anyMatch(line -> line.contains("'Kid " + tag + "' with its container")),
                "and the container's child");

        final String link = pages.pagesOf(orgId).get(0).name();
        assertTrue(pages.removeEntry(orgId, link));
        assertEquals(pages.pagesOf(orgId), List.of());
        assertEquals(names(reread(org).getSitePages()), BUILT_INS, "the built-in rows are all that is left");
        assertFalse(pages.removeEntry(orgId, link), "already gone");
    }

    @Test
    public void aTitleIsWrittenPerLanguageTheSiteOffersAndReadInTheReadersLanguage() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);
        assertEquals(pages.otherLanguages(orgId), List.of(), "a one-language site has no other titles");
        assertEquals(pages.titlesEdit(orgId, null), Map.of());
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).saveOrgSettings(orgId,
                Map.of(KnownSettings.SITE_LANGUAGES.getName(), "en,es,hr")));
        assertEquals(pages.otherLanguages(orgId), List.of(Language.Spanish, Language.Croatian));
        assertEquals(pages.titlesEdit(orgId, null), Map.of("es", "", "hr", ""), "a new entry's empty fields");

        assertTrue(pages.addPageIn(orgId, "Our Mission", "mission", "@about"));
        assertTrue(pages.setTitleIn(orgId, "mission", "es", " Nuestra misión "));
        assertTrue(pages.setTitleIn(orgId, "mission", "hr", " "), "a blank one is none");
        assertFalse(pages.setTitleIn(orgId, "mission", "fr", "Mission"), "only a language the site offers");
        final SitePage mission = pages.pageOf(orgId, "mission");
        assertEquals(mission.titles(), Map.of("es", "Nuestra misión"), "trimmed, and nothing for the other two");
        assertEquals(pages.titlesEdit(orgId, mission), Map.of("es", "Nuestra misión", "hr", ""));

        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        assertEquals(in(site, Language.Spanish, () -> pages.titleOf(pages.currentPage("mission"))), "Nuestra misión");
        assertEquals(in(site, Language.Croatian, () -> pages.titleOf(pages.currentPage("mission"))), "Our Mission",
                "nothing written in Croatian: the page's own title");
        assertEquals(in(site, Language.Spanish, () -> pages.titleOf(pages.menuChildren(ABOUT).get(0))),
                "Nuestra misión", "the menu reads the same");
        assertNull(pages.titleOf(null));

        assertTrue(pages.rename(orgId, "mission", "Mission"));
        assertTrue(pages.moveTo(orgId, "mission", "@help", null));
        assertEquals(pages.pageOf(orgId, "mission").titles(), Map.of("es", "Nuestra misión"),
                "a new title and a move keep the other languages' titles");
        assertTrue(pages.setTitleIn(orgId, "mission", "hr", "Naša misija"));
        assertEquals(pages.pageOf(orgId, "mission").titles(), Map.of("es", "Nuestra misión", "hr", "Naša misija"));
        assertFalse(pages.setTitleIn(orgId, "mission", "es", "x".repeat(61)),
                "a title in another language keeps the length rule");
        assertEquals(pages.pageOf(orgId, "mission").titleIn("es"), "Nuestra misión", "nothing saved");
        assertTrue(pages.addLinkIn(orgId, "Give", "https://example.org/", "@help"));
        final String give = pages.pagesOf(orgId).get(1).name();
        assertTrue(pages.setTitleIn(orgId, give, "es", "Donar"), "a link has its titles too");
        assertEquals(pages.pageOf(orgId, give).titleIn("es"), "Donar");

        // A title for a language the site does not offer (a starter's, or one from before the site dropped the
        // language) is out of the panel's reach and survives what the panel saves, so the row still reads
        // translated once the site offers the language again (review, 2026-11-24).
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).saveOrgSettings(orgId,
                Map.of(KnownSettings.SITE_LANGUAGES.getName(), "en,es")));
        assertFalse(pages.setTitleIn(orgId, "mission", "hr", "Misija"), "Croatian is no longer offered");
        assertTrue(pages.setTitleIn(orgId, "mission", "es", "Misión"));
        assertEquals(pages.pageOf(orgId, "mission").titles(), Map.of("es", "Misión", "hr", "Naša misija"),
                "the Croatian title the panel does not show is kept");
        assertTrue(pages.setTitleIn(orgId, "mission", "es", " "));
        assertEquals(pages.pageOf(orgId, "mission").titles(), Map.of("hr", "Naša misija"),
                "an offered language's title is still cleared by its field");

        // Once Spanish becomes the default, a stored Spanish title is what Spanish readers see, and the panel has
        // no field for it: a change that leaves the main title alone keeps it, and one that rewrites the main
        // title (the default's own field) replaces it.
        assertTrue(pages.setTitleIn(orgId, "mission", "es", "Misión"));
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).saveOrgSettings(orgId,
                Map.of(KnownSettings.SITE_LANGUAGES.getName(), "es,en")));
        assertTrue(pages.moveTo(orgId, "mission", "@about", null));
        assertTrue(pages.rename(orgId, "mission", "Mission"), "the title as it is");
        assertEquals(pages.pageOf(orgId, "mission").titleIn("es"), "Misión", "a move keeps the default's title");
        assertEquals(pages.defaultReadersSee(orgId, pages.pageOf(orgId, "mission")), "Misión",
                "the panel shows it under the Title, which would replace it");
        assertNull(pages.defaultReadersSee(orgId, null));
        assertTrue(pages.rename(orgId, "mission", "Nuestra misión"));
        assertTrue(pages.setTitleIn(orgId, "mission", "en", "Mission"));
        assertEquals(pages.pageOf(orgId, "mission").titleIn("es"), "Nuestra misión", "the new default reads the main");
        assertEquals(pages.pageOf(orgId, "mission").titles(), Map.of("en", "Mission", "hr", "Naša misija"));
        assertNull(pages.defaultReadersSee(orgId, pages.pageOf(orgId, "mission")), "nothing else for them to see");
    }

    @Test
    public void anOlderRowWithoutTitlesReadsAsBefore() throws Exception {
        final com.fasterxml.jackson.databind.ObjectMapper mapper = DAO.getInstance().getMapper();
        final SitePage old = mapper.readValue("{\"name\":\"about\",\"title\":\"About\",\"placement\":\"ABOUT\"}",
                SitePage.class);
        assertEquals(old, new SitePage("about", "About", null, "ABOUT"));
        assertEquals(old.titles(), Map.of());
        assertEquals(old.titleIn("es"), "About");
        assertEquals(old.titleIn(null), "About");
        assertFalse(mapper.writeValueAsString(old).contains("titles"), "no titles, no field: rows stay as they were");
        final SitePage written = old.withTitles(Map.of("es", "Acerca de"));
        assertEquals(mapper.readValue(mapper.writeValueAsString(written), SitePage.class), written);
        assertEquals(written.withDetails("About us", null, Placement.HELP).titles(), Map.of("es", "Acerca de"),
                "retitling keeps the other languages' titles");
    }

    private static <T> T in(final SiteContext site, final Language language,
            final ScopedValue.CallableOp<T, Exception> body) throws Exception {
        return onSite(site, language.getLocale(), body);
    }

    @Test
    public void theMenuAndThePageHostReadOnlyTheCurrentOrgSite() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);
        assertTrue(addPage(pages, orgId, "Mission", "mission", "ABOUT"));
        assertTrue(addPage(pages, orgId, "Passport", "passport", "HELP"));
        assertTrue(addPage(pages, orgId, "Day 1", "day-1", "HIDDEN"));
        assertTrue(addLink(pages, orgId, "Give", "https://example.org/", "HELP"));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");

        assertEquals(names(onSite(site, () -> pages.menuChildren(ABOUT))), List.of("mission"));
        assertEquals(names(onSite(site, () -> pages.menuChildren(HELP))), List.of("passport",
                pages.pagesOf(orgId).get(3).name(), "@pay"), "the organization's two, then Make Payment");
        assertEquals(onSite(site, () -> pages.currentPage(" day-1 ")).name(), "day-1",
                "a page out of the menu is still served, and the host gets the STORED name back");
        assertNull(onSite(site, () -> pages.currentPage(pages.pagesOf(orgId).get(3).name())), "a link has no page");
        assertNull(onSite(site, () -> pages.currentPage("nope")));
        assertNull(onSite(site, () -> pages.currentPage(null)));
        assertEquals(onSite(site, () -> pages.viewUrl(orgId, pages.pageOf(orgId, "mission"))),
                "/p/mission", "on its own site a page is a relative link");

        final SiteContext shared = SiteContext.shared("visitqueenofpeace.com");
        assertEquals(onSite(shared, () -> pages.menuChildren(ABOUT)), List.of(), "a shared site has no org pages");
        assertNull(onSite(shared, () -> pages.currentPage("mission")));
        assertEquals(onSite(shared, () -> pages.viewUrl(orgId, pages.pageOf(orgId, "mission"))),
                "https://" + org.getSlug() + ".unitetrip.com/p/mission");

        final SitePage give = pages.pagesOf(orgId).get(3);
        assertEquals(pages.hrefOf(give), "https://example.org/");
        assertEquals(pages.viewUrl(orgId, give), "https://example.org/");
        assertEquals(pages.hrefOf(pages.pageOf(orgId, "mission")), "/p/mission");
        assertEquals(pages.pageUrl("mission"), "/p/mission");
        assertEquals(onSite(site, () -> pages.editUrl(orgId, pages.pageOf(orgId, "mission"))),
                "/p/mission?edit=true", "edit mode is the address's first parameter");
        assertEquals(onSite(shared, () -> pages.editUrl(orgId, pages.pageOf(orgId, "mission"))),
                "https://" + org.getSlug() + ".unitetrip.com/p/mission?edit=true");
        assertEquals(pages.editUrl(orgId, give), "https://example.org/", "a link has no edit mode");
        assertEquals(pages.iconOf(give), "pi pi-external-link");
        assertEquals(pages.iconOf(pages.pageOf(orgId, "mission")), "pi pi-file");
    }

    /**
     * The name page.xhtml serves: the route's alone on /p/ (blank for a path that names no page, whatever
     * parameter rides along), else the name parameter, else what a signed-in view pinned; a visitor's view is
     * never read.
     */
    @Test
    public void thePageNameComesFromTheRouteThenTheParameterThenTheSignedInView() {
        assertEquals(SitePageCommands.requestedName("mission", "other", () -> "pinned"), "mission");
        assertEquals(SitePageCommands.requestedName("", "mission", () -> "pinned"), "",
                "a route path that names no page is no page: the parameter cannot stand in");
        assertEquals(SitePageCommands.requestedName(null, "mission", () -> "pinned"), "mission");
        assertEquals(SitePageCommands.requestedName(null, "", () -> "pinned"), "pinned");
        assertEquals(SitePageCommands.requestedName(null, null, () -> null), "");

        assertEquals(siteAdmin().requestedName(), "", "off a Faces request");
        final Person person = savedPerson();
        try {
            assertEquals(requested(commandsFor(person), "/p", "/mission", "other", "pinned"), "mission");
            assertEquals(requested(commandsFor(person), "/p", "/a/b", "mission", "pinned"), "");
            assertEquals(requested(commandsFor(person), "/page.jsf", null, "mission", "pinned"), "mission");
            assertEquals(requested(commandsFor(person), "/page.jsf", null, null, "pinned"), "pinned",
                    "a signed-in postback of the old address: the view remembers");
            assertEquals(requested(commandsFor(person), "/page.jsf", null, null, null), "");
            assertEquals(requested(new SitePageCommands(() -> Caller.of(null)), "/page.jsf", null, null, "pinned"),
                    "", "a visitor's view is never read");
        } finally {
            TestFaces.clear();
        }
    }

    /** One request for the page host: its servlet path and path info, its name parameter, its view's pinned name. */
    private static String requested(final SitePageCommands pages, final String servletPath, final String pathInfo,
            final String parameter, final String pinned) {
        final Map<String, String> parameters = new HashMap<>();
        parameters.put("name", parameter);
        final Map<String, Object> view = new HashMap<>();
        view.put("pageName", pinned);
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequestServletPath()).thenReturn(servletPath);
        Mockito.when(external.getRequestPathInfo()).thenReturn(pathInfo);
        Mockito.when(external.getRequestParameterMap()).thenReturn(parameters);
        final UIViewRoot root = Mockito.mock(UIViewRoot.class);
        Mockito.when(root.getViewMap()).thenReturn(view);
        final FacesContext ctx = Mockito.mock(FacesContext.class);
        Mockito.when(ctx.getExternalContext()).thenReturn(external);
        Mockito.when(ctx.getViewRoot()).thenReturn(root);
        TestFaces.install(ctx);
        return pages.requestedName();
    }

    /** The address a search engine indexes: the short one on this host, with a language the address names. */
    @Test
    public void theCanonicalAddressIsTheShortOneOnTheRequestsHost() {
        final String host = "https://acme.unitetrip.com";
        assertEquals(SitePageCommands.canonicalUrl(host + "/page.jsf", "/page.jsf", null, "mission"),
                host + "/p/mission", "the old address names the short one");
        assertEquals(SitePageCommands.canonicalUrl(host + "/p/mission", "/p/mission", null, "mission"),
                host + "/p/mission");
        assertEquals(SitePageCommands.canonicalUrl(host + "/p/mission", "/p/mission", "ES", "mission"),
                host + "/p/mission?lang=es", "a language version is its own page, named by our own tag");
        assertEquals(SitePageCommands.canonicalUrl(host + "/p/mission", "/p/mission", "\"><script>", "mission"),
                host + "/p/mission", "nothing typed into the address is written out");
        assertEquals(SitePageCommands.canonicalUrl("garbled", "/p/mission", null, "mission"), "/p/mission");
        assertEquals(SitePageCommands.canonicalUrl(host + "/x", null, null, "mission"), "/p/mission");
        assertNull(siteAdmin().canonicalUrl("mission"), "off a page request");
        assertEquals(SitePage.withQuery(SitePage.LEGACY_PATH + "mission", "edit=true"),
                "/page.jsf?name=mission&edit=true", "the old form already has a query string");
    }

    /**
     * The product's own site (the platform org, slug www) serves its Editable Pages like any org site: the menu lists
     * Pricing and Why UniteTrip (seeded by FakeData exactly as the production script installs them) and the page
     * host renders them. The placeholder marketing host, which no org holds, still has none.
     */
    @Test
    public void thePlatformSiteServesItsOwnPages() throws Exception {
        final SitePageCommands pages = siteAdmin();
        final SiteContext platform = SiteContext.org(Organization.Id.from(FakeData.PLATFORM_ORG_ID),
                Organization.PLATFORM_SLUG, "unitetrip.com");
        assertTrue(platform.isMarketing(), "the platform org's site is the marketing site");
        assertEquals(names(onSite(platform, () -> pages.menuChildren(ABOUT))),
                List.of(MarketingPageBootstrap.PRICING_PAGE, MarketingPageBootstrap.WHY_PAGE));
        assertEquals(onSite(platform, () -> pages.currentPage(MarketingPageBootstrap.PRICING_PAGE)).title(),
                "Pricing");
        // Where its ROWS live is OrgPageBootstrapTest's (thePlatformOrgsNamedPagesAreItsSitePages) and the browser
        // suite's (MarketingSitePagesPwIT) to prove: other classes here clear the shared content store mid-suite.

        final SiteContext placeholder = SiteContext.marketing("unitetrip.com");
        assertEquals(onSite(placeholder, () -> pages.menuChildren(ABOUT)), List.of());
        assertNull(onSite(placeholder, () -> pages.currentPage(MarketingPageBootstrap.PRICING_PAGE)));
    }

    /** A save that opens or closes a page names the change on the audit line: which save did it must be findable. */
    @Test
    public void aGateChangeIsNamedOnTheAuditLine() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);
        assertTrue(pages.addPageIn(orgId, "Board minutes", "board-minutes", "@about"));
        assertTrue(pages.setAccess(orgId, "board-minutes", "ORG_ADMINS", null));
        final String opened = TestWaits.captureStdout(() -> assertTrue(pages.setAccess(orgId, "board-minutes",
                "EVERYONE", null)));
        assertTrue(opened.contains("Editable page 'Board minutes' (board-minutes) access changed "
                + "(access ORG_ADMINS -> EVERYONE)"), opened);
        final String sided = TestWaits.captureStdout(() -> assertTrue(pages.setSidebar(orgId, "board-minutes",
                "HIDE")));
        assertTrue(sided.contains("(board-minutes) sidebar changed (sidebar DEFAULT -> HIDE)"), sided);
        final String retitled = TestWaits.captureStdout(() -> assertTrue(pages.rename(orgId, "board-minutes",
                "Minutes")));
        assertTrue(retitled.contains("(board-minutes) renamed") && !retitled.contains("access "),
                "a change that leaves the gate alone says nothing about it: " + retitled);
    }

    /**
     * The product's own site shows Help only once something is in it (a Help entry or its donate link): one rule for
     * the menu and the Menus and Pages replica. Every other org site always shows it; the placeholder host never does.
     */
    @Test
    public void thePlatformSiteShowsHelpOnlyWithSomethingInIt() throws Exception {
        final SitePageCommands pages = siteAdmin();
        final String platformId = FakeData.PLATFORM_ORG_ID;
        final SiteContext platform = SiteContext.org(Organization.Id.from(platformId), Organization.PLATFORM_SLUG,
                "unitetrip.com");
        assertFalse(pages.helpMenuShown(platformId), "nothing in Help: hidden");
        assertFalse(onSite(platform, pages::isHelpMenuShown), "and the menu agrees");
        assertFalse(onSite(SiteContext.marketing("unitetrip.com"), pages::isHelpMenuShown), "placeholder: none");
        assertTrue(onSite(SiteContext.shared("visitqueenofpeace.com"), pages::isHelpMenuShown), "shared: always");

        final Person orgAdmin = savedPerson();
        final Organization acme = hostedOrgWithAdmin(orgAdmin);
        assertTrue(pages.helpMenuShown(acme.getId().getValue()), "an org site always has Help (Make Payment)");
        // Make Payment: every org's Help but the platform org's, and the menu asks the same rule per host.
        assertTrue(pages.paymentInHelp(acme.getId().getValue()));
        assertFalse(pages.paymentInHelp(platformId), "the product's own site takes no payments");
        assertFalse(onSite(platform, pages::isPaymentInHelp));
        assertTrue(onSite(SiteContext.org(acme.getId(), acme.getSlug(), "acme.example.org"), pages::isPaymentInHelp));
        assertTrue(onSite(SiteContext.shared("visitqueenofpeace.com"), pages::isPaymentInHelp));
        assertFalse(onSite(SiteContext.marketing("unitetrip.com"), pages::isPaymentInHelp), "placeholder: none");

        assertTrue(pages.addLinkIn(platformId, "Getting started", "https://example.org/start", "@help"));
        final String link = pages.childrenOf(platformId, "@help").get(0).name();
        try {
            assertTrue(pages.helpMenuShown(platformId), "a Help entry shows Help");
            assertTrue(onSite(platform, pages::isHelpMenuShown));
        } finally {
            assertTrue(pages.removeEntry(platformId, link));
        }
        assertFalse(pages.helpMenuShown(platformId), "the entry gone: hidden again");

        // Help counts only what the READER may open: a signed-in page there is no Help at all for a visitor.
        assertTrue(pages.addPageIn(platformId, "Members help", "members-help", "@help"));
        assertTrue(pages.setAccess(platformId, "members-help", "SIGNED_IN", null));
        final SitePageCommands visitor = new SitePageCommands(
                () -> new Caller(null, false, new AuditActor(null, null), new PrivilegeCommands()));
        try {
            assertFalse(visitor.helpMenuShown(platformId), "a visitor gets no empty Help submenu");
            assertTrue(commandsFor(savedPerson()).helpMenuShown(platformId), "anyone signed in gets Help");
        } finally {
            assertTrue(pages.removeEntry(platformId, "members-help"));
        }

        setPlatformDonate("https://donate.example.org/");
        try {
            assertTrue(pages.helpMenuShown(platformId), "a donate link puts Donate in Help");
        } finally {
            setPlatformDonate(null);
        }
        assertFalse(pages.helpMenuShown(platformId));
    }

    private static void setPlatformDonate(final String url) throws IOException {
        TenancyFixtures.orgSetting(FakeData.PLATFORM_ORG_ID, KnownSettings.SITE_DONATE_URL, url);
    }

    @Test
    public void aLocalhostAdminPageLinksToTheLocalOrgSite() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = commandsFor(orgAdmin);
        assertTrue(addPage(pages, orgId, "Mission", "mission", "ABOUT"));
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getServerName()).thenReturn("localhost");
        Mockito.when(request.getServerPort()).thenReturn(8080);
        installFaces(request);
        try {
            assertEquals(onSite(SiteContext.shared("localhost"),
                    () -> pages.viewUrl(orgId, pages.pageOf(orgId, "mission"))),
                    "http://" + org.getSlug() + ".localhost:8080/p/mission");
        } finally {
            TestFaces.clear();
        }
    }

    @Test
    public void anUnknownPageAnswers404() throws Exception {
        siteAdmin().answerNotFound(); // off a JSF request: nothing to answer
        final FacesContext ctx = installFaces(Mockito.mock(HttpServletRequest.class));
        try {
            siteAdmin().answerNotFound();
            Mockito.verify(ctx.getExternalContext()).responseSendError(404, null);
            Mockito.verify(ctx).responseComplete();
            Mockito.when(ctx.getResponseComplete()).thenReturn(true);
            siteAdmin().answerNotFound();
            Mockito.verify(ctx.getExternalContext(), Mockito.times(1)).responseSendError(404, null);
        } finally {
            TestFaces.clear();
        }
    }

    @Test
    public void anOrgWithoutASiteHasNoViewUrl() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin, PrivilegeCommands.EDITOR);
        final SitePageCommands pages = commandsFor(orgAdmin);
        assertTrue(addPage(pages, org.getId().getValue(), "Prepared", "prepared", "ABOUT"));
        assertNull(pages.viewUrl(org.getId().getValue(), pages.pageOf(org.getId().getValue(), "prepared")));
    }

    @Test
    public void canEditContentFollowsTheContentPrivilege() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        assertFalse(commandsFor(orgAdmin).canEditContent(orgId), "an org admin does not write pages by being one");
        assertFalse(addPage(commandsFor(orgAdmin), orgId, "Nope", "nope", "ABOUT"), "nor manage the list of them");
        final Person editor = savedPerson();
        TenancyFixtures.addMember(org, editor);
        TenancyFixtures.grant(org, editor, PrivilegeCommands.EDITOR);
        assertTrue(commandsFor(editor).canEditContent(orgId), "its Org Editor does both");
        assertTrue(addPage(commandsFor(editor), orgId, "Theirs", "theirs", "ABOUT"));
        final Person elsewhere = savedPerson();
        orgWithAdmin(elsewhere, PrivilegeCommands.EDITOR);
        assertFalse(commandsFor(elsewhere).canEditContent(orgId), "another organization's admin and Org Editor");
        assertFalse(addPage(commandsFor(elsewhere), orgId, "Seized", "seized", "ABOUT"));
        assertTrue(siteAdmin().canEditContent(orgId));
        assertFalse(siteAdmin().canEditContent(" "));
        assertNotNull(new SitePageCommands(), "the CDI constructor reads the caller only when asked");
        assertFalse(new SitePageCommands(() -> new Caller(null, false, AuditActor.system(), grantsNothing()))
                .canEditContent(orgId), "nobody signed in");
    }

    /**
     * The Editable Pages list is the org's admins' AND its Org Editors' (2026-12, {@link OrgSaveScope#SITE_PAGES}):
     * an Org Editor (or web dev) adds, moves, deletes and seeds pages, sees an admins-only page, and writes the
     * words; an Org Editor of another organization, or a plain member, does none of it.
     */
    @Test
    public void anOrgEditorManagesTheListAndAnOutsiderIsRefused() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final Person.Id editorId = TestCallers.grant(PrivilegeCommands.EDITOR, orgId);
        final Person.Id webDevId = TestCallers.grant(PrivilegeCommands.WEBDEV, orgId);
        final Person.Id foreignId = TestCallers.grant(PrivilegeCommands.EDITOR,
                orgWithAdmin(savedPerson(), PrivilegeCommands.EDITOR).getId().getValue());
        final SitePageCommands editor = new SitePageCommands(() -> TestCallers.person(editorId));
        final SitePageCommands webDev = new SitePageCommands(() -> TestCallers.person(webDevId));
        final SitePageCommands foreign = new SitePageCommands(() -> TestCallers.person(foreignId));

        assertTrue(editor.addPageIn(orgId, "Mission", "mission", null));
        assertTrue(webDev.addLinkIn(orgId, "Give", "https://example.org/give", null), "a web dev is an editor too");
        assertTrue(editor.addPageIn(orgId, "Staff", "staff", null));
        // A privilege the organization grants is theirs to restrict a page to, though they see no People page.
        assertTrue(editor.accessChoicesFor(orgId, null).contains("PRIVILEGE"));
        assertTrue(editor.privilegeChoices(orgId, null).contains(PrivilegeCommands.PEOPLE_ADMIN));
        assertTrue(editor.setAccess(orgId, "staff", "PRIVILEGE", PrivilegeCommands.PEOPLE_ADMIN));
        assertEquals(editor.pageOf(orgId, "staff").privilege(), PrivilegeCommands.PEOPLE_ADMIN);
        assertFalse(editor.setAccess(orgId, "staff", "PRIVILEGE", PrivilegeCommands.JS_WEB_DEV), "global: none");
        assertTrue(foreign.privilegeChoices(orgId, null).isEmpty(), "another organization's editor gets no list");
        assertTrue(editor.setAccess(orgId, "staff", "ORG_ADMINS", null));
        assertTrue(names(editor.pagesOf(orgId)).containsAll(List.of("mission", "staff")));
        assertTrue(editor.canView(orgId, editor.pageOf(orgId, "staff")), "an admins-only page is the editor's too");
        assertTrue(editor.canEditContent(orgId), "and they write its words");
        assertTrue(editor.moveBy(orgId, "mission", 1), "past the admins-only page they may see");
        assertTrue(editor.removeEntry(orgId, "staff"));

        assertFalse(foreign.addPageIn(orgId, "Nope", "nope", null), "another organization's editor");
        assertFalse(foreign.removeEntry(orgId, "mission"));
        assertFalse(foreign.canEditContent(orgId));
        assertFalse(commandsFor(savedPerson()).addPageIn(orgId, "Nope", "nope", null), "an outsider");
        assertFalse(names(editor.pagesOf(orgId)).contains("nope"), "a refused add writes nothing");

        // Seeding the starters is managing the list, so the editor may do it on a site never seeded.
        final Organization unseeded = reread(orgWithAdmin(savedPerson(), PrivilegeCommands.EDITOR));
        unseeded.setSlug("pages" + RandomData.genAlpha(10).toLowerCase());
        assertTrue(dao.saveOrganization(unseeded));
        final String unseededId = unseeded.getId().getValue();
        assertFalse(editor.ensureStarterPages(unseededId), "not their organization");
        final Person.Id unseededEditor = TestCallers.grant(PrivilegeCommands.EDITOR, unseededId);
        assertTrue(new SitePageCommands(() -> TestCallers.person(unseededEditor)).ensureStarterPages(unseededId));
        assertNotNull(reread(unseeded).getSitePagesSeededAt());
        assertEquals(reread(unseeded).getAdminIds(), unseeded.getAdminIds(), "a role's save carries only the pages");
    }

    @Test
    public void aSiteHasAPageLimitAndAnUnknownOrgIsRefused() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final List<SitePage> full = new ArrayList<>();
        for (int i = 0; i < SitePageCommands.MAX_PAGES; i++) {
            full.add(new SitePage("p" + i, "Page " + i, null, "HIDDEN"));
        }
        final Organization stored = reread(org);
        stored.setSitePages(full);
        assertTrue(dao.saveOrganization(stored));
        assertFalse(addPage(commandsFor(orgAdmin), orgId, "One more", "one-more", "ABOUT"), "the menu is full");
        assertFalse(commandsFor(orgAdmin).addLinkIn(orgId, "One more", "/pay", "@help"));
        assertEquals(commandsFor(orgAdmin).pagesOf(orgId).size(), SitePageCommands.MAX_PAGES);

        final String missing = Organization.Id.newInstance().getValue();
        assertFalse(addPage(siteAdmin(), missing, "Ghost", "ghost", "ABOUT"), "an unknown org is refused");
        assertFalse(siteAdmin().moveBy(missing, "ghost", 1));
        assertFalse(siteAdmin().removeEntry(missing, "ghost"));
    }

    @Test
    public void placementReadsUnknownAsHidden() {
        assertEquals(Placement.from(null), Placement.HIDDEN);
        assertEquals(Placement.from("SIDEBAR"), Placement.HIDDEN);
        assertEquals(Placement.from(" HELP "), Placement.HELP);
        assertEquals(new SitePage("a", "A", " ", "ABOUT").url(), null, "a blank URL makes it a page");
    }

    /**
     * The view gate: each access level admits exactly its readers, the page host hands everyone else the refusal
     * (or the 404 for a name it does not serve), and the menu lists a page only for a reader who may open it.
     */
    @Test
    public void aPagesAccessDecidesWhoSeesItAndWhatTheMenuLists() throws Exception {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(addPage(admin, orgId, "Open", "open", "ABOUT"));
        assertTrue(addPage(admin, orgId, "Members", "members", "ABOUT"));
        assertTrue(admin.setAccess(orgId, "members", "SIGNED_IN", null));
        assertTrue(addPage(admin, orgId, "Admins", "admins", "ABOUT"));
        assertTrue(admin.setAccess(orgId, "admins", "ORG_ADMINS", null));
        assertTrue(addPage(siteAdmin(), orgId, "Metrics", "metrics", "ABOUT"));
        assertTrue(siteAdmin().setAccess(orgId, "metrics", "SITE_ADMINS", null));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");

        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));
        final SitePageCommands reader = commandsFor(member);
        assertEquals(names(onSite(site, () -> visitor.menuChildren(ABOUT))), List.of("open"));
        assertEquals(names(onSite(site, () -> reader.menuChildren(ABOUT))), List.of("open", "members"));
        assertEquals(names(onSite(site, () -> admin.menuChildren(ABOUT))), List.of("open", "members", "admins"));
        assertEquals(names(onSite(site, () -> siteAdmin().menuChildren(ABOUT))), List.of("open", "members",
                "admins", "metrics"));

        assertEquals(onSite(site, () -> visitor.hostFor("open")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("members")), "/WEB-INF/pageRefused.xhtml");
        assertEquals(onSite(site, () -> reader.hostFor("members")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> reader.hostFor("admins")), "/WEB-INF/pageRefused.xhtml");
        assertEquals(onSite(site, () -> admin.hostFor("admins")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> admin.hostFor("metrics")), "/WEB-INF/pageRefused.xhtml",
                "an org admin is not a site admin");
        assertEquals(onSite(site, () -> siteAdmin().hostFor("metrics")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("nope")), "/WEB-INF/noSuchPage.xhtml");
        assertFalse(visitor.canView(orgId, null), "no entry is nobody's to see");
        assertFalse(commandsFor(savedPerson()).canView(orgId, admin.pageOf(orgId, "admins")),
                "another org's admin is no admin here");
    }

    /**
     * A page for site admins is theirs alone: an org admin cannot make one, does not see it on Menus and Pages,
     * and cannot change, move or delete it, so the gate cannot be lowered from under the site admins.
     */
    @Test
    public void onlyASiteAdminMakesOrManagesASiteAdminsPage() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);

        assertTrue(addPage(admin, orgId, "Day 1", "day-1", "HIDDEN"));
        assertFalse(admin.setAccess(orgId, "day-1", "SITE_ADMINS", null), "an org admin cannot make one");
        assertFalse(admin.accessChoicesFor(orgId, null).contains("SITE_ADMINS"));
        assertTrue(siteAdmin().accessChoicesFor(orgId, null).contains("SITE_ADMINS"));
        assertTrue(addPage(siteAdmin(), orgId, "Metrics", "metrics", "HIDDEN"));
        assertTrue(siteAdmin().setAccess(orgId, "metrics", "SITE_ADMINS", null));

        assertEquals(names(admin.shelfOf(orgId)), List.of("day-1"));
        assertNull(admin.rowOf(orgId, "metrics"));
        assertEquals(names(siteAdmin().shelfOf(orgId)), List.of("day-1", "metrics"));
        assertFalse(admin.rename(orgId, "metrics", "Open now"));
        assertFalse(admin.setAccess(orgId, "metrics", "EVERYONE", null));
        assertFalse(admin.setHidden(orgId, "metrics", false));
        assertFalse(admin.moveTo(orgId, "metrics", "@about", null));
        assertFalse(admin.removeEntry(orgId, "metrics"));
        assertEquals(siteAdmin().pageOf(orgId, "metrics").who(), SitePage.Access.SITE_ADMINS);
        assertEquals(siteAdmin().pageOf(orgId, "day-1").who(), SitePage.Access.EVERYONE);

        assertTrue(siteAdmin().setAccess(orgId, "metrics", "ORG_ADMINS", null));
        assertEquals(admin.rowOf(orgId, "metrics").who(), SitePage.Access.ORG_ADMINS);
        assertTrue(admin.rename(orgId, "metrics", "Numbers"), "his to manage now, and a new title");
        assertEquals(admin.rowOf(orgId, "metrics").who(), SitePage.Access.ORG_ADMINS, "keeps the page's gate");
        assertEquals(admin.accessLabel("ORG_ADMINS"), "This organization's admins");
        assertEquals(admin.accessLabel(null), "Everyone, signed in or not");
    }

    /** Earlier and Later in an org admin's menu pass over the site admins' row they cannot see, never stall on it. */
    @Test
    public void anOrgAdminsMovesSkipThePageTheyCannotSee() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(addPage(admin, orgId, "Day 1", "day-1", "ABOUT"));
        assertTrue(addPage(siteAdmin(), orgId, "Metrics", "metrics", "ABOUT"));
        assertTrue(siteAdmin().setAccess(orgId, "metrics", "SITE_ADMINS", null));
        assertTrue(addPage(admin, orgId, "Day 2", "day-2", "ABOUT"));
        assertTrue(admin.canMoveBy(orgId, "day-1", 1), "day 2 is its visible neighbor");
        assertTrue(admin.moveBy(orgId, "day-1", 1));
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("day-2", "day-1"), "the two he sees swapped");
        assertTrue(names(siteAdmin().childrenOf(orgId, "@about")).containsAll(List.of("day-2", "metrics", "day-1")),
                "and the one he does not see is still in the menu");
        assertFalse(admin.canMoveBy(orgId, "day-1", 1), "nothing he can see after it");
        assertTrue(siteAdmin().canMoveBy(orgId, "day-1", -1));
    }

    /**
     * The sidebar rule: a page's own Show or Hide wins over the organization's on or off, a page with no choice
     * follows the organization, and an organization that forces it off hides it everywhere (there is no forced on).
     */
    @Test
    public void aPageChoosesItsSidebarUnlessTheOrganizationForcesItOff() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(addPage(admin, orgId, "Plain", "plain", "HIDDEN"));
        assertTrue(addPage(admin, orgId, "Wide", "wide", "HIDDEN"));
        assertTrue(admin.setSidebar(orgId, "wide", "HIDE"));
        assertTrue(addPage(admin, orgId, "Side", "side", "HIDDEN"));
        assertTrue(admin.setSidebar(orgId, "side", "SHOW"));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");

        assertTrue(onSite(site, () -> admin.sidebarFor("plain")), "the default is on");
        assertFalse(onSite(site, () -> admin.sidebarFor("wide")));
        assertTrue(onSite(site, () -> admin.sidebarFor("side")));
        assertTrue(onSite(site, () -> admin.sidebarFor("nope")), "not an Editable Page: the template's own default");
        assertTrue(admin.showSidebar(orgId, null), "what a page with no choice of its own gets");

        setSidebar(orgId, KnownSettings.SIDEBAR_OFF);
        assertFalse(onSite(site, () -> admin.sidebarFor("plain")), "off is the new default");
        assertTrue(onSite(site, () -> admin.sidebarFor("side")), "a page's own Show still wins");
        assertFalse(admin.sidebarForcedOff(orgId));
        assertFalse(admin.showSidebar(orgId, null));

        setSidebar(orgId, KnownSettings.SIDEBAR_FORCED_OFF);
        assertFalse(onSite(site, () -> admin.sidebarFor("side")), "forced off overrides a page's Show");
        assertTrue(admin.sidebarForcedOff(orgId));

        assertTrue(admin.rename(orgId, "side", "Aside"), "another change of the row");
        assertEquals(admin.pageOf(orgId, "side").side(), SitePage.Sidebar.SHOW, "keeps the page's own choice");
        assertTrue(admin.setSidebar(orgId, "side", "DEFAULT"));
        assertNull(admin.pageOf(orgId, "side").sidebar(), "the default is stored as nothing, as before the choice");
        assertEquals(SitePage.Sidebar.from("SIDEWAYS"), SitePage.Sidebar.DEFAULT, "unknown follows the default");
        assertEquals(admin.pageOf(orgId, "wide").withTitles(Map.of()).side(), SitePage.Sidebar.HIDE,
                "every copy keeps the choice");
    }

    private static void setSidebar(final String orgId, final String rule) {
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).saveOrgSettings(orgId,
                Map.of(KnownSettings.SITE_PAGES_SIDEBAR.getName(), rule)));
    }

    @Test
    public void theRefusalSendsAVisitorToSignInAndAReaderHome() {
        assertTrue(new SitePageCommands(() -> Caller.of(null)).refusedUrl().startsWith("/account/login.jsf?to="));
        assertTrue(commandsFor(savedPerson()).refusedUrl().startsWith("/?error="));
    }

    @Test
    public void accessReadsBlankAsEveryoneAndUnknownAsSiteAdmins() throws Exception {
        assertEquals(SitePage.Access.from(null), SitePage.Access.EVERYONE);
        assertEquals(SitePage.Access.from(" "), SitePage.Access.EVERYONE);
        assertEquals(SitePage.Access.from(" ORG_ADMINS "), SitePage.Access.ORG_ADMINS);
        assertEquals(SitePage.Access.from("STAFF"), SitePage.Access.SITE_ADMINS, "an unknown gate fails closed");
        final SitePage open = new SitePage("a", "A", null, "ABOUT", Map.of(), "EVERYONE");
        assertNull(open.access(), "an open page stores no access, exactly as before the gate");
        final ObjectMapper json = new ObjectMapper();
        assertFalse(json.writeValueAsString(open).contains("access"));
        final SitePage gated = open.withAccess(SitePage.Access.SIGNED_IN);
        assertEquals(json.readValue(json.writeValueAsString(gated), SitePage.class), gated);
        assertEquals(json.readValue("{\"name\":\"a\",\"title\":\"A\",\"placement\":\"ABOUT\"}",
                SitePage.class).who(), SitePage.Access.EVERYONE, "an older row reads as open");
        assertEquals(gated.withDetails("B", null, Placement.HELP).who(), SitePage.Access.SIGNED_IN);
        assertEquals(gated.withTitles(Map.of("es", "B")).who(), SitePage.Access.SIGNED_IN);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The menu tree's own rows (a custom menu, a built-in) are no pages or links: the page list and the page
     * host pass them over, and a write leaves them stored.
     */
    @Test
    public void menuAndBuiltInRowsStayOutOfThePageList() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final String link = "link-0000000a";
        final Organization stored = reread(org);
        stored.setSitePages(List.of(SitePage.builtIn(SitePage.BuiltIn.HELP).withPlacement(Placement.HELP),
                new SitePage("a", "A", null, "ABOUT"),
                SitePage.builtIn(SitePage.BuiltIn.ABOUT).withPlacement(Placement.ABOUT),
                new SitePage(link, "Link", "/pay", "HELP"), new SitePage("b", "B", null, "ABOUT"),
                SitePage.menu("menu-00000001", "Resources").withPlacement(Placement.ABOUT)));
        assertTrue(dao.saveOrganization(stored));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");

        assertEquals(names(admin.pagesOf(orgId)), List.of("a", link, "b"));
        assertEquals(admin.entryCount(orgId), 3);
        assertEquals(names(onSite(site, () -> admin.menuChildren(ABOUT))), List.of("a", "b"));
        assertEquals(names(onSite(site, () -> admin.menuChildren(HELP))), List.of(link, "@pay"));
        assertNull(admin.pageOf(orgId, "@about"));
        assertEquals(onSite(site, () -> admin.hostFor("menu-00000001")), "/WEB-INF/noSuchPage.xhtml");
        assertEquals(onSite(site, () -> admin.hostFor("@help")), "/WEB-INF/noSuchPage.xhtml");

        assertFalse(admin.addPageIn(orgId, "Clash", "menu-00000001", "@about"), "its name is taken all the same");
        assertTrue(admin.removeEntry(orgId, "a"));
        assertEquals(names(reread(org).getSitePages()), List.of("@home", "@help", "@about", "@trips", "@store",
                "@admin", link, "b", "menu-00000001", "@donate", "@pay"),
                "the tree rows stay where they were, and the write stored the built-in rows the list lacked");
        assertEquals(reread(org).getSitePages().get(8), SitePage.menu("menu-00000001", "Resources")
                .withPlacement(Placement.HIDDEN), "a menu is never mirrored into About for an older build");
    }

    /**
     * A page for the holders of a privilege: they and the Org Editor who manages it see it. An admin of the
     * organization holds no privilege by being one, and another organization's holder holds none here.
     */
    @Test
    public void aPrivilegePageAdmitsItsHoldersAndTheOrgEditor() throws Exception {
        final Person editor = savedPerson();
        final Person orgAdmin = savedPerson();
        final Person holder = savedPerson();
        final Person elsewhere = savedPerson();
        final Organization org = hostedOrgWithAdmin(editor);
        final String orgId = org.getId().getValue();
        TenancyFixtures.addMember(org, holder);
        TenancyFixtures.grantPeopleAdmin(org, holder);
        TenancyFixtures.addMember(org, orgAdmin);
        TenancyFixtures.makeOrgAdmin(org, orgAdmin);
        TenancyFixtures.orgWithAdmin(elsewhere, PrivilegeCommands.PEOPLE_ADMIN, PrivilegeCommands.EDITOR);
        final SitePage staff = new SitePage("staff", "Staff", null, "ABOUT").withAccess(SitePage.Access.PRIVILEGE)
                .withPrivilege("peopleAdmin");

        assertTrue(commandsFor(holder).canView(orgId, staff));
        assertTrue(commandsFor(editor).canView(orgId, staff), "the Org Editor manages the page");
        assertFalse(commandsFor(orgAdmin).canView(orgId, staff), "an admin without the privilege");
        assertFalse(commandsFor(elsewhere).canView(orgId, staff), "another organization's admin, holder and editor");
        assertTrue(commandsFor(orgAdmin).canView(orgId, staff.withAccess(SitePage.Access.ORG_ADMINS)),
                "a page written for the admins is still theirs");
        TenancyFixtures.grantPeopleAdmin(org, orgAdmin);
        assertTrue(commandsFor(orgAdmin).canView(orgId, staff), "an admin holds it by a grant, like anybody");
        assertTrue(siteAdmin().canView(orgId, staff));
        assertFalse(commandsFor(savedPerson()).canView(orgId, staff));
        assertFalse(new SitePageCommands(() -> Caller.of(null)).canView(orgId, staff));
        assertFalse(commandsFor(holder).canView(orgId, staff.withPrivilege(null)),
                "naming no privilege leaves it to the Org Editor: never open");
        assertFalse(commandsFor(orgAdmin).canView(orgId, staff.withPrivilege(null)));
        assertTrue(commandsFor(editor).canView(orgId, staff.withPrivilege(null)));

        assertEquals(siteAdmin().accessLabel("PRIVILEGE"), "People who hold a privilege chosen for the page");
        assertTrue(siteAdmin().accessChoicesFor(orgId, staff).contains("PRIVILEGE"),
                "a row that asks for a privilege is always offered the choice it has");
    }

    /** The built-in About and Help rows, to ask the menu what it lists inside them. */
    private static final SitePage ABOUT = SitePage.builtIn(SitePage.BuiltIn.ABOUT);
    private static final SitePage HELP = SitePage.builtIn(SitePage.BuiltIn.HELP);

    /**
     * Adds a page where these tests have always said: in About ("ABOUT") or Help ("HELP"), shown, or out of the
     * menu ("HIDDEN": at the top level, hidden).
     */
    static boolean addPage(final SitePageCommands pages, final String orgId, final String title, final String name,
            final String where) {
        final boolean hidden = "HIDDEN".equals(where);
        return pages.addPageIn(orgId, title, name, hidden ? null : "@" + where.toLowerCase(Locale.ROOT))
                && (!hidden || pages.setHidden(orgId, name.trim().toLowerCase(Locale.ROOT), true));
    }

    /** Adds a link into About ("ABOUT") or Help ("HELP"). */
    static boolean addLink(final SitePageCommands pages, final String orgId, final String title, final String url,
            final String where) {
        return pages.addLinkIn(orgId, title, url, "@" + where.toLowerCase(Locale.ROOT));
    }

    static final List<String> BUILT_INS = List.of("@home", "@about", "@trips", "@store", "@admin", "@help",
            "@donate", "@pay");

    static List<String> names(final List<SitePage> pages) {
        return pages.stream().map(SitePage::name).toList();
    }

    private List<ContentInstance> content(final String page, final Organization org) {
        return dao.getContentForSection(OrgPageBootstrap.pageKey(org.getId(), page), Cached.NO);
    }

    private List<ContentInstance> version(final String page, final Organization org, final Language language) {
        return dao.getContentForSection(PageVersions.keyFor(OrgPageBootstrap.pageKey(org.getId(), page), language),
                Cached.NO);
    }

    /** Gives {@code org} a subdomain the way a site admin does, which seeds its starter pages. */
    static Organization host(final Organization org) {
        final String slug = "pages" + RandomData.genAlpha(10).toLowerCase();
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).saveOrgEdits(org.getId().getValue(),
                org.getName(), null, null, null, null, slug));
        return reread(org);
    }

    private static Organization hostedWithStarters(final Person orgAdmin) {
        return host(orgWithAdmin(orgAdmin, PrivilegeCommands.EDITOR));
    }

    /** A hosted org whose starter pages are already gone, so a test starts from an empty list. */
    static Organization hostedOrgWithAdmin(final Person orgAdmin) throws IOException {
        final Organization stored = hostedWithStarters(orgAdmin);
        stored.setSitePages(null);
        assertTrue(DAO.getInstance().saveOrganization(stored));
        return reread(stored);
    }

    static SitePageCommands commandsFor(final Person person) {
        return new SitePageCommands(() -> TenancyFixtures.callerFor(person));
    }

    static SitePageCommands siteAdmin() {
        return new SitePageCommands(TestCallers::siteAdminHoldingNothing);
    }

    private static FacesContext installFaces(final HttpServletRequest request) {
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequest()).thenReturn(request);
        final FacesContext ctx = Mockito.mock(FacesContext.class);
        Mockito.when(ctx.getExternalContext()).thenReturn(external);
        return TestFaces.install(ctx);
    }
}
