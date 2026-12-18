package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ChatPhotos;
import org.paulsens.trip.action.ExpenseReceipts;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheSupport;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.PartitionCache;
import org.paulsens.trip.cache.PointCache;
import org.paulsens.trip.model.MediaItem;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * Metadata for managed media (the bytes live in S3; see MediaStack). One row per file.
 *
 * <p><b>Cached by album, each album loaded on its own (2026-12-17).</b> Until then the whole table lived in ONE cache
 * hash, so every trip album page, photo thread and Discover listing downloaded and parsed every row of the site to
 * keep the few it wanted, and chat photos add a row each. Now every row belongs to exactly one ALBUM
 * ({@link #albumOf}): its trip's chat album, its trip's receipt album, or the one LIBRARY album holding everything else
 * (the curated files and their slots, lodging pictures, unplaced uploads), which the library pickers and the trip
 * page's look read whole.
 * Each album is a {@link PartitionCache} hash with its own loaded sentinel, so an empty album is remembered too.
 *
 * <p><b>A cold album is loaded through the {@code by-album} index, never a scan.</b> Every save writes the row's
 * album as a top-level {@link #ALBUM} attribute beside {@code content}, and the index (KEYS_ONLY, MediaStack) answers
 * an album's ids. An index is only eventually consistent, so its answer is used only to NOMINATE ids: the rows
 * themselves are read from the table with strongly consistent batched point reads, and kept only when the row as
 * stored still belongs to the album. Taking the index's rows as they stood would let a reload just after an upload
 * remove the new photo (the index has not caught up), put back a hidden flag the save just cleared, or keep a moved
 * row in the album it left. The ids the album's hash already holds are nominated as well, so a row the index has not
 * caught up with is never dropped by a reload. The load is single-flight per album in this JVM, and a save during
 * the load is never overwritten by it (the {@link PartitionCache} compare-and-set merge).
 *
 * <p>Reads that know only an id ({@link #getMedia}) use a {@link PointCache} entry per id, filled by a point read of
 * the table, not by finding the row's album. Only {@link #getAllMedia} still scans: the admin media page, and the
 * write paths that must know whether ANY row holds an object key.
 *
 * <p>Deleting a row is a real delete, unlike the append-only audit trail: media is content, and removing a file
 * from the site has to actually remove it. The S3 object is deleted separately by the caller, and S3 versioning
 * keeps a recoverable copy.
 */
@Slf4j
public class MediaDAO {
    /** Package-visible so {@link InMemoryPersistence} can register the table's keys for local mode. */
    static final String ID = "id";
    private static final String CONTENT = "content";
    /** The top-level attribute naming a row's album ({@link #albumOf}): the {@link #BY_ALBUM} index's key. */
    static final String ALBUM = "album";
    /** The KEYS_ONLY index answering an album's ids (MediaStack in the private infra, by-album: PK {@link #ALBUM}). */
    static final String BY_ALBUM = "by-album";
    /**
     * The album of every row that is in no trip's chat or receipt album. Not a slot name: a slot never starts with a
     * tilde, and the chat and receipt slots that ARE album names start with their own prefixes.
     */
    static final String LIBRARY = "~library";
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String MEDIA_TABLE = "media";

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final CacheClient cacheClient;
    private final PartitionCache<String, MediaItem> albums;
    private final PointCache<MediaItem> items;

    protected MediaDAO(final ObjectMapper mapper, final Persistence persistence) {
        this(mapper, persistence, new InMemoryCacheClient());
    }

    protected MediaDAO(final ObjectMapper mapper, final Persistence persistence, final CacheClient cacheClient) {
        this.mapper = mapper;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.cacheClient = cacheClient;
        final boolean softRevalidate = CacheSupport.softRevalidateEnabled(cacheClient);
        this.albums = PartitionCache.<String, MediaItem>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.MEDIA_ALBUM_PREFIX)
                .softRevalidate(softRevalidate)
                .singleFlight(true)
                // An empty album is a "not found", and a photo key (so an album name) comes from anyone: kept an hour
                // like any cached miss, not a week, so made-up trips cannot fill the cache.
                .emptyGcTtl(CacheKeys.MISS_GC_TTL)
                .idGetter(MediaItem::getId)
                .idFormatter(Function.identity())
                // Lambdas, not rows::toJson: a bound method reference null-checks `rows` in the constructor, which
                // SpotBugs reports as a constructor that can throw (CT_CONSTRUCTOR_THROW).
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(MediaItem.class, json))
                .order(MediaItem.SLOT_ORDER)
                .build();
        this.items = PointCache.<MediaItem>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.MEDIA_ITEM_PREFIX)
                .softRevalidate(softRevalidate)
                .cacheMisses(true)
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(MediaItem.class, json))
                .build();
    }

    /**
     * The album a row with this slot belongs to: the slot itself for a trip's chat album or receipt album (exactly as
     * {@code ChatPhotos.slotFor} and {@code ExpenseReceipts.slotFor} write it), {@link #LIBRARY} for any other slot
     * and for none. The private infra's backfill script ({@code media-album-index.sh}) applies this same rule to the
     * rows written before the attribute existed: change one, change both.
     */
    static String albumOf(final String slot) {
        return ChatPhotos.isChatSlot(slot) || ExpenseReceipts.isReceiptSlot(slot) ? slot : LIBRARY;
    }

    /**
     * Saves the row, and moves it between albums when its slot changed which album it is in. The album it LEAVES is
     * read from the table (strongly consistent), not from a cache: a stale old album would leave the row showing in
     * two albums until the next reload.
     */
    protected Boolean saveMedia(final MediaItem item) {
        if (item == null || item.getId() == null || item.getId().isBlank()) {
            log.warn("Refusing to save a media row with no id");
            return false;
        }
        final String album = albumOf(item.getSlot());
        final Map<String, AttributeValue> map = new HashMap<>();
        map.put(ID, persistence.toStrAttr(item.getId()));
        map.put(ALBUM, persistence.toStrAttr(album));
        try {
            map.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(item)));
        } catch (final IOException ex) {
            final String error = "Unable to serialize media item: " + item.getId();
            log.warn(error);
            throw new IllegalStateException(error);
        }
        final Optional<String> leaving = storedRow(item.getId()).map(stored -> albumOf(stored.getSlot()))
                .filter(old -> !old.equals(album));
        if (!persistence.putItem(b -> b.tableName(MEDIA_TABLE).item(map)).sdkHttpResponse().isSuccessful()) {
            return false;
        }
        leaving.ifPresent(old -> albums.remove(old, item.getId()));
        albums.put(album, item);
        return items.put(item.getId(), item);
    }

    /**
     * Every media row, for the admin media page and for the write paths that must know whether ANY row holds an
     * object key. The one read left that scans the table: uncached and strongly consistent, so a write path deciding
     * whether a key is free reads what the table holds now.
     */
    protected List<MediaItem> getAllMedia() {
        return rows.scanAll(persistence, MEDIA_TABLE, MediaItem.class);
    }

    /**
     * Items placed in the given slot, ordered by position then upload time. A trip's chat or receipt slot is read as
     * its own album; any other slot from the library album, filtered. Trimmed and case-insensitive within an album;
     * a chat or receipt slot names its album exactly, as the code that builds those slots writes them.
     */
    protected List<MediaItem> getMediaInSlot(final String slot) {
        if (slot == null || slot.isBlank()) {
            return List.of();
        }
        final String wanted = slot.trim();
        return album(albumOf(wanted)).stream()
                .filter(item -> wanted.equalsIgnoreCase(item.getSlot()))
                .sorted(MediaItem.SLOT_ORDER)
                .toList();
    }

    /**
     * The library album: every row that is in no trip's chat or receipt album (curated files in any slot, lodging
     * pictures, unplaced uploads), for the library pickers and the lookups a page makes by a library file's URL.
     */
    protected List<MediaItem> getLibraryMedia() {
        return album(LIBRARY);
    }

    /**
     * One row by id, from its own cache entry (a "not found" is cached too). Empty when the table cannot be read,
     * as before the split; the failure is not cached, so the next read tries again.
     */
    protected Optional<MediaItem> getMedia(final String id) {
        if (id == null) {
            return Optional.empty();
        }
        try {
            return items.get(id, this::pointReadMedia);
        } catch (final RuntimeException ex) {
            log.warn("Unable to read media row {}", id, ex);
            return Optional.empty();
        }
    }

    protected Boolean deleteMedia(final String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        final Optional<MediaItem> stored = storedRow(id);
        final boolean deleted = persistence.deleteItem(b -> b.tableName(MEDIA_TABLE).key(keyOf(id)))
                .sdkHttpResponse().isSuccessful();
        // Surgical removal, never a whole-cache clear: removing one row must not cost every other album a reload
        // (and before this table had a real local fake, a clear in local mode emptied the trip album outright).
        if (deleted) {
            stored.ifPresent(row -> albums.remove(albumOf(row.getSlot()), id));
            items.remove(id);
        }
        return deleted;
    }

    /** Drops every cached album and item: the MEDIA scope. The next read of each reloads it through the index. */
    public void clearCache() {
        cacheClient.clearNamespace(CacheKeys.MEDIA_PREFIX);
    }

    private List<MediaItem> album(final String album) {
        return albums.getAll(album, () -> loadAlbum(album));
    }

    /**
     * One album's rows as the table holds them now. The index only nominates ids (see the class comment), and so do
     * the ids the album's hash holds already, read after the load's snapshot; the rows are then read consistently and
     * kept only if they are still in this album.
     */
    private List<MediaItem> loadAlbum(final String album) {
        final Set<String> ids = new LinkedHashSet<>(albums.cachedIds(album));
        persistence.queryAll(q -> q.tableName(MEDIA_TABLE).indexName(BY_ALBUM)
                        .keyConditionExpression("#a = :a")
                        .expressionAttributeNames(Map.of("#a", ALBUM))
                        .expressionAttributeValues(Map.of(":a", persistence.toStrAttr(album))))
                .stream()
                .map(row -> row.get(ID))
                .filter(Objects::nonNull)
                .map(AttributeValue::s)
                .forEach(ids::add);
        final List<Map<String, AttributeValue>> keys = ids.stream().map(MediaDAO::keyOf).toList();
        return rows.parseAll(MediaItem.class, persistence.getItems(MEDIA_TABLE, keys, true)).stream()
                .filter(item -> album.equals(albumOf(item.getSlot())))
                .toList();
    }

    /** The row as stored now (strongly consistent), for the album a save or a delete takes it out of. */
    private Optional<MediaItem> storedRow(final String id) {
        return Optional.ofNullable(rows.parseItem(MediaItem.class,
                persistence.getItem(b -> b.tableName(MEDIA_TABLE).key(keyOf(id)).consistentRead(true)).item()));
    }

    /** The point cache's loader: null for no such row, and a store failure propagates (it is never cached). */
    private MediaItem pointReadMedia(final String id) {
        return rows.get(persistence, MEDIA_TABLE, keyOf(id), MediaItem.class);
    }

    private static Map<String, AttributeValue> keyOf(final String id) {
        return Map.of(ID, AttributeValue.builder().s(id).build());
    }
}
