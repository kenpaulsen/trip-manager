package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.AdjacencyCache;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheSupport;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.PartitionCache;
import org.paulsens.trip.cache.PointCache;
import org.paulsens.trip.chat.ChatNudge;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatDraft;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.model.chat.ChatReaction;
import org.paulsens.trip.model.chat.ChatReactionSummary;
import org.paulsens.trip.model.chat.ChatVisibility;
import org.paulsens.trip.model.chat.PhotoChatMeta;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

/**
 * Chat persistence: four Dynamo tables + Valkey hot buffer. See chat-design.md §§2–5.
 *
 * <p>Message writes go Dynamo first (conditional put + monotonic id allocator), then best-effort Valkey.
 * Visibility is always {@link ChatVisibility} — never the stored {@code expiresAt} alone.
 */
@Slf4j
public class ChatDAO {

    static final String CHANNELS_TABLE = "chat_channels";
    static final String MEMBERS_TABLE = "chat_members";
    static final String MESSAGES_TABLE = "chat_messages";
    static final String REACTIONS_TABLE = "chat_reactions";

    static final String ATTR_CHANNEL_ID = "channelId";
    static final String ATTR_MSG_ID = "msgId";
    static final String ATTR_PERSON_ID = "personId";
    static final String ATTR_SK = "sk";
    static final String ATTR_CONTENT = "content";
    static final String ATTR_EXPIRES_AT = "expiresAt";

    /**
     * {@code newestFirst} values for {@link #toPage}, named because a bare boolean at a call site is exactly as
     * easy to invert as to get right — and inverting it tells a client to page in the wrong direction.
     */
    private static final boolean OLDEST_FIRST = false;
    private static final boolean NEWEST_FIRST = true;

    private static final int MAX_WRITE_RETRIES = 25;
    /** Reject writes if the per-JVM allocator runs more than this far ahead of wall-clock. */
    private static final long MAX_DRIFT_MS = 5_000L;
    private static final Duration CLIENT_MSG_TTL = Duration.ofHours(24);
    /**
     * The hot buffer's one non-message entry: its score is the lowest millisecond from which the buffer is known to
     * hold every message ({@link #repopulateBuffer}). Never a message id (those are digits), so no read takes it for
     * one; a read window skips it.
     */
    static final String BUFFER_WATERMARK = "~watermark";
    /**
     * The most log entries a reaction-window read takes from the buffer: the five 200-row pages the DynamoDB window
     * folds over ({@link #windowMessages}). Far above the log's own size; a read that reaches it goes to DynamoDB.
     */
    private static final int WINDOW_MAX_ENTRIES = 1_000;
    /** The one direction of {@link #guestCache}: person to the channels they joined as a guest. */
    private static final String GUEST_CHANNELS = "c";

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final CacheClient cacheClient;
    private final PointCache<ChatChannel> channelCache;
    /** Membership rows per channel: every trip-chat send lists them, and every poll reads one. */
    private final PartitionCache<Person.Id, ChatMembership> memberCache;
    /** Guest channel ids per person, for "My Chats" on every render. */
    private final AdjacencyCache guestCache;
    private final AtomicLong idClock = new AtomicLong(0L);

    protected ChatDAO(final ObjectMapper mapper, final Persistence persistence) {
        this(mapper, persistence, new InMemoryCacheClient());
    }

    protected ChatDAO(final ObjectMapper mapper, final Persistence persistence, final CacheClient cacheClient) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.cacheClient = cacheClient;
        this.channelCache = PointCache.<ChatChannel>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.CHAT_CHANNEL_META_PREFIX)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .cacheMisses(true)
                .serializer(value -> rows.toJson(value))
                .deserializer(this::parseChannel)
                .build();
        this.memberCache = PartitionCache.<Person.Id, ChatMembership>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.CHAT_MEMBERS_PREFIX)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .idGetter(ChatMembership::getPersonId)
                .idFormatter(Person.Id::getValue)
                .serializer(value -> rows.toJson(value))
                .deserializer(this::parseMembership)
                // The partition query's own order (the sort key is the person id), which callers saw before.
                .order(Comparator.comparing(member -> member.getPersonId().getValue()))
                .build();
        this.guestCache = AdjacencyCache.builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.CHAT_GUEST_CHANNELS_PREFIX)
                .destTypeId(GUEST_CHANNELS)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .build();
    }

    // --- channels ---

    protected Boolean saveChannel(final ChatChannel channel) {
        if (channel == null || channel.getId() == null) {
            return false;
        }
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(ATTR_CHANNEL_ID, persistence.toStrAttr(channel.getId().getValue()));
        final String json = rows.toJson(channel);
        if (json == null) {
            return false;
        }
        item.put(ATTR_CONTENT, persistence.toStrAttr(json));
        final boolean saved = persistence.putItem(b -> b.tableName(CHANNELS_TABLE).item(item))
                .sdkHttpResponse().isSuccessful();
        return saved && channelCache.put(channel.getId().getValue(), channel);
    }

    protected Optional<ChatChannel> getChannel(final ChatChannel.Id id) {
        if (id == null) {
            return Optional.empty();
        }
        // The fail-open catch sits OUTSIDE the cache: inside the loader, a failed read would come back as "no such
        // channel", and the cache now remembers that answer (AbsentMarker) instead of retrying the next read. Only
        // the STORE's failure is caught; a failing cache client still propagates, as from every other DAO.
        try {
            return channelCache.get(id.getValue(), this::pointReadChannel);
        } catch (final ChannelReadFailed ex) {
            return logChannelReadFailure(id.getValue(), ex.getCause());
        }
    }

    /** The channel row, or null when there is none; a store failure is thrown as {@link ChannelReadFailed}. */
    private ChatChannel pointReadChannel(final String channelId) {
        final Map<String, AttributeValue> key =
                Map.of(ATTR_CHANNEL_ID, AttributeValue.builder().s(channelId).build());
        final GetItemResponse row;
        try {
            row = persistence.getItem(b -> b.tableName(CHANNELS_TABLE).key(key).build());
        } catch (final RuntimeException ex) {
            throw new ChannelReadFailed(ex);
        }
        return channelFrom(row).orElse(null);
    }

    /** A channel read the store refused: carried out through the cache so {@link #getChannel} can fail open. */
    private static final class ChannelReadFailed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ChannelReadFailed(final RuntimeException cause) {
            super(cause);
        }
    }

    private Optional<ChatChannel> channelFrom(final GetItemResponse resp) {
        if (resp.item() == null || resp.item().isEmpty()) {
            return Optional.empty();
        }
        final AttributeValue content = resp.item().get(ATTR_CONTENT);
        return Optional.ofNullable(content == null ? null : parseChannel(content.s()));
    }

    private Optional<ChatChannel> logChannelReadFailure(final String channelId, final Throwable ex) {
        log.debug("ChatDAO: unable to read channel {}", channelId, ex);
        return Optional.empty();
    }

    // --- membership ---

    protected Boolean saveMembership(final ChatMembership member) {
        final Map<String, AttributeValue> item = memberItem(member);
        if (item == null) {
            return false;
        }
        final boolean saved = persistence.putItem(b -> b.tableName(MEMBERS_TABLE).item(item))
                .sdkHttpResponse().isSuccessful();
        if (saved) {
            // The row is already durable; the cache write is best effort, so its result never fails the save.
            memberCache.put(member.getChannelId().getValue(), member);
        }
        return saved;
    }

    /** The {@code chat_members} item for a row, or null when it names no channel or person or will not serialize. */
    private Map<String, AttributeValue> memberItem(final ChatMembership member) {
        if (member == null || member.getChannelId() == null || member.getPersonId() == null) {
            return null;
        }
        final String json = rows.toJson(member);
        if (json == null) {
            return null;
        }
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(ATTR_CHANNEL_ID, persistence.toStrAttr(member.getChannelId().getValue()));
        item.put(ATTR_PERSON_ID, persistence.toStrAttr(member.getPersonId().getValue()));
        item.put(ATTR_CONTENT, persistence.toStrAttr(json));
        return item;
    }

    protected Optional<ChatMembership> getMembership(
            final ChatChannel.Id channelId, final Person.Id personId) {
        if (channelId == null || personId == null) {
            return Optional.empty();
        }
        final String cId = channelId.getValue();
        // A loaded partition answers "no row" itself: an implicit member (family, trip viewer, a site admin who never
        // posted) has none, and each of their polls used to be a DynamoDB read. The fail-open catch sits OUTSIDE the
        // cache, as in getChannel: inside the loader, an outage would be cached as an empty partition.
        try {
            return memberCache.getOne(cId, personId, () -> loadMembers(cId));
        } catch (final MembersReadFailed ex) {
            return logMembershipReadFailure(cId, personId.getValue(), ex.getCause());
        }
    }

    protected List<ChatMembership> listMembers(final ChatChannel.Id channelId) {
        if (channelId == null) {
            return List.of();
        }
        final String cId = channelId.getValue();
        try {
            return memberCache.getAll(cId, () -> loadMembers(cId));
        } catch (final MembersReadFailed ex) {
            // A roster is never guessed: the send, the digest and the roster page all fail loudly, as before.
            throw ex.storeFailure();
        }
    }

    /**
     * Every membership row of one channel; a store failure is thrown as {@link MembersReadFailed}. A mangled row,
     * and one whose content names no person (it could not be cached under its person), are skipped. The guest
     * {@code person:} reverse rows live under their own partition key, so this query never sees them (and they
     * carry no content to parse if it did).
     */
    private List<ChatMembership> loadMembers(final String channelId) {
        final List<Map<String, AttributeValue>> items;
        try {
            items = consistentPartition(channelId);
        } catch (final RuntimeException ex) {
            throw new MembersReadFailed(ex);
        }
        return rows.parseAll(ChatMembership.class, items).stream()
                .filter(member -> member.getPersonId() != null)
                .toList();
    }

    /** A membership query the store refused: carried out through the cache so the caller decides what it means. */
    private static final class MembersReadFailed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** The store's own exception, rethrown as-is where a failure must surface. */
        private final RuntimeException storeFailure;

        MembersReadFailed(final RuntimeException cause) {
            super(cause);
            this.storeFailure = cause;
        }

        RuntimeException storeFailure() {
            return storeFailure;
        }
    }

    /**
     * One {@code chat_members} partition, read STRONGLY consistent, for the loaders behind {@link #memberCache} and
     * {@link #guestCache}. These rows authorize (REMOVED, guest, muted). A partition load overlays its row onto any
     * field unchanged since its snapshot, so an eventually consistent query that returned the row from before a save
     * made just ahead of the load would put the old state back until the soft TTL. An adjacency load goes further and
     * removes what it does not return, even on a first load: a guest's first "My Chats" comes right after
     * {@link #addGuestChannel} wrote the row through. Twice the read units, on a cold or soft-stale load only.
     */
    private List<Map<String, AttributeValue>> consistentPartition(final String partitionKey) {
        final Map<String, String> names = Map.of("#channelId", ATTR_CHANNEL_ID);
        final Map<String, AttributeValue> values = Map.of(":c", AttributeValue.builder().s(partitionKey).build());
        return persistence.queryAll(b -> b.tableName(MEMBERS_TABLE)
                .keyConditionExpression("#channelId = :c")
                .expressionAttributeNames(names)
                .expressionAttributeValues(values)
                .consistentRead(true)
                .build());
    }

    private Optional<ChatMembership> logMembershipReadFailure(
            final String channelId, final String personId, final Throwable ex) {
        log.debug("ChatDAO: unable to read membership {}/{}", channelId, personId, ex);
        return Optional.empty();
    }

    /**
     * Guest reverse lookup: which channels did this person join by invite? Stored as synthetic rows in
     * {@code chat_members} under PK {@code person:{personId}} with the channel id string in the sort-key
     * attribute — disjoint from real channel partitions because every real channel id is prefixed
     * {@code trip:}/{@code photo:}/{@code support:}. This answers "list my guest chats" with one partition
     * query, keeping the locked no-GSI/no-scan design.
     *
     * <p>These rows are NOT {@link ChatMembership} JSON and must never be parsed as such; only the guest methods
     * here touch the {@code person:} partitions. Known inert wart: {@code purgeChannel} purges by channel
     * partition and orphans reverse rows -- harmless because {@code myChats} skips channels that no longer
     * exist. Each person's list is cached ({@link #guestCache}) and written through here.
     */
    protected Boolean addGuestChannel(final Person.Id personId, final ChatChannel.Id channelId) {
        if (personId == null || channelId == null) {
            return false;
        }
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(ATTR_CHANNEL_ID, persistence.toStrAttr(guestPartition(personId)));
        item.put(ATTR_PERSON_ID, persistence.toStrAttr(channelId.getValue()));
        final boolean saved;
        try {
            saved = persistence.putItem(b -> b.tableName(MEMBERS_TABLE).item(item))
                    .sdkHttpResponse().isSuccessful();
        } catch (final RuntimeException ex) {
            log.error("Unable to record guest channel {} for {}", channelId.getValue(), personId.getValue(), ex);
            return false;
        }
        if (saved) {
            guestCache.add(personId.getValue(), GUEST_CHANNELS, channelId.getValue());
        }
        return saved;
    }

    /** The channel ids this person joined as a guest. See {@link #addGuestChannel}. */
    protected List<ChatChannel.Id> listGuestChannelIds(final Person.Id personId) {
        if (personId == null) {
            return List.of();
        }
        return guestCache.get(personId.getValue(), GUEST_CHANNELS, () -> loadGuestChannels(personId)).stream()
                .map(ChatChannel.Id::from)
                .toList();
    }

    /** The reverse rows' channel ids; a store failure propagates, as it did before the cache. */
    private Map<String, List<String>> loadGuestChannels(final Person.Id personId) {
        final List<String> ids = consistentPartition(guestPartition(personId)).stream()
                .map(item -> item.get(ATTR_PERSON_ID))
                .filter(v -> v != null)
                .map(AttributeValue::s)
                .toList();
        return Map.of(GUEST_CHANNELS, ids);
    }

    /**
     * Removes one guest's reverse-index row for a channel. {@link #purgeChannel} purges by channel partition
     * and cannot see these {@code person:} rows, so a hard channel delete (the trip delete cascade) must call
     * this per guest -- otherwise the rows dangle forever once the channel is gone.
     */
    protected Boolean removeGuestChannel(final Person.Id personId, final ChatChannel.Id channelId) {
        if (personId == null || channelId == null) {
            return false;
        }
        final boolean deleted = persistence.deleteItem(b -> b.tableName(MEMBERS_TABLE).key(Map.of(
                        ATTR_CHANNEL_ID, AttributeValue.builder().s(guestPartition(personId)).build(),
                        ATTR_PERSON_ID, AttributeValue.builder().s(channelId.getValue()).build())))
                .sdkHttpResponse().isSuccessful();
        if (deleted) {
            guestCache.remove(personId.getValue(), GUEST_CHANNELS, channelId.getValue());
        }
        return deleted;
    }

    private static String guestPartition(final Person.Id personId) {
        return "person:" + personId.getValue();
    }

    // --- messages ---

    /**
     * Allocates the next message id for this JVM. Monotonic and never behind wall-clock; rejects if more than
     * {@link #MAX_DRIFT_MS} ahead (burst limits make that unreachable in practice).
     */
    long nextMillis() {
        final long now = System.currentTimeMillis();
        final long allocated = idClock.updateAndGet(prev -> Math.max(now, prev + 1));
        if (allocated - now > MAX_DRIFT_MS) {
            // Roll the clock back conceptually by refusing; reset toward wall clock so a stuck clock recovers.
            idClock.updateAndGet(prev -> Math.min(prev, now + MAX_DRIFT_MS));
            throw new IllegalStateException(
                    "Chat id allocator drifted more than " + MAX_DRIFT_MS + "ms ahead of wall-clock");
        }
        return allocated;
    }

    /** Test hook: advances the allocator as if wall-clock returned {@code millis}. */
    void forceAllocator(final long millis) {
        idClock.set(millis);
    }

    protected Optional<ChatMessage> saveMessage(
            final ChatMessage draft, final ChatChannel channel, final Trip trip) {
        if (draft == null || draft.getChannelId() == null) {
            return Optional.empty();
        }
        // Idempotency: same clientMessageId from the same author collapses before minting a new server id.
        if (draft.getClientMessageId() != null && !draft.getClientMessageId().isBlank()
                && draft.getAuthorId() != null) {
            final String cmidKey = CacheKeys.chatClientMessageKey(
                    draft.getChannelId().getValue(),
                    draft.getAuthorId().getValue(),
                    draft.getClientMessageId());
            final Optional<String> existing = cacheClient.getValue(cmidKey);
            if (existing.isPresent()) {
                return getMessage(draft.getChannelId(), ChatMessage.Id.from(existing.get()));
            }
        }
        return mintAndSave(draft, channel, trip);
    }

    private Optional<ChatMessage> mintAndSave(
            final ChatMessage draft, final ChatChannel channel, final Trip trip) {
        final long millis = nextMillis();
        final ChatMessage.Id id = ChatMessage.Id.of(millis);
        final Long expiresAt = ChatVisibility.expiresAtEpochSeconds(channel, trip, Instant.ofEpochMilli(millis));
        final ChatMessage withId = draft.withId(id).withExpiresAt(expiresAt);
        return saveMessageWithRetry(withId, channel, 0);
    }

    private Optional<ChatMessage> saveMessageWithRetry(
            final ChatMessage message, final ChatChannel channel, final int attempt) {
        if (attempt >= MAX_WRITE_RETRIES) {
            log.error("Chat message could not find a free key after {} attempts: {}", MAX_WRITE_RETRIES, message);
            return Optional.empty();
        }
        final String json = rows.toJson(message);
        if (json == null) {
            return Optional.empty();
        }
        final Map<String, AttributeValue> item = messageItem(message, json);
        try {
            final boolean saved = persistence.putItem(b -> b.tableName(MESSAGES_TABLE)
                            .item(item)
                            .conditionExpression("attribute_not_exists(#msgId)")
                            .expressionAttributeNames(Map.of("#msgId", ATTR_MSG_ID)))
                    .sdkHttpResponse().isSuccessful();
            return saved ? bufferAndReturn(message, channel) : Optional.empty();
        } catch (final RuntimeException ex) {
            return retryOrFail(message, channel, attempt, ex);
        }
    }

    private Optional<ChatMessage> bufferAndReturn(
            final ChatMessage message, final ChatChannel channel) {
        afterMessageWritten(message, channel);
        return Optional.of(message);
    }

    /**
     * A conditional-check failure means another writer owns this millisecond, so walk forward one and try again.
     * Anything else is a real error and must surface as an empty result, never a silently dropped message.
     */
    private Optional<ChatMessage> retryOrFail(
            final ChatMessage message, final ChatChannel channel, final int attempt, final Throwable ex) {
        if (isConditionalFailure(ex)) {
            return saveMessageWithRetry(message.withId(message.getId().next()), channel, attempt + 1);
        }
        log.warn("Unable to store chat message: {}", message.getId(), ex);
        return Optional.empty();
    }

    private void afterMessageWritten(final ChatMessage message, final ChatChannel channel) {
        final String channelId = message.getChannelId().getValue();
        final String msgId = message.getId().getValue();
        final double score = message.getId().getEpochMilli();
        final int bufferMax = channel == null || channel.getSettings() == null
                ? 300 : channel.getSettings().getBufferMaxMessages();
        final Duration bufferTtl = bufferTtl(channel);

        cacheClient.addScoredEntries(CacheKeys.chatLogKey(channelId), Map.of(msgId, score));
        cacheClient.putHashField(CacheKeys.chatBodyKey(channelId), msgId, rows.toJson(message));
        cacheClient.trimSortedSet(CacheKeys.chatLogKey(channelId), bufferMax);
        cacheClient.expire(CacheKeys.chatLogKey(channelId), bufferTtl);
        cacheClient.expire(CacheKeys.chatBodyKey(channelId), bufferTtl);
        // The MESSAGE ID, not System.currentTimeMillis(). Unread is "cursor < lastActivity", and the
        // cursor a client reports is a message id -- so a fresh clock reading here is a different, always
        // later number, and the comparison could never come out equal. The unread dot stayed lit forever,
        // for everyone, even immediately after reading. Same total order as the sort key and the ZSET
        // score, which is the property the whole cursor design rests on.
        // Photo channels are excluded: "My Chats" reads this WHOLE hash per request, and a field per
        // commented photo would grow it without bound for a page that never lists photo threads anyway.
        if (!isPhotoChannel(channelId)) {
            cacheClient.putHashField(CacheKeys.CHAT_LAST_ACTIVITY, channelId, msgId);
        }
        markClientMessageId(message);
        nudge(message);
    }

    private static boolean isPhotoChannel(final String channelId) {
        return channelId != null && channelId.startsWith("photo:");
    }

    /**
     * Tells anyone parked on this channel that there is something new.
     *
     * <p>Last in the chain, deliberately: the buffer and the last-activity marker are already written, so a reader
     * woken by this finds the message rather than racing the writes that make it visible. Best effort -- the send is
     * already durable in DynamoDB, so a failed publish costs real-time latency and nothing else.
     */
    private boolean nudge(final ChatMessage message) {
        final String channelId = message.getChannelId().getValue();
        return cacheClient.publish(
                CacheKeys.chatPubSubChannelFor(channelId),
                ChatNudge.encode(channelId, message.getId().getEpochMilli()));
    }

    /**
     * Records the sender's idempotency key so a retried send collapses onto this message instead of writing a
     * second one. No key (a SYSTEM message, or a client that sent none) means nothing to record.
     */
    private boolean markClientMessageId(final ChatMessage message) {
        if (message.getClientMessageId() == null || message.getAuthorId() == null) {
            return true;
        }
        final String key = CacheKeys.chatClientMessageKey(
                message.getChannelId().getValue(),
                message.getAuthorId().getValue(),
                message.getClientMessageId());
        return cacheClient.putValue(key, message.getId().getValue(), CLIENT_MSG_TTL);
    }

    /**
     * One message, <b>unfiltered</b> — it may be expired or outside the reader's history window. This is the
     * moderation/plumbing read (tombstone a message, resolve an idempotent resend); anything that shows a message
     * to a person must use {@link #getVisibleMessage} instead, or retention stops meaning what the settings say.
     */
    protected Optional<ChatMessage> getMessage(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId) {
        if (channelId == null || msgId == null) {
            return Optional.empty();
        }
        final String cId = channelId.getValue();
        final String mId = msgId.getValue();
        final String cached = cacheClient.getHashFields(CacheKeys.chatBodyKey(cId), List.of(mId)).get(mId);
        return cachedMessageOrRead(cId, mId, cached);
    }

    private Optional<ChatMessage> cachedMessageOrRead(
            final String cId, final String mId, final String cached) {
        final ChatMessage hit = cached == null ? null : parseMessage(cached);
        if (hit != null) {
            return Optional.of(hit);
        }
        final Map<String, AttributeValue> key = Map.of(
                ATTR_CHANNEL_ID, AttributeValue.builder().s(cId).build(),
                ATTR_MSG_ID, AttributeValue.builder().s(mId).build());
        return messageFrom(persistence.getItem(b -> b.tableName(MESSAGES_TABLE).key(key).build()));
    }

    private Optional<ChatMessage> messageFrom(final GetItemResponse resp) {
        if (resp.item() == null || resp.item().isEmpty()) {
            return Optional.empty();
        }
        final AttributeValue content = resp.item().get(ATTR_CONTENT);
        return Optional.ofNullable(content == null ? null : parseMessage(content.s()));
    }

    /**
     * One message as a given reader may see it — the same {@link ChatVisibility} rule the poll and the page use,
     * so a single-message read (a quote resolve, a deep link) cannot surface a body the feed would have hidden.
     */
    protected Optional<ChatMessage> getVisibleMessage(
            final ChatChannel.Id channelId,
            final ChatMessage.Id msgId,
            final ChatMembership member,
            final ChatChannel channel,
            final Trip trip,
            final Instant now) {
        final Instant clock = now == null ? Instant.now() : now;
        return getMessage(channelId, msgId)
                .filter(m -> ChatVisibility.isVisible(m, member, channel, trip, clock));
    }

    /**
     * Tombstone: clear body, set deletedAt/deletedBy. Never a Dynamo delete — already-polled clients need a
     * correction event.
     */
    protected Optional<ChatMessage> tombstoneMessage(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final String deletedBy) {
        final Optional<ChatMessage> existing = getMessage(channelId, msgId);
        return existing.isEmpty() ? Optional.empty() : rewriteMessage(existing.get().withDeleted(deletedBy));
    }

    /**
     * Re-points one message at another author, body and attachments untouched: a person merge
     * ({@code docs/person-delete.md}). The same write as a tombstone, so polling clients refetch it. Empty when the
     * message is gone.
     */
    protected Optional<ChatMessage> reassignAuthor(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final Person.Id newAuthorId) {
        final Optional<ChatMessage> existing = getMessage(channelId, msgId);
        return existing.isEmpty() ? Optional.empty() : rewriteMessage(existing.get().withAuthorId(newAuthorId));
    }

    /**
     * Tombstones ONE attachment of a message, leaving the rest (and the body) untouched. Same shape as a
     * message tombstone — never a removal from the list, so an already-polled client is told the photo was
     * withdrawn rather than watching it silently vanish. Empty when the message is gone, tombstoned as a
     * whole, or has no live attachment under that key.
     */
    protected Optional<ChatMessage> removeAttachment(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId,
            final String s3Key, final String deletedBy) {
        final Optional<ChatMessage> existing = getMessage(channelId, msgId);
        if (existing.isEmpty() || existing.get().isDeleted()) {
            return Optional.empty();
        }
        final List<ChatAttachment> replaced = tombstoneOne(existing.get().getAttachments(), s3Key, deletedBy);
        return replaced == null ? Optional.empty() : rewriteMessage(existing.get().withAttachments(replaced));
    }

    /**
     * Changes ONE live attachment's public-site flag, leaving the rest (and the body) untouched. The same
     * write as {@link #removeAttachment}, so the body hash and {@code mutationsVersion} move and a polling
     * client refetches the message. Empty when the message is gone, tombstoned, or has no live attachment
     * under that key.
     */
    protected Optional<ChatMessage> setAttachmentHidden(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final String s3Key, final boolean hidden) {
        return rewriteAttachment(channelId, msgId, s3Key, attachment -> attachment.withHidden(hidden));
    }

    /**
     * Records that ONE live attachment's renditions were turned a quarter in place: new dimensions, size and
     * thumbnail key, and {@code rev} one higher, through the same write as a visibility change, so the
     * mutation counter moves and polling clients refetch the message (and with it the new {@code ?r=}).
     */
    protected Optional<ChatMessage> rotateAttachment(final ChatChannel.Id channelId, final ChatMessage.Id msgId,
            final String s3Key, final int width, final int height, final long size, final String thumbKey) {
        return rewriteAttachment(channelId, msgId, s3Key,
                attachment -> attachment.rotated(width, height, size, thumbKey));
    }

    /**
     * Replaces ONE live attachment with {@code change} applied to it, leaving the rest (and the body)
     * untouched; the same write as {@link #removeAttachment}, so the body hash and {@code mutationsVersion}
     * move. A change that leaves the attachment equal writes nothing and announces nothing. Empty when the
     * message is gone, tombstoned, or has no live attachment under that key.
     */
    private Optional<ChatMessage> rewriteAttachment(final ChatChannel.Id channelId, final ChatMessage.Id msgId,
            final String s3Key, final UnaryOperator<ChatAttachment> change) {
        final Optional<ChatMessage> existing = getMessage(channelId, msgId);
        if (existing.isEmpty() || existing.get().isDeleted()) {
            return Optional.empty();
        }
        ChatAttachment before = null;
        ChatAttachment after = null;
        final List<ChatAttachment> out = new ArrayList<>();
        for (final ChatAttachment attachment : existing.get().getAttachments()) {
            if (before == null && !attachment.isDeleted() && s3Key.equals(attachment.getS3Key())) {
                before = attachment;
                after = change.apply(attachment);
                out.add(after);
            } else {
                out.add(attachment);
            }
        }
        if (before == null) {
            return Optional.empty();
        }
        if (before.equals(after)) {
            // Already so: nothing to write, and no mutation to announce.
            return existing;
        }
        return rewriteMessage(existing.get().withAttachments(out));
    }

    /**
     * The live message that carries a photo, searched forward from {@code fromMillis} -- a photo is staged
     * shortly before the message that sends it, and the key names the staging time, so the walk is short.
     * Raw rows, no visibility filter: this serves a mutation whose own authorization follows. Empty when
     * no message within {@code maxPages} pages carries the key.
     */
    protected Optional<ChatMessage> findMessageWithAttachment(
            final ChatChannel.Id channelId, final String s3Key, final long fromMillis, final int maxPages) {
        String after = fromMillis <= 0 ? null : ChatMessage.Id.of(fromMillis).getValue();
        for (int page = 0; page < maxPages; page++) {
            final List<ChatMessage> msgs = queryMessages(channelId.getValue(), after, null, true, 200);
            for (final ChatMessage msg : msgs) {
                if (!msg.isDeleted() && msg.getAttachments().stream()
                        .anyMatch(a -> !a.isDeleted() && s3Key.equals(a.getS3Key()))) {
                    return Optional.of(msg);
                }
            }
            if (msgs.size() < 200) {
                break;
            }
            after = msgs.get(msgs.size() - 1).getId().getValue();
        }
        return Optional.empty();
    }

    /** The list with the matching live attachment tombstoned, or null when nothing matched. */
    private static List<ChatAttachment> tombstoneOne(
            final List<ChatAttachment> attachments, final String s3Key, final String deletedBy) {
        boolean matched = false;
        final List<ChatAttachment> out = new ArrayList<>(attachments.size());
        for (final ChatAttachment attachment : attachments) {
            if (!matched && !attachment.isDeleted() && s3Key.equals(attachment.getS3Key())) {
                matched = true;
                out.add(attachment.deleted(deletedBy));
            } else {
                out.add(attachment);
            }
        }
        return matched ? out : null;
    }

    /**
     * Replaces a message body in place, stamping {@code editedAt}. Author and window checks live in the action
     * layer; this is the write.
     *
     * <p>The ZSET entry is untouched, so the message keeps its position in the log — an edit must not reorder a
     * conversation. Only the body hash and the Dynamo row change.
     */
    protected Optional<ChatMessage> editMessage(
            final ChatChannel.Id channelId, final ChatMessage.Id msgId, final String newBody) {
        final Optional<ChatMessage> existing = getMessage(channelId, msgId);
        return existing.isEmpty() || existing.get().isDeleted()
                ? Optional.empty() : rewriteMessage(existing.get().withBody(newBody));
    }

    /**
     * The one write behind every change to an already-sent message (delete, edit, a photo removed, hidden or
     * rotated): an unconditional put of the whole row, then the cached body, then the announcement. A message
     * that will not serialize writes nothing and announces nothing. The check lives here because the delete
     * once lacked it and went on to put the row with a null content.
     */
    private Optional<ChatMessage> rewriteMessage(final ChatMessage changed) {
        final String json = rows.toJson(changed);
        if (json == null) {
            return Optional.empty();
        }
        final Map<String, AttributeValue> item = messageItem(changed, json);
        final boolean saved = persistence.putItem(b -> b.tableName(MESSAGES_TABLE).item(item))
                .sdkHttpResponse().isSuccessful();
        if (!saved) {
            return Optional.empty();
        }
        cacheClient.putHashField(CacheKeys.chatBodyKey(changed.getChannelId().getValue()),
                changed.getId().getValue(), json);
        return announceMutation(changed);
    }

    /** A message's row: its key, its JSON and, when the channel's retention sets one, the TTL attribute. */
    private Map<String, AttributeValue> messageItem(final ChatMessage message, final String json) {
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(ATTR_CHANNEL_ID, persistence.toStrAttr(message.getChannelId().getValue()));
        item.put(ATTR_MSG_ID, persistence.toStrAttr(message.getId().getValue()));
        item.put(ATTR_CONTENT, persistence.toStrAttr(json));
        if (message.getExpiresAt() != null) {
            item.put(ATTR_EXPIRES_AT, AttributeValue.builder().n(Long.toString(message.getExpiresAt())).build());
        }
        return item;
    }

    /**
     * Bumps the mutation counter and nudges, so a change to an already-delivered message actually reaches clients.
     *
     * <p>Without this an edit or a delete was invisible to anyone already holding the message: the id does not
     * change, so the message never reappears on their cursor and their next poll returns nothing. Only a full page
     * reload showed the correction.
     */
    private Optional<ChatMessage> announceMutation(final ChatMessage changed) {
        final String cId = changed.getChannelId().getValue();
        cacheClient.increment(CacheKeys.chatMutationsVersionKey(cId), 1L, CacheKeys.GC_TTL);
        nudgeChannel(cId);
        return Optional.of(changed);
    }

    // --- read cursor (the cache answers every read; the membership row keeps a copy for when the cache has none) ---

    /**
     * Records how far someone has read. The cache copy is written every time, which renews its three months
     * ({@link CacheKeys#CHAT_CURSOR_TTL}); the {@code chat_members} row only when it does not already hold this
     * cursor, which the cached row answers, so a chat re-opened with nothing new costs no DynamoDB call (owner,
     * 2026-12-26).
     *
     * <p>Only a cursor in a message id's own form is stored ({@link #isCanonical}). It is the client's string, and
     * it now lands on a row that authorizes: one sized to fill the row would leave no room for the reason and date a
     * mute or a removal adds, so that person could no longer be muted or removed (review of the durable cursor).
     *
     * @param rowFloor the {@code joinedAt} of the row to create for a reader who has none, or null to create none
     *                 (their cursor then lives in the cache alone). The caller decides: a row puts someone on the
     *                 roster, and its {@code joinedAt} is what they may read back to.
     */
    protected Boolean saveCursor(final ChatChannel.Id channelId, final Person.Id personId,
            final ChatMessage.Id cursor, final Instant rowFloor) {
        if (channelId == null || personId == null || cursor == null || !isCanonical(cursor)) {
            return false;
        }
        final boolean cached = cacheClient.putValue(
                CacheKeys.chatCursorKey(channelId.getValue(), personId.getValue()),
                cursor.getValue(), CacheKeys.CHAT_CURSOR_TTL);
        final boolean stored = storeCursor(channelId, personId, cursor, rowFloor);
        return cached || stored;
    }

    /** {@link #persistCursor}, which may never fail a read receipt the cache already holds. */
    private boolean storeCursor(final ChatChannel.Id channelId, final Person.Id personId,
            final ChatMessage.Id cursor, final Instant rowFloor) {
        try {
            return persistCursor(channelId, personId, cursor, rowFloor);
        } catch (final RuntimeException ex) {
            log.warn("ChatDAO: read cursor of {} in {} was not stored on the membership row",
                    personId.getValue(), channelId.getValue(), ex);
            return false;
        }
    }

    /**
     * Writes the cursor onto the membership row, and never anything else. The row authorizes (REMOVED, muted,
     * guest), a read receipt is by far its most frequent write, and it arrives while a chat is busy, which is when
     * an administrator removes or mutes somebody: a plain read-then-put would write JOINED back over that. So the
     * put is conditional on the row still being exactly the one read here, strongly consistent, compared as the
     * stored text (a row an older build wrote does not re-serialize byte for byte). A lost race drops the write:
     * the cache still holds the cursor, and the next read receipt tries again. That guards the table; the cached
     * row is {@link #putMembershipIfUnchanged}'s care.
     */
    private boolean persistCursor(final ChatChannel.Id channelId, final Person.Id personId,
            final ChatMessage.Id cursor, final Instant rowFloor) {
        final Optional<ChatMembership> known = getMembership(channelId, personId);
        if (known.isPresent() && cursor.equals(known.get().getLastReadMessageId())) {
            return true;
        }
        if (known.isEmpty() && rowFloor == null) {
            return false;
        }
        final Map<String, AttributeValue> key = Map.of(
                ATTR_CHANNEL_ID, persistence.toStrAttr(channelId.getValue()),
                ATTR_PERSON_ID, persistence.toStrAttr(personId.getValue()));
        final Map<String, AttributeValue> stored =
                persistence.getItem(b -> b.tableName(MEMBERS_TABLE).key(key).consistentRead(true)).item();
        final String read = stored == null || stored.get(ATTR_CONTENT) == null ? null : stored.get(ATTR_CONTENT).s();
        // A row that is there but will not parse is left alone: creating one over it would be a blind overwrite.
        final ChatMembership row = read != null ? parseMembership(read)
                : rowFloor == null ? null : ChatMembership.joining(channelId, personId, rowFloor);
        if (row == null) {
            return false;
        }
        return cursor.equals(row.getLastReadMessageId()) || putMembershipIfUnchanged(row.withLastRead(cursor), read);
    }

    /**
     * Stores {@code member} only while the table still holds {@code read}, the content it was built from; null
     * means it was built from nothing, and is stored only while there is still no row.
     *
     * <p>The cached row is written BEFORE the table, the reverse of {@link #saveMembership}. Written after, it
     * could land on top of a removal that reached the table and the cache in between, and the cache, which is what
     * the read and post gates ask, would say JOINED until the partition's next reload, hours later. Written first,
     * anything saved after this put is also cached after it. When the put does not go through, the cached row is
     * not what the table holds, so the partition is dropped and the next read reloads it; never {@code remove},
     * which in a loaded partition means "no row", an implicit member.
     */
    private boolean putMembershipIfUnchanged(final ChatMembership member, final String read) {
        final Map<String, AttributeValue> item = memberItem(member);
        if (item == null) {
            return false;
        }
        final String channelId = member.getChannelId().getValue();
        boolean stored = false;
        memberCache.put(channelId, member);
        try {
            stored = persistence.putItem(b -> unchanged(b.tableName(MEMBERS_TABLE).item(item), read))
                    .sdkHttpResponse().isSuccessful();
            return stored;
        } catch (final ConditionalCheckFailedException changed) {
            log.debug("ChatDAO: membership {}/{} changed under a read cursor write, which is dropped",
                    channelId, member.getPersonId().getValue());
            return false;
        } finally {
            if (!stored) {
                memberCache.invalidate(channelId);
            }
        }
    }

    private static PutItemRequest.Builder unchanged(final PutItemRequest.Builder put, final String read) {
        if (read == null) {
            return put.conditionExpression("attribute_not_exists(#personId)")
                    .expressionAttributeNames(Map.of("#personId", ATTR_PERSON_ID));
        }
        return put.conditionExpression("#content = :read")
                .expressionAttributeNames(Map.of("#content", ATTR_CONTENT))
                .expressionAttributeValues(Map.of(":read", AttributeValue.builder().s(read).build()));
    }

    /**
     * How far someone has read: the cache's answer, else the membership row's, which is then put back in the cache
     * (a cursor that aged out of the cache, or a cache that lost it), but only into a key still empty: a read
     * receipt that landed since the miss is newer than the row this read, and the cache outranks the row. Empty
     * means they have never read this chat, or read it only as someone with no row and have not been seen for
     * {@link CacheKeys#CHAT_CURSOR_TTL}.
     *
     * <p>A cache hit renews the key's time, whoever asks (the badge poll, the push badge, the digest, the
     * person-removal scan). The badge poll reads every chat's cursor, so a cursor outlives its three months for as
     * long as its reader keeps using the site or an app, which matters most for a reader with no row, whose only copy
     * this is; and a key an older build wrote with a week to live is given its three months before that week ends,
     * without waiting for a read receipt no client sends for a chat with nothing new in it. The read and the
     * renewal are ONE command ({@code getValueAndRenew}): as a get and then an expire, that same poll paid two
     * awaited round trips for every chat.
     */
    protected Optional<ChatMessage.Id> getCursor(
            final ChatChannel.Id channelId, final Person.Id personId) {
        if (channelId == null || personId == null) {
            return Optional.empty();
        }
        final String key = CacheKeys.chatCursorKey(channelId.getValue(), personId.getValue());
        final Optional<String> cached = cacheClient.getValueAndRenew(key, CacheKeys.CHAT_CURSOR_TTL);
        if (cached.isPresent()) {
            return cached.map(ChatMessage.Id::from);
        }
        final Optional<ChatMessage.Id> stored =
                getMembership(channelId, personId).map(ChatMembership::getLastReadMessageId);
        stored.ifPresent(id -> cacheClient.putValueIfAbsent(key, id.getValue(), CacheKeys.CHAT_CURSOR_TTL));
        return stored;
    }

    /** Last-activity millis per channel, for the unread indicator and the "My Chats" sort. */
    protected Map<String, String> lastActivity() {
        return cacheClient.getHash(CacheKeys.CHAT_LAST_ACTIVITY);
    }

    // --- composer drafts (Valkey-authoritative; a lost draft costs re-typing, never a message) ---

    protected Boolean saveDraft(
            final ChatChannel.Id channelId, final Person.Id personId, final ChatDraft draft) {
        if (channelId == null || personId == null || draft == null) {
            return false;
        }
        final String json;
        try {
            json = mapper.writeValueAsString(draft);
        } catch (final IOException ex) {
            log.warn("Unable to serialize a chat draft for {}", channelId.getValue(), ex);
            return false;
        }
        return cacheClient.putValue(
                CacheKeys.chatDraftKey(channelId.getValue(), personId.getValue()),
                json, CacheKeys.CHAT_DRAFT_TTL);
    }

    protected Optional<ChatDraft> getDraft(final ChatChannel.Id channelId, final Person.Id personId) {
        if (channelId == null || personId == null) {
            return Optional.empty();
        }
        return cacheClient.getValue(CacheKeys.chatDraftKey(channelId.getValue(), personId.getValue()))
                .flatMap(this::parseDraft);
    }

    protected Boolean deleteDraft(final ChatChannel.Id channelId, final Person.Id personId) {
        if (channelId == null || personId == null) {
            return false;
        }
        return cacheClient.removeKey(CacheKeys.chatDraftKey(channelId.getValue(), personId.getValue()));
    }

    private Optional<ChatDraft> parseDraft(final String json) {
        try {
            return Optional.ofNullable(mapper.readValue(json, ChatDraft.class));
        } catch (final IOException ex) {
            // Convenience state: unreadable means absent, never an error surfaced to a composer.
            log.warn("Dropping an unparseable chat draft: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Messages after {@code since} (exclusive), oldest first — the poll hot path.
     *
     * <p>The Valkey buffer may only answer this when it is <em>provably complete</em> for the caller's cursor:
     * the buffer holds just the last {@code bufferMaxMessages} / {@code bufferMinutes}, so a client returning
     * after a day would otherwise be served the buffered tail, advance its cursor past the gap, and never see
     * the messages in between. See {@link #bufferCoversCursor}.
     */
    protected ChatPage getMessagesSince(
            final ChatChannel.Id channelId,
            final ChatMessage.Id since,
            final int limit,
            final ChatMembership member,
            final ChatChannel channel,
            final Trip trip,
            final Instant now) {
        final Read read = new Read(channelId.getValue(), since, limit <= 0 ? 200 : Math.min(limit, 200), channel,
                true);
        final List<ChatMessage> msgs = rowsSince(read);
        return withReactionMeta(channelId, toPage(filterVisible(msgs, member, channel, trip, now), msgs,
                msgs.size() >= read.limit(), OLDEST_FIRST, now));
    }

    /**
     * Everything a since-read needs, grouped so the legs below can be separate methods. {@code repopulate} is
     * false only for the unread count ({@link #rawMessagesAfter}): see there for why it must never refill the buffer.
     */
    private record Read(String channelId, ChatMessage.Id since, int limit, ChatChannel channel, boolean repopulate) {

        long sinceMillis() {
            return since == null ? -1L : since.getEpochMilli();
        }

        String sinceValue() {
            return since == null ? null : since.getValue();
        }
    }

    /**
     * Raw rows after the cursor, oldest first: from the buffer when it has been proven complete for this cursor
     * (an empty answer there is authoritative, which is what keeps an idle poll off DynamoDB entirely), otherwise
     * from DynamoDB.
     */
    private List<ChatMessage> rowsSince(final Read read) {
        if (bufferCoversCursor(read.channelId(), read.sinceMillis())) {
            // One more than the limit: the window may hold the watermark, which is not a message.
            final List<String> ids = cacheClient.getRangeByScore(CacheKeys.chatLogKey(read.channelId()),
                    read.sinceMillis() + 1, Double.POSITIVE_INFINITY, false, read.limit() + 1).stream()
                    .filter(id -> !BUFFER_WATERMARK.equals(id))
                    .limit(read.limit())
                    .toList();
            final List<ChatMessage> msgs = ids.isEmpty() ? List.of() : loadBodies(read.channelId(), ids);
            // Covered AGAIN after the range read: a send between the two reads trims the log from the bottom, and
            // the entries just above a cursor at the floor would be gone from the range, skipped for good. The
            // check before the read stays too: a refill landing after the read would make it look complete.
            if (msgs.size() == ids.size() && bufferCoversCursor(read.channelId(), read.sinceMillis())) {
                return msgs;
            }
            // Otherwise a body went missing independently of its log entry (the hash and the ZSET have separate
            // lifetimes and only the ZSET is trimmed), or the floor moved. Dropping it here would hide the message
            // *and* advance the cursor past it, losing it for good.
        }
        final QueryResponse page = queryPage(read.channelId(), read.sinceValue(), null, true, read.limit());
        final List<ChatMessage> msgs = toMessages(page.items(), read.limit());
        if (read.repopulate() && isWholeRange(page, read.limit())) {
            repopulateBuffer(read, msgs);
        }
        return msgs;
    }

    /** How long the hot buffer outlives a channel's last message: the channel's {@code bufferMinutes}. */
    private static Duration bufferTtl(final ChatChannel channel) {
        final int bufferMinutes = channel == null || channel.getSettings() == null
                ? 60 : channel.getSettings().getBufferMinutes();
        return Duration.ofMinutes(Math.max(1, bufferMinutes));
    }

    /**
     * Whether the hot buffer can be trusted to hold <em>every</em> message after {@code sinceMillis} — true only
     * when its oldest entry is at or below the cursor, so there is no gap between them. An empty or expired
     * buffer is never covering. Judged by SCORE, which for a message is its id's millis and for the
     * {@link #BUFFER_WATERMARK} the first millisecond it vouches for. A read with no cursor ({@code sinceMillis}
     * -1) is covered only by a watermark at 0, planted by a complete read of the whole channel: no message has a
     * score that low.
     */
    private boolean bufferCoversCursor(final String cId, final long sinceMillis) {
        final Map<String, Double> oldest = cacheClient.getScoredRange(
                CacheKeys.chatLogKey(cId), Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, false, 1);
        return !oldest.isEmpty() && oldest.values().iterator().next() <= sinceMillis + 1;
    }

    /**
     * Newest-first page for initial load / "load older". {@code before} exclusive upper bound (null = latest).
     * The returned {@link ChatPage#getCursor()} is the <em>oldest</em> id examined — pass it back as
     * {@code before} to page further back. It is not a poll cursor; {@code newestFirst} on the page says which.
     */
    protected ChatPage getMessagesBefore(
            final ChatChannel.Id channelId,
            final ChatMessage.Id before,
            final int limit,
            final ChatMembership member,
            final ChatChannel channel,
            final Trip trip,
            final Instant now) {
        final int capped = limit <= 0 ? 50 : Math.min(limit, 50);
        final List<ChatMessage> msgs = rowsBefore(channelId.getValue(), before, capped);
        final ChatPage page = toPage(filterVisible(msgs, member, channel, trip, now), msgs,
                msgs.size() >= capped, NEWEST_FIRST, now);
        return withReactionMeta(channelId, page);
    }

    /**
     * Raw rows below {@code before} (exclusive; null = from the newest), newest first: from the hot buffer when it
     * provably holds that whole page ({@link #bufferedBefore}), otherwise one bounded DynamoDB page. Read-only: a
     * history page never refills the buffer.
     */
    private List<ChatMessage> rowsBefore(final String channelId, final ChatMessage.Id before, final int limit) {
        return bufferedBefore(channelId, before, limit).orElseGet(
                () -> queryMessages(channelId, null, before == null ? null : before.getValue(), false, limit));
    }

    /**
     * The history page from the hot buffer, or empty when the buffer cannot prove it is the page DynamoDB would
     * return. It can when the read found {@code limit} messages (the log holds every message at or above its lowest
     * entry, so nothing is missing between them and {@code before}), or when it reached the watermark at 0: the
     * buffer then holds the whole channel, and a short page is the true end of history.
     *
     * <p>ONE scored read answers both, so the proof and the page come from the same instant. Read apart, a write's
     * trim between them could take the bottom entries (the watermark first) after the check had vouched for them.
     * Every body must be present too: the hash and the log have separate lifetimes, and a page that dropped a
     * message would also move the "load older" cursor past it.
     */
    private Optional<List<ChatMessage>> bufferedBefore(
            final String channelId, final ChatMessage.Id before, final int limit) {
        if (before != null && !isCanonical(before)) {
            return Optional.empty();
        }
        final double upper = before == null ? Double.POSITIVE_INFINITY : before.getEpochMilli() - 1;
        // One more than the limit: the range may hold the watermark, which is not a message.
        final Map<String, Double> entries = cacheClient.getScoredRange(
                CacheKeys.chatLogKey(channelId), Double.NEGATIVE_INFINITY, upper, true, limit + 1);
        final List<String> ids = entries.keySet().stream()
                .filter(id -> !BUFFER_WATERMARK.equals(id))
                .limit(limit)
                .toList();
        final Double watermark = entries.get(BUFFER_WATERMARK);
        if (ids.size() < limit && (watermark == null || watermark > 0)) {
            return Optional.empty();
        }
        final List<ChatMessage> msgs = ids.isEmpty() ? List.of() : loadBodies(channelId, ids);
        return msgs.size() == ids.size() ? Optional.of(msgs) : Optional.empty();
    }

    /**
     * Whether an id is in the one form the store and the buffer order alike. DynamoDB compares ids as TEXT and the
     * buffer by score, which agree only for the 13-digit form: past {@code "99"} or {@code "garbage"} the two would
     * answer different pages, so a read keyed by any other string goes to DynamoDB, as it always did.
     */
    private static boolean isCanonical(final ChatMessage.Id id) {
        return id.getEpochMilli() > 0 && id.equals(ChatMessage.Id.of(id.getEpochMilli()));
    }

    /**
     * Raw rows after {@code after} (exclusive), oldest first, <b>unfiltered</b>, for the unread count: the same
     * buffer-or-DynamoDB legs as {@link #getMessagesSince} ({@link #rowsSince}), but read-only on purpose: it never
     * refills the hot buffer, because an unread count is not a
     * reader's poll, and rows it pulled from DynamoDB would sit in the buffer with a gap above them that
     * {@link #bufferCoversCursor} cannot see, so another reader's poll would skip the gap (review of the count).
     */
    protected List<ChatMessage> rawMessagesAfter(
            final ChatChannel.Id channelId, final ChatMessage.Id after, final int limit) {
        if (channelId == null || after == null) {
            return List.of();
        }
        return rowsSince(new Read(channelId.getValue(), after, limit <= 0 ? 200 : Math.min(limit, 200), null, false));
    }

    /**
     * A newest-first page of raw rows, <b>unfiltered</b> by visibility — plumbing, not display. Exists for
     * photo-channel parent resolution, which must find the message that carried a photo even when the trip
     * channel's history settings would hide it from the resolving reader. The same buffer-or-DynamoDB legs as a
     * history page ({@link #rowsBefore}).
     */
    protected List<ChatMessage> rawMessagesBefore(
            final ChatChannel.Id channelId, final ChatMessage.Id before, final int limit) {
        if (channelId == null) {
            return List.of();
        }
        return rowsBefore(channelId.getValue(), before, limit <= 0 ? 200 : Math.min(limit, 200));
    }

    private List<ChatMessage> queryMessages(
            final String channelId,
            final String afterExclusive,
            final String beforeExclusive,
            final boolean forward,
            final int limit) {
        return toMessages(queryPage(channelId, afterExclusive, beforeExclusive, forward, limit).items(), limit);
    }

    /**
     * The one bounded page behind {@link #queryMessages}, whole, for a caller that must know whether it was the
     * end of the range: a page short of {@code limit} with no {@code LastEvaluatedKey} is ({@link #isWholeRange}).
     */
    private QueryResponse queryPage(
            final String channelId,
            final String afterExclusive,
            final String beforeExclusive,
            final boolean forward,
            final int limit) {
        final Map<String, String> names = new HashMap<>();
        names.put("#channelId", ATTR_CHANNEL_ID);
        final Map<String, AttributeValue> values = new HashMap<>();
        values.put(":c", AttributeValue.builder().s(channelId).build());
        final StringBuilder cond = new StringBuilder("#channelId = :c");
        if (afterExclusive != null) {
            names.put("#msgId", ATTR_MSG_ID);
            cond.append(" AND #msgId > :after");
            values.put(":after", AttributeValue.builder().s(afterExclusive).build());
        }
        if (beforeExclusive != null) {
            names.put("#msgId", ATTR_MSG_ID);
            cond.append(" AND #msgId < :before");
            values.put(":before", AttributeValue.builder().s(beforeExclusive).build());
        }
        // query(), NOT queryAll(): DynamoDB's limit caps one page, so a paginating read walks the whole
        // partition and only then truncates in memory -- every page load would read the channel's entire
        // history. A message log grows without bound, so this read must stay one bounded page.
        return persistence.query(b -> b.tableName(MESSAGES_TABLE)
                .keyConditionExpression(cond.toString())
                .expressionAttributeNames(names)
                .expressionAttributeValues(values)
                .scanIndexForward(forward)
                .limit(limit));
    }

    /**
     * Whether a page holds every row of its range. Counting RAW items, not parsed messages: an unreadable row is
     * still a row, and a short parsed list is no proof the range ended. {@code LastEvaluatedKey} covers DynamoDB
     * stopping at its 1 MB page size before reaching {@code limit}.
     */
    private static boolean isWholeRange(final QueryResponse page, final int limit) {
        return page.items().size() < limit && !(page.hasLastEvaluatedKey() && !page.lastEvaluatedKey().isEmpty());
    }

    /**
     * One bounded, oldest-first page of rows with ids in {@code [fromInclusive, toInclusive]}. A two-sided
     * window is ONE {@code BETWEEN} condition: DynamoDB refuses a key condition that names the sort key
     * twice ("{@code > :after AND < :before}" -- the shape the fake accepted and production rejected with a
     * 400 on every reaction-window read until 2026-10-16).
     */
    private List<ChatMessage> queryMessagesBetween(
            final String channelId, final String fromInclusive, final String toInclusive, final int limit) {
        final Map<String, String> names = Map.of("#channelId", ATTR_CHANNEL_ID, "#msgId", ATTR_MSG_ID);
        final Map<String, AttributeValue> values = Map.of(
                ":c", AttributeValue.builder().s(channelId).build(),
                ":lo", AttributeValue.builder().s(fromInclusive).build(),
                ":hi", AttributeValue.builder().s(toInclusive).build());
        return toMessages(
                persistence.query(b -> b.tableName(MESSAGES_TABLE)
                        .keyConditionExpression("#channelId = :c AND #msgId BETWEEN :lo AND :hi")
                        .expressionAttributeNames(names)
                        .expressionAttributeValues(values)
                        .scanIndexForward(true)
                        .limit(limit)).items(),
                limit);
    }

    private List<ChatMessage> toMessages(final List<Map<String, AttributeValue>> items, final int limit) {
        final List<ChatMessage> out = new ArrayList<>();
        for (final Map<String, AttributeValue> item : items) {
            if (out.size() >= limit) {
                break;
            }
            final AttributeValue content = item.get(ATTR_CONTENT);
            if (content != null) {
                final ChatMessage m = parseMessage(content.s());
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    private List<ChatMessage> loadBodies(final String channelId, final List<String> ids) {
        return parseBodies(ids, cacheClient.getHashFields(CacheKeys.chatBodyKey(channelId), ids));
    }

    /**
     * Parses bodies in the log's order. A short result means the buffer is missing a body for an id it still
     * lists; the caller must treat that as a miss rather than a shorter page.
     */
    private List<ChatMessage> parseBodies(final List<String> ids, final Map<String, String> bodies) {
        final List<ChatMessage> out = new ArrayList<>();
        for (final String id : ids) {
            final String json = bodies.get(id);
            if (json != null) {
                final ChatMessage m = parseMessage(json);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /**
     * Refills the hot buffer from a DynamoDB since-read, so the polls after it are answered from the buffer again.
     *
     * <p>Only a COMPLETE read refills it ({@link #isWholeRange}): every message after the cursor. A partial page is
     * not the whole tail, and its rows in the buffer would sit below a gap that
     * {@link #bufferCoversCursor} cannot see (it trusts the oldest entry), so the next poll would be answered from
     * the buffer and skip the gap for good.
     *
     * <p>A complete read also scores the {@link #BUFFER_WATERMARK} at the cursor plus one: "nothing is missing from
     * here up". Without it an empty read refilled nothing, so once a quiet channel's buffer expired, every poll of
     * every open client went to DynamoDB until someone posted. With it, a quiet channel costs one read per
     * {@code bufferMinutes}. A message saved after the query is safe: its own write adds it above the watermark.
     * There is ONE watermark, re-scored by each refill, so it can never crowd messages out of a read window. A refill
     * almost always comes from a cursor the buffer did not cover, below the watermark, so re-scoring lowers it; a
     * refill after a missing body can raise it, which only narrows what the buffer vouches for.
     *
     * <p>Only a canonical cursor refills. The store compares ids as TEXT, and a client may send any string: past
     * {@code "garbage"} or {@code "99"} it finds nothing, and a watermark planted from that empty answer would vouch
     * for history the buffer does not hold, so other readers would be served the tail and skip the rest.
     */
    private void repopulateBuffer(final Read read, final List<ChatMessage> msgs) {
        if (read.since() != null && !isCanonical(read.since())) {
            return;
        }
        final Map<String, Double> scores = new HashMap<>();
        final Map<String, String> bodies = new HashMap<>();
        scores.put(BUFFER_WATERMARK, (double) (read.sinceMillis() + 1));
        for (final ChatMessage m : msgs) {
            scores.put(m.getId().getValue(), (double) m.getId().getEpochMilli());
            final String json = rows.toJson(m);
            if (json != null) {
                bodies.put(m.getId().getValue(), json);
            }
        }
        final String logKey = CacheKeys.chatLogKey(read.channelId());
        final String bodyKey = CacheKeys.chatBodyKey(read.channelId());
        cacheClient.addScoredEntries(logKey, scores);
        if (!bodies.isEmpty()) {
            cacheClient.putHashFields(bodyKey, bodies);
        }
        // A refill after expiry creates the keys anew, and a key created without a TTL outlived every setting.
        final Duration ttl = bufferTtl(read.channel());
        cacheClient.expire(logKey, ttl);
        cacheClient.expire(bodyKey, ttl);
    }

    private List<ChatMessage> filterVisible(
            final List<ChatMessage> msgs,
            final ChatMembership member,
            final ChatChannel channel,
            final Trip trip,
            final Instant now) {
        final Instant clock = now == null ? Instant.now() : now;
        final List<ChatMessage> out = new ArrayList<>();
        for (final ChatMessage m : msgs) {
            if (ChatVisibility.isVisible(m, member, channel, trip, clock)) {
                out.add(m);
            }
        }
        return out;
    }

    /**
     * Builds a page. The cursor comes from {@code examined} (everything read from the store), <b>not</b> from
     * {@code visible} (what survived the filter). Taking it from the visible list means an invisible message at
     * the tail of a page leaves the cursor behind it, so the next poll re-reads the same rows and never advances
     * — a permanent spin that appears whenever retention expires mid-page or history is limited by join date.
     */
    private ChatPage toPage(final List<ChatMessage> visible, final List<ChatMessage> examined,
            final boolean hasMore, final boolean newestFirst, final Instant now) {
        final ChatMessage.Id cursor = examined.isEmpty()
                ? null : examined.get(examined.size() - 1).getId();
        return new ChatPage(visible, Map.of(), cursor, 0L, 0L, hasMore, newestFirst, Map.of(),
                now == null ? Instant.now() : now);
    }

    // --- reactions ---

    /**
     * Attaches reaction summaries and the channel's reaction version to a page.
     *
     * <p>The version is read even for an empty page, and that is deliberate: a reaction does not create a message,
     * so a woken long-poll finds nothing new on the message cursor and would return an empty page. If that page
     * carried no version, a reaction would never reach a client that already had the message it was attached to —
     * real-time reactions would silently not work while every individual piece looked correct.
     */
    private ChatPage withReactionMeta(final ChatChannel.Id channelId, final ChatPage page) {
        return withMutationsVersion(channelId, page, reactionsVersion(channelId.getValue()));
    }

    private ChatPage withMutationsVersion(
            final ChatChannel.Id channelId, final ChatPage page, final long reactionsVersion) {
        final Long mutations = mutationsVersion(channelId.getValue());
        return page.withReactions(summariesForPage(channelId, page), reactionsVersion, mutations);
    }

    private Map<ChatMessage.Id, ChatReactionSummary> summariesForPage(
            final ChatChannel.Id channelId, final ChatPage page) {
        // Only the VISIBLE messages: reactions inherit their target's visibility, so summarising a message the
        // reader may not see would leak that it exists (and who engaged with it) through the reaction chips.
        return cachedSummaries(channelId, page.getMessages());
    }

    /**
     * The channel's reaction counter. Zero when the cache is cold or down — see {@link ChatPage#getReactionsVersion}
     * for why zero must mean "not reported" rather than "no reactions".
     */
    private Long reactionsVersion(final String channelId) {
        return toVersion(cacheClient.getValue(CacheKeys.chatReactionsVersionKey(channelId)));
    }

    private Long mutationsVersion(final String channelId) {
        return toVersion(cacheClient.getValue(CacheKeys.chatMutationsVersionKey(channelId)));
    }

    private static Long toVersion(final Optional<String> raw) {
        if (raw.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.get().trim());
        } catch (final NumberFormatException ex) {
            return 0L;
        }
    }

    /**
     * Summaries for a page, served from the {@code rsum} hash and rebuilt from DynamoDB on a miss.
     *
     * <p>This cache is a <em>derived view of an authoritative store</em>, which is what makes it safe without a
     * lock: DynamoDB holds the reaction rows, so a racing refresh costs at most a briefly stale count that the next
     * read heals, and a flush costs a rebuild rather than correctness.
     *
     * <p><b>Messages with no reactions are cached too</b>, as empty summaries. Caching only the messages that have
     * reactions would mean any page containing a single reaction-free message missed on every read and re-queried
     * the whole range forever — which is most pages, so the cache would do nothing.
     */
    private Map<ChatMessage.Id, ChatReactionSummary> cachedSummaries(
            final ChatChannel.Id channelId, final List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return Map.of();
        }
        final List<String> fields = new ArrayList<>(messages.size());
        for (final ChatMessage m : messages) {
            fields.add(m.getId().getValue());
        }
        return summariesFromCacheOrStore(channelId, messages,
                cacheClient.getHashFields(CacheKeys.chatReactionSummaryKey(channelId.getValue()), fields));
    }

    private Map<ChatMessage.Id, ChatReactionSummary> summariesFromCacheOrStore(
            final ChatChannel.Id channelId,
            final List<ChatMessage> messages,
            final Map<String, String> cached) {
        final Map<ChatMessage.Id, ChatReactionSummary> hit = parseSummaries(messages, cached);
        if (hit != null) {
            return hit;
        }
        // Any miss rebuilds the whole page's range rather than the missing ids one at a time: the range is a single
        // Query either way, so one round trip is strictly cheaper than N and repopulates the neighbours as well.
        return cacheSummaries(channelId, summariesForMessages(channelId, messages));
    }

    /** Parsed summaries when every message was cached, or {@code null} when the page must be rebuilt. */
    private Map<ChatMessage.Id, ChatReactionSummary> parseSummaries(
            final List<ChatMessage> messages, final Map<String, String> cached) {
        if (cached == null || cached.size() < messages.size()) {
            return null;
        }
        final Map<ChatMessage.Id, ChatReactionSummary> out = new HashMap<>();
        for (final ChatMessage m : messages) {
            final String json = cached.get(m.getId().getValue());
            final ChatReactionSummary summary = json == null ? null : parse(json, ChatReactionSummary.class);
            if (summary == null) {
                return null;
            }
            out.put(m.getId(), summary);
        }
        return out;
    }

    private Map<ChatMessage.Id, ChatReactionSummary> cacheSummaries(
            final ChatChannel.Id channelId, final Map<ChatMessage.Id, ChatReactionSummary> summaries) {
        final Map<String, String> fields = new HashMap<>();
        for (final Map.Entry<ChatMessage.Id, ChatReactionSummary> e : summaries.entrySet()) {
            final String json = rows.toJson(e.getValue());
            if (json != null) {
                fields.put(e.getKey().getValue(), json);
            }
        }
        if (fields.isEmpty()) {
            return summaries;
        }
        final String key = CacheKeys.chatReactionSummaryKey(channelId.getValue());
        // Best effort: a cache write that fails degrades to a rebuild on the next read. GC_TTL bounds a
        // hash for a channel nobody reads any more.
        cacheClient.putHashFields(key, fields);
        cacheClient.expire(key, CacheKeys.GC_TTL);
        return summaries;
    }

    protected Boolean putReaction(final ChatReaction reaction) {
        if (reaction == null || reaction.getChannelId() == null || reaction.getTargetMessageId() == null
                || reaction.getPersonId() == null || reaction.getEmoji() == null) {
            return false;
        }
        final Map<String, AttributeValue> item = new HashMap<>();
        item.put(ATTR_CHANNEL_ID, persistence.toStrAttr(reaction.getChannelId().getValue()));
        item.put(ATTR_SK, persistence.toStrAttr(reaction.sortKey()));
        final String json = rows.toJson(reaction);
        if (json == null) {
            return false;
        }
        item.put(ATTR_CONTENT, persistence.toStrAttr(json));
        if (reaction.getExpiresAt() != null) {
            item.put(ATTR_EXPIRES_AT,
                    AttributeValue.builder().n(Long.toString(reaction.getExpiresAt())).build());
        }
        final boolean saved = persistence.putItem(b -> b.tableName(REACTIONS_TABLE).item(item))
                .sdkHttpResponse().isSuccessful();
        return afterReactionWritten(saved, reaction.getChannelId(), reaction.getTargetMessageId());
    }

    protected Boolean deleteReaction(
            final ChatChannel.Id channelId,
            final ChatMessage.Id targetMessageId,
            final Person.Id personId,
            final String emoji) {
        final Map<String, AttributeValue> key = Map.of(
                ATTR_CHANNEL_ID, AttributeValue.builder().s(channelId.getValue()).build(),
                ATTR_SK, AttributeValue.builder()
                        .s(ChatReaction.sortKey(targetMessageId, personId, emoji)).build());
        final boolean deleted = persistence.deleteItem(b -> b.tableName(REACTIONS_TABLE).key(key))
                .sdkHttpResponse().isSuccessful();
        return afterReactionWritten(deleted, channelId, targetMessageId);
    }

    /**
     * Every reaction {@code personId} left in the channel, gone -- account deletion. The table is keyed by
     * channel and (message, person, emoji), so this is one partition read filtered in memory; a leaving
     * account has too few of these to justify an index.
     */
    protected int deleteReactionsBy(final ChatChannel.Id channelId, final Person.Id personId) {
        if (channelId == null || personId == null) {
            return 0;
        }
        final Map<String, String> names = Map.of("#channelId", ATTR_CHANNEL_ID);
        final Map<String, AttributeValue> values = Map.of(
                ":c", AttributeValue.builder().s(channelId.getValue()).build());
        final List<ChatReaction> mine = persistence.queryAll(b -> b.tableName(REACTIONS_TABLE)
                        .keyConditionExpression("#channelId = :c")
                        .expressionAttributeNames(names)
                        .expressionAttributeValues(values)
                        .build())
                .stream()
                .map(item -> item.get(ATTR_CONTENT))
                .filter(c -> c != null)
                .map(c -> parseReaction(c.s()))
                .filter(r -> r != null && personId.equals(r.getPersonId()))
                .toList();
        for (final ChatReaction reaction : mine) {
            deleteReaction(channelId, reaction.getTargetMessageId(), personId, reaction.getEmoji());
        }
        return mine.size();
    }

    /**
     * Post-write bookkeeping shared by add and remove: drop the stale summary, bump the version, nudge.
     *
     * <p>Order matters. The summary field is dropped <em>before</em> the version is published, so a client that
     * refetches the instant it sees the new version cannot be served the pre-write summary it was told to replace.
     * The nudge goes last, for the same reason it does on the message path: whoever it wakes must already be able
     * to read the change it is telling them about.
     */
    private Boolean afterReactionWritten(
            final boolean ok, final ChatChannel.Id channelId, final ChatMessage.Id targetMessageId) {
        if (!ok) {
            return false;
        }
        final String cId = channelId.getValue();
        cacheClient.removeHashField(CacheKeys.chatReactionSummaryKey(cId), targetMessageId.getValue());
        bumpReactionsVersion(cId);
        nudgeChannel(cId);
        return true;
    }

    private Optional<Long> bumpReactionsVersion(final String channelId) {
        return cacheClient.increment(CacheKeys.chatReactionsVersionKey(channelId), 1L, CacheKeys.GC_TTL);
    }

    /**
     * Wakes parked readers for a change that is not a new message — a reaction, an edit, or a tombstone.
     *
     * <p>The watermark is 0 because none of these has a message id to advance a cursor to. That is harmless: the
     * nudge only means "look again", and a woken reader re-reads its cursor, its summaries and its versions anyway.
     */
    private boolean nudgeChannel(final String channelId) {
        return cacheClient.publish(
                CacheKeys.chatPubSubChannelFor(channelId), ChatNudge.encode(channelId, 0L));
    }

    /**
     * Summaries for an explicit message-id window, for a client refetching after the version changed. Every client
     * of the channel asks at once after a bump, so the window is answered from the caches when the hot buffer holds
     * it ({@link #bufferedWindow}): its messages from the buffer, their summaries from the same {@code rsum} path a
     * page uses. Otherwise from DynamoDB, as before.
     */
    protected Map<ChatMessage.Id, ChatReactionSummary> summariesForWindow(
            final ChatChannel.Id channelId,
            final ChatMessage.Id oldest,
            final ChatMessage.Id newest) {
        if (channelId == null || oldest == null || newest == null || oldest.compareTo(newest) > 0) {
            return Map.of();
        }
        return bufferedWindow(channelId.getValue(), oldest, newest)
                .map(msgs -> reactedOnly(cachedSummaries(channelId, msgs)))
                .orElseGet(() -> storeWindow(channelId, oldest, newest));
    }

    /** The window from DynamoDB: the reaction rows in its range, with the photo fold read from its message rows. */
    private Map<ChatMessage.Id, ChatReactionSummary> storeWindow(
            final ChatChannel.Id channelId, final ChatMessage.Id oldest, final ChatMessage.Id newest) {
        return foldWindow(channelId, oldest, newest,
                summarizeByTarget(getReactionsForRange(channelId, oldest, newest)));
    }

    /**
     * The window's messages from the hot buffer, or empty when it cannot prove it holds them all: covered when the
     * log's lowest entry is at or below {@code oldest} (inclusive, unlike a since-read's cursor), the watermark
     * skipped, every body present. A window the buffer only partly holds would leave the rest ABSENT, which a
     * client reads as "no reactions" and clears their chips.
     *
     * <p>ONE ascending read from the bottom of the log, so the floor and the window come from the same instant
     * (read apart, a write's trim between them could take window entries the floor had vouched for). The log holds
     * a few hundred entries; one that reaches the cap is not trusted.
     */
    private Optional<List<ChatMessage>> bufferedWindow(
            final String channelId, final ChatMessage.Id oldest, final ChatMessage.Id newest) {
        if (!isCanonical(oldest) || !isCanonical(newest)) {
            return Optional.empty();
        }
        final Map<String, Double> entries = cacheClient.getScoredRange(CacheKeys.chatLogKey(channelId),
                Double.NEGATIVE_INFINITY, newest.getEpochMilli(), false, WINDOW_MAX_ENTRIES + 1);
        final long from = oldest.getEpochMilli();
        if (entries.isEmpty() || entries.size() > WINDOW_MAX_ENTRIES || entries.values().iterator().next() > from) {
            return Optional.empty();
        }
        final List<String> ids = entries.entrySet().stream()
                .filter(e -> e.getValue() >= from && !BUFFER_WATERMARK.equals(e.getKey()))
                .map(Map.Entry::getKey)
                .toList();
        final List<ChatMessage> msgs = ids.isEmpty() ? List.of() : loadBodies(channelId, ids);
        return msgs.size() == ids.size() ? Optional.of(msgs) : Optional.empty();
    }

    /**
     * The window contract on page-shaped summaries: a message with no reactions anywhere (its own or its photos')
     * is ABSENT, never an empty entry. The page path's summaries are already folded with photo reactions
     * ({@link #summarize}, and {@link #cacheSummaries} stores the folded value), so nothing is folded again here.
     */
    private static Map<ChatMessage.Id, ChatReactionSummary> reactedOnly(
            final Map<ChatMessage.Id, ChatReactionSummary> summaries) {
        final Map<ChatMessage.Id, ChatReactionSummary> out = new HashMap<>();
        for (final Map.Entry<ChatMessage.Id, ChatReactionSummary> e : summaries.entrySet()) {
            if (e.getValue() != null && e.getValue().totalCount() > 0) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    /**
     * Folds photo reactions into a window refetch. The window read has no message list, but the fold needs
     * the attachments, so the window's rows are read here (bounded pages — a window is what one client has
     * on screen). Entries whose folded summary stays empty remain absent, preserving the window contract
     * ("absent = no reactions").
     */
    private Map<ChatMessage.Id, ChatReactionSummary> foldWindow(
            final ChatChannel.Id channelId,
            final ChatMessage.Id oldest,
            final ChatMessage.Id newest,
            final Map<ChatMessage.Id, ChatReactionSummary> direct) {
        if (channelId.tripIdOrNull() == null) {
            return direct;
        }
        final Map<ChatMessage.Id, List<String>> keysByMsg =
                attachmentKeysByMessage(windowMessages(channelId, oldest, newest));
        if (keysByMsg.isEmpty()) {
            return direct;
        }
        final Map<String, PhotoChatMeta> meta = photoMeta(distinctKeys(keysByMsg));
        for (final Map.Entry<ChatMessage.Id, List<String>> e : keysByMsg.entrySet()) {
            final ChatReactionSummary base =
                    direct.getOrDefault(e.getKey(), ChatReactionSummary.empty(e.getKey()));
            final ChatReactionSummary folded =
                    ChatReactionSummary.foldCounts(base, rootSummaries(meta, e.getValue()));
            if (folded.totalCount() > 0) {
                direct.put(e.getKey(), folded);
            }
        }
        return direct;
    }

    /** The window's message rows, inclusive on both ends, read in bounded pages. */
    private List<ChatMessage> windowMessages(
            final ChatChannel.Id channelId, final ChatMessage.Id oldest, final ChatMessage.Id newest) {
        final List<ChatMessage> out = new ArrayList<>();
        String from = oldest.getValue();
        final String to = newest.getValue();
        for (int page = 0; page < 5; page++) {
            final List<ChatMessage> batch = queryMessagesBetween(channelId.getValue(), from, to, 200);
            out.addAll(batch);
            if (batch.size() < 200) {
                return out;
            }
            from = batch.get(batch.size() - 1).getId().next().getValue();
        }
        // A five-page window means the client asked about ~1000 on-screen messages; fold what was read
        // rather than walking an arbitrarily wide range.
        log.warn("Chat reaction window unusually large; photo fold truncated at {} messages for {}",
                out.size(), channelId.getValue());
        return out;
    }

    /**
     * Folds loose reaction rows by target, for the window read where there is no message list to key off. Only
     * messages that actually have reactions appear, which is what a refetching client needs: an absent entry means
     * "no reactions", and it already knows which messages it is asking about.
     */
    private static Map<ChatMessage.Id, ChatReactionSummary> summarizeByTarget(final List<ChatReaction> reactions) {
        final Map<ChatMessage.Id, List<ChatReaction>> byMsg = new HashMap<>();
        for (final ChatReaction r : reactions) {
            byMsg.computeIfAbsent(r.getTargetMessageId(), k -> new ArrayList<>()).add(r);
        }
        final Map<ChatMessage.Id, ChatReactionSummary> out = new HashMap<>();
        for (final Map.Entry<ChatMessage.Id, List<ChatReaction>> e : byMsg.entrySet()) {
            out.put(e.getKey(), ChatReactionSummary.fromReactions(e.getKey(), e.getValue()));
        }
        return out;
    }

    /** The current reaction version, for a client that wants it without reading a page. */
    protected Long currentReactionsVersion(final ChatChannel.Id channelId) {
        return reactionsVersion(channelId.getValue());
    }

    /**
     * Every reaction on a contiguous range of messages, in one Query.
     *
     * <p>This is the read the row-per-reaction design buys: because {@code msgId} is a fixed-width 13-digit number,
     * the reactions for a message range are themselves contiguous in the sort key, so a whole page costs one round
     * trip rather than one per message.
     *
     * <p><b>{@code queryAll} is deliberate here</b>, despite the rule that it must not be used on an
     * unbounded-growth partition. It paginates until the <em>key range</em> is exhausted, and this range is bounded
     * by the caller's page — so it is bounded by (messages per page × reactions per message), not by the channel's
     * lifetime. A bounded {@code query()} would be actively wrong: a truncated result silently undercounts, and a
     * reaction chip that reads "2" when three people reacted is indistinguishable from correct.
     */
    protected List<ChatReaction> getReactionsForRange(
            final ChatChannel.Id channelId,
            final ChatMessage.Id oldest,
            final ChatMessage.Id newest) {
        if (channelId == null || oldest == null || newest == null) {
            return List.of();
        }
        final Map<String, String> names = Map.of("#channelId", ATTR_CHANNEL_ID, "#sk", ATTR_SK);
        final Map<String, AttributeValue> values = Map.of(
                ":c", AttributeValue.builder().s(channelId.getValue()).build(),
                ":lo", AttributeValue.builder().s(ChatReaction.rangeLower(oldest)).build(),
                ":hi", AttributeValue.builder().s(ChatReaction.rangeUpper(newest)).build());
        return persistence.queryAll(b -> b.tableName(REACTIONS_TABLE)
                        .keyConditionExpression("#channelId = :c AND #sk BETWEEN :lo AND :hi")
                        .expressionAttributeNames(names)
                        .expressionAttributeValues(values)
                        .build())
                .stream()
                .map(item -> item.get(ATTR_CONTENT))
                .filter(c -> c != null)
                .map(c -> parseReaction(c.s()))
                .filter(r -> r != null)
                .toList();
    }

    protected Map<ChatMessage.Id, ChatReactionSummary> summariesForMessages(
            final ChatChannel.Id channelId, final List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return Map.of();
        }
        ChatMessage.Id oldest = messages.get(0).getId();
        ChatMessage.Id newest = messages.get(0).getId();
        for (final ChatMessage m : messages) {
            if (m.getId().compareTo(oldest) < 0) {
                oldest = m.getId();
            }
            if (m.getId().compareTo(newest) > 0) {
                newest = m.getId();
            }
        }
        return summarize(channelId, messages, getReactionsForRange(channelId, oldest, newest));
    }

    /** Folds a page's reaction rows into one summary per message — every message gets an entry, even if empty. */
    private Map<ChatMessage.Id, ChatReactionSummary> summarize(
            final ChatChannel.Id channelId, final List<ChatMessage> messages, final List<ChatReaction> reactions) {
        final Map<ChatMessage.Id, List<ChatReaction>> byMsg = new HashMap<>();
        for (final ChatReaction r : reactions) {
            byMsg.computeIfAbsent(r.getTargetMessageId(), k -> new ArrayList<>()).add(r);
        }
        final Map<ChatMessage.Id, ChatReactionSummary> out = new HashMap<>();
        for (final ChatMessage m : messages) {
            out.put(m.getId(), ChatReactionSummary.fromReactions(
                    m.getId(), byMsg.getOrDefault(m.getId(), List.of())));
        }
        return foldPhotoReactions(channelId, attachmentKeysByMessage(messages), out);
    }

    /**
     * Folds each photo's own reactions into the summary of the message that carried it — trip channels only
     * (the {@code tripIdOrNull} guard also keeps a photo channel from folding recursively). Photo reactions
     * live in the photo's channel, so without this fold a reaction on a photo never reaches the chip on the
     * message. The counts land in {@code overflowCount} (SUM semantics; see
     * {@link ChatReactionSummary#foldCounts}), and because the folded result is what
     * {@link #cacheSummaries} stores, the existing drop-field/bump/nudge contract delivers photo-reaction
     * updates to chat clients with no client protocol change.
     */
    private Map<ChatMessage.Id, ChatReactionSummary> foldPhotoReactions(
            final ChatChannel.Id channelId,
            final Map<ChatMessage.Id, List<String>> keysByMsg,
            final Map<ChatMessage.Id, ChatReactionSummary> summaries) {
        if (channelId == null || channelId.tripIdOrNull() == null || keysByMsg.isEmpty()) {
            return summaries;
        }
        final Map<String, PhotoChatMeta> meta = photoMeta(distinctKeys(keysByMsg));
        for (final Map.Entry<ChatMessage.Id, List<String>> e : keysByMsg.entrySet()) {
            final ChatReactionSummary direct = summaries.get(e.getKey());
            if (direct != null) {
                summaries.put(e.getKey(),
                        ChatReactionSummary.foldCounts(direct, rootSummaries(meta, e.getValue())));
            }
        }
        return summaries;
    }

    private static Map<ChatMessage.Id, List<String>> attachmentKeysByMessage(final List<ChatMessage> messages) {
        final Map<ChatMessage.Id, List<String>> out = new HashMap<>();
        for (final ChatMessage m : messages) {
            for (final ChatAttachment a : m.getAttachments()) {
                if (a != null && a.getS3Key() != null) {
                    out.computeIfAbsent(m.getId(), k -> new ArrayList<>()).add(a.getS3Key());
                }
            }
        }
        return out;
    }

    private static List<String> distinctKeys(final Map<ChatMessage.Id, List<String>> keysByMsg) {
        final List<String> out = new ArrayList<>();
        for (final List<String> keys : keysByMsg.values()) {
            for (final String key : keys) {
                if (!out.contains(key)) {
                    out.add(key);
                }
            }
        }
        return out;
    }

    private static List<ChatReactionSummary> rootSummaries(
            final Map<String, PhotoChatMeta> meta, final List<String> keys) {
        final List<ChatReactionSummary> out = new ArrayList<>();
        for (final String key : keys) {
            final PhotoChatMeta m = meta.get(key);
            if (m != null) {
                out.add(m.getRootReactions());
            }
        }
        return out;
    }

    // --- photo channels (per-image comment threads; channel id shape photo:{s3Key}) ---

    /**
     * Batch per-photo meta (comment count + the photo's own reactions), cache-first with per-key rebuild.
     * Same derived-view safety argument as the reaction summaries: DynamoDB is authoritative, so a racing
     * rebuild costs at most a briefly stale count that the next write's field-drop heals.
     */
    protected Map<String, PhotoChatMeta> photoMeta(final List<String> s3Keys) {
        if (s3Keys == null || s3Keys.isEmpty()) {
            return Map.of();
        }
        final Map<String, String> cached = cacheClient.getHashFields(CacheKeys.chatPhotoMetaKey(), s3Keys);
        final Map<String, PhotoChatMeta> out = new HashMap<>();
        final Map<String, String> rebuilt = new HashMap<>();
        for (final String key : s3Keys) {
            final PhotoChatMeta hit = parse(cached.get(key), PhotoChatMeta.class);
            out.put(key, hit == null ? rebuildPhotoMeta(key, rebuilt) : hit);
        }
        if (!rebuilt.isEmpty()) {
            cacheClient.putHashFields(CacheKeys.chatPhotoMetaKey(), rebuilt);
            cacheClient.expire(CacheKeys.chatPhotoMetaKey(), CacheKeys.GC_TTL);
        }
        return out;
    }

    private PhotoChatMeta rebuildPhotoMeta(final String s3Key, final Map<String, String> writeBack) {
        final ChatChannel.Id photoId = ChatChannel.Id.forPhoto(s3Key);
        final PhotoChatMeta meta = new PhotoChatMeta(
                countComments(photoId),
                ChatReactionSummary.fromReactions(PhotoChatMeta.PHOTO_ROOT,
                        getReactionsForRange(photoId, PhotoChatMeta.PHOTO_ROOT, PhotoChatMeta.PHOTO_ROOT)));
        final String json = rows.toJson(meta);
        if (json != null) {
            writeBack.put(s3Key, json);
        }
        return meta;
    }

    /**
     * Non-deleted comments in a photo thread. {@code queryAll} is safe here for the same reason it is on the
     * reaction range: a single photo's thread is humanly bounded, not an unbounded-growth partition.
     */
    private int countComments(final ChatChannel.Id photoChannelId) {
        final Map<String, String> names = Map.of("#channelId", ATTR_CHANNEL_ID);
        final Map<String, AttributeValue> values =
                Map.of(":c", AttributeValue.builder().s(photoChannelId.getValue()).build());
        final List<Map<String, AttributeValue>> rows = persistence.queryAll(b -> b.tableName(MESSAGES_TABLE)
                .keyConditionExpression("#channelId = :c")
                .expressionAttributeNames(names)
                .expressionAttributeValues(values)
                .build());
        int count = 0;
        for (final Map<String, AttributeValue> row : rows) {
            final AttributeValue content = row.get(ATTR_CONTENT);
            final ChatMessage m = content == null ? null : parseMessage(content.s());
            if (m != null && !m.isDeleted()) {
                count++;
            }
        }
        return count;
    }

    /** Drops one photo's cached meta so the next read rebuilds it. Best effort, like every field drop. */
    protected Boolean invalidatePhotoMeta(final String s3Key) {
        if (s3Key == null || s3Key.isBlank()) {
            return false;
        }
        cacheClient.removeHashField(CacheKeys.chatPhotoMetaKey(), s3Key);
        return true;
    }

    /**
     * After a photo-thread write, invalidates the parent message's folded summary and tells the trip channel's
     * clients to refetch — same drop-field / bump-version / nudge order as {@link #afterReactionWritten}, aimed
     * at the parent. No parent recorded (pre-chat photo, or the message expired) means nothing to roll up.
     */
    protected Boolean rollupToParent(final ChatChannel photoChannel) {
        if (photoChannel == null || photoChannel.getParentChannelId() == null
                || photoChannel.getParentMsgId() == null) {
            return false;
        }
        final String parentId = photoChannel.getParentChannelId().getValue();
        cacheClient.removeHashField(
                CacheKeys.chatReactionSummaryKey(parentId), photoChannel.getParentMsgId().getValue());
        bumpReactionsVersion(parentId);
        nudgeChannel(parentId);
        return true;
    }

    /**
     * Removes a channel and everything under it — rows in all four tables plus every cache key. Built for the
     * photo delete cascade but channel-shape agnostic, and idempotent: deleting absent rows succeeds, so a
     * replayed cascade is harmless. Returns the channel as it was, because the caller rolls up to its parent.
     *
     * <p>{@code cmid:} idempotency keys are per (channel, person, clientMessageId) and not enumerable, so they
     * are left to their 24 h TTL — a resend collapsing onto a purged message id resolves to an empty read.
     */
    protected Optional<ChatChannel> purgeChannel(final ChatChannel.Id id) {
        if (id == null) {
            return Optional.empty();
        }
        final Optional<ChatChannel> channel = getChannel(id);
        final String cId = id.getValue();
        purgeRows(MESSAGES_TABLE, ATTR_MSG_ID, cId);
        purgeRows(REACTIONS_TABLE, ATTR_SK, cId);
        purgeRows(MEMBERS_TABLE, ATTR_PERSON_ID, cId);
        persistence.deleteItem(b -> b.tableName(CHANNELS_TABLE)
                .key(Map.of(ATTR_CHANNEL_ID, AttributeValue.builder().s(cId).build())));
        channelCache.remove(cId);
        cacheClient.removeKey(CacheKeys.chatLogKey(cId));
        cacheClient.removeKey(CacheKeys.chatBodyKey(cId));
        memberCache.invalidate(cId);
        cacheClient.removeKey(CacheKeys.chatReactionSummaryKey(cId));
        cacheClient.removeKey(CacheKeys.chatReactionsVersionKey(cId));
        cacheClient.removeKey(CacheKeys.chatMutationsVersionKey(cId));
        cacheClient.removeHashField(CacheKeys.CHAT_LAST_ACTIVITY, cId);
        final String photoKey = id.photoKeyOrNull();
        if (photoKey != null) {
            invalidatePhotoMeta(photoKey);
        }
        return channel;
    }

    private void purgeRows(final String table, final String sortAttr, final String channelId) {
        final Map<String, String> names = Map.of("#channelId", ATTR_CHANNEL_ID);
        final Map<String, AttributeValue> values =
                Map.of(":c", AttributeValue.builder().s(channelId).build());
        final List<Map<String, AttributeValue>> rows = persistence.queryAll(b -> b.tableName(table)
                .keyConditionExpression("#channelId = :c")
                .expressionAttributeNames(names)
                .expressionAttributeValues(values)
                .build());
        for (final Map<String, AttributeValue> row : rows) {
            final AttributeValue sort = row.get(sortAttr);
            if (sort != null) {
                persistence.deleteItem(b -> b.tableName(table).key(Map.of(
                        ATTR_CHANNEL_ID, AttributeValue.builder().s(channelId).build(),
                        sortAttr, sort)));
            }
        }
    }

    // --- parse/serialize ---

    private static boolean isConditionalFailure(final Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof ConditionalCheckFailedException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private ChatChannel parseChannel(final String json) {
        return parse(json, ChatChannel.class);
    }

    private ChatMembership parseMembership(final String json) {
        return parse(json, ChatMembership.class);
    }

    private ChatMessage parseMessage(final String json) {
        return parse(json, ChatMessage.class);
    }

    private ChatReaction parseReaction(final String json) {
        return parse(json, ChatReaction.class);
    }

    private <T> T parse(final String json, final Class<T> type) {
        return json == null ? null : rows.parse(type, json);
    }
}
