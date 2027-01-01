package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.media.UploadRateLimiter;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatSettings;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * "Report this": a member's report is mailed to the configured recipient and refused for content the
 * reporter cannot see. The trail record is exercised for real (fake audit sink), the mail is captured.
 */
public class ModerationCommandsTest {

    private final String tripId = "mod-" + RandomData.genAlpha(8);
    private Person author;
    private Person reporter;
    private ChatCommands chat;
    private MailCommands mail;
    private PhotoChatCommands photoChat;
    private ModerationCommands moderation;
    private UploadRateLimiter limiter;

    @BeforeMethod
    public void setUp() throws IOException {
        DAO.getInstance();
        author = saved("Author");
        reporter = saved("Reporter");
        final Trip trip = Trip.builder()
                .id(tripId)
                .title("Moderation test trip")
                .openToPublic(false)
                .startDate(LocalDateTime.now())
                .endDate(LocalDateTime.now().plusDays(7))
                .people(new ArrayList<>(List.of(author.getId(), reporter.getId())))
                .build();
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(trip)));
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        mail = Mockito.mock(MailCommands.class);
        photoChat = Mockito.mock(PhotoChatCommands.class);
        limiter = new UploadRateLimiter(2, 3600);
        moderation = new ModerationCommands(new ConfigCommands(), () -> mail,
                () -> new MailAddressCommands(new ConfigCommands()), () -> chat, () -> photoChat, limiter);
    }

    @Test
    public void aMemberReportsAMessageAndTheRecipientIsMailed() {
        final ChatMessage message = sent("something awful");
        final ModerationCommands.ReportOutcome outcome = moderation.report(
                ModerationCommands.ReportTarget.message(tripId, message.getId()), "Harassment", callerFor(reporter));

        Assert.assertTrue(outcome.ok(), outcome.message());
        final ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> bcc = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).send(ArgumentMatchers.any(), to.capture(), bcc.capture(), ArgumentMatchers.isNull(),
                subject.capture(), body.capture(), ArgumentMatchers.any(AuditActor.class));
        Assert.assertEquals(subject.getValue(), "Content report: Moderation test trip");
        Assert.assertTrue(body.getValue().contains("something awful"), "the snippet is in the mail");
        Assert.assertTrue(body.getValue().contains("Harassment"), "the reason is in the mail");
        Assert.assertTrue(body.getValue().contains("Reporter"), "the reporter is named");
        Assert.assertTrue(body.getValue().contains("Author"), "the author is named");
        Assert.assertNotNull(to.getValue(), "the facilitators slot falls back to the Site email");
        Assert.assertEquals(bcc.getValue(), "info@unitetrip.com", "the platform copy rides on the default");
    }

    /**
     * A report from a conference's chat calls it the conference's ({@code docs/i18n.md}, "A trip's kind"): the
     * table's label on every path, and the sentences around it in the sender's own words. A stored wording of
     * the email is an organization's or an installed starter's, and says what it says.
     */
    @Test
    public void aReportFromAConferencesChatSaysConference() throws IOException {
        // A conference of its own: the report reads the trip through the near cache, which holds setUp's copy.
        final String conferenceId = "mod-" + RandomData.genAlpha(8);
        final Trip conference = Trip.builder().id(conferenceId).title("Moderation test conference")
                .openToPublic(false).startDate(LocalDateTime.now()).endDate(LocalDateTime.now().plusDays(7))
                .people(new ArrayList<>(List.of(author.getId(), reporter.getId()))).build();
        conference.setKind(TripKind.CONFERENCE);
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(conference)));
        final ChatCommands.SendResult result = chat.send(conferenceId, author.getId(), "something awful", null, null,
                new AuditActor(author.getEmail(), author.getId().getValue()));
        Assert.assertTrue(result.isOk(), result.getMessage());

        Assert.assertTrue(moderation.report(ModerationCommands.ReportTarget.message(conferenceId,
                result.getMessageObj().getId()), null, callerFor(reporter)).ok());

        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.isNull(), ArgumentMatchers.any(), body.capture(),
                ArgumentMatchers.any(AuditActor.class));
        Assert.assertTrue(body.getValue().contains(">Conference</th><td>Moderation test conference</td>"),
                body.getValue());
        Assert.assertEquals(ModerationCommands.body("<table/>", TripKind.CONFERENCE, Locale.ENGLISH),
                "<p>Someone reported content in the conference chat and asked for it to be reviewed. Please look at "
                        + "it and act (delete, mute or remove) within 24 hours.</p><table/><p>Open the "
                        + "conference's chat page as a Chat Moderator to delete the content, mute the author or "
                        + "remove them from the chat. This report is also in the audit trail.</p>");
        Assert.assertTrue(ModerationCommands.body("", TripKind.PILGRIMAGE, Locale.ENGLISH)
                .startsWith("<p>Someone reported content in the trip chat and asked"));
    }

    @Test
    public void aStrangerCannotReportWhatTheyCannotSee() throws IOException {
        final ChatMessage message = sent("private");
        final Person stranger = saved("Stranger");
        final ModerationCommands.ReportOutcome outcome = moderation.report(
                ModerationCommands.ReportTarget.message(tripId, message.getId()), null, callerFor(stranger));
        Assert.assertFalse(outcome.ok());
        Assert.assertEquals(outcome.code(), ModerationCommands.REFUSED_NOT_FOUND);
        Mockito.verifyNoInteractions(mail);
    }

    @Test
    public void missingAndDeletedMessagesAreNotFound() {
        final ChatMessage message = sent("gone soon");
        Assert.assertTrue(chat.deleteMessage(tripId, message.getId(), callerFor(author)));
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.message(tripId, message.getId()),
                "x", callerFor(reporter)).code(), ModerationCommands.REFUSED_NOT_FOUND);
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.message(tripId,
                ChatMessage.Id.from("no-such-message")), "x", callerFor(reporter)).code(),
                ModerationCommands.REFUSED_NOT_FOUND);
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.message(tripId, null), "x",
                callerFor(reporter)).code(), ModerationCommands.REFUSED_NOT_FOUND);
        Assert.assertEquals(moderation.report(null, "x", callerFor(reporter)).code(),
                ModerationCommands.REFUSED_BAD_REQUEST);
    }

    @Test
    public void anonymousIsForbidden() {
        final ChatMessage message = sent("hello");
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.message(tripId, message.getId()),
                "x", null).code(), ModerationCommands.REFUSED_FORBIDDEN);
        final Caller nobody = new Caller(null, false, AuditActor.from(null), new PrivilegeCommands());
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.message(tripId, message.getId()),
                "x", nobody).code(), ModerationCommands.REFUSED_FORBIDDEN);
    }

    @Test
    public void reportsAreThrottledPerPerson() {
        final ChatMessage message = sent("spam target");
        final ModerationCommands.ReportTarget target = ModerationCommands.ReportTarget.message(tripId,
                message.getId());
        Assert.assertTrue(moderation.report(target, "1", callerFor(reporter)).ok());
        Assert.assertTrue(moderation.report(target, "2", callerFor(reporter)).ok());
        final ModerationCommands.ReportOutcome third = moderation.report(target, "3", callerFor(reporter));
        Assert.assertEquals(third.code(), ModerationCommands.REFUSED_RATE_LIMITED);
        Assert.assertTrue(third.retryAfterSeconds() >= 1);
        Assert.assertTrue(moderation.report(target, "other person", callerFor(author)).ok(),
                "the allowance is per person");
    }

    @Test
    public void aPhotoReportNeedsOnlyReadAccessToThePhoto() {
        final String key = "chat/" + tripId + "/photo.jpg";
        Mockito.when(photoChat.readDenialFor(ArgumentMatchers.eq(key), ArgumentMatchers.any())).thenReturn(null);
        final ModerationCommands.ReportOutcome outcome = moderation.report(
                ModerationCommands.ReportTarget.photo(key), "Inappropriate photo", callerFor(reporter));
        Assert.assertTrue(outcome.ok(), outcome.message());
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.isNull(), ArgumentMatchers.any(), body.capture(),
                ArgumentMatchers.any(AuditActor.class));
        Assert.assertTrue(body.getValue().contains(key));
        Assert.assertTrue(body.getValue().contains("A photo"));

        Mockito.when(photoChat.readDenialFor(ArgumentMatchers.eq(key), ArgumentMatchers.any()))
                .thenReturn("NOT_FOUND");
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.photo(key), "x",
                callerFor(reporter)).code(), ModerationCommands.REFUSED_NOT_FOUND);
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.comment(key,
                ChatMessage.Id.from("c1")), "x", callerFor(reporter)).code(),
                ModerationCommands.REFUSED_NOT_FOUND);
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.photo(" "), "x",
                callerFor(reporter)).code(), ModerationCommands.REFUSED_NOT_FOUND);
    }

    /**
     * A signed-in person who is on no trip reports a photo they see in a listed trip's PUBLIC album (Discover's
     * "View photos", 2026-11-19): accepted on the product's host and on the organization's own, through the same
     * gate and the same allowance as every report. A hidden photo of that album is the same miss as no photo.
     */
    @Test
    public void aStrangerReportsAPhotoOfAListedTripsPublicAlbum() throws IOException {
        final String orgId = UUID.randomUUID().toString();
        final Trip listed = Trip.builder().id(UUID.randomUUID().toString()).title("Listed, ended")
                .openToPublic(true).startDate(LocalDateTime.now().minusDays(20))
                .endDate(LocalDateTime.now().minusDays(10)).people(new ArrayList<>(List.of(author.getId()))).build();
        listed.setOrgId(orgId);
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(listed)));
        final String visible = "chat/" + listed.getId() + "/visible.jpg";
        final String hidden = "chat/" + listed.getId() + "/hidden.jpg";
        for (final String key : List.of(visible, hidden)) {
            Assert.assertTrue(DAO.getInstance().saveMedia(new MediaItem(UUID.randomUUID().toString(), key, "t", "d",
                    "image/jpeg", 9L, ChatPhotos.slotFor(listed.getId()), 0, LocalDateTime.now(), "who", null,
                    hidden.equals(key))));
        }
        final Person stranger = saved("Stranger");
        final ModerationCommands real = new ModerationCommands(new ConfigCommands(), () -> mail,
                () -> new MailAddressCommands(new ConfigCommands()), () -> chat,
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())), limiter);

        final SiteContext product = SiteContext.marketing("unitetrip.com").forApiClient();
        final SiteContext orgHost = SiteContext.org(Organization.Id.from(orgId), "listed", "listed.unitetrip.com")
                .forApiClient();
        for (final SiteContext site : List.of(product, orgHost)) {
            final ModerationCommands.ReportOutcome outcome = onSite(site, () -> real.report(
                    ModerationCommands.ReportTarget.photo(visible), "Offensive", callerFor(stranger)));
            Assert.assertTrue(outcome.ok(), site + ": " + outcome.message());
        }
        Assert.assertEquals(real.report(ModerationCommands.ReportTarget.photo(hidden), "x", callerFor(stranger))
                .code(), ModerationCommands.REFUSED_NOT_FOUND, "a hidden photo: the same miss as no photo");
        Assert.assertEquals(real.report(ModerationCommands.ReportTarget.photo(visible), "3", callerFor(stranger))
                .code(), ModerationCommands.REFUSED_RATE_LIMITED, "the same allowance as every report");
    }

    @Test
    public void aCommentThatDoesNotExistIsNotFound() {
        final String key = "chat/" + tripId + "/another.jpg";
        Mockito.when(photoChat.readDenialFor(ArgumentMatchers.eq(key), ArgumentMatchers.any())).thenReturn(null);
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.comment(key,
                ChatMessage.Id.from("missing")), "x", callerFor(reporter)).code(),
                ModerationCommands.REFUSED_NOT_FOUND);
        Assert.assertEquals(moderation.report(ModerationCommands.ReportTarget.comment(key, null), "x",
                callerFor(reporter)).code(), ModerationCommands.REFUSED_NOT_FOUND);
    }

    @Test
    public void aMailFailureDoesNotFailTheReport() {
        final ChatMessage message = sent("still reported");
        Mockito.when(mail.send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(AuditActor.class))).thenThrow(new IllegalStateException("SES down"));
        Assert.assertTrue(moderation.report(ModerationCommands.ReportTarget.message(tripId, message.getId()),
                "x".repeat(2000), callerFor(reporter)).ok(), "a long reason is truncated, not refused");
    }

    /**
     * A photo comment with no text, only photos, is reported like any comment: its empty text does not fail the
     * mail, and the mail says how many photos it carried.
     */
    @Test
    public void aCommentWithPhotosAndNoTextIsMailedWithItsPhotoCount() {
        final String key = "chat/" + tripId + "/commented.jpg";
        final ChatChannel photo = new ChatChannel(ChatChannel.Id.forPhoto(key), tripId, ChatChannel.Kind.PHOTO,
                null, null, List.of(), ChatSettings.builder().allowMedia(false).build(), Instant.now(), "test",
                null, null, null, null);
        Assert.assertTrue(DAO.getInstance().saveChatChannel(photo));
        final List<ChatAttachment> photos = List.of(attachment(key + "-1"), attachment(key + "-2"));
        final ChatMessage comment = DAO.getInstance().saveChatMessage(new ChatMessage(null, photo.getId(),
                author.getId(), Instant.now(), ChatMessage.MessageKind.MEDIA, null, null, photos, null, null, null,
                null, null, null, null), photo, null).orElseThrow();
        Mockito.when(photoChat.readDenialFor(ArgumentMatchers.eq(key), ArgumentMatchers.any())).thenReturn(null);

        Assert.assertTrue(moderation.report(ModerationCommands.ReportTarget.comment(key, comment.getId()), "Spam",
                callerFor(reporter)).ok());

        final String body = mailedBody();
        Assert.assertTrue(body.contains("A comment on a photo"), body);
        Assert.assertTrue(body.contains("<th align=\"left\" valign=\"top\">Photos</th><td>2</td>"), body);
    }

    /** A reporter with no person row (a deleted account) is named by the address they signed in with. */
    @Test
    public void aReporterWithNoPersonRowIsNamedByTheirSignInAddress() {
        final String key = "chat/" + tripId + "/orphan.jpg";
        Mockito.when(photoChat.readDenialFor(ArgumentMatchers.eq(key), ArgumentMatchers.any())).thenReturn(null);
        final Person.Id gone = Person.Id.from(UUID.randomUUID().toString());
        final Caller caller = new Caller(gone, false, new AuditActor("gone@example.com", gone.getValue()),
                new PrivilegeCommands());

        Assert.assertTrue(moderation.report(ModerationCommands.ReportTarget.photo(key), "x", caller).ok());

        Assert.assertTrue(mailedBody().contains("gone@example.com"), "named by the sign-in address");
    }

    /** No report recipient configured: the report is still taken (it is in the trail), and nothing is mailed. */
    @Test
    public void aReportWithNoRecipientConfiguredIsKeptButNotMailed() {
        final ChatMessage message = sent("nobody to tell");
        final MailAddressCommands nowhere = Mockito.mock(MailAddressCommands.class);
        final ModerationCommands unmailed = new ModerationCommands(new ConfigCommands(), () -> mail,
                () -> nowhere, () -> chat, () -> photoChat, limiter);

        Assert.assertTrue(unmailed.report(ModerationCommands.ReportTarget.message(tripId, message.getId()), "x",
                callerFor(reporter)).ok());

        Mockito.verifyNoInteractions(mail);
    }

    /** A member's report on a trip whose chat channel is gone is the same miss as a message that is gone. */
    @Test
    public void aMessageOnATripWithNoChannelIsNotFound() {
        final ChatCommands noChannel = Mockito.mock(ChatCommands.class);
        Mockito.when(noChannel.canParticipate(tripId, reporter.getId())).thenReturn(true);
        final ModerationCommands channelless = new ModerationCommands(new ConfigCommands(), () -> mail,
                () -> new MailAddressCommands(new ConfigCommands()), () -> noChannel, () -> photoChat, limiter);

        Assert.assertEquals(channelless.report(ModerationCommands.ReportTarget.message(tripId,
                ChatMessage.Id.from("m1")), "x", callerFor(reporter)).code(), ModerationCommands.REFUSED_NOT_FOUND);
        Mockito.verifyNoInteractions(mail);
    }

    @Test
    public void escapeIsHtmlSafe() {
        Assert.assertEquals(ModerationCommands.escape("<b>&\"x\""), "&lt;b&gt;&amp;&quot;x&quot;");
        Assert.assertEquals(ModerationCommands.escape(null), "");
    }

    private String mailedBody() {
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.isNull(), ArgumentMatchers.any(), body.capture(),
                ArgumentMatchers.any(AuditActor.class));
        return body.getValue();
    }

    private static ChatAttachment attachment(final String s3Key) {
        return new ChatAttachment("image", s3Key + ".jpg", "image/jpeg", 10L, 4, 3, s3Key + "-small.jpg", null);
    }

    private ChatMessage sent(final String body) {
        final ChatCommands.SendResult result = chat.send(tripId, author.getId(), body, null, null,
                new AuditActor(author.getEmail(), author.getId().getValue()));
        Assert.assertTrue(result.isOk(), result.getMessage());
        return result.getMessageObj();
    }

    private static Person saved(final String first) throws IOException {
        final Person person = Person.builder()
                .first(first).last(RandomData.genAlpha(8))
                .email(first.toLowerCase() + "." + RandomData.genAlpha(10).toLowerCase(Locale.ROOT) + "@example.com")
                .build();
        Assert.assertTrue(DAO.getInstance().savePerson(person));
        return person;
    }

    private static Caller callerFor(final Person person) {
        return new Caller(person.getId(), false, new AuditActor(person.getEmail(), person.getId().getValue()),
                new PrivilegeCommands());
    }
}
