package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatDraft;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.reminder.TriggeredSend;
import org.paulsens.trip.reminder.TripTriggers;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.Scheduler;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.RemovalFixtures.actor;
import static org.paulsens.trip.action.RemovalFixtures.join;
import static org.paulsens.trip.action.RemovalFixtures.register;
import static org.paulsens.trip.action.RemovalFixtures.room;
import static org.paulsens.trip.action.RemovalFixtures.saved;
import static org.paulsens.trip.action.RemovalFixtures.savedOrg;
import static org.paulsens.trip.action.RemovalFixtures.savedTrip;
import static org.paulsens.trip.action.RemovalFixtures.sent;

/**
 * A removal narrowed to the trips that hold something of the person ({@code PersonRemovalCommands.onTrips}, for
 * the bulk finish of old records): which trips the search names, that a narrowed sweep visits those and no other
 * while a page's removal still walks every trip, and that nothing a sweep reads of a trip goes unaccounted for.
 */
public class PersonSweepTripsTest {

    private DAO dao;
    private PersonRemovalCommands removal;

    @BeforeMethod
    public void setUp() {
        dao = DAO.getInstance();
        removal = over(dao);
    }

    /** The removal for a site admin, reading and writing through {@code store}. */
    private static PersonRemovalCommands over(final DAO store) {
        return new PersonRemovalCommands(TenancyFixtures::asSiteAdmin,
                () -> new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance) {
            @Override
            protected DAO dao() {
                return store;
            }
        };
    }

    /** One thing a trip can hold of a person. */
    @FunctionalInterface
    private interface Thing {
        void put(Trip trip, Person me, Person other) throws IOException;
    }

    @DataProvider(name = "things")
    public Object[][] things() {
        return new Object[][] {
            {"a place on the roster", (Thing) PersonSweepTripsTest::onRoster},
            {"the director's role", (Thing) PersonSweepTripsTest::asDirector},
            {"a facilitator's role", (Thing) PersonSweepTripsTest::asFacilitator},
            {"an event sign-up", (Thing) PersonSweepTripsTest::signedUp},
            {"a private note on an event", (Thing) PersonSweepTripsTest::noted},
            {"a registration", (Thing) PersonSweepTripsTest::registered},
            {"a canceled registration", (Thing) PersonSweepTripsTest::canceled},
            {"a bed", (Thing) PersonSweepTripsTest::inBed},
            {"a reservation they made for another", (Thing) PersonSweepTripsTest::bookedFor},
            {"a document another signed for them", (Thing) PersonSweepTripsTest::signed},
            {"a document they signed for another", (Thing) PersonSweepTripsTest::signedFor},
            {"a reminder record of theirs, mailed to another's address", (Thing) PersonSweepTripsTest::reminded},
            {"another's reminder that mailed their address", (Thing) PersonSweepTripsTest::mailedFor},
            {"a message waiting to go to them", (Thing) PersonSweepTripsTest::waiting},
            {"a chat row", (Thing) PersonSweepTripsTest::inChat},
            {"the chat row of one who left", (Thing) PersonSweepTripsTest::leftChat},
            {"a trip role", (Thing) PersonSweepTripsTest::privileged},
        };
    }

    /**
     * Each thing alone puts its trip on the list, and the same thing held by somebody else does not. Each case
     * touches one clause of {@code TripFacts.names} and no other, so a clause that is deleted fails its case.
     */
    @Test(dataProvider = "things")
    public void aTripThatHoldsOneThingOfThemIsNamed(final String what, final Thing thing) throws IOException {
        final Person me = saved("Named");
        final Person other = saved("Other");
        final Person third = saved("Third");
        final Organization org = savedOrg("Sweep", null, null);
        join(me, org);
        join(other, org);
        final Trip theirs = savedTrip("Theirs", -30, -20, org, third);
        final Trip anothers = savedTrip("Another's", -30, -20, org, third);
        thing.put(theirs, me, other);
        thing.put(anothers, other, third);

        final PersonRemovalCommands.TripsRead trips = removal.readEveryTrip();
        Assert.assertTrue(trips.ids().containsAll(List.of(theirs.getId(), anothers.getId())));
        Assert.assertEquals(removal.tripsNaming(me, trips), List.of(theirs.getId()), what);
    }

    /**
     * A chat draft and a read mark of somebody with no chat row live in the app's cache alone. A bulk run works
     * with no cache and can neither see nor remove them, so they are not looked for and name no trip.
     */
    @Test
    public void whatLivesInTheCacheAloneNamesNoTrip() throws IOException {
        final Person me = saved("Cached");
        final Organization org = savedOrg("Cache", null, null);
        final Trip trip = savedTrip("Draft", -30, -20, org, saved("Member"));
        final ChatChannel.Id chat = ChatChannel.Id.forTrip(trip.getId());
        Assert.assertTrue(dao.saveChatDraft(chat, me.getId(), new ChatDraft("not sent yet", null, Instant.now())));
        Assert.assertTrue(dao.saveChatCursor(chat, me.getId(), ChatMessage.Id.of(Instant.now().toEpochMilli()),
                null));
        Assert.assertEquals(removal.tripsNaming(me, removal.readEveryTrip()), List.of());
    }

    /**
     * What no count of stored rows shows, asked again after a removal: a message still waiting to go to them, a
     * reminder row of theirs that still holds a name or an address, another's that still mails their address.
     * Each is on a trip of its own, so each clause of {@code TripFacts.owes} decides one trip.
     */
    @Test
    public void whatARemovalOwesOnATripIsGoneAfterIt() throws IOException {
        final Person admin = saved("Admin");
        final Person me = saved("Owing");
        final Person other = saved("Other");
        final Organization org = savedOrg("Owes", null, null);
        final Trip waits = savedTrip("Waits", -30, -20, org, other);
        final Trip theirs = savedTrip("Their row", -30, -20, org, other);
        final Trip anothers = savedTrip("Another's row", -30, -20, org, other);
        final Trip nothing = savedTrip("Nothing", -30, -20, org, other);
        final Trip nameLeft = savedTrip("Name left", -30, -20, org, other);
        final Trip addressLeft = savedTrip("Address left", -30, -20, org, other);
        waiting(waits, me, other);
        reminded(theirs, me, other);
        mailedFor(anothers, me, other);
        reminded(nothing, other, other);
        // A row of theirs is done with only when both the name and the address are gone.
        Assert.assertTrue(dao.saveReminderSend(send(nameLeft, me, "")));
        Assert.assertTrue(dao.saveReminderSend(send(addressLeft, me, other.getEmail())
                .withPersonName(PersonCascade.DELETED_NAME)));
        final List<String> owed = List.of(waits.getId(), theirs.getId(), anothers.getId(), nameLeft.getId(),
                addressLeft.getId());

        final PersonRemovalCommands.TripsRead before = removal.readEveryTrip();
        Assert.assertEquals(sorted(removal.tripsOwing(me, before)), sorted(owed));
        final List<String> named = removal.tripsNaming(me, before);
        Assert.assertEquals(sorted(named), sorted(owed));
        Assert.assertTrue(removal.onTrips(me, named,
                () -> removal.remove(me.getId(), PersonRemovalCommands.DELETE_WORD, actor(admin))).isOk());
        Assert.assertEquals(removal.tripsOwing(me, removal.readEveryTrip()), List.of(), "nothing is left to do");
    }

    private static List<String> sorted(final List<String> ids) {
        return ids.stream().sorted().toList();
    }

    /** An address is compared whole, as the scrub compares it: "ann@" is not "joann@". */
    @Test
    public void anAddressThatOnlyEndsLikeTheirsNamesNoTrip() throws IOException {
        final String tail = RandomData.genAlpha(10).toLowerCase(Locale.ROOT) + "@example.com";
        final Person ann = savedAt("ann." + tail);
        final Person joann = savedAt("jo" + ann.getEmail());
        final Organization org = savedOrg("Address", null, null);
        final Trip trip = savedTrip("Mailed", -30, -20, org, joann);
        Assert.assertTrue(dao.saveReminderSend(send(trip, joann, joann.getEmail())));

        final PersonRemovalCommands.TripsRead trips = removal.readEveryTrip();
        Assert.assertEquals(removal.tripsNaming(ann, trips), List.of());
        Assert.assertEquals(removal.tripsNaming(joann, trips), List.of(trip.getId()));
    }

    /** A trip that does not answer is never "holds nothing of them": the read of every trip fails. */
    @Test
    public void aTripThatCannotBeReadFailsTheRead() throws IOException {
        final Organization org = savedOrg("Unread", null, null);
        final Trip trip = savedTrip("Unread", -30, -20, org, saved("Member"));
        for (final DAO failing : List.of(failingOn(trip, "registrations"), failingOn(trip, "chat"),
                failingOn(trip, "rooms"), failingOn(trip, "waivers"), failingOn(trip, "privileges"),
                failingOn(trip, "sends"))) {
            Assert.assertEquals(Assert.expectThrows(IllegalStateException.class, over(failing)::readEveryTrip)
                    .getMessage(), "the store did not answer");
        }
    }

    /** An event that could not be read might hold their note or sign-up: its trip counts as naming everybody. */
    @Test
    public void aTripWithAnEventThatCannotBeReadIsNamed() throws IOException {
        final Person me = saved("Unsure");
        final Organization org = savedOrg("Event", null, null);
        final Trip trip = savedTrip("Event gone", -30, -20, org, saved("Member"));
        final TripEvent event = event(List.of(), Map.of());
        trip.getTripEvents().add(event);
        Assert.assertTrue(dao.saveTrip(trip));
        Assert.assertEquals(removal.tripsNaming(me, removal.readEveryTrip()), List.of(), "every event was read");

        // What Trip leaves behind when an event's read fails: the id stays listed, the event is not among them.
        final Trip holed = Mockito.spy(dao.getTrip(trip.getId(), Cached.NO).orElseThrow());
        Mockito.doReturn(List.of(event.getId(), "an-event-that-did-not-answer")).when(holed).getTripEventIds();
        Assert.assertTrue(new PersonCascade.TripFacts(holed, holed.getTripEvents(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of()).names(me.getId(), me.getEmail()));
    }

    /**
     * Inside {@code onTrips} the inventory and the removal read the named trips and no other, and find and remove
     * what a walk of every trip finds and removes. Outside it, as on the page, the same removal walks every trip.
     */
    @Test
    public void aNarrowedSweepVisitsOnlyTheNamedTripsAndAPageWalksThemAll() throws IOException {
        final Person admin = saved("Admin");
        final Organization org = savedOrg("Narrow", null, null);
        final Person narrowed = everywhere(org, "Narrowed");
        final Person walked = everywhere(org, "Walked");
        final Trip elsewhere = savedTrip("Elsewhere", -30, -20, org, admin);

        final DAO watched = Mockito.spy(dao);
        final PersonRemovalCommands commands = over(watched);
        final List<String> named = commands.tripsNaming(narrowed, commands.readEveryTrip());
        Assert.assertEquals(named.size(), 2, "the trip with their place and the one with their registration");
        Assert.assertFalse(named.contains(elsewhere.getId()));
        final List<String> full = keys(commands.inventory(narrowed.getId()));
        Mockito.clearInvocations(watched);

        final List<String> narrow = commands.onTrips(narrowed, named, () -> keys(commands.inventory(narrowed.getId())));
        Assert.assertEquals(narrow, full, "the same findings as a walk of every trip");
        Assert.assertTrue(commands.onTrips(narrowed, named,
                () -> commands.remove(narrowed.getId(), PersonRemovalCommands.DELETE_WORD, actor(admin))).isOk());
        Mockito.verify(watched, Mockito.never()).listTrips(Mockito.any(), Mockito.any(), Mockito.any());
        Assert.assertTrue(mentioning(watched, elsewhere).isEmpty(), "a trip that holds nothing of them: "
                + mentioning(watched, elsewhere));
        assertGone(narrowed, named);

        Mockito.clearInvocations(watched);
        Assert.assertTrue(commands.remove(walked.getId(), PersonRemovalCommands.DELETE_WORD, actor(admin)).isOk());
        Mockito.verify(watched, Mockito.atLeastOnce()).listTrips(Mockito.any(), Mockito.any(), Mockito.any());
        Assert.assertFalse(mentioning(watched, elsewhere).isEmpty(), "the page's removal walks every trip");
        assertGone(walked, commands.readEveryTrip().ids());
    }

    /** The list is one person's: a sweep of anybody else inside it, and any merge, is refused. */
    @Test
    public void aNarrowedSweepIsForThatPersonOnly() throws IOException {
        final Person admin = saved("Admin");
        final Person mine = saved("Mine");
        final Person other = saved("Other");
        final List<String> none = List.of();
        final String refusal = "A sweep narrowed to one person's trips was asked about somebody else.";
        Assert.assertEquals(Assert.expectThrows(IllegalStateException.class,
                () -> removal.onTrips(mine, none, () -> removal.inventory(other.getId()))).getMessage(), refusal);
        Assert.assertEquals(Assert.expectThrows(IllegalStateException.class,
                () -> removal.onTrips(mine, none, () -> removal.mergeInventory(mine.getId(), other.getId())))
                .getMessage(), refusal);
        Assert.assertEquals(Assert.expectThrows(IllegalStateException.class, () -> removal.onTrips(mine, none,
                () -> removal.remove(other.getId(), PersonRemovalCommands.DELETE_WORD, actor(admin)))).getMessage(),
                refusal);
        Assert.assertNotNull(dao.getStoredPerson(other.getId()).orElseThrow().getEmail(), "nothing was removed");
        Assert.assertEquals(Assert.expectThrows(IllegalStateException.class,
                () -> removal.onTrips(mine, none, () -> removal.cascade().tripsToSweep(other.getId())))
                .getMessage(), refusal);
        Assert.assertNotNull(removal.onTrips(mine, none, () -> removal.inventory(mine.getId())));
        Assert.assertNotNull(removal.inventory(other.getId()), "and nothing stays narrowed afterward");
    }

    /** Only a site admin narrows a removal: for anybody else the list of trips would be their own organizations'. */
    @Test
    public void onlyASiteAdminNarrowsARemoval() throws IOException {
        final Person member = saved("Member");
        final PersonRemovalCommands asMember = new PersonRemovalCommands(() -> TenancyFixtures.orgsFor(member),
                () -> new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
        final PersonRemovalCommands.TripsRead trips = removal.readEveryTrip();
        for (final Assert.ThrowingRunnable narrowing : List.<Assert.ThrowingRunnable>of(
                asMember::readEveryTrip,
                () -> asMember.tripsNaming(member, trips),
                () -> asMember.onTrips(member, List.of(), () -> "ran"))) {
            Assert.assertEquals(Assert.expectThrows(IllegalStateException.class, narrowing).getMessage(),
                    "Only a site admin narrows a removal to the trips that name a person.");
        }
    }

    /**
     * Every call a sweep makes to the store about one trip, its events or its reservations, with what accounts
     * for it in {@code PersonCascade.TripFacts}. A call that is not listed fails
     * {@link #everythingASweepReadsOfATripIsAccountedFor}: before it is added here, what it reads must be a
     * component of the facts with its line in {@code names}, or a narrowed sweep never visits a trip that holds
     * only that.
     */
    private static final Map<String, String> ACCOUNTED = Map.ofEntries(
            Map.entry("getRegistration", "registrations"),
            Map.entry("deleteRegistration", "registrations: the write after that read"),
            Map.entry("getReservations", "rooms"),
            Map.entry("saveReservation", "rooms: the write after that read"),
            Map.entry("getWaiverAcceptances", "waivers"),
            Map.entry("getReminderSends", "sends"),
            Map.entry("scrubReminderSends", "sends: theirs, and another's that mailed their address"),
            Map.entry("getTripPrivileges", "privileges"),
            Map.entry("savePrivilege", "privileges: the write after that read"),
            Map.entry("saveTrip", "trip: the roster and the roles"),
            Map.entry("saveTripEvent", "events: sign-ups and private notes"),
            Map.entry("getChatChannel", "nothing of a person: whether the trip has a chat at all"),
            Map.entry("getChatMembership", "chat"),
            Map.entry("deleteChatDraft", "NOT among the facts, as TripFacts says: a draft lives in the cache alone"),
            // What they wrote is read only where a chat row, a place, a registration or a read mark says they
            // could have written (PersonScan.trips), and an admin's removal keeps the words.
            Map.entry("getRawChatMessagesBefore", "chat, the roster, registrations"),
            Map.entry("getMediaInSlot", "chat, the roster, registrations"));

    /**
     * A person who holds one of everything on a past trip is inventoried and removed by a walk of every trip, and
     * one who holds it on a trip to come is inventoried (the removal refuses there). Every call those walks made
     * about either trip, its events or its reservations must be one this test knows.
     *
     * <p>What it CANNOT see: a read that does not go through the removal's own store handle. The chat commands
     * and the scheduler use the store's singleton; their reads are the chat rows and the waiting messages, both
     * among the facts by hand, not by this ratchet. A step that reads by some other id the trip holds is not seen
     * either. So this catches the usual way a step is added, a call with the trip's id, and nothing more.
     */
    @Test
    public void everythingASweepReadsOfATripIsAccountedFor() throws IOException {
        final Person admin = saved("Admin");
        final Person other = saved("Other");
        final Organization org = savedOrg("Accounted", null, null);
        join(other, org);
        final DAO watched = Mockito.spy(dao);
        final PersonRemovalCommands commands = over(watched);

        final Person gone = saved("Everything");
        final Trip past = holdingEverything(org, gone, other, -30, -20);
        Assert.assertNotNull(commands.inventory(gone.getId()));
        final PersonRemovalCommands.Outcome outcome = commands.remove(gone.getId(),
                PersonRemovalCommands.DELETE_WORD, actor(admin));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        final Set<String> calls = mentioning(watched, past);
        Assert.assertTrue(calls.containsAll(List.of("getRegistration", "getReservations", "getWaiverAcceptances",
                "getReminderSends", "getTripPrivileges", "getChatMembership", "deleteChatDraft", "saveTrip")),
                "the walk was watched: " + calls);

        final Person staying = saved("Upcoming");
        final Trip coming = holdingEverything(org, staying, other, 20, 30);
        Mockito.clearInvocations(watched);
        Assert.assertTrue(commands.inventory(staying.getId()).isBlocked(), "registered for a trip to come");
        calls.addAll(mentioning(watched, coming));

        calls.removeAll(ACCOUNTED.keySet());
        Assert.assertTrue(calls.isEmpty(), "a sweep made calls about a trip that TripFacts does not account for: "
                + calls);
    }

    /** A trip of the organization on which {@code person} holds one of every thing, with a chat that exists. */
    private Trip holdingEverything(final Organization org, final Person person, final Person other,
            final int startInDays, final int endInDays) throws IOException {
        join(person, org);
        final Trip trip = savedTrip("Everything", startInDays, endInDays, org, other);
        for (final Object[] thing : things()) {
            ((Thing) thing[1]).put(trip, person, other);
        }
        // A chat that exists, so that the sweep goes on to its draft and rows.
        sent(new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient())), trip, other, "see you all");
        return trip;
    }

    // ------------------------------------------------------------------ helpers

    /** The names of the store calls made with this trip, an event of it or a reservation of it in an argument. */
    private Set<String> mentioning(final DAO watched, final Trip trip) {
        final List<String> ids = new ArrayList<>(List.of(trip.getId()));
        final Trip stored = dao.getTrip(trip.getId(), Cached.NO).orElseThrow();
        ids.addAll(stored.getTripEventIds());
        dao.getReservations(trip.getId(), Cached.NO).forEach(res -> ids.add(res.getId().getValue()));
        final Set<String> calls = new TreeSet<>();
        for (final Invocation call : Mockito.mockingDetails(watched).getInvocations()) {
            if (Arrays.stream(call.getArguments()).map(String::valueOf).anyMatch(arg -> ids.stream()
                    .anyMatch(arg::contains))) {
                calls.add(call.getMethod().getName());
            }
        }
        return calls;
    }

    private static List<String> keys(final PersonInventory inventory) {
        return inventory.getFindings().stream().map(Finding::getKey).sorted().toList();
    }

    /** A member with a place on one past trip and a registration on another. */
    private Person everywhere(final Organization org, final String first) throws IOException {
        final Person person = saved(first);
        join(person, org);
        final Person other = saved("Fellow");
        onRoster(savedTrip(first + " place", -30, -20, org, other), person, other);
        final Trip second = savedTrip(first + " registration", -60, -50, org, other);
        registered(second, person, other);
        noted(second, person, other);
        return person;
    }

    private void assertGone(final Person person, final List<String> tripIds) {
        final Person.Id me = person.getId();
        Assert.assertNull(dao.getStoredPerson(me).orElseThrow().getEmail(), "the row is scrubbed");
        for (final String tripId : tripIds) {
            final Trip trip = dao.getTrip(tripId, Cached.NO).orElseThrow();
            Assert.assertFalse(PersonRemovalCommands.seated(trip, me), trip.getTitle());
            Assert.assertTrue(dao.getRegistration(tripId, me, Cached.NO).isEmpty(), trip.getTitle());
            Assert.assertTrue(trip.getTripEvents().stream().noneMatch(event -> event.getPrivNotes().containsKey(me)),
                    trip.getTitle());
        }
    }

    private DAO failingOn(final Trip trip, final String what) {
        final DAO failing = Mockito.spy(dao);
        final DAO stub = Mockito.doThrow(new IllegalStateException("the store did not answer")).when(failing);
        switch (what) {
            case "registrations" -> stub.getRegistrations(Mockito.eq(trip.getId()), Mockito.any());
            case "chat" -> stub.listChatMembers(Mockito.eq(ChatChannel.Id.forTrip(trip.getId())), Mockito.any());
            case "rooms" -> stub.getReservations(Mockito.eq(trip.getId()), Mockito.any());
            case "waivers" -> stub.getWaiverAcceptances(trip.getId());
            case "privileges" -> stub.getTripPrivileges(Mockito.eq(trip.getId()), Mockito.any());
            default -> stub.getReminderSends(trip.getId());
        }
        return failing;
    }

    private Person savedAt(final String email) throws IOException {
        final Person person = Person.builder().first("Addressed").last(RandomData.genAlpha(8)).email(email).build();
        Assert.assertTrue(dao.savePerson(person));
        return person;
    }

    private static TripEvent event(final List<Person.Id> participants, final Map<Person.Id, String> notes) {
        return new TripEvent(UUID.randomUUID().toString(), null, "Walk", null, null, null, participants, notes);
    }

    private static void onRoster(final Trip trip, final Person me, final Person other) throws IOException {
        trip.getPeople().add(me.getId());
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
    }

    private static void asDirector(final Trip trip, final Person me, final Person other) throws IOException {
        trip.addDirectorId(me.getId());
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
    }

    private static void asFacilitator(final Trip trip, final Person me, final Person other) throws IOException {
        trip.addFacilitatorId(me.getId());
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
    }

    private static void signedUp(final Trip trip, final Person me, final Person other) throws IOException {
        trip.getTripEvents().add(event(List.of(me.getId()), Map.of()));
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
    }

    private static void noted(final Trip trip, final Person me, final Person other) throws IOException {
        trip.getTripEvents().add(event(List.of(), Map.of(me.getId(), "a private note")));
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
    }

    private static void registered(final Trip trip, final Person me, final Person other) throws IOException {
        register(trip, me, Registration.Status.CONFIRMED);
    }

    private static void canceled(final Trip trip, final Person me, final Person other) throws IOException {
        register(trip, me, Registration.Status.NOT_REGISTERED);
    }

    private static void inBed(final Trip trip, final Person me, final Person other) throws IOException {
        room(trip, me);
    }

    private static void bookedFor(final Trip trip, final Person me, final Person other) throws IOException {
        Assert.assertTrue(DAO.getInstance().saveReservation(Reservation.builder().tripId(trip.getId())
                .orgId(trip.getOrgId()).occupants(new ArrayList<>(List.of(other.getId()))).createdBy(me.getId())
                .start(trip.getStartDate()).end(trip.getEndDate()).build()));
    }

    private static void signed(final Trip trip, final Person me, final Person other) throws IOException {
        Assert.assertTrue(DAO.getInstance().saveWaiverAcceptance(acceptance(trip, me, other)));
    }

    private static void signedFor(final Trip trip, final Person me, final Person other) throws IOException {
        Assert.assertTrue(DAO.getInstance().saveWaiverAcceptance(acceptance(trip, other, me)));
    }

    private static WaiverAcceptance acceptance(final Trip trip, final Person subject, final Person signer) {
        return WaiverAcceptance.builder().tripId(trip.getId()).personId(subject.getId()).waiverId("w").version(1)
                .signerId(signer.getId()).signerName("Signer").acceptedAt(Instant.now()).build();
    }

    private static void reminded(final Trip trip, final Person me, final Person other) throws IOException {
        Assert.assertTrue(DAO.getInstance().saveReminderSend(send(trip, me, other.getEmail())));
    }

    private static void mailedFor(final Trip trip, final Person me, final Person other) throws IOException {
        Assert.assertTrue(DAO.getInstance().saveReminderSend(send(trip, other,
                "third@example.com, " + me.getEmail().toUpperCase(Locale.ROOT))));
    }

    private static ReminderSend send(final Trip trip, final Person person, final String to) {
        return ReminderSend.builder().tripId(trip.getId()).reminderId("r1").sendDate(LocalDate.now())
                .personId(person.getId()).reminderName("One").personName(person.getFirst()).toEmail(to).subject("s")
                .at(Instant.now()).build();
    }

    private static void waiting(final Trip trip, final Person me, final Person other) {
        final Instant runAt = Instant.now().plus(1, ChronoUnit.DAYS);
        Assert.assertTrue(new Scheduler().schedule(Job.builder()
                .jobId("trip-message:r1:" + me.getId().getValue() + ":" + trip.getId())
                .type(TriggeredSend.TYPE)
                .payload(Map.of(TripTriggers.TRIP_ID, trip.getId(), TripTriggers.REMINDER_ID, "r1",
                        TripTriggers.PERSON_ID, me.getId().getValue()))
                .runAt(runAt).notAfter(runAt.plus(1, ChronoUnit.DAYS))
                .owner(TripTriggers.ownerOf(trip.getId())).orgId(trip.getOrgId()).build()));
    }

    private static void inChat(final Trip trip, final Person me, final Person other) {
        Assert.assertTrue(DAO.getInstance().saveChatMembership(
                ChatMembership.joining(ChatChannel.Id.forTrip(trip.getId()), me.getId(), Instant.now())));
    }

    private static void leftChat(final Trip trip, final Person me, final Person other) {
        Assert.assertTrue(DAO.getInstance().saveChatMembership(
                ChatMembership.joining(ChatChannel.Id.forTrip(trip.getId()), me.getId(), Instant.now())
                        .withLeft(Instant.now(), "left")));
    }

    private static void privileged(final Trip trip, final Person me, final Person other) throws IOException {
        Assert.assertTrue(DAO.getInstance().savePrivilege(new Privilege("tripManager" + trip.getId(), "Trip Manager",
                new ArrayList<>(List.of(me.getId())))));
    }
}
