package org.paulsens.trip.action;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The payment result's itemized statement ({@link PaymentStatement}, the owner's "Statement" design of 2026-12-14):
 * the lines add up to the total, the fee says whose it was, a refund and the payer show when they should, the
 * references follow the processor, the staff links reach staff only, and a stranger gets nothing.
 */
public class PaymentStatementTest {
    private Person payer;
    private Person member;

    @BeforeClass
    public void seed() throws IOException {
        FakeData.initFakeData();
        FakeData.addFakeData();
        payer = TestPeople.savedPerson("stmtpayer");
        member = TestPeople.savedPerson("stmtmember");
    }

    @Test
    public void aStripePaymentReadsAsItsPayerSeesIt() throws IOException {
        final Payment payment = stored(row(ProcessorType.STRIPE, "pi_" + TestPeople.unique()));
        final PaymentStatement.Statement statement = as(TestCallers.person(payer.getId())).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.lines().size(), 1);
        final PaymentStatement.Line line = statement.lines().getFirst();
        assertEquals(line.name(), PaymentLookup.nameOf(payer.getId()));
        assertEquals(line.trip(), PaymentMailer.tripTitleOf(FakeData.FAKE_TRIP_ID));
        assertEquals(line.amount(), "$1.30");
        assertTrue(line.you(), "the reader's own line");
        assertNull(statement.donation());
        assertEquals(statement.fee(), "$0.04", "the total less the credit");
        assertEquals(statement.feeNote(), "added to the total");
        assertEquals(statement.total(), "$1.34");
        assertNull(statement.refunded());
        assertNull(statement.paidBy(), "the reader paid");
        assertEquals(statement.orderRef().kind(), "stripePaymentId");
        assertEquals(statement.orderRef().labelKey(), "pay.lookup.stripePaymentId");
        assertEquals(statement.orderRef().value(), payment.getOrderRef());
        assertNull(statement.captureRef(), "Stripe is searched by Payment ID");
        assertEquals(statement.ours().kind(), "ourPaymentId");
        assertEquals(statement.ours().value(), payment.getPaymentId());
        assertFalse(statement.staff(), "a payer gets no staff links");
        assertNull(statement.stripeUrl());
        assertNull(statement.lookupUrl());
    }

    /**
     * A family's payment read by staff: every member's credit, the donation, the organization's fee at $0.00, a
     * refund, the payer named, and the two staff links.
     */
    @Test
    public void aFamilyPaymentReadByStaffItemizesEverything() throws IOException {
        final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique());
        payment.setAllocations(List.of(new Payment.Allocation(payer.getId(), 50_000L),
                new Payment.Allocation(member.getId(), 25_000L)));
        payment.setDonationCents(2_500L);
        payment.setFeesPaidBy(FeesPaidBy.ORGANIZATION);
        payment.setTotalChargedCents(77_500L);
        payment.setRefundedCents(25_000L);
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.siteAdmin()).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.lines().stream().map(PaymentStatement.Line::amount).toList(),
                List.of("$500.00", "$250.00"));
        assertFalse(statement.lines().getFirst().you(), "the reader is not on the payment");
        assertEquals(statement.donation(), "$25.00");
        assertEquals(statement.fee(), "$0.00", "the organization covered it");
        assertTrue(statement.feeNote().startsWith("covered by "), statement.feeNote());
        assertEquals(statement.refunded(), "$250.00");
        assertEquals(statement.paidBy(), PaymentLookup.nameOf(payer.getId()), "the reader did not pay");
        assertTrue(statement.staff());
        assertEquals(statement.stripeUrl(), "https://dashboard.stripe.com/payments/" + payment.getOrderRef());
        assertEquals(statement.lookupUrl(), "/admin/paymentLookup.jsf?q=" + payment.getPaymentId());
    }

    @Test
    public void aPayPalPaymentShowsItsTransactionId() throws IOException {
        final Payment payment = row(ProcessorType.PAYPAL, "5O190127TN364715T");
        payment.setCaptureId("3C679366HH908993F");
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.siteAdmin()).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.orderRef().kind(), "paypalOrderId");
        assertEquals(statement.captureRef().kind(), "paypalTransactionId");
        assertEquals(statement.captureRef().value(), "3C679366HH908993F");
        assertNull(statement.stripeUrl(), "no dashboard link for PayPal");
        assertNotNull(statement.lookupUrl(), "the lookup still");
    }

    @Test
    public void anOfflinePaymentHasOnlyOurId() throws IOException {
        final Payment payment = stored(row(ProcessorType.OFFLINE, "check 1042"));
        final PaymentStatement.Statement statement = as(TestCallers.person(payer.getId())).of(payment.getPaymentId());
        assertNotNull(statement);
        assertNull(statement.orderRef(), "a check number is the admin's note, not a processor reference");
        assertNull(statement.captureRef());
        assertEquals(statement.ours().value(), payment.getPaymentId());
    }

    /** A fee higher than quoted: the credit is smaller and the fee larger, and the lines still add up. */
    @Test
    public void aCreditShortStillAddsUpToTheTotal() throws IOException {
        final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique());
        payment.setFeeShortfallCents(2L);
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.person(payer.getId())).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.lines().getFirst().amount(), "$1.28", "as credited");
        assertEquals(statement.fee(), "$0.06");
        final long sum = statement.lines().stream().mapToLong(line -> cents(line.amount())).sum()
                + cents(statement.fee());
        assertEquals(sum, 134L, "the lines add up to the total");
    }

    @Test
    public void aStrangerAndNoPaymentGetNothing() throws IOException {
        final Payment payment = stored(row(ProcessorType.STRIPE, "pi_" + TestPeople.unique()));
        assertNull(as(TestCallers.person(Person.Id.newInstance())).of(payment.getPaymentId()), "not theirs");
        final PaymentStatement payerView = as(TestCallers.person(payer.getId()));
        assertNull(payerView.of(null));
        assertNull(payerView.of("  "));
        assertNull(payerView.of("no-such-payment"));
    }

    @Test
    public void aReferenceKindIsItsKeysLastSegment() {
        assertEquals(new PaymentStatement.Ref("pay.result.paypalTransactionId", "x").kind(), "paypalTransactionId");
        assertEquals(new PaymentStatement.Ref("plain", "x").kind(), "plain");
    }

    // ------------------------------------------------------------------ helpers

    private static PaymentStatement as(final Caller caller) {
        return new PaymentStatement(() -> caller);
    }

    private static long cents(final String formatted) {
        return new BigDecimal(formatted.replace("$", "").replace(",", "")).movePointRight(2).longValueExact();
    }

    /** A recorded payment of $1.34: $1.30 credited to the payer on the demo trip, a $0.04 fee the payer covered. */
    private Payment row(final ProcessorType type, final String orderRef) {
        final Payment payment = Payment.builder().tripId(FakeData.FAKE_TRIP_ID).orgId(FakeData.CFPW_ORG_ID)
                .payerId(payer.getId()).processorType(type).orderRef(orderRef)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 130L))).feesPaidBy(FeesPaidBy.PAYER)
                .totalChargedCents(134L).capturedGrossCents(134L).status(Payment.Status.RECORDED)
                .createdAt(LocalDateTime.now()).build();
        payment.setTestKeys(false);
        return payment;
    }

    private static Payment stored(final Payment payment) throws IOException {
        assertTrue(DAO.getInstance().createPayment(payment));
        return payment;
    }
}
