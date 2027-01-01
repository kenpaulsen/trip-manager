package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.action.ExpenseViews.BarPart;
import org.paulsens.trip.action.ExpenseViews.ExpensePage;
import org.paulsens.trip.action.ExpenseViews.PaymentRow;
import org.paulsens.trip.action.ExpenseViews.TotalRow;
import org.paulsens.trip.model.AdvanceEntry;
import org.paulsens.trip.model.AdvanceType;
import org.paulsens.trip.model.ExpenseLine;
import org.paulsens.trip.model.ExpensePaidStatus;
import org.paulsens.trip.model.ExpensePayment;
import org.paulsens.trip.model.TripExpenseReport;
import org.paulsens.trip.model.TripKind;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The totals as the page, the PDF and the treasurer's mail print them: one chain from the trip cost down to
 * the balance, its bar, and the balance's headline, in every state the money can be in.
 */
public class ExpenseTotalsTest {
    private static final String LESS = "− ";

    /** $100.00 paid separately and {@code claimed} claimed, against one cash advance; submitted. */
    private static TripExpenseReport report(final long claimed, final long advanced) {
        final List<ExpenseLine> lines = new ArrayList<>();
        lines.add(ExpenseLine.builder().id("hotel").amountMinor(10_000L).paidStatus(ExpensePaidStatus.ORG).build());
        lines.add(ExpenseLine.builder().id("coach").amountMinor(claimed).build());
        final TripExpenseReport report = TripExpenseReport.builder().lines(lines).submittedBy("Dana Reyes").build();
        report.getAdvances().add(AdvanceEntry.builder().type(AdvanceType.CASH).amountMinor(advanced).build());
        report.setSubmittedOn(LocalDateTime.of(2026, 12, 1, 9, 0));
        return report;
    }

    private static void pay(final TripExpenseReport report, final long cents) {
        report.getPayments().add(ExpensePayment.builder().amountCents(cents).build());
    }

    /** The page as {@code ExpenseCommands} hands it over: the organization named and the payments numbered. */
    private static ExpensePage totals(final TripExpenseReport report, final String orgName, final Locale locale) {
        return totals(report, orgName, locale, null);
    }

    private static ExpensePage totals(final TripExpenseReport report, final String orgName, final Locale locale,
            final TripKind kind) {
        final ExpensePage page = new ExpensePage();
        page.setOrgName(orgName);
        for (int i = 0; i < report.getPayments().size(); i++) {
            final PaymentRow row = new PaymentRow();
            row.setRef(ExpenseCommands.paymentRef(i));
            page.getPaymentRows().add(row);
        }
        ExpenseTotals.fill(page, report, locale, kind);
        return page;
    }

    private static ExpensePage totals(final TripExpenseReport report) {
        return totals(report, "Harbor Travel Club", Locale.ENGLISH);
    }

    private static List<String> keys(final ExpensePage page) {
        return page.getTotalRows().stream().map(TotalRow::getKey).toList();
    }

    private static TotalRow row(final ExpensePage page, final String key) {
        return page.getTotalRows().stream().filter(r -> key.equals(r.getKey())).findFirst().orElseThrow();
    }

    private static List<String> bar(final ExpensePage page) {
        return page.getBarParts().stream().map(part -> part.getKey() + "=" + part.getCents()).toList();
    }

    /** The starting figure is the one row that names the trip, on the page and in the treasurer's mail. */
    @Test
    public void aConferencesChainStartsFromTheConferenceCost() {
        final TripExpenseReport report = report(100_000L, 60_000L);
        assertEquals(row(totals(report), "Total").getLabel(), "Trip cost");
        assertEquals(row(totals(report, "Harbor Travel Club", Locale.ENGLISH, TripKind.CONFERENCE), "Total")
                .getLabel(), "Conference cost");
        assertEquals(row(totals(report, "Harbor Travel Club", Locale.forLanguageTag("es"), TripKind.CONFERENCE),
                "Total").getLabel(), "Costo de la conferencia");
    }

    @Test
    public void theChainRunsFromTheTripCostToWhatIsStillDue() {
        final TripExpenseReport report = report(100_000L, 60_000L);
        pay(report, 25_000L);
        final ExpensePage page = totals(report);
        assertEquals(keys(page), List.of("Total", "PaidSeparately", "Claimed", "Advance", "Payments", "Balance"));
        assertEquals(row(page, "Total").getAmount(), "$1,100.00");
        assertEquals(row(page, "Total").getLabel(), "Trip cost");
        assertNull(row(page, "Total").getHint());
        assertEquals(row(page, "PaidSeparately").getAmount(), LESS + "$100.00");
        assertEquals(row(page, "PaidSeparately").getHint(), "By the organization directly, or already reimbursed");
        assertEquals(row(page, "Claimed").getAmount(), "$1,000.00");
        assertEquals(row(page, "Claimed").getStyle(), "sub");
        assertEquals(row(page, "Advance").getAmount(), LESS + "$600.00");
        assertNull(row(page, "Advance").getHint());
        assertEquals(row(page, "Payments").getLabel(), "Payments made to Dana Reyes");
        assertEquals(row(page, "Payments").getAmount(), LESS + "$250.00");
        assertEquals(row(page, "Payments").getHint(), "Payment P1");
        final TotalRow balance = row(page, "Balance");
        assertEquals(balance.getLabel(), "Still due to Dana Reyes");
        assertEquals(balance.getAmount(), "$150.00");
        assertEquals(balance.getStyle(), "final");
        assertEquals(balance.getTone(), "neg");
        assertNull(balance.getHint());
        assertEquals(page.getBalanceNote(), "1 payment recorded, $250.00 so far.");
        assertTrue(page.isBalanceToSubmitter());
        assertFalse(page.isSettled());
        assertEquals(bar(page), List.of("sep=10000", "adv=60000", "pay=25000", "due=15000"));
        assertEquals(page.getTotalRows().stream().map(TotalRow::getSwatch).toList(),
                Arrays.asList(null, "sep", null, "adv", "pay", "due"), "Each bar part has its legend row");
    }

    @Test
    public void aZeroBalanceReadsSettledWithItsNote() {
        final TripExpenseReport report = report(100_000L, 60_000L);
        pay(report, 25_000L);
        pay(report, 15_000L);
        final ExpensePage page = totals(report);
        assertTrue(page.isSettled());
        assertEquals(page.getBalanceLabel(), "Settled");
        assertEquals(page.getBalance(), "$0.00");
        assertEquals(page.getBalanceHint(), "No payments outstanding");
        assertEquals(row(page, "Balance").getHint(), "No payments outstanding");
        assertEquals(row(page, "Balance").getTone(), "pos");
        assertNull(row(page, "Balance").getSwatch());
        assertEquals(row(page, "Payments").getHint(), "Payments P1, P2");
        assertEquals(page.getBalanceNote(), "2 payments recorded, $400.00 in all.");
        assertEquals(bar(page), List.of("sep=10000", "adv=60000", "pay=40000"));
    }

    @Test
    public void anAdvanceThatCoveredEverythingSettlesWithNoPayment() {
        final TripExpenseReport report = report(100_000L, 100_000L);
        report.getLines().remove(0);
        final ExpensePage page = totals(report);
        assertEquals(keys(page), List.of("Total", "Advance", "Balance"), "Nothing paid separately: no split");
        assertEquals(row(page, "Total").getHint(), "Every expense is claimed on this report");
        assertTrue(page.isSettled());
        assertEquals(page.getBalanceLabel(), "Settled");
        assertEquals(page.getBalanceNote(), "No payment was needed.");
        assertEquals(bar(page), List.of("adv=100000"));

        report.setSubmittedOn(null);
        final ExpensePage draft = totals(report);
        assertFalse(draft.isSettled(), "A draft that balances is not settled");
        assertEquals(draft.getBalanceLabel(), "Due to Harbor Travel Club");
        assertNull(draft.getBalanceHint());
        assertNull(draft.getBalanceNote());
        assertTrue(totals(TripExpenseReport.builder().build()).getBarParts().isEmpty(), "Nothing to draw");
    }

    @Test
    public void anOverpaymentIsDueBackAndDrawnApart() {
        final TripExpenseReport report = report(100_000L, 60_000L);
        pay(report, 45_000L);
        final ExpensePage page = totals(report);
        assertEquals(page.getBalanceLabel(), "Overpaid. Due back to Harbor Travel Club");
        assertEquals(page.getBalance(), "$50.00");
        assertFalse(page.isBalanceToSubmitter());
        assertEquals(row(page, "Payments").getHint(), "Payment P1. $50.00 more than was owed.");
        assertEquals(row(page, "Balance").getSwatch(), "back");
        assertEquals(bar(page), List.of("sep=10000", "adv=60000", "pay=40000", "back=5000"));
        assertEquals(totals(report, null, Locale.ENGLISH).getBalanceLabel(), "Overpaid. Due back to the organization");
    }

    @Test
    public void anUnspentAdvanceComesBack() {
        final TripExpenseReport report = report(20_000L, 50_000L);
        final ExpensePage unspent = totals(report);
        assertEquals(unspent.getBalanceLabel(), "Due to Harbor Travel Club");
        assertEquals(unspent.getBalanceNote(), "Unspent cash advance. Nothing returned yet.");
        assertEquals(row(unspent, "Advance").getHint(), "$300.00 of it was not spent");
        assertEquals(bar(unspent), List.of("sep=10000", "adv=20000", "back=30000"));
        pay(report, -10_000L);
        final ExpensePage page = totals(report);
        assertEquals(page.getBalanceLabel(), "Still due to Harbor Travel Club");
        assertEquals(row(page, "Payments").getLabel(), "Returned to Harbor Travel Club");
        assertEquals(row(page, "Payments").getAmount(), "+ $100.00");
        assertNull(row(page, "Payments").getSwatch(), "Money handed back covered none of the trip cost");
        assertEquals(page.getBalanceNote(), "1 payment recorded, $100.00 so far.");
        assertEquals(bar(page), List.of("sep=10000", "adv=20000", "back=20000"));
    }

    @Test
    public void unnamedPartiesGetTheirOwnSentences() {
        final TripExpenseReport owed = report(100_000L, 60_000L);
        owed.setSubmittedBy(" ");
        assertEquals(totals(owed, null, Locale.ENGLISH).getBalanceLabel(), "Due to the submitter");
        pay(owed, 10_000L);
        final ExpensePage paid = totals(owed, null, Locale.ENGLISH);
        assertEquals(paid.getBalanceLabel(), "Still due to the submitter");
        assertEquals(row(paid, "Payments").getLabel(), "Payments made to the submitter");
        final TripExpenseReport surplus = report(20_000L, 50_000L);
        assertEquals(totals(surplus, " ", Locale.ENGLISH).getBalanceLabel(), "Due to the organization");
        pay(surplus, -10_000L);
        final ExpensePage back = totals(surplus, null, Locale.ENGLISH);
        assertEquals(back.getBalanceLabel(), "Still due to the organization");
        assertEquals(row(back, "Payments").getLabel(), "Returned to the organization");
    }

    @Test
    public void theReaderGetsTheirOwnLanguage() {
        final TripExpenseReport report = report(100_000L, 60_000L);
        pay(report, 25_000L);
        pay(report, 15_000L);
        final ExpensePage es = totals(report, "Harbor Travel Club", Locale.forLanguageTag("es"));
        assertEquals(es.getBalanceLabel(), "Saldado");
        assertEquals(es.getBalanceNote(), "2 pagos registrados, $400.00 en total.");
        assertEquals(row(es, "Total").getLabel(), "Costo del viaje");
        assertEquals(row(es, "PaidSeparately").getLabel(), "Pagado aparte");
        assertEquals(row(es, "Payments").getHint(), "Pagos P1, P2");
        final ExpensePage hr = totals(report, "Harbor Travel Club", Locale.forLanguageTag("hr"));
        assertEquals(hr.getBalanceLabel(), "Podmireno");
        assertEquals(hr.getBalanceNote(), "2 upisane uplate, ukupno $400.00.");
        assertEquals(row(hr, "Claimed").getLabel(), "Zatraženo");
    }

    /** A bar part is its key and its cents, nothing derived: the page turns the cents into widths. */
    @Test
    public void aBarPartCarriesItsKeyAndCents() {
        final BarPart part = totals(report(100_000L, 60_000L)).getBarParts().get(1);
        assertEquals(part.getKey(), "adv");
        assertEquals(part.getCents(), 60_000L);
    }
}
