package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.store.StoreReports;
import org.paulsens.trip.store.StoreReports.OrderSheet;
import org.paulsens.trip.store.StoreReports.PaymentRef;
import org.paulsens.trip.store.StoreReports.Period;
import org.paulsens.trip.web.ContentDisposition;

/**
 * The store's reports for its staff ({@code docs/store.md}, "StoreReportCommands"): the period's summary, sales
 * by product and by trip, the tax report, a product's order sheet and roster, and the CSV files an accountant
 * takes. The figures themselves are {@link StoreReports}' (pure); this bean decides who may ask, which period is
 * meant, and reads the orders.
 *
 * <ul>
 *   <li><b>Gate</b>: every method needs {@code storeAccess.canManageStore(orgId)}. A read for anyone else is
 *       empty; a download says why it was refused.</li>
 *   <li><b>Tenancy</b>: ONE organization's partition, one key range. Nothing here names a second
 *       organization, and a trip title is read only for a trip of this organization.</li>
 *   <li><b>Period</b>: {@code from} and {@code to} are ISO days in the STORE's zone, {@code to} included; blank
 *       is the current month ({@link Period#of}). The read reaches back
 *       {@link StoreReports#REFUND_LOOKBACK_DAYS} days before the period, because a refund counts in the period
 *       it was MADE in and its order may be older; the read is kept for the request, since one page asks for
 *       several reports of the same period.</li>
 * </ul>
 */
@Slf4j
@Named("storeReports")
@ApplicationScoped
public class StoreReportCommands {

    /** The {@code report} names {@link #download} takes. */
    static final String ORDERS = "orders";
    static final String LINES = "lines";
    static final String TAX = "tax";
    static final String QUICKBOOKS = "quickbooks";
    static final String ROSTER = "roster";
    /** {@code roster:{productId}}: one product's roster. */
    private static final String ROSTER_OF = ROSTER + ":";

    // Bundle key prefixes, as constants: BundlePolicyTest reads a literal handed to Text as a whole key.
    private static final String TITLE_TEXT = "labels.storeReports.title.";
    private static final String SUMMARY_TEXT = "labels.storeReports.summary.";
    private static final String EXEMPT_TEXT = "labels.storeReports.exemptReason.";

    /** The request memo of the period's orders, before the org id and the two days. */
    private static final String ORDERS_MEMO = "storeReports.orders:";
    /**
     * Excel reads a CSV as UTF-8 only when it starts with this mark; without it an accented name arrives mangled.
     * Written as an escape on purpose: the character itself is invisible in an editor and a diff.
     */
    private static final char BOM = '\uFEFF';

    private final StoreAccess access;
    private final Supplier<AuditCommands> auditSource;

    public StoreReportCommands() {
        this(Caller::bound);
    }

    /** Test seam: the caller the gate is asked for. */
    public StoreReportCommands(final Supplier<Caller> callerSource) {
        this(new StoreAccess(callerSource), AuditCommands::new);
    }

    StoreReportCommands(final StoreAccess access, final Supplier<AuditCommands> auditSource) {
        this.access = access;
        this.auditSource = auditSource;
    }

    /**
     * A finished export: what a download door sends.
     *
     * @param fileName the name the browser saves it under.
     * @param csv      the file's text, without the byte order mark.
     */
    public record Export(String fileName, String csv) {

        /** The file as it is sent: UTF-8 behind a byte order mark. */
        public byte[] bytes() {
            return (BOM + csv).getBytes(StandardCharsets.UTF_8);
        }
    }

    /** A period and the orders its reports fold over. */
    private record Loaded(Period period, List<StoreOrder> orders) {
    }

    // ================================================================== the page's reads

    /** The period at a glance; all zeros for a caller who may not see it. */
    public StoreReports.Summary summary(final String orgId, final String from, final String to) {
        final Loaded data = load(orgId, from, to);
        return StoreReports.summary(ordersOf(data), periodOf(data, orgId, from, to));
    }

    public List<StoreReports.ProductRow> byProduct(final String orgId, final String from, final String to) {
        final Loaded data = load(orgId, from, to);
        return data == null ? List.of() : StoreReports.byProduct(data.orders(), data.period());
    }

    public List<StoreReports.TaxRow> taxByJurisdiction(final String orgId, final String from, final String to) {
        final Loaded data = load(orgId, from, to);
        return data == null ? List.of() : StoreReports.taxByJurisdiction(data.orders(), data.period());
    }

    public List<StoreReports.TripRow> byTrip(final String orgId, final String from, final String to) {
        final Loaded data = load(orgId, from, to);
        return data == null ? List.of()
                : StoreReports.byTrip(data.orders(), data.period(), tripId -> tripTitle(orgId, tripId));
    }

    /**
     * One product's quantities as a size-by-color grid, the options in the product's own order. Never null: an
     * empty sheet for a caller who may not see it.
     */
    public OrderSheet orderSheet(final String orgId, final String productId, final String from, final String to) {
        final Loaded data = load(orgId, from, to);
        final StoreProduct product = (data == null) ? null : productOf(orgId, productId);
        final List<ProductOption> options = (product == null) ? List.of() : product.getOptions();
        final OrderSheet sheet = StoreReports.orderSheet(ordersOf(data), periodOf(data, orgId, from, to), productId,
                options.isEmpty() ? List.of() : options.get(0).getValues(),
                options.size() == 2 ? options.get(1).getValues() : List.of());
        return (product == null || sheet.total() > 0) ? sheet : unsold(sheet, product);
    }

    /** A sheet nobody ordered from yet takes its title and option names from the product, having no order line. */
    private static OrderSheet unsold(final OrderSheet sheet, final StoreProduct product) {
        final List<String> names = product.getOptions().stream().map(ProductOption::getName).toList();
        return new OrderSheet(sheet.productId(), product.getTitle() == null ? "" : product.getTitle(),
                names.isEmpty() || names.get(0) == null ? "" : names.get(0),
                names.size() == 2 && names.get(1) != null ? names.get(1) : "", sheet.rows(), sheet.columns(),
                sheet.quantities());
    }

    /** Who ordered a product (blank id: every product), by buyer: the list items are handed out from. */
    public List<StoreReports.RosterRow> roster(final String orgId, final String productId, final String from,
            final String to) {
        final Loaded data = load(orgId, from, to);
        return data == null ? List.of() : StoreReports.roster(data.orders(), data.period(), productId);
    }

    // ================================================================== the period, for the page

    /** The period two dates name, as its reader's language writes it: "Dec 1, 2026 to Dec 31, 2026". */
    public String periodLabel(final String orgId, final String from, final String to) {
        final Period period = period(orgId, from, to);
        return Formats.dateSpan(period.from(), period.to(), RequestContext.currentLocale());
    }

    /** The period's first day as an ISO date: what a blank "from" was read as. */
    public String periodStart(final String orgId, final String from, final String to) {
        return period(orgId, from, to).from().toString();
    }

    /** The period's last day as an ISO date: what a blank "to" was read as. */
    public String periodEnd(final String orgId, final String from, final String to) {
        return period(orgId, from, to).to().toString();
    }

    /** The reports {@link #download} offers, in the order the page lists them. */
    public List<String> reportNames() {
        return List.of(ORDERS, LINES, TAX, QUICKBOOKS, ROSTER);
    }

    /** A report's title in the reader's language; "" for a name {@link #download} does not know. */
    public String reportTitle(final String report) {
        final String name = baseName(report);
        return name == null ? "" : Text.get(TITLE_TEXT + name);
    }

    /** What a report holds and who it is for, as one sentence; "" for an unknown name. */
    public String reportSummary(final String report) {
        final String name = baseName(report);
        return name == null ? "" : Text.get(SUMMARY_TEXT + name);
    }

    /**
     * Why sales were not taxed, in the reader's language, from the calculator's stable code
     * ({@code TaxResult.CATEGORY_EXEMPT}, ...). A code this build has no words for is shown as it is.
     */
    public String exemptReasonLabel(final String reason) {
        if (reason == null || reason.isBlank()) {
            return Text.get("labels.storeReports.exemptReason.NONE");
        }
        // A bundle key holds no underscore, so the code's are left out, as the enum labels do.
        final String key = EXEMPT_TEXT + reason.replace("_", "");
        return Text.has(key) ? Text.get(key) : reason;
    }

    private Period period(final String orgId, final String from, final String to) {
        final ZoneId zone = access.settingsOf(orgId).zone();
        return Period.of(from, to, zone, LocalDate.now(zone));
    }

    private static List<StoreOrder> ordersOf(final Loaded data) {
        return data == null ? List.of() : data.orders();
    }

    private Period periodOf(final Loaded data, final String orgId, final String from, final String to) {
        return data == null ? period(orgId, from, to) : data.period();
    }

    // ================================================================== the files

    /** One row per order placed in the period; "" for a caller who may not see it. */
    public String ordersCsv(final String orgId, final String from, final String to) {
        return orEmpty(csv(orgId, ORDERS, from, to));
    }

    /** One row per order line, with every tax field; "" for a caller who may not see it. */
    public String linesCsv(final String orgId, final String from, final String to) {
        return orEmpty(csv(orgId, LINES, from, to));
    }

    public String taxCsv(final String orgId, final String from, final String to) {
        return orEmpty(csv(orgId, TAX, from, to));
    }

    /**
     * The period as QuickBooks Online journal entries under the organization's own account names
     * ({@code StoreSettings.accounts}); "" when it may not be seen, and when an entry would not balance.
     */
    public String quickBooksCsv(final String orgId, final String from, final String to) {
        return orEmpty(csv(orgId, QUICKBOOKS, from, to));
    }

    /** {@link #roster} as a file. */
    public String rosterCsv(final String orgId, final String productId, final String from, final String to) {
        final String product = (productId == null) ? "" : productId.trim();
        return orEmpty(csv(orgId, ROSTER_OF + product, from, to));
    }

    private static String orEmpty(final String text) {
        return text == null ? "" : text;
    }

    /**
     * Sends one report as a file ({@code text/csv}, UTF-8 with a byte order mark so that Excel reads accents,
     * never cached). The action of a FULL postback: a button with {@code ajax="false"}, since an ajax response
     * cannot carry a file. The page is not drawn again; a refusal draws it with the reason.
     *
     * @param report {@code orders}, {@code lines}, {@code tax}, {@code quickbooks}, {@code roster}, or
     *               {@code roster:{productId}} for one product's roster.
     */
    public void download(final String orgId, final String report, final String from, final String to) {
        final FacesContext faces = FacesContext.getCurrentInstance();
        if (faces == null || faces.getPartialViewContext().isAjaxRequest()) {
            // A page bug, not the reader's doing: say something true and leave the trail for whoever fixes it.
            log.warn("Store report '{}' of {} asked for outside a full page request; nothing was sent", report, orgId);
            PageFeedback.error(Text.get("feedback.storeReports.notSent"));
            return;
        }
        final Export export = export(orgId, report, from, to);
        if (export == null) {
            return;
        }
        final byte[] body = export.bytes();
        final ExternalContext response = faces.getExternalContext();
        // No responseReset(): it would drop the security headers the filters set before this action ran.
        response.setResponseContentType("text/csv");
        response.setResponseCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setResponseContentLength(body.length);
        response.setResponseHeader("Content-Disposition", ContentDisposition.attachment(export.fileName()));
        response.setResponseHeader("Cache-Control", "private, no-store");
        try {
            response.getResponseOutputStream().write(body);
        } catch (final IOException ex) {
            // The reader went away mid-download; there is no page left to tell.
            log.warn("Store report '{}' of {} was not delivered", report, orgId, ex);
        }
        faces.responseComplete();
    }

    /**
     * One report as a named file, AUDITED: who exported what period, in the organization's trail. The one door
     * every download goes through ({@link #download}, and a servlet or REST door should one be added). Null,
     * having said why through {@code PageFeedback}, for a caller who may not manage the store, an unknown report
     * name, an unreadable period and a journal that does not balance.
     */
    public Export export(final String orgId, final String report, final String from, final String to) {
        if (!access.canManageStore(orgId)) {
            PageFeedback.refuse(Text.get("feedback.shared.notAllowed"), Text.get("feedback.storeReports.staffOnly"));
            return null;
        }
        final String name = baseName(report);
        if (name == null) {
            PageFeedback.refuse(Text.get("feedback.storeReports.unknownReport"));
            return null;
        }
        final String csv = csv(orgId, report, from, to);
        if (csv == null) {
            return null;
        }
        final Period period = period(orgId, from, to);
        final String fileName = "store-" + name + "-" + period.from() + "-to-" + period.to() + ".csv";
        auditSource.get().store(orgId, "report:" + name, true, "Exported the store's " + name + " report for "
                + period.from() + " to " + period.to() + " (" + fileName + ")");
        return new Export(fileName, csv);
    }

    /** The fixed name of a report ({@code roster} for {@code roster:{productId}}); null for an unknown one. */
    private static String baseName(final String report) {
        final String asked = (report == null) ? "" : report.trim();
        if (asked.startsWith(ROSTER_OF)) {
            return ROSTER;
        }
        return List.of(ORDERS, LINES, TAX, QUICKBOOKS, ROSTER).contains(asked) ? asked : null;
    }

    /** A report's text, or null (having said why) when it cannot be produced. */
    private String csv(final String orgId, final String report, final String from, final String to) {
        final String asked = (report == null) ? "" : report.trim();
        final Loaded data = load(orgId, from, to);
        if (data == null) {
            return null;
        }
        if (asked.startsWith(ROSTER_OF) || ROSTER.equals(asked)) {
            final String productId = ROSTER.equals(asked) ? "" : asked.substring(ROSTER_OF.length());
            return StoreReports.rosterCsv(data.orders(), data.period(), productId);
        }
        return switch (asked) {
            case ORDERS -> StoreReports.ordersCsv(data.orders(), data.period(), order -> paymentRef(orgId, order));
            case LINES -> StoreReports.linesCsv(data.orders(), data.period());
            case TAX -> StoreReports.taxCsv(data.orders(), data.period());
            case QUICKBOOKS -> journalCsv(orgId, data);
            default -> null;
        };
    }

    private String journalCsv(final String orgId, final Loaded data) {
        try {
            return StoreReports.quickBooksCsv(data.orders(), data.period(), access.settingsOf(orgId).getAccounts());
        } catch (final IllegalStateException ex) {
            // Never hand an accountant a journal that does not balance: no file at all, and a loud trail.
            log.error("The store journal of {} for {} to {} does not balance", orgId, data.period().from(),
                    data.period().to(), ex);
            auditSource.get().store(orgId, "report:" + QUICKBOOKS, false, "The store's journal for "
                    + data.period().from() + " to " + data.period().to() + " did not balance; no file was produced");
            PageFeedback.error(Text.get("feedback.storeReports.journalUnbalanced"));
            return null;
        }
    }

    // ================================================================== reads

    /**
     * The period and its orders, or null for a caller who may not manage the store and for a read that failed
     * (which says so once per request). ONE key query of this organization's partition, from the look-back
     * before the period to the period's end, followed to its last page by the DAO.
     */
    private Loaded load(final String orgId, final String from, final String to) {
        if (!access.canManageStore(orgId)) {
            return null;
        }
        final Period period = period(orgId, from, to);
        final List<StoreOrder> orders = RequestMemo.get(ORDERS_MEMO + orgId + ":" + period.from() + ":" + period.to(),
                () -> read(orgId, period));
        return orders == null ? null : new Loaded(period, orders);
    }

    /**
     * The orders a period's reports need. The local days become a UTC range by the store's zone
     * ({@link Period#toUtcExclusive}), which is exactly an order-id range: an order id starts with its UTC
     * second, so an order placed a minute before the store's midnight falls on the day its buyer saw.
     */
    private static List<StoreOrder> read(final String orgId, final Period period) {
        try {
            return DAO.getInstance().queryStoreOrders(orgId, period.lookbackUtc(), period.toUtcExclusive());
        } catch (final RuntimeException ex) {
            log.error("Unable to read the store orders of {} for {} to {}", orgId, period.from(), period.to(), ex);
            PageFeedback.failure(Text.get("feedback.storeReports.readFailed"));
            return null;
        }
    }

    private static StoreProduct productOf(final String orgId, final String productId) {
        return DAO.getInstance().getStoreProduct(orgId, productId, Cached.YES).orElse(null);
    }

    /** The title of a trip of THIS organization; "" for an unknown trip and for another organization's. */
    private static String tripTitle(final String orgId, final String tripId) {
        // One trip read by its id and asked whose it is: never a list of trips narrowed to an organization.
        final Trip trip = DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        final boolean ours = trip != null && orgId.equals(trip.getOrgId());
        return (ours && trip.getTitle() != null) ? trip.getTitle() : "";
    }

    /**
     * How an order was paid, from its payment row: one uncached read per order, which is why only the orders
     * FILE asks. Null when the payment cannot be read or is not this organization's; the file then shows the
     * payment id alone.
     */
    private static PaymentRef paymentRef(final String orgId, final StoreOrder order) {
        final Payment payment;
        try {
            payment = (order.getPaymentId() == null) ? null : DAO.getInstance().getPayment(order.getPaymentId())
                    .filter(paid -> Objects.equals(paid.getOrgId(), orgId))
                    .orElse(null);
        } catch (final RuntimeException ex) {
            log.warn("Unable to read payment {} for the store orders export of {}", order.getPaymentId(), orgId, ex);
            return null;
        }
        if (payment == null) {
            return null;
        }
        final String reference = (payment.getCaptureId() != null) ? payment.getCaptureId() : payment.getOrderRef();
        return new PaymentRef(methodOf(payment), reference);
    }

    /** "STRIPE", "STRIPE us_bank_account", "OFFLINE CHECK": codes, like every value of a file. */
    private static String methodOf(final Payment payment) {
        final ProcessorType type = payment.getProcessorType();
        final String processor = (type == null) ? "" : type.name();
        if (type == ProcessorType.OFFLINE && payment.getOfflineReceipt() != null) {
            return processor + " " + payment.getOfflineReceipt().method();
        }
        return payment.getPricedForMethod() == null ? processor : processor + " " + payment.getPricedForMethod();
    }
}
