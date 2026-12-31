package org.paulsens.trip.migrate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.action.ChatCommands;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.PersonRemovalCommands;
import org.paulsens.trip.action.PhotoChatCommands;
import org.paulsens.trip.action.ProfilePhotoCommands;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.migrate.PersonFinishMigration.Pictures;
import org.paulsens.trip.migrate.PersonFinishMigration.Row;
import org.paulsens.trip.migrate.PersonFinishMigration.State;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.push.PushDevices;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.TestPeople;
import org.paulsens.trip.util.TestWaits;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * The bulk finish of the records the old trash icon soft-deleted, in local mode. Each test hands the migration its
 * own people rows: the fake's people scan also lists what other classes saved, old records among them.
 */
public class PersonFinishMigrationTest {

    /** A bucket list that names somebody else's picture: an empty one is refused. */
    private static final Pictures SOMEONE_ELSES = new Pictures(Set.of("someone-else"), 1, List.of());
    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");
    private static final int NO_LIMIT = Integer.MAX_VALUE;
    /** How the store names what changes it; a plan may call none of these. */
    private static final Pattern WRITES = Pattern.compile("(save|delete|remove|scrub|add|put|update|set|revoke"
            + "|invalidate|clear|cancel|create|store|reassign|mark|move|purge|release|claim).*");

    private DAO dao;
    private StoredEvents events;

    /** What one apply or verify said, and its exit status. */
    private record Ran(int status, List<String> lines) {
        String text() {
            return String.join("\n", lines);
        }
    }

    @BeforeClass
    public void seed() {
        dao = DAO.getInstance();
        FakeData.addFakeData();
        events = new StoredEvents();
    }

    /**
     * The trip events as stored text with a write that is refused once the row changed, which the local store does
     * not model: what the table does in production ({@code RawRows}).
     */
    private final class StoredEvents {
        /** Events written, in order. */
        private final List<String> written = new ArrayList<>();
        /** An event somebody saves (with this title) right before its first write is tried. */
        private final Map<String, String> savedMeanwhile = new HashMap<>();
        /** Events whose write is always refused. */
        private final Set<String> refused = new HashSet<>();

        Map<String, String> contents() {
            final Map<String, String> contents = new TreeMap<>();
            for (final Trip trip : dao.listTrips(OrgSet.background(), TripWindow.recent(0), Cached.NO)) {
                trip.getTripEvents().forEach(event -> contents.put(event.getId(), text(event)));
            }
            return contents;
        }

        boolean replace(final String eventId, final String expected, final String replacement) {
            final String title = savedMeanwhile.remove(eventId);
            if (title != null) {
                final TripEvent edited = dao.getTripEvent(eventId, Cached.NO);
                edited.setTitle(title);
                Assert.assertTrue(dao.saveTripEvent(edited));
            }
            if (refused.contains(eventId) || !expected.equals(text(dao.getTripEvent(eventId, Cached.NO)))) {
                return false;
            }
            written.add(eventId);
            return dao.saveTripEvent(parsed(replacement));
        }

        private String text(final TripEvent event) {
            try {
                return dao.getMapper().writeValueAsString(event);
            } catch (final IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        private TripEvent parsed(final String content) {
            try {
                return dao.getMapper().readValue(content, TripEvent.class);
            } catch (final IOException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    /**
     * The shape production held on 2026-12-30: a registration that was never finished on a trip long over, a
     * private event note, a person-data row, a login and an organization membership, under a row that still has
     * every personal detail. The plan names each of them, a copy is saved, the real removal takes all of it, the
     * row keeps only who it was, and the audit names the operator.
     */
    @Test
    public void aReadyRecordIsSavedThenFinishedThroughTheRealRemoval() throws IOException {
        final Person gone = detailed("Gone");
        final Person.Id me = gone.getId();
        final Person bystander = TestPeople.savedPerson("bystander");
        final Organization org = TenancyFixtures.org("Finish", gone, bystander);
        final Trip past = trip(org, -40, -30);
        past.getTripEvents().add(new TripEvent(UUID.randomUUID().toString(), null, "Walk", null, null, null,
                List.of(), Map.of(me, "their note", bystander.getId(), "another's note")));
        Assert.assertTrue(dao.saveTrip(past));
        register(past, gone, Registration.Status.NOT_REGISTERED);
        register(past, bystander, Registration.Status.CONFIRMED);
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(me).dataId(DataId.newInstance())
                .type("room").content("").build()));
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(me)
                .dataId(PushDevices.PUSH_DEVICES_ID).type(PushDevices.PUSH_DEVICES_TYPE)
                .content("{\"note\":\"a-device-token\"}").build()));
        TenancyFixtures.giveLogin(gone, "user");
        final Person stamped = trashIcon(gone);
        final Person admin = TestPeople.savedPerson("operator");
        TenancyFixtures.giveLogin(admin, "admin");
        TestPeople.awaitEmailIndex(admin.getEmail());
        final PersonFinishMigration.Reads reads = reads(Set.of(), stamped, bystander, admin);
        final PersonFinishMigration migration = PersonFinishMigration.operatedBy(admin.getEmail(), reads, dao);
        Assert.assertEquals(migration.actor(), new AuditActor(admin.getEmail(), admin.getId().getValue()));

        final List<Row> plan = migration.plan(SOMEONE_ELSES);
        Assert.assertEquals(plan.size(), 1, "the live people are no old records");
        final Row row = plan.get(0);
        Assert.assertEquals(row.personId(), me.getValue());
        Assert.assertEquals(row.state(), State.READY);
        Assert.assertEquals(row.holds(), List.of("ROW=5 (name email cell notes orgIds)", "LOGIN=1", "ORG_MEMBERS=1",
                "REGISTRATIONS=1", "EVENT_NOTES=1", "PERSON_DATA=2"), "a registration of any state, and a note");
        Assert.assertFalse(row.line().contains(gone.getEmail()), "ids, stores and counts, never a value");
        Assert.assertFalse(row.line().contains(gone.getLast()));
        final List<String> planned = migration.planned(SOMEONE_ELSES, NOW);
        Assert.assertEquals(planned.get(0),
                "Old-record finish plan, made 2026-12-30T12:00:00Z. An apply CANNOT BE UNDONE.");
        Assert.assertEquals(planned.get(1), "Picture list: 1 key(s), 1 person(s).");
        Assert.assertEquals(planned.get(2), "Each line lists what the orphan report counts. "
                + PersonOrphanReport.NOT_CHECKED);
        Assert.assertEquals(planned.get(3), "Old records whose removal is not finished: 1");
        Assert.assertEquals(planned.get(4), "  ready: 1");
        Assert.assertEquals(planned.get(planned.size() - 1), "Nothing was changed.");
        Assert.assertTrue(dao.getRegistration(past.getId(), me, Cached.NO).isPresent(), "a plan reads only");

        final Map<String, String> ready = PersonFinishMigration.readyLines(planned);
        Assert.assertEquals(ready, Map.of(me.getValue(), row.line()), "what a saved plan gives an apply");
        final Path saved = Files.createTempDirectory("saved");
        final List<String> said = new ArrayList<>();
        final String console = TestWaits.captureStdout(
                () -> said.add(String.valueOf(migration.apply(SOMEONE_ELSES, ready, NO_LIMIT, saved, said::add))));
        Assert.assertEquals(said, List.of("REMOVED  " + me.getValue() + " | on 1 trip(s); looked at again below",
                "FINISHED " + row.line(), "Finished: 1. Left: 0.", "0"));
        Assert.assertTrue(console.contains("| " + admin.getEmail() + " | PERSON | PERSON_DELETE (admin): "), console);

        final String copy = Files.readString(saved.resolve(me.getValue() + ".json"));
        for (final String kept : List.of(gone.getEmail(), "5551234567", "their note", "Not Registered")) {
            Assert.assertTrue(copy.contains(kept), "the saved copy holds " + kept);
        }
        Assert.assertFalse(copy.contains("another's note"), "and nothing of anybody else");
        Assert.assertFalse(copy.contains("password01"), "nor the login");
        Assert.assertFalse(copy.contains("a-device-token"), "nor the push-device row");
        final JsonNode kept = new ObjectMapper().readTree(copy);
        Assert.assertEquals(kept.get("notSaved").asText(), PersonFinishMigration.NOT_SAVED);
        Assert.assertEquals(kept.get("memberOfOrganizations").get(0).asText(), org.getId().getValue(),
                "the ids behind what is only counted");
        Assert.assertEquals(kept.get("personData").size(), 1);
        Assert.assertEquals(kept.get("registrations").get(0).get("tripId").asText(), past.getId());
        for (final String empty : List.of("rosterOfTrips", "roomReservations", "tripPrivileges", "passkeyIds",
                "families", "managedBy", "adminOfOrganizations", "directorOrFacilitatorOfTrips",
                "organizationPrivileges", "globalPrivileges")) {
            Assert.assertTrue(kept.get(empty).isArray() && kept.get(empty).isEmpty(), empty);
        }

        Assert.assertTrue(dao.getRegistration(past.getId(), me, Cached.NO).isEmpty());
        Assert.assertTrue(dao.getRegistration(past.getId(), bystander.getId(), Cached.NO).isPresent());
        final Map<Person.Id, String> notes = dao.getTrip(past.getId(), Cached.NO).orElseThrow().getTripEvents()
                .get(0).getPrivNotes();
        Assert.assertEquals(notes, Map.of(bystander.getId(), "another's note"));
        Assert.assertTrue(dao.getPersonDataValues(me, Cached.NO).isEmpty());
        Assert.assertNull(dao.getCredsForCodeLogin(gone.getEmail(), Cached.NO), "nothing signs in as them");
        final Person after = dao.getStoredPerson(me).orElseThrow();
        Assert.assertEquals(after.getFirst(), "Deleted (Gone)");
        Assert.assertEquals(after.getLast(), "Deleted (" + gone.getLast() + ")");
        Assert.assertNull(after.getEmail());
        Assert.assertNull(after.getCell());
        Assert.assertEquals(after.getDeleted(), stamped.getDeleted(), "the day it was deleted stands");
        Assert.assertTrue(migration.plan(SOMEONE_ELSES).isEmpty(), "a finished record is no old record any more");

        final Ran verified = verify(migration, ready.keySet());
        Assert.assertEquals(verified.status(), PersonFinishMigration.DONE, verified.text());
        Assert.assertEquals(verified.lines(), List.of("Finished and clean: 1. Not finished: 0. Came back: 0."));
        final Ran again = apply(migration, ready, NO_LIMIT);
        Assert.assertEquals(again.status(), PersonFinishMigration.DONE, "the same plan again passes over it");
        Assert.assertEquals(again.lines(), List.of("PASSED   " + me.getValue()
                + " | not waiting: finished already, or not an old record", "Finished: 0. Left: 0."));

        // What the running app does when it saves a trip from a cached copy: the note is written back.
        final Trip stale = dao.getTrip(past.getId(), Cached.NO).orElseThrow();
        stale.getTripEvents().get(0).getPrivNotes().put(me, "their note");
        Assert.assertTrue(dao.saveTrip(stale));
        final Ran back = verify(migration, ready.keySet());
        Assert.assertEquals(back.status(), PersonFinishMigration.STOPPED, back.text());
        Assert.assertEquals(back.lines(), List.of("BACK     " + me.getValue()
                + " | finished, yet it holds again: EVENT_NOTES=1",
                "Finished and clean: 0. Not finished: 0. Came back: 1.", PersonFinishMigration.BACK_HELP));

        // The repair takes exactly that off, leaves the bystander's note, and the record is clean again.
        final List<String> repaired = new ArrayList<>();
        final String repairConsole = TestWaits.captureStdout(
                () -> repaired.add(String.valueOf(repair(migration, ready.keySet(), repaired))));
        final String walk = past.getTripEvents().get(0).getId();
        Assert.assertEquals(repaired, List.of("SAVED    event " + walk + " | removed 1 note(s) or sign-up(s)",
                "REPAIRED " + me.getValue() + " | removed 1 event note(s) or sign-up(s)",
                "Repaired: 1 record(s). Not finished, so not looked at: 0. Nothing is left under a finished record.",
                "0"));
        Assert.assertTrue(repairConsole.contains("| " + admin.getEmail() + " | PERSON | PERSON_DELETE (repair): "),
                repairConsole);
        Assert.assertEquals(dao.getTrip(past.getId(), Cached.NO).orElseThrow().getTripEvents().get(0).getPrivNotes(),
                Map.of(bystander.getId(), "another's note"));
        Assert.assertEquals(verify(migration, ready.keySet()).status(), PersonFinishMigration.DONE);

        // Anything else that came back is not the repair's to remove: it is said, and left.
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(me).dataId(DataId.newInstance())
                .type("room").content("7").build()));
        final List<String> notMine = new ArrayList<>();
        Assert.assertEquals(migration.repair(ready.keySet(), notMine::add), PersonFinishMigration.STOPPED);
        Assert.assertEquals(notMine.get(0), "BACK     " + me.getValue()
                + " | removed 0 of 0; it holds: PERSON_DATA=1");
        Assert.assertEquals(dao.getPersonDataValues(me, Cached.NO).size(), 1, "left as it is");
    }

    private static int repair(final PersonFinishMigration migration, final Set<String> ids, final List<String> out) {
        try {
            return migration.repair(ids, out::add);
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * A removal changes other people's rows too: a family manager's list of who they manage. The count after it
     * reads the people again, or a clean removal would be called a failure. And a removal that does leave a row
     * behind is one.
     */
    @Test
    public void theCountAfterARemovalReadsThePeopleAgain() throws IOException {
        final Person manager = TestPeople.savedPerson("manager");
        final Person stamped = trashIcon(inFamily(detailed("Child"), manager));
        final Person leftover = trashIcon(detailed("Leftover"));
        final PersonRemovalCommands removal = Mockito.spy(removal());
        final PersonFinishMigration migration = new PersonFinishMigration(
                stored(Set.of(), manager.getId(), stamped.getId(), leftover.getId()), dao, removal,
                PersonFinishMigration.ACTOR);
        final Map<String, String> ready = PersonFinishMigration.readyLines(migration.planned(SOMEONE_ELSES, NOW));
        final String line = ready.get(stamped.getId().getValue());
        Assert.assertTrue(line.contains("FAMILY=1") && line.contains("MANAGED_BY=1"), ready.toString());

        final Ran clean = apply(migration, Map.of(stamped.getId().getValue(), ready.get(stamped.getId().getValue())),
                NO_LIMIT);
        Assert.assertEquals(clean.status(), PersonFinishMigration.DONE, clean.text());
        Assert.assertTrue(TenancyFixtures.reload(manager).getManagedUsers().isEmpty(), "the manager's list is cut");

        // The real removal runs, and then a row turns up under the record: finished, yet not clean.
        final Person.Id left = leftover.getId();
        Mockito.doAnswer(call -> removedThenHeld(call, left)).when(removal)
                .remove(Mockito.eq(left), Mockito.any(), Mockito.any());
        final Ran held = apply(migration, Map.of(left.getValue(), ready.get(left.getValue())), NO_LIMIT);
        Assert.assertEquals(held.status(), PersonFinishMigration.STOPPED, held.text());
        Assert.assertEquals(held.lines(), List.of(
                "REMOVED  " + left.getValue() + " | on 0 trip(s); looked at again below",
                "FAILED   " + left.getValue() + " | removed, but the record still holds: PERSON_DATA=1. "
                        + PersonFinishMigration.REMOVED_HELP,
                "Finished: 0. Left: 0. STOPPED on the failure above."));
    }

    private Object removedThenHeld(final InvocationOnMock call, final Person.Id id) throws Throwable {
        final Object outcome = call.callRealMethod();
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(id).dataId(DataId.newInstance())
                .type("room").content("9").build()));
        return outcome;
    }

    /**
     * The cascade follows the person's own family id and organization list. A manager, a family or an
     * organization that names them any other way would still name them after it, under a record nobody can open:
     * such a record is left, and so is one with a seat in a trip's chat or a guest row.
     */
    @Test
    public void whatTheCascadeWouldNotReachIsLeft() throws IOException {
        final Person managed = trashIcon(detailed("Managed"));
        final Person manager = TestPeople.savedPerson("loosemanager");
        manager.setManagedUsers(new ArrayList<>(List.of(managed.getId())));
        Assert.assertTrue(dao.savePerson(manager));
        final Person member = detailed("Member");
        TenancyFixtures.org("Unlisted", member);
        final Person unlisted = TenancyFixtures.reload(member);
        unlisted.setOrgIds(new ArrayList<>());
        Assert.assertTrue(dao.savePerson(unlisted));
        final Person outside = trashIcon(unlisted);
        final Person chatter = detailed("Chatter");
        final Trip past = trip(TenancyFixtures.org("Chats", chatter), -40, -30);
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(ChatChannel.Id.forTrip(past.getId()),
                chatter.getId(), Instant.now())));
        final Person seated = trashIcon(chatter);
        final Person guest = detailed("Guest");
        Assert.assertTrue(dao.addGuestChatChannel(guest.getId(), ChatChannel.Id.forTrip(past.getId())));
        final Person invited = trashIcon(guest);
        // In a family of their own, and managed by someone outside it as well.
        final Person parent = TestPeople.savedPerson("parent");
        final Person stranger = TestPeople.savedPerson("stranger");
        final Person twice = inFamily(detailed("Twice"), parent);
        stranger.setManagedUsers(new ArrayList<>(List.of(twice.getId())));
        Assert.assertTrue(dao.savePerson(stranger));
        final Person twiceManaged = trashIcon(twice);
        // In a family of their own, and named by a second family row.
        final Person otherParent = TestPeople.savedPerson("otherparent");
        final Person both = inFamily(detailed("Both"), TestPeople.savedPerson("ownparent"));
        Assert.assertTrue(dao.saveFamily(Family.builder()
                .memberIds(new ArrayList<>(List.of(otherParent.getId(), both.getId())))
                .managerIds(new ArrayList<>(List.of(otherParent.getId()))).createdBy(otherParent.getId()).build()));
        final Person twoFamilies = trashIcon(both);
        final PersonFinishMigration migration = PersonFinishMigration.reading(
                stored(Set.of(), manager.getId(), managed.getId(), outside.getId(), seated.getId(), invited.getId(),
                        parent.getId(), stranger.getId(), twiceManaged.getId(), twoFamilies.getId()), dao);

        final List<Row> plan = migration.plan(SOMEONE_ELSES);
        Assert.assertEquals(plan.size(), 6);
        Assert.assertTrue(row(plan, twiceManaged).holds().contains("MANAGED_BY=2"), row(plan, twiceManaged).line());
        Assert.assertTrue(row(plan, twoFamilies).holds().contains("FAMILY=2"), row(plan, twoFamilies).line());
        for (final Person left : List.of(managed, outside, seated, invited, twiceManaged, twoFamilies)) {
            Assert.assertEquals(state(plan, left), State.NEEDS_APP, row(plan, left).line());
        }
        Assert.assertTrue(row(plan, managed).holds().contains("MANAGED_BY=1"), row(plan, managed).line());
        Assert.assertTrue(row(plan, outside).holds().contains("ORG_MEMBERS=1"), row(plan, outside).line());
        Assert.assertTrue(row(plan, seated).holds().contains("TRIP_CHATS=1"), row(plan, seated).line());
        Assert.assertTrue(row(plan, invited).holds().contains("CHAT_GUEST=1"), row(plan, invited).line());
    }

    /** A family of the two, the manager managing the member, as the family pages leave it. */
    private Person inFamily(final Person member, final Person manager) throws IOException {
        final Family family = Family.builder().memberIds(new ArrayList<>(List.of(manager.getId(), member.getId())))
                .managerIds(new ArrayList<>(List.of(manager.getId()))).createdBy(manager.getId()).build();
        Assert.assertTrue(dao.saveFamily(family));
        manager.setFamilyId(family.getId());
        manager.setManagedUsers(new ArrayList<>(List.of(member.getId())));
        Assert.assertTrue(dao.savePerson(manager));
        member.setFamilyId(family.getId());
        Assert.assertTrue(dao.savePerson(member));
        return member;
    }

    /**
     * A repair takes a finished person off the events of the trips, by the stored text and only while the row is
     * as it was read: sign-up only, note only, both. Whoever still waits keeps everything, an edit saved in between
     * survives, and a write that is refused twice stops the run with what was written said.
     */
    @Test
    public void aRepairTakesOnlyFinishedPeopleOffEventsAndLosesNoEdit() throws IOException {
        final Person gone = trashIcon(detailed("Repaired"));
        final Person waits = detailed("Waits");
        final Person other = TestPeople.savedPerson("other");
        final Organization org = TenancyFixtures.org("Repair", other);
        final Trip trip = trip(org, -40, -30);
        final Person.Id g = gone.getId();
        final Person.Id w = waits.getId();
        // Events are walked in id order: both, then note, then sign-up.
        final TripEvent both = event("1", "Both", List.of(w), Map.of(w, "waits"));
        final TripEvent note = event("2", "Note", List.of(), Map.of(w, "waits", other.getId(), "other"));
        final TripEvent signUp = event("3", "Sign-up", List.of(w, other.getId()), Map.of());
        final TripEvent neither = event("4", "Neither", List.of(other.getId()), Map.of());
        trip.getTripEvents().addAll(List.of(signUp, note, both, neither));
        Assert.assertTrue(dao.saveTrip(trip));
        final Person waiting = trashIcon(waits);
        final PersonFinishMigration migration = PersonFinishMigration.reading(
                stored(Set.of(), g, w, other.getId()), dao);
        final Set<String> planned = Set.of(g.getValue(), w.getValue());
        final String goneLine = PersonFinishMigration.readyLines(migration.planned(SOMEONE_ELSES, NOW))
                .get(g.getValue());
        Assert.assertEquals(apply(migration, Map.of(g.getValue(), goneLine), NO_LIMIT).status(),
                PersonFinishMigration.DONE);

        // The app writes the finished person back: a sign-up (listed twice), a note, and both on one event.
        writeBack(signUp.getId(), g, 2, false);
        writeBack(note.getId(), g, 0, true);
        writeBack(both.getId(), g, 1, true);
        Assert.assertEquals(verify(migration, planned).status(), PersonFinishMigration.STOPPED);

        // One write is refused for good: the run stops, says what it saved, and answers 3.
        events.written.clear();
        events.refused.add(note.getId());
        final List<String> stopped = new ArrayList<>();
        Assert.assertEquals(migration.repair(planned, stopped::add), PersonFinishMigration.STOPPED);
        Assert.assertEquals(events.written, List.of(both.getId()), stopped.toString());
        Assert.assertEquals(stopped.get(0), "SAVED    event " + both.getId() + " | removed 2 note(s) or sign-up(s)");
        Assert.assertEquals(stopped.get(1), "FAILED   the repair stopped on an error (IOException) after saving 1"
                + " event(s). Clear the app's caches, run verify, then repair again.");
        events.refused.clear();

        // The run after it: one event is saved by somebody right before its write, and that edit is kept.
        events.written.clear();
        events.savedMeanwhile.put(signUp.getId(), "Sign-up, renamed");
        final List<String> said = new ArrayList<>();
        Assert.assertEquals(migration.repair(planned, said::add), PersonFinishMigration.DONE, said.toString());
        Assert.assertEquals(new HashSet<>(events.written), Set.of(signUp.getId(), note.getId()));
        Assert.assertTrue(said.contains("SAVED    event " + signUp.getId() + " | removed 2 note(s) or sign-up(s)"),
                said.toString());
        Assert.assertTrue(said.contains("REPAIRED " + g.getValue() + " | removed 3 event note(s) or sign-up(s)"),
                said.toString());
        Assert.assertEquals(said.get(said.size() - 1), "Repaired: 1 record(s). Not finished, so not looked at: 1."
                + " Nothing is left under a finished record.");
        final TripEvent renamed = dao.getTripEvent(signUp.getId(), Cached.NO);
        Assert.assertEquals(renamed.getTitle(), "Sign-up, renamed", "the edit saved in between is kept");
        Assert.assertEquals(renamed.getParticipants(), List.of(w, other.getId()));
        Assert.assertEquals(dao.getTripEvent(note.getId(), Cached.NO).getPrivNotes(),
                Map.of(w, "waits", other.getId(), "other"));
        final TripEvent bothNow = dao.getTripEvent(both.getId(), Cached.NO);
        Assert.assertEquals(bothNow.getParticipants(), List.of(w), "whoever still waits keeps everything");
        Assert.assertEquals(bothNow.getPrivNotes(), Map.of(w, "waits"));
        Assert.assertNotNull(dao.getStoredPerson(waiting.getId()).orElseThrow().getEmail());
        Assert.assertEquals(verify(migration, planned).status(), PersonFinishMigration.LEFT_SOME);

        // Nothing owed: nothing is read as text, nothing written.
        events.written.clear();
        Assert.assertEquals(migration.repair(planned, new ArrayList<String>()::add), PersonFinishMigration.DONE);
        Assert.assertTrue(events.written.isEmpty());
    }

    @Test
    public void anEventIsChangedAsTextAndOnlyWhereItNamesThem() throws IOException {
        final Map<String, Integer> took = new HashMap<>();
        final String content = "{\"id\":\"e1\",\"title\":\"T\",\"extra\":{\"kept\":[1,2.50]},"
                + "\"participants\":[\"a\",\"b\",\"a\"],\"privNotes\":{\"a\":\"x\",\"c\":\"y\"}}";
        Assert.assertEquals(PersonFinishMigration.without(content, Set.of("a", "zz"), took),
                "{\"id\":\"e1\",\"title\":\"T\",\"extra\":{\"kept\":[1,2.50]},"
                        + "\"participants\":[\"b\"],\"privNotes\":{\"c\":\"y\"}}");
        Assert.assertEquals(took, Map.of("a", 3));
        took.clear();
        for (final String untouched : List.of("{\"id\":\"e2\"}", "[]", "{\"participants\":null,\"privNotes\":7}")) {
            PersonFinishMigration.without(untouched, Set.of("a"), took);
        }
        Assert.assertTrue(took.isEmpty());
    }

    private static TripEvent event(final String order, final String title, final List<Person.Id> participants,
            final Map<Person.Id, String> notes) {
        return new TripEvent(order + "-" + UUID.randomUUID(), null, title, null, null, null, participants, notes);
    }

    /** What a save of a trip from a stale copy does to one event. */
    private void writeBack(final String eventId, final Person.Id person, final int signUps, final boolean note) {
        final TripEvent event = dao.getTripEvent(eventId, Cached.NO);
        final List<Person.Id> participants = new ArrayList<>(event.getParticipants());
        for (int i = 0; i < signUps; i++) {
            participants.add(person);
        }
        event.setParticipants(participants);
        if (note) {
            event.getPrivNotes().put(person, "gone");
        }
        Assert.assertTrue(dao.saveTripEvent(event));
    }

    /** The removal over a store a test watches or breaks: its own reads go there too. */
    private static PersonRemovalCommands removalOver(final DAO store) {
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

    private static PersonRemovalCommands removal() {
        return new PersonRemovalCommands(TenancyFixtures::asSiteAdmin,
                () -> new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
    }

    /** People read from the store on every call, as the live reads do: what a removal changed is seen. */
    private PersonFinishMigration.Reads stored(final Set<String> payers, final Person.Id... ids) {
        final PersonOrphanReport.DaoSource rows = new PersonOrphanReport.DaoSource(dao);
        return new PersonFinishMigration.Reads() {
            @Override
            public List<Person> people() {
                return Stream.of(ids).map(id -> dao.getStoredPerson(id).orElseThrow()).toList();
            }

            @Override
            public List<Family> families() {
                return rows.families();
            }

            @Override
            public Set<String> payers() {
                return payers;
            }

            @Override
            public Map<String, String> eventContents() {
                return events.contents();
            }

            @Override
            public boolean replaceEvent(final String eventId, final String expected, final String replacement) {
                return events.replace(eventId, expected, replacement);
            }
        };
    }

    /** A plan is read only: through a watched store the removal makes no call that writes, and the rows stand. */
    @Test
    public void aPlanWritesNothing() throws IOException {
        final Person gone = detailed("Watched");
        final Organization org = TenancyFixtures.org("Watched", gone);
        final Trip past = trip(org, -40, -30);
        register(past, gone, Registration.Status.NOT_REGISTERED);
        TenancyFixtures.giveLogin(gone, "user");
        final Person stamped = trashIcon(gone);
        final DAO watched = Mockito.spy(dao);
        final PersonRemovalCommands removal = new PersonRemovalCommands(TenancyFixtures::asSiteAdmin,
                () -> new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance) {
            @Override
            protected DAO dao() {
                return watched;
            }
        };
        final PersonFinishMigration migration = new PersonFinishMigration(reads(Set.of(), stamped), watched, removal,
                PersonFinishMigration.ACTOR);

        Assert.assertEquals(migration.planned(SOMEONE_ELSES, NOW).get(4), "  ready: 1");
        Assert.assertEquals(verify(migration, Set.of(stamped.getId().getValue())).status(),
                PersonFinishMigration.LEFT_SOME, "a verify of one that still waits");
        final List<String> calls = Mockito.mockingDetails(watched).getInvocations().stream()
                .map(call -> call.getMethod().getName()).distinct().toList();
        Assert.assertTrue(calls.contains("getStoredPerson") && calls.contains("getRegistrations"), calls.toString());
        final List<String> writes = calls.stream().filter(name -> WRITES.matcher(name).matches()).toList();
        Assert.assertTrue(writes.isEmpty(), "a plan or a verify made a call that writes: " + writes);
        Assert.assertEquals(dao.getStoredPerson(stamped.getId()).orElseThrow(), stamped, "the row is as it was");
        Assert.assertTrue(dao.getRegistration(past.getId(), gone.getId(), Cached.NO).isPresent());
        Assert.assertNotNull(dao.getCredsForCodeLogin(gone.getEmail(), Cached.NO));
    }

    /**
     * What the removal cannot do outside the running app, or refuses itself, is left exactly as it was: a picture
     * in the bucket, a picture the row names, a chat seat, a payment record, and a live registration on a trip to
     * come. A plan hands an apply none of them, and one named outright is still read again and left.
     */
    @Test
    public void aRecordThisProcessMustNotFinishIsLeft() throws IOException {
        final Person inBucket = trashIcon(detailed("Bucket"));
        final Person chosen = detailed("Chosen");
        chosen.setProfilePhotoSlot(2);
        Assert.assertTrue(dao.savePerson(chosen));
        final Person slot = trashIcon(chosen);
        final Person seated = detailed("Seated");
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(ChatChannel.Id.forSupport(),
                seated.getId(), Instant.now())));
        final Person chat = trashIcon(seated);
        final Person payer = trashIcon(detailed("Payer"));
        final Person going = detailed("Going");
        final Organization org = TenancyFixtures.org("Refuses", going);
        final Trip next = trip(org, 30, 40);
        next.setPeople(new ArrayList<>(List.of(going.getId())));
        Assert.assertTrue(dao.saveTrip(next));
        register(next, going, Registration.Status.CONFIRMED);
        final Person registered = trashIcon(going);
        final List<Person> all = List.of(inBucket, slot, chat, payer, registered);
        final PersonFinishMigration migration = PersonFinishMigration.reading(
                reads(Set.of(payer.getId().getValue()), all.toArray(Person[]::new)), dao);
        final Pictures pictures = new Pictures(Set.of(inBucket.getId().getValue()), 3, List.of("bucket test"));

        final List<Row> plan = migration.plan(pictures);
        Assert.assertEquals(state(plan, inBucket), State.PICTURES);
        Assert.assertEquals(state(plan, slot), State.PICTURES);
        Assert.assertEquals(state(plan, chat), State.NEEDS_APP);
        Assert.assertEquals(state(plan, payer), State.NEEDS_APP);
        Assert.assertEquals(state(plan, registered), State.BLOCKED);
        Assert.assertTrue(row(plan, chat).holds().contains("SUPPORT_CHAT=1"), row(plan, chat).line());
        Assert.assertTrue(row(plan, registered).holds().contains("refused by TRIP:" + next.getId()),
                row(plan, registered).line());
        final List<String> planned = migration.planned(pictures, NOW);
        Assert.assertEquals(planned.get(1), "Picture list: 3 key(s), 1 person(s). bucket test");
        Assert.assertTrue(PersonFinishMigration.readyLines(planned).isEmpty(), "none of them is ready");

        // A plan edited by hand to call each one ready: every line is compared with what the record reads now.
        final Map<String, String> forged = new LinkedHashMap<>();
        plan.forEach(row -> forged.put(row.personId(), row.line().replace(row.state().label(), "ready")));
        final Path saved = Files.createTempDirectory("saved");
        final List<String> said = new ArrayList<>();
        Assert.assertEquals(migration.apply(pictures, forged, NO_LIMIT, saved, said::add),
                PersonFinishMigration.LEFT_SOME, said.toString());
        Assert.assertEquals(said.size(), 6);
        Assert.assertTrue(said.stream().limit(5).allMatch(line -> line.startsWith("LEFT     ")), said.toString());
        Assert.assertEquals(said.get(5), "Finished: 0. Left: 5.");
        for (final Person left : all) {
            Assert.assertNotNull(dao.getStoredPerson(left.getId()).orElseThrow().getEmail(), "untouched");
        }
        Assert.assertTrue(dao.getRegistration(next.getId(), going.getId(), Cached.NO).isPresent());
        try (var files = Files.list(saved)) {
            Assert.assertEquals(files.count(), 0, "nothing is saved for a record that is left");
        }
    }

    /**
     * An apply finishes what the owner read and nothing else: a record that holds something more by then is left,
     * and so is whoever is no old record any more, a live person above all.
     */
    @Test
    public void whatChangedSinceThePlanIsLeftAndALivePersonIsNeverTaken() throws IOException {
        final Person changed = trashIcon(detailed("Changed"));
        final Person revived = trashIcon(detailed("Revived"));
        final Person alive = detailed("Alive");
        final PersonFinishMigration migration = PersonFinishMigration.reading(
                reads(Set.of(), changed, revived, alive), dao);
        final Map<String, String> ready = PersonFinishMigration.readyLines(migration.planned(SOMEONE_ELSES, NOW));
        Assert.assertEquals(ready.keySet(), Set.of(changed.getId().getValue(), revived.getId().getValue()));

        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(changed.getId())
                .dataId(DataId.newInstance()).type("room").content("12").build()));
        // The row made live again: the stored JSON without its deleted stamp (the model has no way back).
        final ObjectNode row = dao.getMapper().valueToTree(dao.getStoredPerson(revived.getId()).orElseThrow());
        row.remove("deleted");
        Assert.assertTrue(dao.savePerson(dao.getMapper().treeToValue(row, Person.class)));
        final Map<String, String> planned = new LinkedHashMap<>(ready);
        planned.put(alive.getId().getValue(), ready.get(changed.getId().getValue())
                .replace(changed.getId().getValue(), alive.getId().getValue()));

        final Ran ran = apply(migration, planned, NO_LIMIT);
        Assert.assertEquals(ran.status(), PersonFinishMigration.LEFT_SOME, ran.text());
        Assert.assertTrue(ran.text().contains("LEFT     " + changed.getId().getValue()
                + " | changed since the plan; it reads now: " + changed.getId().getValue()), ran.text());
        Assert.assertTrue(ran.text().contains("PERSON_DATA=1"), ran.text());
        for (final Person live : List.of(revived, alive)) {
            Assert.assertTrue(ran.lines().contains("PASSED   " + live.getId().getValue()
                    + " | not waiting: finished already, or not an old record"), ran.text());
            Assert.assertEquals(TenancyFixtures.reload(live).getEmail(), live.getEmail(), "a live person stays");
        }
        Assert.assertNotNull(dao.getStoredPerson(changed.getId()).orElseThrow().getEmail());
        Assert.assertEquals(ran.lines().get(ran.lines().size() - 1), "Finished: 0. Left: 1.");
    }

    /** A first run of one record is how the rest is trusted: the limit stops a run, and the next one goes on. */
    @Test
    public void theLimitStopsARunAndTheNextGoesOn() throws IOException {
        final Person first = trashIcon(detailed("First"));
        final Person second = trashIcon(detailed("Second"));
        final Person third = trashIcon(detailed("Third"));
        final PersonFinishMigration migration = PersonFinishMigration.reading(reads(Set.of(), first, second, third),
                dao);
        final Map<String, String> ready = PersonFinishMigration.readyLines(migration.planned(SOMEONE_ELSES, NOW));
        final List<String> order = List.copyOf(ready.keySet());
        Assert.assertEquals(order.size(), 3);

        final Ran one = apply(migration, ready, 1);
        Assert.assertEquals(one.status(), PersonFinishMigration.MORE, one.text());
        Assert.assertEquals(one.lines(), List.of(
                "REMOVED  " + order.get(0) + " | on 0 trip(s); looked at again below",
                "FINISHED " + ready.get(order.get(0)),
                "Finished: 1. Left: 0. Stopped at the limit: planned records are still to look at."));
        final Ran between = verify(migration, ready.keySet());
        Assert.assertEquals(between.status(), PersonFinishMigration.LEFT_SOME, between.text());
        Assert.assertEquals(between.lines().get(2), "Finished and clean: 1. Not finished: 2. Came back: 0.");

        final Ran rest = apply(migration, ready, 5);
        Assert.assertEquals(rest.status(), PersonFinishMigration.DONE, rest.text());
        Assert.assertTrue(rest.lines().get(0).startsWith("PASSED   " + order.get(0)), rest.text());
        Assert.assertEquals(rest.lines().size(), 6, "passed, two removed, two finished, the summary: " + rest.text());
        Assert.assertEquals(rest.lines().get(5), "Finished: 2. Left: 0.");
        Assert.assertEquals(verify(migration, ready.keySet()).status(), PersonFinishMigration.DONE);
    }

    /**
     * Whatever keeps a record from finishing cleanly stops the run with what was finished before it said: a
     * removal that refuses, one that says done and leaves the record, and a read that throws in the middle.
     */
    @Test
    public void aRecordThatDoesNotFinishCleanlyStopsTheRun() throws IOException {
        final Person first = trashIcon(detailed("One"));
        final Person second = trashIcon(detailed("Two"));
        final Person third = trashIcon(detailed("Three"));
        final PersonRemovalCommands removal = Mockito.spy(removal());
        final PersonFinishMigration migration = new PersonFinishMigration(reads(Set.of(), first, second, third),
                dao, removal, PersonFinishMigration.ACTOR);
        final Map<String, String> ready = PersonFinishMigration.readyLines(migration.planned(SOMEONE_ELSES, NOW));
        final List<String> order = List.copyOf(ready.keySet());
        final Person.Id two = Person.Id.from(order.get(1));

        // The first finishes for real; reading the second throws.
        Mockito.doThrow(new IllegalStateException("the store did not answer")).when(removal).inventory(two);
        final Ran thrown = apply(migration, ready, NO_LIMIT);
        Assert.assertEquals(thrown.status(), PersonFinishMigration.STOPPED, thrown.text());
        Assert.assertEquals(thrown.lines(), List.of(
                "REMOVED  " + order.get(0) + " | on 0 trip(s); looked at again below",
                "FAILED   " + order.get(1) + " | stopped on an error (IllegalStateException); the record may be half"
                        + " done. " + PersonFinishMigration.HALF_DONE,
                "FINISHED " + ready.get(order.get(0)),
                "Finished: 1. Left: 0. STOPPED on the failure above."));
        Assert.assertNotNull(dao.getStoredPerson(two).orElseThrow().getEmail(), "the second was not touched");
        Mockito.doCallRealMethod().when(removal).inventory(two);

        // The removal refuses: its own words are printed, and the third is not started.
        Mockito.doReturn(new PersonRemovalCommands.Outcome(false, "Something still refuses.")).when(removal)
                .remove(Mockito.eq(two), Mockito.any(), Mockito.any());
        final Ran refused = apply(migration, ready, NO_LIMIT);
        Assert.assertEquals(refused.status(), PersonFinishMigration.STOPPED, refused.text());
        Assert.assertEquals(refused.lines().get(1), "FAILED   " + order.get(1)
                + " | the removal answered: Something still refuses. " + PersonFinishMigration.HALF_DONE);
        Assert.assertEquals(refused.lines().size(), 3, "passed, failed, summary: the third was not started");

        // The removal says done and the record is as it was: not believed.
        Mockito.doReturn(new PersonRemovalCommands.Outcome(true, "Removed.")).when(removal)
                .remove(Mockito.eq(two), Mockito.any(), Mockito.any());
        final Ran unchanged = apply(migration, ready, NO_LIMIT);
        Assert.assertEquals(unchanged.status(), PersonFinishMigration.STOPPED, unchanged.text());
        Assert.assertEquals(unchanged.lines().get(1), "FAILED   " + order.get(1)
                + " | the removal said done, but the record still waits. " + PersonFinishMigration.HALF_DONE);
        Assert.assertEquals(unchanged.lines().size(), 3, "passed, failed, summary: the third was not started");
        Assert.assertNotNull(dao.getStoredPerson(Person.Id.from(order.get(2))).orElseThrow().getEmail());
    }

    @Test
    public void thePictureListIsReadStrictly() {
        final Pictures pictures = PersonFinishMigration.pictures(List.of("# bucket example, listed today",
                "profilePics/abc/1-1700000000000.jpg", "  profilePics/abc/2-1700000000001.jpg ", "",
                "profilePics/old-form.jpg"));
        Assert.assertEquals(pictures.owners(), Set.of("abc", "old-form"));
        Assert.assertEquals(pictures.keys(), 3);
        Assert.assertEquals(pictures.notes(), List.of("bucket example, listed today"));
        for (final List<String> wrong : List.of(List.<String>of(), List.of("# only a note"), List.of("None"),
                List.of("profilePics/"), List.of("profilePics/.jpg"), List.of("chat/abc/1.jpg"))) {
            Assert.assertThrows(IllegalArgumentException.class, () -> PersonFinishMigration.pictures(wrong));
        }
    }

    /** Every audit row of an apply names its operator, so the operator must be a site admin of the target. */
    @Test
    public void theOperatorMustBeASiteAdmin() {
        final Person plain = TestPeople.savedPerson("plain");
        TenancyFixtures.giveLogin(plain, "user");
        TestPeople.awaitEmailIndex(plain.getEmail());
        final Person noLogin = TestPeople.savedPerson("nologin");
        TestPeople.awaitEmailIndex(noLogin.getEmail());
        for (final String wrong : new String[] {null, " ", "nobody-" + TestPeople.unique() + "@example.com",
                plain.getEmail(), noLogin.getEmail()}) {
            Assert.assertThrows(IllegalArgumentException.class, () -> PersonFinishMigration.operator(wrong, dao));
        }
    }

    @Test
    public void theLiveReadsAnswer() {
        final PersonFinishMigration.DaoReads reads = new PersonFinishMigration.DaoReads(dao);
        Assert.assertFalse(reads.people().isEmpty());
        Assert.assertNotNull(reads.families());
        Assert.assertNotNull(reads.payers());
        Assert.assertNotNull(reads.eventContents());
        Assert.assertTrue(reads.replaceEvent("no-such-event", "a", "b"), "the local store models no condition");
        final AttributeValue payer = AttributeValue.builder().s("p1").build();
        Assert.assertEquals(PersonFinishMigration.DaoReads.payerIds(List.of(Map.of("payerId", payer),
                Map.of("paymentId", payer), Map.of("payerId", AttributeValue.builder().nul(true).build()))),
                Set.of("p1"));
    }

    @Test
    public void theCommandLineRefusesWhatItCannotRunSafely() throws IOException {
        final Person waiting = trashIcon(detailed("Cli"));
        final Person other = trashIcon(detailed("Other"));
        final Person admin = TestPeople.savedPerson("clioperator");
        TenancyFixtures.giveLogin(admin, "admin");
        TestPeople.awaitEmailIndex(admin.getEmail());
        final PersonFinishMigration.Reads reads = reads(Set.of(), waiting, other, admin);
        final Path dir = Files.createTempDirectory("finish");
        final Path keys = dir.resolve("keys.txt");
        final Path out = dir.resolve("plans").resolve("plan.txt");
        final Path saved = dir.resolve("saved");
        final String id = waiting.getId().getValue();
        final String pictures = "--pictures";

        Assert.assertTrue(run(reads, 1).startsWith("usage: plan"));
        Assert.assertTrue(run(reads, 1, "undo").startsWith("Unknown command: undo"));
        Files.writeString(keys, "# bucket example\nprofilePics/someone-else/1-1.jpg\n");
        Assert.assertEquals(run(reads, 1, "plan", pictures, keys.toString()).strip(), "ERROR: --out is required.");
        Assert.assertEquals(run(reads, 1, "plan", "--out", out.toString()).strip(),
                "ERROR: --pictures is required.");
        Files.writeString(keys, "not a key\n");
        Assert.assertTrue(run(reads, 1, "plan", pictures, keys.toString(), "--out", out.toString())
                .contains("Not a profile picture key"));
        Files.writeString(keys, "# bucket example\n");
        Assert.assertTrue(run(reads, 1, "plan", pictures, keys.toString(), "--out", out.toString())
                .contains("The picture list holds no key"));
        Assert.assertFalse(Files.exists(out), "no plan from a list that cannot be trusted");

        Files.writeString(keys, "# bucket example\nprofilePics/someone-else/1-1.jpg\n");
        final String planned = run(reads, 0, "plan", pictures, keys.toString(), "--out", out.toString());
        Assert.assertEquals(Files.readString(out), planned);
        Assert.assertTrue(planned.contains("Picture list: 1 key(s), 1 person(s). bucket example"), planned);
        Assert.assertTrue(planned.contains(id + " | deleted "), planned);
        Assert.assertTrue(run(reads, 1, "plan", pictures, keys.toString(), "--out", out.toString())
                .contains("a plan is never written over"));
        Assert.assertEquals(Files.readString(out), planned, "the plan the owner read stands");

        final String[] apply = {"apply", pictures, keys.toString(), "--plan", out.toString(), "--saved",
                saved.toString(), "--actor", admin.getEmail()};
        Assert.assertEquals(run(reads, 1, "apply", pictures, keys.toString(), "--yes").strip(),
                "ERROR: --plan is required.");
        Assert.assertEquals(run(reads, 1, "apply", pictures, keys.toString(), "--plan", out.toString(), "--yes")
                .strip(), "ERROR: --saved is required.");
        Assert.assertTrue(run(reads, 1, apply).contains("pass --yes"));
        Assert.assertTrue(run(reads, 1, "apply", pictures, keys.toString(), "--plan", out.toString(), "--saved",
                saved.toString(), "--yes").contains("--actor EMAIL is required"));
        Assert.assertTrue(run(reads, 1, with(apply, "--yes", "--limit", "two")).contains("--limit takes a number"));
        Assert.assertTrue(run(reads, 1, with(apply, "--yes", "--limit", "0")).contains("above zero"));
        Assert.assertTrue(run(reads, 1, with(apply, "--yes", "--only", "someone-else"))
                .contains("--only names an id the plan does not list as ready"));
        for (final String nobody : List.of("", " , ")) {
            Assert.assertTrue(run(reads, 1, with(apply, "--yes", "--only", nobody)).contains("--only names nobody"),
                    "an empty --only must not mean everyone");
        }
        Assert.assertEquals(run(reads, 1, "verify").strip(), "ERROR: --plan is required.");
        Assert.assertEquals(run(reads, 1, "repair", "--yes").strip(), "ERROR: --plan is required.");
        Assert.assertTrue(run(reads, 1, "repair", "--plan", out.toString(), "--actor", admin.getEmail())
                .contains("pass --yes"));
        Assert.assertTrue(run(reads, 1, "repair", "--plan", out.toString(), "--yes")
                .contains("--actor EMAIL is required"));
        Assert.assertNotNull(dao.getStoredPerson(waiting.getId()).orElseThrow().getEmail(), "nothing ran so far");
        Assert.assertNotNull(dao.getStoredPerson(other.getId()).orElseThrow().getEmail());
        Assert.assertTrue(run(reads, PersonFinishMigration.LEFT_SOME, "verify", "--plan", out.toString())
                .contains("Not finished: 2."));

        final String one = run(reads, PersonFinishMigration.DONE, with(apply, "--yes", "--only", id + ", "));
        Assert.assertTrue(one.startsWith("Applying as " + admin.getEmail() + ", started 2026-12-30T12:00:00Z. This"
                + " cannot be undone; each record's rows are saved under " + saved + " first."), one);
        Assert.assertTrue(one.contains("Finished: 1. Left: 0."), one);
        Assert.assertNull(dao.getStoredPerson(waiting.getId()).orElseThrow().getEmail());
        Assert.assertNotNull(dao.getStoredPerson(other.getId()).orElseThrow().getEmail(), "only the one named");
        Assert.assertTrue(Files.exists(saved.resolve(id + ".json")));
        Assert.assertTrue(run(reads, PersonFinishMigration.DONE, with(apply, "--yes", "--limit", "1"))
                .contains("Finished: 1. Left: 0."), "the one named before is passed, the last one finished");
        Assert.assertTrue(run(reads, PersonFinishMigration.DONE, with(apply, "--yes")).contains("PASSED   " + id));
        Assert.assertTrue(run(reads, PersonFinishMigration.DONE, "verify", "--plan", out.toString())
                .contains("Finished and clean: 2. Not finished: 0. Came back: 0."));
        final String repaired = run(reads, PersonFinishMigration.DONE, "repair", "--plan", out.toString(), "--actor",
                admin.getEmail(), "--yes");
        Assert.assertTrue(repaired.startsWith("Repairing as " + admin.getEmail() + ", started 2026-12-30T12:00:00Z."),
                repaired);
        Assert.assertTrue(repaired.contains("Repaired: 0 record(s). Not finished, so not looked at: 0."), repaired);
    }

    /**
     * The whole course through the command line, for a record with trip data. The command line is where the
     * operator's name is bound, and bound to a person a list of every organization's trips is empty: the scans
     * must keep the platform's authority, or every guard that walks the trips sees nothing.
     */
    @Test
    public void theCommandLineSeesTripDataWhileTheAuditNamesTheOperator() throws IOException {
        final Person gone = detailed("Traveler");
        final Person.Id me = gone.getId();
        final Person bystander = TestPeople.savedPerson("clibystander");
        final Organization org = TenancyFixtures.org("Cli", gone, bystander);
        final Trip past = trip(org, -40, -30);
        final TripEvent walk = event("1", "Walk", List.of(me, bystander.getId()), Map.of(me, "their note"));
        past.getTripEvents().add(walk);
        Assert.assertTrue(dao.saveTrip(past));
        register(past, gone, Registration.Status.NOT_REGISTERED);
        final Reservation room = Reservation.builder().tripId(past.getId()).orgId(past.getOrgId())
                .occupants(new ArrayList<>(List.of(me, bystander.getId()))).build();
        Assert.assertTrue(dao.saveReservation(room));
        trashIcon(gone);
        final Person admin = TestPeople.savedPerson("tripoperator");
        TenancyFixtures.giveLogin(admin, "admin");
        TestPeople.awaitEmailIndex(admin.getEmail());
        final PersonFinishMigration.Reads reads = stored(Set.of(), me, bystander.getId(), admin.getId());
        final Path dir = Files.createTempDirectory("finish");
        final Path keys = dir.resolve("keys.txt");
        final Path plan = dir.resolve("plan.txt");
        final Path saved = dir.resolve("saved");
        Files.writeString(keys, "# bucket example\nprofilePics/someone-else/1-1.jpg\n");
        final String id = me.getValue();

        final String planned = run(reads, 0, "plan", "--pictures", keys.toString(), "--out", plan.toString());
        for (final String held : List.of("ORG_MEMBERS=1", "REGISTRATIONS=1", "EVENT_PARTICIPANTS=1", "EVENT_NOTES=1",
                "ROOMS=1")) {
            Assert.assertTrue(planned.contains(held), held + " in " + planned);
        }
        final List<String> applied = new ArrayList<>();
        final String console = TestWaits.captureStdout(() -> applied.add(run(reads, PersonFinishMigration.DONE,
                "apply", "--pictures", keys.toString(), "--plan", plan.toString(), "--saved", saved.toString(),
                "--actor", admin.getEmail(), "--yes")));
        Assert.assertTrue(applied.get(0).contains("FINISHED " + id + " | "), applied.get(0));
        Assert.assertTrue(applied.get(0).contains("Finished: 1. Left: 0."), applied.get(0));
        Assert.assertTrue(console.contains("| " + admin.getEmail() + " | PERSON | PERSON_DELETE (admin): "), console);

        final JsonNode copy = new ObjectMapper().readTree(Files.readString(saved.resolve(id + ".json")));
        Assert.assertEquals(copy.get("registrations").size(), 1, "the copy holds the trip data");
        Assert.assertEquals(copy.get("registrations").get(0).get("tripId").asText(), past.getId());
        Assert.assertEquals(copy.get("events").size(), 1);
        Assert.assertTrue(copy.get("events").get(0).get("signedUp").asBoolean());
        Assert.assertEquals(copy.get("events").get(0).get("privateNote").asText(), "their note");
        Assert.assertEquals(copy.get("roomReservations").size(), 1);
        Assert.assertEquals(copy.get("memberOfOrganizations").get(0).asText(), org.getId().getValue());

        Assert.assertTrue(dao.getRegistration(past.getId(), me, Cached.NO).isEmpty());
        final TripEvent after = dao.getTripEvent(walk.getId(), Cached.NO);
        Assert.assertEquals(after.getParticipants(), List.of(bystander.getId()));
        Assert.assertTrue(after.getPrivNotes().isEmpty());
        Assert.assertEquals(dao.getReservations(past.getId(), Cached.NO).get(0).getOccupants(),
                List.of(bystander.getId()));
        Assert.assertTrue(run(reads, PersonFinishMigration.DONE, "verify", "--plan", plan.toString())
                .contains("Finished and clean: 1. Not finished: 0. Came back: 0."));

        // The app writes the note back; the command line must see it, and the repair must take it off.
        after.getPrivNotes().put(me, "their note");
        Assert.assertTrue(dao.saveTripEvent(after));
        Assert.assertTrue(run(reads, PersonFinishMigration.STOPPED, "verify", "--plan", plan.toString())
                .contains("BACK     " + id + " | finished, yet it holds again: EVENT_NOTES=1"));
        final List<String> repaired = new ArrayList<>();
        final String repairConsole = TestWaits.captureStdout(() -> repaired.add(run(reads,
                PersonFinishMigration.DONE, "repair", "--plan", plan.toString(), "--actor", admin.getEmail(),
                "--yes")));
        Assert.assertTrue(repaired.get(0).contains("REPAIRED " + id + " | removed 1 event note(s) or sign-up(s)"),
                repaired.get(0));
        Assert.assertTrue(repairConsole.contains("| " + admin.getEmail() + " | PERSON | PERSON_DELETE (repair): "),
                repairConsole);
        Assert.assertTrue(dao.getTripEvent(walk.getId(), Cached.NO).getPrivNotes().isEmpty());
        Assert.assertTrue(run(reads, PersonFinishMigration.DONE, "verify", "--plan", plan.toString())
                .contains("Finished and clean: 1. Not finished: 0. Came back: 0."));
    }

    /**
     * A walk that finds no trip, whatever the reason, is never "nothing names them": a plan, a verify and a repair
     * refuse it, and an apply refuses before its first record.
     */
    @Test
    public void aWalkThatFindsNoTripIsRefused() throws IOException {
        final Person waiting = trashIcon(detailed("Sightless"));
        final Person done = trashIcon(detailed("Sighted"));
        final String doneId = done.getId().getValue();
        final PersonFinishMigration.Reads reads = stored(Set.of(), waiting.getId(), done.getId());
        final PersonFinishMigration seeing = PersonFinishMigration.reading(reads, dao);
        final Map<String, String> ready = PersonFinishMigration.readyLines(seeing.planned(SOMEONE_ELSES, NOW));
        Assert.assertEquals(apply(seeing, Map.of(doneId, ready.get(doneId)), NO_LIMIT).status(),
                PersonFinishMigration.DONE);

        final DAO noTrips = Mockito.spy(dao);
        Mockito.doReturn(List.of()).when(noTrips).listTrips(Mockito.any(), Mockito.any(), Mockito.any());
        final PersonFinishMigration blind = new PersonFinishMigration(reads, noTrips, removalOver(noTrips),
                PersonFinishMigration.ACTOR);
        final List<String> said = new ArrayList<>();
        final String waitingId = waiting.getId().getValue();
        for (final Assert.ThrowingRunnable run : List.<Assert.ThrowingRunnable>of(
                () -> blind.plan(SOMEONE_ELSES),
                () -> blind.verify(Set.of(doneId), said::add),
                () -> blind.repair(Set.of(doneId), said::add),
                () -> blind.apply(SOMEONE_ELSES, Map.of(waitingId, ready.get(waitingId)), NO_LIMIT,
                        Path.of("unused"), said::add))) {
            Assert.assertEquals(Assert.expectThrows(IllegalStateException.class, run).getMessage(),
                    PersonFinishMigration.BLIND);
        }
        Assert.assertTrue(said.isEmpty(), said.toString());
        Assert.assertNotNull(dao.getStoredPerson(waiting.getId()).orElseThrow().getEmail(), "nothing was removed");
    }

    /**
     * The trips are read side by side, and one read that fails fails the walk: a plan is not made from a walk with
     * a hole in it, and an apply reads every trip before its first record, so nothing has run.
     */
    @Test
    public void aTripThatCannotBeReadStopsThePlanAndTheApply() throws IOException {
        final Waiting one = waiting("Unread", false);
        final DAO failing = Mockito.spy(dao);
        Mockito.doThrow(new IllegalStateException("the store did not answer")).when(failing)
                .getRegistrations(Mockito.eq(one.trip().getId()), Mockito.any());
        final PersonFinishMigration migration = new PersonFinishMigration(one.reads(), failing,
                removalOver(failing), PersonFinishMigration.ACTOR);
        Assert.assertEquals(Assert.expectThrows(IllegalStateException.class, () -> migration.plan(SOMEONE_ELSES))
                .getMessage(), "the store did not answer");
        final List<String> said = new ArrayList<>();
        Assert.assertEquals(Assert.expectThrows(IllegalStateException.class, () -> migration.apply(SOMEONE_ELSES,
                one.plan(), NO_LIMIT, Path.of("unused"), said::add)).getMessage(), "the store did not answer");
        Assert.assertTrue(said.isEmpty(), said.toString());
        one.assertUntouched();
    }

    /**
     * A record's own trips are read again right before its removal, for the count, the fingerprint and the saved
     * copy. When that read fails the record is a failure with its row as it was, and the run stops.
     */
    @Test
    public void aTripThatCannotBeReadRightBeforeTheRemovalStopsOnThatRecord() throws IOException {
        final Waiting one = waiting("Reread", true);
        // The run's two reads of every trip answer; the read of this record's trips before its removal does not.
        final DAO failing = Mockito.spy(dao);
        Mockito.doCallRealMethod().doCallRealMethod()
                .doThrow(new IllegalStateException("the store did not answer")).when(failing)
                .getRegistrations(Mockito.eq(one.trip().getId()), Mockito.any());
        final Ran ran = apply(new PersonFinishMigration(one.reads(), failing, removalOver(failing),
                PersonFinishMigration.ACTOR), one.plan(), NO_LIMIT);
        Assert.assertEquals(ran.status(), PersonFinishMigration.STOPPED, ran.text());
        Assert.assertEquals(ran.lines(), List.of("FAILED   " + one.id() + " | stopped on an error"
                + " (IllegalStateException); the record may be half done. " + PersonFinishMigration.HALF_DONE,
                "Finished: 0. Left: 0. STOPPED on the failure above."));
        one.assertUntouched();
    }

    /**
     * Before a removal, the scan's own reading of every trip must name no trip that the removal's search missed:
     * a narrowed removal would leave what that trip holds, and a finished record opens for nobody. Nothing of the
     * record is removed, and the run stops.
     */
    @Test
    public void aTripTheSearchMissedStopsTheRecordBeforeAnythingIsRemoved() throws IOException {
        final Waiting one = waiting("Missed", true);
        final PersonRemovalCommands shortSighted = Mockito.spy(removal());
        Mockito.doReturn(List.of()).when(shortSighted).tripsNaming(Mockito.any(), Mockito.any());
        final Ran ran = apply(new PersonFinishMigration(one.reads(), dao, shortSighted,
                PersonFinishMigration.ACTOR), one.plan(), NO_LIMIT);
        Assert.assertEquals(ran.status(), PersonFinishMigration.STOPPED, ran.text());
        Assert.assertEquals(ran.lines(), List.of("FAILED   " + one.id() + " | the removal's search found 0 trip(s)"
                + " and misses 1 that the scan reads as naming this record. Nothing of it was removed.",
                "Finished: 0. Left: 0. STOPPED on the failure above."));
        one.assertUntouched();
    }

    /**
     * The removal visits only the trips found to hold something of the person, so the count of EVERY trip after
     * the run's removals is the net under it. When that count cannot run, nothing is known: the run stops and
     * says so, and no record is called finished.
     */
    @Test
    public void whenTheCountAfterTheRemovalsCannotRunTheRunStops() throws IOException {
        final Waiting one = waiting("Uncounted", false);
        // The person is on no trip, so nothing reads this one between the run's first read of every trip, which
        // answers, and the count after the removal, which does not.
        final DAO failing = Mockito.spy(dao);
        Mockito.doCallRealMethod().doThrow(new IllegalStateException("the store did not answer")).when(failing)
                .getRegistrations(Mockito.eq(one.trip().getId()), Mockito.any());
        final Ran ran = apply(new PersonFinishMigration(one.reads(), failing, removal(),
                PersonFinishMigration.ACTOR), one.plan(), NO_LIMIT);
        Assert.assertEquals(ran.status(), PersonFinishMigration.STOPPED, ran.text());
        Assert.assertEquals(ran.lines(), List.of(
                "REMOVED  " + one.id() + " | on 0 trip(s); looked at again below",
                "FAILED   the count after 1 removal(s) did not run (IllegalStateException): nothing is known about"
                        + " what they still hold. Clear the app's caches and run verify.",
                "Finished: 0. Left: 0. STOPPED on the failure above."));
        Assert.assertEquals(verify(PersonFinishMigration.reading(one.reads(), dao), Set.of(one.id())).status(),
                PersonFinishMigration.DONE, "the removal itself was clean, as a verify that can read shows");
    }

    /**
     * A removal that throws after its last write has still finished the record, and a finished record opens for
     * nobody: it is looked at again with the others when the run ends, though its step failed.
     */
    @Test
    public void aRemovalThatThrowsAfterItFinishedIsStillLookedAtAgain() throws IOException {
        final Waiting one = waiting("Thrown", true);
        final PersonRemovalCommands removal = Mockito.spy(removal());
        Mockito.doAnswer(PersonFinishMigrationTest::removedThenThrew).when(removal)
                .remove(Mockito.any(), Mockito.any(), Mockito.any());
        final Ran ran = apply(new PersonFinishMigration(one.reads(), dao, removal, PersonFinishMigration.ACTOR),
                one.plan(), NO_LIMIT);
        Assert.assertEquals(ran.status(), PersonFinishMigration.STOPPED, ran.text());
        Assert.assertEquals(ran.lines(), List.of("FAILED   " + one.id() + " | stopped on an error"
                + " (IllegalStateException); the record may be half done. " + PersonFinishMigration.HALF_DONE,
                "FINISHED " + one.line(),
                "Finished: 1. Left: 0. STOPPED on the failure above."));
    }

    private static Object removedThenThrew(final InvocationOnMock call) throws Throwable {
        call.callRealMethod();
        throw new IllegalStateException("after the last write");
    }

    /**
     * No count of stored rows shows a reminder row or a message still waiting to go, and only the removal's search
     * decides whether their trip is visited. So after the removals every trip is read anew and asked: one that
     * still holds such a row of a removed person fails that record, with the advice for a record that is gone.
     */
    @Test
    public void aReminderRowLeftBehindFailsTheRecordAfterItsRemoval() throws IOException {
        final Waiting one = waiting("Reminded", false);
        final PersonRemovalCommands removal = Mockito.spy(removal());
        Mockito.doAnswer(call -> removedThenReminded(call, one)).when(removal)
                .remove(Mockito.any(), Mockito.any(), Mockito.any());
        final Ran ran = apply(new PersonFinishMigration(one.reads(), dao, removal, PersonFinishMigration.ACTOR),
                one.plan(), NO_LIMIT);
        Assert.assertEquals(ran.status(), PersonFinishMigration.STOPPED, ran.text());
        Assert.assertEquals(ran.lines(), List.of(
                "REMOVED  " + one.id() + " | on 0 trip(s); looked at again below",
                "FAILED   " + one.id() + " | removed, but a reminder row or a waiting message of theirs is left on"
                        + " 1 trip(s). " + PersonFinishMigration.REMOVED_HELP,
                "Finished: 0. Left: 0. STOPPED on the failure above."));
    }

    private Object removedThenReminded(final InvocationOnMock call, final Waiting one) throws Throwable {
        final Object outcome = call.callRealMethod();
        Assert.assertTrue(dao.saveReminderSend(ReminderSend.builder().tripId(one.trip().getId()).reminderId("r1")
                .sendDate(LocalDate.of(2026, 3, 3)).personId(one.waiting().getId()).reminderName("One")
                .personName("Their Name").toEmail("someone@example.com").subject("s").at(NOW).build()));
        return outcome;
    }

    /**
     * One old record with its line of a plan just made, and a past trip of an organization it has no part in,
     * which holds its canceled registration when {@code registered}.
     */
    private record Waiting(Person waiting, Trip trip, PersonFinishMigration.Reads reads, String line, Person stored) {
        String id() {
            return waiting.getId().getValue();
        }

        Map<String, String> plan() {
            return Map.of(id(), line);
        }

        /** Nothing of the record was removed: its row and, when it had one, its registration are as they were. */
        void assertUntouched() {
            final DAO store = DAO.getInstance();
            Assert.assertEquals(store.getStoredPerson(waiting.getId()).orElseThrow(), stored, "the row is as it was");
            Assert.assertEquals(store.getRegistration(trip.getId(), waiting.getId(), Cached.NO).isPresent(),
                    line.contains("REGISTRATIONS=1"), "the registration is as it was");
        }
    }

    private Waiting waiting(final String name, final boolean registered) throws IOException {
        final Person waiting = trashIcon(detailed(name));
        final Trip trip = trip(TenancyFixtures.org(name, TestPeople.savedPerson(name.toLowerCase(Locale.ROOT)
                + "member")), -40, -30);
        if (registered) {
            register(trip, waiting, Registration.Status.NOT_REGISTERED);
        }
        final PersonFinishMigration.Reads reads = stored(Set.of(), waiting.getId());
        final String line = PersonFinishMigration.readyLines(PersonFinishMigration.reading(reads, dao)
                .planned(SOMEONE_ELSES, NOW)).get(waiting.getId().getValue());
        return new Waiting(waiting, trip, reads, line, dao.getStoredPerson(waiting.getId()).orElseThrow());
    }

    /** Bound to a person, a run is handed no trips: it stops and says so, where it would otherwise see nothing. */
    @Test
    public void aRunThatCannotSeeTheTripsStops() throws IOException {
        final Person gone = trashIcon(detailed("Unseen"));
        final Person admin = TestPeople.savedPerson("blind");
        final PersonFinishMigration migration = PersonFinishMigration.reading(
                stored(Set.of(), gone.getId(), admin.getId()), dao);
        final RequestContext asPerson = RequestContext.of(new AuditActor(admin.getEmail(), admin.getId().getValue()));
        final Set<String> ids = Set.of(gone.getId().getValue());
        final List<String> said = new ArrayList<>();
        ScopedValue.where(RequestContext.SCOPE, asPerson).run(() -> blind(migration, ids, said));
        Assert.assertEquals(said, List.of(PersonFinishMigration.BLIND, PersonFinishMigration.BLIND,
                PersonFinishMigration.BLIND, PersonFinishMigration.BLIND));
        Assert.assertNotNull(dao.getStoredPerson(gone.getId()).orElseThrow().getEmail(), "nothing was removed");
    }

    private void blind(final PersonFinishMigration migration, final Set<String> ids, final List<String> said) {
        final Map<String, String> forged = Map.of(ids.iterator().next(), "any line");
        said.add(Assert.expectThrows(IllegalStateException.class, () -> migration.plan(SOMEONE_ELSES)).getMessage());
        said.add(Assert.expectThrows(IllegalStateException.class,
                () -> migration.apply(SOMEONE_ELSES, forged, NO_LIMIT, Path.of("unused"), said::add)).getMessage());
        said.add(Assert.expectThrows(IllegalStateException.class, () -> migration.verify(ids, said::add))
                .getMessage());
        said.add(Assert.expectThrows(IllegalStateException.class, () -> migration.repair(ids, said::add))
                .getMessage());
    }

    private String run(final PersonFinishMigration.Reads reads, final int status, final String... args) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final int answered = new PersonFinishCli(email -> migration(email, reads),
                new PrintStream(bytes, true, StandardCharsets.UTF_8), () -> NOW).run(args);
        final String text = bytes.toString(StandardCharsets.UTF_8);
        Assert.assertEquals(answered, status, text);
        return text;
    }

    private PersonFinishMigration migration(final String operator, final PersonFinishMigration.Reads reads) {
        return operator == null ? PersonFinishMigration.reading(reads, dao)
                : PersonFinishMigration.operatedBy(operator, reads, dao);
    }

    private static String[] with(final String[] args, final String... more) {
        final List<String> all = new ArrayList<>(List.of(args));
        all.addAll(List.of(more));
        return all.toArray(String[]::new);
    }

    private static Ran apply(final PersonFinishMigration migration, final Map<String, String> planned,
            final int limit) throws IOException {
        final List<String> lines = new ArrayList<>();
        final int status = migration.apply(SOMEONE_ELSES, planned, limit, Files.createTempDirectory("saved"),
                lines::add);
        return new Ran(status, lines);
    }

    private static Ran verify(final PersonFinishMigration migration, final Set<String> ids) {
        final List<String> lines = new ArrayList<>();
        return new Ran(migration.verify(ids, lines::add), lines);
    }

    private static Row row(final List<Row> plan, final Person person) {
        return plan.stream().filter(row -> row.personId().equals(person.getId().getValue())).findFirst()
                .orElseThrow();
    }

    private static State state(final List<Row> plan, final Person person) {
        return row(plan, person).state();
    }

    private static Person detailed(final String first) {
        return TestPeople.save(Person.builder().first(first).last("T" + TestPeople.unique())
                .email(TestPeople.address(first.toLowerCase())).cell("5551234567").notes("a note").build());
    }

    /** What the old trash icon did: mark the row, save it, and nothing else. */
    private Person trashIcon(final Person person) throws IOException {
        final Person stored = TenancyFixtures.reload(person);
        stored.delete();
        Assert.assertTrue(dao.savePerson(stored));
        return stored;
    }

    private Trip trip(final Organization org, final int startInDays, final int endInDays) throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Trip " + TestPeople.unique())
                .startDate(LocalDateTime.now().plusDays(startInDays))
                .endDate(LocalDateTime.now().plusDays(endInDays)).people(new ArrayList<>()).build();
        trip.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    private void register(final Trip trip, final Person person, final Registration.Status status)
            throws IOException {
        Assert.assertTrue(dao.saveRegistration(new Registration(trip.getId(), person.getId()).withStatus(status)));
    }

    /** The people rows a test hands in, the fake's own family rows, and whoever the test says ever paid. */
    private PersonFinishMigration.Reads reads(final Set<String> payers, final Person... people) {
        final PersonOrphanReport.DaoSource rows = new PersonOrphanReport.DaoSource(dao);
        return new PersonFinishMigration.Reads() {
            @Override
            public List<Person> people() {
                return List.of(people);
            }

            @Override
            public List<Family> families() {
                return rows.families();
            }

            @Override
            public Set<String> payers() {
                return payers;
            }

            @Override
            public Map<String, String> eventContents() {
                return events.contents();
            }

            @Override
            public boolean replaceEvent(final String eventId, final String expected, final String replacement) {
                return events.replace(eventId, expected, replacement);
            }
        };
    }
}
