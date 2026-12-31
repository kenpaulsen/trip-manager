package org.paulsens.trip.migrate;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.paulsens.trip.action.ChatCommands;
import org.paulsens.trip.action.PersonRemovalCommands;
import org.paulsens.trip.action.PhotoChatCommands;
import org.paulsens.trip.action.ProfilePhotoCommands;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.migrate.PersonOrphanReport.Store;
import org.paulsens.trip.migrate.PersonOrphanReport.Tally;
import org.paulsens.trip.model.Address;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * The soft-deleted people report in local mode: an old-style soft delete (only the {@code deleted} stamp) is listed
 * with everything that still names the person, and a person removed through the real admin cascade shows nothing
 * but the scrubbed row and the money it keeps. A deleted person leaves the cache and the fake's people scan lists
 * only what was saved, among it other classes' people, so each test hands the report the deleted row itself.
 */
public class PersonOrphanReportTest {

    private DAO dao;

    @BeforeClass
    public void seed() {
        dao = DAO.getInstance();
        FakeData.addFakeData();
    }

    @Test
    public void anOldSoftDeleteIsListedWithEverythingThatStillNamesThem() throws IOException {
        final Address home = new Address();
        home.setStreet("1 Main St");
        final Person built = Person.builder().first("Gone").last("T" + TestPeople.unique())
                .email(TestPeople.address("gone")).cell("5551234567").notes("a note").address(home)
                .birthdate(LocalDate.of(1970, 1, 2)).sex(Person.Sex.Female).build();
        built.setEmergencyContactName("Mom");
        final Person gone = TestPeople.save(built);
        final Person keeper = TestPeople.savedPerson("keeper");
        final Organization org = TenancyFixtures.org("Orphans", gone);
        TenancyFixtures.makeOrgAdmin(org, gone);
        final Trip trip = TenancyFixtures.tripOwnedBy(org, gone);
        trip.addDirectorId(gone.getId());
        trip.addFacilitatorId(gone.getId());
        trip.getTripEvents().add(new TripEvent(UUID.randomUUID().toString(), null, "Walk", null, null, null,
                List.of(gone.getId()), Map.of(gone.getId(), "their note")));
        Assert.assertTrue(dao.saveTrip(trip));
        final Person.Id me = gone.getId();
        Assert.assertTrue(dao.saveRegistration(new Registration(trip.getId(), me)));
        Assert.assertTrue(dao.saveReservation(Reservation.builder().tripId(trip.getId()).orgId(trip.getOrgId())
                .occupants(new ArrayList<>(List.of(me))).build()));
        final String orgId = org.getId().getValue();
        Assert.assertTrue(dao.savePrivilege(new Privilege("tripManager" + trip.getId(), "Trip", List.of(me))));
        Assert.assertTrue(dao.savePrivilege(new Privilege("peopleAdmin" + orgId, "People", List.of(me))));
        Assert.assertTrue(dao.savePrivilege(new Privilege("orphanReport" + TestPeople.unique(), "Global",
                List.of(me))));
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(me).dataId(DataId.newInstance())
                .type("string").content("x").build()));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(ChatChannel.Id.forTrip(trip.getId()), me,
                Instant.now())));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(ChatChannel.Id.forSupport(), me,
                Instant.now())));
        Assert.assertTrue(dao.addGuestChatChannel(me, ChatChannel.Id.forTrip(UUID.randomUUID().toString())));
        Assert.assertTrue(dao.saveMailProblem(new MailProblem(gone.getEmail(), MailProblem.Kind.BOUNCE,
                Instant.now(), "Permanent", null)));
        TenancyFixtures.giveLogin(gone, "user");
        Assert.assertTrue(dao.savePasskey(new PasskeyCredential("orphan-" + TestPeople.unique(), me,
                gone.getEmail(), "aGFuZGxl", "cose", 0, null, "key", "localhost", 1L, 1L)));
        final Family family = Family.builder().memberIds(List.of(me, keeper.getId()))
                .managerIds(List.of(keeper.getId())).build();
        Assert.assertTrue(dao.saveFamily(family));
        final Person manager = TenancyFixtures.reload(keeper);
        manager.getManagedUsers().add(me);
        Assert.assertTrue(dao.savePerson(manager));
        transaction(me, orgId, -25f);

        // The old trash icon: the stamp, nothing else.
        final Person stamped = TenancyFixtures.reload(gone);
        stamped.delete();
        Assert.assertTrue(dao.savePerson(stamped));

        final PersonOrphanReport.Result result = report(List.of(stamped, manager, keeper)).scan();
        Assert.assertEquals(result.scanned(), 3);
        Assert.assertEquals(result.tallies().size(), 1, "only the stamped row is deleted");
        final Tally tally = result.tallies().get(0);
        Assert.assertEquals(tally.id(), me);
        Assert.assertEquals(tally.rowFields(), List.of("name", "sex", "email", "cell", "address", "birthdate",
                "emergencyContact", "notes", "orgIds"));
        for (final Store store : List.of(Store.LOGIN, Store.PASSKEYS, Store.ORG_MEMBERS, Store.ORG_ADMINS,
                Store.ROSTERS, Store.DIRECTORS, Store.FACILITATORS, Store.REGISTRATIONS, Store.EVENT_PARTICIPANTS,
                Store.EVENT_NOTES, Store.ROOMS, Store.PRIVILEGES_GLOBAL, Store.PRIVILEGES_TRIP, Store.PRIVILEGES_ORG,
                Store.PERSON_DATA, Store.TRIP_CHATS, Store.SUPPORT_CHAT, Store.CHAT_GUEST, Store.MAIL_PROBLEM,
                Store.FAMILY, Store.MANAGED_BY, Store.TRANSACTIONS)) {
            Assert.assertEquals(tally.count(store), 1, store.name());
        }
        Assert.assertEquals(tally.count(Store.STORE_ORDERS), 0);
        Assert.assertEquals(tally.transactionCents(), -2500L);
        Assert.assertEquals(tally.leftovers(), 9 + 21, "nine row fields and one row in each of 21 stores");

        final String text = PersonOrphanReport.render(result, Instant.parse("2026-12-19T00:00:00Z"));
        Assert.assertTrue(text.contains("### " + me.getValue()), text);
        Assert.assertTrue(text.contains("- people row: personal details: 9 (name, sex, email, cell, "
                + "address, birthdate, emergencyContact, notes, orgIds)"), text);
        Assert.assertTrue(text.contains("| trips: rosters | 1 | 1 |"), text);
        Assert.assertTrue(text.contains("- transactions (kept by design): 1, sum -25.00"), text);
        Assert.assertTrue(text.contains("With leftovers (the kept money records aside): 1."), text);
        Assert.assertTrue(text.contains(PersonOrphanReport.NOT_CHECKED), text);
        Assert.assertTrue(result.walked().trips() > 0 && result.walked().organizations() > 0, "a real walk");
        Assert.assertTrue(text.contains(" trip(s), "), text);
        Assert.assertFalse(text.contains(gone.getEmail()), "the report names fields, never a value");
        Assert.assertFalse(text.contains("5551234567"));
    }

    @Test
    public void aPersonRemovedThroughTheCascadeShowsOnlyTheScrubbedRowAndMoney() throws IOException {
        final Person leaving = TestPeople.save(Person.builder().first("Leaving").last("T" + TestPeople.unique())
                .email(TestPeople.address("leaving")).cell("5559876543").notes("note").sex(Person.Sex.Male)
                .build());
        final Person.Id me = leaving.getId();
        final Organization org = TenancyFixtures.org("Removed", leaving);
        final Trip past = Trip.builder().id(UUID.randomUUID().toString()).title("Past " + TestPeople.unique())
                .startDate(LocalDateTime.now().minusDays(30)).endDate(LocalDateTime.now().minusDays(20))
                .people(new ArrayList<>(List.of(me))).build();
        past.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao.saveTrip(TenancyFixtures.tenanted(past)));
        Assert.assertTrue(dao.saveRegistration(new Registration(past.getId(), me)
                .withStatus(Registration.Status.CONFIRMED)));
        Assert.assertTrue(dao.savePrivilege(new Privilege("tripManager" + past.getId(), "Trip", List.of(me))));
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(me).dataId(DataId.newInstance())
                .type("string").content("x").build()));
        Assert.assertTrue(dao.addGuestChatChannel(me, ChatChannel.Id.forTrip(UUID.randomUUID().toString())));
        Assert.assertTrue(dao.saveMailProblem(new MailProblem(leaving.getEmail(), MailProblem.Kind.BOUNCE,
                Instant.now(), "Permanent", null)));
        TenancyFixtures.giveLogin(leaving, "user");
        final ChatCommands chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        Assert.assertTrue(chat.send(past.getId(), me, "hello", null, null,
                new AuditActor(leaving.getEmail(), me.getValue())).isOk(), "a joined trip chat");
        transaction(me, org.getId().getValue(), -10f);
        transaction(me, org.getId().getValue(), 10f);

        final DAO spy = Mockito.spy(dao);
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final ProfilePhotoCommands photos = Mockito.mock(ProfilePhotoCommands.class);
        final PersonRemovalCommands removal = new PersonRemovalCommands(TenancyFixtures::asSiteAdmin, () -> chat,
                () -> photoChat, () -> photos, TokenService::getInstance) {
            @Override
            protected DAO dao() {
                return spy;
            }
        };
        final PersonRemovalCommands.Outcome outcome = removal.remove(me, "delete",
                new AuditActor("admin@test", "admin"));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        final ArgumentCaptor<Person> saved = ArgumentCaptor.forClass(Person.class);
        Mockito.verify(spy, Mockito.atLeastOnce()).savePerson(saved.capture());
        final Person scrubbed = saved.getAllValues().stream()
                .filter(person -> me.equals(person.getId()) && person.getDeleted() != null)
                .reduce((first, second) -> second).orElseThrow();

        final PersonOrphanReport.Result result = report(List.of(scrubbed)).scan();
        final Tally tally = result.tallies().get(0);
        Assert.assertEquals(tally.rowFields(), List.of(), "the scrub cleared every personal field");
        Assert.assertEquals(tally.leftovers(), 0, "nothing left: " + PersonOrphanReport.render(result,
                Instant.now()));
        Assert.assertEquals(tally.count(Store.TRANSACTIONS), 2, "money is kept by design");
        Assert.assertEquals(tally.transactionCents(), 0L);
        Assert.assertTrue(PersonOrphanReport.render(result, Instant.now())
                .contains("Nothing found in the stores checked, beyond the scrubbed row and the kept money records."));
    }

    /** A record the old trash icon deleted, once a site admin has finished it, reads as scrubbed: no leftovers. */
    @Test
    public void anOldRecordFinishedByASiteAdminShowsNoLeftovers() throws IOException {
        final Person old = TestPeople.save(Person.builder().first("Olden").last("T" + TestPeople.unique())
                .email(TestPeople.address("olden")).cell("5550001111").sex(Person.Sex.Female).build());
        final Person.Id me = old.getId();
        final Organization org = TenancyFixtures.org("Finished", old);
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(me).dataId(DataId.newInstance())
                .type("string").content("x").build()));
        final Person marked = dao.getPerson(me, Cached.NO).orElseThrow();
        marked.delete();
        Assert.assertTrue(dao.savePerson(marked), "the old trash icon: the row marked, nothing else touched");
        Assert.assertTrue(report(List.of(dao.getStoredPerson(me).orElseThrow())).scan().tallies().get(0)
                .leftovers() > 0, "before: the membership, the person data and the row's details");

        final ChatCommands chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PersonRemovalCommands removal = new PersonRemovalCommands(TenancyFixtures::asSiteAdmin, () -> chat,
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
        final PersonRemovalCommands.Outcome outcome = removal.remove(me, "delete",
                new AuditActor("admin@test", "admin"));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final Person finished = dao.getStoredPerson(me).orElseThrow();
        Assert.assertEquals(finished.getFirst(), "Deleted (Olden)");
        final Tally tally = report(List.of(finished)).scan().tallies().get(0);
        Assert.assertEquals(tally.rowFields(), List.of(), "the marked names are the scrub's, not a leftover");
        Assert.assertEquals(tally.leftovers(), 0, "nothing left in " + org.getName());
    }

    @Test
    public void noDeletedPeopleIsAnEmptyReport() {
        final PersonOrphanReport.Result result = report(List.of(TestPeople.savedPerson("alive"))).scan();
        Assert.assertEquals(result.tallies(), List.of());
        final String text = PersonOrphanReport.render(result, Instant.now());
        Assert.assertTrue(text.contains("Soft-deleted: 0."), text);
        Assert.assertTrue(text.contains("Walked: nothing"), text);
        Assert.assertTrue(text.contains("| registrations | 0 | 0 |"), text);
    }

    @Test
    public void theCommandLineWritesTheReportAndRefusesAnythingElse() throws IOException {
        final Person stamped = TestPeople.savedPerson("cli");
        stamped.delete();
        final PersonOrphanReport cli = report(List.of(stamped));
        final Path dir = Files.createTempDirectory("orphans");
        final Path file = dir.resolve("sub").resolve("report.md");
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        Assert.assertEquals(cli.run(new String[] {"--out", file.toString()}, out, Instant.now()), 0);
        Assert.assertTrue(Files.readString(file).contains("### " + stamped.getId().getValue()));
        Assert.assertTrue(bytes.toString(StandardCharsets.UTF_8).contains("Wrote " + file));
        Assert.assertEquals(cli.run(new String[0], out, Instant.now()), 0, "stdout only");
        Assert.assertEquals(cli.run(new String[] {"--apply"}, out, Instant.now()), 1, "there is no apply");
        Assert.assertEquals(cli.run(new String[] {"--out", "--yes"}, out, Instant.now()), 1);
        Assert.assertEquals(cli.run(new String[] {"--out", dir.toString()}, out, Instant.now()), 1,
                "a directory is not a file: the failure is reported, not thrown");
        Assert.assertTrue(bytes.toString(StandardCharsets.UTF_8).contains("ERROR: "));
        Assert.assertEquals(PersonOrphanReport.money(-1L), "-0.01");
    }

    @Test
    public void theLiveSourceParsesRowsAndRefusesABrokenOne() throws IOException {
        final PersonOrphanReport.DaoSource live = new PersonOrphanReport.DaoSource(dao);
        Assert.assertFalse(live.people().isEmpty(), "local mode scans the seeded people");
        final Family family = Family.builder().memberIds(List.of(Person.Id.newInstance())).build();
        Assert.assertTrue(dao.saveFamily(family));
        Assert.assertTrue(live.families().stream().anyMatch(row -> row.getId().equals(family.getId())));
        final Map<String, AttributeValue> noContent = Map.of("id", AttributeValue.fromS("p1"));
        Assert.assertThrows(IllegalStateException.class,
                () -> PersonOrphanReport.DaoSource.parse(dao.getMapper(), List.of(noContent), Person.class));
        final Map<String, AttributeValue> broken = Map.of("content", AttributeValue.fromS("{not json"));
        Assert.assertThrows(IllegalStateException.class,
                () -> PersonOrphanReport.DaoSource.parse(dao.getMapper(), List.of(broken), Person.class));
    }

    private PersonOrphanReport report(final List<Person> people) {
        final PersonOrphanReport.DaoSource live = new PersonOrphanReport.DaoSource(dao);
        return new PersonOrphanReport(dao, new PersonOrphanReport.Source() {
            @Override
            public List<Person> people() {
                return people;
            }

            @Override
            public List<Family> families() {
                return live.families();
            }
        });
    }

    private void transaction(final Person.Id person, final String orgId, final float amount) throws IOException {
        final Transaction tx = new Transaction(UUID.randomUUID().toString(), person, null, Transaction.Type.Tx,
                amount < 0 ? Transaction.TransactionType.Bill : Transaction.TransactionType.Payment,
                LocalDateTime.now(), amount, "Trip", null, null);
        tx.setOrgId(orgId);
        Assert.assertTrue(dao.saveTransaction(tx));
    }
}
