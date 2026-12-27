package org.paulsens.trip.util;

import java.util.Locale;
import org.paulsens.trip.model.Person;

/**
 * A person's display name, "Preferred Last", for a page, a mail or a report.
 *
 * <p>The ONE spelling. A dozen sites joined {@code getPreferredName() + " " + getLast()} by hand, and a person
 * with no last name (a lodging contact, an imported row) read "Ann null" on every one of them.
 */
public final class PersonNames {
    private PersonNames() {
    }

    /**
     * "Preferred Last", each part trimmed and a null or blank part dropped; {@code ""} for a null or nameless
     * person. Never null.
     */
    public static String display(final Person person) {
        if (person == null) {
            return "";
        }
        return (part(person.getPreferredName()) + " " + part(person.getLast())).trim();
    }

    /** {@link #display}, or {@code fallback} (an id, "Someone") when there is no person or no name to show. */
    public static String displayOr(final Person person, final String fallback) {
        final String name = display(person);
        return name.isEmpty() ? fallback : name;
    }

    /**
     * One or two letters for a face with no picture: the first letters of the first and the last word of a
     * display name, upper case ("Mary Van Dyke" is MD); {@code ""} for a null or blank name. The ONE rule: the
     * People page took the preferred and last names' letters (MV) while a person card took the words' (MD), so
     * one person wore two sets of initials. A letter is a whole code point, never half of one.
     */
    public static String initials(final String name) {
        final String[] words = name == null ? new String[0] : name.trim().split("\\s+");
        final String first = words.length == 0 ? "" : firstLetter(words[0]);
        final String last = words.length > 1 ? firstLetter(words[words.length - 1]) : "";
        return (first + last).toUpperCase(Locale.ROOT);
    }

    private static String firstLetter(final String word) {
        return word.isEmpty() ? "" : word.substring(0, word.offsetByCodePoints(0, 1));
    }

    // Trimmed HERE, not only around the join: a padded part ("Ann ", " Jones") used to read "Ann   Jones".
    private static String part(final String value) {
        return Util.orDefault(Util.trimToNull(value), "");
    }
}
