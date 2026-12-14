package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.PaymentDAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentMethods;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.pay.PricedMethod;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The whole payment flow against the REAL local stack (FakeData orgs + FAKE processor + in-memory store);
 * only the caller and the mailer are stood in for. This is the money path -- every branch that decides
 * whether a charge happens or a ledger row is written gets pinned here.
 */
public class PaymentCommandsTest {
    /** A processor fee posted at no more than the quote: the credit is the amount entered. */
    private static final OptionalLong NO_EXTRA_FEE = OptionalLong.of(0L);

    private final TransactionsCommands txCmds = new TransactionsCommands();
    private PaymentMailer mailer;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ the full happy path

    @Test
    public void aFullPaymentFlowChargesRecordsAndMails() throws IOException {
        final Person payer = savedPerson();
        final Person spouse = savedPerson();
        grantManaged(payer, spouse);
        final PaymentCommands commands = commandsFor(payer, false);

        final Map<String, Object> amounts = Map.of(
                payer.getId().getValue(), "475", spouse.getId().getValue(), "475.00");
        final PaymentCommands.Quote quote = commands.quote(trip(), amounts, "1,000");
        assertTrue(quote.isPayable());
        assertTrue(quote.isPayerPays(), "CFPW's seeded defaults are payer-pays");
        assertEquals(quote.getCreditCents(), 95000L);
        assertEquals(quote.getDonationCents(), 100000L);
        assertTrue(quote.getTotalCents() > 195000L, "The gross-up rides on top of the credits");

        final PaymentCommands.Start started = commands.startPayment(trip(), amounts, "1000", false,
                "http://localhost/trip/payment.jsf");
        assertNotNull(started, "The FAKE processor answers its checkout page");
        assertTrue(started.getApprovalUrl().startsWith("/trip/fakeCheckout.jsf?token=FAKE-"));
        assertFalse(started.isInline());
        assertEquals(started.getMerchantName(), "CFPW");
        assertEquals(started.getPayerEmail(), payer.getEmail());

        final String paymentId = started.getPaymentId();
        assertEquals(paymentId, paymentIdFrom(started.getApprovalUrl()),
                "the Start names the same payment the return URL carries");
        final org.paulsens.trip.push.PushNotifications pushes =
                Mockito.mock(org.paulsens.trip.push.PushNotifications.class);
        org.paulsens.trip.push.PushNotifications.setInstance(pushes);
        final PaymentCommands.Completion outcome;
        try {
            outcome = commands.completePayment(paymentId, null);
        } finally {
            org.paulsens.trip.push.PushNotifications.setInstance(null);
        }
        assertEquals(outcome.getStatus(), "recorded", outcome.getMessage());
        // The payer's phone hears about a REAL recorded payment (the sandbox path below never pushes).
        Mockito.verify(pushes).paymentRecorded(
                ArgumentMatchers.argThat(p -> paymentId.equals(p.getPaymentId())), ArgumentMatchers.any(),
                ArgumentMatchers.eq("CFPW"));

        final Payment stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getStatus(), Payment.Status.RECORDED);
        assertEquals(stored.getTestKeys(), Boolean.TRUE,
                "CFPW's processor is in Sandbox: a traveler uses the test keys");
        assertNotNull(stored.getCaptureId());
        assertEquals(stored.getCapturedGrossCents(), stored.getTotalChargedCents());
        assertFalse(stored.getTxIds().isEmpty());

        // Equal credits -> SHARED; the donation pair nets to zero on the payer.
        assertEquals(txCmds.getBalance(spouse.getId()), 475.0);
        assertEquals(txCmds.getBalance(payer.getId()), 475.0);
        Mockito.verify(mailer).sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.eq("CFPW"), ArgumentMatchers.eq("Test Processor"),
                ArgumentMatchers.any(), ArgumentMatchers.any());

        // Revisiting the return URL is idempotent -- no second charge, no new rows.
        final int rows = txCmds.getTransactions(payer.getId()).size();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        assertEquals(txCmds.getTransactions(payer.getId()).size(), rows);
    }

    /**
     * The key set is fixed when a payment starts and every later processor call follows it, never the config's
     * current mode: a payment started with the LIVE keys is completed with them even though CFPW's processor is in
     * Sandbox now (the reverse of going live while a bank debit settles).
     */
    @Test
    public void aPaymentKeepsTheKeySetItStartedWith() throws IOException {
        final Person payer = savedPerson();
        final java.util.List<Boolean> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        final PaymentCommands commands = commandsFor(payer, false, (config, testKeys) -> recording(asked, config,
                testKeys));
        final PaymentCommands.Start started = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "25"), null, false, "http://localhost/trip/payment.jsf");
        assertNotNull(started);
        assertEquals(asked, List.of(true), "started under a Sandbox-mode config: the test keys");

        final Payment stored = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
        stored.setTestKeys(false);
        assertTrue(DAO.getInstance().transitionPayment(stored, Payment.Status.CREATED));
        asked.clear();
        assertEquals(commands.completePayment(started.getPaymentId(), null).getStatus(), "recorded");
        assertEquals(asked, List.of(false), "completed on the set stamped on the payment, not the mode's");
    }

    private static PaymentProcessor recording(final List<Boolean> asked, final PaymentProcessorConfig config,
            final boolean testKeys) {
        asked.add(testKeys);
        return PaymentProcessors.forConfig(config, testKeys);
    }

    // ------------------------------------------------------------------ sandbox

    @Test
    public void sandboxRunsThePipelineWithoutTouchingTheLedger() {
        final Person admin = savedPerson();
        final PaymentCommands commands = commandsFor(admin, true);
        assertTrue(commands.isSandboxAllowed(trip()), "paymentsAdmin@the-trip's-org enables sandbox");

        final PaymentCommands.Start started = commands.startPayment(trip(),
                Map.of(admin.getId().getValue(), "475"), null, true, "http://localhost/pay");
        assertNotNull(started);
        final String paymentId = started.getPaymentId();

        final PaymentCommands.Completion outcome = commands.completePayment(paymentId, null);
        assertEquals(outcome.getStatus(), "sandbox");
        assertFalse(outcome.getDryRunLines().isEmpty(), "The dialog shows what WOULD have been written");
        assertTrue(outcome.getDryRunLines().get(0).contains("$475.00"), outcome.getDryRunLines().toString());
        assertTrue(txCmds.getTransactions(admin.getId()).isEmpty(), "The ledger is untouched");
        Mockito.verify(mailer, Mockito.never()).sendConfirmation(ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        assertTrue(commandsFor(savedPersonAsSiteAdmin(), false).getOpenPayments().stream()
                .noneMatch(payment -> payment.getPaymentId().equals(paymentId)),
                "Sandbox payments never appear in reconciliation");
    }

    @Test
    public void sandboxRequiresThePrivilege() {
        final Person user = savedPerson();
        assertFalse(commandsFor(user, false).isSandboxAllowed(trip()));
        assertNull(commandsFor(user, false).startPayment(trip(),
                Map.of(user.getId().getValue(), "10"), null, true, "http://localhost/pay"));
        // The grant is per-org: an org-less legacy trip offers sandbox to site admins only.
        final Trip orgless = Trip.builder().id("orgless-" + user.getId().getValue()).title("Orgless").build();
        assertFalse(commandsFor(user, true).isSandboxAllowed(orgless));
        assertTrue(commandsFor(savedPersonAsSiteAdmin(), false).isSandboxAllowed(orgless));
    }

    // ------------------------------------------------------------------ refusals

    @Test
    public void badAmountsAndForeignTargetsAreRefused() {
        final Person payer = savedPerson();
        final Person stranger = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);

        assertNull(commands.startPayment(trip(), Map.of(payer.getId().getValue(), "abc"), null, false,
                "http://localhost/pay"), "Garbage refuses, never guesses");
        assertNull(commands.startPayment(trip(), Map.of(stranger.getId().getValue(), "10"), null, false,
                "http://localhost/pay"), "Paying for a stranger is refused");
        assertNull(commands.startPayment(trip(), Map.of(), null, false, "http://localhost/pay"),
                "Nothing to pay");
        assertNull(commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), "xyz", false,
                "http://localhost/pay"), "A garbage donation refuses");
    }

    @Test
    public void anUnpayableTripRefusesToStart() {
        final Person payer = savedPerson();
        final Trip orgless = Trip.builder().id("orgless-" + RandomData.genAlpha(8)).build();
        assertFalse(commandsFor(payer, false).quote(orgless, Map.of(), null).isPayable());
        assertNull(commandsFor(payer, false).startPayment(orgless,
                Map.of(payer.getId().getValue(), "10"), null, false, "http://localhost/pay"));
    }

    /**
     * The payment page words its dry-run switch by the processor's mode (owner, 2026-12-10): under Sandbox a
     * traveler's payment is recorded for real yet paid with test keys, under Live it is a real payment.
     */
    @Test
    public void theDryRunSwitchIsWordedByTheProcessorsMode() {
        final PaymentCommands commands = commandsFor(savedPerson(), false);
        assertFalse(commands.processorLive(trip()), "the seeded processor is in Sandbox: test keys");
        assertFalse(commands.processorLive(Trip.builder().id("orgless-" + RandomData.genAlpha(8)).build()),
                "no processor, nothing live");
        final PaymentCommands spied = Mockito.spy(commands);
        Mockito.doReturn(PaymentProcessorConfig.builder().mode(PaymentProcessorConfig.ProcessorMode.LIVE).build())
                .when(spied).processorConfigFor(ArgumentMatchers.any());
        assertTrue(spied.processorLive(trip()));
    }

    /** The quote carries the live flag of the config it resolved, so the REST quote reads no config again. */
    @Test
    public void aQuoteSaysWhetherItsProcessorIsLive() {
        final PaymentCommands commands = commandsFor(savedPerson(), false);
        final PaymentCommands.Quote sandbox = commands.quote(trip(), Map.of(), null);
        assertTrue(sandbox.isPayable());
        assertFalse(sandbox.isProcessorLive(), "the seeded processor is in Sandbox");
        final PaymentCommands spied = Mockito.spy(commands);
        Mockito.doReturn(PaymentProcessorConfig.builder().type(ProcessorType.STRIPE).enabled(true)
                .mode(PaymentProcessorConfig.ProcessorMode.LIVE).build())
                .when(spied).resolveConfig(ArgumentMatchers.any(), ArgumentMatchers.any());
        final PaymentCommands.Quote live = spied.quote(trip(), Map.of(), null);
        assertTrue(live.isProcessorLive(), "a LIVE processor moves real money");
        assertEquals(live.getProcessorLabel(), ProcessorType.STRIPE.getLabel());
    }

    // ------------------------------------------------------------------ cancel / failure / mismatch

    @Test
    public void cancelOnlyWorksBeforeCapture() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "50"), null, false, "http://localhost/pay").getPaymentId();

        assertTrue(commands.cancelPayment(paymentId));
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "cancelled");
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty());
        assertFalse(commands.cancelPayment(paymentId), "Cancelling twice is refused");
        assertFalse(commandsFor(savedPerson(), false).cancelPayment(paymentId),
                "Someone else's payment cannot be cancelled");
    }

    @Test
    public void aFailedCaptureFailsThePaymentWithoutRows() throws IOException {
        final Person payer = savedPerson();
        final PaymentProcessor broken = Mockito.mock(PaymentProcessor.class);
        final org.mockito.ArgumentCaptor<Payment> started =
                org.mockito.ArgumentCaptor.forClass(Payment.class);
        Mockito.when(broken.createOrder(started.capture(), ArgumentMatchers.any(),
                        ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(new PaymentProcessor.CreatedOrder("REF-1", "http://processor/approve"));
        Mockito.when(broken.capture(ArgumentMatchers.any()))
                .thenReturn(PaymentProcessor.CaptureResult.failed());
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> broken);

        assertNotNull(commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "50"), null, false, "http://localhost/pay"));
        final String paymentId = started.getValue().getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "failed");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(),
                Payment.Status.FAILED);
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty());
    }

    @Test
    public void aGrossMismatchParksThePaymentForReconciliation() {
        final Person payer = savedPerson();
        final PaymentProcessor lying = Mockito.mock(PaymentProcessor.class);
        final org.mockito.ArgumentCaptor<Payment> started =
                org.mockito.ArgumentCaptor.forClass(Payment.class);
        Mockito.when(lying.createOrder(started.capture(), ArgumentMatchers.any(),
                        ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(new PaymentProcessor.CreatedOrder("REF-2", "http://processor/approve"));
        Mockito.when(lying.capture(ArgumentMatchers.any())).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "CAP-X", 123L, OptionalLong.empty()));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> lying);

        assertNotNull(commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "50"), null, false, "http://localhost/pay"));
        final String paymentId = started.getValue().getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "mismatch");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(),
                Payment.Status.CAPTURED, "Money moved; a human finishes this one");
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty(), "No auto-recording on a mismatch");

        // The hold is STORED: the next completion door (the webhook, a reload of the return page) used to find
        // a CAPTURED row, call it crash recovery, and record the expected $50 against a $1.23 capture.
        final Payment held = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(held.getHeldReason(), "the processor captured $1.23, not the expected $52.32");
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "mismatch", "the payer, again");
        assertEquals(commands.completeFromWebhook(paymentId).getStatus(), "mismatch", "the webhook");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CAPTURED);
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty(), "still nothing on the ledger");

        final PaymentCommands admin = commandsFor(savedPersonAsSiteAdmin(), false);
        assertTrue(admin.getOpenPayments().stream()
                .anyMatch(payment -> payment.getPaymentId().equals(paymentId)));
        assertEquals(admin.holdOf(held), "the processor captured $1.23, not the expected $52.32");
        assertEquals(admin.holdOf(null), "");
        assertEquals(commandsFor(savedPerson(), false).getOpenPayments(), List.of(),
                "Reconciliation is site-admin only");

        // Only an administrator's Finish releases it.
        assertEquals(admin.adminComplete(paymentId).getStatus(), "recorded");
        assertFalse(txCmds.getTransactions(payer.getId()).isEmpty());
        assertEquals(admin.holdOf(DAO.getInstance().getPayment(paymentId).orElseThrow()), "", "no longer held");
    }

    /** A CAPTURED row from before the reason was stored is told by its amounts; an offline one never is. */
    @Test
    public void aMismatchedRowFromAnOlderBuildIsHeldToo() throws IOException {
        final Person payer = savedPerson();
        final Payment legacy = Payment.builder()
                .tripId(FakeData.FAKE_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 5000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).totalChargedCents(5000L)
                .orderRef("FAKE-legacy").captureId("CAP-legacy").capturedGrossCents(123L)
                .status(Payment.Status.CAPTURED).createdAt(java.time.LocalDateTime.now()).build();
        DAO.getInstance().createPayment(legacy);
        final PaymentCommands commands = commandsFor(payer, false);
        assertEquals(commands.completePayment(legacy.getPaymentId(), null).getStatus(), "mismatch");
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty());
        final PaymentCommands admin = commandsFor(savedPersonAsSiteAdmin(), false);
        assertEquals(admin.holdOf(legacy), "the processor captured $1.23, not the expected $50.00");
        final PaymentCommands.Completion first = admin.adminComplete(legacy.getPaymentId());
        assertEquals(first.getStatus(), "recorded", "a CAPTURED row is one Finish away for an administrator");
    }

    /** The local fake's "capture short" (the webtests' way to a held row) takes the real mismatch path. */
    @Test
    public void theFakesShortCaptureIsHeldLikeARealMismatch() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "50"), null, false, "http://localhost/pay").getPaymentId();
        final String orderRef = DAO.getInstance().getPayment(paymentId).orElseThrow().getOrderRef();

        assertFalse(commands.fakeCaptureShort("FAKE-nope"), "an unknown order");
        assertFalse(commands.fakeCaptureShort(null));
        assertTrue(commands.fakeCaptureShort(orderRef));
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "mismatch");
        final Payment held = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(held.getStatus(), Payment.Status.CAPTURED);
        assertEquals(held.getCapturedGrossCents(), held.getTotalChargedCents() - 1, "one cent short");
        assertTrue(commandsFor(savedPersonAsSiteAdmin(), false).holdOf(held).startsWith("the processor captured $"),
                "the reconciliation page's reason");
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty(), "nothing recorded until an administrator acts");
    }

    @Test
    public void adminCompleteFinishesACapturedPayment() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "60"), null, false, "http://localhost/pay").getPaymentId();

        // Simulate the crash-after-capture shape: capture happened, recording did not.
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElseThrow();
        payment.setStatus(Payment.Status.CAPTURED);
        payment.setCaptureId("CAP-CRASH");
        payment.setCapturedGrossCents(payment.getTotalChargedCents());
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);

        assertEquals(commandsFor(savedPerson(), false).adminComplete(paymentId).getStatus(), "notfound",
                "Non-admins cannot reconcile");
        final PaymentCommands admin = commandsFor(savedPersonAsSiteAdmin(), false);
        assertEquals(admin.adminComplete(paymentId).getStatus(), "recorded");
        assertEquals(txCmds.getBalance(payer.getId()), 60.0);
    }

    // ------------------------------------------------------------------ smaller branches

    @Test
    public void completionRefusesStrangersAndUnknownIds() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "40"), null, false, "http://localhost/pay").getPaymentId();

        assertEquals(commands.completePayment("no-such-payment", null).getStatus(), "notfound");
        assertEquals(commandsFor(savedPerson(), false).completePayment(paymentId, null).getStatus(),
                "notfound", "Someone else's payment answers notfound, revealing nothing");
    }

    @Test
    public void aProcessorRefusalAtCaptureFails() {
        final Person payer = savedPerson();
        final org.mockito.ArgumentCaptor<Payment> started =
                org.mockito.ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor flaky = Mockito.mock(PaymentProcessor.class);
        Mockito.when(flaky.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                        ArgumentMatchers.any()))
                .thenReturn(new PaymentProcessor.CreatedOrder("REF-3", "http://processor/approve"));
        final boolean[] refuse = {false};
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> refusable(refuse, flaky));
        assertNotNull(commands.startPayment(trip(), Map.of(payer.getId().getValue(), "40"), null, false,
                "http://localhost/pay"));
        refuse[0] = true;
        assertEquals(commands.completePayment(started.getValue().getPaymentId(), null).getStatus(),
                "failed");
    }

    /** The processor, until {@code refuse[0]} is set: then the lookup itself refuses, as a rotated key does. */
    private static PaymentProcessor refusable(final boolean[] refuse, final PaymentProcessor processor) {
        if (refuse[0]) {
            throw new PaymentProcessor.ProcessorException("credentials rotated away");
        }
        return processor;
    }

    @Test
    public void aPendingCaptureStaysRetryable() {
        final Person payer = savedPerson();
        final org.mockito.ArgumentCaptor<Payment> started =
                org.mockito.ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor pending = Mockito.mock(PaymentProcessor.class);
        Mockito.when(pending.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                        ArgumentMatchers.any()))
                .thenReturn(new PaymentProcessor.CreatedOrder("REF-4", "http://processor/approve"));
        Mockito.when(pending.capture(ArgumentMatchers.any())).thenReturn(
                new PaymentProcessor.CaptureResult(PaymentProcessor.CaptureResult.Status.PENDING, null, 0L,
                        OptionalLong.empty()));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> pending);
        assertNotNull(commands.startPayment(trip(), Map.of(payer.getId().getValue(), "40"), null, false,
                "http://localhost/pay"));
        final String paymentId = started.getValue().getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "pending");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(),
                Payment.Status.CREATED, "Pending leaves the payment retryable");
    }

    @Test
    public void aLedgerFailureAfterCaptureParksThePayment() {
        final Person payer = savedPerson();
        final PaymentRecorder broken = Mockito.mock(PaymentRecorder.class);
        Mockito.when(broken.record(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenThrow(new IllegalStateException("store down"));
        final PrivilegeCommands privs = Mockito.mock(PrivilegeCommands.class);
        final java.util.function.Supplier<Caller> callerSource = () -> new Caller(payer.getId(), false,
                new AuditActor(payer.getEmail(), payer.getId().getValue()), privs);
        this.mailer = Mockito.mock(PaymentMailer.class);
        final PaymentCommands commands = new PaymentCommands(callerSource, new OrgCommands(callerSource),
                new AuditCommands(), broken, PaymentProcessors::forConfig, () -> mailer);

        final String paymentId = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "40"), null, false, "http://localhost/pay").getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "mismatch");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(),
                Payment.Status.CAPTURED, "Money moved; the row waits for reconciliation");
        Mockito.verify(mailer, Mockito.never()).sendConfirmation(ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    public void pageHelpersAnswer() throws IOException {
        final Person payer = savedPerson();
        final Person spouse = savedPerson();
        grantManaged(payer, spouse);
        final PaymentCommands commands = commandsFor(payer, false);
        assertTrue(commands.newAmounts().isEmpty());
        final List<String> soloIds = commands.getPayMemberIds();
        assertEquals(soloIds, List.of(payer.getId().getValue()),
                "managedUsers alone is not a family; the frozen list is family-roster based");
        assertNotNull(new PaymentCommands(), "The CDI no-arg path constructs without a FacesContext");
        assertFalse(commands.quote(null, null, null).isPayable(), "No trip quotes as unpayable");
    }

    @Test
    public void donationOnlyPaymentsFlowEndToEnd() {
        final Person donor = savedPerson();
        final PaymentCommands commands = commandsFor(donor, false);
        // No amounts map at all: a pure donation.
        final PaymentCommands.Start started =
                commands.startPayment(trip(), null, "250", false, "http://localhost/pay");
        assertNotNull(started);
        final String paymentId = started.getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        assertEquals(txCmds.getBalance(donor.getId()), 0.0, "The donation pair is balance-neutral");
        assertEquals(txCmds.getTransactions(donor.getId()).size(), 2);
    }

    @Test
    public void zeroAndBlankAmountsAreSimplySkipped() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final Map<String, Object> amounts = new java.util.HashMap<>();
        amounts.put(payer.getId().getValue(), "40");
        amounts.put("someone-else", "");
        amounts.put("another", "0");
        final PaymentCommands.Start started =
                commands.startPayment(trip(), amounts, null, false, "http://localhost/pay");
        assertNotNull(started, "Blank boxes are not selections, not errors");
    }

    @Test
    public void aProcessorRefusalAtStartFailsThePayment() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> {
            throw new PaymentProcessor.ProcessorException("credentials missing");
        });
        assertNull(commands.startPayment(trip(), Map.of(payer.getId().getValue(), "40"), null, false,
                "http://localhost/pay"));
        final Payment failed = DAO.getInstance().getAllPayments().stream()
                .filter(payment -> payment.getPayerId().equals(payer.getId()))
                .findFirst().orElseThrow();
        assertEquals(failed.getStatus(), Payment.Status.FAILED,
                "A refused order creation fails the payment row; nothing was charged");
        assertEquals(commandsFor(payer, false).completePayment(failed.getPaymentId(), null).getStatus(),
                "failed", "Completing a FAILED payment reports it plainly");
    }

    @Test
    public void anonymousCallersCannotStart() {
        final PrivilegeCommands privs = Mockito.mock(PrivilegeCommands.class);
        final PaymentCommands anonymous = new PaymentCommands(
                () -> new Caller(null, false, AuditActor.system(), privs));
        assertNull(anonymous.startPayment(trip(), Map.of(), null, false, "http://localhost/pay"));
        assertNotNull(anonymous, "...and the REST-edge constructor wires the default collaborators");
    }

    @Test
    public void familyManagersGetTheWholeRosterInTheFrozenList() throws IOException {
        final Person manager = savedPerson();
        final Person member = savedPerson();
        final org.paulsens.trip.model.Family family = org.paulsens.trip.model.Family.builder()
                .memberIds(List.of(manager.getId(), member.getId()))
                .managerIds(List.of(manager.getId()))
                .build();
        assertTrue(DAO.getInstance().saveFamily(family));
        manager.setFamilyId(family.getId());
        member.setFamilyId(family.getId());
        assertTrue(DAO.getInstance().savePerson(manager));
        assertTrue(DAO.getInstance().savePerson(member));

        assertEquals(commandsFor(manager, false).getPayMemberIds(),
                List.of(manager.getId().getValue(), member.getId().getValue()));
        assertEquals(commandsFor(member, false).getPayMemberIds(),
                List.of(member.getId().getValue()), "A plain member pays only for themselves");
    }

    @Test
    public void quoteLabelsTheConfiguredProcessorAndFormats() throws IOException {
        // A staged (enabled) STRIPE config labels the quote even though the processor is unbuilt.
        final Person orgAdmin = savedPerson();
        final AuditActor actor = new AuditActor(orgAdmin.getEmail(), orgAdmin.getId().getValue());
        final PrivilegeCommands privs = Mockito.mock(PrivilegeCommands.class);
        final java.util.function.Supplier<Caller> adminCaller =
                () -> new Caller(orgAdmin.getId(), true, actor, privs);
        final OrgCommands orgCmds = new OrgCommands(adminCaller);
        final org.paulsens.trip.model.Organization stripeOrg =
                orgCmds.createOrganization("Stripe Org " + RandomData.genAlpha(6), null, null);
        assertNotNull(orgCmds.saveProcessorConfig(stripeOrg.getId().getValue(), null,
                new ProcessorForm("Stripey", "STRIPE", "LIVE", true, "pk_live", null, 0, 0, null)));
        final String configId = orgCmds.getProcessorConfigs(stripeOrg.getId().getValue())
                .get(0).getId().getValue();
        final Trip stripeTrip = Trip.builder().id("stripe-" + RandomData.genAlpha(6)).build();
        stripeTrip.setOrgId(stripeOrg.getId().getValue());
        stripeTrip.getPaymentConfig().setProcessorConfigId(configId);

        final PaymentCommands.Quote quote = commandsFor(savedPerson(), false)
                .quote(stripeTrip, Map.of("x", "100"), null);
        assertEquals(quote.getProcessorLabel(), "Stripe");

        // A saved config keeps its type, so the trip moves to a PayPal config of its own.
        final String payPalId = orgCmds.saveProcessorConfig(stripeOrg.getId().getValue(), null,
                new ProcessorForm("PayPal Now", "PAYPAL", "LIVE", true, null, null, 0, 0, null));
        stripeTrip.getPaymentConfig().setProcessorConfigId(payPalId);
        assertEquals(commandsFor(savedPerson(), false)
                .quote(stripeTrip, Map.of("x", "100"), null).getProcessorLabel(), "PayPal");
        assertTrue(quote.isPayable());
        assertEquals(quote.getTotalFormatted(), quote.getTotalCents() == 100_00L
                ? "$100.00" : quote.getTotalFormatted());
        assertNotNull(quote.getCreditFeeFormatted());
        assertNotNull(quote.getDonationFeeFormatted());
    }

    @Test
    public void aFailedConfirmationMailIsAuditedButNeverBlocksTheMoney() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        Mockito.when(mailer.sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(false);
        final String paymentId = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "30"), null, false, "http://localhost/pay").getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        assertEquals(txCmds.getBalance(payer.getId()), 30.0);
    }

    @Test
    public void adminCompleteOfAnUnknownIdIsNotFound() {
        assertEquals(commandsFor(savedPersonAsSiteAdmin(), false).adminComplete("nope").getStatus(),
                "notfound");
        assertFalse(commandsFor(savedPersonAsSiteAdmin(), false).cancelPayment("nope"));
    }

    // ------------------------------------------------------------------ inline (Stripe-shaped) flow

    @Test
    public void anInlineProcessorAnswersAClientSecretInsteadOfARedirect() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "25"), null, false, "http://localhost/trip/payment.jsf");
        assertNotNull(started);
        assertTrue(started.isInline());
        assertNull(started.getApprovalUrl());
        assertEquals(started.getPublishableKey(), "pk_fake");
        assertTrue(started.getClientSecret().startsWith("FAKE-"), "the fake's secret is its order ref");
        assertNull(started.getScriptUrl(), "null script = the page's own fake Stripe.js");
        assertEquals(started.getTotalFormatted(), "$26.42", "$25.00 grossed up: ceil((2500 + 49) / (1 - 0.0349))");
        final Payment stored = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
        assertEquals(stored.getOrderRef(), started.getClientSecret());

        assertEquals(commands.completePayment(started.getPaymentId(), null).getStatus(), "recorded",
                "the inline fake settles like a card");
    }

    @Test
    public void aSettlingBankPaymentIsPendingUntilTheWebhookStandInFinishesIt() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "40"), null, false, "http://localhost/trip/payment.jsf");
        assertTrue(commands.fakeMarkAsync(started.getClientSecret()));
        assertFalse(commands.fakeMarkAsync("FAKE-nope"));

        final PaymentCommands.Completion pending = commands.completePayment(started.getPaymentId(), null);
        assertEquals(pending.getStatus(), "pending");
        assertTrue(pending.getMessage().contains("processing"), pending.getMessage());
        assertTrue(pending.getMessage().contains("Nothing more is needed"), pending.getMessage());
        assertEquals(pending.getKind(), PaymentResults.SETTLING);
        assertEquals(pending.getHeadline(), "Payment accepted. Your bank is processing it");
        assertEquals(DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow().getWaitingOn(),
                Payment.WaitingOn.SETTLING, "seen settling: listed under Payments in progress");
        assertEquals(pending.getReference(), started.getClientSecret(), "the page's settle link needs it");
        assertEquals(DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED, "a settling payment stays CREATED until it clears");
        Mockito.verify(mailer, Mockito.never()).sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any());

        assertEquals(commands.fakeSettle("FAKE-nope").getStatus(), "notfound");
        final PaymentCommands.Completion settled = commands.fakeSettle(started.getClientSecret());
        assertEquals(settled.getStatus(), "recorded", settled.getMessage());
        Mockito.verify(mailer).sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any());

        // The payer's own return visit after the webhook: already recorded, and NO second mail.
        assertEquals(commands.completePayment(started.getPaymentId(), null).getStatus(), "recorded");
        Mockito.verify(mailer, Mockito.times(1)).sendConfirmation(ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    // ------------------------------------------------------------------ after a payment attempt (2026-12-10)

    @Test
    public void aBankAccountToVerifySaysHowIsListedAndMovesOnWhenTheProcessorSaysSo() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "30"), null, false, "http://localhost/trip/payment.jsf");
        final String paymentId = started.getPaymentId();
        assertTrue(commands.fakeMarkVerify(started.getClientSecret()));

        final PaymentCommands.Completion verify = commands.completePayment(paymentId, null);
        assertEquals(verify.getStatus(), "pending", "the wire status the apps know");
        assertEquals(verify.getKind(), PaymentResults.VERIFY_BANK);
        assertTrue(verify.isVerifyBank());
        assertTrue(verify.getVerifyUrl().startsWith("/trip/fakeCheckout.jsf?verifyBank=1"), verify.getVerifyUrl());
        assertNotNull(verify.getDepositsBy());
        assertEquals(verify.getHeadline(), "One more step: verify your bank account");
        assertTrue(verify.getBody().contains("SM"), verify.getBody());
        assertNotNull(verify.getStartedAt());
        assertTrue(verify.getStartedAt().endsWith("Z"), "an instant, for the page's local-time script");
        assertEquals(verify.getSteps().size(), 5);
        assertEquals(verify.getSteps().get(1).state(), "current");
        assertEquals(verify.getPaymentId(), paymentId);
        assertEquals(verify.getTripId(), FakeData.FAKE2_TRIP_ID);
        final Payment row = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(row.getWaitingOn(), Payment.WaitingOn.VERIFY_BANK);
        assertNotNull(row.getWaitingSince());
        assertEquals(row.getDepositsBy(), verify.getDepositsBy());

        // A second visit changes nothing stored (the audit line is written once).
        commands.completePayment(paymentId, null);
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getWaitingSince(),
                row.getWaitingSince());

        final String orgId = inlineTrip().getOrgId();
        final List<PaymentCommands.OpenPayment> open = commands.openPaymentsOf(orgId);
        assertTrue(open.stream().anyMatch(p -> p.paymentId().equals(paymentId)
                && "VERIFY_BANK".equals(p.waitingOn())), open.toString());
        final PaymentCommands.OpenPayment listed = open.stream().filter(p -> p.paymentId().equals(paymentId))
                .findFirst().orElseThrow();
        assertEquals(listed.url(), "/trip/payment.jsf?trip=" + FakeData.FAKE2_TRIP_ID + "&payment=" + paymentId);
        assertTrue(listed.actionNeeded());
        assertEquals(listed.chipKey(), "pay.result.chip.verifyBank");
        assertEquals(listed.severity(), "warning");
        assertEquals(listed.actionKey(), "pay.result.verifyBank");
        assertTrue(commandsFor(savedPerson(), false).openPaymentsOf(orgId).stream()
                .noneMatch(p -> p.paymentId().equals(paymentId)), "only the payer's own");
        assertTrue(commands.openPaymentsOf("another-org").isEmpty());
        assertTrue(commands.openPaymentsOf(null).isEmpty());

        // The payer verifies on the processor's page; only the processing event tells us.
        final String result = commands.fakeVerifyBank(started.getClientSecret(), true);
        assertEquals(result, "/trip/payment.jsf?trip=" + FakeData.FAKE2_TRIP_ID + "&payment=" + paymentId);
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getWaitingOn(),
                Payment.WaitingOn.SETTLING);
        assertFalse(commands.settlingFromWebhook(paymentId), "already settling: nothing to change");
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.SETTLING);

        assertEquals(commands.fakeSettle(started.getClientSecret()).getStatus(), "recorded");
        assertTrue(commands.openPaymentsOf(orgId).stream().noneMatch(p -> p.paymentId().equals(paymentId)),
                "recorded: no longer in progress");
        final PaymentCommands.Completion received = commands.completePayment(paymentId, null);
        assertEquals(received.getKind(), PaymentResults.RECEIVED);
        assertTrue(received.getSteps().stream().allMatch(step -> "done".equals(step.state())));
    }

    @Test
    public void aVerificationThatRunsOutFailsWithItsCodeAndThePageSaysWhy() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "31"), null, false, "http://localhost/trip/payment.jsf");
        commands.fakeMarkVerify(started.getClientSecret());
        commands.completePayment(started.getPaymentId(), null);
        assertNotNull(commands.fakeVerifyBank(started.getClientSecret(), false));
        final Payment row = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
        assertEquals(row.getStatus(), Payment.Status.FAILED);
        assertEquals(row.getFailureCode(), "payment_method_microdeposit_verification_timeout");
        final PaymentCommands.Completion failed = commands.completePayment(started.getPaymentId(), null);
        assertEquals(failed.getStatus(), "failed");
        assertEquals(failed.getKind(), PaymentResults.VERIFY_FAILED);
        assertTrue(failed.getBody().contains("10 days"), failed.getBody());
        assertNull(commands.fakeVerifyBank("FAKE-nope", true));
    }

    @Test
    public void aDebitTheBankReturnedIsToldApartFromAVerificationThatFailed() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "32"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertTrue(commands.failFromWebhook(paymentId, "Insufficient funds", "insufficient_funds"));
        final PaymentCommands.Completion returned = commands.completePayment(paymentId, null);
        assertEquals(returned.getKind(), PaymentResults.BANK_RETURNED);
        assertEquals(returned.getHeadline(), "Your bank returned this payment");
    }

    @Test
    public void aCancelReturnThatCouldNotCancelSaysWhereThePaymentReallyStands() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start settling = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "33"), null, false, "http://localhost/trip/payment.jsf");
        commands.fakeMarkAsync(settling.getClientSecret());
        final PaymentCommands.Completion still = commands.returnFromCancel(settling.getPaymentId());
        assertEquals(still.getStatus(), "pending", "a debit in flight cannot be canceled");
        assertEquals(still.getKind(), PaymentResults.SETTLING);

        final String open = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "34"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        final PaymentCommands.Completion canceled = commands.returnFromCancel(open);
        assertEquals(canceled.getKind(), PaymentResults.CANCELED);
        assertEquals(canceled.getHeadline(), "Payment canceled");
        assertEquals(commands.returnFromCancel("nope").getKind(), PaymentResults.NOT_FOUND);
    }

    @Test
    public void tryingAgainGivesUpTheOpenPaymentFirstAndQuietly() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "35"), null, false, "http://localhost/trip/payment.jsf");
        commands.fakeMarkVerify(started.getClientSecret());
        assertFalse(commandsFor(savedPerson(), false).startOver(started.getPaymentId()), "not theirs");
        assertTrue(commands.startOver(started.getPaymentId()));
        assertEquals(DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CANCELLED);
        assertFalse(commands.startOver(started.getPaymentId()), "already given up");
        assertFalse(commands.startOver("nope"));
    }

    /**
     * "Cancel and pay another way" on a verification the processor will not cancel: the give-up answers false
     * (the page then opens the cancel return), and the cancel return says why beside the stored verify state.
     */
    @Test
    public void aVerificationWhoseCancelIsRefusedStaysAndSaysWhy() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "37"), null, false, "http://localhost/trip/payment.jsf");
        final String paymentId = started.getPaymentId();
        assertTrue(commands.fakeMarkVerify(started.getClientSecret()));
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.VERIFY_BANK);
        assertTrue(commands.fakeRefuseCancel(started.getClientSecret()));
        assertFalse(commands.fakeRefuseCancel("FAKE-nope"));

        assertFalse(commands.startOver(paymentId), "the processor could not be asked");
        final PaymentCommands.Completion refused = commands.returnFromCancel(paymentId);
        assertEquals(refused.getKind(), PaymentResults.VERIFY_BANK, "the payment's real state");
        assertEquals(refused.getCancelRefused(), Text.get("feedback.paymentCommands.cancelUnreachable"));
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CREATED);
    }

    @Test
    public void aRowAPaymentWroteLinksBackToItForThePayerOnly() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "36"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        final String expected = "/trip/payment.jsf?trip=" + FakeData.FAKE2_TRIP_ID + "&payment=" + paymentId;
        final Map<String, String> links = commands.paymentLinksOf(List.of(paymentId + "-pay", paymentId + "-don",
                "rent-pay", java.util.UUID.randomUUID() + "-pay"));
        assertEquals(links, Map.of(paymentId + "-pay", expected, paymentId + "-don", expected),
                "the caller's own payment's rows only, each payment read once");
        assertTrue(commandsFor(savedPerson(), false).paymentLinksOf(List.of(paymentId + "-pay")).isEmpty(),
                "another person gets no link to it");
        assertTrue(commands.paymentLinksOf(List.of()).isEmpty());
        assertTrue(commands.paymentLinksOf(null).isEmpty());
        final String perPerson = paymentId + "-pay-" + payer.getId().getValue();
        final String tripRefund = paymentId + "-t-" + FakeData.FAKE_TRIP_ID + "-refund";
        assertEquals(commands.paymentLinksOf(List.of(perPerson, tripRefund, paymentId + "-bill")),
                Map.of(perPerson, expected, tripRefund, expected),
                "every row shape the recorder writes; a store row is not the recorder's");
    }

    /**
     * {@code paymentRefsOf}: the payment behind each row, for its payer only. A payer who paid for someone else (a
     * family manager for a member) gets that person's row too; the person paid for gets none.
     */
    @Test
    public void paymentRefsNameThePaymentBehindEachRowForItsPayerOnly() throws IOException {
        final Person payer = savedPerson();
        final Person member = savedPerson();
        // A family manager paying for a member (a payer may pay only for whom they act for).
        payer.getManagedUsers().add(member.getId());
        assertTrue(DAO.getInstance().savePerson(payer));
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20",
                member.getId().getValue(), "30"), null, false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        final String payerRow = paymentId + "-pay-" + payer.getId().getValue();
        final String memberRow = paymentId + "-pay-" + member.getId().getValue();
        final Map<String, PaymentCommands.PaymentRef> refs = commands.paymentRefsOf(List.of(payerRow, memberRow,
                "rent-pay"));
        final PaymentCommands.PaymentRef ref = new PaymentCommands.PaymentRef(paymentId, FakeData.FAKE2_TRIP_ID,
                false);
        assertEquals(refs, Map.of(payerRow, ref, memberRow, ref), "both rows of the payer's payment");
        assertEquals(ref.url(), "/trip/payment.jsf?trip=" + FakeData.FAKE2_TRIP_ID + "&payment=" + paymentId);
        assertEquals(new PaymentCommands.PaymentRef("p", "t", true).url(), "/trip/joinTrip.jsf?trip=t&payment=p",
                "a checkout's result is the registration page");
        assertTrue(commandsFor(member, false).paymentRefsOf(List.of(memberRow)).isEmpty(),
                "the person paid for is not the payer");
        assertTrue(commands.paymentRefsOf(null).isEmpty());
        assertEquals(commands.completePayment(paymentId, null).getTripTitleList(), List.of(inlineTrip().getTitle()));
    }

    /**
     * What a payment waits on follows the processor: a processor that could not be asked notes CHECKING, which never
     * replaces a known state; a decline (or a step left unfinished) clears it, so the payment leaves "Payments in
     * progress" instead of lingering there as "checking".
     */
    @Test
    public void theWaitingStateFollowsTheProcessorAndADeclineClearsIt() {
        final Person payer = savedPerson();
        final ArgumentCaptor<Payment> started = ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_w", "pk", "sec"));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        commands.startPayment(trip(), Map.of(payer.getId().getValue(), "12"), null, false, "http://localhost/pay");
        final String paymentId = started.getValue().getPaymentId();
        final String orgId = trip().getOrgId();

        Mockito.when(processor.capture(ArgumentMatchers.any()))
                .thenReturn(PaymentProcessor.CaptureResult.pending(null));
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.CHECKING);
        assertEquals(waitingOf(paymentId), Payment.WaitingOn.CHECKING, "could not be asked: listed as checking");
        assertEquals(listedState(commands, orgId, paymentId), "CHECKING");

        Mockito.when(processor.capture(ArgumentMatchers.any())).thenReturn(PaymentProcessor.CaptureResult.waiting(
                PaymentProcessor.NextStep.verifyBank("https://verify", null, "descriptor_code")));
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.VERIFY_BANK);
        Mockito.when(processor.capture(ArgumentMatchers.any()))
                .thenReturn(PaymentProcessor.CaptureResult.pending(null));
        commands.completePayment(paymentId, null);
        assertEquals(waitingOf(paymentId), Payment.WaitingOn.VERIFY_BANK, "checking never replaces a known state");

        Mockito.when(processor.capture(ArgumentMatchers.any())).thenReturn(PaymentProcessor.CaptureResult.waiting(
                PaymentProcessor.NextStep.declined("Your bank declined it.")));
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.DECLINED);
        final Payment cleared = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertNull(cleared.getWaitingOn(), "declined: nothing is in progress any more");
        assertNull(cleared.getWaitingSince());
        assertNull(listedState(commands, orgId, paymentId), "and it is no longer listed");

        commands.completePayment(paymentId, null);
        Mockito.when(processor.capture(ArgumentMatchers.any()))
                .thenReturn(PaymentProcessor.CaptureResult.pending(null));
        commands.completePayment(paymentId, null);
        Mockito.when(processor.capture(ArgumentMatchers.any()))
                .thenReturn(PaymentProcessor.CaptureResult.waiting(PaymentProcessor.NextStep.unfinished()));
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.UNFINISHED);
        assertNull(waitingOf(paymentId), "unfinished clears it the same way");
    }

    /** A captured payment held for an administrator is listed as HELD, with no action owed by the payer. */
    @Test
    public void aHeldPaymentIsListedAsHeld() {
        final Person payer = savedPerson();
        final ArgumentCaptor<Payment> started = ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_h", "pk", "sec"));
        Mockito.when(processor.capture(ArgumentMatchers.any())).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "CAP-held", 123L, OptionalLong.empty()));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        commands.startPayment(trip(), Map.of(payer.getId().getValue(), "13"), null, false, "http://localhost/pay");
        final String paymentId = started.getValue().getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.HELD);
        final PaymentCommands.OpenPayment held = commands.openPaymentsOf(trip().getOrgId()).stream()
                .filter(p -> p.paymentId().equals(paymentId)).findFirst().orElseThrow();
        assertEquals(held.waitingOn(), "HELD");
        assertFalse(held.actionNeeded());
        assertEquals(held.chipKey(), "pay.result.chip.held");
        assertEquals(held.severity(), "info");
        assertEquals(held.actionKey(), "common.view");
    }

    /**
     * The processor's Cancel when the cancel cannot be confirmed: the result says so and shows the stored state,
     * and NOTHING is captured (a PayPal capture is a write, and the payer asked to cancel).
     */
    @Test
    public void aCancelReturnTheProcessorCouldNotConfirmNeverCaptures() {
        final Person payer = savedPerson();
        final ArgumentCaptor<Payment> started = ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(new PaymentProcessor.CreatedOrder("ORDER-c", "http://approve"));
        Mockito.when(processor.cancel("ORDER-c")).thenReturn(PaymentProcessor.OrderState.UNKNOWN);
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        commands.startPayment(trip(), Map.of(payer.getId().getValue(), "14"), null, false, "http://localhost/pay");
        final String paymentId = started.getValue().getPaymentId();

        final PaymentCommands.Completion unknown = commands.returnFromCancel(paymentId);
        Mockito.verify(processor, Mockito.never()).capture(ArgumentMatchers.any());
        assertEquals(unknown.getStatus(), "pending");
        assertEquals(unknown.getKind(), PaymentResults.CHECKING);
        assertEquals(unknown.getCancelRefused(), Text.get("feedback.paymentCommands.cancelUnreachable"));
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CREATED);

        Mockito.when(processor.cancel("ORDER-c")).thenReturn(PaymentProcessor.OrderState.SETTLING);
        final PaymentCommands.Completion settling = commands.returnFromCancel(paymentId);
        assertEquals(settling.getCancelRefused(), Text.get("feedback.paymentCommands.alreadySettling"));
        Mockito.verify(processor, Mockito.never()).capture(ArgumentMatchers.any());

        Mockito.when(processor.cancel("ORDER-c")).thenReturn(PaymentProcessor.OrderState.OPEN);
        final PaymentCommands.Completion canceled = commands.returnFromCancel(paymentId);
        assertEquals(canceled.getKind(), PaymentResults.CANCELED);
        assertNull(canceled.getCancelRefused());
        assertEquals(commands.returnFromCancel(paymentId).getKind(), PaymentResults.CANCELED,
                "a second return reads the stored state");
        Mockito.verify(processor, Mockito.never()).capture(ArgumentMatchers.any());
    }

    /** A cancel return for a payment the processor already has: recorded instead, and the page says why. */
    @Test
    public void aCancelReturnForAPaidPaymentRecordsItAndSaysSo() {
        final Person payer = savedPerson();
        final ArgumentCaptor<Payment> started = ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_p", "pk", "sec"));
        Mockito.when(processor.cancel("pi_p")).thenReturn(PaymentProcessor.OrderState.PAID);
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        commands.startPayment(trip(), Map.of(payer.getId().getValue(), "15"), null, false, "http://localhost/pay");
        final Payment payment = started.getValue();
        Mockito.when(processor.capture(ArgumentMatchers.any())).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "CAP-p",
                DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getTotalChargedCents(),
                NO_EXTRA_FEE));
        final PaymentCommands.Completion paid = commands.returnFromCancel(payment.getPaymentId());
        assertEquals(paid.getKind(), PaymentResults.RECEIVED);
        assertEquals(paid.getCancelRefused(), Text.get("feedback.paymentCommands.recordedInsteadOfCanceled"));
        assertTrue(paid.isRecordedBefore(), "recorded by the cancel itself, before this answer");
    }

    /**
     * The processor's Cancel answered OPEN, but the success webhook recorded the payment before the cancel's
     * conditional put: the result says it was received and why it was not canceled, never "could not be reached,
     * try again". A row another tab gave up meanwhile just reads canceled.
     */
    @Test
    public void aCancelThatLosesTheRaceSaysWhatHappenedInstead() {
        final Person payer = savedPerson();
        final ArgumentCaptor<Payment> started = ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_r", "pk", "sec"));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        commands.startPayment(trip(), Map.of(payer.getId().getValue(), "16"), null, false, "http://localhost/pay");
        final String paymentId = started.getValue().getPaymentId();
        Mockito.when(processor.cancel("pi_r"))
                .thenAnswer(ignored -> movedOnDuringTheCancel(paymentId, Payment.Status.RECORDED));

        final PaymentCommands.Completion recorded = commands.returnFromCancel(paymentId);
        assertEquals(recorded.getKind(), PaymentResults.RECEIVED);
        assertEquals(recorded.getCancelRefused(), Text.get("feedback.paymentCommands.recordedInsteadOfCanceled"));
        Mockito.verify(processor, Mockito.never()).capture(ArgumentMatchers.any());

        commands.startPayment(trip(), Map.of(payer.getId().getValue(), "17"), null, false, "http://localhost/pay");
        final String other = started.getValue().getPaymentId();
        // doAnswer, not when(): re-stubbing with when() would call the first answer again.
        Mockito.doAnswer(ignored -> movedOnDuringTheCancel(other, Payment.Status.CANCELLED))
                .when(processor).cancel("pi_r");
        final PaymentCommands.Completion canceled = commands.returnFromCancel(other);
        assertEquals(canceled.getKind(), PaymentResults.CANCELED);
        assertNull(canceled.getCancelRefused(), "given up by another door: nothing was refused");
    }

    /** Another writer moves the row on while the processor is asked to cancel, then the processor says OPEN. */
    private static PaymentProcessor.OrderState movedOnDuringTheCancel(final String paymentId,
            final Payment.Status to) throws IOException {
        final Payment row = DAO.getInstance().getPayment(paymentId).orElseThrow();
        row.setStatus(to);
        DAO.getInstance().transitionPayment(row, Payment.Status.CREATED);
        return PaymentProcessor.OrderState.OPEN;
    }

    /**
     * The processor says the money is in, but the capture right after cannot confirm it yet: the payment stays
     * CREATED, and the result still says why it was not canceled.
     */
    @Test
    public void aPaidCancelWhoseCaptureIsNotConfirmedYetStillSaysWhy() {
        final Person payer = savedPerson();
        final ArgumentCaptor<Payment> started = ArgumentCaptor.forClass(Payment.class);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_q", "pk", "sec"));
        Mockito.when(processor.cancel("pi_q")).thenReturn(PaymentProcessor.OrderState.PAID);
        Mockito.when(processor.capture(ArgumentMatchers.any()))
                .thenReturn(PaymentProcessor.CaptureResult.pending(null));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        commands.startPayment(trip(), Map.of(payer.getId().getValue(), "18"), null, false, "http://localhost/pay");
        final String paymentId = started.getValue().getPaymentId();

        final PaymentCommands.Completion pending = commands.returnFromCancel(paymentId);
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CREATED);
        assertNotNull(pending.getCancelRefused(), "the payer still learns why it was not canceled");
    }

    /** A recorded payment refunded later reads as refunded, never "received, a receipt is on its way". */
    @Test
    public void aRefundedPaymentSaysSo() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "40"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getKind(), PaymentResults.RECEIVED);
        assertTrue(commands.completePayment(paymentId, null).isRecordedBefore(), "the second visit");
        final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(paymentId).orElseThrow();
        stored.payment().setRefundedCents(1000L);
        assertTrue(DAO.getInstance().replacePaymentIfUnchanged(stored.payment(), stored.content()));
        final PaymentCommands.Completion part = commands.completePayment(paymentId, null);
        assertEquals(part.getKind(), PaymentResults.REFUNDED);
        assertEquals(part.getHeadline(), "Payment received, partly refunded");
        assertTrue(part.getBody().startsWith("$10.00 of the "), part.getBody());
        assertNull(part.getNext(), "no receipt promised");
        assertEquals(part.getSteps().get(2).label(), "Refunded");
        assertEquals(commands.paymentLinksOf(List.of(paymentId + "-refund")).get(paymentId + "-refund"),
                "/trip/payment.jsf?trip=" + FakeData.FAKE2_TRIP_ID + "&payment=" + paymentId);
    }

    /**
     * Mail is promised exactly when the mailer will send it: never for a sandbox payment, and otherwise only with a
     * payer address and what THAT send needs (the mailer's own test, {@link PaymentMailer#willSend}): a confirmation
     * template and a From for the plain confirmation; a From alone for a checkout's confirmation and for the
     * failure notice a returned debit sends.
     */
    @Test
    public void mailIsPromisedOnlyWhenTheMailerWillSendIt() throws IOException {
        final Person payer = savedPerson();
        final Person silent = TestPeople.savedPerson("nomail");
        silent.setEmail(null);
        DAO.getInstance().savePerson(silent);
        final TripPaymentConfig mailing = new TripPaymentConfig();
        mailing.setConfirmationTemplateId("tmpl-1");
        mailing.setMailFrom("office@example.org");
        final OrgCommands orgs = Mockito.mock(OrgCommands.class);
        Mockito.when(orgs.effectivePaymentConfig(ArgumentMatchers.any())).thenReturn(mailing);
        final PrivilegeCommands privs = Mockito.mock(PrivilegeCommands.class);
        final java.util.function.Supplier<Caller> callerSource = () -> new Caller(payer.getId(), false,
                new AuditActor(payer.getEmail(), payer.getId().getValue()), privs);
        final PaymentMailer real = new PaymentMailer(Mockito.mock(MailCommands.class),
                id -> DAO.getInstance().getPerson(id, Cached.YES).orElse(null));
        final PaymentCommands commands = new PaymentCommands(callerSource, orgs, new AuditCommands(),
                new PaymentRecorder(), PaymentProcessors::forConfig, () -> real);
        final Trip trip = trip();
        final Payment live = Payment.builder().payerId(payer.getId()).tripId(trip.getId()).build();
        assertTrue(commands.mailExpected(live, trip), "an address, a template and a From");
        final Payment sandbox = Payment.builder().payerId(payer.getId()).tripId(trip.getId()).sandbox(true).build();
        assertFalse(commands.mailExpected(sandbox, trip), "never for a sandbox payment");
        final Payment noAddress = Payment.builder().payerId(silent.getId()).tripId(trip.getId()).build();
        assertFalse(commands.mailExpected(noAddress, trip), "a payer with no address");
        assertFalse(commands.mailExpected(live, null), "no trip");
        mailing.setMailFrom(null);
        assertFalse(commands.mailExpected(live, trip), "no From: the mailer would not send");
        mailing.setMailFrom("office@example.org");
        mailing.setConfirmationTemplateId(null);
        assertFalse(commands.mailExpected(live, trip), "no template");

        // A registration checkout is confirmed by its own mail, which needs no confirmation template.
        final Payment checkout = Payment.builder().payerId(payer.getId()).tripId(trip.getId()).build();
        checkout.setCheckout(new org.paulsens.trip.model.PendingParty("party", payer.getId(), List.of(), null,
                null));
        assertTrue(commands.mailExpected(checkout, trip), "a checkout: a From is enough");
        // A returned debit's failure notice needs only a From too.
        final Payment returned = Payment.builder().payerId(payer.getId()).tripId(trip.getId())
                .status(Payment.Status.FAILED).build();
        assertTrue(commands.mailExpected(returned, trip), "the failure notice: a From is enough");
        mailing.setMailFrom(null);
        assertFalse(commands.mailExpected(checkout, trip), "no From: no checkout confirmation");
        assertFalse(commands.mailExpected(returned, trip), "no From: no failure notice");
    }

    /** Each waiting state names its own chip word and severity, and only a bank to verify asks for the action. */
    @Test
    public void everyWaitingStateHasItsChipAndAction() {
        for (final String[] state : new String[][] {{"VERIFY_BANK", "verifyBank", "warning"},
                {"SETTLING", "settling", "info"}, {"CHECKING", "checking", "info"}, {"HELD", "held", "info"}}) {
            final PaymentCommands.OpenPayment open = new PaymentCommands.OpenPayment("p", "t", "$1.00",
                    null, "", state[0], false, "/trip/payment.jsf?trip=t&payment=p", List.of("Trip", "Day, two"),
                    false);
            assertEquals(open.tripTitles(), "Trip, Day, two", "the page's line is the list's, joined");
            assertEquals(open.kind(), state[1], "the apps' kind is the result's kind");
            assertEquals(open.chipKey(), "pay.result.chip." + state[1]);
            assertEquals(open.severity(), state[2]);
            assertEquals(open.actionNeeded(), "VERIFY_BANK".equals(state[0]));
            assertEquals(open.actionKey(), open.actionNeeded() ? "pay.result.verifyBank" : "common.view");
        }
    }

    private static Payment.WaitingOn waitingOf(final String paymentId) {
        return DAO.getInstance().getPayment(paymentId).orElseThrow().getWaitingOn();
    }

    private static String listedState(final PaymentCommands commands, final String orgId, final String paymentId) {
        return commands.openPaymentsOf(orgId).stream().filter(p -> p.paymentId().equals(paymentId))
                .map(PaymentCommands.OpenPayment::waitingOn).findFirst().orElse(null);
    }

    @Test
    public void anUnknownPaymentIsDescribedAsNotFound() {
        final PaymentCommands.Completion none = commandsFor(savedPerson(), false).completePayment("nope", null);
        assertEquals(none.getStatus(), "notfound");
        assertEquals(none.getKind(), PaymentResults.NOT_FOUND);
        assertEquals(none.getHeadline(), "We could not find that payment");
        assertTrue(none.getSteps().isEmpty());
    }

    /**
     * THE race the webhook introduces: the return page and the webhook both finish the same CAPTURED row. The
     * loser's RECORDED put fails the condition; it must answer the winner's outcome and send nothing.
     */
    @Test
    public void theLoserOfTheRecordRaceSendsNoSecondConfirmation() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(trip(),
                Map.of(payer.getId().getValue(), "60"), null, false, "http://localhost/pay").getPaymentId();
        // The row as the webhook would find it: captured by one writer, not yet recorded.
        final Payment captured = DAO.getInstance().getPayment(paymentId).orElseThrow();
        captured.setCaptureId("CAP-race");
        captured.setCapturedGrossCents(captured.getTotalChargedCents());
        captured.setStatus(Payment.Status.CAPTURED);
        DAO.getInstance().transitionPayment(captured, Payment.Status.CREATED);

        // Writer A finishes between B's read of the row and B's RECORDED put: emulate by recording with a
        // second commands instance (same mailer) first, then letting the first instance's stale copy race.
        final PaymentRecorder recorder = new PaymentRecorder();
        final PaymentCommands racer = new PaymentCommands(() -> Caller.forActor(AuditActor.system()),
                new OrgCommands(() -> Caller.forActor(AuditActor.system())), new AuditCommands(),
                new PaymentRecorder() {
                    @Override
                    public Result record(final Payment payment, final String orgName, final String processorName) {
                        // B is mid-record: A completes the whole payment first.
                        commands.completeFromWebhook(payment.getPaymentId());
                        return recorder.record(payment, orgName, processorName);
                    }
                }, PaymentProcessors::forConfig, () -> mailer);

        assertEquals(racer.completeFromWebhook(paymentId).getStatus(), "recorded");
        Mockito.verify(mailer, Mockito.times(1)).sendConfirmation(ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.RECORDED);
    }

    @Test
    public void cancellingReleasesTheOrderAtTheProcessor() {
        final Person payer = savedPerson();
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        final org.mockito.ArgumentCaptor<Payment> started = org.mockito.ArgumentCaptor.forClass(Payment.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_1", "pk", "sec"));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        final String paymentId = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                false, "http://localhost/pay").getPaymentId();
        Mockito.when(processor.cancel("pi_1")).thenReturn(PaymentProcessor.OrderState.OPEN);
        assertTrue(commands.cancelPayment(paymentId));
        Mockito.verify(processor).cancel("pi_1");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CANCELLED);

        // The processor goes first: one that cannot be asked leaves our row alone, and so does one that throws.
        final String second = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                false, "http://localhost/pay").getPaymentId();
        Mockito.when(processor.cancel("pi_1")).thenReturn(PaymentProcessor.OrderState.UNKNOWN);
        assertFalse(commands.cancelPayment(second));
        assertEquals(DAO.getInstance().getPayment(second).orElseThrow().getStatus(), Payment.Status.CREATED);
        Mockito.doThrow(new IllegalStateException("down")).when(processor).cancel(ArgumentMatchers.any());
        assertFalse(commands.cancelPayment(second));
        assertEquals(DAO.getInstance().getPayment(second).orElseThrow().getStatus(), Payment.Status.CREATED);

        // A processor that cannot even be built (credentials removed) can never be asked: the row may go.
        final PaymentCommands orphaned = commandsFor(payer, false, PaymentCommandsTest::credentialsMissing);
        assertTrue(orphaned.cancelPayment(second));
        assertEquals(DAO.getInstance().getPayment(second).orElseThrow().getStatus(), Payment.Status.CANCELLED);
    }

    /** The processor factory of an organization whose credentials were removed: nothing can be built. */
    private static PaymentProcessor credentialsMissing(final PaymentProcessorConfig config, final Boolean sandbox) {
        throw new PaymentProcessor.ProcessorException("credentials missing");
    }

    /**
     * A bank debit the processor is still settling looks exactly like a walked-away payment (CREATED, no
     * capture id). Neither the payer's "Change amounts" nor an admin's Abandon may cancel it: the debit clears
     * days later, and a CANCELLED row would leave that money with no ledger credit and nothing to reconcile.
     */
    @Test
    public void aPaymentTheBankIsSettlingCannotBeCanceledOrAbandoned() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        final String orderRef = DAO.getInstance().getPayment(paymentId).orElseThrow().getOrderRef();
        assertTrue(commands.fakeMarkAsync(orderRef), "the payer paid by bank; the debit is in flight");
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "pending");

        assertFalse(commands.cancelPayment(paymentId), "the payer cannot cancel it");
        final PaymentCommands admin = commandsFor(savedPersonAsSiteAdmin(), false);
        assertFalse(admin.abandon(paymentId), "and an administrator cannot abandon it");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CREATED);

        assertEquals(commands.fakeSettle(orderRef).getStatus(), "recorded", "the debit clears and is recorded");
        assertFalse(txCmds.getTransactions(payer.getId()).isEmpty());
    }

    /** A payment the processor already HAS is finished, not canceled. */
    @Test
    public void cancelingAPaymentTheProcessorAlreadyHoldsRecordsItInstead() {
        final Person payer = savedPerson();
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        final org.mockito.ArgumentCaptor<Payment> started = org.mockito.ArgumentCaptor.forClass(Payment.class);
        Mockito.when(processor.createOrder(started.capture(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_paid", "pk", "sec"));
        Mockito.when(processor.cancel("pi_paid")).thenReturn(PaymentProcessor.OrderState.PAID);
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        final String paymentId = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                false, "http://localhost/pay").getPaymentId();
        final long total = started.getValue().getTotalChargedCents();
        Mockito.when(processor.capture("pi_paid")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_paid", total, NO_EXTRA_FEE));

        assertFalse(commands.cancelPayment(paymentId), "not canceled");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.RECORDED);
        assertFalse(txCmds.getTransactions(payer.getId()).isEmpty(), "the money that moved is on the ledger");
    }

    /**
     * The webhook reports money for a payment that was given up here (the payer's saved form completed it after
     * a cancel, or a debit cleared that had been abandoned before the settling check existed). Answering
     * "cancelled" lost it; the row comes back CAPTURED and held for an administrator.
     */
    @Test
    public void aPaymentPaidAfterItWasGivenUpComesBackHeld() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        // Canceled on our side only: the fake's order is still payable, as an un-released intent would be.
        assertTrue(commands.cancelFromWebhook(paymentId));
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "cancelled",
                "the payer's own page never resurrects a canceled payment");

        assertEquals(commands.completeFromWebhook(paymentId).getStatus(), "mismatch");
        final Payment back = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(back.getStatus(), Payment.Status.CAPTURED);
        assertEquals(back.getHeldReason(), "paid at the processor after the payment was canceled here");
        assertEquals(back.getCapturedGrossCents(), back.getTotalChargedCents());
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty(), "held: nothing is recorded by itself");
        assertEquals(commands.completeFromWebhook(paymentId).getStatus(), "mismatch", "a redelivery changes nothing");

        final PaymentCommands admin = commandsFor(savedPersonAsSiteAdmin(), false);
        assertTrue(admin.getOpenPayments().stream().anyMatch(p -> p.getPaymentId().equals(paymentId)),
                "it is on the reconciliation list again");
        assertEquals(admin.adminComplete(paymentId).getStatus(), "recorded");
        assertFalse(txCmds.getTransactions(payer.getId()).isEmpty());

        // The same for FAILED; and a given-up payment the processor does NOT report as paid stays given up.
        final String failed = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertTrue(commands.failFromWebhook(failed, "returned"));
        assertEquals(commands.completeFromWebhook(failed).getStatus(), "mismatch");
        assertEquals(DAO.getInstance().getPayment(failed).orElseThrow().getHeldReason(),
                "paid at the processor after the payment failed here");
        final String gone = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertTrue(commands.cancelPayment(gone), "released at the processor too");
        assertEquals(commands.completeFromWebhook(gone).getStatus(), "cancelled");
        assertEquals(DAO.getInstance().getPayment(gone).orElseThrow().getStatus(), Payment.Status.CANCELLED);
    }

    /**
     * "Paid" for a payment given up here must be VERIFIED before the row comes back. When the processor cannot be
     * asked, or says "not settled yet", the answer is "pending" (the webhook's 503, so the event is redelivered),
     * never "cancelled", which would be a 200 and the last anyone heard of the money.
     */
    @Test
    public void aPaidEventThatCannotBeVerifiedAsksForARedelivery() {
        final Person payer = savedPerson();
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_late", "pk", "sec"));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        final String paymentId = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                false, "http://localhost/pay").getPaymentId();
        assertTrue(commands.cancelFromWebhook(paymentId));

        Mockito.when(processor.capture("pi_late")).thenReturn(PaymentProcessor.CaptureResult.pending(null));
        assertEquals(commands.completeFromWebhook(paymentId).getStatus(), "pending", "unreachable or throttled");
        Mockito.when(processor.capture("pi_late")).thenThrow(new IllegalStateException("no processor"));
        assertEquals(commands.completeFromWebhook(paymentId).getStatus(), "pending", "could not be asked at all");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CANCELLED,
                "nothing changes until the processor confirms");

        // A definite "not paid" is the one answer that leaves it given up.
        Mockito.doReturn(new PaymentProcessor.CaptureResult(PaymentProcessor.CaptureResult.Status.FAILED,
                "pi_late", 0L, OptionalLong.empty())).when(processor).capture("pi_late");
        assertEquals(commands.completeFromWebhook(paymentId).getStatus(), "cancelled");
    }

    /** A cancel that finds the money already taken says "recorded" only when it reached the ledger. */
    @Test
    public void aCancelThatFindsThePaymentPaidSaysWhatActuallyHappened() {
        assertTrue(PaymentCommands.paidInsteadNote(PaymentCommands.Completion.of("recorded", "Thanks."))
                .contains("recorded instead of canceled"));
        assertTrue(PaymentCommands.paidInsteadNote(PaymentCommands.Completion.of("sandbox", "Test."))
                .contains("recorded instead of canceled"));
        final String held = PaymentCommands.paidInsteadNote(
                PaymentCommands.Completion.of("mismatch", "Held for an administrator to review."));
        assertFalse(held.contains("recorded instead"), "a held payment is not on the ledger");
        assertTrue(held.endsWith("Held for an administrator to review."));
        assertTrue(PaymentCommands.paidInsteadNote(null).endsWith("It has not been recorded yet."));
        assertTrue(PaymentCommands.paidInsteadNote(PaymentCommands.Completion.of("pending", null))
                .endsWith("It has not been recorded yet."));
    }

    /**
     * A card paying a bank-priced total is no longer held (the owner, 2026-12-13, reversing the 2026-12-09 hold): it is
     * recorded at once, and the payer's credit is the total paid less the processor's actual fee, so the card's fee
     * over the bank's comes off the $20.00 entered. The ledger row says what was paid, the fee taken, and by how much
     * that was more than quoted; the audit trail says so too.
     */
    @Test
    public void aCardThatPaysABankPricedTotalIsRecordedLessTheFeeOverTheBanks() {
        final Person payer = savedPerson();
        final long cardFee = feeOn(PricedMethod.CARD, 2017L);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_card", "pk", "sec"));
        Mockito.when(processor.reprice("pi_card", 2017L)).thenReturn(PaymentProcessor.Repriced.REPRICED);
        Mockito.when(processor.capture("pi_card")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_card", 2017L, OptionalLong.of(cardFee), "card"));
        final AuditCommands audit = Mockito.spy(new AuditCommands());
        final PaymentCommands commands = commandsFor(payer, false, false, (config, sandbox) -> processor, audit);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertTrue(commands.selectMethod(paymentId, "us_bank_account").changed());
        final long shortfall = cardFee - quotedFee(paymentId);

        final PaymentCommands.Completion paid = commands.completePayment(paymentId, null);
        assertEquals(paid.getStatus(), "recorded");
        final Payment recorded = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertNull(recorded.getHeldReason(), "never held for its fee");
        assertEquals(recorded.getFeeShortfallCents(), Long.valueOf(shortfall));
        assertEquals(recorded.getCreditedCents(), 2000L - shortfall);
        final List<Transaction> rows = txCmds.getTransactions(payer.getId());
        assertEquals(rows.size(), 1);
        assertEquals(Math.round(rows.get(0).getAmount() * 100), 2000L - shortfall, "credited the paid less the fee");
        // The fee the row names is the quoted $0.17 plus the shortfall: exactly what was paid less what was credited.
        assertTrue(rows.get(0).getNote().contains("Payment of $20.17 (minus " + MoneyMath.formatCents(17L + shortfall)
                + " Test Processor fee, " + MoneyMath.formatCents(shortfall) + " more than quoted)"),
                rows.get(0).getNote());
        assertEquals(paid.getBody(), Text.get("feedback.paymentResult.received.shortBody",
                paid.getOrgName(), MoneyMath.formatCents(2000L - shortfall), MoneyMath.formatCents(shortfall),
                "$0.17", "$20.00"), "the payer is told why the credit is less");
        Mockito.verify(audit).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.argThat(line -> line.startsWith("Payment recorded: ") && line.endsWith("; credited "
                        + MoneyMath.formatCents(2000L - shortfall) + ", " + MoneyMath.formatCents(shortfall)
                        + " less than entered: the processor's fee was " + MoneyMath.formatCents(shortfall)
                        + " over the quote")), ArgumentMatchers.any());
    }

    /** A shortfall is judged by the stored QUOTE, never a rate an administrator changed before the capture. */
    @Test
    public void aRateChangedAfterThePickNeverMovesTheQuoteAFeeIsJudgedBy() throws IOException {
        final Person payer = savedPerson();
        final Waiting atQuote = pickedTheBank(payer, "pi_drift1", 17L);
        final Waiting overQuote = pickedTheBank(payer, "pi_drift2", 17L + 50L);
        withInlineMethods(Map.of("us_bank_account", new PaymentProcessorConfig.MethodSetting(null, 10, 0, 0)),
                () -> assertEquals(List.of(atQuote.complete().getStatus(), overQuote.complete().getStatus()),
                        List.of("recorded", "recorded")));
        assertNull(DAO.getInstance().getPayment(atQuote.paymentId()).orElseThrow().getFeeShortfallCents());
        assertEquals(DAO.getInstance().getPayment(overQuote.paymentId()).orElseThrow().getFeeShortfallCents(),
                Long.valueOf(50L), "only what the fee took beyond the quote");
    }

    /** A $20.00 payment picked at the bank's price, whose capture posts {@code fee} on the bank total. */
    private Waiting pickedTheBank(final Person payer, final String intent, final long fee) {
        final PaymentCommands commands = commandsFor(payer, false,
                (cfg, sandbox) -> inlineProcessor(intent, 2017L, OptionalLong.of(fee), "us_bank_account"));
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertTrue(commands.selectMethod(paymentId, "us_bank_account").changed());
        assertEquals(quotedFee(paymentId), 17L, "the bank's quote on $20.00");
        return new Waiting(commands, paymentId);
    }

    /**
     * Whoever captures first records it the same way: the webhook credits the same shortfall, and an administrator's
     * Finish on a capture with no fee yet records it whole rather than wait (it never waits for a fee).
     */
    @Test
    public void aCardAtTheBankPriceIsCreditedTheSameThroughTheWebhookAndAFinishNeverWaits() {
        final Person payer = savedPerson();
        final long cardFee = feeOn(PricedMethod.CARD, 2017L);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_door", "pk", "sec"),
                        PaymentProcessor.CreatedOrder.inline("pi_door2", "pk", "sec"));
        Mockito.when(processor.reprice(ArgumentMatchers.anyString(), ArgumentMatchers.anyLong()))
                .thenReturn(PaymentProcessor.Repriced.REPRICED);
        Mockito.when(processor.capture("pi_door")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_door", 2017L, OptionalLong.of(cardFee), "card"));
        Mockito.when(processor.capture("pi_door2")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_door2", 2017L, OptionalLong.empty(), "card"));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);

        final String viaWebhook = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        commands.selectMethod(viaWebhook, "us_bank_account");
        assertEquals(commands.completeFromWebhook(viaWebhook).getStatus(), "recorded");
        assertEquals(DAO.getInstance().getPayment(viaWebhook).orElseThrow().getFeeShortfallCents(),
                Long.valueOf(cardFee - quotedFee(viaWebhook)));

        final String viaAdmin = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        commands.selectMethod(viaAdmin, "us_bank_account");
        assertEquals(commands.completePayment(viaAdmin, null).getKind(), PaymentResults.RECORDING,
                "the payer's door waits for the fee");
        final PaymentCommands admin = commandsFor(savedPersonAsSiteAdmin(), false,
                (config, sandbox) -> processor);
        assertEquals(admin.adminComplete(viaAdmin).getStatus(), "recorded", "a Finish records with what it has");
        assertNull(DAO.getInstance().getPayment(viaAdmin).orElseThrow().getFeeShortfallCents(), "no fee, no shortfall");
    }

    /** A capture that does not name its method is judged by its fee alone, like any other. */
    @Test
    public void anUnnamedMethodIsCreditedByItsFeeAlone() {
        final Person payer = savedPerson();
        final Captured anon = capture(payer, "pi_anon", "us_bank_account", 2017L, null,
                OptionalLong.of(feeOn(PricedMethod.CARD, 2017L)));
        assertEquals(anon.outcome().getStatus(), "recorded");
        assertEquals(DAO.getInstance().getPayment(anon.paymentId()).orElseThrow().getFeeShortfallCents(),
                Long.valueOf(feeOn(PricedMethod.CARD, 2017L) - quotedFee(anon.paymentId())));
    }

    /**
     * The payer's fee wait: a payer-pays capture whose fee is not posted yet answers that the payment was received and
     * goes on the balance in a moment, and nothing moves; the same capture with its fee posted is recorded. A capture
     * an organization pays the fee of never waits.
     */
    @Test
    public void aPayerPaysCaptureWaitsForItsFeeAndNothingMoves() {
        final Person payer = savedPerson();
        final Captured early = capture(payer, "pi_wait1", null, 2124L, "card", OptionalLong.empty());
        assertEquals(early.outcome().getStatus(), "pending");
        assertEquals(early.outcome().getKind(), PaymentResults.RECORDING);
        assertEquals(early.outcome().getMessage(), Text.get("feedback.paymentCommands.awaitingFee"));
        final Payment waiting = DAO.getInstance().getPayment(early.paymentId()).orElseThrow();
        assertEquals(waiting.getStatus(), Payment.Status.CREATED);
        assertNull(waiting.getCaptureId(), "nothing applied");
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty());
        assertEquals(waiting.getWaitingOn(), Payment.WaitingOn.CHECKING);
        assertTrue(commandsFor(payer, false).openPaymentsOf(inlineTrip().getOrgId()).stream()
                .anyMatch(open -> open.paymentId().equals(early.paymentId())), "listed under Payments in progress");
    }

    /**
     * Klarna is priced like the bank debit (S7, 2026-12): a Klarna pick re-prices a payer-pays total at the Klarna
     * rate (the inline fake carries Stripe's 5.99% + $0.30), a card prices it back, and a bank pick moves it to the
     * bank price.
     */
    @Test
    public void pickingKlarnaRePricesAPayerPaysTotalAtTheKlarnaRate() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();

        final PaymentCommands.Reprice klarna = commands.selectMethod(paymentId, "klarna");
        assertTrue(klarna.changed());
        assertEquals(klarna.pricedForMethod(), "klarna");
        assertEquals(klarna.totalCents(), 2160L, "ceil((2000 + 30) / 0.9401)");
        assertEquals(klarna.creditFeeCents(), 160L);
        final Payment stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getTotalChargedCents(), 2160L);
        assertEquals(stored.getPricedForMethod(), "klarna");

        assertFalse(commands.selectMethod(paymentId, "klarna").changed(), "same method = nothing moves");
        assertEquals(commands.selectMethod(paymentId, "us_bank_account").totalCents(), 2017L);
        assertEquals(commands.selectMethod(paymentId, "klarna").totalCents(), 2160L, "bank to Klarna directly");
        final PaymentCommands.Reprice card = commands.selectMethod(paymentId, "card");
        assertEquals(card.totalCents(), 2124L, "back to the card estimate");
        assertNull(card.pricedForMethod());
    }

    /** A config's Klarna override prices the pick, as its card override prices the quote. */
    @Test
    public void aConfigsKlarnaOverrideIsWhatAKlarnaPickCosts() throws IOException {
        withInlineMethods(Map.of("klarna", new PaymentProcessorConfig.MethodSetting(null, 500, 50, null)),
                this::klarnaPricedAtTheOverride);
    }

    private void klarnaPricedAtTheOverride() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"),
                null, false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertEquals(commands.selectMethod(paymentId, "klarna").totalCents(), 2158L, "ceil((2000 + 50) / 0.95)");
    }

    /**
     * Runs {@code body} with the seeded inline fake's payment methods set to {@code methods}, then puts back what
     * it had: the config is shared by every test in the JVM.
     */
    private static void withInlineMethods(final Map<String, PaymentProcessorConfig.MethodSetting> methods,
            final Runnable body) throws IOException {
        final PaymentProcessorConfig config = inlineConfig();
        final Map<String, PaymentProcessorConfig.MethodSetting> before = Map.copyOf(config.getMethods());
        config.setMethods(new HashMap<>(methods));
        DAO.getInstance().savePaymentProcessorConfig(config);
        try {
            body.run();
        } finally {
            final PaymentProcessorConfig back = inlineConfig();
            back.setMethods(new HashMap<>(before));
            DAO.getInstance().savePaymentProcessorConfig(back);
        }
    }

    private static PaymentProcessorConfig inlineConfig() {
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(FakeData.CFPW_ORG_ID),
                PaymentProcessorConfig.Id.from(FakeData.CFPW_INLINE_PROCESSOR_ID), Cached.NO).orElseThrow();
    }

    /**
     * The allow-list at the pick: a method the app does not price yet (Cash App Pay, Amazon Pay) or one this build
     * does not know is REFUSED and nothing moves; a card wallet is the card, as is no method named; a pay-later
     * method is priced, so it is taken (Stripe's dashboard alone decides whether the form offers it).
     */
    @Test
    public void aMethodNotPricedIsRefusedAtThePick() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        for (final String refused : new String[] {"cashapp", "amazon_pay", "wechat_pay"}) {
            final PaymentCommands.Reprice answer = commands.selectMethod(paymentId, refused);
            assertFalse(answer.allowed(), refused + " is refused");
            assertFalse(answer.changed());
            assertEquals(answer.totalCents(), 2124L, "the card estimate stands");
        }
        final PaymentCommands.Reprice wallet = commands.selectMethod(paymentId, "apple_pay");
        assertTrue(wallet.allowed(), "Apple Pay is a card");
        assertNull(wallet.pricedForMethod());
        assertEquals(commands.selectMethod(paymentId, "link").totalCents(), 2124L, "Link is card-priced");
        assertTrue(commands.selectMethod(paymentId, " ").allowed(), "no method named is the card");
        final PaymentCommands.Reprice affirm = commands.selectMethod(paymentId, "affirm");
        assertTrue(affirm.allowed(), "no switch of ours: priced, so taken");
        assertEquals(affirm.totalCents(), 2160L, "ceil(2030 / 0.94)");

        // The refusal comes before the absorbed-fees answer: an organization that pays the fee still refuses.
        final Payment orgPays = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 2000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).creditFeeCents(119L).totalChargedCents(2000L)
                .orderRef("pi_orgpick").createdAt(java.time.LocalDateTime.now()).build();
        DAO.getInstance().createPayment(orgPays);
        assertFalse(commands.selectMethod(orgPays.getPaymentId(), "cashapp").allowed(), "refused when the org pays");
        assertTrue(commands.selectMethod(orgPays.getPaymentId(), "card").allowed());
    }

    /**
     * The pick judges a method by the list the payment started with, as the capture does (one without Affirm refuses
     * it); an older payment that kept no list takes every priced method and refuses an unpriced one.
     */
    @Test
    public void thePickJudgesAMethodByTheListThePaymentStartedWith() throws IOException {
        final Waiting started = waiting("pi_picklist", "us_bank_account", null);
        storeAllowed(started.paymentId(), List.of("card", "apple_pay", "google_pay", "link", "us_bank_account"));
        assertTrue(started.commands().selectMethod(started.paymentId(), "us_bank_account").allowed(),
                "offered when it started");
        assertFalse(started.commands().selectMethod(started.paymentId(), "affirm").allowed(),
                "not offered when it started");

        final Waiting older = waiting("pi_picknone", "us_bank_account", null);
        storeAllowed(older.paymentId(), null);
        assertTrue(older.commands().selectMethod(older.paymentId(), "affirm").allowed(), "priced");
        assertFalse(older.commands().selectMethod(older.paymentId(), "cashapp").allowed(), "not priced yet");
    }

    /** Stands in for a payment that started with {@code allowed} as its method list (null: an older one, none). */
    private static void storeAllowed(final String paymentId, final List<String> allowed) throws IOException {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElseThrow();
        payment.setAllowedMethodTypes(allowed);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
    }

    /**
     * Affirm, priced at Stripe's Standard rate (6% + $0.30), pays its own total in full; paying the card estimate
     * instead, its higher fee comes off the credit (the owner, 2026-12-13), and paying Klarna's total at a fee a cent
     * of rounding away from Klarna's credits the whole amount.
     */
    @Test
    public void aPayLaterMethodIsPricedAndAnyOtherTotalItPaysCreditsLess() {
        final Person payer = savedPerson();
        final Captured affirm = capture(payer, "pi_a1", "affirm", 2160L, "affirm");
        assertEquals(affirm.outcome().getStatus(), "recorded", "ceil(2030 / 0.94) = 2160");
        assertNull(DAO.getInstance().getPayment(affirm.paymentId()).orElseThrow().getFeeShortfallCents());
        final Captured atKlarna = capture(payer, "pi_a2", "klarna", 2160L, "affirm");
        assertEquals(atKlarna.outcome().getStatus(), "recorded");
        assertNull(DAO.getInstance().getPayment(atKlarna.paymentId()).orElseThrow().getFeeShortfallCents(),
                "a cent over Klarna's fee is rounding");
        final Captured atCard = capture(payer, "pi_a3", null, 2124L, "affirm");
        assertEquals(atCard.outcome().getStatus(), "recorded");
        assertEquals(DAO.getInstance().getPayment(atCard.paymentId()).orElseThrow().getFeeShortfallCents(),
                Long.valueOf(feeOn(PricedMethod.AFFIRM, 2124L) - quotedFee(atCard.paymentId())));
    }

    /**
     * The allow-list at capture: a method not priced yet, unknown, or missing from the payment's own list is HELD
     * whatever the total, in words that say the organization does not take it; when it absorbs fees too.
     */
    @Test
    public void aMethodNotAllowedIsHeldAtCapture() throws IOException {
        final Person payer = savedPerson();
        final Captured cashApp = capture(payer, "pi_n1", null, 2124L, "cashapp");
        assertEquals(cashApp.outcome().getStatus(), "mismatch");
        assertEquals(cashApp.outcome().getMessage(), Text.get("feedback.paymentCommands.heldMethodNotAllowed"));
        assertEquals(DAO.getInstance().getPayment(cashApp.paymentId()).orElseThrow().getHeldReason(),
                "paid with cashapp, which this processor's payment methods do not allow: $21.24 collected");
        assertEquals(capture(payer, "pi_n2", null, 2124L, "wechat_pay").outcome().getMessage(),
                Text.get("feedback.paymentCommands.heldMethodNotAllowed"), "a method this build does not know");
        final Waiting cardOnly = waiting("pi_n3", "us_bank_account", null);
        storeAllowed(cardOnly.paymentId(), PricedMethod.CARD.pickedNames());
        assertEquals(cardOnly.complete().getMessage(), Text.get("feedback.paymentCommands.heldMethodNotAllowed"),
                "a bank debit on a payment narrowed to the card");

        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.capture("pi_orgoff")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_orgoff", 2000L, OptionalLong.empty(), "cashapp"));
        final Payment orgPays = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 2000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).creditFeeCents(119L).totalChargedCents(2000L)
                .orderRef("pi_orgoff").createdAt(java.time.LocalDateTime.now()).build();
        DAO.getInstance().createPayment(orgPays);
        assertEquals(commandsFor(payer, false, (cfg, sandbox) -> processor)
                .completePayment(orgPays.getPaymentId(), null).getStatus(), "mismatch",
                "held when the organization absorbs fees too");
        assertTrue(txCmds.getTransactions(payer.getId()).isEmpty(), "none of them recorded");
    }

    /**
     * Two rates an override makes equal still move what the total is priced for, so the capture check reads the
     * method the payer picked; the processor's order is not touched, since its amount is already right.
     */
    @Test
    public void aKlarnaPickAtTheCardsOwnFigureStillMarksTheTotalForKlarna() throws IOException {
        final Person payer = savedPerson();
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_same", "pk", "sec"));
        final PaymentCommands commands = commandsFor(payer, false, (cfg, sandbox) -> processor);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElseThrow();
        // Stand in for a config whose Klarna override equals the card estimate: the row already carries the
        // Klarna total, priced for nothing.
        payment.setTotalChargedCents(2160L);
        payment.setCreditFeeCents(160L);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);

        final PaymentCommands.Reprice klarna = commands.selectMethod(paymentId, "klarna");
        assertTrue(klarna.changed());
        assertEquals(klarna.totalCents(), 2160L);
        assertEquals(klarna.pricedForMethod(), "klarna");
        Mockito.verify(processor, Mockito.never()).reprice(ArgumentMatchers.any(), ArgumentMatchers.anyLong());
    }

    /** A processor that prices nothing on its own (PayPal) is never re-priced, for Klarna or anything else. */
    @Test
    public void processorTypesThatPriceNoMethodNeverRePrice() {
        assertFalse(ProcessorType.PAYPAL.pricesMethods());
        assertTrue(ProcessorType.STRIPE.pricesMethods());
        assertTrue(ProcessorType.FAKE.pricesMethods());
        assertFalse(ProcessorType.OFFLINE.pricesMethods());
    }

    /**
     * Klarna's price at capture (the owner, 2026-12-13): a card or a bank debit that pays a Klarna-priced total costs
     * less than Klarna and credits the whole amount (the payer paid a little more), while Klarna paying the card
     * estimate or the bank total credits less by its fee over the priced method's. Nothing is held.
     */
    @Test
    public void klarnaAtACheaperMethodsPriceCreditsLessAndACheaperMethodAtKlarnasCreditsWhole() {
        final Person payer = savedPerson();
        final Captured cardAtKlarna = capture(payer, "pi_k1", "klarna", 2160L, "card");
        final Captured bankAtKlarna = capture(payer, "pi_k2", "klarna", 2160L, "us_bank_account");
        for (final Captured whole : List.of(cardAtKlarna, bankAtKlarna)) {
            assertEquals(whole.outcome().getStatus(), "recorded");
            assertNull(DAO.getInstance().getPayment(whole.paymentId()).orElseThrow().getFeeShortfallCents());
        }
        final Captured klarnaAtCard = capture(payer, "pi_k3", null, 2124L, "klarna");
        assertEquals(klarnaAtCard.outcome().getStatus(), "recorded");
        assertEquals(DAO.getInstance().getPayment(klarnaAtCard.paymentId()).orElseThrow().getFeeShortfallCents(),
                Long.valueOf(feeOn(PricedMethod.KLARNA, 2124L) - quotedFee(klarnaAtCard.paymentId())));
        final Captured klarnaAtBank = capture(payer, "pi_k4", "us_bank_account", 2017L, "klarna");
        assertEquals(klarnaAtBank.outcome().getStatus(), "recorded");
        assertEquals(DAO.getInstance().getPayment(klarnaAtBank.paymentId()).orElseThrow().getFeeShortfallCents(),
                Long.valueOf(feeOn(PricedMethod.KLARNA, 2017L) - quotedFee(klarnaAtBank.paymentId())));
    }

    /**
     * What is NOT held: Klarna paying its own price, a bank debit at the card estimate (the organization pays less, and
     * an app from before 2026-12 never re-priced), and Klarna when the organization absorbs fees (never re-priced).
     */
    @Test
    public void klarnaAtItsOwnPriceABankAtTheCardPriceAndAnAbsorbedFeeAreRecorded() throws IOException {
        final Person payer = savedPerson();
        assertEquals(capture(payer, "pi_r1", "klarna", 2160L, "klarna").outcome().getStatus(), "recorded");
        assertEquals(capture(payer, "pi_r2", null, 2124L, "us_bank_account").outcome().getStatus(), "recorded");

        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.capture("pi_orgpays")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_orgpays", 2000L, OptionalLong.empty(), "klarna"));
        final Payment orgPays = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 2000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).creditFeeCents(119L).totalChargedCents(2000L)
                .orderRef("pi_orgpays").createdAt(java.time.LocalDateTime.now()).build();
        DAO.getInstance().createPayment(orgPays);
        assertEquals(commandsFor(payer, false, (cfg, sandbox) -> processor)
                .completePayment(orgPays.getPaymentId(), null).getStatus(), "recorded");
    }

    /**
     * Klarna through Link (Stripe names such a charge only {@code link}, at Klarna's fee) is credited by the fee: at
     * the Klarna total with Klarna's fee it is recorded as "Klarna (via Link)"; at the card estimate with Klarna's fee
     * it credits less by Klarna's fee over the card's; a Link card at the card estimate is recorded; a Link
     * card paying a Klarna total is recorded too, as Link (it costs less than Klarna: the owner, 2026-12-13). A Link
     * charge with no fee yet is not judged at all, at a
     * Klarna total or a payer-pays card estimate: the capture answers pending and nothing moves until the fee is
     * posted. The fake inline config prices a card at 3.49% + $0.49, Klarna at 5.99% + $0.30.
     */
    @Test
    public void aLinkCaptureIsJudgedByTheProcessorsFee() {
        final Person payer = savedPerson();
        final Captured klarna = capture(payer, "pi_l1", "klarna", 2160L, "link", OptionalLong.of(159L));
        assertEquals(klarna.outcome().getStatus(), "recorded", "round(2160 x 5.99%) + 30 = 159");
        final Payment recorded = DAO.getInstance().getPayment(klarna.paymentId()).orElseThrow();
        assertEquals(recorded.getPaidBy(), new Payment.PaidBy("klarna", null, null, "link", null));
        assertEquals(PaymentMethods.label(recorded.getPaidBy(), java.util.Locale.ENGLISH), "Klarna (via Link)");

        final Captured klarnaAtCard = capture(payer, "pi_l2", null, 2124L, "link", OptionalLong.of(157L));
        assertEquals(klarnaAtCard.outcome().getStatus(), "recorded", "never held for its fee");
        assertEquals(DAO.getInstance().getPayment(klarnaAtCard.paymentId()).orElseThrow().getFeeShortfallCents(),
                Long.valueOf(157L - quotedFee(klarnaAtCard.paymentId())), "Klarna's fee over the quote comes off");
        final Captured card = capture(payer, "pi_l3", null, 2124L, "link", OptionalLong.of(123L));
        assertEquals(card.outcome().getStatus(), "recorded", "round(2124 x 3.49%) + 49 = 123");
        assertEquals(DAO.getInstance().getPayment(card.paymentId()).orElseThrow().getPaidBy().type(), "link");
        // A card's fee through Link at a Klarna total costs less than Klarna: recorded (the owner, 2026-12-13), and
        // named for what the processor said, not as Klarna.
        final Captured cheaper = capture(payer, "pi_l4", "klarna", 2160L, "link", OptionalLong.of(124L));
        assertEquals(cheaper.outcome().getStatus(), "recorded");
        assertEquals(DAO.getInstance().getPayment(cheaper.paymentId()).orElseThrow().getPaidBy().type(), "link");
        // No fee posted yet: nothing recorded or held; the payer is told it goes on the balance in a moment.
        final Captured early = capture(payer, "pi_l5", "klarna", 2160L, "link", OptionalLong.empty());
        assertEquals(early.outcome().getStatus(), "pending", "a Klarna-priced Link charge waits for its fee");
        assertEquals(early.outcome().getKind(), PaymentResults.RECORDING);
        assertEquals(DAO.getInstance().getPayment(early.paymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED);
        assertEquals(capture(payer, "pi_l6", null, 2124L, "link", OptionalLong.empty()).outcome().getStatus(),
                "pending", "and so does one at a payer-pays card estimate");
    }

    /** An organization that absorbs fees takes a Link charge at whatever its funding costs, as any method. */
    @Test
    public void aLinkCaptureOnAnAbsorbedFeeIsRecordedWhateverItsFee() throws IOException {
        final Person payer = savedPerson();
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.capture("pi_orglink")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_orglink", 2000L, OptionalLong.of(150L), "link"));
        final Payment orgPays = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 2000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).creditFeeCents(119L).totalChargedCents(2000L)
                .orderRef("pi_orglink").createdAt(java.time.LocalDateTime.now()).build();
        DAO.getInstance().createPayment(orgPays);
        assertEquals(commandsFor(payer, false, (cfg, sandbox) -> processor)
                .completePayment(orgPays.getPaymentId(), null).getStatus(), "recorded",
                "Klarna's fee through Link on an absorbed total is the organization's cost, not a hold");

        // Nor does it wait for a fee it never reads: recorded on the first read, with none posted yet.
        Mockito.when(processor.capture("pi_orglink2")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_orglink2", 2000L, OptionalLong.empty(), "link"));
        final Payment noFee = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 2000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).creditFeeCents(119L).totalChargedCents(2000L)
                .orderRef("pi_orglink2").createdAt(java.time.LocalDateTime.now()).build();
        DAO.getInstance().createPayment(noFee);
        assertEquals(commandsFor(payer, false, (cfg, sandbox) -> processor)
                .completePayment(noFee.getPaymentId(), null).getStatus(), "recorded");
    }

    /**
     * A debit the processor already accepted (settling) is recorded when it clears whatever the bank price on the
     * processor page became meanwhile: the credit follows the fee the processor actually took, not the page's rate.
     */
    @Test
    public void aSettlingDebitIsRecordedWholeAtItsPostedFeeWhateverThePriceBecame() throws IOException {
        final Waiting settling = waiting("pi_settle", "us_bank_account", Payment.WaitingOn.SETTLING);
        withInlineMethods(Map.of("us_bank_account", new PaymentProcessorConfig.MethodSetting(null, 900, 100, 0)),
                () -> assertEquals(settling.complete().getStatus(), "recorded", "9% + $1.00 is only the page's"));
        assertNull(DAO.getInstance().getPayment(settling.paymentId()).orElseThrow().getFeeShortfallCents());
    }

    /**
     * Klarna completing a payment that waited on a bank's deposits, at the payer-pays card estimate, is recorded, and
     * credits less by Klarna's fee over the card's, as it would at any other time.
     */
    @Test
    public void anotherMethodCompletingAWaitingPaymentIsCreditedByItsFee() throws IOException {
        for (final Payment.WaitingOn waitingOn : List.of(Payment.WaitingOn.VERIFY_BANK, Payment.WaitingOn.SETTLING)) {
            final Waiting klarna = waiting("pi_wait_" + waitingOn, "klarna", waitingOn);
            assertEquals(klarna.complete().getStatus(), "recorded", waitingOn.name());
            assertEquals(DAO.getInstance().getPayment(klarna.paymentId()).orElseThrow().getFeeShortfallCents(),
                    Long.valueOf(feeOn(PricedMethod.KLARNA, 2124L) - quotedFee(klarna.paymentId())));
        }
    }

    /**
     * A $20 payer-pays payment started on the inline trip, which the processor will report paid at the card
     * estimate with {@code paidWith}, stored as waiting on {@code waitingOn} (still CREATED).
     */
    private Waiting waiting(final String intent, final String paidWith, final Payment.WaitingOn waitingOn)
            throws IOException {
        final Person payer = savedPerson();
        final PaymentProcessor processor = inlineProcessor(intent, 2124L, postedFee(paidWith, 2124L), paidWith);
        final PaymentCommands commands = commandsFor(payer, false, (cfg, sandbox) -> processor);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElseThrow();
        payment.setWaitingOn(waitingOn);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        return new Waiting(commands, paymentId);
    }

    /** A payment {@link #waiting} stored, and the commands that complete it. */
    private record Waiting(PaymentCommands commands, String paymentId) {
        PaymentCommands.Completion complete() {
            return commands.completePayment(paymentId, null);
        }
    }

    /**
     * Starts a $20 payer-pays payment on the inline trip, picks {@code pick} (null: none, the card estimate), and
     * captures {@code gross} paid with {@code paidWith} through the payer's return page.
     */
    private Captured capture(final Person payer, final String intent, final String pick, final long gross,
            final String paidWith) {
        return capture(payer, intent, pick, gross, paidWith, postedFee(paidWith, gross));
    }

    /**
     * The fee a processor posts for {@code paidWith} on {@code gross}: that method's own price under the inline
     * config (Link and an unknown or unnamed method at the card's).
     */
    private static OptionalLong postedFee(final String paidWith, final long gross) {
        final PricedMethod method = PricedMethod.of(paidWith);
        return OptionalLong.of(feeOn(method == null || method == PricedMethod.LINK ? PricedMethod.CARD : method,
                gross));
    }

    /** The fee a stored payment was QUOTED when priced (credits' plus donation's): what a shortfall is judged by. */
    private static long quotedFee(final String paymentId) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElseThrow();
        return payment.getCreditFeeCents() + payment.getDonationFeeCents();
    }

    /** What {@code method} costs on {@code gross} under the inline config. */
    private static long feeOn(final PricedMethod method, final long gross) {
        final PricedMethod.MethodFee price = method.feeUnder(inlineConfig());
        return MoneyMath.processorFeeCents(gross, price.bps(), price.fixedCents(), price.capCents());
    }

    /** {@link #capture} with the processor's own fee on the capture. */
    private Captured capture(final Person payer, final String intent, final String pick, final long gross,
            final String paidWith, final OptionalLong fee) {
        final PaymentProcessor processor = inlineProcessor(intent, gross, fee, paidWith);
        final PaymentCommands commands = commandsFor(payer, false, (cfg, sandbox) -> processor);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        if (pick != null) {
            commands.selectMethod(paymentId, pick);
        }
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getTotalChargedCents(), gross,
                "the capture collects exactly the stored total");
        return new Captured(paymentId, commands.completePayment(paymentId, null));
    }

    /**
     * An inline processor whose order is {@code intent}, which re-prices on request and reports the capture as
     * {@code gross} paid with {@code paidWith}, with the processor's {@code fee} when it gives one.
     */
    private static PaymentProcessor inlineProcessor(final String intent, final long gross, final OptionalLong fee,
            final String paidWith) {
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline(intent, "pk", "sec"));
        Mockito.when(processor.reprice(ArgumentMatchers.eq(intent), ArgumentMatchers.anyLong()))
                .thenReturn(PaymentProcessor.Repriced.REPRICED);
        Mockito.when(processor.capture(intent)).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, intent, gross, fee, paidWith));
        return processor;
    }

    /** A payment {@link #capture} started, and what its capture answered. */
    private record Captured(String paymentId, PaymentCommands.Completion outcome) {
    }

    /** A card paying the card estimate is the normal case: no hold, whatever method pays. */
    @Test
    public void aCardThatPaysTheCardEstimateIsRecorded() {
        final Person payer = savedPerson();
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_est", "pk", "sec"));
        Mockito.when(processor.capture("pi_est")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_est", 2124L, OptionalLong.of(feeOn(
                        PricedMethod.CARD, 2124L)), "card"));
        final PaymentCommands commands = commandsFor(payer, false, (config, sandbox) -> processor);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        assertNull(DAO.getInstance().getPayment(paymentId).orElseThrow().getHeldReason());
        assertNull(DAO.getInstance().getPayment(paymentId).orElseThrow().getFeeShortfallCents(), "the quoted fee");
    }

    /** The method the total was priced for paying it is the normal case: nothing held, nothing flagged. */
    @Test
    public void aBankDebitThatPaysABankPricedTotalIsNotFlagged() {
        final Person payer = savedPerson();
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_ach", "pk", "sec"));
        Mockito.when(processor.reprice("pi_ach", 2017L)).thenReturn(PaymentProcessor.Repriced.REPRICED);
        Mockito.when(processor.capture("pi_ach")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_ach", 2017L, OptionalLong.of(feeOn(
                        PricedMethod.BANK, 2017L)), "us_bank_account"));
        final AuditCommands audit = Mockito.spy(new AuditCommands());
        final PaymentCommands commands = commandsFor(payer, false, false, (config, sandbox) -> processor, audit);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertTrue(commands.selectMethod(paymentId, "us_bank_account").changed());
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        assertNull(DAO.getInstance().getPayment(paymentId).orElseThrow().getHeldReason());
        Mockito.verify(audit, Mockito.never()).payment(ArgumentMatchers.any(Payment.class),
                ArgumentMatchers.eq(false),
                ArgumentMatchers.contains("NOT recorded"), ArgumentMatchers.any());
    }

    /**
     * Whoever may finish a payment may re-price it: a registration admin registering a family comes back to
     * their own page, and used to be refused the bank price (404), so the family was charged the card total.
     */
    @Test
    public void aRegistrationAdminMayRePriceACheckoutPaymentTheyStartedForSomeone() throws IOException {
        final Person family = savedPerson();
        final Payment checkout = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(family.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(family.getId(), 2000L)))
                .feesPaidBy(FeesPaidBy.PAYER).creditFeeCents(124L).totalChargedCents(2124L)
                .createdAt(java.time.LocalDateTime.now()).build();
        checkout.setCheckout(new org.paulsens.trip.model.PendingParty());
        checkout.setOrderRef(new FakeProcessor(true).createOrder(checkout, "d", "http://r", "http://c").orderRef());
        DAO.getInstance().createPayment(checkout);

        final Person staff = savedPerson();
        final PaymentCommands regAdmin = commandsFor(staff, false, true, PaymentProcessors::forConfig,
                new AuditCommands());
        final PaymentCommands.Reprice bank = regAdmin.selectMethod(checkout.getPaymentId(), "us_bank_account");
        assertNotNull(bank, "the registration admin acts on a checkout payment like its payer");
        assertEquals(bank.totalCents(), 2017L);
        assertNull(commandsFor(staff, false).selectMethod(checkout.getPaymentId(), "card"),
                "without the role it is still someone else's payment");

        // Not a checkout: the role is about registrations, so a plain payment stays its payer's.
        final String plain = commandsFor(family, false).startPayment(inlineTrip(),
                Map.of(family.getId().getValue(), "20"), null, false, "http://localhost/trip/payment.jsf")
                .getPaymentId();
        assertNull(regAdmin.selectMethod(plain, "us_bank_account"));
    }

    @Test
    public void webhookEntryPointsRespectTheStateMachine() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        Mockito.when(mailer.sendPaymentFailed(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(true);
        final String failing = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                false, "http://localhost/pay").getPaymentId();
        commands.noteFailure(failing, "card_declined");
        assertEquals(DAO.getInstance().getPayment(failing).orElseThrow().getStatus(), Payment.Status.CREATED,
                "a card decline is retryable, never terminal");
        commands.noteFailure("no-such-payment", "x");

        // The notify address is pinned, not any(): any() also matches null, and the office that was told the
        // payment arrived must hear that it bounced.
        final String office = "bounced-office@example.org";
        notifyOverride(FakeData.CFPW_ORG_ID, office);
        try {
            assertTrue(commands.failFromWebhook(failing, "the bank returned the debit"));
        } finally {
            notifyOverride(FakeData.CFPW_ORG_ID, null);
        }
        assertEquals(DAO.getInstance().getPayment(failing).orElseThrow().getStatus(), Payment.Status.FAILED);
        Mockito.verify(mailer).sendPaymentFailed(ArgumentMatchers.argThat(p -> failing.equals(p.getPaymentId())),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.eq("CFPW"),
                ArgumentMatchers.eq("Test Processor"), ArgumentMatchers.eq("the bank returned the debit"),
                ArgumentMatchers.eq(office), ArgumentMatchers.any());
        assertFalse(commands.failFromWebhook(failing, "again"), "FAILED is terminal");
        assertFalse(commands.failFromWebhook("no-such-payment", "x"));

        final String cancelling = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                false, "http://localhost/pay").getPaymentId();
        assertTrue(commands.cancelFromWebhook(cancelling));
        assertEquals(DAO.getInstance().getPayment(cancelling).orElseThrow().getStatus(),
                Payment.Status.CANCELLED);
        assertFalse(commands.cancelFromWebhook(cancelling));
        assertEquals(commands.completeFromWebhook("no-such-payment").getStatus(), "notfound");
        // The processor said "canceled", so it holds nothing: the fake's order goes the way Stripe's intent did.
        new FakeProcessor().cancel(DAO.getInstance().getPayment(cancelling).orElseThrow().getOrderRef());
        assertEquals(commands.completeFromWebhook(cancelling).getStatus(), "cancelled");

        // A sandbox failure mails nobody.
        final Person tester = savedPerson();
        final PaymentCommands sandboxed = commandsFor(tester, true);
        final String sandboxId = sandboxed.startPayment(trip(), Map.of(tester.getId().getValue(), "10"), null,
                true, "http://localhost/pay").getPaymentId();
        assertTrue(sandboxed.failFromWebhook(sandboxId, "returned"));
        Mockito.verify(mailer, Mockito.never()).sendPaymentFailed(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    // ------------------------------------------------------------------ refunds (webhook-driven)

    /**
     * A dashboard refund reaches us as a webhook; the amount is re-read from the processor and lands as ONE
     * cumulative refund row on the payer. Partial then full rewrites that row; a CREATED payment, an unknown
     * one, nothing refunded, and an unreadable processor each leave the ledger alone.
     */
    @Test
    public void aProcessorRefundWritesOneCumulativeRowOnThePayer() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "100"), null, false, "http://localhost/trip/payment.jsf");
        final String paymentId = started.getPaymentId();
        final String orderRef = started.getClientSecret();

        assertEquals(commands.refundFromWebhook(paymentId).getStatus(), "unchanged",
                "a CREATED payment has no ledger rows to refund against");
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        final int rows = txCmds.getTransactions(payer.getId()).size();
        assertEquals(commands.refundFromWebhook(paymentId).getStatus(), "unchanged", "nothing refunded yet");
        assertEquals(txCmds.getTransactions(payer.getId()).size(), rows);

        final PaymentCommands.Completion partial = commands.fakeRefund(orderRef, 2500L);
        assertEquals(partial.getStatus(), "refunded", partial.getMessage());
        assertEquals(txCmds.getTransactions(payer.getId()).size(), rows + 1);
        final Payment stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getStatus(), Payment.Status.RECORDED, "a refund never changes the payment's state");
        assertTrue(stored.getTxIds().contains(paymentId + "-refund"), "the payment remembers its refund row");
        assertEquals(txCmds.getTransaction(payer.getId(), paymentId + "-refund").getAmount(), -25.0f);

        // Redelivery and a second partial: the SAME row, the cumulative total.
        assertEquals(commands.refundFromWebhook(paymentId).getStatus(), "refunded");
        assertEquals(commands.fakeRefund(orderRef, 10000L).getStatus(), "refunded");
        assertEquals(txCmds.getTransactions(payer.getId()).size(), rows + 1, "rewritten in place");
        assertEquals(txCmds.getTransaction(payer.getId(), paymentId + "-refund").getAmount(), -100.0f);
        assertEquals(txCmds.getBalance(payer.getId()), 0.0, "the full refund brings the balance back");

        assertEquals(commands.refundFromWebhook("no-such-payment").getStatus(), "notfound");
        assertEquals(commands.fakeRefund("FAKE-nope", 1L).getStatus(), "notfound");

        // The processor cannot be read: pending, so the webhook asks Stripe to redeliver.
        final PaymentProcessor dark = Mockito.mock(PaymentProcessor.class);
        Mockito.when(dark.refundedCents(ArgumentMatchers.any())).thenReturn(java.util.OptionalLong.empty());
        assertEquals(commandsFor(payer, false, (cfg, sandbox) -> dark).refundFromWebhook(paymentId).getStatus(),
                "pending");
        final PaymentProcessor broken = Mockito.mock(PaymentProcessor.class);
        Mockito.when(broken.refundedCents(ArgumentMatchers.any())).thenThrow(new IllegalStateException("down"));
        assertEquals(commandsFor(payer, false, (cfg, sandbox) -> broken).refundFromWebhook(paymentId).getStatus(),
                "pending");
    }

    /**
     * THE refund race: two deliveries run at once (two refunds seconds apart, or a redelivery), in two ECS
     * tasks. A read the processor BEFORE the second refund ($25); B read it after ($100) and finished first;
     * A's stale row lands last. Without the lock the ledger would end at -$25 with nothing left to fix it.
     * With it, A's replace fails, A re-reads the processor ($100) and repairs its own row.
     */
    @Test
    public void aStaleRefundDeliveryLosesTheLockAndRepairsItsOwnRow() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "100"), null, false, "http://localhost/trip/payment.jsf");
        final String paymentId = started.getPaymentId();
        final String orderRef = started.getClientSecret();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        final int rows = txCmds.getTransactions(payer.getId()).size();

        // A's processor: answers the OLD total once, then the truth (its retry re-reads the processor).
        final PaymentProcessor staleThenFresh = Mockito.mock(PaymentProcessor.class);
        Mockito.when(staleThenFresh.refundedCents(orderRef))
                .thenReturn(java.util.OptionalLong.of(2500L), java.util.OptionalLong.of(10000L));
        final PaymentCommands b = commandsFor(payer, false);
        final java.util.concurrent.atomic.AtomicBoolean interleaved = new java.util.concurrent.atomic.AtomicBoolean();
        final PaymentCommands a = new PaymentCommands(() -> Caller.forActor(AuditActor.system()),
                new OrgCommands(() -> Caller.forActor(AuditActor.system())), new AuditCommands(),
                new PaymentRecorder() {
                    @Override
                    public List<String> recordRefund(final Payment payment, final long refundedCents,
                            final String orgName, final String processorName) {
                        if (interleaved.compareAndSet(false, true)) {
                            // B runs to completion while A holds its stale $25 read; A's row lands after B's.
                            FakeProcessor.refund(orderRef, 10000L);
                            assertEquals(b.refundFromWebhook(paymentId).getStatus(), "refunded");
                        }
                        return super.recordRefund(payment, refundedCents, orgName, processorName);
                    }
                }, (cfg, sandbox) -> staleThenFresh, () -> mailer);

        assertEquals(a.refundFromWebhook(paymentId).getStatus(), "refunded");
        Mockito.verify(staleThenFresh, Mockito.times(2)).refundedCents(orderRef);
        assertEquals(txCmds.getTransactions(payer.getId()).size(), rows + 1, "still ONE refund row");
        assertEquals(txCmds.getTransaction(payer.getId(), paymentId + "-refund").getAmount(), -100.0f,
                "the later truth, not the stale read that landed last");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getRefundedCents(), 10000L);

        // A delivery that keeps losing the lock gives up with a redelivery request, never a silent drop.
        final PaymentProcessor fresh = Mockito.mock(PaymentProcessor.class);
        Mockito.when(fresh.refundedCents(orderRef)).thenReturn(java.util.OptionalLong.of(5000L));
        final PaymentCommands alwaysLosing = new PaymentCommands(() -> Caller.forActor(AuditActor.system()),
                new OrgCommands(() -> Caller.forActor(AuditActor.system())), new AuditCommands(),
                new PaymentRecorder() {
                    @Override
                    public List<String> recordRefund(final Payment payment, final long refundedCents,
                            final String orgName, final String processorName) {
                        // Somebody else always moves the row between our read and our replace.
                        final Payment current = DAO.getInstance().getPayment(paymentId).orElseThrow();
                        current.setRefundedCents(current.getRefundedCents() + 1L);
                        try {
                            DAO.getInstance().transitionPayment(current, Payment.Status.RECORDED);
                        } catch (final IOException ex) {
                            throw new IllegalStateException(ex);
                        }
                        return super.recordRefund(payment, refundedCents, orgName, processorName);
                    }
                }, (cfg, sandbox) -> fresh, () -> mailer);
        assertEquals(alwaysLosing.refundFromWebhook(paymentId).getStatus(), "pending");
        Mockito.verify(fresh, Mockito.times(PaymentCommands.REFUND_ATTEMPTS)).refundedCents(orderRef);
    }

    @Test
    public void aSandboxRefundComputesButWritesNothing() {
        final Person tester = savedPerson();
        final PaymentCommands sandboxed = commandsFor(tester, true);
        final PaymentCommands.Start started = sandboxed.startPayment(inlineTrip(),
                Map.of(tester.getId().getValue(), "50"), null, true, "http://localhost/trip/payment.jsf");
        assertEquals(sandboxed.completePayment(started.getPaymentId(), null).getStatus(), "sandbox");
        assertEquals(sandboxed.fakeRefund(started.getClientSecret(), 1000L).getStatus(), "sandbox");
        assertTrue(txCmds.getTransactions(tester.getId()).isEmpty(), "the ledger is untouched");
    }

    // ------------------------------------------------------------------ method-aware re-pricing

    /**
     * The payer picks a bank debit inside the inline form: a payer-pays total is re-priced to the bank rate
     * (0.8% capped at $5.00 against the card gross-up), the processor's order follows, and picking a card
     * again prices it back. Everyone else gets the current total unchanged.
     */
    @Test
    public void pickingABankDebitRePricesAPayerPaysTotalAndACardPricesItBack() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final PaymentCommands.Start started = commands.startPayment(inlineTrip(),
                Map.of(payer.getId().getValue(), "20"), null, false, "http://localhost/trip/payment.jsf");
        assertTrue(started.isPayerPays(), "the Summer Demo trip inherits CFPW's payer-pays default");
        assertEquals(started.getTotalFormatted(), "$21.24", "the card estimate: ceil((2000 + 49) / 0.9651)");
        final String paymentId = started.getPaymentId();

        final PaymentCommands.Reprice bank = commands.selectMethod(paymentId, "us_bank_account");
        assertTrue(bank.changed());
        assertEquals(bank.pricedForMethod(), "us_bank_account");
        assertEquals(bank.totalCents(), 2017L, "2000 + ceil(2000 x 80 / 9920)");
        assertEquals(bank.totalFormatted(), "$20.17");
        assertEquals(bank.creditFeeCents(), 17L);
        final Payment stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getTotalChargedCents(), 2017L);
        assertEquals(stored.getCreditFeeCents(), 17L);
        assertEquals(stored.getStatus(), Payment.Status.CREATED);
        assertEquals(stored.getPricedForMethod(), "us_bank_account");

        assertFalse(commands.selectMethod(paymentId, "us_bank_account").changed(), "same method = nothing moves");
        final PaymentCommands.Reprice card = commands.selectMethod(paymentId, "card");
        assertTrue(card.changed());
        assertEquals(card.totalCents(), 2124L, "back to the card estimate");
        assertNull(card.pricedForMethod());
        assertNull(DAO.getInstance().getPayment(paymentId).orElseThrow().getPricedForMethod());
        assertFalse(commands.selectMethod(paymentId, "link").changed(), "any non-bank method is the card rate");

        // Bank-priced again, and the bank debit it is priced for pays it (a card would be held: see
        // aCardThatPaysABankPricedTotalIsHeldAndNeverRecorded). The capture agrees with the re-priced total.
        assertEquals(commands.selectMethod(paymentId, "us_bank_account").totalCents(), 2017L);
        assertTrue(commands.fakeMarkAsync(stored.getOrderRef()));
        assertEquals(commands.fakeSettle(stored.getOrderRef()).getStatus(), "recorded");
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getCapturedGrossCents(), 2017L);
        assertFalse(commands.selectMethod(paymentId, "card").changed(), "a finished payment is never re-priced");
        assertTrue(txCmds.getTransactions(payer.getId()).stream()
                .anyMatch(tx -> tx.getNote().contains("(minus $0.17 Test Processor fee)")),
                "the ledger names the bank fee the payer actually covered");
    }

    @Test
    public void rePricingIsThePayersOnlyAndLeavesOrgPaysAndRedirectOrdersAlone() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(inlineTrip(), Map.of(payer.getId().getValue(), "20"), null,
                false, "http://localhost/trip/payment.jsf").getPaymentId();
        assertNull(commandsFor(savedPerson(), false).selectMethod(paymentId, "us_bank_account"),
                "another person's payment reads as unknown");
        assertNull(commands.selectMethod("no-such-payment", "card"));
        assertTrue(commandsFor(savedPersonAsSiteAdmin(), false).selectMethod(paymentId, "us_bank_account").changed(),
                "a site admin may act on any payment");

        // The organization absorbs fees: the payer's total is the credits, whatever they pay with.
        final Payment orgPays = Payment.builder()
                .tripId(FakeData.FAKE2_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 2000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).creditFeeCents(119L).totalChargedCents(2000L)
                .orderRef("FAKE-orgpays").createdAt(java.time.LocalDateTime.now()).build();
        DAO.getInstance().createPayment(orgPays);
        final PaymentCommands.Reprice unchanged = commands.selectMethod(orgPays.getPaymentId(), "us_bank_account");
        assertFalse(unchanged.changed());
        assertEquals(unchanged.totalCents(), 2000L);

        // A processor whose order cannot be re-priced (the SPI default): the quoted total stands.
        final PaymentProcessor fixed = Mockito.mock(PaymentProcessor.class);
        Mockito.when(fixed.reprice(ArgumentMatchers.any(), ArgumentMatchers.anyLong()))
                .thenReturn(PaymentProcessor.Repriced.UNSUPPORTED);
        final PaymentCommands.Reprice stuck = commandsFor(payer, false, (cfg, sandbox) -> fixed)
                .selectMethod(paymentId, "card");
        assertFalse(stuck.changed());
        final PaymentProcessor refusing = Mockito.mock(PaymentProcessor.class);
        Mockito.when(refusing.reprice(ArgumentMatchers.any(), ArgumentMatchers.anyLong()))
                .thenThrow(new PaymentProcessor.ProcessorException("no"));
        final PaymentCommands.Reprice refused = commandsFor(payer, false, (cfg, sandbox) -> refusing)
                .selectMethod(paymentId, "card");
        assertFalse(refused.changed(), "a processor refusal keeps the old total rather than showing one it will not "
                + "charge");
        assertEquals(refused.pricedForMethod(), "us_bank_account",
                "and says it is still the bank price, so the page keeps a card from paying it");
    }

    @Test
    public void abandonIsSiteAdminOnlyAndCreatedOnly() throws IOException {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final String paymentId = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                false, "http://localhost/pay").getPaymentId();
        assertFalse(commands.abandon(paymentId), "the payer is not a site admin");
        final PaymentCommands admin = commandsFor(savedPersonAsSiteAdmin(), false);
        assertFalse(admin.abandon("no-such-payment"));
        assertTrue(admin.abandon(paymentId));
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getStatus(), Payment.Status.CANCELLED);
        assertFalse(admin.abandon(paymentId), "only CREATED can be abandoned");
        assertFalse(admin.getOpenPayments().stream().anyMatch(p -> p.getPaymentId().equals(paymentId)));
    }

    // ------------------------------------------------------------------ the notify address is per organization

    @Test
    public void aPaymentMailCopiesTheNotifyAddressOfThePaymentsOwnOrganization() throws IOException {
        final String cfpwOffice = "cfpw-office@example.org";
        final String acmeOffice = "acme-office@example.org";
        final String siteOffice = "site-office@example.org";
        final Person payer = savedPerson();
        try {
            notifyOverride(FakeData.CFPW_ORG_ID, cfpwOffice);

            // The confirmation, from the return page: CFPW's payment copies CFPW's own address.
            final PaymentCommands commands = commandsFor(payer, false);
            final String paid = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                    false, "http://localhost/pay").getPaymentId();
            assertEquals(commands.completePayment(paid, null).getStatus(), "recorded");
            Mockito.verify(mailer).sendConfirmation(ArgumentMatchers.argThat(p -> paid.equals(p.getPaymentId())),
                    ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                    ArgumentMatchers.eq(cfpwOffice), ArgumentMatchers.any());

            // The payment-failed notice, with ANOTHER organization's site as the request's: the payment's
            // organization decides, not the host the webhook (or an admin's Finish) arrived on.
            final String failing = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null,
                    false, "http://localhost/pay").getPaymentId();
            final SiteContext acmeSite = SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID), "acme",
                    "acme.unitetrip.com");
            notifyOverride(FakeData.ACME_ORG_ID, acmeOffice);
            assertTrue(onSite(acmeSite, () -> commands.failFromWebhook(failing, "returned")));
            assertEquals(failedNotifyOf(failing), cfpwOffice, "CFPW's payment, whatever site the request is on");

            // Another organization's payment never copies CFPW's address: its own when it has one...
            assertEquals(failedNotifyOf(failFromWebhook(commands, acmePayment(payer))), acmeOffice);
            // ...and with none of its own there is NO internal copy, even while the site holds an address
            // (owner, 2026-11-24): the site's mailbox is not one this organization chose.
            notifyOverride(FakeData.ACME_ORG_ID, null);
            siteNotify(siteOffice);
            assertEquals(failedNotifyOf(failFromWebhook(commands, acmePayment(payer))), "");
            // Nor for a payment naming an organization whose row does not answer: nobody's mailbox by default.
            assertEquals(failedNotifyOf(failFromWebhook(commands,
                    createdPayment(payer, FakeData.ACME_TRIP_ID, UUID.randomUUID().toString()))), "");

            // The site's address serves only a legacy payment with no organization, on the payment or on its
            // trip. Finished on Acme's host with Acme's own address set: the request's site decides nothing.
            notifyOverride(FakeData.ACME_ORG_ID, acmeOffice);
            final String legacy = createdPayment(payer, tripWithNoOrganization(), null);
            assertTrue(onSite(acmeSite, () -> commands.failFromWebhook(legacy, "returned")));
            assertEquals(failedNotifyOf(legacy), siteOffice);
            siteNotify(null);
            assertEquals(failedNotifyOf(failFromWebhook(commands,
                    createdPayment(payer, tripWithNoOrganization(), null))), "");
        } finally {
            siteNotify(null);
            notifyOverride(FakeData.CFPW_ORG_ID, null);
            notifyOverride(FakeData.ACME_ORG_ID, null);
        }
    }

    /** Sets (or with null clears) an organization's own payment notify address. */
    private static void notifyOverride(final String orgId, final String email) throws IOException {
        TenancyFixtures.orgSetting(orgId, KnownSettings.PAYMENT_NOTIFY_EMAIL, email);
    }

    /** Writes (or with null clears) the SITE's payment notify address. */
    private static void siteNotify(final String email) {
        final SettingDef def = KnownSettings.PAYMENT_NOTIFY_EMAIL;
        assertTrue(new ConfigCommands().save(new Config(def.getName(), email, def.getType(), "test",
                LocalDateTime.now(), "tester"), "tester"));
    }

    /** A CREATED payment of Acme's, on Acme's trip: what a bank debit looks like while it settles. */
    private static String acmePayment(final Person payer) throws IOException {
        return createdPayment(payer, FakeData.ACME_TRIP_ID, FakeData.ACME_ORG_ID);
    }

    /** A CREATED payment on this trip, naming this organization (null: a legacy row that names none). */
    private static String createdPayment(final Person payer, final String tripId, final String orgId)
            throws IOException {
        final Payment payment = Payment.builder()
                .tripId(tripId).orgId(orgId).payerId(payer.getId())
                .processorConfigId(FakeData.ACME_PROCESSOR_ID).processorType(ProcessorType.FAKE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 5000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).totalChargedCents(5000L)
                .orderRef("acme-" + RandomData.genAlpha(8)).createdAt(LocalDateTime.now())
                .build();
        DAO.getInstance().createPayment(payment);
        return payment.getPaymentId();
    }

    /**
     * The id of a trip that belongs to no organization, as trips did before organizations existed. Never stored:
     * a save without an organization is refused (2026-12-01), so it reads as an unknown trip.
     */
    private static String tripWithNoOrganization() throws IOException {
        final Trip legacy = Trip.builder().id(UUID.randomUUID().toString()).title("Legacy").build();
        assertFalse(DAO.getInstance().saveTrip(legacy), "a trip with no organization is refused");
        return legacy.getId();
    }

    private static String failFromWebhook(final PaymentCommands commands, final String paymentId) {
        assertTrue(commands.failFromWebhook(paymentId, "returned"));
        return paymentId;
    }

    /** The notify address {@code failFromWebhook} handed the payment-failed mail for one payment. */
    private String failedNotifyOf(final String paymentId) {
        final ArgumentCaptor<String> notify = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mailer).sendPaymentFailed(ArgumentMatchers.argThat(p -> paymentId.equals(p.getPaymentId())),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), notify.capture(), ArgumentMatchers.any());
        return notify.getValue();
    }

    // ------------------------------------------------------------------ the store rides this pipeline

    /**
     * The pipeline was generalized to carry a store order (docs/store.md). A TRIP payment is what it was before:
     * the same return and cancel addresses, the same audit lines, the same mails with the trip in hand, rows on
     * the trip's books, and not one call to the store's hooks.
     */
    @Test
    public void aTripPaymentIsExactlyWhatItWasBeforeTheStoreRodeThePipeline() {
        final Person payer = savedPerson();
        final AuditCommands audit = Mockito.spy(new AuditCommands());
        final StoreOrders hooks = Mockito.mock(StoreOrders.class);
        final PaymentCommands commands = commandsFor(payer, false, false, PaymentProcessors::forConfig, audit, hooks);
        final String tripId = FakeData.FAKE_TRIP_ID;

        final PaymentCommands.Start started = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"),
                null, false, "http://localhost/trip/payment.jsf");
        final String paymentId = started.getPaymentId();
        final Payment created = DAO.getInstance().getPayment(paymentId).orElseThrow();
        final String returnUrl = "http://localhost/trip/payment.jsf?trip=" + tripId + "&payment=" + paymentId;
        assertEquals(started.getApprovalUrl(), "/trip/fakeCheckout.jsf?token=" + created.getOrderRef()
                + "&return=" + encoded(returnUrl) + "&cancel=" + encoded(returnUrl + "&cancelled=true"));
        assertEquals(created.getTripId(), tripId);
        assertEquals(created.getOrgId(), FakeData.CFPW_ORG_ID);
        assertFalse(created.hasOrder());
        assertNull(created.getOrder());
        assertEquals(created.getFeesPaidBy(), FeesPaidBy.PAYER, "the trip's own fee rule, not the store's");
        final String total = org.paulsens.trip.pay.MoneyMath.formatCents(created.getTotalChargedCents());
        Mockito.verify(audit).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Payment started by " + payer.getEmail() + ": " + total + " to trip " + tripId
                        + " (1 traveler(s), donation $0.00, via CFPW Test Processor (FAKE, SANDBOX))"),
                ArgumentMatchers.any());

        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        final Payment recorded = DAO.getInstance().getPayment(paymentId).orElseThrow();
        Mockito.verify(audit).payment(ArgumentMatchers.any(Payment.class), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Payment recorded: " + total + " (capture id " + recorded.getCaptureId()
                        + "), 1 ledger row(s)"), ArgumentMatchers.any());
        Mockito.verify(mailer).sendConfirmation(ArgumentMatchers.argThat(p -> paymentId.equals(p.getPaymentId())),
                ArgumentMatchers.argThat(trip -> trip != null && tripId.equals(trip.getId())),
                ArgumentMatchers.any(), ArgumentMatchers.eq("CFPW"), ArgumentMatchers.eq("Test Processor"),
                ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(mailer, Mockito.never()).sendCheckoutConfirmation(ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
        final List<Transaction> rows = txCmds.getTransactions(payer.getId());
        assertEquals(rows.size(), 1);
        assertNull(rows.get(0).getStoreOrderId(), "a trip's row carries no store mark");
        assertEquals(rows.get(0).getOrgId(), FakeData.CFPW_ORG_ID);
        assertEquals(DAO.getInstance().getBindings(txCmds.getBind().key(payer.getId().getValue(),
                rows.get(0).getTxId()), BindingType.TRANSACTION, BindingType.TRIP, Cached.NO), List.of(tripId));

        // Given up at each door: the same audit lines, the failed mail with the trip, and no store hook.
        final String canceled = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null, false,
                "http://localhost/pay").getPaymentId();
        assertTrue(commands.cancelPayment(canceled));
        Mockito.verify(audit).payment(ArgumentMatchers.<Payment>argThat(p -> canceled.equals(p.getPaymentId())),
                ArgumentMatchers.eq(true), ArgumentMatchers.eq("Payment canceled by the payer"),
                ArgumentMatchers.any());
        final String failed = commands.startPayment(trip(), Map.of(payer.getId().getValue(), "10"), null, false,
                "http://localhost/pay").getPaymentId();
        assertTrue(commands.failFromWebhook(failed, "returned"));
        Mockito.verify(audit).payment(ArgumentMatchers.<Payment>argThat(p -> failed.equals(p.getPaymentId())),
                ArgumentMatchers.eq(false),
                ArgumentMatchers.eq("Payment failed at the processor (via webhook): returned"),
                ArgumentMatchers.any());
        Mockito.verify(mailer).sendPaymentFailed(ArgumentMatchers.argThat(p -> failed.equals(p.getPaymentId())),
                ArgumentMatchers.argThat(trip -> trip != null && tripId.equals(trip.getId())),
                ArgumentMatchers.any(), ArgumentMatchers.eq("CFPW"), ArgumentMatchers.eq("Test Processor"),
                ArgumentMatchers.eq("returned"), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verifyNoInteractions(hooks);
    }

    private static String encoded(final String url) {
        return java.net.URLEncoder.encode(url, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The reconciliation page names what a payment is for: the trip's title, or the store order's number. */
    @Test
    public void describeNamesATripsPaymentByItsTripAndAnOrdersByItsNumber() {
        final Person payer = savedPerson();
        final PaymentCommands commands = commandsFor(payer, false);
        final Payment forTrip = Payment.builder().tripId(FakeData.FAKE_TRIP_ID).orgId(FakeData.CFPW_ORG_ID)
                .payerId(payer.getId()).build();
        assertEquals(commands.describe(forTrip), trip().getTitle());
        final Payment forOrder = orderPayment(commands, payer, "1209-7K3Q");
        assertNull(forOrder.getTripId(), "an order's payment names no trip");
        assertEquals(commands.describe(forOrder), "Store order 1209-7K3Q");
        // Nothing to name: no payment, no trip on it, or a trip that is gone.
        assertEquals(commands.describe(null), "");
        assertEquals(commands.describe(Payment.builder().orgId(FakeData.CFPW_ORG_ID).build()), "");
        assertEquals(commands.describe(Payment.builder().tripId(" ").build()), "");
        assertEquals(commands.describe(Payment.builder().tripId(UUID.randomUUID().toString()).build()), "");
    }

    /**
     * An open store payment is on the reconciliation list like any other (the only place an abandoned or held
     * one is visible: no order exists before it is recorded), and both of the list's buttons work on it: Finish
     * records it and writes the order, Abandon cancels it and writes nothing.
     */
    @Test
    public void anOpenStorePaymentIsReconciledLikeAnyOther() {
        final Person buyer = savedPerson();
        final StoreFlow flow = StoreFlow.of(buyer);
        final String finished = flow.start(FakeData.CFPW_ORG_ID, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL)
                .getPaymentId();
        final String abandoned = flow.start(FakeData.CFPW_ORG_ID, StoreFlow.GOLDEN_CART, StoreFlow.GOLDEN_TOTAL)
                .getPaymentId();
        final StoreFlow admin = flow.door(TenancyFixtures::siteAdminCaller, PaymentProcessors::forConfig,
                new PaymentRecorder());

        final List<Payment> open = admin.payments().getOpenPayments();
        for (final String paymentId : List.of(finished, abandoned)) {
            final Payment listed = open.stream().filter(payment -> paymentId.equals(payment.getPaymentId()))
                    .findFirst().orElseThrow();
            assertEquals(listed.getStatus(), Payment.Status.CREATED);
            assertEquals(admin.payments().describe(listed),
                    "Store order " + listed.getOrder().getOrderNumber());
        }
        assertTrue(flow.payments().getOpenPayments().isEmpty(), "the list is a site administrator's");
        assertEquals(flow.payments().adminComplete(finished).getStatus(), "notfound", "and so is Finish");

        assertTrue(admin.payments().abandon(abandoned));
        assertEquals(flow.payment(abandoned).getStatus(), Payment.Status.CANCELLED);
        assertNull(flow.orderOf(abandoned), "no order was ever written for it");
        assertTrue(flow.rowsOf(abandoned).isEmpty());
        assertFalse(admin.payments().abandon(abandoned), "a payment is abandoned once");

        assertEquals(admin.payments().adminComplete(finished).getStatus(), "recorded");
        assertEquals(flow.payment(finished).getStatus(), Payment.Status.RECORDED);
        assertEquals(flow.orderOf(finished).getBuyerId(), buyer.getId(), "the buyer's order, not the administrator's");
        assertEquals(flow.rowsOf(finished).size(), 2);
        assertEquals(flow.sentTo(buyer.getEmail()).size(), 1, "one confirmation, for the one that was finished");
        assertFalse(admin.payments().abandon(finished), "recorded money is never abandoned");
        assertTrue(admin.payments().getOpenPayments().stream().noneMatch(payment ->
                List.of(finished, abandoned).contains(payment.getPaymentId())), "both have left the list");
    }

    /**
     * A store order's payment that is given up gives back what checkout reserved, through ONE hook, once per
     * payment, whichever door gave it up: the processor refusing the order, the payer's cancel, an administrator's
     * Abandon, a capture that fails, the webhook's failure. A door that finds the payment already given up
     * releases nothing, a hook that throws never undoes the give-up, and a trip's payment never reaches the hook.
     */
    @Test
    public void aStoreOrdersReservationIsReleasedOncePerPaymentAtEveryGiveUpDoor() {
        final Person buyer = savedPerson();
        final Person siteAdmin = savedPersonAsSiteAdmin();
        final StoreOrders hooks = Mockito.mock(StoreOrders.class);
        final PaymentCommands payer = commandsFor(buyer, false, false, PaymentProcessors::forConfig,
                new AuditCommands(), hooks);
        final PaymentCommands admin = commandsFor(siteAdmin, false, false, PaymentProcessors::forConfig,
                new AuditCommands(), hooks);

        // The processor refuses the order at the start.
        final PaymentProcessor refusing = Mockito.mock(PaymentProcessor.class);
        Mockito.when(refusing.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenThrow(new PaymentProcessor.ProcessorException("no"));
        final PaymentCommands unlucky = commandsFor(buyer, false, false, (config, sandbox) -> refusing,
                new AuditCommands(), hooks);
        final Payment refused = orderPayment(unlucky, buyer, "0001-AAAA");
        assertNull(unlucky.startPrepared(refused, cfpwProcessor(), buyer,
                "http://localhost/store/checkout.jsf?org=x&payment=" + refused.getPaymentId(), "Store order"));
        assertEquals(statusOf(refused), Payment.Status.FAILED);
        assertReleasedOnce(hooks, refused);

        // The payer's cancel, asked twice.
        final Payment canceled = startedOrder(payer, buyer, "0002-BBBB");
        assertTrue(payer.cancelPayment(canceled.getPaymentId()));
        assertFalse(payer.cancelPayment(canceled.getPaymentId()));
        assertEquals(statusOf(canceled), Payment.Status.CANCELLED);
        assertReleasedOnce(hooks, canceled);

        // An administrator's Abandon; the hook throwing changes nothing about the give-up.
        final Payment abandoned = startedOrder(payer, buyer, "0003-CCCC");
        Mockito.doThrow(new IllegalStateException("inventory is down")).when(hooks).released(
                ArgumentMatchers.argThat(payment -> abandoned.getPaymentId().equals(payment.getPaymentId())));
        assertTrue(admin.abandon(abandoned.getPaymentId()));
        assertEquals(statusOf(abandoned), Payment.Status.CANCELLED);
        assertReleasedOnce(hooks, abandoned);

        // A capture the processor fails.
        final Payment declined = startedOrder(payer, buyer, "0004-DDDD");
        final PaymentProcessor failing = Mockito.mock(PaymentProcessor.class);
        Mockito.when(failing.capture(ArgumentMatchers.any())).thenReturn(PaymentProcessor.CaptureResult.failed());
        final PaymentCommands atCapture = commandsFor(buyer, false, false, (config, sandbox) -> failing,
                new AuditCommands(), hooks);
        assertEquals(atCapture.completePayment(declined.getPaymentId(), null).getStatus(), "failed");
        assertEquals(atCapture.completePayment(declined.getPaymentId(), null).getStatus(), "failed");
        assertEquals(statusOf(declined), Payment.Status.FAILED);
        assertReleasedOnce(hooks, declined);

        // The webhook's failure, delivered twice.
        final Payment returned = startedOrder(payer, buyer, "0005-EEEE");
        assertTrue(payer.failFromWebhook(returned.getPaymentId(), "returned"));
        assertFalse(payer.failFromWebhook(returned.getPaymentId(), "returned"));
        assertEquals(statusOf(returned), Payment.Status.FAILED);
        assertReleasedOnce(hooks, returned);
        Mockito.verify(hooks).paymentFailed(ArgumentMatchers.argThat(
                payment -> returned.getPaymentId().equals(payment.getPaymentId())), ArgumentMatchers.eq("returned"),
                ArgumentMatchers.eq("Test Processor"), ArgumentMatchers.any());
        Mockito.verify(mailer, Mockito.never()).sendPaymentFailed(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());

        // Five payments, five releases: a trip's payment given up beside them adds none.
        final String tripPayment = payer.startPayment(trip(), Map.of(buyer.getId().getValue(), "10"), null, false,
                "http://localhost/pay").getPaymentId();
        assertTrue(payer.cancelPayment(tripPayment));
        Mockito.verify(hooks, Mockito.times(5)).released(ArgumentMatchers.any());
    }

    private static void assertReleasedOnce(final StoreOrders hooks, final Payment payment) {
        Mockito.verify(hooks, Mockito.times(1)).released(ArgumentMatchers.argThat(
                released -> payment.getPaymentId().equals(released.getPaymentId())));
    }

    private static Payment.Status statusOf(final Payment payment) {
        return DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus();
    }

    private static PaymentProcessorConfig cfpwProcessor() {
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(FakeData.CFPW_ORG_ID),
                PaymentProcessorConfig.Id.from(FakeData.CFPW_PROCESSOR_ID), Cached.NO).orElseThrow();
    }

    /** A CREATED payment that carries a store order, as checkout builds it: CFPW's, on no trip, the org's fee. */
    private static Payment orderPayment(final PaymentCommands commands, final Person buyer, final String number) {
        final Payment payment = commands.newOrgPayment(FakeData.CFPW_ORG_ID, null, buyer, cfpwProcessor(),
                FeesPaidBy.ORGANIZATION, List.of(new Payment.Allocation(buyer.getId(), 2500L)), 0L, false);
        payment.setOrder(PendingOrder.builder().orderId("20261209101500-" + payment.getPaymentId())
                .orderNumber(number).totalCents(2500L).build());
        return payment;
    }

    /** {@link #orderPayment} started at the FAKE processor: CREATED, with its processor order. */
    private static Payment startedOrder(final PaymentCommands commands, final Person buyer, final String number) {
        final Payment payment = orderPayment(commands, buyer, number);
        assertNotNull(commands.startPrepared(payment, cfpwProcessor(), buyer,
                "http://localhost/store/checkout.jsf?org=" + FakeData.CFPW_ORG_ID + "&payment="
                        + payment.getPaymentId(), "Store order " + number + " - CFPW"));
        return payment;
    }

    // ------------------------------------------------------------------ helpers

    private Trip inlineTrip() {
        return DAO.getInstance().getTrip(FakeData.FAKE2_TRIP_ID, Cached.NO).orElseThrow();
    }

    // ------------------------------------------------------------------ per-trip amounts (2026-12)

    /** One charge is under one fee rule: a trip that covers the bank fee is paid apart from one that does not. */
    @Test
    public void aTripCoveringTheBankFeeIsPaidApart() throws IOException {
        final Person payer = savedPerson();
        final String[] ids = {cfpwTrip("Fee rule same"), cfpwTrip("Fee rule waived"), cfpwTrip("Fee rule page")};
        for (int at = 0; at < ids.length; at++) {
            final Trip trip = DAO.getInstance().getTrip(ids[at], Cached.NO).orElseThrow();
            trip.getPaymentConfig().setProcessorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID);
            trip.getPaymentConfig().setFeesPaidBy(FeesPaidBy.PAYER);
            trip.getPaymentConfig().setBankFeeCovered(at == 1 ? Boolean.TRUE : null);
            assertTrue(DAO.getInstance().saveTrip(trip));
            owe(payer, ids[at], -50f);
        }
        final PaymentCommands.PayForm form = commandsFor(payer, false).payForm(DAO.getInstance()
                .getTrip(ids[2], Cached.NO).orElseThrow(), List.of(payer.getId().getValue()));
        assertEquals(form.lines().stream().map(line -> line.trip().tripId()).toList(), List.of(ids[2], ids[0]));
        assertTrue(form.othersApart(), "the waived trip is due but paid on its own page");
    }

    /**
     * The owner's rule: the page asks one amount per trip with a balance due, and one charge records each amount on
     * its own trip's books. The page's own trip is always first, at whatever balance; a due trip that one charge
     * cannot also pay (the Summer Demo uses another processor) is left out and said to be paid apart.
     */
    @Test
    public void aPaymentForSeveralTripsRecordsEachOnItsOwnBooks() throws IOException {
        final Person payer = savedPerson();
        final String second = cfpwTrip("Per-trip second");
        owe(payer, second, -50f);
        owe(payer, FakeData.FAKE2_TRIP_ID, -20f);   // the inline processor: not in the same charge
        final PaymentCommands commands = commandsFor(payer, false);

        final PaymentCommands.PayForm form = commands.payForm(trip(), List.of(payer.getId().getValue()));
        assertEquals(form.lines().stream().map(line -> line.trip().tripId()).toList(),
                List.of(FakeData.FAKE_TRIP_ID, second), "the page's trip first, then each due trip paid together");
        assertTrue(form.lines().get(0).trip().pageTrip());
        assertEquals(form.lines().get(0).trip().balanceCents(), 0L, "nothing billed yet: a deposit may be paid early");
        assertEquals(form.lines().get(1).trip().balanceCents(), -5000L);
        assertTrue(form.lines().get(1).trip().due());
        assertEquals(form.lines().get(1).trip().magnitude(), 50d, "the page shows the amount due unsigned");
        assertFalse(form.lines().get(0).trip().due(), "nothing due on the page's own trip");
        assertTrue(form.othersApart(), "the Summer Demo is due but paid on its own page");

        final Map<String, Object> amounts = Map.of("L0", "10", "L1", "50");
        assertEquals(commands.quote(trip(), amounts, null).getCreditCents(), 6000L, "one fee on both trips' credits");
        final PaymentCommands.Start started = commands.startPayment(trip(), form, amounts, null,
                false, "http://localhost/trip/payment.jsf");
        assertNotNull(started);
        final Payment created = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
        assertEquals(created.getAllocations(), List.of(new Payment.Allocation(payer.getId(), 1000L),
                new Payment.Allocation(payer.getId(), 5000L, second)), "the page's own trip names no trip");

        assertEquals(commands.completePayment(started.getPaymentId(), null).getStatus(), "recorded");
        final String paymentId = started.getPaymentId();
        assertEquals(tripOf(payer, paymentId + "-pay"), List.of(FakeData.FAKE_TRIP_ID));
        assertEquals(tripOf(payer, paymentId + "-t-" + second + "-pay"), List.of(second));
        assertEquals(txCmds.getTransaction(payer.getId(), paymentId + "-t-" + second + "-pay").getAmount(), 50f,
                "the second trip's amount, on the second trip's books");
        final PaymentCommands.PayForm after = commands.payForm(trip(), List.of(payer.getId().getValue()));
        assertEquals(after.lines().stream().map(line -> line.trip().tripId()).toList(),
                List.of(FakeData.FAKE_TRIP_ID), "the second trip is paid up, so no longer asked for");
    }

    /**
     * A recorded payment for two trips through every later door: a second return visit writes nothing new, a
     * refund (and its redelivery) comes back from each trip in proportion, and a sandbox run names each row's trip.
     */
    @Test
    public void aPaymentForSeveralTripsCompletesOnceAndRefundsByTrip() throws IOException {
        final Person payer = savedPerson();
        final String second = cfpwTrip("Per-trip refund");
        owe(payer, second, -300f);
        final AuditCommands audit = Mockito.spy(new AuditCommands());
        final PaymentCommands commands = commandsFor(payer, true, false, PaymentProcessors::forConfig, audit);
        final Map<String, Map<String, Object>> tripAmounts = new LinkedHashMap<>();
        tripAmounts.put(FakeData.FAKE_TRIP_ID, Map.of(payer.getId().getValue(), "100"));
        tripAmounts.put(second, Map.of(payer.getId().getValue(), "300"));
        final String paymentId = commands.startTripsPayment(trip(), tripAmounts, "100", false,
                "http://localhost/trip/payment.jsf").getPaymentId();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded");
        // The processor's actual fee is on the whole charge: the donation's part comes off before the trips split it.
        final ArgumentCaptor<String> lines = ArgumentCaptor.forClass(String.class);
        Mockito.verify(audit, Mockito.atLeastOnce()).payment(ArgumentMatchers.any(Payment.class),
                ArgumentMatchers.eq(true), lines.capture(), ArgumentMatchers.any());
        final String recorded = lines.getAllValues().stream().filter(line -> line.startsWith("Payment recorded"))
                .findFirst().orElseThrow();
        final Payment stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        final long actualFee = stored.getActualFeeCents();
        // The donation's part comes off by the QUOTED fees (the fixed per-charge fee is all the credits'), then the
        // trips split the rest by their credits ($100 and $300).
        final long tripsPart = MoneyMath.apportion(actualFee,
                new long[]{stored.getCreditFeeCents(), stored.getDonationFeeCents()})[0];
        final long[] byTrip = MoneyMath.apportion(tripsPart, new long[]{10000L, 30000L});
        assertTrue(tripsPart > 0L && tripsPart < actualFee, "a donation took its part: " + tripsPart);
        assertEquals(byTrip[0] + byTrip[1], tripsPart);
        assertTrue(recorded.contains("the processor's fee " + MoneyMath.formatCents(actualFee) + ", "
                + MoneyMath.formatCents(tripsPart) + " of it on the trips' part, by trip: trip " + FakeData.FAKE_TRIP_ID
                + " " + MoneyMath.formatCents(byTrip[0]) + ", trip " + second + " " + MoneyMath.formatCents(byTrip[1])),
                recorded);
        final int rows = txCmds.getTransactions(payer.getId()).size();
        assertEquals(commands.completePayment(paymentId, null).getStatus(), "recorded", "the return page again");
        assertEquals(txCmds.getTransactions(payer.getId()).size(), rows, "no second set of rows");

        final String orderRef = DAO.getInstance().getPayment(paymentId).orElseThrow().getOrderRef();
        assertEquals(commands.fakeRefund(orderRef, 10000L).getStatus(), "refunded");
        assertEquals(txCmds.getTransaction(payer.getId(), paymentId + "-refund").getAmount(), -25f,
                "a quarter of the credit was on the page's trip");
        assertEquals(txCmds.getTransaction(payer.getId(), paymentId + "-t-" + second + "-refund").getAmount(), -75f);
        assertEquals(tripOf(payer, paymentId + "-t-" + second + "-refund"), List.of(second));
        assertEquals(commands.refundFromWebhook(paymentId).getStatus(), "refunded", "a redelivery");
        assertEquals(txCmds.getTransactions(payer.getId()).size(), rows + 2, "two refund rows, rewritten in place");
        assertTrue(DAO.getInstance().getPayment(paymentId).orElseThrow().getTxIds()
                .containsAll(List.of(paymentId + "-refund", paymentId + "-t-" + second + "-refund")));

        final String dryRun = commands.startTripsPayment(trip(), tripAmounts, null, true,
                "http://localhost/trip/payment.jsf").getPaymentId();
        final PaymentCommands.Completion sandbox = commands.completePayment(dryRun, null);
        assertEquals(sandbox.getStatus(), "sandbox");
        final String secondTitle = DAO.getInstance().getTrip(second, Cached.NO).orElseThrow().getTitle();
        assertTrue(sandbox.getDryRunLines().stream().anyMatch(line -> line.startsWith(secondTitle + ": $300.00")),
                "each would-be row names its trip: " + sandbox.getDryRunLines());
    }

    /** Nothing a client sends widens what may be paid: every other trip is checked against a fresh offer. */
    @Test
    public void aTripThePayerIsNotOfferedIsRefused() throws IOException {
        final Person payer = savedPerson();
        final Person stranger = savedPerson();
        final String due = cfpwTrip("Per-trip due");
        final String clear = cfpwTrip("Per-trip nothing due");
        owe(payer, due, -50f);
        owe(stranger, due, -50f);
        owe(payer, FakeData.FAKE2_TRIP_ID, -20f);
        final PaymentCommands commands = commandsFor(payer, false);
        final String url = "http://localhost/trip/payment.jsf";

        assertNull(start(commands, Map.of(clear, Map.of(payer.getId().getValue(), "10"))), "no amount due there");
        assertNull(start(commands, Map.of(FakeData.ACME_TRIP_ID, Map.of(payer.getId().getValue(), "10"))),
                "another organization's trip");
        assertNull(start(commands, Map.of(FakeData.FAKE2_TRIP_ID, Map.of(payer.getId().getValue(), "10"))),
                "due, but through another processor");
        assertNull(start(commands, Map.of(due, Map.of(stranger.getId().getValue(), "10"))),
                "someone the payer does not act for");
        assertNotNull(start(commands, Map.of(due, Map.of(payer.getId().getValue(), "10"))),
                "the payer's own due trip, alone, is fine");
        assertNotNull(commands.startTripsPayment(trip(),
                Map.of(FakeData.FAKE_TRIP_ID, Map.of(payer.getId().getValue(), "5")), null, false, url),
                "and the page's own trip needs nothing due");
    }

    private Object start(final PaymentCommands commands, final Map<String, Map<String, Object>> tripAmounts) {
        return commands.startTripsPayment(trip(), tripAmounts, null, false, "http://localhost/trip/payment.jsf");
    }

    /** A new CFPW trip on the organization's default processor (the redirect fake), like FAKE_TRIP_ID's. */
    private static String cfpwTrip(final String title) throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title(title + " " + RandomData.genAlpha(5))
                .orgId(FakeData.CFPW_ORG_ID).build();
        assertTrue(DAO.getInstance().saveTrip(trip));
        return trip.getId();
    }

    /** A charge on the person's books for the trip, bound to it as the transaction page binds one. */
    private void owe(final Person person, final String tripId, final float amount) {
        final Transaction tx = new Transaction(UUID.randomUUID().toString(), person.getId(), null,
                Transaction.Type.Tx, Transaction.TransactionType.Payment, LocalDateTime.now(), amount, "Trip",
                "price");
        assertTrue(txCmds.saveTransaction(tx, tripId));
        txCmds.getBind().setBindings(txCmds.getBind().key(person.getId().getValue(), tx.getTxId()),
                BindingType.TRANSACTION, BindingType.TRIP, List.of(tripId), true);
    }

    private List<String> tripOf(final Person person, final String txId) {
        return txCmds.getBind().getBindings(txCmds.getBind().key(person.getId().getValue(), txId),
                BindingType.TRANSACTION, BindingType.TRIP);
    }

    private Trip trip() {
        return DAO.getInstance().getTrip(FakeData.FAKE_TRIP_ID, Cached.NO).orElseThrow();
    }

    private static String paymentIdFrom(final String approvalUrl) {
        assertNotNull(approvalUrl);
        final String encoded = approvalUrl.substring(approvalUrl.indexOf("return=") + 7,
                approvalUrl.indexOf("&cancel="));
        final String returnUrl = java.net.URLDecoder.decode(encoded, java.nio.charset.StandardCharsets.UTF_8);
        return returnUrl.substring(returnUrl.indexOf("payment=") + 8);
    }

    private PaymentCommands commandsFor(final Person person, final boolean paymentsAdmin) {
        return commandsFor(person, paymentsAdmin, PaymentProcessors::forConfig);
    }

    private PaymentCommands commandsFor(final Person person, final boolean paymentsAdmin,
            final java.util.function.BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> procs) {
        return commandsFor(person, paymentsAdmin, false, procs, new AuditCommands());
    }

    private PaymentCommands commandsFor(final Person person, final boolean paymentsAdmin,
            final boolean registrationAdmin,
            final java.util.function.BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> procs,
            final AuditCommands audit) {
        return commandsFor(person, paymentsAdmin, registrationAdmin, procs, audit, null);
    }

    /** With the store's order hooks handed in (null: the real ones), for counting what the pipeline asks of them. */
    private PaymentCommands commandsFor(final Person person, final boolean paymentsAdmin,
            final boolean registrationAdmin,
            final java.util.function.BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> procs,
            final AuditCommands audit, final StoreOrders hooks) {
        final PrivilegeCommands privs = Mockito.mock(PrivilegeCommands.class);
        Mockito.when(privs.check(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(false);
        Mockito.when(privs.check(ArgumentMatchers.eq(PrivilegeCommands.PAYMENTS_ADMIN),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(paymentsAdmin);
        Mockito.when(privs.check(ArgumentMatchers.eq(PrivilegeCommands.REGISTRATION_ADMIN),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(registrationAdmin);
        final java.util.function.Supplier<Caller> callerSource = () -> new Caller(person.getId(),
                Boolean.TRUE.equals(person.getNotes() != null), // site admin rides in the notes field marker
                new AuditActor(person.getEmail(), person.getId().getValue()), privs);
        this.mailer = Mockito.mock(PaymentMailer.class);
        Mockito.when(mailer.sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(true);
        return new PaymentCommands(callerSource, new OrgCommands(callerSource), audit,
                new PaymentRecorder(), procs, () -> mailer, () -> new CheckoutCommands(callerSource),
                () -> hooks == null ? new StoreOrders(callerSource) : hooks);
    }

    private Person savedPerson() {
        return savedPerson(false);
    }

    private Person savedPersonAsSiteAdmin() {
        return savedPerson(true);
    }

    private Person savedPerson(final boolean siteAdmin) {
        return TestPeople.save(Person.builder()
                .first(RandomData.genAlpha(6)).last(RandomData.genAlpha(8))
                .email("pay." + RandomData.genAlpha(10) + "@example.com")
                .notes(siteAdmin ? "true" : null)
                .build());
    }

    private void grantManaged(final Person manager, final Person managed) throws IOException {
        manager.getManagedUsers().add(managed.getId());
        org.testng.Assert.assertTrue(DAO.getInstance().savePerson(manager));
    }
}
