package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.ForwardingCacheClient;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;

/**
 * The read cursor's durable copy on the {@code chat_members} row (owner, 2026-12-26). The cursor used to live in the
 * cache alone under a one-week TTL, so every quiet chat showed "1 unread" a week after it was read. The row is the
 * fallback, and because it also authorizes, the write that carries a cursor must never be able to undo a removal.
 */
public class ChatCursorStoreTest {

    private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
    private static final ChatChannel.Id CHANNEL = ChatChannel.Id.forTrip("cursor-trip");
    private static final Person.Id ME = Person.Id.from("reader-1");
    private static final ChatMessage.Id FIRST = ChatMessage.Id.of(1_780_000_000_000L);
    private static final ChatMessage.Id SECOND = ChatMessage.Id.of(1_780_000_060_000L);

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private CountingPersistence persistence;
    private InMemoryCacheClient cache;
    private ChatDAO dao;

    /** Counts the table's point reads and puts, and can run something right after the next read or the next put. */
    private static final class CountingPersistence extends InMemoryPersistence {
        private int reads;
        private int puts;
        private Runnable afterNextRead;
        private Runnable afterNextPut;

        @Override
        public GetItemResponse getItem(final Consumer<GetItemRequest.Builder> request) {
            final GetItemResponse response = super.getItem(request);
            reads++;
            final Runnable racing = afterNextRead;
            afterNextRead = null;
            if (racing != null) {
                racing.run();
            }
            return response;
        }

        @Override
        public PutItemResponse putItem(final Consumer<PutItemRequest.Builder> request) {
            final Runnable racing = afterNextPut;
            afterNextPut = null;
            final PutItemResponse response = super.putItem(request);
            puts++;
            if (racing != null) {
                racing.run();
            }
            return response;
        }
    }

    /**
     * Records each read that renews a key's time and each separate renewal, and can run something right after the
     * next read that finds no value.
     */
    private static final class ObservedCache extends ForwardingCacheClient {
        private final List<Object> renewed = new ArrayList<>();
        private final List<String> expired = new ArrayList<>();
        private Runnable afterNextMiss;

        ObservedCache(final InMemoryCacheClient delegate) {
            super(delegate);
        }

        @Override
        public Optional<String> getValueAndRenew(final String key, final Duration ttl) {
            final Optional<String> value = super.getValueAndRenew(key, ttl);
            renewed.add(key);
            renewed.add(ttl);
            final Runnable racing = afterNextMiss;
            if (value.isEmpty() && racing != null) {
                afterNextMiss = null;
                racing.run();
            }
            return value;
        }

        @Override
        public boolean expire(final String key, final Duration ttl) {
            expired.add(key);
            return super.expire(key, ttl);
        }
    }

    @BeforeMethod
    public void setUp() {
        persistence = new CountingPersistence();
        cache = new InMemoryCacheClient();
        dao = new ChatDAO(mapper, persistence, cache);
    }

    private void forgetCachedCursor() {
        Assert.assertTrue(cache.removeKey(CacheKeys.chatCursorKey(CHANNEL.getValue(), ME.getValue())));
    }

    private ChatMembership storedRow() {
        return dao.getMembership(CHANNEL, ME).orElse(null);
    }

    @Test
    public void aCursorTheCacheLostIsReadBackFromTheRow() {
        Assert.assertTrue(dao.saveMembership(ChatMembership.joining(CHANNEL, ME, CREATED)));
        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null));
        Assert.assertEquals(storedRow().getLastReadMessageId(), FIRST, "the row carries the cursor");

        forgetCachedCursor();

        Assert.assertEquals(dao.getCursor(CHANNEL, ME).orElse(null), FIRST, "expired from the cache: the row answers");
        Assert.assertEquals(cache.getValue(CacheKeys.chatCursorKey(CHANNEL.getValue(), ME.getValue())).orElse(null),
                FIRST.getValue(), "and the cache holds it again, so the next read is one cache hit");
    }

    @Test
    public void aReaderWithNoRowGetsOneOnlyWhenTheCallerGivesItsFloor() {
        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null), "the cache copy alone still counts as read");
        Assert.assertNull(storedRow(), "no floor: no row, or reading would put a family member on the roster");
        Assert.assertEquals(persistence.reads, 0, "and no table call at all for them");
        forgetCachedCursor();
        Assert.assertTrue(dao.getCursor(CHANNEL, ME).isEmpty(), "nothing durable to fall back on");

        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, SECOND, CREATED));
        final ChatMembership row = storedRow();
        Assert.assertEquals(row.getLastReadMessageId(), SECOND);
        Assert.assertEquals(row.getJoinedAt(), CREATED, "floored where the caller said, never at the read");
        Assert.assertTrue(row.isJoined());
        Assert.assertFalse(row.isGuest(), "a row made by reading is never a grant");
    }

    @Test
    public void onlyACursorThatMovedReachesTheTable() {
        Assert.assertTrue(dao.saveMembership(ChatMembership.joining(CHANNEL, ME, CREATED)));
        final int putsBefore = persistence.puts;

        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null));
        Assert.assertEquals(persistence.puts, putsBefore + 1, "a newly read message: one put");
        Assert.assertEquals(persistence.reads, 1, "after one consistent read of the row it replaces");

        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null));
        forgetCachedCursor();
        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null), "re-sent after the cache lost it");
        Assert.assertEquals(persistence.puts, putsBefore + 1, "the same cursor again writes nothing");
        Assert.assertEquals(persistence.reads, 1, "and reads nothing: the cached row already says so");
    }

    /**
     * The other half of that race, which the table's condition cannot see: the removal reaches the table and the
     * cache right AFTER this write's put went through. A cached row written after the put would land on top of
     * it, and the gates read the cache, so the removed person would stay in until the partition reloaded.
     */
    @Test
    public void aRemovalRightAfterThePutIsNotCachedOver() {
        final ChatMembership joined = ChatMembership.joining(CHANNEL, ME, CREATED);
        Assert.assertTrue(dao.saveMembership(joined));
        persistence.afterNextPut = () -> dao.saveMembership(joined.withRemoved(CREATED, "spam", "admin"));

        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null));

        Assert.assertEquals(storedRow().getState(), ChatMembership.MemberState.REMOVED,
                "what the read and post gates are told is the removal, not the row the cursor was written on");
    }

    /**
     * The cursor is the client's own string. On the row it would sit beside what authorizes, and a huge one would
     * leave no room in the item for the reason and date a mute or a removal adds.
     */
    @Test
    public void onlyAMessageIdIsStoredAsACursor() {
        Assert.assertTrue(dao.saveMembership(ChatMembership.joining(CHANNEL, ME, CREATED)));
        final int putsBefore = persistence.puts;

        Assert.assertFalse(dao.saveCursor(CHANNEL, ME, ChatMessage.Id.from("9".repeat(300_000)), CREATED));
        Assert.assertFalse(dao.saveCursor(CHANNEL, ME, ChatMessage.Id.from("garbage"), CREATED));
        Assert.assertFalse(dao.saveCursor(CHANNEL, ME, ChatMessage.Id.from("42"), CREATED), "not the 13-digit form");

        Assert.assertEquals(persistence.puts, putsBefore, "nothing reached the table");
        Assert.assertNull(storedRow().getLastReadMessageId());
        Assert.assertTrue(dao.getCursor(CHANNEL, ME).isEmpty(), "nor the cache");
    }

    /**
     * A badge poll that misses the cache reads the row; the chat screen's read receipt for a newer message lands;
     * then the poll puts back what it read. Overwriting would leave the older cursor in the cache, which outranks
     * the row and is renewed by every poll: the chat just read would show unread again.
     */
    @Test
    public void puttingTheRowsCursorBackDoesNotOverwriteANewerOne() {
        final ObservedCache observed = new ObservedCache(cache);
        final ChatDAO observedDao = new ChatDAO(mapper, persistence, observed);
        Assert.assertTrue(observedDao.saveMembership(ChatMembership.joining(CHANNEL, ME, CREATED)));
        Assert.assertTrue(observedDao.saveCursor(CHANNEL, ME, FIRST, null));
        forgetCachedCursor();
        // Only the receipt's cache write, which is what lands first: the row this read is about to load still
        // says FIRST, so an unconditional put-back would write FIRST over SECOND.
        final String key = CacheKeys.chatCursorKey(CHANNEL.getValue(), ME.getValue());
        observed.afterNextMiss = () -> cache.putValue(key, SECOND.getValue(), CacheKeys.CHAT_CURSOR_TTL);

        Assert.assertEquals(observedDao.getCursor(CHANNEL, ME).orElse(null), FIRST, "test setup: the row answered");

        Assert.assertEquals(observedDao.getCursor(CHANNEL, ME).orElse(null), SECOND, "the newer cursor stands");
    }

    /**
     * The race the conditional put exists for: an administrator removes someone between this write's read of the
     * row and its put. A plain put would store JOINED again, and an absent or JOINED row lets them straight back in.
     */
    @Test
    public void aRemovalThatLandsUnderTheWriteIsNotUndone() {
        final ChatMembership joined = ChatMembership.joining(CHANNEL, ME, CREATED);
        Assert.assertTrue(dao.saveMembership(joined));
        persistence.afterNextRead = () -> dao.saveMembership(joined.withRemoved(CREATED, "spam", "admin"));

        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null), "still read, as far as the cache goes");

        final ChatMembership row = storedRow();
        Assert.assertEquals(row.getState(), ChatMembership.MemberState.REMOVED, "the removal stands");
        Assert.assertNull(row.getLastReadMessageId(), "and the cursor write was dropped, not merged");
    }

    @Test
    public void aRowThatAppearsUnderACreateIsNotWrittenOver() {
        final ChatMembership removed =
                ChatMembership.joining(CHANNEL, ME, CREATED).withRemoved(CREATED, "spam", "admin");
        persistence.afterNextRead = () -> dao.saveMembership(removed);

        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, CREATED));

        Assert.assertEquals(storedRow().getState(), ChatMembership.MemberState.REMOVED,
                "an implicit member removed while their first read was being stored stays removed");
    }

    /**
     * The condition compares the stored TEXT. A row an older build wrote lacks fields this build writes, so
     * comparing against a re-serialized copy would never match and such a member's cursor would never be stored.
     */
    @Test
    public void aRowAnOlderBuildWroteStillTakesTheCursor() throws JsonProcessingException {
        final ChatMembership muted = ChatMembership.joining(CHANNEL, ME, CREATED)
                .withMute(CREATED.plusSeconds(60), "admin", "cool off");
        final String current = mapper.writeValueAsString(muted);
        final ObjectNode older = (ObjectNode) mapper.readTree(current);
        older.remove("guest");
        older.remove("invitedVia");
        final String olderJson = mapper.writeValueAsString(older);
        Assert.assertNotEquals(olderJson, current, "test setup: the stored text differs from today's");
        persistence.putItem(b -> b.tableName(ChatDAO.MEMBERS_TABLE).item(Map.of(
                ChatDAO.ATTR_CHANNEL_ID, AttributeValue.builder().s(CHANNEL.getValue()).build(),
                ChatDAO.ATTR_PERSON_ID, AttributeValue.builder().s(ME.getValue()).build(),
                ChatDAO.ATTR_CONTENT, AttributeValue.builder().s(olderJson).build())));

        Assert.assertTrue(dao.saveCursor(CHANNEL, ME, FIRST, null));

        final ChatMembership row = storedRow();
        Assert.assertEquals(row.getLastReadMessageId(), FIRST);
        Assert.assertEquals(row.getMutedBy(), "admin", "everything else on the row is as it was");
    }

    /**
     * Nobody sends a read receipt for a chat with nothing new in it, so the badge poll's own read is what keeps a
     * cursor alive, and what moves a key an older build wrote with a week to live onto three months.
     */
    @Test
    public void readingACursorRenewsItsTimeInTheCache() {
        final ObservedCache observed = new ObservedCache(cache);
        final ChatDAO observedDao = new ChatDAO(mapper, persistence, observed);
        Assert.assertTrue(observedDao.saveCursor(CHANNEL, ME, FIRST, null));
        observed.renewed.clear();
        observed.expired.clear();

        Assert.assertEquals(observedDao.getCursor(CHANNEL, ME).orElse(null), FIRST);

        Assert.assertEquals(observed.renewed, List.of(
                CacheKeys.chatCursorKey(CHANNEL.getValue(), ME.getValue()), CacheKeys.CHAT_CURSOR_TTL));
        Assert.assertEquals(observed.expired, List.of(),
                "in the read's own command: the badge poll reads every chat's cursor, and a second round trip for "
                        + "each would double it");
    }

    @Test
    public void theCacheCopyLivesThreeMonthsNotAWeek() {
        Assert.assertEquals(CacheKeys.CHAT_CURSOR_TTL.toDays(), 90L);
        Assert.assertTrue(CacheKeys.CHAT_CURSOR_TTL.compareTo(CacheKeys.GC_TTL) > 0);
    }
}
