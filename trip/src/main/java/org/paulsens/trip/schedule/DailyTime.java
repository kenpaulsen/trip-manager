package org.paulsens.trip.schedule;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** "Every day at this hour, in this zone": the one spelling of it, for any once-a-day handler. */
public final class DailyTime {

    private DailyTime() {
    }

    /**
     * The first {@code hour}:00 in {@code zone} strictly after {@code after}. Strictly, so that a run finishing
     * exactly on the hour waits for tomorrow instead of firing again a millisecond later.
     */
    public static Instant nextAfter(final Instant after, final ZoneId zone, final int hour) {
        final ZonedDateTime now = after.atZone(zone);
        ZonedDateTime next = now.with(LocalTime.of(hour, 0));
        if (!next.isAfter(now)) {
            next = next.plusDays(1);
        }
        return next.toInstant();
    }
}
