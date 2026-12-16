package org.paulsens.trip.action;

import java.util.List;
import java.util.Locale;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.TemplateKind;
import org.testng.Assert;
import org.testng.annotations.Test;

/** The side-by-side email editor's server side: the field menu, the preview and the required-field save check. */
public class TemplateMailEditorTest {
    private static final String ACME = FakeData.ACME_ORG_ID;

    private static TemplateCommands admin() {
        final TemplateCommands commands = new TemplateCommands();
        commands.setCallerSource(TestCallers::siteAdmin);
        return commands;
    }

    private static ContentTemplate mail(final String id, final String subject, final String body) {
        final ContentTemplate template = new ContentTemplate(id, 0, "Bank", null, body, List.of(), null, null,
                TemplateKind.MAIL, null, null, null);
        template.setSubject(subject);
        return template;
    }

    /** A language version and an organization's copy hold the fields of the email they copy. */
    @Test
    public void aVersionUsesItsEmailsFields() {
        final TemplateCommands commands = admin();
        final String bank = StarterTemplates.BANK_VERIFY_ID;
        Assert.assertEquals(commands.mailFieldsId(mail(bank + "@es", null, "")), bank);
        Assert.assertEquals(commands.mailFieldsId(mail(bank, null, "")), bank);
        Assert.assertNull(commands.mailFieldsId(null));
        Assert.assertFalse(commands.mailFieldGroups(mail(bank + "@hr", null, "")).isEmpty());
        Assert.assertTrue(commands.mailFieldsHaveRequired(mail(bank, null, "")));
        Assert.assertFalse(commands.mailFieldsHaveRequired(mail(StarterTemplates.PAYMENT_FAILED_ID, null, "")));
        Assert.assertEquals(commands.previewLanguageName(mail(bank + "@es", null, "")), "Español");
        Assert.assertEquals(commands.previewLanguageName(null), "English");
    }

    @Test
    public void thePreviewFillsTheUnsavedText() {
        final TemplateCommands commands = admin();
        final ContentTemplate unsaved = mail(StarterTemplates.BANK_VERIFY_ID, "Confirm for {{tripTitle}}",
                "<p>Hi {{payerName}}</p>");
        Assert.assertEquals(commands.previewSubject(unsaved, null), "Confirm for Rome and Assisi 2027");
        Assert.assertTrue(commands.previewBody(unsaved, "FULL").contains("Hi Ann Lee"));
        Assert.assertTrue(commands.previewBody(unsaved, "SPARSE").contains("Hi Ben Ortiz"));
        Assert.assertEquals(commands.previewSubject(null, null), "");
        Assert.assertEquals(commands.previewBody(null, null), "");
        Assert.assertEquals(commands.getMailSamples().size(), 2);
        Assert.assertEquals(commands.previewBlankNote(unsaved, "FULL"), "");
        Assert.assertTrue(commands.previewBlankNote(unsaved, "SPARSE").contains("Date to confirm by"));
        Assert.assertEquals(commands.previewBlankNote(null, "SPARSE"), "");
    }

    /**
     * The bank email without its confirm link is refused, as an organization's copy or a language version of it is;
     * with the link the same email saves. An id MailFields does not declare is never checked.
     */
    @Test
    public void anEmailMissingARequiredFieldIsRefused() {
        final TemplateCommands commands = admin();
        final String undeclared = "tme-not-an-email-the-site-sends";
        Assert.assertTrue(commands.saveTemplate(mail(undeclared, "Confirm", "<p>Please confirm.</p>")));
        Assert.assertTrue(commands.deleteTemplate(undeclared));

        final String bank = StarterTemplates.BANK_VERIFY_ID;
        final String link = "<p><a href=\"{{verifyUrl}}\">Confirm my bank account</a></p>";
        // A language version needs its email stored; this test removes the email only if it added it.
        final boolean added = commands.editableTemplate(bank) == null;
        if (added) {
            Assert.assertTrue(commands.saveTemplate(mail(bank, "Confirm", link)));
        }
        // A refused save writes nothing, so the stored email (a starter, or the one just added) needs no restore.
        final ContentTemplate base = commands.editableTemplate(bank);
        base.setSubject("Confirm");
        base.setBody("<p>Please confirm.</p>");
        Assert.assertFalse(commands.saveTemplate(base), "the confirm link is required");
        // The Croatian version is a starter since 2026-12-16 (StarterTranslations), so it is edited in place, and
        // its own words are put back afterwards; one this test had to add is removed instead.
        final String version = bank + "@hr";
        final ContentTemplate stored = commands.editableTemplate(version);
        try {
            final ContentTemplate draft = (stored != null) ? commands.editableTemplate(version)
                    : mail(version, "Potvrda", "<p>Molimo potvrdite.</p>");
            draft.setSubject("Potvrda");
            draft.setBody("<p>Molimo potvrdite.</p>");
            Assert.assertFalse(commands.saveTemplate(draft), "a version holds the same required fields");
            draft.setSubject("{{verifyUrl}}");
            Assert.assertTrue(commands.saveTemplate(draft), "the subject line counts too");
        } finally {
            if (stored == null) {
                commands.deleteTemplate(version);
            } else {
                final ContentTemplate back = commands.editableTemplate(version);
                back.setSubject(stored.getSubject());
                back.setBody(stored.getBody());
                Assert.assertTrue(commands.saveTemplate(back), "the starter's own words are restored");
            }
            if (added) {
                commands.deleteTemplate(bank);
            }
        }
    }

    /** An organization's copy of the bank email, and a language version of that copy, keep its required link. */
    @Test
    public void anOrganizationsCopyKeepsTheRequiredLink() {
        final TemplateCommands commands = admin();
        final String bank = StarterTemplates.BANK_VERIFY_ID;
        final String link = "<p><a href=\"{{verifyUrl}}\">Confirm my bank account</a></p>";
        final boolean added = commands.editableTemplate(bank) == null;
        if (added) {
            Assert.assertTrue(commands.saveTemplate(mail(bank, "Confirm", link)));
        }
        final String copyId = commands.customize(bank, ACME);
        try {
            Assert.assertFalse(copyId.isEmpty(), "the copy was made");
            final ContentTemplate copy = commands.editableTemplate(copyId);
            Assert.assertEquals(commands.mailFieldsId(copy), bank, "the copy holds the bank email's fields");
            final ContentTemplate version = mail(copyId + "@es", null, "");
            version.setOrgId(ACME);
            Assert.assertEquals(commands.mailFieldsId(version), bank, "and so does a language version of it");

            copy.setBody("<p>Please confirm.</p>");
            Assert.assertFalse(commands.saveTemplate(copy), "the copy cannot drop the link");
            copy.setBody(link);
            Assert.assertTrue(commands.saveTemplate(copy), "with the link it saves");
        } finally {
            commands.revertToSiteDefault(copyId, ACME);
            if (added) {
                commands.deleteTemplate(bank);
            }
        }
    }

    /** A language version's preview is filled the way its readers get it: Spanish samples for the Spanish one. */
    @Test
    public void aVersionPreviewsInItsOwnLanguage() {
        final TemplateCommands commands = admin();
        final String bank = StarterTemplates.BANK_VERIFY_ID;
        final ContentTemplate spanish = mail(bank + "@es", "Confirma {{tripTitle}}", "<p>{{verifyByNote}}</p>");
        final ContentTemplate english = mail(bank, "Confirm {{tripTitle}}", "<p>{{verifyByNote}}</p>");
        Assert.assertEquals(commands.previewSubject(spanish, null), "Confirma Roma y Asís 2027", "no request bound");
        // A real request carries the editor's own language: a Croatian editor still sees each version's readers.
        final Locale croatian = Locale.forLanguageTag("hr");
        Assert.assertEquals(TenancyFixtures.onSite(null, croatian, () -> commands.previewSubject(spanish, null)),
                "Confirma Roma y Asís 2027");
        Assert.assertTrue(TenancyFixtures.onSite(null, croatian, () -> commands.previewBody(spanish, null))
                .contains("Confírmalo antes del 9 de abril."), "a note sample in the version's language");
        Assert.assertEquals(TenancyFixtures.onSite(null, croatian, () -> commands.previewSubject(english, null)),
                "Confirm Rome and Assisi 2027", "the email's own row reads English");
        Assert.assertTrue(TenancyFixtures.onSite(null, croatian, () -> commands.previewBody(english, null))
                .contains("Please confirm by April 9."));
    }
}
