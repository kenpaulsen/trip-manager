package org.paulsens.trip.action;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.ProcessorSetup;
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
        final Organization acme = orgWithAdmin(admin);
        final String orgId = acme.getId().getValue();
        final ProcessorSetupCommands cmds = new ProcessorSetupCommands(() -> holdingNothing(admin));
        final OrgCommands orgs = new OrgCommands(() -> holdingNothing(admin));

        assertNull(cmds.save(orgId, null, "Acme Stripe", "STRIPE", "SANDBOX", true, "", "", 0, 0, null,
                "sk_test_1", null, null), "no publishable key: refused, nothing stored");
        assertEquals(cmds.editing(null, "STRIPE", "SANDBOX", "Acme Stripe", "", "", true).current(),
                ProcessorSetup.SANDBOX_KEYS, "the refused new config opens where its publishable key goes");
        assertNull(cmds.firstToOpen(orgId), "no processor yet");

        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", "SANDBOX", true, "", "pk_test_1",
                0, 0, null, "sk_test_1", null, null);
        assertNotNull(cfgId);
        assertTrue(orgs.hasProcessorSecret(cfgId, true), "the NEW config's secret went in with the same Save");
        final ProcessorSetup listed = cmds.of(orgs.findProcessorConfig(orgId, cfgId));
        assertEquals(listed.current(), ProcessorSetup.SANDBOX_WEBHOOK);
        assertTrue(listed.travelersBlocked());
        final String done = cmds.save(orgId, null, "Acme PayPal", "PAYPAL", "LIVE", true, "live_id", "sb_id", 0, 0,
                "live_secret", "sb_secret", null, null);
        assertTrue(cmds.of(orgs.findProcessorConfig(orgId, done)).ready());
        assertEquals(cmds.firstToOpen(orgId), cfgId, "the page opens on the first with a step to do, not on "
                + "the first by label");

        assertEquals(cmds.save(orgId, cfgId, "Acme Stripe", "STRIPE", "LIVE", true, "", "pk_test_1", 0, 0, null,
                null, null, "whsec_test"), cfgId, "an edit answers the same id");
        final ProcessorSetup edited = cmds.editing(cfgId, "STRIPE", "LIVE", "Acme Stripe", "", "pk_test_1", true);
        assertTrue(edited.waiting(), "Live mode, sandbox all in: waiting on Stripe to verify the account");
        assertEquals(edited.state(ProcessorSetup.SANDBOX_WEBHOOK), "DONE");
        assertEquals(cmds.editing(cfgId, "OFFLINE", "LIVE", "x", "", "", true).steps().size(), 1,
                "a type no org can configure reads as no type");
        assertEquals(cmds.of(null).steps().size(), 1, "no config: only the name step");
    }

    @Test
    public void anOutsiderSavesNothing() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        final Person outsider = savedPerson();
        assertNull(new ProcessorSetupCommands(() -> holdingNothing(outsider)).save(acme.getId().getValue(), null,
                "Theirs", "STRIPE", "SANDBOX", true, "", "pk_test_1", 0, 0, null, "sk_test_1", null, null));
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
        final String orgId = orgWithAdmin(admin).getId().getValue();
        final ProcessorSetupCommands cmds = new ProcessorSetupCommands(() -> holdingNothing(admin));
        final String cfgId = cmds.save(orgId, null, "Acme Stripe", "STRIPE", "LIVE", true, "pk_live_1", "pk_test_1",
                250, 30, null, null, null, null);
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
