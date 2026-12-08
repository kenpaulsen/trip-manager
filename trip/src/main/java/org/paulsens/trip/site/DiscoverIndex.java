package org.paulsens.trip.site;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.IsoCountries;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.SystemAuthority;
import org.paulsens.trip.api.dto.DiscoverTripDto;
import org.paulsens.trip.api.dto.MediaItemDto;
import org.paulsens.trip.api.mapper.DiscoverTripMapper;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.security.Digests;
import org.paulsens.trip.util.TripThreads;

/**
 * Everything Discover may list (medjugorje#155), already in its public shape: an in-JVM snapshot of the trips
 * that pass {@link ListingScope#discoverable} (the upcoming list) or {@link ListingScope#discoverableEnded} (the
 * past list, {@code when=past}, 2026-11-19), each mapped ONCE to its {@link DiscoverTripDto} and held with its
 * public album (the chat photos a public page shows, {@code DiscoverTripMapper.publicAlbum}), whose size is the
 * DTO's {@code photoCount}. The {@link SiteIndex} pattern, and for its reason: Discover is open to anyone on the
 * internet, so answering a request must cost a map lookup and a pass over a few dozen entries, never a table read
 * or a scan of its own.
 *
 * <p>What a rebuild costs, and when it runs: it reads the (already-cached) active trips, the {@link #ENDED_WINDOW}
 * most recently ended trips, and the organizations, each LISTED trip's registrations (the mapper's
 * open/full/closed phase) and cached album slot, and each listing organization's logo setting. A request that
 * finds the snapshot {@link #REFRESH_INTERVAL} old is answered from it at once and starts ONE background rebuild
 * (stale-while-revalidate, {@link TripThreads}, single-flight); the request after that rebuild sees its result.
 * The first request after {@link #invalidate} rebuilds INLINE whatever the snapshot's age, even with a background
 * rebuild in flight, and so does a cold start: an invalidation is after every trip or organization save,
 * chat-album write and media delete on this server, and taking a trip off Discover is a tenancy matter (a photo
 * hidden in the album must leave the public album on the next request, not a minute later). While people are
 * registering (a registration saves its trip) that is once per save, not once a minute. Not gated by
 * {@code RefreshPermits}: single-flight already bounds this index to one background rebuild.
 *
 * <p>Two things follow from holding only mapped entries. Search and filters see exactly what a response may
 * say and nothing else, so a word cannot find a trip by something Discover would not show. And a trip that is
 * not discoverable is simply absent: by id, in a list and in search it is the same miss as a trip that never
 * existed.
 *
 * <p><b>Staleness.</b> A trip or an organization saved on THIS server marks the snapshot stale at once
 * ({@link #invalidate}, called from {@code DAO.saveTrip}, {@code deleteTrip} and {@code saveOrganization}), so the
 * next request rebuilds. Another server learns of it at its next timed rebuild, so an organization that turns
 * Shared sites off, or a trip taken off its homepage, can stay listed elsewhere for up to the refresh interval
 * plus the entity cache's own lag ({@code docs/discover-tenancy-review.md}); with no request in between, the
 * first request after a quiet spell is still answered from the old snapshot while the background rebuild runs. The
 * rebuild is lazy, never done inside the save: saves run during startup seeding and on background threads, where
 * the beans the mapper needs do not exist. For the same reason a background rebuild's mapper and album source are
 * resolved on the REQUEST thread that starts it, exactly where an inline rebuild resolves them, and handed over:
 * that request pays the CDI lookups and the offered-tags setting read, and nothing else. The calls on those beans
 * (registrations, pictures, logos, albums) then run on the background thread, under the system identity; none of
 * them depends on the request's site, language or Faces context, so a background rebuild maps exactly as an inline one.
 */
@Slf4j
public final class DiscoverIndex {

    /** How old the snapshot may get before a request starts a background rebuild. */
    static final Duration REFRESH_INTERVAL = Duration.ofSeconds(60);
    /**
     * Past this age a snapshot is rebuilt inline, not behind the request. Between {@link #REFRESH_INTERVAL} and this,
     * a request is answered at once while one background rebuild runs; but the first request after a quiet spell
     * would otherwise be answered with what was listed before the spell, and on another server than the one that
     * saved it, a trip taken off Discover would still be listed there (docs/discover-tenancy-review.md).
     */
    static final Duration MAX_STALE = Duration.ofMinutes(5);
    /** Retry pace after a failed rebuild: quick enough to heal, slow enough not to hammer a down cache. */
    static final Duration FAILURE_RETRY = Duration.ofSeconds(5);
    /**
     * How many of the most recently ended trips (of every organization, listed or not) a rebuild reads for the
     * past list. A bound so a rebuild's cost does not grow with the years: an ended trip older than the newest
     * this many is not in the past list. Hundreds of trips end per year platform-wide at most today.
     */
    static final int ENDED_WINDOW = 300;

    private static final DiscoverIndex INSTANCE = new DiscoverIndex(DiscoverIndex::candidateTrips,
            () -> DAO.getInstance().getOrganizations(Cached.YES),
            DiscoverIndex::liveMapper, DiscoverTripMapper::liveAlbums, LocalDate::now, System::currentTimeMillis,
            DiscoverIndex::spawn);

    private final Supplier<List<Trip>> tripLoader;
    private final Supplier<List<Organization>> orgLoader;
    private final Supplier<BiFunction<Trip, Organization, DiscoverTripDto>> mappers;
    private final Supplier<Function<String, List<MediaItemDto>>> albums;
    private final Supplier<LocalDate> today;
    private final Supplier<Long> clock;
    private final Consumer<Runnable> spawner;
    /**
     * Bumped by every {@link #invalidate}. A snapshot carries the generation it was read at ({@link Held}), so one
     * that may predate a save is told apart from one that is merely old.
     */
    private final AtomicLong generation = new AtomicLong();
    /** Set while a background rebuild is scheduled or running: the single-flight guard. */
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Held held;

    /**
     * One listed trip: its public shape, plus what search and the orders need, worked out once per rebuild.
     * {@code countryLabels} are the English names of the trip's countries, side by side with its codes;
     * {@code countryKey} is what the country order sorts it by. {@code photos} is the trip's public album
     * ({@code trip.photoCount()} long) and {@code photosEtag} the fingerprint of what it says.
     */
    public record Entry(DiscoverTripDto trip, String haystack, List<String> countryLabels, String countryKey,
            YearMonth month, String titleKey, String orgKey, String etag, List<MediaItemDto> photos,
            String photosEtag) {

        /** An entry with no album: {@link #of(DiscoverTripDto, List)} with none. */
        static Entry of(final DiscoverTripDto trip) {
            return of(trip, List.of());
        }

        /**
         * Everything searchable and sortable is derived from the DTO alone, never from the {@code Trip} it was
         * mapped from: what a response cannot say, a search cannot match on. The album only sets the count.
         */
        static Entry of(final DiscoverTripDto mapped, final List<MediaItemDto> photos) {
            final DiscoverTripDto trip = mapped.withPhotoCount(photos.size());
            final List<String> labels = trip.countries().stream().map(Entry::englishNameOf).toList();
            final Locale own = localeOf(trip.language());
            final String haystack = DiscoverQuery.normalize(String.join(" ", text(trip.title()),
                    text(trip.destination()), String.join(" ", trip.countries()), String.join(" ", labels),
                    String.join(" ", trip.countries().stream().map(code -> countryLabelOf(code, own)).toList()),
                    String.join(" ", trip.countries().stream().flatMap(code -> aliasesOf(code).stream()).toList()),
                    text(trip.orgName()), String.join(" ", trip.tagLabels())));
            return new Entry(trip, haystack, labels, countryKeyOf(labels),
                    trip.startDate() == null ? null : YearMonth.from(trip.startDate()),
                    sortKey(trip.title()), sortKey(trip.orgName()), fingerprintOf(trip.toString()),
                    List.copyOf(photos), fingerprintOf(photos.toString()));
        }

        private static String text(final String value) {
            return value == null ? "" : value;
        }

        /** One line of normalized text: an order's key travels inside a cursor, whose parts a newline divides. */
        private static String sortKey(final String value) {
            return DiscoverQuery.normalize(value).replaceAll("\\s+", " ");
        }

        /**
         * What the country order sorts a trip by: the alphabetically FIRST of its countries' names, whatever
         * order the trip lists them in, so a trip to France and Portugal sits with France. Null for a trip that
         * names no country, which that order puts last.
         */
        private static String countryKeyOf(final List<String> labels) {
            return labels.stream().map(Entry::sortKey).min(String::compareTo).orElse(null);
        }

        /** The country's English name, as the trip editor's menu spells it; the code itself when it has none. */
        private static String englishNameOf(final String code) {
            final String name = IsoCountries.nameOf(code);
            return name.isBlank() ? code : name;
        }

        /** The country's name in another language: a Spanish trip to Peru is searched for as "Perú" too. */
        private static String countryLabelOf(final String code, final Locale in) {
            final String name = Locale.of("", code).getDisplayCountry(in);
            return name.isBlank() ? code : name;
        }

        /** The English names people type that the JDK does not spell ("Turkey"): search text, never shown. */
        private static List<String> aliasesOf(final String code) {
            return IsoCountries.aliasesOf(code);
        }

        /** The trip's own language, so a Spanish trip to Peru is also found as "Perú"; English when unknown. */
        private static Locale localeOf(final String language) {
            return Language.named(language).map(Language::getLocale).orElse(Locale.ENGLISH);
        }
    }

    /**
     * The snapshot being served, with the {@link #generation} its data was read at, and whether it is a failure's
     * stand-in that still owes a rebuild nothing else will start in time (a cold start, or an invalidation whose
     * rebuild failed): an owed snapshot's retry runs inline, any other's in the background.
     */
    private record Held(Snapshot snapshot, long generation, boolean owed) {
    }

    /** What a rebuild maps with: resolved once per rebuild, on the thread that asks for it. */
    private record Sources(BiFunction<Trip, Organization, DiscoverTripDto> mapper,
            Function<String, List<MediaItemDto>> album) {
    }

    /**
     * The listed trips at one moment, in no particular order: {@code upcoming} the ones not ended, {@code ended}
     * the ones listed but for having ended, and {@code byId} both. {@code fingerprint} changes exactly when what
     * they would say changes, so an unchanged rebuild keeps every {@code ETag} it has handed out.
     */
    public record Snapshot(List<Entry> upcoming, List<Entry> ended, Map<String, Entry> byId, String fingerprint,
            long staleAt) {

        /** The upcoming list, or with {@code past} the ended one. */
        public List<Entry> list(final boolean past) {
            return past ? ended : upcoming;
        }

        /**
         * The listed trip with this id, upcoming or ended; empty for an unlisted trip and for one that does not
         * exist, alike.
         */
        public Optional<Entry> find(final String id) {
            return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
        }
    }

    /** The application-wide index; construction stores only suppliers, so class load touches no data. */
    public static DiscoverIndex getInstance() {
        return INSTANCE;
    }

    /**
     * An index over explicit sources, apart from the application's own: the test seam. A factory rather than a
     * visible constructor, so the class keeps one way in for production ({@link #getInstance}).
     */
    static DiscoverIndex over(final Supplier<List<Trip>> tripLoader, final Supplier<List<Organization>> orgLoader,
            final Supplier<BiFunction<Trip, Organization, DiscoverTripDto>> mappers, final Supplier<LocalDate> today,
            final Supplier<Long> clock) {
        return over(tripLoader, orgLoader, mappers, () -> DiscoverIndex::noAlbum, today, clock);
    }

    /** {@link #over} with an album source of the test's own. */
    static DiscoverIndex over(final Supplier<List<Trip>> tripLoader, final Supplier<List<Organization>> orgLoader,
            final Supplier<BiFunction<Trip, Organization, DiscoverTripDto>> mappers,
            final Supplier<Function<String, List<MediaItemDto>>> albums, final Supplier<LocalDate> today,
            final Supplier<Long> clock) {
        return over(tripLoader, orgLoader, mappers, albums, today, clock, DiscoverIndex::spawn);
    }

    /**
     * {@link #over} with a spawner of the test's own: it is handed each background rebuild, so a test can hold
     * one back and run it when it chooses.
     */
    static DiscoverIndex over(final Supplier<List<Trip>> tripLoader, final Supplier<List<Organization>> orgLoader,
            final Supplier<BiFunction<Trip, Organization, DiscoverTripDto>> mappers,
            final Supplier<Function<String, List<MediaItemDto>>> albums, final Supplier<LocalDate> today,
            final Supplier<Long> clock, final Consumer<Runnable> spawner) {
        return new DiscoverIndex(tripLoader, orgLoader, mappers, albums, today, clock, spawner);
    }

    private DiscoverIndex(final Supplier<List<Trip>> tripLoader, final Supplier<List<Organization>> orgLoader,
            final Supplier<BiFunction<Trip, Organization, DiscoverTripDto>> mappers,
            final Supplier<Function<String, List<MediaItemDto>>> albums, final Supplier<LocalDate> today,
            final Supplier<Long> clock, final Consumer<Runnable> spawner) {
        this.tripLoader = tripLoader;
        this.orgLoader = orgLoader;
        this.mappers = mappers;
        this.albums = albums;
        this.today = today;
        this.clock = clock;
        this.spawner = spawner;
    }

    /**
     * The current snapshot. Rebuilt first (inline) on a cold start, after an {@link #invalidate}, and when an owed
     * retry is due; merely old, it is returned as it is while one background rebuild runs. Never throws and never
     * returns null.
     */
    public Snapshot current() {
        final Held served = held;
        // The invalidation check comes before the single-flight one: a background rebuild in flight may have read
        // before the save, so it must never stand in for the inline rebuild an invalidation is owed.
        if (served == null || served.generation() != generation.get() || served.owed() && isOld(served)
                || isTooOld(served)) {
            return rebuild(this::sources);
        }
        if (isOld(served) && refreshing.compareAndSet(false, true)) {
            startRefresh();
        }
        return served.snapshot();
    }

    /**
     * Marks the snapshot stale: the next request rebuilds it, inline. Cheap and safe from anywhere (a save during
     * startup seeding, a background thread): it reads nothing and builds nothing.
     */
    public void invalidate() {
        generation.incrementAndGet();
    }

    private boolean isOld(final Held candidate) {
        return clock.get() >= candidate.snapshot().staleAt();
    }

    /** Older than {@link #MAX_STALE}: {@code staleAt} is the build time plus {@link #REFRESH_INTERVAL}. */
    private boolean isTooOld(final Held candidate) {
        return clock.get() >= candidate.snapshot().staleAt() - REFRESH_INTERVAL.toMillis() + MAX_STALE.toMillis();
    }

    /** Fresh: read at the current generation and not yet old, so there is nothing to rebuild. */
    private boolean isFresh(final Held candidate) {
        return candidate != null && candidate.generation() == generation.get() && !isOld(candidate);
    }

    private Sources sources() {
        return new Sources(mappers.get(), albums.get());
    }

    /**
     * Starts the background rebuild, its sources resolved HERE, on the request thread: the live ones are CDI
     * lookups, made where an inline rebuild has always made them (and a test's static mock of them is confined to
     * its own thread). A failure to resolve or to spawn releases the guard and is paced like a failed rebuild.
     */
    private void startRefresh() {
        boolean started = false;
        try {
            final Sources sources = sources();
            spawner.accept(() -> refreshInBackground(sources));
            started = true;
        } catch (final RuntimeException ex) {
            refreshNotStarted(ex);
        } finally {
            if (!started) {
                refreshing.set(false);  // never left set with nothing running, whatever was thrown
            }
        }
    }

    private void refreshInBackground(final Sources sources) {
        try {
            rebuild(() -> sources);
        } finally {
            refreshing.set(false);
        }
    }

    /** The production spawner: a background thread, under the system's identity (nobody asked for it). */
    private static void spawn(final Runnable task) {
        TripThreads.startAs(AuditActor.system(), task);
    }

    private static BiFunction<Trip, Organization, DiscoverTripDto> liveMapper() {
        return DiscoverTripMapper.live()::map;
    }

    private static List<MediaItemDto> noAlbum(final String tripId) {
        return List.of();
    }

    /**
     * Every trip either list could hold: the active ones (ending today or later) and the {@link #ENDED_WINDOW}
     * most recently ended. Which of them are listed is {@link ListingScope}'s call, made per trip below.
     */
    private static List<Trip> candidateTrips() {
        final LocalDateTime today = LocalDate.now().atStartOfDay();
        // Every organization, under Discover's own authority (docs/discover-tenancy-review.md): the one listing
        // that crosses organizations on purpose, and ListingScope.discoverable decides per trip below. Two range
        // reads per organization, each exact.
        final OrgSet everyOrg = OrgSet.all(SystemAuthority.discover());
        final List<Trip> trips = new ArrayList<>(DAO.getInstance().listTrips(everyOrg, TripWindow.active(today),
                Cached.YES));
        trips.addAll(DAO.getInstance().listTrips(everyOrg, TripWindow.inactive(today, ENDED_WINDOW), Cached.YES));
        return trips;
    }

    /**
     * Synchronized rebuild, for the inline and background paths alike, so the two never interleave and a
     * background rebuild that waited for the lock re-checks before reading: it can never publish over a newer
     * inline one. Concurrent inline requests wait for the one in flight. A FAILED rebuild keeps serving the
     * previous snapshot (an empty one on a cold start) and retries soon: a list a minute old beats a 500 on a
     * public endpoint. One trip that cannot be mapped is left out and logged; it never costs the others.
     */
    private synchronized Snapshot rebuild(final Supplier<Sources> sources) {
        final Held prev = held;
        if (isFresh(prev)) {
            return prev.snapshot();     // another request won the race and already rebuilt
        }
        final long builtFrom = generation.get();
        try {
            final Listed listed = listedEntries(sources.get());
            final Map<String, Entry> byId = new HashMap<>();
            listed.upcoming().forEach(entry -> byId.put(entry.trip().id(), entry));
            listed.ended().forEach(entry -> byId.put(entry.trip().id(), entry));
            final Snapshot fresh = new Snapshot(List.copyOf(listed.upcoming()), List.copyOf(listed.ended()),
                    Map.copyOf(byId), fingerprintOf(byId.values().stream().map(Entry::etag).sorted().toList()
                            .toString()),
                    clock.get() + REFRESH_INTERVAL.toMillis());
            // Published with the generation it was READ at: a save that landed while this was reading (and may
            // not be in what was read) leaves the generations apart, so the next request rebuilds inline rather
            // than serving this for a whole interval.
            held = new Held(fresh, builtFrom, false);
            return fresh;
        } catch (final RuntimeException ex) {
            log.warn("Discover index rebuild failed; serving the previous snapshot", ex);
            return failed(prev, builtFrom).snapshot();
        }
    }

    /** A background rebuild that could not even start: served on, retried at the failure pace. */
    private synchronized void refreshNotStarted(final RuntimeException ex) {
        log.warn("Discover index could not start a background rebuild; serving the previous snapshot", ex);
        final Held prev = held;
        if (prev != null && !isFresh(prev)) {
            failed(prev, prev.generation());
        }
    }

    /**
     * Publishes a failure's stand-in: the previous lists (empty on a cold start), retried after
     * {@link #FAILURE_RETRY}. It stays owed (an inline retry) when what it holds does not answer what was asked:
     * nothing was ever built, it was already owed, or it predates the generation this attempt read at. Only
     * called under the lock.
     */
    private Held failed(final Held prev, final long builtFrom) {
        final Snapshot snap = prev == null ? null : prev.snapshot();
        final Snapshot fallback = new Snapshot(snap != null ? snap.upcoming() : List.of(),
                snap != null ? snap.ended() : List.of(), snap != null ? snap.byId() : Map.of(),
                snap != null ? snap.fingerprint() : "",
                clock.get() + FAILURE_RETRY.toMillis());
        final boolean owed = prev == null || prev.owed() || prev.generation() != builtFrom;
        final Held next = new Held(fallback, builtFrom, owed);
        held = next;
        return next;
    }

    /** One rebuild's two lists. */
    private record Listed(List<Entry> upcoming, List<Entry> ended) {
    }

    private Listed listedEntries(final Sources sources) {
        final Map<String, Organization> orgsById = new HashMap<>();
        for (final Organization org : orgLoader.get()) {
            orgsById.put(org.getId().getValue(), org);
        }
        final LocalDate day = today.get();
        final BiFunction<Trip, Organization, DiscoverTripDto> mapper = sources.mapper();
        final Function<String, List<MediaItemDto>> album = sources.album();
        final Listed listed = new Listed(new ArrayList<>(), new ArrayList<>());
        final Set<String> seen = new HashSet<>();
        for (final Trip trip : tripLoader.get()) {
            if (trip == null || !seen.add(trip.getId())) {
                continue;   // the active and ended reads may overlap at the day's edge: one entry per trip
            }
            final Optional<Organization> owner = Optional.ofNullable(orgsById.get(trip.getOrgId()));
            if (ListingScope.discoverable(trip, owner, day)) {
                addMapped(listed.upcoming(), trip, owner.get(), mapper, album);
            } else if (ListingScope.discoverableEnded(trip, owner, day)) {
                addMapped(listed.ended(), trip, owner.get(), mapper, album);
            }
        }
        return listed;
    }

    private static void addMapped(final List<Entry> entries, final Trip trip, final Organization owner,
            final BiFunction<Trip, Organization, DiscoverTripDto> mapper,
            final Function<String, List<MediaItemDto>> album) {
        try {
            entries.add(Entry.of(mapper.apply(trip, owner), albumOf(trip, album)));
        } catch (final RuntimeException ex) {
            log.warn("Discover could not map trip {}; it is left out of this snapshot", trip.getId(), ex);
        }
    }

    /** The trip's public album; one that cannot be read is an empty album, never a reason to drop the trip. */
    private static List<MediaItemDto> albumOf(final Trip trip, final Function<String, List<MediaItemDto>> album) {
        try {
            final List<MediaItemDto> photos = album.apply(trip.getId());
            return photos == null ? List.of() : photos;
        } catch (final RuntimeException ex) {
            log.warn("Discover could not read the album of trip {}; it is listed with none", trip.getId(), ex);
            return List.of();
        }
    }

    /** A short, stable digest of some text: the part of an {@code ETag} that follows what a response says. */
    static String fingerprintOf(final String text) {
        return HexFormat.of().formatHex(Digests.sha256(text), 0, 8);
    }
}
