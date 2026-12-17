package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.model.chat.ChatReaction;
import org.paulsens.trip.model.chat.PhotoChatMeta;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.ses.model.SendEmailResponse;

import static org.paulsens.trip.util.TestWaits.captureStdout;

/**
 * Self-service account deletion against the real fake-persistence DAO: what goes, what stays, what blocks,
 * and what the organization is told. Mail and profile pictures are the only stand-ins.
 */
public class AccountDeletionCommandsTest {

    private DAO dao;
    private ChatCommands chat;
    private MailCommands mail;
    private ProfilePhotoCommands profilePhotos;
    private ConfigCommands config;
    private AccountDeletionCommands deletion;

    @BeforeMethod
    public void setUp() {
        dao = DAO.getInstance();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        mail = Mockito.mock(MailCommands.class);
        // A delivered notice by default; an unstubbed send answers null, which is a refused one.
        Mockito.when(mail.send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(AuditActor.class)))
                .thenReturn(SendEmailResponse.builder().messageId("m").build());
        profilePhotos = Mockito.mock(ProfilePhotoCommands.class);
        config = Mockito.spy(new ConfigCommands());
        deletion = new AccountDeletionCommands(config, () -> mail, () -> new MailAddressCommands(config),
                () -> chat, () -> photoChat, () -> profilePhotos, TokenService::getInstance);
    }

    // ------------------------------------------------------------------ the happy path

    @Test
    public void aSettledPersonIsErasedAndTheOrganizationIsTold() throws IOException {
        final Person me = saved("Settled");
        Assert.assertTrue(dao.createCreds(me.getEmail()).isPresent(), "a real login to delete");
        final Person witness = saved("Witness");
        final Organization org = savedOrg("Pilgrims Inc", "office@example.org", null);
        join(me, org);
        final Trip trip = savedTrip("Past pilgrimage", -30, -20, org, me, witness);
        Assert.assertTrue(dao.saveRegistration(new Registration(trip.getId(), me.getId())
                .withStatus(Registration.Status.CONFIRMED)));
        transaction(me, org, Transaction.TransactionType.Bill, -1000f, "Trip fee");
        transaction(me, org, Transaction.TransactionType.Payment, 1000f, "Paid in full");
        Assert.assertTrue(new BlockListCommands().block(me.getId(), witness.getId()).ok());
        final ChatMessage message = sent(trip, me, "I was here");
        Assert.assertTrue(chat.send(trip.getId(), witness.getId(), "so was I", null, null, actor(witness)).isOk());

        final AccountDeletionCommands.Preview preview = deletion.preview(me.getId());
        Assert.assertFalse(preview.blocked(), "an ended, settled trip does not block: " + preview.reasons());
        Assert.assertEquals(preview.trips().size(), 1);
        Assert.assertTrue(preview.trips().get(0).ended());
        Assert.assertEquals(preview.amountOwedCents(), 0L);
        Assert.assertEquals(preview.contactEmail(), "office@example.org");

        final AccountDeletionCommands.Outcome[] outcome = new AccountDeletionCommands.Outcome[1];
        final String trail = captureStdout(() -> outcome[0] = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me)));
        Assert.assertTrue(outcome[0].ok(), outcome[0].message());
        Assert.assertFalse(trail.contains("notice NOT mailed"), "a delivered notice raises no alarm: " + trail);

        // The notice: one per organization, composed before the scrub, with the ledger and a settled line.
        final ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail, Mockito.times(1)).send(ArgumentMatchers.any(), to.capture(), ArgumentMatchers.any(),
                ArgumentMatchers.isNull(), subject.capture(), body.capture(), ArgumentMatchers.any(AuditActor.class));
        Assert.assertEquals(to.getValue(), "office@example.org", "the org contact receives it");
        Assert.assertTrue(subject.getValue().startsWith("Account deleted: Settled "), subject.getValue());
        Assert.assertTrue(subject.getValue().contains(me.getEmail()));
        Assert.assertTrue(body.getValue().contains("Past pilgrimage"));
        Assert.assertTrue(body.getValue().contains("Trip fee"));
        Assert.assertTrue(body.getValue().contains("Balance: settled"), body.getValue());
        Assert.assertTrue(body.getValue().contains("Pilgrims Inc"));

        // Gone: login, profile, chat, block list, org membership, chat membership.
        Assert.assertNull(dao.getCredsForCodeLogin(me.getEmail(), Cached.NO), "the login row is gone");
        Assert.assertTrue(dao.getPerson(me.getId(), Cached.NO).isEmpty(), "soft-deleted rows are invisible");
        Assert.assertNull(dao.getPersonByEmail(me.getEmail(), Cached.NO), "email no longer resolves");
        Assert.assertTrue(dao.getPersonDataValues(me.getId(), Cached.NO).isEmpty(), "person data gone");
        Assert.assertTrue(dao.getOrgMember(org.getId(), me.getId(), Cached.NO).isEmpty(), "org membership gone");
        final ChatPage history = chat.history(trip.getId(), witness.getId(), null, 50);
        final ChatMessage after = history.getMessages().stream()
                .filter(m -> m.getId().equals(message.getId())).findFirst().orElseThrow();
        Assert.assertTrue(after.isDeleted(), "their message is tombstoned");
        final ChatMembership membership = dao.getChatMembership(ChatChannel.Id.forTrip(trip.getId()), me.getId(),
                Cached.NO).orElseThrow();
        Assert.assertEquals(membership.getState(), ChatMembership.MemberState.LEFT);
        Mockito.verify(profilePhotos, Mockito.times(ProfilePhotos.MAX_SLOTS))
                .deleteSlotFor(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyInt());

        // Kept: the money rows, under the same id. Gone: the registration and the seat on the trip.
        Assert.assertEquals(dao.getTransactions(me.getId(), Cached.NO).size(), 2, "money rows survive");
        Assert.assertTrue(dao.getRegistration(trip.getId(), me.getId(), Cached.NO).isEmpty(),
                "the registration row is deleted");
        Assert.assertFalse(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople().contains(me.getId()),
                "the person is off the roster");
        // The witness is untouched.
        Assert.assertTrue(dao.getPerson(witness.getId(), Cached.NO).isPresent());
    }

    /**
     * The row that survived in production (2026-09-16): a PENDING registration on a trip the person was never a
     * member of, which kept counting as a pending registration on the home page and on tripRegistrations after
     * the account was gone. Everything that names the person on a trip goes with it: the registration, the
     * roster, staff lists, event participation and private event notes, and the reactions they left.
     */
    @Test
    public void everyRegistrationSeatAndReactionGoesEvenWhereThePersonWasNotAMember() throws IOException {
        final Person me = saved("Pending");
        final Person witness = saved("Witness");
        final Organization org = savedOrg("Pilgrims Inc", "office@example.org", null);
        join(me, org);
        Mockito.doReturn(false).when(config).getBoolean(KnownSettings.ACCOUNT_DELETE_REQUIRE_SETTLED);
        // Pending on an upcoming trip WITHOUT membership; staff + event participant + reactor on a past one.
        final Trip pendingOn = savedTrip("Winter retreat", 30, 40, org, witness);
        Assert.assertTrue(dao.saveRegistration(new Registration(pendingOn.getId(), me.getId())
                .withStatus(Registration.Status.PENDING)));
        final Trip past = savedTrip("Past pilgrimage", -30, -20, org, me, witness);
        past.addDirectorId(me.getId());
        past.addFacilitatorId(me.getId());
        final TripEvent flight = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.FLIGHT, "Flight", null,
                past.getStartDate(), past.getStartDate().plusHours(3), new ArrayList<>(List.of(me.getId())),
                new java.util.HashMap<>(java.util.Map.of(me.getId(), "Seat 14C")));
        Assert.assertTrue(dao.saveTripEvent(flight));
        past.setTripEvents(new ArrayList<>(List.of(flight)));
        Assert.assertTrue(dao.saveTrip(past));
        final ChatMessage theirs = sent(past, witness, "welcome aboard");
        Assert.assertTrue(chat.react(past.getId(), me.getId(), theirs.getId(), "\uD83D\uDC4D").ok());

        final AccountDeletionCommands.Preview preview = deletion.preview(me.getId());
        Assert.assertEquals(preview.trips().size(), 2, "the pending trip is seen even without membership");

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));
        Assert.assertTrue(outcome.ok(), outcome.message());

        Assert.assertTrue(dao.getRegistrations(pendingOn.getId(), Cached.NO).isEmpty(), "nothing pending remains");
        Assert.assertTrue(dao.getRegistration(past.getId(), me.getId(), Cached.NO).isEmpty());
        final Trip after = dao.getTrip(past.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(after.getPeople(), List.of(witness.getId()), "the witness keeps the roster");
        Assert.assertFalse(after.getDirectorIds().contains(me.getId()));
        Assert.assertFalse(after.getFacilitatorIds().contains(me.getId()));
        final TripEvent flightAfter = dao.getTripEvent(flight.getId(), Cached.NO);
        Assert.assertTrue(flightAfter.getParticipants().isEmpty(), "off the flight");
        Assert.assertFalse(flightAfter.getPrivNotes().containsKey(me.getId()), "the private note is gone");
        Assert.assertEquals(dao.deleteChatReactionsBy(ChatChannel.Id.forTrip(past.getId()), me.getId()), 0,
                "no reaction of theirs is left to delete");
    }

    /**
     * A photo shared in another trip's chat and REFERENCED in theirs, which its sharer has since hidden. The chat
     * page shows that reference as a tombstone with no key, but the photo keeps its thread and reactions, joined on
     * the key, so deletion must read the key from the stored message (the review of f82cbb2f, F1).
     */
    @Test
    public void reactionsOnAHiddenPhotoReferencedInTheirChatAreErasedToo() throws IOException {
        final Person me = saved("Borrower");
        final Organization org = savedOrg("Pilgrims Inc", "office@example.org", null);
        join(me, org);
        final Trip trip = savedTrip("Past pilgrimage", -30, -20, org, me);
        final String key = "chat-photos/elsewhere/" + RandomData.genAlpha(8) + ".jpg";
        Assert.assertTrue(dao.saveMedia(new MediaItem(RandomData.genAlpha(12), key, "Sunrise", null, "image/jpeg",
                1234L, ChatPhotos.slotFor("elsewhere"), 0, LocalDateTime.now(), "sharer", null, Boolean.TRUE)));
        final ChatAttachment ref = new ChatAttachment("image", key, "image/jpeg", 1234L, 1600, 900, null, null,
                null, null, null, 1, Boolean.TRUE);
        final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(me));
        Assert.assertTrue(dao.saveChatMessage(new ChatMessage(null, channel.getId(), me.getId(), null,
                ChatMessage.MessageKind.TEXT, "look", null, List.of(ref), null, null, null, null, null, null, null),
                channel, trip).isPresent());
        Assert.assertTrue(dao.putChatReaction(new ChatReaction(ChatChannel.Id.forPhoto(key), PhotoChatMeta.PHOTO_ROOT,
                me.getId(), "👍", null, null)));
        Assert.assertNull(chat.history(trip.getId(), me.getId(), null, 50).getMessages().getFirst()
                .getAttachments().getFirst().getS3Key(), "precondition: the page shows the hidden photo keyless");

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));

        Assert.assertTrue(outcome.ok(), outcome.message());
        Assert.assertEquals(dao.deleteChatReactionsBy(ChatChannel.Id.forPhoto(key), me.getId()), 0,
                "their reaction on the hidden photo went with the account");
    }

    /**
     * Retention hides; it does not remove. A message posted while the chat kept everything has no expiry, so when
     * an admin later shortens the retention it is hidden but stored, and lengthening it again would bring the
     * deleted person's words back. Album photos outlive retention by design, so a photo whose message expired is
     * reachable only through the album.
     */
    @Test
    public void messagesAndPhotosThatRetentionHidesAreErasedToo() throws IOException {
        final Person me = saved("Hidden");
        final Person witness = saved("Witness");
        final Organization org = savedOrg("Pilgrims Inc", "office@example.org", null);
        join(me, org);
        final Trip trip = savedTrip("Past pilgrimage", -30, -20, org, me, witness);
        final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(me));
        final String sent = "chat/" + trip.getId() + "/" + RandomData.genAlpha(8) + ".jpg";
        final ChatAttachment photo = new ChatAttachment("image", sent, "image/jpeg", 1234L, 1600, 900, null, null,
                null, null, null, 1, Boolean.FALSE);
        final ChatMessage.Id msgId = dao.saveChatMessage(new ChatMessage(null, channel.getId(), me.getId(), null,
                ChatMessage.MessageKind.TEXT, "remember this", null, List.of(photo), null, null, null, null, null,
                null, null), channel, trip).orElseThrow().getId();
        ChatPhotos.getChatPhotos().recordAlbumRows(trip.getId(), trip.getTitle(), me.getId(), "Hidden Person",
                List.of(photo), actor(me));
        final String expired = "chat/" + trip.getId() + "/" + RandomData.genAlpha(8) + ".jpg";
        final String theirs = "chat/" + trip.getId() + "/" + RandomData.genAlpha(8) + ".jpg";
        Assert.assertTrue(dao.saveMedia(new MediaItem(RandomData.genAlpha(12), expired, null, null, "image/jpeg",
                1234L, ChatPhotos.slotFor(trip.getId()), 0, LocalDateTime.now(), me.getId().getValue(), null)));
        Assert.assertTrue(dao.saveMedia(new MediaItem(RandomData.genAlpha(12), theirs, null, null, "image/jpeg",
                1234L, ChatPhotos.slotFor(trip.getId()), 0, LocalDateTime.now(), witness.getId().getValue(), null)));
        Assert.assertTrue(dao.putChatReaction(new ChatReaction(ChatChannel.Id.forPhoto(theirs),
                PhotoChatMeta.PHOTO_ROOT, me.getId(), "👍", null, null)));
        final byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
        ChatPhotos.getChatPhotos().seedLocalObject(expired, jpeg, "image/jpeg");
        ChatPhotos.getChatPhotos().seedLocalObject(theirs, jpeg, "image/jpeg");
        Assert.assertTrue(dao.saveChatChannel(channel.withSettings(
                channel.getSettings().toBuilder().retentionDaysAfterTripEnd(1).build())));
        Assert.assertTrue(chat.history(trip.getId(), me.getId(), null, 50).getMessages().isEmpty(),
                "precondition: retention hides the message");

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));

        Assert.assertTrue(outcome.ok(), outcome.message());
        Assert.assertTrue(dao.getChatMessage(channel.getId(), msgId, Cached.NO).orElseThrow().isDeleted(),
                "the hidden message is a tombstone");
        final List<String> album = dao.getMediaInSlot(ChatPhotos.slotFor(trip.getId()), Cached.NO).stream()
                .map(MediaItem::getS3Key).toList();
        Assert.assertEquals(album, List.of(theirs), "both of their photos left the album; the witness's stayed");
        Assert.assertTrue(ChatPhotos.getChatPhotos().localGet(expired).isEmpty(),
                "their photo's stored bytes are gone, not only its album row");
        Assert.assertTrue(ChatPhotos.getChatPhotos().localGet(theirs).isPresent(), "the witness's photo is kept");
        Assert.assertEquals(dao.deleteChatReactionsBy(ChatChannel.Id.forPhoto(theirs), me.getId()), 0,
                "their reaction on a photo whose message expired went with the account");
    }

    /**
     * A chat the person LEFT is one they can no longer read, and still holds their words: deletion walks every
     * stored chat, not the person's own view of them (the reviews of 12e4343245ab and a779812d6734).
     */
    @Test
    public void aChatThePersonLeftIsErasedToo() throws IOException {
        final Person me = saved("Departed");
        final Person witness = saved("Witness");
        final Organization org = savedOrg("Pilgrims Inc", "office@example.org", null);
        join(me, org);
        final Trip trip = savedTrip("Past pilgrimage", -30, -20, org, me, witness);
        final ChatMessage message = sent(trip, me, "goodbye, all");
        Assert.assertTrue(chat.leave(trip.getId(), me.getId(), actor(me)));
        Assert.assertTrue(chat.myChats(me.getId()).isEmpty(), "precondition: their own view no longer lists it");

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));

        Assert.assertTrue(outcome.ok(), outcome.message());
        Assert.assertTrue(dao.getChatMessage(ChatChannel.Id.forTrip(trip.getId()), message.getId(), Cached.NO)
                .orElseThrow().isDeleted(), "the message in the chat they had left is a tombstone");
    }

    /** The record of reminder emails holds a name and an address; deletion erases both and keeps the row. */
    @Test
    public void theReminderSendHistoryLosesTheNameAndAddress() throws IOException {
        final Person me = saved("Reminded");
        final Person witness = saved("Witness");
        final Organization org = savedOrg("Pilgrims Inc", "office@example.org", null);
        join(me, org);
        final Trip trip = savedTrip("Past pilgrimage", -30, -20, org, me, witness);
        Assert.assertTrue(dao.saveRegistration(new Registration(trip.getId(), me.getId())
                .withStatus(Registration.Status.CONFIRMED)));
        // A trip the person is NOT on, where their address was mailed for somebody else (a dependent's row).
        final Trip other = savedTrip("Family trip", -60, -50, org, witness);
        final LocalDate day = LocalDate.of(2026, 1, 5);
        Assert.assertTrue(dao.claimReminderSend(ReminderSend.builder().tripId(trip.getId())
                .reminderId("r1").sendDate(day).personId(me.getId()).personName("Reminded Person")
                .toEmail(me.getEmail()).outcome(ReminderSend.Outcome.SENT).build()));
        Assert.assertTrue(dao.claimReminderSend(ReminderSend.builder().tripId(other.getId())
                .reminderId("r1").sendDate(day).personId(witness.getId()).personName("Witness Person")
                .toEmail(me.getEmail() + ", " + witness.getEmail())
                .outcome(ReminderSend.Outcome.SENT).build()));
        final String address = me.getEmail();

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));

        Assert.assertTrue(outcome.ok(), outcome.message());
        final ReminderSend mine = dao.getReminderSends(trip.getId()).get(0);
        Assert.assertEquals(mine.getPersonName(), "Deleted Account");
        Assert.assertEquals(mine.getToEmail(), "");
        Assert.assertEquals(mine.getOutcome(), ReminderSend.Outcome.SENT, "the row stays");
        final ReminderSend theirs = dao.getReminderSends(other.getId()).get(0);
        Assert.assertEquals(theirs.getPersonName(), "Witness Person");
        Assert.assertFalse(theirs.getToEmail().contains(address), theirs.getToEmail());
        Assert.assertEquals(theirs.getToEmail(), witness.getEmail(), "the other address on that row is kept");
    }

    /**
     * An organization's "Can we help you?" record loses the name and address too, and the stop row goes: also in
     * an organization the person no longer belongs to (removed after being mailed).
     */
    @Test
    public void theOrganizationsOutreachRecordLosesTheNameAndTheStopRow() throws IOException {
        final Person me = saved("Outreached");
        final Organization org = savedOrg("Outreach Inc", "office@example.org", null);
        final Organization home = savedOrg("Home Inc", "home@example.org", null);
        join(me, home);
        final String orgId = org.getId().getValue();
        Assert.assertTrue(dao.claimReminderSend(ReminderSend.builder().tripId(TripReminderPlan.orgKey(orgId))
                .reminderId(OrgOutreach.LEDGER_ID).slot(ReminderSend.EACH).personId(me.getId())
                .personName("Outreached Person").toEmail(me.getEmail()).outcome(ReminderSend.Outcome.SENT).build()));
        Assert.assertTrue(dao.createOutreachStop(OutreachStop.builder().orgId(orgId).personId(me.getId())
                .code("c").build()));

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));

        Assert.assertTrue(outcome.ok(), outcome.message());
        final ReminderSend row = dao.getReminderSends(TripReminderPlan.orgKey(orgId)).get(0);
        Assert.assertEquals(row.getPersonName(), "Deleted Account");
        Assert.assertEquals(row.getToEmail(), "");
        Assert.assertTrue(dao.getOutreachStop(orgId, me.getId()).isEmpty());
    }

    /**
     * The login row must go with the account. It did not, from the app: the removal read the row through a
     * JSF-admin-view gate no REST call satisfies, so the password outlived the account and the next sign-up
     * with the same address inherited a login for a deleted person (production, 2026-09-16).
     */
    @Test
    public void theLoginRowGoesWithTheAccount() throws IOException {
        final Person me = saved("Login");
        Assert.assertTrue(dao.createCreds(me.getEmail()).isPresent());
        Assert.assertNotNull(dao.getCredsForCodeLogin(me.getEmail(), Cached.NO), "precondition: a login exists");

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));

        Assert.assertTrue(outcome.ok(), outcome.message());
        Assert.assertNull(dao.getCredsForCodeLogin(me.getEmail(), Cached.NO), "the login row is gone");
    }

    /** Somebody else's login under the leaver's old address is not ours to remove. */
    @Test
    public void aLoginOwnedByAnotherPersonUnderTheSameAddressIsLeftAlone() throws IOException {
        final Person me = saved("Leaver");
        final Person other = saved("Other");
        other.setEmail(me.getEmail());
        final Creds theirs = new Creds(me.getEmail(), other.getId(), "hashed");
        Assert.assertTrue(dao.saveCreds(theirs));

        final AccountDeletionCommands.Outcome outcome = deletion.deleteOwnAccount(me.getId(),
                AccountDeletionCommands.CONFIRMATION, actor(me));

        Assert.assertTrue(outcome.ok(), outcome.message());
        final Creds after = dao.getCredsForCodeLogin(me.getEmail(), Cached.NO);
        Assert.assertNotNull(after, "the other person's login survives");
        Assert.assertEquals(after.getUserId(), other.getId());
    }

    // ------------------------------------------------------------------ settle-first

    @Test
    public void anUpcomingRegistrationBlocksUntilTheRuleIsSwitchedOff() throws IOException {
        final Person me = saved("Upcoming");
        final Organization org = savedOrg("Trips R Us", "contact@example.org", null);
        final Trip trip = savedTrip("Next month", 20, 30, org, me);
        Assert.assertTrue(dao.saveRegistration(new Registration(trip.getId(), me.getId())
                .withStatus(Registration.Status.PENDING)));

        final AccountDeletionCommands.Preview preview = deletion.preview(me.getId());
        Assert.assertTrue(preview.blocked());
        Assert.assertTrue(preview.settleRequired());
        Assert.assertEquals(preview.reasons().get(0).code(), AccountDeletionCommands.BLOCK_UPCOMING_TRIP);
        Assert.assertEquals(preview.reasons().get(0).tripTitle(), "Next month");
        Assert.assertEquals(preview.contactEmail(), "contact@example.org");

        final AccountDeletionCommands.Outcome refused = deletion.deleteOwnAccount(me.getId(), "DELETE", actor(me));
        Assert.assertFalse(refused.ok());
        Assert.assertEquals(refused.code(), AccountDeletionCommands.REFUSED_BLOCKED);
        Assert.assertNotNull(refused.preview());
        Mockito.verifyNoInteractions(mail);
        Assert.assertTrue(dao.getPerson(me.getId(), Cached.NO).isPresent(), "nothing was touched");

        Mockito.doReturn(false).when(config).getBoolean(KnownSettings.ACCOUNT_DELETE_REQUIRE_SETTLED);
        Assert.assertFalse(deletion.preview(me.getId()).blocked(), "the switch relaxes the rule");
        Assert.assertTrue(deletion.deleteOwnAccount(me.getId(), "DELETE", actor(me)).ok());
        Assert.assertTrue(dao.getPerson(me.getId(), Cached.NO).isEmpty());
    }

    @Test
    public void aBalanceOwedBlocksAndIsHighlightedInTheNotice() throws IOException {
        final Person me = saved("Debtor");
        final Organization org = savedOrg("Debt Org", "money@example.org", null);
        join(me, org);
        transaction(me, org, Transaction.TransactionType.Bill, -50f, "Deposit due");

        final AccountDeletionCommands.Preview preview = deletion.preview(me.getId());
        Assert.assertTrue(preview.blocked());
        Assert.assertEquals(preview.reasons().get(0).code(), AccountDeletionCommands.BLOCK_BALANCE_OWED);
        Assert.assertEquals(preview.amountOwedCents(), 5000L);

        Mockito.doReturn(false).when(config).getBoolean(KnownSettings.ACCOUNT_DELETE_REQUIRE_SETTLED);
        Assert.assertTrue(deletion.deleteOwnAccount(me.getId(), " DELETE ", actor(me)).ok(), "whitespace is fine");
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.eq("money@example.org"),
                ArgumentMatchers.any(), ArgumentMatchers.isNull(), ArgumentMatchers.any(), body.capture(),
                ArgumentMatchers.any(AuditActor.class));
        Assert.assertTrue(body.getValue().contains("AMOUNT OWED BY TRAVELER: $50.00"), body.getValue());
    }

    @Test
    public void aCreditIsReportedAndDoesNotBlock() throws IOException {
        final Person me = saved("Creditor");
        final Organization org = savedOrg("Refund Org", "refunds@example.org", null);
        join(me, org);
        transaction(me, org, Transaction.TransactionType.Payment, 1234.5f, "Overpaid");
        final AccountDeletionCommands.Preview preview = deletion.preview(me.getId());
        Assert.assertFalse(preview.blocked());
        Assert.assertEquals(preview.amountCreditCents(), 123450L);
        Assert.assertTrue(deletion.deleteOwnAccount(me.getId(), "DELETE", actor(me)).ok());
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.isNull(), ArgumentMatchers.any(), body.capture(),
                ArgumentMatchers.any(AuditActor.class));
        Assert.assertTrue(body.getValue().contains("AMOUNT OWED TO TRAVELER: $1,234.50"), body.getValue());
    }

    @Test
    public void theSoleAdminOfAnOrganizationIsAlwaysBlocked() throws IOException {
        final Person me = saved("Boss");
        final Organization org = savedOrg("Solo Org", null, me);
        join(me, org);
        Mockito.doReturn(false).when(config).getBoolean(KnownSettings.ACCOUNT_DELETE_REQUIRE_SETTLED);
        final AccountDeletionCommands.Preview preview = deletion.preview(me.getId());
        Assert.assertTrue(preview.blocked(), "structural: the org would have no admin");
        Assert.assertEquals(preview.reasons().get(0).code(), AccountDeletionCommands.BLOCK_SOLE_ORG_ADMIN);
        Assert.assertEquals(deletion.deleteOwnAccount(me.getId(), "DELETE", actor(me)).code(),
                AccountDeletionCommands.REFUSED_BLOCKED);
    }

    @Test
    public void aSecondAdminUnblocksAndTheSeatIsGivenUp() throws IOException {
        final Person me = saved("CoAdmin");
        final Person other = saved("OtherAdmin");
        final Organization org = savedOrg("Duo Org", null, me);
        org.getAdminIds().add(other.getId());
        Assert.assertTrue(dao.saveOrganization(org));
        join(me, org);
        Assert.assertFalse(deletion.preview(me.getId()).blocked());
        Assert.assertTrue(deletion.deleteOwnAccount(me.getId(), "DELETE", actor(me)).ok());
        final Organization after = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(after.getAdminIds(), List.of(other.getId()));
    }

    // ------------------------------------------------------------------ refusals and resilience

    @Test
    public void confirmationAndIdentityAreChecked() throws IOException {
        final Person me = saved("Careful");
        Assert.assertEquals(deletion.deleteOwnAccount(me.getId(), "delete", actor(me)).code(),
                AccountDeletionCommands.REFUSED_CONFIRMATION, "case matters: a typed literal, not a tap");
        Assert.assertEquals(deletion.deleteOwnAccount(me.getId(), null, actor(me)).code(),
                AccountDeletionCommands.REFUSED_CONFIRMATION);
        Assert.assertEquals(deletion.deleteOwnAccount(Person.Id.from("nobody-" + RandomData.genAlpha(6)),
                "DELETE", actor(me)).code(), AccountDeletionCommands.REFUSED_NOT_FOUND);
        Assert.assertNull(deletion.preview(Person.Id.from("nobody-" + RandomData.genAlpha(6))));
        Assert.assertNull(deletion.preview(null));
        Assert.assertTrue(dao.getPerson(me.getId(), Cached.NO).isPresent());
    }

    @Test
    public void aMailOutageDoesNotBlockTheDeletion() throws IOException {
        final Person me = saved("Unmailed");
        // MailCommands.send never throws: a refused or failed send answers null.
        Mockito.when(mail.send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(AuditActor.class))).thenReturn(null);
        final String trail = captureStdout(() -> Assert.assertTrue(
                deletion.deleteOwnAccount(me.getId(), "DELETE", null).ok(),
                "no actor and no mail: still deleted, recorded in the trail instead"));
        Assert.assertTrue(trail.contains("notice NOT mailed (the mail was not sent)"), trail);
        Assert.assertTrue(dao.getPerson(me.getId(), Cached.NO).isEmpty());
    }

    /** Only the operator's copy goes out when the organization's address is dead: the trail carries the report. */
    @Test
    public void aDeadOrganizationAddressStillRaisesTheAlarm() throws IOException {
        final Person me = saved("Orphaned");
        final Organization org = savedOrg("Dead Office Inc", "dead.office@example.org", null);
        join(me, org);
        Assert.assertTrue(dao.saveMailProblem(new MailProblem("dead.office@example.org", MailProblem.Kind.BOUNCE,
                Instant.now(), null, null)));
        try {
            final String trail = captureStdout(() -> Assert.assertTrue(
                    deletion.deleteOwnAccount(me.getId(), "DELETE", null).ok()));
            Assert.assertTrue(
                    trail.contains("notice NOT mailed (the recipient dead.office@example.org is not working)"), trail);
        } finally {
            dao.removeMailProblem("dead.office@example.org");
        }
    }

    // ------------------------------------------------------------------ family

    @Test
    public void dependentsGoWithTheirOnlyManagerAndBlockWhileUnsettled() throws IOException {
        final Person me = saved("Parent");
        final FamilyCommands family = new FamilyCommands(new ConfigCommands(), new AuditCommands(),
                () -> new Caller(me.getId(), false, actor(me), new PrivilegeCommands()));
        final Person kid = family.createFamilyMember("Kid", "Parentson", LocalDate.of(2015, 1, 1),
                Person.Sex.Male, null, false);
        Assert.assertNotNull(kid, "setup: dependent created");
        final Organization org = savedOrg("Family Org", "family@example.org", null);
        final Trip upcoming = savedTrip("Kids camp", 10, 12, org, kid);

        final AccountDeletionCommands.Preview blocked = deletion.preview(me.getId());
        Assert.assertTrue(blocked.blocked());
        Assert.assertEquals(blocked.reasons().get(0).code(), AccountDeletionCommands.BLOCK_DEPENDENT_UNSETTLED);
        Assert.assertEquals(blocked.reasons().get(0).personName(), "Kid Parentson");
        Mockito.doReturn(false).when(config).getBoolean(KnownSettings.ACCOUNT_DELETE_REQUIRE_SETTLED);
        Assert.assertTrue(deletion.preview(me.getId()).blocked(), "a dependent's open trip blocks regardless");

        // Settle the dependent: the trip ends.
        upcoming.setStartDate(LocalDateTime.now().minusDays(10));
        upcoming.setEndDate(LocalDateTime.now().minusDays(5));
        Assert.assertTrue(dao.saveTrip(upcoming));
        Mockito.doReturn(true).when(config).getBoolean(KnownSettings.ACCOUNT_DELETE_REQUIRE_SETTLED);
        Assert.assertFalse(deletion.preview(me.getId()).blocked());

        final Family.Id familyId = dao.getPerson(me.getId(), Cached.NO).orElseThrow().getFamilyId();
        Assert.assertTrue(deletion.deleteOwnAccount(me.getId(), "DELETE", actor(me)).ok());
        Assert.assertTrue(dao.getPerson(kid.getId(), Cached.NO).isEmpty(), "the dependent is deleted too");
        Assert.assertTrue(dao.getFamily(familyId, Cached.NO).isEmpty(), "an emptied family is removed");
        final ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.eq("family@example.org"),
                ArgumentMatchers.any(), ArgumentMatchers.isNull(), ArgumentMatchers.any(), body.capture(),
                ArgumentMatchers.any(AuditActor.class));
        Assert.assertTrue(body.getValue().contains("Kid Parentson"), "the notice names the dependent");
        Assert.assertTrue(body.getValue().contains("Kids camp"), "and the dependent's trip");
    }

    @Test
    public void aMemberWithAnotherManagerLeavesTheFamilyBehind() throws IOException {
        final Person me = saved("Spouse1");
        final FamilyCommands family = new FamilyCommands(new ConfigCommands(), new AuditCommands(),
                () -> new Caller(me.getId(), false, actor(me), new PrivilegeCommands()));
        final Person spouse = family.createFamilyMember("Spouse2", "Both", LocalDate.of(1980, 1, 1),
                Person.Sex.Female, "spouse2." + RandomData.genAlpha(8).toLowerCase(Locale.ROOT) + "@example.com", true);
        final Person kid = family.createFamilyMember("Kid", "Both", LocalDate.of(2016, 1, 1),
                Person.Sex.Female, null, false);
        Assert.assertNotNull(spouse);
        Assert.assertNotNull(kid);
        Assert.assertTrue(deletion.deleteOwnAccount(me.getId(), "DELETE", actor(me)).ok());
        Assert.assertTrue(dao.getPerson(kid.getId(), Cached.NO).isPresent(), "the kid stays with the other manager");
        final Person remaining = dao.getPerson(spouse.getId(), Cached.NO).orElseThrow();
        Assert.assertFalse(remaining.getManagedUsers().contains(me.getId()));
        Assert.assertTrue(remaining.getManagedUsers().contains(kid.getId()));
        final Family after = dao.getFamily(remaining.getFamilyId(), Cached.NO).orElseThrow();
        Assert.assertFalse(after.isMember(me.getId()));
        Assert.assertTrue(after.isManager(spouse.getId()));
    }

    @Test
    public void moneyHelpers() {
        Assert.assertEquals(AccountDeletionCommands.money(123456L), "$1,234.56");
        final Transaction shared = new Transaction(null, Person.Id.from("a"), "g", Transaction.Type.Shared,
                Transaction.TransactionType.Bill, LocalDateTime.now(), -100f, "c", "n",
                List.of(Person.Id.from("a"), Person.Id.from("b"), Person.Id.from("c"), Person.Id.from("d")));
        Assert.assertEquals(AccountDeletionCommands.shareCents(shared), -2500L, "a shared row is split evenly");
        final Transaction plain = new Transaction(null, Person.Id.from("a"), null, Transaction.Type.Tx,
                Transaction.TransactionType.Payment, LocalDateTime.now(), 10.005f, null, null, null);
        Assert.assertEquals(AccountDeletionCommands.shareCents(plain), 1001L);
        plain.setAmount(null);
        Assert.assertEquals(AccountDeletionCommands.shareCents(plain), 0L);
    }

    // ------------------------------------------------------------------ fixtures

    private Person saved(final String first) throws IOException {
        final Person person = Person.builder()
                .first(first).last(RandomData.genAlpha(8))
                .email(first.toLowerCase() + "." + RandomData.genAlpha(10).toLowerCase(Locale.ROOT) + "@example.com")
                .build();
        Assert.assertTrue(dao.savePerson(person));
        return person;
    }

    private Organization savedOrg(final String name, final String contact, final Person admin) throws IOException {
        final Organization org = Organization.builder()
                .name(name + " " + RandomData.genAlpha(4))
                .contactEmail(contact)
                .adminIds(admin == null ? new ArrayList<>() : new ArrayList<>(List.of(admin.getId())))
                .created(LocalDateTime.now())
                .build();
        Assert.assertTrue(dao.saveOrganization(org));
        return org;
    }

    private void join(final Person person, final Organization org) throws IOException {
        Assert.assertTrue(dao.saveOrgMember(new OrgMember(org.getId(), person.getId(), LocalDateTime.now())));
        final Person fresh = dao.getPerson(person.getId(), Cached.NO).orElseThrow();
        final List<Organization.Id> orgs = new ArrayList<>(fresh.getOrgIds());
        orgs.add(org.getId());
        fresh.setOrgIds(orgs);
        Assert.assertTrue(dao.savePerson(fresh));
    }

    private Trip savedTrip(final String title, final int startInDays, final int endInDays, final Organization org,
            final Person... people) throws IOException {
        final List<Person.Id> ids = new ArrayList<>();
        for (final Person person : people) {
            ids.add(person.getId());
        }
        final Trip trip = Trip.builder()
                .id(UUID.randomUUID().toString())
                .title(title)
                .openToPublic(false)
                .startDate(LocalDateTime.now().plusDays(startInDays))
                .endDate(LocalDateTime.now().plusDays(endInDays))
                .people(ids)
                .build();
        trip.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    private void transaction(final Person person, final Organization org, final Transaction.TransactionType type,
            final float amount, final String category) throws IOException {
        final Transaction tx = new Transaction(null, person.getId(), null, Transaction.Type.Tx, type,
                LocalDateTime.now(), amount, category, null, null);
        tx.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao.saveTransaction(tx));
    }

    private ChatMessage sent(final Trip trip, final Person person, final String body) {
        final ChatCommands.SendResult result = chat.send(trip.getId(), person.getId(), body, null, null,
                actor(person));
        Assert.assertTrue(result.isOk(), result.getMessage());
        return result.getMessageObj();
    }

    private static AuditActor actor(final Person person) {
        return new AuditActor(person.getEmail(), person.getId().getValue());
    }
}
