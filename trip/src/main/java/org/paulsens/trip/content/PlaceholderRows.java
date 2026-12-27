package org.paulsens.trip.content;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;

/**
 * The template editor's placeholder rows (WEB-INF/templateDialog.xhtml, "Summary rows", owner's pick 2026-12-15): one
 * summary line per placeholder, one of them open for editing (the browser opens and closes rows), moved, removed and
 * put back. Everything here works on the template being edited, the dialog's own buffer; nothing is stored until the
 * dialog saves.
 *
 * <p>Indexes arrive from the page as request parameters or hidden fields, so each is read leniently ({@link #index}):
 * anything that is not a row's index reads as "none". A removed row is kept for its undo as TEXT (JSON with its
 * place) in a hidden field: nothing of the dialog's rows is kept in the view.
 *
 * <p>A row's Move and Remove name it by a key baked in at render ({@link #find}), never by its place alone: a second
 * click that left before the first one's redraw would otherwise act on whichever row has slid into that place.
 */
public final class PlaceholderRows {

    /** What a summary line says is wrong or worth knowing about one placeholder; {@code key} is a bundle key. */
    public record Note(boolean problem, String key) {
    }

    /** No row is open. */
    public static final int NONE = -1;

    /** A name the renderer reads as a token ({@code ContentRenderer}'s token pattern). */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+");
    /** Lenient on read: a placeholder writes derived properties (its options as text) it does not read back. */
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private PlaceholderRows() {
    }

    /** A row index from the page, or {@link #NONE} for anything else (null, blank, not a number, negative). */
    public static int index(final Object value) {
        if (value instanceof Number number) {
            return Math.max(NONE, number.intValue());
        }
        try {
            return value == null ? NONE : Math.max(NONE, Integer.parseInt(String.valueOf(value).trim()));
        } catch (final NumberFormatException ex) {
            return NONE;
        }
    }

    /**
     * The row a row command's key names, or {@link #NONE} when the list has been redrawn since the command was. The
     * page bakes {@code "index:draw"} into the command at render: the row's place and the list's draw number, which
     * a hidden field beside the list carries and every command that reorders the rows advances ({@link #nextDraw}).
     * A key from an older draw is refused: it is the second request of a double click, sent after the first one's
     * redraw (PrimeFaces queues it and reads the form only when it sends it), and its place may now hold another row.
     *
     * <p>Not the row's name: a new row's is blank, two rows may share one while the author types, and the name
     * field's own ajax redraws only the summary line, so the buttons would still carry the name from before it.
     *
     * @param drawn the draw number the hidden field posted, the list's current one
     */
    public static int find(final ContentTemplate template, final Object key, final Object drawn) {
        final String[] parts = key == null ? new String[0] : String.valueOf(key).split(":", 2);
        if (template == null || parts.length < 2 || index(parts[1]) != index(drawn)) {
            return NONE;
        }
        final int row = index(parts[0]);
        return row < template.getPlaceholders().size() ? row : NONE;
    }

    /** Whether {@code key} still names a row ({@link #find}), so a refused command can leave the page untouched. */
    public static boolean isRow(final ContentTemplate template, final Object key, final Object drawn) {
        return find(template, key, drawn) != NONE;
    }

    /** The draw number after {@code drawn}: a list a command reorders is drawn anew ({@link #find}). */
    public static int nextDraw(final Object drawn) {
        return Math.max(index(drawn), 0) + 1;
    }

    /**
     * Swaps the row {@code key} names ({@link #find}) with its neighbor {@code delta} places away (-1 up, +1 down),
     * when there is one.
     *
     * @return the row open afterwards: an open row moves with its placeholder
     */
    public static int move(final ContentTemplate template, final Object key, final Object drawn, final int delta,
            final Object open) {
        final int row = find(template, key, drawn);
        final int opened = index(open);
        final List<Placeholder> rows = template == null ? List.of() : template.getPlaceholders();
        final int to = row + delta;
        if (row < 0 || to < 0 || to >= rows.size()) {
            return opened;
        }
        Collections.swap(rows, row, to);
        if (opened == row) {
            return to;
        }
        return opened == to ? row : opened;
    }

    /** Appends a blank TEXT placeholder; answers its index, so the page can open it. */
    public static int add(final ContentTemplate template) {
        if (template == null) {
            return NONE;
        }
        template.getPlaceholders().add(new Placeholder("", Placeholder.Type.TEXT, "", null, false));
        return template.getPlaceholders().size() - 1;
    }

    /**
     * Removes the row {@code key} names ({@link #find}); answers it with its place as text, for {@link #restore}, or
     * null when the key names no row.
     */
    public static String remove(final ContentTemplate template, final Object key, final Object drawn) {
        final int row = find(template, key, drawn);
        if (row < 0) {
            return null;
        }
        final Placeholder removed = template.getPlaceholders().remove(row);
        try {
            return JSON.writeValueAsString(new Removed(row, removed));
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException("Unable to keep a removed placeholder for its undo", ex);
        }
    }

    /** Puts back what {@link #remove} answered, at its old place (or the end); answers its index, or NONE. */
    public static int restore(final ContentTemplate template, final String removed) {
        final Removed back = read(removed);
        if (template == null || back == null || back.placeholder() == null) {
            return NONE;
        }
        final List<Placeholder> rows = template.getPlaceholders();
        final int at = Math.min(Math.max(back.at(), 0), rows.size());
        rows.add(at, back.placeholder());
        return at;
    }

    /** The name of what {@link #remove} answered, for its undo line; blank for a nameless one. */
    public static String removedName(final String removed) {
        final Removed back = read(removed);
        return back == null || back.placeholder() == null ? "" : back.placeholder().getName();
    }

    /** The bundle key of a type's plain name ("Plain text", "Menu of choices"), for the type menu and the summary. */
    public static String typeKey(final Placeholder.Type type) {
        final Placeholder.Type known = type == null ? Placeholder.Type.TEXT : type;
        final String[] words = known.name().toLowerCase(Locale.ROOT).split("_");
        final StringBuilder key = new StringBuilder("content.template.type.").append(words[0]);
        for (int i = 1; i < words.length; i++) {
            key.append(Character.toUpperCase(words[i].charAt(0))).append(words[i].substring(1));
        }
        return key.toString();
    }

    /** The body's tokens that no placeholder declares yet, in the body's order: what Detect from body would add. */
    public static List<String> undeclared(final ContentTemplate template) {
        if (template == null) {
            return List.of();
        }
        final List<String> missing = new ArrayList<>();
        for (final String name : tokensOf(template)) {
            if (template.getPlaceholders().stream().noneMatch(ph -> name.equals(ph.getName()))) {
                missing.add(name);
            }
        }
        return missing;
    }

    /** Whether a filler reads {@code name} as a placeholder's token: letters, digits, dots, dashes, underscores. */
    public static boolean isName(final String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /** What a summary line flags about one placeholder: a name problem first, then an empty menu. */
    public static List<Note> notes(final ContentTemplate template, final Placeholder placeholder) {
        if (template == null || placeholder == null) {
            return List.of();
        }
        final List<Note> notes = new ArrayList<>();
        final String name = placeholder.getName() == null ? "" : placeholder.getName().trim();
        if (name.isEmpty()) {
            notes.add(new Note(true, "content.template.note.noName"));
        } else if (!isName(name)) {
            notes.add(new Note(true, "content.template.note.badName"));
        } else if (template.getPlaceholders().stream().filter(ph -> name.equals(ph.getName())).count() > 1) {
            notes.add(new Note(true, "content.template.note.twice"));
        } else if (!tokensOf(template).contains(name)) {
            notes.add(new Note(false, "content.template.note.notInBody"));
        }
        if (placeholder.getType() == Placeholder.Type.CHOICE && placeholder.getOptions().isEmpty()) {
            notes.add(new Note(true, "content.template.note.noChoices"));
        }
        return notes;
    }

    private static Set<String> tokensOf(final ContentTemplate template) {
        return template.getKind() == TemplateKind.CONTAINER
                ? ContentRenderer.containerTokenNames(template.getBody())
                : ContentRenderer.tokenNames(template.getBody());
    }

    private static Removed read(final String removed) {
        if (removed == null || removed.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(removed, Removed.class);
        } catch (final JsonProcessingException ex) {
            return null;
        }
    }

    /** A removed placeholder and the place it had. */
    record Removed(int at, Placeholder placeholder) {
    }
}
