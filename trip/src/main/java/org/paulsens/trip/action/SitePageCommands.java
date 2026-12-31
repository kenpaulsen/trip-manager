package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.OrgPageBootstrap.StarterPage;
import org.paulsens.trip.content.PageVersions;
import org.paulsens.trip.content.SiteMenu;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.jsf.TripViewHandler;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.model.SitePage.Access;
import org.paulsens.trip.model.SitePage.BuiltIn;
import org.paulsens.trip.model.SitePage.Sidebar;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.site.SiteIndex;
import org.paulsens.trip.store.StorePaths;
import org.paulsens.trip.util.Util;
import org.paulsens.trip.web.RequestLocale;

/**
 * An organization site's menu tree, its own pages and links among it ({@link Organization#getSitePages()},
 * {@link SiteMenu}), managed on the org's Menus and Pages admin page ({@code admin/orgPages.xhtml}) and read by
 * the menu ({@code WEB-INF/menu.xhtml}) and the page host ({@code page.xhtml}). Everything is an Editable Page
 * on an org site (issue medjugorje#124): an org site's content pages exist only as these entries, and a new site
 * starts with the starter pages ({@link #ensureStarterPages}).
 *
 * <p>Two audiences, two gates. The MENU (which pages, links and menus exist, their titles, where each sits and
 * in what order) belongs to the org's Org Editors ({@link OrgSaveScope#SITE_PAGES}); a page's
 * CONTENT is edited on the org's site in the ordinary content edit mode, which takes the same privilege (Org
 * Editor, docs/org-admin.md "Org-site roles"). An org admin manages neither by being one. Deleting a page
 * deletes its content too, on the list's own gate (owner decision 2026-11-13: managing the list includes
 * removing a page),
 * and each deleted row gets its own audit line, as a content editor's delete does.
 *
 * <p>A third gate, on SEEING a page ({@link SitePage#who()}, {@link #canView}): the page host refuses a reader the
 * page's access excludes ({@link #hostFor}) and the menu lists only what its reader may open. An entry only site
 * admins may see is also theirs alone to manage: an org admin's list leaves it out, and a change or delete of it
 * is refused, so the gate on a page site admins put there cannot be lowered or removed from under them.
 *
 * <p>Identity, never position: every row command names the page by its {@link SitePage#name()}, fixed at
 * creation. Reads go through the cached org; writes re-read it uncached, apply the change and save through
 * {@link OrgSaveScope#SITE_PAGES} (only the page fields, then {@link OrgCommands#saveOrganization}'s optimistic
 * version check), then audit what changed.
 */
@Slf4j
@Named("orgPages")
@ApplicationScoped
public class SitePageCommands {

    /** How many pages and links one site may have: a menu, not a content store. */
    static final int MAX_PAGES = 60;
    /** How many custom menus one site may have: a menu bar, read at a glance. */
    static final int MAX_MENUS = 20;
    /** Where Make Payment leads: the org-aware How to pay page. */
    static final String PAY_URL = "/trip/pay.jsf";
    /**
     * The Store row's link: the storefront with NO organization named, which an org site answers with its own
     * store and any other host with the one open store it reaches ({@code StoreAccess.orgIdFor}).
     */
    static final String STORE_URL = StorePaths.INDEX;
    /** The request attribute holding the name of the row this request added ({@link #addedName}). */
    private static final String ADDED_NAME = "orgPagesAdded";
    /** The request attribute holding the menus this request's reader gets ({@link #menuOf}), before the org id. */
    private static final String MENU_MEMO = "orgPagesMenu:";
    /** The request attribute holding an organization's stored list ({@link #storedRows}), before the org id. */
    private static final String ROWS_MEMO = "orgPagesRows:";
    /** The request attribute holding that list read as the tree ({@link #tree}), before the org id. */
    private static final String TREE_MEMO = "orgPagesTree:";
    static final int MAX_TITLE = 60;
    /** The starter body of a new page, so it is never blank (and says where its words are edited). */
    static final String STARTER_BODY = "<p>This page is new. Open the page's edit mode to replace this text.</p>";

    private final Supplier<Caller> callerSource;
    private final OrgCommands orgs;
    private final ContentCommands content;
    private final StoreAccess store;

    public SitePageCommands() {
        this(Caller::current);
    }

    /** Test seam: {@code Caller.current()} needs a FacesContext. */
    public SitePageCommands(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
        this.orgs = new OrgCommands(callerSource);
        this.content = new ContentCommands();
        this.content.setCallerSource(callerSource);
        this.store = new StoreAccess(callerSource);
    }

    // ------------------------------------------------------------------ reads

    /**
     * The org's pages and links in stored order; empty for an unknown org. Pages and links only: a menu row or a
     * built-in one (the menu tree's, {@code content.SiteMenu}) is neither. Read by the page host
     * ({@link #currentPage}) and the hub's count ({@link #entryCount}), for any caller: where a row sits and who
     * manages it are the tree's to say ({@link #treeOf}).
     */
    public List<SitePage> pagesOf(final String orgId) {
        return storedRows(orgId).stream().filter(SitePage::isEntry).toList();
    }

    /** One of the org's pages or links by name, whoever asks (the metrics card's question), or null. */
    public SitePage pageOf(final String orgId, final String name) {
        return name == null ? null : SiteMenu.find(pagesOf(orgId), name.trim());
    }

    /**
     * The PAGE called {@code name} on the current org site, or null: off an org site, an unknown name, or a
     * row that is not a page (a link, a menu and a built-in row have no page to show). What {@code page.xhtml}
     * renders, or answers 404 for. Surrounding blanks are forgiven (a pasted link), which is why the page host
     * passes on the STORED name, never the parameter.
     */
    public SitePage currentPage(final String name) {
        final SiteContext site = SiteContext.current();
        if (!site.isOrg() || name == null) {
            return null;
        }
        final SitePage row = SiteMenu.find(pagesOf(site.orgId().getValue()), name.trim());
        return row != null && row.isPage() ? row : null;
    }

    /**
     * Whether the caller may see the row {@code page} of {@code orgId}'s site: the ONE rule the page host and the
     * menu read (the metrics dashboard's card and graphs keep their own, {@code MetricsCommands.canView}). Site
     * admins see every row; an Org Editor (of THIS org) every row but a site admins' one; an org admin the rows
     * written for the organization's admins; a privilege's holders the rows limited to it; anyone signed in a
     * signed-in row; everyone an open one. It asks the row's OWN access and nothing else: a menu's access (and its
     * hiding) decides what the menu bar lists ({@link #getMenuTop}), never who may open a page inside it by its
     * address. A restricted link or menu is left out of the menu bar; a link's target is not ours to protect.
     */
    public boolean canView(final String orgId, final SitePage page) {
        if (page == null) {
            return false;
        }
        final Caller current = callerSource.get();
        return switch (page.who()) {
            case EVERYONE -> true;
            case SIGNED_IN -> current.isAuthenticated();
            case ORG_ADMINS -> staffAudience(orgId);
            case SITE_ADMINS -> isSiteAdmin();
            // The Org Editor who manages the page, and the privilege's holders: an admin holds a privilege by a
            // grant, like anybody. A row naming no privilege is the editor's alone: the gate was asked for, so it
            // never reads as open.
            case PRIVILEGE -> OrgSaveScope.SITE_PAGES.allows(orgs, orgId)
                    || page.privilege() != null && current.has(page.privilege(), orgId);
        };
    }

    /**
     * The readers a page for "this organization's admins" is written for: its admins, and the Org Editors who
     * manage the page. Reading it is the one thing here an admin does as an admin; managing the page list, and
     * passing a redirect, take Org Editor ({@code OrgSaveScope.SITE_PAGES}).
     */
    private boolean staffAudience(final String orgId) {
        return orgs.canManageOrg(orgId) || OrgSaveScope.SITE_PAGES.allows(orgs, orgId);
    }

    /**
     * The name of the page this request asks {@code page.xhtml} for, the ONE place that reads it. On the short
     * address ({@code /p/{name}}, {@link TripViewHandler}) it is the path's name and nothing else: blank for a
     * path that is not one page name, whatever parameter rides along, so no other spelling reaches a page
     * through the route. A postback to the short address names its page by that same path, so nothing is pinned
     * to the view there, and {@link #hostFor} and {@link #canView} are asked on every request, postbacks
     * included. On {@code /page.jsf} it is the {@code name} parameter, and on that address's postback
     * (its action URL has no query string) the name the signed-in view pinned ({@code viewScope.pageName},
     * {@code WEB-INF/contentPage.xhtml}). A visitor's view is never read: it is transient and has no postback,
     * and touching it would mint a session (issue medjugorje#19). Never null; blank answers 404.
     */
    public String requestedName() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null) {
            return "";
        }
        return requestedName(TripViewHandler.routedName(ctx),
                ctx.getExternalContext().getRequestParameterMap().get("name"), () -> pinnedName(ctx));
    }

    /** {@link #requestedName()} on explicit request facts (the testable half). */
    static String requestedName(final String routed, final String parameter, final Supplier<String> pinned) {
        if (routed != null) {
            return routed;
        }
        if (parameter != null && !parameter.isEmpty()) {
            return parameter;
        }
        final String name = pinned.get();
        return name == null ? "" : name;
    }

    /** The page name a signed-in view pinned; null for a visitor, whose view map is never touched. */
    private String pinnedName(final FacesContext ctx) {
        if (!callerSource.get().isAuthenticated() || ctx.getViewRoot() == null) {
            return null;
        }
        return ctx.getViewRoot().getViewMap().get("pageName") instanceof String name ? name : null;
    }

    /**
     * Which composition {@code page.xhtml} renders for {@code name} on the current site, decided in this order:
     * the 404 for a name the site does not serve as a page; the refusal for a page the caller may not see
     * ({@code WEB-INF/pageRefused.xhtml}, which sends a visitor to sign in and anyone else away); the redirect
     * ({@code WEB-INF/pageRedirect.xhtml}) for a page that sends its readers elsewhere ({@link #redirectUrl});
     * else the content host. The access asked is the redirecting page's own: its target applies its own when
     * the reader arrives there.
     *
     * <p>A content editor or an Org Editor reaches a redirecting page's own content in edit mode ({@code ?edit=true})
     * and on the postbacks of the page they then hold. The parameter alone opens nothing: who may bypass is
     * asked first.
     */
    public String hostFor(final String name) {
        final SitePage page = currentPage(name);
        if (page == null) {
            return "/WEB-INF/noSuchPage.xhtml";
        }
        final String orgId = SiteContext.current().orgId().getValue();
        if (!canView(orgId, page)) {
            return "/WEB-INF/pageRefused.xhtml";
        }
        return redirectOf(orgId, page).isPresent() && !bypassesRedirect(orgId) ? "/WEB-INF/pageRedirect.xhtml"
                : "/WEB-INF/contentPage.xhtml";
    }

    /**
     * Where the page called {@code name} on the current site sends its readers: its redirect's final address,
     * another page's or a URL. A page that redirects nowhere (or nowhere usable) answers its own address; never
     * null, and the site's root for a name that is no page here.
     */
    public String redirectUrl(final String name) {
        final SitePage page = currentPage(name);
        return page == null ? "/" : hrefOf(page);
    }

    /**
     * Where {@code page} of {@code orgId} sends THIS reader, as {@link SiteMenu#resolveRedirect} reads the stored
     * list: the walk stops at the first page on the way that the reader may not see, which then refuses them or
     * asks them to sign in itself.
     */
    private Optional<SiteMenu.Target> redirectOf(final String orgId, final SitePage page) {
        return page.redirect() == null ? Optional.empty() : readerRedirect(orgId, storedRows(orgId), page);
    }

    private Optional<SiteMenu.Target> readerRedirect(final String orgId, final List<SitePage> rows,
            final SitePage page) {
        return SiteMenu.resolveRedirect(rows, page, hop -> canView(orgId, hop), ownHost(orgId));
    }

    /**
     * Whether a host is {@code orgId}'s own site, as the request router reads hosts ({@link SiteIndex}): its
     * subdomain or its custom domain. What makes an absolute address of the site's own page a page hop to the
     * redirect rules ({@link SiteMenu#pageNameOf(String, Predicate)}).
     */
    private static Predicate<String> ownHost(final String orgId) {
        return host -> SiteIndex.getInstance().resolve(host).isSiteOf(orgId);
    }

    /** Who may open a redirecting page's own content at all: the site's content editors and its Org Editors. */
    private boolean mayPassRedirect(final String orgId) {
        return canEditContent(orgId) || OrgSaveScope.SITE_PAGES.allows(orgs, orgId);
    }

    /** Whether this request shows a redirecting page's own content: an editor's edit mode or postback. */
    private boolean bypassesRedirect(final String orgId) {
        if (!mayPassRedirect(orgId)) {
            return false;
        }
        final FacesContext ctx = FacesContext.getCurrentInstance();
        return ctx != null && (ctx.isPostback()
                || "true".equals(ctx.getExternalContext().getRequestParameterMap().get("edit")));
    }

    /**
     * Where the refusal sends its reader: a visitor to sign in (and back here after), a signed-in reader home with
     * the reason, since signing in again would grant nothing.
     */
    public String refusedUrl() {
        final TripUtilCommands util = new TripUtilCommands();
        return callerSource.get().isAuthenticated() ? util.notAllowedUrl(null) : util.loginUrl();
    }

    /**
     * Whether the content host says, above {@code page} of the current org site, that the page sends its readers
     * elsewhere: the page redirects and the caller is one of the two who are let past the redirect
     * ({@link #hostFor}), a content editor or an Org Editor. A reader is never shown the note.
     */
    public boolean redirectNoteShown(final SitePage page) {
        final SiteContext site = SiteContext.current();
        return site.isOrg() && isRedirecting(page) && mayPassRedirect(site.orgId().getValue());
    }

    /**
     * Whether {@code page}'s redirect leads nowhere, so that visitors see the page itself: the note's warning.
     * Asked of the stored list and of no reader in particular, so it reads the same for an editor who is not an
     * org admin (who has no admin tree to ask) as for one who is.
     */
    public boolean redirectNoteBroken(final SitePage page) {
        final SiteContext site = SiteContext.current();
        return !site.isOrg() || unresolved(site.orgId().getValue(), page);
    }

    /**
     * Where the note says {@code page} sends its readers: the title of the page it names when the caller may
     * see that page, else what the row holds (a page's name, or the address).
     */
    public String redirectNoteTarget(final SitePage page) {
        final SiteContext site = SiteContext.current();
        if (!site.isOrg() || !isRedirecting(page)) {
            return "";
        }
        final String orgId = site.orgId().getValue();
        final SitePage target = SiteMenu.find(tree(orgId), SiteMenu.pageNameOf(page.redirect(), ownHost(orgId)));
        return target != null && canView(orgId, target) ? titleOf(target) : page.redirect();
    }

    /** Whether {@code page} of {@code orgId} redirects nowhere a reader could be sent ({@link SiteMenu}). */
    private boolean unresolved(final String orgId, final SitePage page) {
        return SiteMenu.resolveRedirect(tree(orgId), page, hop -> true, ownHost(orgId)).isEmpty();
    }

    /**
     * Whether {@code page} of {@code orgId}'s site shows the sidebar: the ONE rule page.xhtml reads. The
     * organization's {@code site.pages.sidebar} forced off hides it everywhere; otherwise the page's own choice
     * wins, and a page that has none follows the organization's on or off.
     */
    public boolean showSidebar(final String orgId, final SitePage page) {
        final String rule = sidebarRule(orgId);
        if (KnownSettings.SIDEBAR_FORCED_OFF.equals(rule)) {
            return false;
        }
        final Sidebar own = page == null ? Sidebar.DEFAULT : page.side();
        return own == Sidebar.DEFAULT ? !KnownSettings.SIDEBAR_OFF.equals(rule) : own == Sidebar.SHOW;
    }

    /** {@link #showSidebar} for the page called {@code name} on the current org site; true off an org site. */
    public boolean sidebarFor(final String name) {
        final SitePage page = currentPage(name);
        return page == null || showSidebar(SiteContext.current().orgId().getValue(), page);
    }

    /** Whether {@code orgId} hides the sidebar on every page: the page's toolbar then offers no choice. */
    public boolean sidebarForcedOff(final String orgId) {
        return KnownSettings.SIDEBAR_FORCED_OFF.equals(sidebarRule(orgId));
    }

    /** {@code orgId}'s {@code site.pages.sidebar} setting: on, off, or off for every page whatever it chose. */
    private String sidebarRule(final String orgId) {
        return new ConfigCommands().getString(KnownSettings.SITE_PAGES_SIDEBAR, orgs.findOrganization(orgId));
    }

    /**
     * The access choices for {@code row} of {@code orgId}, as {@link Access} names: site admins' only for a site
     * admin, and {@link Access#PRIVILEGE} when the organization has a privilege to choose
     * ({@link #privilegeChoices}) or the row already asks for one.
     */
    public List<String> accessChoicesFor(final String orgId, final SitePage row) {
        final boolean siteAdmin = isSiteAdmin();
        final boolean byPrivilege = row != null && row.who() == Access.PRIVILEGE
                || !restrictablePrivileges(orgId).isEmpty();
        return Arrays.stream(Access.values()).filter(value -> siteAdmin || value != Access.SITE_ADMINS)
                .filter(value -> byPrivilege || value != Access.PRIVILEGE).map(Access::name).toList();
    }

    /**
     * The privilege bases a row of {@code orgId} may ask its readers for: the org-scoped ones the organization
     * may grant ({@link #restrictablePrivileges}), plus {@code current} (a row's stored one) when the organization
     * has since stopped granting it, so a settings panel never shows a restricted row as unrestricted.
     */
    public List<String> privilegeChoices(final String orgId, final String current) {
        final List<String> choices = new ArrayList<>(restrictablePrivileges(orgId));
        final String stored = Util.trimToNull(current);
        if (stored != null && !choices.contains(stored)) {
            choices.add(stored);
        }
        return choices;
    }

    /**
     * The org-scoped bases the organization may grant, for whoever manages its pages ({@link OrgSaveScope#SITE_PAGES}):
     * an Org Editor restricts a page to a privilege without seeing the People page, whose
     * {@link OrgCommands#grantableOrgPrivileges} is empty for them. Naming a base grants nothing.
     */
    private List<String> restrictablePrivileges(final String orgId) {
        final Organization org = orgs.findOrganization(orgId);
        return org == null || !OrgSaveScope.SITE_PAGES.allows(orgs, orgId) ? List.of()
                : PrivilegeCommands.ORG_SCOPED_BASES.stream().filter(org::mayGrant).toList();
    }

    /** A privilege base in the words the People page uses ("People Admin"); "" for none. */
    public String privilegeLabel(final String base) {
        final String clean = Util.trimToNull(base);
        return clean == null ? "" : OrgPrivNames.orgPrivName(clean);
    }

    /** An access in the admin page's words, by {@link Access} name (a row's own, or a choice of the panel). */
    public String accessLabel(final String access) {
        return switch (Access.from(access)) {
            case EVERYONE -> Text.get("feedback.sitePageCommands.access.everyone");
            case SIGNED_IN -> Text.get("feedback.sitePageCommands.access.signedIn");
            case ORG_ADMINS -> Text.get("feedback.sitePageCommands.access.orgAdmins");
            case SITE_ADMINS -> Text.get("feedback.sitePageCommands.access.siteAdmins");
            case PRIVILEGE -> Text.get("feedback.sitePageCommands.access.privilege");
        };
    }

    /**
     * Whether {@code orgId}'s Help menu holds Make Payment: every org's but the platform org's, because the product's
     * own site takes no payments. The ONE place that says so: the menu bar ({@link #getMenuTop}), the fixed menu of the
     * other hosts ({@link #isPaymentInHelp}) and the Menus and Pages replica ({@link #inMenu}) all read it.
     */
    public boolean paymentInHelp(final String orgId) {
        final Organization org = orgs.findOrganization(orgId);
        return org == null || !org.isPlatform();
    }

    /**
     * Whether {@code orgId}'s menu has a Trips menu: every organization's but the product's own, whose site
     * lists no trips. The ONE place that says so: the menu bar ({@link #getMenuTop}), the fixed menu of the
     * other hosts ({@link #isTripsInMenu}) and the admin page's replica all read it.
     */
    public boolean tripsInMenu(final String orgId) {
        return !isPlatform(orgId);
    }

    /**
     * Whether {@code orgId}'s menu has a Store row: only while its store is OPEN ({@link StoreAccess#isOpen}: a
     * site administrator made it available, its admin switched it on, a processor resolves), asked on every
     * request, so closing the store takes the row away at once. The ONE place that says so: the menu bar
     * ({@link #getMenuTop}) and the Menus and Pages replica ({@link #inMenu}) both read it.
     */
    public boolean storeInMenu(final String orgId) {
        return store.isOpen(orgId);
    }

    /**
     * {@link #tripsInMenu} for the current host, the Trips menu's own gate: an org site asks its org, a shared
     * host has one, and the placeholder marketing host, which no org holds, does not.
     */
    public boolean isTripsInMenu() {
        final SiteContext site = SiteContext.current();
        return site.isOrg() ? tripsInMenu(site.orgId().getValue()) : !site.isMarketing();
    }

    /**
     * {@link #paymentInHelp} for the current host, the menu's gate on Make Payment: an org site asks its org, a
     * shared host holds it, and the placeholder marketing host, which no org holds, does not.
     */
    public boolean isPaymentInHelp() {
        final SiteContext site = SiteContext.current();
        return site.isOrg() ? paymentInHelp(site.orgId().getValue()) : !site.isMarketing();
    }

    /**
     * Whether {@code orgId}'s site shows the Help menu to the caller: what the menu bar itself answers for its
     * Help row ({@link #getMenuTop}), so the two cannot disagree. Help shows while it holds something the caller
     * may open: Make Payment where the site takes payments, Donate with a donate link, a page or a link of the
     * organization's. So the product's own site, which takes no payments, has a Help menu only once it holds
     * something.
     */
    public boolean helpMenuShown(final String orgId) {
        final List<SitePage> rows = tree(orgId);
        final SitePage help = SiteMenu.find(rows, BuiltIn.HELP.id());
        return help != null && shown(orgId, rows, help);
    }

    /**
     * {@link #helpMenuShown} for the current host, the menu's gate: true on every host but the marketing one, the
     * platform org's rule on its site, and false on the placeholder marketing host, which no org holds.
     */
    public boolean isHelpMenuShown() {
        final SiteContext site = SiteContext.current();
        if (!site.isMarketing()) {
            return true;
        }
        return site.isOrg() && helpMenuShown(site.orgId().getValue());
    }

    /**
     * The title a reader sees for a row, in the menu and in a page's browser title: the one written for the
     * request's language ({@code SitePage.titles}), else the row's own title, else, for a built-in row nobody
     * renamed, the application's label for it. Null for no row.
     */
    public String titleOf(final SitePage page) {
        if (page == null) {
            return null;
        }
        final BuiltIn fixed = page.builtIn();
        return fixed == null ? page.titleIn(RequestContext.currentLocale().getLanguage())
                : labelOf(page, fixed.labelKey());
    }

    /**
     * The label of a menu the application builds itself (Trips, Admin, Help): the organization's title for
     * {@code node} in the request's language when it wrote one, else the message {@code bundleKey}. A null node
     * (a site with no row for it) is the message too.
     */
    public String labelOf(final SitePage node, final String bundleKey) {
        final String own = node == null ? null : node.titleIn(RequestContext.currentLocale().getLanguage());
        return own == null || own.isBlank() ? Text.get(bundleKey) : own;
    }

    /**
     * The languages {@code orgId}'s site offers besides its default: the Menus and Pages panel's one extra title field
     * each. Empty for a one-language site.
     */
    public List<Language> otherLanguages(final String orgId) {
        return new ConfigCommands().otherSiteLanguages(orgs.findOrganization(orgId));
    }

    /**
     * The panel's per-language title fields, seeded: language tag to the entry's title in it ("" when none is
     * written, and for a new entry), for each of {@link #otherLanguages}. A mutable map, for the fields to bind.
     */
    public Map<String, String> titlesEdit(final String orgId, final SitePage page) {
        final Map<String, String> edit = new LinkedHashMap<>();
        for (final Language language : otherLanguages(orgId)) {
            edit.put(language.getTag(), page == null ? "" : page.titles().getOrDefault(language.getTag(), ""));
        }
        return edit;
    }

    /**
     * The title the site's default-language readers see for {@code page} when it is not the main title: one stored
     * for that language before it became the default. The panel has no field for it, so it shows it under the
     * Title, since rewriting the Title replaces it. Null when there is none, or it reads the same.
     */
    public String defaultReadersSee(final String orgId, final SitePage page) {
        if (page == null) {
            return null;
        }
        // The model's one rule for a reader's title (SitePage.titleIn), for a reader of the site's default.
        final String shown = page.titleIn(defaultTag(orgId));
        return shown == null || shown.equals(page.title()) ? null : shown;
    }

    /**
     * The menu's target for a row: a link's URL (read through the link rule, {@link SiteMenu#linkUrl},
     * so a stored address no link may have is ""); a page's own address on this site, or, for a page of the current
     * site that redirects, straight where it sends its readers; Home's, Donate's and Make Payment's own. "" for
     * a menu, which opens rather than links, and for no row.
     */
    public String hrefOf(final SitePage page) {
        if (page == null) {
            return "";
        }
        if (page.isLink()) {
            return SiteMenu.linkUrl(page.url());
        }
        if (page.isPage()) {
            return currentRedirect(page).map(this::targetUrl).orElse(pageUrl(page.name()));
        }
        final BuiltIn fixed = page.builtIn();
        return fixed == null ? "" : builtInHref(fixed);
    }

    private String builtInHref(final BuiltIn fixed) {
        return switch (fixed) {
            case HOME -> "/";
            case PAY -> PAY_URL;
            case STORE -> STORE_URL;
            case DONATE -> currentDonateUrl();
            case ABOUT, TRIPS, ADMIN, HELP -> "";
        };
    }

    /** The current org site's donate link, or "" (off an org site, and for an organization with none). */
    private String currentDonateUrl() {
        final SiteContext site = SiteContext.current();
        final String url = site.isOrg() ? donateUrl(site.orgId().getValue()) : null;
        return url == null ? "" : url;
    }

    /** Whether {@code orgId} is the product's own organization, whose site lists no trips. */
    private boolean isPlatform(final String orgId) {
        final Organization org = orgs.findOrganization(orgId);
        return org != null && org.isPlatform();
    }

    private String donateUrl(final String orgId) {
        return new BrandCommands().lookOf(orgs.findOrganization(orgId)).donateUrl();
    }

    /** Where {@code page} redirects when it is a page of the CURRENT org site; empty anywhere else. */
    private Optional<SiteMenu.Target> currentRedirect(final SitePage page) {
        final SiteContext site = SiteContext.current();
        return site.isOrg() ? redirectOf(site.orgId().getValue(), page) : Optional.empty();
    }

    private String targetUrl(final SiteMenu.Target target) {
        return target.isPage() ? pageUrl(target.page().name()) : target.url();
    }

    /** The address of the page called {@code name} on its own site: {@code /p/{name}}. */
    public String pageUrl(final String name) {
        return SitePage.pathOf(name);
    }

    /**
     * The address every page had before {@code /p/}, up to its name ({@link SitePage#LEGACY_PATH}): what the
     * analytics snippet recognizes, to report both spellings of a page as one.
     */
    public String getLegacyPagePath() {
        return SitePage.LEGACY_PATH;
    }

    /**
     * What a search engine should index the page called {@code name} as: its short address on its site's ONE
     * address ({@link SiteCommands#orgSiteRoot}, the custom domain when the organization has one), so
     * {@code /page.jsf?name=} and {@code /p/} are one page to it, and so are the organization's custom domain and
     * its subdomain. A language the address NAMES stays in it ({@code ?lang=es}): each language version is its
     * own page, as the hreflang alternates list them ({@code PageVersionCommands.alternates}). Null off a page
     * request.
     */
    public String canonicalUrl(final String name) {
        final HttpServletRequest request = SiteCommands.facesRequest();
        if (request == null || name == null) {
            return null;
        }
        final SiteContext site = SiteContext.current();
        final Organization org = site.isOrg() ? orgs.findOrganization(site.orgId().getValue()) : null;
        final String lang = request.getParameter(RequestLocale.CHOICE);
        return org == null || org.getSlug() == null || org.getSlug().isBlank()
                ? canonicalUrl(request.getRequestURL().toString(), request.getRequestURI(), lang, name)
                : canonicalAt(SiteCommands.orgSiteRoot(org, request), lang, name);
    }

    /** {@link #canonicalUrl(String)} on the address the request itself came to: for a site with no one address. */
    static String canonicalUrl(final String requestUrl, final String requestUri, final String lang,
            final String name) {
        final String origin = requestUri != null && requestUrl.endsWith(requestUri)
                ? requestUrl.substring(0, requestUrl.length() - requestUri.length()) : "";
        return canonicalAt(origin, lang, name);
    }

    /** The page called {@code name} at {@code origin}, in the language {@code lang} names (if it names one). */
    static String canonicalAt(final String origin, final String lang, final String name) {
        final String page = origin + SitePage.pathOf(name);
        // The constant's own tag, never the parameter: nothing typed into the address is written into the page.
        return Language.forTag(lang)
                .map(language -> SitePage.withQuery(page, RequestLocale.CHOICE + "=" + language.getTag()))
                .orElse(page);
    }

    /**
     * The component id the menu gives {@code page}'s entry: its name, which never changes, behind {@code mn_},
     * with every character a component id cannot hold made an underscore. So {@code mn_packing} for the page
     * packing, {@code mn__about} for the built-in row {@code @about} (two underscores, which keeps the page
     * called about apart from it) and {@code mn_menu_6a3e1c90} for a custom menu. Written here because the
     * template's own replace function reads its pattern as a regular expression, where a dot is any character.
     */
    public String menuIdOf(final SitePage page) {
        return page == null ? "mn_" : "mn_" + page.name().replaceAll("[^A-Za-z0-9_-]", "_");
    }

    /**
     * A row's icon: the one the menu has always shown for a built-in, a page here or a link elsewhere for an
     * organization's own, and a menu's. "" for no row.
     */
    public String iconOf(final SitePage page) {
        if (page == null) {
            return "";
        }
        final BuiltIn fixed = page.builtIn();
        if (fixed != null) {
            return builtInIcon(fixed);
        }
        if (page.isMenu()) {
            return "pi pi-bars";
        }
        return page.isLink() ? "pi pi-external-link" : "pi pi-file";
    }

    private static String builtInIcon(final BuiltIn fixed) {
        return switch (fixed) {
            case HOME -> "pi pi-home";
            case ABOUT -> "pi pi-info-circle";
            case TRIPS -> "pi pi-send";
            case STORE -> "pi pi-shopping-bag";
            case ADMIN -> "pi pi-cog";
            case HELP -> "pi pi-question-circle";
            case DONATE -> "pi pi-heart";
            case PAY -> "pi pi-wallet";
        };
    }

    /**
     * Where a page can be seen and edited: its address on THIS host when this is the org's site, else on the
     * org's own site as the admin pages' links build it ({@link SiteCommands#orgSiteRoot(Organization,
     * HttpServletRequest)}: {@code {slug}.localhost} from a localhost request, else the custom domain or the
     * subdomain); null when the org has no site yet. A link answers its URL.
     */
    public String viewUrl(final String orgId, final SitePage page) {
        if (page.isLink()) {
            return SiteMenu.linkUrl(page.url());
        }
        if (SiteContext.current().isSiteOf(orgId)) {
            return pageUrl(page.name());
        }
        final Organization org = orgs.findOrganization(orgId);
        if (org == null || org.getSlug() == null || org.getSlug().isBlank()) {
            return null;
        }
        return SiteCommands.orgSiteRoot(org, SiteCommands.facesRequest()) + pageUrl(page.name());
    }

    /**
     * {@link #viewUrl} opening the page in edit mode, for the admin list's "Edit content" button. A link has no
     * edit mode and answers its URL; null where {@link #viewUrl} is.
     */
    public String editUrl(final String orgId, final SitePage page) {
        final String url = viewUrl(orgId, page);
        return url == null || page.isLink() ? url : SitePage.withQuery(url, "edit=true");
    }

    /** Whether the caller may edit page CONTENT on this org's site: the content edit mode's own gate. */
    public boolean canEditContent(final String orgId) {
        final Caller current = callerSource.get();
        if (orgId == null || orgId.isBlank() || !current.isAuthenticated()) {
            return false;
        }
        return content.canEdit(OrgPageBootstrap.pageKey(Organization.Id.from(orgId.trim())), current.personId());
    }

    /**
     * {@code page.xhtml}'s answer for a name the current site does not serve: HTTP 404 through the container's
     * error page ({@code /notFound}), like every other unknown address, so a removed page drops out of search
     * indexes and a sweep of made-up names costs no JSF render.
     */
    public void answerNotFound() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || ctx.getResponseComplete()) {
            return;
        }
        try {
            ctx.getExternalContext().responseSendError(404, null);
        } catch (final IOException ex) {
            throw new UncheckedIOException("Unable to answer 404", ex);
        }
        ctx.responseComplete();
    }

    // ------------------------------------------------------------------ reads: the menu tree

    /**
     * The top level of {@code orgId}'s menu tree, in menu order: the built-in rows, the custom menus, and the
     * pages and links that sit in no menu, hidden ones included. Read through {@link SiteMenu#normalize}, so a
     * list stored before the tree reads as the menu it was. Only the rows the caller may manage, like every list
     * of the admin page: a row only site admins see is left out for anyone else.
     */
    public List<SitePage> treeOf(final String orgId) {
        return listedIn(adminTree(orgId), null);
    }

    /** The rows directly inside the menu called {@code name}, in menu order; empty for a row that holds none. */
    public List<SitePage> childrenOf(final String orgId, final String name) {
        final String parent = Util.trimToNull(name);
        return parent == null ? List.of() : listedIn(adminTree(orgId), parent);
    }

    /**
     * The top-level rows the menu bar has a place for: every menu and built-in row, hidden or not (the admin
     * page marks a hidden one), and the pages and links shown there. {@link #shelfOf} holds the rest.
     */
    public List<SitePage> barOf(final String orgId) {
        return treeOf(orgId).stream().filter(row -> !isShelved(row)).toList();
    }

    /**
     * The rows the admin page keeps beside the menu, in stored order: the top level's hidden pages and links
     * (served by their address, listed nowhere), and every row the caller may manage that their tree has no
     * place for ({@link #isStranded}), so that it can still be selected, changed and moved into a menu they see.
     */
    public List<SitePage> shelfOf(final String orgId) {
        final List<SitePage> rows = adminTree(orgId);
        return rows.stream().filter(row -> onShelf(rows, row)).toList();
    }

    private boolean onShelf(final List<SitePage> rows, final SitePage row) {
        return listed(row) && (row.parent() == null ? isShelved(row) : !inTree(rows, row));
    }

    /**
     * Whether {@code row} of {@code orgId} is one the caller may manage that sits in no menu of the caller's
     * tree: a row above it is not theirs to see (a menu a site admin keeps for site admins). The admin page
     * lists such a row on its shelf and says nothing of what holds it.
     */
    public boolean isStranded(final String orgId, final SitePage row) {
        final List<SitePage> rows = adminTree(orgId);
        final SitePage current = row == null ? null : listedRow(rows, row.name());
        return current != null && !inTree(rows, current);
    }

    /**
     * Whether the caller's tree has a place for {@code row}: the caller may manage it and every row above it.
     * A row that fails only the second half is stranded ({@link #isStranded}).
     */
    private boolean inTree(final List<SitePage> rows, final SitePage row) {
        final Set<String> seen = new HashSet<>();
        SitePage at = row;
        while (at != null && listed(at) && seen.add(at.name())) {
            if (at.parent() == null) {
                return true;
            }
            at = SiteMenu.find(rows, at.parent());
        }
        return false;
    }

    /** The row of {@code rows} called {@code name} when the caller's tree has a place for it, or null. */
    private SitePage treeRow(final List<SitePage> rows, final String name) {
        final SitePage row = listedRow(rows, name);
        return row != null && inTree(rows, row) ? row : null;
    }

    private static boolean isShelved(final SitePage row) {
        return row.isHidden() && row.isEntry();
    }

    /** The row of {@code orgId}'s tree called {@code name} (any kind the caller may manage), or null. */
    public SitePage rowOf(final String orgId, final String name) {
        return listedRow(adminTree(orgId), name);
    }

    /** Whether the row called {@code name} is a menu an admin may add rows to: About, Help or a custom menu. */
    public boolean canHold(final String orgId, final String name) {
        final SitePage row = treeRow(adminTree(orgId), name);
        return row != null && SiteMenu.holdsRows(row);
    }

    /**
     * The menu a page or a link added while the row called {@code name} is selected goes into: that row when
     * it is a menu that takes rows, else the menu holding it; "" for the menu bar, which is also where a row
     * goes when the selected one sits in no menu of the caller's tree.
     */
    public String addTargetOf(final String orgId, final String name) {
        final List<SitePage> rows = adminTree(orgId);
        final SitePage row = treeRow(rows, name);
        if (row == null) {
            return "";
        }
        if (SiteMenu.holdsRows(row)) {
            return row.name();
        }
        return row.parent() == null ? "" : row.parent();
    }

    /** Whether the row called {@code name} may hold a sub-menu: a menu at the top level ({@link #canHold}). */
    public boolean canHoldMenu(final String orgId, final String name) {
        return canHold(orgId, name) && rowOf(orgId, name).parent() == null;
    }

    /** Whether {@code row} may be hidden: every row but Admin. */
    public boolean canHide(final SitePage row) {
        return allows(row, BuiltIn::hideable);
    }

    /** Whether {@code row} takes a "who can see it": every row but Admin. */
    public boolean canRestrict(final SitePage row) {
        return allows(row, BuiltIn::restrictable);
    }

    /** Whether {@code row} takes a setting: any row of the organization's own, and a built-in its rule allows. */
    private static boolean allows(final SitePage row, final Predicate<BuiltIn> rule) {
        return row != null && (row.builtIn() == null || rule.test(row.builtIn()));
    }

    /**
     * Whether {@code row} may be removed at all: an organization's own page, link or menu, never a built-in row.
     * A menu must also be empty when it is ({@link #removeEntry} says so).
     */
    public boolean canRemove(final SitePage row) {
        return row != null && row.builtIn() == null && row.isKnown();
    }

    public boolean isBuiltIn(final SitePage row) {
        return row != null && row.builtIn() != null;
    }

    /** What {@code row} is, for the page to choose its markup: "page", "link", "menu", "builtin", or "". */
    public String kindOf(final SitePage row) {
        if (row == null || !row.isKnown()) {
            return "";
        }
        if (row.builtIn() != null) {
            return "builtin";
        }
        return row.isMenu() ? "menu" : row.isLink() ? "link" : "page";
    }

    /**
     * Where {@code row} leads, as the admin page links to it: a page's {@code /p/name}, a link's URL when it is
     * one a link may have ({@link SiteMenu#linkUrl}), else "".
     */
    public String addressOf(final SitePage row) {
        if (row == null || !row.isEntry()) {
            return "";
        }
        return row.isLink() ? SiteMenu.linkUrl(row.url()) : pageUrl(row.name());
    }

    /** Whether {@code row} is left out of the menu bar. */
    public boolean isHidden(final SitePage row) {
        return row != null && row.isHidden();
    }

    /** Whether {@code row} is open to fewer than everyone. */
    public boolean isRestricted(final SitePage row) {
        return row != null && row.who() != Access.EVERYONE;
    }

    /**
     * Who may see {@code row}, for its lock tag: "" for everyone, the privilege's own name for a row restricted
     * to one ({@link #privilegeLabel}), else the access in the admin page's words ({@link #accessLabel}).
     */
    public String restrictionLabel(final SitePage row) {
        if (!isRestricted(row)) {
            return "";
        }
        return row.who() == Access.PRIVILEGE && row.privilege() != null
                ? Text.get("feedback.sitePageCommands.access.privilegeNamed", privilegeLabel(row.privilege()))
                : accessLabel(row.access());
    }

    /** Whether {@code row} is a page set to send its readers elsewhere (wherever that leads). */
    public boolean isRedirecting(final SitePage row) {
        return row != null && row.isPage() && row.redirect() != null;
    }

    /** How {@code row} redirects, for the settings panel's choice: "none", "page" or "url". */
    public String redirectMode(final String orgId, final SitePage row) {
        if (!isRedirecting(row)) {
            return "none";
        }
        return SiteMenu.pageNameOf(row.redirect(), ownHost(orgId)) == null ? "url" : "page";
    }

    /** The page {@code row} of {@code orgId} is set to send its readers to, by name; "" when it names none. */
    public String redirectPage(final String orgId, final SitePage row) {
        final String name = isRedirecting(row) ? SiteMenu.pageNameOf(row.redirect(), ownHost(orgId)) : null;
        return name == null ? "" : name;
    }

    /**
     * Where {@code row} of {@code orgId} is set to send its readers, for its tag: the title of the page it names
     * (the bare name when that page is gone), or the address. "" for a row that does not redirect.
     */
    public String redirectLabel(final String orgId, final SitePage row) {
        if (!isRedirecting(row)) {
            return "";
        }
        final SitePage target = listedRow(adminTree(orgId), SiteMenu.pageNameOf(row.redirect(), ownHost(orgId)));
        return target == null ? row.redirect() : titleOf(target);
    }

    /**
     * Whether {@code row}'s redirect leads nowhere, so that its readers see the page's own content: its target
     * was removed or is no page, the redirects loop, or the address is not one a page may send readers to.
     */
    public boolean redirectBroken(final String orgId, final SitePage row) {
        return isRedirecting(row)
                && SiteMenu.resolveRedirect(adminTree(orgId), row, hop -> true, ownHost(orgId)).isEmpty();
    }

    /**
     * The pages the page called {@code name} may be sent to: the organization's other pages the caller may
     * manage, but for any that would send its readers back ({@link #setRedirect} refuses those).
     */
    public List<SitePage> redirectPages(final String orgId, final String name) {
        final List<SitePage> rows = adminTree(orgId);
        final String from = Util.trimToNull(name);
        return rows.stream().filter(row -> row.isPage() && listed(row))
                .filter(row -> !SiteMenu.wouldLoop(rows, from, row.name(), ownHost(orgId))).toList();
    }

    /**
     * What a built-in row shows by itself, in a sentence, for the rows whose items are not the organization's to
     * list: Trips, Admin, Donate and Make Payment. "" for any other row.
     */
    public String builtInSummary(final String orgId, final SitePage node) {
        final BuiltIn fixed = node == null ? null : node.builtIn();
        if (fixed == null) {
            return "";
        }
        return switch (fixed) {
            case TRIPS -> Text.get(tripsInMenu(orgId) ? "feedback.sitePageCommands.summary.trips"
                    : "feedback.sitePageCommands.summary.tripsNever");
            case ADMIN -> Text.get("feedback.sitePageCommands.summary.admin");
            case DONATE -> Text.get(donateUrl(orgId) == null ? "feedback.sitePageCommands.summary.donateUnset"
                    : "feedback.sitePageCommands.summary.donate");
            case PAY -> Text.get(paymentInHelp(orgId) ? "feedback.sitePageCommands.summary.pay"
                    : "feedback.sitePageCommands.summary.payNever");
            case STORE -> Text.get(storeInMenu(orgId) ? "feedback.sitePageCommands.summary.store"
                    : "feedback.sitePageCommands.summary.storeClosed");
            case HOME, ABOUT, HELP -> "";
        };
    }

    /**
     * Whether {@code orgId}'s menu lists {@code row} for the caller: the question the site's own menu asks of
     * every row it draws ({@link #getMenuTop}, {@link #menuChildren}), asked here for the admin page's replica,
     * so that the replica never draws as live a row the menu leaves out. It is asked of the row alone: a row
     * inside a menu that is left out leaves with it.
     */
    public boolean inMenu(final String orgId, final SitePage row) {
        final List<SitePage> rows = adminTree(orgId);
        return row != null && listedRow(rows, row.name()) != null && shown(orgId, rows, row);
    }

    /**
     * Why {@code orgId}'s menu leaves out {@code row} although nobody hid it, in a sentence for the replica; ""
     * for a row the menu lists ({@link #inMenu}), and for a hidden one, which is tagged as that. A built-in row
     * says it in its own summary ({@link #builtInSummary}); a menu is left out while it has nothing to show.
     */
    public String absentReason(final String orgId, final SitePage row) {
        if (row == null || row.isHidden() || inMenu(orgId, row)) {
            return "";
        }
        final String summary = builtInSummary(orgId, row);
        if (!summary.isEmpty()) {
            return summary;
        }
        return Text.get(SiteMenu.holdsRows(row) ? "feedback.sitePageCommands.absent.empty"
                : "feedback.sitePageCommands.absent.other");
    }

    /**
     * How many pages and links {@code orgId}'s site has that the caller may manage: the hub card's number. Read
     * from the page list ({@link #pagesOf}), not the admin tree, because the hub also shows it to people who
     * hold one of the organization's privileges without being its admin.
     */
    public int entryCount(final String orgId) {
        return (int) pagesOf(orgId).stream().filter(this::mayManage).count();
    }

    /**
     * The menus the row called {@code name} may be moved into, for "Move to": every menu the caller's tree shows
     * that may hold it ({@link SiteMenu#mayHold}), but the one it is in, in menu order (a sub-menu right
     * after the menu holding it). The top level is not a row:
     * {@link #canMoveToTop} answers for it.
     */
    public List<SitePage> moveTargets(final String orgId, final String name) {
        final List<SitePage> rows = adminTree(orgId);
        final SitePage row = listedRow(rows, name);
        if (row == null) {
            return List.of();
        }
        // In menu order, each top-level menu followed by its sub-menus, whatever order the list holds them in.
        return SiteMenu.top(rows).stream()
                .flatMap(top -> Stream.concat(Stream.of(top), SiteMenu.childrenOf(rows, top.name()).stream()))
                .filter(menu -> inTree(rows, menu) && !menu.name().equals(row.parent()))
                .filter(menu -> SiteMenu.mayHold(rows, menu.name(), row)).toList();
    }

    /** Whether the row called {@code name} sits in a menu and may be moved out to the top level. */
    public boolean canMoveToTop(final String orgId, final String name) {
        final List<SitePage> rows = adminTree(orgId);
        final SitePage row = listedRow(rows, name);
        return row != null && row.parent() != null && SiteMenu.mayHold(rows, null, row);
    }

    /**
     * Why the row called {@code name} may not be moved into the menu called {@code parentName} (null or blank
     * for the top level), in the admin's words; "" when it may. What {@link #moveTo} refuses with.
     */
    public String moveRefusal(final String orgId, final String name, final String parentName) {
        final List<SitePage> rows = adminTree(orgId);
        final SitePage row = listedRow(rows, name);
        return row == null ? Text.get("feedback.sitePageCommands.pageGone")
                : moveRefusal(rows, row, Util.trimToNull(parentName));
    }

    private String moveRefusal(final List<SitePage> rows, final SitePage row, final String parent) {
        final SitePage menu = parent == null ? null : SiteMenu.find(rows, parent);
        // A menu the caller's tree does not show (a site admins' one, or one inside it) is, to them, no menu
        // at all.
        final SiteMenu.Misfit misfit = menu != null && !inTree(rows, menu) ? SiteMenu.Misfit.NO_SUCH_MENU
                : SiteMenu.misfit(rows, parent, row);
        if (misfit == null) {
            return "";
        }
        return switch (misfit) {
            case FIXED -> Text.get("feedback.sitePageCommands.moveFixed", titleOf(row));
            case NO_SUCH_MENU -> Text.get("feedback.sitePageCommands.pageGone");
            case CANNOT_HOLD -> Text.get("feedback.sitePageCommands.moveCannotHold", titleOf(menu));
            case INTO_ITSELF -> Text.get("feedback.sitePageCommands.moveIntoItself");
            case MENU_TOO_DEEP -> Text.get("feedback.sitePageCommands.moveMenuDepth");
            case TOO_DEEP -> Text.get("feedback.sitePageCommands.moveTooDeep");
        };
    }

    /** Whether {@link #moveBy} would move the row called {@code name}: it is not at that end of its menu. */
    public boolean canMoveBy(final String orgId, final String name, final int delta) {
        final List<SitePage> rows = adminTree(orgId);
        final SitePage row = listedRow(rows, name);
        return row != null && !onShelf(rows, row) && stepTo(stepSiblings(rows, row), row, delta) >= 0;
    }

    /**
     * The rows a step of {@code row} counts: the rows of its menu that the caller's tree lists, as the admin
     * page draws them. At the top level that is the bar, without the hidden pages and links, which wait on the
     * shelf ({@link #barOf}): stepping "past" one of those would be a save and an audit line for a move nobody
     * sees.
     */
    private List<SitePage> stepSiblings(final List<SitePage> rows, final SitePage row) {
        final List<SitePage> siblings = listedIn(rows, row.parent());
        return row.parent() == null ? siblings.stream().filter(sibling -> !isShelved(sibling)).toList() : siblings;
    }

    /**
     * Where among its {@code siblings} a step of {@code delta} (earlier below 0, later above) lands {@code row};
     * -1 when it would not move: no step, or the end of its menu.
     */
    private static int stepTo(final List<SitePage> siblings, final SitePage row, final int delta) {
        final int to = siblings.indexOf(row) + Integer.signum(delta);
        return delta == 0 || to >= siblings.size() ? -1 : to;
    }

    /** Where {@code row} of {@code orgId} sits, for a list of menus: "About" or "About > Guides". */
    public String pathLabel(final String orgId, final SitePage row) {
        if (row == null) {
            return "";
        }
        final SitePage parent = listedRow(adminTree(orgId), row.parent());
        return parent == null ? titleOf(row) : titleOf(parent) + " > " + titleOf(row);
    }

    // ------------------------------------------------------------------ reads: the live menu

    /**
     * The current org site's menu bar, in order, as THIS reader sees it (empty off an org site): each top-level
     * row that is not hidden and that the reader may see ({@link #canView}), with these rules on top. A menu
     * (About, Help or a custom one) is listed only when it has something to show ({@link #menuChildren}), so a
     * hidden or restricted menu takes everything inside it out of the bar. Trips is left out on the product's
     * own site, which lists no trips. A page that redirects is listed only when the reader may also see the page
     * it ends at, and links straight there ({@link #hrefOf}). Admin is always listed: its own items decide,
     * per reader, whether it shows.
     */
    public List<SitePage> getMenuTop() {
        final SiteContext site = SiteContext.current();
        if (!site.isOrg()) {
            return List.of();
        }
        return menuOf(site.orgId().getValue(), null);
    }

    /**
     * The rows the current org site's menu shows this reader inside {@code node}, in order: {@link #getMenuTop}'s
     * rules one level down. Donate is listed only when the organization has a donate link, and Make Payment only
     * where the site takes payments ({@link #paymentInHelp}), the rules they always had. Empty for no node, and
     * for a row that holds none.
     */
    public List<SitePage> menuChildren(final SitePage node) {
        final SiteContext site = SiteContext.current();
        if (node == null || !site.isOrg()) {
            return List.of();
        }
        return menuOf(site.orgId().getValue(), node.name());
    }

    /**
     * The rows {@code orgId}'s menu shows this reader inside {@code parent} (null for the bar), worked out once
     * per request. The menu template asks for the same list for every attribute of every entry it draws (its
     * loop variable is the list re-read by index), and each answer reads the organization, its tree and the
     * reader's access to every row. One request has one reader, and a write of the tree made through this bean
     * forgets the answers ({@link #wrote}). The menu bar itself is built before any command runs, so it shows
     * a change only on the next page load.
     */
    private List<SitePage> menuOf(final String orgId, final String parent) {
        // One map per organization under one key (the menus by name), so a write forgets them all at once; a
        // map nobody keeps when there is no request.
        final Map<String, List<SitePage>> menus = RequestMemo.get(MENU_MEMO + orgId, HashMap::new);
        return menus.computeIfAbsent(parent == null ? "" : parent, key -> shownIn(orgId, tree(orgId), parent));
    }

    private List<SitePage> shownIn(final String orgId, final List<SitePage> rows, final String parent) {
        return SiteMenu.childrenOf(rows, parent).stream().filter(row -> shown(orgId, rows, row)).toList();
    }

    private boolean shown(final String orgId, final List<SitePage> rows, final SitePage row) {
        if (row.isHidden() || !row.isKnown() || !canView(orgId, row)) {
            return false;
        }
        final BuiltIn fixed = row.builtIn();
        if (fixed != null) {
            return builtInShown(orgId, rows, fixed);
        }
        if (row.isMenu()) {
            return !shownIn(orgId, rows, row.name()).isEmpty();
        }
        if (row.isLink()) {
            // A stored address no link may have (a script's, a restore's) is no entry: it would lead nowhere.
            return !SiteMenu.linkUrl(row.url()).isEmpty();
        }
        // The page a redirect ends at applies its own access when the reader arrives: no link to a refusal.
        return readerRedirect(orgId, rows, row).filter(SiteMenu.Target::isPage)
                .map(target -> canView(orgId, target.page())).orElse(true);
    }

    private boolean builtInShown(final String orgId, final List<SitePage> rows, final BuiltIn fixed) {
        return switch (fixed) {
            case HOME, ADMIN -> true;
            case TRIPS -> tripsInMenu(orgId);
            case STORE -> storeInMenu(orgId);
            case ABOUT, HELP -> !shownIn(orgId, rows, fixed.id()).isEmpty();
            case DONATE -> donateUrl(orgId) != null;
            case PAY -> paymentInHelp(orgId);
        };
    }

    // ------------------------------------------------------------------ writes

    /**
     * Adds an editable page at the end of the menu called {@code parentName} (null or blank for the top level),
     * shown in the menu and open to everyone. {@code name} is its address and content key, fixed from now on.
     * The page gets one starter text block (unless content already sits under that key, which it then adopts
     * as-is, never overwriting it), so it is never blank.
     */
    public boolean addPageIn(final String orgId, final String title, final String name, final String parentName) {
        final String cleanName = newPageName(name);
        return cleanName != null && add(orgId, new SitePage(cleanName, title, null, null)
                .withParent(Util.trimToNull(parentName)), true);
    }

    /** {@code name} as a new page's address, lowercased; null (with a growl) for one no page may take. */
    private static String newPageName(final String name) {
        final String cleanName = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (!OrgPageBootstrap.isPageName(cleanName)) {
            PageFeedback.refuse(Text.get("feedback.sitePageCommands.invalidAddress"),
                    Text.get("feedback.sitePageCommands.addressShape"));
            return null;
        }
        if (OrgPageBootstrap.isReservedPageName(cleanName)) {
            // "pay" as well as "home": its content key is the organization's How to pay page, which the pay
            // page serves and seeds, so an Editable Page there would be a second door onto the same rows.
            PageFeedback.refuse(Text.get("feedback.sitePageCommands.addressTaken"),
                    Text.get("feedback.sitePageCommands.addressReserved"));
            return null;
        }
        return cleanName;
    }

    /**
     * An address for a new page titled {@code title} that {@code orgId}'s site does not use yet: the title in
     * lowercase letters, digits and hyphens, numbered when taken. A suggestion for the address field; the admin
     * may type another, and {@link #addPageIn} checks whatever arrives. "" for a caller who does not manage the
     * organization.
     */
    public String suggestName(final String orgId, final String title) {
        final String slug = (title == null ? "" : title).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^[^a-z]+|-+$", "");
        final String base = slug.isEmpty() ? "page" : slug.substring(0, Math.min(slug.length(), 36))
                .replaceAll("-+$", "");
        if (!OrgSaveScope.SITE_PAGES.allows(orgs, orgId)) {
            // Which addresses a site uses is its managers' to learn.
            return "";
        }
        final List<SitePage> rows = storedRows(orgId);
        String name = base;
        for (int n = 2; SiteMenu.find(rows, name) != null || OrgPageBootstrap.isReservedPageName(name); n++) {
            name = base + "-" + n;
        }
        return name;
    }

    /**
     * Adds a menu link to {@code url} (absolute http(s) or a site path such as {@code /pay}) at the end of the
     * menu called {@code parentName} (null or blank for the top level).
     */
    public boolean addLinkIn(final String orgId, final String title, final String url, final String parentName) {
        final String target = linkTarget(url);
        return target != null && add(orgId, new SitePage(SitePage.newLinkId(), title, target, null)
                .withParent(Util.trimToNull(parentName)), false);
    }

    /** {@code url} as a link's target; null (with a growl) for one a link may not have. */
    private static String linkTarget(final String url) {
        final String target = SiteMenu.linkUrl(url);
        if (target.isEmpty()) {
            PageFeedback.refuse(Text.get("feedback.sitePageCommands.invalidLink"),
                    Text.get("feedback.sitePageCommands.linkShape"));
            return null;
        }
        return target;
    }

    /**
     * Adds a custom menu at the end of the menu called {@code parentName} (null or blank for the top level; a
     * menu goes one level down at most). It shows in the menu bar once it holds something a reader may open.
     */
    public boolean addMenu(final String orgId, final String title, final String parentName) {
        return add(orgId, SitePage.menu(SitePage.newMenuId(), title).withParent(Util.trimToNull(parentName)),
                false);
    }

    /**
     * The name of the row this request just added ({@link #addPageIn}, {@link #addLinkIn}, {@link #addMenu}),
     * for the page to select it: a link and a menu get a generated name. "" when the request added none.
     */
    public String addedName() {
        final Map<String, Object> request = RequestMemo.facesRequestMap();
        return request != null && request.get(ADDED_NAME) instanceof String name ? name : "";
    }

    private static void rememberAdded(final String name) {
        RequestMemo.put(RequestMemo.facesRequestMap(), ADDED_NAME, name);
    }

    // ------------------------------------------------------------------ writes: the menu tree

    /**
     * THE move of the menu tree, behind a drag, Earlier/Later and "Move to": puts the row called {@code name}
     * into the menu called {@code parentName} (null or blank for the top level), right before that menu's row
     * {@code beforeName} (null or blank for its end). Refused, with the reason, where {@link SiteMenu#mayHold}
     * says the row may not sit ({@link #moveRefusal}). Only the position changes: a hidden row stays hidden
     * wherever it lands, and a shown one shown.
     */
    public boolean moveTo(final String orgId, final String name, final String parentName,
            final String beforeName) {
        final String parent = Util.trimToNull(parentName);
        final String before = Util.trimToNull(beforeName);
        return change(orgId, name, (rows, index) -> moved(rows, index, parent, before), "moved");
    }

    private boolean moved(final List<SitePage> rows, final int index, final String parent, final String before) {
        final SitePage row = rows.get(index);
        final String refusal = moveRefusal(rows, row, parent);
        if (!refusal.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.cannotMove"), refusal);
        }
        return SiteMenu.move(rows, index, parent, before) || PageFeedback.refuse(
                Text.get("feedback.sitePageCommands.cannotMove"), Text.get("feedback.sitePageCommands.pageGone"));
    }

    /**
     * Moves the row called {@code name} one place earlier ({@code delta} below 0) or later among the rows of its
     * own menu that the caller's tree shows. At either end it stays put (a success).
     */
    public boolean moveBy(final String orgId, final String name, final int delta) {
        return change(orgId, name, (rows, index) -> stepped(rows, index, delta),
                delta < 0 ? "moved earlier" : "moved later");
    }

    private boolean stepped(final List<SitePage> rows, final int index, final int delta) {
        final SitePage row = rows.get(index);
        final List<SitePage> siblings = stepSiblings(rows, row);
        // A row on the shelf has no place to step from: the shelf lists what is in no menu the caller sees, a
        // hidden page of the top level or a row inside a menu that is not theirs to arrange.
        final int to = onShelf(rows, row) ? -1 : stepTo(siblings, row, delta);
        if (to < 0) {
            return true;
        }
        // Earlier lands before the neighbor; later lands before the row after the neighbor, or at the end.
        final int before = delta < 0 ? to : to + 1;
        return SiteMenu.move(rows, index, row.parent(), before < siblings.size() ? siblings.get(before).name()
                : null);
    }

    /**
     * Sets the title of the row called {@code name} in the site's default language, at most {@value #MAX_TITLE}
     * characters. A title stored for that language from before it became the default is replaced with it, as
     * a title of the default language's own. A blank title is refused, except on a built-in row, which then shows the
     * application's own label again.
     */
    public boolean rename(final String orgId, final String name, final String title) {
        final String defaultTag = defaultTag(orgId);
        return change(orgId, name, (rows, index) -> renamed(rows, index, title, defaultTag), "renamed");
    }

    private static boolean renamed(final List<SitePage> rows, final int index, final String title,
            final String defaultTag) {
        final SitePage row = rows.get(index);
        final boolean restored = row.builtIn() != null && (title == null || title.isBlank());
        final String clean = restored ? null : cleanTitle(title);
        if (!restored && clean == null) {
            return false;
        }
        if (!Objects.equals(clean, row.title())) {
            final Map<String, String> titles = new LinkedHashMap<>(row.titles());
            titles.remove(defaultTag);
            rows.set(index, row.withTitle(clean).withTitles(titles));
        }
        return true;
    }

    /**
     * Sets the title of the row called {@code name} in one of the site's OTHER languages ({@link #otherLanguages};
     * the default language's is {@link #rename}); a blank title clears it, so readers of that language see the
     * row's own title.
     */
    public boolean setTitleIn(final String orgId, final String name, final String languageTag,
            final String title) {
        final String tag = Util.trimToNull(languageTag);
        if (otherLanguages(orgId).stream().noneMatch(language -> language.getTag().equals(tag))) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.titleNeeded"),
                    Text.get("feedback.sitePageCommands.languageNotOffered"));
        }
        final boolean cleared = title == null || title.isBlank();
        final String clean = cleared ? null : cleanTitle(title);
        return (cleared || clean != null) && change(orgId, name,
                (rows, index) -> titledIn(rows, index, tag, clean), "title in " + tag + " changed");
    }

    private static boolean titledIn(final List<SitePage> rows, final int index, final String tag,
            final String title) {
        final Map<String, String> titles = new LinkedHashMap<>(rows.get(index).titles());
        titles.remove(tag);
        if (title != null) {
            titles.put(tag, title);
        }
        rows.set(index, rows.get(index).withTitles(titles));
        return true;
    }

    /**
     * Leaves the row called {@code name} out of the menu bar, or puts it back. A hidden page is still served by
     * its address, and hiding a menu changes nothing about the pages inside it but that the menu bar no longer
     * lists them. Admin is never hidden: hiding it would hide the way back to this setting.
     */
    public boolean setHidden(final String orgId, final String name, final boolean hidden) {
        return change(orgId, name, (rows, index) -> hid(rows, index, hidden), hidden ? "hidden" : "shown");
    }

    private boolean hid(final List<SitePage> rows, final int index, final boolean hidden) {
        if (hidden && !canHide(rows.get(index))) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.cannotHide"),
                    Text.get("feedback.sitePageCommands.adminAlwaysShown"));
        }
        rows.set(index, rows.get(index).withHidden(hidden));
        return true;
    }

    /**
     * Sets who may see the row called {@code name}, a page, a link or a menu: an {@link Access} name (null or
     * blank for everyone; site admins only by a site admin) and, for {@link Access#PRIVILEGE}, the org-scoped
     * privilege base its readers must hold, one of {@link #privilegeChoices}. On a menu or a link it decides what
     * the menu bar lists and nothing more. Admin takes none: what it shows is already each reader's own.
     */
    public boolean setAccess(final String orgId, final String name, final String access, final String privilege) {
        if (!mayChoose(access)) {
            return false;
        }
        final Access level = Access.from(access);
        final String base = level == Access.PRIVILEGE ? Util.trimToNull(privilege) : null;
        final List<String> grantable = restrictablePrivileges(orgId);
        return change(orgId, name, (rows, index) -> gated(rows, index, level, base, grantable),
                "access changed");
    }

    private boolean gated(final List<SitePage> rows, final int index, final Access level, final String base,
            final List<String> grantable) {
        final SitePage row = rows.get(index);
        if (!canRestrict(row)) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.sitePageCommands.adminAlwaysOpen"));
        }
        // The row's own stored privilege stays choosable: re-saving a panel must not refuse what it showed.
        final boolean named = base != null && (grantable.contains(base) || base.equals(row.privilege()));
        if (level == Access.PRIVILEGE && !named) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.invalidPrivilege"),
                    Text.get("feedback.sitePageCommands.privilegeNeeded"));
        }
        rows.set(index, row.withAccess(level).withPrivilege(base));
        return true;
    }

    /**
     * Sends the readers of the PAGE called {@code name} somewhere else, keeping the page and its content:
     * {@code target} is blank (no redirect), the name of another page of the organization, or an address
     * ({@code https://...} or a path on the site). Refused for a page that would send its readers back to
     * itself, directly or through other pages, and for a target that leads nowhere.
     */
    public boolean setRedirect(final String orgId, final String name, final String target) {
        final String to = Util.trimToNull(target);
        final Predicate<String> own = ownHost(orgId);
        return change(orgId, name, (rows, index) -> redirected(rows, index, to, own), "redirect changed");
    }

    private boolean redirected(final List<SitePage> rows, final int index, final String target,
            final Predicate<String> own) {
        final SitePage row = rows.get(index);
        if (!row.isPage()) {
            return refuseKind("feedback.sitePageCommands.pagesOnly");
        }
        // A page of this site, however it is spelled (its name, /p/name, the old address, any of them behind
        // the site's own host), is stored by name:
        // the loop check and the reader's access are asked of pages, never of an address that happens to be one.
        final String page = SiteMenu.pageNameOf(target, own);
        final String to = page == null && target != null ? SiteMenu.linkUrl(target) : page;
        final String refusal = to == null ? null : redirectRefusal(rows, row, to, own);
        if (refusal != null) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.invalidRedirect"), Text.get(refusal));
        }
        rows.set(index, row.withRedirect(to));
        return true;
    }

    /** The message key of why {@code row} may not redirect to {@code to} (a page name or a checked URL), or null. */
    private String redirectRefusal(final List<SitePage> rows, final SitePage row, final String to,
            final Predicate<String> own) {
        if (to.isEmpty()) {
            return "feedback.sitePageCommands.redirectShape";
        }
        if (!OrgPageBootstrap.isPageName(to)) {
            return null;
        }
        final SitePage page = SiteMenu.find(rows, to);
        if (SiteMenu.wouldLoop(rows, row.name(), to, own)) {
            return "feedback.sitePageCommands.redirectLoop";
        }
        if (page == null || !page.isPage() || !mayManage(page)) {
            return "feedback.sitePageCommands.redirectUnknownPage";
        }
        return SiteMenu.resolveRedirect(rows, row.withRedirect(to), hop -> true, own).isPresent() ? null
                : "feedback.sitePageCommands.redirectNowhere";
    }

    /**
     * Sets whether the PAGE called {@code name} shows the sidebar: a {@link Sidebar} name, null or blank for the
     * organization's default. The page's own toolbar calls it; like every other row setting it is the site's
     * managers' ({@link OrgSaveScope#SITE_PAGES}).
     */
    public boolean setSidebar(final String orgId, final String name, final String choice) {
        final Sidebar side = Sidebar.from(choice);
        return change(orgId, name, (rows, index) -> sided(rows, index, side), "sidebar changed");
    }

    private static boolean sided(final List<SitePage> rows, final int index, final Sidebar side) {
        if (!rows.get(index).isPage()) {
            return refuseKind("feedback.sitePageCommands.pagesOnly");
        }
        rows.set(index, rows.get(index).withSidebar(side));
        return true;
    }

    /** Sets where the LINK called {@code name} leads: an absolute http(s) URL or a path on the site. */
    public boolean setLinkUrl(final String orgId, final String name, final String url) {
        final String target = linkTarget(url);
        return target != null && change(orgId, name, (rows, index) -> linked(rows, index, target),
                "link changed");
    }

    private static boolean linked(final List<SitePage> rows, final int index, final String target) {
        if (!rows.get(index).isLink()) {
            return refuseKind("feedback.sitePageCommands.linksOnly");
        }
        rows.set(index, rows.get(index).withDetails(rows.get(index).title(), target, rows.get(index).where()));
        return true;
    }

    private static boolean refuseKind(final String detailKey) {
        return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"), Text.get(detailKey));
    }

    /**
     * Removes the row called {@code name}: a page, a link, or a custom menu that holds nothing. A built-in row
     * is never removed (it can be hidden), and a menu is emptied first, so nothing inside one is ever deleted by
     * a click on the menu. A page that redirects to a removed page is left as it is: it shows its own content
     * again.
     *
     * <p>A PAGE goes with its content (every section and every container's children), which is what the
     * confirmation says. Managing the list (an Org Editor) is all it takes; each deleted row is audited
     * on its own ({@link ContentCommands#deleteWithChildren}). The org row is saved first: a content delete
     * that then fails leaves orphaned rows nobody can reach, never a menu entry pointing at a half-deleted page.
     */
    public boolean removeEntry(final String orgId, final String name) {
        final SitePage[] removed = new SitePage[1];
        final boolean saved = change(orgId, name, (pages, index) -> removeInto(pages, index, removed), "deleted");
        if (!saved || !removed[0].isPage()) {
            return saved;
        }
        // Its language versions go with it: left behind, a new page of the same name would serve the deleted
        // page's Spanish (PageVersions.resolve picks any version that has rows).
        final String key = OrgPageBootstrap.pageKey(Organization.Id.from(orgId.trim()), removed[0].name());
        boolean all = deleteContent(key);
        for (final Language language : Language.values()) {
            all &= deleteContent(PageVersions.keyFor(key, language));
        }
        return all;
    }

    /**
     * Seeds the org site's starter Editable Pages ({@link OrgPageBootstrap#starterPages()}) ONCE: on the subdomain's
     * first assignment ({@code OrgCommands.saveOrgEdits}, beside {@code ensureHomePage}) and for the local
     * fixture's sites; {@code scripts/seed-starter-site-pages.py} in the private repo does the same for sites hosted
     * before starters existed. Each starter the list lacks is appended and gets its starter content only when nothing
     * is stored under its key yet, so rows already there (a hand-built board) are adopted as-is; a starter whose name
     * the list already has is left alone. An appended starter's entry carries its menu title in every starter language,
     * the site's default one as its {@code title}; its content is English only. The org row records the seeding, so a
     * starter page deleted later never comes back. The platform org's site is the product's own, whose Editable Pages
     * are the marketing pages ({@code MarketingPageBootstrap.sitePages()}, installed by the private repo's
     * {@code update-marketing-site} script) rather than an About Us and a Board, so it gets only the starters meant
     * for every site ({@code everySite}: the metrics dashboard).
     *
     * @return whether the org now has (or already had) its starters; false without a subdomain, for a caller who
     *         may not manage the org, or when a save failed (with a growl)
     */
    public boolean ensureStarterPages(final String orgId) {
        final Organization fresh = orgs.freshOrg(orgId);
        if (fresh == null || fresh.getSlug() == null || fresh.getSlug().isBlank()) {
            return false;
        }
        if (fresh.getSitePagesSeededAt() != null) {
            return true;
        }
        if (!OrgSaveScope.SITE_PAGES.allows(orgs, orgId)) {
            return false;
        }
        final List<String> added = addStarters(fresh);
        if (added == null) {
            return false;
        }
        fresh.setSitePagesSeededAt(LocalDateTime.now());
        return stored(fresh, "Starter Editable Pages seeded for the site '" + fresh.getSlug() + "': "
                + (added.isEmpty() ? "none added" : String.join(", ", added)));
    }

    // ------------------------------------------------------------------ internals

    /** One edit of a fresh copy of the entry list; false (already growled) leaves the org untouched. */
    @FunctionalInterface
    interface Edit {
        boolean apply(List<SitePage> pages, int index);
    }

    private boolean removeInto(final List<SitePage> pages, final int index, final SitePage[] removed) {
        final SitePage row = pages.get(index);
        if (row.builtIn() != null) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.cannotRemove"),
                    Text.get("feedback.sitePageCommands.removeBuiltIn"));
        }
        final List<SitePage> inside = SiteMenu.childrenOf(pages, row.name());
        if (!inside.isEmpty()) {
            // A menu that looks empty to the caller holds only rows that are not theirs to see or move.
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.cannotRemove"),
                    Text.get(inside.stream().anyMatch(this::listed) ? "feedback.sitePageCommands.removeNotEmpty"
                            : "feedback.sitePageCommands.removeHoldsUnlisted"));
        }
        removed[0] = pages.remove(index);
        return true;
    }

    /**
     * Adds {@code entry}, which already says where it goes (its parent, its hiding), at the end of that menu. The
     * list it joins is read as the tree and stored as one, so an organization's first added row also stores its
     * built-in rows.
     */
    private boolean add(final String orgId, final SitePage entry, final boolean seed) {
        final String cleanTitle = cleanTitle(entry.title());
        final Organization fresh = editable(orgId);
        if (cleanTitle == null || fresh == null) {
            return false;
        }
        final List<SitePage> pages = new ArrayList<>(SiteMenu.normalize(entries(fresh)));
        if (isFull(pages, entry)) {
            return false;
        }
        final SitePage clash = SiteMenu.find(pages, entry.name());
        if (clash != null) {
            // No link to an entry the caller's list does not show (the site admins' metrics page): it would only
            // open a refusal.
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.addressTaken"), mayManage(clash)
                    ? Text.get("feedback.sitePageCommands.addressInUse", SitePage.pathOf(entry.name()))
                    : Text.get("feedback.sitePageCommands.addressHeld"));
        }
        final String refusal = moveRefusal(pages, entry, entry.parent());
        if (!refusal.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.cannotAdd"), refusal);
        }
        pages.add(SiteMenu.newRowIndex(pages, entry.parent()), entry.withTitle(cleanTitle));
        fresh.setSitePages(SiteMenu.stored(pages));
        if (!stored(fresh, auditKind(entry) + cleanTitle + "' (" + entry.name() + ") added"
                + (entry.parent() == null ? "" : " to " + entry.parent()))) {
            return false;
        }
        rememberAdded(entry.name());
        if (seed && !seedStarterText(OrgPageBootstrap.pageKey(fresh.getId(), entry.name()))) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.addedWithoutContent"),
                    Text.get("feedback.sitePageCommands.addedWithoutContentDetail"));
        }
        PageFeedback.info(Text.get("feedback.sitePageCommands.added", cleanTitle));
        return true;
    }

    /** Whether {@code pages} has no room for {@code entry} (growled): the pages and links, or the custom menus. */
    private static boolean isFull(final List<SitePage> pages, final SitePage entry) {
        if (entry.isMenu() && pages.stream().filter(SitePage::isMenu).count() >= MAX_MENUS) {
            return !PageFeedback.refuse(Text.get("feedback.sitePageCommands.tooManyMenus"),
                    Text.get("feedback.sitePageCommands.tooManyMenusDetail", MAX_MENUS));
        }
        if (entry.isEntry() && pages.stream().filter(SitePage::isEntry).count() >= MAX_PAGES) {
            return !PageFeedback.refuse(Text.get("feedback.sitePageCommands.tooManyPages"),
                    Text.get("feedback.sitePageCommands.tooManyPagesDetail", MAX_PAGES));
        }
        return false;
    }

    /** How an audit line starts for {@code row}, up to its title's opening quote. */
    private static String auditKind(final SitePage row) {
        if (row.isLink()) {
            return "Menu link '";
        }
        return row.isPage() ? "Editable page '" : "Menu '";
    }

    /**
     * The one write path: a fresh copy of the organization the caller may manage, its list read as the tree
     * ({@link SiteMenu#normalize}), the row called {@code name} checked (a row of a kind this build does not
     * know is, to every command, no row), the edit applied, the tree stored ({@link SiteMenu#stored}) and the
     * change audited.
     */
    private boolean change(final String orgId, final String name, final Edit edit, final String what) {
        final Organization fresh = editable(orgId);
        if (fresh == null) {
            return false;
        }
        final List<SitePage> pages = new ArrayList<>(SiteMenu.normalize(entries(fresh)));
        final int index = SiteMenu.indexOf(pages, Util.trimToNull(name));
        if (index < 0 || !pages.get(index).isKnown()) {
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.unknownPage"),
                    Text.get("feedback.sitePageCommands.pageGone"));
        }
        final SitePage before = pages.get(index);
        if (!mayManage(before)) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.sitePageCommands.siteAdminsOnly"));
        }
        final List<SitePage> asRead = List.copyOf(pages);
        if (!edit.apply(pages, index)) {
            return false;
        }
        if (pages.equals(asRead)) {
            // Nothing changed (a step at the end of a menu, a row dropped where it was, a setting set to what
            // it is): no save, and no audit line saying something happened.
            return true;
        }
        fresh.setSitePages(SiteMenu.stored(pages));
        if (before.isPage() && SiteMenu.indexOf(pages, before.name()) < 0) {
            // A deleted page's stylesheet choice goes with it: a new page of the same name starts plain.
            dropStylesheet(fresh, before.name());
        }
        return stored(fresh, auditKind(before) + auditTitle(before) + "' (" + before.name() + ") " + what
                + changes(before, SiteMenu.find(pages, before.name())));
    }

    /**
     * Saves {@code fresh}, whose list a command just edited, and audits it with {@code auditLine}: the one end
     * of every write. False when somebody else's save won; this request's list is then forgotten, so the page
     * redrawn now shows theirs.
     */
    private boolean stored(final Organization fresh, final String auditLine) {
        if (!OrgSaveScope.SITE_PAGES.save(orgs, fresh)) {
            forget(fresh);
            return false;
        }
        wrote(fresh);
        orgs.audit(callerSource.get(), fresh, auditLine);
        return true;
    }

    /** The title an audit line names {@code row} by: its own, or a built-in's label when nobody renamed it. */
    private static String auditTitle(final SitePage row) {
        return row.title() != null || row.builtIn() == null ? row.title()
                : Text.forLocale(Locale.ENGLISH, row.builtIn().labelKey());
    }

    private static void dropStylesheet(final Organization org, final String name) {
        if (org.getPageStylesheets() != null && org.getPageStylesheets().containsKey(name)) {
            final Map<String, String> left = new LinkedHashMap<>(org.getPageStylesheets());
            left.remove(name);
            org.setPageStylesheets(left.isEmpty() ? null : left);
        }
    }

    /**
     * " (access EVERYONE -> ORG_ADMINS, sidebar DEFAULT -> HIDE)" when an edit changed who may see the row, its
     * sidebar, its title, where it sits, its hiding or its redirect, else "": the audit line must say which save
     * opened, closed or moved a page. Nothing for a row the edit removed ({@code now} is null).
     */
    private static String changes(final SitePage before, final SitePage now) {
        if (now == null) {
            return "";
        }
        final List<String> parts = new ArrayList<>();
        addChange(parts, "title", before.title(), now.title());
        addChange(parts, "access", gate(before), gate(now));
        addChange(parts, "sidebar", before.side(), now.side());
        addChange(parts, "menu", before.parent(), now.parent());
        addChange(parts, "hidden", before.isHidden(), now.isHidden());
        addChange(parts, "redirect", before.redirect(), now.redirect());
        addChange(parts, "link", before.url(), now.url());
        return parts.isEmpty() ? "" : " (" + String.join(", ", parts) + ")";
    }

    private static void addChange(final List<String> parts, final String what, final Object before,
            final Object now) {
        if (!Objects.equals(before, now)) {
            parts.add(what + " " + (before == null ? "none" : before) + " -> " + (now == null ? "none" : now));
        }
    }

    /** A row's access as an audit line names it, with the privilege it asks for. */
    private static String gate(final SitePage row) {
        return row.who() == Access.PRIVILEGE ? Access.PRIVILEGE + ":" + row.privilege() : row.who().name();
    }

    /**
     * Whether the caller may see and change {@code page} on the admin page: every row but one only site admins
     * may see (a page, and since the menu tree a link or a menu too), which only a site admin manages.
     */
    private boolean mayManage(final SitePage page) {
        return page.who() != Access.SITE_ADMINS || isSiteAdmin();
    }

    /** Whether {@code row} is a row of the caller's tree: one this build knows, that the caller may manage. */
    private boolean listed(final SitePage row) {
        return row.isKnown() && mayManage(row);
    }

    private List<SitePage> listedIn(final List<SitePage> rows, final String parent) {
        return SiteMenu.childrenOf(rows, parent).stream().filter(this::listed).toList();
    }

    /** The row of {@code rows} called {@code name} when the caller's tree lists it ({@link #listed}), or null. */
    private SitePage listedRow(final List<SitePage> rows, final String name) {
        final SitePage row = SiteMenu.find(rows, Util.trimToNull(name));
        return row != null && listed(row) ? row : null;
    }

    /**
     * {@link #tree} for the admin page's reads: the tree for a caller who may manage {@code orgId}, and no row
     * at all for anyone else. Those reads take whatever organization id they are handed, and titles, addresses
     * and who-can-see-it of a site's unlisted rows are its managers' to read. The menu a reader gets
     * ({@link #getMenuTop}) and the page host never come through here.
     *
     * <p>The Store row is a row of it only for an organization that has a store ({@link StoreAccess#isAvailable}):
     * the feature is a site administrator's to turn on, and until then the replica never names it.
     */
    private List<SitePage> adminTree(final String orgId) {
        if (!OrgSaveScope.SITE_PAGES.allows(orgs, orgId)) {
            return List.of();
        }
        final List<SitePage> rows = tree(orgId);
        return store.isAvailable(orgId) ? rows
                : rows.stream().filter(row -> row.builtIn() != BuiltIn.STORE).toList();
    }

    /**
     * {@code orgId}'s stored list read as the menu tree ({@link SiteMenu#normalize}); never null. Worked out
     * once per request, like the list it reads ({@link #storedRows}).
     */
    private List<SitePage> tree(final String orgId) {
        return RequestMemo.get(TREE_MEMO + orgId, () -> SiteMenu.normalize(storedRows(orgId)));
    }

    /**
     * {@code orgId}'s list as stored, read once per request: a page asks a dozen questions of it for every row
     * it draws. A write of this request replaces it with what the write stored ({@link #wrote}), so the page
     * drawn after a save shows the save, whatever the cache answers by then (a read right after a write can
     * be stale).
     */
    private List<SitePage> storedRows(final String orgId) {
        return RequestMemo.get(ROWS_MEMO + orgId, () -> entries(orgs.findOrganization(orgId)));
    }

    /**
     * {@code saved} was just stored by this request: what the request reads of it from now on is that list, and
     * every answer worked out from the list before is forgotten.
     */
    private static void wrote(final Organization saved) {
        forget(saved);
        RequestMemo.put(RequestMemo.facesRequestMap(), ROWS_MEMO + saved.getId().getValue(), entries(saved));
    }

    /** Drops everything this request worked out from {@code org}'s list, so the next question reads it anew. */
    private static void forget(final Organization org) {
        final Map<String, Object> request = RequestMemo.facesRequestMap();
        final String orgId = org.getId().getValue();
        RequestMemo.forget(request, ROWS_MEMO + orgId);
        RequestMemo.forget(request, TREE_MEMO + orgId);
        RequestMemo.forget(request, MENU_MEMO + orgId);
    }

    /** The tag of the site's default language: the one a row's own {@code title} is written in. */
    private String defaultTag(final String orgId) {
        return siteDefault(orgs.findOrganization(orgId)).getTag();
    }

    /**
     * Whether the caller may give a page {@code access}: anyone managing the list may, but site admins' only a site
     * admin.
     */
    private boolean mayChoose(final String access) {
        if (access == null || Access.from(access) != Access.SITE_ADMINS || isSiteAdmin()) {
            return true;
        }
        return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                Text.get("feedback.sitePageCommands.siteAdminsOnly"));
    }

    private boolean isSiteAdmin() {
        return callerSource.get().isSignedInSiteAdmin();
    }

    /** A fresh org the caller may manage, or null (with a growl). */
    private Organization editable(final String orgId) {
        if (!OrgSaveScope.SITE_PAGES.allows(orgs, orgId)) {
            PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.sitePageCommands.adminsOnly"));
            return null;
        }
        final Organization fresh = orgs.freshOrg(orgId);
        if (fresh == null) {
            PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgCommands.unknownOrg"));
        }
        return fresh;
    }

    /** The site's default language: the first it offers. */
    private static Language siteDefault(final Organization org) {
        return new ConfigCommands().siteLanguages(org).getFirst();
    }

    /**
     * Appends the starters {@code org}'s list lacks (their content first, only into an empty key) and answers
     * their names; null when a starter's content could not be saved (growled), leaving the list as it was. A
     * list no build with the tree saved stays in that shape (a starter's placement says where it goes, exactly
     * as before the tree); one that is the tree already gets each starter placed in it.
     */
    private static List<String> addStarters(final Organization org) {
        final boolean tree = SiteMenu.isTreeShaped(entries(org));
        final List<SitePage> pages = new ArrayList<>(tree ? SiteMenu.normalize(entries(org)) : entries(org));
        final List<String> added = new ArrayList<>();
        final Language siteDefault = siteDefault(org);
        for (final StarterPage starter : startersFor(org)) {
            final boolean wanted = SiteMenu.find(pages, starter.name()) == null
                    && pages.stream().filter(SitePage::isEntry).count() < MAX_PAGES;
            if (wanted && !seedStarter(org.getId(), starter)) {
                return null;
            }
            if (wanted) {
                final SitePage entry = starter.entry(siteDefault);
                pages.add(tree ? SiteMenu.at(entry, entry.where()) : entry);
                added.add(starter.name());
            }
        }
        if (tree) {
            org.setSitePages(SiteMenu.stored(pages));
        } else {
            org.setSitePages(pages.isEmpty() ? null : pages);
        }
        return added;
    }

    /**
     * The starters {@code org}'s site gets: every one, except that the product's own site (the platform org) gets
     * only those meant for every site ({@code everySite}, the metrics dashboard), never About Us or the Board.
     */
    static List<StarterPage> startersFor(final Organization org) {
        return OrgPageBootstrap.starterPages().stream().filter(starter -> starter.everySite() || !org.isPlatform())
                .toList();
    }

    private static boolean seedStarter(final Organization.Id orgId, final StarterPage starter) {
        final String key = OrgPageBootstrap.pageKey(orgId, starter.name());
        try {
            if (OrgCommands.seedIfEmpty(key, OrgPageBootstrap.starterRows(orgId, starter,
                    OrgCommands::currentTemplateVersion))) {
                return true;
            }
        } catch (final RuntimeException ex) {
            log.error("Unable to seed the starter Editable Page {}", key, ex);
        }
        return PageFeedback.refuse(Text.get("feedback.sitePageCommands.startersNotCreated"),
                Text.get("feedback.sitePageCommands.starterNotSaved", starter.title()));
    }

    private static String cleanTitle(final String title) {
        final String clean = title == null ? "" : title.trim();
        if (clean.isEmpty() || clean.length() > MAX_TITLE) {
            PageFeedback.refuse(Text.get("feedback.sitePageCommands.titleNeeded"),
                    Text.get("feedback.sitePageCommands.titleShape", MAX_TITLE));
            return null;
        }
        return clean;
    }

    /**
     * The one starter text block of a new page, written only when nothing is stored under {@code pageKey} yet.
     * Public for the local fixture, which seeds a page's row itself.
     */
    public static boolean seedStarterText(final String pageKey) {
        try {
            final int version = OrgCommands.currentTemplateVersion(StarterTemplates.TEXT_ONLY_ID);
            final Map<String, String> values = new HashMap<>(Map.of("body", STARTER_BODY));
            final ContentInstance row = new ContentInstance(UUID.randomUUID().toString(), pageKey, "Introduction",
                    StarterTemplates.TEXT_ONLY_ID, version, values, null, 0, 0, null, "site-pages");
            return OrgCommands.seedIfEmpty(pageKey, List.of(row));
        } catch (final RuntimeException ex) {
            log.error("Unable to seed Editable Page {}", pageKey, ex);
            return false;
        }
    }

    /** Deletes every section of a page through the content delete cascade, one audit line per row. */
    private boolean deleteContent(final String pageKey) {
        final Caller caller = callerSource.get();
        try {
            boolean all = true;
            for (final ContentInstance section : DAO.getInstance().getContentForSection(pageKey, Cached.NO)) {
                all &= ContentCommands.deleteWithChildren(caller, section);
            }
            return all || PageFeedback.refuse(Text.get("feedback.sitePageCommands.contentNotDeleted"),
                    Text.get("feedback.sitePageCommands.someSectionsLeft"));
        } catch (final RuntimeException ex) {
            log.error("Unable to delete the content of {}", pageKey, ex);
            return PageFeedback.refuse(Text.get("feedback.sitePageCommands.contentNotDeleted"),
                    Text.get("feedback.sitePageCommands.sectionsLeft"));
        }
    }

    private static List<SitePage> entries(final Organization org) {
        return org == null || org.getSitePages() == null ? List.of() : org.getSitePages();
    }
}
