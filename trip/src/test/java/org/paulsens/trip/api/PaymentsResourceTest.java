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
        assertError(resource.cancel("x", null), 403, ApiErrors.CSRF);
        assertError(resource.method("x", null, new PaymentsResource.MethodRequest("card")), 403, ApiErrors.CSRF);
    }

    /** The page's method pick: a bank debit re-prices a payer-pays total; a stranger's payment is 404. */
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
        final Response notCanceled = resource.cancel(paymentId, CSRF_OK);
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
        final Map<String, Object> strangerBody = (Map<String, Object>) stranger.cancel(paymentId, CSRF_OK).getEntity();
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
}
