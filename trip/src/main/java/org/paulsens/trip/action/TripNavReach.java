package org.paulsens.trip.action;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Trip;

/**
 * What the signed-in person may open on one trip, asked of each page's OWN rule. {@link TripNavCommands} lists a
 * page only when the rule that page admits by says yes, so the navigation cannot offer a page that would then
 * refuse. Nothing here restates a rule: every answer is a call to the bean that owns it.
 *
 * <p>An interface so the listing can be tested without a container: the production answers need a Faces request,
 * the privilege tables and the chat's membership rows.
 */
interface TripNavReach {

    /** The signed-in person, or null when nobody is signed in. */
    Person.Id me();

    boolean siteAdmin();

    /** The trip-scoped privilege, as {@code priv.check(name, tripId, userId)} answers on a page. */
    boolean holds(String privilege, String tripId);

    /**
     * Every trip-scoped role ({@code PrivilegeCommands.TRIP_SCOPED_BASES}) the signed-in person holds on this
     * trip, by base name; an empty set for none, for a visitor and for no trip. For the Trips menu, which asks it
     * of every trip it might list: ONE read of the trip's privilege rows that tolerates the near cache, where
     * {@link #holds} is a fresh read per role. A grant made through this server shows at once (a write drops the
     * near-cached rows); one made behind its back shows once the near cache has checked. The pages a listing
     * leads to still admit by their own fresh rules. A site admin's "everything" is not in it, as with
     * {@link #holds}.
     *
     * <p>An EMPTY OPTIONAL means the roles could not be read cheaply: the read failed, or the shared cache is off
     * or refusing writes, when every such read is a scan of the whole privilege table. The menu then asks no
     * more for the rest of the request ({@code TripNavCommands}), so a page costs at most one such read however
     * many trips it lists, and lists by roster and organization alone. A cache that was only cold is loaded by
     * the first read and answers normally.
     */
    Optional<Set<String>> rolesOn(String tripId);

    /**
     * Whether the signed-in person is a member of this organization. The menu counts a trip role only for a
     * member of the trip's CURRENT organization: nothing may name one organization's trip to a person who
     * belongs only to another. False for a visitor and for no organization. Tolerates the near cache, like
     * {@link #rolesOn}: it decides a listing, never an admission.
     */
    boolean memberOf(String orgId);

    /**
     * {@code trip.publicTripUrl} for the signed-in person (or a visitor): where the Trips menu sends somebody
     * with no part in running the trip.
     */
    String publicUrl(Trip trip);

    /**
     * {@code trip.seesMemberPages} for one person: on the roster, or managing someone who is. Asked of the
     * signed-in person for the pages that admit by the VIEWER, and of {@link #subject} for the ones that resolve
     * the trip for the person they show.
     */
    boolean seesMemberPages(Trip trip, Person.Id person);

    /** {@code org.canManageOrg} for the trip's organization: its admins open the editor for the Trip roles. */
    boolean managesOrg(String orgId);

    /**
     * Whether the trip editor opens for this person ({@link TripEditorDoor#mayOpen}): whoever owns one of its
     * rows. The default spells out the trip-scoped part for a reach with no caller; the live one asks the door.
     */
    default boolean opensEditor(final Trip trip) {
        return siteAdmin() || managesOrg(trip.getOrgId())
                || holds(PrivilegeCommands.TRIP_MGR, trip.getId())
                || holds(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId())
                || holds(PrivilegeCommands.CHAT_MGR, trip.getId());
    }

    /** The person the person-scoped pages show: an explicit {@code ?id=}, else the sticky selection, else me. */
    Person.Id subject(String idParam);

    /**
     * Whether the signed-in person may open another person's own pages: a site admin, the person themself, or
     * someone who manages them. The To-dos page's own refusal, and the Balance page's without a finance role.
     */
    boolean actsFor(Person.Id person);

    /** {@code chat.canParticipate}: the roster, families, admins and invite guests. */
    boolean chats(String tripId);

    /** {@code "unread"}, {@code "draft"} or null. Unread outranks a draft, as the old tab's label did. */
    String chatMarker(String tripId);

    /** {@code chatAlbum.readsChat}: the Photos page's admission for somebody who is not on the roster. */
    boolean readsChat(String tripId);

    /** {@code txCmds.onTripLedger} for the person the Balance page shows: on the roster or on the trip's books. */
    boolean onLedger(Trip trip, Person.Id person);

    /** {@code txCmds.opensTripLedger}: a site admin or this trip's Finance Viewer, who open a traveler's page. */
    boolean opensLedger(String tripId);

    /** {@code lodging.canAssignRooms}. */
    boolean assignsRooms(String tripId);

    /** {@code txCmds.seesMoney}: the money pages' rule. */
    boolean seesMoney(String tripId);

    /** {@code reminder.canManage}: the Communications page's rule. */
    boolean managesMessages(String tripId);

    /** {@code checkin.canViewCounts}. */
    boolean viewsCheckin(String tripId);

    /** The production answers, for the caller behind the current Faces request. */
    static TripNavReach forCaller(final Supplier<Caller> callerSource) {
        return new Live(callerSource, RoleRows.STORED);
    }

    /** Test seam: the production answers over role rows of the test's own (a failing read, a cache that is off). */
    static TripNavReach forCaller(final Supplier<Caller> callerSource, final RoleRows roleRows) {
        return new Live(callerSource, roleRows);
    }

    /** Where {@link #rolesOn} reads a trip's privilege rows, and whether that read came from the cache. */
    interface RoleRows {

        /** The store's own rows, tolerating the near cache. */
        RoleRows STORED = new RoleRows() {
            @Override
            public List<Privilege> of(final String tripId) {
                return DAO.getInstance().getTripPrivileges(tripId, Cached.YES);
            }

            @Override
            public boolean servedFromCache() {
                return DAO.getInstance().tripPrivilegesServedFromCache(Cached.YES);
            }
        };

        /** Every privilege row scoped to this trip. */
        List<Privilege> of(String tripId);

        /** Whether {@link #of} is answered from the cache and not by a scan of the whole table. */
        boolean servedFromCache();
    }

    /** Each answer from the bean that owns the rule. Built per request: the caller is resolved once. */
    @Slf4j
    final class Live implements TripNavReach {
        private final Supplier<Caller> callerSource;
        private final Caller caller;
        private final RoleRows roleRows;

        Live(final Supplier<Caller> callerSource, final RoleRows roleRows) {
            this.callerSource = callerSource;
            this.caller = callerSource.get();
            this.roleRows = roleRows;
        }

        @Override
        public Person.Id me() {
            return caller.personId();
        }

        @Override
        public boolean siteAdmin() {
            return caller.isSignedInSiteAdmin();
        }

        @Override
        public boolean holds(final String privilege, final String tripId) {
            // Not caller.has: that one answers yes to a site admin for everything, and a listing rule that
            // names a privilege means the privilege (the site admin has its own term in each rule).
            return caller.isAuthenticated() && new PrivilegeCommands().check(privilege, tripId, caller.personId());
        }

        @Override
        public boolean opensEditor(final Trip trip) {
            return TripEditorDoor.mayOpen(caller, trip);
        }

        @Override
        public Optional<Set<String>> rolesOn(final String tripId) {
            // A null scope would read the GLOBAL privileges: no trip, no roles.
            if (!caller.isAuthenticated() || tripId == null || tripId.isBlank()) {
                return Optional.of(Set.of());
            }
            try {
                final List<Privilege> rows = roleRows.of(tripId);
                // Asked AFTER the read: a cache that was only cold has just been loaded by it and says yes. One
                // that is off, or refusing writes, says no, and this read was a scan of the whole table.
                // In effect, as priv.check answers: an inert role lists nothing, a stronger one carries a weaker.
                return roleRows.servedFromCache()
                        ? Optional.of(PrivilegeRules.inEffect(heldAmong(rows), tripId)) : Optional.empty();
            } catch (final RuntimeException ex) {
                // The menu is on every page: a failed read lists less, it never breaks the page.
                log.error("Failed to read the roles held on a trip", ex);
                return Optional.empty();
            }
        }

        private Set<String> heldAmong(final List<Privilege> rows) {
            return rows.stream()
                    .filter(row -> PrivilegeCommands.TRIP_SCOPED_BASES.contains(row.getName()))
                    .filter(row -> row.getPeople().contains(caller.personId()))
                    .map(Privilege::getName)
                    .collect(Collectors.toUnmodifiableSet());
        }

        @Override
        public boolean memberOf(final String orgId) {
            if (!caller.isAuthenticated() || orgId == null || orgId.isBlank()) {
                return false;
            }
            try {
                return DAO.getInstance()
                        .getOrgMember(Organization.Id.from(orgId.trim()), caller.personId(), Cached.YES)
                        .isPresent();
            } catch (final RuntimeException ex) {
                log.error("Failed to read a membership for the Trips menu", ex);
                return false;
            }
        }

        @Override
        public String publicUrl(final Trip trip) {
            return new TripCommands().publicTripUrl(trip, caller.personId());
        }

        @Override
        public boolean seesMemberPages(final Trip trip, final Person.Id person) {
            return person != null && new TripCommands().seesMemberPages(trip, person);
        }

        @Override
        public boolean managesOrg(final String orgId) {
            return new OrgCommands(callerSource).canManageOrg(orgId);
        }

        @Override
        public Person.Id subject(final String idParam) {
            final Person subject = PersonCommands.getPersonCommands().getSubject(idParam);
            return subject == null ? null : subject.getId();
        }

        @Override
        public boolean actsFor(final Person.Id person) {
            final PersonCommands people = PersonCommands.getPersonCommands();
            return caller.isSignedInSiteAdmin()
                    || people.canAccessUserId(people.getPerson(caller.personId()), person);
        }

        @Override
        public boolean chats(final String tripId) {
            return ChatCommands.getChatCommands().canParticipate(tripId, caller.personId());
        }

        @Override
        public String chatMarker(final String tripId) {
            final ChatCommands chat = ChatCommands.getChatCommands();
            if (chat.hasUnread(tripId, caller.personId())) {
                return TripNavCommands.MARKER_UNREAD;
            }
            return chat.hasDraft(tripId, caller.personId()) ? TripNavCommands.MARKER_DRAFT : null;
        }

        @Override
        public boolean readsChat(final String tripId) {
            return new ChatAlbumAccess().readsChat(tripId, caller.personId());
        }

        @Override
        public boolean onLedger(final Trip trip, final Person.Id person) {
            return TripFinanceGate.onTripLedger(trip, person);
        }

        @Override
        public boolean opensLedger(final String tripId) {
            return TripFinanceGate.forCaller(callerSource).opensTripLedger(tripId);
        }

        @Override
        public boolean assignsRooms(final String tripId) {
            return new LodgingCommands(callerSource).canAssignRooms(tripId);
        }

        @Override
        public boolean seesMoney(final String tripId) {
            return TripFinanceGate.forCaller(callerSource).seesMoney(tripId);
        }

        @Override
        public boolean managesMessages(final String tripId) {
            return new ReminderCommands(callerSource).canManage(tripId);
        }

        @Override
        public boolean viewsCheckin(final String tripId) {
            return new CheckinCommands(callerSource).canViewCounts(tripId);
        }
    }
}
