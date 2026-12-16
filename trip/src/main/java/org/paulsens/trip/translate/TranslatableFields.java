package org.paulsens.trip.translate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.paulsens.trip.content.PageHtml;
import org.paulsens.trip.content.ProgrammaticTypes;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Placeholder;

/**
 * Which parts of a page section a translation sends, decided by rule and never by the engine (plan, 2026-12-15):
 * the title, and the values of the template's translatable prompts ({@link Placeholder#isTranslatable}), less
 * any TEXT prompt the template only ever writes into a markup attribute, and less any value that has no words.
 * Everything else (pictures, links, people, choices, numbers, lengths, addresses) is copied exactly.
 */
public final class TranslatableFields {

    /** The attributes whose values are words a reader meets; a token written into any other one is markup. */
    static final Set<String> WORD_ATTRIBUTES = Set.of("alt", "title", "aria-label", "placeholder");

    private static final Pattern URL = Pattern.compile("(?i)(https?://|www\\.|mailto:|tel:|/|#)\\S*");
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern ATTRIBUTE_BEFORE = Pattern.compile(
            "([A-Za-z_:][-A-Za-z0-9_:.]*)\\s*=\\s*[\"']?[^\"'<>]*$");

    private TranslatableFields() {
    }

    /** The prompts whose values are translated, in the template's order; none for a template that is gone. */
    public static List<Placeholder> of(final ContentTemplate template) {
        final List<Placeholder> fields = new ArrayList<>();
        if (template == null) {
            return fields;
        }
        final String body = template.getBody();
        for (final Placeholder ph : ProgrammaticTypes.placeholdersOf(template)) {
            if (ph.isTranslatable() && (Boolean.TRUE.equals(ph.getTranslate()) || readByReaders(body, ph.getName()))) {
                fields.add(ph);
            }
        }
        return fields;
    }

    /** How a prompt's value is sent: rich text as HTML, everything else as words. */
    public static TextKind kindOf(final Placeholder field) {
        return field.getType() == Placeholder.Type.RICH_TEXT ? TextKind.HTML : TextKind.PLAIN;
    }

    /**
     * Whether the body shows the token where a reader reads it: anywhere outside a tag, or inside one of the
     * {@link #WORD_ATTRIBUTES}. A body that never names the token (a programmatic type's properties, a blank body)
     * leaves the decision to the prompt.
     */
    static boolean readByReaders(final String body, final String name) {
        if (body == null || name == null || name.isEmpty()) {
            return true;
        }
        final String token = "{{" + name + "}}";
        int at = body.indexOf(token);
        if (at < 0) {
            return true;
        }
        while (at >= 0) {
            if (!insideMarkup(body, at)) {
                return true;
            }
            at = body.indexOf(token, at + token.length());
        }
        return false;
    }

    /** Whether the position sits inside a tag, in an attribute that is not one of the words ones. */
    private static boolean insideMarkup(final String body, final int at) {
        final int open = body.lastIndexOf('<', at);
        if (open < 0 || body.lastIndexOf('>', at) > open) {
            return false;
        }
        final Matcher attribute = ATTRIBUTE_BEFORE.matcher(body.substring(open, at));
        return !attribute.find() || !WORD_ATTRIBUTES.contains(attribute.group(1).toLowerCase(Locale.ROOT));
    }

    /**
     * Whether a value has words worth sending: some letter, and not only a web address, an email address or a CSS
     * length. For HTML the words are the text between the tags.
     */
    public static boolean worthSending(final String value, final TextKind kind) {
        if (value == null || value.isBlank()) {
            return false;
        }
        final String words = (kind == TextKind.HTML ? Jsoup.parseBodyFragment(value).text() : value).trim();
        if (words.codePoints().noneMatch(Character::isLetter)) {
            return false;
        }
        return !URL.matcher(words).matches() && !EMAIL.matcher(words).matches() && !Placeholder.isLength(words);
    }

    /** How a section's title is sent: as HTML when it carries markup (it is then cleaned like one), else words. */
    public static TextKind titleKind(final String title) {
        return PageHtml.titleHasMarkup(title) ? TextKind.HTML : TextKind.PLAIN;
    }
}
