package org.paulsens.trip.api;

import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.mockito.Mockito;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.TransactionsCommands;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.util.TestPeople.savedPerson;

/**
 * {@link PaymentsResource}: the payment flow for clients that are not browsers -- a thin edge over
 * {@code PaymentCommands} (the flow itself is pinned in {@code PaymentCommandsTest}). What carries risk HERE
 * is the HTTP mapping: CSRF on every mutation, the return-URL allowlist (without it the approval flow is an
 * open redirect wearing the processor's clothes), and the notfound translation that reveals nothing about
 * other people's payments.
 */
public class PaymentsResourceTest extends ResourceTestSupport {

    private static final String CSRF_OK = "1";
    private static final String RETURN_URL = "https://trip.example.org/pay/return";
    private static final String DESCRIBE = "{\"describe\": true}";

    private PaymentsResource resource;

    @BeforeMethod
    public void bindBeans() {
        FakeData.initFakeData();
        FakeData.addFakeData();
        final ConfigCommands config = bindMock(ConfigCommands.class);
        Mockito.when(config.getString(KnownSettings.PAYMENT_RETURN_URL_PREFIXES))
                .thenReturn("https://trip.example.org/");
        // findTrip resolves through Beans; delegate to a real TripCommands over the local store.
        final org.paulsens.trip.action.TripCommands trips =
                bindMock(org.paulsens.trip.action.TripCommands.class);
        Mockito.when(trips.getTrip(Mockito.any())).thenAnswer(
                inv -> new org.paulsens.trip.action.TripCommands().getTrip(inv.getArgument(0)));
        // The confirmation mail rides Beans.get(MailCommands) inside the flow; a mock keeps SES out.
        final org.paulsens.trip.action.MailCommands mail =
                bindMock(org.paulsens.trip.action.MailCommands.class);
        Mockito.when(mail.sendManagedTemplateForOrg(Mockito.anyString(), Mockito.any(), Mockito.anyMap(),
                Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(true);
        resource = resource(new PaymentsResource());
    }

    @Test
    public void everyMutationRequiresTheCsrfHeader() {
        assertError(resource.start(null, body(FakeData.FAKE_TRIP_ID, "10", RETURN_URL)), 403, ApiErrors.CSRF);
        assertError(resource.complete("x", null, null), 403, ApiErrors.CSRF);
        assertError(resource.cancel("x", null, null), 403, ApiErrors.CSRF);
        assertError(resource.cancel("x", null, DESCRIBE), 403, ApiErrors.CSRF);
        assertError(resource.method("x", null, new PaymentsResource.MethodRequest("card")), 403, ApiErrors.CSRF);
    }

    /**
     * The page's method pick: a bank debit re-prices a payer-pays total; a method not priced yet is refused; a
     * stranger's payment is 404.
     */
    @Test
    public void pickingAMethodRePricesTheInlinePayment() {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        final Response started = resource.start(CSRF_OK, body(FakeData.FAKE2_TRIP_ID, "20", RETURN_URL));
        assertOk(started);
        @SuppressWarnings("unchecked")
        final String paymentId = (String) ((Map<String, Object>) started.getEntity()).get("paymentId");

        final Response bank = resource.method(paymentId, CSRF_OK,
                new PaymentsResource.MethodRequest("us_bank_account"));
        assertOk(bank);
        @SuppressWarnings("unchecked")
        final Map<String, Object> repriced = (Map<String, Object>) bank.getEntity();
        Assert.assertEquals(repriced.get("changed"), true);
        Assert.assertEquals(repriced.get("totalCents"), 2017L);
        Assert.assertEquals(repriced.get("totalFormatted"), "$20.17");
        Assert.assertEquals(repriced.get("creditFeeCents"), 17L);
        Assert.assertEquals(repriced.get("pricedFor"), "us_bank_account", "the page keeps a card off this total");

        @SuppressWarnings("unchecked")
        final Map<String, Object> again = (Map<String, Object>) resource.method(paymentId, CSRF_OK, null).getEntity();
        Assert.assertEquals(again.get("changed"), true, "a null body reads as 'card': back to the card rate");
        Assert.assertEquals(again.get("totalCents"), 2124L);
        Assert.assertNull(again.get("pricedFor"), "the card estimate is for every method");

        @SuppressWarnings("unchecked")
        final Map<String, Object> klarna = (Map<String, Object>) resource.method(paymentId, CSRF_OK,
                new PaymentsResource.MethodRequest("klarna")).getEntity();
        Assert.assertEquals(klarna.get("totalCents"), 2160L, "Klarna's own rate, 5.99% + $0.30");
        Assert.assertEquals(klarna.get("pricedFor"), "klarna", "the apps keep any other method off this total");
        assertError(resource.method(paymentId, CSRF_OK, new PaymentsResource.MethodRequest("cashapp")), 409,
                ApiErrors.PAYMENT_METHOD_NOT_ALLOWED);

        assertError(resource.method("no-such-payment", CSRF_OK, new PaymentsResource.MethodRequest("card")), 404,
                ApiErrors.NOT_FOUND);
        signedInAs(savedPerson().getId());
        assertError(resource(new PaymentsResource()).method(paymentId, CSRF_OK,
                new PaymentsResource.MethodRequest("card")), 404, ApiErrors.NOT_FOUND);
    }

    /**
     * Per-trip amounts (2026-12): {@code GET payments/form} lists the trips a payer is asked about, and
     * {@code tripAmounts} pays them in one charge. A body may not carry both amount shapes.
     */
    @Test
    public void tripAmountsPayTheTripsTheFormOffers() throws IOException {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        final String due = dueTrip(payer);

        final Response formResponse = resource.form(FakeData.FAKE_TRIP_ID);
        assertOk(formResponse);
        @SuppressWarnings("unchecked")
        final Map<String, Object> form = (Map<String, Object>) formResponse.getEntity();
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> people = (List<Map<String, Object>>) form.get("people");
        Assert.assertEquals(people.get(0).get("personId"), payer.getId().getValue());
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> trips = (List<Map<String, Object>>) people.get(0)
                .get("trips");
        Assert.assertEquals(trips.stream().map(trip -> trip.get("tripId")).toList(),
                List.of(FakeData.FAKE_TRIP_ID, due), "the asked-for trip first, then each due trip");
        Assert.assertEquals(trips.get(1).get("balanceCents"), -5000L);
        Assert.assertEquals(trips.get(0).get("pageTrip"), true);
        assertError(resource.form("no-such-trip"), 404, ApiErrors.NOT_FOUND);

        final Map<String, Map<String, Object>> tripAmounts = Map.of(FakeData.FAKE_TRIP_ID,
                Map.of(payer.getId().getValue(), "10"), due, Map.of(payer.getId().getValue(), "50"));
        @SuppressWarnings("unchecked")
        final Map<String, Object> quote = (Map<String, Object>) resource.quote(new PaymentsResource.PaymentStart(
                FakeData.FAKE_TRIP_ID, null, null, null, null, tripAmounts)).getEntity();
        Assert.assertEquals(quote.get("creditCents"), 6000L, "both trips' amounts, one fee");
        assertOk(resource.start(CSRF_OK, new PaymentsResource.PaymentStart(FakeData.FAKE_TRIP_ID, null, null, null,
                RETURN_URL, tripAmounts)));

        final PaymentsResource.PaymentStart both = new PaymentsResource.PaymentStart(FakeData.FAKE_TRIP_ID,
                Map.of(payer.getId().getValue(), "10"), null, null, RETURN_URL, tripAmounts);
        assertError(resource.quote(both), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.start(CSRF_OK, both), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.start(CSRF_OK, new PaymentsResource.PaymentStart(FakeData.FAKE_TRIP_ID, null, null,
                null, RETURN_URL, Map.of(FakeData.ACME_TRIP_ID, Map.of(payer.getId().getValue(), "10")))), 400,
                ApiErrors.BAD_REQUEST);
    }

    /** A new CFPW trip on which {@code person} owes $50, bound as the transaction page binds a row. */
    private static String dueTrip(final Person person) throws IOException {
        final Trip trip = Trip.builder()
                .id(UUID.randomUUID().toString()).title("Due " + RandomData.genAlpha(5))
                .orgId(FakeData.CFPW_ORG_ID).build();
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
        final TransactionsCommands txCmds = new TransactionsCommands();
        final Transaction tx = new Transaction(
                UUID.randomUUID().toString(), person.getId(), null, Transaction.Type.Tx,
                Transaction.TransactionType.Payment, LocalDateTime.now(), -50f,
                "Trip", "price");
        Assert.assertTrue(txCmds.saveTransaction(tx, trip.getId()));
        txCmds.getBind().setBindings(txCmds.getBind().key(person.getId().getValue(), tx.getTxId()),
                BindingType.TRANSACTION, BindingType.TRIP,
                List.of(trip.getId()), true);
        return trip.getId();
    }

    @Test
    public void unknownTripsAnswer404() {
        signedInAs(savedPerson().getId());
        assertError(resource.quote(new PaymentsResource.PaymentStart("no-such-trip", Map.of(), null,
                null, null, null)), 404, ApiErrors.NOT_FOUND);
        assertError(resource.start(CSRF_OK, body("no-such-trip", "10", RETURN_URL)), 404,
                ApiErrors.NOT_FOUND);
    }

    @Test
    public void returnUrlsOutsideTheAllowlistAreRefused() {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        assertError(resource.start(CSRF_OK, body(FakeData.FAKE_TRIP_ID, "10", "https://evil.example/return")), 400,
                ApiErrors.BAD_REQUEST);
        assertError(resource.start(CSRF_OK,
                new PaymentsResource.PaymentStart(FakeData.FAKE_TRIP_ID, Map.of(), null, null, null, null)),
                400, ApiErrors.BAD_REQUEST);
    }

    @Test
    public void quoteAnswersTheSameMathAsThePage() {
        signedInAs(savedPerson().getId());
        final Response response = resource.quote(new PaymentsResource.PaymentStart(FakeData.FAKE_TRIP_ID,
                Map.of("anyone", "475"), "1000", null, null, null));
        assertOk(response);
        @SuppressWarnings("unchecked")
        final Map<String, Object> quote = (Map<String, Object>) response.getEntity();
        Assert.assertEquals(quote.get("creditCents"), 47500L);
        Assert.assertEquals(quote.get("donationCents"), 100000L);
        Assert.assertEquals(quote.get("payable"), true);
        Assert.assertEquals(quote.get("payerPaysFee"), true, "CFPW's seeded defaults are payer-pays");
    }

    @Test
    public void theFullFlowStartsCompletesAndCancels() {
        final Person payer = savedPerson();
        signedInAs(payer.getId());

        final Response started = resource.start(CSRF_OK,
                body(FakeData.FAKE_TRIP_ID, "40", RETURN_URL));
        assertOk(started);
        @SuppressWarnings("unchecked")
        final Map<String, Object> startBody = (Map<String, Object>) started.getEntity();
        final String approvalUrl = (String) startBody.get("approvalUrl");
        Assert.assertTrue(approvalUrl.startsWith("/trip/fakeCheckout.jsf?token=FAKE-"));
        final String paymentId = paymentIdFrom(approvalUrl);
        Assert.assertEquals(startBody.get("paymentId"), paymentId, "the client completes by this id");
        Assert.assertNull(startBody.get("clientSecret"), "a redirect processor hands out no client secret");
        Assert.assertFalse(startBody.containsKey("allowedMethods"), "nor a method list: the payer picks at PayPal");
        Assert.assertEquals(startBody.get("merchantName"), "CFPW");

        // Send the processor's token back the way a returning client does; it is the order reference the
        // capture falls back to when the row has none, so a null body would skip that path entirely.
        final Response completed = resource.complete(paymentId, CSRF_OK,
                new PaymentsResource.CompleteRequest(tokenFrom(approvalUrl)));
        assertOk(completed);
        @SuppressWarnings("unchecked")
        final Map<String, Object> outcome = (Map<String, Object>) completed.getEntity();
        Assert.assertEquals(outcome.get("status"), "recorded");
        Assert.assertEquals(outcome.get("kind"), "received");
        Assert.assertTrue(String.valueOf(outcome.get("startedAt")).endsWith("Z"), "an ISO instant");
        Assert.assertTrue(String.valueOf(outcome.get("paidAt")).endsWith("Z"),
                "a finished payment says when it went on the balance: " + outcome.get("paidAt"));

        // Canceling a RECORDED payment is a no-op false, and the answer says where the payment stands, so a
        // phone that asked to cancel learns it went through instead of waiting on it forever.
        final Response notCanceled = resource.cancel(paymentId, CSRF_OK, null);
        assertOk(notCanceled);
        @SuppressWarnings("unchecked")
        final Map<String, Object> cancelBody = (Map<String, Object>) notCanceled.getEntity();
        Assert.assertEquals(cancelBody.get("cancelled"), Boolean.FALSE);
        Assert.assertEquals(cancelBody.get("state"), "RECORDED");
        // Someone else's payment is invisible: not canceled, and no state to read either.
        signedInAs(savedPerson().getId());
        // The caller is memoized per request/resource; a new identity means a new resource instance.
        final PaymentsResource stranger = resource(new PaymentsResource());
        @SuppressWarnings("unchecked")
        final Map<String, Object> strangerBody = (Map<String, Object>) stranger.cancel(paymentId, CSRF_OK, null)
                .getEntity();
        Assert.assertEquals(strangerBody.get("cancelled"), Boolean.FALSE);
        Assert.assertNull(strangerBody.get("state"));
        assertError(stranger.complete(paymentId, CSRF_OK, null), 404, ApiErrors.NOT_FOUND);
        assertError(stranger.complete("no-such-payment", CSRF_OK, null), 404, ApiErrors.NOT_FOUND);
    }

    /** The Stripe-shaped answer: no URL to open, a client secret and publishable key for the native sheet. */
    @Test
    public void anInlineProcessorAnswersTheSheetsInputs() {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        final Response started = resource.start(CSRF_OK, body(FakeData.FAKE2_TRIP_ID, "40", RETURN_URL));
        assertOk(started);
        @SuppressWarnings("unchecked")
        final Map<String, Object> startBody = (Map<String, Object>) started.getEntity();
        Assert.assertNull(startBody.get("approvalUrl"));
        Assert.assertEquals(startBody.get("publishableKey"), "pk_fake");
        Assert.assertTrue(((String) startBody.get("clientSecret")).startsWith("FAKE-"));
        Assert.assertNotNull(startBody.get("paymentId"));
        Assert.assertEquals(startBody.get("allowedMethods"), List.of("card", "apple_pay", "google_pay", "link",
                "us_bank_account", "affirm", "klarna", "afterpay_clearpay", "zip"),
                "every priced method (Stripe's dashboard decides what is shown); a card's wallets are named");
        Assert.assertEquals(startBody.get("ownPricedMethods"), List.of("us_bank_account", "affirm", "klarna",
                "afterpay_clearpay", "zip"));

        final Response completed = resource.complete((String) startBody.get("paymentId"), CSRF_OK,
                new PaymentsResource.CompleteRequest(null));
        assertOk(completed);
        @SuppressWarnings("unchecked")
        final Map<String, Object> outcome = (Map<String, Object>) completed.getEntity();
        Assert.assertEquals(outcome.get("status"), "recorded");

        final Response quoted = resource.quote(body(FakeData.FAKE2_TRIP_ID, "40", RETURN_URL));
        assertOk(quoted);
        @SuppressWarnings("unchecked")
        final Map<String, Object> quote = (Map<String, Object>) quoted.getEntity();
        Assert.assertEquals(quote.get("processorLabel"), "Test Processor", "the apps' footer names the processor");
        Assert.assertEquals(quote.get("processorLive"), false, "the seeded fake is in SANDBOX mode");
    }

    /**
     * A payment started on an organization's own site returns there without a site admin listing every
     * tenant: any slug the live SiteIndex knows is an allowed https origin. The org is this test's own
     * (other tests edit the seeded orgs), and the index is refreshed because its snapshot predates it.
     */
    @Test
    public void anOrgSitesOwnAddressIsAnAllowedReturnWithoutBeingConfigured() throws IOException {
        final org.paulsens.trip.model.Organization owner = new org.paulsens.trip.model.Organization();
        owner.setName("Pay org " + RandomData.genAlpha(6));
        final String slug = "pay" + RandomData.genAlpha(8).toLowerCase(java.util.Locale.ROOT);
        owner.setSlug(slug);
        Assert.assertTrue(DAO.getInstance().saveOrganization(owner));
        org.paulsens.trip.site.SiteIndex.getInstance().refresh();
        Assert.assertTrue(org.paulsens.trip.site.SiteIndex.getInstance().resolve(slug + ".unitetrip.com").isOrg(),
                "precondition: the live index resolves the org's host");
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        assertOk(resource.start(CSRF_OK,
                body(FakeData.FAKE_TRIP_ID, "10", "https://" + slug + ".unitetrip.com/trip/payment.jsf")));
        assertError(resource.start(CSRF_OK, body(FakeData.FAKE_TRIP_ID, "10", "https://nobody.unitetrip.com/pay")), 400,
                ApiErrors.BAD_REQUEST);
        assertError(resource.start(CSRF_OK, body(FakeData.FAKE_TRIP_ID, "10", "http://" + slug + ".unitetrip.com/pay")),
                400, ApiErrors.BAD_REQUEST);
    }

    @Test
    public void aRefusedStartMapsTo400() {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        assertError(resource.start(CSRF_OK, body(FakeData.FAKE_TRIP_ID, "not-money", RETURN_URL)), 400,
                ApiErrors.BAD_REQUEST);
    }

    // ------------------------------------------------------------------ helpers

    private PaymentsResource.PaymentStart body(final String tripId, final String amount,
            final String returnUrl) {
        final Person.Id self = sessionPersonId();
        final Map<String, Object> amounts = (self == null)
                ? Map.of() : Map.of(self.getValue(), amount);
        return new PaymentsResource.PaymentStart(tripId, amounts, null, null, returnUrl, null);
    }

    /** The signed-in id this test set last (mirrors what signedInAs stored). */
    private Person.Id lastSignedIn;

    private Person.Id sessionPersonId() {
        return lastSignedIn;
    }

    @Override
    protected void signedInAs(final Person.Id id) {
        super.signedInAs(id);
        lastSignedIn = id;
    }

    private static String tokenFrom(final String approvalUrl) {
        final int start = approvalUrl.indexOf("token=") + 6;
        final int end = approvalUrl.indexOf('&', start);
        return (end < 0) ? approvalUrl.substring(start) : approvalUrl.substring(start, end);
    }

    private static String paymentIdFrom(final String approvalUrl) {
        final String encoded = approvalUrl.substring(approvalUrl.indexOf("return=") + 7,
                approvalUrl.indexOf("&cancel="));
        final String returnUrl = java.net.URLDecoder.decode(encoded, java.nio.charset.StandardCharsets.UTF_8);
        return returnUrl.substring(returnUrl.indexOf("payment=") + 8);
    }

    /** The sandbox toggle's gate reaches the client through the quote: site admins yes, ordinary payers no. */
    @Test
    public void quoteReportsWhetherSandboxIsAllowed() {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        @SuppressWarnings("unchecked")
        final Map<String, Object> asPayer = (Map<String, Object>) resource.quote(
                new PaymentsResource.PaymentStart(FakeData.FAKE_TRIP_ID, Map.of("anyone", "1"), null, null, null, null))
                .getEntity();
        Assert.assertEquals(asPayer.get("sandboxAllowed"), false);

        signedInAsSiteAdmin(payer.getId());
        final PaymentsResource asAdmin = resource(new PaymentsResource());
        @SuppressWarnings("unchecked")
        final Map<String, Object> adminQuote = (Map<String, Object>) asAdmin.quote(
                new PaymentsResource.PaymentStart(FakeData.FAKE_TRIP_ID, Map.of("anyone", "1"), null, null, null, null))
                .getEntity();
        Assert.assertEquals(adminQuote.get("sandboxAllowed"), true);
    }

    // ------------------------------------------------------------------ in-app checkout (2026-12)

    /** The result body: the receipt, the chip, the timeline and where questions go, from the Completion. */
    @Test
    public void completeAnswersTheReceiptAndTheTimeline() throws IOException {
        final org.paulsens.trip.model.Organization cfpw = DAO.getInstance().getOrganization(
                org.paulsens.trip.model.Organization.Id.from(FakeData.CFPW_ORG_ID),
                org.paulsens.trip.cache.Cached.NO).orElseThrow();
        final String before = cfpw.getContactEmail();
        cfpw.setContactEmail("office@cfpw.example.org");
        Assert.assertTrue(DAO.getInstance().saveOrganization(cfpw));
        try {
            final Person payer = savedPerson();
            signedInAs(payer.getId());
            final String paymentId = startedInline("40");
            final Map<String, Object> outcome = entity(resource.complete(paymentId, CSRF_OK,
                    new PaymentsResource.CompleteRequest(null)));
            Assert.assertEquals(outcome.get("status"), "recorded");
            Assert.assertEquals(outcome.get("kind"), "received");
            Assert.assertEquals(outcome.get("chipSeverity"), "success");
            Assert.assertTrue(outcome.get("headline") instanceof String headline && !headline.isBlank(),
                    "the recorded case is described: " + outcome);
            Assert.assertNull(outcome.get("action"), "only a bank account to verify has an action");
            Assert.assertEquals(outcome.get("paymentId"), paymentId);
            Assert.assertEquals(outcome.get("tripId"), FakeData.FAKE2_TRIP_ID);
            Assert.assertTrue(String.valueOf(outcome.get("amountFormatted")).startsWith("$"), outcome.toString());
            Assert.assertEquals(outcome.get("orgName"), "CFPW");
            Assert.assertEquals(outcome.get("tripTitles"), List.of(DAO.getInstance().getTrip(FakeData.FAKE2_TRIP_ID,
                    org.paulsens.trip.cache.Cached.NO).orElseThrow().getTitle()), "one entry per trip");
            Assert.assertEquals(outcome.get("processorName"), "Test Processor");
            Assert.assertEquals(outcome.get("paymentMethod"), Map.of("type", "card", "brand", "visa", "last4", "4242"),
                    "what paid, as the processor's codes");
            Assert.assertEquals(outcome.get("paymentMethodLabel"), "Visa ending in 4242");
            Assert.assertEquals(outcome.get("orgContactEmail"), "office@cfpw.example.org");
            Assert.assertEquals(outcome.get("recordedBefore"), false, "this call recorded it");
            Assert.assertNull(outcome.get("cancelRefused"));
            Assert.assertNull(outcome.get("checkout"), "not a registration checkout");
            Assert.assertNull(outcome.get("registered"));
            Assert.assertFalse(outcome.containsKey("startedText"), "the apps format times themselves");
            @SuppressWarnings("unchecked")
            final List<Map<String, Object>> steps = (List<Map<String, Object>>) outcome.get("steps");
            Assert.assertFalse(steps.isEmpty());
            Assert.assertTrue(steps.stream().allMatch(step -> "done".equals(step.get("state"))), steps.toString());
            Assert.assertTrue(steps.stream().allMatch(step -> step.get("label") != null), steps.toString());
            Assert.assertTrue(steps.stream().anyMatch(step -> String.valueOf(step.get("at")).endsWith("Z")),
                    "a step that names a moment carries it as an instant: " + steps);
            Assert.assertEquals(steps.get(0).keySet(), java.util.Set.of("label", "detail", "state", "at"));
            assertStatement(outcome, paymentId);

            Assert.assertEquals(entity(resource.complete(paymentId, CSRF_OK, null)).get("recordedBefore"), true,
                    "a second visit: the receipt went out the first time");
        } finally {
            cfpw.setContactEmail(before);
            Assert.assertTrue(DAO.getInstance().saveOrganization(cfpw));
        }
        // An organization with no contact address answers null, never a blank.
        final Person other = savedPerson();
        signedInAs(other.getId());
        final PaymentsResource fresh = resource(new PaymentsResource());
        resource = fresh;
        final String paymentId = startedInline("41");
        Assert.assertNull(entity(fresh.complete(paymentId, CSRF_OK, null)).get("orgContactEmail"));
    }

    /**
     * A registration checkout's payment says so and lists whom it registered, with each one's status code and
     * ticket; before it is paid nobody is registered yet.
     */
    @Test
    public void aCheckoutsResultListsWhomItRegistered() throws IOException {
        final Person payer = checkoutMember();
        signedInAs(payer.getId());
        final Trip trip = pricedTrip();
        final String paymentId = startedCheckout(trip, payer);

        // Before it is paid: the result is the checkout's, and nobody is registered yet.
        final org.paulsens.trip.action.PaymentCommands waiting = new org.paulsens.trip.action.PaymentCommands(
                () -> callerOf(payer));
        Assert.assertTrue(waiting.fakeMarkAsync(DAO.getInstance().getPayment(paymentId).orElseThrow().getOrderRef()));
        final Map<String, Object> settling = entity(resource.complete(paymentId, CSRF_OK, null));
        Assert.assertEquals(settling.get("kind"), "settling");
        Assert.assertEquals(settling.get("chipSeverity"), "info");
        Assert.assertEquals(settling.get("checkout"), true);
        Assert.assertEquals(settling.get("registered"), List.of(), "nobody is registered until it is recorded");

        Assert.assertEquals(waiting.fakeSettle(DAO.getInstance().getPayment(paymentId).orElseThrow().getOrderRef())
                .getStatus(), "recorded");
        final Map<String, Object> received = entity(resource(new PaymentsResource()).complete(paymentId, CSRF_OK,
                null));
        Assert.assertEquals(received.get("kind"), "received");
        Assert.assertEquals(received.get("checkout"), true);
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> registered = (List<Map<String, Object>>) received.get("registered");
        Assert.assertEquals(registered.size(), 1, received.toString());
        final Map<String, Object> row = registered.get(0);
        Assert.assertEquals(row.get("personId"), payer.getId().getValue());
        Assert.assertEquals(row.get("registrationType"), "Full weekend");
        Assert.assertEquals(row.get("price"), "$150.00");
        Assert.assertEquals(row.get("statusCode"), "CONFIRMED");
        Assert.assertEquals(row.get("status"), org.paulsens.trip.model.Registration.Status.CONFIRMED.getLabel());
        Assert.assertNotNull(row.get("ticketCode"), "a confirmed registration has its ticket");
        Assert.assertEquals(row.keySet(), java.util.Set.of("personId", "name", "registrationType", "price",
                "statusCode", "status", "ticketCode"));
    }

    /**
     * {@code /method} on a checkout's payment (a deposit included) and for every wallet type: everything but a
     * bank debit is priced as a card. Priced for a bank first each time, so "back to the card total" is proven. A
     * method this build does not know is refused (the allow-list), never priced as a card.
     */
    @Test
    public void pickingAMethodOnACheckoutPricesEveryWalletAsACard() throws IOException {
        final Person payer = checkoutMember();
        signedInAs(payer.getId());
        for (final Long deposit : java.util.Arrays.asList(null, 4000L)) {
            final String paymentId = startedCheckout(pricedTrip(deposit), payer);
            final long cardTotal = DAO.getInstance().getPayment(paymentId).orElseThrow().getTotalChargedCents();
            assertError(resource.method(paymentId, CSRF_OK, new PaymentsResource.MethodRequest("unknown")), 409,
                    ApiErrors.PAYMENT_METHOD_NOT_ALLOWED);
            for (final String type : java.util.Arrays.asList("apple_pay", "google_pay", "link", null)) {
                final Map<String, Object> bank = entity(resource.method(paymentId, CSRF_OK,
                        new PaymentsResource.MethodRequest("us_bank_account")));
                Assert.assertEquals(bank.get("pricedFor"), "us_bank_account", "deposit " + deposit);
                Assert.assertTrue((Long) bank.get("totalCents") < cardTotal, "a bank debit costs less: " + bank);
                final Map<String, Object> card = entity(resource.method(paymentId, CSRF_OK,
                        new PaymentsResource.MethodRequest(type)));
                Assert.assertEquals(card.get("changed"), true, type + " re-prices back");
                Assert.assertEquals(card.get("totalCents"), cardTotal, type + " is priced as a card");
                Assert.assertNull(card.get("pricedFor"), type);
            }
        }
    }

    /**
     * The payments in progress: the caller's own, with this organization, never a form walked away from;
     * a sandbox one is marked. No organization is a 400.
     */
    @Test
    public void theOpenListIsTheCallersOwnPaymentsInProgress() {
        final Person payer = savedPerson();
        signedInAsSiteAdmin(payer.getId());
        resource = resource(new PaymentsResource());
        final org.paulsens.trip.action.PaymentCommands fake = new org.paulsens.trip.action.PaymentCommands(
                () -> callerOf(payer));
        final String walkedAway = startedInline("50");
        final String verifying = startedInline("51");
        Assert.assertTrue(fake.fakeMarkVerify(orderRefOf(verifying)));
        final Map<String, Object> toVerify = entity(resource.complete(verifying, CSRF_OK, null));
        Assert.assertEquals(toVerify.get("status"), "pending", toVerify.toString());
        Assert.assertEquals(toVerify.get("kind"), "verifyBank");
        Assert.assertNotNull(toVerify.get("headline"), "a described outcome");
        @SuppressWarnings("unchecked")
        final Map<String, Object> action = (Map<String, Object>) toVerify.get("action");
        Assert.assertEquals(action.get("type"), "verify_bank_account", "the apps' verify flow keys on it");
        Assert.assertTrue(String.valueOf(action.get("url")).endsWith(orderRefOf(verifying)), action.toString());
        Assert.assertEquals(action.get("depositsBy"),
                java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(2).toString(), "an ISO date, not an object");
        Assert.assertEquals(action.get("microdepositType"), "descriptor_code");
        final Map<String, Object> sandboxStart = entity(resource.start(CSRF_OK, new PaymentsResource.PaymentStart(
                FakeData.FAKE2_TRIP_ID, Map.of(payer.getId().getValue(), "52"), null, true, RETURN_URL, null)));
        final String sandbox = (String) sandboxStart.get("paymentId");
        Assert.assertTrue(fake.fakeMarkAsync(orderRefOf(sandbox)));
        assertOk(resource.complete(sandbox, CSRF_OK, null));

        final Response listed = resource.open(FakeData.CFPW_ORG_ID);
        assertOk(listed);
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> rows = (List<Map<String, Object>>) listed.getEntity();
        Assert.assertEquals(rows.stream().map(row -> row.get("paymentId")).toList(), List.of(sandbox, verifying),
                "newest first; the form walked away from is not listed");
        Assert.assertFalse(rows.stream().anyMatch(row -> walkedAway.equals(row.get("paymentId"))));
        final Map<String, Object> verify = rows.get(1);
        Assert.assertEquals(verify.get("kind"), "verifyBank");
        Assert.assertEquals(verify.get("severity"), "warning");
        Assert.assertEquals(verify.get("actionNeeded"), true);
        Assert.assertEquals(verify.get("sandbox"), false);
        Assert.assertEquals(verify.get("checkout"), false);
        Assert.assertEquals(verify.get("tripId"), FakeData.FAKE2_TRIP_ID);
        Assert.assertEquals(((List<?>) verify.get("tripTitles")).size(), 1);
        Assert.assertTrue(String.valueOf(verify.get("startedAt")).endsWith("Z"));
        Assert.assertTrue(String.valueOf(verify.get("amountFormatted")).startsWith("$"));
        Assert.assertFalse(verify.containsKey("url"), "a row opens through complete; no page URL goes out");
        Assert.assertEquals(rows.get(0).get("kind"), "settling");
        Assert.assertEquals(rows.get(0).get("sandbox"), true, "a payments admin's rehearsal is marked");
        Assert.assertEquals(rows.get(0).get("actionNeeded"), false);

        @SuppressWarnings("unchecked")
        final List<Object> otherOrg = (List<Object>) resource.open(FakeData.ACME_ORG_ID).getEntity();
        Assert.assertTrue(otherOrg.isEmpty(), "another organization's list");
        assertError(resource.open(null), 400, ApiErrors.BAD_REQUEST);
        assertError(resource.open(" "), 400, ApiErrors.BAD_REQUEST);

        signedInAs(savedPerson().getId());
        @SuppressWarnings("unchecked")
        final List<Object> stranger = (List<Object>) resource(new PaymentsResource()).open(FakeData.CFPW_ORG_ID)
                .getEntity();
        Assert.assertTrue(stranger.isEmpty(), "only the caller's own payments");
    }

    /**
     * The describing cancel: a settling debit cannot be canceled, and the answer is its real result with the
     * reason, then the payment shows in progress. Without the body the answer is the old two keys.
     */
    @Test
    public void aDescribingCancelAnswersTheRealResult() {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        final String settling = startedInline("60");
        Assert.assertTrue(new org.paulsens.trip.action.PaymentCommands(() -> callerOf(payer))
                .fakeMarkAsync(orderRefOf(settling)));

        final Map<String, Object> refused = entity(resource.cancel(settling, CSRF_OK, DESCRIBE));
        Assert.assertEquals(refused.get("cancelled"), false);
        Assert.assertEquals(refused.get("state"), "CREATED");
        Assert.assertEquals(refused.get("kind"), "settling");
        Assert.assertEquals(refused.get("status"), "pending");
        Assert.assertNotNull(refused.get("cancelRefused"), "the reason is on the result itself");
        Assert.assertNotNull(refused.get("headline"));
        Assert.assertEquals(refused.get("paymentId"), settling);
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> open = (List<Map<String, Object>>) resource.open(FakeData.CFPW_ORG_ID)
                .getEntity();
        Assert.assertTrue(open.stream().anyMatch(row -> settling.equals(row.get("paymentId"))
                && "settling".equals(row.get("kind"))), open.toString());

        final String walkAway = startedInline("61");
        final Map<String, Object> canceled = entity(resource.cancel(walkAway, CSRF_OK, DESCRIBE));
        Assert.assertEquals(canceled.get("cancelled"), true);
        Assert.assertEquals(canceled.get("state"), "CANCELLED");
        Assert.assertEquals(canceled.get("kind"), "canceled");
        Assert.assertEquals(canceled.get("chipSeverity"), "");
        Assert.assertNull(canceled.get("cancelRefused"));
        @SuppressWarnings("unchecked")
        final Map<String, Object> canceledStatement = (Map<String, Object>) canceled.get("statement");
        Assert.assertNotNull(canceledStatement, "the describing cancel carries its statement: " + canceled);
        Assert.assertEquals(canceledStatement.get("itemized"), false, "nothing was charged");
        Assert.assertEquals(canceledStatement.get("lines"), List.of());
        Assert.assertNull(canceledStatement.get("total"));
        Assert.assertEquals(canceledStatement.get("references"), List.of(Map.of("kind", "processorReference",
                "value", orderRefOf(walkAway)), Map.of("kind", "ourPaymentId", "value", walkAway)));
        Assert.assertEquals(entity(resource.cancel(walkAway, CSRF_OK, DESCRIBE)).get("cancelled"), true,
                "a replayed describing cancel reads canceled");
        assertError(resource.cancel("no-such-payment", CSRF_OK, DESCRIBE), 404, ApiErrors.NOT_FOUND);

        // Without the opt-in body (none, blank, false, not JSON, not an object): the plain cancel, unchanged.
        for (final String plain : java.util.Arrays.asList(null, "", "  ", "{}", "{\"describe\": false}",
                "{\"describe\": \"true\"}", "not json", "[true]")) {
            final String paymentId = startedInline("62");
            final Map<String, Object> answer = entity(resource.cancel(paymentId, CSRF_OK, plain));
            Assert.assertEquals(answer.keySet(), java.util.Set.of("cancelled", "state"), String.valueOf(plain));
            Assert.assertEquals(answer.get("cancelled"), true);
        }
    }

    /** Where a trip is paid: in the app, or the How to pay page as an absolute address; unknown trips 404. */
    @Test
    public void theDestinationSaysWhereATripIsPaid() throws IOException {
        signedInAs(savedPerson().getId());
        Mockito.when(request.getScheme()).thenReturn("https");
        Mockito.when(request.getServerName()).thenReturn("api.example.org");
        Mockito.when(request.getServerPort()).thenReturn(443);
        final Map<String, Object> inApp = entity(resource.destination(FakeData.FAKE_TRIP_ID));
        Assert.assertEquals(inApp.get("tripId"), FakeData.FAKE_TRIP_ID);
        Assert.assertEquals(inApp.get("inApp"), true);
        Assert.assertNull(inApp.get("howToUrl"));

        final org.paulsens.trip.model.Organization unpaid = new org.paulsens.trip.model.Organization();
        unpaid.setName("No processor " + RandomData.genAlpha(6));
        Assert.assertTrue(DAO.getInstance().saveOrganization(unpaid));
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("How to " + RandomData.genAlpha(5))
                .orgId(unpaid.getId().getValue()).build();
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
        final Map<String, Object> howTo = entity(resource.destination(trip.getId()));
        Assert.assertEquals(howTo.get("inApp"), false);
        Assert.assertEquals(howTo.get("howToUrl"), "https://api.example.org/trip/pay.jsf?trip=" + trip.getId(),
                "absolute; in local mode on the request's host");
        assertError(resource.destination("no-such-trip"), 404, ApiErrors.NOT_FOUND);
        assertError(resource.destination(null), 404, ApiErrors.NOT_FOUND);

        // Deployed: on the trip's owning organization's own site, never the API's host.
        final String slug = "howto" + RandomData.genAlpha(8).toLowerCase(java.util.Locale.ROOT);
        unpaid.setSlug(slug);
        Assert.assertTrue(DAO.getInstance().saveOrganization(unpaid));
        Assert.assertEquals(org.paulsens.trip.site.SiteUrls.pageUrlForTrip(trip, "/trip/pay.jsf?trip=" + trip.getId(),
                false, path -> "https://api.example.org" + path, new ConfigCommands()),
                "https://" + slug + ".unitetrip.com/trip/pay.jsf?trip=" + trip.getId());
    }

    /**
     * Staff completing someone else's payment: the payer named, every reference in order, and the lookup link as an
     * absolute address (in local mode on the request's host; deployed, on the payment's organization's own site,
     * never the API's host, where an organization's admin page does not reach its payments).
     */
    @Test
    @SuppressWarnings("unchecked")
    public void staffReadTheStatementWithTheLookupLink() throws IOException {
        final Person payer = savedPerson();
        signedInAs(payer.getId());
        final String paymentId = startedInline("42");
        final Person admin = savedPerson();
        signedInAsSiteAdmin(admin.getId());
        Mockito.when(request.getScheme()).thenReturn("https");
        Mockito.when(request.getServerName()).thenReturn("api.example.org");
        Mockito.when(request.getServerPort()).thenReturn(443);
        final Map<String, Object> outcome = entity(resource(new PaymentsResource()).complete(paymentId, CSRF_OK,
                new PaymentsResource.CompleteRequest(null)));
        final Map<String, Object> statement = (Map<String, Object>) outcome.get("statement");
        Assert.assertNotNull(statement, outcome.toString());
        Assert.assertEquals(statement.get("itemized"), true);
        Assert.assertNotNull(statement.get("paidBy"), "the reader did not pay");
        Assert.assertEquals(statement.get("references"), List.of(Map.of("kind", "processorReference",
                "value", orderRefOf(paymentId)), Map.of("kind", "ourPaymentId", "value", paymentId)));
        Assert.assertNull(statement.get("stripeUrl"), "no dashboard for the fake processor");
        Assert.assertEquals(statement.get("lookupUrl"),
                "https://api.example.org/admin/paymentLookup.jsf?q=" + paymentId, "absolute, on the request's host");

        // Deployed: on the payment's organization's own site.
        final org.paulsens.trip.model.Organization site = new org.paulsens.trip.model.Organization();
        site.setName("Lookup site " + RandomData.genAlpha(6));
        final String slug = "lookup" + RandomData.genAlpha(8).toLowerCase(java.util.Locale.ROOT);
        site.setSlug(slug);
        Assert.assertTrue(DAO.getInstance().saveOrganization(site));
        Assert.assertEquals(org.paulsens.trip.site.SiteUrls.pageUrlForOrgId(site.getId().getValue(),
                "/admin/paymentLookup.jsf?q=x", false, path -> "https://api.example.org" + path,
                new ConfigCommands()), "https://" + slug + ".unitetrip.com/admin/paymentLookup.jsf?q=x");
    }

    /**
     * The result's itemized statement (additive, 2026-12-14; docs/api-contract.md): the payer's own credit, the fee,
     * the total, the references in order (the fake's order id, then ours), and no staff links for a payer.
     */
    @SuppressWarnings("unchecked")
    private static void assertStatement(final Map<String, Object> outcome, final String paymentId) {
        final Map<String, Object> statement = (Map<String, Object>) outcome.get("statement");
        Assert.assertNotNull(statement, "a described outcome carries its statement: " + outcome);
        Assert.assertEquals(statement.get("itemized"), true);
        final List<Map<String, Object>> lines = (List<Map<String, Object>>) statement.get("lines");
        Assert.assertEquals(lines.size(), 1);
        Assert.assertEquals(lines.get(0).get("amount"), "$40.00");
        Assert.assertEquals(lines.get(0).get("you"), true);
        Assert.assertEquals(statement.get("total"), outcome.get("amountFormatted"));
        Assert.assertNotNull(statement.get("fee"));
        Assert.assertNotNull(statement.get("feeNote"));
        final List<Map<String, Object>> refs = (List<Map<String, Object>>) statement.get("references");
        Assert.assertEquals(refs, List.of(Map.of("kind", "processorReference", "value", orderRefOf(paymentId)),
                Map.of("kind", "ourPaymentId", "value", paymentId)), "in order: the processor's, then ours");
        Assert.assertNull(statement.get("stripeUrl"), "a payer gets no staff links");
        Assert.assertNull(statement.get("lookupUrl"));
    }

    /** The body as a map. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> entity(final Response response) {
        Assert.assertEquals(response.getStatus(), 200, String.valueOf(response.getEntity()));
        return (Map<String, Object>) response.getEntity();
    }

    /** A payment of the signed-in caller's on the inline (Stripe-shaped) Summer Demo trip. */
    private String startedInline(final String amount) {
        final Map<String, Object> started = entity(resource.start(CSRF_OK,
                body(FakeData.FAKE2_TRIP_ID, amount, RETURN_URL)));
        return (String) started.get("paymentId");
    }

    private static String orderRefOf(final String paymentId) {
        return DAO.getInstance().getPayment(paymentId).orElseThrow().getOrderRef();
    }

    /** A plain (not site admin) caller for {@code person}, for the fake processor's hooks and a checkout start. */
    private static org.paulsens.trip.action.Caller callerOf(final Person person) {
        return new org.paulsens.trip.action.Caller(person.getId(), false,
                new org.paulsens.trip.audit.AuditActor(person.getEmail(), person.getId().getValue()),
                new org.paulsens.trip.action.PrivilegeCommands());
    }

    /** A CFPW member with a birthdate (a checkout prices by age). */
    private static Person checkoutMember() throws IOException {
        final Person person = Person.builder().first("Co" + RandomData.genAlpha(5)).last(RandomData.genAlpha(7))
                .email("co." + RandomData.genAlpha(10) + "@example.com")
                .birthdate(java.time.LocalDate.of(1980, 1, 1)).build();
        Assert.assertTrue(DAO.getInstance().savePerson(person));
        new org.paulsens.trip.action.OrgCommands(() -> new org.paulsens.trip.action.Caller(person.getId(), true,
                org.paulsens.trip.audit.AuditActor.system(), new org.paulsens.trip.action.PrivilegeCommands()))
                .addMember(FakeData.CFPW_ORG_ID, person.getId());
        return person;
    }

    private static Trip pricedTrip() throws IOException {
        return pricedTrip(null);
    }

    /** A priced-checkout trip paid through the inline fake: one admission question, auto-confirmed. */
    private static Trip pricedTrip(final Long depositCents) throws IOException {
        final org.paulsens.trip.model.RegistrationOption admission = new org.paulsens.trip.model.RegistrationOption(
                1, "Admission", "", true, org.paulsens.trip.model.RegistrationOption.QuestionType.CHOICE, true,
                List.of(new org.paulsens.trip.model.OptionChoice("full", "Full weekend", 15000L, null, null, null,
                        null)));
        final org.paulsens.trip.model.CheckoutConfig policy = new org.paulsens.trip.model.CheckoutConfig(Boolean.TRUE,
                Boolean.TRUE, null, null, List.of(), List.of(), depositCents, null);
        final Trip trip = Trip.builder().title("Checkout " + RandomData.genAlpha(6))
                .kind(org.paulsens.trip.model.TripKind.CONFERENCE).orgId(FakeData.CFPW_ORG_ID)
                .startDate(LocalDateTime.now().plusDays(40)).endDate(LocalDateTime.now().plusDays(42))
                .regOptions(List.of(admission)).checkout(policy).build();
        trip.setChatEnabled(false);
        trip.getPaymentConfig().setProcessorConfigId(FakeData.CFPW_INLINE_PROCESSOR_ID);
        Assert.assertTrue(DAO.getInstance().saveTrip(trip));
        return trip;
    }

    /** Starts {@code person}'s own checkout on {@code trip} (Full weekend), as the registration page does. */
    private static String startedCheckout(final Trip trip, final Person person) {
        final org.paulsens.trip.model.RegistrationDraft draft = new org.paulsens.trip.model.RegistrationDraft();
        final String pid = person.getId().getValue();
        draft.getSel().put(pid, Boolean.TRUE);
        final org.paulsens.trip.model.Registration reg = new org.paulsens.trip.model.Registration("draft",
                person.getId());
        reg.getOptions().put("1", "full");
        draft.getRegs().put(pid, reg);
        final org.paulsens.trip.action.CheckoutCommands.Started started =
                new org.paulsens.trip.action.CheckoutCommands(() -> callerOf(person)).start(trip, draft,
                        List.of(person), null, false, "http://localhost/trip/joinTrip.jsf");
        Assert.assertNotNull(started, "the checkout starts");
        return started.start().getPaymentId();
    }
}
