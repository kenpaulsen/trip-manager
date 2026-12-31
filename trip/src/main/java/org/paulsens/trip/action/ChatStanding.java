package org.paulsens.trip.action;

import java.util.List;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Person;

/**
 * Whether a person takes part in a trip's chat in their OWN right: the part of {@code ChatCommands.isTripMember}
 * that looks only at the person. A place on the roster, anyone of their family on the roster, or (for someone not
 * yet moved into a family) a person they manage on it ({@link #throughPeople}), or the trip's {@code tripView}
 * privilege.
 *
 * <p>Its own class because two callers must agree on it and one of them cannot use {@code isTripMember}: that
 * also lets a site admin in, by the role of whoever is SIGNED IN, which is right for a request and wrong for
 * judging a third person. A person merge asks whether the one who stays belongs in a chat, while an administrator
 * is the caller, and {@code isTripMember} would say yes for anybody (review of the merge's chat rows, 2026-12-26).
 * {@code ChatCommands} is also at its length limit.
 */
final class ChatStanding {

    private ChatStanding() {
    }

    /**
     * @param roster the roster to judge by: the trip's own, or the trip's without someone who is about to leave
     *               it (a merge's duplicate), so that nobody stands on a place that is going away
     * @param id     who is asked about. Apart from {@code person}, because the people bean answers an unknown id
     *               with a blank person under a NEW id, and the roster and the privilege name the id asked for
     * @param person their family and the people they manage, as they are NOW; a caller that has changed them and
     *               not yet saved (a merge that just put the keeper in a family) passes its own object
     */
    static boolean own(final String tripId, final List<Person.Id> roster, final Person.Id id, final Person person) {
        if (tripId == null || roster == null || id == null) {
            return false;
        }
        // A Chat Moderator stands in the chat it moderates: it could configure and moderate a chat it could
        // neither read nor post in (2026-12-30).
        final PrivilegeCommands privileges = new PrivilegeCommands();
        return throughPeople(roster, id, person)
                || privileges.check(PrivilegeCommands.TRIP_VIEW, tripId, id)
                || privileges.check(PrivilegeCommands.CHAT_MGR, tripId, id);
    }

    /**
     * {@link #own} without the privilege: the roster, the family and the people managed. Apart because a privilege
     * is the one standing that does not always follow a person: a merge passes it on only for a site admin, so
     * for anyone else's merge the duplicate's {@code tripView} is known to stay behind ({@code PersonMergeItems}).
     */
    static boolean throughPeople(final List<Person.Id> roster, final Person.Id id, final Person person) {
        if (roster == null || id == null) {
            return false;
        }
        return roster.contains(id) || (person != null && (familyOn(roster, person)
                || person.getManagedUsers().stream().anyMatch(roster::contains)));
    }

    /**
     * Full family membership: ANYONE in a family with someone on the trip participates in its chat as themselves.
     * The family row is the source of truth; {@code managedUsers} above stays only for people not yet migrated
     * into a family.
     */
    private static boolean familyOn(final List<Person.Id> roster, final Person person) {
        if (person.getFamilyId() == null) {
            return false;
        }
        final Family family = DAO.getInstance().getFamily(person.getFamilyId(), Cached.NO).orElse(null);
        return family != null && family.getMemberIds().stream().anyMatch(roster::contains);
    }
}
