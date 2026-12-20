package org.paulsens.trip.action;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDate;
import java.util.List;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.Value;

/**
 * The scalar rows and the one form the Communications page renders ({@code docs/reminders.md}). Rows are built
 * per request and never stored; the form lives in viewScope, so it holds strings and scalars only.
 */
public final class ReminderViews {

    private ReminderViews() {
    }

    /** One scheduled message on the page's Schedule list. */
    @Value
    @Builder
    public static class Row {
        String id;
        String name;
        String kindLabel;
        String scheduleText;
        /** "Wed, Mar 3, 2027", or "No date" when the trip lacks the date the schedule counts from. */
        String sendDateText;
        String audienceLabel;
        /** "Email" or "Email and app notification". */
        String channel;
        String statusLabel;
        /** A stylesheet suffix: draft, approved, changed, sent, missed, failed, nodate. */
        String statusClass;
        /** One line under the status: who approved it and when, or what a facilitator should do next. */
        String statusNote;
        /**
         * {@link #statusNote} as the page shows it, under its own "Sent to x / y people" line: without the count
         * that line already gives, and blank when there is nothing more to say.
         */
        String statusHint;
        boolean approved;
        boolean approvable;
        boolean sendable;
        /** "Send now", or "Send to anyone missed" once a run for the date has happened. */
        String sendLabel;
        /** Which of the page's two groups the row sits in: true for a message everyone gets on one day. */
        boolean dated;
        /** True for a message that answers something one person does: it has no audience and no list today. */
        boolean triggered;
        /**
         * The Sends column's first line: the day and time of a dated message (the server's wording, in the
         * message's own zone), "Each traveler's own time", or the whole sentence of a triggered one.
         */
        String whenMain;
        /** The moment of a dated message as an ISO instant, for the reader's own clock; "" when there is none. */
        String whenIso;
        /** The line under it: the rule the day comes from; "" for a triggered message. */
        String whenSub;
        /**
         * True while this message will NOT go out by itself because scheduled sending is switched off. Never true
         * for a message that needs no schedule (sent "right away" by an action) or that has already gone.
         */
        boolean paused;
    }

    /** One group of the people under a message: "Needs attention (2)". */
    @Value
    public static class Segment {
        /** all, attention, coming, noflight, held, sent: also the people lines' {@code seg}. */
        String id;
        String label;
        int count;
    }

    /** One person under a message: where their copy stands, and the one thing a facilitator can do about it. */
    @Value
    @Builder
    public static class PersonLine {
        String personId;
        String name;
        /** When their copy went or goes, in the server's wording; "" when nothing says. */
        String when;
        /** The same moment as an ISO instant, for the reader's own clock; "" when there is none. */
        String whenIso;
        /** A few words after the time: "as of today", "sent again", "sent by hand"; or what to do, with no time. */
        String note;
        /** Where it went, as this viewer may see it; "" before a send. */
        String to;
        String stateLabel;
        /** A stylesheet suffix: sent, failed, sending, noaddress, missed, cleared, coming, off, noflight, held. */
        String stateClass;
        /** The {@link Segment} this line is counted in besides "all". */
        String seg;
        /** again (a second copy), allow (release a failed send), send (send it now), or "" for nothing. */
        String action;
        /** The button's label for {@link #action}, and the header of its confirmation; "" for nothing. */
        String actionLabel;
        /** What the confirmation asks before {@link #action} runs; "" for nothing. */
        String actionConfirm;
        /** The ledger row's sort key when the line has one: the identity "allow" acts on. */
        String key;
    }

    /** Everyone one message touches, and the two numbers the row shows: "Sent to 56 / 57 people". */
    @Value
    public static class People {
        int sent;
        int total;
        int attention;
        List<Segment> segments;
        List<PersonLine> lines;
    }

    /** What the message dialog's calendar line draws: the trip's dates and the other messages, as ISO days. */
    @Value
    public static class Line {
        String today;
        String tripStart;
        String tripEnd;
        String balanceDue;
        /** The other dated messages of the trip, as a JSON array of {@code {"name": ..., "day": ...}}. */
        String others;
    }

    /**
     * Everything the review dialog shows for one message, resolved in ONE pass so its parts cannot disagree: the
     * message as one recipient reads it, who it would go to today, and {@link #hash}, the identity of exactly
     * this wording, audience and date. Approve hands the hash back, so what is approved is what was shown.
     */
    @Value
    @Builder
    public static class Review {
        Row row;
        String subject;
        String body;
        String push;
        String note;
        String from;
        /** Where replies go, in words: an address, or "the From address". */
        String replyTo;
        List<Recipient> recipients;
        String hash;
    }

    /** The Reports dashboard card's two lines, read from the plan once. */
    @Value
    public static class Card {
        String headline;
        String subline;
    }

    /** One option of a menu in the message dialog. */
    @Value
    public static class Choice {
        String id;
        String label;
    }

    /** One traveler a message would go to today, for the review dialog's list. */
    @Value
    public static class Recipient {
        String name;
        /** Why they are in the audience: "Owes $250.00", "Not signed: Release". */
        String reason;
        /** Where the mail goes: their own address, a family manager's, or "(no email address)". */
        String addresses;
    }

    /** One line of the Sent history. */
    @Value
    public static class HistoryRow {
        /** The ledger sort key: the row's identity for "Allow resend". */
        String key;
        String when;
        String reminderName;
        String personName;
        String toEmail;
        String outcomeLabel;
        /** A stylesheet suffix: sent, failed, sending, noaddress, nobody. */
        String outcomeClass;
        /** "Scheduled" or "Sent by hand". */
        String how;
        boolean pushed;
        /** True for a failed or stuck send: the facilitator may clear it so the traveler can be sent to again. */
        boolean clearable;
    }

    /** One transactional email the trip already sends by itself, listed read-only. */
    @Value
    public static class AutoMail {
        String templateId;
        String name;
        /** When it is sent, in the facilitator's words. */
        String trigger;
        /** "Your organization's wording" or "Standard wording". */
        String wording;
        String subject;
        String body;
    }

    /** The message dialog: one reminder being added or edited. */
    @Data
    @NoArgsConstructor
    public static final class Form implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String kind = "CUSTOM";
        private String name;
        private String anchor = "TRIP_START";
        /** BEFORE, ON or AFTER the anchor; ignored for a fixed date. */
        private String timing = "BEFORE";
        private int days = 7;
        /** DAYS or HOURS: the unit of {@link #days} for a flight or action message; a dated one counts days. */
        private String unit = "DAYS";
        private LocalDate fixedDate;
        /**
         * A dated message's day as the dialog shows it: where the calendar's marker stands and what the Day box
         * holds. {@code ReminderCommands.dayChosen} turns it into the anchor and offset that are stored.
         */
        private LocalDate day;
        /** "HH:mm", a dated message's own time of day; blank keeps a stored message on the site's hour. */
        private String sendTime;
        /** The IANA zone {@link #sendTime} is read in: the author's browser's for a new message. */
        private String zone;
        /** What a triggered message answers: a {@code TripReminder.Action} name. */
        private String action = "REGISTERED";
        private String audience = "ALL_CONFIRMED";
        private String subject;
        private String body;
        private String pushText;
        /** Why the last save was refused, shown inside the dialog. */
        private String problem;

        /** Whether the audience is the facilitator's choice (a custom message) or fixed by the kind. */
        public boolean isCustom() {
            return "CUSTOM".equals(kind);
        }

        /** Each traveler at their own time, counted from their first flight. */
        public boolean isFlight() {
            return "FIRST_FLIGHT".equals(anchor);
        }

        /** To the person something just happened to. */
        public boolean isTriggered() {
            return "ACTION".equals(anchor);
        }

        /** Everyone on one day: the shape the calendar line and the Day box are for. */
        public boolean isDated() {
            return !isFlight() && !isTriggered();
        }
    }
}
