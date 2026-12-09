package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.action.LedgerCommands.Statement;
import org.paulsens.trip.action.LedgerCommands.TripGroup;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.store.OrderRefund;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.pay.Bills;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.store.InventoryModule;
import org.paulsens.trip.store.StoreModules;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The store's golden ledger test (docs/payments.md, "Store orders ride this pipeline"): the exact rows an order
 * writes, by id, sign, type, category and description, when it is paid and through every refund a processor can
 * report: a partial one, a second, a redelivery, a reversal, a full one. The store's {@code PaymentRecorderTest}.
 *
 * <p>The rule under all of it: an order's rows are at most four, they are rewritten in place and never added to,
 * and in EVERY state they net to exactly zero, so a buyer's balance with the organization is never moved by a
 * purchase or by its refund. The ledger's own invariants are asked in every state too.
 */
public class StoreLedgerGoldenTest {
    private static final String CFPW = FakeData.CFPW_ORG_ID;
    private static final SiteContext SHARED = SiteContext.shared("localhost");
    private static final LocalDateTime PAID = LocalDateTime.of(2026, 12, 9, 18, 30, 15);
    private static final LocalDateTime FIRST_REFUND = LocalDateTime.of(2026, 12, 12, 9, 0);
    private static final LocalDateTime SECOND_REFUND = LocalDateTime.of(2026, 12, 20, 14, 45);
    private static final LocalDateTime REVERSAL = LocalDateTime.of(2027, 1, 3, 8, 15);
    private static final LocalDateTime FULL_REFUND = LocalDateTime.of(2027, 1, 10, 16, 0);

    private final TransactionsCommands txCmds = new TransactionsCommands();

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @Test
    public void anOrdersRowsArePinnedThroughEveryRefundAndAlwaysNetToZero() {
        final Person buyer = TestPeople.savedPerson("golden");
        final StoreFlow flow = StoreFlow.of(buyer).at(PAID);
        final String paymentId = flow.buyGolden();
        final Payment payment = flow.payment(paymentId);
        final String orderRef = payment.getOrderRef();
        final String capture = payment.getCaptureId();
        final String number = flow.orderOf(paymentId).getOrderNumber();
        final String orderId = flow.orderOf(paymentId).getOrderId();
        final String billNote = "Store order " + number + ": 2 x Pilgrim Hoodie (M / Navy) $84.00; "
                + "1 x Olive Wood Rosary $18.00; 1 x Trip Journal $14.95; "
                + "sales tax (Texas state and local sales tax 8.25%) $9.65";
        final String payNote = "Test Processor (id #" + capture + ") Payment of $126.60 "
                + "(CFPW covered the $5.09 Test Processor fee) to CFPW";

        // ---- paid: the payment's row and the order's Bill.
        List<Transaction> rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), 2);
        assertRow(rows.get(0), paymentId + "-bill", -12660L, Transaction.TransactionType.Bill, "Store", billNote,
                orderId);
        assertRow(rows.get(1), paymentId + "-pay", 12660L, Transaction.TransactionType.Payment, "Payment", payNote,
                orderId);
        assertOrder(flow.orderOf(paymentId), OrderStatus.NEW, 0L, 0L, List.of());
        assertNetsToZero(flow, paymentId, 2);

        // ---- a PARTIAL refund of $42.00 (one hoodie): the two refund rows, equal and opposite.
        flow.at(FIRST_REFUND);
        assertEquals(flow.payments().fakeRefund(orderRef, 4200L).getStatus(), "refunded");
        rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), 4);
        assertRow(rows.get(0), paymentId + "-bill", -12660L, Transaction.TransactionType.Bill, "Store", billNote,
                orderId);
        assertRow(rows.get(1), paymentId + "-billrefund", 4200L, Transaction.TransactionType.Bill, "Store",
                "Store order " + number + ": refund of $42.00 (partial, of the $126.60 order)", orderId);
        assertRow(rows.get(2), paymentId + "-pay", 12660L, Transaction.TransactionType.Payment, "Payment", payNote,
                orderId);
        assertRow(rows.get(3), paymentId + "-refund", -4200L, Transaction.TransactionType.Payment, "Refund",
                "Test Processor (id #" + capture + ") Refund of $42.00 (partial, of the $126.60 payment) from CFPW",
                orderId);
        // The tax reversed is the refund's share: round(4200 x 965 / 12660) = round(320.14).
        final OrderRefund first = new OrderRefund(FIRST_REFUND, 4200L, 320L);
        assertOrder(flow.orderOf(paymentId), OrderStatus.PARTIALLY_REFUNDED, 4200L, 320L, List.of(first));
        assertEquals(flow.payment(paymentId).getRefundedCents(), 4200L);
        assertNetsToZero(flow, paymentId, 4);

        // ---- a SECOND partial ($18.00 more, $60.00 in all): the SAME two rows at the cumulative figure.
        flow.at(SECOND_REFUND);
        assertEquals(flow.payments().fakeRefund(orderRef, 6000L).getStatus(), "refunded");
        rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), 4, "rewritten in place: never a third pair");
        assertRow(rows.get(1), paymentId + "-billrefund", 6000L, Transaction.TransactionType.Bill, "Store",
                "Store order " + number + ": refund of $60.00 (partial, of the $126.60 order)", orderId);
        assertRow(rows.get(3), paymentId + "-refund", -6000L, Transaction.TransactionType.Payment, "Refund",
                "Test Processor (id #" + capture + ") Refund of $60.00 (partial, of the $126.60 payment) from CFPW",
                orderId);
        // round(6000 x 965 / 12660) = round(457.35) = 457: this refund's own part is the difference, 137.
        final OrderRefund second = new OrderRefund(SECOND_REFUND, 1800L, 137L);
        assertOrder(flow.orderOf(paymentId), OrderStatus.PARTIALLY_REFUNDED, 6000L, 457L, List.of(first, second));
        assertNetsToZero(flow, paymentId, 4);

        // ---- the event is delivered again, days later: nothing moves and nothing is dated.
        final StoreOrder beforeRedelivery = flow.orderOf(paymentId);
        final List<Transaction> rowsBeforeRedelivery = flow.rowsOf(paymentId);
        flow.at(SECOND_REFUND.plusDays(2));
        assertEquals(flow.payments().refundFromWebhook(paymentId).getStatus(), "refunded");
        assertEquals(flow.orderOf(paymentId), beforeRedelivery, "the order row was not written at all");
        rows = flow.rowsOf(paymentId);
        // The order's three rows are compared before they are written, so they are untouched, dates and all; the
        // recorder's refund row is a put on every pass (docs/payments.md, "Idempotency"), the same amount and words.
        assertEquals(rows.subList(0, 3), rowsBeforeRedelivery.subList(0, 3));
        assertEquals(rows.get(3).getAmount(), rowsBeforeRedelivery.get(3).getAmount());
        assertEquals(rows.get(3).getNote(), rowsBeforeRedelivery.get(3).getNote());
        assertNetsToZero(flow, paymentId, 4);

        // ---- the processor takes the second refund back ($42.00 in all again): a NEGATIVE dated entry.
        flow.at(REVERSAL);
        assertEquals(flow.payments().fakeRefund(orderRef, 4200L).getStatus(), "refunded");
        rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), 4);
        assertRow(rows.get(1), paymentId + "-billrefund", 4200L, Transaction.TransactionType.Bill, "Store",
                "Store order " + number + ": refund of $42.00 (partial, of the $126.60 order)", orderId);
        assertRow(rows.get(3), paymentId + "-refund", -4200L, Transaction.TransactionType.Payment, "Refund",
                "Test Processor (id #" + capture + ") Refund of $42.00 (partial, of the $126.60 payment) from CFPW",
                orderId);
        final OrderRefund reversal = new OrderRefund(REVERSAL, -1800L, -137L);
        assertOrder(flow.orderOf(paymentId), OrderStatus.PARTIALLY_REFUNDED, 4200L, 320L,
                List.of(first, second, reversal));
        assertNetsToZero(flow, paymentId, 4);

        // ---- the FULL refund: everything back, the tax with it, and the stock released once.
        flow.at(FULL_REFUND);
        final InventoryModule inventory = Mockito.mock(InventoryModule.class);
        try (MockedStatic<StoreModules> modules = Mockito.mockStatic(StoreModules.class, Mockito.CALLS_REAL_METHODS)) {
            modules.when(() -> StoreModules.inventory(ArgumentMatchers.any())).thenReturn(inventory);
            assertEquals(flow.payments().fakeRefund(orderRef, 12660L).getStatus(), "refunded");
            Mockito.verify(inventory, Mockito.times(1)).release(CFPW, orderId);
            // Delivered twice: still refunded in full, and nothing is released a second time.
            assertEquals(flow.payments().refundFromWebhook(paymentId).getStatus(), "refunded");
            Mockito.verify(inventory, Mockito.times(1)).release(CFPW, orderId);
        }
        rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), 4);
        assertRow(rows.get(0), paymentId + "-bill", -12660L, Transaction.TransactionType.Bill, "Store", billNote,
                orderId);
        assertRow(rows.get(1), paymentId + "-billrefund", 12660L, Transaction.TransactionType.Bill, "Store",
                "Store order " + number + ": refund of $126.60", orderId);
        assertRow(rows.get(2), paymentId + "-pay", 12660L, Transaction.TransactionType.Payment, "Payment", payNote,
                orderId);
        assertRow(rows.get(3), paymentId + "-refund", -12660L, Transaction.TransactionType.Payment, "Refund",
                "Test Processor (id #" + capture + ") Refund of $126.60 from CFPW", orderId);
        final OrderRefund rest = new OrderRefund(FULL_REFUND, 8460L, 645L);
        assertOrder(flow.orderOf(paymentId), OrderStatus.REFUNDED, 12660L, 965L,
                List.of(first, second, reversal, rest));
        assertEquals(flow.orderOf(paymentId).getNetCents(), 0L);
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.RECORDED, "a refund never moves the state");
        assertEquals(flow.payment(paymentId).getTxIds(), List.of(paymentId + "-pay", paymentId + "-refund"));
        assertNetsToZero(flow, paymentId, 4);
        assertEquals(flow.sent().size(), 2, "a refund mails nobody: only the order's own two mails went out");
    }

    /**
     * A refund the processor reverses entirely (a bank refund that failed): the two refund rows stay, at $0.00,
     * so the ledger shows what happened; the order is no longer refunded and goes back to where its pickup stood.
     */
    @Test
    public void aRefundReversedToNothingLeavesBothRowsAtZeroAndTheOrderAsItWas() throws IOException {
        final Person buyer = TestPeople.savedPerson("reversed");
        final StoreFlow flow = StoreFlow.of(buyer).at(PAID);
        final String paymentId = flow.buyGolden();
        final String orderRef = flow.payment(paymentId).getOrderRef();
        final String capture = flow.payment(paymentId).getCaptureId();
        // The order was handed over before the refund: that is the status a reversal must give back.
        final StoreOrder handedOver = flow.orderOf(paymentId);
        handedOver.setStatus(OrderStatus.PICKED_UP);
        handedOver.setReadyAt(PAID.plusDays(1));
        handedOver.setPickedUpAt(PAID.plusDays(2));
        assertTrue(DAO.getInstance().saveStoreOrder(handedOver));

        flow.at(FIRST_REFUND);
        assertEquals(flow.payments().fakeRefund(orderRef, 12660L).getStatus(), "refunded");
        assertEquals(flow.orderOf(paymentId).getStatus(), OrderStatus.REFUNDED);
        assertNetsToZero(flow, paymentId, 4);

        flow.at(REVERSAL);
        assertEquals(flow.payments().fakeRefund(orderRef, 0L).getStatus(), "refunded");

        final List<Transaction> rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), 4, "money rows are never destroyed");
        final StoreOrder order = flow.orderOf(paymentId);
        assertRow(rows.get(1), paymentId + "-billrefund", 0L, Transaction.TransactionType.Bill, "Store",
                "Store order " + order.getOrderNumber() + ": refund reversed", order.getOrderId());
        assertRow(rows.get(3), paymentId + "-refund", 0L, Transaction.TransactionType.Payment, "Refund",
                "Test Processor (id #" + capture + ") Refund of $0.00 (the refund was reversed by the processor) "
                        + "from CFPW", order.getOrderId());
        assertOrder(order, OrderStatus.PICKED_UP, 0L, 0L, List.of(new OrderRefund(FIRST_REFUND, 12660L, 965L),
                new OrderRefund(REVERSAL, -12660L, -965L)));
        assertEquals(flow.payment(paymentId).getRefundedCents(), 0L);
        assertNetsToZero(flow, paymentId, 4);

        // Nothing refunded and nothing noted: the next delivery has nothing to do.
        assertEquals(flow.payments().refundFromWebhook(paymentId).getStatus(), "unchanged");
        assertEquals(flow.orderOf(paymentId), order);
    }

    /** An order that was only made ready goes back to READY_FOR_PICKUP, and a new one to NEW. */
    @Test
    public void aReversedRefundGivesAnOrderBackThePickupStatusItsTimestampsName() throws IOException {
        final Person buyer = TestPeople.savedPerson("ready");
        final StoreFlow flow = StoreFlow.of(buyer).at(PAID);
        final String readyId = flow.buyGolden();
        final StoreOrder ready = flow.orderOf(readyId);
        ready.setStatus(OrderStatus.READY_FOR_PICKUP);
        ready.setReadyAt(PAID.plusDays(1));
        assertTrue(DAO.getInstance().saveStoreOrder(ready));
        final String newId = flow.buyGolden();

        for (final String paymentId : List.of(readyId, newId)) {
            final String orderRef = flow.payment(paymentId).getOrderRef();
            assertEquals(flow.payments().fakeRefund(orderRef, 100L).getStatus(), "refunded");
            assertEquals(flow.orderOf(paymentId).getStatus(), OrderStatus.PARTIALLY_REFUNDED);
            assertEquals(flow.orderOf(paymentId).getRefundedTaxCents(), 8L, "round(100 x 965 / 12660) = 7.6");
            assertEquals(flow.payments().fakeRefund(orderRef, 0L).getStatus(), "refunded");
        }
        assertEquals(flow.orderOf(readyId).getStatus(), OrderStatus.READY_FOR_PICKUP);
        assertEquals(flow.orderOf(newId).getStatus(), OrderStatus.NEW);
    }

    // ------------------------------------------------------------------ what every state is held to

    private static void assertRow(final Transaction row, final String txId, final long signedCents,
            final Transaction.TransactionType txType, final String category, final String note,
            final String orderId) {
        assertEquals(row.getTxId(), txId);
        assertEquals(Bills.cents(row.getAmount()), signedCents, txId);
        assertEquals(row.getTxType(), txType, txId);
        assertEquals(row.getType(), Transaction.Type.Tx, txId);
        assertEquals(row.getCategory(), category, txId);
        assertEquals(row.getNote(), note);
        assertEquals(row.getOrgId(), CFPW, txId);
        assertEquals(row.getStoreOrderId(), orderId, txId);
        assertFalse(Boolean.TRUE.equals(row.getDeleted()), txId);
    }

    private static void assertOrder(final StoreOrder order, final OrderStatus status, final long refundedCents,
            final long refundedTaxCents, final List<OrderRefund> refunds) {
        assertEquals(order.getStatus(), status);
        assertEquals(order.getRefundedCents(), refundedCents);
        assertEquals(order.getRefundedTaxCents(), refundedTaxCents);
        assertEquals(order.getRefunds(), refunds);
        assertEquals(order.getRefunds().stream().mapToLong(OrderRefund::getCents).sum(), refundedCents,
                "the dated entries add up to the cumulative figure");
        assertEquals(order.getRefunds().stream().mapToLong(OrderRefund::getTaxCents).sum(), refundedTaxCents);
        assertEquals(order.getTotalCents(), StoreFlow.GOLDEN_TOTAL, "the sale itself never changes");
        assertEquals(order.getTaxCents(), StoreFlow.GOLDEN_TAX);
    }

    /**
     * The order's rows add up to exactly nothing, the buyer's balance with CFPW is exactly zero, the statement
     * shows them as ONE "Store purchases" group that asks for no payment, and the ledger's two invariants hold
     * (every row in exactly one statement; the per-organization balances add up to the org-blind one).
     */
    private void assertNetsToZero(final StoreFlow flow, final String paymentId, final int rowCount) {
        final Person.Id buyer = flow.buyer().getId();
        final List<Transaction> rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), rowCount);
        assertEquals(rows.stream().mapToLong(row -> Bills.cents(row.getAmount())).sum(), 0L);
        assertEquals(txCmds.getBalance(buyer), 0.0, 1e-9);
        final LedgerCommands ledger = new LedgerCommands(() -> TenancyFixtures.callerFor(flow.buyer()));
        final Statement statement = TenancyFixtures.onSite(SHARED, () -> ledger.statement(List.of(buyer), CFPW));
        assertEquals(statement.balanceCents(), 0L);
        assertEquals(statement.rowCount(), rowCount);
        assertEquals(statement.trips().size(), 1);
        final TripGroup group = statement.trips().get(0);
        assertTrue(group.store());
        assertEquals(group.title(), "Store purchases");
        assertEquals(group.balanceCents(), 0L);
        assertFalse(group.payableInApp());
        assertFalse(group.coveredByCredit());
        assertFalse(group.payOffered());
        assertTrue(group.rows().stream().allMatch(LedgerCommands.Row::storeRow));
        LedgerCommandsTest.assertAddsUpAndEveryRowIsShownOnce(ledger, buyer, txCmds.getTransactions(buyer),
                txCmds.getBalance(buyer));
        final List<Transaction> reach = TenancyFixtures.onSite(SHARED, () -> txCmds.getTransactions(buyer));
        final double orgBlind = TenancyFixtures.onSite(SHARED, () -> txCmds.getBalance(buyer));
        TenancyFixtures.runOnSite(SHARED,
                () -> LedgerCommandsTest.assertAddsUpAndEveryRowIsShownOnce(ledger, buyer, reach, orgBlind));
    }

    /**
     * A store Bill is written with its organization and its order or not at all: a row on no trip gets neither
     * from the save, and one written without them would be in no organization's statement.
     */
    @Test
    public void aStoreBillWithNoOrganizationOrNoOrderIsRefusedNotWrittenUnstamped() {
        final Person buyer = TestPeople.savedPerson("unstamped");
        final TransactionsCommands ledger = new TransactionsCommands();
        final String txId = "unstamped-" + buyer.getId().getValue() + "-bill";
        for (final String[] home : new String[][] {{null, "order"}, {" ", "order"}, {FakeData.CFPW_ORG_ID, null},
                {FakeData.CFPW_ORG_ID, ""}}) {
            Assert.expectThrows(IllegalStateException.class, () -> Bills.applyForOrg(ledger, txId, buyer.getId(),
                    -1000L, "Store", "Store order X: 1 x Mug $10.00", home[0], home[1]));
        }
        assertTrue(ledger.getTransactions(buyer.getId()).isEmpty(), "nothing was written");

        // A zero for a row that was never written writes nothing; a row that exists is rewritten, never removed.
        Bills.applyForOrg(ledger, txId, buyer.getId(), 0L, "Store", "nothing", FakeData.CFPW_ORG_ID, "order-1");
        assertTrue(ledger.getTransactions(buyer.getId()).isEmpty());
        Bills.applyForOrg(ledger, txId, buyer.getId(), -1000L, "Store", "billed", FakeData.CFPW_ORG_ID, "order-1");
        Bills.applyForOrg(ledger, txId, buyer.getId(), 0L, "Store", "reversed", FakeData.CFPW_ORG_ID, "order-1");
        final List<Transaction> rows = ledger.getTransactions(buyer.getId());
        assertEquals(rows.size(), 1);
        assertEquals(Bills.cents(rows.get(0).getAmount()), 0L);
        assertEquals(rows.get(0).getNote(), "reversed");
        assertEquals(rows.get(0).getOrgId(), FakeData.CFPW_ORG_ID);
        assertEquals(rows.get(0).getStoreOrderId(), "order-1");
    }
}
