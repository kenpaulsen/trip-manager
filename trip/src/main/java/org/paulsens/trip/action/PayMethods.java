package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.RegistrationDraft;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentMethods;
import org.paulsens.trip.pay.PricedMethod;

/**
 * Step 1 of a web page's payment, "How you pay" (docs/payments.md, "Choosing the method before the payment
 * starts"): the payer picks a method, each shown with its own total, BEFORE anything starts, and the payment then
 * starts for that method alone. The three hosts (the payment page, a priced registration checkout, a store order)
 * read their rows here and start through here; the apps never come here and start as they always did.
 *
 * <p>Why a step of our own, and not the processor's form choosing: Stripe's Link takes the Payment Element over
 * and re-offers, as "link", methods the organization turned off, and a pick re-priced while the form is open was
 * reported as another method. A payment started for one method is priced for it and offers only it (Link aside,
 * which an intent cannot exclude and the page hides), so the figure on step 1 is the figure charged.
 *
 * <p>The rows are THE allow-list's ({@link PricedMethod#choosable}) priced by THE fee computation
 * ({@link PaymentCommands#feesFor}): this class keeps no list or rate of its own.
 */
@Named("payMethods")
@ApplicationScoped
public class PayMethods {
    private final Supplier<PaymentCommands> paymentSource;
    private final Supplier<CheckoutCommands> checkoutSource;
    private final Supplier<StoreCheckoutCommands> storeSource;
    private final Supplier<StoreAccess> accessSource;

    public PayMethods() {
        this(PaymentCommands::new, CheckoutCommands::new, StoreCheckoutCommands::new, StoreAccess::new);
    }

    /** Test seam: every collaborator handed in. */
    PayMethods(final Supplier<PaymentCommands> paymentSource, final Supplier<CheckoutCommands> checkoutSource,
            final Supplier<StoreCheckoutCommands> storeSource, final Supplier<StoreAccess> accessSource) {
        this.paymentSource = paymentSource;
        this.checkoutSource = checkoutSource;
        this.storeSource = storeSource;
        this.accessSource = accessSource;
    }

    /**
     * One row of step 1: the method's type (what the page posts back), its name's key, its description's key (null:
     * none), its fee and total in cents, whether the payer sees the fee (false when the organization covers it, so
     * every total is the same and no fee is shown), whether its fee is the lowest of all, strictly, and whether it is
     * a card WALLET (Apple Pay, Google Pay), which the page shows only on a device that has it.
     */
    public record Choice(String type, String labelKey, String descKey, long feeCents, long totalCents,
            boolean showsFee, boolean lowestFee, boolean wallet) {
        public String feeFormatted() {
            return MoneyMath.formatCents(feeCents);
        }

        public String totalFormatted() {
            return MoneyMath.formatCents(totalCents);
        }

        /** What goes to the organization before the fee: the same on every row ("$100.00, plus the fee"). */
        public String amountFormatted() {
            return MoneyMath.formatCents(totalCents - feeCents);
        }
    }

    /**
     * The total step 1's amount line shows: the picked row's, else the card's (what a payer who has not chosen
     * would most likely pay), else the first row's; "" with no rows.
     */
    public String shownTotal(final List<Choice> rows, final String pick) {
        if (rows == null || rows.isEmpty()) {
            return "";
        }
        return rows.stream().filter(row -> row.type().equals(pick)).findFirst()
                .or(() -> rows.stream().filter(row -> PricedMethod.CARD.type().equals(row.type())).findFirst())
                .orElse(rows.get(0)).totalFormatted();
    }

    // ------------------------------------------------------------------ which hosts ask

    /**
     * Whether a payment through {@code config} asks how the payer pays first: a processor whose own form takes the
     * method (Stripe, or the local fake standing in for it INLINE). A redirect processor (PayPal, the redirect fake)
     * takes the method on its own pages, so its hosts start as they always did.
     */
    public static boolean picksInForm(final PaymentProcessorConfig config) {
        if (config == null || !PricedMethod.appliesTo(config.getType())) {
            return false;
        }
        return config.getType() != ProcessorType.FAKE || FakeProcessor.isInline(config);
    }

    /** The methods {@code config} offers on step 1, in step 1's order; none for a processor that asks nothing. */
    static List<PricedMethod> choosable(final PaymentProcessorConfig config) {
        return picksInForm(config) ? PricedMethod.choosable(config) : List.of();
    }

    // ------------------------------------------------------------------ the rows

    /**
     * The rows for a payment of {@code creditCents} (what goes on balances) and {@code donationCents} through
     * {@code config}: each choosable method's fee and total, by the one fee computation, so the total a row shows is
     * the total a payment started for it charges. The card's row is followed by one per card wallet (Apple Pay,
     * Google Pay; the owner's "Our list + wallets", 2026-12-13) at the card's own fee and total: a wallet pays as a
     * card, and a payment started for one is a card payment ({@link #methodOf}). The page shows a wallet's row only
     * on a device that has it (payMethodStep.js), so the server draws both.
     */
    static List<Choice> choices(final PaymentProcessorConfig config, final boolean payerPays, final long creditCents,
            final long donationCents) {
        final List<PricedMethod> methods = choosable(config);
        final List<PaymentCommands.Fees> fees = methods.stream()
                .map(method -> PaymentCommands.feesFor(config, payerPays, creditCents, donationCents, method))
                .toList();
        final long lowest = fees.stream().mapToLong(PaymentCommands.Fees::totalCents).min().orElse(0L);
        final long atLowest = fees.stream().filter(fee -> fee.totalCents() == lowest).count();
        return IntStream.range(0, methods.size())
                .mapToObj(index -> rowsOf(methods.get(index), fees.get(index), payerPays,
                        atLowest == 1 && fees.get(index).totalCents() == lowest))
                .flatMap(List::stream)
                .toList();
    }

    /** A method's row, and for the card its wallets' rows after it, each at the card's figures. */
    private static List<Choice> rowsOf(final PricedMethod method, final PaymentCommands.Fees fees,
            final boolean payerPays, final boolean lowestFee) {
        final long fee = payerPays ? fees.creditFeeCents() : 0L;
        final Choice row = new Choice(method.type(), keyOf(method.type()), descKeyOf(method), fee, fees.totalCents(),
                payerPays, payerPays && lowestFee, false);
        if (method != PricedMethod.CARD) {
            return List.of(row);
        }
        return Stream.concat(Stream.of(row), PricedMethod.cardWallets().stream()
                .map(wallet -> new Choice(wallet, keyOf(wallet), "pay.method." + PaymentMethods.lowerCamel(wallet)
                        + "Desc", fee, fees.totalCents(), payerPays, false, true))).toList();
    }

    /** A method's name, by its processor code: the receipt's own words ({@code labels.paidBy.method.*}). */
    public String labelKey(final String type) {
        return keyOf(type);
    }

    static String keyOf(final String type) {
        return "labels.paidBy.method." + PaymentMethods.lowerCamel(type == null ? "" : type);
    }

    /** The line under a row's name: what a card covers, how a bank debit clears, that pay-later is installments. */
    private static String descKeyOf(final PricedMethod method) {
        if (method == PricedMethod.CARD) {
            return "pay.method.cardDesc";
        }
        if (method == PricedMethod.BANK) {
            return "pay.method.bankDesc";
        }
        return method.ownPrice() ? "pay.method.laterDesc" : null;
    }

    /** Step 1's rows for the payment page: its per-trip amounts and donation, as its quote reads them. */
    public List<Choice> forTrip(final Trip trip, final Map<String, Object> amounts, final Object donation) {
        final PaymentCommands payments = paymentSource.get();
        final PaymentCommands.Quote quote = payments.quote(trip, amounts, donation);
        return choices(payments.processorConfigFor(trip), quote.isPayerPays(), quote.getCreditCents(),
                quote.getDonationCents());
    }

    /** Step 1's rows for a registration checkout: what the party selected in {@code draft} owes now. */
    public List<Choice> forCheckout(final Trip trip, final RegistrationDraft draft, final List<Person> party) {
        final CheckoutCommands checkout = checkoutSource.get();
        return choices(paymentSource.get().processorConfigFor(trip), checkout.payerPays(trip),
                checkout.quote(trip, draft, party).creditCents(), 0L);
    }

    /**
     * Step 1's rows for a store order of {@code totalCents}, the total the buyer was shown. The organization always
     * covers a store's fee (docs/store.md), so every row is that total and none shows a fee.
     */
    public List<Choice> forStore(final String orgId, final long totalCents) {
        return choices(accessSource.get().processorConfig(orgId), false, totalCents, 0L);
    }

    // ------------------------------------------------------------------ entering step 1

    /**
     * What the payment page's Pay does: "choose" when its processor asks how the payer pays and the amounts would
     * start (step 1 shows), "start" when it asks nothing (the page starts as it always did), "refused" when the
     * amounts would not start (every refusal already growled).
     */
    public String tripStep(final Trip trip, final PaymentCommands.PayForm form, final Map<String, Object> amounts,
            final Object donation, final boolean sandbox) {
        final PaymentCommands payments = paymentSource.get();
        if (trip == null || !picksInForm(payments.processorConfigFor(trip))) {
            return "start";
        }
        return payments.readyToStart(trip, form, amounts, donation, sandbox) ? "choose" : "refused";
    }

    /**
     * What a priced registration's "Pay and register" does: "choose" when step 1 should show, "start" when the
     * checkout should start as it always did (a redirect processor, a party that owes nothing, or a refusal the
     * start then growls). Agrees the documents ticked in the draft, as the start does.
     */
    public String checkoutStep(final Trip trip, final RegistrationDraft draft, final List<Person> party,
            final Person.Id payerId, final boolean sandbox) {
        return checkoutSource.get().choosesFirst(trip, draft, party, payerId, sandbox) ? "choose" : "start";
    }

    /** Whether the store's "Continue to payment" shows step 1 for an order of {@code totalCents}. */
    public boolean storeChooses(final String orgId, final long totalCents) {
        return totalCents > 0 && storeSource.get().picksInForm(orgId);
    }

    // ------------------------------------------------------------------ starting for the method chosen

    /** The payment page's "Continue": its amounts started for {@code type}, or null with a growl. */
    public PaymentCommands.Start startTrip(final Trip trip, final PaymentCommands.PayForm form,
            final Map<String, Object> amounts, final Object donation, final boolean sandbox, final String pageUrl,
            final String type) {
        return chosen(type) ? paymentSource.get().startPayment(trip, form, amounts, donation, sandbox, pageUrl,
                methodOf(type)) : null;
    }

    /** A registration checkout's "Continue": the party's checkout started for {@code type}, or null with growls. */
    public CheckoutCommands.Started startCheckout(final Trip trip, final RegistrationDraft draft,
            final List<Person> party, final Person.Id payerId, final boolean sandbox, final String pageUrl,
            final String type) {
        return chosen(type) ? checkoutSource.get().start(trip, draft, party, payerId, sandbox, pageUrl,
                methodOf(type)) : null;
    }

    /** The store's "Continue": the order started for {@code type}, or null with the bean's growl. */
    public PaymentCommands.Start startStore(final String orgId, final String pickupId, final long expectedTotalCents,
            final boolean accepted, final boolean sandbox, final String pageUrl, final String type) {
        return chosen(type) ? storeSource.get().begin(orgId, pickupId, expectedTotalCents, accepted, sandbox,
                pageUrl, methodOf(type)) : null;
    }

    /** Whether a row was picked at all; a Continue without one (no script ran) is told to pick one. */
    private static boolean chosen(final String type) {
        if (type == null || type.isBlank()) {
            PageFeedback.warn(Text.get("feedback.payMethods.chooseFirst"));
            return false;
        }
        return true;
    }

    /**
     * The method a posted type names: a card wallet's row (Apple Pay, Google Pay) starts a CARD payment, priced and
     * offered as the card (the page keeps the wallet's name to open step 2 on it). One the list does not know, a
     * blank one and Link (which is never a row: it pays inside the card's form) all answer {@link PricedMethod#LINK},
     * which no config offers on step 1, so the start refuses it with its words rather than starting a payment that
     * offers everything.
     */
    static PricedMethod methodOf(final String type) {
        if (PricedMethod.cardWallets().contains(type)) {
            return PricedMethod.CARD;
        }
        final PricedMethod method = PricedMethod.of(type);
        return method == null || !method.type().equals(type) ? PricedMethod.LINK : method;
    }

    // ------------------------------------------------------------------ leaving step 2

    /**
     * Gives up a started payment for one of step 2's ways back (Change amounts, Change registration, "1 How you pay",
     * "Change") and says where the page goes: {@code back} once it was given up, or nothing of it is open any more
     * (it was already canceled or failed); {@code stay} while it is still open and could not be given up (the
     * processor is settling it, or could not be asked: the growl says why, and leaving would let the payer start a
     * second payment for the same balance); {@code result} when it went through after all (the processor already had
     * the money and it was finished instead), which the host shows through its own completion door.
     */
    public String giveUp(final String paymentId) {
        final PaymentCommands payments = paymentSource.get();
        if (payments.cancelPayment(paymentId)) {
            return "back";
        }
        final String state = payments.stateOf(paymentId);
        if (Payment.Status.CANCELLED.name().equals(state) || Payment.Status.FAILED.name().equals(state)) {
            return "back";
        }
        return state == null || Payment.Status.CREATED.name().equals(state) ? "stay" : "result";
    }

    // ------------------------------------------------------------------ handing the started payment to step 2

    /**
     * Parks a started payment in the host page's view for step 2 ({@code WEB-INF/payInlineStep.xhtml}), the ONE list
     * of the scalars it reads: every host and both of its paths (step 1's Continue, and Pay where nothing is asked)
     * call this, so no path mounts step 2 with a value missing. Scalars only (page-state rule); the page sets
     * {@code payMode} and {@code payMethodPick} itself. {@code payMethodFee} is the payer's fee ("" when the
     * organization covers it), read off the start, so a registration admin paying for a traveler sees it too.
     */
    public void park(final Map<String, Object> view, final PaymentCommands.Start started) {
        view.put("payPaymentId", started.getPaymentId());
        view.put("payClientSecret", started.getClientSecret());
        view.put("payPublishableKey", started.getPublishableKey());
        view.put("payScriptUrl", started.getScriptUrl());
        view.put("payTotal", started.getTotalFormatted());
        view.put("payMerchant", started.getMerchantName());
        view.put("payEmail", started.getPayerEmail());
        view.put("payPayerPays", started.isPayerPays());
        view.put("payAllowedMethods", started.getAllowedTypes());
        view.put("payOwnPriced", started.getOwnPricedTypes());
        view.put("payMethodFee", started.getFeeFormatted());
    }

    /**
     * Prices {@code payment} for {@code method}, the one the payer chose: the fees and total by the one computation,
     * and the method the total is priced for, which the capture check holds every other method to. Called by
     * {@code PaymentCommands.startPrepared} before the payment is saved; the organization covering fees keeps its
     * total (the fee is stored, never charged).
     */
    static void priceFor(final Payment payment, final PaymentProcessorConfig config, final PricedMethod method) {
        final PaymentCommands.Fees fees = PaymentCommands.feesFor(config, payment.isPayerPaysFee(),
                payment.getCreditTotalCents(), payment.getDonationCents(), method);
        payment.setCreditFeeCents(fees.creditFeeCents());
        payment.setDonationFeeCents(fees.donationFeeCents());
        payment.setTotalChargedCents(fees.totalCents());
        payment.setPricedForMethod(method.pricedFor());
        payment.setStartedForMethod(method.type());
    }
}
