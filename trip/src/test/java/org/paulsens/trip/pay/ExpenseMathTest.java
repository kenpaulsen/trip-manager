package org.paulsens.trip.pay;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.paulsens.trip.model.AdvanceEntry;
import org.paulsens.trip.model.AdvanceType;
import org.paulsens.trip.model.BudgetLine;
import org.paulsens.trip.model.BudgetLineKind;
import org.paulsens.trip.model.BudgetLodgingLine;
import org.paulsens.trip.model.ExpenseLine;
import org.paulsens.trip.model.ExpensePaidStatus;
import org.paulsens.trip.model.ExpensePayment;
import org.paulsens.trip.model.ExpenseStatus;
import org.paulsens.trip.model.TripBudget;
import org.paulsens.trip.model.TripExpenseReport;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class ExpenseMathTest {

    @Test
    public void theSheetsForeignLinesConvertToTheCent() {
        final TripExpenseReport report = ExpenseOracle.report();
        assertEquals(ExpenseMath.lineUsd(report, report.line("candles")), 2_771L, "23 EUR at 0.83");
        assertEquals(ExpenseMath.lineUsd(report, report.line("gradnici")), 26_506L, "220 EUR at 0.83");
        assertEquals(ExpenseMath.lineUsd(report, report.line("van")), 48_193L, "800 BAM at 1.66");
        assertEquals(ExpenseMath.lineUsd(report, report.line("tips-bam")), 12_048L, "200 BAM at 1.66");
        final long tips = ExpenseMath.lineUsd(report, report.line("tips-eur"))
                + ExpenseMath.lineUsd(report, report.line("tips-bam"))
                + ExpenseMath.lineUsd(report, report.line("tips-usd"));
        assertEquals(tips, 18_867L, "The sheet's mixed tips row: $188.67");
        assertEquals(ExpenseMath.lineUsd(report, report.line("guide")), 144_000L, "USD as typed");
    }

    @Test
    public void theSheetsTotalAndDue() {
        final TripExpenseReport report = ExpenseOracle.report();
        assertEquals(ExpenseMath.total(report), ExpenseOracle.TOTAL);
        assertEquals(ExpenseMath.due(report), ExpenseOracle.DUE, "Negative: owed to the submitter");
        assertEquals(ExpenseMath.outOfPocket(report), ExpenseOracle.TOTAL, "Nothing was settled outside");
        assertEquals(ExpenseMath.paymentsTotal(report), 0L);
        assertEquals(ExpenseMath.stillDue(report), ExpenseOracle.DUE);
    }

    @Test
    public void linesSettledOutsideStaySpentButLeaveTheDue() {
        final TripExpenseReport report = ExpenseOracle.report();
        report.line("gradnici").setPaidStatus(ExpensePaidStatus.ORG);
        report.line("tips-bam").setPaidStatus(ExpensePaidStatus.REIMBURSED);
        assertEquals(ExpenseMath.total(report), ExpenseOracle.TOTAL, "Still spent");
        assertEquals(ExpenseMath.settledBy(report, ExpensePaidStatus.ORG), 26_506L);
        assertEquals(ExpenseMath.settledBy(report, ExpensePaidStatus.REIMBURSED), 12_048L);
        assertEquals(ExpenseMath.outOfPocket(report), 5_517_541L);
        assertEquals(ExpenseMath.due(report), -941_041L, "$45,765.00 - $55,175.41");
    }

    @Test
    public void paymentsSettleTheBalanceEitherWay() {
        final TripExpenseReport report = ExpenseOracle.report();
        report.line("gradnici").setPaidStatus(ExpensePaidStatus.ORG);
        report.line("tips-bam").setPaidStatus(ExpensePaidStatus.REIMBURSED);
        report.getPayments().add(ExpensePayment.builder().amountCents(900_000L).build());
        assertEquals(ExpenseMath.paymentsTotal(report), 900_000L);
        assertEquals(ExpenseMath.stillDue(report), -41_041L, "Still owed to the submitter");
        report.getPayments().add(ExpensePayment.builder().amountCents(41_041L).build());
        assertEquals(ExpenseMath.stillDue(report), 0L, "Settled");

        final TripExpenseReport surplus = TripExpenseReport.builder().advances(List.of(ExpenseOracle.advance(200_000L)))
                .lines(List.of(ExpenseLine.builder().id("a").amountMinor(150_000L).build())).build();
        assertEquals(ExpenseMath.due(surplus), 50_000L, "The submitter owes the organization");
        surplus.getPayments().add(ExpensePayment.builder().amountCents(-50_000L).build());
        assertEquals(ExpenseMath.stillDue(surplus), 0L, "A negative payment: the submitter paid it back");
    }

    @Test
    public void paidSeparatelyIsBothStoredStatusesAsOne() {
        final TripExpenseReport report = ExpenseOracle.report();
        assertEquals(ExpenseMath.paidSeparately(report), 0L);
        report.line("gradnici").setPaidStatus(ExpensePaidStatus.ORG);
        report.line("tips-bam").setPaidStatus(ExpensePaidStatus.REIMBURSED);
        assertEquals(ExpenseMath.paidSeparately(report), 38_554L, "$265.06 + $120.48");
        assertEquals(ExpenseMath.paidSeparately(report) + ExpenseMath.outOfPocket(report), ExpenseOracle.TOTAL);
    }

    /** A report of dollar lines: {@code separate} paid separately and {@code claimed} claimed, against one advance. */
    private static TripExpenseReport report(final long separate, final long claimed, final long advanced) {
        final TripExpenseReport report = TripExpenseReport.builder().lines(List.of(
                ExpenseLine.builder().id("hotel").amountMinor(separate).paidStatus(ExpensePaidStatus.ORG).build(),
                ExpenseLine.builder().id("coach").amountMinor(claimed).build())).build();
        if (advanced != 0L) {
            report.getAdvances().add((advanced > 0L) ? ExpenseOracle.advance(advanced)
                    : AdvanceEntry.builder().type(AdvanceType.RETURNED).amountMinor(-advanced).build());
        }
        report.setSubmittedOn(LocalDateTime.of(2026, 12, 1, 9, 0));
        return report;
    }

    private static void pay(final TripExpenseReport report, final long cents) {
        report.getPayments().add(ExpensePayment.builder().amountCents(cents).build());
    }

    /** The parts that make up the trip cost are never negative and always add up to it. */
    private static void assertCovers(final TripExpenseReport report, final long byAdvance, final long byPayments,
            final long stillOwed, final long dueBack) {
        final ExpenseMath.Coverage cover = ExpenseMath.coverage(report);
        assertEquals(cover.byAdvance(), byAdvance, "by the advance");
        assertEquals(cover.byPayments(), byPayments, "by payments");
        assertEquals(cover.stillOwed(), stillOwed, "still owed");
        assertEquals(cover.dueBack(), dueBack, "due back");
        assertEquals(cover.separately(), ExpenseMath.paidSeparately(report));
        assertTrue(cover.separately() >= 0L && byAdvance >= 0L && byPayments >= 0L && stillOwed >= 0L && dueBack >= 0L);
        assertEquals(cover.separately() + cover.byAdvance() + cover.byPayments() + cover.stillOwed(),
                ExpenseMath.total(report), "The solid parts are the trip cost");
    }

    @Test
    public void coverageSplitsTheTripCostByWhoCoveredIt() {
        final TripExpenseReport report = report(10_000L, 100_000L, 60_000L);
        assertCovers(report, 60_000L, 0L, 40_000L, 0L);
        pay(report, 25_000L);
        assertCovers(report, 60_000L, 25_000L, 15_000L, 0L);
        pay(report, 15_000L);
        assertCovers(report, 60_000L, 40_000L, 0L, 0L);
        pay(report, 5_000L);
        assertCovers(report, 60_000L, 40_000L, 0L, 5_000L);
        assertTrue(ExpenseMath.overpaid(report), "Paid $50.00 more than the $400.00 owed");
        assertEquals(ExpenseMath.overpayment(report), 5_000L);
    }

    @Test
    public void anUnspentAdvanceIsDueBackAndNeverPartOfTheCost() {
        final TripExpenseReport report = report(10_000L, 20_000L, 50_000L);
        assertCovers(report, 20_000L, 0L, 0L, 30_000L);
        assertFalse(ExpenseMath.overpaid(report), "Nothing was paid: the advance was simply not all spent");
        assertEquals(ExpenseMath.overpayment(report), 0L);
        pay(report, -10_000L);
        assertCovers(report, 20_000L, 0L, 0L, 20_000L);
        pay(report, -20_000L);
        assertCovers(report, 20_000L, 0L, 0L, 0L);
        assertTrue(ExpenseMath.settled(report));
    }

    @Test
    public void coverageHoldsInTheOddCorners() {
        assertCovers(TripExpenseReport.builder().build(), 0L, 0L, 0L, 0L);
        final TripExpenseReport negative = report(0L, 10_000L, -2_000L);
        assertCovers(negative, 0L, 0L, 10_000L, 0L);
        assertEquals(ExpenseMath.stillDue(negative), -12_000L, "The $20.00 handed back is owed on top of the claim");
        pay(negative, 12_000L);
        assertCovers(negative, 0L, 10_000L, 0L, 0L);
        assertTrue(ExpenseMath.settled(negative));
        final TripExpenseReport returned = report(0L, 10_000L, 5_000L);
        pay(returned, -1_000L);
        assertCovers(returned, 5_000L, 0L, 5_000L, 0L);
        assertEquals(ExpenseMath.stillDue(returned), -6_000L);
    }

    @Test
    public void statusFollowsTheMoney() {
        final TripExpenseReport exact = report(0L, 100_000L, 100_000L);
        assertEquals(ExpenseMath.status(exact), ExpenseStatus.PAID, "The advance covered it: settled with no payment");
        exact.setSubmittedOn(null);
        assertEquals(ExpenseMath.status(exact), ExpenseStatus.DRAFT, "A draft that balances is still a draft");
        assertEquals(ExpenseMath.status(TripExpenseReport.builder().build()), ExpenseStatus.DRAFT);

        final TripExpenseReport owed = report(0L, 100_000L, 60_000L);
        assertEquals(ExpenseMath.status(owed), ExpenseStatus.SUBMITTED);
        pay(owed, 10_000L);
        assertEquals(ExpenseMath.status(owed), ExpenseStatus.PARTLY_PAID);
        pay(owed, 30_000L);
        assertEquals(ExpenseMath.status(owed), ExpenseStatus.PAID);
        pay(owed, 1L);
        assertEquals(ExpenseMath.status(owed), ExpenseStatus.OVERPAID);

        final TripExpenseReport exactThenPaid = report(0L, 100_000L, 100_000L);
        pay(exactThenPaid, 2_500L);
        assertEquals(ExpenseMath.status(exactThenPaid), ExpenseStatus.OVERPAID, "Paid when nothing was owed");
        assertEquals(ExpenseMath.overpayment(exactThenPaid), 2_500L);
        final TripExpenseReport unspentThenPaid = report(0L, 20_000L, 50_000L);
        pay(unspentThenPaid, 2_500L);
        assertEquals(ExpenseMath.status(unspentThenPaid), ExpenseStatus.OVERPAID);
        assertEquals(ExpenseMath.overpayment(unspentThenPaid), 2_500L, "The payment, not the advance left over");
        assertEquals(ExpenseMath.stillDue(unspentThenPaid), 32_500L);

        final TripExpenseReport surplus = report(0L, 20_000L, 50_000L);
        pay(surplus, -10_000L);
        assertEquals(ExpenseMath.status(surplus), ExpenseStatus.PARTLY_PAID, "Part of the unspent advance is back");
        assertEquals(surplus.getStatus(), ExpenseStatus.PARTLY_PAID, "The model answers with the same rule");
    }

    @Test
    public void aMissingRateIsNeverSettled() {
        final TripExpenseReport report = TripExpenseReport.builder().lines(List.of(
                ExpenseLine.builder().id("van").currency("BAM").amountMinor(80_000L).build())).build();
        report.setSubmittedOn(LocalDateTime.of(2026, 12, 1, 9, 0));
        assertTrue(ExpenseMath.anyRateMissing(report));
        assertEquals(ExpenseMath.stillDue(report), 0L, "The unpriced line counts $0.00");
        assertFalse(ExpenseMath.settled(report), "A zero that is only a missing rate settles nothing");
        assertEquals(ExpenseMath.status(report), ExpenseStatus.SUBMITTED);
        assertFalse(ExpenseMath.anyRateMissing(ExpenseOracle.report()));
    }

    @Test
    public void theWorksheetAddsUpSignedAtTheReportsRates() {
        final TripExpenseReport report = ExpenseOracle.report();
        assertEquals(ExpenseMath.advanced(report), 4_576_500L, "the sheet's one cash advance");
        report.getAdvances().add(AdvanceEntry.builder().type(AdvanceType.CREDIT).amountMinor(20_000L).build());
        report.getAdvances().add(AdvanceEntry.builder().type(AdvanceType.PARTICIPANT).currency("EUR")
                .amountMinor(8_300L).build());
        report.getAdvances().add(AdvanceEntry.builder().type(AdvanceType.RETURNED).amountMinor(30_000L).build());
        assertEquals(ExpenseMath.advanceUsd(report, report.getAdvances().get(2)), 10_000L, "83 EUR at 0.83");
        assertEquals(ExpenseMath.advanceUsd(report, report.getAdvances().get(3)), -30_000L, "returned: negative");
        assertEquals(ExpenseMath.advanced(report), 4_576_500L, "200 + 100 - 300 nets to nothing");
        assertEquals(ExpenseMath.due(report), -979_595L, "so the due is the sheet's");
        final AdvanceEntry noRate = AdvanceEntry.builder().type(AdvanceType.CASH).currency("GBP").amountMinor(100L)
                .build();
        report.getAdvances().add(noRate);
        assertTrue(ExpenseMath.rateMissing(report, noRate));
        assertFalse(ExpenseMath.rateMissing(report, report.getAdvances().get(0)));
        assertEquals(ExpenseMath.advanceUsd(report, noRate), 0L, "no rate counts nothing");
        final TripExpenseReport returnedOnly = TripExpenseReport.builder().advances(List.of(AdvanceEntry.builder()
                .type(AdvanceType.RETURNED).amountMinor(50_000L).build())).build();
        assertEquals(ExpenseMath.advanced(returnedOnly), -50_000L, "the worksheet can net negative");
        assertEquals(ExpenseMath.due(returnedOnly), -50_000L);
    }

    @Test
    public void theTickedLinesAddUpInDollars() {
        final TripExpenseReport report = ExpenseOracle.report();
        assertEquals(ExpenseMath.linesUsd(report, List.of("candles", "guide", "nope")), 2_771L + 144_000L);
        assertEquals(ExpenseMath.linesUsd(report, List.of()), 0L);
        assertEquals(ExpenseMath.linesUsd(report, null), 0L);
    }

    @Test
    public void conversionRoundsHalfUpAndNeedsARate() {
        assertEquals(ExpenseMath.usdCents(1L, 2_000_000L), 1L, "0.5 cent rounds up");
        assertEquals(ExpenseMath.usdCents(1L, 3_000_000L), 0L, "0.33 cent rounds down");
        assertEquals(ExpenseMath.usdCents(100L, 0L), 0L);
        final TripExpenseReport report = ExpenseOracle.report();
        final ExpenseLine yen = ExpenseLine.builder().currency("JPY").amountMinor(10_000L).build();
        report.getLines().add(yen);
        assertTrue(ExpenseMath.rateMissing(report, yen));
        assertEquals(ExpenseMath.lineUsd(report, yen), 0L);
        assertEquals(ExpenseMath.total(report), ExpenseOracle.TOTAL, "An unpriced line counts nothing");
        assertFalse(ExpenseMath.rateMissing(report, report.line("guide")));
        assertFalse(ExpenseMath.rateMissing(report, report.line("van")));
        report.currency("BAM").setPerUsdMicros(0L);
        assertTrue(ExpenseMath.rateMissing(report, report.line("van")), "A zero rate is no rate");
    }

    @Test
    public void aFineTunedRateRepricesItsLines() {
        final TripExpenseReport report = ExpenseOracle.report();
        report.currency("EUR").setPerUsdMicros(850_000L);
        assertEquals(ExpenseMath.lineUsd(report, report.line("gradnici")), 25_882L, "220 / 0.85");
    }

    @Test
    public void perCurrencySubtotals() {
        final TripExpenseReport report = ExpenseOracle.report();
        assertEquals(ExpenseMath.currencyTotal(report, "EUR"), 4_000L + 2_300L + 22_000L);
        assertEquals(ExpenseMath.currencyUsd(report, "EUR"), 4_819L + 2_771L + 26_506L);
        assertEquals(ExpenseMath.currencyTotal(report, "BAM"), 100_000L);
        assertEquals(ExpenseMath.currencyUsd(report, "BAM"), 12_048L + 48_193L);
        assertEquals(ExpenseMath.currencyTotal(report, "GBP"), 0L);
    }

    @Test
    public void spentAgainstBudgetLinesAddsUpToTheTotal() {
        final TripExpenseReport report = ExpenseOracle.report();
        report.line("guide").setBudgetLineId("b-guide");
        report.line("tips-eur").setBudgetLineId("b-tips");
        report.line("tips-usd").setBudgetLineId("b-tips");
        report.line("left").setBudgetLineId("b-gone");
        assertEquals(ExpenseMath.spentOn(report, "b-guide"), 144_000L);
        assertEquals(ExpenseMath.spentOn(report, "b-tips"), 4_819L + 2_000L);
        assertEquals(ExpenseMath.spentOn(report, null), 0L);
        final Set<String> known = Set.of("b-guide", "b-tips");
        final long notInBudget = ExpenseMath.notInBudget(report, known);
        assertEquals(notInBudget + 144_000L + 6_819L, ExpenseOracle.TOTAL,
                "A line whose budget line is gone counts as not in budget, so the column still adds up");
    }

    @Test
    public void ratesReadBothWays() {
        assertEquals(ExpenseMath.micros(new BigDecimal("0.83")), 830_000L);
        assertEquals(ExpenseMath.micros(new BigDecimal("1.6600004")), 1_660_000L);
        assertEquals(ExpenseMath.micros(null), 0L);
        assertEquals(ExpenseMath.rate(830_000L).toPlainString(), "0.83");
        assertEquals(ExpenseMath.rate(117_000_000L).toPlainString(), "117");
        assertEquals(ExpenseMath.usdPerUnit(830_000L).toPlainString(), "1.2048");
        assertEquals(ExpenseMath.usdPerUnit(1_660_000L).toPlainString(), "0.6024");
        assertNull(ExpenseMath.usdPerUnit(0L));
    }

    @Test
    public void receiptsMissingCountsLinesWithoutOne() {
        final TripExpenseReport report = ExpenseOracle.report();
        assertEquals(ExpenseMath.linesWithoutReceipt(report), report.getLines().size());
        report.line("guide").getReceiptIds().add("r1");
        assertEquals(ExpenseMath.linesWithoutReceipt(report), report.getLines().size() - 1);
    }

    @Test
    public void budgetedAmountsAreWholeTripCosts() {
        final BudgetLine guide = BudgetLine.builder().amountCents(144_000L).build();
        final BudgetLine badge = BudgetLine.builder().kind(BudgetLineKind.INDIVIDUAL).amountCents(1_000L).build();
        final TripBudget budget = TripBudget.builder().people(46).tripNights(10).lines(List.of(guide, badge)).build();
        assertEquals(ExpenseMath.budgeted(budget, guide), 144_000L);
        assertEquals(ExpenseMath.budgeted(budget, badge), 46_000L, "Per person x people");
        assertEquals(ExpenseMath.budgeted((BudgetLodgingLine) null, null), 0L, "A gone option budgets nothing");
    }
}
