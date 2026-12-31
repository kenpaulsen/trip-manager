package org.paulsens.trip.action;

import java.io.IOException;
import java.net.http.HttpClient;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.ProcessorPing;
import org.paulsens.trip.security.ProcessorSecrets;
import org.paulsens.trip.util.LogCapture;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.addMember;
import static org.paulsens.trip.action.TenancyFixtures.asSiteAdmin;
import static org.paulsens.trip.action.TenancyFixtures.callerFor;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.reread;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Who manages an organization's payment processors: ONE rule, {@link ProcessorSetupCommands#mayManage}, asked by the
 * page and by every command behind it. Its admins, and the holders of its {@code paymentsAdmin} grant; nobody else,
 * and never for another organization.
 *
 * <p>Real commands over the in-memory store with REAL privilege rows, granted the way the People page grants them
 * ({@code OrgCommands.grantOrgPrivilege}): a caller that answers no to every check ({@code holdingNothing}) cannot
 * tell this rule from the one it replaced, which asked only whether the caller is an admin of the organization.
 */
public class ProcessorManagersTest {

    private static final String NOT_ALLOWED = "Not allowed";

    /** An organization with its admin and one Stripe processor, every key in place and still in Sandbox. */
    private record Org(String id, Person admin, String configId) {
    }

    /** One caller's two beans, the way a page holds them. */
    private record As(ProcessorSetupCommands setup, OrgCommands orgs) {
    }

    @Test
    public void aPaymentsAdminManagesTheirOwnOrganizationsProcessors() throws IOException {
        final Org acme = orgWithProcessor();
        final As pay = as(granted(acme, PrivilegeCommands.PAYMENTS_ADMIN));
        assertFalse(pay.orgs().canManageOrg(acme.id()), "a Payments Admin is no admin of the organization");
        assertTrue(pay.setup().mayManage(acme.id()));

        assertEquals(ids(pay.orgs().getProcessorConfigs(acme.id())), List.of(acme.configId()), "the list");
        assertEquals(pay.setup().firstToOpen(acme.id()), acme.configId());
        assertEquals(pay.setup().secretHints(acme.id(), acme.configId()).keySet(),
                Set.of("testSecret", "testHook", "liveSecret", "liveHook"), "the saved-secret hints");
        final Map<String, Object> view = new HashMap<>();
        pay.setup().openInto(view, acme.id(), acme.configId());
        assertEquals(view.get("procId"), acme.configId(), "the config opens for editing");

        assertTrue(pay.setup().test(acme.id(), acme.configId(), "TEST"), "Test");
        assertTrue(pay.setup().checkWebhook(acme.id(), acme.configId(), "TEST"), "Check endpoint");
        assertEquals(saveLabel(pay, acme.id(), acme.configId(), "Renamed"), acme.configId(), "a Save");
        assertEquals(stored(acme).getLabel(), "Renamed");
        assertEquals(pay.setup().save(acme.id(), acme.configId(), "Renamed", "STRIPE", true, "pk_live_fake1",
                "pk_test_fake1", 0, 0, null, null, "sk_test_fake2", null, null), acme.configId());
        assertEquals(secret(acme, KeySet.TEST.secretField()), "sk_test_fake2", "a pasted key is stored");
        final String added = pay.setup().save(acme.id(), null, "Second", "PAYPAL", true, "live_id", "sb_id", 0, 0,
                null, "live_secret", "sb_secret", null, null);
        assertNotNull(added, "a new processor");
        assertEquals(pay.orgs().getProcessorConfigs(acme.id()).size(), 2);

        assertTrue(pay.setup().goLive(acme.id(), acme.configId()), "Go live");
        assertEquals(stored(acme).getMode(), ProcessorMode.LIVE);
        assertTrue(pay.setup().useTestKeys(acme.id(), acme.configId()), "and the way back");
        assertEquals(stored(acme).getMode(), ProcessorMode.SANDBOX);

        assertTrue(pay.setup().setDefault(acme.id(), acme.configId()), "the organization's default processor");
        assertEquals(pay.setup().defaultOf(acme.id()), acme.configId());
        assertTrue(pay.setup().setDefault(acme.id(), ""));
        assertNull(pay.setup().defaultOf(acme.id()));

        assertFalse(growls(() -> pay.orgs().registerPaymentDomain(acme.id(), acme.configId(), true))
                .contains(NOT_ALLOWED), "the wallet domain gets as far as the request's host, which a test has not");
    }

    /** The grant opens the organization's processors and nothing else of the organization's. */
    @Test
    public void theGrantStopsAtTheProcessors() throws IOException {
        final Org acme = orgWithProcessor();
        final Person holder = granted(acme, PrivilegeCommands.PAYMENTS_ADMIN);
        final As pay = as(holder);
        assertFalse(pay.orgs().deleteProcessorConfig(acme.id(), acme.configId()), "removing one is a site admin's");
        assertNotNull(stored(acme));
        assertFalse(pay.orgs().saveOrgEdits(acme.id(), "Taken Over", null, null), "the profile stays the admins'");
        assertFalse(pay.orgs().grantOrgPrivilege(acme.id(), holder.getId(), PrivilegeCommands.PEOPLE_ADMIN),
                "and so do the grants");
        assertFalse(pay.orgs().setOrgAdmin(acme.id(), holder.getId(), true));

        final String name = reread(organization(acme)).getName();
        assertTrue(pay.setup().setDefault(acme.id(), acme.configId()));
        final Organization after = reread(organization(acme));
        assertEquals(after.getName(), name, "setting the default saves the organization with nothing else changed");
        assertEquals(after.getAdminIds(), List.of(acme.admin().getId()));
    }

    @Test
    public void aPaymentsAdminOfOneOrganizationIsRefusedEverythingInAnother() throws IOException {
        final Org acme = orgWithProcessor();
        final Org beta = orgWithProcessor();
        final As pay = as(granted(acme, PrivilegeCommands.PAYMENTS_ADMIN));
        assertRefusedEverything(pay, beta, "a Payments Admin of another organization");

        assertNull(saveLabel(pay, acme.id(), beta.configId(), "Crossed"),
                "their own organization's id opens no config of another's: the composite get misses");
        assertFalse(pay.setup().goLive(acme.id(), beta.configId()));
        assertFalse(pay.setup().setDefault(acme.id(), beta.configId()));
        assertTrue(pay.setup().secretHints(acme.id(), beta.configId()).isEmpty());
        assertEquals(stored(beta).getLabel(), "Main Stripe");
        assertNull(pay.setup().defaultOf(acme.id()));
    }

    @Test
    public void anOrganizationsAdminStillManagesAndAnotherOrganizationsAdminDoesNot() throws IOException {
        final Org acme = orgWithProcessor();
        final Org beta = orgWithProcessor();
        final As admin = as(acme.admin());
        assertTrue(admin.setup().mayManage(acme.id()), "an admin needs no grant");
        assertEquals(ids(admin.orgs().getProcessorConfigs(acme.id())), List.of(acme.configId()));
        assertEquals(saveLabel(admin, acme.id(), acme.configId(), "By Its Admin"), acme.configId());
        assertTrue(admin.setup().goLive(acme.id(), acme.configId()));
        assertTrue(admin.setup().useTestKeys(acme.id(), acme.configId()));
        assertTrue(admin.setup().setDefault(acme.id(), acme.configId()));
        assertTrue(admin.setup().setDefault(acme.id(), null));

        assertRefusedEverything(as(beta.admin()), acme, "the admin of another organization");
        assertRefusedEverything(admin, beta, "and the other way round");
    }

    @Test
    public void aMemberAndTheHoldersOfOtherGrantsAreRefused() throws IOException {
        final Org acme = orgWithProcessor();
        final Person member = savedPerson();
        addMember(organization(acme), member);
        assertRefusedEverything(as(member), acme, "a member with no grant");
        assertRefusedEverything(as(savedPerson()), acme, "somebody with no part in the organization");
        assertRefusedEverything(as(granted(acme, PrivilegeCommands.EDITOR)), acme, "an Org Editor");
        assertRefusedEverything(as(granted(acme, PrivilegeCommands.VIEW_FINANCES)), acme, "a Finance Viewer");
        assertRefusedEverything(as(granted(acme, PrivilegeCommands.PEOPLE_ADMIN)), acme, "a People Admin");
    }

    /** No organization is manageable by nobody, a site admin included: the id is asked before the caller. */
    @Test
    public void aBlankOrganizationIsManageableByNobody() throws IOException {
        final Org acme = orgWithProcessor();
        final As pay = as(granted(acme, PrivilegeCommands.PAYMENTS_ADMIN));
        final ProcessorSetupCommands siteAdmin = new ProcessorSetupCommands(TenancyFixtures::siteAdminCaller);
        for (final String blank : new String[] {null, "", "   "}) {
            assertFalse(pay.setup().mayManage(blank));
            assertFalse(siteAdmin.mayManage(blank), "the site-admin shortcut does not bless a missing id");
            assertEquals(pay.orgs().getProcessorConfigs(blank), List.of());
            assertNull(saveLabel(pay, blank, acme.configId(), "No Org"));
            assertFalse(pay.setup().goLive(blank, acme.configId()));
            assertFalse(pay.setup().setDefault(blank, acme.configId()));
            assertTrue(pay.setup().secretHints(blank, acme.configId()).isEmpty());
        }
        assertTrue(siteAdmin.mayManage(acme.id()), "a site admin manages any organization that is named");
        assertTrue(pay.setup().mayManage(" " + acme.id() + " "), "an id is read trimmed, as the admin rule reads it");
        for (final boolean adminFlag : new boolean[] {false, true}) {
            final Caller nobody = new Caller(null, adminFlag, AuditActor.system(), new PrivilegeCommands());
            assertFalse(new ProcessorSetupCommands(() -> nobody).mayManage(acme.id()), "nobody is signed in");
        }
        assertEquals(stored(acme).getLabel(), "Main Stripe");
    }

    /**
     * Every read and write behind the Payment Processors page, asked by somebody the rule does not admit: each is
     * refused, and the organization's processor, its keys and its default are as they were.
     */
    private static void assertRefusedEverything(final As who, final Org org, final String what) throws IOException {
        final String orgId = org.id();
        final String cfgId = org.configId();
        final PaymentProcessorConfig before = stored(org);
        final String testKey = secret(org, KeySet.TEST.secretField());
        assertFalse(who.setup().mayManage(orgId), what);
        assertEquals(who.orgs().getProcessorConfigs(orgId), List.of(), what + ": the list");
        assertNull(who.setup().firstToOpen(orgId), what);
        assertTrue(who.setup().secretHints(orgId, cfgId).isEmpty(), what + ": the saved-secret hints");
        final Map<String, Object> view = new HashMap<>();
        who.setup().openInto(view, orgId, cfgId);
        assertFalse(view.containsKey("procId"), what + ": opening a config");
        assertFalse(view.containsKey("procClientId"), what);

        assertNull(saveLabel(who, orgId, cfgId, "Taken Over"), what + ": a Save");
        assertNull(who.setup().save(orgId, cfgId, "Taken Over", "STRIPE", true, "pk_live_fake1", "pk_test_fake1", 0,
                0, null, "sk_live_fakeB1", "sk_test_fakeB1", "whsec_live_other", "whsec_test_other"),
                what + ": a Save with pasted keys");
        assertNull(who.setup().save(orgId, null, "Planted", "PAYPAL", true, "live_id", "sb_id", 0, 0, null,
                "live_secret", "sb_secret", null, null), what + ": a new processor");
        assertNull(who.orgs().saveProcessorConfig(orgId, cfgId, new ProcessorForm("Taken Over", "STRIPE", null, false,
                "pk_live_fake1", "pk_test_fake1", 0, 0, null)), what + ": the Save's own command");
        assertFalse(who.setup().test(orgId, cfgId, "TEST"), what + ": Test");
        assertFalse(who.setup().test(orgId, cfgId, "LIVE"), what);
        assertFalse(who.setup().checkWebhook(orgId, cfgId, "TEST"), what + ": Check endpoint");
        assertFalse(who.setup().goLive(orgId, cfgId), what + ": Go live");
        assertFalse(who.setup().useTestKeys(orgId, cfgId), what + ": the way back");
        assertFalse(who.setup().setDefault(orgId, cfgId), what + ": the default processor");
        assertFalse(who.setup().setDefault(orgId, ""), what + ": clearing the default");
        assertTrue(growls(() -> who.orgs().registerPaymentDomain(orgId, cfgId, true)).contains(NOT_ALLOWED),
                what + ": the wallet domain");
        assertFalse(who.orgs().deleteProcessorConfig(orgId, cfgId), what + ": removing it");

        final PaymentProcessorConfig after = stored(org);
        assertEquals(after.getLabel(), before.getLabel(), what);
        assertEquals(after.getMode(), ProcessorMode.SANDBOX, what);
        assertTrue(after.isEnabled(), what);
        assertEquals(KeySet.LIVE.publicId(after), KeySet.LIVE.publicId(before), what);
        assertEquals(secret(org, KeySet.TEST.secretField()), testKey, what + ": the stored keys");
        assertEquals(asSiteAdmin().getProcessorConfigs(orgId).size(), 1, what + ": nothing was added");
        assertNull(new ProcessorSetupCommands(TenancyFixtures::siteAdminCaller).defaultOf(orgId), what);
    }

    /** A new organization whose admin has set one Stripe processor up as far as Go live (the local stand-in's keys). */
    private static Org orgWithProcessor() throws IOException {
        final Person admin = savedPerson();
        final String orgId = orgWithAdmin(admin, PrivilegeCommands.PAYMENTS_ADMIN).getId().getValue();
        final ProcessorSetupCommands setup = as(admin).setup();
        final String cfgId = setup.save(orgId, null, "Main Stripe", "STRIPE", true, "", "pk_test_fake1", 0, 0, null,
                null, "sk_test_fake1", null, "whsec_test_fake1");
        assertNotNull(cfgId);
        assertEquals(setup.save(orgId, cfgId, "Main Stripe", "STRIPE", true, "pk_live_fake1", "pk_test_fake1", 0, 0,
                null, "sk_live_fake1", null, "whsec_live_fake1", null), cfgId);
        assertTrue(setup.of(as(admin).orgs().findProcessorConfig(orgId, cfgId)).goLiveReady());
        return new Org(orgId, admin, cfgId);
    }

    /** A saved member of the organization holding {@code base} there, granted the way its People page grants it. */
    private static Person granted(final Org org, final String base) {
        final Person holder = savedPerson();
        addMember(organization(org), holder);
        assertTrue(asSiteAdmin().grantOrgPrivilege(org.id(), holder.getId(), base));
        return holder;
    }

    /** The person's beans over the REAL privilege store, with a closed port standing in for Stripe. */
    private static As as(final Person person) {
        return new As(new ProcessorSetupCommands(() -> callerFor(person),
                new ProcessorPing(HttpClient.newHttpClient(), "http://127.0.0.1:1")),
                new OrgCommands(() -> callerFor(person)));
    }

    private static Organization organization(final Org org) {
        return asSiteAdmin().findOrganization(org.id());
    }

    /** The page's Save with only the label changed and no secret pasted. */
    private static String saveLabel(final As who, final String orgId, final String cfgId, final String label)
            throws IOException {
        return who.setup().save(orgId, cfgId, label, "STRIPE", true, "pk_live_fake1", "pk_test_fake1", 0, 0, null,
                null, null, null, null);
    }

    private static PaymentProcessorConfig stored(final Org org) {
        return asSiteAdmin().findProcessorConfig(org.id(), org.configId());
    }

    private static String secret(final Org org, final String field) {
        return ProcessorSecrets.getInstance().get(org.configId()).get(field);
    }

    private static List<String> ids(final List<PaymentProcessorConfig> configs) {
        return configs.stream().map(config -> config.getId().getValue()).toList();
    }

    /**
     * What the command growled, as one text. Outside a Faces request a growl is dropped and logged
     * ({@code TripUtilCommands.addMessage}), which is how a test reads WHY a command answered false: the wallet
     * domain answers false to everybody here, an admitted caller for want of a request host.
     */
    private static String growls(final Runnable command) {
        try (LogCapture log = LogCapture.of(TripUtilCommands.class)) {
            command.run();
            return String.join("\n", log.lines().stream().map(LogCapture.Line::message).toList());
        }
    }
}
