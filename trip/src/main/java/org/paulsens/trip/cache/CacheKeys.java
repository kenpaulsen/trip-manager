package org.paulsens.trip.cache;

import java.time.Duration;

/**
 * Single authority for shared-cache key names. Every key written by the data layer starts with {@link #FORMAT_VERSION}
 * so an incompatible change to the cached JSON format can be rolled out by bumping the prefix (old instances keep
 * reading their own keys; abandoned keys age out via {@link #GC_TTL} or explicit clear).
 *
 * <p>Entity data uses <strong>soft revalidate</strong>: {@link #LOADED_AT} (or binding marker epoch) records the last
 * full load from Dynamo. After {@link #SOFT_TTL}, reads still return cache hits immediately and a background reload
 * may run (read-triggered; idle partitions can stay soft-stale until next access — admin clear for impatient cases).
 * Write-through does <em>not</em> refresh {@link #LOADED_AT}. Hard {@code EXPIRE} of {@link #GC_TTL} is only a
 * hygiene backstop for abandoned keys / GB-hour billing, not the primary coherence mechanism.</p>
 */
public final class CacheKeys {
    /** Bump (t1: -> t2:) on any incompatible change to the cached value format. */
    public static final String FORMAT_VERSION = "t1:";

    // Privileges are partitioned by trip: one hash per partition (PRIV_PREFIX + partition), field = base priv name,
    // value = Privilege JSON. The partition is the tripId for trip-scoped privileges, or PRIV_GLOBAL_PARTITION.
    // A single loaded marker (PRIV_LOADED) covers all partitions -- one scan rebuilds them together. See
    // PrivilegeIndex.
    public static final String PRIV_PREFIX = FORMAT_VERSION + "priv:";
    public static final String PRIV_GLOBAL_PARTITION = "__global__";
    public static final String PRIV_LOADED = FORMAT_VERSION + "priv_loaded";

    public static String privPartitionKey(final String partition) {
        return PRIV_PREFIX + partition;
    }

    // Trips are point entries (no whole-table hash): TRIP_PREFIX + {tripId}.
    public static final String TRIP_PREFIX = FORMAT_VERSION + "trip:";

    // Trip indexes, one pair per ORGANIZATION (owner, 2026-12-01: trips are listed by organization, and no list
    // reads a site-wide key). Per org: a date index (sorted set, member = tripId, score = endDate epoch millis)
    // and a person index (lex sorted set, member = "userId|tripId"). One loaded marker covers every org, and the
    // orgs set names every org that has index keys, so a missing key reads as "no trips" only for an org the
    // set does not name. See TripIndex.
    public static final String ORG_TRIPS_PREFIX = FORMAT_VERSION + "o:";
    public static final String ORG_TRIPS_ORGS = FORMAT_VERSION + "idx:orgtrips:orgs";
    public static final String ORG_TRIPS_LOADED = FORMAT_VERSION + "idx:orgtrips:loaded";

    /** One organization's trip date index: {@code t1:o:{orgId}:idx:trips}. */
    public static String orgTripsByDate(final String orgId) {
        return ORG_TRIPS_PREFIX + orgId + ":idx:trips";
    }

    /** One organization's person-to-trip index: {@code t1:o:{orgId}:idx:person_trips}. */
    public static String orgTripsByPerson(final String orgId) {
        return ORG_TRIPS_PREFIX + orgId + ":idx:person_trips";
    }

    // People are point entries (no whole-table hash): PERSON_PREFIX + {personId}.
    public static final String PERSON_PREFIX = FORMAT_VERSION + "person:";

    // Families are point entries: FAMILY_PREFIX + {familyId}. Reverse lookup is Person.familyId, so there is
    // no scan path and no index.
    public static final String FAMILY_PREFIX = FORMAT_VERSION + "family:";

    // Trip budgets are point entries: BUDGET_PREFIX + {tripId} (one row per trip, lines inline).
    public static final String BUDGET_PREFIX = FORMAT_VERSION + "budget:";

    // Trip expense reports are point entries too: EXPENSE_PREFIX + {tripId} (one row per trip, lines inline).
    public static final String EXPENSE_PREFIX = FORMAT_VERSION + "expense:";

    // An organization's waiver documents: one partition hash per org (WAIVER_PREFIX + {orgId}), field = the
    // document id. The signatures are WAIVER_ACCEPT_PREFIX, below.
    public static final String WAIVER_PREFIX = FORMAT_VERSION + "waiver:";
    // A trip's waiver signatures (waiver_acceptances): one partition hash per trip (WAIVER_ACCEPT_PREFIX +
    // {tripId}), field = the row's sort key. Its own prefix, not nested under WAIVER_PREFIX, whose keyspace is
    // WAIVER_PREFIX + orgId. Both are the WAIVER cache scope.
    public static final String WAIVER_ACCEPT_PREFIX = FORMAT_VERSION + "waiver_accept:";

    // An organization's store settings are point entries: STORE_SETTINGS_PREFIX + {orgId} (one row per org, and
    // "none" is cached too: the menu asks of every organization, most of which have no store).
    public static final String STORE_SETTINGS_PREFIX = FORMAT_VERSION + "store_settings:";
    // An organization's catalog: one partition hash per org (STORE_PRODUCT_PREFIX + {orgId}), field = the
    // product id. Orders are never cached. Both prefixes are the STORE cache scope.
    public static final String STORE_PRODUCT_PREFIX = FORMAT_VERSION + "store_product:";

    // Organizations: the whole (small) table in ONE hash, like config/media -- org lists render on ordinary
    // admin pages and pickers, so a read must be one HGETALL. Membership rows are a per-org partition hash
    // (append the orgId); the reverse edge is Person.orgIds, so there is no by-person partition.
    public static final String ORG_PREFIX = FORMAT_VERSION + "org:";
    public static final String ORG_PARTITION = "__all__";
    public static final String ORG_LOADED = FORMAT_VERSION + "org_loaded";
    public static final String ORG_MEMBER_PREFIX = FORMAT_VERSION + "org_member:";
    // Airports: the whole (small, global) list in ONE hash, like organizations: every flight editor's picker and
    // the message sweep read it.
    public static final String AIRPORT_PREFIX = FORMAT_VERSION + "airport:";
    public static final String AIRPORT_PARTITION = "__all__";
    public static final String AIRPORT_LOADED = FORMAT_VERSION + "airport_loaded";
    // Mail problems: the addresses our mail cannot reach, in ONE hash; every send looks its recipient up here.
    public static final String MAIL_PROBLEM_PREFIX = FORMAT_VERSION + "mail_problem:";
    public static final String MAIL_PROBLEM_PARTITION = "__all__";
    public static final String MAIL_PROBLEM_LOADED = FORMAT_VERSION + "mail_problem_loaded";
    // Payment-processor configs: per-org partition hash (append the orgId) -- the org IS the tenancy boundary.
    public static final String PROCESSOR_PREFIX = FORMAT_VERSION + "processor:";
    /**
     * Lodging: accommodations are one whole-table hash (global hotels, the organizations shape); offers and
     * reservations are per-trip partition hashes. Reads that precede a bill write pass {@code Cached.NO}.
     */
    public static final String LODGING_ACC_PREFIX = FORMAT_VERSION + "lodging_acc:";
    public static final String LODGING_ACC_PARTITION = "__all__";
    public static final String LODGING_ACC_LOADED = FORMAT_VERSION + "lodging_acc_loaded";
    public static final String LODGING_OFFER_PREFIX = FORMAT_VERSION + "lodging_offer:";
    public static final String LODGING_RES_PREFIX = FORMAT_VERSION + "lodging_res:";
    /** Room blocks: per-accommodation partition hash (the hotel's own unavailability). */
    public static final String LODGING_BLOCK_PREFIX = FORMAT_VERSION + "lodging_block:";
    /** Rate plans: per-accommodation partition hash (the hotel's reusable cost/price schedules). */
    public static final String LODGING_PLAN_PREFIX = FORMAT_VERSION + "lodging_plan:";

    // Email lookup hash: field = lowercased email, value = personId. Lazy cache in front of the email-index GSI
    // (and the authoritative store in local mode, where every save goes through write-through).
    public static final String EMAIL_IDX = FORMAT_VERSION + "email";
    /**
     * "No person has this email": one {@link AbsentMarker} string key per lowercased address, so a lookup of an
     * address nobody uses (a mail recipient outside the site, a sign-in typo) stops querying the GSI every time.
     * Separate keys rather than fields of {@link #EMAIL_IDX}, because only a key can expire: addresses come from
     * anyone, and a hash field would keep every one of them forever. Under {@link #EMAIL_IDX}'s prefix, so the
     * PERSON scope's near-cache drop covers it.
     */
    public static final String EMAIL_MISS_PREFIX = EMAIL_IDX + ":miss:";

    // People search index: one lexicographic sorted set of "token|personId" entries per 2-character partition
    // ("<key>:<partition>") plus a "<key>:parts" hash of per-partition load stamps. See SearchIndex. ":v2" was
    // the suffix tokens (PersonMatch, contains search, 2026-11-12); ":v3" (2026-11-24) the partitioning, whose
    // single-key predecessor timed out on its one-ZADD build. The abandoned ":v2" key ages out on GC_TTL.
    public static final String PEOPLE_SEARCH = FORMAT_VERSION + "idx:people:v3";
    public static final String SEARCH_LOADED_SUFFIX = ":loaded";

    /** Separator between a search token and the entity id in a search index entry. Stripped from tokens. */
    public static final char SEARCH_SEPARATOR = '|';

    /**
     * Soft revalidate age for search indexes: rebuilding means a full table scan, so it is much lazier than
     * {@link #SOFT_TTL}. Out-of-band writes through the DAO keep the index current; this only heals direct
     * database edits.
     */
    public static final Duration INDEX_SOFT_TTL = Duration.ofHours(24);

    // Per-partition hashes (append the partition id).
    public static final String REG_PREFIX = FORMAT_VERSION + "reg:";
    public static final String TX_PREFIX = FORMAT_VERSION + "tx:";
    public static final String TODO_PREFIX = FORMAT_VERSION + "todo:";
    public static final String PDV_PREFIX = FORMAT_VERSION + "pdv:";

    // Point entries (append the entity id). The value is a PointCache envelope ("<epochMillis>|<json>"), so
    // the loaded-at stamp travels with the data and staleness never costs a second cache read.
    public static final String TRIP_EVENT_PREFIX = FORMAT_VERSION + "trip_event:";

    // Runtime settings. The config table is tiny and read on ordinary page renders, so the WHOLE table lives in
    // one hash under a single fixed partition (field = setting name, value = Config JSON): a read is one
    // HGETALL, and a save invalidates it for every instance at once.
    public static final String CONFIG_PREFIX = FORMAT_VERSION + "config:";
    public static final String CONFIG_PARTITION = "__all__";
    public static final String CONFIG_LOADED = FORMAT_VERSION + "config_loaded";

    // Managed media metadata, split by ALBUM since 2026-12-17 (MediaDAO): one PartitionCache hash per trip chat
    // album or receipt album, one for everything else (the library), each loaded lazily through the table's
    // by-album index (field = item id, value = MediaItem JSON), plus one PointCache entry per item id for the reads
    // that know only the id. Under v2 so the build before it (one whole-table hash at "t1:media:__all__", marker
    // "t1:media_loaded") and this one never read each other's layout during a blue/green overlap; those two keys
    // are no longer written and age out on GC_TTL. MEDIA_PREFIX is what the MEDIA scope clears.
    public static final String MEDIA_PREFIX = FORMAT_VERSION + "media:v2:";
    public static final String MEDIA_ALBUM_PREFIX = MEDIA_PREFIX + "album:";
    public static final String MEDIA_ITEM_PREFIX = MEDIA_PREFIX + "item:";

    // Content templates: one hash, but the FIELD is id + "#v" + version -- every retained version of a
    // template is its own cache entry, so content pinned to an old version keeps rendering from cache after
    // the template advances, and a cached blob can never be paired with values authored against a different
    // version.
    public static final String TEMPLATE_PREFIX = FORMAT_VERSION + "tmpl:";
    public static final String TEMPLATE_PARTITION = "__all__";
    public static final String TEMPLATE_LOADED = FORMAT_VERSION + "tmpl_loaded";

    // Template-driven page content, partitioned by section key (field = instance id): rendering a page
    // section is one HGETALL of that section.
    public static final String CONTENT_PREFIX = FORMAT_VERSION + "content:";
    public static final String CONTENT_LOADED = FORMAT_VERSION + "content_loaded";

    /**
     * Soft TTL for templates and content: public-page sections must pick up edits within five minutes.
     * Stale reads still answer from cache; the refresh happens in the background (feature requirement).
     */
    public static final Duration CONTENT_SOFT_TTL = Duration.ofMinutes(5);

    /** The versioned cache field for one template version. */
    public static String templateField(final String id, final int version) {
        return id + "#v" + version;
    }

    /**
     * The cache field holding a template's CURRENT version, beside its versioned fields in the same hash: what a
     * "Stay on Latest" content instance renders with. A copy rather than a pointer, so following the latest costs
     * the same single field read as a pinned lookup; the scan rebuild and every save keep it current.
     */
    public static String templateLatestField(final String id) {
        return id + "#latest";
    }

    // Binding adjacency sets: BIND_PREFIX + {typeAndId} + ":" + {destTypeId}; loaded marker uses BIND_LOADED_SUFFIX.
    public static final String BIND_PREFIX = FORMAT_VERSION + "bind:";
    public static final String BIND_LOADED_SUFFIX = ":loaded";

    /**
     * Chat namespace — deliberately <em>not</em> under {@link #FORMAT_VERSION}, so {@code DAO.clearAllCaches()}
     * (which clears {@code t1:}) cannot wipe a trip's conversation. At short retention Valkey is part of the
     * delivery path and must survive an admin "clear all caches".
     *
     * <p>Pub/sub channel names keep the reserved shape {@code chat:trip:{tripId}} /
     * {@code chat:dm:{lowUserId}:{highUserId}} and sit outside the versioned segment. ElastiCache Serverless
     * does not support PSUBSCRIBE, so channel names must always be enumerable by subscribers.
     */
    public static final String CHAT_CHANNEL_PREFIX = "chat:";

    /** Chat key format lever (independent of entity {@link #FORMAT_VERSION}). */
    public static final String CHAT_FORMAT_VERSION = CHAT_CHANNEL_PREFIX + "v1:";

    public static String chatLogKey(final String channelId) {
        return CHAT_FORMAT_VERSION + "log:" + channelId;
    }

    public static String chatBodyKey(final String channelId) {
        return CHAT_FORMAT_VERSION + "body:" + channelId;
    }

    /** Point-cache prefix for channel metadata (append channelId). */
    public static final String CHAT_CHANNEL_META_PREFIX = CHAT_FORMAT_VERSION + "chan:";

    public static String chatChannelKey(final String channelId) {
        return CHAT_CHANNEL_META_PREFIX + channelId;
    }

    /**
     * Membership rows: one {@code PartitionCache} hash per channel (append the channelId), field = personId. A loaded
     * hash answers "no row" for anyone not in it, so an implicit member (family, trip viewer, a site admin who never
     * posted) costs no DynamoDB read. A NEW prefix, not the retired {@code chat:v1:mem:} hash: that one holds
     * "absent" marker fields and partial rows with no loaded sentinel, and must never be read as a loaded partition.
     */
    public static final String CHAT_MEMBERS_PREFIX = CHAT_FORMAT_VERSION + "members:";

    /**
     * The channels a person joined as a guest: one {@code AdjacencyCache} set per person (append the personId), over
     * the {@code person:{personId}} reverse rows in {@code chat_members}.
     */
    public static final String CHAT_GUEST_CHANNELS_PREFIX = CHAT_FORMAT_VERSION + "guestch:";

    public static String chatCursorKey(final String channelId, final String personId) {
        return CHAT_FORMAT_VERSION + "cur:" + channelId + ":" + personId;
    }

    /**
     * How long a read cursor stays in the cache after the last read. Its own constant, far longer than
     * {@link #GC_TTL}: under that week, a chat nobody posted in lit up as "1 unread" seven days after it was read,
     * for good, because the last-activity hash never expires and an absent cursor has to read as unread (owner,
     * 2026-12-26). The durable copy on the {@code chat_members} row covers what three months does not.
     */
    public static final Duration CHAT_CURSOR_TTL = Duration.ofDays(90);

    /** One unsent composer draft per (channel, person); expires {@link #CHAT_DRAFT_TTL} after the last save. */
    public static String chatDraftKey(final String channelId, final String personId) {
        return CHAT_FORMAT_VERSION + "draft:" + channelId + ":" + personId;
    }

    /**
     * Hard expiry for composer drafts: matches {@code ChatPhotoStaging.TTL} so a draft never promises more
     * than its staged photos can deliver, and an abandoned draft is permanently gone within a day.
     */
    public static final Duration CHAT_DRAFT_TTL = Duration.ofHours(24);

    /**
     * Rate-limit counter. Window length is part of the key so an admin changing the window cannot collide with
     * a live counter written under the previous length.
     */
    public static String chatRateLimitKey(
            final String channelId, final String personId, final String tier, final int windowSeconds,
            final long epochSec) {
        final long winIndex = windowSeconds <= 0 ? 0L : epochSec / windowSeconds;
        if (channelId == null) {
            return CHAT_FORMAT_VERSION + "rl:" + personId + ":" + tier + ":" + windowSeconds + ":" + winIndex;
        }
        return CHAT_FORMAT_VERSION + "rl:" + channelId + ":" + personId + ":" + tier + ":" + windowSeconds + ":"
                + winIndex;
    }

    /**
     * Rate-limit counters for the endpoints that answer anyone ({@code PublicRateLimiter}). Deliberately outside
     * the entity {@link #FORMAT_VERSION} namespace: "clear all caches" drops that namespace, and must not hand
     * every address a fresh allowance while it does.
     */
    public static final String PUBLIC_RATE_PREFIX = "pub:v1:rl:";

    /**
     * A page's automatic translation ({@code PageTranslateCommands}): each version's job (its claim and its progress)
     * and each month's character counts. Outside the entity {@link #FORMAT_VERSION} namespace on purpose: "clear all
     * caches" must neither reset a month's allowance nor release a running job's claim.
     */
    public static final String TRANSLATE_PREFIX = "tr:v1:";

    /** The progress of the translation job of one language version of a page. */
    public static String translateJobKey(final String versionKey) {
        return TRANSLATE_PREFIX + "job:" + versionKey;
    }

    /** The claim that only one translation job runs on one language version at a time. */
    public static String translateLockKey(final String versionKey) {
        return TRANSLATE_PREFIX + "lock:" + versionKey;
    }

    /** Characters sent for translation in one UTC month ({@code yyyy-MM}) by one organization, or the whole site. */
    public static String translateCharsKey(final String month, final String bucket) {
        return TRANSLATE_PREFIX + "chars:" + month + ":" + bucket;
    }

    /**
     * One address's counter for one public surface in one window. As with {@link #chatRateLimitKey}, the window
     * length is part of the key, so changing the setting starts a fresh count instead of colliding with a live one.
     */
    public static String publicRateLimitKey(final String surface, final String client, final int windowSeconds,
            final long epochSec) {
        final long winIndex = windowSeconds <= 0 ? 0L : epochSec / windowSeconds;
        return PUBLIC_RATE_PREFIX + surface + ":" + client + ":" + windowSeconds + ":" + winIndex;
    }

    public static String chatSlowModeKey(final String channelId, final String personId) {
        return CHAT_FORMAT_VERSION + "slow:" + channelId + ":" + personId;
    }

    public static String chatReactionSummaryKey(final String channelId) {
        return CHAT_FORMAT_VERSION + "rsum:" + channelId;
    }

    public static String chatClientMessageKey(
            final String channelId, final String personId, final String clientMessageId) {
        return CHAT_FORMAT_VERSION + "cmid:" + channelId + ":" + personId + ":" + clientMessageId;
    }

    /** Global last-activity hash: field = channelId, value = epoch millis. */
    public static final String CHAT_LAST_ACTIVITY = CHAT_FORMAT_VERSION + "lastact";

    /**
     * Global per-photo meta hash: field = s3Key, value = {@code PhotoChatMeta} JSON. Rsum-like contract:
     * the field is dropped on every write to that photo's thread and rebuilt on the next read, so staleness
     * self-heals. In the chat namespace deliberately — badge counts must survive {@code clearAllCaches}
     * no more than any other chat summary does.
     */
    public static String chatPhotoMetaKey() {
        return CHAT_FORMAT_VERSION + "pmeta";
    }

    /** Per-person mention-search counter for one minute window {@code win} — the typeahead's harvest brake. */
    public static String chatMentionSearchKey(final String personId, final long win) {
        return CHAT_FORMAT_VERSION + "pms:" + personId + ":" + win;
    }

    public static String chatReactionsVersionKey(final String channelId) {
        return CHAT_FORMAT_VERSION + "rver:" + channelId;
    }

    /**
     * Counts edits and tombstones in a channel.
     *
     * <p>Separate from the reaction counter on purpose: these drive <em>different</em> client refetches (message
     * bodies versus reaction summaries), and sharing one counter would make every reaction refetch a page of
     * messages and every edit refetch every summary.
     *
     * <p>It exists at all because an edit or a tombstone changes a message the client <b>already has</b>, so
     * nothing advances its cursor and the change can never be delivered by the feed. Without this, an admin delete
     * only reached a client that happened to reload.
     */
    public static String chatMutationsVersionKey(final String channelId) {
        return CHAT_FORMAT_VERSION + "mver:" + channelId;
    }

    /**
     * Marks a notification as already delivered, so a retry or a restart mid-run cannot re-send it.
     *
     * <p>A cache marker rather than a durable row: a duplicate email is an annoyance, not a correctness failure, so
     * paying for a Dynamo write per recipient per notification would be the wrong trade. The TTL bounds it.
     */
    public static String chatNotifySentKey(final String dedupeKey) {
        return CHAT_FORMAT_VERSION + "sent:" + dedupeKey;
    }

    /** How long a delivery marker survives. Long enough that a same-day retry cannot double-send. */
    public static final Duration CHAT_NOTIFY_SENT_TTL = Duration.ofHours(24);

    /** The key {@code CacheProbes.remembers} writes to learn whether a refused run lock means anything. */
    public static String reminderRunProbeKey(final String day) {
        return reminderRunLockKey(day) + ":probe";
    }

    /** The key the deep health check ({@code DeepHealth}) writes and reads back to prove the cache holds state. */
    public static String deepHealthProbeKey() {
        return FORMAT_VERSION + "health:deep:probe";
    }

    /** One person's reminder test sends in one clock hour: the counter behind the test-send cap. */
    public static String reminderTestSendsKey(final String personId, final long hour) {
        return FORMAT_VERSION + "reminder:tests:" + personId + ":" + hour;
    }

    /**
     * What the quarter-hour sweep last learned about one trip's messages ({@code ReminderDAO.getPlanToSend}):
     * "nothing to send", or that a save has happened since. Never the messages themselves.
     */
    public static String reminderNoPlanKey(final String tripId) {
        return FORMAT_VERSION + "reminder:noplan:" + tripId;
    }

    /**
     * The best-effort lock on one day's trip-reminder run ({@code ReminderSweep}): it only saves a second
     * instance the same reads. The once-only guarantee is the send ledger in DynamoDB, never this key.
     */
    public static String reminderRunLockKey(final String day) {
        return FORMAT_VERSION + "reminder:run:" + day;
    }

    /**
     * The lock one instance must hold to run a digest, keyed by the run it is for.
     *
     * <p>Every task schedules the digest independently, so without this every running task would send it. Keyed by
     * run rather than globally so a stuck lock cannot block tomorrow's digest as well as today's.
     */
    public static String chatDigestLockKey(final String runId) {
        return CHAT_FORMAT_VERSION + "digest:lock:" + runId;
    }

    /**
     * Field-per-person record of who has been dealt with in a run.
     *
     * <p>A person's id is written <b>before</b> their mail is attempted and removed only if the attempt fails. The
     * asymmetry is deliberate: a crash between the write and the send leaves them marked, so they are skipped rather
     * than mailed twice. Missing a summary beats sending it twice.
     */
    public static String chatDigestProgressKey(final String runId) {
        return CHAT_FORMAT_VERSION + "digest:done:" + runId;
    }

    /**
     * The atomic claim on one person's digest within a run.
     *
     * <p>Separate from the progress hash because only this is <b>race-free</b>: it is a SET-if-absent, so exactly
     * one caller can ever win it. The progress hash is read once as a snapshot at the start of a dispatch, and a
     * snapshot cannot see a claim made after it was taken — so with two tasks dispatching at once (which the run
     * lock permits the moment its TTL lapses mid-run) both would believe a person was unclaimed and both would
     * mail them. The hash remains as the durable record of what happened; this is what makes it exclusive.
     */
    public static String chatDigestClaimKey(final String runId, final String progressField) {
        return CHAT_FORMAT_VERSION + "digest:claim:" + runId + ':' + progressField;
    }

    /** Set once a run is finished, so other instances stop retrying instead of re-sending. */
    public static String chatDigestCompleteKey(final String runId) {
        return CHAT_FORMAT_VERSION + "digest:complete:" + runId;
    }

    /**
     * The newest message already summarised to this person.
     *
     * <p>Distinct from their read cursor, and both are needed. The cursor says what they have <em>looked at</em> and
     * must not be advanced by a mail they may never open; this says what they have already been <em>told about</em>.
     * Without it every digest would repeat yesterday's messages to anyone who never opened the chat.
     */
    public static String chatDigestWatermarkKey(final String channelId, final String personId) {
        return CHAT_FORMAT_VERSION + "digest:wm:" + channelId + ":" + personId;
    }

    /**
     * Lifetime of a run's lock, progress hash and completion flag.
     *
     * <p>Comfortably longer than the give-up window, so a late retry still finds the completion flag and stands
     * down. If these expired first, a straggler would see no flag, conclude nothing had run, and send the digest
     * again to everyone.
     */
    public static final Duration CHAT_DIGEST_RUN_TTL = Duration.ofHours(30);

    public static String chatPubSubChannel(final String tripId) {
        return CHAT_CHANNEL_PREFIX + "trip:" + tripId;
    }

    /**
     * The pub/sub channel for an existing {@code ChatChannel.Id}, whose value already carries its kind prefix.
     *
     * <p>Equivalent to {@link #chatPubSubChannel(String)} for a trip channel -- {@code "trip:" + tripId} prefixed
     * with {@code chat:} is exactly {@code chat:trip:{tripId}} -- and it extends to the reserved DM shape
     * ({@code chat:dm:{low}:{high}}) without the caller having to take a channel id apart to find a trip id it does
     * not have. Names stay fully enumerable, which is required: ElastiCache Serverless has no PSUBSCRIBE.
     */
    public static String chatPubSubChannelFor(final String channelId) {
        return CHAT_CHANNEL_PREFIX + channelId;
    }

    /**
     * Counts rate-limit hits inside the auto-mute trigger window. Lives in the cache, not in a JVM map, so the
     * count is shared across tasks and cannot be reset by a new bean instance.
     */
    public static String chatAutoMuteHitsKey(
            final String channelId, final String personId, final int windowSeconds, final long epochSec) {
        final long winIndex = windowSeconds <= 0 ? 0L : epochSec / windowSeconds;
        return CHAT_FORMAT_VERSION + "amhits:" + channelId + ":" + personId + ":" + windowSeconds + ":" + winIndex;
    }

    /**
     * The escalation tier for auto-mute. Deliberately a cache key rather than a column on the membership row: the
     * tier is defined to decay after a period of good behaviour, so a TTL expresses it exactly and needs no
     * sweeper. The <em>mute itself</em> stays durable on the membership row, because that is an enforcement
     * decision; only the counter that chose its length is ephemeral.
     */
    public static String chatAutoMuteTierKey(final String channelId, final String personId) {
        return CHAT_FORMAT_VERSION + "amtier:" + channelId + ":" + personId;
    }

    /**
     * Dedupe gate for the {@code ALARM} audit record: at most one per person per channel per window, so a script
     * hammering send cannot flood an append-only, never-expiring trail.
     *
     * <p>{@code windowSeconds} is <b>in the key</b>, not merely used to compute the index, for the same reason it
     * is in the rate-limit keys: the window is administrator-adjustable, and without it in the key a change from
     * 300 to 600 produces indices that collide with keys already written under the old window, so one person
     * silently inherits another's dedupe state. With it in the key, a change simply starts a fresh set and the
     * old ones age out unread.
     */
    public static String chatAlarmLockKey(
            final String channelId, final String personId, final long epochSec, final int windowSeconds) {
        final long winIndex = windowSeconds <= 0 ? 0L : epochSec / windowSeconds;
        return CHAT_FORMAT_VERSION + "alarm:" + channelId + ":" + personId + ":" + windowSeconds + ":" + winIndex;
    }

    /**
     * Push-notification namespace -- like chat and auth, deliberately <em>not</em> under
     * {@link #FORMAT_VERSION}: {@code DAO.clearAllCaches()} must not release a device-row lock mid-write or
     * reset the silent-refresh coalescing that keeps a chatty evening from waking every phone per message.
     */
    public static final String PUSH_FORMAT_VERSION = "push:v1:";

    /**
     * The read-merge-write lock on one person's push-device row ({@code docs/push-notifications.md}): a
     * registration racing a prune (sign-out on another device, a DROP_DEVICE from a send) must not resurrect
     * a token the other writer just removed. Short TTL: a crashed holder blocks the next writer for ten
     * seconds, not forever.
     */
    public static String pushDeviceLockKey(final String personId) {
        return PUSH_FORMAT_VERSION + "devlock:" + personId;
    }

    /** How long the device-row lock survives a crashed holder. */
    public static final Duration PUSH_DEVICE_LOCK_TTL = Duration.ofSeconds(10);

    /**
     * Silent-refresh coalescing marker per person: while it exists, no further background push is sent to
     * them. Its TTL IS the interval ({@code push.silent.intervalMinutes}), so the marker doubles as the
     * schedule and no scheduler thread is needed.
     */
    public static String pushSilentKey(final String personId) {
        return PUSH_FORMAT_VERSION + "silent:" + personId;
    }

    /**
     * Authentication namespace — like chat, deliberately <em>not</em> under {@link #FORMAT_VERSION}:
     * {@code DAO.clearAllCaches()} clears {@code t1:} and must never invalidate a login code someone is about
     * to type, or reset the rate-limit counters that throttle guessing.
     */
    public static final String AUTH_FORMAT_VERSION = "auth:v1:";

    /**
     * ACCESS-token validation cache ({@code docs/api-tokens.md}) -- the one deliberately CACHED credential,
     * because it is read per API request. The {@code auth:v1:} namespace is load-bearing twice over: outside
     * {@code t1:} so no cache clear touches it, and never near-cached, so one {@code removeKey} on the shared
     * Valkey revokes on every node at once. The cached value holds only the validator HASH, like
     * {@link #loginCodeKey}'s rule: a cache dump must not contain working credentials.
     */
    public static final String AUTH_TOKEN_PREFIX = AUTH_FORMAT_VERSION + "tok:";

    /**
     * How long access validation trusts a cached row before a stale hit schedules the background re-read.
     * This is the revocation-backstop bound: a revocation whose explicit removeKey was lost is dead within
     * this window (plus jitter). A compile-time constant like every soft TTL -- settings cannot be read on a
     * cache read path.
     */
    public static final Duration AUTH_TOKEN_SOFT_TTL = Duration.ofMinutes(5);

    /** Hygiene ceiling for validation entries, past the max access lifetime. Never the expiry mechanism. */
    public static final Duration AUTH_TOKEN_GC_TTL = Duration.ofHours(5);

    /** Value is the base64 SHA-256 of the code, never the code: a cache dump must not contain live codes. */
    public static String loginCodeKey(final String lowEmail) {
        return AUTH_FORMAT_VERSION + "code:" + lowEmail;
    }

    /** Verify-attempt counter for the code under {@link #loginCodeKey}; deleted when a fresh code is issued. */
    public static String loginCodeAttemptsKey(final String lowEmail) {
        return AUTH_FORMAT_VERSION + "code_att:" + lowEmail;
    }

    /**
     * Send-rate counter. Window length is in the key (chat rate-limit convention) so an admin changing the
     * window cannot collide with a counter written under the previous length.
     */
    public static String loginCodeSendsKey(final String lowEmail, final int windowSeconds, final long epochSec) {
        final long winIndex = windowSeconds <= 0 ? 0L : epochSec / windowSeconds;
        return AUTH_FORMAT_VERSION + "code_sends:" + lowEmail + ":" + windowSeconds + ":" + winIndex;
    }

    /** Failed-password counter behind the login throttle; same windowed shape as {@link #loginCodeSendsKey}. */
    public static String passwordFailsKey(final String lowEmail, final int windowSeconds, final long epochSec) {
        final long winIndex = windowSeconds <= 0 ? 0L : epochSec / windowSeconds;
        return AUTH_FORMAT_VERSION + "pw_fail:" + lowEmail + ":" + windowSeconds + ":" + winIndex;
    }

    /** A pending WebAuthn registration ceremony, keyed by the (hashed) session id that started it. */
    public static String webauthnRegKey(final String sessionKey) {
        return AUTH_FORMAT_VERSION + "webauthn_reg:" + sessionKey;
    }

    /** A pending WebAuthn assertion ceremony; sessionless, so keyed by a random challenge token instead. */
    public static String webauthnAssertKey(final String challengeToken) {
        return AUTH_FORMAT_VERSION + "webauthn_assert:" + challengeToken;
    }

    /**
     * Hash field marking a hash as fully loaded from the database. A hash without this field may still contain
     * valid write-through entries, but only a hash with it may satisfy a "list all" or "not found" answer.
     */
    public static final String LOADED_SENTINEL = "__loaded__";
    public static final String LOADED_VALUE = "1";

    /**
     * Hash field: epoch millis of last <em>full load</em> from Dynamo (only meaningful with {@link #LOADED_SENTINEL}).
     * Write-through does not update this. Missing or unparseable → treat as soft-stale (background revalidate).
     */
    public static final String LOADED_AT = "__loaded_at__";

    /**
     * Soft revalidate age: after this, cache hits still serve immediately but may trigger a background Dynamo
     * reload. Since event-driven invalidation (the {@link #CACHE_INVAL_CHANNEL} broadcast + script hooks)
     * became the primary freshness mechanism, polling is only the heal path for missed events and console
     * edits -- hence hours, not minutes.
     */
    public static final Duration SOFT_TTL = Duration.ofHours(6);

    /**
     * Soft revalidate age of a cached "not found" ({@link AbsentMarker}). Minutes, not {@link #SOFT_TTL}'s hours: a
     * marker is wrong only when the row appeared without its write-through reaching the cache (a failed put, a
     * script), and then the row would stay hidden for the whole window. A stale marker still answers "absent" at
     * once; the background reload replaces it.
     */
    public static final Duration MISS_SOFT_TTL = Duration.ofMinutes(5);

    /**
     * Hard expiry of a cached "not found". Short, unlike {@link #GC_TTL}: the ids and addresses looked up can come
     * from anyone (a trip id in a URL, a mail recipient), so markers for junk must not pile up for a week. A marker
     * that keeps being read is re-stamped by its background reload and never reaches this.
     */
    public static final Duration MISS_GC_TTL = Duration.ofHours(1);

    /**
     * Cache-invalidation broadcast channel. Outside {@link #FORMAT_VERSION} (it must survive
     * {@code DAO.clearAllCaches()}) and outside {@code chat:}. A single static name -- ElastiCache
     * Serverless has no PSUBSCRIBE, so subscribers must be able to enumerate their channels.
     */
    public static final String CACHE_INVAL_CHANNEL = "sys:v1:cache_inval";

    /**
     * The app's own 7-day metrics ({@code docs/metrics.md}). Outside {@link #FORMAT_VERSION} on purpose: metrics
     * must survive {@code DAO.clearAllCaches()}, since the minutes right after a cache clear are among the ones
     * they exist to show. No braces in these keys: a {@code {...}} is a cluster hash tag.
     */
    public static final String METRICS_PREFIX = "metrics:v1:";

    /**
     * The servers (ECS tasks) that have written metrics: a sorted set of task ids scored by their last write
     * (epoch seconds), so a reader lists the ones seen in the range it shows.
     */
    public static final String METRICS_TASKS = METRICS_PREFIX + "tasks";

    /** One server's minutes of one metric: a hash, field = minute of the week, value = that minute's record. */
    public static String metricKey(final String metric, final String taskId) {
        return METRICS_PREFIX + metric + ":" + taskId;
    }

    /**
     * Idle hygiene TTL applied after full loads (and refreshed on write-through activity). Bounds abandoned key
     * growth and GB-hours; not used as the primary delete-heal mechanism (that is soft revalidate + reconcile).
     */
    public static final Duration GC_TTL = Duration.ofDays(7);

    /**
     * Crash-safety TTL for distributed refresh locks ({@code SET NX EX}). Long enough for a cold full-table scan;
     * release is best-effort. Overlapping refreshes after expiry are safe by design (overlay merge + snapshot
     * reconcile; {@link #LOADED_AT} is last-write-wins).
     */
    public static final Duration REFRESH_LOCK_TTL = Duration.ofSeconds(45);

    /** Prefix for refresh locks: {@link #refreshLockKey(String)}. */
    public static final String REFRESH_LOCK_PREFIX = FORMAT_VERSION + "refresh:";

    public static String refreshLockKey(final String dataKey) {
        return REFRESH_LOCK_PREFIX + dataKey;
    }

    private CacheKeys() {
    }
}
