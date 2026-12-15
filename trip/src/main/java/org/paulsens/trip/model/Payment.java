package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.io.IOException;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.Builder;
import lombok.Data;
import lombok.Value;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.util.Util;

/**
 * One payment attempt through a processor -- the durable record that makes double-submits, retries,
 * reconciliation, and refund tracing possible (the ledger {@link Transaction}s are derived FROM this on
 * success; the mir2026 "txId = order id" dedupe survives only as a secondary guard).
 *
 * <p>State machine: {@code CREATED -> CAPTURED -> RECORDED}, terminal {@code CANCELLED} / {@code FAILED}.
 * Transitions are conditional puts on the stored status ({@code PaymentDAO}), so a concurrent return-page
 * retry serializes rather than double-writing. A CAPTURED-but-not-RECORDED row is the crash-recovery
 * evidence: money moved, the ledger write is owed -- the return page and the admin reconciliation list both
 * retry it (deterministic transaction ids make that idempotent).
 *
 * <p>All money is LONG CENTS ({@code MoneyMath}); {@code allocations} are the amounts CREDITED per person
 * (fees ride on top per {@link FeesPaidBy}; the donation's fee share is always absorbed by the org).
 * {@code sandbox} payments (the paymentsAdmin toggle) reach the processor's sandbox APIs but never write
 * ledger rows and are excluded from balances and default reconciliation views.
 */
@Data
public final class Payment implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.
    /** A bank debit's method type, as {@code PricedMethod.BANK} names it (the model does not reach into pay/). */
    private static final String BANK_DEBIT = "us_bank_account";

    private String paymentId;
    private String tripId;
    private String orgId;
    private Person.Id payerId;
    private String processorConfigId;
    private ProcessorType processorType;
    private List<Allocation> allocations;
    private long donationCents;
    private FeesPaidBy feesPaidBy;
    private long creditFeeCents;
    private long donationFeeCents;
    private long totalChargedCents;
    private boolean sandbox;
    private String orderRef;
    private String captureId;
    private long capturedGrossCents;
    private Long actualFeeCents;
    private Status status;
    private LocalDateTime createdAt;
    private LocalDateTime capturedAt;
    private LocalDateTime recordedAt;
    private List<String> txIds;
    /**
     * A priced checkout's party (docs/checkout.md): the registrations this payment pays for, written when it is
     * recorded. Null for every other payment. Set through the setter, not the creator (the
     * {@code Transaction.orgId} additive pattern); every transition puts the whole item, so it rides along.
     */
    private PendingParty checkout;
    /**
     * The CUMULATIVE amount the processor has refunded (cents), as last re-read from it; the optimistic lock
     * for the refund row (see {@code PaymentCommands.refundFromWebhook}). Added 2026-11; older rows read 0.
     */
    private long refundedCents;
    /**
     * How an OFFLINE payment was received (docs/checkout.md, "Offline payments"): the method, the reference and
     * the date, STRUCTURED. {@code captureId} keeps the same facts as one label ("CHECK 1042") because the ledger
     * descriptions and the mail print that label; this is what reports group by. Set through the setter, like
     * {@link #checkout}. Null for a processor payment, and for offline rows written before 2026-11 -- read through
     * {@link #getOfflineReceipt()}, which parses the label for those.
     */
    private OfflineReceipt offline;
    /**
     * Why a CAPTURED payment is HELD for an administrator instead of being recorded: the processor reported a
     * different amount than expected, or reported the money as paid after the payment was canceled or failed
     * here. Null when it is not held. Persisted (2026-11) because the hold used to live only in the answer to
     * the request that found it, and the next completion door (the webhook, a reload of the return page)
     * recorded the payment anyway. Only an administrator's Finish records a held payment. Set through the
     * setter, like {@link #checkout}.
     */
    private String heldReason;
    /**
     * The one payment method the stored total is priced FOR ("us_bank_account" after the payer picked a bank
     * debit and the total was re-priced at the bank rate); null for the card estimate every method may pay.
     * Set through the setter, like {@link #checkout}.
     */
    private String pricedForMethod;
    /**
     * TRUE when the trip had the organization cover a bank debit's fee (TripPaymentConfig.bankFeeCovered) as the
     * payment started: a total priced for a bank debit is then the organization's to cover, whoever covers the
     * others ({@link #isPayerPaysFeeFor}). Fixed at the start, like {@link #feesPaidBy}. Set through the setter.
     */
    private Boolean bankFeeCovered;
    /**
     * The method types the processor was told to offer when the payment started, as
     * {@code PricedMethod.allowedTypes} gives them; null for a payment from before 2026-12 or a processor that does
     * not take the list. The pick and the capture judge a method against THIS, not the config as it is later: a bank
     * debit settles days after it was offered, and an admin may change the list meanwhile. Set through the setter,
     * like {@link #checkout}.
     *
     * <p>Stored as it always was, under {@code allowedMethods} as ONE comma-joined string
     * ({@link MethodsSerializer}): a build from before the list existed reads that property as a String and would
     * fail on a JSON array, which a rollback or the blue/green overlap would hit. Read from either shape
     * ({@link MethodsDeserializer}). The Java name differs from the stored one on purpose: a session written before
     * the change holds a String under {@code allowedMethods}, which a List field of that name could not take, while
     * a renamed field just starts null.
     */
    @JsonProperty("allowedMethods")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonSerialize(using = MethodsSerializer.class)
    @JsonDeserialize(using = MethodsDeserializer.class)
    private List<String> allowedMethodTypes;
    /**
     * The one method the payer chose BEFORE the payment started (the web pages' step 1, docs/payments.md, "Choosing
     * the method before the payment starts"), by its type; null for a payment started for every allowed method (the
     * apps, an older caller). Stored rather than read off {@link #allowedMethodTypes}: a config that allows only the
     * card gives an app payment the card's own list, which must not read as a card pick. Set through the setter,
     * like {@link #checkout}; a build from before the field drops it on its next transition of the row, which leaves
     * only the step-1 re-price guard off for a payment the payer already chose, during a deploy's overlap.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String startedForMethod;
    /**
     * How much LESS than the entered amounts this payment credits (cents): the processor's actual fee over the fee
     * of the method the total was priced for, when the payer covers fees (the owner, 2026-12-13: "the amount
     * credited is the total paid minus the actual fee", never more than the entered amounts; docs/payments.md, "A
     * fee higher than quoted is the payer's"). Set once, at capture, in the same conditional put, so every door and
     * every re-record computes the same rows; null (none) for every other payment, and for one recorded before the
     * rule. Set through the setter, like {@link #checkout}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long feeShortfallCents;
    /**
     * A store order waiting on this payment (docs/store.md): the exact order to write when it is recorded. Null
     * for every other payment; such a payment has an organization and NO trip. Set through the setter, like
     * {@link #checkout}; every transition puts the whole item, so it rides along. A build from before the field
     * would drop it on its next transition of the row, which is why a store opens only once no such task runs.
     */
    private PendingOrder order;
    /**
     * What a CREATED payment is waiting on, once a completion door has seen it wait (docs/payments.md, "After a
     * payment attempt"): the payer verifying their bank account, the bank settling the debit, or an answer from the
     * processor. Null for a payment no door has seen waiting (a form the payer walked away from), and meaningless
     * once the payment leaves CREATED. With {@link #waitingSince} and {@link #depositsBy} it is what the payer's
     * "Payments in progress" list and a future reminder job read. Never the processor's verification URL, which is
     * read fresh every time. Set through the setter, like {@link #checkout}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private WaitingOn waitingOn;
    /** When {@link #waitingOn} was first set for its current value. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private LocalDateTime waitingSince;
    /** For {@link WaitingOn#VERIFY_BANK}: when the processor said the verification deposits arrive. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private LocalDate depositsBy;
    /**
     * The processor's code for why a FAILED payment failed ({@code payment_method_microdeposit_verification_timeout},
     * {@code insufficient_funds}, ...), so the payer can be told the right thing; null when none was given.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String failureCode;
    /**
     * Whether this payment uses its processor config's TEST key set (true) or its LIVE set (false), fixed when it
     * starts ({@code pay/KeySet}): a sandbox payment, or any payment under a SANDBOX-mode config, uses the test
     * set. Every later processor call and the webhook check read it, so a payment still settling when the
     * organization goes live (or back) keeps the keys it was made with. Null for a payment started before 2026-12,
     * which {@code KeySet.of} reads by the old rule. Set through the setter, like {@link #checkout}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean testKeys;
    /**
     * What the payment was paid with, as the processor reported it when the money was captured (2026-12): the method's
     * kind and, for a card, its brand and last four, for a bank debit, the bank's name and last four (Stripe's
     * {@code latest_charge.payment_method_details}). Never a full number: the processor sends none. The receipt, the
     * REST result and the confirmation mail print it ("Paid with"); null for a payment captured before it existed, for
     * a processor that does not say (PayPal), and for an offline payment, which shows nothing. Set through the setter,
     * like {@link #checkout}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private PaidBy paidBy;

    @Builder
    @JsonCreator
    public Payment(
            @JsonProperty("paymentId") final String paymentId,
            @JsonProperty("tripId") final String tripId,
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("payerId") final Person.Id payerId,
            @JsonProperty("processorConfigId") final String processorConfigId,
            @JsonProperty("processorType") final ProcessorType processorType,
            @JsonProperty("allocations") final List<Allocation> allocations,
            @JsonProperty("donationCents") final long donationCents,
            @JsonProperty("feesPaidBy") final FeesPaidBy feesPaidBy,
            @JsonProperty("creditFeeCents") final long creditFeeCents,
            @JsonProperty("donationFeeCents") final long donationFeeCents,
            @JsonProperty("totalChargedCents") final long totalChargedCents,
            @JsonProperty("sandbox") final boolean sandbox,
            @JsonProperty("orderRef") final String orderRef,
            @JsonProperty("captureId") final String captureId,
            @JsonProperty("capturedGrossCents") final long capturedGrossCents,
            @JsonProperty("actualFeeCents") final Long actualFeeCents,
            @JsonProperty("status") final Status status,
            @JsonProperty("createdAt") final LocalDateTime createdAt,
            @JsonProperty("capturedAt") final LocalDateTime capturedAt,
            @JsonProperty("recordedAt") final LocalDateTime recordedAt,
            @JsonProperty("txIds") final List<String> txIds,
            @JsonProperty("refundedCents") final long refundedCents) {
        this.paymentId = (paymentId == null || paymentId.isBlank())
                ? UUID.randomUUID().toString() : paymentId;
        this.tripId = tripId;
        this.orgId = orgId;
        this.payerId = payerId;
        this.processorConfigId = processorConfigId;
        this.processorType = processorType;
        this.allocations = (allocations == null) ? new ArrayList<>() : new ArrayList<>(allocations);
        this.donationCents = donationCents;
        this.feesPaidBy = (feesPaidBy == null) ? FeesPaidBy.ORGANIZATION : feesPaidBy;
        this.creditFeeCents = creditFeeCents;
        this.donationFeeCents = donationFeeCents;
        this.totalChargedCents = totalChargedCents;
        this.sandbox = sandbox;
        this.orderRef = orderRef;
        this.captureId = captureId;
        this.capturedGrossCents = capturedGrossCents;
        this.actualFeeCents = actualFeeCents;
        this.status = (status == null) ? Status.CREATED : status;
        this.createdAt = createdAt;
        this.capturedAt = capturedAt;
        this.recordedAt = recordedAt;
        this.txIds = (txIds == null) ? new ArrayList<>() : new ArrayList<>(txIds);
        this.refundedCents = refundedCents;
    }

    public Payment() {
        this(null, null, null, null, null, null, null, 0L, null, 0L, 0L, 0L, false, null, null, 0L, null,
                null, null, null, null, null, 0L);
    }

    /**
     * Whether this payment pays for a priced checkout's registrations. Deliberately not a bean getter
     * ({@code isCheckout}): Jackson would pair it with {@link #getCheckout()} as one property, and an
     * {@code @JsonIgnore} on either accessor drops the whole pending party from the stored row (test-caught).
     */
    public boolean hasCheckout() {
        return checkout != null;
    }

    /**
     * Whether this payment pays for a store order. Not a bean getter ({@code isOrder}), for the reason
     * {@link #hasCheckout()} gives: Jackson would pair it with {@link #getOrder()} as one property.
     */
    public boolean hasOrder() {
        return order != null;
    }

    /**
     * Whether this payment is still in flight: started and not yet recorded, canceled or failed
     * ({@link Status#isOpen}). Admin, Payments lists these (less the dry runs, which every caller filters itself).
     */
    @JsonIgnore
    public boolean isOpen() {
        return status != null && status.isOpen();
    }

    /** Sum of the per-person credited amounts (fees and donation excluded). */
    @JsonIgnore
    public long getCreditTotalCents() {
        return allocations.stream().mapToLong(Allocation::getAmountCents).sum();
    }

    /**
     * What this payment actually credits: the entered amounts less any {@link #feeShortfallCents}, never below zero.
     * Everything that takes a credit back (a refund) or says what was credited reads this, never the entered total.
     */
    @JsonIgnore
    public long getCreditedCents() {
        final long shortfall = (feeShortfallCents == null) ? 0L : Math.max(0L, feeShortfallCents);
        return Math.max(0L, getCreditTotalCents() - shortfall);
    }

    /**
     * How much less this payment credits than its entered amounts ({@link #getCreditedCents}): the ONE figure the
     * ledger, the receipt, the result and the audit note name as the fee over the quote, never re-derived.
     */
    @JsonIgnore
    public long getCreditShortCents() {
        return getCreditTotalCents() - getCreditedCents();
    }

    /**
     * What the charge carried beyond what it credited and the donation: the fees as they fell, the quote's plus any
     * fee over it ({@link #getCreditShortCents}). The payment result's fee line, so its lines add up to the total.
     */
    @JsonIgnore
    public long getFeesChargedCents() {
        return totalChargedCents - getCreditedCents() - donationCents;
    }

    @JsonIgnore
    public boolean isPayerPaysFee() {
        return isPayerPaysFeeFor(pricedForMethod);
    }

    /**
     * A bank debit's total the trip covers the fee of, paid some other way and so credited short
     * ({@code CaptureMethods.payerPaysFeeOf}): the ledger row, the receipt and the result say so in their own words,
     * since the payer was quoted no fee at all.
     */
    @JsonIgnore
    public boolean isCoveredBankPaidOtherwise() {
        return !isPayerPaysFee() && feeShortfallCents != null && feeShortfallCents > 0;
    }

    /**
     * Whether the payer covers the fee of a total priced for {@code pricedFor} (a {@link #pricedForMethod} value):
     * when fees are the payer's, except a bank debit's on a payment whose trip covers that one.
     */
    public boolean isPayerPaysFeeFor(final String pricedFor) {
        return feesPaidBy == FeesPaidBy.PAYER && !(Boolean.TRUE.equals(bankFeeCovered) && BANK_DEBIT.equals(pricedFor));
    }

    /**
     * The receipt of an OFFLINE payment, or null for a processor payment. An offline row stored before the
     * structured receipt existed (2026-11) is read from its label: the first word is the method, the rest the
     * reference, and the date is the capture's. Not a Jackson property (a different name from {@code offline},
     * so the ignore cannot drop the stored field the way {@code isCheckout} would have).
     */
    @JsonIgnore
    public OfflineReceipt getOfflineReceipt() {
        if (processorType != ProcessorType.OFFLINE) {
            return null;
        }
        if (offline != null) {
            return offline;
        }
        return OfflineReceipt.parse(captureId, capturedAt == null ? null : capturedAt.toLocalDate());
    }

    public enum Status {
        CREATED, CAPTURED, RECORDED, CANCELLED, FAILED;

        /**
         * Whether a payment in this status is still in flight: CREATED (the payer has not finished, or the money is
         * on its way) or CAPTURED (money moved, the ledger write is owed). THE one spelling of "open": the
         * reconciliation list, the lookup, the processor page's key guards and {@code PaymentDAO}'s index read.
         */
        public boolean isOpen() {
            return this == CREATED || this == CAPTURED;
        }
    }

    /** What a CREATED payment waits on (see {@link #waitingOn}). */
    public enum WaitingOn {
        /** The payer must verify their bank account with the processor's small deposits. */
        VERIFY_BANK,
        /** The payer's bank account was accepted and the debit is settling (days). */
        SETTLING,
        /** The processor could not be asked; the next visit asks again. */
        CHECKING
    }

    /** {@link #allowedMethodTypes} as it is stored: one comma-joined string. */
    public static final class MethodsSerializer extends JsonSerializer<List<String>> {
        @Override
        public void serialize(final List<String> types, final JsonGenerator out, final SerializerProvider provider)
                throws IOException {
            out.writeString(String.join(",", types));
        }
    }

    /**
     * {@link #allowedMethodTypes} from either stored shape: the comma-joined string every build writes, or a JSON
     * array. A blank string is the empty list, as the old split-and-compare read it (nothing allowed). A JSON null
     * never reaches it: Jackson answers null itself.
     */
    public static final class MethodsDeserializer extends JsonDeserializer<List<String>> {
        @Override
        public List<String> deserialize(final JsonParser in, final DeserializationContext context)
                throws IOException {
            final JsonNode node = in.getCodec().readTree(in);
            final List<String> types = new ArrayList<>();
            if (node.isArray()) {
                node.forEach(type -> types.add(type.asText()));
            } else if (!node.asText().isBlank()) {
                types.addAll(List.of(node.asText().split(",")));
            }
            return types;
        }
    }

    /**
     * A payment method's facts as the processor reported them at capture ({@link #paidBy}). {@code type} is the
     * processor's name for the kind ({@code card}, {@code us_bank_account}, {@code klarna}, {@code link}, ...);
     * {@code brand} and {@code last4} are a card's ({@code visa}, {@code 4242}) or a bank account's last four;
     * {@code wallet} is the wallet a card was paid through ({@code apple_pay}, {@code google_pay}); {@code bankName} a
     * bank debit's bank. Every part but {@code type} may be null. Stored as the processor's codes, never as words: the
     * words are the reader's ({@code PaymentMethods.label}).
     */
    public record PaidBy(String type, String brand, String last4, String wallet, String bankName)
            implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        public PaidBy {
            type = Util.trimToNull(type);
            brand = Util.trimToNull(brand);
            last4 = Util.trimToNull(last4);
            wallet = Util.trimToNull(wallet);
            bankName = Util.trimToNull(bankName);
        }

        /** Only the kind of method, when the processor says no more; null for none. */
        public static PaidBy ofType(final String type) {
            return (type == null || type.isBlank()) ? null : new PaidBy(type, null, null, null, null);
        }
    }

    /**
     * How an offline payment was received: the method ({@link #METHODS}), the reference (a check number; null
     * when none) and the date. {@link #label()} is the one-line form the ledger and the mail print, so the two
     * never disagree.
     */
    public record OfflineReceipt(String method, String reference, LocalDate receivedOn) implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        /** The method of a party that owed nothing; never offered to an admin. */
        public static final String FREE = "FREE";
        /** Every method an offline payment can carry, admin-recordable ones first. */
        public static final List<String> METHODS = List.of("CHECK", "CASH", "COMP", "OTHER", FREE);

        private static final java.time.format.DateTimeFormatter RECEIVED =
                java.time.format.DateTimeFormatter.ofPattern("M/d/yyyy", Locale.US);

        public OfflineReceipt {
            method = method == null ? null : method.trim().toUpperCase(Locale.ROOT);
            reference = Util.trimToNull(reference);
        }

        /** The stored label, byte for byte what {@code captureId} held before the receipt existed: "CHECK 1042". */
        public String label() {
            return reference == null ? method : method + " " + reference;
        }

        /** The method as people read it: "Check", "Comp", "Free". */
        public String methodLabel() {
            return method == null || method.isEmpty() ? ""
                    : method.charAt(0) + method.substring(1).toLowerCase(Locale.ROOT);
        }

        /** "Check 1042", or just "Cash". */
        public String summary() {
            return reference == null ? methodLabel() : methodLabel() + " " + reference;
        }

        /** "Check 1042, received 10/30/2026": the breakdown dialog's line. */
        public String describe() {
            return receivedOn == null ? summary() : summary() + ", received " + receivedOn.format(RECEIVED);
        }

        /** Reads a pre-2026-11 label back; null when it names no known method. */
        static OfflineReceipt parse(final String label, final LocalDate receivedOn) {
            if (label == null || label.isBlank()) {
                return null;
            }
            final String[] parts = label.trim().split("\\s+", 2);
            final String method = parts[0].toUpperCase(Locale.ROOT);
            if (!METHODS.contains(method)) {
                return null;
            }
            return new OfflineReceipt(method, parts.length > 1 ? parts[1] : null, receivedOn);
        }
    }

    /**
     * One person's credited share of this payment (long cents) on one trip. Order is the page's row order.
     *
     * <p>{@code tripId} names the trip the credit is for when it is NOT the payment's own trip (2026-12, per-trip
     * amounts on the payment page: one charge may pay several trips of the payment's organization, each credit
     * recorded on its own trip's books). Null means the payment's own trip, which is every allocation of a
     * payment stored before then, of a priced checkout and of a store order; it is left out of the stored JSON
     * so those rows read and write exactly as before. Read it through {@link #tripOr}.
     */
    @Value
    public static class Allocation implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        @JsonProperty("personId")
        Person.Id personId;
        @JsonProperty("amountCents")
        long amountCents;
        @JsonProperty("tripId")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String tripId;

        /** A credit on the payment's own trip. */
        public Allocation(final Person.Id personId, final long amountCents) {
            this(personId, amountCents, null);
        }

        @JsonCreator
        public Allocation(@JsonProperty("personId") final Person.Id personId,
                @JsonProperty("amountCents") final long amountCents,
                @JsonProperty("tripId") final String tripId) {
            this.personId = personId;
            this.amountCents = amountCents;
            this.tripId = (tripId == null || tripId.isBlank()) ? null : tripId;
        }

        /** The trip this credit is for: its own, or the payment's ({@code paymentTripId}) when it names none. */
        public String tripOr(final String paymentTripId) {
            return tripId == null ? paymentTripId : tripId;
        }
    }
}
