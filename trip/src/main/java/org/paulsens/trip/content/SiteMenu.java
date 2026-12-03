package org.paulsens.trip.content;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.model.SitePage.BuiltIn;
import org.paulsens.trip.model.SitePage.Placement;

/**
 * The rules of an organization site's menu tree, over the flat list an organization stores
 * ({@code Organization.sitePages}): each row names its {@link SitePage#parent() parent}, and siblings keep their
 * order in the list. Pure functions of the list, with no request, caller or DAO in them, so the page host, the
 * menu, the admin page and the tests all read one rule.
 *
 * <p>The shape: the top level holds the built-in rows ({@link BuiltIn}), custom menus, and pages and links of its
 * own. About, Help and a custom top-level menu hold pages, links and ONE level of sub-menu; nothing sits deeper
 * than {@link #MAX_DEPTH}. Home, Trips and Admin take no rows of an organization's, and Donate and Make Payment
 * stay in Help.
 *
 * <p>{@link #normalize} is the one read-compat rule: it answers that tree for ANY stored list, including one
 * written before the tree existed (rows placed by {@link Placement} alone, no built-in rows) and one that is
 * malformed. It never throws and keeps every named row (the first of a name): a row it cannot place lands at the
 * top level, hidden, where an admin can see it and put it back. The tree queries below take a normalized list;
 * handed a raw stored one they still answer without throwing, by the parents the rows name.
 *
 * <p>A write edits the normalized list and stores {@link #stored} of it: the tree, built-in rows included, with
 * the placement an older build reads mirrored beside it. So an organization nobody edits keeps the row it has,
 * and the first edit of any kind stores the tree.
 */
public final class SiteMenu {

    /** How deep a row may sit: the top level is 1, a row in a sub-menu 3. */
    public static final int MAX_DEPTH = 3;

    /** How many page-to-page redirects one request follows before giving up. */
    static final int MAX_HOPS = 5;

    /** The view of {@link SitePage#LEGACY_PATH}, and the name of the parameter that names its page. */
    private static final String LEGACY_VIEW = SitePage.LEGACY_PATH.substring(0, SitePage.LEGACY_PATH.indexOf('?'));
    private static final String LEGACY_NAME = SitePage.LEGACY_PATH.substring(LEGACY_VIEW.length() + 1,
            SitePage.LEGACY_PATH.length() - 1);

    /**
     * Every path the page host answers at besides {@link SitePage#PATH}: the view of {@link #LEGACY_VIEW} under
     * each mapping the live descriptor gives the Faces Servlet ({@code *.jsf}, {@code *.xhtml}, {@code *.faces},
     * and {@code /faces/} before any of them). A mapping added there is added here.
     */
    private static final Pattern HOST_VIEW = Pattern.compile("(/faces)?"
            + Pattern.quote(LEGACY_VIEW.substring(0, LEGACY_VIEW.lastIndexOf('.'))) + "\\.(jsf|xhtml|faces)");
    private static final Pattern ABSOLUTE = Pattern.compile("(?i)https?://.*");

    private SiteMenu() {
    }

    /**
     * Where a page's redirects end: another page of the same organization, or a URL. Exactly one is set.
     *
     * @param page the page to show instead; null when the target is a URL
     * @param url  the address to send the reader to; null when the target is a page
     */
    public record Target(SitePage page, String url) {

        public boolean isPage() {
            return page != null;
        }
    }

    /** Why a row may not sit somewhere ({@link #misfit}); the admin page says each in its own words. */
    public enum Misfit {
        /** A built-in row, or one this build does not know, asked to leave where it belongs. */
        FIXED,
        /** The menu asked for is not in the list. */
        NO_SUCH_MENU,
        /** The row asked for is not a menu, or is one that fills itself in (Home, Trips, Admin). */
        CANNOT_HOLD,
        /** A menu asked into itself or a row under it. */
        INTO_ITSELF,
        /** A menu asked below the second level, or one holding a sub-menu asked to become one. */
        MENU_TOO_DEEP,
        /** A page or a link asked below {@link #MAX_DEPTH}. */
        TOO_DEEP
    }

    // ------------------------------------------------------------------ the read-compat rule

    /**
     * The menu tree {@code stored} stands for, as a new list (unmodifiable); {@code stored} is left alone, so an
     * organization nobody edits keeps the row it has.
     *
     * <ul>
     *   <li>A page or a link with no parent is read by its placement: ABOUT and HELP put it in that built-in.
     *       HIDDEN (and anything unknown) leaves it at the top level, and hides it there ONLY when the list holds
     *       no built-in row ({@link #isTreeShaped}), which is what marks a list no build with the tree ever saved.
     *       Once one has, a top-level row is hidden only by its own flag, because {@link #withLegacyPlacement}
     *       writes HIDDEN for a visible top-level row too (the nearest an older build can show). The price of
     *       that rule: a list the tree saved, then rewritten by a rolled-back build (which drops the flag), reads
     *       its out-of-menu pages as visible top-level rows until an admin hides them again.</li>
     *   <li>A built-in row the list lacks is added: the top-level ones in the order the menu always had (Home,
     *       About, Trips, Admin, Help; a missing one goes right after the one before it), Donate and Make Payment
     *       at the end, so after Help's own rows. One the list has keeps its position, title and hiding.</li>
     *   <li>Repairs: a built-in is put back where it belongs, and Admin is never hidden or restricted; a row
     *       whose parent is missing, cannot hold it, or would put it too deep goes to the top level, hidden; a
     *       second row of a name, and a row with no name, are left out; a row this build does not know (a
     *       reserved name or a kind a newer build wrote) stays, at the top level and hidden. Every row moved
     *       out this way also gets the placement HIDDEN, so reading the answer again changes nothing.</li>
     * </ul>
     */
    public static List<SitePage> normalize(final List<SitePage> stored) {
        final List<SitePage> rows = distinct(stored);
        final boolean legacy = !isTreeShaped(rows);
        final List<SitePage> out = new ArrayList<>(rows.size() + BuiltIn.values().length);
        for (final SitePage row : rows) {
            out.add(placed(row, legacy));
        }
        addMissingBuiltIns(out);
        repair(out);
        return List.copyOf(out);
    }

    /** The named rows of {@code stored}, the first of each name, in order; empty for null. */
    private static List<SitePage> distinct(final List<SitePage> stored) {
        final List<SitePage> rows = new ArrayList<>();
        final Set<String> names = new HashSet<>();
        if (stored != null) {
            for (final SitePage row : stored) {
                if (row != null && row.name() != null && !row.name().isBlank() && names.add(row.name())) {
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private static SitePage placed(final SitePage row, final boolean legacy) {
        final BuiltIn fixed = row.builtIn();
        if (fixed != null) {
            final SitePage put = row.withParent(fixed.parentId()).withHidden(fixed.hideable() && row.isHidden());
            return fixed.restrictable() ? put : put.withAccess(null);
        }
        if (!row.isKnown()) {
            // A newer build's row: this one cannot show it, and must not lose it on the next save.
            return shelved(row);
        }
        if (row.parent() != null || row.isMenu()) {
            return row;
        }
        return switch (row.where()) {
            case ABOUT -> row.withParent(BuiltIn.ABOUT.id());
            case HELP -> row.withParent(BuiltIn.HELP.id());
            case HIDDEN -> legacy ? row.withHidden(true) : row;
        };
    }

    /**
     * {@code row} at the top level, hidden. Its placement goes to HIDDEN too: left as ABOUT or HELP, the next
     * reading would put the row straight back in that menu.
     */
    private static SitePage shelved(final SitePage row) {
        return row.withParent(null).withHidden(true).withPlacement(Placement.HIDDEN);
    }

    /** Whether a build with the tree saved {@code list}: it holds a built-in row. */
    public static boolean isTreeShaped(final List<SitePage> list) {
        return list != null && list.stream().anyMatch(row -> row != null && row.builtIn() != null);
    }

    private static void addMissingBuiltIns(final List<SitePage> rows) {
        int after = -1;
        for (final BuiltIn which : BuiltIn.topLevel()) {
            final int at = indexOf(rows, which.id());
            if (at < 0) {
                rows.add(after + 1, SitePage.builtIn(which));
            }
            after = at < 0 ? after + 1 : at;
        }
        for (final BuiltIn which : BuiltIn.values()) {
            if (!which.isTopLevel() && indexOf(rows, which.id()) < 0) {
                rows.add(SitePage.builtIn(which));
            }
        }
    }

    /**
     * Sends every misplaced row to the top level, hidden. Repeated until nothing moves, because moving one row
     * changes how deep the rows under it sit; each pass only ever moves rows to the top, so it ends.
     */
    private static void repair(final List<SitePage> rows) {
        boolean moved = true;
        while (moved) {
            moved = false;
            for (int i = 0; i < rows.size(); i++) {
                final SitePage row = rows.get(i);
                if (row.parent() != null && !fitsUnder(rows, find(rows, row.parent()), row)) {
                    rows.set(i, shelved(row));
                    moved = true;
                }
            }
        }
    }

    // ------------------------------------------------------------------ tree queries

    /** The top-level rows of {@code list}, in menu order. */
    public static List<SitePage> top(final List<SitePage> list) {
        return childrenOf(list, null);
    }

    /** The rows of {@code list} directly inside the row called {@code parentName}, in menu order. */
    public static List<SitePage> childrenOf(final List<SitePage> list, final String parentName) {
        if (list == null) {
            return List.of();
        }
        return list.stream().filter(row -> row != null && Objects.equals(row.parent(), parentName)).toList();
    }

    /**
     * How deep {@code row} sits in {@code list}: 1 at the top level, one more per parent. -1 when a parent is
     * missing or the parents loop, which a normalized list never has.
     */
    public static int depthOf(final List<SitePage> list, final SitePage row) {
        final Set<String> seen = new HashSet<>();
        seen.add(row.name());
        int depth = 1;
        SitePage at = row;
        while (at.parent() != null) {
            at = find(list, at.parent());
            if (at == null || !seen.add(at.name())) {
                return -1;
            }
            depth++;
        }
        return depth;
    }

    /**
     * Whether {@code row} may sit directly inside the row called {@code parentName} (null for the top level) of the
     * normalized {@code list}: the one answer to "can this move there", whoever asks.
     *
     * <ul>
     *   <li>A built-in sits only where it belongs, and a row this build does not know nowhere new.</li>
     *   <li>Any other row may sit at the top level.</li>
     *   <li>A row goes inside About, Help or a custom menu only, never inside itself or a row under it.</li>
     *   <li>A menu goes inside a top-level one only, and only while it holds no menu itself: one sub-menu level.</li>
     *   <li>A page or a link goes no deeper than {@link #MAX_DEPTH}.</li>
     * </ul>
     */
    public static boolean mayHold(final List<SitePage> list, final String parentName, final SitePage row) {
        return row != null && misfit(list, parentName, row) == null;
    }

    /** Why {@link #mayHold} refuses {@code row} (never null itself) there, or null when it may sit there. */
    public static Misfit misfit(final List<SitePage> list, final String parentName, final SitePage row) {
        final BuiltIn fixed = row.builtIn();
        if (fixed != null) {
            return Objects.equals(fixed.parentId(), parentName) ? null : Misfit.FIXED;
        }
        if (!row.isKnown()) {
            return Misfit.FIXED;
        }
        if (parentName == null) {
            return null;
        }
        final SitePage parent = find(list, parentName);
        if (parent == null) {
            return Misfit.NO_SUCH_MENU;
        }
        if (!holdsRows(parent)) {
            return Misfit.CANNOT_HOLD;
        }
        if (isWithin(list, parent, row)) {
            return Misfit.INTO_ITSELF;
        }
        final boolean holdsMenu = row.isMenu() && childrenOf(list, row.name()).stream().anyMatch(SitePage::isMenu);
        if (holdsMenu || !fitsUnder(list, parent, row)) {
            return row.isMenu() ? Misfit.MENU_TOO_DEEP : Misfit.TOO_DEEP;
        }
        return null;
    }

    /** Whether {@code parent} (null for a missing one) can hold rows at all, and {@code row} at its depth. */
    private static boolean fitsUnder(final List<SitePage> list, final SitePage parent, final SitePage row) {
        if (parent == null || !holdsRows(parent)) {
            return false;
        }
        final int depth = depthOf(list, parent);
        return row.isMenu() ? depth == 1 : depth >= 1 && depth < MAX_DEPTH;
    }

    /** Whether {@code row} is a menu an organization may put rows in: About, Help or a custom menu. */
    public static boolean holdsRows(final SitePage row) {
        final BuiltIn fixed = row.builtIn();
        return fixed == null ? row.isMenu() : fixed.holdsChildren();
    }

    /** Whether {@code row} is {@code under} or one of the rows above it. */
    private static boolean isWithin(final List<SitePage> list, final SitePage under, final SitePage row) {
        final Set<String> seen = new HashSet<>();
        SitePage at = under;
        while (at != null && seen.add(at.name())) {
            if (at.name().equals(row.name())) {
                return true;
            }
            at = at.parent() == null ? null : find(list, at.parent());
        }
        return false;
    }

    // ------------------------------------------------------------------ the write side

    /**
     * What a write stores for the edited tree {@code edited}: the normalized tree with every row's legacy
     * placement mirrored. The placement is mirrored BEFORE the list is normalized as well as after, because a row
     * just moved out of About still carries ABOUT, which {@link #normalize} would read as "put it back".
     */
    public static List<SitePage> stored(final List<SitePage> edited) {
        return withLegacyPlacement(normalize(withLegacyPlacement(edited)));
    }

    /**
     * {@code list} with every row's legacy placement set from where the tree has it: ABOUT or HELP for a visible
     * page or link directly inside that built-in, HIDDEN for every other row. What a write stores beside the
     * tree, so a rolled-back build, which reads placements only, still shows the About and Help menus it would
     * have. A menu or a built-in row is HIDDEN wherever it sits: that build would list it as a page, and has none
     * to serve.
     */
    public static List<SitePage> withLegacyPlacement(final List<SitePage> list) {
        return list.stream().map(row -> row.withPlacement(mirrored(row))).toList();
    }

    /** The legacy placement that says where the tree has {@code row}: what {@link #withLegacyPlacement} writes. */
    public static Placement mirrored(final SitePage row) {
        final boolean shown = !row.isHidden() && row.isEntry();
        if (shown && BuiltIn.ABOUT.id().equals(row.parent())) {
            return Placement.ABOUT;
        }
        return shown && BuiltIn.HELP.id().equals(row.parent()) ? Placement.HELP : Placement.HIDDEN;
    }

    /**
     * {@code row} put where a legacy placement says: in About or Help and shown, or at the top level and hidden.
     * How a starter page, which is defined with a placement, joins a list that is already a tree.
     */
    public static SitePage at(final SitePage row, final Placement where) {
        return switch (where) {
            case ABOUT -> row.withParent(BuiltIn.ABOUT.id()).withHidden(false);
            case HELP -> row.withParent(BuiltIn.HELP.id()).withHidden(false);
            case HIDDEN -> row.withParent(null).withHidden(true);
        };
    }

    /**
     * Where in {@code rows} a NEW row of the menu called {@code parentName} goes: the end of that menu, except
     * that it stays above the built-in rows a menu ends with. So a page added to Help lands above Donate and Make
     * Payment, where an organization's Help entries have always been, until an admin moves those two; and those
     * two stay at the end of the list, so the list keeps the order its rows were added in.
     */
    public static int newRowIndex(final List<SitePage> rows, final String parentName) {
        final List<SitePage> siblings = childrenOf(rows, parentName);
        int first = siblings.size();
        while (parentName != null && first > 0 && siblings.get(first - 1).builtIn() != null) {
            first--;
        }
        if (first < siblings.size()) {
            return indexOf(rows, siblings.get(first).name());
        }
        int end = rows.size();
        while (end > 0 && rows.get(end - 1).builtIn() != null && !rows.get(end - 1).builtIn().isTopLevel()) {
            end--;
        }
        return end;
    }

    /**
     * Moves the row at {@code index} of the mutable {@code rows} into the menu called {@code parentName} (null
     * for the top level), right before its row {@code beforeName}, or to the end of that menu for null. The caller
     * has asked {@link #mayHold}; false, with nothing moved, when {@code beforeName} is not a row of that menu.
     * Only the parent changes: a hidden row stays hidden wherever it lands.
     */
    public static boolean move(final List<SitePage> rows, final int index, final String parentName,
            final String beforeName) {
        final SitePage row = rows.get(index);
        if (row.name().equals(beforeName)) {
            return true;
        }
        final SitePage before = beforeName == null ? null : find(rows, beforeName);
        if (beforeName != null && (before == null || !Objects.equals(before.parent(), parentName))) {
            return false;
        }
        rows.remove(index);
        final SitePage moved = row.withParent(parentName);
        if (before == null) {
            rows.add(moved);
        } else {
            rows.add(indexOf(rows, beforeName), moved);
        }
        return true;
    }

    // ------------------------------------------------------------------ redirects

    /**
     * {@code raw} as an address a menu link may lead to, and a page may redirect to, or "" for one it may not:
     * an absolute http(s) URL or a path on this site, the link rule ({@link ContentRenderer#requireLinkUrl})
     * without its page fragments. Never another scheme, a protocol-relative {@code //host} or a bare word, and
     * never an address holding a blank, a control character or a backslash: one that reaches a Location header
     * or a browser's address parser must mean to both exactly what it reads as here. For the same reason an
     * http(s) address names its site: {@code https:/p/a}, {@code https:a} and {@code https:///p/a} parse as
     * http(s), but a browser resolves them against the page it is on, so each is a page of THIS site that no
     * check here would read as one.
     */
    public static String linkUrl(final String raw) {
        final String url = ContentRenderer.requireLinkUrl(raw);
        final boolean refused = url.startsWith("#") || url.chars().anyMatch(SiteMenu::isUnsafe)
                || !url.isEmpty() && !url.startsWith("/") && !namesItsSite(url);
        return refused ? "" : url;
    }

    /**
     * Whether the http(s) {@code url} is written {@code scheme://site...}. The site is asked for as the URI's
     * authority, not its host: {@link URI} reads no host from a name with an underscore or a letter outside
     * ASCII, and links to such sites are stored today.
     */
    private static boolean namesItsSite(final String url) {
        return ABSOLUTE.matcher(url).matches() && URI.create(url).getRawAuthority() != null;
    }

    private static boolean isUnsafe(final int ch) {
        return ch <= ' ' || ch == 0x7F || ch == '\\';
    }

    /** {@link #pageNameOf(String, Predicate)} for a site whose own hosts nobody named: no absolute URL is its own. */
    public static String pageNameOf(final String target) {
        return pageNameOf(target, host -> false);
    }

    /**
     * The page of this site that {@code target} (a redirect as typed or stored) names, or null when it names
     * none: a page name itself, or the address of one, however it is spelled. That is {@code /p/name}, or the
     * page host's view under any mapping the Faces Servlet has ({@code /page.jsf?name=name}, {@code /page.xhtml},
     * {@code /page.faces}, {@code /faces/page.xhtml}), with whatever else the address carries (other parameters,
     * a fragment, path parameters, percent-encoding, {@code .} and {@code ..} segments), and the same behind
     * the site's own origin: an absolute http(s) URL whose host {@code ownHost} says is this site's (lowercase,
     * no port). A redirect to such an address IS a redirect to that page, so it is stored and followed as one:
     * read as an opaque URL it would pass the loop check and send a reader round in circles.
     */
    public static String pageNameOf(final String target, final Predicate<String> ownHost) {
        if (target == null || OrgPageBootstrap.isPageName(target)) {
            return target;
        }
        final String address = localAddress(target.trim().split("#", 2)[0], ownHost);
        if (address == null) {
            return null;
        }
        final int query = address.indexOf('?');
        final String path = normalized(decoded((query < 0 ? address : address.substring(0, query))
                .replaceAll(";[^/]*", "")));
        final String name = path.startsWith(SitePage.PATH) ? path.substring(SitePage.PATH.length())
                : HOST_VIEW.matcher(path).matches() && query >= 0 ? parameter(address.substring(query + 1)) : "";
        return OrgPageBootstrap.isPageName(name.trim()) ? name.trim() : null;
    }

    /**
     * {@code address} as a path on this site, with its query: itself when it is not absolute, what follows the
     * origin when its host is one of the site's own, and null for any other site's address or one that does not
     * parse.
     */
    private static String localAddress(final String address, final Predicate<String> ownHost) {
        if (!ABSOLUTE.matcher(address).matches()) {
            return address;
        }
        try {
            final URI uri = URI.create(address);
            final boolean own = uri.getHost() != null && ownHost.test(uri.getHost().toLowerCase(Locale.ROOT));
            final String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            return own ? path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()) : null;
        } catch (final IllegalArgumentException ex) {
            return null;
        }
    }

    /** {@code path} as a server reads it: no empty or {@code .} segment, and each {@code ..} taking one back. */
    private static String normalized(final String path) {
        final Deque<String> kept = new ArrayDeque<>();
        for (final String segment : path.split("/")) {
            if ("..".equals(segment)) {
                kept.pollLast();
            } else if (!segment.isEmpty() && !".".equals(segment)) {
                kept.addLast(segment);
            }
        }
        return "/" + String.join("/", kept);
    }

    /** The first value of the page-name parameter in {@code query}, decoded; "" when it has none. */
    private static String parameter(final String query) {
        // Split at the "=" first and decode each side after, the order a server reads a pair in: the NAME may be
        // percent-encoded too ("%6Eame=a"), and read raw it would hide the page behind an address.
        return Arrays.stream(query.split("&")).map(pair -> pair.split("=", 2))
                .filter(pair -> pair.length == 2 && LEGACY_NAME.equals(decoded(pair[0])))
                .map(pair -> decoded(pair[1])).findFirst().orElse("");
    }

    /** {@code text} percent-decoded as a server reads it; "" for one that does not decode. */
    private static String decoded(final String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (final IllegalArgumentException ex) {
            return "";
        }
    }

    /**
     * {@link #resolveRedirect(List, SitePage, Predicate, Predicate)} for no reader in particular, on a site whose
     * own hosts nobody named: every hop is followed, and no absolute URL is a page of the site.
     */
    public static Optional<Target> resolveRedirect(final List<SitePage> list, final SitePage page) {
        return resolveRedirect(list, page, hop -> true);
    }

    /** {@link #resolveRedirect(List, SitePage, Predicate, Predicate)} on a site whose own hosts nobody named. */
    public static Optional<Target> resolveRedirect(final List<SitePage> list, final SitePage page,
            final Predicate<SitePage> maySee) {
        return resolveRedirect(list, page, maySee, host -> false);
    }

    /**
     * Where {@code page}'s {@link SitePage#redirect() redirect} ends for a reader who {@code maySee} some pages:
     * page-to-page hops are followed, at most {@link #MAX_HOPS}, to the first page that redirects nowhere, to a URL,
     * or to a page that reader may not see. The walk STOPS at such a page and answers it, so the reader is sent to
     * that page's own address and gets its refusal or its sign-in there: a restricted page in the middle of a chain
     * never hands its own target to someone who could not have opened it. A hop written as a page's address is that
     * page's hop ({@link #pageNameOf(String, Predicate)}, which {@code ownHost} serves). Empty when the page does not
     * redirect, and when its redirects lead nowhere usable (a page that is gone, a row that is not a page, a loop,
     * too many hops, an address {@link #linkUrl} refuses): such a page shows its own content, so a broken redirect
     * never becomes a dead end, and a stored value nobody checked is never sent to a browser.
     */
    public static Optional<Target> resolveRedirect(final List<SitePage> list, final SitePage page,
            final Predicate<SitePage> maySee, final Predicate<String> ownHost) {
        if (page == null || page.redirect() == null) {
            return Optional.empty();
        }
        final Set<String> visited = new HashSet<>();
        visited.add(page.name());
        SitePage at = page;
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            final String next = pageNameOf(at.redirect(), ownHost);
            if (next == null) {
                final String url = linkUrl(at.redirect());
                return url.isEmpty() ? Optional.empty() : Optional.of(new Target(null, url));
            }
            at = find(list, next);
            if (at == null || !at.isPage() || !visited.add(at.name())) {
                return Optional.empty();
            }
            if (at.redirect() == null || !maySee.test(at)) {
                return Optional.of(new Target(at, null));
            }
        }
        return Optional.empty();
    }

    /**
     * Whether sending the page called {@code name} to {@code target} (a page name or an address) would loop:
     * the target is that page, or its own page-to-page redirects come back to it.
     */
    public static boolean wouldLoop(final List<SitePage> list, final String name, final String target) {
        return wouldLoop(list, name, target, host -> false);
    }

    /** {@link #wouldLoop(List, String, String)} where {@code ownHost} names the site's own hosts. */
    public static boolean wouldLoop(final List<SitePage> list, final String name, final String target,
            final Predicate<String> ownHost) {
        final Set<String> visited = new HashSet<>();
        String at = pageNameOf(target, ownHost);
        while (at != null && visited.add(at)) {
            if (at.equals(name)) {
                return true;
            }
            final SitePage row = find(list, at);
            at = row == null ? null : pageNameOf(row.redirect(), ownHost);
        }
        return false;
    }

    // ------------------------------------------------------------------ lookups

    /** The row of {@code list} called {@code name}, or null. */
    public static SitePage find(final List<SitePage> list, final String name) {
        final int at = indexOf(list, name);
        return at < 0 ? null : list.get(at);
    }

    /** Where in {@code list} the row called {@code name} is, or -1. */
    public static int indexOf(final List<SitePage> list, final String name) {
        for (int i = 0; name != null && list != null && i < list.size(); i++) {
            if (list.get(i) != null && name.equals(list.get(i).name())) {
                return i;
            }
        }
        return -1;
    }
}
