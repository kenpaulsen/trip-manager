package org.paulsens.trip.action;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripReminder;

/**
 * When a traveler's first flight leaves, as a moment. ONE reading of it, asked by the sweep (who is due), by the
 * Communications page (who is still to come, who has no flight time) and by the flight editor (the zone menu), so
 * the page can never promise a send the sweep would not make. See {@code docs/reminders.md}, "Flight times".
 *
 * <p>An event's {@code start} is a local clock time with no zone. A flight's is read as the clock at the
 * departure airport, in the zone someone CHOSE for that flight ({@code TripEvent.Detail.FROM_ZONE}). There is no
 * guessing: a flight with no zone has no moment, and its travelers are listed as having no flight time instead
 * of being sent a message hours early or late.
 */
public final class FlightTimes {
    /** How long after its moment a per-traveler send may still go by itself; never past the flight. */
    public static final Duration LATE_WINDOW = Duration.ofHours(24);
    private static final List<String> REGIONS = List.of("Africa/", "America/", "Antarctica/", "Asia/", "Atlantic/",
            "Australia/", "Europe/", "Indian/", "Pacific/");

    private FlightTimes() {
    }

    /**
     * A traveler's first flight on a trip.
     *
     * @param flight the event.
     * @param leaves the moment it leaves; null when the flight has no time zone (or no start).
     */
    public record First(TripEvent flight, Instant leaves) {
    }

    /**
     * When one traveler's copy of a per-traveler message may go by itself: from {@code opens} until
     * {@code closes}. After that it is missed, never sent late.
     */
    public record Window(Instant opens, Instant closes) {
        public boolean isOpenAt(final Instant moment) {
            return !moment.isBefore(opens) && moment.isBefore(closes);
        }

        public boolean isPastAt(final Instant moment) {
            return !moment.isBefore(closes);
        }
    }

    /** Whether {@code id} names a time zone this JVM knows. */
    public static boolean isZone(final String id) {
        return zoneOf(id) != null;
    }

    private static ZoneId zoneOf(final String id) {
        try {
            return (id == null || id.isBlank()) ? null : ZoneId.of(id.trim());
        } catch (final DateTimeException ex) {
            return null;
        }
    }

    /** The moment a flight leaves; null when it has no start or no (known) departure zone. */
    public static Instant leavesAt(final TripEvent flight) {
        final ZoneId zone = (flight == null) ? null : zoneOf(flight.detail(TripEvent.Detail.FROM_ZONE));
        return (zone == null || flight.getStart() == null) ? null : flight.getStart().atZone(zone).toInstant();
    }

    /**
     * The traveler's earliest flight on the trip, by its own clock time (the order the itinerary shows); null
     * when they are on no flight. Its zone is NOT a tie-breaker: a first flight with no zone is "no flight
     * time", never silently replaced by a later flight that happens to have one.
     */
    public static First firstFlight(final Trip trip, final Person.Id personId) {
        final TripEvent first = trip.getTripEventsForUser(personId).stream()
                .filter(event -> event.getType() == TripEvent.Type.FLIGHT && event.getStart() != null)
                .min(Comparator.comparing(TripEvent::getStart)).orElse(null);
        return (first == null) ? null : new First(first, leavesAt(first));
    }

    /**
     * The window of a per-traveler message for a flight leaving at {@code leaves}: it opens at the flight plus
     * the message's offset, and stays open {@link #LATE_WINDOW}, but never past the flight itself for a message
     * that goes out before it.
     */
    public static Window windowOf(final TripReminder reminder, final Instant leaves) {
        final Instant opens = leaves.plus(reminder.offset());
        final Instant late = opens.plus(LATE_WINDOW);
        return new Window(opens, (opens.isBefore(leaves) && late.isAfter(leaves)) ? leaves : late);
    }

    /**
     * Whether any flight of the trip has a window open at {@code moment}: the cheap question (the trip's events
     * are cached) asked before the sweep pays for the audience.
     */
    public static boolean anyWindowOpen(final Trip trip, final TripReminder reminder, final Instant moment) {
        for (final TripEvent event : trip.getTripEvents()) {
            final Instant leaves = (event.getType() == TripEvent.Type.FLIGHT) ? leavesAt(event) : null;
            if (leaves != null && windowOf(reminder, leaves).isOpenAt(moment)) {
                return true;
            }
        }
        return false;
    }

    /** One time zone of the flight editor's menu. */
    public record ZoneChoice(String id, String label) {
    }

    /**
     * Every city-named time zone, labeled for someone who knows a city and a clock, not an IANA id: "Los Angeles,
     * Pacific Time". The zone's common name is in the label so that typing "pacific" finds Seattle's zone.
     */
    public static List<ZoneChoice> zoneChoices(final Locale locale) {
        final List<ZoneChoice> out = new ArrayList<>();
        for (final String id : ZoneId.getAvailableZoneIds()) {
            if (REGIONS.stream().anyMatch(id::startsWith)) {
                out.add(new ZoneChoice(id, labelOf(id, locale)));
            }
        }
        out.sort(Comparator.comparing(ZoneChoice::label, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /** "Los Angeles, Pacific Time"; the id itself for one that is not a zone. */
    public static String labelOf(final String id, final Locale locale) {
        final ZoneId zone = zoneOf(id);
        if (zone == null) {
            return (id == null) ? "" : id;
        }
        final String city = id.substring(id.lastIndexOf('/') + 1).replace('_', ' ');
        return city + ", " + zone.getDisplayName(TextStyle.FULL, (locale == null) ? Locale.ENGLISH : locale);
    }

    /**
     * The zone another flight of this trip already has for the same departure airport, or null: what the editor
     * offers when a known airport is typed again. Only ever a zone a person chose for that airport on this trip.
     */
    public static String zoneUsedFor(final Trip trip, final String from) {
        if (trip == null || from == null || from.isBlank()) {
            return null;
        }
        for (final TripEvent event : trip.getTripEvents()) {
            final String zone = event.detail(TripEvent.Detail.FROM_ZONE);
            if (event.getType() == TripEvent.Type.FLIGHT && isZone(zone)
                    && from.trim().equalsIgnoreCase(event.detail(TripEvent.Detail.FROM))) {
                return zone;
            }
        }
        return null;
    }
}
