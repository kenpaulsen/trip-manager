package org.paulsens.trip.action;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.TripEvent;

/**
 * An itinerary as its pages draw it: one day per date, each holding what happens ON it in time order. A line is
 * an event where it starts, or a mark where an overnight leg lands or a stay ends, so the day a flight arrives
 * says so without the reader carrying it over from the day before.
 *
 * <p>Generic over the line on purpose. The person's own page draws {@link ItineraryLine}, which carries their
 * note and room; the page a fellow traveler sees draws {@code SharedItineraryRow}, built from the trip's events
 * alone (docs/shared-itineraries.md). A day holds only its own page's type, so the shared page has no object to
 * read anything person-specific from.
 */
public final class ItineraryDays {
    /** The mark on the day an overnight flight or ground leg ends. */
    public static final String ARRIVE = "ARRIVE";
    /** The mark on the day a stay ends. */
    public static final String CHECKOUT = "CHECKOUT";
    /**
     * Dates with nothing on them are drawn between the first line and the last only across a span this long. A
     * mistyped year on one event would otherwise draw hundreds of empty days between it and the trip.
     */
    static final int MAX_SPAN_DAYS = 62;
    /**
     * A local clock time as the page's script compares it against the browser's own clock: fixed width, so
     * plain text order is time order. No zone, because an event's times have none.
     */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm");

    private ItineraryDays() {
    }

    /** {@code when} as {@code 2027-05-17T13:20}; blank for null. */
    public static String stamp(final LocalDateTime when) {
        return when == null ? "" : STAMP.format(when);
    }

    /**
     * The end somebody gave an event, or null when it has only the filler every event is stored with
     * ({@link TripEvent#isFillerEnd}): nobody chose that hour. A stay's end is its check-out and is always a
     * real one. The ONE rule for every page that shows an event's end or calls an event "now": the Itinerary's
     * lines and the Overview's next-up tile each had a copy.
     */
    public static LocalDateTime givenEnd(final String type, final LocalDateTime start, final LocalDateTime end) {
        final boolean filler = !"LODGING".equals(type) && TripEvent.isFillerEnd(start, end);
        return filler ? null : end;
    }

    /** The PrimeIcons class for a kind of event, as every trip page draws it. */
    public static String icon(final String type) {
        return switch (Line.typeOf(type)) {
            case FLIGHT -> "pi-send";
            case GROUND -> "pi-car";
            case LODGING -> "pi-home";
            case EVENT -> "pi-calendar";
        };
    }

    /**
     * The days of {@code rows}: every date from the first line to the last, in order, the dates with nothing on
     * them included (a free day is part of the program), then one undated day for rows with no start.
     *
     * @param rows      the itinerary's rows, one per event (or per stay of a lodging event).
     * @param endMark   the mark a row leaves where it ends, or null when it leaves none.
     * @param tripStart the trip's first day, which numbers the days ("Day 3"); null numbers none.
     */
    public static <T extends Line> List<Day<T>> group(final List<T> rows, final UnaryOperator<T> endMark,
            final LocalDateTime tripStart) {
        // Marks first: the sort is stable, so at one moment an arrival or a check-out reads before what follows.
        final List<T> lines = new ArrayList<>(rows.stream().map(endMark).filter(Objects::nonNull).toList());
        lines.addAll(rows);
        lines.sort(Comparator.comparing(Line::getAt, Comparator.nullsLast(Comparator.naturalOrder())));
        final TreeMap<LocalDate, Day<T>> byDate = new TreeMap<>();
        final Day<T> undated = new Day<>(null, 0);
        for (final T line : lines) {
            dayFor(byDate, undated, line.getAt(), tripStart).lines.add(line);
        }
        final List<Day<T>> days = new ArrayList<>(withFreeDays(byDate, tripStart).values());
        if (!undated.lines.isEmpty()) {
            days.add(undated);
        }
        return days;
    }

    private static <T extends Line> Day<T> dayFor(final Map<LocalDate, Day<T>> byDate, final Day<T> undated,
            final LocalDateTime at, final LocalDateTime tripStart) {
        return at == null ? undated
                : byDate.computeIfAbsent(at.toLocalDate(), date -> new Day<>(date, numberOf(date, tripStart)));
    }

    private static <T extends Line> TreeMap<LocalDate, Day<T>> withFreeDays(final TreeMap<LocalDate, Day<T>> byDate,
            final LocalDateTime tripStart) {
        if (byDate.isEmpty() || ChronoUnit.DAYS.between(byDate.firstKey(), byDate.lastKey()) > MAX_SPAN_DAYS) {
            return byDate;
        }
        for (LocalDate date = byDate.firstKey(); date.isBefore(byDate.lastKey()); date = date.plusDays(1)) {
            byDate.computeIfAbsent(date, free -> new Day<>(free, numberOf(free, tripStart)));
        }
        return byDate;
    }

    /** The day's number counted from the trip's first day, 1-based; 0 before the trip or with no trip start. */
    private static int numberOf(final LocalDate date, final LocalDateTime tripStart) {
        final long number = tripStart == null ? 0 : ChronoUnit.DAYS.between(tripStart.toLocalDate(), date) + 1;
        return number < 1 ? 0 : (int) number;
    }

    /** One line of a day: what places it, and the words and stamps every itinerary page draws alike. */
    public abstract static class Line {

        /** The event's type by name: {@code EVENT}, {@code FLIGHT}, {@code GROUND} or {@code LODGING}. */
        public abstract String getType();

        /** When the line's event (or stay) starts and ends, as local clock times. */
        public abstract LocalDateTime getStart();

        public abstract LocalDateTime getEnd();

        /** Blank on an event's own line; {@link #ARRIVE} or {@link #CHECKOUT} on the mark where it ends. */
        public abstract String getMark();

        public boolean isMarker() {
            return !getMark().isEmpty();
        }

        public boolean isTravel() {
            return "FLIGHT".equals(getType()) || "GROUND".equals(getType());
        }

        /**
         * The end somebody gave the line, or null when its event has only the filler every event is stored with
         * ({@link TripEvent#isFillerEnd}): nobody chose that hour, so the page shows no end for it, leaves no
         * arrival mark, and hands the script no end to call the line "now" by. A stay's end is its check-out and
         * is always a real one.
         */
        public LocalDateTime getGivenEnd() {
            return givenEnd(getType(), getStart(), getEnd());
        }

        /** Whether the line's event ends on a later date than it starts: the case that leaves a mark. */
        public boolean endsLater() {
            return getStart() != null && getGivenEnd() != null
                    && getGivenEnd().toLocalDate().isAfter(getStart().toLocalDate());
        }

        /** The moment that places the line in its day: its start, or its end for a mark. */
        public LocalDateTime getAt() {
            return isMarker() ? getGivenEnd() : getStart();
        }

        /** {@link #stamp} of the start; a mark is a moment, so both its stamps are its own. */
        public String getStartStamp() {
            return stamp(getAt());
        }

        /** Blank when no end was given: the script then treats the line as a moment, its start. */
        public String getEndStamp() {
            return stamp(getGivenEnd());
        }

        /** The time the line shows, in the reader's language: "9:00 AM". */
        public String getTime() {
            return Formats.time(getAt(), RequestContext.currentLocale());
        }

        /**
         * When the line ends, in words: "until 7:00 PM", the weekday with it when that is another day ("until
         * Sun 7:05 AM"), and for lodging the last day ("until May 23"), since a stay ends on a date, not at an
         * hour. Blank on a mark, when no end was given, and for an end that is not after the start.
         */
        public String getUntil() {
            if (isMarker() || getStart() == null || getGivenEnd() == null || !getGivenEnd().isAfter(getStart())) {
                return "";
            }
            final boolean stay = "LODGING".equals(getType());
            final String skeleton = stay ? "MMMd" : endsLater() ? "EEEjm" : "jm";
            // A stay ends on a DATE, in the words a range's open start already uses ("until Mar 5"). An hour is
            // another meaning with a key of its own: Spanish puts an article before a clock time ("hasta las
            // 19:00", "hasta la 1:00"), so the date's "hasta {0}" read as clipped there.
            return Text.get(stay ? "feedback.ratePlanCommands.datesUntil" : "feedback.itineraryDays.untilTime",
                    Formats.format(getGivenEnd(), skeleton, RequestContext.currentLocale()));
        }

        /** The PrimeIcons class of the line's timeline dot. */
        public String getIcon() {
            if (isMarker()) {
                return ARRIVE.equals(getMark()) ? "pi-map-marker" : "pi-sign-out";
            }
            return icon(getType());
        }

        /** The type in words, for a reader who cannot see the icon: "Flight". */
        public String getTypeLabel() {
            return typeOf(getType()).getDisplayValue();
        }

        /** The named type; a name that is not one (or none) reads as a plain event, as the pages always drew it. */
        private static TripEvent.Type typeOf(final String name) {
            return Arrays.stream(TripEvent.Type.values()).filter(type -> type.name().equals(name)).findFirst()
                    .orElse(TripEvent.Type.EVENT);
        }
    }

    /**
     * One date of the itinerary.
     *
     * @param <T> the page's line type.
     */
    public static final class Day<T extends Line> {
        private final LocalDate date;
        private final int number;
        private final List<T> lines = new ArrayList<>();
        private T night;
        private int nightNumber;

        Day(final LocalDate date, final int number) {
            this.date = date;
            this.number = number;
        }

        /** The date; null for the day that collects rows with no start. */
        public LocalDate getDate() {
            return date;
        }

        /** The date as {@code 2027-05-17}, the form the page's script compares with the browser's today. */
        public String getKey() {
            return date == null ? "" : date.toString();
        }

        /** The day counted from the trip's first, or 0 for a day before it. */
        public int getNumber() {
            return number;
        }

        public List<T> getLines() {
            return lines;
        }

        /** How many events start on the day; the marks of events ending on it are not events. */
        public int getCount() {
            return (int) lines.stream().filter(line -> !line.isMarker()).count();
        }

        /** "Saturday, May 15" in the reader's language. */
        public String getTitle() {
            return Formats.format(date, "MMMMEEEEd", RequestContext.currentLocale());
        }

        /** "Sat" in the reader's language. */
        public String getWeekday() {
            return Formats.format(date, "EEE", RequestContext.currentLocale());
        }

        public String getDayOfMonth() {
            return date == null ? "" : String.valueOf(date.getDayOfMonth());
        }

        /** The stay the person sleeps in on this date, or null; only a page that knows a person's stays sets it. */
        public T getNight() {
            return night;
        }

        /** Which night of {@link #getNight} this date is, 1-based. */
        public int getNightNumber() {
            return nightNumber;
        }

        void setNight(final T stay, final int numberOfNight) {
            this.night = stay;
            this.nightNumber = numberOfNight;
        }
    }
}
