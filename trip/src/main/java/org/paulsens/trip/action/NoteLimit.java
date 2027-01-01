package org.paulsens.trip.action;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripKind;

/**
 * How long a traveler's private note on a trip event may be, and how much the notes of one event may hold together:
 * they are all stored in the event's own row, beside everything else about it.
 *
 * <p>The limit a person is told is on what they TYPED ({@link #MAX}): each character and each line break counts as
 * one, whatever it is stored as, and formatting is not counted. Two wider limits hold the markup itself: the stored
 * note ({@link #MAX_STORED_BYTES}) and the note as it arrives ({@link #MAX_RAW}), asked before anything reads it.
 *
 * <p>Asked only when a note is saved by itself ({@link TripCommands#saveEventNoteById}). A longer note stored before
 * there was a limit, or made by a person merge out of two, stays as it is and does not keep its event from saving.
 */
final class NoteLimit {
    static final int MAX = 10_000;
    /** No typed character is stored in more than six bytes: {@code &nbsp;} is the longest the editor writes. */
    static final int MAX_STORED_BYTES = 6 * MAX;
    /** The editor sends a blank line as {@code <p><br></p>}, about twice what is stored for it. */
    static final int MAX_RAW = 2 * MAX_STORED_BYTES;
    /** All the notes of one event, as its row holds them: the store takes 400 KB a row, and the rest needs room. */
    static final int MAX_EVENT_BYTES = 300_000;

    /** One character written as an entity. */
    private static final Pattern ENTITY = Pattern.compile("&#?[a-zA-Z0-9]{1,10};");

    private NoteLimit() {
    }

    /** Why a note as it arrived is refused before anything reads it, or null. */
    static String rawProblem(final String raw) {
        return (raw != null && raw.length() > MAX_RAW) ? tooLong() : null;
    }

    /** Why a cleaned note ({@link RichTextHtml#cleanNote}) is refused, or null. */
    static String cleanedProblem(final String cleaned) {
        final int typed = typedLength(cleaned);
        if (typed > MAX) {
            return Text.get("feedback.tripCommands.noteOverLimit", MAX, typed);
        }
        return (utf8Length(cleaned) > MAX_STORED_BYTES) ? tooLong() : null;
    }

    /**
     * Why an event has no room for this note beside the notes it holds, or null. A note that takes no more room than
     * the one it replaces always fits, so an event that is already full can still be corrected and emptied.
     */
    static String roomProblem(final Map<Person.Id, String> notes, final Person.Id writer, final String note) {
        return roomProblem(notes, writer, note, null);
    }

    /** {@link #roomProblem(Map, Person.Id, String)} in the words of the trip's kind: it names whom to ask. */
    static String roomProblem(final Map<Person.Id, String> notes, final Person.Id writer, final String note,
            final TripKind kind) {
        final int added = storedBytes(note) - storedBytes(notes.getOrDefault(writer, ""));
        final int held = notes.values().stream().mapToInt(NoteLimit::storedBytes).sum();
        return (added > 0 && held + added > MAX_EVENT_BYTES)
                ? Text.forKind(kind, "feedback.tripCommands.noteNoRoom") : null;
    }

    /** The bytes a note takes inside the row's JSON, which writes a quote as two characters and a control as six. */
    private static int storedBytes(final String note) {
        return utf8Length(note) + note.chars().map(NoteLimit::escapeBytes).sum();
    }

    private static int escapeBytes(final int c) {
        if (c < ' ') {
            return 5;
        }
        return (c == '"' || c == '\\') ? 1 : 0;
    }

    private static int utf8Length(final String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** For the two limits on the markup, where the count a person could check is not what is over. */
    private static String tooLong() {
        return Text.get("feedback.tripCommands.noteTooLong", MAX);
    }

    /** The characters and line breaks a cleaned note shows: its other tags count nothing, an entity counts one. */
    static int typedLength(final String cleaned) {
        final String text = ENTITY.matcher(cleaned).replaceAll("&");
        int length = 0;
        boolean inTag = false;
        for (int at = 0; at < text.length(); at++) {
            final char c = text.charAt(at);
            if (c == '<') {
                inTag = true;
                length += text.startsWith("<br", at) ? 1 : 0;
            } else if (inTag) {
                inTag = c != '>';
            } else if (!Character.isLowSurrogate(c)) {
                length++;                                // an emoji is two chars and one character
            }
        }
        return length;
    }
}
