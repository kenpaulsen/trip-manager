package org.paulsens.trip.pay;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.Executors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;

/**
 * The "Test connection" button behind a processor config: proves the stored credentials actually
 * authenticate, without creating an order. PAYPAL does a real OAuth client-credentials exchange; STRIPE reads
 * the account balance with the secret key (after checking the key belongs to the right mode); FAKE always
 * succeeds (local mode); ZEFFY answers an honest "not supported yet" rather than a fake pass.
 */
@Slf4j
public class ProcessorPing {
    static final String PAYPAL_LIVE = "https://api-m.paypal.com/v1/oauth2/token";
    static final String PAYPAL_SANDBOX = "https://api-m.sandbox.paypal.com/v1/oauth2/token";
    /** A local stand-in key whose random part starts with this belongs to a second fake Stripe account. */
    private static final String OTHER_FAKE = "fakeB";

    /**
     * One client for the JVM. OrgCommands builds a {@code new ProcessorPing()} per "Test connection" click and never
     * closes it, and every JDK client owns an {@code HttpClient-N-SelectorManager} platform thread that lives until
     * GC, so a per-instance client leaked one thread per click. Response handling goes to virtual threads rather
     * than the JDK default cached platform pool.
     */
    private static final HttpClient SHARED = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    private final HttpClient http;
    private final String stripeBaseUrl;

    public ProcessorPing() {
        this(SHARED, null);
    }

    /** Test seam. */
    ProcessorPing(final HttpClient http) {
        this(http, null);
    }

    /**
     * Test seam: {@code stripeBaseUrl} points the Stripe SDK at a local fake (null = api.stripe.com). Public for the
     * page bean's tests in another package, which must never reach the real Stripe.
     */
    public ProcessorPing(final HttpClient http, final String stripeBaseUrl) {
        this.http = http;
        this.stripeBaseUrl = stripeBaseUrl;
    }

    /**
     * Null on success, otherwise a short human-readable failure (rendered in a growl SUMMARY).
     *
     * @param testSet test the config's TEST key set (the processor's test endpoints), else its LIVE set. The config's
     *                mode plays no part: each set always talks to its own endpoints ({@link KeySet}).
     */
    public String ping(final PaymentProcessorConfig config, final boolean testSet, final String clientSecret) {
        if (config == null || config.getType() == null) {
            return Text.get("feedback.orgCommands.noConfig");
        }
        return switch (config.getType()) {
            case FAKE -> null;
            case PAYPAL -> pingPayPal(config, KeySet.of(testSet), clientSecret);
            case STRIPE -> pingStripe(config, KeySet.of(testSet), clientSecret);
            case ZEFFY -> Text.get("server.processorPing.unsupportedType", config.getType().name());
            case OFFLINE -> Text.get("server.processorPing.offline");
        };
    }

    /**
     * Whether Stripe has this config's webhook endpoint in the set's mode, enabled, with the events the app needs
     * ({@link StripeProcessor#webhookEndpointProblem}). Null when it does, else why not. Only a STRIPE config has
     * webhooks; any other type answers null.
     *
     * @param hookSaved whether the set's signing secret is stored: required, since the endpoint is useless to us
     *                  without it, and the local stand-in's only evidence.
     */
    public String webhookEndpoint(final PaymentProcessorConfig config, final boolean testSet, final String secretKey,
            final boolean hookSaved) {
        if (config == null || config.getType() != ProcessorType.STRIPE) {
            return null;
        }
        if (secretKey == null || secretKey.isBlank()) {
            return testSet ? Text.get("server.processorPing.noSecretKeySandbox")
                    : Text.get("server.processorPing.noSecretKey");
        }
        if (!hookSaved) {
            return Text.get(testSet ? "server.processorPing.noSigningSecretTest"
                    : "server.processorPing.noSigningSecretLive");
        }
        if (isLocalFake(secretKey)) {
            return StripeProcessor.keyModeProblem(secretKey, testSet, "secret");
        }
        return StripeProcessor.webhookEndpointProblem(secretKey, testSet, config.getId().getValue(), stripeBaseUrl);
    }

    /**
     * The Stripe account behind a secret key: its id ({@code acct_...}), or null with the reason when Stripe could not
     * say (a rejected or restricted key, no network). The reason may be null.
     */
    public record AccountRead(String accountId, String problem) {
        /** Whether the account is known. */
        public boolean known() {
            return accountId != null && !accountId.isBlank();
        }
    }

    /** Whether a key can read a PaymentIntent: its account's (FOUND), another's (MISSING), or no answer. */
    public enum IntentRead {
        FOUND, MISSING, UNKNOWN
    }

    /**
     * The Stripe account behind {@code secretKey} ({@link AccountRead}). The local stand-in's keys answer without the
     * network: {@code acct_fakeB} for a random part starting {@code fakeB}, else {@code acct_fake}, so the
     * webtests can rotate a key within one account and paste another account's.
     */
    public AccountRead stripeAccount(final String secretKey) {
        if (secretKey == null || secretKey.isBlank()) {
            return new AccountRead(null, null);
        }
        if (isLocalFake(secretKey)) {
            return new AccountRead(secretKey.substring(secretKey.lastIndexOf('_') + 1).startsWith(OTHER_FAKE)
                    ? "acct_" + OTHER_FAKE : "acct_fake", null);
        }
        return StripeProcessor.accountOf(secretKey, stripeBaseUrl);
    }

    /**
     * Whether {@code secretKey} can read the PaymentIntent {@code orderRef} ({@link IntentRead}). The local stand-in's
     * keys never get here (their account is always known), so they answer UNKNOWN rather than invent an intent.
     */
    public IntentRead stripeIntent(final String secretKey, final String orderRef) {
        if (secretKey == null || secretKey.isBlank() || orderRef == null || orderRef.isBlank()
                || isLocalFake(secretKey)) {
            return IntentRead.UNKNOWN;
        }
        return StripeProcessor.intentOf(secretKey, orderRef, stripeBaseUrl);
    }

    /**
     * The local stand-in for the processors' own servers, so the webtests can walk Test, Check endpoint and Go live
     * offline: in local mode ONLY, a secret whose random part starts with {@code fake} ({@code sk_live_fake1}, a
     * PayPal secret {@code fake...}) is answered here, after the checks that need no network. Real keys, a
     * developer's own Stripe test keys included, still go to the processor.
     */
    static boolean isLocalFake(final String secret) {
        if (secret == null || !LocalMode.isLocal()) {
            return false;
        }
        final int lastUnderscore = secret.lastIndexOf('_');
        return secret.substring(lastUnderscore + 1).startsWith("fake");
    }

    private String pingStripe(final PaymentProcessorConfig config, final KeySet set, final String secretKey) {
        // A config may save with only one set's publishable key (rehearsing before Stripe verifies the account),
        // so Test names the missing one: the checkout refuses a set without it ("not configured").
        final String publishableKey = set.publicId(config);
        if (publishableKey == null || publishableKey.isBlank()) {
            return set.isTest() ? Text.get("server.processorPing.noPublishableKeySandbox")
                    : Text.get("server.processorPing.noPublishableKey");
        }
        if (secretKey == null || secretKey.isBlank()) {
            return set.isTest() ? Text.get("server.processorPing.noSecretKeySandbox")
                    : Text.get("server.processorPing.noSecretKey");
        }
        if (isLocalFake(secretKey)) {
            return StripeProcessor.keyModeProblem(secretKey, set.isTest(), "secret");
        }
        return StripeProcessor.pingKey(secretKey, set.isTest(), stripeBaseUrl);
    }

    private String pingPayPal(final PaymentProcessorConfig config, final KeySet set, final String clientSecret) {
        final String clientId = set.publicId(config);
        if (clientId == null || clientId.isBlank()) {
            return set.isTest() ? Text.get("server.processorPing.noClientIdSandbox")
                    : Text.get("server.processorPing.noClientId");
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            return set.isTest() ? Text.get("server.processorPing.noClientSecretSandbox")
                    : Text.get("server.processorPing.noClientSecret");
        }
        if (isLocalFake(clientSecret)) {
            return null;
        }
        final boolean useSandbox = set.isTest();
        final String basic = Base64.getEncoder()
                .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        final HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(useSandbox ? PAYPAL_SANDBOX : PAYPAL_LIVE))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials"))
                .build();
        try {
            final HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return null;
            }
            log.warn("PayPal ping for config {} answered {}: {}", config.getId(), response.statusCode(),
                    response.body());
            return Text.get("server.processorPing.paypalRejected", String.valueOf(response.statusCode()));
        } catch (final java.io.IOException ex) {
            return Text.get("server.processorPing.paypalUnreachable", String.valueOf(ex.getMessage()));
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Text.get("server.processorPing.paypalInterrupted");
        }
    }
}
