package org.paulsens.trip.action;

import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;

/**
 * The organizations whose people data the signed-in viewer may see: THE rule for which of a person's trips the
 * admin people pages show (the People page's Trips column, Manage People, the admin person page's Registrations
 * and Trips). A site admin sees everything, rows with no organization included; anyone else only the
 * organizations they hold {@code peopleAdmin} in, and never a row with no organization. Being an organization's
 * admin reaches nothing here. A person's MONEY is a second reach, {@link #ofMoney}: the organizations the viewer
 * holds {@code viewFinances} in, so a People Admin reads no balance and an Org Finance Viewer no record.
 *
 * <p>Not {@code Person.orgIds}: membership is self-grantable (choosing a default organization in the app,
 * registering for one of its trips), so a people admin of one organization who joined another as a plain member
 * read that organization's trips and balances (owner decision 2026-11-14).
 *
 * <p>Built once per request: {@link #of} memoizes it in the Faces request map, keyed by the viewer, because the
 * People page asks for every row and each build walks every organization (60 rows on a platform of 100
 * organizations was 60 builds and about 6,000 lookups per render). Keyed by the viewer, not just the request, so
 * a View As switch mid-request never reads the other identity's reach. Off a Faces request (a unit test) it is
 * built per call.
 */
final class PeopleReach {

    private static final PeopleReach EVERYTHING = new PeopleReach(true, Set.of());
    static final String MEMO_PREFIX = "peopleReach:";
    static final String MONEY_MEMO_PREFIX = "moneyReach:";

    private final boolean everything;
    private final Set<String> orgIds;

    private PeopleReach(final boolean everything, final Set<String> orgIds) {
        this.everything = everything;
        this.orgIds = orgIds;
    }

    /** The reach of {@code org}'s caller: everything for a site admin, nothing for nobody. Memoized per request. */
    static PeopleReach of(final OrgCommands org) {
        final Caller caller = org.caller();
        if (caller.isSiteAdmin()) {
            return EVERYTHING;
        }
        return RequestMemo.get(MEMO_PREFIX + caller.personId(),
                () -> build(org, PrivilegeCommands.PEOPLE_ADMIN));
    }

    /**
     * The organizations whose members' ledger rows and balances {@code org}'s caller may read on the admin people
     * pages: everything for a site admin, else those they hold {@code viewFinances} in. Memoized per request.
     */
    static PeopleReach ofMoney(final OrgCommands org) {
        final Caller caller = org.caller();
        if (caller.isSiteAdmin()) {
            return EVERYTHING;
        }
        return RequestMemo.get(MONEY_MEMO_PREFIX + caller.personId(),
                () -> build(org, PrivilegeCommands.VIEW_FINANCES));
    }

    /**
     * Whether {@code org}'s caller is an admin of, and holds {@code peopleAdmin} in, every organization
     * {@code subject} belongs to: the part of the sign-in rule ({@code OrgCommands.canChangeSignInOf}) that
     * membership decides. Both, because a People Admin adds any account to the organization by its address and
     * a membership row does not say who made it: on People Admin alone, adding an account would be the way to
     * take it.
     */
    static boolean runsEveryOrgOf(final OrgCommands org, final Person subject) {
        final Caller caller = org.caller();
        return subject.getOrgIds().stream().map(Organization.Id::getValue)
                .allMatch(orgId -> caller.has(PrivilegeCommands.PEOPLE_ADMIN, orgId) && org.canManageOrg(orgId));
    }

    private static PeopleReach build(final OrgCommands org, final String base) {
        final Caller caller = org.caller();
        return new PeopleReach(false, org.getOrganizations().stream()
                .map(Organization::getId)
                .map(Organization.Id::getValue)
                .filter(orgId -> caller.isAuthenticated() && caller.has(base, orgId))
                .collect(Collectors.toUnmodifiableSet()));
    }

    /** A site admin's reach: every row, whatever its organization. */
    boolean isEverything() {
        return everything;
    }

    /** No organization at all: every filter answers empty. */
    boolean isNone() {
        return !everything && orgIds.isEmpty();
    }

    /** Whether a row of this organization is visible; a row with no organization is a site admin's only. */
    boolean admits(final String orgId) {
        return everything || (orgId != null && orgIds.contains(orgId));
    }

    /** The {@code rows} this reach admits, in their order, by the organization {@code orgOf} reads off each. */
    <T> List<T> filter(final List<T> rows, final Function<T, String> orgOf) {
        return everything ? rows : rows.stream().filter(row -> admits(orgOf.apply(row))).toList();
    }
}
