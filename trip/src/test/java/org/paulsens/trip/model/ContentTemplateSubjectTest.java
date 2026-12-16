package org.paulsens.trip.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * An email's own subject line (email plan phase 4): null on every row written before it, where the name has always
 * been the subject, so nothing is migrated and a row without one keeps its exact JSON.
 */
public class ContentTemplateSubjectTest {

    private static final ObjectMapper MAPPER = DAO.getInstance().getMapper();

    @Test
    public void theNameIsTheSubjectUntilOneIsSet() throws Exception {
        final ContentTemplate mail = new ContentTemplate("m", 1, "Welcome - {{tripTitle}}", null, "<p>Hi</p>",
                List.of(), null, "who", TemplateKind.MAIL, null, null, null);
        Assert.assertNull(mail.getSubject());
        Assert.assertEquals(mail.getSubjectLine(), "Welcome - {{tripTitle}}", "a row from before: the name");
        Assert.assertFalse(MAPPER.writeValueAsString(mail).contains("subject"), "no subject, no new JSON");

        mail.setSubject("  ");
        Assert.assertNull(mail.getSubject(), "blank is stored as none");
        Assert.assertEquals(mail.getSubjectLine(), "Welcome - {{tripTitle}}");

        mail.setSubject("You are registered for {{tripTitle}}");
        Assert.assertEquals(mail.getSubjectLine(), "You are registered for {{tripTitle}}");
        Assert.assertEquals(mail.copy().getSubject(), mail.getSubject(), "a copy keeps it");
        final String json = MAPPER.writeValueAsString(mail);
        Assert.assertTrue(json.contains("\"subject\""));
        Assert.assertEquals(MAPPER.readValue(json, ContentTemplate.class), mail, "and so does the JSON round trip");
    }

    @Test
    public void theSenderUsesTheSubjectLine() {
        final String id = "subject-" + UUID.randomUUID();
        final ContentTemplate mail = new ContentTemplate(id, 0, "Internal name", null, "<p>Hi</p>", List.of(),
                null, "who", TemplateKind.MAIL, null, null, null);
        mail.setSubject("Hello {{tripTitle}}");
        Assert.assertTrue(DAO.getInstance().saveTemplate(mail, 5));
        try {
            Assert.assertEquals(new MailCommands().renderManagedTemplateForOrg(id, null, null,
                    Map.of("tripTitle", "Rome")).subject(), "Hello Rome");
        } finally {
            DAO.getInstance().deleteTemplate(id);
        }
        Assert.assertTrue(DAO.getInstance().getTemplate(id, Cached.NO).isEmpty());
    }
}
