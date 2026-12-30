package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.Value;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;

/**
 * The trip navigation ({@code #{tripNav}}): every page of one trip the signed-in person may open, in two groups,
 * for the side rail every trip page draws ({@code WEB-INF/tripShell.xhtml}).
 *
 * <p>It replaced the tab strip ({@code tripTabs.xhtml}), whose list was a build-time script on a
 * {@code p:selectOneButton}. The list is the same union the strip showed, plus the pages the strip never reached
 * (Overview, Photos, the two balances, Edit and Communications), and each entry still follows the rule its own
 * page admits by ({@link TripNavReach}), so the navigation never offers a page that would refuse. A person with
 * one entry sees one entry: an invited chat guest gets Chat and Photos, Check-in Staff get Check-in.
 *
 * <p>A separate class because {@code TripCommands} sits near the checkstyle size cap.
 */
@Named("tripNav")
@ApplicationScoped
public class TripNavCommands {

    /** A chat with messages this person has not read. */
    public static final String MARKER_UNREAD = "unread";
    /** A chat holding this person's unsent draft. */
    public static final String MARKER_DRAFT = "draft";

    /** The group of pages about the trip itself. */
    static final String GROUP_TRIP = "trip";
    /** The group of pages for running the trip. */
    static final String GROUP_MANAGE = "manage";

    /** The entries a phone's bottom bar shows; the rest sit under its More button. */
    private static final List<String> BAR_ORDER = List.of("overview", "itinerary", "chat", "people");
    private static final int BAR_SIZE = 4;
    private static final String MEMO_PREFIX = "tripNav:";
    private static final String MENU_MEMO_PREFIX = "tripNavMenu:";
    private static final String MEMBER_MEMO_PREFIX = "tripNavMember:";
    /** Set for the rest of a request once a trip's roles could not be read cheaply. */
    private static final String ROLES_UNREAD_MEMO = "tripNavRolesUnread";
    private static final String OVERVIEW_URL = "/trip/overview.jsf?trip=";
    private static final String PEOPLE_URL = "/trip/tripContacts.jsf?trip=";
    private static final Nav EMPTY = new Nav(List.of(), List.of(), List.of());

    private final Supplier<TripNavReach> reachSource;
    private final Supplier<Map<String, Object>> requestMap;

    public TripNavCommands() {
        this(() -> TripNavReach.forCaller(Caller::current), RequestMemo::facesRequestMap);
    }

    /** Test seam: the rules stood in for, and a request map for the per-request memo (null for none). */
    TripNavCommands(final Supplier<TripNavReach> reachSource, final Supplier<Map<String, Object>> requestMap) {
        this.reachSource = reachSource;
        this.requestMap = requestMap;
    }

    /**
     * The navigation for one trip. Empty for no trip and for a signed-out visitor, who is answered before any
     * other bean is asked (an anonymous Details view must read nothing and create no session).
     *
     * <p>Memoized for the request: the rail, the phone's bottom bar and its More sheet all draw from it.
     *
     * @param trip the trip the page shows
     * @param subjectParam the page's {@code ?id=}, so the person-scoped pages keep showing the same person
     */
    public Nav of(final Trip trip, final String subjectParam) {
        if (trip == null || trip.getId() == null) {
            return EMPTY;
        }
        final String subject = subjectParam == null || subjectParam.isBlank() ? "" : subjectParam;
        return RequestMemo.get(requestMap.get(), MEMO_PREFIX + trip.getId() + ':' + subject,
                () -> build(trip, subject));
    }

    /**
     * Where a trip opens for somebody who may see its member pages: the Overview. Everybody else is sent by the
     * caller's own rule (a visitor to the public Details page).
     */
    public String overviewUrl(final String tripId) {
        return OVERVIEW_URL + tripId;
    }

    /**
     * Where a trip opens once something else is finished with it (the editor's Save and Cancel): the first of its
     * Overview and its People page that THIS person's navigation lists, else its public Details page, which
     * refuses nobody. Chosen from the built navigation and never restated: a trip manager with no seat, no
     * {@code tripView} and no hold on the organization has neither member page, and was sent to People, which
     * answered "That trip is not available to you" after a save that had worked.
     */
    public String landingUrl(final Trip trip) {
        if (trip == null || trip.getId() == null) {
            return "/";
        }
        final Nav nav = of(trip, null);
        final Entry home = nav.find("overview") != null ? nav.find("overview") : nav.find("people");
        return home != null ? home.getUrl() : TripCommands.DETAIL_URL + trip.getId();
    }

    /**
     * Whether the Trips menu (and the trips list page) names this trip to the signed-in person: a trip shown to
     * the public, or one this person has a part in -- a site admin, somebody the member pages admit (on the
     * roster, or managing someone who is), an admin of the trip's OWN organization, or a member of that
     * organization holding any trip-scoped role on the trip ({@code PrivilegeCommands.TRIP_SCOPED_BASES}). An
     * organization-level grant alone (Payments Admin, Org Editor) is no part in a trip and lists nothing.
     *
     * <p>The menu's own script used to ask only "public, on the roster, or a site admin", so somebody running a
     * trip that is not public yet, and not on its roster, could not find it.
     *
     * <p>A role counts only for a MEMBER of the trip's current organization: nothing names one organization's
     * trip to a person who belongs only to another. A trip with no organization counts no role.
     *
     * <p>A rule about the VIEWER, asked on top of the site's rule and never in place of it: the lists the menu
     * walks ({@code trip.getMenuTrips}, {@code trip.getMenuOldTrips}) are already narrowed to the trips this site
     * may name at all, whoever is looking. A listing and nothing more: every page it leads to admits by its own
     * rule.
     */
    public boolean showsInMenu(final Trip trip) {
        if (trip == null || trip.getId() == null) {
            return false;
        }
        return Boolean.TRUE.equals(trip.getOpenToPublic()) || staffUrl(trip) != null;
    }

    /**
     * Where the Trips menu's entry for a trip leads: for somebody with a part in the trip, the first of its
     * Overview and its People page that admits them, else its Details page (a Check-in Staff member opens
     * neither, and Details refuses nobody); for everybody else, the trip's public address.
     */
    public String menuUrl(final Trip trip) {
        if (trip == null || trip.getId() == null) {
            return "/";
        }
        final String staffUrl = staffUrl(trip);
        return staffUrl != null ? staffUrl : reachSource.get().publicUrl(trip);
    }

    /**
     * Where the trip opens for somebody with a part in it, or null for everybody else (a visitor is answered
     * before any rule is asked). Memoized for the request: the menu asks twice per trip, and the trips list page
     * asks about the same trips again.
     */
    private String staffUrl(final Trip trip) {
        return RequestMemo.get(requestMap.get(), MENU_MEMO_PREFIX + trip.getId(),
                () -> staffUrl(trip, reachSource.get()));
    }

    /**
     * The menu is drawn on every page, for every trip it might list, so this asks the cheap rules first and
     * reads the trip's roles once ({@link #rolesFor}) only for somebody the roster does not settle. It does not
     * build the navigation ({@link #landingUrl} does, with its chat and ledger reads); the two cannot drift,
     * because both take the Overview's and the People page's admission from the same two methods.
     */
    private String staffUrl(final Trip trip, final TripNavReach reach) {
        if (reach.me() == null) {
            return null;
        }
        final String id = trip.getId();
        final boolean admin = reach.siteAdmin();
        final boolean seated = !admin && reach.seesMemberPages(trip, reach.me());
        final Set<String> roles = admin || seated ? Set.of() : rolesFor(trip, reach);
        final boolean viewer = admin || roles.contains(PrivilegeCommands.TRIP_VIEW);
        if (opensOverview(viewer, seated)) {
            return OVERVIEW_URL + id;
        }
        // Nobody on the roster reaches this line: the member pages admitted them above.
        if (opensPeople(viewer, reach.managesOrg(trip.getOrgId()), false)) {
            return PEOPLE_URL + id;
        }
        return roles.isEmpty() ? null : TripCommands.DETAIL_URL + id;
    }

    /**
     * The trip roles that count for the menu: none for the rest of a request once one trip's roles could not be
     * read cheaply ({@link TripNavReach#rolesOn}), and none for somebody who is not a member of the trip's current
     * organization (asked before the roles: it is the cheaper read, once per organization and request). With the
     * shared cache off, every read of a trip's roles is a scan of the whole privilege table, and a failing read
     * fails again for the next trip: a page that lists a hundred trips pays for one, then lists by roster and
     * organization. The flag is looked at FIRST, so no membership is read for an answer nobody will use.
     */
    private Set<String> rolesFor(final Trip trip, final TripNavReach reach) {
        final Map<String, Object> memo = requestMap.get();
        if ((memo != null && memo.containsKey(ROLES_UNREAD_MEMO)) || !memberOf(trip.getOrgId(), reach, memo)) {
            return Set.of();
        }
        final Optional<Set<String>> roles = reach.rolesOn(trip.getId());
        if (roles.isEmpty()) {
            RequestMemo.put(memo, ROLES_UNREAD_MEMO, Boolean.TRUE);
        }
        return roles.orElse(Set.of());
    }

    private static boolean memberOf(final String orgId, final TripNavReach reach, final Map<String, Object> memo) {
        return orgId != null && !orgId.isBlank()
                && RequestMemo.<Boolean>get(memo, MEMBER_MEMO_PREFIX + orgId, () -> reach.memberOf(orgId));
    }

    /** The Overview's admission: a trip viewer (a site admin is one), or whoever the member pages admit. */
    private static boolean opensOverview(final boolean viewer, final boolean seated) {
        return viewer || seated;
    }

    /**
     * The People page's own admission: the roster and whoever sees it by role. Narrower than the Overview's: a
     * parent who manages a traveler and is not on the roster is refused there.
     */
    private static boolean opensPeople(final boolean viewer, final boolean orgAdmin, final boolean onRoster) {
        return viewer || orgAdmin || onRoster;
    }

    /**
     * Where one of THIS person's entries leads, for a page that leaves through a command instead of the entry's
     * own link: the trip editor asks before unsaved changes are dropped, and its dialog's buttons then go where
     * the clicked entry would have. The browser posts only the entry's id, and only an entry of the built
     * navigation answers it, so nothing posted is ever a destination (no open redirect); an id that is not this
     * person's gets {@link #landingUrl}.
     */
    public String urlOf(final Trip trip, final String entryId) {
        final Entry entry = entryId == null ? null : of(trip, null).find(entryId);
        return entry != null ? entry.getUrl() : landingUrl(trip);
    }

    private Nav build(final Trip trip, final String subjectParam) {
        final TripNavReach reach = reachSource.get();
        if (reach.me() == null) {
            return EMPTY;
        }
        final List<Entry> tripPages = tripPages(trip, subjectParam, reach);
        final List<Entry> managePages = managePages(trip, reach);
        final List<Group> groups = groupsOf(tripPages, managePages);
        final List<Entry> bar = barOf(tripPages, managePages);
        return new Nav(groups, bar, groupsOf(without(tripPages, bar), without(managePages, bar)));
    }

    private List<Entry> tripPages(final Trip trip, final String subjectParam, final TripNavReach reach) {
        final String id = trip.getId();
        final String tripQuery = "?trip=" + id;
        final String personQuery = subjectParam.isEmpty() ? "" : "&id=" + subjectParam;
        final boolean viewer = reach.siteAdmin() || reach.holds(PrivilegeCommands.TRIP_VIEW, id);
        // The member pages' rule: on the roster, or managing someone who is. A family member whose own
        // registration was cancelled is NOT here (2026-10-28), and neither is an invited chat guest.
        final boolean seated = reach.seesMemberPages(trip, reach.me());
        final boolean member = opensOverview(viewer, seated);
        // An admin of the trip's organization: Details and People admit them with no seat or role on the trip.
        final boolean orgAdmin = reach.managesOrg(trip.getOrgId());
        final Person.Id subject = reach.subject(subjectParam);
        // The pages that show ONE person's own things (To-dos, Balance) refuse a viewer who neither is that person
        // nor acts for them, and a page's ?id= may name anybody: a fellow traveler's shared itinerary does. For
        // such a viewer those entries are asked of, and lead to, the person a link with no id opens.
        final boolean acts = subjectParam.isEmpty() || reach.actsFor(subject);
        final Person.Id todosOf = acts ? subject : reach.subject("");
        final boolean ledgers = acts || reach.opensLedger(id);
        final Person.Id balanceOf = ledgers ? subject : reach.subject("");
        final List<Entry> pages = new ArrayList<>();
        if (member) {
            // A compass, not a house: the house is the site's Home in the menu, and the two were being mixed up
            // (owner, 2026-12-28).
            pages.add(entry("overview", "chrome.menu.overview", "pi-compass", overviewUrl(id)));
        }
        if (member || orgAdmin) {
            pages.add(entry("details", "common.details", "pi-info-circle", "/trip/tripDetails.jsf" + tripQuery));
        }
        // Subject-aware: a parent viewing their child gets the Itinerary when the CHILD is on the trip.
        if (member && onRoster(trip, subject)) {
            pages.add(entry("itinerary", "common.itinerary", "pi-calendar",
                    "/trip/itinerary.jsf" + tripQuery + personQuery));
        }
        // Narrower than "member": a parent who manages a traveler and has no seat is refused there, so is not
        // offered it.
        if (opensPeople(viewer, orgAdmin, onRoster(trip, reach.me()))) {
            pages.add(entry("people", "common.people", "pi-users", PEOPLE_URL + id));
        }
        // The To-dos page resolves the trip for the person it SHOWS and counts no role but a site admin's: a
        // trip viewer with no seat is refused there, and so is a parent while the person shown is a family
        // member with no part in the trip.
        if (reach.siteAdmin() || reach.seesMemberPages(trip, todosOf)) {
            pages.add(entry("todos", "trip.shared.todos", "pi-check-square",
                    "/trip/todo.jsf" + tripQuery + (acts ? personQuery : "")));
        }
        // chatEnabled is opt-out: it reads true for every trip that predates the setting.
        if (trip.getChatEnabled() && (viewer || reach.chats(id))) {
            pages.add(new Entry("chat", "common.chat", "pi-comments", "/trip/chat.jsf" + tripQuery,
                    reach.chatMarker(id)));
        }
        // The album page's own admission: the roster and trip viewers, else a reader of the trip's chat.
        if (viewer || onRoster(trip, reach.me()) || reach.readsChat(id)) {
            pages.add(entry("photos", "common.photos", "pi-images", "/trip/tripMedia.jsf" + tripQuery));
        }
        // The Balance page's two checks with a trip named: the VIEWER may see the trip (a seat, a traveler they
        // manage, or the role that opens a traveler's ledger), and the person it SHOWS is on the trip's books.
        // Somebody who paid a deposit and then withdrew still has rows there, and no way to see the trip. The
        // entry says "My balance" only when it is the viewer's own.
        if ((seated || reach.opensLedger(id)) && reach.onLedger(trip, balanceOf)) {
            pages.add(entry("balance", reach.me().equals(balanceOf) ? "trip.nav.myBalance" : "common.balance",
                    "pi-wallet", "/trip/transactions.jsf" + tripQuery + (ledgers ? personQuery : "")));
        }
        return pages;
    }

    private List<Entry> managePages(final Trip trip, final TripNavReach reach) {
        final String id = trip.getId();
        final String tripQuery = "?trip=" + id;
        final boolean admin = reach.siteAdmin();
        final boolean manager = reach.holds(PrivilegeCommands.TRIP_MGR, id);
        final boolean money = reach.seesMoney(id);
        final boolean messages = reach.managesMessages(id);
        final List<Entry> pages = new ArrayList<>();
        if (admin || manager || reach.managesOrg(trip.getOrgId())) {
            pages.add(entry("edit", "common.editTrip", "pi-pencil", "/trip/edit.jsf?id=" + id));
        }
        if (admin || reach.holds(PrivilegeCommands.REGISTRATION_ADMIN, id)) {
            pages.add(entry("registrations", "common.registrations", "pi-id-card",
                    "/admin/tripRegistrations.jsf" + tripQuery));
        }
        if (reach.assignsRooms(id)) {
            pages.add(entry("lodging", "common.lodging", "pi-building", "/trip/lodging.jsf" + tripQuery));
        }
        if (money) {
            pages.add(entry("ledger", "trip.nav.tripBalance", "pi-dollar", "/trip/tripTransactions.jsf" + tripQuery));
        }
        if (messages) {
            pages.add(entry("communications", "reports.term.communications", "pi-envelope",
                    "/admin/reports/communications.jsf" + tripQuery));
        }
        // A conference's door. Check-in Staff may hold nothing else on the trip and get exactly this entry.
        if (trip.isConference() && reach.viewsCheckin(id)) {
            pages.add(entry("checkin", "common.checkIn", "pi-qrcode", "/admin/checkin.jsf" + tripQuery));
        }
        // The dashboard's own union: everybody with at least one card on it.
        if (admin || manager || money || messages || reach.holds(PrivilegeCommands.TRIP_VIEW, id)
                || reach.holds(PrivilegeCommands.TRIP_FIN_ADMIN, id)) {
            pages.add(entry("reports", "common.reports", "pi-chart-bar", "/admin/reports/index.jsf" + tripQuery));
        }
        return pages;
    }

    private static boolean onRoster(final Trip trip, final Person.Id person) {
        return person != null && trip.getPeople() != null && trip.getPeople().contains(person);
    }

    private static Entry entry(final String id, final String labelKey, final String icon, final String url) {
        return new Entry(id, labelKey, icon, url, null);
    }

    private static List<Group> groupsOf(final List<Entry> tripPages, final List<Entry> managePages) {
        final List<Group> groups = new ArrayList<>();
        if (!tripPages.isEmpty()) {
            groups.add(new Group(GROUP_TRIP, "common.trip", tripPages));
        }
        if (!managePages.isEmpty()) {
            groups.add(new Group(GROUP_MANAGE, "trip.nav.manageGroup", managePages));
        }
        return List.copyOf(groups);
    }

    /**
     * A phone's bottom bar: the four pages a traveler opens most, in a fixed order. Somebody who has fewer than
     * two of them (staff with no seat, a chat guest) gets their own first four instead, so the bar is never one
     * lonely button beside More.
     */
    private static List<Entry> barOf(final List<Entry> tripPages, final List<Entry> managePages) {
        final List<Entry> favored = BAR_ORDER.stream()
                .flatMap(id -> tripPages.stream().filter(page -> page.getId().equals(id)))
                .toList();
        if (favored.size() >= 2) {
            return favored;
        }
        final List<Entry> all = new ArrayList<>(tripPages);
        all.addAll(managePages);
        return List.copyOf(all.subList(0, Math.min(BAR_SIZE, all.size())));
    }

    private static List<Entry> without(final List<Entry> pages, final List<Entry> taken) {
        final Set<Entry> skip = Set.copyOf(taken);
        return pages.stream().filter(page -> !skip.contains(page)).toList();
    }

    /** One trip's navigation: the rail's groups, and the same entries split for a phone. */
    @Value
    public static class Nav {
        /** Every entry, grouped: the rail. */
        List<Group> groups;
        /** The phone's bottom bar. */
        List<Entry> bar;
        /** What the bottom bar leaves out, grouped: its More sheet. */
        List<Group> more;

        /** Nothing to draw: a signed-out visitor, or somebody with no page on this trip. */
        public boolean isEmpty() {
            return groups.isEmpty();
        }

        /** {@code !isEmpty()} under a name a page can read: {@code empty} is a reserved word in EL. */
        public boolean isShown() {
            return !groups.isEmpty();
        }

        /** The entry with this id, or null: lets a page ask whether the person may open another page. */
        public Entry find(final String id) {
            return groups.stream().flatMap(group -> group.getEntries().stream())
                    .filter(entry -> entry.getId().equals(id)).findFirst().orElse(null);
        }

        /** Whether the More sheet holds the page being shown, so the More button is the marked one. */
        public boolean moreHolds(final String id) {
            return more.stream().flatMap(group -> group.getEntries().stream())
                    .anyMatch(entry -> entry.getId().equals(id));
        }
    }

    /** A labelled run of entries. The label is a bundle key: the page resolves it in the reader's language. */
    @Value
    public static class Group {
        String id;
        String labelKey;
        List<Entry> entries;
    }

    /** One page of the trip. {@code marker} is {@link #MARKER_UNREAD}, {@link #MARKER_DRAFT} or null. */
    @Value
    public static class Entry {
        String id;
        String labelKey;
        String icon;
        String url;
        String marker;
    }
}
