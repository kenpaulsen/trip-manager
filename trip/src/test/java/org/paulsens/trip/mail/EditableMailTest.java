package org.paulsens.trip.mail;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TemplateKind;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * The words of a notice or a chat email ({@code docs/content-templates.md}, "Notices and chat mail"): a stored
 * wording only for a reader it is written for, the sender's built-in words otherwise, and a subject filled in as
 * plain text.
 */
public class EditableMailTest {

    private static final String BETA = FakeData.BETA_ORG_ID;
    private static final Locale ES = Language.Spanish.getLocale();
    private static final EditableMail.Words BUILT_IN = new EditableMail.Words("built-in subject", "<p>built in</p>");

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
    }

    /** A MAIL row saved straight through the DAO, in {@code orgId}'s scope (null: shared). */
    private static void mail(final String id, final String subject, final String body, final String orgId) {
        final ContentTemplate template = new ContentTemplate(id, 0, subject, "fixture", body,
                List.of(), null, null, TemplateKind.MAIL, null, null, null);
        template.setOrgId(orgId);
        Assert.assertTrue(DAO.getInstance().saveTemplate(template, 5), id);
    }

    private static EditableMail.Words words(final String id, final String orgId, final Locale locale) {
        return EditableMail.of(id, orgId, locale, Map.of("tripTitle", "Mary's <Trip>",
                "block", new MailTemplates.Raw("<ul><li>x</li></ul>")), () -> BUILT_IN);
    }

    @Test
    public void nothingStoredSendsTheBuiltInWords() {
        Assert.assertEquals(words("ed-none-" + UUID.randomUUID(), BETA, Locale.ENGLISH), BUILT_IN);
        Assert.assertEquals(words(null, null, null), BUILT_IN);
    }

    @Test
    public void theStoredWordsAreFilledInTheSubjectAsPlainTextAndTheBodyEscaped() {
        final String id = "ed-" + UUID.randomUUID();
        try {
            mail(id, "Hello {{tripTitle}}\nagain", "<p>{{tripTitle}}</p>{{block}}", null);
            final EditableMail.Words words = words(id, null, Locale.ENGLISH);
            Assert.assertEquals(words.subject(), "Hello Mary's <Trip> again", "a header, not HTML, on one line");
            Assert.assertEquals(words.body(), "<p>Mary&#39;s &lt;Trip&gt;</p><ul><li>x</li></ul>");
            Assert.assertEquals(words(id, BETA, null).subject(), "Hello Mary's <Trip> again", "no locale: English");
        } finally {
            DAO.getInstance().deleteTemplate(id);
        }
    }

    /** The shared English row is not written for a Spanish reader: their built-in words already are. */
    @Test
    public void aReaderGetsStoredWordsOnlyInTheirLanguageOrTheirOrganizationsOwn() {
        final String id = "ed-" + UUID.randomUUID();
        final String betaCopy = id + "-beta";
        try {
            mail(id, "Shared", "<p>shared</p>", null);
            Assert.assertEquals(words(id, BETA, ES), BUILT_IN);
            Assert.assertEquals(words(id, BETA, Locale.FRENCH).subject(), "Shared", "a language this build lacks");
            mail(id + "@es", "Compartida", "<p>compartida</p>", null);
            Assert.assertEquals(words(id, BETA, ES).subject(), "Compartida");
            DAO.getInstance().deleteTemplate(id + "@es");
            mail(betaCopy, "Beta", "<p>beta</p>", BETA);
            Assert.assertEquals(words(id, BETA, ES).subject(), "Beta", "the organization chose its own words");
            Assert.assertEquals(words(id, FakeData.ACME_ORG_ID, ES), BUILT_IN, "another organization's are not theirs");
        } finally {
            DAO.getInstance().deleteTemplate(betaCopy);
            DAO.getInstance().deleteTemplate(id + "@es");
            DAO.getInstance().deleteTemplate(id);
        }
    }

    @Test
    public void aRowThatIsNotAnEmailOrHasNoBodyIsNotUsed() {
        final String id = "ed-" + UUID.randomUUID();
        final String pageId = "ed-page-" + UUID.randomUUID();
        try {
            mail(id, "Blank", " ", null);
            Assert.assertEquals(words(id, null, Locale.ENGLISH), BUILT_IN, "an empty body never goes out");
            final ContentTemplate page = new ContentTemplate(pageId, 0, "Page", "fixture", "<p>page</p>",
                    List.of(), null, null, TemplateKind.STANDARD, null, null, null);
            Assert.assertTrue(DAO.getInstance().saveTemplate(page, 5));
            Assert.assertEquals(words(pageId, null, Locale.ENGLISH), BUILT_IN, "a page template is not an email");
        } finally {
            DAO.getInstance().deleteTemplate(id);
            DAO.getInstance().deleteTemplate(pageId);
        }
    }

    @Test
    public void aDomainObjectIsRefusedInTheSubject() {
        Assert.assertEquals(EditableMail.plain(null, Map.of()), "");
        Assert.assertEquals(EditableMail.plain("{{n}} {{x}}", Map.of("n", 2, "x", true)), "2 true");
        Assert.assertThrows(IllegalArgumentException.class,
                () -> EditableMail.plain("{{p}}", Map.of("p", new Person())));
        final Map<String, Object> blank = new HashMap<>();
        blank.put("gone", null);
        Assert.assertEquals(EditableMail.plain("a{{gone}}b", blank), "ab");
    }
}
