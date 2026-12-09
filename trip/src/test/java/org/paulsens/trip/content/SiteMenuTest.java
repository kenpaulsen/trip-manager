package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.paulsens.trip.content.SiteMenu.Target;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.model.SitePage.Access;
import org.paulsens.trip.model.SitePage.BuiltIn;
import org.paulsens.trip.model.SitePage.Placement;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The menu tree's rules: how a list stored before the tree reads, which built-in rows are added and where, what is
 * repaired, what may sit where, the placement a write mirrors for an older build, and where a redirect ends.
 */
public class SiteMenuTest {

    private static final List<String> BUILT_INS = List.of("@home", "@about", "@trips", "@store", "@admin", "@help",
            "@donate", "@pay");

    // ------------------------------------------------------------------ legacy rows

    @Test
    public void aListFromBeforeTheTreeReadsAsTheMenuItWas() {
        final List<SitePage> stored = List.of(page("about", "ABOUT"), page("board", "ABOUT"), page("faq", "HELP"),
                link("link-1a2b3c4d", "HELP"), page("novena", "HIDDEN"), page("odd", "SIDEBAR"),
                new SitePage("bare", "Bare", null, null));
        final List<SitePage> before = List.copyOf(stored);

        final List<SitePage> tree = SiteMenu.normalize(stored);

        assertEquals(names(tree), List.of("@home", "@about", "@trips", "@store", "@admin", "@help", "about", "board",
                "faq", "link-1a2b3c4d", "novena", "odd", "bare", "@donate", "@pay"));
        assertEquals(names(SiteMenu.top(tree)), List.of("@home", "@about", "@trips", "@store", "@admin", "@help",
                "novena", "odd", "bare"), "today's order, then what was out of the menu");
        assertEquals(names(SiteMenu.childrenOf(tree, "@about")), List.of("about", "board"));
        assertEquals(names(SiteMenu.childrenOf(tree, "@help")), List.of("faq", "link-1a2b3c4d", "@donate", "@pay"),
                "the organization's Help entries come before Donate and Make Payment, as they always did");
        assertEquals(names(hidden(tree)), List.of("novena", "odd", "bare"),
                "out of the menu, an unknown placement and none at all: all hidden");
        assertEquals(stored, before, "the stored list is not touched");
        assertEquals(row(tree, "about"), page("about", "ABOUT").withParent("@about"), "nothing else changes");
        assertNull(row(tree, "@trips").title(), "a built-in nobody renamed shows its own label");
    }

    @Test
    public void anEmptyListIsTheBuiltInMenu() {
        assertEquals(names(SiteMenu.normalize(null)), BUILT_INS);
        assertEquals(names(SiteMenu.normalize(List.of())), BUILT_INS);
        assertEquals(names(SiteMenu.top(SiteMenu.normalize(null))),
                List.of("@home", "@about", "@trips", "@store", "@admin", "@help"));
        assertTrue(hidden(SiteMenu.normalize(null)).isEmpty());
    }

    // ------------------------------------------------------------------ built-ins

    @Test
    public void aStoredBuiltInKeepsItsPositionTitleAndHiding() {
        final SitePage help = SitePage.builtIn(BuiltIn.HELP).withTitle("Support");
        final SitePage trips = SitePage.builtIn(BuiltIn.TRIPS).withTitle("Journeys").withHidden(true);
        final SitePage top = page("top", "HIDDEN");
        final List<SitePage> stored = List.of(help, page("a", "HELP").withParent("@help"), trips,
                SitePage.builtIn(BuiltIn.ADMIN), SitePage.builtIn(BuiltIn.DONATE).withHidden(true), top);

        final List<SitePage> tree = SiteMenu.normalize(stored);

        assertEquals(names(tree), List.of("@home", "@about", "@help", "a", "@trips", "@store", "@admin", "@donate",
                "top", "@pay"), "a missing built-in goes right after the one before it; Make Payment at the end");
        assertEquals(row(tree, "@store"), SitePage.builtIn(BuiltIn.STORE),
                "the Store row a tree stored before it existed lacks: added as it ships, after Trips where Trips is");
        assertEquals(row(tree, "@help"), help);
        assertEquals(row(tree, "@trips"), trips);
        assertEquals(row(tree, "top"), top, "once a build with the tree saved the list, HIDDEN alone hides nothing");
        assertEquals(names(hidden(tree)), List.of("@trips", "@donate"));
        assertEquals(names(SiteMenu.childrenOf(tree, "@help")), List.of("a", "@donate", "@pay"));
    }

    /**
     * The Store row came after the tree: a list stored without one gets it right after Trips when it is read, so
     * no organization's row is migrated, and the list itself is left as it was until the next write stores it.
     */
    @Test
    public void theStoreRowIsReadIntoAStoredTreeThatHasNoneRightAfterTrips() {
        final List<SitePage> stored = List.of(SitePage.builtIn(BuiltIn.HOME), SitePage.builtIn(BuiltIn.ABOUT),
                SitePage.builtIn(BuiltIn.TRIPS), SitePage.builtIn(BuiltIn.ADMIN), SitePage.builtIn(BuiltIn.HELP),
                page("faq", "HELP").withParent("@help"), SitePage.builtIn(BuiltIn.DONATE),
                SitePage.builtIn(BuiltIn.PAY));
        final List<SitePage> before = List.copyOf(stored);

        final List<SitePage> tree = SiteMenu.normalize(stored);

        assertEquals(names(tree), List.of("@home", "@about", "@trips", "@store", "@admin", "@help", "faq", "@donate",
                "@pay"), "one more row, after Trips; every stored row where it was");
        assertEquals(stored, before, "reading adds the row to the answer, never to the stored list");
        final SitePage store = row(tree, "@store");
        assertNull(store.parent(), "at the top level");
        assertNull(store.title(), "under the application's own label");
        assertFalse(store.isHidden(), "shown, as far as the list goes: whether a store is open is not the list's");
        assertEquals(names(SiteMenu.stored(stored)), names(tree), "and the next write stores it there");
        assertEquals(SiteMenu.normalize(tree), tree, "a list that has the row is read as it is");

        final List<SitePage> movedTrips = List.of(SitePage.builtIn(BuiltIn.HELP), SitePage.builtIn(BuiltIn.TRIPS),
                SitePage.builtIn(BuiltIn.HOME), SitePage.builtIn(BuiltIn.ADMIN));
        assertEquals(names(SiteMenu.top(SiteMenu.normalize(movedTrips))),
                List.of("@help", "@trips", "@store", "@home", "@about", "@admin"),
                "it follows Trips to wherever the organization moved Trips");
    }

    /** A stored Store row is the organization's like any built-in: where they put it, renamed, hidden. */
    @Test
    public void aStoredStoreRowKeepsItsPositionTitleAndHiding() {
        final SitePage shop = SitePage.builtIn(BuiltIn.STORE).withTitle("Shop").withHidden(true);
        final List<SitePage> stored = List.of(shop, SitePage.builtIn(BuiltIn.HOME), SitePage.builtIn(BuiltIn.ABOUT),
                SitePage.builtIn(BuiltIn.TRIPS), SitePage.builtIn(BuiltIn.ADMIN), SitePage.builtIn(BuiltIn.HELP));

        final List<SitePage> tree = SiteMenu.normalize(stored);

        assertEquals(names(SiteMenu.top(tree)), List.of("@store", "@home", "@about", "@trips", "@admin", "@help"),
                "first, where it was stored, not back after Trips");
        assertEquals(row(tree, "@store"), shop, "its title and its hiding are kept");
        assertEquals(names(hidden(tree)), List.of("@store"));
        assertTrue(BuiltIn.STORE.hideable(), "Store may be hidden: only Admin may not");
        assertTrue(BuiltIn.STORE.isTopLevel());
        assertFalse(BuiltIn.STORE.holdsChildren(), "it is a link, not a menu");

        final SitePage misplaced = SitePage.builtIn(BuiltIn.STORE).withParent("@help");
        final List<SitePage> repaired = SiteMenu.normalize(List.of(SitePage.builtIn(BuiltIn.HELP), misplaced));
        assertNull(row(repaired, "@store").parent(), "a built-in is put back at the top level");
        assertFalse(SiteMenu.mayHold(repaired, "@store", page("x", null)), "and holds no row");
        assertEquals(SiteMenu.misfit(repaired, "@about", row(repaired, "@store")), SiteMenu.Misfit.FIXED);
    }

    @Test
    public void aRowWithoutAParentStillFollowsItsPlacementOnceTheTreeIsStored() {
        // What a rolled-back build leaves behind: it drops the parent and keeps the mirrored placement.
        final List<SitePage> tree = SiteMenu.normalize(List.of(SitePage.builtIn(BuiltIn.HOME), page("a", "ABOUT"),
                page("h", "HELP")));
        assertEquals(row(tree, "a").parent(), "@about");
        assertEquals(row(tree, "h").parent(), "@help");
        assertTrue(hidden(tree).isEmpty());
    }

    // ------------------------------------------------------------------ order and stability

    @Test
    public void normalizingAgainChangesNothing() {
        final List<SitePage> legacy = SiteMenu.normalize(List.of(page("about", "ABOUT"), page("faq", "HELP"),
                page("novena", "HIDDEN")));
        assertEquals(SiteMenu.normalize(legacy), legacy);

        final List<SitePage> edited = new ArrayList<>(legacy);
        edited.add(3, link("link-00000001", null));
        edited.add(SitePage.menu("menu-00000001", "Resources"));
        edited.add(SitePage.menu("menu-00000002", "More").withParent("menu-00000001"));
        edited.add(page("deep", null).withParent("menu-00000002"));
        edited.add(page("quiet", null).withParent("@about").withHidden(true));
        assertEquals(SiteMenu.normalize(edited), edited, "a well-formed tree is left exactly as it is");

        final List<SitePage> written = SiteMenu.withLegacyPlacement(edited);
        assertEquals(SiteMenu.normalize(written), written,
                "what a write stores reads back as itself: the visible top-level link is not hidden again");
        assertFalse(row(written, "link-00000001").isHidden());
        assertEquals(names(written), names(edited), "and in the same order");
    }

    @Test
    public void aWriteMirrorsThePlacementAnOlderBuildReads() {
        final List<SitePage> tree = List.of(SitePage.builtIn(BuiltIn.ABOUT), SitePage.builtIn(BuiltIn.HELP),
                page("a", null).withParent("@about"), page("quiet", "ABOUT").withParent("@about").withHidden(true),
                link("link-00000001", null).withParent("@help"), page("top", "ABOUT"),
                SitePage.menu("menu-00000001", "Resources").withParent("@about"),
                page("inner", "HELP").withParent("menu-00000001"), SitePage.builtIn(BuiltIn.PAY));

        final List<SitePage> written = SiteMenu.withLegacyPlacement(tree);

        assertEquals(written.stream().map(SitePage::where).toList(), List.of(Placement.HIDDEN, Placement.HIDDEN,
                Placement.ABOUT, Placement.HIDDEN, Placement.HELP, Placement.HIDDEN, Placement.HIDDEN,
                Placement.HIDDEN, Placement.HIDDEN), "a page or a link in About or Help, shown; nothing else: an"
                        + " older build would list a menu or a built-in row there as a page it cannot serve");
        assertEquals(written.stream().map(row -> row.withPlacement(null)).toList(),
                tree.stream().map(row -> row.withPlacement(null)).toList(), "only the placement is rewritten");
    }

    // ------------------------------------------------------------------ repairs

    @Test
    public void aMalformedListIsRepairedNeverRefused() {
        final List<SitePage> stored = Arrays.asList(
                null,
                new SitePage(null, "No name", null, "ABOUT"),
                new SitePage(" ", "Blank name", null, "ABOUT"),
                SitePage.builtIn(BuiltIn.ADMIN).withHidden(true),
                SitePage.builtIn(BuiltIn.HOME).withParent("@about"),
                SitePage.builtIn(BuiltIn.PAY).withParent(null),
                page("twice", null).withParent("@about"),
                page("twice", null).withParent("@help"),
                page("orphan", null).withParent("menu-99999999"),
                page("under-page", null).withParent("twice"),
                page("under-trips", null).withParent("@trips"),
                page("under-donate", null).withParent("@donate"),
                page("self", null).withParent("self"),
                SitePage.menu("menu-0000000a", "A").withParent("menu-0000000b"),
                SitePage.menu("menu-0000000b", "B").withParent("menu-0000000a"),
                SitePage.menu("menu-00000001", "One").withParent("@about"),
                SitePage.menu("menu-00000002", "Two").withParent("menu-00000001"),
                page("in-two", null).withParent("menu-00000002"),
                page("in-one", null).withParent("menu-00000001"),
                new SitePage("@later", "Later", null, null).withParent("@about"));

        final List<SitePage> tree = SiteMenu.normalize(stored);

        assertEquals(names(tree), List.of("@admin", "@help", "@home", "@about", "@trips", "@store", "@pay", "twice",
                "orphan", "under-page", "under-trips", "under-donate", "self", "menu-0000000a", "menu-0000000b",
                "menu-00000001", "menu-00000002", "in-two", "in-one", "@later", "@donate"),
                "nothing named is lost, the first of a name wins, and a stored row keeps its place");
        assertFalse(row(tree, "@admin").isHidden(), "Admin is never hidden");
        assertNull(row(tree, "@home").parent(), "a top-level built-in stays at the top");
        assertEquals(row(tree, "@pay").parent(), "@help", "Make Payment stays in Help");
        assertEquals(row(tree, "twice").parent(), "@about");
        assertEquals(names(hidden(tree)), List.of("orphan", "under-page", "under-trips", "under-donate", "self",
                "menu-0000000a", "menu-00000002", "@later"));
        assertEquals(row(tree, "menu-0000000b").parent(), "menu-0000000a",
                "moving one menu of a loop out mends it: the other is its sub-menu again");
        for (final SitePage moved : hidden(tree)) {
            assertNull(moved.parent(), moved.name() + " goes to the top level");
        }
        assertEquals(row(tree, "menu-00000001").parent(), "@about", "a sub-menu of About is fine");
        assertEquals(row(tree, "in-one").parent(), "menu-00000001");
        assertEquals(row(tree, "in-two").parent(), "menu-00000002",
                "the rows of a menu that was moved out go with it");
        for (final SitePage row : tree) {
            final int depth = SiteMenu.depthOf(tree, row);
            assertTrue(depth >= 1 && depth <= SiteMenu.MAX_DEPTH, row.name() + " at depth " + depth);
        }
        assertEquals(SiteMenu.normalize(tree), tree, "a repaired tree needs no more repair");
    }

    @Test
    public void depthCountsParentsAndGivesUpOnABrokenChain() {
        final List<SitePage> tree = List.of(SitePage.builtIn(BuiltIn.ABOUT),
                SitePage.menu("menu-00000001", "One").withParent("@about"),
                page("leaf", null).withParent("menu-00000001"), page("lost", null).withParent("gone"),
                page("a", null).withParent("b"), page("b", null).withParent("a"));
        assertEquals(SiteMenu.depthOf(tree, row(tree, "@about")), 1);
        assertEquals(SiteMenu.depthOf(tree, row(tree, "menu-00000001")), 2);
        assertEquals(SiteMenu.depthOf(tree, row(tree, "leaf")), 3);
        assertEquals(SiteMenu.depthOf(tree, row(tree, "lost")), -1);
        assertEquals(SiteMenu.depthOf(tree, row(tree, "a")), -1);
        assertEquals(SiteMenu.depthOf(tree, page("new", null).withParent("leaf")), 4, "a row not in the list yet");
    }

    // ------------------------------------------------------------------ what may sit where

    @Test
    public void whatMaySitWhere() {
        final SitePage top = SitePage.menu("menu-00000001", "Top");
        final SitePage sub = SitePage.menu("menu-00000002", "Sub").withParent("menu-00000001");
        final SitePage aboutSub = SitePage.menu("menu-00000003", "About sub").withParent("@about");
        final SitePage empty = SitePage.menu("menu-00000004", "Empty");
        final SitePage leaf = page("leaf", null);
        final SitePage link = link("link-00000001", null);
        final List<SitePage> tree = SiteMenu.normalize(List.of(SitePage.builtIn(BuiltIn.HOME), top, sub, aboutSub,
                empty, leaf, link, page("in-sub", null).withParent("menu-00000002")));

        for (final SitePage row : List.of(top, sub, empty, leaf, link)) {
            assertTrue(SiteMenu.mayHold(tree, null, row), row.name() + " may sit at the top level");
        }
        for (final String parent : List.of("@about", "@help", "menu-00000001", "menu-00000002", "menu-00000003")) {
            assertTrue(SiteMenu.mayHold(tree, parent, leaf), "a page in " + parent);
            assertTrue(SiteMenu.mayHold(tree, parent, link), "a link in " + parent);
        }
        for (final String parent : List.of("@home", "@trips", "@admin", "@donate", "@pay", "leaf", "link-00000001",
                "in-sub", "gone")) {
            assertFalse(SiteMenu.mayHold(tree, parent, leaf), "nothing goes in " + parent);
        }

        assertTrue(SiteMenu.mayHold(tree, "@about", empty), "a menu in About");
        assertTrue(SiteMenu.mayHold(tree, "@help", empty));
        assertTrue(SiteMenu.mayHold(tree, "menu-00000001", empty), "a menu in a top-level menu");
        assertTrue(SiteMenu.mayHold(tree, "menu-00000004", sub), "a sub-menu moves to another top-level menu");
        assertFalse(SiteMenu.mayHold(tree, "menu-00000002", empty), "no menu in a sub-menu");
        assertFalse(SiteMenu.mayHold(tree, "menu-00000003", empty));
        assertFalse(SiteMenu.mayHold(tree, "@about", top), "a menu holding a sub-menu cannot become one");
        assertFalse(SiteMenu.mayHold(tree, "menu-00000004", top));
        assertFalse(SiteMenu.mayHold(tree, "@trips", empty));
        assertFalse(SiteMenu.mayHold(tree, "menu-00000001", top), "not in itself");
        assertFalse(SiteMenu.mayHold(tree, "menu-00000002", top), "nor in a row under it");

        assertTrue(SiteMenu.mayHold(tree, null, row(tree, "@trips")), "a built-in stays where it belongs");
        assertFalse(SiteMenu.mayHold(tree, "@about", row(tree, "@trips")));
        assertFalse(SiteMenu.mayHold(tree, "menu-00000001", row(tree, "@home")));
        assertTrue(SiteMenu.mayHold(tree, "@help", row(tree, "@donate")));
        assertTrue(SiteMenu.mayHold(tree, "@help", row(tree, "@pay")));
        assertFalse(SiteMenu.mayHold(tree, null, row(tree, "@pay")), "Make Payment never leaves Help");
        assertFalse(SiteMenu.mayHold(tree, "@about", row(tree, "@donate")));
        assertFalse(SiteMenu.mayHold(tree, null, new SitePage("@later", null, null, null)));
        assertFalse(SiteMenu.mayHold(tree, null, null));
    }

    // ------------------------------------------------------------------ redirects

    @Test
    public void aRedirectEndsAtAPageOrAUrl() {
        final List<SitePage> tree = List.of(page("plain", null), page("to-page", null).withRedirect("plain"),
                page("to-url", null).withRedirect("https://example.org/give"),
                page("to-path", null).withRedirect("/trip/pay.jsf"),
                page("first", null).withRedirect("second"), page("second", null).withRedirect("to-page"),
                page("via-url", null).withRedirect("to-url"));

        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "plain")), Optional.empty(), "no redirect");
        assertEquals(SiteMenu.resolveRedirect(tree, null), Optional.empty());
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "to-page")), toPage(tree, "plain"));
        assertTrue(SiteMenu.resolveRedirect(tree, row(tree, "to-page")).orElseThrow().isPage());
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "to-url")), toUrl("https://example.org/give"));
        assertFalse(SiteMenu.resolveRedirect(tree, row(tree, "to-url")).orElseThrow().isPage());
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "to-path")), toUrl("/trip/pay.jsf"));
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "first")), toPage(tree, "plain"), "three hops");
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "via-url")), toUrl("https://example.org/give"),
                "a page's own redirect to a URL is followed too");
    }

    @Test
    public void aRedirectThatLeadsNowhereIsNoRedirect() {
        final List<SitePage> tree = List.of(page("self", null).withRedirect("self"),
                page("a", null).withRedirect("b"), page("b", null).withRedirect("a"),
                page("into-loop", null).withRedirect("a"), page("gone", null).withRedirect("deleted"),
                link("link-00000001", null), page("to-link", null).withRedirect("link-00000001"),
                SitePage.menu("menu-00000001", "Menu"), page("to-menu", null).withRedirect("menu-00000001"),
                page("h0", null).withRedirect("h1"), page("h1", null).withRedirect("h2"),
                page("h2", null).withRedirect("h3"), page("h3", null).withRedirect("h4"),
                page("h4", null).withRedirect("h5"), page("h5", null));

        for (final String name : List.of("self", "a", "b", "into-loop", "gone", "to-link", "to-menu")) {
            assertEquals(SiteMenu.resolveRedirect(tree, row(tree, name)), Optional.empty(), name);
        }
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "h0")), toPage(tree, "h5"), "five hops are followed");
        assertEquals(SiteMenu.resolveRedirect(tree, page("h", null).withRedirect("h0")), Optional.empty(),
                "a sixth is not");
    }

    /**
     * A redirect written as a page's ADDRESS is a redirect to that page: followed as a hop, so the loop check and
     * the hop limit apply to it. However the address is spelled, a page sent to its own address (or two pages
     * sent to each other's) is no redirect at all, never a browser going round in circles.
     */
    @Test
    public void aRedirectToAPagesAddressIsARedirectToThatPage() {
        assertEquals(SiteMenu.pageNameOf("mission"), "mission");
        assertNull(SiteMenu.pageNameOf(null));
        for (final String address : List.of("/p/mission", "/page.jsf?name=mission", "/p/mission?lang=es",
                "/p/mission#top", "/p/mission;jsessionid=x", "/p/%6Dission", "/page.jsf?lang=es&name=mission",
                "/page.jsf?name=mission%20", "/page.jsf?name=mission&edit=true#top",
                // The parameter's NAME percent-encoded: a server decodes it before it reads the page name.
                "/page.jsf?%6Eame=mission", "/page.jsf?lang=es&n%61me=mission", "/faces/page.xhtml?%6eame=mission")) {
            assertEquals(SiteMenu.pageNameOf(address), "mission", address);
        }
        for (final String other : List.of("/p/", "/p/a/b", "/p/Mission", "/page.jsf", "/page.jsf?id=mission",
                "/trip/pay.jsf", "/pages/mission", "https://example.org/p/mission", "/p/%zz", "Not A Page",
                "/page.jsf?name", "/page.jsf?%zzname=mission", "/page.jsf?xname=mission")) {
            assertNull(SiteMenu.pageNameOf(other), other);
        }

        // Every address the page host answers at is the page: each mapping of the Faces Servlet, and a path a
        // server would normalize to one of them.
        for (final String address : List.of("/page.xhtml?name=mission", "/page.faces?name=mission",
                "/faces/page.xhtml?name=mission", "/faces/page.jsf?name=mission", "/p/./mission", "/p//mission",
                "/x/../p/mission", "/p/%2E/mission", "/./page.jsf?name=mission", "/p;v=1/mission;w=2")) {
            assertEquals(SiteMenu.pageNameOf(address), "mission", address);
        }
        for (final String other : List.of("/p/../mission", "/page.html?name=mission", "/faces/p/mission",
                "/board/page.jsf?name=mission", "/pagexjsf?name=mission")) {
            assertNull(SiteMenu.pageNameOf(other), other);
        }
        // An absolute address of the site's OWN host is the page too; any other host's is an outside address.
        final Predicate<String> own = Set.of("gamma.example.org", "www.gamma.org")::contains;
        for (final String address : List.of("https://gamma.example.org/p/mission", "http://www.gamma.org/p/mission",
                "HTTPS://GAMMA.example.org:8443/page.jsf?name=mission#top",
                "https://gamma.example.org/faces/page.xhtml?lang=es&name=mission")) {
            assertEquals(SiteMenu.pageNameOf(address, own), "mission", address);
        }
        for (final String other : List.of("https://example.org/p/mission", "https://gamma.example.org",
                "https://gamma.example.org/", "https://gamma.example.org.evil.test/p/mission",
                "https://user@evil.test/p/mission?x=gamma.example.org", "https://gamma.example.org/p/a b",
                "ftp://gamma.example.org/p/mission")) {
            assertNull(SiteMenu.pageNameOf(other, own), other);
        }
        final List<SitePage> own2 = List.of(page("a", null).withRedirect("https://gamma.example.org/p/b"),
                page("b", null).withRedirect("/page.xhtml?name=a"), page("c", null));
        assertTrue(SiteMenu.wouldLoop(own2, "a", "https://gamma.example.org/p/b", own), "a loop through the host");
        assertFalse(SiteMenu.wouldLoop(own2, "a", "https://gamma.example.org/p/b"), "which nobody named here");
        assertEquals(SiteMenu.resolveRedirect(own2, own2.get(0), hop -> true, own), Optional.empty(),
                "a circle through the site's own address is no redirect at all");
        assertEquals(SiteMenu.resolveRedirect(List.of(page("a", null).withRedirect("https://gamma.example.org/p/c"),
                page("c", null)), page("a", null).withRedirect("https://gamma.example.org/p/c"), hop -> true, own)
                .orElseThrow().page().name(), "c", "and a hop through it is a page hop");

        final List<SitePage> tree = List.of(page("self", null).withRedirect("/p/self"),
                page("old-self", null).withRedirect("/page.jsf?name=old-self"),
                page("a", null).withRedirect("/p/b"), page("b", null).withRedirect("/p/a?x=1"),
                page("plain", null), page("to-plain", null).withRedirect("/p/plain"),
                page("gone", null).withRedirect("/p/deleted"));
        for (final String name : List.of("self", "old-self", "a", "b", "gone")) {
            assertEquals(SiteMenu.resolveRedirect(tree, row(tree, name)), Optional.empty(), name);
        }
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "to-plain")), toPage(tree, "plain"));
        assertTrue(SiteMenu.wouldLoop(tree, "x", "/p/x"), "its own address");
        assertTrue(SiteMenu.wouldLoop(tree, "x", "/page.jsf?name=x"), "its old address");
        final List<SitePage> chain = List.of(page("b", null).withRedirect("/p/x"), page("x", null));
        assertTrue(SiteMenu.wouldLoop(chain, "x", "/p/b"), "through a page that is sent to it by address");
        assertFalse(SiteMenu.wouldLoop(chain, "x", "/trip/pay.jsf"));
    }

    /**
     * The walk stops at the first page its reader may not see and answers THAT page, whose own address then
     * refuses the reader: a restricted page in the middle never hands its target to someone who cannot open it.
     */
    @Test
    public void aRedirectStopsAtAPageItsReaderMayNotSee() {
        final List<SitePage> tree = List.of(page("open", null).withRedirect("staff"),
                page("staff", null).withAccess(Access.ORG_ADMINS).withRedirect("https://example.org/secret"),
                page("first", null).withRedirect("open"), page("to-closed", null).withRedirect("closed"),
                page("closed", null).withAccess(Access.SIGNED_IN));
        final Predicate<SitePage> visitor = row -> row.who() == Access.EVERYONE;

        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "open"), visitor), toPage(tree, "staff"));
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "first"), visitor), toPage(tree, "staff"));
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "to-closed"), visitor), toPage(tree, "closed"));
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "open"), row -> true),
                toUrl("https://example.org/secret"), "a reader who may see it is sent on");
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "open")), toUrl("https://example.org/secret"));
        assertEquals(SiteMenu.resolveRedirect(tree, row(tree, "staff"), visitor),
                toUrl("https://example.org/secret"), "the page asked for is its host's to check, not the walk's");
    }

    /** An address with a blank, a control character or a backslash anywhere in it is no address at all. */
    @Test
    public void anAddressWithAControlCharacterOrABackslashIsRefused() {
        for (final String bad : List.of("/trip/pay.jsf\r\nSet-Cookie: x=1", "/a b", "/a\tb", "/a\u0000b",
                "/a\u007Fb", "/a\\b", "/x/\\evil.example.org", "https://example.org/a b",
                "https://example.org/\\x", "/a\u000Bb")) {
            assertEquals(SiteMenu.linkUrl(bad), "", bad);
            assertEquals(SiteMenu.resolveRedirect(List.of(), page("from", null).withRedirect(bad)), Optional.empty(),
                    bad);
        }
        assertEquals(SiteMenu.linkUrl("/trip/pay.jsf?trip=1&x=%20y#part"), "/trip/pay.jsf?trip=1&x=%20y#part");
        // An http(s) address that names no site: a browser resolves it against the page it is on, so
        // "https:/p/mission" on the site IS /p/mission, behind an address no loop check reads as that page.
        for (final String relative : List.of("https:/p/mission", "https:mission", "https:///p/mission",
                "HTTP:/page.jsf?name=mission", "https:?name=mission")) {
            assertEquals(SiteMenu.linkUrl(relative), "", relative);
            assertNull(SiteMenu.pageNameOf(relative, host -> true), relative);
            assertEquals(SiteMenu.resolveRedirect(List.of(), page("mission", null).withRedirect(relative)),
                    Optional.empty(), relative);
        }
        // Every address that does name its site stands as it did, whatever java.net.URI makes of the host.
        for (final String kept : List.of("https://example.org", "HTTPS://EXAMPLE.org/x?y=1#z",
                "http://localhost:8080/x", "https://user@example.org/x", "https://[::1]/x", "https://1.2.3.4/x",
                "https://my_site.example.org/x", "https://m\u00FCnchen.example/x", "https://example.org./x")) {
            assertEquals(SiteMenu.linkUrl(kept), kept, kept);
        }
        assertEquals(SiteMenu.linkUrl("#top"), "", "a fragment alone is no address either");
    }

    // ------------------------------------------------------------------ menu ids

    @Test
    public void aCustomMenusNameIsOneNoPageCanTake() {
        final String id = SitePage.newMenuId();
        assertTrue(id.matches("menu\\.[0-9a-f]{8}"), id);
        assertTrue(SitePage.isMenuId(id));
        assertFalse(SitePage.isMenuId("menu.xyz"));
        assertFalse(SitePage.isMenuId("menu-1a2b3c4d"), "the shape a page could have is not a menu's");
        assertFalse(SitePage.isMenuId("link-1a2b3c4d"));
        assertFalse(SitePage.isMenuId(null));
        assertFalse(OrgPageBootstrap.isPageName(id), "no page can be named like a menu");
        assertTrue(SitePage.newLinkId().matches("link-[0-9a-f]{8}"));
        assertTrue(SitePage.menu(id, "Resources").isMenu());

        // A menu row that lost its kind (a rolled-back build rewrote the list) is still a menu, never a page.
        final SitePage bare = new SitePage(id, "Resources", null, "HIDDEN");
        assertTrue(bare.isMenu());
        assertFalse(bare.isPage());
        assertFalse(bare.isEntry());
        final List<SitePage> tree = SiteMenu.normalize(List.of(SitePage.builtIn(BuiltIn.HOME), bare,
                page("inside", null).withParent(id)));
        assertEquals(row(tree, "inside").parent(), id, "and still holds its rows");
        assertFalse(row(tree, id).isHidden());
    }

    /**
     * A repaired row keeps no placement that would undo the repair: left as ABOUT, the next reading put the row
     * straight back into About, so reading twice gave two answers.
     */
    @Test
    public void aRepairedRowWithAStalePlacementStaysRepaired() {
        final List<SitePage> stored = List.of(SitePage.builtIn(BuiltIn.HOME),
                page("orphan", "ABOUT").withParent("menu.99999999"),
                page("under-trips", "HELP").withParent("@trips"),
                new SitePage("widget", "Widget", null, "ABOUT", null, null, null, "WIDGET", null, null, null, null));
        final List<SitePage> once = SiteMenu.normalize(stored);
        for (final String name : List.of("orphan", "under-trips", "widget")) {
            assertNull(row(once, name).parent(), name);
            assertTrue(row(once, name).isHidden(), name);
            assertEquals(row(once, name).where(), Placement.HIDDEN, name);
        }
        assertEquals(SiteMenu.normalize(once), once, "a fixed point");
        final List<SitePage> written = SiteMenu.stored(stored);
        assertEquals(SiteMenu.normalize(written), written, "what a write stores reads back as itself");
        assertEquals(SiteMenu.stored(written), written);
    }

    /** A row of a kind this build does not know is kept, hidden and inert: no page, no link, no menu, no parent. */
    @Test
    public void aRowOfAnUnknownKindIsKeptAndDoesNothing() {
        final SitePage widget = new SitePage("widget", "Widget", "https://example.org/", null, null, null, null,
                "WIDGET", "@about", null, null, null);
        final List<SitePage> rows = SiteMenu.normalize(List.of(widget, page("inside", null).withParent("widget"),
                page("to-widget", null).withRedirect("widget")));
        assertEquals(row(rows, "widget"), widget.withParent(null).withHidden(true).withPlacement(Placement.HIDDEN));
        assertFalse(widget.isEntry() || widget.isPage() || widget.isLink() || widget.isMenu() || widget.isKnown());
        assertNull(row(rows, "inside").parent(), "it holds nothing");
        assertFalse(SiteMenu.mayHold(rows, "widget", page("new", null)));
        assertFalse(SiteMenu.mayHold(rows, null, widget), "and goes nowhere");
        assertEquals(SiteMenu.resolveRedirect(rows, row(rows, "to-widget")), Optional.empty(), "no page to land on");
        assertEquals(SiteMenu.mirrored(widget), Placement.HIDDEN);
    }

    /** Admin is never hidden and never restricted, whatever a stored row says. */
    @Test
    public void adminIsNeverStoredHiddenOrRestricted() {
        final List<SitePage> rows = SiteMenu.normalize(List.of(SitePage.builtIn(BuiltIn.ADMIN).withHidden(true)
                .withAccess(SitePage.Access.PRIVILEGE).withPrivilege("peopleAdmin"),
                SitePage.builtIn(BuiltIn.TRIPS).withAccess(SitePage.Access.SIGNED_IN)));
        final SitePage admin = row(rows, "@admin");
        assertFalse(admin.isHidden());
        assertNull(admin.access());
        assertNull(admin.privilege());
        assertEquals(row(rows, "@trips").who(), SitePage.Access.SIGNED_IN, "any other built-in keeps its own");
    }

    /** The tree's questions answer for a list straight from storage: null, null rows and nameless rows included. */
    @Test
    public void theQuestionsTakeAListAsStored() {
        final List<SitePage> raw = Arrays.asList(null, new SitePage(null, "No name", null, "ABOUT"),
                page("a", "ABOUT"), page("b", null).withParent("a"));
        assertEquals(SiteMenu.childrenOf(null, "@about"), List.of());
        assertEquals(SiteMenu.childrenOf(raw, "@about"), List.of());
        assertEquals(names(SiteMenu.childrenOf(raw, "a")), List.of("b"));
        assertNull(SiteMenu.find(null, "a"));
        assertNull(SiteMenu.find(raw, null));
        assertEquals(SiteMenu.find(raw, "a"), page("a", "ABOUT"));
        assertEquals(SiteMenu.indexOf(null, "a"), -1);
        assertEquals(SiteMenu.indexOf(raw, "a"), 2);
        assertEquals(SiteMenu.indexOf(raw, "nope"), -1);
        assertFalse(SiteMenu.isTreeShaped(null) || SiteMenu.isTreeShaped(raw));
        assertTrue(SiteMenu.isTreeShaped(List.of(SitePage.builtIn(BuiltIn.HOME))));
        assertFalse(SiteMenu.mayHold(raw, "a", null));
        assertFalse(SiteMenu.wouldLoop(raw, "a", "b") || SiteMenu.wouldLoop(null, "a", "b"));
    }

    /** A redirect is followed only to an address a menu link could carry; anything else is no redirect at all. */
    @Test
    public void aRedirectToAnAddressNoLinkCouldCarryIsNoRedirect() {
        for (final String bad : List.of("javascript:alert(1)", "//evil.example.org/", "/\\evil.example.org",
                "data:text/html,x", "ftp://example.org/", "Not A Page", "#top", "mailto:a@example.org")) {
            assertEquals(SiteMenu.linkUrl(bad), "", bad);
            assertEquals(SiteMenu.resolveRedirect(List.of(), page("from", null).withRedirect(bad)), Optional.empty(),
                    bad);
        }
        assertEquals(SiteMenu.linkUrl(null), "");
        assertEquals(SiteMenu.linkUrl(" "), "");
        assertEquals(SiteMenu.linkUrl(" https://example.org/x "), "https://example.org/x");
        assertEquals(SiteMenu.linkUrl("/trip/pay.jsf"), "/trip/pay.jsf");
        final List<SitePage> rows = List.of(page("a", null).withRedirect("b"), page("b", null).withRedirect("c"),
                page("c", null));
        assertTrue(SiteMenu.wouldLoop(rows, "c", "a"), "through another page");
        assertTrue(SiteMenu.wouldLoop(rows, "c", "c"), "to itself");
        assertFalse(SiteMenu.wouldLoop(rows, "c", "https://example.org/"));
        assertFalse(SiteMenu.wouldLoop(rows, "a", "c"));
    }

    /** The one move, and where a new row goes. */
    @Test
    public void aRowMovesIntoAMenuBeforeARowOfIt() {
        final List<SitePage> rows = new ArrayList<>(SiteMenu.normalize(List.of(page("a", "ABOUT"), page("b", "ABOUT"),
                page("h", "HELP"))));
        assertEquals(rows.get(SiteMenu.newRowIndex(rows, "@help")).name(), "@donate",
                "above the built-in rows Help ends with");
        assertEquals(SiteMenu.newRowIndex(rows, "@about"), SiteMenu.indexOf(rows, "@donate"),
                "any other new row keeps the list in the order its rows were added");
        assertTrue(SiteMenu.move(rows, SiteMenu.indexOf(rows, "b"), "@about", "a"));
        assertEquals(names(SiteMenu.childrenOf(rows, "@about")), List.of("b", "a"));
        assertTrue(SiteMenu.move(rows, SiteMenu.indexOf(rows, "b"), "@help", null));
        assertEquals(names(SiteMenu.childrenOf(rows, "@help")), List.of("h", "@donate", "@pay", "b"));
        assertTrue(SiteMenu.move(rows, SiteMenu.indexOf(rows, "b"), "@help", "b"), "before itself");
        assertFalse(SiteMenu.move(rows, SiteMenu.indexOf(rows, "b"), "@about", "h"), "h is not in About");
        assertEquals(SiteMenu.find(rows, "b").parent(), "@help", "a refused move moves nothing");
        assertEquals(SiteMenu.at(page("x", null), Placement.HELP).parent(), "@help");
        assertEquals(SiteMenu.at(page("x", null).withParent("@help"), Placement.HIDDEN),
                page("x", null).withHidden(true));
        assertEquals(SiteMenu.misfit(rows, "@trips", page("x", null)), SiteMenu.Misfit.CANNOT_HOLD);
        assertEquals(SiteMenu.misfit(rows, "nope", page("x", null)), SiteMenu.Misfit.NO_SUCH_MENU);
        assertEquals(SiteMenu.misfit(rows, "@about", SitePage.builtIn(BuiltIn.TRIPS)), SiteMenu.Misfit.FIXED);
        assertNull(SiteMenu.misfit(rows, null, page("x", null)));
    }

    // ------------------------------------------------------------------ helpers

    private static SitePage page(final String name, final String placement) {
        return new SitePage(name, "Title of " + name, null, placement);
    }

    private static SitePage link(final String name, final String placement) {
        return new SitePage(name, "Link " + name, "https://example.org/" + name, placement);
    }

    private static List<String> names(final List<SitePage> rows) {
        return rows.stream().map(SitePage::name).toList();
    }

    private static List<SitePage> hidden(final List<SitePage> rows) {
        return rows.stream().filter(SitePage::isHidden).toList();
    }

    private static SitePage row(final List<SitePage> rows, final String name) {
        return rows.stream().filter(row -> row.name().equals(name)).findFirst().orElseThrow();
    }

    private static Optional<Target> toPage(final List<SitePage> rows, final String name) {
        return Optional.of(new Target(row(rows, name), null));
    }

    private static Optional<Target> toUrl(final String url) {
        return Optional.of(new Target(null, url));
    }
}
