package org.paulsens.trip.content;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Language;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Each notice starter holds exactly the words its sender writes when nothing is stored ({@code mail/EditableMail}),
 * in every language: the same bundle sentence with each argument written as the field that carries it. So
 * installing the starters, or a Spanish version once it is reviewed, changes nothing anyone reads.
 */
public class NoticeStartersTest {

    private static final Locale EN = Locale.ENGLISH;

    /** The starter (English) or its version in {@code locale}'s language: {subject, body}. */
    private static String[] wordsIn(final String id, final Locale locale) {
        if (EN.equals(locale)) {
            final ContentTemplate starter = NoticeStarters.all().stream().filter(t -> t.getId().equals(id))
                    .findFirst().orElseThrow();
            return new String[] {starter.getSubjectLine(), starter.getBody()};
        }
        final StarterTranslations.Version version =
                StarterTranslations.of(id, Language.forTag(locale.getLanguage()).orElseThrow());
        Assert.assertNotNull(version, id + " in " + locale);
        return new String[] {version.subject(), version.body()};
    }

    private static List<Locale> languages() {
        return List.of(EN, Language.Spanish.getLocale(), Language.Croatian.getLocale());
    }

    private static String t(final Locale locale, final String key, final Object... args) {
        return Text.forLocale(locale, key, args);
    }

    @Test
    public void theOfficeNoticesAreTheirSendersSentences() {
        for (final Locale l : languages()) {
            String[] w = wordsIn(NoticeStarters.ACCOUNT_CREATED_NOTICE_ID, l);
            Assert.assertEquals(w[0], t(l, "mail.account.createdSubject"));
            Assert.assertEquals(w[1], t(l, "mail.account.createdInApp", "{{personName}}", "{{personEmail}}")
                    .replace(t(l, "mail.account.whereApp"), "{{createdWhere}}"), l.toString());

            w = wordsIn(NoticeStarters.NEW_REGISTRATION_NOTICE_ID, l);
            Assert.assertEquals(w[0], t(l, "mail.reg.notify.subject", "{{tripTitle}}"));
            Assert.assertEquals(w[1], t(l, "mail.reg.notify.summary", "{{tripTitle}}") + "\n{{travelerLines}}");

            w = wordsIn(NoticeStarters.REGISTRATION_REMOVED_NOTICE_ID, l);
            Assert.assertEquals(w[0], t(l, "mail.reg.cancelled.subject", "{{tripTitle}}"));
            Assert.assertEquals(w[1], t(l, "mail.reg.cancelled.body", "{{travelerName}}", "{{tripTitle}}"));

            w = wordsIn(NoticeStarters.EXPENSE_REPORT_ID, l);
            Assert.assertEquals(w[0].replace("{{submittedByNote}}", "(X)"),
                    t(l, "mail.expenseReport.subjectBy", "{{tripTitle}}", "X"));
            Assert.assertEquals(w[1], "<p>" + t(l, "mail.expenseReport.submittedDates", "{{submittedBy}}",
                    "{{tripTitle}}", "D").replace(" (D)", "{{tripDatesNote}}")
                    + "</p>{{totalsBlock}}{{instructionsBlock}}<p>{{attachmentNote}}</p>");

            w = wordsIn(NoticeStarters.CONTENT_REPORT_ID, l);
            Assert.assertEquals(w[0], t(l, "mail.moderation.subject", "{{tripTitle}}"));
            Assert.assertEquals(w[1], "<p>" + t(l, "mail.moderation.intro") + "</p>{{reportTable}}<p>"
                    + t(l, "mail.moderation.howToAct") + "</p>");

            w = wordsIn(NoticeStarters.STORE_ORDER_NOTICE_ID, l);
            Assert.assertEquals(w[0], t(l, "mail.store.staffSubject", "{{orderNumber}}", "{{sellerName}}"));
            Assert.assertEquals(w[1], "<p>" + t(l, "mail.store.staffIntro", "{{buyerName}}", "{{buyerEmail}}",
                    "{{orderNumber}}", "{{totalPaid}}") + "</p>{{itemsBlock}}{{pickupNote}}<p>"
                    + t(l, "mail.store.staffLink", "{{ordersUrl}}") + "</p>");

            w = wordsIn(NoticeStarters.ACCOUNT_DELETED_NOTICE_ID, l);
            Assert.assertEquals(w[0], t(l, "mail.accountDeleted.subject", "{{personName}}", "{{personEmail}}"));
            // The one space before the organization's sentence stays in the wording: an empty field leaves it
            // before the paragraph's end, where HTML shows nothing.
            Assert.assertEquals(w[1], "<p>" + t(l, "mail.accountDeleted.intro", "{{personName}}", "{{personEmail}}",
                    "{{personId}}", "{{deletedOn}}") + " {{coversOrgNote}}</p>{{dependentsNote}}{{historyBlock}}<p>"
                    + t(l, "mail.accountDeleted.closing") + "</p>");
        }
    }

    @Test
    public void theChatEmailsAreTheirSendersTemplates() throws IOException {
        for (final Locale l : languages()) {
            for (final String[] pair : List.of(new String[] {NoticeStarters.CHAT_MENTION_ID, "chat-mention"},
                    new String[] {NoticeStarters.CHAT_PHOTO_ID, "photo-comment"},
                    new String[] {NoticeStarters.CHAT_DIGEST_ID, "chat-digest"})) {
                final String[] w = wordsIn(pair[0], l);
                Assert.assertEquals(w[0], "{{subjectLine}}");
                Assert.assertEquals(w[1], builtIn(pair[1]).replaceAll("#\\{(\\w+)}", "{{$1}}"), pair[0]);
            }
        }
        // The mention email stands for the reply and photo-mention templates too: the same shape, word for word.
        Assert.assertEquals(builtIn("chat-reply"), builtIn("chat-mention"));
        Assert.assertEquals(builtIn("photo-mention"), builtIn("photo-comment"));
        Assert.assertEquals(builtIn("photo-comment"), builtIn("chat-mention"));
    }

    @Test
    public void everyNoticeIsAStarterAndItsVersionsAreInstalled() {
        Assert.assertEquals(NoticeStarters.all().stream().map(ContentTemplate::getId).toList(), NoticeStarters.IDS);
        Assert.assertTrue(StarterTemplates.IDS.containsAll(NoticeStarters.IDS));
        Assert.assertTrue(StarterTranslations.AWAITING_REVIEW.stream().noneMatch(NoticeStarters.IDS::contains));
        for (final String id : NoticeStarters.IDS) {
            for (final Language language : List.of(Language.Spanish, Language.Croatian)) {
                Assert.assertTrue(StarterTemplates.IDS.contains(PageVersions.keyFor(id, language)),
                        "approved 2026-12-17, so installed: " + id);
            }
        }
    }

    private static String builtIn(final String name) throws IOException {
        try (InputStream in = NoticeStartersTest.class.getClassLoader()
                .getResourceAsStream("mailTemplates/" + name + ".tpl")) {
            Assert.assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
