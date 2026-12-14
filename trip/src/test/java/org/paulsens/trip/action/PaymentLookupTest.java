package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PrivacySettings;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.pay.PaymentMailer;
import org.paulsens.trip.pay.PaymentProcessor;
import org.paulsens.trip.pay.PaymentProcessors;
import org.paulsens.trip.pay.PaymentRecorder;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Staff's payment lookup ({@link PaymentLookup}) against the local stack: a payment paid through the FAKE processor
 * and recorded, plus stored rows shaped like a Stripe payment, a PayPal one, a store order's and a dry run. Pins the
 * input kinds, the three access paths, that a payment out of reach answers exactly like none, the audit, and that
 * looking a payment up never changes it.
 */
public class PaymentLookupTest {
    private static final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> NO_PROCESSOR = (c, t) -> {
        throw new AssertionError("a lookup never asks the processor");
    };

    private Person payer;
    private Payment recorded;
    private Payment stripe;
    private Payment paypal;
    private Payment store;
    private Payment dryRun;
    /** One charge for two trips of CFPW: the payer's credit on the demo trip, another person's on the second. */
    private Payment twoTrips;
    private Person onSecondTrip;

    @BeforeClass
    public void seed() throws IOException {
        FakeData.initFakeData();
        FakeData.addFakeData();
        payer = TestPeople.savedPerson("lookup");
        final PaymentCommands own = commands(caller(payer.getId(), false, grants(Map.of())),
                PaymentProcessors::forConfig);
        final PaymentCommands.Start started = own.startPayment(trip(), Map.of(payer.getId().getValue(), "25"), null,
                false, "http://localhost/trip/payment.jsf");
        assertNotNull(started);
        assertEquals(own.completePayment(started.getPaymentId(), null).getStatus(), "recorded");
        recorded = DAO.getInstance().getPayment(started.getPaymentId()).orElseThrow();
        stripe = stored(row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.RECORDED));
        paypal = row(ProcessorType.PAYPAL, paypalId(), Payment.Status.CAPTURED);
        paypal.setCaptureId(paypalId());
        paypal.setHeldReason("the processor captured $1.00, not the expected $1.01");
        stored(paypal);
        store = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.RECORDED);
        store.setTripId(null);
        store.setOrder(PendingOrder.builder().orderNumber("1209-" + upperAlnum(4)).build());
        stored(store);
        dryRun = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.RECORDED);
        dryRun.setSandbox(true);
        stored(dryRun);
        onSecondTrip = TestPeople.savedPerson("lookuptwo");
        twoTrips = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.RECORDED);
        twoTrips.setAllocations(List.of(new Payment.Allocation(payer.getId(), 101L),
                new Payment.Allocation(onSecondTrip.getId(), 202L, FakeData.FAKE2_TRIP_ID)));
        twoTrips.setTotalChargedCents(303L);
        twoTrips.setCaptureId(twoTrips.getOrderRef());
        twoTrips.setTxIds(new PaymentRecorder().record(twoTrips, "CFPW", "Stripe").txIds());
        stored(twoTrips);
    }

    // ------------------------------------------------------------------ what the lookup accepts

    @Test
    public void everyKindOfReferenceFindsThePayment() {
        final PaymentLookup lookup = lookupAs(siteAdmin());
        final String id = recorded.getPaymentId();
        assertEquals(found(lookup, id), id);
        assertEquals(found(lookup, recorded.getOrderRef()), id, "the processor's order reference");
        assertEquals(found(lookup, recorded.getCaptureId()), id, "the capture id");
        assertEquals(found(lookup, recorded.getTxIds().get(0)), id, "one of its ledger rows");
        assertEquals(found(lookup, "  " + id + "\n"), id, "whitespace is trimmed");
        assertEquals(found(lookup, stripe.getOrderRef()), stripe.getPaymentId(), "a Stripe pi_");
        assertEquals(found(lookup, paypal.getOrderRef()), paypal.getPaymentId(), "a PayPal order id");
        assertEquals(found(lookup, paypal.getCaptureId()), paypal.getPaymentId(), "a PayPal capture id");
        assertEquals(found(lookup, store.getOrder().getOrderNumber()), store.getPaymentId(), "a store order");
    }

    @Test
    public void theHeaderSaysHowItWasFound() {
        final PaymentLookup lookup = lookupAs(siteAdmin());
        assertEquals(header(lookup, recorded.getPaymentId()).foundBy(), "Found by our payment id");
        assertEquals(header(lookup, recorded.getTxIds().get(0)).foundBy(), "Found by one of its ledger rows");
        assertEquals(header(lookup, recorded.getOrderRef()).foundBy(), "Found by its processor reference");
        assertEquals(header(lookup, stripe.getOrderRef()).foundBy(), "Found by its Stripe Payment ID");
        assertEquals(header(lookup, paypal.getOrderRef()).foundBy(), "Found by its PayPal order id");
        assertEquals(header(lookup, paypal.getCaptureId()).foundBy(), "Found by its capture id");
        assertEquals(header(lookup, store.getOrder().getOrderNumber()).foundBy(), "Found by its store order number");
    }

    @Test
    public void theKindOfWhatIsTypedIsRecognized() {
        assertEquals(PaymentLookup.kind(null), PaymentLookup.QueryKind.EMPTY);
        assertEquals(PaymentLookup.kind("  "), PaymentLookup.QueryKind.EMPTY);
        assertEquals(PaymentLookup.kind("pi_3Ukvwr"), PaymentLookup.QueryKind.STRIPE_PAYMENT);
        assertEquals(PaymentLookup.kind("ch_3Ukvwr"), PaymentLookup.QueryKind.STRIPE_CHARGE);
        assertEquals(PaymentLookup.kind("py_3Ukvwr"), PaymentLookup.QueryKind.STRIPE_CHARGE);
        assertEquals(PaymentLookup.kind(recorded.getPaymentId()), PaymentLookup.QueryKind.PAYMENT_ID);
        assertEquals(PaymentLookup.kind(recorded.getPaymentId() + "-pay"), PaymentLookup.QueryKind.LEDGER_ROW);
        assertEquals(PaymentLookup.kind("5TY05013RG002845M"), PaymentLookup.QueryKind.PAYPAL_ID);
        assertEquals(PaymentLookup.kind("1209-7K3Q"), PaymentLookup.QueryKind.ORDER_NUMBER);
        assertEquals(PaymentLookup.kind("FAKE-123"), PaymentLookup.QueryKind.OTHER);
        final PaymentLookup lookup = lookupAs(siteAdmin());
        assertEquals(lookup.kindOf(""), "");
        assertEquals(lookup.kindOf("pi_x"), "Stripe Payment ID");
        assertEquals(lookup.kindOf("ledger"), "Not a reference we recognize: we will still search");
    }

    @Test
    public void aChargeIdGetsTheHintAndFindsNothing() {
        final PaymentLookup lookup = lookupAs(siteAdmin());
        final PaymentLookup.Result result = lookup.resolve(" ch_3UkvwrALx7BFJkDc1abc ");
        assertFalse(result.found());
        assertTrue(result.chargeId());
        assertFalse(result.looksStripe());
        assertEquals(result.query(), "ch_3UkvwrALx7BFJkDc1abc");
        assertTrue(lookup.kindOf("ch_3Ukvwr").contains("Payment ID (pi_...)"), lookup.kindOf("ch_3Ukvwr"));
        final PaymentLookup.Result junk = lookup.resolve("pi_nothingLikeThis");
        assertFalse(junk.found());
        assertTrue(junk.looksStripe());
        assertFalse(junk.chargeId());
    }

    // ------------------------------------------------------------------ who may see it

    @Test
    public void anOrganizationsPaymentsAdminSeesItsPaymentsAndStoreOrders() {
        final Caller cfpw = caller(Person.Id.newInstance(), false,
                grants(Map.of(PrivilegeCommands.PAYMENTS_ADMIN, FakeData.CFPW_ORG_ID)));
        final PaymentLookup lookup = lookupAs(cfpw);
        assertTrue(lookup.allowedAnywhere());
        assertEquals(found(lookup, recorded.getPaymentId()), recorded.getPaymentId());
        assertEquals(found(lookup, store.getOrder().getOrderNumber()), store.getPaymentId());
    }

    @Test
    public void aTripsFinanceAdminSeesThatTripsPaymentsButNoStoreOrder() {
        final Caller finance = caller(Person.Id.newInstance(), false,
                grants(Map.of(PrivilegeCommands.TRIP_FIN_ADMIN, FakeData.FAKE_TRIP_ID)));
        final PaymentLookup lookup = lookupAs(finance);
        assertTrue(lookup.allowedAnywhere());
        assertEquals(found(lookup, recorded.getOrderRef()), recorded.getPaymentId());
        assertFalse(lookup.resolve(store.getOrder().getOrderNumber()).found(), "a store order is on no trip");
        assertFalse(lookup.resolve(store.getPaymentId()).found());
    }

    @Test
    public void anotherOrganizationsAdminAndAPlainUserFindNothing() {
        final Caller acme = caller(Person.Id.newInstance(), false,
                grants(Map.of(PrivilegeCommands.PAYMENTS_ADMIN, FakeData.ACME_ORG_ID)));
        final PaymentLookup other = lookupAs(acme);
        assertTrue(other.allowedAnywhere(), "Acme's payments admin may open the page");
        final Caller plain = caller(Person.Id.newInstance(), false, grants(Map.of()));
        final PaymentLookup nobody = lookupAs(plain);
        assertFalse(nobody.allowedAnywhere());
        final PaymentLookup anonymous = lookupAs(new Caller(null, false, AuditActor.system(), grants(Map.of())));
        assertFalse(anonymous.allowedAnywhere());
        for (final PaymentLookup lookup : List.of(other, nobody, anonymous)) {
            for (final String query : List.of(recorded.getPaymentId(), recorded.getOrderRef(),
                    recorded.getTxIds().get(0), store.getOrder().getOrderNumber(), paypal.getCaptureId())) {
                final PaymentLookup.Result result = lookup.resolve(query);
                assertFalse(result.found(), query);
                assertEquals(result, new PaymentLookup.Result(query, PaymentLookup.kind(query), false,
                        PaymentLookup.kind(query) == PaymentLookup.QueryKind.STRIPE_PAYMENT, null),
                        "out of reach reads exactly like nothing found");
            }
        }
    }

    @Test
    public void aSiteAdminMayOpenThePage() {
        assertTrue(lookupAs(siteAdmin()).allowedAnywhere());
    }

    // ------------------------------------------------------------------ the audit

    @Test
    public void everyLookupIsAuditedOnceWithItsKindAndNeverItsText() {
        final AuditCommands audit = Mockito.mock(AuditCommands.class);
        final Caller admin = siteAdmin();
        final PaymentLookup lookup = new PaymentLookup(() -> admin, commands(admin, NO_PROCESSOR), audit);
        lookup.find(recorded.getOrderRef());
        // A hit lands on the payment's own organization's trail (the Payment overload stamps its org).
        Mockito.verify(audit).payment(
                ArgumentMatchers.argThat((Payment p) -> recorded.getPaymentId().equals(p.getPaymentId())),
                ArgumentMatchers.eq(true), ArgumentMatchers.eq("Payment lookup by OTHER: found"),
                ArgumentMatchers.eq(admin.auditActor()));
        lookup.find("pi_secretLookingText");
        Mockito.verify(audit).payment(ArgumentMatchers.eq("none"), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Payment lookup by STRIPE_PAYMENT: none"), ArgumentMatchers.any());
        lookup.find("   ");
        lookup.resolve(recorded.getPaymentId());
        lookup.recent(List.of(recorded.getPaymentId()));
        Mockito.verifyNoMoreInteractions(audit);
        assertTrue(lookup.find("").blank());
    }

    /**
     * Out of reach is none in the audit trail too: another organization's payments admin, looking up a CFPW
     * payment by its id and by its order number, writes the "none" line and never names the payment.
     */
    @Test
    public void aPaymentOutOfReachIsAuditedAsNone() {
        final AuditCommands audit = Mockito.mock(AuditCommands.class);
        final Caller acme = caller(Person.Id.newInstance(), false,
                grants(Map.of(PrivilegeCommands.PAYMENTS_ADMIN, FakeData.ACME_ORG_ID)));
        final PaymentLookup lookup = new PaymentLookup(() -> acme, commands(acme, NO_PROCESSOR), audit);
        assertFalse(lookup.find(recorded.getPaymentId()).found());
        assertFalse(lookup.find(store.getOrder().getOrderNumber()).found());
        Mockito.verify(audit).payment(ArgumentMatchers.eq("none"), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Payment lookup by PAYMENT_ID: none"), ArgumentMatchers.eq(acme.auditActor()));
        Mockito.verify(audit).payment(ArgumentMatchers.eq("none"), ArgumentMatchers.eq(true),
                ArgumentMatchers.eq("Payment lookup by ORDER_NUMBER: none"), ArgumentMatchers.eq(acme.auditActor()));
        Mockito.verify(audit, Mockito.never()).payment(ArgumentMatchers.any(Payment.class),
                ArgumentMatchers.anyBoolean(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verifyNoMoreInteractions(audit);
    }

    // ------------------------------------------------------------------ the card

    @Test
    public void theCardSaysWhoWhatAndWhere() {
        final PaymentLookup.Card card = lookupAs(siteAdmin()).resolve(recorded.getPaymentId()).card();
        assertEquals(card.header().chipKey(), "pay.result.chip.received");
        assertEquals(card.header().chipSeverity(), "success");
        assertEquals(card.header().modeKey(), "pay.processors.step.testKeys",
                "CFPW's processor is in Sandbox: the test keys");
        assertEquals(card.header().modeSeverity(), "info");
        assertFalse(card.header().openHere(), "a recorded payment has nothing to finish");
        assertTrue(card.who().payerName().startsWith(payer.getPreferredName()), card.who().payerName());
        assertEquals(card.who().payerEmail(), payer.getEmail());
        assertEquals(card.who().paidFor(), trip().getTitle());
        assertEquals(card.who().tripUrl(), "/trip/tripTransactions.jsf?trip=" + FakeData.FAKE_TRIP_ID);
        assertEquals(card.who().orgName(), "CFPW");
        assertEquals(card.who().credits().get(0).amount(), "$25.00");
        assertEquals(card.money().credit(), "$25.00");
        assertEquals(card.money().feesBy(), "The payer covered the fee");
        assertNull(card.money().refunded());
        assertEquals(card.refs().processorType(), ProcessorType.FAKE);
        assertNull(card.refs().stripeUrl(), "only a Stripe payment links to Stripe");
        assertEquals(card.ledger().count(), recorded.getTxIds().size());
        assertEquals(card.ledger().summary(), recorded.getTxIds().size() == 1 ? "1 line"
                : recorded.getTxIds().size() + " lines");
        final PaymentLookup.LedgerLine line = card.ledger().lines().get(0);
        assertEquals(line.url(), "/trip/transaction.jsf?id=" + payer.getId().getValue() + "&txId="
                + recorded.getTxIds().get(0) + "&trip=" + FakeData.FAKE_TRIP_ID);
        assertEquals(line.amount(), "$25.00");
        assertFalse(card.steps().isEmpty());
        assertTrue(card.notices().isEmpty());
    }

    /**
     * A payment the processor's fee shortened lists each person's CREDITED amount, so the people add up to the
     * credited total beside them, not to the amounts entered.
     */
    @Test
    public void aShortCreditListsWhatEachPersonWasCredited() throws IOException {
        final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.RECORDED);
        payment.setAllocations(List.of(new Payment.Allocation(payer.getId(), 10000L)));
        payment.setFeeShortfallCents(300L);
        final PaymentLookup.Card card = lookupAs(siteAdmin()).resolve(stored(payment).getPaymentId()).card();
        assertEquals(card.who().credits().get(0).amount(), "$97.00");
        assertEquals(card.money().credit(), "$97.00");
    }

    @Test
    public void aPayersPrivateEmailIsLeftOut() throws IOException {
        final Person shy = TestPeople.savedPerson("lookupshy");
        final PrivacySettings privacy = new PrivacySettings();
        privacy.setEmail(PrivacySettings.Visibility.PRIVATE);
        shy.setPrivacy(privacy);
        assertTrue(DAO.getInstance().savePerson(shy));
        final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.CREATED);
        payment.setPayerId(shy.getId());
        stored(payment);
        final PaymentLookup.Card card = lookupAs(siteAdmin()).resolve(payment.getPaymentId()).card();
        assertNull(card.who().payerEmail());
        assertTrue(card.header().openHere(), "an open payment, for a site admin");
        assertEquals(card.ledger().summary(), "No lines");
        assertEquals(card.ledger().sub(), "Not yet");
        assertTrue(card.ledger().emptyText().startsWith("Nothing recorded yet"));
    }

    @Test
    public void aDryRunSaysNothingWasRecorded() {
        final PaymentLookup.Card card = lookupAs(siteAdmin()).resolve(dryRun.getOrderRef()).card();
        assertEquals(card.header().modeKey(), "common.dryRun");
        assertEquals(card.header().modeSeverity(), "info");
        assertEquals(card.header().chipKey(), "common.dryRun");
        assertEquals(card.ledger().count(), 0);
        assertEquals(card.ledger().emptyText(), "Dry run: nothing was recorded.");
        assertEquals(card.ledger().sub(), "Dry run");
        assertTrue(card.refs().stripeUrl().startsWith("https://dashboard.stripe.com/test/payments/pi_"));
        assertEquals(card.notices().get(0).severity(), "info");
        assertFalse(card.header().openHere(), "Admin, Payments never lists a dry run");
    }

    /** Equal credits record as ONE Shared group: each line shows that person's share, not the group's total. */
    @Test
    public void aSharedPaymentShowsEachPersonsShare() throws IOException {
        final Person manager = TestPeople.savedPerson("lookupmgr");
        final Person member = TestPeople.savedPerson("lookupmbr");
        manager.getManagedUsers().add(member.getId());
        assertTrue(DAO.getInstance().savePerson(manager));
        final PaymentCommands own = commands(caller(manager.getId(), false, grants(Map.of())),
                PaymentProcessors::forConfig);
        final PaymentCommands.Start started = own.startPayment(trip(), Map.of(manager.getId().getValue(), "20",
                member.getId().getValue(), "20"), null, false, "http://localhost/trip/payment.jsf");
        assertNotNull(started);
        assertEquals(own.completePayment(started.getPaymentId(), null).getStatus(), "recorded");
        final PaymentLookup.Card card = lookupAs(siteAdmin()).resolve(started.getPaymentId()).card();
        assertEquals(card.ledger().count(), 2, card.ledger().lines().toString());
        for (final PaymentLookup.LedgerLine line : card.ledger().lines()) {
            assertEquals(line.amount(), "$20.00", line.toString());
        }
        assertEquals(card.ledger().summary(), "2 lines");
    }

    /** Money is site-scoped on read: on another organization's own site, even a site admin finds nothing. */
    @Test
    public void onlyPaymentsTheSiteReachesAreFound() {
        final PaymentLookup lookup = lookupAs(siteAdmin());
        assertFalse(TenancyFixtures.onSite(TenancyFixtures.siteOf(FakeData.ACME_ORG_ID),
                () -> lookup.resolve(recorded.getPaymentId()).found()));
        assertTrue(TenancyFixtures.onSite(TenancyFixtures.siteOf(FakeData.CFPW_ORG_ID),
                () -> lookup.resolve(recorded.getPaymentId()).found()));
    }

    @Test
    public void theStripeLinkFollowsTheKeysThePaymentUsed() {
        final PaymentLookup lookup = lookupAs(siteAdmin());
        assertEquals(lookup.resolve(stripe.getOrderRef()).card().refs().stripeUrl(),
                "https://dashboard.stripe.com/payments/" + stripe.getOrderRef(), "live keys: no test/");
        assertNull(lookup.resolve(paypal.getOrderRef()).card().refs().stripeUrl(), "PayPal shows the ids only");
        assertEquals(lookup.resolve(stripe.getOrderRef()).card().refs().orderRefKey(), "pay.lookup.stripePaymentId");
        assertEquals(lookup.resolve(paypal.getOrderRef()).card().refs().orderRefKey(), "pay.lookup.paypalOrderId");
        assertEquals(lookup.resolve(recorded.getOrderRef()).card().refs().orderRefKey(),
                "pay.lookup.processorReference", "the fake's reference");
        final PaymentLookup.Header live = lookup.resolve(stripe.getOrderRef()).card().header();
        assertEquals(live.modeKey(), "pay.processors.step.liveKeys");
        assertEquals(live.modeSeverity(), "", "real money: the quiet tag");
    }

    @Test
    public void aHeldPaymentSaysWhy() {
        final PaymentLookup.Card card = lookupAs(siteAdmin()).resolve(paypal.getCaptureId()).card();
        assertEquals(card.header().chipKey(), "pay.result.chip.held");
        assertEquals(card.notices().get(0).severity(), "error");
        assertTrue(card.notices().get(0).text().contains("not the expected $1.01"), card.notices().get(0).text());
        assertTrue(card.header().openHere());
    }

    @Test
    public void waitingAndFailedPaymentsSaySo() throws IOException {
        final PaymentLookup lookup = lookupAs(siteAdmin());
        final Payment verify = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.CREATED);
        verify.setWaitingOn(Payment.WaitingOn.VERIFY_BANK);
        stored(verify);
        assertEquals(lookup.resolve(verify.getOrderRef()).card().notices().get(0).severity(), "warn");
        final Payment settling = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.CREATED);
        settling.setWaitingOn(Payment.WaitingOn.SETTLING);
        stored(settling);
        assertTrue(lookup.resolve(settling.getOrderRef()).card().notices().get(0).text().contains("settling"));
        final Payment failed = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.FAILED);
        failed.setFailureCode("insufficient_funds");
        stored(failed);
        assertTrue(lookup.resolve(failed.getOrderRef()).card().notices().get(0).text()
                .endsWith("insufficient_funds"));
        final Payment silent = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.FAILED);
        stored(silent);
        assertEquals(lookup.resolve(silent.getOrderRef()).card().notices().get(0).text(),
                "It failed at the processor, which gave no reason.");
        final Payment refunded = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.RECORDED);
        refunded.setRefundedCents(100L);
        refunded.setActualFeeCents(30L);
        refunded.setFeesPaidBy(FeesPaidBy.ORGANIZATION);
        stored(refunded);
        final PaymentLookup.Card card = lookup.resolve(refunded.getOrderRef()).card();
        assertEquals(card.header().chipKey(), "labels.enum.OrderStatus.REFUNDED");
        assertEquals(card.money().refunded(), "$1.00");
        assertEquals(card.money().actualFee(), "$0.30");
        assertEquals(card.money().feesBy(), "The organization absorbed the fee");
    }

    @Test
    public void theChipKeysMatchTheResultPage() {
        assertEquals(PaymentLookup.chipKeyOf(PaymentResults.DECLINED), "feedback.paymentResult.step.declined");
        assertEquals(PaymentLookup.chipKeyOf(PaymentResults.SETTLING), "pay.result.chip.settling");
    }

    /** {@code staffOutcome} reads the stored state only: whatever the status, the stored row is byte-identical. */
    @Test
    public void lookingAPaymentUpNeverChangesIt() throws IOException {
        final PaymentCommands commands = commands(siteAdmin(), NO_PROCESSOR);
        final List<Payment> rows = new ArrayList<>(List.of(recorded, stripe, paypal, store, dryRun));
        for (final Payment.Status status : Payment.Status.values()) {
            rows.add(stored(row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), status)));
        }
        for (final Payment payment : rows) {
            final String before = DAO.getInstance().getPaymentStored(payment.getPaymentId()).orElseThrow().content();
            assertNotNull(commands.staffOutcome(payment).getKind());
            lookupAs(siteAdmin()).find(payment.getPaymentId());
            assertEquals(DAO.getInstance().getPaymentStored(payment.getPaymentId()).orElseThrow().content(), before,
                    payment.getStatus().name());
        }
    }

    // ------------------------------------------------------------------ a payment for two trips

    /**
     * The finance admin of the payment's own trip only: found, but only that trip's credit and row are on the card
     * (the second trip's are left out, not masked); the header keeps the whole charge.
     */
    @Test
    public void theFirstTripsFinanceAdminSeesOnlyTheFirstTripsCreditsAndRows() {
        final PaymentLookup.Card card = twoTripCard(financeAdminOf(FakeData.FAKE_TRIP_ID), twoTrips.getPaymentId());
        assertEquals(names(card), List.of(nameOf(payer)));
        assertEquals(ledgerPeople(card), List.of(nameOf(payer)));
    }

    /**
     * The finance admin of the second trip only finds the payment by the row it wrote on their trip's books (it was
     * not found before: only the payment's own trip admitted), and sees only that trip's credit and row.
     */
    @Test
    public void theSecondTripsFinanceAdminFindsItByTheirRowAndSeesOnlyTheirs() {
        final String theirRow = twoTrips.getPaymentId() + "-t-" + FakeData.FAKE2_TRIP_ID + "-pay";
        assertTrue(twoTrips.getTxIds().contains(theirRow), twoTrips.getTxIds().toString());
        final PaymentLookup.Card card = twoTripCard(financeAdminOf(FakeData.FAKE2_TRIP_ID), theirRow);
        assertEquals(names(card), List.of(nameOf(onSecondTrip)));
        assertEquals(ledgerPeople(card), List.of(nameOf(onSecondTrip)));
        assertNull(card.who().tripUrl(), "the first trip's ledger is not theirs to open");
    }

    /** The organization's payments admin sees every credit and row; neither page a link opens admits them. */
    @Test
    public void theOrganizationsPaymentsAdminSeesTheWholePaymentUnlinked() {
        final Caller cfpw = caller(Person.Id.newInstance(), false,
                grants(Map.of(PrivilegeCommands.PAYMENTS_ADMIN, FakeData.CFPW_ORG_ID)));
        final PaymentLookup.Card card = twoTripCard(cfpw, twoTrips.getPaymentId());
        assertEquals(names(card), List.of(nameOf(payer), nameOf(onSecondTrip)));
        assertEquals(ledgerPeople(card), List.of(nameOf(payer), nameOf(onSecondTrip)));
        assertNull(card.who().tripUrl(), "the trip ledger admits a finance viewer, not a payments admin");
        assertTrue(card.ledger().lines().stream().allMatch(line -> line.url() == null),
                "the transaction page admits a trip's finance admin, not a payments admin");
    }

    /**
     * A finance admin's own trip's row links to the transaction page only where that page admits them for it: it
     * must resolve the trip for them first, so a finance admin who is also its finance viewer gets the link, and one
     * who is neither on the trip nor its finance viewer reads the name.
     */
    @Test
    public void aTripsFinanceAdminGetsTheLinkOnlyWhereTheTransactionPageAdmitsThem() {
        final Caller viewer = caller(Person.Id.newInstance(), false, grants(Map.of(
                PrivilegeCommands.TRIP_FIN_ADMIN, FakeData.FAKE_TRIP_ID,
                PrivilegeCommands.TRIP_FIN_VIEW, FakeData.FAKE_TRIP_ID)));
        final PaymentLookup.Card card = twoTripCard(viewer, twoTrips.getPaymentId());
        assertEquals(card.ledger().lines().get(0).url(), "/trip/transaction.jsf?id=" + payer.getId().getValue()
                + "&txId=" + twoTrips.getPaymentId() + "-pay&trip=" + FakeData.FAKE_TRIP_ID);
        assertEquals(card.who().tripUrl(), "/trip/tripTransactions.jsf?trip=" + FakeData.FAKE_TRIP_ID,
                "the trip's finance viewer opens its ledger");
        assertNull(twoTripCard(financeAdminOf(FakeData.FAKE_TRIP_ID), twoTrips.getPaymentId()).ledger().lines()
                .get(0).url(), "the page does not resolve the trip for them");
    }

    /** The payer, looking their own payment up as its trip's finance admin, opens their own row as themself. */
    @Test
    public void aRowsOwnPersonGetsTheLink() {
        final Caller self = caller(payer.getId(), false,
                grants(Map.of(PrivilegeCommands.TRIP_FIN_ADMIN, FakeData.FAKE_TRIP_ID)));
        assertNotNull(twoTripCard(self, twoTrips.getPaymentId()).ledger().lines().get(0).url());
    }

    /**
     * Every credit on the second trip, looked up by the finance admin of the payment's own trip only, whom that trip
     * still admits: no credit or row of the other trip shows, and the ledger says the lines are on trips they do not
     * manage, never "nothing recorded yet" (which could lead them to record the payment again by hand). Before it is
     * recorded too: its credits being elsewhere is not "missing".
     */
    @Test
    public void aPaymentWhollyOnAnotherTripSaysSoToItsOwnTripsFinanceAdmin() throws IOException {
        final Person elsewhere = TestPeople.savedPerson("lookupelse");
        final Payment open = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.CREATED);
        open.setAllocations(List.of(new Payment.Allocation(elsewhere.getId(), 300L, FakeData.FAKE2_TRIP_ID)));
        open.setTotalChargedCents(300L);
        stored(open);
        assertLinesElsewhere(open);
        final Payment payment = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.RECORDED);
        payment.setAllocations(List.of(new Payment.Allocation(elsewhere.getId(), 300L, FakeData.FAKE2_TRIP_ID)));
        payment.setTotalChargedCents(300L);
        payment.setCaptureId(payment.getOrderRef());
        payment.setTxIds(new PaymentRecorder().record(payment, "CFPW", "Stripe").txIds());
        stored(payment);
        assertEquals(ledgerPeople(lookupAs(siteAdmin()).resolve(payment.getPaymentId()).card()),
                List.of(nameOf(elsewhere)), "the second trip's row was written, and a site admin sees it");
        assertLinesElsewhere(payment);
    }

    /**
     * A two-trip payment not recorded yet: the first trip's finance admin, shown their own credit, reads "nothing
     * recorded yet", which is true of their trip too; the other trip's credit being hidden does not change it.
     */
    @Test
    public void anUnrecordedPaymentWithACreditHereIsStillNotYetRecorded() throws IOException {
        final Payment open = row(ProcessorType.STRIPE, "pi_" + TestPeople.unique(), Payment.Status.CREATED);
        open.setAllocations(List.of(new Payment.Allocation(payer.getId(), 101L),
                new Payment.Allocation(onSecondTrip.getId(), 202L, FakeData.FAKE2_TRIP_ID)));
        open.setTotalChargedCents(303L);
        stored(open);
        final PaymentLookup.Card card = lookupAs(financeAdminOf(FakeData.FAKE_TRIP_ID))
                .resolve(open.getPaymentId()).card();
        assertEquals(names(card), List.of(nameOf(payer)));
        assertEquals(card.ledger().sub(), "Not yet");
        assertTrue(card.ledger().emptyText().startsWith("Nothing recorded yet"), card.ledger().emptyText());
    }

    private void assertLinesElsewhere(final Payment payment) {
        final PaymentLookup.Card card = lookupAs(financeAdminOf(FakeData.FAKE_TRIP_ID))
                .resolve(payment.getPaymentId()).card();
        assertNotNull(card, "the payment's own trip admits its finance admin");
        assertTrue(card.who().credits().isEmpty(), card.who().credits().toString());
        assertTrue(card.ledger().lines().isEmpty(), card.ledger().lines().toString());
        assertEquals(card.ledger().summary(), "No lines");
        assertEquals(card.ledger().sub(), "This payment's lines are on trips you do not manage.");
        assertEquals(card.ledger().emptyText(), "This payment's lines are on trips you do not manage.");
    }

    /** The payment as {@code caller} finds it by {@code query}: the header and the money stay the whole charge. */
    private PaymentLookup.Card twoTripCard(final Caller caller, final String query) {
        final PaymentLookup.Card card = lookupAs(caller).resolve(query).card();
        assertNotNull(card, query);
        assertEquals(card.header().paymentId(), twoTrips.getPaymentId());
        assertEquals(card.header().amount(), "$3.03");
        assertEquals(card.money().credit(), "$3.03");
        return card;
    }

    private static Caller financeAdminOf(final String tripId) {
        return caller(Person.Id.newInstance(), false, grants(Map.of(PrivilegeCommands.TRIP_FIN_ADMIN, tripId)));
    }

    private static List<String> names(final PaymentLookup.Card card) {
        return card.who().credits().stream().map(PaymentLookup.Credit::name).toList();
    }

    /** Whose ledger rows the card lists: the payer's is the first trip's, the other person's the second's. */
    private static List<String> ledgerPeople(final PaymentLookup.Card card) {
        return card.ledger().lines().stream().map(PaymentLookup.LedgerLine::person).toList();
    }

    private static String nameOf(final Person person) {
        return (person.getPreferredName() + " " + person.getLast()).trim();
    }

    // ------------------------------------------------------------------ recent lookups

    @Test
    public void theRecentListKeepsFiveIdsNewestFirstAndRechecksAccess() {
        final PaymentLookup lookup = lookupAs(siteAdmin());
        List<String> recent = lookup.remembered(null, null);
        assertTrue(recent.isEmpty());
        for (final Payment payment : List.of(recorded, stripe, paypal, store, dryRun, recorded, stripe)) {
            recent = lookup.remembered(recent, lookup.resolve(payment.getPaymentId()));
        }
        recent = lookup.remembered(recent, lookup.resolve("pi_missing"));
        assertEquals(recent, List.of(stripe.getPaymentId(), recorded.getPaymentId(), dryRun.getPaymentId(),
                store.getPaymentId(), paypal.getPaymentId()));
        assertEquals(lookup.recent(recent).size(), 5);
        assertTrue(lookup.recent(recent).get(0).label().contains(" from "), lookup.recent(recent).get(0).label());
        assertTrue(lookup.recent(null).isEmpty());
        final Caller finance = caller(Person.Id.newInstance(), false,
                grants(Map.of(PrivilegeCommands.TRIP_FIN_ADMIN, FakeData.FAKE_TRIP_ID)));
        assertEquals(lookupAs(finance).recent(recent).stream().map(PaymentLookup.Recent::paymentId).toList(),
                List.of(stripe.getPaymentId(), recorded.getPaymentId(), dryRun.getPaymentId(), paypal.getPaymentId()),
                "the store order's row drops for a trip's finance admin");
    }

    // ------------------------------------------------------------------ helpers

    private static String found(final PaymentLookup lookup, final String query) {
        final PaymentLookup.Result result = lookup.resolve(query);
        assertTrue(result.found(), query);
        return result.card().header().paymentId();
    }

    private static PaymentLookup.Header header(final PaymentLookup lookup, final String query) {
        return lookup.resolve(query).card().header();
    }

    /** {@code n} upper-case letters and digits, unique to this run. */
    private static String upperAlnum(final int n) {
        final String raw = (TestPeople.unique() + TestPeople.unique()).toUpperCase().replaceAll("[^0-9A-Z]", "");
        return raw.substring(raw.length() - n);
    }

    /** The shape of a PayPal order or capture id: 17 upper-case letters and digits. */
    private static String paypalId() {
        return upperAlnum(17);
    }

    private static Trip trip() {
        return DAO.getInstance().getTrip(FakeData.FAKE_TRIP_ID, Cached.NO).orElseThrow();
    }

    private Payment row(final ProcessorType type, final String orderRef, final Payment.Status status) {
        final Payment payment = Payment.builder().tripId(FakeData.FAKE_TRIP_ID).orgId(FakeData.CFPW_ORG_ID)
                .payerId(payer.getId()).processorType(type).orderRef(orderRef)
                .allocations(List.of(new Payment.Allocation(payer.getId(), 101L))).feesPaidBy(FeesPaidBy.PAYER)
                .totalChargedCents(101L).capturedGrossCents(status == Payment.Status.CAPTURED ? 100L : 101L)
                .status(status).createdAt(LocalDateTime.now()).build();
        payment.setTestKeys(false);
        return payment;
    }

    private static Payment stored(final Payment payment) throws IOException {
        assertTrue(DAO.getInstance().createPayment(payment));
        return payment;
    }

    private static Caller siteAdmin() {
        return TestCallers.siteAdmin();
    }

    private static Caller caller(final Person.Id id, final boolean siteAdmin, final PrivilegeCommands privs) {
        return new Caller(id, siteAdmin, new AuditActor(id.getValue() + "@example.com", id.getValue()), privs);
    }

    /** A privilege store answering yes exactly to the named base in the named scope. */
    private static PrivilegeCommands grants(final Map<String, String> held) {
        final PrivilegeCommands privs = Mockito.mock(PrivilegeCommands.class);
        Mockito.when(privs.check(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenAnswer(ask -> held.containsKey(ask.getArgument(0, String.class))
                        && held.get(ask.getArgument(0, String.class)).equals(ask.getArgument(1)));
        return privs;
    }

    private PaymentLookup lookupAs(final Caller caller) {
        return new PaymentLookup(() -> caller, commands(caller, NO_PROCESSOR), new AuditCommands());
    }

    private static PaymentCommands commands(final Caller caller,
            final BiFunction<PaymentProcessorConfig, Boolean, PaymentProcessor> processors) {
        final Supplier<Caller> source = () -> caller;
        final PaymentMailer mailer = Mockito.mock(PaymentMailer.class);
        return new PaymentCommands(source, new OrgCommands(source), new AuditCommands(), new PaymentRecorder(),
                processors, () -> mailer);
    }
}
