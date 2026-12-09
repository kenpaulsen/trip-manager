package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.io.Serial;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.MonthDay;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.StoreDAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.store.StoreReports.Period;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * The staff side of a store's orders ({@code docs/store.md}, "StoreOrderAdminCommands"): the order list, the
 * pickup list, and the three steps of handing an order over.
 *
 * <ul>
 *   <li><b>Gate</b>: every method needs {@code storeAccess.canManageStore(orgId)}.</li>
 *   <li><b>Tenancy</b>: every read is ONE organization's partition, by key. A search scans that partition
 *       newest first and stops at a bound ({@link #MAX_SEARCH_PAGES}); it never looks anywhere else.</li>
 *   <li><b>A step changes the pickup fields and nothing else.</b> It is a versioned put of a FRESH read with
 *       {@code status}, {@code readyAt}, {@code pickedUpAt} and {@code pickedUpBy} changed: the lines, the tax and
 *       legal snapshot and every money field are the stored ones, untouched. An order someone else changed in
 *       between (a refund arriving from the processor) is read again ONCE and decided again; a second lost race
 *       is refused with a sentence. Money moves only through {@code storeOrders.recordRefund}.</li>
 *   <li><b>Status and pickup are two things.</b> A partly refunded order keeps its refund status while it is
 *       made ready and handed over; whether it was picked up is the stamp ({@code StoreOrder.isPickedUp}).
 *       A canceled or fully refunded order takes no step at all.</li>
 * </ul>
 */
@Slf4j
@Named("storeOrderAdmin")
@ApplicationScoped
public class StoreOrderAdminCommands {

    /** The staff list's page. */
    static final int PAGE = StoreDAO.MAX_PAGE;
    /**
     * How many pages of the partition one filtered list request reads at most (so 1,000 orders): a search is a
     * scan, and an organization's orders grow for ever. The list says when it stopped here ({@link #nextCursor}).
     */
    static final int MAX_SEARCH_PAGES = 5;
    /** How far back the pickup list looks: the newest 1,000 orders. */
    static final int PICKUP_SCAN_PAGES = 5;

    /** An order number as {@code StoreIds.orderNumber} writes it: month, day, four Crockford characters. */
    private static final Pattern ORDER_NUMBER = Pattern.compile("(\\d{2})(\\d{2})-[0-9A-HJKMNP-TV-Z]{4}");
    /** The request memo of {@link #pickupList}, before the org id. */
    private static final String PICKUP_MEMO = "storeOrderAdmin.pickup:";
    /** The request memo of {@link #countToHandOut}, before the org id. */
    private static final String COUNT_MEMO = "storeOrderAdmin.count:";

    private final Supplier<Caller> callerSource;
    private final StoreAccess access;
    private final Supplier<AuditCommands> auditSource;

    public StoreOrderAdminCommands() {
        this(Caller::bound);
    }

    /** Test seam: the caller the gate is asked for, and the one a pickup is stamped with. */
    public StoreOrderAdminCommands(final Supplier<Caller> callerSource) {
        this(callerSource, new StoreAccess(callerSource), AuditCommands::new);
    }

    StoreOrderAdminCommands(final Supplier<Caller> callerSource, final StoreAccess access,
            final Supplier<AuditCommands> auditSource) {
        this.callerSource = callerSource;
        this.access = access;
        this.auditSource = auditSource;
    }

    /** What one of the three steps does to an order. */
    private enum Step { READY, PICKED_UP, UNDO }

    /** How one read-decide-put of a step ended. */
    private enum Outcome { DONE, REFUSED, CONFLICT }

    /**
     * One page of the order list, carrying where the next one starts. A list, so the page binds a table to it;
     * the cursor rides along because a filtered page cannot say it from its rows alone (a search that stopped at
     * its bound has more to look at however few rows it found).
     */
    private static final class OrderPage extends ArrayList<StoreOrder> {
        @Serial
        private static final long serialVersionUID = 1L;

        private final String next;

        OrderPage(final List<StoreOrder> orders, final String next) {
            super(orders);
            this.next = next;
        }

        // List's contract defines equality by the rows alone, and a page must stay equal to any list of the same
        // orders (and symmetric with it), so the cursor takes no part. Spelled out because the scanner asks a
        // list subclass with a field of its own to say so.
        @Override
        public boolean equals(final Object other) {
            return super.equals(other);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    // ================================================================== the lists

    /**
     * One page of the organization's orders, newest first; empty for a caller who may not manage the store.
     *
     * @param status an {@link OrderStatus} name, or blank for every status.
     * @param search matched, whatever the case, against the order number, the buyer's name and the buyer's email;
     *               blank for none. A whole order number ({@code 1209-7K3Q}) is looked up on its own day instead
     *               of scanned for, so an old order is found by it.
     * @param before the cursor {@link #nextCursor} gave for the page before; blank for the first page.
     */
    public List<StoreOrder> orders(final String orgId, final String status, final String search,
            final String before) {
        if (!access.canManageStore(orgId) || isUnknownStatus(status)) {
            return List.of();
        }
        final OrderStatus wanted = statusOf(status);
        final String needle = (search == null || search.isBlank()) ? null : search.trim().toLowerCase(Locale.ROOT);
        final String cursor = Util.trimToNull(before);
        try {
            final List<LocalDate> days = daysNumbered(orgId, needle);
            return days.isEmpty() ? scan(orgId, wanted, needle, cursor) : numbered(orgId, wanted, needle, cursor, days);
        } catch (final RuntimeException ex) {
            log.error("Unable to list the store orders of {}", orgId, ex);
            PageFeedback.failure(Text.get("feedback.storeOrderAdmin.listFailed"));
            return List.of();
        }
    }

    /**
     * The {@code before} of the page after this one, or null when there is none. Hand it the list
     * {@link #orders} answered, as it is. A cursor under an EMPTY page means a search stopped at its bound with
     * nothing found yet: "Look further back" continues it.
     */
    public String nextCursor(final List<StoreOrder> page) {
        if (page instanceof OrderPage listed) {
            return listed.next;
        }
        return (page == null || page.size() < PAGE) ? null : page.get(page.size() - 1).getOrderId();
    }

    /**
     * The orders still to hand out, OLDEST first (the longest wait on top): paid, not picked up, and neither
     * canceled nor fully refunded. Among the newest {@link #PICKUP_SCAN_PAGES} pages of orders; kept for the
     * request.
     */
    public List<StoreOrder> pickupList(final String orgId) {
        if (!access.canManageStore(orgId)) {
            return List.of();
        }
        return RequestMemo.get(PICKUP_MEMO + orgId, () -> awaiting(orgId, PICKUP_SCAN_PAGES));
    }

    /**
     * How many orders wait to be handed out, for the Store card on the organization's hub: ONE bounded read (the
     * newest {@link #PAGE} orders), kept for the request. 0 for a caller who may not manage the store.
     */
    public int countToHandOut(final String orgId) {
        if (!access.canManageStore(orgId)) {
            return 0;
        }
        return RequestMemo.get(COUNT_MEMO + orgId, () -> awaiting(orgId, 1).size());
    }

    private List<StoreOrder> awaiting(final String orgId, final int pages) {
        final List<StoreOrder> waiting = new ArrayList<>();
        try {
            String cursor = null;
            for (int read = 0; read < pages; read++) {
                final List<StoreOrder> batch = DAO.getInstance().queryStoreOrdersPage(orgId, null, null, cursor, PAGE);
                batch.stream().filter(this::canMarkPickedUp).forEach(waiting::add);
                if (batch.size() < PAGE) {
                    break;
                }
                cursor = batch.get(batch.size() - 1).getOrderId();
            }
        } catch (final RuntimeException ex) {
            log.error("Unable to read the orders awaiting pickup of {}", orgId, ex);
            PageFeedback.failure(Text.get("feedback.storeOrderAdmin.listFailed"));
        }
        waiting.sort(Comparator.comparing(StoreOrder::getOrderId));
        return waiting;
    }

    /** One unfiltered page, or the matches found within {@link #MAX_SEARCH_PAGES} pages from the cursor on. */
    private OrderPage scan(final String orgId, final OrderStatus wanted, final String needle, final String cursor) {
        final List<StoreOrder> found = new ArrayList<>();
        String next = cursor;
        for (int read = 0; read < MAX_SEARCH_PAGES; read++) {
            final List<StoreOrder> batch = DAO.getInstance().queryStoreOrdersPage(orgId, null, null, next, PAGE);
            for (final StoreOrder order : batch) {
                if (matches(order, wanted, needle)) {
                    found.add(order);
                }
                if (found.size() == PAGE) {
                    // Full mid-batch: the next page starts after the last order LOOKED at, not after the batch.
                    return new OrderPage(found, order.getOrderId());
                }
            }
            if (batch.size() < PAGE) {
                return new OrderPage(found, null);
            }
            next = batch.get(batch.size() - 1).getOrderId();
        }
        // The bound, not the end: the cursor says where a further look would go on.
        return new OrderPage(found, next);
    }

    private static boolean matches(final StoreOrder order, final OrderStatus wanted, final String needle) {
        if (wanted != null && order.getStatus() != wanted) {
            return false;
        }
        return needle == null || holds(order.getOrderNumber(), needle) || holds(order.getBuyerName(), needle)
                || holds(order.getBuyerEmail(), needle);
    }

    private static boolean holds(final String value, final String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    /**
     * The days a whole order number can have been placed on: its month and day, this year and last (never a day
     * still to come). Empty when the search is not a whole order number, which sends it to the scan.
     */
    private List<LocalDate> daysNumbered(final String orgId, final String needle) {
        final Matcher number = ORDER_NUMBER.matcher(needle == null ? "" : needle.toUpperCase(Locale.ROOT));
        if (!number.matches()) {
            return List.of();
        }
        final LocalDate today = LocalDate.now(access.settingsOf(orgId).zone());
        final MonthDay day;
        try {
            day = MonthDay.of(Integer.parseInt(number.group(1)), Integer.parseInt(number.group(2)));
        } catch (final DateTimeException ex) {
            return List.of();
        }
        final List<LocalDate> days = new ArrayList<>();
        for (int year = today.getYear(); year >= today.getYear() - 1; year--) {
            if (day.isValidYear(year) && !day.atYear(year).isAfter(today)) {
                days.add(day.atYear(year));
            }
        }
        return days;
    }

    /**
     * The orders carrying one order number, newest first: a key query of each candidate day, a day wider on
     * both sides because the number's day is the store's own, and a store may have changed its zone since.
     */
    private OrderPage numbered(final String orgId, final OrderStatus wanted, final String needle,
            final String cursor, final List<LocalDate> days) {
        final List<StoreOrder> found = new ArrayList<>();
        if (cursor != null) {
            // A number names its orders outright, so there is no second page to ask for.
            return new OrderPage(found, null);
        }
        final ZoneId zone = access.settingsOf(orgId).zone();
        for (final LocalDate day : days) {
            final Period around = new Period(day.minusDays(1), day.plusDays(1), zone);
            DAO.getInstance().queryStoreOrders(orgId, around.fromUtc(), around.toUtcExclusive()).stream()
                    .filter(order -> needle.equalsIgnoreCase(order.getOrderNumber()))
                    .filter(order -> wanted == null || order.getStatus() == wanted)
                    .forEach(found::add);
        }
        found.sort(Comparator.comparing(StoreOrder::getOrderId).reversed());
        return new OrderPage(found, null);
    }

    // ================================================================== what the page offers

    /** Every status name, for the list's filter; label each with {@link #statusLabel}. */
    public List<String> statusChoices() {
        return Arrays.stream(OrderStatus.values()).map(Enum::name).toList();
    }

    /** A status name in the reader's language; "" for a name that is no status. */
    public String statusLabel(final String status) {
        final OrderStatus known = statusOf(status);
        return known == null ? "" : known.getLabel();
    }

    /** Whether "Ready for pickup" has anything to do: an open order not yet made ready or handed over. */
    public boolean canMarkReady(final StoreOrder order) {
        return canMarkPickedUp(order) && order.getReadyAt() == null;
    }

    /** Whether the order still waits to be handed over: not picked up, not canceled, not fully refunded. */
    public boolean canMarkPickedUp(final StoreOrder order) {
        return order != null && !isClosed(order) && !order.isPickedUp();
    }

    /** Whether a pickup can be taken back: the order was handed over and is neither canceled nor refunded. */
    public boolean canUndoPickedUp(final StoreOrder order) {
        return order != null && !isClosed(order) && order.isPickedUp();
    }

    private static boolean isClosed(final StoreOrder order) {
        return order.getStatus() == OrderStatus.CANCELLED || order.getStatus() == OrderStatus.REFUNDED;
    }

    private static OrderStatus statusOf(final String status) {
        return Arrays.stream(OrderStatus.values())
                .filter(known -> status != null && known.name().equals(status.trim()))
                .findFirst()
                .orElse(null);
    }

    private static boolean isUnknownStatus(final String status) {
        return status != null && !status.isBlank() && statusOf(status) == null;
    }

    // ================================================================== the three steps

    /** The order is packed and waiting: stamps {@code readyAt}; a NEW order becomes READY_FOR_PICKUP. */
    public boolean markReady(final String orgId, final String orderId) {
        return change(orgId, orderId, Step.READY);
    }

    /** The order was handed to its buyer: stamps {@code pickedUpAt} and {@code pickedUpBy} (the caller). */
    public boolean markPickedUp(final String orgId, final String orderId) {
        return change(orgId, orderId, Step.PICKED_UP);
    }

    /** Takes a pickup back (the wrong order was ticked): clears the two stamps, back to ready or new. */
    public boolean undoPickedUp(final String orgId, final String orderId) {
        return change(orgId, orderId, Step.UNDO);
    }

    private boolean change(final String orgId, final String orderId, final Step step) {
        if (!access.canManageStore(orgId)) {
            return PageFeedback.refuse(Text.get("feedback.shared.notAllowed"),
                    Text.get("feedback.storeOrderAdmin.staffOnly"));
        }
        Outcome outcome = attempt(orgId, orderId, step);
        if (outcome == Outcome.CONFLICT) {
            // The order changed between the read and the put (a refund from the processor, a colleague's click):
            // decide again on what is stored NOW, once. Looping further would only hide a real contention.
            outcome = attempt(orgId, orderId, step);
        }
        if (outcome == Outcome.CONFLICT) {
            auditSource.get().store(orgId, "order:" + orderId, false,
                    "Order step " + step + " not saved: the order changed twice while it was being saved");
            return PageFeedback.refuse(Text.get("feedback.storeOrderAdmin.changedMeanwhile"));
        }
        return outcome == Outcome.DONE;
    }

    /** One fresh read, one decision, one versioned put. */
    private Outcome attempt(final String orgId, final String orderId, final Step step) {
        final StoreOrder fresh;
        try {
            fresh = DAO.getInstance().getStoreOrder(orgId, orderId).orElse(null);
        } catch (final RuntimeException ex) {
            return notSaved(orgId, orderId, step, ex);
        }
        if (fresh == null) {
            PageFeedback.refuse(Text.get("feedback.storeOrders.unknownOrder"));
            return Outcome.REFUSED;
        }
        final String problem = problemOf(fresh, step);
        if (problem != null) {
            PageFeedback.refuse(problem);
            return Outcome.REFUSED;
        }
        if (isAlready(fresh, step)) {
            // A second click, or a colleague got there first: the order is where this step would put it.
            return Outcome.DONE;
        }
        final String was = describe(fresh);
        apply(fresh, step);
        try {
            if (!Boolean.TRUE.equals(DAO.getInstance().saveStoreOrder(fresh))) {
                return notSaved(orgId, orderId, step, null);
            }
        } catch (final ConditionalCheckFailedException ex) {
            return Outcome.CONFLICT;
        } catch (final RuntimeException | IOException ex) {
            return notSaved(orgId, orderId, step, ex);
        }
        forgetLists(orgId);
        auditSource.get().store(orgId, "order:" + orderId, true, "Order " + fresh.getOrderNumber() + " "
                + auditWords(step) + " (was " + was + ", now " + describe(fresh) + ")");
        PageFeedback.info(Text.get(doneKey(step), fresh.getOrderNumber()));
        return Outcome.DONE;
    }

    /**
     * Drops what this request kept of the organization's pickup list and count: the page reads them, runs the
     * step and draws them again in ONE request, and the row just handed over must not still be on the list (nor
     * the row just made ready still offer "Ready"). Other requests need nothing: neither is kept past one.
     */
    private static void forgetLists(final String orgId) {
        RequestMemo.forget(RequestMemo.facesRequestMap(), PICKUP_MEMO + orgId);
        RequestMemo.forget(RequestMemo.facesRequestMap(), COUNT_MEMO + orgId);
    }

    private Outcome notSaved(final String orgId, final String orderId, final Step step, final Exception cause) {
        log.error("Unable to save step {} of store order {} of {}", step, orderId, orgId, cause);
        auditSource.get().store(orgId, "order:" + orderId, false, "Order step " + step + " could not be saved");
        PageFeedback.refuse(Text.get("feedback.shared.unableToSave"), Text.get("feedback.storeOrderAdmin.notSaved"));
        return Outcome.REFUSED;
    }

    /** Why the order cannot take the step, as a sentence; null when it can. */
    private static String problemOf(final StoreOrder order, final Step step) {
        if (order.getStatus() == OrderStatus.CANCELLED) {
            return Text.get("feedback.storeOrderAdmin.orderCanceled", order.getOrderNumber());
        }
        if (order.getStatus() == OrderStatus.REFUNDED) {
            return Text.get("feedback.storeOrderAdmin.orderRefunded", order.getOrderNumber());
        }
        if (step == Step.READY && order.isPickedUp()) {
            return Text.get("feedback.storeOrderAdmin.alreadyPickedUp", order.getOrderNumber());
        }
        return null;
    }

    private static boolean isAlready(final StoreOrder order, final Step step) {
        return switch (step) {
            case READY -> order.getReadyAt() != null;
            case PICKED_UP -> order.isPickedUp();
            case UNDO -> !order.isPickedUp();
        };
    }

    /**
     * The step itself: the pickup stamps, and the status only where it IS the pickup status. A partly refunded
     * order keeps PARTIALLY_REFUNDED (the refund status follows the money, whatever the pickup did).
     */
    private void apply(final StoreOrder order, final Step step) {
        final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (step == Step.READY) {
            order.setReadyAt(now);
            order.setStatus(order.getStatus() == OrderStatus.NEW ? OrderStatus.READY_FOR_PICKUP : order.getStatus());
        } else if (step == Step.PICKED_UP) {
            order.setPickedUpAt(now);
            order.setPickedUpBy(callerSource.get().personId());
            order.setStatus(isPickupStatus(order) ? OrderStatus.PICKED_UP : order.getStatus());
        } else {
            order.setPickedUpAt(null);
            order.setPickedUpBy(null);
            order.setStatus(order.getStatus() == OrderStatus.PICKED_UP ? statusBeforePickup(order)
                    : order.getStatus());
        }
    }

    private static OrderStatus statusBeforePickup(final StoreOrder order) {
        return order.getReadyAt() != null ? OrderStatus.READY_FOR_PICKUP : OrderStatus.NEW;
    }

    private static boolean isPickupStatus(final StoreOrder order) {
        return order.getStatus() == OrderStatus.NEW || order.getStatus() == OrderStatus.READY_FOR_PICKUP;
    }

    /** Audit text stays English whatever language its reader's pages are in. */
    private static String auditWords(final Step step) {
        return switch (step) {
            case READY -> "marked ready for pickup";
            case PICKED_UP -> "handed over (picked up)";
            case UNDO -> "pickup undone";
        };
    }

    private static String doneKey(final Step step) {
        return switch (step) {
            case READY -> "feedback.storeOrderAdmin.markedReady";
            case PICKED_UP -> "feedback.storeOrderAdmin.markedPickedUp";
            case UNDO -> "feedback.storeOrderAdmin.pickupUndone";
        };
    }

    private static String describe(final StoreOrder order) {
        return order.getStatus() + (order.isPickedUp() ? ", picked up " + order.getPickedUpAt() + " UTC" : "")
                + (order.getReadyAt() != null ? ", ready " + order.getReadyAt() + " UTC" : "");
    }
}
