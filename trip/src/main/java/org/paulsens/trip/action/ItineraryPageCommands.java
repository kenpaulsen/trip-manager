package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.paulsens.trip.action.ItineraryDays.Day;
import org.paulsens.trip.action.LodgingViews.ItineraryRow;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;

/**
 * The person's own itinerary page, day by day ({@code #{itineraryPage}}, {@code trip/itinerary.xhtml}). It adds
 * nothing to what the page may show: the rows are {@code lodging.itineraryRows}, already the person's own, and
 * who may open the page at all is {@link ItineraryAccess}'s answer, asked by the page before it comes here.
 */
@Named("itineraryPage")
@ApplicationScoped
public class ItineraryPageCommands {

    private final Supplier<PersonCommands> peopleSource;

    public ItineraryPageCommands() {
        this(PersonCommands::getPersonCommands);
    }

    /** Test seam: the people lookup needs a FacesContext. */
    ItineraryPageCommands(final Supplier<PersonCommands> peopleSource) {
        this.peopleSource = peopleSource;
    }

    /**
     * The rows as days. Each line gains the route its event records and the names of the people on it; a leg
     * that lands on a later day and a stay that ends leave a mark on that day; and each night of a stay the
     * person holds a reservation for is named on its day.
     */
    public List<Day<ItineraryLine>> days(final List<ItineraryRow> rows, final Trip trip) {
        if (rows == null || trip == null) {
            return new ArrayList<>();
        }
        final PersonCommands people = peopleSource.get();
        // One lookup per person for the whole page: the same roster is on nearly every event.
        final Map<Person.Id, String> names = new HashMap<>();
        final List<ItineraryLine> lines = new ArrayList<>();
        for (final ItineraryRow row : rows) {
            lines.add(new ItineraryLine(row, detailsOf(trip.getTripEvent(row.getId())),
                    namesOf(row, names, people)));
        }
        final List<Day<ItineraryLine>> days = ItineraryDays.group(lines, ItineraryPageCommands::endMark,
                trip.getStartDate());
        for (final Day<ItineraryLine> day : days) {
            markNight(day, lines);
        }
        return days;
    }

    private static Map<String, String> detailsOf(final TripEvent event) {
        return event == null ? null : event.getDetails();
    }

    private static List<String> namesOf(final ItineraryRow row, final Map<Person.Id, String> names,
            final PersonCommands people) {
        final List<String> out = new ArrayList<>();
        for (final Person.Id id : row.getParticipantIds()) {
            out.add(names.computeIfAbsent(id, key -> nameOf(people.getPerson(key))));
        }
        return out;
    }

    /** "Last, Preferred", the order the list of who is on an event has always used. */
    private static String nameOf(final Person person) {
        return Stream.of(person.getLast(), person.getPreferredName())
                .filter(part -> part != null && !part.isBlank())
                .collect(Collectors.joining(", "));
    }

    /** An overnight flight or ground leg lands, and a reserved stay ends, on a later day: both say so there. */
    private static ItineraryLine endMark(final ItineraryLine line) {
        if (!line.endsLater()) {
            return null;
        }
        if (line.isTravel()) {
            return line.marked(ItineraryDays.ARRIVE);
        }
        return line.isStay() ? line.marked(ItineraryDays.CHECKOUT) : null;
    }

    /**
     * Names the stay the person sleeps in on the day's date: the reservation whose nights include it, by
     * {@code Reservation.nightsBetween}'s rule (the arrival date counts, the departure date does not).
     */
    private static void markNight(final Day<ItineraryLine> day, final List<ItineraryLine> lines) {
        final LocalDate date = day.getDate();
        if (date == null) {
            return;
        }
        for (final ItineraryLine line : lines) {
            if (sleepsOn(line, date)) {
                day.setNight(line, (int) ChronoUnit.DAYS.between(line.getStart().toLocalDate(), date) + 1);
                return;
            }
        }
    }

    private static boolean sleepsOn(final ItineraryLine line, final LocalDate date) {
        return line.isStay() && line.getStart() != null && line.getEnd() != null
                && !date.isBefore(line.getStart().toLocalDate()) && date.isBefore(line.getEnd().toLocalDate());
    }
}
