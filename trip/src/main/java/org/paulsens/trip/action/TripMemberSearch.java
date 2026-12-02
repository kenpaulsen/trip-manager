package org.paulsens.trip.action;

import java.util.List;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;

/**
 * The ONE scoping rule of the trip editor's people pickers, Add Manager
 * ({@link OrgCommands#completeTripManagerCandidates}) and staff ({@link TripStaffCommands#complete}): the members of
 * the trip's organization and nobody else. With no
 * organization to scope to (none set, a blank id, or a row that did not resolve) only a site admin searches
 * everyone. Each caller makes its own gate first; this answers whom that caller's picker may offer.
 */
final class TripMemberSearch {

    /** Result cap, matching the people pickers' default. */
    static final int LIMIT = 25;

    private TripMemberSearch() {
    }

    /** The people {@code trip}'s picker offers for {@code query}, at most {@link #LIMIT}. */
    static List<Person> complete(final Trip trip, final String query, final OrgCommands orgs,
            final boolean siteAdmin) {
        final Organization owner = ownerOf(trip, orgs);
        if (owner == null) {
            return siteAdmin ? DAO.getInstance().searchPeople(query, LIMIT, Cached.NO) : List.of();
        }
        return PeoplePicker.pick(orgs.getMembers(owner), query, LIMIT);
    }

    /** The trip's organization, or null when it has none (null or blank) or its row does not resolve. */
    static Organization ownerOf(final Trip trip, final OrgCommands orgs) {
        final String orgId = trip.getOrgId();
        return (orgId == null || orgId.isBlank()) ? null : orgs.findOrganization(orgId);
    }
}
