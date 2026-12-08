package org.paulsens.trip.site;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.util.TripThreads;

/**
 * Resolves a request's hostname to a {@link SiteContext}: an in-JVM snapshot of {@code slug -> org},
 * rebuilt from the (already-cached) organizations partition at most every {@link #REFRESH_INTERVAL}, plus
 * an explicit {@link #refresh()} the org save path calls so a slug assignment goes live immediately. The
 * hot path is a map lookup -- resolution runs on EVERY request, including anonymous scanner probes, and a
 * per-request cache or database read here is exactly what the 2026-08-19 NotFound load-shedding incident
 * forbids.
 *
 * <p>Stale-while-revalidate: a resolve that finds the snapshot merely OLD answers from it at once and starts one
 * background rebuild ({@link TripThreads}, single-flight), so no request waits on the org read. Two cases stay
 * inline, because an answer from what is held would be wrong rather than just old: a cold start (nothing built
 * yet, or only the empty stand-in a failed first build leaves) and {@link #refresh()}. The rebuild is one
 * synchronized method for both paths, and a background run re-checks under the lock, so a timed rebuild can
 * never publish over a newer forced one. Not gated by {@code RefreshPermits}: single-flight already bounds this
 * index to one rebuild in flight.
 *
 * <p>Tier changes are ONLINE by design: assigning an org's slug makes {@code {slug}.{base}} serve within one
 * refresh (immediately on the saving instance), and clearing it turns the host back into an UNKNOWN answer,
 * with no deploy, DNS edit, or restart. Wildcard DNS and the wildcard certificate already cover every label.
 *
 * <p>Host grammar, checked against the configured base domain and, for local development, {@code localhost}
 * (Chromium resolves {@code *.localhost} to loopback natively):
 * <ul>
 *   <li>an org's custom domain ({@code Organization.customDomain}) or its {@code www.} form &rarr; that org's
 *       site, FIRST: an exact match outranks every rule below (tier 2, mapped online like a slug);</li>
 *   <li>{@code {base}} and {@code www.{base}} &rarr; MARKETING ({@code localhost} itself stays SHARED --
 *       every local page, test, and script depends on it rendering the classic site);</li>
 *   <li>{@code {label}.{base}} &rarr; ORG when the label is some org's slug, else UNKNOWN (multi-level
 *       labels are always UNKNOWN);</li>
 *   <li>anything else &rarr; SHARED, never an error: the shared hosts are deliberately not enumerated here,
 *       and a garbage Host header (direct-IP probes) must not 500.</li>
 * </ul>
 */
@Slf4j
public final class SiteIndex {

    /** How old the slug snapshot may get before a resolve starts a background rebuild. */
    static final Duration REFRESH_INTERVAL = Duration.ofSeconds(60);
    /** Retry pace after a failed rebuild: quick enough to heal, slow enough not to hammer a down cache. */
    static final Duration FAILURE_RETRY = Duration.ofSeconds(5);

    private static final SiteIndex INSTANCE = new SiteIndex(
            () -> DAO.getInstance().getOrganizations(Cached.YES),
            () -> new ConfigCommands().getString(KnownSettings.SITE_ORGSITES_BASE_DOMAIN),
            System::currentTimeMillis);

    private final Supplier<List<Organization>> orgLoader;
    private final Supplier<String> baseDomainSupplier;
    private final Supplier<Long> clock;
    private final Consumer<Runnable> spawner;
    /** Set while a background rebuild is scheduled or running: the single-flight guard. */
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Snapshot snapshot;

    /** The application-wide index; construction stores only suppliers, so class load touches no data. */
    public static SiteIndex getInstance() {
        return INSTANCE;
    }

    SiteIndex(final Supplier<List<Organization>> orgLoader, final Supplier<String> baseDomainSupplier,
            final Supplier<Long> clock) {
        this(orgLoader, baseDomainSupplier, clock, SiteIndex::spawn);
    }

    /** Test seam: {@code spawner} runs a background rebuild; a test captures it and runs it when it chooses. */
    SiteIndex(final Supplier<List<Organization>> orgLoader, final Supplier<String> baseDomainSupplier,
            final Supplier<Long> clock, final Consumer<Runnable> spawner) {
        this.orgLoader = orgLoader;
        this.baseDomainSupplier = baseDomainSupplier;
        this.clock = clock;
        this.spawner = spawner;
    }

    /** Resolves a hostname (no port) to its site. Never throws and never returns null. */
    public SiteContext resolve(final String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            return SiteContext.shared(rawHost);
        }
        final String host = normalize(rawHost);
        final Snapshot snap = current();
        final OrgSite custom = snap.customHosts().get(host);
        if (custom != null) {
            return SiteContext.org(custom.orgId(), custom.slug(), host);
        }
        final SiteContext underBase = resolveUnder(host, snap.baseDomain(), false, snap);
        if (underBase != null) {
            return underBase;
        }
        final SiteContext underLocal = resolveUnder(host, "localhost", true, snap);
        if (underLocal != null) {
            return underLocal;
        }
        return SiteContext.shared(host);
    }

    /** Rebuilds the snapshot now -- the org save path calls this so slug changes go live immediately. */
    public void refresh() {
        rebuild(true);
    }

    /** Resolution against one base domain, or null when the host is not that base and not under it. */
    private static SiteContext resolveUnder(final String host, final String base, final boolean localBase,
            final Snapshot snap) {
        if (base == null || base.isBlank()) {
            return null;
        }
        if (host.equals(base)) {
            // The local base stays SHARED: plain localhost must keep rendering the classic site.
            return localBase ? SiteContext.shared(host) : platformOrMarketing(host, snap);
        }
        if (host.equals("www." + base)) {
            return platformOrMarketing(host, snap);
        }
        if (!host.endsWith("." + base)) {
            return null;
        }
        final String label = host.substring(0, host.length() - base.length() - 1);
        final Organization.Id orgId = label.indexOf('.') < 0 ? snap.slugs().get(label) : null;
        return orgId == null ? SiteContext.unknown(host) : SiteContext.org(orgId, label, host);
    }

    /**
     * The product's own hosts: the platform organization's site once a site admin has given an org the
     * {@code www} slug (its settings, editors and trail are then a plain org's), else the placeholder
     * MARKETING site.
     */
    private static SiteContext platformOrMarketing(final String host, final Snapshot snap) {
        final Organization.Id platform = snap.slugs().get(Organization.PLATFORM_SLUG);
        return platform == null ? SiteContext.marketing(host)
                : SiteContext.org(platform, Organization.PLATFORM_SLUG, host);
    }

    private static String normalize(final String rawHost) {
        final String lower = rawHost.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }

    /**
     * The snapshot to answer from. Built inline only when nothing real is held yet (a cold start, or a failed
     * first build once its retry time comes); merely old, it is answered from while a background rebuild runs.
     */
    private Snapshot current() {
        final Snapshot snap = snapshot;
        final long now = clock.get();
        if (snap == null || snap.owed() && now >= snap.staleAt()) {
            return rebuild(false);
        }
        if (now >= snap.staleAt() && refreshing.compareAndSet(false, true)) {
            startRefresh();
        }
        return snap;
    }

    private void startRefresh() {
        boolean started = false;
        try {
            spawner.accept(this::refreshInBackground);
            started = true;
        } catch (final RuntimeException ex) {
            log.warn("SiteIndex could not start a background rebuild; serving the current snapshot", ex);
        } finally {
            if (!started) {
                // Never leave the guard set with nothing running (an Error included): the next stale resolve
                // must be able to try again.
                refreshing.set(false);
            }
        }
    }

    private void refreshInBackground() {
        try {
            rebuild(false);
        } finally {
            refreshing.set(false);
        }
    }

    /** The production spawner: a background thread, under the system's identity (nobody asked for it). */
    private static void spawn(final Runnable task) {
        TripThreads.startAs(AuditActor.system(), task);
    }

    /**
     * Synchronized rebuild, for the inline and background paths alike: the loaders read the already-warm org
     * and config caches, so a rebuild costs one cache read. A FAILED rebuild keeps serving the previous snapshot
     * (or an empty one on a cold start) and retries soon -- an org subdomain answering UNKNOWN for a few seconds
     * beats a request-path 500. A failure that leaves a refresh unhonored (cold, or forced) stays owed, so its
     * retry is inline too; a failed timed rebuild retries in the background.
     */
    private synchronized Snapshot rebuild(final boolean force) {
        final Snapshot snap = snapshot;
        if (!force && snap != null && clock.get() < snap.staleAt()) {
            // Another resolve won the race and already rebuilt; forced refreshes (an org was just saved)
            // never take this exit -- a fresh-LOOKING snapshot is exactly what they exist to replace.
            return snap;
        }
        final String base = baseDomain(snap);
        try {
            final Map<String, Organization.Id> slugs = new HashMap<>();
            final Map<String, OrgSite> customHosts = new HashMap<>();
            for (final Organization org : orgLoader.get()) {
                final String slug = org.getSlug();
                if (slug != null && !slug.isBlank()) {
                    final String label = slug.trim().toLowerCase(Locale.ROOT);
                    slugs.put(label, org.getId());
                    addCustomHosts(customHosts, org, label);
                }
            }
            final Snapshot fresh = new Snapshot(Map.copyOf(slugs), Map.copyOf(customHosts), base,
                    clock.get() + REFRESH_INTERVAL.toMillis(), false);
            snapshot = fresh;
            return fresh;
        } catch (final RuntimeException ex) {
            log.warn("SiteIndex rebuild failed; serving the previous snapshot", ex);
            // Keep the base either way: with it, an unresolvable org label answers UNKNOWN (a cheap 404)
            // rather than falling through to SHARED and rendering the wrong tenant's site.
            final boolean owed = snap == null || snap.owed() || force;
            final Snapshot fallback = new Snapshot((snap != null) ? snap.slugs() : Map.of(),
                    (snap != null) ? snap.customHosts() : Map.of(), base, clock.get() + FAILURE_RETRY.toMillis(),
                    owed);
            snapshot = fallback;
            return fallback;
        }
    }

    /**
     * Maps an org's custom domain and its {@code www.} form. Only an org WITH a slug serves one (the domain is a
     * second address of its site, never a site of its own), and a domain normalized to nothing is skipped -- the
     * writer validates, but a hand-edited row must not take the index down.
     */
    private static void addCustomHosts(final Map<String, OrgSite> customHosts, final Organization org,
            final String slug) {
        final String domain = CustomDomains.normalize(org.getCustomDomain());
        if (domain == null) {
            return;
        }
        for (final String host : CustomDomains.hostsOf(domain)) {
            customHosts.put(host, new OrgSite(org.getId(), slug));
        }
    }

    /** The configured base domain; settings reads fall back to the shipped default rather than throwing. */
    private String baseDomain(final Snapshot previous) {
        try {
            final String base = baseDomainSupplier.get();
            return normalize(base == null ? "" : base);
        } catch (final RuntimeException ex) {
            log.warn("SiteIndex could not read the base-domain setting", ex);
            return previous == null ? "" : previous.baseDomain();
        }
    }

    /**
     * One build. {@code owed} marks a failure's stand-in that does not yet answer what was asked of it (a cold
     * start, or a {@link #refresh()}): its retry runs inline rather than in the background.
     */
    private record Snapshot(Map<String, Organization.Id> slugs, Map<String, OrgSite> customHosts,
            String baseDomain, long staleAt, boolean owed) {
    }

    /** What a custom host resolves to: the org and the slug its site is keyed by. */
    private record OrgSite(Organization.Id orgId, String slug) {
    }
}
