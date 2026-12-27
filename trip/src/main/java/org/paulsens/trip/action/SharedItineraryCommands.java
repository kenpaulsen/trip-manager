package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Value;
import lombok.With;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;

/**
 * The website's side of shared itineraries ({@code #{sharedItinerary}}): which itinerary page a viewer may open
 * for a person, and the rows of the read-only one (docs/shared-itineraries.md). Every answer comes from
 * {@link ItineraryAccess}, the rule the REST roster and endpoint use too.
 */
@Named("sharedItinerary")
@ApplicationScoped
public class SharedItineraryCommands {

    private final Supplier<Caller> callerSource;
    private final Supplier<PersonCommands> peopleSource;
    private final Supplier<OrgCommands> orgSource;

    public SharedItineraryCommands() {
        this(Caller::current, PersonCommands::getPersonCommands,
                () -> org.paulsens.trip.api.Beans.get(OrgCommands.class));
    }

    /** Test seam: {@code Caller.current()} and the bean lookups need a FacesContext and a CDI container. */
    SharedItineraryCommands(final Supplier<Caller> callerSource, final Supplier<PersonCommands> peopleSource,
            final Supplier<OrgCommands> orgSource) {
        this.callerSource = callerSource;
        this.peopleSource = peopleSource;
        this.orgSource = orgSource;
    }

    /** {@code FULL}, {@code SHARED} or {@code NONE}, as a string a page can compare. */
    public String access(final Trip trip, final Person.Id subjectId) {
        return level(trip, subjectId).name();
    }

    /**
     * The itinerary page this viewer may open for the person -- their full page or the shared one -- or null
     * when neither, so a link to it is simply not rendered.
     */
    public String itineraryUrl(final Trip trip, final Person.Id subjectId) {
        return switch (level(trip, subjectId)) {
            case FULL -> "/trip/itinerary.jsf?trip=" + trip.getId() + "&id=" + subjectId.getValue();
            case SHARED -> "/trip/sharedItinerary.jsf?trip=" + trip.getId() + "&id=" + subjectId.getValue();
            case NONE -> null;
        };
    }

    /**
     * The read-only page's rows: the events the person is on, in date order, as the TRIP describes them. The
     * row type has no field for a private note, a reservation or a room, so nothing person-specific can reach
     * the page by a forgotten {@code rendered=}. Empty unless the viewer may see the itinerary at all.
     */
    public List<SharedItineraryRow> rows(final Trip trip, final Person.Id subjectId) {
        if (level(trip, subjectId) == ItineraryAccess.Level.NONE) {
            return List.of();
        }
        return trip.getTripEventsForUser(subjectId).stream()
                .map(SharedItineraryRow::of)
                .sorted(Comparator.comparing(SharedItineraryRow::getStart,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /**
     * {@link #rows} as the page draws them, day by day: an overnight flight or ground leg also leaves a mark on
     * the day it lands. Nothing but the trip's own events goes in, so nothing of the person's can come out.
     */
    public List<ItineraryDays.Day<SharedItineraryRow>> days(final Trip trip, final Person.Id subjectId) {
        return ItineraryDays.group(rows(trip, subjectId), SharedItineraryCommands::arrivalOf,
                trip == null ? null : trip.getStartDate());
    }

    private static SharedItineraryRow arrivalOf(final SharedItineraryRow row) {
        return row.isTravel() && row.endsLater() ? row.withMark(ItineraryDays.ARRIVE) : null;
    }

    private ItineraryAccess.Level level(final Trip trip, final Person.Id subjectId) {
        if (trip == null || subjectId == null) {
            return ItineraryAccess.Level.NONE;
        }
        final Caller caller = callerSource.get();
        final PersonCommands people = peopleSource.get();
        final Person subject = people.getPerson(subjectId);
        if (!subjectId.equals(subject.getId())) {
            // getPerson answers a miss with a blank person under a FRESH id; that is nobody's itinerary.
            return ItineraryAccess.Level.NONE;
        }
        final Person viewer = caller.personId() == null ? null : people.getPerson(caller.personId());
        return ItineraryAccess.of(caller, viewer, trip, subject,
                () -> orgSource.get().canManageOrg(trip.getOrgId()));
    }

    /**
     * One event of a shared itinerary, holding only what the trip says about it. A flight carries the route its
     * event records (owner decision 2026-12-26): its airports, its airline and number, its duration. Those are
     * the event's own fields, the same for everyone on the flight; a seat or a reservation is not among them
     * and has no field here. The REST endpoint does not serialize this type (it answers {@code TripEventDto}),
     * so a field added here changes no wire shape.
     */
    @Value
    @EqualsAndHashCode(callSuper = false)
    public static class SharedItineraryRow extends ItineraryDays.Line implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;

        String id;
        String type;
        String title;
        String notes;
        LocalDateTime start;
        LocalDateTime end;
        /** A flight's departure and arrival airport codes; blank on everything else. */
        String from;
        String to;
        /** A flight's airline and number, one typed field ("Alaska Airlines AS 123"). */
        String flightNumber;
        String duration;
        /** Blank on the event's own line; {@code ARRIVE} on the mark where an overnight leg lands. */
        @With(AccessLevel.PACKAGE)
        String mark;

        static SharedItineraryRow of(final TripEvent event) {
            final boolean flight = event.getType() == TripEvent.Type.FLIGHT;
            return new SharedItineraryRow(event.getId(), event.getType() == null ? "EVENT" : event.getType().name(),
                    event.getTitle(), RichTextHtml.cleanEventNote(event.getNotes()), event.getStart(), event.getEnd(),
                    flight ? detail(event, TripEvent.Detail.FROM) : "",
                    flight ? detail(event, TripEvent.Detail.TO) : "",
                    flight ? detail(event, TripEvent.Detail.FLIGHT_NUMBER) : "",
                    flight ? detail(event, TripEvent.Detail.DURATION) : "", "");
        }

        /** Whether the flight recorded any part of its route; one typed as free text draws no route line. */
        public boolean isRouted() {
            return !(from + to + flightNumber + duration).isEmpty();
        }

        private static String detail(final TripEvent event, final TripEvent.Detail which) {
            final String value = event.detail(which);
            return value == null ? "" : value.trim();
        }
    }
}
