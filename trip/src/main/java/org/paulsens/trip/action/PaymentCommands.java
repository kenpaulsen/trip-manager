package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.io.Serial;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.dynamo.PaymentDAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.pay.FakeProcessor;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentMethods;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.pay.PricedMethod;
import org.paulsens.trip.site.ListingScope;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * The payment flow, ALL of it in Java (a user-locked rule: the mir2026 xhtml-driven callback handling made
 * mobile impossible): quote &rarr; start (order + redirect, or an inline client secret for the page's Payment
 * Element / the apps' PaymentSheet) &rarr; complete (capture + record + mail) &rarr; cancel, plus the
 * site-admin reconciliation actions and the trusted {@code *FromWebhook} entry points Stripe's webhook
 * resource calls after verifying the event. The page and the REST resource are both thin callers of these
 * same methods.
 *
 * <p>Ordering on completion is what makes money safe here: capture first, then the conditional
 * {@code CREATED->CAPTURED} transition (double-submits serialize at the row), then gross verification (a
 * mismatch parks the payment in CAPTURED for a human), then the idempotent ledger write, then
 * {@code CAPTURED->RECORDED}, then mail (which may fail without consequence to the money). A crash anywhere
 * leaves a row the return page or the reconciliation list can finish.
 *
 * <p>SANDBOX (the {@code paymentsAdmin} toggle) runs the same pipeline against the config's sandbox
 * credential set, but the recorder dry-runs: no ledger rows, no mail, audits prefixed {@code [SANDBOX]},
 * and the would-have-written rows come back for the page's info dialog.
 */
@Slf4j
@Named("payment")
@ApplicationScoped
public class PaymentCommands {
    /** How {@link #paidWith} prints the day a payment arrived: "10/30/2026", the receipt's own format. */
    private static final java.time.format.DateTimeFormatter RECEIVED_DATE =
            java.time.format.DateTimeFormatter.ofPattern("M/d/yyyy", java.util.Locale.US);
    /** How many lost optimistic-lock races a refund or fee delivery absorbs before asking for a redelivery. */
    static final int REFUND_ATTEMPTS = 4;

    private final Supplier<Caller> callerSource;
    private final OrgCommands orgs;
    private final AuditCommands audit;
    private final PaymentRecorder recorder;
    private final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors;
    private final Supplier<PaymentMailer> mailerSource;
    /** Priced checkout's finalize step (docs/checkout.md); created lazily, it builds a PaymentCommands too. */
    private final Supplier<CheckoutCommands> checkoutSource;
    /**
     * The store's half of an order payment (docs/store.md): the order row, its Bill, inventory and mail. Lazy for
     * the same reason as checkout's, and asked only for a payment that {@code hasOrder()}.
     */
    private final Supplier<StoreOrders> storeSource;

    public PaymentCommands() {
        this(Caller::current);
    }

    /** The REST edge's constructor: same defaults, but the caller comes from the servlet session. */
    public PaymentCommands(final Supplier<Caller> callerSource) {
        this(callerSource, new OrgCommands(callerSource), new AuditCommands(), new PaymentRecorder(),
                PaymentProcessors::forConfig,
                () -> new PaymentMailer(org.paulsens.trip.api.Beans.get(MailCommands.class),
                        id -> DAO.getInstance().getPerson(id, Cached.YES).orElse(null)));
    }

    /** Test seam: every collaborator handed in. */
    public PaymentCommands(final Supplier<Caller> callerSource, final OrgCommands orgs,
            final AuditCommands audit, final PaymentRecorder recorder,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors,
            final Supplier<PaymentMailer> mailerSource) {
        this(callerSource, orgs, audit, recorder, processors, mailerSource, () -> new CheckoutCommands(callerSource));
    }

    /** Test seam with the checkout finalizer handed in too. */
    public PaymentCommands(final Supplier<Caller> callerSource, final OrgCommands orgs,
            final AuditCommands audit, final PaymentRecorder recorder,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors,
            final Supplier<PaymentMailer> mailerSource, final Supplier<CheckoutCommands> checkoutSource) {
        this(callerSource, orgs, audit, recorder, processors, mailerSource, checkoutSource,
                () -> new StoreOrders(callerSource));
    }

    /** Test seam with the store's order hooks handed in as well. */
    public PaymentCommands(final Supplier<Caller> callerSource, final OrgCommands orgs,
            final AuditCommands audit, final PaymentRecorder recorder,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors,
            final Supplier<PaymentMailer> mailerSource, final Supplier<CheckoutCommands> checkoutSource,
            final Supplier<StoreOrders> storeSource) {
        this.callerSource = callerSource;
        this.orgs = orgs;
        this.audit = audit;
        this.recorder = recorder;
        this.processors = processors;
        this.mailerSource = mailerSource;
        this.checkoutSource = checkoutSource;
        this.storeSource = storeSource;
    }

    // ------------------------------------------------------------------ page-facing views

    /**
     * Whether the signed-in user may flip the page into sandbox mode for THIS trip: exactly the trip's
     * {@link #isPaymentsAdmin payments admins}, since sandbox mode exercises the org's sandbox credentials.
     */
    public boolean isSandboxAllowed(final Trip trip) {
        return isPaymentsAdmin(trip);
    }

    /**
     * Whether the signed-in user is a payments admin for THIS trip: site admin, or a holder of {@code
     * paymentsAdmin} scoped to the trip's org (the grant follows the org -- the global variant is retired, org
     * migration 2026-08). It opens the trip editor's Payment Settings and the payment page's sandbox mode. An
     * org-less legacy trip has no org to hold the grant, so only site admins pass there.
     */
    public boolean isPaymentsAdmin(final Trip trip) {
        return isPaymentsAdminOf(trip == null ? null : trip.getOrgId());
    }

    /**
     * {@link #isPaymentsAdmin(Trip)} asked of an ORGANIZATION: the rule itself, for a caller that has an org and
     * no trip yet (the trips API creating one, or moving one). A site admin, or the org's {@code paymentsAdmin}.
     */
    public boolean isPaymentsAdminOf(final String orgId) {
        final Caller current = caller();
        if (current.isSiteAdmin()) {
            return true;
        }
        return orgId != null && !orgId.isBlank() && current.has(PrivilegeCommands.PAYMENTS_ADMIN, orgId);
    }

    /**
     * The payment page's FROZEN member key list: the signed-in payer first, then (for a family manager)
     * every family member. Ids as strings -- the page's amount inputs bind into a map keyed by these.
     */
    public List<String> getPayMemberIds() {
        final Person me = currentPerson();
        if (me == null) {
            return List.of();
        }
        final List<String> ids = new ArrayList<>();
        ids.add(me.getId().getValue());
        final org.paulsens.trip.model.Family fam = (me.getFamilyId() == null) ? null
                : DAO.getInstance().getFamily(me.getFamilyId(), Cached.NO).orElse(null);
        if (fam != null && fam.isManager(me.getId())) {
            fam.getMemberIds().stream()
                    .map(Person.Id::getValue)
                    .filter(id -> !ids.contains(id))
                    .forEach(ids::add);
        }
        return ids;
    }

    /** A fresh amounts map for the page's view state (ids &rarr; typed dollar text; scalars only). */
    public Map<String, Object> newAmounts() {
        return new java.util.HashMap<>();
    }

    /**
     * One amount box on the payment page (2026-12, per-trip amounts): whose ({@code personId}), and the trip it is
     * for with that trip's balance as the page opened ({@code trip}, the ledger's own row: the page and the REST
     * answer read it, so a field added there reaches both). {@code key} is what the page's amounts map binds the
     * box into. Frozen in the view on first render; the start re-checks every box against a fresh read
     * ({@link #startPayment(Trip, PayForm, Map, Object, boolean, String)}).
     */
    public record PayLine(String key, String personId, LedgerCommands.PayTrip trip) implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.
    }

    /**
     * The payment page's boxes: one per payer per trip, in page order ({@link #payForm}). {@code othersApart} says
     * that some payer has an amount due on a trip of this organization that this payment cannot include (paid
     * through another processor, or under another fee rule), which the page names in a line of its own.
     */
    public record PayForm(List<PayLine> lines, boolean othersApart) implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        /** One payer's boxes, in page order. */
        public List<PayLine> linesOf(final String personId) {
            return lines.stream().filter(line -> line.personId().equals(personId)).toList();
        }
    }

    /**
     * The boxes the payment page asks for, for {@code memberIds} (the page's frozen payer list): every trip of
     * {@code trip}'s organization on which that person has an amount due, and {@code trip} itself always, each its
     * own box (owner decision 2026-12-09: a payer says exactly what each amount is for; nothing is ever spread
     * across trips). A due trip is left out when one charge cannot pay it together with {@code trip}
     * ({@link #paidTogether}); {@code othersApart} then says so.
     */
    public PayForm payForm(final Trip trip, final List<String> memberIds) {
        if (trip == null || memberIds == null) {
            return new PayForm(List.of(), false);
        }
        final TripPaymentConfig effective = orgs.effectivePaymentConfig(trip);
        final PaymentProcessorConfig config = resolveConfig(trip, effective);
        final Map<String, List<LedgerCommands.PayTrip>> byPerson = ledger().payTrips(memberIds, trip.getOrgId(),
                trip);
        final Map<String, Boolean> together = new HashMap<>();
        final List<PayLine> lines = new ArrayList<>();
        boolean othersApart = false;
        for (final Map.Entry<String, List<LedgerCommands.PayTrip>> entry : byPerson.entrySet()) {
            for (final LedgerCommands.PayTrip payTrip : entry.getValue()) {
                if (!payTrip.pageTrip() && !together.computeIfAbsent(payTrip.tripId(),
                        tripId -> paidTogether(trip, config, effective, tripId))) {
                    othersApart = true;
                    continue;
                }
                lines.add(new PayLine("L" + lines.size(), entry.getKey(), payTrip));
            }
        }
        return new PayForm(List.copyOf(lines), othersApart);
    }

    /**
     * Whether one charge for {@code trip} may also pay {@code otherTripId}: the same organization, a trip that takes
     * payments in the app through the SAME processor config, under the same fee rule. One processor order charges
     * one account under one fee rule, so a trip whose own Payment Settings choose otherwise is paid on its own page.
     */
    private boolean paidTogether(final Trip trip, final PaymentProcessorConfig config,
            final TripPaymentConfig effective, final String otherTripId) {
        final Trip other = (otherTripId == null || otherTripId.isBlank()) ? null
                : DAO.getInstance().getTrip(otherTripId, Cached.YES).orElse(null);
        if (other == null || config == null || trip.getOrgId() == null || !trip.getOrgId().equals(other.getOrgId())) {
            return false;
        }
        final TripPaymentConfig otherEffective = orgs.effectivePaymentConfig(other);
        final PaymentProcessorConfig otherConfig = resolveConfig(other, otherEffective);
        return otherConfig != null && otherConfig.getId().equals(config.getId())
                && otherEffective.getFeesPaidBy() == effective.getFeesPaidBy()
                && otherEffective.isBankFeeWaived() == effective.isBankFeeWaived();
    }

    /** The page's boxes as the per-trip amounts {@link #startTripsPayment} takes: trip &rarr; person &rarr; text. */
    private static Map<String, Map<String, Object>> byTrip(final PayForm form, final Map<String, Object> amounts) {
        final Map<String, Map<String, Object>> byTrip = new LinkedHashMap<>();
        if (form == null || amounts == null) {
            return byTrip;
        }
        for (final PayLine line : form.lines()) {
            final Object amount = amounts.get(line.key());
            if (amount != null) {
                byTrip.computeIfAbsent(line.trip().tripId(), tripId -> new LinkedHashMap<>())
                        .put(line.personId(), amount);
            }
        }
        return byTrip;
    }

    private LedgerCommands ledger() {
        return new LedgerCommands(callerSource);
    }

    /**
     * {@link #quote} for per-trip amounts (trip id &rarr; person id &rarr; text; the payments API's
     * {@code tripAmounts}): the fee is on the credits of all of them together, as one charge's is.
     */
    public Quote quoteTrips(final Trip trip, final Map<String, Map<String, Object>> tripAmounts,
            final Object rawDonation) {
        final Map<String, Object> flat = new LinkedHashMap<>();
        if (tripAmounts != null) {
            tripAmounts.forEach((tripId, amounts) -> flattenInto(flat, tripId, amounts));
        }
        return quote(trip, flat, rawDonation);
    }

    private static void flattenInto(final Map<String, Object> flat, final String tripId,
            final Map<String, Object> amounts) {
        if (amounts != null) {
            amounts.forEach((personId, amount) -> flat.put(tripId + "/" + personId, amount));
        }
    }

    /**
     * The live totals under the inputs -- recomputed server-side on every change (money math stays here). Only
     * the amounts' values are read, so the page's per-trip box keys ({@link PayLine#key}) quote as person ids did.
     */
    public Quote quote(final Trip trip, final Map<String, Object> rawAmounts, final Object rawDonation) {
        final TripPaymentConfig effective = orgs.effectivePaymentConfig(trip);
        final PaymentProcessorConfig config = resolveConfig(trip, effective);
        final Quote quote = new Quote();
        quote.payable = config != null;
        quote.payerPays = effective.getFeesPaidBy() == FeesPaidBy.PAYER;
        quote.creditCents = sumAmounts(rawAmounts);
        quote.donationCents = effective.isDonationOn() ? parseLenient(rawDonation) : 0L;
        final Fees fees = feesFor(config, quote.payerPays, quote.creditCents, quote.donationCents,
                PricedMethod.CARD);
        quote.creditFeeCents = fees.creditFeeCents();
        quote.donationFeeCents = fees.donationFeeCents();
        quote.totalCents = fees.totalCents();
        quote.processorLabel = (config == null) ? "" : displayNameOf(config);
        quote.processorLive = isLive(config);
        return quote;
    }

    // ------------------------------------------------------------------ start

    /**
     * Validates, persists the CREATED payment, audits the start, creates the processor order, and answers how
     * the payer completes it -- an approval URL to redirect to (PayPal, the fake checkout) or the inline
     * client secret the page's Payment Element / the apps' PaymentSheet confirm in place (Stripe) -- or null
     * with a growl. {@code pageUrl} is the payment page's own absolute URL; the processor return/cancel URLs
     * derive from it ({@code ?trip=..&payment=..}, which PayPal preserves and re-appends its token to).
     */
    public Start startPayment(final Trip trip, final Map<String, Object> rawAmounts,
            final Object rawDonation, final boolean sandbox, final String pageUrl) {
        final Map<String, Map<String, Object>> tripAmounts = new LinkedHashMap<>();
        if (trip != null && rawAmounts != null) {
            tripAmounts.put(trip.getId(), rawAmounts);
        }
        return startTripsPayment(trip, tripAmounts, rawDonation, sandbox, pageUrl);
    }

    /** {@link #startPayment} from the payment page's per-trip boxes ({@link #payForm}) and their amounts. */
    public Start startPayment(final Trip trip, final PayForm form, final Map<String, Object> amounts,
            final Object rawDonation, final boolean sandbox, final String pageUrl) {
        return startTripsPayment(trip, byTrip(form, amounts), rawDonation, sandbox, pageUrl);
    }

    /**
     * {@link #startPayment} for per-trip amounts (trip id &rarr; person id &rarr; dollar text): ONE charge, its
     * credits recorded on each trip's own books ({@code Payment.Allocation#tripId}; docs/payments.md, "Per-trip
     * amounts"). {@code trip} is the trip the payment is started from (its return page, config, mail and push);
     * every OTHER trip must be one {@link #payForm} offers that person now (an amount due, the same organization,
     * paid together) or the start is refused: nothing a client sends widens what may be paid.
     */
    public Start startTripsPayment(final Trip trip, final Map<String, Map<String, Object>> tripAmounts,
            final Object rawDonation, final boolean sandbox, final String pageUrl) {
        final TripsStart prepared = preparedTrips(trip, tripAmounts, rawDonation, sandbox);
        if (prepared == null) {
            return null;
        }
        final Payment payment = newPayment(trip, prepared.payer(), prepared.config(), prepared.effective(),
                prepared.allocations(), prepared.donation(), sandbox);
        return startPrepared(trip, payment, prepared.config(), prepared.payer(), pageUrl,
                trip.getTitle() + " - payment");
    }

    /** What a trip payment starts from, once every check passed. */
    private record TripsStart(Person payer, TripPaymentConfig effective, PaymentProcessorConfig config,
            List<Payment.Allocation> allocations, long donation) {
    }

    /** The checks of a trip payment's start, in order; null with a growl at the first that fails. */
    private TripsStart preparedTrips(final Trip trip, final Map<String, Map<String, Object>> tripAmounts,
            final Object rawDonation, final boolean sandbox) {
        final Person payer = currentPerson();
        if (payer == null || trip == null) {
            return failNull(Text.get("feedback.shared.notSignedIn"),
                    Text.get("feedback.paymentCommands.signInToPay"));
        }
        final TripPaymentConfig effective = orgs.effectivePaymentConfig(trip);
        final PaymentProcessorConfig config = resolveConfig(trip, effective);
        if (config == null) {
            return failNull(Text.get("feedback.paymentCommands.notConfigured"),
                    Text.forKind(trip.getKind(), "feedback.paymentCommands.tripTakesNoPayments"));
        }
        if (sandbox && !isSandboxAllowed(trip)) {
            return failNull(Text.get("feedback.shared.notAllowed"),
                    Text.forKind(trip.getKind(), "feedback.paymentCommands.sandboxNeedsPrivilege"));
        }
        final List<Payment.Allocation> allocations = parseTripAllocations(payer, trip, config, effective,
                tripAmounts);
        if (allocations == null) {
            return null;    // parseTripAllocations already growled
        }
        final long donation = effective.isDonationOn() ? parseStrict(rawDonation) : 0L;
        if (donation < 0) {
            return failNull(Text.get("feedback.paymentCommands.badAmount"),
                    Text.get("feedback.paymentCommands.badDonationAmount"));
        }
        final long credits = allocations.stream().mapToLong(Payment.Allocation::getAmountCents).sum();
        if (credits <= 0 && donation <= 0) {
            return failNull(Text.get("feedback.paymentCommands.nothingToPay"),
                    Text.forKind(trip.getKind(), "feedback.paymentCommands.enterAnAmount"));
        }
        return new TripsStart(payer, effective, config, allocations, donation);
    }

    /** A payment's fee shares and the total to charge. */
    record Fees(long creditFeeCents, long donationFeeCents, long totalCents) {
    }

    /**
     * The ONE computation of a payment's fees and total: the live quote, the stored payment, a method re-price
     * and the checkout quote all read it, so the figure a payer agrees to is the figure the capture's
     * gross check expects. {@code method} prices a method with a price of its own (a US bank debit, a pay-later
     * method) at its rate under the config, and every other at the config's card rate ({@link PricedMethod}). A null
     * config (the trip takes no payments) carries no fee.
     */
    static Fees feesFor(final PaymentProcessorConfig config, final boolean payerPays, final long creditCents,
            final long donationCents, final PricedMethod method) {
        if (config == null) {
            return new Fees(0L, 0L, MoneyMath.totalChargedCents(creditCents, 0L, donationCents, payerPays));
        }
        final long creditFee = method.creditFeeCents(config, creditCents);
        final long donationFee = method.donationFeeCents(config, donationCents);
        return new Fees(creditFee, donationFee,
                MoneyMath.totalChargedCents(creditCents, creditFee, donationCents, payerPays));
    }

    /**
     * A CREATED payment for these credits and donation, its fees per the effective config ({@link #feesFor}),
     * for the payment page and priced checkout alike.
     */
    Payment newPayment(final Trip trip, final Person payer, final PaymentProcessorConfig config,
            final TripPaymentConfig effective, final List<Payment.Allocation> allocations, final long donation,
            final boolean sandbox) {
        final Payment payment = newOrgPayment(trip.getOrgId(), trip.getId(), payer, config, effective.getFeesPaidBy(),
                allocations, donation, sandbox);
        // Fixed with who covers fees: a bank debit picked later is priced by it (Payment.isPayerPaysFeeFor).
        payment.setBankFeeCovered(effective.isBankFeeWaived() ? Boolean.TRUE : null);
        return payment;
    }

    /**
     * {@link #newPayment} for an organization, with or without a trip: the one builder of a CREATED processor
     * payment. A trip's payment names its trip and takes its organization; a store order's
     * (docs/store.md) names the organization alone ({@code tripId} null), which is what every later step reads
     * to know there are no trip books to write to. The caller sets what rides the payment ({@code checkout},
     * {@code order}) afterwards, through the setters.
     *
     * <p>{@code feesPaidBy} is the caller's to decide. The store always passes {@code ORGANIZATION} and no
     * donation (a buyer is charged the price they were shown, never a processing fee on top,
     * which several states' surcharge laws and California's SB 478 forbid), so its charged total is the order's
     * total exactly and the capture's gross check compares against what the buyer agreed to.
     */
    Payment newOrgPayment(final String orgId, final String tripId, final Person payer,
            final PaymentProcessorConfig config, final FeesPaidBy feesPaidBy,
            final List<Payment.Allocation> allocations, final long donation, final boolean sandbox) {
        final long credits = allocations.stream().mapToLong(Payment.Allocation::getAmountCents).sum();
        final Fees fees = feesFor(config, feesPaidBy == FeesPaidBy.PAYER, credits, donation, PricedMethod.CARD);
        return Payment.builder()
                .tripId(tripId)
                .orgId(orgId)
                .payerId(payer.getId())
                .processorConfigId(config.getId().getValue())
                .processorType(config.getType())
                .allocations(allocations)
                .donationCents(donation)
                .feesPaidBy(feesPaidBy)
                // Stored whoever pays it: the receipt and the mailer report the fee in the organization-pays case
                // too, and totalChargedCents (below) is what takes payerPays into account.
                .creditFeeCents(fees.creditFeeCents())
                .donationFeeCents(fees.donationFeeCents())
                .totalChargedCents(fees.totalCents())
                .sandbox(sandbox)
                .createdAt(LocalDateTime.now())
                .build();
    }

    /**
     * Persists a built CREATED payment, audits the start, creates the processor order and answers how the payer
     * completes it (the second half of {@link #startPayment}, shared with priced checkout, whose payment carries
     * its pending party).
     */
    Start startPrepared(final Trip trip, final Payment payment, final PaymentProcessorConfig config,
            final Person payer, final String pageUrl, final String orderDescription) {
        return startPrepared(payment, config, payer,
                pageUrl + "?trip=" + trip.getId() + "&payment=" + payment.getPaymentId(), orderDescription);
    }

    /**
     * {@link #startPrepared(Trip, Payment, PaymentProcessorConfig, Person, String, String)} on the address the
     * processor returns to, already built: {@code returnBase} is the completing page with everything it needs to
     * find the payment again ({@code ...?trip=..&payment=..} for a trip's pages, {@code ...?org=..&payment=..}
     * for the store's checkout, which has no trip). The cancel address is that plus {@code &cancelled=true}, and
     * a redirect processor appends its token to either.
     */
    Start startPrepared(final Payment payment, final PaymentProcessorConfig config, final Person payer,
            final String returnBase, final String orderDescription) {
        final Caller current = caller();
        // Fixed now, never re-derived: a payment still settling when the organization goes live (or back) must
        // keep talking to the key set it was made with (KeySet).
        payment.setTestKeys(KeySet.forStart(payment.isSandbox(), config).isTest());
        if (PricedMethod.appliesTo(config.getType())) {
            // Fixed now too: what the processor is told to offer is what the capture judges, however the
            // config's list changes while a debit settles.
            payment.setAllowedMethodTypes(PricedMethod.allowedTypes());
        }
        try {
            DAO.getInstance().createPayment(payment);
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to persist payment for {}", payer.getId(), ex);
            return failNull(Text.get("feedback.paymentCommands.unableToStart"),
                    Text.get("feedback.paymentCommands.notStartedNothingCharged"));
        }
        audit.payment(payment, true, sandboxTag(payment) + "Payment started by "
                + payer.getEmail() + ": " + MoneyMath.formatCents(payment.getTotalChargedCents())
                + " to " + targetOf(payment) + " (" + payment.getAllocations().size() + " traveler(s), donation "
                + MoneyMath.formatCents(payment.getDonationCents()) + ", via " + config.getDisplayLabel()
                + (payment.hasCheckout() ? ", registration checkout" : "") + ")",
                current.auditActor());
        try {
            final PaymentProcessor processor = processorOf(config, payment);
            final PaymentProcessor.CreatedOrder order = processor.createOrder(payment, orderDescription,
                    returnBase, returnBase + "&cancelled=true");
            payment.setOrderRef(order.orderRef());
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
            return Start.of(payment, order, orgNameOf(payment), payer.getEmail(), config);
        } catch (final PaymentProcessor.ProcessorException ex) {
            return startFailed(payment, current, ex.getMessage(),
                    Text.get("feedback.paymentCommands.startFailedNothingCharged", ex.getMessage()));
        } catch (final RuntimeException | IOException ex) {
            log.error("Order creation failed for payment {}", payment.getPaymentId(), ex);
            return startFailed(payment, current, "The payment processor could not be reached.",
                    Text.get("feedback.paymentCommands.processorUnreachableNothingCharged"));
        }
    }

    // ------------------------------------------------------------------ complete / cancel

    /** The return-URL callback (and the reconciliation retry): capture, verify, record, mail. */
    public Completion completePayment(final String paymentId, final String token) {
        final Caller current = caller();
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || !mayComplete(current, payment)) {
            return PaymentResults.describe(Completion.of("notfound", Text.get("api.payments.unknownPayment")),
                    null, null);
        }
        return described(complete(payment, token, current, Door.PAYER), paymentId);
    }

    /**
     * The payer's words and timeline for an outcome of the payer's own door, from the payment as it is stored NOW
     * (a completion may have moved it, or adopted another writer's row).
     */
    private Completion described(final Completion outcome, final String paymentId) {
        final Payment stored = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (stored == null) {
            return PaymentResults.describe(outcome, null, null);
        }
        return PaymentResults.describe(outcome, stored, factsOf(stored)).contactAt(orgContactEmailOf(stored))
                .paidWith(stored.getPaidBy());
    }

    /**
     * Where the payer asks about this payment or a refund: its organization's own contact address, or null when
     * it has none (the apps then name the organization only; Apple and Google do not handle these refunds).
     */
    private static String orgContactEmailOf(final Payment payment) {
        final String orgId = payment.getOrgId();
        return orgId == null || orgId.isBlank() ? null
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                        .map(Organization::getContactEmail).filter(email -> !email.isBlank()).orElse(null);
    }

    private PaymentResults.Facts factsOf(final Payment payment) {
        final Trip trip = tripOf(payment);
        final List<String> titles = new ArrayList<>();
        if (trip != null && trip.getTitle() != null) {
            titles.add(trip.getTitle());
        }
        for (final Payment.Allocation allocation : payment.getAllocations()) {
            final String other = allocation.getTripId();
            if (other != null && !other.equals(payment.getTripId())) {
                final String title = PaymentMailer.tripTitleOf(other);
                if (title != null && !title.isBlank() && !titles.contains(title)) {
                    titles.add(title);
                }
            }
        }
        return new PaymentResults.Facts(orgNameOf(payment), processorDisplayNameOf(payment), titles,
                mailExpected(payment, trip), ReminderClock.zone(new ConfigCommands()));
    }

    /**
     * Whether the payment's own mail (the confirmation when it is recorded, the failure notice when the bank
     * returns it) will really go out, so a page never promises an email nobody sends: never for a sandbox payment,
     * and otherwise exactly when {@link PaymentMailer#willSend} says so for the send that runs ({@link #mailOf}),
     * the test the mailer's own send uses (a second copy of its conditions drifted: it once asked for a sendable
     * From where the mailer asks for a From).
     */
    boolean mailExpected(final Payment payment, final Trip trip) {
        if (payment.isSandbox() || payment.hasOrder() || trip == null) {
            return false;
        }
        return mailerSource.get().willSend(payment, orgs.effectivePaymentConfig(trip), mailOf(payment));
    }

    /**
     * The mail a payment's result speaks of: the failure notice once it failed (the webhook's
     * {@link #failFromWebhook} sends it), else the confirmation its recording sends, which for a registration
     * checkout is the checkout confirmation (no confirmation template needed, unlike the plain one).
     */
    static PaymentMailer.Mail mailOf(final Payment payment) {
        if (payment.getStatus() == Payment.Status.FAILED) {
            return PaymentMailer.Mail.PAYMENT_FAILED;
        }
        return payment.hasCheckout() ? PaymentMailer.Mail.CHECKOUT_CONFIRMATION : PaymentMailer.Mail.CONFIRMATION;
    }

    /**
     * The cancel URL's callback (the processor's Cancel, "Change amounts"): cancels the payment and says so, or,
     * when it could not be canceled (a bank debit already settling, the processor unreachable, or the money
     * already in), answers where the payment REALLY stands. It used to say "canceled, nothing charged" whatever
     * the cancel did.
     */
    public Completion returnFromCancel(final String paymentId) {
        final Caller current = caller();
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || !mayComplete(current, payment)) {
            return completePayment(paymentId, null);
        }
        if (payment.getStatus() != Payment.Status.CREATED) {
            // Already finished, given up or held: its stored state is the answer (no processor write).
            return described(complete(payment, null, current, Door.PAYER), paymentId);
        }
        return switch (releaseAtProcessor(payment)) {
            case OPEN -> markCanceled(payment, current, "Payment canceled by the payer")
                    ? described(Completion.of("cancelled",
                            Text.get("feedback.paymentCommands.canceledNothingCharged")), paymentId)
                    : refusedCancel(paymentId, Text.get("feedback.paymentCommands.cancelUnreachable"));
            // The processor has the money: finishing it is a read-and-record, as the cancel of giveUp does. A
            // capture that cannot confirm it yet leaves the row CREATED, so the paid note is the reason then too.
            case PAID -> refusedCancel(paymentId, paidInsteadNote(complete(payment, null, current, Door.PAYER)));
            case SETTLING -> {
                // The processor itself says the debit is in flight: that is the state, noted like any door's.
                noteWaiting(payment, Payment.WaitingOn.SETTLING, null);
                yield described(Completion.of("pending", Text.get("feedback.paymentCommands.settling"))
                        .as(PaymentResults.SETTLING).withReference(payment), paymentId)
                        .cancelRefused(Text.get("feedback.paymentCommands.alreadySettling"));
            }
            // Not confirmed either way: never capture here. A PayPal capture is a WRITE, and the payer asked to
            // cancel; the stored state stands until the processor can be asked again.
            case UNKNOWN -> refusedCancel(paymentId, Text.get("feedback.paymentCommands.cancelUnreachable"));
        };
    }

    /**
     * A cancel that did not happen, told on the result page itself (not a growl): the payment's stored state, with
     * the reason it was not canceled. Never captures. {@code reasonIfOpen} is the reason while the row is still
     * CREATED (the processor unreachable). A row that moved on while the cancel was asked (this visit's own
     * read-and-record, or the processor's success webhook winning the race with the cancel's conditional put) is
     * told what happened instead: "could not be reached, try again" would invite a cancel that can no longer
     * happen. A row another door gave up meanwhile is simply canceled, with nothing refused.
     */
    private Completion refusedCancel(final String paymentId, final String reasonIfOpen) {
        final Payment stored = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (stored == null) {
            return described(Completion.of("notfound", null), paymentId).cancelRefused(reasonIfOpen);
        }
        if (stored.getStatus() == Payment.Status.CREATED) {
            return described(waitingOutcome(stored), paymentId).cancelRefused(reasonIfOpen);
        }
        final Completion outcome = complete(stored, null, caller(), Door.PAYER);
        final boolean givenUp = stored.getStatus() == Payment.Status.CANCELLED
                || stored.getStatus() == Payment.Status.FAILED;
        final String reason = givenUp ? null : paidInsteadNote(outcome);
        return described(outcome, paymentId).cancelRefused(reason);
    }

    /**
     * A CREATED payment's stored waiting state as an outcome, without asking the processor: what the payment page
     * shows when it must not capture (a cancel that could not be confirmed).
     */
    private static Completion waitingOutcome(final Payment payment) {
        final Payment.WaitingOn waiting = payment.getWaitingOn();
        if (waiting == Payment.WaitingOn.SETTLING) {
            return Completion.of("pending", Text.get("feedback.paymentCommands.settling"))
                    .as(PaymentResults.SETTLING).withReference(payment);
        }
        if (waiting == Payment.WaitingOn.VERIFY_BANK) {
            // The verification link is read fresh from the processor on a normal visit; "Check status" gets it.
            return Completion.of("pending", Text.get("feedback.paymentCommands.verifyBank"))
                    .as(PaymentResults.VERIFY_BANK).withReference(payment);
        }
        return Completion.of("pending", Text.get("feedback.paymentCommands.notCompletedYet")).withReference(payment);
    }

    /**
     * A payment's chip and timeline for STAFF (the payment lookup, {@link PaymentLookup}), read from its stored state
     * alone: unlike every payer door it never asks the processor and never changes the payment, so looking a payment
     * up cannot capture, record or cancel it. A held payment reads the administrator's wording of its hold.
     */
    Completion staffOutcome(final Payment payment) {
        final Completion outcome = switch (payment.getStatus()) {
            case RECORDED -> Completion.of(payment.isSandbox() ? "sandbox" : "recorded", null).recordedEarlier();
            case CAPTURED -> isHeld(payment) ? heldOutcome(payment, Door.ADMIN)
                    : Completion.of("pending", Text.get("feedback.paymentCommands.notCompletedYet"));
            case CANCELLED -> Completion.of("cancelled", Text.get("feedback.paymentCommands.canceledNothingCharged"));
            case FAILED -> Completion.of("failed", Text.get("feedback.paymentCommands.failedNothingCharged"));
            case CREATED -> waitingOutcome(payment);
        };
        return PaymentResults.describe(outcome, payment, factsOf(payment)).paidWith(payment.getPaidBy());
    }

    /**
     * "Try again" from a result: gives up the payment if it is still open at the processor, quietly (no growl;
     * a payment that cannot be given up is simply left as it is), so an intent left waiting cannot be confirmed
     * later and charge twice. True when it was canceled.
     */
    public boolean startOver(final String paymentId) {
        final Caller current = caller();
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != Payment.Status.CREATED || !mayComplete(current, payment)) {
            return false;
        }
        return releaseAtProcessor(payment) == PaymentProcessor.OrderState.OPEN
                && markCanceled(payment, current, "Payment canceled by the payer, who started again");
    }

    /**
     * Who may ACT on a payment (finish it from a return page, cancel it, re-price it for a method, see whom it
     * registers): its payer, a site admin, and for a registration checkout the trip's registration admins too
     * (an admin paying on a family's behalf comes back to their own page). The one spelling of the rule: the
     * re-price had its own copy without the registration admin, and charged a family the card total for a
     * bank debit.
     */
    boolean mayComplete(final Caller current, final Payment payment) {
        if (current.isSiteAdmin()) {
            return true;
        }
        if (current.isAuthenticated() && payment.getPayerId() != null
                && payment.getPayerId().equals(current.personId())) {
            return true;
        }
        return payment.hasCheckout() && current.has(PrivilegeCommands.REGISTRATION_ADMIN, payment.getTripId());
    }

    /**
     * Records a payment taken OUTSIDE any processor (docs/checkout.md): a check, cash or a comp an admin entered,
     * or a party whose total is $0. The payment arrives built and already CAPTURED (its capture id is the
     * method's label, its gross what was received) and runs the one completion path, so it records, registers
     * and mails exactly like a processor payment. Callers authorize (CheckoutCommands).
     */
    Completion recordOffline(final Payment payment) {
        final Caller current = caller();
        try {
            DAO.getInstance().createPayment(payment);
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to persist offline payment {}", payment.getPaymentId(), ex);
            return Completion.of("failed", Text.get("feedback.paymentCommands.registrationNotSaved"));
        }
        audit.payment(payment, true, sandboxTag(payment) + "Offline payment entered: "
                + MoneyMath.formatCents(payment.getCapturedGrossCents()) + " (" + payment.getCaptureId() + ") to "
                + targetOf(payment), current.auditActor());
        return complete(payment, null, current, Door.PAYER).withOffline(payment);
    }

    /**
     * {@link #recordOffline} for a payment with NO processor step at all (a store order whose total is $0),
     * answered as the {@link Start} its caller's contract returns: the payment is recorded here and now, and the
     * start says so ({@code Start.isAlreadyComplete}). Null when the payment could not even be stored, the one
     * way {@code recordOffline} answers {@code failed}; any later trouble leaves a CAPTURED payment the return
     * page's completion door and the reconciliation list finish, so the start is still answered.
     */
    Start recordFree(final Payment payment, final Person payer) {
        final Completion completion = recordOffline(payment);
        return "failed".equals(completion.getStatus()) ? null
                : Start.completed(payment, orgNameOf(payment), payer.getEmail());
    }

    /** Who is finishing a payment: decides what a held payment, or one already given up here, may do. */
    private enum Door {
        /** The payer's return page or REST completion (and an offline entry): never records a held payment. */
        PAYER,
        /** The processor's webhook: also notices money arriving for a payment that was given up here. */
        WEBHOOK,
        /** A site administrator's Finish: the one door that records a held payment. */
        ADMIN
    }

    private Completion complete(final Payment payment, final String token, final Caller current, final Door door) {
        switch (payment.getStatus()) {
            case RECORDED -> {
                if (owesFinalize(payment)) {
                    // Recorded by a build that predates checkout (a rolling deploy): the money is in, the
                    // registrations are owed. Finalizing is idempotent, so this only ever completes the job.
                    // The same for a store order whose row was never stamped as written.
                    return finalizeRecorded(payment, current);
                }
                return recordedOutcome(payment, Text.get("feedback.paymentCommands.alreadyRecorded"))
                        .recordedEarlier();
            }
            case CANCELLED, FAILED -> {
                return (door == Door.WEBHOOK) ? paidAfterGivenUp(payment, current) : givenUpOutcome(payment);
            }
            case CREATED -> {
                final Completion captured = captureNow(payment, token, current, door);
                if (captured != null) {
                    return captured;
                }
            }
            case CAPTURED -> {
                // Crash recovery: money moved, the ledger write is owed -- unless the payment is HELD, which
                // only an administrator's Finish releases. Until 2026-11 nothing remembered the hold, so the
                // webhook (or a reload of the return page) recorded a mismatched payment at the expected amount.
                if (door != Door.ADMIN && isHeld(payment)) {
                    return heldOutcome(payment, door);
                }
            }
            default -> {
            }
        }
        return recordNow(payment, current);
    }

    /** Whether a RECORDED payment still owes what rides on it: a checkout's party, or a store's order. */
    private static boolean owesFinalize(final Payment payment) {
        if (payment.isSandbox()) {
            return false;
        }
        return (payment.hasCheckout() && payment.getCheckout().getFinalizedAt() == null)
                || (payment.hasOrder() && payment.getOrder().getFinalizedAt() == null);
    }

    private static Completion givenUpOutcome(final Payment payment) {
        return payment.getStatus() == Payment.Status.CANCELLED
                ? Completion.of("cancelled", Text.get("feedback.paymentCommands.canceledNothingCharged"))
                : Completion.of("failed", Text.get("feedback.paymentCommands.failedNothingCharged"));
    }

    /**
     * Whether a CAPTURED payment waits for an administrator. Rows captured before the reason was stored
     * (2026-11) are told by their amounts; an offline payment's gross is whatever was received, by design.
     */
    private static boolean isHeld(final Payment payment) {
        if (payment.getHeldReason() != null) {
            return true;
        }
        return payment.getProcessorType() != ProcessorType.OFFLINE
                && payment.getCapturedGrossCents() != payment.getTotalChargedCents();
    }

    /** Why the reconciliation page's row is held, for its Status column; "" when it is not. */
    public String holdOf(final Payment payment) {
        if (payment == null || payment.getStatus() != Payment.Status.CAPTURED || !isHeld(payment)) {
            return "";
        }
        return payment.getHeldReason() != null ? payment.getHeldReason() : mismatchReason(payment);
    }

    private static String mismatchReason(final Payment payment) {
        return "the processor captured " + MoneyMath.formatCents(payment.getCapturedGrossCents())
                + ", not the expected " + MoneyMath.formatCents(payment.getTotalChargedCents());
    }

    private Completion heldOutcome(final Payment payment, final Door door) {
        return heldOutcome(payment, door, "feedback.paymentCommands.heldForReview");
    }

    /**
     * What a held payment tells each door, the ONE place that decides it: an administrator reads the hold itself,
     * the payer the sentence {@code payerKey} names (why it waits for review, never the amounts compared).
     */
    private Completion heldOutcome(final Payment payment, final Door door, final String payerKey) {
        if (door == Door.ADMIN) {
            return Completion.of("mismatch", Text.get("feedback.paymentCommands.heldForAdmin", holdOf(payment)));
        }
        return Completion.of("mismatch", Text.get(payerKey));
    }

    /**
     * The webhook says a payment that was given up here (CANCELLED or FAILED) has been PAID: the payer's saved
     * form completed it after a cancel, or a debit cleared that was abandoned while it settled. The money is
     * real, so the row comes back as CAPTURED and HELD (the reconciliation list shows it; an administrator
     * finishes or refunds it) instead of answering "cancelled" and letting the processor stop redelivering.
     * Reached only from the webhook door, whose processors' capture is a read.
     */
    private Completion paidAfterGivenUp(final Payment payment, final Caller current) {
        final Payment.Status was = payment.getStatus();
        final PaymentProcessor.CaptureResult result = readCapture(payment);
        if (result == null || result.status() == PaymentProcessor.CaptureResult.Status.PENDING) {
            // Not a "no": the processor could not be asked, or has not settled. "pending" is the one answer
            // the webhook turns into a redelivery; "canceled" here would be a 200 and the event's last word.
            return Completion.of("pending", Text.get("feedback.paymentCommands.notConfirmedYet"));
        }
        if (result.status() != PaymentProcessor.CaptureResult.Status.COMPLETED
                && result.status() != PaymentProcessor.CaptureResult.Status.ALREADY_CAPTURED) {
            return givenUpOutcome(payment);
        }
        applyCapture(payment, result);
        payment.setHeldReason("paid at the processor after the payment "
                + (was == Payment.Status.CANCELLED ? "was canceled" : "failed") + " here");
        payment.setStatus(Payment.Status.CAPTURED);
        try {
            DAO.getInstance().transitionPayment(payment, was);
        } catch (final ConditionalCheckFailedException ex) {
            return adoptWinner(payment, null, current, Door.WEBHOOK);
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to bring paid payment {} back from {}", payment.getPaymentId(), was, ex);
            return Completion.of("pending", Text.get("feedback.paymentCommands.notUpdated"));
        }
        audit.payment(payment, false, sandboxTag(payment) + "The processor reports "
                + MoneyMath.formatCents(result.grossCents()) + " PAID (capture id " + result.captureId()
                + ") for a payment that was " + was + " here; held as CAPTURED for an administrator to finish "
                + "or refund", current.auditActor());
        return heldOutcome(payment, Door.WEBHOOK);
    }

    /** The processor's answer about the payment's order, or null when the processor cannot be built or asked. */
    private PaymentProcessor.CaptureResult readCapture(final Payment payment) {
        if (payment.getOrderRef() == null) {
            return null;
        }
        try {
            return processorOf(configOf(payment), payment).capture(payment.getOrderRef(),
                    payment.getFeesPaidBy() == FeesPaidBy.PAYER);
        } catch (final RuntimeException ex) {
            log.warn("The processor could not be asked about payment {}: {}", payment.getPaymentId(),
                    ex.getMessage());
            return null;
        }
    }

    /** The processor for {@code payment}, on the key set it started with ({@code KeySet.of(payment, config)}). */
    private PaymentProcessor processorOf(final PaymentProcessorConfig config, final Payment payment) {
        return processors.apply(config, KeySet.of(payment, config).isTest());
    }

    private static void applyCapture(final Payment payment, final PaymentProcessor.CaptureResult result) {
        payment.setCaptureId(result.captureId());
        payment.setCapturedGrossCents(result.grossCents());
        payment.setActualFeeCents(result.actualFeeCents().isPresent()
                ? result.actualFeeCents().getAsLong() : null);
        payment.setCapturedAt(LocalDateTime.now());
        if (result.paidBy() != null) {
            // What paid, for the receipt; a processor that does not say leaves an earlier read's facts alone.
            payment.setPaidBy(result.paidBy());
        }
    }

    /** Runs the capture; null means "captured, continue to recording", anything else is the outcome. */
    private Completion captureNow(final Payment payment, final String token, final Caller current,
            final Door door) {
        final PaymentProcessorConfig config = configOf(payment);
        final PaymentProcessor processor;
        try {
            processor = processorOf(config, payment);
        } catch (final PaymentProcessor.ProcessorException ex) {
            return Completion.of("failed", ex.getMessage());
        }
        final String orderRef = (payment.getOrderRef() != null) ? payment.getOrderRef() : token;
        final PaymentProcessor.CaptureResult result = processor.capture(orderRef,
                payment.getFeesPaidBy() == FeesPaidBy.PAYER);
        switch (result.status()) {
            case COMPLETED, ALREADY_CAPTURED -> { }
            case PENDING -> {
                return pendingOutcome(payment, result, config, current);
            }
            default -> {
                markFailed(payment, current, "capture failed at the processor");
                return Completion.of("failed", Text.get("feedback.paymentCommands.notCompletedNotCharged"));
            }
        }
        final boolean mismatch = result.grossCents() != payment.getTotalChargedCents();
        final String wrongMethod = mismatch ? null : CaptureMethods.wrongMethodReason(payment, result, config);
        if (!mismatch && wrongMethod == null && door != Door.ADMIN
                && CaptureMethods.awaitsFee(payment, result, config)) {
            // It would be recorded, but the credit follows the processor's fee, which is not posted yet, and nothing
            // moved here: the payer reads that the payment was received and goes on the balance in a moment, and the
            // webhook's 503 has Stripe ask again once the fee is posted (charge.updated, or this event redelivered).
            // A hold needs no fee, so it is never kept waiting for one. Noted as CHECKING, as the Link wait was, so
            // the payment is listed under "Payments in progress" (and the payer does not pay the balance again) if
            // the fee is late; CHECKING rather than a value of its own so a rollback still reads the row.
            noteWaiting(payment, Payment.WaitingOn.CHECKING, null);
            return Completion.of("pending", Text.get("feedback.paymentCommands.awaitingFee"))
                    .as(PaymentResults.RECORDING).withReference(payment);
        }
        applyCapture(payment, result);
        if (mismatch) {
            // Stored WITH the capture, in the same put: the hold has to outlive this request.
            payment.setHeldReason(mismatchReason(payment));
        } else if (wrongMethod != null) {
            payment.setHeldReason(wrongMethod);
        } else {
            payment.setPaidBy(CaptureMethods.throughLink(payment, config));
            // In the same put as the capture, so every door (and a re-record) writes the same rows.
            final long shortfall = CaptureMethods.shortfallCents(payment, result, config);
            payment.setFeeShortfallCents(shortfall > 0L ? shortfall : null);
        }
        payment.setStatus(Payment.Status.CAPTURED);
        try {
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        } catch (final ConditionalCheckFailedException ex) {
            return adoptWinner(payment, token, current, door);
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to persist capture for payment {}", payment.getPaymentId(), ex);
        }
        if (mismatch) {
            audit.payment(payment, false, sandboxTag(payment)
                    + "Captured amount " + MoneyMath.formatCents(result.grossCents())
                    + " does not match the expected " + MoneyMath.formatCents(payment.getTotalChargedCents())
                    + "; NOT recorded (held for an administrator)", current.auditActor());
            return heldOutcome(payment, door);
        }
        if (wrongMethod != null) {
            audit.payment(payment, false, sandboxTag(payment) + "Captured, but " + wrongMethod
                    + "; NOT recorded (held for an administrator)", current.auditActor());
            return heldOutcome(payment, door, CaptureMethods.heldMethodKey());
        }
        return null;
    }

    /**
     * A capture that took no money yet, told apart (docs/payments.md, "After a payment attempt"): a bank debit
     * settling, a bank account the payer must verify, a step left unfinished, a method declined after the
     * return, or a processor that could not be asked. The waiting kinds are stored on the row the first time a
     * door sees them ({@link #noteWaiting}), which is what lists the payment under "Payments in progress"; the
     * others store nothing, since the payer starts again.
     */
    private Completion pendingOutcome(final Payment payment, final PaymentProcessor.CaptureResult result,
            final PaymentProcessorConfig config, final Caller current) {
        if (result.isSettling()) {
            // A bank debit in flight: nothing more from the payer; the webhook (or an admin's Finish) records it
            // when it clears. The reference lets the page name it.
            if (noteWaiting(payment, Payment.WaitingOn.SETTLING, null)) {
                audit.payment(payment, true, sandboxTag(payment) + "Payment accepted and processing at "
                        + displayNameOf(config) + " (reference " + result.captureId() + ")", current.auditActor());
            }
            return Completion.of("pending", Text.get("feedback.paymentCommands.settling"))
                    .as(PaymentResults.SETTLING).withReference(payment);
        }
        final PaymentProcessor.NextStep next = result.next();
        if (next == null) {
            // The processor could not be asked (or a redirect kind has not captured yet). A payment already seen
            // waiting keeps what it waits on; one never seen before is listed as "checking" from now on.
            noteWaiting(payment, Payment.WaitingOn.CHECKING, null);
            return Completion.of("pending", Text.get("feedback.paymentCommands.notCompletedYet"))
                    .withReference(payment);
        }
        return switch (next.kind()) {
            case VERIFY_BANK -> {
                if (noteWaiting(payment, Payment.WaitingOn.VERIFY_BANK, next.depositsBy())) {
                    audit.payment(payment, true, sandboxTag(payment) + "Waiting for the payer to verify the bank "
                            + "account with " + displayNameOf(config) + "'s deposits"
                            + (next.depositsBy() == null ? "" : " (expected by " + next.depositsBy() + ")"),
                            current.auditActor());
                    BankVerifyMail.schedule(payment);
                }
                yield Completion.of("pending", Text.get("feedback.paymentCommands.verifyBank"))
                        .as(PaymentResults.VERIFY_BANK).withNext(next).withReference(payment);
            }
            // Nothing is in progress any more (the processor says so), so the payment leaves "Payments in
            // progress": whatever a door noted it waiting on before is cleared.
            case DECLINED -> {
                noteWaiting(payment, null, null);
                yield Completion.of("pending", Text.get("feedback.paymentCommands.declinedNotCharged"))
                        .as(PaymentResults.DECLINED).withNext(next).withReference(payment);
            }
            case UNFINISHED -> {
                noteWaiting(payment, null, null);
                yield Completion.of("pending", Text.get("feedback.paymentCommands.notFinished"))
                        .as(PaymentResults.UNFINISHED).withReference(payment);
            }
        };
    }

    /**
     * Stores what a CREATED payment waits on, once per value: true when this call changed it. CHECKING never
     * replaces a waiting state already seen (a processor that could not be asked says nothing new); null clears
     * it (the processor says nothing is in progress: a decline, a step left unfinished). Optimistic,
     * like the refund total: a row someone else changed meanwhile is left as they wrote it, since every door
     * reads the processor again anyway.
     */
    private boolean noteWaiting(final Payment payment, final Payment.WaitingOn waitingOn,
            final LocalDate depositsBy) {
        final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(payment.getPaymentId()).orElse(null);
        if (stored == null || stored.payment().getStatus() != Payment.Status.CREATED) {
            return false;
        }
        final Payment row = stored.payment();
        final boolean keep = waitingOn == Payment.WaitingOn.CHECKING && row.getWaitingOn() != null;
        if (keep || (row.getWaitingOn() == waitingOn && Objects.equals(row.getDepositsBy(), depositsBy))) {
            return false;
        }
        if (row.getWaitingOn() != waitingOn) {
            row.setWaitingSince(waitingOn == null ? null : LocalDateTime.now());
        }
        row.setWaitingOn(waitingOn);
        row.setDepositsBy(depositsBy);
        try {
            DAO.getInstance().replacePaymentIfUnchanged(row, stored.content());
        } catch (final ConditionalCheckFailedException ex) {
            log.info("Payment {} changed while noting it waits on {}", payment.getPaymentId(), waitingOn);
            return false;
        } catch (final RuntimeException | IOException ex) {
            log.warn("Unable to note that payment {} waits on {}", payment.getPaymentId(), waitingOn, ex);
            return false;
        }
        payment.setWaitingOn(waitingOn);
        payment.setWaitingSince(row.getWaitingSince());
        payment.setDepositsBy(depositsBy);
        return true;
    }

    private Completion recordNow(final Payment payment, final Caller current) {
        final Trip trip = tripOf(payment);
        final String orgName = orgNameOf(payment);
        final PaymentProcessorConfig config = configOf(payment);
        final String processorName = processorNameOf(payment, config);
        final PaymentRecorder.Result result;
        try {
            result = recorder.record(payment, orgName, processorName);
            if (payment.hasCheckout()) {
                // The party's registrations and Bills, in the SAME guarded step as the ledger write: a failure
                // leaves the row CAPTURED for the reconciliation Finish, which re-runs both idempotently. Before
                // the RECORDED transition, so that put also stores what finalize stamped on the party.
                checkoutSource.get().finalizeParty(payment, trip);
            }
            if (payment.hasOrder()) {
                // A store order, in that same guarded step and for the same reasons: the order row (created only
                // if absent), its Bill and the inventory commit, each idempotent, so the return page, the webhook
                // and Finish may all run it. It throws when a write fails, which leaves the payment CAPTURED for
                // Finish; it stamps the pending order as written, and the RECORDED put below stores that stamp.
                storeSource.get().finalizeOrderAs(payment, current.auditActor());
            }
        } catch (final RuntimeException ex) {
            // Money HAS moved; the payment stays CAPTURED and the reconciliation list owns it now.
            log.error("Ledger write failed for CAPTURED payment {}", payment.getPaymentId(), ex);
            audit.payment(payment, false, sandboxTag(payment)
                    + "Ledger write failed after capture; payment left in CAPTURED for reconciliation",
                    current.auditActor());
            return Completion.of("mismatch", Text.get("feedback.paymentCommands.receivedRecordingProblem"));
        }
        payment.setTxIds(result.txIds());
        payment.setRecordedAt(LocalDateTime.now());
        payment.setStatus(Payment.Status.RECORDED);
        try {
            DAO.getInstance().transitionPayment(payment, Payment.Status.CAPTURED);
        } catch (final ConditionalCheckFailedException ex) {
            // The webhook and the return page raced to record (the ledger write was idempotent, so the rows
            // are the same): the winner owns the mail, the push and the audit line. Answer ITS outcome and
            // do none of them again -- until 2026-11 the loser mailed the payer a second confirmation.
            log.info("Payment {} was recorded by a concurrent writer", payment.getPaymentId());
            return adoptWinner(payment, null, current, Door.PAYER);
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to persist RECORDED for payment {}", payment.getPaymentId(), ex);
        }
        if (!payment.isSandbox() && payment.hasOrder()) {
            // A store order: its own confirmation and the store's staff notice, from the order as it is STORED.
            // No push: the apps have no store screens yet, and the payment push opens a trip's payments. This is
            // the RECORDED winner only, exactly like the mail below (a loser adopted the winner's outcome above).
            if (!storeSource.get().confirmed(payment, current.auditActor())) {
                audit.payment(payment, false, "Confirmation email was not sent", current.auditActor());
            }
        } else if (!payment.isSandbox()) {
            // The payer's phone/browser hears first; off-thread and never able to fail the record.
            org.paulsens.trip.push.PushNotifications.getInstance().paymentRecorded(payment, trip, orgName);
            final TripPaymentConfig effective = orgs.effectivePaymentConfig(trip);
            final boolean mailed = payment.hasCheckout()
                    ? mailerSource.get().sendCheckoutConfirmation(payment, trip, effective, orgName, processorName,
                            notifyEmail(payment, trip), current.auditActor())
                    : mailerSource.get().sendConfirmation(payment, trip, effective, orgName, processorName,
                            notifyEmail(payment, trip), current.auditActor());
            if (!mailed) {
                audit.payment(payment, false, "Confirmation email was not sent",
                        current.auditActor());
            }
        }
        audit.payment(payment, true, sandboxTag(payment) + "Payment recorded: "
                + MoneyMath.formatCents(payment.getCapturedGrossCents()) + " (capture id "
                + payment.getCaptureId() + "), " + result.txIds().size() + " ledger row(s)"
                + (payment.getHeldReason() == null ? ""
                        : "; it was held (" + payment.getHeldReason() + ") and an administrator finished it")
                + actualFeeNote(payment) + shortfallNote(payment),
                current.auditActor());
        return recordedOutcome(payment, sandboxTag(payment).isEmpty()
                ? Text.get("feedback.paymentCommands.received")
                : Text.get("feedback.paymentCommands.sandboxCompleted"));
    }

    /**
     * "; credited $97.00, $3.00 less than entered: the processor's fee was $3.00 over the quote" for a payment the
     * processor's fee shortened (docs/payments.md, "A fee higher than quoted is the payer's"), so the trail answers
     * why a payment credits less than was entered; "" otherwise.
     */
    private static String shortfallNote(final Payment payment) {
        final long shortfall = payment.getCreditShortCents();
        return shortfall <= 0L ? "" : "; credited " + MoneyMath.formatCents(payment.getCreditedCents()) + ", "
                + MoneyMath.formatCents(shortfall) + " less than entered: the processor's fee was "
                + MoneyMath.formatCents(shortfall) + " over the quote";
    }

    /**
     * For a payment that paid several trips, the processor's ACTUAL fee on the trips' part, as each trip's share
     * (2026-12): no ledger row carries it (no fee rows, ever), so the audit trail is where the split is kept. The
     * processor's fee is on the whole charge, so a donation's part of it comes off first, in proportion to the
     * QUOTED fees (the quote puts the whole fixed per-charge fee on the credits; by the amounts when nothing was
     * quoted, an organization-pays config), the donation's rows staying on the payment's own trip, and only the
     * credits' part is split by trip, as the credit rows split the quoted fee. Empty otherwise.
     */
    private static String actualFeeNote(final Payment payment) {
        if (payment.getActualFeeCents() == null) {
            return "";
        }
        final long credits = payment.getCreditTotalCents();
        final long donation = Math.max(0L, payment.getDonationCents());
        if (credits <= 0L) {
            return "";
        }
        final long quotedCredits = Math.max(0L, payment.getCreditFeeCents());
        final long quotedDonation = Math.max(0L, payment.getDonationFeeCents());
        final long[] weights = (quotedCredits + quotedDonation > 0L)
                ? new long[]{quotedCredits, quotedDonation} : new long[]{credits, donation};
        final long creditsFee = MoneyMath.apportion(Math.max(0L, payment.getActualFeeCents()), weights)[0];
        final Map<String, Long> shares = PaymentRecorder.feeSharesByTrip(payment, creditsFee);
        if (shares.size() < 2) {
            return "";
        }
        return "; the processor's fee " + MoneyMath.formatCents(payment.getActualFeeCents())
                + (donation > 0L ? ", " + MoneyMath.formatCents(creditsFee) + " of it on the trips' part" : "")
                + ", by trip: " + shares.entrySet().stream().map(share -> "trip " + share.getKey() + " "
                        + MoneyMath.formatCents(share.getValue())).collect(Collectors.joining(", "));
    }

    /**
     * The RECORDED repair: finalize a checkout's party, or a store's order, and store the stamp; never re-mails
     * (the record did).
     */
    private Completion finalizeRecorded(final Payment payment, final Caller current) {
        try {
            if (payment.hasCheckout()) {
                checkoutSource.get().finalizeParty(payment, tripOf(payment));
            }
            if (payment.hasOrder()) {
                storeSource.get().finalizeOrderAs(payment, current.auditActor());
            }
            DAO.getInstance().transitionPayment(payment, Payment.Status.RECORDED);
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to finalize what recorded payment {} pays for ({})", payment.getPaymentId(),
                    targetOf(payment), ex);
            return Completion.of("mismatch", payment.hasOrder()
                    ? Text.get("feedback.paymentCommands.receivedOrderProblem")
                    : Text.get("feedback.paymentCommands.receivedRegisteringProblem"));
        }
        audit.payment(payment, true, payment.hasOrder() ? "Store order written for a payment recorded earlier"
                : "Registrations written for a payment recorded earlier", current.auditActor());
        return recordedOutcome(payment, Text.get("feedback.paymentCommands.alreadyRecorded")).recordedEarlier();
    }

    /**
     * A conditional transition lost to a concurrent writer (the return page vs the webhook vs an admin's
     * Finish): re-read the row and continue from wherever the winner got to. A RECORDED winner answers its
     * outcome with NO side effects, since the winner already mailed, pushed and audited.
     */
    private Completion adoptWinner(final Payment payment, final String token, final Caller current,
            final Door door) {
        final Payment winner = DAO.getInstance().getPayment(payment.getPaymentId()).orElse(null);
        if (winner == null) {
            return Completion.of("failed", Text.get("feedback.paymentCommands.stateNotRead"));
        }
        return complete(winner, token, current, door);
    }

    /** The cancel-URL callback: only an un-captured payment can cancel. */
    public boolean cancelPayment(final String paymentId) {
        final Caller current = caller();
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        // Whoever may complete it may cancel it: that includes the registration admin who started a checkout
        // on someone's behalf (its payer is the person registered), whose "Change registration" cancels here.
        if (payment == null || payment.getStatus() != Payment.Status.CREATED || !mayComplete(current, payment)) {
            return false;
        }
        return giveUp(payment, current, "Payment canceled by the payer");
    }

    /**
     * Where a payment stands, for whoever may act on it ({@link #mayComplete}): the stored status name, or null
     * for an unknown payment or someone else's. The REST cancel answers it beside {@code cancelled}, because
     * "not canceled" alone cannot tell a client whether the payment is still open, was already canceled (a
     * replayed cancel), or went through.
     */
    public String stateOf(final String paymentId) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        return (payment == null || !mayComplete(caller(), payment)) ? null : payment.getStatus().name();
    }

    /**
     * Gives a CREATED payment up: the PROCESSOR first, and our row only once it says nothing of the payer's is
     * held or in flight. The order used to be the other way round with a processor cancel that could not fail,
     * so a bank debit abandoned while it settled (it looks exactly like a walked-away payment here) cleared
     * days later into a CANCELLED row: money in, no ledger credit, nothing left to reconcile. A payment the
     * processor already has is finished instead of canceled. False, with the reason growled, when it was not
     * canceled.
     */
    private boolean giveUp(final Payment payment, final Caller current, final String note) {
        return switch (releaseAtProcessor(payment)) {
            case OPEN -> markCanceled(payment, current, note);
            case PAID -> finishInstead(payment, current);
            case SETTLING -> fail(Text.get("feedback.paymentCommands.notCanceled"),
                    Text.get("feedback.paymentCommands.alreadySettling"));
            case UNKNOWN -> fail(Text.get("feedback.paymentCommands.notCanceled"),
                    Text.get("feedback.paymentCommands.cancelUnreachable"));
        };
    }

    private boolean finishInstead(final Payment payment, final Caller current) {
        return fail(Text.get("feedback.paymentCommands.notCanceled"),
                paidInsteadNote(complete(payment, null, current, Door.PAYER)));
    }

    /**
     * What somebody who asked to cancel is told when the processor already had the money. Only a completion that
     * reached the ledger may say "recorded": a paid payment can also come back held for review (the captured
     * amount differs) or still settling, and it then waits for an administrator.
     */
    static String paidInsteadNote(final Completion outcome) {
        final String status = outcome == null ? null : outcome.getStatus();
        if ("recorded".equals(status) || "sandbox".equals(status)) {
            return Text.get("feedback.paymentCommands.recordedInsteadOfCanceled");
        }
        if (outcome == null || outcome.getMessage() == null) {
            return Text.get("feedback.paymentCommands.paidNotCanceledNotRecorded");
        }
        return Text.get("feedback.paymentCommands.paidNotCanceled", outcome.getMessage());
    }

    /** CREATED -> CANCELLED, once the processor holds nothing for it (or said so itself, by webhook). */
    private boolean markCanceled(final Payment payment, final Caller current, final String note) {
        payment.setStatus(Payment.Status.CANCELLED);
        try {
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        } catch (final RuntimeException | IOException ex) {
            log.warn("Unable to mark payment {} cancelled", payment.getPaymentId(), ex);
            return false;
        }
        givenUp(payment);
        audit.payment(payment, true, sandboxTag(payment) + note, current.auditActor());
        return true;
    }

    /**
     * What every writer of a terminal CANCELLED or FAILED status calls once ITS conditional put has succeeded
     * ({@link #markCanceled}, {@link #markFailed}, {@link #startFailed}, {@link #failFromWebhook}): a store
     * order's payment gives back what checkout reserved for it. After the put and never before: the put is what
     * makes this writer the one that gave the payment up, so a loser of that race releases nothing. Never throws,
     * because the status is already stored and the callers go on to audit and mail; a reservation that is not
     * released expires by itself (the inventory contract). A payment brought back by {@link #paidAfterGivenUp}
     * still finalizes: committing tolerates a released reservation.
     */
    private void givenUp(final Payment payment) {
        if (!payment.hasOrder()) {
            return;
        }
        try {
            storeSource.get().released(payment);
        } catch (final RuntimeException ex) {
            log.error("Payment {} was given up, but its store order's reservation was not released",
                    payment.getPaymentId(), ex);
        }
    }

    private PaymentProcessor.OrderState releaseAtProcessor(final Payment payment) {
        if (payment.getOrderRef() == null) {
            return PaymentProcessor.OrderState.OPEN;
        }
        final PaymentProcessor processor;
        try {
            processor = processorOf(configOf(payment), payment);
        } catch (final RuntimeException ex) {
            // No usable credentials (a removed or half-entered config): the processor can never be asked, and a
            // payment that can never complete must not stay un-cancellable forever.
            log.warn("No processor to cancel payment {} at: {}", payment.getPaymentId(), ex.getMessage());
            return PaymentProcessor.OrderState.OPEN;
        }
        try {
            return processor.cancel(payment.getOrderRef());
        } catch (final RuntimeException ex) {
            log.warn("Processor cancel failed for payment {}: {}", payment.getPaymentId(), ex.getMessage());
            return PaymentProcessor.OrderState.UNKNOWN;
        }
    }

    // ------------------------------------------------------------------ webhook entry points (trusted)

    /**
     * The webhook resource's door, after it has verified Stripe's signature and matched the event to this
     * row: finish the payment under the system actor. Amounts are never taken from the event; the normal
     * capture path re-reads the intent, so a forged or stale event can at worst trigger a verification read.
     */
    public Completion completeFromWebhook(final String paymentId) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null) {
            return Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        return complete(payment, null, systemCaller(), Door.WEBHOOK);
    }

    /**
     * The processor says the payer's bank refused the debit after accepting it (Stripe's
     * {@code payment_intent.payment_failed} for a bank account): CREATED -> FAILED, audited, and the payer is
     * told by mail -- FAILED is terminal and leaves the reconciliation list, so without this nobody would.
     * False when the payment is not CREATED (already recorded, cancelled, or failed).
     */
    public boolean failFromWebhook(final String paymentId, final String reason) {
        return failFromWebhook(paymentId, reason, null);
    }

    /**
     * {@link #failFromWebhook(String, String)} with the processor's code for why ({@code last_payment_error.code}),
     * stored so the payer's page can say the right thing: a bank verification that ran out or a debit the bank
     * returned (docs/payments.md, "After a payment attempt").
     */
    public boolean failFromWebhook(final String paymentId, final String reason, final String code) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != Payment.Status.CREATED) {
            return false;
        }
        final Caller current = systemCaller();
        payment.setStatus(Payment.Status.FAILED);
        payment.setFailureCode(code == null || code.isBlank() ? null : code);
        try {
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        } catch (final RuntimeException | IOException ex) {
            log.warn("Unable to mark payment {} failed from the webhook", payment.getPaymentId(), ex);
            return false;
        }
        givenUp(payment);
        audit.payment(payment, false, sandboxTag(payment) + "Payment failed at the processor (via webhook): "
                + reason, current.auditActor());
        if (!payment.isSandbox()) {
            final boolean mailed = sendPaymentFailed(payment, reason, current);
            if (!mailed) {
                audit.payment(payment, false, "Payment-failed email was not sent", current.auditActor());
            }
        }
        return true;
    }

    /**
     * The payment-failed notice, from whoever sells what the payment was for. A store order has no trip, so the
     * trip ladder would answer the SITE's From and template values with a blank trip title: the store's mailer
     * sends it from the organization's own rung and names the order instead.
     */
    private boolean sendPaymentFailed(final Payment payment, final String reason, final Caller current) {
        final String processorName = displayNameOf(configOf(payment));
        if (payment.hasOrder()) {
            return storeSource.get().paymentFailed(payment, reason, processorName, current.auditActor());
        }
        final Trip trip = tripOf(payment);
        return mailerSource.get().sendPaymentFailed(payment, trip, orgs.effectivePaymentConfig(trip),
                orgNameOf(payment), processorName, reason, notifyEmail(payment, trip), current.auditActor());
    }

    /**
     * A failure that is NOT terminal for us -- a declined card the payer is retrying inside the Element or
     * the sheet, on the same intent. Audit only; the row stays CREATED and retryable.
     */
    public void noteFailure(final String paymentId, final String reason) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null) {
            return;
        }
        audit.payment(payment, false, sandboxTag(payment) + "Payment attempt failed at the processor (via "
                + "webhook), payer may retry: " + reason, systemCaller().auditActor());
    }

    /**
     * The processor says a debit is settling (Stripe's {@code payment_intent.processing}). Most often this is the
     * payer verifying their bank account on the processor's own page, which never comes back to ours, so this is
     * what moves the payment from "verify your bank account" to "processing at your bank" in the payer's list.
     * Nothing else changes. True when the row was updated.
     */
    public boolean settlingFromWebhook(final String paymentId) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != Payment.Status.CREATED) {
            return false;
        }
        final boolean changed = noteWaiting(payment, Payment.WaitingOn.SETTLING, null);
        if (changed) {
            audit.payment(payment, true, sandboxTag(payment) + "Payment accepted and processing at the processor "
                    + "(via webhook)", systemCaller().auditActor());
        }
        return changed;
    }

    /** The processor reports the intent canceled (Stripe's {@code payment_intent.canceled}): CREATED -> CANCELLED. */
    public boolean cancelFromWebhook(final String paymentId) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != Payment.Status.CREATED) {
            return false;
        }
        return markCanceled(payment, systemCaller(), "Payment canceled at the processor (via webhook)");
    }

    /**
     * The processor says a charge's fee is posted (Stripe's {@code charge.updated} once the charge has its balance
     * transaction: with asynchronous capture that is often AFTER {@code payment_intent.succeeded}, so the capture
     * stored no fee). A RECORDED payment, or a HELD one (which stays held), with no fee gets the processor's fee,
     * re-read with the organization's own key, and nothing else: not its status, its ledger or what paid. A stored
     * fee is left as it is, and a recorded payment's rows are never rewritten for a fee that came late: its credit
     * was settled when it was recorded. A CREATED payment whose charge succeeded is one {@code CaptureMethods
     * .awaitsFee} left waiting for this fee (a payer-pays credit follows it): it completes through the webhook's door,
     * as a redelivered {@code payment_intent.succeeded} would, the conditional transitions settling a race with the
     * payer's own door. A payment still being recorded (CAPTURED and not held) answers {@code pending}: the record
     * writes the whole row from the copy it holds, so a fee stored now would be erased by it, and the redelivery
     * finds the row RECORDED. A CREATED payment whose charge has not succeeded (a bank debit settling) answers
     * {@code unchanged}, never a redelivery loop. Answers {@code fee}, {@code unchanged}, {@code pending}
     * (redeliver), {@code notfound}, or that completion's status.
     */
    public String feeFromWebhook(final String paymentId, final boolean succeeded) {
        for (int attempt = 0; attempt < REFUND_ATTEMPTS; attempt++) {
            final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(paymentId).orElse(null);
            if (stored == null) {
                return "notfound";
            }
            final Payment payment = stored.payment();
            if (payment.getStatus() == Payment.Status.CREATED) {
                return createdFeeOutcome(payment, succeeded);
            }
            if (payment.getActualFeeCents() != null || (payment.getStatus() != Payment.Status.RECORDED
                    && payment.getStatus() != Payment.Status.CAPTURED)) {
                return "unchanged";
            }
            if (payment.getStatus() == Payment.Status.CAPTURED && payment.getHeldReason() == null) {
                return "pending";
            }
            final String outcome = storeFee(stored);
            if (outcome != null) {
                return outcome;
            }
        }
        return "pending";
    }

    /** {@link #feeFromWebhook} for a CREATED payment: a succeeded charge completes; any other changes nothing. */
    private String createdFeeOutcome(final Payment payment, final boolean succeeded) {
        return succeeded ? complete(payment, null, systemCaller(), Door.WEBHOOK).getStatus() : "unchanged";
    }

    /** One pass of {@link #feeFromWebhook}: the outcome, or null when the optimistic replace lost (read again). */
    private String storeFee(final PaymentDAO.Stored stored) {
        final Payment payment = stored.payment();
        final OptionalLong fee;
        try {
            fee = processorOf(configOf(payment), payment).feeCents(payment.getOrderRef());
        } catch (final RuntimeException ex) {
            log.warn("Fee read failed for payment {}: {}", payment.getPaymentId(), ex.getMessage());
            return "pending";
        }
        if (fee.isEmpty()) {
            return "pending";
        }
        payment.setActualFeeCents(fee.getAsLong());
        try {
            // Optimistic, like a refund: a concurrent refund or Finish rewrote the row, so read it again rather
            // than put back what this delivery read.
            DAO.getInstance().replacePaymentIfUnchanged(payment, stored.content());
        } catch (final ConditionalCheckFailedException ex) {
            return null;
        } catch (final RuntimeException | IOException ex) {
            log.warn("Unable to store the processor fee of payment {}", payment.getPaymentId(), ex);
            return "pending";
        }
        audit.payment(payment, true, sandboxTag(payment) + "Processor fee recorded: "
                + MoneyMath.formatCents(fee.getAsLong()), systemCaller().auditActor());
        return "fee";
    }

    /**
     * The processor says money went BACK (Stripe's {@code charge.refunded}, after an organization refunds in
     * its dashboard): re-read the cumulative refunded amount from the processor with the organization's own
     * key (never from the event) and write, or rewrite, the ONE refund row on the payer's ledger
     * ({@code PaymentRecorder.recordRefund}). Only a RECORDED payment can be refunded against the ledger;
     * anything else is audited and left alone. Statuses: {@code refunded} (row written), {@code sandbox}
     * (computed, nothing written), {@code unchanged} (nothing refunded, or not RECORDED), {@code pending}
     * (the processor could not be read, or the lock below never settled -- the webhook answers 503 so Stripe
     * redelivers), {@code notfound}.
     *
     * <p><b>Idempotency under concurrent deliveries.</b> Stripe may deliver the same event twice, and two
     * refunds made seconds apart deliver two events that run at the same time. Exact duplicates converge on
     * their own (same cumulative total, same row id, a put). The dangerous interleaving is a delivery that
     * read the processor BEFORE a second refund and writes its row AFTER the delivery that read the later
     * total: the ledger would end at the older figure with no further event to correct it. So the stored
     * {@code refundedCents} is an optimistic lock: the ledger row is written first, then the payment is
     * replaced only if it is byte-for-byte what this delivery read ({@code replacePaymentIfUnchanged}); a
     * lost race re-reads BOTH the payment and the processor and goes again, and because every pass rewrites
     * the ledger row, the loser's stale row is repaired by its own retry. Bounded attempts; exhaustion is a
     * {@code pending} (redelivery), never a silent drop.
     */
    public Completion refundFromWebhook(final String paymentId) {
        for (int attempt = 0; attempt < REFUND_ATTEMPTS; attempt++) {
            final Completion outcome = refundOnce(paymentId);
            if (outcome != null) {
                return outcome;
            }
        }
        log.warn("Refund for payment {} lost {} races in a row; asking for a redelivery", paymentId,
                REFUND_ATTEMPTS);
        return Completion.of("pending", Text.get("feedback.paymentCommands.refundNotRecorded"));
    }

    /** One pass of {@link #refundFromWebhook}: the outcome, or null when the optimistic replace lost. */
    private Completion refundOnce(final String paymentId) {
        final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(paymentId).orElse(null);
        if (stored == null) {
            return Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        final Payment payment = stored.payment();
        final Caller current = systemCaller();
        if (payment.getStatus() != Payment.Status.RECORDED) {
            audit.payment(payment, false, sandboxTag(payment) + "Refund reported by the processor (via webhook) "
                    + "for a payment that is " + payment.getStatus() + ", not RECORDED; nothing written",
                    current.auditActor());
            return Completion.of("unchanged", Text.get("feedback.paymentCommands.refundPaymentNotRecorded"));
        }
        final PaymentProcessorConfig config = configOf(payment);
        final OptionalLong read;
        try {
            read = processorOf(config, payment).refundedCents(payment.getOrderRef());
        } catch (final RuntimeException ex) {
            log.warn("Refund read failed for payment {}: {}", payment.getPaymentId(), ex.getMessage());
            return Completion.of("pending", Text.get("feedback.paymentCommands.processorNotRead"));
        }
        if (read.isEmpty()) {
            return Completion.of("pending", Text.get("feedback.paymentCommands.processorNotRead"));
        }
        final long refunded = read.getAsLong();
        if (refunded <= 0L && payment.getRefundedCents() <= 0L) {
            return Completion.of("unchanged", Text.get("feedback.paymentCommands.nothingRefunded"));
        }
        final String processorName = displayNameOf(config);
        return applyRefund(stored, refunded, processorName, " reported by " + processorName + " (via webhook)",
                current);
    }

    /**
     * Writes a payment's CUMULATIVE refund: the ledger row(s) first, then the payment's own figure under the
     * optimistic lock. The half of {@link #refundOnce} that does not care who says how much went back, shared
     * with the staff's hand entry ({@link #recordManualRefund}). {@code processorName} is what the ledger row
     * names the processor as; {@code source} is the audit line's own word for who said so
     * (" reported by Stripe (via webhook)"). Answers the outcome, or null when the replace lost to another
     * writer: the caller reads again and decides what figure is true before the next pass.
     *
     * <p>Every pass rewrites the rows, an unchanged total included, and for a store order that covers the order's
     * half too ({@code StoreOrders.refundedAs}: the Bill's reversal, the order's refunded figures and status), in
     * the same guarded step: it is what repairs what a lost race left stale, and a failure there is a
     * {@code pending} like a failed ledger write, never a refund recorded on the payment and missing from the
     * order.
     */
    private Completion applyRefund(final PaymentDAO.Stored stored, final long refunded, final String processorName,
            final String source, final Caller current) {
        final Payment payment = stored.payment();
        final List<String> txIds;
        try {
            // Always, even when the total is unchanged: this is what repairs a stale row a lost race left. A payment
            // for several trips has a refund row per trip (PaymentRecorder.refundLines), all rewritten together.
            txIds = recorder.recordRefund(payment, refunded, orgNameOf(payment), processorName);
            if (payment.hasOrder()) {
                storeSource.get().refundedAs(payment, refunded, current.auditActor());
            }
        } catch (final RuntimeException ex) {
            log.error("Refund ledger write failed for payment {}", payment.getPaymentId(), ex);
            audit.payment(payment, false, sandboxTag(payment) + "Refund of " + MoneyMath.formatCents(refunded)
                    + source + " but the ledger write FAILED", current.auditActor());
            return Completion.of("pending", Text.get("feedback.paymentCommands.refundNotRecorded"));
        }
        final boolean alreadyNoted = refunded == payment.getRefundedCents()
                && payment.getTxIds().containsAll(txIds);
        if (!alreadyNoted) {
            payment.setRefundedCents(refunded);
            txIds.stream().filter(txId -> !payment.getTxIds().contains(txId)).forEach(payment.getTxIds()::add);
            try {
                DAO.getInstance().replacePaymentIfUnchanged(payment, stored.content());
            } catch (final ConditionalCheckFailedException ex) {
                log.info("Refund for payment {} raced another writer; re-reading", payment.getPaymentId());
                return null;
            } catch (final RuntimeException | IOException ex) {
                log.error("Unable to persist refund total on payment {}", payment.getPaymentId(), ex);
                return Completion.of("pending", Text.get("feedback.paymentCommands.refundNotRecorded"));
            }
            audit.payment(payment, true, sandboxTag(payment) + "Refund of " + MoneyMath.formatCents(refunded)
                    + (refunded > 0L && refunded < payment.getCapturedGrossCents() ? " (partial)" : "")
                    + (refunded == 0L ? " (reversed)" : "") + source
                    + (txIds.isEmpty() ? "; sandbox, nothing written"
                            : (txIds.size() == 1 ? "; ledger row " : "; ledger rows ") + String.join(", ", txIds)),
                    current.auditActor());
        }
        return Completion.of(payment.isSandbox() ? "sandbox" : "refunded",
                Text.get("feedback.paymentCommands.refundRecorded", MoneyMath.formatCents(refunded)));
    }

    /**
     * A refund a store's staff record BY HAND for an order paid through a processor that reports none here
     * (PayPal), or paid offline: the same rows a processor's refund writes, through the same code
     * ({@link #applyRefund}). It moves NO money: the organization refunds the buyer in its processor's console
     * (or hands the cash back) itself, and this records that it did. A Stripe payment is refused: Stripe's
     * refunds arrive by webhook with the processor's own cumulative figure, and a hand entry beside it would be
     * overwritten by the next event or double the refund until then. Callers authorize ({@code StoreOrders}:
     * the order's store admin).
     *
     * <p>{@code amountCents} is THIS refund, and {@code shownRefundedCents} the order's refunded figure the page
     * showed when it was entered. A refund is relative, so the first pass reads the payment and THEN the order
     * (both strongly consistent) and refuses ({@code conflict}) unless the order still holds the shown figure.
     * The order is written before the payment ({@link #applyRefund}), so an order that still matches after the
     * payment was read proves no other refund had reached the payment by then: the content-compare on that
     * payment read catches any that lands later. Without it, two staff entering one refund from pages opened
     * before either saved would both be added, and the order would read fully refunded with all its tax
     * reversed.
     *
     * <p>When the order and the payment disagree (a store error landed a refund on the ledger and the order but
     * not on the payment), this entry's amount is NOT added: the rows are brought to the higher of the two (the
     * order's, which the ledger already holds), and the answer is {@code conflict}, so the person sees one
     * consistent figure and enters the refund again if it is still owed. Otherwise the stored figure plus the
     * amount is worked out ONCE and written. A submit that loses the content-compare is never simply retried
     * (its figure was worked out from a row that has since changed, and nothing here can say which refund is
     * true): it re-reads, rewrites the rows from the WINNER's stored figure, so the ledger and the order agree
     * with the payment again, and answers {@code conflict}.
     *
     * <p>Statuses: {@code refunded}, {@code notfound} (no such order payment in this organization),
     * {@code refused} (Stripe, a sandbox or unrecorded payment, an amount that is not positive or exceeds what
     * is left), {@code conflict} (changed meanwhile), {@code pending} (a write failed; nothing is claimed).
     */
    Completion recordManualRefund(final String paymentId, final String orgId, final long shownRefundedCents,
            final long amountCents, final String note) {
        final Caller current = caller();
        long target = -1L;
        for (int attempt = 0; attempt < REFUND_ATTEMPTS; attempt++) {
            final PaymentDAO.Stored stored = DAO.getInstance().getPaymentStored(paymentId).orElse(null);
            final Payment payment = stored == null ? null : stored.payment();
            if (payment == null || !payment.hasOrder() || orgId == null || !orgId.equals(payment.getOrgId())) {
                return Completion.of("notfound", Text.get("api.payments.unknownPayment"));
            }
            final boolean repairing = attempt > 0;
            final String refusal = manualRefundRefusal(payment, repairing ? null : amountCents);
            if (refusal != null) {
                return Completion.of("refused", refusal);
            }
            final long onOrder = repairing ? payment.getRefundedCents() : refundedOnOrder(payment);
            if (!repairing && onOrder != shownRefundedCents) {
                return Completion.of("conflict", Text.get("feedback.paymentCommands.refundChanged"));
            }
            // When the order and the payment disagree, the rows are brought to the higher figure (the order's, as
            // its write comes first), never raised by this entry's amount and never lowered.
            final boolean matching = !repairing && onOrder != payment.getRefundedCents();
            // A repair pass writes the figure the winner stored, never this entry's own.
            target = repairing ? onOrder : matching ? Math.max(onOrder, payment.getRefundedCents())
                    : payment.getRefundedCents() + amountCents;
            final Completion outcome = applyRefund(stored, target, processorNameOf(payment, configOf(payment)),
                    manualRefundTrail(current, matching, note), current);
            if (outcome != null) {
                return (repairing || matching)
                        ? Completion.of("conflict", Text.get("feedback.paymentCommands.refundChanged")) : outcome;
            }
        }
        log.warn("Hand-entered refund for payment {} lost {} races in a row (last figure {})", paymentId,
                REFUND_ATTEMPTS, target);
        return Completion.of("pending", Text.get("feedback.paymentCommands.refundNotRecorded"));
    }

    /** The order's refunded figure as stored now (a strongly consistent read); -1 when it cannot be read. */
    private static long refundedOnOrder(final Payment payment) {
        return DAO.getInstance().getStoreOrder(payment.getOrgId(), payment.getOrder().getOrderId())
                .map(StoreOrder::getRefundedCents).orElse(-1L);
    }

    private static String manualRefundTrail(final Caller current, final boolean matching, final String note) {
        final String by = " recorded by hand by " + current.auditActor().email() + " (this app moved no money)";
        return matching ? by + ", brought in line with the figure its order already held; the entry was not added"
                : by + (note == null || note.isBlank() ? "" : ": " + note.trim());
    }

    /**
     * Whether {@link #recordManualRefund} would accept SOME amount on this organization's order payment right
     * now: the same refusals it makes itself ({@link #manualRefundRefusal}: not Stripe, recorded, not a dry run),
     * and something left to refund. For the staff page's "Record a refund" button, so it is shown only where the
     * submit would be taken; the submit still judges for itself, on its own fresh read. False for a payment that
     * is unknown, has no order, or is another organization's. Callers authorize, as for the command.
     */
    boolean acceptsManualRefund(final String paymentId, final String orgId) {
        final Payment payment = (paymentId == null || paymentId.isBlank()) ? null
                : DAO.getInstance().getPayment(paymentId).orElse(null);
        return payment != null && payment.hasOrder() && orgId != null && orgId.equals(payment.getOrgId())
                && manualRefundRefusal(payment, null) == null
                && payment.getCreditedCents() > payment.getRefundedCents();
    }

    /**
     * Why a refund may not be entered by hand on this payment, or null. {@code amountCents} null judges the
     * payment alone (a repair pass enters no amount of its own).
     */
    private static String manualRefundRefusal(final Payment payment, final Long amountCents) {
        if (payment.getProcessorType() == ProcessorType.STRIPE) {
            return Text.get("feedback.paymentCommands.refundStripeByWebhook");
        }
        if (payment.isSandbox() || payment.getStatus() != Payment.Status.RECORDED) {
            return Text.get("feedback.paymentCommands.refundPaymentNotRecorded");
        }
        final long left = payment.getCreditedCents() - payment.getRefundedCents();
        if (amountCents != null && (amountCents <= 0L || amountCents > left)) {
            return Text.get("feedback.paymentCommands.refundTooMuch", MoneyMath.formatCents(Math.max(left, 0L)));
        }
        return null;
    }

    private static Caller systemCaller() {
        return Caller.forActor(AuditActor.system());
    }

    // ------------------------------------------------------------------ method-aware re-pricing (inline)

    /** The payment {@code paymentId} when the caller may act on it ({@link #mayComplete}); null otherwise. */
    Payment actablePayment(final String paymentId) {
        final Payment payment = (paymentId == null) ? null : DAO.getInstance().getPayment(paymentId).orElse(null);
        return payment != null && mayComplete(caller(), payment) ? payment : null;
    }

    /**
     * Step 1's pick on a web page (docs/payments.md, "Step 1 lists Stripe's methods"): the payment started on
     * entering step 1 priced for {@code method} and narrowed at the processor to {@code keepTypes}, so step 2's form
     * offers only that method and charges the row's total. Whoever may act on the payment may pick, while it is
     * CREATED, and may pick again after going back (the processor's exclusions are replaced, never added to). False
     * with a growl when it cannot (the payer stays on step 1 and nothing changed).
     */
    boolean pickMethod(final String paymentId, final PricedMethod method, final List<String> keepTypes) {
        final Caller current = caller();
        final Payment payment = (paymentId == null) ? null : DAO.getInstance().getPayment(paymentId).orElse(null);
        final PaymentProcessorConfig config = (payment == null) ? null : configOf(payment);
        final String name = Text.get(PayMethods.keyOf(method.type()));
        if (config == null || !mayComplete(current, payment) || payment.getStatus() != Payment.Status.CREATED) {
            return fail(Text.get("feedback.paymentCommands.notRepriced"),
                    Text.get("feedback.payMethods.notChanged", name));
        }
        PayMethods.priceFor(payment, config, method);
        try {
            processorOf(config, payment).narrow(payment.getOrderRef(), payment.getTotalChargedCents(), keepTypes);
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        } catch (final RuntimeException | IOException ex) {
            log.warn("Payment {} not narrowed to {}: {}", paymentId, method.type(), ex.getMessage());
            return fail(Text.get("feedback.paymentCommands.notRepriced"),
                    Text.get("feedback.payMethods.notChanged", name));
        }
        audit.payment(payment, true, sandboxTag(payment) + "Payment set to " + auditNameOf(method) + ": fee "
                + MoneyMath.formatCents(payment.getCreditFeeCents()) + ", total "
                + MoneyMath.formatCents(payment.getTotalChargedCents()), current.auditActor());
        return true;
    }

    /**
     * The payer picked a payment method inside the processor's form. A method this config does not allow (off on
     * the processor page, or missing from {@link PricedMethod}'s list) is REFUSED ({@code Reprice.allowed} false):
     * nothing moves and the payer picks another. Otherwise, when the organization makes payers cover fees, a method
     * with a price of its own (a US bank debit costs far less than a card, a pay-later method more) has the
     * grossed-up total recomputed for it, the processor's order re-priced to match, and the new total answered for
     * the page to show; a card-priced method (a card, a wallet, Link) re-prices back to the card estimate. Whoever
     * may act on the payment ({@link #mayComplete}) may do this, only while the payment is CREATED, and only for a
     * processor that takes methods in its own form and a re-priceable order; everything else answers the CURRENT
     * total unchanged, so the page never shows a figure the processor will not charge. Since 2026-12 the apps call
     * it on every pick in PaymentSheet's FlowController; an older app build has no method callback and keeps the
     * card estimate.
     *
     * <p>The page's word about the method is not proof of what pays, so the payment remembers what its total is
     * priced for ({@code Payment.pricedForMethod}) and a method that pays another method's price, or one not
     * allowed, is HELD at capture ({@link CaptureMethods#wrongMethodReason}).
     */
    public Reprice selectMethod(final String paymentId, final String methodType) {
        final Caller current = caller();
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || !mayComplete(current, payment)) {
            return null;
        }
        final Reprice unchanged = Reprice.of(payment, false);
        final PaymentProcessorConfig config = configOf(payment);
        if (payment.getStatus() != Payment.Status.CREATED || config == null
                || !PricedMethod.appliesTo(config.getType())) {
            return unchanged;
        }
        // No method named is the card, as it always was (a pick the page could not read).
        final PricedMethod method = (methodType == null || methodType.isBlank()) ? PricedMethod.CARD
                : PricedMethod.of(methodType);
        if (method == null || !CaptureMethods.offers(payment, method, config)) {
            return Reprice.refused(payment);
        }
        // A payment started for one method (the web's step 1, PayMethods) is priced for it, whatever the form then
        // reports (Link, above all): the price follows the payer's pick, and the capture judges what paid.
        if (payment.getFeesPaidBy() != FeesPaidBy.PAYER || PricedMethod.startedFor(payment) != null) {
            return unchanged;
        }
        // Whoever covers THIS method's fee: the organization, for a bank debit on a trip that covers it.
        final Fees fees = feesFor(config, payment.isPayerPaysFeeFor(method.pricedFor()), payment.getCreditTotalCents(),
                payment.getDonationCents(), method);
        final boolean sameTotal = fees.totalCents() == payment.getTotalChargedCents();
        if (sameTotal && Objects.equals(method.pricedFor(), payment.getPricedForMethod())) {
            return unchanged;
        }
        // The same total for another method (an override can make two rates equal) still moves what it is priced
        // for, which the capture check reads, but the processor's order needs no new amount.
        if (!sameTotal && !repricedAtProcessor(config, payment, fees.totalCents())) {
            return unchanged;
        }
        payment.setCreditFeeCents(fees.creditFeeCents());
        payment.setDonationFeeCents(fees.donationFeeCents());
        payment.setTotalChargedCents(fees.totalCents());
        payment.setPricedForMethod(method.pricedFor());
        try {
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
        } catch (final RuntimeException | IOException ex) {
            // The processor now expects the new total; the capture's gross-vs-expected check parks the
            // payment in CAPTURED for reconciliation if this row never catches up.
            log.error("Unable to persist re-priced payment {}", payment.getPaymentId(), ex);
            fail(Text.get("feedback.paymentCommands.notRepriced"),
                    Text.get("feedback.paymentCommands.newTotalNotSaved"));
            return null;
        }
        audit.payment(payment, true, sandboxTag(payment) + "Payment re-priced for " + auditNameOf(method)
                + ": fee " + MoneyMath.formatCents(fees.creditFeeCents()) + ", total "
                + MoneyMath.formatCents(fees.totalCents()), current.auditActor());
        return Reprice.of(payment, true);
    }

    /** Whether the processor's order now asks {@code totalCents}; false keeps the quoted total, never a refused one. */
    private boolean repricedAtProcessor(final PaymentProcessorConfig config, final Payment payment,
            final long totalCents) {
        try {
            return processorOf(config, payment).reprice(payment.getOrderRef(), totalCents)
                    != PaymentProcessor.Repriced.UNSUPPORTED;
        } catch (final RuntimeException ex) {
            log.warn("Re-pricing payment {} at the processor failed: {}", payment.getPaymentId(), ex.getMessage());
            return false;
        }
    }

    /** The method a re-price is for, in the audit trail's English: a bank debit, a card, or the method's code. */
    private static String auditNameOf(final PricedMethod method) {
        if (method == PricedMethod.LINK) {
            return "Link";
        }
        if (method == PricedMethod.BANK) {
            return "a bank debit";
        }
        return method.ownPrice() ? method.type() : "a card";
    }

    // ------------------------------------------------------------------ the payer's payments in progress

    /**
     * A payment of the caller's that is still in progress, for the Balance page's "Payments in progress" and the
     * payment page's notice: a request-scoped record (never a view's). {@code waitingOn} is the stored
     * {@link Payment.WaitingOn} name, or {@code HELD} for a captured payment an administrator must finish.
     * {@code titles} are the trips one title each (the apps list them; {@link #tripTitles} is the page's line), and
     * {@code checkout} marks a registration checkout's payment.
     */
    public record OpenPayment(String paymentId, String tripId, String amountFormatted, String startedAt,
            String startedText, String waitingOn, boolean sandbox, String url, List<String> titles,
            boolean checkout) {
        /** The trips in one line, derived from {@code titles} so the two cannot disagree. */
        public String tripTitles() {
            return String.join(", ", titles);
        }

        /** Whether the payer owes the next step (a bank account to verify): the row's action is then primary. */
        public boolean actionNeeded() {
            return "VERIFY_BANK".equals(waitingOn);
        }

        /** The result kind this waiting state is ({@link PaymentResults}), one per waiting state. */
        public String kind() {
            return switch (waitingOn) {
                case "VERIFY_BANK" -> PaymentResults.VERIFY_BANK;
                case "SETTLING" -> PaymentResults.SETTLING;
                case "HELD" -> PaymentResults.HELD;
                default -> PaymentResults.CHECKING;
            };
        }

        /** The chip's word, as a page message key (the result panel's chip words, one per waiting state). */
        public String chipKey() {
            return "pay.result.chip." + kind();
        }

        /** The chip's PrimeFaces severity. */
        public String severity() {
            return actionNeeded() ? "warning" : "info";
        }

        /** The row's button, as a page message key. */
        public String actionKey() {
            return actionNeeded() ? "pay.result.verifyBank" : "common.view";
        }
    }

    /**
     * The page that shows a payment's result, live: the registration page for a registration checkout (its "Try
     * again" and "Cancel and pay another way" lead back to the registration form, and it says who is registered),
     * else the payment page.
     */
    static String resultUrlOf(final Payment payment) {
        return resultUrlOf(payment.hasCheckout(), payment.getTripId(), payment.getPaymentId());
    }

    private static String resultUrlOf(final boolean checkout, final String tripId, final String paymentId) {
        return (checkout ? "/trip/joinTrip.jsf?trip=" : "/trip/payment.jsf?trip=") + tripId + "&payment=" + paymentId;
    }

    /**
     * The caller's OWN payments with {@code orgId} that are in progress, newest first: CREATED ones some door has
     * seen waiting (a bank to verify, a debit settling, a processor to hear from) and CAPTURED ones held for an
     * administrator. Only the payer's: {@link #mayComplete} would answer anyone else "Unknown payment", so no one
     * gets a link they cannot open. A CREATED payment never seen waiting is a form the payer walked away from, and
     * is not listed. Sandbox payments are listed (marked), so a payments admin can rehearse coming back; site reach
     * applies as on every money read. One index query, then one strong read per hit.
     */
    public List<OpenPayment> openPaymentsOf(final String orgId) {
        final Caller current = caller();
        if (!current.isAuthenticated() || orgId == null || orgId.isBlank()) {
            return List.of();
        }
        final List<OpenPayment> open = new ArrayList<>();
        for (final String paymentId : DAO.getInstance().openPaymentIdsOf(current.personId())) {
            final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
            if (payment != null && isInProgress(payment) && orgId.equals(payment.getOrgId())
                    && !payment.hasOrder() && payment.getTripId() != null
                    && current.personId().equals(payment.getPayerId())
                    && ListingScope.reachable(payment.getOrgId())) {
                open.add(openPaymentOf(payment));
            }
        }
        return open;
    }

    private static boolean isInProgress(final Payment payment) {
        return (payment.getStatus() == Payment.Status.CREATED && payment.getWaitingOn() != null)
                || (payment.getStatus() == Payment.Status.CAPTURED && isHeld(payment));
    }

    private OpenPayment openPaymentOf(final Payment payment) {
        final PaymentResults.Facts facts = factsOf(payment);
        final ZonedDateTime started = payment.getCreatedAt() == null ? null
                : payment.getCreatedAt().atZone(ZoneOffset.UTC);
        return new OpenPayment(payment.getPaymentId(), payment.getTripId(),
                MoneyMath.formatCents(payment.getTotalChargedCents()),
                started == null ? null : started.toInstant().toString(),
                started == null ? "" : PaymentResults.inWords(started, facts.zone(),
                        RequestContext.currentLocale()),
                payment.getStatus() == Payment.Status.CAPTURED ? "HELD" : payment.getWaitingOn().name(),
                payment.isSandbox(), resultUrlOf(payment), facts.titles(), payment.hasCheckout());
    }

    /**
     * The payment a ledger row was written by, as its payer may open it: the payment, its page trip, and whether it
     * is a registration checkout's (its result is then the registration page's).
     */
    public record PaymentRef(String paymentId, String tripId, boolean checkout) {
        /** The page that shows this payment's result, live ({@link #resultUrlOf(Payment)}). */
        public String url() {
            return resultUrlOf(checkout, tripId, paymentId);
        }
    }

    /** No payment to link: a {@code computeIfAbsent} value must be non-null. */
    private static final PaymentRef NO_REF = new PaymentRef("", "", false);

    /**
     * The "View payment" links of a whole page of ledger rows, by row id, read ONCE per request (the Balance page's
     * beforeEncode): {@link #paymentRefsOf} as the result page of each.
     */
    public Map<String, String> paymentLinksOf(final Collection<String> txIds) {
        final Map<String, String> links = new HashMap<>();
        paymentRefsOf(txIds).forEach((txId, ref) -> links.put(txId, ref.url()));
        return links;
    }

    /**
     * The payment behind each of a whole page of ledger rows, by row id, read ONCE per request (the Balance page's
     * links, the apps' "View payment"): only rows written by one of the CALLER's own payments get one. The caller's
     * payment ids come from the by-payer index (one query), so another person's rows and hand-entered ones cost no
     * read at all, and each of the caller's payments is read once however many rows it wrote (a payment writes a
     * row per person, a donation pair, refunds). A site admin reading someone else's statement gets none: the
     * payment is the payer's. A family manager who paid for a member gets the member's rows of that payment.
     */
    public Map<String, PaymentRef> paymentRefsOf(final Collection<String> txIds) {
        final Caller current = caller();
        if (!current.isAuthenticated() || txIds == null || txIds.isEmpty()) {
            return Map.of();
        }
        final Set<String> mine = new HashSet<>(DAO.getInstance().paymentIdsOf(current.personId()));
        final Map<String, PaymentRef> byPayment = new HashMap<>();
        final Map<String, PaymentRef> refs = new HashMap<>();
        for (final String txId : txIds) {
            final String paymentId = PaymentRecorder.paymentIdOfRow(txId);
            if (paymentId != null && mine.contains(paymentId)) {
                final PaymentRef ref = byPayment.computeIfAbsent(paymentId, id -> refOf(id, current));
                if (ref != NO_REF) {
                    refs.put(txId, ref);
                }
            }
        }
        return refs;
    }

    /** One payment for {@link #paymentRefsOf}, or {@link #NO_REF} when its payer may not open it here. */
    private PaymentRef refOf(final String paymentId, final Caller current) {
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || payment.hasOrder() || payment.getTripId() == null
                || !current.personId().equals(payment.getPayerId())) {
            return NO_REF;
        }
        return new PaymentRef(payment.getPaymentId(), payment.getTripId(), payment.hasCheckout());
    }

    // ------------------------------------------------------------------ local-mode fake processor hooks

    /** LOCAL ONLY: the fake checkout's "pay as a bank account that needs verifying". */
    public boolean fakeMarkVerify(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.markVerify(orderRef);
    }

    /**
     * LOCAL ONLY: the fake hosted verification page. Verified: the debit settles, and the stand-in for Stripe's
     * {@code payment_intent.processing} event runs. Not verified: the stand-in for Stripe's failure event with
     * the timeout code. Answers the payment's result page, or null.
     */
    public String fakeVerifyBank(final String orderRef, final boolean verified) {
        if (!LocalMode.isLocal()) {
            return null;
        }
        final String paymentId = FakeProcessor.verifyBank(orderRef, verified);
        final Payment payment = paymentId == null ? null : DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null) {
            return null;
        }
        if (verified) {
            settlingFromWebhook(paymentId);
        } else {
            failFromWebhook(paymentId, "The bank account was not verified in time.", PaymentResults.TIMEOUT);
        }
        return resultUrlOf(payment);
    }

    /** LOCAL ONLY: the fake checkout's "pay as bank" -- the fake order becomes a settling PENDING. */
    public boolean fakeMarkAsync(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.markAsync(orderRef);
    }

    /** LOCAL ONLY: the fake checkout's "pay with Klarna" -- the fake order's capture names Klarna as what paid. */
    public boolean fakeMarkKlarna(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.markKlarna(orderRef);
    }

    /** LOCAL ONLY: the fake checkout's "high fee": the fake order's fee comes in $3.00 over its rate. */
    public boolean fakeMarkHighFee(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.markHighFee(orderRef);
    }

    /** LOCAL ONLY: the fake checkout's "fee later": the fake order's next capture comes back with no fee yet. */
    public boolean fakeMarkFeeLater(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.markFeeLater(orderRef);
    }

    /** LOCAL ONLY: the fake checkout's "capture short" -- the fake order's capture comes back one cent short (HELD). */
    public boolean fakeCaptureShort(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.captureShort(orderRef);
    }

    /** LOCAL ONLY: the fake checkout's "refuse cancel" -- every cancel of the fake order answers UNKNOWN. */
    public boolean fakeRefuseCancel(final String orderRef) {
        return LocalMode.isLocal() && FakeProcessor.refuseCancel(orderRef);
    }

    /** LOCAL ONLY: a dashboard refund's stand-in -- the fake order's refunded total, then the webhook path. */
    public Completion fakeRefund(final String orderRef, final long cents) {
        if (!LocalMode.isLocal()) {
            return Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        final String paymentId = FakeProcessor.refund(orderRef, cents);
        return (paymentId == null) ? Completion.of("notfound", Text.get("api.payments.unknownPayment"))
                : refundFromWebhook(paymentId);
    }

    /** LOCAL ONLY: the fake checkout's "settle" -- the stand-in for Stripe's webhook finishing the payment. */
    public Completion fakeSettle(final String orderRef) {
        if (!LocalMode.isLocal()) {
            return Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        final String paymentId = FakeProcessor.settle(orderRef);
        return (paymentId == null) ? Completion.of("notfound", Text.get("api.payments.unknownPayment"))
                : completeFromWebhook(paymentId);
    }

    // ------------------------------------------------------------------ reconciliation (site admin)

    /**
     * Non-terminal, non-sandbox payments -- the money that may still be owed a ledger row -- of the
     * organizations the SITE this request is for lists ({@code ListingScope.reaches} on the payment's org;
     * an org's own payments reconcile on its own host, a hosted org's never on the shared one).
     */
    public List<Payment> getOpenPayments() {
        if (!caller().isSiteAdmin()) {
            return List.of();
        }
        return DAO.getInstance().getAllPayments().stream()
                .filter(Payment::isOpen)
                .filter(payment -> !payment.isSandbox())
                .filter(payment -> ListingScope.reachable(payment.getOrgId()))
                .sorted(Comparator.comparing(Payment::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    /** The reconciliation "finish this payment" button: capture if needed, then record. Site admin only. */
    public Completion adminComplete(final String paymentId) {
        final Caller current = caller();
        if (!current.isSiteAdmin()) {
            return Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null) {
            return Completion.of("notfound", Text.get("api.payments.unknownPayment"));
        }
        return complete(payment, null, current, Door.ADMIN);
    }

    /**
     * The reconciliation "abandon" button for a CREATED payment the payer walked away from: an inline intent
     * never expires on its own, so this cancels it at the processor and marks the row CANCELLED. Site admin
     * only; refuses anything but CREATED (CAPTURED money is finished, never abandoned), and a CREATED payment
     * the processor is settling or already holds ({@link #giveUp}).
     */
    public boolean abandon(final String paymentId) {
        final Caller current = caller();
        if (!current.isSiteAdmin()) {
            return fail(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.paymentCommands.abandonSiteAdminOnly"));
        }
        final Payment payment = DAO.getInstance().getPayment(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != Payment.Status.CREATED) {
            return fail(Text.get("feedback.paymentCommands.notAbandoned"),
                    Text.get("feedback.paymentCommands.abandonCreatedOnly"));
        }
        return giveUp(payment, current, "Payment abandoned by " + current.auditActor().email());
    }

    // ------------------------------------------------------------------ helpers

    /** {@code reason} is the audit line's, stored in English; {@code detail} is what the payer reads. */
    private Start startFailed(final Payment payment, final Caller current, final String reason,
            final String detail) {
        payment.setStatus(Payment.Status.FAILED);
        try {
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
            givenUp(payment);
        } catch (final RuntimeException | IOException ex) {
            log.warn("Unable to mark payment {} failed", payment.getPaymentId(), ex);
        }
        audit.payment(payment, false, sandboxTag(payment) + "Order creation failed: " + reason,
                current.auditActor());
        fail(Text.get("feedback.paymentCommands.notStarted"), detail);
        return null;
    }

    private void markFailed(final Payment payment, final Caller current, final String reason) {
        payment.setStatus(Payment.Status.FAILED);
        try {
            DAO.getInstance().transitionPayment(payment, Payment.Status.CREATED);
            givenUp(payment);
        } catch (final RuntimeException | IOException ex) {
            log.warn("Unable to mark payment {} failed", payment.getPaymentId(), ex);
        }
        audit.payment(payment, false, sandboxTag(payment) + reason, current.auditActor());
    }

    private Completion recordedOutcome(final Payment payment, final String message) {
        final Completion completion = Completion.of(payment.isSandbox() ? "sandbox" : "recorded", message);
        if (payment.isSandbox()) {
            final PaymentProcessorConfig config = configOf(payment);
            final List<PaymentRecorder.Line> lines = recorder.computeLines(payment, orgNameOf(payment),
                    displayNameOf(config));
            // A row on any trip but the payment's own names its trip, so the dry run shows which books it lands on.
            final boolean severalTrips = lines.stream()
                    .anyMatch(line -> !Objects.equals(line.tripId(), payment.getTripId()));
            completion.dryRunLines = lines.stream()
                    .map(line -> (severalTrips ? PaymentMailer.tripTitleOf(line.tripId()) + ": " : "")
                            + MoneyMath.formatCents(line.amountCents()) + " (" + line.txType() + ") "
                            + line.description())
                    .toList();
        }
        return completion;
    }

    /**
     * Whether a traveler's payment for this trip would move real money: its processor is enabled and in LIVE mode.
     * The pages word their dry-run switch by it, since under a SANDBOX-mode processor a traveler's payment is
     * recorded for real yet paid with the test keys ({@code KeySet}).
     */
    public boolean processorLive(final Trip trip) {
        return isLive(processorConfigFor(trip));
    }

    /** The one rule for "a payment through this config moves real money": a config in LIVE mode. Null: none. */
    static boolean isLive(final PaymentProcessorConfig config) {
        return config != null && config.getMode() == PaymentProcessorConfig.ProcessorMode.LIVE;
    }

    /** The processor config a payment for this trip would use, or null when it takes no payments. */
    PaymentProcessorConfig processorConfigFor(final Trip trip) {
        return resolveConfig(trip, orgs.effectivePaymentConfig(trip));
    }

    /** The enabled config {@code effective} names for this trip, or null. Package-private: the quote tests' seam. */
    PaymentProcessorConfig resolveConfig(final Trip trip, final TripPaymentConfig effective) {
        if (trip == null || trip.getOrgId() == null || trip.getOrgId().isBlank()
                || !effective.isPayable()) {
            return null;
        }
        final PaymentProcessorConfig config = DAO.getInstance().getPaymentProcessorConfig(
                Organization.Id.from(trip.getOrgId()),
                PaymentProcessorConfig.Id.from(effective.getProcessorConfigId()), Cached.NO).orElse(null);
        return (config == null || !config.isEnabled()) ? null : config;
    }

    /**
     * The trip a payment is for, read fresh, or null: a store order's payment has an organization and NO trip
     * (docs/store.md), and a trip may have been deleted since. THE one read of a payment's trip on the
     * completion paths ({@link #recordNow}, {@link #finalizeRecorded}, the failed-payment mail), so "no trip" is
     * decided in one place and the DAO is never asked for a blank id. Every caller copes with null: the ledger
     * rows then take the payment's own organization, and the mail and push fall back to the organization.
     */
    private static Trip tripOf(final Payment payment) {
        final String tripId = payment.getTripId();
        if (tripId == null || tripId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getTrip(tripId, Cached.NO).orElse(null);
    }

    /**
     * What a payment is for, in the audit trail's fixed English: "trip {id}", or "store order {number}" for an
     * order's payment, which has no trip to name.
     */
    private static String targetOf(final Payment payment) {
        return payment.hasOrder() ? "store order " + payment.getOrder().getOrderNumber()
                : "trip " + payment.getTripId();
    }

    /**
     * What a payment is for, as the reconciliation page's row names it, in the reader's language: the trip's
     * title, or "Store order {number}" for an order's payment (the only place an abandoned or held store payment
     * is visible, since no order exists before it is recorded). Blank for a trip that is gone. An instance
     * method so EL can call it; the page reads this instead of looking the trip up by {@code pmt.tripId}, which
     * is null for an order.
     */
    public String describe(final Payment payment) {
        if (payment == null) {
            return "";
        }
        if (payment.hasOrder()) {
            return Text.get("feedback.paymentCommands.storeOrderLabel", payment.getOrder().getOrderNumber());
        }
        final String tripId = payment.getTripId();
        final Trip trip = tripId == null || tripId.isBlank() ? null
                : DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        return trip == null || trip.getTitle() == null ? "" : trip.getTitle();
    }

    static PaymentProcessorConfig configOf(final Payment payment) {
        if (payment.getOrgId() == null || payment.getProcessorConfigId() == null) {
            return null;
        }
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(payment.getOrgId()),
                PaymentProcessorConfig.Id.from(payment.getProcessorConfigId()), Cached.NO).orElse(null);
    }

    /** The payment's processor as people read it: an offline payment has no config, only its type. */
    static String processorNameOf(final Payment payment, final PaymentProcessorConfig config) {
        return payment.getProcessorType() == ProcessorType.OFFLINE ? ProcessorType.OFFLINE.getLabel()
                : displayNameOf(config);
    }

    /**
     * The payment's processor for a page or an export, in the language of the request. {@link #processorNameOf}
     * stays English because the ledger and the audit trail store what it answers.
     */
    private static String processorDisplayNameOf(final Payment payment) {
        final ProcessorType type = payment.getProcessorType() == ProcessorType.OFFLINE ? ProcessorType.OFFLINE
                : typeOf(configOf(payment));
        return type == null ? Text.get("labels.paymentProcessorUnknown") : type.getDisplayLabel();
    }

    private static ProcessorType typeOf(final PaymentProcessorConfig config) {
        return config == null ? null : config.getType();
    }

    /**
     * How the money arrived, for a Method column: the offline receipt's method and reference ("Check 1042",
     * "Comp", "Free") or the processor's name. The reconciliation page's column; an instance method so EL can call it.
     */
    public String methodOf(final Payment payment) {
        final Payment.OfflineReceipt receipt = payment.getOfflineReceipt();
        return receipt == null ? processorDisplayNameOf(payment) : receipt.summary();
    }

    /** The export's Payment-Method cell: the offline method alone ("Check") or the processor's name. */
    public static String paymentMethodOf(final Payment payment) {
        final Payment.OfflineReceipt receipt = payment.getOfflineReceipt();
        return receipt == null ? processorDisplayNameOf(payment) : receipt.methodLabel();
    }

    /** The export's Payment-Reference cell: the check number, or the processor's capture id; "" when neither. */
    public static String paymentReferenceOf(final Payment payment) {
        final Payment.OfflineReceipt receipt = payment.getOfflineReceipt();
        final String reference = receipt == null ? payment.getCaptureId() : receipt.reference();
        return reference == null ? "" : reference;
    }

    /** The day the money arrived: the receipt's date for an offline payment, else the capture's; null when unknown. */
    public static java.time.LocalDate paymentReceivedOn(final Payment payment) {
        final Payment.OfflineReceipt receipt = payment.getOfflineReceipt();
        if (receipt != null) {
            return receipt.receivedOn();
        }
        return payment.getCapturedAt() == null ? null : payment.getCapturedAt().toLocalDate();
    }

    /**
     * One line saying how a registration was paid, for the breakdown dialog: "Check 1042, received 10/30/2026" for
     * an offline payment, "Stripe (id #pi_123), 10/30/2026" for a processor's.
     */
    public static String paidWith(final Payment payment) {
        final Payment.OfflineReceipt receipt = payment.getOfflineReceipt();
        if (receipt != null) {
            return receipt.describe();
        }
        final java.time.LocalDate received = paymentReceivedOn(payment);
        return processorDisplayNameOf(payment)
                + (payment.getCaptureId() == null ? "" : " (id #" + payment.getCaptureId() + ")")
                + (received == null ? "" : ", " + received.format(RECEIVED_DATE));
    }

    static String displayNameOf(final PaymentProcessorConfig config) {
        if (config == null || config.getType() == null) {
            return "the payment processor";
        }
        return config.getType().getLabel();
    }

    private String orgNameOf(final Payment payment) {
        if (payment.getOrgId() == null) {
            return "the organization";
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(payment.getOrgId()), Cached.YES)
                .map(Organization::getName).orElse("the organization");
    }

    /**
     * The address that gets the internal copy of this payment's mail (owner, 2026-11-24). A payment that has an
     * organization (its own, else its trip's) copies ONLY that organization's own address, and none when the
     * organization has not set one: it never falls back to the site's value, which is a mailbox that
     * organization did not choose. The site's value serves only a legacy payment with no organization at all.
     * An organization whose row does not answer gets no copy either: the site's mailbox may be another tenant's.
     * Never the plain ladder read: that answers for the site the request is on, and a webhook or an admin's
     * Finish on another host is not the payment's.
     */
    private String notifyEmail(final Payment payment, final Trip trip) {
        return orgNotifyEmail(PaymentMailer.orgOf(payment, trip));
    }

    /**
     * {@link #notifyEmail}'s rule for an organization already in hand: its OWN payment notify address, blank
     * when it has set none or its row does not answer, and the site's value only for no organization at all.
     * Public and static for the store's mail ({@code pay/StoreMailer}), whose payments have an organization and
     * no trip: one spelling of the owner's rule, so a store order can never copy another tenant's mailbox.
     */
    public static String orgNotifyEmail(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return new ConfigCommands().siteString(KnownSettings.PAYMENT_NOTIFY_EMAIL);
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                .map(owner -> owner.settingOverride(KnownSettings.PAYMENT_NOTIFY_EMAIL.getName())).orElse("");
    }

    /**
     * Allocations from per-trip amounts; null (with a growl) when anything is invalid. The start's trip keeps the
     * allocation's trip null (the payment's own, exactly as a one-trip payment stores it); another trip must be one
     * the payer's form offers that person now ({@link #payForm}, read fresh: an amount due on the same
     * organization's books, paid together). Sorted by trip (the own trip first), then person: deterministic.
     */
    private List<Payment.Allocation> parseTripAllocations(final Person payer, final Trip trip,
            final PaymentProcessorConfig config, final TripPaymentConfig effective,
            final Map<String, Map<String, Object>> tripAmounts) {
        final Map<String, List<Payment.Allocation>> parsed = new LinkedHashMap<>();
        for (final Map.Entry<String, Map<String, Object>> entry
                : (tripAmounts == null ? Map.<String, Map<String, Object>>of() : tripAmounts).entrySet()) {
            final List<Payment.Allocation> allocations = parseAllocations(payer, entry.getValue());
            if (allocations == null) {
                return null;    // parseAllocations already growled
            }
            parsed.put(entry.getKey(), allocations);
        }
        final List<String> otherPayers = parsed.entrySet().stream()
                .filter(entry -> !trip.getId().equals(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream())
                .map(allocation -> allocation.getPersonId().getValue())
                .distinct().toList();
        final Map<String, List<LedgerCommands.PayTrip>> offered = otherPayers.isEmpty() ? Map.of()
                : ledger().payTrips(otherPayers, trip.getOrgId(), trip);
        final List<Payment.Allocation> allocations = new ArrayList<>();
        for (final Map.Entry<String, List<Payment.Allocation>> entry : parsed.entrySet()) {
            final String tripId = entry.getKey();
            if (trip.getId().equals(tripId)) {
                allocations.addAll(entry.getValue());
                continue;
            }
            if (entry.getValue().isEmpty()) {
                continue;
            }
            if (!paidTogether(trip, config, effective, tripId)
                    || !entry.getValue().stream().allMatch(offeredIn(offered, tripId))) {
                fail(Text.get("feedback.paymentCommands.tripNotPayableHere"),
                        Text.get("feedback.paymentCommands.tripNotPayableHereDetail"));
                return null;
            }
            entry.getValue().stream().map(allocation -> new Payment.Allocation(allocation.getPersonId(),
                    allocation.getAmountCents(), tripId)).forEach(allocations::add);
        }
        allocations.sort(Comparator.comparing(PaymentCommands::tripSortKey)
                .thenComparing(allocation -> allocation.getPersonId().getValue()));
        return allocations;
    }

    /** The start's own trip (a null trip id) sorts first, then the others by id. */
    private static String tripSortKey(final Payment.Allocation allocation) {
        return allocation.getTripId() == null ? "" : allocation.getTripId();
    }

    /** Whether an allocation's person is offered {@code tripId} on the payment page ({@link #payForm}). */
    private static Predicate<Payment.Allocation> offeredIn(final Map<String, List<LedgerCommands.PayTrip>> offered,
            final String tripId) {
        return allocation -> offered.getOrDefault(allocation.getPersonId().getValue(), List.of()).stream()
                .anyMatch(payTrip -> payTrip.tripId().equals(tripId));
    }

    /** Allocations from the page's id->text map; null (with a growl) when anything is invalid. */
    private List<Payment.Allocation> parseAllocations(final Person payer,
            final Map<String, Object> rawAmounts) {
        final List<Payment.Allocation> allocations = new ArrayList<>();
        if (rawAmounts == null) {
            return allocations;
        }
        final PersonCommands people = PersonCommands.getPersonCommands();
        for (final Map.Entry<String, Object> entry : rawAmounts.entrySet()) {
            final long cents = parseStrict(entry.getValue());
            if (cents < 0) {
                fail(Text.get("feedback.paymentCommands.badAmount"),
                        Text.get("feedback.paymentCommands.badTravelerAmount", String.valueOf(entry.getValue())));
                return null;
            }
            if (cents == 0) {
                continue;
            }
            final Person.Id target = Person.Id.from(entry.getKey());
            if (!people.canAccessUserId(payer, target)) {
                fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.paymentCommands.payOwnFamilyOnly"));
                return null;
            }
            allocations.add(new Payment.Allocation(target, cents));
        }
        allocations.sort(Comparator.comparing(allocation -> allocation.getPersonId().getValue()));
        return allocations;
    }

    private long sumAmounts(final Map<String, Object> rawAmounts) {
        if (rawAmounts == null) {
            return 0L;
        }
        return rawAmounts.values().stream().mapToLong(this::parseLenient).sum();
    }

    /** Quote-path parse: garbage counts as zero so a half-typed number never breaks the live totals. */
    private long parseLenient(final Object raw) {
        final long parsed = parseStrict(raw);
        return Math.max(parsed, 0L);
    }

    /** Start-path parse: -1 flags garbage so the submit refuses instead of guessing. */
    private long parseStrict(final Object raw) {
        if (raw == null) {
            return 0L;
        }
        final String text = String.valueOf(raw).trim().replace("$", "").replace(",", "");
        if (text.isEmpty()) {
            return 0L;
        }
        try {
            return MoneyMath.toCents(new BigDecimal(text));
        } catch (final RuntimeException ex) {
            return -1L;
        }
    }

    private String sandboxTag(final Payment payment) {
        return payment.isSandbox() ? "[SANDBOX] " : "";
    }

    private Caller caller() {
        return callerSource.get();
    }

    private Person currentPerson() {
        return caller().person(Cached.NO);
    }

    private boolean fail(final String summary, final String detail) {
        return PageFeedback.refuse(summary, detail);
    }

    private <T> T failNull(final String summary, final String detail) {
        fail(summary, detail);
        return null;
    }

    // ------------------------------------------------------------------ page-facing value types

    /** Live totals for the page (plain getters, not a record: JSFT EL reads bean properties). */
    @Getter
    public static final class Quote implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        private long creditCents;
        private long creditFeeCents;
        private long donationCents;
        private long donationFeeCents;
        private long totalCents;
        private boolean payerPays;
        private boolean payable;
        private String processorLabel = "";
        /** {@link #processorLive(Trip)} for the config this quote resolved, so a client needs no second read. */
        private boolean processorLive;

        public String getCreditFeeFormatted() {
            return MoneyMath.formatCents(creditFeeCents);
        }

        public String getDonationFeeFormatted() {
            return MoneyMath.formatCents(donationFeeCents);
        }

        public String getTotalFormatted() {
            return MoneyMath.formatCents(totalCents);
        }
    }

    /**
     * How a started payment is completed: {@code approvalUrl} to redirect to (PayPal, the fake checkout), or
     * {@code clientSecret} + {@code publishableKey} for an inline form (Stripe's Payment Element on the page,
     * PaymentSheet in the apps; {@code scriptUrl} is the browser script that mounts it, null = the local
     * fake). Scalars only, so the page may park them in its view.
     */
    @Getter
    public static final class Start implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        private String paymentId;
        private String approvalUrl;
        private String publishableKey;
        private String clientSecret;
        private String scriptUrl;
        private String merchantName;
        private String payerEmail;
        private long totalCents;
        /** Whether the payer covers fees -- the page offers method-aware re-pricing only then. */
        private boolean payerPays;
        /**
         * For an inline form, the method types the processor allows and those with a price of their own
         * ({@link PricedMethod}), comma-joined: scalars, since the class is parked in views. Null otherwise.
         */
        private String allowedTypes;
        private String ownPricedTypes;
        /**
         * What the processor itself says it offers for this payment (Stripe's computed {@code payment_method_types}),
         * comma-joined; null when it did not say. Step 1's rows ({@link PayMethods#choices}).
         */
        private String offeredTypes;
        /** The fee the payer pays on top (none when the organization covers it): step 2's "Paying by Bank, fee $X". */
        private long feeCents;

        static Start of(final Payment payment, final PaymentProcessor.CreatedOrder order,
                final String merchantName, final String payerEmail, final PaymentProcessorConfig config) {
            final Start start = new Start();
            start.paymentId = payment.getPaymentId();
            start.approvalUrl = order.approvalUrl();
            if (order.isInline()) {
                start.publishableKey = order.inline().publishableKey();
                start.clientSecret = order.inline().clientSecret();
                start.scriptUrl = order.inline().scriptUrl();
                // The payment's own list: once the payer picks on step 1 it offers only that method (PayMethods).
                final List<String> allowed = payment.getAllowedMethodTypes() == null
                        ? PricedMethod.allowedTypes() : payment.getAllowedMethodTypes();
                start.allowedTypes = String.join(",", allowed);
                start.ownPricedTypes = String.join(",", PricedMethod.ownPricedTypes().stream()
                        .filter(allowed::contains).toList());
                final List<String> offered = order.inline().offeredTypes();
                start.offeredTypes = offered == null ? null : String.join(",", offered);
            }
            start.merchantName = merchantName;
            start.payerEmail = payerEmail;
            start.totalCents = payment.getTotalChargedCents();
            start.payerPays = payment.isPayerPaysFee();
            start.feeCents = start.payerPays ? payment.getCreditFeeCents() : 0L;
            return start;
        }

        /**
         * The start of a payment that was FINISHED as it started: a store order that cost nothing, recorded at
         * once along the offline path (docs/store.md). It carries the payment's id and neither a redirect nor an
         * inline form ({@link #isAlreadyComplete}); the page goes straight to its own return address, whose
         * completion door answers the recorded outcome. No field is added for it: the class is parked in views.
         */
        static Start completed(final Payment payment, final String merchantName, final String payerEmail) {
            final Start start = new Start();
            start.paymentId = payment.getPaymentId();
            start.merchantName = merchantName;
            start.payerEmail = payerEmail;
            start.totalCents = payment.getTotalChargedCents();
            return start;
        }

        public boolean isInline() {
            return clientSecret != null;
        }

        /** Whether nothing is left for the payer to do: no approval page to open and no form to confirm. */
        public boolean isAlreadyComplete() {
            return paymentId != null && approvalUrl == null && clientSecret == null;
        }

        public String getTotalFormatted() {
            return MoneyMath.formatCents(totalCents);
        }

        /** The payer's fee, formatted; "" when the organization covers fees (step 2 then shows no fee). */
        public String getFeeFormatted() {
            return payerPays ? MoneyMath.formatCents(feeCents) : "";
        }
    }

    /**
     * The answer to a method pick inside the inline form: the payment's (possibly re-priced) fee and total,
     * whether anything changed, and the one method the total is priced for ({@code Payment.pricedForMethod}, null
     * for the card estimate). The page keeps Pay off while that is a bank debit and another method is picked: a
     * refused re-price answers here unchanged, and a card paying that total would be held at capture. Returned
     * over REST only (the page's script reads it), so a record.
     */
    public record Reprice(String paymentId, long creditFeeCents, long totalCents, String totalFormatted,
            boolean changed, String pricedForMethod, boolean allowed) {
        static Reprice of(final Payment payment, final boolean changed) {
            return new Reprice(payment.getPaymentId(), payerFeeOf(payment), payment.getTotalChargedCents(),
                    MoneyMath.formatCents(payment.getTotalChargedCents()), changed, payment.getPricedForMethod(), true);
        }

        /** A pick of a method the payment's processor does not allow: nothing moves, and the payer picks another. */
        static Reprice refused(final Payment payment) {
            return new Reprice(payment.getPaymentId(), payerFeeOf(payment), payment.getTotalChargedCents(),
                    MoneyMath.formatCents(payment.getTotalChargedCents()), false, payment.getPricedForMethod(), false);
        }

        /**
         * The fee the PAYER pays on top, which the apps show as their "Processing fee" line: none when the
         * organization covers it (all fees, or a bank debit's on a trip that covers that one), though the payment
         * stores its fee either way.
         */
        private static long payerFeeOf(final Payment payment) {
            return payment.isPayerPaysFee() ? payment.getCreditFeeCents() : 0L;
        }
    }

    /**
     * A completion outcome for the page/REST: a status keyword, a message, sandbox dry-run lines, and for a
     * pending outcome the processor's reference to the in-flight payment (the fake checkout's settle link
     * needs it; a real one shows it to the payer).
     */
    @Getter
    public static final class Completion implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        private String status;
        private String message;
        private List<String> dryRunLines = List.of();
        private String reference;
        /** Set by {@link #recordOffline}: the payment entered, and how it was received (echoed by REST). */
        private String paymentId;
        private Payment.OfflineReceipt offline;
        /**
         * What the payer sees (docs/payments.md, "After a payment attempt"): finer than {@link #status}, which keeps
         * its wire values for the apps. One of {@link PaymentResults}' KIND constants.
         */
        private String kind;
        /** The processor's next step for the payer, read fresh at this capture: never stored anywhere. */
        private String verifyUrl;
        private LocalDate depositsBy;
        private String microdepositType;
        private String declineMessage;
        /** The payer's words, filled for the payer's own door by {@link PaymentResults#describe}. */
        private String headline;
        private String body;
        private String next;
        /** When the payment was started, as an ISO instant (for the page's local-time script and REST). */
        private String startedAt;
        /** The same moment in words, in the site's zone, for a reader without the script. */
        private String startedText;
        /** When a finished payment went on the balance, as an ISO instant; null while it is on its way. */
        private String paidAt;
        /** The same moment in words, like {@link #startedText}. */
        private String paidText;
        private String amountFormatted;
        private String orgName;
        private String tripId;
        /**
         * The trips one title each (2026-12, the apps' receipt), and the ONE copy: the page's joined line is derived
         * ({@link #getTripTitles}), since a title may hold a comma and the line cannot be split back. Null in a
         * stream written before the field existed; read it through the getter.
         */
        private List<String> tripTitleList = List.of();
        /** A registration checkout's payment (docs/checkout.md): its result also says who it registered. */
        private boolean checkout;
        private String processorName;
        /** What paid, as the processor reported it at capture; null when it is not known (an older payment). */
        private Payment.PaidBy paidBy;
        /** {@link #paidBy} in the reader's words ("Visa ending in 4242"); null when there is none to show. */
        private String paymentMethodLabel;
        /** Whether the payment's mail (the confirmation, or the failure notice) will really be sent. */
        private boolean mailExpected;
        private List<Step> steps = List.of();
        /** Recorded by an EARLIER visit (or the webhook): its receipt went out then, not now. */
        private boolean recordedBefore;
        /** Why a cancel the payer asked for did not happen, said on the result itself; null otherwise. */
        private String cancelRefused;
        /** The organization's contact address for payment and refund questions; null when it has none. */
        private String orgContactEmail;

        static Completion of(final String status, final String message) {
            final Completion completion = new Completion();
            completion.status = status;
            completion.message = message;
            completion.kind = PaymentResults.kindOf(status);
            return completion;
        }

        /** The finer kind (see {@link #kind}); the status is unchanged. */
        Completion as(final String newKind) {
            this.kind = newKind;
            return this;
        }

        /** The step the processor says the payer owes (a bank verification, a decline's words). */
        Completion withNext(final PaymentProcessor.NextStep step) {
            if (step != null) {
                this.verifyUrl = step.url();
                this.depositsBy = step.depositsBy();
                this.microdepositType = step.microdepositType();
                this.declineMessage = step.declineMessage();
            }
            return this;
        }

        /** Marks a recorded outcome as recorded before this visit. */
        Completion recordedEarlier() {
            this.recordedBefore = true;
            return this;
        }

        /** Names where payment and refund questions go. */
        Completion contactAt(final String email) {
            this.orgContactEmail = email;
            return this;
        }

        /** Names what paid, in the request's language ({@link PaymentMethods#label}). */
        Completion paidWith(final Payment.PaidBy what) {
            this.paidBy = what;
            this.paymentMethodLabel = PaymentMethods.label(what, RequestContext.currentLocale());
            return this;
        }

        /** Says why the cancel the payer asked for did not happen. */
        Completion cancelRefused(final String reason) {
            this.cancelRefused = reason;
            return this;
        }

        /** The state chip's PrimeFaces severity for this outcome ({@link PaymentResults#severityOf}). */
        public String getChipSeverity() {
            return PaymentResults.severityOf(kind);
        }

        /** Whether the payment owes the payer's bank verification. */
        public boolean isVerifyBank() {
            return PaymentResults.VERIFY_BANK.equals(kind);
        }

        Completion withReference(final Payment payment) {
            this.reference = payment.getOrderRef();
            return this;
        }

        Completion withOffline(final Payment payment) {
            this.paymentId = payment.getPaymentId();
            this.offline = payment.getOfflineReceipt();
            this.checkout = payment.hasCheckout();
            return this;
        }

        /** {@link #tripTitleList}, never null (a session may hold an outcome written before it existed). */
        public List<String> getTripTitleList() {
            return tripTitleList == null ? List.of() : tripTitleList;
        }

        /** The trips in one line, as the page and the receipt print them. */
        public String getTripTitles() {
            return String.join(", ", getTripTitleList());
        }

        void describe(final Payment payment, final String newHeadline, final String newBody, final String newNext,
                final List<Step> newSteps) {
            this.paymentId = payment.getPaymentId();
            this.tripId = payment.getTripId();
            this.checkout = payment.hasCheckout();
            this.headline = newHeadline;
            this.body = newBody;
            this.next = newNext;
            this.steps = List.copyOf(newSteps);
        }

        void paid(final String newPaidAt, final String newPaidText) {
            this.paidAt = newPaidAt;
            this.paidText = newPaidText;
        }

        void facts(final String newStartedAt, final String newStartedText, final String newAmount,
                final String newOrgName, final List<String> newTripTitles, final String newProcessorName,
                final boolean newMailExpected) {
            this.startedAt = newStartedAt;
            this.startedText = newStartedText;
            this.amountFormatted = newAmount;
            this.orgName = newOrgName;
            this.tripTitleList = List.copyOf(newTripTitles);
            this.processorName = newProcessorName;
            this.mailExpected = newMailExpected;
        }
    }

    /**
     * One step of the payer's timeline: its words, an optional detail (a date, "up to 4 business days"), where it
     * stands: {@code done}, {@code current}, {@code todo} or {@code failed}, and for a step that names a moment,
     * that moment as an ISO instant ({@code at}): the page then prints the detail as a {@code time} that
     * localTime.js rewrites in the reader's clock, as it does the receipt's own time.
     */
    public record Step(String label, String detail, String state, String at) implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        /** A step with no moment of its own. */
        public Step(final String label, final String detail, final String state) {
            this(label, detail, state, null);
        }
    }
}
