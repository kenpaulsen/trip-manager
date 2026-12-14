package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.store.OrderRefund;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.pay.Bills;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.InventoryModule;
import org.paulsens.trip.store.StoreModules;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * A store's paid orders (docs/store.md, "StoreOrders"): who reads which order, with one organization's orders
 * never on another's list; how an order says it was paid; the staff's hand-entered refund, which writes what a
 * processor's refund writes and moves no money; and two refund writers that interleave and still converge.
 */
public class StoreOrdersTest {
    private static final String CFPW = FakeData.CFPW_ORG_ID;

    private final TransactionsCommands txCmds = new TransactionsCommands();

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ reads

    @Test
    public void myOrdersListsOnlyTheCallersOrdersWithThatOrganizationNewestFirst() {
        final Person buyer = TestPeople.savedPerson("lists");
        final Person someoneElse = TestPeople.savedPerson("other");
        final TestShops.Shop shop = TestShops.open("Elsewhere");
        final StoreFlow flow = StoreFlow.of(buyer);
        // Bought out of order, so "newest first" is the list's doing and not the order they were written in.
        final String middle = flow.at(LocalDateTime.of(2026, 11, 2, 10, 0)).buyGolden();
        final String oldest = flow.at(LocalDateTime.of(2026, 10, 1, 10, 0)).buyGolden();
        final String newest = flow.at(LocalDateTime.of(2026, 12, 3, 10, 0)).buyGolden();
        final String elsewhere = flow.start(shop.orgId(), List.of(new CartLine(shop.mugVariantId(), 2)), 2200L)
                .getPaymentId();
        assertEquals(flow.checkout().complete(shop.orgId(), elsewhere, null).getStatus(), "recorded");
        StoreFlow.of(someoneElse).buyGolden();

        assertEquals(flow.orders().myOrders(CFPW).stream().map(StoreOrder::getPaymentId).toList(),
                List.of(newest, middle, oldest));
        assertTrue(flow.orders().myOrders(CFPW).stream().allMatch(order -> CFPW.equals(order.getOrgId())
                && buyer.getId().equals(order.getBuyerId())));
        assertEquals(flow.orders().myOrders(shop.orgId()).stream().map(StoreOrder::getPaymentId).toList(),
                List.of(elsewhere), "and the other organization's list holds only its own");
        assertEquals(DAO.getInstance().getStoreOrdersOfBuyer(buyer.getId()).size(), 4,
                "the index spans organizations, which is why the bean narrows it");

        assertTrue(flow.orders().myOrders(FakeData.ACME_ORG_ID).isEmpty(), "never bought there");
        assertTrue(flow.orders().myOrders(null).isEmpty());
        assertTrue(flow.orders().myOrders(" ").isEmpty());
        assertTrue(new StoreOrders(StoreOrdersTest::nobody).myOrders(CFPW).isEmpty(), "nobody signed in");
        assertEquals(StoreFlow.of(someoneElse).orders().myOrders(CFPW).size(), 1, "each person's own");
    }

    @Test
    public void anOrderIsReadByItsBuyerAndTheStoresManagersAndNobodyElse() {
        final Person buyer = TestPeople.savedPerson("reads");
        final Person stranger = TestPeople.savedPerson("stranger");
        final Person otherManager = TestPeople.savedPerson("othermgr");
        final TestShops.Shop shop = TestShops.open("Neighbor", otherManager);
        assertTrue(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(shop.orgId(), otherManager.getId(),
                PrivilegeCommands.STORE_ADMIN));
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.buyGolden();
        final StoreOrder order = flow.orderOf(paymentId);
        final String orderId = order.getOrderId();

        assertEquals(flow.orders().order(CFPW, orderId), order, "its buyer");
        final StoreOrders kens = StoreFlow.of(StoreFlow.ken()).orders();
        assertEquals(kens.order(CFPW, orderId), order, "CFPW's Store Admin");
        assertEquals(StoreFlow.as(buyer, TenancyFixtures::siteAdminCaller).orders().order(CFPW, orderId), order,
                "a site administrator manages any available store");
        assertNull(StoreFlow.of(stranger).orders().order(CFPW, orderId), "a stranger");
        final StoreOrders neighbor = StoreFlow.of(otherManager).orders();
        assertTrue(new StoreAccess(() -> TenancyFixtures.callerFor(otherManager)).canManageStore(shop.orgId()));
        assertNull(neighbor.order(CFPW, orderId), "another organization's manager");
        assertNull(neighbor.order(shop.orgId(), orderId), "nor by asking under their own organization");
        assertNull(flow.orders().order(shop.orgId(), orderId), "the right order under the wrong organization");
        assertNull(flow.orders().order(CFPW, "20260101000000-no-such-order"));
        assertNull(new StoreOrders(StoreOrdersTest::nobody).order(CFPW, orderId), "nobody signed in");

        // How it was paid, for the same readers only.
        final String paid = "Test Processor (id #" + flow.payment(paymentId).getCaptureId() + "), "
                + DateTimeFormatter.ofPattern("M/d/yyyy").format(LocalDate.now());
        assertEquals(flow.orders().paidWith(order), paid);
        assertEquals(kens.paidWith(order), paid);
        assertEquals(StoreFlow.of(stranger).orders().paidWith(order), "");
        assertEquals(neighbor.paidWith(order), "");
        assertEquals(flow.orders().paidWith(null), "");
        assertEquals(flow.orders().paidWith(StoreOrder.builder().orgId(CFPW).buyerId(buyer.getId()).build()), "",
                "an order naming no payment");
    }

    /** A payment is never described on the strength of an id alone: it must be the one that wrote this order. */
    @Test
    public void paidWithAnswersNothingForAPaymentThatIsNotTheOrdersOrCannotBeRead() {
        final Person buyer = TestPeople.savedPerson("paidwith");
        final StoreFlow flow = StoreFlow.of(buyer);
        final StoreOrder first = flow.orderOf(flow.buyGolden());
        final StoreOrder second = flow.orderOf(flow.buyGolden());
        final StoreOrder forged = StoreOrder.builder().orderId(first.getOrderId()).orgId(CFPW)
                .buyerId(buyer.getId()).paymentId(second.getPaymentId()).build();
        assertEquals(flow.orders().paidWith(forged), "", "another order's payment");
        final StoreOrder otherOrg = StoreOrder.builder().orderId(first.getOrderId()).orgId(FakeData.ACME_ORG_ID)
                .buyerId(buyer.getId()).paymentId(first.getPaymentId()).build();
        assertEquals(flow.orders().paidWith(otherOrg), "", "the payment is another organization's");
        final StoreOrder gone = StoreOrder.builder().orderId(first.getOrderId()).orgId(CFPW)
                .buyerId(buyer.getId()).paymentId("no-such-payment").build();
        assertEquals(flow.orders().paidWith(gone), "");

        // Kept for the request: a page that asks twice reads the payment once.
        final StoreOrders staff = StoreFlow.of(StoreFlow.ken()).orders();
        final DAO counting = Mockito.spy(DAO.getInstance());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS);
                StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            statics.when(DAO::getInstance).thenReturn(counting);
            assertFalse(flow.orders().paidWith(first).isEmpty());
            assertEquals(flow.orders().paidWith(first), flow.orders().paidWith(first));
            assertTrue(staff.canRecordRefund(first) && staff.canRecordRefund(first));
            Mockito.verify(counting, Mockito.times(2)).getPayment(first.getPaymentId());
            assertTrue(request.growls().isEmpty());
        }
        // A store that cannot be read is a blank and a "no", never an error on the order page.
        final DAO failing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IllegalStateException("RequestId 7f3a: throttled")).when(failing)
                .getPayment(ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(failing);
            assertEquals(flow.orders().paidWith(first), "");
            assertFalse(staff.canRecordRefund(first));
        }
    }

    // ------------------------------------------------------------------ the staff's "Record a refund"

    /**
     * Two staff open the order while it shows nothing refunded, and each enters the same $42 refund they saw in
     * the processor's console. The first is recorded; the second, made from the figure its page showed before
     * the first was saved, is refused instead of being added on top (which would read the order as fully
     * refunded and reverse all its tax).
     */
    @Test
    public void aRefundEnteredFromAFigureThatHasMovedSinceIsRefusedNotAddedTwice() {
        final Person buyer = TestPeople.savedPerson("twice");
        final StoreFlow sale = StoreFlow.of(buyer).at(LocalDateTime.of(2026, 12, 9, 18, 30, 15));
        final String paymentId = sale.buyGolden();
        final StoreOrder order = sale.orderOf(paymentId);
        final StoreFlow staff = StoreFlow.of(StoreFlow.ken()).at(LocalDateTime.of(2026, 12, 12, 9, 0));
        final long bothPagesShowed = order.getRefundedCents();

        assertTrue(staff.orders().recordRefund(CFPW, order.getOrderId(), bothPagesShowed, 4200L, "staffer A"));
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(staff.orders().recordRefund(CFPW, order.getOrderId(), bothPagesShowed, 4200L, "staffer B"));
            assertEquals(request.growls(), List.of("The refund was not recorded: " + CHANGED));
        }
        final StoreOrder stored = sale.orderOf(paymentId);
        assertEquals(stored.getRefundedCents(), 4200L, "the refund is counted once");
        assertEquals(stored.getStatus(), OrderStatus.PARTIALLY_REFUNDED);
        assertEquals(stored.getRefunds().size(), 1);
        assertEquals(sale.payment(paymentId).getRefundedCents(), 4200L);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
        // Entered again from the figure a fresh page shows, a real second refund is taken.
        assertTrue(staff.orders().recordRefund(CFPW, order.getOrderId(), 4200L, 1800L, "the rosary too"));
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 6000L);
    }

    /**
     * A store error after the order and the ledger took the refund but before the payment did leaves the two
     * apart. An entry made from the order's figure is not added on top of the payment's lower one: the payment is
     * brought up to the order and the person is asked to look again; a refund entered after that is added once.
     */
    @Test
    public void aRefundHalfWrittenByAStoreErrorIsRepairedNotRebasedWhenEnteredAgain() throws IOException {
        final Person buyer = TestPeople.savedPerson("halfway");
        final StoreFlow sale = StoreFlow.of(buyer).at(LocalDateTime.of(2026, 12, 9, 18, 30, 15));
        final String paymentId = sale.buyGolden();
        final StoreOrder order = sale.orderOf(paymentId);
        final StoreFlow staff = StoreFlow.of(StoreFlow.ken()).at(LocalDateTime.of(2026, 12, 12, 9, 0));

        final DAO failing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IOException("the payments table answered 500")).when(failing)
                .replacePaymentIfUnchanged(ArgumentMatchers.any(), ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(failing);
            assertFalse(staff.orders().recordRefund(CFPW, order.getOrderId(), 0L, 4200L, "the hoodie"));
        }
        assertEquals(seen(CFPW, order.getOrderId()), 4200L, "the order took it, so a page opened now shows it");
        assertEquals(sale.payment(paymentId).getRefundedCents(), 0L, "the payment did not take it");

        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(staff.orders().recordRefund(CFPW, order.getOrderId(), 4200L, 1800L, "the rosary"),
                    "a different refund entered while the two disagree is not rebased on the payment's figure");
            assertEquals(request.growls(), List.of("The refund was not recorded: " + CHANGED));
        }
        assertEquals(sale.payment(paymentId).getRefundedCents(), 4200L, "the payment was brought up to the order");
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 4200L, "and the order was not lowered");

        assertTrue(staff.orders().recordRefund(CFPW, order.getOrderId(), seen(CFPW, order.getOrderId()), 1800L,
                "the rosary"), "entered again from a page opened now");
        final StoreOrder stored = sale.orderOf(paymentId);
        assertEquals(stored.getRefundedCents(), 6000L, "both refunds, each counted once");
        assertEquals(sale.payment(paymentId).getRefundedCents(), 6000L);
        assertEquals(stored.getRefunds().stream().mapToLong(OrderRefund::getCents).sum(), 6000L,
                "the dated refunds add up to the two refunds");
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
    }

    /**
     * The other refund finishes after this entry passed every check on the page but before its payment read:
     * the order, read after the payment, has moved, so the entry is refused instead of being added on top.
     */
    @Test
    public void aRefundThatLandsJustBeforeThePaymentReadIsNotAddedTwice() {
        final Person buyer = TestPeople.savedPerson("justbefore");
        final StoreFlow sale = StoreFlow.of(buyer);
        final String paymentId = sale.buyGolden();
        final StoreOrder order = sale.orderOf(paymentId);
        final StoreFlow staff = StoreFlow.of(StoreFlow.ken());
        final long shown = seen(CFPW, order.getOrderId());

        final DAO racing = Mockito.spy(DAO.getInstance());
        final AtomicBoolean once = new AtomicBoolean();
        final Runnable other = () -> assertTrue(staff.orders().recordRefund(CFPW, order.getOrderId(), shown, 4200L,
                "entered on the other page"));
        Mockito.doAnswer(call -> otherFirst(call, once, other)).when(racing).getPaymentStored(paymentId);
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(racing);
            assertFalse(staff.orders().recordRefund(CFPW, order.getOrderId(), shown, 4200L, "entered on this page"));
        }
        assertEquals(sale.payment(paymentId).getRefundedCents(), 4200L, "one refund, not two");
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 4200L);
        assertEquals(sale.orderOf(paymentId).getStatus(), OrderStatus.PARTIALLY_REFUNDED);
    }

    /** Runs {@code other} to completion the first time only, then answers the real read. */
    private static Object otherFirst(final InvocationOnMock call, final AtomicBoolean once, final Runnable other)
            throws Throwable {
        if (once.compareAndSet(false, true)) {
            other.run();
        }
        return call.callRealMethod();
    }

    @Test
    public void aStoreManagerRecordsARefundThatWritesAProcessorRefundsRowsAndMovesNoMoney() {
        final Person buyer = TestPeople.savedPerson("refund");
        final StoreFlow sale = StoreFlow.of(buyer).at(LocalDateTime.of(2026, 12, 9, 18, 30, 15));
        final String paymentId = sale.buyGolden();
        final StoreOrder order = sale.orderOf(paymentId);
        final String capture = sale.payment(paymentId).getCaptureId();
        final Person ken = StoreFlow.ken();
        final StoreFlow staff = StoreFlow.of(ken).at(LocalDateTime.of(2026, 12, 12, 9, 0));
        assertTrue(staff.orders().canRecordRefund(order));

        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertTrue(staff.orders().recordRefund(CFPW, order.getOrderId(), seen(CFPW, order.getOrderId()), 4200L,
                    " one hoodie came back "));
            assertEquals(request.growls(), List.of("A refund of $42.00 is recorded on order " + order.getOrderNumber()
                    + ". Recording it moved no money: refund the buyer through your payment processor, or in "
                    + "person, if you have not yet."));
        }
        // The same four rows a processor's refund leaves (StoreLedgerGoldenTest pins those).
        List<Transaction> rows = sale.rowsOf(paymentId);
        assertEquals(rows.stream().map(Transaction::getTxId).toList(), List.of(paymentId + "-bill",
                paymentId + "-billrefund", paymentId + "-pay", paymentId + "-refund"));
        assertEquals(rows.get(1).getAmount(), 42.00f);
        assertEquals(rows.get(1).getNote(), "Store order " + order.getOrderNumber()
                + ": refund of $42.00 (partial, of the $126.60 order)");
        assertEquals(rows.get(1).getCategory(), "Store");
        assertEquals(rows.get(3).getAmount(), -42.00f);
        assertEquals(rows.get(3).getNote(), "Test Processor (id #" + capture
                + ") Refund of $42.00 (partial, of the $126.60 payment) from CFPW");
        assertEquals(rows.get(3).getCategory(), "Refund");
        assertTrue(rows.stream().allMatch(row -> order.getOrderId().equals(row.getStoreOrderId())
                && CFPW.equals(row.getOrgId())));
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9, "the buyer owes nothing and is owed nothing");
        StoreOrder stored = sale.orderOf(paymentId);
        assertEquals(stored.getStatus(), OrderStatus.PARTIALLY_REFUNDED);
        assertEquals(stored.getRefundedCents(), 4200L);
        assertEquals(stored.getRefundedTaxCents(), 320L);
        assertEquals(stored.getRefunds(), List.of(new OrderRefund(LocalDateTime.of(2026, 12, 12, 9, 0), 4200L,
                320L)));
        assertEquals(sale.payment(paymentId).getRefundedCents(), 4200L);
        Mockito.verify(staff.audit()).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Refund of $42.00 (partial) recorded by hand by " + ken.getEmail()
                        + " (this app moved no money): one hoodie came back; ledger row " + paymentId + "-refund"),
                ArgumentMatchers.any());

        // A second entry is THIS refund: the rows carry the cumulative figure.
        assertTrue(staff.at(LocalDateTime.of(2026, 12, 20, 14, 45)).orders().recordRefund(CFPW, order.getOrderId(),
                seen(CFPW, order.getOrderId()), 1800L, null));
        rows = sale.rowsOf(paymentId);
        assertEquals(rows.size(), 4);
        assertEquals(rows.get(1).getAmount(), 60.00f);
        assertEquals(rows.get(3).getAmount(), -60.00f);
        stored = sale.orderOf(paymentId);
        assertEquals(stored.getRefundedCents(), 6000L);
        assertEquals(stored.getRefunds().size(), 2);
        assertEquals(stored.getRefunds().get(1), new OrderRefund(LocalDateTime.of(2026, 12, 20, 14, 45), 1800L, 137L));

        // More than is left, nothing, and less than nothing are refused; the rest is taken to the cent.
        for (final long amount : new long[] {6661L, 0L, -100L}) {
            assertEquals(refusalOf(staff, order.getOrderId(), amount), "The refund was not recorded: Enter an "
                    + "amount above zero and no more than $66.60, which is what is left of this payment.");
        }
        assertTrue(staff.orders().recordRefund(CFPW, order.getOrderId(), seen(CFPW, order.getOrderId()), 6660L, ""));
        stored = sale.orderOf(paymentId);
        assertEquals(stored.getStatus(), OrderStatus.REFUNDED);
        assertEquals(stored.getRefundedTaxCents(), StoreFlow.GOLDEN_TAX);
        assertEquals(sale.rowsOf(paymentId).get(3).getNote(), "Test Processor (id #" + capture
                + ") Refund of $126.60 from CFPW");
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);

        // Refunded in full: no button, and a further entry has nothing left to take.
        assertFalse(staff.orders().canRecordRefund(stored));
        assertEquals(refusalOf(staff, order.getOrderId(), 100L), "The refund was not recorded: Enter an amount "
                + "above zero and no more than $0.00, which is what is left of this payment.");
        assertEquals(sale.sent().size(), 2, "a refund mails nobody");
    }

    @Test
    public void aHandEnteredRefundIsRefusedForEveryoneButTheStoresManagerAndForOrdersItCannotStandOn()
            throws IOException {
        final Person buyer = TestPeople.savedPerson("norefund");
        final Person stranger = TestPeople.savedPerson("stranger");
        final StoreFlow sale = StoreFlow.of(buyer);
        final String paymentId = sale.buyGolden();
        final StoreOrder order = sale.orderOf(paymentId);
        final StoreFlow staff = StoreFlow.of(StoreFlow.ken());

        // Not the store's manager: the buyer themself, a stranger, nobody, and a manager asked under another org.
        for (final StoreFlow notStaff : List.of(sale, StoreFlow.of(stranger), StoreFlow.as(buyer,
                StoreOrdersTest::nobody))) {
            assertFalse(notStaff.orders().canRecordRefund(order));
            assertEquals(refusalOf(notStaff, order.getOrderId(), 100L),
                    "Not allowed: Only a Store Admin of this organization can record a refund.");
        }
        assertEquals(refusalOf(staff, "20260101000000-no-such-order", 100L), "That order was not found.");
        final TestShops.Shop shop = TestShops.open("Refunds");
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(StoreFlow.as(buyer, TenancyFixtures::siteAdminCaller).orders().recordRefund(shop.orgId(),
                    order.getOrderId(), seen(shop.orgId(), order.getOrderId()), 100L, null),
                    "CFPW's order is not this organization's to refund");
            assertEquals(request.growls(), List.of("That order was not found."));
        }
        assertFalse(staff.orders().canRecordRefund(null));
        assertFalse(staff.orders().canRecordRefund(StoreOrder.builder().orgId(CFPW).build()));

        // A Stripe order: its refunds arrive from Stripe, and a hand entry beside them would be doubled.
        final Payment stripe = sale.payment(paymentId);
        stripe.setProcessorType(ProcessorType.STRIPE);
        DAO.getInstance().transitionPayment(stripe, Payment.Status.RECORDED);
        assertFalse(staff.orders().canRecordRefund(order));
        assertEquals(refusalOf(staff, order.getOrderId(), 100L), "The refund was not recorded: This order was paid "
                + "through Stripe. Refund it in the Stripe dashboard; the refund is recorded here by itself when "
                + "Stripe reports it.");
        stripe.setProcessorType(ProcessorType.FAKE);
        DAO.getInstance().transitionPayment(stripe, Payment.Status.RECORDED);
        assertTrue(staff.orders().canRecordRefund(order));

        // A canceled order took no money to give back.
        final StoreOrder canceled = sale.orderOf(paymentId);
        canceled.setStatus(OrderStatus.CANCELLED);
        assertTrue(DAO.getInstance().saveStoreOrder(canceled));
        assertFalse(staff.orders().canRecordRefund(canceled));
        assertEquals(refusalOf(staff, order.getOrderId(), 100L), "The refund was not recorded: Order "
                + order.getOrderNumber() + " was canceled, so there is nothing to refund.");

        // Nothing above wrote a row or moved a figure.
        assertEquals(sale.rowsOf(paymentId).size(), 2);
        assertEquals(sale.payment(paymentId).getRefundedCents(), 0L);
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 0L);
    }

    /** An order that cost nothing was paid nothing: there is nothing a refund could give back. */
    @Test
    public void aFreeOrderHasNothingToRefund() {
        final Person buyer = TestPeople.savedPerson("freebie");
        final Person manager = TestPeople.savedPerson("shopmgr");
        final TestShops.Shop shop = TestShops.open("Freebies", manager);
        assertTrue(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(shop.orgId(), manager.getId(),
                PrivilegeCommands.STORE_ADMIN));
        final StoreFlow sale = StoreFlow.of(buyer);
        final String paymentId = sale.start(shop.orgId(), List.of(new CartLine(shop.leafletVariantId(), 1)), 0L)
                .getPaymentId();
        final StoreOrder order = sale.orderOf(paymentId);
        final StoreFlow staff = StoreFlow.of(manager);

        assertFalse(staff.orders().canRecordRefund(order));
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(staff.orders().recordRefund(shop.orgId(), order.getOrderId(),
                    seen(shop.orgId(), order.getOrderId()), 100L, null));
            assertEquals(request.growls(), List.of("The refund was not recorded: Enter an amount above zero and no "
                    + "more than $0.00, which is what is left of this payment."));
        }
        assertTrue(sale.rowsOf(paymentId).isEmpty());
    }

    // ------------------------------------------------------------------ two writers at once

    /**
     * Two staff members submit a refund of the same order at the same moment. The second to finish worked its
     * figure out from a payment that has since changed: it does not add its refund on top (nothing here can say
     * whether that is one refund entered twice), it rewrites the rows and the order from the WINNER's figure and
     * tells its user to look again. The payment, the two refund rows and the order agree afterwards.
     */
    @Test
    public void twoHandEnteredRefundsAtOnceConvergeOnTheWinnersFigure() {
        final Person buyer = TestPeople.savedPerson("tworefunds");
        final StoreFlow sale = StoreFlow.of(buyer);
        final String paymentId = sale.buyGolden();
        final StoreOrder order = sale.orderOf(paymentId);
        final Person manager = StoreFlow.ken();
        final Supplier<Caller> ken = () -> TenancyFixtures.callerFor(manager);
        final StoreFlow winner = StoreFlow.of(manager);
        final AtomicBoolean interleaved = new AtomicBoolean();
        final StoreFlow loser = winner.door(ken, PaymentProcessors::forConfig, new PaymentRecorder() {
            @Override
            public List<String> recordRefund(final Payment payment, final long refundedCents, final String orgName,
                    final String processorName) {
                if (interleaved.compareAndSet(false, true)) {
                    // The other submit runs to completion while this one holds its read of "nothing refunded".
                    assertTrue(winner.orders().recordRefund(CFPW, order.getOrderId(), seen(CFPW, order.getOrderId()),
                            1800L, "the rosary"));
                }
                return super.recordRefund(payment, refundedCents, orgName, processorName);
            }
        });

        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(loser.orders().recordRefund(CFPW, order.getOrderId(), seen(CFPW, order.getOrderId()), 4200L,
                    "a hoodie"));
            // (The first line is the other submit's own, said in this request only because the test runs it here.)
            assertEquals(request.growls().size(), 2, request.growls().toString());
            assertEquals(request.growls().get(1), "The refund was not recorded: " + CHANGED);
        }

        assertEquals(sale.payment(paymentId).getRefundedCents(), 1800L, "the winner's figure, not the sum");
        final List<Transaction> rows = sale.rowsOf(paymentId);
        assertEquals(rows.size(), 4);
        assertEquals(Bills.cents(rows.get(1).getAmount()), 1800L, "the loser repaired the row it had overwritten");
        assertEquals(Bills.cents(rows.get(3).getAmount()), -1800L);
        final StoreOrder stored = sale.orderOf(paymentId);
        assertEquals(stored.getRefundedCents(), 1800L);
        assertEquals(stored.getRefundedTaxCents(), 137L);
        assertEquals(stored.getStatus(), OrderStatus.PARTIALLY_REFUNDED);
        assertEquals(stored.getRefunds().stream().mapToLong(OrderRefund::getCents).sum(), 1800L,
                "the dated entries still add up to the figure, the loser's detour included");
        assertEquals(stored.getRefunds().stream().mapToLong(OrderRefund::getTaxCents).sum(), 137L);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);

        // Entered again, as the message asks, it is simply the next refund.
        assertTrue(loser.orders().recordRefund(CFPW, order.getOrderId(), seen(CFPW, order.getOrderId()), 4200L,
                "a hoodie"));
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 6000L);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
    }

    /**
     * THE refund race of {@code PaymentCommandsTest}, with an order on the payment: delivery A read the processor
     * before the second refund ($25.00), B read it after ($100.00) and finished first, and A's stale rows land
     * last. A's replace of the payment fails, it reads the processor again, and its next pass repairs BOTH its
     * rows and the order: the ledger never ends at the older figure.
     */
    @Test
    public void aStaleProcessorRefundDeliveryRepairsTheOrderAndBothItsRows() {
        final Person buyer = TestPeople.savedPerson("stale");
        final StoreFlow sale = StoreFlow.of(buyer, (config, sandbox) -> new FakeProcessor(true));
        final String paymentId = sale.buyGolden();
        final String orderRef = sale.payment(paymentId).getOrderRef();
        final PaymentProcessor staleThenFresh = Mockito.mock(PaymentProcessor.class);
        Mockito.when(staleThenFresh.refundedCents(orderRef)).thenReturn(OptionalLong.of(2500L),
                OptionalLong.of(10000L));
        final AtomicBoolean interleaved = new AtomicBoolean();
        final StoreFlow a = sale.door(() -> Caller.forActor(AuditActor.system()), (config, sandbox) -> staleThenFresh,
                new PaymentRecorder() {
                    @Override
                    public List<String> recordRefund(final Payment payment, final long refundedCents,
                            final String orgName, final String processorName) {
                        if (interleaved.compareAndSet(false, true)) {
                            // B runs to completion while A holds its stale $25.00 read; A's rows land after B's.
                            assertEquals(sale.payments().fakeRefund(orderRef, 10000L).getStatus(), "refunded");
                        }
                        return super.recordRefund(payment, refundedCents, orgName, processorName);
                    }
                });

        assertEquals(a.payments().refundFromWebhook(paymentId).getStatus(), "refunded");

        Mockito.verify(staleThenFresh, Mockito.times(2)).refundedCents(orderRef);
        final List<Transaction> rows = sale.rowsOf(paymentId);
        assertEquals(rows.size(), 4, "still one pair of refund rows");
        assertEquals(Bills.cents(rows.get(1).getAmount()), 10000L, "the later truth, not the stale read");
        assertEquals(Bills.cents(rows.get(3).getAmount()), -10000L);
        final StoreOrder stored = sale.orderOf(paymentId);
        assertEquals(stored.getRefundedCents(), 10000L);
        assertEquals(stored.getRefundedTaxCents(), 762L, "round(10000 x 965 / 12660) = 762.2");
        assertEquals(stored.getRefunds().stream().mapToLong(OrderRefund::getCents).sum(), 10000L);
        assertEquals(sale.payment(paymentId).getRefundedCents(), 10000L);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
    }

    /**
     * The order row itself is a versioned write: a refund that keeps losing it gives up after a bounded number of
     * tries and the delivery answers "pending", so the processor redelivers; it never claims a refund the order
     * does not show.
     */
    @Test
    public void aRefundThatKeepsLosingTheOrdersVersionedWriteAsksForARedelivery() throws IOException {
        final Person buyer = TestPeople.savedPerson("lostwrites");
        final StoreFlow sale = StoreFlow.of(buyer);
        final String paymentId = sale.buyGolden();
        final String orderRef = sale.payment(paymentId).getOrderRef();
        assertNotNull(FakeProcessor.refund(orderRef, 4200L));
        final DAO losing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(ConditionalCheckFailedException.builder().message("version moved").build()).when(losing)
                .saveStoreOrder(ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(losing);
            assertEquals(sale.payments().refundFromWebhook(paymentId).getStatus(), "pending");
            Mockito.verify(losing, Mockito.times(StoreOrders.ORDER_WRITE_ATTEMPTS)).saveStoreOrder(
                    ArgumentMatchers.any());
        }
        assertEquals(sale.payment(paymentId).getRefundedCents(), 0L, "nothing is claimed on the payment");
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 0L);

        // One lost write is simply tried again, on a fresh read, and dates the refund once.
        final DAO losingOnce = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(ConditionalCheckFailedException.builder().message("version moved").build())
                .doCallRealMethod().when(losingOnce).saveStoreOrder(ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(losingOnce);
            assertEquals(sale.payments().refundFromWebhook(paymentId).getStatus(), "refunded");
        }
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 4200L);
        assertEquals(sale.orderOf(paymentId).getRefunds().size(), 1, "a retry adds one dated entry, not two");
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);

        // A store that fails outright is a failed write: pending, like any ledger failure.
        assertNotNull(FakeProcessor.refund(orderRef, 6000L));
        final DAO down = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IOException("RequestId 7f3a: throttled")).when(down)
                .saveStoreOrder(ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(down);
            assertEquals(sale.payments().refundFromWebhook(paymentId).getStatus(), "pending");
        }
        assertEquals(sale.payments().refundFromWebhook(paymentId).getStatus(), "refunded", "the redelivery lands");
        assertEquals(sale.orderOf(paymentId).getRefundedCents(), 6000L);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
    }

    /**
     * The payment's half of a hand-entered refund, asked directly: an order's payment of THIS organization or it
     * is "not found"; only a recorded payment takes one; and an entry that loses the payment's own optimistic
     * write on every pass claims nothing and says to try again.
     */
    @Test
    public void theHandEnteredRefundKnowsOnlyThisOrganizationsRecordedOrderPayments() throws IOException {
        final Person buyer = TestPeople.savedPerson("manualedges");
        final StoreFlow sale = StoreFlow.of(buyer);
        final PaymentCommands payments = sale.payments();
        final String paid = sale.buyGolden();
        final String open = sale.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        final String tripPayment = payments.startPayment(DAO.getInstance().getTrip(FakeData.FAKE_TRIP_ID,
                Cached.NO).orElseThrow(), Map.of(buyer.getId().getValue(), "10"), null, false,
                "http://localhost/pay").getPaymentId();

        for (final String unknown : new String[] {"no-such-payment", tripPayment}) {
            assertEquals(payments.recordManualRefund(unknown, CFPW, 0L, 100L, null).getStatus(), "notfound");
            assertFalse(payments.acceptsManualRefund(unknown, CFPW));
        }
        assertEquals(payments.recordManualRefund(paid, FakeData.ACME_ORG_ID, 0L, 100L, null).getStatus(), "notfound");
        assertEquals(payments.recordManualRefund(paid, null, 0L, 100L, null).getStatus(), "notfound");
        assertFalse(payments.acceptsManualRefund(paid, FakeData.ACME_ORG_ID));
        assertFalse(payments.acceptsManualRefund(paid, null));
        assertFalse(payments.acceptsManualRefund(" ", CFPW));
        assertFalse(payments.acceptsManualRefund(null, CFPW));

        final PaymentCommands.Completion unrecorded = payments.recordManualRefund(open, CFPW, 0L, 100L, null);
        assertEquals(unrecorded.getStatus(), "refused");
        assertEquals(unrecorded.getMessage(), "The payment is not recorded; no refund row was written.");
        assertFalse(payments.acceptsManualRefund(open, CFPW));
        assertTrue(payments.acceptsManualRefund(paid, CFPW));

        final DAO losing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(ConditionalCheckFailedException.builder().message("content moved").build()).when(losing)
                .replacePaymentIfUnchanged(ArgumentMatchers.any(), ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(losing);
            final PaymentCommands.Completion lost = payments.recordManualRefund(paid, CFPW, 0L, 4200L, "returned");
            assertEquals(lost.getStatus(), "pending");
            assertEquals(lost.getMessage(), "The refund could not be recorded; try again.");
            Mockito.verify(losing, Mockito.times(4)).replacePaymentIfUnchanged(ArgumentMatchers.any(),
                    ArgumentMatchers.any());
        }
        assertEquals(sale.payment(paid).getRefundedCents(), 0L, "nothing is claimed on the payment");
        assertEquals(sale.orderOf(paid).getRefundedCents(), 0L, "and the order was put back to the stored figure");
        assertEquals(sale.orderOf(paid).getStatus(), OrderStatus.NEW);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
        // Entered again once the store answers: recorded, once.
        assertEquals(payments.recordManualRefund(paid, CFPW, 0L, 4200L, "returned").getStatus(), "refunded");
        assertEquals(sale.payment(paid).getRefundedCents(), 4200L);
        assertEquals(sale.orderOf(paid).getRefundedCents(), 4200L);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
    }

    /**
     * A hand-entered refund takes back no more than the payment CREDITED ({@code Payment.getCreditedCents()}): a
     * payment a fee shortfall shortened (never a store's today, whose fees the organization covers, but the limit
     * reads the one figure every refund does) refuses the entered total and takes what was credited.
     */
    @Test
    public void aHandEnteredRefundIsLimitedToWhatThePaymentCredited() throws IOException {
        final StoreFlow sale = StoreFlow.of(TestPeople.savedPerson("manualshort"));
        final String paid = sale.buyGolden();
        final Payment payment = sale.payment(paid);
        payment.setFeeShortfallCents(500L);
        assertTrue(DAO.getInstance().transitionPayment(payment, Payment.Status.RECORDED));
        final long credited = sale.payment(paid).getCreditedCents();
        final PaymentCommands.Completion tooMuch = sale.payments().recordManualRefund(paid, CFPW, 0L,
                credited + 1L, null);
        assertEquals(tooMuch.getStatus(), "refused");
        assertEquals(tooMuch.getMessage(), Text.get("feedback.paymentCommands.refundTooMuch",
                MoneyMath.formatCents(credited)));
        assertEquals(sale.payments().recordManualRefund(paid, CFPW, 0L, credited, null).getStatus(), "refunded");
        assertFalse(sale.payments().acceptsManualRefund(paid, CFPW), "nothing credited is left");
    }

    // ------------------------------------------------------------------ the hooks' own edges

    @Test
    public void theHooksDoNothingForAPaymentWithNoOrderAndForASandboxRun() throws IOException {
        final Person buyer = TestPeople.savedPerson("hooks");
        final StoreFlow flow = StoreFlow.of(buyer);
        final Payment plain = Payment.builder().orgId(CFPW).payerId(buyer.getId()).build();
        assertFalse(flow.orders().finalizeOrder(plain));
        flow.orders().released(plain);
        flow.orders().refunded(plain, 100L);
        assertFalse(flow.orders().confirmed(plain, AuditActor.system()), "no order, no confirmation");

        final StoreFlow ken = StoreFlow.of(StoreFlow.ken());
        final String sandboxId = ken.checkout().start(CFPW, StoreFlow.GOLDEN_CART, null, StoreFlow.GOLDEN_TOTAL,
                ken.accepted(CFPW), true, StoreFlow.PAGE_URL).getPaymentId();
        final Payment sandbox = ken.payment(sandboxId);
        assertFalse(ken.orders().finalizeOrder(sandbox));
        ken.orders().released(sandbox);
        ken.orders().refunded(sandbox, 100L);
        assertNull(ken.orderOf(sandboxId));
        assertTrue(ken.rowsOf(sandboxId).isEmpty());

        // A refund reported for an order that was never written is an error the delivery turns into "pending".
        final String paymentId = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        final Payment unwritten = flow.payment(paymentId);
        Assert.expectThrows(IllegalStateException.class, () -> flow.orders().refunded(unwritten, 100L));
        assertFalse(flow.orders().confirmed(unwritten, AuditActor.system()));

        // A released hold that could not be committed never fails the order: it is audited for the staff.
        final InventoryModule gone = Mockito.mock(InventoryModule.class);
        try (MockedStatic<StoreModules> modules = Mockito.mockStatic(StoreModules.class, Mockito.CALLS_REAL_METHODS)) {
            modules.when(() -> StoreModules.inventory(ArgumentMatchers.any())).thenReturn(gone);
            assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");
        }
        final StoreOrder order = flow.orderOf(paymentId);
        assertNotNull(order);
        final List<String> audits = StoreCheckoutCommandsTest.orderAudits(order).stream()
                .map(event -> event.getOutcome() + " " + event.getMessage()).toList();
        assertEquals(audits.size(), 2);
        assertTrue(audits.get(0).startsWith("SUCCESS Order " + order.getOrderNumber() + " paid by "), audits.get(0));
        assertEquals(audits.get(1), "FAILURE Order " + order.getOrderNumber() + " is paid, but some of its stock "
                + "was no longer held when it was committed; check what can be handed over");
        assertEquals(StoreOrders.billTxId("p1"), "p1-bill");
        assertEquals(StoreOrders.refundBillTxId("p1"), "p1-billrefund");
    }

    /** A write that fails while the order is created leaves the payment CAPTURED, and Finish writes the order. */
    @Test
    public void anOrderRowThatCannotBeWrittenLeavesThePaymentForFinish() throws IOException {
        final Person buyer = TestPeople.savedPerson("createfail");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        final DAO down = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IOException("RequestId 7f3a: throttled")).when(down)
                .createStoreOrder(ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(down);
            assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "mismatch");
        }
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.CAPTURED);
        assertNull(flow.orderOf(paymentId));

        // The row exists but cannot be read back by the loser of the create: still CAPTURED, still no claim.
        final DAO unreadable = Mockito.spy(DAO.getInstance());
        Mockito.doReturn(false).when(unreadable).createStoreOrder(ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(unreadable);
            assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "mismatch");
        }
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.CAPTURED);

        assertEquals(flow.door(TenancyFixtures::siteAdminCaller, PaymentProcessors::forConfig,
                new PaymentRecorder()).payments().adminComplete(paymentId).getStatus(), "recorded");
        assertNotNull(flow.orderOf(paymentId));
        assertEquals(flow.rowsOf(paymentId).size(), 2);
        assertEquals(txCmds.getBalance(buyer.getId()), 0.0, 1e-9);
    }

    // ------------------------------------------------------------------ fixtures

    private static Caller nobody() {
        return new Caller(null, false, AuditActor.system(), new PrivilegeCommands());
    }

    /** The sentence a refund entered from a figure that has moved is refused with, as a growl gives it. */
    private static final String CHANGED = "The refunds on this payment changed after this page showed them, so "
            + "yours was not added. Check the order, and enter the refund again if it is still owed.";

    /** The order's refunded figure as a page opened right now would show it, the figure an entry is made from. */
    private static long seen(final String orgId, final String orderId) {
        return DAO.getInstance().getStoreOrder(orgId, orderId).map(StoreOrder::getRefundedCents).orElse(0L);
    }

    /** What the page's growl says when this caller's hand entry is refused. */
    private static String refusalOf(final StoreFlow flow, final String orderId, final long amountCents) {
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(flow.orders().recordRefund(CFPW, orderId, seen(CFPW, orderId), amountCents, null));
            assertEquals(request.growls().size(), 1, request.growls().toString());
            return request.growls().get(0);
        }
    }
}
