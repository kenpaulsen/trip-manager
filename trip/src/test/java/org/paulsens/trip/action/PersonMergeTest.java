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
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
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
        Assert.assertEquals(page.takenLabels(d, k).size(), 1);
        Assert.assertEquals(page.takenText(d, k), page.takenLabels(d, k).get(0), "one label is the phrase itself");
        Assert.assertEquals(page.takenText(d, d), "");
        Assert.assertTrue(page.reviewGroups(d, k).stream().anyMatch(group -> group.getFate() == Fate.DELETE));
        Assert.assertNotNull(page.balances(d, k));
        Assert.assertNotNull(page.removalOf(d));
        Assert.assertTrue(page.canRemove(d));
        Assert.assertNull(page.removalOf(" "));
        Assert.assertNull(page.mergeOf(d, null));
        Assert.assertTrue(page.reviewGroups(d, d).isEmpty());
        Assert.assertTrue(page.balances(d, d).isEmpty());
        Assert.assertTrue(page.takenLabels(d, d).isEmpty());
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
        Assert.assertTrue(dao.getChatMembership(support, keeper.getId(), Cached.NO)
                .filter(ChatMembership::isJoined).isPresent(), "the support seat moved");
        Assert.assertTrue(removal.uploadsOf(dao.getPerson(keeper.getId(), Cached.NO).orElseThrow()).stream()
                .anyMatch(item -> photoKey.equals(item.getS3Key())), "the album photo is the keeper's");
        Assert.assertEquals(dao.getReservation(past.getId(), booked.getId(), Cached.NO).orElseThrow()
                .getCreatedBy(), keeper.getId());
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
        Assert.assertEquals(new PersonRemovalCommands.BalanceLine("Org", -1000L, 2500L).getAfterText(), "$15.00");
        Assert.assertEquals(new PersonRemovalCommands.BalanceLine("Org", -1000L, 2500L).getState(), "credit");
        Assert.assertEquals(new PersonRemovalCommands.BalanceLine("Org", 0L, 0L).getState(), "settled");
        for (final PersonInventory.Group group : PersonInventory.Group.values()) {
            Assert.assertFalse(group.getLabel().contains("???"), group.name());
        }
        final PersonInventory.Finding fixed = new PersonInventory.Finding("K", PersonInventory.Group.TRIPS, 1, "L",
                null, Fate.DELETE, null, null, null, null, List.of(), null, false, List.of());
        Assert.assertNull(fixed.choice("move"));
        Assert.assertFalse(fixed.isHasChoices());
    }

    // ------------------------------------------------------------------ helpers

}
