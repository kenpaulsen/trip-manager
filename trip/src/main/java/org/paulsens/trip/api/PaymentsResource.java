package org.paulsens.trip.api;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.CheckoutCommands;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.LedgerCommands;
import org.paulsens.trip.action.PayPageCommands;
import org.paulsens.trip.action.PaymentCommands;
import org.paulsens.trip.action.PaymentStatement;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SiteIndex;
import org.paulsens.trip.site.SiteUrls;

/**
 * Starting and completing a payment from a client that is not a browser -- a thin edge over
 * {@code PaymentCommands}, the SAME Java the payment page calls. A native client supplies its own return
 * address (allowlisted), receives the approval URL as data, opens it itself, and comes back to
 * {@code /complete} explicitly rather than by loading a page.
 */
@Slf4j
@Path("payments")
@TripApi
public class PaymentsResource extends BaseResource {

    private static final String V1 = ApiMediaTypes.PAYMENTS_V1;

    @Override
    protected String versionedType() {
        return V1;
    }

    /**
     * The payment screen's boxes for {@code tripId} (2026-12, per-trip amounts): for the caller and each family
     * member they manage, the trips of that trip's organization they may pay in the same charge, each with its
     * balance ({@code PaymentCommands.payForm}, what the payment page shows). The trip asked for is always first
     * for each person, at whatever balance; then every other trip with an amount due. {@code othersApart} says a
     * due trip of the organization is paid on its own screen (another processor or fee rule). Amounts for these
     * go back in {@code tripAmounts}.
     */
    @GET
    @Path("form")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response form(@QueryParam("tripId") final String tripId) {
        final Trip trip = findTrip(tripId);
        if (trip == null) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("feedback.shared.unknownTrip"));
        }
        final PaymentCommands commands = paymentCommands();
        final List<String> memberIds = commands.getPayMemberIds();
        final PaymentCommands.PayForm form = commands.payForm(trip, memberIds);
        final List<Map<String, Object>> people = memberIds.stream().map(id -> personForm(id, form)).toList();
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("tripId", trip.getId());
        result.put("people", people);
        result.put("othersApart", form.othersApart());
        return ok(result);
    }

    private static Map<String, Object> personForm(final String personId,
            final PaymentCommands.PayForm form) {
        final Map<String, Object> person = new LinkedHashMap<>();
        person.put("personId", personId);
        person.put("trips", form.linesOf(personId).stream().map(PaymentsResource::tripLine).toList());
        return person;
    }

    private static Map<String, Object> tripLine(final PaymentCommands.PayLine line) {
        final LedgerCommands.PayTrip payTrip = line.trip();
        final Map<String, Object> trip = new LinkedHashMap<>();
        trip.put("tripId", payTrip.tripId());
        trip.put("title", payTrip.title());
        trip.put("balanceCents", payTrip.balanceCents());
        trip.put("coveredByCredit", payTrip.coveredByCredit());
        trip.put("pageTrip", payTrip.pageTrip());
        return trip;
    }

    /** Live totals for a native client's payment screen: same math the page shows. POST: a map body. */
    @POST
    @Path("quote")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response quote(final PaymentStart body) {
        final Trip trip = findTrip(body == null ? null : body.tripId());
        if (trip == null) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("feedback.shared.unknownTrip"));
        }
        if (bothAmountShapes(body)) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.payments.oneAmountShape"));
        }
        final PaymentCommands commands = paymentCommands();
        final PaymentCommands.Quote quote =
                commands.quoteTrips(trip, tripAmountsOf(body, trip.getId()), body.donation());
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("creditCents", quote.getCreditCents());
        result.put("creditFeeCents", quote.getCreditFeeCents());
        result.put("donationCents", quote.getDonationCents());
        result.put("donationFeeCents", quote.getDonationFeeCents());
        result.put("totalCents", quote.getTotalCents());
        result.put("payerPaysFee", quote.isPayerPays());
        result.put("payable", quote.isPayable());
        result.put("processorLabel", quote.getProcessorLabel());
        // The page's sandbox toggle is gated by paymentsAdmin@org; a client has no other way to learn it.
        result.put("sandboxAllowed", commands.isSandboxAllowed(trip));
        // Additive (2026-12): whether a payment moves real money, which words the dry-run switch.
        result.put("processorLive", quote.isProcessorLive());
        return ok(result);
    }

    /**
     * The caller's OWN payments with organization {@code org} that are still in progress
     * ({@code PaymentCommands.openPaymentsOf}, the Balance page's "Payments in progress"): a bank account to
     * verify, a debit settling, a processor to hear from, or a payment held for an administrator. Deliberately no
     * {@code personId}: a payment is its payer's, and a family manager's payment for a member is the manager's.
     * A row opens its result through {@code complete}, so no page URL goes out.
     */
    @GET
    @Path("open")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response open(@QueryParam("org") final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.store.orgRequired"));
        }
        return ok(paymentCommands().openPaymentsOf(orgId.trim()).stream().map(PaymentsResource::openRow).toList());
    }

    private static Map<String, Object> openRow(final PaymentCommands.OpenPayment open) {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("paymentId", open.paymentId());
        row.put("tripId", open.tripId());
        row.put("tripTitles", open.titles());
        row.put("amountFormatted", open.amountFormatted());
        row.put("startedAt", open.startedAt());
        row.put("kind", open.kind());
        row.put("severity", open.severity());
        row.put("actionNeeded", open.actionNeeded());
        row.put("sandbox", open.sandbox());
        row.put("checkout", open.checkout());
        return row;
    }

    /**
     * Where a trip is paid ({@code PayPageCommands.destination}, the one decision both payment pages ask):
     * {@code inApp} when the app's payment screen takes it, else {@code howToUrl}, the absolute "How to pay" page
     * on the trip's owning organization's site (null while {@code inApp}).
     */
    @GET
    @Path("destination")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response destination(@QueryParam("tripId") final String tripId) {
        final Trip trip = findTrip(tripId);
        if (trip == null) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("feedback.shared.unknownTrip"));
        }
        final PayPageCommands payPage = new PayPageCommands(this::caller);
        final boolean inApp = payPage.inApp(trip.getId());
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("tripId", trip.getId());
        result.put("inApp", inApp);
        // On the trip's owning organization's site, as every page URL the API hands out is: the apps call the API
        // on the product host, where an organization's page is not served (docs/api-contract.md).
        result.put("howToUrl", inApp ? null : SiteUrls.pageUrlForTrip(trip, payPage.howToUrl(trip.getId()),
                LocalMode.isLocal(), this::absoluteUrl, new ConfigCommands()));
        return ok(result);
    }

    /**
     * Starts a payment; answers how to complete it: {@code approvalUrl} to open (a redirect processor), or
     * {@code clientSecret} + {@code publishableKey} for the native PaymentSheet (Stripe). {@code paymentId}
     * is what the client completes or cancels afterwards. The return URL must be allowlisted; for an inline
     * processor it is the sheet's return URL for redirect-based methods.
     */
    @POST
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response start(@HeaderParam(CSRF_HEADER) final String csrf, final PaymentStart body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        final Trip trip = findTrip(body == null ? null : body.tripId());
        if (trip == null) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("feedback.shared.unknownTrip"));
        }
        if (body.returnUrl() == null || !isAllowed(body.returnUrl())) {
            return error(400, ApiErrors.BAD_REQUEST,
                    Text.get("api.shared.returnUrlNotAllowed"));
        }
        if (bothAmountShapes(body)) {
            return error(400, ApiErrors.BAD_REQUEST, Text.get("api.payments.oneAmountShape"));
        }
        final PaymentCommands.Start start = paymentCommands().startTripsPayment(trip,
                tripAmountsOf(body, trip.getId()), body.donation(), Boolean.TRUE.equals(body.sandbox()),
                body.returnUrl());
        if (start == null) {
            return error(400, ApiErrors.BAD_REQUEST,
                    Text.get("api.payments.notStarted"));
        }
        return ok(startBody(start));
    }

    /**
     * How a started payment is completed, as both doors that start one answer it (this resource and the priced
     * checkout): {@code approvalUrl} for a redirect processor, or {@code publishableKey} + {@code clientSecret}
     * for an inline one. The keys and their order are the wire contract the apps decode.
     */
    static Map<String, Object> startBody(final PaymentCommands.Start start) {
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("paymentId", start.getPaymentId());
        result.put("approvalUrl", start.getApprovalUrl());
        result.put("publishableKey", start.getPublishableKey());
        result.put("clientSecret", start.getClientSecret());
        result.put("merchantName", start.getMerchantName());
        // Additive (2026-12), an inline form's only: the methods the processor allows and those with a price of
        // their own, so an app needs no list of its own (docs/api-contract.md, "In-app checkout").
        if (start.isInline()) {
            result.put("allowedMethods", typesOf(start.getAllowedTypes()));
            result.put("ownPricedMethods", typesOf(start.getOwnPricedTypes()));
        }
        return result;
    }

    private static List<String> typesOf(final String joined) {
        return (joined == null || joined.isBlank()) ? List.of() : List.of(joined.split(","));
    }

    /** Completes an approved payment (capture + record + mail); safe to retry. */
    @POST
    @Path("{paymentId}/complete")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response complete(@PathParam("paymentId") final String paymentId,
            @HeaderParam(CSRF_HEADER) final String csrf, final CompleteRequest body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        final PaymentCommands.Completion outcome =
                paymentCommands().completePayment(paymentId, body == null ? null : body.token());
        if ("notfound".equals(outcome.getStatus())) {
            return error(404, ApiErrors.NOT_FOUND, outcome.getMessage());
        }
        return ok(withStatement(resultBody(outcome, registeredBy(outcome)), outcome));
    }

    /**
     * Adds the itemized statement the result page shows ({@code PaymentStatement}; docs/api-contract.md, "In-app
     * checkout") to a described outcome's body: the credits, the donation, the fee, the total, any refund, who paid
     * when the caller did not, the references, and for staff the Stripe dashboard and lookup links. Additive
     * (2026-12-14); absent for an outcome that was not described, null when the caller may not see the payment.
     */
    private Map<String, Object> withStatement(final Map<String, Object> result,
            final PaymentCommands.Completion outcome) {
        if (outcome.getHeadline() != null) {
            result.put("statement", statementRow(new PaymentStatement(this::caller).of(outcome.getPaymentId())));
        }
        return result;
    }

    private Map<String, Object> statementRow(final PaymentStatement.Statement statement) {
        if (statement == null) {
            return null;
        }
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("itemized", statement.itemized());
        row.put("lines", statement.lines().stream().map(PaymentsResource::statementLine).toList());
        row.put("donation", statement.donation());
        row.put("fee", statement.fee());
        row.put("feeNote", statement.feeNote());
        row.put("total", statement.total());
        row.put("refunded", statement.refunded());
        row.put("paidBy", statement.paidBy());
        row.put("references", Stream.of(statement.orderRef(), statement.captureRef(), statement.ours())
                .filter(Objects::nonNull).map(PaymentsResource::referenceRow).toList());
        row.put("stripeUrl", statement.stripeUrl());
        // On the payment's organization's site, as every page URL the API hands out is: the apps call the API on the
        // product host, where an organization's admin page does not reach its payments (docs/api-contract.md).
        row.put("lookupUrl", statement.lookupPath() == null ? null : SiteUrls.pageUrlForOrgId(statement.orgId(),
                statement.lookupPath(), LocalMode.isLocal(), this::absoluteUrl, new ConfigCommands()));
        return row;
    }

    private static Map<String, Object> statementLine(final PaymentStatement.Line line) {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", line.name());
        row.put("trip", line.trip());
        row.put("amount", line.amount());
        row.put("you", line.you());
        return row;
    }

    private static Map<String, Object> referenceRow(final PaymentStatement.Ref ref) {
        return Map.of("kind", ref.kind().wire(), "value", ref.value());
    }

    /** Whom a checkout payment's outcome registered, read fresh; empty for every other payment. */
    private List<CheckoutCommands.ResultRow> registeredBy(final PaymentCommands.Completion outcome) {
        return outcome.isCheckout()
                ? new CheckoutCommands(this::caller).registeredBy(findTrip(outcome.getTripId()), outcome)
                : List.of();
    }

    /**
     * THE result body (docs/api-contract.md, "In-app checkout"): what {@code complete}, the describing cancel and
     * the registration checkout's at-once completion (a free party, an offline record) all answer, so the apps
     * read one shape. Every value is the {@code Completion}'s, the Java the payment and registration pages show.
     * The payer's words, receipt and timeline go out only for an outcome that was described (the payer's own door):
     * an offline record has none, and claiming {@code mailExpected: false} or an empty timeline there would be
     * wrong. {@code registered} comes with a checkout's outcome only.
     */
    static Map<String, Object> resultBody(final PaymentCommands.Completion outcome,
            final List<CheckoutCommands.ResultRow> registered) {
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", outcome.getStatus());
        result.put("message", outcome.getMessage());
        result.put("dryRunLines", outcome.getDryRunLines());
        // Additive (2026-12-10): the payer's own words and what to do next, so an app can show what the web shows
        // without a new status (docs/api-contract.md).
        result.put("kind", outcome.getKind());
        result.put("chipSeverity", outcome.getChipSeverity());
        if (outcome.getPaymentId() != null) {
            result.put("paymentId", outcome.getPaymentId());
        }
        if (outcome.getHeadline() != null) {
            described(result, outcome);
        }
        if (outcome.isCheckout()) {
            result.put("checkout", true);
            result.put("registered", registered.stream().map(PaymentsResource::registeredRow).toList());
        }
        return result;
    }

    /** The described outcome's words, receipt and timeline ({@code PaymentResults.describe}). */
    private static void described(final Map<String, Object> result, final PaymentCommands.Completion outcome) {
        result.put("headline", outcome.getHeadline());
        result.put("body", outcome.getBody());
        result.put("next", outcome.getNext());
        result.put("startedAt", outcome.getStartedAt());
        // Additive (2026-12-11): when a FINISHED payment went on the balance; null while it is on its way.
        result.put("paidAt", outcome.getPaidAt());
        result.put("mailExpected", outcome.isMailExpected());
        if (outcome.isVerifyBank()) {
            final Map<String, Object> action = new LinkedHashMap<>();
            action.put("type", "verify_bank_account");
            action.put("url", outcome.getVerifyUrl());
            action.put("depositsBy", outcome.getDepositsBy() == null ? null : outcome.getDepositsBy().toString());
            action.put("microdepositType", outcome.getMicrodepositType());
            result.put("action", action);
        }
        // Additive (2026-12): the receipt and the timeline the result page shows. Times are instants; the apps
        // print them in the device's clock, so no words-in-a-zone field goes out.
        result.put("tripId", outcome.getTripId());
        result.put("amountFormatted", outcome.getAmountFormatted());
        result.put("orgName", outcome.getOrgName());
        result.put("tripTitles", outcome.getTripTitleList());
        result.put("processorName", outcome.getProcessorName());
        // Additive (2026-12-12): what paid, as codes and in the request's words; null for a payment from before it.
        result.put("paymentMethod", paymentMethodRow(outcome.getPaidBy()));
        result.put("paymentMethodLabel", outcome.getPaymentMethodLabel());
        result.put("reference", outcome.getReference());
        result.put("orgContactEmail", outcome.getOrgContactEmail());
        result.put("recordedBefore", outcome.isRecordedBefore());
        result.put("cancelRefused", outcome.getCancelRefused());
        result.put("steps", outcome.getSteps().stream().map(PaymentsResource::stepRow).toList());
    }

    /** The method's codes ({@code type} always; the rest when the processor said), or null for none. */
    private static Map<String, Object> paymentMethodRow(final Payment.PaidBy paidBy) {
        if (paidBy == null) {
            return null;
        }
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("type", paidBy.type());
        putIfPresent(row, "brand", paidBy.brand());
        putIfPresent(row, "last4", paidBy.last4());
        putIfPresent(row, "wallet", paidBy.wallet());
        putIfPresent(row, "bankName", paidBy.bankName());
        return row;
    }

    private static void putIfPresent(final Map<String, Object> row, final String key, final String value) {
        if (value != null) {
            row.put(key, value);
        }
    }

    private static Map<String, Object> stepRow(final PaymentCommands.Step step) {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("label", step.label());
        row.put("detail", step.detail());
        row.put("state", step.state());
        row.put("at", step.at());
        return row;
    }

    private static Map<String, Object> registeredRow(final CheckoutCommands.ResultRow person) {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("personId", person.personId());
        row.put("name", person.name());
        row.put("registrationType", person.registrationType());
        row.put("price", person.price());
        row.put("statusCode", person.statusCode());
        row.put("status", person.status());
        // The page shows a blank cell; on the wire a ticket not minted yet is null.
        row.put("ticketCode", person.ticketCode() == null || person.ticketCode().isBlank() ? null
                : person.ticketCode());
        return row;
    }

    /**
     * The payer picked a payment method inside the inline form (the page's Payment Element reports
     * {@code us_bank_account}, {@code card}, ...): re-price a payer-pays total for that method and answer the
     * current fee and total ({@code changed} says whether anything moved). A method the processor does not allow
     * (or one it does not know) is 409 {@code PAYMENT_METHOD_NOT_ALLOWED}: the payer picks another. Harmless for
     * every other case: a redirect processor or an org that absorbs fees answers the unchanged total.
     */
    @POST
    @Path("{paymentId}/method")
    @Consumes({V1, MediaType.APPLICATION_JSON})
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response method(@PathParam("paymentId") final String paymentId,
            @HeaderParam(CSRF_HEADER) final String csrf, final MethodRequest body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        final PaymentCommands.Reprice outcome =
                paymentCommands().selectMethod(paymentId, body == null ? null : body.type());
        if (outcome == null) {
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.payments.unknownPayment"));
        }
        if (!outcome.allowed()) {
            return error(409, ApiErrors.PAYMENT_METHOD_NOT_ALLOWED, Text.get("api.payments.methodNotAllowed"));
        }
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("paymentId", outcome.paymentId());
        result.put("creditFeeCents", outcome.creditFeeCents());
        result.put("totalCents", outcome.totalCents());
        result.put("totalFormatted", outcome.totalFormatted());
        result.put("changed", outcome.changed());
        result.put("pricedFor", outcome.pricedForMethod());
        return ok(result);
    }

    /**
     * Cancels a not-yet-captured payment. With the opt-in body {@code {"describe": true}} (2026-12) it is the
     * website's cancel return instead ({@code PaymentCommands.returnFromCancel}): the result body of
     * {@code complete} plus {@code cancelled} and {@code state}, so a cancel the processor refused (a debit
     * settling, the money already in) comes back as that payment's real result. Without that body the answer is
     * exactly what it always was.
     *
     * <p>The body is read as raw text, with no {@code @Consumes}: the shipped apps post NO body (and the Android
     * client may send an empty one under any content type), and a typed JSON entity could answer them 415 where
     * this endpoint has always answered. Anything that is not a JSON object saying {@code describe: true} is the
     * plain cancel.
     */
    @POST
    @Path("{paymentId}/cancel")
    @Produces({V1, MediaType.APPLICATION_JSON})
    public Response cancel(@PathParam("paymentId") final String paymentId,
            @HeaderParam(CSRF_HEADER) final String csrf, final String body) {
        if (csrfMissing(csrf)) {
            return error(403, ApiErrors.CSRF, Text.get("api.shared.csrfMissing", CSRF_HEADER));
        }
        if (wantsDescription(body)) {
            return describedCancel(paymentId);
        }
        final boolean canceled = paymentCommands().cancelPayment(paymentId);
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("cancelled", canceled);
        // Null (absent) for a payment that is not the caller's to ask about.
        result.put("state", paymentCommands().stateOf(paymentId));
        return ok(result);
    }

    /** The describing cancel: the cancel return's outcome as the result body, plus the cancel's two answers. */
    private Response describedCancel(final String paymentId) {
        final PaymentCommands commands = paymentCommands();
        final PaymentCommands.Completion outcome = commands.returnFromCancel(paymentId);
        if ("notfound".equals(outcome.getStatus())) {
            // As complete answers it: nothing of the caller's is open under that id.
            return error(404, ApiErrors.NOT_FOUND, Text.get("api.payments.unknownPayment"));
        }
        final Map<String, Object> result = withStatement(resultBody(outcome, registeredBy(outcome)), outcome);
        result.put("cancelled", "cancelled".equals(outcome.getStatus()) && outcome.getCancelRefused() == null);
        result.put("state", commands.stateOf(paymentId));
        return ok(result);
    }

    /** Whether a cancel's raw body is the JSON object {@code {"describe": true}} (any other body: the plain cancel). */
    static boolean wantsDescription(final String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            final JsonNode describe = DAO.getInstance().getMapper().readTree(body).path("describe");
            return describe.isBoolean() && describe.booleanValue();
        } catch (final IOException ex) {
            return false;
        }
    }

    private PaymentCommands paymentCommands() {
        return new PaymentCommands(this::caller);
    }

    /**
     * Whether a client-supplied address is one we are willing to send a payer back to: under a configured
     * prefix, OR on an organization's own site ({@code https://{slug}.{base}}) for any slug currently
     * known to the {@link SiteIndex} -- a payment started on acme.unitetrip.com returns to acme without a
     * site admin listing every tenant, and a slug that is cleared stops being accepted with it.
     *
     * <p>The allowlist is a setting so an app's custom scheme can be added at release time rather than
     * needing a deploy. Both matching rules live in {@link RedirectAllowlist}, where they are tested. Shared with
     * the registration checkout's start ({@code RegistrationsResource}), so both doors answer one rule.
     */
    static boolean isAllowed(final String url) {
        return RedirectAllowlist.allows(
                url, Beans.get(ConfigCommands.class).getString(KnownSettings.PAYMENT_RETURN_URL_PREFIXES))
                || RedirectAllowlist.allowsOrgSite(url, PaymentsResource::isOrgHost);
    }

    private static boolean isOrgHost(final String host) {
        return SiteIndex.getInstance().resolve(host).isOrg();
    }

    /**
     * The body's amounts as per-trip amounts: {@code tripAmounts} as sent, or the flat {@code amounts} (what the
     * shipped apps send) as amounts for the body's own trip.
     */
    private static Map<String, Map<String, Object>> tripAmountsOf(final PaymentStart body, final String tripId) {
        final Map<String, Map<String, Object>> tripAmounts = new LinkedHashMap<>();
        if (body != null && body.tripAmounts() != null) {
            body.tripAmounts().forEach((id, amounts) -> tripAmounts.put(id, amounts == null ? Map.of()
                    : new LinkedHashMap<>(amounts)));
        }
        if (body != null && body.amounts() != null && !body.amounts().isEmpty()) {
            tripAmounts.put(tripId, new LinkedHashMap<>(body.amounts()));
        }
        return tripAmounts;
    }

    /** A body may say its amounts one way or the other, never both: which would win is not the client's guess. */
    private static boolean bothAmountShapes(final PaymentStart body) {
        return body != null && body.amounts() != null && !body.amounts().isEmpty()
                && body.tripAmounts() != null && !body.tripAmounts().isEmpty();
    }

    /**
     * The v2 start/quote body: per-person dollar amounts keyed by person id for the body's trip ({@code amounts}),
     * or per trip ({@code tripAmounts}: trip id &rarr; person id &rarr; dollars, 2026-12; the trips
     * {@code GET payments/form} offers), plus an optional donation.
     */
    public record PaymentStart(String tripId, Map<String, Object> amounts, String donation,
            Boolean sandbox, String returnUrl, Map<String, Map<String, Object>> tripAmounts) {
    }

    /** The method-pick body: the processor's payment method type ({@code card}, {@code us_bank_account}, ...). */
    public record MethodRequest(String type) {
    }

    /** The v2 complete body: the processor's return token (PayPal's {@code token} query param; null for Stripe). */
    public record CompleteRequest(String token) {
    }

}
