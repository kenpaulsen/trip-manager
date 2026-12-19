package org.paulsens.trip.pay;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Set;
import org.paulsens.trip.model.AdvanceEntry;
import org.paulsens.trip.model.BudgetLine;
import org.paulsens.trip.model.BudgetLodgingLine;
import org.paulsens.trip.model.CurrencyRate;
import org.paulsens.trip.model.ExpenseLine;
import org.paulsens.trip.model.ExpensePaidStatus;
import org.paulsens.trip.model.ExpensePayment;
import org.paulsens.trip.model.ExpenseStatus;
import org.paulsens.trip.model.ReservationOffer;
import org.paulsens.trip.model.TripBudget;
import org.paulsens.trip.model.TripExpenseReport;

/**
 * The arithmetic of a {@link TripExpenseReport}, pure and deterministic like {@link BudgetMath}: long cents,
 * every conversion HALF_UP to the cent. A rate is foreign units per dollar in millionths, so a foreign amount
 * in dollars is {@code amount × 1,000,000 / rate}. Dollar figures are derived on every read and never stored,
 * so a rate edited later re-prices every line in that currency. The formulas and the spreadsheet oracle they
 * reproduce are in {@code docs/expense-report.md}.
 */
public final class ExpenseMath {
    private ExpenseMath() {
    }

    /** {@code amountMinor} of a currency at {@code perUsdMicros} in US cents, HALF_UP; 0 without a usable rate. */
    public static long usdCents(final long amountMinor, final long perUsdMicros) {
        if (perUsdMicros <= 0L) {
            return 0L;
        }
        return BigDecimal.valueOf(amountMinor).multiply(BigDecimal.valueOf(CurrencyRate.MICROS))
                .divide(BigDecimal.valueOf(perUsdMicros), 0, RoundingMode.HALF_UP).longValueExact();
    }

    /** One line in US cents: a USD line as typed, a foreign line at the report's rate (0 when it has none). */
    public static long lineUsd(final TripExpenseReport report, final ExpenseLine line) {
        if (line.isUsd()) {
            return line.getAmountMinor();
        }
        final CurrencyRate rate = report.currency(line.getCurrency());
        return (rate == null) ? 0L : usdCents(line.getAmountMinor(), rate.getPerUsdMicros());
    }

    /** Whether a foreign line has no usable rate, so it counts $0 and the page warns. */
    public static boolean rateMissing(final TripExpenseReport report, final ExpenseLine line) {
        if (line.isUsd()) {
            return false;
        }
        final CurrencyRate rate = report.currency(line.getCurrency());
        return rate == null || rate.getPerUsdMicros() <= 0L;
    }

    /** Whether a foreign worksheet entry has no usable rate, so it counts $0 and the page warns. */
    public static boolean rateMissing(final TripExpenseReport report, final AdvanceEntry entry) {
        if (entry.isUsd()) {
            return false;
        }
        final CurrencyRate rate = report.currency(entry.getCurrency());
        return rate == null || rate.getPerUsdMicros() <= 0L;
    }

    /**
     * One worksheet entry in US cents, SIGNED by its type: money returned or transferred counts negative. A
     * foreign entry prices at the report's current rate like a line does, and counts 0 without one.
     */
    public static long advanceUsd(final TripExpenseReport report, final AdvanceEntry entry) {
        final long magnitude;
        if (entry.isUsd()) {
            magnitude = entry.getAmountMinor();
        } else {
            final CurrencyRate rate = report.currency(entry.getCurrency());
            magnitude = (rate == null) ? 0L : usdCents(entry.getAmountMinor(), rate.getPerUsdMicros());
        }
        return entry.getType().getSign() * magnitude;
    }

    /** The cash advanced: every worksheet entry added up, signed, in US cents (so it can be negative). */
    public static long advanced(final TripExpenseReport report) {
        long sum = 0L;
        for (final AdvanceEntry entry : report.getAdvances()) {
            sum += advanceUsd(report, entry);
        }
        return sum;
    }

    /** Everything spent, in US cents. */
    public static long total(final TripExpenseReport report) {
        long sum = 0L;
        for (final ExpenseLine line : report.getLines()) {
            sum += lineUsd(report, line);
        }
        return sum;
    }

    /** What the lines with this paid status spent, in US cents (e.g. what the organization paid directly). */
    public static long settledBy(final TripExpenseReport report, final ExpensePaidStatus status) {
        long sum = 0L;
        for (final ExpenseLine line : report.getLines()) {
            if (line.getPaidStatus() == status) {
                sum += lineUsd(report, line);
            }
        }
        return sum;
    }

    /**
     * What is claimed on the report ("Claimed"): every line that was not paid separately. The name is older
     * than the label: these are the lines the submitter is out of pocket for until the report settles them.
     */
    public static long outOfPocket(final TripExpenseReport report) {
        return settledBy(report, ExpensePaidStatus.NOT_PAID);
    }

    /**
     * What was paid outside the report ("Paid separately"): by the organization directly or already reimbursed.
     * The two stored statuses read as one, because nothing the report computes tells them apart.
     */
    public static long paidSeparately(final TripExpenseReport report) {
        return total(report) - outOfPocket(report);
    }

    /**
     * The cash advanced less what the submitter is out of pocket for: positive is owed back to the organization,
     * negative to the submitter. Lines settled outside the report count as spent but not here.
     */
    public static long due(final TripExpenseReport report) {
        return advanced(report) - outOfPocket(report);
    }

    /** Every recorded payment, signed: positive paid to the submitter, negative paid back to the organization. */
    public static long paymentsTotal(final TripExpenseReport report) {
        long sum = 0L;
        for (final ExpensePayment payment : report.getPayments()) {
            sum += payment.getAmountCents();
        }
        return sum;
    }

    /** What is left after the payments, signed like {@link #due}: 0 is settled. */
    public static long stillDue(final TripExpenseReport report) {
        return due(report) + paymentsTotal(report);
    }

    /** Whether any line or worksheet entry has no usable rate: it counts $0, so the balance cannot be trusted. */
    public static boolean anyRateMissing(final TripExpenseReport report) {
        for (final ExpenseLine line : report.getLines()) {
            if (rateMissing(report, line)) {
                return true;
            }
        }
        for (final AdvanceEntry entry : report.getAdvances()) {
            if (rateMissing(report, entry)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the report is settled: nothing is due either way, on a report someone has submitted or paid
     * against. A fresh draft also balances at zero and is not settled, and neither is a report with a missing
     * rate, whose zero may only be an unpriced line. The page's status chip and its totals both read this one
     * answer, so they cannot disagree.
     */
    public static boolean settled(final TripExpenseReport report) {
        return (report.getSubmittedOn() != null || !report.getPayments().isEmpty())
                && stillDue(report) == 0L && !anyRateMissing(report);
    }

    /**
     * Whether the submitter was paid more than they were owed: on balance money went TO them, and the
     * organization is the one owed. That covers a payment made when nothing was owed at all (the advance had
     * already covered everything), which is not "partly paid" either.
     */
    public static boolean overpaid(final TripExpenseReport report) {
        return paymentsTotal(report) > 0L && stillDue(report) > 0L;
    }

    /** How much of the payments was beyond what the submitter was owed; 0 unless {@link #overpaid}. */
    public static long overpayment(final TripExpenseReport report) {
        return overpaid(report) ? Math.min(paymentsTotal(report), stillDue(report)) : 0L;
    }

    /**
     * Where the report stands, from the MONEY and never from which expenses a payment ticked: Settled once
     * {@link #settled}; with payments and a balance left, Overpaid or Partly paid; before any payment,
     * Submitted once stamped, else Draft. (Until 2026-12 Paid meant "every expense is in a payment", which
     * left a report whose cash advance covered everything Submitted forever.)
     */
    public static ExpenseStatus status(final TripExpenseReport report) {
        if (settled(report)) {
            return ExpenseStatus.PAID;
        }
        if (report.getPayments().isEmpty()) {
            return (report.getSubmittedOn() == null) ? ExpenseStatus.DRAFT : ExpenseStatus.SUBMITTED;
        }
        return overpaid(report) ? ExpenseStatus.OVERPAID : ExpenseStatus.PARTLY_PAID;
    }

    /**
     * How the trip cost was covered, for the totals bar. The first four parts are never negative and always add
     * up to {@link #total}; {@code dueBack} is money that went out BEYOND the trip cost (an unspent advance, an
     * overpayment) and is owed back to the organization, so it is drawn apart and never counted in the cost.
     */
    public record Coverage(long separately, long byAdvance, long byPayments, long stillOwed, long dueBack) {
    }

    /**
     * {@link Coverage} of a report. The advance covers claimed expenses first, payments to the submitter the
     * rest; a worksheet that nets negative covers nothing, and money paid back by the submitter covers no cost.
     */
    public static Coverage coverage(final TripExpenseReport report) {
        final long claimed = outOfPocket(report);
        final long byAdvance = Math.clamp(advanced(report), 0L, Math.max(0L, claimed));
        final long byPayments = Math.clamp(paymentsTotal(report), 0L, Math.max(0L, claimed - byAdvance));
        return new Coverage(paidSeparately(report), byAdvance, byPayments,
                Math.max(0L, claimed - byAdvance - byPayments), Math.max(0L, stillDue(report)));
    }

    /** These lines in US cents (unknown ids count nothing): the payment dialog's suggested amount. */
    public static long linesUsd(final TripExpenseReport report, final Collection<String> lineIds) {
        long sum = 0L;
        for (final ExpenseLine line : report.getLines()) {
            if (lineIds != null && lineIds.contains(line.getId())) {
                sum += lineUsd(report, line);
            }
        }
        return sum;
    }

    /** What the lines matched to one budget line spent, in US cents. */
    public static long spentOn(final TripExpenseReport report, final String budgetLineId) {
        long sum = 0L;
        for (final ExpenseLine line : report.getLines()) {
            if (budgetLineId != null && budgetLineId.equals(line.getBudgetLineId())) {
                sum += lineUsd(report, line);
            }
        }
        return sum;
    }

    /**
     * What the lines matched to NO budget line spent: unmatched lines and lines whose budget line is gone (not
     * in {@code budgetLineIds}), so the budget table's spent column always adds up to the report's total.
     */
    public static long notInBudget(final TripExpenseReport report, final Set<String> budgetLineIds) {
        long sum = 0L;
        for (final ExpenseLine line : report.getLines()) {
            if (line.getBudgetLineId() == null || !budgetLineIds.contains(line.getBudgetLineId())) {
                sum += lineUsd(report, line);
            }
        }
        return sum;
    }

    /** The lines in one currency, summed in that currency's hundredths. */
    public static long currencyTotal(final TripExpenseReport report, final String code) {
        long sum = 0L;
        for (final ExpenseLine line : report.linesUsing(code)) {
            sum += line.getAmountMinor();
        }
        return sum;
    }

    /** The lines in one currency, summed in US cents line by line (so it matches the lines' own USD column). */
    public static long currencyUsd(final TripExpenseReport report, final String code) {
        long sum = 0L;
        for (final ExpenseLine line : report.linesUsing(code)) {
            sum += lineUsd(report, line);
        }
        return sum;
    }

    /** How many lines carry no receipt. */
    public static int linesWithoutReceipt(final TripExpenseReport report) {
        int count = 0;
        for (final ExpenseLine line : report.getLines()) {
            if (line.getReceiptIds().isEmpty()) {
                count++;
            }
        }
        return count;
    }

    /** Dollars per ONE unit of the currency (the inverse of the stored rate), to four places; null without a rate. */
    public static BigDecimal usdPerUnit(final long perUsdMicros) {
        if (perUsdMicros <= 0L) {
            return null;
        }
        return BigDecimal.valueOf(CurrencyRate.MICROS).divide(BigDecimal.valueOf(perUsdMicros), 4,
                RoundingMode.HALF_UP);
    }

    /** A typed rate ("0.83") in millionths, HALF_UP; 0 for null. */
    public static long micros(final BigDecimal rate) {
        if (rate == null) {
            return 0L;
        }
        return rate.movePointRight(6).setScale(0, RoundingMode.HALF_UP).longValue();
    }

    /** A stored rate as typed: 830_000 reads 0.83, trailing zeros dropped. */
    public static BigDecimal rate(final long perUsdMicros) {
        return BigDecimal.valueOf(perUsdMicros).movePointLeft(6).stripTrailingZeros();
    }

    /**
     * What the budget planned to PAY for a typed line, for the whole trip ({@link BudgetMath#payableCents}): a
     * split line's shared trip costs are left out, because the expenses that pay them are matched to the lines
     * that list them (the coach, the guide, the lodging).
     */
    public static long budgeted(final TripBudget budget, final BudgetLine line) {
        return BudgetMath.payableCents(budget, line);
    }

    /** What the budget planned for a lodging line: its hotel COST, never the price (0 when the option is gone). */
    public static long budgeted(final BudgetLodgingLine line, final ReservationOffer offer) {
        return BudgetMath.lodging(line, offer).hotelCost();
    }
}
