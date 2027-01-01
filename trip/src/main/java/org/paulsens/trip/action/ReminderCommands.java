package org.paulsens.trip.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.ReminderDefaults;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.mail.MailCatalog;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.EnumLabels;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.TemplateKind;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.reminder.TripTriggers;
import org.paulsens.trip.schedule.Scheduler;
import org.paulsens.trip.security.Digests;
import org.paulsens.trip.util.EmailAddresses;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.MoneyForms.parse;
import static org.paulsens.trip.action.PageFeedback.info;
import static org.paulsens.trip.action.PageFeedback.refuse;
import static org.paulsens.trip.action.PageFeedback.refuseInto;
import static org.paulsens.trip.action.PageFeedback.warn;

/**
 * A trip's Communications page, exposed as {@code #{reminder}} ({@code docs/reminders.md}): what the trip says
 * to its travelers and when. It lists the scheduled messages, lets a facilitator word, preview, test and
 * APPROVE each one, shows the mail the trip already sends by itself, and shows what actually went out.
 *
 * <p>The promise the page makes is that nothing scheduled goes out unseen. This bean keeps its half by writing
 * every new or edited message as a DRAFT; the other half is {@link TripReminder#isApprovedFor}, which
 * {@link ReminderSender} re-checks at the moment of sending. One gate ({@link ReminderGate}) covers every
 * method: whoever can see a trip's messages is whoever answers for them.
 */
@Slf4j
@Named("reminder")
@ApplicationScoped
public class ReminderCommands {
    static final int MAX_REMINDERS = 40;
    static final int MAX_NAME = 80;
    static final int MAX_SUBJECT = 200;
    static final int MAX_BODY = 50_000;
    static final int MAX_PUSH = 180;
    static final int MAX_DAYS = 365;
    /** The longest wait after an action, and the furthest before a flight, in days; {@link #MAX_HOURS} in hours. */
    static final int MAX_EACH_DAYS = 30;
    static final int MAX_HOURS = 72;
    private static final int MINUTES_PER_DAY = 24 * 60;
    private static final int QUARTER_HOUR = 15;
    /**
     * The refusal of a body holding a tag too long to read, in practice a pasted image (see hasUnreadableTag).
     * This constant and the next are the English the unit tests pin; the page reads the bundle's keys
     * ({@code feedback.reminderCommands.tagTooLong} and {@code .formattingRemoved}), whose English is the same.
     */
    static final String TAG_TOO_LONG = "Something pasted into this message (usually an image) is too large to "
            + "send. Remove it, then save.";
    static final String FORMATTING_REMOVED = "Some formatting this message cannot carry (a video, a frame, a style "
            + "other than a color, size, alignment or indent, a link that is not a full web, email or phone address, "
            + "an image that is not a full web address, or a field inside a link or image address) was removed. "
            + "Check the preview.";
    /** Test emails one person may send in one clock hour: plenty for wording work, useless as a mail relay. */
    static final int MAX_TESTS_PER_HOUR = 20;
    /** The raw body is refused above this before it is cleaned: the cleaner's cost grows with its input. */
    static final int MAX_RAW_BODY = 4 * MAX_BODY;
    /** A send date: "Thu, Sep 3, 2026" in English, the reader's own shape elsewhere. */
    private static final String DAY = "yMMMEd";
    /** A send's moment; English keeps its comma-free "Sep 3, 2026 3:05 PM". */
    private static final String MOMENT = "yMMMdjm";
    private static final String MOMENT_ENGLISH = "MMM d, yyyy h:mm a";
    /** A message id as the page may send it back: what {@code UUID.toString} writes, and nothing longer. */
    private static final Pattern ROW_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    /** Where a message moved to the flight lane starts: the day before, with an hour to spare for check-in. */
    private static final int DEFAULT_FLIGHT_HOURS = 25;
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * The test-send counts kept here when the cache cannot count ({@link #underTestLimit}): one clock hour's
     * counts per person. The hour is held beside them, never read back out of a key, so a change to the cache
     * key's format cannot make the sweep drop the current hour.
     */
    private static final AtomicReference<HourCounts> LOCAL_TEST_COUNTS = new AtomicReference<>(new HourCounts(-1));

    private final Supplier<Caller> callerSource;
    private final Supplier<AuditCommands> auditSource;
    private final Supplier<ReminderSender> senderSource;
    private final Supplier<Instant> clock;
    private final Supplier<ConfigCommands> configSource;
    private final Supplier<CacheClient> cacheSource;
    private final ReminderGate gate;
    private final ReminderRecipients recipients;

    /** One clock hour of in-JVM test-send counts, keyed by person id. */
    private record HourCounts(long hour, Map<String, AtomicLong> counts) {
        HourCounts(final long hour) {
            this(hour, new ConcurrentHashMap<>());
        }
    }

    public ReminderCommands() {
        this(Caller::current);
    }

    /** Test seam (the BudgetCommands pattern): {@code Caller.current()} needs a FacesContext tests lack. */
    public ReminderCommands(final Supplier<Caller> callerSource) {
        this(callerSource, AuditCommands::new, ReminderSender::new, new ReminderRecipients(), Instant::now);
    }

    ReminderCommands(final Supplier<Caller> callerSource, final Supplier<AuditCommands> auditSource,
            final Supplier<ReminderSender> senderSource, final ReminderRecipients recipients,
            final Supplier<Instant> clock) {
        this(callerSource, auditSource, senderSource, recipients, clock, ConfigCommands::new,
                () -> DAO.getInstance().getCacheClient());
    }

    /** Test seam for the settings ({@code reminders.enabled}, the run hour) and the cache that counts test sends. */
    ReminderCommands(final Supplier<Caller> callerSource, final Supplier<AuditCommands> auditSource,
            final Supplier<ReminderSender> senderSource, final ReminderRecipients recipients,
            final Supplier<Instant> clock, final Supplier<ConfigCommands> configSource,
            final Supplier<CacheClient> cacheSource) {
        this.callerSource = callerSource;
        this.auditSource = auditSource;
        this.senderSource = senderSource;
        this.recipients = recipients;
        this.clock = clock;
        this.configSource = configSource;
        this.cacheSource = cacheSource;
        final Supplier<OrgCommands> orgSource = () -> new OrgCommands(callerSource);
        this.gate = new ReminderGate(callerSource, () -> new TripCommands(orgSource));
    }

    // ================================================================== gate and clock

    /** May see, write, approve and send this trip's messages ({@link ReminderGate}). */
    public boolean canManage(final String tripId) {
        return gate.canManage(tripId);
    }

    /** Whether the site's daily send is switched on; off, approved messages wait (Send now still works). */
    public boolean isSendingOn() {
        return configSource.get().getBoolean(KnownSettings.REMINDERS_ENABLED);
    }

    /** Today where the messages are scheduled: {@link ReminderClock}, the scheduler's own answer. */
    LocalDate today() {
        return ReminderClock.today(configSource.get(), clock.get());
    }

    /** What day it is where {@code reminder} is read: its own zone, as the row, the board and the sweep read it. */
    private LocalDate dayOf(final TripReminder reminder) {
        return ReminderClock.dayFor(configSource.get(), reminder, clock.get());
    }

    private Caller caller() {
        return callerSource.get();
    }

    private static TripReminderPlan planOf(final Trip trip) {
        return DAO.getInstance().getReminderPlan(trip.getId()).orElseGet(() -> TripReminderPlan.builder()
                .tripId(trip.getId()).orgId(trip.getOrgId()).build());
    }

    // ================================================================== the dashboard card

    /**
     * The Reports dashboard card, from ONE read of the plan: the big line says what needs the facilitator, else
     * what happens next; the small line how many messages are scheduled and how many of them are approved.
     */
    public ReminderViews.Card card(final String tripId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        if (trip == null) {
            return new ReminderViews.Card("", "");
        }
        final List<TripReminder> reminders = planOf(trip).getReminders();
        if (reminders.isEmpty()) {
            return new ReminderViews.Card(Text.get("feedback.reminderCommands.cardNoMessages"),
                    Text.forKind(trip.getKind(), "feedback.reminderCommands.cardNothingScheduled"));
        }
        final long approved = reminders.stream().filter(r -> r.isApprovedFor(trip)).count();
        final long waiting = reminders.size() - approved;
        final String subline = Text.get("feedback.reminderCommands.cardApprovedCount", approved, reminders.size());
        if (waiting > 0) {
            return new ReminderViews.Card(Text.get("feedback.reminderCommands.cardNeedApproval", waiting), subline);
        }
        final LocalDate next = nextSend(trip, reminders);
        return new ReminderViews.Card((next == null) ? Text.get("feedback.reminderCommands.cardAllSent")
                : Text.get("feedback.reminderCommands.cardNext", day(next)), subline);
    }

    /** The earliest date an approved message is still to go out on; null when every one has been sent. */
    private LocalDate nextSend(final Trip trip, final List<TripReminder> reminders) {
        final LocalDate today = today();
        final List<ReminderSend> history = DAO.getInstance().getReminderSends(trip.getId());
        // Only a dated message has a next date; a flight or triggered one goes to each person at their own time.
        return reminders.stream()
                .filter(r -> r.isDated() && r.isApprovedFor(trip)
                        && !ReminderSend.ran(history, r.getId(), r.sendDate(trip)))
                .map(r -> r.sendDate(trip)).filter(date -> !date.isBefore(today))
                .min(Comparator.naturalOrder()).orElse(null);
    }

    // ================================================================== the schedule

    /** The trip's scheduled messages, earliest send date first, undated ones last. */
    public List<ReminderViews.Row> rows(final String tripId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        if (trip == null) {
            return List.of();
        }
        return rowsOf(trip, planOf(trip), DAO.getInstance().getReminderSends(tripId));
    }

    private List<ReminderViews.Row> rowsOf(final Trip trip, final TripReminderPlan plan,
            final List<ReminderSend> history) {
        final Instant now = clock.get();
        final List<TripReminder> ordered = new ArrayList<>(plan.getReminders());
        ordered.sort(Comparator.comparing((TripReminder r) -> r.sendDate(trip),
                Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(TripReminder::getName));
        final List<ReminderViews.Row> rows = new ArrayList<>();
        for (final TripReminder reminder : ordered) {
            rows.add(rowOf(trip, reminder, history, now));
        }
        return rows;
    }

    /**
     * Everything the page shows of the trip's messages, for ONE request: the rows, and (worked out only when the
     * page asks) the people under each ({@link ReminderBoard}). An empty board for a trip the caller may not
     * manage.
     */
    public ReminderBoard board(final String tripId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        if (trip == null) {
            return ReminderBoard.empty();
        }
        final TripReminderPlan plan = planOf(trip);
        final List<ReminderSend> history = DAO.getInstance().getReminderSends(tripId);
        return new ReminderBoard(rowsOf(trip, plan, history), trip, plan, history, clock.get(), configSource.get(),
                recipients, isSendingOn(), gate.sight(tripId).contact(), this::moment,
                () -> new Scheduler().listFor(TripTriggers.ownerOf(tripId)));
    }

    /** A moment for the person reading the page, in the site's zone: what a reader without scripts sees. */
    private String moment(final Instant at) {
        return momentIn(at, ReminderClock.zone(configSource.get()));
    }

    private static String momentIn(final Instant at, final ZoneId zone) {
        return Formats.format(at.atZone(zone), MOMENT, MOMENT_ENGLISH, RequestContext.currentLocale());
    }

    private ReminderViews.Row rowOf(final Trip trip, final TripReminder reminder, final List<ReminderSend> history,
            final Instant now) {
        return reminder.isDated() ? datedRow(trip, reminder, history, now) : eachRow(trip, reminder);
    }

    /** What every row says, whatever its shape; the caller adds when it goes and where it stands. */
    private static ReminderViews.Row.RowBuilder rowBase(final TripReminder reminder, final Status status) {
        return ReminderViews.Row.builder().id(reminder.getId()).name(reminder.getName())
                .kindLabel(reminder.getKind().getLabel()).scheduleText(reminder.getScheduleText())
                .channel(reminder.isPush() ? Text.get("feedback.reminderCommands.channelEmailAndPush")
                        : Text.get("common.email"))
                .statusLabel(status.label()).statusClass(status.styleClass()).statusNote(status.note())
                .statusHint(status.hint());
    }

    private ReminderViews.Row datedRow(final Trip trip, final TripReminder reminder,
            final List<ReminderSend> history, final Instant now) {
        final LocalDate date = reminder.sendDate(trip);
        final LocalDate today = ReminderClock.dayFor(configSource.get(), reminder, now);
        final boolean approved = reminder.isApprovedFor(trip);
        final List<ReminderSend> ran = history.stream().filter(s -> s.isDatedSendOf(reminder.getId(), date)).toList();
        final Status status = statusOf(trip, reminder, date, approved, ran, now);
        final Instant at = ReminderClock.momentOf(configSource.get(), trip, reminder);
        return rowBase(reminder, status).dated(true)
                .sendDateText((date == null) ? Text.get("feedback.reminderCommands.noDate") : day(date))
                .whenMain((at == null) ? Text.get("feedback.reminderCommands.noDate")
                        : momentIn(at, reminder.zoneOr(ReminderClock.zone(configSource.get()))))
                .whenIso((at == null) ? "" : at.toString()).whenSub(reminder.getScheduleText())
                .audienceLabel(reminder.getAudience().getLabel())
                .approved(approved).approvable(date != null && !approved)
                // Offered again after a run: the ledger keeps everyone already sent to one message, so a second
                // click reaches only a traveler whose failed send was cleared, or who joined the audience since.
                .sendable(approved && !date.isAfter(today))
                .sendLabel(ran.isEmpty() ? Text.get("common.sendNow")
                        : Text.get("feedback.reminderCommands.sendToMissed"))
                // Off only matters to a message that has not gone and could still go by itself.
                .paused(!isSendingOn() && date != null && ran.isEmpty()
                        && !ReminderClock.isPastCatchUp(configSource.get(), reminder, date, now)).build();
    }

    /** A flight or triggered message: no date and no run, so it stands where its approval stands. */
    private ReminderViews.Row eachRow(final Trip trip, final TripReminder reminder) {
        final boolean approved = reminder.isApprovedFor(trip);
        final boolean paused = !isSendingOn() && !reminder.isRightAway();
        final Status status = eachStatus(trip, reminder, approved, paused);
        return rowBase(reminder, status).dated(false).triggered(reminder.isTriggered()).sendDateText("")
                .whenMain(reminder.isPerTraveler()
                        ? Text.forKind(trip.getKind(), "feedback.reminderCommands.eachOwnTime")
                        : reminder.getScheduleText())
                .whenIso("").whenSub(reminder.isPerTraveler() ? reminder.getScheduleText() : "")
                .audienceLabel(reminder.isTriggered() ? EnumLabels.of("labels.reminder.to", reminder.getAction())
                        : reminder.getAudience().getLabel())
                .approved(approved).approvable(!approved)
                // Always offered while approved: it reaches whoever was missed or released, and says so when
                // nobody is. Working that out here would read every traveler on every click of the page.
                .sendable(approved).sendLabel(Text.get("feedback.reminderCommands.sendToMissed"))
                .paused(paused).build();
    }

    private static Status eachStatus(final Trip trip, final TripReminder reminder, final boolean approved,
            final boolean paused) {
        if (reminder.isApprovalStale(trip)) {
            return new Status(Text.get("feedback.reminderCommands.statusChanged"), "changed",
                    Text.get("feedback.reminderCommands.noteChangedRule"));
        }
        if (!approved) {
            return new Status(Text.get("feedback.reminderCommands.statusDraft"), "draft",
                    Text.get("feedback.reminderCommands.noteDraft"));
        }
        final String by = nameOf(reminder.getApprovedBy());
        return new Status(Text.get("feedback.reminderCommands.statusApproved"), "approved", paused
                ? Text.get("feedback.reminderCommands.noteApprovedSendingOff", by)
                : Text.get("feedback.reminderCommands.noteApproved", by));
    }

    /**
     * What a row says about where its message stands. {@code hint} is the note as the page shows it under the
     * "Sent to x / y people" line, which already says how many were reached.
     */
    private record Status(String label, String styleClass, String note, String hint) {
        Status(final String label, final String styleClass, final String note) {
            this(label, styleClass, note, note);
        }
    }

    private Status statusOf(final Trip trip, final TripReminder reminder, final LocalDate date,
            final boolean approved, final List<ReminderSend> ran, final Instant now) {
        final LocalDate today = ReminderClock.dayFor(configSource.get(), reminder, now);
        if (date == null) {
            return new Status(Text.get("feedback.reminderCommands.noDate"), "nodate",
                    missingDateNote(reminder, trip.getKind()));
        }
        if (reminder.isApprovalStale(trip)) {
            return new Status(Text.get("feedback.reminderCommands.statusChanged"), "changed",
                    Text.get("feedback.reminderCommands.noteChanged"));
        }
        if (!approved) {
            return new Status(Text.get("feedback.reminderCommands.statusDraft"), "draft", date.isBefore(today)
                    ? Text.get("feedback.reminderCommands.noteDraftPast")
                    : Text.get("feedback.reminderCommands.noteDraft"));
        }
        if (!ran.isEmpty()) {
            return ranStatus(ran);
        }
        final String by = nameOf(reminder.getApprovedBy());
        if (ReminderClock.isPastCatchUp(configSource.get(), reminder, date, now)) {
            return new Status(Text.get("feedback.reminderCommands.statusMissed"), "missed",
                    Text.get("feedback.reminderCommands.noteMissed", by));
        }
        return new Status(Text.get("feedback.reminderCommands.statusApproved"), "approved", isSendingOn()
                ? Text.get("feedback.reminderCommands.noteApproved", by)
                : Text.get("feedback.reminderCommands.noteApprovedSendingOff", by));
    }

    /** The status of a message whose run happened: how many it reached, and how many sends did not go through. */
    private static Status ranStatus(final List<ReminderSend> ran) {
        final long sent = ran.stream().filter(s -> s.getOutcome() == ReminderSend.Outcome.SENT).count();
        final long failed = ran.stream().filter(s -> s.getOutcome() == ReminderSend.Outcome.FAILED
                || s.getOutcome() == ReminderSend.Outcome.CLAIMED).count();
        final String note = (failed == 0) ? Text.get("feedback.reminderCommands.noteSent", sent)
                : Text.get("feedback.reminderCommands.noteSentSomeFailed", sent, String.valueOf(failed));
        final String hint = (failed == 0) ? "" : Text.get("feedback.reminderCommands.noteSomeDidNotGo", failed);
        return (sent == 0 && failed > 0)
                ? new Status(Text.get("labels.enum.ReminderSend.Outcome.FAILED"), "failed", note, hint)
                : new Status(Text.get("labels.enum.ReminderSend.Outcome.SENT"), "sent", note, hint);
    }

    private static String missingDateNote(final TripReminder reminder, final TripKind kind) {
        return switch (reminder.getAnchor()) {
            case BALANCE_DUE_DATE -> Text.forKind(kind, "feedback.reminderCommands.noBalanceDueDate");
            case FIXED_DATE -> Text.get("feedback.reminderCommands.chooseADate");
            case TRIP_END -> Text.forKind(kind, "feedback.reminderCommands.noEndDate");
            // FIRST_FLIGHT and ACTION never get here: only a dated message can lack its date.
            default -> Text.forKind(kind, "feedback.reminderCommands.noStartDate");
        };
    }

    private static String nameOf(final Person.Id personId) {
        final Person person = (personId == null) ? null
                : DAO.getInstance().getPerson(personId, Cached.YES).orElse(null);
        return (person == null) ? "someone" : CheckinCommands.displayName(person);
    }

    // ================================================================== the message dialog

    /** The token vocabulary, for the dialog's reference list. */
    public List<ReminderText.Token> getTokens() {
        return ReminderText.TOKENS;
    }

    /**
     * What a dated message's day can be tied to, for the dialog: "The trip start", "A date I choose". The two
     * shapes with no day (a flight, an action) are lanes of the dialog, not ties.
     */
    public List<ReminderViews.Choice> anchorChoices() {
        final List<ReminderViews.Choice> out = new ArrayList<>();
        for (final TripReminder.Anchor anchor : TripReminder.Anchor.values()) {
            if (anchor.isDated()) {
                final String label = anchor.getLabel();
                out.add(new ReminderViews.Choice(anchor.name(), label.substring(0, 1).toUpperCase(Locale.ROOT)
                        + label.substring(1)));
            }
        }
        return out;
    }

    /** What a triggered message can answer, for the dialog's menu: "someone registers". */
    public List<ReminderViews.Choice> actionChoices() {
        final List<ReminderViews.Choice> out = new ArrayList<>();
        for (final TripReminder.Action action : TripReminder.Action.values()) {
            out.add(new ReminderViews.Choice(action.name(), action.getLabel()));
        }
        return out;
    }

    /** The times of day a message can go out at, a quarter of an hour apart: "09:00" as "9:00 AM". */
    public List<ReminderViews.Choice> timeChoices() {
        final List<ReminderViews.Choice> out = new ArrayList<>();
        for (int minutes = 0; minutes < MINUTES_PER_DAY; minutes += QUARTER_HOUR) {
            final LocalTime time = LocalTime.ofSecondOfDay(minutes * 60L);
            out.add(new ReminderViews.Choice(time.toString(),
                    Formats.format(time, "jm", RequestContext.currentLocale())));
        }
        return out;
    }

    /**
     * The units a flight or action message's wait is counted in, for the dialog's two menus ("hours", "days"):
     * one list, so the two menus cannot offer different units.
     */
    public List<ReminderViews.Choice> unitChoices() {
        return List.of(new ReminderViews.Choice("HOURS", Text.get("common.hours")),
                new ReminderViews.Choice("DAYS", Text.get("common.days")));
    }

    /** Who a custom message can go to, for the dialog's menu. */
    public List<ReminderViews.Choice> audienceChoices() {
        final List<ReminderViews.Choice> out = new ArrayList<>();
        for (final TripReminder.Audience audience : TripReminder.Audience.values()) {
            out.add(new ReminderViews.Choice(audience.name(), audience.getLabel()));
        }
        return out;
    }

    /** The audience of the message in the dialog, in words: a built-in kind's is fixed and only shown. */
    public String audienceLabel(final ReminderViews.Form form) {
        final TripReminder.Kind kind = (form == null) ? null : parse(TripReminder.Kind.class, form.getKind());
        return (kind == null || kind.getAudience() == null) ? "" : kind.getAudience().getLabel();
    }

    /** A blank form for "Add custom message". */
    public ReminderViews.Form newForm() {
        return new ReminderViews.Form();
    }

    /**
     * The form "Add custom message" opens on: a week before the trip starts (or today, when that has passed or
     * the trip has no start), at the site's hour. Its zone is left blank for the page to fill with the author's
     * own, which is the clock the time is chosen on.
     */
    public ReminderViews.Form newFormFor(final String tripId) {
        final ReminderViews.Form form = newForm();
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final LocalDate start = TripReminder.dateOf(TripReminder.Anchor.TRIP_START, trip);
        form.setSendTime(ReminderClock.runTime(configSource.get()).toString());
        form.setDay((start == null) ? today() : start.minusDays(form.getDays()));
        place(tripId, form, null);
        form.setProblem(null);
        return form;
    }

    /**
     * When the form's message would go, in the words the page's row will use: "7 days before the trip start",
     * "25 hours before their first flight". Blank while the form names no "when" at all.
     */
    public String whenText(final ReminderViews.Form form) {
        return (form == null || parse(TripReminder.Anchor.class, form.getAnchor()) == null) ? ""
                : scheduled(form, TripReminder.builder()).build().getScheduleText();
    }

    /** The form for editing one message; a blank form when it no longer exists. */
    public ReminderViews.Form formFor(final String tripId, final String reminderId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final TripReminder reminder = (trip == null) ? null : planOf(trip).reminder(reminderId);
        final ReminderViews.Form form = new ReminderViews.Form();
        if (reminder == null) {
            return form;
        }
        form.setId(reminder.getId());
        form.setKind(reminder.getKind().name());
        form.setName(reminder.getName());
        form.setAnchor(reminder.getAnchor().name());
        final boolean hours = reminder.getOffsetHours() != 0;
        final int offset = hours ? reminder.getOffsetHours() : reminder.getOffsetDays();
        form.setTiming((offset < 0) ? "BEFORE" : (offset > 0) ? "AFTER" : "ON");
        form.setDays(Math.abs(offset));
        form.setUnit(hours ? "HOURS" : "DAYS");
        form.setFixedDate(reminder.getFixedDate());
        form.setDay(reminder.sendDate(trip));
        // A message stored before it had a time of its own shows the site's hour, which is when it goes out;
        // saving it then stores that hour and the author's zone, and it waits for approval like any edit.
        form.setSendTime(((reminder.getSendTime() == null) ? ReminderClock.runTime(configSource.get())
                : reminder.getSendTime()).toString());
        form.setZone(reminder.zoneOr(ReminderClock.zone(configSource.get())).getId());
        form.setAction((reminder.getAction() == null) ? TripReminder.Action.REGISTERED.name()
                : reminder.getAction().name());
        form.setAudience(reminder.getAudience().name());
        form.setSubject(reminder.getSubject());
        // Cleaned on the way out like every other place the body is written: the editor loads it as HTML. A stored
        // body the cleaner now changes (a field inside a link address, refused in mail since 2026-11-23) is said, as
        // the save says it, never dropped without a word.
        final RichTextHtml.Cleaned body = RichTextHtml.cleanNoting(reminder.getBody());
        if (body.dropped()) {
            warn(formattingRemoved("feedback.reminderCommands.formattingRemoved"));
        }
        form.setBody(body.body());
        form.setPushText(reminder.getPushText());
        return form;
    }

    /**
     * Adds or edits one message. Always stored as a DRAFT: whatever was approved before, the facilitator has
     * to look at the new wording or date and approve that. Refusals land on {@code form.problem}.
     */
    public boolean save(final String tripId, final ReminderViews.Form form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : form::setProblem;
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        if (form == null) {
            return refuse(Text.get("feedback.shared.nothingToSave"));
        }
        // The body through the one mail check, cleaned ONCE: the check and the stored body judge the same input.
        final Mailable body = mailable(form.getBody(), "feedback.reminderCommands.tagTooLong");
        final String dayProblem = dayProblem(trip, form);
        final String problem = (dayProblem != null) ? dayProblem : formProblem(form, body);
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        final TripReminderPlan plan = planOf(trip);
        final boolean adding = form.getId() == null || form.getId().isBlank();
        final TripReminder existing = adding ? null : plan.reminder(form.getId());
        if (!adding && existing == null) {
            return refuseInto(refusal, Text.get("feedback.reminderCommands.noLongerExists"));
        }
        if (adding && plan.getReminders().size() >= MAX_REMINDERS) {
            return refuseInto(refusal,
                    Text.forKind(trip.getKind(), "feedback.reminderCommands.tooManyMessages", MAX_REMINDERS));
        }
        final TripReminder.Kind kind = adding ? TripReminder.Kind.CUSTOM : existing.getKind();
        if (form.isTriggered() && kind != TripReminder.Kind.CUSTOM) {
            // A built-in kind IS its audience (everyone who owes, everyone with a document to sign); a triggered
            // message goes to the one person something happened to.
            return refuseInto(refusal, Text.get("feedback.reminderCommands.kindNeedsAudience"));
        }
        final RichTextHtml.Cleaned cleaned = body.cleaned();
        final TripReminder reminder = scheduled(form, TripReminder.builder()
                .id(adding ? UUID.randomUUID().toString() : existing.getId())
                // The kind is what the message IS (and fixes its audience), so an edit can never change it.
                .kind(kind)
                .name(form.getName().trim())
                .audience(parse(TripReminder.Audience.class, form.getAudience()))
                .subject(form.getSubject().trim()).body(cleaned.body())
                .pushText((form.getPushText() == null) ? "" : form.getPushText().trim())
                .status(TripReminder.Status.DRAFT)).build();
        if (!reminder.isReachable(trip)) {
            return refuseInto(refusal, tooLate(trip.getKind()));
        }
        plan.put(reminder);
        if (!persist(trip, plan, refusal, (adding ? "added" : "edited") + " '" + reminder.getName() + "' (draft)")) {
            return false;
        }
        form.setId(reminder.getId());
        form.setProblem(null);
        info(Text.get("feedback.reminderCommands.savedAsDraft"));
        if (cleaned.dropped()) {
            // Still saved: the stored body is safe and is what the review shows. But a pasted video or frame, or a
            // link with no scheme, would vanish without a word, and a dead link is easy to approve unnoticed.
            warn(formattingRemoved("feedback.reminderCommands.formattingRemoved"));
        }
        return true;
    }

    /**
     * The Day box is what the author sees, so it wins: when it no longer says the day the stored fields give (it
     * was typed and Save pressed before the page asked), the fields are written from it, counted from the date
     * they already name. A day that had to be moved (it has passed) is refused once, in words, with the moved
     * day showing.
     *
     * @return the reason the save must wait, or null.
     */
    private String dayProblem(final Trip trip, final ReminderViews.Form form) {
        final TripReminder.Anchor anchor = parse(TripReminder.Anchor.class, form.getAnchor());
        if (anchor == null || !anchor.isDated() || form.getDay() == null
                || form.getDay().equals(scheduled(form, TripReminder.builder()).build().sendDate(trip))) {
            return null;
        }
        place(trip.getId(), form, anchor);
        return form.getProblem();
    }

    /**
     * The form's "when" on a message being built, by shape. A dated message stores days from its anchor (or the
     * chosen date) and, when the form gives one, its own time of day and zone; a flight or triggered message
     * stores its count in the unit chosen, before a flight and after an action, and no date at all.
     */
    private TripReminder.TripReminderBuilder scheduled(final ReminderViews.Form form,
            final TripReminder.TripReminderBuilder builder) {
        final TripReminder.Anchor anchor = parse(TripReminder.Anchor.class, form.getAnchor());
        builder.anchor(anchor);
        if (!anchor.isDated()) {
            final int signed = (anchor == TripReminder.Anchor.FIRST_FLIGHT) ? -form.getDays() : form.getDays();
            final boolean hours = "HOURS".equals(form.getUnit());
            return builder.offsetDays(hours ? 0 : signed).offsetHours(hours ? signed : 0)
                    .action(parse(TripReminder.Action.class, form.getAction()));
        }
        final boolean fixed = anchor == TripReminder.Anchor.FIXED_DATE;
        final int days = (fixed || "ON".equals(form.getTiming())) ? 0 : form.getDays();
        final LocalTime time = timeOf(form.getSendTime());
        return builder.offsetDays("BEFORE".equals(form.getTiming()) ? -days : days)
                .fixedDate(fixed ? form.getFixedDate() : null).sendTime(time)
                // A time is always stored with the zone it was chosen in: the browser's, else the site's.
                .zone((time == null) ? null : zoneOf(form.getZone()).getId());
    }

    /** "HH:mm" as a time; null for a blank or unreadable one (the message then keeps the site's hour). */
    private static LocalTime timeOf(final String text) {
        try {
            return (text == null || text.isBlank()) ? null : LocalTime.parse(text.trim());
        } catch (final DateTimeException ex) {
            return null;
        }
    }

    /** A zone id sent by the page as a zone; the site's when it is blank or not one. It is input, never trusted. */
    private ZoneId zoneOf(final String id) {
        try {
            return (id == null || id.isBlank()) ? ReminderClock.zone(configSource.get()) : ZoneId.of(id.trim());
        } catch (final DateTimeException ex) {
            return ReminderClock.zone(configSource.get());
        }
    }

    /**
     * A warning that the mail cleaner dropped something, worded by {@code key} around ONE list of what mail cannot
     * carry ({@code feedback.reminderCommands.cannotCarry}), shared by the scheduled messages and the mail merge, so
     * that a new rule in the cleaner is named in every warning at once.
     */
    static String formattingRemoved(final String key) {
        return Text.get(key, Text.get("feedback.reminderCommands.cannotCarry"));
    }

    /**
     * The body as it is stored: Quill may percent-encode a placeholder typed as a link address, so the braces
     * are put back first, and then everything not on {@link RichTextHtml}'s allowlist is removed. A facilitator
     * writes this text and admins read it unescaped, so it is an allowlist, never a blocklist.
     */
    static String cleanBody(final String html) {
        return cleanNoting(html).body();
    }

    /**
     * {@link #cleanBody}, with whether the cleaner dropped something the writer could see. Part of {@link #mailable}.
     */
    private static RichTextHtml.Cleaned cleanNoting(final String html) {
        return RichTextHtml.cleanNoting(bracesRestored(html));
    }

    /**
     * Why a mail body as typed is refused before it is cleaned, or null: longer than any message may be (the
     * cleaner's cost grows with its input), a link too long to read, or a paste too large (named by
     * {@code pasteTooLarge}, worded for the page's own button). Part of {@link #mailable}.
     */
    private static String rawMailProblem(final String raw, final String pasteTooLarge) {
        if (raw != null && raw.length() > MAX_RAW_BODY) {
            return Text.get("feedback.reminderCommands.messageTooLong");
        }
        if (RichTextHtml.hasUnreadableLink(raw)) {
            return Text.get("feedback.reminderCommands.linkTooLong");
        }
        return RichTextHtml.hasUnreadableTag(raw) ? Text.get(pasteTooLarge) : null;
    }

    /** A body as the site mails it: why it is refused (or null), and the cleaned body (null when refused raw). */
    public record Mailable(String problem, RichTextHtml.Cleaned cleaned) {
    }

    /**
     * A mail body through the one allowlist for everything the site mails: refused before it is cleaned when too long
     * or holding what the cleaner could only write out as text ({@link #rawMailProblem}, the paste refusal named by
     * {@code pasteTooLarge}), then cleaned, then refused when it says nothing ({@link #cleanedMailProblem}). The ONE
     * sequence for a scheduled message, the mail merge and the REST send, so a step added here reaches all three.
     */
    static Mailable mailable(final String raw, final String pasteTooLarge) {
        final String rawProblem = rawMailProblem(raw, pasteTooLarge);
        if (rawProblem != null) {
            return new Mailable(rawProblem, null);
        }
        final RichTextHtml.Cleaned cleaned = cleanNoting(raw);
        return new Mailable(cleanedMailProblem(cleaned.body()), cleaned);
    }

    /**
     * Why a cleaned mail body is refused, or null: it says and shows nothing (a body that was only a video cleans to
     * an empty paragraph, review 2026-11-23), or it is longer than a message may be once cleaned. Part of
     * {@link #mailable}, like {@link #rawMailProblem}.
     */
    private static String cleanedMailProblem(final String body) {
        if (WaiverHtml.isBlank(body) && !body.contains("<img")) {
            return Text.get("feedback.reminderCommands.bodyMissing");
        }
        return body.length() > MAX_BODY ? Text.get("feedback.reminderCommands.messageTooLong") : null;
    }

    private static String bracesRestored(final String html) {
        return (html == null) ? "" : html.replace("%7B%7B", "{{").replace("%7D%7D", "}}")
                .replace("%7b%7b", "{{").replace("%7d%7d", "}}");
    }

    private static String formProblem(final ReminderViews.Form form, final Mailable body) {
        if (form.getName() == null || form.getName().isBlank()) {
            return Text.get("feedback.reminderCommands.nameMissing");
        }
        if (form.getName().trim().length() > MAX_NAME) {
            return Text.get("feedback.reminderCommands.nameTooLong", MAX_NAME);
        }
        final TripReminder.Anchor anchor = parse(TripReminder.Anchor.class, form.getAnchor());
        if (anchor == null) {
            return Text.get("feedback.reminderCommands.chooseWhen");
        }
        final String when = anchor.isDated() ? datedProblem(form, anchor) : eachProblem(form, anchor);
        if (when != null) {
            return when;
        }
        // A triggered message goes to the person the action happened to: it has no audience to choose.
        if (form.isCustom() && !form.isTriggered()
                && parse(TripReminder.Audience.class, form.getAudience()) == null) {
            return Text.get("feedback.reminderCommands.chooseAudience");
        }
        return wordingProblem(form, body);
    }

    private static String datedProblem(final ReminderViews.Form form, final TripReminder.Anchor anchor) {
        if (anchor == TripReminder.Anchor.FIXED_DATE && form.getFixedDate() == null) {
            return Text.get("feedback.reminderCommands.chooseSendDate");
        }
        if (anchor != TripReminder.Anchor.FIXED_DATE && !List.of("BEFORE", "ON", "AFTER").contains(form.getTiming())) {
            return Text.get("feedback.reminderCommands.chooseTiming");
        }
        if (form.getDays() < 0 || form.getDays() > MAX_DAYS) {
            return Text.get("feedback.reminderCommands.daysOutOfRange", MAX_DAYS);
        }
        return (form.getSendTime() != null && !form.getSendTime().isBlank() && timeOf(form.getSendTime()) == null)
                ? Text.get("feedback.reminderCommands.chooseTime") : null;
    }

    /** A flight message goes out at least one hour or day before the flight; an action's wait may be none. */
    private static String eachProblem(final ReminderViews.Form form, final TripReminder.Anchor anchor) {
        final boolean hours = "HOURS".equals(form.getUnit());
        final int least = (anchor == TripReminder.Anchor.FIRST_FLIGHT) ? 1 : 0;
        final int most = hours ? MAX_HOURS : MAX_EACH_DAYS;
        if (form.getDays() < least || form.getDays() > most) {
            return hours ? Text.get("feedback.reminderCommands.hoursOutOfRange", least, most)
                    : Text.get("feedback.reminderCommands.eachDaysOutOfRange", least, most);
        }
        return (anchor == TripReminder.Anchor.ACTION && parse(TripReminder.Action.class, form.getAction()) == null)
                ? Text.get("feedback.reminderCommands.chooseAction") : null;
    }

    private static String wordingProblem(final ReminderViews.Form form, final Mailable mailable) {
        if (form.getSubject() == null || form.getSubject().isBlank()) {
            return Text.get("feedback.reminderCommands.subjectMissing");
        }
        if (form.getSubject().trim().length() > MAX_SUBJECT) {
            return Text.get("feedback.reminderCommands.subjectTooLong", MAX_SUBJECT);
        }
        if (mailable.problem() != null) {
            return mailable.problem();
        }
        final String body = mailable.cleaned().body();
        if (form.getPushText() != null && form.getPushText().trim().length() > MAX_PUSH) {
            return Text.get("feedback.reminderCommands.pushTooLong", MAX_PUSH);
        }
        final List<String> unknown = new ArrayList<>(ReminderText.unknownTokens(form.getSubject()));
        unknown.addAll(ReminderText.unknownTokens(body));
        unknown.addAll(ReminderText.unknownTokens(form.getPushText()));
        return unknown.isEmpty() ? null : Text.get("feedback.reminderCommands.unknownField", unknown.get(0));
    }

    /** Deletes one message. Its sent history stays. */
    public boolean delete(final String tripId, final String reminderId) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final TripReminderPlan plan = planOf(trip);
        final TripReminder reminder = plan.reminder(reminderId);
        if (reminder == null || !plan.remove(reminderId)) {
            return refuse(Text.get("feedback.reminderCommands.noLongerExists"));
        }
        if (!persist(trip, plan, PageFeedback::refuse, "deleted '" + reminder.getName() + "'")) {
            return false;
        }
        info(Text.get("feedback.reminderCommands.deleted"));
        return true;
    }

    /**
     * Adds the suggested messages as DRAFTS: the organization's own list when it has one (its Messages page), else
     * the built-in one. A suggestion with no words of its own takes its kind's starter template, in the trip's
     * language. One that is already on the trip (same kind and schedule; a custom one, also the same name) is not
     * added twice.
     */
    public boolean addSuggested(final String tripId) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final TripReminderPlan plan = planOf(trip);
        int added = 0;
        for (final TripReminder suggestion : OrgMessageCommands.suggestionsFor(trip.getOrgId())) {
            if (!hasSuggestion(plan, suggestion) && plan.getReminders().size() < MAX_REMINDERS) {
                plan.put(worded(suggestion, trip).toBuilder().id(UUID.randomUUID().toString())
                        .status(TripReminder.Status.DRAFT).approvedBy(null).approvedAt(null).approvedHash(null)
                        .build());
                added++;
            }
        }
        if (added == 0) {
            info(Text.forKind(trip.getKind(), "feedback.reminderCommands.suggestedAlreadyThere"));
            return true;
        }
        if (!persist(trip, plan, PageFeedback::refuse, "added " + added + " suggested message(s) as drafts")) {
            return false;
        }
        info(Text.get("feedback.reminderCommands.suggestedAdded", added));
        return true;
    }

    private static boolean hasSuggestion(final TripReminderPlan plan, final TripReminder suggestion) {
        return plan.getReminders().stream().anyMatch(r -> sameSuggestion(r, suggestion));
    }

    /**
     * Kind and schedule name a built-in suggestion (no two share them); an organization's CUSTOM ones may share a
     * day, so for those the name says which one it is.
     */
    private static boolean sameSuggestion(final TripReminder on, final TripReminder suggestion) {
        return on.getKind() == suggestion.getKind() && on.getAnchor() == suggestion.getAnchor()
                && on.getOffsetDays() == suggestion.getOffsetDays()
                && (suggestion.getKind() != TripReminder.Kind.CUSTOM
                        || Objects.equals(on.getName(), suggestion.getName()));
    }

    /** A suggestion with its words: its own, or its kind's starter text in the trip's language. */
    private static TripReminder worded(final TripReminder suggestion, final Trip trip) {
        if (!OrgMessageCommands.usesStandardWording(suggestion)) {
            return suggestion.withBody(cleanBody(suggestion.getBody()));
        }
        final ReminderDefaults.Text text = startingText(OrgMessageCommands.starterTemplateOf(suggestion.getKind()),
                trip.getOrgId(), trip.getLanguage());
        return suggestion.withSubject(text.subject()).withBody(cleanBody(text.body()));
    }

    /** {@link #startingText(String, String, Language)} for an English trip. */
    static ReminderDefaults.Text startingText(final String templateId, final String orgId) {
        return startingText(templateId, orgId, Language.English);
    }

    /**
     * The org's own copy of a starter text when it has one, else the installed one, else the built-in text, each in
     * the TRIP's language when a version in it is written: a trip's messages are authored in the language the trip
     * is hosted in ({@code docs/i18n.md}), so that is the language its starting drafts are in.
     */
    static ReminderDefaults.Text startingText(final String templateId, final String orgId, final Language language) {
        final ReminderDefaults.Text builtIn = ReminderDefaults.text(templateId, language);
        final ContentTemplate stored = new TemplateCommands().resolveForOrg(templateId, orgId, localeOf(language));
        if (stored == null || stored.getKind() != TemplateKind.MAIL
                || !ReminderText.unknownTokens(stored.getSubjectLine() + stored.getBody()).isEmpty()
                || RichTextHtml.hasUnreadableTag(stored.getBody())) {
            // A missing template, one reworded with a placeholder this page cannot fill, or one holding a tag too
            // long to read (a pasted image the save would refuse) falls back to the text that is known to render
            // rather than putting a broken draft in front of the facilitator.
            return builtIn;
        }
        return new ReminderDefaults.Text(templateId, stored.getSubjectLine(), builtIn.description(), stored.getBody());
    }

    // ================================================================== approve, withdraw, send

    /**
     * Approves one message as the facilitator was SHOWN it. {@code shownHash} is the {@link ReminderViews.Review}
     * the review dialog rendered ({@code TripReminder.approvalHash}); when the stored message no longer hashes to
     * it (someone edited it, or the trip's date moved, while the dialog was open) the approval is refused. So an
     * approval can only ever cover wording, an audience and a date somebody actually looked at.
     */
    public boolean approve(final String tripId, final String reminderId, final String shownHash) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final TripReminderPlan plan = planOf(trip);
        final TripReminder reminder = plan.reminder(reminderId);
        if (reminder == null) {
            return refuse(Text.get("feedback.reminderCommands.noLongerExists"));
        }
        final LocalDate date = reminder.sendDate(trip);
        if (reminder.isDated() && date == null) {
            return refuse(Text.get("feedback.reminderCommands.noSendDateYet"));
        }
        if (!Digests.matches(reminder.approvalHashOn(trip), shownHash)) {
            return refuse(Text.get("feedback.reminderCommands.changedSinceShown"));
        }
        if (!reminder.isReachable(trip)) {
            return refuse(tooLate(trip.getKind()));
        }
        if (senderFrom(trip, plan) == null) {
            return refuse(Text.forKind(trip.getKind(), "feedback.reminderCommands.setFromFirst"));
        }
        plan.put(reminder.approved(trip, caller().personId(), clock.get()));
        if (!persist(trip, plan, PageFeedback::refuse, "APPROVED '" + reminder.getName() + "' to send "
                + (reminder.isDated() ? "on " + date : "by its rule: " + reminder.getScheduleText()))) {
            return false;
        }
        info(reminder.isDated() ? approvedNote(trip, reminder)
                : (isSendingOn() || reminder.isRightAway())
                        ? Text.get("feedback.reminderCommands.approvedEach", reminder.getName(),
                                reminder.getScheduleText())
                        : Text.get("feedback.reminderCommands.approvedEachOnceOn", reminder.getName(),
                                reminder.getScheduleText()));
        return true;
    }

    /**
     * What really happens next to a dated message approved now, in words for the confirmation. It never promises
     * a send that will not come: not while scheduled sending is off, and not for a date past catching up. A
     * moment that has already come today (or yesterday) is still sent by the next sweep, minutes from now.
     */
    private Going goingOf(final Trip trip, final TripReminder reminder) {
        final Instant now = clock.get();
        final boolean on = isSendingOn();
        if (ReminderClock.momentOf(configSource.get(), trip, reminder).isAfter(now)) {
            return on ? Going.LATER : Going.LATER_ONCE_ON;
        }
        final LocalDate date = reminder.sendDate(trip);
        // With sending off nothing catches up, so a day that is over is simply past.
        if (ReminderClock.isPastCatchUp(configSource.get(), reminder, date, now)
                || (!on && date.isBefore(ReminderClock.dayFor(configSource.get(), reminder, now)))) {
            return Going.PAST;
        }
        return on ? Going.NOW : Going.NOW_SENDING_OFF;
    }

    /** What {@link #goingOf} can answer; each is one whole confirmation sentence in the bundle. */
    private enum Going { LATER, LATER_ONCE_ON, PAST, NOW_SENDING_OFF, NOW }

    /** The confirmation of an approval: one complete sentence per case, so a translator can reorder it. */
    String approvedNote(final Trip trip, final TripReminder reminder) {
        final String name = reminder.getName();
        final String day = day(reminder.sendDate(trip));
        return switch (goingOf(trip, reminder)) {
            case LATER -> Text.get("feedback.reminderCommands.approvedLater", name, day);
            case LATER_ONCE_ON -> Text.get("feedback.reminderCommands.approvedLaterOnceOn", name, day);
            case PAST -> Text.get("feedback.reminderCommands.approvedPast", name, day);
            case NOW_SENDING_OFF -> Text.get("feedback.reminderCommands.approvedTodaySendingOff", name);
            case NOW -> Text.get("feedback.reminderCommands.approvedTodayThisRun", name);
        };
    }

    /** A send date for the person reading the page. */
    private static String day(final LocalDate date) {
        return Formats.format(date, DAY, RequestContext.currentLocale());
    }

    private static String tooLate(final TripKind kind) {
        return Text.forKind(kind, "feedback.reminderCommands.tooLate", TripReminder.MAX_DAYS_AFTER_END);
    }

    /** Withdraws an approval: the message stays, as a draft, and will not be sent. */
    public boolean withdraw(final String tripId, final String reminderId) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final TripReminderPlan plan = planOf(trip);
        final TripReminder reminder = plan.reminder(reminderId);
        if (reminder == null) {
            return refuse(Text.get("feedback.reminderCommands.noLongerExists"));
        }
        plan.put(reminder.asDraft());
        if (!persist(trip, plan, PageFeedback::refuse, "withdrew the approval of '" + reminder.getName() + "'")) {
            return false;
        }
        info(Text.get("feedback.reminderCommands.approvalWithdrawn", reminder.getName()));
        return true;
    }

    /**
     * Sends an approved message now, to whoever it is about today. Only for a message whose date has come: a
     * later one waits for its date. Each traveler still receives it at most once ({@link ReminderSender}).
     */
    public boolean sendNow(final String tripId, final String reminderId) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final TripReminderPlan plan = planOf(trip);
        final TripReminder reminder = plan.reminder(reminderId);
        if (reminder != null && !reminder.isDated() && reminder.isApprovedFor(trip)) {
            return sendToMissed(trip, plan, reminder);
        }
        final LocalDate date = (reminder == null) ? null : reminder.sendDate(trip);
        if (date == null || !reminder.isApprovedFor(trip)) {
            return refuse(Text.get("feedback.reminderCommands.onlyApprovedSent"));
        }
        final LocalDate itsToday = dayOf(reminder);
        if (date.isAfter(itsToday)) {
            return refuse(Text.get("feedback.reminderCommands.scheduledForLater", day(date)));
        }
        final ReminderSender.Summary summary =
                senderSource.get().sendAll(trip, plan, reminder, date, itsToday, true, caller().auditActor());
        if (summary.isRefused()) {
            return refuse(summary.text());
        }
        auditSource.get().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle()
                + "': sent '" + reminder.getName() + "' by hand. " + summary.text(), caller().auditActor());
        info(summary.text());
        return true;
    }

    /**
     * "Send to anyone missed" on a flight or triggered message: everyone the page lists with a Send now of their
     * own (their moment passed unsent, or their failed send was released), one by one, each still at most once.
     */
    private boolean sendToMissed(final Trip trip, final TripReminderPlan plan, final TripReminder reminder) {
        int sent = 0;
        final LocalDate itsToday = dayOf(reminder);
        for (final ReminderViews.PersonLine line : board(trip.getId()).people(reminder.getId()).getLines()) {
            final ReminderSender.Summary summary = "send".equals(line.getAction())
                    ? sendTo(trip, plan, reminder, Person.Id.from(line.getPersonId()), false, itsToday) : null;
            sent += (summary == null) ? 0 : summary.sent();
        }
        if (sent == 0) {
            info(Text.get("feedback.reminderCommands.nobodyMissed"));
            return true;
        }
        auditSource.get().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle() + "': sent '"
                + reminder.getName() + "' by hand to " + sent + " traveler(s) who were missed.",
                caller().auditActor());
        info(Text.get("feedback.reminderCommands.noteSent", sent));
        return true;
    }

    /**
     * One click on one person under a message: {@code allow} releases their failed or stuck send, {@code send}
     * sends them the message now, {@code again} sends a second copy to someone who already has it. The identity
     * (message, person, ledger row) was baked into the page when it was rendered.
     */
    public boolean personAction(final String tripId, final String kind, final String reminderId,
            final String personId, final String key) {
        return switch (String.valueOf(kind)) {
            case "allow" -> clearSend(tripId, key);
            case "send" -> sendToPerson(tripId, reminderId, personId, false);
            case "again" -> sendToPerson(tripId, reminderId, personId, true);
            default -> refuse(Text.get("feedback.shared.nothingToSave"));
        };
    }

    /**
     * Sends one approved message to ONE person by hand. Never before a dated message's day, never to someone its
     * audience no longer holds, and still through the ledger: a first copy only where none went, a second copy
     * ({@code again}) only over the row the page showed as sent, so two clicks send one mail.
     */
    boolean sendToPerson(final String tripId, final String reminderId, final String personId,
            final boolean again) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final TripReminderPlan plan = planOf(trip);
        final TripReminder reminder = plan.reminder(reminderId);
        if (reminder == null || !reminder.isApprovedFor(trip) || personId == null || personId.isBlank()) {
            return refuse(Text.get("feedback.reminderCommands.onlyApprovedSent"));
        }
        if (reminder.isDated() && reminder.sendDate(trip).isAfter(dayOf(reminder))) {
            return refuse(Text.get("feedback.reminderCommands.scheduledForLater", day(reminder.sendDate(trip))));
        }
        final ReminderSender.Summary summary = sendTo(trip, plan, reminder, Person.Id.from(personId), again,
                dayOf(reminder));
        if (summary == null) {
            return refuse(Text.get("feedback.reminderCommands.notInAudience"));
        }
        if (summary.isRefused()) {
            return refuse(summary.text());
        }
        if (summary.sent() + summary.failed() + summary.noAddress() == 0) {
            // The ledger refused the claim: their row is not what the page showed (someone else just sent it).
            return refuse(Text.get("feedback.reminderCommands.sendNoLongerListed"));
        }
        final String name = nameOf(Person.Id.from(personId));
        auditSource.get().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle() + "': sent '"
                + reminder.getName() + "' by hand to " + name + (again ? " AGAIN (a second copy). " : ". ")
                + summary.text(), caller().auditActor());
        if (summary.sent() == 0) {
            return refuse(Text.get("feedback.reminderCommands.notSentTo", name));
        }
        info(again ? Text.get("feedback.reminderCommands.sentAgainTo", reminder.getName(), name)
                : Text.get("feedback.reminderCommands.sentTo", reminder.getName(), name));
        return true;
    }

    /**
     * The send itself; null when the person is not (or no longer) someone this message goes to. {@code itsToday} is
     * the day where the message is read, so the merge says what "Send now" and the sweep say for the same message.
     */
    private ReminderSender.Summary sendTo(final Trip trip, final TripReminderPlan plan, final TripReminder reminder,
            final Person.Id personId, final boolean again, final LocalDate itsToday) {
        final ReminderSender sender = senderSource.get();
        // A triggered message goes only to someone the action still holds for, on THIS trip: the id came from the
        // page, and nobody who left, or who was never on the trip, is written to (the waiting send's own rule).
        final Person person = (!reminder.isTriggered() || !TripTriggers.holds(reminder.getAction(), trip.getId(),
                personId)) ? null : DAO.getInstance().getPerson(personId, Cached.NO).orElse(null);
        final ReminderRecipients.Target target = reminder.isTriggered()
                ? ((person == null) ? null : sender.targetOf(trip, person, itsToday))
                : sender.targetIn(trip, reminder, personId, itsToday);
        if (target == null) {
            return null;
        }
        return sender.sendToOne(trip, plan, reminder, target, reminder.sendDate(trip), reminder.ledgerSlot(), true,
                again ? outcome -> outcome == ReminderSend.Outcome.SENT : ReminderSend.Outcome::isOpen,
                caller().auditActor());
    }

    // ================================================================== the open rows (ids in the view)

    /** Whether the message's people are shown: {@code open} is the view's comma-joined list of open row ids. */
    public boolean isOpen(final String open, final String id) {
        return openIds(open).contains(id);
    }

    /** {@code open} with {@code id} opened if it was closed and closed if it was open. */
    public String toggled(final String open, final String id) {
        final List<String> ids = new ArrayList<>(openIds(open));
        if (id != null && ROW_ID.matcher(id).matches() && !ids.remove(id)) {
            ids.add(id);
        }
        return String.join(",", ids);
    }

    private static List<String> openIds(final String open) {
        return (open == null || open.isBlank()) ? List.of() : List.of(open.split(","));
    }

    // ================================================================== the dialog's calendar

    /**
     * The Day box changed (a day typed or picked, or the calendar's marker dropped on one): the day is tied to
     * the closest trip date, so the message keeps moving with the trip. One rule for every way of choosing a day.
     */
    public void dayChosen(final String tripId, final ReminderViews.Form form) {
        place(tripId, form, null);
    }

    /**
     * The calendar's marker was dropped on a day ({@code isoDay}, as a script sends it: input, so anything that
     * is not a day changes nothing).
     */
    public void dayPicked(final String tripId, final ReminderViews.Form form, final String isoDay) {
        try {
            if (form != null && isoDay != null) {
                form.setDay(LocalDate.parse(isoDay.trim()));
                place(tripId, form, null);
            }
        } catch (final DateTimeException ex) {
            log.debug("Not a day from the message calendar: {}", isoDay);
        }
    }

    /**
     * "Keep it tied to" changed what the day is counted from (the form's anchor, just posted): the day itself
     * stays where it is.
     */
    public void tieChosen(final String tripId, final ReminderViews.Form form) {
        if (form != null) {
            place(tripId, form, parse(TripReminder.Anchor.class, form.getAnchor()));
        }
    }

    /** What the day can be tied to: the trip's dates that exist, the exact day, and whatever it is tied to now. */
    public List<ReminderViews.Choice> tieChoices(final String tripId, final ReminderViews.Form form) {
        return anchorChoices().stream().filter(choice -> hasDate(tripId, choice.getId())
                || (form != null && choice.getId().equals(form.getAnchor()))).toList();
    }

    /** One day earlier, counted from the same date as before. */
    public void dayEarlier(final String tripId, final ReminderViews.Form form) {
        nudged(tripId, form, -1);
    }

    /** One day later, counted from the same date as before. */
    public void dayLater(final String tripId, final ReminderViews.Form form) {
        nudged(tripId, form, 1);
    }

    void nudged(final String tripId, final ReminderViews.Form form, final int days) {
        if (form != null && form.getDay() != null) {
            form.setDay(form.getDay().plusDays(days));
            place(tripId, form, parse(TripReminder.Anchor.class, form.getAnchor()));
        }
    }

    /**
     * The message moves to one of the two lanes with no day: around each traveler's flight (25 hours before, to
     * start with), or when someone does something (right away, to start with).
     */
    public void laneChosen(final ReminderViews.Form form, final String anchor) {
        final TripReminder.Anchor lane = parse(TripReminder.Anchor.class, anchor);
        if (form == null || lane == null || lane.isDated()) {
            return;
        }
        final boolean flight = lane == TripReminder.Anchor.FIRST_FLIGHT;
        form.setAnchor(lane.name());
        form.setDays(flight ? DEFAULT_FLIGHT_HOURS : 0);
        form.setUnit(flight ? "HOURS" : "DAYS");
        form.setDay(null);
        form.setProblem(null);
    }

    /**
     * Writes {@code form.day} into the fields that are stored: days before or after {@code tie} (the closest trip
     * date when none is named), or the day itself as a fixed date when the trip has no such date. A day in the
     * past, or later than a message can be reached, is moved to the nearest day that can be, and the form says so.
     */
    private void place(final String tripId, final ReminderViews.Form form, final TripReminder.Anchor tie) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        if (trip == null || form == null || form.getDay() == null) {
            return;
        }
        final LocalDate day = allowedDay(trip, form);
        final TripReminder.Anchor anchor = (tie != null && tie.isDated()) ? tie : closestAnchor(trip, day);
        final LocalDate from = TripReminder.dateOf(anchor, trip);
        final long days = (from == null) ? 0 : ChronoUnit.DAYS.between(from, day);
        final boolean fixed = from == null || Math.abs(days) > MAX_DAYS;
        form.setDay(day);
        form.setAnchor(fixed ? TripReminder.Anchor.FIXED_DATE.name() : anchor.name());
        form.setFixedDate(fixed ? day : null);
        form.setTiming((fixed || days == 0) ? "ON" : (days < 0) ? "BEFORE" : "AFTER");
        form.setDays(fixed ? 0 : (int) Math.abs(days));
        form.setUnit("DAYS");
    }

    private LocalDate allowedDay(final Trip trip, final ReminderViews.Form form) {
        final LocalDate today = today();
        final LocalDate last = (trip.getEndDate() == null) ? null
                : trip.getEndDate().toLocalDate().plusDays(TripReminder.MAX_DAYS_AFTER_END);
        final LocalDate day = form.getDay();
        form.setProblem(day.isBefore(today) ? Text.get("feedback.reminderCommands.dayPassed")
                : (last != null && day.isAfter(last)) ? tooLate(trip.getKind()) : null);
        return day.isBefore(today) ? today : (last != null && day.isAfter(last)) ? last : day;
    }

    /** The trip date nearest {@code day}; a fixed date when the trip has none of them. */
    private static TripReminder.Anchor closestAnchor(final Trip trip, final LocalDate day) {
        TripReminder.Anchor best = TripReminder.Anchor.FIXED_DATE;
        long nearest = Long.MAX_VALUE;
        for (final TripReminder.Anchor anchor : List.of(TripReminder.Anchor.BALANCE_DUE_DATE,
                TripReminder.Anchor.TRIP_START, TripReminder.Anchor.TRIP_END)) {
            final LocalDate date = TripReminder.dateOf(anchor, trip);
            final long far = (date == null) ? Long.MAX_VALUE : Math.abs(ChronoUnit.DAYS.between(date, day));
            if (far < nearest) {
                nearest = far;
                best = anchor;
            }
        }
        return best;
    }

    /** Whether the trip has the date an anchor names: the dialog offers a tie only to a date that exists. */
    public boolean hasDate(final String tripId, final String anchor) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final TripReminder.Anchor parsed = parse(TripReminder.Anchor.class, anchor);
        return parsed == TripReminder.Anchor.FIXED_DATE || TripReminder.dateOf(parsed, trip) != null;
    }

    /** What the dialog's calendar line draws: the trip's own dates and its other dated messages. */
    public ReminderViews.Line lineFor(final String tripId, final ReminderViews.Form form) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        if (trip == null) {
            return new ReminderViews.Line("", "", "", "", "[]");
        }
        final List<Map<String, String>> others = new ArrayList<>();
        for (final TripReminder other : planOf(trip).getReminders()) {
            final LocalDate date = other.sendDate(trip);
            if (date != null && (form == null || !other.getId().equals(form.getId()))) {
                others.add(Map.of("name", other.getName(), "day", date.toString()));
            }
        }
        return new ReminderViews.Line(today().toString(),
                iso(TripReminder.dateOf(TripReminder.Anchor.TRIP_START, trip)),
                iso(TripReminder.dateOf(TripReminder.Anchor.TRIP_END, trip)),
                iso(TripReminder.dateOf(TripReminder.Anchor.BALANCE_DUE_DATE, trip)), json(others));
    }

    private static String iso(final LocalDate date) {
        return (date == null) ? "" : date.toString();
    }

    private static String json(final List<Map<String, String>> value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (final IOException ex) {
            return "[]";
        }
    }

    // ================================================================== review, preview, test

    /** Who this message would go to if it were sent today, by name: the REAL audience, as the send uses it. */
    List<ReminderRecipients.Target> recipientsOf(final String tripId, final String reminderId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final TripReminder reminder = (trip == null) ? null : planOf(trip).reminder(reminderId);
        return (reminder == null) ? List.of() : recipients.targets(trip, reminder, today());
    }

    /**
     * Everything the review dialog shows for one message, in ONE pass over the audience; null when the message no
     * longer exists. What is shown is cut to what this caller may see ({@link ReminderGate#sight}): the wording
     * and the names are real, an amount, a passport fact or an address they may not read is a placeholder.
     */
    public ReminderViews.Review review(final String tripId, final String reminderId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final TripReminderPlan plan = (trip == null) ? null : planOf(trip);
        final TripReminder reminder = (plan == null) ? null : plan.reminder(reminderId);
        if (reminder == null) {
            return null;
        }
        final LocalDate today = today();
        final ReminderRecipients.Sight sight = gate.sight(tripId);
        // A triggered message has no audience today: it goes to whoever does the thing, when they do it.
        final List<ReminderRecipients.Target> shown = reminder.isTriggered() ? List.of()
                : recipients.targets(trip, reminder, today).stream().map(target -> target.seenBy(sight)).toList();
        final Map<String, String> values = previewValues(shown);
        final List<ReminderViews.Recipient> rows = new ArrayList<>();
        for (final ReminderRecipients.Target target : shown) {
            rows.add(new ReminderViews.Recipient(target.getName(), target.getReason(), target.addressesSeenBy(sight)));
        }
        final String replyTo = ReminderSender.effectiveReplyTo(trip, plan);
        final String from = senderFrom(trip, plan);
        return ReminderViews.Review.builder()
                .row(rowOf(trip, reminder, DAO.getInstance().getReminderSends(tripId), clock.get()))
                .subject(ReminderText.renderPlain(reminder.getSubject(), values))
                .body(ReminderText.renderBody(reminder.getBody(), values))
                .push(ReminderText.renderPlain(reminder.getPushText(), values))
                .note(reminder.isTriggered() ? Text.get("feedback.reminderCommands.previewEachPerson")
                        : previewNote(shown, sight, trip.getKind()))
                .from((from == null) ? "" : from)
                .replyTo((replyTo == null || replyTo.isBlank()) ? Text.get("feedback.reminderCommands.replyToIsFrom")
                        : replyTo)
                .recipients(rows).hash(reminder.approvalHashOn(trip)).build();
    }

    private static String previewNote(final List<ReminderRecipients.Target> shown,
            final ReminderRecipients.Sight sight, final TripKind kind) {
        if (shown.isEmpty()) {
            return Text.get("feedback.reminderCommands.previewNobody");
        }
        final boolean all = sight.money() && sight.travelDocuments();
        final String name = shown.get(0).getName();
        final String count = String.valueOf(shown.size());
        return all ? Text.get("feedback.reminderCommands.previewShownAs", name, count)
                : Text.forKind(kind, "feedback.reminderCommands.previewShownAsPartial", name, count);
    }

    /** The values of the first shown target that has a mailbox; sample values when nobody is in the audience. */
    private static Map<String, String> previewValues(final List<ReminderRecipients.Target> shown) {
        for (final ReminderRecipients.Target target : shown) {
            if (!target.mailTo().isEmpty()) {
                return ReminderRecipients.valuesFor(target, target.mailTo().get(0));
            }
        }
        return shown.isEmpty() ? ReminderText.sampleValues()
                : ReminderRecipients.valuesFor(shown.get(0), shown.get(0).traveler());
    }

    /** The signed-in user's own address: what the test-send field starts with (editable; prompt, never assume). */
    public String myEmail() {
        final Person me = caller().person(Cached.YES);
        return (me == null || me.getEmail() == null) ? "" : me.getEmail();
    }

    /**
     * Mails the message, exactly as the review shows it to THIS caller, to ONE address they typed. A draft can be
     * tested: the test goes to the facilitator, never to travelers, and writes nothing to the sent history. It
     * carries only what the caller may see (a placeholder for the rest), and each person is held to
     * {@link #MAX_TESTS_PER_HOUR}, so the button is not a way to mail strangers from the organization's address.
     */
    public boolean sendTest(final String tripId, final String reminderId, final String to) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final TripReminderPlan plan = planOf(trip);
        final ReminderViews.Review review = review(tripId, reminderId);
        if (review == null) {
            return refuse(Text.get("feedback.reminderCommands.noLongerExists"));
        }
        final String address = EmailAddresses.normalize(to);
        if (address == null) {
            return refuse(Text.get("feedback.orgCommands.enterTestAddress"));
        }
        if (review.getFrom().isEmpty()) {
            return refuse(Text.forKind(trip.getKind(), "feedback.reminderCommands.setFromFirst"));
        }
        if (!underTestLimit()) {
            return refuse(Text.get("feedback.reminderCommands.testLimit", MAX_TESTS_PER_HOUR));
        }
        final boolean sent = senderSource.get().sendTest(review.getFrom(), address,
                // The test's reader is the facilitator who asked for it, so the marker is in their language.
                ReminderSender.effectiveReplyTo(trip, plan), Text.get("mail.reminder.testSubject", review.getSubject()),
                review.getBody(),
                caller().auditActor());
        if (!sent) {
            return refuse(Text.get("feedback.reminderCommands.testNotSent"));
        }
        info(Text.get("feedback.reminderCommands.testSent", address));
        return true;
    }

    /**
     * Counts this send against the caller's hour. When the cache cannot count (it is down, or switched off) the
     * count is kept in this JVM instead, the way the chat rate limiter falls back: the cap must not disappear
     * exactly when the cache does.
     */
    private boolean underTestLimit() {
        final long hour = clock.get().getEpochSecond() / 3600;
        final String personId = caller().personId().getValue();
        final String key = CacheKeys.reminderTestSendsKey(personId, hour);
        final long count = cacheSource.get().increment(key, 1, Duration.ofHours(1))
                .orElseGet(() -> countHere(personId, hour));
        return count <= MAX_TESTS_PER_HOUR;
    }

    /** Counts in this JVM; a new hour replaces the old hour's counts whole. */
    private static long countHere(final String personId, final long hour) {
        final HourCounts current = LOCAL_TEST_COUNTS.updateAndGet(held -> sameHourOrNew(held, hour));
        return current.counts().computeIfAbsent(personId, k -> new AtomicLong()).incrementAndGet();
    }

    private static HourCounts sameHourOrNew(final HourCounts held, final long hour) {
        return (held.hour() == hour) ? held : new HourCounts(hour);
    }

    // ================================================================== sender (From and Reply-To)

    /** The From this trip's messages go out from right now (the trip's own, else the inherited one). */
    public String fromSeed(final String tripId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final String from = (trip == null) ? null : senderFrom(trip, planOf(trip));
        return (from == null) ? "" : from;
    }

    /** The Reply-To the trip's messages carry; "" when replies simply go to the From. */
    public String replyToSeed(final String tripId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final String replyTo = (trip == null) ? null : ReminderSender.effectiveReplyTo(trip, planOf(trip));
        return (replyTo == null) ? "" : replyTo;
    }

    /**
     * The trip's OWN Reply-To, for the Sender dialog's field: blank while the trip inherits its facilitators'
     * addresses. Seeding the field with the inherited list made an untouched dialog save a list as if it were
     * one typed address.
     */
    public String ownReplyTo(final String tripId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        final String own = (trip == null) ? null : planOf(trip).getReplyTo();
        return (own == null) ? "" : own;
    }

    private static String senderFrom(final Trip trip, final TripReminderPlan plan) {
        final String from = ReminderSender.effectiveFrom(trip, plan);
        return (from == null || from.isBlank()) ? null : from;
    }

    /**
     * Stores the trip's From (the composer's three fields, checked against the organization's allowed sending
     * domains) and Reply-To. Changing who a message comes from does not change what was approved.
     */
    public boolean saveSender(final String tripId, final String name, final String local, final String domain,
            final String replyTo) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        final OrgCommands orgs = new OrgCommands(callerSource);
        final String from = new OrgSendingAddress().checkedForTrip(trip,
                new MailAddressCommands().composeFromAddress(name, local, domain, orgs.mailDomainsForTrip(trip)));
        if (from == null) {
            return false;
        }
        final String reply = (replyTo == null) ? "" : replyTo.trim();
        if (!reply.isEmpty() && EmailAddresses.normalize(reply) == null) {
            return refuse(Text.get("feedback.reminderCommands.replyToNotAnAddress"));
        }
        final TripReminderPlan plan = planOf(trip);
        plan.setMailFrom(from);
        plan.setReplyTo(reply.isEmpty() ? null : reply);
        // Both halves are named: the Reply-To is outside the approval and is where travelers' answers go.
        if (!persist(trip, plan, PageFeedback::refuse, "set the sender: From '" + from + "', Reply-To '"
                + (reply.isEmpty() ? "(the trip's facilitators)" : reply) + "'")) {
            return false;
        }
        info(Text.get("feedback.reminderCommands.senderSaved"));
        return true;
    }

    // ================================================================== sent history

    /** What actually went out, newest first. */
    public List<ReminderViews.HistoryRow> history(final String tripId) {
        if (!canManage(tripId)) {
            return List.of();
        }
        return historyRows(tripId, DAO.getInstance().getReminderSends(tripId));
    }

    /**
     * The sends that sit under no message row any more ({@link ReminderBoard#earlierSends}): of a message since
     * deleted, or on a date a message has since been moved off. Empty for most trips.
     */
    public List<ReminderViews.HistoryRow> earlierSends(final String tripId, final ReminderBoard board) {
        return (board == null || !canManage(tripId)) ? List.of() : historyRows(tripId, board.earlierSends());
    }

    private List<ReminderViews.HistoryRow> historyRows(final String tripId, final List<ReminderSend> sends) {
        final ZoneId zone = ReminderClock.zone(configSource.get());
        final boolean addresses = gate.sight(tripId).contact();
        final List<ReminderViews.HistoryRow> rows = new ArrayList<>();
        for (final ReminderSend send : sends) {
            final ReminderSend.Outcome outcome = send.getOutcome();
            final String to = (send.getToEmail() == null) ? "" : send.getToEmail();
            rows.add(new ReminderViews.HistoryRow(send.getSortKey(),
                    Formats.format(send.getAt() == null ? null : send.getAt().atZone(zone), MOMENT, MOMENT_ENGLISH,
                            RequestContext.currentLocale()),
                    send.getReminderName(), send.getPersonName(),
                    (addresses || to.isBlank()) ? to : ReminderRecipients.ADDRESS_HIDDEN, outcome.getLabel(),
                    outcome.name().toLowerCase(Locale.ROOT).replace("_", ""),
                    send.isManual() ? Text.get("feedback.reminderCommands.historyByHand")
                            : Text.get("feedback.reminderCommands.historyScheduled"), send.isPushed(),
                    outcome == ReminderSend.Outcome.FAILED || outcome == ReminderSend.Outcome.CLAIMED));
        }
        return rows;
    }

    /**
     * Releases one FAILED (or stuck) send, so that traveler can be sent the message again ("Allow resend"). The
     * row stays, marked as released, so the traveler stays listed under the message as "Not sent" and the date
     * still counts as run; the next send by hand takes the row over. A sent row is never released here: a second
     * copy to someone who has the message is its own, asked-for action ({@link #sendToPerson}).
     */
    public boolean clearSend(final String tripId, final String key) {
        final Trip trip = manageable(tripId);
        if (trip == null) {
            return false;
        }
        for (final ReminderSend send : DAO.getInstance().getReminderSends(tripId)) {
            if (send.getSortKey().equals(key)) {
                if (send.getOutcome() != ReminderSend.Outcome.FAILED
                        && send.getOutcome() != ReminderSend.Outcome.CLAIMED) {
                    return refuse(Text.get("feedback.reminderCommands.onlyFailedCleared"));
                }
                if (!released(send)) {
                    return refuse(Text.get("feedback.reminderCommands.sendNoLongerListed"));
                }
                auditSource.get().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle()
                        + "': cleared the failed send of '" + send.getReminderName() + "' to "
                        + send.getPersonName(), caller().auditActor());
                info(Text.get("feedback.reminderCommands.sendCleared", send.getPersonName()));
                return true;
            }
        }
        return refuse(Text.get("feedback.reminderCommands.sendNoLongerListed"));
    }

    /** Marks the row released, only if it is still the failed or stuck row the page showed. */
    private static boolean released(final ReminderSend send) {
        try {
            return DAO.getInstance().takeOverReminderSend(send.withOutcome(ReminderSend.Outcome.CLEARED),
                    outcome -> outcome == send.getOutcome());
        } catch (final IOException ex) {
            log.error("Unable to release reminder send {} of trip {}", send.getSortKey(), send.getTripId(), ex);
            return false;
        }
    }

    // ================================================================== the mail the trip sends by itself

    /**
     * The transactional email this trip already sends without a schedule, read-only: what triggers each one,
     * and the wording in force for the trip's organization (placeholders shown as written). They stay
     * automatic; each is a reply to something the traveler just did.
     */
    public List<ReminderViews.AutoMail> automaticMails(final String tripId) {
        final Trip trip = canManage(tripId) ? gate.knownTrip(tripId) : null;
        if (trip == null) {
            return List.of();
        }
        final TripPaymentConfig payments = new OrgCommands(callerSource).effectivePaymentConfig(trip);
        final List<ReminderViews.AutoMail> out = new ArrayList<>();
        // The catalog says which emails a trip has and in what order; only the confirmation is the trip's choice.
        for (final MailCatalog entry : MailCatalog.forTrip(trip.getCheckout().isOn(), payments.isPayable())) {
            final boolean ownConfirmation = entry == MailCatalog.PAYMENT_CONFIRMATION
                    && payments.getConfirmationTemplateId() != null;
            addAuto(out, trip, ownConfirmation ? payments.getConfirmationTemplateId() : entry.templateId(),
                    Text.get(entry.nameKey()), Text.forKind(trip.getKind(), entry.whenKey()));
        }
        return out;
    }

    private static void addAuto(final List<ReminderViews.AutoMail> out, final Trip trip, final String templateId,
            final String name, final String trigger) {
        // Shown in the trip's language: the one its own messages are written in.
        final ContentTemplate template =
                new TemplateCommands().resolveForOrg(templateId, trip.getOrgId(), localeOf(trip.getLanguage()));
        if (template == null || template.getKind() != TemplateKind.MAIL) {
            return;
        }
        out.add(new ReminderViews.AutoMail(templateId, name, trigger,
                (template.getOrgId() == null) ? Text.get("feedback.reminderCommands.wordingStandard")
                        : Text.get("feedback.reminderCommands.wordingOrganization"),
                template.getSubjectLine(), RichTextHtml.cleanTemplatePreview(bracesRestored(template.getBody()))));
    }

    // ================================================================== plumbing

    private static Locale localeOf(final Language language) {
        return (language == null) ? null : language.getLocale();
    }

    private Trip manageable(final String tripId) {
        final Trip trip = gate.manageableTrip(tripId);
        if (trip == null) {
            refuse(Text.get("feedback.reminderCommands.notAllowed"));
        }
        return trip;
    }

    /** Saves the plan with one versioned put and audits what changed. */
    private boolean persist(final Trip trip, final TripReminderPlan plan, final Consumer<String> refusal,
            final String what) {
        if (plan.getVersion() == 0L) {
            plan.setTripId(trip.getId());
            plan.setOrgId(trip.getOrgId());
        }
        try {
            if (!DAO.getInstance().saveReminderPlan(plan)) {
                return refuseInto(refusal, Text.get("feedback.reminderCommands.notSaved"));
            }
        } catch (final ConditionalCheckFailedException ex) {
            return refuseInto(refusal, Text.get("feedback.shared.savedBySomeoneElse"));
        } catch (final IllegalArgumentException ex) {
            return refuseInto(refusal, Text.get("feedback.reminderCommands.tooLargeToSave"));
        } catch (final IOException ex) {
            log.error("Unable to save the reminders of trip {}", trip.getId(), ex);
            return refuseInto(refusal, Text.get("feedback.reminderCommands.notSaved"));
        }
        auditSource.get().reminder(trip.getId(), trip.getOrgId(), "Messages of '" + trip.getTitle() + "': " + what,
                caller().auditActor());
        return true;
    }
}
