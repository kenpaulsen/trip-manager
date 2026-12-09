package org.paulsens.trip.pay;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.store.PendingOrder;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * Drives the REAL Stripe SDK against a local fake of api.stripe.com (the SDK's base URL is a per-request
 * option), so the request shape Stripe will see and the SDK's own deserialization are both exercised.
 */
public class StripeProcessorTest {
    private static final String PK = "pk_test_123";
    private static final String SK = "sk_test_456";

    private HttpServer server;
    private String baseUrl;
    /** path -> canned response (status + JSON body). */
    private final Map<String, Canned> routes = new ConcurrentHashMap<>();
    /** "METHOD path" -> responses served once each, in order, before the path's canned one. */
    private final Map<String, Deque<Canned>> scripted = new ConcurrentHashMap<>();
    private final List<Seen> seen = new ArrayList<>();

    private record Canned(int status, String body) {
    }

    private record Seen(String method, String path, String auth, String idempotency, String form) {
    }

    @BeforeClass
    public void startFake() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterClass
    public void stopFake() {
        server.stop(0);
    }

    @BeforeMethod
    public void reset() {
        routes.clear();
        scripted.clear();
        synchronized (seen) {
            seen.clear();
        }
    }

    private void serve(final HttpExchange exchange) throws IOException {
        final String path = exchange.getRequestURI().getPath();
        final String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        synchronized (seen) {
            seen.add(new Seen(exchange.getRequestMethod(), path,
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                    URLDecoder.decode(form, StandardCharsets.UTF_8)));
        }
        final Deque<Canned> queue = scripted.get(exchange.getRequestMethod() + " " + path);
        final Canned once = (queue == null) ? null : queue.poll();
        final Canned canned = (once != null) ? once : routes.getOrDefault(path, new Canned(404,
                "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"resource_missing\","
                        + "\"message\":\"No such payment_intent\"}}"));
        final byte[] bytes = canned.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(canned.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Seen lastSeen() {
        synchronized (seen) {
            return seen.getLast();
        }
    }

    private List<Seen> allSeen() {
        synchronized (seen) {
            return List.copyOf(seen);
        }
    }

    private StripeProcessor processor() {
        return new StripeProcessor(PK, SK, true, baseUrl);
    }

    @Test
    public void keysAreRequiredAndMustMatchTheMode() {
        assertThrows(PaymentProcessor.ProcessorException.class, () -> new StripeProcessor(null, SK, true));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> new StripeProcessor(PK, " ", true));
        assertThrows("a live key in the test set", PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor(PK, "sk_live_9", true));
        assertThrows("a test key in the live set", PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor("pk_live_1", "sk_test_9", false));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor("pk_live_1", "not-a-key", false));
        assertEquals(new StripeProcessor("pk_live_1", "rk_live_9", false).type(), ProcessorType.STRIPE);
        assertNull(StripeProcessor.keyModeProblem(null, true, "secret"));
        assertTrue(StripeProcessor.keyModeProblem("sk_live_1", true, "secret").contains("TEST-mode"));
        assertTrue(StripeProcessor.keyModeProblem("sk_test_1", false, "secret").contains("LIVE-mode"));
    }

    @Test
    public void createOrderMakesAnInlinePaymentIntentWithOurMetadata() {
        routes.put("/v1/payment_intents", new Canned(200, "{\"id\":\"pi_1\",\"object\":\"payment_intent\","
                + "\"client_secret\":\"pi_1_secret_x\",\"status\":\"requires_payment_method\"}"));
        final Payment payment = payment();
        final PaymentProcessor.CreatedOrder order =
                processor().createOrder(payment, "Rome - payment", "http://r", "http://c");
        assertTrue(order.isInline());
        assertNull(order.approvalUrl());
        assertEquals(order.orderRef(), "pi_1");
        assertEquals(order.inline().publishableKey(), PK);
        assertEquals(order.inline().clientSecret(), "pi_1_secret_x");

        final Seen sent = lastSeen();
        assertEquals(sent.method(), "POST");
        assertEquals(sent.auth(), "Bearer " + SK, "the key travels per request, never process-global");
        assertEquals(sent.idempotency(), payment.getPaymentId(), "a double-submit creates ONE intent");
        assertTrue(sent.form().contains("amount=250000"), sent.form());
        assertTrue(sent.form().contains("currency=usd"), sent.form());
        assertTrue(sent.form().contains("automatic_payment_methods[enabled]=true"),
                "methods are dashboard-managed: " + sent.form());
        assertFalse(sent.form().contains("payment_method_types"), sent.form());
        assertTrue(sent.form().contains("metadata[paymentId]=" + payment.getPaymentId()), sent.form());
        assertTrue(sent.form().contains("metadata[sandbox]=false"), sent.form());
    }

    /**
     * What the Stripe dashboard shows a payment is for: a trip's payment names its trip and nothing of the
     * store's; a store order's (docs/store.md) names the organization and the order, and has no {@code tripId}
     * key at all, because a metadata key sent with no value is how Stripe is told to UNSET it.
     */
    @Test
    public void anOrdersIntentNamesItsOrganizationAndOrderAndATripsNamesItsTrip() {
        routes.put("/v1/payment_intents", new Canned(200, "{\"id\":\"pi_2\",\"object\":\"payment_intent\","
                + "\"client_secret\":\"pi_2_secret_x\",\"status\":\"requires_payment_method\"}"));
        processor().createOrder(payment(), "Rome - payment", "http://r", "http://c");
        final String forTrip = lastSeen().form();
        assertTrue(forTrip.contains("metadata[tripId]=trip-1"), forTrip);
        assertFalse(forTrip.contains("metadata[orgId]"), forTrip);
        assertFalse(forTrip.contains("metadata[storeOrderId]"), forTrip);
        assertFalse(forTrip.contains("metadata[storeOrderNumber]"), forTrip);

        for (final String noTrip : new String[] {null, "", " "}) {
            final Payment order = Payment.builder().payerId(Person.Id.newInstance()).tripId(noTrip).orgId("org-7")
                    .totalChargedCents(12660L).build();
            order.setOrder(PendingOrder.builder().orderId("20261209183015-" + order.getPaymentId())
                    .orderNumber("1209-7K3Q").totalCents(12660L).build());
            assertEquals(processor().createOrder(order, "Store order 1209-7K3Q - CFPW", "http://r", "http://c")
                    .orderRef(), "pi_2");
            final String form = lastSeen().form();
            assertTrue(form.contains("amount=12660"), form);
            assertTrue(form.contains("description=Store order 1209-7K3Q - CFPW"), form);
            assertTrue(form.contains("metadata[paymentId]=" + order.getPaymentId()), form);
            assertTrue(form.contains("metadata[sandbox]=false"), form);
            assertTrue(form.contains("metadata[orgId]=org-7"), form);
            assertTrue(form.contains("metadata[storeOrderId]=20261209183015-" + order.getPaymentId()), form);
            assertTrue(form.contains("metadata[storeOrderNumber]=1209-7K3Q"), form);
            assertFalse(form.contains("tripId"), "no tripId key, with or without a value: " + form);
            assertFalse(form.contains("=null"), form);
            assertEquals(lastSeen().idempotency(), order.getPaymentId());
        }
    }

    @Test
    public void createOrderRefusesWhenStripeDoesNot() {
        routes.put("/v1/payment_intents", new Canned(402, "{\"error\":{\"type\":\"card_error\","
                + "\"message\":\"nope\"}}"));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> processor().createOrder(payment(), "d", "http://r", "http://c"));

        routes.put("/v1/payment_intents", new Canned(200, "{\"id\":\"pi_2\",\"object\":\"payment_intent\"}"));
        assertThrows("no client secret = nothing the page could confirm",
                PaymentProcessor.ProcessorException.class,
                () -> processor().createOrder(payment(), "d", "http://r", "http://c"));
    }

    @Test
    public void captureIsAVerificationReadAndSucceededIsTheOnlySuccess() {
        routes.put("/v1/payment_intents/pi_ok", new Canned(200, intent("pi_ok", "succeeded", 250000L, "usd")
                + ",\"latest_charge\":{\"id\":\"ch_1\",\"object\":\"charge\","
                + "\"balance_transaction\":{\"id\":\"txn_1\",\"object\":\"balance_transaction\",\"fee\":7280}}}"));
        final PaymentProcessor.CaptureResult ok = processor().capture("pi_ok");
        assertEquals(ok.status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        assertEquals(ok.captureId(), "pi_ok", "the PaymentIntent id is the capture reference");
        assertEquals(ok.grossCents(), 250000L);
        assertEquals(ok.actualFeeCents().getAsLong(), 7280L);
        final Seen sent = lastSeen();
        assertEquals(sent.method(), "GET");
        assertTrue(sent.path().endsWith("/v1/payment_intents/pi_ok"));

        routes.put("/v1/payment_intents/pi_nofee", new Canned(200, intent("pi_nofee", "succeeded", 100L, "usd")
                + "}"));
        assertTrue(processor().capture("pi_nofee").actualFeeCents().isEmpty(),
                "no expanded charge = fee unknown, not zero");
    }

    @Test
    public void processingIsTheSettlingPendingAndTheFormStatesArePlainPending() {
        routes.put("/v1/payment_intents/pi_bank", new Canned(200, intent("pi_bank", "processing", 0L, "usd")
                + "}"));
        final PaymentProcessor.CaptureResult settling = processor().capture("pi_bank");
        assertEquals(settling.status(), PaymentProcessor.CaptureResult.Status.PENDING);
        assertTrue(settling.isSettling());
        assertEquals(settling.captureId(), "pi_bank");

        for (final String status : List.of("requires_payment_method", "requires_confirmation",
                "requires_action", "requires_capture")) {
            routes.put("/v1/payment_intents/pi_open", new Canned(200, intent("pi_open", status, 0L, "usd") + "}"));
            final PaymentProcessor.CaptureResult open = processor().capture("pi_open");
            assertEquals(open.status(), PaymentProcessor.CaptureResult.Status.PENDING, status);
            assertFalse(open.isSettling(), status);
        }
    }

    @Test
    public void neverAZeroSuccessAndCanceledOrMissingIsFailed() {
        routes.put("/v1/payment_intents/pi_zero", new Canned(200, intent("pi_zero", "succeeded", 0L, "usd")
                + "}"));
        assertEquals(processor().capture("pi_zero").status(), PaymentProcessor.CaptureResult.Status.FAILED);

        routes.put("/v1/payment_intents/pi_eur", new Canned(200, intent("pi_eur", "succeeded", 500L, "eur")
                + "}"));
        assertEquals(processor().capture("pi_eur").status(), PaymentProcessor.CaptureResult.Status.FAILED);

        routes.put("/v1/payment_intents/pi_gone", new Canned(200, intent("pi_gone", "canceled", 0L, "usd")
                + "}"));
        assertEquals(processor().capture("pi_gone").status(), PaymentProcessor.CaptureResult.Status.FAILED);

        assertEquals(processor().capture("pi_unknown").status(), PaymentProcessor.CaptureResult.Status.FAILED,
                "resource_missing is definitive");
    }

    @Test
    public void aStripeOutageIsPendingNotFailed() {
        routes.put("/v1/payment_intents/pi_down", new Canned(500, "{\"error\":{\"type\":\"api_error\","
                + "\"message\":\"down\"}}"));
        final PaymentProcessor.CaptureResult result = processor().capture("pi_down");
        assertEquals(result.status(), PaymentProcessor.CaptureResult.Status.PENDING);
        assertFalse(result.isSettling());

        final StripeProcessor unreachable = new StripeProcessor(PK, SK, true, "http://127.0.0.1:1");
        assertEquals(unreachable.capture("pi_x").status(), PaymentProcessor.CaptureResult.Status.PENDING,
                "a paid intent must never be marked FAILED because Stripe was unreachable");
    }

    @Test
    public void cancelReleasesAnOpenIntentAndNeverThrows() {
        routes.put("/v1/payment_intents/pi_c", new Canned(200, intent("pi_c", "requires_payment_method", 0L,
                "usd") + "}"));
        routes.put("/v1/payment_intents/pi_c/cancel", new Canned(200, intent("pi_c", "canceled", 0L, "usd")
                + "}"));
        assertEquals(processor().cancel("pi_c"), PaymentProcessor.OrderState.OPEN);
        final Seen sent = lastSeen();
        assertEquals(sent.method(), "POST");
        assertTrue(sent.path().endsWith("/v1/payment_intents/pi_c/cancel"));

        assertEquals(processor().cancel("pi_missing"), PaymentProcessor.OrderState.OPEN, "nothing there to hold");
        assertEquals(processor().cancel(null), PaymentProcessor.OrderState.OPEN);
        assertEquals(processor().cancel(" "), PaymentProcessor.OrderState.OPEN);

        routes.put("/v1/payment_intents/pi_done", new Canned(200, intent("pi_done", "canceled", 0L, "usd") + "}"));
        assertEquals(processor().cancel("pi_done"), PaymentProcessor.OrderState.OPEN, "already canceled");
        assertEquals(lastSeen().method(), "GET", "and not canceled a second time");
    }

    /**
     * Money Stripe has, or is moving, is never cancelled: a bank debit in flight ({@code processing}) cannot be
     * recalled, and canceling our row for it left the cleared debit with no ledger credit.
     */
    @Test
    public void cancelRefusesAnIntentStripeHoldsOrIsSettling() {
        routes.put("/v1/payment_intents/pi_bank", new Canned(200, intent("pi_bank", "processing", 0L, "usd") + "}"));
        assertEquals(processor().cancel("pi_bank"), PaymentProcessor.OrderState.SETTLING);
        assertEquals(lastSeen().method(), "GET", "no cancel is even attempted");

        routes.put("/v1/payment_intents/pi_paid", new Canned(200, intent("pi_paid", "succeeded", 500L, "usd") + "}"));
        assertEquals(processor().cancel("pi_paid"), PaymentProcessor.OrderState.PAID);

        // The payer confirmed between the read and the cancel: Stripe refuses, and nothing was released.
        routes.put("/v1/payment_intents/pi_race", new Canned(200, intent("pi_race", "requires_payment_method", 0L,
                "usd") + "}"));
        routes.put("/v1/payment_intents/pi_race/cancel", new Canned(400, "{\"error\":{\"type\":"
                + "\"invalid_request_error\",\"message\":\"You cannot cancel this PaymentIntent\"}}"));
        assertEquals(processor().cancel("pi_race"), PaymentProcessor.OrderState.UNKNOWN);

        routes.put("/v1/payment_intents/pi_down", new Canned(500, "{\"error\":{\"type\":\"api_error\","
                + "\"message\":\"down\"}}"));
        assertEquals(processor().cancel("pi_down"), PaymentProcessor.OrderState.UNKNOWN);
        assertEquals(new StripeProcessor(PK, SK, true, "http://127.0.0.1:1").cancel("pi_x"),
                PaymentProcessor.OrderState.UNKNOWN, "an unreachable Stripe is never read as released");
    }

    @Test
    public void pingReadsTheBalance() {
        routes.put("/v1/balance", new Canned(200, "{\"object\":\"balance\",\"available\":[],\"pending\":[]}"));
        assertNull(StripeProcessor.pingKey(SK, true, baseUrl));
        assertEquals(lastSeen().auth(), "Bearer " + SK);

        routes.put("/v1/balance", new Canned(401, "{\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"Invalid API Key provided\"}}"));
        assertTrue(StripeProcessor.pingKey(SK, true, baseUrl).contains("rejected"));

        assertTrue(StripeProcessor.pingKey("sk_live_1", true, baseUrl).contains("TEST-mode"),
                "the mode check happens before any network call");
        assertTrue(StripeProcessor.pingKey(SK, true, "http://127.0.0.1:1").contains("Could not reach"));
    }

    @Test
    public void registeringAWalletDomainReportsEachWalletsStatus() {
        routes.put("/v1/payment_method_domains", new Canned(200, "{\"id\":\"pmd_1\","
                + "\"object\":\"payment_method_domain\",\"domain_name\":\"acme.unitetrip.com\","
                + "\"apple_pay\":{\"status\":\"active\"},\"google_pay\":{\"status\":\"active\"},"
                + "\"link\":{\"status\":\"inactive\"}}"));
        final String outcome = StripeProcessor.registerDomain(SK, true, "acme.unitetrip.com", baseUrl);
        assertTrue(outcome.startsWith("Registered acme.unitetrip.com"), outcome);
        assertTrue(outcome.contains("Apple Pay: active"), outcome);
        assertTrue(outcome.contains("Link: inactive"), outcome);
        assertTrue(lastSeen().form().contains("domain_name=acme.unitetrip.com"), lastSeen().form());

        routes.put("/v1/payment_method_domains", new Canned(400, "{\"error\":{\"type\":"
                + "\"invalid_request_error\",\"message\":\"Invalid domain\"}}"));
        assertTrue(StripeProcessor.registerDomain(SK, true, "acme.unitetrip.com", baseUrl)
                .startsWith("Stripe refused"));
        assertTrue(StripeProcessor.registerDomain(SK, true, "https://acme", baseUrl).startsWith("Stripe refused"),
                "a bare host is required");
        assertTrue(StripeProcessor.registerDomain("sk_live_1", true, "acme", baseUrl).startsWith("Stripe refused"),
                "the key's mode is checked first");
    }

    @Test
    public void theDomainsFacadeChecksBeforeAnyNetworkCall() {
        assertTrue(StripeDomains.register("sk_live_1", true, "acme.unitetrip.com").startsWith("Stripe refused"),
                "a live key in the sandbox set is refused before api.stripe.com is contacted");
        assertTrue(StripeDomains.register("sk_test_1", true, "https://acme").startsWith("Stripe refused"),
                "a URL is not a bare host");
    }

    private static String intent(final String id, final String status, final long received,
            final String currency) {
        return "{\"id\":\"" + id + "\",\"object\":\"payment_intent\",\"status\":\"" + status
                + "\",\"amount_received\":" + received + ",\"currency\":\"" + currency + "\"";
    }

    private static Payment payment() {
        return Payment.builder().payerId(Person.Id.newInstance()).tripId("trip-1").totalChargedCents(250000L)
                .build();
    }
    @Test
    public void theRefundReadIsTheChargesCumulativeTotalAndUnknownWhenUnreadable() {
        routes.put("/v1/payment_intents/pi_ref", new Canned(200, intent("pi_ref", "succeeded", 10000L, "usd")
                + ",\"latest_charge\":{\"id\":\"ch_1\",\"object\":\"charge\",\"amount_refunded\":2500}}"));
        assertEquals(processor().refundedCents("pi_ref").getAsLong(), 2500L);
        final Seen sent = lastSeen();
        assertEquals(sent.method(), "GET");
        assertTrue(sent.path().endsWith("/v1/payment_intents/pi_ref"));
        assertTrue(sent.auth().contains(SK), "the organization's own key");

        routes.put("/v1/payment_intents/pi_nocharge", new Canned(200, intent("pi_nocharge", "succeeded", 1L, "usd")
                + "}"));
        assertTrue(processor().refundedCents("pi_nocharge").isEmpty(), "no charge = unknown, never zero");
        assertTrue(processor().refundedCents("pi_missing").isEmpty(), "a 404 from Stripe is unknown");
        routes.put("/v1/payment_intents/pi_down", new Canned(500, "{\"error\":{\"message\":\"down\"}}"));
        assertTrue(processor().refundedCents("pi_down").isEmpty());
        assertTrue(processor().refundedCents(" ").isEmpty());
        assertTrue(processor().refundedCents(null).isEmpty());
    }

    @Test
    public void rePricingUpdatesTheIntentsAmountAndRefusalsThrow() {
        routes.put("/v1/payment_intents/pi_open", new Canned(200,
                intent("pi_open", "requires_payment_method", 0L, "usd") + "}"));
        assertEquals(processor().reprice("pi_open", 2124L, null), PaymentProcessor.Repriced.REPRICED);
        final Seen sent = lastSeen();
        assertEquals(sent.method(), "POST");
        assertTrue(sent.path().endsWith("/v1/payment_intents/pi_open"));
        assertTrue(sent.form().contains("amount=2124"), sent.form());
        assertFalse(sent.form().contains("allowed_payment_method_types"), "an intent never locked is left open");

        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice("pi_missing", 5L, null));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice("pi_open", 0L, null));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice(null, 5L, null));
    }

    /**
     * A bank price is locked to bank debits AT STRIPE, so a card cannot pay it whatever the page claims, and
     * the methods the intent offered are remembered so the card estimate can put them back.
     */
    @Test
    public void aBankPriceLocksTheIntentToBankDebitsAndTheCardPriceUnlocksIt() {
        routes.put("/v1/payment_intents/pi_open", new Canned(200,
                intent("pi_open", "requires_payment_method", 0L, "usd")
                        + ",\"payment_method_types\":[\"card\",\"link\",\"us_bank_account\"]}"));
        assertEquals(processor().reprice("pi_open", 2017L, "us_bank_account"),
                PaymentProcessor.Repriced.REPRICED_LOCKED);
        final String lock = lastSeen().form();
        assertTrue(lock.contains("amount=2017"), lock);
        assertTrue(lock.contains("allowed_payment_method_types[0]=us_bank_account"), lock);
        assertFalse(lock.contains("allowed_payment_method_types[1]"), lock);
        assertTrue(lock.contains("metadata[offeredMethods]=card,link,us_bank_account"), lock);

        // Locked now (the metadata says what it offered): the card estimate restores every method.
        routes.put("/v1/payment_intents/pi_open", new Canned(200,
                intent("pi_open", "requires_payment_method", 0L, "usd")
                        + ",\"payment_method_types\":[\"us_bank_account\"],"
                        + "\"metadata\":{\"offeredMethods\":\"card,link,us_bank_account\"}}"));
        assertEquals(processor().reprice("pi_open", 2124L, null), PaymentProcessor.Repriced.REPRICED);
        final String unlock = lastSeen().form();
        assertTrue(unlock.contains("amount=2124"), unlock);
        assertTrue(unlock.contains("allowed_payment_method_types[0]=card"), unlock);
        assertTrue(unlock.contains("allowed_payment_method_types[2]=us_bank_account"), unlock);
        assertTrue(unlock.contains("metadata[offeredMethods]="), unlock);
        assertFalse(unlock.contains("metadata[offeredMethods]=card"), "an empty value unsets the key: " + unlock);

        // A second bank pick while locked keeps the ORIGINAL list, not the narrowed one.
        assertEquals(processor().reprice("pi_open", 2017L, "us_bank_account"),
                PaymentProcessor.Repriced.REPRICED_LOCKED);
        assertTrue(lastSeen().form().contains("metadata[offeredMethods]=card,link,us_bank_account"),
                lastSeen().form());
    }

    /** An intent Stripe will not narrow is still re-priced, unlocked: the capture's method check covers it. */
    @Test
    public void anIntentStripeWillNotNarrowIsRePricedUnlocked() {
        routes.put("/v1/payment_intents/pi_open", new Canned(200,
                intent("pi_open", "requires_payment_method", 0L, "usd")
                        + ",\"payment_method_types\":[\"card\",\"us_bank_account\"]}"));
        scripted.put("POST /v1/payment_intents/pi_open", new ArrayDeque<>(List.of(new Canned(400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"not allowed here\"}}"))));
        assertEquals(processor().reprice("pi_open", 2017L, "us_bank_account"), PaymentProcessor.Repriced.REPRICED);
        final List<Seen> all = allSeen();
        final Seen refused = all.get(all.size() - 2);
        assertTrue(refused.form().contains("allowed_payment_method_types"), refused.form());
        assertTrue(lastSeen().form().contains("amount=2017"), lastSeen().form());
        assertFalse(lastSeen().form().contains("allowed_payment_method_types"), lastSeen().form());

        // No method list to put back later means no lock either: it could never be lifted.
        routes.put("/v1/payment_intents/pi_bare", new Canned(200,
                intent("pi_bare", "requires_payment_method", 0L, "usd") + "}"));
        assertEquals(processor().reprice("pi_bare", 2017L, "us_bank_account"), PaymentProcessor.Repriced.REPRICED);
        assertFalse(lastSeen().form().contains("allowed_payment_method_types"), lastSeen().form());
    }

    @Test
    public void theCaptureNamesTheMethodThatPaid() {
        routes.put("/v1/payment_intents/pi_card", new Canned(200, intent("pi_card", "succeeded", 2017L, "usd")
                + ",\"latest_charge\":{\"id\":\"ch_1\",\"object\":\"charge\","
                + "\"payment_method_details\":{\"type\":\"card\"}}}"));
        assertEquals(processor().capture("pi_card").methodType(), "card");
        routes.put("/v1/payment_intents/pi_plain", new Canned(200, intent("pi_plain", "succeeded", 2017L, "usd")
                + "}"));
        assertNull(processor().capture("pi_plain").methodType(), "unknown is null, never a guess");
    }
}
