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
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;

/**
 * The whole-table-scan load path of the {@link org.paulsens.trip.cache.PartitionScanCache}-backed DAOs
 * ({@link PrivilegesDAO}, {@link ConfigDAO}, {@link MediaDAO}), against the real DynamoDB engine.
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
     * ago: all ten loaders behind a scan cache ask for a strongly consistent scan. The engines the tests
     * run on are always consistent, so only the requests can show it.
     */
    @Test
    public void everyLoaderBehindAScanCacheAsksForAConsistentScan() {
        final List<ScanRequest> scans = scansOfEveryScanCachedDao();

        Assert.assertEquals(scans.stream().map(ScanRequest::tableName).toList(),
                List.of("privs", "config", MediaDAO.MEDIA_TABLE, TemplateDAO.TEMPLATES_TABLE,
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
        new MediaDAO(mapper, store, valkeyLike()).getAllMedia();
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

    // --- MediaDAO ---

    private static MediaItem media(final String id, final String slot, final int position) {
        return new MediaItem(id, "downloads/" + id + ".pdf", "Title " + id, null, "application/pdf",
                1234L, slot, position, LocalDateTime.now(), "test");
    }

    @Test
    public void aColdMediaListingScansAndASlotQueryFiltersAndOrders() {
        final String slot = "slot-" + RandomData.genAlpha(8);
        final MediaDAO writer = new MediaDAO(mapper, DynamoLocal.persistence());
        Assert.assertTrue(writer.saveMedia(media("m2-" + slot, slot, 2)));
        Assert.assertTrue(writer.saveMedia(media("m1-" + slot, slot, 1)));
        Assert.assertTrue(writer.saveMedia(media("other-" + slot, "elsewhere", 0)));

        final MediaDAO reader = new MediaDAO(mapper, DynamoLocal.persistence(), valkeyLike());
        final List<MediaItem> inSlot = reader.getMediaInSlot(" " + slot.toUpperCase() + " ");

        Assert.assertEquals(inSlot.stream().map(MediaItem::getId).toList(),
                List.of("m1-" + slot, "m2-" + slot),
                "slot matching is trimmed and case-insensitive; order is by position");
        Assert.assertEquals(reader.getMediaInSlot("   "), List.of());
        Assert.assertEquals(reader.getMediaInSlot(null), List.of());
    }

    @Test
    public void deletingMediaInvalidatesTheCacheSoTheNextListingRebuilds() {
        final String slot = "del-" + RandomData.genAlpha(8);
        final String id = "gone-" + slot;
        final MediaDAO dao = new MediaDAO(mapper, DynamoLocal.persistence(), valkeyLike());
        Assert.assertTrue(dao.saveMedia(media(id, slot, 0)));
        Assert.assertEquals(dao.getMediaInSlot(slot).size(), 1);

        Assert.assertTrue(dao.deleteMedia(id));

        Assert.assertTrue(dao.getMediaInSlot(slot).isEmpty(),
                "the rebuild after a delete must no longer see the row");
        Assert.assertFalse(dao.deleteMedia(null));
        Assert.assertFalse(dao.deleteMedia(" "));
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
                "a cold cache with no marker must point-read the row rather than answer empty");
    }
}
