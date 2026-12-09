package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.pay.Bills;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.StoreMailer;
import org.paulsens.trip.store.StoreModules;
import org.paulsens.trip.store.TaxRates;
import org.paulsens.trip.util.PersonNames;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * A store's paid orders (docs/store.md): what a buyer and the store's staff read, and the store's half of the
 * payment pipeline. An order does not exist until its payment is recorded (pay-first): it rides the
 * {@link Payment} as a {@code PendingOrder}, and {@link PaymentCommands} calls the hooks here from its one
 * completion path, so the return page, the processor's webhook and an administrator's Finish all write an order
 * the same way.
 *
 * <p><b>Money has moved by the time any hook runs</b>, and two application tasks may run the same hook at the same
 * moment (a deploy's overlap; the webhook and the return page). So every write here is one of three shapes, none
 * of them a lock in this JVM: a create that succeeds only when the row is absent ({@code createStoreOrder}, whose
 * loser reads and adopts the winner's row), a ledger row with an id derived from the payment
 * ({@code {paymentId}-bill}, {@code {paymentId}-billrefund}) written from the STORED order so a re-record is byte
 * for byte the same row, and a versioned replace re-derived from a fresh read on a lost race. Running any hook
 * twice changes nothing. Orders and their ledger rows are never deleted.
 *
 * <p>Organization is the boundary: every read is keyed by the organization asked for, and the one index that is
 * not ({@code getStoreOrdersOfBuyer}, a person's orders with every organization) is narrowed to it before anything
 * is answered.
 */
@Slf4j
@Named("storeOrders")
@ApplicationScoped
public class StoreOrders {
    /** The category of an order's Bill row and of the credit that reverses it on a refund. */
    public static final String BILL_CATEGORY = "Store";
    /** How many lost versioned writes of one order a refund absorbs before failing (the caller then retries). */
    static final int ORDER_WRITE_ATTEMPTS = 4;
    /** {@link #audit}'s target id, before the order id. */
    private static final String ORDER_TARGET = "order:";
    /** The request memo of how an order was paid, before the payment id. */
    private static final String PAID_WITH_MEMO = "storeOrders.paidWith:";
    /** The request memo of whether an order's refund may be recorded by hand, before the payment id. */
    private static final String CAN_REFUND_MEMO = "storeOrders.canRecordRefund:";

    private final Supplier<Caller> callerSource;
    private final StoreAccess access;
    private final Supplier<PaymentCommands> paymentSource;
    private final Supplier<StoreMailer> mailerSource;
    /** UTC, like every stored instant of an order. */
    private final Supplier<LocalDateTime> clock;

    public StoreOrders() {
        this(Caller::bound);
    }

    /** The REST edge's (and PaymentCommands') constructor: the caller comes from the request. */
    public StoreOrders(final Supplier<Caller> callerSource) {
        this(callerSource, new StoreAccess(callerSource), () -> new PaymentCommands(callerSource),
                () -> new StoreMailer(org.paulsens.trip.api.Beans.get(MailCommands.class), StoreOrders::personOf),
                () -> LocalDateTime.now(ZoneOffset.UTC));
    }

    /** Test seam: every collaborator handed in. */
    StoreOrders(final Supplier<Caller> callerSource, final StoreAccess access,
            final Supplier<PaymentCommands> paymentSource, final Supplier<StoreMailer> mailerSource,
            final Supplier<LocalDateTime> clock) {
        this.callerSource = callerSource;
        this.access = access;
        this.paymentSource = paymentSource;
        this.mailerSource = mailerSource;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ reads

    /**
     * The caller's own orders with THIS organization, newest first; empty for nobody signed in. Read from the
     * buyer index, which holds the person's orders with every organization, and narrowed here: an order of
     * another organization never reaches a page of this one. Readable while the store is closed or switched off:
     * an order is a record of a sale that happened.
     */
    public List<StoreOrder> myOrders(final String orgId) {
        final Person.Id me = callerSource.get().personId();
        if (me == null || orgId == null || orgId.isBlank()) {
            return List.of();
        }
        // Sorted here, not trusted from the index: an order id starts with its instant, so this is newest first.
        return DAO.getInstance().getStoreOrdersOfBuyer(me).stream()
                .filter(order -> Objects.equals(order.getOrgId(), orgId))
                .sorted(Comparator.comparing(StoreOrder::getOrderId, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    /**
     * One order of this organization, for its buyer or for whoever manages the store; null for anyone else, an
     * unknown order and an order of another organization alike (the row is read by organization and id, so a
     * foreign id finds nothing).
     */
    public StoreOrder order(final String orgId, final String orderId) {
        final StoreOrder order = DAO.getInstance().getStoreOrder(orgId, orderId).orElse(null);
        return order != null && mayRead(order) ? order : null;
    }

    /** Who an order is shown to: its buyer, and whoever manages the store that sold it. Nobody else. */
    private boolean mayRead(final StoreOrder order) {
        final Person.Id me = callerSource.get().personId();
        final boolean buyer = me != null && me.equals(order.getBuyerId());
        return buyer || access.canManageStore(order.getOrgId());
    }

    /**
     * How an order was paid, in one line, for the confirmation and the order page: the offline receipt
     * ("Check 1042, received 10/30/2026") or the processor with its reference and day
     * ("Stripe (id #pi_123), 10/30/2026"). It is {@code PaymentCommands.paidWith} of the order's payment, the
     * one spelling of "how was this paid" ({@code docs/payments.md}), so an order reads like a registration.
     *
     * <p>For the order's buyer and the store's managers only, the gate of {@link #order}: anyone else gets a
     * blank, as does an order whose payment cannot be read or does not name this order (a payment is never
     * described to somebody on the strength of an id alone). Never null. Kept for the request: one read.
     */
    public String paidWith(final StoreOrder order) {
        if (order == null || order.getPaymentId() == null || order.getOrgId() == null || !mayRead(order)) {
            return "";
        }
        return RequestMemo.get(PAID_WITH_MEMO + order.getPaymentId(), () -> paidWithOf(order));
    }

    private static String paidWithOf(final StoreOrder order) {
        try {
            return DAO.getInstance().getPayment(order.getPaymentId())
                    .filter(payment -> isPaymentOf(payment, order))
                    .map(PaymentCommands::paidWith)
                    .orElse("");
        } catch (final RuntimeException ex) {
            log.warn("Unable to read payment {} of store order {}", order.getPaymentId(), order.getOrderId(), ex);
            return "";
        }
    }

    /** Whether {@code payment} is the one that wrote {@code order}: the same organization and the same order. */
    private static boolean isPaymentOf(final Payment payment, final StoreOrder order) {
        return order.getOrgId().equals(payment.getOrgId()) && payment.hasOrder()
                && Objects.equals(payment.getOrder().getOrderId(), order.getOrderId());
    }

    // ------------------------------------------------------------------ the staff's "Record a refund"

    /**
     * Records a refund the store made OUTSIDE this app, for an order paid through a processor that reports no
     * refunds here (PayPal) or paid offline: the same ledger rows, order figures and status a processor's refund
     * writes ({@code PaymentCommands.recordManualRefund}). It moves no money, and the confirmation says so in as
     * many words. A Stripe order is refused: its refunds arrive from Stripe by webhook.
     *
     * @param shownRefundedCents the ORDER's refunded figure the page showed when the refund was entered: a refund
     *                           recorded since (by someone else, or in another tab) makes the entry refused, so
     *                           one refund entered twice is never added twice ({@code recordManualRefund} says
     *                           how, and what happens when the order and its payment disagree)
     * @param amountCents        THIS refund, in cents; at most what is left of the order
     */
    public boolean recordRefund(final String orgId, final String orderId, final long shownRefundedCents,
            final long amountCents, final String note) {
        if (!access.canManageStore(orgId)) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.storeOrders.refundNeedsStoreAdmin"));
        }
        final StoreOrder order = DAO.getInstance().getStoreOrder(orgId, orderId).orElse(null);
        if (order == null) {
            return PageFeedback.refuse(Text.get("feedback.storeOrders.unknownOrder"));
        }
        if (order.getStatus() == OrderStatus.CANCELLED) {
            // The other half of canRecordRefund's rule (a fully refunded order has nothing left, and the
            // payment's own check says so): a canceled order took no money to give back.
            return PageFeedback.refuse(Text.get("feedback.storeOrders.refundNotRecorded"),
                    Text.get("feedback.storeOrders.refundOrderCanceled", order.getOrderNumber()));
        }
        final PaymentCommands.Completion outcome = paymentSource.get().recordManualRefund(order.getPaymentId(),
                orgId, shownRefundedCents, amountCents, note);
        if (!"refunded".equals(outcome.getStatus())) {
            return PageFeedback.refuse(Text.get("feedback.storeOrders.refundNotRecorded"), outcome.getMessage());
        }
        PageFeedback.info(Text.get("feedback.storeOrders.refundRecorded", MoneyMath.formatCents(amountCents),
                order.getOrderNumber()));
        return true;
    }

    /**
     * Whether the staff's "Record a refund" would be taken for this order, so the page shows the button only
     * then: the caller manages the store, the order is not canceled or already refunded in full, and its payment
     * is one {@link #recordRefund} accepts ({@code PaymentCommands.acceptsManualRefund}, the command's own rule:
     * not a Stripe payment, whose refunds arrive from Stripe; recorded; something left). A convenience for the
     * page and nothing more: {@link #recordRefund} judges for itself on a fresh read. Kept for the request.
     */
    public boolean canRecordRefund(final StoreOrder order) {
        if (order == null || order.getPaymentId() == null || !access.canManageStore(order.getOrgId())) {
            return false;
        }
        if (order.getStatus() == OrderStatus.CANCELLED || order.getStatus() == OrderStatus.REFUNDED) {
            return false;
        }
        return RequestMemo.get(CAN_REFUND_MEMO + order.getPaymentId(), () -> acceptsRefund(order));
    }

    private boolean acceptsRefund(final StoreOrder order) {
        try {
            return paymentSource.get().acceptsManualRefund(order.getPaymentId(), order.getOrgId());
        } catch (final RuntimeException ex) {
            log.warn("Unable to read payment {} of store order {}", order.getPaymentId(), order.getOrderId(), ex);
            return false;
        }
    }

    // ------------------------------------------------------------------ the payment pipeline's hooks (Java-only)

    /** {@link #finalizeOrderAs} as the request's actor: the contract's form. */
    public boolean finalizeOrder(final Payment payment) {
        return finalizeOrderAs(payment, AuditActor.current());
    }

    /**
     * Writes a recorded payment's order: the order row if it is not there yet, its Bill, and the inventory commit,
     * then stamps the pending order as written. Called by {@code PaymentCommands.recordNow} right after the
     * payment's own ledger row and before the RECORDED transition (and by the RECORDED repair), from any
     * completion door. False for a payment with no order and for a SANDBOX one, which writes nothing (its ledger
     * rows are a dry run too). Throws when a write fails: the payment then stays CAPTURED for Finish.
     *
     * <p>Idempotent, step by step. The order is created only where absent; whoever loses that create reads the
     * stored row and goes on with IT, because the winner may have died before the next step. The Bill is written
     * from that stored row and compares before it writes. The commit is idempotent by the inventory contract and
     * tolerates a reservation that expired or was released (a payment given up and then paid): stock that is no
     * longer there is audited for staff and never fails the order, since the money is already in.
     *
     * @param actor who is finishing the payment; the processor's webhook passes the system actor
     */
    public boolean finalizeOrderAs(final Payment payment, final AuditActor actor) {
        final PendingOrder pending = payment.getOrder();
        if (pending == null || payment.isSandbox()) {
            return false;
        }
        final StoreOrder built = orderOf(payment, pending);
        final boolean created = create(built);
        final StoreOrder order = created ? built : DAO.getInstance()
                .getStoreOrder(built.getOrgId(), built.getOrderId())
                .orElseThrow(() -> new IllegalStateException("Store order " + built.getOrderId()
                        + " exists but could not be read"));
        bill(order);
        final boolean committed = StoreModules.inventory(access.settingsOf(order.getOrgId()))
                .commit(order.getOrgId(), order.getOrderId());
        pending.setFinalizedAt(clock.get());
        if (created) {
            // The creator alone: a second finalize of the same order (a race, a repair) is not a second event.
            audit(order, true, "Order " + order.getOrderNumber() + " paid by " + order.getBuyerEmail() + ": "
                    + order.getItemCount() + " item(s), " + MoneyMath.formatCents(order.getTotalCents()) + " (tax "
                    + MoneyMath.formatCents(order.getTaxCents()) + "), payment " + payment.getPaymentId(), actor);
        }
        if (!committed) {
            audit(order, false, "Order " + order.getOrderNumber() + " is paid, but some of its stock was no "
                    + "longer held when it was committed; check what can be handed over", actor);
        }
        return true;
    }

    /**
     * A payment that was given up (canceled, failed, abandoned): gives back what checkout reserved for its
     * order. Nothing else is undone, because nothing else was written. A sandbox payment reserved nothing.
     */
    public void released(final Payment payment) {
        final PendingOrder pending = payment.getOrder();
        if (pending == null || payment.isSandbox()) {
            return;
        }
        StoreModules.inventory(access.settingsOf(payment.getOrgId())).release(payment.getOrgId(),
                pending.getOrderId());
    }

    /** {@link #refundedAs} as the request's actor: the contract's form. */
    public void refunded(final Payment payment, final long refundedCents) {
        refundedAs(payment, refundedCents, AuditActor.current());
    }

    /**
     * The order's half of a refund, for the CUMULATIVE amount the payment has had refunded: the credit that
     * reverses that much of the Bill ({@code {paymentId}-billrefund}), the order's refunded figures (the tax
     * reversed pro rata), its status, and on a full refund the inventory release. Called beside the payment's own
     * refund row on EVERY pass of {@code PaymentCommands.applyRefund}, an unchanged figure included, and it
     * always rewrites from that figure, upward or downward (a processor can reverse a refund): that is what lets
     * a writer that lost a race, or read a stale total, repair its own work on its next pass.
     *
     * <p>Without the credit a refunded buyer would be left OWING: the payment's refund row takes the money back
     * off their account while the Bill still charges them. The credit is exactly what that row took back
     * (capped at what the payment credited, as it is), so the order's four rows always add up to zero.
     *
     * <p>Throws when the order cannot be read or written; the caller answers "pending" and the processor
     * redelivers. A sandbox payment has no order and no rows.
     */
    public void refundedAs(final Payment payment, final long refundedCents, final AuditActor actor) {
        final PendingOrder pending = payment.getOrder();
        if (pending == null || payment.isSandbox()) {
            return;
        }
        // What the recorder's {paymentId}-refund row took back: the two rows must be equal and opposite.
        final long back = Math.min(Math.max(refundedCents, 0L), payment.getCreditTotalCents());
        for (int attempt = 0; attempt < ORDER_WRITE_ATTEMPTS; attempt++) {
            final StoreOrder order = DAO.getInstance().getStoreOrder(payment.getOrgId(), pending.getOrderId())
                    .orElseThrow(() -> new IllegalStateException("Store order " + pending.getOrderId()
                            + " of refunded payment " + payment.getPaymentId() + " is not written"));
            Bills.applyForOrg(new TransactionsCommands(), refundBillTxId(payment.getPaymentId()),
                    order.getBuyerId(), back,
                    BILL_CATEGORY, refundDescription(order, back), order.getOrgId(), order.getOrderId());
            final boolean wasFull = order.getStatus() == OrderStatus.REFUNDED;
            // On the order just read, every attempt: the dated entry is the difference from what is STORED now.
            if (!applyRefund(order, back, clock.get())) {
                return;
            }
            if (save(order)) {
                audit(order, true, "Order " + order.getOrderNumber() + ": " + MoneyMath.formatCents(back)
                        + " of " + MoneyMath.formatCents(order.getTotalCents()) + " refunded in all (tax "
                        + MoneyMath.formatCents(order.getRefundedTaxCents()) + " reversed); status "
                        + order.getStatus(), actor);
                if (order.getStatus() == OrderStatus.REFUNDED && !wasFull) {
                    StoreModules.inventory(access.settingsOf(order.getOrgId())).release(order.getOrgId(),
                            order.getOrderId());
                }
                return;
            }
        }
        throw new IllegalStateException("Store order " + pending.getOrderId() + " lost " + ORDER_WRITE_ATTEMPTS
                + " writes in a row while its refund was recorded");
    }

    /**
     * The RECORDED winner's mail for an order: the buyer's confirmation and the store's staff notice, from the
     * order as it is stored. Whether the buyer's confirmation was sent; the staff notice never decides anything.
     */
    boolean confirmed(final Payment payment, final AuditActor actor) {
        final StoreOrder order = payment.getOrder() == null ? null : DAO.getInstance()
                .getStoreOrder(payment.getOrgId(), payment.getOrder().getOrderId()).orElse(null);
        if (order == null) {
            log.error("Payment {} is recorded but its store order could not be read; no confirmation sent",
                    payment.getPaymentId());
            return false;
        }
        final StoreMailer mailer = mailerSource.get();
        final boolean mailed = mailer.sendConfirmation(order, payment, actor);
        mailer.notifyStaff(order, actor);
        return mailed;
    }

    /** The buyer's notice that an accepted payment for an order (a bank debit) later failed: no order was written. */
    boolean paymentFailed(final Payment payment, final String reason, final String processorName,
            final AuditActor actor) {
        return mailerSource.get().sendPaymentFailed(payment, reason, processorName, actor);
    }

    // ------------------------------------------------------------------ building and writing the order

    /**
     * The order a recorded payment writes: its pending order, plus who bought and who sold, as snapshots. The
     * seller's address and contact email are the ones the storefront shows ({@code StoreCatalog.sellerEmailOf}
     * is the one fallback rule), read with no gate: the webhook finishes an order with nobody signed in.
     */
    private static StoreOrder orderOf(final Payment payment, final PendingOrder pending) {
        final Person buyer = personOf(payment.getPayerId());
        final Organization org = DAO.getInstance()
                .getOrganization(Organization.Id.from(payment.getOrgId()), Cached.YES).orElse(null);
        final StoreSettings settings = DAO.getInstance().getStoreSettings(payment.getOrgId(), Cached.YES)
                .orElse(null);
        final String seller = org == null || org.getName() == null ? "" : org.getName();
        return StoreOrder.builder()
                .orderId(pending.getOrderId())
                .orderNumber(pending.getOrderNumber())
                .paymentId(payment.getPaymentId())
                .orgId(payment.getOrgId())
                .buyerId(payment.getPayerId())
                .buyerName(PersonNames.displayOr(buyer, ""))
                .buyerEmail(buyer == null ? null : buyer.getEmail())
                .sellerName(seller)
                .sellerAddress(settings == null ? null : settings.getSellerAddress())
                .sellerEmail(Util.trimToNull(StoreCatalog.sellerEmailOf(settings, org)))
                .lines(pending.getLines())
                .pickup(pending.getPickup())
                .subtotalCents(pending.getSubtotalCents())
                .taxCents(pending.getTaxCents())
                .totalCents(pending.getTotalCents())
                .taxMode(pending.getTaxMode())
                .acceptance(pending.getAcceptance())
                .status(OrderStatus.NEW)
                .createdAt(pending.getCreatedAt())
                .build();
    }

    /** Whether THIS call created the order row; false when it was already there. Throws when the write failed. */
    private static boolean create(final StoreOrder order) {
        try {
            return DAO.getInstance().createStoreOrder(order);
        } catch (final IOException ex) {
            throw new IllegalStateException("Store order " + order.getOrderId() + " could not be written", ex);
        }
    }

    /** Whether the versioned replace landed; false on a lost race (read again). Throws when the write failed. */
    private static boolean save(final StoreOrder order) {
        try {
            return Boolean.TRUE.equals(DAO.getInstance().saveStoreOrder(order));
        } catch (final ConditionalCheckFailedException ex) {
            return false;
        } catch (final IOException ex) {
            throw new IllegalStateException("Store order " + order.getOrderId() + " could not be saved", ex);
        }
    }

    // ------------------------------------------------------------------ the ledger rows

    /** The order's Bill row id: one per payment, so a re-record rewrites it. */
    public static String billTxId(final String paymentId) {
        return paymentId + "-bill";
    }

    /** The id of the credit that reverses the Bill on a refund: one per payment, rewritten at each new total. */
    public static String refundBillTxId(final String paymentId) {
        return paymentId + "-billrefund";
    }

    /** The buyer's Bill for the order's total, tax included: with the payment's own row it nets to zero. */
    private static void bill(final StoreOrder order) {
        Bills.applyForOrg(new TransactionsCommands(), billTxId(order.getPaymentId()), order.getBuyerId(),
                -order.getTotalCents(), BILL_CATEGORY, billDescription(order), order.getOrgId(), order.getOrderId());
    }

    /**
     * The Bill's description, built from the STORED order and nothing else (no clock, no catalog, no language of
     * a request: the return page and the webhook must write the same bytes, or the compare-then-write would
     * rewrite the row on every re-record): "Store order 1209-7K3Q: 2 x Pilgrim Hoodie (M / Navy) $84.00; 1 x Olive
     * Wood Rosary $18.00; sales tax (Texas 8.25%) $8.42". Fixed English, like every ledger description.
     */
    static String billDescription(final StoreOrder order) {
        final String items = order.getLines().stream().map(StoreOrders::lineText).collect(Collectors.joining("; "));
        return "Store order " + order.getOrderNumber() + ": " + items + taxText(order);
    }

    private static String lineText(final OrderLine line) {
        final String options = line.getOptionLabel();
        return line.getQuantity() + " x " + line.getTitle() + (options.isBlank() ? "" : " (" + options + ")") + " "
                + MoneyMath.formatCents(line.getLineCents());
    }

    /** "; sales tax (Texas 8.25%) $8.42" for an order of a store that collects tax, even at $0.00; else "". */
    private static String taxText(final StoreOrder order) {
        if (order.getTaxMode() == null || order.getTaxMode() == TaxMode.NONE) {
            return "";
        }
        final PickupSnapshot pickup = order.getPickup();
        final String place = pickup == null || pickup.getJurisdictionLabel() == null ? ""
                : pickup.getJurisdictionLabel().trim() + " ";
        return "; sales tax (" + place + TaxRates.percentText(pickup == null ? 0 : pickup.getRatePpm()) + "%) "
                + MoneyMath.formatCents(order.getTaxCents());
    }

    /** The reversing credit's description, from the stored order and the cumulative figure alone. */
    static String refundDescription(final StoreOrder order, final long refundedCents) {
        final String head = "Store order " + order.getOrderNumber() + ": ";
        if (refundedCents <= 0L) {
            return head + "refund reversed";
        }
        return head + "refund of " + MoneyMath.formatCents(refundedCents)
                + (refundedCents < order.getTotalCents()
                        ? " (partial, of the " + MoneyMath.formatCents(order.getTotalCents()) + " order)" : "");
    }

    // ------------------------------------------------------------------ the order's refund figures

    /**
     * Sets the order's refunded figures and status from the cumulative amount; false when nothing changes (a
     * redelivery). The tax reversed is the refund's share of the tax, pro rata and rounded half up
     * ({@code refunded x tax / total}), so a full refund reverses all of it and nothing more.
     *
     * <p>Whenever the two figures move, the move is also dated ({@code StoreOrder.addRefund}: the reports count a
     * refund in the period it was MADE): one entry of new less old, negative when the processor took a refund
     * back. {@code order} must be a FRESH read, so the difference is from what is stored and a retry after a lost
     * versioned write adds one entry, not two; a redelivery, which moves nothing, adds none.
     */
    static boolean applyRefund(final StoreOrder order, final long refundedCents, final LocalDateTime nowUtc) {
        final long refunded = Math.min(Math.max(refundedCents, 0L), order.getTotalCents());
        final long tax = taxShare(refunded, order.getTaxCents(), order.getTotalCents());
        final OrderStatus status = statusAfter(order, refunded);
        if (order.getRefundedCents() == refunded && order.getRefundedTaxCents() == tax
                && order.getStatus() == status) {
            return false;
        }
        if (order.getRefundedCents() != refunded || order.getRefundedTaxCents() != tax) {
            order.addRefund(nowUtc, refunded - order.getRefundedCents(), tax - order.getRefundedTaxCents());
        }
        order.setRefundedCents(refunded);
        order.setRefundedTaxCents(tax);
        order.setStatus(status);
        return true;
    }

    private static long taxShare(final long refunded, final long taxCents, final long totalCents) {
        if (totalCents <= 0L || refunded <= 0L) {
            return 0L;
        }
        final long share = BigDecimal.valueOf(refunded).multiply(BigDecimal.valueOf(taxCents))
                .divide(BigDecimal.valueOf(totalCents), 0, RoundingMode.HALF_UP).longValueExact();
        return Math.min(share, taxCents);
    }

    /**
     * The status the refunded amount gives the order. A refund that came back to nothing (the processor reversed
     * it) puts the order back where its pickup stands, read from the timestamps: the refund statuses replaced
     * whatever it was, and the timestamps are what still know.
     */
    private static OrderStatus statusAfter(final StoreOrder order, final long refunded) {
        if (refunded > 0L) {
            return refunded >= order.getTotalCents() ? OrderStatus.REFUNDED : OrderStatus.PARTIALLY_REFUNDED;
        }
        final OrderStatus now = order.getStatus();
        if (now != OrderStatus.REFUNDED && now != OrderStatus.PARTIALLY_REFUNDED) {
            return now;
        }
        if (order.getPickedUpAt() != null) {
            return OrderStatus.PICKED_UP;
        }
        return order.getReadyAt() != null ? OrderStatus.READY_FOR_PICKUP : OrderStatus.NEW;
    }

    // ------------------------------------------------------------------ helpers

    /**
     * An order's step in the organization's audit trail ({@code AuditAction.STORE}, target {@code order:{id}}).
     * With the actor handed in, never {@code AuditCommands.store}'s request actor: an order is finished wherever
     * the processor calls back, and the webhook's actor is the system's.
     */
    private static void audit(final StoreOrder order, final boolean succeeded, final String message,
            final AuditActor actor) {
        Audit.builder(AuditAction.STORE, AuditOutcome.of(succeeded))
                .actor(actor == null ? AuditActor.current() : actor)
                .target(AuditEventBuilder.TARGET_STORE, ORDER_TARGET + order.getOrderId())
                .org(order.getOrgId())
                .message(message)
                .log();
    }

    private static Person personOf(final Person.Id personId) {
        return personId == null ? null : DAO.getInstance().getPerson(personId, Cached.YES).orElse(null);
    }
}
