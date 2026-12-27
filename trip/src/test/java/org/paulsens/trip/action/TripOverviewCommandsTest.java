package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.LedgerCommands.State;
import org.paulsens.trip.action.LedgerCommands.Statement;
import org.paulsens.trip.action.LedgerCommands.TripBalances;
import org.paulsens.trip.action.LedgerCommands.TripGroup;
import org.paulsens.trip.action.LedgerCommands.TripOrgBalance;
import org.paulsens.trip.action.LodgingViews.ItineraryRow;
import org.paulsens.trip.action.TripOverviewCommands.Agenda;
import org.paulsens.trip.action.TripOverviewCommands.Event;
import org.paulsens.trip.action.TripOverviewCommands.FamilyRow;
import org.paulsens.trip.action.TripOverviewCommands.Owing;
import org.paulsens.trip.action.TripOverviewCommands.Staff;
import org.paulsens.trip.action.TripOverviewCommands.TodoRow;
import org.paulsens.trip.action.TripOverviewCommands.Todos;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Status;
import org.paulsens.trip.model.TodoItem;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The Overview's tiles are summaries of what other beans answered: these tests hand the bean those answers and
 * check what it makes of them. Who may see a row is the other beans' business and is tested with them.
 */
public class TripOverviewCommandsTest {

    private static final String TRIP_ID = "11111111-2222-3333-4444-555555555555";
    private static final String ORG_ID = "org-1";
    private static final LocalDateTime NOW = LocalDateTime.of(2027, 5, 17, 13, 5);

    private Person me;
    private Trip trip;
    private Map<Person.Id, Statement> statements;
    private Map<Person.Id, List<TodoStatus>> todoRows;
    private List<MediaItem> album;
    private List<MediaItem> chatAlbum;
    private TripOverviewCommands overview;

    @BeforeMethod
    public void setUp() {
        me = new Person();
        trip = Trip.builder().id(TRIP_ID).people(List.of(me.getId())).build();
        trip.setOrgId(ORG_ID);
        statements = new HashMap<>();
        todoRows = new HashMap<>();
        album = new ArrayList<>();
        chatAlbum = new ArrayList<>();
        overview = new TripOverviewCommands(() -> NOW, (subject, asked) -> statements.get(subject),
                (tripId, person) -> todoRows.getOrDefault(person, List.of()), tripId -> album,
                (tripId, reader) -> chatAlbum);
    }

    // ------------------------------------------------------------------ the schedule

    @Test
    public void theAgendaIsEmptyWithoutTheFullItinerary() {
        final List<ItineraryRow> rows = List.of(event("Mass", NOW.plusHours(2), NOW.plusHours(3)));
        Assert.assertTrue(overview.agenda("SHARED", rows).getEvents().isEmpty(), "a shared itinerary has no notes");
        Assert.assertTrue(overview.agenda("NONE", rows).getEvents().isEmpty());
        Assert.assertTrue(overview.agenda(null, rows).getEvents().isEmpty());
        Assert.assertTrue(overview.agenda("FULL", null).getEvents().isEmpty());
        Assert.assertNull(overview.agenda("SHARED", rows).getStay());
    }

    @Test
    public void anEventNobodyGaveAnEndIsAMomentAndAStayKeepsItsCheckOut() {
        final Agenda agenda = overview.agenda("FULL", List.of(
                event("Open-ended", NOW.minusMinutes(30), NOW.minusMinutes(30).plusHours(3)),
                event("Two hours", NOW.minusMinutes(30), NOW.plusMinutes(90)),
                stay("Day room", NOW.minusMinutes(30), NOW.minusMinutes(30).plusHours(3))));
        final Event open = agenda.getEvents().stream().filter(e -> e.getTitle().equals("Open-ended")).findFirst()
                .orElseThrow();
        Assert.assertEquals(open.getEndIso(), open.getStartIso(), "the stored filler is not an end anybody chose");
        Assert.assertFalse(open.isListed(), "so it is over once it has started");
        final Event timed = agenda.getEvents().stream().filter(e -> e.getTitle().equals("Two hours")).findFirst()
                .orElseThrow();
        Assert.assertNotEquals(timed.getEndIso(), timed.getStartIso());
        Assert.assertTrue(timed.isListed());
        Assert.assertNotNull(agenda.getStay(), "a stay of exactly that length still ends at its check-out");
    }

    @Test
    public void eventsLongOverAreDroppedAndRecentOnesAreKeptForTheBrowserToJudge() {
        final Agenda agenda = overview.agenda("FULL", List.of(
                event("Last week", NOW.minusDays(7), NOW.minusDays(7).plusHours(1)),
                event("Yesterday", NOW.minusDays(1), NOW.minusDays(1).plusHours(1)),
                event("This morning", NOW.minusHours(5), NOW.minusHours(4)),
                event("Going on", NOW.minusMinutes(30), NOW.plusMinutes(30)),
                event("Later", NOW.plusHours(3), NOW.plusHours(4))));
        Assert.assertEquals(titles(agenda), List.of("Yesterday", "This morning", "Going on", "Later"),
                "a traveler's day may have started before this server's did");
        Assert.assertEquals(agenda.getEvents().stream().filter(Event::isListed).map(Event::getTitle).toList(),
                List.of("Going on", "Later"), "without scripts the tile lists what has not ended here");
        Assert.assertEquals(agenda.getEvents().stream().filter(Event::isLead).map(Event::getTitle).toList(),
                List.of("Going on"), "and the first of those shows its notes");
    }

    @Test
    public void onlyTheNextFewAreListedWithoutScripts() {
        final List<ItineraryRow> rows = new ArrayList<>();
        for (int i = 1; i <= TripOverviewCommands.LISTED_EVENTS + 3; i++) {
            rows.add(event("Event " + i, NOW.plusDays(i), NOW.plusDays(i).plusHours(1)));
        }
        final Agenda agenda = overview.agenda("FULL", rows);
        Assert.assertEquals(agenda.getEvents().size(), rows.size(), "every one is there for the script");
        Assert.assertEquals(agenda.getEvents().stream().filter(Event::isListed).count(),
                (long) TripOverviewCommands.LISTED_EVENTS);
        Assert.assertTrue(agenda.getEvents().get(0).isListed());
        Assert.assertFalse(agenda.getEvents().get(rows.size() - 1).isListed());
    }

    @Test
    public void thePageCarriesNoMoreEventsThanItsCap() {
        final List<ItineraryRow> rows = new ArrayList<>();
        for (int i = 0; i < TripOverviewCommands.MAX_EVENTS + 5; i++) {
            rows.add(event("Session " + i, NOW.plusMinutes(i), NOW.plusMinutes(i + 1)));
        }
        Assert.assertEquals(overview.agenda("FULL", rows).getEvents().size(), TripOverviewCommands.MAX_EVENTS);
    }

    @Test
    public void anEventCarriesItsTimesAsTheScriptReadsThemAndItsCleanedNotes() {
        final ItineraryRow row = event("Flight home", LocalDateTime.of(2027, 5, 24, 6, 5), null);
        row.setType("FLIGHT");
        row.setNotes("<p>Gate B7</p>");
        row.setPrivNote("Aisle seat");
        final Event flight = overview.agenda("FULL", List.of(row)).getEvents().get(0);
        Assert.assertEquals(flight.getStartIso(), "2027-05-24T06:05");
        Assert.assertEquals(flight.getEndIso(), "2027-05-24T06:05", "no end: over the moment it starts");
        Assert.assertEquals(flight.getIcon(), "pi-send");
        Assert.assertEquals(flight.getNotes(), "<p>Gate B7</p>");
        Assert.assertEquals(flight.getPrivNote(), "Aisle seat");
        Assert.assertEquals(flight.getId(), row.getId());
    }

    @Test
    public void eachKindOfEventHasItsIcon() {
        Assert.assertEquals(new Event("e", "GROUND", "Bus", null, null, NOW, NOW, true, false).getIcon(), "pi-car");
        Assert.assertEquals(new Event("e", "EVENT", "Mass", null, null, NOW, NOW, true, false).getIcon(),
                "pi-calendar");
        Assert.assertEquals(new Event("e", null, "Mass", null, null, NOW, NOW, true, false).getIcon(), "pi-calendar");
        Assert.assertEquals(new Event("e", "LODGING", "Hotel", null, null, NOW, NOW, true, false).getIcon(),
                "pi-home", "the Itinerary's own icon for a stay");
        final Event undated = new Event("e", "EVENT", "Mass", null, null, null, null, true, false);
        Assert.assertEquals(undated.getStartIso(), "");
        Assert.assertEquals(undated.getEndIso(), "");
    }

    @Test
    public void theStayIsTheFirstOneNotLongOverAndIsNeverAnEvent() {
        final ItineraryRow gone = stay("Hotel Then", NOW.minusDays(20), NOW.minusDays(12));
        final ItineraryRow here = stay("Hotel Now", NOW.minusDays(2), NOW.plusDays(5));
        final ItineraryRow next = stay("Hotel Next", NOW.plusDays(5), NOW.plusDays(7));
        final ItineraryRow undated = stay("Hotel Undated", null, null);
        final Agenda agenda = overview.agenda("FULL", List.of(gone, here, next, undated,
                event("Mass", NOW.plusHours(1), NOW.plusHours(2))));
        Assert.assertSame(agenda.getStay(), here);
        Assert.assertEquals(titles(agenda), List.of("Mass"));
        Assert.assertNull(overview.agenda("FULL", List.of(gone)).getStay());
    }

    @Test
    public void aHotelAlreadyLeftGivesWayToTheNextOneAndStaysOnlyWhenItWasTheLast() {
        final ItineraryRow left = stay("Hotel A", NOW.minusDays(4), NOW.minusDays(1));
        final ItineraryRow in = stay("Hotel B", NOW.minusDays(1), NOW.plusDays(3));
        Assert.assertSame(overview.agenda("FULL", List.of(left, in)).getStay(), in,
                "back to back: the one checked out of yesterday is inside the clock slack, and is not the stay");
        final ItineraryRow ahead = stay("Hotel C", NOW.plusDays(2), NOW.plusDays(4));
        Assert.assertSame(overview.agenda("FULL", List.of(left, ahead)).getStay(), ahead, "between two stays");
        final ItineraryRow earlier = stay("Hotel Z", NOW.minusDays(6), NOW.minusDays(4));
        Assert.assertSame(overview.agenda("FULL", List.of(earlier, left)).getStay(), left,
                "after the last check-out: the one just left, for a traveler whose clock is behind this one");
        Assert.assertEquals(titles(overview.agenda("FULL", List.of(left, in,
                event("Mass", NOW.plusHours(1), NOW.plusHours(2))))), List.of("Mass"), "a stay is never an event");
    }

    @Test
    public void aTripsDayIsWrittenForTheCountdown() {
        Assert.assertEquals(overview.isoDay(LocalDateTime.of(2027, 5, 15, 9, 30)), "2027-05-15");
        Assert.assertEquals(overview.isoDay(null), "");
    }

    // ------------------------------------------------------------------ to-dos

    @Test
    public void openToDosComeMostPressingFirstAndDoneOnesAreCounted() {
        final Todos todos = overview.todos(List.of(
                todo("Pack", Status.Priority.LOW, Status.StatusValue.TODO),
                todo("Passport", Status.Priority.CRITICAL, Status.StatusValue.TODO),
                todo("Waiver", Status.Priority.NORMAL, Status.StatusValue.DONE),
                todo("Flights", Status.Priority.HIGH, Status.StatusValue.IN_PROGRESS)));
        Assert.assertEquals(todos.getOpen().stream().map(TodoRow::getDescription).toList(),
                List.of("Passport", "Flights", "Pack"));
        Assert.assertEquals(todos.getTotal(), 4);
        Assert.assertEquals(todos.getDone(), 1);
        Assert.assertEquals(todos.getOpenCount(), 3);
        Assert.assertEquals(todos.getPercentDone(), 25);
        Assert.assertEquals(todos.getMore(), 0);
        Assert.assertTrue(todos.getOpen().get(1).isInProgress());
        Assert.assertFalse(todos.getOpen().get(0).isInProgress());
    }

    @Test
    public void aToDoTheTravelerIsNotShownIsInNeitherCount() {
        final TodoStatus removed = todo("Removed", Status.Priority.HIGH, Status.StatusValue.TODO);
        removed.setVisibility(Status.Visibility.DELETED);
        final TodoStatus staffOnly = todo("Staff only", Status.Priority.HIGH, Status.StatusValue.DONE);
        staffOnly.setVisibility(Status.Visibility.ADMIN);
        final Todos todos = overview.todos(List.of(removed, staffOnly,
                todo("Pack", Status.Priority.NORMAL, Status.StatusValue.TODO)));
        Assert.assertEquals(todos.getTotal(), 1);
        Assert.assertEquals(todos.getDone(), 0);
        Assert.assertEquals(todos.getOpen().get(0).getDescription(), "Pack");
    }

    @Test
    public void theTileNamesAFewAndCountsTheRest() {
        final List<TodoStatus> many = new ArrayList<>();
        for (int i = 0; i < TripOverviewCommands.MAX_TODOS + 2; i++) {
            many.add(todo("To-do " + i, Status.Priority.NORMAL, Status.StatusValue.TODO));
        }
        final Todos todos = overview.todos(many);
        Assert.assertEquals(todos.getTop().size(), TripOverviewCommands.MAX_TODOS);
        Assert.assertEquals(todos.getMore(), 2);
        Assert.assertEquals(todos.getPercentDone(), 0);
    }

    @Test
    public void noToDosIsAnEmptyTileWithAFullBar() {
        Assert.assertEquals(overview.todos(null).getTotal(), 0);
        Assert.assertEquals(overview.todos(List.of()).getPercentDone(), 100, "nothing to do is nothing left to do");
        Assert.assertTrue(overview.todos(List.of()).getTop().isEmpty());
    }

    @Test
    public void aToDoOnlyTheStaffCanMoveIsMarkedAndEachPriorityHasItsTone() {
        final TodoStatus mine = todo("Mine", Status.Priority.CRITICAL, Status.StatusValue.TODO);
        mine.setOwner(me.getId());
        final TodoStatus office = todo("Flights ticketed", Status.Priority.HIGH, Status.StatusValue.TODO);
        final List<TodoRow> rows = overview.todos(List.of(mine, office,
                todo("Low", Status.Priority.LOW, Status.StatusValue.TODO),
                todo("Optional", Status.Priority.OPTIONAL, Status.StatusValue.TODO),
                todo("Normal", Status.Priority.NORMAL, Status.StatusValue.TODO))).getOpen();
        Assert.assertFalse(rows.get(0).isOffice());
        Assert.assertTrue(rows.get(1).isOffice(), "no owner: the trip's staff move it");
        Assert.assertEquals(rows.stream().map(TodoRow::getTone).toList(),
                List.of("danger", "warning", "", "info", "success"));
        Assert.assertEquals(new TodoRow("x", null, false, false).getTone(), "");
    }

    // ------------------------------------------------------------------ the balance

    @Test
    public void theBalanceIsTheBalancePagesCardForThisTrip() {
        final TripGroup other = group("another-trip", -50_000L, true);
        final TripGroup mine = group(TRIP_ID, -195_000L, true);
        final TripGroup loose = group(TRIP_ID, -1L, false);
        statements.put(me.getId(), statement(loose, other, mine));
        Assert.assertSame(overview.balance(trip, me.getId()), mine, "the trip's own card, never the loose rows");
    }

    @Test
    public void thereIsNoBalanceWithoutACardForTheTrip() {
        Assert.assertNull(overview.balance(trip, me.getId()), "the ledger answered nothing for this viewer");
        statements.put(me.getId(), Statement.none());
        Assert.assertNull(overview.balance(trip, me.getId()));
        statements.put(me.getId(), statement(group(TRIP_ID, 0L, true)));
        Assert.assertNull(overview.balance(null, me.getId()));
        Assert.assertNull(overview.balance(trip, null));
        trip.setOrgId(" ");
        Assert.assertNull(overview.balance(trip, me.getId()), "a trip with no organization has no ledger");
        trip.setOrgId(null);
        Assert.assertNull(overview.balance(trip, me.getId()));
    }

    @Test
    public void travelersOwingAreCountedFromTheRowsTheViewerSees() {
        final Person.Id owesA = Person.Id.newInstance();
        final Person.Id owesB = Person.Id.newInstance();
        final Person.Id paid = Person.Id.newInstance();
        final Person.Id unseen = Person.Id.newInstance();
        final Map<Person.Id, TripOrgBalance> rows = new LinkedHashMap<>();
        rows.put(owesA, new TripOrgBalance(owesA, true, -1950d, -195_000L, -1950d, -195_000L));
        rows.put(owesB, new TripOrgBalance(owesB, true, -10.5d, -1_050L, 0d, 0L));
        rows.put(paid, new TripOrgBalance(paid, true, 0d, 0L, 0d, 0L));
        rows.put(unseen, TripOrgBalance.hidden(unseen));
        final Owing owing = overview.owing(new TripBalances(TRIP_ID, ORG_ID, "Acme", rows));
        Assert.assertEquals(owing.getTravelers(), 2);
        Assert.assertEquals(owing.getCents(), 196_050L);
        Assert.assertEquals(owing.getAmount(), 1960.5d, 1e-9);
        Assert.assertEquals(overview.owing(null).getTravelers(), 0);
        Assert.assertEquals(overview.owing(TripBalances.none(TRIP_ID)).getCents(), 0L);
    }

    // ------------------------------------------------------------------ photos

    @Test
    public void theNewestPhotosComeFirstAndOnlyAsManyAsAsked() {
        album.add(photo("old", NOW.minusDays(3)));
        album.add(photo("undated", null));
        album.add(photo("newest", NOW.minusHours(1)));
        album.add(photo("middle", NOW.minusDays(1)));
        Assert.assertEquals(ids(overview.recentPhotos(trip, me.getId(), true, 3)), List.of("newest", "middle", "old"));
        Assert.assertEquals(ids(overview.recentPhotos(trip, me.getId(), true, 10)),
                List.of("newest", "middle", "old", "undated"));
        Assert.assertTrue(overview.recentPhotos(trip, me.getId(), true, -1).isEmpty());
    }

    @Test
    public void aReaderAdmittedThroughTheChatGetsTheChatsRowsOnly() {
        album.add(photo("everyone", NOW.minusDays(1)));
        chatAlbum.add(photo("since-joining", NOW.minusHours(2)));
        Assert.assertEquals(ids(overview.recentPhotos(trip, me.getId(), false, 6)), List.of("since-joining"));
        Assert.assertEquals(ids(overview.recentPhotos(trip, me.getId(), true, 6)), List.of("everyone"));
    }

    @Test
    public void noTripNoViewerOrNoAlbumIsNoPhotos() {
        album.add(photo("one", NOW));
        Assert.assertTrue(overview.recentPhotos(null, me.getId(), true, 6).isEmpty());
        Assert.assertTrue(overview.recentPhotos(trip, null, true, 6).isEmpty());
        final TripOverviewCommands unread = new TripOverviewCommands(() -> NOW, (subject, asked) -> null,
                (tripId, person) -> List.of(), tripId -> null, (tripId, reader) -> null);
        Assert.assertTrue(unread.recentPhotos(trip, me.getId(), true, 6).isEmpty());
        Assert.assertTrue(unread.recentPhotos(trip, me.getId(), false, 6).isEmpty());
    }

    // ------------------------------------------------------------------ the trip's staff

    @Test
    public void theStaffAreTheDirectorsThenTheCoordinatorsEachRoleNamedOnce() {
        final Person.Id director = Person.Id.newInstance();
        final Person.Id coordinatorA = Person.Id.newInstance();
        final List<Person.Id> coordinators = new ArrayList<>();
        coordinators.add(null);
        coordinators.add(coordinatorA);
        coordinators.add(me.getId());
        trip.setDirectorIds(List.of(director));
        trip.setFacilitatorIds(coordinators);
        final List<Staff> staff = overview.staff(trip);
        Assert.assertEquals(staff.stream().map(Staff::getId).toList(), List.of(director, coordinatorA, me.getId()));
        Assert.assertEquals(staff.stream().map(Staff::getRoleKey).toList(),
                List.of("common.spiritualDirector", "common.coordinators", "common.coordinators"));
        Assert.assertEquals(staff.stream().map(Staff::isFirst).toList(), List.of(true, true, false));
        Assert.assertEquals(staff.stream().map(Staff::isOnRoster).toList(), List.of(false, false, true),
                "only somebody the People page lists shows how to reach them");
    }

    @Test
    public void aTripWithNoStaffIdsHasNoStaffRows() {
        Assert.assertTrue(overview.staff(trip).isEmpty());
        Assert.assertTrue(overview.staff(null).isEmpty());
    }

    // ------------------------------------------------------------------ a family on the trip

    @Test
    public void aTravelerAloneHasNobodyToSwitchTo() {
        Assert.assertTrue(overview.family(trip, me, me.getId()).isEmpty());
        Assert.assertTrue(overview.family(null, me, me.getId()).isEmpty());
        Assert.assertTrue(overview.family(trip, null, me.getId()).isEmpty());
    }

    @Test
    public void aFamilyManagerGetsEachTravelerOfTheirCircleWithToDosAndBalance() {
        final Person.Id child = Person.Id.newInstance();
        final Person.Id atHome = Person.Id.newInstance();
        me.getManagedUsers().add(child);
        me.getManagedUsers().add(atHome);
        trip = Trip.builder().id(TRIP_ID).people(List.of(child, me.getId())).build();
        trip.setOrgId(ORG_ID);
        final TripGroup childCard = group(TRIP_ID, -120_000L, true);
        statements.put(child, statement(childCard));
        todoRows.put(child, List.of(todo("Passport", Status.Priority.HIGH, Status.StatusValue.TODO),
                todo("Waiver", Status.Priority.NORMAL, Status.StatusValue.DONE)));

        final List<FamilyRow> family = overview.family(trip, me, child);
        Assert.assertEquals(family.stream().map(FamilyRow::getId).toList(), List.of(me.getId(), child),
                "the viewer first, then whoever they manage; someone not traveling is left out");
        Assert.assertFalse(family.get(0).isShown());
        Assert.assertTrue(family.get(1).isShown(), "the person the page is showing");
        Assert.assertEquals(family.get(1).getTodos().getOpenCount(), 1);
        Assert.assertEquals(family.get(1).getTodos().getTotal(), 2);
        Assert.assertSame(family.get(1).getBalance(), childCard);
        Assert.assertEquals(family.get(0).getTodos().getTotal(), 0);
        Assert.assertNull(family.get(0).getBalance());
    }

    @Test
    public void aManagerWhoStaysHomeCanStillSwitchToTheirTraveler() {
        final Person.Id child = Person.Id.newInstance();
        me.getManagedUsers().add(child);
        trip = Trip.builder().id(TRIP_ID).people(List.of(child)).build();
        trip.setOrgId(ORG_ID);
        Assert.assertEquals(overview.family(trip, me, me.getId()).stream().map(FamilyRow::getId).toList(),
                List.of(child), "the page shows the manager, who is not traveling: the child is one link away");
        Assert.assertTrue(overview.family(trip, me, child).isEmpty(), "already showing the only traveler");
        trip = Trip.builder().id(TRIP_ID).people(List.of()).build();
        Assert.assertTrue(overview.family(trip, me, me.getId()).isEmpty(), "nobody of the circle travels");
    }

    // ------------------------------------------------------------------ the live reads

    @Test
    public void theLiveReadsAnswerNothingForATripNobodyHasSaved() {
        // No seams: the beans the pages use, asked outside any request about a trip that is in no table. Every
        // one of them answers "nothing" for that, and the tiles follow.
        final TripOverviewCommands live = new TripOverviewCommands();
        final Person.Id child = Person.Id.newInstance();
        me.getManagedUsers().add(child);
        trip = Trip.builder().id(TRIP_ID).people(List.of(child, me.getId())).build();
        trip.setOrgId(ORG_ID);

        Assert.assertNull(live.balance(trip, me.getId()), "nobody is signed in, so the ledger shows no card");
        Assert.assertTrue(live.recentPhotos(trip, me.getId(), true, 6).isEmpty(), "the whole album");
        Assert.assertTrue(live.recentPhotos(trip, me.getId(), false, 6).isEmpty(), "the chat's rows");
        final List<FamilyRow> family = live.family(trip, me, me.getId());
        Assert.assertEquals(family.stream().map(FamilyRow::getId).toList(), List.of(me.getId(), child));
        Assert.assertEquals(family.get(1).getTodos().getTotal(), 0);
        Assert.assertNull(family.get(1).getBalance());
    }

    // ------------------------------------------------------------------ fixtures

    private static ItineraryRow event(final String title, final LocalDateTime start, final LocalDateTime end) {
        final ItineraryRow row = new ItineraryRow();
        row.setId("event-" + title);
        row.setType("EVENT");
        row.setTitle(title);
        row.setEffectiveStart(start);
        row.setEffectiveEnd(end);
        return row;
    }

    private static ItineraryRow stay(final String title, final LocalDateTime start, final LocalDateTime end) {
        final ItineraryRow row = event(title, start, end);
        row.setType("LODGING");
        row.setLodging(true);
        return row;
    }

    private TodoStatus todo(final String description, final Status.Priority priority,
            final Status.StatusValue value) {
        final TodoStatus status = new TodoStatus(TodoItem.builder().tripId(TRIP_ID).dataId(DataId.newInstance())
                .description(description).build(), me.getId());
        status.setPriority(priority);
        status.setStatusValue(value);
        return status;
    }

    private static TripGroup group(final String tripId, final long cents, final boolean assigned) {
        return new TripGroup(tripId, "A trip", null, null, assigned, List.of(), 0d, 0d, cents / 100d, cents, false,
                false, false);
    }

    private static Statement statement(final TripGroup... groups) {
        return new Statement(ORG_ID, "Acme", false, State.OWES, 0d, 0L, 0d, 0d, 0, List.of(groups), List.of());
    }

    private static MediaItem photo(final String id, final LocalDateTime uploaded) {
        return new MediaItem(id, "chat/" + id + ".jpg", id, null, "image/jpeg", 1L, "tripChat-" + TRIP_ID, 0,
                uploaded, null, null, null, null, null);
    }

    private static List<String> titles(final Agenda agenda) {
        return agenda.getEvents().stream().map(Event::getTitle).toList();
    }

    private static List<String> ids(final List<MediaItem> photos) {
        return photos.stream().map(MediaItem::getId).toList();
    }
}
