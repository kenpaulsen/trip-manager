package org.paulsens.trip.pay;

import com.stripe.net.BearerTokenAuthenticator;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCreateParams;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.site.SiteContext;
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

    private int seenCount() {
        synchronized (seen) {
            return seen.size();
        }
    }

    private StripeProcessor processor() {
        return new StripeProcessor(PK, SK, true, baseUrl, null);
    }

    @Test
    public void keysAreRequiredAndMustMatchTheMode() {
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor(null, SK, true, null, null));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor(PK, " ", true, null, null));
        assertThrows("a live key in the test set", PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor(PK, "sk_live_9", true, null, null));
        assertThrows("a test key in the live set", PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor("pk_live_1", "sk_test_9", false, null, null));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> new StripeProcessor("pk_live_1", "not-a-key", false, null, null));
        assertEquals(new StripeProcessor("pk_live_1", "rk_live_9", false, null, null).type(), ProcessorType.STRIPE);
        assertNull(StripeProcessor.keyModeProblem(null, true, "secret"));
        assertTrue(StripeProcessor.keyModeProblem("sk_live_1", true, "secret").contains("TEST-mode"));
        assertTrue(StripeProcessor.keyModeProblem("sk_test_1", false, "secret").contains("LIVE-mode"));
        assertTrue(StripeProcessor.keyModeProblem("pk_test_1", false, "publishable").contains("pk_live_"));
        assertTrue(StripeProcessor.keyModeProblem("AbC123", true, "publishable").contains("does not look like"));
        assertTrue(StripeProcessor.keyModeProblem("AbC123", true, "secret").contains("sk_ or rk_"));
    }

    /** The admin reads a wrong-mode key in their own language (review F5): the sentences are bundle keys. */
    @Test
    public void aKeyModeProblemSpeaksTheReadersLanguage() {
        final String spanish = TenancyFixtures.onSite(SiteContext.shared("keys.example.org"),
                Locale.forLanguageTag("es"), () -> StripeProcessor.keyModeProblem("sk_live_1", true, "secret"));
        assertTrue(spanish.contains("modo de prueba"), spanish);
        final String croatian = TenancyFixtures.onSite(SiteContext.shared("keys.example.org"),
                Locale.forLanguageTag("hr"), () -> StripeProcessor.keyModeProblem("pk_test_1", false, "publishable"));
        assertTrue(croatian.contains("javni"), croatian);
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
     * The allow-list at Stripe: an intent excludes every type Stripe knows that the config does not allow, keeping
     * {@code automatic_payment_methods} (the dashboard still turns methods on); a card is never excluded, and a
     * processor built without a list excludes nothing.
     */
    @Test
    public void anIntentExcludesEveryMethodTheConfigDoesNotAllow() {
        routes.put("/v1/payment_intents", new Canned(200, "{\"id\":\"pi_3\",\"object\":\"payment_intent\","
                + "\"client_secret\":\"pi_3_secret_x\",\"status\":\"requires_payment_method\"}"));
        new StripeProcessor(PK, SK, true, baseUrl, List.of("card", "link", "us_bank_account", "klarna"))
                .createOrder(payment(), "Rome - payment", "http://r", "http://c");
        final String form = lastSeen().form();
        assertTrue(form.contains("automatic_payment_methods[enabled]=true"), form);
        assertTrue(form.contains("=affirm"), form);
        assertTrue(form.contains("=afterpay_clearpay"), form);
        assertTrue(form.contains("=cashapp"), form);
        assertTrue(form.contains("excluded_payment_method_types"), form);
        assertFalse(form.contains("=klarna"), "allowed: " + form);
        assertFalse(form.contains("=us_bank_account"), form);
        assertFalse(form.contains("=card"), form);
        assertFalse(form.contains("&payment_method_types"), "methods are never pinned: " + form);

        processor().createOrder(payment(), "Rome - payment", "http://r", "http://c");
        assertFalse(lastSeen().form().contains("excluded_payment_method_types"), "no list, nothing excluded");
        assertTrue(StripeProcessor.allowing(PK, SK, true, List.of("card")).excludedTypes().stream()
                .anyMatch(type -> "us_bank_account".equals(type.getValue())));
    }

    /**
     * A payment started for ONE method (the web pages' step 1, docs/payments.md, "Choosing the method before the
     * payment starts") excludes every other type Stripe knows, the card included, whatever the config allows: the
     * bank step's intent offers the bank debit alone, the card step's the card (its wallets ride on it). Link is never
     * on Stripe's excludable list. Read off the params, no network; methods are still never pinned.
     */
    @Test
    public void aPaymentStartedForOneMethodExcludesEveryOtherTheCardIncluded() {
        final StripeProcessor stripe = new StripeProcessor(PK, SK, true, baseUrl,
                List.of("card", "link", "us_bank_account", "klarna"));
        final Payment bank = payment();
        bank.setAllowedMethodTypes(PricedMethod.BANK.pickedNames());
        final PaymentIntentCreateParams bankIntent = stripe.intentParams(bank, "Rome - payment");
        assertTrue(bankIntent.getAutomaticPaymentMethods().getEnabled());
        final List<PaymentIntentCreateParams.ExcludedPaymentMethodType> bankExcludes =
                bankIntent.getExcludedPaymentMethodTypes();
        assertTrue(bankExcludes.contains(PaymentIntentCreateParams.ExcludedPaymentMethodType.CARD), "no card");
        assertTrue(bankExcludes.contains(PaymentIntentCreateParams.ExcludedPaymentMethodType.KLARNA),
                "nor Klarna, which the config allows");
        assertFalse(bankExcludes.contains(PaymentIntentCreateParams.ExcludedPaymentMethodType.US_BANK_ACCOUNT));

        final Payment card = payment();
        card.setAllowedMethodTypes(PricedMethod.CARD.pickedNames());
        final List<PaymentIntentCreateParams.ExcludedPaymentMethodType> cardExcludes =
                stripe.intentParams(card, "Rome - payment").getExcludedPaymentMethodTypes();
        assertFalse(cardExcludes.contains(PaymentIntentCreateParams.ExcludedPaymentMethodType.CARD), "the card");
        assertTrue(cardExcludes.contains(PaymentIntentCreateParams.ExcludedPaymentMethodType.US_BANK_ACCOUNT));
        assertTrue(cardExcludes.contains(PaymentIntentCreateParams.ExcludedPaymentMethodType.KLARNA));
        assertEquals(stripe.excludedTypes(payment()), stripe.excludedTypes(), "no list of its own: the config's");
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

    /**
     * Step 1's rows are what Stripe says the intent offers (docs/payments.md, "Step 1 lists Stripe's methods"): the
     * created order carries the intent's computed {@code payment_method_types} as they came, and none when Stripe
     * said nothing. Nothing is canceled or refused at the start any more: what is not offered is simply not a row.
     */
    @Test
    public void theCreatedOrderCarriesWhatTheIntentOffers() {
        routes.put("/v1/payment_intents", new Canned(200, "{\"id\":\"pi_n\",\"object\":\"payment_intent\","
                + "\"client_secret\":\"pi_n_secret_x\",\"status\":\"requires_payment_method\","
                + "\"payment_method_types\":[\"card\",\"link\",\"us_bank_account\"]}"));
        final PaymentProcessor.CreatedOrder offered = processor().createOrder(payment(), "d", "http://r", "http://c");
        assertEquals(offered.orderRef(), "pi_n");
        assertEquals(offered.inline().offeredTypes(), List.of("card", "link", "us_bank_account"));
        assertEquals(offered.inline().scriptUrl(), PaymentProcessor.CreatedOrder.Inline.STRIPE_JS);
        assertEquals(lastSeen().method(), "POST", "created, and nothing canceled after");

        routes.put("/v1/payment_intents", new Canned(200, "{\"id\":\"pi_o\",\"object\":\"payment_intent\","
                + "\"client_secret\":\"pi_o_secret_x\",\"status\":\"requires_payment_method\"}"));
        final PaymentProcessor.CreatedOrder silent = processor().createOrder(payment(), "d", "http://r", "http://c");
        assertTrue(silent.inline().offeredTypes() == null || silent.inline().offeredTypes().isEmpty(),
                "Stripe said nothing: " + silent.inline().offeredTypes());
    }

    /**
     * Step 1's pick at Stripe: the amount AND every type Stripe lets an intent exclude other than the ones kept, so
     * the form offers only the pick. Each pick sends the whole list again (Stripe REPLACES it on an update), so a
     * second pick after going back un-excludes the first; a plain re-price still sends the amount alone.
     */
    @Test
    public void narrowingSendsTheAmountAndExcludesEveryTypeNotKept() {
        routes.put("/v1/payment_intents/pi_open", new Canned(200,
                intent("pi_open", "requires_payment_method", 0L, "usd") + "}"));
        assertEquals(processor().narrow("pi_open", 2017L, List.of("us_bank_account")),
                PaymentProcessor.Repriced.REPRICED);
        final Seen bank = lastSeen();
        assertEquals(bank.method(), "POST");
        assertTrue(bank.path().endsWith("/v1/payment_intents/pi_open"));
        assertTrue(bank.form().startsWith("amount=2017"), bank.form());
        final List<String> excluded = excludedIn(bank.form());
        assertFalse(excluded.contains("us_bank_account"), "the pick is kept: " + excluded);
        assertTrue(excluded.containsAll(List.of("card", "klarna", "affirm", "cashapp")), excluded.toString());
        assertFalse(excluded.contains("link"), "Stripe cannot exclude Link: " + excluded);

        assertEquals(processor().narrow("pi_open", 2124L, List.of("card")), PaymentProcessor.Repriced.REPRICED);
        final List<String> card = excludedIn(lastSeen().form());
        assertFalse(card.contains("card"), card.toString());
        assertTrue(card.contains("us_bank_account"), "the first pick's method is excluded now: " + card);
        assertEquals(card.size(), excluded.size(), "the whole list, replaced, never added to");

        assertEquals(processor().narrow("pi_open", 2124L, null), PaymentProcessor.Repriced.REPRICED);
        assertTrue(excludedIn(lastSeen().form()).contains("card"), "keeping nothing excludes everything excludable");
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> processor().narrow("pi_open", 0L, List.of("card")));
        assertThrows(PaymentProcessor.ProcessorException.class,
                () -> processor().narrow("pi_missing", 5L, List.of("card")));
    }

    /** The values of an update's {@code excluded_payment_method_types[n]} fields, in the order sent. */
    private static List<String> excludedIn(final String form) {
        return Arrays.stream(form.split("&")).filter(field -> field.startsWith("excluded_payment_method_types"))
                .map(field -> field.substring(field.indexOf('=') + 1)).toList();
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

    /**
     * A succeeded charge with no fee yet is read again, briefly, only for a payment that waits for its fee (the payer
     * covers fees); an organization-pays capture is answered from the one read.
     */
    @Test
    public void onlyAPaymentThatWaitsForItsFeeReadsAgainForIt() {
        routes.put("/v1/payment_intents/pi_wait", new Canned(200, intent("pi_wait", "succeeded", 100L, "usd")
                + "}"));
        final int before = seenCount();
        assertTrue(processor().capture("pi_wait", false).actualFeeCents().isEmpty());
        assertEquals(seenCount() - before, 1, "one read, no pauses");
        final int waited = seenCount();
        assertTrue(processor().capture("pi_wait", true).actualFeeCents().isEmpty());
        assertEquals(seenCount() - waited, 3, "the read and its two re-reads");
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
        routes.put("/v1/payment_intents/pi_held", new Canned(200, intent("pi_held", "requires_capture", 0L, "usd")
                + "}"));
        assertNull(processor().capture("pi_held").next(), "a manual-capture hold owes the payer nothing");
    }

    @Test
    public void aBankAccountWaitingOnMicroDepositsNamesTheHostedPageAndTheDate() {
        routes.put("/v1/payment_intents/pi_md", new Canned(200, intent("pi_md", "requires_action", 0L, "usd")
                + ",\"next_action\":{\"type\":\"verify_with_microdeposits\",\"verify_with_microdeposits\":{"
                + "\"arrival_date\":1765411200,\"hosted_verification_url\":\"https://payments.stripe.com/"
                + "microdeposit/pacs_test\",\"microdeposit_type\":\"descriptor_code\"}}}"));
        final PaymentProcessor.CaptureResult waiting = processor().capture("pi_md");
        assertEquals(waiting.status(), PaymentProcessor.CaptureResult.Status.PENDING);
        assertFalse(waiting.isSettling());
        assertEquals(waiting.next().kind(), PaymentProcessor.NextStep.Kind.VERIFY_BANK);
        assertEquals(waiting.next().url(), "https://payments.stripe.com/microdeposit/pacs_test");
        assertEquals(waiting.next().depositsBy(), java.time.LocalDate.of(2025, 12, 11));
        assertEquals(waiting.next().microdepositType(), "descriptor_code");

        routes.put("/v1/payment_intents/pi_md2", new Canned(200, intent("pi_md2", "requires_action", 0L, "usd")
                + ",\"next_action\":{\"type\":\"verify_with_microdeposits\",\"verify_with_microdeposits\":{"
                + "\"hosted_verification_url\":\"https://x\",\"microdeposit_type\":\"amounts\"}}}"));
        final PaymentProcessor.NextStep amounts = processor().capture("pi_md2").next();
        assertNull(amounts.depositsBy(), "no arrival date: the page says 1 to 2 business days");
        assertEquals(amounts.microdepositType(), "amounts");
    }

    @Test
    public void anyOtherActionIsUnfinishedAndAReturnedDeclineSaysWhy() {
        routes.put("/v1/payment_intents/pi_3ds", new Canned(200, intent("pi_3ds", "requires_action", 0L, "usd")
                + ",\"next_action\":{\"type\":\"use_stripe_sdk\"}}"));
        assertEquals(processor().capture("pi_3ds").next().kind(), PaymentProcessor.NextStep.Kind.UNFINISHED,
                "only micro-deposits outlive the return; anything else was left unfinished");
        routes.put("/v1/payment_intents/pi_bare", new Canned(200, intent("pi_bare", "requires_action", 0L, "usd")
                + "}"));
        assertEquals(processor().capture("pi_bare").next().kind(), PaymentProcessor.NextStep.Kind.UNFINISHED);
        routes.put("/v1/payment_intents/pi_conf", new Canned(200, intent("pi_conf", "requires_confirmation", 0L,
                "usd") + "}"));
        assertEquals(processor().capture("pi_conf").next().kind(), PaymentProcessor.NextStep.Kind.UNFINISHED);

        routes.put("/v1/payment_intents/pi_new", new Canned(200, intent("pi_new", "requires_payment_method", 0L,
                "usd") + "}"));
        assertEquals(processor().capture("pi_new").next().kind(), PaymentProcessor.NextStep.Kind.UNFINISHED,
                "nothing ever confirmed");
        routes.put("/v1/payment_intents/pi_no", new Canned(200, intent("pi_no", "requires_payment_method", 0L,
                "usd") + ",\"last_payment_error\":{\"code\":\"card_declined\",\"message\":\"Your card was "
                + "declined.\"}}"));
        final PaymentProcessor.NextStep declined = processor().capture("pi_no").next();
        assertEquals(declined.kind(), PaymentProcessor.NextStep.Kind.DECLINED);
        assertEquals(declined.declineMessage(), "Your card was declined.");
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

        final StripeProcessor unreachable = new StripeProcessor(PK, SK, true, "http://127.0.0.1:1", null);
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

        // A bank account still waiting on micro-deposits has moved no money: "Cancel and pay another way" releases it.
        routes.put("/v1/payment_intents/pi_md", new Canned(200, intent("pi_md", "requires_action", 0L, "usd")
                + ",\"next_action\":{\"type\":\"verify_with_microdeposits\"}}"));
        routes.put("/v1/payment_intents/pi_md/cancel", new Canned(200, intent("pi_md", "canceled", 0L, "usd")
                + "}"));
        assertEquals(processor().cancel("pi_md"), PaymentProcessor.OrderState.OPEN);
        assertTrue(lastSeen().path().endsWith("/v1/payment_intents/pi_md/cancel"));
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
        assertEquals(new StripeProcessor(PK, SK, true, "http://127.0.0.1:1", null).cancel("pi_x"),
                PaymentProcessor.OrderState.UNKNOWN, "an unreachable Stripe is never read as released");
    }

    /**
     * The account's enabled methods are its DEFAULT configuration's {@code available} ones, priced methods only, read
     * once and kept: a second ask costs Stripe nothing. A failure answers null and is kept too, for a minute.
     */
    @Test
    public void theEnabledMethodsAreTheDefaultConfigurationsAvailableOnes() {
        routes.put("/v1/payment_method_configurations", new Canned(200, "{\"object\":\"list\",\"data\":["
                + "{\"id\":\"pmc_child\",\"object\":\"payment_method_configuration\",\"is_default\":false,"
                + "\"card\":{\"available\":true},\"affirm\":{\"available\":true}},"
                + "{\"id\":\"pmc_1\",\"object\":\"payment_method_configuration\",\"is_default\":true,"
                + "\"active\":true,\"card\":{\"available\":true},\"link\":{\"available\":true},"
                + "\"us_bank_account\":{\"available\":true},\"klarna\":{\"available\":true},"
                + "\"affirm\":{\"available\":false},\"zip\":{\"available\":true},"
                + "\"afterpay_clearpay\":{\"available\":false},\"amazon_pay\":{\"available\":true},"
                + "\"cashapp\":{\"available\":true}}],\"has_more\":false}"));
        final StripeProcessor stripe = processor();
        assertEquals(stripe.enabledTypes(), List.of("card", "link", "us_bank_account", "klarna", "zip"),
                "the default's, priced methods only, in PricedMethod's order");
        assertEquals(lastSeen().method(), "GET");
        assertEquals(lastSeen().path(), "/v1/payment_method_configurations");
        assertEquals(lastSeen().auth(), "Bearer " + SK);
        final int asked = seenCount();
        assertEquals(stripe.enabledTypes(), List.of("card", "link", "us_bank_account", "klarna", "zip"));
        assertEquals(seenCount(), asked, "kept: Stripe is not asked again");

        routes.put("/v1/payment_method_configurations", new Canned(200, "{\"object\":\"list\",\"data\":["
                + "{\"id\":\"pmc_child\",\"object\":\"payment_method_configuration\",\"is_default\":false,"
                + "\"card\":{\"available\":true}}],\"has_more\":false}"));
        assertNull(processor().enabledTypes(), "no default configuration says nothing");
    }

    /** Every priced method is mapped to its own entry of the configuration, and only priced ones are answered. */
    @Test
    public void everyPricedMethodIsReadFromItsOwnEntry() {
        final List<String> priced = Arrays.stream(PricedMethod.values()).filter(PricedMethod::priced)
                .map(PricedMethod::type).toList();
        final String entries = Arrays.stream(PricedMethod.values())
                .map(method -> "\"" + method.type() + "\":{\"available\":true}")
                .collect(Collectors.joining(","));
        routes.put("/v1/payment_method_configurations", new Canned(200, "{\"object\":\"list\",\"data\":["
                + "{\"id\":\"pmc_1\",\"object\":\"payment_method_configuration\",\"is_default\":true,"
                + entries + "}],\"has_more\":false}"));
        assertEquals(processor().enabledTypes(), priced, "Amazon Pay and Cash App Pay are not priced");
    }

    /**
     * The enabled-methods read is keyed and aimed like every other request (the shared builder) and differs only in
     * its three limits: it fails fast into the card's figures instead of waiting out the SDK's defaults.
     */
    @Test
    public void theEnabledMethodsReadSharesTheKeyAndBaseUrlAndFailsFast() {
        final RequestOptions options = processor().enabledReadOptions();
        assertEquals(((BearerTokenAuthenticator) options.getAuthenticator()).getApiKey(), SK);
        assertEquals(options.getBaseUrl(), baseUrl);
        assertEquals(options.getConnectTimeout(), Integer.valueOf(2_000));
        assertEquals(options.getReadTimeout(), Integer.valueOf(3_000));
        assertEquals(options.getMaxNetworkRetries(), Integer.valueOf(0));
        assertNull(options.getIdempotencyKey(), "a read needs none");
        assertNull(new StripeProcessor(PK, SK, true, null, null).enabledReadOptions().getBaseUrl(),
                "no base URL set means the SDK's own, api.stripe.com");
    }

    @Test
    public void anEnabledMethodsReadThatFailsAnswersNullAndIsKept() {
        routes.put("/v1/payment_method_configurations", new Canned(403, "{\"error\":{\"type\":"
                + "\"invalid_request_error\",\"message\":\"The provided key does not have the required "
                + "permissions\"}}"));
        final StripeProcessor stripe = processor();
        assertNull(stripe.enabledTypes());
        final int asked = seenCount();
        assertNull(stripe.enabledTypes());
        assertEquals(seenCount(), asked, "a failure is kept too, so an outage costs one call a minute");
    }

    /** The account behind a key, for the key-change guard; a rejected key answers why instead. */
    @Test
    public void theAccountBehindAKey() {
        routes.put("/v1/account", new Canned(200, "{\"id\":\"acct_123\",\"object\":\"account\"}"));
        assertEquals(StripeProcessor.accountOf(SK, baseUrl).accountId(), "acct_123");
        assertEquals(lastSeen().auth(), "Bearer " + SK);
        routes.put("/v1/account", new Canned(401, "{\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"Invalid API Key provided\"}}"));
        final ProcessorPing.AccountRead rejected = StripeProcessor.accountOf(SK, baseUrl);
        assertTrue(!rejected.known() && rejected.problem().contains("rejected"), String.valueOf(rejected));
    }

    /** An intent this key can read is its account's; Stripe's resource_missing is another account's. */
    @Test
    public void whetherAKeySeesAnIntent() {
        routes.put("/v1/payment_intents/pi_1", new Canned(200, intent("pi_1", "processing", 0L, "usd") + "}"));
        assertEquals(StripeProcessor.intentOf(SK, "pi_1", baseUrl), ProcessorPing.IntentRead.FOUND);
        assertEquals(StripeProcessor.intentOf(SK, "pi_2", baseUrl), ProcessorPing.IntentRead.MISSING,
                "the fake's default is Stripe's own resource_missing");
        routes.put("/v1/payment_intents/pi_3", new Canned(400, "{\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"bad\"}}"));
        assertEquals(StripeProcessor.intentOf(SK, "pi_3", baseUrl), ProcessorPing.IntentRead.UNKNOWN);
        routes.put("/v1/payment_intents/pi_4", new Canned(401, "{\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"Invalid API Key provided\"}}"));
        assertEquals(StripeProcessor.intentOf(SK, "pi_4", baseUrl), ProcessorPing.IntentRead.UNKNOWN);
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

    /**
     * The fee read behind {@code charge.updated}: the intent's latest charge's balance transaction, read with the
     * organization's own key and the balance transaction expanded. Not posted yet, no charge, a 404 or an outage are
     * all "unknown", never a zero fee.
     */
    @Test
    public void theFeeReadIsTheLatestChargesBalanceTransactionAndUnknownWithoutOne() {
        routes.put("/v1/payment_intents/pi_fee", new Canned(200, intent("pi_fee", "succeeded", 10000L, "usd")
                + ",\"latest_charge\":{\"id\":\"ch_1\",\"object\":\"charge\",\"balance_transaction\":"
                + "{\"id\":\"txn_1\",\"object\":\"balance_transaction\",\"fee\":320}}}"));
        assertEquals(processor().feeCents("pi_fee").getAsLong(), 320L);
        final Seen sent = lastSeen();
        assertEquals(sent.method(), "GET");
        assertTrue(sent.path().endsWith("/v1/payment_intents/pi_fee"));
        assertTrue(sent.auth().contains(SK), "the organization's own key");

        routes.put("/v1/payment_intents/pi_unposted", new Canned(200, intent("pi_unposted", "succeeded", 10000L,
                "usd") + ",\"latest_charge\":{\"id\":\"ch_2\",\"object\":\"charge\",\"balance_transaction\":null}}"));
        assertTrue(processor().feeCents("pi_unposted").isEmpty(), "not posted yet = unknown");
        routes.put("/v1/payment_intents/pi_nocharge", new Canned(200, intent("pi_nocharge", "succeeded", 1L, "usd")
                + "}"));
        assertTrue(processor().feeCents("pi_nocharge").isEmpty(), "no charge = unknown, never zero");
        assertTrue(processor().feeCents("pi_missing").isEmpty(), "a 404 from Stripe is unknown");
        routes.put("/v1/payment_intents/pi_down", new Canned(500, "{\"error\":{\"message\":\"down\"}}"));
        assertTrue(processor().feeCents("pi_down").isEmpty());
        assertTrue(processor().feeCents(" ").isEmpty());
        assertTrue(processor().feeCents(null).isEmpty());
        assertTrue(new FakeProcessor().feeCents("pi_fee").isEmpty(), "a kind with no fee read answers unknown");
    }

    /**
     * A re-price sends the amount and nothing else, whatever method it is for. Narrowing the methods
     * ({@code allowed_payment_method_types}) is refused by Stripe with a 400 on an intent created with
     * automatic payment methods, so the bank price is guarded at capture instead, never here.
     */
    @Test
    public void rePricingSendsOnlyTheAmountAndRefusalsThrow() {
        routes.put("/v1/payment_intents/pi_open", new Canned(200,
                intent("pi_open", "requires_payment_method", 0L, "usd")
                        + ",\"payment_method_types\":[\"card\",\"link\",\"us_bank_account\"]}"));
        assertEquals(processor().reprice("pi_open", 2124L), PaymentProcessor.Repriced.REPRICED);
        final Seen sent = lastSeen();
        assertEquals(sent.method(), "POST");
        assertTrue(sent.path().endsWith("/v1/payment_intents/pi_open"));
        assertEquals(sent.form(), "amount=2124", "no method narrowing, no metadata");

        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice("pi_missing", 5L));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice("pi_open", 0L));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice(null, 5L));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice(" ", 5L));
        scripted.put("POST /v1/payment_intents/pi_open", new ArrayDeque<>(List.of(new Canned(400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"too late\"}}"))));
        assertThrows(PaymentProcessor.ProcessorException.class, () -> processor().reprice("pi_open", 2017L));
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
        assertNull(processor().capture("pi_plain").paidBy());
    }

    /**
     * "Paid with" (S4): the same charge read carries a card's brand, last four and wallet, a bank debit's bank and last
     * four, and Klarna's kind alone.
     */
    @Test
    public void theCaptureCarriesWhatPaidFromTheChargesMethodDetails() {
        routes.put("/v1/payment_intents/pi_visa", new Canned(200, charged("pi_visa",
                "{\"type\":\"card\",\"card\":{\"brand\":\"visa\",\"last4\":\"4242\","
                        + "\"wallet\":{\"type\":\"apple_pay\"}}}")));
        assertEquals(processor().capture("pi_visa").paidBy(),
                new Payment.PaidBy("card", "visa", "4242", "apple_pay", null));
        routes.put("/v1/payment_intents/pi_amex", new Canned(200, charged("pi_amex",
                "{\"type\":\"card\",\"card\":{\"brand\":\"amex\",\"last4\":\"0005\"}}")));
        assertEquals(processor().capture("pi_amex").paidBy(), new Payment.PaidBy("card", "amex", "0005", null, null));
        routes.put("/v1/payment_intents/pi_bank", new Canned(200, charged("pi_bank",
                "{\"type\":\"us_bank_account\",\"us_bank_account\":{\"bank_name\":\"STRIPE TEST BANK\","
                        + "\"last4\":\"6789\"}}")));
        assertEquals(processor().capture("pi_bank").paidBy(),
                new Payment.PaidBy("us_bank_account", null, "6789", null, "STRIPE TEST BANK"));
        routes.put("/v1/payment_intents/pi_klarna", new Canned(200, charged("pi_klarna",
                "{\"type\":\"klarna\",\"klarna\":{}}")));
        assertEquals(processor().capture("pi_klarna").paidBy(), Payment.PaidBy.ofType("klarna"));
        assertEquals(processor().capture("pi_klarna").methodType(), "klarna");
    }

    /**
     * A Link charge is judged by its fee: a capture read before its balance transaction is posted (automatic async
     * capture) completes with no fee, and PaymentCommands waits where the fee decides; the next read carries it.
     */
    @Test
    public void aLinkCaptureCarriesItsFeeOnceStripePostsIt() {
        final String link = "{\"type\":\"link\",\"link\":{\"country\":\"US\","
                + "\"funding_source_group\":\"lfsg_004\"}}";
        routes.put("/v1/payment_intents/pi_link", new Canned(200, charged("pi_link", link)));
        final PaymentProcessor.CaptureResult early = processor().capture("pi_link");
        assertEquals(early.status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        assertTrue(early.actualFeeCents().isEmpty(), "not posted yet: PaymentCommands decides whether to wait");
        routes.put("/v1/payment_intents/pi_link", new Canned(200, intent("pi_link", "succeeded", 2160L, "usd")
                + ",\"latest_charge\":{\"id\":\"ch_1\",\"object\":\"charge\",\"payment_method_details\":"
                + link + ",\"balance_transaction\":{\"id\":\"txn_1\",\"object\":\"balance_transaction\","
                + "\"fee\":159}}}"));
        final PaymentProcessor.CaptureResult done = processor().capture("pi_link");
        assertEquals(done.status(), PaymentProcessor.CaptureResult.Status.COMPLETED);
        assertEquals(done.actualFeeCents().getAsLong(), 159L);
        assertEquals(done.methodType(), "link");
    }

    /** A succeeded intent whose charge carries {@code details} as its payment method details. */
    private static String charged(final String id, final String details) {
        return intent(id, "succeeded", 2160L, "usd") + ",\"latest_charge\":{\"id\":\"ch_1\",\"object\":\"charge\","
                + "\"payment_method_details\":" + details + "}}";
    }

    /**
     * Check endpoint and Go live: Stripe must list an ENABLED endpoint whose URL is this config's (on any host) and
     * that sends every event the app needs, or all events.
     */
    @Test
    public void theWebhookCheckFindsThisConfigsEnabledEndpointWithItsEvents() {
        final String all = "\"payment_intent.succeeded\",\"payment_intent.processing\","
                + "\"payment_intent.payment_failed\",\"payment_intent.canceled\",\"charge.refunded\","
                + "\"charge.refund.updated\",\"charge.updated\"";
        routes.put("/v1/webhook_endpoints", new Canned(200, endpoints(
                endpoint("https://other.example/api/webhooks/stripe/cfg-2", "enabled", all))));
        assertTrue(StripeProcessor.webhookEndpointProblem(SK, true, "cfg-1", baseUrl).contains("no test-mode"),
                "another config's endpoint is not this one's");
        assertEquals(lastSeen().method(), "GET");
        assertTrue(lastSeen().auth().endsWith(SK), "asked with the set's own key");

        routes.put("/v1/webhook_endpoints", new Canned(200, endpoints(
                endpoint("https://a.example/api/webhooks/stripe/cfg-1", "disabled", all))));
        assertTrue(StripeProcessor.webhookEndpointProblem(SK, true, "cfg-1", baseUrl).contains("disabled"));

        routes.put("/v1/webhook_endpoints", new Canned(200, endpoints(
                endpoint("https://a.example/api/webhooks/stripe/cfg-1", "enabled",
                        "\"payment_intent.succeeded\",\"charge.refunded\""))));
        final String missing = StripeProcessor.webhookEndpointProblem(SK, true, "cfg-1", baseUrl);
        assertTrue(missing.contains("payment_intent.processing") && missing.contains("payment_intent.canceled")
                && missing.contains("charge.updated") && !missing.contains("charge.refunded"), missing);

        // The guides ask for seven events; an endpoint sending all but charge.refund.updated once passed this check.
        routes.put("/v1/webhook_endpoints", new Canned(200, endpoints(
                endpoint("https://a.example/api/webhooks/stripe/cfg-1", "enabled",
                        all.replace("\"charge.refund.updated\",", "")))));
        final String noRefundUpdates = StripeProcessor.webhookEndpointProblem(SK, true, "cfg-1", baseUrl);
        assertTrue(noRefundUpdates != null && noRefundUpdates.contains("charge.refund.updated")
                && !noRefundUpdates.contains("charge.refunded") && !noRefundUpdates.contains("charge.updated"),
                noRefundUpdates);

        routes.put("/v1/webhook_endpoints", new Canned(200, endpoints(
                endpoint("https://a.example/api/webhooks/stripe/cfg-1", "enabled", "\"payment_intent.succeeded\""),
                endpoint("https://b.example/api/webhooks/stripe/cfg-1", "enabled", all))));
        assertNull(StripeProcessor.webhookEndpointProblem(SK, true, "cfg-1", baseUrl), "one good endpoint is enough");
        routes.put("/v1/webhook_endpoints", new Canned(200, endpoints(
                endpoint("https://a.example/api/webhooks/stripe/cfg-1", "enabled", "\"*\""))));
        assertNull(StripeProcessor.webhookEndpointProblem(SK, true, "cfg-1", baseUrl), "all events");

        assertTrue(StripeProcessor.webhookEndpointProblem(SK, false, "cfg-1", baseUrl).contains("LIVE-mode"),
                "a test key cannot check the live endpoint");
        routes.put("/v1/webhook_endpoints", new Canned(401,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"bad key\"}}"));
        assertTrue(StripeProcessor.webhookEndpointProblem(SK, true, "cfg-1", baseUrl).contains("rejected"));
    }

    private static String endpoints(final String... items) {
        return "{\"object\":\"list\",\"url\":\"/v1/webhook_endpoints\",\"has_more\":false,\"data\":["
                + String.join(",", items) + "]}";
    }

    private static String endpoint(final String url, final String status, final String events) {
        return "{\"id\":\"we_1\",\"object\":\"webhook_endpoint\",\"url\":\"" + url + "\",\"status\":\""
                + status + "\",\"enabled_events\":[" + events + "]}";
    }
}
