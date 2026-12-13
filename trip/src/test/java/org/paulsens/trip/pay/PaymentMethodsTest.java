package org.paulsens.trip.pay;

import java.util.Locale;
import org.paulsens.trip.model.Payment;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

/** "Paid with" in each language (S4): one sentence per shape, proper names unchanged, nothing for the unknown. */
public class PaymentMethodsTest {
    private static final Locale ES = Locale.forLanguageTag("es");
    private static final Locale HR = Locale.forLanguageTag("hr");

    @Test
    public void aCardReadsAsItsBrandAndLastFour() {
        final Payment.PaidBy visa = new Payment.PaidBy("card", "visa", "4242", null, null);
        assertEquals(PaymentMethods.label(visa, Locale.ENGLISH), "Visa ending in 4242");
        assertEquals(PaymentMethods.label(visa, ES), "Visa terminada en 4242");
        assertEquals(PaymentMethods.label(visa, HR), "Visa, završava na 4242");
        assertEquals(PaymentMethods.label(new Payment.PaidBy("card", "amex", "0005", "apple_pay", null),
                Locale.ENGLISH), "American Express ending in 0005 (Apple Pay)");
        assertEquals(PaymentMethods.label(new Payment.PaidBy("card", "visa", "4242", "masterpass", null),
                Locale.ENGLISH), "Visa ending in 4242", "a wallet with no name is left out");
        assertEquals(PaymentMethods.label(new Payment.PaidBy("card", "eftpos_au", "1111", null, null), ES),
                "Tarjeta terminada en 1111", "a brand with no name reads as a card");
        assertEquals(PaymentMethods.label(new Payment.PaidBy("card", "visa", null, null, null), Locale.ENGLISH),
                "Visa");
        assertEquals(PaymentMethods.label(Payment.PaidBy.ofType("card"), HR), "Kartica");
    }

    @Test
    public void aBankDebitReadsAsItsLastFourAndItsBank() {
        assertEquals(PaymentMethods.label(new Payment.PaidBy("us_bank_account", null, "6789", null,
                "STRIPE TEST BANK"), Locale.ENGLISH), "Bank account ending in 6789 (STRIPE TEST BANK)");
        assertEquals(PaymentMethods.label(new Payment.PaidBy("us_bank_account", null, "6789", null, null), ES),
                "Cuenta bancaria terminada en 6789");
        assertEquals(PaymentMethods.label(Payment.PaidBy.ofType("us_bank_account"), HR), "Bankovni račun");
    }

    @Test
    public void anyOtherKindReadsAsItsNameOrNothing() {
        assertEquals(PaymentMethods.label(Payment.PaidBy.ofType("klarna"), HR), "Klarna");
        assertEquals(PaymentMethods.label(Payment.PaidBy.ofType("link"), Locale.ENGLISH), "Link");
        assertEquals(PaymentMethods.label(new Payment.PaidBy("klarna", null, null, "link", null), Locale.ENGLISH),
                "Klarna (via Link)", "a pay-later method reached through the Link wallet");
        assertEquals(PaymentMethods.label(new Payment.PaidBy("klarna", null, null, "link", null), HR),
                "Klarna (putem: Link)");
        assertEquals(PaymentMethods.methodName("afterpay_clearpay", Locale.ENGLISH), "Afterpay");
        assertNull(PaymentMethods.methodName("sepa_debit", Locale.ENGLISH));
        assertNull(PaymentMethods.label(Payment.PaidBy.ofType("sepa_debit"), Locale.ENGLISH),
                "a kind with no words shows nothing, never the code");
        assertNull(PaymentMethods.label(Payment.PaidBy.ofType("Bad Code!"), Locale.ENGLISH));
        assertNull(PaymentMethods.label(null, Locale.ENGLISH), "an older payment shows nothing");
        assertNull(Payment.PaidBy.ofType(" "));
        assertNull(new Payment.PaidBy(null, "visa", null, null, null).type());
        assertNull(PaymentMethods.label(new Payment.PaidBy(null, "visa", null, null, null), Locale.ENGLISH));
    }
}
