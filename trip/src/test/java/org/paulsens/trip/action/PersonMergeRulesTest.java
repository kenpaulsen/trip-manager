package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.mockito.Mockito;
import org.paulsens.trip.action.PersonInventory.Check;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonRemovalCommands.Outcome;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.CompositeKey;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.pay.LodgingBiller;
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
 * The merge rules the reviews of 2026-12-20 asked for: the choices besides the defaults, a stay the keeper already
 * has, a manager seat that needs an address, a merge run again after a stop, the refusals' links and labels, and
 * your own record.
 */
public class PersonMergeRulesTest {

    private DAO dao;
    private ChatCommands chat;
    private PersonRemovalCommands removal;

    @BeforeMethod
    public void setUp() {
        dao = DAO.getInstance();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final OrgCommands orgs = TenancyFixtures.asSiteAdmin();
        removal = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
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
        room(trip, keeper);
        final Reservation theirs = room(trip, dup);
        final Finding bed = removal.mergeInventory(dup.getId(), keeper.getId()).finding("ROOM:" + trip.getId());
        Assert.assertTrue(bed.isConflict());
        Assert.assertEquals(bed.getDefaultChoice(), PersonRemovalCommands.DROP);
        Assert.assertEquals(bed.getChoices().size(), 1, "no Give the bed: two stays at once bill a night twice");
        Assert.assertTrue(removal.merge(dup.getId(), keeper.getId(), RemovalFixtures.answered(
                removal.mergeInventory(dup.getId(), keeper.getId()), Map.of(), null), "merge", actor(keeper)).isOk());
        Assert.assertFalse(dao.getReservation(trip.getId(), theirs.getId(), Cached.NO).orElseThrow()
                .occupies(keeper.getId()), "the keeper did not get a second bed");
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
        Assert.assertEquals(seat.getCheck(), Check.SOLE_MANAGER, "a manager without an address refuses");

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

    /** Both billed for one bed: the refusal sends staff to the lodging page, where the fix lasts. */
    @Test
    public void aDoubleLodgingBillPointsAtTheReservation() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Billed org", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip trip = savedTrip("Billed trip", -40, -30, org, keeper, dup);
        final Reservation res = room(trip, keeper, dup);
        RemovalFixtures.lodgingBill(res, keeper, org, -450f);
        final Transaction theirs = RemovalFixtures.lodgingBill(res, dup, org, -300f);
        Assert.assertTrue(dao.saveBinding(CompositeKey.join(dup.getId().getValue(), theirs.getTxId()),
                BindingType.TRANSACTION, trip.getId(), BindingType.TRIP, true));
        final Finding billed = removal.mergeInventory(dup.getId(), keeper.getId())
                .finding("BILLED:" + LodgingBiller.billTxId(res.getId(), dup.getId()));
        Assert.assertEquals(billed.getFixUrl(), "/admin/lodging.jsf?trip=" + trip.getId());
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
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final OrgCommands orgs = TenancyFixtures.orgsFor(me);
        final PersonRemovalCommands mine = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
        final PersonInventory self = mine.inventory(me.getId());
        Assert.assertNotNull(self, "your own record is in your reach");
        Assert.assertEquals(self.finding("SELF").getCheck(), Check.REACH);
        Assert.assertNull(self.finding("REACH"));
        Assert.assertNotNull(self.finding("TRIP:" + trip.getId()), "the trips are listed too");
        Assert.assertFalse(mine.canRemove(me.getId()));
    }

    private MediaItem media(final Person person, final String slot) throws IOException {
        final MediaItem item = new MediaItem(RandomData.genAlpha(12), "chat/" + RandomData.genAlpha(6) + ".jpg",
                "Photo", null, "image/jpeg", 1L, slot, 0, LocalDateTime.now(), person.getId().getValue(), null,
                Boolean.FALSE);
        Assert.assertTrue(dao.saveMedia(item));
        return item;
    }
}
