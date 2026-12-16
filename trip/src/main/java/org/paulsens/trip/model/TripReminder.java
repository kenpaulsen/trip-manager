package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Value;
import lombok.With;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.security.Digests;

/**
 * One scheduled message of a trip: what it says, who gets it and when. See {@code docs/reminders.md}.
 *
 * <p>The rule this type exists to keep: <b>nothing is sent that a facilitator did not approve</b>. An approval
 * records a hash ({@link #approvalHash}) over the wording, the audience, the schedule AND the date that schedule
 * resolved to on the trip; {@link #isApprovedFor} recomputes it. So an edit through any path, or a trip whose
 * dates moved, stops the send by itself: no caller has to remember to reset the status.
 *
 * <p>A message is one of three shapes, by its {@link Anchor}. <b>Dated</b>: everyone on one day, at
 * {@link #sendTime} in {@link #zone} (both null on rows stored before a message had its own clock: the site's hour
 * and zone then). <b>Per traveler</b> ({@link Anchor#FIRST_FLIGHT}): each traveler at their own moment, counted
 * from their first flight. <b>Triggered</b> ({@link Anchor#ACTION}): to the person something just happened to,
 * right away or after a wait. The last two have no date, so their approval covers the RULE (owner decision
 * 2026-12-14): a flight that moves, or the next person who registers, needs no new approval.
 */
@Value
@With
public class TripReminder implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** What the reminder is about; every kind but {@link #CUSTOM} fixes its own audience. */
    public enum Kind {
        BALANCE_DUE(Audience.WITH_BALANCE),
        WAIVER_UNSIGNED(Audience.UNSIGNED_DOCUMENTS),
        PASSPORT(Audience.PASSPORT_ISSUE),
        COUNTDOWN(Audience.ALL_CONFIRMED),
        CUSTOM(null);

        private final Audience audience;

        Kind(final Audience audience) {
            this.audience = audience;
        }

        public String getLabel() {
            return EnumLabels.of(this);
        }

        /** The audience this kind always has; null for {@link #CUSTOM}, whose audience is chosen. */
        public Audience getAudience() {
            return audience;
        }
    }

    /** The date the offset counts from. */
    public enum Anchor {
        BALANCE_DUE_DATE,
        TRIP_START,
        TRIP_END,
        FIXED_DATE,
        /** Each traveler's earliest flight on the trip: one moment per traveler, never one date. */
        FIRST_FLIGHT,
        /** Something a person does ({@link TripReminder#getAction}); the offset is the wait after it. */
        ACTION;

        /** Lower case, as the menu's own wording: "the trip start", "a date I choose". */
        public String getLabel() {
            return EnumLabels.of(this);
        }

        /** Whether a message counted from this goes to everyone on ONE day. */
        public boolean isDated() {
            return this != FIRST_FLIGHT && this != ACTION;
        }
    }

    /**
     * What a person does that a triggered message answers. Only actions whose call site fires
     * ({@code reminder/TripTriggers}) are listed, so the page can never offer one that would stay silent.
     */
    public enum Action {
        REGISTERED,
        APPROVED;

        /** "someone registers": the end of "When ...". */
        public String getLabel() {
            return EnumLabels.of(this);
        }
    }

    /** Who receives it: always evaluated on the day it is sent, never frozen at approval. */
    public enum Audience {
        ALL_CONFIRMED,
        WITH_BALANCE,
        UNSIGNED_DOCUMENTS,
        PASSPORT_ISSUE,
        PENDING;

        public String getLabel() {
            return EnumLabels.of(this);
        }
    }

    public enum Status {
        DRAFT, APPROVED
    }

    /**
     * The latest a message may be scheduled: this many days after the trip ends. The sweep reads trips that
     * ended within this window ({@code ReminderSweep}), so a later date would be approved and never sent.
     */
    public static final int MAX_DAYS_AFTER_END = 365;
    /** What the approval hash holds in place of a date for a message with no single date. */
    private static final String EACH = "EACH";

    String id;
    Kind kind;
    String name;
    Anchor anchor;
    int offsetDays;
    LocalDate fixedDate;
    Audience audience;
    String subject;
    String body;
    String pushText;
    Status status;
    Person.Id approvedBy;
    Instant approvedAt;
    String approvedHash;
    // Added 2026-12: declared last, in the constructor's order, which is the order Lombok's withers pass them in.
    /**
     * Hours on top of {@link #offsetDays}, the same sign: "25 hours before their first flight" is -25 here. A
     * dated message never has any: its hour is {@link #sendTime}.
     */
    int offsetHours;
    /** A dated message's own time of day; null means the site's hour ({@code reminders.hour}). */
    LocalTime sendTime;
    /** The zone {@link #sendTime} and the send date are read in; null means the site's ({@code reminders.zone}). */
    String zone;
    /** What a triggered message answers; null for every other shape. */
    Action action;

    @Builder(toBuilder = true)
    @JsonCreator
    public TripReminder(
            @JsonProperty("id") final String id,
            @JsonProperty("kind") final Kind kind,
            @JsonProperty("name") final String name,
            @JsonProperty("anchor") final Anchor anchor,
            @JsonProperty("offsetDays") final int offsetDays,
            @JsonProperty("fixedDate") final LocalDate fixedDate,
            @JsonProperty("audience") final Audience audience,
            @JsonProperty("subject") final String subject,
            @JsonProperty("body") final String body,
            @JsonProperty("pushText") final String pushText,
            @JsonProperty("status") final Status status,
            @JsonProperty("approvedBy") final Person.Id approvedBy,
            @JsonProperty("approvedAt") final Instant approvedAt,
            @JsonProperty("approvedHash") final String approvedHash,
            @JsonProperty("offsetHours") final int offsetHours,
            @JsonProperty("sendTime") final LocalTime sendTime,
            @JsonProperty("zone") final String zone,
            @JsonProperty("action") final Action action) {
        this.id = id;
        this.kind = (kind == null) ? Kind.CUSTOM : kind;
        this.name = (name == null) ? "" : name;
        this.anchor = (anchor == null) ? Anchor.TRIP_START : anchor;
        this.offsetDays = offsetDays;
        this.fixedDate = fixedDate;
        // A built-in kind's audience is part of what it IS, so a stored or posted value cannot widen it.
        this.audience = (this.kind.getAudience() != null) ? this.kind.getAudience()
                : (audience == null) ? Audience.ALL_CONFIRMED : audience;
        this.subject = (subject == null) ? "" : subject;
        this.body = (body == null) ? "" : body;
        this.pushText = (pushText == null) ? "" : pushText;
        this.status = (status == null) ? Status.DRAFT : status;
        this.approvedBy = approvedBy;
        this.approvedAt = approvedAt;
        this.approvedHash = approvedHash;
        this.offsetHours = offsetHours;
        this.sendTime = sendTime;
        this.zone = (zone == null || zone.isBlank()) ? null : zone;
        this.action = (this.anchor == Anchor.ACTION) ? ((action == null) ? Action.REGISTERED : action) : null;
    }

    /** Everyone on one day. */
    @JsonIgnore
    public boolean isDated() {
        return anchor.isDated();
    }

    /** Each traveler at their own moment, counted from their first flight. */
    @JsonIgnore
    public boolean isPerTraveler() {
        return anchor == Anchor.FIRST_FLIGHT;
    }

    /** To the person something just happened to. */
    @JsonIgnore
    public boolean isTriggered() {
        return anchor == Anchor.ACTION;
    }

    /** A triggered message with no wait: sent by the action itself, never by the schedule. */
    @JsonIgnore
    public boolean isRightAway() {
        return isTriggered() && offset().isZero();
    }

    /**
     * The ledger slot this message's sends are written in as it is now: null for a dated message (its send date
     * is the slot), {@code each} for a flight message, the action's name for a triggered one. A row in another
     * slot was written while the message had another shape, and belongs to "Earlier sends", not to this row.
     */
    public String ledgerSlot() {
        return isPerTraveler() ? ReminderSend.EACH : (isTriggered() && action != null) ? slotOf(action) : null;
    }

    /** The ledger slot of a message answering {@code action}: each person hears it once per action. */
    public static String slotOf(final Action action) {
        return action.name().toLowerCase(java.util.Locale.ROOT);
    }

    /** How far from its anchor the message goes: negative before, positive after. */
    public Duration offset() {
        return Duration.ofDays(offsetDays).plusHours(offsetHours);
    }

    /** The zone this message's day and time are read in: its own, else {@code siteZone}. */
    public ZoneId zoneOr(final ZoneId siteZone) {
        try {
            return (zone == null) ? siteZone : ZoneId.of(zone);
        } catch (final DateTimeException ex) {
            // A zone id this JVM's tz data does not know: the site's zone, never a failed send.
            return siteZone;
        }
    }

    /**
     * The moment a dated message goes out on this trip: its send date at its own time of day, or at
     * {@code siteTime} for a row stored before a message had one. Null when there is no send date.
     */
    public Instant sendAt(final Trip trip, final LocalTime siteTime, final ZoneId siteZone) {
        final LocalDate date = sendDate(trip);
        return (date == null) ? null
                : date.atTime((sendTime == null) ? siteTime : sendTime).atZone(zoneOr(siteZone)).toInstant();
    }

    /**
     * The day a DATED reminder goes out on this trip; null when the trip lacks the date it counts from (no balance
     * due date, no start date), which the page shows as "no date" and which can be neither approved nor sent.
     * Always null for a per-traveler or triggered message: those have no one day ({@link #isDated}).
     */
    public LocalDate sendDate(final Trip trip) {
        if (anchor == Anchor.FIXED_DATE) {
            // A chosen date IS the send date: a stale offset left over from another schedule never moves it.
            return fixedDate;
        }
        final LocalDate base = anchorDate(trip);
        return (base == null) ? null : base.plusDays(offsetDays);
    }

    private LocalDate anchorDate(final Trip trip) {
        return dateOf(anchor, trip);
    }

    /** The trip's own date an anchor names; null for a trip without it, and for an anchor that is not a date. */
    public static LocalDate dateOf(final Anchor anchor, final Trip trip) {
        if (trip == null || anchor == null) {
            return null;
        }
        return switch (anchor) {
            case BALANCE_DUE_DATE -> trip.getCheckout().getBalanceDueOn();
            case TRIP_START -> (trip.getStartDate() == null) ? null : trip.getStartDate().toLocalDate();
            case TRIP_END -> (trip.getEndDate() == null) ? null : trip.getEndDate().toLocalDate();
            default -> null;
        };
    }

    /**
     * Whether the sweep can ever reach this trip's send date: not later than {@link #MAX_DAYS_AFTER_END} days
     * after the trip ends. True when there is no send date or no end date to compare.
     */
    public boolean isReachable(final Trip trip) {
        final LocalDate date = sendDate(trip);
        return date == null || trip == null || trip.getEndDate() == null
                || !date.isAfter(trip.getEndDate().toLocalDate().plusDays(MAX_DAYS_AFTER_END));
    }

    /** The hash an approval of this exact message on this exact day carries; null when there is no day. */
    public String approvalHash(final LocalDate sendDate) {
        return (sendDate == null) ? null : hashOver(sendDate.toString());
    }

    /**
     * The hash an approval of this message on this trip carries: over the resolved day for a dated message (null
     * while the trip lacks that day), over the rule alone for a per-traveler or triggered one.
     */
    public String approvalHashOn(final Trip trip) {
        return isDated() ? approvalHash(sendDate(trip)) : hashOver(EACH);
    }

    private String hashOver(final String when) {
        // Lengths are hashed with the text so no two field splits of the same characters collide.
        final List<String> parts = new ArrayList<>(List.of(kind.name(), anchor.name(), Integer.toString(offsetDays),
                String.valueOf(fixedDate), audience.name(), subject, body, pushText, when));
        // The fields added since are hashed only when set. A row stored before them hashes exactly as it did the
        // day it was approved (TripReminderTest pins the bytes), so no approval was undone by adding them.
        addWhenSet(parts, "hours", (offsetHours == 0) ? null : Integer.toString(offsetHours));
        addWhenSet(parts, "time", (sendTime == null) ? null : sendTime.toString());
        addWhenSet(parts, "zone", zone);
        addWhenSet(parts, "action", (action == null) ? null : action.name());
        final StringBuilder all = new StringBuilder();
        for (final String part : parts) {
            all.append(part.length()).append(':').append(part).append('|');
        }
        return Digests.sha256Base64(all.toString());
    }

    private static void addWhenSet(final List<String> parts, final String name, final String value) {
        if (value != null) {
            parts.add(name + "=" + value);
        }
    }

    /** Whether a facilitator approved exactly what would go out on this trip today. THE send gate. */
    public boolean isApprovedFor(final Trip trip) {
        final String now = approvalHashOn(trip);
        return status == Status.APPROVED && now != null && Digests.matches(approvedHash, now);
    }

    /** Approved once, but the wording, audience or date is no longer what was approved. */
    public boolean isApprovalStale(final Trip trip) {
        return status == Status.APPROVED && !isApprovedFor(trip);
    }

    /** This reminder approved as it stands on this trip; unchanged (still a draft) when it has no send date. */
    public TripReminder approved(final Trip trip, final Person.Id by, final Instant at) {
        final String hash = approvalHashOn(trip);
        if (hash == null) {
            return asDraft();
        }
        return toBuilder().status(Status.APPROVED).approvedBy(by).approvedAt(at).approvedHash(hash).build();
    }

    /** This reminder with any approval withdrawn. */
    public TripReminder asDraft() {
        return toBuilder().status(Status.DRAFT).approvedBy(null).approvedAt(null).approvedHash(null).build();
    }

    @JsonIgnore
    public boolean isPush() {
        return !pushText.isBlank();
    }

    /**
     * "14 days before the balance due date", "On the trip start", "On Mar 3, 2027". One whole sentence per
     * anchor and direction, because a language other than English cannot glue "before" to an anchor's name.
     */
    @JsonIgnore
    public String getScheduleText() {
        if (!isDated()) {
            return eachText();
        }
        if (anchor == Anchor.FIXED_DATE) {
            return (fixedDate == null) ? Text.get("labels.reminder.schedule.noDate")
                    : Text.get("labels.reminder.schedule.onDate",
                            Formats.format(fixedDate, "yMMMd", RequestContext.currentLocale()));
        }
        if (offsetDays == 0) {
            return EnumLabels.of("labels.reminder.schedule.on", anchor);
        }
        final int days = Math.abs(offsetDays);
        // The count is passed twice: once to pick the plural form, once as plain digits, so 1000 never prints
        // with a thousands separator the old text did not have.
        return EnumLabels.of((offsetDays < 0) ? "labels.reminder.schedule.before" : "labels.reminder.schedule.after",
                anchor, days, Integer.toString(days));
    }

    /**
     * "25 hours before their first flight", "Right away when someone registers", "2 days after someone
     * registers": whole sentences, by unit and by action, for the same reason.
     */
    private String eachText() {
        final boolean hours = offsetHours != 0;
        final int count = Math.abs(hours ? offsetHours : offsetDays);
        final String unit = hours ? "Hours" : "Days";
        if (isPerTraveler()) {
            return Text.get(hours ? "labels.reminder.schedule.flightHours" : "labels.reminder.schedule.flightDays",
                    count, Integer.toString(count));
        }
        return (count == 0) ? EnumLabels.of("labels.reminder.schedule.now", action)
                : EnumLabels.of("labels.reminder.schedule.wait" + unit, action, count, Integer.toString(count));
    }
}
