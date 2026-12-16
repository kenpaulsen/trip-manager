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
     * Swaps row {@code from} with its neighbor {@code delta} places away (-1 up, +1 down), when there is one.
     *
     * @return the row open afterwards: an open row moves with its placeholder
     */
    public static int move(final ContentTemplate template, final Object from, final int delta, final Object open) {
        final int row = index(from);
        final int opened = index(open);
        final List<Placeholder> rows = template == null ? List.of() : template.getPlaceholders();
        final int to = row + delta;
        if (row < 0 || row >= rows.size() || to < 0 || to >= rows.size()) {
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

    /** Removes row {@code at}; answers it with its place as text, for {@link #restore}, or null when there was none. */
    public static String remove(final ContentTemplate template, final Object at) {
        final int row = index(at);
        if (template == null || row < 0 || row >= template.getPlaceholders().size()) {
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

    /** What a summary line flags about one placeholder: a name problem first, then an empty menu. */
    public static List<Note> notes(final ContentTemplate template, final Placeholder placeholder) {
        if (template == null || placeholder == null) {
            return List.of();
        }
        final List<Note> notes = new ArrayList<>();
        final String name = placeholder.getName() == null ? "" : placeholder.getName().trim();
        if (name.isEmpty()) {
            notes.add(new Note(true, "content.template.note.noName"));
        } else if (!NAME.matcher(name).matches()) {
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
