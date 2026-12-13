package org.paulsens.trip.action;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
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
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.site.ListingScope;

/**
 * Staff's "Find a payment" (docs/payments.md, "Finding a payment"): from any reference staff hold (our payment id,
 * Stripe's {@code pi_...}, a PayPal order or capture id, a ledger row id, a store order number) to the whole payment
 * as we recorded it. Read-only: nothing here asks the processor or changes a payment
 * ({@link PaymentCommands#staffOutcome}).
 *
 * <p><b>Who sees what</b> (owner's decision): a site admin every payment, an organization's {@code paymentsAdmin}
 * that organization's, a {@code tripFinAdmin} the payments on that trip; a store order's payment (no trip) needs one
 * of the first two. Like every money read, only a payment of an organization the request's site reaches
 * ({@code ListingScope}). A payment outside the caller's reach answers EXACTLY like one that does not exist, in the
 * result and in the audit trail, so the lookup never confirms that a payment exists.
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
     * The header: amount, the status chip (the result page's label key and severity), the mode ({@code dryRun},
     * {@code testKeys} or {@code live}) and how it was found. {@code openHere} is true for a site admin looking at a
     * payment still open, which Admin, Payments can finish or abandon.
     */
    public record Header(String paymentId, String amount, String chipKey, String chipSeverity, String mode,
            String foundBy, boolean openHere) {
    }

    /** Who paid, what for, and the organization; {@code payerEmail} is null when the payer's privacy withholds it. */
    public record Who(String payerName, String payerEmail, String paidFor, String tripId, String orgName,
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
     * The processor's references: {@code processorType} is the type's name ({@code STRIPE}, {@code PAYPAL}, ...),
     * {@code processor} its label, {@code stripeUrl} the dashboard page of a Stripe payment (null otherwise).
     */
    public record Refs(String paymentId, String orderRef, String captureId, String processorType, String processor,
            String processorLabel, String stripeUrl) {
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

    /** One ledger row, linked to that person's row on the trip's books. */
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
        return kind == QueryKind.EMPTY ? "" : Text.get(KEY + "kind." + camel(kind.name()));
    }

    /**
     * Looks the query up and AUDITS it (actor, kind, payment id or "none"): the Find button and a link's first
     * visit. A blank query finds nothing and logs nothing.
     */
    public Result find(final String query) {
        final Result result = resolve(query);
        if (result.blank()) {
            return result;
        }
        final String message = "Payment lookup by " + result.kind().name() + ": "
                + (result.found() ? "found" : "none");
        final Optional<Payment> hit = result.found()
                ? DAO.getInstance().getPayment(result.card().header().paymentId()) : Optional.empty();
        if (hit.isPresent()) {
            // On the payment's own organization's trail, as every other record of that payment is.
            audit.payment(hit.get(), true, message, callerSource.get().auditActor());
        } else {
            audit.payment("none", true, message, callerSource.get().auditActor());
        }
        return result;
    }

    /** {@link #find} without the audit: the page's re-render of a lookup it already made. */
    public Result resolve(final String query) {
        final String q = query == null ? "" : query.trim();
        final QueryKind kind = kind(q);
        if (kind == QueryKind.EMPTY) {
            return new Result("", kind, false, false, null);
        }
        final Caller caller = callerSource.get();
        final Card card = caller.isAuthenticated() ? match(q, kind, caller).map(this::cardOf).orElse(null) : null;
        return new Result(q, kind, kind == QueryKind.STRIPE_CHARGE, kind == QueryKind.STRIPE_PAYMENT, card);
    }

    /** A constant's name as the lowerCamel key segment the bundles hold: {@code STRIPE_PAYMENT} is stripePayment. */
    static String camel(final String constant) {
        final StringBuilder key = new StringBuilder();
        for (final String part : constant.toLowerCase(Locale.ROOT).split("_")) {
            key.append(key.isEmpty() ? part : Character.toUpperCase(part.charAt(0)) + part.substring(1));
        }
        return key.toString();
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
        if (PaymentRecorder.paymentIdOfRow(q) != null) {
            return QueryKind.LEDGER_ROW;
        }
        if (PAYPAL.matcher(q).matches()) {
            return QueryKind.PAYPAL_ID;
        }
        return ORDER_NUMBER.matcher(q).matches() ? QueryKind.ORDER_NUMBER : QueryKind.OTHER;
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
        final String pointId = kind == QueryKind.LEDGER_ROW ? PaymentRecorder.paymentIdOfRow(q) : q;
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
     * payments admin, or (for a trip's payment) the trip's finance admin.
     */
    static boolean mayView(final Caller caller, final Payment payment) {
        if (!caller.isAuthenticated() || !ListingScope.reachable(payment.getOrgId())) {
            return false;
        }
        if (caller.isSiteAdmin()) {
            return true;
        }
        final String orgId = payment.getOrgId();
        if (orgId != null && !orgId.isBlank() && caller.has(PrivilegeCommands.PAYMENTS_ADMIN, orgId)) {
            return true;
        }
        final String tripId = payment.getTripId();
        return !payment.hasOrder() && tripId != null && !tripId.isBlank()
                && caller.has(PrivilegeCommands.TRIP_FIN_ADMIN, tripId);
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
        // What Admin, Payments lists (it never lists a dry run).
        final boolean open = !payment.isSandbox() && (payment.getStatus() == Payment.Status.CREATED
                || payment.getStatus() == Payment.Status.CAPTURED);
        final Header header = new Header(payment.getPaymentId(), MoneyMath.formatCents(payment.getTotalChargedCents()),
                chipKeyOf(outcome.getKind()), outcome.getChipSeverity(), modeOf(payment),
                Text.get(KEY + "foundBy." + camel(hit.match().name())), open && caller.isSiteAdmin());
        return new Card(header, whoOf(payment, caller), moneyOf(payment, outcome), refsOf(payment),
                ledgerOf(payment), noticesOf(payment, outcome), outcome.getSteps());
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

    /** A dry run, a payment on the processor's test keys, or a live one. */
    private static String modeOf(final Payment payment) {
        if (payment.isSandbox()) {
            return "dryRun";
        }
        return KeySet.of(payment, configOf(payment)).isTest() ? "testKeys" : "live";
    }

    private static PaymentProcessorConfig configOf(final Payment payment) {
        if (payment.getOrgId() == null || payment.getProcessorConfigId() == null) {
            return null;
        }
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(payment.getOrgId()),
                PaymentProcessorConfig.Id.from(payment.getProcessorConfigId()), Cached.YES).orElse(null);
    }

    private Who whoOf(final Payment payment, final Caller caller) {
        final Person payer = personOf(payment.getPayerId());
        final String email = payer == null || payer.getEmail() == null || payer.getEmail().isBlank()
                || PrivacyView.of(caller.person(Cached.YES), payer, true).getEmail() != PrivacyView.State.SHOW
                ? null : payer.getEmail();
        final List<Credit> credits = payment.getAllocations().stream()
                .map(allocation -> new Credit(nameOf(allocation.getPersonId()),
                        MoneyMath.formatCents(allocation.getAmountCents())))
                .toList();
        final String tripId = payment.hasOrder() ? null : payment.getTripId();
        return new Who(nameOf(payer), email, payments.describe(payment), tripId, orgNameOf(payment), credits);
    }

    private Money moneyOf(final Payment payment, final Completion outcome) {
        final Long actual = payment.getActualFeeCents();
        final String method = outcome.getPaymentMethodLabel() != null ? outcome.getPaymentMethodLabel()
                : payments.methodOf(payment);
        return new Money(MoneyMath.formatCents(payment.getTotalChargedCents()),
                MoneyMath.formatCents(payment.getCreditTotalCents()),
                MoneyMath.formatCents(payment.getCreditFeeCents()),
                MoneyMath.formatCents(payment.getDonationCents()),
                MoneyMath.formatCents(payment.getDonationFeeCents()),
                actual == null ? null : MoneyMath.formatCents(actual),
                Text.get(KEY + "feesBy." + camel(payment.getFeesPaidBy().name())),
                payment.getRefundedCents() > 0L ? MoneyMath.formatCents(payment.getRefundedCents()) : null,
                method);
    }

    private static Refs refsOf(final Payment payment) {
        final PaymentProcessorConfig config = configOf(payment);
        final ProcessorType type = payment.getProcessorType();
        final String ref = payment.getOrderRef();
        final String stripeUrl = type == ProcessorType.STRIPE && ref != null && ref.startsWith("pi_")
                ? DASHBOARD + (payment.isSandbox() || KeySet.of(payment, config).isTest() ? "test/" : "")
                        + "payments/" + ref
                : null;
        return new Refs(payment.getPaymentId(), ref, payment.getCaptureId(), type == null ? "" : type.name(),
                type == null ? Text.get("labels.paymentProcessorUnknown") : type.getDisplayLabel(),
                config == null ? null : config.getLabel(), stripeUrl);
    }

    private Ledger ledgerOf(final Payment payment) {
        final List<LedgerLine> lines = new ArrayList<>();
        final Locale locale = RequestContext.currentLocale();
        for (final String txId : payment.getTxIds()) {
            rowOf(payment, txId).ifPresent(row -> lines.add(lineOf(payment, row, locale)));
        }
        final String none = payment.isSandbox() ? Text.get(KEY + "ledger.dryRun") : Text.get(KEY + "ledger.notYet");
        if (lines.isEmpty()) {
            return new Ledger(Text.get(KEY + "ledger.none"),
                    payment.isSandbox() ? Text.get("common.dryRun") : Text.get("common.notYet"), lines, none);
        }
        return new Ledger(Text.get(KEY + "ledger.lines", lines.size()), lines.get(0).date(), lines, none);
    }

    /**
     * The live row a payment wrote under {@code txId} (a row staff deleted since is left out, as the ledger does).
     * A row is keyed by its person, which the payment's list does not hold, so each person the payment names is
     * tried: the payer (refunds and donations), then each credited person (credits, and a shared group's member
     * rows).
     */
    private static Optional<Transaction> rowOf(final Payment payment, final String txId) {
        final Set<Person.Id> people = new LinkedHashSet<>();
        if (payment.getPayerId() != null) {
            people.add(payment.getPayerId());
        }
        payment.getAllocations().forEach(allocation -> people.add(allocation.getPersonId()));
        return people.stream()
                .map(person -> DAO.getInstance().getTransaction(person, txId, Cached.YES))
                .flatMap(Optional::stream)
                .filter(row -> row.getDeleted() == null)
                .findFirst();
    }

    private static LedgerLine lineOf(final Payment payment, final Transaction row, final Locale locale) {
        final String tripId = tripOfRow(payment, row.getTxId());
        final String url = "/trip/transaction.jsf?id=" + row.getUserId().getValue() + "&txId=" + row.getTxId()
                + (tripId == null ? "" : "&trip=" + tripId);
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

    private static String orgNameOf(final Payment payment) {
        final String orgId = payment.getOrgId();
        return orgId == null || orgId.isBlank() ? ""
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                        .map(Organization::getName).orElse("");
    }

    private static Person personOf(final Person.Id id) {
        return id == null ? null : DAO.getInstance().getPerson(id, Cached.YES).orElse(null);
    }

    private static String nameOf(final Person.Id id) {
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
