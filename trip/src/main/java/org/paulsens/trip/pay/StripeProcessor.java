package org.paulsens.trip.pay;

import com.stripe.Stripe;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.Account;
import com.stripe.model.Balance;
import com.stripe.model.BalanceTransaction;
import com.stripe.model.Charge;
import com.stripe.model.PaymentIntent;
import com.stripe.model.PaymentMethodConfiguration;
import com.stripe.model.PaymentMethodDomain;
import com.stripe.model.StripeError;
import com.stripe.model.WebhookEndpoint;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCreateParams;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.PaymentIntentUpdateParams;
import com.stripe.param.PaymentMethodConfigurationListParams;
import com.stripe.param.PaymentMethodDomainCreateParams;
import com.stripe.param.WebhookEndpointListParams;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.util.Util;

/**
 * Stripe behind the {@link PaymentProcessor} SPI, INLINE-shaped: {@link #createOrder} makes a PaymentIntent
 * and answers its client secret, which the page's Payment Element or the apps' PaymentSheet confirm in place
 * (card fields are Stripe's iframes / native sheet, so card data never touches this server -- PCI SAQ A).
 * There is no redirect and no capture call: {@link #capture} is a verification READ of the intent, which
 * Stripe settled (or is settling) on confirmation.
 *
 * <p>Constructed PER {@code PaymentProcessorConfig} with that organization's keys. Every call carries its key
 * in {@link RequestOptions}; the SDK's process-global {@code Stripe.apiKey} is never set, because two
 * organizations' requests can be in flight at once ({@code ArchitectureTest} greps for it).
 *
 * <p>Outcome mapping, with the money rules in mind: {@code succeeded} with a real amount is the ONLY
 * COMPLETED; {@code processing} (a bank debit in flight) is the "settling" PENDING that tells the payer
 * nothing more is needed; the pre-confirmation statuses are the plain PENDING (the form is still open or
 * a card was declined and the payer may retry); {@code canceled} is FAILED. A transport failure on the read
 * is PENDING too: FAILED is terminal and leaves the reconciliation list, which would strand paid money.
 */
@Slf4j
public final class StripeProcessor implements PaymentProcessor {
    private static final String USD = "usd";
    private static final String VERIFY_MICRODEPOSITS = "verify_with_microdeposits";
    static final String TEST_MARKER = "_test_";
    static final String LIVE_MARKER = "_live_";
    /**
     * The events an organization's webhook endpoint must send: what {@code api/StripeWebhookResource} acts on and the
     * setup guide ({@code admin/help/stripe.xhtml}, Step 4) tells the admin to pick, all seven of them.
     * {@code charge.refund.updated} is the only word that a refund changed after it was made (a bank refund that
     * fails days later), so without it the ledger keeps a refund that never happened; it was once left out here
     * while the guides asked for it, and Check endpoint passed an endpoint missing it. {@code charge.updated}: with
     * asynchronous capture it is the only word that the fee has been posted after the charge succeeded, and without
     * it most payments keep no fee.
     */
    static final List<String> WEBHOOK_EVENTS = List.of("payment_intent.succeeded", "payment_intent.processing",
            "payment_intent.payment_failed", "payment_intent.canceled", "charge.refunded", "charge.refund.updated",
            "charge.updated");

    static {
        // Identifies the integration in Stripe's logs. Global by design and credential-free.
        Stripe.setAppInfo("Trip Manager", null, "https://unitetrip.com");
    }

    private final String publishableKey;
    private final String secretKey;
    private final String baseUrl;
    /** The method types a new intent may offer ({@link PricedMethod#allowedTypes}); null excludes nothing. */
    private final Set<String> allowedTypes;
    /**
     * The last read of the account's enabled methods ({@link #enabledTypes}). Kept on the instance, which
     * {@code PaymentProcessors} builds once per config version and key set, so a saved config reads afresh.
     */
    private volatile EnabledRead enabledRead;

    /** How long a read of the enabled methods is kept: a dashboard change shows within it. */
    private static final long ENABLED_TTL_NANOS = TimeUnit.MINUTES.toNanos(5);
    /** How long a FAILED read is kept, so an outage or a key without the permission costs one call a minute. */
    private static final long ENABLED_RETRY_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** The enabled-methods read's limits ({@link #enabledReadOptions}): a slow Stripe answers the card's figures. */
    private static final int ENABLED_CONNECT_MILLIS = 2_000;
    private static final int ENABLED_READ_MILLIS = 3_000;

    /** The enabled types read at {@code readAt} ({@link System#nanoTime}); null types: the read failed. */
    private record EnabledRead(List<String> types, long readAt) {
    }

    /**
     * A processor whose intents offer only {@code allowedTypes} (the config's method allow-list): every other type
     * Stripe knows is excluded at creation ({@link #createOrder}). The one way in outside this package.
     */
    public static StripeProcessor allowing(final String publishableKey, final String secretKey,
            final boolean testMode, final Collection<String> allowedTypes) {
        return new StripeProcessor(publishableKey, secretKey, testMode, null, allowedTypes);
    }

    /**
     * The one constructor. {@code baseUrl} is the test seam (a local fake instead of api.stripe.com; null is
     * Stripe's own); {@code allowedTypes} null excludes nothing.
     */
    StripeProcessor(final String publishableKey, final String secretKey, final boolean testMode,
            final String baseUrl, final Collection<String> allowedTypes) {
        if (publishableKey == null || publishableKey.isBlank() || secretKey == null || secretKey.isBlank()) {
            throw new ProcessorException("Stripe keys are not configured.");
        }
        final String problem = keyModeProblem(publishableKey, testMode, "publishable");
        final String secretProblem = keyModeProblem(secretKey, testMode, "secret");
        if (problem != null) {
            throw new ProcessorException(problem);
        }
        if (secretProblem != null) {
            throw new ProcessorException(secretProblem);
        }
        this.publishableKey = publishableKey;
        this.secretKey = secretKey;
        this.baseUrl = baseUrl;
        this.allowedTypes = (allowedTypes == null) ? null : Set.copyOf(allowedTypes);
    }

    /**
     * Null when {@code key} belongs to the expected Stripe mode, else a message in the reader's language
     * ({@code server.processorPing.*}; {@code kind} is "publishable" or "secret"). Stripe keys carry
     * their mode in the prefix ({@code sk_test_}, {@code pk_live_}, {@code rk_test_} for restricted keys);
     * the sandbox credential set must hold TEST keys and the live set LIVE keys, or a "sandbox" payment
     * would move real money.
     */
    static String keyModeProblem(final String key, final boolean testMode, final String kind) {
        if (key == null || key.isBlank()) {
            return null;
        }
        final boolean looksTest = key.contains(TEST_MARKER);
        final boolean looksLive = key.contains(LIVE_MARKER);
        final boolean publishable = "publishable".equals(kind);
        if (!looksTest && !looksLive) {
            return Text.get(publishable ? "server.processorPing.notStripeKey.publishable"
                    : "server.processorPing.notStripeKey.secret");
        }
        if (testMode && !looksTest) {
            return Text.get(publishable ? "server.processorPing.needsTestKey.publishable"
                    : "server.processorPing.needsTestKey.secret");
        }
        if (!testMode && !looksLive) {
            return Text.get(publishable ? "server.processorPing.needsLiveKey.publishable"
                    : "server.processorPing.needsLiveKey.secret");
        }
        return null;
    }

    /**
     * The "Test connection" probe: a balance read proves the secret key authenticates without creating
     * anything. Null on success, otherwise a short message for the growl.
     */
    static String pingKey(final String secretKey, final boolean testMode, final String baseUrl) {
        final String problem = keyModeProblem(secretKey, testMode, "secret");
        if (problem != null) {
            return problem;
        }
        try {
            Balance.retrieve(options(secretKey, baseUrl, null));
            return null;
        } catch (final StripeException ex) {
            return problemOf(ex);
        }
    }

    /**
     * The Stripe account behind {@code secretKey} ({@code GET /v1/account}; the balance read answers no account), for
     * {@code action/ProcessorKeyGuard}. A restricted key without the Account read permission answers a problem.
     */
    static ProcessorPing.AccountRead accountOf(final String secretKey, final String baseUrl) {
        try {
            return new ProcessorPing.AccountRead(Account.retrieve(options(secretKey, baseUrl, null)).getId(), null);
        } catch (final StripeException ex) {
            return new ProcessorPing.AccountRead(null, problemOf(ex));
        }
    }

    /**
     * Whether {@code secretKey} can read the PaymentIntent {@code orderRef}: an intent exists in exactly one Stripe
     * account, so FOUND means the key is that account's and MISSING ({@code resource_missing}) means another's.
     * The guard's answer when the accounts themselves cannot be compared.
     */
    static ProcessorPing.IntentRead intentOf(final String secretKey, final String orderRef, final String baseUrl) {
        try {
            PaymentIntent.retrieve(orderRef, options(secretKey, baseUrl, null));
            return ProcessorPing.IntentRead.FOUND;
        } catch (final InvalidRequestException ex) {
            return "resource_missing".equals(ex.getCode()) ? ProcessorPing.IntentRead.MISSING
                    : ProcessorPing.IntentRead.UNKNOWN;
        } catch (final StripeException ex) {
            return ProcessorPing.IntentRead.UNKNOWN;
        }
    }

    /** The short growl reason for a failed read, in the reader's language. */
    private static String problemOf(final StripeException ex) {
        if (ex instanceof AuthenticationException) {
            return Text.get("server.processorPing.stripeRejected", String.valueOf(ex.getStatusCode()));
        }
        if (ex instanceof ApiConnectionException) {
            return Text.get("server.processorPing.stripeUnreachable", String.valueOf(ex.getMessage()));
        }
        return Text.get("server.processorPing.stripeAnswered", String.valueOf(ex.getMessage()));
    }

    /**
     * Registers {@code host} with the Stripe account behind {@code secretKey} so Apple Pay, Google Pay and
     * Link may render in the Payment Element on that host (Stripe checks the domain; for Apple Pay it also
     * fetches {@code /.well-known/apple-developer-merchantid-domain-association}, which every host here
     * serves). Idempotent at Stripe. Answers a one-line summary for the growl, or a failure message
     * prefixed "Stripe refused".
     */
    static String registerDomain(final String secretKey, final boolean testMode, final String host,
            final String baseUrl) {
        final String problem = keyModeProblem(secretKey, testMode, "secret");
        if (problem != null) {
            return "Stripe refused: " + problem;
        }
        if (host == null || host.isBlank() || host.contains("/") || host.contains(":")) {
            return "Stripe refused: '" + host + "' is not a bare host name.";
        }
        try {
            final PaymentMethodDomain domain = PaymentMethodDomain.create(
                    PaymentMethodDomainCreateParams.builder().setDomainName(host).setEnabled(true).build(),
                    options(secretKey, baseUrl, null));
            return "Registered " + domain.getDomainName() + " -- Apple Pay: " + walletStatus(domain.getApplePay())
                    + ", Google Pay: " + walletStatus(domain.getGooglePay()) + ", Link: "
                    + walletStatus(domain.getLink()) + ".";
        } catch (final StripeException ex) {
            return "Stripe refused: " + ex.getMessage();
        }
    }

    /**
     * The webhook half of "Go live" and the page's Check endpoint: whether the Stripe account behind
     * {@code secretKey}, in that key's mode, has an ENABLED webhook endpoint for this config (a URL ending in
     * {@code /api/webhooks/stripe/{configId}}, on whichever host) that sends every event in {@link #WEBHOOK_EVENTS}
     * (or all events). Null when it does, else a short reason for the growl. It cannot prove the signing secret the
     * admin pasted is that endpoint's: Stripe never shows a secret again after creating it. The first event does.
     */
    static String webhookEndpointProblem(final String secretKey, final boolean testMode, final String configId,
            final String baseUrl) {
        final String problem = keyModeProblem(secretKey, testMode, "secret");
        if (problem != null) {
            return problem;
        }
        final String path = "/api/webhooks/stripe/" + configId;
        final List<WebhookEndpoint> ours;
        try {
            ours = WebhookEndpoint.list(WebhookEndpointListParams.builder().setLimit(100L).build(),
                    options(secretKey, baseUrl, null)).getData().stream()
                    .filter(endpoint -> endpoint.getUrl() != null && endpoint.getUrl().endsWith(path))
                    .toList();
        } catch (final StripeException ex) {
            return problemOf(ex);
        }
        return endpointProblem(ours, testMode);
    }

    /** {@link #webhookEndpointProblem}'s verdict on the endpoints whose URL is this config's. */
    static String endpointProblem(final List<WebhookEndpoint> ours, final boolean testMode) {
        if (ours.isEmpty()) {
            return Text.get(testMode ? "server.processorPing.noEndpointTest" : "server.processorPing.noEndpointLive");
        }
        final List<WebhookEndpoint> enabled = ours.stream().filter(e -> "enabled".equals(e.getStatus())).toList();
        if (enabled.isEmpty()) {
            return Text.get("server.processorPing.endpointDisabled");
        }
        for (final WebhookEndpoint endpoint : enabled) {
            if (missingEvents(endpoint).isEmpty()) {
                return null;
            }
        }
        return Text.get("server.processorPing.endpointEvents", String.join(", ", missingEvents(enabled.get(0))));
    }

    private static List<String> missingEvents(final WebhookEndpoint endpoint) {
        final List<String> sent = (endpoint.getEnabledEvents() == null) ? List.of() : endpoint.getEnabledEvents();
        if (sent.contains("*")) {
            return List.of();
        }
        return WEBHOOK_EVENTS.stream().filter(event -> !sent.contains(event)).toList();
    }

    private static String walletStatus(final PaymentMethodDomain.ApplePay wallet) {
        return (wallet == null || wallet.getStatus() == null) ? "unknown" : wallet.getStatus();
    }

    private static String walletStatus(final PaymentMethodDomain.GooglePay wallet) {
        return (wallet == null || wallet.getStatus() == null) ? "unknown" : wallet.getStatus();
    }

    private static String walletStatus(final PaymentMethodDomain.Link wallet) {
        return (wallet == null || wallet.getStatus() == null) ? "unknown" : wallet.getStatus();
    }

    private static RequestOptions options(final String secretKey, final String baseUrl,
            final String idempotencyKey) {
        final RequestOptions.RequestOptionsBuilder builder = builder(secretKey, baseUrl);
        if (idempotencyKey != null) {
            builder.setIdempotencyKey(idempotencyKey);
        }
        return builder.build();
    }

    /**
     * Every request's keying and aim: the account's secret key, and the base URL when one is set (a test's stub
     * server). Shared by {@link #options} and {@link #enabledReadOptions}, so a change to how requests are keyed or
     * aimed reaches both.
     */
    private static RequestOptions.RequestOptionsBuilder builder(final String secretKey, final String baseUrl) {
        final RequestOptions.RequestOptionsBuilder builder = RequestOptions.builder().setApiKey(secretKey);
        if (baseUrl != null) {
            builder.setBaseUrl(baseUrl);
        }
        return builder;
    }

    @Override
    public ProcessorType type() {
        return ProcessorType.STRIPE;
    }

    /**
     * Every method type Stripe knows (this SDK's list) that the allow-list does not name; none without one. A card
     * is never excluded (the allow-list always names it), and Link is not on Stripe's list of excludable types.
     */
    List<PaymentIntentCreateParams.ExcludedPaymentMethodType> excludedTypes() {
        return excludedOutside(allowedTypes);
    }

    /**
     * What {@code payment}'s intent excludes: every type Stripe knows outside the list the payment STARTED with
     * ({@code Payment.allowedMethodTypes}), else outside the config's: at the start, every type the app does not
     * price. The web pages' pick then narrows the intent to one method ({@link #narrow}; docs/payments.md, "Step 1
     * lists Stripe's methods"). Link is not excludable, which is why step 2 turns it off in the form and the capture
     * judges it by its fee.
     */
    List<PaymentIntentCreateParams.ExcludedPaymentMethodType> excludedTypes(final Payment payment) {
        final List<String> started = payment.getAllowedMethodTypes();
        return started == null ? excludedTypes() : excludedOutside(Set.copyOf(started));
    }

    private static List<PaymentIntentCreateParams.ExcludedPaymentMethodType> excludedOutside(
            final Set<String> allowed) {
        if (allowed == null) {
            return List.of();
        }
        return Arrays.stream(PaymentIntentCreateParams.ExcludedPaymentMethodType.values())
                .filter(type -> !allowed.contains(type.getValue())).toList();
    }

    /**
     * Creates the PaymentIntent. Payment methods are NOT pinned here: the organization turns them on in its
     * Stripe dashboard ({@code automatic_payment_methods}), and the intent only EXCLUDES every type the payment's
     * list (narrowed when the payer picks, {@link #narrow}) or else the config's allow-list does not name
     * ({@code excluded_payment_method_types}, {@link #excludedTypes(Payment)}), so Stripe never offers a method
     * the app cannot price (docs/payments.md, "The method allow-list"). Pinning
     * {@code payment_method_types} instead was rejected: it takes the methods away from the dashboard. The return
     * URLs are unused by an inline processor (the page passes its own to {@code confirmPayment}); the paymentId
     * rides in the metadata so the webhook can find our row.
     */
    @Override
    public CreatedOrder createOrder(final Payment payment, final String description,
            final String returnUrl, final String cancelUrl) {
        final PaymentIntentCreateParams params = intentParams(payment, description);
        final PaymentIntent intent;
        try {
            intent = PaymentIntent.create(params, options(secretKey, baseUrl, payment.getPaymentId()));
        } catch (final StripeException ex) {
            log.error("Stripe PaymentIntent create failed for payment {}", payment.getPaymentId(), ex);
            throw new ProcessorException("Stripe could not start the payment.", ex);
        }
        if (intent == null || intent.getId() == null || intent.getClientSecret() == null) {
            throw new ProcessorException("Stripe did not answer a usable payment intent.");
        }
        // Stripe's own list for this intent (the dashboard's methods this amount allows, less the excluded ones):
        // step 1's rows (docs/payments.md, "Step 1 lists Stripe's methods").
        return CreatedOrder.inline(intent.getId(), publishableKey, intent.getClientSecret(),
                CreatedOrder.Inline.STRIPE_JS, intent.getPaymentMethodTypes());
    }

    /** The intent {@link #createOrder} asks Stripe for: built apart so a test can read it without a network. */
    PaymentIntentCreateParams intentParams(final Payment payment, final String description) {
        final PaymentIntentCreateParams.Builder intentParams = PaymentIntentCreateParams.builder()
                .setAmount(payment.getTotalChargedCents())
                .setCurrency(USD)
                .setAutomaticPaymentMethods(PaymentIntentCreateParams.AutomaticPaymentMethods.builder()
                        .setEnabled(true)
                        .build())
                .setDescription(Util.truncate(description, 1000))
                .putMetadata("paymentId", payment.getPaymentId())
                .putMetadata("sandbox", Boolean.toString(payment.isSandbox()));
        // What the payment is for, as the Stripe dashboard shows it: its trip, or for a store order (which has
        // no trip, docs/store.md) the organization and the order. Never a key with no value.
        if (payment.getTripId() != null && !payment.getTripId().isBlank()) {
            intentParams.putMetadata("tripId", payment.getTripId());
        }
        if (payment.hasOrder()) {
            intentParams.putMetadata("orgId", payment.getOrgId());
            intentParams.putMetadata("storeOrderId", payment.getOrder().getOrderId());
            intentParams.putMetadata("storeOrderNumber", payment.getOrder().getOrderNumber());
        }
        excludedTypes(payment).forEach(intentParams::addExcludedPaymentMethodType);
        return intentParams.build();
    }

    @Override
    public CaptureResult capture(final String orderRef) {
        return capture(orderRef, true);
    }

    /**
     * {@inheritDoc} Only a payment that waits for its fee ({@code waitForFee}: the payer covers fees, so its credit
     * follows the charge's fee, {@code CaptureMethods.shortfallCents}) reads again for a fee not yet posted; an
     * organization-pays payment is recorded at once and its fee read later, so it costs no pauses.
     */
    @Override
    public CaptureResult capture(final String orderRef, final boolean waitForFee) {
        final PaymentIntentRetrieveParams params = PaymentIntentRetrieveParams.builder()
                .addExpand("latest_charge.balance_transaction")
                .build();
        try {
            CaptureResult result = verified(PaymentIntent.retrieve(orderRef, params,
                    options(secretKey, baseUrl, null)));
            // A payer-pays credit follows the charge's fee (CaptureMethods.shortfallCents), and with
            // automatic_async capture Stripe may post it a moment after the charge succeeds: read again, briefly,
            // before the payer is told it goes on the balance in a moment and left to Stripe's webhook.
            for (int reread = 0; waitForFee && reread < FEE_REREADS && succeededWithoutFee(result); reread++) {
                pause(FEE_PAUSE_MILLIS);
                result = verified(PaymentIntent.retrieve(orderRef, params, options(secretKey, baseUrl, null)));
            }
            return result;
        } catch (final InvalidRequestException ex) {
            // The intent does not exist on this account (or the id is malformed): definitive, not transient.
            log.error("Stripe PaymentIntent {} could not be read: {}", orderRef, ex.getMessage());
            return CaptureResult.failed();
        } catch (final ApiConnectionException | RateLimitException ex) {
            log.warn("Stripe unreachable while verifying {}: {}", orderRef, ex.getMessage());
            return CaptureResult.pending(null);
        } catch (final ApiException ex) {
            log.warn("Stripe answered {} while verifying {}: {}", ex.getStatusCode(), orderRef, ex.getMessage());
            return CaptureResult.pending(null);
        } catch (final StripeException ex) {
            log.error("Stripe verification of {} failed", orderRef, ex);
            return CaptureResult.failed();
        }
    }

    /** How many more times a capture waiting for its fee is read while none is posted, and how far apart. */
    private static final int FEE_REREADS = 2;
    private static final long FEE_PAUSE_MILLIS = 400L;

    private static boolean succeededWithoutFee(final CaptureResult result) {
        return result.status() == CaptureResult.Status.COMPLETED && result.actualFeeCents().isEmpty();
    }

    /** Blocks this (virtual) thread for {@code millis}; an interrupt ends the wait early and is kept. */
    private static void pause(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** The one success shape: {@code succeeded} with a positive USD amount received; everything else is honest. */
    private static CaptureResult verified(final PaymentIntent intent) {
        if (intent == null || intent.getStatus() == null) {
            return CaptureResult.failed();
        }
        switch (intent.getStatus()) {
            case "succeeded" -> {
                final Long received = intent.getAmountReceived();
                if (received == null || received <= 0L || !USD.equalsIgnoreCase(intent.getCurrency())) {
                    log.error("Stripe intent {} succeeded with an unusable amount ({} {})", intent.getId(),
                            received, intent.getCurrency());
                    return CaptureResult.failed();
                }
                // With automatic_async capture the fee may be posted after the charge succeeds: an empty fee here
                // is "not yet", and the capture check decides whether it must wait for it (PaymentCommands).
                return new CaptureResult(CaptureResult.Status.COMPLETED, intent.getId(), received, feeOf(intent),
                        paidByOf(intent), null);
            }
            case "processing" -> {
                return CaptureResult.pending(intent.getId());
            }
            case "requires_action" -> {
                return CaptureResult.waiting(actionOf(intent));
            }
            case "requires_payment_method" -> {
                // Back here after a confirm: Stripe declined the method (it says why), or nothing was ever confirmed.
                final StripeError error = intent.getLastPaymentError();
                return CaptureResult.waiting(error == null ? NextStep.unfinished()
                        : NextStep.declined(error.getMessage()));
            }
            case "requires_confirmation" -> {
                return CaptureResult.waiting(NextStep.unfinished());
            }
            case "requires_capture" -> {
                return CaptureResult.pending(null);
            }
            default -> {
                // "canceled", or a status this build does not know: never a success.
                log.warn("Stripe intent {} is {}: treated as failed", intent.getId(), intent.getStatus());
                return CaptureResult.failed();
            }
        }
    }

    /**
     * The step a {@code requires_action} intent is waiting on. Only micro-deposit verification outlives the return to
     * our page: Stripe.js finishes 3D Secure and the redirect kinds before it redirects, so any other action here is
     * one the payer left unfinished (Stripe's lifecycle guide: branch on {@code next_action.type}, never on the
     * status alone).
     */
    private static NextStep actionOf(final PaymentIntent intent) {
        final PaymentIntent.NextAction action = intent.getNextAction();
        if (action == null || !VERIFY_MICRODEPOSITS.equals(action.getType())
                || action.getVerifyWithMicrodeposits() == null) {
            return NextStep.unfinished();
        }
        final PaymentIntent.NextAction.VerifyWithMicrodeposits verify = action.getVerifyWithMicrodeposits();
        final Long arrival = verify.getArrivalDate();
        final LocalDate depositsBy = (arrival == null) ? null
                : Instant.ofEpochSecond(arrival).atZone(ZoneOffset.UTC).toLocalDate();
        return NextStep.verifyBank(verify.getHostedVerificationUrl(), depositsBy, verify.getMicrodepositType());
    }

    private static OptionalLong feeOf(final PaymentIntent intent) {
        final Charge charge = (intent == null) ? null : intent.getLatestChargeObject();
        final BalanceTransaction balance = (charge == null) ? null : charge.getBalanceTransactionObject();
        return (balance == null || balance.getFee() == null) ? OptionalLong.empty()
                : OptionalLong.of(balance.getFee());
    }

    /**
     * What paid, from the intent's charge ({@code latest_charge.payment_method_details}, already expanded for the
     * fee): its kind ("card", "us_bank_account", "klarna"), a card's brand, last four and wallet, a bank debit's bank
     * and last four. Null when Stripe does not say.
     */
    private static Payment.PaidBy paidByOf(final PaymentIntent intent) {
        final Charge charge = intent.getLatestChargeObject();
        final Charge.PaymentMethodDetails details = (charge == null) ? null : charge.getPaymentMethodDetails();
        if (details == null || details.getType() == null) {
            return null;
        }
        final Charge.PaymentMethodDetails.Card card = details.getCard();
        if (card != null) {
            return new Payment.PaidBy(details.getType(), card.getBrand(), card.getLast4(),
                    card.getWallet() == null ? null : card.getWallet().getType(), null);
        }
        final Charge.PaymentMethodDetails.UsBankAccount bank = details.getUsBankAccount();
        if (bank != null) {
            return new Payment.PaidBy(details.getType(), null, bank.getLast4(), null, bank.getBankName());
        }
        return Payment.PaidBy.ofType(details.getType());
    }

    /**
     * Cancels the intent unless Stripe already has the money or is moving it: {@code succeeded} is PAID and
     * {@code processing} (a bank debit in flight, which Stripe cannot cancel either) is SETTLING, and neither
     * is touched. An intent that is already canceled, or that does not exist, is OPEN: nothing is held.
     */
    @Override
    public OrderState cancel(final String orderRef) {
        if (orderRef == null || orderRef.isBlank()) {
            return OrderState.OPEN;
        }
        final PaymentIntent intent;
        try {
            intent = PaymentIntent.retrieve(orderRef, options(secretKey, baseUrl, null));
        } catch (final InvalidRequestException ex) {
            log.info("Stripe PaymentIntent {} is not there to cancel: {}", orderRef, ex.getMessage());
            return OrderState.OPEN;
        } catch (final StripeException ex) {
            log.warn("Stripe could not be asked about {} before a cancel: {}", orderRef, ex.getMessage());
            return OrderState.UNKNOWN;
        }
        final String status = (intent == null) ? null : intent.getStatus();
        if ("succeeded".equals(status)) {
            return OrderState.PAID;
        }
        if ("processing".equals(status) || "requires_capture".equals(status)) {
            return OrderState.SETTLING;
        }
        if (intent == null || "canceled".equals(status)) {
            return OrderState.OPEN;
        }
        try {
            intent.cancel(options(secretKey, baseUrl, null));
            return OrderState.OPEN;
        } catch (final StripeException ex) {
            // It moved on between the read and the cancel (the payer confirmed), or Stripe is unreachable:
            // either way we cannot say it was released.
            log.warn("Stripe PaymentIntent {} not canceled: {}", orderRef, ex.getMessage());
            return OrderState.UNKNOWN;
        }
    }

    /**
     * The cumulative refunded amount on the intent's latest charge, re-read from Stripe (never trusted from
     * the {@code charge.refunded} event itself). Empty when Stripe could not be reached or the intent has no
     * charge yet; the caller treats empty as "ask again", never as zero.
     */
    @Override
    public OptionalLong refundedCents(final String orderRef) {
        if (orderRef == null || orderRef.isBlank()) {
            return OptionalLong.empty();
        }
        final PaymentIntentRetrieveParams params = PaymentIntentRetrieveParams.builder()
                .addExpand("latest_charge")
                .build();
        try {
            final PaymentIntent intent = PaymentIntent.retrieve(orderRef, params, options(secretKey, baseUrl, null));
            final Charge charge = (intent == null) ? null : intent.getLatestChargeObject();
            if (charge == null || charge.getAmountRefunded() == null) {
                return OptionalLong.empty();
            }
            return OptionalLong.of(charge.getAmountRefunded());
        } catch (final StripeException ex) {
            log.warn("Stripe refund read for {} failed: {}", orderRef, ex.getMessage());
            return OptionalLong.empty();
        }
    }

    /**
     * Stripe's fee on the intent's latest charge, from its balance transaction, re-read with this organization's key
     * (never taken from a {@code charge.updated} event). Read through the INTENT, our {@code orderRef}, rather than the
     * event's charge id, so the fee read is always the charge of the intent the payment row names. Empty when the
     * balance transaction is not posted yet, the intent has no charge, or Stripe could not be read.
     */
    @Override
    public OptionalLong feeCents(final String orderRef) {
        if (orderRef == null || orderRef.isBlank()) {
            return OptionalLong.empty();
        }
        final PaymentIntentRetrieveParams params = PaymentIntentRetrieveParams.builder()
                .addExpand("latest_charge.balance_transaction")
                .build();
        try {
            return feeOf(PaymentIntent.retrieve(orderRef, params, options(secretKey, baseUrl, null)));
        } catch (final StripeException ex) {
            log.warn("Stripe fee read for {} failed: {}", orderRef, ex.getMessage());
            return OptionalLong.empty();
        }
    }

    /**
     * The priced methods the account's DEFAULT payment method configuration has available (Stripe's
     * {@code available}: on in the dashboard and its capability active), the one our intents use, since they
     * name no configuration. Before a payment exists this is the closest word of what step 1 will offer; it
     * cannot know a method's per-amount limits (Affirm's minimum, say), which only the started intent applies.
     * Read at most every five minutes (a failure every minute); null when Stripe could not be read or has no
     * default configuration. Never throws.
     */
    @Override
    public List<String> enabledTypes() {
        final EnabledRead last = enabledRead;
        final long now = System.nanoTime();
        if (last != null && now - last.readAt() < (last.types() == null ? ENABLED_RETRY_NANOS : ENABLED_TTL_NANOS)) {
            return last.types();
        }
        final List<String> types = readEnabledTypes();
        enabledRead = new EnabledRead(types, now);
        return types;
    }

    private List<String> readEnabledTypes() {
        try {
            return PaymentMethodConfiguration.list(PaymentMethodConfigurationListParams.builder().setLimit(100L)
                    .build(), enabledReadOptions()).getData().stream()
                    .filter(config -> Boolean.TRUE.equals(config.getIsDefault()))
                    .findFirst().map(StripeProcessor::availableTypes).orElse(null);
        } catch (final StripeException | RuntimeException ex) {
            log.warn("Stripe's enabled payment methods could not be read: {}", ex.getMessage());
            return null;
        }
    }

    /**
     * The enabled-methods read's own limits: it serves a page the payer is looking at, so it fails fast into the
     * card's figures rather than waiting out the SDK's defaults (30 s to connect, 80 s to read, with retries).
     */
    RequestOptions enabledReadOptions() {
        return builder(secretKey, baseUrl).setConnectTimeout(ENABLED_CONNECT_MILLIS)
                .setReadTimeout(ENABLED_READ_MILLIS).setMaxNetworkRetries(0).build();
    }

    /** The priced methods (each by its own name, the card's wallets riding on it) a configuration has available. */
    static List<String> availableTypes(final PaymentMethodConfiguration config) {
        return Arrays.stream(PricedMethod.values()).filter(PricedMethod::priced)
                .filter(method -> Boolean.TRUE.equals(availableOf(config, method)))
                .map(PricedMethod::type).toList();
    }

    /**
     * A configuration's {@code available} for one method; null when it says nothing of it. An exhaustive switch,
     * so a method added to {@link PricedMethod} does not compile until it is mapped here.
     */
    private static Boolean availableOf(final PaymentMethodConfiguration config, final PricedMethod method) {
        return switch (method) {
            case CARD -> availableOrNull(config.getCard(), PaymentMethodConfiguration.Card::getAvailable);
            case LINK -> availableOrNull(config.getLink(), PaymentMethodConfiguration.Link::getAvailable);
            case BANK -> availableOrNull(config.getUsBankAccount(),
                    PaymentMethodConfiguration.UsBankAccount::getAvailable);
            case AFFIRM -> availableOrNull(config.getAffirm(), PaymentMethodConfiguration.Affirm::getAvailable);
            case KLARNA -> availableOrNull(config.getKlarna(), PaymentMethodConfiguration.Klarna::getAvailable);
            case AFTERPAY_CLEARPAY -> availableOrNull(config.getAfterpayClearpay(),
                    PaymentMethodConfiguration.AfterpayClearpay::getAvailable);
            case ZIP -> availableOrNull(config.getZip(), PaymentMethodConfiguration.Zip::getAvailable);
            case AMAZON_PAY -> availableOrNull(config.getAmazonPay(),
                    PaymentMethodConfiguration.AmazonPay::getAvailable);
            case CASHAPP -> availableOrNull(config.getCashapp(), PaymentMethodConfiguration.Cashapp::getAvailable);
        };
    }

    private static <T> Boolean availableOrNull(final T method, final Function<T, Boolean> available) {
        return (method == null) ? null : available.apply(method);
    }

    /**
     * Re-prices an unconfirmed intent (the payer picked a bank debit, whose fee is lower). Stripe only
     * accepts a new amount while the intent is still awaiting a payment method or confirmation, which is
     * exactly when the page asks; anything else surfaces as a refusal and the page keeps the old total.
     *
     * <p>The amount is all that changes. Narrowing the intent to the priced-for method
     * ({@code allowed_payment_method_types}) was tried and never worked: Stripe answers 400 for it on an intent
     * created with {@code automatic_payment_methods}, which ours are, so the methods offered stay the
     * dashboard's. A card that pays a bank-priced total is held at capture instead
     * ({@code PaymentCommands.captureNow}; owner's decision 2026-12-09).
     */
    @Override
    public Repriced reprice(final String orderRef, final long cents) {
        return update(orderRef, cents, null);
    }

    /**
     * The amount and, on the web's pick, every type Stripe lets an intent exclude other than {@code keepTypes}
     * ({@code excluded_payment_method_types}, which Stripe takes on an update and REPLACES). Link is not one Stripe
     * lets an intent exclude, so a card step hides it in the form instead (payElement.js).
     */
    @Override
    public Repriced narrow(final String orderRef, final long cents, final Collection<String> keepTypes) {
        return update(orderRef, cents, keepTypes == null ? Set.of() : Set.copyOf(keepTypes));
    }

    private Repriced update(final String orderRef, final long cents, final Set<String> keepTypes) {
        if (orderRef == null || orderRef.isBlank() || cents <= 0) {
            throw new ProcessorException("Stripe could not re-price the payment.");
        }
        final PaymentIntentUpdateParams.Builder params = PaymentIntentUpdateParams.builder().setAmount(cents);
        if (keepTypes != null) {
            params.setExcludedPaymentMethodTypes(Arrays.stream(
                    PaymentIntentUpdateParams.ExcludedPaymentMethodType.values())
                    .filter(type -> !keepTypes.contains(type.getValue())).toList());
        }
        try {
            final PaymentIntent intent = PaymentIntent.retrieve(orderRef, options(secretKey, baseUrl, null));
            intent.update(params.build(), options(secretKey, baseUrl, null));
            return Repriced.REPRICED;
        } catch (final StripeException ex) {
            log.warn("Stripe PaymentIntent {} could not be re-priced to {}: {}", orderRef, cents, ex.getMessage());
            throw new ProcessorException("Stripe could not re-price the payment.", ex);
        }
    }
}
