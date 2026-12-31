package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Trip;

/**
 * Who stops being able to use a privilege when an organization stops offering it ({@code docs/org-admin.md},
 * "What a grant does"): a grant the organization may not make is inert at once, for every holder, so the page
 * that unticks a box or turns an add-on off asks first and says who is affected. One wrong tick would otherwise
 * lock out, say, every Trip Manager of the organization without a word.
 *
 * <p>Read-only: it counts, the save is {@code OrgCommands.setGrantablePrivileges} / {@code OrgFeatures}.
 */
@Named("allowImpact")
@ApplicationScoped
public class AllowListImpact {

    /** More trips than any organization has: the count is of people, and must not stop at a page of trips. */
    private static final int EVERY_TRIP = 10_000;

    private final Supplier<Caller> callerSource;

    public AllowListImpact() {
        this(Caller::bound);
    }

    /** Test seam: the caller whose reach the organization's trips are listed with. */
    AllowListImpact(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
    }

    /**
     * The privileges that saving {@code ticked} as the allow-list would stop, each with how many people hold it:
     * "Trip Manager (4), People Admin (2)". Empty when nobody is affected: nothing changes for a base that was
     * not offered before, that stays ticked, or that nobody holds.
     */
    public String ofUnticking(final String orgId, final List<String> ticked) {
        final Organization org = orgOf(orgId);
        if (org == null || ticked == null) {
            return "";
        }
        final List<String> stopped = PrivilegeCommands.ALLOW_LIST_BASES.stream()
                .filter(base -> org.mayGrant(base) && !ticked.contains(base))
                .toList();
        final Map<String, Set<Person.Id>> onTrips = tripHolders(orgId, stopped);
        return stopped.stream()
                .map(base -> named(base, onTrips.containsKey(base) ? onTrips.get(base).size()
                        : new PrivilegeCommands().getPeopleWithPriv(List.of(base), orgId).size()))
                .filter(Objects::nonNull)
                .collect(Collectors.joining(", "));
    }

    /** Whether an answer of {@link #ofUnticking} or {@link #ofConferencesOff} names anybody. */
    public boolean any(final String named) {
        return named != null && !named.isBlank();
    }

    /** The Conference Creators of an organization whose Conferences add-on is on, as {@link #ofUnticking} words it. */
    public String ofConferencesOff(final String orgId) {
        final Organization org = orgOf(orgId);
        if (org == null || !org.hasFeature(Organization.FEATURE_CONFERENCES)) {
            return "";
        }
        return Objects.requireNonNullElse(
                named(PrivilegeCommands.ADD_CONFERENCE, new PrivilegeCommands()
                        .getPeopleWithPriv(List.of(PrivilegeCommands.ADD_CONFERENCE), orgId).size()), "");
    }

    private static String named(final String base, final int holders) {
        return holders == 0 ? null : new PrivilegeCommands().grantName(base) + " (" + holders + ")";
    }

    /**
     * For each stopped TRIP role, the different people holding it on any trip of the organization. Each trip's
     * role rows are read once, whatever the number of roles asked about; empty when no trip role is stopped.
     */
    private Map<String, Set<Person.Id>> tripHolders(final String orgId, final List<String> stopped) {
        final Map<String, Set<Person.Id>> holders = new HashMap<>();
        stopped.stream().filter(PrivilegeCommands.TRIP_SCOPED_BASES::contains)
                .forEach(base -> holders.put(base, new HashSet<>()));
        if (holders.isEmpty()) {
            return holders;
        }
        for (final Trip trip : new TripCommands(() -> new OrgCommands(callerSource), callerSource)
                .getTripsForOrg(orgId, EVERY_TRIP)) {
            for (final Privilege row : DAO.getInstance().getTripPrivileges(trip.getId(), Cached.YES)) {
                if (holders.containsKey(row.getName())) {
                    holders.get(row.getName()).addAll(row.getPeople());
                }
            }
        }
        return holders;
    }

    private static Organization orgOf(final String orgId) {
        try {
            return (orgId == null || orgId.isBlank()) ? null
                    : DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.NO).orElse(null);
        } catch (final IllegalArgumentException notAnId) {
            return null;
        }
    }
}
