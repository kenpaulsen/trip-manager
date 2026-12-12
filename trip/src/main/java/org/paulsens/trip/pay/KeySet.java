package org.paulsens.trip.pay;

import java.util.HashMap;
import java.util.Map;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;

/**
 * Which of a processor config's two credential sets a payment, a ping or a page uses: the ONE place that rule lives
 * ({@code docs/payments.md}, "Processor configs and secrets").
 *
 * <ul>
 *   <li>{@link #TEST}: the config's {@code sandboxPublicConfig} plus the {@code clientSecretSandbox} and
 *       {@code webhookSecretSandbox} secrets. A payments admin's sandbox payments always use it, and travelers'
 *       payments use it while the config's mode is {@code SANDBOX}. Always the processor's test endpoints.</li>
 *   <li>{@link #LIVE}: {@code publicConfig} plus {@code clientSecret} and {@code webhookSecret}. Travelers'
 *       payments while the mode is {@code LIVE}, and nothing else. Always the live endpoints.</li>
 * </ul>
 *
 * <p>The stored names are older than this meaning (until 2026-12 the primary set took TEST keys under SANDBOX mode),
 * which is why they were kept rather than renamed: no data moved but what {@code migrate/ProcessorKeySetsMigration}
 * copies. A payment records the set it started with ({@link Payment#getTestKeys()}), so going live or back never
 * strands a payment that is still settling on the other set.
 */
public enum KeySet {
    TEST("clientSecretSandbox", "webhookSecretSandbox", "stripeAccountSandbox"),
    LIVE("clientSecret", "webhookSecret", "stripeAccount");

    private final String secretField;
    private final String webhookField;
    private final String accountField;

    KeySet(final String secretField, final String webhookField, final String accountField) {
        this.secretField = secretField;
        this.webhookField = webhookField;
        this.accountField = accountField;
    }

    /** The secret-store field holding this set's API secret (Stripe secret key, PayPal client secret). */
    public String secretField() {
        return secretField;
    }

    /** The secret-store field holding this set's Stripe webhook signing secret. */
    public String webhookField() {
        return webhookField;
    }

    /**
     * The secret-store field holding the id of the Stripe account ({@code acct_...}) behind this set's stored secret
     * key, blank when it could not be read. Not a secret: it sits beside the key so the two are written in ONE put
     * and can never describe different keys ({@code action/ProcessorKeyGuard}).
     */
    public String accountField() {
        return accountField;
    }

    /** Every field both sets keep in the secret store, each blank: the put that removes a config's secrets. */
    public static Map<String, String> clearAll() {
        final Map<String, String> fields = new HashMap<>();
        for (final KeySet set : values()) {
            fields.put(set.secretField, "");
            fields.put(set.webhookField, "");
            fields.put(set.accountField, "");
        }
        return fields;
    }

    /** Whether this is the test set: the processor's test (sandbox) endpoints, Stripe {@code _test_} keys. */
    public boolean isTest() {
        return this == TEST;
    }

    /** This set's public ids on {@code config} (never null). */
    public Map<String, String> publicSet(final PaymentProcessorConfig config) {
        return isTest() ? config.getSandboxPublicConfig() : config.getPublicConfig();
    }

    /** This set's public id ({@code clientId}: Stripe publishable key, PayPal client id), or null. */
    public String publicId(final PaymentProcessorConfig config) {
        return (config == null) ? null : publicSet(config).get("clientId");
    }

    /** The set named by {@code test}. */
    public static KeySet of(final boolean test) {
        return test ? TEST : LIVE;
    }

    /**
     * The set a page names ({@code TEST} or {@code LIVE}, a button's {@code f:param}): TEST only for exactly
     * "TEST", LIVE for anything else. The ONE place a page's name becomes a set, so every button reads it alike.
     */
    public static KeySet named(final String name) {
        return TEST.name().equals(name) ? TEST : LIVE;
    }

    /**
     * The set a NEW payment uses: TEST for a payments admin's sandbox payment or under a SANDBOX-mode config,
     * else LIVE.
     */
    public static KeySet forStart(final boolean sandboxToggle, final PaymentProcessorConfig config) {
        return of(sandboxToggle || config == null || config.getMode() != PaymentProcessorConfig.ProcessorMode.LIVE);
    }

    /**
     * The set {@code payment} uses: the one stamped on it when it started, or, for a payment started before the
     * stamp existed, the rule it was started under ({@link #forStart} on the config's CURRENT mode). Going live and
     * going back are refused while such an unstamped payment can still reach the processor, so that fallback never
     * names the wrong set for one.
     */
    public static KeySet of(final Payment payment, final PaymentProcessorConfig config) {
        if (payment.getTestKeys() != null) {
            return of(payment.getTestKeys());
        }
        return forStart(payment.isSandbox(), config);
    }
}
