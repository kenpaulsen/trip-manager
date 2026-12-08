package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.CacheSupport;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.PointCache;
import org.paulsens.trip.cache.TripIndex;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * Trips are point entries: {@link #getTrip(String)} is a point read (cached). Lists are served PER ORGANIZATION by
 * {@link TripIndex} (a date-scored sorted set plus a person&rarr;trip set for each org), so there is no whole-table
 * scan on the request path and no list that is not named by its organizations.
 *
 * <p>Two rules hold on every save, whoever the writer (owner, 2026-12-01): a trip belongs to an organization, and
 * a person on its roster is a member of that organization ({@code org_members}). The roster-adding paths make the
 * person a member first; a save that would put a non-member on the roster is refused.
 */
@Slf4j
public class TripDAO {
    private static final String ID = "id";
    private static final String CONTENT = "content";
    /** Package-visible so {@link InMemoryPersistence} can register the table for local mode. */
    static final String TRIP_TABLE = "trips";
    /**
     * Display order for resolved trip lists (matches the pre-index whole-table cache ordering). A stored trip
     * may lack a start date, and sorts LAST rather than throwing: one undated row otherwise failed every list
     * that sorts (the recent trips a member removal walks, among others).
     */
    private static final Comparator<Trip> TRIP_ORDER = Comparator
            .comparing(Trip::getStartDate, Comparator.nullsLast(Comparator.<LocalDateTime>naturalOrder()))
            .thenComparing(Trip::getId);
    /** Trips with no end date sort as "ongoing" (always active, never inactive) rather than crashing date math. */
    private static final long NO_END_DATE = Long.MAX_VALUE / 2;

    private final ObjectMapper mapper;
    private final JsonRows rows;
    private final Persistence persistence;
    private final TripEventDAO tripEventDao;
    private final CacheClient cacheClient;
    private final PointCache<Trip> cache;
    private final TripIndex index;
    /** Whether a person is a member of an org: {@code org_members}, the membership source of truth. */
    private final BiPredicate<String, Person.Id> isMember;

    protected TripDAO(
            final ObjectMapper mapper,
            final Persistence persistence,
            final TripEventDAO tripEventDao,
            final BiPredicate<String, Person.Id> isMember) {
        this(mapper, persistence, tripEventDao, new InMemoryCacheClient(), isMember);
    }

    protected TripDAO(
            final ObjectMapper mapper,
            final Persistence persistence,
            final TripEventDAO tripEventDao,
            final CacheClient cacheClient,
            final BiPredicate<String, Person.Id> isMember) {
        this.mapper = mapper;
        this.isMember = isMember;
        this.rows = new JsonRows(mapper);
        this.persistence = persistence;
        this.tripEventDao = tripEventDao;
        this.cacheClient = cacheClient;
        this.cache = PointCache.<Trip>builder()
                .cache(cacheClient)
                .keyPrefix(CacheKeys.TRIP_PREFIX)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .cacheMisses(true)
                .serializer(value -> rows.toJson(value))
                .deserializer(json -> rows.parse(Trip.class, json))
                .build();
        this.index = TripIndex.builder()
                .cache(cacheClient)
                .softRevalidate(CacheSupport.softRevalidateEnabled(cacheClient))
                .loader(this::loadAllEntries)
                .build();
    }

    /**
     * Saves the trip and its events. Refused (false, logged) for a trip with no organization, and for one whose
     * roster would gain a person who is not a member of the trip's organization: every person this save adds, or
     * the whole roster when the trip moves to another organization. A roster entry that was already there is not
     * re-judged, so taking someone OFF a trip never fails on another traveler.
     */
    protected Boolean saveTrip(final Trip trip) throws IOException {
        if (trip.getOrgId() == null || trip.getOrgId().isBlank()) {
            log.error("Refused to save trip {}: it has no organization", trip.getId());
            return false;
        }
        final Map<String, AttributeValue> map = new HashMap<>();
        map.put(ID, persistence.toStrAttr(trip.getId()));
        map.put(CONTENT, persistence.toStrAttr(mapper.writeValueAsString(trip)));
        // NOTE: trip + events are N independent putItems -- not atomic. Consciously unchanged by the cache port.
        try {
            // The stored version first: the index diffs the roster against it (and sees a move in its org), and
            // the roster rule judges only what this save adds.
            final Trip prev = getTrip(trip.getId()).orElse(null);
            final List<Person.Id> outsiders = nonMembersAdded(prev, trip);
            if (!outsiders.isEmpty()) {
                log.error("Refused to save trip {}: {} on its roster not a member of organization {}",
                        trip.getId(), outsiders.size() == 1 ? "1 person is" : outsiders.size() + " people are",
                        trip.getOrgId());
                return false;
            }
            final boolean savedEvents = tripEventDao.saveAllTripEvents(trip);
            return putTripItem(map, prev, trip) && savedEvents;
        } catch (final RuntimeException ex) {
            return logSaveTripFailure(ex);
        }
    }

    /** The people this save puts on the roster (all of them on a move) who are not members of the trip's org. */
    private List<Person.Id> nonMembersAdded(final Trip prev, final Trip trip) {
        final Set<Person.Id> judged = new LinkedHashSet<>(trip.getPeople());
        if (prev != null && Objects.equals(prev.getOrgId(), trip.getOrgId())) {
            judged.removeAll(prev.getPeople());
        }
        return judged.stream()
                .filter(Objects::nonNull)
                .filter(person -> !isMember.test(trip.getOrgId(), person))
                .toList();
    }

    private boolean putTripItem(
            final Map<String, AttributeValue> map, final Trip prev, final Trip trip) {
        final boolean saved = persistence.putItem(b -> b.tableName(TRIP_TABLE).item(map))
                .sdkHttpResponse().isSuccessful();
        return saved && updateCaches(prev, trip);
    }

    private Boolean logSaveTripFailure(final Throwable ex) {
        log.error("Failed to save trip!", ex);
        return false;
    }

    protected Optional<Trip> getTrip(final String id) {
        // Blank check: DynamoDB rejects empty-string key values (400), and pages pass "" when a `trip` query
        // parameter is present but empty.
        if ((id == null) || id.isEmpty()) {
            return Optional.empty();
        }
        return cache.get(id, this::loadTripById);
    }

    /**
     * The window's trips of these organizations: recent and active in display order, inactive newest first. Each
     * org's window is exact, so the list never depends on the rest of the site.
     */
    protected List<Trip> listTrips(final Collection<String> orgIds, final TripWindow window) {
        final List<String> ids = switch (window.kind()) {
            case RECENT -> index.allTripIds(orgIds, window.limit());
            case ACTIVE -> index.activeTripIds(orgIds, toEpochMillis(window.cutoff()), 0);
            case INACTIVE -> index.inactiveTripIds(orgIds, toEpochMillis(window.cutoff()), window.limit());
        };
        return resolveTrips(ids, orgIds, window.kind() != TripWindow.Kind.INACTIVE);
    }

    /** Whether the trip lists are loaded, rebuilding them once if not ({@link TripIndex#ensureLoaded}). */
    protected boolean tripListsReady() {
        return index.ensureLoaded();
    }

    /** These organizations' trips whose roster holds {@code person}, in display order. */
    protected List<Trip> listTripsForPerson(final Collection<String> orgIds, final Person.Id person) {
        if (person == null) {
            return List.of();
        }
        return resolveTrips(index.tripIdsForUser(orgIds, person.getValue()), orgIds, true);
    }

    /**
     * Hard-deletes the trip row and drops it from the point cache and both index sorted sets. Takes the Trip
     * rather than an id so the index can be handed the same membership entry a save would diff against. The
     * caller (the delete cascade) removes the trip's dependent rows FIRST -- notably trip events, which are
     * unreachable once this row is gone.
     */
    protected Boolean deleteTrip(final Trip trip) {
        final Map<String, AttributeValue> key = Map.of(ID, AttributeValue.builder().s(trip.getId()).build());
        final boolean deleted = persistence.deleteItem(b -> b.tableName(TRIP_TABLE).key(key))
                .sdkHttpResponse().isSuccessful();
        cache.remove(trip.getId());
        return index.update(entryOf(trip), null, true) && deleted;
    }

    public void clearCache() {
        cacheClient.clearNamespace(CacheKeys.TRIP_PREFIX);
        index.invalidate();
    }

    private boolean updateCaches(final Trip prev, final Trip trip) {
        final TripIndex.Entry prevEntry = (prev == null) ? null : entryOf(prev);
        cache.put(trip.getId(), trip);
        return index.update(prevEntry, entryOf(trip), false);
    }

    /**
     * Sequential point reads: each is a cache hit in the common case, and page renders that need many trips resolve
     * them from one request thread. A trip whose stored organization is not one of {@code orgIds} is dropped: an
     * index entry can trail a direct database edit that moved the trip, and the boundary must hold even then.
     */
    private List<Trip> resolveTrips(final List<String> ids, final Collection<String> orgIds,
            final boolean displayOrder) {
        final List<Trip> trips = new ArrayList<>();
        for (final String id : ids) {
            cache.get(id, this::loadTripById)
                    .filter(trip -> trip.getOrgId() != null && orgIds.contains(trip.getOrgId()))
                    .ifPresent(trips::add);
        }
        if (displayOrder) {
            trips.sort(TRIP_ORDER);
        }
        return trips;
    }

    private Trip loadTripById(final String id) {
        final Map<String, AttributeValue> key = Map.of(ID, AttributeValue.builder().s(id).build());
        return rows.get(persistence, TRIP_TABLE, key, Trip.class);
    }

    /**
     * Every trip's index entry, from a STRONGLY consistent scan (docs/caching.md): a rebuild removes what its scan
     * does not return, so a trip saved just before an eventually consistent scan could vanish from its org's lists.
     */
    private List<TripIndex.Entry> loadAllEntries() {
        return rows.scanAll(persistence, TRIP_TABLE, Trip.class).stream()
                .map(TripDAO::entryOf)
                .toList();
    }

    private static TripIndex.Entry entryOf(final Trip trip) {
        final Set<String> userIds = trip.getPeople().stream().map(Person.Id::getValue).collect(Collectors.toSet());
        return new TripIndex.Entry(trip.getId(), trip.getOrgId(), toEpochMillis(trip.getEndDate()), userIds);
    }

    private static long toEpochMillis(final LocalDateTime dateTime) {
        return (dateTime == null) ? NO_END_DATE : dateTime.toInstant(ZoneOffset.UTC).toEpochMilli();
    }
}
