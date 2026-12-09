package org.paulsens.trip.mail;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.paulsens.trip.action.OrgSendingAddress;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.action.TestCallers;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.MailRouteDAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * {@link MailRoutes}: the diff against the table, the one-owner rule, single-flight, failures and the panel, over a
 * map-backed table; and once end to end in local mode, where an organization save reconciles inline.
 */
public class MailRoutesTest {
    private static final String BASE = "@unitetrip.com";

    private final FakeStore store = new FakeStore();
    private final List<Organization> orgs = new ArrayList<>();
    private final List<Runnable> spawned = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private Function<List<Organization>, Map<String, OrgSendingAddress.Route>> routesOf = MailRoutesTest::aliases;
    private boolean siteAdmin = true;
    private boolean inline = true;
    /** The coalescing case: how many runs started, and the instance its first run asks again. */
    private final AtomicInteger runs = new AtomicInteger();
    private final AtomicInteger spawnAttempts = new AtomicInteger();
    private MailRoutes coalescing;

    /** TestNG runs every method on ONE instance: each case starts from an empty table and no organizations. */
    @BeforeMethod
    public void reset() {
        store.rows.clear();
        store.puts.set(0);
        store.deletes.set(0);
        store.statusReads.set(0);
        store.status = Optional.empty();
        store.failure = null;
        orgs.clear();
        spawned.clear();
        routesOf = MailRoutesTest::aliases;
        siteAdmin = true;
        inline = true;
        runs.set(0);
        spawnAttempts.set(0);
        coalescing = null;
    }

    /** Asks for three more runs from inside the first one, as organization saves landing mid-run would. */
    private Map<String, OrgSendingAddress.Route> requestingDuringTheFirstRun(final List<Organization> list) {
        if (runs.incrementAndGet() == 1) {
            coalescing.requestReconcile();
            coalescing.requestReconcile();
            coalescing.requestReconcile();
        }
        return aliases(list);
    }

    private void failTheFirstSpawn(final Runnable task) {
        if (spawnAttempts.incrementAndGet() == 1) {
            throw new IllegalStateException("no thread");
        }
        spawned.add(task);
    }

    private static Map<String, OrgSendingAddress.Route> unverified(final List<Organization> list) {
        throw new IllegalStateException("base domain not verified");
    }

    private MailRoutes routes() {
        return new MailRoutes(store, () -> orgs, list -> routesOf.apply(list), () -> inline, spawned::add, now::get,
                () -> siteAdmin ? TestCallers.siteAdmin() : TestCallers.person(Person.Id.from("p")),
                new MailRoutes.State());
    }

    /** What OrgSendingAddress does, reduced to the alias: {@code <slug>@base} to the contact, first id wins. */
    private static Map<String, OrgSendingAddress.Route> aliases(final List<Organization> list) {
        final Map<String, OrgSendingAddress.Route> routes = new TreeMap<>();
        list.stream()
                .filter(org -> org.getSlug() != null && org.getContactEmail() != null)
                .sorted((a, b) -> a.getId().getValue().compareTo(b.getId().getValue()))
                .forEach(org -> routes.putIfAbsent(org.getSlug() + BASE,
                        new OrgSendingAddress.Route(org.getId().getValue(), org.getContactEmail())));
        return routes;
    }

    private Organization org(final String id, final String slug, final String contact) {
        final Organization org = Organization.builder().id(Organization.Id.from(id)).name(id).contactEmail(contact)
                .build();
        org.setSlug(slug);
        orgs.add(org);
        return org;
    }

    @Test
    public void putsWhatIsNewOrChangedAndDeletesWhatIsNoLongerWanted() {
        org("o1", "acme", "office@acme.example");
        org("o2", "beta", "new@beta.example");
        store.seed("beta" + BASE, "o2", "old@beta.example");
        store.seed("gone" + BASE, "o3", "x@gone.example");
        store.seed("same" + BASE, "o4", "same@same.example");
        org("o4", "same", "same@same.example");

        final MailRoutes.Run run = routes().reconcile();

        assertTrue(run.isOk());
        assertEquals(run.getWritten(), 2, "the new alias and the changed target; the unchanged row is left alone");
        assertEquals(run.getRemoved(), 1);
        assertEquals(run.getRefused(), List.of());
        assertEquals(store.rows.get("acme" + BASE).target(), "office@acme.example");
        assertEquals(store.rows.get("beta" + BASE).target(), "new@beta.example");
        assertFalse(store.rows.containsKey("gone" + BASE));
        assertEquals(store.puts.get(), 2);
        assertEquals(store.deletes.get(), 1);

        final MailRoutes.Run again = routes().reconcile();
        assertEquals(again.getWritten() + again.getRemoved(), 0, "a second run finds nothing to do");
    }

    @Test
    public void anAddressAnotherOrganizationStillHoldsIsRefusedAndItsRowStays() {
        org("o1", "shared", "one@one.example");
        org("o2", "shared", "two@two.example");
        store.seed("shared" + BASE, "o2", "two@two.example");

        final MailRoutes.Run run = routes().reconcile();

        assertTrue(run.isOk(), "a refusal is reported, not a failure");
        assertEquals(run.getRefused(), List.of("shared" + BASE));
        assertEquals(store.rows.get("shared" + BASE).orgId(), "o2", "the holder keeps its row and its mail");
        assertEquals(store.deletes.get(), 0);
    }

    @Test
    public void anAddressItsOwnerGaveUpPassesToTheOrganizationNowClaimingIt() {
        org("o1", "acme", "one@one.example");
        org("o2", "acme2", "two@two.example");
        store.seed("acme" + BASE, "o2", "two@two.example");

        final MailRoutes.Run run = routes().reconcile();

        assertTrue(run.isOk());
        assertEquals(store.rows.get("acme" + BASE).orgId(), "o1");
        assertEquals(store.rows.get("acme" + BASE).target(), "one@one.example");
        assertEquals(store.rows.get("acme2" + BASE).orgId(), "o2");
        assertEquals(run.getRemoved(), 1, "the old owner's row is removed before the new claim");
    }

    @Test
    public void anOwnerThatNoLongerExistsReleasesItsAddress() {
        org("o1", "acme", "one@one.example");
        store.seed("acme" + BASE, "deleted-org", "old@old.example");

        routes().reconcile();

        assertEquals(store.rows.get("acme" + BASE).orgId(), "o1");
    }

    @Test
    public void aFailureChangesNothingThrowsNothingAndIsRemembered() {
        org("o1", "acme", "one@one.example");
        store.seed("gone" + BASE, "o9", "x@gone.example");
        store.failure = new IllegalStateException("table unreachable");

        final MailRoutes routes = routes();
        final MailRoutes.Run run = routes.reconcile();

        assertFalse(run.isOk());
        assertEquals(store.puts.get() + store.deletes.get(), 0);
        assertTrue(store.rows.containsKey("gone" + BASE));
        assertFalse(routes.panel().getLastRun().isOk(), "the panel shows the failed run");
        assertTrue(routes.panel().isRan());
    }

    @Test
    public void aRoutesFailureChangesNothing() {
        store.seed("keep" + BASE, "o1", "one@one.example");
        routesOf = MailRoutesTest::unverified;

        assertFalse(routes().reconcile().isOk());
        assertTrue(store.rows.containsKey("keep" + BASE), "an unverified base domain must not empty the table");
    }

    @Test
    public void noOrganizationsAtAllIsAFailedReadNotAnEmptyTable() {
        store.seed("keep" + BASE, "o1", "one@one.example");

        assertFalse(routes().reconcile().isOk());
        assertTrue(store.rows.containsKey("keep" + BASE));
        assertEquals(store.deletes.get(), 0);
    }

    @Test
    public void localModeReconcilesInlineAndSpawnsNothing() {
        org("o1", "acme", "one@one.example");

        routes().requestReconcile();

        assertTrue(store.rows.containsKey("acme" + BASE));
        assertEquals(spawned.size(), 0);
    }

    @Test
    public void requestsWhileARunIsInFlightCoalesceIntoExactlyOneMoreRun() {
        inline = false;
        final MailRoutes routes = routes();
        coalescing = routes;
        routesOf = this::requestingDuringTheFirstRun;

        routes.requestReconcile();
        routes.requestReconcile();
        assertEquals(spawned.size(), 1, "one flight at a time");
        assertEquals(runs.get(), 0, "nothing runs on the caller's thread");

        spawned.get(0).run();
        assertEquals(runs.get(), 2, "three requests during the first run made exactly one more");
        assertEquals(spawned.size(), 1);

        routes.requestReconcile();
        assertEquals(spawned.size(), 2, "the flight ended, so the next request starts a new one");
    }

    @Test
    public void aSpawnFailureReleasesTheFlight() {
        final MailRoutes routes = new MailRoutes(store, () -> orgs, MailRoutesTest::aliases, () -> false,
                this::failTheFirstSpawn, now::get, TestCallers::siteAdmin, new MailRoutes.State());

        routes.requestReconcile();
        routes.requestReconcile();

        assertEquals(spawned.size(), 1, "a failed start does not leave the flight marked running");
    }

    @Test
    public void staticNamesAreReadOncePerWindowLowercasedAndKeptOnAFailedRead() {
        store.status = Optional.of(status(List.of(" Paul ", "office", ""), true));
        final MailRoutes routes = routes();

        assertEquals(routes.staticLocalParts(), Set.of("paul", "office"));
        assertEquals(routes.staticLocalParts(), Set.of("paul", "office"));
        assertEquals(store.statusReads.get(), 1, "memoized");

        now.addAndGet(MailRoutes.STATIC_PARTS_TTL.plus(Duration.ofSeconds(1)).toMillis());
        store.failure = new IllegalStateException("down");
        assertEquals(routes.staticLocalParts(), Set.of("paul", "office"), "a failed read keeps the last answer");
        assertEquals(routes.staticLocalParts(), Set.of("paul", "office"));
        assertEquals(store.statusReads.get(), 2, "and is memoized too, so a missing table costs one read a window");
    }

    @Test
    public void noStatusMeansNoStaticNamesAndAFirstFailedReadMeansNoneEither() {
        assertEquals(routes().staticLocalParts(), Set.of());
        store.failure = new IllegalStateException("down");
        assertEquals(routes().staticLocalParts(), Set.of());
        assertEquals(routes().status(), Optional.empty(), "an unreadable status reads as none");
    }

    @Test
    public void aReconcileRefreshesTheStaticNames() {
        final MailRoutes routes = routes();
        assertEquals(routes.staticLocalParts(), Set.of());
        store.status = Optional.of(status(List.of("paul"), true));
        routes.reconcile();
        assertEquals(routes.staticLocalParts(), Set.of("paul"), "read fresh by the run, within the window");
    }

    @Test
    public void publishNowIsForSiteAdminsOnly() {
        org("o1", "acme", "one@one.example");
        siteAdmin = false;
        final MailRoutes routes = routes();

        assertFalse(routes.canPublish());
        assertFalse(routes.publishNow());
        assertTrue(store.rows.isEmpty(), "a refused caller runs nothing");

        siteAdmin = true;
        assertTrue(routes.canPublish());
        assertTrue(routes.publishNow());
        assertTrue(store.rows.containsKey("acme" + BASE));
    }

    @Test
    public void publishNowReportsRefusalsAndFailures() {
        org("o1", "shared", "one@one.example");
        org("o2", "shared", "two@two.example");
        store.seed("shared" + BASE, "o2", "two@two.example");
        assertTrue(routes().publishNow(), "refused addresses are a warning; the run itself worked");

        store.failure = new IllegalStateException("down");
        assertFalse(routes().publishNow());
    }

    @Test
    public void thePanelShowsTheReceivingSidesReport() {
        final MailRouteDAO.SyncStatus report = new MailRouteDAO.SyncStatus("2026-12-08T17:03:00Z", false,
                "rule too large", List.of("a" + BASE, "b" + BASE), Map.of("paul" + BASE, "static route"), null);
        store.status = Optional.of(report);

        final MailRoutes.Panel panel = routes().panel();

        assertTrue(panel.isReported());
        assertFalse(panel.isApplied());
        assertEquals(panel.getAppliedAt(), "2026-12-08 17:03 UTC");
        assertEquals(panel.getError(), "rule too large");
        assertEquals(panel.getAccepted(), 2);
        assertEquals(panel.getRefused().size(), 1);
        assertEquals(panel.getRefused().get(0).getAddress(), "paul" + BASE);
        assertEquals(panel.getRefused().get(0).getReason(), "static route");
        assertFalse(panel.isRan());
        assertNull(panel.getLastRun());
    }

    @Test
    public void thePanelWithoutAReportAndWithAnUnreadableTime() {
        final MailRoutes.Panel none = routes().panel();
        assertFalse(none.isReported());
        assertEquals(none.getAppliedAt(), "");
        assertEquals(none.getError(), "");
        assertEquals(none.getRefused(), List.of());

        store.status = Optional.of(new MailRouteDAO.SyncStatus("yesterday", true, null, null, null, null));
        final MailRoutes routes = routes();
        routes.reconcile();
        final MailRoutes.Panel odd = routes.panel();
        assertEquals(odd.getAppliedAt(), "yesterday", "an unparsable time is shown as written");
        assertTrue(odd.isApplied());
        assertTrue(odd.getLastRun().getShownAt().endsWith(" UTC"));

        store.status = Optional.of(new MailRouteDAO.SyncStatus(null, true, null, null, null, null));
        assertEquals(routes().panel().getAppliedAt(), "");
    }

    @Test
    public void everyFacadeSharesOneState() {
        assertSame(MailRoutes.getInstance(), MailRoutes.getInstance(), "getInstance holds one instance");
        MailRoutes.getInstance().reconcile();
        assertTrue(new MailRoutes().panel().isRan(), "a run through it shows through Weld's own instance");
    }

    /**
     * End to end in local mode: an organization save reconciles inline through the real DAO and OrgSendingAddress,
     * and a contact change, then a removed contact, follow it.
     */
    @Test
    public void anOrganizationSaveKeepsItsAliasRouteInStep() throws IOException {
        final Organization created = TenancyFixtures.org("Mail routes");
        final String slug = "mr" + TenancyFixtures.unique();
        final String alias = slug + BASE;

        final Organization org = TenancyFixtures.reread(created);
        org.setSlug(slug);
        org.setContactEmail("office@routes.example");
        assertTrue(DAO.getInstance().saveOrganization(org));
        final MailRouteDAO.RouteRow row = storedRow(alias);
        assertNotNull(row, "the save reconciled inline");
        assertEquals(row.orgId(), org.getId().getValue());
        assertEquals(row.target(), "office@routes.example");

        final Organization moved = TenancyFixtures.reread(org);
        moved.setContactEmail("desk@routes.example");
        assertTrue(DAO.getInstance().saveOrganization(moved));
        assertEquals(storedRow(alias).target(), "desk@routes.example");

        final Organization silent = TenancyFixtures.reread(moved);
        silent.setContactEmail(null);
        assertTrue(DAO.getInstance().saveOrganization(silent));
        assertNull(storedRow(alias), "no contact, no forwarding");

        assertTrue(MailRoutes.getInstance().reconcile().isOk(), "the shared instance runs over the real table");
    }

    private static MailRouteDAO.RouteRow storedRow(final String address) {
        return DAO.getInstance().listMailRoutes().stream()
                .filter(stored -> stored.address().equals(address))
                .findFirst()
                .orElse(null);
    }

    private static MailRouteDAO.SyncStatus status(final List<String> staticParts, final boolean ok) {
        return new MailRouteDAO.SyncStatus("2026-12-08T17:03:00Z", ok, null, List.of(), Map.of(), staticParts);
    }

    /** The table as a map, with the DAO's one-owner rule, counting writes; {@code failure} fails every call. */
    private static final class FakeStore implements MailRoutes.Store {
        private final Map<String, MailRouteDAO.RouteRow> rows = new TreeMap<>();
        private final AtomicInteger puts = new AtomicInteger();
        private final AtomicInteger deletes = new AtomicInteger();
        private final AtomicInteger statusReads = new AtomicInteger();
        private Optional<MailRouteDAO.SyncStatus> status = Optional.empty();
        private RuntimeException failure;

        void seed(final String address, final String orgId, final String target) {
            rows.put(address, new MailRouteDAO.RouteRow(address, orgId, target, "2026-01-01T00:00:00Z"));
        }

        @Override
        public void open() {
            failIfAsked();
        }

        @Override
        public List<MailRouteDAO.RouteRow> list() {
            failIfAsked();
            return List.copyOf(rows.values());
        }

        @Override
        public boolean put(final String address, final String orgId, final String target) {
            failIfAsked();
            final MailRouteDAO.RouteRow held = rows.get(address);
            if (held != null && !held.orgId().equals(orgId)) {
                return false;
            }
            puts.incrementAndGet();
            rows.put(address, new MailRouteDAO.RouteRow(address, orgId, target, "now"));
            return true;
        }

        @Override
        public void delete(final String address) {
            failIfAsked();
            deletes.incrementAndGet();
            rows.remove(address);
        }

        @Override
        public Optional<MailRouteDAO.SyncStatus> status() {
            statusReads.incrementAndGet();
            failIfAsked();
            return status;
        }

        private void failIfAsked() {
            if (failure != null) {
                throw failure;
            }
        }
    }
}
