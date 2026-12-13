package org.paulsens.trip.action;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.ProcessorPing;
import org.paulsens.trip.security.ProcessorSecrets;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The key-change guard against a local Stripe fake that answers by the key it is called with: the account behind
 * each key, and whether it can read the one open payment's intent. Covers what the local stand-in's keys cannot: a
 * stored key from before its account was kept, Stripe unable to name an account, and Stripe not answering at all.
 */
public class ProcessorKeyGuardTest {
    private static final String NO_SUCH_INTENT = "{\"error\":{\"type\":\"invalid_request_error\","
            + "\"code\":\"resource_missing\",\"message\":\"No such payment_intent: 'pi_open'\"}}";
    private static final String REJECTED = "{\"error\":{\"type\":\"invalid_request_error\","
            + "\"message\":\"Invalid API Key provided\"}}";
    private static final String NO_PERMISSION = "{\"error\":{\"type\":\"invalid_request_error\","
            + "\"message\":\"The provided key does not have the required permissions\"}}";
    private static final String BROKEN = "{\"error\":{\"type\":\"api_error\",\"message\":\"Something went wrong\"}}";

    /** Every payment a test made, given up after it: the suite shares one DAO, and other classes scan payments. */
    private final List<Payment> made = new ArrayList<>();
    /** How many intent reads the fake has answered: zero when the accounts alone decided. */
    private final AtomicInteger intentReads = new AtomicInteger();
    private HttpServer server;
    private ProcessorKeyGuard guard;
    private String orgId;

    @BeforeClass
    public void startFake() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        guard = new ProcessorKeyGuard(new ProcessorPing(HttpClient.newHttpClient(),
                "http://127.0.0.1:" + server.getAddress().getPort()));
        orgId = orgWithAdmin(savedPerson()).getId().getValue();
    }

    @AfterMethod
    public void giveUpPayments() throws IOException {
        for (final Payment payment : made) {
            close(payment);
        }
        made.clear();
    }

    private static void close(final Payment payment) throws IOException {
        final Payment.Status was = payment.getStatus();
        if (was == Payment.Status.CREATED || was == Payment.Status.CAPTURED || was == Payment.Status.RECORDED) {
            payment.setStatus(Payment.Status.CANCELLED);
            DAO.getInstance().transitionPayment(payment, was);
        }
    }

    @AfterClass
    public void stopFake() {
        server.stop(0);
    }

    /**
     * Keys by name: {@code sk_test_rolled} was rolled at Stripe; {@code sk_test_limited} cannot read its account
     * but sees the intent; {@code sk_test_a} and {@code sk_test_a2} are account A's; {@code sk_test_b} is account B's,
     * which has no such intent; {@code sk_test_down} meets a Stripe that answers 500 to everything. A live key
     * ({@code sk_live_a}) answers as its test namesake, except that no live key sees {@code pi_testmode}, a test-mode
     * intent.
     */
    private void serve(final HttpExchange exchange) throws IOException {
        if (exchange.getRequestURI().getPath().startsWith("/v1/payment_intents")) {
            intentReads.incrementAndGet();
        }
        final String sent = exchange.getRequestHeaders().getFirst("Authorization").substring("Bearer ".length());
        final String key = sent.replace("_live_", "_test_");
        final boolean account = exchange.getRequestURI().getPath().equals("/v1/account");
        if (!account && sent.contains("_live_") && exchange.getRequestURI().getPath().endsWith("/pi_testmode")) {
            answer(exchange, 404, NO_SUCH_INTENT);
            return;
        }
        final int status;
        final String body;
        switch (key) {
            case "sk_test_rolled" -> {
                status = 401;
                body = REJECTED;
            }
            case "sk_test_limited" -> {
                status = account ? 403 : 200;
                body = account ? NO_PERMISSION : intent();
            }
            case "sk_test_a", "sk_test_a2" -> {
                final boolean broken = exchange.getRequestURI().getPath().endsWith("/pi_unanswered");
                status = broken ? 500 : 200;
                body = account ? account("acct_A") : broken ? BROKEN : intent();
            }
            case "sk_test_b" -> {
                status = account ? 200 : 404;
                body = account ? account("acct_B") : NO_SUCH_INTENT;
            }
            case "sk_test_c" -> {
                status = account ? 200 : 500;
                body = account ? account("acct_C") : BROKEN;
            }
            default -> {
                status = 500;
                body = BROKEN;
            }
        }
        answer(exchange, status, body);
    }

    private static void answer(final HttpExchange exchange, final int status, final String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String account(final String id) {
        return "{\"id\":\"" + id + "\",\"object\":\"account\"}";
    }

    private static String intent() {
        return "{\"id\":\"pi_open\",\"object\":\"payment_intent\",\"status\":\"processing\"}";
    }

    /** A Stripe config whose test set holds {@code storedKey} (with {@code keptAccount} beside it, when given). */
    private static PaymentProcessorConfig config(final String storedKey, final String keptAccount) {
        return config(KeySet.TEST, storedKey, keptAccount);
    }

    /** A Stripe config whose {@code set} holds {@code storedKey}; a LIVE set's config is in LIVE mode. */
    private static PaymentProcessorConfig config(final KeySet set, final String storedKey, final String keptAccount) {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder().type(ProcessorType.STRIPE)
                .mode(set.isTest() ? PaymentProcessorConfig.ProcessorMode.SANDBOX
                        : PaymentProcessorConfig.ProcessorMode.LIVE)
                .build();
        final Map<String, String> secrets = new HashMap<>(Map.of(set.secretField(), storedKey));
        if (keptAccount != null) {
            secrets.put(set.accountField(), keptAccount);
        }
        ProcessorSecrets.getInstance().put(config.getId().getValue(), secrets);
        return config;
    }

    /** A test-set payment on {@code config} still settling at Stripe. */
    private Payment openPayment(final PaymentProcessorConfig config) throws IOException {
        return payment(config, p -> p.setTestKeys(true));
    }

    /** A CREATED payment on {@code config} with an intent, shaped by {@code shape} before it is stored. */
    private Payment payment(final PaymentProcessorConfig config, final Consumer<Payment> shape)
            throws IOException {
        final Payment payment = new Payment();
        payment.setOrgId(orgId);
        payment.setProcessorConfigId(config.getId().getValue());
        payment.setStatus(Payment.Status.CREATED);
        payment.setOrderRef("pi_open");
        payment.setTestKeys(true);
        shape.accept(payment);
        DAO.getInstance().createPayment(payment);
        made.add(payment);
        return payment;
    }

    private static Map<String, String> testKey(final String key) {
        return new HashMap<>(Map.of(KeySet.TEST.secretField(), key));
    }

    private static Map<String, String> liveKey(final String key) {
        return new HashMap<>(Map.of(KeySet.LIVE.secretField(), key));
    }

    /** A recorded payment from before payments recorded their key set, on {@code orderRef}. */
    private static void unstampedRecorded(final Payment payment, final String orderRef) {
        payment.setTestKeys(null);
        payment.setStatus(Payment.Status.RECORDED);
        payment.setOrderRef(orderRef);
    }

    /** The LIVE set, which moves real money, keeps its account the same way; the test set is not consulted. */
    @Test
    public void theLiveSetKeepsItsAccountToo() throws IOException {
        final PaymentProcessorConfig config = config(KeySet.LIVE, "sk_live_a", "acct_A");
        payment(config, p -> p.setTestKeys(false));
        assertTrue(guard.check(config, liveKey("sk_live_b")).contains("different Stripe account"));
        final Map<String, String> rotated = liveKey("sk_live_a2");
        assertNull(guard.check(config, rotated));
        assertEquals(rotated.get(KeySet.LIVE.accountField()), "acct_A");
        assertNull(rotated.get(KeySet.TEST.accountField()), "the test set is not touched");
    }

    /**
     * An unstamped recorded payment is placed by the config's CURRENT mode, so one from before Go live sits on the
     * live set though its intent is test-mode, which no live key can see. Its missing intent proves nothing: alone it
     * leaves "cannot see", never "another account", and a live payment the new key can see lets it through. Stripe
     * did answer, so the refusal never says "try again": a retry would ask the same intents.
     */
    @Test
    public void anUnstampedPaymentsMissingIntentProvesNothing() throws IOException {
        final PaymentProcessorConfig config = config(KeySet.LIVE, "sk_live_rolled", null);
        payment(config, p -> unstampedRecorded(p, "pi_testmode"));
        final String unseen = guard.check(config, liveKey("sk_live_a2"));
        assertTrue(unseen.contains("cannot see it at Stripe") && !unseen.contains("Try again"), unseen);
        payment(config, p -> unstampedRecorded(p, "pi_open"));
        assertNull(guard.check(config, liveKey("sk_live_a2")), "the live payment's intent proves the account");
        assertTrue(guard.check(config, liveKey("sk_live_b")).contains("cannot see them at Stripe"),
                "B sees neither intent, and neither payment is certain of its set");
    }

    /** When Stripe names the new key's account but answers nothing about the intents, the refusal says so. */
    @Test
    public void noAnswerAboutTheIntentsIsSaidSo() throws IOException {
        final PaymentProcessorConfig config = config("sk_test_rolled", null);
        payment(config, p -> p.setTestKeys(true));
        final String refusal = guard.check(config, testKey("sk_test_c"));
        assertTrue(refusal.contains("could not confirm") && refusal.contains("did not answer"), refusal);
        assertFalse(refusal.contains("cannot see some"), "no intent came back missing");
    }

    /**
     * One intent Stripe did not answer keeps "try again": a retry may read it. Here an unstamped test-mode payment's
     * intent is missing for the live key, and Stripe fails on the other payment's. The reason says the key cannot see
     * a payment, not that Stripe did not answer: it did, for one.
     */
    @Test
    public void anUnansweredIntentKeepsTryAgain() throws IOException {
        final PaymentProcessorConfig config = config(KeySet.LIVE, "sk_live_rolled", null);
        payment(config, p -> unstampedRecorded(p, "pi_testmode"));
        payment(config, p -> unstampedRecorded(p, "pi_unanswered"));
        final String refusal = guard.check(config, liveKey("sk_live_a2"));
        assertTrue(refusal.contains("could not confirm") && refusal.contains("Try again"), refusal);
        assertTrue(refusal.endsWith("Reason: The new secret key cannot see some of these payments at Stripe."),
                refusal);
        assertFalse(refusal.contains("did not answer"), refusal);
    }

    /** At most PROBES intents are read for one key, stamped payments first. */
    @Test
    public void aSaveAsksAboutAFewIntentsAtMost() throws IOException {
        final PaymentProcessorConfig config = config("sk_test_rolled", null);
        for (int i = 0; i <= ProcessorKeyGuard.PROBES; i++) {
            payment(config, p -> p.setTestKeys(null));
        }
        intentReads.set(0);
        assertTrue(guard.check(config, testKey("sk_test_b")).contains("cannot see them at Stripe"));
        assertEquals(intentReads.get(), ProcessorKeyGuard.PROBES);
        payment(config, p -> p.setTestKeys(true));
        assertTrue(guard.check(config, testKey("sk_test_b")).contains("different Stripe account"),
                "a stamped payment is asked first, and its missing intent is another account's");
    }

    /** A kept account decides alone: the same account goes ahead, another is refused, with no intent read. */
    @Test
    public void theKeptAccountDecides() throws IOException {
        final PaymentProcessorConfig config = config("sk_test_a", "acct_A");
        openPayment(config);
        final Map<String, String> rotated = testKey("sk_test_a2");
        assertNull(guard.check(config, rotated), "a rotation within the account");
        assertEquals(rotated.get(KeySet.TEST.accountField()), "acct_A", "the new key's account goes in beside it");
        assertTrue(guard.check(config, testKey("sk_test_b")).contains("different Stripe account"));
        assertNull(guard.check(config, testKey("sk_test_a")), "the stored key again is no change");
        assertNull(guard.check(config, Map.of(KeySet.TEST.webhookField(), "whsec_other")),
                "a signing secret names no account: not checked");
    }

    /**
     * The kept account decides even when the stored key is dead (rolled at Stripe): no read of the stored key or of
     * an intent can stand in for it, so only the kept id tells account A's new key from account B's.
     */
    @Test
    public void theKeptAccountDecidesWhenTheStoredKeyIsDead() throws IOException {
        final PaymentProcessorConfig config = config("sk_test_rolled", "acct_A");
        openPayment(config);
        intentReads.set(0);
        assertNull(guard.check(config, testKey("sk_test_a2")));
        assertTrue(guard.check(config, testKey("sk_test_b")).contains("different Stripe account"));
        assertEquals(intentReads.get(), 0, "the accounts decided: no intent was read");
    }

    /** A key stored before its account was kept is asked for its account; that answer then decides. */
    @Test
    public void aKeyFromBeforeIsAskedForItsAccount() throws IOException {
        final PaymentProcessorConfig config = config("sk_test_a", null);
        openPayment(config);
        assertTrue(guard.check(config, testKey("sk_test_b")).contains("different Stripe account"));
        assertNull(guard.check(config, testKey("sk_test_a2")));
    }

    /**
     * When the accounts cannot be compared (the stored key was rolled, the new one is restricted), the new key must
     * read an open payment's intent: found goes ahead, missing is another account, and no answer is refused.
     */
    @Test
    public void withNoAccountToCompareTheIntentDecides() throws IOException {
        final PaymentProcessorConfig config = config("sk_test_rolled", null);
        final Payment open = openPayment(config);
        final Map<String, String> restricted = testKey("sk_test_limited");
        assertNull(guard.check(config, restricted), "the restricted key sees the payment's intent");
        assertEquals(restricted.get(KeySet.TEST.accountField()), "", "its account is unknown: none is kept");
        assertTrue(guard.check(config, testKey("sk_test_b")).contains("different Stripe account"),
                "the stored key's account is unknown, and B's key cannot see the intent");
        final String down = guard.check(config, testKey("sk_test_down"));
        assertTrue(down.contains("could not confirm") && down.contains("Stripe answered"), down);

        close(open);
        assertNull(guard.check(config, testKey("sk_test_down")), "nothing went through the account: any key may go in");
    }

    /**
     * Only payments that went through the changed set's account count, a recorded one too (its refunds come back
     * through that account): a live payment, a dry run, one with no intent yet, or one that failed does not hold a
     * test key back. Another type is never checked.
     */
    @Test
    public void onlyPaymentsThroughTheSetCount() throws IOException {
        final PaymentProcessorConfig config = config("sk_test_a", "acct_A");
        payment(config, p -> p.setTestKeys(false));
        payment(config, p -> p.setSandbox(true));
        payment(config, p -> p.setOrderRef(null));
        payment(config, p -> p.setStatus(Payment.Status.FAILED));
        assertTrue(ProcessorKeyGuard.paymentsThrough(config, KeySet.TEST).isEmpty());
        assertEquals(ProcessorKeyGuard.paymentsThrough(config, KeySet.LIVE).size(), 1);
        assertNull(guard.check(config, testKey("sk_test_b")));
        payment(config, p -> p.setStatus(Payment.Status.RECORDED));
        assertTrue(guard.check(config, testKey("sk_test_b")).contains("different Stripe account"),
                "a recorded payment's refunds still need its account");

        final PaymentProcessorConfig paypal = PaymentProcessorConfig.builder().type(ProcessorType.PAYPAL).build();
        assertNull(guard.check(paypal, testKey("anything")));
    }

    /** A new config has no payments: its Stripe keys only get their accounts beside them. */
    @Test
    public void aNewConfigOnlyKeepsItsAccounts() {
        final Map<String, String> fields = new HashMap<>(Map.of(KeySet.TEST.secretField(), "sk_test_a",
                KeySet.LIVE.secretField(), "sk_test_down"));
        guard.stampNew(ProcessorType.STRIPE, fields);
        assertEquals(fields.get(KeySet.TEST.accountField()), "acct_A");
        assertEquals(fields.get(KeySet.LIVE.accountField()), "");
        final Map<String, String> paypal = testKey("secret");
        guard.stampNew(ProcessorType.PAYPAL, paypal);
        assertEquals(paypal.keySet(), java.util.Set.of(KeySet.TEST.secretField()));
    }
}
