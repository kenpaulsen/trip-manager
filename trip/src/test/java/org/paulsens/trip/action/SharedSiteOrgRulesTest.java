package org.paulsens.trip.action;

import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.site.SharedSiteOrg;
import org.paulsens.trip.site.SiteContext;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.asSiteAdmin;
import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.orgsFor;
import static org.paulsens.trip.action.TenancyFixtures.savedPerson;
import static org.paulsens.trip.action.TenancyFixtures.unique;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The organization whose own site answers on a shared host ({@link SharedSiteOrg}), through the real save: it
 * alone takes a shared sending domain as its custom domain, only from a site administrator, and an account made
 * on that domain joins it like an account made on any organization's site.
 */
public class SharedSiteOrgRulesTest {

    /** A shared sending domain that is not the org-site base domain: read from {@code mail.sharedDomains}. */
    private static final String SHARED_DOMAIN = sharedDomain();

    private static String sharedDomain() {
        final ConfigCommands config = new ConfigCommands();
        final String base = config.getString(KnownSettings.SITE_ORGSITES_BASE_DOMAIN);
        return MailAddressCommands.sharedDomains(config).stream().filter(domain -> !domain.equals(base))
                .findFirst().orElseThrow();
    }

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
    }

    @AfterMethod
    public void nobodyNamed() {
        SharedSiteOrg.install(null);
    }

    private static boolean saveDomain(final OrgCommands as, final Organization org, final String slug,
            final String domain) {
        return as.saveOrgEdits(org.getId().getValue(), org.getName(), null, null, null, null, slug, null, null, domain);
    }

    @Test
    public void onlyTheNamedOrganizationTakesASharedDomainAndOnlyFromASiteAdministrator() {
        final Person orgAdmin = savedPerson("shared-host-admin");
        final Organization named = orgWithAdmin(orgAdmin, PrivilegeCommands.WEBDEV);
        final Person rivalAdmin = savedPerson("rival-admin");
        final Organization rival = orgWithAdmin(rivalAdmin, PrivilegeCommands.WEBDEV);
        final String slug = "sh" + unique().toLowerCase();
        final String rivalSlug = "rv" + unique().toLowerCase();
        assertTrue(saveDomain(asSiteAdmin(), rival, rivalSlug, null));

        assertFalse(saveDomain(asSiteAdmin(), named, slug, SHARED_DOMAIN),
                "nobody is named: a shared domain is nobody's");
        assertEquals(asSiteAdmin().storedCustomDomain(named.getId().getValue()), "");

        SharedSiteOrg.install(slug);
        assertFalse(saveDomain(asSiteAdmin(), rival, null, SHARED_DOMAIN), "another organization is still refused");
        assertTrue(saveDomain(orgsFor(orgAdmin), named, null, SHARED_DOMAIN), "its own admin's post is ignored");
        assertEquals(asSiteAdmin().storedCustomDomain(named.getId().getValue()), "", "and stores nothing");
        assertTrue(saveDomain(orgsFor(rivalAdmin), rival, null, SHARED_DOMAIN));
        assertEquals(asSiteAdmin().storedCustomDomain(rival.getId().getValue()), "", "as is any other admin's");

        assertTrue(saveDomain(asSiteAdmin(), named, slug, SHARED_DOMAIN),
                "a site administrator saves it for the one");
        assertEquals(asSiteAdmin().storedCustomDomain(named.getId().getValue()), SHARED_DOMAIN);
        assertTrue(MailAddressCommands.sharedDomains(new ConfigCommands()).contains(SHARED_DOMAIN),
                "the shared list is untouched: every organization still sends from it");

        assertTrue(saveDomain(asSiteAdmin(), named, slug, ""), "and clearing it gives the host back");
        assertEquals(asSiteAdmin().storedCustomDomain(named.getId().getValue()), "");
    }

    @Test
    public void anAccountMadeOnItsHostJoinsItAndNoOtherOrganization() throws Exception {
        final Organization named = TenancyFixtures.org("Shared host");
        final Organization other = TenancyFixtures.org("Other");
        final Person newcomer = savedPerson("signs-up");
        final SiteContext onItsDomain = SiteContext.org(named.getId(), "sharedhost", SHARED_DOMAIN);
        SharedSiteOrg.install("sharedhost");

        assertTrue(onSite(onItsDomain, () -> orgsFor(newcomer).joinSiteOrgOnSignup()));
        assertTrue(asSiteAdmin().isMember(named.getId().getValue(), newcomer.getId()));
        assertFalse(asSiteAdmin().isMember(other.getId().getValue(), newcomer.getId()));

        final Person viaApi = savedPerson("signs-up-api");
        assertTrue(onSite(onItsDomain, () -> asSiteAdmin().joinSiteOrgOnSignup(viaApi.getId())));
        assertTrue(asSiteAdmin().isMember(named.getId().getValue(), viaApi.getId()));

        final Person onShared = savedPerson("signs-up-shared");
        assertFalse(onSite(SiteContext.shared(SHARED_DOMAIN), () -> orgsFor(onShared).joinSiteOrgOnSignup()),
                "while the host is a shared one an account made there joins nothing");
        assertFalse(asSiteAdmin().isMember(named.getId().getValue(), onShared.getId()));
    }
}
