package org.paulsens.trip.dynamo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class TripDAOTest {
    private static final String ORG = "org-one";
    private static final String OTHER_ORG = "org-two";
    private static final Set<String> ONE = Set.of(ORG);

    private TripDAO dao;
    private TripEventDAO tripEventDao;
    /** The membership seam's rows: "orgId|personId". */
    private Set<String> members;

    @BeforeMethod
    public void setup() {
        final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        final Persistence persistence = DynamoLocal.persistence();
        tripEventDao = new TripEventDAO(mapper, persistence);
        members = new HashSet<>();
        dao = new TripDAO(mapper, persistence, tripEventDao,
                (orgId, personId) -> members.contains(orgId + "|" + personId.getValue()));
    }

    /** A trip of {@link #ORG}, the org every list here reads. */
    private static Trip.TripBuilder trip(final String title) {
        return Trip.builder().orgId(ORG).title(title);
    }

    private Person.Id member(final String orgId) {
        final Person.Id id = Person.Id.newInstance();
        members.add(orgId + "|" + id.getValue());
        return id;
    }

    private List<Trip> recent() {
        return dao.listTrips(ONE, TripWindow.recent(100));
    }

    @Test
    public void saveAndRetrieveTrip() throws IOException {
        final Trip trip = trip("Test Trip")
                .description("A test trip")
                .startDate(LocalDateTime.now().plusDays(10))
                .endDate(LocalDateTime.now().plusDays(20))
                .build();
        assertTrue(dao.saveTrip(trip));
        assertEquals(dao.getTrip(trip.getId()), Optional.of(trip));
    }

    @Test
    public void getTripWithNullIdReturnsEmpty() {
        assertEquals(dao.getTrip(null), Optional.empty());
    }

    @Test
    public void getTripWithEmptyIdReturnsEmpty() {
        // An empty `trip` query parameter reaches the DAO as "" — DynamoDB 400s on an empty key value
        assertEquals(dao.getTrip(""), Optional.empty());
    }

    @Test
    public void allTripsEmptyInitially() {
        assertTrue(recent().isEmpty());
    }

    @Test
    public void getRecentTripsReturnsSortedByStartDate() throws IOException {
        dao.saveTrip(trip("Later").startDate(LocalDateTime.now().plusDays(30)).build());
        dao.saveTrip(trip("Earlier").startDate(LocalDateTime.now().plusDays(5)).build());
        dao.saveTrip(trip("Middle").startDate(LocalDateTime.now().plusDays(15)).build());
        final List<Trip> trips = recent();
        assertEquals(trips.size(), 3);
        assertEquals(trips.get(0).getTitle(), "Earlier");
        assertEquals(trips.get(1).getTitle(), "Middle");
        assertEquals(trips.get(2).getTitle(), "Later");
    }

    /** A stored trip may lack a start date: it lists last, and the lists that sort do not throw over it. */
    @Test
    public void anUndatedTripSortsLastInsteadOfFailingTheList() throws IOException {
        final Trip undated = trip("Undated").build();
        undated.setStartDate(null);
        dao.saveTrip(undated);
        dao.saveTrip(trip("Dated").startDate(LocalDateTime.now().plusDays(400)).build());
        final List<Trip> trips = recent();
        assertEquals(trips.stream().map(Trip::getTitle).toList(), List.of("Dated", "Undated"));
    }

    /**
     * The same undated row in the ACTIVE list (a trip with no end date is always active): the per-organization
     * ledger walks it for every Balance page, and the list's sort used to throw over it.
     */
    @Test
    public void anUndatedTripDoesNotFailTheActiveTrips() throws IOException {
        final Trip undated = trip("Undated and open-ended").build();
        undated.setStartDate(null);
        undated.setEndDate(null);
        dao.saveTrip(undated);
        dao.saveTrip(trip("Dated").startDate(LocalDateTime.now().plusDays(400))
                .endDate(LocalDateTime.now().plusDays(410)).build());
        final List<Trip> trips = dao.listTrips(ONE, TripWindow.active(LocalDateTime.now()));
        assertEquals(trips.stream().map(Trip::getTitle).toList(), List.of("Dated", "Undated and open-ended"));
    }

    @Test
    public void saveTripIsIdempotent() throws IOException {
        final Trip trip = trip("Idempotent").build();
        dao.saveTrip(trip);
        dao.saveTrip(trip);
        assertEquals(recent().size(), 1);
    }

    @Test
    public void saveTripAlsoSavesTripEvents() throws IOException {
        final TripEvent te = new TripEvent(UUID.randomUUID().toString(), TripEvent.Type.FLIGHT,
                "Test Flight", "notes", LocalDateTime.now(), null, null, null);
        final Trip trip = trip("With Events").tripEvents(List.of(te)).build();
        dao.saveTrip(trip);
        assertEquals(tripEventDao.getTripEvent(te.getId()), te);
    }

    @Test
    public void clearCacheWorks() throws IOException {
        dao.saveTrip(trip("Cache Test").build());
        assertEquals(recent().size(), 1);
        dao.clearCache();
        assertEquals(recent().size(), 0);
    }

    @Test
    public void activeAndInactiveSplitByEndDate() throws IOException {
        final Trip active = trip("Upcoming")
                .startDate(LocalDateTime.now().plusDays(10)).endDate(LocalDateTime.now().plusDays(20)).build();
        final Trip past = trip("Finished")
                .startDate(LocalDateTime.now().minusDays(30)).endDate(LocalDateTime.now().minusDays(20)).build();
        dao.saveTrip(active);
        dao.saveTrip(past);
        final LocalDateTime cutoff = LocalDateTime.now();
        final List<Trip> activeTrips = dao.listTrips(ONE, TripWindow.active(cutoff));
        assertEquals(activeTrips.size(), 1);
        assertEquals(activeTrips.get(0).getTitle(), "Upcoming");
        final List<Trip> inactiveTrips = dao.listTrips(ONE, TripWindow.inactive(cutoff, 0));
        assertEquals(inactiveTrips.size(), 1);
        assertEquals(inactiveTrips.get(0).getTitle(), "Finished");
    }

    @Test
    public void inactiveRespectsLimitAndReturnsNewestFirst() throws IOException {
        for (int i = 1; i <= 3; i++) {
            dao.saveTrip(trip("Past " + i)
                    .startDate(LocalDateTime.now().minusDays(30L * i))
                    .endDate(LocalDateTime.now().minusDays(30L * i - 5)).build());
        }
        final List<Trip> inactive = dao.listTrips(ONE, TripWindow.inactive(LocalDateTime.now(), 2));
        assertEquals(inactive.size(), 2);
        // Newest-ending first: "Past 1" ended most recently.
        assertEquals(inactive.get(0).getTitle(), "Past 1");
        assertEquals(inactive.get(1).getTitle(), "Past 2");
    }

    @Test
    public void tripsForUserByMembership() throws IOException {
        final Person.Id u1 = member(ORG);
        final Person.Id u2 = member(ORG);
        final Person.Id u3 = member(ORG);
        final Trip trip = trip("Group Trip").people(new java.util.ArrayList<>(List.of(u1, u2))).build();
        dao.saveTrip(trip);
        assertEquals(dao.listTripsForPerson(ONE, u1).size(), 1);
        assertEquals(dao.listTripsForPerson(ONE, u2).size(), 1);
        assertTrue(dao.listTripsForPerson(ONE, u3).isEmpty());
        assertTrue(dao.listTripsForPerson(ONE, null).isEmpty());
    }

    @Test
    public void removingPersonUpdatesReverseIndex() throws IOException {
        final Person.Id u1 = member(ORG);
        final Person.Id u2 = member(ORG);
        final Trip trip = trip("Trip").id("t-reverse")
                .people(new java.util.ArrayList<>(List.of(u1, u2))).build();
        dao.saveTrip(trip);
        assertEquals(dao.listTripsForPerson(ONE, u2).size(), 1);
        // Re-save with u2 removed
        final Trip updated = trip("Trip").id("t-reverse")
                .people(new java.util.ArrayList<>(List.of(u1))).build();
        dao.saveTrip(updated);
        assertTrue(dao.listTripsForPerson(ONE, u2).isEmpty(), "u2 removed from trip should drop from reverse index");
        assertEquals(dao.listTripsForPerson(ONE, u1).size(), 1, "u1 remains");
    }

    @Test
    public void getTripIsPointReadNotScan() throws IOException {
        final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        final Trip trip = Trip.builder().id("tripA").title("Trip A")
                .startDate(LocalDateTime.now().plusDays(5)).build();
        final String tripJson = mapper.writeValueAsString(trip);
        final AtomicInteger getItemCount = new AtomicInteger(0);
        final AtomicInteger scanCount = new AtomicInteger(0);
        final Persistence pointPersistence = new Persistence() {
            @Override
            public GetItemResponse getItem(final Consumer<GetItemRequest.Builder> req) {
                getItemCount.incrementAndGet();
                final GetItemRequest.Builder b = GetItemRequest.builder();
                req.accept(b);
                final GetItemResponse.Builder resp = GetItemResponse.builder();
                if ("tripA".equals(b.build().key().get("id").s())) {
                    resp.item(Map.of("id", toStrAttr("tripA"), "content", toStrAttr(tripJson)));
                }
                return resp.build();
            }

            @Override
            public ScanResponse scan(final Consumer<ScanRequest.Builder> req) {
                scanCount.incrementAndGet();
                return Persistence.super.scan(req);
            }
        };
        final TripDAO pointDao = new TripDAO(mapper, pointPersistence, new TripEventDAO(mapper, pointPersistence),
                (orgId, personId) -> true);
        final Optional<Trip> found = pointDao.getTrip("tripA");
        assertTrue(found.isPresent());
        assertEquals(found.get().getTitle(), "Trip A");
        assertEquals(getItemCount.get(), 1, "Miss should do exactly one point read");
        assertEquals(scanCount.get(), 0, "getTrip must never scan the table");
        // Cached
        assertTrue(pointDao.getTrip("tripA").isPresent());
        assertEquals(getItemCount.get(), 1, "Cached read should not hit the database");
    }

    @Test
    public void multipleTripsCanBeStored() throws IOException {
        for (int i = 0; i < 5; i++) {
            dao.saveTrip(trip("Trip " + i).startDate(LocalDateTime.now().plusDays(i)).build());
        }
        assertEquals(recent().size(), 5);
    }

    /** Every trip belongs to an organization: a save with none is refused, whoever the writer. */
    @Test
    public void aTripWithNoOrganizationIsNotSaved() throws IOException {
        assertFalse(dao.saveTrip(Trip.builder().title("Nobody's").build()));
        final Trip blank = trip("Blank").build();
        blank.setOrgId(" ");
        assertFalse(dao.saveTrip(blank));
        assertTrue(dao.getTrip(blank.getId()).isEmpty(), "nothing was written");
    }

    /** On a roster means a member of the trip's org (owner, 2026-12-01): adding a stranger is refused. */
    @Test
    public void addingANonMemberToTheRosterIsRefused() throws IOException {
        final Person.Id stranger = member(OTHER_ORG);
        final Trip trip = trip("Members only").people(new ArrayList<>(List.of(member(ORG)))).build();
        assertTrue(dao.saveTrip(trip));

        trip.getPeople().add(stranger);

        assertFalse(dao.saveTrip(trip), "a non-member must not reach the roster");
        assertEquals(dao.getTrip(trip.getId()).orElseThrow().getPeople().size(), 1, "the stored roster is unchanged");
        assertTrue(dao.listTripsForPerson(ONE, stranger).isEmpty());
    }

    /** Only what a save ADDS is judged: taking someone off a trip never fails on a legacy non-member. */
    @Test
    public void aLegacyNonMemberDoesNotBlockOtherRosterChanges() throws IOException {
        final Person.Id legacy = member(ORG);
        final Person.Id leaving = member(ORG);
        final Trip trip = trip("Legacy").people(new ArrayList<>(List.of(legacy, leaving))).build();
        assertTrue(dao.saveTrip(trip));
        members.remove(ORG + "|" + legacy.getValue());   // left the org after joining the trip

        trip.getPeople().remove(leaving);

        assertTrue(dao.saveTrip(trip));
    }

    /** A move re-judges the whole roster against the NEW organization. */
    @Test
    public void aMoveIsRefusedUntilTheRosterBelongsToTheNewOrg() throws IOException {
        final Person.Id traveler = member(ORG);
        final Trip trip = trip("Moving").people(new ArrayList<>(List.of(traveler))).build();
        assertTrue(dao.saveTrip(trip));

        trip.setOrgId(OTHER_ORG);
        assertFalse(dao.saveTrip(trip), "the traveler is not a member of the new org yet");

        members.add(OTHER_ORG + "|" + traveler.getValue());
        assertTrue(dao.saveTrip(trip));
        assertTrue(dao.listTrips(ONE, TripWindow.recent(0)).isEmpty(), "it left the old org's lists");
        assertEquals(dao.listTripsForPerson(Set.of(OTHER_ORG), traveler).size(), 1, "and joined the new org's");
    }

    /** A list never answers a trip of an organization it was not asked about, even from a stale index entry. */
    @Test
    public void aListOnlyEverHoldsTripsOfTheOrgsItNames() throws IOException {
        assertTrue(dao.saveTrip(trip("Ours").build()));
        assertTrue(dao.saveTrip(Trip.builder().orgId(OTHER_ORG).title("Theirs").build()));

        assertEquals(recent().stream().map(Trip::getTitle).toList(), List.of("Ours"));
        assertEquals(dao.listTrips(Set.of(ORG, OTHER_ORG), TripWindow.recent(0)).size(), 2);
        assertTrue(dao.listTrips(Set.of(), TripWindow.recent(0)).isEmpty());
    }

    @Test
    public void theListsAreReadyInLocalMode() {
        assertTrue(dao.tripListsReady());
    }
}
