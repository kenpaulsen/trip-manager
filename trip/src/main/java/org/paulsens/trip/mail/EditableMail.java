package org.paulsens.trip.mail;

import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.action.TemplateCommands;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.content.PageVersions;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.TemplateKind;
import org.paulsens.trip.util.Util;

/**
 * The words of an email the code used to write alone: the office notices and the chat's mail
 * ({@code docs/content-templates.md}, "Notices and chat mail"). Each is now a MAIL template an administrator may
 * reword, and each sender still holds its own built-in words, which are what goes out until a template is stored.
 *
 * <p>A stored wording is used for a reader only when it is written for them: in their language (English, or a
 * language version of the email), or an organization's own copy, whose words that organization chose. The shared
 * English starter is NOT used for a Spanish or Croatian reader: the built-in words are already in their language,
 * so installing the starters (which hold today's words) changes no reader's mail until someone edits one.
 *
 * <p>The subject is filled in as plain text, unlike {@link MailCommands#renderManagedTemplateForOrg}: a subject is
 * a header, not HTML, so an apostrophe in a trip's name must reach the inbox as itself, as these senders always
 * wrote it. The body follows the {@link MailTemplates} contract (a String escaped, a {@link MailTemplates.Raw}
 * verbatim). Callable from any thread: background senders have no request, and the organization comes from the
 * entity mailed about.
 */
@Slf4j
public final class EditableMail {

    /** One email's words: the subject line (plain text) and the body (HTML). */
    public record Words(String subject, String body) {
    }

    private static final TemplateCommands TEMPLATES = new TemplateCommands();

    private EditableMail() {
    }

    /**
     * The words of {@code emailId} for a reader of {@code locale} on behalf of {@code orgId} (null for the site):
     * the stored wording written for that reader, filled with {@code values}; otherwise {@code builtIn}'s.
     */
    public static Words of(final String emailId, final String orgId, final Locale locale,
            final Map<String, Object> values, final Supplier<Words> builtIn) {
        final ContentTemplate stored = storedFor(emailId, orgId, locale);
        if (stored == null) {
            return builtIn.get();
        }
        return new Words(plain(stored.getSubjectLine(), values),
                MailCommands.substituteTokens(stored.getBody(), values));
    }

    /** The stored wording a reader of {@code locale} gets, or null when the built-in words are theirs. */
    static ContentTemplate storedFor(final String emailId, final String orgId, final Locale locale) {
        final ContentTemplate template;
        try {
            template = TEMPLATES.resolveForOrg(emailId, Util.trimToNull(orgId), locale);
        } catch (final RuntimeException ex) {
            // A store that cannot be read must not cost the reader the mail: the built-in words still go.
            log.warn("Could not read the wording of '{}'; sending the built-in words", emailId, ex);
            return null;
        }
        if (template == null || template.getKind() != TemplateKind.MAIL || template.getBody() == null
                || template.getBody().isBlank()) {
            return null;
        }
        return writtenFor(template, locale) ? template : null;
    }

    /** Whether a reader of {@code locale} should read {@code template}'s words (the class comment says why). */
    private static boolean writtenFor(final ContentTemplate template, final Locale locale) {
        final Language reader = (locale == null) ? null : Language.forTag(locale.getLanguage()).orElse(null);
        if (reader == null || reader == Language.English || template.isOrgOwned()) {
            return true;
        }
        return PageVersions.languageOf(template.getId()).map(reader::equals).orElse(false);
    }

    /**
     * A subject line with its fields filled in as plain text, on one line: a line break in a value (or in the
     * stored subject) would end the header.
     */
    static String plain(final String subject, final Map<String, Object> values) {
        String line = (subject == null) ? "" : subject;
        for (final Map.Entry<String, Object> entry : values.entrySet()) {
            line = line.replace("{{" + entry.getKey() + "}}", textOf(entry.getValue()));
        }
        return line.replaceAll("[\\r\\n]+", " ").strip();
    }

    private static String textOf(final Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String || value instanceof MailTemplates.Raw || value instanceof Number
                || value instanceof Boolean) {
            return value.toString();
        }
        // The MailTemplates rule: binding a domain object is a programming error and must be loud.
        throw new IllegalArgumentException("Mail field values must be String/Raw/Number/Boolean, got: "
                + value.getClass().getName());
    }
}
