package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.action.PersonInventory.Check;
import org.paulsens.trip.action.PersonInventory.Fate;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonRemovalCommands.Outcome;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.CompositeKey;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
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
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.pay.LodgingBiller;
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
 * The merge rules the reviews of 2026-12-20 asked for: the choices besides the defaults, a stay the keeper already
 * has, a manager seat that needs an address, a merge run again after a stop, the refusals' links and labels, and
 * your own record.
 */
public class PersonMergeRulesTest {

    private DAO dao;
    private ChatCommands chat;
    private PhotoChatCommands photoChat;
    private PersonRemovalCommands removal;

    @BeforeMethod
    public void setUp() {
        dao = DAO.getInstance();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        removal = over(dao);
    }

    /** A saved album photo of the trip, uploaded by the owner; its key. */
    private String albumPhoto(final Trip trip, final Person owner) throws IOException {
        final String key = "chat/" + trip.getId() + "/" + RandomData.genAlpha(8) + ".jpg";
        Assert.assertTrue(dao.saveMedia(new MediaItem(RandomData.genAlpha(12), key, "Photo", null, "image/jpeg", 1L,
                ChatPhotos.slotFor(trip.getId()), 0, LocalDateTime.now(), owner.getId().getValue(), null, null)));
        return key;
    }

    /** The person's comment on that photo, through the real comment path. */
    private ChatCommands.SendResult commentOn(final String key, final Person author) {
        final ChatCommands.SendResult comment = photoChat.comment(key, author.getId(), "Lovely", null,
                new Caller(author.getId(), false, actor(author), new PrivilegeCommands()));
        Assert.assertTrue(comment.isOk(), comment.getMessage());
        return comment;
    }

    /** Merges with the defaults, then the comment on that photo is the keeper's. */
    private void mergeAndExpectTheKeepersComment(final PersonInventory inventory, final Person dup,
            final Person keeper, final String key, final ChatCommands.SendResult comment) throws IOException {
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory, Map.of(),
                null), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getChatMessage(ChatChannel.Id.forPhoto(key), comment.getMessageObj().getId(),
                Cached.NO).orElseThrow().getAuthorId(), keeper.getId(), "the comment is the keeper's");
    }

    /** The merge as a site admin, against this store. */
    private PersonRemovalCommands over(final DAO store) {
        final OrgCommands orgs = TenancyFixtures.asSiteAdmin();
        return new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance) {
            @Override
            protected DAO dao() {
                return store;
            }
        };
    }

    /**
     * A canceled or never finished registration is stored as NOT_REGISTERED, and is no registration: the
     * duplicate's real one takes its place, on an ended trip and on an upcoming one, instead of going away with them.
     */
    @Test
    public void aRegistrationReplacesTheOneTheKeeperCanceled() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Canceled org", null, null);
        join(keeper, org);
        join(dup, org);
        final List<Trip> trips = List.of(savedTrip("Ended", -40, -30, org, dup),
                savedTrip("Coming", 30, 40, org, dup));
        for (final Trip trip : trips) {
            Assert.assertTrue(dao.saveRegistration(new Registration(trip.getId(), keeper.getId(),
                    LocalDateTime.now(), Registration.Status.NOT_REGISTERED, Map.of("meal", "none"))));
            Assert.assertTrue(dao.saveRegistration(new Registration(trip.getId(), dup.getId(),
                    LocalDateTime.now(), Registration.Status.CONFIRMED, Map.of("meal", "fish"))));
        }
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(
                removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge", actor(keeper)).isOk());
        for (final Trip trip : trips) {
            final Registration kept = dao.getRegistration(trip.getId(), keeper.getId(), Cached.NO).orElseThrow();
            Assert.assertEquals(kept.getStatus(), Registration.Status.CONFIRMED, trip.getTitle());
            Assert.assertEquals(kept.getOptions().get("meal"), "fish", "with the answers given on it");
        }
    }

    /**
     * An upcoming trip both are on, where only one of them is registered: that registration is never lost, by default
     * or by "use this one", which is offered only where both have one (ce62fde8 review F1).
     */
    @Test
    public void theOnlyRegistrationOnATripBothAreOnIsKept() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("One registration", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip never = savedTrip("Keeper never registered", 30, 40, org, keeper, dup);
        final Trip canceled = savedTrip("Keeper canceled", 50, 60, org, keeper, dup);
        final Trip keepers = savedTrip("Only the keeper registered", 70, 80, org, keeper, dup);
        final Trip both = savedTrip("Both registered", 90, 95, org, keeper, dup);
        register(never, dup, Registration.Status.CONFIRMED);
        register(canceled, keeper, Registration.Status.NOT_REGISTERED);
        register(canceled, dup, Registration.Status.CONFIRMED);
        register(keepers, keeper, Registration.Status.CONFIRMED);
        register(both, keeper, Registration.Status.PENDING);
        register(both, dup, Registration.Status.CONFIRMED);

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(codes(inventory, never), List.of(PersonRemovalCommands.MOVE, PersonRemovalCommands.DROP));
        Assert.assertEquals(codes(inventory, canceled),
                List.of(PersonRemovalCommands.MOVE, PersonRemovalCommands.DROP));
        Assert.assertEquals(codes(inventory, keepers),
                List.of(PersonRemovalCommands.DROP, PersonRemovalCommands.MOVE), "nothing to use instead");
        Assert.assertEquals(codes(inventory, both), List.of(PersonRemovalCommands.DROP, PersonRemovalCommands.USE));
        Assert.assertTrue(inventory.finding("TRIP:" + never.getId()).isConflict(), "still marked Both");

        merged(dup, keeper, Map.of("TRIP:" + keepers.getId(), PersonRemovalCommands.MOVE));
        for (final Trip trip : List.of(never, canceled, keepers)) {
            Assert.assertEquals(dao.getRegistration(trip.getId(), keeper.getId(), Cached.NO).orElseThrow()
                    .getStatus(), Registration.Status.CONFIRMED, trip.getTitle());
            Assert.assertEquals(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople(),
                    List.of(keeper.getId()), "on the roster once: " + trip.getTitle());
        }
        Assert.assertEquals(dao.getRegistration(both.getId(), keeper.getId(), Cached.NO).orElseThrow().getStatus(),
                Registration.Status.PENDING, "both registered: the keeper's stays by default");
    }

    /**
     * A site admin who chooses Drop everywhere: the keeper gains nothing, and the duplicate is still removed
     * (ce62fde8 review F4).
     */
    @Test
    public void dropEverywhereGivesTheKeeperNothing() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person ana = saved("Ana");
        final Organization org = savedOrg("Drop org", null, null);
        join(dup, org);
        join(ana, org);
        final Trip past = savedTrip("Dropped past", -40, -30, org, dup, ana);
        final Trip next = savedTrip("Dropped next", 30, 40, org, dup, ana);
        register(next, dup, Registration.Status.CONFIRMED);
        final Reservation bed = room(next, dup);
        final ChatChannel.Id channel = chat.ensureChannel(past.getId(), actor(dup)).getId();
        Assert.assertTrue(dao.saveChatMembership(ChatMembership.joining(channel, dup.getId(), Instant.now())));
        final Privilege held = new Privilege(Privilege.idFor("paymentsAdmin", org.getId().getValue()), "test",
                new ArrayList<>(List.of(dup.getId())));
        Assert.assertTrue(dao.savePrivilege(held));
        Assert.assertTrue(new BlockListCommands().block(ana.getId(), dup.getId()).ok());
        final DataId note = DataId.from("note-" + RandomData.genAlpha(8));
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder().userId(dup.getId()).dataId(note)
                .type("note").content("a note").build()));

        final Map<String, String> drops = new HashMap<>();
        for (final String key : List.of("TRIPS_PAST", "TRIP:" + next.getId(), "ROOM:" + next.getId(),
                "CHAT_MEMBERSHIPS", "PRIVILEGES", "BLOCKED_BY", "PERSON_DATA")) {
            final Finding finding = removal.mergeInventory(dup.getId(), keeper.getId()).finding(key);
            Assert.assertEquals(finding.choice(PersonRemovalCommands.DROP).getCode(), PersonRemovalCommands.DROP, key);
            Assert.assertNotEquals(finding.getDefaultChoice(), PersonRemovalCommands.DROP, key + " moves by default");
            drops.put(key, PersonRemovalCommands.DROP);
        }
        merged(dup, keeper, drops);

        for (final Trip trip : List.of(past, next)) {
            Assert.assertEquals(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople(), List.of(ana.getId()),
                    trip.getTitle());
        }
        Assert.assertTrue(dao.getRegistration(next.getId(), keeper.getId(), Cached.NO).isEmpty());
        Assert.assertFalse(dao.getReservation(next.getId(), bed.getId(), Cached.NO).orElseThrow()
                .occupies(keeper.getId()), "no bed");
        Assert.assertTrue(dao.getChatMembership(channel, keeper.getId(), Cached.NO).isEmpty(), "no chat");
        Assert.assertFalse(removal.cascade().privilegesNaming(keeper.getId()).stream()
                .anyMatch(row -> row.getId().equals(held.getId())), "no privilege");
        Assert.assertFalse(new BlockListCommands().isBlocked(ana.getId(), keeper.getId()), "no block");
        Assert.assertFalse(dao.getPersonDataValues(keeper.getId(), Cached.NO).containsKey(note), "no saved data");
    }

    /** CHAT = keep as record and CREATED = credit: the album photo stays the duplicate's, the picture moves. */
    @Test
    public void theChatChoiceAloneDecidesAlbumPhotos() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Trip trip = savedTrip("Album trip", -40, -30, savedOrg("Album org", null, null), dup);
        final MediaItem album = media(dup, "tripChat-" + trip.getId());
        final MediaItem library = media(dup, null);
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("CHAT").getCount(), 1, "the album photo is the chat finding's");
        Assert.assertEquals(inventory.finding("CREATED").getCount(), 1, "and not counted again as created");

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory,
                Map.of("CHAT", PersonRemovalCommands.KEEP, "CREATED", PersonRemovalCommands.MOVE), null), "merge",
                actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertEquals(dao.getMedia(album.getId(), Cached.NO).orElseThrow().getUploadedBy(),
                dup.getId().getValue(), "kept as record");
        Assert.assertEquals(dao.getMedia(library.getId(), Cached.NO).orElseThrow().getUploadedBy(),
                keeper.getId().getValue(), "credited to the keeper");
    }

    /** The keeper already sleeps somewhere on those nights: freeing the bed is the only choice, and it is used. */
    @Test
    public void aBedTheKeeperCannotAlsoHaveIsFreed() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Rooms org", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Two rooms", 20, 30, org, keeper, dup);
        final Transaction mine = RemovalFixtures.lodgingBill(room(trip, keeper), keeper, org, -300f);
        final Reservation theirs = room(trip, dup);
        final Transaction freed = RemovalFixtures.lodgingBill(theirs, dup, org, -250f);
        final Finding bed = removal.mergeInventory(dup.getId(), keeper.getId()).finding("ROOM:" + trip.getId());
        Assert.assertTrue(bed.isConflict());
        Assert.assertEquals(bed.getDefaultChoice(), PersonRemovalCommands.DROP);
        Assert.assertEquals(bed.getChoices().size(), 1, "no Give the bed: two stays at once bill a night twice");
        final DAO watched = Mockito.spy(dao);
        removal = over(watched);
        merged(dup, keeper, Map.of());
        Mockito.verify(watched).saveTransaction(Mockito.argThat(tx -> tx.getTxId().equals(freed.getTxId())
                && tx.getDeleted() != null && tx.getNote().contains("closed by merge: the bed was freed")));
        Assert.assertFalse(dao.getReservation(trip.getId(), theirs.getId(), Cached.NO).orElseThrow()
                .occupies(keeper.getId()), "the keeper did not get a second bed");
        Assert.assertEquals(liveIds(keeper), List.of(mine.getTxId()), "and owes for the one they sleep in only");
        Assert.assertEquals(liveIds(dup), List.of(), "the freed bed's bill is closed");
    }

    /**
     * The rule every room and lodging-bill choice has to keep, over all of them: two stays on one trip, the first on
     * the nights the person who stays has a bed (or not), the second on nights they do not. They get every bed that is
     * given and does not overlap theirs, they owe for exactly the beds they sleep in, and Review says so beforehand.
     */
    @Test
    public void theKeeperOwesForExactlyTheBedsTheySleepIn() throws IOException {
        for (final boolean ended : List.of(true, false)) {
            for (final boolean overlap : List.of(true, false)) {
                for (final String room : ended ? List.of(PersonRemovalCommands.MOVE)
                        : List.of(PersonRemovalCommands.MOVE, PersonRemovalCommands.DROP)) {
                    for (final String ledger : List.of(PersonRemovalCommands.MOVE, PersonRemovalCommands.KEEP)) {
                        assertOwesForTheirBeds(ended, overlap, room, ledger);
                    }
                }
            }
        }
    }

    private void assertOwesForTheirBeds(final boolean ended, final boolean overlap, final String room,
            final String ledger) throws IOException {
        final String shape = "ended " + ended + ", overlap " + overlap + ", room " + room + ", ledger " + ledger;
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Two stays", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = ended ? savedTrip("Two stays", -40, -28, org, keeper, dup)
                : savedTrip("Two stays", 20, 32, org, keeper, dup);
        final LocalDateTime start = trip.getStartDate();
        final Reservation own = overlap ? RemovalFixtures.stay(trip, start, start.plusDays(4), keeper)
                : RemovalFixtures.stay(trip, start.plusDays(10), start.plusDays(12), keeper);
        final Reservation first = RemovalFixtures.stay(trip, start, start.plusDays(4), dup);
        // From the day the first ends: a room switch shares a date, and no night.
        final Reservation second = RemovalFixtures.stay(trip, start.plusDays(4), start.plusDays(9), dup);
        RemovalFixtures.lodgingBill(own, keeper, org, -300f);
        RemovalFixtures.lodgingBill(first, dup, org, -250f);
        RemovalFixtures.lodgingBill(second, dup, org, -500f);
        RemovalFixtures.transaction(dup, org, Transaction.TransactionType.Payment, 500f, "Lodging");
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Map<String, String> choices = new HashMap<>(Map.of("TRANSACTIONS", ledger));
        if (!ended) {
            choices.put("ROOM:" + trip.getId(), room);
        }
        if (!ended && overlap) {
            final PersonInventory.Finding beds = inventory.finding("ROOM:" + trip.getId());
            Assert.assertTrue(beds.isConflict(), shape);
            Assert.assertEquals(beds.getChoices().size(), 2, shape);
            Assert.assertTrue(beds.getWhy().contains("already has a bed on some of these nights"), beds.getWhy());
        }
        final long promised = removal.balancesAfter(inventory, RemovalFixtures.answered(inventory, choices, null))
                .get(0).getAfterCents();
        merged(dup, keeper, choices);

        final boolean given = PersonRemovalCommands.MOVE.equals(room);
        final List<Reservation> stays = dao.getReservations(trip.getId(), Cached.NO);
        Assert.assertEquals(occupies(stays, first, keeper), given && !overlap, "the first bed: " + shape);
        Assert.assertEquals(occupies(stays, second, keeper), given, "the second bed: " + shape);
        final List<Transaction> live = removal.transactionsOf(keeper.getId());
        final boolean refiled = PersonRemovalCommands.MOVE.equals(ledger);
        for (final Reservation stay : stays) {
            Assert.assertEquals(live.stream().anyMatch(tx -> tx.getTxId().equals(LodgingBiller.billTxId(stay.getId(),
                    keeper.getId()))), stay.occupies(keeper.getId()) && (refiled || stay.getId().equals(own.getId())),
                    "billed for " + stay.getStart() + ": " + shape);
        }
        Assert.assertEquals(live.stream().mapToLong(tx -> Math.round(tx.getAmount() * 100)).sum(), promised,
                "Review promised this balance: " + shape);
    }

    private static boolean occupies(final List<Reservation> stays, final Reservation stay, final Person person) {
        return stays.stream().filter(each -> each.getId().equals(stay.getId())).findFirst().orElseThrow()
                .occupies(person.getId());
    }

    /** On an ended trip nothing is asked about the room: Review has a line for the freed bed's bill instead. */
    @Test
    public void aFreedBedOnAnEndedTripIsNotBilledToTheKeeper() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Past rooms", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Two past rooms", -40, -30, org, keeper, dup);
        final Transaction mine = RemovalFixtures.lodgingBill(room(trip, keeper), keeper, org, -300f);
        final Transaction freed = RemovalFixtures.lodgingBill(room(trip, dup), dup, org, -250f);
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Finding line = inventory.finding(PersonRemovalCommands.BED_FREED + freed.getTxId());
        Assert.assertEquals(line.getFate(), Fate.DELETE);
        Assert.assertTrue(line.getLabel().contains("$250.00"), line.getLabel());
        final PersonRemovalCommands.BalanceLine after = removal.balancesAfter(inventory,
                RemovalFixtures.answered(inventory, Map.of(), null)).get(0);
        Assert.assertEquals(after.getAfterCents(), -30000L, "Review shows what the merge leaves");
        // A People Admin gets the same line; the amount is an Org Finance Viewer's to read.
        final Person clerk = saved("Clerk");
        join(clerk, org);
        TenancyFixtures.grantPeopleAdmin(org, clerk);
        final OrgCommands clerkOrgs = TenancyFixtures.orgsFor(clerk);
        final Finding unread = new PersonRemovalCommands(() -> clerkOrgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance)
                .mergeInventory(dup.getId(), keeper.getId()).finding(PersonRemovalCommands.BED_FREED + freed.getTxId());
        Assert.assertEquals(unread.getLabel(),
                "Lodging charge for a bed that is freed (the amount takes Org Finance Viewer)");
        Assert.assertEquals(unread.getFate(), Fate.DELETE);
        merged(dup, keeper, Map.of());
        Assert.assertEquals(liveIds(keeper), List.of(mine.getTxId()));
        Assert.assertEquals(liveIds(dup), List.of());
    }

    /**
     * A bed the keeper could have: its bill follows it when it is given, and is closed when the admin frees it, even
     * with the rest of the ledger left under the duplicate.
     */
    @Test
    public void aBedsBillFollowsTheRoomsChoice() throws IOException {
        for (final String choice : List.of(PersonRemovalCommands.MOVE, PersonRemovalCommands.DROP)) {
            final Person keeper = saved("Keeper");
            final Person dup = saved("Dupe");
            final Organization org = savedOrg("One room", null, null);
            join(dup, org);
            final Trip trip = savedTrip("One room", 20, 30, org, dup);
            final Transaction bill = RemovalFixtures.lodgingBill(room(trip, dup), dup, org, -250f);
            final boolean given = PersonRemovalCommands.MOVE.equals(choice);
            final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
            Assert.assertEquals(inventory.getFindings().stream().filter(inventory::movesMoney).map(Finding::getKey)
                    .sorted().toList(), List.of("ROOM:" + trip.getId(), "TRANSACTIONS"), "they move money");
            merged(dup, keeper, Map.of("ROOM:" + trip.getId(), choice, "TRANSACTIONS",
                    given ? PersonRemovalCommands.MOVE : PersonRemovalCommands.KEEP));
            Assert.assertEquals(liveIds(keeper), given ? List.of(PersonMerge.keeperTxId(bill.getTxId(),
                    dup.getId(), keeper.getId())) : List.of(), choice);
            Assert.assertEquals(liveIds(dup), List.of(), choice);
        }
    }

    /** A family's manager seat passes only to someone with a working address, as FamilyCommands requires. */
    @Test
    public void aManagerSeatNeedsAWorkingAddress() throws IOException {
        final Person dup = saved("Dupe");
        final Person kid = saved("Kid");
        final Person keeper = Person.builder().first("Imported").last(RandomData.genAlpha(8)).build();
        Assert.assertTrue(dao.savePerson(keeper));
        final Family family = new Family(null, new ArrayList<>(List.of(dup.getId(), kid.getId())),
                new ArrayList<>(List.of(dup.getId())), dup.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(dup, family);
        final Finding seat = removal.mergeInventory(dup.getId(), keeper.getId()).finding("FAMILY");
        Assert.assertEquals(seat.getCheck(), Check.SOLE_MANAGER, "no other manager stays: a keeper without an address"
                + " refuses");
        Assert.assertEquals(seat.getLabel(), Text.get("feedback.personRemoval.keeperNoAddress"), "not 'only manager'");

        final Person broken = saved("Broken");
        broken.setEmail("trinity@gmail");
        Assert.assertTrue(dao.savePerson(broken));
        final Family theirs = new Family(null, new ArrayList<>(List.of(dup.getId(), broken.getId())),
                new ArrayList<>(List.of(dup.getId())), dup.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(theirs));
        setFamily(dup, theirs);
        setFamily(broken, theirs);
        Assert.assertFalse(removal.makeManager(dup.getId(), broken.getId(), actor(dup)).isOk(),
                "an address that cannot be mailed cannot manage");
    }

    /**
     * Another manager with an address stays: a keeper without one joins as a plain member, and the merge goes
     * ahead (7e883e22 review F6). Ken manages, Trinity's duplicate manages, Lucy is a member.
     */
    @Test
    public void aKeeperWithoutAnAddressJoinsWithoutTheSeatWhenAnotherManagerStays() throws IOException {
        final Person ken = saved("Ken");
        final Person dup = saved("Trinity");
        final Person lucy = saved("Lucy");
        final Person keeper = Person.builder().first("Trinity").last(RandomData.genAlpha(8)).build();
        Assert.assertTrue(dao.savePerson(keeper));
        final Family family = new Family(null, new ArrayList<>(List.of(ken.getId(), dup.getId(), lucy.getId())),
                new ArrayList<>(List.of(ken.getId(), dup.getId())), ken.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        for (final Person each : List.of(ken, dup, lucy)) {
            setFamily(each, family);
        }
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final Finding seat = inventory.finding("FAMILY");
        Assert.assertFalse(seat.isBlocking(), "Ken stays to manage the family");
        Assert.assertEquals(seat.getFate(), Fate.MOVE, "the keeper takes the place");
        Assert.assertEquals(seat.getWhy(), Text.get("feedback.personRemoval.familyNoSeat",
                PersonRemovalCommands.displayName(keeper)));
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory, Map.of(),
                null), "merge", actor(ken)).isOk());
        final Family after = dao.getFamily(family.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(after.isMember(keeper.getId()), "joined the family");
        Assert.assertFalse(after.isManager(keeper.getId()), "without the manager seat");
        Assert.assertEquals(after.getManagerIds(), List.of(ken.getId()), "Ken manages it");
        Assert.assertTrue(dao.getPerson(ken.getId(), Cached.NO).orElseThrow().getManagedUsers()
                .contains(keeper.getId()), "and manages the keeper");
    }

    /**
     * The duplicate only commented on another member's album photo, whose message has expired: the comment is
     * the CHAT finding's, and moves (7e883e22 review F1, F8). A trip they have nothing to do with is not read.
     */
    @Test
    public void aCommentOnAnotherMembersAlbumPhotoMoves() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person owner = saved("Owner");
        final Organization org = savedOrg("Album comments", null, null);
        join(owner, org);
        join(dup, org);
        final Trip trip = savedTrip("Album comments trip", -40, -30, org, owner, dup);
        final Trip unrelated = savedTrip("Not theirs", -40, -30, org, owner);
        final String key = albumPhoto(trip, owner);
        final ChatCommands.SendResult comment = commentOn(key, dup);

        final DAO watched = Mockito.spy(dao);
        final PersonRemovalCommands counting = over(watched);
        final PersonInventory inventory = counting.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("CHAT").getCount(), 1, "the comment counts");
        Mockito.verify(watched, Mockito.never()).getRawChatMessagesBefore(
                Mockito.eq(ChatChannel.Id.forTrip(unrelated.getId())), Mockito.any(), Mockito.anyInt(), Mockito.any());
        Mockito.verify(watched, Mockito.times(1)).getAllMedia(Mockito.any());

        mergeAndExpectTheKeepersComment(inventory, dup, keeper, key, comment);
    }

    /**
     * The registration moves last. Moved first, a trip save that then failed left a state the re-run could not put
     * right: both registered, so the default dropped the duplicate's side and the keeper kept a registration with
     * no roster place.
     */
    @Test
    public void aTripSaveThatFailsOnceLeavesTheMoveOnOffer() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Save once", null, null);
        join(dup, org);
        final Trip next = savedTrip("Save once trip", 30, 40, org, dup);
        register(next, dup, Registration.Status.CONFIRMED);
        final DAO failing = Mockito.spy(dao);
        Mockito.doReturn(Boolean.FALSE).doCallRealMethod().when(failing)
                .saveTrip(Mockito.argThat(trip -> trip != null && next.getId().equals(trip.getId())));
        final PersonRemovalCommands once = over(failing);

        final PersonInventory inventory = once.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertFalse(once.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertTrue(dao.getRegistration(next.getId(), keeper.getId(), Cached.NO).isEmpty(),
                "not moved ahead of the roster");

        final PersonInventory again = once.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(again.finding("TRIP:" + next.getId()).getDefaultChoice(), PersonRemovalCommands.MOVE);
        final Outcome done = once.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(again, Map.of(), null), "merge", actor(keeper));
        Assert.assertTrue(done.isOk(), done.getMessage());
        Assert.assertTrue(dao.getTrip(next.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()));
        Assert.assertTrue(once.liveRegistration(next.getId(), keeper.getId()).isPresent());
    }

    /**
     * A roster place only the duplicate has is not dropped by default, though the keeper is on the trip through an
     * event sign-up. That is the state a move leaves when its event saves land and its trip save fails, with no
     * registration in play: the run again must still default to the move, or the keeper gets no roster place.
     */
    @Test
    public void aRosterPlaceOnlyTheDuplicateHasIsMovedByDefault() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Roster once", null, null);
        join(dup, org);
        final Trip next = savedTrip("Roster once trip", 30, 40, org, dup);
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                next.getStartDate(), next.getStartDate().plusHours(2), new ArrayList<>(List.of(dup.getId())), null);
        next.getTripEvents().add(dinner);
        Assert.assertTrue(dao.saveTrip(next));
        final Trip both = savedTrip("Both rostered", 50, 60, org, dup, keeper);
        final DAO failing = Mockito.spy(dao);
        Mockito.doReturn(Boolean.FALSE).doCallRealMethod().when(failing)
                .saveTrip(Mockito.argThat(trip -> trip != null && next.getId().equals(trip.getId())));
        final PersonRemovalCommands once = over(failing);

        final PersonInventory inventory = once.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("TRIP:" + both.getId()).getDefaultChoice(), PersonRemovalCommands.DROP,
                "with a place of their own, the keeper's stands by default");
        Assert.assertFalse(once.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper)).isOk());
        final Trip half = dao.getTrip(next.getId(), Cached.NO).orElseThrow();
        Assert.assertTrue(half.getTripEvent(dinner.getId()).getParticipants().contains(keeper.getId()),
                "the sign-up landed");
        Assert.assertFalse(half.getPeople().contains(keeper.getId()), "the roster did not");

        final PersonInventory again = once.mergeInventory(dup.getId(), keeper.getId());
        final Finding line = again.finding("TRIP:" + next.getId());
        Assert.assertEquals(line.getDefaultChoice(), PersonRemovalCommands.MOVE);
        Assert.assertNotNull(line.choice(PersonRemovalCommands.DROP), "dropping it is still offered");
        final Outcome done = once.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(again, Map.of(), null), "merge", actor(keeper));
        Assert.assertTrue(done.isOk(), done.getMessage());
        Assert.assertTrue(dao.getTrip(next.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()));
    }

    /**
     * The move comes first only for a keeper with no roster place and no registration who would gain something. A
     * keeper with a registration of their own keeps the old default: put on the roster while still Pending, they
     * could no longer be approved.
     */
    @Test
    public void theMoveComesFirstOnlyForAKeeperWithNoPlaceOrRegistration() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Defaults", null, null);
        join(dup, org);
        final Trip pending = savedTrip("Keeper pending", 30, 40, org, dup);
        register(pending, keeper, Registration.Status.PENDING);
        final Trip signUps = savedTrip("Sign-ups only", 50, 60, org);
        signUps.getTripEvents().add(event(signUps, "Walk", dup, keeper));
        signUps.getTripEvents().add(event(signUps, "Tea", dup));
        Assert.assertTrue(dao.saveTrip(signUps));
        final Trip same = savedTrip("Same sign-up", 70, 80, org);
        same.getTripEvents().add(event(same, "Walk", dup, keeper));
        Assert.assertTrue(dao.saveTrip(same));

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("TRIP:" + pending.getId()).getDefaultChoice(),
                PersonRemovalCommands.DROP, "a Pending keeper is not put on the roster by default");
        Assert.assertEquals(inventory.finding("TRIP:" + signUps.getId()).getDefaultChoice(),
                PersonRemovalCommands.MOVE, "a sign-up the keeper lacks is not dropped by default");
        Assert.assertEquals(inventory.finding("TRIP:" + same.getId()).getDefaultChoice(),
                PersonRemovalCommands.DROP, "nothing to gain, so the keeper's side stands");
    }

    private static TripEvent event(final Trip trip, final String title, final Person... signedUp) {
        return new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, title, null, trip.getStartDate(),
                trip.getStartDate().plusHours(2), new ArrayList<>(Stream.of(signedUp).map(Person::getId).toList()),
                null);
    }

    /** A reservation the duplicate made is counted from the one read of its trip's rooms, not from a second. */
    @Test
    public void aTripsRoomsAreReadOnce() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Rooms once", null, null);
        join(dup, org);
        final Trip trip = savedTrip("Rooms once trip", -40, -30, org, keeper);
        final Reservation booked = room(trip, keeper);
        booked.setCreatedBy(dup.getId());
        Assert.assertTrue(dao.saveReservation(booked));

        final DAO watched = Mockito.spy(dao);
        final PersonInventory inventory = over(watched).mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("CREATED").getCount(), 1, "the reservation they made counts");
        Mockito.verify(watched, Mockito.times(1)).getReservations(Mockito.eq(trip.getId()), Mockito.any());
    }

    /** An album's comment threads are read side by side, never more than eight at once, and none is missed. */
    @Test
    public void albumThreadsAreReadSeveralAtATime() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Big album", null, null);
        join(dup, org);
        final Trip trip = savedTrip("Big album trip", -40, -30, org, dup);
        final List<String> keys = new ArrayList<>();
        for (int photo = 0; photo < 20; photo++) {
            keys.add(albumPhoto(trip, keeper));
        }
        commentOn(keys.getFirst(), dup);
        commentOn(keys.getLast(), dup);

        final DAO watched = Mockito.spy(dao);
        final ThreadReads reads = new ThreadReads();
        Mockito.doAnswer(reads::read).when(watched).getRawChatMessagesBefore(
                Mockito.argThat(id -> id != null && id.photoKeyOrNull() != null), Mockito.any(), Mockito.anyInt(),
                Mockito.any());
        final PersonInventory inventory = over(watched).mergeInventory(dup.getId(), keeper.getId());
        Assert.assertEquals(inventory.finding("CHAT").getCount(), 2, "both comments count");
        Assert.assertEquals(reads.total.get(), keys.size(), "every thread is read, once");
        Assert.assertTrue(reads.most.get() > 1 && reads.most.get() <= 8, "at once: " + reads.most.get());
    }

    /** Counts the photo-thread reads in flight; each waits a moment for a second one to join it. */
    private static final class ThreadReads {
        private final AtomicInteger total = new AtomicInteger();
        private final AtomicInteger running = new AtomicInteger();
        private final AtomicInteger most = new AtomicInteger();
        private final CountDownLatch together = new CountDownLatch(2);

        private Object read(final InvocationOnMock call) throws Throwable {
            total.incrementAndGet();
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            together.countDown();
            try {
                together.await(5, TimeUnit.SECONDS);
                return call.callRealMethod();
            } finally {
                running.decrementAndGet();
            }
        }
    }

    /**
     * Comments on an album photo of a trip the duplicate had no place on: not counted (the inventory reads a trip's
     * chat only where the person had a place), yet they move, because the merge moves the chat unless the plan keeps
     * it (703739b5 review F1).
     */
    @Test
    public void anUncountedAlbumCommentStillMoves() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person owner = saved("Owner");
        final Organization org = savedOrg("Stranger comments", null, null);
        join(owner, org);
        join(dup, org);
        final Trip trip = savedTrip("Not on the roster", -40, -30, org, owner);
        final String key = albumPhoto(trip, owner);
        final ChatCommands.SendResult comment = commentOn(key, dup);
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertNull(inventory.finding("CHAT"), "no place on the trip, so not counted");

        mergeAndExpectTheKeepersComment(inventory, dup, keeper, key, comment);
    }

    /**
     * Both in one room, with the rest of the ledger left under the duplicate: the bed billed twice is still closed,
     * as the Review step says (703739b5 review F2).
     */
    @Test
    public void aDoubleBillIsClosedWhenTheLedgerStays() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Kept ledger", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Kept ledger trip", -40, -30, org, keeper, dup);
        final Reservation res = room(trip, keeper, dup);
        final Transaction mine = RemovalFixtures.lodgingBill(res, keeper, org, -300f);
        final Transaction theirs = RemovalFixtures.lodgingBill(res, dup, org, -300f);
        theirs.setTxDate(mine.getTxDate());
        Assert.assertTrue(dao.saveTransaction(theirs));
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertNotNull(inventory.finding(PersonRemovalCommands.BILLED_ONCE + theirs.getTxId()));
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory,
                Map.of("TRANSACTIONS", PersonRemovalCommands.KEEP), null), "merge", actor(keeper)).isOk());
        Assert.assertTrue(dao.getTransaction(dup.getId(), theirs.getTxId(), Cached.NO)
                .map(tx -> tx.getDeleted() != null).orElse(true), "the duplicate's bill for that bed is closed");
    }

    /**
     * A site admin merges an upcoming trip's director into the person who is also on that trip, with the defaults
     * (the duplicate's registration dropped): the seat still passes (703739b5 review F3).
     */
    @Test
    public void theDirectorSeatPassesWhenBothAreOnTheTrip() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Seat org", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Both on it", 20, 30, org, keeper, dup);
        trip.addDirectorId(dup.getId());
        Assert.assertTrue(dao.saveTrip(trip));
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        final PersonRemovalCommands.MergePlan plan = RemovalFixtures.answered(inventory, Map.of(), null);
        Assert.assertNotEquals(plan.codeFor(inventory.finding("TRIP:" + trip.getId())), PersonRemovalCommands.MOVE,
                "the default leaves the duplicate's place, so this is the seat on its own");
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), plan, "merge", actor(keeper)).isOk());
        Assert.assertTrue(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getDirectorIds()
                .contains(keeper.getId()), "the trip keeps a director");
    }

    /**
     * A merge write that fails stops the merge before the duplicate is removed, so a re-run finishes it: an album
     * photo that did not save, a message whose author did not change, a block that did not land (7e883e22 review
     * F2, F8).
     */
    @Test
    public void aFailedWriteStopsTheMergeWithTheDuplicateStillThere() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person ana = saved("Ana");
        final Organization org = savedOrg("Failing writes", null, null);
        join(dup, org);
        join(ana, org);
        final Trip trip = savedTrip("Failing trip", -40, -30, org, dup, ana);
        chat.ensureChannel(trip.getId(), actor(dup));
        final ChatMessage sent = RemovalFixtures.sent(chat, trip, dup, "hello");
        Assert.assertTrue(new BlockListCommands().block(ana.getId(), dup.getId()).ok());

        // In the merge's own order, so each attempt gets as far as the write that fails. The first has only the
        // message, counted through the roster place: the chat must move before the roster does.
        final DAO noAuthor = Mockito.spy(dao);
        Mockito.doReturn(Optional.empty()).when(noAuthor).reassignChatMessageAuthor(Mockito.any(), Mockito.any(),
                Mockito.any());
        assertStops(over(noAuthor), dup, keeper);
        Assert.assertEquals(dao.getChatMessage(sent.getChannelId(), sent.getId(), Cached.NO).orElseThrow()
                .getAuthorId(), dup.getId(), "still the duplicate's, so the re-run moves it");
        Assert.assertNotNull(removal.mergeInventory(dup.getId(), keeper.getId()).finding("CHAT"),
                "the re-run still counts it");

        media(dup, ChatPhotos.slotFor(trip.getId()));
        final DAO noPhotos = Mockito.spy(dao);
        Mockito.doReturn(Boolean.FALSE).when(noPhotos).saveMedia(Mockito.any());
        assertStops(over(noPhotos), dup, keeper);

        final DAO noBlock = Mockito.spy(dao);
        Mockito.doReturn(Boolean.FALSE).when(noBlock).savePersonDataValue(Mockito.argThat(row -> row != null
                && ana.getId().equals(row.getUserId()) && BlockListCommands.BLOCK_LIST_ID.equals(row.getDataId())));
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(noBlock);
            final PersonRemovalCommands failing = over(noBlock);
            assertStops(failing, dup, keeper);
            final PersonInventory again = failing.mergeInventory(dup.getId(), keeper.getId());
            final IOException stop = Assert.expectThrows(IOException.class, () -> new PersonMerge(failing, dup,
                    keeper, again, RemovalFixtures.answered(again, Map.of(), null), actor(keeper)).run());
            Assert.assertTrue(stop.getMessage().contains("block list"), stop.getMessage());
            Assert.assertFalse(stop.getMessage().contains(ana.getId().getValue()),
                    "the log and the audit trail do not tell who blocks them: " + stop.getMessage());
        }
        Assert.assertTrue(new BlockListCommands().isBlocked(ana.getId(), dup.getId()), "Ana still blocks the human");

        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(
                removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge", actor(keeper)).isOk(),
                "the re-run finishes");
        Assert.assertTrue(new BlockListCommands().isBlocked(ana.getId(), keeper.getId()));
        Assert.assertEquals(dao.getChatMessage(sent.getChannelId(), sent.getId(), Cached.NO).orElseThrow()
                .getAuthorId(), keeper.getId(), "the message moved");
    }

    /** A merge run again keeps one copy of an event note the keeper already holds (7e883e22 review F8). */
    @Test
    public void aReRunKeepsOneCopyOfANote() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Notes", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Notes trip", -40, -30, org, keeper, dup);
        final TripEvent dinner = new TripEvent(RandomData.genAlpha(8), TripEvent.Type.EVENT, "Dinner", null,
                trip.getStartDate(), trip.getStartDate().plusHours(2), new ArrayList<>(List.of(dup.getId())),
                new HashMap<>(Map.of(dup.getId(), "Vegetarian", keeper.getId(), "x\nVegetarian")));
        Assert.assertTrue(dao.saveTripEvent(dinner));
        trip.setTripEvents(new ArrayList<>(List.of(dinner)));
        Assert.assertTrue(dao.saveTrip(trip));
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(
                removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getTripEvent(dinner.getId(), Cached.NO).getPrivNotes().get(keeper.getId()),
                "x\nVegetarian", "not appended twice");
    }

    /** An upcoming trip's choice codes, the default first. */
    private static List<String> codes(final PersonInventory inventory, final Trip trip) {
        final Finding finding = inventory.finding("TRIP:" + trip.getId());
        Assert.assertEquals(finding.getDefaultChoice(), finding.getChoices().get(0).getCode());
        return finding.getChoices().stream().map(PersonInventory.Choice::getCode).toList();
    }

    /** Merges with these choices, and the defaults for the rest. */
    private void merged(final Person dup, final Person keeper, final Map<String, String> choices) {
        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(
                removal.mergeInventory(dup.getId(), keeper.getId()), choices, null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
    }

    private List<String> liveIds(final Person person) {
        return removal.transactionsOf(person.getId()).stream().map(Transaction::getTxId).toList();
    }

    private void assertStops(final PersonRemovalCommands failing, final Person dup, final Person keeper) {
        final Outcome outcome = failing.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(
                failing.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge", actor(keeper));
        Assert.assertFalse(outcome.isOk(), "a failed write stops the merge");
        Assert.assertTrue(dao.getPerson(dup.getId(), Cached.NO).isPresent(), "and the duplicate is still there");
    }

    /**
     * A merge that stopped part way left the keeper's re-filed copy: it is not a conflict on the re-run, and the
     * merge finishes with one live row under the keeper, its trip binding moved to the keeper's key.
     */
    @Test
    public void aReRunFinishesWhatAStoppedMergeStarted() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Re-run org", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Re-run trip", -40, -30, org, dup);
        final Reservation res = room(trip, dup);
        final Transaction bill = RemovalFixtures.lodgingBill(res, dup, org, -600f);
        Assert.assertTrue(dao.saveBinding(CompositeKey.join(dup.getId().getValue(), bill.getTxId()),
                BindingType.TRANSACTION, trip.getId(), BindingType.TRIP, true));
        final String keepersId = LodgingBiller.billTxId(res.getId(), keeper.getId());
        final Transaction copy = new Transaction(keepersId, keeper.getId(), null, bill.getType(), bill.getTxType(),
                bill.getTxDate(), bill.getAmount(), bill.getCategory(), null, null);
        copy.setOrgId(bill.getOrgId());
        Assert.assertTrue(dao.saveTransaction(copy));

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertFalse(inventory.isBlocked(), "its own copy is not a conflict: " + inventory.getBlockers());
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(inventory, Map.of(),
                null), "merge", actor(keeper)).isOk());
        Assert.assertEquals(dao.getTransactions(keeper.getId(), Cached.NO).stream()
                .filter(tx -> tx.getTxId().equals(keepersId)).count(), 1L, "one row, not two");
        Assert.assertTrue(dao.getBindings(CompositeKey.join(keeper.getId().getValue(), keepersId),
                BindingType.TRANSACTION, BindingType.TRIP, Cached.NO).contains(trip.getId()), "the trip finds it");
        Assert.assertTrue(dao.getBindings(CompositeKey.join(dup.getId().getValue(), bill.getTxId()),
                BindingType.TRANSACTION, BindingType.TRIP, Cached.NO).isEmpty());
    }

    /**
     * A merge that stopped after the family row was saved, run again: the row already names the keeper as a member
     * and a manager, while the keeper's own row (saved last) names no family and manages nobody. The re-run hands
     * the keeper everyone the duplicate managed; left as it was, the family would have a manager who manages nobody.
     */
    @Test
    public void aReRunHandsTheFamilyToAKeeperTheStoppedMergeLeftOnItsRow() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Person child = saved("Child");
        final Organization org = savedOrg("Family re-run org", null, null);
        join(keeper, org);
        join(dup, org);
        join(child, org);
        final Family family = new Family(null, new ArrayList<>(List.of(dup.getId(), child.getId(), keeper.getId())),
                new ArrayList<>(List.of(dup.getId(), keeper.getId())), dup.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(dup, family);
        setFamily(child, family);
        final Person manager = dao.getPerson(dup.getId(), Cached.NO).orElseThrow();
        manager.getManagedUsers().add(child.getId());
        Assert.assertTrue(dao.savePerson(manager));
        Assert.assertNull(dao.getPerson(keeper.getId(), Cached.NO).orElseThrow().getFamilyId(), "test setup");

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        Assert.assertEquals(inventory.finding("FAMILY").getFate(), Fate.MOVE, "the family line still moves");
        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(),
                RemovalFixtures.answered(inventory, Map.of(), null), "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        final Person after = dao.getPerson(keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(after.getFamilyId(), family.getId());
        Assert.assertTrue(after.getManagedUsers().contains(child.getId()), "the manager manages the family");
        final Family stored = dao.getFamily(family.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(stored.getManagerIds(), List.of(keeper.getId()), "one manager, named once");
        Assert.assertEquals(stored.getMemberIds().stream().filter(keeper.getId()::equals).count(), 1L);
    }

    /**
     * Both in one room, each billed an equal share: the same human billed twice. The merge no longer refuses; it
     * closes the duplicate's bill with a note instead of re-filing it, so the keeper is billed once, and Review says
     * so. Equal shares written together must not read as a re-filed copy.
     */
    @Test
    public void bothInOneRoomAreBilledOnce() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Billed org", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Billed trip", -40, -30, org, keeper, dup);
        final Reservation res = room(trip, keeper, dup);
        final Transaction mine = RemovalFixtures.lodgingBill(res, keeper, org, -300f);
        final Transaction theirs = RemovalFixtures.lodgingBill(res, dup, org, -300f);
        theirs.setTxDate(mine.getTxDate());
        Assert.assertTrue(dao.saveTransaction(theirs));
        Assert.assertTrue(dao.saveBinding(CompositeKey.join(dup.getId().getValue(), theirs.getTxId()),
                BindingType.TRANSACTION, trip.getId(), BindingType.TRIP, true));
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        Assert.assertNull(inventory.finding("BILLED:" + theirs.getTxId()));
        final Finding once = inventory.finding(PersonRemovalCommands.BILLED_ONCE + theirs.getTxId());
        Assert.assertEquals(once.getFate(), Fate.DELETE, "closed, not re-filed");
        final PersonRemovalCommands.MergePlan plan = RemovalFixtures.answered(inventory, Map.of(), null);
        Assert.assertEquals(removal.balancesAfter(inventory, plan).get(0).getMovedCents(), 0L,
                "Review does not add the closed bill to the keeper's balance");

        final DAO watched = Mockito.spy(dao);
        Assert.assertTrue(over(watched).merge(dup.getId(), keeper.getId(), plan, "merge", actor(keeper)).isOk());
        final List<Transaction> billed = removal.transactionsOf(keeper.getId()).stream()
                .filter(tx -> tx.getTxId().contains(LodgingBiller.BILL_SUFFIX)).toList();
        Assert.assertEquals(billed.size(), 1, "billed once: " + billed);
        Assert.assertEquals(billed.get(0).getTxId(), mine.getTxId());
        Assert.assertEquals(billed.get(0).getAmount(), -300f);
        Assert.assertTrue(dao.getBindings(CompositeKey.join(keeper.getId().getValue(), mine.getTxId()),
                BindingType.TRANSACTION, BindingType.TRIP, Cached.NO).contains(trip.getId()), "the trip finds it");
        Mockito.verify(watched).saveTransaction(Mockito.argThat(tx -> tx.getTxId().equals(theirs.getTxId())
                && tx.getDeleted() != null && tx.getNote().contains("closed by merge")));
        Assert.assertTrue(dao.getTransaction(dup.getId(), theirs.getTxId(), Cached.NO).isEmpty(), "soft-deleted");
        Assert.assertEquals(dao.getReservation(trip.getId(), res.getId(), Cached.NO).orElseThrow().getOccupants(),
                List.of(keeper.getId()), "one bed, the keeper's");
    }

    /**
     * Staff took the duplicate off the shared room, as the old refusal said, and the duplicate's bill stayed: the
     * keeper sleeps there, so it closes the same way. A bill the merge cannot close still refuses: a stay the
     * keeper holds a bill for but is not in (fixed on the lodging page), a cancellation credit and a canceled stay
     * (both fixed on Payments).
     */
    @Test
    public void aBilledRowRefusesOnlyWhenTheMergeCannotCloseIt() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Billed rows", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Billed rows trip", -40, -30, org, keeper, dup);
        final Reservation takenOff = room(trip, keeper);
        RemovalFixtures.lodgingBill(takenOff, keeper, org, -450f);
        final Transaction left = RemovalFixtures.lodgingBill(takenOff, dup, org, -300f);
        final Reservation notTheirs = room(trip, dup);
        RemovalFixtures.lodgingBill(notTheirs, keeper, org, -200f);
        final Transaction current = RemovalFixtures.lodgingBill(notTheirs, dup, org, -200f);
        final Reservation canceled = room(trip, keeper, dup);
        canceled.setStatus(Reservation.Status.CANCELLED);
        Assert.assertTrue(dao.saveReservation(canceled));
        RemovalFixtures.lodgingBill(canceled, keeper, org, -100f);
        final Transaction gone = RemovalFixtures.lodgingBill(canceled, dup, org, -100f);
        final Transaction credit = cancelCredit(canceled, dup, org);
        cancelCredit(canceled, keeper, org);

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertNotNull(inventory.finding(PersonRemovalCommands.BILLED_ONCE + left.getTxId()));
        Assert.assertNull(inventory.finding("BILLED:" + left.getTxId()), "the stated fix cleared it");
        Assert.assertEquals(inventory.finding("BILLED:" + current.getTxId()).getFixUrl(),
                "/admin/lodging.jsf?trip=" + trip.getId());
        Assert.assertEquals(inventory.finding("BILLED:" + gone.getTxId()).getFixUrl(), "/admin/payments.jsf");
        Assert.assertEquals(inventory.finding("BILLED:" + credit.getTxId()).getFixUrl(), "/admin/payments.jsf");
    }

    /** A shared payment both are in is one problem: one refusal, the shared one. */
    @Test
    public void aSharedPaymentBothAreInRefusesOnce() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Shared pay", null, null);
        join(keeper, org);
        join(dup, org);
        final String group = UUID.randomUUID() + "-pay";
        for (final Person each : List.of(keeper, dup)) {
            final Transaction row = new Transaction(group + "-" + each.getId().getValue(), each.getId(), group,
                    Transaction.Type.Shared, Transaction.TransactionType.Payment,
                    LocalDateTime.now().minusMinutes(each == dup ? 1 : 2), 100f, "Payment", null,
                    new ArrayList<>(List.of(keeper.getId(), dup.getId())));
            row.setOrgId(org.getId().getValue());
            Assert.assertTrue(dao.saveTransaction(row));
        }
        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertNotNull(inventory.finding("SHARED:" + group));
        Assert.assertNull(inventory.finding("BILLED:" + group + "-" + dup.getId().getValue()), "not twice");
    }

    /** Every merge field has a label of this repo's own: none reads as a missing key. */
    @Test
    public void everyMergeFieldHasALabel() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        dup.setNickname("D");
        dup.setMiddle("M");
        Assert.assertTrue(dao.savePerson(dup));
        for (final PersonInventory.FieldDiff diff : removal.mergeInventory(dup.getId(), keeper.getId()).getDiffs()) {
            Assert.assertFalse(diff.getLabel().contains("???"), diff.getField() + ": " + diff.getLabel());
        }
    }

    /** Your own record: its own refusal, and the activity list is not cut short as for another organization's. */
    @Test
    public void yourOwnRecordListsEverything() throws IOException {
        final Person me = saved("Me");
        final Organization org = savedOrg("My org", null, null);
        join(me, org);
        TenancyFixtures.grantPeopleAdmin(org, me);
        final Trip trip = savedTrip("My trip", 20, 30, org, me);
        // An organization they only travel with: withheld on someone else's record, never on their own.
        final Organization member = savedOrg("Member only", null, null);
        final Trip theirs = savedTrip("My other trip", 40, 50, member, me);
        room(theirs, me);
        RemovalFixtures.transaction(me, member, Transaction.TransactionType.Bill, -200f, "Trip");
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final OrgCommands orgs = TenancyFixtures.orgsFor(me);
        final PersonRemovalCommands mine = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
        final PersonInventory self = mine.inventory(me.getId());
        Assert.assertNotNull(self, "your own record is in your reach");
        Assert.assertTrue(self.finding("SELF").isBlocking());
        Assert.assertNull(self.finding("SELF").getCheck(), "no REACH check, so no 'Ask a site admin' chip");
        Assert.assertNull(self.finding("REACH"));
        Assert.assertNotNull(self.finding("TRIP:" + trip.getId()), "the trips are listed too");
        Assert.assertEquals(self.finding("TRIP:" + theirs.getId()).getLabel(), "Registration: My other trip");
        Assert.assertEquals(self.finding("ROOM:" + theirs.getId()).getLabel(), "Room assignment: My other trip");
        Assert.assertEquals(self.finding("BALANCE:" + member.getId().getValue()).getLabel(),
                "Balance owed: $200.00 (" + member.getName() + ")");
        Assert.assertFalse(mine.canRemove(me.getId()));
    }

    private Transaction cancelCredit(final Reservation res, final Person person, final Organization org)
            throws IOException {
        final Transaction credit = new Transaction(LodgingBiller.cancelTxId(res.getId(), person.getId()),
                person.getId(), null, Transaction.Type.Tx, Transaction.TransactionType.Bill, LocalDateTime.now(), 50f,
                "Lodging", null, null);
        credit.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao.saveTransaction(credit));
        return credit;
    }

    private MediaItem media(final Person person, final String slot) throws IOException {
        final MediaItem item = new MediaItem(RandomData.genAlpha(12), "chat/" + RandomData.genAlpha(6) + ".jpg",
                "Photo", null, "image/jpeg", 1L, slot, 0, LocalDateTime.now(), person.getId().getValue(), null,
                Boolean.FALSE);
        Assert.assertTrue(dao.saveMedia(item));
        return item;
    }
}
