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
        Assert.assertTrue(shared.getNote().endsWith("Pending · On the roster"), shared.getNote());
        Assert.assertEquals(shared.getKeeperNote(),
                name() + " is on this trip too: Confirmed. That registration stays as it is.");
        final Item theirs = item(past, "Only trip");
        Assert.assertFalse(theirs.isBoth());
        Assert.assertTrue(theirs.getNote().endsWith(
                "On the roster · Spiritual Director · Trip coordinator · 1 event sign-up"), theirs.getNote());
        Assert.assertEquals(theirs.getKeeperNote(), name() + " is not on this trip.");
    }

    @Test
    public void anUpcomingTripLeavesTheKeepersRegistrationToTheChoice() throws IOException {
        final Trip trip = savedTrip("Coming trip", 30, 40, org, dup, keeper);
        final Item item = item(asSiteAdmin().finding("TRIP:" + trip.getId()), "Coming trip");
        Assert.assertEquals(item.getKeeperNote(), name() + " is on this trip too: On the roster.");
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
        Assert.assertEquals(freed.getFate(), PersonInventory.Fate.DELETE, "Review does not list it as moving");
        Assert.assertEquals(freed.getWhy(), name() + " already has a bed on those nights.");
        Assert.assertEquals(rooms.getItems().size(), rooms.getCount());
        Assert.assertEquals(item(rooms, "Shared room").getKeeperNote(), name() + " is in this room too.");
        Assert.assertEquals(item(rooms, "Free bed").getKeeperNote(), name() + " has no bed on these nights.");
        Assert.assertTrue(item(freed, "Two rooms").getKeeperNote().endsWith("so this one is freed."));
    }

    @Test
    public void anOrganizationSaysWhetherTheKeeperJoins() throws IOException {
        final Organization other = savedOrg("Joined org", null, null);
        join(dup, other);
        final Finding orgs = asSiteAdmin().finding("ORG_MEMBERSHIPS");
        Assert.assertEquals(orgs.getItems().size(), orgs.getCount());
        Assert.assertEquals(item(orgs, org.getName()).getKeeperNote(), name() + " is already a member.");
        Assert.assertTrue(item(orgs, org.getName()).isBoth());
        Assert.assertEquals(item(orgs, other.getName()).getKeeperNote(), name() + " is not a member yet, and joins.");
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
            Assert.assertNull(row.getKeeperNote());
        }
        Assert.assertNotNull(item(rows, "Payment of $7.00"), "a row with no category is named by its amount");
        Assert.assertTrue(item(inventory.finding("STORE_ORDERS"), "Store order A-17").getNote()
                .startsWith("$12.50 · "));
    }

    @Test
    public void aChatIsCountedOnceAndNeverQuoted() throws IOException {
        final Trip joined = savedTrip("Joined chat", -40, -30, org, dup, keeper);
        final Trip left = savedTrip("Left chat", -40, -30, org, dup, keeper);
        final Trip fresh = savedTrip("Fresh chat", -40, -30, org, dup);
        for (final Trip trip : List.of(joined, left, fresh)) {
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
        Assert.assertEquals(chats.getCount(), 5, "a guest's chat has two rows and is one chat");
        Assert.assertEquals(chats.getItems().size(), chats.getCount());
        Assert.assertTrue(item(chats, "Joined chat").isBoth());
        Assert.assertTrue(item(chats, "Left chat").getKeeperNote().contains("is not added back"));
        Assert.assertEquals(item(chats, "Fresh chat").getKeeperNote(), name() + " is not in this chat yet.");
        Assert.assertNotNull(item(chats, "Support"));
        Assert.assertEquals(item(chats, "(unknown trip)").getKeeperNote(), "This record is no longer in this chat, so "
                + name() + " is not added.", "a guest row outlives leaving the chat");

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
        Assert.assertEquals(item(waivers, "Release").getKeeperNote(), name() + " has signed this one too.");
        Assert.assertEquals(item(waivers, "Medical form").getKeeperNote(), name() + " has not signed this one.");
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
        Assert.assertTrue(item(found, name()).isBoth());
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
        Assert.assertEquals(byScope.get("Managed trip").getKeeperNote(), name() + " already has this one.");
        Assert.assertEquals(byScope.get(org.getName()).getKeeperNote(), name() + " does not have this one.");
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
        Assert.assertEquals(item(data, "To-do progress: 1").getKeeperNote(),
                name() + " already has 1 of these, and keeps their own.");
        Assert.assertNull(item(data, "Private notes and other saved details: 1").getKeeperNote());
        Assert.assertNotNull(item(data, "App notification phones and choices"));
        Assert.assertNotNull(item(data, "The people this person blocks"));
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
        Assert.assertFalse(inventory.toString().contains("130"), "an amount: " + inventory);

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
    }

    /** A plain removal lists counts only, and Review keeps the items of a merge. */
    @Test
    public void onlyAMergeHasItemsAndReviewKeepsThem() throws IOException {
        savedTrip("Kept trip", -40, -30, org, dup);
        final PersonRemovalCommands removal = commands(TenancyFixtures.asSiteAdmin());
        for (final Finding each : removal.inventory(dup.getId()).getFindings()) {
            Assert.assertEquals(each.getItems(), List.of(), each.getKey());
        }
        final PersonInventory merge = removal.mergeInventory(dup.getId(), keeper.getId());
        final Optional<Finding> review = removal.chosen(merge, RemovalFixtures.answered(merge, Map.of(), null))
                .stream().filter(each -> "TRIPS_PAST".equals(each.getKey())).findFirst();
        Assert.assertEquals(review.orElseThrow().getItems(), merge.finding("TRIPS_PAST").getItems());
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
