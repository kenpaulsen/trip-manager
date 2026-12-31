package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.paulsens.trip.util.Util;

/**
 * One row of an organization site's menu tree ({@link Organization#getSitePages()}): a PAGE -- an editable
 * content page served at {@code /p/{name}} whose sections live under {@code page:org:{orgId}:{name}}
 * -- a LINK to any URL (a hosted donate button, a partner's site), a custom MENU that holds other rows, or one of
 * the menu's BUILT-IN rows ({@link BuiltIn}: Home, About, Trips, Admin, Help, and Help's Donate and Make Payment).
 * Every row stored before menus existed is a page or a link, told apart by its {@link #url} alone; ask
 * {@link #isPage()} rather than testing the URL, because a menu and a built-in row have no URL either.
 *
 * <p>A custom menu is known by its {@link #kind} AND by the shape of its name ({@link #isMenuId}), which no page
 * name can have: a menu row that lost its kind (an older build rewrote the list) is still a menu, never a page
 * whose content could be served or deleted.
 *
 * <p>The tree is the flat stored list plus each row's {@link #parent}: siblings keep their list order. The rules
 * of that tree, and the reading of rows stored before it existed (by their {@link #placement}), are
 * {@code content.SiteMenu}'s; this record only carries the fields. Every field the tree added is absent on a row
 * that does not use it, so an older row is stored exactly as it was.
 *
 * <p>The {@link #name} is the page's address and the key of its content: it is fixed once created, because
 * renaming it would orphan every section stored under the old key. The {@link #placement} is stored as a
 * {@link Placement} NAME so a value from a newer build reads back as {@link Placement#HIDDEN} rather than failing
 * the whole organization row.
 *
 * <p>The {@link #titles} are the entry's title in the site's OTHER languages ({@code docs/i18n.md}, "Language
 * versions of a page"), keyed by language tag; {@link #title} stays the one in the site's default language and
 * the one every reader falls back to. An older row has none and reads exactly as it did.
 *
 * <p>The {@link #access} says who may SEE a page ({@link Access}): an older row has none, which is
 * {@link Access#EVERYONE}, so every page stored before the gate existed reads exactly as it did. Like the placement
 * it is stored as a NAME, but an unknown one fails CLOSED ({@link Access#SITE_ADMINS}): a gate a newer build wrote
 * must never read back as open.
 *
 * @param name      the page's address and content key, {@code [a-z][a-z0-9-]{0,39}}; unique within the org
 * @param title     the menu label and the page's browser title, in the site's default language
 * @param url       the target of a LINK; null for a PAGE
 * @param placement where the menu showed it before the tree, a {@link Placement} name: still what an older row
 *                  is read by, and mirrored on write so a rolled-back build shows a sane menu
 * @param titles    language tag to the title in that language; never null, empty when there are none
 * @param access    who may see the page, an {@link Access} name; null (every older row) for everyone
 * @param sidebar   whether the page shows the sidebar, a {@link Sidebar} name; null (every older row) follows the
 *                  organization's default
 * @param kind      {@link #KIND_MENU} for a custom menu; null for every other row
 * @param parent    the {@link #name} of the menu row holding this one; null at the top level
 * @param hidden    {@link Boolean#TRUE} for a row left out of the menu (still served by its address); null otherwise
 * @param privilege the org-scoped privilege base a reader must hold, read with {@link Access#PRIVILEGE}
 * @param redirect  where a page sends its readers instead of showing its content: another page's name in the same
 *                  organization, or a URL; null for none
 */
public record SitePage(String name, String title, String url, String placement,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> titles,
        @JsonInclude(JsonInclude.Include.NON_NULL) String access,
        @JsonInclude(JsonInclude.Include.NON_NULL) String sidebar,
        @JsonInclude(JsonInclude.Include.NON_NULL) String kind,
        @JsonInclude(JsonInclude.Include.NON_NULL) String parent,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("hidden") Boolean hidden,
        @JsonInclude(JsonInclude.Include.NON_NULL) String privilege,
        @JsonInclude(JsonInclude.Include.NON_NULL) String redirect) implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /**
     * The address of a PAGE, before its {@link #name}: ONE copy, so a menu link and a link in copy agree. The
     * short form {@code /p/{name}}, a route onto the same view ({@code jsf.TripViewHandler}); it has no query
     * string, so anything appended to it goes through {@link #withQuery}.
     */
    public static final String PATH = "/p/";

    /** The address of the page called {@code name} on its own site: the ONE place that joins the two. */
    public static String pathOf(final String name) {
        return PATH + name;
    }

    /**
     * The address every page had before {@link #PATH}, which keeps rendering: stored content, old mail and other
     * sites still link it. Nothing the site generates uses it; the analytics snippet reads it
     * ({@code orgPages.legacyPagePath}) to report both spellings of a page as one.
     */
    public static final String LEGACY_PATH = "/page.jsf?name=";

    /** {@code address} with the query pair {@code pair} ({@code edit=true}) added, whichever form it has. */
    public static String withQuery(final String address, final String pair) {
        return address + (address.indexOf('?') < 0 ? "?" : "&") + pair;
    }

    /** The {@link #kind} of a custom menu. */
    public static final String KIND_MENU = "MENU";

    /** What a link's generated name starts with: a well-formed page name, told from a page by its URL. */
    public static final String LINK_PREFIX = "link-";

    /**
     * What a custom menu's generated name starts with. The dot is the point: no page name holds one
     * ({@code OrgPageBootstrap.isPageName}), so a menu can never be mistaken for a page, whatever else its row
     * lost.
     */
    public static final String MENU_PREFIX = "menu.";

    private static final Pattern MENU_ID = Pattern.compile(Pattern.quote(MENU_PREFIX) + "[0-9a-f]{8}");

    /** A fresh generated name: {@code prefix} and eight hex digits. */
    private static String generated(final String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }

    /** A fresh name for a link: {@code link-} and eight hex digits. */
    public static String newLinkId() {
        return generated(LINK_PREFIX);
    }

    /** A fresh name for a custom menu: {@code menu.} and eight hex digits. */
    public static String newMenuId() {
        return generated(MENU_PREFIX);
    }

    /** Whether {@code name} has the shape of {@link #newMenuId()}. */
    public static boolean isMenuId(final String name) {
        return name != null && MENU_ID.matcher(name).matches();
    }

    /**
     * What the name of every built-in row starts with. No page name can ({@code OrgPageBootstrap.isPageName}), so
     * a built-in row can never collide with a page's address, and a name a newer build reserved is recognizable.
     */
    public static final String RESERVED_PREFIX = "@";

    /**
     * The menu's built-in rows. They are rows like any other so an organization can rename, reorder and hide them,
     * but what they show is the application's, they are never removed, and each stays where it belongs: the first
     * six at the top level, Donate and Make Payment inside Help.
     */
    public enum BuiltIn {
        HOME("@home", "common.home", true, false),
        /** The About menu: holds the organization's own rows. */
        ABOUT("@about", "common.about", true, true),
        TRIPS("@trips", "common.trips", true, false),
        /**
         * The organization's store ({@code docs/store.md}): listed only while the store is open
         * ({@code StoreAccess.isOpen}), so most sites never show it. After Trips: a list stored before this row
         * existed gets it there when it is read ({@code SiteMenu.normalize}), with no migration. A build from
         * before the row reads it as a reserved name it does not know and keeps it, hidden.
         */
        STORE("@store", "common.store", true, false),
        /** Never hidden: hiding it would lock the admins out of the page that shows it again. */
        ADMIN("@admin", "common.admin", false, false),
        /** The Help menu: holds the organization's own rows, and {@link #DONATE} and {@link #PAY}. */
        HELP("@help", "common.help", true, true),
        DONATE("@donate", "common.donate", true, false),
        PAY("@pay", "common.makePayment", true, false);

        private final String id;
        private final String labelKey;
        private final boolean hideable;
        private final boolean holdsChildren;

        BuiltIn(final String id, final String labelKey, final boolean hideable, final boolean holdsChildren) {
            this.id = id;
            this.labelKey = labelKey;
            this.hideable = hideable;
            this.holdsChildren = holdsChildren;
        }

        /** The row's {@link SitePage#name()}. */
        public String id() {
            return id;
        }

        /** The message key of the label the row shows while the organization has given it no title. */
        public String labelKey() {
            return labelKey;
        }

        public boolean hideable() {
            return hideable;
        }

        /**
         * Whether the row takes a "who can see it": every one but Admin, for the reason it is never hidden. What
         * Admin shows is already each reader's own.
         */
        public boolean restrictable() {
            return hideable;
        }

        /** Whether an organization may put its own rows inside: About and Help only. */
        public boolean holdsChildren() {
            return holdsChildren;
        }

        /** The {@link #id} of the built-in this one always sits in; null for a top-level one. */
        public String parentId() {
            return this == DONATE || this == PAY ? HELP.id : null;
        }

        public boolean isTopLevel() {
            return parentId() == null;
        }

        /** The top-level built-ins, in the order the menu has always shown them. */
        public static List<BuiltIn> topLevel() {
            return Arrays.stream(values()).filter(BuiltIn::isTopLevel).toList();
        }

        /** The built-in whose {@link #id} is {@code name}, or null. */
        public static BuiltIn from(final String name) {
            for (final BuiltIn value : values()) {
                if (value.id.equals(name)) {
                    return value;
                }
            }
            return null;
        }
    }

    /** Where an Editable Page appears in the menu. */
    public enum Placement {
        /** The "About" submenu, rendered only when it has entries. */
        ABOUT,
        /** The Help submenu, above the built-in Donate and Make Payment items. */
        HELP,
        /** Not in the menu: reachable only by a link (a novena's day pages, say). */
        HIDDEN;

        /** The stored name back as a placement; null, blank or unknown read as {@link #HIDDEN}. */
        public static Placement from(final String stored) {
            if (stored != null) {
                for (final Placement value : values()) {
                    if (value.name().equals(stored.trim())) {
                        return value;
                    }
                }
            }
            return HIDDEN;
        }
    }

    /**
     * Who may see an Editable Page. The menu lists an entry only for a reader who may open it, and the page host
     * sends anyone else to sign in or away ({@code SitePageCommands.canView}).
     */
    public enum Access {
        /** Every visitor, signed in or not: what every page was before the gate existed. */
        EVERYONE,
        /** Anyone signed in. */
        SIGNED_IN,
        /** The organization's admins (and site admins, who manage every organization). */
        ORG_ADMINS,
        /** Site admins only; only a site admin may set it, change such an entry, or delete it. */
        SITE_ADMINS,
        /**
         * The Org Editor who manages the page and whoever holds the row's {@link SitePage#privilege()} for the
         * organization; being the organization's admin opens nothing here.
         * Declared last: a build older than it reads the name as {@link #SITE_ADMINS}, which is closed.
         */
        PRIVILEGE;

        /** The stored name back as an access: null or blank is {@link #EVERYONE}, an unknown name fails closed. */
        public static Access from(final String stored) {
            if (stored == null || stored.isBlank()) {
                return EVERYONE;
            }
            for (final Access value : values()) {
                if (value.name().equals(stored.trim())) {
                    return value;
                }
            }
            return SITE_ADMINS;
        }
    }

    /**
     * Whether a page shows the sidebar beside its content: the organization's default ({@code site.pages.sidebar},
     * on or off), or this page's own choice. An organization that forces the sidebar off overrides SHOW; there is no
     * forcing it on. Stored as a name; anything unknown reads as the default.
     */
    public enum Sidebar {
        /** Whatever the organization's default says. */
        DEFAULT,
        /** Shown, unless the organization forces it off. */
        SHOW,
        /** Hidden. */
        HIDE;

        /** The stored name back as a choice: null, blank or unknown is {@link #DEFAULT}. */
        public static Sidebar from(final String stored) {
            if (stored != null) {
                for (final Sidebar value : values()) {
                    if (value.name().equals(stored.trim())) {
                        return value;
                    }
                }
            }
            return DEFAULT;
        }
    }

    @JsonCreator
    public SitePage(
            @JsonProperty("name") final String name,
            @JsonProperty("title") final String title,
            @JsonProperty("url") final String url,
            @JsonProperty("placement") final String placement,
            @JsonProperty("titles") final Map<String, String> titles,
            @JsonProperty("access") final String access,
            @JsonProperty("sidebar") final String sidebar,
            @JsonProperty("kind") final String kind,
            @JsonProperty("parent") final String parent,
            @JsonProperty("hidden") final Boolean hidden,
            @JsonProperty("privilege") final String privilege,
            @JsonProperty("redirect") final String redirect) {
        this.name = name;
        this.title = title;
        this.url = Util.trimToNull(url);
        this.placement = placement;
        this.titles = cleaned(titles);
        // EVERYONE is stored as nothing, so an open page's row is exactly what it was before the gate existed.
        this.access = Access.from(access) == Access.EVERYONE ? null : Access.from(access).name();
        // DEFAULT is stored as nothing, like an open page's access: an older row reads exactly as it did.
        this.sidebar = Sidebar.from(sidebar) == Sidebar.DEFAULT ? null : Sidebar.from(sidebar).name();
        this.kind = Util.trimToNull(kind);
        this.parent = Util.trimToNull(parent);
        // Only TRUE is stored, so a row nobody hid is exactly what it was before rows could be hidden.
        this.hidden = Boolean.TRUE.equals(hidden) ? Boolean.TRUE : null;
        this.privilege = Util.trimToNull(privilege);
        this.redirect = Util.trimToNull(redirect);
    }

    /** A top-level page or link as stored before the menu tree: no kind, parent, hiding, privilege or redirect. */
    public SitePage(final String name, final String title, final String url, final String placement,
            final Map<String, String> titles, final String access, final String sidebar) {
        this(name, title, url, placement, titles, access, sidebar, null, null, null, null, null);
    }

    /** An entry following the organization's sidebar default, with an access and per-language titles. */
    public SitePage(final String name, final String title, final String url, final String placement,
            final Map<String, String> titles, final String access) {
        this(name, title, url, placement, titles, access, null);
    }

    /** An entry everyone may see, with its titles in the site's other languages. */
    public SitePage(final String name, final String title, final String url, final String placement,
            final Map<String, String> titles) {
        this(name, title, url, placement, titles, null, null);
    }

    /** An entry everyone may see, with its title in the site's default language only. */
    public SitePage(final String name, final String title, final String url, final String placement) {
        this(name, title, url, placement, null, null, null);
    }

    /**
     * The title a reader of {@code language} sees: the one written for that language, else {@link #title}. Null
     * (an unknown tag) is the default title too.
     */
    public String titleIn(final String language) {
        final String own = language == null ? null : titles.get(language);
        return own == null ? title : own;
    }

    /** A custom menu called {@code name} ({@link #newMenuId()}), at the top level. */
    public static SitePage menu(final String name, final String title) {
        return new SitePage(name, title, null, null, null, null, null, KIND_MENU, null, null, null, null);
    }

    /**
     * The row of a built-in the organization has not touched: no title (it shows {@link BuiltIn#labelKey()}),
     * where the built-in belongs.
     */
    public static SitePage builtIn(final BuiltIn which) {
        return new SitePage(which.id(), null, null, null, null, null, null, null, which.parentId(), null, null,
                null);
    }

    /** This entry with another title; everything else unchanged. */
    public SitePage withTitle(final String newTitle) {
        return new SitePage(name, newTitle, url, placement, titles, access, sidebar, kind, parent, hidden,
                privilege, redirect);
    }

    /** This entry with other per-language titles (blanks dropped); everything else unchanged. */
    public SitePage withTitles(final Map<String, String> newTitles) {
        return new SitePage(name, title, url, placement, newTitles, access, sidebar, kind, parent, hidden,
                privilege, redirect);
    }

    /**
     * This entry with another access. The privilege stays only while the access is {@link Access#PRIVILEGE}: one
     * left behind would come back to life, unseen, the next time the row was restricted by privilege.
     */
    public SitePage withAccess(final Access newAccess) {
        return new SitePage(name, title, url, placement, titles, newAccess == null ? null : newAccess.name(),
                sidebar, kind, parent, hidden, newAccess == Access.PRIVILEGE ? privilege : null, redirect);
    }

    /** This entry with another sidebar choice; everything else unchanged. */
    public SitePage withSidebar(final Sidebar newSidebar) {
        return new SitePage(name, title, url, placement, titles, access,
                newSidebar == null ? null : newSidebar.name(), kind, parent, hidden, privilege, redirect);
    }

    /** This entry with another legacy placement (null for none); everything else unchanged. */
    public SitePage withPlacement(final Placement newPlacement) {
        return new SitePage(name, title, url, newPlacement == null ? null : newPlacement.name(), titles, access,
                sidebar, kind, parent, hidden, privilege, redirect);
    }

    /** This entry inside the menu row called {@code newParent}, or at the top level for null. */
    public SitePage withParent(final String newParent) {
        return new SitePage(name, title, url, placement, titles, access, sidebar, kind, newParent, hidden,
                privilege, redirect);
    }

    /** This entry left out of the menu, or back in it; everything else unchanged. */
    public SitePage withHidden(final boolean nowHidden) {
        return new SitePage(name, title, url, placement, titles, access, sidebar, kind, parent, nowHidden,
                privilege, redirect);
    }

    /** This entry asking its readers for another privilege (null for none); everything else unchanged. */
    public SitePage withPrivilege(final String newPrivilege) {
        return new SitePage(name, title, url, placement, titles, access, sidebar, kind, parent, hidden,
                newPrivilege, redirect);
    }

    /** This entry sending its readers to {@code newRedirect} (null for nowhere); everything else unchanged. */
    public SitePage withRedirect(final String newRedirect) {
        return new SitePage(name, title, url, placement, titles, access, sidebar, kind, parent, hidden,
                privilege, newRedirect);
    }

    /**
     * A read-only copy holding only non-blank titles, trimmed, over a {@link LinkedHashMap}: serializable for the
     * session, stable in its order, and never null, so an older row without titles is one with none.
     */
    private static Map<String, String> cleaned(final Map<String, String> titles) {
        final Map<String, String> out = new LinkedHashMap<>();
        if (titles != null) {
            titles.forEach((tag, text) -> putIfWritten(out, tag, text));
        }
        return Collections.unmodifiableMap(out);
    }

    private static void putIfWritten(final Map<String, String> out, final String tag, final String text) {
        if (tag != null && text != null && !text.isBlank()) {
            out.put(tag.trim(), text.trim());
        }
    }

    /** True for a LINK entry: a leaf with a URL. Never a menu or a built-in row, whatever they carry. */
    @JsonIgnore
    public boolean isLink() {
        return url != null && isEntry();
    }

    /**
     * True for a page or a link, the rows an organization's page list held before the menu tree: no kind, and a
     * name that is neither reserved nor a menu's.
     */
    @JsonIgnore
    public boolean isEntry() {
        return kind == null && !isReserved() && !isMenuId(name);
    }

    /**
     * True for a row this build can show and change: a page, a link, a custom menu or a built-in. Anything else
     * (a kind or a reserved name a newer build wrote) is kept stored, hidden and inert.
     */
    @JsonIgnore
    public boolean isKnown() {
        return isEntry() || isMenu() || builtIn() != null;
    }

    /**
     * True for an editable content page: the only kind of row that has content under its name, an address and a
     * stylesheet. A row of a kind this build does not know is not one, so nothing serves or deletes content for it.
     */
    @JsonIgnore
    public boolean isPage() {
        return url == null && isEntry();
    }

    /**
     * True for a custom menu: by its kind, or by a name only a menu has ({@link #isMenuId}). A built-in row is
     * asked through {@link #builtIn()}, whatever kind it carries.
     */
    @JsonIgnore
    public boolean isMenu() {
        return !isReserved() && (KIND_MENU.equals(kind) || isMenuId(name) && kind == null);
    }

    /** The built-in this row is, or null: decided by the name alone, which no other row can take. */
    @JsonIgnore
    public BuiltIn builtIn() {
        return BuiltIn.from(name);
    }

    /** Whether the name is one only the application gives: a built-in's, or one a newer build reserved. */
    @JsonIgnore
    public boolean isReserved() {
        return name != null && name.startsWith(RESERVED_PREFIX);
    }

    /** Whether the row is left out of the menu. */
    @JsonIgnore
    public boolean isHidden() {
        return hidden != null;
    }

    /** The resolved placement. */
    @JsonIgnore
    public Placement where() {
        return Placement.from(placement);
    }

    /** The resolved sidebar choice. */
    @JsonIgnore
    public Sidebar side() {
        return Sidebar.from(sidebar);
    }

    /** The resolved access: who may see this page. */
    @JsonIgnore
    public Access who() {
        return Access.from(access);
    }

    /** This entry with another title and placement (the URL too for a link); the name never changes. */
    public SitePage withDetails(final String newTitle, final String newUrl, final Placement newPlacement) {
        return new SitePage(name, newTitle, isLink() ? newUrl : null, newPlacement.name(), titles, access, sidebar,
                kind, parent, hidden, privilege, redirect);
    }
}
