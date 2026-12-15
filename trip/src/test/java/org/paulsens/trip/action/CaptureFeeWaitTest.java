package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.OptionalLong;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.Captures;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertTrue;

/**
 * Only a payer-pays capture waits for its fee ({@code PaymentProcessor.capture(orderRef, waitForFee)}): the fee is
 * the payer's, and one posted late is re-read so the credit is right. An organization-pays capture does not wait,
 * which saves two processor reads. Both doors that capture ask it: the payer's return ({@code completePayment}) and
 * the webhook reading the money of a payment given up here ({@code completeFromWebhook}). Every other capture test
 * matches the flag with {@code anyBoolean}, so this one pins it.
 */
public class CaptureFeeWaitTest {
    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @Test
    public void onlyAPayerPaysCaptureWaitsForItsFee() throws IOException {
        final Person payer = TestPeople.savedPerson("feewait");
        for (final FeesPaidBy feesPaidBy : List.of(FeesPaidBy.PAYER, FeesPaidBy.ORGANIZATION)) {
            final boolean waits = feesPaidBy == FeesPaidBy.PAYER;
            final String returned = "pi_wait_ret_" + feesPaidBy + TestPeople.unique();
            final String givenUp = "pi_wait_web_" + feesPaidBy + TestPeople.unique();
            final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
            Mockito.when(Captures.any(processor)).thenReturn(new PaymentProcessor.CaptureResult(
                    PaymentProcessor.CaptureResult.Status.COMPLETED, "ch_wait", 2000L, OptionalLong.of(60L), "card"));
            final PaymentCommands commands = commandsFor(payer, processor);
            commands.completePayment(stored(payer, returned, feesPaidBy, Payment.Status.CREATED), null);
            commands.completeFromWebhook(stored(payer, givenUp, feesPaidBy, Payment.Status.CANCELLED));
            Captures.of(Mockito.verify(processor), returned, waits);
            Captures.of(Mockito.verify(processor), givenUp, waits);
            Captures.of(Mockito.verify(processor, Mockito.never()), returned, !waits);
            Captures.of(Mockito.verify(processor, Mockito.never()), givenUp, !waits);
        }
    }

    /** The payer's commands over {@code processor}, with the confirmation mail answered by a mock. */
    private static PaymentCommands commandsFor(final Person payer, final PaymentProcessor processor) {
        final Caller caller = TestCallers.person(payer.getId());
        final PaymentMailer mailer = Mockito.mock(PaymentMailer.class);
        Mockito.when(mailer.sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(true);
        return new PaymentCommands(() -> caller, new OrgCommands(() -> caller), new AuditCommands(),
                new PaymentRecorder(), (config, sandbox) -> processor, () -> mailer,
                () -> new CheckoutCommands(() -> caller), () -> new StoreOrders(() -> caller));
    }

    /** A stored $20.00 payment on the inline trip in {@code status}; answers its id. */
    private static String stored(final Person payer, final String orderRef, final FeesPaidBy feesPaidBy,
            final Payment.Status status) throws IOException {
        final Payment payment = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 2000L)))
                .feesPaidBy(feesPaidBy).creditFeeCents(0L).totalChargedCents(2000L).status(status)
                .orderRef(orderRef).createdAt(LocalDateTime.now()).build();
        assertTrue(DAO.getInstance().createPayment(payment));
        return payment.getPaymentId();
    }
}
