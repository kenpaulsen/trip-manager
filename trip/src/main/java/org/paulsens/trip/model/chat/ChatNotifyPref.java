package org.paulsens.trip.model.chat;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalTime;
import lombok.Value;

/**
 * Notification preferences stored inside a {@link ChatMembership} row. No SMS fields — SMS is dropped, not
 * deferred.
 *
 * <p><b>Two independent choices, not one ladder.</b> "Tell me when I am named" and "send me a daily summary" are
 * different questions with different answers — plenty of people want both, and plenty want only the first — so a
 * single mode forced a false exclusive choice between them. There is deliberately <b>no "every message" EMAIL</b>:
 * for a 200-person trip that is the setting that makes someone abandon email entirely. Push has one, below.
 *
 * <p>Defaults: mention email <b>on</b>, daily summary <b>on</b>, push for <b>every message</b> (the owner,
 * 2026-12-16, reversing "digest off, push for mentions": a traveler who never opens the chat should still hear what
 * the group is saying). Because a null normalises to the default, this holds for rows written before the fields
 * existed <em>and</em> for the trip's travelers who have no row at all (the digest and every-message fan-outs walk
 * them too); a value a row stores is kept, since a stored row cannot say whether its person chose it (for the
 * digest, {@link #digestChosen} says, because the family-manager summary depends on it).
 */
@Value
public class ChatNotifyPref implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /**
     * The old single-mode field. Retained only to read rows written before the split — never written back.
     * {@code ALL} is gone as a choice; a row that has it is read as "mentions on", the nearest surviving intent.
     */
    public enum DeliveryMode {
        OFF,
        MENTIONS,
        ALL,
        DIGEST_HOURLY,
        DIGEST_DAILY
    }

    /** The per-channel push choice; the person-level master switch and quiet hours live in {@code PushPrefs}. */
    public enum PushMode {
        OFF,
        /** Mentions, replies and photo comments -- the same events email considers worth an interruption. */
        MENTIONS,
        /** Every message in the channel: the default since 2026-12-16. */
        ALL
    }

    /** What a phone or browser is told about when the person never chose. */
    public static final PushMode DEFAULT_PUSH = PushMode.ALL;

    boolean inApp;
    /** Email me when someone names me in a message. */
    boolean mentionEmail;
    /** Email me one summary a day of what I have missed. */
    boolean dailyDigest;
    /**
     * Whether {@link #dailyDigest} was CHOSEN (a person's own switch, or the box ticked when registering them:
     * {@link #withEmail}), not just written: every row stores {@code dailyDigest}, the default included, so the
     * value alone cannot say. A member with no address of their own is summarized to their family managers only
     * on a chosen digest; a row the system wrote (a roster backfill, an added member) must not start mailing
     * them, since no switch a manager can reach turns a member's digest off. False for every row written before
     * the field existed, and for a session revived from before it (a primitive revives false).
     */
    boolean digestChosen;
    /**
     * The old reserved push slot. Read-only-legacy like {@code email}: {@link #defaults()} and
     * {@link #withEmail} wrote {@code OFF} into every existing row while it was inert, so it must never be
     * interpreted -- reusing it would have switched every existing member off silently. The live choice is
     * {@link #pushMode}.
     */
    DeliveryMode push;
    /**
     * What this person's phone/browser is told about, once push exists: nothing, mentions and replies, or
     * every message. Absent (every row written before push) means {@link #DEFAULT_PUSH}.
     */
    PushMode pushMode;
    LocalTime quietHoursStart;
    LocalTime quietHoursEnd;
    String timeZone;

    @JsonCreator
    public ChatNotifyPref(
            @JsonProperty("inApp") final Boolean inApp,
            @JsonProperty("mentionEmail") final Boolean mentionEmail,
            @JsonProperty("dailyDigest") final Boolean dailyDigest,
            @JsonProperty("digestChosen") final Boolean digestChosen,
            @JsonProperty("email") final DeliveryMode legacyEmail,
            @JsonProperty("push") final DeliveryMode push,
            @JsonProperty("pushMode") final PushMode pushMode,
            @JsonProperty("quietHoursStart") final LocalTime quietHoursStart,
            @JsonProperty("quietHoursEnd") final LocalTime quietHoursEnd,
            @JsonProperty("timeZone") final String timeZone) {
        this.inApp = inApp == null || inApp;
        // A stored row wins; otherwise fall back to the old single mode; otherwise the default. Written this way
        // so no migration script is needed: rows convert themselves the first time they are read.
        this.mentionEmail = mentionEmail != null ? mentionEmail : mentionsFrom(legacyEmail);
        this.dailyDigest = dailyDigest != null ? dailyDigest : digestFrom(legacyEmail);
        this.digestChosen = Boolean.TRUE.equals(digestChosen);
        this.push = push == null ? DeliveryMode.OFF : push;
        this.pushMode = pushMode == null ? DEFAULT_PUSH : pushMode;
        this.quietHoursStart = quietHoursStart;
        this.quietHoursEnd = quietHoursEnd;
        this.timeZone = timeZone;
    }

    /** Absent means the default (on); an explicit old mode maps to whether it included mentions. */
    private static boolean mentionsFrom(final DeliveryMode legacy) {
        if (legacy == null) {
            return true;
        }
        return legacy == DeliveryMode.MENTIONS || legacy == DeliveryMode.ALL;
    }

    /**
     * Absent means the default (on). Both old digest modes become the one daily digest; any other old mode was a
     * choice between a summary and the mentions, so it keeps the summary off.
     */
    private static boolean digestFrom(final DeliveryMode legacy) {
        return legacy == null || legacy == DeliveryMode.DIGEST_DAILY || legacy == DeliveryMode.DIGEST_HOURLY;
    }

    public static ChatNotifyPref defaults() {
        return new ChatNotifyPref(true, true, true, false, null, DeliveryMode.OFF, null, null, null, null);
    }

    /** The same preferences with the two email choices replaced: a choice, so the digest is now chosen. */
    public ChatNotifyPref withEmail(final boolean mentions, final boolean digest) {
        return new ChatNotifyPref(inApp, mentions, digest, true, null, push, pushMode, quietHoursStart,
                quietHoursEnd, timeZone);
    }

    /** The same preferences with the push choice replaced (null = back to the default). */
    public ChatNotifyPref withPushMode(final PushMode mode) {
        return new ChatNotifyPref(inApp, mentionEmail, dailyDigest, digestChosen, null, push, mode,
                quietHoursStart, quietHoursEnd, timeZone);
    }

    /**
     * Hand-written rather than Lombok's so the default holds for a Java-serialized instance too: a session
     * (Valkey, plain serialization) written before this field existed revives with the final field null and
     * never runs the constructor.
     */
    public PushMode getPushMode() {
        return pushMode == null ? DEFAULT_PUSH : pushMode;
    }

    /** Whether any email at all is wanted, for callers that only need to know if this person is reachable. */
    @JsonIgnore
    public boolean isAnyEmail() {
        return mentionEmail || dailyDigest;
    }
}
