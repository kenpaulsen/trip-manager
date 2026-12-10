package org.paulsens.trip.action;

import java.io.IOException;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.pay.ProcessorSetup;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TestCallers.holdingNothing;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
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
}
