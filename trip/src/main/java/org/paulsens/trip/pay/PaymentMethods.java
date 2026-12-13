package org.paulsens.trip.pay;

import java.util.Locale;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;

/**
 * "Paid with" in a reader's words (docs/payments.md, "Paid with"): the receipt fact on the result page, the REST
 * result's {@code paymentMethodLabel} and the confirmation mail's {@code feeNote} token (its line, key
 * {@code mail.payment.paidWith}, leads the fee sentence), all from the one
 * {@link Payment.PaidBy} the capture stored. Each is ONE sentence key with its values as arguments
 * ({@code labels.paidBy.*}): "Visa ending in 4242", "Visa ending in 4242 (Apple Pay)", "Bank account ending in 6789
 * (STRIPE TEST BANK)", "Klarna", "Klarna (via Link)" (a pay-later method reached through the Link wallet). A kind
 * this build has no words for shows nothing rather than the processor's code.
 */
public final class PaymentMethods {
    private static final String PREFIX = "labels.paidBy.";
    private static final String CARD = PricedMethod.CARD.type();
    private static final String BANK = PricedMethod.BANK.type();

    private PaymentMethods() {
    }

    /** {@code paidBy} in {@code locale}'s words, or null when there is nothing to show (unknown, or a kind unnamed). */
    public static String label(final Payment.PaidBy paidBy, final Locale locale) {
        if (paidBy == null || paidBy.type() == null) {
            return null;
        }
        if (CARD.equals(paidBy.type())) {
            return card(paidBy, locale);
        }
        if (BANK.equals(paidBy.type()) && paidBy.last4() != null) {
            return paidBy.bankName() == null ? Text.forLocale(locale, PREFIX + "bank", paidBy.last4())
                    : Text.forLocale(locale, PREFIX + "bankNamed", paidBy.last4(), paidBy.bankName());
        }
        final String method = named("method", paidBy.type(), locale);
        final String wallet = named("wallet", paidBy.wallet(), locale);
        return (method == null || wallet == null) ? method
                : Text.forLocale(locale, "common.nameVia", method, wallet);
    }

    /** A method's name by the processor's code for it ({@code klarna}: "Klarna"), or null when it has none. */
    public static String methodName(final String type, final Locale locale) {
        return named("method", type, locale);
    }

    /** A card: its brand (or "Card"), its last four when known, and the wallet it was paid through when one was. */
    private static String card(final Payment.PaidBy paidBy, final Locale locale) {
        final String brandName = named("brand", paidBy.brand(), locale);
        final String brand = brandName == null ? Text.forLocale(locale, PREFIX + "method." + CARD) : brandName;
        if (paidBy.last4() == null) {
            return brand;
        }
        final String wallet = named("wallet", paidBy.wallet(), locale);
        return wallet == null ? Text.forLocale(locale, PREFIX + "card", brand, paidBy.last4())
                : Text.forLocale(locale, PREFIX + "cardWallet", brand, paidBy.last4(), wallet);
    }

    /**
     * The name a code has under {@code group} ({@code labels.paidBy.brand.visa}, {@code apple_pay} as
     * {@code labels.paidBy.wallet.applePay}: keys are lowerCamel), or null when it has none.
     */
    private static String named(final String group, final String code, final Locale locale) {
        // One character class, no nested repetition (SpotBugs REDOS): a processor's code is lowercase words and
        // underscores; the key built from it is looked up, never trusted.
        if (code == null || !code.matches("[a-z0-9_]{1,64}")) {
            return null;
        }
        final String key = PREFIX + group + "." + lowerCamel(code);
        return Text.has(key) ? Text.forLocale(locale, key) : null;
    }

    /**
     * {@code us_bank_account} as {@code usBankAccount}: a lower-case code as the lowerCamel bundle-key segment. The
     * one converter for codes and constant names ({@code PaymentLookup} lower-cases an enum name first).
     */
    public static String lowerCamel(final String code) {
        final StringBuilder camel = new StringBuilder();
        for (final String part : code.split("_")) {
            camel.append(camel.isEmpty() ? part : Character.toUpperCase(part.charAt(0)) + part.substring(1));
        }
        return camel.toString();
    }
}
