package org.paulsens.trip.action;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.paulsens.trip.action.PaymentCommands.Completion;
import org.paulsens.trip.action.PaymentCommands.Step;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentMethods;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.site.ListingScope;

/**
 * Staff's "Find a payment" (docs/payments.md, "Finding a payment"): from any reference staff hold (our payment id,
 * Stripe's {@code pi_...}, a PayPal order or capture id, a ledger row id, a store order number) to the whole payment
 * as we recorded it. Read-only: nothing here asks the processor or changes a payment
 * ({@link PaymentCommands#staffOutcome}).
 *
 * <p><b>Who sees what</b> (owner's decisions): a site admin every payment, an organization's {@code paymentsAdmin}
 * that organization's, a {@code tripFinAdmin} a payment on their trip: its own trip, or the trip of ANY of its
 * credits (one charge may pay several trips of the organization). A store order's payment (no trip) needs one of the
 * first two. Like every money read, only a payment of an organization the request's site reaches
 * ({@code ListingScope}). A payment outside the caller's reach answers EXACTLY like one that does not exist, in the
 * result and in the audit trail, so the lookup never confirms that a payment exists.
 *
 * <p>A {@code tripFinAdmin} who is neither a site admin nor the organization's {@code paymentsAdmin} sees only the
 * credits and the ledger rows on trips where they hold {@code tripFinAdmin}: another trip's are left out entirely,
 * not masked and not counted. When that leaves their Ledger tab empty while every credit, or a row it really wrote,
 * is on another trip, it says the lines are on trips they do not manage, never "nothing recorded yet": the payment's
 * own trip admits its finance admin even when every credit is on another trip, and that admin must not record the
 * payment again by hand. The header, the money and the references stay the payment's own (one charge, one total).
 * The links follow the pages they open: a ledger row links only for a reader the transaction page admits
 * ({@link #linked}), the trip only for one its ledger admits ({@link TripFinanceGate#seesMoney}); anyone else reads
 * plain text.
 *
 * <p><b>Audited once per lookup</b> ({@link #find}): the actor, the KIND of reference (never the text typed) and the
 * payment id or "none", because a hit shows payer data. A page re-renders its result through {@link #resolve},
 * which writes nothing, so a postback (a tab, the hint) does not log a second lookup.
 *
 * <p>The match is a Java filter over a scan of the payments table, as the reconciliation list already does: the
 * table is small and a lookup is rare (an {@code orderRef} index can come later). The answer holds ids, scalars and
 * Strings only and lives in requestScope; a page keeps only the query (and the recent payment ids) in its view.
 */
@Named("paymentLookup")
@RequestScoped
public class PaymentLookup {
    /** How many recent lookups the page keeps (ids only, in its view). */
    static final int RECENT = 5;
    /** How far back the page gate looks for a {@code tripFinAdmin} grant (the trip pickers' bound, made wider). */
    static final int GATE_TRIPS = 500;

    private static final String KEY = "feedback.paymentLookup.";
    /**
     * A Bill row a payment's recording wrote beside the recorder's own ({@code PaymentRecorder.paymentIdOfRow}): a
     * registration's {@code {paymentId}-bill-{personId}} ({@code CheckoutCommands.billTxId}), a store order's
     * {@code {paymentId}-bill} and {@code {paymentId}-billrefund} ({@code StoreOrders}).
     */
    private static final Pattern BILL_ROW = Pattern.compile(
            "^([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})-(?:bill(?:-.+)?|billrefund)$");
    private static final Pattern UUID = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern PAYPAL = Pattern.compile("^[A-Z0-9]{17}$");
    private static final Pattern ORDER_NUMBER = Pattern.compile("^[0-9]{4}-[0-9A-Z]{4}$");
    private static final String DASHBOARD = "https://dashboard.stripe.com/";
    /** For {@code getUserAmount}, THE share rule (a Shared row's amount is the group's); nothing else is used. */
    private static final TransactionsCommands SHARES = new TransactionsCommands();

    /** The shape of what was typed: it picks the hint and the audit's words, never what is searched. */
    public enum QueryKind {
        EMPTY, PAYMENT_ID, STRIPE_PAYMENT, STRIPE_CHARGE, LEDGER_ROW, PAYPAL_ID, ORDER_NUMBER, OTHER
    }

    /** Which of the payment's own references the query matched. */
    enum Match {
        PAYMENT_ID, STRIPE_PAYMENT, PAYPAL_ORDER, ORDER_REF, CAPTURE_ID, LEDGER_ROW, ORDER_NUMBER
    }

    /**
     * The payment's mode, with its label key (ONE mapping for every tag that shows it: the header and the References
     * tab) and its tag's severity: {@code info} for a dry run or test keys, none (quiet) for real money.
     */
    private enum Mode {
        DRY_RUN("common.dryRun", "info"),
        TEST_KEYS("pay.processors.step.testKeys", "info"),
        OFFLINE("labels.enum.ProcessorType.OFFLINE", ""),
        LIVE("pay.processors.step.liveKeys", "");

        private final String key;
        private final String severity;

        Mode(final String key, final String severity) {
            this.key = key;
            this.severity = severity;
        }
    }

    /**
     * One lookup's answer. {@code card} is null when nothing was found; {@code chargeId} says the query was a Stripe
     * charge id, so the page asks for the Payment ID; {@code looksStripe} that it was a {@code pi_...}, so the page
     * leaves out "not a reference we keep".
     */
    public record Result(String query, QueryKind kind, boolean chargeId, boolean looksStripe, Card card) {
        public boolean found() {
            return card != null;
        }

        public boolean blank() {
            return kind == QueryKind.EMPTY;
        }
    }

    /** The payment as staff read it: every word already in the reader's language, every amount formatted. */
    public record Card(Header header, Who who, Money money, Refs refs, Ledger ledger, List<Notice> notices,
            List<Step> steps) {
        public Card {
            notices = List.copyOf(notices);
            steps = List.copyOf(steps);
        }
    }

    /**
     * The header: amount, the status chip (the result page's label key and severity), the mode tag's label key and
     * severity (a dry run, test keys, live keys or an offline payment: {@link Mode}) and how it was found.
     * {@code openHere} is true for a site admin looking at a payment still open, which Admin, Payments can finish or
     * abandon.
     */
    public record Header(String paymentId, String amount, String chipKey, String chipSeverity, String modeKey,
            String modeSeverity, String foundBy, boolean openHere) {
    }

    /**
     * Who paid, what for, and the organization; {@code payerEmail} is null when the payer's privacy withholds it,
     * {@code tripUrl} (the trip's ledger) when the reader may not open it or the payment is on no trip.
     */
    public record Who(String payerName, String payerEmail, String paidFor, String tripUrl, String orgName,
            List<Credit> credits) {
        public Who {
            credits = List.copyOf(credits);
        }
    }

    /** One person's credited share. */
    public record Credit(String name, String amount) {
    }

    /** The money, formatted; {@code actualFee} and {@code refunded} are null when there is nothing to show. */
    public record Money(String total, String credit, String creditFee, String donation, String donationFee,
            String actualFee, String feesBy, String refunded, String method) {
    }

    /**
     * The processor's references: {@code processorType} is the payment's type (null for an old payment that never
     * stored one), {@code processor} its label, {@code stripeUrl} the dashboard page of a Stripe payment (null
     * otherwise).
     */
    public record Refs(String paymentId, String orderRef, String captureId, ProcessorType processorType,
            String processor, String processorLabel, String stripeUrl) {
        /** The label key of {@code orderRef}: Stripe's Payment ID, PayPal's order id, or the processor's reference. */
        public String orderRefKey() {
            return orderRefKeyOf(processorType);
        }
    }

    /** Our ledger rows: the tile's figure and line under it, the rows, and what an empty tab says. */
    public record Ledger(String summary, String sub, List<LedgerLine> lines, String emptyText) {
        public Ledger {
            lines = List.copyOf(lines);
        }

        public int count() {
            return lines.size();
        }
    }

    /** One ledger row, linked to that person's row on the trip's books; {@code url} null when not for this reader. */
    public record LedgerLine(String person, String date, String note, String amount, String url) {
    }

    /** A problem to show above the tabs, with its PrimeFaces severity ({@code info}, {@code warn}, {@code error}). */
    public record Notice(String severity, String text) {
    }

    /** One recent lookup: the payment id and the line the list shows. */
    public record Recent(String paymentId, String label) {
    }

    private final Supplier<Caller> callerSource;
    private final PaymentCommands payments;
    private final AuditCommands audit;

    public PaymentLookup() {
        this(Caller::current);
    }

    private PaymentLookup(final Supplier<Caller> callerSource) {
        this(callerSource, new PaymentCommands(callerSource), new AuditCommands());
    }

    /** Test seam: the caller, the payment commands (built on the same caller) and the audit handed in. */
    PaymentLookup(final Supplier<Caller> callerSource, final PaymentCommands payments, final AuditCommands audit) {
        this.callerSource = callerSource;
        this.payments = payments;
        this.audit = audit;
    }

    /** The label key of a payment's order reference, by its processor (shared with the payment result). */
    static String orderRefKeyOf(final ProcessorType type) {
        return switch (type) {
            case STRIPE -> "pay.lookup.stripePaymentId";
            case PAYPAL -> "pay.lookup.paypalOrderId";
            case null, default -> "pay.lookup.processorReference";
        };
    }

    // ------------------------------------------------------------------ the page's three questions

    /**
     * The page gate: a signed-in site admin, or anyone holding {@code paymentsAdmin} in some organization or
     * {@code tripFinAdmin} on one of the site's recent trips ({@link #GATE_TRIPS}). The trip half reads the
     * privilege per trip, there being no index of a person's trip grants, so a finance admin of a trip older than
     * that is refused the page (a site admin or an org's payments admin can look such a payment up).
     */
    public boolean allowedAnywhere() {
        final Caller caller = callerSource.get();
        if (!caller.isAuthenticated()) {
            return false;
        }
        return caller.isSiteAdmin() || new OrgCommands(callerSource).holdsAnywhere(PrivilegeCommands.PAYMENTS_ADMIN)
                || holdsTripFinAdminAnywhere(caller);
    }

    /** The hint under the input: what kind of reference this looks like, or "" for nothing typed. */
    public String kindOf(final String query) {
        final QueryKind kind = kind(query);
        return kind == QueryKind.EMPTY ? "" : Text.get(KEY + "kind." + segment(kind));
    }

    /**
     * Looks the query up and AUDITS it (actor, kind, payment id or "none"): the Find button and a link's first
     * visit. A blank query finds nothing and logs nothing.
     */
    public Result find(final String query) {
        final Lookup lookup = lookup(query);
        final Result result = lookup.result();
        if (result.blank()) {
            return result;
        }
        final String message = "Payment lookup by " + result.kind().name() + ": "
                + (result.found() ? "found" : "none");
        // Audited from the payment the card was built from, never a second read: a payment deleted between two
        // reads would be shown and logged as none.
        if (lookup.hit() == null) {
            audit.payment("none", true, message, callerSource.get().auditActor());
        } else {
            // On the payment's own organization's trail, as every other record of that payment is.
            audit.payment(lookup.hit().payment(), true, message, callerSource.get().auditActor());
        }
        return result;
    }

    /** {@link #find} without the audit: the page's re-render of a lookup it already made. */
    public Result resolve(final String query) {
        return lookup(query).result();
    }

    /** One lookup: the payment matched ({@code hit}, null for none) and the answer built from it. */
    private record Lookup(Hit hit, Result result) {
    }

    private Lookup lookup(final String query) {
        final String q = query == null ? "" : query.trim();
        final QueryKind kind = kind(q);
        if (kind == QueryKind.EMPTY) {
            return new Lookup(null, new Result("", kind, false, false, null));
        }
        final Caller caller = callerSource.get();
        final Hit hit = caller.isAuthenticated() ? match(q, kind, caller).orElse(null) : null;
        return new Lookup(hit, new Result(q, kind, kind == QueryKind.STRIPE_CHARGE, kind == QueryKind.STRIPE_PAYMENT,
                hit == null ? null : cardOf(hit)));
    }

    /** A constant's name as the lowerCamel key segment the bundles hold: {@code STRIPE_PAYMENT} is stripePayment. */
    private static String segment(final Enum<?> constant) {
        return PaymentMethods.lowerCamel(constant.name().toLowerCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------ recent lookups (ids only, in the view)

    /**
     * The view's recent list with this result's payment first (at most {@link #RECENT}, no repeats): a new list,
     * so the page stores ids only. A miss leaves the list as it was.
     */
    public List<String> remembered(final List<String> recent, final Result result) {
        final Set<String> ids = new LinkedHashSet<>();
        if (result != null && result.found()) {
            ids.add(result.card().header().paymentId());
        }
        if (recent != null) {
            ids.addAll(recent);
        }
        return new ArrayList<>(ids.stream().limit(RECENT).toList());
    }

    /** The recent list's rows, each re-checked against the caller now (a lost grant drops its row); no audit. */
    public List<Recent> recent(final List<String> recent) {
        if (recent == null || recent.isEmpty()) {
            return List.of();
        }
        final Caller caller = callerSource.get();
        return recent.stream()
                .map(id -> DAO.getInstance().getPayment(id).filter(payment -> mayView(caller, payment)))
                .flatMap(Optional::stream)
                .map(this::recentOf)
                .toList();
    }

    // ------------------------------------------------------------------ matching

    static QueryKind kind(final String query) {
        final String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return QueryKind.EMPTY;
        }
        if (q.startsWith("pi_")) {
            return QueryKind.STRIPE_PAYMENT;
        }
        if (q.startsWith("ch_") || q.startsWith("py_")) {
            return QueryKind.STRIPE_CHARGE;
        }
        if (UUID.matcher(q).matches()) {
            return QueryKind.PAYMENT_ID;
        }
        if (paymentIdOfRow(q) != null) {
            return QueryKind.LEDGER_ROW;
        }
        if (PAYPAL.matcher(q).matches()) {
            return QueryKind.PAYPAL_ID;
        }
        return ORDER_NUMBER.matcher(q).matches() ? QueryKind.ORDER_NUMBER : QueryKind.OTHER;
    }

    /**
     * The payment a ledger row id was written for: the recorder's rows ({@code PaymentRecorder.paymentIdOfRow}) and
     * the Bill rows a recording writes beside them ({@link #BILL_ROW}); null for a row entered by hand. Here, not in
     * the recorder: its other reader gives a payer's rows a link back to the payment, which a Bill row does not get.
     */
    static String paymentIdOfRow(final String txId) {
        final String recorded = PaymentRecorder.paymentIdOfRow(txId);
        if (recorded != null || txId == null) {
            return recorded;
        }
        final Matcher bill = BILL_ROW.matcher(txId);
        return bill.matches() ? bill.group(1) : null;
    }

    /** A matched payment and what matched. */
    private record Hit(Payment payment, Match match) {
    }

    /**
     * The first payment the caller may see that the query names: a point read for our id or a ledger row's, then
     * the scan for a processor reference or an order number, whatever the query looks like (the shape is only a
     * guess). Access is checked BEFORE a match is chosen, so another organization's payment with the same order
     * number never hides the caller's own.
     */
    private Optional<Hit> match(final String q, final QueryKind kind, final Caller caller) {
        final String pointId = kind == QueryKind.LEDGER_ROW ? paymentIdOfRow(q) : q;
        final Optional<Payment> point = kind == QueryKind.PAYMENT_ID || kind == QueryKind.LEDGER_ROW
                ? DAO.getInstance().getPayment(pointId).filter(payment -> mayView(caller, payment))
                : Optional.empty();
        if (point.isPresent()) {
            return point.map(payment -> new Hit(payment, kind == QueryKind.LEDGER_ROW
                    ? Match.LEDGER_ROW : Match.PAYMENT_ID));
        }
        return DAO.getInstance().getAllPayments().stream()
                .filter(payment -> mayView(caller, payment))
                .map(payment -> hitOf(payment, q))
                .flatMap(Optional::stream)
                .findFirst();
    }

    private static Optional<Hit> hitOf(final Payment payment, final String q) {
        if (q.equals(payment.getOrderRef())) {
            return Optional.of(new Hit(payment, orderRefMatch(payment)));
        }
        if (q.equals(payment.getCaptureId())) {
            return Optional.of(new Hit(payment, Match.CAPTURE_ID));
        }
        return payment.hasOrder() && q.equals(payment.getOrder().getOrderNumber())
                ? Optional.of(new Hit(payment, Match.ORDER_NUMBER)) : Optional.empty();
    }

    private static Match orderRefMatch(final Payment payment) {
        if (payment.getProcessorType() == ProcessorType.STRIPE) {
            return Match.STRIPE_PAYMENT;
        }
        return payment.getProcessorType() == ProcessorType.PAYPAL ? Match.PAYPAL_ORDER : Match.ORDER_REF;
    }

    /**
     * Whether the caller may see this payment: within the site's reach, and a site admin, the organization's
     * payments admin, or (for a trip's payment) the finance admin of its trip or of any of its credits' trips.
     */
    static boolean mayView(final Caller caller, final Payment payment) {
        if (!caller.isAuthenticated() || !ListingScope.reachable(payment.getOrgId())) {
            return false;
        }
        return seesWhole(caller, payment) || !financeTrips(caller, payment).isEmpty();
    }

    /** Whether the caller sees every credit and row of the payment: a site admin or the organization's. */
    private static boolean seesWhole(final Caller caller, final Payment payment) {
        final String orgId = payment.getOrgId();
        return caller.isSiteAdmin()
                || orgId != null && !orgId.isBlank() && caller.has(PrivilegeCommands.PAYMENTS_ADMIN, orgId);
    }

    /**
     * The payment's trips on which the caller holds {@code tripFinAdmin}: its own trip and each credit's
     * ({@code Allocation.tripOr}). None for a store order's payment, which is on no trip.
     */
    private static Set<String> financeTrips(final Caller caller, final Payment payment) {
        if (payment.hasOrder()) {
            return Set.of();
        }
        final Set<String> trips = new LinkedHashSet<>();
        trips.add(payment.getTripId());
        payment.getAllocations().forEach(allocation -> trips.add(allocation.tripOr(payment.getTripId())));
        return trips.stream()
                .filter(tripId -> tripId != null && !tripId.isBlank())
                .filter(tripId -> caller.has(PrivilegeCommands.TRIP_FIN_ADMIN, tripId))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Which trips' credits and rows this caller is shown: every trip for {@link #seesWhole}, else the trips they hold
     * {@code tripFinAdmin} on. A trip id may be null (a row on no trip), which the unmodifiable set refuses to look up.
     */
    private static Predicate<String> shownTrips(final Caller caller, final Payment payment) {
        if (seesWhole(caller, payment)) {
            return tripId -> true;
        }
        final Set<String> trips = financeTrips(caller, payment);
        return tripId -> tripId != null && trips.contains(tripId);
    }

    private static boolean holdsTripFinAdminAnywhere(final Caller caller) {
        return DAO.getInstance().listTrips(OrgSet.reachableHere(), TripWindow.recent(GATE_TRIPS), Cached.YES).stream()
                .anyMatch(trip -> caller.has(PrivilegeCommands.TRIP_FIN_ADMIN, trip.getId()));
    }

    // ------------------------------------------------------------------ the card

    private Card cardOf(final Hit hit) {
        final Payment payment = hit.payment();
        final Completion outcome = payments.staffOutcome(payment);
        final Caller caller = callerSource.get();
        final Predicate<String> shown = shownTrips(caller, payment);
        // What Admin, Payments lists (it never lists a dry run).
        final boolean open = !payment.isSandbox() && payment.isOpen();
        final Mode mode = modeOf(payment);
        final Header header = new Header(payment.getPaymentId(), MoneyMath.formatCents(payment.getTotalChargedCents()),
                chipKeyOf(outcome.getKind()), outcome.getChipSeverity(), mode.key, mode.severity,
                Text.get(KEY + "foundBy." + segment(hit.match())), open && caller.isSiteAdmin());
        return new Card(header, whoOf(payment, caller, shown), moneyOf(payment, outcome), refsOf(payment),
                ledgerOf(payment, caller, shown), noticesOf(payment, outcome), outcome.getSteps());
    }

    /**
     * The chip's label key, the result page's own ({@code payResult.xhtml}): its kind's {@code pay.result.chip.*},
     * except the three kinds whose word is shared vocabulary.
     */
    static String chipKeyOf(final String kind) {
        return switch (kind) {
            case PaymentResults.SANDBOX -> "common.dryRun";
            case PaymentResults.DECLINED -> "feedback.paymentResult.step.declined";
            case PaymentResults.REFUNDED -> "labels.enum.OrderStatus.REFUNDED";
            default -> "pay.result.chip." + kind;
        };
    }

    /**
     * A dry run, an offline payment (a check, cash, a comp, a free registration or store order: no processor, so no
     * key set, and real money or none, never a test), a payment on the processor's test keys, or a live one.
     */
    private static Mode modeOf(final Payment payment) {
        if (payment.isSandbox()) {
            return Mode.DRY_RUN;
        }
        if (payment.getProcessorType() == ProcessorType.OFFLINE) {
            return Mode.OFFLINE;
        }
        return KeySet.of(payment, configOf(payment)).isTest() ? Mode.TEST_KEYS : Mode.LIVE;
    }

    private static PaymentProcessorConfig configOf(final Payment payment) {
        if (payment.getOrgId() == null || payment.getProcessorConfigId() == null) {
            return null;
        }
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(payment.getOrgId()),
                PaymentProcessorConfig.Id.from(payment.getProcessorConfigId()), Cached.YES).orElse(null);
    }

    private Who whoOf(final Payment payment, final Caller caller, final Predicate<String> shown) {
        final Person payer = personOf(payment.getPayerId());
        final String email = payer == null || payer.getEmail() == null || payer.getEmail().isBlank()
                || PrivacyView.of(caller.person(Cached.YES), payer, true).getEmail() != PrivacyView.State.SHOW
                ? null : payer.getEmail();
        // As credited, so the people's amounts add up to the credited total beside them (a fee shortfall).
        final List<Credit> credits = PaymentRecorder.creditedAllocations(payment).stream()
                .filter(allocation -> shown.test(allocation.tripOr(payment.getTripId())))
                .map(allocation -> new Credit(nameOf(allocation.getPersonId()),
                        MoneyMath.formatCents(allocation.getAmountCents())))
                .toList();
        final String tripId = payment.hasOrder() ? null : payment.getTripId();
        final String tripUrl = tripId != null && gate().seesMoney(tripId)
                ? "/trip/tripTransactions.jsf?trip=" + tripId : null;
        return new Who(nameOf(payer), email, payments.describe(payment), tripUrl, orgNameOf(payment), credits);
    }

    /** The money pages' gate for this lookup's caller: THE rule the linked pages admit by. */
    private TripFinanceGate gate() {
        return TripFinanceGate.forCaller(callerSource);
    }

    private Money moneyOf(final Payment payment, final Completion outcome) {
        final Long actual = payment.getActualFeeCents();
        final String method = outcome.getPaymentMethodLabel() != null ? outcome.getPaymentMethodLabel()
                : payments.methodOf(payment);
        return new Money(MoneyMath.formatCents(payment.getTotalChargedCents()),
                MoneyMath.formatCents(payment.getCreditedCents()),
                MoneyMath.formatCents(payment.getCreditFeeCents()),
                MoneyMath.formatCents(payment.getDonationCents()),
                MoneyMath.formatCents(payment.getDonationFeeCents()),
                actual == null ? null : MoneyMath.formatCents(actual),
                Text.get(KEY + "feesBy." + segment(payment.getFeesPaidBy())),
                payment.getRefundedCents() > 0L ? MoneyMath.formatCents(payment.getRefundedCents()) : null,
                method);
    }

    static Refs refsOf(final Payment payment) {
        final PaymentProcessorConfig config = configOf(payment);
        final ProcessorType type = payment.getProcessorType();
        final String ref = payment.getOrderRef();
        final String stripeUrl = type == ProcessorType.STRIPE && ref != null && ref.startsWith("pi_")
                ? DASHBOARD + (payment.isSandbox() || KeySet.of(payment, config).isTest() ? "test/" : "")
                        + "payments/" + ref
                : null;
        return new Refs(payment.getPaymentId(), ref, payment.getCaptureId(), type,
                type == null ? Text.get("labels.paymentProcessorUnknown") : type.getDisplayLabel(),
                config == null ? null : config.getLabel(), stripeUrl);
    }

    private Ledger ledgerOf(final Payment payment, final Caller caller, final Predicate<String> shown) {
        final List<LedgerLine> lines = new ArrayList<>();
        final Locale locale = RequestContext.currentLocale();
        // Whether the transaction page admits this caller as a trip's staff, asked once per trip, not per row.
        final Map<String, Boolean> staffOn = new HashMap<>();
        for (final String txId : rowIdsOf(payment)) {
            final String tripId = tripOfRow(payment, txId);
            if (shown.test(tripId)) {
                rowOf(payment, txId).ifPresent(row -> lines.add(lineOf(row, tripId,
                        linked(caller, staffOn, tripId, row), locale)));
            }
        }
        if (!lines.isEmpty()) {
            return new Ledger(Text.get(KEY + "ledger.lines", lines.size()), lines.get(0).date(), lines,
                    Text.get(KEY + "ledger.notYet"));
        }
        if (payment.isSandbox()) {
            return new Ledger(Text.get(KEY + "ledger.none"), Text.get("common.dryRun"), lines,
                    Text.get(KEY + "ledger.dryRun"));
        }
        // "Nothing recorded yet" would be false here, and could lead a trip's finance admin to record the payment
        // again by hand: its own trip admits them even when every credit and row is on another trip.
        if (hidesAny(payment, shown)) {
            final String elsewhere = Text.get(KEY + "ledger.otherTrips");
            return new Ledger(Text.get(KEY + "ledger.none"), elsewhere, lines, elsewhere);
        }
        return new Ledger(Text.get(KEY + "ledger.none"), Text.get("common.notYet"), lines,
                Text.get(KEY + "ledger.notYet"));
    }

    /**
     * Whether the trip filter left out every credit, or a ledger row the payment really wrote (a row staff deleted
     * does not count). A reader shown one of the credits of a payment not recorded yet keeps "nothing recorded yet",
     * which is true of their trip too. Asked only of an empty ledger, so the reads of the hidden rows are paid only
     * there.
     */
    private static boolean hidesAny(final Payment payment, final Predicate<String> shown) {
        final String own = payment.getTripId();
        final List<Payment.Allocation> credits = payment.getAllocations();
        return !credits.isEmpty() && credits.stream().noneMatch(allocation -> shown.test(allocation.tripOr(own)))
                || rowIdsOf(payment).stream()
                        .filter(txId -> !shown.test(tripOfRow(payment, txId)))
                        .anyMatch(txId -> rowOf(payment, txId).isPresent());
    }

    /**
     * The rows the payment's recording wrote: its own list, then the Bill rows written beside it, which the list
     * does not hold (a registration's per person, a store order's and its refund's on the buyer).
     */
    private static List<String> rowIdsOf(final Payment payment) {
        final Set<String> ids = new LinkedHashSet<>(payment.getTxIds());
        if (payment.hasCheckout() && payment.getCheckout().getFinalizedAt() != null) {
            payment.getCheckout().getRows().forEach(row -> ids.add(CheckoutCommands.billTxId(payment,
                    row.getUserId())));
        }
        if (payment.hasOrder() && !payment.isSandbox()) {
            ids.add(StoreOrders.billTxId(payment.getPaymentId()));
            if (payment.getRefundedCents() > 0L) {
                ids.add(StoreOrders.refundBillTxId(payment.getPaymentId()));
            }
        }
        return List.copyOf(ids);
    }

    /**
     * The live row a payment wrote under {@code txId} (a row staff deleted since is left out, as the ledger does).
     * A row is keyed by its person, which the payment's list does not hold, so the people the payment names are
     * tried, the likeliest first ({@link #likeliestFirst}), stopping at the first that holds it: one read per row
     * for every row the recorder named by its person, where trying the payer first cost a read per credited person.
     */
    private static Optional<Transaction> rowOf(final Payment payment, final String txId) {
        return likeliestFirst(payment, txId).stream()
                .map(person -> DAO.getInstance().getTransaction(person, txId, Cached.YES))
                .flatMap(Optional::stream)
                .filter(row -> row.getDeleted() == null)
                .findFirst();
    }

    /**
     * Who holds {@code txId}, likeliest first: the person the id ends with ({@code -pay-{personId}},
     * {@code -bill-{personId}}), the credited people of the row's trip, the payer (donations, refunds, a store
     * order's Bill), then everyone else the payment names (a shared group's member rows written before their ids
     * were deterministic carry no person).
     */
    private static List<Person.Id> likeliestFirst(final Payment payment, final String txId) {
        final List<Person.Id> named = new ArrayList<>();
        if (payment.getPayerId() != null) {
            named.add(payment.getPayerId());
        }
        payment.getAllocations().forEach(allocation -> named.add(allocation.getPersonId()));
        final String tripId = tripOfRow(payment, txId);
        final Set<Person.Id> people = new LinkedHashSet<>();
        named.stream().filter(person -> txId.endsWith("-" + person.getValue())).forEach(people::add);
        payment.getAllocations().stream()
                .filter(allocation -> Objects.equals(allocation.tripOr(payment.getTripId()), tripId))
                .forEach(allocation -> people.add(allocation.getPersonId()));
        people.addAll(named);
        return List.copyOf(people);
    }

    /**
     * Whether a ledger row links to the transaction page for this reader: only when that page would admit them, by
     * its own rule (trip/transaction.xhtml). A site admin; the row's own person; or a finance admin of the row's
     * trip ({@link #staffOpens}, asked once per trip through {@code staffOn}) for a row on that trip's books, the
     * rule {@code TransactionsCommands.tripStaffMayOpen} applies (read from the cache: this only decides a link).
     * Never linked for anyone else: the page would answer "not allowed".
     */
    private boolean linked(final Caller caller, final Map<String, Boolean> staffOn, final String tripId,
            final Transaction row) {
        return caller.isSiteAdmin() || row.getUserId().equals(caller.personId())
                || tripId != null && staffOn.computeIfAbsent(tripId, this::staffOpens)
                        && TripFinanceGate.onBooks(tripId, row, Cached.YES);
    }

    /**
     * Whether the transaction page admits this caller as the trip's staff: its finance admin
     * ({@link TripFinanceGate#canWriteLedgers}) whom the page's {@code ?trip=} resolves for, which that gate needs
     * first ({@code TripCommands.getTripForUser} with the page's own privilege flag, the trip's finance viewer: so
     * on the trip's roster, managing someone on it, or {@code tripFinView} on it).
     */
    private boolean staffOpens(final String tripId) {
        final Caller caller = callerSource.get();
        return gate().canWriteLedgers(tripId) && new TripCommands(() -> new OrgCommands(callerSource))
                .getTripForUser(null, caller.personId(), caller.has(PrivilegeCommands.TRIP_FIN_VIEW, tripId),
                        tripId) != null;
    }

    private static LedgerLine lineOf(final Transaction row, final String tripId, final boolean linked,
            final Locale locale) {
        final String url = !linked ? null : "/trip/transaction.jsf?id=" + row.getUserId().getValue() + "&txId="
                + row.getTxId() + (tripId == null ? "" : "&trip=" + tripId);
        // The person's share: a Shared row (equal credits) holds the group's total.
        final Float share = SHARES.getUserAmount(row);
        final long cents = share == null ? 0L : Math.round(share * 100.0d);
        return new LedgerLine(nameOf(row.getUserId()),
                row.getTxDate() == null ? "" : Formats.format(row.getTxDate(), "yMMMd", locale),
                row.getNote() == null ? "" : row.getNote(), MoneyMath.formatCents(cents), url);
    }

    /** The trip a row is on: another trip's rows carry {@code {paymentId}-t-{tripId}-}, the rest the payment's. */
    private static String tripOfRow(final Payment payment, final String txId) {
        final String prefix = payment.getPaymentId() + "-t-";
        for (final Payment.Allocation allocation : payment.getAllocations()) {
            final String other = allocation.getTripId();
            if (other != null && txId.startsWith(prefix + other + "-")) {
                return other;
            }
        }
        return payment.hasOrder() ? null : payment.getTripId();
    }

    private List<Notice> noticesOf(final Payment payment, final Completion outcome) {
        final List<Notice> notices = new ArrayList<>();
        if (payment.isSandbox()) {
            notices.add(new Notice("info", Text.get(KEY + "notice.dryRun")));
        }
        if (PaymentResults.HELD.equals(outcome.getKind())) {
            notices.add(new Notice("error", Text.get(KEY + "notice.held", payments.holdOf(payment))));
        }
        if (PaymentResults.VERIFY_BANK.equals(outcome.getKind())) {
            notices.add(new Notice("warn", Text.get(KEY + "notice.verifyBank")));
        }
        if (PaymentResults.SETTLING.equals(outcome.getKind())) {
            notices.add(new Notice("info", Text.get(KEY + "notice.settling")));
        }
        if (payment.getStatus() == Payment.Status.FAILED) {
            notices.add(new Notice("error", payment.getFailureCode() == null ? Text.get(KEY + "notice.failed")
                    : Text.get(KEY + "notice.failedCode", payment.getFailureCode())));
        }
        return notices;
    }

    private Recent recentOf(final Payment payment) {
        return new Recent(payment.getPaymentId(), Text.get(KEY + "recent",
                MoneyMath.formatCents(payment.getTotalChargedCents()), nameOf(personOf(payment.getPayerId()))));
    }

    static String orgNameOf(final Payment payment) {
        final String orgId = payment.getOrgId();
        return orgId == null || orgId.isBlank() ? ""
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                        .map(Organization::getName).orElse("");
    }

    private static Person personOf(final Person.Id id) {
        return id == null ? null : DAO.getInstance().getPerson(id, Cached.YES).orElse(null);
    }

    static String nameOf(final Person.Id id) {
        return nameOf(personOf(id));
    }

    private static String nameOf(final Person person) {
        if (person == null) {
            return Text.get("feedback.familyCommands.unknownPerson");
        }
        final String last = person.getLast() == null ? "" : person.getLast();
        return (person.getPreferredName() + " " + last).trim();
    }
}
