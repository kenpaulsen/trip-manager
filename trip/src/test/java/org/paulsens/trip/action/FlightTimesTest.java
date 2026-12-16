package org.paulsens.trip.action;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripReminder;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * When a flight leaves, as a moment ({@code docs/reminders.md}, "Flight times"): only ever from a time zone a
 * person chose for that flight, in the flight editor's menu. The sweep's own use of these is in
 * {@code ReminderSweepTest}.
 */
public class FlightTimesTest {
    private static final LocalDateTime LEAVES = LocalDateTime.of(2027, 5, 31, 6, 15);
    private static final Person.Id ANN = Person.Id.from(FakeData.ADMIN_PERSON_ID);

    private final TripCommands trips = new TripCommands();

    @BeforeClass
    void beforeClass() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    private static TripEvent flight(final LocalDateTime start, final String from, final String zone) {
        final TripEvent flight = new TripEvent(UUID.randomUUID().toString(), TripEvent.Type.FLIGHT, "Flight", null,
                start, start.plusHours(11), List.of(ANN), null);
        final Map<String, String> details = new HashMap<>();
        details.put(TripEvent.Detail.FROM.key(), from);
        if (zone != null) {
            details.put(TripEvent.Detail.FROM_ZONE.key(), zone);
        }
        flight.setDetails(details);
        return flight;
    }

    private static Trip tripWith(final TripEvent... events) {
        final Trip trip = Trip.builder().title("Flights " + UUID.randomUUID()).build();
        trip.getTripEvents().addAll(List.of(events));
        return trip;
    }

    @Test
    public void aFlightLeavesAtItsClockTimeInTheZoneSomeoneChose() {
        assertEquals(FlightTimes.leavesAt(flight(LEAVES, "PHX", "America/Phoenix")),
                Instant.parse("2027-05-31T13:15:00Z"));
        assertNull(FlightTimes.leavesAt(flight(LEAVES, "PHX", null)), "No zone, no moment: never a guess");
        assertNull(FlightTimes.leavesAt(flight(LEAVES, "PHX", "Mars/Olympus")));
        assertNull(FlightTimes.leavesAt(flight(LEAVES, "PHX", " ")));
        assertNull(FlightTimes.leavesAt(null));
        assertTrue(FlightTimes.isZone(" Europe/Zagreb "));
        assertFalse(FlightTimes.isZone(null));
        assertFalse(FlightTimes.isZone("Zagreb"));
    }

    @Test
    public void theFirstFlightIsTheEarliestByItsClockWhateverItsZone() {
        final TripEvent unzoned = flight(LEAVES, "PHX", null);
        final TripEvent later = flight(LEAVES.plusHours(5), "DFW", "America/Chicago");
        final Trip trip = tripWith(later, unzoned);
        final FlightTimes.First first = FlightTimes.firstFlight(trip, ANN);
        assertEquals(first.flight().getId(), unzoned.getId());
        assertNull(first.leaves(), "A first flight with no zone is not replaced by a later one that has one");
        assertNull(FlightTimes.firstFlight(trip, Person.Id.from("nobody")));
        assertNull(FlightTimes.firstFlight(tripWith(), ANN));
    }

    @Test
    public void aWindowNeverStaysOpenPastTheFlightForAMessageSentBeforeIt() {
        final Instant leaves = Instant.parse("2027-05-31T13:15:00Z");
        final TripReminder before = TripReminder.builder().anchor(TripReminder.Anchor.FIRST_FLIGHT)
                .offsetHours(-3).build();
        final FlightTimes.Window window = FlightTimes.windowOf(before, leaves);
        assertEquals(window.closes(), leaves);
        assertFalse(window.isOpenAt(leaves.minus(Duration.ofHours(4))));
        assertTrue(window.isOpenAt(leaves.minus(Duration.ofHours(3))));
        assertFalse(window.isOpenAt(leaves));
        assertTrue(window.isPastAt(leaves));
        assertFalse(window.isPastAt(leaves.minusSeconds(1)));

        final Trip trip = tripWith(flight(LEAVES, "PHX", "America/Phoenix"), flight(LEAVES, "PHX", null),
                new TripEvent(UUID.randomUUID().toString(), TripEvent.Type.EVENT, "Mass", null, LEAVES,
                        LEAVES.plusHours(1), List.of(ANN), null));
        assertTrue(FlightTimes.anyWindowOpen(trip, before, leaves.minus(Duration.ofHours(2))));
        assertFalse(FlightTimes.anyWindowOpen(trip, before, leaves.minus(Duration.ofHours(5))));
        assertFalse(FlightTimes.anyWindowOpen(tripWith(), before, leaves));
    }

    @Test
    public void theZoneMenuNamesACityAndItsClock() {
        final List<FlightTimes.ZoneChoice> choices = FlightTimes.zoneChoices(Locale.ENGLISH);
        assertTrue(choices.size() > 300);
        assertTrue(choices.stream().anyMatch(choice -> choice.id().equals("America/Los_Angeles")
                && choice.label().equals("Los Angeles, Pacific Time")), "Typing 'pacific' finds it");
        assertTrue(choices.stream().noneMatch(choice -> choice.id().startsWith("Etc/")
                || choice.id().equals("UTC") || choice.id().startsWith("SystemV/")), "Cities only");
        assertEquals(FlightTimes.labelOf("Europe/Zagreb", null), "Zagreb, Central European Time");
        assertTrue(FlightTimes.labelOf("Europe/Zagreb", Locale.forLanguageTag("es")).startsWith("Zagreb, "));
        assertEquals(FlightTimes.labelOf("Nowhere", Locale.ENGLISH), "Nowhere");
        assertEquals(FlightTimes.labelOf(null, Locale.ENGLISH), "");
        assertEquals(trips.flightZoneChoices().size(), choices.size());
    }

    @Test
    public void aKnownAirportOffersTheZoneAlreadyChosenForItOnThisTrip() {
        final Trip trip = tripWith(flight(LEAVES, "PHX", "America/Phoenix"), flight(LEAVES, "DFW", "Nonsense"),
                new TripEvent(UUID.randomUUID().toString(), TripEvent.Type.GROUND, "Bus", null, LEAVES,
                        LEAVES.plusHours(1), List.of(ANN), null));
        assertEquals(FlightTimes.zoneUsedFor(trip, " phx "), "America/Phoenix");
        assertNull(FlightTimes.zoneUsedFor(trip, "DFW"), "Only a real zone is ever offered");
        assertNull(FlightTimes.zoneUsedFor(trip, "ZAG"));
        assertNull(FlightTimes.zoneUsedFor(trip, " "));
        assertNull(FlightTimes.zoneUsedFor(trip, null));
        assertNull(FlightTimes.zoneUsedFor(null, "PHX"));

        final TripEventForm form = trips.eventFormFor(trip, "FLIGHT", null);
        form.setFrom("PHX");
        trips.suggestFlightZone(trip, form);
        assertEquals(form.getFromZone(), "America/Phoenix");
        // The airport was mistyped: the zone the page offered for it goes with it, as nobody chose it.
        form.setFrom("ZAG");
        trips.suggestFlightZone(trip, form);
        assertNull(form.getFromZone(), "a corrected airport does not keep the first airport's clock");
        form.setFrom("PHX");
        trips.suggestFlightZone(trip, form);
        assertEquals(form.getFromZone(), "America/Phoenix");
        form.setFromZone("Europe/Zagreb");
        trips.suggestFlightZone(trip, form);
        assertEquals(form.getFromZone(), "Europe/Zagreb", "A zone someone chose is never overwritten");
        trips.suggestFlightZone(trip, null);
    }

    @Test
    public void theEditorStoresTheZoneOnlyWhenItIsOne() {
        final Trip trip = tripWith();
        final TripEventForm form = trips.eventFormFor(trip, "FLIGHT", null);
        form.setTitle("PHX to SPU");
        form.setStart(LEAVES);
        form.setEnd(LEAVES.plusHours(11));
        form.setFrom("PHX");
        form.setTo("SPU");
        form.setFlightNumber("AA 100");
        form.setFromZone("America/Phoenix");
        TestFaces.growlsOf(new HashMap<>(), () -> assertTrue(trips.saveEventForm(trip, form)));
        final TripEvent stored = trip.getTripEvents().get(0);
        assertEquals(stored.detail(TripEvent.Detail.FROM_ZONE), "America/Phoenix");
        assertEquals(FlightTimes.leavesAt(stored), Instant.parse("2027-05-31T13:15:00Z"));

        final TripEventForm edit = trips.eventFormFor(trip, null, stored.getId());
        assertEquals(edit.getFromZone(), "America/Phoenix", "The editor reopens on the stored zone");
        edit.setFromZone("<script>");
        TestFaces.growlsOf(new HashMap<>(), () -> assertTrue(trips.saveEventForm(trip, edit)));
        assertNull(trip.getTripEvents().get(0).detail(TripEvent.Detail.FROM_ZONE), "A posted value is input");
    }

    /** Every ledger outcome has a place on the page; one that is new to an old page reads as "Sending". */
    @Test
    public void everyLedgerOutcomeIsAStateOfThePage() {
        assertEquals(ReminderBoard.State.of(ReminderSend.Outcome.SENT), ReminderBoard.State.SENT);
        assertEquals(ReminderBoard.State.of(ReminderSend.Outcome.FAILED), ReminderBoard.State.FAILED);
        assertEquals(ReminderBoard.State.of(ReminderSend.Outcome.NO_ADDRESS), ReminderBoard.State.NO_ADDRESS);
        assertEquals(ReminderBoard.State.of(ReminderSend.Outcome.MISSED), ReminderBoard.State.MISSED);
        assertEquals(ReminderBoard.State.of(ReminderSend.Outcome.CLEARED), ReminderBoard.State.CLEARED);
        assertEquals(ReminderBoard.State.of(ReminderSend.Outcome.CLAIMED), ReminderBoard.State.SENDING);
        assertEquals(ReminderBoard.State.NO_ADDRESS.segment(), "attention");
        assertEquals(ReminderBoard.State.NO_FLIGHT.segment(), "noflight");
        assertEquals(ReminderBoard.State.NO_FLIGHT.styleClass(), "noflight");
        for (final ReminderBoard.State state : ReminderBoard.State.values()) {
            assertFalse(org.paulsens.trip.model.EnumLabels.of(state).contains("???"), state.name());
        }
    }
}
