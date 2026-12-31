package org.paulsens.trip.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.site.SharedSiteOrg;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * {@link LegacyPageFilter}: loads the deployment's data, answers a hand-written page on an org host with that org's
 * Editable Page or a 404, links out on a shared host, and otherwise hands the request on untouched -- never touching
 * the session either way (the anonymous rule).
 */
public class LegacyPageFilterTest {

    private static final SiteContext ACME = SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID), "acme",
            "acme.localhost");
    private static final SiteContext SHARED = SiteContext.shared("localhost");

    private HttpServletRequest request;
    private HttpServletResponse response;
    private FilterChain chain;

    /**
     * The fake data seeds on the DAO's first use; that must not happen inside a test's org-site binding, where the
     * seed's own tenant checks would refuse it.
     */
    @BeforeClass
    public void seedOutsideAnySite() {
        DAO.getInstance().getOrganizations(Cached.NO);
    }

    @BeforeMethod
    public void setUp() {
        request = Mockito.mock(HttpServletRequest.class);
        response = Mockito.mock(HttpServletResponse.class);
        chain = Mockito.mock(FilterChain.class);
        Mockito.when(request.getContextPath()).thenReturn("");
        Mockito.when(request.getServerName()).thenReturn("localhost");
        Mockito.when(request.getServerPort()).thenReturn(8080);
    }

    @AfterMethod
    public void uninstall() {
        LegacyPages.install(null);
        SharedSiteOrg.install(null);
    }

    private static FilterConfig configServing(final String param, final String resource, final String body) {
        final FilterConfig config = Mockito.mock(FilterConfig.class);
        final ServletContext context = Mockito.mock(ServletContext.class);
        Mockito.when(config.getInitParameter(LegacyPageFilter.CONFIG_PARAM)).thenReturn(param);
        Mockito.when(config.getServletContext()).thenReturn(context);
        if (body != null) {
            Mockito.when(context.getResourceAsStream(resource))
                    .thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        }
        return config;
    }

    private static LegacyPageFilter loaded() throws ServletException {
        final LegacyPageFilter filter = new LegacyPageFilter();
        filter.init(configServing(null, LegacyPageFilter.DEFAULT_CONFIG, LegacyPagesTest.DATA));
        return filter;
    }

    private void get(final LegacyPageFilter filter, final SiteContext site, final String servletPath)
            throws Exception {
        Mockito.when(request.getServletPath()).thenReturn(servletPath);
        onSite(site, () -> run(filter));
    }

    private Void run(final LegacyPageFilter filter) throws IOException, ServletException {
        filter.doFilter(request, response, chain);
        return null;
    }

    /**
     * Starting the filter is what names the organization answering on a shared host: nothing else installs it, and
     * data naming none (or no data at all) names none again.
     */
    @Test
    public void startingTheFilterInstallsTheOrganizationTheDataNames() throws ServletException {
        Assert.assertNull(SharedSiteOrg.slug());
        new LegacyPageFilter().init(configServing(null, LegacyPageFilter.DEFAULT_CONFIG,
                "{\"handWritten\": [\"/dm\"], \"sharedSiteOrg\": {\"slug\": \" beta \", \"handWritten\": []}}"));
        Assert.assertEquals(SharedSiteOrg.slug(), "beta");
        Assert.assertEquals(LegacyPages.installed().sharedOrgSlug(), "beta");

        loaded();
        Assert.assertNull(SharedSiteOrg.slug(), "data that names no organization takes the name away again");

        SharedSiteOrg.install("beta");
        new LegacyPageFilter().init(configServing(null, LegacyPageFilter.DEFAULT_CONFIG, null));
        Assert.assertNull(SharedSiteOrg.slug(), "and so does a deployment with no data file");
    }

    /**
     * The product's own organization can never be the one: data naming its subdomain fails the start.
     */
    @Test
    public void dataNamingTheProductsOwnSubdomainFailsTheStart() {
        final FilterConfig config = configServing(null, LegacyPageFilter.DEFAULT_CONFIG,
                "{\"sharedSiteOrg\": {\"slug\": \"" + Organization.PLATFORM_SLUG + "\"}}");
        Assert.assertThrows(ServletException.class, () -> new LegacyPageFilter().init(config));
        Assert.assertNull(SharedSiteOrg.slug());
    }

    /**
     * The whole path of an old trip link, on stored rows: Beta is named as the organization answering on a shared
     * host, and Acme's trip goes on to Acme's site only while Acme grants Beta its trips.
     */
    @Test
    public void aTripPartnersTripGoesOnToItsOwnSiteFromTheNamedOrganizationsHost() throws Exception {
        final SiteContext beta = SiteContext.org(Organization.Id.from(FakeData.BETA_ORG_ID), "beta", "beta.localhost");
        final LegacyPageFilter filter = loaded();
        SharedSiteOrg.install("beta");
        Mockito.when(request.getMethod()).thenReturn("GET");
        Mockito.when(request.getRequestURI()).thenReturn("/trip/tripDetails.jsf");
        Mockito.when(request.getParameter(OldTripLinks.TRIP_PARAM)).thenReturn(FakeData.ACME_TRIP_ID);
        try {
            get(filter, beta, "/trip/tripDetails.jsf");
            Mockito.verify(chain).doFilter(request, response);
            Mockito.verify(response, Mockito.never()).sendRedirect(ArgumentMatchers.anyString());

            partners(FakeData.ACME_ORG_ID, List.of(FakeData.BETA_ORG_ID));
            get(filter, beta, "/trip/tripDetails.jsf");
            Mockito.verify(response).sendRedirect(
                    "http://acme.localhost:8080/trip/tripDetails.jsf?trip=" + FakeData.ACME_TRIP_ID);

            // A ticket's link keeps its code through the real request; a return target stays behind.
            Mockito.when(request.getRequestURI()).thenReturn("/trip/ticket.jsf");
            Mockito.when(request.getParameter("t")).thenReturn("ABCD-EFGH");
            Mockito.when(request.getParameter("to")).thenReturn("/trip/tripDetails.jsf");
            get(filter, beta, "/trip/ticket.jsf");
            Mockito.verify(response).sendRedirect(
                    "http://acme.localhost:8080/trip/ticket.jsf?trip=" + FakeData.ACME_TRIP_ID + "&t=ABCD-EFGH");
            Mockito.when(request.getRequestURI()).thenReturn("/trip/tripDetails.jsf");
            Mockito.verify(request, Mockito.never()).getSession();
            Mockito.verify(request, Mockito.never()).getSession(ArgumentMatchers.anyBoolean());

            Mockito.clearInvocations(response, chain);
            get(filter, ACME, "/trip/tripDetails.jsf");
            Mockito.verify(response, Mockito.never()).sendRedirect(ArgumentMatchers.anyString());
        } finally {
            partners(FakeData.ACME_ORG_ID, null);
            SharedSiteOrg.install(null);
        }
    }

    private static void partners(final String orgId, final List<String> partnerIds) throws IOException {
        final DAO dao = DAO.getInstance();
        final Organization org = dao.getOrganization(Organization.Id.from(orgId), Cached.NO).orElseThrow();
        org.setTripPartnerIds(partnerIds);
        Assert.assertTrue(dao.saveOrganization(org));
    }

    @Test
    public void onAnOrgHostTheOrgsOwnSitePageIsWhereAHandWrittenPageGoes() throws Exception {
        get(loaded(), ACME, "/board/index.jsf");
        Mockito.verify(response).sendRedirect("/p/board");
        Mockito.verifyNoInteractions(chain);
    }

    @Test
    public void onAnOrgHostAHandWrittenPageTheOrgLacksIs404() throws Exception {
        get(loaded(), ACME, "/dm/day1.jsf");
        Mockito.verify(response).sendError(HttpServletResponse.SC_NOT_FOUND);
        Mockito.verifyNoInteractions(chain);
        Mockito.verify(request, Mockito.never()).getSession();
        Mockito.verify(request, Mockito.never()).getSession(ArgumentMatchers.anyBoolean());
    }

    /**
     * On the host of the organization answering on a shared host: the one address the data lists renders, and a
     * link-out address is a 404 even while the link-out organization holds its page.
     */
    @Test
    public void onTheNamedOrganizationsHostOnlyAListedAddressRendersAndNothingLinksOut() throws Exception {
        final SiteContext beta = SiteContext.org(Organization.Id.from(FakeData.BETA_ORG_ID), "beta", "beta.localhost");
        final LegacyPageFilter filter = new LegacyPageFilter();
        filter.init(configServing(null, LegacyPageFilter.DEFAULT_CONFIG, LegacyPagesTest.DATA.replace("\"linkOut\"",
                "\"sharedSiteOrg\": {\"slug\": \"beta\", \"handWritten\": [\"/medjugorje\"]}, \"linkOut\"")));
        try {
            get(filter, beta, "/medjugorje/index.jsf");
            Mockito.verify(chain).doFilter(request, response);
            get(filter, beta, "/medjugorje/about/mission.jsf");
            Mockito.verify(response).sendError(HttpServletResponse.SC_NOT_FOUND);
            Mockito.verify(response, Mockito.never()).sendRedirect(ArgumentMatchers.anyString());
            Mockito.verify(chain).doFilter(request, response);
        } finally {
            SharedSiteOrg.install(null);
        }
    }

    @Test
    public void onASharedHostALinkOutPageGoesToTheLinkOutOrgsSite() throws Exception {
        get(loaded(), SHARED, "/medjugorje/about/mission.jsf");
        Mockito.verify(response).sendRedirect("http://acme.localhost:8080/p/mission");
        Mockito.verifyNoInteractions(chain);
    }

    @Test
    public void everythingElsePassesUntouched() throws Exception {
        final LegacyPageFilter filter = loaded();
        get(filter, SHARED, "/dm/day1.jsf");
        get(filter, SHARED, "/medjugorje/trips/may2022.jsf");
        get(filter, ACME, "/trip/tripDetails.jsf");
        Mockito.verify(chain, Mockito.times(3)).doFilter(request, response);
        Mockito.verify(response, Mockito.never()).sendRedirect(ArgumentMatchers.anyString());
        Mockito.verify(response, Mockito.never()).sendError(ArgumentMatchers.anyInt());
    }

    @Test
    public void initInstallsTheDataForTheMenu() throws Exception {
        loaded();
        Assert.assertNotSame(LegacyPages.installed(), LegacyPages.NONE);
    }

    @Test
    public void aNamedResourceIsReadInstead() throws Exception {
        final LegacyPageFilter filter = new LegacyPageFilter();
        filter.init(configServing(" /WEB-INF/other.json ", "/WEB-INF/other.json", LegacyPagesTest.DATA));
        get(filter, ACME, "/dm/index.jsf");
        Mockito.verify(response).sendError(HttpServletResponse.SC_NOT_FOUND);
    }

    @Test
    public void withoutTheDataFileEveryRequestPasses() throws Exception {
        final LegacyPageFilter filter = new LegacyPageFilter();
        filter.init(configServing("", LegacyPageFilter.DEFAULT_CONFIG, null));
        get(filter, ACME, "/dm/index.jsf");
        Mockito.verify(chain).doFilter(request, response);
        Assert.assertSame(LegacyPages.installed(), LegacyPages.NONE);
    }

    @Test
    public void unreadableDataFailsTheStart() {
        final LegacyPageFilter filter = new LegacyPageFilter();
        final String relative = "{\"handWritten\": [\"dm\"]}";
        Assert.assertThrows(ServletException.class,
                () -> filter.init(configServing(null, LegacyPageFilter.DEFAULT_CONFIG, relative)));
        Assert.assertThrows(ServletException.class,
                () -> filter.init(configServing(null, LegacyPageFilter.DEFAULT_CONFIG, "{not json")));
    }

    @Test
    public void aNonHttpRequestPasses() throws Exception {
        final ServletRequest plain = Mockito.mock(ServletRequest.class);
        final ServletResponse plainResponse = Mockito.mock(ServletResponse.class);
        loaded().doFilter(plain, plainResponse, chain);
        Mockito.verify(chain).doFilter(plain, plainResponse);
        final ServletResponse other = Mockito.mock(ServletResponse.class);
        loaded().doFilter(request, other, chain);
        Mockito.verify(chain).doFilter(request, other);
    }
}
