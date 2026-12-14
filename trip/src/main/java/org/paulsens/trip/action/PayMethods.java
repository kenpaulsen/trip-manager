package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentMethods;
import org.paulsens.trip.pay.PricedMethod;

/**
 * Step 1 of a web page's payment, "How you pay" (docs/payments.md, "Step 1 lists Stripe's methods"; the owner's
 * design, 2026-12-14): the payment STARTS on entering step 1, for every method the app prices, and the processor
 * answers which of them it offers for it (Stripe's computed {@code payment_method_types}: the organization's
 * dashboard and each method's own limits decide, never a list of ours). Each offered method is a row with its own
 * total; the pick re-prices the payment for it and narrows the processor's order to it alone, so step 2's form
 * offers only it and charges the row's total. The three hosts (the payment page, a priced registration checkout, a
 * store order) start as they always did and read their rows and picks here; the apps never come here.
 *
 * <p>The rows are priced by THE fee computation ({@link PaymentCommands#feesFor}) under the payment's own fee rule
 * ({@code Payment.isPayerPaysFeeFor}: a trip may have the organization cover a bank debit's fee).
 */
@Named("payMethods")
@ApplicationScoped
public class PayMethods {
    /** The view keys step 1 and step 2 share ({@link #park}): the started payment and what the processor offers. */
    static final String PAYMENT_ID = "payPaymentId";
    static final String OFFERED = "payOffered";
    /** Each method's mark file ({@link Choice#markFile}); a method missing here has none. */
    private static final Map<String, String> MARKS = Map.of("card", "card.svg", "us_bank_account",
            "us_bank_account.svg", "apple_pay", "apple_pay.svg", "google_pay", "google_pay.svg", "klarna",
            "klarna.svg", "affirm", "affirm.png");

    private final Supplier<PaymentCommands> paymentSource;

    public PayMethods() {
        this(PaymentCommands::new);
    }

    /** Test seam: the payment commands handed in. */
    PayMethods(final Supplier<PaymentCommands> paymentSource) {
        this.paymentSource = paymentSource;
    }

    /**
     * One row of step 1: the method's type (what the page posts back), its name's key, its description's key (null:
     * none), its fee and total in cents, whether this step shows fees at all (false when the organization covers
     * them, so every total is the same), whether its total is the lowest of all, strictly, and whether it is an
     * EXPRESS method (Apple Pay, Google Pay, Link), which the page draws hidden and shows only where Stripe's Express
     * Checkout Element says this browser can use it (payMethodStep.js); step 2 pays it with that element's button.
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

        /** Whether this row shows "No fee": fees are shown, and this method's is covered (a bank debit's, say). */
        public boolean noFee() {
            return showsFee && feeCents == 0;
        }

        /**
         * The row's mark, a file under the site's {@code images/paymarks}: our card and bank drawings and the
         * official files of the brands that publish one (Affirm's a PNG). Null for a method with none (Link): the
         * page draws a plain wallet icon.
         */
        public String markFile() {
            return MARKS.get(type);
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

    // ------------------------------------------------------------------ the rows

    /** Step 1's rows for the payment parked in {@code view} ({@link #park}); none when it is not the caller's. */
    public List<Choice> choices(final Map<String, Object> view) {
        final PaymentCommands payments = paymentSource.get();
        final Payment payment = payments.actablePayment(stringIn(view, PAYMENT_ID));
        final PaymentProcessorConfig config = payment == null ? null : PaymentCommands.configOf(payment);
        return config == null ? List.of() : choices(payment, config, offeredIn(view));
    }

    /**
     * The rows for {@code payment} through {@code config} when the processor offers {@code offered}: a row per
     * offered method the app prices, in step 1's order (the bank debit, the card with its wallets after it, Link at
     * the card's price, then the others by total), each at its own fee and total under the payment's fee rule.
     */
    static List<Choice> choices(final Payment payment, final PaymentProcessorConfig config,
            final List<String> offered) {
        final List<PricedMethod> methods = rowMethods(offered, payment, config);
        final List<PaymentCommands.Fees> fees = methods.stream().map(method -> feesOf(payment, config, method))
                .toList();
        final long lowest = fees.stream().mapToLong(PaymentCommands.Fees::totalCents).min().orElse(0L);
        final long atLowest = fees.stream().filter(fee -> fee.totalCents() == lowest).count();
        final boolean showsFee = payment.getFeesPaidBy() == FeesPaidBy.PAYER;
        return IntStream.range(0, methods.size())
                .mapToObj(index -> rowsOf(methods.get(index), payment, fees.get(index), showsFee,
                        showsFee && atLowest == 1 && fees.get(index).totalCents() == lowest))
                .flatMap(List::stream)
                .toList();
    }

    /** The offered methods that get a row, in step 1's order. */
    private static List<PricedMethod> rowMethods(final List<String> offered, final Payment payment,
            final PaymentProcessorConfig config) {
        final List<PricedMethod> priced = offered.stream().map(PayMethods::exactly).filter(Objects::nonNull)
                .distinct().toList();
        final List<PricedMethod> leading = Stream.of(PricedMethod.BANK, PricedMethod.CARD, PricedMethod.LINK)
                .filter(priced::contains).toList();
        return Stream.concat(leading.stream(), priced.stream().filter(method -> !leading.contains(method))
                .sorted(Comparator.comparingLong(method -> feesOf(payment, config, method).totalCents())))
                .toList();
    }

    private static PaymentCommands.Fees feesOf(final Payment payment, final PaymentProcessorConfig config,
            final PricedMethod method) {
        return PaymentCommands.feesFor(config, payment.isPayerPaysFeeFor(method.pricedFor()),
                payment.getCreditTotalCents(), payment.getDonationCents(), method);
    }

    /** A method's row, and for the card its wallets' rows after it, each at the card's figures. */
    private static List<Choice> rowsOf(final PricedMethod method, final Payment payment,
            final PaymentCommands.Fees fees, final boolean showsFee, final boolean lowestFee) {
        final long fee = payment.isPayerPaysFeeFor(method.pricedFor()) ? fees.creditFeeCents() : 0L;
        final Choice row = new Choice(method.type(), keyOf(method.type()), descKeyOf(method), fee, fees.totalCents(),
                showsFee, lowestFee, method == PricedMethod.LINK);
        if (method != PricedMethod.CARD) {
            return List.of(row);
        }
        return Stream.concat(Stream.of(row), PricedMethod.cardWallets().stream()
                .map(wallet -> new Choice(wallet, keyOf(wallet), "pay.method." + PaymentMethods.lowerCamel(wallet)
                        + "Desc", fee, fees.totalCents(), showsFee, false, true))).toList();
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
        if (method == PricedMethod.LINK) {
            return "pay.method.linkDesc";
        }
        return method.ownPrice() ? "pay.method.laterDesc" : null;
    }

    // ------------------------------------------------------------------ the pick

    /**
     * Step 1's Continue: the payment parked in {@code view} priced for the row {@code type} names and narrowed to it
     * ({@link PaymentCommands#pickMethod}), and the view's step-2 values brought up to date. False with a growl when
     * no row was picked, the row is not one the processor offers, or the processor would not change.
     */
    public boolean pick(final Map<String, Object> view, final String type) {
        if (type == null || type.isBlank()) {
            PageFeedback.warn(Text.get("feedback.payMethods.chooseFirst"));
            return false;
        }
        final PricedMethod method = methodOf(type);
        if (method == null || !offeredIn(view).contains(method.type())) {
            PageFeedback.warn(Text.get("feedback.payMethods.notOffered", Text.get(keyOf(type))));
            return false;
        }
        final PaymentCommands payments = paymentSource.get();
        final String paymentId = stringIn(view, PAYMENT_ID);
        if (!payments.pickMethod(paymentId, method, keptTypes(method))) {
            return false;
        }
        final Payment picked = payments.actablePayment(paymentId);
        if (picked == null) {
            return false;
        }
        final List<String> allowed = picked.getAllowedMethodTypes();
        view.put("payTotal", MoneyMath.formatCents(picked.getTotalChargedCents()));
        view.put("payPayerPays", picked.isPayerPaysFee());
        view.put("payMethodFee", picked.isPayerPaysFee() ? MoneyMath.formatCents(picked.getCreditFeeCents()) : "");
        view.put("payAllowedMethods", String.join(",", allowed));
        view.put("payOwnPriced", String.join(",", PricedMethod.ownPricedTypes().stream()
                .filter(allowed::contains).toList()));
        view.put("payMethodPick", type);
        if (picked.getProcessorType() == ProcessorType.FAKE) {
            // The local fake's form learns what it offers from its secret (Stripe's from the intent itself).
            view.put("payClientSecret", FakeProcessor.clientSecretOf(picked.getOrderRef(), picked));
        }
        return true;
    }

    /**
     * The method a posted row names: a card wallet's (Apple Pay, Google Pay) is the card, priced and offered as the
     * card (the page keeps the wallet's name to open step 2 on it); Link is Link, at the card's price. Null for a
     * name the app does not price.
     */
    static PricedMethod methodOf(final String type) {
        return PricedMethod.cardWallets().contains(type) ? PricedMethod.CARD : exactly(type);
    }

    /** The priced method named exactly {@code type}; null for any other name. */
    private static PricedMethod exactly(final String type) {
        final PricedMethod method = PricedMethod.of(type);
        return method != null && method.priced() && method.type().equals(type) ? method : null;
    }

    /**
     * What the processor's order keeps once {@code method} is picked: the card for the card, its wallets and Link
     * (Stripe takes Link only beside a card, and cannot exclude it), the method itself for any other.
     */
    static List<String> keptTypes(final PricedMethod method) {
        return method == PricedMethod.LINK ? List.of(PricedMethod.CARD.type()) : List.of(method.type());
    }

    private static List<String> offeredIn(final Map<String, Object> view) {
        final String offered = stringIn(view, OFFERED);
        return offered == null || offered.isBlank() ? List.of() : List.of(offered.split(","));
    }

    private static String stringIn(final Map<String, Object> view, final String key) {
        final Object value = view == null ? null : view.get(key);
        return value == null ? null : value.toString();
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

    /**
     * LOCAL ONLY: the fake checkout's {@code ?link=1}, the stand-in for paying with Link's own button: the fake
     * order's capture then reports {@code link}, as Stripe's does. Here, not beside the other fake switches, because
     * PaymentCommands is at the size cap.
     */
    public boolean fakeMarkLink(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.markLink(orderRef);
    }

    /**
     * Step 2's way back to step 1 ("1 How you pay", "Change"): {@code back} while the payment is still open, so the
     * payer picks again on the SAME payment (a new pick narrows it afresh, {@link #pick}); {@code result} when it is
     * no longer open (it went through, or ended), which the host shows through its own completion door.
     */
    public String reopen(final String paymentId) {
        return Payment.Status.CREATED.name().equals(paymentSource.get().stateOf(paymentId)) ? "back" : "result";
    }

    // ------------------------------------------------------------------ handing the started payment to step 2

    /**
     * Parks a started payment in the host page's view for step 1 and step 2 ({@code WEB-INF/payMethodStep.xhtml},
     * {@code WEB-INF/payInlineStep.xhtml}), the ONE list of the scalars they read, and answers the host's next
     * {@code payMode}: {@code choose} (step 1) when the processor said what it offers, {@code inline} (straight to
     * the form, as before) when it did not. Scalars only (page-state rule). {@code payMethodFee} is the payer's fee
     * ("" when the organization covers it), so a registration admin paying for a traveler sees it too; a pick
     * ({@link #pick}) brings the price values up to date.
     */
    public String park(final Map<String, Object> view, final PaymentCommands.Start started) {
        view.put(PAYMENT_ID, started.getPaymentId());
        view.put(OFFERED, started.getOfferedTypes());
        view.put("payMethodPick", "");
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
        final String offered = started.getOfferedTypes();
        return offered == null || offered.isBlank() ? "inline" : "choose";
    }

    /**
     * Prices {@code payment} for {@code method}, the one the payer chose: the fees and total by the one computation,
     * under who covers THIS method's fee ({@code Payment.isPayerPaysFeeFor}), the method the total is priced for
     * (which the capture check holds every other method to) and the names it may be paid by. Called by
     * {@code PaymentCommands.pickMethod} before the payment is saved; the organization covering fees keeps its
     * total (the fee is stored, never charged).
     */
    static void priceFor(final Payment payment, final PaymentProcessorConfig config, final PricedMethod method) {
        payment.setPricedForMethod(method.pricedFor());
        final PaymentCommands.Fees fees = PaymentCommands.feesFor(config, payment.isPayerPaysFee(),
                payment.getCreditTotalCents(), payment.getDonationCents(), method);
        payment.setCreditFeeCents(fees.creditFeeCents());
        payment.setDonationFeeCents(fees.donationFeeCents());
        payment.setTotalChargedCents(fees.totalCents());
        payment.setStartedForMethod(method.type());
        payment.setAllowedMethodTypes(method.pickedNames());
    }
}
