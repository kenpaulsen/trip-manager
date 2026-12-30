package org.paulsens.trip.action;

import java.util.Locale;
import org.paulsens.trip.i18n.Text;

/**
 * What each privilege lets its holder do, in one line, in the reader's language. The words live in the message
 * bundles ({@code feedback.privDesc.<base>}), so the People page, the allow-list and the trip editor's role list
 * all show the same sentence in the reader's own language; they were English literals in
 * {@code PrivilegeCommands} until 2026-12, shown as hover text a phone never displays.
 *
 * <p>Every description is a verb phrase ("Edit the trip: ..."): {@code TripUtilCommands.notAllowedMessage}
 * completes "It needs permission to ..." with one.
 */
final class PrivilegeText {

    private static final String PREFIX = "feedback.privDesc.";
    /** A base that is both site-wide and org-scoped (audit, lodging) says something wider site-wide. */
    private static final String SITE_PREFIX = "feedback.privDescSite.";

    private PrivilegeText() {
    }

    /** The description of a base as an organization or a trip grants it, or "" for a name with none. */
    static String description(final String base) {
        final String key = keyOf(PREFIX, base);
        return key == null ? "" : Text.get(key);
    }

    /**
     * The English description, whoever asks: what a new privilege row is stamped with. A stored row is read by
     * site administrators in the raw editor and by scripts, never by the people the pages serve.
     */
    static String stamped(final String base) {
        final String key = keyOf(PREFIX, base);
        return key == null ? "" : Text.forLocale(Locale.ENGLISH, key);
    }

    /** {@link #stamped} for a row held SITE-WIDE: the base's wider wording when it has one. */
    static String stampedSiteWide(final String base) {
        final String key = keyOf(SITE_PREFIX, base);
        return key == null ? stamped(base) : Text.forLocale(Locale.ENGLISH, key);
    }

    private static String keyOf(final String prefix, final String base) {
        if (base == null || base.isBlank()) {
            return null;
        }
        final String key = prefix + base.trim();
        return Text.has(key) ? key : null;
    }
}
