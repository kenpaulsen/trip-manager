package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.mockito.Mockito;
import org.paulsens.trip.action.PersonInventory.Check;
import org.paulsens.trip.action.PersonInventory.Fate;
import org.paulsens.trip.action.PersonRemovalCommands.MergePlan;
import org.paulsens.trip.action.PersonRemovalCommands.Outcome;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Status;
import org.paulsens.trip.model.TodoItem;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatAppearance;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatNotifyPref;
import org.paulsens.trip.pay.LodgingBiller;
import org.paulsens.trip.push.PushDevices;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.RemovalFixtures.actor;
import static org.paulsens.trip.action.RemovalFixtures.join;
import static org.paulsens.trip.action.RemovalFixtures.room;
import static org.paulsens.trip.action.RemovalFixtures.saved;
import static org.paulsens.trip.action.RemovalFixtures.savedOrg;
import static org.paulsens.trip.action.RemovalFixtures.savedTrip;
import static org.paulsens.trip.action.RemovalFixtures.setFamily;

/**
 * The merge's carry-overs that {@link PersonRemovalCommandsTest} does not reach: family, organizations, rooms,
 * chats, block lists and person data, and the page bean that posts the choices.
 */
public class PersonMergeTest {

    private DAO dao;
    private ChatCommands chat;
    private PersonRemovalCommands removal;

    @BeforeMethod
    public void setUp() {
        dao = DAO.getInstance();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final ProfilePhotoCommands profilePhotos = Mockito.mock(ProfilePhotoCommands.class);
        final OrgCommands orgs = TenancyFixtures.asSiteAdmin();
        removal = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat, () -> profilePhotos,
                TokenService::getInstance);
    }

    @Test
    public void theKeeperTakesTheDuplicatesPlaces() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person kid = saved("Kid");
        final Person neighbor = saved("Neighbor");
        final Organization shared = savedOrg("Shared", null, null);
        final Organization only = savedOrg("Only theirs", null, dup);
        join(keeper, shared);
        join(dup, shared);
        join(dup, only);
        join(neighbor, shared);
        final Family family = new Family(null, new ArrayList<>(List.of(dup.getId(), kid.getId())),
                new ArrayList<>(List.of(dup.getId())), dup.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(dup, family);
        final Trip past = savedTrip("Past", -40, -30, shared, dup, neighbor);
        final Trip upcoming = savedTrip("Upcoming", 30, 40, shared, dup);
        final Trip onlyTrip = savedTrip("Only theirs trip", 50, 60, only, dup);
        final ChatChannel removedFrom = chat.ensureChannel(past.getId(), actor(dup));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(removedFrom.getId(), dup.getId(),
                java.time.Instant.now())));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(removedFrom.getId(), keeper.getId(),
                java.time.Instant.now()).withRemoved(java.time.Instant.now(), "spam", "moderator")));
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(dup.getId())
                .dataId(PushDevices.PUSH_DEVICES_ID).type("PushDevices").content("[]").build()));
        final Reservation pastRoom = room(past, dup);
        final Reservation nextRoom = room(upcoming, dup);
        final ChatChannel channel = chat.ensureChannel(upcoming.getId(), actor(dup));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(channel.getId(), dup.getId(),
                java.time.Instant.now())));
        Assert.assertTrue(new BlockListCommands().block(neighbor.getId(), dup.getId()).ok());
        Assert.assertTrue(new BlockListCommands().block(dup.getId(), neighbor.getId()).ok());
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(dup.getId())
                .dataId(DataId.from("note-" + RandomData.genAlpha(6))).type("Note").content("bring a hat").build()));

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        Assert.assertEquals(inventory.finding("FAMILY").getFate(), Fate.MOVE);
        Assert.assertEquals(inventory.finding("ORG_ADMIN:" + only.getId().getValue()).getFate(), Fate.MOVE);
        Assert.assertEquals(inventory.finding("ROOM:" + upcoming.getId()).getDefaultChoice(),
                PersonRemovalCommands.MOVE);

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge",
                actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final Person kept = dao.getPerson(keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(kept.getFamilyId(), family.getId(), "the keeper joined the family");
        final Family after = dao.getFamily(family.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(after.isManager(keeper.getId()), "as its manager");
        Assert.assertTrue(kept.getManagedUsers().contains(kid.getId()), "and manages its members");
        Assert.assertTrue(dao.getTrip(onlyTrip.getId(), Cached.NO).orElseThrow().getPeople()
                .contains(keeper.getId()), "a trip of an organization the keeper was not in moved too");
        Assert.assertFalse(dao.getChatMembership(removedFrom.getId(), keeper.getId(), Cached.NO).orElseThrow()
                .isJoined(), "a moderator's removal of the keeper stands");
        Assert.assertNull(dao.getPersonDataValues(keeper.getId(), Cached.NO).get(PushDevices.PUSH_DEVICES_ID),
                "the duplicate's phones are not the keeper's");
        Assert.assertFalse(after.isMember(dup.getId()));
        Assert.assertTrue(kept.getOrgIds().contains(only.getId()), "joined the organization they lacked");
        Assert.assertTrue(dao.getOrgMember(only.getId(), keeper.getId(), Cached.NO).isPresent());
        Assert.assertTrue(dao.getOrganization(only.getId(), Cached.NO).orElseThrow().isAdmin(keeper.getId()));
        Assert.assertTrue(dao.getReservation(past.getId(), pastRoom.getId(), Cached.NO).orElseThrow()
                .getOccupants().contains(keeper.getId()), "the past room names the keeper");
        Assert.assertTrue(dao.getReservation(upcoming.getId(), nextRoom.getId(), Cached.NO).orElseThrow()
                .getOccupants().contains(keeper.getId()));
        Assert.assertTrue(dao.getChatMembership(channel.getId(), keeper.getId(), Cached.NO)
                .filter(ChatMembership::isJoined).isPresent(), "joined the chat");
        Assert.assertTrue(new BlockListCommands().isBlocked(neighbor.getId(), keeper.getId()), "still blocked");
        Assert.assertTrue(new BlockListCommands().isBlocked(keeper.getId(), neighbor.getId()), "lists combined");
        Assert.assertTrue(dao.getPersonDataValues(keeper.getId(), Cached.NO).values().stream()
                .anyMatch(row -> "bring a hat".equals(row.getContent())), "person data copied");
    }

    /** Only a to-do's owner or an admin may change it: copied as it was, the keeper's new to-do named the duplicate. */
    @Test
    public void aToDoTheDuplicateOwnedIsTheKeepersToChange() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person organizer = saved("Organizer");
        final Organization shared = savedOrg("Shared", null, null);
        join(keeper, shared);
        join(dup, shared);
        final DataId own = savedTodo(dup, dup);
        final DataId assigned = savedTodo(dup, organizer);
        final DataId unowned = savedTodo(dup, null);
        // A row the keeper already holds that names the duplicate: one an earlier run copied before the owner
        // followed (both hold it), and one staff assigned (only the keeper holds it).
        final DataId copied = savedTodo(dup, dup);
        savedTodo(keeper, dup, copied);
        final DataId staffSet = savedTodo(keeper, dup);

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge",
                actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final Map<DataId, PersonDataValue> kept = dao.getPersonDataValues(keeper.getId(), Cached.NO);
        Assert.assertEquals(ownerOf(kept.get(own)), keeper.getId(), "the duplicate's own to-do is the keeper's");
        Assert.assertEquals(ownerOf(kept.get(assigned)), organizer.getId(), "one another person owns stays theirs");
        Assert.assertNull(ownerOf(kept.get(unowned)), "one with no owner (the trip's organizers') gains none");
        Assert.assertEquals(ownerOf(kept.get(copied)), keeper.getId(), "a copy from an earlier run is put right");
        Assert.assertEquals(ownerOf(kept.get(staffSet)), keeper.getId(), "and one only the keeper holds");
    }

    /** The keeper's own to-do that names the duplicate is put right even when the duplicate's data is dropped. */
    @Test
    public void aToDoTheKeeperHoldsIsPutRightThoughTheDuplicatesDataIsDropped() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization shared = savedOrg("Shared", null, null);
        join(keeper, shared);
        join(dup, shared);
        final DataId mine = savedTodo(keeper, dup);
        final DataId theirs = savedTodo(dup, dup);

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory,
                Map.of("PERSON_DATA", PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final Map<DataId, PersonDataValue> kept = dao.getPersonDataValues(keeper.getId(), Cached.NO);
        Assert.assertEquals(ownerOf(kept.get(mine)), keeper.getId());
        Assert.assertFalse(kept.containsKey(theirs), "dropped, as chosen");
    }

    private DataId savedTodo(final Person holder, final Person owner) throws IOException {
        final DataId id = DataId.newInstance();
        savedTodo(holder, owner, id);
        return id;
    }

    private void savedTodo(final Person holder, final Person owner, final DataId id) throws IOException {
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(holder.getId()).dataId(id)
                .type(TodoStatus.TODO_PERSON_DATA_VALUE_TYPE)
                .content(Status.builder().owner(owner == null ? null : owner.getId()).build()).build()));
    }

    /** Read the way the to-do page reads it. The DAO stores JSON for the cache and the table alike: a map. */
    private static Person.Id ownerOf(final PersonDataValue row) {
        final TodoItem todo = TodoItem.builder().tripId("trip").dataId(row.getDataId()).description("To do").build();
        return new TodoStatus(todo, row).getOwner();
    }

    @Test
    public void twoFamiliesRefuseAndASharedFamilyDropsTheDuplicate() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person other = saved("Other");
        final Family theirs = new Family(null, new ArrayList<>(List.of(dup.getId(), other.getId())),
                new ArrayList<>(List.of(other.getId())), other.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(theirs));
        setFamily(dup, theirs);
        final Family mine = new Family(null, new ArrayList<>(List.of(keeper.getId())),
                new ArrayList<>(List.of(keeper.getId())), keeper.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(mine));
        setFamily(keeper, mine);
        Assert.assertEquals(removal.mergeInventory(dup.getId(), keeper.getId()).finding("FAMILY").getCheck(),
                Check.SOLE_MANAGER);

        final Family stored = dao.getFamily(theirs.getId(), Cached.NO).orElseThrow();
        stored.getMemberIds().add(keeper.getId());
        Assert.assertTrue(dao.saveFamily(stored));
        setFamily(keeper, theirs);
        Assert.assertEquals(removal.mergeInventory(dup.getId(), keeper.getId()).finding("FAMILY").getFate(),
                Fate.DELETE, "already in the same family");
    }

    @Test
    public void theManagerSeatPassesInASharedFamilyAndManagersGainANewMember() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person kid = saved("Kid");
        final Family family = new Family(null, new ArrayList<>(List.of(dup.getId(), keeper.getId(), kid.getId())),
                new ArrayList<>(List.of(dup.getId())), dup.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(dup, family);
        setFamily(keeper, family);
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("FAMILY").getFate(), Fate.MOVE, "the seat is the keeper's now");
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory, Map.of(),
                null), "merge", actor(keeper)).isOk());
        final Family after = dao.getFamily(family.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(after.isManager(keeper.getId()), "the family keeps a manager");
        Assert.assertTrue(dao.getPerson(keeper.getId(), Cached.NO).orElseThrow().getManagedUsers()
                .contains(kid.getId()));

        final Person parent = saved("Parent");
        final Person member = saved("Member");
        final Person newcomer = saved("Newcomer");
        final Family theirs = new Family(null, new ArrayList<>(List.of(parent.getId(), member.getId())),
                new ArrayList<>(List.of(parent.getId())), parent.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(theirs));
        setFamily(parent, theirs);
        setFamily(member, theirs);
        Assert.assertTrue(removal.merge(member.getId(), newcomer.getId(), RemovalFixtures.answered(
                removal.mergeInventory(member.getId(), newcomer.getId()), Map.of(), null), "merge",
                actor(newcomer)).isOk());
        Assert.assertTrue(dao.getPerson(parent.getId(), Cached.NO).orElseThrow().getManagedUsers()
                .contains(newcomer.getId()), "the family's manager manages the member who took the place");
    }

    /**
     * A people admin who is not a site admin, nor the organization's admin, merges a privilege holder and trip
     * coordinator into their own record: neither the privileges nor the coordinator seat come with it; and an
     * organization's admin is out of their reach altogether, login or not (round 2 F1; 01f5edf9 review F10, F11).
     */
    @Test
    public void aScopedPeopleAdminTakesNoPrivilegesOrSeats() throws IOException {
        final Person admin = saved("Scoped");
        final Person ann = saved("Ann");
        final Person other = saved("OtherAdmin");
        final Organization org = savedOrg("Scoped org", null, other);
        join(admin, org);
        join(ann, org);
        join(other, org);
        TenancyFixtures.grantPeopleAdmin(org, admin);
        final String privilegeId = "paymentsAdmin" + org.getId().getValue();
        Assert.assertTrue(dao.savePrivilege(new Privilege(privilegeId, "Payments Admin",
                new ArrayList<>(List.of(ann.getId())))));
        final Trip led = savedTrip("Led by Ann", -40, -30, org, ann);
        led.addFacilitatorId(ann.getId());
        Assert.assertTrue(dao.saveTrip(led));
        final Trip next = savedTrip("Ann leads next", 30, 40, org, ann);
        next.addDirectorId(ann.getId());
        Assert.assertTrue(dao.saveTrip(next));
        final OrgCommands orgs = TenancyFixtures.orgsFor(admin);
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PersonRemovalCommands scoped = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);

        final PersonInventory inventory = scoped.mergeInventory(ann.getId(), admin.getId());
        Assert.assertNotNull(inventory);
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        Assert.assertEquals(inventory.finding("PRIVILEGES").getFate(), Fate.DELETE, "no choice to take them");
        Assert.assertFalse(inventory.finding("PRIVILEGES").isHasChoices());
        // Their lines say the coordinator seats stay behind, on a past trip and an upcoming one (F7).
        final String seatsStay = Text.get("feedback.personRemoval.coordinatorStays",
                PersonRemovalCommands.sheetName(admin, ann));
        Assert.assertEquals(inventory.finding("TRIPS_PAST").getWhy(), seatsStay);
        Assert.assertEquals(inventory.finding("TRIP:" + next.getId()).getWhy(), seatsStay);
        final MergePlan defaults = RemovalFixtures.answered(inventory, Map.of(), null);
        Assert.assertEquals(removal.mergeInventory(ann.getId(), admin.getId()).finding("TRIPS_PAST").getWhy(),
                Text.get("feedback.personRemoval.coordinatorPassesEither", PersonRemovalCommands.sheetName(admin, ann)),
                "a site admin passes the seats on, and the line says so");
        final Outcome outcome = scoped.merge(ann.getId(), admin.getId(), defaults, "merge", actor(admin));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertFalse(dao.getPrivilege(privilegeId, Cached.NO).map(row -> row.getPeople().contains(admin.getId()))
                .orElse(false), "the privilege did not come to the merging admin");
        Assert.assertFalse(dao.getTrip(led.getId(), Cached.NO).orElseThrow().getFacilitatorIds()
                .contains(admin.getId()), "nor the coordinator seat");
        Assert.assertFalse(dao.getTrip(next.getId(), Cached.NO).orElseThrow().getDirectorIds()
                .contains(admin.getId()), "on an upcoming trip either");
        Assert.assertTrue(dao.getTrip(led.getId(), Cached.NO).orElseThrow().getPeople().contains(admin.getId()),
                "the roster place, which carries no standing, did move");

        Assert.assertFalse(scoped.canRemove(other.getId()), "an organization's admin is not a people admin's");
        Assert.assertEquals(scoped.mergeInventory(other.getId(), admin.getId()).finding("REACH").getCheck(),
                Check.REACH);
        Assert.assertEquals(removal.mergeInventory(other.getId(), admin.getId())
                .finding("ORG_ADMIN:" + org.getId().getValue()).getFate(), Fate.MOVE, "a site admin passes it on");
    }

    /**
     * A per-person ledger id (a lodging bill) is re-filed under the keeper's id, so the biller finds it as the
     * keeper's own and does not bill the bed again (round 2, F2); a keeper already billed for the same stay, and in
     * it, keeps their own bill and the duplicate's is closed (7e883e22 review F4).
     */
    @Test
    public void aLodgingBillIsReFiledUnderTheKeepersOwnId() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Lodging bills", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Lodging trip", -40, -30, org, dup);
        final Reservation res = room(trip, dup);
        final Transaction bill = RemovalFixtures.lodgingBill(res, dup, org, -600f);
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(
                removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertTrue(dao.getTransaction(keeper.getId(), LodgingBiller.billTxId(res.getId(), keeper.getId()),
                Cached.NO).isPresent(), "the bill is the keeper's under the keeper's bill id");
        Assert.assertTrue(dao.getTransaction(keeper.getId(), bill.getTxId(), Cached.NO).isEmpty());

        final Person twice = saved("Twice");
        final Person again = saved("Again");
        join(twice, org);
        join(again, org);
        final Reservation both = room(savedTrip("Both billed", -40, -30, org, twice, again), twice, again);
        RemovalFixtures.lodgingBill(both, twice, org, -300f);
        RemovalFixtures.lodgingBill(both, again, org, -450f);
        final PersonInventory conflict = removal.mergeInventory(twice.getId(), again.getId());
        Assert.assertFalse(conflict.isBlocked(), "" + conflict.getBlockers());
        Assert.assertNotNull(conflict.finding(PersonRemovalCommands.BILLED_ONCE
                + LodgingBiller.billTxId(both.getId(), twice.getId())));
    }

    @Test
    public void aSharedChargeBothAreInRefusesTheMerge() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Shared charge", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final String groupId = UUID.randomUUID().toString();
        for (final Person member : List.of(dup, keeper, friend)) {
            final Transaction shared = new Transaction(groupId + "-" + member.getId().getValue(), member.getId(),
                    groupId, Transaction.Type.Shared, Transaction.TransactionType.Bill, LocalDateTime.now(), -300f,
                    "Bus", null, new ArrayList<>(List.of(dup.getId(), keeper.getId(), friend.getId())));
            shared.setOrgId(org.getId().getValue());
            Assert.assertTrue(dao.saveTransaction(shared));
        }
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("SHARED:" + groupId).getCheck(), Check.PAYMENT);
        Assert.assertTrue(inventory.isBlocked(), "two shares of one charge are staff's to settle first");
    }

    @Test
    public void thePageReadsThePostedChoices() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        dup.setNotes("Prefers aisle");
        Assert.assertTrue(dao.savePerson(dup));
        final Organization org = savedOrg("Page", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Page trip", 20, 30, org, dup);
        final Map<String, String> params = new HashMap<>();
        final PersonRemovalPage page = new PersonRemovalPage(() -> removal, () -> params);
        final String d = dup.getId().getValue();
        final String k = keeper.getId().getValue();
        params.put(PersonRemovalPage.CHOICE_PREFIX + "TRIP:" + trip.getId(), PersonRemovalCommands.DROP);
        params.put(PersonRemovalPage.VALUE_PREFIX + "notes", "D");

        final PersonInventory inventory = page.mergeOf(d, k);
        Assert.assertSame(page.mergeOf(d, k), inventory, "built once per request");
        final MergePlan plan = page.postedPlan(inventory);
        Assert.assertEquals(plan.choices().get("TRIP:" + trip.getId()), PersonRemovalCommands.DROP);
        Assert.assertTrue(plan.takeFields().contains("notes"));
        Assert.assertTrue(page.takesDuplicate("notes"));
        Assert.assertEquals(page.chosenCode(inventory.finding("TRIP:" + trip.getId())), PersonRemovalCommands.DROP);
        final List<PersonRemovalCommands.BalanceLine> balances = page.balances(d, k);
        Assert.assertSame(page.balances(d, k), balances, "both ledgers are read once per request");
        Assert.assertNotNull(page.removalOf(d));
        Assert.assertTrue(page.canRemove(d));
        Assert.assertNull(page.removalOf(" "));
        Assert.assertNull(page.mergeOf(d, null));
        Assert.assertTrue(page.balances(d, d).isEmpty());
        Assert.assertTrue(page.postedPlan(null).choices().isEmpty());
    }

    @Test
    public void staffSeatsSharedRowsChatsAndCreditsMove() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Seats", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip past = savedTrip("Led it", -40, -30, org, dup, friend);
        past.addDirectorId(dup.getId());
        past.addFacilitatorId(dup.getId());
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                past.getStartDate(), past.getStartDate().plusHours(2), new ArrayList<>(List.of(dup.getId())),
                new HashMap<>(Map.of(dup.getId(), "Vegetarian")));
        Assert.assertTrue(dao.saveTripEvent(dinner));
        past.setTripEvents(new ArrayList<>(List.of(dinner)));
        Assert.assertTrue(dao.saveTrip(past));
        final String groupId = UUID.randomUUID().toString();
        // Each member's row of a shared charge has its own id; the group id ties them (PaymentRecorder).
        for (final Person member : List.of(dup, friend)) {
            final Transaction shared = new Transaction(groupId + "-" + member.getId().getValue(), member.getId(),
                    groupId, Transaction.Type.Shared,
                    Transaction.TransactionType.Bill, LocalDateTime.now(), -100f, "Bus", null,
                    new ArrayList<>(List.of(dup.getId(), friend.getId())));
            shared.setOrgId(org.getId().getValue());
            Assert.assertTrue(dao.saveTransaction(shared));
        }
        final Trip guestTrip = savedTrip("Guest chat", -40, -30, org, friend);
        final ChatChannel guestChannel = chat.ensureChannel(guestTrip.getId(), actor(friend));
        Assert.assertTrue(dao.addGuestChatChannel(dup.getId(), guestChannel.getId()));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.guestJoining(guestChannel.getId(), dup.getId(),
                java.time.Instant.now(), "sel")));
        final ChatChannel.Id support = ChatChannel.Id.forSupport();
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(support, dup.getId(),
                java.time.Instant.now())));
        final ChatChannel tripChannel = chat.ensureChannel(past.getId(), actor(dup));
        final String photoKey = "chat/" + past.getId() + "/" + RandomData.genAlpha(8) + ".jpg";
        final ChatAttachment photo = new ChatAttachment("image", photoKey, "image/jpeg", 1234L, 1600, 900, null,
                null, null, null, null, 1, Boolean.FALSE);
        Assert.assertTrue(dao.saveChatMessage(new ChatMessage(null, tripChannel.getId(), dup.getId(), null,
                ChatMessage.MessageKind.TEXT, "look", null, List.of(photo), null, null, null, null, null, null,
                null), tripChannel, past).isPresent());
        ChatPhotos.getChatPhotos().recordAlbumRows(past.getId(), past.getTitle(), dup.getId(), "Dupe",
                List.of(photo), actor(dup));
        final Reservation booked = room(past, friend);
        booked.setCreatedBy(dup.getId());
        Assert.assertTrue(dao.saveReservation(booked));

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge",
                actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final Trip after = dao.getTrip(past.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(after.getDirectorIds().contains(keeper.getId()));
        Assert.assertTrue(after.getFacilitatorIds().contains(keeper.getId()));
        final TripEvent event = dao.getTripEvent(dinner.getId(), Cached.NO);
        Assert.assertTrue(event.getParticipants().contains(keeper.getId()));
        Assert.assertEquals(event.getPrivNotes().get(keeper.getId()), "Vegetarian");
        Assert.assertTrue(dao.getTransaction(friend.getId(), groupId + "-" + friend.getId().getValue(), Cached.NO)
                .orElseThrow().getGroupPeople().contains(keeper.getId()),
                "the friend's copy of the shared row names the keeper");
        Assert.assertTrue(dao.getTransactions(keeper.getId(), Cached.NO).stream()
                .anyMatch(tx -> groupId.equals(tx.getGroupId()) && tx.getGroupPeople().size() == 2
                        && !tx.getGroupPeople().contains(dup.getId())), "the keeper's share, split as before");
        Assert.assertTrue(dao.getGuestChatChannelIds(keeper.getId(), Cached.NO).contains(guestChannel.getId()));
        final ChatMembership guestRow =
                dao.getChatMembership(guestChannel.getId(), keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(guestRow.isGuest() && guestRow.isJoined(), "a guest's row stays a guest's: it is the grant");
        Assert.assertEquals(guestRow.getInvitedVia(), "sel");
        Assert.assertTrue(dao.getChatMembership(support, keeper.getId(), Cached.NO)
                .filter(ChatMembership::isJoined).isPresent(), "the support seat moved");
        Assert.assertTrue(removal.uploadsOf(dao.getPerson(keeper.getId(), Cached.NO).orElseThrow()).stream()
                .anyMatch(item -> photoKey.equals(item.getS3Key())), "the album photo is the keeper's");
        Assert.assertEquals(dao.getReservation(past.getId(), booked.getId(), Cached.NO).orElseThrow()
                .getCreatedBy(), keeper.getId());
    }

    /**
     * Since a read receipt gives a roster member a chat row ({@code ChatJoin.byReading}), nearly every duplicate
     * has one. Passed on floored at the merge, it hid everything earlier from the keeper once the chat's history
     * was limited; passed on for a trip whose place the merge dropped, it put someone who is not on that trip in
     * its {@code @all} and its digest (review of the durable cursor, 2026-12-26).
     */
    @Test
    public void aRowFromReadingPassesAsItWasAndOnlyWhereTheKeeperBelongs() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Readers", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip taken = savedTrip("Place taken", 30, 40, org, dup, friend);
        final Trip dropped = savedTrip("Place dropped", 50, 60, org, dup, friend);
        readBy(dup, taken, friend);
        final ChatMessage readOnTaken = readBy(dup, taken, friend);
        readBy(dup, dropped, friend);
        final ChatChannel takenChat = chat.getChannel(taken.getId());
        final ChatChannel droppedChat = chat.getChannel(dropped.getId());
        Assert.assertTrue(dao.getChatMembership(droppedChat.getId(), dup.getId(), Cached.NO).isPresent(),
                "test setup: reading wrote the duplicate's row");
        // The row keeps the cursor of an earlier read; the cache holds the newest, and the cache outranks the row.
        final ChatMembership dupRow = dao.getChatMembership(takenChat.getId(), dup.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(dao.saveChatMembership(dupRow.withLastRead(ChatMessage.Id.of(1L))));
        for (final Trip trip : List.of(taken, dropped)) {
            final List<Person.Id> before = dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople();
            Assert.assertTrue(before.contains(dup.getId()) && !before.contains(keeper.getId()),
                    "test setup: both places are the duplicate's alone before the merge");
        }

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()),
                        Map.of("TRIP:" + dropped.getId(), PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final ChatMembership kept = dao.getChatMembership(takenChat.getId(), keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(kept.isJoined());
        Assert.assertEquals(kept.getJoinedAt(), takenChat.getCreated(), "the duplicate's floor, never the merge");
        Assert.assertEquals(kept.getLastReadMessageId(), readOnTaken.getId(),
                "and how far they had read, by the cached cursor where it is newer than the row's");
        final List<Person.Id> takenRoster = dao.getTrip(taken.getId(), Cached.NO).orElseThrow().getPeople();
        Assert.assertTrue(takenRoster.contains(keeper.getId()) && !takenRoster.contains(dup.getId()),
                "a moved place: the keeper is on the roster and the duplicate is off it");
        Assert.assertFalse(dao.getTrip(dropped.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()),
                "test setup: the keeper did not take that place");
        Assert.assertTrue(dao.getChatMembership(droppedChat.getId(), keeper.getId(), Cached.NO).isEmpty(),
                "no row in the chat of a trip the keeper is not on");
    }

    private static final java.time.Instant REMOVED_AT = java.time.Instant.parse("2026-11-01T00:00:00Z");
    private static final java.time.Instant FIRST_JOIN = java.time.Instant.parse("2026-03-01T00:00:00Z");
    private static final ChatNotifyPref QUIET =
            ChatNotifyPref.defaults().withEmail(false, false).withPushMode(ChatNotifyPref.PushMode.OFF);
    private static final ChatAppearance BLUE = new ChatAppearance("#112233", null);

    /** A duplicate's row carrying everything a merge has to pass on: an invite, a mute, preferences and a look. */
    private ChatMembership dressed(final ChatMembership row, final java.time.Instant mutedUntil) {
        return row.withMute(mutedUntil, "moderator", "cool off").withNotify(QUIET).withAppearance(BLUE);
    }

    private void assertDressed(final ChatMembership row, final java.time.Instant mutedUntil, final String why) {
        Assert.assertTrue(row.isJoined(), why);
        Assert.assertEquals(row.getInvitedVia(), "sel", why + ": the invite that let them in");
        Assert.assertEquals(row.getMutedUntil(), mutedUntil, why + ": a moderator's mute stands");
        Assert.assertEquals(row.getMutedBy(), "moderator", why);
        Assert.assertEquals(row.getNotify(), QUIET, why + ": the digest and push they turned off stay off");
        Assert.assertEquals(row.getAppearance(), BLUE, why + ": their own look");
    }

    /**
     * The {@code person:} reverse index is not "guest": posting from off the roster and redeeming an invite as a
     * participant both write it beside a PLAIN row. A merge that read the index gave the keeper a guest-marked row
     * for each, floored at the merge and whatever became of the trip's place, and a guest row is what admits
     * someone who is not on the trip. And a JOINED row gets the digest and push whether or not its holder may open
     * the chat, so a plain row passes only where the keeper is on the trip (reviews of the merge fix, 2026-12-26).
     */
    @Test
    public void aPlainRowPassesAsItWasAndOnlyWhereTheKeeperIsOnTheTrip() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Linked", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip taken = savedTrip("Place taken", 30, 40, org, dup, friend);
        final Trip dropped = savedTrip("Place dropped", 50, 60, org, dup, friend);
        final Trip outside = savedTrip("Never on it", 70, 80, org, friend);
        final java.time.Instant mutedUntil = java.time.Instant.now().plusSeconds(3600);
        final Map<Trip, ChatChannel.Id> chats = new HashMap<>();
        for (final Trip trip : List.of(taken, dropped, outside)) {
            final ChatChannel.Id channel = chat.ensureChannel(trip.getId(), actor(friend)).getId();
            chats.put(trip, channel);
            Assert.assertTrue(dao.saveChatMembership(dressed(ChatMembership.joining(channel, dup.getId(), FIRST_JOIN)
                    .withProvenance(false, "sel"), mutedUntil)));
            Assert.assertTrue(dao.addGuestChatChannel(dup.getId(), channel));
        }

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()),
                        Map.of("TRIP:" + dropped.getId(), PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final List<ChatChannel.Id> keepersIndex = dao.getGuestChatChannelIds(keeper.getId(), Cached.NO);
        final ChatMembership row = dao.getChatMembership(chats.get(taken), keeper.getId(), Cached.NO).orElseThrow();
        assertDressed(row, mutedUntil, "a place the keeper took");
        Assert.assertFalse(row.isGuest(), "a plain row never becomes a grant");
        Assert.assertEquals(row.getJoinedAt(), FIRST_JOIN, "the duplicate's floor, never the merge");
        Assert.assertTrue(keepersIndex.contains(chats.get(taken)), "listed for the keeper as it was for the duplicate");
        Assert.assertTrue(dao.getChatMembership(chats.get(dropped), keeper.getId(), Cached.NO).isEmpty(),
                "a dropped place: no row, where the index used to make it a guest's");
        Assert.assertTrue(dao.getChatMembership(chats.get(outside), keeper.getId(), Cached.NO).isEmpty(),
                "a row held from off the roster: none, or the chat would be mailed to someone who cannot open it");
        Assert.assertFalse(keepersIndex.contains(chats.get(dropped)) || keepersIndex.contains(chats.get(outside)),
                "and neither is in the keeper's own chat list");
    }

    /**
     * A guest-marked row is what admits someone who is not on the trip, so it passes as a guest's only to a keeper
     * who is not on the trip either, from a duplicate who had no place there: never where the merge dropped the
     * duplicate's place, and as a plain row where the keeper is on the trip in their own right.
     */
    @Test
    public void aGuestsRowPassesByWhereTheKeeperStands() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Guests", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip guestOnly = savedTrip("Guest only", 30, 40, org, friend);
        final Trip laterRostered = savedTrip("Guest, then rostered", 50, 60, org, dup, friend);
        final Trip keepersOwn = savedTrip("The keeper's own", 70, 80, org, keeper, friend);
        final java.time.Instant mutedUntil = java.time.Instant.now().plusSeconds(3600);
        final Map<Trip, ChatChannel> chats = new HashMap<>();
        for (final Trip trip : List.of(guestOnly, laterRostered, keepersOwn)) {
            final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(friend));
            chats.put(trip, channel);
            Assert.assertTrue(dao.saveChatMembership(dressed(
                    ChatMembership.guestJoining(channel.getId(), dup.getId(), FIRST_JOIN, "sel"), mutedUntil)));
            Assert.assertTrue(dao.addGuestChatChannel(dup.getId(), channel.getId()));
        }
        final ChatMessage.Id read = ChatMessage.Id.of(1_780_000_000_000L);
        Assert.assertTrue(dao.saveChatCursor(chats.get(guestOnly).getId(), dup.getId(), read, null));

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()),
                        Map.of("TRIP:" + laterRostered.getId(), PersonRemovalCommands.DROP), null), "merge",
                actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final ChatMembership guest =
                dao.getChatMembership(chats.get(guestOnly).getId(), keeper.getId(), Cached.NO).orElseThrow();
        assertDressed(guest, mutedUntil, "a guest with no place on the trip");
        Assert.assertTrue(guest.isGuest(), "stays a guest's: the row is the grant");
        Assert.assertEquals(guest.getJoinedAt(), FIRST_JOIN, "from the day they were let in, never the merge");
        Assert.assertEquals(guest.getLastReadMessageId(), read, "and how far they had read");
        Assert.assertTrue(dao.getChatMembership(chats.get(laterRostered).getId(), keeper.getId(), Cached.NO)
                .isEmpty(), "a guest who was later given a place, and the place dropped: nothing admits the keeper");
        final ChatMembership own =
                dao.getChatMembership(chats.get(keepersOwn).getId(), keeper.getId(), Cached.NO).orElseThrow();
        assertDressed(own, mutedUntil, "the keeper is on the trip");
        Assert.assertFalse(own.isGuest(), "a link must not become a grant that outlives the keeper's own place");
        Assert.assertEquals(own.getJoinedAt(), chats.get(keepersOwn).getCreated(),
                "floored where a member's row is, not at the day the duplicate clicked the link");
    }

    /**
     * A guest's row admits its holder to a chat of the TRIP's organization, and a guest need not sign in (a family
     * manager redeems a link while acting for a member), so reach over the duplicate says nothing about that
     * organization. A chat of an organization out of the caller's reach withholds the chats' line, which refuses
     * the whole merge, so a guest row is never passed on there: here by a People Admin of the duplicate's own
     * organization, with one guest chat in it and one in another.
     */
    @Test
    public void aGuestChatOfAnOrganizationOutOfReachRefusesTheMerge() throws IOException {
        final Person clerk = TenancyFixtures.savedPerson("GuestClerk");
        final Person keeper = TenancyFixtures.savedPerson("GuestKeeper");
        final Person dup = TenancyFixtures.savedPerson("GuestDupe");
        final Person host = TenancyFixtures.savedPerson("GuestHost");
        final Organization ours = TenancyFixtures.org("Guest ours", clerk, keeper, dup, host);
        final Organization theirs = TenancyFixtures.org("Guest theirs", host);
        TenancyFixtures.grantPeopleAdmin(ours, clerk);
        final Trip ourTrip = TenancyFixtures.tripOwnedBy(ours, host);
        final Trip theirTrip = TenancyFixtures.tripOwnedBy(theirs, host);
        final Map<Trip, ChatChannel> chats = new HashMap<>();
        for (final Trip trip : List.of(ourTrip, theirTrip)) {
            final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(host));
            chats.put(trip, channel);
            Assert.assertTrue(dao.saveChatMembership(
                    ChatMembership.guestJoining(channel.getId(), dup.getId(), FIRST_JOIN, "sel")));
            Assert.assertTrue(dao.addGuestChatChannel(dup.getId(), channel.getId()));
        }
        final OrgCommands orgs = TenancyFixtures.orgsFor(clerk);
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PersonRemovalCommands scoped = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
        Assert.assertTrue(scoped.callerReachesOrg(ours.getId().getValue()), "test setup");
        Assert.assertFalse(scoped.callerReachesOrg(theirs.getId().getValue()), "test setup");

        final PersonInventory withheld = scoped.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(withheld.getBlockers().stream().map(PersonInventory.Finding::getKey).toList(),
                List.of("CHAT_MEMBERSHIPS"), "the chats' line alone refuses");
        Assert.assertEquals(withheld.finding("CHAT_MEMBERSHIPS").getCheck(), Check.REACH);
        Assert.assertFalse(scoped.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(withheld, Map.of(), null), "merge", actor(clerk)).isOk());
        for (final ChatChannel channel : chats.values()) {
            Assert.assertTrue(dao.getChatMembership(channel.getId(), keeper.getId(), Cached.NO).isEmpty(),
                    "the refused merge admitted the keeper to no chat");
        }
        Assert.assertTrue(dao.getGuestChatChannelIds(keeper.getId(), Cached.NO).isEmpty());
    }

    /**
     * A chat with no organization (here one whose trip is gone) is only counted on the sheet, so the merge itself
     * asks: its guest row passes for a site admin and for nobody else, who would otherwise admit the keeper to a
     * chat of no organization they administer.
     */
    @Test
    public void aGuestsRowInAChatOfNoOrganizationPassesForASiteAdminOnly() throws IOException {
        final Person clerk = TenancyFixtures.savedPerson("OrphanClerk");
        final Organization ours = TenancyFixtures.org("Orphan chat org", clerk);
        TenancyFixtures.grantPeopleAdmin(ours, clerk);
        final OrgCommands orgs = TenancyFixtures.orgsFor(clerk);
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PersonRemovalCommands scoped = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
        for (final PersonRemovalCommands caller : List.of(scoped, removal)) {
            final Person keeper = TenancyFixtures.savedPerson("OrphanKeeper");
            final Person dup = TenancyFixtures.savedPerson("OrphanDupe");
            TenancyFixtures.addMember(ours, keeper);
            TenancyFixtures.addMember(ours, dup);
            final ChatChannel.Id orphan = ChatChannel.Id.forTrip(java.util.UUID.randomUUID().toString());
            Assert.assertTrue(dao.saveChatMembership(
                    ChatMembership.guestJoining(orphan, dup.getId(), FIRST_JOIN, "sel")));
            Assert.assertTrue(dao.addGuestChatChannel(dup.getId(), orphan));

            final PersonInventory inventory = caller.mergeInventory(dup.getId(), keeper.getId());
            Assert.assertFalse(inventory.isBlocked(), "only counted: " + inventory.getBlockers());
            final Outcome outcome = caller.merge(dup.getId(), keeper.getId(),
                    RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(clerk));
            Assert.assertTrue(outcome.isOk(), outcome.getMessage());
            Assert.assertEquals(dao.getChatMembership(orphan, keeper.getId(), Cached.NO).isPresent(),
                    caller == removal, "the guest row passes for the site admin alone");
            Assert.assertEquals(dao.getGuestChatChannelIds(keeper.getId(), Cached.NO).contains(orphan),
                    caller == removal);
        }
    }

    /**
     * A keeper who takes part in a trip's chat in their own right gets the duplicate's row though neither has a
     * place on the trip: without it they would open a limited-history chat to an empty thread (no row, nothing
     * visible) and a moderator's mute of the duplicate would end with the merge.
     */
    @Test
    public void aKeeperWithTheirOwnStandingGetsTheRowFromOffTheRoster() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person traveler = saved("Traveler");
        final Organization org = savedOrg("Standing", null, null);
        join(keeper, org);
        join(dup, org);
        join(traveler, org);
        final Family family = new Family(null, new ArrayList<>(List.of(dup.getId(), traveler.getId())),
                new ArrayList<>(List.of(traveler.getId())), traveler.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(dup, family);
        setFamily(traveler, family);
        final Trip familyTrip = savedTrip("Family on it", 30, 40, org, traveler);
        final Trip viewed = savedTrip("Viewer of it", 50, 60, org);
        final Trip guestOfFamily = savedTrip("Guest, family on it", 70, 80, org, traveler);
        final Trip dupsOwn = savedTrip("Only the duplicate's place", 90, 100, org, dup);
        Assert.assertTrue(dao.savePrivilege(new Privilege(Privilege.idFor(PrivilegeCommands.TRIP_VIEW, viewed.getId()),
                "test", new ArrayList<>(List.of(dup.getId())))));
        final java.time.Instant mutedUntil = java.time.Instant.now().plusSeconds(3600);
        final Map<Trip, ChatChannel> chats = new HashMap<>();
        for (final Trip trip : List.of(familyTrip, viewed, guestOfFamily, dupsOwn)) {
            final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(traveler));
            chats.put(trip, channel);
            final ChatMembership row = trip == guestOfFamily
                    ? ChatMembership.guestJoining(channel.getId(), dup.getId(), FIRST_JOIN, "sel")
                    : ChatMembership.joining(channel.getId(), dup.getId(), FIRST_JOIN).withProvenance(false, "sel");
            Assert.assertTrue(dao.saveChatMembership(dressed(row, mutedUntil)));
            Assert.assertTrue(dao.addGuestChatChannel(dup.getId(), channel.getId()));
        }

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("PRIVILEGES").getDefaultChoice(), PersonRemovalCommands.MOVE,
                "test setup: a site admin's merge gives the privileges to the keeper");
        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory,
                Map.of("TRIP:" + dupsOwn.getId(), PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertEquals(dao.getPerson(keeper.getId(), Cached.NO).orElseThrow().getFamilyId(), family.getId(),
                "test setup: the keeper took the duplicate's place in the family");

        for (final Trip trip : List.of(familyTrip, viewed)) {
            final ChatMembership row =
                    dao.getChatMembership(chats.get(trip).getId(), keeper.getId(), Cached.NO).orElseThrow();
            assertDressed(row, mutedUntil, trip.getTitle());
            Assert.assertFalse(row.isGuest(), trip.getTitle());
            Assert.assertEquals(row.getJoinedAt(), FIRST_JOIN, trip.getTitle() + ": the duplicate's floor");
        }
        final ChatMembership once = dao.getChatMembership(chats.get(guestOfFamily).getId(), keeper.getId(), Cached.NO)
                .orElseThrow();
        assertDressed(once, mutedUntil, "a guest's row, the keeper with family on the trip");
        Assert.assertFalse(once.isGuest(), "family standing: the link must not become a grant that outlives it");
        Assert.assertEquals(once.getJoinedAt(), chats.get(guestOfFamily).getCreated());
        Assert.assertTrue(dao.getChatMembership(chats.get(dupsOwn).getId(), keeper.getId(), Cached.NO).isEmpty(),
                "the duplicate's own dropped place is not family on the trip: they are leaving it");
    }

    /** The same duplicate with the privileges dropped: nothing came to the keeper, so neither does the row. */
    @Test
    public void aRowHeldByAPrivilegeDoesNotPassWhenThePrivilegeIsDropped() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Dropped view", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip viewed = savedTrip("Viewer of it", 50, 60, org, friend);
        Assert.assertTrue(dao.savePrivilege(new Privilege(Privilege.idFor(PrivilegeCommands.TRIP_VIEW, viewed.getId()),
                "test", new ArrayList<>(List.of(dup.getId())))));
        final ChatChannel channel = chat.ensureChannel(viewed.getId(), actor(friend));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(channel.getId(), dup.getId(), FIRST_JOIN)));

        // Signed in as a site admin, for whom isTripMember says yes about ANYBODY: the keeper's own standing is
        // what is asked, and nothing came to them.
        RemovalFixtures.asSignedInAdmin(() -> mergeDroppingPrivileges(dup, keeper));

        Assert.assertTrue(dao.getChatMembership(channel.getId(), keeper.getId(), Cached.NO).isEmpty(),
                "no standing came to the keeper, though a signed-in site admin ran the merge");
    }

    private void mergeDroppingPrivileges(final Person dup, final Person keeper) throws IOException {
        Assert.assertTrue(PersonCommands.getPersonCommands().hasRole("admin"), "test setup: the session role");
        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()),
                        Map.of("PRIVILEGES", PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
    }

    /**
     * No row means JOINED for anyone with standing on the trip, so a removal left behind with the duplicate ended
     * with the merge: the keeper took the roster place and the person a moderator had removed was back in the
     * chat. It passes as a removal, whatever the chats' choice is (here there is none: the duplicate has joined
     * no chat, so the sheet has no such line).
     */
    @Test
    public void aModeratorsRemovalPassesToTheKeeper() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Removed", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip trip = savedTrip("Removed from its chat", 30, 40, org, dup, friend);
        final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(friend));
        final java.time.Instant removedAt = java.time.Instant.parse("2026-11-01T00:00:00Z");
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(channel.getId(), dup.getId(), FIRST_JOIN)
                .withRemoved(removedAt, "spam", "moderator")));
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertNull(inventory.finding("CHAT_MEMBERSHIPS"), "test setup: no chat they are still in");

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        Assert.assertTrue(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()),
                "test setup: the keeper took the place, which alone would let them into the chat");
        final ChatMembership row = dao.getChatMembership(channel.getId(), keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(row.getState(), ChatMembership.MemberState.REMOVED, "the removal stands");
        Assert.assertEquals(row.getLeftAt(), removedAt);
        Assert.assertEquals(row.getLeftReason(), "spam");
        Assert.assertEquals(row.getRemovedBy(), "moderator", "the add-back warning names who and why");
        Assert.assertFalse(row.isGuest());
        Assert.assertNotNull(chat.readDenial(channel, keeper.getId()), "and the chat refuses them");
    }

    /** The trip's chat, with the duplicate in it as a guest who was muted and then removed at {@link #REMOVED_AT}. */
    private ChatChannel chatAGuestWasRemovedFrom(final Trip trip, final Person dup, final Person friend,
            final java.time.Instant mutedUntil) throws IOException {
        final ChatChannel channel = chat.ensureChannel(trip.getId(), actor(friend));
        Assert.assertTrue(dao.saveChatMembership(dressed(
                ChatMembership.guestJoining(channel.getId(), dup.getId(), FIRST_JOIN, "sel"), mutedUntil)
                .withRemoved(REMOVED_AT, "spam", "moderator")));
        return channel;
    }

    /**
     * The removal passes with the WHOLE row, because an administrator's add-back only flips the state
     * ({@code ChatCommands.addMember} is {@code withRejoined} on the row it finds): a guest added back without
     * the guest mark holds a JOINED row that mails them a chat they cannot open.
     */
    @Test
    public void aRemovedGuestIsStillAGuestWhenAddedBack() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Removed guest", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip trip = savedTrip("A guest, removed", 30, 40, org, friend);
        final java.time.Instant mutedUntil = java.time.Instant.now().plusSeconds(3600);
        final ChatChannel channel = chatAGuestWasRemovedFrom(trip, dup, friend, mutedUntil);
        Assert.assertTrue(dao.addGuestChatChannel(dup.getId(), channel.getId()));

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null),
                "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        final ChatMembership row = dao.getChatMembership(channel.getId(), keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(row.getState(), ChatMembership.MemberState.REMOVED);
        Assert.assertEquals(row.getLeftAt(), REMOVED_AT);
        Assert.assertTrue(row.isGuest(), "the mark that will let them back in");
        Assert.assertEquals(row.getJoinedAt(), FIRST_JOIN);
        Assert.assertNotNull(chat.readDenial(channel, keeper.getId()), "removed: the mark opens nothing yet");
        Assert.assertTrue(dao.getGuestChatChannelIds(keeper.getId(), Cached.NO).contains(channel.getId()),
                "and the chat is in their own list once they are back");

        // What the administrator's add-back does to the row it finds.
        final ChatMembership back = row.withRejoined(java.time.Instant.now(), "admin");
        Assert.assertTrue(dao.saveChatMembership(back));
        assertDressed(back, mutedUntil, "added back");
        Assert.assertNull(chat.readDenial(channel, keeper.getId()), "added back, a guest reads the chat again");
    }

    /**
     * Where a joined row would not have passed at all (the place stayed with the duplicate, and nothing else of
     * theirs on the trip came to the keeper), the removal still does, as a PLAIN row: a guest mark is what admits
     * someone with no standing, and the duplicate's was beside a roster place that the keeper did not take.
     */
    @Test
    public void aRemovalPassesPlainWhereAJoinedRowWouldNotPassAtAll() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Removed, no standing", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip trip = savedTrip("Place dropped", 30, 40, org, dup, friend);
        final java.time.Instant mutedUntil = java.time.Instant.now().plusSeconds(3600);
        final ChatChannel channel = chatAGuestWasRemovedFrom(trip, dup, friend, mutedUntil);

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(removal.mergeInventory(dup.getId(), keeper.getId()),
                        Map.of("TRIP:" + trip.getId(), PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        Assert.assertFalse(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()),
                "test setup: the place was dropped, so the keeper has no standing on the trip");
        final ChatMembership row = dao.getChatMembership(channel.getId(), keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(row.getState(), ChatMembership.MemberState.REMOVED);
        Assert.assertEquals(row.getLeftAt(), REMOVED_AT);
        Assert.assertFalse(row.isGuest(), "added back, they must not be let in by a mark that went with a place");
        Assert.assertEquals(row.getJoinedAt(), FIRST_JOIN);
        assertDressed(row.withRejoined(java.time.Instant.now(), "admin"), mutedUntil, "added back");
    }

    /**
     * A removal is not a membership the chats' choice can drop, and it keeps the mute that was running: added
     * back, the duplicate would still have been muted, so the keeper is.
     */
    @Test
    public void aRemovalPassesWithItsMuteThoughTheChatsAreDropped() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person friend = saved("Friend");
        final Organization org = savedOrg("Removed, muted", null, null);
        join(keeper, org);
        join(dup, org);
        join(friend, org);
        final Trip removedFrom = savedTrip("Removed and muted", 30, 40, org, dup, friend);
        final Trip stillIn = savedTrip("Still in its chat", 50, 60, org, dup, friend);
        final ChatChannel channel = chat.ensureChannel(removedFrom.getId(), actor(friend));
        final ChatChannel other = chat.ensureChannel(stillIn.getId(), actor(friend));
        final java.time.Instant mutedUntil = java.time.Instant.now().plusSeconds(3600);
        Assert.assertTrue(dao.saveChatMembership(dressed(
                ChatMembership.joining(channel.getId(), dup.getId(), FIRST_JOIN).withProvenance(false, "sel"),
                mutedUntil).withRemoved(java.time.Instant.now(), "spam", "moderator")));
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(other.getId(), dup.getId(), FIRST_JOIN)));
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertNotNull(inventory.finding("CHAT_MEMBERSHIPS"), "test setup: there is a choice to answer");

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory,
                Map.of("CHAT_MEMBERSHIPS", PersonRemovalCommands.DROP), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        Assert.assertTrue(dao.getChatMembership(other.getId(), keeper.getId(), Cached.NO).isEmpty(),
                "test setup: dropped, so no membership passed");
        final ChatMembership row = dao.getChatMembership(channel.getId(), keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(row.getState(), ChatMembership.MemberState.REMOVED, "the removal passed all the same");
        Assert.assertFalse(row.isGuest());
        assertDressed(row.withRejoined(java.time.Instant.now(), "admin"), mutedUntil, "added back");
    }

    /** Someone else posts in the trip's chat and the reader marks it read, which is what writes the reader's row. */
    private ChatMessage readBy(final Person reader, final Trip trip, final Person author) {
        final ChatCommands.SendResult sent =
                chat.send(trip.getId(), author.getId(), "read this", null, null, actor(author));
        Assert.assertTrue(sent.isOk(), "test setup: send");
        Assert.assertTrue(chat.markRead(trip.getId(), reader.getId(), sent.getMessageObj().getId()));
        return sent.getMessageObj();
    }

    @Test
    public void thePageCommandsRemoveMergeAndPromote() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person gone = saved("Gone");
        final Person kid = saved("Kid");
        final Family family = new Family(null, new ArrayList<>(List.of(gone.getId(), kid.getId())),
                new ArrayList<>(List.of(gone.getId())), gone.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(gone, family);
        final Map<String, String> params = new HashMap<>();
        final PersonRemovalPage page = new PersonRemovalPage(() -> removal, () -> params);

        params.put("removeId", gone.getId().getValue());
        params.put("removeChallenge", "delete");
        Assert.assertNull(page.remove(), "the sole manager refuses");
        params.put("newManagerId", kid.getId().getValue());
        page.makeManager();
        params.put("newManagerId", "nobody");
        page.makeManager();
        Assert.assertNotNull(page.remove(), "removed after the fix");
        Assert.assertTrue(dao.getPerson(gone.getId(), Cached.NO).isEmpty());

        params.put("mergeDuplicateId", dup.getId().getValue());
        params.put("mergeKeeperId", "no-such-person");
        Assert.assertNull(page.merge());
        params.put("mergeKeeperId", keeper.getId().getValue());
        params.put("mergeChallenge", "merge");
        Assert.assertTrue(page.merge().contains(keeper.getId().getValue()));
        Assert.assertTrue(dao.getPerson(dup.getId(), Cached.NO).isEmpty());
    }

    @Test
    public void smallValuesSayWhatTheyAre() {
        Assert.assertEquals(new PersonRemovalCommands.BalanceLine("Org", -1000L, 2500L, true).getAfterText(), "$15.00");
        Assert.assertEquals(new PersonRemovalCommands.BalanceLine("Org", -1000L, 2500L, true).getState(), "credit");
        Assert.assertEquals(new PersonRemovalCommands.BalanceLine("Org", 0L, 0L, true).getState(), "settled");
        for (final PersonInventory.Group group : PersonInventory.Group.values()) {
            Assert.assertFalse(group.getLabel().contains("???"), group.name());
        }
        final PersonInventory.Finding fixed = new PersonInventory.Finding("K", PersonInventory.Group.TRIPS, 1, "L",
                null, Fate.DELETE, null, null, null, null, List.of(), null, false, List.of());
        Assert.assertNull(fixed.choice("move"));
        Assert.assertFalse(fixed.isHasChoices());
        final PersonInventory.Finding open = new PersonInventory.Finding("K", PersonInventory.Group.TRIPS, 1, "L",
                null, Fate.MOVE, null, null, null, null, List.of(
                        new PersonInventory.Choice("move", "M", null, Fate.MOVE),
                        new PersonInventory.Choice("drop", "D", null, Fate.DELETE)), "drop", false, List.of());
        Assert.assertEquals(open.choice("unknown").getCode(), "drop", "a code it never offered is its default");
    }

    // ------------------------------------------------------------------ helpers

}
