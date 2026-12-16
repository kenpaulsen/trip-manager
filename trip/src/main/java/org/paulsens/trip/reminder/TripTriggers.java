package org.paulsens.trip.reminder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.AuditCommands;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.FlightTimes;
import org.paulsens.trip.action.ReminderClock;
import org.paulsens.trip.action.ReminderSender;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.Scheduler;
import org.paulsens.trip.util.TripThreads;

/**
 * A trip's "when someone does something" messages ({@code docs/reminders.md}, "Messages that answer an action").
 * The code that saves an action calls {@link #fire} right after the save; there is no event bus. Each approved
 * message of the trip that answers that action then goes to the person it happened to: at once when it has no
 * wait, else as one scheduler job per person that {@link TriggeredSend} runs when the wait is over.
 *
 * <p>Three rules:
 * <ul>
 *   <li><b>An action is never slowed or failed by its messages.</b> {@link #fire} only starts a background thread
 *       and never throws; a send that fails is logged and shows on the Communications page.</li>
 *   <li><b>Once per person.</b> The ledger slot is the action's own name, so firing the same action again for
 *       the same person (two call sites, a retried request) sends nothing more.</li>
 *   <li><b>"Right away" is not scheduled sending.</b> It is sent by the action itself, so the site switch
 *       {@code reminders.enabled} does not hold it back (owner decision 2026-12-15). A message with a wait IS
 *       scheduled: when its time comes with the switch off, or with its approval gone, it is recorded as missed
 *       and never sent late by itself.</li>
 * </ul>
 */
@Slf4j
public final class TripTriggers {
    /** Payload keys of a waiting send's job: ids only. */
    public static final String TRIP_ID = "tripId";
    public static final String REMINDER_ID = "reminderId";
    public static final String PERSON_ID = "personId";

    private static TripTriggers live;

    private final ReminderSender sender;
    private final Scheduler scheduler;
    private final ConfigCommands config;
    private final Supplier<Instant> clock;

    TripTriggers(final ReminderSender sender, final Scheduler scheduler, final ConfigCommands config,
            final Supplier<Instant> clock) {
        this.sender = sender;
        this.scheduler = scheduler;
        this.config = config;
        this.clock = clock;
    }

    /** The live wiring, made on first use (a sender builds its mail client lazily too). */
    static synchronized TripTriggers live() {
        if (live == null) {
            live = new TripTriggers(new ReminderSender(), new Scheduler(), new ConfigCommands(), Instant::now);
        }
        return live;
    }

    /** The scheduler owner of a trip's waiting sends: what the Communications page lists them by. */
    public static String ownerOf(final String tripId) {
        return "trip:" + tripId;
    }

    /** The ledger slot of a triggered send: the action, so each person hears each message once per action. */
    public static String slotOf(final TripReminder.Action action) {
        return action.name().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * {@code action} just happened to {@code people} on {@code trip}: answers it on a background thread. Call it
     * AFTER the action is saved. Never throws and never waits.
     */
    public static void fire(final TripReminder.Action action, final Trip trip, final List<Person> people) {
        if (action == null || trip == null || people == null || people.isEmpty()) {
            return;
        }
        final List<Person> who = List.copyOf(people);
        try {
            TripThreads.startAs(AuditActor.system(), () -> live().answer(action, trip, who));
        } catch (final RuntimeException ex) {
            log.error("Unable to start the messages answering {} on trip {}", action, trip.getId(), ex);
        }
    }

    /** Sends or schedules every approved message of the trip that answers {@code action}. Never throws. */
    void answer(final TripReminder.Action action, final Trip trip, final List<Person> people) {
        try {
            final TripReminderPlan plan = DAO.getInstance().getReminderPlan(trip.getId()).orElse(null);
            for (final TripReminder reminder : (plan == null) ? List.<TripReminder>of() : plan.getReminders()) {
                if (reminder.isTriggered() && reminder.getAction() == action && reminder.isApprovedFor(trip)) {
                    people.forEach(person -> answerOne(trip, plan, reminder, person));
                }
            }
        } catch (final RuntimeException ex) {
            log.error("The messages answering {} on trip {} failed", action, trip.getId(), ex);
        }
    }

    private void answerOne(final Trip trip, final TripReminderPlan plan, final TripReminder reminder,
            final Person person) {
        if (reminder.isRightAway()) {
            send(trip, plan, reminder, person);
            return;
        }
        final Instant runAt = clock.get().plus(reminder.offset());
        // The id is the message, the person and the action: the same action fired twice schedules one send.
        scheduler.schedule(Job.builder()
                .jobId("trip-message:" + reminder.getId() + ":" + person.getId().getValue() + ":"
                        + slotOf(reminder.getAction()))
                .type(TriggeredSend.TYPE)
                .payload(Map.of(TRIP_ID, trip.getId(), REMINDER_ID, reminder.getId(),
                        PERSON_ID, person.getId().getValue()))
                .runAt(runAt).notAfter(runAt.plus(FlightTimes.LATE_WINDOW))
                .owner(ownerOf(trip.getId())).orgId(trip.getOrgId()).build());
    }

    /**
     * A wait is over: sends the message if it may still go. Missing rows (a deleted trip, message or account) and
     * a person the action no longer holds for (they canceled) end quietly; a message that may not go (sending
     * off, approval gone) is recorded as missed, so the page shows it instead of a person silently skipped.
     */
    void sendWaiting(final String tripId, final String reminderId, final String personId) {
        final Trip trip = DAO.getInstance().getTrip(tripId, Cached.NO).orElse(null);
        final TripReminderPlan plan = (trip == null) ? null
                : DAO.getInstance().getReminderPlan(tripId).orElse(null);
        final TripReminder reminder = (plan == null) ? null : plan.reminder(reminderId);
        final Person person = (reminder == null || !reminder.isTriggered()) ? null
                : DAO.getInstance().getPerson(Person.Id.from(personId), Cached.NO).orElse(null);
        if (person == null || !stillHolds(reminder.getAction(), trip, person.getId())) {
            return;
        }
        if (!config.getBoolean(KnownSettings.REMINDERS_ENABLED) || !reminder.isApprovedFor(trip)) {
            sender.recordMissed(trip, reminder, person, slotOf(reminder.getAction()));
            return;
        }
        send(trip, plan, reminder, person);
    }

    /** Whether what the message answers is still true of the person: nobody who left is written to days later. */
    private static boolean stillHolds(final TripReminder.Action action, final Trip trip, final Person.Id personId) {
        final Registration.Status status = DAO.getInstance().getRegistration(trip.getId(), personId, Cached.NO)
                .map(Registration::getStatus).orElse(Registration.Status.NOT_REGISTERED);
        return (action == TripReminder.Action.APPROVED) ? status == Registration.Status.CONFIRMED
                : status != Registration.Status.NOT_REGISTERED;
    }

    private void send(final Trip trip, final TripReminderPlan plan, final TripReminder reminder,
            final Person person) {
        final ReminderSender.Summary summary = sender.sendToOne(trip, plan, reminder,
                sender.targetOf(trip, person, ReminderClock.today(config, clock.get())), null,
                slotOf(reminder.getAction()), false, null, AuditActor.system());
        if (summary.isRefused()) {
            log.warn("Message '{}' of trip {} was not sent to {}: {}", reminder.getName(), trip.getId(),
                    person.getId(), summary.text());
            return;
        }
        new AuditCommands().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle()
                + "': sent '" + reminder.getName() + "' to one person (" + reminder.getScheduleText() + "). "
                + summary.text(), AuditActor.system());
    }
}
