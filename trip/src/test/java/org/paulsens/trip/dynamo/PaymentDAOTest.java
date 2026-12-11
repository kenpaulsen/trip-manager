package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.util.List;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.LogCapture;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/** The payment state machine's persistence rules, against the in-memory fake's honest conditional puts. */
public class PaymentDAOTest {

    @Test
    public void createIsOnceOnly() throws IOException {
        final Payment payment = payment();
        assertTrue(DAO.getInstance().createPayment(payment));
        assertThrows(ConditionalCheckFailedException.class,
                () -> DAO.getInstance().createPayment(payment));
        assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow(), payment);
    }

    @Test
    public void transitionsAreConditionalOnTheStoredStatus() throws IOException {
        final Payment payment = payment();
        assertTrue(DAO.getInstance().createPayment(payment));

        payment.setStatus(Payment.Status.CAPTURED);
        payment.setCaptureId("CAP-1");
        assertTrue(DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED));

        // A concurrent return-page retry still holds CREATED expectations: it must lose, not double-write.
        final Payment racer = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        racer.setStatus(Payment.Status.CAPTURED);
        assertThrows(ConditionalCheckFailedException.class,
                () -> DAO.getInstance().transitionPayment(racer, Payment.Status.CREATED));

        payment.setStatus(Payment.Status.RECORDED);
        assertTrue(DAO.getInstance().transitionPayment(payment, Payment.Status.CAPTURED));
        assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.RECORDED);
    }

    @Test
    public void listingAndMissesBehave() throws IOException {
        final Payment payment = payment();
        assertTrue(DAO.getInstance().createPayment(payment));
        assertTrue(DAO.getInstance().getAllPayments().contains(payment));
        assertTrue(DAO.getInstance().getPayment("no-such-payment").isEmpty());
        assertTrue(DAO.getInstance().getPayment("  ").isEmpty());
        assertTrue(DAO.getInstance().getPayment(null).isEmpty());
    }

    private static Payment payment() {
        return Payment.builder()
                .tripId(FakeData.FAKE_TRIP_ID)
                .payerId(Person.Id.newInstance())
                .allocations(List.of(new Payment.Allocation(Person.Id.newInstance(), 47500L)))
                .feesPaidBy(FeesPaidBy.PAYER)
                .totalChargedCents(49200L)
                .build();
    }
    /**
     * The by-payer index lists a payer's unfinished payments, newest first, and every write path keeps a row in it:
     * a put is a whole-item replace, so a transition or a replace that dropped the top-level keys would drop it.
     */
    @Test
    public void aPayersOpenPaymentsAreFoundThroughEveryKindOfPut() throws IOException {
        final Person.Id payer = Person.Id.newInstance();
        final Payment older = Payment.builder().payerId(payer).totalChargedCents(100L)
                .createdAt(java.time.LocalDateTime.of(2026, 12, 1, 9, 0)).build();
        final Payment newer = Payment.builder().payerId(payer).totalChargedCents(200L)
                .createdAt(java.time.LocalDateTime.of(2026, 12, 9, 16, 12, 5, 123_000_000)).build();
        final Payment done = Payment.builder().payerId(payer).totalChargedCents(300L)
                .createdAt(java.time.LocalDateTime.of(2026, 12, 5, 9, 0)).build();
        assertTrue(DAO.getInstance().createPayment(older));
        assertTrue(DAO.getInstance().createPayment(newer));
        assertTrue(DAO.getInstance().createPayment(done));
        assertEquals(DAO.getInstance().openPaymentIdsOf(payer),
                List.of(newer.getPaymentId(), done.getPaymentId(), older.getPaymentId()));

        done.setStatus(Payment.Status.RECORDED);
        assertTrue(DAO.getInstance().transitionPayment(done, Payment.Status.CREATED));
        older.setStatus(Payment.Status.CAPTURED);
        assertTrue(DAO.getInstance().transitionPayment(older, Payment.Status.CREATED));
        final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(newer.getPaymentId()).orElseThrow();
        stored.payment().setWaitingOn(Payment.WaitingOn.VERIFY_BANK);
        assertTrue(DAO.getInstance().replacePaymentIfUnchanged(stored.payment(), stored.content()));
        assertEquals(DAO.getInstance().openPaymentIdsOf(payer), List.of(newer.getPaymentId(), older.getPaymentId()),
                "a recorded payment leaves the list; a held (captured) one and a replaced one stay");

        assertTrue(DAO.getInstance().openPaymentIdsOf(Person.Id.newInstance()).isEmpty());
        assertTrue(DAO.getInstance().openPaymentIdsOf(null).isEmpty());
        final Payment noDate = Payment.builder().payerId(payer).totalChargedCents(5L).build();
        assertTrue(DAO.getInstance().createPayment(noDate));
        assertTrue(!DAO.getInstance().openPaymentIdsOf(payer).contains(noDate.getPaymentId()),
                "no start time, no index entry (a sparse index skips it)");
    }

    /** Every payment of a payer, whatever its status (the Balance page's "View payment" links read this). */
    @Test
    public void everyPaymentOfAPayerIsFoundWhateverItsStatus() throws IOException {
        final Person.Id payer = Person.Id.newInstance();
        final Payment open = Payment.builder().payerId(payer).totalChargedCents(1L)
                .createdAt(java.time.LocalDateTime.of(2026, 12, 2, 9, 0)).build();
        final Payment done = Payment.builder().payerId(payer).totalChargedCents(2L)
                .status(Payment.Status.RECORDED).createdAt(java.time.LocalDateTime.of(2026, 12, 3, 9, 0)).build();
        assertTrue(DAO.getInstance().createPayment(open));
        assertTrue(DAO.getInstance().createPayment(done));
        assertEquals(DAO.getInstance().paymentIdsOf(payer), List.of(done.getPaymentId(), open.getPaymentId()));
        assertEquals(DAO.getInstance().openPaymentIdsOf(payer), List.of(open.getPaymentId()));
        assertTrue(DAO.getInstance().paymentIdsOf(null).isEmpty());
    }

    /**
     * A query the table refuses answers no ids, never an error page: a missing index is logged once (the app
     * deployed before the infrastructure), any other failure every time, so it never hides behind that line.
     */
    @Test
    public void aRefusedIndexQueryAnswersNothingAndOnlyAMissingIndexIsLoggedOnce() {
        final Persistence failing = Mockito.mock(Persistence.class);
        Mockito.when(failing.queryAll(ArgumentMatchers.any()))
                .thenThrow(ResourceNotFoundException.builder().message("no table").build())
                .thenThrow(ResourceNotFoundException.builder().message("no table").build())
                .thenThrow(DynamoDbException.builder().message("Rate exceeded").build())
                .thenThrow(DynamoDbException.builder().message("Rate exceeded").build());
        final PaymentDAO dao = new PaymentDAO(new com.fasterxml.jackson.databind.ObjectMapper(), failing);
        final Person.Id payer = Person.Id.newInstance();
        try (LogCapture log = LogCapture.of(PaymentDAO.class)) {
            assertTrue(dao.openPaymentIdsOf(payer).isEmpty());
            assertTrue(dao.paymentIdsOf(payer).isEmpty());
            assertTrue(dao.openPaymentIdsOf(payer).isEmpty());
            assertTrue(dao.openPaymentIdsOf(payer).isEmpty());
            assertEquals(log.lines().size(), 3, "one line for the missing index, one per other failure: "
                    + log.lines());
        }
        assertTrue(PaymentDAO.isMissingIndex(DynamoDbException.builder()
                .message("The table does not have the specified index: payerId-createdAt").build()));
        assertFalse(PaymentDAO.isMissingIndex(DynamoDbException.builder().message("Rate exceeded").build()));
        assertFalse(PaymentDAO.isMissingIndex(new IllegalStateException("x")));
    }

    /** The content compare-and-set: a row changed under the reader (by anyone, in any task) refuses the replace. */
    @Test
    public void replaceIsConditionalOnTheExactStoredContent() throws IOException {
        final Payment payment = Payment.builder().payerId(Person.Id.from("cas-payer")).totalChargedCents(100L)
                .status(Payment.Status.RECORDED).build();
        DAO.getInstance().createPayment(payment);
        final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(payment.getPaymentId()).orElseThrow();
        assertEquals(stored.payment().getPaymentId(), payment.getPaymentId());

        final Payment mine = stored.payment();
        mine.setRefundedCents(25L);
        assertTrue(DAO.getInstance().replacePaymentIfUnchanged(mine, stored.content()));
        assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getRefundedCents(), 25L);

        // A second writer holding the ORIGINAL read loses, even though the status is unchanged.
        final Payment theirs = stored.payment();
        theirs.setRefundedCents(10L);
        assertThrows(ConditionalCheckFailedException.class,
                () -> DAO.getInstance().replacePaymentIfUnchanged(theirs, stored.content()));
        assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getRefundedCents(), 25L);
        assertTrue(DAO.getInstance().getPaymentStored("no-such").isEmpty());
        assertTrue(DAO.getInstance().getPaymentStored(" ").isEmpty());
    }
}
