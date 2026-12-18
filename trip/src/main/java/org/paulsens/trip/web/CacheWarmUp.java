package org.paulsens.trip.web;

import java.util.List;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.util.TripThreads;

/**
 * Fills the whole-table caches once at startup, in the background, so the first requests after a deploy find them
 * warm ({@code docs/caching.md}, "Cold loads"). Two layers go cold differently. Valkey usually survives a deploy, but
 * not a cache clear or a new cache, and then a read of any partition of a {@code PartitionScanCache} scans the whole
 * table (the trip index's health question builds it the same way). This JVM's near cache is ALWAYS empty at
 * startup, so the reads are {@link Cached#YES}: each one also leaves its hash in the heap, where the first page
 * finds it. Content warms only its Valkey scan: its pages read a partition per section, and those are many.
 *
 * <p>Production only. Local mode fills its caches by write-through and never rebuilds, so there is nothing to warm.
 * Under {@link AuditActor#system()} on a background thread ({@link TripThreads#startAs}), and it never throws: a
 * read that fails is logged and left for the first request, which loads it as it always did. A request that arrives
 * while a load runs waits for that load ({@code cache/ColdLoad}), so warming and serving never scan twice.
 */
@Slf4j
final class CacheWarmUp {

    /** One cache to warm: its name for the log, and the read that fills it. */
    record Read(String name, Supplier<?> read) {
    }

    /** What startup warms, roughly in the order a first page needs them. */
    static List<Read> reads() {
        return List.of(
                new Read("config", () -> DAO.getInstance().getAllConfig(Cached.YES)),
                new Read("organizations", () -> DAO.getInstance().getOrganizations(Cached.YES)),
                new Read("privileges", () -> DAO.getInstance().getGlobalPrivileges(Cached.YES)),
                new Read("trip lists", () -> DAO.getInstance().tripListsReady()),
                // Any section: the read that finds the content cache cold scans the whole table.
                new Read("content", () -> DAO.getInstance().getContentForSection(OrgPageBootstrap.HOME_PAGE,
                        Cached.YES)),
                new Read("templates", () -> DAO.getInstance().getAllTemplates(Cached.YES)),
                // The library album only (the trip page's look reads it): each trip's album loads on its own.
                new Read("media library", () -> DAO.getInstance().getLibraryMedia(Cached.YES)),
                new Read("mail problems", () -> DAO.getInstance().getMailProblems(Cached.YES)));
    }

    private CacheWarmUp() {
    }

    /** Starts the warm-up in the background when this is a deployment; answers the thread, or null in local mode. */
    static Thread startUnlessLocal(final boolean local, final List<Read> reads) {
        return local ? null : TripThreads.startAs(AuditActor.system(), () -> warm(reads));
    }

    /** Runs every read, each on its own failure; answers how many succeeded. */
    static int warm(final List<Read> reads) {
        final long start = System.nanoTime();
        int warmed = 0;
        for (final Read read : reads) {
            warmed += warmOne(read) ? 1 : 0;
        }
        log.info("Cache warm-up: {} of {} caches in {} ms", warmed, reads.size(),
                (System.nanoTime() - start) / 1_000_000);
        return warmed;
    }

    private static boolean warmOne(final Read read) {
        try {
            read.read().get();
            return true;
        } catch (final RuntimeException ex) {
            log.warn("Cache warm-up of {} failed; the first request loads it", read.name(), ex);
            return false;
        }
    }
}
