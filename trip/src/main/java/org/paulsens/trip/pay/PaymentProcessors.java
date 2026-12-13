package org.paulsens.trip.pay;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.security.ProcessorSecrets;

/**
 * Resolves the {@link PaymentProcessor} for a {@code PaymentProcessorConfig} -- the multi-tenant
 * replacement for the env-var singleton: credentials come from the CONFIG (public ids) and the payment
 * secret (API secrets), so which account gets paid is a property of the trip's chosen config. Which of the config's
 * two credential sets, and so test or live endpoints, is a {@link KeySet}: a payment passes the set it started with
 * ({@code KeySet.of(payment, config)}).
 *
 * <p>Instances are memoized per (config id, version, key set): a config edit bumps the version, so
 * credential rotation takes effect without a restart while steady-state requests reuse the built client.
 */
public final class PaymentProcessors {
    private static final Map<String, PaymentProcessor> CACHE = new ConcurrentHashMap<>();

    private PaymentProcessors() {
    }

    /**
     * @param testKeys use the config's TEST credential set ({@link KeySet#TEST}, the test endpoints); false = its
     *                 LIVE set. Independent of the config's mode, which only decides which set a NEW payment takes.
     * @throws PaymentProcessor.ProcessorException when the type is unbuilt or credentials are missing.
     */
    public static PaymentProcessor forConfig(final PaymentProcessorConfig config, final boolean testKeys) {
        if (config == null || config.getType() == null) {
            throw new PaymentProcessor.ProcessorException("No payment processor is configured.");
        }
        final KeySet set = KeySet.of(testKeys);
        return switch (config.getType()) {
            case FAKE -> new FakeProcessor(FakeProcessor.isInline(config));
            case PAYPAL -> CACHE.computeIfAbsent(config.getId().getValue() + ":" + config.getVersion() + ":" + set,
                    key -> buildPayPal(config, set));
            case STRIPE -> CACHE.computeIfAbsent(config.getId().getValue() + ":" + config.getVersion() + ":" + set,
                    key -> buildStripe(config, set));
            case ZEFFY -> throw new PaymentProcessor.ProcessorException(
                    config.getType().name() + " is not supported yet.");
            case OFFLINE -> throw new PaymentProcessor.ProcessorException("An offline payment has no processor.");
        };
    }

    /**
     * Stripe reuses PayPal's field names: {@code clientId} holds the PUBLISHABLE key and
     * {@code clientSecret} the SECRET key, so the admin page's badges, pings and deletes need no per-type
     * branches. The test set must hold {@code _test_} keys and the live set {@code _live_} keys; the processor
     * refuses a mismatch so a test payment can never move real money.
     */
    private static PaymentProcessor buildStripe(final PaymentProcessorConfig config, final KeySet set) {
        final String secret = ProcessorSecrets.getInstance().get(config.getId().getValue()).get(set.secretField());
        if (ProcessorPing.isLocalFake(secret)) {
            // Local mode only: the stand-in's keys pay through the inline fake, so a webtest can hold a payment open
            // on a Stripe config (the key-change guard) without reaching Stripe.
            return new FakeProcessor(true);
        }
        return StripeProcessor.allowing(set.publicId(config), secret, set.isTest(),
                PricedMethod.allowedTypes(config));
    }

    private static PaymentProcessor buildPayPal(final PaymentProcessorConfig config, final KeySet set) {
        final String secret = ProcessorSecrets.getInstance().get(config.getId().getValue()).get(set.secretField());
        return new PayPalProcessor(set.publicId(config), secret, set.isTest());
    }
}
