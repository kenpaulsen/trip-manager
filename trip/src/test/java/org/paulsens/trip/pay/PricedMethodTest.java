package org.paulsens.trip.pay;

import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.MethodSetting;
import org.paulsens.trip.model.ProcessorType;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/** The method list (S7): what each method costs a payer who covers fees, which a config allows, and what is a card. */
public class PricedMethodTest {
    private static final PaymentProcessorConfig STRIPE = PaymentProcessorConfig.builder()
            .type(ProcessorType.STRIPE).build();

    @Test
    public void aMethodIsFoundByItsProcessorNameAndAWalletIsTheCard() {
        assertEquals(PricedMethod.of("us_bank_account"), PricedMethod.BANK);
        assertEquals(PricedMethod.of("klarna"), PricedMethod.KLARNA);
        assertEquals(PricedMethod.of("afterpay_clearpay"), PricedMethod.AFTERPAY_CLEARPAY);
        assertEquals(PricedMethod.of("card"), PricedMethod.CARD);
        assertEquals(PricedMethod.of("apple_pay"), PricedMethod.CARD, "a wallet pays as a card");
        assertEquals(PricedMethod.of("google_pay"), PricedMethod.CARD);
        assertEquals(PricedMethod.of("link"), PricedMethod.LINK);
        assertNull(PricedMethod.of(null));
        assertNull(PricedMethod.of("wechat_pay"), "a method this build does not know is no method");
        assertNull(PricedMethod.CARD.pricedFor(), "the card estimate is priced for no one method");
        assertNull(PricedMethod.CASHAPP.pricedFor(), "Cash App Pay is card-priced");
        assertEquals(PricedMethod.KLARNA.pricedFor(), "klarna");
    }

    @Test
    public void eachMethodGrossesUpAtItsOwnRate() {
        assertEquals(PricedMethod.CARD.creditFeeCents(STRIPE, 10_000L), 330L, "ceil(10030 / 0.971) - 10000");
        assertEquals(PricedMethod.LINK.creditFeeCents(STRIPE, 10_000L), 330L, "Link at the card estimate");
        assertEquals(PricedMethod.BANK.creditFeeCents(STRIPE, 10_000L), 81L, "ceil(10000 / 0.992) - 10000");
        assertEquals(PricedMethod.KLARNA.creditFeeCents(STRIPE, 10_000L), 670L, "ceil(10030 / 0.9401) - 10000");
        assertEquals(PricedMethod.AFFIRM.creditFeeCents(STRIPE, 10_000L), 671L, "ceil(10030 / 0.94) - 10000");
        assertEquals(PricedMethod.ZIP.creditFeeCents(STRIPE, 10_000L), 503L, "ceil(10030 / 0.955) - 10000");
        assertEquals(PricedMethod.BANK.creditFeeCents(STRIPE, 1_000_000L), 500L, "the bank cap");
        assertEquals(PricedMethod.KLARNA.donationFeeCents(STRIPE, 10_000L), 599L, "informational, at Klarna's rate");
        assertEquals(PricedMethod.BANK.donationFeeCents(STRIPE, 10_000L), 80L);
        assertEquals(PricedMethod.BANK.donationFeeCents(STRIPE, 1_000_000L), 500L, "the share is capped too");
        assertEquals(PricedMethod.CARD.donationFeeCents(STRIPE, 10_000L), 290L);
    }

    @Test
    public void aConfigOverridesEachPartOfAMethodsPriceOnItsOwn() {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder().type(ProcessorType.STRIPE)
                .methods(Map.of("affirm", new MethodSetting(null, 799, null, null),
                        "us_bank_account", new MethodSetting(null, null, null, 0)))
                .build();
        assertEquals(PricedMethod.AFFIRM.feeUnder(config), new PricedMethod.MethodFee(799, 30, 0),
                "Stripe's Enhanced Affirm rate, the fixed part kept");
        assertEquals(PricedMethod.BANK.feeUnder(config), new PricedMethod.MethodFee(80, 0, 0), "a cap of 0 is none");
        assertEquals(PricedMethod.BANK.creditFeeCents(config, 1_000_000L), 8065L, "uncapped");
        assertEquals(PricedMethod.CARD.feeUnder(config), new PricedMethod.MethodFee(290, 30, 0));
        final PaymentProcessorConfig full = PaymentProcessorConfig.builder().type(ProcessorType.STRIPE)
                .methods(Map.of("klarna", new MethodSetting(true, 10_000, null, null))).build();
        assertEquals(PricedMethod.KLARNA.feeUnder(full), PricedMethod.KLARNA.defaultFee(),
                "a stored rate of 100% keeps the default: the gross-up would throw inside a capture");
        assertEquals(PricedMethod.KLARNA.creditFeeCents(full, 2000L), 160L);
    }

    @Test
    public void aConfigAllowsTheCardFamilyAndTheBankByDefaultAndPayLaterWhenTurnedOn() {
        assertEquals(PricedMethod.allowedTypes(STRIPE),
                List.of("card", "apple_pay", "google_pay", "link", "us_bank_account"), "a card's wallets are named");
        assertEquals(PricedMethod.ownPricedTypes(STRIPE), List.of("us_bank_account"));
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder().type(ProcessorType.STRIPE)
                .methods(Map.of("klarna", new MethodSetting(true, null, null, null),
                        "link", new MethodSetting(false, null, null, null),
                        "card", new MethodSetting(false, null, null, null)))
                .build();
        assertEquals(PricedMethod.allowedTypes(config),
                List.of("card", "apple_pay", "google_pay", "link", "us_bank_account", "klarna"),
                "neither a card nor Link can be turned off");
        assertEquals(PricedMethod.ownPricedTypes(config), List.of("us_bank_account", "klarna"));
        assertFalse(PricedMethod.AFFIRM.allowedBy(config));
        assertTrue(PricedMethod.CARD.allowedBy(null));
        assertFalse(PricedMethod.CARD.optional());
        assertFalse(PricedMethod.LINK.optional(), "Stripe cannot exclude Link, so no switch may claim to");
    }

    /**
     * Step 1's rows (docs/payments.md, "Choosing the method before the payment starts"): the bank debit first, the
     * card next, then every other allowed method in the list's order, never Link; and the names a payment started
     * for one method may be paid by, Link on each (Stripe cannot exclude it), from which the method reads back.
     */
    @Test
    public void stepOneListsTheBankThenTheCardThenTheRestAndEachPickOffersItselfAndLink() {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder().type(ProcessorType.STRIPE)
                .methods(Map.of("klarna", new MethodSetting(true, null, null, null),
                        "cashapp", new MethodSetting(true, null, null, null),
                        "us_bank_account", new MethodSetting(false, null, null, null)))
                .build();
        assertEquals(PricedMethod.choosable(STRIPE), List.of(PricedMethod.BANK, PricedMethod.CARD));
        assertEquals(PricedMethod.choosable(config),
                List.of(PricedMethod.CARD, PricedMethod.KLARNA, PricedMethod.CASHAPP), "the bank turned off");
        assertEquals(PricedMethod.CARD.pickedNames(), List.of("card", "apple_pay", "google_pay", "link"));
        assertEquals(PricedMethod.BANK.pickedNames(), List.of("us_bank_account", "link"));
        assertEquals(PricedMethod.LINK.pickedNames(), List.of("link"));
        final Payment klarna = new Payment();
        klarna.setStartedForMethod("klarna");
        assertEquals(PricedMethod.startedFor(klarna), PricedMethod.KLARNA);
        assertNull(PricedMethod.startedFor(new Payment()), "started for every allowed method: none");
        klarna.setStartedForMethod("apple_pay");
        assertNull(PricedMethod.startedFor(klarna), "a wallet is not a step-1 row");
        assertNull(PricedMethod.startedFor(null));
    }

    /**
     * With the bank debit off and nothing else turned on, every allowed method is the card's names and Link: the
     * same list a card pick stores. A payment started with no method (the apps) still reads as started for none,
     * because the pick is stored ({@code Payment.startedForMethod}), never inferred from that list.
     */
    @Test
    public void aCardOnlyConfigStartedForNoMethodIsNotACardPick() {
        final PaymentProcessorConfig cardOnly = PaymentProcessorConfig.builder().type(ProcessorType.STRIPE)
                .methods(Map.of("us_bank_account", new MethodSetting(false, null, null, null))).build();
        assertEquals(PricedMethod.allowedTypes(cardOnly), PricedMethod.CARD.pickedNames());
        final Payment app = new Payment();
        app.setAllowedMethodTypes(PricedMethod.allowedTypes(cardOnly));
        assertNull(PricedMethod.startedFor(app), "the same list as a card pick, and no pick");
        assertNull(PricedMethod.CARD.pricedFor(), "the card estimate, as a start with no method is priced");
        assertEquals(PricedMethod.ownPricedTypes(cardOnly), List.of(), "nothing a pick could be re-priced to");
        assertEquals(PricedMethod.choosable(cardOnly), List.of(PricedMethod.CARD));
    }

    @Test
    public void aMethodItsProcessorDoesNotPriceIsTheCardEstimate() {
        final PaymentProcessorConfig paypal = PaymentProcessorConfig.builder().type(ProcessorType.PAYPAL).build();
        assertFalse(PricedMethod.appliesTo(ProcessorType.PAYPAL));
        assertFalse(PricedMethod.appliesTo(null));
        assertTrue(PricedMethod.appliesTo(ProcessorType.FAKE));
        assertEquals(PricedMethod.KLARNA.creditFeeCents(paypal, 10_000L),
                PricedMethod.CARD.creditFeeCents(paypal, 10_000L));
        assertEquals(PricedMethod.BANK.donationFeeCents(paypal, 10_000L),
                PricedMethod.CARD.donationFeeCents(paypal, 10_000L));
    }
}
