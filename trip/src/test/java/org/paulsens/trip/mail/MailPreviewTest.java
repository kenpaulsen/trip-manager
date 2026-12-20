package org.paulsens.trip.mail;

import java.util.Locale;
import org.paulsens.trip.content.StarterTemplates;
import org.testng.Assert;
import org.testng.annotations.Test;

public class MailPreviewTest {

    private static final String RECEIVED = StarterTemplates.REGISTRATION_RECEIVED_ID;
    private static final MailFields.Sample FULL = MailFields.Sample.FULL;
    private static final Locale EN = Locale.ENGLISH;

    @Test
    public void theSubjectIsFilledAndFallsBackToTheName() {
        Assert.assertEquals(MailPreview.subject(RECEIVED, FULL, EN, "Got it - {{tripTitle}}", "Name"),
                "Got it - Rome and Assisi 2027");
        Assert.assertEquals(MailPreview.subject(RECEIVED, FULL, EN, " ", "Received {{tripTitle}}"),
                "Received Rome and Assisi 2027", "a blank subject is the name, as the send reads it");
        Assert.assertEquals(MailPreview.subject(RECEIVED, FULL, EN, "Hi {{unknown}}", null), "Hi {{unknown}}",
                "a field the email does not have is shown as typed, as the send leaves it");
    }

    /** Plain text is escaped as the send escapes it; a sender-built block is written in verbatim. */
    @Test
    public void theBodyFollowsTheSendsValueRules() {
        final String body = MailPreview.body(RECEIVED, FULL, EN, "<p>{{tripTitle}}</p>{{travelersBlock}}");
        Assert.assertTrue(body.contains("<p>Rome and Assisi 2027</p>"), body);
        Assert.assertTrue(body.contains("<li>Ann Lee</li>"), body);
    }

    /** The one value the page writes unescaped is cleaned here, whatever was typed. */
    @Test
    public void theBodyIsCleanedForThePage() {
        final String body = MailPreview.body(RECEIVED, FULL, EN, "<p onclick=\"x()\">Hi</p><script>alert(1)</script>");
        Assert.assertFalse(body.contains("onclick"), body);
        Assert.assertFalse(body.contains("<script"), body);
        Assert.assertTrue(body.contains("Hi"), body);
        Assert.assertEquals(MailPreview.body(RECEIVED, FULL, EN, null), "");
    }

    /** The sparse reader gets their own name and a blank optional field, so the author sees the email without it. */
    @Test
    public void theSparseReaderGetsTheirNameAndBlankOptionalFields() {
        final String id = StarterTemplates.PAYMENT_CONFIRMATION_ID;
        final String body = MailPreview.body(id, MailFields.Sample.SPARSE, EN, "<p>{{payerName}}:{{feeNote}}.</p>");
        Assert.assertTrue(body.contains("Ben Ortiz:."), body);
        Assert.assertTrue(MailPreview.body(id, FULL, EN, "<p>{{feeNote}}</p>").length() > "<p></p>".length());
    }
}
