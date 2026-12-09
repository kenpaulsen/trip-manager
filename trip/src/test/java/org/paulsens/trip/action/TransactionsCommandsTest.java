package org.paulsens.trip.action;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Person.Sex;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class TransactionsCommandsTest {
    final TransactionsCommands txCmds = new TransactionsCommands();
    final PersonCommands personCmds = new PersonCommands();

    /** The ledger table resolves per request and its delete link decodes by row position. */
    @Test
    public void getTransactionsSortedAnswersADeterministicMutableDateOrder() throws Exception {
        final Person.Id owner = createPerson();
        final LocalDateTime base = LocalDateTime.of(2026, 8, 1, 12, 0);
        for (final int day : new int[] {20, 5, 12}) {
            org.paulsens.trip.dynamo.DAO.getInstance().saveTransaction(new Transaction(
                    RandomData.genAlpha(8), owner, null, Transaction.Type.Tx,
                    Transaction.TransactionType.Bill, base.plusDays(day), 10f, "cat", "note"));
        }
        final List<Transaction> sorted = txCmds.getTransactionsSorted(owner);
        assertEquals(sorted.size(), 3);
        assertEquals(sorted.get(0).getTxDate(), base.plusDays(5));
        assertEquals(sorted.get(1).getTxDate(), base.plusDays(12));
        assertEquals(sorted.get(2).getTxDate(), base.plusDays(20));
        sorted.add(sorted.get(0));      // PrimeFaces sorts the value list in place: it must be mutable
        assertEquals(txCmds.getTransactionsSorted(null), List.of(), "Null user answers an empty list");
    }

    @Test
    public void getUserAmountReturnsNullWhenTxIsNull() {
        final Transaction tx = txCmds.getTransaction(Person.Id.from("foo"), null);
        final Float amount = txCmds.getUserAmount(tx);
        assertNull(amount);
    }

    @Test
    public void getUserAmountReturnsSplitValue() {
        final String sharedGroup = RandomData.genAlpha(8);
        final String cat = RandomData.genAlpha(9);
        final String note = RandomData.genAlpha(15);
        final float amount = -103.5f;
        final Person.Id p1 = createPerson();
        txCmds.saveGroupTxAs(TripFinanceGate.forCaller(TenancyFixtures::siteAdminCaller), sharedGroup, List.of(),
                Transaction.Type.Shared, Transaction.TransactionType.Bill,
                LocalDateTime.now(), amount, cat, note, TenancyFixtures.ledgerTripId(), null /* eventId */,
                p1, createPerson(), createPerson(), createPerson());
        // Membership is stamped on each row -- read it off any member's tx
        final Transaction memberTx = txCmds.getGroupTransactionForUser(p1, sharedGroup).orElse(null);
        final List<Person.Id> groupUsers = txCmds.getUserIdsForGroup(memberTx);
        assertEquals(groupUsers.size(), 4);
        final Transaction tx0 = txCmds.getGroupTransactionForUser(groupUsers.get(0), sharedGroup).orElse(null);
        assertEquals((float) txCmds.getUserAmount(tx0), amount / 4);
        final Transaction tx1 = txCmds.getGroupTransactionForUser(groupUsers.get(1), sharedGroup).orElse(null);
        assertEquals((float) txCmds.getUserAmount(tx1), amount / 4);
        final Transaction tx2 = txCmds.getGroupTransactionForUser(groupUsers.get(2), sharedGroup).orElse(null);
        assertEquals((float) txCmds.getUserAmount(tx2), amount / 4);
        final Transaction tx3 = txCmds.getGroupTransactionForUser(groupUsers.get(3), sharedGroup).orElse(null);
        assertEquals((float) txCmds.getUserAmount(tx3), amount / 4);
    }

    // ------------------------------------------------------------------ org (tenancy) stamping

    @Test
    public void savingAgainstAnOrgOwnedTripStampsTheOrg() {
        org.paulsens.trip.dynamo.FakeData.initFakeData();
        org.paulsens.trip.dynamo.FakeData.addFakeData();     // seeds faketrip with the CFPW org id
        final Transaction tx = new Transaction(createPerson(), null, null);
        assertTrue(txCmds.saveOnTrip(tx, fakeTrip(), true));
        assertEquals(tx.getOrgId(), org.paulsens.trip.dynamo.FakeData.CFPW_ORG_ID);
        assertEquals(DAO.getInstance().getBindings(txCmds.getBind().key(tx.getUserId().getValue(), tx.getTxId()),
                BindingType.TRANSACTION, BindingType.TRIP, Cached.NO), List.of(FakeData.FAKE_TRIP_ID),
                "and put on the trip's books");

        // A row already on a trip is saved with that trip and is not bound again.
        final Transaction kept = new Transaction(createPerson(), null, null);
        assertTrue(txCmds.saveOnTrip(kept, fakeTrip(), false));
        assertEquals(kept.getOrgId(), FakeData.CFPW_ORG_ID);
        assertEquals(DAO.getInstance().getBindings(txCmds.getBind().key(kept.getUserId().getValue(),
                kept.getTxId()), BindingType.TRANSACTION, BindingType.TRIP, Cached.NO), List.of());
    }

    private static Trip fakeTrip() {
        return DAO.getInstance().getTrip(FakeData.FAKE_TRIP_ID, Cached.NO).orElseThrow();
    }

    @Test
    public void orgStampingNeverReTenantsAndToleratesLegacyTrips() {
        org.paulsens.trip.dynamo.FakeData.initFakeData();
        org.paulsens.trip.dynamo.FakeData.addFakeData();
        final Transaction preTenanted = new Transaction(createPerson(), null, null);
        preTenanted.setOrgId("some-other-org");
        assertTrue(txCmds.saveOnTrip(preTenanted, fakeTrip(), false));
        assertEquals(preTenanted.getOrgId(), "some-other-org", "Re-saving never re-tenants a row");

        // A BLANK stored organization is none, on every door: it used to be kept as-is by two of the three.
        final Transaction blank = new Transaction(createPerson(), null, null);
        blank.setOrgId(" ");
        assertTrue(txCmds.saveOnTrip(blank, fakeTrip(), false));
        assertEquals(blank.getOrgId(), FakeData.CFPW_ORG_ID);

        final Transaction noTrip = new Transaction(createPerson(), null, null);
        assertTrue(txCmds.saveOnTrip(noTrip, null, true));
        assertNull(noTrip.getOrgId(), "No trip, no org: the migration backfills legacy rows");

        // The id-only form stamps the same way, from the trip read by its id.
        final Transaction byId = new Transaction(createPerson(), null, null);
        assertTrue(txCmds.saveTransaction(byId, FakeData.FAKE_TRIP_ID));
        assertEquals(byId.getOrgId(), FakeData.CFPW_ORG_ID);
        final Transaction byNoId = new Transaction(createPerson(), null, null);
        assertTrue(txCmds.saveTransaction(byNoId, "none"));
        assertNull(byNoId.getOrgId());

        final Transaction orgless = new Transaction(createPerson(), null, null);
        assertTrue(txCmds.saveOnTrip(orgless, Trip.builder().id(UUID.randomUUID().toString()).build(), false));
        assertNull(orgless.getOrgId());
    }

    @Test
    public void groupSavesStampEveryRowFromTheTrip() {
        org.paulsens.trip.dynamo.FakeData.initFakeData();
        org.paulsens.trip.dynamo.FakeData.addFakeData();
        final List<Person.Id> groupUsers = List.of(createPerson(), createPerson());
        assertTrue(txCmds.saveGroupTransaction(null, null, Transaction.Type.Shared,
                Transaction.TransactionType.Payment, LocalDateTime.now(), 100f, "Payment", "org stamp test",
                FakeData.FAKE_TRIP_ID, null, groupUsers));
        for (final Person.Id uid : groupUsers) {
            final Transaction row = txCmds.getTransactions(uid).get(0);
            assertEquals(row.getOrgId(), org.paulsens.trip.dynamo.FakeData.CFPW_ORG_ID,
                    "Every row of a group save carries the trip's org");
        }
    }

    // ------------------------------------------------------------------ a store order's rows (docs/store.md)

    /**
     * The rows a paid store order wrote are the order's, not anybody's to edit: every door a person reaches a row
     * through refuses one, with a sentence that names the order and says what to do instead, and nothing is
     * written. Asked BEFORE the trip rule, whose "choose a trip" is the wrong advice for a row that is on none.
     */
    @Test
    public void aStoreOrdersRowsAreRefusedByEveryEditAndDeleteDoor() {
        FakeData.initFakeData();
        FakeData.addFakeData();
        final Person buyer = TestPeople.savedPerson("storerow");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.buyGolden();
        final String number = flow.orderOf(paymentId).getOrderNumber();
        final String sentence = "This row belongs to store order " + number
                + ". Record a refund on the order instead.";
        final TripFinanceGate siteAdmin = TripFinanceGate.forCaller(TenancyFixtures::siteAdminCaller);
        final List<Transaction> before = flow.rowsOf(paymentId);
        assertEquals(before.size(), 2);

        for (final Transaction row : before) {
            assertEquals(TransactionsCommands.storeRowProblem(row), sentence);
            // The transaction page's Save, with a trip chosen and with none.
            for (final String tripId : new String[] {FakeData.FAKE_TRIP_ID, null, "none"}) {
                final Transaction edited = stored(row);
                edited.setAmount(1f);
                edited.setNote("edited by hand");
                assertEquals(growlOf(() -> txCmds.saveFromPage(siteAdmin, edited, tripId)),
                        "Not saved: " + sentence);
            }
            // Every delete affordance.
            assertEquals(growlOf(() -> txCmds.deleteForPerson(stored(row))), sentence);
            assertEquals(growlOf(() -> txCmds.deleteTransaction(stored(row))), sentence);
            assertEquals(growlOf(() -> txCmds.removeFromGroup(stored(row))), sentence);
            assertEquals(growlOf(() -> txCmds.deleteGroup(stored(row))), sentence);
        }
        assertEquals(flow.rowsOf(paymentId), before, "not one byte of either row changed");
        assertTrue(DAO.getInstance().getBindings(txCmds.getBind().key(buyer.getId().getValue(), paymentId + "-pay"),
                BindingType.TRANSACTION, BindingType.TRIP, Cached.NO).isEmpty(), "and neither was put on a trip");
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);

        // A row whose order cannot be read is still refused, named by the order's id.
        final Transaction orphan = stored(before.get(0));
        orphan.setStoreOrderId("20260101000000-gone");
        assertEquals(TransactionsCommands.storeRowProblem(orphan),
                "This row belongs to store order 20260101000000-gone. Record a refund on the order instead.");
        assertNull(TransactionsCommands.storeRowProblem(null));
    }

    /**
     * A store order's rows carry no group, so the group editor never finds one. Should one ever carry a group id,
     * the group doors hold the line too: the save is refused with the order's sentence, and no group delete
     * removes the row.
     */
    @Test
    public void theGroupDoorsNeverChangeOrDeleteAStoreRow() throws Exception {
        FakeData.initFakeData();
        FakeData.addFakeData();
        final Person buyer = TestPeople.savedPerson("storegroup");
        final String groupId = "store-group-" + TestPeople.unique();
        final Transaction row = new Transaction(UUID.randomUUID().toString(), buyer.getId(), groupId,
                Transaction.Type.Shared, Transaction.TransactionType.Bill, LocalDateTime.now(), -40f, "Store",
                "Store order 1209-TEST: 1 x Mug $40.00", List.of(buyer.getId()));
        row.setOrgId(FakeData.CFPW_ORG_ID);
        row.setStoreOrderId("20261209000000-none");
        assertTrue(DAO.getInstance().saveTransaction(row));
        final String sentence = "This row belongs to store order 20261209000000-none. Record a refund on the order "
                + "instead.";

        final TransactionsCommands.GroupSave save = txCmds.saveGroup(groupId, List.of(buyer.getId()),
                Transaction.Type.Shared, Transaction.TransactionType.Bill, LocalDateTime.now(), -10f, "Store", "x",
                FakeData.FAKE_TRIP_ID, null, List.of(buyer.getId()));
        assertFalse(save.saved());
        assertEquals(save.problem(), sentence);
        assertEquals(growlOf(() -> txCmds.saveGroupTransaction(groupId, List.of(buyer.getId()),
                Transaction.Type.Shared, Transaction.TransactionType.Bill, LocalDateTime.now(), -10f, "Store", "x",
                null, null, List.of(buyer.getId()))), "Not saved: " + sentence);
        assertEquals(growlOf(() -> txCmds.deleteForPerson(stored(row))), sentence);
        assertEquals(growlOf(() -> txCmds.deleteGroup(stored(row))), sentence);
        assertEquals(growlOf(() -> txCmds.removeFromGroup(stored(row))), sentence);
        // The group editor's "unselect everyone" and the delete by id reach the last line behind every delete.
        assertFalse(txCmds.deleteGroupById(groupId, List.of(buyer.getId())));
        assertFalse(txCmds.saveGroup(groupId, List.of(buyer.getId()), Transaction.Type.Shared,
                Transaction.TransactionType.Bill, LocalDateTime.now(), -10f, "Store", "x", null, null, List.of())
                .saved());
        assertEquals(stored(row), row, "the row is as it was written");
    }

    /**
     * The store's mark is never the page's to set: an ordinary row saved with a {@code storeOrderId} on the
     * page's copy is stored without one. And the trip rule is exactly what it was for every ordinary row: a new
     * one with no trip is still refused, with the trip rule's own sentence.
     */
    @Test
    public void anOrdinaryRowNeverTakesAStoreMarkAndStillNeedsItsTrip() {
        FakeData.initFakeData();
        FakeData.addFakeData();
        final TripFinanceGate siteAdmin = TripFinanceGate.forCaller(TenancyFixtures::siteAdminCaller);
        final Person traveler = TestPeople.savedPerson("ordinary");
        final Transaction forged = new Transaction(traveler.getId(), null, null);
        forged.setAmount(25f);
        forged.setStoreOrderId("20261209000000-forged");
        assertNull(TransactionsCommands.storeRowProblem(new Transaction(traveler.getId(), null, null)));
        assertTrue(txCmds.saveFromPage(siteAdmin, forged, FakeData.FAKE_TRIP_ID));
        assertNull(stored(forged).getStoreOrderId(), "dropped: the row is an ordinary one, on its trip");
        assertEquals(stored(forged).getOrgId(), FakeData.CFPW_ORG_ID);

        // Edited later with the mark on the page's copy again: still an ordinary row, still editable.
        final Transaction again = stored(forged);
        again.setAmount(30f);
        again.setStoreOrderId("20261209000000-forged");
        assertTrue(txCmds.saveFromPage(siteAdmin, again, FakeData.FAKE_TRIP_ID));
        assertNull(stored(forged).getStoreOrderId());
        assertEquals(stored(forged).getAmount(), 30f);
        assertTrue(txCmds.deleteForPerson(stored(forged)), "and deletable, as ever");

        // A new ordinary row with no trip: the trip rule, unchanged, whatever mark the page's copy carries.
        for (final String noTrip : new String[] {null, "", "none"}) {
            final Transaction tripless = new Transaction(traveler.getId(), null, null);
            tripless.setAmount(10f);
            tripless.setStoreOrderId("20261209000000-forged");
            assertEquals(growlOf(() -> txCmds.saveFromPage(siteAdmin, tripless, noTrip)),
                    "Not saved: " + TransactionsCommands.NEEDS_TRIP);
            assertNull(stored(tripless), "nothing is written");
        }
        assertEquals(TransactionsCommands.tripProblem(null, null, null), TransactionsCommands.NEEDS_TRIP);
    }

    private static Transaction stored(final Transaction tx) {
        return DAO.getInstance().getTransaction(tx.getUserId(), tx.getTxId(), Cached.NO).orElse(null);
    }

    /** The one line the page's growl shows for a command that must answer false. */
    private static String growlOf(final java.util.function.BooleanSupplier refused) {
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(refused.getAsBoolean());
            assertEquals(request.growls().size(), 1, request.growls().toString());
            return request.growls().get(0);
        }
    }

    private Person.Id createPerson() {
        final Person.Id id = Person.Id.newInstance();
        personCmds.savePerson(new Person(id, "preferredName", "first", "middle", "last", Sex.Female, LocalDate.now(),
                null, null, null, null, null, null, null, null, null, null));
        return id;
    }
}
