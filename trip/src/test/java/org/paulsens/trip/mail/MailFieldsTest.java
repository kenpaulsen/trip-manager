package org.paulsens.trip.mail;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentTemplate;
import org.testng.Assert;
import org.testng.annotations.Test;

public class MailFieldsTest {

    private static final Pattern TOKEN = Pattern.compile("\\{\\{(\\w+)}}");

    /**
     * Every field a starter email holds is declared, so its "Insert field" menu offers everything the sender fills
     * and the preview leaves no {@code {{field}}} unfilled.
     */
    @Test
    public void everyStarterEmailDeclaresEveryFieldItHolds() {
        for (final ContentTemplate starter : StarterTemplates.all()) {
            final List<MailFields.Field> declared = MailFields.of(starter.getId());
            if (declared.isEmpty()) {
                continue;
            }
            final String text = starter.getSubjectLine() + starter.getBody();
            for (final String name : tokensIn(text)) {
                Assert.assertTrue(declared.stream().anyMatch(f -> f.getName().equals(name)),
                        starter.getId() + " holds {{" + name + "}} but MailFields does not declare it");
            }
            declared.forEach(f -> Assert.assertTrue(text.contains(f.getMarkup()),
                    starter.getId() + " declares " + f.getName() + " but the starter never holds it"));
        }
    }

    @Test
    public void everyFieldHasWordsInEveryLanguage() {
        for (final String id : List.of(StarterTemplates.BANK_VERIFY_ID, StarterTemplates.PAYMENT_CONFIRMATION_ID,
                StarterTemplates.CHECKOUT_CONFIRMATION_ID, StarterTemplates.STORE_ORDER_CONFIRMATION_ID,
                StarterTemplates.REGISTRATION_RECEIVED_ID, StarterTemplates.REGISTRATION_APPROVED_ID,
                StarterTemplates.PAYMENT_FAILED_ID, StarterTemplates.ORG_INVITE_ID,
                StarterTemplates.SUPPORT_REQUEST_ID, NoticeStarters.ACCOUNT_CREATED_NOTICE_ID,
                NoticeStarters.NEW_REGISTRATION_NOTICE_ID, NoticeStarters.REGISTRATION_REMOVED_NOTICE_ID,
                NoticeStarters.EXPENSE_REPORT_ID, NoticeStarters.CHAT_MENTION_ID, NoticeStarters.CHAT_PHOTO_ID,
                NoticeStarters.CHAT_DIGEST_ID, NoticeStarters.CONTENT_REPORT_ID, NoticeStarters.STORE_ORDER_NOTICE_ID,
                NoticeStarters.ACCOUNT_DELETED_NOTICE_ID)) {
            for (final MailFields.Field field : MailFields.of(id)) {
                Assert.assertTrue(Text.has("mail.fields.name." + field.getName()), field.getName());
                Assert.assertFalse(field.getLabel().startsWith("mail.fields"), field.getName());
                Assert.assertFalse(field.getSample().startsWith("mail.fields"), field.getName());
                Assert.assertFalse(field.getGroup().getLabel().startsWith("mail.fields"), field.getName());
                Assert.assertTrue(field.getHelp().contains(field.getMarkup()), field.getName());
            }
        }
    }

    @Test
    public void theMenuGroupsFieldsAndLeavesEmptyGroupsOut() {
        final List<MailFields.FieldGroup> groups = MailFields.groupsOf(StarterTemplates.ORG_INVITE_ID);
        Assert.assertFalse(groups.isEmpty());
        groups.forEach(group -> Assert.assertFalse(group.getFields().isEmpty()));
        groups.forEach(group -> Assert.assertFalse(group.getLabel().isBlank(), "each group is named on screen"));
        Assert.assertTrue(groups.stream().flatMap(g -> g.getFields().stream())
                .anyMatch(f -> f.getName().equals("createAccountUrl") && f.isRequired()));
        Assert.assertTrue(MailFields.groupsOf("no-such-email").isEmpty());
        Assert.assertTrue(MailFields.of(null).isEmpty());
    }

    /** The bank email without its confirm link would ask for something nobody could do. */
    @Test
    public void aRequiredLinkIsMissingUntilTheSubjectOrBodyHoldsIt() {
        final String id = StarterTemplates.BANK_VERIFY_ID;
        final List<MailFields.Field> missing = MailFields.missingRequired(id, "Confirm", "<p>Hello</p>");
        Assert.assertEquals(missing.size(), 1);
        Assert.assertEquals(missing.get(0).getName(), "verifyUrl");
        Assert.assertEquals(missing.get(0).getMarkup(), "{{verifyUrl}}");
        Assert.assertTrue(MailFields.missingRequired(id, null, "<a href=\"{{verifyUrl}}\">Go</a>").isEmpty());
        Assert.assertTrue(MailFields.missingRequired(id, "{{verifyUrl}}", null).isEmpty());
        Assert.assertTrue(MailFields.missingRequired(StarterTemplates.PAYMENT_CONFIRMATION_ID, null, null).isEmpty(),
                "an email with no required field is never refused");
    }

    @Test
    public void samplesFollowTheSendersValueContract() {
        final Map<String, Object> values = MailFields.sampleValues(StarterTemplates.REGISTRATION_RECEIVED_ID,
                MailFields.Sample.FULL, Locale.ENGLISH);
        Assert.assertTrue(values.get("travelersBlock") instanceof MailTemplates.Raw, "a block is markup");
        Assert.assertTrue(values.get("tripTitle") instanceof String, "plain text is escaped by the send");
        Assert.assertTrue(MailFields.sampleValues("no-such-email", MailFields.Sample.SPARSE, Locale.ENGLISH).isEmpty());
    }

    @Test
    public void theSampleReadersDifferOnlyInNamesAndOptionalFields() {
        final String id = StarterTemplates.CHECKOUT_CONFIRMATION_ID;
        final Map<String, Object> full = MailFields.sampleValues(id, MailFields.Sample.FULL, Locale.ENGLISH);
        final Map<String, Object> sparse = MailFields.sampleValues(id, MailFields.Sample.SPARSE, Locale.ENGLISH);
        Assert.assertEquals(full.get("payerName"), "Ann Lee");
        Assert.assertEquals(sparse.get("payerName"), "Ben Ortiz");
        Assert.assertEquals(sparse.get("statusNote"), "");
        Assert.assertFalse(((String) full.get("statusNote")).isEmpty());
        Assert.assertEquals(sparse.get("tripTitle"), full.get("tripTitle"));
        Assert.assertTrue(MailFields.blankFor(id, MailFields.Sample.FULL).isEmpty());
        Assert.assertTrue(MailFields.blankFor(id, MailFields.Sample.SPARSE).stream()
                .allMatch(MailFields.Field::isOptional));
        Assert.assertEquals(MailFields.Sample.of("SPARSE"), MailFields.Sample.SPARSE);
        Assert.assertEquals(MailFields.Sample.of(null), MailFields.Sample.FULL);
        Assert.assertEquals(MailFields.Sample.of("ANYTHING"), MailFields.Sample.FULL);
        Assert.assertTrue(MailFields.Sample.SPARSE.getLabel().contains("Ben Ortiz"));
    }

    /** {@code {{name}}} occurrences, the shape the senders substitute. */
    private static List<String> tokensIn(final String text) {
        return TOKEN.matcher(text).results().map(m -> m.group(1)).distinct().toList();
    }
}
