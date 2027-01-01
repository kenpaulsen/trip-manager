package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.action.ExpenseViews.BarPart;
import org.paulsens.trip.action.ExpenseViews.ExpensePage;
import org.paulsens.trip.action.ExpenseViews.PaymentRow;
import org.paulsens.trip.action.ExpenseViews.TotalRow;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ExpenseStatus;
import org.paulsens.trip.model.TripExpenseReport;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.pay.ExpenseMath;

import static org.paulsens.trip.action.MoneyForms.money;

/**
 * The expense report's totals: the trip cost worked down to the balance, as ONE chain of rows
 * (trip cost, less paid separately, claimed, less cash advanced, less payments, the balance), the bar that draws
 * how the cost was covered, and the balance's own headline. The page, the PDF and the treasurer's mail print
 * what this builds, so they agree.
 *
 * <p>The shape answers two confusions the first totals card caused (2026-12): a "Due to" line that never moved
 * once payments were recorded, above a separate "Settled $0.00"; and "Already reimbursed", an expense status,
 * reading like the payments. Here the payments are a row in the chain and there is one balance.
 */
final class ExpenseTotals {
    /** A true minus and a space: the operator on a row taken off the figure above it. */
    private static final String LESS = "\u2212 ";
    private static final String MORE = "+ ";

    private ExpenseTotals() {
    }

    /**
     * Fills the page's totals; its {@code orgName} and {@code paymentRows} must already be set. {@code kind} is
     * the trip's, which words the starting figure ("Conference cost" on the page and in the treasurer's mail, as
     * the PDF will say it); null reads a trip's words.
     */
    static void fill(final ExpensePage page, final TripExpenseReport report, final Locale locale,
            final TripKind kind) {
        final Parties parties = new Parties(nameOrNull(report.getSubmittedBy()), nameOrNull(page.getOrgName()));
        final long owed = -ExpenseMath.stillDue(report);
        final boolean settled = ExpenseMath.settled(report);
        page.setTotal(money(ExpenseMath.total(report)));
        page.setPaidSeparately(money(ExpenseMath.paidSeparately(report)));
        page.setClaimed(money(ExpenseMath.outOfPocket(report)));
        page.setSettled(settled);
        page.setBalance(money(Math.abs(owed)));
        page.setBalanceToSubmitter(owed > 0L);
        page.setBalanceLabel(balanceLabel(report, parties, locale));
        page.setBalanceHint(settled ? Text.forLocale(locale, "feedback.expenseCommands.settledNote") : null);
        page.setBalanceNote(balanceNote(report, locale));
        // One split for the rows and the bar, so the two cannot disagree.
        final ExpenseMath.Coverage cover = ExpenseMath.coverage(report);
        page.setTotalRows(rows(page, report, parties, cover, locale, kind));
        page.setBarParts(barParts(cover));
    }

    /** Who a balance may be owed to, each null when the report does not name them. */
    private record Parties(String submitter, String organization) {
    }

    private static String nameOrNull(final String name) {
        return (name == null || name.isBlank()) ? null : name;
    }

    /**
     * "Settled"; "Overpaid. Due back to CFPW"; else who the balance is due to, "Still due" once there are
     * payments. A zero balance that is NOT settled (a draft, a missing rate) reads "Due to {organization}".
     */
    private static String balanceLabel(final TripExpenseReport report, final Parties parties, final Locale locale) {
        if (ExpenseMath.settled(report)) {
            return ExpenseStatus.PAID.getLabel(locale);
        }
        if (ExpenseMath.overpaid(report)) {
            return named(locale, "feedback.expenseCommands.overpaidDueBackTo", parties.organization(),
                    "feedback.expenseCommands.overpaidDueBackToOrganization");
        }
        final boolean toSubmitter = ExpenseMath.stillDue(report) < 0L;
        final String name = toSubmitter ? parties.submitter() : parties.organization();
        final String key = report.getPayments().isEmpty() ? "feedback.expenseCommands.dueTo"
                : "feedback.expenseCommands.stillDueTo";
        return named(locale, key, name, key + (toSubmitter ? "Submitter" : "Organization"));
    }

    /** {@code key} with the name, or the whole sentence {@code unnamedKey} when there is no name to give. */
    private static String named(final Locale locale, final String key, final String name, final String unnamedKey) {
        return (name == null) ? Text.forLocale(locale, unnamedKey) : Text.forLocale(locale, key, name);
    }

    /** One sentence on how the balance got there; null when there is nothing to say (a balanced draft). */
    private static String balanceNote(final TripExpenseReport report, final Locale locale) {
        final int count = report.getPayments().size();
        final long owed = -ExpenseMath.stillDue(report);
        if (count > 0) {
            return Text.forLocale(locale, ExpenseMath.settled(report) ? "feedback.expenseCommands.balancePaidInAll"
                    : "feedback.expenseCommands.balancePaidSoFar", count,
                    money(Math.abs(ExpenseMath.paymentsTotal(report))));
        }
        if (ExpenseMath.settled(report)) {
            return Text.forLocale(locale, "feedback.expenseCommands.balanceNoPaymentNeeded");
        }
        if (owed == 0L) {
            return null;
        }
        return Text.forLocale(locale, (owed > 0L) ? "feedback.expenseCommands.balanceNoPaymentYet"
                : "feedback.expenseCommands.balanceUnspentAdvance");
    }

    /** The chain, top to bottom. A row carries a swatch only when the bar draws its part. */
    private static List<TotalRow> rows(final ExpensePage page, final TripExpenseReport report,
            final Parties parties, final ExpenseMath.Coverage cover, final Locale locale, final TripKind kind) {
        final boolean anySeparate = report.getLines().stream().anyMatch(line -> !line.isOutOfPocket());
        final long advanced = ExpenseMath.advanced(report);
        final long claimed = ExpenseMath.outOfPocket(report);
        final List<TotalRow> rows = new ArrayList<>();
        rows.add(row("Total", TotalRow.STYLE_HEAD, null,
                Text.forKindIn(locale, kind, "pdf.expenseReport.tripCost"), page.getTotal(),
                (anySeparate || report.getLines().isEmpty()) ? null
                        : Text.forLocale(locale, "feedback.expenseCommands.allClaimedHint")));
        if (anySeparate) {
            rows.add(row("PaidSeparately", TotalRow.STYLE_LESS, swatch(BarPart.SEPARATELY, cover.separately()),
                    Text.forLocale(locale, "labels.enum.ExpensePaidStatus.ORG"), less(cover.separately()),
                    Text.forLocale(locale, "feedback.expenseCommands.paidSeparatelyHint")));
            rows.add(row("Claimed", TotalRow.STYLE_SUB, null,
                    Text.forLocale(locale, "labels.enum.ExpensePaidStatus.NOTPAID"), page.getClaimed(), null));
        }
        rows.add(row("Advance", TotalRow.STYLE_LESS, swatch(BarPart.ADVANCE, cover.byAdvance()),
                Text.forLocale(locale, "pdf.expenseReport.cashAdvanced"), less(advanced), (advanced <= claimed) ? null
                        : Text.forLocale(locale, "feedback.expenseCommands.advanceUnspentHint",
                                money(advanced - claimed))));
        if (!report.getPayments().isEmpty()) {
            rows.add(paymentsRow(page, report, parties, cover, locale));
        }
        final String balanceSwatch = (cover.stillOwed() > 0L) ? BarPart.DUE
                : swatch(BarPart.BACK, cover.dueBack());
        final TotalRow balance = row("Balance", TotalRow.STYLE_FINAL, balanceSwatch, page.getBalanceLabel(),
                page.getBalance(), page.getBalanceHint());
        balance.setTone(page.isBalanceToSubmitter() ? TotalRow.TONE_NEG : TotalRow.TONE_POS);
        rows.add(balance);
        return rows;
    }

    /** The payments, taken off when they went to the submitter and added back when the submitter returned money. */
    private static TotalRow paymentsRow(final ExpensePage page, final TripExpenseReport report, final Parties parties,
            final ExpenseMath.Coverage cover, final Locale locale) {
        final long paid = ExpenseMath.paymentsTotal(report);
        final List<String> refs = page.getPaymentRows().stream().map(PaymentRow::getRef).toList();
        final String which = String.join(", ", refs);
        final String hint = ExpenseMath.overpaid(report)
                ? Text.forLocale(locale, "feedback.expenseCommands.paymentRefsOverpaid", refs.size(), which,
                        money(ExpenseMath.overpayment(report)))
                : Text.forLocale(locale, "feedback.expenseCommands.paymentRefs", refs.size(), which);
        final String label = (paid >= 0L)
                ? named(locale, "feedback.expenseCommands.paymentsMadeTo", parties.submitter(),
                        "feedback.expenseCommands.paymentsMadeToSubmitter")
                : named(locale, "feedback.expenseCommands.returnedTo", parties.organization(),
                        "feedback.expenseCommands.returnedToOrganization");
        return row("Payments", TotalRow.STYLE_LESS, swatch(BarPart.PAYMENTS, cover.byPayments()), label, less(paid),
                hint);
    }

    /** An amount taken off the figure above it; a negative one (a returned payment) is added back instead. */
    private static String less(final long cents) {
        return ((cents < 0L) ? MORE : LESS) + money(Math.abs(cents));
    }

    private static String swatch(final String key, final long cents) {
        return (cents > 0L) ? key : null;
    }

    private static TotalRow row(final String key, final String style, final String swatch, final String label,
            final String amount, final String hint) {
        final TotalRow row = new TotalRow();
        row.setKey(key);
        row.setStyle(style);
        row.setSwatch(swatch);
        row.setLabel(label);
        row.setAmount(amount);
        row.setHint(hint);
        return row;
    }

    /** The parts worth drawing, in order: the trip cost left to right, then what is due back. */
    private static List<BarPart> barParts(final ExpenseMath.Coverage cover) {
        final List<BarPart> parts = new ArrayList<>();
        addPart(parts, BarPart.SEPARATELY, cover.separately());
        addPart(parts, BarPart.ADVANCE, cover.byAdvance());
        addPart(parts, BarPart.PAYMENTS, cover.byPayments());
        addPart(parts, BarPart.DUE, cover.stillOwed());
        addPart(parts, BarPart.BACK, cover.dueBack());
        return parts;
    }

    private static void addPart(final List<BarPart> parts, final String key, final long cents) {
        if (cents > 0L) {
            final BarPart part = new BarPart();
            part.setKey(key);
            part.setCents(cents);
            parts.add(part);
        }
    }
}
