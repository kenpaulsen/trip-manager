package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.action.ItineraryDays.Day;
import org.paulsens.trip.action.SharedItineraryCommands.SharedItineraryRow;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.model.TripEvent;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * An itinerary as days: every date from the first line to the last, the marks an overnight leg leaves where it
 * lands, and the words and stamps a line draws. Driven with the shared page's rows, the simplest line there is.
 */
public class ItineraryDaysTest {

    private static final LocalDateTime TRIP_START = LocalDateTime.of(2027, 5, 14, 0, 0);
    private static final LocalDateTime DEPARTS = LocalDateTime.of(2027, 5, 14, 18, 0);
    private static final LocalDateTime LANDS = LocalDateTime.of(2027, 5, 15, 13, 5);

    private static SharedItineraryRow row(final TripEvent.Type type, final String title, final LocalDateTime start,
            final LocalDateTime end) {
        return SharedItineraryRow.of(new TripEvent("evt-" + title, type, title, null, start, end, null, null));
    }

    private static SharedItineraryRow arrival(final SharedItineraryRow row) {
        return row.isTravel() && row.endsLater() ? row.withMark(ItineraryDays.ARRIVE) : null;
    }

    private static List<Day<SharedItineraryRow>> days(final SharedItineraryRow... rows) {
        return ItineraryDays.group(List.of(rows), ItineraryDaysTest::arrival, TRIP_START);
    }

    @Test
    public void everyDateFromTheFirstLineToTheLastIsADayAndAnOvernightLegMarksTheDayItLands() {
        final List<Day<SharedItineraryRow>> days = days(
                row(TripEvent.Type.FLIGHT, "Flight out", DEPARTS, LANDS),
                row(TripEvent.Type.EVENT, "Mass", LocalDateTime.of(2027, 5, 17, 10, 0),
                        LocalDateTime.of(2027, 5, 17, 11, 0)));
        Assert.assertEquals(days.stream().map(Day::getKey).toList(),
                List.of("2027-05-14", "2027-05-15", "2027-05-16", "2027-05-17"), "the free day is a day too");
        Assert.assertEquals(days.stream().map(Day::getCount).toList(), List.of(1, 0, 0, 1),
                "a mark is not an event of its day");
        Assert.assertEquals(days.stream().map(Day::getNumber).toList(), List.of(1, 2, 3, 4));
        final SharedItineraryRow mark = days.get(1).getLines().get(0);
        Assert.assertTrue(mark.isMarker());
        Assert.assertEquals(mark.getMark(), ItineraryDays.ARRIVE);
        Assert.assertEquals(mark.getAt(), LANDS, "a mark sits where its leg ends");
        Assert.assertEquals(mark.getTitle(), "Flight out");
        Assert.assertTrue(days.get(2).getLines().isEmpty());
        final Day<SharedItineraryRow> saturday = days.get(1);
        Assert.assertEquals(saturday.getTitle(), "Saturday, May 15");
        Assert.assertEquals(saturday.getWeekday(), "Sat");
        Assert.assertEquals(saturday.getDayOfMonth(), "15");
        Assert.assertEquals(saturday.getDate(), LANDS.toLocalDate());
        Assert.assertNull(saturday.getNight(), "only a page that knows a person's stays names a night");
        Assert.assertEquals(saturday.getNightNumber(), 0);
    }

    @Test
    public void aMarkReadsBeforeAnEventAtTheSameMomentAndTheRestKeepTheirOrder() {
        final List<Day<SharedItineraryRow>> days = days(
                row(TripEvent.Type.EVENT, "Welcome", LANDS, LANDS.plusHours(1)),
                row(TripEvent.Type.FLIGHT, "Flight out", DEPARTS, LANDS),
                row(TripEvent.Type.EVENT, "Also then", LANDS, LANDS.plusHours(2)));
        Assert.assertEquals(days.get(1).getLines().stream().map(line -> line.getMark() + line.getTitle()).toList(),
                List.of("ARRIVEFlight out", "Welcome", "Also then"));
    }

    @Test
    public void aMistypedYearDrawsNoEmptyDaysAcrossTheGap() {
        final List<Day<SharedItineraryRow>> days = days(
                row(TripEvent.Type.EVENT, "Mass", DEPARTS, DEPARTS.plusHours(1)),
                row(TripEvent.Type.EVENT, "Next year", DEPARTS.plusYears(1), DEPARTS.plusYears(1).plusHours(1)));
        Assert.assertEquals(days.size(), 2);
    }

    @Test
    public void aRowWithNoStartIsStillDrawnOnAnUndatedLastDay() {
        final TripEvent undated = new TripEvent("evt-undated", TripEvent.Type.EVENT, "Sometime", null, null, null,
                null, null);
        undated.setStart(null);
        final List<Day<SharedItineraryRow>> days = days(SharedItineraryRow.of(undated),
                row(TripEvent.Type.EVENT, "Mass", DEPARTS, DEPARTS.plusHours(1)));
        Assert.assertEquals(days.size(), 2);
        final Day<SharedItineraryRow> last = days.get(1);
        Assert.assertNull(last.getDate());
        Assert.assertEquals(last.getKey(), "");
        Assert.assertEquals(last.getTitle(), "");
        Assert.assertEquals(last.getWeekday(), "");
        Assert.assertEquals(last.getDayOfMonth(), "");
        Assert.assertEquals(last.getNumber(), 0);
        final SharedItineraryRow line = last.getLines().get(0);
        Assert.assertEquals(line.getTitle(), "Sometime");
        Assert.assertEquals(line.getStartStamp(), "");
        Assert.assertEquals(line.getTime(), "");
        Assert.assertEquals(line.getUntil(), "");
        Assert.assertFalse(line.endsLater());
    }

    @Test
    public void noRowsAreNoDays() {
        Assert.assertTrue(days().isEmpty());
    }

    @Test
    public void aDayBeforeTheTripOrWithNoTripStartCarriesNoNumber() {
        final SharedItineraryRow early = row(TripEvent.Type.FLIGHT, "Early flight", TRIP_START.minusDays(2),
                TRIP_START.minusDays(2).plusHours(3));
        Assert.assertEquals(days(early).get(0).getNumber(), 0);
        Assert.assertEquals(ItineraryDays.group(List.of(early), ItineraryDaysTest::arrival, null).get(0).getNumber(),
                0);
    }

    @Test
    public void anEndNobodyGaveIsNotShownAndLeavesNoArrival() {
        // An event is stored with an end three hours after its start when nobody gave one: the page must not
        // show that hour, mark an arrival on it, or hand it to the script as the line's end.
        final SharedItineraryRow talk = row(TripEvent.Type.EVENT, "Talk", DEPARTS, null);
        Assert.assertNull(talk.getGivenEnd());
        Assert.assertEquals(talk.getUntil(), "");
        Assert.assertEquals(talk.getEndStamp(), "");

        final LocalDateTime late = LocalDateTime.of(2027, 5, 14, 22, 30);
        final SharedItineraryRow redEye = row(TripEvent.Type.FLIGHT, "Red-eye", late, null);
        Assert.assertFalse(redEye.endsLater(), "the filler crosses midnight; nobody said the flight does");
        Assert.assertNull(arrival(redEye));
        Assert.assertEquals(days(redEye).size(), 1, "so it stays one line on one day");

        final SharedItineraryRow given = row(TripEvent.Type.EVENT, "Mass", DEPARTS, DEPARTS.plusHours(2));
        Assert.assertEquals(given.getGivenEnd(), DEPARTS.plusHours(2));
        Assert.assertEquals(given.getEndStamp(), "2027-05-14T20:00");

        final SharedItineraryRow shortStay = row(TripEvent.Type.LODGING, "Day room", DEPARTS, DEPARTS.plusHours(3));
        Assert.assertEquals(shortStay.getGivenEnd(), DEPARTS.plusHours(3), "a stay's end is always its check-out");
    }

    /** The line's "until" as a Spanish reader's request draws it. */
    private static String inSpanish(final SharedItineraryRow line) {
        return ScopedValue.where(RequestContext.SCOPE,
                RequestContext.system().withLocale(Locale.forLanguageTag("es"))).call(line::getUntil);
    }

    @Test
    public void aLineSaysWhenItEndsInTheWordsItsKindNeeds() {
        final SharedItineraryRow mass = row(TripEvent.Type.EVENT, "Mass", DEPARTS, DEPARTS.plusHours(1));
        Assert.assertEquals(mass.getTime(), "6:00 PM");
        Assert.assertEquals(mass.getUntil(), "until 7:00 PM");
        final SharedItineraryRow flight = row(TripEvent.Type.FLIGHT, "Flight out", DEPARTS, LANDS);
        Assert.assertEquals(flight.getUntil(), "until Sat 1:05 PM", "another day names its weekday");
        final SharedItineraryRow hotel = row(TripEvent.Type.LODGING, "Hotel", LANDS, LANDS.plusDays(8));
        Assert.assertEquals(hotel.getUntil(), "until May 23", "a stay ends on a date");
        // An hour and a date are two meanings, asked of the lines themselves so the two keys cannot be swapped:
        // Spanish has its own words for the hour ("fin: 19:00"), with no bare "hasta", and keeps "hasta" for a date.
        Assert.assertTrue(inSpanish(mass).startsWith("fin: "), inSpanish(mass));
        Assert.assertTrue(inSpanish(flight).startsWith("fin: "), inSpanish(flight));
        Assert.assertTrue(inSpanish(hotel).startsWith("hasta "), inSpanish(hotel));
        final SharedItineraryRow mark = flight.withMark(ItineraryDays.ARRIVE);
        Assert.assertEquals(mark.getUntil(), "", "a mark is one moment");
        Assert.assertEquals(mark.getTime(), "1:05 PM");
        final SharedItineraryRow instant = row(TripEvent.Type.EVENT, "Bell", DEPARTS, DEPARTS);
        Assert.assertEquals(instant.getUntil(), "", "an end that is not after the start is no end");
    }

    @Test
    public void theStampsAreFixedWidthLocalClockTimes() {
        final SharedItineraryRow flight = row(TripEvent.Type.FLIGHT, "Flight out", DEPARTS, LANDS);
        Assert.assertEquals(flight.getStartStamp(), "2027-05-14T18:00");
        Assert.assertEquals(flight.getEndStamp(), "2027-05-15T13:05");
        final SharedItineraryRow mark = flight.withMark(ItineraryDays.ARRIVE);
        Assert.assertEquals(mark.getStartStamp(), "2027-05-15T13:05", "a mark starts and ends where its leg ends");
        Assert.assertEquals(mark.getEndStamp(), "2027-05-15T13:05");
        Assert.assertEquals(ItineraryDays.stamp(LocalDateTime.of(2027, 1, 2, 3, 4, 59)), "2027-01-02T03:04");
        Assert.assertEquals(ItineraryDays.stamp(null), "");
    }

    @Test
    public void eachKindOfLineHasItsIconAndItsNameInWords() {
        final SharedItineraryRow flight = row(TripEvent.Type.FLIGHT, "Flight out", DEPARTS, LANDS);
        Assert.assertEquals(flight.getIcon(), "pi-send");
        Assert.assertEquals(flight.getTypeLabel(), "Flight");
        Assert.assertTrue(flight.isTravel());
        final SharedItineraryRow bus = row(TripEvent.Type.GROUND, "Bus", DEPARTS, DEPARTS.plusHours(2));
        Assert.assertEquals(bus.getIcon(), "pi-car");
        Assert.assertTrue(bus.isTravel());
        final SharedItineraryRow hotel = row(TripEvent.Type.LODGING, "Hotel", LANDS, LANDS.plusDays(8));
        Assert.assertEquals(hotel.getIcon(), "pi-home");
        Assert.assertEquals(hotel.getTypeLabel(), "Lodging");
        Assert.assertFalse(hotel.isTravel());
        Assert.assertEquals(row(null, "Mass", DEPARTS, DEPARTS.plusHours(1)).getIcon(), "pi-calendar");
        Assert.assertEquals(flight.withMark(ItineraryDays.ARRIVE).getIcon(), "pi-map-marker");
        Assert.assertEquals(hotel.withMark(ItineraryDays.CHECKOUT).getIcon(), "pi-sign-out");
        final SharedItineraryRow unknown = new SharedItineraryRow("evt-x", "CRUISE", "Cruise", "", DEPARTS, LANDS,
                "", "", "", "", "");
        Assert.assertEquals(unknown.getIcon(), "pi-calendar", "a type that is not one draws as a plain event");
        Assert.assertEquals(unknown.getTypeLabel(), "Event");
    }
}
