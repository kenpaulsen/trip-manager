package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.BudgetViews.Choice;
import org.paulsens.trip.action.ExpenseViews.AdvanceForm;
import org.paulsens.trip.action.ExpenseViews.AdvanceRow;
import org.paulsens.trip.action.ExpenseViews.BudgetRow;
import org.paulsens.trip.action.ExpenseViews.CurrencyForm;
import org.paulsens.trip.action.ExpenseViews.CurrencyRow;
import org.paulsens.trip.action.ExpenseViews.ExpenseForm;
import org.paulsens.trip.action.ExpenseViews.ExpensePage;
import org.paulsens.trip.action.ExpenseViews.ExpenseRow;
import org.paulsens.trip.action.ExpenseViews.HeaderForm;
import org.paulsens.trip.action.ExpenseViews.PaymentForm;
import org.paulsens.trip.action.ExpenseViews.PaymentRow;
import org.paulsens.trip.action.ExpenseViews.ReceiptRow;
import org.paulsens.trip.action.ExpenseViews.TotalRow;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.mail.EditableMail;
import org.paulsens.trip.model.AdvanceEntry;
import org.paulsens.trip.model.AdvanceType;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.BudgetLine;
import org.paulsens.trip.model.BudgetLodgingLine;
import org.paulsens.trip.model.CurrencyRate;
import org.paulsens.trip.model.ExpenseLine;
import org.paulsens.trip.model.ExpensePaidStatus;
import org.paulsens.trip.model.ExpensePayment;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReservationOffer;
import org.paulsens.trip.model.SpendCategories;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripBudget;
import org.paulsens.trip.model.TripExpenseReport;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.pay.BudgetMath;
import org.paulsens.trip.pay.ExpenseMath;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.util.EmailAddresses;
import org.paulsens.trip.util.Html;
import org.paulsens.trip.util.PersonNames;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.MoneyForms.cents;
import static org.paulsens.trip.action.MoneyForms.choice;
import static org.paulsens.trip.action.MoneyForms.choicesOf;
import static org.paulsens.trip.action.MoneyForms.dollars;
import static org.paulsens.trip.action.MoneyForms.dollarsProblem;
import static org.paulsens.trip.action.MoneyForms.money;
import static org.paulsens.trip.action.MoneyForms.parse;
import static org.paulsens.trip.action.MoneyForms.putAt;
import static org.paulsens.trip.action.MoneyForms.signedDollarsProblem;
import static org.paulsens.trip.action.MoneyForms.tooLong;
import static org.paulsens.trip.action.PageFeedback.info;
import static org.paulsens.trip.action.PageFeedback.refuse;
import static org.paulsens.trip.action.PageFeedback.refuseInto;
import static org.paulsens.trip.action.PageFeedback.warn;

/**
 * A trip's expense report, exposed to pages as {@code #{expenses}} ({@code docs/expense-report.md}): what was
 * actually spent, in whatever currency, against the cash advanced, each expense optionally matched to a line of
 * the trip's budget so the budget table shows what remains. The arithmetic is {@link ExpenseMath}'s; this bean
 * gates (the budget's own gate, {@link TripFinanceGate}), validates, applies forms to a fresh read of the one
 * {@link TripExpenseReport} row, saves it with one versioned put, audits, and renders {@link ExpenseViews} rows.
 *
 * <p>Receipts are stored by {@link ExpenseReceipts}; this bean only links their ids to the report or a line,
 * and asks it to purge the files of a line it deletes. Payments against the report are recorded here too,
 * behind the narrower settle gate (site admin or the trip's finance admins, never a trip manager as such).
 *
 * <p>The cash advanced is a WORKSHEET of typed {@link AdvanceEntry}s (cash from the organization, a credit
 * applied, cash handed over by participants, money returned, other), each in its own currency; the report's
 * "cash advance" is their signed sum. A participant entry for one person may record a Payment
 * {@link Transaction} for them, once and only for a finance admin; the ledger is never touched again from here,
 * a later edit or delete only warns.
 */
@Slf4j
@Named("expenses")
@ApplicationScoped
public class ExpenseCommands {
    static final int MAX_LINES = 300;
    static final int MAX_CURRENCIES = 20;
    static final int MAX_RECEIPTS_PER_LINE = 40;
    static final int MAX_REPORT_RECEIPTS = 60;
    static final int MAX_NAME = 120;
    static final int MAX_DESCRIPTION = 200;
    static final int MAX_NOTE = 500;
    static final int MAX_TEXT = 2000;
    static final int MAX_PAYMENTS = 100;
    /** Foreign units per dollar: a sanity cap well above any real currency (the dong is about 26,000). */
    static final long MAX_RATE_MICROS = 1_000_000L * CurrencyRate.MICROS;
    /** The largest foreign amount a line takes, in hundredths: a billion units covers any currency. */
    static final long MAX_AMOUNT_MINOR = 100_000_000_000L;
    // The English of feedback.expenseCommands.noExpenses, deletedLine, various, noLines and paidLine: the page
    // reads the bundle, and these stay only as the names the tests compare its English against.
    static final String NO_EXPENSES = "No expenses yet";
    static final String DELETED_LINE = "(deleted budget line)";
    static final String VARIOUS = "Various";
    static final int MAX_ADVANCES = 100;
    static final String NO_LINES = "No specific expenses";
    static final String PARTICIPANT_TX_NOTE = "Cash given during the trip";
    static final String MANUAL_TX_NOTE = "Record this payment in each person's transactions yourself: the report "
            + "does not do it for more than one person.";
    static final String PAID_LINE = "This expense is in a recorded payment: remove it from the payment first.";

    private final Supplier<Caller> callerSource;
    private final Supplier<AuditCommands> auditSource;
    /** The ledger a participant entry records into; plain instances, like every test of the ledger uses. */
    private final Supplier<TransactionsCommands> txSource = TransactionsCommands::new;
    private final Supplier<BindingCommands> bindSource = BindingCommands::new;
    private final Supplier<ExpenseReceipts> receiptSource;
    private final TripFinanceGate gate;
    private final Supplier<ConfigCommands> configSource = ConfigCommands::new;
    /** The CDI mail bean (its SES client is built once); a test swaps it for a spy. */
    private Supplier<MailCommands> mailSource = () -> org.paulsens.trip.api.Beans.get(MailCommands.class);

    public ExpenseCommands() {
        this(Caller::current);
    }

    /** Test seam (the BudgetCommands pattern): {@code Caller.current()} needs a FacesContext tests lack. */
    public ExpenseCommands(final Supplier<Caller> callerSource) {
        this(callerSource, () -> new TripCommands(() -> new OrgCommands(callerSource)), AuditCommands::new,
                () -> new ExpenseReceipts(callerSource));
    }

    ExpenseCommands(final Supplier<Caller> callerSource, final Supplier<TripCommands> tripSource,
            final Supplier<AuditCommands> auditSource, final Supplier<ExpenseReceipts> receiptSource) {
        this.callerSource = callerSource;
        this.auditSource = auditSource;
        this.receiptSource = receiptSource;
        this.gate = new TripFinanceGate(callerSource, tripSource);
    }

    // ================================================================== gates

    /** May edit the report: the budget's editors (site admin, the trip's managers and finance admins). */
    public boolean canEditExpenses(final String tripId) {
        return gate.canEdit(tripId);
    }

    /** May read the report: an editor, the trip's finance viewers, or a finance viewer of its organization. */
    public boolean canViewExpenses(final String tripId) {
        return gate.canView(tripId);
    }

    /** May record payments against the report: site admin or the trip's finance admins (not its managers). */
    public boolean canRecordPayments(final String tripId) {
        return gate.canSettle(tripId);
    }

    // ================================================================== reads

    /** The stored report, else an empty one at version 0 naming the caller as its submitter. */
    private TripExpenseReport reportOrDefault(final Trip trip, final Cached cached) {
        final TripExpenseReport stored = DAO.getInstance().getTripExpenseReport(trip.getId(), cached).orElse(null);
        if (stored != null) {
            return stored;
        }
        return TripExpenseReport.builder().tripId(trip.getId()).orgId(trip.getOrgId())
                .submittedBy(callerName()).build();
    }

    /** The trip's budget, or null when it has none. */
    private static TripBudget budgetOf(final String tripId) {
        return DAO.getInstance().getTripBudget(tripId, Cached.YES).orElse(null);
    }

    /** Everything the page renders, in the request's language; an empty page for a caller who may not view it. */
    public ExpensePage reportPage(final String tripId) {
        return reportPageIn(tripId, RequestContext.currentLocale());
    }

    /**
     * {@link #reportPage} with every label, date and sentence in {@code locale}: the PDF and the treasurer's
     * mail are built from this page, and a report mailed to someone else must read in one language throughout.
     * A distinct name rather than an overload: EL chooses among overloads by argument type, not count.
     */
    public ExpensePage reportPageIn(final String tripId, final Locale locale) {
        final ExpensePage page = new ExpensePage();
        if (!canViewExpenses(tripId)) {
            return page;
        }
        final Trip trip = gate.knownTrip(tripId);
        final TripExpenseReport report = reportOrDefault(trip, Cached.YES);
        page.setExists(report.getVersion() > 0L);
        page.setVersion(report.getVersion());
        page.setStatus(report.getStatus().getLabel(locale));
        page.setStatusKey(report.getStatus().name().toLowerCase(Locale.ROOT));
        page.setTripTitle(trip.getTitle());
        page.setTripDates(Formats.dateSpan(trip.getStartDate(), trip.getEndDate(), locale));
        page.setOrgName(orgName(trip));
        page.setSubmittedBy(report.getSubmittedBy());
        page.setSubmitted(report.getSubmittedOn() != null);
        if (report.getSubmittedOn() != null) {
            page.setSubmittedLine(Text.forLocale(locale, "feedback.expenseCommands.submittedLine",
                    nameOr(report.getSubmittedBy(), noName(locale)), Formats.date(report.getSubmittedOn(), locale)));
        }
        fillAdvances(page, report, locale);
        page.setPaymentInstructions(report.getPaymentInstructions());
        for (final CurrencyRate rate : report.getCurrencies()) {
            page.getCurrencyRows().add(currencyRow(report, rate, locale));
        }
        final TripBudget budget = budgetOf(tripId);
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        fillBudget(page, report, budget, categories, BudgetCommands.offersById(tripId), locale, trip.getKind());
        fillLines(page, report, budget, categories, locale);
        page.setReportReceipts(withHolders(receiptRows(report.getReceiptIds(), locale), report, Holder.REPORT, locale));
        fillPayments(page, report, locale);
        ExpenseTotals.fill(page, report, locale, trip.getKind());
        page.setCanRecordPayments(canRecordPayments(tripId));
        page.setLinesWithoutReceipt(ExpenseMath.linesWithoutReceipt(report));
        page.setTreasurerEmail(treasurerEmail(trip));
        if (report.getEmailedOn() != null) {
            page.setEmailedLine(Text.forLocale(locale, "feedback.expenseCommands.emailedLine",
                    report.getEmailedTo(), Formats.date(report.getEmailedOn(), locale)));
        }
        warnMissingRates(page, report, locale);
        return page;
    }

    /** The worksheet, numbered in the order entered, and the cash advanced it adds up to. */
    private void fillAdvances(final ExpensePage page, final TripExpenseReport report, final Locale locale) {
        final List<AdvanceEntry> entries = report.getAdvances();
        for (int i = 0; i < entries.size(); i++) {
            page.getAdvanceRows().add(advanceRow(report, entries.get(i), i + 1, locale));
        }
        final long advanced = ExpenseMath.advanced(report);
        page.setCashAdvance(money(advanced));
        page.setAdvanceNegative(advanced < 0);
        page.setAdvanceCount(entries.size());
    }

    private AdvanceRow advanceRow(final TripExpenseReport report, final AdvanceEntry entry, final int number,
            final Locale locale) {
        final AdvanceRow row = new AdvanceRow();
        row.setId(entry.getId());
        row.setNumber(number);
        row.setTypeLabel(entry.getType().getLabel(locale));
        row.setDateText((entry.getDate() == null) ? "" : Formats.date(entry.getDate(), locale));
        row.setParty((entry.getType() == AdvanceType.PARTICIPANT) ? participantNames(entry, locale)
                : entry.getParty());
        row.setAmount(entry.isUsd() ? money(entry.getAmountMinor())
                : foreign(entry.getAmountMinor(), entry.getCurrency()));
        final long usd = ExpenseMath.advanceUsd(report, entry);
        row.setUsd(money(usd));
        row.setNegative(usd < 0);
        row.setRateMissing(ExpenseMath.rateMissing(report, entry));
        row.setNote(entry.getNote());
        row.setTransactionLine(transactionLine(entry, locale));
        return row;
    }

    /** "Ken Paulsen; Trinity Paulsen": the participants who handed over the cash, in the order picked. */
    private String participantNames(final AdvanceEntry entry, final Locale locale) {
        final List<String> names = new ArrayList<>();
        for (final String id : entry.getPersonIds()) {
            names.add(personName(id, locale));
        }
        return names.isEmpty() ? null : String.join("; ", names);
    }

    /** "A payment of $100.00 was recorded for Ken Paulsen on Oct 30, 2026."; null when the entry recorded none. */
    private String transactionLine(final AdvanceEntry entry, final Locale locale) {
        final AdvanceEntry.RecordedTransaction tx = entry.getTransaction();
        if (tx == null) {
            return null;
        }
        final String amount = money(tx.getAmountCents());
        final String name = personName(tx.getPersonId(), locale);
        return (tx.getRecordedOn() == null)
                ? Text.forLocale(locale, "feedback.expenseCommands.paymentRecordedFor", amount, name)
                : Text.forLocale(locale, "feedback.expenseCommands.paymentRecordedForOn", amount, name,
                        Formats.date(tx.getRecordedOn(), locale));
    }

    /** {@link #personName(String, Locale)} in the request's language. */
    private static String personName(final String id) {
        return personName(id, RequestContext.currentLocale());
    }

    /** "Ken Paulsen", or "(unknown person)" for an id no longer on file. */
    private static String personName(final String id, final Locale locale) {
        final Person person = (id == null) ? null
                : DAO.getInstance().getPerson(Person.Id.from(id), Cached.YES).orElse(null);
        if (person == null) {
            return Text.forLocale(locale, "feedback.expenseCommands.unknownPerson");
        }
        return PersonNames.displayOr(person, Text.forLocale(locale, "feedback.expenseCommands.unnamedPerson"));
    }

    /** The payments table, numbered P1, P2 in the order recorded: an expense's chip points at its row. */
    private static void fillPayments(final ExpensePage page, final TripExpenseReport report, final Locale locale) {
        final List<ExpensePayment> payments = report.getPayments();
        for (int i = 0; i < payments.size(); i++) {
            page.getPaymentRows().add(paymentRow(report, payments.get(i), paymentRef(i), locale));
        }
        page.setPaymentsTotal(money(ExpenseMath.paymentsTotal(report)));
        page.setUnpaidCount(report.unpaidLines().size());
    }

    /** "P1" for the first payment recorded: the label its row carries and an expense's chip repeats. */
    static String paymentRef(final int index) {
        return "P" + (index + 1);
    }

    private static PaymentRow paymentRow(final TripExpenseReport report, final ExpensePayment payment,
            final String ref, final Locale locale) {
        final PaymentRow row = new PaymentRow();
        row.setId(payment.getId());
        row.setRef(ref);
        row.setDateText((payment.getDate() == null) ? "" : Formats.date(payment.getDate(), locale));
        row.setAmount(money(payment.getAmountCents()));
        row.setNegative(payment.getAmountCents() < 0);
        row.setMethod(payment.getMethod());
        row.setNote(payment.getNote());
        final List<String> names = new ArrayList<>();
        for (final String lineId : payment.getLineIds()) {
            final ExpenseLine line = report.line(lineId);
            if (line != null) {
                names.add(nameOr(line.getDescription(), unnamedExpense(locale)));
            }
        }
        row.setLines(names.isEmpty() ? Text.forLocale(locale, "feedback.expenseCommands.noLines")
                : String.join(", ", names));
        row.setLineCount(names.size());
        if (payment.getRecordedOn() != null) {
            row.setRecordedLine(Text.forLocale(locale, "feedback.expenseCommands.recordedLine",
                    nameOr(payment.getRecordedBy(), noName(locale)), Formats.date(payment.getRecordedOn(), locale)));
        }
        return row;
    }

    private static CurrencyRow currencyRow(final TripExpenseReport report, final CurrencyRate rate,
            final Locale locale) {
        final CurrencyRow row = new CurrencyRow();
        row.setCode(rate.getCode());
        row.setRateText("1 USD = " + ExpenseMath.rate(rate.getPerUsdMicros()).toPlainString() + " " + rate.getCode());
        final BigDecimal inverse = ExpenseMath.usdPerUnit(rate.getPerUsdMicros());
        row.setInverseText((inverse == null) ? Text.forLocale(locale, "feedback.expenseCommands.noRate")
                : "1 " + rate.getCode() + " = $" + inverse.toPlainString());
        row.setNote(rate.getNote());
        row.setLines(report.linesUsing(rate.getCode()).size());
        row.setForeignTotal(foreign(ExpenseMath.currencyTotal(report, rate.getCode()), rate.getCode()));
        row.setUsdTotal(money(ExpenseMath.currencyUsd(report, rate.getCode())));
        row.setRateMissing(rate.getPerUsdMicros() <= 0L);
        return row;
    }

    /**
     * The budget-versus-actual rows: every budget line in the budget page's order (shared, then per person,
     * then lodging), what it planned, what the matched expenses spent and what remains; then the "Not in
     * budget" row, so the Spent column always adds up to the report's total.
     */
    private static void fillBudget(final ExpensePage page, final TripExpenseReport report, final TripBudget budget,
            final SpendCategories categories, final Map<String, ReservationOffer> offers, final Locale locale,
            final TripKind kind) {
        final Set<String> ids = new HashSet<>();
        long planned = 0L;
        long spent = 0L;
        if (budget != null) {
            page.setHasBudget(!budget.getLines().isEmpty() || !budget.getLodging().isEmpty());
            for (final BudgetLine line : budget.getLines()) {
                final long amount = ExpenseMath.budgeted(budget, line);
                final BudgetRow row = budgetRow(report, line.getId(), line.isShared()
                        ? Text.forLocale(locale, "feedback.expenseCommands.sectionShared")
                        : Text.forLocale(locale, "common.perPerson"),
                        line.getName(), BudgetMath.categoryOf(line, categories), amount);
                // Said on the row, so a $1,850 scholarship budgeted at $850 does not read as a mistake.
                row.setNote((line.isSplit() && line.getSharedTripCents() > 0) ? Text.forKindIn(locale, kind,
                        "feedback.expenseCommands.plusSharedTripCosts", money(line.getSharedTripCents())) : null);
                row.setUnsplit(BudgetCommands.couldBeSplit(line, categories));
                page.getBudgetRows().add(row);
                ids.add(line.getId());
                planned += amount;
                spent += ExpenseMath.spentOn(report, line.getId());
            }
            for (final BudgetLodgingLine line : budget.getLodging()) {
                final ReservationOffer offer = offers.get(line.getOfferId());
                final long amount = ExpenseMath.budgeted(line, offer);
                page.getBudgetRows().add(budgetRow(report, line.getId(),
                        Text.forLocale(locale, "common.lodging"),
                        BudgetCommands.lodgingLabel(line, offer, locale), BudgetMath.LODGING_CATEGORY, amount));
                ids.add(line.getId());
                planned += amount;
                spent += ExpenseMath.spentOn(report, line.getId());
            }
        }
        final BudgetRow outside = new BudgetRow();
        outside.setNotInBudget(true);
        outside.setLabel(Text.forLocale(locale, "feedback.expenseCommands.notInBudget"));
        final long notInBudget = ExpenseMath.notInBudget(report, ids);
        outside.setSpent(money(notInBudget));
        page.getBudgetRows().add(outside);
        page.setBudgetTotal(money(planned));
        page.setSpentTotal(money(spent + notInBudget));
        page.setRemainingTotal(money(planned - spent - notInBudget));
        page.setRemainingNegative(planned - spent - notInBudget < 0);
    }

    private static BudgetRow budgetRow(final TripExpenseReport report, final String id, final String section,
            final String label, final String category, final long planned) {
        final long spent = ExpenseMath.spentOn(report, id);
        final BudgetRow row = new BudgetRow();
        row.setId(id);
        row.setSection(section);
        row.setLabel(label);
        row.setCategory(category);
        row.setBudget(money(planned));
        row.setSpent(money(spent));
        row.setRemaining(money(planned - spent));
        row.setRemainingNegative(planned - spent < 0);
        return row;
    }

    private void fillLines(final ExpensePage page, final TripExpenseReport report, final TripBudget budget,
            final SpendCategories categories, final Locale locale) {
        final List<ExpenseLine> lines = report.getLines();
        for (int i = 0; i < lines.size(); i++) {
            final ExpenseLine line = lines.get(i);
            final ExpenseRow row = new ExpenseRow();
            row.setId(line.getId());
            row.setDateText((line.getDate() == null) ? various(locale) : Formats.date(line.getDate(), locale));
            row.setCategory(categories.label(line.getCategory(), line.getCategoryPart()));
            row.setCategoryCode(categories.code(line.getCategory(), line.getCategoryPart()));
            row.setDescription(line.getDescription());
            row.setForeign(!line.isUsd());
            row.setAmountText(line.isUsd() ? money(line.getAmountMinor())
                    : foreign(line.getAmountMinor(), line.getCurrency()));
            row.setUsd(money(ExpenseMath.lineUsd(report, line)));
            row.setRateMissing(ExpenseMath.rateMissing(report, line));
            row.setBudgetLabel(budgetLabel(budget, line.getBudgetLineId(), locale));
            row.setReceiptCount(line.getReceiptIds().size());
            row.setNote(line.getNote());
            paidChip(row, report, line, locale);
            row.setFirst(i == 0);
            row.setLast(i == lines.size() - 1);
            page.getLineRows().add(row);
        }
    }

    /**
     * The line's chip: the payment that settles it ("P1", never a date: a payment reconciles expenses, and the
     * cash advance may have paid for them long before), else "Paid separately", else none.
     */
    private static void paidChip(final ExpenseRow row, final TripExpenseReport report, final ExpenseLine line,
            final Locale locale) {
        final ExpensePayment payment = report.paymentFor(line.getId());
        if (payment != null) {
            row.setPaidKey("paid");
            row.setPaymentId(payment.getId());
            row.setPaidChip(paymentRef(report.getPayments().indexOf(payment)));
            return;
        }
        row.setPaidKey(line.getPaidStatus().name().toLowerCase(Locale.ROOT));
        row.setPaidChip(line.getPaidStatus().getChip(locale));
    }

    /** The matched budget line's name; null when unmatched, {@link #DELETED_LINE} when it is gone. */
    private static String budgetLabel(final TripBudget budget, final String budgetLineId, final Locale locale) {
        if (budgetLineId == null) {
            return null;
        }
        final BudgetLine line = (budget == null) ? null : budget.line(budgetLineId);
        if (line != null) {
            return line.getName();
        }
        final BudgetLodgingLine lodging = (budget == null) ? null : budget.lodgingLine(budgetLineId);
        if (lodging != null) {
            return BudgetCommands.lodgingLabel(lodging,
                    BudgetCommands.offersById(budget.getTripId()).get(lodging.getOfferId()), locale);
        }
        return Text.forLocale(locale, "feedback.expenseCommands.deletedLine");
    }

    private static void warnMissingRates(final ExpensePage page, final TripExpenseReport report,
            final Locale locale) {
        final Set<String> warned = new HashSet<>();
        for (final ExpenseLine line : report.getLines()) {
            if (ExpenseMath.rateMissing(report, line) && warned.add(line.getCurrency())) {
                page.getWarnings().add(Text.forLocale(locale, "feedback.expenseCommands.expensesWithoutRate",
                        line.getCurrency()));
            }
        }
        for (final AdvanceEntry entry : report.getAdvances()) {
            if (ExpenseMath.rateMissing(report, entry) && warned.add(entry.getCurrency())) {
                page.getWarnings().add(Text.forLocale(locale, "feedback.expenseCommands.advancesWithoutRate",
                        entry.getCurrency()));
            }
        }
    }

    /** The receipts with these ids, in order; ids whose row is gone are skipped. */
    List<ReceiptRow> receiptRows(final List<String> mediaIds, final Locale locale) {
        final List<ReceiptRow> rows = new ArrayList<>();
        for (final String id : mediaIds) {
            final MediaItem item = DAO.getInstance().getMedia(id, Cached.YES).orElse(null);
            if (item != null) {
                rows.add(receiptRow(item, locale));
            }
        }
        return rows;
    }

    static ReceiptRow receiptRow(final MediaItem item, final Locale locale) {
        final ReceiptRow row = new ReceiptRow();
        row.setMediaId(item.getId());
        row.setTitle((item.getTitle() == null) ? Text.forLocale(locale, "common.receipt") : item.getTitle());
        // The buster: a rotated receipt keeps its URL path, and the page's own image cache would show the old turn.
        row.setUrl(ExpenseReceipts.path(item.getId()) + item.getCacheBuster());
        row.setPdf(ExpenseReceipts.PDF.equals(item.getContentType()));
        row.setThumbUrl(row.isPdf() ? null
                : ExpenseReceipts.path(item.getId()) + ExpenseReceipts.THUMB + item.getCacheBuster());
        row.setSize(size(item.getSize()));
        return row;
    }

    /**
     * The receipt dialog's list: a line's receipts, or the report-level ones when {@code lineId} is blank. Each
     * row says in how many other places the same receipt is attached, which decides what its Delete offers.
     */
    public List<ReceiptRow> receiptRowsFor(final String tripId, final String lineId) {
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return new ArrayList<>();
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.YES);
        final List<String> ids = report.receiptIdsOf(lineId);
        if (ids == null) {
            return new ArrayList<>();
        }
        return withHolders(receiptRows(ids, RequestContext.currentLocale()), report, Holder.of(lineId),
                RequestContext.currentLocale());
    }

    /**
     * One place a receipt can be attached: the report itself, or one of its lines. A listing names the holder it is
     * shown IN, so that one is left out of each receipt's "also on" names.
     */
    private record Holder(boolean report, String lineId) {
        /** No holder: every place the receipt is attached is named. */
        static final Holder NONE = new Holder(false, null);
        static final Holder REPORT = new Holder(true, null);

        /** The line, or the report when {@code lineId} is blank (the receipt dialog's own convention). */
        static Holder of(final String lineId) {
            return TripExpenseReport.isReportLevel(lineId) ? REPORT : new Holder(false, lineId);
        }
    }

    /** Fills each row's {@code otherCount} and {@code usedBy} from where the report holds it, bar {@code except}. */
    private static List<ReceiptRow> withHolders(final List<ReceiptRow> rows, final TripExpenseReport report,
            final Holder except, final Locale locale) {
        final boolean lockedHere = receiptsLocked(report, except.lineId());
        for (final ReceiptRow row : rows) {
            final List<String> holders = holderNames(report, row.getMediaId(), except, locale);
            row.setOtherCount(holders.size());
            row.setUsedBy(String.join(", ", holders));
            row.setLocked(lockedHere);
            row.setLockedElsewhere(lockedOnAnotherLine(report, row.getMediaId(), except));
        }
        return rows;
    }

    /** Whether an expense OTHER than {@code except} that a payment settles holds this receipt. */
    private static boolean lockedOnAnotherLine(final TripExpenseReport report, final String mediaId,
            final Holder except) {
        return report.linesWithReceipt(mediaId).stream()
                .anyMatch(line -> !line.getId().equals(except.lineId()) && report.isPaid(line.getId()));
    }

    /**
     * The receipt dialog's "Already uploaded for this trip": every receipt the report holds that this line (the
     * report itself when {@code lineId} is blank) does not, once each, with where it is now. One statement often
     * covers several expenses, and uploading it again per expense would append it to the PDF that many times.
     * Empty for someone who may not edit, who has nothing to attach.
     */
    public List<ReceiptRow> receiptChoicesFor(final String tripId, final String lineId) {
        final Trip trip = canEditExpenses(tripId) ? gate.viewableTrip(tripId) : null;
        final TripExpenseReport report = (trip == null) ? null : reportOrDefault(trip, Cached.YES);
        final List<String> here = (report == null) ? null : report.receiptIdsOf(lineId);
        if (here == null) {
            return new ArrayList<>();
        }
        final Set<String> offered = new LinkedHashSet<>(report.allReceiptIds());
        here.forEach(offered::remove);
        final Locale locale = RequestContext.currentLocale();
        return withHolders(receiptRows(new ArrayList<>(offered), locale), report, Holder.NONE, locale);
    }

    /**
     * Where the report holds a receipt, by name and in report order ("Report receipts", then each expense's
     * description), leaving out {@code except}.
     */
    private static List<String> holderNames(final TripExpenseReport report, final String mediaId,
            final Holder except, final Locale locale) {
        final List<String> names = new ArrayList<>();
        if (!except.report() && report.getReceiptIds().contains(mediaId)) {
            names.add(Text.forLocale(locale, "feedback.expenseCommands.reportReceipts"));
        }
        for (final ExpenseLine line : report.linesWithReceipt(mediaId)) {
            if (!line.getId().equals(except.lineId())) {
                names.add(nameOr(line.getDescription(), unnamedExpense(locale)));
            }
        }
        return names;
    }

    /** The receipt dialog's heading: the line's description, or "Report receipts" at report level. */
    public String receiptHeading(final String tripId, final String lineId) {
        if (TripExpenseReport.isReportLevel(lineId)) {
            return Text.get("feedback.expenseCommands.reportReceipts");
        }
        final Trip trip = gate.viewableTrip(tripId);
        final ExpenseLine line = (trip == null) ? null
                : reportOrDefault(trip, Cached.YES).line(lineId);
        return (line == null) ? Text.get("common.receipts")
                : Text.get("feedback.expenseCommands.receiptsOf", nameOr(line.getDescription(), unnamedExpense()));
    }

    /** The header fields as a form. */
    public HeaderForm headerFormFor(final String tripId) {
        final HeaderForm form = new HeaderForm();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return form;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.YES);
        form.setSubmittedBy(report.getSubmittedBy());
        form.setPaymentInstructions(report.getPaymentInstructions());
        return form;
    }

    /** A fresh expense form: dollars, Other. */
    public ExpenseForm newLineForm() {
        return new ExpenseForm();
    }

    /** The expense dialog's form for an existing line; a fresh form when the line is gone. */
    public ExpenseForm lineFormFor(final String tripId, final String lineId) {
        final Trip trip = gate.viewableTrip(tripId);
        final ExpenseLine line = (trip == null) ? null
                : reportOrDefault(trip, Cached.YES).line(lineId);
        return (line == null) ? newLineForm() : formOf(line, SpendCategoryCommands.of(trip));
    }

    /**
     * Whether the expense dialog may open on this expense: the caller may edit the report, the expense is still on
     * it, and no recorded payment holds it ({@link #saveLine} refuses the other two). The page's Edit opens on THIS
     * answer, not on its command having run: a page drawn before another editor's change can decode the click
     * against a different row's button, which still carries the clicked expense's id, so a gone expense would open
     * blank (and Save would add it again) and a paid one would open for nothing.
     */
    public boolean lineEditable(final String tripId, final String lineId) {
        final Trip trip = canEditExpenses(tripId) ? gate.viewableTrip(tripId) : null;
        final TripExpenseReport report = (trip == null) ? null : reportOrDefault(trip, Cached.YES);
        return report != null && report.line(lineId) != null && !report.isPaid(lineId);
    }

    /**
     * Whether the report still holds this expense, for a viewer of the report. A paid expense counts: its receipt
     * dialog still opens (receipts can be added to it). Gone, its row's Receipts button must open nothing, or the
     * dialog would list whichever expense the view last named.
     */
    public boolean hasLine(final String tripId, final String lineId) {
        final Trip trip = gate.viewableTrip(tripId);
        return trip != null && reportOrDefault(trip, Cached.YES).line(lineId) != null;
    }

    /**
     * The line as a form; a category its organization's list does not know opens as the catch-all, and a
     * sub-category it does not know is left out. The sub-category is the one the expense STORES, never the
     * category's default: an expense filed under "Leader" alone opens on None, so editing its amount cannot re-file
     * it.
     */
    private static ExpenseForm formOf(final ExpenseLine line, final SpendCategories categories) {
        final ExpenseForm form = new ExpenseForm();
        form.setId(line.getId());
        form.setDate(line.getDate());
        final boolean known = categories.get(line.getCategory()) != null;
        form.setCategory(known ? line.getCategory() : SpendCategories.GENERAL);
        form.setCategoryPart((known && categories.get(line.getCategoryPart()) != null) ? line.getCategoryPart()
                : null);
        form.setDescription(line.getDescription());
        form.setCurrency(line.getCurrency());
        form.setAmount(dollars(line.getAmountMinor()));
        form.setBudgetLineId(line.getBudgetLineId());
        form.setNote(line.getNote());
        form.setPaidStatus((line.isOutOfPocket() ? ExpensePaidStatus.NOT_PAID : ExpensePaidStatus.ORG).name());
        return form;
    }

    /**
     * Every expense as a form (the REST GET). An expense with a sub-category gives its category as ONE value,
     * {@code LEADER:AIRFARE}, as it always has and as a write takes it.
     */
    public List<ExpenseForm> lineFormsFor(final String tripId) {
        final List<ExpenseForm> forms = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return forms;
        }
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        for (final ExpenseLine line : reportOrDefault(trip, Cached.YES).getLines()) {
            final ExpenseForm form = formOf(line, categories);
            form.setCategory(SpendCategoryCommands.joined(form.getCategory(), form.getCategoryPart()));
            form.setCategoryPart(null);
            forms.add(form);
        }
        return forms;
    }

    /** A fresh currency form. */
    public CurrencyForm newCurrencyForm() {
        return new CurrencyForm();
    }

    /** The currency dialog's form for a currency the report has; a fresh form when it is gone. */
    public CurrencyForm currencyFormFor(final String tripId, final String code) {
        final Trip trip = gate.viewableTrip(tripId);
        final CurrencyRate rate = (trip == null) ? null
                : reportOrDefault(trip, Cached.YES).currency(code);
        if (rate == null) {
            return newCurrencyForm();
        }
        final CurrencyForm form = currencyForm(rate);
        form.setRateLocked(rateLock(reportOrDefault(trip, Cached.YES), rate.getCode()));
        return form;
    }

    /**
     * Why a currency's rate may not change, or null. A rate sets the dollars of every expense in it, so it is
     * fixed once the report is submitted (owner, 2026-12-19: withdrawing the submission frees it), and while an
     * expense in it is in a recorded payment, which a withdrawn submission does not undo. A new currency, and a
     * note, are never locked: neither changes a dollar already claimed.
     */
    static String rateLock(final TripExpenseReport report, final String code) {
        if (report.getSubmittedOn() != null) {
            return Text.get("feedback.expenseCommands.rateLockedSubmitted");
        }
        final boolean paid = report.linesUsing(code).stream().anyMatch(line -> report.isPaid(line.getId()));
        return paid ? Text.get("feedback.expenseCommands.rateLockedPaid") : null;
    }

    private static CurrencyForm currencyForm(final CurrencyRate rate) {
        final CurrencyForm form = new CurrencyForm();
        form.setCode(rate.getCode());
        form.setRate(ExpenseMath.rate(rate.getPerUsdMicros()).doubleValue());
        form.setNote(rate.getNote());
        form.setExisting(true);
        return form;
    }

    /** Every currency as a form (the REST GET). */
    public List<CurrencyForm> currencyFormsFor(final String tripId) {
        final List<CurrencyForm> forms = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return forms;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.YES);
        for (final CurrencyRate rate : report.getCurrencies()) {
            final CurrencyForm form = currencyForm(rate);
            form.setRateLocked(rateLock(report, rate.getCode()));
            forms.add(form);
        }
        return forms;
    }

    /** The expense dialog's Currency menu: USD, the report's currencies, then "Add a currency...". */
    public List<Choice> currencyChoices(final String tripId) {
        final List<Choice> choices = new ArrayList<>();
        choices.add(choice(ExpenseLine.USD, "USD"));
        final Trip trip = gate.viewableTrip(tripId);
        if (trip != null) {
            for (final CurrencyRate rate : reportOrDefault(trip, Cached.YES).getCurrencies()) {
                choices.add(choice(rate.getCode(), rate.getCode()));
            }
        }
        choices.add(choice(ExpenseViews.NEW_CURRENCY, Text.get("feedback.expenseCommands.addCurrency")));
        return choices;
    }

    /**
     * The expense dialog's Budget line menu: every line of the trip's budget, shared then per person then
     * lodging, labeled with what it plans for the whole trip ("Shared: Guide ($1,440.00)").
     */
    public List<Choice> budgetChoices(final String tripId) {
        final List<Choice> choices = new ArrayList<>();
        final TripBudget budget = canViewExpenses(tripId) ? budgetOf(tripId) : null;
        if (budget == null) {
            return choices;
        }
        for (final BudgetLine line : budget.getLines()) {
            final String planned = money(ExpenseMath.budgeted(budget, line));
            choices.add(choice(line.getId(), line.isShared()
                    ? Text.get("feedback.expenseCommands.budgetChoiceShared", line.getName(), planned)
                    : Text.get("feedback.expenseCommands.budgetChoicePerPerson", line.getName(), planned)));
        }
        final Map<String, ReservationOffer> offers = BudgetCommands.offersById(tripId);
        for (final BudgetLodgingLine line : budget.getLodging()) {
            final ReservationOffer offer = offers.get(line.getOfferId());
            choices.add(choice(line.getId(), Text.get("feedback.expenseCommands.budgetChoiceLodging",
                    BudgetCommands.lodgingLabel(line, offer), money(ExpenseMath.budgeted(line, offer)))));
        }
        return choices;
    }

    /**
     * The Category menu: the trip's organization's categories in menu order, Split ones included, value = the id
     * (owner, 2026-12-24: top-level names only; a Split category's sub-category has a menu of its own). A hidden
     * category is offered only as the form's own value, since a menu without its value posts its first option.
     */
    public List<Choice> categoryChoices(final String tripId, final String current) {
        return SpendCategoryCommands.topChoices(SpendCategoryCommands.forTripId(tripId), current, true);
    }

    /**
     * The Category just chosen in the dialog sets the Sub-category: a Split category's default, none for any
     * other. Only a choice made in the dialog does this, never opening a saved expense.
     */
    public void pickCategory(final String tripId, final ExpenseForm form) {
        if (form != null) {
            final SpendCategories categories = SpendCategoryCommands.forTripId(tripId);
            form.setCategoryPart(categories.defaultSub(categories.idOf(form.getCategory())));
        }
    }

    /**
     * Puts an open expense form right after the category list was saved under it: a category the list no longer
     * knows becomes the catch-all, and a sub-category it no longer allows is dropped. What the expense already
     * STORES is left alone, as its own save leaves it.
     */
    public void afterCategories(final String tripId, final ExpenseForm form) {
        final Trip trip = (form == null) ? null : gate.viewableTrip(tripId);
        if (trip == null) {
            return;
        }
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        final ExpenseLine stored = (form.getId() == null) ? null : reportOrDefault(trip, Cached.YES).line(form.getId());
        final FiledUnder filed = SpendCategoryCommands.filedAs(categories, form.getCategory(),
                form.getCategoryPart());
        if (filed == null) {
            form.setCategory(SpendCategories.GENERAL);
            form.setCategoryPart(null);
        } else if (!partAllowed(categories, filed, stored)) {
            form.setCategoryPart(null);
        }
    }

    /**
     * The Payment menu: Claimed or Paid separately; value = the enum name. {@code REIMBURSED} reads "Paid
     * separately" too and is not offered: a stored one opens as {@code ORG} and {@link #saveLine} keeps it.
     */
    public List<Choice> paidStatuses() {
        return choicesOf(new ExpensePaidStatus[] {ExpensePaidStatus.NOT_PAID, ExpensePaidStatus.ORG},
                ExpensePaidStatus::getLabel);
    }

    /**
     * The budget line just chosen in the dialog sets the category and the sub-category to match it (both still
     * editable after). A line of a Split category that names no sub-category gives the category's default, as
     * choosing that category in the Category menu would.
     */
    public void pickBudgetLine(final String tripId, final ExpenseForm form) {
        final SpendCategories categories = SpendCategoryCommands.forTripId(tripId);
        final FiledUnder filed = (form == null) ? null
                : categoryOf(budgetOf(tripId), categories, form.getBudgetLineId());
        if (filed != null) {
            form.setCategory(filed.category());
            form.setCategoryPart((filed.part() == null) ? categories.defaultSub(filed.category()) : filed.part());
        }
    }

    /**
     * The category a budget line implies: its own with its sub-category, Lodging for a lodging line, and for a
     * per-person line its category when it names one, else the catch-all; null for no line or one that is gone.
     * Always a pair a NEW expense may be saved under: ids the organization's list knows, and the sub-category
     * only while the line's category is still Split. A budget line keeps the pair it stores after its category
     * stops being Split, but an expense matched to it now would be refused with it.
     */
    static FiledUnder categoryOf(final TripBudget budget, final SpendCategories categories,
            final String budgetLineId) {
        if (budget == null || budgetLineId == null) {
            return null;
        }
        final BudgetLine line = budget.line(budgetLineId);
        if (line != null) {
            final String category = categories.known(line.getCategory());
            final boolean part = line.isShared() && category.equals(line.getCategory())
                    && categories.twoPart(category) && categories.canBeSub(line.getCategoryPart());
            return new FiledUnder(category, part ? line.getCategoryPart() : null);
        }
        return (budget.lodgingLine(budgetLineId) == null) ? null
                : new FiledUnder(categories.known(SpendCategories.LODGING), null);
    }

    /** The Reports dashboard card's number: what has been spent, or "No expenses yet". */
    public String expenseHeadline(final String tripId) {
        if (!canViewExpenses(tripId)) {
            return "";
        }
        final TripExpenseReport report = DAO.getInstance().getTripExpenseReport(tripId, Cached.YES).orElse(null);
        if (report == null || report.getLines().isEmpty()) {
            return Text.get("feedback.expenseCommands.noExpenses");
        }
        return Text.get("feedback.expenseCommands.spent", money(ExpenseMath.total(report)));
    }

    // ================================================================== writes

    /** Saves the report's own fields; refusals land on {@code form.problem} and growl. */
    public boolean saveHeader(final String tripId, final HeaderForm form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : headerRefusal(form);
        final Trip trip = gate.editableTrip(tripId, form, refusal, notAllowed());
        if (trip == null) {
            return false;
        }
        final String problem = headerProblem(form);
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        report.setSubmittedBy(Util.trimToNull(form.getSubmittedBy()));
        report.setPaymentInstructions(Util.trimToNull(form.getPaymentInstructions()));
        if (!persist(trip, report, refusal, "saved the details",
                Text.get("feedback.expenseCommands.reportSaved"))) {
            return false;
        }
        form.setProblem(null);
        return true;
    }

    private static Consumer<String> headerRefusal(final HeaderForm form) {
        return message -> refuseHeader(form, message);
    }

    /** The header has no dialog of its own: a refusal both growls and stays on the form for the REST answer. */
    private static void refuseHeader(final HeaderForm form, final String message) {
        form.setProblem(message);
        refuse(message);
    }

    private static String headerProblem(final HeaderForm form) {
        final String name = tooLong("feedback.moneyForms.nameTooLong", form.getSubmittedBy(), MAX_NAME);
        if (name != null) {
            return name;
        }
        return tooLong("feedback.moneyForms.paymentInstructionsTooLong", form.getPaymentInstructions(), MAX_TEXT);
    }

    /** Stamps the report submitted, by the caller, now; refusals growl. Submitting again re-stamps it. */
    public boolean submit(final String tripId) {
        final Trip trip = gate.editableTrip(tripId, tripId, PageFeedback::refuse, notAllowed());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        if (report.getLines().isEmpty()) {
            return refuse(Text.get("feedback.expenseCommands.nothingToSubmit"));
        }
        if (report.getSubmittedBy() == null) {
            report.setSubmittedBy(callerName());
        }
        report.setSubmittedById(caller().personId());
        report.setSubmittedOn(LocalDateTime.now());
        return persist(trip, report, PageFeedback::refuse, "submitted",
                Text.get("feedback.expenseCommands.reportSubmitted"));
    }

    /** Takes the submit stamp back off (the report is a draft again, unless it has been paid); refusals growl. */
    public boolean unsubmit(final String tripId) {
        final Trip trip = gate.editableTrip(tripId, tripId, PageFeedback::refuse, notAllowed());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        if (report.getSubmittedOn() == null) {
            return true;
        }
        report.setSubmittedOn(null);
        report.setSubmittedById(null);
        return persist(trip, report, PageFeedback::refuse, "withdrew the submission",
                Text.get("feedback.expenseCommands.submissionWithdrawn"));
    }

    /** Adds a currency or edits a rate; refusals land on {@code form.problem}. */
    public boolean saveCurrency(final String tripId, final CurrencyForm form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : form::setProblem;
        final Trip trip = gate.editableTrip(tripId, form, refusal, notAllowed());
        if (trip == null) {
            return false;
        }
        final String code = CurrencyRate.normalizeCode(form.getCode());
        final String problem = currencyProblem(code, form.getRate(), form.getNote());
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final CurrencyRate existing = report.currency(code);
        if (form.isExisting() && existing == null) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.currencyGone"));
        }
        if (!form.isExisting() && existing != null) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.currencyAlreadyThere", code));
        }
        final String locked = (existing == null || existing.getPerUsdMicros() == micros(form.getRate())) ? null
                : rateLock(report, code);
        if (locked != null) {
            return refuseInto(refusal, locked);
        }
        if (existing == null && report.getCurrencies().size() >= MAX_CURRENCIES) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.tooManyCurrencies", MAX_CURRENCIES));
        }
        final CurrencyRate rate = CurrencyRate.builder().code(code).perUsdMicros(micros(form.getRate()))
                .note(form.getNote()).build();
        putAt(report.getCurrencies(), existing, rate);
        if (!persist(trip, report, refusal, ((existing == null) ? "added " : "set the rate of ") + code + " at "
                + ExpenseMath.rate(rate.getPerUsdMicros()).toPlainString(),
                Text.get("feedback.expenseCommands.currencySaved"))) {
            return false;
        }
        form.setCode(code);
        form.setExisting(true);
        form.setProblem(null);
        return true;
    }

    /** Why a currency cannot be saved, or null. */
    private static String currencyProblem(final String code, final Double rate, final String note) {
        if (code == null) {
            return Text.get("feedback.expenseCommands.currencyCodeShape");
        }
        if (ExpenseLine.USD.equals(code)) {
            return Text.get("feedback.expenseCommands.dollarsNeedNoRate");
        }
        final long micros = micros(rate);
        if (rate == null || rate.isNaN() || rate.isInfinite() || micros <= 0L || micros > MAX_RATE_MICROS) {
            return Text.get("feedback.expenseCommands.enterRate", code);
        }
        return tooLong("feedback.moneyForms.noteTooLong", note, MAX_NOTE);
    }

    /** A typed rate in millionths, HALF_UP; 0 for null or not a number. */
    static long micros(final Double rate) {
        if (rate == null || rate.isNaN() || rate.isInfinite()) {
            return 0L;
        }
        return ExpenseMath.micros(BigDecimal.valueOf(rate));
    }

    /** Removes a currency no expense uses; refusals growl. Removing one that is already gone succeeds quietly. */
    public boolean deleteCurrency(final String tripId, final String code) {
        final Trip trip = gate.editableTrip(tripId, code, PageFeedback::refuse, notAllowed());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final CurrencyRate rate = report.currency(code);
        if (rate == null) {
            return true;
        }
        final int using = report.linesUsing(code).size();
        if (using > 0) {
            return refuse(Text.get("feedback.expenseCommands.currencyUsedByExpenses", using, code));
        }
        final int advances = report.advancesUsing(code).size();
        if (advances > 0) {
            return refuse(Text.get("feedback.expenseCommands.currencyUsedByAdvances", advances, code));
        }
        report.getCurrencies().remove(rate);
        return persist(trip, report, PageFeedback::refuse, "removed " + code,
                Text.get("feedback.expenseCommands.currencyRemoved"));
    }

    /**
     * Creates or edits an expense; refusals land on {@code form.problem}, a new line's id on {@code form.id}.
     * Choosing "Add a currency..." in the form adds that currency in the same put. A blank category takes the
     * matched budget line's (else Other).
     */
    public boolean saveLine(final String tripId, final ExpenseForm form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : form::setProblem;
        final Trip trip = gate.editableTrip(tripId, form, refusal, notAllowed());
        if (trip == null) {
            return false;
        }
        final String problem = lineProblem(form);
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final String currency = currencyFor(report, form, refusal);
        if (currency == null) {
            return false;
        }
        final TripBudget budget = budgetOf(tripId);
        final String budgetLineId = Util.trimToNull(form.getBudgetLineId());
        final SpendCategories categories = SpendCategoryCommands.of(trip);
        final FiledUnder matched = categoryOf(budget, categories, budgetLineId);
        if (budgetLineId != null && matched == null) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.budgetLineGone"));
        }
        final boolean adding = form.getId() == null || form.getId().isBlank();
        final ExpenseLine existing = adding ? null : report.line(form.getId());
        if (!adding && existing == null) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.expenseGone"));
        }
        // A blank category takes the matched budget line's, sub-category included, as the dialog's Budget line
        // menu does. Never the category's DEFAULT sub-category: only a choice in a dialog seeds that.
        final FiledUnder unfiled = (matched == null) ? new FiledUnder(SpendCategories.GENERAL, null) : matched;
        final FiledUnder filed = (Util.trimToNull(form.getCategory()) == null) ? unfiled
                : SpendCategoryCommands.filedAs(categories, form.getCategory(), form.getCategoryPart());
        if (filed == null || !partAllowed(categories, filed, existing)) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.chooseCategory"));
        }
        // Nothing of an expense changes once a payment settles it (owner, 2026-12-19): whoever tracks the payments
        // reconciled against what it said then. A finance admin takes it off the payment first.
        if (!adding && report.isPaid(existing.getId())) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.paidLine"));
        }
        if (adding && report.getLines().size() >= MAX_LINES) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.tooManyExpenses", MAX_LINES));
        }
        final ExpensePaidStatus paidStatus = keptPaidStatus(existing, paidStatusOf(form));
        final ExpenseLine line = ExpenseLine.builder().id(adding ? null : existing.getId()).date(form.getDate())
                .category(filed.category()).categoryPart(filed.part()).description(form.getDescription())
                .currency(currency)
                .amountMinor(cents(form.getAmount())).budgetLineId(budgetLineId).note(form.getNote())
                .receiptIds(adding ? null : existing.getReceiptIds()).paidStatus(paidStatus).build();
        putAt(report.getLines(), existing, line);
        if (!persist(trip, report, refusal, (adding ? "added" : "edited") + " expense '" + line.getDescription()
                + "'", Text.get("feedback.expenseCommands.expenseSaved"))) {
            return false;
        }
        form.setId(line.getId());
        form.setCurrency(currency);
        form.setCategory(filed.category());
        form.setCategoryPart(filed.part());
        form.setPaidStatus(paidStatus.name());
        form.setNewCode(null);
        form.setNewRate(null);
        form.setProblem(null);
        return true;
    }

    /**
     * The status to store: the menu offers one "Paid separately" ({@code ORG}), so a line stored
     * {@code REIMBURSED} that is still paid separately keeps its own value instead of being rewritten.
     */
    private static ExpensePaidStatus keptPaidStatus(final ExpenseLine existing, final ExpensePaidStatus asked) {
        return (existing != null && asked.isSettled() && existing.getPaidStatus().isSettled())
                ? existing.getPaidStatus() : asked;
    }

    /** The form's paid status; Claimed when it names none. */
    private static ExpensePaidStatus paidStatusOf(final ExpenseForm form) {
        final ExpensePaidStatus status = parse(ExpensePaidStatus.class, form.getPaidStatus());
        return (status == null) ? ExpensePaidStatus.NOT_PAID : status;
    }

    /** {@link SpendCategoryCommands#partAllowed} against what the expense already stores. */
    private static boolean partAllowed(final SpendCategories categories, final FiledUnder filed,
            final ExpenseLine existing) {
        return SpendCategoryCommands.partAllowed(categories, filed, (existing == null) ? null
                : existing.getCategory(), (existing == null) ? null : existing.getCategoryPart());
    }

    private static String lineProblem(final ExpenseForm form) {
        if (Util.trimToNull(form.getPaidStatus()) != null
                && parse(ExpensePaidStatus.class, form.getPaidStatus()) == null) {
            return Text.get("feedback.expenseCommands.choosePaidStatus");
        }
        if (Util.trimToNull(form.getDescription()) == null) {
            return Text.get("feedback.expenseCommands.needsDescription");
        }
        final String description =
                tooLong("feedback.moneyForms.descriptionTooLong", form.getDescription(), MAX_DESCRIPTION);
        if (description != null) {
            return description;
        }
        final Double amount = form.getAmount();
        if (amount == null || amount.isNaN() || amount.isInfinite() || amount < 0
                || cents(amount) > MAX_AMOUNT_MINOR) {
            return Text.get("feedback.expenseCommands.enterLineAmount");
        }
        return tooLong("feedback.moneyForms.noteTooLong", form.getNote(), MAX_NOTE);
    }

    /**
     * The line's currency code: USD, one the report has, or (for "Add a currency...") a new one added to
     * {@code report} here so it saves with the line. Null after refusing.
     */
    private static String currencyFor(final TripExpenseReport report, final ExpenseForm form,
            final Consumer<String> refusal) {
        return currencyFor(report, form.isAddingCurrency(), form.getCurrency(), form.getNewCode(), form.getNewRate(),
                refusal);
    }

    /** {@link #currencyFor(TripExpenseReport, ExpenseForm, Consumer)} for any dialog with the currency fields. */
    private static String currencyFor(final TripExpenseReport report, final boolean adding, final String currency,
            final String newCode, final Double newRate, final Consumer<String> refusal) {
        if (!adding) {
            final String code = CurrencyRate.normalizeCode(currency);
            if (code == null || (!ExpenseLine.USD.equals(code) && report.currency(code) == null)) {
                refusal.accept(Text.get("feedback.expenseCommands.chooseCurrency"));
                return null;
            }
            return code;
        }
        final String code = CurrencyRate.normalizeCode(newCode);
        if (code != null && (ExpenseLine.USD.equals(code) || report.currency(code) != null)) {
            return code;
        }
        final String problem = currencyProblem(code, newRate, null);
        if (problem != null) {
            refusal.accept(problem);
            return null;
        }
        if (report.getCurrencies().size() >= MAX_CURRENCIES) {
            refusal.accept(Text.get("feedback.expenseCommands.tooManyCurrencies", MAX_CURRENCIES));
            return null;
        }
        report.getCurrencies().add(CurrencyRate.builder().code(code).perUsdMicros(micros(newRate)).build());
        return code;
    }

    /** Deletes an expense and its receipts; refusals growl. Deleting one that is already gone succeeds quietly. */
    public boolean deleteLine(final String tripId, final String lineId) {
        final Trip trip = gate.editableTrip(tripId, lineId, PageFeedback::refuse, notAllowed());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final ExpenseLine line = report.line(lineId);
        if (line == null) {
            return true;
        }
        if (report.isPaid(lineId)) {
            return refuse(Text.get("feedback.expenseCommands.paidLine"));
        }
        report.getLines().remove(line);
        if (!persist(trip, report, PageFeedback::refuse, "deleted expense '" + line.getDescription() + "'",
                Text.get("feedback.expenseCommands.expenseDeleted"))) {
            return false;
        }
        // After the put: a refused save must leave the files its line still points at. A receipt another expense
        // (or the report) still holds is theirs too, and stays.
        final List<String> orphaned = new ArrayList<>(line.getReceiptIds());
        orphaned.removeIf(report::holdsReceipt);
        receiptSource.get().purge(orphaned);
        return true;
    }

    /** Moves an expense one place up ({@code dir < 0}) or down. */
    public boolean moveLine(final String tripId, final String lineId, final int dir) {
        final Trip trip = gate.editableTrip(tripId, lineId, PageFeedback::refuse, notAllowed());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final ExpenseLine line = report.line(lineId);
        if (line == null) {
            return refuse(Text.get("feedback.expenseCommands.expenseGone"));
        }
        final List<ExpenseLine> lines = report.getLines();
        final int from = lines.indexOf(line);
        final int to = from + ((dir < 0) ? -1 : 1);
        if (to < 0 || to >= lines.size()) {
            return true;
        }
        Collections.swap(lines, from, to);
        return persist(trip, report, PageFeedback::refuse, "moved expense '" + line.getDescription() + "'", null);
    }

    /**
     * Submits, then (when {@code emailTreasurer}) emails the report to the organization's treasurer: the Submit
     * dialog's one call. A refused email does not undo the submit; both outcomes growl.
     */
    public boolean submit(final String tripId, final Boolean emailTreasurer) {
        if (!submit(tripId)) {
            return false;
        }
        return !Boolean.TRUE.equals(emailTreasurer) || emailTreasurer(tripId);
    }

    // ================================================================== payments

    /** A fresh payment form, dated today. */
    public PaymentForm newPaymentForm() {
        final PaymentForm form = new PaymentForm();
        form.setDate(LocalDate.now());
        return form;
    }

    /** The payment dialog's form for a recorded payment; a fresh form when it is gone. */
    public PaymentForm paymentFormFor(final String tripId, final String paymentId) {
        final Trip trip = gate.viewableTrip(tripId);
        final ExpensePayment payment = (trip == null) ? null
                : reportOrDefault(trip, Cached.YES).payment(paymentId);
        return (payment == null) ? newPaymentForm() : paymentForm(payment);
    }

    private static PaymentForm paymentForm(final ExpensePayment payment) {
        final PaymentForm form = new PaymentForm();
        form.setId(payment.getId());
        form.setDate(payment.getDate());
        form.setAmount(dollars(payment.getAmountCents()));
        form.setMethod(payment.getMethod());
        form.setNote(payment.getNote());
        form.setLineIds(new ArrayList<>(payment.getLineIds()));
        return form;
    }

    /** Every payment as a form (the REST GET). */
    public List<PaymentForm> paymentFormsFor(final String tripId) {
        final List<PaymentForm> forms = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return forms;
        }
        for (final ExpensePayment payment : reportOrDefault(trip, Cached.YES).getPayments()) {
            forms.add(paymentForm(payment));
        }
        return forms;
    }

    /**
     * The payment dialog's checklist: every expense still to be paid, plus those of the payment being edited
     * ({@code paymentId}, blank for a new one), labeled "Oct 3, Taxi, $27.71".
     */
    public List<Choice> unpaidLineChoices(final String tripId, final String paymentId) {
        final List<Choice> choices = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return choices;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.YES);
        final ExpensePayment editing = report.payment(paymentId);
        for (final ExpenseLine line : report.getLines()) {
            final boolean mine = editing != null && editing.getLineIds().contains(line.getId());
            if (mine || (line.isOutOfPocket() && !report.isPaid(line.getId()))) {
                choices.add(choice(line.getId(), ((line.getDate() == null) ? various()
                        : Formats.date(line.getDate(), RequestContext.currentLocale()))
                        + ", " + nameOr(line.getDescription(), unnamedExpense()) + ", "
                        + money(ExpenseMath.lineUsd(report, line))));
            }
        }
        return choices;
    }

    /**
     * What the ticked expenses add up to, shown beside the payment's Amount for reference only. Ticking once
     * overwrote Amount, which lost a figure the treasurer had already typed: a payment often differs from its
     * expenses (the cash advance, a partial payment), so Amount is never derived. Null for a caller who may not
     * view the report.
     */
    public String selectedTotal(final String tripId, final PaymentForm form) {
        final Trip trip = (form == null) ? null : gate.viewableTrip(tripId);
        return (trip == null) ? null
                : money(ExpenseMath.linesUsd(reportOrDefault(trip, Cached.YES), form.getLineIds()));
    }

    /**
     * Records a payment (blank {@code form.id}) or edits one; refusals land on {@code form.problem}, a new
     * payment's id on {@code form.id}. Finance admins only. The amount is signed and free: the note says why it
     * differs from the expenses it settles.
     */
    public boolean recordPayment(final String tripId, final PaymentForm form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : form::setProblem;
        final Trip trip = gate.settleableTrip(tripId, form, refusal, notSettler());
        if (trip == null) {
            return false;
        }
        final String problem = paymentProblem(form);
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final boolean adding = form.getId() == null || form.getId().isBlank();
        final ExpensePayment existing = adding ? null : report.payment(form.getId());
        if (!adding && existing == null) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.paymentGone"));
        }
        if (adding && report.getPayments().size() >= MAX_PAYMENTS) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.tooManyPayments", MAX_PAYMENTS));
        }
        final List<String> lineIds = distinct(form.getLineIds());
        final String lineProblem = paymentLinesProblem(report, existing, lineIds);
        if (lineProblem != null) {
            return refuseInto(refusal, lineProblem);
        }
        final ExpensePayment payment = ExpensePayment.builder().id(adding ? null : existing.getId())
                .date(form.getDate()).amountCents(cents(form.getAmount())).method(form.getMethod())
                .note(form.getNote()).lineIds(lineIds)
                .recordedById(adding ? caller().personId() : existing.getRecordedById())
                .recordedBy(adding ? callerName() : existing.getRecordedBy())
                .recordedOn(adding ? LocalDateTime.now() : existing.getRecordedOn()).build();
        putAt(report.getPayments(), existing, payment);
        final String what = (adding ? "recorded" : "edited") + " a payment of " + money(payment.getAmountCents())
                + " by " + payment.getMethod() + " for " + lineIds.size()
                + ((lineIds.size() == 1) ? " expense" : " expenses");
        if (!persist(trip, report, refusal, what, adding ? Text.get("feedback.expenseCommands.paymentRecorded")
                : Text.get("feedback.expenseCommands.paymentSaved"))) {
            return false;
        }
        form.setId(payment.getId());
        form.setLineIds(new ArrayList<>(lineIds));
        form.setProblem(null);
        return true;
    }

    private static String paymentProblem(final PaymentForm form) {
        if (form.getDate() == null) {
            return Text.get("feedback.expenseCommands.enterPaidDate");
        }
        final String amount = signedDollarsProblem("feedback.moneyForms.signedAmountRange", form.getAmount());
        if (amount != null) {
            return amount;
        }
        if (Util.trimToNull(form.getMethod()) == null) {
            return Text.get("feedback.expenseCommands.enterMethod");
        }
        final String method = tooLong("feedback.moneyForms.methodTooLong", form.getMethod(), MAX_NAME);
        return (method != null) ? method : tooLong("feedback.moneyForms.noteTooLong", form.getNote(), MAX_NOTE);
    }

    /** Why these lines cannot be in this payment, or null: each must be still to be paid, or already in it. */
    private static String paymentLinesProblem(final TripExpenseReport report, final ExpensePayment editing,
            final List<String> lineIds) {
        for (final String lineId : lineIds) {
            final ExpenseLine line = report.line(lineId);
            if (line == null) {
                return Text.get("feedback.expenseCommands.tickedExpenseGone");
            }
            if (!line.isOutOfPocket()) {
                return Text.get("feedback.expenseCommands.needsNoPayment",
                        nameOr(line.getDescription(), unnamedExpense()),
                        line.getPaidStatus().getLabel().toLowerCase(Locale.ROOT));
            }
            final ExpensePayment holder = report.paymentFor(lineId);
            if (holder != null && holder != editing) {
                return Text.get("feedback.expenseCommands.alreadyInPayment",
                        nameOr(line.getDescription(), unnamedExpense()));
            }
        }
        return null;
    }

    private static List<String> distinct(final List<String> ids) {
        final List<String> out = new ArrayList<>();
        if (ids != null) {
            for (final String id : ids) {
                if (id != null && !id.isBlank() && !out.contains(id)) {
                    out.add(id);
                }
            }
        }
        return out;
    }

    /** Deletes a payment (its expenses are unpaid again); refusals growl. Deleting one already gone succeeds. */
    public boolean deletePayment(final String tripId, final String paymentId) {
        final Trip trip = gate.settleableTrip(tripId, paymentId, PageFeedback::refuse, notSettler());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final ExpensePayment payment = report.payment(paymentId);
        if (payment == null) {
            return true;
        }
        report.getPayments().remove(payment);
        return persist(trip, report, PageFeedback::refuse, "deleted the payment of "
                + money(payment.getAmountCents()) + " by " + payment.getMethod(),
                Text.get("feedback.expenseCommands.paymentDeleted"));
    }

    // ================================================================== PDF and the treasurer

    /** Whether the report can be emailed: a reader of it, on a trip whose organization has a treasurer. */
    public boolean hasTreasurer(final String tripId) {
        final Trip trip = gate.viewableTrip(tripId);
        return trip != null && treasurerEmail(trip) != null;
    }

    /** The treasurer address for a trip's organization (its own setting, else the site's), or null. */
    String treasurerEmail(final Trip trip) {
        final String value = configSource.get().getString(KnownSettings.FINANCE_TREASURER_EMAIL,
                trip.getOrganization());
        return EmailAddresses.isValid(value) ? value.trim() : null;
    }

    /**
     * The report as a PDF in {@code locale} (with its receipts appended when {@code withReceipts}), or null for a
     * caller who may not read it. A download is in the request's language; the treasurer's copy in theirs.
     */
    public byte[] reportPdf(final String tripId, final boolean withReceipts, final Locale locale) {
        if (!canViewExpenses(tripId)) {
            return null;
        }
        final Trip trip = gate.knownTrip(tripId);
        final TripExpenseReport report = reportOrDefault(trip, Cached.YES);
        final Map<String, String> labels = new HashMap<>();
        final List<ExpenseReportPdf.ReceiptDoc> receipts = receiptDocs(report, labels, locale);
        return ExpenseReportPdf.render(reportPageIn(tripId, locale), labels, withReceipts ? receipts : List.of(),
                locale, trip.getKind());
    }

    /**
     * Every receipt ONCE, in report order (report level first, then line by line), numbered R1, R2...; fills
     * {@code labels} with each expense's numbers ("R2, R3") for the PDF's Receipts column. A receipt on several
     * expenses keeps the one number on each of them and is appended once, listing everything it is for: a
     * statement repeated per expense would triple the treasurer's attachment for nothing.
     */
    private List<ExpenseReportPdf.ReceiptDoc> receiptDocs(final TripExpenseReport report,
            final Map<String, String> labels, final Locale locale) {
        final Map<String, List<String>> forWhat = new LinkedHashMap<>();
        for (final String id : report.getReceiptIds()) {
            forWhat.computeIfAbsent(id, key -> new ArrayList<>())
                    .add(Text.forLocale(locale, "pdf.expenseReport.forTheReport"));
        }
        for (final ExpenseLine line : report.getLines()) {
            for (final String id : line.getReceiptIds()) {
                forWhat.computeIfAbsent(id, key -> new ArrayList<>()).add(line.getDescription());
            }
        }
        // Numbered ONCE: the Receipts column and the appended pages must cite the same R for the same receipt.
        final Map<String, String> numberOf = new LinkedHashMap<>();
        for (final String id : forWhat.keySet()) {
            numberOf.put(id, "R" + (numberOf.size() + 1));
        }
        for (final ExpenseLine line : report.getLines()) {
            if (!line.getReceiptIds().isEmpty()) {
                labels.put(line.getId(), String.join(", ", line.getReceiptIds().stream().map(numberOf::get).toList()));
            }
        }
        final List<ExpenseReportPdf.ReceiptDoc> docs = new ArrayList<>();
        final ExpenseReceipts store = receiptSource.get();
        for (final Map.Entry<String, String> numbered : numberOf.entrySet()) {
            docs.add(receiptDoc(store, numbered.getKey(), numbered.getValue(),
                    forWhatText(forWhat.get(numbered.getKey())), locale));
        }
        return docs;
    }

    /** "Taxi, Dinner": what one receipt is for; a line with no description is skipped, as it always printed blank. */
    private static String forWhatText(final List<String> descriptions) {
        final List<String> named = new ArrayList<>(descriptions);
        named.removeIf(text -> text == null || text.isBlank());
        return named.isEmpty() ? null : String.join(", ", named);
    }

    private static ExpenseReportPdf.ReceiptDoc receiptDoc(final ExpenseReceipts store, final String mediaId,
            final String label, final String forWhat, final Locale locale) {
        final MediaItem item = DAO.getInstance().getMedia(mediaId, Cached.YES).orElse(null);
        if (item == null) {
            return new ExpenseReportPdf.ReceiptDoc(label, forWhat,
                    Text.forLocale(locale, "pdf.expenseReport.receiptDeleted"), null, null);
        }
        final ExpenseReceipts.Served served = store.served(item, false).orElse(null);
        return new ExpenseReportPdf.ReceiptDoc(label, forWhat, item.getTitle(),
                (served == null) ? item.getContentType() : served.contentType(),
                (served == null) ? null : served.bytes());
    }

    /**
     * Emails the report to the organization's treasurer as ONE PDF with the receipts appended (owner decision
     * 2026-10-26); when that would be too large for an email, the report alone, saying so in the message. The
     * submitter is the Reply-To. Records who it went to and when; refusals growl. The mail and the PDF are in
     * the treasurer's language (staff: their own saved choice, else English), never the submitter's.
     */
    public boolean emailTreasurer(final String tripId) {
        final Trip trip = gate.editableTrip(tripId, tripId, PageFeedback::refuse, notAllowed());
        if (trip == null) {
            return false;
        }
        final String treasurer = treasurerEmail(trip);
        if (treasurer == null) {
            final String orgName = nameOr(orgName(trip), null);
            return refuse((orgName == null) ? Text.get("feedback.expenseCommands.noTreasurer")
                    : Text.get("feedback.expenseCommands.noTreasurerFor", orgName));
        }
        final Locale locale = ReaderLanguage.ofStaffAddress(treasurer, trip);
        byte[] pdf = reportPdf(tripId, true, locale);
        final boolean receiptsLeftOut = pdf.length > MailCommands.MAX_ATTACHMENT_BYTES;
        if (receiptsLeftOut) {
            pdf = reportPdf(tripId, false, locale);
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final EditableMail.Words words = treasurerWords(trip, report, receiptsLeftOut, locale);
        final boolean sent = mailSource.get().sendWithAttachment(
                new MailAddressCommands(configSource.get()).tripSender(trip), treasurer, callerEmail(),
                words.subject(), words.body(), ExpenseReportPdf.fileName(trip.getTitle()),
                pdf, ExpenseReceipts.PDF, caller().auditActor());
        if (!sent) {
            return refuse(Text.get("feedback.expenseCommands.notEmailed", treasurer));
        }
        report.setEmailedTo(treasurer);
        report.setEmailedOn(LocalDateTime.now());
        persist(trip, report, PageFeedback::refuse, "emailed the report to " + treasurer, null);
        info(receiptsLeftOut ? Text.get("feedback.expenseCommands.emailedWithoutReceipts", treasurer)
                : Text.get("feedback.expenseCommands.emailed", treasurer));
        return true;
    }

    /**
     * The message to the treasurer: who, what trip, the bottom line, and what is attached. Every label and line
     * comes from the same locale-explicit page the PDF is drawn from, so the two read alike.
     */
    private EditableMail.Words treasurerWords(final Trip trip, final TripExpenseReport report,
            final boolean receiptsLeftOut, final Locale locale) {
        final ExpensePage page = reportPageIn(trip.getId(), locale);
        final String who = nameOr(report.getSubmittedBy(), Text.forLocale(locale, "common.someone"));
        final boolean dated = page.getTripDates() != null && !page.getTripDates().isBlank();
        final String title = Util.orDefault(trip.getTitle(), "");
        final String totals = treasurerBody(page);
        final String instructions = instructionsBlock(report, locale);
        final String attached = Text.forLocale(locale, receiptsLeftOut ? "mail.expenseReport.attachedAlone"
                : "mail.expenseReport.attachedWithReceipts");
        final Map<String, Object> values = new LinkedHashMap<>();
        values.put("tripTitle", title);
        values.put("submittedBy", who);
        values.put("submittedByNote", report.getSubmittedBy() == null ? "" : "(" + report.getSubmittedBy() + ")");
        values.put("tripDatesNote", dated ? " (" + page.getTripDates() + ")" : "");
        values.put("totalsBlock", new MailTemplates.Raw(totals));
        values.put("instructionsBlock", new MailTemplates.Raw(instructions));
        values.put("attachmentNote", attached);
        final String subject = (report.getSubmittedBy() == null)
                ? Text.forLocale(locale, "mail.expenseReport.subject", trip.getTitle())
                : Text.forLocale(locale, "mail.expenseReport.subjectBy", trip.getTitle(), report.getSubmittedBy());
        final String opening = dated
                ? Text.forLocale(locale, "mail.expenseReport.submittedDates", esc(who), esc(trip.getTitle()),
                        esc(page.getTripDates()))
                : Text.forLocale(locale, "mail.expenseReport.submitted", esc(who), esc(trip.getTitle()));
        return EditableMail.of(NoticeStarters.EXPENSE_REPORT_ID, trip.getOrgId(), locale, values,
                () -> new EditableMail.Words(subject,
                        "<p>" + opening + "</p>" + totals + instructions + "<p>" + esc(attached) + "</p>"));
    }

    /**
     * The bottom line: the totals' own rows, the trip cost worked down to the balance. Its name is the one the
     * accepted SpotBugs finding names ({@code spotbugs-exclude.xml}: every value goes through {@link #esc}); it held
     * the whole body before the body's words became editable.
     */
    private String treasurerBody(final ExpensePage page) {
        final StringBuilder html = new StringBuilder("<p>");
        for (final TotalRow row : page.getTotalRows()) {
            final boolean balance = TotalRow.STYLE_FINAL.equals(row.getStyle());
            // A settled balance is the word alone: "Settled: $0.00" on one line reads as "$0 has been settled".
            html.append(balance ? "<b>" : "")
                    .append((balance && page.isSettled()) ? esc(row.getLabel())
                            : labeled(row.getLabel(), row.getAmount()))
                    .append(balance ? "</b>" : "<br/>");
        }
        if (page.getBalanceHint() != null) {
            html.append("<br/>").append(esc(page.getBalanceHint()));
        }
        return html.append("</p>").toString();
    }

    /** The submitter's payment instructions as a paragraph; empty when they gave none. */
    private static String instructionsBlock(final TripExpenseReport report, final Locale locale) {
        return report.getPaymentInstructions() == null ? "" : "<p>" + labeled(locale,
                "pdf.expenseReport.paymentInstructions", report.getPaymentInstructions()) + "</p>";
    }

    /** "Trip cost: $1,234.00": a label read from {@code key}, a colon, and the value, escaped. */
    private static String labeled(final Locale locale, final String key, final String value) {
        return labeled(Text.forLocale(locale, key), value);
    }

    /**
     * A label that already holds a colon takes a comma before its value. Croatian sets a name apart with one
     * ("Dug prema: Ann Lee") so the name needs no case ending, and a second colon after the name ("Dug prema: Ann
     * Lee: $340.00") read as a typo in a mail about money.
     */
    static String labeled(final String label, final String value) {
        return esc(label) + (label.contains(":") ? ", " : ": ") + esc(value);
    }

    private static String esc(final String text) {
        return Html.escapeText(text).replace("\n", "<br/>");
    }

    /** The caller's own email, the treasurer's Reply-To; null when they have none. */
    private String callerEmail() {
        final Person.Id id = caller().personId();
        final Person person = (id == null) ? null : DAO.getInstance().getPerson(id, Cached.YES).orElse(null);
        return (person == null || !EmailAddresses.isValid(person.getEmail())) ? null : person.getEmail();
    }

    void mailForTest(final MailCommands mail) {
        this.mailSource = () -> mail;
    }

    /**
     * Links a stored receipt to a line, or to the report when {@code lineId} is blank, with the report's own
     * versioned put. Called by {@link ExpenseReceipts} after it stored the file, which rolls the file back when
     * this refuses.
     */
    boolean attachReceipt(final String tripId, final String lineId, final String mediaId,
            final Consumer<String> refusal) {
        final Trip trip = gate.editableTrip(tripId, mediaId, refusal, notAllowed());
        return trip != null && addReceipt(trip, reportOrDefault(trip, Cached.NO), lineId, mediaId,
                "attached a receipt", refusal);
    }

    /** The receipt dialog's Attach: {@link #linkReceipt(String, String, String, Consumer)}, growling either way. */
    public boolean linkReceipt(final String tripId, final String lineId, final String mediaId) {
        if (!linkReceipt(tripId, lineId, mediaId, PageFeedback::refuse)) {
            return false;
        }
        info(Text.get("feedback.expenseCommands.receiptAttached"));
        return true;
    }

    /**
     * Attaches a receipt this report ALREADY holds to one more line (or to the report when {@code lineId} is
     * blank): nothing is uploaded or copied, the same file is simply named in a second place. The id comes from
     * the client, so it is accepted only when this report holds it; another trip's receipt, or any other media
     * row, is "not on this report" (the PDF and the servlet trust the report's lists).
     */
    public boolean linkReceipt(final String tripId, final String lineId, final String mediaId,
            final Consumer<String> refusal) {
        final Trip trip = gate.editableTrip(tripId, mediaId, refusal, notAllowed());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        if (mediaId == null || !report.holdsReceipt(mediaId)) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.receiptNotHere"));
        }
        return addReceipt(trip, report, lineId, mediaId, "attached a receipt it already held", refusal);
    }

    /**
     * What every attach ends in, whichever way the receipt came: the holder must still exist and not hold it
     * already, its cap, the add, and the report's versioned put ({@code what} is the audit's wording).
     */
    private boolean addReceipt(final Trip trip, final TripExpenseReport report, final String lineId,
            final String mediaId, final String what, final Consumer<String> refusal) {
        final List<String> ids = report.receiptIdsOf(lineId);
        if (ids == null) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.expenseGone"));
        }
        if (ids.contains(mediaId)) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.receiptAlreadyHere"));
        }
        final boolean reportLevel = TripExpenseReport.isReportLevel(lineId);
        if (ids.size() >= (reportLevel ? MAX_REPORT_RECEIPTS : MAX_RECEIPTS_PER_LINE)) {
            return refuseInto(refusal, reportLevel
                    ? Text.get("feedback.expenseCommands.tooManyReportReceipts", MAX_REPORT_RECEIPTS)
                    : Text.get("feedback.expenseCommands.tooManyLineReceipts", MAX_RECEIPTS_PER_LINE));
        }
        ids.add(mediaId);
        return persist(trip, report, refusal, what, null);
    }

    /**
     * Whether a holder's receipts may no longer be taken off it: an expense a recorded payment settles keeps the
     * receipts it was reconciled with (owner, 2026-12-19). New ones may still be attached, and the report's own
     * receipts belong to no expense, so they are never locked.
     */
    private static boolean receiptsLocked(final TripExpenseReport report, final String lineId) {
        return !TripExpenseReport.isReportLevel(lineId) && report.isPaid(lineId);
    }

    /**
     * The receipt dialog's line for an expense whose receipts are locked ("This expense is in payment P1..."); null
     * for any other holder, and for someone who may not read the report.
     */
    public String receiptLockNote(final String tripId, final String lineId) {
        final Trip trip = TripExpenseReport.isReportLevel(lineId) ? null : gate.viewableTrip(tripId);
        final TripExpenseReport report = (trip == null) ? null : reportOrDefault(trip, Cached.YES);
        final ExpensePayment payment = (report == null) ? null : report.paymentFor(lineId);
        return (payment == null) ? null : Text.get("feedback.expenseCommands.receiptsLockedNote",
                paymentRef(report.getPayments().indexOf(payment)));
    }

    /** What taking a receipt off a holder came to. */
    enum Unlinked {
        /** Refused; the reason went to the caller's consumer. */
        REFUSED,
        /** Removed there, and another expense (or the report) still holds it: the file stays. */
        STILL_HELD,
        /** Removed from its last holder: the caller deletes the file. */
        LAST
    }

    /** Takes a receipt off one line (the report when {@code lineId} is blank), leaving it wherever else it is. */
    Unlinked unlinkReceipt(final String tripId, final String lineId, final String mediaId,
            final Consumer<String> refusal) {
        final Trip trip = gate.editableTrip(tripId, mediaId, refusal, notAllowed());
        if (trip == null) {
            return Unlinked.REFUSED;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final List<String> ids = report.receiptIdsOf(lineId);
        if (ids == null) {
            refusal.accept(Text.get("feedback.expenseCommands.expenseGone"));
            return Unlinked.REFUSED;
        }
        if (!ids.contains(mediaId)) {
            // Still on the report elsewhere is not "not on this report": the page shows it under the other expense.
            refusal.accept(Text.get(report.holdsReceipt(mediaId) ? "feedback.expenseCommands.receiptNotAttachedHere"
                    : "feedback.expenseCommands.receiptNotHere"));
            return Unlinked.REFUSED;
        }
        if (receiptsLocked(report, lineId)) {
            refusal.accept(Text.get("feedback.expenseCommands.receiptOnPaidLine"));
            return Unlinked.REFUSED;
        }
        ids.remove(mediaId);
        if (!persist(trip, report, refusal, "removed a receipt", null)) {
            return Unlinked.REFUSED;
        }
        return report.holdsReceipt(mediaId) ? Unlinked.STILL_HELD : Unlinked.LAST;
    }

    /**
     * Unlinks a receipt from EVERY place the report holds it: {@link Unlinked#LAST} when done (no holder is left,
     * so the caller deletes the file), {@link Unlinked#REFUSED} when it holds it nowhere or the put is refused.
     */
    Unlinked detachReceipt(final String tripId, final String mediaId, final Consumer<String> refusal) {
        final Trip trip = gate.editableTrip(tripId, mediaId, refusal, notAllowed());
        if (trip == null) {
            return Unlinked.REFUSED;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        if (!report.holdsReceipt(mediaId)) {
            refusal.accept(Text.get("feedback.expenseCommands.receiptNotHere"));
            return Unlinked.REFUSED;
        }
        if (report.linesWithReceipt(mediaId).stream().anyMatch(line -> report.isPaid(line.getId()))) {
            refusal.accept(Text.get("feedback.expenseCommands.receiptOnPaidLine"));
            return Unlinked.REFUSED;
        }
        report.getReceiptIds().remove(mediaId);
        for (final ExpenseLine line : report.linesWithReceipt(mediaId)) {
            line.getReceiptIds().remove(mediaId);
        }
        return persist(trip, report, refusal, "removed a receipt", null) ? Unlinked.LAST : Unlinked.REFUSED;
    }

    // ================================================================== cash-advance worksheet

    /** The worksheet types in menu order; value = the enum name. */
    public List<Choice> advanceTypes() {
        return choicesOf(AdvanceType.values(), AdvanceType::getLabel);
    }

    /** The dialog's title for a type name; "Advance" for an unknown one. */
    public String typeLabel(final String type) {
        final AdvanceType parsed = parse(AdvanceType.class, type);
        return (parsed == null) ? Text.get("feedback.expenseCommands.advance") : parsed.getLabel();
    }

    /** The question above the type's "who" field; null for a type without one. */
    public String partyLabel(final String type) {
        final AdvanceType parsed = parse(AdvanceType.class, type);
        if (parsed == null) {
            return null;
        }
        return switch (parsed) {
            case CASH -> Text.get("feedback.expenseCommands.partyLabel.CASH");
            case CREDIT -> Text.get("feedback.expenseCommands.partyLabel.CREDIT");
            case RETURNED -> Text.get("feedback.expenseCommands.partyLabel.RETURNED");
            default -> null;
        };
    }

    /** The help text the dialog shows for a type, worded for the trip's kind; empty for an unknown one. */
    public String typeHelp(final Trip trip, final String type) {
        final AdvanceType parsed = parse(AdvanceType.class, type);
        if (parsed == null) {
            return "";
        }
        return switch (parsed) {
            case CASH -> Text.forKind(trip == null ? null : trip.getKind(), "feedback.expenseCommands.typeHelp.CASH");
            case CREDIT -> Text.get("feedback.expenseCommands.typeHelp.CREDIT");
            case PARTICIPANT -> Text.get("feedback.expenseCommands.typeHelp.PARTICIPANT");
            case RETURNED -> Text.get("feedback.expenseCommands.typeHelp.RETURNED");
            case OTHER -> Text.get("feedback.expenseCommands.typeHelp.OTHER");
        };
    }

    /** The trip's participants for the picker, "Last, Preferred", sorted; value = the person id. */
    public List<Choice> participantChoices(final String tripId) {
        final List<Choice> choices = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return choices;
        }
        for (final Person.Id id : trip.getPeople()) {
            final Person person = (id == null) ? null : DAO.getInstance().getPerson(id, Cached.YES).orElse(null);
            if (person != null) {
                choices.add(choice(id.getValue(),
                        nameOr(person.getLast(), "") + ", " + nameOr(person.getPreferredName(), "")));
            }
        }
        choices.sort((a, b) -> a.getLabel().compareToIgnoreCase(b.getLabel()));
        return choices;
    }

    /** A fresh entry of this type: dollars, no date, the organization's name prefilled where it usually is. */
    public AdvanceForm newAdvanceForm(final String tripId, final String type) {
        final AdvanceForm form = new AdvanceForm();
        final AdvanceType parsed = parse(AdvanceType.class, type);
        form.setType((parsed == null) ? AdvanceType.OTHER.name() : parsed.name());
        final Trip trip = gate.knownTrip(tripId);
        if (trip != null && (parsed == AdvanceType.CASH || parsed == AdvanceType.RETURNED)) {
            form.setParty(orgName(trip));
        }
        return form;
    }

    /** The entry with this id as a form; a blank form when there is none or the caller may not view. */
    public AdvanceForm advanceFormFor(final String tripId, final String advanceId) {
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return new AdvanceForm();
        }
        final AdvanceEntry entry = reportOrDefault(trip, Cached.YES).advance(advanceId);
        return (entry == null) ? new AdvanceForm() : advanceForm(entry);
    }

    private AdvanceForm advanceForm(final AdvanceEntry entry) {
        final AdvanceForm form = new AdvanceForm();
        form.setId(entry.getId());
        form.setType(entry.getType().name());
        form.setDate(entry.getDate());
        form.setCurrency(entry.getCurrency());
        form.setAmount(dollars(entry.getAmountMinor()));
        form.setParty(entry.getParty());
        form.setPersonIds(new ArrayList<>(entry.getPersonIds()));
        form.setNote(entry.getNote());
        form.setTransactionLine(transactionLine(entry, RequestContext.currentLocale()));
        form.setTransactionId((entry.getTransaction() == null) ? null : entry.getTransaction().getTxId());
        return form;
    }

    /** Every worksheet entry as a form (the REST GET). */
    public List<AdvanceForm> advanceFormsFor(final String tripId) {
        final List<AdvanceForm> forms = new ArrayList<>();
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null) {
            return forms;
        }
        for (final AdvanceEntry entry : reportOrDefault(trip, Cached.YES).getAdvances()) {
            forms.add(advanceForm(entry));
        }
        return forms;
    }

    /**
     * Adds an entry (blank {@code form.id}) or edits one; refusals land on {@code form.problem}, a new entry's id
     * on {@code form.id}. When a finance admin ticks {@code recordTransaction} on a participant entry for ONE
     * person that has recorded none yet, a Payment transaction is recorded for them after the save (see
     * {@link #recordParticipantPayment}); the tick is ignored for everyone else. Editing an entry that recorded
     * one warns that the ledger is not updated.
     */
    public boolean saveAdvance(final String tripId, final AdvanceForm form) {
        final Consumer<String> refusal = (form == null) ? PageFeedback::refuse : form::setProblem;
        final Trip trip = gate.editableTrip(tripId, form, refusal, notAllowed());
        if (trip == null) {
            return false;
        }
        final AdvanceType type = parse(AdvanceType.class, form.getType());
        final String problem = advanceProblem(trip, type, form);
        if (problem != null) {
            return refuseInto(refusal, problem);
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final boolean adding = form.getId() == null || form.getId().isBlank();
        final AdvanceEntry existing = adding ? null : report.advance(form.getId());
        if (!adding && existing == null) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.advanceGone"));
        }
        if (adding && report.getAdvances().size() >= MAX_ADVANCES) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.tooManyAdvances", MAX_ADVANCES));
        }
        final String currency = currencyFor(report, form.isAddingCurrency(), form.getCurrency(), form.getNewCode(),
                form.getNewRate(), refusal);
        if (currency == null) {
            return false;
        }
        final AdvanceEntry entry = AdvanceEntry.builder().id(adding ? null : existing.getId()).type(type)
                .date(form.getDate()).currency(currency).amountMinor(cents(form.getAmount())).note(form.getNote())
                .fields(advanceFields(type, form))
                .personIds((type == AdvanceType.PARTICIPANT) ? distinct(form.getPersonIds()) : List.of())
                .transaction(adding ? null : existing.getTransaction()).build();
        putAt(report.getAdvances(), existing, entry);
        // Audit text stays English whatever the editor reads (docs/i18n.md).
        final String what = (adding ? "added" : "edited") + " the " + type.getLabel(Locale.ENGLISH) + " of "
                + money(Math.abs(ExpenseMath.advanceUsd(report, entry))) + " on the cash-advance worksheet";
        if (!persist(trip, report, refusal, what, Text.get("feedback.expenseCommands.advanceSaved"))) {
            return false;
        }
        if (entry.getTransaction() != null) {
            warnRecorded(entry);
        } else if (form.isRecordTransaction() && type == AdvanceType.PARTICIPANT && entry.getPersonIds().size() == 1
                && canRecordPayments(tripId)) {
            recordParticipantPayment(trip, report, entry);
        }
        form.setId(entry.getId());
        form.setCurrency(currency);
        form.setPersonIds(new ArrayList<>(entry.getPersonIds()));
        form.setNewCode(null);
        form.setNewRate(null);
        form.setRecordTransaction(false);
        form.setTransactionLine(transactionLine(entry, RequestContext.currentLocale()));
        form.setTransactionId((entry.getTransaction() == null) ? null : entry.getTransaction().getTxId());
        form.setProblem(null);
        return true;
    }

    /** The type's "who" answer under its key; nothing for a type that asks none. */
    private static Map<String, String> advanceFields(final AdvanceType type, final AdvanceForm form) {
        final Map<String, String> fields = new HashMap<>();
        if (type.partyKey() != null && Util.trimToNull(form.getParty()) != null) {
            fields.put(type.partyKey(), form.getParty().trim());
        }
        return fields;
    }

    private static String advanceProblem(final Trip trip, final AdvanceType type, final AdvanceForm form) {
        if (type == null) {
            return Text.get("feedback.expenseCommands.pickAdvanceType");
        }
        if (form.getAmount() == null) {
            return Text.get("feedback.expenseCommands.enterAmount");
        }
        final String amount = dollarsProblem("feedback.moneyForms.amountRange", form.getAmount());
        if (amount != null) {
            return amount;
        }
        if (cents(form.getAmount()) > MAX_AMOUNT_MINOR) {
            return Text.get("feedback.expenseCommands.amountTooLarge");
        }
        final String party = tooLong("feedback.moneyForms.answerTooLong", form.getParty(), MAX_DESCRIPTION);
        if (party != null) {
            return party;
        }
        if (type == AdvanceType.PARTICIPANT) {
            final List<String> ids = distinct(form.getPersonIds());
            if (ids.isEmpty()) {
                return Text.get("feedback.expenseCommands.pickParticipants");
            }
            for (final String id : ids) {
                if (!trip.getPeople().contains(Person.Id.from(id))) {
                    return Text.forKind(trip.getKind(), "feedback.expenseCommands.notOnTrip", personName(id));
                }
            }
        }
        return tooLong("feedback.moneyForms.reportNoteTooLong", form.getNote(), MAX_TEXT);
    }

    /**
     * Records the Payment transaction for a participant entry's one person: the USD figure at today's rate,
     * dated the entry's date (today when it has none), bound to the trip and audited like the Transactions
     * page does, then stamped on the entry with a second put so it is never recorded twice. The ledger write
     * comes AFTER the worksheet save on purpose: an entry always exists before money is recorded against it.
     */
    private void recordParticipantPayment(final Trip trip, final TripExpenseReport report, final AdvanceEntry entry) {
        final Person.Id personId = Person.Id.from(entry.getPersonIds().get(0));
        final long cents = ExpenseMath.advanceUsd(report, entry);
        final LocalDateTime when = (entry.getDate() == null) ? LocalDateTime.now() : entry.getDate().atStartOfDay();
        final Transaction tx = new Transaction(null, personId, null, Transaction.Type.Tx,
                Transaction.TransactionType.Payment, when, MoneyMath.toFloatDollars(cents), "Payment",
                PARTICIPANT_TX_NOTE);
        if (!txSource.get().saveTransaction(tx, trip.getId())) {
            warn(Text.get("feedback.expenseCommands.transactionNotRecorded"));
            return;
        }
        final BindingCommands bind = bindSource.get();
        bind.setBindings(bind.key(personId.getValue(), tx.getTxId()), BindingType.TRANSACTION, BindingType.TRIP,
                List.of(trip.getId()), true);
        final Person person = DAO.getInstance().getPerson(personId, Cached.YES).orElse(null);
        auditSource.get().transaction(person, tx, caller().auditActor());
        entry.setTransaction(AdvanceEntry.RecordedTransaction.builder().txId(tx.getTxId())
                .personId(personId.getValue()).amountCents(cents).recordedOn(LocalDateTime.now()).build());
        final String name = personName(personId.getValue());
        // The audit line names the person in English even when the fallback words stand for a missing name.
        if (!persist(trip, report, ExpenseCommands::stampFailed, "recorded a " + money(cents) + " payment for "
                + personName(personId.getValue(), Locale.ENGLISH), null)) {
            return;
        }
        info(Text.get("feedback.expenseCommands.participantPaymentRecorded", money(cents), name));
    }

    private static void stampFailed(final String reason) {
        warn(Text.get("feedback.expenseCommands.stampFailed", reason));
    }

    /** The edit/delete warning for an entry that recorded a transaction: the ledger is not updated from here. */
    private void warnRecorded(final AdvanceEntry entry) {
        final AdvanceEntry.RecordedTransaction tx = entry.getTransaction();
        final String amount = money(tx.getAmountCents());
        final String name = personName(tx.getPersonId());
        warn((tx.getRecordedOn() == null) ? Text.get("feedback.expenseCommands.txWarningEarlier", amount, name)
                : Text.get("feedback.expenseCommands.txWarning", amount, name,
                        Formats.date(tx.getRecordedOn(), RequestContext.currentLocale())));
    }

    /** Deletes a worksheet entry; one that recorded a transaction leaves it in the ledger and warns. */
    public boolean deleteAdvance(final String tripId, final String advanceId) {
        final Trip trip = gate.editableTrip(tripId, advanceId, PageFeedback::refuse, notAllowed());
        if (trip == null) {
            return false;
        }
        final TripExpenseReport report = reportOrDefault(trip, Cached.NO);
        final AdvanceEntry entry = report.advance(advanceId);
        if (entry == null) {
            return true;
        }
        report.getAdvances().remove(entry);
        // Audit text stays English whatever the editor reads (docs/i18n.md).
        final String what = "deleted the " + entry.getType().getLabel(Locale.ENGLISH) + " of "
                + money(Math.abs(ExpenseMath.advanceUsd(report, entry))) + " from the cash-advance worksheet";
        if (!persist(trip, report, PageFeedback::refuse, what, Text.get("feedback.expenseCommands.advanceDeleted"))) {
            return false;
        }
        if (entry.getTransaction() != null) {
            warnRecorded(entry);
        }
        return true;
    }

    // ================================================================== write plumbing

    /** Stamps a new report, saves it with one versioned put, audits, and growls {@code done} when non-null. */
    private boolean persist(final Trip trip, final TripExpenseReport report, final Consumer<String> refusal,
            final String what, final String done) {
        if (report.getVersion() == 0L) {
            report.setTripId(trip.getId());
            report.setOrgId(trip.getOrgId());
            report.setCreatedBy(caller().personId());
            report.setCreated(LocalDateTime.now());
        }
        try {
            if (!DAO.getInstance().saveTripExpenseReport(report)) {
                return refuseInto(refusal, Text.get("feedback.expenseCommands.notSaved"));
            }
        } catch (final ConditionalCheckFailedException ex) {
            return refuseInto(refusal, Text.get("feedback.shared.savedBySomeoneElse"));
        } catch (final IllegalArgumentException ex) {
            return refuseInto(refusal, Text.get("feedback.expenseCommands.tooLarge"));
        } catch (final IOException ex) {
            log.error("Unable to save the expense report of trip {}", trip.getId(), ex);
            return refuseInto(refusal, Text.get("feedback.expenseCommands.saveFailed"));
        }
        auditSource.get().expenseReport(trip.getId(), trip.getOrgId(),
                "Expense report of '" + trip.getTitle() + "': " + what, caller().auditActor());
        if (done != null) {
            info(done);
        }
        return true;
    }

    // ================================================================== names and text

    /** The caller's name as a report would print it ("Ken Paulsen"); null when nobody is signed in. */
    private String callerName() {
        final Person.Id id = caller().personId();
        if (id == null) {
            return null;
        }
        return PersonNames.displayOr(DAO.getInstance().getPerson(id, Cached.YES).orElse(null), null);
    }

    private static String orgName(final Trip trip) {
        final Organization org = trip.getOrganization();
        return (org == null) ? null : org.getName();
    }

    /** "23.00 EUR": hundredths of a foreign currency with its code. */
    static String foreign(final long amountMinor, final String code) {
        return String.format(Locale.US, "%,.2f %s",
                BigDecimal.valueOf(amountMinor).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY), code);
    }

    /** "1.2 MB", "340 KB". */
    static String size(final long bytes) {
        if (bytes >= 1_000_000L) {
            return BigDecimal.valueOf(bytes).movePointLeft(6).setScale(1, RoundingMode.HALF_UP).toPlainString()
                    + " MB";
        }
        return Math.max(1L, (bytes + 500L) / 1_000L) + " KB";
    }

    private static String notAllowed() {
        return Text.get("feedback.expenseCommands.notAllowed");
    }

    private static String notSettler() {
        return Text.get("feedback.expenseCommands.notSettler");
    }

    /** What stands where a name was never typed. */
    private static String noName(final Locale locale) {
        return Text.forLocale(locale, "feedback.expenseCommands.noName");
    }

    /** What stands for an expense with no description, in the request's language. */
    private static String unnamedExpense() {
        return unnamedExpense(RequestContext.currentLocale());
    }

    private static String unnamedExpense(final Locale locale) {
        return Text.forLocale(locale, "feedback.expenseCommands.unnamedExpense");
    }

    private static String various() {
        return various(RequestContext.currentLocale());
    }

    private static String various(final Locale locale) {
        return Text.forLocale(locale, "feedback.expenseCommands.various");
    }

    private static String nameOr(final String text, final String fallback) {
        return (text == null || text.isBlank()) ? fallback : text;
    }

    Caller caller() {
        return callerSource.get();
    }
}
