package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.mail.EditableMail;
import org.paulsens.trip.model.Organization;

/**
 * The "New Account Created" note to the site's account notice address, from both places an account is made: the
 * site's create-account page and the app's sign-up ({@code AuthResource}). One editable email
 * ({@link NoticeStarters#ACCOUNT_CREATED_NOTICE_ID}, a SITE email: a new account has no organization yet), so the
 * two never drift; each place still words its own built-in note, because the page's names the site it was made on.
 */
@Slf4j
@Named("accountNotices")
@ApplicationScoped
public class AccountNotices {

    private final Supplier<MailCommands> mailSource;

    public AccountNotices() {
        this(() -> org.paulsens.trip.api.Beans.get(MailCommands.class));
    }

    /** Test seam. */
    public AccountNotices(final Supplier<MailCommands> mailSource) {
        this.mailSource = mailSource;
    }

    /**
     * The note's words for a reader of {@code locale}: the site's stored wording when one is written for them, else
     * the caller's built-in subject and body. {@code where} finishes "created a new account ..." ("in the UniteTrip
     * app", "at example.org"), already in that language.
     */
    public static EditableMail.Words createdWords(final String name, final String email, final String where,
            final Locale locale, final String builtInSubject, final String builtInBody) {
        return EditableMail.of(NoticeStarters.ACCOUNT_CREATED_NOTICE_ID, null, locale,
                Map.of("personName", blankIfNull(name), "personEmail", blankIfNull(email),
                        "createdWhere", blankIfNull(where)),
                () -> new EditableMail.Words(builtInSubject, builtInBody));
    }

    /**
     * The create-account page's send: best effort, like the app's, since an account whose notice failed is still an
     * account. The page hands in its built-in words (in the office's language, {@code text.forStaff}) and the
     * addresses it always used; nothing is sent without a recipient. Composed here, sent in the background
     * ({@code MailCommands.sendLater}): the new person's sign-up waits on nothing the office reads.
     */
    public void sendCreated(final String from, final String to, final String name, final String email,
            final String where, final String builtInSubject, final String builtInBody, final AuditActor actor) {
        if (to == null || to.isBlank()) {
            return;
        }
        try {
            final Locale locale = ReaderLanguage.ofStaffAddress(to, (Organization) null);
            final EditableMail.Words words = createdWords(name, email, where, locale, builtInSubject, builtInBody);
            mailSource.get().sendLater(from, to, null, null, words.subject(), words.body(), actor);
        } catch (final RuntimeException ex) {
            log.warn("New-account notice not sent for {}", email, ex);
        }
    }

    private static String blankIfNull(final String text) {
        return text == null ? "" : text;
    }
}
