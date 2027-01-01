package org.paulsens.trip.action;

import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.util.RichText;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/** {@link NoteLimit}: how long a private event note may be, what counts, and what the limit leaves alone. */
public class NoteLimitTest {
    private static final String FULL = "n".repeat(NoteLimit.MAX);

    private static final Map<String, String> FIT = Map.of(
            "one below", FULL.substring(1),
            "at the limit", FULL,
            "escaped characters", "&amp;".repeat(NoteLimit.MAX),
            "no-break spaces between words", "a&nbsp;".repeat(NoteLimit.MAX / 2),
            "signs a client did not escape", "< ".repeat(NoteLimit.MAX / 2 - 1) + "<<",
            "emoji", "\uD83D\uDE00".repeat(NoteLimit.MAX),
            "three-byte letters", "\u20AC".repeat(NoteLimit.MAX),
            "a line break after every character", "<p>n</p>".repeat(NoteLimit.MAX / 2),
            "blank lines", "<p>n</p>" + "<p><br></p>".repeat(NoteLimit.MAX - 3) + "<p>n</p>",
            "formatting", "<p><strong>" + FULL.substring(20) + "</strong></p><ul><li>twenty more letters</li></ul>");

    private static final Map<String, String> TOO_LONG = Map.of(
            "one above", FULL + "n",
            "one line break above", "<p>" + FULL.substring(1) + "</p><p>n</p>",
            "one escaped character above", "&lt;".repeat(NoteLimit.MAX + 1),
            "few words in a lot of formatting", "<b><i>n</i></b>".repeat(5_000),
            "few words in long links",
            ("<a href=\"https://example.com/" + "\u010D".repeat(1_000) + "\">n</a>").repeat(40),
            "nothing but a long comment", "<!--" + " ".repeat(NoteLimit.MAX_RAW) + "-->",
            "far too long to read", "<a".repeat(1_000_000) + ">");

    private final TripCommands trips = new TripCommands();
    private Trip theTrip;
    private TripEvent event;
    private Person.Id who;

    @BeforeClass
    void beforeClass() {
        FakeData.reseed();
    }

    @BeforeMethod
    void setUp() {
        theTrip = FakeData.getFakeTrips().get(0);
        event = theTrip.getTripEvents().get(0);
        who = FakeData.getFakePeople().get(0).getId();
        event.getPrivNotes().remove(who);
    }

    @Test
    public void whatAPersonTypedUpToTheLimitIsKeptWhole() {
        FIT.forEach(this::assertKeptWhole);
    }

    private void assertKeptWhole(final String what, final String note) {
        final TripCommands.NoteOutcome outcome = trips.saveEventNoteById(theTrip, event.getId(), who, note);

        Assert.assertTrue(outcome.saved(), what + ": " + outcome.problem());
        Assert.assertNull(outcome.problem());
        Assert.assertEquals(stored(), RichTextHtml.cleanNote(RichText.paragraphsToBreaks(note)), what);
    }

    @Test(timeOut = 10_000)
    public void aLongerNoteIsRefusedAndTheStoredOneStays() {
        TOO_LONG.forEach(this::assertRefused);
    }

    private void assertRefused(final String what, final String note) {
        Assert.assertTrue(trips.saveEventNoteById(theTrip, event.getId(), who, "Seat 14C").saved());

        final TripCommands.NoteOutcome outcome = trips.saveEventNoteById(theTrip, event.getId(), who, note);

        Assert.assertFalse(outcome.saved(), what);
        Assert.assertTrue(outcome.tooLong(), what);
        Assert.assertTrue(outcome.problem().contains("too long to save"), outcome.problem());
        Assert.assertEquals(event.getPrivNotes().get(who), "Seat 14C", "the trip in hand is not changed either");
        Assert.assertEquals(stored(), "Seat 14C");
    }

    /** The count is given where it is what is over; markup over its own limit has no count a person could check. */
    @Test
    public void theReasonGivesTheCountThatIsOver() {
        Assert.assertEquals(NoteLimit.cleanedProblem(FULL + "nn"),
                "This note is too long to save: it has 10,002 characters, and a note holds at most 10,000.");
        Assert.assertEquals(NoteLimit.cleanedProblem("<b><i>n</i></b>".repeat(5_000)), NoteLimit.rawProblem(
                "n".repeat(NoteLimit.MAX_RAW + 1)));
        Assert.assertTrue(NoteLimit.rawProblem("n".repeat(NoteLimit.MAX_RAW + 1)).contains("formatting"));
    }

    /** The notes of one event share its row: each fits by itself, and the event takes them until its room is used. */
    @Test
    public void anEventTakesNotesUntilItsRoomIsUsed() {
        final Map<Person.Id, String> notes = event.getPrivNotes();
        final Map<Person.Id, String> before = Map.copyOf(notes);
        final String large = "<b>&nbsp;</b>".repeat(4_600);
        try {
            notes.clear();
            for (int i = 0; i < 5; i++) {
                final Person.Id each = Person.Id.newInstance();
                Assert.assertTrue(trips.saveEventNoteById(theTrip, event.getId(), each, large).saved());
            }
            Assert.assertTrue(trips.saveEventNoteById(theTrip, event.getId(), who, "Seat 14C").saved());
            final TripCommands.NoteOutcome full = trips.saveEventNoteById(theTrip, event.getId(), who, large);
            Assert.assertFalse(full.saved());
            Assert.assertTrue(full.tooLong());
            Assert.assertTrue(full.problem().contains("no room left"), full.problem());
            Assert.assertEquals(stored(), "Seat 14C");
            Assert.assertTrue(trips.saveEventNoteById(theTrip, event.getId(), who, "Seat 15C, aisle").saved());
        } finally {
            notes.clear();
            notes.putAll(before);
            trips.saveTrip(theTrip);
        }
    }

    /** What is counted is the row's own bytes, and an event over its room can still be corrected and emptied. */
    @Test
    public void aNoteThatTakesNoMoreRoomAlwaysFits() {
        final Person.Id other = Person.Id.newInstance();
        final String filled = "\"".repeat(NoteLimit.MAX_EVENT_BYTES / 2 - 10);
        Assert.assertNull(NoteLimit.roomProblem(Map.of(other, filled), who, "n".repeat(20)));
        Assert.assertNotNull(NoteLimit.roomProblem(Map.of(other, filled), who, "n".repeat(21)));
        Assert.assertNotNull(NoteLimit.roomProblem(Map.of(other, filled), who, "\u010D".repeat(11)));
        Assert.assertNotNull(NoteLimit.roomProblem(Map.of(other, filled), who, "\n".repeat(4)));

        final Map<Person.Id, String> over = Map.of(other, filled + filled, who, "Seat 14C");
        Assert.assertNull(NoteLimit.roomProblem(over, who, "Seat 15C"));
        Assert.assertNull(NoteLimit.roomProblem(over, who, ""));
        Assert.assertNotNull(NoteLimit.roomProblem(over, who, "Seat 15C, aisle"));
    }

    /** A full event names whom to ask in the words of the trip's kind: a conference has no "trip's organizer". */
    @Test
    public void aFullEventNamesTheOrganizerInTheKindsWords() {
        final Map<Person.Id, String> full = Map.of(Person.Id.newInstance(),
                "\"".repeat(NoteLimit.MAX_EVENT_BYTES / 2));
        Assert.assertEquals(NoteLimit.roomProblem(full, who, "n"),
                "This event has no room left for this note. Try a shorter one, or ask the trip's organizer.");
        Assert.assertEquals(NoteLimit.roomProblem(full, who, "n", TripKind.CONFERENCE),
                "This event has no room left for this note. Try a shorter one, or ask the conference's organizer.");
    }

    /** Only a missing event has no reason to show beside the text: a save that failed keeps the text for a retry. */
    @Test
    public void aFailedSaveIsToldFromAMissingEvent() {
        final TripCommands failing = Mockito.spy(trips);
        Mockito.doReturn(false).when(failing).saveTrip(theTrip);

        final TripCommands.NoteOutcome failed = failing.saveEventNoteById(theTrip, event.getId(), who, "Seat 14C");
        final TripCommands.NoteOutcome gone = failing.saveEventNoteById(theTrip, "no-such-event", who, "Seat 14C");

        Assert.assertFalse(failed.saved() || failed.tooLong());
        Assert.assertTrue(failed.problem().contains("could not be saved"), failed.problem());
        Assert.assertFalse(gone.saved() || gone.tooLong());
        Assert.assertNull(gone.problem());
    }

    /** A note from before the limit is read whole, and nothing else saved on its trip fails or changes it. */
    @Test
    public void aLongerStoredNoteStaysAsItIs() {
        final String old = FULL + FULL + " and <b>more</b>";
        final Person.Id other = FakeData.getFakePeople().get(1).getId();
        event.getPrivNotes().put(who, old);

        Assert.assertTrue(trips.saveTrip(theTrip));
        Assert.assertTrue(trips.saveEventNoteById(theTrip, event.getId(), other, "their own").saved());
        Assert.assertTrue(trips.updateEventParticipants(theTrip, event.getId(), List.of(other), List.of()));

        Assert.assertEquals(stored(), old);
        Assert.assertEquals(trips.getEventNote(theTrip, event.getId(), who), old);
        Assert.assertEquals(trips.noteHtml(event, who), old);
    }

    private String stored() {
        return DAO.getInstance().getTripEvent(event.getId(), Cached.NO).getPrivNotes().get(who);
    }
}
