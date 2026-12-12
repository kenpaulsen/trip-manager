package org.paulsens.trip.pay;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class ProcessorPingTest {

    @Test
    public void fakeAlwaysPassesAndUnbuiltTypesSaySoHonestly() {
        final ProcessorPing ping = new ProcessorPing();
        assertNull(ping.ping(config(ProcessorType.FAKE), false, null));
        assertEquals(ping.ping(config(ProcessorType.ZEFFY), false, null), "ZEFFY is not supported yet.");
        assertTrue(ping.ping(null, false, null).contains("Unknown"));
        assertTrue(ping.ping(new PaymentProcessorConfig(), false, null).contains("Unknown"));
    }

    @Test
    public void stripeChecksTheKeyBeforeTouchingTheNetwork() {
        final ProcessorPing ping = new ProcessorPing(Mockito.mock(HttpClient.class), "http://127.0.0.1:1");
        assertTrue(ping.ping(config(ProcessorType.STRIPE), false, " ").contains("No secret key"));
        assertTrue(ping.ping(config(ProcessorType.STRIPE), true, "").contains("(sandbox)"));
        assertTrue(ping.ping(config(ProcessorType.STRIPE), false, "sk_test_1").contains("LIVE-mode"),
                "a live config's own set must hold a live key");
        assertTrue(ping.ping(config(ProcessorType.STRIPE), true, "sk_live_1").contains("TEST-mode"),
                "the sandbox set must hold a test key");
        final PaymentProcessorConfig sandboxMode = config(ProcessorType.STRIPE);
        sandboxMode.setMode(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        assertTrue(ping.ping(sandboxMode, false, "sk_test_1").contains("LIVE-mode"),
                "the live set is live keys whatever the mode: Sandbox mode no longer means test keys there");
        assertTrue(ping.ping(sandboxMode, false, "sk_live_1").contains("Could not reach"),
                "a well-formed key goes to the network (here: a closed port)");
    }

    /**
     * A Stripe config saves with only one set's publishable key, and the checkout refuses the set without one: Test
     * names it rather than answering success on the secret alone (review, 2026-11-24).
     */
    @Test
    public void stripeTestNamesAMissingPublishableKey() {
        final ProcessorPing ping = new ProcessorPing(Mockito.mock(HttpClient.class), "http://127.0.0.1:1");
        final PaymentProcessorConfig sandboxOnly = config(ProcessorType.STRIPE);
        sandboxOnly.setPublicConfig(Map.of());
        assertTrue(ping.ping(sandboxOnly, false, "sk_live_1").contains("No publishable key stored."));
        assertTrue(ping.ping(sandboxOnly, true, "sk_test_1").contains("Could not reach"),
                "the sandbox set has its key and goes on to the network");
        final PaymentProcessorConfig liveOnly = config(ProcessorType.STRIPE);
        liveOnly.setSandboxPublicConfig(Map.of("clientId", " "));
        assertTrue(ping.ping(liveOnly, true, "sk_test_1").contains("No publishable key stored (sandbox)."));
    }

    @Test
    public void payPalRefusesWithoutCredentialsBeforeTouchingTheNetwork() {
        final ProcessorPing ping = new ProcessorPing(Mockito.mock(HttpClient.class));
        final PaymentProcessorConfig noId = config(ProcessorType.PAYPAL);
        noId.getPublicConfig().clear();
        assertTrue(ping.ping(noId, false, "secret").contains("No client id"));

        assertTrue(ping.ping(config(ProcessorType.PAYPAL), false, "  ").contains("No client secret"));
        final PaymentProcessorConfig noSandboxSet = config(ProcessorType.PAYPAL);
        noSandboxSet.getSandboxPublicConfig().clear();
        assertTrue(ping.ping(noSandboxSet, true, "secret").contains("No client id"),
                "The sandbox check reads the SANDBOX credential set");
    }

    @Test
    public void payPalOutcomesMapToMessages() throws Exception {
        assertNull(pingWithStatus(200, false), "200 means the credentials authenticate");
        assertTrue(pingWithStatus(401, false).contains("HTTP 401"));

        final HttpClient broken = Mockito.mock(HttpClient.class);
        Mockito.when(broken.send(ArgumentMatchers.any(), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new IOException("no route"));
        assertTrue(new ProcessorPing(broken).ping(config(ProcessorType.PAYPAL), false, "secret")
                .contains("Could not reach PayPal"));
    }

    @Test
    public void theKeySetAloneHowEverTheModePicksTheEndpoint() throws Exception {
        final HttpClient http = Mockito.mock(HttpClient.class);
        final HttpResponse<String> ok = response(200);
        final ArgumentCaptor<HttpRequest> sent = ArgumentCaptor.forClass(HttpRequest.class);
        Mockito.when(http.send(sent.capture(), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(ok);
        final ProcessorPing ping = new ProcessorPing(http);

        final PaymentProcessorConfig live = config(ProcessorType.PAYPAL);
        assertNull(ping.ping(live, false, "secret"));
        assertEquals(sent.getValue().uri().toString(), ProcessorPing.PAYPAL_LIVE);

        final PaymentProcessorConfig sandboxMode = config(ProcessorType.PAYPAL);
        sandboxMode.setMode(PaymentProcessorConfig.ProcessorMode.SANDBOX);
        assertNull(ping.ping(sandboxMode, false, "secret"));
        assertEquals(sent.getValue().uri().toString(), ProcessorPing.PAYPAL_LIVE,
                "the live set tests against the live endpoint even while the config is in Sandbox");

        assertNull(ping.ping(live, true, "secret"));
        assertEquals(sent.getValue().uri().toString(), ProcessorPing.PAYPAL_SANDBOX,
                "the test set uses the sandbox endpoint");
    }

    /**
     * The local stand-in (the suite runs in local mode): a {@code fake} secret is answered without the network,
     * after the checks that need none, so a wrong-mode fake still fails; a real-looking key still goes out.
     */
    @Test
    public void aFakeKeyIsAnsweredLocallyAfterTheOfflineChecks() {
        final HttpClient http = Mockito.mock(HttpClient.class);
        final ProcessorPing ping = new ProcessorPing(http, "http://127.0.0.1:1");
        assertTrue(ProcessorPing.isLocalFake("sk_live_fake1"));
        assertTrue(ProcessorPing.isLocalFake("fakeSecret"));
        assertTrue(!ProcessorPing.isLocalFake("sk_live_realfake") && !ProcessorPing.isLocalFake(null));
        assertNull(ping.ping(config(ProcessorType.STRIPE), false, "sk_live_fake1"));
        assertTrue(ping.ping(config(ProcessorType.STRIPE), false, "sk_test_fake1").contains("LIVE-mode"));
        assertNull(ping.ping(config(ProcessorType.PAYPAL), false, "fakeSecret"));
        Mockito.verifyNoInteractions(http);

        final PaymentProcessorConfig stripe = config(ProcessorType.STRIPE);
        assertNull(ping.webhookEndpoint(stripe, true, "sk_test_fake1", true));
        assertTrue(ping.webhookEndpoint(stripe, true, "sk_test_fake1", false).contains("signing secret"));
        assertTrue(ping.webhookEndpoint(stripe, false, "", true).contains("No secret key"));
        assertTrue(ping.webhookEndpoint(stripe, false, "sk_test_fake1", true).contains("LIVE-mode"));
        assertTrue(ping.webhookEndpoint(stripe, false, "sk_live_1", true).contains("Could not reach"),
                "a real key asks Stripe (here: a closed port)");
        assertNull(ping.webhookEndpoint(config(ProcessorType.PAYPAL), false, "x", false), "only Stripe has webhooks");
    }

    private String pingWithStatus(final int status, final boolean sandbox) throws Exception {
        final HttpResponse<String> response = response(status);
        final HttpClient http = Mockito.mock(HttpClient.class);
        Mockito.when(http.send(ArgumentMatchers.any(),
                ArgumentMatchers.<HttpResponse.BodyHandler<String>>any())).thenReturn(response);
        return new ProcessorPing(http).ping(config(ProcessorType.PAYPAL), sandbox, "secret");
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(final int status) {
        final HttpResponse<String> response = Mockito.mock(HttpResponse.class);
        Mockito.when(response.statusCode()).thenReturn(status);
        Mockito.when(response.body()).thenReturn("{}");
        return response;
    }

    /**
     * The local stand-in's keys name their account offline, so the webtests can rotate within one account and paste
     * another's; a real-looking key goes to Stripe (here a closed port, so no account and the reason). Their intent
     * read is never needed and answers UNKNOWN.
     */
    @Test
    public void stripeAccountsOfTheLocalStandIn() {
        final ProcessorPing ping = new ProcessorPing(Mockito.mock(HttpClient.class), "http://127.0.0.1:1");
        assertEquals(ping.stripeAccount("sk_test_fake1").accountId(), "acct_fake");
        assertEquals(ping.stripeAccount("sk_live_fake9wxyz").accountId(), "acct_fake");
        assertEquals(ping.stripeAccount("sk_test_fakeB2").accountId(), "acct_fakeB");
        assertTrue(!ping.stripeAccount(" ").known() && ping.stripeAccount(null).problem() == null);
        final ProcessorPing.AccountRead offline = ping.stripeAccount("sk_test_real1");
        assertTrue(!offline.known() && offline.problem().contains("Could not reach"), String.valueOf(offline));
        assertEquals(ping.stripeIntent("sk_test_fake1", "pi_1"), ProcessorPing.IntentRead.UNKNOWN);
        assertEquals(ping.stripeIntent("sk_test_real1", " "), ProcessorPing.IntentRead.UNKNOWN);
        assertEquals(ping.stripeIntent("sk_test_real1", "pi_1"), ProcessorPing.IntentRead.UNKNOWN);
    }

    private static PaymentProcessorConfig config(final ProcessorType type) {
        return PaymentProcessorConfig.builder()
                .label("Test").type(type)
                .mode(PaymentProcessorConfig.ProcessorMode.LIVE)
                .publicConfig(Map.of("clientId", "live-id"))
                .sandboxPublicConfig(Map.of("clientId", "sandbox-id"))
                .build();
    }

    /**
     * OrgCommands builds a {@code new ProcessorPing()} per "Test connection" click and never closes it. The JDK
     * client starts an {@code HttpClient-N-SelectorManager} PLATFORM thread per instance that lives until GC, so a
     * per-instance client leaks one thread per click; the production client has to be shared.
     */
    @Test
    public void constructingManyPingsStartsAtMostOneSelectorManagerThread() {
        final int before = selectorManagerThreads().size();
        final List<ProcessorPing> pings = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            pings.add(new ProcessorPing());
        }
        final int after = selectorManagerThreads().size();
        assertTrue(after - before <= 1, "SelectorManager threads grew from " + before + " to " + after
                + " for " + pings.size() + " instances");
    }

    private static Set<String> selectorManagerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .filter(name -> name.contains("SelectorManager"))
                .collect(Collectors.toSet());
    }
}
