package org.paulsens.trip.action;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * {@link OrgSendingAddress}: which address an organization mails From, and the tenancy rule on the org-site base
 * domain. Resolution runs against fixed lists (the seam constructor), so each case states the SES picture it needs;
 * the saves run in local mode against the fake store.
 */
public class OrgSendingAddressTest {
    private static final String BASE = "unitetrip.com";
    private static final List<String> DOMAINS =
            List.of("centerforpeacewest.com", "unitetrip.com", "visitqueenofpeace.com");
    private static final List<String> ADDRESSES = List.of("parish@gmail.example");

    private final List<Organization> orgs = new ArrayList<>();
    private Set<String> routed = Set.of();
    private final OrgSendingAddress mail = new OrgSendingAddress(() -> DOMAINS, () -> ADDRESSES, () -> BASE,
            () -> orgs, () -> routed);

    /** TestNG runs every method on ONE instance: each case starts from no organizations and no routes. */
    @BeforeMethod
    public void reset() {
        orgs.clear();
        routed = Set.of();
        mail.setSharedDomains(() -> List.of("unitetrip.com", "visitqueenofpeace.com"));
    }

    private Organization org(final String name, final String slug, final String contact) {
        final Organization org = Organization.builder().name(name).contactEmail(contact).build();
        org.setSlug(slug);
        orgs.add(org);
        return org;
    }

    @Test
    public void anExternalContactSendsFromTheAliasAndKeepsTheContactForReplies() {
        final Organization carlos = org("Carlos y Ada", "vyvm", "carlos@cm-rodriguez.example");
        assertFalse(mail.isContactSendable(carlos), "neither the address nor its domain is verified");
        assertEquals(mail.sendingAddress(carlos), "Carlos y Ada <vyvm@unitetrip.com>");
        assertEquals(mail.aliasOf(carlos), "vyvm@unitetrip.com");
    }

    @Test
    public void aContactOnTheOrgsOwnCustomDomainIsTheAutomaticFrom() {
        final Organization cfpw = org("Center for Peace West", "cfpw", "info@centerforpeacewest.com");
        cfpw.setCustomDomain("centerforpeacewest.com");
        assertTrue(mail.isContactSendable(cfpw));
        assertEquals(mail.sendingAddress(cfpw), "Center for Peace West <info@centerforpeacewest.com>");
        cfpw.setMailFromMode(OrgSendingAddress.ALIAS);
        assertEquals(mail.sendingAddress(cfpw), "Center for Peace West <cfpw@unitetrip.com>", "a choice wins");
        cfpw.setMailFromMode(OrgSendingAddress.NOREPLY);
        assertEquals(mail.sendingAddress(cfpw), "Center for Peace West <no-reply@unitetrip.com>");
    }

    /**
     * Keyed on the DOMAIN, with no shared-host organization named anywhere: a deployment that names none, or an
     * organization that came to hold such a domain some other way, gets the same answer.
     */
    @Test
    public void aSharedDomainTakenAsACustomDomainStillOwnsNoMailbox() {
        assertNull(org.paulsens.trip.site.SharedSiteOrg.slug(), "no organization is named");
        mail.setSharedDomains(() -> List.of("unitetrip.com", " VisitQueenOfPeace.com "));
        final Organization host = org("Shared Host", "sharedhost", "anyone@visitqueenofpeace.com");
        host.setCustomDomain("visitqueenofpeace.com");
        assertFalse(mail.isContactSendable(host),
                "other organizations send from that domain: holding it as a site address owns none of it");
        host.setMailAddresses(List.of("anyone@visitqueenofpeace.com"));
        assertTrue(mail.isContactSendable(host), "a site administrator vouches for the address, as for anybody");
        host.setMailAddresses(null);
        mail.setSharedDomains(List::of);
        assertTrue(mail.isContactSendable(host), "a domain that is not shared is the organization's own");
    }

    /**
     * The other term alone: the organization is the shared-host one, and the shared list is EMPTY (it is a
     * setting, and somebody emptied it). Its custom domain still owns no mailbox; an ordinary organization
     * holding the same domain under the same empty list owns its own, as it always did.
     */
    @Test
    public void theSharedHostOrganizationsDomainOwnsNoMailboxWithTheSharedListEmptied() {
        mail.setSharedDomains(List::of);
        final Organization host = org("Shared Host", "sharedhost", "anyone@visitqueenofpeace.com");
        host.setCustomDomain("visitqueenofpeace.com");
        final Organization ordinary = org("Ordinary", "ordinary", "anyone@visitqueenofpeace.com");
        ordinary.setCustomDomain("visitqueenofpeace.com");
        org.paulsens.trip.site.SharedSiteOrg.install("sharedhost");
        try {
            assertFalse(mail.isContactSendable(host), "the emptied setting opens nothing for the one named");
            assertTrue(mail.isContactSendable(ordinary), "nobody else is narrowed by the name");
            host.setMailAddresses(List.of("anyone@visitqueenofpeace.com"));
            assertTrue(mail.isContactSendable(host), "a site administrator still vouches for an exact address");
        } finally {
            org.paulsens.trip.site.SharedSiteOrg.install(null);
        }
        host.setMailAddresses(null);
        assertTrue(mail.isContactSendable(host), "premise: with no organization named the domain was its own");
    }

    @Test
    public void verifiedIsNotEnoughWithoutTheSiteAdminVouching() {
        final Organization parish = org("Parish", "parish", "Parish@Gmail.Example");
        final Organization shared = org("Shared", "shared", "anyone@visitqueenofpeace.com");
        assertFalse(mail.isContactSendable(parish), "SES verified it for everyone, not for this org");
        assertFalse(mail.isContactSendable(shared), "a shared domain is everyone's, not this org's");
        parish.setMailAddresses(List.of("parish@gmail.example"));
        assertTrue(mail.isContactSendable(parish), "vouched for, case-insensitively");
        assertEquals(mail.sendingAddress(parish), "Parish <parish@gmail.example>");
        parish.setMailAddresses(List.of("someone-else@gmail.example"));
        assertFalse(mail.isContactSendable(parish));
        parish.setMailFromMode(OrgSendingAddress.CONTACT);
        assertEquals(mail.sendingAddress(parish), "Parish <parish@unitetrip.com>",
                "a stored choice that stopped being sendable falls back to automatic instead of failing every send");
    }

    @Test
    public void noSlugAndNoSendableContactMeansTheSiteFrom() {
        assertNull(mail.sendingAddress(org("Shared tier", null, "x@elsewhere.example")));
        assertNull(mail.sendingAddress(null));
        final OrgSendingAddress offSes = new OrgSendingAddress(() -> List.of("visitqueenofpeace.com"),
                List::of, () -> BASE, () -> orgs, Set::of);
        assertNull(offSes.aliasOf(org("Acme", "acme", null)), "no alias while SES does not verify the base domain");
        assertNull(offSes.noReplyAddress());
    }

    @Test
    public void onTheBaseDomainAnOrgSendsOnlyAsItself() {
        final Organization acme = org("Acme", "acme", "office@acme.example");
        org("Beta", "beta", "office@beta.example");
        assertNull(mail.fromProblem(acme, "Acme <acme@unitetrip.com>"));
        assertNull(mail.fromProblem(acme, "ACME@UNITETRIP.COM"), "case is ignored");
        assertNull(mail.fromProblem(acme, "no-reply@unitetrip.com"), "the shared no-reply is everyone's");
        assertNotNull(mail.fromProblem(acme, "beta@unitetrip.com"), "another org's alias");
        assertNotNull(mail.fromProblem(acme, "postmaster@unitetrip.com"), "a reserved mailbox");
        assertNotNull(mail.fromProblem(acme, "unclaimed@unitetrip.com"),
                "unclaimed today, but it may be another org's slug tomorrow");
        assertNull(mail.fromProblem(acme, "anything@visitqueenofpeace.com"), "other domains are the allow-list's");
        assertNull(mail.fromProblem(null, "beta@unitetrip.com"), "site-level mail is the site admin's own");
        acme.setMailFrom("Acme Tours <tours@unitetrip.com>");
        assertNull(mail.fromProblem(acme, "tours@unitetrip.com"), "a site admin's custom address is the org's");
        assertTrue(mail.isOwnAddress(acme, "tours@unitetrip.com"));
        assertTrue(mail.isOwnAddress(acme, "acme@unitetrip.com"));
        assertFalse(mail.isOwnAddress(acme, "beta@unitetrip.com"));
    }

    @Test
    public void customAddressesAndSlugsCannotTakeAReservedOrClaimedMailbox() {
        final Organization acme = org("Acme", "acme", "office@acme.example");
        final Organization beta = org("Beta", "beta", "office@beta.example");
        beta.setMailFrom("Beta Tours <tours@unitetrip.com>");
        routed = Set.of("ken");
        assertNotNull(mail.customProblem(acme, "beta@unitetrip.com"), "another org's alias");
        assertNotNull(mail.customProblem(acme, "tours@unitetrip.com"), "another org's custom address");
        assertNotNull(mail.customProblem(acme, "abuse@unitetrip.com"));
        assertNotNull(mail.customProblem(acme, "ken@unitetrip.com"), "the account's own forwarding route");
        assertNotNull(mail.customProblem(acme, "a@unverified.example"));
        assertNull(mail.customProblem(acme, "acme-trips@unitetrip.com"));
        assertNull(mail.customProblem(acme, "parish@gmail.example"), "a single verified address");
        assertNotNull(mail.slugProblem(acme, "Tours"), "the alias would be Beta's custom address");
        assertNotNull(mail.slugProblem(acme, "postmaster"));
        assertNotNull(mail.slugProblem(acme, "ken"));
        assertNull(mail.slugProblem(acme, "acme-two"));
        assertNull(mail.slugProblem(acme, " "));
        assertNull(mail.aliasOf(org("Kens", "ken", null)), "a slug that names a route never becomes an alias");
    }

    @Test
    public void aStaleCustomFromFallsBackRatherThanSendingAsSomeoneElse() {
        final Organization acme = org("Acme, Inc.", "acme", "office@acme.example");
        acme.setMailFromMode(OrgSendingAddress.CUSTOM);
        acme.setMailFrom("Acme, Inc. <a@unverified.example>");
        assertEquals(mail.sendingAddress(acme), "\"Acme, Inc.\" <acme@unitetrip.com>",
                "an unverified custom From is skipped, and a comma in the name is quoted");
        acme.setMailFrom("Acme Trips <trips@unitetrip.com>");
        assertEquals(mail.sendingAddress(acme), "Acme Trips <trips@unitetrip.com>");
        org("Beta", "trips", null);
        assertEquals(mail.sendingAddress(acme), "\"Acme, Inc.\" <acme@unitetrip.com>",
                "once another org's alias, never sent as");
    }

    @Test
    public void inboundRoutesForwardEachAliasToItsContact() {
        final Organization acme = org("Acme", "acme", "Office@Acme.example");
        acme.setMailFrom("Acme Trips <trips@unitetrip.com>");
        org("No contact", "nocontact", null);
        org("Loops", "loops", "loops@unitetrip.com");
        org("Shared tier", null, "x@elsewhere.example");
        final Map<String, OrgSendingAddress.Route> routes = mail.inboundRoutes(orgs);
        assertEquals(routes.keySet(), Set.of("acme@unitetrip.com", "trips@unitetrip.com"),
                "no contact, a contact on the base domain (a loop), and no slug all have no route");
        assertEquals(routes.get("acme@unitetrip.com").target(), "office@acme.example");
        assertEquals(routes.get("trips@unitetrip.com").orgId(), acme.getId().getValue());
    }

    @Test
    public void theAliasDomainIsAlwaysOfferedToAnOrgThatHasAnAlias() {
        final Organization acme = org("Acme", "acme", null);
        assertEquals(mail.withAliasDomain(acme, List.of("visitqueenofpeace.com")),
                List.of("unitetrip.com", "visitqueenofpeace.com"));
        assertEquals(mail.withAliasDomain(org("Shared", null, null), List.of("visitqueenofpeace.com")),
                List.of("visitqueenofpeace.com"));
        assertEquals(mail.withAliasDomain(acme, DOMAINS), DOMAINS);
    }

    @Test
    public void thePageHelpersNameWhatEachChoiceStandsFor() {
        final Organization acme = org("Acme", "acme", "office@acme.example");
        final String id = acme.getId().getValue();
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder().id("t-" + id).build();
        trip.setOrgId(id);
        assertEquals(mail.sendingAddressOf(id), "Acme <acme@unitetrip.com>");
        assertEquals(mail.sendingAddressForTrip(trip), "Acme <acme@unitetrip.com>");
        assertNull(mail.sendingAddressForTrip(null), "no trip: the caller's site From");
        assertNull(mail.sendingAddressOf(" "));
        assertEquals(mail.aliasOfOrg(id), "acme@unitetrip.com");
        assertEquals(mail.aliasOfOrg("nobody"), "");
        assertEquals(mail.storedMode(id), "");
        assertFalse(mail.isContactSendable(acme));
        assertEquals(mail.forwardTarget(id), "office@acme.example");
        assertEquals(mail.forwardTarget(org("Shared tier", null, "x@else.example").getId().getValue()), "",
                "no alias, nothing forwarded");

        final List<Map<String, Object>> asAdmin = mail.choices(id, false);
        assertEquals(asAdmin.stream().map(item -> item.get("value")).toList(),
                List.of("", OrgSendingAddress.CONTACT, OrgSendingAddress.ALIAS, OrgSendingAddress.NOREPLY));
        assertEquals(asAdmin.get(1).get("disabled"), true, "the contact cannot be chosen until it is sendable");
        assertEquals(asAdmin.get(2).get("disabled"), false);
        assertEquals(mail.choices(id, true).size(), 5, "a site admin also gets Custom");
        final List<Map<String, Object>> bare = mail.choices(org("Bare", null, null).getId().getValue(), false);
        assertEquals(bare.get(1).get("disabled"), true, "no contact at all");
        assertEquals(bare.get(2).get("disabled"), true, "no slug, no alias");

        acme.setMailFromMode(OrgSendingAddress.NOREPLY);
        assertEquals(mail.storedMode(id), OrgSendingAddress.NOREPLY);
        acme.setMailFromMode("retired-choice");
        assertEquals(mail.sendingAddress(acme), "Acme <acme@unitetrip.com>", "an unknown stored choice is automatic");
        acme.setMailFromMode(null);
        acme.setCustomDomain("acme.example");
        final OrgSendingAddress withAcmeDomain = new OrgSendingAddress(
                () -> List.of("acme.example", BASE), List::of, () -> BASE, () -> orgs, Set::of);
        assertTrue(withAcmeDomain.isContactSendable(acme));
        assertEquals(withAcmeDomain.sendingAddressOf(id), "Acme <office@acme.example>", "a sendable contact first");
    }

    /** A radio group with nothing checked posts "" (automatic), so the stored choice must always be checkable. */
    @Test
    public void theStoredChoiceIsAlwaysOfferedAndEnabled() {
        final Organization acme = org("Acme", "acme", "office@acme.example");
        final String id = acme.getId().getValue();
        acme.setMailFromMode(OrgSendingAddress.CONTACT);
        assertFalse(mail.isContactSendable(acme), "premise: the contact cannot be sent as");
        assertEquals(mail.choices(id, false).get(1).get("disabled"), false, "a stored contact choice that lapsed");
        acme.setMailFromMode(OrgSendingAddress.CUSTOM);
        acme.setMailFrom("Acme Tours <tours@unitetrip.com>");
        final List<Map<String, Object>> asOrgAdmin = mail.choices(id, false);
        assertEquals(asOrgAdmin.size(), 5, "an org admin is shown the site admin's Custom too");
        assertEquals(asOrgAdmin.get(4).get("value"), OrgSendingAddress.CUSTOM);
        assertEquals(asOrgAdmin.get(4).get("disabled"), false);
        assertTrue(asOrgAdmin.get(4).get("label").toString().contains("tours@unitetrip.com"), "naming its address");
        acme.setMailFromMode(null);
        assertEquals(mail.choices(id, false).size(), 4, "a Custom From that is not the choice is not offered");
        final Organization bare = org("Bare", null, null);
        bare.setMailFromMode(OrgSendingAddress.ALIAS);
        assertEquals(mail.choices(bare.getId().getValue(), false).get(2).get("disabled"), false,
                "a stored alias choice whose slug was cleared");
        bare.setMailFromMode(OrgSendingAddress.CUSTOM);
        assertTrue(mail.choices(bare.getId().getValue(), false).get(4).get("label").toString().endsWith("()"),
                "a Custom choice with no address left names none");
    }

    @Test
    public void composersAreRefusedAForeignMailboxOnTheBaseDomain() {
        final Organization acme = org("Acme", "acme", null);
        org("Beta", "beta", null);
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder().id("t-checked").build();
        trip.setOrgId(acme.getId().getValue());
        assertEquals(mail.checked(acme, "Acme <acme@unitetrip.com>"), "Acme <acme@unitetrip.com>");
        assertNull(mail.checked(acme, "Acme <beta@unitetrip.com>"), "another org's alias is refused");
        assertNull(mail.checked(acme, null), "the composer already refused");
        assertNull(mail.checkedForTrip(trip, "x <beta@unitetrip.com>"));
        assertEquals(mail.checkedForTrip(null, "x <beta@unitetrip.com>"), "x <beta@unitetrip.com>",
                "an org-less trip is site mail");
    }

    @Test
    public void theSendingChoiceIsTheEmailAdminsAndCustomIsASiteAdmins() throws IOException {
        final Person admin = TenancyFixtures.savedPerson("sendchoice");
        final Organization acme = TenancyFixtures.orgWithAdmin(admin, PrivilegeCommands.EMAIL_ADMIN);
        final String orgId = acme.getId().getValue();
        final OrgSendingAddress real = new OrgSendingAddress();
        final OrgCommands asAdmin = TenancyFixtures.orgsFor(admin);
        final Person bare = TenancyFixtures.savedPerson("sendbare");
        TenancyFixtures.makeOrgAdmin(acme, bare);
        TenancyFixtures.grant(acme, bare, PrivilegeCommands.WEBDEV);
        assertFalse(real.saveSendingChoice(TenancyFixtures.orgsFor(bare), orgId, OrgSendingAddress.NOREPLY, null,
                null, null), "an admin and web dev with no Email Admin grant chooses nothing");
        final Person elsewhere = TenancyFixtures.savedPerson("sendelsewhere");
        TenancyFixtures.orgWithAdmin(elsewhere, PrivilegeCommands.EMAIL_ADMIN);
        assertFalse(real.saveSendingChoice(TenancyFixtures.orgsFor(elsewhere), orgId, OrgSendingAddress.NOREPLY,
                null, null, null), "nor does another organization's admin and Email Admin");
        assertNull(stored(acme).getMailFromMode(), "nothing was saved");
        assertTrue(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.NOREPLY, null, null, null));
        assertEquals(stored(acme).getMailFromMode(), OrgSendingAddress.NOREPLY);
        assertFalse(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.CUSTOM, "A", "a", "example.com"),
                "an Email Admin cannot set a custom From");
        assertFalse(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.CONTACT, null, null, null),
                "nor choose a contact SES cannot send as");
        assertFalse(real.saveSendingChoice(asAdmin, orgId, "bogus", null, null, null));
        assertFalse(real.saveSendingChoice(TenancyFixtures.orgsFor(TenancyFixtures.savedPerson("stranger")), orgId,
                OrgSendingAddress.ALIAS, null, null, null), "a stranger cannot choose at all");
        assertTrue(real.saveSendingChoice(TenancyFixtures.asSiteAdmin(), orgId, OrgSendingAddress.CUSTOM,
                "Acme Office", "office", "example.com"));
        assertEquals(stored(acme).getMailFrom(), "Acme Office <office@example.com>");
        assertFalse(real.saveSendingChoice(TenancyFixtures.asSiteAdmin(), orgId, OrgSendingAddress.CUSTOM,
                "", "postmaster", "unitetrip.com"), "a role mailbox is never anyone's custom From");
        assertEquals(stored(acme).getMailFrom(), "Acme Office <office@example.com>", "and nothing was saved");
        assertTrue(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.CUSTOM, null, null, null),
                "an Email Admin's Save that posts the stored Custom back keeps it");
        assertEquals(stored(acme).getMailFromMode(), OrgSendingAddress.CUSTOM);
        assertEquals(stored(acme).getMailFrom(), "Acme Office <office@example.com>", "untouched");
        assertTrue(real.saveSendingChoice(asAdmin, orgId, "", null, null, null));
        assertNull(stored(acme).getMailFromMode(), "blank is automatic");
        assertNull(stored(acme).getMailFrom(), "and leaving Custom clears its address");
        assertFalse(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.CUSTOM, null, null, null),
                "once it is not the stored choice, Custom is a site admin's again");

        assertFalse(real.saveMailAddresses(asAdmin, orgId, "office@example.org"), "the allow-list is site-admin only");
        assertFalse(real.saveMailAddresses(TenancyFixtures.asSiteAdmin(), orgId, "not an address"));
        assertTrue(real.saveMailAddresses(TenancyFixtures.asSiteAdmin(), orgId, "Office@Example.org\n\n"));
        assertEquals(stored(acme).getMailAddresses(), List.of("office@example.org"));
        assertEquals(real.storedMailAddresses(orgId), "office@example.org");
        assertTrue(real.saveMailAddresses(TenancyFixtures.asSiteAdmin(), orgId, " "));
        assertNull(stored(acme).getMailAddresses());
    }

    /** The Email tab posts its choice on every Save: the stored one coming back keeps it, unchecked and unwritten. */
    @Test
    public void aSaveThatPostsTheStoredChoiceBackKeepsIt() throws IOException {
        final Person admin = TenancyFixtures.savedPerson("keepchoice");
        final Organization acme = TenancyFixtures.orgWithAdmin(admin, PrivilegeCommands.EMAIL_ADMIN);
        final String orgId = acme.getId().getValue();
        final OrgSendingAddress real = new OrgSendingAddress();
        final OrgCommands asAdmin = TenancyFixtures.orgsFor(admin);
        final Organization withContact = stored(acme);
        withContact.setContactEmail("office@example.org");
        assertTrue(DAO.getInstance().saveOrganization(withContact));
        assertTrue(real.saveMailAddresses(TenancyFixtures.asSiteAdmin(), orgId, "office@example.org"));
        assertTrue(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.CONTACT, null, null, null));
        assertTrue(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.CONTACT, null, null, null), "again");
        assertTrue(real.saveMailAddresses(TenancyFixtures.asSiteAdmin(), orgId, ""));
        assertFalse(real.isContactSendable(stored(acme)), "premise: the contact lapsed");
        assertEquals(real.choices(orgId, false).get(1).get("disabled"), false, "its choice is still checkable");
        assertTrue(real.saveSendingChoice(asAdmin, orgId, OrgSendingAddress.CONTACT, null, null, null),
                "saving the tab for anything else keeps the stored choice without re-checking it");
        assertEquals(stored(acme).getMailFromMode(), OrgSendingAddress.CONTACT);
    }

    /**
     * Leaving Custom clears the custom From, so its forwarding route goes on the next reconcile and its name on the
     * base domain is free for another organization again.
     */
    @Test
    public void leavingCustomReleasesItsRouteAndItsName() throws IOException {
        final Organization acme = TenancyFixtures.orgWithAdmin(TenancyFixtures.savedPerson("releasecustom"));
        final String orgId = acme.getId().getValue();
        final Organization withContact = stored(acme);
        withContact.setContactEmail("office@release.example");
        assertTrue(DAO.getInstance().saveOrganization(withContact));
        final OrgSendingAddress real = new OrgSendingAddress();
        final String local = ("tours" + TenancyFixtures.unique()).toLowerCase(java.util.Locale.ROOT);
        final String custom = local + "@unitetrip.com";
        assertTrue(real.saveSendingChoice(TenancyFixtures.asSiteAdmin(), orgId, OrgSendingAddress.CUSTOM,
                "Acme Tours", local, "unitetrip.com"));
        assertTrue(real.inboundRoutes(List.of(stored(acme))).containsKey(custom), "premise: it is forwarded");
        assertTrue(routed(custom), "and the save's reconcile wrote its route");
        final Organization beta = Organization.builder().name("Beta").build();
        assertNotNull(real.slugProblem(beta, local), "premise: its name is taken");

        assertTrue(real.saveSendingChoice(TenancyFixtures.asSiteAdmin(), orgId, OrgSendingAddress.ALIAS,
                null, null, null));
        assertNull(stored(acme).getMailFrom());
        assertFalse(real.inboundRoutes(List.of(stored(acme))).containsKey(custom), "no longer forwarded");
        assertFalse(routed(custom), "and the reconcile removed its route");
        assertNull(real.slugProblem(beta, local), "the name is free for another organization");
    }

    private static boolean routed(final String address) {
        return DAO.getInstance().listMailRoutes().stream().anyMatch(row -> row.address().equals(address));
    }

    private static Organization stored(final Organization org) {
        return DAO.getInstance().getOrganization(org.getId(), Cached.NO).orElseThrow();
    }
}
