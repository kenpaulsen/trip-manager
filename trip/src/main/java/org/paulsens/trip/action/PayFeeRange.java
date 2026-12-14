package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PricedMethod;

/**
 * The fee a payer may pay, from the cheapest method to the dearest, on the amounts step of the payment page and the
 * priced registration page, BEFORE a payment exists (docs/payments.md, "The amounts step's fee range"; the owner,
 * 2026-12-14). The quote's figure is the card's, while a bank debit may cost nothing and a pay-later method more, so
 * when the methods the processor's account has on ({@link PaymentProcessor#enabledTypes}) price differently, the
 * fee line reads as a range and the total, still the card's, says so. Step 1 then lists the exact total of every
 * method the started payment offers.
 *
 * <p>Priced by THE fee computation ({@link PaymentCommands#feesFor}) under the trip's fee rule (a bank debit's fee is
 * the payer's unless the trip has the organization cover it), so each end is a total step 1 can show. The apps' quote
 * never asks: this reads the processor, which the REST quote must not do on every keystroke.
 */
@Named("payFeeRange")
@ApplicationScoped
public class PayFeeRange {
    private final Function<Trip, TripPaymentConfig> effectiveOf;
    private final Function<Trip, PaymentProcessorConfig> configOf;
    private final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors;

    public PayFeeRange() {
        this(trip -> new OrgCommands().effectivePaymentConfig(trip),
                trip -> new PaymentCommands().processorConfigFor(trip), PaymentProcessors::forConfig);
    }

    /** Test seam: the trip's fee rule, its processor config and the processor builder handed in. */
    PayFeeRange(final Function<Trip, TripPaymentConfig> effectiveOf,
            final Function<Trip, PaymentProcessorConfig> configOf,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors) {
        this.effectiveOf = effectiveOf;
        this.configOf = configOf;
        this.processors = processors;
    }

    /**
     * The payer's fee on {@code creditCents} and the fee on {@code donationCents}, each from its lowest to its
     * highest over the card and every method the account has on. {@code cardOnly} when the processor prices its
     * methods yet could not say which are on: the figures are the card's, and the page says so.
     */
    public record Range(long lowFeeCents, long highFeeCents, long lowDonationFeeCents, long highDonationFeeCents,
            boolean cardOnly) {
        /** Whether the payer's fee depends on the method: the fee line shows both ends. */
        public boolean varies() {
            return lowFeeCents != highFeeCents;
        }

        /** Whether the fee on the donation depends on the method. */
        public boolean donationVaries() {
            return lowDonationFeeCents != highDonationFeeCents;
        }

        /** Whether the total, the card's, is labeled as the card's: the fee varies, or nothing else is known. */
        public boolean totalIsCards() {
            return varies() || cardOnly;
        }

        public String lowFeeFormatted() {
            return MoneyMath.formatCents(lowFeeCents);
        }

        public String highFeeFormatted() {
            return MoneyMath.formatCents(highFeeCents);
        }

        public String lowDonationFeeFormatted() {
            return MoneyMath.formatCents(lowDonationFeeCents);
        }

        public String highDonationFeeFormatted() {
            return MoneyMath.formatCents(highDonationFeeCents);
        }
    }

    /** No range: one figure, as the quote shows it (no processor, the organization covers fees, nothing priced). */
    private static final Range NONE = new Range(0L, 0L, 0L, 0L, false);

    /**
     * The range for a payment of {@code trip} of these amounts; {@code sandbox} is the page's dry-run toggle, which
     * decides the key set a start would use, as the test and live dashboards may differ ({@link KeySet#forStart}).
     */
    public Range forTrip(final Trip trip, final long creditCents, final long donationCents, final boolean sandbox) {
        if (trip == null) {
            return NONE;
        }
        final TripPaymentConfig effective = effectiveOf.apply(trip);
        final PaymentProcessorConfig config = configOf.apply(trip);
        if (effective == null || config == null || effective.getFeesPaidBy() != FeesPaidBy.PAYER
                || !PricedMethod.appliesTo(config.getType())) {
            return NONE;
        }
        final List<String> enabled = enabledTypes(config, sandbox);
        final List<PaymentCommands.Fees> fees = methodsPriced(enabled).stream()
                .map(method -> payersFees(config, effective, creditCents, donationCents, method)).toList();
        final LongSummaryStatistics credit = fees.stream().mapToLong(PaymentCommands.Fees::creditFeeCents)
                .summaryStatistics();
        final LongSummaryStatistics donation = fees.stream().mapToLong(PaymentCommands.Fees::donationFeeCents)
                .summaryStatistics();
        return new Range(credit.getMin(), credit.getMax(), donation.getMin(), donation.getMax(),
                enabled == null && config.getType() == ProcessorType.STRIPE);
    }

    /** The card, always, and every priced method among {@code enabled} (null: none said), each once. */
    private static List<PricedMethod> methodsPriced(final List<String> enabled) {
        final Stream<String> named = (enabled == null) ? Stream.empty() : enabled.stream();
        return Stream.concat(Stream.of(PricedMethod.CARD), named.map(PricedMethod::of))
                .filter(Objects::nonNull).filter(PricedMethod::priced).distinct().toList();
    }

    /** The account's enabled methods on the set a start would use; null when it does not say or cannot be built. */
    private List<String> enabledTypes(final PaymentProcessorConfig config, final boolean sandbox) {
        try {
            return processors.apply(config, KeySet.forStart(sandbox, config).isTest()).enabledTypes();
        } catch (final PaymentProcessor.ProcessorException ex) {
            return null;
        }
    }

    /**
     * One method's fees as the payer meets them: the credit's fee is none when the trip has the organization cover
     * a bank debit's ({@code TripPaymentConfig.isBankFeeWaived}, as {@code Payment.isPayerPaysFeeFor} rules a
     * started payment).
     */
    private static PaymentCommands.Fees payersFees(final PaymentProcessorConfig config,
            final TripPaymentConfig effective, final long creditCents, final long donationCents,
            final PricedMethod method) {
        final boolean payerPays = !(effective.isBankFeeWaived() && method == PricedMethod.BANK);
        final PaymentCommands.Fees fees = PaymentCommands.feesFor(config, payerPays, creditCents, donationCents,
                method);
        return payerPays ? fees : new PaymentCommands.Fees(0L, fees.donationFeeCents(), fees.totalCents());
    }
}
