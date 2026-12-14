package org.paulsens.trip.pay;

import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.PersonCommands;
import org.paulsens.trip.action.TransactionsCommands;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Transaction;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * The ledger spec, pinned by the user's worked example (2026-08-17): $2,500 charged by Joe for three equal
 * $475 credits (payer covers the $75 grossed-up fee on the $1,500 portion) plus a $1,000 donation whose $50
 * fee share the org absorbs.
 */
public class PaymentRecorderTest {
    private final TransactionsCommands txCmds = new TransactionsCommands();
    private final PersonCommands people = new PersonCommands();

    private static final Map<String, String> NAMES = Map.of();

    // ------------------------------------------------------------------ the golden example

    @Test
    public void theWorkedExampleProducesExactlyThreeRows() {
        final Person.Id joe = person("Joe");
        final Person.Id bob = person("Bob");
        final Person.Id mike = person("Mike");
        final Payment payment = payment(joe, List.of(
                new Payment.Allocation(joe, 47500L),
                new Payment.Allocation(bob, 47500L),
                new Payment.Allocation(mike, 47500L)),
                100000L, FeesPaidBy.PAYER, 7500L, 5000L, 250000L);

        final List<PaymentRecorder.Line> lines =
                recorder().computeLines(payment, "CFPW", "PayPal");
        assertEquals(lines.size(), 3, "SHARED credits + donation + donation offset");

        final PaymentRecorder.Line shared = lines.get(0);
        assertEquals(shared.kind(), PaymentRecorder.Line.Kind.SHARED_CREDIT);
        assertEquals(shared.amountCents(), 142500L, "The SHARED amount is the credit total");
        assertEquals(shared.txType(), Transaction.TransactionType.Payment);
        assertEquals(shared.description(),
                "PayPal (id #123447384) Payment of $1,500.00 (minus $75.00 PayPal fee) to CFPW "
                        + "split with Joe, Bob, and Mike");

        final PaymentRecorder.Line donation = lines.get(1);
        assertEquals(donation.kind(), PaymentRecorder.Line.Kind.DONATION);
        assertEquals(donation.amountCents(), 100000L);
        assertEquals(donation.txType(), Transaction.TransactionType.Payment);
        assertEquals(donation.description(),
                "PayPal (id #123447384) Payment to CFPW (before $50.00 PayPal fee)");

        final PaymentRecorder.Line offset = lines.get(2);
        assertEquals(offset.kind(), PaymentRecorder.Line.Kind.DONATION_OFFSET);
        assertEquals(offset.amountCents(), -100000L);
        assertEquals(offset.txType(), Transaction.TransactionType.Donation);
        assertEquals(offset.description(), "Thank you for your donation to CFPW!");
    }

    @Test
    public void applyingTheWorkedExampleWritesTheLedger() {
        final Person.Id joe = person("Joe");
        final Person.Id bob = person("Bob");
        final Person.Id mike = person("Mike");
        final Payment payment = payment(joe, List.of(
                new Payment.Allocation(joe, 47500L),
                new Payment.Allocation(bob, 47500L),
                new Payment.Allocation(mike, 47500L)),
                100000L, FeesPaidBy.PAYER, 7500L, 5000L, 250000L);

        final PaymentRecorder.Result result = recorder().record(payment, "CFPW", "PayPal");
        assertTrue(result.applied());
        assertEquals(result.txIds().size(), 5, "3 shared member rows + donation pair");

        // Every member sees a $475 share of the ONE shared row (the read-time division).
        for (final Person.Id member : List.of(joe, bob, mike)) {
            final Transaction row =
                    txCmds.getGroupTransactionForUser(member, payment.getPaymentId() + "-pay").orElseThrow();
            assertTrue(row.isShared());
            assertEquals((float) txCmds.getUserAmount(row), 475f);
            assertTrue(row.getNote().contains("id #123447384"),
                    "Every row carries the processor-searchable capture id");
        }
        // Joe's balance: +475 (share) +1000 (donation) -1000 (offset) = +475.
        assertEquals(txCmds.getBalance(joe), 475.0);
        assertEquals(txCmds.getBalance(bob), 475.0);
        // The donation pair sits on the payer only.
        assertEquals(txCmds.getTransactions(joe).size(), 3);
        assertEquals(txCmds.getTransactions(bob).size(), 1);

        // Idempotent re-record: same rows, same ids, no duplicates (the Retry-recording path).
        final PaymentRecorder.Result again = recorder().record(payment, "CFPW", "PayPal");
        assertEquals(again.txIds(), result.txIds());
        assertEquals(txCmds.getTransactions(joe).size(), 3);
    }

    // ------------------------------------------------------------------ a fee higher than quoted (2026-12-13)

    /**
     * The owner's rule: the credit is what was paid less the processor's actual fee, never more than entered. $103.30
     * paid for a $100.00 credit with a $3.30 quoted fee, and the processor took $6.30: one row of $97.00, whose
     * description names the fee taken and how much more than quoted it was.
     */
    @Test
    public void aShortfallComesOffASingleCreditAndTheRowSaysWhy() {
        final Person.Id payer = person("Short");
        final Payment payment = payment(payer, List.of(new Payment.Allocation(payer, 10000L)),
                0L, FeesPaidBy.PAYER, 330L, 0L, 10330L);
        payment.setFeeShortfallCents(300L);
        assertEquals(payment.getCreditedCents(), 9700L);
        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.size(), 1);
        assertEquals(lines.get(0).kind(), PaymentRecorder.Line.Kind.CREDIT);
        assertEquals(lines.get(0).txOrGroupId(), payment.getPaymentId() + "-pay", "the same id as a whole credit");
        assertEquals(lines.get(0).amountCents(), 9700L);
        assertEquals(lines.get(0).description(), "Stripe (id #123447384) Payment of $103.30 (minus $6.30 Stripe "
                + "fee, $3.00 more than quoted) to CFPW");
    }

    /**
     * A bank total the trip covers the fee of, paid some other way (CaptureMethods): the row takes the shortfall off
     * the amount entered and says the cover was the bank account's, never "covered the fee".
     */
    @Test
    public void aCoveredBankTotalPaidAnotherWaySaysSoOnTheRow() {
        final Person.Id payer = person("Covered");
        final Payment payment = payment(payer, List.of(new Payment.Allocation(payer, 2000L)),
                0L, FeesPaidBy.PAYER, 17L, 0L, 2000L);
        payment.setBankFeeCovered(Boolean.TRUE);
        payment.setPricedForMethod("us_bank_account");
        payment.setFeeShortfallCents(72L);
        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.get(0).amountCents(), 1928L);
        assertEquals(lines.get(0).description(), "Stripe (id #123447384) Payment of $20.00 (minus $0.72 Stripe fee: "
                + "not paid from the bank account whose fee CFPW covers) to CFPW");
    }

    /** Equal credits stay ONE shared row with the same id, its amount carrying the whole shortfall. */
    @Test
    public void aShortfallKeepsEqualCreditsOneSharedRow() {
        final Person.Id joe = person("Joe");
        final Person.Id bob = person("Bob");
        final Payment payment = payment(joe, List.of(new Payment.Allocation(joe, 5000L),
                new Payment.Allocation(bob, 5000L)), 0L, FeesPaidBy.PAYER, 330L, 0L, 10330L);
        payment.setFeeShortfallCents(301L);
        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.size(), 1, "a cent of difference between the shares never splits the row");
        assertEquals(lines.get(0).kind(), PaymentRecorder.Line.Kind.SHARED_CREDIT);
        assertEquals(lines.get(0).txOrGroupId(), payment.getPaymentId() + "-pay");
        assertEquals(lines.get(0).amountCents(), 10000L - 301L);
    }

    /** Unequal credits keep one row each, the shortfall apportioned by their credits to the cent. */
    @Test
    public void aShortfallIsApportionedAcrossUnequalCredits() {
        final Person.Id payer = person("Payer");
        final Person.Id other = person("Other");
        final Payment payment = payment(payer, List.of(new Payment.Allocation(payer, 10000L),
                new Payment.Allocation(other, 20000L)), 0L, FeesPaidBy.PAYER, 1100L, 0L, 31100L);
        payment.setFeeShortfallCents(300L);
        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.stream().map(PaymentRecorder.Line::txOrGroupId).toList(),
                List.of(payment.getPaymentId() + "-pay-" + payer.getValue(),
                        payment.getPaymentId() + "-pay-" + other.getValue()), "the same rows as a whole credit");
        assertEquals(lines.stream().map(PaymentRecorder.Line::amountCents).toList(), List.of(9900L, 19800L));
        assertEquals(lines.stream().mapToLong(PaymentRecorder.Line::amountCents).sum(), 30000L - 300L);
    }

    /** A refund of a short-credited payment takes back no more than it credited. */
    @Test
    public void aRefundOfAShortCreditedPaymentIsCappedAtTheCredit() {
        final Person.Id payer = person("Refunded");
        final Payment payment = payment(payer, List.of(new Payment.Allocation(payer, 10000L)),
                0L, FeesPaidBy.PAYER, 330L, 0L, 10330L);
        payment.setFeeShortfallCents(300L);
        final PaymentRecorder.Line refund = recorder().refundLine(payment, 10330L, "CFPW", "Stripe");
        assertEquals(refund.amountCents(), -9700L, "what was credited, not the $100.00 entered");
        assertTrue(refund.description().contains("($97.00 of it had been credited to this account"),
                refund.description());
    }

    /**
     * A method priced at nothing with the payer covering fees: the quoted share is $0.00, yet the processor took
     * $0.80, so the row says so rather than naming only the amount entered.
     */
    @Test
    public void aShortfallOnAZeroQuotedFeeIsStillExplained() {
        final Person.Id payer = person("Free");
        final Payment payment = payment(payer, List.of(new Payment.Allocation(payer, 10000L)),
                0L, FeesPaidBy.PAYER, 0L, 0L, 10000L);
        payment.setFeeShortfallCents(80L);
        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.get(0).amountCents(), 9920L);
        assertEquals(lines.get(0).description(), "Stripe (id #123447384) Payment of $100.00 (minus $0.80 Stripe "
                + "fee, $0.80 more than quoted) to CFPW");
    }

    /**
     * A shortfall on a payment for several trips comes off each trip's credits in proportion, and so does a refund of
     * it: each trip's credit and refund rows add up to what the payment credited, never to the amount entered.
     * {@link PaymentRecorder#creditedAllocations} lists each person's part of it as the rows split it.
     */
    @Test
    public void aShortfallOnSeveralTripsComesOffEachAndARefundTakesBackOnlyTheCredit() {
        final Person.Id ken = person("Ken");
        final Person.Id lucy = person("Lucy");
        final String other = FakeData.FAKE2_TRIP_ID;
        final Payment payment = payment(ken, List.of(
                new Payment.Allocation(ken, 1000L),
                new Payment.Allocation(ken, 50000L, other),
                new Payment.Allocation(lucy, 50000L, other)),
                0L, FeesPaidBy.PAYER, 3113L, 0L, 104113L);
        payment.setFeeShortfallCents(303L);
        assertEquals(payment.getCreditedCents(), 100697L);

        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.stream().map(PaymentRecorder.Line::amountCents).toList(), List.of(997L, 99700L),
                "$3.03 split $10 : $1,000 is 3 and 300 cents");
        assertTrue(lines.get(0).description().contains("(minus $0.34 Stripe fee, $0.03 more than quoted)"),
                lines.get(0).description());
        assertTrue(lines.get(1).description().contains("(minus $33.82 Stripe fee, $3.00 more than quoted)"),
                lines.get(1).description());
        assertEquals(PaymentRecorder.creditedAllocations(payment).stream()
                .map(Payment.Allocation::getAmountCents).toList(), List.of(997L, 49850L, 49850L));
        assertEquals(PaymentRecorder.creditedAllocations(payment).get(1).getTripId(), other, "each keeps its trip");

        payment.setCapturedGrossCents(104113L);
        payment.setStatus(Payment.Status.RECORDED);
        final PaymentRecorder recorder = recorder();
        recorder.record(payment, "CFPW", "Stripe");
        final List<PaymentRecorder.Line> refund = recorder.refundLines(payment, 104113L, "CFPW", "Stripe");
        assertEquals(refund.stream().map(PaymentRecorder.Line::amountCents).toList(), List.of(-997L, -99700L),
                "each trip gives back what it was credited");
        assertEquals(refund.stream().mapToLong(PaymentRecorder.Line::amountCents).sum(), -payment.getCreditedCents());
    }

    /** With nothing short, the allocations are the payment's own, unchanged. */
    @Test
    public void creditedAllocationsAreTheEnteredOnesWhenNothingIsShort() {
        final Person.Id payer = person("Whole");
        final Payment payment = payment(payer, List.of(new Payment.Allocation(payer, 10000L)),
                0L, FeesPaidBy.PAYER, 330L, 0L, 10330L);
        assertSame(PaymentRecorder.creditedAllocations(payment), payment.getAllocations(), "the same list");
    }

    // ------------------------------------------------------------------ variants

    @Test
    public void unequalCreditsBecomePerPersonRows() {
        final Person.Id payer = person("Payer");
        final Person.Id other = person("Other");
        final Payment payment = payment(payer, List.of(
                new Payment.Allocation(payer, 10000L),
                new Payment.Allocation(other, 20000L)),
                0L, FeesPaidBy.PAYER, 1100L, 0L, 31100L);

        final PaymentRecorder.Result result = recorder().record(payment, "CFPW", "PayPal");
        assertEquals(result.lines().size(), 2, "Unequal amounts: one plain row each, never SHARED");
        assertTrue(result.lines().stream()
                .allMatch(line -> line.kind() == PaymentRecorder.Line.Kind.CREDIT));

        final Transaction payerRow = txCmds
                .getTransaction(payer, payment.getPaymentId() + "-pay-" + payer.getValue());
        assertEquals(payerRow.getAmount(), 100f);
        assertNull(payerRow.getGroupId());
        assertEquals(txCmds.getBalance(other), 200.0);
    }

    @Test
    public void aSinglePersonGetsAPlainRowAndZeroAllocationsAreExcluded() {
        final Person.Id payer = person("Solo");
        final Person.Id skipped = person("Skipped");
        final Payment payment = payment(payer, List.of(
                new Payment.Allocation(payer, 47500L),
                new Payment.Allocation(skipped, 0L)),
                0L, FeesPaidBy.PAYER, 1700L, 0L, 49200L);

        final PaymentRecorder.Result result = recorder().record(payment, "CFPW", "PayPal");
        assertEquals(result.lines().size(), 1, "An empty box is not part of the payment");
        assertEquals(result.lines().get(0).kind(), PaymentRecorder.Line.Kind.CREDIT);
        assertEquals(txCmds.getBalance(payer), 475.0);
        assertEquals(txCmds.getBalance(skipped), 0.0);
    }

    @Test
    public void orgPaysFeeKeepsCreditsWholeAndCommentsTheFee() {
        final Person.Id a = person("A");
        final Person.Id b = person("B");
        final Payment payment = payment(a, List.of(
                new Payment.Allocation(a, 47500L),
                new Payment.Allocation(b, 47500L)),
                0L, FeesPaidBy.ORGANIZATION, 3400L, 0L, 95000L);

        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "PayPal");
        assertEquals(lines.size(), 1);
        assertEquals(lines.get(0).amountCents(), 95000L);
        assertEquals(lines.get(0).description(),
                "PayPal (id #123447384) Payment of $950.00 (CFPW covered the $34.00 PayPal fee) to CFPW "
                        + "split with A and B");
    }

    @Test
    public void donationOnlyPaymentsWriteJustThePair() {
        final Person.Id donor = person("Donor");
        final Payment payment = payment(donor, List.of(), 50000L, FeesPaidBy.PAYER, 0L, 1750L, 50000L);

        final PaymentRecorder.Result result = recorder().record(payment, "CFPW", "PayPal");
        assertEquals(result.lines().size(), 2);
        assertEquals(txCmds.getBalance(donor), 0.0, "The pair is balance-neutral");
        assertEquals(txCmds.getTransactions(donor).size(), 2);
        assertTrue(txCmds.getTransactions(donor).stream().anyMatch(
                tx -> tx.getTxType() == Transaction.TransactionType.Donation));
    }

    @Test
    public void sandboxComputesButNeverWrites() {
        final Person.Id payer = person("Sandboxer");
        final Payment payment = payment(payer, List.of(new Payment.Allocation(payer, 47500L)),
                0L, FeesPaidBy.PAYER, 1700L, 0L, 49200L);
        payment.setSandbox(true);

        final PaymentRecorder.Result result = recorder().record(payment, "CFPW", "PayPal");
        assertEquals(result.lines().size(), 1, "The dry run still answers what WOULD have been written");
        assertTrue(result.txIds().isEmpty());
        assertTrue(txCmds.getTransactions(payer).isEmpty(), "...but the ledger is untouched");
    }

    /**
     * THE duplicate-row race (found in the 2026-11 idempotency review): two writers record the same SHARED
     * payment at once -- the webhook and the return page, each in its own ECS task -- and both look the
     * members' rows up BEFORE either has written one. With rows looked up by group and minted with random
     * ids, each writer created its own row per member: the ledger double-credited. Deterministic row ids make
     * both writers put the SAME rows. Simulated by a second writer whose lookup still sees nothing.
     */
    @Test
    public void twoConcurrentRecordersOfASharedPaymentWriteTheSameRows() {
        final Person.Id joe = person("Joe");
        final Person.Id bob = person("Bob");
        final Payment payment = payment(joe, List.of(
                new Payment.Allocation(joe, 47500L), new Payment.Allocation(bob, 47500L)),
                0L, FeesPaidBy.PAYER, 3487L, 0L, 98487L);
        final TransactionsCommands staleLookup = new TransactionsCommands() {
            @Override
            public java.util.Optional<Transaction> getGroupTransactionForUser(final Person.Id userId,
                    final String groupId) {
                return java.util.Optional.empty();   // "I looked before you wrote"
            }
        };
        final PaymentRecorder first = recorder();
        final PaymentRecorder second = new PaymentRecorder(staleLookup, id -> personName(id));

        final PaymentRecorder.Result a = first.record(payment, "CFPW", "Stripe");
        final PaymentRecorder.Result b = second.record(payment, "CFPW", "Stripe");
        assertEquals(a.txIds(), b.txIds(), "both writers name the same rows");
        assertEquals(a.txIds(), List.of(payment.getPaymentId() + "-pay-" + joe.getValue(),
                payment.getPaymentId() + "-pay-" + bob.getValue()), "ids derive from the payment and the member");
        assertEquals(txCmds.getTransactions(joe).size(), 1, "ONE row for Joe, not one per writer");
        assertEquals(txCmds.getTransactions(bob).size(), 1);
        assertEquals(txCmds.getBalance(joe), 475.0);
        assertEquals(txCmds.getBalance(bob), 475.0);
        final Transaction row = txCmds.getGroupTransactionForUser(bob, payment.getPaymentId() + "-pay").orElseThrow();
        assertTrue(row.isShared());
        assertEquals(row.getGroupPeople(), List.of(joe, bob), "membership is stamped (the read-time divisor)");
        assertEquals(row.getOrgId(), FakeData.CFPW_ORG_ID);
    }

    /** A group row the generic writer created earlier (a random id) keeps its id on a re-record. */
    @Test
    public void aLegacyGroupRowKeepsItsIdOnReRecord() {
        final Person.Id joe = person("Joe");
        final Person.Id bob = person("Bob");
        final Payment payment = payment(joe, List.of(
                new Payment.Allocation(joe, 10000L), new Payment.Allocation(bob, 10000L)),
                0L, FeesPaidBy.ORGANIZATION, 0L, 0L, 20000L);
        final String groupId = payment.getPaymentId() + "-pay";
        assertTrue(txCmds.saveGroupTransaction(groupId, List.of(joe, bob), Transaction.Type.Shared,
                Transaction.TransactionType.Payment, java.time.LocalDateTime.now(), 200f, "Payment", "old row",
                FakeData.FAKE_TRIP_ID, null, List.of(joe, bob)));
        final String legacyId = txCmds.getGroupTransactionForUser(joe, groupId).orElseThrow().getTxId();

        final PaymentRecorder.Result result = recorder().record(payment, "CFPW", "Stripe");
        assertTrue(result.txIds().contains(legacyId), "the existing row is updated, not shadowed");
        assertEquals(txCmds.getTransactions(joe).size(), 1);
        assertTrue(txCmds.getGroupTransactionForUser(joe, groupId).orElseThrow().getNote().contains("id #123447384"));
    }

    // ------------------------------------------------------------------ refunds

    /**
     * A dashboard refund becomes ONE negative row on the payer carrying the cumulative total; a later partial
     * refund or a redelivered event rewrites that same row. The original credit rows are never touched.
     */
    @Test
    public void aRefundIsOneCumulativeRowOnThePayerRewrittenInPlace() {
        final Person.Id joe = person("Joe");
        final Person.Id bob = person("Bob");
        final Payment payment = payment(joe, List.of(
                new Payment.Allocation(joe, 47500L), new Payment.Allocation(bob, 47500L)),
                0L, FeesPaidBy.PAYER, 3487L, 0L, 98487L);
        payment.setCapturedGrossCents(98487L);
        payment.setStatus(Payment.Status.RECORDED);
        final PaymentRecorder recorder = recorder();
        recorder.record(payment, "CFPW", "Stripe");
        final int joeRows = txCmds.getTransactions(joe).size();

        final PaymentRecorder.Line partial = recorder.refundLine(payment, 10000L, "CFPW", "Stripe");
        assertEquals(partial.kind(), PaymentRecorder.Line.Kind.REFUND);
        assertEquals(partial.userId(), joe, "the payer's card was refunded, so the payer's ledger");
        assertEquals(partial.amountCents(), -10000L);
        assertEquals(partial.txType(), Transaction.TransactionType.Payment);
        assertEquals(partial.txOrGroupId(), payment.getPaymentId() + "-refund");
        assertEquals(partial.description(),
                "Stripe (id #123447384) Refund of $100.00 (partial, of the $984.87 payment) from CFPW");

        final String txId = payment.getPaymentId() + "-refund";
        assertEquals(recorder.recordRefund(payment, 10000L, "CFPW", "Stripe"), List.of(txId),
                "a payment of one trip has one refund row");
        assertEquals(txCmds.getTransactions(joe).size(), joeRows + 1);
        final Transaction row = txCmds.getTransaction(joe, txId);
        assertEquals(row.getAmount(), -100.0f);
        assertEquals(row.getCategory(), "Refund");
        assertEquals(row.getOrgId(), FakeData.CFPW_ORG_ID, "stamped with the trip's organization, like every row");

        // The rest comes back: same row, new cumulative amount, no second line. The charge was $984.87 but the
        // ledger was only ever credited $950.00 (the $34.87 fee the payer covered is never a row), so the row
        // takes back $950.00: a fully refunded payer owes exactly what they owed before paying.
        assertEquals(recorder.recordRefund(payment, 98487L, "CFPW", "Stripe"), List.of(txId));
        assertEquals(txCmds.getTransactions(joe).size(), joeRows + 1, "rewritten in place, never duplicated");
        assertEquals(txCmds.getTransaction(joe, txId).getAmount(), -950.0f);
        assertEquals(recorder.refundLine(payment, 98487L, "CFPW", "Stripe").description(),
                "Stripe (id #123447384) Refund of $984.87 from CFPW ($950.00 of it had been credited to this "
                        + "account; the processing fee never was)", "a full refund is not 'partial'");
        assertEquals(recorder.refundLine(payment, 95000L, "CFPW", "Stripe").amountCents(), -95000L);
        assertEquals(recorder.refundLine(payment, 95000L, "CFPW", "Stripe").description(),
                "Stripe (id #123447384) Refund of $950.00 (partial, of the $984.87 payment) from CFPW",
                "up to the credit, the whole refund comes off the account");
        assertEquals(txCmds.getTransactions(bob).size(), 1, "Bob's credit row is untouched");

        assertEquals(recorder.refundLine(payment, 0L, "CFPW", "Stripe").description(),
                "Stripe (id #123447384) Refund of $0.00 (the refund was reversed by the processor) from CFPW");

        payment.setSandbox(true);
        assertEquals(recorder.recordRefund(payment, 500L, "CFPW", "Stripe"), List.of(), "sandbox writes nothing");
    }

    /**
     * The owner's rule (2026-11-12): a refund comes off the CREDIT first and never takes back more than was
     * credited. The donation was a balance-neutral +D / -D pair and the fee was never a row, so refunding the
     * whole charge must not leave the payer owing either.
     */
    @Test
    public void aRefundNeverTakesBackMoreThanThePaymentCredited() {
        final Person.Id joe = person("Joe");
        // $100.00 credited, a $3.20 fee the payer covered, a $50.00 donation: $153.20 charged.
        final Payment both = payment(joe, List.of(new Payment.Allocation(joe, 10000L)), 5000L, FeesPaidBy.PAYER,
                320L, 145L, 15320L);
        both.setCapturedGrossCents(15320L);
        final PaymentRecorder recorder = recorder();
        final PaymentRecorder.Line full = recorder.refundLine(both, 15320L, "CFPW", "Stripe");
        assertEquals(full.amountCents(), -10000L, "owed $100 before paying, owes $100 after a full refund");
        assertEquals(full.description(), "Stripe (id #123447384) Refund of $153.20 from CFPW ($100.00 of it had "
                + "been credited to this account; the processing fee and the donation never were)");
        final PaymentRecorder.Line most = recorder.refundLine(both, 12000L, "CFPW", "Stripe");
        assertEquals(most.amountCents(), -10000L, "credits first, then no further");
        assertEquals(most.description(), "Stripe (id #123447384) Refund of $120.00 (partial, of the $153.20 "
                + "payment) from CFPW ($100.00 of it had been credited to this account; the processing fee and the "
                + "donation never were)");
        assertEquals(recorder.refundLine(both, 4000L, "CFPW", "Stripe").amountCents(), -4000L);

        // The organization absorbed the fee: only the donation was never a credit.
        final Payment donated = payment(joe, List.of(new Payment.Allocation(joe, 10000L)), 5000L,
                FeesPaidBy.ORGANIZATION, 320L, 145L, 15000L);
        donated.setCapturedGrossCents(15000L);
        assertEquals(recorder.refundLine(donated, 15000L, "CFPW", "Stripe").description(),
                "Stripe (id #123447384) Refund of $150.00 from CFPW ($100.00 of it had been credited to this "
                        + "account; the donation never was)");
        // A donation-only payment credits nothing, so its refund takes nothing back.
        final Payment gift = payment(joe, List.of(), 5000L, FeesPaidBy.ORGANIZATION, 0L, 145L, 5000L);
        gift.setCapturedGrossCents(5000L);
        final PaymentRecorder.Line giftBack = recorder.refundLine(gift, 5000L, "CFPW", "Stripe");
        assertEquals(giftBack.amountCents(), 0L);
        assertTrue(giftBack.description().endsWith("($0.00 of it had been credited to this account; the donation "
                + "never was)"), giftBack.description());
    }

    // ------------------------------------------------------------------ one payment, several trips (2026-12)

    /**
     * The payment page's per-trip amounts: one charge, each trip's credits recorded on that trip's own books by
     * the one-trip rules, and the one processor fee split across the trips to the cent. The payment's own trip
     * keeps the one-trip ids; another trip's carry it.
     */
    @Test
    public void aPaymentForSeveralTripsRecordsEachTripOnItsOwnBooks() {
        final Person.Id ken = person("Ken");
        final Person.Id lucy = person("Lucy");
        final String other = FakeData.FAKE2_TRIP_ID;
        // $10 on this trip; $500 each for Ken and Lucy on the other: $1,010 of credits, a $31.13 fee on top.
        final Payment payment = payment(ken, List.of(
                new Payment.Allocation(ken, 1000L),
                new Payment.Allocation(ken, 50000L, other),
                new Payment.Allocation(lucy, 50000L, other)),
                0L, FeesPaidBy.PAYER, 3113L, 0L, 104113L);

        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.size(), 2, "one row for this trip, one Shared group on the other");
        final PaymentRecorder.Line own = lines.get(0);
        assertEquals(own.kind(), PaymentRecorder.Line.Kind.CREDIT);
        assertEquals(own.txOrGroupId(), payment.getPaymentId() + "-pay", "the payment's own trip keeps its ids");
        assertEquals(own.tripId(), FakeData.FAKE_TRIP_ID);
        assertEquals(own.amountCents(), 1000L);
        // The fee split $1,000 : $10 is 3082.2 : 30.8 cents; largest remainder gives the leftover cent to the
        // larger remainder (0.8), so 31 and 3082, which add up to 3113.
        assertEquals(own.description(), "Stripe (id #123447384) Payment of $10.31 (minus $0.31 Stripe fee) to CFPW, "
                + "part of a $1,041.13 payment for 2 trips");
        final PaymentRecorder.Line shared = lines.get(1);
        assertEquals(shared.kind(), PaymentRecorder.Line.Kind.SHARED_CREDIT);
        assertEquals(shared.txOrGroupId(), payment.getPaymentId() + "-t-" + other + "-pay");
        assertEquals(shared.tripId(), other);
        assertEquals(shared.amountCents(), 100000L);
        assertEquals(shared.members(), List.of(ken, lucy));
        assertEquals(shared.description(), "Stripe (id #123447384) Payment of $1,030.82 (minus $30.82 Stripe fee) "
                + "to CFPW split with Ken and Lucy, part of a $1,041.13 payment for 2 trips");

        final PaymentRecorder.Result result = recorder().record(payment, "CFPW", "Stripe");
        assertEquals(result.txIds(), List.of(payment.getPaymentId() + "-pay",
                payment.getPaymentId() + "-t-" + other + "-pay-" + ken.getValue(),
                payment.getPaymentId() + "-t-" + other + "-pay-" + lucy.getValue()));
        assertEquals(tripOf(ken, payment.getPaymentId() + "-pay"), List.of(FakeData.FAKE_TRIP_ID));
        assertEquals(tripOf(lucy, payment.getPaymentId() + "-t-" + other + "-pay-" + lucy.getValue()),
                List.of(other), "each row is bound to its own trip");
        assertEquals(txCmds.getTransaction(lucy, payment.getPaymentId() + "-t-" + other + "-pay-"
                + lucy.getValue()).getOrgId(), FakeData.CFPW_ORG_ID);

        assertEquals(recorder().record(payment, "CFPW", "Stripe").txIds(), result.txIds(),
                "re-recording writes the same rows: deterministic ids per trip");
        assertEquals(txCmds.getTransactions(lucy).size(), 1);
    }

    /** One person paying two trips is two rows, never a Shared group of the same person twice. */
    @Test
    public void onePersonPayingTwoTripsIsOneRowPerTrip() {
        final Person.Id ken = person("Ken");
        final String other = FakeData.FAKE2_TRIP_ID;
        final Payment payment = payment(ken, List.of(new Payment.Allocation(ken, 10000L),
                new Payment.Allocation(ken, 10000L, other)), 2500L, FeesPaidBy.ORGANIZATION, 100L, 13L, 22500L);
        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.stream().map(PaymentRecorder.Line::kind).toList(), List.of(
                PaymentRecorder.Line.Kind.CREDIT, PaymentRecorder.Line.Kind.CREDIT,
                PaymentRecorder.Line.Kind.DONATION, PaymentRecorder.Line.Kind.DONATION_OFFSET));
        assertEquals(lines.get(0).description(), "Stripe (id #123447384) Payment of $100.00 (CFPW covered the $0.50 "
                + "Stripe fee) to CFPW, part of a $200.00 payment for 2 trips", "an even fee split, $1.00 in halves");
        assertEquals(lines.get(1).tripId(), other);
        assertEquals(lines.get(1).txOrGroupId(), payment.getPaymentId() + "-t-" + other + "-pay");
        assertEquals(lines.get(2).tripId(), FakeData.FAKE_TRIP_ID, "the donation stays on the payment's own trip");
    }

    /** A payment that pays only OTHER trips: the page's own trip gets no row, and no fee share. */
    @Test
    public void aPaymentForAnotherTripOnlyWritesNothingOnThePagesTrip() {
        final Person.Id ken = person("Ken");
        final String other = FakeData.FAKE2_TRIP_ID;
        final Payment payment = payment(ken, List.of(new Payment.Allocation(ken, 0L),
                new Payment.Allocation(ken, 10000L, other)), 0L, FeesPaidBy.PAYER, 330L, 0L, 10330L);
        final List<PaymentRecorder.Line> lines = recorder().computeLines(payment, "CFPW", "Stripe");
        assertEquals(lines.size(), 1);
        assertEquals(lines.get(0).tripId(), other);
        assertEquals(lines.get(0).description(), "Stripe (id #123447384) Payment of $103.30 (minus $3.30 Stripe "
                + "fee) to CFPW", "one trip paid, so the one-trip wording");
        payment.setCapturedGrossCents(10330L);
        final PaymentRecorder.Line refund = recorder().refundLine(payment, 10330L, "CFPW", "Stripe");
        assertEquals(refund.tripId(), other, "the refund comes back from the trip that was paid");
        assertEquals(refund.txOrGroupId(), payment.getPaymentId() + "-t-" + other + "-refund");
        assertEquals(refund.amountCents(), -10000L);
        assertEquals(PaymentRecorder.feeSharesByTrip(payment, 330L), Map.of(other, 330L));
    }

    /**
     * A refund of a payment for several trips comes back from each trip in proportion to its credit, to the cent,
     * one row per trip on the payer; every pass recomputes every row from the cumulative figure.
     */
    @Test
    public void aRefundOfSeveralTripsIsApportionedToTheCent() {
        final Person.Id ken = person("Ken");
        final String second = FakeData.FAKE2_TRIP_ID;
        final String third = FakeData.PUB_EN_1_TRIP_ID;
        final Payment payment = payment(ken, List.of(new Payment.Allocation(ken, 10000L),
                new Payment.Allocation(ken, 10000L, second), new Payment.Allocation(ken, 10000L, third)),
                0L, FeesPaidBy.ORGANIZATION, 117L, 0L, 30000L);
        payment.setCapturedGrossCents(30000L);
        payment.setStatus(Payment.Status.RECORDED);
        final PaymentRecorder recorder = recorder();
        recorder.record(payment, "CFPW", "Stripe");

        final List<PaymentRecorder.Line> lines = recorder.refundLines(payment, 100L, "CFPW", "Stripe");
        assertEquals(lines.stream().map(PaymentRecorder.Line::amountCents).toList(), List.of(-34L, -33L, -33L),
                "a dollar in thirds: the leftover cent to the first trip, nothing lost or added");
        assertEquals(lines.get(0).tripId(), FakeData.FAKE_TRIP_ID, "the payment's own trip first");
        assertEquals(lines.subList(1, 3).stream().map(PaymentRecorder.Line::tripId).toList(),
                List.of(second, third).stream().sorted().toList(), "then the other trips by id");
        assertEquals(lines.get(0).txOrGroupId(), payment.getPaymentId() + "-refund");
        assertEquals(lines.get(0).description(), "Stripe (id #123447384) Refund of $1.00 (partial, of the $300.00 "
                + "payment) from CFPW; this trip's share $0.34");

        final List<String> txIds = recorder.recordRefund(payment, 100L, "CFPW", "Stripe");
        assertEquals(txIds.size(), 3);
        assertEquals(tripOf(ken, payment.getPaymentId() + "-t-" + second + "-refund"), List.of(second));
        assertEquals(PaymentRecorder.feeSharesByTrip(payment, 101L).values().stream().toList(), List.of(34L, 34L, 33L),
                "the processor's actual fee splits the same way, for the audit line");
        assertEquals(recorder.refundLines(payment, 1L, "CFPW", "Stripe").stream()
                .mapToLong(PaymentRecorder.Line::amountCents).sum(), -1L, "a cent across three trips");

        // The whole payment back: each trip's row is rewritten in place to its full credit, never a second row.
        assertEquals(recorder.recordRefund(payment, 30000L, "CFPW", "Stripe"), txIds);
        assertEquals(txCmds.getTransactions(ken).stream().mapToDouble(Transaction::getAmount).sum(), 0d, 0.001,
                "every trip's credit came back");
        // Reversed by the processor: every row back to zero.
        recorder.recordRefund(payment, 0L, "CFPW", "Stripe");
        for (final String txId : txIds) {
            assertEquals(txCmds.getTransaction(ken, txId).getAmount(), 0f);
        }
    }

    private List<String> tripOf(final Person.Id person, final String txId) {
        return txCmds.getBind().getBindings(txCmds.getBind().key(person.getValue(), txId),
                org.paulsens.trip.model.BindingType.TRANSACTION, org.paulsens.trip.model.BindingType.TRIP);
    }

    // ------------------------------------------------------------------ helpers

    private PaymentRecorder recorder() {
        return new PaymentRecorder(txCmds, id -> personName(id));
    }

    private final Map<Person.Id, String> createdNames = new java.util.HashMap<>();

    private String personName(final Person.Id id) {
        return createdNames.getOrDefault(id, id.getValue());
    }

    private Person.Id person(final String first) {
        final Person.Id id = Person.Id.newInstance();
        people.savePerson(new Person(id, first, first, null, "Tester", Person.Sex.Male,
                java.time.LocalDate.of(1980, 1, 1), null, null, null, null, null, null, null, null, null,
                null));
        createdNames.put(id, first);
        return id;
    }

    private static Payment payment(final Person.Id payer, final List<Payment.Allocation> allocations,
            final long donation, final FeesPaidBy feesPaidBy, final long creditFee, final long donationFee,
            final long total) {
        return Payment.builder()
                .tripId(FakeData.FAKE_TRIP_ID)
                .payerId(payer)
                .processorType(ProcessorType.PAYPAL)
                .allocations(allocations)
                .donationCents(donation)
                .feesPaidBy(feesPaidBy)
                .creditFeeCents(creditFee)
                .donationFeeCents(donationFee)
                .totalChargedCents(total)
                .captureId("123447384")
                .status(Payment.Status.CAPTURED)
                .build();
    }
}
