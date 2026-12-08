package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.model.chat.ChatReaction;
import org.paulsens.trip.model.chat.ChatReactionSummary;
import org.paulsens.trip.model.chat.ChatSettings;
import org.paulsens.trip.model.chat.PhotoChatMeta;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * History pages ("load older", and the chat's first load) and the reaction-window refetch, answered from the hot
 * buffer when it provably holds what DynamoDB would return, and from DynamoDB otherwise. Each read is checked
 * against the store's own answer (a DAO with an empty cache, so its buffer covers nothing) and, where it should
 * be served from the caches, against the store's read counter.
 */
public class ChatBufferReadsTest {
    private static final Person.Id ANN = Person.Id.from("buffer-ann");
    private static final Person.Id BOB = Person.Id.from("buffer-bob");

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private RenderPathCacheTest.CountingPersistence store;
    private CacheClient cache;
    private ChatDAO dao;
    private ChatChannel channel;

    @BeforeMethod
    public void setUp() {
        store = new RenderPathCacheTest.CountingPersistence();
        cache = new InMemoryCacheClient();
        dao = new ChatDAO(mapper, store, cache);
        channel = new ChatChannel(ChatChannel.Id.forTrip("buffer-trip"), "buffer-trip", ChatChannel.Kind.TRIP,
                "Buffered", null, null, ChatSettings.defaults(), Instant.now(), "admin", null, null);
        Assert.assertTrue(dao.saveChannel(channel));
    }

    // ------------------------------------------------------------------ history pages

    @Test
    public void aFullFirstPageIsServedFromTheBufferWithNoStoreRead() {
        final List<ChatMessage> sent = send(channel, "a", "b", "c", "d", "e");
        history(null, 3);   // warms the reaction summaries, which a cold page rebuilds from DynamoDB

        store.reads.set(0);
        final ChatPage page = history(null, 3);
        Assert.assertEquals(store.reads.get(), 0, "a buffered first load must not read DynamoDB");
        Assert.assertEquals(bodies(page), List.of("e", "d", "c"));
        Assert.assertTrue(page.isNewestFirst());
        Assert.assertTrue(page.isHasMore());
        Assert.assertEquals(page.getCursor(), sent.get(2).getId(), "the oldest examined, for use as `before`");

        final ChatPage fromStore = coldDao().getMessagesBefore(
                channel.getId(), null, 3, null, channel, null, Instant.now());
        Assert.assertEquals(ids(page), ids(fromStore));
        Assert.assertEquals(page.getCursor(), fromStore.getCursor());
        Assert.assertEquals(page.isHasMore(), fromStore.isHasMore());
        Assert.assertEquals(page.isNewestFirst(), fromStore.isNewestFirst());
    }

    @Test
    public void loadOlderIsServedFromTheBuffer() {
        send(channel, "a", "b", "c", "d", "e", "f");
        final ChatPage newest = history(null, 2);
        Assert.assertEquals(bodies(newest), List.of("f", "e"));
        history(newest.getCursor(), 2);

        store.reads.set(0);
        final ChatPage older = history(newest.getCursor(), 2);
        Assert.assertEquals(store.reads.get(), 0, "an older page the buffer holds must not read DynamoDB");
        Assert.assertEquals(bodies(older), List.of("d", "c"));
        final ChatPage fromStore = coldDao().getMessagesBefore(
                channel.getId(), newest.getCursor(), 2, null, channel, null, Instant.now());
        Assert.assertEquals(ids(older), ids(fromStore));
        Assert.assertEquals(older.getCursor(), fromStore.getCursor());
        Assert.assertEquals(older.isHasMore(), fromStore.isHasMore());
    }

    /**
     * A short page is the end of history only when the buffer holds the whole channel. Without the watermark at 0
     * the buffer cannot tell "no older messages" from "older than what I hold", so the store answers.
     */
    @Test
    public void aShortPageIsAnsweredOnlyWhenTheBufferHoldsTheWholeChannel() {
        send(channel, "a", "b", "c");
        history(null, 50);
        store.reads.set(0);
        Assert.assertEquals(bodies(history(null, 50)), List.of("c", "b", "a"));
        Assert.assertEquals(store.reads.get(), 1, "no watermark: the short page must come from DynamoDB");

        // A cursorless poll reads the whole channel from DynamoDB and plants the watermark at 0.
        dao.getMessagesSince(channel.getId(), null, 50, null, channel, null, Instant.now());
        store.reads.set(0);
        final ChatPage whole = history(null, 50);
        Assert.assertEquals(store.reads.get(), 0, "the buffer holds the whole channel");
        Assert.assertEquals(bodies(whole), List.of("c", "b", "a"));
        Assert.assertFalse(whole.isHasMore(), "the true end of history");
    }

    @Test
    public void aMissingBodyFallsBackToTheStore() {
        final List<ChatMessage> sent = send(channel, "a", "b", "c");
        cache.removeHashField(CacheKeys.chatBodyKey(channel.getId().getValue()), sent.get(1).getId().getValue());

        store.reads.set(0);
        Assert.assertEquals(rawBodies(null, 3), List.of("c", "b", "a"), "never a page with the message dropped");
        Assert.assertEquals(store.reads.get(), 1);
    }

    /** Past the log's floor (trimmed by {@code bufferMaxMessages}) only DynamoDB knows what is older. */
    @Test
    public void aPagePastTheBuffersFloorFallsBack() {
        final ChatChannel small = smallBuffer();
        final List<ChatMessage> sent = send(small, "a", "b", "c", "d", "e", "f");

        store.reads.set(0);
        Assert.assertEquals(rawBodies(null, 2), List.of("f", "e"));
        Assert.assertEquals(store.reads.get(), 0, "the newest page is still in the buffer");

        Assert.assertEquals(rawBodies(sent.get(4).getId(), 2), List.of("d", "c"),
                "the buffer holds only d below e: the page must not stop there");
        Assert.assertEquals(store.reads.get(), 1);
        Assert.assertEquals(bodies(dao.getMessagesBefore(small.getId(), sent.get(3).getId(), 2, null, small, null,
                Instant.now())), List.of("c", "b"));
    }

    /**
     * The store compares ids as text: below "99" lies every real id. The buffer would read it as millisecond 99 and,
     * holding the whole channel, answer "nothing older".
     */
    @Test
    public void aBeforeThatIsNotAnIdGoesToTheStore() {
        send(channel, "a", "b", "c");
        dao.getMessagesSince(channel.getId(), null, 50, null, channel, null, Instant.now());

        store.reads.set(0);
        Assert.assertEquals(rawBodies(null, 50), List.of("c", "b", "a"));
        Assert.assertEquals(store.reads.get(), 0);
        Assert.assertEquals(rawBodies(ChatMessage.Id.from("99"), 50), List.of("c", "b", "a"));
        Assert.assertEquals(store.reads.get(), 1);
    }

    // ------------------------------------------------------------------ the reaction window

    @Test
    public void theReactionWindowIsAnsweredFromTheCaches() {
        final List<ChatMessage> sent = send(channel, "one", "two", "three");
        Assert.assertTrue(dao.putReaction(reaction(sent.get(0), ANN, "👍")));
        Assert.assertTrue(dao.putReaction(reaction(sent.get(2), BOB, "❤️")));
        final Map<ChatMessage.Id, ChatReactionSummary> fromStore =
                coldDao().summariesForWindow(channel.getId(), sent.get(0).getId(), sent.get(2).getId());
        window(sent.get(0), sent.get(2));

        store.reads.set(0);
        final Map<ChatMessage.Id, ChatReactionSummary> cached = window(sent.get(0), sent.get(2));
        Assert.assertEquals(store.reads.get(), 0, "a warm window must not read DynamoDB");
        Assert.assertEquals(cached.keySet(), Set.of(sent.get(0).getId(), sent.get(2).getId()),
                "absent means no reactions: the middle message must not appear");
        Assert.assertEquals(cached.keySet(), fromStore.keySet());
        Assert.assertEquals(cached.get(sent.get(0).getId()).count("👍"), 1);
        Assert.assertTrue(cached.get(sent.get(0).getId()).mine("👍", ANN));
        Assert.assertEquals(cached.get(sent.get(2).getId()).count("❤️"), 1);
    }

    /** The cached window is only as fresh as the summary hash: every reaction write must reach it. */
    @Test
    public void aReactionChangeReachesTheCachedWindow() {
        final List<ChatMessage> sent = send(channel, "one", "two", "three");
        Assert.assertTrue(dao.putReaction(reaction(sent.get(0), ANN, "👍")));
        Assert.assertEquals(window(sent.get(0), sent.get(2)).keySet(), Set.of(sent.get(0).getId()));

        Assert.assertTrue(dao.putReaction(reaction(sent.get(1), BOB, "🎉")));
        Assert.assertTrue(dao.deleteReaction(channel.getId(), sent.get(0).getId(), ANN, "👍"));
        final Map<ChatMessage.Id, ChatReactionSummary> after = window(sent.get(0), sent.get(2));
        Assert.assertEquals(after.keySet(), Set.of(sent.get(1).getId()),
                "the new reaction appears and the removed one leaves its message absent");
        Assert.assertEquals(after.get(sent.get(1).getId()).count("🎉"), 1);
    }

    @Test
    public void aWindowBelowTheBuffersFloorGoesToTheStore() {
        final ChatChannel small = smallBuffer();
        final List<ChatMessage> sent = send(small, "one", "two", "three", "four", "five");
        Assert.assertTrue(dao.putReaction(reaction(sent.get(0), ANN, "👍")));
        Assert.assertTrue(dao.putReaction(reaction(sent.get(3), BOB, "👍")));

        final Map<ChatMessage.Id, ChatReactionSummary> wide = window(sent.get(0), sent.get(4));
        Assert.assertEquals(wide.keySet(), Set.of(sent.get(0).getId(), sent.get(3).getId()),
                "the trimmed message's reaction must not be reported as absent");

        window(sent.get(2), sent.get(4));
        store.reads.set(0);
        Assert.assertEquals(window(sent.get(2), sent.get(4)).keySet(), Set.of(sent.get(3).getId()));
        Assert.assertEquals(store.reads.get(), 0, "a window inside the buffer is still answered from it");
    }

    @Test
    public void aWindowWithAMissingBodyGoesToTheStore() {
        final List<ChatMessage> sent = send(channel, "one", "two", "three");
        Assert.assertTrue(dao.putReaction(reaction(sent.get(1), ANN, "👍")));
        window(sent.get(0), sent.get(2));
        cache.removeHashField(CacheKeys.chatBodyKey(channel.getId().getValue()), sent.get(0).getId().getValue());

        store.reads.set(0);
        Assert.assertEquals(window(sent.get(0), sent.get(2)).keySet(), Set.of(sent.get(1).getId()));
        Assert.assertTrue(store.reads.get() > 0, "a window the buffer cannot fully load must read DynamoDB");
    }

    /**
     * The page path's summaries are folded with the photo's own reactions already; the cached window must take them
     * as they are, not fold again (Ann's direct and photo thumbs-up are two, never three).
     */
    @Test
    public void aPhotoReactionIsFoldedIntoItsCarrierOnce() {
        final String key = "chat/trip-buffer-trip/" + System.nanoTime() + "-fold.jpg";
        final ChatMessage bare = send(channel, "no photo here").get(0);
        final ChatMessage carrier = dao.saveMessage(photoMessage(key), channel, null).orElseThrow();
        Assert.assertTrue(dao.putReaction(reaction(carrier, ANN, "👍")));
        Assert.assertTrue(dao.putReaction(photoReaction(key, ANN, "👍")));
        Assert.assertTrue(dao.putReaction(photoReaction(key, BOB, "🎉")));
        final Map<ChatMessage.Id, ChatReactionSummary> fromStore =
                coldDao().summariesForWindow(channel.getId(), bare.getId(), carrier.getId());

        final Map<ChatMessage.Id, ChatReactionSummary> cached = window(bare, carrier);
        Assert.assertEquals(cached.keySet(), Set.of(carrier.getId()), "the bare message stays absent");
        Assert.assertEquals(cached.keySet(), fromStore.keySet());
        final ChatReactionSummary folded = cached.get(carrier.getId());
        Assert.assertEquals(folded.count("👍"), 2, "direct + photo, folded once");
        Assert.assertEquals(folded.count("🎉"), 1);
        Assert.assertEquals(folded.count("👍"), fromStore.get(carrier.getId()).count("👍"));
        Assert.assertEquals(folded.count("🎉"), fromStore.get(carrier.getId()).count("🎉"));

        store.reads.set(0);
        Assert.assertEquals(window(bare, carrier).get(carrier.getId()).count("👍"), 2);
        Assert.assertEquals(store.reads.get(), 0);
    }

    // ------------------------------------------------------------------ helpers

    private ChatPage history(final ChatMessage.Id before, final int limit) {
        return dao.getMessagesBefore(channel.getId(), before, limit, null, channel, null, Instant.now());
    }

    private List<String> rawBodies(final ChatMessage.Id before, final int limit) {
        return dao.rawMessagesBefore(channel.getId(), before, limit).stream().map(ChatMessage::getBody).toList();
    }

    private Map<ChatMessage.Id, ChatReactionSummary> window(final ChatMessage oldest, final ChatMessage newest) {
        return dao.summariesForWindow(channel.getId(), oldest.getId(), newest.getId());
    }

    /** A DAO over the same store with an empty cache: its buffer covers nothing, so it answers from DynamoDB. */
    private ChatDAO coldDao() {
        return new ChatDAO(mapper, store, new InMemoryCacheClient());
    }

    /** The same channel with a three-message buffer, so a few sends trim the log and give it a floor. */
    private ChatChannel smallBuffer() {
        final ChatChannel small = channel.withSettings(ChatSettings.defaults().toBuilder()
                .bufferMaxMessages(3)
                .build());
        Assert.assertTrue(dao.saveChannel(small));
        return small;
    }

    private List<ChatMessage> send(final ChatChannel target, final String... bodiesInOrder) {
        return Arrays.stream(bodiesInOrder)
                .map(body -> dao.saveMessage(draft(body), target, null).orElseThrow())
                .toList();
    }

    private ChatMessage draft(final String body) {
        return new ChatMessage(null, channel.getId(), ANN, null, ChatMessage.MessageKind.TEXT,
                body, null, null, null, null, null, null, null, null, null);
    }

    private ChatMessage photoMessage(final String s3Key) {
        final ChatAttachment attachment = new ChatAttachment(
                "image", s3Key, "image/jpeg", 10L, 4, 3, s3Key + "-small", null);
        return new ChatMessage(null, channel.getId(), ANN, null, ChatMessage.MessageKind.MEDIA,
                "look!", null, List.of(attachment), null, null, null, null, null, null, null);
    }

    private ChatReaction reaction(final ChatMessage msg, final Person.Id who, final String emoji) {
        return new ChatReaction(channel.getId(), msg.getId(), who, emoji, Instant.now(), null);
    }

    private static ChatReaction photoReaction(final String s3Key, final Person.Id who, final String emoji) {
        return new ChatReaction(
                ChatChannel.Id.forPhoto(s3Key), PhotoChatMeta.PHOTO_ROOT, who, emoji, Instant.now(), null);
    }

    private static List<String> bodies(final ChatPage page) {
        return page.getMessages().stream().map(ChatMessage::getBody).toList();
    }

    private static List<ChatMessage.Id> ids(final ChatPage page) {
        return page.getMessages().stream().map(ChatMessage::getId).toList();
    }
}
