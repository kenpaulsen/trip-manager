package org.paulsens.trip.mail;

import java.util.Locale;
import java.util.Map;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.action.RichTextHtml;

/**
 * The template editor's preview: an email's UNSAVED subject and body, filled with the sample values of
 * {@link MailFields}, exactly as a send fills the stored ones ({@link MailCommands#substituteTokens}; the body
 * through mail's allowlist, as {@code renderManagedBodyForOrg} shows it). Nothing is wrapped around it: real mail
 * carries no logo or footer today, so neither does the preview ({@code docs/content-templates.md}, "The
 * side-by-side editor").
 *
 * <p>Java-only substitution of text an author is still typing, never EL: the text is a tenant's, and the page shows
 * the body unescaped only because {@link RichTextHtml#clean} has run on it here. {@code locale} is the language of
 * the version previewed: its sample sentences read in it whatever the editor's own language.
 */
public final class MailPreview {

    private MailPreview() {
    }

    /**
     * The subject line as a reader sees it, plain text: the page writes it escaped. A blank subject falls back to
     * the email's name, as {@code ContentTemplate.getSubjectLine()} does for the send.
     */
    public static String subject(final String emailId, final MailFields.Sample sample, final Locale locale,
            final String subject, final String name) {
        final String line = (subject == null || subject.isBlank()) ? name : subject;
        return MailCommands.substituteTokens(line, MailFields.sampleValues(emailId, sample, locale));
    }

    /** The body as a reader sees it, cleaned for the page: the one value the page writes unescaped. */
    public static String body(final String emailId, final MailFields.Sample sample, final Locale locale,
            final String body) {
        final Map<String, Object> values = MailFields.sampleValues(emailId, sample, locale);
        return RichTextHtml.clean(MailCommands.substituteTokens(body, values));
    }
}
