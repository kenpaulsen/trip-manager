package org.paulsens.trip.action;

import java.util.function.Supplier;
import org.paulsens.trip.model.Person;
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
     * {@code trip.seesMemberPages} for one person: on the roster, or managing someone who is. Asked of the
     * signed-in person for the pages that admit by the VIEWER, and of {@link #subject} for the ones that resolve
     * the trip for the person they show.
     */
    boolean seesMemberPages(Trip trip, Person.Id person);

    /** {@code org.canManageOrg} for the trip's organization. */
    boolean managesOrg(String orgId);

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
        return new Live(callerSource);
    }

    /** Each answer from the bean that owns the rule. Built per request: the caller is resolved once. */
    final class Live implements TripNavReach {
        private final Supplier<Caller> callerSource;
        private final Caller caller;

        Live(final Supplier<Caller> callerSource) {
            this.callerSource = callerSource;
            this.caller = callerSource.get();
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
