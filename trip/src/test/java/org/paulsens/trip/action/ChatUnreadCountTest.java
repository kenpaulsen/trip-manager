package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The badge number: other people's messages after the reader's cursor (a chat with four new messages showed "1"
 * when only the flag existed, 2026-11-20).
 */
public class ChatUnreadCountTest {

    private String tripId;
    private ChatCommands chat;
    private Person.Id reader;
    private Person.Id writer;

    @BeforeMethod
    public void setUp() throws IOException {
        DAO.getInstance();
        tripId = UUID.randomUUID().toString();
        reader = person("Reader");
        writer = person("Writer");
        ChatTrips.save(tripId, "Unread trip", reader, writer);
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
    }

    private static Person.Id person(final String first) {
        return TestPeople.unreachable(first, "Unread");
    }

    private ChatMessage send(final Person.Id author, final String body) {
        final ChatCommands.SendResult sent =
                chat.send(tripId, author, body, null, null, new AuditActor("unread@test", author.getValue()));
        Assert.assertTrue(sent.isOk(), "send " + body);
        return sent.getMessageObj();
    }

    private int unreadFor(final Person.Id who) {
        return summaryFor(chat.myChatsCounted(who)).unreadCount();
    }

    private ChatCommands.ChatSummary summaryFor(final List<ChatCommands.ChatSummary> summaries) {
        return summaries.stream()
                .filter(summary -> tripId.equals(summary.channel().getTripId()))
                .findFirst()
                .orElseThrow();
    }

    /** Reads up to the writer's first message, so what follows is measured against a real cursor. */
    private void readerCaughtUp() {
        Assert.assertTrue(chat.markRead(tripId, reader, send(writer, "read up to here").getId()));
        Assert.assertEquals(unreadFor(reader), 0, "caught up");
    }

    @Test
    public void countsOtherPeoplesMessagesAfterTheCursor() {
        send(writer, "one");
        send(writer, "two");
        send(reader, "mine does not count");
        final ChatMessage last = send(writer, "three");

        Assert.assertEquals(unreadFor(reader), 1, "no cursor (never opened): the old dot");
        Assert.assertTrue(chat.markRead(tripId, reader, last.getId()));
        Assert.assertEquals(unreadFor(reader), 0, "caught up");

        send(writer, "four");
        send(reader, "mine still does not count");
        send(writer, "five");
        Assert.assertEquals(unreadFor(reader), 2, "two new from someone else since the cursor");
    }

    /**
     * The phantom badge (owner, 2026-12-26): the cursor lived in the cache alone and expired a week after the last
     * read, the chat's last activity never expires, and a missing cursor counts as one. So every quiet chat showed
     * "1 unread" a week after it was read, and again a week after that was cleared.
     */
    @Test
    public void aCursorTheCacheLostDoesNotMakeAReadChatUnread() {
        readerCaughtUp();
        forgetCachedCursor();
        Assert.assertEquals(unreadFor(reader), 0, "read, then quiet until the cache forgot: still read");

        forgetCachedCursor();
        send(writer, "one");
        send(writer, "two");
        Assert.assertEquals(unreadFor(reader), 2, "and what arrives later is counted from where they read, not as 1");
    }

    private void forgetCachedCursor() {
        final String channelId = chat.getChannel(tripId).getId().getValue();
        Assert.assertTrue(DAO.getInstance().getCacheClient()
                .removeKey(CacheKeys.chatCursorKey(channelId, reader.getValue())));
    }

    @Test
    public void readingGivesARosterMemberARowFlooredAtTheChannelsCreation() {
        final ChatMessage read = send(writer, "read up to here");
        final ChatChannel channel = chat.getChannel(tripId);
        Assert.assertTrue(chat.membershipRow(channel.getId(), reader).isEmpty(), "test setup: an implicit member");
        Assert.assertTrue(chat.markRead(tripId, reader, read.getId()));

        final ChatMembership row = chat.membershipRow(channel.getId(), reader).orElseThrow();
        Assert.assertEquals(row.getLastReadMessageId(), read.getId());
        Assert.assertEquals(row.getJoinedAt(), channel.getCreated(),
                "never the moment of the read: that would hide everything earlier once history is limited");
        Assert.assertTrue(row.isJoined());
        Assert.assertFalse(row.isGuest());
    }

    /** A row puts someone on the roster, in @all and in the digest: only posting does that for an outsider. */
    @Test
    public void readingCreatesNoRowForSomeoneOffTheRoster() {
        send(writer, "the first message creates the channel");
        final ChatChannel channel = chat.getChannel(tripId);
        final Trip trip = DAO.getInstance().getTrip(tripId, Cached.NO).orElseThrow();
        final Instant now = Instant.now();

        Assert.assertEquals(ChatJoin.byReading(channel, trip, reader, now), channel.getCreated());
        Assert.assertNull(ChatJoin.byReading(channel, trip, person("Relative"), now), "family, tripView, site admin");
        Assert.assertNull(ChatJoin.byReading(channel, null, reader, now), "no trip, no roster");
    }

    /** With history limited, joinedAt is how far back a reader sees, and a read receipt must not set it. */
    @Test
    public void readingCreatesNoRowWhileHistoryIsLimited() {
        final ChatMessage read = send(writer, "read up to here");
        final ChatChannel open = chat.getChannel(tripId);
        final ChatChannel limited = open.withSettings(
                open.getSettings().toBuilder().fullHistoryForNewMembers(false).build());
        Assert.assertTrue(DAO.getInstance().saveChatChannel(limited));
        final Trip trip = DAO.getInstance().getTrip(tripId, Cached.NO).orElseThrow();
        Assert.assertNull(ChatJoin.byReading(limited, trip, reader, Instant.now()));

        chat.markRead(tripId, reader, read.getId());

        Assert.assertTrue(chat.membershipRow(open.getId(), reader).isEmpty(),
                "a row floored at the channel's creation would hand a newcomer the whole history");
    }

    @Test
    public void aCaughtUpWriterHasNoneOfTheirOwn() {
        final ChatMessage mine = send(writer, "hello");
        Assert.assertTrue(chat.markRead(tripId, writer, mine.getId()));

        Assert.assertEquals(unreadFor(writer), 0);
    }

    @Test
    public void theUncountedListShowsTheDotAndReadsNoRows() {
        readerCaughtUp();
        Assert.assertEquals(summaryFor(chat.myChats(reader)).unreadCount(), 0, "caught up: nothing");
        send(writer, "one");
        send(writer, "two");
        final ChatCommands.ChatSummary dot = summaryFor(chat.myChats(reader));
        Assert.assertTrue(dot.unread());
        Assert.assertEquals(dot.unreadCount(), 1, "the web list and account deletion only need the dot");
        Assert.assertEquals(unreadFor(reader), 2);
    }

    @Test
    public void aDeletedMessageIsNotUnread() {
        readerCaughtUp();
        send(writer, "stays");
        final ChatMessage gone = send(writer, "deleted");
        Assert.assertTrue(chat.deleteMessage(tripId, gone.getId(),
                Caller.forActor(new AuditActor("unread@test", writer.getValue()))));
        Assert.assertEquals(unreadFor(reader), 1, "the tombstone is not counted");
    }

    @Test
    public void historyBeforeJoiningIsNotUnread() {
        readerCaughtUp();
        send(writer, "before joining one");
        final ChatMessage before = send(writer, "before joining two");
        final ChatChannel channel = chat.getChannel(tripId);
        final Instant joined = before.getSentAt().plusMillis(1);
        Assert.assertTrue(DAO.getInstance().saveChatMembership(
                ChatMembership.joining(channel.getId(), reader, joined)));
        Assert.assertTrue(DAO.getInstance().saveChatChannel(channel.withSettings(
                channel.getSettings().toBuilder().fullHistoryForNewMembers(false).build())));
        Assert.assertEquals(unreadFor(reader), 0, "only what the feed would show them counts");
        waitPast(joined);
        send(writer, "after joining");
        Assert.assertEquals(unreadFor(reader), 1);
    }

    private static void waitPast(final Instant instant) {
        while (!Instant.now().isAfter(instant)) {
            Thread.onSpinWait();
        }
    }

    private ChatMessage saveDirect(final Person.Id author, final String body) {
        final ChatChannel channel = chat.getChannel(tripId);
        final ChatMessage draft = new ChatMessage(null, channel.getId(), author, null, ChatMessage.MessageKind.TEXT,
                body, null, List.of(), null, null, null, null, null, null, null);
        return DAO.getInstance().saveChatMessage(draft, channel, DAO.getInstance().getTrip(tripId, Cached.NO)
                .orElseThrow()).orElseThrow();
    }

    @Test
    public void aHundredOrMoreSinceTheCursorIsTheCap() {
        readerCaughtUp();
        for (int i = 0; i < ChatUnreadCounter.CAP + 20; i++) {
            saveDirect(writer, "flood " + i);
        }
        Assert.assertEquals(unreadFor(reader), ChatUnreadCounter.CAP, "the apps draw this as 99+");
    }

    @Test
    public void aFullPageReportsOnlyTheRowsThatPass() {
        readerCaughtUp();
        send(writer, "the only one from someone else");
        for (int i = 0; i < ChatUnreadCounter.CAP + 10; i++) {
            saveDirect(reader, "my own " + i);
        }
        Assert.assertEquals(unreadFor(reader), 1, "a full page is filtered before anything is reported");
    }

    @Test
    public void countingNeverRefillsTheHotBuffer() {
        final ChatMessage read = send(writer, "old");
        Assert.assertTrue(chat.markRead(tripId, reader, read.getId()));
        send(writer, "new");
        final String logKey = CacheKeys.chatLogKey(chat.getChannel(tripId).getId().getValue());
        final CacheClient cache = DAO.getInstance().getCacheClient();
        cache.removeKey(logKey);

        Assert.assertEquals(unreadFor(reader), 1);
        Assert.assertTrue(cache.getRangeByScore(logKey, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, false, 10)
                .isEmpty(), "a count is not a poll: it must not repopulate the buffer");
    }
}
