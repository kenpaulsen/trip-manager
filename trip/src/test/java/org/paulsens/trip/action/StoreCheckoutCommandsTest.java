package org.paulsens.trip.action;

import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.BiFunction;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditEvent;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.AuditQuery;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.store.OrderAcceptance;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.store.CartCodec;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.InventoryModule;
import org.paulsens.trip.store.StoreModules;
import org.paulsens.trip.util.TestPeople;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The store's checkout end to end against FakeData, the seeded CFPW store and the FAKE processor (docs/store.md):
 * a cart priced, the payment started and recorded through PaymentCommands' one completion path, and the order,
 * ledger rows, balance and mail that follow; both shapes of processor and every completion door; the free and the
 * sandbox paths; and every refusal, with its sentence. The store's {@code CheckoutCommandsTest}.
 */
public class StoreCheckoutCommandsTest {
    private static final String CFPW = FakeData.CFPW_ORG_ID;
    private static final SiteContext SHARED = SiteContext.shared("localhost");
    private static final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> INLINE =
            (config, sandbox) -> new FakeProcessor(true);

    private final TransactionsCommands txCmds = new TransactionsCommands();

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ the golden order, through the redirect fake

    @Test
    public void kenBuysTheGoldenCartAndGetsOneOrderTwoLedgerRowsAndOneConfirmation() throws IOException {
        final Person ken = StoreFlow.ken();
        final StoreFlow flow = StoreFlow.of(ken).at(LocalDateTime.of(2026, 12, 9, 18, 30, 15));
        final long balanceBefore = cfpwBalanceCents(ken);
        final double siteBalanceBefore = txCmds.getBalance(ken.getId());
        assertEquals(DAO.getInstance().getOrganization(Organization.Id.from(CFPW), Cached.NO).orElseThrow()
                .getPaymentDefaults().getFeesPaidBy(), FeesPaidBy.PAYER, "CFPW's trips make the payer pay the fee");

        final PaymentCommands.Start started;
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(CFPW, StoreFlow.GOLDEN_CART)) {
            started = flow.checkout().begin(CFPW, null, StoreFlow.GOLDEN_TOTAL, true, false, StoreFlow.PAGE_URL);
            assertNotNull(started, request.growls().toString());
            assertTrue(request.cart(CFPW).isEmpty(), "the cart is emptied once the payment has started");
            assertEquals(request.written().size(), 1);
            final Cookie cleared = request.written().get(0);
            assertEquals(cleared.getName(), CartCodec.cookieName(CFPW));
            assertEquals(cleared.getMaxAge(), 0, "deleted in the browser too");
        }
        final String paymentId = started.getPaymentId();
        assertFalse(started.isInline());
        assertFalse(started.isAlreadyComplete());
        assertTrue(started.getApprovalUrl().startsWith("/trip/fakeCheckout.jsf?token=FAKE-"));
        assertTrue(started.getApprovalUrl().contains("checkout.jsf%3Forg%3D" + CFPW + "%26payment%3D" + paymentId),
                "the processor returns to the checkout page, naming the organization and the payment");
        assertEquals(started.getMerchantName(), "CFPW");

        // Pay-first: nothing is an order while the payment is open.
        final Payment open = flow.payment(paymentId);
        assertEquals(open.getStatus(), Payment.Status.CREATED);
        assertNull(open.getTripId(), "an order's payment has an organization and no trip");
        assertEquals(open.getOrgId(), CFPW);
        assertNull(flow.orderOf(paymentId));
        assertNull(flow.checkout().orderOfPayment(CFPW, paymentId));
        assertTrue(flow.rowsOf(paymentId).isEmpty());
        // The fee rule: the buyer is charged the quoted total exactly, whatever the trips' fee rule says.
        assertEquals(open.getFeesPaidBy(), FeesPaidBy.ORGANIZATION);
        assertEquals(open.getTotalChargedCents(), StoreFlow.GOLDEN_TOTAL);
        assertEquals(open.getDonationCents(), 0L);

        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");

        final Payment recorded = flow.payment(paymentId);
        assertEquals(recorded.getStatus(), Payment.Status.RECORDED);
        assertEquals(recorded.getCapturedGrossCents(), StoreFlow.GOLDEN_TOTAL, "charged what was quoted");
        assertNotNull(recorded.getOrder().getFinalizedAt());
        assertEquals(recorded.getTxIds(), List.of(paymentId + "-pay"));

        // ONE order, exactly as quoted.
        final StoreOrder order = flow.orderOf(paymentId);
        assertEquals(order, flow.checkout().orderOfPayment(CFPW, paymentId));
        assertGoldenOrder(order, paymentId, ken);
        assertGoldenSnapshots(order);

        // Exactly TWO ledger rows, equal and opposite, with the organization and the order and on no trip.
        final List<Transaction> rows = flow.rowsOf(paymentId);
        assertEquals(rows.stream().map(Transaction::getTxId).toList(),
                List.of(paymentId + "-bill", paymentId + "-pay"));
        assertEquals(rows.get(0).getAmount(), -126.60f);
        assertEquals(rows.get(1).getAmount(), 126.60f);
        for (final Transaction row : rows) {
            assertEquals(row.getOrgId(), CFPW);
            assertEquals(row.getStoreOrderId(), order.getOrderId());
            assertTrue(tripsOf(row).isEmpty(), "a store row is bound to no trip: " + row.getTxId());
            assertFalse(row.getNote().contains("minus"), "the buyer never pays a fee: " + row.getNote());
        }
        assertFalse(rows.get(0).getNote().toLowerCase(java.util.Locale.ROOT).contains("fee"), rows.get(0).getNote());
        assertEquals(cfpwBalanceCents(ken), balanceBefore, "the buyer's balance with CFPW is what it was");
        assertEquals(txCmds.getBalance(ken.getId()), siteBalanceBefore, 1e-6);

        // Exactly ONE confirmation, every token filled, and the store's staff notice.
        assertGoldenMail(flow, order, recorded);

        // The audit trail: the payment's start and record, and the order.
        Mockito.verify(flow.audit()).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Payment started by user2@example.com: $126.60 to store order "
                        + order.getOrderNumber() + " (1 traveler(s), donation $0.00, via CFPW Test Processor "
                        + "(FAKE, SANDBOX))"), ArgumentMatchers.any());
        Mockito.verify(flow.audit()).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Payment recorded: $126.60 (capture id " + recorded.getCaptureId()
                        + "), 1 ledger row(s)"), ArgumentMatchers.any());
        final List<AuditEvent> orderAudits = orderAudits(order);
        assertEquals(orderAudits.size(), 1);
        assertEquals(orderAudits.get(0).getMessage(), "Order " + order.getOrderNumber()
                + " paid by user2@example.com: 4 item(s), $126.60 (tax $9.65), payment " + paymentId);
        assertEquals(orderAudits.get(0).getOutcome(), AuditOutcome.SUCCESS);
        assertEquals(orderAudits.get(0).getActorEmail(), "user2@example.com");
        assertEquals(orderAudits.get(0).getOrgId(), CFPW);

        // The return page again: the same answer, and nothing new.
        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");
        assertEquals(flow.rowsOf(paymentId), rows, "the same rows, untouched");
        assertEquals(flow.orderOf(paymentId), order);
        assertEquals(flow.sent().size(), 2, "no second mail");
        assertEquals(orderAudits(order).size(), 1, "no second audit record");
        assertEquals(flow.orders().myOrders(CFPW).stream().filter(mine -> paymentId.equals(mine.getPaymentId()))
                .count(), 1L);
    }

    /** The golden order's own facts: who bought what from whom, for how much. */
    private static void assertGoldenOrder(final StoreOrder order, final String paymentId, final Person ken) {
        assertEquals(order.getOrderId(), "20261209183015-" + paymentId, "the UTC second, then the payment");
        assertTrue(order.getOrderNumber().matches("1209-[0-9A-HJKMNP-TV-Z]{4}"), order.getOrderNumber());
        assertEquals(order.getPaymentId(), paymentId);
        assertEquals(order.getOrgId(), CFPW);
        assertEquals(order.getBuyerId(), ken.getId());
        assertEquals(order.getBuyerName(), "Ken Paulsen");
        assertEquals(order.getBuyerEmail(), "user2@example.com");
        assertEquals(order.getStatus(), OrderStatus.NEW);
        assertEquals(order.getCreatedAt(), LocalDateTime.of(2026, 12, 9, 18, 30, 15));
        assertEquals(order.getSubtotalCents(), StoreFlow.GOLDEN_SUBTOTAL);
        assertEquals(order.getTaxCents(), StoreFlow.GOLDEN_TAX);
        assertEquals(order.getTotalCents(), StoreFlow.GOLDEN_TOTAL);
        assertEquals(order.getRefundedCents(), 0L);
        assertTrue(order.getRefunds().isEmpty());
        assertEquals(order.getItemCount(), 4);
        // The seller, as the buyer was shown it.
        assertEquals(order.getSellerName(), "CFPW");
        assertEquals(order.getSellerAddress(), "100 Example Street\nSpringfield, TX 75000");
        assertEquals(order.getSellerEmail(), "store@example.com");
        // The lines.
        assertEquals(order.getLines().size(), 3);
        final OrderLine hoodie = order.getLines().get(0);
        assertEquals(hoodie.getProductId(), FakeStore.HOODIE_ID);
        assertEquals(hoodie.getVariantId(), FakeStore.HOODIE_M_NAVY_VARIANT_ID);
        assertEquals(hoodie.getTitle(), "Pilgrim Hoodie");
        assertEquals(hoodie.getOptionLabel(), "M / Navy");
        assertEquals(hoodie.getSku(), "HOODIE-M-NVY");
        assertEquals(hoodie.getQuantity(), 2);
        assertEquals(hoodie.getUnitCents(), 4200L);
        assertEquals(hoodie.getLineCents(), 8400L);
        assertTrue(hoodie.isFinalSale());
        assertEquals(hoodie.getPickupNote(), "Handed out at the airport");
        assertEquals(order.getLines().get(1).getTitle(), "Olive Wood Rosary");
        assertEquals(order.getLines().get(1).getLineCents(), 1800L);
        assertEquals(order.getLines().get(2).getTitle(), "Trip Journal");
        assertEquals(order.getLines().get(2).getLineCents(), 1495L);
    }

    /** What the golden order snapshotted: its tax, where it is picked up, and what the buyer agreed to. */
    private static void assertGoldenSnapshots(final StoreOrder order) {
        // The tax snapshot: the rate, whose tax it is, and each line's share, adding up to the order's exactly.
        assertEquals(order.getTaxMode(), TaxMode.MANUAL);
        assertEquals(order.getPickup().getRatePpm(), 82_500);
        assertEquals(order.getPickup().getJurisdictionLabel(), "Texas state and local sales tax");
        assertEquals(order.getPickup().getLevels().size(), 2, "State and Local, for the tax report");
        assertEquals(order.getLines().stream().map(OrderLine::getTaxCents).toList(), List.of(693L, 149L, 123L));
        assertEquals(order.getLines().stream().mapToLong(OrderLine::getTaxCents).sum(), StoreFlow.GOLDEN_TAX);
        assertEquals(order.getLines().stream().map(OrderLine::getTaxableCents).toList(),
                List.of(8400L, 1800L, 1495L));
        assertTrue(order.getLines().stream().allMatch(line -> line.getExemptCents() == 0L
                && line.getRatePpm() == 82_500 && line.getExemptReason() == null));
        // Where it is picked up.
        assertEquals(order.getPickup().getLocationId(), FakeStore.CFPW_PICKUP_ID);
        assertEquals(order.getPickup().getName(), "Parish Hall Welcome Desk");
        assertEquals(order.getPickup().getAddress(), "100 Example Street\nSpringfield, TX 75000");
        assertEquals(order.getPickup().getInstructions(), "Sundays after the 10:30 service, or by arrangement.");
        // What the buyer agreed to, and from where.
        final OrderAcceptance assent = order.getAcceptance();
        assertEquals(assent.getTermsDocId(), FakeStore.CFPW_TERMS_DOC_ID);
        assertEquals(assent.getRefundDocId(), FakeStore.CFPW_REFUND_DOC_ID);
        assertEquals(assent.getTermsVersion(), 1);
        assertEquals(assent.getRefundVersion(), 1);
        assertTrue(assent.getTermsSha256().matches("[0-9a-f]{64}"), assent.getTermsSha256());
        assertTrue(assent.getRefundSha256().matches("[0-9a-f]{64}"), assent.getRefundSha256());
        assertFalse(assent.getTermsSha256().equals(assent.getRefundSha256()));
        assertEquals(assent.getAcceptedAt(), LocalDateTime.of(2026, 12, 9, 18, 30, 15));
        assertEquals(assent.getIp(), StoreFlow.REMOTE_ADDR);
        assertEquals(assent.getUserAgent(), StoreFlow.USER_AGENT);
    }

    /** The golden order's two mails: the buyer's confirmation with every token filled, and the staff notice. */
    private static void assertGoldenMail(final StoreFlow flow, final StoreOrder order, final Payment recorded) {
        final List<StoreFlow.Sent> toBuyer = flow.sentTo("user2@example.com");
        assertEquals(toBuyer.size(), 1);
        final StoreFlow.Sent confirmation = toBuyer.get(0);
        assertEquals(confirmation.subject(), "Order " + order.getOrderNumber() + " confirmed - CFPW");
        assertEquals(confirmation.from(), "CFPW <no-reply@example.com>");
        final String body = confirmation.body();
        assertFalse(body.contains("{{"), body);
        assertTrue(body.contains("Dear Ken Paulsen,"), body);
        assertTrue(body.contains("Your order number is\n<b>" + order.getOrderNumber() + "</b>"), body);
        assertTrue(body.contains("<li>2 x Pilgrim Hoodie (M / Navy): $84.00 <i>Final sale</i>"
                + "<br/>Handed out at the airport</li>"), body);
        assertTrue(body.contains("<li>1 x Olive Wood Rosary: $18.00</li><li>1 x Trip Journal: $14.95</li>"), body);
        assertTrue(body.contains("Subtotal: $116.95"), body);
        assertTrue(body.contains("<p>Sales tax (Texas state and local sales tax, 8.25%): $9.65</p>"), body);
        assertTrue(body.contains("Total paid: <b>$126.60</b> (Test Processor)"), body);
        assertTrue(body.contains("<p><b>Parish Hall Welcome Desk</b><br/>100 Example Street<br/>Springfield, TX 75000"
                + "<br/>Sundays after the 10:30 service, or by arrangement.</p>"), body);
        assertTrue(body.contains("Sold by CFPW<br/>100 Example Street<br/>Springfield, TX 75000"
                + "<br/>store@example.com</p>"), body);
        assertTrue(body.contains("UniteTrip provides the software and is not the seller."), body);
        assertTrue(body.contains("Reference " + recorded.getCaptureId()), body);
        assertTrue(body.contains("/store/order.jsf?org=" + CFPW), body);
        assertTrue(body.contains(order.getOrderId()), body);
        final List<StoreFlow.Sent> toStaff = flow.sentTo("store@example.com");
        assertEquals(toStaff.size(), 1);
        assertEquals(toStaff.get(0).subject(), "New store order " + order.getOrderNumber() + " - CFPW");
        assertTrue(toStaff.get(0).body().contains("<b>Ken Paulsen</b> (user2@example.com) placed order <b>"
                + order.getOrderNumber() + "</b> for <b>$126.60</b>."), toStaff.get(0).body());
        assertEquals(flow.sent().size(), 2);
        Mockito.verifyNoInteractions(flow.tripMailer());
    }

    // ------------------------------------------------------------------ the inline fake, and every completion door

    @Test
    public void anInlineStartAnswersAClientSecretAndTheWebhookThenTheReturnPageWriteOneOrder() {
        final Person buyer = TestPeople.savedPerson("inline");
        final StoreFlow flow = StoreFlow.of(buyer, INLINE);
        final PaymentCommands.Start started = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL);
        assertTrue(started.isInline());
        assertNull(started.getApprovalUrl());
        assertEquals(started.getPublishableKey(), "pk_fake");
        assertTrue(started.getClientSecret().startsWith("FAKE-"));
        assertEquals(started.getTotalFormatted(), "$126.60", "the form shows the quoted total, no fee on top");
        final String paymentId = started.getPaymentId();

        // The processor's webhook arrives first, with nobody signed in.
        assertEquals(flow.payments().completeFromWebhook(paymentId).getStatus(), "recorded");
        final StoreOrder order = flow.orderOf(paymentId);
        assertNotNull(order);
        final List<Transaction> rows = flow.rowsOf(paymentId);
        assertEquals(rows.size(), 2);
        assertEquals(flow.sentTo(buyer.getEmail()).size(), 1);
        assertEquals(orderAudits(order).get(0).getActorEmail(), AuditActor.system().email(),
                "the webhook finished it: the system's act, not a request's");

        // Then the buyer's browser comes back.
        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");
        assertEquals(flow.orderOf(paymentId), order);
        assertEquals(flow.rowsOf(paymentId), rows);
        assertEquals(flow.sent().size(), 2, "one confirmation and one staff notice, from the webhook's record");
        assertEquals(orderAudits(order).size(), 1);
        assertEquals(flow.orders().myOrders(CFPW).size(), 1);
    }

    /**
     * THE record race, with an order on the payment: the return page is in the middle of recording when the
     * webhook finishes the whole payment. The loser's create of the order row answers "already there", its Bill
     * compares equal, its RECORDED put fails, and it adopts the winner's outcome: one order, two rows, one mail
     * of each kind, one audit record.
     */
    @Test
    public void theLoserOfTheRecordRaceAdoptsTheWinnersOrderAndSendsNothing() throws IOException {
        final Person buyer = TestPeople.savedPerson("race");
        final StoreFlow winner = StoreFlow.of(buyer, INLINE);
        final String paymentId = winner.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        final PaymentRecorder recorder = new PaymentRecorder();
        final StoreFlow loser = winner.door(() -> TenancyFixtures.callerFor(buyer), INLINE, new PaymentRecorder() {
            @Override
            public Result record(final Payment payment, final String orgName, final String processorName) {
                // The loser is mid-record: the webhook completes the whole payment first.
                assertEquals(winner.payments().completeFromWebhook(payment.getPaymentId()).getStatus(), "recorded");
                return recorder.record(payment, orgName, processorName);
            }
        });

        assertEquals(loser.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");

        final StoreOrder order = winner.orderOf(paymentId);
        assertEquals(DAO.getInstance().getStoreOrdersOfBuyer(buyer.getId()).size(), 1, "no second order");
        assertEquals(order.getVersion(), DAO.getInstance().getStoreOrdersOfBuyer(buyer.getId()).get(0).getVersion());
        assertEquals(winner.rowsOf(paymentId).size(), 2);
        assertEquals(cfpwBalanceCents(buyer), 0L);
        assertEquals(winner.sentTo(buyer.getEmail()).size(), 1, "no second confirmation");
        assertEquals(winner.sentTo("store@example.com").size(), 1, "no second staff notice");
        final List<AuditEvent> audits = orderAudits(order);
        assertEquals(audits.size(), 1, "the creator alone audits the order");
        assertEquals(audits.get(0).getActorEmail(), AuditActor.system().email());
        Mockito.verify(loser.audit(), Mockito.never()).payment(ArgumentMatchers.any(Payment.class),
                ArgumentMatchers.anyBoolean(), ArgumentMatchers.startsWith("Payment recorded"),
                ArgumentMatchers.any());
        assertNotNull(winner.payment(paymentId).getOrder().getFinalizedAt());
    }

    /** Finalizing a recorded order again changes nothing: the same order row, a Bill byte for byte the same. */
    @Test
    public void finalizingTwiceWritesTheSameRowsAndTheSameBillDescription() {
        final Person buyer = TestPeople.savedPerson("twice");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.buyGolden();
        final StoreOrder order = flow.orderOf(paymentId);
        final List<Transaction> rows = flow.rowsOf(paymentId);
        final Transaction bill = rows.get(0);
        assertEquals(bill.getNote(), "Store order " + order.getOrderNumber()
                + ": 2 x Pilgrim Hoodie (M / Navy) $84.00; 1 x Olive Wood Rosary $18.00; 1 x Trip Journal $14.95; "
                + "sales tax (Texas state and local sales tax 8.25%) $9.65");

        // Another door runs the same hook later, at another moment and as somebody else.
        final StoreFlow later = flow.door(() -> Caller.forActor(AuditActor.system()), PaymentProcessors::forConfig,
                new PaymentRecorder()).at(flow.nowUtc().plusDays(3));
        assertTrue(later.orders().finalizeOrder(flow.payment(paymentId)));
        assertTrue(later.orders().finalizeOrderAs(flow.payment(paymentId), AuditActor.system()));

        assertEquals(flow.rowsOf(paymentId), rows, "not rewritten: the same amounts, notes and dates");
        assertEquals(flow.orderOf(paymentId), order, "the order row is created once and never replaced");
        assertEquals(orderAudits(order).size(), 1);
        assertEquals(flow.sent().size(), 2);
    }

    // ------------------------------------------------------------------ repairs

    /**
     * A payment that is RECORDED while its order was never stamped as written is finalized by its next completion
     * visit, whoever makes it, and nobody is mailed again: the record already did (or, for a row another build
     * recorded, never will from here).
     */
    @Test
    public void aRecordedPaymentWhoseOrderWasNeverFinalizedIsRepairedWithoutASecondMail() throws IOException {
        final Person buyer = TestPeople.savedPerson("repair");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        // The row as a crash between the two writes would leave it: RECORDED, the order never written.
        final Payment stored = flow.payment(paymentId);
        stored.setCaptureId("CAP-EARLIER");
        stored.setCapturedGrossCents(stored.getTotalChargedCents());
        stored.setStatus(Payment.Status.RECORDED);
        DAO.getInstance().transitionPayment(stored, Payment.Status.CREATED);
        assertNull(flow.orderOf(paymentId));

        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");

        final StoreOrder order = flow.orderOf(paymentId);
        assertNotNull(order);
        assertEquals(order.getTotalCents(), StoreFlow.GOLDEN_TOTAL);
        assertNotNull(flow.payment(paymentId).getOrder().getFinalizedAt(), "stamped, so it is not repaired again");
        assertEquals(txCmds.getTransaction(buyer.getId(), paymentId + "-bill").getAmount(), -126.60f);
        assertTrue(flow.sent().isEmpty(), "the repair never mails");
        Mockito.verify(flow.audit()).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Store order written for a payment recorded earlier"), ArgumentMatchers.any());

        // A second visit finds it stamped: the plain recorded answer, and no second repair.
        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");
        Mockito.verify(flow.audit(), Mockito.times(1)).payment(ArgumentMatchers.any(Payment.class),
                ArgumentMatchers.eq(true), ArgumentMatchers.eq("Store order written for a payment recorded earlier"),
                ArgumentMatchers.any());
        assertEquals(orderAudits(order).size(), 1);
    }

    /** A repair whose order write fails says so and leaves the payment as it was, to be repaired by the next visit. */
    @Test
    public void aRepairThatCannotWriteTheOrderAnswersTheOrderProblemAndIsTriedAgain() throws IOException {
        final Person buyer = TestPeople.savedPerson("repairfail");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        final Payment stored = flow.payment(paymentId);
        stored.setCaptureId("CAP-EARLIER");
        stored.setCapturedGrossCents(stored.getTotalChargedCents());
        stored.setStatus(Payment.Status.RECORDED);
        DAO.getInstance().transitionPayment(stored, Payment.Status.CREATED);
        final StoreOrders failing = Mockito.spy(flow.orders());
        Mockito.doThrow(new IllegalStateException("the order table is down")).doCallRealMethod().when(failing)
                .finalizeOrderAs(ArgumentMatchers.any(), ArgumentMatchers.any());
        final StoreFlow broken = flow.withHooks(failing, PaymentProcessors::forConfig);

        final PaymentCommands.Completion problem = broken.checkout().complete(CFPW, paymentId, null);
        assertEquals(problem.getStatus(), "mismatch");
        assertEquals(problem.getMessage(), "Your payment was received, but writing your order hit a problem. "
                + "An administrator will finish it up; you will not be charged again.");
        assertNull(flow.orderOf(paymentId));
        assertNull(flow.payment(paymentId).getOrder().getFinalizedAt());

        assertEquals(broken.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");
        assertNotNull(flow.orderOf(paymentId));
    }

    /**
     * Money has moved and the order cannot be written: the payment stays CAPTURED, the buyer is told an
     * administrator will finish it, and the reconciliation page's Finish writes the order, its Bill and the mail.
     */
    @Test
    public void aFailedFinalizeLeavesThePaymentCapturedAndAnAdministratorsFinishCompletesIt() {
        final Person buyer = TestPeople.savedPerson("finish");
        final StoreFlow flow = StoreFlow.of(buyer);
        final StoreOrders failing = Mockito.spy(flow.orders());
        Mockito.doThrow(new IllegalStateException("the order table is down")).doCallRealMethod().when(failing)
                .finalizeOrderAs(ArgumentMatchers.any(), ArgumentMatchers.any());
        final StoreFlow broken = flow.withHooks(failing, PaymentProcessors::forConfig);
        final String paymentId = broken.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();

        final PaymentCommands.Completion problem = broken.checkout().complete(CFPW, paymentId, null);
        assertEquals(problem.getStatus(), "mismatch");
        assertEquals(problem.getMessage(), "Your payment was received, but recording it hit a problem. "
                + "An administrator will finish it up; you will not be charged again.");
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.CAPTURED);
        assertNull(flow.orderOf(paymentId), "no order until it is finished");
        assertNull(flow.checkout().orderOfPayment(CFPW, paymentId));
        assertTrue(flow.sent().isEmpty());
        Mockito.verify(broken.audit()).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(false),
                ArgumentMatchers.eq("Ledger write failed after capture; payment left in CAPTURED for reconciliation"),
                ArgumentMatchers.any());

        // It is on the reconciliation list, named by its order, and Finish completes it.
        final StoreFlow admin = flow.door(TenancyFixtures::siteAdminCaller, PaymentProcessors::forConfig,
                new PaymentRecorder());
        final Payment listed = TenancyFixtures.onSite(SHARED, () -> admin.payments().getOpenPayments()).stream()
                .filter(payment -> paymentId.equals(payment.getPaymentId())).findFirst().orElseThrow();
        assertEquals(admin.payments().describe(listed), "Store order " + listed.getOrder().getOrderNumber());
        assertEquals(admin.payments().holdOf(listed), "", "captured in full: not held, only unfinished");
        assertEquals(admin.payments().adminComplete(paymentId).getStatus(), "recorded");

        final StoreOrder order = flow.orderOf(paymentId);
        assertNotNull(order);
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.RECORDED);
        assertEquals(flow.rowsOf(paymentId).size(), 2);
        assertEquals(cfpwBalanceCents(buyer), 0L);
        assertEquals(flow.sentTo(buyer.getEmail()).size(), 1);
        assertEquals(orderAudits(order).size(), 1);
        assertTrue(TenancyFixtures.onSite(SHARED, () -> admin.payments().getOpenPayments()).stream()
                .noneMatch(payment -> paymentId.equals(payment.getPaymentId())), "recorded: off the list");
    }

    // ------------------------------------------------------------------ free and sandbox

    @Test
    public void anOrderThatCostsNothingIsRecordedAtOnceWithNoProcessor() {
        final Person buyer = TestPeople.savedPerson("free");
        final TestShops.Shop shop = TestShops.open("Free");
        @SuppressWarnings("unchecked")
        final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors = Mockito.mock(BiFunction.class);
        final StoreFlow flow = StoreFlow.of(buyer, processors);

        final StoreCheckoutCommands.StartOutcome outcome = flow.checkout().startOutcome(shop.orgId(),
                List.of(new CartLine(shop.leafletVariantId(), 3)), null, 0L, flow.accepted(shop.orgId()), false,
                StoreFlow.PAGE_URL);
        assertNull(outcome.refusal(), outcome.message());
        final PaymentCommands.Start started = outcome.start();
        assertTrue(started.isAlreadyComplete(), "nothing to approve: the page goes straight to its return address");
        assertFalse(started.isInline());
        assertNull(started.getApprovalUrl());
        Mockito.verifyNoInteractions(processors);

        final Payment payment = flow.payment(started.getPaymentId());
        assertEquals(payment.getProcessorType(), ProcessorType.OFFLINE);
        assertEquals(payment.getCaptureId(), "FREE");
        assertEquals(payment.getStatus(), Payment.Status.RECORDED);
        assertEquals(payment.getFeesPaidBy(), FeesPaidBy.ORGANIZATION);
        final StoreOrder order = flow.orderOf(started.getPaymentId());
        assertEquals(order.getOrderId(), outcome.orderId());
        assertEquals(order.getOrderNumber(), outcome.orderNumber());
        assertEquals(order.getTotalCents(), 0L);
        assertEquals(order.getItemCount(), 3);
        assertEquals(order.getStatus(), OrderStatus.NEW);
        assertTrue(flow.rowsOf(started.getPaymentId()).isEmpty(), "nothing billed, nothing paid: no ledger rows");
        assertEquals(flow.sentTo(buyer.getEmail()).size(), 1);
        assertTrue(flow.sentTo(buyer.getEmail()).get(0).body().contains("Total paid: <b>$0.00</b> (no charge)"),
                flow.sentTo(buyer.getEmail()).get(0).body());
        assertEquals(flow.checkout().complete(shop.orgId(), started.getPaymentId(), null).getStatus(), "recorded");
        assertEquals(flow.orders().paidWith(order), "Free, received " + java.time.format.DateTimeFormatter
                .ofPattern("M/d/yyyy").format(java.time.LocalDate.now()));
    }

    /** A store paid through an enabled LIVE-mode processor moves real money: the checkout must not say otherwise. */
    @Test
    public void aLiveStoreProcessorMovesRealMoney() {
        final StoreAccess access = Mockito.spy(new StoreAccess(TestCallers::siteAdmin));
        Mockito.doReturn(PaymentProcessorConfig.builder().mode(PaymentProcessorConfig.ProcessorMode.LIVE)
                .enabled(true).build()).when(access).processorConfig(CFPW);
        final StoreCheckoutCommands checkout = new StoreCheckoutCommands(TestCallers::siteAdmin, access,
                () -> null, () -> null, () -> null, java.time.Instant::now);
        assertTrue(checkout.processorLive(CFPW));
    }

    @Test
    public void aSandboxCheckoutIsADryRunThatKeepsTheCart() {
        final Person ken = StoreFlow.ken();
        final StoreFlow flow = StoreFlow.of(ken);
        assertTrue(flow.checkout().isSandboxAllowed(CFPW), "the store's admin");
        assertFalse(flow.checkout().processorLive(CFPW), "CFPW's seeded processor is in Sandbox: test keys");
        assertFalse(flow.checkout().processorLive(" "));
        final int ordersBefore = DAO.getInstance().getStoreOrdersOfBuyer(ken.getId()).size();

        final PaymentCommands.Start started;
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(CFPW, StoreFlow.GOLDEN_CART)) {
            started = flow.checkout().begin(CFPW, null, StoreFlow.GOLDEN_TOTAL, true, true, StoreFlow.PAGE_URL);
            assertNotNull(started, request.growls().toString());
            assertEquals(request.cart(CFPW), CartCodec.normalize(StoreFlow.GOLDEN_CART), "the real cart is kept");
            assertTrue(request.written().isEmpty(), "no cookie is written at all");
        }
        final String paymentId = started.getPaymentId();
        assertTrue(flow.payment(paymentId).isSandbox());

        final PaymentCommands.Completion done = flow.checkout().complete(CFPW, paymentId, null);
        assertEquals(done.getStatus(), "sandbox");
        assertEquals(done.getDryRunLines().size(), 1, "what it would have written: the payment's row");
        assertNull(flow.orderOf(paymentId), "no order");
        assertNull(flow.checkout().orderOfPayment(CFPW, paymentId));
        assertEquals(DAO.getInstance().getStoreOrdersOfBuyer(ken.getId()).size(), ordersBefore);
        assertTrue(flow.rowsOf(paymentId).isEmpty(), "no ledger rows");
        assertTrue(flow.sent().isEmpty(), "no mail");
        assertNull(flow.payment(paymentId).getOrder().getFinalizedAt());
        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "sandbox", "and again");
        assertEquals(flow.checkout().cancel(CFPW, paymentId).getStatus(), "sandbox", "a finished dry run stands");

        // Only the store's staff may run one.
        final Person visitor = TestPeople.savedPerson("visitor");
        final StoreFlow plain = StoreFlow.of(visitor);
        assertFalse(plain.checkout().isSandboxAllowed(CFPW));
        final StoreCheckoutCommands.StartOutcome refused = plain.checkout().startOutcome(CFPW, StoreFlow.GOLDEN_CART,
                null, StoreFlow.GOLDEN_TOTAL, plain.accepted(CFPW), true, StoreFlow.PAGE_URL);
        assertEquals(refused.refusal(), StoreCheckoutCommands.Refusal.SANDBOX_NOT_ALLOWED);
        assertEquals(refused.message(), "Only the staff of this store can run a dry-run checkout.");
        assertFalse(plain.checkout().isSandboxAllowed(null));
        assertFalse(plain.checkout().isSandboxAllowed(" "));
        assertFalse(StoreFlow.as(visitor, TenancyFixtures::siteAdminCaller).checkout()
                .isSandboxAllowed(FakeData.BETA_ORG_ID), "no store, no sandbox, a site administrator's included");
    }

    // ------------------------------------------------------------------ refusals

    @Test
    public void everyRefusalSaysWhyAndStartsNothing() {
        final Person buyer = TestPeople.savedPerson("refused");
        final TestShops.Shop shop = TestShops.open("Refusals");
        @SuppressWarnings("unchecked")
        final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors = Mockito.mock(BiFunction.class);
        final StoreFlow flow = StoreFlow.of(buyer, processors);
        final List<CartLine> mug = List.of(new CartLine(shop.mugVariantId(), 1));
        final OrderAcceptance assent = flow.accepted(shop.orgId());
        assertNotNull(assent);

        // Nobody signed in.
        final StoreFlow anonymous = StoreFlow.as(buyer,
                () -> new Caller(null, false, AuditActor.system(), new PrivilegeCommands()));
        assertRefused(anonymous.checkout().startOutcome(shop.orgId(), mug, null, TestShops.MUG_TOTAL_CENTS, assent,
                false, StoreFlow.PAGE_URL), StoreCheckoutCommands.Refusal.NOT_SIGNED_IN,
                "Sign in to place your order.");

        // The cart.
        assertRefused(outcome(flow, shop, List.of(), null, 0L, assent), StoreCheckoutCommands.Refusal.NOT_PAYABLE,
                "Your cart is empty.");
        assertRefused(outcome(flow, shop, List.of(new CartLine("VN0SVCHTEM", 1)), null, 0L, assent),
                StoreCheckoutCommands.Refusal.NOT_PAYABLE, "This item is no longer in the store.");
        final StoreFlow atCfpw = StoreFlow.of(buyer, processors);
        assertRefused(atCfpw.checkout().startOutcome(CFPW, List.of(new CartLine(FakeStore.ROSARY_VARIANT_ID, 1),
                new CartLine(FakeStore.HOODIE_UNSOLD_VARIANT_ID, 1)), null, 0L, atCfpw.accepted(CFPW), false,
                StoreFlow.PAGE_URL), StoreCheckoutCommands.Refusal.NOT_PAYABLE, "This option is not available.");

        // The terms.
        assertRefused(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, null),
                StoreCheckoutCommands.Refusal.TERMS_REQUIRED,
                "Agree to the Terms of Sale and the Refund Policy to place your order.");

        // The pickup location.
        assertRefused(outcome(flow, shop, mug, "PKN0SVCH00", TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.NOT_PAYABLE,
                "That pickup location is no longer available. Choose another.");

        // The total the buyer saw is not the total now: a price changed between the cart page and Pay.
        shop.changeMug(product -> product.getVariants().get(0).setPriceCents(1200L));
        assertRefused(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.TOTAL_CHANGED,
                "The total of your order changed to $13.20. Review your cart, then pay again.");
        shop.changeMug(product -> product.getVariants().get(0).setPriceCents(TestShops.MUG_CENTS));

        // Nothing above reached the processor or wrote a payment.
        Mockito.verifyNoInteractions(processors);
        assertTrue(paymentsOf(buyer).isEmpty(), "nothing was started, so nothing can be charged");
        assertTrue(flow.sent().isEmpty());
    }

    @Test
    public void aStoreThatIsClosedOrSwitchedOffTakesNoOrder() {
        final Person buyer = TestPeople.savedPerson("closed");
        final TestShops.Shop shop = TestShops.open("Closed");
        final StoreFlow flow = StoreFlow.of(buyer);
        final List<CartLine> mug = List.of(new CartLine(shop.mugVariantId(), 1));
        final OrderAcceptance assent = flow.accepted(shop.orgId());

        // Its own admin closed it.
        shop.changeSettings(settings -> settings.setEnabled(false));
        assertRefused(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.STORE_CLOSED, "This store is not taking orders right now.");
        shop.changeSettings(settings -> settings.setEnabled(true));
        assertNull(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent).refusal(), "open again");

        // Its processor is switched off.
        final StoreFlow again = StoreFlow.of(buyer);
        shop.changeSettings(settings -> settings.setProcessorConfigId(PaymentProcessorConfig.Id.newInstance()
                .getValue()));
        assertRefused(outcome(again, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.STORE_CLOSED, "This store is not taking orders right now.");

        // A site administrator turned the store off: it does not exist for anyone.
        shop.available(false);
        assertRefused(outcome(again, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.STORE_CLOSED, "This store is not taking orders right now.");
        assertNull(again.checkout().acceptanceFor(shop.orgId(), null, null), "and its policies are not published");
        assertRefused(again.checkout().startOutcome(null, mug, null, TestShops.MUG_TOTAL_CENTS, assent, false,
                StoreFlow.PAGE_URL), StoreCheckoutCommands.Refusal.STORE_CLOSED,
                "This store is not taking orders right now.");
        assertEquals(paymentsOf(buyer).size(), 1, "only the one start that was allowed");
    }

    @Test
    public void anOrderIsTakenOnlyUnderBothPoliciesAsPublishedNow() {
        final Person buyer = TestPeople.savedPerson("policy");
        final TestShops.Shop shop = TestShops.open("Policies");
        final StoreFlow flow = StoreFlow.of(buyer);
        final List<CartLine> mug = List.of(new CartLine(shop.mugVariantId(), 1));
        final OrderAcceptance assent = flow.accepted(shop.orgId());
        assertEquals(assent.getTermsDocId(), shop.termsDocId());
        assertEquals(assent.getRefundDocId(), shop.refundDocId());
        final OrderAcceptance trimmed = flow.checkout().acceptanceFor(shop.orgId(), "  ", "x".repeat(400));
        assertNull(trimmed.getIp(), "a blank address is none");
        assertEquals(trimmed.getUserAgent().length(), StoreCheckoutCommands.MAX_USER_AGENT);

        // An assent to a version that is no longer the published one.
        final OrderAcceptance stale = OrderAcceptance.builder().termsDocId(assent.getTermsDocId())
                .termsVersion(assent.getTermsVersion()).termsSha256("0".repeat(64))
                .refundDocId(assent.getRefundDocId()).refundVersion(assent.getRefundVersion())
                .refundSha256(assent.getRefundSha256()).acceptedAt(assent.getAcceptedAt()).build();
        assertRefused(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, stale),
                StoreCheckoutCommands.Refusal.TERMS_REQUIRED,
                "Agree to the Terms of Sale and the Refund Policy to place your order.");

        // The Refund Policy is taken down: nobody can agree to what nobody can read.
        shop.changePolicy(shop.refundDocId(), doc -> doc.setRetired(true));
        assertNull(flow.checkout().acceptanceFor(shop.orgId(), StoreFlow.REMOTE_ADDR, StoreFlow.USER_AGENT));
        assertRefused(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.TERMS_REQUIRED,
                "Agree to the Terms of Sale and the Refund Policy to place your order.");
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(shop.orgId(), mug)) {
            assertNull(flow.checkout().begin(shop.orgId(), null, TestShops.MUG_TOTAL_CENTS, true, false,
                    StoreFlow.PAGE_URL));
            assertEquals(request.growls(), List.of("Your order was not started: "
                    + "Agree to the Terms of Sale and the Refund Policy to place your order."));
            assertEquals(request.cart(shop.orgId()), mug, "a refused start leaves the cart alone");
        }
        assertTrue(paymentsOf(buyer).isEmpty());
    }

    @Test
    public void theCheckboxUntickedOrARetiredPickupLocationStartsNothing() {
        final Person buyer = TestPeople.savedPerson("pickup");
        final TestShops.Shop shop = TestShops.open("Pickups");
        final StoreFlow flow = StoreFlow.of(buyer);
        final List<CartLine> mug = List.of(new CartLine(shop.mugVariantId(), 1));
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(shop.orgId(), mug)) {
            assertNull(flow.checkout().begin(shop.orgId(), null, TestShops.MUG_TOTAL_CENTS, false, false,
                    StoreFlow.PAGE_URL), "the page's required checkbox was not ticked");
            assertEquals(request.growls(), List.of("Your order was not started: "
                    + "Agree to the Terms of Sale and the Refund Policy to place your order."));
        }

        // The location the buyer chose was retired while they were at the cart; another is still open.
        final OrderAcceptance assent = flow.accepted(shop.orgId());
        shop.changeSettings(settings -> settings.setPickupLocations(List.of(retired(settings.getPickupLocations()
                .get(0)), PickupLocation.builder().id("PKSEC0ND00").name("Back Door").ratePpm(50_000).build())));
        assertRefused(outcome(flow, shop, mug, shop.pickupId(), TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.NOT_PAYABLE,
                "That pickup location is no longer available. Choose another.");
        // Then the store retires its last one.
        shop.changeSettings(settings -> settings.getPickupLocations().forEach(place -> place.setRetired(true)));
        assertRefused(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.NOT_PAYABLE,
                "This store has no pickup location right now, so orders cannot be placed.");
        assertTrue(paymentsOf(buyer).isEmpty());
    }

    /** A store with two places to pick up asks which: the tax is not final until one is chosen. */
    @Test
    public void aStoreWithSeveralPickupLocationsNeedsOneChosen() {
        final Person buyer = TestPeople.savedPerson("several");
        final TestShops.Shop shop = TestShops.open("Several");
        final StoreFlow flow = StoreFlow.of(buyer);
        final List<CartLine> mug = List.of(new CartLine(shop.mugVariantId(), 1));
        shop.changeSettings(settings -> settings.setPickupLocations(List.of(settings.getPickupLocations().get(0),
                PickupLocation.builder().id("PKSEC0ND00").name("Back Door")
                        .jurisdictionLabel("Other County").ratePpm(50_000).build())));
        final OrderAcceptance assent = flow.accepted(shop.orgId());

        assertRefused(outcome(flow, shop, mug, null, TestShops.MUG_TOTAL_CENTS, assent),
                StoreCheckoutCommands.Refusal.PICKUP_REQUIRED, "Choose where you will pick up your order.");
        final StoreCheckoutCommands.StartOutcome chosen = outcome(flow, shop, mug, "PKSEC0ND00", 1050L, assent);
        assertNull(chosen.refusal(), chosen.message());
        assertEquals(flow.payment(chosen.start().getPaymentId()).getOrder().getPickup().getName(), "Back Door");
        assertEquals(flow.payment(chosen.start().getPaymentId()).getTotalChargedCents(), 1050L, "taxed where chosen");
    }

    /** The processor refuses the order: the payment is FAILED, the hold is given back, and the cart is still there. */
    @Test
    public void aProcessorThatRefusesTheOrderFailsThePaymentAndKeepsTheCart() {
        final Person buyer = TestPeople.savedPerson("procfail");
        final PaymentProcessor refusing = Mockito.mock(PaymentProcessor.class);
        Mockito.when(refusing.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenThrow(new PaymentProcessor.ProcessorException("card networks are down"));
        final StoreFlow base = StoreFlow.of(buyer);
        final StoreOrders hooks = Mockito.spy(base.orders());
        final StoreFlow flow = base.withHooks(hooks, (config, sandbox) -> refusing);

        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(CFPW, StoreFlow.GOLDEN_CART)) {
            final StoreCheckoutCommands.StartOutcome outcome = flow.checkout().startOutcome(CFPW,
                    StoreCartCookies.lines(CFPW), null, StoreFlow.GOLDEN_TOTAL, flow.accepted(CFPW), false,
                    StoreFlow.PAGE_URL);
            assertNull(outcome.start());
            assertEquals(outcome.refusal(), StoreCheckoutCommands.Refusal.NOT_STARTED);
            assertNull(outcome.message(), "the payment pipeline said why itself");
            assertEquals(request.growls(), List.of("Payment not started: card networks are down "
                    + "Nothing was charged."));
            assertEquals(request.cart(CFPW), CartCodec.normalize(StoreFlow.GOLDEN_CART));
            assertTrue(request.written().isEmpty());
        }
        final List<Payment> mine = paymentsOf(buyer);
        assertEquals(mine.size(), 1);
        assertEquals(mine.get(0).getStatus(), Payment.Status.FAILED);
        Mockito.verify(hooks, Mockito.atLeastOnce()).released(ArgumentMatchers.argThat(
                payment -> mine.get(0).getPaymentId().equals(payment.getPaymentId())));
        assertTrue(DAO.getInstance().getStoreOrdersOfBuyer(buyer.getId()).isEmpty());
    }

    /**
     * The last of something sold between the quote and the hold: nothing is started, no payment row exists, and
     * the cart is still there for the buyer to change.
     */
    @Test
    public void aCartThatSoldOutBeforeItCouldBeHeldStartsNothing() {
        final Person buyer = TestPeople.savedPerson("soldout");
        final StoreFlow flow = StoreFlow.of(buyer);
        final InventoryModule soldOut = Mockito.mock(InventoryModule.class);
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(CFPW, StoreFlow.GOLDEN_CART);
                MockedStatic<StoreModules> modules = Mockito.mockStatic(StoreModules.class,
                        Mockito.CALLS_REAL_METHODS)) {
            modules.when(() -> StoreModules.inventory(ArgumentMatchers.any())).thenReturn(soldOut);
            assertRefused(flow.checkout().startOutcome(CFPW, StoreCartCookies.lines(CFPW), null,
                    StoreFlow.GOLDEN_TOTAL, flow.accepted(CFPW), false, StoreFlow.PAGE_URL),
                    StoreCheckoutCommands.Refusal.OUT_OF_STOCK,
                    "Something in your cart sold out just now. Review your cart, then try again.");
            assertEquals(request.cart(CFPW), CartCodec.normalize(StoreFlow.GOLDEN_CART));
            assertTrue(request.written().isEmpty());
        }
        assertTrue(paymentsOf(buyer).isEmpty(), "no payment was created for a cart that could not be held");
        assertTrue(flow.sent().isEmpty());
    }

    /**
     * A shop that collects no tax bills the price alone, and one that can send no mail still takes the order: the
     * payment's trail says the confirmation did not go out, which is the only place anybody would learn it.
     */
    @Test
    public void anOrderWithNoTaxAndNoConfirmationIsStillAnOrderAndTheTrailSaysSo() throws IOException {
        final Person buyer = TestPeople.savedPerson("notaxnomail");
        final TestShops.Shop shop = TestShops.open("Quiet");
        shop.changeSettings(StoreCheckoutCommandsTest::collectNoTax);
        final Organization org = DAO.getInstance().getOrganization(Organization.Id.from(shop.orgId()), Cached.NO)
                .orElseThrow();
        org.getPaymentDefaults().setMailFrom(null);
        assertTrue(DAO.getInstance().saveOrganization(org));
        final StoreFlow flow = StoreFlow.of(buyer);

        final String paymentId = flow.start(shop.orgId(), List.of(new CartLine(shop.mugVariantId(), 1)),
                TestShops.MUG_CENTS).getPaymentId();
        assertEquals(flow.checkout().complete(shop.orgId(), paymentId, null).getStatus(), "recorded");

        final StoreOrder order = flow.orderOf(paymentId);
        assertEquals(order.getTaxMode(), TaxMode.NONE);
        assertEquals(order.getTaxCents(), 0L);
        assertEquals(order.getTotalCents(), TestShops.MUG_CENTS);
        final Transaction bill = flow.rowsOf(paymentId).get(0);
        assertEquals(bill.getNote(), "Store order " + order.getOrderNumber() + ": 1 x Mug $10.00");
        assertEquals(bill.getAmount(), -10f);
        assertTrue(flow.sent().isEmpty(), "no From, so no confirmation");
        Mockito.verify(flow.audit()).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(false),
                ArgumentMatchers.eq("Confirmation email was not sent"), ArgumentMatchers.any());

        // A refund event that reports nothing refunded leaves a new order exactly as it is.
        assertNotNull(FakeProcessor.refund(flow.payment(paymentId).getOrderRef(), 0L));
        flow.payments().refundFromWebhook(paymentId);
        assertEquals(flow.orderOf(paymentId).getStatus(), OrderStatus.NEW);
        assertEquals(flow.orderOf(paymentId).getRefundedCents(), 0L);
        assertTrue(flow.orderOf(paymentId).getRefunds().isEmpty());
    }

    private static void collectNoTax(final StoreSettings settings) {
        settings.setCollectsTax(false);
        settings.setTaxMode(TaxMode.NONE);
    }

    // ------------------------------------------------------------------ giving a payment up

    @Test
    public void cancelPutsTheCartBackFromThePaymentsOrderAndReleasesItOnce() {
        final Person buyer = TestPeople.savedPerson("cancel");
        final StoreFlow base = StoreFlow.of(buyer);
        final StoreOrders hooks = Mockito.spy(base.orders());
        final StoreFlow flow = base.withHooks(hooks, PaymentProcessors::forConfig);
        final String paymentId;
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(CFPW, StoreFlow.GOLDEN_CART)) {
            paymentId = flow.checkout().begin(CFPW, null, StoreFlow.GOLDEN_TOTAL, true, false, StoreFlow.PAGE_URL)
                    .getPaymentId();
            assertTrue(request.cart(CFPW).isEmpty());
        }

        // The processor's cancel address: a new request, from a browser whose cart was emptied.
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            final PaymentCommands.Completion canceled = flow.checkout().cancel(CFPW, paymentId);
            assertEquals(canceled.getStatus(), "cancelled");
            assertEquals(canceled.getMessage(), "This payment was canceled; nothing was charged.");
            assertEquals(request.cart(CFPW), CartCodec.normalize(StoreFlow.GOLDEN_CART),
                    "the cart is back, from the payment's own order lines");
            assertEquals(request.written().size(), 1);
            assertEquals(request.written().get(0).getMaxAge(), CartCodec.MAX_AGE_SECONDS);
        }
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.CANCELLED);
        Mockito.verify(hooks, Mockito.times(1)).released(ArgumentMatchers.any());
        assertNull(flow.orderOf(paymentId));
        assertTrue(flow.rowsOf(paymentId).isEmpty());
        assertTrue(flow.sent().isEmpty());

        // A reload of the cancel page, and the return page after it: the same answer, no second release, and a
        // cart the buyer has built since is never overwritten.
        final List<CartLine> newer = List.of(new CartLine(FakeStore.ROSARY_VARIANT_ID, 5));
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(CFPW, newer)) {
            assertEquals(flow.checkout().cancel(CFPW, paymentId).getStatus(), "cancelled");
            assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "cancelled");
            assertEquals(request.cart(CFPW), newer);
            assertTrue(request.written().isEmpty());
        }
        // Once the response is on its way the cookie cannot be written: nothing is claimed, nothing throws.
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open().committed()) {
            assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "cancelled");
            assertTrue(request.written().isEmpty());
        }
        Mockito.verify(hooks, Mockito.times(1)).released(ArgumentMatchers.any());
    }

    /** A cancel never pushes a payment forward: one that is recorded, or still settling, is answered as it stands. */
    @Test
    public void cancelAnswersAPaymentItCannotGiveUpAsItStands() {
        final Person buyer = TestPeople.savedPerson("standing");
        final StoreFlow flow = StoreFlow.of(buyer, INLINE);
        final String recorded = flow.buyGolden();
        final PaymentCommands.Completion stands = flow.checkout().cancel(CFPW, recorded);
        assertEquals(stands.getStatus(), "recorded");
        assertEquals(stands.getMessage(), "Payment already recorded.");
        assertEquals(flow.orderOf(recorded).getStatus(), OrderStatus.NEW);

        final PaymentCommands.Start settling = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL);
        assertTrue(flow.payments().fakeMarkAsync(settling.getClientSecret()));
        final PaymentCommands.Completion pending = flow.checkout().cancel(CFPW, settling.getPaymentId());
        assertEquals(pending.getStatus(), "pending");
        assertEquals(pending.getMessage(), "Not canceled");
        assertEquals(flow.payment(settling.getPaymentId()).getStatus(), Payment.Status.CREATED);
    }

    /**
     * A bank debit: accepted, then settling for days. The payment stays CREATED and there is no order. When the
     * bank returns it, the payment FAILS: nothing is on the ledger, the buyer is told by the store's own mail, the
     * hold is released once, and their next visit puts the cart back.
     */
    @Test
    public void aBankDebitThatSettlesAndThenFailsLeavesNoOrderNoRowsAndOneNotice() {
        final Person buyer = TestPeople.savedPerson("debit");
        final StoreFlow base = StoreFlow.of(buyer, INLINE);
        final StoreOrders hooks = Mockito.spy(base.orders());
        final StoreFlow flow = base.withHooks(hooks, INLINE);
        final PaymentCommands.Start started = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL);
        final String paymentId = started.getPaymentId();
        assertTrue(flow.payments().fakeMarkAsync(started.getClientSecret()));

        final PaymentCommands.Completion pending = flow.checkout().complete(CFPW, paymentId, null);
        assertEquals(pending.getStatus(), "pending");
        assertTrue(pending.getMessage().contains("Nothing more is needed from you"), pending.getMessage());
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.CREATED, "settling: still CREATED");
        assertNull(flow.orderOf(paymentId), "and no order until the money is in");
        assertTrue(flow.rowsOf(paymentId).isEmpty());
        assertTrue(flow.sent().isEmpty());

        assertTrue(flow.payments().failFromWebhook(paymentId, "the bank returned the debit"));

        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.FAILED);
        assertNull(flow.orderOf(paymentId));
        assertTrue(flow.rowsOf(paymentId).isEmpty(), "nothing on the ledger");
        assertEquals(cfpwBalanceCents(buyer), 0L);
        Mockito.verify(hooks, Mockito.times(1)).released(ArgumentMatchers.any());
        final String number = flow.payment(paymentId).getOrder().getOrderNumber();
        assertEquals(flow.sent().size(), 1, "the notice, and no staff mail: there is no order");
        final StoreFlow.Sent notice = flow.sent().get(0);
        assertEquals(notice.to(), buyer.getEmail());
        assertEquals(notice.from(), "CFPW <no-reply@example.com>", "from the selling organization's own rung");
        assertEquals(notice.subject(), "Payment not completed - store order " + number);
        assertTrue(notice.body().contains("your payment of <b>$126.60</b> for <b>store order " + number + "</b> did "
                + "not go\nthrough: the bank returned the debit."), notice.body());
        assertFalse(notice.body().contains("{{"), notice.body());
        Mockito.verifyNoInteractions(flow.tripMailer());

        // A redelivered event: nothing more.
        assertFalse(flow.payments().failFromWebhook(paymentId, "the bank returned the debit"));
        assertEquals(flow.sent().size(), 1);
        Mockito.verify(hooks, Mockito.times(1)).released(ArgumentMatchers.any());

        // The buyer comes back: told it failed, and the cart is theirs again.
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "failed");
            assertEquals(request.cart(CFPW), CartCodec.normalize(StoreFlow.GOLDEN_CART));
            assertEquals(flow.checkout().cancel(CFPW, paymentId).getStatus(), "failed");
        }
    }

    /** A debit that clears: the webhook records it days later, with nobody signed in, and the order is written then. */
    @Test
    public void aBankDebitThatClearsIsRecordedByTheWebhook() {
        final Person buyer = TestPeople.savedPerson("cleared");
        final StoreFlow flow = StoreFlow.of(buyer, INLINE);
        final PaymentCommands.Start started = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL);
        assertTrue(flow.payments().fakeMarkAsync(started.getClientSecret()));
        assertEquals(flow.checkout().complete(CFPW, started.getPaymentId(), null).getStatus(), "pending");
        assertNull(flow.orderOf(started.getPaymentId()));

        assertEquals(flow.payments().fakeSettle(started.getClientSecret()).getStatus(), "recorded");

        assertNotNull(flow.orderOf(started.getPaymentId()));
        assertEquals(flow.rowsOf(started.getPaymentId()).size(), 2);
        assertEquals(flow.sentTo(buyer.getEmail()).size(), 1);
    }

    /**
     * "Failed" is not always "given up": a completion that could not even ask the processor (its credentials are
     * gone, it cannot be built) answers failed while the payment is still CREATED, and may yet be paid (the
     * webhook, a retry, an administrator's Finish). The cart comes back only for a payment that is truly CANCELLED
     * or FAILED: a buyer handed a full cart for an order that then goes through would pay for it twice.
     */
    @Test
    public void theCartIsNotPutBackWhileThePaymentCanStillBePaid() {
        final Person buyer = TestPeople.savedPerson("stillopen");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        final StoreFlow unreachable = flow.door(() -> TenancyFixtures.callerFor(buyer),
                StoreCheckoutCommandsTest::credentialsMissing, new PaymentRecorder());

        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            final PaymentCommands.Completion outcome = unreachable.checkout().complete(CFPW, paymentId, null);
            assertEquals(outcome.getStatus(), "failed");
            assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.CREATED, "not given up: still open");
            assertTrue(request.cart(CFPW).isEmpty(), "so the cart stays with the payment");
            assertTrue(request.written().isEmpty());
        }

        // The payment goes through after all: one order, and the buyer was never handed a second cart to pay.
        assertEquals(flow.payments().completeFromWebhook(paymentId).getStatus(), "recorded");
        assertNotNull(flow.orderOf(paymentId));
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded");
            assertTrue(request.cart(CFPW).isEmpty());
        }
    }

    private static PaymentProcessor credentialsMissing(final PaymentProcessorConfig config, final Boolean sandbox) {
        throw new PaymentProcessor.ProcessorException("The payment processor is not configured.");
    }

    // ------------------------------------------------------------------ whose payment

    @Test
    public void completeAndCancelRefuseAnotherPersonsAndAnotherOrganizationsPayment() {
        final Person buyer = TestPeople.savedPerson("owner");
        final Person stranger = TestPeople.savedPerson("stranger");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        final StoreCheckoutCommands theirs = StoreFlow.of(stranger).checkout();

        for (final PaymentCommands.Completion refused : List.of(
                theirs.complete(CFPW, paymentId, null), theirs.cancel(CFPW, paymentId),
                flow.checkout().complete(FakeData.ACME_ORG_ID, paymentId, null),
                flow.checkout().cancel(FakeData.ACME_ORG_ID, paymentId),
                flow.checkout().complete(null, paymentId, null), flow.checkout().complete(CFPW, " ", null),
                flow.checkout().complete(CFPW, "no-such-payment", null),
                StoreFlow.as(buyer, TenancyFixtures::siteAdminCaller).checkout().complete(CFPW, paymentId, null),
                StoreFlow.as(buyer, () -> new Caller(null, false, AuditActor.system(), new PrivilegeCommands()))
                        .checkout().cancel(CFPW, paymentId))) {
            assertEquals(refused.getStatus(), "notfound");
            assertEquals(refused.getMessage(), "Unknown payment.");
        }
        assertNull(theirs.orderOfPayment(CFPW, paymentId));
        assertNull(flow.checkout().orderOfPayment(FakeData.ACME_ORG_ID, paymentId));
        assertEquals(flow.payment(paymentId).getStatus(), Payment.Status.CREATED, "untouched by all of them");
        assertNull(flow.orderOf(paymentId));

        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "recorded", "its own buyer's");
        assertNull(theirs.orderOfPayment(CFPW, paymentId), "recorded, and still not the stranger's to read");
    }

    // ------------------------------------------------------------------ held payments

    /**
     * The processor captured a different amount than the order's total: the payment is HELD in CAPTURED and NO
     * order exists, from any door, until an administrator's Finish.
     */
    @Test
    public void aPaymentHeldForAGrossMismatchWritesNoOrderUntilAnAdministratorFinishesIt() {
        final Person buyer = TestPeople.savedPerson("held");
        final StoreFlow flow = StoreFlow.of(buyer);
        final String paymentId = flow.start(CFPW, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL).getPaymentId();
        assertTrue(flow.payments().fakeCaptureShort(flow.payment(paymentId).getOrderRef()));

        final PaymentCommands.Completion held = flow.checkout().complete(CFPW, paymentId, null);
        assertEquals(held.getStatus(), "mismatch");
        assertEquals(held.getMessage(), "Your payment was received and is waiting for an administrator to review "
                + "it. You will not be charged again.");
        final Payment stored = flow.payment(paymentId);
        assertEquals(stored.getStatus(), Payment.Status.CAPTURED);
        assertEquals(stored.getHeldReason(), "the processor captured $126.59, not the expected $126.60");
        assertNull(flow.orderOf(paymentId));
        assertTrue(flow.rowsOf(paymentId).isEmpty(), "held before anything is recorded");
        assertTrue(flow.sent().isEmpty());

        // The buyer's reload and the webhook both answer the hold and write nothing.
        assertEquals(flow.checkout().complete(CFPW, paymentId, null).getStatus(), "mismatch");
        assertEquals(flow.payments().completeFromWebhook(paymentId).getStatus(), "mismatch");
        assertNull(flow.orderOf(paymentId));
        assertEquals(flow.checkout().cancel(CFPW, paymentId).getStatus(), "pending", "captured money is not canceled");

        final StoreFlow admin = flow.door(TenancyFixtures::siteAdminCaller, PaymentProcessors::forConfig,
                new PaymentRecorder());
        assertEquals(admin.payments().holdOf(stored), "the processor captured $126.59, not the expected $126.60");
        assertEquals(admin.payments().adminComplete(paymentId).getStatus(), "recorded");
        final StoreOrder order = flow.orderOf(paymentId);
        assertNotNull(order);
        assertEquals(order.getTotalCents(), StoreFlow.GOLDEN_TOTAL, "the order is what was agreed");
        assertEquals(flow.rowsOf(paymentId).size(), 2);
        assertEquals(cfpwBalanceCents(buyer), 0L);
        assertEquals(flow.sentTo(buyer.getEmail()).size(), 1);
        Mockito.verify(admin.audit()).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.endsWith("; it was held (the processor captured $126.59, not the expected $126.60) "
                        + "and an administrator finished it"), ArgumentMatchers.any());
    }

    // ------------------------------------------------------------------ membership

    /**
     * Buying from a store joins nobody to its organization (owner-locked): a buyer who was not a member is not one
     * afterwards, in either store the app keeps membership in, and still has their order and their statement.
     */
    @Test
    public void buyingDoesNotJoinTheBuyerToTheOrganization() {
        final Person outsider = TestPeople.savedPerson("outsider");
        final Organization other = TenancyFixtures.org("Elsewhere", outsider);
        final Organization.Id cfpw = Organization.Id.from(CFPW);
        final List<Organization.Id> orgsBefore = List.copyOf(TenancyFixtures.reload(outsider).getOrgIds());
        assertEquals(orgsBefore, List.of(other.getId()));
        assertTrue(DAO.getInstance().getOrgMember(cfpw, outsider.getId(), Cached.NO).isEmpty());

        final StoreFlow flow = StoreFlow.of(outsider);
        final String paymentId = flow.buyGolden();

        assertNotNull(flow.orderOf(paymentId));
        assertEquals(List.copyOf(TenancyFixtures.reload(outsider).getOrgIds()), orgsBefore,
                "Person.orgIds is what it was");
        assertTrue(DAO.getInstance().getOrgMember(cfpw, outsider.getId(), Cached.NO).isEmpty(),
                "and no membership row was written");
        assertEquals(flow.orders().myOrders(CFPW).size(), 1, "the order is theirs to read all the same");
        assertEquals(cfpwBalanceCents(outsider), 0L);
    }

    // ------------------------------------------------------------------ fixtures

    private static StoreCheckoutCommands.StartOutcome outcome(final StoreFlow flow, final TestShops.Shop shop,
            final List<CartLine> lines, final String pickupId, final long expectedCents,
            final OrderAcceptance acceptance) {
        return flow.checkout().startOutcome(shop.orgId(), lines, pickupId, expectedCents, acceptance, false,
                StoreFlow.PAGE_URL);
    }

    private static PickupLocation retired(final PickupLocation place) {
        place.setRetired(true);
        return place;
    }

    private static void assertRefused(final StoreCheckoutCommands.StartOutcome outcome,
            final StoreCheckoutCommands.Refusal refusal, final String sentence) {
        assertNull(outcome.start(), "nothing is started");
        assertEquals(outcome.refusal(), refusal, outcome.message());
        assertEquals(outcome.message(), sentence);
        assertNull(outcome.orderId());
        assertNull(outcome.orderNumber());
    }

    /** Every payment this person ever started, whatever became of it. */
    private static List<Payment> paymentsOf(final Person person) {
        return DAO.getInstance().getAllPayments().stream()
                .filter(payment -> person.getId().equals(payment.getPayerId())).toList();
    }

    /** The person's balance with CFPW as the Balance page computes it, in cents. */
    private static long cfpwBalanceCents(final Person person) {
        final LedgerCommands ledger = new LedgerCommands(() -> TenancyFixtures.callerFor(person));
        return TenancyFixtures.onSite(SHARED, () -> ledger.statement(List.of(person.getId()), CFPW)).balanceCents();
    }

    private List<String> tripsOf(final Transaction row) {
        return txCmds.getBind().getBindings(txCmds.getBind().key(row.getUserId().getValue(), row.getTxId()),
                BindingType.TRANSACTION, BindingType.TRIP);
    }

    /**
     * The STORE audit records of one order, oldest first. The audit sink writes on its own thread, in order, so a
     * marker logged now is awaited first: once it can be read, everything logged before it can be too.
     */
    static List<AuditEvent> orderAudits(final StoreOrder order) {
        try {
            return awaitedOrderAudits(order);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static List<AuditEvent> awaitedOrderAudits(final StoreOrder order) throws InterruptedException {
        final String marker = "store-audit-marker-" + TestPeople.unique();
        Audit.builder(AuditAction.STORE, AuditOutcome.SUCCESS).actor(AuditActor.system()).org(order.getOrgId())
                .message(marker).log();
        TestWaits.awaitTrue(() -> !audited(marker).isEmpty(), "the audit sink never wrote the marker");
        return audited(order.getOrderNumber()).stream()
                .filter(event -> ("order:" + order.getOrderId()).equals(event.getTargetId()))
                .sorted(java.util.Comparator.comparing(AuditEvent::getTimestamp)).toList();
    }

    private static List<AuditEvent> audited(final String text) {
        return DAO.getInstance().getAuditEvents(AuditQuery.builder().action(AuditAction.STORE).text(text).limit(200)
                .build(), Cached.NO).getEvents();
    }
}
