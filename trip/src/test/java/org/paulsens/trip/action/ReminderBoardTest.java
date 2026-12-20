package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.reminder.TriggeredSend;
import org.paulsens.trip.reminder.TripTriggers;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.Scheduler;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The Messages page's reading of a trip ({@code docs/reminders.md}, "The page"): the three shapes of message as
 * rows, the people under each with where their copy stands, and the one thing a facilitator can do for one person
 * (send, release, send again). Everything is driven through the bean the page calls.
 */
public class ReminderBoardTest {
    private static final Instant NOW = Instant.parse("2027-03-03T17:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2027, 3, 3);
    private static final LocalDateTime START = LocalDateTime.of(2027, 6, 1, 8, 0);

    private final List<String> mailedTo = new CopyOnWriteArrayList<>();
    private volatile boolean mailWorks = true;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void setUp() {
        mailedTo.clear();
        mailWorks = true;
    }

    // ------------------------------------------------------------------ fixtures

    /** The site's settings with scheduled sending on or off; everything else at its default. */
    private static ConfigCommands sending(final boolean on) {
        return new ConfigCommands() {
            @Override
            public boolean getBoolean(final String name, final boolean defaultValue) {
                return "reminders.enabled".equals(name) ? on : defaultValue;
            }
        };
    }

    private boolean fakeMail(final String from, final String to, final String replyTo, final String subject,
            final String body, final AuditActor who) {
        return mailWorks && mailedTo.add(to);
    }

    private ReminderCommands bean(final Instant now, final boolean sendingOn) {
        return new ReminderCommands(TestCallers::siteAdmin, AuditCommands::new,
                () -> ReminderSender.forTest(this::fakeMail, () -> now), new ReminderRecipients(), () -> now,
                () -> sending(sendingOn), () -> DAO.getInstance().getCacheClient());
    }

    private ReminderCommands on() {
        return bean(NOW, true);
    }

    private ReminderCommands off() {
        return bean(NOW, false);
    }

    private static Trip newTrip() throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Board trip")
                .startDate(START).endDate(START.plusDays(9)).people(new ArrayList<>()).build();
        trip.setOrgId(FakeData.CFPW_ORG_ID);
        assertTrue(DAO.getInstance().saveTrip(trip));
        return trip;
    }

    private static Person traveler(final Trip trip, final String first, final Registration.Status status)
            throws IOException {
        final Person person = new Person();
        person.setFirst(first);
        person.setLast("Board");
        person.setEmail(first.toLowerCase() + "." + RandomData.genAlpha(10) + "@example.com");
        assertTrue(DAO.getInstance().savePerson(person));
        assertTrue(DAO.getInstance().saveRegistration(new Registration(trip.getId(), person.getId(),
                START.minusDays(90), status, new HashMap<>())));
        return person;
    }

    private static void flight(final Trip trip, final Person person, final LocalDateTime leaves, final String zone)
            throws IOException {
        final TripEvent flight = trip.getTripEvent(trip.addTripEvent(TripEvent.Type.FLIGHT,
                "PHX -> SPU " + UUID.randomUUID(), null, leaves, leaves.plusHours(11)));
        flight.joinTripEvent(person.getId());
        if (zone != null) {
            flight.setDetails(new HashMap<>(Map.of(TripEvent.Detail.FROM_ZONE.key(), zone)));
        }
        assertTrue(DAO.getInstance().saveTrip(trip));
    }

    private static ReminderViews.Form form(final String name) {
        final ReminderViews.Form form = new ReminderViews.Form();
        form.setName(name);
        form.setSubject("About {{tripTitle}}");
        form.setBody("<p>Hi {{firstName}}</p>");
        return form;
    }

    private static ReminderViews.Form dated(final String name, final LocalDate date) {
        final ReminderViews.Form form = form(name);
        form.setAnchor("FIXED_DATE");
        form.setFixedDate(date);
        return form;
    }

    private static ReminderViews.Form flightForm(final int hours) {
        final ReminderViews.Form form = form("Flight check-in");
        form.setAnchor("FIRST_FLIGHT");
        form.setUnit("HOURS");
        form.setDays(hours);
        return form;
    }

    private static ReminderViews.Form actionForm(final String action, final int waitDays) {
        final ReminderViews.Form form = form("Welcome");
        form.setAnchor("ACTION");
        form.setAction(action);
        form.setUnit("DAYS");
        form.setDays(waitDays);
        return form;
    }

    private String saved(final Trip trip, final ReminderViews.Form form) {
        assertTrue(on().save(trip.getId(), form), form.getProblem());
        return form.getId();
    }

    private String approved(final Trip trip, final ReminderViews.Form form) {
        final String id = saved(trip, form);
        assertTrue(on().approve(trip.getId(), id, on().review(trip.getId(), id).getHash()));
        return id;
    }

    private static TripReminder stored(final Trip trip, final String id) {
        return DAO.getInstance().getReminderPlan(trip.getId()).orElseThrow().reminder(id);
    }

    private static ReminderViews.PersonLine lineOf(final ReminderViews.People people, final Person person) {
        return people.getLines().stream().filter(line -> line.getPersonId().equals(person.getId().getValue()))
                .findFirst().orElse(null);
    }

    private static List<String> segments(final ReminderViews.People people) {
        return people.getSegments().stream().map(seg -> seg.getLabel() + " (" + seg.getCount() + ")").toList();
    }

    private long mails(final Person person) {
        return mailedTo.stream().filter(person.getEmail()::equals).count();
    }

    // ------------------------------------------------------------------ a dated message

    @Test
    public void aDatedMessageListsItsAudienceUntilItRunsAndThenItsLedger() throws IOException {
        final Trip trip = newTrip();
        final Person ann = traveler(trip, "Ann", Registration.Status.CONFIRMED);
        final Person bob = traveler(trip, "Bob", Registration.Status.CONFIRMED);
        traveler(trip, "Pat", Registration.Status.PENDING);
        final String id = saved(trip, dated("Hello", TODAY));

        ReminderViews.People people = on().board(trip.getId()).people(id);
        assertEquals(people.getTotal(), 2, "The pending registrant is not in this audience");
        assertEquals(segments(people), List.of("All (2)", "Not approved (2)"));
        assertEquals(lineOf(people, ann).getAction(), "", "An unapproved message sends to nobody");
        assertEquals(lineOf(people, ann).getActionLabel(), "", "no button, so no label");
        assertEquals(lineOf(people, ann).getActionConfirm(), "");

        assertTrue(on().approve(trip.getId(), id, on().review(trip.getId(), id).getHash()));
        people = on().board(trip.getId()).people(id);
        assertEquals(segments(people), List.of("All (2)", "Still to come (2)"));
        assertEquals(lineOf(people, ann).getWhenIso(), NOW.toString(), "9 AM Pacific, as an instant for the reader");
        assertEquals(lineOf(people, ann).getStateClass(), "coming");
        final ReminderViews.Row waiting = on().board(trip.getId()).getDatedRows().get(0);
        assertFalse(waiting.isPaused());
        assertEquals(waiting.getWhenIso(), NOW.toString());
        assertEquals(waiting.getWhenSub(), "On Mar 3, 2027");
        assertTrue(on().board(trip.getId()).getEachRows().isEmpty());

        // With scheduled sending off the same message says so, and promises nothing.
        final ReminderViews.People paused = off().board(trip.getId()).people(id);
        assertEquals(segments(paused), List.of("All (2)", "Sending is off (2)"));
        assertEquals(lineOf(paused, ann).getStateClass(), "off");
        assertEquals(lineOf(paused, ann).getNote(), "when it would go");
        assertTrue(off().board(trip.getId()).getDatedRows().get(0).isPaused());

        assertTrue(on().sendNow(trip.getId(), id));
        final Person late = traveler(trip, "Late", Registration.Status.CONFIRMED);
        people = on().board(trip.getId()).people(id);
        assertEquals(people.getSent(), 2);
        assertEquals(people.getTotal(), 2, "Counted from the ledger: someone who joined later is not owed a copy");
        assertNull(lineOf(people, late));
        assertEquals(segments(people), List.of("All (2)", "Sent (2)"));
        assertEquals(lineOf(people, bob).getAction(), "again");
        assertEquals(lineOf(people, bob).getActionLabel(), "Resend");
        assertEquals(lineOf(people, bob).getActionConfirm(),
                "Send this message again to: " + lineOf(people, bob).getName() + "?");
        assertEquals(lineOf(people, bob).getNote(), "sent by hand");
        assertEquals(lineOf(people, bob).getTo(), bob.getEmail());
        assertFalse(off().board(trip.getId()).getDatedRows().get(0).isPaused(), "It has gone: off changes nothing");
        assertEquals(on().board(trip.getId()).getDatedRows().get(0).getStatusHint(), "");
    }

    @Test
    public void aSecondCopyGoesOnlyWhenAskedForAndIsMarked() throws IOException {
        final Trip trip = newTrip();
        final Person ann = traveler(trip, "Ann", Registration.Status.CONFIRMED);
        final Person bob = traveler(trip, "Bob", Registration.Status.CONFIRMED);
        final String id = approved(trip, dated("Hello", TODAY));
        assertTrue(on().sendNow(trip.getId(), id));
        assertTrue(on().sendNow(trip.getId(), id), "Send to anyone missed: nobody was");
        assertEquals(mails(ann), 1);

        assertTrue(on().personAction(trip.getId(), "again", id, ann.getId().getValue(), ""));
        assertEquals(mails(ann), 2);
        assertEquals(mails(bob), 1, "Only the person asked for");
        final ReminderViews.People people = on().board(trip.getId()).people(id);
        assertEquals(people.getSent(), 2);
        assertEquals(people.getTotal(), 2, "A second copy is not a second person");
        assertEquals(lineOf(people, ann).getNote(), "sent again");
        assertEquals(lineOf(people, ann).getAction(), "again");

        // Not to someone who is not (or no longer) in the audience, and never for an unapproved message.
        final Person stranger = traveler(trip, "Sam", Registration.Status.PENDING);
        assertFalse(on().personAction(trip.getId(), "again", id, stranger.getId().getValue(), ""));
        assertFalse(on().personAction(trip.getId(), "send", id, "", ""));
        assertFalse(on().personAction(trip.getId(), "nonsense", id, ann.getId().getValue(), ""));
        assertTrue(on().withdraw(trip.getId(), id));
        assertFalse(on().personAction(trip.getId(), "again", id, ann.getId().getValue(), ""));
        assertEquals(lineOf(on().board(trip.getId()).people(id), ann).getAction(), "",
                "No Resend is offered that would be refused");
        assertEquals(mails(ann), 2);
        final ReminderCommands outsider = new ReminderCommands(() -> TestCallers.person(stranger.getId()));
        assertFalse(outsider.personAction(trip.getId(), "again", id, ann.getId().getValue(), ""));
        assertTrue(outsider.board(trip.getId()).getRows().isEmpty());
        assertEquals(outsider.board(trip.getId()).people(id).getTotal(), 0);
        assertTrue(outsider.earlierSends(trip.getId(), outsider.board(trip.getId())).isEmpty());
    }

    @Test
    public void aFailedSendIsReleasedThenSentToThatOnePerson() throws IOException {
        final Trip trip = newTrip();
        final Person ann = traveler(trip, "Ann", Registration.Status.CONFIRMED);
        final Person bob = traveler(trip, "Bob", Registration.Status.CONFIRMED);
        final String id = approved(trip, dated("Flaky", TODAY));
        mailWorks = false;
        assertFalse(on().sendNow(trip.getId(), id) && mails(ann) > 0);
        mailWorks = true;

        ReminderViews.People people = on().board(trip.getId()).people(id);
        assertEquals(people.getSent(), 0);
        assertEquals(people.getAttention(), 2);
        assertEquals(segments(people), List.of("All (2)", "Needs attention (2)"));
        final ReminderViews.PersonLine failed = lineOf(people, ann);
        assertEquals(failed.getStateLabel(), "Failed");
        assertEquals(failed.getAction(), "allow");
        assertEquals(failed.getActionLabel(), "Allow resend");
        assertEquals(failed.getActionConfirm(),
                "Release this failed send so this traveler can be sent the message again?");
        assertEquals(on().board(trip.getId()).getDatedRows().get(0).getStatusHint(),
                "2 did not go: open the row to see who.");

        assertFalse(on().personAction(trip.getId(), "send", id, ann.getId().getValue(), ""),
                "A failed send is released first: nothing retries it by accident");
        assertTrue(on().personAction(trip.getId(), "allow", id, ann.getId().getValue(), failed.getKey()));
        assertFalse(on().personAction(trip.getId(), "allow", id, ann.getId().getValue(), failed.getKey()),
                "Already released");
        people = on().board(trip.getId()).people(id);
        assertEquals(lineOf(people, ann).getStateLabel(), "Not sent");
        assertEquals(lineOf(people, ann).getAction(), "send");
        assertEquals(lineOf(people, ann).getActionLabel(), "Send now");
        assertEquals(lineOf(people, ann).getActionConfirm(),
                "Send this message now to: " + lineOf(people, ann).getName() + "?");
        assertEquals(people.getTotal(), 2, "A released send stays listed: the person is still owed the message");

        assertTrue(on().personAction(trip.getId(), "send", id, ann.getId().getValue(), ""));
        assertEquals(mails(ann), 1);
        assertEquals(mails(bob), 0, "Bob's failed send was not released");
        people = on().board(trip.getId()).people(id);
        assertEquals(people.getSent(), 1);
        assertEquals(lineOf(people, ann).getStateLabel(), "Sent");
        assertFalse(on().personAction(trip.getId(), "send", id, ann.getId().getValue(), ""),
                "Sent: a second copy is the Resend action, not this one");
        assertEquals(mails(ann), 1);
    }

    // ------------------------------------------------------------------ each traveler's first flight

    @Test
    public void aFlightMessageShowsEachTravelerTheirOwnMoment() throws IOException {
        final Trip trip = newTrip();
        final Person ann = traveler(trip, "Ann", Registration.Status.CONFIRMED);
        final Person bob = traveler(trip, "Bob", Registration.Status.CONFIRMED);
        final Person cal = traveler(trip, "Cal", Registration.Status.CONFIRMED);
        // 6:15 AM in Phoenix on May 31 is 13:15 UTC: 25 hours before is 12:15 UTC on May 30.
        flight(trip, ann, LocalDateTime.of(2027, 5, 31, 6, 15), "America/Phoenix");
        flight(trip, bob, LocalDateTime.of(2027, 5, 31, 7, 0), null);

        final ReminderViews.Form zero = flightForm(0);
        assertFalse(on().save(trip.getId(), zero));
        assertEquals(zero.getProblem(), "The number of hours must be between 1 and 72.");
        final String id = saved(trip, flightForm(25));
        final TripReminder reminder = stored(trip, id);
        assertTrue(reminder.isPerTraveler());
        assertEquals(reminder.getOffsetHours(), -25);
        assertNull(reminder.sendDate(trip));
        final ReminderViews.Form again = on().formFor(trip.getId(), id);
        assertEquals(again.getDays(), 25);
        assertEquals(again.getUnit(), "HOURS");
        assertTrue(again.isFlight());
        assertFalse(again.isDated());

        ReminderViews.Row row = on().board(trip.getId()).getEachRows().get(0);
        assertEquals(row.getWhenMain(), "Each traveler at their own time");
        assertEquals(row.getWhenSub(), "25 hours before their first flight");
        assertEquals(row.getStatusLabel(), "Draft");
        assertTrue(row.isApprovable());
        assertFalse(row.isSendable());
        assertTrue(on().board(trip.getId()).getDatedRows().isEmpty());
        assertEquals(on().card(trip.getId()).getHeadline(), "1 needs approval");

        assertTrue(on().approve(trip.getId(), id, on().review(trip.getId(), id).getHash()));
        row = off().board(trip.getId()).getEachRows().get(0);
        assertTrue(row.isPaused());
        assertTrue(row.getStatusNote().endsWith("Scheduled sending is switched off for this site."));
        assertFalse(on().board(trip.getId()).getEachRows().get(0).isPaused());

        ReminderViews.People people = on().board(trip.getId()).people(id);
        assertEquals(segments(people), List.of("All (3)", "Still to come (1)", "No flight time (2)"));
        assertEquals(lineOf(people, ann).getWhenIso(), "2027-05-30T12:15:00Z");
        assertEquals(lineOf(people, ann).getNote(), "as of today");
        assertEquals(lineOf(people, bob).getStateLabel(), "No flight time");
        assertTrue(lineOf(people, bob).getNote().startsWith("Pick a listed departure airport"));
        assertEquals(lineOf(people, cal).getWhen(), "");
        assertTrue(on().sendNow(trip.getId(), id), "Nobody is waiting: it says so and sends nothing");
        assertTrue(mailedTo.isEmpty());

        // Past Ann's window (the flight has left): missed, and one click sends it to her alone.
        final ReminderCommands later = bean(Instant.parse("2027-05-31T12:30:00Z"), true);
        people = later.board(trip.getId()).people(id);
        assertEquals(lineOf(people, ann).getStateLabel(), "Missed");
        assertEquals(lineOf(people, ann).getAction(), "send");
        assertTrue(later.sendNow(trip.getId(), id));
        assertEquals(mails(ann), 1);
        assertEquals(mails(bob) + mails(cal), 0);
        people = later.board(trip.getId()).people(id);
        assertEquals(people.getSent(), 1);
        assertEquals(people.getTotal(), 3);
        assertEquals(lineOf(people, ann).getAction(), "again");
        assertTrue(later.personAction(trip.getId(), "again", id, ann.getId().getValue(), ""));
        assertEquals(mails(ann), 2);
        final ReminderSend row1 = DAO.getInstance().getReminderSends(trip.getId()).get(0);
        assertEquals(row1.getSlot(), ReminderSend.EACH);
        assertTrue(row1.isAgain());
        assertTrue(later.earlierSends(trip.getId(), later.board(trip.getId())).isEmpty());
    }

    // ------------------------------------------------------------------ when someone does something

    @Test
    public void aRightAwayMessageIsNeverPausedAndAWaitingOneIs() throws IOException {
        final Trip trip = newTrip();
        final String now = approved(trip, actionForm("REGISTERED", 0));
        ReminderViews.Row row = off().board(trip.getId()).getEachRows().get(0);
        assertEquals(row.getWhenMain(), "Right away when someone registers");
        assertEquals(row.getWhenSub(), "");
        assertEquals(row.getAudienceLabel(), "The person who registered");
        assertFalse(row.isPaused(), "Right away needs no schedule: the switch is not about it");
        assertTrue(row.getStatusNote().startsWith("Approved by "));
        assertFalse(row.getStatusNote().contains("switched off"));
        assertTrue(stored(trip, now).isRightAway());
        assertEquals(on().review(trip.getId(), now).getNote(),
                "This goes to each person when it happens for them, so the preview shows sample values.");
        assertTrue(on().delete(trip.getId(), now));

        final String wait = approved(trip, actionForm("APPROVED", 2));
        row = off().board(trip.getId()).getEachRows().get(0);
        assertEquals(row.getWhenMain(), "2 days after a registration is approved");
        assertTrue(row.isPaused());
        assertEquals(stored(trip, wait).getOffsetDays(), 2);
        final ReminderViews.Form form = on().formFor(trip.getId(), wait);
        assertTrue(form.isTriggered());
        assertEquals(form.getAction(), "APPROVED");
        assertEquals(form.getTiming(), "AFTER");

        final ReminderViews.Form tooLong = actionForm("REGISTERED", 31);
        assertFalse(on().save(trip.getId(), tooLong));
        assertEquals(tooLong.getProblem(), "The number of days must be between 0 and 30.");
        final ReminderViews.Form noAction = actionForm("NOPE", 1);
        assertFalse(on().save(trip.getId(), noAction));
        assertEquals(noAction.getProblem(), "Choose what the message answers.");
        // A built-in kind is its audience, so it cannot become "to the person who just did something".
        assertTrue(on().addSuggested(trip.getId()));
        final String builtIn = on().rows(trip.getId()).stream()
                .filter(suggested -> !"Custom message".equals(suggested.getKindLabel())).findFirst().orElseThrow()
                .getId();
        final ReminderViews.Form moved = on().formFor(trip.getId(), builtIn);
        moved.setAnchor("ACTION");
        moved.setDays(0);
        assertFalse(on().save(trip.getId(), moved));
        assertEquals(moved.getProblem(), "Only a custom message can answer something a person does.");
    }

    @Test
    public void aTriggeredMessageListsWhoHasItAndWhoIsWaiting() throws IOException {
        final Trip trip = newTrip();
        final Person had = traveler(trip, "Had", Registration.Status.PENDING);
        final Person waits = traveler(trip, "Waits", Registration.Status.PENDING);
        final String id = approved(trip, actionForm("REGISTERED", 2));
        final TripReminder reminder = stored(trip, id);
        final ReminderSender sender = ReminderSender.forTest(this::fakeMail, () -> NOW);
        assertEquals(sender.sendToOne(trip, DAO.getInstance().getReminderPlan(trip.getId()).orElseThrow(),
                reminder, sender.targetOf(trip, had, TODAY), null, "registered", false, null,
                AuditActor.system()).sent(), 1);
        final Instant runAt = NOW.plus(Duration.ofDays(2));
        new Scheduler().schedule(Job.builder().jobId("trip-message:" + id + ":" + waits.getId().getValue())
                .type(TriggeredSend.TYPE).payload(Map.of(TripTriggers.TRIP_ID, trip.getId(),
                        TripTriggers.REMINDER_ID, id, TripTriggers.PERSON_ID, waits.getId().getValue()))
                .runAt(runAt).notAfter(runAt.plus(Duration.ofDays(1))).owner(TripTriggers.ownerOf(trip.getId()))
                .orgId(trip.getOrgId()).build());

        ReminderViews.People people = on().board(trip.getId()).people(id);
        assertEquals(people.getSent(), 1);
        assertEquals(people.getTotal(), 2);
        assertEquals(segments(people), List.of("All (2)", "Still to come (1)", "Sent (1)"));
        assertEquals(lineOf(people, waits).getWhenIso(), runAt.toString());
        assertEquals(lineOf(people, waits).getNote(), "", "A wait does not move: no 'as of today'");
        assertEquals(lineOf(people, had).getAction(), "again");
        assertEquals(segments(off().board(trip.getId()).people(id)),
                List.of("All (2)", "Sending is off (1)", "Sent (1)"));

        assertTrue(on().personAction(trip.getId(), "again", id, had.getId().getValue(), ""));
        assertEquals(mails(had), 2);
        assertTrue(on().withdraw(trip.getId(), id));
        people = on().board(trip.getId()).people(id);
        assertEquals(lineOf(people, waits).getStateLabel(), "Not approved");
        assertEquals(lineOf(people, had).getAction(), "");
    }

    /** By hand, a triggered message goes only to someone on this trip whom its action still holds for. */
    @Test
    public void aTriggeredMessageIsSentByHandOnlyToSomeoneItsActionHolds() throws IOException {
        final Trip trip = newTrip();
        final Person left = traveler(trip, "Left", Registration.Status.PENDING);
        final Person stranger = traveler(newTrip(), "Stranger", Registration.Status.CONFIRMED);
        final Person pending = traveler(trip, "Pending", Registration.Status.PENDING);
        final String welcome = approved(trip, actionForm("REGISTERED", 0));
        final String approval = approved(trip, actionForm("APPROVED", 0));
        assertTrue(DAO.getInstance().saveRegistration(DAO.getInstance()
                .getRegistration(trip.getId(), left.getId(), Cached.NO).orElseThrow()
                .withStatus(Registration.Status.NOT_REGISTERED)));

        assertFalse(on().personAction(trip.getId(), "send", welcome, stranger.getId().getValue(), ""),
                "Someone on another trip, whatever id the page was made to post");
        assertFalse(on().personAction(trip.getId(), "send", welcome, left.getId().getValue(), ""), "Who left");
        assertFalse(on().personAction(trip.getId(), "send", approval, pending.getId().getValue(), ""),
                "Not approved yet: the approval's message is not theirs");
        assertFalse(on().personAction(trip.getId(), "again", welcome, pending.getId().getValue(), ""),
                "A second copy only over a first one");
        assertEquals(mails(stranger) + mails(left) + mails(pending), 0);
        assertTrue(DAO.getInstance().getReminderSends(trip.getId()).isEmpty(), "and no row names any of them");

        assertTrue(on().personAction(trip.getId(), "send", welcome, pending.getId().getValue(), ""));
        assertEquals(mails(pending), 1);
    }

    /** Rows written while the message answered another action belong to Earlier sends, not to it as it is. */
    @Test
    public void aSendFromBeforeTheMessageAnsweredAnotherActionIsAnEarlierSend() throws IOException {
        final Trip trip = newTrip();
        final Person ann = traveler(trip, "Ann", Registration.Status.CONFIRMED);
        final String id = approved(trip, actionForm("REGISTERED", 0));
        assertTrue(on().personAction(trip.getId(), "send", id, ann.getId().getValue(), ""));
        assertEquals(on().board(trip.getId()).people(id).getSent(), 1);

        final ReminderViews.Form edit = on().formFor(trip.getId(), id);
        edit.setAction("APPROVED");
        assertTrue(on().save(trip.getId(), edit), edit.getProblem());
        assertTrue(on().approve(trip.getId(), id, on().review(trip.getId(), id).getHash()));
        final ReminderBoard board = on().board(trip.getId());
        assertEquals(board.people(id).getSent(), 0, "the registration's copy is not the approval's");
        assertEquals(on().earlierSends(trip.getId(), board).size(), 1, "it is still listed, as an earlier send");
        assertFalse(on().personAction(trip.getId(), "again", id, ann.getId().getValue(), ""),
                "nothing of this message went to Ann, so there is no second copy to send");
        assertEquals(mails(ann), 1);
    }

    /** "Send now" asks what day it is where the message is read, as its row and the sweep do. */
    @Test
    public void sendNowCountsTheDayInTheMessagesOwnZone() throws IOException {
        final Trip trip = newTrip();
        final Person ann = traveler(trip, "Ann", Registration.Status.CONFIRMED);
        final ReminderViews.Form form = dated("Zagreb morning", TODAY.plusDays(1));
        form.setSendTime("09:00");
        form.setZone("Europe/Zagreb");
        final String id = approved(trip, form);
        // 00:30 UTC: still the 3rd in Los Angeles (the site), already the 4th in Zagreb (the message).
        final ReminderCommands lateEvening = bean(Instant.parse("2027-03-04T00:30:00Z"), true);
        assertTrue(lateEvening.sendNow(trip.getId(), id));
        assertEquals(mails(ann), 1);
        final ReminderViews.Form early = dated("Phoenix morning", TODAY.plusDays(1));
        early.setZone("America/Phoenix");
        final String phoenix = approved(trip, early);
        assertFalse(lateEvening.sendNow(trip.getId(), phoenix), "not yet its day where it is read");
    }

    // ------------------------------------------------------------------ sends that sit under no row

    @Test
    public void aSendOfAMovedOrDeletedMessageIsStillListed() throws IOException {
        final Trip trip = newTrip();
        final Person ann = traveler(trip, "Ann", Registration.Status.CONFIRMED);
        final String id = approved(trip, dated("Moved", TODAY));
        assertTrue(on().sendNow(trip.getId(), id));
        assertTrue(on().earlierSends(trip.getId(), on().board(trip.getId())).isEmpty(), "It sits under its row");

        final ReminderViews.Form edit = on().formFor(trip.getId(), id);
        edit.setDay(TODAY.plusDays(7));
        assertTrue(on().save(trip.getId(), edit));
        final ReminderBoard board = on().board(trip.getId());
        assertEquals(board.people(id).getSent(), 0, "The new date has not run");
        final List<ReminderViews.HistoryRow> earlier = on().earlierSends(trip.getId(), board);
        assertEquals(earlier.size(), 1, "What went out on the old date is never hidden by the edit");
        assertEquals(earlier.get(0).getPersonName(), CheckinCommands.displayName(ann));
        assertTrue(on().delete(trip.getId(), id));
        assertEquals(on().earlierSends(trip.getId(), on().board(trip.getId())).size(), 1);
        assertTrue(on().earlierSends(trip.getId(), null).isEmpty());
    }

    // ------------------------------------------------------------------ the dialog's calendar

    @Test
    public void aChosenDayIsTiedToTheClosestTripDate() throws IOException {
        final Trip trip = newTrip();
        final ReminderViews.Form form = form("When");
        form.setDay(START.toLocalDate().minusDays(7));
        on().dayChosen(trip.getId(), form);
        assertEquals(form.getAnchor(), "TRIP_START");
        assertEquals(form.getTiming(), "BEFORE");
        assertEquals(form.getDays(), 7);
        assertNull(form.getFixedDate());
        assertNull(form.getProblem());

        form.setAnchor("TRIP_END");
        on().tieChosen(trip.getId(), form);
        assertEquals(form.getAnchor(), "TRIP_END");
        assertEquals(form.getDays(), 16, "The day stays: only what it is counted from changes");
        assertEquals(form.getDay(), START.toLocalDate().minusDays(7));
        assertEquals(on().tieChoices(trip.getId(), form).stream().map(ReminderViews.Choice::getId).toList(),
                List.of("TRIP_START", "TRIP_END", "FIXED_DATE"), "No tie is offered to a date the trip lacks");
        form.setAnchor("BALANCE_DUE_DATE");
        on().tieChosen(trip.getId(), form);
        assertEquals(form.getAnchor(), "FIXED_DATE", "This trip has no balance due date to tie to");
        assertEquals(form.getFixedDate(), START.toLocalDate().minusDays(7));
        assertFalse(on().hasDate(trip.getId(), "BALANCE_DUE_DATE"));
        assertTrue(on().hasDate(trip.getId(), "TRIP_END"));
        assertTrue(on().hasDate(trip.getId(), "FIXED_DATE"));

        form.setAnchor("TRIP_START");
        on().tieChosen(trip.getId(), form);
        on().dayLater(trip.getId(), form);
        assertEquals(form.getDays(), 6);
        assertEquals(on().whenText(form), "6 days before the trip start");
        on().dayEarlier(trip.getId(), form);
        on().dayEarlier(trip.getId(), form);
        assertEquals(form.getDays(), 8);
        on().dayPicked(trip.getId(), form, START.toLocalDate().minusDays(6).toString());
        assertEquals(form.getDays(), 6);
        on().dayPicked(trip.getId(), form, "next tuesday");
        on().dayPicked(trip.getId(), form, null);
        assertEquals(form.getDays(), 6, "Not a day: nothing changes");
        assertEquals(form.getAnchor(), "TRIP_START", "A nudge keeps the tie");
        form.setDay(START.toLocalDate());
        on().dayChosen(trip.getId(), form);
        assertEquals(form.getTiming(), "ON");
        form.setDay(START.toLocalDate().plusDays(11));
        on().dayChosen(trip.getId(), form);
        assertEquals(form.getAnchor(), "TRIP_END");
        assertEquals(form.getTiming(), "AFTER");
        assertEquals(form.getDays(), 2);

        form.setDay(TODAY.minusDays(3));
        on().dayChosen(trip.getId(), form);
        assertEquals(form.getDay(), TODAY, "A day that has passed becomes today");
        assertEquals(form.getProblem(), "That day has passed, so the message is set to today.");
        form.setDay(START.toLocalDate().plusDays(900));
        on().dayChosen(trip.getId(), form);
        assertEquals(form.getDay(), START.toLocalDate().plusDays(9 + TripReminder.MAX_DAYS_AFTER_END));
        assertTrue(form.getProblem().startsWith("A message can be scheduled at most"));

        on().laneChosen(form, "FIRST_FLIGHT");
        assertTrue(form.isFlight());
        assertEquals(form.getDays(), 25);
        assertEquals(form.getUnit(), "HOURS");
        assertNull(form.getDay());
        on().laneChosen(form, "ACTION");
        assertTrue(form.isTriggered());
        assertEquals(form.getDays(), 0, "Right away, to start with");
        on().laneChosen(form, "TRIP_START");
        assertTrue(form.isTriggered(), "A dated tie is not a lane");
        on().dayLater(trip.getId(), form);
        on().dayChosen(trip.getId(), null);
        on().tieChosen(trip.getId(), null);
        assertTrue(form.isTriggered());
        assertEquals(on().whenText(form), "Right away when someone registers");
        assertEquals(on().whenText(null), "");

        // "Add custom message" opens a week before the trip, at the site's hour, tied to the trip start.
        final ReminderViews.Form fresh = on().newFormFor(trip.getId());
        assertEquals(fresh.getDay(), START.toLocalDate().minusDays(7));
        assertEquals(fresh.getAnchor(), "TRIP_START");
        assertEquals(fresh.getSendTime(), "09:00");
        assertNull(fresh.getZone(), "The page fills in the author's own zone");
        assertNull(fresh.getProblem());
        // The Day box wins over the stored fields when Save arrives before the page asked about a typed day.
        fresh.setName("Typed");
        fresh.setSubject("s");
        fresh.setBody("<p>b</p>");
        fresh.setDay(START.toLocalDate().minusDays(3));
        assertTrue(on().save(trip.getId(), fresh), fresh.getProblem());
        assertEquals(stored(trip, fresh.getId()).getOffsetDays(), -3);
        final ReminderViews.Form past = on().formFor(trip.getId(), fresh.getId());
        past.setDay(TODAY.minusDays(1));
        assertFalse(on().save(trip.getId(), past));
        assertEquals(past.getProblem(), "That day has passed, so the message is set to today.");
        assertEquals(past.getDay(), TODAY);
        assertTrue(on().save(trip.getId(), past), "The moved day is showing: the next Save keeps it");
    }

    @Test
    public void aDatedMessageKeepsTheTimeAndZoneItWasGiven() throws IOException {
        final Trip trip = newTrip();
        final ReminderViews.Form form = dated("Afternoon", TODAY.plusDays(2));
        form.setSendTime("14:30");
        form.setZone("America/New_York");
        final String id = saved(trip, form);
        assertEquals(stored(trip, id).getSendTime().toString(), "14:30");
        assertEquals(stored(trip, id).getZone(), "America/New_York");
        assertEquals(on().board(trip.getId()).getDatedRows().get(0).getWhenIso(), "2027-03-05T19:30:00Z");
        final ReminderViews.Form shown = on().formFor(trip.getId(), id);
        assertEquals(shown.getSendTime(), "14:30");
        assertEquals(shown.getZone(), "America/New_York");
        assertEquals(shown.getDay(), TODAY.plusDays(2));

        // The zone comes from a browser, so it is input: nonsense falls back to the site's zone.
        shown.setZone("Mars/Olympus");
        assertTrue(on().save(trip.getId(), shown));
        assertEquals(stored(trip, id).getZone(), "America/Los_Angeles");
        shown.setSendTime("25:99");
        assertFalse(on().save(trip.getId(), shown));
        assertEquals(shown.getProblem(), "Choose the time of day it is sent.");
        // A message with no time of its own shows the site's hour, which is when it goes.
        final String plain = saved(trip, dated("Plain", TODAY.plusDays(3)));
        assertEquals(on().formFor(trip.getId(), plain).getSendTime(), "09:00");

        final ReminderViews.Line line = on().lineFor(trip.getId(), on().formFor(trip.getId(), plain));
        assertEquals(line.getToday(), TODAY.toString());
        assertEquals(line.getTripStart(), "2027-06-01");
        assertEquals(line.getTripEnd(), "2027-06-10");
        assertEquals(line.getBalanceDue(), "");
        assertTrue(line.getOthers().contains("\"Afternoon\""));
        assertFalse(line.getOthers().contains("\"Plain\""), "The message being edited is the marker, not a dot");
    }

    @Test
    public void theOpenRowsAreAListOfIdsTheViewCarries() {
        final ReminderCommands bean = on();
        final String a = UUID.randomUUID().toString();
        final String b = UUID.randomUUID().toString();
        assertEquals(bean.toggled(null, a), a);
        assertEquals(bean.toggled(a, b), a + "," + b);
        assertEquals(bean.toggled(a + "," + b, a), b);
        assertEquals(bean.toggled(a, "<script>"), a, "Only something shaped like an id is ever kept");
        assertEquals(bean.toggled(a, null), a);
        assertTrue(bean.isOpen(a + "," + b, b));
        assertFalse(bean.isOpen("", b));
        assertFalse(bean.isOpen(null, b));
    }
}
