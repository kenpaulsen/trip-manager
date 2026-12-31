package org.paulsens.trip.action;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.mockito.Mockito;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.PricedMethod;
import org.paulsens.trip.pay.ProcessorPing;
import org.paulsens.trip.pay.ProcessorSetup;
import org.paulsens.trip.security.ProcessorSecrets;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TestCallers.holdingNothing;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The processor page's Save stores a config and its pasted secrets together, and its checklist reads them back:
 * from the stored row for the list, from the page's own values for the config being edited. Real commands over
 * the in-memory store; only the caller is stood in for.
 */
public class ProcessorSetupCommandsTest {

    @Test
    public void theSaveStoresConfigAndSecretsTogetherAndTheChecklistFollows() throws IOException {
        final Person admin = savedPerson();
        final Organization acme = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN);
        final String orgId = acme.getId().getValue();
        final ProcessorSetupCommands cmds = offline(admin);
        final OrgCommands orgs = new OrgCommands(() -> TenancyFixtures.callerFor(admin));

        assertNull(cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "", 0, 0, null, null,
                "sk_test_1", null, null), "no publishable key: refused, nothing stored");
        assertEquals(cmds.editing(null, "STRIPE", "SANDBOX", "Acme Stripe", "", "", true).current(),
                ProcessorSetup.TEST_KEYS, "the refused new config opens where its publishable key goes");
        assertNull(cmds.firstToOpen(orgId), "no processor yet");

        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_1",
                0, 0, null, null, "sk_test_1234567890abcd", null, null);
        assertNotNull(cfgId);
        assertTrue(ProcessorSecrets.getInstance().hasSecret(cfgId, KeySet.TEST.secretField()),
                "the NEW config's secret went in with the same Save");
        final PaymentProcessorConfig stored = orgs.findProcessorConfig(orgId, cfgId);
        assertEquals(stored.getMode(), PaymentProcessorConfig.ProcessorMode.SANDBOX, "a new config starts in Sandbox");
        final ProcessorSetup listed = cmds.of(stored);
        assertEquals(listed.current(), ProcessorSetup.TEST_WEBHOOK);
        assertFalse(listed.travelersBlocked(), "the test keys are in: under Sandbox travelers can pay");
        final String done = cmds.save(orgId, null, "Acme PayPal", "PAYPAL", true, "live_id", "sb_id", 0, 0, null,
                "live_secret", "sb_secret", null, null);
        assertEquals(cmds.of(orgs.findProcessorConfig(orgId, done)).current(), ProcessorSetup.GO_LIVE);
        assertEquals(cmds.firstToOpen(orgId), done, "the page opens on the first with a step to do, by label");

        assertEquals(cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", true, "pk_live_1", "pk_test_1", 0, 0, null,
                "sk_live_1234567890wxyz", null, "whsec_live_1234567890", "whsec_test_1234567890"), cfgId,
                "an edit answers the same id");
        final ProcessorSetup edited = cmds.editing(cfgId, "STRIPE", "SANDBOX", "Acme Stripe", "pk_live_1",
                "pk_test_1", true);
        assertTrue(edited.goLiveReady(), "live keys and webhook staged while still in Sandbox");
        assertEquals(orgs.findProcessorConfig(orgId, cfgId).getMode(), PaymentProcessorConfig.ProcessorMode.SANDBOX,
                "a Save never moves the mode");
        assertEquals(cmds.editing(cfgId, "OFFLINE", "LIVE", "x", "", "", true).steps().size(), 1,
                "a type no org can configure reads as no type");
        assertEquals(cmds.of(null).steps().size(), 1, "no config: only the name step");
    }

    /**
     * The page's method prices: one row per method with a price of its own, in the list's order (a card-priced
     * method costs the card estimate and Stripe's dashboard alone turns methods on, so neither has a row), named in
     * the reader's language, its own price's defaults as the placeholders and no cap left blank; the fold shows only
     * for a processor type that prices methods.
     */
    @Test
    public void theMethodPriceRowsAreTheOwnPricedMethodsAndOnlyStripeShowsThem() {
        final ProcessorSetupCommands cmds = offline(savedPerson());
        final List<ProcessorSetupCommands.MethodRow> rows = cmds.getMethodRows();
        assertEquals(rows.stream().map(ProcessorSetupCommands.MethodRow::type).toList(),
                List.of("us_bank_account", "affirm", "klarna", "afterpay_clearpay", "zip"));
        assertEquals(rows.get(0), new ProcessorSetupCommands.MethodRow("us_bank_account", "Bank account", "80", "0",
                "500"));
        assertTrue(rows.contains(new ProcessorSetupCommands.MethodRow("klarna", "Klarna", "599", "30", "")),
                "no cap: blank");
        assertTrue(cmds.pricesMethods("STRIPE"));
        assertTrue(cmds.pricesMethods("FAKE"));
        assertFalse(cmds.pricesMethods("PAYPAL"));
        assertFalse(cmds.pricesMethods(null));
    }

    /**
     * The method prices (S7) ride the page's Save as view scalars, each price part the admin typed; they come back
     * into the page's values, and a save through the older OrgCommands signature, which sends none, leaves them as
     * they were. No on-or-off is read or stored any more: an old {@code procMethodOn_} value is ignored, and a
     * hand-made request's switch is dropped.
     */
    @Test
    public void theMethodPricesAreSavedFromTheViewAndLoadBack() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = offline(admin);
        final OrgCommands orgs = new OrgCommands(() -> TenancyFixtures.callerFor(admin));
        final Map<String, Object> view = new HashMap<>(ProcessorSetupCommands.viewValues(null));
        assertTrue(view.keySet().stream().noneMatch(key -> key.startsWith("procMethodOn_")), "no switch at all");
        assertTrue(view.containsKey("procMethodBps_us_bank_account"));
        assertNull(view.get("procMethodBps_us_bank_account"), "a new config: the default's placeholder");
        assertFalse(view.containsKey("procMethodBps_link"), "a card-priced method has no price of its own");
        view.put("procMethodOn_us_bank_account", false);
        view.put("procMethodBps_klarna", "650");
        view.put("procMethodFixed_klarna", " 40 ");
        view.put("procMethodCap_klarna", "");
        view.put("procMethodBps_affirm", "abc");
        view.put("procMethodFixed_affirm", -5);
        assertNull(cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_1", 0, 0,
                Map.of("klarna", new PaymentProcessorConfig.MethodSetting(null, 10_000, null, null)), null, null, null,
                null), "a method's rate of 100% is refused: the gross-up cannot take it");
        assertNull(cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_1", 10_000, 0, null, null,
                null, null, null), "and so is the card's");
        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_1", 0, 0,
                ProcessorSetupCommands.methodsFrom(view), null, null, null, null);
        final PaymentProcessorConfig saved = orgs.findProcessorConfig(orgId, cfgId);
        assertEquals(saved.getMethods().keySet(), Set.of("klarna", "affirm"),
                "only a price that differs from the default is stored; the bank's old switch is not");
        assertTrue(saved.getMethods().values().stream().allMatch(setting -> setting.allowed() == null));
        assertEquals(PricedMethod.KLARNA.feeUnder(saved), new PricedMethod.MethodFee(650, 40, 0));
        assertEquals(PricedMethod.AFFIRM.feeUnder(saved), new PricedMethod.MethodFee(600, 0, 0),
                "an unreadable rate keeps the default, a negative part is zero");
        final Map<String, Object> back = ProcessorSetupCommands.viewValues(saved);
        assertEquals(back.get("procMethodBps_klarna"), 650);
        assertEquals(back.get("procMethodFixed_klarna"), 40);
        assertNull(back.get("procMethodCap_klarna"), "a blank part shows blank: the default's placeholder");
        assertNull(back.get("procMethodBps_us_bank_account"));

        assertNotNull(orgs.saveProcessorConfig(orgId, cfgId, new ProcessorForm("Acme Stripe", "STRIPE", null, true, "",
                "pk_test_1", 0, 0, null)));
        assertEquals(PricedMethod.KLARNA.feeUnder(orgs.findProcessorConfig(orgId, cfgId)),
                new PricedMethod.MethodFee(650, 40, 0), "untouched by a save sending none");
        assertNotNull(orgs.saveProcessorConfig(orgId, cfgId, new ProcessorForm("Acme Stripe", "STRIPE", null, true, "",
                "pk_test_1", 0, 0, Map.of("card", new PaymentProcessorConfig.MethodSetting(false, 999, null, null),
                        "apple_pay", new PaymentProcessorConfig.MethodSetting(false, null, null, null),
                        "bogus", new PaymentProcessorConfig.MethodSetting(true, null, null, null),
                        "link", new PaymentProcessorConfig.MethodSetting(false, null, null, null),
                        "cashapp", new PaymentProcessorConfig.MethodSetting(true, 999, null, null),
                        "us_bank_account", new PaymentProcessorConfig.MethodSetting(false, null, null, null),
                        "zip", new PaymentProcessorConfig.MethodSetting(false, 500, null, null)))));
        assertEquals(orgs.findProcessorConfig(orgId, cfgId).getMethods(),
                Map.of("zip", new PaymentProcessorConfig.MethodSetting(null, 500, null, null)),
                "only an own-priced method's price is kept, its switch dropped; a card-priced, alias or unknown name "
                        + "and a bare switch store nothing");
    }

    /**
     * A saved secret shows as its kind and last four, only to somebody who manages this organization's processors
     * (who that is: {@code ProcessorManagersTest}); the page names one of four fields, never an arbitrary one, and
     * the secret itself never comes back.
     */
    @Test
    public void aSavedSecretShowsItsKindAndLastFourToItsOwnAdminOnly() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = offline(admin);
        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_1", 0, 0, null, null,
                "sk_test_1234567890abcd", null, "whsec_abcdefghij1234");
        assertEquals(cmds.secretHints(orgId, cfgId), Map.of("testSecret", "sk_test_\u2026abcd",
                "testHook", "whsec_\u20261234"), "only the page's own four names, and only what is stored");
        assertTrue(cmds.secretHints(orgId, "").isEmpty(), "a new config has none");
        assertTrue(new ProcessorSetupCommands(() -> holdingNothing(savedPerson())).secretHints(orgId, cfgId)
                .isEmpty(), "an outsider sees nothing");
        final String otherOrg = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        assertTrue(cmds.secretHints(otherOrg, cfgId).isEmpty(), "a config is read through its own organization");
    }

    /**
     * Go live: refused until the live steps are done, then refused while the live keys fail their test (a real key
     * cannot be reached offline) or a payment from before the key-set stamp is in flight, and with the local
     * stand-in's keys it switches, audited; the way back needs only the test keys.
     */
    @Test
    public void goLiveTestsFirstAndTheWayBackIsEasy() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        // A closed port stands in for Stripe: a real-looking key is tested and fails, without the network.
        final ProcessorSetupCommands cmds = offline(admin);
        final OrgCommands orgs = new OrgCommands(() -> TenancyFixtures.callerFor(admin));
        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_fake1", 0, 0, null,
                null, "sk_test_fake1", null, "whsec_test_fake1");
        assertFalse(cmds.goLive(orgId, cfgId), "no live keys yet");
        assertEquals(mode(orgs, orgId, cfgId), PaymentProcessorConfig.ProcessorMode.SANDBOX);

        cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", true, "pk_live_real", "pk_test_fake1", 0, 0, null,
                "sk_live_real1234567890", null, "whsec_live_1", null);
        assertTrue(cmds.of(orgs.findProcessorConfig(orgId, cfgId)).goLiveReady());
        assertFalse(cmds.goLive(orgId, cfgId), "the live keys must pass their test at the click");
        assertEquals(mode(orgs, orgId, cfgId), PaymentProcessorConfig.ProcessorMode.SANDBOX);

        cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", true, "pk_live_fake1", "pk_test_fake1", 0, 0, null,
                "sk_live_fake1", null, null, null);
        final Payment inFlight = new Payment();
        inFlight.setProcessorConfigId(cfgId);
        inFlight.setOrgId(orgId);
        inFlight.setStatus(Payment.Status.CREATED);
        DAO.getInstance().createPayment(inFlight);
        assertEquals(cmds.openUnstampedPayments(cfgId), 1L);
        assertFalse(cmds.goLive(orgId, cfgId), "an unstamped payment in flight would change sets mid-payment");
        inFlight.setStatus(Payment.Status.CANCELLED);
        DAO.getInstance().transitionPayment(inFlight, Payment.Status.CREATED);
        assertEquals(cmds.openUnstampedPayments(cfgId), 0L);

        assertFalse(new ProcessorSetupCommands(() -> holdingNothing(savedPerson())).goLive(orgId, cfgId),
                "an outsider cannot");
        assertTrue(cmds.goLive(orgId, cfgId));
        assertEquals(mode(orgs, orgId, cfgId), PaymentProcessorConfig.ProcessorMode.LIVE);
        assertTrue(cmds.of(orgs.findProcessorConfig(orgId, cfgId)).ready());
        assertTrue(cmds.goLive(orgId, cfgId), "already live: nothing to do");

        assertTrue(cmds.useTestKeys(orgId, cfgId));
        assertEquals(mode(orgs, orgId, cfgId), PaymentProcessorConfig.ProcessorMode.SANDBOX);
        assertTrue(cmds.useTestKeys(orgId, cfgId), "already in Sandbox: nothing to do");
    }

    /**
     * Live keys that pass their test are not enough for Stripe: a missing live endpoint keeps the config in Sandbox,
     * because without it a settling bank debit or a dashboard refund would never reach the trip's ledger.
     */
    @Test
    public void goLiveStopsAtAMissingLiveEndpoint() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorPing ping = Mockito.mock(ProcessorPing.class);
        Mockito.when(ping.ping(Mockito.any(), Mockito.anyBoolean(), Mockito.any())).thenReturn(null);
        Mockito.when(ping.stripeAccount(Mockito.any())).thenReturn(new ProcessorPing.AccountRead(null, null));
        Mockito.when(ping.webhookEndpoint(Mockito.any(), Mockito.eq(false), Mockito.any(), Mockito.anyBoolean()))
                .thenReturn("No live-mode endpoint");
        final ProcessorSetupCommands cmds = new ProcessorSetupCommands(() -> TenancyFixtures.callerFor(admin), ping);
        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "pk_live_real", "pk_test_fake1",
                0, 0, null, "sk_live_real1234567890", "sk_test_fake1", "whsec_live_1", "whsec_test_fake1");
        assertFalse(cmds.goLive(orgId, cfgId));
        assertEquals(mode(new OrgCommands(() -> TenancyFixtures.callerFor(admin)), orgId, cfgId),
                PaymentProcessorConfig.ProcessorMode.SANDBOX);
        Mockito.verify(ping).webhookEndpoint(Mockito.any(), Mockito.eq(false), Mockito.eq("sk_live_real1234567890"),
                Mockito.eq(true));
    }

    /** The way back is refused without a complete test set: travelers would have no keys at all. */
    @Test
    public void theWayBackNeedsTheTestKeys() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = new ProcessorSetupCommands(() -> TenancyFixtures.callerFor(admin));
        final OrgCommands orgs = new OrgCommands(() -> TenancyFixtures.callerFor(admin));
        final String cfgId = orgs.saveProcessorConfig(orgId, null,
                new ProcessorForm("Live only", "PAYPAL", "LIVE", true, "live_id", "", 0, 0, null));
        assertEquals(mode(orgs, orgId, cfgId), PaymentProcessorConfig.ProcessorMode.LIVE,
                "a script may create a config live; the page never does");
        assertFalse(cmds.useTestKeys(orgId, cfgId));
        assertEquals(mode(orgs, orgId, cfgId), PaymentProcessorConfig.ProcessorMode.LIVE);
    }

    /** Check endpoint, through the local stand-in: it needs the set's secret key and its signing secret. */
    @Test
    public void checkEndpointNeedsTheSigningSecret() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = new ProcessorSetupCommands(() -> TenancyFixtures.callerFor(admin));
        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_fake1", 0, 0, null,
                null, "sk_test_fake1", null, null);
        assertFalse(cmds.checkWebhook(orgId, cfgId, "TEST"), "no signing secret saved");
        assertFalse(cmds.checkWebhook(orgId, cfgId, "LIVE"), "no live secret key");
        cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", true, "", "pk_test_fake1", 0, 0, null, null, null, null,
                "whsec_test_fake1");
        assertTrue(cmds.checkWebhook(orgId, cfgId, "TEST"));
        assertFalse(cmds.checkWebhook(orgId, "no-such-config", "TEST"));
    }

    /**
     * Pasting another Stripe account's secret key while a payment on that set is open is refused, and refuses the
     * whole Save: the publishable key and label typed beside it stay unsaved, so the set never splits across two
     * accounts. A rotation within the account goes through; the live set, with no live payment open, takes any
     * account; once the payment is given up the test set does too (a recorded one would hold it: its refunds
     * come back through that account). The local stand-in's keys name the accounts.
     */
    @Test
    public void anotherAccountsKeyIsRefusedWhileItsSetHasOpenPayments() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = offline(admin);
        final OrgCommands orgs = new OrgCommands(() -> TenancyFixtures.callerFor(admin));
        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", true, "", "pk_test_fake1", 0, 0, null,
                null, "sk_test_fake1", null, "whsec_test_fake1");
        assertEquals(stored(cfgId, KeySet.TEST.accountField()), "acct_fake", "a new config's key keeps its account");
        final Payment settling = new Payment();
        settling.setProcessorConfigId(cfgId);
        settling.setOrgId(orgId);
        settling.setStatus(Payment.Status.CREATED);
        settling.setOrderRef("pi_settling");
        settling.setTestKeys(true);
        DAO.getInstance().createPayment(settling);

        assertNull(cmds.save(orgId, cfgId, "Renamed", "STRIPE", true, "", "pk_test_other", 0, 0, null, null,
                "sk_test_fakeB1", null, "whsec_test_other"), "another account's key, a payment open");
        final PaymentProcessorConfig kept = orgs.findProcessorConfig(orgId, cfgId);
        assertEquals(kept.getLabel(), "Acme Stripe", "nothing of the refused Save was written");
        assertEquals(KeySet.TEST.publicId(kept), "pk_test_fake1");
        assertEquals(stored(cfgId, KeySet.TEST.secretField()), "sk_test_fake1");
        assertEquals(stored(cfgId, KeySet.TEST.webhookField()), "whsec_test_fake1");

        assertEquals(cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", true, "", "pk_test_fake1", 0, 0, null, null,
                "sk_test_fake2", null, null), cfgId, "a rotation within the account");
        assertEquals(stored(cfgId, KeySet.TEST.secretField()), "sk_test_fake2");
        assertEquals(cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", true, "pk_live_other", "pk_test_fake1", 0, 0,
                null, "sk_live_fakeB1", null, null, null), cfgId, "no live payment is open");
        assertEquals(stored(cfgId, KeySet.LIVE.accountField()), "acct_fakeB");

        settling.setStatus(Payment.Status.CANCELLED);
        DAO.getInstance().transitionPayment(settling, Payment.Status.CREATED);
        assertEquals(cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", true, "", "pk_test_other", 0, 0, null, null,
                "sk_test_fakeB1", null, null), cfgId, "given up: no payment went through the account");
        assertEquals(stored(cfgId, KeySet.TEST.accountField()), "acct_fakeB");
    }

    /** A Save whose type differs from the stored config's is refused whole: its secrets are not stored either. */
    @Test
    public void aSavedConfigKeepsItsType() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = offline(admin);
        final String cfgId = cmds.save(orgId, null, "Acme PayPal", "PAYPAL", true, "live_id", "sb_id", 0, 0, null,
                "live_secret", "sb_secret", null, null);
        assertNull(cmds.save(orgId, cfgId, "Acme PayPal", "STRIPE", true, "pk_live_1", "pk_test_1", 0, 0, null,
                "sk_live_fake1", null, null, null));
        assertEquals(new OrgCommands(() -> TenancyFixtures.callerFor(admin)).findProcessorConfig(orgId, cfgId)
                .getType(), ProcessorType.PAYPAL);
        assertEquals(stored(cfgId, KeySet.LIVE.secretField()), "live_secret");
    }

    /**
     * The organization's default processor: only somebody who manages its processors sets it (an admin here; the
     * rule is {@code ProcessorManagersTest}'s), only to an ENABLED config of their own organization, and a trip
     * with no processor of its own then inherits it, by name in the dialog. A default turned off later is still the
     * default (the page warns), and the dialog says it is off; clearing it leaves none.
     */
    @Test
    public void aPaymentsAdminSetsTheDefaultProcessor() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = offline(admin);
        final OrgCommands orgs = new OrgCommands(() -> TenancyFixtures.callerFor(admin));
        final String on = orgs.saveProcessorConfig(orgId, null,
                new ProcessorForm("Main PayPal", "PAYPAL", null, true, "live_id", "sb_id", 0, 0, null));
        final String off = orgs.saveProcessorConfig(orgId, null,
                new ProcessorForm("Spare PayPal", "PAYPAL", null, false, "live_id", "sb_id", 0, 0, null));
        final Trip trip = Trip.builder().id("default-" + System.nanoTime()).build();
        trip.setOrgId(orgId);
        assertNull(cmds.defaultOf(orgId));
        assertNull(inherited(cmds, orgs, trip), "no default: the trip inherits none");

        assertFalse(cmds.setDefault(orgId, off), "a processor that is off cannot become the default");
        assertFalse(cmds.setDefault(orgId, "no-such-config"));
        final Person otherAdmin = savedPerson();
        final String otherOrg = orgWithAdmin(otherAdmin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final String theirs = new OrgCommands(() -> TenancyFixtures.callerFor(otherAdmin)).saveProcessorConfig(
                otherOrg, null,
                new ProcessorForm("Their PayPal", "PAYPAL", null, true, "live_id", "sb_id", 0, 0, null));
        assertFalse(cmds.setDefault(orgId, theirs), "another organization's processor is not ours to pick");
        assertFalse(new ProcessorSetupCommands(() -> holdingNothing(savedPerson())).setDefault(orgId, on),
                "an outsider cannot");
        assertNull(cmds.defaultOf(orgId), "none of the refusals stored anything");

        assertTrue(cmds.setDefault(orgId, on));
        assertEquals(cmds.defaultOf(orgId), on);
        assertEquals(orgs.effectivePaymentConfig(trip).getProcessorConfigId(), on, "the organization rung");
        assertEquals(inherited(cmds, orgs, trip).getLabel(), "Main PayPal");
        trip.getPaymentConfig().setProcessorConfigId(off);
        assertEquals(orgs.effectivePaymentConfig(trip).getProcessorConfigId(), off, "a trip's own still wins");

        orgs.saveProcessorConfig(orgId, on,
                new ProcessorForm("Main PayPal", "PAYPAL", null, false, "live_id", "sb_id", 0, 0, null));
        assertEquals(cmds.defaultOf(orgId), on, "turning the default off leaves it the default");
        assertFalse(inherited(cmds, orgs, trip).isEnabled(), "and the dialog can say it is off");
        assertTrue(cmds.setDefault(orgId, ""));
        assertNull(cmds.defaultOf(orgId));
    }

    /** What the trip dialog's Inherit choice names, the way the dialog asks. */
    private static PaymentProcessorConfig inherited(final ProcessorSetupCommands cmds, final OrgCommands orgs,
            final Trip trip) {
        return cmds.inheritedProcessor(trip, orgs.inheritedPaymentConfig(trip));
    }

    private static String stored(final String cfgId, final String field) {
        return ProcessorSecrets.getInstance().get(cfgId).get(field);
    }

    /** The commands with a closed port standing in for Stripe: a real-looking key fails without the network. */
    private static ProcessorSetupCommands offline(final Person admin) {
        return new ProcessorSetupCommands(() -> TenancyFixtures.callerFor(admin),
                new ProcessorPing(java.net.http.HttpClient.newHttpClient(), "http://127.0.0.1:1"));
    }

    private static PaymentProcessorConfig.ProcessorMode mode(final OrgCommands orgs, final String orgId,
            final String cfgId) {
        return orgs.findProcessorConfig(orgId, cfgId).getMode();
    }

    @Test
    public void anOutsiderSavesNothing() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson(), PrivilegeCommands.PAYMENTS_ADMIN);
        final Person outsider = savedPerson();
        assertNull(new ProcessorSetupCommands(() -> holdingNothing(outsider)).save(acme.getId().getValue(), null,
                "Theirs", "STRIPE", true, "", "pk_test_1", 0, 0, null, null, "sk_test_1", null, null));
    }

    /** The ONE list of the page's editing values: a config's own, or a new config's (empty, not enabled). */
    @Test
    public void theViewValuesAreAConfigsOwnOrANewOnes() {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder()
                .id(PaymentProcessorConfig.Id.from("cfg-1")).label("Acme Stripe").type(ProcessorType.STRIPE)
                .mode(PaymentProcessorConfig.ProcessorMode.LIVE).enabled(true).feeBps(250).feeFixedCents(30)
                .build();
        config.getPublicConfig().put("clientId", "pk_live_1");
        config.getSandboxPublicConfig().put("clientId", "pk_test_1");
        final Map<String, Object> values = ProcessorSetupCommands.viewValues(config);
        assertEquals(values.get("procId"), "cfg-1");
        assertEquals(values.get("procLabel"), "Acme Stripe");
        assertEquals(values.get("procType"), "STRIPE");
        assertEquals(values.get("procMode"), "LIVE");
        assertEquals(values.get("procEnabled"), true);
        assertEquals(values.get("procClientId"), "pk_live_1");
        assertEquals(values.get("procSandboxClientId"), "pk_test_1");
        assertEquals(values.get("procFeeBps"), 250);
        assertEquals(values.get("procFeeFixed"), 30);

        final Map<String, Object> fresh = ProcessorSetupCommands.viewValues(null);
        assertEquals(fresh.keySet(), values.keySet(), "a new config clears every value a config fills");
        assertEquals(fresh.get("procEnabled"), false);
        assertNull(fresh.get("procId"));
    }

    /**
     * The page's one loader: an org admin's pick fills the view with that config; an outsider's, or a blank id (Add
     * processor), empties it, removing what the last pick left rather than keeping it.
     */
    @Test
    public void openingAConfigFillsTheViewAndAnythingElseEmptiesIt() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands cmds = new ProcessorSetupCommands(() -> TenancyFixtures.callerFor(admin));
        final String cfgId = new OrgCommands(() -> TenancyFixtures.callerFor(admin)).saveProcessorConfig(orgId, null,
                new ProcessorForm("Acme Stripe", "STRIPE", "LIVE", true, "pk_live_1", "pk_test_1", 250, 30, null));
        assertNotNull(cfgId);

        final Map<String, Object> view = new HashMap<>();
        cmds.openInto(view, orgId, cfgId);
        assertEquals(view.get("procId"), cfgId);
        assertEquals(view.get("procLabel"), "Acme Stripe");
        assertEquals(view.get("procType"), "STRIPE");
        assertEquals(view.get("procMode"), "LIVE");
        assertEquals(view.get("procClientId"), "pk_live_1");
        assertEquals(view.get("procFeeBps"), 250);

        final Map<String, Object> outsiders = new HashMap<>(view);
        new ProcessorSetupCommands(() -> holdingNothing(savedPerson())).openInto(outsiders, orgId, cfgId);
        assertFalse(outsiders.containsKey("procId"), "an outsider's pick opens nothing of the organization's");
        assertFalse(outsiders.containsKey("procClientId"));
        assertEquals(outsiders.get("procEnabled"), false);

        cmds.openInto(view, orgId, "");
        assertFalse(view.containsKey("procId"), "Add processor: a new config");
        assertFalse(view.containsKey("procLabel"), "the last pick's values are removed, not kept");
        assertEquals(view.get("procEnabled"), false);
    }
}
