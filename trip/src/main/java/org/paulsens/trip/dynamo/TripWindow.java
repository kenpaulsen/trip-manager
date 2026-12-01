package org.paulsens.trip.dynamo;

import java.time.LocalDateTime;

/**
 * Which of the named organizations' trips a list reads ({@link DAO#listTrips}): the most recently ending, the
 * active ones (ending at or after a cutoff), or the most recent inactive ones (ending before it). Every window is
 * exact per organization, so the answer never depends on how many trips other organizations have.
 *
 * @param kind   which of the three shapes the per-org date index serves
 * @param cutoff the active / inactive cutoff; null for {@link #recent}
 * @param limit  the cap; non-positive means none
 */
public record TripWindow(Kind kind, LocalDateTime cutoff, int limit) {

    /** The three shapes the per-org date index serves. */
    public enum Kind { RECENT, ACTIVE, INACTIVE }

    /** The {@code limit} most-recently-ending trips (non-positive: all of them). */
    public static TripWindow recent(final int limit) {
        return new TripWindow(Kind.RECENT, null, limit);
    }

    /** Every trip ending at or after {@code cutoff}. */
    public static TripWindow active(final LocalDateTime cutoff) {
        return new TripWindow(Kind.ACTIVE, cutoff, 0);
    }

    /** The {@code limit} most recent trips ending before {@code cutoff} (non-positive: all of them). */
    public static TripWindow inactive(final LocalDateTime cutoff, final int limit) {
        return new TripWindow(Kind.INACTIVE, cutoff, limit);
    }
}
