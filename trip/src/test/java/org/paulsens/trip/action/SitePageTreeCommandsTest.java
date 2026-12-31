package org.paulsens.trip.action;

import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.SiteMenu;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.model.SitePage.Access;
import org.paulsens.trip.model.SitePage.Placement;
import org.paulsens.trip.model.SitePage.Sidebar;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.site.SiteIndex;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.SitePageCommandsTest.BUILT_INS;
import static org.paulsens.trip.action.SitePageCommandsTest.commandsFor;
import static org.paulsens.trip.action.SitePageCommandsTest.hostedOrgWithAdmin;
import static org.paulsens.trip.action.SitePageCommandsTest.names;
import static org.paulsens.trip.action.SitePageCommandsTest.siteAdmin;
import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.reread;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The menu tree of an org site, through {@code #{orgPages}}: the first write storing the tree, adding menus and
 * rows into them, the one move and its refusals, renaming, hiding, who can see a row, redirects and how the page
 * host serves them, removing, and the menu bar each reader gets.
 */
public class SitePageTreeCommandsTest {

    private final DAO dao = DAO.getInstance();

    /** The seeded organizations are read here, and a class that cleared the caches before this one took them. */
    @BeforeClass
    public void seed() {
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ the first write

    /**
     * A list from before the tree reads as the menu it was and stays stored exactly as it is until something is
     * written; the first write of any kind stores the tree, built-in rows and all, and what is stored reads back
     * as itself.
     */
    @Test
    public void anOrgIsLeftAsStoredUntilItsFirstWriteStoresTheTree() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final List<SitePage> legacy = List.of(new SitePage("about", "About Us", null, "ABOUT"),
                new SitePage("faq", "FAQ", null, "HELP"), new SitePage("novena", "Novena", null, "HIDDEN"));
        store(org, legacy);

        assertEquals(names(admin.treeOf(orgId)), List.of("@home", "@about", "@trips", "@admin", "@help", "novena"));
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("about"));
        assertEquals(names(admin.childrenOf(orgId, "@help")), List.of("faq", "@donate", "@pay"));
        assertEquals(names(admin.barOf(orgId)), List.of("@home", "@about", "@trips", "@admin", "@help"));
        assertEquals(names(admin.shelfOf(orgId)), List.of("novena"), "out of the menu before, hidden now");
        assertEquals(admin.childrenOf(orgId, null), List.of());
        assertEquals(admin.childrenOf(orgId, "about"), List.of(), "a page holds nothing");
        assertEquals(reread(org).getSitePages(), legacy, "reading stores nothing");

        assertTrue(admin.rename(orgId, "@trips", "Journeys"));
        final List<SitePage> stored = reread(org).getSitePages();
        assertEquals(names(stored), List.of("@home", "@about", "@trips", "@store", "@admin", "@help", "about", "faq",
                "novena", "@donate", "@pay"), "the first write stores the built-in rows, Store after Trips");
        assertEquals(SiteMenu.find(stored, "about"), new SitePage("about", "About Us", null, "ABOUT")
                .withParent("@about"), "with the placement an older build reads beside the tree");
        assertEquals(SiteMenu.find(stored, "novena"), new SitePage("novena", "Novena", null, "HIDDEN")
                .withHidden(true));
        assertEquals(SiteMenu.find(stored, "@trips").title(), "Journeys");
        assertEquals(SiteMenu.normalize(stored), stored, "what is stored reads back as itself");
    }

    /** Acme and Beta keep the shape every list had before the tree; Gamma is seeded as a tree with every new shape. */
    @Test
    public void theLocalFixturesKeepBothShapes() throws Exception {
        for (final String legacy : List.of(FakeData.ACME_ORG_ID, FakeData.BETA_ORG_ID)) {
            final List<SitePage> rows = dao.getOrganization(Organization.Id.from(legacy), Cached.NO).orElseThrow()
                    .getSitePages();
            assertFalse(SiteMenu.isTreeShaped(rows), "no built-in row in " + names(rows));
            assertTrue(rows.stream().allMatch(row -> row.parent() == null && !row.isHidden() && row.isEntry()));
        }
        final SitePageCommands admin = siteAdmin();
        final String gamma = FakeData.GAMMA_ORG_ID;
        final List<SitePage> stored = dao.getOrganization(Organization.Id.from(gamma), Cached.NO).orElseThrow()
                .getSitePages();
        assertEquals(SiteMenu.normalize(stored), stored, "Gamma is stored as the tree");
        assertEquals(names(admin.barOf(gamma)), List.of("@home", "@about", "@trips", "@admin", "@help",
                FakeData.GAMMA_MENU_ID));
        assertEquals(admin.titleOf(admin.rowOf(gamma, "@trips")), FakeData.GAMMA_TRIPS_TITLE, "a renamed built-in");
        assertEquals(names(admin.shelfOf(gamma)), List.of("metrics", FakeData.GAMMA_HIDDEN_PAGE));
        assertEquals(names(admin.childrenOf(gamma, FakeData.GAMMA_MENU_ID)), List.of("link-6a3e1c92",
                FakeData.GAMMA_PRIVILEGE_PAGE, FakeData.GAMMA_REDIRECT_PAGE, FakeData.GAMMA_SUBMENU_ID));
        assertEquals(names(admin.childrenOf(gamma, FakeData.GAMMA_SUBMENU_ID)),
                List.of(FakeData.GAMMA_SUBMENU_PAGE));
        final SitePage staff = admin.rowOf(gamma, FakeData.GAMMA_PRIVILEGE_PAGE);
        assertEquals(admin.restrictionLabel(staff), "People with the People Admin privilege");
        assertFalse(commandsFor(savedPerson()).canView(gamma, staff), "nobody is seeded with it there");
        final SitePage story = admin.rowOf(gamma, FakeData.GAMMA_REDIRECT_PAGE);
        assertEquals(admin.redirectLabel(gamma, story), "About Us");
        assertFalse(admin.redirectBroken(gamma, story));
        final SiteContext site = SiteContext.org(Organization.Id.from(gamma), FakeData.GAMMA_SLUG,
                "gamma.unitetrip.com");
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));
        assertEquals(onSite(site, () -> visitor.hostFor(FakeData.GAMMA_REDIRECT_PAGE)),
                "/WEB-INF/pageRedirect.xhtml");
        assertEquals(onSite(site, () -> visitor.redirectUrl(FakeData.GAMMA_REDIRECT_PAGE)), "/p/about");
        assertEquals(names(onSite(site, visitor::getMenuTop)), List.of("@home", "@about", "@trips", "@admin",
                "@help", FakeData.GAMMA_MENU_ID));
        assertEquals(names(onSite(site, () -> visitor.menuChildren(admin.rowOf(gamma, FakeData.GAMMA_MENU_ID)))),
                List.of("link-6a3e1c92", FakeData.GAMMA_REDIRECT_PAGE, FakeData.GAMMA_SUBMENU_ID),
                "the staff page is the admins' and the People Admins' alone");
        assertEquals(names(onSite(site, () -> visitor.menuChildren(admin.rowOf(gamma, "@help")))),
                List.of("@donate", "@pay", "link-6a3e1c93"), "Donate and Make Payment where their rows are");
        assertEquals(onSite(site, () -> visitor.hrefOf(admin.rowOf(gamma, "@donate"))),
                FakeData.GAMMA_DONATE_URL);
        // Not asserted: the seeded pages' starter text. The seed itself throws when it cannot write one, and the
        // suite shares one content store that other classes empty, after which a re-seed leaves the organizations
        // (and so their pages' text) alone because they are still there.
    }

    // ------------------------------------------------------------------ adding

    @Test
    public void menusPagesAndLinksAreAddedIntoTheMenuAsked() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);

        final Map<String, Object> request = new HashMap<>();
        final String added = TestWaits.captureStdout(() -> assertEquals(TestFaces.growlsOf(request,
                () -> assertTrue(admin.addMenu(orgId, " Resources ", ""))), List.of("Added \"Resources\".")));
        final String menu = (String) request.get("orgPagesAdded");
        assertTrue(SitePage.isMenuId(menu), "the page learns the generated name: " + menu);
        assertTrue(added.contains("Menu 'Resources' (" + menu + ") added"), added);
        assertEquals(admin.addedName(), "", "off a request there is nothing to remember");
        assertEquals(names(admin.treeOf(orgId)), List.of("@home", "@about", "@trips", "@admin", "@help", menu),
                "a blank parent (what a page sends for none) is the top level");
        assertEquals(names(reread(org).getSitePages()).subList(0, 6), BUILT_INS.subList(0, 6),
                "the first added row stores the built-in rows, the Store row the admin tree leaves out included");

        assertTrue(admin.addMenu(orgId, "Guides", menu));
        final String sub = admin.childrenOf(orgId, menu).get(0).name();
        assertFalse(admin.addMenu(orgId, "Too deep", sub), "one sub-menu level");
        assertFalse(admin.addMenu(orgId, "In Trips", "@trips"), "Trips fills itself in");
        assertFalse(admin.addMenu(orgId, " ", null), "a menu needs a title");
        assertTrue(admin.canHold(orgId, menu) && admin.canHoldMenu(orgId, menu));
        assertTrue(admin.canHold(orgId, sub));
        assertFalse(admin.canHoldMenu(orgId, sub));
        assertTrue(admin.canHold(orgId, "@about") && admin.canHoldMenu(orgId, "@help"));
        assertFalse(admin.canHold(orgId, "@trips") || admin.canHold(orgId, "@donate") || admin.canHold(orgId, "x"));
        assertFalse(admin.canHoldMenu(orgId, "nope"));

        // The page selects what the request remembers: the address as STORED (trimmed, lower case), never as
        // typed, so the panel's next save finds the row it just added.
        final Map<String, Object> typed = new HashMap<>();
        TestFaces.growlsOf(typed, () -> assertTrue(admin.addPageIn(orgId, "Packing List", " Packing ", sub)));
        assertEquals(typed.get("orgPagesAdded"), "packing");
        assertNull(admin.rowOf(orgId, " Packing "), "no row under the typed form");
        assertTrue(admin.addPageIn(orgId, "Top", "top", null));
        assertTrue(admin.addLinkIn(orgId, "Give", "https://example.org/give", "@help"));
        assertTrue(admin.addLinkIn(orgId, "Partner", "/partners", menu));
        assertEquals(names(admin.childrenOf(orgId, sub)), List.of("packing"));
        final SitePage packing = admin.rowOf(orgId, "packing");
        assertEquals(packing, new SitePage("packing", "Packing List", null, "HIDDEN").withParent(sub),
                "shown, open to everyone, and out of the About and Help an older build knows");
        assertFalse(admin.rowOf(orgId, "top").isHidden(), "a page added at the top level shows in the menu bar");
        assertEquals(dao.getContentForSection(OrgPageBootstrap.pageKey(org.getId(), "packing"), Cached.NO).size(), 1,
                "a new page is never blank");
        final List<String> help = names(admin.childrenOf(orgId, "@help"));
        assertEquals(help.subList(1, 3), List.of("@donate", "@pay"));
        assertTrue(help.get(0).startsWith("link-"), "a row added to Help lands above Donate and Make Payment");
        assertEquals(admin.rowOf(orgId, help.get(0)).where(), Placement.HELP, "where an older build shows it too");

        assertFalse(admin.addPageIn(orgId, "Nowhere", "nowhere", "menu.00000000"), "no such menu");
        assertFalse(admin.addPageIn(orgId, "In a page", "inside", "top"), "a page holds nothing");
        assertFalse(admin.addPageIn(orgId, "Home", "home", menu), "a reserved address");
        assertFalse(admin.addPageIn(orgId, "Bad", "Not A Name", menu));
        assertFalse(admin.addPageIn(orgId, "Again", "top", menu), "an address is unique within the site");
        assertFalse(admin.addLinkIn(orgId, "Bad", "javascript:alert(1)", menu));
        assertFalse(commandsFor(savedPerson()).addMenu(orgId, "Theirs", null), "an outsider");
        assertNull(admin.rowOf(orgId, "nowhere"));
        assertNull(admin.rowOf(orgId, null));

        assertEquals(admin.suggestName(orgId, "  Our Story! (2027) "), "our-story-2027");
        assertEquals(admin.suggestName(orgId, "Top"), "top-2", "numbered when the address is taken");
        assertEquals(admin.suggestName(orgId, "Home"), "home-2", "or reserved");
        assertEquals(admin.suggestName(orgId, "2027"), "page");
        assertEquals(admin.suggestName(orgId, null), "page");
        assertTrue(OrgPageBootstrap.isPageName(admin.suggestName(orgId, "x".repeat(80) + " tail")));
    }

    @Test
    public void aSiteHasAMenuLimitAndThePageLimitCountsPagesAndLinksOnly() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final List<SitePage> rows = new ArrayList<>();
        for (int i = 0; i < SitePageCommands.MAX_MENUS - 1; i++) {
            rows.add(SitePage.menu(String.format("menu.%08x", i), "Menu " + i));
        }
        for (int i = 0; i < SitePageCommands.MAX_PAGES - 1; i++) {
            rows.add(new SitePage("p" + i, "Page " + i, null, "HIDDEN"));
        }
        store(org, rows);

        assertTrue(admin.addPageIn(orgId, "Last page", "last", "menu.00000000"),
                "the menus and the built-in rows take none of the room for pages");
        assertFalse(admin.addPageIn(orgId, "One more", "one-more", null), "the pages are full");
        assertFalse(admin.addLinkIn(orgId, "One more", "/pay", null));
        assertTrue(admin.addMenu(orgId, "Last menu", null), "a full page list still takes a menu");
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.addMenu(orgId, "One more", null))),
                List.of("Too many menus: A site may have at most 20 menus of its own. Remove one first."));
    }

    // ------------------------------------------------------------------ moving

    /** The one move: by name, into a menu and before a row of it, refused by rule with the reason. */
    @Test
    public void aRowMovesByNameAndARefusalSaysWhy() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final String top = "menu.0000000a";
        final String sub = "menu.0000000b";
        final String other = "menu.0000000c";
        store(org, treeOf(List.of(new SitePage("a", "A", null, null).withParent("@about"),
                new SitePage("b", "B", null, null).withParent("@about"),
                new SitePage("c", "C", null, null).withParent("@about"),
                SitePage.menu(top, "Top"), SitePage.menu(sub, "Sub").withParent(top),
                new SitePage("deep", "Deep", null, null).withParent(sub), SitePage.menu(other, "Other"),
                new SitePage("quiet", "Quiet", null, null).withHidden(true))));

        assertTrue(admin.moveTo(orgId, "c", "@about", "a"));
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("c", "a", "b"), "before a row of its menu");
        assertTrue(admin.moveTo(orgId, "c", "@about", ""));
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("a", "b", "c"), "no row named: the end");
        assertTrue(admin.moveTo(orgId, "c", "@about", "c"), "before itself: where it is");
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("a", "b", "c"));

        final String moved = TestWaits.captureStdout(() -> assertTrue(admin.moveTo(orgId, "a", null, null)));
        assertTrue(moved.contains("Editable page 'A' (a) moved (menu @about -> none)"), moved);
        final List<SitePage> stored = reread(org).getSitePages();
        assertNull(SiteMenu.find(stored, "a").parent(), "out of About it stays: its old placement is not read back");
        assertFalse(SiteMenu.find(stored, "a").isHidden(), "and a move hides nothing");
        assertEquals(SiteMenu.find(stored, "a").where(), Placement.HIDDEN, "an older build has no top level");
        assertEquals(SiteMenu.normalize(stored), stored);
        assertTrue(admin.moveTo(orgId, "a", sub, "deep"));
        assertEquals(names(admin.childrenOf(orgId, sub)), List.of("a", "deep"));
        assertTrue(admin.moveTo(orgId, "quiet", top, null));
        assertTrue(admin.rowOf(orgId, "quiet").isHidden(), "a hidden page dropped into a menu stays hidden");
        assertTrue(admin.moveTo(orgId, sub, other, null), "a sub-menu moves to another top-level menu");
        assertEquals(admin.rowOf(orgId, "deep").parent(), sub, "and takes its rows along");
        assertTrue(admin.moveTo(orgId, sub, top, "quiet"));

        assertEquals(admin.moveRefusal(orgId, "b", top), "");
        assertEquals(admin.moveRefusal(orgId, "@trips", "@about"), "Trips is built in and stays where it is.");
        assertEquals(admin.moveRefusal(orgId, "@pay", ""), "Make Payment is built in and stays where it is.");
        assertEquals(admin.moveRefusal(orgId, "b", "@trips"), "Trips cannot hold other items.");
        assertEquals(admin.moveRefusal(orgId, "b", "c"), "C cannot hold other items.");
        assertEquals(admin.moveRefusal(orgId, top, sub), "A menu cannot go inside itself.");
        assertEquals(admin.moveRefusal(orgId, top, top), "A menu cannot go inside itself.");
        assertEquals(admin.moveRefusal(orgId, other, sub), "A menu can sit one level down at most, and a menu that"
                + " holds a sub-menu stays at the top level.");
        assertEquals(admin.moveRefusal(orgId, top, "@about"), admin.moveRefusal(orgId, other, sub),
                "a menu holding a sub-menu cannot become one");
        assertEquals(admin.moveRefusal(orgId, "b", "menu.99999999"),
                "That page is no longer on this site. Reload the page.");
        assertEquals(admin.moveRefusal(orgId, "nope", top), "That page is no longer on this site. Reload the page.");
        for (final String[] refused : new String[][] {{"@trips", "@about"}, {"@pay", null}, {"b", "@trips"},
            {"b", "c"}, {top, sub}, {other, sub}, {top, "@about"}, {"b", "menu.99999999"}, {"nope", top}}) {
            assertFalse(admin.moveTo(orgId, refused[0], refused[1], null), refused[0] + " into " + refused[1]);
        }
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.moveTo(orgId, "b", "@trips", null))),
                List.of("Cannot move it there: Trips cannot hold other items."));
        assertFalse(admin.moveTo(orgId, "b", top, "c"), "the row to land before is not in that menu");
        assertFalse(admin.moveTo(orgId, "b", top, "gone"));
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("b", "c"), "a refused move moves nothing");
        assertFalse(commandsFor(savedPerson()).moveTo(orgId, "b", top, null), "an outsider");
        assertFalse(admin.moveTo(orgId, "@donate", "@help", "c"), "c is no row of Help");
        assertEquals(admin.rowOf(orgId, "@donate").parent(), "@help");

        assertEquals(names(admin.moveTargets(orgId, "b")), List.of("@help", top, sub, other),
                "every menu that may hold it but its own");
        assertEquals(names(admin.moveTargets(orgId, sub)), List.of("@about", "@help", other));
        assertEquals(admin.moveTargets(orgId, top), List.of(), "a menu holding a sub-menu stays at the top");
        assertEquals(admin.moveTargets(orgId, "@trips"), List.of());
        assertEquals(admin.moveTargets(orgId, "nope"), List.of());
        assertTrue(admin.canMoveToTop(orgId, "b") && admin.canMoveToTop(orgId, sub));
        assertFalse(admin.canMoveToTop(orgId, top) || admin.canMoveToTop(orgId, "@pay")
                || admin.canMoveToTop(orgId, "nope"));
        assertEquals(admin.pathLabel(orgId, admin.rowOf(orgId, sub)), "Top > Sub");
        assertEquals(admin.pathLabel(orgId, admin.rowOf(orgId, top)), "Top");
        assertEquals(admin.pathLabel(orgId, admin.rowOf(orgId, "@donate")), "Help > Donate");
        assertEquals(admin.pathLabel(orgId, null), "");
    }

    @Test
    public void earlierAndLaterStepAmongTheRowsOfOneMenu() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        store(org, treeOf(List.of(new SitePage("a", "A", null, null).withParent("@about"),
                new SitePage("secret", "Secret", null, null).withParent("@about").withAccess(Access.SITE_ADMINS),
                new SitePage("b", "B", null, null).withParent("@about"),
                new SitePage("c", "C", null, null).withParent("@about"))));

        assertTrue(admin.canMoveBy(orgId, "a", 1));
        assertFalse(admin.canMoveBy(orgId, "a", -1));
        assertFalse(admin.canMoveBy(orgId, "c", 1));
        assertFalse(admin.canMoveBy(orgId, "a", 0));
        assertFalse(admin.canMoveBy(orgId, "secret", 1), "not a row of an org admin's tree");
        assertFalse(admin.canMoveBy(orgId, "nope", 1));
        assertTrue(admin.moveBy(orgId, "a", 1));
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("b", "a", "c"),
                "past the neighbor the admin sees");
        assertTrue(admin.moveBy(orgId, "a", 5), "later is one step whatever the number");
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("b", "c", "a"));
        assertTrue(admin.moveBy(orgId, "a", 1), "the end of its menu is a no-op, still a success");
        assertTrue(admin.moveBy(orgId, "a", 0));
        assertTrue(admin.moveBy(orgId, "a", -1));
        assertTrue(admin.moveBy(orgId, "a", -1));
        assertTrue(admin.moveBy(orgId, "a", -1));
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("a", "b", "c"));
        assertEquals(names(siteAdmin().childrenOf(orgId, "@about")).size(), 4, "the page he cannot see is kept");
        assertFalse(admin.moveBy(orgId, "secret", 1));
        assertTrue(admin.moveBy(orgId, "@help", -1), "a built-in menu is reordered like any row");
        assertEquals(names(admin.treeOf(orgId)), List.of("@home", "@about", "@trips", "@help", "@admin"));
        assertTrue(admin.moveBy(orgId, "@pay", -1), "and so are Donate and Make Payment, within Help");
        assertEquals(names(admin.childrenOf(orgId, "@help")), List.of("@pay", "@donate"));
    }

    /**
     * A step is one VISIBLE place. The hidden pages and links of the top level are on the shelf, not in the bar
     * the admin page draws, so Earlier and Later step over them: the last bar row has no Later, and a row is
     * never "moved" past a neighbor nobody sees (a save and an audit line for nothing).
     */
    @Test
    public void earlierAndLaterStepOverTheShelvedRowsOfTheTopLevel() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        // A list from before the tree with two out-of-menu pages: they read as hidden top-level rows, after Help.
        store(org, List.of(new SitePage("day-1", "Day 1", null, "HIDDEN"),
                new SitePage("day-2", "Day 2", null, "HIDDEN")));
        assertEquals(names(admin.barOf(orgId)), List.of("@home", "@about", "@trips", "@admin", "@help"));
        assertEquals(names(admin.shelfOf(orgId)), List.of("day-1", "day-2"));

        assertFalse(admin.canMoveBy(orgId, "@help", 1), "Help is the last row of the bar");
        final Object version = reread(org).getVersion();
        assertTrue(admin.moveBy(orgId, "@help", 1), "the end of the bar is a no-op, still a success");
        assertEquals(reread(org).getVersion(), version, "and nothing was saved for it");
        assertFalse(admin.canMoveBy(orgId, "day-1", 1), "a shelf row has no place to step from");

        // A new menu lands at the end of the top level, after the shelved pages: ONE step takes it past Help.
        assertTrue(admin.addMenu(orgId, "Resources", null));
        final String menu = admin.barOf(orgId).getLast().name();
        assertEquals(names(admin.barOf(orgId)), List.of("@home", "@about", "@trips", "@admin", "@help", menu));
        assertTrue(admin.canMoveBy(orgId, menu, -1));
        assertFalse(admin.canMoveBy(orgId, menu, 1));
        assertTrue(admin.moveBy(orgId, menu, -1));
        assertEquals(names(admin.barOf(orgId)), List.of("@home", "@about", "@trips", "@admin", menu, "@help"),
                "one click, one visible place");

        // A shelved row BETWEEN two bar rows is stepped over in both directions, and stays where it is.
        assertTrue(admin.moveTo(orgId, "day-1", null, "@help"));
        assertEquals(names(admin.treeOf(orgId)),
                List.of("@home", "@about", "@trips", "@admin", menu, "day-1", "@help", "day-2"));
        assertTrue(admin.moveBy(orgId, menu, 1));
        assertEquals(names(admin.barOf(orgId)), List.of("@home", "@about", "@trips", "@admin", "@help", menu));
        assertTrue(admin.moveBy(orgId, menu, -1));
        assertEquals(names(admin.barOf(orgId)), List.of("@home", "@about", "@trips", "@admin", menu, "@help"));
        assertEquals(names(admin.shelfOf(orgId)), List.of("day-1", "day-2"), "the shelf is as it was");
    }

    // ------------------------------------------------------------------ titles

    @Test
    public void aRowIsRenamedAndABuiltInGoesBackToItsOwnLabel() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "Mission", "mission", "@about"));
        assertTrue(admin.addMenu(orgId, "Resources", null));
        final String menu = admin.treeOf(orgId).get(5).name();

        final String renamed = TestWaits.captureStdout(
                () -> assertTrue(admin.rename(orgId, "mission", "  Our Mission ")));
        assertTrue(renamed.contains("Editable page 'Mission' (mission) renamed (title Mission -> Our Mission)"),
                renamed);
        assertEquals(admin.rowOf(orgId, "mission").title(), "Our Mission");
        assertTrue(admin.rename(orgId, menu, "Library"));
        assertEquals(admin.titleOf(admin.rowOf(orgId, menu)), "Library");
        assertFalse(admin.rename(orgId, "mission", " "), "a page needs a title");
        assertFalse(admin.rename(orgId, menu, null));
        assertFalse(admin.rename(orgId, "mission", "x".repeat(SitePageCommands.MAX_TITLE + 1)));
        assertTrue(admin.rename(orgId, "mission", "x".repeat(SitePageCommands.MAX_TITLE)));
        assertFalse(admin.rename(orgId, "nope", "Title"));
        assertFalse(commandsFor(savedPerson()).rename(orgId, "mission", "Theirs"));

        final SitePage trips = admin.rowOf(orgId, "@trips");
        assertEquals(admin.titleOf(trips), "Trips", "a built-in nobody renamed shows the application's label");
        assertEquals(admin.labelOf(trips, "common.trips"), "Trips");
        assertEquals(admin.labelOf(null, "common.help"), "Help", "a site with no row for it");
        final String journeys = TestWaits.captureStdout(() -> assertTrue(admin.rename(orgId, "@trips", "Journeys")));
        assertTrue(journeys.contains("Menu 'Trips' (@trips) renamed (title none -> Journeys)"), journeys);
        assertEquals(admin.labelOf(admin.rowOf(orgId, "@trips"), "common.trips"), "Journeys");
        assertEquals(admin.titleOf(admin.rowOf(orgId, "@trips")), "Journeys");
        assertTrue(admin.rename(orgId, "@admin", "Office"), "Admin is renamed like any built-in");
        assertTrue(admin.rename(orgId, "@trips", " "), "a blank title on a built-in restores its label");
        assertNull(admin.rowOf(orgId, "@trips").title());
        assertEquals(admin.titleOf(admin.rowOf(orgId, "@trips")), "Trips");
        assertNull(admin.titleOf(null));
    }

    @Test
    public void titlesInTheSitesOtherLanguagesAreSetOneAtATime() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "Mission", "mission", "@about"));
        assertFalse(admin.setTitleIn(orgId, "mission", "es", "Misión"), "a one-language site offers no other");
        languages(orgId, "en,es");
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");

        assertTrue(admin.setTitleIn(orgId, "mission", " es ", " Misión "));
        assertEquals(admin.rowOf(orgId, "mission").titles(), Map.of("es", "Misión"));
        assertTrue(admin.setTitleIn(orgId, "@trips", "es", "Peregrinaciones"), "a built-in takes them too");
        assertEquals(onSite(site, Language.Spanish.getLocale(),
                () -> admin.labelOf(admin.rowOf(orgId, "@trips"), "common.trips")), "Peregrinaciones");
        assertEquals(onSite(site, Language.English.getLocale(),
                () -> admin.titleOf(admin.rowOf(orgId, "@trips"))), "Trips", "the default language keeps the label");
        assertEquals(onSite(site, Language.Spanish.getLocale(),
                () -> admin.titleOf(admin.rowOf(orgId, "@help"))), "Ayuda", "in the reader's language");
        assertFalse(admin.setTitleIn(orgId, "mission", "hr", "Misija"), "not a language the site offers");
        assertFalse(admin.setTitleIn(orgId, "mission", "en", "Mission"), "the default language is the title itself");
        assertFalse(admin.setTitleIn(orgId, "mission", null, "Mission"));
        assertFalse(admin.setTitleIn(orgId, "mission", "es", "x".repeat(SitePageCommands.MAX_TITLE + 1)));
        assertFalse(admin.setTitleIn(orgId, "nope", "es", "Nada"));
        assertTrue(admin.setTitleIn(orgId, "mission", "es", " "), "a blank title clears it");
        assertEquals(admin.rowOf(orgId, "mission").titles(), Map.of());

        // A title stored for the default language (from before it became the default) is what its readers see:
        // renaming replaces it, as the settings dialog does; a rename to the same title leaves it.
        assertTrue(admin.setTitleIn(orgId, "mission", "es", "Misión"));
        languages(orgId, "es,en");
        assertTrue(admin.rename(orgId, "mission", "Mission"));
        assertEquals(admin.rowOf(orgId, "mission").titles(), Map.of("es", "Misión"), "the same title: kept");
        assertTrue(admin.rename(orgId, "mission", "Nuestra misión"));
        assertEquals(admin.rowOf(orgId, "mission").titles(), Map.of(), "a new title replaces it");
    }

    // ------------------------------------------------------------------ hiding and access

    @Test
    public void anyRowButAdminIsHiddenAndAHiddenPageIsStillServed() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "Mission", "mission", "@about"));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));

        final String hidden = TestWaits.captureStdout(() -> assertTrue(admin.setHidden(orgId, "mission", true)));
        assertTrue(hidden.contains("Editable page 'Mission' (mission) hidden (hidden false -> true)"), hidden);
        assertTrue(admin.isHidden(admin.rowOf(orgId, "mission")));
        assertEquals(admin.rowOf(orgId, "mission").where(), Placement.HIDDEN, "out of an older build's About too");
        assertEquals(admin.rowOf(orgId, "mission").parent(), "@about", "it keeps its place for when it is shown");
        assertEquals(onSite(site, () -> visitor.hostFor("mission")), "/WEB-INF/contentPage.xhtml");
        assertEquals(names(onSite(site, visitor::getMenuTop)), List.of("@home", "@trips", "@admin", "@help"),
                "About has nothing left to show");
        assertTrue(admin.setHidden(orgId, "mission", false));
        assertFalse(admin.isHidden(admin.rowOf(orgId, "mission")));
        assertEquals(admin.rowOf(orgId, "mission").where(), Placement.ABOUT);

        assertTrue(admin.setHidden(orgId, "@trips", true));
        assertTrue(admin.setHidden(orgId, "@home", true));
        assertEquals(names(onSite(site, visitor::getMenuTop)), List.of("@about", "@admin", "@help"));
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.setHidden(orgId, "@admin", true))),
                List.of("Cannot hide it: Admin always stays in the menu, so nobody loses the way back here."));
        assertTrue(admin.setHidden(orgId, "@admin", false), "showing what is shown is no refusal");
        assertFalse(siteAdmin().setHidden(orgId, "@admin", true), "nobody hides Admin");
        assertFalse(admin.setAccess(orgId, "@admin", "ORG_ADMINS", null), "and nobody restricts it");
        assertFalse(admin.isHidden(admin.rowOf(orgId, "@admin")));
        assertFalse(admin.isRestricted(admin.rowOf(orgId, "@admin")));
        assertFalse(admin.setHidden(orgId, "nope", true));
        assertFalse(admin.isHidden(null));

        assertTrue(admin.canHide(admin.rowOf(orgId, "mission")) && admin.canHide(admin.rowOf(orgId, "@help")));
        assertFalse(admin.canHide(admin.rowOf(orgId, "@admin")) || admin.canHide(null));
        assertTrue(admin.canRestrict(admin.rowOf(orgId, "@trips")));
        assertFalse(admin.canRestrict(admin.rowOf(orgId, "@admin")) || admin.canRestrict(null));
    }

    /**
     * The Store row (docs/store.md): stored for every organization once its tree is stored, a row of the admin
     * tree only for an organization that HAS a store, and on the site's menu only while that store is open. It
     * is the organization's to rename, move and hide like any built-in, and closing the store takes it off the
     * menu at once.
     */
    @Test
    public void theStoreRowIsManagedOnlyWhereAStoreIsAvailableAndListedOnlyWhileItIsOpen() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));
        assertTrue(admin.addPageIn(orgId, "Mission", "mission", "@about"));

        assertTrue(names(reread(org).getSitePages()).contains("@store"), "stored with the other built-in rows");
        assertNull(admin.rowOf(orgId, "@store"), "no store: the replica never names the row");
        assertFalse(names(admin.treeOf(orgId)).contains("@store") || names(admin.barOf(orgId)).contains("@store"));
        assertFalse(names(onSite(site, visitor::getMenuTop)).contains("@store"));

        StoreTestOrgs.turnOn(org);

        final SitePage row = admin.rowOf(orgId, "@store");
        assertEquals(names(admin.barOf(orgId)), List.of("@home", "@about", "@trips", "@store", "@admin", "@help"),
                "a store that is available: the row is the organization's to manage, after Trips");
        assertFalse(admin.inMenu(orgId, row), "but the site's menu leaves it out until the store opens");
        assertEquals(admin.absentReason(orgId, row), "Shown only while the organization's store is open.");
        assertEquals(admin.builtInSummary(orgId, row), admin.absentReason(orgId, row));
        assertFalse(names(onSite(site, visitor::getMenuTop)).contains("@store"), "available is not open");
        assertTrue(admin.canHide(row) && admin.canRestrict(row), "hideable and restrictable, unlike Admin");
        assertFalse(admin.canHold(orgId, "@store"), "it is a link, not a menu");
        assertEquals(onSite(site, () -> admin.hrefOf(row)), "/store/index.jsf",
                "the storefront with no organization named: an org site answers with its own store");
        assertEquals(admin.iconOf(row), "pi pi-shopping-bag");
        assertEquals(admin.titleOf(row), "Store", "the application's own label");

        StoreTestOrgs.open(org);

        assertTrue(admin.inMenu(orgId, row));
        assertEquals(admin.absentReason(orgId, row), "");
        assertEquals(admin.builtInSummary(orgId, row), "Opens the organization's store.");
        assertEquals(names(onSite(site, visitor::getMenuTop)),
                List.of("@home", "@about", "@trips", "@store", "@admin", "@help"), "open: on the menu, after Trips");

        assertTrue(admin.rename(orgId, "@store", "Shop"));
        assertTrue(admin.moveTo(orgId, "@store", null, "@home"));
        assertEquals(names(onSite(site, visitor::getMenuTop)),
                List.of("@store", "@home", "@about", "@trips", "@admin", "@help"), "where the organization put it");
        assertEquals(admin.titleOf(admin.rowOf(orgId, "@store")), "Shop", "under the title it was given");
        assertFalse(admin.moveTo(orgId, "@store", "@about", null), "a built-in stays at the top level");
        assertFalse(admin.removeEntry(orgId, "@store"), "and is never removed");
        assertTrue(admin.setHidden(orgId, "@store", true));
        assertFalse(names(onSite(site, visitor::getMenuTop)).contains("@store"), "hidden by the organization");
        assertEquals(admin.absentReason(orgId, admin.rowOf(orgId, "@store")), "", "hidden is tagged as hidden");
        assertTrue(admin.setHidden(orgId, "@store", false));
        assertEquals(names(onSite(site, visitor::getMenuTop)).get(0), "@store");

        StoreTestOrgs.enable(org, false);
        assertFalse(names(onSite(site, visitor::getMenuTop)).contains("@store"),
                "its admin closed the store: the row leaves the menu on the very next request");
        assertFalse(admin.inMenu(orgId, admin.rowOf(orgId, "@store")));
        StoreTestOrgs.enable(org, true);
        assertEquals(names(onSite(site, visitor::getMenuTop)).get(0), "@store");

        StoreTestOrgs.turnOff(org);
        assertFalse(names(onSite(site, visitor::getMenuTop)).contains("@store"), "the site administrator's switch");
        assertNull(admin.rowOf(orgId, "@store"), "and the replica forgets the row again");
        final SitePage stored = SiteMenu.find(reread(org).getSitePages(), "@store");
        assertEquals(stored.title(), "Shop", "what is stored keeps its title and its place for when it comes back");
        assertEquals(names(reread(org).getSitePages()).get(0), "@store");
    }

    /** Who can see a row, for a page, a link and a menu, with the privilege gate as holder, outsider and visitor. */
    @Test
    public void whoCanSeeARowIsSetOnPagesLinksAndMenus() throws Exception {
        final Person orgAdmin = savedPerson();
        final Person holder = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        TenancyFixtures.addMember(org, holder);
        TenancyFixtures.grantPeopleAdmin(org, holder);
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "Staff", "staff", "@about"));
        assertTrue(admin.addLinkIn(orgId, "Intranet", "https://example.org/in", "@about"));
        assertTrue(admin.addMenu(orgId, "Members", null));
        final String link = admin.childrenOf(orgId, "@about").get(1).name();
        final String menu = admin.treeOf(orgId).get(5).name();

        assertFalse(admin.setAccess(orgId, "staff", "PRIVILEGE", null), "a privilege must be named");
        assertFalse(admin.setAccess(orgId, "staff", "PRIVILEGE", "privilegeAdmin"), "an org-scoped one");
        assertEquals(TestFaces.growlsOf(new HashMap<>(),
                () -> assertFalse(admin.setAccess(orgId, "staff", "PRIVILEGE", "nope"))),
                List.of("Privilege needed: Choose one of the privileges this organization grants."));
        final String gated = TestWaits.captureStdout(
                () -> assertTrue(admin.setAccess(orgId, "staff", "PRIVILEGE", " peopleAdmin ")));
        assertTrue(gated.contains("(staff) access changed (access EVERYONE -> PRIVILEGE:peopleAdmin)"), gated);
        final SitePage staff = admin.rowOf(orgId, "staff");
        assertEquals(staff.privilege(), "peopleAdmin");
        assertTrue(admin.isRestricted(staff));
        assertEquals(admin.restrictionLabel(staff), "People with the People Admin privilege");
        assertEquals(admin.privilegeLabel("peopleAdmin"), "People Admin");
        assertEquals(admin.privilegeLabel(" "), "");
        assertEquals(admin.privilegeLabel(null), "");

        final SitePageCommands holding = new SitePageCommands(() -> TenancyFixtures.callerFor(holder));
        final SitePageCommands outsider = new SitePageCommands(() -> TenancyFixtures.callerFor(savedPerson()));
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        assertEquals(onSite(site, () -> holding.hostFor("staff")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> admin.hostFor("staff")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> outsider.hostFor("staff")), "/WEB-INF/pageRefused.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("staff")), "/WEB-INF/pageRefused.xhtml");
        assertEquals(names(onSite(site, () -> holding.menuChildren(admin.rowOf(orgId, "@about")))),
                List.of("staff", link));
        assertEquals(names(onSite(site, () -> visitor.menuChildren(admin.rowOf(orgId, "@about")))), List.of(link));

        // The organization stops granting it: the row keeps its gate, and the panel can still save what it shows.
        // Org Editor stays on the list: the admin manages these pages through that grant.
        final List<String> narrowed = PrivilegeCommands.ORG_SCOPED_BASES.stream()
                .filter(List.of("emailAdmin", PrivilegeCommands.EDITOR)::contains).toList();
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).setGrantablePrivileges(orgId, narrowed));
        assertEquals(admin.privilegeChoices(orgId, null), narrowed);
        assertEquals(admin.privilegeChoices(orgId, " "), narrowed);
        assertEquals(admin.privilegeChoices(orgId, "peopleAdmin"),
                java.util.stream.Stream.concat(narrowed.stream(), java.util.stream.Stream.of("peopleAdmin")).toList(),
                "the stored one is still offered");
        assertEquals(admin.privilegeChoices(orgId, "emailAdmin"), narrowed);
        assertTrue(admin.setAccess(orgId, "staff", "PRIVILEGE", "peopleAdmin"), "re-saving what the row has");
        assertFalse(admin.setAccess(orgId, link, "PRIVILEGE", "peopleAdmin"), "but no new row may ask for it");
        assertTrue(admin.setAccess(orgId, link, "PRIVILEGE", "emailAdmin"));
        assertEquals(outsider.privilegeChoices(orgId, null), List.of(), "the People page's list, for its viewers");

        assertTrue(admin.setAccess(orgId, "staff", "SIGNED_IN", "peopleAdmin"));
        assertNull(admin.rowOf(orgId, "staff").privilege(), "a privilege is kept only while it is the gate");
        assertEquals(admin.restrictionLabel(admin.rowOf(orgId, "staff")), "Anyone with an account, from any"
                + " organization");
        assertTrue(admin.setAccess(orgId, "staff", "", ""), "blank is everyone");
        assertFalse(admin.isRestricted(admin.rowOf(orgId, "staff")));
        assertEquals(admin.restrictionLabel(admin.rowOf(orgId, "staff")), "");
        assertEquals(admin.restrictionLabel(null), "");
        assertEquals(admin.restrictionLabel(staff.withPrivilege(null)), "People who hold a privilege chosen for the"
                + " page", "a gate naming no privilege");

        assertTrue(admin.setAccess(orgId, menu, "ORG_ADMINS", null), "a menu takes a restriction");
        assertTrue(admin.setAccess(orgId, "@trips", "SIGNED_IN", null), "and so does a built-in one");
        assertFalse(admin.setAccess(orgId, link, "SITE_ADMINS", null), "site admins' only by a site admin");
        assertFalse(admin.setAccess(orgId, link, "STAFF", null), "an unknown level fails closed");
        assertTrue(siteAdmin().setAccess(orgId, link, "SITE_ADMINS", null));
        assertNull(admin.rowOf(orgId, link), "a site admins' link leaves the org admin's tree");
        assertEquals(names(admin.childrenOf(orgId, "@about")), List.of("staff"));
        assertFalse(admin.setAccess(orgId, link, "EVERYONE", null), "and is not theirs to open again");
        assertFalse(admin.removeEntry(orgId, link));
        assertFalse(admin.moveTo(orgId, link, null, null));
        assertFalse(admin.addPageIn(orgId, "Taken", link, null) || admin.rename(orgId, link, "Mine"));
        assertTrue(siteAdmin().setAccess(orgId, menu, "SITE_ADMINS", null));
        assertEquals(admin.moveRefusal(orgId, "staff", menu), "That page is no longer on this site. Reload the page.",
                "a menu the admin's tree does not show is no menu to move into");
        assertFalse(admin.moveTo(orgId, "staff", menu, null));
        assertFalse(admin.setAccess(orgId, "nope", "SIGNED_IN", null));

        assertEquals(admin.accessChoicesFor(orgId, admin.rowOf(orgId, "staff")), List.of("EVERYONE", "SIGNED_IN",
                "ORG_ADMINS", "PRIVILEGE"));
        assertEquals(siteAdmin().accessChoicesFor(orgId, null), List.of("EVERYONE", "SIGNED_IN", "ORG_ADMINS",
                "SITE_ADMINS", "PRIVILEGE"));
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).setGrantablePrivileges(orgId, List.of()));
        assertEquals(admin.accessChoicesFor(orgId, null), List.of("EVERYONE", "SIGNED_IN", "ORG_ADMINS"),
                "no privilege to choose, no such choice");
        assertTrue(admin.accessChoicesFor(orgId, staff).contains("PRIVILEGE"), "but a row that has one shows it");
    }

    // ------------------------------------------------------------------ the menu bar

    /**
     * The menu bar each reader gets: nothing hidden, nothing the reader may not see, no empty menu; a hidden or
     * restricted menu takes its rows out of the bar and changes nothing about opening them by address.
     */
    @Test
    public void theMenuBarListsWhatItsReaderMayOpen() throws Exception {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final String members = "menu.0000000a";
        final String quiet = "menu.0000000b";
        final String empty = "menu.0000000c";
        final String sub = "menu.0000000d";
        store(org, treeOf(List.of(
                new SitePage("about", "About Us", null, null).withParent("@about"),
                new SitePage("link-0000000a", "Intranet", "https://example.org/in", null).withParent("@about")
                        .withAccess(Access.SIGNED_IN),
                SitePage.menu(members, "Members").withAccess(Access.SIGNED_IN),
                new SitePage("inside", "Inside", null, null).withParent(members),
                SitePage.menu(sub, "Sub").withParent(members),
                new SitePage("admins", "Admins", null, null).withParent(sub).withAccess(Access.ORG_ADMINS),
                SitePage.menu(quiet, "Quiet").withHidden(true),
                new SitePage("in-quiet", "In Quiet", null, null).withParent(quiet),
                SitePage.menu(empty, "Empty"),
                new SitePage("top", "Top", null, null),
                new SitePage("shelved", "Shelved", null, null).withHidden(true),
                new SitePage("old", "Old", null, null).withRedirect("inside"),
                new SitePage("to-admins", "To admins", null, null).withRedirect("admins"),
                new SitePage("away", "Away", null, null).withRedirect("https://example.org/away"),
                new SitePage("x", "X", null, null, null, null, null, "WIDGET", null, null, null, null))));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final SitePageCommands admin = commandsFor(orgAdmin);
        final SitePageCommands reader = commandsFor(member);
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));

        assertEquals(names(onSite(site, visitor::getMenuTop)), List.of("@home", "@about", "@trips", "@admin", "@help",
                "top", "old", "away"), "no restricted, hidden or empty menu, and no redirect to a page he may not see");
        assertEquals(names(onSite(site, reader::getMenuTop)), List.of("@home", "@about", "@trips", "@admin", "@help",
                members, "top", "old", "away"));
        assertEquals(names(onSite(site, admin::getMenuTop)), List.of("@home", "@about", "@trips", "@admin", "@help",
                members, "top", "old", "to-admins", "away"));
        final SitePage about = admin.rowOf(orgId, "@about");
        assertEquals(names(onSite(site, () -> visitor.menuChildren(about))), List.of("about"), "a restricted link");
        assertEquals(names(onSite(site, () -> reader.menuChildren(about))), List.of("about", "link-0000000a"));
        final SitePage membersMenu = admin.rowOf(orgId, members);
        assertEquals(names(onSite(site, () -> reader.menuChildren(membersMenu))), List.of("inside"),
                "a sub-menu with nothing for this reader is left out");
        assertEquals(names(onSite(site, () -> admin.menuChildren(membersMenu))), List.of("inside", sub));
        assertEquals(names(onSite(site, () -> admin.menuChildren(admin.rowOf(orgId, sub)))), List.of("admins"));
        assertEquals(names(onSite(site, () -> visitor.menuChildren(admin.rowOf(orgId, "@help")))), List.of("@pay"),
                "Make Payment, and no Donate without a donate link");
        assertEquals(onSite(site, () -> visitor.menuChildren(null)), List.of());
        assertEquals(onSite(site, () -> visitor.menuChildren(admin.rowOf(orgId, "@trips"))), List.of());
        assertEquals(onSite(SiteContext.shared("visitqueenofpeace.com"), admin::getMenuTop), List.of(),
                "a shared site keeps its own menu");
        assertEquals(onSite(SiteContext.shared("visitqueenofpeace.com"), () -> admin.menuChildren(about)), List.of());

        // Menu bar only: a menu's restriction or hiding never decides who opens a page inside it by address.
        assertEquals(onSite(site, () -> visitor.hostFor("inside")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("in-quiet")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("shelved")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("admins")), "/WEB-INF/pageRefused.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("x")), "/WEB-INF/noSuchPage.xhtml",
                "a row of a kind this build does not know is no page");
        assertNull(admin.rowOf(orgId, "x"), "and no row of the tree");
        assertFalse(admin.rename(orgId, "x", "Mine") || admin.removeEntry(orgId, "x"));
        assertEquals(reread(org).getSitePages().stream().filter(row -> "x".equals(row.name())).count(), 1,
                "it is kept all the same");

        // What each row links to.
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "old"))), "/p/inside",
                "a redirecting page links straight to where it sends its readers");
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "away"))), "https://example.org/away");
        assertEquals(admin.hrefOf(admin.rowOf(orgId, "old")), "/p/old", "off its site, its own address");
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "@home"))), "/");
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "@pay"))), "/trip/pay.jsf");
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "@donate"))), "");
        assertEquals(admin.hrefOf(admin.rowOf(orgId, "@donate")), "");
        assertEquals(onSite(site, () -> admin.hrefOf(membersMenu)), "", "a menu opens, it does not link");
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "@trips"))), "");
        assertEquals(admin.hrefOf(null), "");

        TenancyFixtures.orgSetting(orgId, KnownSettings.SITE_DONATE_URL, "https://donate.example.org/");
        assertEquals(names(onSite(site, () -> visitor.menuChildren(admin.rowOf(orgId, "@help")))),
                List.of("@donate", "@pay"));
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "@donate"))), "https://donate.example.org/");
        assertEquals(admin.builtInSummary(orgId, admin.rowOf(orgId, "@donate")),
                "Opens the organization's donate link, set under Appearance.");
        assertTrue(admin.setHidden(orgId, "@donate", true));
        assertTrue(admin.setHidden(orgId, "@pay", true));
        assertEquals(names(onSite(site, visitor::getMenuTop)), List.of("@home", "@about", "@trips", "@admin", "top",
                "old", "away"), "Help with nothing to show is left out");
        assertTrue(admin.setAccess(orgId, "@about", "ORG_ADMINS", null));
        assertEquals(names(onSite(site, visitor::getMenuTop)), List.of("@home", "@trips", "@admin", "top", "old",
                "away"), "a restricted built-in menu too");
        assertEquals(onSite(site, () -> visitor.hostFor("about")), "/WEB-INF/contentPage.xhtml");
    }

    /** The product's own site: no Trips, and Help only once it holds something, as the menu always had it. */
    @Test
    public void thePlatformSitesMenuBarHasNoTripsAndNoEmptyHelp() throws Exception {
        final SitePageCommands pages = siteAdmin();
        final String platformId = FakeData.PLATFORM_ORG_ID;
        final SiteContext platform = SiteContext.org(Organization.Id.from(platformId), Organization.PLATFORM_SLUG,
                "unitetrip.com");
        assertEquals(names(onSite(platform, pages::getMenuTop)), List.of("@home", "@about", "@admin"));
        assertEquals(onSite(platform, pages::isHelpMenuShown), Boolean.FALSE, "the rule the menu had agrees");
        assertEquals(pages.builtInSummary(platformId, pages.rowOf(platformId, "@pay")),
                "Not shown on this site, which takes no payments.");
        assertEquals(onSite(SiteContext.marketing("unitetrip.com"), pages::getMenuTop), List.of());
    }

    // ------------------------------------------------------------------ redirects

    @Test
    public void aPageIsSentToAnotherPageOrAnAddressAndNeverInACircle() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        for (final String name : List.of("a", "b", "c")) {
            assertTrue(admin.addPageIn(orgId, name.toUpperCase(), name, null));
        }
        assertTrue(admin.addLinkIn(orgId, "Link", "/pay", null));
        assertTrue(admin.addMenu(orgId, "Menu", null));
        final String link = admin.treeOf(orgId).get(8).name();
        final String menu = admin.treeOf(orgId).get(9).name();

        final String sent = TestWaits.captureStdout(() -> assertTrue(admin.setRedirect(orgId, "a", " b ")));
        assertTrue(sent.contains("Editable page 'A' (a) redirect changed (redirect none -> b)"), sent);
        final SitePage a = admin.rowOf(orgId, "a");
        assertTrue(admin.isRedirecting(a));
        assertEquals(admin.redirectMode(orgId, a), "page");
        assertEquals(admin.redirectLabel(orgId, a), "B");
        assertFalse(admin.redirectBroken(orgId, a));
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.setRedirect(orgId, "b", "a"))),
                List.of("Cannot send visitors there: That would send visitors in a circle, back to this page."));
        assertFalse(admin.setRedirect(orgId, "b", "b"), "nor to itself");
        assertTrue(admin.setRedirect(orgId, "b", "c"));
        assertFalse(admin.setRedirect(orgId, "c", "a"), "nor in a circle through another page");
        assertEquals(names(admin.redirectPages(orgId, "c")), List.of(), "every other page would loop");
        assertEquals(names(admin.redirectPages(orgId, "a")), List.of("b", "c"));
        assertEquals(names(admin.redirectPages(orgId, null)), List.of("a", "b", "c"));

        assertFalse(admin.setRedirect(orgId, "c", "nope"), "no such page");
        assertFalse(admin.setRedirect(orgId, "c", link), "a link is no page");
        assertFalse(admin.setRedirect(orgId, "c", menu));
        for (final String bad : List.of("javascript:alert(1)", "//evil.example.org/", "/\\evil.example.org",
                "#top", "ftp://example.org/", "Not A Page", "data:text/html,x")) {
            assertFalse(admin.setRedirect(orgId, "c", bad), bad);
        }
        assertNull(admin.rowOf(orgId, "c").redirect(), "a refused target stores nothing");
        assertFalse(admin.setRedirect(orgId, link, "a"), "only a page redirects");
        assertFalse(admin.setRedirect(orgId, menu, "a"));
        assertFalse(admin.setRedirect(orgId, "@home", "a"));
        assertFalse(admin.setRedirect(orgId, "nope", "a"));
        assertFalse(commandsFor(savedPerson()).setRedirect(orgId, "c", "https://example.org/"));

        assertTrue(admin.setRedirect(orgId, "c", " https://example.org/give "));
        final SitePage c = admin.rowOf(orgId, "c");
        assertEquals(c.redirect(), "https://example.org/give");
        assertEquals(admin.redirectMode(orgId, c), "url");
        assertEquals(admin.redirectLabel(orgId, c), "https://example.org/give");
        assertTrue(admin.setRedirect(orgId, "c", "/trip/pay.jsf"), "a path on the site");
        assertTrue(admin.setRedirect(orgId, "c", " "), "blank clears it");
        assertNull(admin.rowOf(orgId, "c").redirect());
        assertEquals(admin.redirectMode(orgId, admin.rowOf(orgId, "c")), "none");
        assertEquals(admin.redirectLabel(orgId, admin.rowOf(orgId, "c")), "");
        assertFalse(admin.isRedirecting(admin.rowOf(orgId, "c")) || admin.isRedirecting(null));
        assertEquals(admin.redirectMode(orgId, null), "none");

        // A redirect to a page whose own redirect leads nowhere is refused: it would be broken from the start.
        assertTrue(admin.removeEntry(orgId, "c"));
        assertTrue(admin.redirectBroken(orgId, admin.rowOf(orgId, "b")), "its target is gone");
        assertEquals(admin.redirectLabel(orgId, admin.rowOf(orgId, "b")), "c", "the bare name of a missing page");
        assertTrue(admin.redirectBroken(orgId, admin.rowOf(orgId, "a")), "and so is the page that led through it");
        assertTrue(admin.addPageIn(orgId, "D", "d", null));
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.setRedirect(orgId, "d", "b"))),
                List.of("Cannot send visitors there: That page's own redirect leads nowhere. Fix it first, or"
                        + " choose another page."));
    }

    /**
     * How the page host serves a redirecting page: 404 first, the page's own access next, then the redirect,
     * which only an editor or an org admin in edit mode (or on a postback) passes to reach the content.
     */
    @Test
    public void thePageHostRedirectsUnlessAnEditorAsksForTheContent() throws Exception {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "New", "new", null));
        assertTrue(admin.addPageIn(orgId, "Old", "old", null));
        assertTrue(admin.addPageIn(orgId, "Members old", "members-old", null));
        assertTrue(admin.addPageIn(orgId, "Away", "away", null));
        assertTrue(admin.setRedirect(orgId, "old", "new"));
        assertTrue(admin.setRedirect(orgId, "members-old", "new"));
        assertTrue(admin.setAccess(orgId, "members-old", "SIGNED_IN", null));
        assertTrue(admin.setRedirect(orgId, "away", "https://example.org/away"));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));
        final SitePageCommands reader = commandsFor(member);
        final SitePageCommands editor = new SitePageCommands(() -> TenancyFixtures.callerFor(
                Person.builder().id(TestCallers.grant(PrivilegeCommands.EDITOR, orgId)).build()));
        assertTrue(editor.canEditContent(orgId));

        assertEquals(onSite(site, () -> visitor.hostFor("old")), "/WEB-INF/pageRedirect.xhtml");
        assertEquals(onSite(site, () -> visitor.redirectUrl("old")), "/p/new");
        assertEquals(onSite(site, () -> visitor.redirectUrl("away")), "https://example.org/away");
        assertEquals(onSite(site, () -> visitor.redirectUrl("new")), "/p/new", "a page that redirects nowhere");
        assertEquals(onSite(site, () -> visitor.redirectUrl("nope")), "/", "never null");
        assertEquals(onSite(site, () -> visitor.hostFor("new")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("nope")), "/WEB-INF/noSuchPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("members-old")), "/WEB-INF/pageRefused.xhtml",
                "the redirecting page's own access is asked before it sends anyone on");
        assertEquals(onSite(site, () -> reader.hostFor("members-old")), "/WEB-INF/pageRedirect.xhtml");
        assertEquals(onSite(site, () -> admin.hostFor("old")), "/WEB-INF/pageRedirect.xhtml",
                "an admin who did not ask for the content is sent on like anyone");
        assertEquals(onSite(site, () -> editor.hostFor("old")), "/WEB-INF/pageRedirect.xhtml");

        // The note above a redirecting page's own content: for the two who are let past the redirect, and it
        // reads the same for an editor who is no org admin as for the admin.
        final SitePage old = admin.rowOf(orgId, "old");
        final SitePage away = admin.rowOf(orgId, "away");
        for (final SitePageCommands passes : List.of(editor, admin)) {
            assertTrue(onSite(site, () -> passes.redirectNoteShown(old)));
            assertFalse(onSite(site, () -> passes.redirectNoteShown(admin.rowOf(orgId, "new"))), "no redirect");
            assertFalse(onSite(site, () -> passes.redirectNoteShown(null)));
            assertFalse(onSite(site, () -> passes.redirectNoteBroken(old)));
            assertEquals(onSite(site, () -> passes.redirectNoteTarget(old)), "New", "the page by its title");
            assertEquals(onSite(site, () -> passes.redirectNoteTarget(away)), "https://example.org/away");
            assertEquals(onSite(site, () -> passes.redirectNoteTarget(null)), "");
        }
        assertFalse(onSite(site, () -> visitor.redirectNoteShown(old)), "a reader is never shown it");
        assertFalse(onSite(site, () -> reader.redirectNoteShown(old)));
        final SiteContext shared = SiteContext.shared("visitqueenofpeace.com");
        assertFalse(onSite(shared, () -> editor.redirectNoteShown(old)), "no organization's page off its site");
        assertTrue(onSite(shared, () -> editor.redirectNoteBroken(old)));
        assertEquals(onSite(shared, () -> editor.redirectNoteTarget(old)), "");

        try {
            request("true", false);
            assertEquals(onSite(site, () -> editor.hostFor("old")), "/WEB-INF/contentPage.xhtml", "edit mode");
            assertEquals(onSite(site, () -> admin.hostFor("old")), "/WEB-INF/contentPage.xhtml");
            assertEquals(onSite(site, () -> visitor.hostFor("old")), "/WEB-INF/pageRedirect.xhtml",
                    "the bare parameter opens nothing");
            assertEquals(onSite(site, () -> reader.hostFor("old")), "/WEB-INF/pageRedirect.xhtml");
            request(null, true);
            assertEquals(onSite(site, () -> editor.hostFor("old")), "/WEB-INF/contentPage.xhtml",
                    "a postback of the page the editor holds");
            assertEquals(onSite(site, () -> reader.hostFor("old")), "/WEB-INF/pageRedirect.xhtml");
            request("yes", false);
            assertEquals(onSite(site, () -> editor.hostFor("old")), "/WEB-INF/pageRedirect.xhtml",
                    "only edit=true asks for it");
        } finally {
            TestFaces.clear();
        }

        // A target that is gone, and a stored value nobody checked: the page shows its own content.
        assertTrue(admin.removeEntry(orgId, "new"));
        assertEquals(onSite(site, () -> visitor.hostFor("old")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.redirectUrl("old")), "/p/old");
        assertEquals(reread(org).getSitePages().stream().filter(row -> "old".equals(row.name())).findFirst()
                .orElseThrow().redirect(), "new", "the row that pointed at a removed page is left as it is");
        final Organization stored = reread(org);
        stored.setSitePages(stored.getSitePages().stream()
                .map(row -> "away".equals(row.name()) ? row.withRedirect("javascript:alert(1)") : row).toList());
        assertTrue(dao.saveOrganization(stored));
        assertEquals(onSite(site, () -> visitor.hostFor("away")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.redirectUrl("away")), "/p/away",
                "never an address the redirect rule refuses");
        assertTrue(admin.redirectBroken(orgId, admin.rowOf(orgId, "away")));
        assertTrue(onSite(site, () -> editor.redirectNoteBroken(old)), "the note warns the editor as the admin");
        assertTrue(onSite(site, () -> admin.redirectNoteBroken(old)));
        assertEquals(onSite(site, () -> editor.redirectNoteTarget(old)), "new", "a page that is gone, by its name");
    }

    /**
     * A page's address is the page: a redirect typed as {@code /p/name} or the old address is stored by name, so
     * a page can no more be sent to its own address, or round through another page's, than to its own name.
     */
    @Test
    public void aRedirectTypedAsAPagesAddressIsStoredAsThatPage() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "A", "a", null));
        assertTrue(admin.addPageIn(orgId, "B", "b", null));

        final List<String> circle = List.of(
                "Cannot send visitors there: That would send visitors in a circle, back to this page.");
        for (final String self : List.of("/p/a", "/page.jsf?name=a", "/p/a?lang=es", "/p/a;x=1", "/p/%61",
                "/page.jsf?%6Eame=a")) {
            assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.setRedirect(orgId, "a", self))),
                    circle, self);
        }
        // An http(s) address with no site in it is the browser's own page address again: no address at all.
        for (final String relative : List.of("https:/p/a", "https:a", "https:///p/a", "https:/p/metrics")) {
            assertFalse(admin.setRedirect(orgId, "a", relative), relative);
            assertFalse(admin.addLinkIn(orgId, "Link", relative, null), relative);
        }
        assertNull(admin.rowOf(orgId, "a").redirect());
        assertTrue(admin.setRedirect(orgId, "a", "/p/b"));
        assertEquals(admin.rowOf(orgId, "a").redirect(), "b", "stored as the page it is");
        assertEquals(admin.redirectMode(orgId, admin.rowOf(orgId, "a")), "page");
        assertFalse(admin.setRedirect(orgId, "b", "/page.jsf?name=a"), "a circle through another page's address");
        assertFalse(admin.setRedirect(orgId, "b", "/p/nope"), "an address of no page of this site");
        assertNull(admin.rowOf(orgId, "b").redirect());

        // A value stored before this rule (or by a script) cannot loop either: it is read as the page hop it is.
        final Organization stored = reread(org);
        stored.setSitePages(stored.getSitePages().stream()
                .map(row -> "b".equals(row.name()) ? row.withRedirect("/p/a") : row).toList());
        assertTrue(dao.saveOrganization(stored));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));
        assertEquals(onSite(site, () -> visitor.hostFor("a")), "/WEB-INF/contentPage.xhtml");
        assertEquals(onSite(site, () -> visitor.hostFor("b")), "/WEB-INF/contentPage.xhtml");
        assertEquals(admin.redirectMode(orgId, admin.rowOf(orgId, "b")), "page");
        assertEquals(admin.redirectLabel(orgId, admin.rowOf(orgId, "b")), "A");
        assertTrue(admin.redirectBroken(orgId, admin.rowOf(orgId, "b")));
    }

    /**
     * A restricted page in the middle of a chain keeps its target to its own readers: a visitor of the open page
     * that leads to it is sent to the restricted page's address, which refuses them, and the menu lists no link
     * to that refusal.
     */
    @Test
    public void aRestrictedPageOnTheWayStopsAReaderWhoMayNotSeeIt() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "Open", "open", null));
        assertTrue(admin.addPageIn(orgId, "Staff", "staff", null));
        assertTrue(admin.setRedirect(orgId, "staff", "https://example.org/secret"));
        assertTrue(admin.setAccess(orgId, "staff", "ORG_ADMINS", null));
        assertTrue(admin.setRedirect(orgId, "open", "staff"));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final SitePageCommands visitor = new SitePageCommands(() -> Caller.of(null));

        assertEquals(onSite(site, () -> visitor.hostFor("open")), "/WEB-INF/pageRedirect.xhtml");
        assertEquals(onSite(site, () -> visitor.redirectUrl("open")), "/p/staff", "never the restricted target");
        assertEquals(onSite(site, () -> visitor.hostFor("staff")), "/WEB-INF/pageRefused.xhtml");
        assertEquals(names(onSite(site, visitor::getMenuTop)), List.of("@home", "@trips", "@admin", "@help"),
                "and no menu link that would only open the refusal");
        assertEquals(onSite(site, () -> admin.redirectUrl("open")), "https://example.org/secret");
        assertTrue(names(onSite(site, admin::getMenuTop)).containsAll(List.of("open", "staff")));
        assertEquals(onSite(site, () -> admin.hrefOf(admin.rowOf(orgId, "open"))), "https://example.org/secret");
    }

    /** A link's address and a redirect's are held to one rule, which no control character or backslash passes. */
    @Test
    public void anAddressWithAControlCharacterIsRefusedWhereverItIsTyped() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "A", "a", null));
        assertTrue(admin.addLinkIn(orgId, "Link", "/pay", null));
        final String link = admin.treeOf(orgId).get(6).name();
        final List<String> refused = List.of("Invalid link: A link is a web address (https://...) or a path on"
                + " this site starting with a slash, such as /pay.");

        for (final String bad : List.of("/pay\r\nSet-Cookie: x=1", "/a b", "/a\\b", "/a\tb", "#top")) {
            assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.setLinkUrl(orgId, link, bad))),
                    refused, bad);
            assertFalse(admin.addLinkIn(orgId, "Bad", bad, null), bad);
            assertFalse(admin.setRedirect(orgId, "a", bad), bad);
        }
        assertEquals(admin.rowOf(orgId, link).url(), "/pay", "a refused address stores nothing");
        assertNull(admin.rowOf(orgId, "a").redirect());
    }

    /**
     * The admin page's reads answer for the organization's managers only: handed another organization's id they
     * hold no row, whatever the caller is elsewhere. And a row only site admins see is no row to an org admin
     * even as another row's menu or redirect target.
     */
    @Test
    public void theAdminTreeIsReadByThoseWhoManageTheOrganization() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        store(org, treeOf(List.of(SitePage.menu("menu.0000000a", "Vault").withAccess(Access.SITE_ADMINS),
                new SitePage("inside", "Inside", null, null).withParent("menu.0000000a"),
                new SitePage("secret", "Secret", null, null).withAccess(Access.SITE_ADMINS),
                new SitePage("open", "Open", null, null).withParent("@about").withRedirect("secret"))));
        final SitePageCommands admin = commandsFor(orgAdmin);
        final SitePage inside = admin.rowOf(orgId, "inside");
        final SitePage open = admin.rowOf(orgId, "open");

        for (final SitePageCommands outsider : List.of(commandsFor(savedPerson()),
                new SitePageCommands(() -> Caller.of(null)), commandsFor(savedAdminOfAnotherOrg()))) {
            assertEquals(outsider.treeOf(orgId), List.of());
            assertEquals(outsider.barOf(orgId), List.of());
            assertEquals(outsider.shelfOf(orgId), List.of());
            assertEquals(outsider.childrenOf(orgId, "@about"), List.of());
            assertNull(outsider.rowOf(orgId, "open"));
            assertFalse(outsider.canHold(orgId, "@about") || outsider.canHoldMenu(orgId, "@about"));
            assertEquals(outsider.redirectPages(orgId, null), List.of());
            assertEquals(outsider.moveTargets(orgId, "open"), List.of());
            assertFalse(outsider.canMoveToTop(orgId, "open") || outsider.canMoveBy(orgId, "@help", -1));
            assertEquals(outsider.moveRefusal(orgId, "open", null),
                    "That page is no longer on this site. Reload the page.");
            assertEquals(outsider.pathLabel(orgId, open), "Open", "not the menu it sits in");
            assertEquals(outsider.redirectLabel(orgId, open), "secret", "nor the title of where it leads");
        }
        assertEquals(admin.treeOf("no-such-org"), List.of(), "an organization nobody can manage");
        assertEquals(siteAdmin().treeOf("no-such-org").size(), 5, "a site admin reads the built-in menu of any");

        assertEquals(admin.pathLabel(orgId, open), "About > Open");
        assertEquals(admin.pathLabel(orgId, inside), "Inside", "a menu only site admins see is not named");
        assertEquals(siteAdmin().pathLabel(orgId, inside), "Vault > Inside");
        assertEquals(admin.redirectLabel(orgId, open), "secret", "nor is a page only they see");
        assertEquals(siteAdmin().redirectLabel(orgId, open), "Secret");
    }

    private Person savedAdminOfAnotherOrg() throws IOException {
        final Person other = savedPerson();
        hostedOrgWithAdmin(other);
        return other;
    }

    /** A command that changes nothing saves nothing and writes no audit line: there is nothing to record. */
    @Test
    public void aCommandThatChangesNothingWritesNothing() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "A", "a", "@about"));
        assertTrue(admin.addPageIn(orgId, "B", "b", "@about"));
        final Organization before = reread(org);

        final String out = TestWaits.captureStdout(() -> changeNothing(admin, orgId));
        assertFalse(out.contains("(a)") || out.contains("(b)"), out);
        final Organization after = reread(org);
        assertEquals(after.getSitePages(), before.getSitePages());
        assertEquals(after.getVersion(), before.getVersion(), "not saved at all");
        assertTrue(TestWaits.captureStdout(() -> assertTrue(admin.moveBy(orgId, "a", 1)))
                .contains("(a) moved later"), "a real move is still recorded");
    }

    private static void changeNothing(final SitePageCommands admin, final String orgId) {
        assertTrue(admin.moveBy(orgId, "a", -1), "already first");
        assertTrue(admin.moveBy(orgId, "b", 1), "already last");
        assertTrue(admin.moveBy(orgId, "a", 0));
        assertTrue(admin.moveTo(orgId, "a", "@about", "a"), "dropped where it was");
        assertTrue(admin.rename(orgId, "a", "A"));
        assertTrue(admin.setHidden(orgId, "a", false));
    }

    /**
     * Within one request the menu is worked out once however often the template asks, and a write of the tree in
     * that request is seen by the next ask. Outside a Faces request nothing is kept.
     */
    @Test
    public void theMenuIsWorkedOutOncePerRequestAndAWriteForgetsIt() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "A", "a", "@about"));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final SitePage about = admin.rowOf(orgId, "@about");

        assertFalse(onSite(site, admin::getMenuTop) == onSite(site, admin::getMenuTop), "no request, no memo");
        try {
            TestFaces.install(new HashMap<>());
            final List<SitePage> bar = onSite(site, admin::getMenuTop);
            assertTrue(bar == onSite(site, admin::getMenuTop), "the same answer, not a second reading");
            assertTrue(onSite(site, () -> admin.menuChildren(about)) == onSite(site, () -> admin.menuChildren(about)));
            assertEquals(names(bar), List.of("@home", "@about", "@trips", "@admin", "@help"));
            assertTrue(admin.setHidden(orgId, "@trips", true));
            assertEquals(names(onSite(site, admin::getMenuTop)), List.of("@home", "@about", "@admin", "@help"),
                    "a change made in this request shows in it");
            assertTrue(admin.addPageIn(orgId, "B", "b", "@about"));
            assertEquals(names(onSite(site, () -> admin.menuChildren(about))), List.of("a", "b"), "so does a new row");
            TestFaces.install(Mockito.mock(FacesContext.class));
            assertEquals(onSite(site, admin::getMenuTop).size(), 4, "a context with no request keeps nothing");
            assertTrue(admin.setHidden(orgId, "@trips", false));
        } finally {
            TestFaces.clear();
        }
    }

    /** A Faces request for the page host: its {@code edit} parameter and whether it is a postback. */
    private static void request(final String edit, final boolean postback) {
        final Map<String, String> parameters = new HashMap<>();
        parameters.put("edit", edit);
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequestParameterMap()).thenReturn(parameters);
        final FacesContext ctx = Mockito.mock(FacesContext.class);
        Mockito.when(ctx.getExternalContext()).thenReturn(external);
        Mockito.when(ctx.isPostback()).thenReturn(postback);
        TestFaces.install(ctx);
    }

    // ------------------------------------------------------------------ sidebar, link, removing

    @Test
    public void aPagesSidebarAndALinksAddressAreSetByName() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "Wide", "wide", "@about"));
        assertTrue(admin.addLinkIn(orgId, "Give", "https://example.org/give", "@help"));
        final String link = admin.childrenOf(orgId, "@help").get(0).name();

        final String sided = TestWaits.captureStdout(() -> assertTrue(admin.setSidebar(orgId, "wide", "HIDE")));
        assertTrue(sided.contains("(wide) sidebar changed (sidebar DEFAULT -> HIDE)"), sided);
        assertEquals(admin.rowOf(orgId, "wide").side(), Sidebar.HIDE);
        assertTrue(admin.setSidebar(orgId, "wide", ""), "blank is the organization's default");
        assertNull(admin.rowOf(orgId, "wide").sidebar());
        assertFalse(admin.setSidebar(orgId, link, "HIDE"), "only a page has a sidebar");
        assertFalse(admin.setSidebar(orgId, "@about", "HIDE"));
        assertFalse(admin.setSidebar(orgId, "nope", "HIDE"));
        assertFalse(commandsFor(savedPerson()).setSidebar(orgId, "wide", "HIDE"), "the org admins' setting");

        final String linked = TestWaits.captureStdout(() -> assertTrue(admin.setLinkUrl(orgId, link, " /donate ")));
        assertTrue(linked.contains("Menu link 'Give' (" + link + ") link changed (link https://example.org/give"
                + " -> /donate)"), linked);
        assertEquals(admin.rowOf(orgId, link).url(), "/donate");
        assertEquals(admin.rowOf(orgId, link).parent(), "@help", "nothing else changes");
        assertFalse(admin.setLinkUrl(orgId, link, "javascript:alert(1)"));
        assertFalse(admin.setLinkUrl(orgId, link, "#top"));
        assertFalse(admin.setLinkUrl(orgId, "wide", "/donate"), "only a link has an address to set");
        assertFalse(admin.setLinkUrl(orgId, "nope", "/donate"));

        final SitePage wide = admin.rowOf(orgId, "wide");
        final SitePage give = admin.rowOf(orgId, link);
        assertEquals(List.of(admin.kindOf(wide), admin.kindOf(give), admin.kindOf(admin.rowOf(orgId, "@help")),
                admin.kindOf(null)), List.of("page", "link", "builtin", ""));
        assertEquals(List.of(admin.addressOf(wide), admin.addressOf(give), admin.addressOf(null),
                admin.addressOf(admin.rowOf(orgId, "@help"))), List.of("/p/wide", "/donate", "", ""));
        assertEquals(List.of("@home", "@about", "@trips", "@admin", "@help", "@donate", "@pay").stream()
                .map(name -> admin.iconOf(admin.rowOf(orgId, name))).toList(), List.of("pi pi-home",
                        "pi pi-info-circle", "pi pi-send", "pi pi-cog", "pi pi-question-circle", "pi pi-heart",
                        "pi pi-wallet"), "the icons the menu has always shown");
        assertEquals(admin.iconOf(null), "");
        assertEquals(admin.builtInSummary(orgId, admin.rowOf(orgId, "@trips")),
                "The organization's trips are listed here automatically.");
        assertTrue(admin.builtInSummary(orgId, admin.rowOf(orgId, "@admin")).startsWith("Shown only to people"));
        assertTrue(admin.builtInSummary(orgId, admin.rowOf(orgId, "@donate")).startsWith("Appears once"));
        assertEquals(admin.builtInSummary(orgId, admin.rowOf(orgId, "@pay")),
                "Opens the organization's How to pay page.");
        assertEquals(admin.builtInSummary(orgId, admin.rowOf(orgId, "@home")), "");
        assertEquals(admin.builtInSummary(orgId, wide), "");
        assertEquals(admin.builtInSummary(orgId, null), "");
        assertEquals(admin.getLegacyPagePath(), "/page.jsf?name=");
    }

    @Test
    public void aRowIsRemovedButNeverABuiltInOrAMenuThatHoldsSomething() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addMenu(orgId, "Resources", null));
        final String menu = admin.treeOf(orgId).get(5).name();
        assertTrue(admin.addPageIn(orgId, "Guide", "guide", menu));
        assertTrue(admin.addPageIn(orgId, "Old guide", "old-guide", null));
        assertTrue(admin.setRedirect(orgId, "old-guide", "guide"));
        final String key = OrgPageBootstrap.pageKey(org.getId(), "guide");
        assertEquals(dao.getContentForSection(key, Cached.NO).size(), 1);

        assertTrue(admin.canRemove(admin.rowOf(orgId, menu)) && admin.canRemove(admin.rowOf(orgId, "guide")));
        assertFalse(admin.canRemove(admin.rowOf(orgId, "@help")) || admin.canRemove(null));
        assertTrue(admin.isBuiltIn(admin.rowOf(orgId, "@help")));
        assertFalse(admin.isBuiltIn(admin.rowOf(orgId, menu)) || admin.isBuiltIn(null));
        assertEquals(admin.kindOf(admin.rowOf(orgId, menu)), "menu");
        assertEquals(admin.iconOf(admin.rowOf(orgId, menu)), "pi pi-bars");

        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.removeEntry(orgId, menu))),
                List.of("Cannot remove it: Move or remove what is inside this menu first."));
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.removeEntry(orgId, "@trips"))),
                List.of("Cannot remove it: This item is built in. You can hide it instead."));
        assertFalse(admin.removeEntry(orgId, "@pay"));
        assertFalse(admin.removeEntry(orgId, "nope"));
        assertFalse(commandsFor(savedPerson()).removeEntry(orgId, "guide"));

        final String removed = TestWaits.captureStdout(() -> assertTrue(admin.removeEntry(orgId, "guide")));
        assertTrue(removed.contains("Editable page 'Guide' (guide) deleted"), removed);
        assertEquals(dao.getContentForSection(key, Cached.NO), List.of(), "a page goes with its content");
        assertEquals(admin.rowOf(orgId, "old-guide").redirect(), "guide", "a page that pointed at it is left");
        assertTrue(admin.removeEntry(orgId, menu), "an emptied menu goes");
        assertNull(admin.rowOf(orgId, menu));
        assertEquals(names(admin.treeOf(orgId)), List.of("@home", "@about", "@trips", "@admin", "@help",
                "old-guide"));
    }

    // ------------------------------------------------------------------ rows an org admin's tree has no place for

    /**
     * A menu a site admin keeps for site admins is no row of an org admin's tree, and the rows inside it that the
     * org admin may manage would go with it. They wait on the shelf instead: selectable, changeable, and movable
     * into a menu the org admin sees, with nothing said of the menu that holds them.
     */
    @Test
    public void rowsInsideAMenuTheOrgAdminCannotSeeWaitOnTheShelf() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final SitePageCommands site = siteAdmin();
        assertTrue(admin.addMenu(orgId, "Staff", null));
        final String staff = admin.treeOf(orgId).get(5).name();
        assertTrue(admin.addMenu(orgId, "Open", null));
        final String open = admin.treeOf(orgId).get(6).name();
        assertTrue(admin.addPageIn(orgId, "Inside", "inside", staff));
        assertTrue(admin.addMenu(orgId, "Deep", staff));
        final String deep = admin.childrenOf(orgId, staff).get(1).name();
        assertTrue(admin.addPageIn(orgId, "Leaf", "leaf", deep));
        assertTrue(admin.addPageIn(orgId, "Plain", "plain", open));
        assertFalse(admin.isStranded(orgId, admin.rowOf(orgId, "inside")) || admin.isStranded(orgId, null));
        assertEquals(admin.shelfOf(orgId), List.of());
        // A hidden page of the top level is on the shelf too, where there is no earlier or later.
        assertTrue(admin.addPageIn(orgId, "Shelved", "shelved", null));
        assertTrue(admin.canMoveBy(orgId, "shelved", -1));
        assertTrue(admin.setHidden(orgId, "shelved", true));
        assertFalse(admin.canMoveBy(orgId, "shelved", -1) || admin.canMoveBy(orgId, "shelved", 1));
        final List<SitePage> shelved = reread(org).getSitePages();
        assertTrue(admin.moveBy(orgId, "shelved", -1));
        assertEquals(reread(org).getSitePages(), shelved, "a step on the shelf moves nothing");
        assertTrue(admin.removeEntry(orgId, "shelved"));

        assertTrue(site.setAccess(orgId, staff, "SITE_ADMINS", null));
        assertNull(admin.rowOf(orgId, staff), "the menu itself is the site admins'");
        assertFalse(names(admin.barOf(orgId)).contains(staff));
        assertEquals(names(admin.shelfOf(orgId)), List.of("inside", deep, "leaf"), "what was inside it");
        assertTrue(admin.isStranded(orgId, admin.rowOf(orgId, "inside")));
        assertTrue(admin.isStranded(orgId, admin.rowOf(orgId, deep)) && admin.isStranded(orgId,
                admin.rowOf(orgId, "leaf")), "a sub-menu in there and its own rows too");
        assertFalse(admin.isStranded(orgId, admin.rowOf(orgId, "plain")));
        assertFalse(site.isStranded(orgId, site.rowOf(orgId, "inside")), "a site admin's tree has it all");
        assertEquals(site.shelfOf(orgId), List.of());
        assertFalse(commandsFor(savedPerson()).isStranded(orgId, admin.rowOf(orgId, "inside")),
                "and someone who manages nothing here is told nothing");

        // On the shelf a row is whole: it is renamed, hidden and shown like any other.
        assertTrue(admin.rename(orgId, "inside", "Inside again"));
        assertEquals(admin.pathLabel(orgId, admin.rowOf(orgId, "leaf")), "Deep > Leaf", "only rows it may name");
        // It holds no place in a menu the org admin sees: nothing steps, nothing is added beside or into it.
        assertFalse(admin.canMoveBy(orgId, "inside", 1) || admin.canMoveBy(orgId, deep, -1));
        final List<SitePage> before = reread(org).getSitePages();
        assertTrue(admin.moveBy(orgId, deep, -1));
        assertEquals(reread(org).getSitePages(), before, "a step inside a menu it cannot see moves nothing");
        assertFalse(admin.canHold(orgId, deep) || admin.canHoldMenu(orgId, deep));
        assertEquals(admin.addTargetOf(orgId, "inside"), "");
        assertEquals(admin.addTargetOf(orgId, deep), "");
        assertEquals(admin.addTargetOf(orgId, "plain"), open);
        assertEquals(admin.addTargetOf(orgId, open), open);
        assertEquals(admin.addTargetOf(orgId, "@home"), "");
        assertEquals(admin.addTargetOf(orgId, "nope"), "");
        assertFalse(names(admin.moveTargets(orgId, "plain")).contains(deep), "no move into the unseen");
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.moveTo(orgId, "plain", deep,
                null))), List.of("Cannot move it there: That page is no longer on this site. Reload the page."));
        assertFalse(admin.addPageIn(orgId, "Extra", "extra", deep));

        // The way out: Move to, into a menu of its own tree or onto the menu bar.
        assertTrue(admin.canMoveToTop(orgId, "inside"));
        assertTrue(names(admin.moveTargets(orgId, "inside")).containsAll(List.of("@about", "@help", open)));
        assertFalse(names(admin.moveTargets(orgId, "inside")).contains(staff));
        assertTrue(admin.moveTo(orgId, "inside", open, null));
        assertEquals(names(admin.childrenOf(orgId, open)), List.of("plain", "inside"));
        assertTrue(admin.moveTo(orgId, deep, null, null), "a sub-menu leaves with what it holds");
        assertEquals(admin.shelfOf(orgId), List.of());
        assertEquals(names(admin.childrenOf(orgId, deep)), List.of("leaf"));
        assertTrue(admin.canHold(orgId, deep) && admin.canMoveBy(orgId, deep, -1));
        assertEquals(names(site.childrenOf(orgId, staff)), List.of(), "and the site admins' menu is empty");
    }

    /**
     * A menu refuses removal while it holds a row. When every row in it is one the caller cannot see, the menu
     * looks empty to them, and the refusal says what is in the way and who can clear it.
     */
    @Test
    public void aMenuHoldingOnlyRowsTheCallerCannotSeeSaysSoWhenItRefusesRemoval() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final SitePageCommands site = siteAdmin();
        assertTrue(admin.addMenu(orgId, "Shared", null));
        final String menu = admin.treeOf(orgId).get(5).name();
        assertTrue(site.addPageIn(orgId, "Theirs", "theirs", menu));
        assertTrue(site.setAccess(orgId, "theirs", "SITE_ADMINS", null));
        assertTrue(admin.addPageIn(orgId, "Mine", "mine", menu));
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.removeEntry(orgId, menu))),
                List.of("Cannot remove it: Move or remove what is inside this menu first."));

        assertTrue(admin.removeEntry(orgId, "mine"));
        assertEquals(admin.childrenOf(orgId, menu), List.of(), "it looks empty to the org admin");
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(admin.removeEntry(orgId, menu))),
                List.of("Cannot remove it: This menu holds something only a site admin can see. A site admin has "
                        + "to move or remove it first."));
        assertTrue(site.removeEntry(orgId, "theirs"));
        assertTrue(admin.removeEntry(orgId, menu));
    }

    // ------------------------------------------------------------------ the replica and the menu agree

    /**
     * The admin page's replica draws a row as live only when the site's menu lists it for the same person: on
     * the tree-shaped fixture, on the two stored before the tree and on the product's own site, the rows
     * {@code inMenu} answers for are exactly the rows of the menu, in the bar and inside every menu of it.
     */
    @Test
    public void theReplicasLiveRowsAreTheMenusRows() throws Exception {
        final SitePageCommands admin = siteAdmin();
        final Map<String, String> sites = Map.of(FakeData.GAMMA_ORG_ID, FakeData.GAMMA_SLUG, FakeData.ACME_ORG_ID,
                "acme", FakeData.BETA_ORG_ID, "beta", FakeData.PLATFORM_ORG_ID, Organization.PLATFORM_SLUG);
        for (final Map.Entry<String, String> entry : sites.entrySet()) {
            final String orgId = entry.getKey();
            final SiteContext site = SiteContext.org(Organization.Id.from(orgId), entry.getValue(),
                    entry.getValue() + ".unitetrip.com");
            assertEquals(live(admin, orgId, admin.barOf(orgId)), names(onSite(site, admin::getMenuTop)),
                    "the bar of " + entry.getValue());
            for (final SitePage top : admin.barOf(orgId)) {
                final List<String> menu = admin.inMenu(orgId, top)
                        ? names(onSite(site, () -> admin.menuChildren(top))) : List.of();
                final List<SitePage> drawn = admin.inMenu(orgId, top) ? admin.childrenOf(orgId, top.name())
                        : List.of();
                assertEquals(live(admin, orgId, drawn), menu, top.name() + " of " + entry.getValue());
            }
        }
    }

    private static List<String> live(final SitePageCommands admin, final String orgId, final List<SitePage> rows) {
        return names(rows.stream().filter(row -> admin.inMenu(orgId, row)).toList());
    }

    /** What the replica says of a row the menu leaves out, and that it says nothing of one it lists or one hidden. */
    @Test
    public void aRowTheMenuLeavesOutSaysWhy() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addMenu(orgId, "Empty", null));
        final String menu = admin.treeOf(orgId).get(5).name();
        assertTrue(admin.addPageIn(orgId, "Shown", "shown", null));
        assertTrue(admin.addPageIn(orgId, "Quiet", "quiet", null));
        assertTrue(admin.setHidden(orgId, "quiet", true));

        assertTrue(admin.inMenu(orgId, admin.rowOf(orgId, "@home")) && admin.inMenu(orgId,
                admin.rowOf(orgId, "@trips")) && admin.inMenu(orgId, admin.rowOf(orgId, "shown")));
        assertEquals(admin.absentReason(orgId, admin.rowOf(orgId, "shown")), "");
        assertFalse(admin.inMenu(orgId, admin.rowOf(orgId, "quiet")) || admin.inMenu(orgId, null));
        assertEquals(admin.absentReason(orgId, admin.rowOf(orgId, "quiet")), "", "a hidden row is tagged as that");
        assertEquals(admin.absentReason(orgId, null), "");
        final String empty = "A menu with nothing to show is left out of the site menu.";
        assertEquals(admin.absentReason(orgId, admin.rowOf(orgId, "@about")), empty);
        assertEquals(admin.absentReason(orgId, admin.rowOf(orgId, menu)), empty);
        assertEquals(admin.absentReason(orgId, admin.rowOf(orgId, "@donate")),
                "Appears once the organization sets a donate link under Appearance.");
        assertTrue(admin.inMenu(orgId, admin.rowOf(orgId, "@pay")) && admin.inMenu(orgId,
                admin.rowOf(orgId, "@help")), "Help holds Make Payment");
        assertFalse(commandsFor(savedPerson()).inMenu(orgId, admin.rowOf(orgId, "shown")),
                "the question is the managers' to ask");

        // A page sent to one its reader may not open is left out too, with no summary of its own to give.
        final SitePageCommands site = siteAdmin();
        assertTrue(site.addPageIn(orgId, "Vault", "vault", null));
        assertTrue(site.setRedirect(orgId, "shown", "vault"));
        assertTrue(site.setAccess(orgId, "vault", "SITE_ADMINS", null));
        assertEquals(admin.absentReason(orgId, admin.rowOf(orgId, "shown")), "Left out of the site menu.");

        final SitePageCommands product = siteAdmin();
        final String platformId = FakeData.PLATFORM_ORG_ID;
        assertEquals(product.absentReason(platformId, product.rowOf(platformId, "@trips")),
                "Not shown on this site, which lists no trips.");
        assertEquals(product.absentReason(platformId, product.rowOf(platformId, "@pay")),
                "Not shown on this site, which takes no payments.");
    }

    /** The hub card's number: the pages and links the caller may manage, for someone who is no admin as well. */
    @Test
    public void theHubCountsThePagesAndLinksTheCallerMayManage() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        final SitePageCommands site = siteAdmin();
        assertEquals(admin.entryCount(orgId), 0);
        assertTrue(admin.addMenu(orgId, "Resources", null));
        assertTrue(admin.addPageIn(orgId, "One", "one", "@about"));
        assertTrue(admin.addPageIn(orgId, "Two", "two", null));
        assertTrue(admin.setHidden(orgId, "two", true));
        assertTrue(admin.addLinkIn(orgId, "Elsewhere", "https://example.org/", "@help"));
        assertTrue(site.addPageIn(orgId, "Theirs", "theirs", null));
        assertTrue(site.setAccess(orgId, "theirs", "SITE_ADMINS", null));
        assertEquals(admin.entryCount(orgId), 3, "menus and built-in rows are not counted");
        assertEquals(site.entryCount(orgId), 4);
        assertEquals(commandsFor(savedPerson()).entryCount(orgId), 3, "a privilege holder reads the same number");
        assertEquals(admin.entryCount("no-such-org"), 0);
    }

    // ------------------------------------------------------------------ what the menu template asks

    /**
     * A menu entry's component id is made from its row's name: two names of one length stay apart (the
     * template's own replace made every character an underscore), and so do a page and the built-in row of the
     * same word.
     */
    @Test
    public void aMenuEntrysIdIsItsNameAndKeepsNamesApart() {
        final SitePageCommands pages = siteAdmin();
        final String gamma = FakeData.GAMMA_ORG_ID;
        assertEquals(pages.menuIdOf(new SitePage("about", "About Us", null, null)), "mn_about");
        assertEquals(pages.menuIdOf(new SitePage("board", "Board", null, null)), "mn_board");
        assertEquals(pages.menuIdOf(pages.rowOf(gamma, "@about")), "mn__about");
        assertEquals(pages.menuIdOf(pages.rowOf(gamma, FakeData.GAMMA_MENU_ID)), "mn_menu_6a3e1c90");
        assertEquals(pages.menuIdOf(pages.rowOf(gamma, FakeData.GAMMA_HIDDEN_PAGE)), "mn_novena-day-1");
        assertEquals(pages.menuIdOf(null), "mn_");
        final List<SitePage> all = new ArrayList<>(pages.treeOf(gamma));
        pages.treeOf(gamma).forEach(top -> all.addAll(pages.childrenOf(gamma, top.name())));
        all.addAll(pages.childrenOf(gamma, FakeData.GAMMA_SUBMENU_ID));
        assertEquals(all.stream().map(pages::menuIdOf).distinct().count(), all.size(), "one id per row of a tree");
        assertTrue(all.size() > 12 && all.stream().map(pages::menuIdOf).allMatch(id -> id.matches("[A-Za-z0-9_-]+")));
    }

    /**
     * A link's stored address reaches a page only through the link rule a new link is held to: one a script or
     * a restore wrote with another scheme, as a bare fragment, or with a blank in it (a tab there is how a path
     * turns into another host in a browser) is no entry of the menu and no link on the admin page.
     */
    @Test
    public void aStoredLinkAddressNoLinkMayHaveIsNeverWrittenIntoAPage() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        store(org, treeOf(List.of(new SitePage("link-00000001", "Bad", "javascript:alert(1)", null),
                new SitePage("link-00000002", "Top", "#top", null),
                new SitePage("link-00000003", "Tabbed", "/\t/evil.test", null),
                new SitePage("link-00000004", "Plain", "https://example.org/", null))));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");

        for (final String name : List.of("link-00000001", "link-00000002", "link-00000003")) {
            final SitePage bad = admin.rowOf(orgId, name);
            assertEquals(admin.hrefOf(bad), "", name);
            assertEquals(admin.addressOf(bad), "", name);
            assertEquals(admin.viewUrl(orgId, bad), "", name);
            assertEquals(admin.editUrl(orgId, bad), "", name);
            assertFalse(admin.inMenu(orgId, bad), name);
            assertEquals(admin.absentReason(orgId, bad), "Left out of the site menu.", name);
        }
        assertEquals(names(onSite(site, admin::getMenuTop)), List.of("@home", "@trips", "@admin", "@help",
                "link-00000004"), "the menu draws no entry for them");
        final SitePage plain = admin.rowOf(orgId, "link-00000004");
        assertEquals(admin.hrefOf(plain), "https://example.org/");
        assertEquals(admin.addressOf(plain), "https://example.org/");
        assertEquals(admin.viewUrl(orgId, plain), "https://example.org/");
    }

    /** The Trips menu's one rule, for an organization and for the host a request came to. */
    @Test
    public void theTripsMenuIsOnEverySiteButTheProductsOwn() throws Exception {
        final SitePageCommands pages = siteAdmin();
        final String platformId = FakeData.PLATFORM_ORG_ID;
        assertTrue(pages.tripsInMenu(FakeData.ACME_ORG_ID));
        assertFalse(pages.tripsInMenu(platformId));
        assertTrue(onSite(SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID), "acme", "acme.unitetrip.com"),
                pages::isTripsInMenu));
        assertFalse(onSite(SiteContext.org(Organization.Id.from(platformId), Organization.PLATFORM_SLUG,
                "unitetrip.com"), pages::isTripsInMenu));
        assertTrue(onSite(SiteContext.shared("visitqueenofpeace.com"), pages::isTripsInMenu));
        assertFalse(onSite(SiteContext.marketing("unitetrip.com"), pages::isTripsInMenu), "the placeholder host");
    }

    /**
     * A redirect typed as an absolute address of the organization's own site is the page it names: stored by
     * name, shown as a page, and no way round the loop check.
     */
    @Test
    public void anAbsoluteAddressOfTheSitesOwnHostIsAPageHop() throws Exception {
        final SitePageCommands pages = siteAdmin();
        final String gamma = FakeData.GAMMA_ORG_ID;
        SiteIndex.getInstance().refresh();
        final String own = "https://" + FakeData.GAMMA_SLUG + ".localhost/p/" + FakeData.GAMMA_REDIRECT_TARGET;
        final SitePage typed = new SitePage("typed", "Typed", null, null).withRedirect(own);
        assertEquals(pages.redirectMode(gamma, typed), "page");
        assertEquals(pages.redirectPage(gamma, typed), FakeData.GAMMA_REDIRECT_TARGET);
        assertEquals(pages.redirectLabel(gamma, typed), "About Us");
        final SitePage outside = typed.withRedirect("https://example.org/p/about");
        assertEquals(pages.redirectMode(gamma, outside), "url");
        assertEquals(pages.redirectPage(gamma, outside), "");
        assertEquals(pages.redirectPage(gamma, typed.withRedirect(null)), "");
        assertEquals(pages.redirectPage(gamma, null), "");
        // The target's own address on the site's own host would send its readers back to it: refused as a loop.
        assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(pages.setRedirect(gamma,
                FakeData.GAMMA_REDIRECT_TARGET, "http://" + FakeData.GAMMA_SLUG + ".localhost:8080/page.xhtml?name="
                        + FakeData.GAMMA_REDIRECT_PAGE))),
                List.of("Cannot send visitors there: That would send visitors in a circle, back to this page."));
    }

    /**
     * One request reads an organization's list once, and after a write it reads what the write stored: the page
     * drawn after a save shows the save even when the cache still answers with the row from before it.
     */
    @Test
    public void aRequestReadsTheListOnceAndAfterAWriteWhatTheWriteStored() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final SitePageCommands admin = commandsFor(orgAdmin);
        assertTrue(admin.addPageIn(orgId, "A", "a", null));
        final Map<String, Object> request = new HashMap<>();
        try {
            TestFaces.install(request);
            assertTrue(admin.treeOf(orgId) != admin.treeOf(orgId), "each answer is its own list");
            assertEquals(names(admin.treeOf(orgId)).get(5), "a");
            // Behind the request's back (another request's save): this request keeps the list it read.
            store(org, treeOf(List.of()));
            assertEquals(names(admin.treeOf(orgId)).get(5), "a");
            assertEquals(admin.entryCount(orgId), 1);
        } finally {
            TestFaces.clear();
        }
        assertEquals(admin.entryCount(orgId), 0, "outside a request nothing is kept");
        try {
            TestFaces.install(request);
            request.clear();
            assertTrue(admin.addPageIn(orgId, "B", "b", null));
            // What the cache answers after the save is not asked again: the request holds what it stored.
            store(org, treeOf(List.of()));
            assertEquals(names(admin.treeOf(orgId)).get(5), "b");
            assertEquals(admin.suggestName(orgId, "B"), "b-2");
        } finally {
            TestFaces.clear();
        }
        assertEquals(commandsFor(savedPerson()).suggestName(orgId, "B"), "",
                "which addresses a site uses is its managers' to learn");
    }

    /** One address to a search engine: the organization's own, whichever host the request came to. */
    @Test
    public void theCanonicalAddressIsOnTheOrganizationsOneAddress() throws Exception {
        final Person orgAdmin = savedPerson();
        final Organization org = hostedOrgWithAdmin(orgAdmin);
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), "custom.example.org");
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getServerName()).thenReturn("custom.example.org");
        Mockito.when(request.getServerPort()).thenReturn(443);
        Mockito.when(request.getRequestURL()).thenReturn(new StringBuffer("https://custom.example.org/p/mission"));
        Mockito.when(request.getRequestURI()).thenReturn("/p/mission");
        Mockito.when(request.getParameter("lang")).thenReturn("es");
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequest()).thenReturn(request);
        final FacesContext ctx = Mockito.mock(FacesContext.class);
        Mockito.when(ctx.getExternalContext()).thenReturn(external);
        TestFaces.install(ctx);
        try {
            final String root = SiteCommands.orgSiteRoot(org, request);
            assertFalse(root.contains("custom.example.org"), "the organization's one address is not this host");
            assertEquals(onSite(site, () -> siteAdmin().canonicalUrl("mission")), root + "/p/mission?lang=es");
            assertEquals(onSite(SiteContext.shared("custom.example.org"), () -> siteAdmin().canonicalUrl("mission")),
                    "https://custom.example.org/p/mission?lang=es", "a site with no organization: the request's");
            assertNull(onSite(site, () -> siteAdmin().canonicalUrl(null)));
        } finally {
            TestFaces.clear();
        }
        assertEquals(SitePageCommands.canonicalAt("https://x.example.org", null, "mission"),
                "https://x.example.org/p/mission");
    }

    // ------------------------------------------------------------------ helpers

    private void store(final Organization org, final List<SitePage> rows) throws IOException {
        final Organization stored = reread(org);
        stored.setSitePages(rows);
        assertTrue(dao.saveOrganization(stored));
    }

    /**
     * The stored tree holding {@code rows} beside the built-in ones. The built-in rows have to be there first:
     * without one a list reads as written before the tree, and its top-level pages as out of the menu.
     */
    private static List<SitePage> treeOf(final List<SitePage> rows) {
        final List<SitePage> all = new ArrayList<>(SiteMenu.normalize(List.of()));
        all.addAll(rows);
        return SiteMenu.stored(all);
    }

    private static void languages(final String orgId, final String tags) {
        assertTrue(new OrgCommands(TestCallers::siteAdminHoldingNothing).saveOrgSettings(orgId,
                Map.of(KnownSettings.SITE_LANGUAGES.getName(), tags)));
    }
}
