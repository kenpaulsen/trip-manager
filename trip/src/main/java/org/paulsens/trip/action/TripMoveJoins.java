package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;

/**
 * A trip that changes organization takes its travelers along (owner, 2026-12-01): everyone on the roster who is
 * not yet a member of the trip's new organization joins it before the trip is written, since a roster holds
 * members of the trip's organization only ({@code TripDAO}). Called from {@code TripCommands.saveTrip}, which the
 * editor and REST both go through; the membership writes are {@link OrgCommands}'.
 */
@Slf4j
final class TripMoveJoins {

    /** Who a move joined to the trip's new organization, and who it could not join (null: everyone it had to). */
    record Result(List<Person.Id> joined, Person.Id failed) {
        static final Result NONE = new Result(List.of(), null);
    }

    private TripMoveJoins() {
    }

    /**
     * Joins every roster person who is not yet a member of {@code trip}'s organization. Stops at the first person
     * who could not be joined (with that join's growl), naming them, with whoever it joined before them, for the
     * caller to take back.
     */
    static Result joinRoster(final Trip trip, final OrgCommands org) {
        final List<Person.Id> joined = new ArrayList<>();
        for (final Person.Id person : trip.getPeople()) {
            if (org.isMember(trip.getOrgId(), person)) {
                continue;
            }
            // Read the row itself just before the write: a traveler who joined another way since isMember's answer
            // is no join of this move's, and an undo must never take that membership away.
            final boolean had = DAO.getInstance()
                    .getOrgMember(Organization.Id.from(trip.getOrgId()), person, Cached.NO).isPresent();
            if (!join(org, trip, person)) {
                return new Result(joined, person);
            }
            if (!had) {
                joined.add(person);
            }
        }
        return new Result(joined, null);
    }

    /**
     * One traveler's join. Gate: the caller manages the trip's new organization, the same right
     * {@link OrgCommands#addMember} needs; a move between two organizations has already checked both. Audited with
     * the trip it came from.
     */
    private static boolean join(final OrgCommands org, final Trip trip, final Person.Id travelerId) {
        if (org.findOrganization(trip.getOrgId()) == null || travelerId == null) {
            return org.fail(Text.get("feedback.orgCommands.addFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!org.canManageOrg(trip.getOrgId())) {
            return org.fail(Text.get("feedback.shared.notAllowed"), Text.get("api.orgs.addMembersNeedsOrgAdmin"));
        }
        return org.writeMembership(trip.getOrgId(), travelerId, "on trip '" + trip.getTitle() + "' when it moved");
    }

    /**
     * Whether a move's joins are taken back: the trip save failed, it joined somebody, and the stored row has not
     * landed in the new organization ({@link #landed(Trip)}).
     */
    static boolean undoes(final boolean tripSaved, final Result joins, final Trip trip) {
        return !tripSaved && !joins.joined().isEmpty() && !landed(trip);
    }

    /**
     * Whether the stored row already names {@code trip}'s new organization: a trip save can answer false AFTER
     * writing the row (a failed index or event write). A row that cannot be read counts as landed, so the joins
     * stay: a member too many is put right by an admin, a roster of non-members hides the trip from its travelers.
     */
    static boolean landed(final Trip trip) {
        return landed(trip, id -> DAO.getInstance().getTrip(id, Cached.NO));
    }

    /** {@link #landed(Trip)} over a given read, so a test can make it fail. */
    static boolean landed(final Trip trip, final Function<String, Optional<Trip>> reader) {
        try {
            return reader.apply(trip.getId())
                    .map(stored -> Objects.equals(stored.getOrgId(), trip.getOrgId())).orElse(false);
        } catch (final RuntimeException ex) {
            log.warn("Unable to read trip {} back after a failed move; keeping its roster's joins", trip.getId(), ex);
            return true;
        }
    }

    /**
     * Takes back the memberships {@link #joinRoster} wrote for a move whose trip write then did not happen, so
     * nobody is left in an organization the trip never moved to. Only the membership row and its edge: nothing can
     * have been granted on the strength of it in between, so no privilege or trip role is revoked. A removal that
     * fails is logged; each one that lands is audited.
     */
    static void undo(final OrgCommands org, final Trip trip, final List<Person.Id> joined) {
        undo(org, trip, joined, (orgId, personId) -> DAO.getInstance().deleteOrgMember(orgId, personId));
    }

    /** {@link #undo(OrgCommands, Trip, List)} over a given membership delete, so a test can make it fail. */
    static void undo(final OrgCommands org, final Trip trip, final List<Person.Id> joined,
            final BiPredicate<Organization.Id, Person.Id> delete) {
        final Organization target = org.findOrganization(trip.getOrgId());
        if (target == null) {
            return;
        }
        for (final Person.Id personId : joined) {
            undoOne(org, target, personId, trip, delete);
        }
    }

    private static void undoOne(final OrgCommands org, final Organization target, final Person.Id personId,
            final Trip trip, final BiPredicate<Organization.Id, Person.Id> delete) {
        if (!delete.test(target.getId(), personId)) {
            log.error("Unable to take back the move's membership {} -> {}", personId, target.getId());
            return;
        }
        final Person person = DAO.getInstance().getPerson(personId, Cached.NO).orElse(null);
        if (person != null && person.getOrgIds().remove(target.getId())) {
            org.savePersonOrWarn(person);
        }
        org.audit(org.caller(), target, "Removed " + (person == null ? personId.getValue()
                : OrgCommands.describe(person)) + " from organization '" + target.getName() + "' (trip '"
                + trip.getTitle() + "' did not move after all)");
    }
}
