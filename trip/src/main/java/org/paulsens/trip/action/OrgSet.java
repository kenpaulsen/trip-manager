package org.paulsens.trip.action;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.PartnerPicks;
import org.paulsens.trip.site.SiteContext;

/**
 * The organizations a trip list may read, each one proven (owner, 2026-12-01: trips are listed by organization,
 * and a read across organizations names each one it needs, with the permission to). The only way to list trips is
 * {@code DAO.listTrips} / {@code DAO.listTripsForPerson}, and both take one of these, so no reader can forget the
 * organization: there is no site-wide list left to forget it on.
 *
 * <p>There is no public constructor. Only the factories below build one, and each checks the caller's authority
 * first; one that is refused answers {@link #none()}, an empty set that lists nothing. Narrowing an authorized set
 * ({@link #intersect}, {@link #filter}) or joining two ({@link #union}) needs no new check.
 */
public final class OrgSet {

    private static final OrgSet NONE = new OrgSet(Set.of());

    private final Set<String> ids;

    private OrgSet(final Set<String> ids) {
        this.ids = Set.copyOf(ids);
    }

    /** What the caller must hold in an organization for {@link #one}. */
    public enum Need {
        /**
         * The org's Trips page: its admins, its addTrip / addConference holders, its Payments Admins and its
         * Org Finance Viewers ({@code OrgCommands.canViewOrgTrips}).
         */
        VIEW_TRIPS,
        /** Managing the org itself: its admins and site admins. */
        MANAGE,
        /** Mailing its people: {@code emailAdmin} there, or a site admin. */
        MAIL,
        /** Working in it at all: a member, anyone the org hub admits, or a site admin. */
        MEMBER,
        /** Its media library: a site admin, a global {@code mediaAdmin}, an Org Editor, or an org admin. */
        MEDIA,
        /**
         * Its Administrative Documents: its admins and its Documents Admins ({@code docAdmin}), site admins
         * included. Lets a Documents Admin count which trips pin a document without opening the Trips page.
         */
        DOCUMENTS;

        boolean allows(final OrgCommands org, final Caller caller, final String orgId) {
            return switch (this) {
                case VIEW_TRIPS -> org.canViewOrgTrips(orgId);
                case MANAGE -> org.canManageOrg(orgId);
                case MAIL -> caller != null
                        && (caller.isSiteAdmin() || caller.has(PrivilegeCommands.EMAIL_ADMIN, orgId));
                case MEMBER -> caller != null && (caller.isSiteAdmin() || org.isMember(orgId, caller.personId())
                        || org.canViewOrgHub(orgId));
                case MEDIA -> org.canViewOrgMedia(orgId) || org.canManageOrg(orgId);
                case DOCUMENTS -> org.canManageOrg(orgId)
                        || caller != null && caller.has(PrivilegeCommands.DOC_ADMIN, orgId);
            };
        }
    }

    /** The empty set: a list over it is empty. */
    public static OrgSet none() {
        return NONE;
    }

    /** {@code orgId} alone, when {@code caller} holds {@code need} there; otherwise {@link #none()}. */
    public static OrgSet one(final String orgId, final Caller caller, final Need need) {
        return caller == null ? NONE : one(orgId, orgsFor(caller), need);
    }

    /** {@link #one(String, Caller, Need)} judged by {@code org}'s caller (a bean that already holds one). */
    public static OrgSet one(final String orgId, final OrgCommands org, final Need need) {
        if (orgId == null || orgId.isBlank() || org == null || need == null) {
            return NONE;
        }
        return need.allows(org, org.caller(), orgId) ? new OrgSet(Set.of(orgId)) : NONE;
    }

    /**
     * The organization of a trip the caller works on: a site admin, anyone the org's Trips page or hub admits, or
     * a holder of any trip-scoped role on that trip. For a trip's editors' own pickers (the "Copy from another
     * trip" menus, the budget's clone list), each of which still checks every source trip it offers. Off a
     * person's request ({@link SystemAuthority#isBackground}) it is the trip's org, as {@code ListingScope.reaches}
     * answers everything there.
     */
    public static OrgSet ofTrip(final Trip trip, final Caller caller) {
        return caller == null ? NONE : ofTrip(trip, orgsFor(caller));
    }

    /** {@link #ofTrip(Trip, Caller)} judged by {@code org}'s caller. */
    public static OrgSet ofTrip(final Trip trip, final OrgCommands org) {
        if (trip == null || trip.getOrgId() == null || trip.getOrgId().isBlank() || org == null) {
            return NONE;
        }
        final String orgId = trip.getOrgId();
        if (SystemAuthority.isBackground()) {
            return new OrgSet(Set.of(orgId));
        }
        final Caller caller = org.caller();
        if (caller == null) {
            return NONE;
        }
        final boolean works = caller.isSiteAdmin() || org.canViewOrgTrips(orgId) || org.canViewOrgHub(orgId)
                || PrivilegeCommands.TRIP_SCOPED_BASES.stream().anyMatch(base -> caller.has(base, trip.getId()));
        return works ? new OrgSet(Set.of(orgId)) : NONE;
    }

    /**
     * Every organization this request's site reaches ({@code ListingScope.reaches}): an org's own site gives its
     * own org, a shared site its sharing orgs and the hosted orgs its page curates, the product's own host every
     * org. Anyone may build it: it is what the site would serve them anyway. Off a request (a scheduler, a unit
     * test) every org is reachable, as {@code ListingScope} has it; a scheduler uses {@link #all} instead.
     */
    public static OrgSet reachableHere() {
        // One scope for the whole walk: it reads the shared page's curation once, not once per org. Not memoized:
        // the walk is cached org reads, cheap next to the trip reads that follow it.
        final ListingScope scope = ListingScope.forSite();
        final Set<String> ids = new LinkedHashSet<>();
        for (final String orgId : registryIds()) {
            if (scope.reaches(orgId)) {
                ids.add(orgId);
            }
        }
        return new OrgSet(ids);
    }

    /**
     * The trip partners a Trip Listings section on THIS organization's own site picked ({@link PartnerPicks}: a
     * whole organization, or the organization of a picked trip) that still grant this organization their trips
     * ({@link ListingScope#partnerShares}). Anyone may build it: it names only what the section then shows anyone,
     * and the section still lists each trip only through {@link ListingScope#listsInTripListing}. Empty on every
     * other site, and never part of {@link #reachableHere}: a partner's trips are listed here, never served.
     */
    public static OrgSet tripPartnersHere(final PartnerPicks picks) {
        final String receiver = ListingScope.partnerReceiver(SiteContext.current());
        if (receiver == null || picks == null || picks.isEmpty()) {
            return NONE;
        }
        final Set<String> named = new LinkedHashSet<>(picks.orgs());
        for (final String tripId : picks.trips()) {
            orgOfTrip(tripId).ifPresent(named::add);
        }
        named.removeIf(orgId -> !ListingScope.partnerSharesNow(orgId, receiver));
        return new OrgSet(named);
    }

    /** A picked trip's organization; empty for a trip that is gone or a stored pick that reads as no trip. */
    private static Optional<String> orgOfTrip(final String tripId) {
        try {
            return DAO.getInstance().getTrip(tripId, Cached.YES).map(Trip::getOrgId).filter(Objects::nonNull);
        } catch (final RuntimeException ex) {
            return Optional.empty();
        }
    }

    /**
     * The organizations {@code person} belongs to ({@code Person.orgIds}), for reading the trips whose roster holds
     * them: complete because a roster holds members only ({@code TripDAO.saveTrip}). Whole for the person
     * themselves, anyone in their household or managing them, a site admin, and work with no person's request
     * behind it; anyone else gets only the person's organizations where they are staff ({@link #staffIn}: an
     * org's admins, people and finance staff reading a member's trips there), which is none for a stranger.
     */
    public static OrgSet ofPerson(final Person.Id person, final Caller caller) {
        return ofPerson(person, caller == null ? null : orgsFor(caller));
    }

    /** {@link #ofPerson(Person.Id, Caller)} judged by {@code org}'s caller. */
    public static OrgSet ofPerson(final Person.Id person, final OrgCommands org) {
        if (person == null) {
            return NONE;
        }
        final Person subject = DAO.getInstance().getPerson(person, Cached.YES).orElse(null);
        if (subject == null || subject.getOrgIds() == null || subject.getOrgIds().isEmpty()) {
            return NONE;
        }
        final Set<String> theirs = new LinkedHashSet<>();
        subject.getOrgIds().stream().filter(Objects::nonNull).forEach(id -> theirs.add(id.getValue()));
        if (SystemAuthority.isBackground()) {
            return new OrgSet(theirs);
        }
        if (org == null) {
            return NONE;
        }
        final Caller caller = org.caller();
        if (caller == null) {
            return NONE;
        }
        if (caller.isSiteAdmin() || person.equals(caller.personId()) || sameHousehold(caller, subject)) {
            return new OrgSet(theirs);
        }
        theirs.removeIf(orgId -> !staffIn(org, caller, orgId));
        return new OrgSet(theirs);
    }

    /**
     * The organizations whose people data the caller may see ({@link PeopleReach}): every one for a site admin,
     * else those they manage or hold {@code peopleAdmin} in. For the admin people pages' trip lists.
     */
    static OrgSet peopleReach(final OrgCommands org) {
        final PeopleReach reach = PeopleReach.of(org);
        if (reach.isNone()) {
            return NONE;
        }
        final Set<String> ids = new LinkedHashSet<>();
        for (final String orgId : registryIds()) {
            if (reach.admits(orgId)) {
                ids.add(orgId);
            }
        }
        return new OrgSet(ids);
    }

    /** Every organization in the registry: only with the platform's own authority ({@link SystemAuthority}). */
    public static OrgSet all(final SystemAuthority authority) {
        return authority == null ? NONE : new OrgSet(registryIds());
    }

    /**
     * Every organization for work the application runs on its own behalf (the schedulers, the migration CLIs):
     * {@link #all} under {@link SystemAuthority#background()}, and {@link #none()} on a person's request.
     */
    public static OrgSet background() {
        return SystemAuthority.background().map(OrgSet::all).orElse(NONE);
    }

    /** The org ids, for the DAO's per-org reads. */
    public Set<String> ids() {
        return ids;
    }

    public boolean isEmpty() {
        return ids.isEmpty();
    }

    public boolean contains(final String orgId) {
        return orgId != null && ids.contains(orgId);
    }

    /** The orgs in both: each was proven for one of them already. */
    public OrgSet intersect(final OrgSet other) {
        return filter(other::contains);
    }

    /** The orgs in either: each was proven for its own set. */
    public OrgSet union(final OrgSet other) {
        final Set<String> both = new LinkedHashSet<>(ids);
        both.addAll(other.ids);
        return new OrgSet(both);
    }

    /** Only the orgs {@code keep} admits: a narrower set needs no new proof. */
    public OrgSet filter(final Predicate<String> keep) {
        final Set<String> kept = new LinkedHashSet<>();
        for (final String orgId : ids) {
            if (keep.test(orgId)) {
                kept.add(orgId);
            }
        }
        return new OrgSet(kept);
    }

    @Override
    public String toString() {
        return "OrgSet" + ids;
    }

    /**
     * Whether the caller works on an org's people or their money: its hub or People page (admins, peopleAdmin and
     * the other org grants) or its finances ({@code viewFinances}, which the hub leaves out). The staff who read
     * a member's trips there: the admin people pages and a member's Balance page.
     */
    private static boolean staffIn(final OrgCommands org, final Caller caller, final String orgId) {
        return org.canViewOrgHub(orgId) || org.canViewOrgPeople(orgId)
                || caller.has(PrivilegeCommands.VIEW_FINANCES, orgId);
    }

    private static OrgCommands orgsFor(final Caller caller) {
        return new OrgCommands(() -> caller);
    }

    /** Same family, or managing them through the legacy {@code managedUsers} list (either way round). */
    private static boolean sameHousehold(final Caller caller, final Person subject) {
        final Person self = caller.personId() == null ? null
                : DAO.getInstance().getPerson(caller.personId(), Cached.YES).orElse(null);
        if (self == null) {
            return false;
        }
        return (self.getFamilyId() != null && self.getFamilyId().equals(subject.getFamilyId()))
                || self.getManagedUsers().contains(subject.getId())
                || subject.getManagedUsers().contains(self.getId());
    }

    private static Set<String> registryIds() {
        final Set<String> ids = new LinkedHashSet<>();
        for (final Organization org : DAO.getInstance().getOrganizations(Cached.YES)) {
            if (org.getId() != null) {
                ids.add(org.getId().getValue());
            }
        }
        return ids;
    }
}
