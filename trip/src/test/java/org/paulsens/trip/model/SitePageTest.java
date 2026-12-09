package org.paulsens.trip.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.SitePage.Access;
import org.paulsens.trip.model.SitePage.BuiltIn;
import org.paulsens.trip.model.SitePage.Placement;
import org.paulsens.trip.model.SitePage.Sidebar;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The menu tree's fields on {@link SitePage}: what kind a row is, that a row which uses none of them is stored and
 * read exactly as before they existed, and that no copy helper drops one.
 */
public class SitePageTest {

    /** A row carrying every field the tree added, so a copy that drops one shows. */
    private static final SitePage FULL = new SitePage("mission", "Our Mission", null, "ABOUT", Map.of("es", "Mision"),
            "PRIVILEGE", "HIDE", null, "@about", Boolean.TRUE, "contentAdmin", "about");

    @Test
    public void aRowIsExactlyOneKind() {
        final SitePage page = new SitePage("mission", "Our Mission", null, "ABOUT");
        final SitePage link = new SitePage("link-1a2b3c4d", "Partner", "https://example.org/", "HELP");
        final SitePage menu = SitePage.menu("menu.1a2b3c4d", "Resources");
        final SitePage help = SitePage.builtIn(BuiltIn.HELP);
        final SitePage newer = new SitePage("x", "X", null, null, null, null, null, "WIDGET", null, null, null, null);
        final SitePage reserved = new SitePage("@later", null, null, null);

        assertEquals(kinds(page), List.of(true, false, false, false));
        assertEquals(kinds(link), List.of(false, true, false, false));
        assertEquals(kinds(menu), List.of(false, false, true, false));
        assertEquals(kinds(help), List.of(false, false, false, true));
        assertEquals(kinds(newer), List.of(false, false, false, false), "an unknown kind has no content to serve");
        assertEquals(kinds(reserved), List.of(false, false, false, false), "a reserved name is never a page");
        assertTrue(reserved.isReserved());
        assertFalse(page.isReserved());
        assertEquals(kinds(new SitePage("menu-1a2b3c4d", "Mine", null, "HIDDEN")), List.of(true, false, false, false),
                "a page may be named much like a menu, with a hyphen");
        final SitePage bare = new SitePage("menu.1a2b3c4d", "Resources", null, "HIDDEN");
        assertEquals(kinds(bare), List.of(false, false, true, false),
                "a menu is one by its name too: a row that lost its kind is never served or deleted as a page");
        assertEquals(kinds(new SitePage("menu.1a2b3c4d", "R", "https://example.org/", null)),
                List.of(false, false, true, false), "nor as a link");
        assertEquals(kinds(new SitePage("menu.1a2b3c4d", "R", null, null, null, null, null, "WIDGET", null, null,
                null, null)), List.of(false, false, false, false), "a kind this build does not know wins");
        assertTrue(page.isEntry() && link.isEntry() && page.isKnown() && menu.isKnown() && help.isKnown());
        assertFalse(menu.isEntry() || help.isEntry() || bare.isEntry() || newer.isEntry());
        assertFalse(newer.isKnown() || reserved.isKnown(), "a newer build's row is kept, inert");
        assertEquals(kinds(new SitePage("@home", "Home", "https://example.org/", null, null, null, null, "MENU", null,
                null, null, null)), List.of(false, false, false, true), "a built-in is one whatever else it carries");
        assertNull(menu.parent());
        assertEquals(SitePage.builtIn(BuiltIn.PAY).parent(), "@help");
        assertNull(help.title(), "an untouched built-in shows its own label");
    }

    @Test
    public void theBuiltInsAreFixed() {
        assertEquals(Arrays.stream(BuiltIn.values()).map(BuiltIn::id).toList(),
                List.of("@home", "@about", "@trips", "@store", "@admin", "@help", "@donate", "@pay"));
        assertEquals(Arrays.stream(BuiltIn.values()).map(BuiltIn::labelKey).toList(), List.of("common.home",
                "common.about", "common.trips", "common.store", "common.admin", "common.help", "common.donate",
                "common.makePayment"));
        assertEquals(BuiltIn.topLevel(),
                List.of(BuiltIn.HOME, BuiltIn.ABOUT, BuiltIn.TRIPS, BuiltIn.STORE, BuiltIn.ADMIN, BuiltIn.HELP));
        assertEquals(Arrays.stream(BuiltIn.values()).filter(BuiltIn::holdsChildren).toList(),
                List.of(BuiltIn.ABOUT, BuiltIn.HELP));
        assertEquals(Arrays.stream(BuiltIn.values()).filter(which -> !which.hideable()).toList(),
                List.of(BuiltIn.ADMIN));
        assertEquals(BuiltIn.DONATE.parentId(), "@help");
        assertEquals(BuiltIn.PAY.parentId(), "@help");
        assertFalse(BuiltIn.PAY.isTopLevel());
        assertEquals(BuiltIn.from("@trips"), BuiltIn.TRIPS);
        assertNull(BuiltIn.from("trips"));
        assertNull(BuiltIn.from(null));
        for (final BuiltIn which : BuiltIn.values()) {
            assertTrue(which.id().startsWith(SitePage.RESERVED_PREFIX), "no page name can be " + which.id());
        }
    }

    @Test
    public void onlyWhatIsSetIsStored() throws Exception {
        final ObjectMapper mapper = DAO.getInstance().getMapper();
        final String legacy = "{\"name\":\"about\",\"title\":\"About\",\"placement\":\"ABOUT\"}";
        final SitePage old = mapper.readValue(legacy, SitePage.class);
        assertEquals(old, new SitePage("about", "About", null, "ABOUT"));
        assertEquals(mapper.readTree(mapper.writeValueAsString(old)), mapper.readTree(legacy),
                "a row from before the tree is written back as it was");
        assertFalse(old.isHidden());

        final SitePage blank = new SitePage("a", "A", null, "ABOUT", null, null, null, " ", " ", Boolean.FALSE, " ",
                "");
        assertEquals(blank, new SitePage("a", "A", null, "ABOUT"));
        assertEquals(blank.withParent(" ").withPrivilege("").withRedirect(" ").withHidden(false), blank);
        assertEquals(mapper.readTree(mapper.writeValueAsString(blank)).size(), 3, "blanks and false store nothing");

        final String json = mapper.writeValueAsString(FULL);
        assertTrue(json.contains("\"hidden\":true"), json);
        assertFalse(json.contains("\"page\"") || json.contains("\"menu\"") || json.contains("\"link\"")
                || json.contains("\"reserved\"") || json.contains("builtIn"), "no derived answer is stored: " + json);
        assertEquals(mapper.readValue(json, SitePage.class), FULL);
        assertTrue(mapper.readValue(json, SitePage.class).isHidden());
        assertEquals(new ObjectMapper().readValue(new ObjectMapper().writeValueAsString(FULL), SitePage.class), FULL,
                "with a plain mapper too");
    }

    @Test
    public void noCopyDropsAField() {
        assertCopies(row -> row.withTitle("New"), "title");
        assertCopies(row -> row.withTitles(Map.of("hr", "Misija")), "titles");
        assertCopies(row -> row.withAccess(Access.PRIVILEGE), new String[0]);
        assertCopies(row -> row.withAccess(Access.SIGNED_IN), "access", "privilege");
        assertNull(FULL.withAccess(Access.SIGNED_IN).withAccess(Access.PRIVILEGE).privilege(),
                "a privilege left behind would come back with the next restriction: it goes with the access");
        assertCopies(row -> row.withSidebar(Sidebar.SHOW), "sidebar");
        assertCopies(row -> row.withPlacement(Placement.HELP), "placement");
        assertCopies(row -> row.withPlacement(null), "placement");
        assertCopies(row -> row.withParent("@help"), "parent");
        assertCopies(row -> row.withHidden(false), "hidden");
        assertCopies(row -> row.withPrivilege("mediaAdmin"), "privilege");
        assertCopies(row -> row.withRedirect("https://example.org/"), "redirect");
        assertCopies(row -> row.withDetails("New", "ignored", Placement.HELP), "title", "placement");
        assertEquals(FULL.withDetails("New", "https://example.org/", Placement.HELP).url(), null, "a page gets no URL");
        assertEquals(new SitePage("l", "L", "/a", "HELP").withParent("@help").withDetails("L", "/b", Placement.HELP),
                new SitePage("l", "L", "/b", "HELP").withParent("@help"));
        assertEquals(FULL.withAccess(null).who(), Access.EVERYONE);
        assertEquals(FULL.who(), Access.PRIVILEGE);
        assertEquals(Access.from("PRIVILEGE"), Access.PRIVILEGE);
    }

    private static List<Boolean> kinds(final SitePage row) {
        return List.of(row.isPage(), row.isLink(), row.isMenu(), row.builtIn() != null);
    }

    /** {@code copy} changes only the {@code changed} components of {@link #FULL}. */
    private static void assertCopies(final UnaryOperator<SitePage> copy, final String... changed) {
        final ObjectMapper json = new ObjectMapper();
        final Map<?, ?> before = json.convertValue(FULL, Map.class);
        final Map<?, ?> after = json.convertValue(copy.apply(FULL), Map.class);
        for (final String field : List.of("name", "title", "url", "placement", "titles", "access", "sidebar", "kind",
                "parent", "hidden", "privilege", "redirect")) {
            final boolean same = Objects.equals(before.get(field), after.get(field));
            assertEquals(same, !List.of(changed).contains(field), field + ": " + before + " -> " + after);
        }
    }
}
