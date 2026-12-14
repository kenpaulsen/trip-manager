package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.CheckoutConfig;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.OptionChoice;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.RegistrationDraft;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.pay.Captures;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.pay.PricedMethod;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Step 1, "How you pay" (docs/payments.md, "Step 1 lists Stripe's methods"; the owner, 2026-12-14): the payment
 * STARTS on entering step 1, the processor says what it offers, each offered method the app prices is a row with
 * its own total, and the pick re-prices the payment and narrows the processor's order to it. Against the seeded
 * inline fake (card 3.49% + $0.49, the bank debit 0.8% capped at $5, pay-later at its own rate), whose stand-in
 * dashboard offers card, Link, the bank debit, Affirm and Klarna. The one promise under test: the total a row
 * shows is the total its pick charges.
 */
public class PayMethodsTest {
    private static final String PAGE = "http://localhost/trip/payment.jsf";
    /** What the fake's stand-in dashboard offers, as Stripe's computed list would say it. */
    private static final List<String> DASHBOARD = List.of("card", "link", "us_bank_account", "affirm", "klarna");

    private PaymentMailer mailer;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    /** The fake checkout's Link switch marks only a known fake order (local mode, as the whole suite runs). */
    @Test
    public void theFakeLinkSwitchMarksOnlyAKnownOrder() {
        assertFalse(new PayMethods().fakeMarkLink("FAKE-unknown"));
        final FakeProcessor fake = new FakeProcessor(true);
        final String order = fake.createOrder(Payment.builder().payerId(Person.Id.newInstance())
                .totalChargedCents(2000L).build(), "desc", "http://r", "http://c").orderRef();
        assertTrue(new PayMethods().fakeMarkLink(order));
        assertEquals(fake.capture(order).paidBy(), Payment.PaidBy.ofType("link"), "its capture names Link");
    }

    // ------------------------------------------------------------------ the rows

    /**
     * Step 1's order on a $100 payment the payer covers fees on: the bank debit, the card with its wallets after it
     * (hidden rows, drawn where the browser has them), Link at the card's price (an express method too), then the
     * rest by total (Klarna's 5.99% under Affirm's 6%). The badge is the strictly lowest total's, never a wallet's.
     */
    @Test
    public void theRowsAreBankCardWalletsLinkThenTheRestByTotal() {
        final List<PayMethods.Choice> rows = PayMethods.choices(payment(FeesPaidBy.PAYER, null), inlineConfig(),
                DASHBOARD);
        assertEquals(rows.stream().map(PayMethods.Choice::type).toList(), List.of("us_bank_account", "card",
                "apple_pay", "google_pay", "link", "klarna", "affirm"));
        assertEquals(rows.stream().map(PayMethods.Choice::totalCents).toList(),
                List.of(10081L, 10413L, 10413L, 10413L, 10413L, 10670L, 10671L), "each at its own price");
        assertEquals(rows.stream().map(PayMethods.Choice::feeCents).toList(),
                List.of(81L, 413L, 413L, 413L, 413L, 670L, 671L));
        assertEquals(rows.stream().map(PayMethods.Choice::wallet).toList(),
                List.of(false, false, true, true, true, false, false), "the express methods are drawn per device");
        assertEquals(rows.stream().map(PayMethods.Choice::lowestFee).toList(),
                List.of(true, false, false, false, false, false, false), "the bank debit's total is the lowest");
        assertEquals(rows.stream().map(PayMethods.Choice::descKey).toList(),
                List.of("pay.method.bankDesc", "pay.method.cardDesc", "pay.method.applePayDesc",
                        "pay.method.googlePayDesc", "pay.method.linkDesc", "pay.method.laterDesc",
                        "pay.method.laterDesc"));
        assertEquals(rows.stream().map(PayMethods.Choice::labelKey).toList(),
                List.of("labels.paidBy.method.usBankAccount", "labels.paidBy.method.card",
                        "labels.paidBy.method.applePay", "labels.paidBy.method.googlePay",
                        "labels.paidBy.method.link", "labels.paidBy.method.klarna", "labels.paidBy.method.affirm"));
        assertTrue(rows.stream().allMatch(PayMethods.Choice::showsFee), "the payer covers fees");
        assertTrue(rows.stream().noneMatch(PayMethods.Choice::noFee), "every method has a fee here");
        assertTrue(rows.stream().allMatch(row -> "$100.00".equals(row.amountFormatted())),
                "before the fee, the same on every row");
        assertEquals(rows.get(0).feeFormatted(), "$0.81");
        assertEquals(rows.get(0).totalFormatted(), "$100.81");

        final PayMethods methods = new PayMethods();
        assertEquals(methods.shownTotal(rows, "us_bank_account"), "$100.81", "the pick's total");
        assertEquals(methods.shownTotal(rows, null), "$104.13", "no pick: the card's");
        assertEquals(methods.shownTotal(rows.subList(0, 1), "zip"), "$100.81", "no card either: the first row's");
        assertEquals(methods.shownTotal(List.of(), null), "");
        assertEquals(methods.shownTotal(null, null), "");
        assertEquals(methods.labelKey(null), "labels.paidBy.method.");
        assertEquals(methods.labelKey("us_bank_account"), "labels.paidBy.method.usBankAccount");
    }

    /**
     * Only what the processor offers AND the app prices is a row, once each: a method the dashboard has off is no
     * row, nor a method not priced yet (Cash App Pay, Amazon Pay), a name this build does not know, or a wallet's
     * own name (the card's row brings its wallets). A tie for the lowest total has no badge.
     */
    @Test
    public void onlyAnOfferedPricedMethodIsARowAndATieHasNoBadge() {
        final Payment payment = payment(FeesPaidBy.PAYER, null);
        final List<PayMethods.Choice> rows = PayMethods.choices(payment, inlineConfig(), List.of("cashapp", "card",
                "amazon_pay", "wechat_pay", "apple_pay", "link", "card", "zip"));
        assertEquals(rows.stream().map(PayMethods.Choice::type).toList(),
                List.of("card", "apple_pay", "google_pay", "link", "zip"));
        assertTrue(rows.stream().noneMatch(PayMethods.Choice::lowestFee), "the card and Link tie for the lowest");
        assertTrue(PayMethods.choices(payment, inlineConfig(), List.of()).isEmpty(), "nothing offered, no rows");
    }

    /** The organization covers fees: every row is the amount itself, with no fee shown, no "No fee", and no badge. */
    @Test
    public void whenTheOrganizationCoversFeesEveryRowIsTheAmount() {
        final List<PayMethods.Choice> rows = PayMethods.choices(payment(FeesPaidBy.ORGANIZATION, null),
                inlineConfig(), DASHBOARD);
        assertEquals(rows.size(), 7);
        assertEquals(rows.stream().map(PayMethods.Choice::totalCents).distinct().toList(), List.of(10000L));
        assertTrue(rows.stream().allMatch(row -> row.feeCents() == 0L));
        assertTrue(rows.stream().noneMatch(PayMethods.Choice::showsFee));
        assertTrue(rows.stream().noneMatch(PayMethods.Choice::noFee), "no fee line at all, so no \"No fee\" either");
        assertTrue(rows.stream().noneMatch(PayMethods.Choice::lowestFee), "a tie has no lowest fee");
    }

    /**
     * The trip covers the bank debit's fee for a payer who covers the others: the bank's row is the amount with
     * "No fee" and the badge, every other row keeps its fee.
     */
    @Test
    public void aTripThatCoversTheBankFeeShowsTheBankRowWithNoFee() {
        final List<PayMethods.Choice> rows = PayMethods.choices(payment(FeesPaidBy.PAYER, Boolean.TRUE),
                inlineConfig(), DASHBOARD);
        final PayMethods.Choice bank = rows.get(0);
        assertEquals(bank.type(), "us_bank_account");
        assertEquals(bank.feeCents(), 0L);
        assertEquals(bank.totalCents(), 10000L);
        assertTrue(bank.noFee());
        assertTrue(bank.lowestFee());
        assertEquals(rows.get(1).type(), "card");
        assertEquals(rows.get(1).feeCents(), 413L, "the card's fee is still the payer's");
        assertEquals(rows.get(1).totalCents(), 10413L);
        assertFalse(rows.get(1).noFee());
        assertEquals(rows.get(5).feeCents(), 670L, "and Klarna's");
    }

    /** Each row names its mark once, for the page's one image; a method with no published mark has none. */
    @Test
    public void eachRowNamesItsMarkFile() {
        final Map<String, String> marks = new HashMap<>();
        PayMethods.choices(payment(FeesPaidBy.PAYER, null), inlineConfig(), DASHBOARD)
                .forEach(row -> marks.put(row.type(), String.valueOf(row.markFile())));
        assertEquals(marks.get("card"), "card.svg");
        assertEquals(marks.get("us_bank_account"), "us_bank_account.svg");
        assertEquals(marks.get("klarna"), "klarna.svg");
        assertEquals(marks.get("affirm"), "affirm.png", "Affirm publishes no SVG");
        assertEquals(marks.get("link"), "null", "Link has no official file: the page's plain icon");
    }

    // ------------------------------------------------------------------ the start and the park

    /**
     * Entering step 1 starts the payment for every priced method at the card estimate, and the processor says what
     * it offers; parking it hands step 1 and step 2 every scalar they read, and says the host goes to step 1.
     */
    @Test
    public void theStartOffersEveryPricedMethodAndParkingItGoesToStepOne() throws IOException {
        final Person payer = TestPeople.savedPerson("park");
        final Trip trip = inlineTrip(FeesPaidBy.PAYER, null);
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PaymentCommands.Start started = start(payments, payer, trip, "20");
        assertEquals(started.getOfferedTypes(), String.join(",", DASHBOARD), "the fake's dashboard");
        assertEquals(started.getTotalCents(), 2124L, "the card estimate until a pick");
        assertEquals(started.getAllowedTypes(), String.join(",", PricedMethod.allowedTypes()));
        final Payment stored = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
        assertEquals(stored.getAllowedMethodTypes(), PricedMethod.allowedTypes());
        assertNull(stored.getStartedForMethod(), "no pick yet");
        assertNull(stored.getBankFeeCovered(), "the trip covers no bank fee");

        final Map<String, Object> view = new HashMap<>();
        view.put("payMethodPick", "card");
        assertEquals(methodsFor(payments).park(view, started), "choose");
        assertEquals(view.keySet(), Set.of("payPaymentId", "payOffered", "payMethodPick", "payClientSecret",
                "payPublishableKey", "payScriptUrl", "payTotal", "payMerchant", "payEmail", "payPayerPays",
                "payAllowedMethods", "payOwnPriced", "payMethodFee"));
        assertEquals(view.get("payPaymentId"), started.getPaymentId());
        assertEquals(view.get("payOffered"), started.getOfferedTypes());
        assertEquals(view.get("payMethodPick"), "", "a fresh start has no pick");
        assertEquals(view.get("payTotal"), "$21.24");
        assertEquals(view.get("payMethodFee"), "$1.24");
        assertEquals(view.get("payPayerPays"), Boolean.TRUE);

        final List<PayMethods.Choice> rows = methodsFor(payments).choices(view);
        assertEquals(rows.stream().map(PayMethods.Choice::type).toList(), List.of("us_bank_account", "card",
                "apple_pay", "google_pay", "link", "affirm", "klarna"), "Affirm and Klarna tie at $20: as offered");
        assertEquals(rows.stream().map(PayMethods.Choice::totalCents).toList(),
                List.of(2017L, 2124L, 2124L, 2124L, 2124L, 2160L, 2160L));
    }

    /** A processor that does not say what it offers goes straight to the form, as before step 1 existed. */
    @Test
    public void aStartThatSaysNothingOfferedGoesStraightToTheForm() throws IOException {
        final Person payer = TestPeople.savedPerson("silent");
        final PaymentProcessor silent = Mockito.mock(PaymentProcessor.class);
        Mockito.when(silent.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline("pi_silent", "pk", "sec"));
        final PaymentCommands payments = paymentsFor(payer, (cfg, sandbox) -> silent);
        final PaymentCommands.Start started = start(payments, payer, inlineTrip(FeesPaidBy.PAYER, null), "20");
        assertNull(started.getOfferedTypes());
        final Map<String, Object> view = new HashMap<>();
        final PayMethods methods = methodsFor(payments);
        assertEquals(methods.park(view, started), "inline");
        assertTrue(methods.choices(view).isEmpty(), "no rows: nothing was offered");
    }

    /** Step 1's rows are the caller's own payment's only: another payer's, or none parked, shows nothing. */
    @Test
    public void anotherPayersPaymentHasNoRowsAndCannotBePicked() throws IOException {
        final Person payer = TestPeople.savedPerson("owner");
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final Map<String, Object> view = new HashMap<>();
        methodsFor(payments).park(view, start(payments, payer, inlineTrip(FeesPaidBy.PAYER, null), "20"));
        final Person other = TestPeople.savedPerson("other");
        final PayMethods theirs = methodsFor(paymentsFor(other, PaymentProcessors::forConfig));
        assertTrue(theirs.choices(view).isEmpty());
        assertTrue(theirs.choices(new HashMap<>()).isEmpty(), "nothing parked");
        assertTrue(theirs.choices(null).isEmpty());
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(theirs.pick(view, "us_bank_account"));
            assertEquals(request.growls().size(), 1, request.growls().toString());
        }
        assertNull(DAO.getInstance().getPayment((String) view.get("payPaymentId")).orElseThrow()
                .getStartedForMethod(), "nothing picked");
    }

    // ------------------------------------------------------------------ the pick

    /**
     * Each pick re-prices the SAME payment to the row's total and narrows it to that method; going back and picking
     * again prices it afresh. A wallet picks the card (the page keeps the wallet's name), and Link is the card's price
     * offering Link alone. The view's step-2 values follow every pick.
     */
    @Test
    public void eachPickRepricesTheSamePaymentToItsRowAndCanBeRedone() throws IOException {
        final Person payer = TestPeople.savedPerson("pick");
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payments);
        final Map<String, Object> view = new HashMap<>();
        methods.park(view, start(payments, payer, inlineTrip(FeesPaidBy.PAYER, null), "20"));
        final String paymentId = (String) view.get("payPaymentId");
        final Map<String, Long> shown = new HashMap<>();
        methods.choices(view).forEach(row -> shown.put(row.type(), row.totalCents()));

        assertTrue(methods.pick(view, "us_bank_account"));
        Payment stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getTotalChargedCents(), (long) shown.get("us_bank_account"), "the row's total");
        assertEquals(stored.getPricedForMethod(), "us_bank_account");
        assertEquals(stored.getStartedForMethod(), "us_bank_account");
        assertEquals(stored.getAllowedMethodTypes(), List.of("us_bank_account", "link"));
        assertEquals(stored.getCreditFeeCents(), 17L);
        assertEquals(view.get("payTotal"), "$20.17");
        assertEquals(view.get("payMethodFee"), "$0.17");
        assertEquals(view.get("payPayerPays"), Boolean.TRUE);
        assertEquals(view.get("payAllowedMethods"), "us_bank_account,link");
        assertEquals(view.get("payOwnPriced"), "us_bank_account");
        assertEquals(view.get("payMethodPick"), "us_bank_account");
        assertEquals(view.get("payClientSecret"), stored.getOrderRef() + "_secret_us_bank_account,link",
                "the fake's form learns what it offers from its secret");
        assertEquals(PayMethods.methodOf("us_bank_account"), PricedMethod.BANK);

        // Back to step 1, a wallet this time: the card, at the card's total.
        assertEquals(methods.reopen(paymentId), "back");
        assertTrue(methods.pick(view, "apple_pay"));
        stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getTotalChargedCents(), (long) shown.get("apple_pay"));
        assertEquals(stored.getTotalChargedCents(), 2124L);
        assertNull(stored.getPricedForMethod(), "the card estimate");
        assertEquals(stored.getStartedForMethod(), "card", "a wallet is stored as the card");
        assertEquals(stored.getAllowedMethodTypes(), PricedMethod.CARD.pickedNames());
        assertEquals(view.get("payMethodPick"), "apple_pay", "the page opens step 2 on the wallet");
        assertEquals(view.get("payOwnPriced"), "");
        assertEquals(PayMethods.methodOf("google_pay"), PricedMethod.CARD);

        assertTrue(methods.pick(view, "link"));
        stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getTotalChargedCents(), (long) shown.get("link"), "Link at the card's price");
        assertEquals(stored.getStartedForMethod(), "link");
        assertEquals(stored.getAllowedMethodTypes(), List.of("link"));

        assertTrue(methods.pick(view, "klarna"));
        stored = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(stored.getTotalChargedCents(), (long) shown.get("klarna"));
        assertEquals(stored.getPricedForMethod(), "klarna");
        assertEquals(view.get("payTotal"), "$21.60");
        assertEquals(stored.getStatus(), Payment.Status.CREATED, "the same payment, still open");
        assertEquals(DAO.getInstance().paymentIdsOf(payer.getId()), List.of(paymentId), "one payment, never two");
    }

    /** What the processor's order keeps for each pick: Link only beside a card, which Stripe needs to take it. */
    @Test
    public void thePickNarrowsTheProcessorToWhatItKeeps() throws IOException {
        final Person payer = TestPeople.savedPerson("narrow");
        final PaymentProcessor processor = offering("pi_narrow");
        final PaymentCommands payments = paymentsFor(payer, (cfg, sandbox) -> processor);
        final PayMethods methods = methodsFor(payments);
        final Map<String, Object> view = new HashMap<>();
        methods.park(view, start(payments, payer, inlineTrip(FeesPaidBy.PAYER, null), "20"));
        assertTrue(methods.pick(view, "us_bank_account"));
        Mockito.verify(processor).narrow("pi_narrow", 2017L, List.of("us_bank_account"));
        assertTrue(methods.pick(view, "link"));
        Mockito.verify(processor).narrow("pi_narrow", 2124L, List.of("card"));
        assertTrue(methods.pick(view, "google_pay"));
        Mockito.verify(processor, Mockito.times(2)).narrow("pi_narrow", 2124L, List.of("card"));
        assertEquals(PayMethods.keptTypes(PricedMethod.KLARNA), List.of("klarna"));
        assertEquals(PayMethods.keptTypes(PricedMethod.LINK), List.of("card"));
        assertEquals(PayMethods.keptTypes(PricedMethod.CARD), List.of("card"));
    }

    /**
     * A pick the page cannot take keeps the payer on step 1 with words, and nothing changes: no row picked, a method
     * the processor did not offer (Zip, off at this dashboard), one the app does not price even when offered (Cash
     * App Pay), an unknown name, a processor that refuses the narrowing, a payment no longer open.
     */
    @Test
    public void aPickThePageCannotTakeChangesNothing() throws IOException {
        final Person payer = TestPeople.savedPerson("refuse");
        final PaymentProcessor processor = offering("pi_refuse");
        final PaymentCommands payments = paymentsFor(payer, (cfg, sandbox) -> processor);
        final PayMethods methods = methodsFor(payments);
        final Map<String, Object> view = new HashMap<>();
        methods.park(view, start(payments, payer, inlineTrip(FeesPaidBy.PAYER, null), "20"));
        view.put("payOffered", view.get("payOffered") + ",cashapp");
        final String paymentId = (String) view.get("payPaymentId");
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(methods.pick(view, null));
            assertFalse(methods.pick(view, " "));
            assertFalse(methods.pick(view, "zip"));
            assertFalse(methods.pick(view, "cashapp"));
            assertFalse(methods.pick(view, "wechat_pay"));
            assertEquals(request.growls().subList(0, 3), List.of(Text.get("feedback.payMethods.chooseFirst"),
                    Text.get("feedback.payMethods.chooseFirst"), Text.get("feedback.payMethods.notOffered",
                            Text.get("labels.paidBy.method.zip"))));
            assertEquals(request.growls().size(), 5);
        }
        Mockito.verify(processor, Mockito.never()).narrow(ArgumentMatchers.any(), ArgumentMatchers.anyLong(),
                ArgumentMatchers.any());

        Mockito.when(processor.narrow(ArgumentMatchers.any(), ArgumentMatchers.anyLong(), ArgumentMatchers.any()))
                .thenThrow(new PaymentProcessor.ProcessorException("too late"));
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(methods.pick(view, "us_bank_account"));
            assertEquals(request.growls().size(), 1);
            assertTrue(request.growls().get(0).contains(Text.get("feedback.payMethods.notChanged",
                    Text.get("labels.paidBy.method.usBankAccount"))), request.growls().toString());
        }
        final Payment unchanged = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(unchanged.getTotalChargedCents(), 2124L, "still the card estimate");
        assertNull(unchanged.getPricedForMethod());
        assertNull(unchanged.getStartedForMethod());
        assertEquals(unchanged.getAllowedMethodTypes(), PricedMethod.allowedTypes());
        assertEquals(view.get("payMethodPick"), "", "the view kept no pick");
    }

    /** A payment no longer open is neither picked nor reopened: step 2's way back shows how it ended instead. */
    @Test
    public void aCanceledPaymentIsNotPickedAndReopensAsItsResult() throws IOException {
        final Person payer = TestPeople.savedPerson("reopen");
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payments);
        final Map<String, Object> view = new HashMap<>();
        methods.park(view, start(payments, payer, inlineTrip(FeesPaidBy.PAYER, null), "20"));
        final String paymentId = (String) view.get("payPaymentId");
        assertEquals(methods.reopen(paymentId), "back", "open: pick again on the same payment");
        assertEquals(methods.giveUp(paymentId), "back");
        assertEquals(methods.reopen(paymentId), "result");
        assertEquals(methods.reopen("no-such-payment"), "result");
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertFalse(methods.pick(view, "us_bank_account"));
            assertEquals(request.growls().size(), 1);
        }
        assertNull(DAO.getInstance().getPayment(paymentId).orElseThrow().getStartedForMethod());
    }

    /**
     * Step 2's ways back ({@code giveUp}): "back" once the payment was given up, or nothing of it is open any more;
     * "stay" while it is still open and could not be given up (the processor is settling it or could not be asked,
     * or it is someone else's), so the payer cannot start a second payment for the same balance; "result" when it
     * went through after all.
     */
    @Test
    public void givingUpAPaymentSaysWhereStepTwoGoes() {
        assertEquals(giveUpWith(true, "CREATED"), "back", "canceled now");
        assertEquals(giveUpWith(false, "CANCELLED"), "back", "already canceled");
        assertEquals(giveUpWith(false, "FAILED"), "back", "already failed");
        assertEquals(giveUpWith(false, "CREATED"), "stay", "open, and the processor would not let it go");
        assertEquals(giveUpWith(false, null), "stay", "unknown, or another payer's: never a second payment");
        assertEquals(giveUpWith(false, "RECORDED"), "result", "it went through after all");
        assertEquals(giveUpWith(false, "CAPTURED"), "result", "captured, held or not, is shown as its result");
    }

    /** {@link PayMethods#giveUp} over a payments bean whose cancel answers {@code canceled} and state {@code state}. */
    private static String giveUpWith(final boolean canceled, final String state) {
        final PaymentCommands payments = Mockito.mock(PaymentCommands.class);
        Mockito.when(payments.cancelPayment("p1")).thenReturn(canceled);
        Mockito.when(payments.stateOf("p1")).thenReturn(state);
        return new PayMethods(() -> payments).giveUp("p1");
    }

    // ------------------------------------------------------------------ the trip covers the bank fee

    /**
     * A trip whose payer covers fees but whose organization covers a bank debit's (the owner, 2026-12-14): the
     * payment keeps that from its start; a bank pick charges the amount alone and the payer no longer covers ITS
     * fee, while a card pick after going back charges the card's fee again.
     */
    @Test
    public void aBankPickOnATripThatCoversItChargesNoFeeAndACardPickDoes() throws IOException {
        final Person payer = TestPeople.savedPerson("covered");
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payments);
        final Map<String, Object> view = new HashMap<>();
        final PaymentCommands.Start started = start(payments, payer, inlineTrip(FeesPaidBy.PAYER, Boolean.TRUE),
                "20");
        assertEquals(started.getTotalCents(), 2124L, "the card estimate until a pick");
        methods.park(view, started);
        final String paymentId = started.getPaymentId();
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getBankFeeCovered(), Boolean.TRUE);
        final PayMethods.Choice bankRow = methods.choices(view).get(0);
        assertTrue(bankRow.noFee());
        assertEquals(bankRow.totalCents(), 2000L);

        assertTrue(methods.pick(view, "us_bank_account"));
        final Payment bank = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(bank.getTotalChargedCents(), 2000L, "the amount, no fee on top");
        assertEquals(bank.getPricedForMethod(), "us_bank_account");
        assertFalse(bank.isPayerPaysFee(), "the bank debit's fee is the organization's");
        assertEquals(bank.getCreditFeeCents(), 17L, "the fee is stored, never charged");
        assertEquals(view.get("payPayerPays"), Boolean.FALSE);
        assertEquals(view.get("payMethodFee"), "");
        assertEquals(view.get("payTotal"), "$20.00");

        assertTrue(methods.pick(view, "card"));
        final Payment card = DAO.getInstance().getPayment(paymentId).orElseThrow();
        assertEquals(card.getTotalChargedCents(), 2124L);
        assertTrue(card.isPayerPaysFee(), "a card's fee is still the payer's");
        assertEquals(view.get("payMethodFee"), "$1.24");
        assertEquals(view.get("payPayerPays"), Boolean.TRUE);

        // The waiver is a payer-pays setting: a trip whose organization covers every fee stores none.
        final PaymentCommands.Start orgPays = start(payments, payer, inlineTrip(FeesPaidBy.ORGANIZATION,
                Boolean.TRUE), "20");
        assertNull(DAO.getInstance().getPayment(orgPays.getPaymentId()).orElseThrow().getBankFeeCovered());
    }

    /** The apps' re-price ({@code selectMethod}) follows the same rule: a bank debit free of fee, a card not. */
    @Test
    public void theAppsRepriceABankDebitOnACoveringTripToNoFee() throws IOException {
        final Person payer = TestPeople.savedPerson("appcover");
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PaymentCommands.Start started = payments.startPayment(inlineTrip(FeesPaidBy.PAYER, Boolean.TRUE),
                Map.of(payer.getId().getValue(), "20"), null, false, PAGE);
        assertEquals(started.getTotalCents(), 2124L);
        final PaymentCommands.Reprice bank = payments.selectMethod(started.getPaymentId(), "us_bank_account");
        assertTrue(bank.changed());
        assertEquals(bank.totalCents(), 2000L, "no fee on a bank debit");
        assertEquals(bank.creditFeeCents(), 0L, "the apps' processing-fee line: none of it is the payer's");
        assertEquals(bank.pricedForMethod(), "us_bank_account");
        assertFalse(DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow().isPayerPaysFee());
        final PaymentCommands.Reprice card = payments.selectMethod(started.getPaymentId(), "card");
        assertTrue(card.changed());
        assertEquals(card.totalCents(), 2124L, "the card's fee restored");
        assertEquals(card.creditFeeCents(), 124L);
        assertNull(card.pricedForMethod());
        assertTrue(DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow().isPayerPaysFee());
        final PaymentCommands.Reprice klarna = payments.selectMethod(started.getPaymentId(), "klarna");
        assertEquals(klarna.totalCents(), 2160L, "pay-later keeps its own fee");
        assertEquals(klarna.creditFeeCents(), 160L);
    }

    /**
     * A trip that covers the bank fee (the owner, 2026-12-14): a bank debit is credited whole whatever its fee, and
     * only a real bank debit gets that cover (the review of 2026-12-14): Link paying the bank-priced total keeps its
     * own fee, credited short by what it cost over the bank quote.
     */
    @Test
    public void onlyARealBankDebitGetsTheCoveredBankFee() throws IOException {
        final Captured byBank = captureLink(TestPeople.savedPerson("cbank"), FeesPaidBy.PAYER, Boolean.TRUE,
                "us_bank_account", 2000L, OptionalLong.of(16L), "us_bank_account");
        assertEquals(byBank.outcome().getStatus(), "recorded", byBank.outcome().getMessage());
        final Payment bank = DAO.getInstance().getPayment(byBank.paymentId()).orElseThrow();
        assertNull(bank.getFeeShortfallCents());
        assertEquals(bank.getCreditedCents(), 2000L);

        final long quoted = DAO.getInstance().getPayment(byBank.paymentId()).orElseThrow().getCreditFeeCents();
        // A card here is held (the bank pick's allow-list), so Link stands for any method that is not a bank debit.
        final Captured byLink = captureLink(TestPeople.savedPerson("clink"), FeesPaidBy.PAYER, Boolean.TRUE,
                "us_bank_account", 2000L, cardFee(2000L), "link");
        assertEquals(byLink.outcome().getStatus(), "recorded", byLink.outcome().getMessage());
        final Payment link = DAO.getInstance().getPayment(byLink.paymentId()).orElseThrow();
        assertEquals(link.getFeeShortfallCents(), Long.valueOf(cardFee(2000L).getAsLong() - quoted),
                "Link paying a covered bank total keeps its own fee, over the bank quote");

        final Captured noFee = captureLink(TestPeople.savedPerson("cnofee"), FeesPaidBy.PAYER, Boolean.TRUE,
                "us_bank_account", 2000L, OptionalLong.empty(), "us_bank_account");
        assertEquals(noFee.outcome().getStatus(), "recorded", "no fee to wait for");
    }

    // ------------------------------------------------------------------ Link at capture: the price follows the pick

    @Test
    public void aKlarnaPickPaidThroughLinkAtKlarnasFeeRecords() throws IOException {
        final Person payer = TestPeople.savedPerson("klink");
        final PricedMethod.MethodFee klarna = PricedMethod.KLARNA.feeUnder(inlineConfig());
        final Captured captured = captureLink(payer, FeesPaidBy.PAYER, null, "klarna", 2160L, OptionalLong.of(
                MoneyMath.processorFeeCents(2160L, klarna.bps(), klarna.fixedCents(), klarna.capCents())), "link");
        assertEquals(captured.outcome().getStatus(), "recorded", captured.outcome().getMessage());
        final Payment stored = DAO.getInstance().getPayment(captured.paymentId()).orElseThrow();
        assertEquals(stored.getPaidBy().type(), "klarna", "Klarna, through Link");
        assertEquals(stored.getPaidBy().wallet(), "link");
    }

    /**
     * Link funded by a card paying a bank-priced total is recorded (the owner, 2026-12-13), and the payer's credit
     * is the total paid less the processor's actual fee, so the card fee over the bank's comes off the $20.00
     * entered. Link funded by the bank account it was priced for credits the whole $20.00.
     */
    @Test
    public void aBankPickPaidThroughLinkAtACardFeeIsCreditedTheDifferenceLess() throws IOException {
        final Person payer = TestPeople.savedPerson("blink");
        final OptionalLong card = cardFee(2017L);
        final Captured short20 = captureLink(payer, FeesPaidBy.PAYER, null, "us_bank_account", 2017L, card, "link");
        assertEquals(short20.outcome().getStatus(), "recorded", "a card through Link at the bank's price");
        final Payment stored = DAO.getInstance().getPayment(short20.paymentId()).orElseThrow();
        final PricedMethod.MethodFee bank = PricedMethod.BANK.feeUnder(inlineConfig());
        final long bankFee = MoneyMath.processorFeeCents(2017L, bank.bps(), bank.fixedCents(), bank.capCents());
        // Measured against the fee the payment was quoted (stored when it was priced), not the rate on the gross.
        final long quoted = stored.getCreditFeeCents() + stored.getDonationFeeCents();
        assertNull(stored.getHeldReason());
        assertEquals(stored.getFeeShortfallCents(), Long.valueOf(card.getAsLong() - quoted));
        assertEquals(stored.getCreditedCents(), 2000L - (card.getAsLong() - quoted));
        assertEquals(stored.getPaidBy().type(), "link", "not the bank's fee, so not named the bank");

        final Captured byBank = captureLink(TestPeople.savedPerson("blink2"), FeesPaidBy.PAYER, null,
                "us_bank_account", 2017L, OptionalLong.of(bankFee), "link");
        assertEquals(byBank.outcome().getStatus(), "recorded", "Link funded by the bank account it was priced for");
        assertNull(DAO.getInstance().getPayment(byBank.paymentId()).orElseThrow().getFeeShortfallCents());
    }

    /**
     * The organization covers the fee: Link funded by a card where the bank was picked is recorded whole (the
     * organization absorbs whatever the processor takes), and a capture with no fee yet is recorded at once.
     */
    @Test
    public void anOrganizationPaysBankPickIsRecordedWholeThroughLink() throws IOException {
        final Captured card = captureLink(TestPeople.savedPerson("olink"), FeesPaidBy.ORGANIZATION, null,
                "us_bank_account", 2000L, cardFee(2000L), "link");
        assertEquals(card.outcome().getStatus(), "recorded", "a card through Link where the bank was picked");
        final Payment stored = DAO.getInstance().getPayment(card.paymentId()).orElseThrow();
        assertNull(stored.getFeeShortfallCents(), "the organization absorbs the fee");
        assertEquals(stored.getCreditedCents(), 2000L);

        final Captured noFee = captureLink(TestPeople.savedPerson("olink2"), FeesPaidBy.ORGANIZATION, null,
                "us_bank_account", 2000L, OptionalLong.empty(), "link");
        assertEquals(noFee.outcome().getStatus(), "recorded", "no fee to wait for");
    }

    /** A payer-pays capture whose fee is not posted yet waits for it: received, on the balance in a moment. */
    @Test
    public void aPayerPaysCaptureWithNoFeeYetWaitsForIt() throws IOException {
        final Captured waiting = captureLink(TestPeople.savedPerson("plink"), FeesPaidBy.PAYER, null, "card", 2124L,
                OptionalLong.empty(), "link");
        assertEquals(waiting.outcome().getStatus(), "pending");
        assertEquals(waiting.outcome().getKind(), PaymentResults.RECORDING);
        assertEquals(waiting.outcome().getMessage(), Text.get("feedback.paymentCommands.awaitingFee"));
        assertEquals(DAO.getInstance().getPayment(waiting.paymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED, "nothing moved");
    }

    /** The fake's card fee (its default rate) on {@code gross}. */
    private static OptionalLong cardFee(final long gross) {
        return OptionalLong.of(MoneyMath.processorFeeCents(gross, ProcessorType.FAKE.getDefaultFeeBps(),
                ProcessorType.FAKE.getDefaultFeeFixedCents(), 0));
    }

    /**
     * A $20 payment ({@code fees} covering its fee, {@code bankCovered} the trip's bank waiver) started, {@code type}
     * picked on step 1, and captured as {@code paidWith} at {@code gross}.
     */
    private Captured captureLink(final Person payer, final FeesPaidBy fees, final Boolean bankCovered,
            final String type, final long gross, final OptionalLong fee, final String paidWith) throws IOException {
        final String intent = "pi_link_" + RandomData.genAlpha(8);
        final PaymentProcessor processor = offering(intent);
        Mockito.when(Captures.of(processor, intent)).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, intent, gross, fee, paidWith));
        final PaymentCommands payments = paymentsFor(payer, (cfg, sandbox) -> processor);
        final PayMethods methods = methodsFor(payments);
        final Map<String, Object> view = new HashMap<>();
        final PaymentCommands.Start started = start(payments, payer, inlineTrip(fees, bankCovered), "20");
        methods.park(view, started);
        assertTrue(methods.pick(view, type), type);
        assertEquals(DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow().getTotalChargedCents(),
                gross, "the pick's total is what is captured");
        return new Captured(started.getPaymentId(), payments.completePayment(started.getPaymentId(), null));
    }

    private record Captured(String paymentId, PaymentCommands.Completion outcome) {
    }

    // ------------------------------------------------------------------ a registration checkout

    @Test
    public void aPricedRegistrationStartsOnStepOneAndThePickChargesTheRowsTotal() throws IOException {
        final Person person = TestPeople.savedPerson("co");
        new OrgCommands(() -> new Caller(person.getId(), true, AuditActor.system(), new PrivilegeCommands()))
                .addMember(FakeData.CFPW_ORG_ID, person.getId());
        final Trip trip = pricedInlineTrip();
        final RegistrationDraft draft = new RegistrationDraft();
        draft.getSel().put(person.getId().getValue(), Boolean.TRUE);
        final Registration reg = new Registration("draft", person.getId());
        reg.getOptions().put("1", "full");
        draft.getRegs().put(person.getId().getValue(), reg);
        final PaymentCommands payments = paymentsFor(person, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payments);
        final CheckoutCommands checkout = new CheckoutCommands(callerOf(person), () -> payments, LocalDateTime::now);

        final CheckoutCommands.Started started = checkout.start(trip, draft, List.of(person), null, false,
                "http://localhost/trip/joinTrip.jsf");
        assertNotNull(started.start());
        final Map<String, Object> view = new HashMap<>();
        assertEquals(methods.park(view, started.start()), "choose");
        final List<PayMethods.Choice> rows = methods.choices(view);
        assertEquals(rows.get(0).amountFormatted(), "$150.00", "the party owes $150.00 now");
        assertEquals(rows.get(0).type(), "us_bank_account");
        assertTrue(methods.pick(view, "us_bank_account"));
        final Payment stored = DAO.getInstance().getPayment(started.start().getPaymentId()).orElseThrow();
        assertEquals(stored.getTotalChargedCents(), rows.get(0).totalCents(), "the row's total is charged");
        assertEquals(stored.getPricedForMethod(), "us_bank_account");
        assertTrue(stored.hasCheckout());
    }

    // ------------------------------------------------------------------ a store order

    @Test
    public void aStoreOrderStartsOnStepOneAndTheOrganizationKeepsTheFee() throws IOException {
        final Person buyer = TestPeople.savedPerson("shopper");
        final TestShops.Shop shop = TestShops.open("Methods");
        final PaymentProcessorConfig.Id inline = PaymentProcessorConfig.Id.newInstance();
        assertTrue(DAO.getInstance().savePaymentProcessorConfig(PaymentProcessorConfig.builder().id(inline)
                .orgId(Organization.Id.from(shop.orgId())).label("Inline").type(ProcessorType.FAKE)
                .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX).enabled(true)
                .publicConfig(new HashMap<>(Map.of("inline", "true"))).created(LocalDateTime.now())
                .build()));
        shop.changeSettings(settings -> settings.setProcessorConfigId(inline.getValue()));
        final StoreFlow flow = StoreFlow.of(buyer);
        final PayMethods methods = new PayMethods(flow::payments);

        final PaymentCommands.Start started;
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(shop.orgId(),
                List.of(new CartLine(shop.mugVariantId(), 1)))) {
            started = flow.checkout().begin(shop.orgId(), shop.pickupId(), TestShops.MUG_TOTAL_CENTS, true, false,
                    StoreFlow.PAGE_URL);
            assertNotNull(started, request.growls().toString());
        }
        final Map<String, Object> view = new HashMap<>();
        assertEquals(methods.park(view, started), "choose");
        final List<PayMethods.Choice> rows = methods.choices(view);
        assertEquals(rows.stream().map(PayMethods.Choice::type).toList(),
                List.of("us_bank_account", "card", "apple_pay", "google_pay", "link", "affirm", "klarna"));
        assertTrue(rows.stream().allMatch(row -> row.totalCents() == TestShops.MUG_TOTAL_CENTS && !row.showsFee()),
                "the price shown is the price: no fee, ever");
        assertTrue(methods.pick(view, "card"));
        final Payment stored = flow.payment(started.getPaymentId());
        assertEquals(stored.getTotalChargedCents(), TestShops.MUG_TOTAL_CENTS);
        assertEquals(stored.getFeesPaidBy(), FeesPaidBy.ORGANIZATION);
        assertEquals(stored.getAllowedMethodTypes(), PricedMethod.CARD.pickedNames());
        assertNull(stored.getPricedForMethod());
        assertEquals(view.get("payMethodFee"), "", "the organization covers it");
    }

    // ------------------------------------------------------------------ fixtures

    private static PaymentProcessorConfig inlineConfig() {
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(FakeData.CFPW_ORG_ID),
                PaymentProcessorConfig.Id.from(FakeData.CFPW_INLINE_PROCESSOR_ID),
                Cached.NO).orElseThrow();
    }

    /** A $100 payment not saved anywhere, {@code fees} covering its fee and {@code bankCovered} its bank waiver. */
    private static Payment payment(final FeesPaidBy fees, final Boolean bankCovered) {
        final Payment payment = Payment.builder().feesPaidBy(fees)
                .allocations(List.of(new Payment.Allocation(Person.Id.newInstance(), 10_000L))).build();
        payment.setBankFeeCovered(bankCovered);
        return payment;
    }

    /** A mocked inline processor whose order {@code intent} offers the fake's dashboard. */
    private static PaymentProcessor offering(final String intent) {
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline(intent, "pk", "sec", null,
                        DASHBOARD));
        return processor;
    }

    /** The payment page's start: {@code dollars} for the payer on {@code trip}. */
    private static PaymentCommands.Start start(final PaymentCommands payments, final Person payer, final Trip trip,
            final String dollars) {
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        final PaymentCommands.Start started = payments.startPayment(trip, form, Map.of("L0", dollars), null, false,
                PAGE);
        assertNotNull(started, "started");
        return started;
    }

    /** A CFPW trip paid through the inline fake, {@code fees} covering its fee, {@code bankCovered} its bank's. */
    private static Trip inlineTrip(final FeesPaidBy fees, final Boolean bankCovered) throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Methods " + RandomData.genAlpha(5))
                .orgId(FakeData.CFPW_ORG_ID).build();
        trip.getPaymentConfig().setProcessorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID);
        trip.getPaymentConfig().setFeesPaidBy(fees);
        trip.getPaymentConfig().setBankFeeCovered(bankCovered);
        assertTrue(DAO.getInstance().saveTrip(trip));
        return trip;
    }

    /** A conference paid through the inline fake: Full weekend $150, payer-pays. */
    private static Trip pricedInlineTrip() throws IOException {
        final RegistrationOption admission = new RegistrationOption(1, "Admission", "", true,
                RegistrationOption.QuestionType.CHOICE, true,
                List.of(new OptionChoice("full", "Full weekend", 15000L, null, null, null, null)));
        final CheckoutConfig policy = new CheckoutConfig(Boolean.TRUE, Boolean.TRUE, null, null, List.of(), List.of(),
                null, null);
        final Trip trip = Trip.builder().title("Checkout methods " + RandomData.genAlpha(6)).kind(TripKind.CONFERENCE)
                .orgId(FakeData.CFPW_ORG_ID).startDate(LocalDate.now().plusDays(40).atStartOfDay())
                .endDate(LocalDate.now().plusDays(42).atStartOfDay()).regOptions(List.of(admission)).checkout(policy)
                .build();
        trip.setChatEnabled(false);
        trip.getPaymentConfig().setProcessorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID);
        trip.getPaymentConfig().setFeesPaidBy(FeesPaidBy.PAYER);
        assertTrue(DAO.getInstance().saveTrip(trip));
        return trip;
    }

    private static PayMethods methodsFor(final PaymentCommands payments) {
        return new PayMethods(() -> payments);
    }

    private static Supplier<Caller> callerOf(final Person person) {
        final PrivilegeCommands privs = Mockito.mock(PrivilegeCommands.class);
        Mockito.when(privs.check(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(false);
        return () -> new Caller(person.getId(), false, new AuditActor(person.getEmail(), person.getId().getValue()),
                privs);
    }

    private PaymentCommands paymentsFor(final Person person,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors) {
        final Supplier<Caller> callerSource = callerOf(person);
        mailer = Mockito.mock(PaymentMailer.class);
        final CheckoutCommands[] checkout = new CheckoutCommands[1];
        final PaymentCommands payments = new PaymentCommands(callerSource, new OrgCommands(callerSource),
                new AuditCommands(), new PaymentRecorder(), processors, () -> mailer, () -> checkout[0]);
        checkout[0] = new CheckoutCommands(callerSource, () -> payments, LocalDateTime::now);
        return payments;
    }
}
