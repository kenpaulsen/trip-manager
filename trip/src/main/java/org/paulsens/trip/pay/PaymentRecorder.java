package org.paulsens.trip.pay;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.TransactionsCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.Util;

/**
 * Turns a CAPTURED {@link Payment} into ledger {@link Transaction}s -- the exact user-locked spec of
 * 2026-08-17. Entered amounts are the amounts credited; fees ride in DESCRIPTIONS, never as separate fee
 * transactions:
 *
 * <ul>
 *   <li>Two or more EQUAL credits &rarr; ONE SHARED group (groupId {@code {paymentId}-pay}, amount = the
 *       credit total; the existing read-time division shows each member their share). Unequal credits &rarr;
 *       one plain row each ({@code {paymentId}-pay-{personId}}); a single credit &rarr; one plain row.</li>
 *   <li>A donation adds TWO rows on the payer: {@code +D} (txType Payment, "before $X fee") and {@code -D}
 *       (txType Donation, "Thank you for your donation to {org}!") -- visible, balance-neutral.</li>
 *   <li>Every row's description carries the processor's CAPTURE ID (the id searchable in the processor's
 *       own console) and is stamped with the payment's org.</li>
 *   <li>A store order's payment (docs/store.md) has no trip: its rows take the payment's own organization, are
 *       bound to nothing and carry the order's id ({@code Transaction.storeOrderId}).</li>
 *   <li>A payment for SEVERAL trips (2026-12, per-trip amounts on the payment page; {@code Payment.Allocation#tripId})
 *       applies the rules above to each trip's credits on their own, each trip's rows bound to that trip and
 *       stamped with its organization. The ONE processor fee is split across the trips by the credit each took
 *       ({@link MoneyMath#apportion}, never a penny lost or added), and each trip's rows name that trip's share.
 *       The payment's own trip keeps the ids a one-trip payment has; another trip's ids carry it:
 *       {@code {paymentId}-t-{tripId}-pay}. The donation stays on the payment's own trip.</li>
 * </ul>
 *
 * <p>Transaction/group ids derive from the paymentId, so re-recording after a crash UPDATES the same rows --
 * never duplicates (the reconciliation "Retry recording" button depends on this). A SANDBOX payment computes
 * the same lines but writes nothing: the lines themselves are the "would have created" answer.
 */
@Slf4j
public class PaymentRecorder {
    /**
     * The shape of every row id this recorder writes: the payment's id (a UUID) and one of the deterministic
     * suffixes. Store rows ({@code -bill}, {@code -billrefund}) are written by {@code Bills}, not here.
     */
    private static final Pattern ROW_ID = Pattern.compile(
            "^([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"
                    + "(?:-pay(?:-.+)?|-don|-donx|-refund|-t-.+-(?:pay(?:-.+)?|refund))$");

    /**
     * The payment a ledger row id was written for, or null for an id this recorder never writes (a row entered by
     * hand). Only the shape is checked here; the caller asks the store whether that payment exists.
     */
    public static String paymentIdOfRow(final String txId) {
        if (txId == null) {
            return null;
        }
        final Matcher match = ROW_ID.matcher(txId);
        return match.matches() ? match.group(1) : null;
    }

    private final TransactionsCommands txCmds;
    private final Function<Person.Id, String> names;

    public PaymentRecorder() {
        this(new TransactionsCommands(), PaymentRecorder::preferredName);
    }

    /** Test seam: ledger writer + name resolver handed in. */
    public PaymentRecorder(final TransactionsCommands txCmds, final Function<Person.Id, String> names) {
        this.txCmds = txCmds;
        this.names = names;
    }

    /**
     * One ledger row this payment produces (or would produce, in sandbox). {@code tripId} is the trip the row is
     * bound to (null for a store order's); {@code members} are the people of a SHARED_CREDIT group, else empty.
     */
    public record Line(Kind kind, Person.Id userId, String txOrGroupId, long amountCents,
            Transaction.TransactionType txType, String description, String tripId, List<Person.Id> members) {
        public enum Kind {
            SHARED_CREDIT, CREDIT, DONATION, DONATION_OFFSET, REFUND
        }

        /** A row bound to {@code tripId} that is not a SHARED group. */
        public Line(final Kind kind, final Person.Id userId, final String txOrGroupId, final long amountCents,
                final Transaction.TransactionType txType, final String description, final String tripId) {
            this(kind, userId, txOrGroupId, amountCents, txType, description, tripId, List.of());
        }
    }

    /**
     * One trip's part of a payment: its credits (as entered), their total, its share of the quoted processor fee, and
     * its share of the payment's fee shortfall ({@code Payment.feeShortfallCents}: what the processor's actual fee
     * took beyond the quote when the payer covers fees), which comes off this part's credits.
     */
    private record TripPart(String tripId, String idPrefix, List<Payment.Allocation> credits, long creditCents,
            long feeCents, long shortCents) {
        /** What this part credits: the entered credits less its share of the shortfall. */
        long creditedCents() {
            return creditCents - shortCents;
        }
    }

    /** The applied outcome: the computed lines, and the row ids actually written (empty for sandbox). */
    public record Result(List<Line> lines, List<String> txIds, boolean applied) {
    }

    /**
     * Computes the exact rows for this payment -- pure, and the golden-example unit test's subject. The
     * payment must already carry its capture id.
     */
    public List<Line> computeLines(final Payment payment, final String orgName, final String processorName) {
        final List<TripPart> parts = tripParts(payment);
        final List<Line> lines = new ArrayList<>();
        for (final TripPart part : parts) {
            creditLines(lines, payment, part, parts.size(), orgName, processorName);
        }
        if (payment.getDonationCents() > 0) {
            donationLines(lines, payment, orgName, processorName);
        }
        return lines;
    }

    /**
     * Applies the lines (idempotently) unless the payment is sandbox, in which case the lines are returned
     * unapplied as the dry-run summary. Throws {@link IllegalStateException} when a live write fails --
     * money has moved by now, so the caller must keep the payment in CAPTURED and surface the problem.
     */
    public Result record(final Payment payment, final String orgName, final String processorName) {
        final List<Line> lines = computeLines(payment, orgName, processorName);
        if (payment.isSandbox()) {
            return new Result(lines, List.of(), false);
        }
        final List<String> txIds = new ArrayList<>();
        for (final Line line : lines) {
            if (line.kind() == Line.Kind.SHARED_CREDIT) {
                txIds.addAll(applySharedLine(payment, line));
            } else {
                txIds.add(applyPlainLine(payment, line));
            }
        }
        return new Result(lines, txIds, true);
    }

    /**
     * The ledger row for money the processor sent BACK: one row per payment, {@code {paymentId}-refund},
     * on the PAYER (whose card or account was refunded). A second partial refund, or a re-delivered event,
     * rewrites the same row with the new total -- idempotent like every other row here, and the ledger never
     * grows a second refund line. The original credit rows stay as written (money rows are never destroyed);
     * the refund row is what brings the balance back. Multi-person payments refund the payer too: the
     * processor returned the money to the one card, and splitting a refund across travelers is the
     * organization's call to make by hand.
     *
     * <p><b>The amount is the refund, credits first, capped at what the payment credited</b> (owner's decision,
     * 2026-11-12). The processor's cumulative figure is of the GROSS charge, which also carried the payer-paid
     * fee (never a ledger row) and the donation (a +D / -D pair, balance-neutral). Taking the gross back left a
     * fully refunded payer owing the fee and the donation, money they never owed. So a refund comes off the
     * credit until the credit is gone and no further: the description still names everything the processor
     * returned, and says how much of it was ever on this account.
     */
    public Line refundLine(final Payment payment, final long refundedCents, final String orgName,
            final String processorName) {
        return refundLines(payment, refundedCents, orgName, processorName).get(0);
    }

    /**
     * The refund rows: {@link #refundLine}'s one row for a payment of one trip. A payment for several trips
     * (2026-12) takes its refund back from each trip in proportion to the credit that trip took
     * ({@link MoneyMath#apportion}: the parts always add up to the whole), one row per trip, on the payer, bound to
     * that trip: {@code {paymentId}-refund} on the payment's own trip and {@code {paymentId}-t-{tripId}-refund} on
     * each other. Every row is recomputed from the cumulative figure on every pass, a trip whose share is zero
     * included, so a second refund, a reversed one or a lost race's repair rewrites all of them consistently.
     */
    public List<Line> refundLines(final Payment payment, final long refundedCents, final String orgName,
            final String processorName) {
        final StringBuilder description = new StringBuilder(processorName)
                .append(" (id #").append(payment.getCaptureId()).append(") Refund of ")
                .append(MoneyMath.formatCents(refundedCents));
        if (refundedCents == 0L) {
            // A refund the processor later reversed (a failed bank refund): the row stays, at zero, so the
            // ledger shows what happened rather than silently losing a line someone may have seen.
            description.append(" (the refund was reversed by the processor)");
        } else if (refundedCents < payment.getCapturedGrossCents()) {
            description.append(" (partial, of the ").append(MoneyMath.formatCents(payment.getCapturedGrossCents()))
                    .append(" payment)");
        }
        description.append(" from ").append(orgName);
        final long takenBack = Math.min(refundedCents, payment.getCreditedCents());
        if (takenBack < refundedCents) {
            description.append(" (").append(MoneyMath.formatCents(takenBack))
                    .append(" of it had been credited to this account; ").append(neverCredited(payment))
                    .append(" never ").append(neverCreditedIsPlural(payment) ? "were" : "was").append(')');
        }
        final List<TripPart> parts = tripParts(payment);
        if (parts.size() <= 1) {
            // One trip paid: the refund comes back from THAT trip, which is not the payment's own when the page's
            // trip took nothing (its ids then carry the trip, as its credit's do). No credit at all: the own trip.
            final String tripId = parts.isEmpty() ? payment.getTripId() : parts.get(0).tripId();
            final String prefix = parts.isEmpty() ? payment.getPaymentId() : parts.get(0).idPrefix();
            return List.of(new Line(Line.Kind.REFUND, payment.getPayerId(), prefix + "-refund", -takenBack,
                    Transaction.TransactionType.Payment, description.toString(), tripId));
        }
        final long[] shares = MoneyMath.apportion(takenBack,
                parts.stream().mapToLong(TripPart::creditedCents).toArray());
        final List<Line> lines = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            lines.add(new Line(Line.Kind.REFUND, payment.getPayerId(), parts.get(i).idPrefix() + "-refund",
                    -shares[i], Transaction.TransactionType.Payment, description + "; this trip's share "
                            + MoneyMath.formatCents(shares[i]), parts.get(i).tripId()));
        }
        return lines;
    }

    /** The parts of a charge that are never a credit on anyone's account, as this payment had them. */
    private static String neverCredited(final Payment payment) {
        final boolean fee = payment.isPayerPaysFee() && payment.getCreditFeeCents() > 0;
        final boolean donation = payment.getDonationCents() > 0;
        if (fee && donation) {
            return "the processing fee and the donation";
        }
        if (donation) {
            return "the donation";
        }
        return fee ? "the processing fee" : "the rest";
    }

    private static boolean neverCreditedIsPlural(final Payment payment) {
        return payment.isPayerPaysFee() && payment.getCreditFeeCents() > 0 && payment.getDonationCents() > 0;
    }

    /**
     * Writes (or rewrites) the refund row(s) ({@link #refundLines}); answers their transaction ids, or an empty list
     * for a sandbox payment, which computes the lines and writes nothing. Throws {@link IllegalStateException}
     * when a write fails.
     */
    public List<String> recordRefund(final Payment payment, final long refundedCents, final String orgName,
            final String processorName) {
        final List<Line> lines = refundLines(payment, refundedCents, orgName, processorName);
        if (payment.isSandbox()) {
            return List.of();
        }
        final List<String> txIds = new ArrayList<>();
        for (final Line line : lines) {
            txIds.add(applyPlainLine(payment, line));
        }
        return txIds;
    }

    // ------------------------------------------------------------------ line computation

    /**
     * The payment's credits grouped by the trip each is for: the payment's own trip first, then the others by
     * trip id (a total order, so two recorders of one payment compute the same rows), each with its share of the
     * one processor fee. Only positive credits count; a payment with none has no parts.
     */
    private static List<TripPart> tripParts(final Payment payment) {
        final Map<String, List<Payment.Allocation>> byTrip = new TreeMap<>();
        final String ownTrip = payment.getTripId();
        final List<Payment.Allocation> own = new ArrayList<>();
        for (final Payment.Allocation allocation : payment.getAllocations()) {
            if (allocation.getAmountCents() <= 0) {
                continue;
            }
            final String tripId = allocation.tripOr(ownTrip);
            if (Objects.equals(tripId, ownTrip)) {
                own.add(allocation);
            } else {
                byTrip.computeIfAbsent(tripId, key -> new ArrayList<>()).add(allocation);
            }
        }
        // One ordered list of (trip, its credits): the own trip first, then the others by id. Weights, fees and
        // parts are all read from it, so they cannot fall out of step.
        final List<Map.Entry<String, List<Payment.Allocation>>> groups = new ArrayList<>();
        if (!own.isEmpty()) {
            groups.add(Map.entry(ownTrip == null ? "" : ownTrip, own));
        }
        // Copies, never the entry set's own objects: a map may reuse them (SpotBugs DMI_ENTRY_SETS_MAY_REUSE...).
        byTrip.forEach((tripId, credits) -> groups.add(Map.entry(tripId, credits)));
        final long[] credits = groups.stream().mapToLong(group -> sumOf(group.getValue())).toArray();
        // No credits (a donation alone) means no parts, and no credit fee to split among them.
        final long[] fees = credits.length == 0 ? credits
                : MoneyMath.apportion(Math.max(0L, payment.getCreditFeeCents()), credits);
        final long[] shorts = credits.length == 0 ? credits
                : MoneyMath.apportion(payment.getCreditTotalCents() - payment.getCreditedCents(), credits);
        final List<TripPart> parts = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            final boolean isOwn = i == 0 && !own.isEmpty();
            final String tripId = isOwn ? ownTrip : groups.get(i).getKey();
            final String prefix = isOwn ? payment.getPaymentId() : payment.getPaymentId() + "-t-" + tripId;
            parts.add(new TripPart(tripId, prefix, groups.get(i).getValue(), credits[i], fees[i], shorts[i]));
        }
        return parts;
    }

    /**
     * {@code feeCents} split across the trips this payment paid, as the credit rows split its quoted fee: trip id
     * &rarr; cents, the payment's own trip first, the parts summing to {@code feeCents} exactly. For the audit
     * trail's line about the processor's ACTUAL fee, which no ledger row carries.
     */
    public static Map<String, Long> feeSharesByTrip(final Payment payment, final long feeCents) {
        final List<TripPart> parts = tripParts(payment);
        final Map<String, Long> shares = new LinkedHashMap<>();
        if (parts.isEmpty()) {
            return shares;
        }
        final long[] split = MoneyMath.apportion(Math.max(0L, feeCents),
                parts.stream().mapToLong(TripPart::creditCents).toArray());
        for (int i = 0; i < parts.size(); i++) {
            shares.put(parts.get(i).tripId(), split[i]);
        }
        return shares;
    }

    /**
     * The payment's allocations as CREDITED: each entered amount less its share of the fee shortfall
     * ({@code Payment.feeShortfallCents}), split as the credit rows split it (by trip, then by person), so what the
     * receipt and the payment lookup list per person adds up to what the ledger holds. The allocations themselves,
     * in their order, when nothing is short; a non-positive allocation is kept as entered.
     */
    public static List<Payment.Allocation> creditedAllocations(final Payment payment) {
        if (payment.getCreditedCents() == payment.getCreditTotalCents()) {
            return payment.getAllocations();
        }
        final Map<Payment.Allocation, Long> shortOf = new IdentityHashMap<>();
        for (final TripPart part : tripParts(payment)) {
            final long[] shorts = MoneyMath.apportion(part.shortCents(),
                    part.credits().stream().mapToLong(Payment.Allocation::getAmountCents).toArray());
            for (int i = 0; i < shorts.length; i++) {
                shortOf.put(part.credits().get(i), shorts[i]);
            }
        }
        return payment.getAllocations().stream().map(allocation -> new Payment.Allocation(allocation.getPersonId(),
                allocation.getAmountCents() - shortOf.getOrDefault(allocation, 0L), allocation.getTripId())).toList();
    }

    private static long sumOf(final List<Payment.Allocation> credits) {
        return credits.stream().mapToLong(Payment.Allocation::getAmountCents).sum();
    }

    /**
     * A trip part's credit rows. Their SHAPE (one shared group, one row, or a row per person) is decided by the credits
     * as entered, and the ids with it, so a shortfall never changes which rows a payment writes; only the amounts
     * carry the part's shortfall, split across the people in proportion to their credits.
     */
    private void creditLines(final List<Line> lines, final Payment payment, final TripPart part, final int tripCount,
            final String orgName, final String processorName) {
        final List<Payment.Allocation> selected = part.credits();
        final String description = creditDescription(payment, part, tripCount, orgName, processorName,
                selected.size() >= 2 ? memberNames(payment, selected) : null);
        final boolean equal = selected.stream()
                .allMatch(allocation -> allocation.getAmountCents() == selected.get(0).getAmountCents());
        final boolean distinct = selected.stream().map(Payment.Allocation::getPersonId).distinct().count()
                == selected.size();
        if (selected.size() >= 2 && equal && distinct) {
            lines.add(new Line(Line.Kind.SHARED_CREDIT, payment.getPayerId(), part.idPrefix() + "-pay",
                    part.creditedCents(), Transaction.TransactionType.Payment, description, part.tripId(),
                    selected.stream().map(Payment.Allocation::getPersonId).toList()));
        } else if (selected.size() == 1) {
            lines.add(new Line(Line.Kind.CREDIT, selected.get(0).getPersonId(), part.idPrefix() + "-pay",
                    part.creditedCents(), Transaction.TransactionType.Payment, description, part.tripId()));
        } else {
            final long[] shorts = MoneyMath.apportion(part.shortCents(),
                    selected.stream().mapToLong(Payment.Allocation::getAmountCents).toArray());
            for (int i = 0; i < selected.size(); i++) {
                final Payment.Allocation allocation = selected.get(i);
                lines.add(new Line(Line.Kind.CREDIT, allocation.getPersonId(),
                        part.idPrefix() + "-pay-" + allocation.getPersonId().getValue(),
                        allocation.getAmountCents() - shorts[i], Transaction.TransactionType.Payment, description,
                        part.tripId()));
            }
        }
    }

    /**
     * The credit rows' description, per the worked example: payer-pays names the CHARGED portion and the
     * fee deducted from nobody's credit ("Payment of $1,500 (minus $75 PayPal fee)"); org-pays names the
     * credit total with the fee commented ("before" wording), never deducted.
     */
    private String creditDescription(final Payment payment, final TripPart part, final int tripCount,
            final String orgName, final String processorName, final String splitWith) {
        final long creditTotal = part.creditCents();
        final long fee = part.feeCents();
        final StringBuilder description = new StringBuilder(processorName)
                .append(" (id #").append(payment.getCaptureId()).append(") Payment of ");
        // A part with a shortfall names the fee even when its quoted share was nothing (a method priced at 0).
        if (payment.isPayerPaysFee() && (fee > 0 || part.shortCents() > 0)) {
            // What was paid, less the fee the processor actually took on it: the quoted fee plus this part's share
            // of any shortfall, so the two figures still explain the row's amount.
            description.append(MoneyMath.formatCents(creditTotal + fee))
                    .append(" (minus ").append(MoneyMath.formatCents(fee + part.shortCents()))
                    .append(' ').append(processorName).append(" fee");
            if (part.shortCents() > 0) {
                description.append(", ").append(MoneyMath.formatCents(part.shortCents()))
                        .append(" more than quoted");
            }
            description.append(')');
        } else if (payment.isCoveredBankPaidOtherwise() && part.shortCents() > 0) {
            description.append(MoneyMath.formatCents(creditTotal)).append(" (minus ")
                    .append(MoneyMath.formatCents(part.shortCents())).append(' ').append(processorName)
                    .append(" fee: not paid from the bank account whose fee ").append(orgName).append(" covers)");
        } else {
            description.append(MoneyMath.formatCents(creditTotal));
            if (fee > 0) {
                description.append(" (").append(orgName).append(" covered the ")
                        .append(MoneyMath.formatCents(fee))
                        .append(' ').append(processorName).append(" fee)");
            }
        }
        description.append(" to ").append(orgName);
        if (splitWith != null) {
            description.append(" split with ").append(splitWith);
        }
        if (tripCount > 1) {
            // A payment for several trips: each trip's rows name that trip's part; this ties them to the one charge.
            final long whole = payment.getCreditTotalCents()
                    + (payment.isPayerPaysFee() ? payment.getCreditFeeCents() : 0L);
            description.append(", part of a ").append(MoneyMath.formatCents(whole)).append(" payment for ")
                    .append(tripCount).append(" trips");
        }
        return description.toString();
    }

    private void donationLines(final List<Line> lines, final Payment payment, final String orgName,
            final String processorName) {
        final StringBuilder plus = new StringBuilder(processorName)
                .append(" (id #").append(payment.getCaptureId()).append(") Payment to ").append(orgName);
        if (payment.getDonationFeeCents() > 0) {
            plus.append(" (before ").append(MoneyMath.formatCents(payment.getDonationFeeCents()))
                    .append(' ').append(processorName).append(" fee)");
        }
        lines.add(new Line(Line.Kind.DONATION, payment.getPayerId(), payment.getPaymentId() + "-don",
                payment.getDonationCents(), Transaction.TransactionType.Payment, plus.toString(), payment.getTripId()));
        lines.add(new Line(Line.Kind.DONATION_OFFSET, payment.getPayerId(),
                payment.getPaymentId() + "-donx", -payment.getDonationCents(),
                Transaction.TransactionType.Donation, "Thank you for your donation to " + orgName + "!",
                payment.getTripId()));
    }

    /**
     * "Joe", "Joe and Bob", "Joe, Bob, and Mike" -- the worked example's wording. The PAYER leads, the rest
     * are alphabetical: allocations sort by person id, which would shuffle the names every run.
     */
    private String memberNames(final Payment payment, final List<Payment.Allocation> selected) {
        String payerName = null;
        final List<String> rest = new ArrayList<>();
        for (final Payment.Allocation allocation : selected) {
            final String name = names.apply(allocation.getPersonId());
            if (allocation.getPersonId().equals(payment.getPayerId())) {
                payerName = name;
            } else {
                rest.add(name);
            }
        }
        rest.sort(String.CASE_INSENSITIVE_ORDER);
        final List<String> all = new ArrayList<>();
        if (payerName != null) {
            all.add(payerName);
        }
        all.addAll(rest);
        return Util.joinNames(all);
    }

    // ------------------------------------------------------------------ application

    /**
     * The SHARED group: one row per member, group id {@code {paymentId}-pay}, each row's id DETERMINISTIC
     * ({@code {paymentId}-pay-{personId}}) so that two writers recording the same payment at once (the webhook
     * and the return page, before the state machine picks the winner) put the SAME rows rather than each
     * minting their own. The generic group writer ({@code saveGroupTransaction}) looks a member's row up by
     * group and mints a random id when none exists, which under that race created a duplicate row per
     * member (found in the 2026-11 idempotency review). A row the generic writer created before this change
     * is still honored: an existing row for the group keeps its id.
     */
    private List<String> applySharedLine(final Payment payment, final Line line) {
        final List<Person.Id> members = line.members();
        final List<String> txIds = new ArrayList<>();
        final String orgId = rowOrgOf(payment, line.tripId());
        for (final Person.Id member : members) {
            final String txId = txCmds.getGroupTransactionForUser(member, line.txOrGroupId())
                    .map(Transaction::getTxId)
                    .orElse(line.txOrGroupId() + "-" + member.getValue());
            final Transaction tx = new Transaction(txId, member, line.txOrGroupId(), Transaction.Type.Shared,
                    line.txType(), LocalDateTime.now(), MoneyMath.toFloatDollars(line.amountCents()), "Payment",
                    line.description(), members);
            tx.setOrgId(orgId);
            stampStoreOrder(payment, tx);
            if (!txCmds.saveTransaction(tx, line.tripId())) {
                throw new IllegalStateException("Ledger write failed for payment " + payment.getPaymentId()
                        + " (shared group " + line.txOrGroupId() + ", member " + member.getValue() + ")");
            }
            bindToTrip(line.tripId(), tx);
            txIds.add(tx.getTxId());
        }
        return txIds;
    }

    /**
     * The organization a row of this payment is recorded with: its trip's organization NOW, read fresh. A row's
     * organization is its trip's, and the payment's own stamp is the trip's organization when the payment was
     * STARTED: a payment begun before the trip moved to another organization and captured after it (a bank
     * debit settles days later; so do a refund and an administrator's Finish) put a row of the old organization
     * on the moved trip's books, where neither organization's statement was right. The payment's stamp remains
     * the answer only when there is no such trip to ask.
     */
    private static String rowOrgOf(final Payment payment, final String tripId) {
        final Trip trip = TransactionsCommands.ledgerTrip(tripId);
        return trip == null ? payment.getOrgId() : trip.getOrgId();
    }

    /**
     * Marks a row of a store order's payment with its order (docs/store.md): the payment row and, later, the
     * refund row. Such a payment has an organization and no trip, so {@link #rowOrgOf} answers the payment's own
     * organization and {@link #bindToTrip} binds nothing; the mark is what places the row in the statement's
     * "Store purchases" group and keeps it from being edited by hand. Every other payment's rows are untouched.
     */
    private static void stampStoreOrder(final Payment payment, final Transaction tx) {
        if (payment.hasOrder()) {
            tx.setStoreOrderId(payment.getOrder().getOrderId());
        }
    }

    private void bindToTrip(final String tripId, final Transaction tx) {
        if (tripId != null && !tripId.isBlank()) {
            txCmds.getBind().setBindings(
                    txCmds.getBind().key(tx.getUserId().getValue(), tx.getTxId()),
                    BindingType.TRANSACTION, BindingType.TRIP, List.of(tripId), true);
        }
    }

    private String applyPlainLine(final Payment payment, final Line line) {
        final Transaction tx = new Transaction(line.txOrGroupId(), line.userId(), null,
                Transaction.Type.Tx, line.txType(), LocalDateTime.now(),
                MoneyMath.toFloatDollars(line.amountCents()),
                categoryOf(line), line.description());
        tx.setOrgId(rowOrgOf(payment, line.tripId()));
        stampStoreOrder(payment, tx);
        if (!txCmds.saveTransaction(tx, line.tripId())) {
            throw new IllegalStateException("Ledger write failed for payment " + payment.getPaymentId()
                    + " (tx " + line.txOrGroupId() + ")");
        }
        bindToTrip(line.tripId(), tx);
        return tx.getTxId();
    }

    private static String categoryOf(final Line line) {
        if (line.kind() == Line.Kind.REFUND) {
            return "Refund";
        }
        return line.txType() == Transaction.TransactionType.Donation ? "Donation" : "Payment";
    }

    private static String preferredName(final Person.Id personId) {
        return DAO.getInstance().getPerson(personId, Cached.YES)
                .map(Person::getPreferredName).orElse(personId.getValue());
    }
}
