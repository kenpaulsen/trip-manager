package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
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
 * Step 1, "How you pay" (docs/payments.md, "Choosing the method before the payment starts"): the rows a page shows
 * and the payment a row starts, against the seeded inline fake (card $3.49% + $0.49, the bank debit 0.8% capped at
 * $5, Klarna on at 5.99% + $0.30). The one promise under test: the total a row shows is the total its payment
 * charges, and that payment offers that method alone (and Link, which Stripe cannot exclude).
 */
public class PayMethodsTest {
    private static final String PAGE = "http://localhost/trip/payment.jsf";

    private PaymentMailer mailer;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ the rows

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
        return new PayMethods(() -> payments, CheckoutCommands::new, StoreCheckoutCommands::new, StoreAccess::new)
                .giveUp("p1");
    }

    @Test
    public void theRowsAreTheAllowListBankFirstEachPricedByTheOneFeeRule() throws IOException {
        final Person payer = TestPeople.savedPerson("rows");
        final Trip trip = inlineTrip(FeesPaidBy.PAYER);
        final List<PayMethods.Choice> rows = methodsFor(payer).forTrip(trip, Map.of("L0", "20"), null);
        assertEquals(rows.stream().map(PayMethods.Choice::type).toList(),
                List.of("us_bank_account", "card", "apple_pay", "google_pay", "klarna"),
                "the bank first, then the card and its wallets, then pay-later");
        assertEquals(rows.stream().map(PayMethods.Choice::totalCents).toList(),
                List.of(2017L, 2124L, 2124L, 2124L, 2160L), "a wallet is the card's total");
        assertEquals(rows.stream().map(PayMethods.Choice::wallet).toList(),
                List.of(false, false, true, true, false), "only the wallets are drawn per device");
        assertEquals(rows.get(0).feeFormatted(), "$0.17");
        assertEquals(rows.get(1).totalFormatted(), "$21.24");
        assertTrue(rows.get(0).lowestFee(), "the bank debit's total is the lowest");
        assertFalse(rows.get(1).lowestFee());
        assertTrue(rows.stream().allMatch(PayMethods.Choice::showsFee), "the payer covers fees");
        assertEquals(rows.get(0).labelKey(), "labels.paidBy.method.usBankAccount", "the receipt's own words");
        assertEquals(rows.stream().map(PayMethods.Choice::descKey).toList(),
                List.of("pay.method.bankDesc", "pay.method.cardDesc", "pay.method.applePayDesc",
                        "pay.method.googlePayDesc", "pay.method.laterDesc"));
        assertEquals(rows.get(2).labelKey(), "labels.paidBy.method.applePay");
        assertEquals(rows.get(3).labelKey(), "labels.paidBy.method.googlePay");
        assertFalse(rows.get(2).lowestFee() || rows.get(3).lowestFee(), "a wallet never has the badge");
        assertTrue(rows.stream().noneMatch(row -> "link".equals(row.type())), "Link is never a row");
        final PayMethods methods = methodsFor(payer);
        assertEquals(methods.shownTotal(rows, "us_bank_account"), "$20.17", "the pick's total");
        assertEquals(methods.shownTotal(rows, null), "$21.24", "no pick: the card's");
        assertEquals(methods.shownTotal(rows.subList(0, 1), "zip"), "$20.17", "no card either: the first row's");
        assertEquals(methods.shownTotal(List.of(), null), "");
        assertEquals(methods.shownTotal(null, null), "");
        assertEquals(rows.get(4).amountFormatted(), "$20.00", "before the fee, the same on every row");
    }

    @Test
    public void whenTheOrganizationCoversFeesEveryRowIsTheAmountWithNoFeeAndNoBadge() throws IOException {
        final Person payer = TestPeople.savedPerson("orgrows");
        final List<PayMethods.Choice> rows = methodsFor(payer).forTrip(inlineTrip(FeesPaidBy.ORGANIZATION),
                Map.of("L0", "20"), null);
        assertEquals(rows.stream().map(PayMethods.Choice::totalCents).distinct().toList(), List.of(2000L));
        assertTrue(rows.stream().noneMatch(PayMethods.Choice::showsFee));
        assertTrue(rows.stream().noneMatch(PayMethods.Choice::lowestFee), "a tie has no lowest fee");
        assertTrue(rows.stream().allMatch(row -> row.feeCents() == 0L));
    }

    @Test
    public void aProcessorThatTakesTheMethodOnItsOwnPagesHasNoRows() {
        final PaymentProcessorConfig redirect = config(ProcessorType.FAKE, Map.of());
        assertFalse(PayMethods.picksInForm(redirect), "the redirect fake, PayPal's stand-in");
        assertTrue(PayMethods.choices(redirect, true, 2000L, 0L).isEmpty());
        assertFalse(PayMethods.picksInForm(config(ProcessorType.PAYPAL, Map.of())));
        assertFalse(PayMethods.picksInForm(null));
        assertTrue(PayMethods.picksInForm(config(ProcessorType.STRIPE, Map.of())));
        assertTrue(PayMethods.picksInForm(config(ProcessorType.FAKE, Map.of("inline", "true"))));
        assertEquals(new PayMethods().labelKey(null), "labels.paidBy.method.");
        assertEquals(new PayMethods().labelKey("us_bank_account"), "labels.paidBy.method.usBankAccount");
    }

    // ------------------------------------------------------------------ a row's payment charges the row's total

    @Test
    public void eachRowStartsAPaymentPricedForItAtTheTotalItShowedWhenThePayerPays() throws IOException {
        eachRowChargesItsTotal(FeesPaidBy.PAYER);
    }

    @Test
    public void eachRowStartsAPaymentAtTheTotalItShowedWhenTheOrganizationPays() throws IOException {
        eachRowChargesItsTotal(FeesPaidBy.ORGANIZATION);
    }

    private void eachRowChargesItsTotal(final FeesPaidBy fees) throws IOException {
        final Person payer = TestPeople.savedPerson("rowstart");
        final Trip trip = inlineTrip(fees);
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payer, payments);
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        final Map<String, Object> amounts = Map.of("L0", "20");
        assertEquals(methods.tripStep(trip, form, amounts, null, false), "choose");
        for (final PayMethods.Choice row : methods.forTrip(trip, amounts, null)) {
            final PaymentCommands.Start started = methods.startTrip(trip, form, amounts, null, false, PAGE,
                    row.type());
            assertNotNull(started, row.type());
            assertEquals(started.getTotalCents(), row.totalCents(), row.type() + ": the row's total is charged");
            // A wallet's row starts a CARD payment: the method a pick names, a wallet as the card.
            final PricedMethod method = PricedMethod.of(row.type());
            final Payment stored = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
            assertEquals(stored.getTotalChargedCents(), row.totalCents());
            assertEquals(stored.getPricedForMethod(), method.pricedFor(), "priced for the pick, whoever pays");
            assertEquals(stored.getStartedForMethod(), method.type(), "the pick, stored (a wallet as the card)");
            assertEquals(stored.getAllowedMethodTypes(), method.pickedNames(), "offering only the pick and Link");
            assertTrue(stored.getAllowedMethodTypes().contains("link"));
            assertEquals(started.getAllowedTypes(), String.join(",", method.pickedNames()));
            assertEquals(started.getOwnPricedTypes(), method.ownPrice() ? row.type() : "");
            assertTrue(started.getClientSecret().contains("_secret_" + String.join(",", method.pickedNames())),
                    "the fake's secret tells its form what the intent offers: " + started.getClientSecret());
            assertEquals(started.getFeeFormatted(), fees == FeesPaidBy.PAYER ? row.feeFormatted() : "",
                    "step 2's summary");
        }
    }

    /**
     * Every scalar step 2 reads, from one place: the page's two paths into step 2 park the same names. The fee rides
     * on the start, so whoever started it (a registration admin paying for a traveler) sees what step 1 showed.
     */
    @Test
    public void parkingAStartedPaymentGivesStepTwoEveryScalarItReads() throws IOException {
        final Person payer = TestPeople.savedPerson("park");
        final Trip trip = inlineTrip(FeesPaidBy.PAYER);
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payer, payments);
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        final PaymentCommands.Start started = methods.startTrip(trip, form, Map.of("L0", "20"), null, false, PAGE,
                "us_bank_account");
        final Map<String, Object> view = new java.util.HashMap<>();
        methods.park(view, started);
        assertEquals(view.keySet(), java.util.Set.of("payPaymentId", "payClientSecret", "payPublishableKey",
                "payScriptUrl", "payTotal", "payMerchant", "payEmail", "payPayerPays", "payAllowedMethods",
                "payOwnPriced", "payMethodFee"));
        assertEquals(view.get("payPaymentId"), started.getPaymentId());
        assertEquals(view.get("payTotal"), "$20.17");
        assertEquals(view.get("payMethodFee"), "$0.17", "the bank's fee, as step 1 showed it");
        assertEquals(view.get("payPayerPays"), Boolean.TRUE);
        assertEquals(view.get("payAllowedMethods"), "us_bank_account,link");
    }

    @Test
    public void bankStepNarrowsTheCardOutAndThePaymentIsNeverRepricedAfter() throws IOException {
        final Person payer = TestPeople.savedPerson("narrow");
        final Trip trip = inlineTrip(FeesPaidBy.PAYER);
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payer, payments);
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        final String paymentId = methods.startTrip(trip, form, Map.of("L0", "20"), null, false, PAGE,
                "us_bank_account").getPaymentId();
        assertEquals(DAO.getInstance().getPayment(paymentId).orElseThrow().getAllowedMethodTypes(),
                List.of("us_bank_account", "link"));
        for (final String other : new String[] {"card", " ", "apple_pay", "klarna"}) {
            assertFalse(payments.selectMethod(paymentId, other).allowed(), other + " was not offered");
        }
        final PaymentCommands.Reprice link = payments.selectMethod(paymentId, "link");
        assertTrue(link.allowed(), "Link delivers a bank debit too");
        assertFalse(link.changed(), "the price follows the pick, never what the form reports");
        assertEquals(link.totalCents(), 2017L);
        assertEquals(link.pricedForMethod(), "us_bank_account");
    }

    @Test
    public void anAppStyleStartIsUnchanged() throws IOException {
        final Person payer = TestPeople.savedPerson("app");
        final Trip trip = inlineTrip(FeesPaidBy.PAYER);
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PaymentCommands.Start started = payments.startPayment(trip, Map.of(payer.getId().getValue(), "20"),
                null, false, PAGE);
        final Payment stored = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
        final PaymentProcessorConfig config = inlineConfig();
        assertEquals(stored.getAllowedMethodTypes(), PricedMethod.allowedTypes(config), "every allowed method");
        assertNull(stored.getPricedForMethod(), "the card estimate");
        assertEquals(stored.getTotalChargedCents(), 2124L);
        assertEquals(started.getAllowedTypes(), String.join(",", PricedMethod.allowedTypes(config)));
        assertEquals(started.getOwnPricedTypes(), String.join(",", PricedMethod.ownPricedTypes(config)));
        assertEquals(started.getClientSecret(), stored.getOrderRef(), "the fake's form offers what it always did");
        assertNull(stored.getStartedForMethod(), "no pick");
        assertNull(PricedMethod.startedFor(stored));
        assertEquals(payments.selectMethod(started.getPaymentId(), "us_bank_account").totalCents(), 2017L,
                "and it is re-priced through /method as it always was");
    }

    @Test
    public void aMethodStepOneDoesNotOfferStartsNothing() throws IOException {
        final Person payer = TestPeople.savedPerson("refused");
        final Trip trip = inlineTrip(FeesPaidBy.PAYER);
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payer, payments);
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        for (final String refused : new String[] {"link", "affirm", "samsung_pay", "wechat_pay", "", null}) {
            assertNull(methods.startTrip(trip, form, Map.of("L0", "20"), null, false, PAGE, refused),
                    refused + " is not a row");
        }
        assertEquals(methods.tripStep(trip, form, Map.of("L0", ""), null, false), "refused", "nothing to pay");
        final Trip redirect = DAO.getInstance().getTrip(FakeData.FAKE_TRIP_ID, Cached.NO).orElseThrow();
        assertEquals(methods.tripStep(redirect, form, Map.of("L0", "20"), null, false), "start");
        assertEquals(methods.tripStep(null, form, Map.of(), null, false), "start");
        assertNull(payments.startPrepared(Payment.builder().payerId(payer.getId()).build(), config(
                ProcessorType.FAKE, Map.of()), payer, PAGE + "?trip=x&payment=y", "d", PricedMethod.CARD),
                "a redirect processor takes no pick");
    }

    /**
     * A row the processor will not present for this payment (the organization's account has the method off, or the
     * amount is outside its range): nothing starts, the payment is failed, and the payer is told in their language
     * which method to give up on, so the page keeps them on step 1.
     */
    @Test
    public void aMethodTheProcessorWillNotPresentIsRefusedInTheReadersWords() throws IOException {
        final Person payer = TestPeople.savedPerson("noach");
        final PaymentProcessor noBank = Mockito.mock(PaymentProcessor.class);
        Mockito.when(noBank.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any()))
                .thenThrow(new PaymentProcessor.MethodNotOffered("us_bank_account", "pi_noach"));
        final Trip trip = inlineTrip(FeesPaidBy.PAYER);
        final PaymentCommands payments = paymentsFor(payer, (cfg, sandbox) -> noBank);
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.open()) {
            assertNull(methodsFor(payer, payments).startTrip(trip, form, Map.of("L0", "20"), null, false, PAGE,
                    "us_bank_account"));
            assertEquals(request.growls(), List.of("Payment not started: Bank account is not available for this "
                    + "payment. Choose another way to pay; nothing was charged."));
        }
        final List<String> mine = DAO.getInstance().paymentIdsOf(payer.getId());
        assertEquals(mine.size(), 1);
        final Payment failed = DAO.getInstance().getPayment(mine.get(0)).orElseThrow();
        assertEquals(failed.getStatus(), Payment.Status.FAILED);
        assertEquals(failed.getOrderRef(), "pi_noach", "so the processor's cancel event finds it");
    }

    // ------------------------------------------------------------------ Link at capture: the price follows the pick

    @Test
    public void aKlarnaStartedPaymentPaidThroughLinkAtKlarnasFeeRecords() throws IOException {
        final Person payer = TestPeople.savedPerson("klink");
        final PricedMethod.MethodFee klarna = PricedMethod.KLARNA.feeUnder(inlineConfig());
        final Captured captured = captureLink(payer, FeesPaidBy.PAYER, "klarna", 2160L, OptionalLong.of(
                MoneyMath.processorFeeCents(2160L, klarna.bps(), klarna.fixedCents(), klarna.capCents())));
        assertEquals(captured.outcome().getStatus(), "recorded", captured.outcome().getMessage());
        final Payment stored = DAO.getInstance().getPayment(captured.paymentId()).orElseThrow();
        assertEquals(stored.getPaidBy().type(), "klarna", "Klarna, through Link");
        assertEquals(stored.getPaidBy().wallet(), "link");
    }

    /**
     * Link funded by a card paying a bank-priced total is no longer held (the owner, 2026-12-13): it is recorded, and
     * the payer's credit is the total paid less the processor's actual fee, so the card fee over the bank's comes off
     * the $20.00 entered. Link funded by the bank account it was priced for credits the whole $20.00.
     */
    @Test
    public void aBankStartedPaymentPaidThroughLinkAtACardFeeIsCreditedTheDifferenceLess() throws IOException {
        final Person payer = TestPeople.savedPerson("blink");
        final OptionalLong card = cardFee(2017L);
        final Captured short20 = captureLink(payer, FeesPaidBy.PAYER, "us_bank_account", 2017L, card);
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

        final Captured byBank = captureLink(TestPeople.savedPerson("blink2"), FeesPaidBy.PAYER, "us_bank_account",
                2017L, OptionalLong.of(bankFee));
        assertEquals(byBank.outcome().getStatus(), "recorded", "Link funded by the bank account it was priced for");
        assertNull(DAO.getInstance().getPayment(byBank.paymentId()).orElseThrow().getFeeShortfallCents());
    }

    /**
     * The organization covers the fee: Link funded by a card where the bank was picked is recorded whole (the
     * organization absorbs whatever the processor takes), and a capture with no fee yet is recorded at once, since
     * nothing it credits depends on the fee.
     */
    @Test
    public void anOrganizationPaysBankStartedPaymentIsRecordedWholeThroughLink() throws IOException {
        final Captured card = captureLink(TestPeople.savedPerson("olink"), FeesPaidBy.ORGANIZATION,
                "us_bank_account", 2000L, cardFee(2000L));
        assertEquals(card.outcome().getStatus(), "recorded", "a card through Link where the bank was picked");
        final Payment stored = DAO.getInstance().getPayment(card.paymentId()).orElseThrow();
        assertNull(stored.getFeeShortfallCents(), "the organization absorbs the fee");
        assertEquals(stored.getCreditedCents(), 2000L);

        final Captured noFee = captureLink(TestPeople.savedPerson("olink2"), FeesPaidBy.ORGANIZATION,
                "us_bank_account", 2000L, OptionalLong.empty());
        assertEquals(noFee.outcome().getStatus(), "recorded", "no fee to wait for");
    }

    /** A payer-pays capture whose fee is not posted yet waits for it: received, on the balance in a moment. */
    @Test
    public void aPayerPaysCaptureWithNoFeeYetWaitsForIt() throws IOException {
        final Captured waiting = captureLink(TestPeople.savedPerson("plink"), FeesPaidBy.PAYER, "card", 2124L,
                OptionalLong.empty());
        assertEquals(waiting.outcome().getStatus(), "pending");
        assertEquals(waiting.outcome().getKind(), PaymentResults.RECORDING);
        assertEquals(waiting.outcome().getMessage(), Text.get("feedback.paymentCommands.awaitingFee"));
        assertEquals(DAO.getInstance().getPayment(waiting.paymentId()).orElseThrow().getStatus(),
                Payment.Status.CREATED, "nothing moved");
    }

    /** A wallet's row starts a card payment at the card's total, offering the card's names and Link. */
    @Test
    public void aWalletRowStartsACardPaymentAtTheCardsTotal() throws IOException {
        final Person payer = TestPeople.savedPerson("wallet");
        final Trip trip = inlineTrip(FeesPaidBy.PAYER);
        final PaymentCommands payments = paymentsFor(payer, PaymentProcessors::forConfig);
        final PayMethods methods = methodsFor(payer, payments);
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        for (final String wallet : List.of("apple_pay", "google_pay")) {
            final PaymentCommands.Start started = methods.startTrip(trip, form, Map.of("L0", "20"), null, false,
                    PAGE, wallet);
            assertNotNull(started, wallet);
            assertEquals(started.getTotalCents(), 2124L, wallet + ": the card's total");
            final Payment stored = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
            assertEquals(stored.getStartedForMethod(), "card");
            assertNull(stored.getPricedForMethod(), "the card estimate");
            assertEquals(stored.getAllowedMethodTypes(), PricedMethod.CARD.pickedNames());
        }
        assertEquals(PayMethods.methodOf("apple_pay"), PricedMethod.CARD);
        assertEquals(PayMethods.methodOf("google_pay"), PricedMethod.CARD);
        assertEquals(PayMethods.methodOf("link"), PricedMethod.LINK, "never a row: refused at the start");
    }

    /** The fake's card fee (its default rate) on {@code gross}. */
    private static OptionalLong cardFee(final long gross) {
        return OptionalLong.of(MoneyMath.processorFeeCents(gross, ProcessorType.FAKE.getDefaultFeeBps(),
                ProcessorType.FAKE.getDefaultFeeFixedCents(), 0));
    }

    /** A $20 payment ({@code fees} covering its fee) started for {@code type}, captured as Link at {@code gross}. */
    private Captured captureLink(final Person payer, final FeesPaidBy fees, final String type, final long gross,
            final OptionalLong fee) throws IOException {
        final String intent = "pi_link_" + RandomData.genAlpha(8);
        final PaymentProcessor processor = Mockito.mock(PaymentProcessor.class);
        Mockito.when(processor.createOrder(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(PaymentProcessor.CreatedOrder.inline(intent, "pk", "sec"));
        Mockito.when(processor.capture(intent)).thenReturn(new PaymentProcessor.CaptureResult(
                PaymentProcessor.CaptureResult.Status.COMPLETED, intent, gross, fee, "link"));
        final Trip trip = inlineTrip(fees);
        final PaymentCommands payments = paymentsFor(payer, (cfg, sandbox) -> processor);
        final PaymentCommands.PayForm form = payments.payForm(trip, List.of(payer.getId().getValue()));
        final PaymentCommands.Start started = methodsFor(payer, payments).startTrip(trip, form, Map.of("L0", "20"),
                null, false, PAGE, type);
        assertEquals(started.getTotalCents(), gross);
        return new Captured(started.getPaymentId(), payments.completePayment(started.getPaymentId(), null));
    }

    private record Captured(String paymentId, PaymentCommands.Completion outcome) {
    }

    // ------------------------------------------------------------------ a registration checkout

    @Test
    public void aPricedRegistrationAsksHowThePartyPaysThenStartsForThatMethod() throws IOException {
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
        final PayMethods methods = methodsFor(person, payments);

        assertEquals(methods.checkoutStep(trip, draft, List.of(person), null, false), "choose");
        final List<PayMethods.Choice> rows = methods.forCheckout(trip, draft, List.of(person));
        assertEquals(rows.get(0).amountFormatted(), "$150.00", "the party owes $150.00 now");
        assertEquals(rows.get(0).type(), "us_bank_account");
        final CheckoutCommands.Started started = methods.startCheckout(trip, draft, List.of(person), null, false,
                "http://localhost/trip/joinTrip.jsf", "us_bank_account");
        assertNotNull(started.start());
        assertEquals(started.start().getTotalCents(), rows.get(0).totalCents(), "the row's total is charged");
        final Payment stored = DAO.getInstance().getPayment(started.start().getPaymentId()).orElseThrow();
        assertEquals(stored.getPricedForMethod(), "us_bank_account");
        assertTrue(stored.hasCheckout());

        assertEquals(methods.checkoutStep(trip, new RegistrationDraft(), List.of(person), null, false), "start",
                "nobody selected: the start says why");
        final Trip classic = DAO.getInstance().getTrip(FakeData.FAKE_TRIP_ID, Cached.NO).orElseThrow();
        assertEquals(methods.checkoutStep(classic, draft, List.of(person), null, false), "start",
                "a redirect processor starts as it always did");
    }

    // ------------------------------------------------------------------ a store order

    @Test
    public void aStoreOrderAsksHowTheBuyerPaysAndTheOrganizationKeepsTheFee() throws IOException {
        final Person buyer = TestPeople.savedPerson("shopper");
        final TestShops.Shop shop = TestShops.open("Methods");
        final PaymentProcessorConfig.Id inline = PaymentProcessorConfig.Id.newInstance();
        assertTrue(DAO.getInstance().savePaymentProcessorConfig(PaymentProcessorConfig.builder().id(inline)
                .orgId(Organization.Id.from(shop.orgId())).label("Inline").type(ProcessorType.FAKE)
                .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX).enabled(true)
                .publicConfig(new java.util.HashMap<>(Map.of("inline", "true"))).created(LocalDateTime.now())
                .build()));
        final StoreFlow flow = StoreFlow.of(buyer);
        final PayMethods methods = new PayMethods(flow::payments, CheckoutCommands::new, flow::checkout,
                () -> new StoreAccess(() -> TenancyFixtures.callerFor(buyer)));
        assertFalse(methods.storeChooses(shop.orgId(), TestShops.MUG_TOTAL_CENTS), "the redirect fake asks nothing");
        shop.changeSettings(settings -> settings.setProcessorConfigId(inline.getValue()));
        assertTrue(methods.storeChooses(shop.orgId(), TestShops.MUG_TOTAL_CENTS));
        assertFalse(methods.storeChooses(shop.orgId(), 0L), "a free order is recorded at once");
        final List<PayMethods.Choice> rows = methods.forStore(shop.orgId(), TestShops.MUG_TOTAL_CENTS);
        assertEquals(rows.stream().map(PayMethods.Choice::type).toList(),
                List.of("us_bank_account", "card", "apple_pay", "google_pay"));
        assertTrue(rows.stream().allMatch(row -> row.totalCents() == TestShops.MUG_TOTAL_CENTS && !row.showsFee()),
                "the price shown is the price: no fee, ever");

        final PaymentCommands.Start started;
        try (StoreFlow.PageRequest request = StoreFlow.PageRequest.withCart(shop.orgId(),
                List.of(new CartLine(shop.mugVariantId(), 1)))) {
            started = methods.startStore(shop.orgId(), shop.pickupId(), TestShops.MUG_TOTAL_CENTS, true, false,
                    StoreFlow.PAGE_URL, "card");
            assertNotNull(started, request.growls().toString());
        }
        final Payment stored = flow.payment(started.getPaymentId());
        assertEquals(stored.getTotalChargedCents(), TestShops.MUG_TOTAL_CENTS);
        assertEquals(stored.getFeesPaidBy(), FeesPaidBy.ORGANIZATION);
        assertEquals(stored.getAllowedMethodTypes(), PricedMethod.CARD.pickedNames());
        assertNull(stored.getPricedForMethod());
    }

    // ------------------------------------------------------------------ fixtures

    private static PaymentProcessorConfig inlineConfig() {
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(FakeData.CFPW_ORG_ID),
                PaymentProcessorConfig.Id.from(FakeData.CFPW_INLINE_PROCESSOR_ID), Cached.NO).orElseThrow();
    }

    private static PaymentProcessorConfig config(final ProcessorType type, final Map<String, String> publicConfig) {
        return PaymentProcessorConfig.builder().id(PaymentProcessorConfig.Id.newInstance())
                .orgId(Organization.Id.from(FakeData.CFPW_ORG_ID)).label("t").type(type).enabled(true)
                .publicConfig(new java.util.HashMap<>(publicConfig)).build();
    }

    /** A CFPW trip paid through the seeded inline fake, with {@code fees} covering its fee. */
    private static Trip inlineTrip(final FeesPaidBy fees) throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Methods " + RandomData.genAlpha(5))
                .orgId(FakeData.CFPW_ORG_ID).build();
        trip.getPaymentConfig().setProcessorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID);
        trip.getPaymentConfig().setFeesPaidBy(fees);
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

    private PayMethods methodsFor(final Person person) {
        return methodsFor(person, paymentsFor(person, PaymentProcessors::forConfig));
    }

    private static PayMethods methodsFor(final Person person, final PaymentCommands payments) {
        final Supplier<Caller> callerSource = callerOf(person);
        return new PayMethods(() -> payments,
                () -> new CheckoutCommands(callerSource, () -> payments, LocalDateTime::now),
                () -> new StoreCheckoutCommands(callerSource), () -> new StoreAccess(callerSource));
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
