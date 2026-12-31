package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/** The website's door onto shared itineraries: which page a link opens, and rows that carry no one's own data. */
public class SharedItineraryCommandsTest {

    private Person viewer;
    private Person subject;
    private Trip trip;
    private PersonCommands people;
    private SharedItineraryCommands commands;

    @BeforeMethod
    public void setUp() {
        viewer = new Person();
        subject = new Person();
        trip = Trip.builder().id("11111111-2222-3333-4444-555555555555")
                .people(List.of(viewer.getId(), subject.getId())).build();
        trip.setItinerarySharing(true);
        final TripEvent late = new TripEvent("evt-late", TripEvent.Type.EVENT, "Mass", "St. James",
                LocalDateTime.of(2027, 5, 4, 10, 0), null, null, null);
        final TripEvent early = new TripEvent("evt-early", null, "Flight", "notes",
                LocalDateTime.of(2027, 5, 3, 18, 0), null, null, null);
        late.getParticipants().add(subject.getId());
        late.getPrivNotes().put(subject.getId(), "aisle seat");
        early.getParticipants().add(subject.getId());
        trip.getTripEvents().add(late);
        trip.getTripEvents().add(early);
        trip.getTripEvents().add(new TripEvent("evt-not-his", TripEvent.Type.EVENT, "Other", null,
                LocalDateTime.of(2027, 5, 2, 9, 0), null, null, null));
        people = Mockito.mock(PersonCommands.class);
        Mockito.when(people.getPerson(viewer.getId())).thenReturn(viewer);
        Mockito.when(people.getPerson(subject.getId())).thenReturn(subject);
        final Caller caller = new Caller(viewer.getId(), false, AuditActor.system(), new PrivilegeCommands());
        commands = new SharedItineraryCommands(() -> caller, () -> people);
    }

    @Test
    public void aFellowTravelerIsLinkedToTheSharedPageAndGetsTheTripsRowsInDateOrder() {
        Assert.assertEquals(commands.access(trip, subject.getId()), "SHARED");
        Assert.assertEquals(commands.itineraryUrl(trip, subject.getId()),
                "/trip/sharedItinerary.jsf?trip=" + trip.getId() + "&id=" + subject.getId().getValue());
        final List<SharedItineraryCommands.SharedItineraryRow> rows = commands.rows(trip, subject.getId());
        Assert.assertEquals(rows.stream().map(SharedItineraryCommands.SharedItineraryRow::getId).toList(),
                List.of("evt-early", "evt-late"), "only the person's events, earliest first");
        Assert.assertEquals(rows.get(0).getType(), "EVENT", "an untyped event reads as an EVENT");
        Assert.assertEquals(rows.get(1).getNotes(), "St. James", "the EVENT's notes, never the private one");
    }

    /** An overnight flight the subject is on, with the parts the flight editor stores and a note of his own. */
    private TripEvent overnightFlight() {
        final TripEvent flight = new TripEvent("evt-flight", TripEvent.Type.FLIGHT, "PDX -> FCO", "On time",
                LocalDateTime.of(2027, 5, 5, 18, 0), LocalDateTime.of(2027, 5, 6, 13, 5), null, null);
        flight.setDetails(Map.of("from", "PDX", "to", "FCO", "flightNumber", " Alaska Airlines AS 123",
                "duration", "9h 10m", "fromZone", "America/Los_Angeles"));
        flight.getParticipants().add(subject.getId());
        flight.getPrivNotes().put(subject.getId(), "Seat 21C");
        trip.getTripEvents().add(flight);
        return flight;
    }

    private SharedItineraryCommands.SharedItineraryRow sharedRow(final String eventId) {
        return commands.rows(trip, subject.getId()).stream().filter(row -> eventId.equals(row.getId())).findFirst()
                .orElseThrow();
    }

    @Test
    public void aFlightCarriesTheRouteItsEventRecordsAndNothingOfThePersonsOwn() {
        overnightFlight();
        final SharedItineraryCommands.SharedItineraryRow flight = sharedRow("evt-flight");
        Assert.assertTrue(flight.isRouted());
        Assert.assertEquals(flight.getFrom(), "PDX");
        Assert.assertEquals(flight.getTo(), "FCO");
        Assert.assertEquals(flight.getFlightNumber(), "Alaska Airlines AS 123");
        Assert.assertEquals(flight.getDuration(), "9h 10m");
        Assert.assertEquals(flight.getMark(), "");
        Assert.assertFalse(flight.toString().contains("Seat 21C"), "his own note has no field to ride in");
        Assert.assertFalse(flight.toString().contains("Los_Angeles"), "the zone is the sweep's, not the page's");
    }

    @Test
    public void onlyAFlightHasARoute() {
        final TripEvent bus = new TripEvent("evt-bus", TripEvent.Type.GROUND, "Split -> Medjugorje", "Globtour",
                LocalDateTime.of(2027, 5, 6, 15, 0), LocalDateTime.of(2027, 5, 6, 17, 30), null, null);
        bus.setDetails(Map.of("from", "Split", "to", "Medjugorje", "carrier", "Globtour"));
        bus.getParticipants().add(subject.getId());
        trip.getTripEvents().add(bus);
        final TripEvent typed = new TripEvent("evt-typed", TripEvent.Type.FLIGHT, "Flight home", "typed by hand",
                LocalDateTime.of(2027, 5, 9, 6, 0), LocalDateTime.of(2027, 5, 9, 9, 0), null, null);
        typed.getParticipants().add(subject.getId());
        trip.getTripEvents().add(typed);
        Assert.assertFalse(sharedRow("evt-bus").isRouted(), "a ground leg's route stays in its title and notes");
        Assert.assertEquals(sharedRow("evt-bus").getFrom(), "");
        Assert.assertFalse(sharedRow("evt-typed").isRouted(), "a flight typed as free text recorded no route");
        Assert.assertFalse(sharedRow("evt-late").isRouted());
    }

    @Test
    public void theDaysRunFromTheFirstEventToTheLastAndAnOvernightFlightMarksWhereItLands() {
        overnightFlight();
        final List<ItineraryDays.Day<SharedItineraryCommands.SharedItineraryRow>> days =
                commands.days(trip, subject.getId());
        Assert.assertEquals(days.stream().map(ItineraryDays.Day::getKey).toList(),
                List.of("2027-05-03", "2027-05-04", "2027-05-05", "2027-05-06"));
        Assert.assertEquals(days.get(2).getLines().get(0).getId(), "evt-flight");
        final SharedItineraryCommands.SharedItineraryRow landing = days.get(3).getLines().get(0);
        Assert.assertEquals(landing.getMark(), ItineraryDays.ARRIVE);
        Assert.assertEquals(landing.getTo(), "FCO");
        Assert.assertEquals(landing.getTime(), "1:05 PM");
        Assert.assertNull(days.get(2).getNight(), "a shared day never names where the person sleeps");
    }

    @Test
    public void yourOwnItineraryLinksToTheFullPage() {
        Assert.assertEquals(commands.itineraryUrl(trip, viewer.getId()),
                "/trip/itinerary.jsf?trip=" + trip.getId() + "&id=" + viewer.getId().getValue());
    }

    @Test
    public void anOptedOutPersonHasNoLinkAndNoRows() {
        subject.getPrivacy().setItineraryShared(false);
        Assert.assertNull(commands.itineraryUrl(trip, subject.getId()));
        Assert.assertTrue(commands.rows(trip, subject.getId()).isEmpty());
        Assert.assertTrue(commands.days(trip, subject.getId()).isEmpty(), "and no days to draw");
    }

    @Test
    public void anOrgAdminOffTheRosterSeesNothing() {
        final Person admin = TenancyFixtures.savedPerson("ItinAdmin");
        final Organization org = TenancyFixtures.orgWithAdmin(admin);
        final Trip notMine = Trip.builder().id(trip.getId()).orgId(org.getId().getValue())
                .people(List.of(subject.getId())).build();
        notMine.setItinerarySharing(true);
        Mockito.when(people.getPerson(admin.getId())).thenReturn(admin);
        final SharedItineraryCommands asAdmin = new SharedItineraryCommands(
                () -> TenancyFixtures.callerFor(admin), () -> people);
        Assert.assertEquals(asAdmin.access(notMine, subject.getId()), "NONE",
                "administering the trip's organization is no part in the trip");
    }

    @Test
    public void anUnknownPersonOrTripIsNone() {
        final Person.Id ghost = Person.Id.from("ghost");
        Mockito.when(people.getPerson(ghost)).thenReturn(new Person());
        Assert.assertEquals(commands.access(trip, ghost), "NONE");
        Assert.assertEquals(commands.access(null, subject.getId()), "NONE");
        Assert.assertEquals(commands.access(trip, null), "NONE");
        Assert.assertTrue(commands.days(null, subject.getId()).isEmpty());
    }

    @Test
    public void anAnonymousCallerIsNone() {
        final Caller anonymous = new Caller(null, false, AuditActor.system(), new PrivilegeCommands());
        final SharedItineraryCommands asAnonymous = new SharedItineraryCommands(() -> anonymous, () -> people);
        Assert.assertEquals(asAnonymous.access(trip, subject.getId()), "NONE");
    }
}
