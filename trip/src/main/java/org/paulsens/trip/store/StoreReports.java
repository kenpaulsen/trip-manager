package org.paulsens.trip.store;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.OrderRefund;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.StoreAccounts;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.util.Csv;

/**
 * The store's reports ({@code docs/store.md}, "Reports"): pure folds over one organization's orders. No DAO, no
 * request, no bean, so every figure here can be checked against a list of orders written in a test.
 *
 * <p><b>The period rule.</b> A {@link Period} is a range of calendar days in the STORE's zone, both ends included.
 * <ul>
 *   <li>A SALE (its items, its sales and the tax collected on it) counts on the day the order was placed
 *       ({@code createdAt}), whatever became of the order later.</li>
 *   <li>A REFUND counts on the day it was MADE ({@link OrderRefund#getAt}), not on the day of its sale: a sales
 *       tax return takes a refund off the period it was given back in. So a period's refunds can belong to
 *       orders placed before it, and every function here takes a list that reaches back
 *       ({@link Period#lookbackUtc}) and sorts the orders out itself.</li>
 *   <li>A refunded amount no {@link OrderRefund} dates (an order whose cumulative {@code refundedCents} differs
 *       from what its dated refunds add up to) counts on the day of its SALE: the only date the order has for
 *       it. So a period's refunds always add up to what the orders say was refunded, dated or not.</li>
 *   <li>A refund the processor took back is a NEGATIVE refund on the day it was taken back.</li>
 * </ul>
 *
 * <p><b>Nothing is recomputed.</b> An order's tax was final when it was paid; a report SUMS the stored figures
 * (the order's total and tax, each line's taxable and exempt part). The one thing derived is the split of a
 * jurisdiction's tax over its levels ("State", "City"), which no order stores: {@link #allocate} divides the
 * summed tax by the levels' rates so that the parts add up to it exactly.
 *
 * <p>All money is long cents. A CSV writes it as a plain decimal ({@code 1234.56}), dates as ISO days in the
 * store's zone, and typed text through {@link Csv#typed}.
 */
public final class StoreReports {

    /**
     * How many days before a period a report still looks for the orders refunded during it. A refund made more
     * than this long after its sale is not found by the period it was made in; it still shows on the order.
     */
    public static final int REFUND_LOOKBACK_DAYS = 366;

    // CSV headers stay ENGLISH in every language, on purpose: an accountant's import (QuickBooks above all)
    // and a saved spreadsheet key on the column names, so a translated header would break last month's mapping.
    static final List<String> ORDERS_HEADER = List.of("Order Number", "Order ID", "Order Date", "Order Time",
            "Buyer", "Email", "Status", "Items", "Subtotal", "Tax", "Total", "Refunded To Date",
            "Tax Refunded To Date", "Payment Method", "Payment Reference", "Pickup Location", "Picked Up At");
    static final List<String> LINES_HEADER = List.of("Order Number", "Order ID", "Order Date", "Buyer", "Email",
            "Status", "Product", "Options", "SKU", "Product ID", "Variant ID", "Category", "Unit Price", "Quantity",
            "Line Total", "Tax Category", "Taxable", "Exempt", "Exempt Reason", "Tax Rate %", "Tax", "Jurisdiction",
            "Final Sale", "Trip IDs", "Pickup Location");
    static final List<String> TAX_HEADER = List.of("Row Type", "Jurisdiction", "Detail", "Tax Rate %",
            "Gross Sales", "Exempt Sales", "Taxable Sales", "Tax Collected", "Refunded Sales", "Tax Refunded",
            "Net Tax", "Period From", "Period To");
    static final List<String> ROSTER_HEADER = List.of("Buyer", "Email", "Order Number", "Order Date", "Product",
            "Options", "Quantity", "Status", "Picked Up", "Picked Up At");
    /** QuickBooks Online's journal entry import, column for column. */
    static final List<String> JOURNAL_HEADER = List.of("JournalNo", "JournalDate", "AccountName", "Debits",
            "Credits", "Description", "Name");

    /** {@link #TAX_HEADER}'s first column: a jurisdiction's totals, one of its levels, one exempt reason. */
    static final String ROW_JURISDICTION = "JURISDICTION";
    static final String ROW_LEVEL = "LEVEL";
    static final String ROW_EXEMPT = "EXEMPT";

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    /** Spelled out: {@code LocalDateTime.toString()} drops the seconds of a whole minute. */
    private static final DateTimeFormatter LOCAL_STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT);
    private static final DateTimeFormatter COMPACT_DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final int STAMP_LENGTH = 14;
    private static final int CENTS_PER_UNIT = 100;
    private static final int TWO_DIGITS = 10;

    private StoreReports() {
    }

    // ================================================================== the period

    /**
     * A range of calendar days in the store's zone, both ends included.
     *
     * @param from the first day.
     * @param to   the last day; never before {@code from} when built by {@link #of}.
     * @param zone the store's zone: what "December 1" means for this seller.
     */
    public record Period(LocalDate from, LocalDate to, ZoneId zone) {

        /**
         * The period two ISO dates ({@code yyyy-MM-dd}) name. A blank or unreadable date is filled in from the
         * other one's month, and from the current month when both are missing: so nothing at all is the current
         * month, and a lone "from" runs to the end of its month. Dates given the wrong way round are swapped.
         *
         * @param today today in the store's zone.
         */
        public static Period of(final String from, final String to, final ZoneId zone, final LocalDate today) {
            final LocalDate first = parse(from);
            final LocalDate last = parse(to);
            final LocalDate anchor = (first != null) ? first : (last != null) ? last : today;
            final LocalDate start = (first != null) ? first : anchor.withDayOfMonth(1);
            final LocalDate end = (last != null) ? last : anchor.withDayOfMonth(anchor.lengthOfMonth());
            return end.isBefore(start) ? new Period(end, start, zone) : new Period(start, end, zone);
        }

        private static LocalDate parse(final String text) {
            if (text == null || text.isBlank()) {
                return null;
            }
            try {
                return LocalDate.parse(text.trim());
            } catch (final DateTimeException ex) {
                return null;
            }
        }

        /** The period's first instant, in UTC: the low end of an order-id key range. */
        public LocalDateTime fromUtc() {
            return utc(from);
        }

        /** The first instant AFTER the period, in UTC: the exclusive high end of an order-id key range. */
        public LocalDateTime toUtcExclusive() {
            return utc(to.plusDays(1));
        }

        /** Where a report's read starts: {@link #REFUND_LOOKBACK_DAYS} before the period, for its refunds. */
        public LocalDateTime lookbackUtc() {
            return utc(from.minusDays(REFUND_LOOKBACK_DAYS));
        }

        /** Whether a UTC stamp falls on one of the period's days in the store's zone; false for null. */
        public boolean holds(final LocalDateTime utc) {
            return utc != null && !utc.isBefore(fromUtc()) && utc.isBefore(toUtcExclusive());
        }

        /** A UTC stamp as the store's own clock read it. */
        public LocalDateTime local(final LocalDateTime utc) {
            return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime();
        }

        /** The store's calendar day of a UTC stamp. */
        public LocalDate dayOf(final LocalDateTime utc) {
            return local(utc).toLocalDate();
        }

        // Midnight in the zone, not a fixed offset: a day that starts or ends a daylight-saving change is
        // 23 or 25 hours long, and an order a minute either side of midnight must land on its own day.
        private LocalDateTime utc(final LocalDate day) {
            return day.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        }
    }

    // ================================================================== the rows

    /**
     * The period at a glance.
     *
     * @param orders           orders placed in the period.
     * @param items            the quantities of their lines, added up.
     * @param grossCents       what those orders charged before tax.
     * @param taxCents         the tax collected on them.
     * @param refundedCents    everything refunded DURING the period, tax included, on orders of any date.
     * @param netCents         what was received and kept: sales plus tax, less the refunds.
     * @param refundedTaxCents the part of {@code refundedCents} that was tax.
     */
    public record Summary(int orders, int items, long grossCents, long taxCents, long refundedCents, long netCents,
            long refundedTaxCents) {

        /** Everything the period's orders charged: sales plus tax. */
        public long receivedCents() {
            return grossCents + taxCents;
        }

        /** Sales before tax, less the refunded sales. */
        public long netSalesCents() {
            return grossCents - (refundedCents - refundedTaxCents);
        }

        /** The tax still owed for the period: collected less refunded. */
        public long netTaxCents() {
            return taxCents - refundedTaxCents;
        }
    }

    /** One product in one choice of options ("L / Navy"; "" for a product without options). */
    public record ProductRow(String productId, String title, String optionLabel, int quantity, long salesCents) {

        private ProductRow plus(final ProductRow more) {
            return new ProductRow(productId, title, optionLabel, quantity + more.quantity,
                    salesCents + more.salesCents);
        }

        private String sortTitle() {
            return title.toLowerCase(Locale.ROOT);
        }
    }

    /**
     * One jurisdiction at one rate: what a sales tax return asks for.
     *
     * @param jurisdictionLabel  who the tax is for, as the pickup location named it; "" for none.
     * @param ratePpm            the combined rate in parts per million; 0 for sales no tax was collected on.
     * @param taxableCents       sales the rate applied to.
     * @param exemptCents        sales it did not apply to ({@code exempt} says why).
     * @param taxCents           tax collected on the period's orders.
     * @param refundedSalesCents sales refunded DURING the period, before tax.
     * @param refundedTaxCents   tax refunded during the period.
     * @param exempt             {@code exemptCents} by reason.
     * @param levels             the tax divided over the location's levels; empty when it named none.
     */
    public record TaxRow(String jurisdictionLabel, int ratePpm, long taxableCents, long exemptCents, long taxCents,
            long refundedSalesCents, long refundedTaxCents, List<ExemptRow> exempt, List<LevelRow> levels) {

        /** Every sale in the jurisdiction, taxed or not. */
        public long grossCents() {
            return taxableCents + exemptCents;
        }

        /** The tax owed: collected less refunded. */
        public long netTaxCents() {
            return taxCents - refundedTaxCents;
        }

        /** The rate as percent text with no trailing zeros ("8.375"): what a page and the file show. */
        public String ratePercent() {
            return TaxRates.percentText(ratePpm);
        }

        private String sortLabel() {
            return jurisdictionLabel.toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Sales that were not taxed, for one reason.
     *
     * @param reason the calculator's stable code ({@code TaxResult.CATEGORY_EXEMPT}, ...); "" for none recorded.
     */
    public record ExemptRow(String reason, long cents) {
    }

    /**
     * One level's share of a jurisdiction's tax.
     *
     * @param label the level ("State"); "" for the part of the rate no level names.
     * @param ppm   the level's rate in parts per million.
     */
    public record LevelRow(String label, int ppm, long taxCents, long refundedTaxCents) {

        /** The level's rate as percent text with no trailing zeros ("6.25"). */
        public String ratePercent() {
            return TaxRates.percentText(ppm);
        }

        public long netTaxCents() {
            return taxCents - refundedTaxCents;
        }
    }

    /**
     * What sold for one trip. A product that names several trips counts under each of them, so these rows
     * overlap and are not to be added up.
     */
    public record TripRow(String tripId, String tripTitle, int quantity, long salesCents) {

        private TripRow plus(final TripRow more) {
            return new TripRow(tripId, tripTitle, quantity + more.quantity, salesCents + more.salesCents);
        }

        private String sortTitle() {
            return tripTitle.toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Who ordered what: one line of one order, for handing items out.
     *
     * @param pickedUpAt when the order was handed over, on the store's clock; null when it has not been.
     */
    public record RosterRow(String orderId, String orderNumber, String buyerName, String buyerEmail,
            String productId, String title, String optionLabel, int quantity, OrderStatus status, boolean pickedUp,
            LocalDateTime pickedUpAt) {

        private String sortName() {
            return buyerName.toLowerCase(Locale.ROOT);
        }
    }

    /**
     * A product's quantities as a grid, the first option down the side and the rest across the top: the sheet a
     * vendor order is written from ("Size" by "Color"). A product with one option has the single column "", and
     * one with none the single cell.
     *
     * @param rowName    the first option's name ("Size"); "" for none.
     * @param columnName the other options' names ("Color"); "" for none.
     * @param quantities the cells, keyed by row then column; read them through {@link #quantity}.
     */
    public record OrderSheet(String productId, String title, String rowName, String columnName, List<String> rows,
            List<String> columns, Map<List<String>, Integer> quantities) {

        public int quantity(final String row, final String column) {
            return quantities.getOrDefault(List.of(row, column), 0);
        }

        public int rowTotal(final String row) {
            return columns.stream().mapToInt(column -> quantity(row, column)).sum();
        }

        public int columnTotal(final String column) {
            return rows.stream().mapToInt(row -> quantity(row, column)).sum();
        }

        public int total() {
            return quantities.values().stream().mapToInt(Integer::intValue).sum();
        }

        /** Whether the grid has a second dimension worth drawing. */
        public boolean hasColumns() {
            return !columnName.isEmpty();
        }
    }

    /**
     * How an order was paid, for the orders export; the caller reads it from the order's payment.
     *
     * @param method    the processor and method ("STRIPE", "OFFLINE CHECK").
     * @param reference the processor's own reference for the money, as its dashboard shows it.
     */
    public record PaymentRef(String method, String reference) {
    }

    /**
     * One line of a journal entry. Exactly one of the two amounts is set.
     *
     * @param journalNo the entry the line belongs to; every line of an entry carries the same one.
     * @param date      the store's calendar day the entry is for.
     */
    public record JournalLine(String journalNo, LocalDate date, String account, long debitCents, long creditCents,
            String description) {

        /** A debit of {@code cents}; a negative amount is the same money on the credit side. */
        static JournalLine debit(final String journalNo, final LocalDate date, final String account,
                final long cents, final String description) {
            return (cents >= 0) ? new JournalLine(journalNo, date, account, cents, 0L, description)
                    : new JournalLine(journalNo, date, account, 0L, -cents, description);
        }

        static JournalLine credit(final String journalNo, final LocalDate date, final String account,
                final long cents, final String description) {
            return debit(journalNo, date, account, -cents, description);
        }

        private boolean isEmpty() {
            return debitCents == 0L && creditCents == 0L;
        }
    }

    /** One refund with the order it reduces, dated by the period rule. */
    private record Refund(StoreOrder order, LocalDateTime at, long cents, long taxCents) {

        private long salesCents() {
            return cents - taxCents;
        }
    }

    // ================================================================== sorting orders into a period

    private static List<StoreOrder> safe(final List<StoreOrder> orders) {
        return orders == null ? List.of() : orders;
    }

    private static List<OrderLine> linesOf(final StoreOrder order) {
        return order.getLines() == null ? List.of() : order.getLines();
    }

    /** When the order was placed (UTC): its stamp, else the second its id starts with; null when it has neither. */
    static LocalDateTime placedAt(final StoreOrder order) {
        if (order.getCreatedAt() != null) {
            return order.getCreatedAt();
        }
        final String id = order.getOrderId();
        if (id == null || id.length() < STAMP_LENGTH) {
            return null;
        }
        try {
            return LocalDateTime.parse(id.substring(0, STAMP_LENGTH), STAMP);
        } catch (final DateTimeException ex) {
            return null;
        }
    }

    /** The orders placed in the period, oldest first. */
    static List<StoreOrder> placedIn(final List<StoreOrder> orders, final Period period) {
        return safe(orders).stream()
                .filter(order -> period.holds(placedAt(order)))
                .sorted(Comparator.comparing(StoreReports::placedAt))
                .toList();
    }

    /** Every refund of one order: the dated ones, then whatever part of the cumulative figures none of them dates. */
    private static List<Refund> refundsOf(final StoreOrder order) {
        final List<Refund> made = new ArrayList<>();
        long cents = 0L;
        long taxCents = 0L;
        for (final OrderRefund refund : order.getRefunds()) {
            final LocalDateTime at = (refund.getAt() != null) ? refund.getAt() : placedAt(order);
            made.add(new Refund(order, at, refund.getCents(), refund.getTaxCents()));
            cents += refund.getCents();
            taxCents += refund.getTaxCents();
        }
        final long undated = order.getRefundedCents() - cents;
        final long undatedTax = order.getRefundedTaxCents() - taxCents;
        if (undated != 0L || undatedTax != 0L) {
            made.add(new Refund(order, placedAt(order), undated, undatedTax));
        }
        return made;
    }

    /** The refunds MADE in the period, on orders of any date, oldest first. */
    private static List<Refund> refundsIn(final List<StoreOrder> orders, final Period period) {
        return safe(orders).stream()
                .flatMap(order -> refundsOf(order).stream())
                .filter(refund -> period.holds(refund.at()))
                .sorted(Comparator.comparing(Refund::at))
                .toList();
    }

    /** What the order charged before tax. Summed from the order's own totals, so it always ties to the money. */
    private static long salesCents(final StoreOrder order) {
        return order.getTotalCents() - order.getTaxCents();
    }

    private static String text(final String value) {
        return value == null ? "" : value;
    }

    /** An enum as its stable name: what a file holds, whatever language its reader's pages are in. */
    private static String code(final Enum<?> value) {
        return value == null ? "" : value.name();
    }

    // ================================================================== the reports

    public static Summary summary(final List<StoreOrder> orders, final Period period) {
        final List<StoreOrder> placed = placedIn(orders, period);
        final List<Refund> refunds = refundsIn(orders, period);
        final long gross = placed.stream().mapToLong(StoreReports::salesCents).sum();
        final long tax = placed.stream().mapToLong(StoreOrder::getTaxCents).sum();
        final long refunded = refunds.stream().mapToLong(Refund::cents).sum();
        final long refundedTax = refunds.stream().mapToLong(Refund::taxCents).sum();
        return new Summary(placed.size(), placed.stream().mapToInt(StoreOrder::getItemCount).sum(), gross, tax,
                refunded, gross + tax - refunded, refundedTax);
    }

    /**
     * Quantity and sales per product and choice of options, by title; a product's choices stay in the order they
     * were first bought. Sales are the lines' own totals, before tax.
     */
    public static List<ProductRow> byProduct(final List<StoreOrder> orders, final Period period) {
        final Map<List<String>, ProductRow> rows = new LinkedHashMap<>();
        for (final StoreOrder order : placedIn(orders, period)) {
            for (final OrderLine line : linesOf(order)) {
                rows.merge(List.of(text(line.getProductId()), line.getOptionLabel()),
                        new ProductRow(text(line.getProductId()), text(line.getTitle()), line.getOptionLabel(),
                                line.getQuantity(), line.getLineCents()),
                        ProductRow::plus);
            }
        }
        return rows.values().stream().sorted(Comparator.comparing(ProductRow::sortTitle)).toList();
    }

    /**
     * Sales, exempt sales and tax per jurisdiction and rate, by label. An order belongs to the jurisdiction of
     * the pickup location it chose, as the order snapshotted it; a location whose breakdown by level changed
     * during the period shows once per breakdown.
     */
    public static List<TaxRow> taxByJurisdiction(final List<StoreOrder> orders, final Period period) {
        final Map<String, TaxTally> tallies = new LinkedHashMap<>();
        for (final StoreOrder order : placedIn(orders, period)) {
            tallyOf(tallies, order).sale(order);
        }
        for (final Refund refund : refundsIn(orders, period)) {
            tallyOf(tallies, refund.order()).refund(refund);
        }
        return tallies.values().stream()
                .map(TaxTally::row)
                .sorted(Comparator.comparing(TaxRow::sortLabel).thenComparingInt(TaxRow::ratePpm))
                .toList();
    }

    /**
     * Quantity and sales per trip, for the lines whose product named trips, by title.
     *
     * @param titleOf a trip id to the title to show; the caller's, because a title is read, not stored.
     */
    public static List<TripRow> byTrip(final List<StoreOrder> orders, final Period period,
            final UnaryOperator<String> titleOf) {
        final Map<String, TripRow> rows = new LinkedHashMap<>();
        for (final StoreOrder order : placedIn(orders, period)) {
            for (final OrderLine line : linesOf(order)) {
                for (final String tripId : tripIdsOf(line)) {
                    rows.merge(tripId, new TripRow(tripId, text(titleOf.apply(tripId)), line.getQuantity(),
                            line.getLineCents()), TripRow::plus);
                }
            }
        }
        return rows.values().stream()
                .sorted(Comparator.comparing(TripRow::sortTitle).thenComparing(TripRow::tripId))
                .toList();
    }

    private static Set<String> tripIdsOf(final OrderLine line) {
        return line.getTripIds() == null ? Set.of() : new LinkedHashSet<>(line.getTripIds());
    }

    /**
     * Who ordered a product, by buyer: every line of it on an order placed in the period, whatever the order's
     * status (the row says it, so a refunded order is seen and not handed out).
     *
     * @param productId the product; blank for every product.
     */
    public static List<RosterRow> roster(final List<StoreOrder> orders, final Period period,
            final String productId) {
        final List<RosterRow> rows = new ArrayList<>();
        for (final StoreOrder order : placedIn(orders, period)) {
            for (final OrderLine line : linesOf(order)) {
                if (isProduct(line, productId)) {
                    rows.add(rosterRow(order, line, period));
                }
            }
        }
        rows.sort(Comparator.comparing(RosterRow::sortName).thenComparing(RosterRow::orderId));
        return List.copyOf(rows);
    }

    private static boolean isProduct(final OrderLine line, final String productId) {
        return productId == null || productId.isBlank() || productId.equals(line.getProductId());
    }

    private static RosterRow rosterRow(final StoreOrder order, final OrderLine line, final Period period) {
        final LocalDateTime pickedUpAt = order.isPickedUp() ? period.local(order.getPickedUpAt()) : null;
        return new RosterRow(text(order.getOrderId()), text(order.getOrderNumber()), text(order.getBuyerName()),
                text(order.getBuyerEmail()), text(line.getProductId()), text(line.getTitle()),
                line.getOptionLabel(), line.getQuantity(), order.getStatus(), order.isPickedUp(), pickedUpAt);
    }

    /**
     * One product's order sheet for the period. A canceled or fully refunded order is left out (nothing is to be
     * ordered for it); a partly refunded one counts whole, since an order does not say which item was refunded.
     *
     * @param rowOrder    the first option's values in the order to show them (the product's own, "S, M, L");
     *                    every one of them gets a row, bought or not, and a value sold but no longer offered
     *                    follows them.
     * @param columnOrder the same for the second option; empty for a product with one option, or three.
     */
    public static OrderSheet orderSheet(final List<StoreOrder> orders, final Period period, final String productId,
            final List<String> rowOrder, final List<String> columnOrder) {
        final Map<List<String>, Integer> quantities = new LinkedHashMap<>();
        final Set<String> rows = new LinkedHashSet<>(rowOrder == null ? List.of() : rowOrder);
        final Set<String> columns = new LinkedHashSet<>(columnOrder == null ? List.of() : columnOrder);
        OrderLine sample = null;
        for (final StoreOrder order : placedIn(orders, period)) {
            for (final OrderLine line : linesOf(order)) {
                if (isOrdered(order) && productId != null && productId.equals(line.getProductId())) {
                    final List<String> cell = cellOf(new ArrayList<>(optionsOf(line).values()));
                    rows.add(cell.get(0));
                    columns.add(cell.get(1));
                    quantities.merge(cell, line.getQuantity(), Integer::sum);
                    sample = line;
                }
            }
        }
        if (columns.isEmpty()) {
            columns.add("");
        }
        final List<String> names = cellOf(sample == null ? List.of() : new ArrayList<>(optionsOf(sample).keySet()));
        return new OrderSheet(text(productId), sample == null ? "" : text(sample.getTitle()), names.get(0),
                names.get(1), List.copyOf(rows), List.copyOf(columns), Map.copyOf(quantities));
    }

    private static boolean isOrdered(final StoreOrder order) {
        return order.getStatus() != OrderStatus.CANCELLED && order.getStatus() != OrderStatus.REFUNDED;
    }

    private static Map<String, String> optionsOf(final OrderLine line) {
        return line.getOptions() == null ? Map.of() : line.getOptions();
    }

    /** A line's option values (or names) as the grid's two coordinates: the first, then the rest joined. */
    private static List<String> cellOf(final List<String> parts) {
        final String first = parts.isEmpty() ? "" : text(parts.get(0));
        final String rest = parts.size() < 2 ? ""
                : String.join(" / ", parts.subList(1, parts.size()).stream().map(StoreReports::text).toList());
        return List.of(first, rest);
    }

    // ================================================================== tax, by jurisdiction

    private static TaxTally tallyOf(final Map<String, TaxTally> tallies, final StoreOrder order) {
        final TaxTally fresh = new TaxTally(order);
        return tallies.computeIfAbsent(fresh.key(), key -> fresh);
    }

    /** One jurisdiction's running totals. */
    private static final class TaxTally {
        private final String label;
        private final int ratePpm;
        private final List<TaxLevel> levels;
        private final Map<String, Long> exemptByReason = new TreeMap<>();
        private long taxableCents;
        private long exemptCents;
        private long taxCents;
        private long refundedSalesCents;
        private long refundedTaxCents;

        TaxTally(final StoreOrder order) {
            final PickupSnapshot pickup = order.getPickup();
            // A store that collected nothing reports at rate 0, whatever rate its pickup location carries.
            final boolean collected = order.getTaxMode() != null && order.getTaxMode() != TaxMode.NONE;
            this.label = (pickup == null) ? "" : text(pickup.getJurisdictionLabel());
            this.ratePpm = !collected ? 0 : (pickup != null) ? pickup.getRatePpm() : highestLineRate(order);
            this.levels = (collected && pickup != null && pickup.getLevels() != null) ? pickup.getLevels() : List.of();
        }

        private static int highestLineRate(final StoreOrder order) {
            return linesOf(order).stream().mapToInt(OrderLine::getRatePpm).max().orElse(0);
        }

        String key() {
            return label + '\u0000' + ratePpm + '\u0000' + levels;
        }

        void sale(final StoreOrder order) {
            taxCents += order.getTaxCents();
            for (final OrderLine line : linesOf(order)) {
                taxableCents += line.getTaxableCents();
                exemptCents += line.getExemptCents();
                if (line.getExemptCents() != 0L) {
                    exemptByReason.merge(text(line.getExemptReason()), line.getExemptCents(), Long::sum);
                }
            }
        }

        void refund(final Refund refund) {
            refundedSalesCents += refund.salesCents();
            refundedTaxCents += refund.taxCents();
        }

        TaxRow row() {
            final List<ExemptRow> exempt = exemptByReason.entrySet().stream()
                    .map(entry -> new ExemptRow(entry.getKey(), entry.getValue()))
                    .toList();
            return new TaxRow(label, ratePpm, taxableCents, exemptCents, taxCents, refundedSalesCents,
                    refundedTaxCents, exempt, levelRows());
        }

        private List<LevelRow> levelRows() {
            if (levels.isEmpty()) {
                return List.of();
            }
            final List<TaxLevel> parts = new ArrayList<>(levels);
            final int named = levels.stream().mapToInt(TaxLevel::getPpm).sum();
            if (named < ratePpm) {
                // The levels say how PART of the rate divides: the rest is real tax and gets its own row.
                parts.add(new TaxLevel(null, ratePpm - named));
            }
            final List<Integer> weights = parts.stream().map(TaxLevel::getPpm).toList();
            final long[] collected = allocate(taxCents, weights);
            final long[] refunded = allocate(refundedTaxCents, weights);
            final List<LevelRow> rows = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                rows.add(new LevelRow(text(parts.get(i).getLabel()), parts.get(i).getPpm(), collected[i],
                        refunded[i]));
            }
            return rows;
        }
    }

    /**
     * Divides {@code total} in proportion to {@code weights} so that the parts add up to it EXACTLY: each part
     * rounded down, then the cents left over handed out one each to the largest remainders (the earlier part on
     * a tie). All zero weights give all zero parts, the whole on the first. A negative total (a period whose
     * refunds were taken back) divides like its size and keeps its sign.
     */
    static long[] allocate(final long total, final List<Integer> weights) {
        if (total < 0L) {
            return Arrays.stream(allocate(-total, weights)).map(part -> -part).toArray();
        }
        final long[] parts = new long[weights.size()];
        final long sum = weights.stream().mapToLong(Integer::longValue).sum();
        if (parts.length == 0) {
            return parts;
        }
        if (sum <= 0L) {
            parts[0] = total;
            return parts;
        }
        final long[] remainders = new long[parts.length];
        long left = total;
        for (int i = 0; i < parts.length; i++) {
            parts[i] = total * weights.get(i) / sum;
            remainders[i] = total * weights.get(i) % sum;
            left -= parts[i];
        }
        for (; left > 0L; left--) {
            final int next = largest(remainders);
            parts[next]++;
            remainders[next] = -1L;
        }
        return parts;
    }

    private static int largest(final long[] values) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (values[i] > values[best]) {
                best = i;
            }
        }
        return best;
    }

    // ================================================================== the journal

    /**
     * The period as bookkeeping: per day of the store's calendar, ONE entry for the day's sales (debit the
     * clearing account for everything received; credit sales, and sales tax payable once per jurisdiction) and
     * ONE for the day's refunds (debit refunds, and sales tax payable for the tax given back; credit clearing).
     * A day with neither has no entry, and a line of zero is left out.
     *
     * @throws IllegalStateException when an entry's debits and credits differ: a file that does not balance must
     *                               never reach an accountant, so nothing is produced instead.
     */
    public static List<JournalLine> journal(final List<StoreOrder> orders, final Period period,
            final StoreAccounts accounts) {
        final StoreAccounts names = (accounts == null) ? new StoreAccounts() : accounts;
        final Map<LocalDate, List<StoreOrder>> sales = new TreeMap<>();
        for (final StoreOrder order : placedIn(orders, period)) {
            sales.computeIfAbsent(period.dayOf(placedAt(order)), day -> new ArrayList<>()).add(order);
        }
        final Map<LocalDate, List<Refund>> refunds = new TreeMap<>();
        for (final Refund refund : refundsIn(orders, period)) {
            refunds.computeIfAbsent(period.dayOf(refund.at()), day -> new ArrayList<>()).add(refund);
        }
        final List<JournalLine> journal = new ArrayList<>();
        for (LocalDate day = period.from(); !day.isAfter(period.to()); day = day.plusDays(1)) {
            if (sales.containsKey(day)) {
                journal.addAll(balanced(salesEntry(day, sales.get(day), names)));
            }
            if (refunds.containsKey(day)) {
                journal.addAll(balanced(refundEntry(day, refunds.get(day), names)));
            }
        }
        return journal;
    }

    private static List<JournalLine> salesEntry(final LocalDate day, final List<StoreOrder> orders,
            final StoreAccounts names) {
        final String journalNo = "STORE-S-" + day.format(COMPACT_DAY);
        final Map<String, Long> taxByLabel = new TreeMap<>();
        for (final StoreOrder order : orders) {
            taxByLabel.merge(jurisdictionOf(order), order.getTaxCents(), Long::sum);
        }
        final List<JournalLine> entry = new ArrayList<>();
        entry.add(JournalLine.debit(journalNo, day, names.getClearing(),
                orders.stream().mapToLong(StoreOrder::getTotalCents).sum(),
                "Store orders received, " + day + ", orders: " + orders.size()));
        entry.add(JournalLine.credit(journalNo, day, names.getSales(),
                orders.stream().mapToLong(StoreReports::salesCents).sum(), "Store sales before tax, " + day));
        for (final Map.Entry<String, Long> tax : taxByLabel.entrySet()) {
            entry.add(JournalLine.credit(journalNo, day, names.getSalesTaxPayable(), tax.getValue(),
                    described("Sales tax collected", tax.getKey())));
        }
        return entry;
    }

    private static List<JournalLine> refundEntry(final LocalDate day, final List<Refund> refunds,
            final StoreAccounts names) {
        final String journalNo = "STORE-R-" + day.format(COMPACT_DAY);
        final Map<String, Long> taxByLabel = new TreeMap<>();
        for (final Refund refund : refunds) {
            taxByLabel.merge(jurisdictionOf(refund.order()), refund.taxCents(), Long::sum);
        }
        final List<JournalLine> entry = new ArrayList<>();
        entry.add(JournalLine.debit(journalNo, day, names.getRefunds(),
                refunds.stream().mapToLong(Refund::salesCents).sum(),
                "Store refunds before tax, " + day + ", refunds: " + refunds.size()));
        for (final Map.Entry<String, Long> tax : taxByLabel.entrySet()) {
            entry.add(JournalLine.debit(journalNo, day, names.getSalesTaxPayable(), tax.getValue(),
                    described("Sales tax refunded", tax.getKey())));
        }
        entry.add(JournalLine.credit(journalNo, day, names.getClearing(),
                refunds.stream().mapToLong(Refund::cents).sum(), "Store refunds paid out, " + day));
        return entry;
    }

    private static String jurisdictionOf(final StoreOrder order) {
        return order.getPickup() == null ? "" : text(order.getPickup().getJurisdictionLabel());
    }

    private static String described(final String what, final String jurisdiction) {
        return jurisdiction.isEmpty() ? what : what + ": " + jurisdiction;
    }

    /**
     * The entry without its zero lines, once its debits are known to equal its credits to the cent. Package-visible
     * for its test: the two entries {@link #journal} builds balance by construction, so only a hand-built entry
     * can show that one which does not is refused.
     */
    static List<JournalLine> balanced(final List<JournalLine> entry) {
        final long debits = entry.stream().mapToLong(JournalLine::debitCents).sum();
        final long credits = entry.stream().mapToLong(JournalLine::creditCents).sum();
        if (debits != credits) {
            throw new IllegalStateException("Journal entry " + entry.get(0).journalNo() + " does not balance: debits "
                    + money(debits) + ", credits " + money(credits));
        }
        return entry.stream().filter(line -> !line.isEmpty()).toList();
    }

    // ================================================================== CSV

    /**
     * One row per order placed in the period.
     *
     * @param paymentOf how each order was paid; may answer null for an order whose payment cannot be read, which
     *                  then shows the payment id as its reference.
     */
    public static String ordersCsv(final List<StoreOrder> orders, final Period period,
            final Function<StoreOrder, PaymentRef> paymentOf) {
        final List<List<String>> records = new ArrayList<>();
        records.add(ORDERS_HEADER);
        for (final StoreOrder order : placedIn(orders, period)) {
            records.add(orderRecord(order, period, paymentOf.apply(order)));
        }
        return Csv.document(records);
    }

    private static List<String> orderRecord(final StoreOrder order, final Period period, final PaymentRef paid) {
        final LocalDateTime placed = period.local(placedAt(order));
        final String reference = (paid == null || paid.reference() == null) ? order.getPaymentId() : paid.reference();
        return List.of(text(order.getOrderNumber()), text(order.getOrderId()), placed.toLocalDate().toString(),
                placed.format(TIME), Csv.typed(order.getBuyerName()), Csv.typed(order.getBuyerEmail()),
                code(order.getStatus()), Integer.toString(order.getItemCount()), money(order.getSubtotalCents()),
                money(order.getTaxCents()), money(order.getTotalCents()), money(order.getRefundedCents()),
                money(order.getRefundedTaxCents()), Csv.typed(paid == null ? null : paid.method()),
                Csv.typed(reference), Csv.typed(pickupName(order)), stamp(order.getPickedUpAt(), period));
    }

    /** One row per line of every order placed in the period, with every tax field the line snapshotted. */
    public static String linesCsv(final List<StoreOrder> orders, final Period period) {
        final List<List<String>> records = new ArrayList<>();
        records.add(LINES_HEADER);
        for (final StoreOrder order : placedIn(orders, period)) {
            for (final OrderLine line : linesOf(order)) {
                records.add(lineRecord(order, line, period));
            }
        }
        return Csv.document(records);
    }

    private static List<String> lineRecord(final StoreOrder order, final OrderLine line, final Period period) {
        return List.of(text(order.getOrderNumber()), text(order.getOrderId()),
                period.dayOf(placedAt(order)).toString(), Csv.typed(order.getBuyerName()),
                Csv.typed(order.getBuyerEmail()), code(order.getStatus()), Csv.typed(line.getTitle()),
                Csv.typed(line.getOptionLabel()), Csv.typed(line.getSku()), text(line.getProductId()),
                text(line.getVariantId()), Csv.typed(line.getCategory()), money(line.getUnitCents()),
                Integer.toString(line.getQuantity()), money(line.getLineCents()), code(line.getTaxCategory()),
                money(line.getTaxableCents()), money(line.getExemptCents()), text(line.getExemptReason()),
                TaxRates.percentText(line.getRatePpm()), money(line.getTaxCents()), Csv.typed(jurisdictionOf(order)),
                Boolean.toString(line.isFinalSale()), String.join(" ", tripIdsOf(line)),
                Csv.typed(pickupName(order)));
    }

    /**
     * The tax report as rows: per jurisdiction its totals ({@value #ROW_JURISDICTION}), then one row per level
     * ({@value #ROW_LEVEL}) and one per exempt reason ({@value #ROW_EXEMPT}).
     */
    public static String taxCsv(final List<StoreOrder> orders, final Period period) {
        final List<List<String>> records = new ArrayList<>();
        records.add(TAX_HEADER);
        final String from = period.from().toString();
        final String to = period.to().toString();
        for (final TaxRow row : taxByJurisdiction(orders, period)) {
            final String label = Csv.typed(row.jurisdictionLabel());
            records.add(List.of(ROW_JURISDICTION, label, "", row.ratePercent(), money(row.grossCents()),
                    money(row.exemptCents()), money(row.taxableCents()), money(row.taxCents()),
                    money(row.refundedSalesCents()), money(row.refundedTaxCents()), money(row.netTaxCents()), from,
                    to));
            for (final LevelRow level : row.levels()) {
                records.add(List.of(ROW_LEVEL, label, Csv.typed(level.label()), level.ratePercent(), "", "", "",
                        money(level.taxCents()), "", money(level.refundedTaxCents()), money(level.netTaxCents()),
                        from, to));
            }
            for (final ExemptRow exempt : row.exempt()) {
                records.add(List.of(ROW_EXEMPT, label, exempt.reason(), "", "", money(exempt.cents()), "", "", "",
                        "", "", from, to));
            }
        }
        return Csv.document(records);
    }

    /** {@link #roster} as a file. */
    public static String rosterCsv(final List<StoreOrder> orders, final Period period, final String productId) {
        final List<List<String>> records = new ArrayList<>();
        records.add(ROSTER_HEADER);
        final Map<String, LocalDate> days = new LinkedHashMap<>();
        for (final StoreOrder order : placedIn(orders, period)) {
            days.put(text(order.getOrderId()), period.dayOf(placedAt(order)));
        }
        for (final RosterRow row : roster(orders, period, productId)) {
            records.add(List.of(Csv.typed(row.buyerName()), Csv.typed(row.buyerEmail()), row.orderNumber(),
                    days.get(row.orderId()).toString(), Csv.typed(row.title()), Csv.typed(row.optionLabel()),
                    Integer.toString(row.quantity()), code(row.status()), Boolean.toString(row.pickedUp()),
                    row.pickedUpAt() == null ? "" : row.pickedUpAt().format(LOCAL_STAMP)));
        }
        return Csv.document(records);
    }

    /**
     * {@link #journal} as QuickBooks Online's journal entry import. The account names are the organization's own
     * ({@link StoreAccounts}): the import matches an account by name.
     *
     * @throws IllegalStateException when an entry does not balance.
     */
    public static String quickBooksCsv(final List<StoreOrder> orders, final Period period,
            final StoreAccounts accounts) {
        final List<List<String>> records = new ArrayList<>();
        records.add(JOURNAL_HEADER);
        for (final JournalLine line : journal(orders, period, accounts)) {
            records.add(List.of(line.journalNo(), line.date().toString(), Csv.typed(line.account()),
                    line.debitCents() == 0L ? "" : money(line.debitCents()),
                    line.creditCents() == 0L ? "" : money(line.creditCents()), Csv.typed(line.description()), ""));
        }
        return Csv.document(records);
    }

    private static String pickupName(final StoreOrder order) {
        return order.getPickup() == null ? "" : text(order.getPickup().getName());
    }

    private static String stamp(final LocalDateTime utc, final Period period) {
        return utc == null ? "" : period.local(utc).format(LOCAL_STAMP);
    }

    /** Cents as a plain decimal ({@code 1234.56}, {@code -0.05}): no currency sign, no grouping, any locale. */
    static String money(final long cents) {
        final long whole = Math.abs(cents) / CENTS_PER_UNIT;
        final long part = Math.abs(cents) % CENTS_PER_UNIT;
        return (cents < 0L ? "-" : "") + whole + "." + (part < TWO_DIGITS ? "0" : "") + part;
    }
}
