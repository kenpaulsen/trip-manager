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
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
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

    private Person.Id createPerson() {
        final Person.Id id = Person.Id.newInstance();
        personCmds.savePerson(new Person(id, "preferredName", "first", "middle", "last", Sex.Female, LocalDate.now(),
                null, null, null, null, null, null, null, null, null, null));
        return id;
    }
}
