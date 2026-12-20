package org.paulsens.trip.action;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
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
        assertTrue(statement.itemized(), "recorded: the money moved");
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
        assertEquals(statement.orderRef().kind().wire(), "stripePaymentId");
        assertEquals(statement.orderRef().labelKey(), "pay.lookup.stripePaymentId");
        assertEquals(statement.orderRef().value(), payment.getOrderRef());
        assertNull(statement.captureRef(), "Stripe is searched by Payment ID");
        assertEquals(statement.ours().kind().wire(), "ourPaymentId");
        assertEquals(statement.ours().value(), payment.getPaymentId());
        assertFalse(statement.staff(), "a payer gets no staff links");
        assertNull(statement.stripeUrl());
        assertNull(statement.lookupPath());
        assertEquals(statement.orgId(), FakeData.CFPW_ORG_ID);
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
        payment.setCreditFeeCents(2_200L);
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.siteAdmin()).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.lines().stream().map(PaymentStatement.Line::amount).toList(),
                List.of("$500.00", "$250.00"));
        assertFalse(statement.lines().getFirst().you(), "the reader is not on the payment");
        assertEquals(statement.donation(), "$25.00");
        assertEquals(statement.fee(), "$0.00", "the organization covered it");
        assertEquals(statement.feeNote(), "covered by " + PaymentLookup.orgNameOf(payment));
        assertEquals(statement.refunded(), "$250.00");
        assertEquals(statement.paidBy(), PaymentLookup.nameOf(payer.getId()), "the reader did not pay");
        assertTrue(statement.staff());
        assertEquals(statement.stripeUrl(), "https://dashboard.stripe.com/payments/" + payment.getOrderRef());
        assertEquals(statement.lookupPath(), "/admin/paymentLookup.jsf?q=" + payment.getPaymentId());
    }

    @Test
    public void aPayPalPaymentShowsItsTransactionId() throws IOException {
        final Payment payment = row(ProcessorType.PAYPAL, "5O190127TN364715T");
        payment.setCaptureId("3C679366HH908993F");
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.siteAdmin()).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.orderRef().kind(), PaymentStatement.RefKind.PAYPAL_ORDER_ID);
        assertEquals(statement.captureRef().kind(), PaymentStatement.RefKind.PAYPAL_TRANSACTION_ID);
        assertEquals(statement.captureRef().labelKey(), "pay.result.paypalTransactionId");
        assertEquals(statement.captureRef().value(), "3C679366HH908993F");
        assertNull(statement.stripeUrl(), "no dashboard link for PayPal");
        assertNotNull(statement.lookupPath(), "the lookup still");
    }

    /** An offline payment: our id alone, and no fee line or note, since no processor charged one. */
    @Test
    public void anOfflinePaymentHasOnlyOurId() throws IOException {
        final Payment payment = row(ProcessorType.OFFLINE, "check 1042");
        payment.setTotalChargedCents(130L);
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.person(payer.getId())).of(payment.getPaymentId());
        assertNotNull(statement);
        assertNull(statement.orderRef(), "a check number is the admin's note, not a processor reference");
        assertNull(statement.captureRef());
        assertEquals(statement.ours().value(), payment.getPaymentId());
        assertNull(statement.fee(), "no processor, no fee line");
        assertNull(statement.feeNote());
        assertEquals(statement.total(), "$1.30");
    }

    /**
     * A fee higher than quoted: the credit is smaller and the fee larger, and the lines still add up; the note says the
     * extra came out of the credit (never all "added to the total"), as the confirmation mail does.
     */
    @Test
    public void aCreditShortStillAddsUpToTheTotal() throws IOException {
        final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique());
        payment.setFeeShortfallCents(2L);
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.person(payer.getId())).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.lines().getFirst().amount(), "$1.28", "as credited");
        assertEquals(statement.fee(), "$0.06");
        assertEquals(statement.feeNote(),
                "$0.04 added to the total as estimated, the other $0.02 taken from the credit");
        final long sum = statement.lines().stream().mapToLong(line -> cents(line.amount())).sum()
                + cents(statement.fee());
        assertEquals(sum, 134L, "the lines add up to the total");
    }

    /**
     * A bank-priced total on a trip that covers the bank fee, paid by card: the payer was quoted no fee, so the fee
     * line is what came out of the credit, and it says so (never "added to the total").
     */
    @Test
    public void aCoveredBankFeePaidByCardCameOutOfTheCredit() throws IOException {
        final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique());
        payment.setBankFeeCovered(true);
        payment.setPricedForMethod("us_bank_account");
        payment.setTotalChargedCents(130L);
        payment.setFeeShortfallCents(4L);
        stored(payment);
        final PaymentStatement.Statement statement = as(TestCallers.person(payer.getId())).of(payment.getPaymentId());
        assertNotNull(statement);
        assertEquals(statement.lines().getFirst().amount(), "$1.26");
        assertEquals(statement.fee(), "$0.04");
        assertEquals(statement.feeNote(), "taken from the credit");
        assertEquals(statement.total(), "$1.30");
    }

    /** No money moved (canceled, failed, still pending): the references only, nothing itemized or charged. */
    @Test
    public void aPaymentThatChargedNothingIsNotItemized() throws IOException {
        for (final Payment.Status status : List.of(Payment.Status.CREATED, Payment.Status.CANCELLED,
                Payment.Status.FAILED)) {
            final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique());
            payment.setStatus(status);
            stored(payment);
            final PaymentStatement.Statement statement =
                    as(TestCallers.person(payer.getId())).of(payment.getPaymentId());
            assertNotNull(statement, status.name());
            assertFalse(statement.itemized(), status.name());
            assertTrue(statement.lines().isEmpty(), status.name());
            assertNull(statement.total(), status.name());
            assertNull(statement.fee(), status.name());
            assertEquals(statement.ours().value(), payment.getPaymentId(), "the references stay");
        }
        final Payment captured = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique());
        captured.setStatus(Payment.Status.CAPTURED);
        stored(captured);
        assertTrue(as(TestCallers.person(payer.getId())).of(captured.getPaymentId()).itemized(),
                "captured: the money moved, the ledger write is owed");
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

    /** The wire names are the API's (docs/api-contract.md), fixed whatever the page's label keys are called. */
    @Test
    public void theReferenceKindsKeepTheirWireNames() {
        assertEquals(Arrays.stream(PaymentStatement.RefKind.values()).map(PaymentStatement.RefKind::wire)
                .toList(), List.of("stripePaymentId", "paypalOrderId", "processorReference", "paypalTransactionId",
                "ourPaymentId"));
        assertEquals(PaymentStatement.RefKind.orderRefOf(ProcessorType.STRIPE),
                PaymentStatement.RefKind.STRIPE_PAYMENT_ID);
        assertEquals(PaymentStatement.RefKind.orderRefOf(ProcessorType.FAKE),
                PaymentStatement.RefKind.PROCESSOR_REFERENCE);
        assertEquals(PaymentStatement.RefKind.orderRefOf(null), PaymentStatement.RefKind.PROCESSOR_REFERENCE);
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
        payment.setCreditFeeCents(4L);
        return payment;
    }

    private static Payment stored(final Payment payment) throws IOException {
        assertTrue(DAO.getInstance().createPayment(payment));
        return payment;
    }
}
