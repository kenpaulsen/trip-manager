package org.paulsens.trip.site;

import java.util.LinkedHashSet;
import java.util.Set;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Trip;

/**
 * What an organization's own Trip Listings section, or its Trip Photo Albums section, picked from its trip
 * partners ({@code docs/org-admin.md}, "Trip partners"): whole partner organizations ({@value #ORG_PREFIX}{id},
 * every public trip of theirs, new ones included) and single partner trips ({@value #TRIP_PREFIX}{id}, that trip
 * only). Stored comma-separated in the section's {@value #PROPERTY} property, the MULTI_CHOICE stored form. A pick
 * says only what the RECEIVING site wants: whether the partner still grants it is
 * {@link ListingScope#partnerShares}, asked at every render.
 *
 * @param orgs  the partner organizations picked whole
 * @param trips the single partner trips picked
 */
public record PartnerPicks(Set<String> orgs, Set<String> trips) {

    /** The section property holding the picks, offered on an organization's own site only. */
    public static final String PROPERTY = "includePartners";
    /** The stored prefix of a whole-organization pick. */
    public static final String ORG_PREFIX = "org:";
    /** The stored prefix of a single-trip pick. */
    public static final String TRIP_PREFIX = "trip:";

    private static final PartnerPicks NONE = new PartnerPicks(Set.of(), Set.of());

    public PartnerPicks {
        orgs = orgs == null ? Set.of() : Set.copyOf(orgs);
        trips = trips == null ? Set.of() : Set.copyOf(trips);
    }

    /** No picks: the section lists its own organization's trips only. */
    public static PartnerPicks none() {
        return NONE;
    }

    /** The stored property value as picks; blank, null and anything without a known prefix pick nothing. */
    public static PartnerPicks parse(final String stored) {
        final Set<String> orgs = new LinkedHashSet<>();
        final Set<String> trips = new LinkedHashSet<>();
        for (final String value : ContentInstance.splitList(stored)) {
            if (value.startsWith(ORG_PREFIX) && value.length() > ORG_PREFIX.length()) {
                orgs.add(value.substring(ORG_PREFIX.length()));
            } else if (value.startsWith(TRIP_PREFIX) && value.length() > TRIP_PREFIX.length()) {
                trips.add(value.substring(TRIP_PREFIX.length()));
            }
        }
        return orgs.isEmpty() && trips.isEmpty() ? NONE : new PartnerPicks(orgs, trips);
    }

    /** The stored choice value picking {@code orgId}'s trips whole. */
    public static String orgChoice(final String orgId) {
        return ORG_PREFIX + orgId;
    }

    /** The stored choice value picking the one trip {@code tripId}. */
    public static String tripChoice(final String tripId) {
        return TRIP_PREFIX + tripId;
    }

    /** Whether nothing is picked. */
    public boolean isEmpty() {
        return orgs.isEmpty() && trips.isEmpty();
    }

    /** Whether {@code trip} is picked, by its organization or by itself (consent is asked separately). */
    public boolean picks(final Trip trip) {
        return trip != null && (trip.getOrgId() != null && orgs.contains(trip.getOrgId())
                || trips.contains(trip.getId()));
    }
}
