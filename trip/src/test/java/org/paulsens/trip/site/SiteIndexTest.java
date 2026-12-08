package org.paulsens.trip.site;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.util.CountingLoaders;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Host resolution grammar and snapshot lifecycle. Everything here runs against the injectable constructor
 * -- no DAO, no cache -- because resolution is on EVERY request path and must be provably a map lookup.
 * The lifecycle tests hand in a spawner that only COLLECTS background rebuilds, so a test decides when one
 * runs: one not yet run is a resolve that did not wait for it.
 */
public class SiteIndexTest {

    private static final String BASE = "unitetrip.com";

    /** Background rebuilds handed to the spawner and not yet run. */
    private final List<Runnable> spawned = new ArrayList<>();

    private void runSpawned() {
        final List<Runnable> due = List.copyOf(spawned);
        spawned.clear();
        due.forEach(Runnable::run);
    }

    private SiteIndex heldBack(final Supplier<List<Organization>> loader, final AtomicLong now) {
        spawned.clear();
        return new SiteIndex(loader, () -> BASE, now::get, spawned::add);
    }

    private static List<Organization> failingWhile(final AtomicReference<Boolean> down,
            final List<Organization> orgs) {
        if (down.get()) {
            throw new IllegalStateException("cache outage");
        }
        return List.copyOf(orgs);
    }

    private static void refuse(final AtomicInteger attempts) {
        attempts.incrementAndGet();
        throw new IllegalStateException("no thread for you");
    }

    private static List<Organization> acmeExceptOnTheSecondLoad(final AtomicInteger loads) {
        if (loads.incrementAndGet() == 2) {
            throw new IllegalStateException("cache outage");
        }
        return List.of(orgWithSlug("Acme", "acme"));
    }

    private static String baseOnlyOnTheFirstRead(final AtomicInteger baseReads) {
        if (baseReads.incrementAndGet() > 1) {
            throw new IllegalStateException("config outage");
        }
        return BASE;
    }

    private static Organization orgWithSlug(final String name, final String slug) {
        final Organization org = new Organization();
        org.setName(name);
        org.setSlug(slug);
        return org;
    }

    private static SiteIndex index(final List<Organization> orgs) {
        return new SiteIndex(() -> orgs, () -> BASE, System::currentTimeMillis);
    }

    @Test
    public void apexAndWwwAreTheMarketingSite() {
        final SiteIndex index = index(List.of());
        Assert.assertTrue(index.resolve("unitetrip.com").isMarketing());
        Assert.assertTrue(index.resolve("www.unitetrip.com").isMarketing());
    }

    @Test
    public void thePlatformOrgOwnsTheApexAndWww() {
        final Organization platform = orgWithSlug("UniteTrip", Organization.PLATFORM_SLUG);
        final SiteIndex index = index(List.of(platform, orgWithSlug("Acme", "acme")));
        for (final String host : List.of("unitetrip.com", "www.unitetrip.com", "www.localhost")) {
            final SiteContext site = index.resolve(host);
            Assert.assertTrue(site.isOrg(), host + " is the platform org's site");
            Assert.assertTrue(site.isMarketing(), host + " is still the marketing site");
            Assert.assertTrue(site.isPlatformOrg(), host);
            Assert.assertEquals(site.slug(), Organization.PLATFORM_SLUG, host);
            Assert.assertEquals(site.orgId(), platform.getId(), host);
        }
        Assert.assertTrue(index.resolve("localhost").isShared(), "plain localhost stays the classic site");
        Assert.assertFalse(index.resolve("acme.unitetrip.com").isMarketing());
    }

    @Test
    public void aKnownSlugResolvesToItsOrganization() {
        final Organization acme = orgWithSlug("Acme", "acme");
        final SiteContext site = index(List.of(acme, orgWithSlug("Other", "other"))).resolve("acme.unitetrip.com");
        Assert.assertTrue(site.isOrg());
        Assert.assertEquals(site.orgId(), acme.getId());
        Assert.assertEquals(site.slug(), "acme");
        Assert.assertEquals(site.host(), "acme.unitetrip.com");
    }

    @Test
    public void aCustomDomainAndItsWwwResolveToItsOrganizationFirst() {
        final Organization cfpw = orgWithSlug("Center for Peace West", "cfpw");
        cfpw.setCustomDomain("CenterForPeaceWest.com");
        final SiteIndex index = index(List.of(cfpw, orgWithSlug("Acme", "acme")));
        for (final String host : List.of("centerforpeacewest.com", "www.centerforpeacewest.com",
                "WWW.CenterForPeaceWest.com.")) {
            final SiteContext site = index.resolve(host);
            Assert.assertTrue(site.isOrg(), host);
            Assert.assertEquals(site.orgId(), cfpw.getId(), host);
            Assert.assertEquals(site.slug(), "cfpw", host);
        }
        Assert.assertEquals(index.resolve("centerforpeacewest.com").host(), "centerforpeacewest.com");
        Assert.assertEquals(index.resolve("cfpw.unitetrip.com").orgId(), cfpw.getId(), "the subdomain still serves");
        Assert.assertTrue(index.resolve("visitqueenofpeace.com").isShared(), "an unmapped host stays shared");
        Assert.assertTrue(index.resolve("shop.centerforpeacewest.com").isShared(),
                "only the domain and its www are mapped");
    }

    @Test
    public void aCustomDomainWithoutASlugIsNotServed() {
        // A hand-edited row: the writer refuses this, and the index must not invent a site for it.
        final Organization stray = orgWithSlug("Stray", null);
        stray.setCustomDomain("stray.example.org");
        Assert.assertTrue(index(List.of(stray)).resolve("stray.example.org").isShared());
        final Organization blank = orgWithSlug("Blank", "blank");
        blank.setCustomDomain("  ");
        Assert.assertTrue(index(List.of(blank)).resolve("blank.unitetrip.com").isOrg());
    }

    @Test
    public void unknownLabelsUnderTheBaseAreUnknownNeverShared() {
        // Serving the shared site on a typo'd label would look like an endorsement of the address --
        // and once orgs exist, it would render OTHER tenants' data under an org-shaped hostname.
        final SiteIndex index = index(List.of(orgWithSlug("Acme", "acme")));
        Assert.assertTrue(index.resolve("typo.unitetrip.com").isUnknown());
        Assert.assertTrue(index.resolve("a.b.unitetrip.com").isUnknown(),
                "multi-level labels are never org sites");
        Assert.assertTrue(index.resolve("evil.acme.unitetrip.com").isUnknown());
    }

    @Test
    public void hostsOffTheBaseDomainStaySharedAndNeverThrow() {
        final SiteIndex index = index(List.of(orgWithSlug("Acme", "acme")));
        Assert.assertTrue(index.resolve("visitqueenofpeace.com").isShared());
        Assert.assertTrue(index.resolve("www.centerforpeacewest.com").isShared());
        Assert.assertTrue(index.resolve("10.1.2.3").isShared());
        Assert.assertTrue(index.resolve("someunitetrip.com").isShared(),
                "a suffix match must be on the dot boundary, not a string suffix");
        Assert.assertTrue(index.resolve(null).isShared());
        Assert.assertTrue(index.resolve("  ").isShared());
    }

    @Test
    public void localhostGrammarMirrorsTheBaseButKeepsPlainLocalhostShared() {
        final SiteIndex index = index(List.of(orgWithSlug("Acme", "acme")));
        Assert.assertTrue(index.resolve("localhost").isShared(),
                "every local page, test and script depends on plain localhost staying the classic site");
        Assert.assertTrue(index.resolve("www.localhost").isMarketing());
        final SiteContext acme = index.resolve("acme.localhost");
        Assert.assertTrue(acme.isOrg());
        Assert.assertEquals(acme.slug(), "acme");
        Assert.assertTrue(index.resolve("nope.localhost").isUnknown());
    }

    @Test
    public void hostsNormalizeCaseAndTrailingDot() {
        final SiteIndex index = index(List.of(orgWithSlug("Acme", "acme")));
        Assert.assertTrue(index.resolve("ACME.UniteTrip.Com").isOrg());
        Assert.assertTrue(index.resolve("acme.unitetrip.com.").isOrg());
        Assert.assertTrue(index.resolve("WWW.UNITETRIP.COM").isMarketing());
    }

    @Test
    public void blankAndNullSlugsNeverIndex() {
        final SiteIndex index = index(List.of(orgWithSlug("NoSite", null), orgWithSlug("Blank", "  ")));
        Assert.assertTrue(index.resolve("nosite.unitetrip.com").isUnknown());
    }

    @Test
    public void snapshotIsReusedUntilStaleAndRefreshForcesARebuild() {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong now = new AtomicLong(1_000_000L);
        final SiteIndex index = heldBack(
                CountingLoaders.supplier(loads, () -> List.of(orgWithSlug("Acme", "acme"))), now);
        index.resolve("acme.unitetrip.com");
        index.resolve("acme.unitetrip.com");
        Assert.assertEquals(loads.get(), 1, "resolves inside the interval must not reload");
        Assert.assertTrue(spawned.isEmpty(), "and start nothing");
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis() + 1);
        index.resolve("acme.unitetrip.com");
        Assert.assertEquals(loads.get(), 1, "a stale snapshot is answered from, not rebuilt on the request");
        Assert.assertEquals(spawned.size(), 1, "one background rebuild was started");
        runSpawned();
        Assert.assertEquals(loads.get(), 2, "the background rebuild reloads");
        index.refresh();
        Assert.assertEquals(loads.get(), 3, "refresh() rebuilds immediately -- the org-save hook");
    }

    @Test
    public void aFailedRebuildKeepsServingThePreviousSlugsAndRetriesSoon() {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong now = new AtomicLong(0L);
        final Supplier<List<Organization>> loader = () -> acmeExceptOnTheSecondLoad(loads);
        final SiteIndex index = heldBack(loader, now);
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg());
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis() + 1);
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg());
        runSpawned();
        Assert.assertEquals(loads.get(), 2, "the background rebuild ran, into the outage");
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg(),
                "the outage rebuild keeps the previous snapshot's slugs");
        Assert.assertTrue(spawned.isEmpty(), "and nothing retries before the retry time");
        now.addAndGet(SiteIndex.FAILURE_RETRY.toMillis() + 1);
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg());
        Assert.assertEquals(spawned.size(), 1, "a failed background rebuild retries, in the background, and the "
                + "guard it held was released");
        runSpawned();
        Assert.assertEquals(loads.get(), 3, "a failed rebuild retries on the shorter interval");
    }

    /** Stale-while-revalidate: the stale resolve does not wait, and the one after the rebuild sees new data. */
    @Test
    public void aStaleResolveAnswersAtOnceAndALaterOneSeesTheRebuild() {
        final List<Organization> orgs = new CopyOnWriteArrayList<>(List.of(orgWithSlug("Acme", "acme")));
        final AtomicLong now = new AtomicLong(0L);
        final SiteIndex index = heldBack(() -> List.copyOf(orgs), now);
        Assert.assertTrue(index.resolve("beta.unitetrip.com").isUnknown());
        orgs.add(orgWithSlug("Beta", "beta"));
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis());
        Assert.assertTrue(index.resolve("beta.unitetrip.com").isUnknown(), "answered from the old snapshot");
        Assert.assertEquals(spawned.size(), 1);
        runSpawned();
        Assert.assertTrue(index.resolve("beta.unitetrip.com").isOrg(), "the rebuild's snapshot is served next");
        Assert.assertTrue(spawned.isEmpty(), "and it is fresh again");
    }

    @Test
    public void concurrentStaleResolvesStartOneRebuild() {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong now = new AtomicLong(0L);
        final SiteIndex index = heldBack(
                CountingLoaders.supplier(loads, () -> List.of(orgWithSlug("Acme", "acme"))), now);
        index.resolve("acme.unitetrip.com");
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis());
        for (int i = 0; i < 5; i++) {
            Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg());
        }
        Assert.assertEquals(spawned.size(), 1, "single-flight: one rebuild for every stale resolve meanwhile");
        Assert.assertEquals(loads.get(), 1);
        runSpawned();
        Assert.assertEquals(loads.get(), 2);
    }

    /** An org save must be served on the very next resolve, even with a timed rebuild already queued. */
    @Test
    public void anExplicitRefreshIsSeenAtOnceAndAQueuedRebuildDoesNotUndoIt() {
        final List<Organization> orgs = new CopyOnWriteArrayList<>(List.of(orgWithSlug("Acme", "acme")));
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong now = new AtomicLong(0L);
        final SiteIndex index = heldBack(CountingLoaders.supplier(loads, () -> List.copyOf(orgs)), now);
        index.resolve("acme.unitetrip.com");
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis());
        index.resolve("acme.unitetrip.com");
        Assert.assertEquals(spawned.size(), 1, "a timed rebuild is queued");

        orgs.add(orgWithSlug("Beta", "beta"));
        index.refresh();
        Assert.assertTrue(index.resolve("beta.unitetrip.com").isOrg(), "the save's slug serves at once");
        Assert.assertEquals(loads.get(), 2);

        runSpawned();
        Assert.assertEquals(loads.get(), 2, "the queued rebuild finds a fresh snapshot and reads nothing");
        Assert.assertTrue(index.resolve("beta.unitetrip.com").isOrg());
    }

    @Test
    public void aColdStartBuildsInline() {
        final AtomicInteger loads = new AtomicInteger();
        final SiteIndex index = heldBack(
                CountingLoaders.supplier(loads, () -> List.of(orgWithSlug("Acme", "acme"))), new AtomicLong(0L));
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg(), "the first resolve already has the slug");
        Assert.assertEquals(loads.get(), 1);
        Assert.assertTrue(spawned.isEmpty());
    }

    /** A failed first build left only an empty stand-in: its retry is inline, not answered from the stand-in. */
    @Test
    public void aFailedColdStartRetriesInline() {
        final AtomicReference<Boolean> down = new AtomicReference<>(true);
        final AtomicLong now = new AtomicLong(0L);
        final SiteIndex index = heldBack(() -> failingWhile(down, List.of(orgWithSlug("Acme", "acme"))), now);
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isUnknown());
        down.set(false);
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isUnknown(), "quiet until the retry time");
        now.addAndGet(SiteIndex.FAILURE_RETRY.toMillis());
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg(), "the retry ran inline");
        Assert.assertTrue(spawned.isEmpty());
    }

    /** A forced refresh that failed has not made the save live: its retry is inline too. */
    @Test
    public void aFailedRefreshRetriesInline() {
        final List<Organization> orgs = new CopyOnWriteArrayList<>(List.of(orgWithSlug("Acme", "acme")));
        final AtomicReference<Boolean> down = new AtomicReference<>(false);
        final AtomicLong now = new AtomicLong(0L);
        final SiteIndex index = heldBack(() -> failingWhile(down, orgs), now);
        index.resolve("acme.unitetrip.com");
        orgs.add(orgWithSlug("Beta", "beta"));
        down.set(true);
        index.refresh();
        down.set(false);
        Assert.assertTrue(index.resolve("beta.unitetrip.com").isUnknown(), "quiet until the retry time");
        now.addAndGet(SiteIndex.FAILURE_RETRY.toMillis());
        Assert.assertTrue(index.resolve("beta.unitetrip.com").isOrg(), "the owed rebuild ran inline");
        Assert.assertTrue(spawned.isEmpty());
    }

    @Test
    public void aSpawnThatFailsReleasesTheGuard() {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicLong now = new AtomicLong(0L);
        final SiteIndex index = new SiteIndex(
                CountingLoaders.supplier(loads, () -> List.of(orgWithSlug("Acme", "acme"))), () -> BASE, now::get,
                task -> refuse(attempts));
        index.resolve("acme.unitetrip.com");
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis());
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg(), "served on");
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg());
        Assert.assertEquals(attempts.get(), 2, "the next stale resolve tries again: the guard was not left set");
        Assert.assertEquals(loads.get(), 1);
    }

    /** The production spawner: the rebuild runs on a background thread, never on the resolving one. */
    @Test
    public void theDefaultSpawnerRebuildsOnABackgroundThread() throws InterruptedException {
        final CountDownLatch rebuilt = new CountDownLatch(1);
        final AtomicReference<String> rebuiltOn = new AtomicReference<>();
        final AtomicInteger loads = new AtomicInteger();
        final AtomicLong now = new AtomicLong(0L);
        final SiteIndex index = new SiteIndex(
                () -> recordingLoad(loads, rebuiltOn, rebuilt), () -> BASE, now::get);
        index.resolve("acme.unitetrip.com");
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis());
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg());
        Assert.assertTrue(rebuilt.await(10, TimeUnit.SECONDS), "the background rebuild ran");
        Assert.assertNotEquals(rebuiltOn.get(), Thread.currentThread().getName());
        Assert.assertTrue(rebuiltOn.get().startsWith("trip-persist-"), rebuiltOn.get());
    }

    private static List<Organization> recordingLoad(final AtomicInteger loads, final AtomicReference<String> on,
            final CountDownLatch rebuilt) {
        if (loads.incrementAndGet() > 1) {
            on.set(Thread.currentThread().getName());
            rebuilt.countDown();
        }
        return List.of(orgWithSlug("Acme", "acme"));
    }

    @Test
    public void aColdStartFailureAnswersUnknownUnderTheBaseNotShared() {
        final SiteIndex index = new SiteIndex(
                () -> {
                    throw new IllegalStateException("cold cache outage");
                },
                () -> BASE, System::currentTimeMillis);
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isUnknown(),
                "with no snapshot, an org label answers a cheap 404 -- never another tenant's site");
        Assert.assertTrue(index.resolve("visitqueenofpeace.com").isShared());
    }

    @Test
    public void aFailedBaseDomainReadFallsBackToThePreviousBase() {
        final AtomicInteger baseReads = new AtomicInteger();
        final AtomicLong now = new AtomicLong(0L);
        spawned.clear();
        final SiteIndex index = new SiteIndex(
                () -> List.of(orgWithSlug("Acme", "acme")),
                () -> baseOnlyOnTheFirstRead(baseReads),
                now::get, spawned::add);
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg());
        now.addAndGet(SiteIndex.REFRESH_INTERVAL.toMillis() + 1);
        index.resolve("acme.unitetrip.com");
        runSpawned();
        Assert.assertEquals(baseReads.get(), 2, "the rebuild read the setting, into the outage");
        Assert.assertTrue(index.resolve("acme.unitetrip.com").isOrg(),
                "the previous base domain survives a settings-read failure");
    }

    @Test
    public void theSingletonSeesAnOrgSaveImmediately() throws Exception {
        // Not the FakeData seeds -- suite-mates may clear the local cache (which IS the datastore here).
        // A fresh save must be resolvable at once: DAO.saveOrganization's refresh hook is the contract
        // that makes slug assignment an ONLINE tier change.
        final String slug = "s" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        final Organization saved = new Organization();
        saved.setName("SiteIndex singleton " + slug);
        saved.setSlug(slug);
        Assert.assertTrue(org.paulsens.trip.dynamo.DAO.getInstance().saveOrganization(saved));
        final SiteContext site = SiteIndex.getInstance().resolve(slug + ".localhost");
        Assert.assertTrue(site.isOrg());
        Assert.assertEquals(site.orgId(), saved.getId());
        Assert.assertTrue(SiteIndex.getInstance().resolve("unitetrip.com").isMarketing(),
                "the shipped default base domain drives the singleton's marketing host");
    }

    @Test
    public void contextFactoriesAnswerTheirModes() {
        Assert.assertTrue(SiteContext.shared("x").isShared());
        Assert.assertTrue(SiteContext.marketing("x").isMarketing());
        Assert.assertTrue(SiteContext.unknown("x").isUnknown());
        final SiteContext org = SiteContext.org(Organization.Id.from("o-1"), "acme", "acme.unitetrip.com");
        Assert.assertTrue(org.isOrg());
        Assert.assertFalse(org.isShared());
        Assert.assertEquals(new SiteContext(null, null, null, "h").mode(), SiteContext.Mode.SHARED,
                "a null mode normalizes to SHARED -- resolution must never produce a null-mode context");
    }
}
