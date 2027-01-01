package org.paulsens.trip.action;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.EnumLabels;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.reminder.TriggeredSend;
import org.paulsens.trip.reminder.TripTriggers;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobStatus;

/**
 * ONE request's reading of a trip's Communications page ({@code docs/reminders.md}, "The page"): the message rows,
 * and under each the people it touches, with where each person's copy stands. Built per request by
 * {@code ReminderCommands.board} and kept in {@code requestScope}; never stored.
 *
 * <p>The rows are cheap (the plan and the send ledger, which the page reads anyway). The people are not: a message
 * that has not gone to everyone yet needs its audience, a flight message each traveler's flight, a triggered one
 * the scheduler's waiting jobs. So {@link #people} is worked out only when the page asks for it (a row that is
 * open, the "x / y" of a row being rendered) and at most once per message, and each audience is read at most once
 * however many messages share it. A postback that only decodes a button asks for none of it.
 *
 * <p>Everything here is for SHOWING, from cached reads ({@code ReminderRecipients.audienceShown}). Who is mailed
 * is always decided again, fresh, by the send. What agrees by construction: the moments ({@link ReminderClock},
 * {@link FlightTimes}) are the sweep's own.
 */
public final class ReminderBoard {
    /**
     * Where one person's copy of one message stands, in the order "All" lists them: who needs something first,
     * then who is waiting, then who has it.
     */
    public enum State {
        FAILED(true),
        SENDING(true),
        MISSED(true),
        NO_ADDRESS(true),
        /** A failed send the facilitator released: listed as "Not sent" until it is sent again. */
        CLEARED(true),
        NO_FLIGHT(false),
        /** Would go, but the message is not approved. */
        HELD(false),
        COMING(false),
        SENT(false);

        private final boolean attention;

        State(final boolean attention) {
            this.attention = attention;
        }

        /** The group a line is counted in besides "All"; also a stylesheet suffix. */
        String segment() {
            return attention ? "attention" : styleClass();
        }

        String styleClass() {
            return name().toLowerCase(Locale.ROOT).replace("_", "");
        }

        static State of(final ReminderSend.Outcome outcome) {
            return switch (outcome) {
                case SENT -> SENT;
                case FAILED -> FAILED;
                case NO_ADDRESS -> NO_ADDRESS;
                case MISSED -> MISSED;
                case CLEARED -> CLEARED;
                default -> SENDING;
            };
        }
    }

    /** One person under one message, before it is worded for the page. */
    private record Entry(Person.Id personId, String name, State state, Instant at, boolean planned,
            ReminderSend row) {
        static Entry of(final ReminderSend row) {
            return new Entry(row.getPersonId(), row.getPersonName(), State.of(row.getOutcome()), row.getAt(), false,
                    row);
        }

        static Entry of(final Person person, final State state, final Instant at) {
            return new Entry(person.getId(), CheckinCommands.displayName(person), state, at, true, null);
        }

        /** "All" lists by state, then by time, then by name, so the list does not shuffle between requests. */
        static final Comparator<Entry> ORDER = Comparator.comparing(Entry::state)
                .thenComparing(Entry::at, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER);
    }

    private final List<ReminderViews.Row> rows;
    private final Trip trip;
    private final TripReminderPlan plan;
    private final List<ReminderSend> ledger;
    private final Instant now;
    private final ConfigCommands config;
    private final ReminderRecipients recipients;
    private final boolean sendingOn;
    private final boolean addressesShown;
    private final Function<Instant, String> momentText;
    private final Supplier<List<Job>> jobSource;
    private final Map<TripReminder.Audience, List<Person>> audiences = new EnumMap<>(TripReminder.Audience.class);
    private final Map<String, ReminderViews.People> people = new HashMap<>();
    private List<Job> jobs;

    @SuppressWarnings("checkstyle:ParameterNumber") // One reading of one request: every part is a different fact.
    ReminderBoard(final List<ReminderViews.Row> rows, final Trip trip, final TripReminderPlan plan,
            final List<ReminderSend> ledger, final Instant now, final ConfigCommands config,
            final ReminderRecipients recipients, final boolean sendingOn, final boolean addressesShown,
            final Function<Instant, String> momentText, final Supplier<List<Job>> jobSource) {
        this.rows = rows;
        this.trip = trip;
        this.plan = plan;
        this.ledger = ledger;
        this.now = now;
        this.config = config;
        this.recipients = recipients;
        this.sendingOn = sendingOn;
        this.addressesShown = addressesShown;
        this.momentText = momentText;
        this.jobSource = jobSource;
    }

    /** A board with nothing on it: the page of a trip the caller may not manage. */
    static ReminderBoard empty() {
        return new ReminderBoard(List.of(), null, null, List.of(), Instant.EPOCH, null, null, true, false,
                moment -> "", List::of);
    }

    /** The message rows that go to each person at their own time: flight and triggered messages. */
    public List<ReminderViews.Row> getEachRows() {
        return rows.stream().filter(row -> !row.isDated()).toList();
    }

    /** The message rows everyone gets on one day, earliest first. */
    public List<ReminderViews.Row> getDatedRows() {
        return rows.stream().filter(ReminderViews.Row::isDated).toList();
    }

    public List<ReminderViews.Row> getRows() {
        return rows;
    }

    /** Everyone the message touches; an empty answer for an id that is not (or no longer) one of the trip's. */
    public ReminderViews.People people(final String reminderId) {
        return people.computeIfAbsent(String.valueOf(reminderId), this::peopleOf);
    }

    private ReminderViews.People peopleOf(final String reminderId) {
        final TripReminder reminder = (plan == null) ? null : plan.reminder(reminderId);
        if (reminder == null) {
            return new ReminderViews.People(0, 0, 0, List.of(), List.of());
        }
        final List<Entry> entries = new ArrayList<>(reminder.isTriggered() ? triggered(reminder)
                : reminder.isPerTraveler() ? perTraveler(reminder) : dated(reminder));
        entries.sort(Entry.ORDER);
        final boolean sendable = reminder.isApprovedFor(trip);
        final boolean paused = !sendingOn && !reminder.isRightAway();
        final List<ReminderViews.PersonLine> lines = new ArrayList<>();
        final Map<String, Integer> counts = new LinkedHashMap<>();
        for (final Entry entry : entries) {
            lines.add(lineOf(reminder, entry, sendable, paused));
            counts.merge(entry.state().segment(), 1, Integer::sum);
        }
        return new ReminderViews.People(counts.getOrDefault("sent", 0), entries.size(),
                counts.getOrDefault("attention", 0), segments(counts, entries.size(), paused), lines);
    }

    private static List<ReminderViews.Segment> segments(final Map<String, Integer> counts, final int total,
            final boolean paused) {
        final List<ReminderViews.Segment> out = new ArrayList<>();
        if (total == 0) {
            return out;
        }
        out.add(new ReminderViews.Segment("all", Text.get("feedback.reminderCommands.segAll"), total));
        addSegment(out, counts, "attention", Text.get("feedback.reminderCommands.segAttention"));
        addSegment(out, counts, "coming", stateLabel(State.COMING, paused));
        addSegment(out, counts, "noflight", stateLabel(State.NO_FLIGHT, paused));
        addSegment(out, counts, "held", stateLabel(State.HELD, paused));
        addSegment(out, counts, "sent", stateLabel(State.SENT, paused));
        return out;
    }

    private static void addSegment(final List<ReminderViews.Segment> out, final Map<String, Integer> counts,
            final String id, final String label) {
        if (counts.containsKey(id)) {
            out.add(new ReminderViews.Segment(id, label, counts.get(id)));
        }
    }

    /** With scheduled sending off nobody is "still to come": they wait, and the page says for what. */
    private static String stateLabel(final State state, final boolean paused) {
        return (state == State.COMING && paused) ? Text.get("feedback.reminderCommands.stateOff")
                : EnumLabels.of(state);
    }

    private ReminderViews.PersonLine lineOf(final TripReminder reminder, final Entry entry, final boolean sendable,
            final boolean paused) {
        final State state = entry.state();
        final ReminderSend row = entry.row();
        final String to = (row == null || row.getToEmail() == null) ? "" : row.getToEmail();
        final String name = (entry.name() == null) ? "" : entry.name();
        final String action = actionOf(reminder, entry, sendable);
        final TripKind kind = (trip == null) ? null : trip.getKind();
        return ReminderViews.PersonLine.builder()
                .personId((entry.personId() == null) ? "" : entry.personId().getValue())
                .name(name)
                .when((entry.at() == null) ? "" : momentText.apply(entry.at()))
                .whenIso((entry.at() == null) ? "" : entry.at().toString())
                .note(noteOf(reminder, entry, paused, kind))
                .to((addressesShown || to.isBlank()) ? to : ReminderRecipients.ADDRESS_HIDDEN)
                .stateLabel(stateLabel(state, paused))
                .stateClass((state == State.COMING && paused) ? "off" : state.styleClass())
                .seg(state.segment())
                .action(action)
                .actionLabel(actionLabelOf(action))
                .actionConfirm(actionConfirmOf(action, name, kind))
                .key((row == null) ? "" : row.getSortKey()).build();
    }

    /** The person's one button, named once here so its label and its confirmation can never disagree. */
    private static String actionLabelOf(final String action) {
        return switch (action) {
            case "again" -> Text.get("feedback.reminderCommands.resend");
            case "allow" -> Text.get("feedback.reminderCommands.allowResend");
            case "send" -> Text.get("common.sendNow");
            default -> "";
        };
    }

    private static String actionConfirmOf(final String action, final String name, final TripKind kind) {
        return switch (action) {
            case "again" -> Text.get("feedback.reminderCommands.resendConfirm", name);
            case "allow" -> Text.forKind(kind, "feedback.reminderCommands.allowResendConfirm");
            case "send" -> Text.get("feedback.reminderCommands.sendOneConfirm", name);
            default -> "";
        };
    }

    private static String noteOf(final TripReminder reminder, final Entry entry, final boolean paused,
            final TripKind kind) {
        final ReminderSend row = entry.row();
        if (entry.state() == State.NO_FLIGHT) {
            return Text.forKind(kind, "feedback.reminderCommands.noteAddFlight");
        }
        if (row != null && row.isAgain()) {
            return Text.get("feedback.reminderCommands.noteAgain");
        }
        if (row != null && row.isManual() && entry.state() == State.SENT) {
            return Text.get("feedback.reminderCommands.noteByHand");
        }
        if (entry.planned() && entry.state() == State.COMING && paused) {
            return Text.get("feedback.reminderCommands.noteWouldBe");
        }
        // A flight can still move, and the send moves with it: the time shown is today's answer.
        return (entry.planned() && entry.state() == State.COMING && reminder.isPerTraveler())
                ? Text.get("feedback.reminderCommands.noteAsOfToday") : "";
    }

    /**
     * The one thing a facilitator can do for this person: a second copy to someone who has the message, release a
     * failed or stuck send, or send to someone who was missed. Nothing is offered that the bean would refuse: an
     * unapproved message sends to nobody, and a dated message that never ran is sent as a whole, from its row.
     */
    private static String actionOf(final TripReminder reminder, final Entry entry, final boolean sendable) {
        return switch (entry.state()) {
            case FAILED, SENDING -> "allow";
            case SENT -> sendable ? "again" : "";
            case CLEARED -> sendable ? "send" : "";
            case MISSED -> (sendable && (entry.row() != null || !reminder.isDated())) ? "send" : "";
            default -> "";
        };
    }

    // ------------------------------------------------------------------ the three shapes

    /**
     * A dated message. Once its date has run the answer is the ledger alone (who was reached, who was not): no
     * audience is read, and nobody who joined it afterwards is listed as owed a copy. Before that it is today's
     * audience, all in one state.
     */
    private List<Entry> dated(final TripReminder reminder) {
        final LocalDate date = reminder.sendDate(trip);
        if (date == null) {
            return List.of();
        }
        final List<ReminderSend> ran = ledger.stream().filter(send -> send.isDatedSendOf(reminder.getId(), date))
                .toList();
        if (!ran.isEmpty()) {
            return ran.stream().filter(send -> send.getOutcome() != ReminderSend.Outcome.NOBODY).map(Entry::of)
                    .toList();
        }
        final State state = !reminder.isApprovedFor(trip) ? State.HELD
                : ReminderClock.isPastCatchUp(config, reminder, date, now) ? State.MISSED : State.COMING;
        final Instant at = ReminderClock.momentOf(config, trip, reminder);
        return audience(reminder).stream().map(person -> Entry.of(person, state, at)).toList();
    }

    /** A flight message: each traveler by their ledger row when they have one, else by their own flight. */
    private List<Entry> perTraveler(final TripReminder reminder) {
        final Map<Person.Id, ReminderSend> sent = rowsByPerson(reminder);
        final boolean approved = reminder.isApprovedFor(trip);
        final List<Entry> out = new ArrayList<>();
        for (final Person person : audience(reminder)) {
            final ReminderSend row = sent.remove(person.getId());
            out.add((row != null) ? Entry.of(row) : flightEntry(reminder, person, approved));
        }
        // Someone who had it and has since left the audience (canceled, paid) still counts as sent to.
        sent.values().forEach(row -> out.add(Entry.of(row)));
        return out;
    }

    private Entry flightEntry(final TripReminder reminder, final Person person, final boolean approved) {
        final FlightTimes.First first = FlightTimes.firstFlight(trip, person.getId());
        if (first == null || first.leaves() == null) {
            return Entry.of(person, State.NO_FLIGHT, null);
        }
        final FlightTimes.Window window = FlightTimes.windowOf(reminder, first.leaves());
        return Entry.of(person, !approved ? State.HELD : window.isPastAt(now) ? State.MISSED : State.COMING,
                window.opens());
    }

    /** A triggered message: everyone it was sent to (the ledger) and everyone whose wait is not over (the jobs). */
    private List<Entry> triggered(final TripReminder reminder) {
        final Map<Person.Id, ReminderSend> sent = rowsByPerson(reminder);
        final boolean approved = reminder.isApprovedFor(trip);
        final List<Entry> out = new ArrayList<>(sent.values().stream().map(Entry::of).toList());
        for (final Job job : jobs()) {
            final Person.Id personId = Person.Id.from(job.getPayload().get(TripTriggers.PERSON_ID));
            final Person person = (!isWaitingFor(job, reminder) || sent.containsKey(personId)) ? null
                    : DAO.getInstance().getPerson(personId, Cached.YES).orElse(null);
            final State state = (person == null) ? null : waitingState(job.getStatus(), approved);
            if (state != null) {
                out.add(Entry.of(person, state, job.getRunAt()));
            }
        }
        return out;
    }

    /** A job waiting to send this message as it stands: scheduled for it, for the action it answers now. */
    private static boolean isWaitingFor(final Job job, final TripReminder reminder) {
        final String action = job.getPayload().get(TripTriggers.ACTION);
        return reminder.getId().equals(job.getPayload().get(TripTriggers.REMINDER_ID))
                && (action == null || reminder.getAction() == null || action.equals(reminder.getAction().name()));
    }

    /** A waiting job as a person's state; null for one that is done with (its send, if any, is in the ledger). */
    private static State waitingState(final JobStatus status, final boolean approved) {
        return switch (status) {
            case PENDING, RUNNING -> approved ? State.COMING : State.HELD;
            // Never started in time, or never finished: the person was not written to.
            case SKIPPED, FAILED -> State.MISSED;
            default -> null;
        };
    }

    /** The trip's waiting sends, read once and only when a triggered message's people are asked for. */
    private List<Job> jobs() {
        if (jobs == null) {
            jobs = jobSource.get().stream().filter(job -> TriggeredSend.TYPE.equals(job.getType())
                    && job.getPayload() != null).toList();
        }
        return jobs;
    }

    /** This message's ledger rows by person, the newest when there are several (a dated row is not asked this). */
    private Map<Person.Id, ReminderSend> rowsByPerson(final TripReminder reminder) {
        final Map<Person.Id, ReminderSend> out = new LinkedHashMap<>();
        for (final ReminderSend send : ledger) {
            // The ledger is newest first, so the first row seen for a person is the one that stands.
            // Only the slot the message writes NOW: a row from before it changed shape or action is not a send
            // of this message as it stands, and is listed under "Earlier sends" instead.
            if (send.getPersonId() != null && send.isInSlot(reminder.getId(), reminder.ledgerSlot())) {
                out.putIfAbsent(send.getPersonId(), send);
            }
        }
        return out;
    }

    private List<Person> audience(final TripReminder reminder) {
        return audiences.computeIfAbsent(reminder.getAudience(), this::audienceShown);
    }

    private List<Person> audienceShown(final TripReminder.Audience audience) {
        return recipients.audienceShown(trip, audience);
    }

    /**
     * The sends that belong to no row above: of a message since deleted, or of a dated message on a date it has
     * since been moved off. Listed once, at the foot of the page, so that nothing that went out is ever hidden
     * by an edit.
     */
    public List<ReminderSend> earlierSends() {
        return ledger.stream().filter(send -> send.getOutcome() != ReminderSend.Outcome.NOBODY && !isOnARow(send))
                .toList();
    }

    private boolean isOnARow(final ReminderSend send) {
        final TripReminder reminder = (plan == null) ? null : plan.reminder(send.getReminderId());
        return reminder != null && (!reminder.isDated() ? send.isInSlot(reminder.getId(), reminder.ledgerSlot())
                : send.getSlot() == null && send.isDatedSendOf(reminder.getId(), reminder.sendDate(trip)));
    }
}
