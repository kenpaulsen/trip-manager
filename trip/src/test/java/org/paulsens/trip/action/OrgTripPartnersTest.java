package org.paulsens.trip.action;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.mockito.Mockito;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.LogCapture;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.asSiteAdmin;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.orgsFor;
import static org.paulsens.trip.action.TenancyFixtures.reread;
import static org.paulsens.trip.action.TenancyFixtures.savedPerson;
import static org.paulsens.trip.action.TenancyFixtures.unique;

/**
 * {@link OrgTripPartners}, the granting half of trip partners: an org's admins name a partner by its SITE ADDRESS,
 * every address that cannot be granted gets one refusal, and only the org's admins may write.
 */
public class OrgTripPartnersTest {

    private static final String NO_SUCH_SITE = "No organization site at that address can be added as a partner.";

    private final Map<String, SiteContext> hosts = new HashMap<>();
    private Person admin;
    private Organization grantor;
    private Organization partner;

    @BeforeMethod
    public void twoHostedOrganizations() throws IOException {
        admin = savedPerson("Grantor");
        grantor = withSlug(orgWithAdmin(admin), "grant" + suffix());
        partner = withSlug(orgWithAdmin(savedPerson("Partner")), "part" + suffix());
        hosts.clear();
        hosts.put(grantor.getSlug() + ".unitetrip.com", site(grantor));
        hosts.put(partner.getSlug() + ".unitetrip.com", site(partner));
        hosts.put("partner.example.org", site(partner));    // the partner's custom domain
        hosts.put("unitetrip.com", SiteContext.org(Organization.Id.from("0f0f0f0f-0000-4000-8000-000000000001"),
                Organization.PLATFORM_SLUG, "unitetrip.com"));
    }

    private static String suffix() {
        return unique().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static Organization withSlug(final Organization org, final String slug) throws IOException {
        final Organization fresh = reread(org);
        fresh.setSlug(slug);
        Assert.assertTrue(DAO.getInstance().saveOrganization(fresh));
        return reread(fresh);
    }

    private static SiteContext site(final Organization org) {
        return SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
    }

    private OrgTripPartners beanFor(final Person caller) {
        final SiteCommands sites = Mockito.mock(SiteCommands.class);
        Mockito.when(sites.orgSiteUrlOf(Mockito.any()))
                .thenAnswer(call -> "https://" + call.<Organization>getArgument(0).getSlug() + ".unitetrip.com/");
        final OrgTripPartners bean = new OrgTripPartners();
        bean.setSources(orgsFor(caller), sites,
                host -> hosts.getOrDefault(host, SiteContext.shared(host)),
                () -> DAO.getInstance().getOrganizations(Cached.NO),
                id -> DAO.getInstance().getOrganization(id, Cached.NO));
        return bean;
    }

    private String grantorId() {
        return grantor.getId().getValue();
    }

    private String partnerId() {
        return partner.getId().getValue();
    }

    @Test
    public void anAddressIsReducedToItsHost() {
        Assert.assertEquals(OrgTripPartners.hostOf("Partner.UniteTrip.com"), "partner.unitetrip.com");
        Assert.assertEquals(OrgTripPartners.hostOf(" https://partner.unitetrip.com:443/trip/x?y=1#z "),
                "partner.unitetrip.com");
        Assert.assertEquals(OrgTripPartners.hostOf("http://user@partner.localhost:8080"), "partner.localhost");
        Assert.assertEquals(OrgTripPartners.hostOf("partner.unitetrip.com."), "partner.unitetrip.com");
        Assert.assertNull(OrgTripPartners.hostOf(null));
        Assert.assertNull(OrgTripPartners.hostOf("   "));
        Assert.assertNull(OrgTripPartners.hostOf("https:///path"));
        Assert.assertNull(OrgTripPartners.hostOf("not a host!"));
    }

    @Test
    public void anAdminSharesByAddressAndRemoves() {
        final OrgTripPartners bean = beanFor(admin);
        Assert.assertTrue(bean.add(grantorId(), "https://" + partner.getSlug() + ".unitetrip.com/"));
        Assert.assertEquals(reread(grantor).getTripPartnerIds(), List.of(partnerId()));
        Assert.assertTrue(bean.add(grantorId(), "partner.example.org"), "the custom domain names the same org");
        Assert.assertEquals(reread(grantor).getTripPartnerIds(), List.of(partnerId()), "never twice");
        Assert.assertEquals(bean.partnersOf(grantorId()).stream().map(OrgTripPartners.Partner::id).toList(),
                List.of(partnerId()));
        Assert.assertEquals(bean.partnersOf(grantorId()).getFirst().siteUrl(),
                "https://" + partner.getSlug() + ".unitetrip.com/");

        Assert.assertTrue(bean.remove(grantorId(), partnerId()));
        Assert.assertTrue(reread(grantor).tripPartners().isEmpty());
        Assert.assertTrue(bean.remove(grantorId(), partnerId()), "removing what is gone is a quiet success");
    }

    @Test
    public void everyAddressThatCannotBeGrantedGetsTheSameRefusal() {
        final OrgTripPartners bean = beanFor(admin);
        try (LogCapture logged = LogCapture.of(TripUtilCommands.class)) {
            Assert.assertFalse(bean.add(grantorId(), "nobody.unitetrip.com"), "unknown");
            Assert.assertFalse(bean.add(grantorId(), grantor.getSlug() + ".unitetrip.com"), "its own site");
            Assert.assertFalse(bean.add(grantorId(), "unitetrip.com"), "the product's own site");
            Assert.assertFalse(bean.add(grantorId(), "www.visitqueenofpeace.com"), "a shared site");
            Assert.assertFalse(bean.add(grantorId(), ""), "nothing typed");
            final List<String> refusals = logged.lines().stream().map(LogCapture.Line::message)
                    .filter(line -> line.contains("SEVERITY_ERROR") || line.contains("ERROR"))
                    .toList();
            Assert.assertEquals(refusals.size(), 5, String.valueOf(logged.lines()));
            Assert.assertTrue(refusals.stream().allMatch(line -> line.contains(NO_SUCH_SITE)), refusals.toString());
        }
        Assert.assertTrue(reread(grantor).tripPartners().isEmpty());
    }

    @Test
    public void onlyTheOrgsAdminsMayGrant() {
        final Person member = savedPerson("Member");
        final OrgTripPartners bean = beanFor(member);
        Assert.assertFalse(bean.canEdit(grantorId()));
        Assert.assertFalse(bean.canView(grantorId()), "a stranger does not see the org's partner lists");
        Assert.assertFalse(bean.add(grantorId(), partner.getSlug() + ".unitetrip.com"));
        Assert.assertTrue(bean.partnersOf(grantorId()).isEmpty());
        Assert.assertTrue(bean.sharingWith(grantorId()).isEmpty());
        Assert.assertTrue(reread(grantor).tripPartners().isEmpty());

        Assert.assertTrue(beanFor(admin).add(grantorId(), partner.getSlug() + ".unitetrip.com"));
        Assert.assertFalse(bean.remove(grantorId(), partnerId()));
        Assert.assertEquals(reread(grantor).getTripPartnerIds(), List.of(partnerId()), "still shared");
    }

    @Test
    public void anOrgWithoutASiteOfItsOwnCannotGrant() throws IOException {
        final Person siteless = savedPerson("Siteless");
        final Organization noSite = orgWithAdmin(siteless);
        final OrgTripPartners bean = beanFor(siteless);
        Assert.assertFalse(bean.hasOwnSite(noSite.getId().getValue()));
        Assert.assertFalse(bean.add(noSite.getId().getValue(), partner.getSlug() + ".unitetrip.com"));
        Assert.assertTrue(reread(noSite).tripPartners().isEmpty());
        Assert.assertTrue(beanFor(admin).hasOwnSite(grantorId()));
    }

    /** The product's own organization has a site, but its grant could never list: refused like a siteless org. */
    @Test
    public void thePlatformOrganizationCannotGrant() {
        final Person platformAdmin = savedPerson("Platform");
        Assert.assertTrue(asSiteAdmin().setOrgAdmin(FakeData.PLATFORM_ORG_ID, platformAdmin.getId(), true));
        try {
            final OrgTripPartners bean = beanFor(platformAdmin);
            Assert.assertTrue(bean.canEdit(FakeData.PLATFORM_ORG_ID), "its admin may edit the org");
            Assert.assertFalse(bean.hasOwnSite(FakeData.PLATFORM_ORG_ID), "the panel shows its needs-a-site note");
            Assert.assertFalse(bean.add(FakeData.PLATFORM_ORG_ID, partner.getSlug() + ".unitetrip.com"));
            Assert.assertTrue(DAO.getInstance()
                    .getOrganization(Organization.Id.from(FakeData.PLATFORM_ORG_ID), Cached.NO)
                    .orElseThrow().tripPartners().isEmpty());
        } finally {
            asSiteAdmin().setOrgAdmin(FakeData.PLATFORM_ORG_ID, platformAdmin.getId(), false);
        }
    }

    @Test
    public void thePartnerSeesWhoSharesWithIt() {
        Assert.assertTrue(beanFor(admin).add(grantorId(), partner.getSlug() + ".unitetrip.com"));
        final Person partnerAdmin = reread(partner).getAdminIds().stream().findFirst()
                .flatMap(id -> DAO.getInstance().getPerson(id, Cached.NO)).orElseThrow();
        Assert.assertEquals(beanFor(partnerAdmin).sharingWith(partnerId()).stream()
                .map(OrgTripPartners.Partner::id).toList(), List.of(grantorId()));
        Assert.assertTrue(beanFor(partnerAdmin).partnersOf(partnerId()).isEmpty(), "sharing is one-way");
    }

    @Test
    public void grantorsAreOnlyOrgsWithASiteOfTheirOwnAndNeverThePlatform() {
        final String receiver = "11111111-aaaa-4aaa-8aaa-111111111111";
        final Organization hosted = grantorFor("cfpw", receiver);
        final Organization siteless = grantorFor(null, receiver);
        final Organization platform = grantorFor(Organization.PLATFORM_SLUG, receiver);
        final Organization unrelated = grantorFor("other");
        Assert.assertEquals(OrgTripPartners.grantorsOf(receiver, List.of(hosted, siteless, platform, unrelated)),
                List.of(hosted));
        Assert.assertTrue(OrgTripPartners.grantorsOf(null, List.of(hosted)).isEmpty());
        Assert.assertTrue(OrgTripPartners.grantorsOf(receiver, null).isEmpty());
        Assert.assertTrue(OrgTripPartners.grantorsOf(hosted.getId().getValue(), List.of(hosted)).isEmpty(),
                "never itself");
    }

    private static Organization grantorFor(final String slug, final String... partners) {
        final Organization org = new Organization();
        org.setId(Organization.Id.from(UUID.randomUUID().toString()));
        org.setName("O " + slug);
        org.setSlug(slug);
        org.setTripPartnerIds(partners.length == 0 ? null : List.of(partners));
        return org;
    }

    @Test
    public void aWebDevSaveKeepsTheGrantedPartners() {
        Assert.assertTrue(beanFor(admin).add(grantorId(), partner.getSlug() + ".unitetrip.com"));
        final Organization base = reread(grantor);
        final Organization edited = reread(grantor);
        edited.setTripPartnerIds(null);
        edited.setName("Renamed " + unique());
        OrgSaveScope.SITE_CONFIG.carry(edited, base);
        Assert.assertEquals(base.getTripPartnerIds(), List.of(partnerId()),
                "a web dev's save carries its own fields onto the stored row, never the partners");
        Assert.assertEquals(Optional.ofNullable(base.getName()).orElse(""), edited.getName());
    }
}
