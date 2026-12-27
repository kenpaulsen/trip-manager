package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.action.ItineraryDays.Day;
import org.paulsens.trip.action.LodgingViews.ItineraryRow;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The person's own itinerary, day by day: the rows the lodging bean built, each with its event's route and the
 * names of the people on it, the marks where a leg lands and a stay ends, and the night each day belongs to.
 */
public class ItineraryPageCommandsTest {

    private static final LocalDateTime DEPARTS = LocalDateTime.of(2027, 5, 14, 18, 0);
    private static final LocalDateTime LANDS = LocalDateTime.of(2027, 5, 15, 13, 5);
    private static final LocalDateTime CHECK_IN = LocalDateTime.of(2027, 5, 15, 15, 0);
    private static final LocalDateTime CHECK_OUT = LocalDateTime.of(2027, 5, 18, 10, 0);

    private Person maria;
    private Person ken;
    private Trip trip;
    private PersonCommands people;
    private ItineraryPageCommands page;

    @BeforeMethod
    public void setUp() {
        maria = new Person();
        maria.setFirst("Maria");
        maria.setLast("Lindqvist");
        ken = new Person();
        ken.setFirst("Kenneth");
        ken.setNickname("Ken");
        ken.setLast("Paulsen");
        trip = Trip.builder().id("11111111-2222-3333-4444-555555555555").startDate(DEPARTS)
                .people(List.of(maria.getId(), ken.getId())).build();
        people = Mockito.mock(PersonCommands.class);
        Mockito.when(people.getPerson(maria.getId())).thenReturn(maria);
        Mockito.when(people.getPerson(ken.getId())).thenReturn(ken);
        page = new ItineraryPageCommands(() -> people);
    }

    /** A trip event and the row the lodging bean would hand the page for it. */
    private ItineraryRow rowFor(final TripEvent.Type type, final String title, final LocalDateTime start,
            final LocalDateTime end, final Map<String, String> details) {
        final TripEvent event = new TripEvent("evt-" + title, type, title, null, start, end, null, null);
        event.setDetails(details);
        trip.getTripEvents().add(event);
        return row(event.getId(), type.name(), title, start, end);
    }

    private static ItineraryRow row(final String id, final String type, final String title,
            final LocalDateTime start, final LocalDateTime end) {
        final ItineraryRow row = new ItineraryRow();
        row.setId(id);
        row.setType(type);
        row.setTitle(title);
        row.setEffectiveStart(start);
        row.setEffectiveEnd(end);
        return row;
    }

    private static ItineraryRow reserved(final ItineraryRow row, final String reservationId) {
        row.setReservationId(reservationId);
        return row;
    }

    private static Map<String, String> details(final String... pairs) {
        final Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put(pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private static List<ItineraryLine> linesOf(final List<Day<ItineraryLine>> days) {
        return days.stream().flatMap(day -> day.getLines().stream()).toList();
    }

    @Test
    public void aFlightCarriesItsRouteAndAGroundLegItsCarrier() {
        final ItineraryRow flight = rowFor(TripEvent.Type.FLIGHT, "PDX -> FCO", DEPARTS, DEPARTS.plusHours(4),
                details("from", "PDX", "to", "FCO", "flightNumber", " Alaska Airlines AS 123 ", "duration", "9h 10m",
                        "fromZone", "America/Los_Angeles"));
        final ItineraryRow bus = rowFor(TripEvent.Type.GROUND, "Split -> Medjugorje", DEPARTS.plusHours(5),
                DEPARTS.plusHours(5).plusMinutes(30), details("from", "Split", "to", "Medjugorje", "carrier",
                        "Globtour"));
        final ItineraryRow talk = rowFor(TripEvent.Type.EVENT, "Talk", DEPARTS.plusMinutes(1),
                DEPARTS.plusMinutes(30), details("presenter", "Fr. Leon", "location", "Hall"));
        final ItineraryRow typed = rowFor(TripEvent.Type.FLIGHT, "Flight home", DEPARTS.plusHours(1),
                DEPARTS.plusHours(2), null);

        final List<ItineraryLine> lines = linesOf(page.days(List.of(flight, bus, talk, typed), trip));
        final ItineraryLine first = lines.get(0);
        Assert.assertTrue(first.isRouted());
        Assert.assertEquals(first.getFrom(), "PDX");
        Assert.assertEquals(first.getTo(), "FCO");
        Assert.assertEquals(first.getFlightNumber(), "Alaska Airlines AS 123");
        Assert.assertEquals(first.getDuration(), "9h 10m");
        Assert.assertEquals(first.getCarrier(), "");
        Assert.assertEquals(first.getIcon(), "pi-send");
        final ItineraryLine agenda = lines.get(1);
        Assert.assertEquals(agenda.getTitle(), "Talk");
        Assert.assertFalse(agenda.isRouted(), "a presenter and a room are not a route");
        Assert.assertFalse(lines.get(2).isRouted(), "a flight typed as free text recorded no route");
        final ItineraryLine ground = lines.get(3);
        Assert.assertEquals(ground.getCarrier(), "Globtour");
        Assert.assertEquals(ground.getFrom(), "Split");
        Assert.assertEquals(ground.getFlightNumber(), "");
    }

    @Test
    public void aRowWhoseEventLeftTheTripStillDraws() {
        final ItineraryRow orphan = row("evt-gone", "FLIGHT", "Gone", DEPARTS, DEPARTS.plusHours(2));
        orphan.setNotes("<p>Gate B</p>");
        orphan.setPrivNote("Seat 21C");
        final ItineraryLine line = linesOf(page.days(List.of(orphan), trip)).get(0);
        Assert.assertFalse(line.isRouted());
        Assert.assertEquals(line.getId(), "evt-gone");
        Assert.assertEquals(line.getNotes(), "<p>Gate B</p>", "the row's cleaned notes pass through as they are");
        Assert.assertEquals(line.getPrivNote(), "Seat 21C");
        Assert.assertSame(line.getRow(), orphan);
        Assert.assertTrue(line.isFirstStay());
        Assert.assertEquals(line.getMark(), "");
    }

    @Test
    public void theNamesAreLastThenPreferredInTheEventsOrderAndEachPersonIsLookedUpOnce() {
        final Person nameless = new Person();
        Mockito.when(people.getPerson(nameless.getId())).thenReturn(nameless);
        final ItineraryRow mass = row("evt-mass", "EVENT", "Mass", DEPARTS, DEPARTS.plusHours(1));
        mass.getParticipantIds().addAll(List.of(ken.getId(), maria.getId(), nameless.getId()));
        final ItineraryRow dinner = row("evt-dinner", "EVENT", "Dinner", DEPARTS.plusHours(2), DEPARTS.plusHours(3));
        dinner.getParticipantIds().add(maria.getId());

        final List<ItineraryLine> lines = linesOf(page.days(List.of(mass, dinner), trip));
        Assert.assertEquals(lines.get(0).getPeople(), List.of("Paulsen, Ken", "Lindqvist, Maria", ""));
        Assert.assertEquals(lines.get(0).getPeopleTitle(), "Paulsen, Ken; Lindqvist, Maria; ");
        Assert.assertEquals(lines.get(1).getPeople(), List.of("Lindqvist, Maria"));
        Mockito.verify(people, Mockito.times(1)).getPerson(maria.getId());
    }

    @Test
    public void anOvernightLegAndAReservedStayMarkTheDayTheyEnd() {
        final ItineraryRow flight = rowFor(TripEvent.Type.FLIGHT, "PDX -> FCO", DEPARTS, LANDS,
                details("from", "PDX", "to", "FCO", "flightNumber", "AS 123"));
        flight.getParticipantIds().add(maria.getId());
        final ItineraryRow stay = reserved(rowFor(TripEvent.Type.LODGING, "Pansion Marija", CHECK_IN, CHECK_OUT,
                null), "res-1");
        final ItineraryRow unreserved = rowFor(TripEvent.Type.LODGING, "Group hotel", CHECK_IN, CHECK_OUT, null);
        final ItineraryRow retreat = rowFor(TripEvent.Type.EVENT, "Retreat", CHECK_IN, CHECK_OUT, null);

        final List<Day<ItineraryLine>> days = page.days(List.of(flight, stay, unreserved, retreat), trip);
        Assert.assertEquals(days.stream().map(Day::getKey).toList(),
                List.of("2027-05-14", "2027-05-15", "2027-05-16", "2027-05-17", "2027-05-18"));
        final ItineraryLine landing = days.get(1).getLines().get(0);
        Assert.assertEquals(landing.getMark(), ItineraryDays.ARRIVE);
        Assert.assertEquals(landing.getTo(), "FCO", "the mark names where the leg lands");
        Assert.assertEquals(landing.getStart(), DEPARTS);
        Assert.assertEquals(landing.getEnd(), LANDS);
        Assert.assertFalse(landing.isFirstStay(), "what the event says shows on its own line, not on its mark");
        Assert.assertTrue(landing.getPeople().isEmpty());
        Assert.assertEquals(days.get(1).getCount(), 3, "the stay and the two unreserved lines start that day");
        final List<ItineraryLine> lastDay = days.get(4).getLines();
        Assert.assertEquals(lastDay.size(), 1, "only the reserved stay checks out: the others have no stay to end");
        Assert.assertEquals(lastDay.get(0).getMark(), ItineraryDays.CHECKOUT);
        Assert.assertEquals(lastDay.get(0).getTitle(), "Pansion Marija");
        Assert.assertEquals(lastDay.get(0).getIcon(), "pi-sign-out");
    }

    @Test
    public void eachNightOfAReservedStayIsNamedOnItsDay() {
        final ItineraryRow first = reserved(rowFor(TripEvent.Type.LODGING, "Pansion Marija", CHECK_IN,
                CHECK_IN.plusDays(1).withHour(10), null), "res-1");
        final ItineraryRow second = reserved(row(first.getId(), "LODGING", "Pansion Marija", CHECK_IN.plusDays(2),
                CHECK_OUT.plusDays(2)), "res-2");
        second.setFirstStay(false);

        final List<Day<ItineraryLine>> days = page.days(List.of(first, second), trip);
        Assert.assertEquals(days.stream().map(Day::getKey).toList(), List.of("2027-05-15", "2027-05-16",
                "2027-05-17", "2027-05-18", "2027-05-19", "2027-05-20"));
        Assert.assertSame(days.get(0).getNight().getRow(), first);
        Assert.assertEquals(days.get(0).getNightNumber(), 1);
        Assert.assertNull(days.get(1).getNight(), "the night away between two stays is nobody's reservation");
        Assert.assertSame(days.get(2).getNight().getRow(), second);
        Assert.assertEquals(days.get(2).getNightNumber(), 1);
        Assert.assertEquals(days.get(4).getNightNumber(), 3);
        Assert.assertNull(days.get(5).getNight(), "the departure date is not a night");
        Assert.assertFalse(days.get(2).getLines().get(0).isFirstStay(), "the second stay repeats nothing");
    }

    @Test
    public void aStayWithNoDatesNamesNoNight() {
        final ItineraryRow undated = reserved(row("evt-x", "LODGING", "Somewhere", null, null), "res-9");
        final ItineraryRow mass = row("evt-mass", "EVENT", "Mass", DEPARTS, DEPARTS.plusHours(1));
        final List<Day<ItineraryLine>> days = page.days(List.of(undated, mass), trip);
        Assert.assertEquals(days.size(), 2);
        Assert.assertNull(days.get(0).getNight());
        Assert.assertNull(days.get(1).getDate(), "the undated stay is still drawn, last");
        Assert.assertNull(days.get(1).getNight());
    }

    @Test
    public void noRowsOrNoTripIsNoDays() {
        Assert.assertTrue(page.days(null, trip).isEmpty());
        Assert.assertTrue(page.days(List.of(), trip).isEmpty());
        Assert.assertTrue(page.days(List.of(row("evt-x", "EVENT", "Mass", DEPARTS, LANDS)), null).isEmpty());
    }

    @Test
    public void theBeanBuildsWithItsOwnPeopleLookup() {
        Assert.assertTrue(new ItineraryPageCommands().days(List.of(), trip).isEmpty());
    }
}
