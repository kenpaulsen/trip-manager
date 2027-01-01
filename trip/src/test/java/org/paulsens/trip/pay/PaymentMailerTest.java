package org.paulsens.trip.pay;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.action.OrgCommands;
import org.paulsens.trip.action.TestMail;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPaymentConfig;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class PaymentMailerTest {

    @Test
    public void sendsThroughTheEffectiveConfigWithTheOrgBcc() {
        final MailCommands mail = TestMail.accepting();
        final Person payer = person("Joe", "joe@example.com");
        final PaymentMailer mailer = new PaymentMailer(mail, id -> payer);

        final TripPaymentConfig effective = TripPaymentConfig.builder()
                .confirmationTemplateId("payment-confirmation")
                .mailFrom("CFPW <no-reply@unitetrip.com>").replyTo("info@x.org").bcc("books@x.org")
                .build();
        assertTrue(mailer.sendConfirmation(payment(payer), trip(), effective, "CFPW", "PayPal",
                "notify@x.org", AuditActor.system()));

        final ArgumentCaptor<String> bcc = ArgumentCaptor.forClass(String.class);
        Mockito.verify(mail).sendManagedTemplateForOrg(ArgumentMatchers.eq("payment-confirmation"),
                ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.anyMap(), ArgumentMatchers.eq("joe@example.com"),
                ArgumentMatchers.eq("CFPW <no-reply@unitetrip.com>"), ArgumentMatchers.eq("info@x.org"),
                bcc.capture(), ArgumentMatchers.any());
        assertEquals(bcc.getValue(), "books@x.org,notify@x.org",
                "The org copy and the site notification ride as bcc");
    }

    /** The bank verification mail links the payment's own page and says by when, in the payer's language. */
    @Test
    public void theBankVerifyMailLinksThePaymentAndSaysByWhen() {
        final MailCommands mail = TestMail.accepting();
        final Person payer = person("Joe", "joe@example.com");
        final PaymentMailer mailer = new PaymentMailer(mail, id -> payer);
        final TripPaymentConfig effective = TripPaymentConfig.builder()
                .mailFrom("CFPW <no-reply@unitetrip.com>").bcc("books@x.org").build();
        final Payment payment = payment(payer);
        payment.setDepositsBy(java.time.LocalDate.of(2027, 3, 5));

        assertTrue(mailer.sendBankVerify(payment, trip(), effective, "CFPW", "Stripe",
                "https://cfpw.example.org/trip/payment.jsf?trip=golden&payment=p1", AuditActor.system()));
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<java.util.Map<String, Object>> values = ArgumentCaptor.forClass(java.util.Map.class);
        Mockito.verify(mail).sendManagedTemplateForOrg(ArgumentMatchers.eq("bank-verify"),
                ArgumentMatchers.any(), ArgumentMatchers.any(), values.capture(),
                ArgumentMatchers.eq("joe@example.com"),
                ArgumentMatchers.eq("CFPW <no-reply@unitetrip.com>"), ArgumentMatchers.any(),
                ArgumentMatchers.isNull(), ArgumentMatchers.any());
        assertEquals(values.getValue().get("verifyUrl"),
                "https://cfpw.example.org/trip/payment.jsf?trip=golden&payment=p1");
        assertEquals(values.getValue().get("verifyByNote"), "Please do this by March 15, 2027; after that the "
                + "payment is canceled and you would need to pay again.", "the deposit arrives Mar 5: ten days on");

        // The question asked is the payer's own language, and the send uses the answer: a Spanish reader on a trip
        // whose organization offers Spanish gets Spanish only when that version is written, else English throughout.
        DAO.getInstance();
        FakeData.addFakeData();
        final Trip spanishTrip = trip();
        spanishTrip.setOrgId(FakeData.BETA_ORG_ID);
        payer.setLanguage("es");
        final Locale spanish = ReaderLanguage.of(payer, spanishTrip);
        assertEquals(spanish.getLanguage(), "es", "Beta offers Spanish");
        final ArgumentCaptor<Locale> sentIn = ArgumentCaptor.forClass(Locale.class);
        Mockito.when(mail.writtenLocale(ArgumentMatchers.eq("bank-verify"), ArgumentMatchers.any(),
                ArgumentMatchers.eq(spanish))).thenReturn(spanish);
        assertTrue(mailer.sendBankVerify(payment, spanishTrip, effective, "CFPW", "Stripe", "u", AuditActor.system()));
        Mockito.verify(mail, Mockito.times(2)).sendManagedTemplateForOrg(ArgumentMatchers.eq("bank-verify"),
                ArgumentMatchers.any(), sentIn.capture(), values.capture(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        assertEquals(sentIn.getValue(), spanish, "the Spanish version is asked for");
        assertTrue(values.getValue().get("verifyByNote").toString().contains("15 de marzo de 2027"),
                String.valueOf(values.getValue().get("verifyByNote")));

        Mockito.when(mail.writtenLocale(ArgumentMatchers.eq("bank-verify"), ArgumentMatchers.any(),
                ArgumentMatchers.eq(spanish))).thenReturn(Locale.ENGLISH);
        assertTrue(mailer.sendBankVerify(payment, spanishTrip, effective, "CFPW", "Stripe", "u", AuditActor.system()));
        Mockito.verify(mail, Mockito.times(3)).sendManagedTemplateForOrg(ArgumentMatchers.eq("bank-verify"),
                ArgumentMatchers.any(), sentIn.capture(), values.capture(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        assertEquals(sentIn.getValue(), Locale.ENGLISH, "no Spanish version yet: the English row");
        assertTrue(values.getValue().get("verifyByNote").toString().startsWith("Please do this by March 15, 2027"),
                "and its sentence in English too");

        payment.setDepositsBy(null);
        assertTrue(mailer.sendBankVerify(payment, trip(), effective, "CFPW", "Stripe", "u", AuditActor.system()));
        assertFalse(mailer.sendBankVerify(payment, trip(), TripPaymentConfig.builder().build(), "CFPW", "Stripe",
                "u", AuditActor.system()), "no From = unsendable, quietly");
        assertFalse(new PaymentMailer(mail, id -> null).sendBankVerify(payment, trip(), effective, "CFPW",
                "Stripe", "u", AuditActor.system()), "no payer = unsendable, quietly");
    }

    @Test
    public void theFailureNoticeUsesTheFixedStarterAndCarriesTheReason() {
        final MailCommands mail = TestMail.accepting();
        final Person payer = person("Joe", "joe@example.com");
        final PaymentMailer mailer = new PaymentMailer(mail, id -> payer);
        final TripPaymentConfig effective = TripPaymentConfig.builder()
                .mailFrom("CFPW <no-reply@unitetrip.com>").bcc("books@x.org").build();

        assertTrue(mailer.sendPaymentFailed(payment(payer), trip(), effective, "CFPW", "Stripe",
                "the bank returned the debit", "notify@x.org", AuditActor.system()));
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<java.util.Map<String, Object>> values = ArgumentCaptor.forClass(java.util.Map.class);
        Mockito.verify(mail).sendManagedTemplateForOrg(ArgumentMatchers.eq("payment-failed"),
                ArgumentMatchers.any(), ArgumentMatchers.any(), values.capture(),
                ArgumentMatchers.eq("joe@example.com"),
                ArgumentMatchers.eq("CFPW <no-reply@unitetrip.com>"), ArgumentMatchers.any(),
                ArgumentMatchers.eq("books@x.org,notify@x.org"), ArgumentMatchers.any());
        assertEquals(values.getValue().get("failureReason"), "the bank returned the debit");
        assertEquals(values.getValue().get("processorName"), "Stripe");

        assertFalse(mailer.sendPaymentFailed(payment(payer), trip(), TripPaymentConfig.builder().build(),
                "CFPW", "Stripe", "x", null, AuditActor.system()), "no From = unsendable, quietly");
        assertFalse(new PaymentMailer(mail, id -> null).sendPaymentFailed(payment(payer), trip(), effective,
                "CFPW", "Stripe", "x", null, AuditActor.system()), "no payer = unsendable, quietly");
    }

    /**
     * Whose confirmation copy goes out: the PAYMENT's own organization. A capture is confirmed wherever the
     * processor calls back -- often on a background thread with no host at all -- so the org must come from
     * the row, never from the request's site. A legacy org-less payment falls back to its trip's.
     */
    @Test
    public void theOrganizationThreadedIntoTheSendComesFromThePayment() {
        final MailCommands mail = TestMail.accepting();
        final Person payer = person("Joe", "joe@example.com");
        final Payment ownedPayment = payment(payer);
        ownedPayment.setOrgId("org-of-the-payment");
        final TripPaymentConfig effective = TripPaymentConfig.builder()
                .confirmationTemplateId("payment-confirmation").mailFrom("x <y@unitetrip.com>").build();

        assertTrue(new PaymentMailer(mail, id -> payer).sendConfirmation(ownedPayment, trip(), effective,
                "CFPW", "PayPal", null, AuditActor.system()));
        Mockito.verify(mail).sendManagedTemplateForOrg(ArgumentMatchers.anyString(),
                ArgumentMatchers.eq("org-of-the-payment"), ArgumentMatchers.any(), ArgumentMatchers.anyMap(),
                ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());

        final Trip owned = trip();
        owned.setOrgId("org-of-the-trip");
        assertEquals(PaymentMailer.orgOf(payment(payer), owned), "org-of-the-trip",
                "a payment written before payments carried an org falls back to its trip's");
        assertEquals(PaymentMailer.orgOf(ownedPayment, owned), "org-of-the-payment", "the payment wins");
        assertNull(PaymentMailer.orgOf(payment(payer), trip()), "org-less both ways: the shared copy");
        assertNull(PaymentMailer.orgOf(payment(payer), null));
    }

    /**
     * A From the trip's organization may not send from (stored before a move to another organization was
     * checked, or on a domain that stopped being the org's) is never used: the send falls back to the site's
     * payment From, which is on a shared domain.
     */
    @Test
    public void aFromTheTripsOrganizationMayNotUseFallsBackToTheSites() {
        DAO.getInstance();
        final MailCommands mail = TestMail.accepting();
        final Person payer = person("Joe", "joe@example.com");
        final PaymentMailer mailer = new PaymentMailer(mail, id -> payer);
        final Trip moved = trip();
        moved.setOrgId(FakeData.BETA_ORG_ID);
        final String tenants = "CFPW <no-reply@centerforpeacewest.com>";
        final TripPaymentConfig carried = TripPaymentConfig.builder()
                .confirmationTemplateId("payment-confirmation").mailFrom(tenants).build();

        final String fallback = mailer.fromFor(moved, carried);
        assertFalse(fallback.contains("centerforpeacewest.com"), "never another tenant's domain: " + fallback);
        assertTrue(new OrgCommands().isOrgFromSendable(null, fallback), "the site's From, on a shared domain");
        assertTrue(mailer.sendConfirmation(payment(payer), moved, carried, "Beta", "PayPal", null,
                AuditActor.system()));
        Mockito.verify(mail).sendManagedTemplateForOrg(ArgumentMatchers.anyString(), ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.anyMap(), ArgumentMatchers.anyString(), ArgumentMatchers.eq(fallback),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());

        final TripPaymentConfig shared = TripPaymentConfig.builder().mailFrom("Beta <no-reply@unitetrip.com>").build();
        assertEquals(mailer.fromFor(moved, shared), "Beta <no-reply@unitetrip.com>", "a sendable From is kept");
        assertEquals(mailer.fromFor(null, shared), "Beta <no-reply@unitetrip.com>", "no trip: the site's domains");
        assertNull(mailer.fromFor(moved, TripPaymentConfig.builder().build()), "no From stays no From");
    }

    /**
     * The fallback is the ladder minus the trip's own override: the org's default From, while the org may send
     * from it, comes before the site's, so a registrant never gets the org's receipt under the shared brand.
     * An inherited site From the org's allow-list excludes is sent as it is: there is nothing to fall back to.
     */
    @Test
    public void anUnsendableTripFromFallsBackToTheOrgDefaultFirst() throws IOException {
        final Organization acme = Organization.builder().name("Acme " + java.util.UUID.randomUUID()).build();
        acme.getPaymentDefaults().setMailFrom("Acme <pay@example.com>");
        assertTrue(DAO.getInstance().saveOrganization(acme));
        final Trip trip = trip();
        trip.setOrgId(acme.getId().getValue());
        final PaymentMailer mailer = new PaymentMailer(Mockito.mock(MailCommands.class), id -> null);
        final TripPaymentConfig stale = TripPaymentConfig.builder()
                .mailFrom("CFPW <no-reply@centerforpeacewest.com>").build();
        assertEquals(mailer.fromFor(trip, stale), "Acme <pay@example.com>", "the org's default, not the site's");

        acme.getPaymentDefaults().setMailFrom(null);
        acme.setMailDomains(List.of("unitetrip.com"));
        assertTrue(DAO.getInstance().saveOrganization(acme));
        final String site = new OrgCommands().inheritedPaymentFrom(null);
        assertFalse(new OrgCommands().isOrgFromSendable(acme.getId().getValue(), site), "the premise");
        assertEquals(mailer.fromFor(trip, TripPaymentConfig.builder().mailFrom(site).build()), site,
                "the inherited From is what is sent");
    }

    /**
     * An organization with no payment default inherits its own sending address (its alias here) before the site's
     * payment From: the dialog's Inherit label, the From composer's seed and the receipts all name that one address.
     */
    @Test
    public void anOrgWithNoPaymentDefaultInheritsItsSendingAddressEverywhere() throws IOException {
        final String slug = "rcpt" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        final Organization acme = Organization.builder().name("Acme Receipts").build();
        acme.setSlug(slug);
        assertTrue(DAO.getInstance().saveOrganization(acme));
        final Trip trip = trip();
        trip.setOrgId(acme.getId().getValue());
        final OrgCommands orgs = new OrgCommands();
        final String own = "Acme Receipts <" + slug + "@unitetrip.com>";
        assertNull(acme.getPaymentDefaults().getMailFrom(), "premise: no payment default");
        assertEquals(orgs.sendablePaymentFrom(trip, orgs.inheritedPaymentConfig(trip)), own, "the Inherit label");
        assertEquals(orgs.paymentFromSeed(trip), own, "the From composer's seed");
        final PaymentMailer mailer = new PaymentMailer(Mockito.mock(MailCommands.class), id -> null);
        assertEquals(mailer.fromFor(trip, orgs.effectivePaymentConfig(trip)), own, "what receipts go out from");
    }

    @Test
    public void refusalsAreQuietAndNeverThrow() {
        final MailCommands mail = Mockito.mock(MailCommands.class);
        final Person noAddress = person("Nobody", null);
        final PaymentMailer mailer = new PaymentMailer(mail, id -> noAddress);
        final TripPaymentConfig effective = TripPaymentConfig.builder()
                .confirmationTemplateId("payment-confirmation").mailFrom("x <y@unitetrip.com>").build();

        assertFalse(mailer.sendConfirmation(payment(noAddress), trip(), effective, "CFPW", "PayPal",
                null, AuditActor.system()), "No payer address, no send");
        assertFalse(new PaymentMailer(mail, id -> null).sendConfirmation(payment(noAddress), trip(),
                effective, "CFPW", "PayPal", null, AuditActor.system()));
        assertFalse(mailer.sendConfirmation(payment(person("Joe", "j@x.org")), trip(),
                TripPaymentConfig.builder().build(), "CFPW", "PayPal", null, AuditActor.system()),
                "Unconfigured template/from refuses");
        Mockito.verifyNoInteractions(mail);
    }

    @Test
    public void tokenValuesMatchTheWorkedExample() {
        final Person joe = person("Joe", "joe@example.com");
        final PaymentMailer mailer = new PaymentMailer(Mockito.mock(MailCommands.class), id -> joe);
        final TripPaymentConfig effective = TripPaymentConfig.builder()
                .extraTokens(Map.of("officePhone", "555-1212")).build();

        final Map<String, Object> values =
                mailer.values(payment(joe), trip(), effective, joe, "CFPW", "PayPal");
        assertEquals(values.get("payerName"), "Joe Tester");
        assertEquals(values.get("tripTitle"), "Golden Trip");
        assertEquals(values.get("totalPaid"), "$2,500.00");
        assertEquals(values.get("donationAmount"), "$1,000.00");
        assertEquals(values.get("donationNote"), "Thank you for your donation of $1,000.00 to CFPW!");
        assertEquals(values.get("feeNote"), "Includes a $75.00 PayPal fee on the trip portion.");
        assertEquals(values.get("captureId"), "123447384");
        assertEquals(values.get("paymentDate"), "June 9, 2026, 10:00 AM UTC",
                "a time, in the one zone a mail can name for every reader");
        // A check received on a day has no time: its stored capture is that day's midnight, never "12:00 AM UTC".
        final Payment check = payment(joe);
        check.setProcessorType(ProcessorType.OFFLINE);
        check.setCapturedAt(LocalDateTime.of(2026, 12, 5, 0, 0));
        check.setOffline(new Payment.OfflineReceipt("CHECK", "1234", java.time.LocalDate.of(2026, 12, 5)));
        assertEquals(PaymentMailer.paymentDate(check, Locale.ENGLISH), "December 5, 2026");
        // A free order placed at 7:30 PM in California on Dec 4 is captured at 03:30 UTC on Dec 5: nobody chose
        // that UTC date, so the receipt prints the labeled moment, never a bare "December 5, 2026".
        final Payment free = payment(joe);
        free.setProcessorType(ProcessorType.OFFLINE);
        free.setCapturedAt(LocalDateTime.of(2026, 12, 5, 3, 30));
        free.setOffline(new Payment.OfflineReceipt(Payment.OfflineReceipt.FREE, null,
                java.time.LocalDate.of(2026, 12, 5)));
        assertEquals(PaymentMailer.paymentDate(free, Locale.ENGLISH), "December 5, 2026, 3:30 AM UTC");
        check.setCapturedAt(null);
        assertEquals(PaymentMailer.paymentDate(check, Locale.ENGLISH), "December 5, 2026",
                "a dated receipt with no capture yet still has its date");
        check.setProcessorType(null);
        check.setOffline(null);
        assertEquals(PaymentMailer.paymentDate(check, Locale.ENGLISH), "", "not captured yet");
        assertEquals(values.get("officePhone"), "555-1212", "Extra tokens merge in");
        final MailTemplates.Raw block = (MailTemplates.Raw) values.get("amountsBlock");
        assertTrue(block.html().contains("Joe Tester: $475.00"), block.html());

        // Org-pays variant flips the fee wording; no donation drops its note.
        final Payment orgPays = payment(joe);
        orgPays.setFeesPaidBy(FeesPaidBy.ORGANIZATION);
        orgPays.setDonationCents(0L);
        final Map<String, Object> orgValues =
                mailer.values(orgPays, trip(), effective, joe, "CFPW", "PayPal");
        assertEquals(orgValues.get("feeNote"), "CFPW covered the PayPal processing fee.");
        assertEquals(orgValues.get("donationNote"), "");

        // "Paid with" (S4) leads the fee sentence, in the token every installed confirmation already prints.
        final Payment card = payment(joe);
        card.setPaidBy(new Payment.PaidBy("card", "visa", "4242", null, null));
        assertEquals(mailer.values(card, trip(), effective, joe, "CFPW", "Stripe").get("feeNote"),
                "Paid with Visa ending in 4242. Includes a $75.00 Stripe fee on the trip portion.");
        orgPays.setPaidBy(Payment.PaidBy.ofType("klarna"));
        orgPays.setCreditFeeCents(0L);
        assertEquals(mailer.values(orgPays, trip(), effective, joe, "CFPW", "Stripe").get("feeNote"),
                "Paid with Klarna.", "alone when there is no fee sentence");
    }

    /**
     * A payment the processor's fee shortened (docs/payments.md, "A fee higher than quoted is the payer's") says on
     * its receipt what it actually credited: each person's credited amount, the fee actually taken and by how much
     * it was over the estimate, and the balance the short credit leaves owing on a registration.
     */
    @Test
    public void aShortCreditIsWhatTheReceiptLists() {
        final Person joe = person("Joe", "joe@example.com");
        final Person ann = person("Ann", "ann@example.com");
        final Map<org.paulsens.trip.model.Person.Id, Person> people = Map.of(joe.getId(), joe, ann.getId(), ann);
        final PaymentMailer mailer = new PaymentMailer(Mockito.mock(MailCommands.class), people::get);
        final Payment payment = payment(joe);
        payment.setAllocations(List.of(new Payment.Allocation(joe.getId(), 10000L),
                new Payment.Allocation(ann.getId(), 20000L)));
        payment.setFeeShortfallCents(300L);
        final Map<String, Object> values = mailer.values(payment, trip(), TripPaymentConfig.builder().build(), joe,
                "CFPW", "Stripe");
        assertEquals(((MailTemplates.Raw) values.get("amountsBlock")).html(),
                "<ul><li>Joe Tester: $99.00</li><li>Ann Tester: $198.00</li></ul>",
                "what each ledger row holds, the $3.00 split by the credits");
        assertEquals(values.get("feeNote"), "The Stripe fee on the trip portion was $78.00, $3.00 more than the "
                + "$75.00 estimated in your total, so $3.00 less was credited.");

        // A bank total the trip covers the fee of, paid some other way: no fee was quoted, so no "estimated" one.
        final Payment covered = payment(joe);
        covered.setBankFeeCovered(Boolean.TRUE);
        covered.setPricedForMethod("us_bank_account");
        covered.setFeeShortfallCents(72L);
        assertEquals(mailer.values(covered, trip(), TripPaymentConfig.builder().build(), joe, "CFPW", "Stripe")
                .get("feeNote"), "CFPW covers only the fee of a payment from a bank account: this payment was made "
                + "another way, and its Stripe fee was $0.72 more, so $0.72 less was credited.");

        // A registration paid in full as entered still owes what the shortfall took.
        payment.setCheckout(new org.paulsens.trip.model.PendingParty("party", joe.getId(), List.of(
                row(joe, org.paulsens.trip.model.Registration.Status.CONFIRMED, null, 10000L, null),
                row(ann, org.paulsens.trip.model.Registration.Status.CONFIRMED, null, 20000L, null)), null, null));
        assertEquals(PaymentMailer.balanceNote(payment, null, payment.getCheckout().getRows(), Locale.ENGLISH),
                " A balance of $3.00 remains on your trip account; pay it from the trip's Pay page.");
        payment.setFeeShortfallCents(null);
        assertEquals(PaymentMailer.balanceNote(payment, null, payment.getCheckout().getRows(), Locale.ENGLISH), "",
                "paid in full without one");
    }

    /** A payment for several trips lists each trip's title with its amounts, the payment's own trip first. */
    @Test
    public void aPaymentForSeveralTripsListsTheAmountsByTrip() {
        FakeData.reseed();
        final Person joe = person("Joe", "joe@example.com");
        final PaymentMailer mailer = new PaymentMailer(Mockito.mock(MailCommands.class), id -> joe);
        final Payment payment = payment(joe);
        payment.setTripId(FakeData.FAKE_TRIP_ID);
        payment.setAllocations(List.of(new Payment.Allocation(joe.getId(), 1000L),
                new Payment.Allocation(joe.getId(), 5000L, FakeData.FAKE2_TRIP_ID)));
        final String ownTitle = org.paulsens.trip.dynamo.DAO.getInstance()
                .getTrip(FakeData.FAKE_TRIP_ID, org.paulsens.trip.cache.Cached.YES).orElseThrow().getTitle();
        final MailTemplates.Raw block = (MailTemplates.Raw) mailer
                .values(payment, trip(), TripPaymentConfig.builder().build(), joe, "CFPW", "Stripe")
                .get("amountsBlock");
        assertEquals(block.html(), "<ul><li>" + MailTemplates.escape(ownTitle) + "<ul><li>Joe Tester: $10.00</li>"
                + "</ul></li><li>Summer Demo Trip<ul><li>Joe Tester: $50.00</li></ul></li></ul>");

        // Another trip alone is still named: the payer must not read it as a payment for the page's trip.
        payment.setAllocations(List.of(new Payment.Allocation(joe.getId(), 5000L, FakeData.FAKE2_TRIP_ID)));
        final MailTemplates.Raw other = (MailTemplates.Raw) mailer
                .values(payment, trip(), TripPaymentConfig.builder().build(), joe, "CFPW", "Stripe")
                .get("amountsBlock");
        assertEquals(other.html(), "<ul><li>Summer Demo Trip<ul><li>Joe Tester: $50.00</li></ul></li></ul>");
    }

    @Test
    public void bccCombinationsAndNameFallbacksHold() {
        final MailCommands mail = TestMail.accepting();
        final Person payer = person("Joe", "joe@example.com");
        final PaymentMailer mailer = new PaymentMailer(mail,
                id -> id.equals(payer.getId()) ? payer : null);
        final TripPaymentConfig noBcc = TripPaymentConfig.builder()
                .confirmationTemplateId("payment-confirmation").mailFrom("x <y@unitetrip.com>").build();

        final ArgumentCaptor<String> bcc = ArgumentCaptor.forClass(String.class);
        assertTrue(mailer.sendConfirmation(payment(payer), trip(), noBcc, "CFPW", "PayPal",
                "notify@x.org", AuditActor.system()));
        assertTrue(mailer.sendConfirmation(payment(payer), trip(), noBcc, "CFPW", "PayPal",
                null, AuditActor.system()));
        Mockito.verify(mail, Mockito.times(2)).sendManagedTemplateForOrg(ArgumentMatchers.anyString(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyMap(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.any(), bcc.capture(),
                ArgumentMatchers.any());
        assertEquals(bcc.getAllValues().get(0), "notify@x.org", "Notify alone still rides as bcc");
        assertEquals(bcc.getAllValues().get(1), null, "No bcc at all is fine");

        // A name the resolver cannot answer falls back to the id rather than dying.
        final Payment withStranger = payment(payer);
        withStranger.getAllocations().add(new Payment.Allocation(Person.Id.from("ghost-1"), 100L));
        final MailTemplates.Raw block = (MailTemplates.Raw) mailer
                .values(withStranger, trip(), noBcc, payer, "CFPW", "PayPal").get("amountsBlock");
        assertTrue(block.html().contains("ghost-1"), block.html());
    }

    /** A checkout's confirmation lists each registrant with type, price, status and (when confirmed) ticket. */
    @Test
    public void aCheckoutConfirmationListsEveryRegistrant() {
        final MailCommands mail = TestMail.accepting();
        final Person payer = person("Ann", "ann@example.com");
        final Person kid = person("Kid", "kid@example.com");
        final java.util.Map<org.paulsens.trip.model.Person.Id, Person> people =
                java.util.Map.of(payer.getId(), payer, kid.getId(), kid);
        final PaymentMailer mailer = new PaymentMailer(mail, people::get);
        final Payment payment = payment(payer);
        payment.setCheckout(new org.paulsens.trip.model.PendingParty("party", payer.getId(), List.of(
                row(payer, org.paulsens.trip.model.Registration.Status.CONFIRMED, "Full weekend", 15000L, "ABCDEFGH"),
                row(kid, org.paulsens.trip.model.Registration.Status.PENDING, null, 5000L, null)), null, null));
        final Trip trip = trip();
        trip.setStartDate(LocalDateTime.of(2027, 3, 5, 8, 0));
        trip.setEndDate(LocalDateTime.of(2027, 3, 7, 17, 0));
        final TripPaymentConfig effective = TripPaymentConfig.builder().mailFrom("CFPW <no-reply@unitetrip.com>")
                .build();

        assertTrue(mailer.sendCheckoutConfirmation(payment, trip, effective, "CFPW", "PayPal", "office@x.org",
                AuditActor.system()));
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<java.util.Map<String, Object>> values = ArgumentCaptor.forClass(java.util.Map.class);
        Mockito.verify(mail).sendManagedTemplateForOrg(ArgumentMatchers.eq("checkout-confirmation"),
                ArgumentMatchers.any(), ArgumentMatchers.any(), values.capture(),
                ArgumentMatchers.eq("ann@example.com"),
                ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.eq("office@x.org"),
                ArgumentMatchers.any());
        final String block = ((MailTemplates.Raw) values.getValue().get("registrantsBlock")).html();
        assertTrue(block.contains("Ann Tester</b>: Full weekend, $150.00 (Confirmed)"), block);
        assertTrue(block.contains("ticket <a href=\"https://") && block.contains(
                "/trip/ticket.jsf?trip=golden&amp;t=ABCDEFGH\"><b>ABCD-EFGH</b></a>"),
                "the code links to the ticket page, the QR check-in scans: " + block);
        assertEquals(PaymentMailer.ticketLink(null, "ABCDEFGH", Locale.ENGLISH), "ticket <b>ABCD-EFGH</b>",
                "no trip, no link");
        assertTrue(block.contains("Kid Tester</b>: Registered, $50.00 (Pending)"), block);
        assertTrue(values.getValue().get("statusNote").toString().contains("awaiting confirmation"),
                "one registrant still waits for approval");
        assertEquals(values.getValue().get("tripDates"), "March 5, 2027 to March 7, 2027");
        assertEquals(values.getValue().get("paymentMethod"), "PayPal");

        // A deposit (or a partial offline payment) credited less than the prices: the status note says what is
        // left, with the policy's due date, so an installed template needs no new token.
        payment.setAllocations(List.of(new Payment.Allocation(payer.getId(), 5000L)));
        trip.getCheckout().setDepositCents(5000L);
        trip.getCheckout().setBalanceDueOn(java.time.LocalDate.of(2027, 3, 1));
        assertEquals(PaymentMailer.balanceNote(payment, trip, payment.getCheckout().getRows(), Locale.ENGLISH),
                " A balance of $150.00 remains on your trip account, due by March 1, 2027; pay it from the trip's"
                        + " Pay page.");
        assertEquals(PaymentMailer.balanceNote(payment, null, payment.getCheckout().getRows(), Locale.ENGLISH),
                " A balance of $150.00 remains on your trip account; pay it from the trip's Pay page.");
        assertTrue(mailer.checkoutValues(payment, trip, "PayPal", Locale.ENGLISH).get("statusNote").toString()
                .endsWith("due by March 1, 2027; pay it from the trip's Pay page."));
        // The same balance on a conference is the conference's ("A trip's kind"), in the payer's language.
        trip.setKind(org.paulsens.trip.model.TripKind.CONFERENCE);
        assertEquals(PaymentMailer.balanceNote(payment, trip, payment.getCheckout().getRows(), Locale.ENGLISH),
                " A balance of $150.00 remains on your conference account, due by March 1, 2027; pay it from the"
                        + " conference's Pay page.");
        assertTrue(PaymentMailer.balanceNote(payment, trip, payment.getCheckout().getRows(), Locale.of("es"))
                .startsWith(" Queda un saldo de $150.00 en tu cuenta de la conferencia, con vencimiento el "));
        trip.setKind(org.paulsens.trip.model.TripKind.PILGRIMAGE);
        payment.setAllocations(List.of(new Payment.Allocation(payer.getId(), 20000L)));
        assertEquals(PaymentMailer.balanceNote(payment, trip, payment.getCheckout().getRows(), Locale.ENGLISH), "",
                "paid in full");

        payment.setTotalChargedCents(0L);
        assertEquals(mailer.checkoutValues(payment, trip, "Offline payment", Locale.ENGLISH).get("paymentMethod"),
                "no charge");
        assertEquals(mailer.checkoutValues(payment, null, "x", Locale.ENGLISH).get("tripDates"), "");
        assertFalse(mailer.sendCheckoutConfirmation(payment, trip, TripPaymentConfig.builder().build(), "CFPW",
                "PayPal", null, AuditActor.system()), "no From = unsendable, quietly");
        assertFalse(new PaymentMailer(mail, id -> null).sendCheckoutConfirmation(payment, trip, effective, "CFPW",
                "PayPal", null, AuditActor.system()), "no payer = unsendable, quietly");
    }

    /**
     * The payer reads the mail, so the values the code writes into it (the notes, the dates, a registrant's
     * status and the ticket's words) are in the payer's language: here a payer with no saved choice on a Spanish
     * trip of Beta Corp's, the seeded site that offers Spanish. Money stays in US format.
     */
    @Test
    public void thePayersLanguageWritesTheValues() {
        DAO.getInstance();
        FakeData.addFakeData();
        final Person payer = person("Ana", "ana@example.com");
        final Person kid = person("Kid", "kid@example.com");
        final Map<Person.Id, Person> people = Map.of(payer.getId(), payer, kid.getId(), kid);
        final PaymentMailer mailer = new PaymentMailer(Mockito.mock(MailCommands.class), people::get);
        final Trip trip = trip();
        trip.setOrgId(FakeData.BETA_ORG_ID);
        trip.setLanguage(org.paulsens.trip.model.Language.Spanish);
        trip.setStartDate(LocalDateTime.of(2027, 3, 5, 8, 0));
        trip.setEndDate(LocalDateTime.of(2027, 3, 7, 17, 0));
        final TripPaymentConfig effective = TripPaymentConfig.builder().build();

        final Map<String, Object> values = mailer.values(payment(payer), trip, effective, payer, "CFPW", "PayPal");
        assertEquals(values.get("donationNote"), "¡Gracias por tu donativo de $1,000.00 a CFPW!");
        assertEquals(values.get("feeNote"), "Incluye una comisión de PayPal de $75.00 sobre la parte del viaje.");
        assertEquals(values.get("paymentDate"), "9 de junio de 2026 a las 10:00 UTC");
        final Payment bank = payment(payer);
        bank.setPaidBy(new Payment.PaidBy("us_bank_account", null, "6789", null, "STRIPE TEST BANK"));
        assertTrue(String.valueOf(mailer.values(bank, trip, effective, payer, "CFPW", "Stripe").get("feeNote"))
                .startsWith("Forma de pago: Cuenta bancaria terminada en 6789 (STRIPE TEST BANK). "),
                "in the payer's language");

        final Payment payment = payment(payer);
        payment.setCheckout(new org.paulsens.trip.model.PendingParty("party", payer.getId(), List.of(
                row(payer, org.paulsens.trip.model.Registration.Status.CONFIRMED, "Fin de semana", 15000L, null),
                row(kid, org.paulsens.trip.model.Registration.Status.PENDING, null, 5000L, null)), null, null));
        final Locale spanish = org.paulsens.trip.model.Language.Spanish.getLocale();
        final Map<String, Object> checkout = mailer.checkoutValues(payment, trip, "PayPal", spanish);
        final String block = ((MailTemplates.Raw) checkout.get("registrantsBlock")).html();
        assertTrue(block.contains("Ana Tester</b>: Fin de semana, $150.00 (Confirmada)"), block);
        assertTrue(block.contains("Kid Tester</b>: Inscrito, $50.00 (Pendiente)"), block);
        assertEquals(checkout.get("tripDates"), "5 de marzo de 2027 a 7 de marzo de 2027");
        assertTrue(checkout.get("statusNote").toString().startsWith("Recibimos tu inscripción"),
                checkout.get("statusNote").toString());
        assertEquals(PaymentMailer.ticketLink(null, "ABCDEFGH", spanish), "entrada <b>ABCD-EFGH</b>");
        assertTrue(PaymentMailer.qrImage("https://x/qr", spanish).contains("alt=\"Código QR para el registro"));
    }

    private static org.paulsens.trip.model.Registration row(final Person person,
            final org.paulsens.trip.model.Registration.Status status, final String type, final long cents,
            final String ticket) {
        final org.paulsens.trip.model.PriceBreakdown breakdown = new org.paulsens.trip.model.PriceBreakdown(null,
                null, cents, type, null);
        return new org.paulsens.trip.model.Registration("golden", person.getId()).withStatus(status)
                .withRegistrationType(type).withPriceBreakdown(breakdown).withTicketCode(ticket);
    }

    /**
     * The PAYER's language picks the template's version (docs/content-templates.md): on Beta Corp's site, which
     * offers English, Spanish and Croatian, a payer who chose Spanish gets the shipped Spanish payment-failed
     * starter, and one who chose English the English row.
     */
    @Test
    public void aSpanishPayerOnBetasSiteGetsTheSpanishVersion() {
        DAO.getInstance();
        FakeData.addFakeData();
        final MailCommands mail = Mockito.spy(new MailCommands());
        Mockito.doReturn(null).when(mail).send(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
        final Person payer = person("Ana", "ana@example.com");
        payer.setLanguage("es");
        final Trip trip = Trip.builder().id("pm-es-" + System.nanoTime()).title("Roma 2027").build();
        trip.setOrgId(FakeData.BETA_ORG_ID);
        final TripPaymentConfig effective = TripPaymentConfig.builder()
                .mailFrom("Beta <no-reply@unitetrip.com>").build();
        final PaymentMailer mailer = new PaymentMailer(mail, id -> payer);

        assertTrue(mailer.sendPaymentFailed(payment(payer), trip, effective, "Beta Corp", "Stripe", "returned",
                null, AuditActor.system()));
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.eq("ana@example.com"),
                ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.eq("Pago no completado - Roma 2027"),
                ArgumentMatchers.contains("Lamentablemente"), ArgumentMatchers.any());

        Mockito.clearInvocations(mail);
        payer.setLanguage("en");
        assertTrue(mailer.sendPaymentFailed(payment(payer), trip, effective, "Beta Corp", "Stripe", "returned",
                null, AuditActor.system()));
        Mockito.verify(mail).send(ArgumentMatchers.any(), ArgumentMatchers.eq("ana@example.com"),
                ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.eq("Payment not completed - Roma 2027"),
                ArgumentMatchers.contains("Unfortunately"), ArgumentMatchers.any());
    }

    private static Person person(final String first, final String email) {
        return Person.builder().first(first).last("Tester").email(email).build();
    }

    private static Trip trip() {
        return Trip.builder().id("golden").title("Golden Trip").build();
    }

    private static Payment payment(final Person payer) {
        return Payment.builder()
                .payerId(payer.getId())
                .allocations(List.of(new Payment.Allocation(payer.getId(), 47500L)))
                .donationCents(100000L)
                .feesPaidBy(FeesPaidBy.PAYER)
                .creditFeeCents(7500L)
                .donationFeeCents(5000L)
                .totalChargedCents(250000L)
                .captureId("123447384")
                .capturedAt(LocalDateTime.of(2026, 6, 9, 10, 0))
                .build();
    }
}
