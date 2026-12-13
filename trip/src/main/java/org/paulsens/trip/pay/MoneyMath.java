package org.paulsens.trip.pay;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The payment flow's money arithmetic: ALL computation in long cents; {@code Transaction.amount}'s Float is
 * produced exactly once at the boundary ({@link #toFloatDollars} -- exact below ~$167k, inherited debt).
 *
 * <p>The fee model (user-locked 2026-08-17): entered amounts are always the amounts CREDITED. When the payer
 * covers fees, the trip-portion fee is added ON TOP by grossing up the credit portion --
 * {@code charged = ceil((credits + fixed) / (1 - rate))} -- so the organization nets exactly the credits and
 * the fee is exact by construction. A donation's fee share ({@code rate x donation}, informational) is NEVER
 * added to the charge and never deducted from the donation credit: the organization absorbs it. A
 * donation-only payment charges exactly the donation.
 *
 * <p>Worked example (flat 5%, no fixed fee): credits 3 x $475 = $1,425 &rarr; charged portion
 * $1,425/0.95 = $1,500, fee $75; donation $1,000 &rarr; informational fee $50, absorbed; total charged
 * $2,500. The processor takes $125; the org nets $2,375.
 */
public final class MoneyMath {
    private static final int BPS_SCALE = 10_000;
    /** A rate of 100% (in basis points): the gross-up divides by what is left, so every rate must stay below it. */
    public static final int MAX_RATE_BPS = BPS_SCALE;

    private MoneyMath() {
    }

    /** Dollars (user input, max 2 decimals, non-negative) to cents. Throws on anything else. */
    public static long toCents(final BigDecimal dollars) {
        if (dollars == null) {
            return 0L;
        }
        if (dollars.signum() < 0) {
            throw new IllegalArgumentException("Amounts cannot be negative: " + dollars);
        }
        if (dollars.scale() > 2 && dollars.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("Amounts cannot be finer than cents: " + dollars);
        }
        return dollars.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
    }

    /** The one Float conversion, for the Transaction boundary. */
    public static float toFloatDollars(final long cents) {
        return cents / 100f;
    }

    /**
     * Cents formatted as {@code $1,234.56} for descriptions and email tokens; a negative amount leads with its
     * sign ({@code -$0.50}, {@code -$25.00}). The sign is taken off first and the whole value formatted
     * unsigned: dividing a negative by 100 put the sign after the "$" and lost it altogether under a dollar.
     */
    public static String formatCents(final long cents) {
        final long unsigned = Math.abs(cents);
        return (cents < 0 ? "-" : "") + String.format("$%,d.%02d", unsigned / 100, unsigned % 100);
    }

    /** A CHANGE in cents, always signed: {@code +$12.00}, {@code -$10.00}, and {@code +$0.00} for none. */
    public static String formatSigned(final long cents) {
        return (cents < 0 ? "" : "+") + formatCents(cents);
    }

    /**
     * The fee added ON TOP when the payer covers fees: gross-up of the credit portion.
     * {@code chargedPortion = ceil((credits + fixedCents) / (1 - rateBps/10000))}; the fee is the exact
     * difference, so the ledger reconciles to the charge to the penny. Zero when there are no credits.
     */
    public static long creditFeeCents(final long creditCents, final int rateBps, final int fixedCents) {
        if (creditCents <= 0) {
            return 0L;
        }
        final long numerator = Math.addExact(creditCents, fixedCents) * BPS_SCALE;
        final long denominator = BPS_SCALE - rateBps;
        if (denominator <= 0) {
            throw new IllegalArgumentException("Fee rate must be below 100%: " + rateBps + " bps");
        }
        final long charged = Math.ceilDiv(numerator, denominator);
        return charged - creditCents;
    }

    /**
     * A fee clamped to a method's per-payment cap (Stripe's bank debit: 0.8%, at most $5.00); a cap of 0 is none.
     * At the cap the processor takes the cap from {@code credits + cap}, so the organization still nets the credits
     * exactly. The donation's informational share is clamped on its own (the processor caps the fee on the WHOLE
     * payment; the split between the two shares is a display convention).
     */
    public static long cappedFeeCents(final long feeCents, final int capCents) {
        return (capCents > 0 && feeCents > capCents) ? capCents : feeCents;
    }

    /**
     * What the processor itself takes from a charge of {@code grossCents} at a method's price: the rate (half up), the
     * fixed part, then the cap. The capture's Link check compares it with the fee the processor reports
     * ({@code PaymentCommands.wrongMethodReason}).
     */
    public static long processorFeeCents(final long grossCents, final int rateBps, final int fixedCents,
            final int capCents) {
        return cappedFeeCents(donationFeeCents(grossCents, rateBps) + fixedCents, capCents);
    }

    /**
     * The donation's INFORMATIONAL fee share ({@code rate x donation}, half-up): shown to the payer and
     * noted in descriptions, never added to the charge, never deducted from the credit -- the organization
     * absorbs it. No fixed-fee share: the fixed fee rides the credit portion (or is absorbed outright on a
     * donation-only payment).
     */
    public static long donationFeeCents(final long donationCents, final int rateBps) {
        if (donationCents <= 0) {
            return 0L;
        }
        return BigDecimal.valueOf(donationCents).multiply(BigDecimal.valueOf(rateBps))
                .divide(BigDecimal.valueOf(BPS_SCALE), 0, RoundingMode.HALF_UP).longValueExact();
    }

    /** Total to charge: credits + (payer-pays ? creditFee : 0) + donation. */
    public static long totalChargedCents(final long creditCents, final long creditFeeCents,
            final long donationCents, final boolean payerPaysFee) {
        return creditCents + (payerPaysFee ? creditFeeCents : 0L) + donationCents;
    }

    /**
     * Deterministic even split (documented for any future per-person materialization; the live SHARED rows
     * divide at read time instead): base share everywhere, the remainder cents to the FIRST {@code r}
     * positions of the caller's (already deterministically ordered) member list.
     */
    public static long[] splitEvenly(final long totalCents, final int ways) {
        if (ways <= 0) {
            throw new IllegalArgumentException("Cannot split across " + ways + " people");
        }
        final long base = totalCents / ways;
        final long remainder = totalCents % ways;
        final long[] shares = new long[ways];
        for (int i = 0; i < ways; i++) {
            shares[i] = base + (i < remainder ? 1 : 0);
        }
        return shares;
    }

    /**
     * Splits {@code totalCents} across parts in proportion to {@code weights}, to the cent, by the largest-remainder
     * method: each part takes the floor of its exact share, and the cents left over go one each to the largest
     * fractional remainders, a tie going to the EARLIER position. The parts always sum to the total exactly -- a
     * payment's one processor fee or one refund spread over the trips it paid for must never lose or add a penny
     * (owner's requirement, 2026-12-09) -- and the result depends only on the inputs and their order, so two
     * recorders writing the same payment at once compute the same rows. A zero weight takes nothing.
     *
     * @throws IllegalArgumentException for a negative total or weight, or a positive total with no positive weight
     */
    public static long[] apportion(final long totalCents, final long[] weights) {
        if (totalCents < 0L) {
            throw new IllegalArgumentException("Cannot apportion a negative amount: " + totalCents);
        }
        long weightSum = 0L;
        for (final long weight : weights) {
            if (weight < 0L) {
                throw new IllegalArgumentException("Weights cannot be negative: " + weight);
            }
            weightSum = Math.addExact(weightSum, weight);
        }
        final long[] parts = new long[weights.length];
        if (totalCents == 0L) {
            return parts;
        }
        if (weightSum == 0L) {
            throw new IllegalArgumentException("Cannot apportion " + totalCents + " cents across no weight");
        }
        final long[] remainders = new long[weights.length];
        long assigned = 0L;
        for (int i = 0; i < weights.length; i++) {
            final long exact = Math.multiplyExact(totalCents, weights[i]);
            parts[i] = exact / weightSum;
            remainders[i] = exact % weightSum;
            assigned += parts[i];
        }
        for (long left = totalCents - assigned; left > 0L; left--) {
            parts[largestRemainder(remainders)]++;
        }
        return parts;
    }

    /** The position of the largest remainder, the earliest on a tie; it is spent (set below any real one). */
    private static int largestRemainder(final long[] remainders) {
        int best = 0;
        for (int i = 1; i < remainders.length; i++) {
            if (remainders[i] > remainders[best]) {
                best = i;
            }
        }
        remainders[best] = -1L;
        return best;
    }
}
