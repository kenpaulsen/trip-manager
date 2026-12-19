package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.PartitionScanCache;
import org.paulsens.trip.cache.TripIndex;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

/**
 * The whole-table-scan load path of the {@link org.paulsens.trip.cache.PartitionScanCache}-backed DAOs
 * ({@link PrivilegesDAO}, {@link ConfigDAO}, ...), and the lazy per-album load of {@link MediaDAO} that replaced its
 * scan (2026-12-17), against the real DynamoDB engine.
 *
 * <p>The ordinary DAO tests run with an {@link InMemoryCacheClient}, and
 * {@code CacheSupport.softRevalidateEnabled} deliberately turns the scan path OFF for that client (revalidating
 * an in-memory store against empty local data would wipe it). So the cold-cache scan -- the code production runs
 * on its first read after a deploy, and the self-heal for console edits -- was never executed by any test. These
 * tests hand the DAOs a cache the support check does not recognise as in-memory, which is exactly the production
 * configuration shape: a real cache in front of the real table.
 */
public class ScanCachedDAOTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @BeforeClass
    public void init() {
        FakeData.initFakeData();
    }

    /** A cache that behaves like Valkey (shared, real) but is not an InMemoryCacheClient by type. */
    private static CacheClient valkeyLike() {
        return Mockito.mock(CacheClient.class, AdditionalAnswers.delegatesTo(new InMemoryCacheClient()));
    }

    /**
     * A rebuild removes a cached row its scan does not return, so the scan has to see a row written a moment
     * ago: all nine loaders behind a scan cache ask for a strongly consistent scan. The engines the tests
     * run on are always consistent, so only the requests can show it.
     */
    @Test
    public void everyLoaderBehindAScanCacheAsksForAConsistentScan() {
        final List<ScanRequest> scans = scansOfEveryScanCachedDao();

        Assert.assertEquals(scans.stream().map(ScanRequest::tableName).toList(),
                List.of("privs", "config", TemplateDAO.TEMPLATES_TABLE,
                        ContentDAO.CONTENT_TABLE, OrganizationDAO.ORG_TABLE, AirportDAO.AIRPORTS_TABLE,
                        MailProblemDAO.MAIL_PROBLEMS_TABLE, LodgingDAO.ACCOMMODATIONS_TABLE, TripDAO.TRIP_TABLE));
        Assert.assertTrue(scans.stream().allMatch(scan -> Boolean.TRUE.equals(scan.consistentRead())),
                "every one of them is consistent: " + scans);
    }

    /**
     * In local mode on a real Valkey (the pipeline's integration test) the scan caches rebuild against
     * InMemoryPersistence, and a rebuild removes what its scan does not return: an unregistered table scans empty
     * and its seeded rows vanish on the first full read. Media, then templates and content, then privileges and
     * config (run f3752b04) each did.
     */
    @Test
    public void everyScanCachedTableIsKeptByTheLocalFake() {
        final List<ScanRequest> scans = scansOfEveryScanCachedDao();

        Assert.assertTrue(scans.stream().map(ScanRequest::tableName).allMatch(InMemoryPersistence::isRegistered),
                "every scan-cached table must be in InMemoryPersistence.TABLES: " + scans);
    }

    /**
     * The two checks above see only the DAOs {@link #scansOfEveryScanCachedDao} reads through, so a new DAO
     * holding a {@code PartitionScanCache} (or a {@code TripIndex}) that is not added there would pass both
     * unread. Counting the scan caches the package declares makes leaving one out fail here instead.
     */
    @Test
    public void everyScanCacheInThePackageIsReadByTheseChecks() throws Exception {
        Assert.assertEquals(scanCacheFieldsInThisPackage(), scansOfEveryScanCachedDao().size(),
                "a DAO holds a PartitionScanCache that scansOfEveryScanCachedDao does not read through");
    }

    /** One cold read through every DAO with a scan cache, each on a cache that takes the scan path. */
    private List<ScanRequest> scansOfEveryScanCachedDao() {
        final RecordingPersistence store = new RecordingPersistence();
        new PrivilegesDAO(mapper, store, valkeyLike()).getGlobalPrivileges();
        new ConfigDAO(mapper, store, valkeyLike()).getAllConfig();
        new TemplateDAO(mapper, store, valkeyLike()).getAllTemplates();
        new ContentDAO(mapper, store, valkeyLike()).getContentForSection("home");
        new OrganizationDAO(mapper, store, valkeyLike()).getOrganizations();
        new AirportDAO(mapper, store, valkeyLike()).getAirports();
        new MailProblemDAO(mapper, store, valkeyLike()).getMailProblems();
        new LodgingDAO(mapper, store, valkeyLike()).getAccommodations();
        new TripDAO(mapper, store, new TripEventDAO(mapper, store), valkeyLike(), (org, person) -> true)
                .tripListsReady();
        return store.scans;
    }

    /**
     * The scan-reconciled caches (a PartitionScanCache, or the trips' TripIndex) declared by the main (not test)
     * classes of this package.
     */
    private static long scanCacheFieldsInThisPackage() throws Exception {
        final Path root = Path.of(InMemoryPersistence.class.getProtectionDomain().getCodeSource().getLocation()
                .toURI());
        final String pkg = InMemoryPersistence.class.getPackageName();
        final List<Path> classFiles;
        try (Stream<Path> files = Files.list(root.resolve(pkg.replace('.', '/')))) {
            classFiles = files.filter(file -> file.toString().endsWith(".class")).toList();
        }
        long count = 0;
        for (final Path file : classFiles) {
            final String simple = file.getFileName().toString().replace(".class", "");
            final Class<?> type = Class.forName(pkg + "." + simple, false, InMemoryPersistence.class.getClassLoader());
            count += Arrays.stream(type.getDeclaredFields())
                    .filter(field -> field.getType() == PartitionScanCache.class
                            || field.getType() == TripIndex.class).count();
        }
        return count;
    }

    // --- PrivilegesDAO ---

    @Test
    public void aColdPrivilegeListingIsBuiltByScanningTheTable() {
        // A trip-scoped id is base name + a CANONICAL-UUID trip id; anything else silently reads as global.
        final String tripId = java.util.UUID.randomUUID().toString();
        final Privilege scoped = new Privilege(Privilege.idFor("scanPriv", tripId), "scoped", List.of());
        final PrivilegesDAO writer = new PrivilegesDAO(mapper, DynamoLocal.persistence());
        Assert.assertTrue(writer.savePrivilege(scoped));

        // A different DAO with a cold (valkey-like) cache: its first listing must come from the SCAN.
        final PrivilegesDAO reader = new PrivilegesDAO(mapper, DynamoLocal.persistence(), valkeyLike());

        Assert.assertTrue(reader.getTripPrivileges(tripId).contains(scoped),
                "the cold cache must scan the table, not answer empty");
        Assert.assertTrue(reader.getPrivilege(scoped.getId()).isPresent(),
                "after the scan, a point lookup is served from the partition hash");
        reader.clearCache();
        Assert.assertTrue(reader.getTripPrivileges(tripId).contains(scoped),
                "an invalidated cache rebuilds by scanning again");
    }

    /** A row the console mangled must vanish from the listing, never appear as a null element or kill it. */
    @Test
    public void anUnparseablePrivilegeRowIsSkippedByTheScan() {
        final String tripId = java.util.UUID.randomUUID().toString();
        final Persistence persistence = DynamoLocal.persistence();
        final PrivilegesDAO writer = new PrivilegesDAO(mapper, persistence);
        Assert.assertTrue(writer.savePrivilege(
                new Privilege(Privilege.idFor("goodPriv", tripId), "fine", List.of())));
        persistence.putItem(b -> b.tableName("privs").item(Map.of(
                "name", AttributeValue.builder().s(Privilege.idFor("badPriv", tripId)).build(),
                "content", AttributeValue.builder().s("{ not json").build())));

        final List<Privilege> listed = new PrivilegesDAO(mapper, DynamoLocal.persistence(), valkeyLike())
                .getTripPrivileges(tripId);

        Assert.assertEquals(listed.size(), 1, "the mangled row is skipped, the good one survives: " + listed);
    }

    // --- ConfigDAO ---

    @Test
    public void aColdConfigListingIsBuiltByScanningTheTable() {
        final String name = "scan.config." + RandomData.genAlpha(8);
        final Config setting = new Config(name, "42", Config.Type.INT, "test row", LocalDateTime.now(), "test");
        Assert.assertTrue(new ConfigDAO(mapper, DynamoLocal.persistence()).saveConfig(setting));

        final ConfigDAO reader = new ConfigDAO(mapper, DynamoLocal.persistence(), valkeyLike());

        Assert.assertTrue(reader.getAllConfig().stream().anyMatch(c -> name.equals(c.getName())));
        Assert.assertEquals(reader.getConfig(name).map(Config::getValue), Optional.of("42"));
        reader.clearCache();
        Assert.assertTrue(reader.getAllConfig().stream().anyMatch(c -> name.equals(c.getName())));
    }

    @Test
    public void aConfigRowWithNoNameIsRefusedBeforeItTouchesTheTable() {
        final ConfigDAO dao = new ConfigDAO(mapper, DynamoLocal.persistence());

        Assert.assertFalse(dao.saveConfig(null));
        Assert.assertFalse(dao.saveConfig(
                new Config("  ", "v", Config.Type.STRING, null, null, null)));
    }

    // --- MediaDAO: one cache hash per album, each loaded lazily through the by-album index ---

    private static MediaItem media(final String id, final String slot, final int position) {
        return new MediaItem(id, "downloads/" + id + ".pdf", "Title " + id, null, "application/pdf",
                1234L, slot, position, LocalDateTime.now(), "test");
    }

    private static String chatSlot() {
        return "tripChat-" + java.util.UUID.randomUUID();
    }

    private static List<String> ids(final List<MediaItem> rows) {
        return rows.stream().map(MediaItem::getId).toList();
    }

    @Test
    public void aColdAlbumLoadsThroughTheIndexAndNeverScans() {
        final String slot = "slot-" + RandomData.genAlpha(8);
        final String album = chatSlot();
        final MediaDAO writer = new MediaDAO(mapper, DynamoLocal.persistence());
        Assert.assertTrue(writer.saveMedia(media("m2-" + slot, slot, 2)));
        Assert.assertTrue(writer.saveMedia(media("m1-" + slot, slot, 1)));
        Assert.assertTrue(writer.saveMedia(media("other-" + slot, "elsewhere", 0)));
        Assert.assertTrue(writer.saveMedia(media("photo-" + slot, album, 0)));

        final AlbumStore store = new AlbumStore();
        final MediaDAO reader = new MediaDAO(mapper, store, valkeyLike());

        Assert.assertEquals(ids(reader.getMediaInSlot(" " + slot.toUpperCase() + " ")),
                List.of("m1-" + slot, "m2-" + slot),
                "a library slot is matched trimmed and case-insensitively; order is by position");
        Assert.assertEquals(ids(reader.getMediaInSlot(album)), List.of("photo-" + slot));
        Assert.assertEquals(store.albumsQueried(), List.of(MediaDAO.LIBRARY, album),
                "one index query per album: the library, then the trip's chat album");
        Assert.assertEquals(store.scans.get(), 0, "no album read scans the table");
        Assert.assertTrue(store.indexQueries.stream().noneMatch(q -> Boolean.TRUE.equals(q.consistentRead())),
                "an index cannot be read consistently: DynamoDB refuses it");
        Assert.assertEquals(reader.getMediaInSlot("   "), List.of());
        Assert.assertEquals(reader.getMediaInSlot(null), List.of());
        Assert.assertTrue(ids(reader.getLibraryMedia()).containsAll(List.of("m1-" + slot, "other-" + slot)));
        Assert.assertFalse(ids(reader.getLibraryMedia()).contains("photo-" + slot), "a chat photo is in its album");
    }

    /**
     * An album with no rows is loaded once and remembered: the next read asks the index nothing. For an hour, like a
     * cached "not found", not a week: album names come from photo keys, which anyone may send.
     */
    @Test
    public void anEmptyAlbumIsRemembered() {
        final String album = chatSlot();
        final AlbumStore store = new AlbumStore();
        final CacheClient cache = valkeyLike();
        final MediaDAO dao = new MediaDAO(mapper, store, cache);

        Assert.assertEquals(dao.getMediaInSlot(album), List.of());
        Assert.assertEquals(dao.getMediaInSlot(album), List.of());

        Assert.assertEquals(store.albumsQueried(), List.of(album), "the empty answer was cached");
        Mockito.verify(cache).expire(org.paulsens.trip.cache.CacheKeys.MEDIA_ALBUM_PREFIX + album,
                org.paulsens.trip.cache.CacheKeys.MISS_GC_TTL);
        Assert.assertTrue(dao.saveMedia(media("first-" + album, album, 0)));
        Assert.assertEquals(ids(dao.getMediaInSlot(album)), List.of("first-" + album),
                "an upload lands in the remembered album by write-through, without a reload");
        Assert.assertEquals(store.albumsQueried(), List.of(album));
    }

    /** The visitors of a cold album page share ONE load of it, however many arrive while it runs. */
    @Test
    public void concurrentColdReadsOfOneAlbumShareOneLoad() throws InterruptedException {
        final String album = chatSlot();
        Assert.assertTrue(new MediaDAO(mapper, DynamoLocal.persistence()).saveMedia(media("p-" + album, album, 0)));
        final AlbumStore store = new AlbumStore();
        store.hold = new java.util.concurrent.CountDownLatch(1);
        final MediaDAO reader = new MediaDAO(mapper, store, valkeyLike());
        final List<List<MediaItem>> answers = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<Thread> threads = new java.util.ArrayList<>();

        for (int i = 0; i < 8; i++) {
            threads.add(Thread.ofVirtual().start(() -> answers.add(reader.getMediaInSlot(album))));
        }
        org.paulsens.trip.util.TestWaits.awaitTrue(() -> threads.stream().allMatch(ScanCachedDAOTest::parked),
                "every reader waits");
        store.hold.countDown();
        for (final Thread thread : threads) {
            thread.join();
        }

        Assert.assertEquals(store.albumsQueried(), List.of(album), "one load for every reader");
        Assert.assertEquals(answers.size(), 8);
        answers.forEach(answer -> Assert.assertEquals(ids(answer), List.of("p-" + album)));
    }

    private static boolean parked(final Thread thread) {
        final Thread.State state = thread.getState();
        return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
    }

    /**
     * A row whose slot moves it to another album leaves the one it was in: the save reads the stored row's album
     * from the table and removes it there, so it never shows in two albums, and no album is reloaded to get there.
     */
    @Test
    public void aRowMovedToAnotherAlbumLeavesTheOneItWasIn() {
        final String from = chatSlot();
        final String to = chatSlot();
        final String library = "home-" + RandomData.genAlpha(8);
        final MediaItem row = media("moving-" + from, from, 0);
        final AlbumStore store = new AlbumStore();
        final MediaDAO dao = new MediaDAO(mapper, store, valkeyLike());
        Assert.assertTrue(dao.saveMedia(row));
        Assert.assertEquals(ids(dao.getMediaInSlot(from)), List.of(row.getId()));
        Assert.assertEquals(dao.getMediaInSlot(to), List.of());

        Assert.assertTrue(dao.saveMedia(row.withPlacement(to, 0, row.getUploaded())));

        Assert.assertEquals(dao.getMediaInSlot(from), List.of(), "it left its old album");
        Assert.assertEquals(ids(dao.getMediaInSlot(to)), List.of(row.getId()), "and is in its new one");
        Assert.assertEquals(store.albumsQueried(), List.of(from, to), "both from their hashes: no reload");
        Assert.assertEquals(dao.getMedia(row.getId()).map(MediaItem::getSlot), Optional.of(to));

        Assert.assertTrue(dao.saveMedia(row.withPlacement(library, 0, row.getUploaded())));
        Assert.assertEquals(dao.getMediaInSlot(to), List.of(), "out of the trip's album into the library");
        Assert.assertEquals(ids(dao.getMediaInSlot(library)), List.of(row.getId()));
        Assert.assertTrue(dao.saveMedia(row.withPlacement(library, 1, row.getUploaded())), "within one album");
        Assert.assertEquals(dao.getMediaInSlot(library).getFirst().getPosition(), 1);
    }

    /**
     * The index is only eventually consistent, so a reload must neither drop a photo it has not caught up with
     * (saved just before the reload) nor keep one deleted behind the cache's back. The ids the album's hash holds
     * are nominated too, and every row is read from the table itself.
     */
    @Test
    public void aReloadKeepsARowTheIndexHasNotSeenAndDropsOneTheTableLost() throws InterruptedException {
        final String album = chatSlot();
        final InMemoryCacheClient inner = new InMemoryCacheClient();
        final CacheClient cache = Mockito.mock(CacheClient.class, AdditionalAnswers.delegatesTo(inner));
        final AlbumStore store = new AlbumStore();
        final MediaDAO dao = new MediaDAO(mapper, store, cache);
        Assert.assertTrue(dao.saveMedia(media("kept-" + album, album, 0)));
        Assert.assertTrue(dao.saveMedia(media("lost-" + album, album, 1)));
        Assert.assertEquals(dao.getMediaInSlot(album).size(), 2);

        store.lagging.add("new-" + album);
        Assert.assertTrue(dao.saveMedia(media("new-" + album, album, 2)));
        DynamoLocal.persistence().deleteItem(b -> b.tableName(MediaDAO.MEDIA_TABLE)
                .key(Map.of("id", AttributeValue.builder().s("lost-" + album).build())));
        final String key = org.paulsens.trip.cache.CacheKeys.MEDIA_ALBUM_PREFIX + album;
        inner.putHashField(key, org.paulsens.trip.cache.CacheKeys.LOADED_AT, "0");

        Assert.assertEquals(dao.getMediaInSlot(album).size(), 3, "a stale read answers what the hash holds");
        // Wait for the result itself: the reload writes the rows with LOADED_AT and only then removes the lost
        // row in a second call, so a check right after LOADED_AT changed could land between the two.
        org.paulsens.trip.util.TestWaits.awaitTrue(() -> !"0".equals(inner.getHash(key)
                .get(org.paulsens.trip.cache.CacheKeys.LOADED_AT))
                && ids(dao.getMediaInSlot(album)).equals(List.of("kept-" + album, "new-" + album)),
                "the background reload ran and dropped the lost row");

        Assert.assertEquals(ids(dao.getMediaInSlot(album)), List.of("kept-" + album, "new-" + album));
    }

    /**
     * A row moved out of an album that the index still lists there: the reload reads the row from the table, sees
     * that its slot now puts it elsewhere, and leaves it out, so it never shows in both albums.
     */
    @Test
    public void aReloadLeavesOutARowTheIndexStillListsInTheAlbumItLeft() throws InterruptedException {
        final String from = chatSlot();
        final String to = chatSlot();
        final MediaItem row = media("moved-" + from, from, 0);
        final InMemoryCacheClient inner = new InMemoryCacheClient();
        final CacheClient cache = Mockito.mock(CacheClient.class, AdditionalAnswers.delegatesTo(inner));
        final AlbumStore store = new AlbumStore();
        final MediaDAO dao = new MediaDAO(mapper, store, cache);
        Assert.assertTrue(dao.saveMedia(row));
        Assert.assertEquals(ids(dao.getMediaInSlot(from)), List.of(row.getId()));
        Assert.assertTrue(dao.saveMedia(row.withPlacement(to, 0, row.getUploaded())));

        store.staleIndex.put(from, row.getId());
        final String key = org.paulsens.trip.cache.CacheKeys.MEDIA_ALBUM_PREFIX + from;
        inner.putHashField(key, org.paulsens.trip.cache.CacheKeys.LOADED_AT, "0");
        Assert.assertEquals(dao.getMediaInSlot(from), List.of(), "the stale read answers the hash the move left");
        org.paulsens.trip.util.TestWaits.awaitTrue(() -> !"0".equals(inner.getHash(key)
                .get(org.paulsens.trip.cache.CacheKeys.LOADED_AT)), "the background reload ran");

        Assert.assertTrue(store.albumsQueried().stream().filter(from::equals).count() >= 2, "it did reload");
        Assert.assertEquals(dao.getMediaInSlot(from), List.of(), "the index's stale listing did not put it back");
        Assert.assertEquals(ids(dao.getMediaInSlot(to)), List.of(row.getId()));
    }

    /** More rows than one BatchGetItem takes: the album's rows are read 100 at a time, all of them. */
    @Test
    public void aLargeAlbumIsReadInBatches() {
        final String album = chatSlot();
        final MediaDAO writer = new MediaDAO(mapper, DynamoLocal.persistence());
        for (int i = 0; i < DynamoPersistence.BATCH_GET_KEYS + 21; i++) {
            Assert.assertTrue(writer.saveMedia(media("big-" + i + "-" + album, album, i)));
        }

        final List<MediaItem> rows = new MediaDAO(mapper, DynamoLocal.persistence(), valkeyLike())
                .getMediaInSlot(album);

        Assert.assertEquals(rows.size(), DynamoPersistence.BATCH_GET_KEYS + 21);
        Assert.assertEquals(rows.getFirst().getPosition(), 0);
    }

    @Test
    public void deletingMediaTakesItOutOfItsAlbumAndItsPointEntry() {
        final String slot = "del-" + RandomData.genAlpha(8);
        final String id = "gone-" + slot;
        final AlbumStore store = new AlbumStore();
        final MediaDAO dao = new MediaDAO(mapper, store, valkeyLike());
        Assert.assertTrue(dao.saveMedia(media(id, slot, 0)));
        Assert.assertEquals(dao.getMediaInSlot(slot).size(), 1);
        Assert.assertTrue(dao.getMedia(id).isPresent());

        Assert.assertTrue(dao.deleteMedia(id));

        Assert.assertTrue(dao.getMediaInSlot(slot).isEmpty(), "removed from the album hash");
        Assert.assertTrue(dao.getMedia(id).isEmpty(), "and from its point entry");
        Assert.assertEquals(store.albumsQueried(), List.of(MediaDAO.LIBRARY), "neither by a reload");
        Assert.assertTrue(dao.deleteMedia("never-saved-" + slot), "deleting a row that is not there");
        Assert.assertFalse(dao.deleteMedia(null));
        Assert.assertFalse(dao.deleteMedia(" "));
    }

    /** A "not found" is cached as well, and a save replaces it. */
    @Test
    public void aMissingIdIsRememberedUntilItIsSaved() {
        final String id = "later-" + RandomData.genAlpha(8);
        final AlbumStore store = new AlbumStore();
        final MediaDAO dao = new MediaDAO(mapper, store, valkeyLike());

        Assert.assertTrue(dao.getMedia(id).isEmpty());
        final int reads = store.pointReads.get();
        Assert.assertTrue(dao.getMedia(id).isEmpty());
        Assert.assertEquals(store.pointReads.get(), reads, "the miss was cached");

        Assert.assertTrue(dao.saveMedia(media(id, null, 0)));
        Assert.assertEquals(dao.getMedia(id).map(MediaItem::getId), Optional.of(id));
    }

    @Test
    public void mediaGuardsItsInputsAndMissesCleanly() {
        final MediaDAO dao = new MediaDAO(mapper, DynamoLocal.persistence(), valkeyLike());

        Assert.assertFalse(dao.saveMedia(null));
        Assert.assertFalse(dao.saveMedia(media(" ", "slot", 0)));
        Assert.assertTrue(dao.getMedia(null).isEmpty());
        Assert.assertTrue(dao.getMedia("never-saved-" + RandomData.genAlpha(8)).isEmpty());
    }

    /** The point-read fallback: an id missing from a cold cache is fetched by key, then cached. */
    @Test
    public void aColdPointReadFallsBackToTheTableByKey() {
        final String id = "point-" + RandomData.genAlpha(8);
        Assert.assertTrue(new MediaDAO(mapper, DynamoLocal.persistence())
                .saveMedia(media(id, null, 0)));

        final MediaDAO reader = new MediaDAO(mapper, DynamoLocal.persistence(), valkeyLike());

        Assert.assertEquals(reader.getMedia(id).map(MediaItem::getId), Optional.of(id),
                "a cold cache must point-read the row rather than answer empty");
        Assert.assertTrue(reader.getLibraryMedia().stream().anyMatch(item -> id.equals(item.getId())),
                "an unplaced upload is in the library album");
    }

    /** The one read left that scans (the admin media page): uncached, and strongly consistent. */
    @Test
    public void everyMediaRowIsAConsistentScan() {
        final RecordingPersistence store = new RecordingPersistence();

        new MediaDAO(mapper, store, valkeyLike()).getAllMedia();

        Assert.assertEquals(store.scans.size(), 1);
        Assert.assertEquals(store.scans.getFirst().tableName(), MediaDAO.MEDIA_TABLE);
        Assert.assertEquals(store.scans.getFirst().consistentRead(), Boolean.TRUE);
    }

    /** DynamoDB refuses a consistent read of a global secondary index; the local fake refuses it the same way. */
    @Test
    public void theLocalFakeRefusesAConsistentIndexQuery() {
        final Persistence fake = new InMemoryPersistence();

        Assert.assertThrows(IllegalArgumentException.class, () -> fake.query(q -> q.tableName(MediaDAO.MEDIA_TABLE)
                .indexName(MediaDAO.BY_ALBUM).consistentRead(true)
                .keyConditionExpression("#a = :a").expressionAttributeNames(Map.of("#a", MediaDAO.ALBUM))
                .expressionAttributeValues(Map.of(":a", AttributeValue.builder().s(MediaDAO.LIBRARY).build()))));
    }

    /**
     * DynamoDB Local, with a view of the index queries (and a way to hold them, and to hide ids from them the way a
     * lagging index does) and counts of the scans and point reads.
     */
    private static final class AlbumStore implements Persistence {
        private final Persistence real = DynamoLocal.persistence();
        final List<QueryRequest> indexQueries = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger scans = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger pointReads = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.Set<String> lagging = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** An album -> one id the index still lists there after the row left it. */
        final Map<String, String> staleIndex = new java.util.concurrent.ConcurrentHashMap<>();
        volatile java.util.concurrent.CountDownLatch hold;

        List<String> albumsQueried() {
            return indexQueries.stream().map(q -> q.expressionAttributeValues().get(":a").s()).toList();
        }

        @Override
        public PutItemResponse putItem(final java.util.function.Consumer<PutItemRequest.Builder> request) {
            return real.putItem(request);
        }

        @Override
        public GetItemResponse getItem(final java.util.function.Consumer<GetItemRequest.Builder> request) {
            pointReads.incrementAndGet();
            return real.getItem(request);
        }

        @Override
        public DeleteItemResponse deleteItem(final java.util.function.Consumer<DeleteItemRequest.Builder> request) {
            return real.deleteItem(request);
        }

        @Override
        public ScanResponse scan(final java.util.function.Consumer<ScanRequest.Builder> request) {
            scans.incrementAndGet();
            return real.scan(request);
        }

        @Override
        public List<Map<String, AttributeValue>> scanAll(
                final java.util.function.Consumer<ScanRequest.Builder> request) {
            scans.incrementAndGet();
            return real.scanAll(request);
        }

        @Override
        public List<Map<String, AttributeValue>> queryAll(
                final java.util.function.Consumer<QueryRequest.Builder> request) {
            final QueryRequest.Builder builder = QueryRequest.builder();
            request.accept(builder);
            final QueryRequest query = builder.build();
            final List<Map<String, AttributeValue>> rows = new java.util.ArrayList<>(real.queryAll(request).stream()
                    .filter(row -> !lagging.contains(row.get("id").s()))
                    .toList());
            if (query.indexName() != null) {
                indexQueries.add(query);
                awaitHold();
                final String stale = staleIndex.get(query.expressionAttributeValues().get(":a").s());
                if (stale != null) {
                    rows.add(Map.of("id", AttributeValue.builder().s(stale).build()));
                }
            }
            return rows;
        }

        @Override
        public List<Map<String, AttributeValue>> getItems(final String table,
                final List<Map<String, AttributeValue>> keys, final boolean consistent) {
            return real.getItems(table, keys, consistent);
        }

        private void awaitHold() {
            final java.util.concurrent.CountDownLatch latch = hold;
            if (latch == null) {
                return;
            }
            try {
                Assert.assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS), "never released");
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
    }
}
