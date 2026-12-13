package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.WaiverVersion;
import org.paulsens.trip.model.store.OrderAcceptance;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PricedMethod;
import org.paulsens.trip.store.CartLine;
import org.paulsens.trip.store.Quote;
import org.paulsens.trip.store.QuoteLine;
import org.paulsens.trip.store.QuoteProblem;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.store.StoreModules;
import org.paulsens.trip.store.TaxResult;
import org.paulsens.trip.util.Util;

/**
 * The store's checkout (docs/store.md): a signed-in buyer pays for their cart through the organization's own
 * processor. PAY-FIRST, like priced checkout (docs/checkout.md): nothing is an order until the money is recorded.
 * The order rides the {@link Payment} as a {@link PendingOrder}, the exact order to write, and
 * {@link PaymentCommands} completes the payment along its one path (return page, processor webhook, an
 * administrator's Finish), calling {@code StoreOrders.finalizeOrderAs} there. An abandoned checkout is therefore
 * just a CREATED payment on the reconciliation list.
 *
 * <p>The buyer is charged the total they SAW. {@link #start} re-prices the cart with the one pricing rule
 * ({@code StoreCartCommands.priced}, the cart page's and the REST quotes' own, around {@code StoreQuotes.quote})
 * on fresh reads, refuses when that total differs from the one the page showed, and
 * snapshots the quote into the pending order; nothing prices anything again afterwards. The store never adds a
 * processing fee: a buyer is charged the price they were shown, and a fee on top is what California's SB 478 and
 * several states' surcharge bans forbid. The organization absorbs it ({@code FeesPaidBy.ORGANIZATION}), so the
 * charge equals the quote's total exactly.
 *
 * <p>The flow logic is all here, so the checkout page and {@code api/StoreResource} are thin callers.
 */
@Slf4j
@Named("storeCheckout")
@ApplicationScoped
public class StoreCheckoutCommands {
    /**
     * How long a started checkout holds stock before the inventory module may treat the hold as released by
     * itself: a buyer who closes the tab leaves a payment that never changes state. Committing a paid order
     * tolerates a hold that ran out (a bank debit settles days later), so this only bounds what an abandoned
     * checkout can keep from other buyers.
     */
    static final Duration RESERVATION = Duration.ofMinutes(60);
    /** The most of a browser's User-Agent an acceptance keeps: enough to say what it was, never a row-sized blob. */
    static final int MAX_USER_AGENT = 300;

    /** Why a start was refused: the code a REST client branches on, beside the sentence a person reads. */
    public enum Refusal {
        NOT_SIGNED_IN, STORE_CLOSED, TERMS_REQUIRED, SANDBOX_NOT_ALLOWED, PICKUP_REQUIRED, NOT_PAYABLE,
        TOTAL_CHANGED, OUT_OF_STOCK, NOT_STARTED
    }

    /**
     * How a start ended: the {@code start} to hand the buyer on with, or why not. {@code message} is null when the
     * payment pipeline already said why itself ({@code NOT_STARTED}: it growls its own refusals).
     * {@code orderId} and {@code orderNumber} are those of the order the payment WILL write once it is recorded
     * (decided at the start, so a client can ask for the order afterwards); null for a refused start.
     */
    public record StartOutcome(PaymentCommands.Start start, Refusal refusal, String message, String orderId,
            String orderNumber) {
        static StartOutcome refused(final Refusal refusal, final String message) {
            return new StartOutcome(null, refusal, message, null, null);
        }
    }

    private final Supplier<Caller> callerSource;
    private final StoreAccess access;
    private final Supplier<PaymentCommands> paymentSource;
    private final Supplier<StoreOrders> ordersSource;
    private final Supplier<WaiverCommands> policySource;
    private final Supplier<Instant> clock;

    public StoreCheckoutCommands() {
        this(Caller::bound);
    }

    /** The REST edge's constructor: the caller comes from the request. */
    public StoreCheckoutCommands(final Supplier<Caller> callerSource) {
        this(callerSource, new StoreAccess(callerSource), () -> new PaymentCommands(callerSource),
                () -> new StoreOrders(callerSource), () -> new WaiverCommands(callerSource), Instant::now);
    }

    /** Test seam: every collaborator handed in. */
    StoreCheckoutCommands(final Supplier<Caller> callerSource, final StoreAccess access,
            final Supplier<PaymentCommands> paymentSource, final Supplier<StoreOrders> ordersSource,
            final Supplier<WaiverCommands> policySource, final Supplier<Instant> clock) {
        this.callerSource = callerSource;
        this.access = access;
        this.paymentSource = paymentSource;
        this.ordersSource = ordersSource;
        this.policySource = policySource;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ views

    /**
     * Whether the caller may run this store's checkout as a SANDBOX dry run (the processor's sandbox credentials,
     * no order, no ledger rows, no mail): whoever manages the store, or the organization's payments admin, whose
     * sandbox toggle the trip payment page already is.
     */
    public boolean isSandboxAllowed(final String orgId) {
        if (orgId == null || orgId.isBlank() || !access.isAvailable(orgId)) {
            return false;
        }
        return access.canManageStore(orgId) || paymentSource.get().isPaymentsAdminOf(orgId);
    }

    /**
     * Whether a store order of this organization would move real money: its processor is enabled and in LIVE
     * mode. The checkout words its dry-run switch by it, as the trip payment page does
     * ({@link PaymentCommands#processorLive}).
     */
    public boolean processorLive(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return false;
        }
        return PaymentCommands.isLive(access.processorConfig(orgId));
    }

    /**
     * The order a payment of the caller's wrote, once it is recorded; null before that, for a sandbox payment
     * (which writes none), and for a payment that is not this organization's or not the caller's own.
     */
    public StoreOrder orderOfPayment(final String orgId, final String paymentId) {
        final Payment payment = ownPayment(orgId, paymentId);
        if (payment == null || payment.isSandbox() || payment.getStatus() != Payment.Status.RECORDED) {
            return null;
        }
        return DAO.getInstance().getStoreOrder(orgId, payment.getOrder().getOrderId()).orElse(null);
    }

    // ------------------------------------------------------------------ start

    /**
     * The checkout page's Pay: the cart is the cookie's, and the buyer's assent to the store's published Terms
     * of Sale and Refund policy is recorded with where it came from (this request's address and browser).
     * {@code accepted} is the page's required checkbox; unticked, nothing starts.
     */
    public PaymentCommands.Start begin(final String orgId, final String pickupId, final long expectedTotalCents,
            final boolean accepted, final boolean sandbox, final String pageUrl) {
        return begin(orgId, pickupId, expectedTotalCents, accepted, sandbox, pageUrl, null);
    }

    /** {@link #begin} for the method the buyer chose in step 1 ({@link PayMethods}; null: every allowed method). */
    PaymentCommands.Start begin(final String orgId, final String pickupId, final long expectedTotalCents,
            final boolean accepted, final boolean sandbox, final String pageUrl, final PricedMethod method) {
        final HttpServletRequest request = pageRequest();
        final OrderAcceptance acceptance = !accepted ? null : acceptanceFor(orgId,
                request == null ? null : request.getRemoteAddr(),
                request == null ? null : request.getHeader("User-Agent"));
        final StartOutcome outcome = startOutcome(orgId, StoreCartCookies.lines(orgId), pickupId,
                expectedTotalCents, acceptance, sandbox, pageUrl, method);
        return refusedSaid(outcome);
    }

    /** Whether step 1 ("How you pay", {@link PayMethods}) comes before this store's payment: its processor's form. */
    boolean picksInForm(final String orgId) {
        return PayMethods.picksInForm(access.processorConfig(orgId));
    }

    /**
     * The buyer's assent to the store's policies AS PUBLISHED NOW: each document's id, version and text hash,
     * with when and from where. Null when either policy has no published version: a store cannot take an order
     * under terms nobody can read (and it cannot open without both; this is the same rule at the moment of sale).
     * Java-only (added by slice C): the page comes through {@link #begin}, REST builds it from its own request.
     */
    public OrderAcceptance acceptanceFor(final String orgId, final String ip, final String userAgent) {
        final Published terms = published(orgId, AdminDocKind.STORE_TERMS);
        final Published refund = published(orgId, AdminDocKind.STORE_REFUND);
        if (terms == null || refund == null) {
            return null;
        }
        return OrderAcceptance.builder()
                .termsDocId(terms.docId()).termsVersion(terms.version().getNumber())
                .termsSha256(terms.version().getSha256())
                .refundDocId(refund.docId()).refundVersion(refund.version().getNumber())
                .refundSha256(refund.version().getSha256())
                .acceptedAt(LocalDateTime.ofInstant(clock.get(), ZoneOffset.UTC))
                .ip(Util.trimToNull(ip))
                .userAgent(Util.truncate(Util.trimToNull(userAgent), MAX_USER_AGENT))
                .build();
    }

    /** A published policy and the document it is a version of. */
    private record Published(String docId, WaiverVersion version) {
    }

    /**
     * The published version of one of the store's policies ({@code WaiverCommands.publishedPolicy}, the rule the
     * public policy page reads) and the id of the document it belongs to, which that read does not carry: the
     * live document of the kind whose current version it is.
     */
    private Published published(final String orgId, final AdminDocKind kind) {
        final Optional<WaiverVersion> version = policySource.get().publishedPolicy(orgId, kind);
        if (version.isEmpty()) {
            return null;
        }
        final String docId = DAO.getInstance().getWaiverDocuments(orgId, Cached.YES).stream()
                .filter(doc -> !doc.isRetired() && doc.getKind() == kind && version.get().equals(doc.getCurrent()))
                .map(WaiverDocument::getId)
                .findFirst().orElse(null);
        return new Published(docId, version.get());
    }

    /**
     * Starts the buyer's checkout of {@code lines}, or answers null after saying why not ({@code PageFeedback}).
     * Also the REST door's rule, through {@link #startOutcome}.
     *
     * @param expectedTotalCents the total the buyer was shown; a different total now is refused, never charged
     * @param acceptance         the buyer's assent ({@link #acceptanceFor}); null means they did not agree
     * @param pageUrl            the checkout page's own absolute address: the processor returns there
     */
    public PaymentCommands.Start start(final String orgId, final List<CartLine> lines, final String pickupId,
            final long expectedTotalCents, final OrderAcceptance acceptance, final boolean sandbox,
            final String pageUrl) {
        return refusedSaid(startOutcome(orgId, lines, pickupId, expectedTotalCents, acceptance, sandbox, pageUrl,
                null));
    }

    /** The outcome's start, after saying why not when it was refused for a reason of its own. */
    private static PaymentCommands.Start refusedSaid(final StartOutcome outcome) {
        if (outcome.start() == null && outcome.message() != null) {
            PageFeedback.refuse(Text.get("feedback.storeCheckout.notStarted"), outcome.message());
        }
        return outcome.start();
    }

    /**
     * {@link #start} answering WHY a refused start was refused (a growl reaches no REST client). Added by slice C.
     *
     * <p>In order: a signed-in buyer; an OPEN store (asked again on fresh reads, since the cached answer may be
     * minutes old and money is about to move); the assent, which must name the policies as published now; the
     * sandbox gate; the cart re-priced by {@code StoreCartCommands.priced} on the fresh catalog, which must be
     * payable and total exactly what the buyer saw; then the pending order, the inventory hold (the ONE reserve
     * call site, before any processor order exists) and the payment. The cart cookie is cleared only once the
     * payment has started: from then on the pending order on the payment is the record. A SANDBOX start leaves
     * the cookie alone: it writes no order, so emptying the cart would cost a tester their real cart.
     */
    public StartOutcome startOutcome(final String orgId, final List<CartLine> lines, final String pickupId,
            final long expectedTotalCents, final OrderAcceptance acceptance, final boolean sandbox,
            final String pageUrl) {
        return startOutcome(orgId, lines, pickupId, expectedTotalCents, acceptance, sandbox, pageUrl, null);
    }

    /** {@link #startOutcome} for a chosen method (the page's step 1); the REST door chooses none. */
    StartOutcome startOutcome(final String orgId, final List<CartLine> lines, final String pickupId,
            final long expectedTotalCents, final OrderAcceptance acceptance, final boolean sandbox,
            final String pageUrl, final PricedMethod method) {
        final Person buyer = callerSource.get().person(Cached.NO);
        if (buyer == null) {
            return StartOutcome.refused(Refusal.NOT_SIGNED_IN, Text.get("feedback.storeCheckout.signInToPay"));
        }
        final Fresh fresh = access.isOpen(orgId) ? Fresh.read(orgId) : null;
        if (fresh == null) {
            return StartOutcome.refused(Refusal.STORE_CLOSED, problemText(QuoteProblem.Code.STORE_CLOSED));
        }
        if (acceptance == null || !namesPublished(orgId, acceptance)) {
            return StartOutcome.refused(Refusal.TERMS_REQUIRED, Text.get("feedback.storeCheckout.termsRequired"));
        }
        if (sandbox && !isSandboxAllowed(orgId)) {
            return StartOutcome.refused(Refusal.SANDBOX_NOT_ALLOWED,
                    Text.get("feedback.storeCheckout.sandboxGate"));
        }
        final Instant now = clock.get();
        // The cart's own pricing rule (the sole pickup location included), on the rows just read fresh: the
        // total charged is worked out by the code that worked out the total shown. Open was re-judged above.
        final Quote quote = StoreCartCommands.priced(fresh.settings(), fresh.products(), lines, pickupId,
                access.viewer(orgId), now, true);
        if (quote.hasLines() && !quote.hasProblems() && quote.pickup() == null) {
            // Asked before "payable": with no pickup location the tax is not final, which alone makes a quote
            // unpayable, and the buyer should be told the one thing to do rather than nothing in particular.
            // (An order is always picked up somewhere, a store that collects no tax included.)
            return StartOutcome.refused(Refusal.PICKUP_REQUIRED, Text.get("feedback.storeCheckout.choosePickup"));
        }
        if (!quote.payable()) {
            return StartOutcome.refused(Refusal.NOT_PAYABLE, problemsOf(quote));
        }
        if (quote.totalCents() != expectedTotalCents) {
            return StartOutcome.refused(Refusal.TOTAL_CHANGED, Text.get("feedback.storeCheckout.totalChanged",
                    MoneyMath.formatCents(quote.totalCents())));
        }
        final Payment payment = paymentFor(orgId, buyer, fresh.config(), quote, sandbox);
        payment.setOrder(pendingOrder(payment.getPaymentId(), quote, acceptance, fresh.settings(), now));
        if (!reserve(fresh.settings(), payment, quote, now)) {
            return StartOutcome.refused(Refusal.OUT_OF_STOCK, Text.get("feedback.storeCheckout.noLongerInStock"));
        }
        final PaymentCommands payments = paymentSource.get();
        final PaymentCommands.Start start = quote.totalCents() == 0L ? payments.recordFree(payment, buyer)
                : payments.startPrepared(payment, fresh.config(), buyer, returnBase(pageUrl, payment),
                        "Store order " + payment.getOrder().getOrderNumber() + " - " + fresh.org().getName(),
                        method);
        if (start == null) {
            // No processor order, or no payment row at all: give the hold back. A failed order creation already
            // did through the pipeline's givenUp, and releasing twice changes nothing (the inventory contract).
            ordersSource.get().released(payment);
            return StartOutcome.refused(Refusal.NOT_STARTED, quote.totalCents() == 0L
                    ? Text.get("feedback.storeCheckout.orderNotSaved") : null);
        }
        if (!sandbox) {
            // A sandbox start is a dry run that writes no order: the buyer's real cart is still to be bought.
            StoreCartCookies.clear(orgId);
        }
        return new StartOutcome(start, null, null, payment.getOrder().getOrderId(),
                payment.getOrder().getOrderNumber());
    }

    /**
     * What a start reads FRESH, once the cached "open" said yes: the organization, its store settings and catalog,
     * and the processor config the order is paid through, re-judged by the open rule on these reads. Null when
     * the store turns out not to be open after all.
     */
    private record Fresh(Organization org, StoreSettings settings, List<StoreProduct> products,
            PaymentProcessorConfig config) {

        static Fresh read(final String orgId) {
            final Organization org = DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.NO)
                    .orElse(null);
            final StoreSettings settings = DAO.getInstance().getStoreSettings(orgId, Cached.NO).orElse(null);
            if (org == null || settings == null || !org.hasFeature(Organization.FEATURE_STORE)
                    || !settings.isEnabled()) {
                return null;
            }
            // StoreAccess.processorConfig's rule on an uncached read: the store's own override, else the
            // organization's payment default, and only while that config is enabled.
            final String override = settings.getProcessorConfigId();
            final String configId = override != null ? override : org.getPaymentDefaults().getProcessorConfigId();
            final PaymentProcessorConfig config = configId == null || configId.isBlank() ? null
                    : DAO.getInstance().getPaymentProcessorConfig(org.getId(),
                            PaymentProcessorConfig.Id.from(configId), Cached.NO)
                            .filter(PaymentProcessorConfig::isEnabled).orElse(null);
            return config == null ? null
                    : new Fresh(org, settings, DAO.getInstance().getStoreProducts(orgId, Cached.NO), config);
        }
    }

    /** Whether the assent names both policies as they are published NOW: the documents the buyer could read. */
    private boolean namesPublished(final String orgId, final OrderAcceptance acceptance) {
        final Published terms = published(orgId, AdminDocKind.STORE_TERMS);
        final Published refund = published(orgId, AdminDocKind.STORE_REFUND);
        return terms != null && refund != null
                && terms.version().getNumber() == acceptance.getTermsVersion()
                && Objects.equals(terms.version().getSha256(), acceptance.getTermsSha256())
                && refund.version().getNumber() == acceptance.getRefundVersion()
                && Objects.equals(refund.version().getSha256(), acceptance.getRefundSha256());
    }

    /** Every problem of a quote that cannot be paid, each a whole sentence, said once. */
    private static String problemsOf(final Quote quote) {
        final Set<String> sentences = new LinkedHashSet<>();
        quote.problems().forEach(problem -> sentences.add(problemText(problem)));
        quote.lines().forEach(line -> line.problems().forEach(problem -> sentences.add(problemText(problem))));
        return sentences.isEmpty() ? problemText(QuoteProblem.Code.EMPTY_CART) : String.join(" ", sentences);
    }

    private static String problemText(final QuoteProblem.Code code) {
        return problemText(QuoteProblem.of(code));
    }

    private static String problemText(final QuoteProblem problem) {
        return StoreCartCommands.problemTextIn(RequestContext.currentLocale(), problem);
    }

    /**
     * The payment for a quote: a CREATED processor payment the organization pays the fee of, or, for an order
     * that costs nothing, an OFFLINE "FREE" payment built already CAPTURED ({@code PaymentCommands.recordOffline},
     * docs/checkout.md). The buyer is credited the total either way, so the payment's ledger row and the order's
     * Bill net to zero.
     */
    private Payment paymentFor(final String orgId, final Person buyer, final PaymentProcessorConfig config,
            final Quote quote, final boolean sandbox) {
        final List<Payment.Allocation> allocations = List.of(
                new Payment.Allocation(buyer.getId(), quote.totalCents()));
        if (quote.totalCents() > 0L) {
            return paymentSource.get().newOrgPayment(orgId, null, buyer, config, FeesPaidBy.ORGANIZATION,
                    allocations, 0L, sandbox);
        }
        final LocalDateTime at = LocalDateTime.now();
        final Payment.OfflineReceipt receipt = new Payment.OfflineReceipt(Payment.OfflineReceipt.FREE, null,
                at.toLocalDate());
        final Payment free = Payment.builder()
                .orgId(orgId)
                .payerId(buyer.getId())
                .processorType(ProcessorType.OFFLINE)
                .allocations(allocations)
                .feesPaidBy(FeesPaidBy.ORGANIZATION)
                .captureId(receipt.label())
                .status(Payment.Status.CAPTURED)
                .sandbox(sandbox)
                .createdAt(at)
                .capturedAt(at)
                .build();
        free.setOffline(receipt);
        return free;
    }

    /**
     * The exact order to write when the payment is recorded: the quote, snapshotted. Its id and number are
     * decided here, once ({@code StoreIds}), so finalizing is "create this order if absent" from any door.
     */
    private static PendingOrder pendingOrder(final String paymentId, final Quote quote,
            final OrderAcceptance acceptance, final StoreSettings settings, final Instant now) {
        final LocalDateTime createdAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        return PendingOrder.builder()
                .orderId(StoreIds.orderId(createdAt, paymentId))
                .orderNumber(StoreIds.orderNumber(createdAt, settings.zone(), paymentId))
                .lines(quote.lines().stream().map(StoreCheckoutCommands::orderLine).toList())
                .pickup(quote.pickup())
                .subtotalCents(quote.subtotalCents())
                .taxCents(quote.taxCents())
                .totalCents(quote.totalCents())
                .taxMode(quote.taxMode())
                .acceptance(acceptance)
                .createdAt(createdAt)
                .build();
    }

    /** One quote line as the order keeps it: what was sold, at what price, taxed how. Read from nothing later. */
    private static OrderLine orderLine(final QuoteLine line) {
        final StoreProduct product = line.product();
        final StoreVariant variant = line.variant();
        final TaxResult.LineTax tax = line.tax() != null ? line.tax()
                : new TaxResult.LineTax(0L, line.lineCents(), TaxResult.NOT_COLLECTED, 0, 0L);
        return OrderLine.builder()
                .productId(product.getProductId())
                .variantId(line.variantId())
                .title(product.getTitle())
                .options(optionsOf(product, variant))
                .sku(variant.getSku())
                .category(product.getCategory())
                .unitCents(line.unitCents())
                .quantity(line.qty())
                .taxCategory(product.getTaxCategory())
                .taxableCents(tax.taxableCents())
                .exemptCents(tax.exemptCents())
                .exemptReason(tax.exemptReason())
                .ratePpm(tax.ratePpm())
                .taxCents(tax.taxCents())
                .finalSale(product.isFinalSale())
                .tripIds(product.getTripIds())
                .pickupNote(product.getPickupNote())
                .pictureKey(pictureKeyOf(product, variant))
                .build();
    }

    /** The variant's chosen values by option name, in the product's option order ("Size" to "L"). */
    private static Map<String, String> optionsOf(final StoreProduct product, final StoreVariant variant) {
        final Map<String, String> chosen = new LinkedHashMap<>();
        final List<ProductOption> options = product.getOptions();
        final List<String> values = variant.getOptionValues();
        for (int index = 0; index < options.size() && index < values.size(); index++) {
            chosen.put(options.get(index).getName(), values.get(index));
        }
        return chosen;
    }

    /** The picture shown for the line: the variant's own, else the product's cover; null for neither. */
    private static String pictureKeyOf(final StoreProduct product, final StoreVariant variant) {
        final List<TripPicture> pictures = product.getPictures();
        final Integer index = variant.getPictureIndex();
        final TripPicture picture = index != null && index >= 0 && index < pictures.size() ? pictures.get(index)
                : product.getCover();
        return picture == null ? null : picture.getKey();
    }

    /**
     * Holds the order's stock until the payment is recorded or given up: the ONE reserve call site, and before
     * any processor order is created, so a refusal costs the buyer nothing. A sandbox dry run holds nothing.
     */
    private static boolean reserve(final StoreSettings settings, final Payment payment, final Quote quote,
            final Instant now) {
        if (payment.isSandbox()) {
            return true;
        }
        final List<CartLine> held = quote.lines().stream()
                .map(line -> new CartLine(line.variantId(), line.qty())).toList();
        return StoreModules.inventory(settings).reserve(payment.getOrgId(), payment.getOrder().getOrderId(), held,
                now.plus(RESERVATION));
    }

    /** Where the processor returns to: the checkout page, naming the organization and the payment. */
    private static String returnBase(final String pageUrl, final Payment payment) {
        return pageUrl + "?org=" + URLEncoder.encode(payment.getOrgId(), StandardCharsets.UTF_8) + "&payment="
                + payment.getPaymentId();
    }

    // ------------------------------------------------------------------ complete / cancel

    /**
     * The return page's ONE completion door (its {@code initPage} calls it once): finishes the buyer's own
     * payment along the payment pipeline and, when it turns out canceled or failed, puts their cart back from
     * the pending order (it was emptied when the payment started). A payment of another organization or another
     * person is "not found", an administrator's included: an admin finishes a payment on the reconciliation page.
     *
     * <p>The cart comes back only for a payment that is GIVEN UP, read from its stored status. The outcome alone
     * does not say so: a completion that could not reach the processor (its credentials are gone) also answers
     * "failed", with the payment still CREATED and still payable by the webhook or an administrator's Finish,
     * and a buyer handed their cart back then would pay for the same order twice.
     */
    public PaymentCommands.Completion complete(final String orgId, final String paymentId, final String token) {
        final Payment payment = ownPayment(orgId, paymentId);
        if (payment == null) {
            return PaymentCommands.Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        final PaymentCommands payments = paymentSource.get();
        final PaymentCommands.Completion outcome = payments.completePayment(paymentId, token);
        if (("cancelled".equals(outcome.getStatus()) || "failed".equals(outcome.getStatus()))
                && isGivenUp(payments.stateOf(paymentId))) {
            restoreCart(orgId, payment);
        }
        return outcome;
    }

    /** Whether a stored payment status is terminal with nothing paid: the only time a cart is put back. */
    private static boolean isGivenUp(final String state) {
        return Payment.Status.CANCELLED.name().equals(state) || Payment.Status.FAILED.name().equals(state);
    }

    /**
     * The buyer's Cancel (and the processor's cancel address): gives the payment up through the pipeline, which
     * asks the processor first, and puts the cart back once it is given up. A payment that could NOT be given up
     * is answered as it stands and never pushed forward from here: finishing an approved payment the buyer asked
     * to cancel would take their money.
     */
    public PaymentCommands.Completion cancel(final String orgId, final String paymentId) {
        final Payment payment = ownPayment(orgId, paymentId);
        if (payment == null) {
            return PaymentCommands.Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        final PaymentCommands payments = paymentSource.get();
        final boolean canceled = payments.cancelPayment(paymentId);
        final String state = canceled ? Payment.Status.CANCELLED.name() : payments.stateOf(paymentId);
        if (isGivenUp(state)) {
            restoreCart(orgId, payment);
            return Payment.Status.FAILED.name().equals(state)
                    ? PaymentCommands.Completion.of("failed",
                            Text.get("feedback.paymentCommands.failedNothingCharged"))
                    : PaymentCommands.Completion.of("cancelled",
                            Text.get("feedback.paymentCommands.canceledNothingCharged"));
        }
        if (Payment.Status.RECORDED.name().equals(state)) {
            return PaymentCommands.Completion.of(payment.isSandbox() ? "sandbox" : "recorded",
                    Text.get("feedback.paymentCommands.alreadyRecorded"));
        }
        // Still open at the processor (a debit settling, or it could not be asked): cancelPayment said which.
        return PaymentCommands.Completion.of("pending", Text.get("feedback.paymentCommands.notCanceled"));
    }

    /** The caller's own order payment in this organization, or null: the gate of every door above. */
    private Payment ownPayment(final String orgId, final String paymentId) {
        final Person.Id me = callerSource.get().personId();
        if (me == null || orgId == null || orgId.isBlank() || paymentId == null || paymentId.isBlank()) {
            return null;
        }
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        return payment != null && payment.hasOrder() && orgId.equals(payment.getOrgId())
                && me.equals(payment.getPayerId()) ? payment : null;
    }

    /**
     * Puts the buyer's cart back as the given-up payment's pending order held it, unless they have a cart again
     * already (they went on shopping, or this page was simply reloaded): a newer cart is never overwritten.
     * Written through the cart's one writer, which answers false outside a page request and once the response is
     * committed; a REST client keeps its own cart, so nothing is lost there.
     */
    private static void restoreCart(final String orgId, final Payment payment) {
        if (!StoreCartCookies.lines(orgId).isEmpty()) {
            return;
        }
        StoreCartCookies.store(orgId, payment.getOrder().getLines().stream()
                .map(line -> new CartLine(line.getVariantId(), line.getQuantity())).toList());
    }

    private static HttpServletRequest pageRequest() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        return ctx != null && ctx.getExternalContext().getRequest() instanceof HttpServletRequest request
                ? request : null;
    }
}
