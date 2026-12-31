package org.paulsens.trip.action;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;

/**
 * The two rules that decide whether a stored grant is in EFFECT, each written once
 * ({@code docs/org-admin.md}, "What a grant does"):
 *
 * <ul>
 *   <li><b>Stronger implies weaker.</b> A Trip Manager is a Trip Viewer and a Trip Finance Admin is a Trip
 *       Finance Viewer, with no second row. (Org Web Dev implying Org Editor, Store Admin implying Store Catalog
 *       Editor and Trip Manager implying Check-in Staff are written once each, where they are asked.) So a
 *       Finance Admin opens the ledger it records in, and a Trip Manager opens the trip's Overview.</li>
 *   <li><b>Inert when the organization may not grant it.</b> A row whose base the trip's or the privilege's
 *       organization is not allowed to grant ({@link Organization#mayGrant}: its allow-list, or an opt-in
 *       feature that is off) stays where it is and does nothing, until the organization is allowed it again
 *       (owner, 2026-12-30: the allow-list never deletes a grant). The allow-list is asked at every USE, not
 *       only when a grant is made, so unticking a box stops its holders too.</li>
 * </ul>
 *
 * <p>{@code PrivilegeCommands.check} asks both; {@code PrivilegeCommands.holds} asks neither, and is what a
 * page uses to SHOW a grant or take it away.
 */
@Slf4j
final class PrivilegeRules {

    /** A base, and the stronger bases of the same scope that carry it. */
    private static final Map<String, List<String>> IMPLIED_BY = Map.of(
            PrivilegeCommands.TRIP_VIEW, List.of(PrivilegeCommands.TRIP_MGR),
            PrivilegeCommands.TRIP_FIN_VIEW, List.of(PrivilegeCommands.TRIP_FIN_ADMIN));

    private PrivilegeRules() {
    }

    /** The bases whose row answers a question about {@code base}: itself first, then each stronger one. */
    static List<String> carriers(final String base) {
        final List<String> stronger = IMPLIED_BY.get(base);
        if (stronger == null) {
            return List.of(base);
        }
        return Stream.concat(Stream.of(base), stronger.stream()).toList();
    }

    /**
     * The bases in EFFECT for somebody who holds the rows of {@code held} at one scope: the held ones that are
     * not inert, and every weaker base those carry. For a caller that has read the scope's rows once (the trip
     * navigation) and must answer as {@code PrivilegeCommands.check} would.
     */
    static Set<String> inEffect(final Set<String> held, final String scopeId) {
        final Set<String> live = held.stream().filter(base -> !inert(base, scopeId)).collect(Collectors.toSet());
        final Set<String> carried = IMPLIED_BY.entrySet().stream()
                .filter(implied -> implied.getValue().stream().anyMatch(live::contains))
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
        carried.addAll(live);
        return Set.copyOf(carried);
    }

    /**
     * Whether a grant of {@code base} at this scope does nothing because its organization may not grant it. Never
     * for a site-wide grant (no scope), a hotel's, or a scope that names no organization or trip this build can
     * read: only an organization that is there, and says no, takes a grant out of effect.
     */
    static boolean inert(final String base, final String scopeId) {
        final Organization owner = ownerOf(base, scopeId);
        return owner != null && !owner.mayGrant(base);
    }

    /**
     * The organization whose allow-list governs a grant of {@code base} at this scope, or null when none does: a
     * site-wide base, a trip with no organization, a scope no trip or organization answers to.
     *
     * <p>A read that FAILS is not "none": the rule could not be asked, and the answer is {@link #UNREADABLE},
     * which offers nothing, so the grant is treated as inert until the store answers again. The ordinary
     * organization read answers a store failure as "not found", so a miss is asked again of the table by a
     * read that throws. Decided on purpose:
     * every other gate refuses when its read fails, and answering "in effect" here would let a withdrawn
     * privilege work again for as long as the organization's row cannot be read.
     */
    static Organization ownerOf(final String base, final String scopeId) {
        return ownerOf(base, scopeId, DAO.getInstance()::readOrganizationOrThrow);
    }

    /** Test seam: {@code confirm} is the read that tells a missing organization from an unreadable one. */
    static Organization ownerOf(final String base, final String scopeId,
            final Function<Organization.Id, Optional<Organization>> confirm) {
        if (base == null || scopeId == null || scopeId.isBlank()) {
            return null;
        }
        try {
            if (PrivilegeCommands.ORG_SCOPED_BASES.contains(base)) {
                return organization(scopeId, confirm);
            }
            if (PrivilegeCommands.TRIP_SCOPED_BASES.contains(base)) {
                final Trip trip = DAO.getInstance().getTrip(scopeId, Cached.YES).orElse(null);
                return trip == null || trip.getOrgId() == null ? null : organization(trip.getOrgId(), confirm);
            }
            return null;
        } catch (final RuntimeException ex) {
            log.error("Could not read the organization that governs {} at {}; treating the grant as inert",
                    base, scopeId, ex);
            return UNREADABLE;
        }
    }

    /** Stands in for an organization that could not be read: it may grant nothing. */
    private static final Organization UNREADABLE = unreadable();

    private static Organization unreadable() {
        final Organization none = new Organization();
        none.setGrantablePrivileges(List.of());
        return none;
    }

    private static Organization organization(final String orgId,
            final Function<Organization.Id, Optional<Organization>> confirm) {
        final Organization.Id id;
        try {
            id = Organization.Id.from(orgId);
        } catch (final IllegalArgumentException notAnId) {
            return null;
        }
        final Organization cached = DAO.getInstance().getOrganization(id, Cached.YES).orElse(null);
        return cached != null ? cached : confirm.apply(id).orElse(null);
    }
}
