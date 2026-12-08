package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CountingCacheClient;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatNotifyPref;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.model.chat.ChatSettings;
import org.paulsens.trip.util.TestWaits;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;

/**
 * The chat reads that used to reach DynamoDB on every poll or send: the membership of someone with no row (an
 * implicit member), the roster every trip-chat message lists, a guest's "My Chats" channel ids, and the since-read
 * of a quiet channel whose hot buffer had expired.
 */
public class ChatDAOCacheMissTest {
    private static final Person.Id READER = Person.Id.from("implicit-reader");
    private static final Person.Id OTHER = Person.Id.from("another-member");
    private static final Person.Id GUEST = Person.Id.from("invited-guest");

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private RenderPathCacheTest.CountingPersistence store;
    private CacheClient cache;
    private ChatDAO dao;
    private ChatChannel channel;
    /** Run by {@link HookedQueries} inside a query: a racing write, or a store that fails. */
    private volatile Runnable afterQuery;

    @BeforeMethod
    public void setUp() {
        // TestNG reuses this instance: a hook left armed by a failed test must not fail the next one too.
        afterQuery = null;
        store = new RenderPathCacheTest.CountingPersistence();
        cache = new InMemoryCacheClient();
        dao = new ChatDAO(mapper, store, cache);
        channel = new ChatChannel(ChatChannel.Id.forTrip("miss-trip"), "miss-trip", ChatChannel.Kind.TRIP,
                "Quiet", null, null, ChatSettings.defaults(), Instant.now(), "admin", null, null);
        Assert.assertTrue(dao.saveChannel(channel));
    }

    // ------------------------------------------------------------------ membership

    @Test
    public void anAbsentMembershipReadsTheTableOnce() {
        store.reads.set(0);
        Assert.assertTrue(dao.getMembership(channel.getId(), READER).isEmpty());
        Assert.assertTrue(dao.getMembership(channel.getId(), READER).isEmpty());
        Assert.assertTrue(dao.getMembership(channel.getId(), READER).isEmpty());
        Assert.assertEquals(store.reads.get(), 1, "an implicit member's polls must not each read DynamoDB");
    }

    @Test
    public void aSavedMembershipIsVisibleWithoutAReload() {
        Assert.assertTrue(dao.getMembership(channel.getId(), READER).isEmpty());
        Assert.assertTrue(dao.saveMembership(member(READER, ChatMembership.MemberState.LEFT)));
        store.reads.set(0);
        Assert.assertEquals(dao.getMembership(channel.getId(), READER).map(ChatMembership::getState),
                Optional.of(ChatMembership.MemberState.LEFT));
        Assert.assertEquals(store.reads.get(), 0, "the loaded partition holds the write-through");
    }

    /** A row saved while the partition loads must not be hidden by the load that did not see it. */
    @Test
    public void aMembershipSavedDuringTheLoadIsNotHidden() {
        final ChatDAO racing = new ChatDAO(mapper, new HookedQueries(store), cache);
        afterQuery = () -> racing.saveMembership(member(READER, ChatMembership.MemberState.LEFT));
        racing.getMembership(channel.getId(), READER);
        afterQuery = null;
        Assert.assertEquals(racing.getMembership(channel.getId(), READER).map(ChatMembership::getState),
                Optional.of(ChatMembership.MemberState.LEFT));
    }

    /** A row written behind the cache's back is found once the partition goes stale, by a background reload. */
    @Test
    public void aStalePartitionIsReloadedInTheBackground() throws Exception {
        final CountingCacheClient revalidating = new CountingCacheClient();
        final ChatDAO live = new ChatDAO(mapper, store, revalidating);
        Assert.assertTrue(live.getMembership(channel.getId(), READER).isEmpty(), "loaded with no row");
        final long longAgo = System.currentTimeMillis() - CacheKeys.SOFT_TTL.toMillis() * 3;
        revalidating.putHashField(membersKey(), CacheKeys.LOADED_AT, String.valueOf(longAgo));
        Assert.assertTrue(dao.saveMembership(member(READER, ChatMembership.MemberState.LEFT)), "another cache");

        Assert.assertTrue(live.getMembership(channel.getId(), READER).isEmpty(), "a stale partition still answers");
        TestWaits.awaitTrue(() -> live.getMembership(channel.getId(), READER).isPresent(),
                "the background reload never found the row");
    }

    /** A failed read is not "no row": nothing may be cached for it, and the next read must try again. */
    @Test
    public void aFailedMembershipReadIsNotCachedAsAbsent() {
        Assert.assertTrue(savedElsewhere(member(READER, ChatMembership.MemberState.LEFT)));
        final ChatDAO flaky = new ChatDAO(mapper, new HookedQueries(store), cache);
        afterQuery = ChatDAOCacheMissTest::storeDown;
        Assert.assertTrue(flaky.getMembership(channel.getId(), READER).isEmpty(), "a failed read degrades to empty");
        afterQuery = null;
        Assert.assertFalse(cache.getHash(membersKey()).containsKey(CacheKeys.LOADED_SENTINEL),
                "a failed load must not mark the partition loaded");
        Assert.assertTrue(flaky.getMembership(channel.getId(), READER).isPresent(),
                "the next read must reach the table again");
    }

    @Test
    public void aRosterIsServedFromTheCacheAfterItsFirstLoad() {
        Assert.assertTrue(savedElsewhere(member(READER, ChatMembership.MemberState.JOINED)));
        Assert.assertTrue(savedElsewhere(member(OTHER, ChatMembership.MemberState.JOINED)));
        store.reads.set(0);
        final List<Person.Id> expected = List.of(OTHER, READER);
        Assert.assertEquals(memberIds(), expected, "in person-id order, as the partition query answered");
        Assert.assertEquals(memberIds(), expected);
        Assert.assertEquals(memberIds(), expected);
        Assert.assertEquals(store.reads.get(), 1, "every trip-chat send lists the roster: one load, then the cache");

        final Person.Id newcomer = Person.Id.from("newcomer");
        Assert.assertTrue(dao.saveMembership(member(newcomer, ChatMembership.MemberState.JOINED)));
        Assert.assertEquals(memberIds(), List.of(OTHER, READER, newcomer));
        Assert.assertEquals(store.reads.get(), 1, "a saved member is written through, not reloaded");
    }

    /** A roster is never guessed: a failed load surfaces as the store's own failure and caches nothing. */
    @Test
    public void aFailedRosterReadPropagatesAndIsNotCached() {
        Assert.assertTrue(savedElsewhere(member(READER, ChatMembership.MemberState.JOINED)));
        final ChatDAO flaky = new ChatDAO(mapper, new HookedQueries(store), cache);
        afterQuery = ChatDAOCacheMissTest::storeDown;
        Assert.assertThrows(IllegalStateException.class, () -> flaky.listMembers(channel.getId()));
        afterQuery = null;
        Assert.assertEquals(flaky.listMembers(channel.getId()).size(), 1);
    }

    @Test
    public void aPurgedChannelDropsItsCachedMembers() {
        Assert.assertTrue(dao.saveMembership(member(READER, ChatMembership.MemberState.JOINED)));
        Assert.assertEquals(memberIds(), List.of(READER));
        Assert.assertTrue(dao.purgeChannel(channel.getId()).isPresent());
        Assert.assertTrue(cache.getHash(membersKey()).isEmpty());
        Assert.assertTrue(dao.getMembership(channel.getId(), READER).isEmpty());
        Assert.assertTrue(memberIds().isEmpty());
    }

    // ------------------------------------------------------------------ guest channels ("My Chats")

    @Test
    public void guestChannelsAreReadOnce() {
        Assert.assertTrue(dao.addGuestChannel(GUEST, channel.getId()));
        store.reads.set(0);
        Assert.assertEquals(dao.listGuestChannelIds(GUEST), List.of(channel.getId()));
        Assert.assertEquals(dao.listGuestChannelIds(GUEST), List.of(channel.getId()));
        Assert.assertEquals(dao.listGuestChannelIds(GUEST), List.of(channel.getId()));
        Assert.assertEquals(store.reads.get(), 1, "My Chats renders often: one load, then the cache");
        Assert.assertTrue(memberIds().isEmpty(), "a guest reverse row is not a member of the channel's roster");
    }

    @Test
    public void aGuestChannelAddedOrRemovedIsVisibleWithoutAReload() {
        Assert.assertTrue(dao.listGuestChannelIds(GUEST).isEmpty());
        store.reads.set(0);
        Assert.assertTrue(dao.addGuestChannel(GUEST, channel.getId()));
        Assert.assertEquals(dao.listGuestChannelIds(GUEST), List.of(channel.getId()));
        Assert.assertTrue(dao.removeGuestChannel(GUEST, channel.getId()));
        Assert.assertTrue(dao.listGuestChannelIds(GUEST).isEmpty());
        Assert.assertEquals(store.reads.get(), 0, "add and remove are written through");
    }

    @Test
    public void aFailedGuestReadPropagatesAndIsNotCached() {
        Assert.assertTrue(dao.addGuestChannel(GUEST, channel.getId()));
        final InMemoryCacheClient fresh = new InMemoryCacheClient();
        final ChatDAO flaky = new ChatDAO(mapper, new HookedQueries(store), fresh);
        afterQuery = ChatDAOCacheMissTest::storeDown;
        Assert.assertThrows(IllegalStateException.class, () -> flaky.listGuestChannelIds(GUEST));
        afterQuery = null;
        Assert.assertEquals(flaky.listGuestChannelIds(GUEST), List.of(channel.getId()));
    }

    @Test
    public void aFailedChannelReadIsNotCachedAsAbsent() {
        final ChatChannel other = new ChatChannel(ChatChannel.Id.forTrip("flaky-trip"), "flaky-trip",
                ChatChannel.Kind.TRIP, "Flaky", null, null, ChatSettings.defaults(), Instant.now(), "admin", null,
                null);
        Assert.assertTrue(dao.saveChannel(other));
        cache.removeKey(CacheKeys.chatChannelKey(other.getId().getValue()));

        store.afterGetItem = ChatDAOCacheMissTest::storeDown;
        Assert.assertTrue(dao.getChannel(other.getId()).isEmpty(), "a failed read degrades to empty");
        store.afterGetItem = null;
        Assert.assertTrue(dao.getChannel(other.getId()).isPresent(), "the next read must reach the table again");
    }

    // ------------------------------------------------------------------ the hot buffer

    /**
     * Once a quiet channel's buffer expired, every poll went to DynamoDB until somebody posted: an empty read put
     * nothing back. The cursor is now planted as a watermark, so the next polls are answered by the buffer.
     */
    @Test
    public void aQuietChannelReadsDynamoOnceAfterItsBufferExpires() {
        final ChatMessage last = dao.saveMessage(draft("goodnight"), channel, null).orElseThrow();
        expireBuffer();

        store.reads.set(0);
        Assert.assertTrue(poll(last.getId(), 50).getMessages().isEmpty());
        Assert.assertTrue(poll(last.getId(), 50).getMessages().isEmpty());
        Assert.assertTrue(poll(last.getId(), 50).getMessages().isEmpty());
        Assert.assertEquals(store.reads.get(), 1, "only the first poll after expiry may read DynamoDB");

        final ChatMessage morning = dao.saveMessage(draft("good morning"), channel, null).orElseThrow();
        Assert.assertEquals(bodies(poll(last.getId(), 50)), List.of("good morning"),
                "a message saved after the watermark must be served from above it");
        Assert.assertTrue(poll(morning.getId(), 50).getMessages().isEmpty());
    }

    /**
     * A partial page refilled the buffer below a gap: the next poll trusted the buffer (its oldest entry was below
     * the cursor) and skipped the rows the partial page had not reached, for good.
     */
    @Test
    public void aPartialPageNeverRefillsTheBuffer() {
        final ChatMessage first = dao.saveMessage(draft("one"), channel, null).orElseThrow();
        final ChatMessage second = dao.saveMessage(draft("two"), channel, null).orElseThrow();
        dao.saveMessage(draft("three"), channel, null).orElseThrow();
        expireBuffer();

        final ChatMessage.Id before = ChatMessage.Id.of(first.getId().getEpochMilli() - 1);
        Assert.assertEquals(bodies(poll(before, 2)), List.of("one", "two"));
        Assert.assertEquals(bodies(poll(second.getId(), 2)), List.of("three"),
                "the row past the partial page must still be read, not skipped");
    }

    /** A cursor ahead of every message (a clock-skewed client) must not leave the buffer useless to the others. */
    @Test
    public void aWatermarkFromACursorInTheFutureDoesNotSendTheOthersToDynamo() {
        final ChatMessage last = dao.saveMessage(draft("latest"), channel, null).orElseThrow();
        expireBuffer();
        Assert.assertTrue(poll(ChatMessage.Id.of(last.getId().getEpochMilli() + 5_000L), 50).getMessages().isEmpty());

        Assert.assertTrue(poll(last.getId(), 50).getMessages().isEmpty());
        store.reads.set(0);
        Assert.assertTrue(poll(last.getId(), 50).getMessages().isEmpty());
        Assert.assertTrue(poll(last.getId(), 50).getMessages().isEmpty());
        Assert.assertEquals(store.reads.get(), 0);
    }

    /**
     * The store compares ids as text: past "garbage" it finds nothing. A watermark planted from that answer would
     * vouch for the whole channel, and the next reader would be served the buffer's tail instead of its history.
     */
    @Test
    public void aCursorThatIsNotAnIdNeverRefillsTheBuffer() {
        final ChatMessage first = dao.saveMessage(draft("first"), channel, null).orElseThrow();
        dao.saveMessage(draft("second"), channel, null).orElseThrow();
        expireBuffer();
        dao.saveMessage(draft("third"), channel, null).orElseThrow();

        Assert.assertTrue(poll(ChatMessage.Id.from("garbage"), 50).getMessages().isEmpty());
        Assert.assertEquals(bodies(poll(ChatMessage.Id.of(first.getId().getEpochMilli() - 1), 50)),
                List.of("first", "second", "third"));
    }

    /** A channel nobody has posted in is polled with no cursor; a complete read now covers that too. */
    @Test
    public void anEmptyChannelPolledWithoutACursorReadsDynamoOnce() {
        store.reads.set(0);
        Assert.assertTrue(poll(null, 50).getMessages().isEmpty());
        Assert.assertTrue(poll(null, 50).getMessages().isEmpty());
        Assert.assertEquals(store.reads.get(), 1);

        dao.saveMessage(draft("first ever"), channel, null).orElseThrow();
        Assert.assertEquals(bodies(poll(null, 50)), List.of("first ever"));
    }

    @Test
    public void anUnreadCountNeverPlantsAWatermark() {
        final ChatMessage last = dao.saveMessage(draft("hello"), channel, null).orElseThrow();
        expireBuffer();
        Assert.assertTrue(dao.rawMessagesAfter(channel.getId(), last.getId(), 50).isEmpty());
        Assert.assertTrue(cache.getRangeByScore(CacheKeys.chatLogKey(channel.getId().getValue()),
                Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, false, 10).isEmpty());
    }

    private ChatPage poll(final ChatMessage.Id since, final int limit) {
        return dao.getMessagesSince(channel.getId(), since, limit, null, channel, null, Instant.now());
    }

    private void expireBuffer() {
        cache.removeKey(CacheKeys.chatLogKey(channel.getId().getValue()));
        cache.removeKey(CacheKeys.chatBodyKey(channel.getId().getValue()));
    }

    private static void storeDown() {
        throw new IllegalStateException("store down");
    }

    private static List<String> bodies(final ChatPage page) {
        return page.getMessages().stream().map(ChatMessage::getBody).toList();
    }

    private String membersKey() {
        return CacheKeys.CHAT_MEMBERS_PREFIX + channel.getId().getValue();
    }

    private List<Person.Id> memberIds() {
        return dao.listMembers(channel.getId()).stream().map(ChatMembership::getPersonId).toList();
    }

    /** Saved to the table through a DAO with its own cache, so this test's cache has not seen the row. */
    private boolean savedElsewhere(final ChatMembership member) {
        return new ChatDAO(mapper, store, new InMemoryCacheClient()).saveMembership(member);
    }

    private ChatMembership member(final Person.Id who, final ChatMembership.MemberState state) {
        return new ChatMembership(channel.getId(), who, state, null, Instant.now(), null, null, null, null, null,
                null, null, ChatNotifyPref.defaults(), null, null, null, null);
    }

    /** {@link #store} with {@link #afterQuery} run inside every partition query, after the rows are read. */
    private final class HookedQueries implements Persistence {
        private final Persistence target;

        HookedQueries(final Persistence target) {
            this.target = target;
        }

        @Override
        public List<Map<String, AttributeValue>> queryAll(final Consumer<QueryRequest.Builder> req) {
            final List<Map<String, AttributeValue>> found = target.queryAll(req);
            final Runnable hook = afterQuery;
            if (hook != null) {
                hook.run();
            }
            return found;
        }

        @Override
        public GetItemResponse getItem(final Consumer<GetItemRequest.Builder> req) {
            return target.getItem(req);
        }

        @Override
        public PutItemResponse putItem(final Consumer<PutItemRequest.Builder> req) {
            return target.putItem(req);
        }

        @Override
        public DeleteItemResponse deleteItem(final Consumer<DeleteItemRequest.Builder> req) {
            return target.deleteItem(req);
        }
    }

    private ChatMessage draft(final String body) {
        return new ChatMessage(null, channel.getId(), Person.Id.from("poster"), null, ChatMessage.MessageKind.TEXT,
                body, null, null, null, null, null, null, null, null, null);
    }
}
