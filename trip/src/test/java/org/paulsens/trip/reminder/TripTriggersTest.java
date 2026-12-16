package org.paulsens.trip.reminder;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.ReminderSender;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobHandler;
import org.paulsens.trip.schedule.JobHandlers;
import org.paulsens.trip.schedule.JobStatus;
import org.paulsens.trip.schedule.Scheduler;
import org.paulsens.trip.schedule.TestTicker;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * A trip's "when someone does something" messages ({@code docs/reminders.md}): sent at once or after a wait, once
 * per person, only while approved, and "right away" regardless of the scheduled-sending switch. The answering is
 * driven directly ({@code answer}), the wait through the real scheduler and ticker.
 */
public class TripTriggersTest {
    private static final Instant NOW = Instant.parse("2027-03-03T17:00:00Z");
    private static final LocalDateTime START = LocalDateTime.of(2027, 6, 1, 8, 0);
    private static final Person.Id APPROVER = Person.Id.from("approver");

    private final List<String> mailedTo = new CopyOnWriteArrayList<>();
    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void setUp() {
        mailedTo.clear();
        clock.set(NOW);
    }

    /** Settings with scheduled sending switched on or off; everything else at its default. */
    private static ConfigCommands sending(final boolean on) {
        return new ConfigCommands() {
            @Override
            public boolean getBoolean(final String name, final boolean defaultValue) {
                return "reminders.enabled".equals(name) ? on : defaultValue;
            }
        };
    }

    private TripTriggers triggers(final boolean sendingOn) {
        return new TripTriggers(
                ReminderSender.forTest((from, to, replyTo, subject, body, who) -> mailedTo.add(to), clock::get),
                new Scheduler(), sending(sendingOn), clock::get);
    }

    private static Trip newTrip() throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Triggered trip")
                .startDate(START).endDate(START.plusDays(9)).people(new ArrayList<>()).build();
        trip.setOrgId(FakeData.CFPW_ORG_ID);
        assertTrue(DAO.getInstance().saveTrip(trip));
        return trip;
    }

    private static Person registered(final Trip trip, final Registration.Status status) throws IOException {
        final Person person = new Person();
        person.setFirst("Rae");
        person.setLast("Trigger");
        person.setEmail("rae." + RandomData.genAlpha(10) + "@example.com");
        assertTrue(DAO.getInstance().savePerson(person));
        assertTrue(DAO.getInstance().saveRegistration(new Registration(trip.getId(), person.getId(),
                START.minusDays(90), status, new HashMap<>())));
        return person;
    }

    /** "When someone registers", after {@code waitDays} days (0: right away); approved unless {@code draft}. */
    private static TripReminder welcome(final Trip trip, final int waitDays, final boolean draft) throws IOException {
        final TripReminder reminder = TripReminder.builder().id(UUID.randomUUID().toString()).name("Welcome")
                .anchor(TripReminder.Anchor.ACTION).action(TripReminder.Action.REGISTERED).offsetDays(waitDays)
                .subject("Welcome to {{tripTitle}}").body("<p>Hi {{firstName}}</p>").build();
        final TripReminder stored = draft ? reminder : reminder.approved(trip, APPROVER, NOW);
        assertTrue(DAO.getInstance().saveReminderPlan(TripReminderPlan.builder().tripId(trip.getId())
                .orgId(trip.getOrgId()).reminders(List.of(stored)).build()));
        return stored;
    }

    private long mails(final Person person) {
        return mailedTo.stream().filter(person.getEmail()::equals).count();
    }

    /** Runs every waiting send that is due at the clock's time, through the real ticker. */
    private void tick(final TripTriggers triggers) {
        TestTicker.inline(new JobHandlers().register(TriggeredSend.forTest(triggers)), clock::get).tick();
    }

    private static List<Job> waiting(final Trip trip) {
        return new Scheduler().listFor(TripTriggers.ownerOf(trip.getId()));
    }

    @Test
    public void aRightAwayMessageIsSentAtOnceAndOnlyOnce() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        welcome(trip, 0, false);
        final TripTriggers triggers = triggers(true);

        triggers.answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        assertEquals(mails(rae), 1, "A pending registrant is who this message is for");
        // The page and the REST edge both fire for the same registration: still one copy.
        triggers.answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        assertEquals(mails(rae), 1);
        triggers.answer(TripReminder.Action.APPROVED, trip, List.of(rae));
        assertEquals(mails(rae), 1, "Another action is not this message's");

        final List<ReminderSend> sends = DAO.getInstance().getReminderSends(trip.getId());
        assertEquals(sends.size(), 1);
        assertEquals(sends.get(0).getOutcome(), ReminderSend.Outcome.SENT);
        assertEquals(sends.get(0).getSlot(), "registered");
        assertTrue(waiting(trip).isEmpty(), "Right away is not a scheduled job");
    }

    /** Owner decision 2026-12-15: a right-away message needs no schedule, so the switch does not hold it. */
    @Test
    public void aRightAwayMessageIgnoresTheScheduledSendingSwitch() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        welcome(trip, 0, false);
        triggers(false).answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        assertEquals(mails(rae), 1);
    }

    @Test
    public void aDraftAnswersNothing() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        welcome(trip, 0, true);
        triggers(true).answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        final Trip waitingTrip = newTrip();
        final Person ray = registered(waitingTrip, Registration.Status.PENDING);
        welcome(waitingTrip, 2, true);
        triggers(true).answer(TripReminder.Action.REGISTERED, waitingTrip, List.of(ray));
        assertEquals(mails(rae) + mails(ray), 0);
        assertTrue(waiting(waitingTrip).isEmpty(), "A draft schedules nothing either");
        assertTrue(DAO.getInstance().getReminderSends(trip.getId()).isEmpty());
    }

    @Test
    public void aMessageWithAWaitIsSentWhenTheWaitIsOver() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        welcome(trip, 2, false);
        final TripTriggers triggers = triggers(true);

        triggers.answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        triggers.answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        assertEquals(mails(rae), 0, "Nothing yet");
        final List<Job> jobs = waiting(trip);
        assertEquals(jobs.size(), 1, "Fired twice, scheduled once");
        assertEquals(jobs.get(0).getRunAt(), NOW.plus(Duration.ofDays(2)));
        assertEquals(jobs.get(0).getStatus(), JobStatus.PENDING);

        clock.set(NOW.plus(Duration.ofDays(1)));
        tick(triggers);
        assertEquals(mails(rae), 0, "A day early");
        clock.set(NOW.plus(Duration.ofDays(2)));
        tick(triggers);
        assertEquals(mails(rae), 1);
        assertEquals(waiting(trip).get(0).getStatus(), JobStatus.DONE);
    }

    @Test
    public void aWaitThatEndsWithSendingOffIsRecordedAsMissedAndNotSent() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        welcome(trip, 2, false);
        triggers(true).answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        clock.set(NOW.plus(Duration.ofDays(2)));
        tick(triggers(false));
        assertEquals(mails(rae), 0);
        final List<ReminderSend> sends = DAO.getInstance().getReminderSends(trip.getId());
        assertEquals(sends.size(), 1);
        assertEquals(sends.get(0).getOutcome(), ReminderSend.Outcome.MISSED);
        assertEquals(sends.get(0).getPersonId(), rae.getId());
    }

    @Test
    public void aWaitThatEndsAfterTheMessageWasEditedIsMissedToo() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        final TripReminder approved = welcome(trip, 2, false);
        final TripTriggers triggers = triggers(true);
        triggers.answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        // Reworded while Rae waited: the stored status still says APPROVED, the hash does not.
        final TripReminderPlan plan = DAO.getInstance().getReminderPlan(trip.getId()).orElseThrow();
        plan.put(approved.withBody("<p>Words nobody approved</p>"));
        assertTrue(DAO.getInstance().saveReminderPlan(plan));
        clock.set(NOW.plus(Duration.ofDays(2)));
        tick(triggers);
        assertEquals(mails(rae), 0);
        assertEquals(DAO.getInstance().getReminderSends(trip.getId()).get(0).getOutcome(),
                ReminderSend.Outcome.MISSED);
    }

    @Test
    public void someoneWhoCanceledWhileWaitingHearsNothing() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        welcome(trip, 2, false);
        final TripTriggers triggers = triggers(true);
        triggers.answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        assertTrue(DAO.getInstance().saveRegistration(DAO.getInstance()
                .getRegistration(trip.getId(), rae.getId(), org.paulsens.trip.cache.Cached.NO).orElseThrow()
                .withStatus(Registration.Status.NOT_REGISTERED)));
        clock.set(NOW.plus(Duration.ofDays(2)));
        tick(triggers);
        assertEquals(mails(rae), 0);
        assertTrue(DAO.getInstance().getReminderSends(trip.getId()).isEmpty(), "Not even a missed row: they left");
    }

    /** One traveler of a party whose answer fails (here a broken entry in the list) costs the others nothing. */
    @Test
    public void oneFailedPersonDoesNotStopTheRestOfTheParty() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        final Person sam = registered(trip, Registration.Status.PENDING);
        welcome(trip, 0, false);
        final List<Person> party = new ArrayList<>();
        party.add(rae);
        party.add(null);
        party.add(sam);
        triggers(true).answer(TripReminder.Action.REGISTERED, trip, party);
        assertEquals(mails(rae), 1);
        assertEquals(mails(sam), 1, "the traveler after the failure is still answered");
    }

    /** A waiting send scheduled for one action sends nothing once the message answers another. */
    @Test
    public void aWaitScheduledForAnotherActionSendsNothing() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.CONFIRMED);
        final TripReminder registered = welcome(trip, 2, false);
        final TripTriggers triggers = triggers(true);
        triggers.answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        assertEquals(waiting(trip).size(), 1);
        assertEquals(waiting(trip).get(0).getPayload().get(TripTriggers.ACTION), "REGISTERED");
        final TripReminder approvedOne = registered.toBuilder().action(TripReminder.Action.APPROVED).build()
                .approved(trip, APPROVER, NOW);
        final TripReminderPlan plan = DAO.getInstance().getReminderPlan(trip.getId()).orElseThrow();
        plan.setReminders(List.of(approvedOne));
        assertTrue(DAO.getInstance().saveReminderPlan(plan));
        clock.set(NOW.plus(Duration.ofDays(2)));
        tick(triggers);
        assertEquals(mails(rae), 0, "the registration's wait does not send the approval's message");
        assertTrue(DAO.getInstance().getReminderSends(trip.getId()).isEmpty());
    }

    /** A send refused at the last moment (here: the trip has no sender address) is listed as missed, not lost. */
    @Test
    public void aRefusedSendIsListedAsMissed() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        welcome(trip, 0, false);
        new TripTriggers(ReminderSender.forTest((from, to, replyTo, subject, body, who) -> mailedTo.add(to),
                clock::get, ""), new Scheduler(), sending(true), clock::get)
                .answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        assertEquals(mails(rae), 0);
        final List<ReminderSend> sends = DAO.getInstance().getReminderSends(trip.getId());
        assertEquals(sends.size(), 1);
        assertEquals(sends.get(0).getOutcome(), ReminderSend.Outcome.MISSED, "Send now shows beside their name");
        assertFalse(TripTriggers.holds(null, trip.getId(), rae.getId()));
        assertFalse(TripTriggers.holds(TripReminder.Action.REGISTERED, null, rae.getId()));
    }

    @Test
    public void firingNeverThrowsAndNeverNeedsAPlan() throws IOException {
        final Trip trip = newTrip();
        final Person rae = registered(trip, Registration.Status.PENDING);
        triggers(true).answer(TripReminder.Action.REGISTERED, trip, List.of(rae));
        TripTriggers.fire(null, trip, List.of(rae));
        TripTriggers.fire(TripReminder.Action.REGISTERED, null, List.of(rae));
        TripTriggers.fire(TripReminder.Action.REGISTERED, trip, List.of());
        assertFalse(TripTriggers.ownerOf(trip.getId()).isBlank());
        assertEquals(mails(rae), 0);
        final JobHandler handler = TriggeredSend.create();
        assertEquals(handler.type(), "reminder.triggered", "Stored in the job row: never renamed");
    }
}
