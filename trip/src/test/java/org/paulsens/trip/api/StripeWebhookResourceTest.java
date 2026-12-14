package org.paulsens.trip.api;

import com.stripe.net.Webhook;
import jakarta.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.AuditCommands;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.OrgCommands;
import org.paulsens.trip.action.PaymentCommands;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.PaymentDAO;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.Captures;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.security.ProcessorSecrets;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The webhook door: real {@code Stripe-Signature} headers over real payloads against the in-memory secret
 * store, a real {@code PaymentCommands} over the in-memory payment table, and a stubbed processor standing in
 * for Stripe's verification read. Only the mailer is mocked, because the race this closes is a double mail.
 */
public class StripeWebhookResourceTest extends ResourceTestSupport {
    private static final String LIVE_SECRET = "whsec_live_test_value_1";
    private static final String TEST_SECRET = "whsec_test_test_value_2";

    private StripeWebhookResource resource;
    private PaymentProcessor stripe;
    private PaymentMailer mailer;
    private PaymentProcessorConfig config;
    /** How many times {@link #refundBetweenReadAndWrite} has rewritten each payment's row. */
    private final Map<String, Integer> rewrites = new ConcurrentHashMap<>();

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void wire() throws IOException {
        config = PaymentProcessorConfig.builder()
                .orgId(Organization.Id.from(FakeData.CFPW_ORG_ID))
                .label("CFPW Stripe").type(ProcessorType.STRIPE)
                .mode(PaymentProcessorConfig.ProcessorMode.LIVE).enabled(true)
                .publicConfig(Map.of("clientId", "pk_live_1"))
                .sandboxPublicConfig(Map.of("clientId", "pk_test_1"))
                .createdBy(Person.Id.from(FakeData.ADMIN_PERSON_ID)).created(LocalDateTime.now())
                .build();
        Assert.assertTrue(DAO.getInstance().savePaymentProcessorConfig(config));
        Assert.assertTrue(ProcessorSecrets.getInstance().put(config.getId().getValue(), Map.of(
                KeySet.LIVE.webhookField(), LIVE_SECRET, KeySet.TEST.webhookField(), TEST_SECRET)));

        stripe = Mockito.mock(PaymentProcessor.class);
        mailer = Mockito.mock(PaymentMailer.class);
        Mockito.when(mailer.sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(true);
        Mockito.when(mailer.sendPaymentFailed(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(true);
        final java.util.function.Supplier<Caller> system = () -> Caller.forActor(AuditActor.system());
        bind(PaymentCommands.class, new PaymentCommands(system, new OrgCommands(system), new AuditCommands(),
                new PaymentRecorder(), (cfg, sandbox) -> stripe, () -> mailer));
        resource = resource(new StripeWebhookResource());
    }

    // ------------------------------------------------------------------ the gate

    @Test
    public void aBadOrMissingSignatureIs400AndReadsNothing() throws IOException {
        final Payment payment = created("pi_sig", false);
        final String body = succeeded(payment, "pi_sig");
        assertError(post(configId(), null, body), 400, ApiErrors.BAD_REQUEST);
        assertError(post(configId(), "t=1,v1=deadbeef", body), 400, ApiErrors.BAD_REQUEST);
        assertError(post(configId(), sign(body, "whsec_someone_elses"), body), 400, ApiErrors.BAD_REQUEST);
        assertError(post("no-such-config", sign(body, LIVE_SECRET), body), 400, ApiErrors.BAD_REQUEST);
        final long stale = (System.currentTimeMillis() / 1000) - 3600;
        assertError(post(configId(), sign(body, LIVE_SECRET, stale), body), 400, ApiErrors.BAD_REQUEST);
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED, "nothing moved");
        Mockito.verifyNoInteractions(stripe);
    }

    @Test
    public void anOversizeBodyIs413() throws IOException {
        final byte[] big = new byte[(int) StripeWebhookResource.MAX_BYTES + 1];
        assertError(resource.receive(configId(), "t=1,v1=x", (long) big.length, new ByteArrayInputStream(big)),
                413, ApiErrors.PAYLOAD_TOO_LARGE);
        assertError(resource.receive(configId(), "t=1,v1=x", null, new ByteArrayInputStream(big)),
                413, ApiErrors.PAYLOAD_TOO_LARGE);
    }

    // ------------------------------------------------------------------ events that are not ours

    @Test
    public void unrelatedUnknownAndMismatchedEventsAre200Ignored() throws IOException {
        final Payment payment = created("pi_m", false);
        final String other = event("charge.succeeded", "{\"id\":\"ch_1\",\"object\":\"charge\"}", true);
        Assert.assertEquals(entity(post(configId(), sign(other, LIVE_SECRET), other)).get("ignored"),
                "not a payment_intent event");

        final String noMeta = event(StripeWebhookResource.SUCCEEDED, intent("pi_x", "succeeded", null, null, null),
                true);
        Assert.assertTrue(((String) entity(post(configId(), sign(noMeta, LIVE_SECRET), noMeta)).get("ignored"))
                .contains("no payment matches"), "stripe trigger shapes have no metadata and an unknown intent");

        final String unknown = event(StripeWebhookResource.SUCCEEDED,
                intent("pi_x", "succeeded", "no-such-payment", null, null), true);
        Assert.assertTrue(((String) entity(post(configId(), sign(unknown, LIVE_SECRET), unknown)).get("ignored"))
                .contains("no payment matches"));

        // The right payment, the wrong intent id: a crossed wire, audited and dropped.
        final String wrongIntent = succeeded(payment, "pi_someone_else");
        Assert.assertTrue(((String) entity(post(configId(), sign(wrongIntent, LIVE_SECRET), wrongIntent))
                .get("ignored")).contains("is not the payment's"));

        // A live payment reported through the TEST endpoint's secret.
        final String testSigned = succeeded(payment, "pi_m");
        Assert.assertTrue(((String) entity(post(configId(), sign(testSigned, TEST_SECRET), testSigned))
                .get("ignored")).contains("test-endpoint event for a payment made with the live keys"));

        // livemode=false on a live config.
        final String notLive = event(StripeWebhookResource.SUCCEEDED,
                intent("pi_m", "succeeded", payment.getPaymentId(), null, null), false);
        Assert.assertTrue(((String) entity(post(configId(), sign(notLive, LIVE_SECRET), notLive)).get("ignored"))
                .contains("livemode"));

        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED);
        Mockito.verifyNoInteractions(stripe);
    }

    @Test
    public void anotherConfigsEventForOurPaymentIsIgnored() throws IOException {
        final Payment payment = created("pi_other", false);
        final PaymentProcessorConfig second = PaymentProcessorConfig.builder()
                .orgId(Organization.Id.from(FakeData.CFPW_ORG_ID)).label("Second").type(ProcessorType.STRIPE)
                .mode(PaymentProcessorConfig.ProcessorMode.LIVE).enabled(true)
                .publicConfig(Map.of("clientId", "pk_live_2")).build();
        Assert.assertTrue(DAO.getInstance().savePaymentProcessorConfig(second));
        ProcessorSecrets.getInstance().put(second.getId().getValue(), Map.of(KeySet.LIVE.webhookField(), "whsec_2"));
        final String body = succeeded(payment, "pi_other");
        Assert.assertTrue(((String) entity(post(second.getId().getValue(), sign(body, "whsec_2"), body))
                .get("ignored")).contains("is not the payment's"));
    }

    // ------------------------------------------------------------------ the real work

    @Test
    public void aSucceededEventRecordsThePaymentOnceAndRedeliveryIsANoOp() throws IOException {
        final Payment payment = created("pi_ok", false);
        Mockito.when(Captures.of(stripe, "pi_ok")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_ok", payment.getTotalChargedCents(),
                OptionalLong.of(175L)));
        final String body = succeeded(payment, "pi_ok");

        final Response first = post(configId(), sign(body, LIVE_SECRET), body);
        assertOk(first);
        Assert.assertEquals(entity(first).get("status"), "recorded");
        final Payment stored = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        Assert.assertEquals(stored.getStatus(), Payment.Status.RECORDED);
        Assert.assertEquals(stored.getCaptureId(), "pi_ok");
        Assert.assertEquals(stored.getActualFeeCents(), Long.valueOf(175L));

        final Response again = post(configId(), sign(body, LIVE_SECRET), body);
        assertOk(again);
        Assert.assertEquals(entity(again).get("status"), "recorded");
        Mockito.verify(mailer, Mockito.times(1)).sendConfirmation(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any());
        Captures.of(Mockito.verify(stripe, Mockito.times(1)), "pi_ok");
    }

    @Test
    public void aSucceededEventWeCannotVerifyAsksStripeToRetry() throws IOException {
        final Payment payment = created("pi_down", false);
        Mockito.when(Captures.of(stripe, "pi_down")).thenReturn(PaymentProcessor.CaptureResult.pending(null));
        final String body = succeeded(payment, "pi_down");
        final Response response = post(configId(), sign(body, LIVE_SECRET), body);
        Assert.assertEquals(response.getStatus(), 503, "non-2xx = Stripe redelivers");
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED);
    }

    @Test
    public void processingMarksTheRowSettlingWithoutAskingStripe() throws IOException {
        final Payment payment = created("pi_proc", false);
        final String body = event(StripeWebhookResource.PROCESSING,
                intent("pi_proc", "processing", payment.getPaymentId(), null, null), true);
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "processing");
        final Payment stored = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        Assert.assertEquals(stored.getStatus(), Payment.Status.CREATED);
        // The payer verified on Stripe's own page, which never returns to ours: this moves their list along.
        Assert.assertEquals(stored.getWaitingOn(), Payment.WaitingOn.SETTLING);
        Mockito.verifyNoInteractions(stripe);
    }

    @Test
    public void aBankAccountNeverVerifiedFailsWithStripesCode() throws IOException {
        final Payment bank = created("pi_md_fail", false);
        final String failed = event(StripeWebhookResource.FAILED, "{\"id\":\"pi_md_fail\",\"object\":"
                + "\"payment_intent\",\"status\":\"requires_payment_method\",\"amount\":5000,\"currency\":"
                + "\"usd\",\"metadata\":{\"paymentId\":\"" + bank.getPaymentId() + "\"},\"last_payment_error\":"
                + "{\"code\":\"payment_method_microdeposit_verification_timeout\",\"message\":\"Not verified."
                + "\",\"payment_method\":{\"id\":\"pm_1\",\"type\":\"us_bank_account\"}}}", true);
        Assert.assertEquals(entity(post(configId(), sign(failed, LIVE_SECRET), failed)).get("status"), "failed");
        final Payment stored = DAO.getInstance().getPayment(bank.getPaymentId()).orElseThrow();
        Assert.assertEquals(stored.getStatus(), Payment.Status.FAILED);
        Assert.assertEquals(stored.getFailureCode(), "payment_method_microdeposit_verification_timeout");
    }

    @Test
    public void aReturnedBankDebitFailsAndMailsButACardDeclineOnlyAudits() throws IOException {
        final Payment card = created("pi_card", false);
        final String declined = event(StripeWebhookResource.FAILED,
                intent("pi_card", "requires_payment_method", card.getPaymentId(), "card", "Your card was declined."),
                true);
        Assert.assertEquals(entity(post(configId(), sign(declined, LIVE_SECRET), declined)).get("status"),
                "retryable");
        Assert.assertEquals(DAO.getInstance().getPayment(card.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED, "the payer retries in the form");

        final Payment bank = created("pi_bank", false);
        final String returned = event(StripeWebhookResource.FAILED,
                intent("pi_bank", "requires_payment_method", bank.getPaymentId(), "us_bank_account",
                        "The customer's account has insufficient funds."), true);
        // The payment's organization (CFPW) names the notify address; pinned, because any() also matches null.
        final String office = "hook-office@example.org";
        notifyOverride(office);
        try {
            Assert.assertEquals(entity(post(configId(), sign(returned, LIVE_SECRET), returned)).get("status"),
                    "failed");
        } finally {
            notifyOverride(null);
        }
        Assert.assertEquals(DAO.getInstance().getPayment(bank.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.FAILED);
        Mockito.verify(mailer).sendPaymentFailed(ArgumentMatchers.argThat(p -> bank.getPaymentId()
                .equals(p.getPaymentId())), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.eq("Stripe"), ArgumentMatchers.eq("The customer's account has insufficient funds."),
                ArgumentMatchers.eq(office), ArgumentMatchers.any());
        Assert.assertEquals(entity(post(configId(), sign(returned, LIVE_SECRET), returned)).get("status"),
                "unchanged", "redelivery of the failure changes nothing and mails nobody again");
        Mockito.verify(mailer, Mockito.times(1)).sendPaymentFailed(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    public void aCanceledIntentCancelsACreatedPayment() throws IOException {
        final Payment payment = created("pi_c", false);
        final String body = event(StripeWebhookResource.CANCELED,
                intent("pi_c", "canceled", payment.getPaymentId(), null, null), true);
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "cancelled");
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CANCELLED);
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "unchanged");
    }

    /**
     * A start refused because the intent would not present the picked method cancels that intent at Stripe once our
     * row is FAILED (holding the intent, so the event matches it): the cancel event is answered 200 and changes
     * nothing, never a redelivery loop or a mismatch on the trail.
     */
    @Test
    public void theCancelOfAnIntentWhoseStartWasRefusedChangesNothing() throws IOException {
        final Payment payment = created("pi_refused", false);
        payment.setStatus(Payment.Status.FAILED);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        final String body = event(StripeWebhookResource.CANCELED,
                intent("pi_refused", "canceled", payment.getPaymentId(), null, null), true);
        final Response response = post(configId(), sign(body, LIVE_SECRET), body);
        Assert.assertEquals(response.getStatus(), 200);
        Assert.assertEquals(entity(response).get("status"), "unchanged");
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.FAILED);
    }

    @Test
    public void aSandboxPaymentIsFinishedByTheTestEndpointsSecret() throws IOException {
        final Payment payment = created("pi_sb", true);
        Mockito.when(Captures.of(stripe, "pi_sb")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_sb", payment.getTotalChargedCents(),
                OptionalLong.empty()));
        final String body = event(StripeWebhookResource.SUCCEEDED,
                intent("pi_sb", "succeeded", payment.getPaymentId(), null, null), false);
        Assert.assertEquals(entity(post(configId(), sign(body, TEST_SECRET), body)).get("status"), "sandbox");
        Mockito.verifyNoInteractions(mailer);
    }

    /**
     * A traveler's payment made with the TEST keys (started while the config was in Sandbox, which this one has
     * since left) is not a sandbox payment, yet its events come from the test endpoint: they are accepted from there,
     * and refused from the live one. Before payments recorded their key set, such events were dropped.
     */
    @Test
    public void aTravelersTestKeyPaymentIsFinishedByTheTestEndpointOnly() throws IOException {
        final Payment payment = created("pi_tk", false);
        payment.setTestKeys(true);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        Mockito.when(Captures.of(stripe, "pi_tk")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_tk", payment.getTotalChargedCents(),
                OptionalLong.empty()));
        final String body = event(StripeWebhookResource.SUCCEEDED,
                intent("pi_tk", "succeeded", payment.getPaymentId(), null, null), false);
        Assert.assertTrue(((String) entity(post(configId(), sign(body, LIVE_SECRET), body)).get("ignored"))
                .contains("live-endpoint event for a payment made with the test keys"));
        Assert.assertEquals(entity(post(configId(), sign(body, TEST_SECRET), body)).get("status"), "recorded");
        final String liveMode = event(StripeWebhookResource.SUCCEEDED,
                intent("pi_tk", "succeeded", payment.getPaymentId(), null, null), true);
        Assert.assertTrue(((String) entity(post(configId(), sign(liveMode, TEST_SECRET), liveMode)).get("ignored"))
                .contains("livemode"), "a live event can never finish a test-key payment");
    }

    /**
     * Between the key-set migration's apply and its cleanup a SANDBOX-mode config holds the test endpoint's signing
     * secret in BOTH slots, so both verify every event: the event's own livemode then says which endpoint sent it.
     * Without that, every event for a test-key payment would read as live and be dropped with a 200.
     */
    @Test
    public void whileBothSlotsHoldOneSecretTheEventsLivemodeNamesTheEndpoint() throws IOException {
        config.setMode(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        Assert.assertTrue(DAO.getInstance().savePaymentProcessorConfig(config));
        Assert.assertTrue(ProcessorSecrets.getInstance().put(configId(), Map.of(
                KeySet.LIVE.webhookField(), TEST_SECRET, KeySet.TEST.webhookField(), TEST_SECRET)));
        final Payment payment = created("pi_both", false);
        payment.setTestKeys(true);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        Mockito.when(Captures.of(stripe, "pi_both")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_both", payment.getTotalChargedCents(),
                OptionalLong.empty()));

        final String liveMode = event(StripeWebhookResource.SUCCEEDED,
                intent("pi_both", "succeeded", payment.getPaymentId(), null, null), true);
        Assert.assertTrue(((String) entity(post(configId(), sign(liveMode, TEST_SECRET), liveMode)).get("ignored"))
                .contains("live-endpoint event for a payment made with the test keys"), "livemode:true is live");
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED, "the refused event moved nothing");

        final String testMode = event(StripeWebhookResource.SUCCEEDED,
                intent("pi_both", "succeeded", payment.getPaymentId(), null, null), false);
        Assert.assertEquals(entity(post(configId(), sign(testMode, TEST_SECRET), testMode)).get("status"),
                "recorded", "livemode:false is the test endpoint's");
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.RECORDED);
    }

    @Test
    public void anUnhandledIntentEventIsIgnored() throws IOException {
        final Payment payment = created("pi_u", false);
        final String body = event("payment_intent.created",
                intent("pi_u", "requires_payment_method", payment.getPaymentId(), null, null), true);
        Assert.assertTrue(((String) entity(post(configId(), sign(body, LIVE_SECRET), body)).get("ignored"))
                .contains("unhandled"));
    }

    // ------------------------------------------------------------------ refunds

    /**
     * A dashboard refund arrives as {@code charge.refunded} whose object is the CHARGE: the row is found by
     * the charge's metadata (copied from the intent) or, for a refund object with none of ours, by the
     * intent id; the amount is re-read from Stripe, never taken from the event.
     */
    @Test
    public void aRefundEventWritesTheRefundRowFromARereadAmount() throws IOException {
        final Payment payment = recorded("pi_refund");
        Mockito.when(stripe.refundedCents("pi_refund")).thenReturn(OptionalLong.of(1500L));
        final String body = event(StripeWebhookResource.REFUNDED, charge("ch_1", "pi_refund", payment.getPaymentId(),
                99999L), true);
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "refunded");
        final Payment stored = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        Assert.assertTrue(stored.getTxIds().contains(payment.getPaymentId() + "-refund"));
        Assert.assertEquals(new org.paulsens.trip.action.TransactionsCommands()
                .getTransaction(payment.getPayerId(), payment.getPaymentId() + "-refund").getAmount(), -15.0f,
                "Stripe's answer, not the event's 99999");

        // charge.refund.updated carries a Refund object with no metadata of ours: found by the intent id.
        Mockito.when(stripe.refundedCents("pi_refund")).thenReturn(OptionalLong.of(5000L));
        final String updated = event(StripeWebhookResource.REFUND_UPDATED,
                "{\"id\":\"re_1\",\"object\":\"refund\",\"payment_intent\":\"pi_refund\",\"charge\":\"ch_1\"}", true);
        Assert.assertEquals(entity(post(configId(), sign(updated, LIVE_SECRET), updated)).get("status"), "refunded");
        Assert.assertEquals(new org.paulsens.trip.action.TransactionsCommands()
                .getTransaction(payment.getPayerId(), payment.getPaymentId() + "-refund").getAmount(), -50.0f);
    }

    @Test
    public void anUnreadableRefundAsksForRedeliveryAndAnUnmatchedOneIsIgnored() throws IOException {
        final Payment payment = recorded("pi_dark");
        Mockito.when(stripe.refundedCents("pi_dark")).thenReturn(OptionalLong.empty());
        final String body = event(StripeWebhookResource.REFUNDED, charge("ch_2", "pi_dark", payment.getPaymentId(),
                100L), true);
        Assert.assertEquals(post(configId(), sign(body, LIVE_SECRET), body).getStatus(), 503);

        final String stranger = event(StripeWebhookResource.REFUNDED, charge("ch_3", "pi_nobody", null, 100L), true);
        Assert.assertTrue(((String) entity(post(configId(), sign(stranger, LIVE_SECRET), stranger)).get("ignored"))
                .contains("no payment matches"));

        // A refund of a payment never recorded here changes nothing (and is audited inside).
        final Payment open = created("pi_open_refund", false);
        final String early = event(StripeWebhookResource.REFUNDED, charge("ch_4", "pi_open_refund", open.getPaymentId(),
                100L), true);
        Assert.assertEquals(entity(post(configId(), sign(early, LIVE_SECRET), early)).get("status"), "unchanged");
        Mockito.verify(stripe, Mockito.never()).refundedCents("pi_open_refund");
    }

    // ------------------------------------------------------------------ the fee, posted after the charge

    /**
     * With asynchronous capture Stripe posts the fee after the charge succeeded and says so with
     * {@code charge.updated}: a recorded payment that stored no fee gets the fee re-read from Stripe (never the
     * event's), and nothing else moves. A redelivery, or a fee already there, reads nothing.
     */
    @Test
    public void aChargeUpdatedFillsAMissingFeeAndChangesNothingElse() throws IOException {
        final Payment payment = recorded("pi_fee");
        Assert.assertNull(payment.getActualFeeCents(), "the capture stored no fee");
        Mockito.when(stripe.feeCents("pi_fee")).thenReturn(OptionalLong.of(175L));
        final String body = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_fee", "pi_fee", payment.getPaymentId(), "succeeded", "card", "\"txn_1\""), true);
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "fee");
        final Payment stored = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        Assert.assertEquals(stored.getActualFeeCents(), Long.valueOf(175L));
        Assert.assertEquals(stored.getStatus(), Payment.Status.RECORDED, "the status stays");
        Assert.assertEquals(stored.getTxIds(), payment.getTxIds(), "the ledger stays");
        Assert.assertEquals(stored.getCapturedGrossCents(), payment.getCapturedGrossCents());
        Assert.assertEquals(stored.getPaidBy(), payment.getPaidBy(), "what paid stays");

        // A redelivery, and a later fee change at Stripe: the stored fee is left as it is, and Stripe not asked.
        Mockito.when(stripe.feeCents("pi_fee")).thenReturn(OptionalLong.of(999L));
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "unchanged");
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getActualFeeCents(),
                Long.valueOf(175L));
        Mockito.verify(stripe, Mockito.times(1)).feeCents("pi_fee");
        Captures.any(Mockito.verify(stripe, Mockito.never()));
    }

    /** A held payment gets its fee too, and stays held: only an administrator's Finish releases it. */
    @Test
    public void aHeldPaymentGetsItsFeeAndStaysHeld() throws IOException {
        final Payment payment = created("pi_held_fee", false);
        payment.setCaptureId("pi_held_fee");
        payment.setCapturedGrossCents(payment.getTotalChargedCents() - 1L);
        payment.setHeldReason("the processor captured less");
        payment.setStatus(Payment.Status.CAPTURED);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        Mockito.when(stripe.feeCents("pi_held_fee")).thenReturn(OptionalLong.of(174L));
        final String body = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_h", "pi_held_fee", payment.getPaymentId(), "succeeded", "card", "\"txn_2\""), true);
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "fee");
        final Payment stored = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        Assert.assertEquals(stored.getActualFeeCents(), Long.valueOf(174L));
        Assert.assertEquals(stored.getStatus(), Payment.Status.CAPTURED);
        Assert.assertEquals(stored.getHeldReason(), "the processor captured less");
    }

    /**
     * A charge updated before its fee is posted, a payment we do not know, and a payment still open whose charge is
     * not a Link charge (a bank debit settling) are answered 200 and read nothing; a fee Stripe cannot be asked for
     * yet is redelivered.
     */
    @Test
    public void aChargeUpdatedWithNoFeeOrNoPaymentOfOursDoesNothing() throws IOException {
        final Payment payment = recorded("pi_nofee");
        final String unposted = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_n", "pi_nofee", payment.getPaymentId(), "succeeded", "card", "null"), true);
        Assert.assertTrue(((String) entity(post(configId(), sign(unposted, LIVE_SECRET), unposted)).get("ignored"))
                .contains("no balance transaction"));

        final String stranger = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_s", "pi_nobody", null, "succeeded", "card", "\"txn_3\""), true);
        Assert.assertTrue(((String) entity(post(configId(), sign(stranger, LIVE_SECRET), stranger)).get("ignored"))
                .contains("no payment matches"));

        final Payment settling = created("pi_settling_fee", false);
        final String bank = event(StripeWebhookResource.CHARGE_UPDATED, feeCharge("ch_b", "pi_settling_fee",
                settling.getPaymentId(), "pending", "us_bank_account", "\"txn_4\""), true);
        Assert.assertEquals(entity(post(configId(), sign(bank, LIVE_SECRET), bank)).get("status"), "unchanged",
                "a 200, never a redelivery loop while a debit settles");
        Assert.assertEquals(DAO.getInstance().getPayment(settling.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED);
        Mockito.verifyNoInteractions(stripe);

        Mockito.when(stripe.feeCents("pi_nofee")).thenReturn(OptionalLong.empty());
        final String posted = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_n", "pi_nofee", payment.getPaymentId(), "succeeded", "card", "\"txn_5\""), true);
        Assert.assertEquals(post(configId(), sign(posted, LIVE_SECRET), posted).getStatus(), 503,
                "the fee is posted but Stripe could not be read: ask again");
        Assert.assertNull(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getActualFeeCents());
    }

    /**
     * A fee posted while its payment is still being recorded is redelivered, never stored: the record puts the whole
     * row from the copy the capture holds, so a fee written in that moment would be erased. A CAPTURED payment that is
     * not held answers 503 and reads nothing; the redelivery finds the row RECORDED.
     */
    @Test
    public void aFeePostedWhileThePaymentIsBeingRecordedIsRedelivered() throws IOException {
        final Payment recording = created("pi_recording", false);
        recording.setCaptureId("pi_recording");
        recording.setCapturedGrossCents(recording.getTotalChargedCents());
        recording.setStatus(Payment.Status.CAPTURED);
        DAO.getInstance().transitionPayment(recording, Payment.Status.CREATED);
        final String mid = event(StripeWebhookResource.CHARGE_UPDATED, feeCharge("ch_m", "pi_recording",
                recording.getPaymentId(), "succeeded", "card", "\"txn_10\""), true);
        Assert.assertEquals(post(configId(), sign(mid, LIVE_SECRET), mid).getStatus(), 503);
        Mockito.verify(stripe, Mockito.never()).feeCents(ArgumentMatchers.anyString());
        Assert.assertNull(DAO.getInstance().getPayment(recording.getPaymentId()).orElseThrow().getActualFeeCents());
    }

    /**
     * A CREATED payment whose charge succeeded is a capture waiting on its fee (a payer-pays credit follows it): the
     * fee's event completes it through the webhook's door, re-reading the capture, any method (not only Link). While
     * the capture still reads no fee it answers 503, and nothing moves; once the fee is there it is recorded, with the
     * fee stored. A charge that has not succeeded changes nothing.
     */
    @Test
    public void aFeePostedForAPaymentWaitingOnItCompletesIt() throws IOException {
        final Payment waiting = created("pi_waiting", false);
        waiting.setFeesPaidBy(FeesPaidBy.PAYER);
        DAO.getInstance().transitionPayment(waiting, Payment.Status.CREATED);
        Mockito.when(Captures.of(stripe, "pi_waiting")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_waiting", 5000L, OptionalLong.empty(), "card"));
        final String fee = event(StripeWebhookResource.CHARGE_UPDATED, feeCharge("ch_w", "pi_waiting",
                waiting.getPaymentId(), "succeeded", "card", "\"txn_12\""), true);
        Assert.assertEquals(post(configId(), sign(fee, LIVE_SECRET), fee).getStatus(), 503, "no fee read yet");
        Assert.assertEquals(DAO.getInstance().getPayment(waiting.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED, "nothing moved");

        Mockito.when(Captures.of(stripe, "pi_waiting")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_waiting", 5000L, OptionalLong.of(175L), "card"));
        Assert.assertEquals(post(configId(), sign(fee, LIVE_SECRET), fee).getStatus(), 200);
        final Payment recorded = DAO.getInstance().getPayment(waiting.getPaymentId()).orElseThrow();
        Assert.assertEquals(recorded.getStatus(), Payment.Status.RECORDED);
        Assert.assertEquals(recorded.getActualFeeCents(), Long.valueOf(175L));

        final Payment debit = created("pi_debit", false);
        final String processing = event(StripeWebhookResource.CHARGE_UPDATED, feeCharge("ch_d", "pi_debit",
                debit.getPaymentId(), "pending", "us_bank_account", "\"txn_13\""), true);
        Assert.assertEquals(entity(post(configId(), sign(processing, LIVE_SECRET), processing)).get("status"),
                "unchanged");
    }

    /**
     * The fee is written under the same optimistic lock as a refund: a delivery whose row was rewritten between its
     * read and its write (a concurrent refund) reads again and stores the fee, keeping the other writer's change; one
     * that loses every time gives up with a redelivery request; a fee read that throws is redelivered too, and stores
     * nothing.
     */
    @Test
    public void aFeeDeliveryThatLosesTheLockReadsAgainAndOneThatAlwaysLosesIsRedelivered() throws IOException {
        final Payment once = recorded("pi_fee_race");
        Mockito.when(stripe.feeCents("pi_fee_race")).thenAnswer(call -> refundBetweenReadAndWrite(
                once.getPaymentId(), 1, 175L));
        final String raced = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_r", "pi_fee_race", once.getPaymentId(), "succeeded", "card", "\"txn_7\""), true);
        Assert.assertEquals(entity(post(configId(), sign(raced, LIVE_SECRET), raced)).get("status"), "fee");
        final Payment stored = DAO.getInstance().getPayment(once.getPaymentId()).orElseThrow();
        Assert.assertEquals(stored.getActualFeeCents(), Long.valueOf(175L));
        Assert.assertEquals(stored.getRefundedCents(), 1L, "the concurrent writer's change survives");
        Mockito.verify(stripe, Mockito.times(2)).feeCents("pi_fee_race");

        final Payment always = recorded("pi_fee_lost");
        Mockito.when(stripe.feeCents("pi_fee_lost")).thenAnswer(call -> refundBetweenReadAndWrite(
                always.getPaymentId(), Integer.MAX_VALUE, 175L));
        final String lost = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_l2", "pi_fee_lost", always.getPaymentId(), "succeeded", "card", "\"txn_8\""), true);
        Assert.assertEquals(post(configId(), sign(lost, LIVE_SECRET), lost).getStatus(), 503);
        Assert.assertNull(DAO.getInstance().getPayment(always.getPaymentId()).orElseThrow().getActualFeeCents());
        Mockito.verify(stripe, Mockito.times(4)).feeCents("pi_fee_lost");

        final Payment unreadable = recorded("pi_fee_throws");
        Mockito.when(stripe.feeCents("pi_fee_throws")).thenThrow(new IllegalStateException("Stripe is down"));
        final String thrown = event(StripeWebhookResource.CHARGE_UPDATED, feeCharge("ch_t", "pi_fee_throws",
                unreadable.getPaymentId(), "succeeded", "card", "\"txn_9\""), true);
        Assert.assertEquals(post(configId(), sign(thrown, LIVE_SECRET), thrown).getStatus(), 503);
        Assert.assertNull(DAO.getInstance().getPayment(unreadable.getPaymentId()).orElseThrow().getActualFeeCents());
    }

    /**
     * A fee read during which another writer refunds a cent, for the payment's first {@code times} reads: the row
     * the delivery read is no longer the stored one when it writes. Answers {@code fee}.
     */
    private OptionalLong refundBetweenReadAndWrite(final String paymentId, final int times, final long fee)
            throws IOException {
        if (rewrites.merge(paymentId, 1, Integer::sum) <= times) {
            final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(paymentId).orElseThrow();
            stored.payment().setRefundedCents(stored.payment().getRefundedCents() + 1L);
            Assert.assertTrue(DAO.getInstance().replacePaymentIfUnchanged(stored.payment(), stored.content()));
        }
        return OptionalLong.of(fee);
    }

    /**
     * A Link capture with no fee yet is not judged (a Link charge names nothing of what funded it, so its fee is what
     * tells a card from Klarna): its {@code payment_intent.succeeded} answers 503 and the payment stays open. The
     * {@code charge.updated} that brings the fee completes it through the normal door, which reads the capture again
     * and now judges it, and records it.
     */
    @Test
    public void aLinkPaymentWaitingOnItsFeeCompletesWhenTheFeeArrives() throws IOException {
        final Payment payment = created("pi_link", false);
        payment.setFeesPaidBy(FeesPaidBy.PAYER);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        Mockito.when(Captures.of(stripe, "pi_link")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_link", payment.getTotalChargedCents(),
                OptionalLong.empty(), "link"));
        final String succeeded = succeeded(payment, "pi_link");
        Assert.assertEquals(post(configId(), sign(succeeded, LIVE_SECRET), succeeded).getStatus(), 503,
                "not judged without its fee");
        Assert.assertEquals(DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED);

        // The card's own fee on $50.00 (2.9% + $0.30): Link funded by a card, at the card estimate.
        Mockito.when(Captures.of(stripe, "pi_link")).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, "pi_link", payment.getTotalChargedCents(),
                OptionalLong.of(175L), "link"));
        final String body = event(StripeWebhookResource.CHARGE_UPDATED,
                feeCharge("ch_l", "pi_link", payment.getPaymentId(), "succeeded", "link", "\"txn_6\""), true);
        Assert.assertEquals(entity(post(configId(), sign(body, LIVE_SECRET), body)).get("status"), "recorded");
        final Payment stored = DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
        Assert.assertEquals(stored.getStatus(), Payment.Status.RECORDED);
        Assert.assertEquals(stored.getActualFeeCents(), Long.valueOf(175L));
        Assert.assertNull(stored.getHeldReason());
        Mockito.verify(stripe, Mockito.never()).feeCents(ArgumentMatchers.anyString());
    }

    // ------------------------------------------------------------------ helpers

    private Payment recorded(final String intentId) throws IOException {
        final Payment payment = created(intentId, false);
        payment.setCaptureId(intentId);
        payment.setCapturedGrossCents(payment.getTotalChargedCents());
        payment.setStatus(Payment.Status.CAPTURED);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        payment.setStatus(Payment.Status.RECORDED);
        DAO.getInstance().transitionPayment(payment, Payment.Status.CAPTURED);
        return DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
    }

    private static String charge(final String id, final String intentId, final String paymentId,
            final long amountRefunded) {
        final StringBuilder json = new StringBuilder("{\"id\":\"" + id + "\",\"object\":\"charge\","
                + "\"payment_intent\":\"" + intentId + "\",\"amount\":5000,\"amount_refunded\":" + amountRefunded
                + ",\"refunded\":" + (amountRefunded >= 5000L));
        if (paymentId != null) {
            json.append(",\"metadata\":{\"paymentId\":\"").append(paymentId).append("\"}");
        }
        return json.append('}').toString();
    }

    /** A charge event's object: its status, the method that paid it and its balance transaction (JSON, or null). */
    private static String feeCharge(final String id, final String intentId, final String paymentId,
            final String status, final String method, final String balanceTransaction) {
        final StringBuilder json = new StringBuilder("{\"id\":\"" + id + "\",\"object\":\"charge\","
                + "\"payment_intent\":\"" + intentId + "\",\"amount\":5000,\"status\":\"" + status + "\","
                + "\"payment_method_details\":{\"type\":\"" + method + "\"},\"balance_transaction\":"
                + balanceTransaction);
        if (paymentId != null) {
            json.append(",\"metadata\":{\"paymentId\":\"").append(paymentId).append("\"}");
        }
        return json.append('}').toString();
    }

    private String configId() {
        return config.getId().getValue();
    }

    /** Sets (or with null clears) CFPW's own payment notify address: the org every payment here carries. */
    private static void notifyOverride(final String email) throws IOException {
        TenancyFixtures.orgSetting(FakeData.CFPW_ORG_ID, KnownSettings.PAYMENT_NOTIFY_EMAIL, email);
    }

    private Payment created(final String intentId, final boolean sandbox) throws IOException {
        final Person payer = Person.builder().first("Pay").last(RandomData.genAlpha(6))
                .email("hook." + RandomData.genAlpha(8) + "@example.com").build();
        Assert.assertTrue(DAO.getInstance().savePerson(payer));
        final Payment payment = Payment.builder()
                .tripId(FakeData.FAKE_TRIP_ID).orgId(FakeData.CFPW_ORG_ID).payerId(payer.getId())
                .processorConfigId(configId()).processorType(ProcessorType.STRIPE)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 5000L)))
                .feesPaidBy(FeesPaidBy.ORGANIZATION).creditFeeCents(175L).totalChargedCents(5000L)
                .sandbox(sandbox).orderRef(intentId).createdAt(LocalDateTime.now())
                .build();
        DAO.getInstance().createPayment(payment);
        return DAO.getInstance().getPayment(payment.getPaymentId()).orElseThrow();
    }

    private Response post(final String configId, final String signature, final String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        final InputStream in = new ByteArrayInputStream(bytes);
        return resource.receive(configId, signature, (long) bytes.length, in);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entity(final Response response) {
        Assert.assertEquals(response.getStatus(), 200, String.valueOf(response.getEntity()));
        return (Map<String, Object>) response.getEntity();
    }

    private static String succeeded(final Payment payment, final String intentId) {
        return event(StripeWebhookResource.SUCCEEDED, intent(intentId, "succeeded", payment.getPaymentId(),
                null, null), true);
    }

    private static String event(final String type, final String object, final boolean livemode) {
        return "{\"id\":\"evt_" + RandomData.genAlpha(8) + "\",\"object\":\"event\",\"api_version\":\"2099-01-01\","
                + "\"type\":\"" + type + "\",\"livemode\":" + livemode + ",\"created\":1700000000,"
                + "\"data\":{\"object\":" + object + "}}";
    }

    private static String intent(final String id, final String status, final String paymentId,
            final String failedMethod, final String failureMessage) {
        final StringBuilder json = new StringBuilder("{\"id\":\"" + id + "\",\"object\":\"payment_intent\","
                + "\"status\":\"" + status + "\",\"amount\":5000,\"currency\":\"usd\"");
        if (paymentId != null) {
            json.append(",\"metadata\":{\"paymentId\":\"").append(paymentId).append("\"}");
        }
        if (failedMethod != null) {
            json.append(",\"last_payment_error\":{\"message\":\"").append(failureMessage)
                    .append("\",\"payment_method\":{\"id\":\"pm_1\",\"type\":\"").append(failedMethod).append("\"}}");
        }
        return json.append('}').toString();
    }

    private static String sign(final String payload, final String secret) {
        return sign(payload, secret, System.currentTimeMillis() / 1000);
    }

    /** Stripe's header shape: {@code t=<unix seconds>,v1=<hex hmac-sha256(secret, t + "." + payload)>}. */
    private static String sign(final String payload, final String secret, final long timestamp) {
        try {
            return "t=" + timestamp + ",v1=" + Webhook.Util.computeHmacSha256(secret, timestamp + "." + payload);
        } catch (final java.security.GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The Cached import is used by the DAO reads above; keep the compiler honest. */
    static Cached unused() {
        return Cached.NO;
    }
}
