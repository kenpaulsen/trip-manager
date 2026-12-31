package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.mockito.Mockito;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonInventory.Item;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.push.PushDevices;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.RemovalFixtures.actor;
import static org.paulsens.trip.action.RemovalFixtures.join;
import static org.paulsens.trip.action.RemovalFixtures.register;
import static org.paulsens.trip.action.RemovalFixtures.room;
import static org.paulsens.trip.action.RemovalFixtures.saved;
import static org.paulsens.trip.action.RemovalFixtures.savedOrg;
import static org.paulsens.trip.action.RemovalFixtures.savedTrip;
import static org.paulsens.trip.action.RemovalFixtures.setFamily;

/**
 * The items behind a merge's counts ({@link PersonMergeItems}): what each one is, what the person who stays already
 * has of it, and what an admin without reach over an item's organization is not shown.
 */
public class PersonMergeItemsTest {

    private DAO dao;
    private ChatCommands chat;
    private Person keeper;
    private Person dup;
    private Organization org;

    @BeforeMethod
    public void setUp() throws IOException {
        dao = DAO.getInstance();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        keeper = saved("Keeper");
        dup = saved("Dupe");
        org = savedOrg("Items org", null, null);
        join(keeper, org);
        join(dup, org);
    }

    @Test
    public void aPastTripSaysWhatThePlaceIsAndWhetherTheKeeperIsThereToo() throws IOException {
        final Trip both = savedTrip("Both trip", -40, -30, org, dup, keeper);
        final Trip only = savedTrip("Only trip", -80, -70, org, dup);
        only.addDirectorId(dup.getId());
        only.addFacilitatorId(dup.getId());
        only.getTripEvents().add(new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                only.getStartDate(), only.getStartDate().plusHours(2), new ArrayList<>(List.of(dup.getId())), null));
        Assert.assertTrue(dao.saveTrip(only));
        register(both, dup, Registration.Status.PENDING);
        register(both, keeper, Registration.Status.CONFIRMED);
        final Finding past = asSiteAdmin().finding("TRIPS_PAST");
        Assert.assertEquals(past.getItems().size(), past.getCount(), "one item for each trip counted");

        final Item shared = item(past, "Both trip");
        Assert.assertTrue(shared.isBoth());
        Assert.assertTrue(past.isCompared());
        Assert.assertEquals(shared.getDuplicateHas(), "Pending (deleted, not moved) · On the roster");
        Assert.assertEquals(shared.getKeeperHas(), "Confirmed (stays as it is) · On the roster");
        Assert.assertFalse(shared.getNote().contains("roster"), "the note is the dates: " + shared.getNote());
        final Item theirs = item(past, "Only trip");
        Assert.assertFalse(theirs.isBoth());
        Assert.assertEquals(theirs.getDuplicateHas(),
                "On the roster · Spiritual Director · Trip coordinator · 1 event sign-up");
        Assert.assertEquals(theirs.getKeeperHas(), "Not on this trip");
    }

    @Test
    public void anUpcomingTripLeavesTheKeepersRegistrationToTheChoice() throws IOException {
        final Trip trip = savedTrip("Coming trip", 30, 40, org, dup, keeper);
        final Item item = item(asSiteAdmin().finding("TRIP:" + trip.getId()), "Coming trip");
        Assert.assertEquals(item.getKeeperHas(), "On the roster");
        Assert.assertEquals(item.getDuplicateHas(), "On the roster");
    }

    /**
     * Where the keeper already has everything the duplicate has on the past trips, moving and not moving end the
     * same way, so the line asks nothing and says what happens. Asked about a trip both were registered for, the
     * owner could not tell whether the keeper's own registration was at stake (2026-12-28).
     */
    @Test
    public void pastTripsAskNothingWhenTheKeeperHasItAll() throws IOException {
        final Trip trip = savedTrip("Twice booked", -40, -30, org, keeper);
        register(trip, dup, Registration.Status.CONFIRMED);
        register(trip, keeper, Registration.Status.CONFIRMED);
        final Registration mine = dao.getRegistration(trip.getId(), keeper.getId(), Cached.NO).orElseThrow();
        // A registration the duplicate backed out of is on no line, so it raises no question by itself.
        register(savedTrip("Backed out", -80, -70, org), dup, Registration.Status.NOT_REGISTERED);
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Finding past = inventory.finding("TRIPS_PAST");
        Assert.assertFalse(past.isHasChoices(), "nothing to choose");
        Assert.assertEquals(past.getFate(), PersonInventory.Fate.DELETE);
        Assert.assertEquals(past.getWhy(), "No registration, roster place, event sign-up or event note moves: "
                + called() + " already has one wherever the person going away does, and keeps theirs as they are. "
                + "The other person's are deleted with them.");
        final Item item = item(past, "Twice booked");
        Assert.assertTrue(item.isBoth());
        Assert.assertEquals(item.getKeeperHas(), "Confirmed (stays as it is) · On the roster");
        Assert.assertEquals(item.getDuplicateHas(), "Confirmed (deleted, not moved)");

        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getRegistration(trip.getId(), keeper.getId(), Cached.NO).orElseThrow(), mine,
                "the keeper's own registration is as it was");
        Assert.assertTrue(removal.liveRegistration(trip.getId(), dup.getId()).isEmpty(), "the second one is gone");
        Assert.assertEquals(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople(),
                List.of(keeper.getId()));
    }

    /** Each thing a move would bring the keeper keeps the question, and each answer says what it does. */
    @Test
    public void pastTripsAskWhenAMoveWouldGiveTheKeeperSomething() throws IOException {
        final Trip trip = savedTrip("Shared past", -40, -30, org, keeper);
        register(trip, dup, Registration.Status.CONFIRMED);
        register(trip, keeper, Registration.Status.CONFIRMED);
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                trip.getStartDate(), trip.getStartDate().plusHours(2), new ArrayList<>(List.of(dup.getId())), null);
        trip.getTripEvents().add(dinner);
        Assert.assertTrue(dao.saveTrip(trip));
        Assert.assertTrue(asksAboutPastTrips(), "an event sign-up the keeper lacks");
        dinner.joinTripEvent(keeper.getId());
        Assert.assertTrue(dao.saveTripEvent(dinner));
        Assert.assertFalse(asksAboutPastTrips(), "both signed up");

        // The page stores a note that was cleared as an empty text: that is no note.
        dinner.getPrivNotes().put(dup.getId(), " ");
        Assert.assertTrue(dao.saveTripEvent(dinner));
        Assert.assertFalse(asksAboutPastTrips(), "a cleared note");
        Assert.assertFalse(item(asSiteAdmin().finding("TRIPS_PAST"), "Shared past").getDuplicateHas()
                .contains("event note"), "and it is not counted");
        dinner.getPrivNotes().put(dup.getId(), "window seat");
        Assert.assertTrue(dao.saveTripEvent(dinner));
        Assert.assertTrue(asksAboutPastTrips(), "an event note the keeper lacks");
        final Item noted = item(asSiteAdmin().finding("TRIPS_PAST"), "Shared past");
        Assert.assertEquals(noted.getDuplicateHas(),
                "Confirmed (deleted, not moved) · 1 event sign-up · 1 event note",
                "a note is counted, so not moving is a choice made knowing it is there; its words are never shown");
        Assert.assertEquals(noted.getKeeperHas(), "Confirmed (stays as it is) · On the roster · 1 event sign-up");
        dinner.getPrivNotes().put(keeper.getId(), "aisle\nwindow seat");
        Assert.assertTrue(dao.saveTripEvent(dinner));
        Assert.assertFalse(asksAboutPastTrips(), "the keeper's note already ends with it");

        final Trip alone = savedTrip("Theirs alone", -80, -70, org);
        register(alone, dup, Registration.Status.CONFIRMED);
        final Finding past = asSiteAdmin().finding("TRIPS_PAST");
        Assert.assertTrue(past.isHasChoices(), "a registration the keeper lacks");
        Assert.assertEquals(past.getDefaultChoice(), PersonRemovalCommands.MOVE);
        Assert.assertEquals(past.choice(PersonRemovalCommands.MOVE).getLabel(), "Move to " + called());
        Assert.assertTrue(past.choice(PersonRemovalCommands.MOVE).getNote().startsWith(called()
                + " gets whatever they are missing on these trips"), past.choice(PersonRemovalCommands.MOVE).getNote());
        Assert.assertEquals(past.choice(PersonRemovalCommands.DROP).getLabel(), "Do not move");
        Assert.assertEquals(past.choice(PersonRemovalCommands.DROP).getNote(), "No registration, roster place, event "
                + "sign-up or event note moves: those of the person going away are deleted with them, and "
                + called() + "'s own stay as they are.");

        final Trip seat = savedTrip("Their seat", -120, -110, org, dup);
        Assert.assertTrue(commands(TenancyFixtures.asSiteAdmin()).keeperGains(seat, dup.getId(), keeper.getId()),
                "a roster place the keeper lacks");
        Assert.assertFalse(commands(TenancyFixtures.asSiteAdmin()).keeperGains(trip, dup.getId(), keeper.getId()));
    }

    /**
     * A coordinator seat passes to the keeper whatever the past trips' line says, so the line names it: "nothing
     * moves" alone would be wrong about a trip the duplicate directed.
     */
    @Test
    public void aPastTripsLineThatAsksNothingStillNamesASeatThatPasses() throws IOException {
        final Trip led = savedTrip("Led trip", -40, -30, org, keeper);
        led.addDirectorId(dup.getId());
        Assert.assertTrue(dao.saveTrip(led));
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Finding past = inventory.finding("TRIPS_PAST");
        Assert.assertFalse(past.isHasChoices(), "no registration, place or sign-up to move");
        Assert.assertTrue(past.getWhy().startsWith("No registration, roster place, event sign-up or event note "
                + "moves: "), past.getWhy());
        Assert.assertTrue(past.getWhy().endsWith(called() + " also takes this person's trip coordinator role "
                + "(director or facilitator) on a trip whose organization you manage."), past.getWhy());
        // Someone who does not manage the trip's organization passes no seat on, and is told that instead.
        final Finding scoped = commands(TenancyFixtures.orgsFor(peopleAdmin()))
                .mergeInventory(dup.getId(), keeper.getId()).finding("TRIPS_PAST");
        Assert.assertFalse(scoped.isHasChoices());
        Assert.assertTrue(scoped.getWhy().endsWith("goes with this person: only someone who manages the trip's "
                + "organization can give it to " + called() + "."), scoped.getWhy());
        Assert.assertFalse(scoped.getWhy().contains("also takes"), scoped.getWhy());

        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertTrue(dao.getTrip(led.getId(), Cached.NO).orElseThrow().getDirectorIds()
                .contains(keeper.getId()), "as the line said");
    }

    /**
     * A private event note is on no line of the sheet, but a move would write it into its trip's organization: where
     * the caller has no reach over that one, the past trips' line refuses like every other decision there, and names
     * nothing of it.
     */
    @Test
    public void aNoteOnATripOutOfReachRefusesThePastTripsLine() throws IOException {
        savedTrip("Seen past trip", -40, -30, org, dup);
        final Trip unseen = savedTrip("Unseen past trip", -80, -70, savedOrg("Unseen org", null, null));
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Unseen dinner", null,
                unseen.getStartDate(), unseen.getStartDate().plusHours(2), new ArrayList<>(), null);
        dinner.getPrivNotes().put(dup.getId(), "window seat");
        unseen.getTripEvents().add(dinner);
        Assert.assertTrue(dao.saveTrip(unseen));

        final PersonInventory inventory = commands(TenancyFixtures.orgsFor(peopleAdmin()))
                .mergeInventory(dup.getId(), keeper.getId());
        final Finding past = inventory.finding("TRIPS_PAST");
        Assert.assertTrue(past.isBlocking(), "the answer would reach into an organization they cannot manage");
        assertAsksASiteAdmin(past);
        Assert.assertFalse(inventory.toString().contains("Unseen"), "named: " + inventory);
        final Finding whole = asSiteAdmin().finding("TRIPS_PAST");
        Assert.assertTrue(whole.isHasChoices() && !whole.isBlocking(), "a site admin is simply asked");
    }

    /**
     * On a line that asks, the seat sentence says it holds whatever is chosen: "Do not move" does not keep a seat
     * from passing. Where one seat passes and another goes with the duplicate, one sentence says both, since side
     * by side the two read as a contradiction.
     */
    @Test
    public void aSeatThatPassesIsSaidToPassWhateverIsChosen() throws IOException {
        final Trip led = savedTrip("Led trip", -40, -30, org, keeper);
        led.addDirectorId(dup.getId());
        Assert.assertTrue(dao.saveTrip(led));
        savedTrip("Theirs alone", -80, -70, org, dup);
        final Finding asked = asSiteAdmin().finding("TRIPS_PAST");
        Assert.assertTrue(asked.isHasChoices());
        Assert.assertEquals(asked.getWhy(), "Whatever you choose, " + called() + " takes this person's trip "
                + "coordinator role (director or facilitator) on a trip whose organization you manage.");

        final Organization other = savedOrg("Other org", null, null);
        join(keeper, other);
        join(dup, other);
        final Trip helped = savedTrip("Helped trip", -120, -110, other, keeper);
        helped.addFacilitatorId(dup.getId());
        Assert.assertTrue(dao.saveTrip(helped));
        final Person lead = saved("Lead");
        join(lead, org);
        join(lead, other);
        TenancyFixtures.makeOrgAdmin(org, lead);
        TenancyFixtures.grantPeopleAdmin(org, lead);
        TenancyFixtures.grantPeopleAdmin(other, lead);
        final Finding mixed = commands(TenancyFixtures.orgsFor(lead)).mergeInventory(dup.getId(), keeper.getId())
                .finding("TRIPS_PAST");
        Assert.assertEquals(mixed.getWhy(), called() + " takes this person's trip coordinator role (director or "
                + "facilitator) only on a trip whose organization you manage; on any other trip the role goes with "
                + "this person. Nothing chosen here changes that.");
    }

    /**
     * A canceled registration on an ended trip out of the caller's reach is no reason to refuse (no line shows it),
     * and a move for the other trips leaves it where it is: carrying it over would write into that organization.
     */
    @Test
    public void aMoveLeavesACanceledRegistrationOutOfReachAlone() throws IOException {
        final Trip seen = savedTrip("Seen past trip", -40, -30, org, dup);
        final Trip unseen = savedTrip("Unseen past trip", -80, -70, savedOrg("Unseen org", null, null));
        register(unseen, dup, Registration.Status.NOT_REGISTERED);
        final Person admin = peopleAdmin();
        final PersonRemovalCommands scoped = commands(TenancyFixtures.orgsFor(admin));

        final PersonInventory inventory = scoped.mergeInventory(dup.getId(), keeper.getId());
        final Finding past = inventory.finding("TRIPS_PAST");
        Assert.assertTrue(past.isHasChoices() && !past.isBlocking(), "asked, for the trip they can see");
        Assert.assertEquals(past.getDefaultChoice(), PersonRemovalCommands.MOVE);
        final PersonRemovalCommands.Outcome outcome = scoped.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(admin));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertTrue(dao.getTrip(seen.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()));
        Assert.assertTrue(dao.getRegistration(unseen.getId(), keeper.getId(), Cached.NO).isEmpty(),
                "nothing was written for the keeper on the trip out of reach");
    }

    /**
     * Reach is asked again while the merge runs, and answers no on any doubt (a lookup that failed once). A trip a
     * move then leaves out must not lose what the keeper was to get there: the merge stops before the duplicate is
     * removed, so it can be run again.
     */
    @Test
    public void aMoveThatLosesReachPartWayStopsBeforeAnythingIsDeleted() throws IOException {
        final Trip trip = savedTrip("Theirs alone", -40, -30, org, dup);
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final PersonRemovalCommands blind = Mockito.spy(removal);
        Mockito.doReturn(false).when(blind).callerReachesOrg(org.getId().getValue());

        final IOException stop = Assert.expectThrows(IOException.class, () -> new PersonMerge(blind, dup, keeper,
                inventory, RemovalFixtures.answered(inventory, Map.of(), null), actor(keeper)).run());
        Assert.assertTrue(stop.getMessage().contains("out of reach"), stop.getMessage());
        Assert.assertTrue(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople().contains(dup.getId()),
                "still the duplicate's, so the re-run moves it");
    }

    /** A note the keeper cleared gives way to the duplicate's, with no line break left before it. */
    @Test
    public void aNoteTheKeeperClearedGivesWayToTheDuplicates() throws IOException {
        final Trip trip = savedTrip("Noted trip", -40, -30, org, keeper, dup);
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                trip.getStartDate(), trip.getStartDate().plusHours(2), new ArrayList<>(), null);
        dinner.getPrivNotes().put(dup.getId(), "window seat");
        dinner.getPrivNotes().put(keeper.getId(), "");
        trip.getTripEvents().add(dinner);
        Assert.assertTrue(dao.saveTrip(trip));
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());

        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getTripEvents().get(0).getPrivNotes()
                .get(keeper.getId()), "window seat");
    }

    /** The limit on a note is for what a person types: a merge joins two long ones and keeps both whole. */
    @Test
    public void twoLongNotesAreJoinedWhole() throws IOException {
        final String mine = "k".repeat(NoteLimit.MAX);
        final String theirs = "d".repeat(NoteLimit.MAX + 5);
        final Trip trip = savedTrip("Long notes", -40, -30, org, keeper, dup);
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                trip.getStartDate(), trip.getStartDate().plusHours(2), new ArrayList<>(), null);
        dinner.getPrivNotes().put(dup.getId(), theirs);
        dinner.getPrivNotes().put(keeper.getId(), mine);
        trip.getTripEvents().add(dinner);
        Assert.assertTrue(dao.saveTrip(trip));
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());

        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory,
                Map.of("TRIPS_PAST", PersonRemovalCommands.MOVE), null), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getTripEvents().get(0).getPrivNotes()
                .get(keeper.getId()), mine + "\n" + theirs);
    }

    /**
     * A private event note on a trip the duplicate is otherwise not on is deleted unless its place moves, so the
     * past trips' line is there for it, counts it, and a move carries it over.
     */
    @Test
    public void aLoneEventNoteHasItsLineAndMoves() throws IOException {
        final Trip trip = savedTrip("Note only", -40, -30, org);
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                trip.getStartDate(), trip.getStartDate().plusHours(2), new ArrayList<>(), null);
        dinner.getPrivNotes().put(dup.getId(), "window table");
        trip.getTripEvents().add(dinner);
        Assert.assertTrue(dao.saveTrip(trip));
        final Trip next = savedTrip("Note next", 30, 40, org);
        final TripEvent lunch = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Lunch", null,
                next.getStartDate(), next.getStartDate().plusHours(2), new ArrayList<>(), null);
        lunch.getPrivNotes().put(dup.getId(), "no nuts");
        next.getTripEvents().add(lunch);
        Assert.assertTrue(dao.saveTrip(next));
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Finding past = inventory.finding("TRIPS_PAST");
        Assert.assertNotNull(past, "a line for the note");
        Assert.assertTrue(past.isHasChoices());
        Assert.assertEquals(past.getCount(), 1);
        Assert.assertEquals(item(past, "Note only").getDuplicateHas(), "1 event note");
        Assert.assertEquals(item(past, "Note only").getKeeperHas(), "Not on this trip");
        final Finding coming = inventory.finding("TRIP:" + next.getId());
        Assert.assertNotNull(coming, "an upcoming trip has its own line for the note");
        Assert.assertEquals(coming.getLabel(), "Event notes: Note next", "no registration is at stake");
        Assert.assertEquals(coming.getDefaultChoice(), PersonRemovalCommands.MOVE);
        Assert.assertEquals(coming.choice(PersonRemovalCommands.DROP).getLabel(), "Do not move");
        Assert.assertEquals(item(coming, "Note next").getDuplicateHas(), "1 event note");
        final PersonInventory plain = removal.inventory(dup.getId());
        Assert.assertNull(plain.finding("TRIPS_PAST"), "a plain removal lists places only");
        Assert.assertNull(plain.finding("TRIP:" + next.getId()), "and a note is no registration to settle first");

        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getTripEvents().get(0).getPrivNotes()
                .get(keeper.getId()), "window table");
        Assert.assertEquals(dao.getTrip(next.getId(), Cached.NO).orElseThrow().getTripEvents().get(0).getPrivNotes()
                .get(keeper.getId()), "no nuts");
    }

    /**
     * With the keeper on the upcoming trip, a lone note is still its own line and no line both have: that line's
     * default drops the duplicate's side, here the only copy of the note. Moving it writes the note and nothing
     * else, a note the keeper carries already needs no line, and out of the caller's reach the line refuses.
     */
    @Test
    public void aLoneNoteOnATripTheKeeperIsOnMovesAndChangesNothingElse() throws IOException {
        final Trip next = savedTrip("Keeper goes", 30, 40, org, keeper);
        register(next, keeper, Registration.Status.PENDING);
        final TripEvent lunch = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Lunch", null,
                next.getStartDate(), next.getStartDate().plusHours(2), new ArrayList<>(), null);
        lunch.getPrivNotes().put(dup.getId(), "no nuts");
        lunch.getPrivNotes().put(keeper.getId(), "aisle");
        final TripEvent tea = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Tea", null,
                next.getStartDate(), next.getStartDate().plusHours(1), new ArrayList<>(), null);
        next.getTripEvents().add(lunch);
        next.getTripEvents().add(tea);
        Assert.assertTrue(dao.saveTrip(next));
        final Trip same = savedTrip("Same note", 50, 60, org, keeper);
        final TripEvent walk = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Walk", null,
                same.getStartDate(), same.getStartDate().plusHours(1), new ArrayList<>(), null);
        walk.getPrivNotes().put(dup.getId(), "slow pace");
        walk.getPrivNotes().put(keeper.getId(), "slow pace");
        same.getTripEvents().add(walk);
        Assert.assertTrue(dao.saveTrip(same));
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Finding line = inventory.finding("TRIP:" + next.getId());
        Assert.assertEquals(line.getLabel(), "Event notes: Keeper goes");
        Assert.assertFalse(line.isConflict(), "not a line both have");
        Assert.assertEquals(line.getDefaultChoice(), PersonRemovalCommands.MOVE, "the default keeps the note");
        Assert.assertFalse(item(line, "Keeper goes").isBoth());
        Assert.assertTrue(line.choice(PersonRemovalCommands.MOVE).getNote().endsWith("this does not register "
                + called() + " or add them to the roster."), line.choice(PersonRemovalCommands.MOVE).getNote());
        Assert.assertNull(inventory.finding("TRIP:" + same.getId()), "nothing to gain, so no line");

        final PersonRemovalCommands blind = Mockito.spy(removal);
        Mockito.doReturn(false).when(blind).callerReachesOrg(org.getId().getValue());
        final Finding refused = blind.mergeInventory(dup.getId(), keeper.getId()).finding("TRIP:" + next.getId());
        Assert.assertTrue(refused.isBlocking(), "out of reach it refuses, as every decision there does");

        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper)).isOk());
        final Trip after = dao.getTrip(next.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(after.getTripEvent(lunch.getId()).getPrivNotes().get(keeper.getId()), "aisle\nno nuts");
        Assert.assertTrue(after.getTripEvents().stream().noneMatch(event -> PersonRemovalCommands.names(
                event.getParticipants(), keeper.getId())), "no sign-up is made");
        Assert.assertEquals(after.getPeople(), List.of(keeper.getId()));
        Assert.assertEquals(removal.liveRegistration(next.getId(), keeper.getId()).orElseThrow().getStatus(),
                Registration.Status.PENDING, "the keeper's registration is as it was");
    }

    /** Every answer on an upcoming trip's line says what it does to each person, as the past trips' answers do. */
    @Test
    public void everyUpcomingTripAnswerSaysWhatItDoes() throws IOException {
        final Trip theirs = savedTrip("Theirs next", 30, 40, org, dup);
        register(theirs, dup, Registration.Status.CONFIRMED);
        final Trip twice = savedTrip("Twice next", 50, 60, org, dup, keeper);
        register(twice, dup, Registration.Status.CONFIRMED);
        register(twice, keeper, Registration.Status.CONFIRMED);
        final Trip places = savedTrip("Places next", 70, 80, org, dup, keeper);
        final PersonInventory inventory = asSiteAdmin();

        final Finding alone = inventory.finding("TRIP:" + theirs.getId());
        Assert.assertTrue(alone.choice(PersonRemovalCommands.MOVE).getNote().startsWith(called()
                + " gets whatever they are missing on this trip"), alone.choice(PersonRemovalCommands.MOVE).getNote());
        Assert.assertEquals(alone.choice(PersonRemovalCommands.DROP).getNote(), "The registration, roster place, "
                + "event sign-ups and event notes of the person going away are deleted with them, and " + called()
                + " does not take them over.");
        final Finding both = inventory.finding("TRIP:" + twice.getId());
        Assert.assertEquals(both.choice(PersonRemovalCommands.DROP).getNote(), called() + "'s registration and "
                + "answers stay as they are. Whatever the person going away has on this trip (registration, roster "
                + "place, event sign-ups, event notes) is deleted with them.");
        Assert.assertEquals(both.choice(PersonRemovalCommands.USE).getNote(), called() + "'s own registration for "
                + "this trip is deleted first, with its answers, and the registration of the person going away "
                + "takes its place.");
        final Finding seats = inventory.finding("TRIP:" + places.getId());
        Assert.assertEquals(seats.choice(PersonRemovalCommands.DROP).getNote(), called() + "'s place on this trip "
                + "stays as it is. Whatever the person going away has on this trip (roster place, event sign-ups, "
                + "event notes) is deleted with them.");
        Assert.assertNotNull(seats.choice(PersonRemovalCommands.MOVE).getNote());
        for (final Finding each : List.of(alone, both, seats)) {
            Assert.assertTrue(each.getChoices().stream().noneMatch(choice -> choice.getNote() == null), each.getKey());
        }
    }

    /**
     * A coordinator role passes on an upcoming trip too, whatever is picked there ("Cancel it" included), so that
     * line says so. And where the sheet said a role passes, a merge that may no longer pass it on stops before the
     * duplicate is removed: the answer is no on any doubt, and going on would drop the role and report success.
     */
    @Test
    public void aRoleThatPassesIsNamedOnAnUpcomingTripAndNeverDroppedSilently() throws IOException {
        final Trip next = savedTrip("Led next", 30, 40, org, dup);
        next.addDirectorId(dup.getId());
        Assert.assertTrue(dao.saveTrip(next));
        register(next, dup, Registration.Status.CONFIRMED);
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("TRIP:" + next.getId()).getWhy(), "Whatever you choose, " + called()
                + " takes this person's coordinator role (director or facilitator) on this trip.");
        Assert.assertEquals(inventory.getRoleTrips(), java.util.Set.of(next.getId()));

        final PersonRemovalCommands blind = Mockito.spy(removal);
        Mockito.doReturn(false).when(blind).callerManagesTrip(Mockito.any());
        final IOException stop = Assert.expectThrows(IOException.class, () -> new PersonMerge(blind, dup, keeper,
                inventory, RemovalFixtures.answered(inventory, Map.of(), null), actor(keeper)).run());
        Assert.assertTrue(stop.getMessage().contains("coordinator role could not be passed on"), stop.getMessage());
        // Stopped before the first write for the trip: with the registration moved and the roster not, the re-run
        // would see both registered, offer no move, and leave the keeper registered with no place.
        Assert.assertTrue(dao.getRegistration(next.getId(), keeper.getId(), Cached.NO).isEmpty(), "nothing half moved");
        Assert.assertFalse(dao.getTrip(next.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()));
        final PersonInventory again = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(again.finding("TRIP:" + next.getId()).getDefaultChoice(), PersonRemovalCommands.MOVE,
                "the re-run still offers the move");
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(again, Map.of(), null),
                "merge", actor(keeper)).isOk(), "the re-run finishes");
        final Trip after = dao.getTrip(next.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(after.getDirectorIds().contains(keeper.getId()));
        Assert.assertTrue(after.getPeople().contains(keeper.getId()));
        Assert.assertTrue(removal.liveRegistration(next.getId(), keeper.getId()).isPresent());
    }

    private boolean asksAboutPastTrips() {
        return asSiteAdmin().finding("TRIPS_PAST").isHasChoices();
    }

    @Test
    public void aRoomSaysWhetherTheBedMovesOrIsFreed() throws IOException {
        room(savedTrip("Shared room", -40, -30, org, dup, keeper), dup, keeper);
        room(savedTrip("Free bed", -60, -50, org, dup), dup);
        final Trip apart = savedTrip("Two rooms", -80, -70, org, dup, keeper);
        room(apart, dup);
        room(apart, keeper);
        final PersonInventory inventory = asSiteAdmin();
        final Finding rooms = inventory.finding("ROOMS_PAST");
        final Finding freed = inventory.finding("ROOMS_PAST_FREED");
        Assert.assertEquals(freed.getFate(), PersonInventory.Fate.DELETE, "not listed as kept");
        Assert.assertEquals(freed.getWhy(), called() + " already has a bed on those nights.");
        Assert.assertEquals(rooms.getItems().size(), rooms.getCount());
        Assert.assertEquals(item(rooms, "Shared room").getKeeperHas(), "Sleeps in this room");
        Assert.assertEquals(item(rooms, "Free bed").getKeeperHas(), "No bed on these nights");
        Assert.assertEquals(item(freed, "Two rooms").getKeeperHas(), "Already has another bed on one of these nights");
        Assert.assertEquals(item(freed, "Two rooms").getDuplicateHas(), "Sleeps in this room; this bed is freed");
    }

    /** Only what changes: an organization both people are in adds nothing, so it is neither counted nor listed. */
    @Test
    public void onlyAnOrganizationTheKeeperJoinsIsListed() throws IOException {
        Assert.assertNull(asSiteAdmin().finding("ORG_MEMBERSHIPS"), "both are in the only one");
        final Organization other = savedOrg("Joined org", null, null);
        join(dup, other);
        final Finding orgs = asSiteAdmin().finding("ORG_MEMBERSHIPS");
        Assert.assertEquals(orgs.getCount(), 1);
        Assert.assertEquals(orgs.getItems().stream().map(Item::getLabel).toList(), List.of(other.getName()));
        Assert.assertEquals(orgs.getWhy(), called() + " joins any of these they are not already in.");
        Assert.assertFalse(orgs.isCompared(), "a plain list");
    }

    /** The duplicate's admin seat does not wait on a membership line, which is not there when both are members. */
    @Test
    public void anAdminSeatPassesWhereBothAreMembers() throws IOException {
        final Organization run = savedOrg("Run org", null, dup);
        join(dup, run);
        join(keeper, run);
        final PersonInventory inventory = asSiteAdmin();
        Assert.assertNull(inventory.finding("ORG_MEMBERSHIPS"));
        final PersonRemovalCommands.Outcome outcome = commands(TenancyFixtures.asSiteAdmin()).merge(dup.getId(),
                keeper.getId(), RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertTrue(dao.getOrganization(run.getId(), Cached.NO).orElseThrow().isAdmin(keeper.getId()));
    }

    /**
     * Whether the keeper is in an organization the caller does not administer is not told by the line's absence. Only
     * an admin's own record gets this far: anyone else's in such an organization is refused before anything is listed.
     */
    @Test
    public void anOrganizationOutOfReachIsCountedEitherWay() throws IOException {
        final Organization theirs = savedOrg("Unseen org", null, null);
        final Person admin = peopleAdmin();
        join(admin, theirs);
        final PersonRemovalCommands scoped = commands(TenancyFixtures.orgsFor(admin));
        final Finding apart = scoped.mergeInventory(admin.getId(), keeper.getId()).finding("ORG_MEMBERSHIPS");
        join(keeper, theirs);
        final Finding together = scoped.mergeInventory(admin.getId(), keeper.getId()).finding("ORG_MEMBERSHIPS");
        Assert.assertEquals(apart.getCount(), 1);
        Assert.assertEquals(together, apart);
    }

    /** The Values step has shown the profile already, and the sign-in line is a sentence with no count before it. */
    @Test
    public void aMergeDoesNotRepeatTheProfileAndNamesTheSignInPlainly() throws IOException {
        final String email = "signin" + RandomData.genAlpha(8).toLowerCase(java.util.Locale.ROOT) + "@example.com";
        dup.setEmail(email);
        Assert.assertTrue(dao.savePerson(dup));
        Assert.assertTrue(dao.createCreds(email).isPresent());
        final PersonInventory merge = asSiteAdmin();
        Assert.assertNull(merge.finding("PROFILE"));
        final PersonInventory removal = commands(TenancyFixtures.asSiteAdmin()).inventory(dup.getId());
        Assert.assertNotNull(removal.finding("PROFILE"), "a plain removal still says so");
        final Finding login = merge.finding("LOGIN");
        Assert.assertEquals(login.getLabel(), "The email / username \"" + email + "\" will be removed.");
        Assert.assertFalse(merge.counted(login));
        Assert.assertTrue(removal.counted(removal.finding("LOGIN")));
    }

    @Test
    public void moneyRowsSayWhatTheyWereAndNeverMarkBoth() throws IOException {
        for (final Transaction.TransactionType type : Transaction.TransactionType.values()) {
            RemovalFixtures.transaction(dup, org, type, 25f, "Up " + type);
            RemovalFixtures.transaction(dup, org, type, -25f, "Down " + type);
        }
        RemovalFixtures.transaction(dup, org, Transaction.TransactionType.Payment, 7f, null);
        final StoreOrder order = new StoreOrder();
        order.setOrderId(RandomData.genAlpha(12));
        order.setOrderNumber("A-17");
        order.setOrgId(org.getId().getValue());
        order.setBuyerId(dup.getId());
        order.setCreatedAt(LocalDateTime.now());
        order.setTotalCents(1250L);
        Assert.assertTrue(dao.saveStoreOrder(order));

        final PersonInventory inventory = asSiteAdmin();
        final Finding rows = inventory.finding("TRANSACTIONS");
        Assert.assertEquals(rows.getItems().size(), rows.getCount());
        final Map<String, String> kinds = Map.of("Up Bill", "Credit", "Down Bill", "Charge", "Up Payment", "Payment",
                "Down Payment", "Refund", "Up Donation", "Donation", "Down Donation", "Donation");
        for (final Map.Entry<String, String> kind : kinds.entrySet()) {
            final Item row = item(rows, kind.getKey());
            Assert.assertTrue(row.getNote().startsWith(kind.getValue() + " of $25.00 · "), row.getNote());
            Assert.assertTrue(row.getNote().endsWith(org.getName()), row.getNote());
            Assert.assertNull(row.getKeeperHas());
        }
        Assert.assertNotNull(item(rows, "Payment of $7.00"), "a row with no category is named by its amount");
        Assert.assertTrue(item(inventory.finding("STORE_ORDERS"), "Store order A-17").getNote()
                .startsWith("$12.50 · "));
    }

    /**
     * Administering an organization's people shows none of its money. Every line, check and choice is the one a
     * finance viewer gets, so the merge runs the same; only the amounts are left to an Org Finance Viewer there.
     */
    @Test
    public void amountsTakeOrgFinanceViewerAndTheMergeRunsWithoutThem() throws IOException {
        RemovalFixtures.transaction(dup, org, Transaction.TransactionType.Bill, -40f, "Deposit");
        RemovalFixtures.transaction(dup, org, Transaction.TransactionType.Payment, 7f, null);
        final StoreOrder order = new StoreOrder();
        order.setOrderId(RandomData.genAlpha(12));
        order.setOrderNumber("B-21");
        order.setOrgId(org.getId().getValue());
        order.setBuyerId(dup.getId());
        order.setCreatedAt(LocalDateTime.now());
        order.setTotalCents(1250L);
        Assert.assertTrue(dao.saveStoreOrder(order));
        final String hidden = "the amount takes Org Finance Viewer";
        final Person admin = peopleAdmin();
        // Finance Viewer of another organization reads nothing of this one.
        final Organization books = savedOrg("Other books", null, null);
        join(admin, books);
        TenancyFixtures.grant(books, admin, PrivilegeCommands.VIEW_FINANCES);
        final PersonRemovalCommands scoped = commands(TenancyFixtures.orgsFor(admin));

        final PersonInventory inventory = scoped.mergeInventory(dup.getId(), keeper.getId());
        final Finding rows = inventory.finding("TRANSACTIONS");
        Assert.assertTrue(rows.isHasChoices() && !rows.isBlocking(), "asked, as a finance viewer is");
        Assert.assertEquals(rows.getItems().size(), 2, "both rows are listed");
        Assert.assertTrue(item(rows, "Deposit").getNote().startsWith("Charge (" + hidden + ") · "),
                item(rows, "Deposit").getNote());
        Assert.assertNotNull(item(rows, "Payment (" + hidden + ")"));
        Assert.assertTrue(item(inventory.finding("STORE_ORDERS"), "Store order B-21").getNote()
                .startsWith(hidden + " · "));
        Assert.assertFalse(inventory.toString().contains("$"), "an amount: " + inventory);
        final PersonRemovalCommands.MergePlan plan = RemovalFixtures.answered(inventory, Map.of(), null);
        final PersonRemovalCommands.BalanceLine line = scoped.balancesAfter(inventory, plan).getFirst();
        Assert.assertEquals(line.getOrgName(), org.getName(), "the organization still has its line");
        Assert.assertEquals(line.getState(), "hidden", "owed or credit is the balance's sign");
        Assert.assertEquals(line.getAfterText(), hidden);
        Assert.assertEquals(line.getAfterCents(), 0L, "no figure travels with the line");

        final Person viewer = peopleAdmin();
        TenancyFixtures.grant(org, viewer, PrivilegeCommands.VIEW_FINANCES);
        final PersonRemovalCommands reading = commands(TenancyFixtures.orgsFor(viewer));
        final PersonInventory read = reading.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertTrue(item(read.finding("TRANSACTIONS"), "Deposit").getNote().startsWith("Charge of $40.00 · "));
        Assert.assertNotNull(item(read.finding("TRANSACTIONS"), "Payment of $7.00"));
        Assert.assertTrue(item(read.finding("STORE_ORDERS"), "Store order B-21").getNote().startsWith("$12.50 · "));
        final PersonRemovalCommands.BalanceLine shown = reading.balancesAfter(read, plan).getFirst();
        Assert.assertEquals(shown.getState(), "owed");
        Assert.assertEquals(shown.getAfterText(), "$33.00");
        Assert.assertEquals(read.getFindings().stream().map(Finding::getKey).toList(),
                inventory.getFindings().stream().map(Finding::getKey).toList(), "the same lines either way");

        final PersonRemovalCommands.Outcome outcome = scoped.merge(dup.getId(), keeper.getId(), plan, "merge",
                actor(admin));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertEquals(PersonRemovalCommands.balancesByOrg(scoped.transactionsOf(keeper.getId()))
                .get(org.getId().getValue()), Long.valueOf(-3300L), "the rows were re-filed under the keeper");
    }

    @Test
    public void aChatIsCountedOnceAndNeverQuoted() throws IOException {
        final Trip joined = savedTrip("Joined chat", -40, -30, org, dup, keeper);
        final Trip left = savedTrip("Left chat", -40, -30, org, dup, keeper);
        final Trip fresh = savedTrip("Fresh chat", -40, -30, org, dup);
        final Trip stale = savedTrip("Stale chat", -40, -30, org);
        for (final Trip trip : List.of(joined, left, fresh, stale)) {
            membership(trip, dup, true);
        }
        membership(joined, keeper, true);
        membership(left, keeper, false);
        dao.addGuestChatChannel(dup.getId(), ChatChannel.Id.forTrip(fresh.getId()));
        final ChatChannel.Id gone = ChatChannel.Id.forTrip("gone-" + RandomData.genAlpha(6));
        dao.addGuestChatChannel(dup.getId(), gone);
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(ChatChannel.Id.forSupport(), dup.getId(),
                Instant.now())));
        RemovalFixtures.sent(chat, joined, dup, "A private word");
        Assert.assertTrue(dao.saveMedia(picture(ChatPhotos.slotFor(joined.getId()), "Album", org)));

        final PersonInventory inventory = asSiteAdmin();
        final Finding chats = inventory.finding("CHAT_MEMBERSHIPS");
        Assert.assertEquals(chats.getCount(), 6, "a guest's chat has two rows and is one chat");
        Assert.assertEquals(chats.getItems().size(), chats.getCount());
        Assert.assertTrue(item(chats, "Joined chat").isBoth());
        Assert.assertTrue(item(chats, "Left chat").getKeeperHas().endsWith("not added back"));
        Assert.assertEquals(item(chats, "Fresh chat").getKeeperHas(), "Not in this chat yet");
        Assert.assertEquals(item(chats, "Stale chat").getKeeperHas(), "Not in this chat, and not added",
                "a plain row on a trip neither of them has any standing on: no choice can pass it on");
        Assert.assertNotNull(item(chats, "Support"));
        Assert.assertEquals(item(chats, "(unknown trip)").getDuplicateHas(), "No longer in this chat",
                "a guest row outlives leaving the chat");
        Assert.assertEquals(item(chats, "(unknown trip)").getKeeperHas(), "Not in this chat, and not added");

        final Finding words = inventory.finding("CHAT");
        Assert.assertEquals(words.getItems().stream().map(Item::getNote).toList(),
                List.of("Messages and comments: 1", "Album photos: 1"));
        Assert.assertFalse(words.toString().contains("A private word"), "how many, never what");
    }

    @Test
    public void recordsSayWhatWasSignedAndSent() throws IOException {
        final Trip trip = savedTrip("Signed trip", -40, -30, org, dup, keeper);
        sign(trip, dup, "w-both", "Release");
        sign(trip, keeper, "w-both", "Release");
        sign(trip, dup, "w-only", "Medical form");
        Assert.assertTrue(dao.claimReminderSend(ReminderSend.builder().tripId(trip.getId()).reminderId("r1")
                .sendDate(LocalDate.now()).personId(dup.getId()).subject("Pack your bags").at(Instant.now()).build()));
        final PersonInventory inventory = asSiteAdmin();
        final Finding waivers = inventory.finding("WAIVERS");
        Assert.assertTrue(item(waivers, "Release").isBoth());
        Assert.assertEquals(item(waivers, "Release").getKeeperHas(), item(waivers, "Release").getDuplicateHas());
        Assert.assertEquals(item(waivers, "Medical form").getKeeperHas(), "Not signed");
        Assert.assertTrue(item(waivers, "Medical form").getDuplicateHas().startsWith("Signed "));
        Assert.assertTrue(item(inventory.finding("REMINDER_SENDS"), "Pack your bags").getNote()
                .startsWith("Signed trip · "));
    }

    @Test
    public void theFamilyNamesItsOtherMembers() throws IOException {
        final Person manager = saved("Manager");
        final Family family = new Family(null, new ArrayList<>(List.of(dup.getId(), keeper.getId(), manager.getId())),
                new ArrayList<>(List.of(manager.getId())), manager.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(dup, family);
        setFamily(keeper, family);
        final Finding found = asSiteAdmin().finding("FAMILY");
        Assert.assertEquals(found.getItems().size(), 2, "not the duplicate's own name");
        Assert.assertEquals(item(found, PersonRemovalCommands.displayName(manager)).getNote(), "Manages the family");
        Assert.assertEquals(item(found, name()).getNote(), "Already in this family");
    }

    @Test
    public void aPrivilegeSaysWhereItHoldsAndWhetherTheKeeperHasIt() throws IOException {
        final Trip trip = savedTrip("Managed trip", 30, 40, org, dup);
        privilege(PrivilegeCommands.TRIP_VIEW, trip.getId(), dup, keeper);
        privilege(PrivilegeCommands.PEOPLE_ADMIN, org.getId().getValue(), dup);
        privilege("itemsTestGlobal", null, dup);
        final Optional<Privilege> stored = dao.getPrivilege(PrivilegeCommands.CONFIG_ADMIN, Cached.NO);
        privilege(PrivilegeCommands.CONFIG_ADMIN, null, dup);
        final Finding held;
        try {
            held = asSiteAdmin().finding("PRIVILEGES");
        } finally {
            // One row for the whole suite: other tests read who holds it.
            Assert.assertTrue(dao.savePrivilege(stored.orElseGet(() -> new Privilege(PrivilegeCommands.CONFIG_ADMIN,
                    "test", List.of()))));
        }
        Assert.assertEquals(held.getItems().size(), held.getCount());
        final Map<String, Item> byScope = new java.util.HashMap<>();
        held.getItems().forEach(each -> byScope.put(each.getNote(), each));
        Assert.assertEquals(byScope.get("Managed trip").getKeeperHas(), "Has this one");
        Assert.assertEquals(byScope.get(org.getName()).getKeeperHas(), "Does not have this one");
        Assert.assertEquals(item(held, "itemsTestGlobal").getNote(), "Whole site");
        Assert.assertEquals(item(held, "Settings Admin").getNote(), "Whole site", "by name, not configAdmin");
    }

    @Test
    public void whatTheyMadeAndSavedIsNamedByKind() throws IOException {
        final Trip trip = savedTrip("Booked trip", -40, -30, org, keeper);
        final Reservation booked = room(trip, keeper);
        booked.setCreatedBy(dup.getId());
        Assert.assertTrue(dao.saveReservation(booked));
        Assert.assertTrue(dao.saveMedia(picture("library", "Chapel", org)));
        Assert.assertTrue(dao.saveMedia(picture("library", " ", org)));
        passkey("Blue phone", 1_700_000_000L);
        passkey(null, 1_700_000_000L);
        final DataId sharedTodo = DataId.newInstance();
        savedData(dup, sharedTodo, TodoStatus.TODO_PERSON_DATA_VALUE_TYPE);
        savedData(keeper, sharedTodo, TodoStatus.TODO_PERSON_DATA_VALUE_TYPE);
        savedData(dup, DataId.newInstance(), "Note");
        savedData(dup, PushDevices.PUSH_DEVICES_ID, PushDevices.PUSH_DEVICES_TYPE);
        final Person blocked = saved("Blocked");
        join(blocked, org);
        Assert.assertTrue(new BlockListCommands().block(dup.getId(), blocked.getId()).ok());

        final PersonInventory inventory = asSiteAdmin();
        final Finding created = inventory.finding("CREATED");
        Assert.assertEquals(created.getItems().size(), created.getCount());
        Assert.assertTrue(item(created, "Booked trip").getNote().startsWith("Lodging reservation: "));
        Assert.assertTrue(item(created, "Chapel").getNote().startsWith("Picture, added "));
        Assert.assertNotNull(item(created, "Picture with no title"));
        Assert.assertEquals(item(inventory.finding("DEVICES"), "Blue phone").getNote(), "Passkey, added Nov 14, 2023");
        Assert.assertNotNull(item(inventory.finding("DEVICES"), "Unnamed passkey"));

        final Finding data = inventory.finding("PERSON_DATA");
        Assert.assertEquals(item(data, "To-do progress").getDuplicateHas(), "1 saved");
        Assert.assertEquals(item(data, "To-do progress").getKeeperHas(), "Has 1 of these, and keeps their own");
        Assert.assertEquals(item(data, "Private notes and other saved details").getKeeperHas(), "Has none of these");
        Assert.assertNotNull(item(data, "App notification phones and choices"));
        final PersonInventory.Item blocks = item(data, "The people this person blocks");
        Assert.assertEquals(blocks.getKeeperHas(), "Keeps their own; combining adds these", "true of either choice");
        Assert.assertEquals(blocks.getDuplicateHas(), "Saved");
        Assert.assertFalse(data.toString().contains("secret words"), "the kind, never the content");
        Assert.assertFalse(data.toString().contains("Blocked"), "nor who is blocked");
    }

    /** Rows of an organization the caller does not administer are counted, and nothing about them is named. */
    @Test
    public void anItemOutOfReachIsOnlyCounted() throws IOException {
        final Organization theirs = savedOrg("Unseen org", null, null);
        final Trip mine = savedTrip("Seen trip", -40, -30, org, dup);
        final Trip unseen = savedTrip("Unseen trip", -40, -30, theirs, dup);
        membership(unseen, dup, true);
        RemovalFixtures.transaction(dup, theirs, Transaction.TransactionType.Payment, 10f, "Unseen payment");
        RemovalFixtures.transaction(dup, org, Transaction.TransactionType.Payment, 20f, "Seen payment");
        final Trip next = savedTrip("Unseen next trip", 30, 40, theirs, dup, keeper);
        RemovalFixtures.room(next, dup);
        onlyInOrg(dup);
        final Person stranger = saved("Unseenperson");
        join(stranger, theirs);
        final Family family = new Family(null, new ArrayList<>(List.of(dup.getId(), stranger.getId())),
                new ArrayList<>(List.of(stranger.getId())), stranger.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(dup, family);
        final Person admin = peopleAdmin();

        final PersonInventory inventory = commands(TenancyFixtures.orgsFor(admin))
                .mergeInventory(dup.getId(), keeper.getId());
        final Finding past = inventory.finding("TRIPS_PAST");
        Assert.assertEquals(past.getCount(), 2);
        Assert.assertEquals(past.getItems().stream().map(Item::getLabel).toList(),
                List.of(mine.getTitle(), "1 more that you do not have access to"));
        for (final String key : List.of("CHAT_MEMBERSHIPS", "TRANSACTIONS", "FAMILY")) {
            Assert.assertEquals(inventory.finding(key).getItems().getLast().getLabel(),
                    "1 more that you do not have access to", key);
        }
        Assert.assertEquals(inventory.finding("TRIP:" + next.getId()).getLabel(),
                "Registration: a trip you do not have access to");
        Assert.assertEquals(inventory.finding("ROOM:" + next.getId()).getLabel(),
                "Room assignment: a trip you do not have access to");
        for (final Finding each : inventory.getFindings()) {
            Assert.assertFalse(each.toString().contains("Unseen"), "named: " + each);
        }
        final List<PersonRemovalCommands.BalanceLine> balances = commands(TenancyFixtures.orgsFor(admin))
                .balancesAfter(inventory, RemovalFixtures.answered(inventory, Map.of(), null));
        Assert.assertEquals(balances.stream().map(PersonRemovalCommands.BalanceLine::getOrgName).toList(),
                List.of(org.getName()), "no balance of an organization they do not administer");
    }

    /**
     * A choice that would decide something of an organization the caller has no reach over refuses the merge, whatever
     * the kind of data, says to ask a site admin, and reads the same whether or not the keeper has it too.
     */
    @Test
    public void aDecisionOutOfReachRefusesTheMerge() throws IOException {
        final Organization theirs = savedOrg("Unseen org", null, null);
        final Trip next = savedTrip("Unseen next trip", 30, 40, theirs, dup, keeper);
        register(next, keeper, Registration.Status.PENDING);
        register(next, dup, Registration.Status.CONFIRMED);
        room(next, keeper);
        final Reservation bed = room(next, dup);
        final Trip past = savedTrip("Unseen past trip", -40, -30, theirs, dup, keeper);
        final Reservation shared = room(past, dup, keeper);
        RemovalFixtures.lodgingBill(shared, dup, theirs, -130f);
        RemovalFixtures.lodgingBill(shared, keeper, theirs, -130f);
        shared.setCreatedBy(dup.getId());
        Assert.assertTrue(dao.saveReservation(shared));
        membership(past, dup, true);
        RemovalFixtures.sent(chat, past, dup, "Unseen word");
        final StoreOrder order = new StoreOrder();
        order.setOrderId(RandomData.genAlpha(12));
        order.setOrgId(theirs.getId().getValue());
        order.setBuyerId(dup.getId());
        order.setCreatedAt(LocalDateTime.now());
        order.setTotalCents(1250L);
        Assert.assertTrue(dao.saveStoreOrder(order));
        onlyInOrg(dup);
        onlyInOrg(keeper);
        final Person admin = peopleAdmin();
        final PersonRemovalCommands scoped = commands(TenancyFixtures.orgsFor(admin));

        final PersonInventory inventory = scoped.mergeInventory(dup.getId(), keeper.getId());
        final List<String> refused = List.of("TRIP:" + next.getId(), "ROOM:" + next.getId(), "ROOM:" + past.getId(),
                "TRIPS_PAST", "TRANSACTIONS", "STORE_ORDERS", "CHAT", "CHAT_MEMBERSHIPS", "CREATED");
        Assert.assertEquals(inventory.getBlockers().stream().map(Finding::getKey).sorted().toList(),
                refused.stream().sorted().toList());
        for (final Finding each : inventory.getBlockers()) {
            assertAsksASiteAdmin(each);
        }
        Assert.assertNull(inventory.finding("ROOMS_PAST"), "no bed there moves either");
        Assert.assertFalse(inventory.toString().contains("Unseen"), "named: " + inventory);
        // With its point: the random ids in here can hold "130" too.
        Assert.assertFalse(inventory.toString().contains("130."), "an amount: " + inventory);

        final Person apart = saved("Elsewhere");
        join(apart, org);
        Assert.assertEquals(scoped.mergeInventory(dup.getId(), apart.getId()).getBlockers(), inventory.getBlockers(),
                "nothing says whether the person who stays is there too");

        final PersonRemovalCommands.Outcome outcome = scoped.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(admin));
        Assert.assertFalse(outcome.isOk());
        Assert.assertEquals(dao.getRegistration(next.getId(), dup.getId(), Cached.NO).orElseThrow().getStatus(),
                Registration.Status.CONFIRMED, "the better registration is still there");
        Assert.assertTrue(dao.getReservations(next.getId(), Cached.NO).stream()
                .anyMatch(each -> each.getId().equals(bed.getId()) && each.occupies(dup.getId())));
        Assert.assertEquals(asSiteAdmin().getBlockers(), List.of(), "a site admin decides each of them");
    }

    /** The support chat and a library picture may belong to no organization: no organization's decision is taken. */
    @Test
    public void whatIsTheSitesOwnRefusesNothing() throws IOException {
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(ChatChannel.Id.forSupport(), dup.getId(),
                Instant.now())));
        Assert.assertTrue(dao.saveMedia(picture("library", "Site picture", null)));
        final PersonInventory inventory = commands(TenancyFixtures.orgsFor(peopleAdmin()))
                .mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.getBlockers(), List.of());
        for (final String key : List.of("CHAT_MEMBERSHIPS", "CREATED")) {
            Assert.assertTrue(inventory.finding(key).isHasChoices(), key);
            Assert.assertEquals(inventory.finding(key).getItems().getLast().getLabel(),
                    "1 more that you do not have access to", key);
        }
    }

    private static void assertAsksASiteAdmin(final Finding refusal) {
        Assert.assertEquals(refusal.getCheck(), PersonInventory.Check.REACH, refusal.getKey());
        Assert.assertEquals(refusal.getWhy(), "This involves an organization you do not have access to, so you cannot "
                + "decide it here. Ask a site admin to do this.", refusal.getKey());
        Assert.assertFalse(refusal.isHasChoices(), refusal.getKey());
        Assert.assertFalse(refusal.isConflict(), refusal.getKey());
        Assert.assertNull(refusal.getDetail(), refusal.getKey());
        Assert.assertNull(refusal.getFixUrl(), refusal.getKey());
    }

    /** They have left every other organization: the fixture enrolls a trip's roster, and reach is membership now. */
    private void onlyInOrg(final Person person) throws IOException {
        final Person fresh = dao.getPerson(person.getId(), Cached.NO).orElseThrow();
        fresh.setOrgIds(new ArrayList<>(List.of(org.getId())));
        Assert.assertTrue(dao.savePerson(fresh));
    }

    /**
     * A privilege passes to the keeper only in a site admin's merge; for anyone else the Privileges line is fixed
     * and they stay behind. So a chat only the duplicate's {@code tripView} would have opened is already known not
     * to be added, and the sheet must not promise it beside "Add ... to the chats they are missing".
     */
    @Test
    public void aChatOnlyAPrivilegeCouldPassOnIsPromisedOnlyToSomeoneWhoCanMoveIt() throws IOException {
        final Trip viewed = savedTrip("Viewed chat", -40, -30, org);
        membership(viewed, dup, true);
        Assert.assertTrue(dao.savePrivilege(new Privilege(Privilege.idFor(PrivilegeCommands.TRIP_VIEW, viewed.getId()),
                "test", new ArrayList<>(List.of(dup.getId())))));

        Assert.assertEquals(item(asSiteAdmin().finding("CHAT_MEMBERSHIPS"), "Viewed chat").getKeeperHas(),
                "Not in this chat yet", "a site admin may give the privilege, and the chat with it");
        final PersonInventory scoped = commands(TenancyFixtures.orgsFor(peopleAdmin()))
                .mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(item(scoped.finding("CHAT_MEMBERSHIPS"), "Viewed chat").getKeeperHas(),
                "Not in this chat, and not added");
    }

    private Person peopleAdmin() throws IOException {
        final Person admin = saved("Admin");
        join(admin, org);
        TenancyFixtures.grantPeopleAdmin(org, admin);
        return admin;
    }

    @Test
    public void aReachThatCannotBeDecidedIsANo() {
        final OrgCommands failing = Mockito.mock(OrgCommands.class);
        Mockito.when(failing.canViewOrgPeople(Mockito.any())).thenThrow(new IllegalStateException("no store"));
        Assert.assertFalse(commands(failing).callerReachesOrg(org.getId().getValue()));
        Assert.assertFalse(commands(failing).callerReachesOrg(""), "no organization is a site admin's only");
        Assert.assertFalse(commands(failing).callerReadsMoney(org.getId().getValue()), "and so is an amount");
        Assert.assertFalse(commands(TenancyFixtures.orgsFor(keeper)).callerReadsMoney(null));
    }

    /** A plain removal lists counts only. */
    @Test
    public void onlyAMergeHasItems() throws IOException {
        savedTrip("Kept trip", -40, -30, org, dup);
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());
        for (final Finding each : removal.inventory(dup.getId()).getFindings()) {
            Assert.assertEquals(each.getItems(), List.of(), each.getKey());
        }
        Assert.assertFalse(removal.mergeInventory(dup.getId(), keeper.getId()).finding("TRIPS_PAST").getItems()
                .isEmpty());
    }

    // ------------------------------------------------------------------ helpers

    private PersonRemovalCommands commands(final OrgCommands orgs) {
        return new PersonRemovalCommands(() -> orgs, () -> chat,
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
    }

    private PersonInventory asSiteAdmin() {
        return commands(TenancyFixtures.asSiteAdmin()).mergeInventory(dup.getId(), keeper.getId());
    }

    private String name() {
        return PersonRemovalCommands.displayName(keeper);
    }

    /** What a button or a note calls the keeper: their email, which the fixture gives each person their own. */
    private String called() {
        return PersonRemovalCommands.sheetName(keeper, dup);
    }

    private static Item item(final Finding finding, final String label) {
        return finding.getItems().stream().filter(each -> each.getLabel().equals(label)).findFirst()
                .orElseThrow(() -> new AssertionError(label + " is not in " + finding.getItems()));
    }

    private void membership(final Trip trip, final Person person, final boolean joined) throws IOException {
        final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(person));
        final ChatMembership row = ChatMembership.joining(channel.getId(), person.getId(), Instant.now());
        Assert.assertTrue(dao.saveChatMembership(joined ? row : row.withRemoved(Instant.now(), "spam", "moderator")));
    }

    private void sign(final Trip trip, final Person person, final String waiverId, final String title)
            throws IOException {
        Assert.assertTrue(dao.saveWaiverAcceptance(WaiverAcceptance.builder().tripId(trip.getId())
                .personId(person.getId()).waiverId(waiverId).version(1).title(title).signerId(person.getId())
                .agreed(true).acceptedAt(Instant.now()).orgId(trip.getOrgId()).build()));
    }

    private void privilege(final String base, final String scope, final Person... holders) throws IOException {
        Assert.assertTrue(dao.savePrivilege(new Privilege(Privilege.idFor(base, scope), "test",
                java.util.Arrays.stream(holders).map(Person::getId).toList())));
    }

    private void passkey(final String label, final long created) {
        final String id = RandomData.genAlpha(16);
        Assert.assertTrue(dao.savePasskey(new PasskeyCredential(id, dup.getId(), dup.getEmail(), "handle", "cose", 0L,
                "internal", label, "example.com", created, created)));
    }

    private void savedData(final Person person, final DataId id, final String type) throws IOException {
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(person.getId()).dataId(id)
                .type(type).content("secret words").build()));
    }

    private MediaItem picture(final String slot, final String title, final Organization owner) {
        return new MediaItem(RandomData.genAlpha(12), "media/" + RandomData.genAlpha(8) + ".jpg", title, null,
                "image/jpeg", 1L, slot, 0, LocalDateTime.now(), dup.getId().getValue(), null, false,
                owner == null ? null : owner.getId().getValue());
    }
}
