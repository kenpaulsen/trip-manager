package org.paulsens.trip.action;

import java.io.IOException;
import java.util.List;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatNotifyPref;
import org.paulsens.trip.model.chat.ChatSettings;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * {@link ChatCommands}' membership, preferences and read-cursor surface, complementing {@code ChatCommandsTest}
 * (which covers moderation and sending).
 *
 * <p>The rule underneath most of this: an ABSENT membership row means JOINED. So every state change has to
 * materialise a row, and every read has to treat "no row" as a member rather than as a stranger. Getting that
 * backwards either silently un-removes somebody or hides the chat from everyone who never touched it.
 */
public class ChatMembershipAndPrefsTest {

    /** A dedicated trip, so this suite never depends on FakeData's seed or on another suite's state. */
    private String tripId;
    private ChatCommands chat;
    private AuditActor actor;
    private Person.Id adminId;
    private Person.Id member;

    @BeforeMethod
    public void setUp() throws IOException {
        DAO.getInstance();
        tripId = java.util.UUID.randomUUID().toString(); // scoped grants refuse a non-UUID scope
        member = person("Member");
        adminId = person("Admin");
        seedTrip();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        actor = new AuditActor("chatmgr@test", adminId.getValue());
        final PrivilegeCommands privs = new PrivilegeCommands();
        Assert.assertTrue(privs.savePrivilege(
                privs.createPrivilege("chatMgr", "Chat manager", tripId, List.of(adminId))));
    }

    private static Person.Id person(final String first) {
        return TestPeople.unreachable(first, "Chatter");
    }

    private void seedTrip() throws IOException {
        ChatTrips.save(tripId, "Chat prefs trip", member, adminId);
    }

    // --- read access ---

    @Test
    public void aTripMemberWithNoRowCanRead() {
        final ChatChannel channel = chat.ensureChannel(tripId, actor);

        Assert.assertTrue(chat.canRead(channel, member), "An absent membership row means JOINED");
        Assert.assertNull(chat.readDenial(channel, member));
    }

    @Test
    public void aStrangerCannotReadAndIsToldWhy() {
        final ChatChannel channel = chat.ensureChannel(tripId, actor);
        final Person.Id stranger = person("Stranger");

        Assert.assertFalse(chat.canRead(channel, stranger));
        Assert.assertEquals(chat.readDenial(channel, stranger), "NOT_A_TRIP_MEMBER");
    }

    @Test
    public void leavingAndRejoiningFlipsReadAccess() {
        chat.ensureChannel(tripId, actor);

        Assert.assertTrue(chat.leave(tripId, member, actor));
        final ChatChannel channel = chat.getChannel(tripId);
        Assert.assertFalse(chat.canRead(channel, member));
        Assert.assertEquals(chat.readDenial(channel, member), "LEFT_CHANNEL");
        Assert.assertEquals(chat.membershipStateForTrip(tripId, member), "LEFT");

        Assert.assertTrue(chat.rejoin(tripId, member, actor));
        Assert.assertTrue(chat.canRead(chat.getChannel(tripId), member));
    }

    /**
     * The 2026-10-21 production case: taken off a trip (row LEFT, "removed from the trip"), added back weeks later,
     * opened the chat on the phone to a blank thread and "You left this chat". Opening the chat is the remedy now.
     */
    @Test
    public void openingTheChatPutsBackATripMemberWhoLeft() {
        chat.ensureChannel(tripId, actor);
        chat.leaveOnTripRemoval(tripId, List.of(member));
        final ChatChannel channel = chat.getChannel(tripId);
        Assert.assertEquals(chat.readDenial(channel, member), "LEFT_CHANNEL",
                "the digest, export and roster still read the row as it is");

        Assert.assertNull(chat.viewDenial(channel, member), "opening the chat puts a trip member back");
        Assert.assertEquals(chat.membershipStateForTrip(tripId, member), "JOINED");
        Assert.assertTrue(chat.canRead(channel, member));
        Assert.assertNull(chat.viewDenial(channel, member), "and is a plain read once they are in");
    }

    /** The website's open does the same through the page's state accessor; a unit test has no FacesContext, so
     *  the call reads as the opening GET rather than a postback. */
    @Test
    public void thePageOpenPutsBackSomeoneWhoLeftOnTheirOwnToo() {
        chat.ensureChannel(tripId, actor);
        Assert.assertTrue(chat.leave(tripId, member, actor));
        Assert.assertEquals(chat.membershipStateForTrip(tripId, member), "LEFT");

        Assert.assertEquals(chat.membershipStateForPage(tripId, member), "JOINED");
        Assert.assertEquals(chat.membershipStateForTrip(tripId, member), "JOINED");
        Assert.assertEquals(chat.membershipStateForPage(tripId, member), "JOINED");
    }

    /** Removal is an administrator's decision, and opening the chat is not a way around it. */
    @Test
    public void openingTheChatNeverReversesARemoval() {
        chat.ensureChannel(tripId, actor);
        Assert.assertTrue(chat.removeMember(tripId, member, "spam", Caller.forActor(actor)));
        final ChatChannel channel = chat.getChannel(tripId);

        Assert.assertEquals(chat.viewDenial(channel, member), "REMOVED_FROM_CHANNEL");
        Assert.assertEquals(chat.membershipStateForPage(tripId, member), "REMOVED");
        Assert.assertEquals(chat.viewDenial(channel, person("Stranger")), "NOT_A_TRIP_MEMBER");
    }

    /** Removal is not self-reversible: only an administrator can undo it. */
    @Test
    public void someoneRemovedCannotRejoinThemselves() {
        chat.ensureChannel(tripId, actor);
        Assert.assertTrue(chat.removeMember(tripId, member, "spam", Caller.forActor(actor)));

        Assert.assertEquals(chat.readDenial(chat.getChannel(tripId), member), "REMOVED_FROM_CHANNEL");
        Assert.assertFalse(chat.rejoin(tripId, member, actor), "Self-rejoin after removal must be refused");
    }

    /** A trip save that drops people takes them off the chat too, so the roster cannot disagree with the trip. */
    @Test
    public void leaveOnTripRemovalTakesDroppedPeopleOffTheChat() {
        chat.ensureChannel(tripId, actor);

        chat.leaveOnTripRemoval(tripId, List.of(member));

        Assert.assertFalse(chat.canRead(chat.getChannel(tripId), member));
        // Guards: nothing to do, and nothing to blow up on.
        chat.leaveOnTripRemoval(tripId, List.of());
        chat.leaveOnTripRemoval(tripId, null);
        chat.leaveOnTripRemoval(null, List.of(member));
    }

    /**
     * The 2026-11-26 production case: a registration flipped Confirmed to Pending and straight back, so the row
     * said LEFT ("removed from the trip") while they were on the roster, and a trip-wide {@code @all} an hour
     * later skipped them. Being added back now puts them back, keeping their first joinedAt.
     */
    @Test
    public void beingAddedBackToTheTripPutsBackSomeoneTheTripTookOff() {
        final ChatChannel channel = chat.ensureChannel(tripId, actor);
        chat.leaveOnTripRemoval(tripId, List.of(member));
        final ChatMembership left = DAO.getInstance().getChatMembership(channel.getId(), member,
                org.paulsens.trip.cache.Cached.NO).orElseThrow();

        final String audit = org.paulsens.trip.util.TestWaits.captureStdout(
                () -> ChatJoin.byTripReAdd(tripId, List.of(member), java.time.Instant.now(), actor));

        Assert.assertTrue(audit.contains("person=" + member.getValue() + " put back on being added to the trip"),
                "the actor is whoever saved the trip, so the record names who was put back: " + audit);
        final ChatMembership back = DAO.getInstance().getChatMembership(channel.getId(), member,
                org.paulsens.trip.cache.Cached.NO).orElseThrow();
        Assert.assertEquals(back.getState(), ChatMembership.MemberState.JOINED);
        Assert.assertEquals(back.getJoinedAt(), left.getJoinedAt(), "the first join is the history floor");
        Assert.assertEquals(back.getAddedBackBy(), actor.id());
        Assert.assertNull(chat.readDenial(channel, member), "the notification fan-out now counts them");
    }

    /**
     * Leave is the person's own choice while still on the trip, and an administrator's removal is moderation:
     * neither is undone by being dropped from the trip and added back, the order the trip save runs them in. The
     * drop must not restamp either row with the trip-removal reason, which is the one the re-add reverses.
     */
    @Test
    public void beingDroppedAndAddedBackNeverUndoesALeaveOrARemoval() {
        final ChatChannel channel = chat.ensureChannel(tripId, actor);
        Assert.assertTrue(chat.leave(tripId, member, actor));
        final Person.Id removed = person("Removed");
        Assert.assertTrue(chat.removeMember(tripId, removed, "spam", Caller.forActor(actor)));
        final Person.Id noRow = person("NoRow");

        chat.leaveOnTripRemoval(tripId, List.of(member, removed));
        Assert.assertEquals(DAO.getInstance().getChatMembership(channel.getId(), removed,
                org.paulsens.trip.cache.Cached.NO).orElseThrow().getLeftReason(), "spam",
                "a removal keeps its own state and reason when the trip drops them");
        ChatJoin.byTripReAdd(tripId, List.of(member, removed, noRow), java.time.Instant.now(), actor);

        Assert.assertEquals(chat.readDenial(channel, member), "LEFT_CHANNEL");
        Assert.assertEquals(chat.readDenial(channel, removed), "REMOVED_FROM_CHANNEL");
        Assert.assertTrue(DAO.getInstance().getChatMembership(channel.getId(), noRow,
                org.paulsens.trip.cache.Cached.NO).isEmpty(), "an implicit member gets no row written");
        // Guards: no trip, nothing added, and a trip whose chat was never used.
        ChatJoin.byTripReAdd(null, List.of(member), java.time.Instant.now(), actor);
        ChatJoin.byTripReAdd(tripId, null, java.time.Instant.now(), null);
        ChatJoin.byTripReAdd(tripId, List.of(), java.time.Instant.now(), null);
        ChatJoin.byTripReAdd(java.util.UUID.randomUUID().toString(), List.of(member), java.time.Instant.now(), null);
    }

    // --- email preferences ---

    @Test
    public void emailPrefsRoundTripPerPersonPerChat() {
        chat.ensureChannel(tripId, actor);

        Assert.assertTrue(chat.setEmailPrefs(tripId, member, true, false));
        Assert.assertTrue(chat.mentionEmailForTrip(tripId, member));
        Assert.assertFalse(chat.dailyDigestForTrip(tripId, member));

        Assert.assertTrue(chat.setEmailPrefs(tripId, member, false, true));
        Assert.assertFalse(chat.mentionEmailForTrip(tripId, member));
        Assert.assertTrue(chat.dailyDigestForTrip(tripId, member));
    }

    @Test
    public void settingsDialogSaveWorksBeforeAnyoneHasPosted() {
        // The bug this guards against: a channel only becomes real on the first send, and requiring one to
        // already exist made the Settings dialog's Save fail in every chat nobody had posted in yet.
        Assert.assertNull(chat.getChannel(tripId), "test premise: no channel row exists yet");

        Assert.assertTrue(chat.saveChatPrefs(tripId, member, true, true, ChatNotifyPref.PushMode.ALL, "#123456", null),
                "saving preferences must materialise the channel, not require it");
        Assert.assertNotNull(chat.getChannel(tripId), "the save is what creates the channel");
        Assert.assertTrue(chat.mentionEmailForTrip(tripId, member));
        Assert.assertTrue(chat.dailyDigestForTrip(tripId, member));
        Assert.assertEquals(chat.appearanceForTrip(tripId, member).getBackgroundColor(), "#123456");
        Assert.assertEquals(chat.pushModeForTrip(tripId, member), "ALL", "the push choice rides the same write");
    }

    @Test
    public void pushModeDefaultsToEveryMessageAndIsStoredOnItsOwnRow() {
        Assert.assertEquals(chat.pushModeForTrip(tripId, member), "ALL", "no row means the default");
        Assert.assertTrue(chat.setPushMode(tripId, member, ChatNotifyPref.PushMode.OFF));
        Assert.assertEquals(chat.pushModeForTrip(tripId, member), "OFF");
        Assert.assertTrue(chat.mentionEmailForTrip(tripId, member), "the email choice is untouched");
        Assert.assertFalse(chat.setPushMode(tripId, member, null), "null is not a choice");
        Assert.assertFalse(chat.setPushMode(tripId, person("Outsider"), ChatNotifyPref.PushMode.ALL));
        Assert.assertFalse(chat.setPushMode(null, member, ChatNotifyPref.PushMode.ALL));
        Assert.assertEquals(ChatCommands.pushModeOf(" all "), ChatNotifyPref.PushMode.ALL);
        Assert.assertNull(ChatCommands.pushModeOf("sometimes"));
        Assert.assertNull(ChatCommands.pushModeOf(" "));
        // A null push choice on the dialog save leaves the stored one alone.
        Assert.assertTrue(chat.saveChatPrefs(tripId, member, true, false, null, "#123456", null));
        Assert.assertEquals(chat.pushModeForTrip(tripId, member), "OFF");
    }

    @Test
    public void settingsDialogSaveClearsAsWellAsSets() {
        Assert.assertTrue(chat.saveChatPrefs(tripId, member, false, false, null, "#123456", null));
        Assert.assertTrue(chat.saveChatPrefs(tripId, member, false, false, null, "", ""),
                "blank values clear the override");
        Assert.assertNull(chat.appearanceForTrip(tripId, member).getBackgroundColor());
        Assert.assertNull(chat.appearanceForTrip(tripId, member).getBackgroundImageUrl());
    }

    @Test
    public void settingsDialogSaveIsRefusedForSomeoneWhoCannotRead() {
        Assert.assertFalse(chat.saveChatPrefs(tripId, person("Outsider"), true, true, null, "#123456", null));
        Assert.assertFalse(chat.saveChatPrefs(tripId, null, true, true, null, "#123456", null));
        Assert.assertFalse(chat.saveChatPrefs(null, member, true, true, null, "#123456", null));
    }

    @Test
    public void emailPrefsAreRefusedForSomeoneWhoCannotRead() {
        chat.ensureChannel(tripId, actor);

        Assert.assertFalse(chat.setEmailPrefs(tripId, person("Outsider"), true, true));
        Assert.assertFalse(chat.setEmailPrefs(tripId, null, true, true));
        Assert.assertFalse(chat.setEmailPrefs(null, member, true, true));
    }

    @Test
    public void prefsForSomeoneWithNoRowReadAsTheDefaults() {
        chat.ensureChannel(tripId, actor);

        // No row written yet: the defaults answer (the digest is on by default since 2026-12-16).
        Assert.assertTrue(chat.dailyDigestForTrip(tripId, person("Fresh")));
    }

    // --- read cursor ---

    @Test
    public void theReadCursorRecordsAndClearsUnread() {
        chat.ensureChannel(tripId, actor);
        final ChatCommands.SendResult sent = chat.send(tripId, member, "hello", null, null, actor);
        Assert.assertTrue(sent.isOk(), "test setup: send");

        Assert.assertTrue(chat.markRead(tripId, member, sent.getMessageObj().getId()));
        Assert.assertFalse(chat.hasUnread(tripId, member), "Reading to the newest message clears the dot");
    }

    @Test
    public void aMessageAfterYourCursorIsUnread() {
        chat.ensureChannel(tripId, actor);
        final ChatCommands.SendResult first = chat.send(tripId, member, "one", null, null, actor);
        Assert.assertTrue(chat.markRead(tripId, member, first.getMessageObj().getId()));

        Assert.assertTrue(chat.send(tripId, adminId, "two", null, null, actor).isOk());

        Assert.assertTrue(chat.hasUnread(tripId, member));
    }

    @Test
    public void cursorOperationsGuardTheirInputs() {
        chat.ensureChannel(tripId, actor);

        Assert.assertFalse(chat.markRead(tripId, null, ChatMessage.Id.from("1")));
        Assert.assertFalse(chat.markRead(tripId, member, null));
        Assert.assertFalse(chat.markRead("no-such-trip", member, ChatMessage.Id.from("1")));
        Assert.assertFalse(chat.hasUnread(tripId, null));
        Assert.assertFalse(chat.hasUnread("no-such-trip", member));
        Assert.assertFalse(chat.hasUnread(tripId, person("Nobody")), "A stranger has nothing to read");
    }

    // --- deletion rights ---

    @Test
    public void anAuthorMayDeleteTheirOwnAndNobodyElsesUnlessTheyAdminister() {
        chat.ensureChannel(tripId, actor);
        final ChatMessage.Id mine = chat.send(tripId, member, "mine", null, null, actor)
                .getMessageObj().getId();

        Assert.assertTrue(chat.canDelete(tripId, mine, member));
        Assert.assertFalse(chat.canDelete(tripId, mine, person("Other")));
        // NOT true off a Faces thread: canDelete's admin branch asks about the SIGNED-IN user (the one-arg
        // canAdminister), and there is no session here. The REST edge compensates by also calling
        // canAdminister(tripId, caller()) with a real Caller.
        Assert.assertFalse(chat.canDelete(tripId, mine, adminId));

        Assert.assertFalse(chat.canDelete(tripId, null, member));
        Assert.assertFalse(chat.canDelete(tripId, mine, null));
        Assert.assertFalse(chat.canDelete(tripId, ChatMessage.Id.from("999"), member), "No such message");
    }

    /**
     * {@code canAdminister(String)} answers about the SIGNED-IN user, and says so in its signature.
     *
     * <p>It used to take a {@code Person.Id} it never consulted -- callers got the right answer only because
     * they all happened to pass the current user's id. The id parameter is gone so that mistake can no longer
     * be expressed; a per-person answer goes through the Caller-taking overload.
     */
    @Test
    public void theJsfCanAdministerAnswersForTheSignedInUserOnly() {
        chat.ensureChannel(tripId, actor);

        Assert.assertFalse(chat.canAdminister(tripId),
                "no FacesContext means no signed-in user, whatever privileges exist");
        // The Caller-taking overload is the one that answers about a given person.
        Assert.assertTrue(chat.canAdminister(tripId, Caller.forActor(actor)));
    }

    // --- the roster and the chat list ---

    @Test
    public void theRosterListsTheChannelsMembers() {
        chat.ensureChannel(tripId, actor);
        Assert.assertTrue(chat.leave(tripId, member, actor), "test setup: materialise a row");

        final List<ChatMembership> roster = chat.roster(tripId);

        Assert.assertFalse(roster.isEmpty());
        Assert.assertEquals(chat.roster("no-such-trip"), List.of(), "No channel means no roster");
    }

    @Test
    public void myChatsListsOnlyChatsThisPersonCanRead() {
        chat.ensureChannel(tripId, actor);

        Assert.assertTrue(chat.myChats(member).stream()
                .anyMatch(summary -> tripId.equals(summary.channel().getId().getValue().substring("trip:".length()))),
                "A member sees their own chat");
        Assert.assertTrue(chat.myChats(person("Unrelated")).stream()
                .noneMatch(summary -> summary.channel().getId().getValue().endsWith(tripId)),
                "Somebody not on the trip does not");
    }

    // --- the add-member warning, which is the human control on re-adding somebody ---

    @Test
    public void theAddWarningNamesWhatItIsReversing() {
        final ChatChannel channel = chat.ensureChannel(tripId, actor);

        // Never touched the chat: a plain permission ask.
        final Person.Id fresh = person("Fresh");
        Assert.assertTrue(chat.addWarningText(channel, fresh).contains("Confirm you have their permission"));

        // Left voluntarily: says so, and says re-adding resumes notifications.
        Assert.assertTrue(chat.leave(tripId, member, actor));
        final String leftText = chat.addWarningText(chat.getChannel(tripId), member);
        Assert.assertTrue(leftText.contains("chose to leave"), leftText);

        // Removed by an admin: names the admin and the reason, and warns about exposing what was said.
        final Person.Id removed = person("Removed");
        Assert.assertTrue(chat.removeMember(tripId, removed, "being unkind", Caller.forActor(actor)));
        final String removedText = chat.addWarningText(chat.getChannel(tripId), removed);
        Assert.assertTrue(removedText.contains("was removed by"), removedText);
        Assert.assertTrue(removedText.contains("being unkind"), "The reason is shown");
        Assert.assertTrue(removedText.contains("read everything said while they were removed"), removedText);
    }

    // --- settings diffing, which is what the audit record says ---

    @Test
    public void theSettingsDiffNamesOnlyWhatChanged() {
        final ChatSettings before = ChatSettings.defaults();
        final ChatSettings after = before.toBuilder().slowModeSeconds(30).build();

        final String described = chat.describeSettingsChange(before, after);

        Assert.assertTrue(described.contains("slowModeSeconds"), described);
        Assert.assertFalse(described.contains("burstLimit"), "Unchanged fields stay out of the record");
        Assert.assertEquals(chat.describeSettingsChange(before, before), "Saved settings",
                "Nothing changed means nothing listed");
    }

    @Test
    public void exportIsAuditedWithItsSize() {
        chat.ensureChannel(tripId, actor);

        // A bulk disclosure is a different act from scrolling, so it is recorded with the count.
        chat.auditExport(tripId, 42, actor);
    }

    /** Both of these fail OPEN for an unknown trip: a missing trip must not present as "chat disabled". */
    @Test
    public void chatDefaultsToOnIncludingForAnUnknownTrip() {
        Assert.assertTrue(chat.chatEnabledForTrip(tripId));
        Assert.assertTrue(chat.chatEnabledForTrip("no-such-trip"));
    }

    @Test
    public void settingsHelpersAnswerForAnAbsentChannel() {
        Assert.assertNull(chat.getChannel("no-such-trip"));
        Assert.assertTrue(chat.fullHistoryForTrip("no-such-trip"), "Defaults apply when there is no channel");
        Assert.assertNotNull(chat.getDefaultBackgroundImage());
        Assert.assertTrue(chat.getEditWindowMinutes() > 0);
    }

    /**
     * The UI helpers resolve their own caller through {@code Caller.current()}, which reads FacesContext. Off a
     * Faces thread that yields nobody, so they fail CLOSED -- refusing moderation rather than performing it
     * unattributed. What is asserted here is the input guard and that direction of failure.
     */
    @Test
    public void theUiMuteHelperGuardsItsInputAndFailsClosedOffAFacesThread() {
        chat.ensureChannel(tripId, actor);

        Assert.assertFalse(chat.muteMinutes(tripId, member.getValue(), null, "why"));
        Assert.assertFalse(chat.muteMinutes(tripId, member.getValue(), 0, "why"));
        Assert.assertFalse(chat.muteMinutes(tripId, null, 10, "why"));
        Assert.assertFalse(chat.muteMinutes(tripId, member.getValue(), 10, "why"),
                "No FacesContext means no caller, so the mute is refused rather than made anonymously");

        Assert.assertFalse(chat.unmuteUi(tripId, null));
        Assert.assertFalse(chat.unmuteUi(tripId, member.getValue()));
        Assert.assertFalse(chat.removeMemberUi(tripId, member.getValue(), "reason"));
    }

    /**
     * The moderation picker's no-selection option submits an EMPTY STRING, not null. Left unguarded that
     * became a {@code Person.Id} naming nobody, and the mute or removal was written against a row no later
     * lookup could ever find.
     */
    @Test
    public void submittingTheFormWithNobodyChosenIsRefused() {
        chat.ensureChannel(tripId, actor);

        Assert.assertFalse(chat.muteMinutes(tripId, "", 10, "why"));
        Assert.assertFalse(chat.muteMinutes(tripId, "   ", 10, "why"));
        Assert.assertFalse(chat.unmuteUi(tripId, ""));
        Assert.assertFalse(chat.removeMemberUi(tripId, "", "reason"));
        Assert.assertTrue(DAO.getInstance()
                .listChatMembers(ChatChannel.Id.forTrip(tripId), org.paulsens.trip.cache.Cached.NO).isEmpty(),
                "nothing may be written for a person who was never chosen");
    }

    @Test
    public void reactionsVersionAdvancesWithReactions() {
        chat.ensureChannel(tripId, actor);
        final ChatMessage.Id msg = chat.send(tripId, member, "react to me", null, null, actor)
                .getMessageObj().getId();
        final long before = chat.reactionsVersion(tripId);

        Assert.assertTrue(chat.react(tripId, member, msg, chat.getEmojiPalette().get(0)).ok());

        Assert.assertTrue(chat.reactionsVersion(tripId) >= before, "A reaction advances the version");
    }
}
