package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.mockito.Mockito;
import org.paulsens.trip.action.PersonRemovalCommands.Outcome;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.RemovalFixtures.actor;
import static org.paulsens.trip.action.RemovalFixtures.join;
import static org.paulsens.trip.action.RemovalFixtures.register;
import static org.paulsens.trip.action.RemovalFixtures.saved;
import static org.paulsens.trip.action.RemovalFixtures.savedOrg;
import static org.paulsens.trip.action.RemovalFixtures.savedTrip;

/**
 * A person the old trash icon soft-deleted: the row was marked and every other table left alone, so no lookup finds
 * them, yet rosters, registrations, event sign-ups, privileges, memberships and person data still name them. A site
 * admin merges such a record into the live one, or finishes its removal ({@code docs/person-delete.md}).
 */
public class PersonOldDeleteTest {

    private static final List<String> TRIP_BASES = List.of(PrivilegeCommands.TRIP_MGR, PrivilegeCommands.TRIP_VIEW,
            PrivilegeCommands.TRIP_FIN_ADMIN, PrivilegeCommands.TRIP_FIN_VIEW);

    private DAO dao;
    private Person keeper;
    private Person old;
    private Organization theirs;
    private Organization shared;
    private Trip festival;
    private Trip conference;
    private Trip retreat;
    private List<TripEvent> days;
    private DataId todo;

    /**
     * The shape found in production on 2026-12-26: the deleted record in two organizations, the live one in only
     * the second; two ended trips of the first with a roster place and a confirmed registration each, four event
     * sign-ups on one, trip privileges on those two and on a third trip, a blank room number and a to-do.
     */
    @BeforeMethod
    public void setUp() throws IOException {
        dao = DAO.getInstance();
        keeper = saved("Keeper");
        old = saved("Olden");
        theirs = savedOrg("Theirs", null, null);
        shared = savedOrg("Shared", null, null);
        join(old, theirs);
        join(old, shared);
        join(keeper, shared);
        festival = savedTrip("Festival", -500, -490, theirs, old);
        conference = savedTrip("Conference", -300, -290, theirs, old);
        retreat = savedTrip("Retreat", -600, -590, theirs);
        register(festival, old, Registration.Status.CONFIRMED);
        register(conference, old, Registration.Status.CONFIRMED);
        days = new ArrayList<>();
        for (int day = 1; day <= 4; day++) {
            final TripEvent event = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Day " + day, null,
                    conference.getStartDate().plusDays(day), conference.getStartDate().plusDays(day).plusHours(8),
                    new ArrayList<>(List.of(old.getId())), new HashMap<>());
            Assert.assertTrue(dao.saveTripEvent(event));
            days.add(event);
        }
        conference.setTripEvents(new ArrayList<>(days));
        Assert.assertTrue(dao.saveTrip(conference));
        for (final Trip trip : List.of(festival, conference, retreat)) {
            for (final String base : TRIP_BASES) {
                Assert.assertTrue(dao.savePrivilege(new Privilege(Privilege.idFor(base, trip.getId()), "test",
                        new ArrayList<>(List.of(old.getId())))));
            }
        }
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(old.getId())
                .dataId(DataId.from("room" + conference.getId())).type("room").content("").build()));
        todo = DataId.from(RandomData.genAlpha(18));
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(old.getId()).dataId(todo)
                .type("todo").content(Map.of("value", "IN_PROGRESS")).build()));
        trashIcon(old);
    }

    /** What the old trash icon did: mark the row, save it, and nothing else. */
    private void trashIcon(final Person person) throws IOException {
        final Person stored = dao.getPerson(person.getId(), Cached.NO).orElseThrow();
        stored.delete();
        Assert.assertTrue(dao.savePerson(stored));
        Assert.assertTrue(dao.getPerson(person.getId(), Cached.NO).isEmpty(), "no lookup finds the row any more");
    }

    private PersonRemovalCommands as(final OrgCommands orgs) {
        return new PersonRemovalCommands(() -> orgs,
                () -> new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())),
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
    }

    private boolean holds(final Person person, final String base, final Trip trip) {
        return dao.getPrivilege(Privilege.idFor(base, trip.getId()), Cached.NO)
                .map(row -> row.getPeople().contains(person.getId())).orElse(false);
    }

    @Test
    public void aSiteAdminMergesAnOldDeletedRecordIntoTheLiveOne() throws IOException {
        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        final PersonInventory inventory = removal.mergeInventory(old.getId(), keeper.getId());
        Assert.assertNotNull(inventory, "a site admin can open the old record");
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        final LocalDateTime deletedOn = dao.getStoredPerson(old.getId()).orElseThrow().getDeleted();

        final Outcome outcome = removal.merge(old.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        for (final Trip trip : List.of(festival, conference)) {
            final Trip stored = dao.getTrip(trip.getId(), Cached.NO).orElseThrow();
            Assert.assertTrue(stored.getPeople().contains(keeper.getId()), trip.getTitle() + ": the place moved");
            Assert.assertFalse(stored.getPeople().contains(old.getId()), trip.getTitle() + ": the old one left");
            Assert.assertEquals(dao.getRegistration(trip.getId(), keeper.getId(), Cached.NO).orElseThrow().getStatus(),
                    Registration.Status.CONFIRMED, trip.getTitle());
            Assert.assertTrue(dao.getRegistration(trip.getId(), old.getId(), Cached.NO).isEmpty(), trip.getTitle());
        }
        for (final TripEvent day : days) {
            final List<Person.Id> going = dao.getTripEvent(day.getId(), Cached.NO).getParticipants();
            Assert.assertTrue(going.contains(keeper.getId()), day.getTitle());
            Assert.assertFalse(going.contains(old.getId()), day.getTitle());
        }
        for (final Trip trip : List.of(festival, conference, retreat)) {
            for (final String base : TRIP_BASES) {
                Assert.assertTrue(holds(keeper, base, trip), base + " on " + trip.getTitle() + " came along");
                Assert.assertFalse(holds(old, base, trip), base + " on " + trip.getTitle() + " left the old one");
            }
        }
        final Person kept = dao.getPerson(keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(kept.getOrgIds().contains(theirs.getId()), "the keeper joined the trips' organization");
        Assert.assertTrue(dao.getOrgMembers(theirs.getId(), Cached.NO).stream()
                .anyMatch(member -> keeper.getId().equals(member.getPersonId())));
        for (final Organization org : List.of(theirs, shared)) {
            Assert.assertTrue(dao.getOrgMembers(org.getId(), Cached.NO).stream()
                    .noneMatch(member -> old.getId().equals(member.getPersonId())), org.getName());
        }
        Assert.assertTrue(dao.getPersonDataValues(old.getId(), Cached.NO).isEmpty(), "no person data is left");
        Assert.assertTrue(dao.getPersonDataValues(keeper.getId(), Cached.NO).containsKey(todo),
                "the to-do came along");

        final Person row = dao.getStoredPerson(old.getId()).orElseThrow();
        Assert.assertEquals(row.getFirst(), "Deleted (Olden)");
        Assert.assertEquals(row.getLast(), "Deleted (" + old.getLast() + ")");
        Assert.assertNull(row.getEmail());
        Assert.assertTrue(row.getOrgIds().isEmpty());
        Assert.assertEquals(row.getDeleted(), deletedOn, "the day it was really deleted stands");
        Assert.assertTrue(dao.getPerson(old.getId(), Cached.NO).isEmpty(), "and it is still deleted");

        // The same merge posted again (a double click, a retry) finds nobody: the marked names are not offered
        // to the person who stays, and nothing kept under the old record moves a second time.
        Assert.assertNull(removal.mergeInventory(old.getId(), keeper.getId()));
        Assert.assertFalse(removal.merge(old.getId(), keeper.getId(),
                new PersonRemovalCommands.MergePlan(Map.of(), Set.of("first")), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getPerson(keeper.getId(), Cached.NO).orElseThrow().getFirst(), "Keeper");
    }

    /**
     * An old record still holds its roster places, so its chat rows pass by the rule a live duplicate's do
     * ({@code PersonMerge.moveMemberships}): with the place, as the row was, and not where the place is dropped.
     */
    @Test
    public void anOldRecordsChatRowsPassWithItsPlaces() throws IOException {
        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        final Trip upcoming = savedTrip("Upcoming", 30, 40, theirs);
        upcoming.setPeople(new ArrayList<>(List.of(old.getId())));
        Assert.assertTrue(dao.saveTrip(upcoming));
        final Instant since = Instant.parse("2025-06-01T00:00:00Z");
        final ChatChannel.Id movedChat = ChatChannel.Id.forTrip(festival.getId());
        final ChatChannel.Id droppedChat = ChatChannel.Id.forTrip(upcoming.getId());
        for (final ChatChannel.Id channel : List.of(movedChat, droppedChat)) {
            Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(channel, old.getId(), since)));
        }
        final PersonInventory inventory = removal.mergeInventory(old.getId(), keeper.getId());
        Assert.assertNotNull(inventory.finding("CHAT_MEMBERSHIPS"), "test setup: the chats are found");

        final Outcome outcome = removal.merge(old.getId(), keeper.getId(), RemovalFixtures.answered(inventory,
                Map.of("TRIP:" + upcoming.getId(), PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final ChatMembership kept = dao.getChatMembership(movedChat, keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(kept.isJoined());
        Assert.assertEquals(kept.getJoinedAt(), since, "the old record's own floor, never the merge");
        Assert.assertTrue(dao.getChatMembership(droppedChat, keeper.getId(), Cached.NO).isEmpty(),
                "no row in the chat of a trip whose place stayed with the old record");
    }

    @Test
    public void aSiteAdminFinishesAnOldRemoval() throws IOException {
        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        final PersonInventory inventory = removal.inventory(old.getId());
        Assert.assertNotNull(inventory);
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        final Outcome outcome = removal.remove(old.getId(), "delete", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        for (final Trip trip : List.of(festival, conference)) {
            Assert.assertFalse(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople().contains(old.getId()));
            Assert.assertTrue(dao.getRegistration(trip.getId(), old.getId(), Cached.NO).isEmpty(), trip.getTitle());
        }
        for (final TripEvent day : days) {
            Assert.assertFalse(dao.getTripEvent(day.getId(), Cached.NO).getParticipants().contains(old.getId()));
        }
        for (final Trip trip : List.of(festival, conference, retreat)) {
            for (final String base : TRIP_BASES) {
                Assert.assertFalse(holds(old, base, trip), base + " on " + trip.getTitle());
            }
        }
        Assert.assertTrue(dao.getPersonDataValues(old.getId(), Cached.NO).isEmpty());
        Assert.assertTrue(dao.getOrgMembers(theirs.getId(), Cached.NO).stream()
                .noneMatch(member -> old.getId().equals(member.getPersonId())));
        Assert.assertEquals(dao.getStoredPerson(old.getId()).orElseThrow().getFirst(), "Deleted (Olden)");
        // Finished, it is gone for a site admin too, as someone a removal took away is: not opened, not removed
        // again, not merged, and its name is not wrapped twice.
        Assert.assertNull(removal.oldRecord(old.getId()));
        Assert.assertNull(removal.inventory(old.getId()));
        Assert.assertFalse(removal.remove(old.getId(), "delete", actor(keeper)).isOk());
        Assert.assertNull(removal.mergeInventory(old.getId(), keeper.getId()));
        Assert.assertEquals(dao.getStoredPerson(old.getId()).orElseThrow().getFirst(), "Deleted (Olden)");
    }

    /** The sheet for an old record does not promise what does not happen: its two names are kept, marked. */
    @Test
    public void theSheetSaysAnOldRecordKeepsItsName() {
        final PersonInventory inventory = as(TenancyFixtures.asSiteAdmin()).inventory(old.getId());
        Assert.assertTrue(inventory.isOldRecord());
        Assert.assertTrue(inventory.finding("PROFILE").getWhy().contains("marked \"Deleted\""),
                inventory.finding("PROFILE").getWhy());
        final PersonInventory.FateGroup kept = inventory.getFateGroups().stream()
                .filter(group -> group.getFate() == PersonInventory.Fate.SCRUB).findFirst().orElseThrow();
        Assert.assertEquals(kept.getLabel(), "Kept, with contact details removed");
        final PersonInventory live = as(TenancyFixtures.asSiteAdmin()).inventory(keeper.getId());
        Assert.assertFalse(live.isOldRecord());
        Assert.assertEquals(live.getFateGroups().stream()
                .filter(group -> group.getFate() == PersonInventory.Fate.SCRUB).findFirst().orElseThrow().getLabel(),
                "Kept, with name and contact details removed");
    }

    /**
     * The usual duplicate: the live record took the old one's address after it was deleted. The address, its login,
     * its delivery problem and the reminders mailed to it are the live person's now, and every one of them stays.
     */
    @Test
    public void anAddressALivePersonNowHoldsIsNotTheOldRecords() throws IOException {
        final String address = dao.getStoredPerson(old.getId()).orElseThrow().getEmail();
        final Person live = dao.getPerson(keeper.getId(), Cached.NO).orElseThrow();
        live.setEmail(address);
        Assert.assertTrue(dao.savePerson(live));
        TenancyFixtures.giveLogin(live, "user");
        Assert.assertTrue(dao.saveMailProblem(new MailProblem(address, MailProblem.Kind.BOUNCE, Instant.now(),
                "Permanent", null)));
        Assert.assertTrue(dao.claimReminderSend(ReminderSend.builder().tripId(festival.getId()).reminderId("r1")
                .sendDate(LocalDate.now()).personId(keeper.getId()).personName("Keeper").toEmail(address)
                .subject("Pack your bags").at(Instant.now()).build()));

        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        final PersonInventory inventory = removal.mergeInventory(old.getId(), keeper.getId());
        Assert.assertNull(inventory.finding("LOGIN"), "the sign-in is the keeper's, and is not said to go");
        Assert.assertNull(inventory.finding("MAIL_PROBLEM"), "so is the delivery problem");
        final Outcome outcome = removal.merge(old.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        Assert.assertEquals(dao.getCredsForCodeLogin(address, Cached.NO).getUserId(), keeper.getId());
        Assert.assertTrue(dao.getMailProblem(address, Cached.NO).isPresent());
        final ReminderSend sent = dao.getReminderSends(festival.getId()).stream()
                .filter(send -> keeper.getId().equals(send.getPersonId())).findFirst().orElseThrow();
        Assert.assertEquals(sent.getToEmail(), address, "the keeper's reminder still says where it went");
        Assert.assertEquals(sent.getPersonName(), "Keeper");
        Assert.assertEquals(dao.getPerson(keeper.getId(), Cached.NO).orElseThrow().getEmail(), address);
    }

    /** The sole-manager check is fixed from the drawer for an old record as it is for a live person. */
    @Test
    public void aSoleManagersSeatIsPassedOnFromAnOldRecord() throws IOException {
        final Person manager = saved("Manager");
        final Person kin = saved("Kin");
        final Family family = new Family(null, new ArrayList<>(List.of(manager.getId(), kin.getId())),
                new ArrayList<>(List.of(manager.getId())), manager.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        RemovalFixtures.setFamily(manager, family);
        RemovalFixtures.setFamily(kin, family);
        trashIcon(manager);

        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        Assert.assertTrue(removal.inventory(manager.getId()).isBlocked(), "the family would have no manager");
        final Outcome made = removal.makeManager(manager.getId(), kin.getId(), actor(keeper));
        Assert.assertTrue(made.isOk(), made.getMessage());
        final PersonInventory after = removal.inventory(manager.getId());
        Assert.assertFalse(after.isBlocked(), "" + after.getBlockers());
        Assert.assertTrue(removal.remove(manager.getId(), "delete", actor(keeper)).isOk());
    }

    /** Only a site admin: the old row may no longer say which organizations it was in, so no other reach is judged. */
    @Test
    public void nobodyElseOpensAnOldDeletedRecord() throws IOException {
        final Person admin = saved("Admin");
        join(admin, theirs);
        join(admin, shared);
        TenancyFixtures.grantPeopleAdmin(theirs, admin);
        TenancyFixtures.grantPeopleAdmin(shared, admin);
        final PersonRemovalCommands removal = as(TenancyFixtures.orgsFor(admin));
        // The read the hub draws its card from: the only line here that fails if the site-admin guard goes.
        Assert.assertNull(removal.oldRecord(old.getId()), "not for a people admin of both organizations");
        Assert.assertNull(as(TenancyFixtures.orgsFor(keeper)).oldRecord(old.getId()), "nor for a plain member");
        Assert.assertNull(removal.mergeInventory(old.getId(), keeper.getId()));
        Assert.assertNull(removal.inventory(old.getId()));
        Assert.assertFalse(removal.remove(old.getId(), "delete", actor(admin)).isOk());
        Assert.assertTrue(dao.getTrip(festival.getId(), Cached.NO).orElseThrow().getPeople().contains(old.getId()));
    }

    /** The person who stays is always a live one, and a live one is never an old record. */
    @Test
    public void theKeeperIsNeverAnOldDeletedRecord() throws IOException {
        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        Assert.assertNull(removal.mergeInventory(keeper.getId(), old.getId()));
        Assert.assertNull(removal.oldRecord(keeper.getId()));
        Assert.assertNotNull(removal.oldRecord(old.getId()));
    }

    /**
     * The page asks for the record by the id in the address: the stored row for a site admin, nothing for an id
     * that is blank, live or nobody's, and nothing for anyone else.
     */
    @Test
    public void thePageOpensAnOldRecordByItsId() throws IOException {
        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        final PersonRemovalPage page = new PersonRemovalPage(() -> removal, Map::of);
        final Person shown = page.oldRecord(old.getId().getValue());
        Assert.assertNotNull(shown);
        Assert.assertEquals(shown.getFirst(), "Olden");
        Assert.assertNotNull(shown.getDeleted());
        Assert.assertSame(page.oldRecord(old.getId().getValue()), shown, "read once per request");
        Assert.assertNull(page.oldRecord(null));
        Assert.assertNull(page.oldRecord(" "));
        Assert.assertNull(page.oldRecord(keeper.getId().getValue()));
        Assert.assertNull(page.oldRecord(RandomData.genAlpha(12)));

        final Person admin = saved("Admin");
        join(admin, theirs);
        TenancyFixtures.grantPeopleAdmin(theirs, admin);
        final PersonRemovalCommands scoped = as(TenancyFixtures.orgsFor(admin));
        Assert.assertNull(new PersonRemovalPage(() -> scoped, Map::of).oldRecord(old.getId().getValue()));
    }

    /**
     * Someone a removal took away is gone for a site admin too: the row reads "Deleted Account", the removal is
     * finished, and what was kept under them is not for a later merge to hand to somebody.
     */
    @Test
    public void someoneARemovalTookAwayIsNotAnOldRecord() throws IOException {
        final PersonRemovalCommands removal = as(TenancyFixtures.asSiteAdmin());
        final Person gone = saved("Gone");
        Assert.assertTrue(removal.remove(gone.getId(), "delete", actor(keeper)).isOk());
        Assert.assertNull(removal.oldRecord(gone.getId()));
        Assert.assertNull(removal.inventory(gone.getId()));
        Assert.assertNull(removal.mergeInventory(gone.getId(), keeper.getId()));
    }
}
