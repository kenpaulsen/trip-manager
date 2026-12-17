package org.paulsens.trip.action;

import java.util.Locale;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.mail.EditableMail;
import org.paulsens.trip.model.Language;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/** The "New Account Created" note both sign-ups send ({@code docs/content-templates.md}, "Notices and chat mail"). */
public class AccountNoticesTest {

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
    }

    @Test
    public void theSitesWordsFinishWithWhereTheAccountWasMade() {
        Assert.assertTrue(DAO.getInstance().getTemplate(NoticeStarters.ACCOUNT_CREATED_NOTICE_ID,
                Cached.NO).isPresent(), "local mode seeds the starter");
        final EditableMail.Words words = AccountNotices.createdWords("Ann Lee", "ann@example.org",
                "at example.org", Locale.ENGLISH, "built-in subject", "built-in body");
        Assert.assertEquals(words.subject(), "New Account Created");
        Assert.assertEquals(words.body(), "Ann Lee (ann@example.org) created a new account at example.org.");
        // A Spanish office reads the Spanish version the owner approved (2026-12-17), not the built-in words.
        final EditableMail.Words spanish = AccountNotices.createdWords("Ann Lee", "ann@example.org",
                "en example.org", Language.Spanish.getLocale(), "built-in subject", "built-in body");
        Assert.assertEquals(spanish, new EditableMail.Words("Nueva cuenta creada",
                "Ann Lee (ann@example.org) creó una cuenta nueva en example.org."));
    }

    @Test
    public void thePageSendsTheNoteToTheAccountNoticeAddress() {
        final MailCommands mail = Mockito.mock(MailCommands.class);
        new AccountNotices(() -> mail).sendCreated("site@example.org", "office@example.org", "Ann Lee",
                "ann@example.org", "at example.org", "built-in subject", "built-in body", AuditActor.system());
        Mockito.verify(mail).sendLater(ArgumentMatchers.eq("site@example.org"),
                ArgumentMatchers.eq("office@example.org"),
                ArgumentMatchers.isNull(), ArgumentMatchers.isNull(), ArgumentMatchers.eq("New Account Created"),
                ArgumentMatchers.eq("Ann Lee (ann@example.org) created a new account at example.org."),
                ArgumentMatchers.any());
    }

    @Test
    public void noRecipientSendsNothingAndAFailureIsSwallowed() {
        final MailCommands mail = Mockito.mock(MailCommands.class);
        final AccountNotices notices = new AccountNotices(() -> mail);
        notices.sendCreated("site@example.org", null, "Ann Lee", "a@example.org", "", "s", "b", null);
        notices.sendCreated("site@example.org", " ", "Ann Lee", "a@example.org", "", "s", "b", null);
        Mockito.verifyNoInteractions(mail);
        Mockito.doThrow(new IllegalStateException("SES down")).when(mail).sendLater(ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
        notices.sendCreated("site@example.org", "office@example.org", "Ann Lee", "a@example.org", "", "s", "b", null);
        Assert.assertNotNull(new AccountNotices(), "the container's constructor");
    }
}
