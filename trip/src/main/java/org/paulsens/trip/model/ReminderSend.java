package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.Value;
import lombok.With;

/**
 * The record that one reminder was sent (or attempted) for one traveler in one {@link #slot}: a row of the trip's
 * partition in {@code trip_reminders}, SK {@link #getSortKey}. It does two jobs. Written with
 * {@code attribute_not_exists} BEFORE the mail goes out, it is the claim that makes a send happen at most once
 * per (trip, reminder, slot, traveler) across servers and restarts; read back, it is what the page shows as sent.
 *
 * <p>The slot is what "once" means for the message's shape: the send date of a dated message (rows stored before
 * the other shapes existed hold only {@link #sendDate}, and their key is unchanged), {@link #EACH} for a
 * per-traveler message (so a flight that moves after the send never mails twice), and the event's own id for a
 * triggered one.
 *
 * <p>The reminder's name, the subject and the address are captured here, so the history still reads correctly
 * after the reminder is edited or deleted.
 */
@Value
@With
public class ReminderSend implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** Every send row's sort key starts with this; the plan's does not. */
    public static final String SORT_PREFIX = "SEND#";
    /** The slot of a per-traveler message: one send per traveler, whenever their own moment falls. */
    public static final String EACH = "each";

    /** Where the send stands. A row left {@code CLAIMED} is a send that died mid-flight: never retried silently. */
    public enum Outcome {
        CLAIMED,
        SENT,
        FAILED,
        NO_ADDRESS,
        /** The run happened and nobody was in the audience: the one row with no traveler. */
        NOBODY,
        /**
         * The traveler's own moment came and the message could not go (scheduled sending was off, or the message
         * was no longer approved). Never sent late by itself; the facilitator may send it by hand.
         */
        MISSED,
        /**
         * A failed or stuck send the facilitator released ("Allow resend"). The row stays, so the traveler stays
         * listed under the message; the next send to them takes it over.
         */
        CLEARED;

        /** Whether a new send may take this row over: nothing went out under it, or nothing is known to have. */
        public boolean isOpen() {
            return this == MISSED || this == CLEARED;
        }

        public String getLabel() {
            return EnumLabels.of(this);
        }
    }

    String tripId;
    String reminderId;
    LocalDate sendDate;
    Person.Id personId;
    String reminderName;
    String personName;
    String toEmail;
    String subject;
    Outcome outcome;
    boolean pushed;
    boolean manual;
    Instant at;
    // Added 2026-12: declared last, in the constructor's order, which is the order Lombok's withers pass them in.
    /** Null on a dated send, whose slot is {@link #sendDate}; see the class comment. */
    String slot;
    /** True when this is a second copy a facilitator chose to send to someone who already had the message. */
    boolean again;

    @Builder(toBuilder = true)
    @JsonCreator
    public ReminderSend(
            @JsonProperty("tripId") final String tripId,
            @JsonProperty("reminderId") final String reminderId,
            @JsonProperty("sendDate") final LocalDate sendDate,
            @JsonProperty("personId") final Person.Id personId,
            @JsonProperty("reminderName") final String reminderName,
            @JsonProperty("personName") final String personName,
            @JsonProperty("toEmail") final String toEmail,
            @JsonProperty("subject") final String subject,
            @JsonProperty("outcome") final Outcome outcome,
            @JsonProperty("pushed") final boolean pushed,
            @JsonProperty("manual") final boolean manual,
            @JsonProperty("at") final Instant at,
            @JsonProperty("slot") final String slot,
            @JsonProperty("again") final boolean again) {
        this.tripId = tripId;
        this.reminderId = reminderId;
        this.sendDate = sendDate;
        this.personId = personId;
        this.reminderName = reminderName;
        this.personName = personName;
        this.toEmail = toEmail;
        this.subject = subject;
        this.outcome = (outcome == null) ? Outcome.CLAIMED : outcome;
        this.pushed = pushed;
        this.manual = manual;
        this.at = at;
        this.slot = (slot == null || slot.isBlank()) ? null : slot;
        this.again = again;
    }

    /** {@code SEND#<reminderId>#<slot>#<personId>}: one traveler, one reminder, one slot. */
    @JsonIgnore
    public String getSortKey() {
        return sortKey(reminderId, slotKey(), personId);
    }

    /** The slot as the key holds it: the send date for a dated send, exactly as rows always spelled it. */
    @JsonIgnore
    public String slotKey() {
        return (slot == null) ? String.valueOf(sendDate) : slot;
    }

    /**
     * Whether this row is {@code reminderId}'s send on {@code date}: the one test of "a dated message's date has
     * run", asked by the sweep (catch up or not), the row's status and the people listed under it.
     */
    public boolean isDatedSendOf(final String reminderId, final LocalDate date) {
        return reminderId != null && reminderId.equals(this.reminderId) && date != null && date.equals(sendDate);
    }

    /** Whether any of {@code history} is {@code reminderId}'s send on {@code date}. */
    public static boolean ran(final List<ReminderSend> history, final String reminderId, final LocalDate date) {
        return history.stream().anyMatch(send -> send.isDatedSendOf(reminderId, date));
    }

    /** Whether this row is a send of {@code reminderId} in {@code ledgerSlot} (a flight or triggered message's). */
    public boolean isInSlot(final String reminderId, final String ledgerSlot) {
        return reminderId != null && reminderId.equals(this.reminderId) && ledgerSlot != null
                && ledgerSlot.equals(slot);
    }

    /**
     * Whether this row mailed {@code address}: one of its comma-joined addresses, compared whole and without
     * case, never as a part ("ann@" is not "joann@"). The one rule for whose row a send is by its address: the
     * scrub of a removed person and the search for the trips that hold something of them both ask it.
     */
    public boolean mailed(final String address) {
        final String wanted = (address == null) ? "" : address.trim();
        return !wanted.isEmpty() && addresses().stream().anyMatch(wanted::equalsIgnoreCase);
    }

    /** The addresses mailed without {@code address}, comma-joined; as stored when it was not among them. */
    public String toEmailWithout(final String address) {
        final String wanted = (address == null) ? "" : address.trim();
        return mailed(wanted)
                ? addresses().stream().filter(one -> !one.equalsIgnoreCase(wanted)).collect(Collectors.joining(", "))
                : Objects.requireNonNullElse(toEmail, "");
    }

    private List<String> addresses() {
        return (toEmail == null || toEmail.isBlank()) ? List.of()
                : Arrays.stream(toEmail.split(",")).map(String::trim).toList();
    }

    public static String sortKey(final String reminderId, final LocalDate sendDate, final Person.Id personId) {
        return sortKey(reminderId, String.valueOf(sendDate), personId);
    }

    public static String sortKey(final String reminderId, final String slot, final Person.Id personId) {
        return SORT_PREFIX + reminderId + "#" + slot + "#" + ((personId == null) ? "" : personId.getValue());
    }
}
