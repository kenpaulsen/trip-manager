package org.paulsens.trip.pay;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.MethodSetting;
import org.paulsens.trip.model.ProcessorType;

/**
 * THE list of payment methods an inline processor (Stripe, and the local fake standing in for it) may take, with
 * what each costs when the payer covers fees (docs/payments.md, "Method-aware re-pricing", "The method allow-list").
 * A method missing here is never offered (Stripe's intent excludes it), refused at the pick and HELD at capture.
 *
 * <p>Two kinds. A CARD-PRICED method (a card, and through it Apple Pay and Google Pay; Link; Amazon Pay; Cash App
 * Pay) pays the config's card estimate. A method with a PRICE OF ITS OWN (a US bank debit, the pay-later methods)
 * carries Stripe's US standard rate as its default (stripe.com/pricing/local-payment-methods, read 2026-12-12),
 * overridable per config like the card rate; a payer-pays total is re-priced at it when the payer picks it, and
 * {@code Payment.pricedForMethod} stores its {@link #type()}. WHICH methods a payer is offered is the
 * organization's Stripe dashboard alone (the owner, 2026-12-14; docs/payments.md, "Step 1 lists Stripe's methods"):
 * every method this list prices is allowed, and only the ones it cannot price yet (Amazon Pay, Cash App Pay: "hide
 * until priced") are excluded from the intent. There is no per-method switch of our own any more; the stored
 * {@link MethodSetting#allowed()} of older configs is no longer read.
 */
public enum PricedMethod {
    /** A card; Apple Pay and Google Pay are cards to the processor (a wallet on the charge). Always allowed. */
    CARD("card", null, true),
    /** Stripe's Link, paying with whatever the payer saved in it. Always allowed: Stripe cannot exclude it. */
    LINK("link", null, true),
    /** A US bank debit (ACH): 0.8%, no fixed part, at most $5.00. */
    BANK("us_bank_account", new MethodFee(80, 0, 500), true),
    /** Affirm: 6% + $0.30 (Stripe's Standard rate; its Enhanced rate is 7.99% + $0.30, an override). */
    AFFIRM("affirm", new MethodFee(600, 30, 0), true),
    /** Klarna: 5.99% + $0.30. */
    KLARNA("klarna", new MethodFee(599, 30, 0), true),
    /** Afterpay (Clearpay outside the US): 6% + $0.30. */
    AFTERPAY_CLEARPAY("afterpay_clearpay", new MethodFee(600, 30, 0), true),
    /** Zip: 4.5% + $0.30. */
    ZIP("zip", new MethodFee(450, 30, 0), true),
    /** Amazon Pay: not priced yet (the owner's "hide until priced"), so always excluded. */
    AMAZON_PAY("amazon_pay", null, false),
    /** Cash App Pay: not priced yet, so always excluded. */
    CASHAPP("cashapp", null, false);

    /**
     * The names a pick may use for a card: the Payment Element and the apps' sheets report a wallet by its own
     * name, while the charge it makes says {@code card} with the wallet beside it.
     */
    private static final List<String> CARD_WALLETS = List.of("apple_pay", "google_pay");

    private final String type;
    private final MethodFee ownFee;
    private final boolean priced;

    PricedMethod(final String type, final MethodFee ownFee, final boolean priced) {
        this.type = type;
        this.ownFee = ownFee;
        this.priced = priced;
    }

    /** A rate in basis points, a fixed part in cents and a cap on the fee in cents (0 = none). */
    public record MethodFee(int bps, int fixedCents, int capCents) {
    }

    /** The processor's name for the method: what a pick sends and a charge reports. */
    public String type() {
        return type;
    }

    /** Whether the method has a price of its own (a payer-pays total is re-priced for it). */
    public boolean ownPrice() {
        return ownFee != null;
    }

    /** What a payment priced for this method stores as {@code pricedForMethod}: its type, or null for the card. */
    public String pricedFor() {
        return ownPrice() ? type : null;
    }

    /** Stripe's US standard rate for a method with its own price; null for a card-priced one. */
    public MethodFee defaultFee() {
        return ownFee;
    }

    /**
     * Whether the app knows this method's price, so a payer may be offered it (the dashboard permitting): every
     * method but the ones not priced yet. A card and Link always are.
     */
    public boolean priced() {
        return priced;
    }

    /**
     * The method a processor names, a card wallet as the card; null for a blank name or one this build does not
     * know, which is never allowed.
     */
    public static PricedMethod of(final String methodType) {
        if (methodType == null) {
            return null;
        }
        if (CARD_WALLETS.contains(methodType)) {
            return CARD;
        }
        for (final PricedMethod method : values()) {
            if (method.type.equals(methodType)) {
                return method;
            }
        }
        return null;
    }

    /** Whether {@code type} takes methods inside its own form, so the list and its prices apply at all. */
    public static boolean appliesTo(final ProcessorType type) {
        return type != null && type.pricesMethods();
    }

    /** Every priced method's own name, in this list's order, without the card's wallets ({@link #allowedTypes}). */
    public static List<String> pricedTypes() {
        return Arrays.stream(values()).filter(PricedMethod::priced).map(PricedMethod::type).toList();
    }

    /**
     * The types a payment may be paid by (every priced method), in this list's order, each card wallet named after
     * the card: every name a pick may report, so the page and the apps check a pick against it as it is.
     */
    public static List<String> allowedTypes() {
        return Arrays.stream(values()).filter(PricedMethod::priced).flatMap(PricedMethod::namesOf)
                .toList();
    }

    private static Stream<String> namesOf(final PricedMethod method) {
        return (method == CARD) ? Stream.concat(Stream.of(method.type), CARD_WALLETS.stream())
                : Stream.of(method.type);
    }

    /**
     * The names a payment STARTED FOR this method may be paid by (docs/payments.md, "Choosing the method before the
     * payment starts"): its own (a card's with its wallets), plus Link on every method. Stripe cannot exclude Link
     * from an intent, and Link delivers a card, a bank debit and a pay-later method alike, reporting each as
     * {@code link}. The web form shows Link inside the card's step only (2026-12-13, once the organization's Link
     * settings no longer offer Klarna), and whatever a Link charge costs over this method's price comes off the
     * payer's credit like any other method's ({@code CaptureMethods.shortfallCents}). Link itself is never chosen.
     */
    public List<String> pickedNames() {
        return Stream.concat(namesOf(this), Stream.of(LINK.type)).distinct().toList();
    }

    /** The card wallets, by the names a pick reports ({@code apple_pay}, {@code google_pay}): each pays as a card. */
    public static List<String> cardWallets() {
        return CARD_WALLETS;
    }

    /**
     * The method {@code payment} was started for ({@code Payment.startedForMethod}, set when the payer chose on step
     * 1); null for a payment started for every allowed method (the apps, an older caller), or a stored type this
     * list does not name exactly.
     */
    public static PricedMethod startedFor(final Payment payment) {
        final String type = payment == null ? null : payment.getStartedForMethod();
        final PricedMethod method = of(type);
        return method != null && method.type.equals(type) ? method : null;
    }

    /** The allowed types with a price of their own: the methods a payer-pays total follows. */
    public static List<String> ownPricedTypes() {
        return Arrays.stream(values()).filter(method -> method.ownPrice() && method.priced())
                .map(PricedMethod::type).toList();
    }

    /**
     * What this method costs under {@code config}: a card-priced method the config's card estimate (no cap); a
     * method with its own price its default with the config's overrides, each part on its own (null keeps the
     * default; a cap of 0 is none).
     */
    public MethodFee feeUnder(final PaymentProcessorConfig config) {
        if (!ownPrice()) {
            return new MethodFee(config.getEffectiveFeeBps(), config.getEffectiveFeeFixedCents(), 0);
        }
        final MethodSetting setting = settingOf(config);
        if (setting == null) {
            return ownFee;
        }
        return new MethodFee(rateOrDefault(setting.feeBps(), ownFee.bps()),
                orDefault(setting.feeFixedCents(), ownFee.fixedCents()),
                orDefault(setting.feeCapCents(), ownFee.capCents()));
    }

    /**
     * The fee added ON TOP of {@code creditCents} when the payer covers fees and pays by this method under
     * {@code config} (the gross-up, {@link MoneyMath}). A type that does not price methods is the card estimate.
     */
    public long creditFeeCents(final PaymentProcessorConfig config, final long creditCents) {
        final MethodFee fee = priceOf(config);
        return MoneyMath.cappedFeeCents(MoneyMath.creditFeeCents(creditCents, fee.bps(), fee.fixedCents()),
                fee.capCents());
    }

    /** The donation's informational fee share under this method's rate (never charged: the organization absorbs it). */
    public long donationFeeCents(final PaymentProcessorConfig config, final long donationCents) {
        final MethodFee fee = priceOf(config);
        return MoneyMath.cappedFeeCents(MoneyMath.donationFeeCents(donationCents, fee.bps()), fee.capCents());
    }

    private MethodFee priceOf(final PaymentProcessorConfig config) {
        return (appliesTo(config.getType()) ? this : CARD).feeUnder(config);
    }

    private MethodSetting settingOf(final PaymentProcessorConfig config) {
        final Map<String, MethodSetting> methods = (config == null) ? null : config.getMethods();
        return (methods == null) ? null : methods.get(type);
    }

    private static int orDefault(final Integer value, final int fallback) {
        return (value == null) ? fallback : Math.max(0, value);
    }

    /**
     * Whether a config's card rate and every method's rate override are ones the gross-up can take: below 100%
     * ({@link MoneyMath#MAX_RATE_BPS}). The processor page refuses a save otherwise ({@code OrgCommands}).
     */
    public static boolean ratesBelowFull(final int cardBps, final Map<String, MethodSetting> methods) {
        return cardBps < MoneyMath.MAX_RATE_BPS && (methods == null || methods.values().stream()
                .allMatch(setting -> setting == null || setting.feeBps() == null
                        || setting.feeBps() < MoneyMath.MAX_RATE_BPS));
    }

    /**
     * A rate the gross-up can take: below 100%. The processor page refuses more ({@code OrgCommands}); a row stored
     * before that refusal must not throw inside a capture, after the money moved, so it keeps the default.
     */
    private static int rateOrDefault(final Integer value, final int fallback) {
        return (value != null && value >= MoneyMath.MAX_RATE_BPS) ? fallback : orDefault(value, fallback);
    }
}
