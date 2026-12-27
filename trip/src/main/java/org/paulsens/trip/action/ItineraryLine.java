package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.LodgingViews.ItineraryRow;
import org.paulsens.trip.model.TripEvent;

/**
 * One line of a person's OWN itinerary page ({@code trip/itinerary.xhtml}): a row of
 * {@code lodging.itineraryRows}, with the route the trip's event records and the names of the people on it. It
 * carries the person's note, room and stay, so it is never handed to the page a fellow traveler sees, whose
 * lines are {@code SharedItineraryCommands.SharedItineraryRow} (docs/shared-itineraries.md).
 */
public final class ItineraryLine extends ItineraryDays.Line {
    private final ItineraryRow row;
    private final String mark;
    private final Map<String, String> details;
    private final List<String> people;

    ItineraryLine(final ItineraryRow row, final Map<String, String> details, final List<String> people) {
        this(row, "", details, people);
    }

    private ItineraryLine(final ItineraryRow row, final String mark, final Map<String, String> details,
            final List<String> people) {
        this.row = row;
        this.mark = mark;
        this.details = details == null ? Map.of() : details;
        this.people = people;
    }

    /** The mark this line leaves on the day it ends: the same row, drawn as a single moment. */
    ItineraryLine marked(final String which) {
        return new ItineraryLine(row, which, details, List.of());
    }

    /** The row itself, for what the page reads off it unchanged: the count, the room, the stay. */
    public ItineraryRow getRow() {
        return row;
    }

    /** The event's id, which the note editor's opener carries (two stays of one event share it). */
    public String getId() {
        return row.getId();
    }

    @Override
    public String getType() {
        return row.getType();
    }

    public String getTitle() {
        return row.getTitle();
    }

    /** The dates the row SHOWS: a reservation's own when the person holds one, else the event's. */
    @Override
    public LocalDateTime getStart() {
        return row.getEffectiveStart();
    }

    @Override
    public LocalDateTime getEnd() {
        return row.getEffectiveEnd();
    }

    @Override
    public String getMark() {
        return mark;
    }

    /**
     * The event's notes and the person's own note, both cleaned where the row is built
     * ({@code LodgingItinerary.plainRow}). Passed through under these names because the page writes them out
     * unescaped, and the pages' guard knows a cleaned value by the expression that reads it.
     */
    public String getNotes() {
        return row.getNotes();
    }

    public String getPrivNote() {
        return row.getPrivNote();
    }

    /** What the event itself says shows once: on a plain row and on the first of two stays, never on a mark. */
    public boolean isFirstStay() {
        return !isMarker() && row.isFirstStay();
    }

    /** Whether the line is a stay the person holds a reservation for. */
    public boolean isStay() {
        return row.getReservationId() != null && !row.getReservationId().isBlank();
    }

    public String getFrom() {
        return detail(TripEvent.Detail.FROM);
    }

    public String getTo() {
        return detail(TripEvent.Detail.TO);
    }

    /** A flight's airline and number, one typed field ("Alaska Airlines AS 123"). */
    public String getFlightNumber() {
        return detail(TripEvent.Detail.FLIGHT_NUMBER);
    }

    /** A ground leg's carrier. */
    public String getCarrier() {
        return detail(TripEvent.Detail.CARRIER);
    }

    public String getDuration() {
        return detail(TripEvent.Detail.DURATION);
    }

    /** Whether the event recorded any part of a route; one typed as free text has none and draws no route line. */
    public boolean isRouted() {
        return !(getFrom() + getTo() + getFlightNumber() + getCarrier() + getDuration()).isEmpty();
    }

    /** The people on the event as "Last, Preferred", in the event's own order; none on a mark. */
    public List<String> getPeople() {
        return people;
    }

    /** The same names on one line, for the count's hover text. */
    public String getPeopleTitle() {
        return String.join("; ", people);
    }

    /** A transport component, or blank: an agenda event's details (a presenter, a room) are not a route. */
    private String detail(final TripEvent.Detail which) {
        final String value = isTravel() ? details.get(which.key()) : null;
        return value == null ? "" : value.trim();
    }
}
