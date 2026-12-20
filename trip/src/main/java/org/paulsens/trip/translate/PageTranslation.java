package org.paulsens.trip.translate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.paulsens.trip.content.HtmlCheck;
import org.paulsens.trip.content.PageHtml;
import org.paulsens.trip.content.RichTextRules;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Placeholder;

/**
 * The row-level half of a page's automatic translation, free of pages, beans and storage: what links a language
 * version's row to its source ({@link #link}, {@link #sourceHash}), what one row sends ({@link #itemsFor}), and how
 * an engine's answer is written into a row ({@link #apply}). {@code PageTranslateCommands} does the rest.
 *
 * <p>An answer reaches a row only through the checks a person's save makes and one more: its markup must match the
 * source's ({@link MarkupShape}), and rich text goes through the save path's two cleaning steps (the editor's
 * tidy-up, then the allowlist). The owner's rule that nothing is stripped silently (2026-11-21) holds here as a
 * refusal: if the allowlist would remove anything from a translation, that field keeps its source text, verbatim
 * as a plain copy keeps it, and the caller reports it.
 */
public final class PageTranslation {

    /** The field name {@link #apply} reports for a row's title. */
    public static final String TITLE_FIELD = "";
    private static final int HASH_HEX = 16;

    private PageTranslation() {
    }

    /**
     * Records on {@code copy} that it was made from {@code source}, as {@code source} is now, and what its words are
     * as copied: a person who then rewrites them (a version translated by hand) has corrected it, and an update asks
     * before replacing their words.
     */
    public static void link(final ContentInstance copy, final ContentInstance source, final List<Placeholder> fields) {
        copy.setSourceId(source.getId());
        copy.setSourceHash(sourceHash(source));
        copy.setMachineHash(wordsHash(copy, fields));
    }

    /**
     * Everything about a source row a version must follow: its template, title and every value (settings included,
     * since a changed picture or link is a change the version should take too). Values in name order, so a map's
     * iteration order never reads as a change.
     */
    public static String sourceHash(final ContentInstance row) {
        return hash(row.getTemplateId() + "\u0000" + row.getTitle() + "\u0000" + new TreeMap<>(row.getValues()));
    }

    /**
     * A row's own words as they are now: its title and each translatable value that holds text. An empty or absent
     * field is left out, so a field the template gains later (a property added to a type, a placeholder added or
     * made translatable) does not change the hash of a row whose words nobody touched.
     */
    public static String wordsHash(final ContentInstance row, final List<Placeholder> fields) {
        return wordsHash(row, fields, false);
    }

    /**
     * Whether a person has changed this row's words since the engine wrote them. Rows written before empty fields
     * were left out hashed them as {@code name=null}; those still match through the old form, so the change does
     * not mark every such row as corrected at once.
     */
    public static boolean correctedByHand(final ContentInstance row, final List<Placeholder> fields) {
        final String stored = row.getMachineHash();
        return stored != null && !stored.equals(wordsHash(row, fields, false))
                && !stored.equals(wordsHash(row, fields, true));
    }

    private static String wordsHash(final ContentInstance row, final List<Placeholder> fields,
            final boolean withEmpty) {
        final StringBuilder words = new StringBuilder(String.valueOf(row.getTitle()));
        for (final Placeholder field : fields) {
            final String value = row.getValues().get(field.getName());
            if (withEmpty || (value != null && !value.isEmpty())) {
                words.append('\u0000').append(field.getName()).append('=').append(value);
            }
        }
        return hash(words.toString());
    }

    /** The answer key of a row's title. */
    public static String titleKey(final String rowId) {
        return rowId + "|title";
    }

    /** The answer key of one of a row's values. */
    public static String valueKey(final String rowId, final String name) {
        return rowId + "|value|" + name;
    }

    /** What one source row sends: its title and its translatable values, each only when it is {@link #sendable}. */
    public static List<TranslationItem> itemsFor(final ContentInstance source, final List<Placeholder> fields) {
        final List<TranslationItem> items = new ArrayList<>();
        final TextKind titleKind = TranslatableFields.titleKind(source.getTitle());
        if (sendable(source.getTitle(), titleKind, true)) {
            items.add(new TranslationItem(titleKey(source.getId()), source.getTitle(), titleKind));
        }
        for (final Placeholder field : fields) {
            final String value = source.getValues().get(field.getName());
            final TextKind kind = TranslatableFields.kindOf(field);
            if (sendable(value, kind, false)) {
                items.add(new TranslationItem(valueKey(source.getId(), field.getName()), value, kind));
            }
        }
        return items;
    }

    /**
     * Writes the translations of {@code source}'s words into {@code target} (whose other values the caller has
     * already copied from the source), then records the link and the words as the engine wrote them. A row with any
     * field left untranslated is linked with no source hash, so it reads as changed and stays offered for an update.
     *
     * @return the name of each field that got no usable translation ({@link #TITLE_FIELD} for the title), which
     *         still holds what the caller put there
     */
    public static List<String> apply(final ContentInstance source, final ContentInstance target,
            final List<Placeholder> fields, final Map<String, String> answers) {
        final List<String> kept = new ArrayList<>();
        target.setTitle(source.getTitle());
        final TextKind titleKind = TranslatableFields.titleKind(source.getTitle());
        if (sendable(source.getTitle(), titleKind, true)) {
            final String title = checked(source.getTitle(), answers.get(titleKey(source.getId())), titleKind, true);
            if (title == null) {
                kept.add(TITLE_FIELD);
            } else {
                target.setTitle(title);
            }
        }
        for (final Placeholder field : fields) {
            final String value = source.getValues().get(field.getName());
            final TextKind kind = TranslatableFields.kindOf(field);
            if (!sendable(value, kind, false)) {
                continue;
            }
            final String translated = checked(value, answers.get(valueKey(source.getId(), field.getName())), kind,
                    false);
            if (translated == null) {
                kept.add(field.getName());
            } else {
                target.getValues().put(field.getName(), translated);
            }
        }
        link(target, source, fields);
        if (!kept.isEmpty()) {
            target.setSourceHash(null);
        }
        return kept;
    }

    /**
     * Whether a text is sent at all: it has words ({@link TranslatableFields#worthSending}), and the source itself
     * passes the checks every answer must. A source that never could (markup the page's cleaner would trim) is copied
     * as it is: sending it would only spend the allowance and leave the row offered for an update forever.
     */
    static boolean sendable(final String text, final TextKind kind, final boolean title) {
        return TranslatableFields.worthSending(text, kind) && checked(text, text, kind, title) != null;
    }

    /**
     * The translation as it may be stored, or null when it must not be: no answer, a blank one, markup that differs
     * from the source's, a structure the page checker refuses, or anything the allowlist would remove.
     */
    public static String checked(final String source, final String answer, final TextKind kind,
            final boolean title) {
        if (answer == null || answer.isBlank()) {
            return null;
        }
        if (kind == TextKind.PLAIN) {
            // A title with markup is drawn as markup, so a plain title's answer may not bring any.
            return title && PageHtml.titleHasMarkup(answer) ? null : answer.strip();
        }
        if (!MarkupShape.matches(source, answer) || HtmlCheck.structureProblem(answer) != null) {
            return null;
        }
        if (title) {
            final PageHtml.Cleaned cleaned = PageHtml.storedTitle(answer);
            return cleaned.drops().isEmpty() ? cleaned.body() : null;
        }
        final String tidied = RichTextRules.normalize(answer);
        final PageHtml.Cleaned cleaned = PageHtml.cleanNoting(tidied);
        return cleaned.drops().isEmpty() ? cleaned.body() : null;
    }

    static String hash(final String text) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, HASH_HEX);
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is always present", ex);
        }
    }
}
