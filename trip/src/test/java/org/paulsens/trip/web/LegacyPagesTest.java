package org.paulsens.trip.web;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import org.mockito.Mockito;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.site.SharedSiteOrg;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

/**
 * The hand-written page rule ({@link LegacyPages}): on an organization's host a hand-written page is that org's
 * Editable Page of the same name or a 404, never the shared text in the org's look; on a shared host a link-out page
 * redirects to the link-out organization's Editable Page; on the host of the organization whose own site answers on
 * a shared host only the addresses the data lists for it render, and nothing links out; everything else passes.
 */
public class LegacyPagesTest {

    /** The shape of the deployment's WEB-INF/legacy-pages.json, cut down; local mode links out to Acme. */
    static final String DATA = """
            {
                "_comment": ["ignored"],
                "handWritten": ["/medjugorje", "/dm", "/board"],
                "sitePages": {
                    "/medjugorje/about/mission": "mission",
                    "/dm": "dm",
                    "/dm/day1": "dm-day1",
                    "/passport": "passport",
                    "/board": "board"
                },
                "linkOut": {
                    "slug": "cfpw",
                    "localSlug": "acme",
                    "paths": ["/medjugorje/about/mission", "/dm", "/dm/day1", "/passport"]
                }
            }
            """;

    private static final SiteContext ACME = SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID), "acme",
            "acme.localhost");
    private static final SiteContext SHARED = SiteContext.shared("localhost");
    private static final Predicate<String> HAS_ALL = name -> true;
    private static final Predicate<String> HAS_NONE = name -> false;
    private static final Function<String, String> NOWHERE = name -> null;
    private static final Function<String, String> CFPW = name -> "https://cfpw.example.org/p/" + name;

    static LegacyPages data() throws IOException {
        return LegacyPages.parse(stream(DATA));
    }

    private static InputStream stream(final String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @AfterMethod
    public void uninstall() {
        LegacyPages.install(null);
        SharedSiteOrg.install(null);
    }

    /**
     * {@link #DATA} naming Acme's subdomain as the organization whose own site answers on a shared host, with the
     * prefixes and link-out addresses the rule on that host is asked about.
     */
    private static LegacyPages withSharedOrg(final String kept) throws IOException {
        return LegacyPages.parse(stream(DATA
                .replace("\"/board\"],", "\"/board\", \"/passport\", \"/5stones\"],")
                .replace("\"/dm\": \"dm\",", "\"/dm\": \"dm\", \"/medjugorje/links\": \"links\",")
                .replace("\"paths\": [", "\"paths\": [\"/medjugorje/links\", ")
                .replace("\"linkOut\"",
                        "\"sharedSiteOrg\": {\"slug\": \"acme\", \"handWritten\": [" + kept + "]}, \"linkOut\"")));
    }

    private static LegacyPages.Decision onAcme(final LegacyPages pages, final String request,
            final Predicate<String> hasPage) {
        return pages.decide(LegacyPages.canonical(request, null), ACME, hasPage, CFPW);
    }

    @Test
    public void theSharedHostOrganizationsHostRendersOnlyTheExactAddressesListedForIt() throws IOException {
        final LegacyPages pages = withSharedOrg("\"/medjugorje\"");
        Assert.assertEquals(pages.sharedOrgSlug(), "acme");
        SharedSiteOrg.install(pages.sharedOrgSlug());
        for (final String listed : List.of("/medjugorje/index.jsf", "/medjugorje/index.xhtml", "/medjugorje/",
                "/medjugorje")) {
            Assert.assertEquals(onAcme(pages, listed, HAS_NONE), LegacyPages.Decision.PASS, listed);
        }
        // CFPW answers every name, so each 404 below is one a link out was there for and was not taken.
        for (final String gone : List.of("/medjugorje/about/index.jsf", "/medjugorje/about/mission.jsf",
                "/medjugorje/links.jsf", "/passport.jsf", "/dm/day1.jsf", "/dm/index.jsf", "/5stones.jsf",
                "/medjugorje/trips/may2022.jsf", "/board/index.jsf")) {
            Assert.assertEquals(onAcme(pages, gone, HAS_NONE), LegacyPages.Decision.NOT_FOUND, gone);
        }
        Assert.assertEquals(onAcme(pages, "/dm/day1.jsf", HAS_ALL), LegacyPages.Decision.redirect("/p/dm-day1"),
                "its OWN Editable Page of the name");
        Assert.assertEquals(onAcme(pages, "/passport.jsf", HAS_ALL), LegacyPages.Decision.redirect("/p/passport"));
        Assert.assertEquals(onAcme(pages, "/board", HAS_ALL), LegacyPages.Decision.redirect("/p/board"));
        Assert.assertEquals(onAcme(pages, "/trip/details.jsf", HAS_NONE), LegacyPages.Decision.PASS,
                "not a hand-written address");
    }

    @Test
    public void aListedAddressGoesToTheOrganizationsOwnEditablePageWhenItHasOne() throws IOException {
        final LegacyPages pages = withSharedOrg("\"/dm\"");
        SharedSiteOrg.install(pages.sharedOrgSlug());
        Assert.assertEquals(onAcme(pages, "/dm", HAS_ALL), LegacyPages.Decision.redirect("/p/dm"));
        Assert.assertEquals(onAcme(pages, "/dm", HAS_NONE), LegacyPages.Decision.PASS);
        Assert.assertEquals(onAcme(pages, "/dm/day1", HAS_NONE), LegacyPages.Decision.NOT_FOUND,
                "a page under a listed address is not listed");
    }

    @Test
    public void theSharedAndEveryOtherOrganizationsHostAnswerAsWithNoOrganizationNamed() throws IOException {
        final LegacyPages pages = withSharedOrg("\"/medjugorje\"");
        SharedSiteOrg.install(pages.sharedOrgSlug());
        for (final String path : List.of("/medjugorje/about/mission", "/medjugorje/links", "/dm", "/dm/day1",
                "/passport")) {
            Assert.assertEquals(pages.decide(path, SHARED, HAS_NONE, CFPW).kind(), LegacyPages.Kind.REDIRECT, path);
        }
        Assert.assertEquals(pages.decide("/medjugorje/links", SHARED, HAS_NONE, CFPW).location(),
                "https://cfpw.example.org/p/links");
        Assert.assertEquals(pages.decide("/medjugorje", SHARED, HAS_NONE, CFPW), LegacyPages.Decision.PASS);
        final SiteContext beta = SiteContext.org(Organization.Id.from(FakeData.BETA_ORG_ID), "beta", "beta.localhost");
        Assert.assertEquals(pages.decide("/medjugorje", beta, HAS_NONE, CFPW), LegacyPages.Decision.NOT_FOUND,
                "listed for the named organization's host, and for no other");
        Assert.assertEquals(pages.decide("/dm", beta, HAS_NONE, CFPW), LegacyPages.Decision.NOT_FOUND);
        Assert.assertEquals(pages.decide("/dm", beta, HAS_ALL, CFPW), LegacyPages.Decision.redirect("/p/dm"));
        SharedSiteOrg.install(null);
        Assert.assertEquals(pages.decide("/medjugorje", ACME, HAS_NONE, CFPW), LegacyPages.Decision.NOT_FOUND,
                "nor on the named one's until the name is installed");
    }

    @Test
    public void anAddressListedForThatHostMustBeAHandWrittenAddressInCanonicalForm() throws IOException {
        Assert.assertNotNull(withSharedOrg("\"/medjugorje/about\""), "under a prefix: an address of its own");
        Assert.assertThrows(IllegalArgumentException.class, () -> withSharedOrg("\"/trip\""));
        Assert.assertThrows(IllegalArgumentException.class, () -> withSharedOrg("\"/medjugorje/index\""));
        Assert.assertThrows(IllegalArgumentException.class, () -> withSharedOrg("\"/medjugorje/\""));
        Assert.assertThrows(IllegalArgumentException.class, () -> withSharedOrg("\"medjugorje\""));
    }

    @Test
    public void everySpellingOfAnAddressComesDownToOne() {
        Assert.assertEquals(LegacyPages.canonical("/dm/index.jsf", null), "/dm");
        Assert.assertEquals(LegacyPages.canonical("/dm/", null), "/dm");
        Assert.assertEquals(LegacyPages.canonical("/dm", null), "/dm");
        Assert.assertEquals(LegacyPages.canonical("/faces", "/dm/day1.xhtml"), "/dm/day1");
        Assert.assertEquals(LegacyPages.canonical("/biy/index.faces", null), "/biy");
        Assert.assertEquals(LegacyPages.canonical("/medjugorje/links.jsf", null), "/medjugorje/links");
        Assert.assertEquals(LegacyPages.canonical("/api", "/chat/x"), "/api/chat/x");
        Assert.assertEquals(LegacyPages.canonical("/faces", null), "/");
        Assert.assertEquals(LegacyPages.canonical(null, null), "/");
        Assert.assertEquals(LegacyPages.canonical("/index.jsf", null), "/", "the site root is no hand-written page");
    }

    @Test
    public void onAnOrgHostAHandWrittenPageIsTheOrgsSitePageOfThatName() throws IOException {
        final LegacyPages pages = data();
        Assert.assertEquals(pages.decide("/board", ACME, HAS_ALL, CFPW),
                new LegacyPages.Decision(LegacyPages.Kind.REDIRECT, "/p/board"));
        Assert.assertEquals(pages.decide("/dm/day1", ACME, "dm-day1"::equals, CFPW).location(),
                "/p/dm-day1", "never the link-out site: this host's own page");
    }

    @Test
    public void onAnOrgHostAHandWrittenPageTheOrgLacksIsNotFound() throws IOException {
        final LegacyPages pages = data();
        Assert.assertEquals(pages.decide("/dm", ACME, HAS_NONE, CFPW).kind(), LegacyPages.Kind.NOT_FOUND);
        Assert.assertEquals(pages.decide("/medjugorje/trips/may2022", ACME, HAS_ALL, CFPW).kind(),
                LegacyPages.Kind.NOT_FOUND, "a hand-written page with no Editable Page name is never the shared text");
        Assert.assertEquals(pages.decide("/medjugorje", ACME, HAS_ALL, CFPW).kind(), LegacyPages.Kind.NOT_FOUND,
                "the prefix itself");
    }

    @Test
    public void onAnOrgHostEverythingElsePasses() throws IOException {
        final LegacyPages pages = data();
        for (final String path : List.of("/", "/trip/tripDetails", "/dmx", "/boards", "/page", "/passport")) {
            Assert.assertEquals(pages.decide(path, ACME, HAS_NONE, CFPW).kind(), LegacyPages.Kind.PASS, path);
        }
    }

    @Test
    public void theMarketingAndUnknownHostsAnswerLikeAnOrgWithNoPages() throws IOException {
        final LegacyPages pages = data();
        Assert.assertEquals(pages.decide("/dm", SiteContext.marketing("localhost"), HAS_NONE, CFPW).kind(),
                LegacyPages.Kind.NOT_FOUND);
        Assert.assertEquals(pages.decide("/dm", SiteContext.unknown("x.localhost"), HAS_NONE, CFPW).kind(),
                LegacyPages.Kind.NOT_FOUND);
    }

    @Test
    public void onASharedHostALinkOutPageRedirectsToTheLinkOutSite() throws IOException {
        final LegacyPages pages = data();
        Assert.assertEquals(pages.decide("/dm", SHARED, HAS_NONE, CFPW),
                new LegacyPages.Decision(LegacyPages.Kind.REDIRECT, "https://cfpw.example.org/p/dm"));
        Assert.assertEquals(pages.decide("/passport", SHARED, HAS_NONE, CFPW).location(),
                "https://cfpw.example.org/p/passport", "link-out need not be under a prefix");
    }

    @Test
    public void onASharedHostEverythingElseRendersAsItAlwaysHas() throws IOException {
        final LegacyPages pages = data();
        Assert.assertEquals(pages.decide("/dm", SHARED, HAS_NONE, NOWHERE).kind(), LegacyPages.Kind.PASS,
                "the link-out org has no such page: the hand-written one keeps rendering");
        Assert.assertEquals(pages.decide("/board", SHARED, HAS_NONE, CFPW).kind(), LegacyPages.Kind.PASS);
        Assert.assertEquals(pages.decide("/medjugorje/trips/may2022", SHARED, HAS_NONE, CFPW).kind(),
                LegacyPages.Kind.PASS, "a stale page stays as it is");
        Assert.assertEquals(pages.decide("/dm", SiteContext.shared(null), HAS_NONE, NOWHERE).kind(),
                LegacyPages.Kind.PASS, "an unbound request is the shared default");
    }

    @Test
    public void withoutDataEveryRequestPasses() {
        Assert.assertEquals(LegacyPages.NONE.decide("/dm", ACME, HAS_NONE, CFPW).kind(), LegacyPages.Kind.PASS);
        Assert.assertEquals(LegacyPages.NONE.decide("/dm", SHARED, HAS_NONE, CFPW).kind(), LegacyPages.Kind.PASS);
        Assert.assertSame(LegacyPages.installed(), LegacyPages.NONE);
    }

    @Test
    public void theLinkOutSlugIsTheLocalOneInLocalMode() throws IOException {
        final LegacyPages pages = data();
        Assert.assertEquals(pages.linkOutSlug(false), "cfpw");
        Assert.assertEquals(pages.linkOutSlug(true), "acme");
        Assert.assertNull(LegacyPages.parse(stream("{}")).linkOutSlug(false), "no link out at all");
    }

    @Test
    public void theLinkOutResolverAddressesTheOrgsOwnSiteAndOnlyItsPages() throws IOException {
        // The unit suite runs local, so the local slug (acme) is the link-out org; acme holds a "mission" page.
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getServerName()).thenReturn("localhost");
        Mockito.when(request.getServerPort()).thenReturn(8080);
        final Function<String, String> resolver = data().linkOutUrl(request);
        Assert.assertEquals(resolver.apply(FakeData.ACME_SITE_PAGE),
                "http://acme.localhost:8080/p/" + FakeData.ACME_SITE_PAGE);
        Assert.assertNull(resolver.apply("dm"), "a page acme does not have: no link out");
        Assert.assertNull(LegacyPages.NONE.linkOutUrl(request).apply("mission"), "no link-out org");
    }

    @Test
    public void theMenuLinksStraightToTheLinkOutPageOnASharedHostOnly() throws IOException {
        final LegacyPages pages = data();
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getServerName()).thenReturn("localhost");
        Mockito.when(request.getServerPort()).thenReturn(80);
        Assert.assertEquals(pages.href("/medjugorje/about/mission.jsf", SHARED, request),
                "http://acme.localhost/p/mission");
        Assert.assertEquals(pages.href("/dm", SHARED, request), "/dm", "acme has no dm page: the old address");
        Assert.assertEquals(pages.href("/medjugorje/links.jsf", SHARED, request), "/medjugorje/links.jsf");
        Assert.assertEquals(pages.href("/medjugorje/about/mission.jsf", ACME, request),
                "/medjugorje/about/mission.jsf", "an org host never links out");
        Assert.assertNull(pages.href(null, SHARED, request));
        Assert.assertEquals(pages.href("/medjugorje/about/mission.jsf", SHARED, null),
                "https://acme.unitetrip.com/p/mission", "off a request: the production address");
    }

    @Test
    public void aPageCountsOnlyWhenTheOrgHoldsItAsAPage() {
        final Organization org = new Organization();
        Assert.assertFalse(LegacyPages.holdsPage(null, "dm"));
        org.setSitePages(null);
        Assert.assertFalse(LegacyPages.holdsPage(org, "dm"));
        org.setSitePages(List.of(new SitePage("dm", "Divine Mercy", "https://example.org/dm", "HELP"),
                new SitePage("biy", "Bible", null, "HIDDEN")));
        Assert.assertFalse(LegacyPages.holdsPage(org, "dm"), "a LINK entry has no page to show");
        Assert.assertTrue(LegacyPages.holdsPage(org, "biy"), "a hidden page is still a page");
        org.setSitePages(List.of(SitePage.menu("dm", "Divine Mercy"), SitePage.builtIn(SitePage.BuiltIn.HELP)));
        Assert.assertFalse(LegacyPages.holdsPage(org, "dm"), "nor has a menu");
        Assert.assertFalse(LegacyPages.holdsPage(org, "@help"));
    }

    @Test
    public void theOrganizationsAreReadFromTheCache() {
        Assert.assertNull(LegacyPages.orgWithSlug(null));
        Assert.assertNull(LegacyPages.orgWithSlug("no-such-slug"));
        Assert.assertEquals(LegacyPages.orgWithSlug("acme").getId().getValue(), FakeData.ACME_ORG_ID);
        Assert.assertNull(LegacyPages.orgOf(SHARED));
        Assert.assertEquals(LegacyPages.orgOf(ACME).getSlug(), "acme");
        Assert.assertNull(LegacyPages.orgOf(SiteContext.org(Organization.Id.from("no-such-org"), "x", "x.localhost")));
    }

    @Test
    public void theInstalledDataIsWhatTheMenuReads() throws IOException {
        final LegacyPages pages = data();
        LegacyPages.install(pages);
        Assert.assertSame(LegacyPages.installed(), pages);
        LegacyPages.install(null);
        Assert.assertSame(LegacyPages.installed(), LegacyPages.NONE);
    }

    @Test
    public void malformedDataIsRefusedLoudly() {
        final Map<String, String> bad = Map.of(
                "not an object", "[]",
                "a relative address", "{\"handWritten\": [\"dm\"]}",
                "a suffix", "{\"sitePages\": {\"/dm/index.jsf\": \"dm\"}}",
                "a trailing /index", "{\"sitePages\": {\"/dm/index\": \"dm\"}}",
                "the root", "{\"handWritten\": [\"/\"]}",
                "a bad page name", "{\"sitePages\": {\"/dm\": \"Divine Mercy\"}}",
                "an unmapped link out", "{\"sitePages\": {}, \"linkOut\": {\"paths\": [\"/dm\"]}}");
        for (final Map.Entry<String, String> entry : bad.entrySet()) {
            Assert.assertTrue(refused(entry.getValue()), entry.getKey() + " was accepted");
        }
        Assert.assertThrows(IOException.class, () -> LegacyPages.parse(stream("{not json")));
    }

    private static boolean refused(final String json) {
        try {
            LegacyPages.parse(stream(json));
            return false;
        } catch (final IllegalArgumentException | IOException expected) {
            return expected instanceof IllegalArgumentException;
        }
    }

    @Test
    public void aLinkOutCarriesTheLanguageTheVisitorChoseWheneverTheOtherSiteOffersIt() {
        final List<Language> offered = List.of(Language.English, Language.Spanish, Language.Croatian);
        final String param = RequestLocale.CHOICE + "=";
        Assert.assertEquals(LegacyPages.langParam(Language.Spanish, offered, Language.Spanish), param + "es");
        Assert.assertEquals(LegacyPages.langParam(Language.English, offered, Language.English), param + "en",
                "its default too: that site may otherwise follow its own cookie or the browser");
        Assert.assertEquals(SitePage.withQuery("https://cfpw.example.org/p/dm",
                LegacyPages.langParam(Language.Spanish, offered, Language.Spanish)),
                "https://cfpw.example.org/p/dm?lang=es", "the short address has no query string of its own");
        Assert.assertEquals(LegacyPages.langParam(Language.Spanish, offered, null), "",
                "an inferred language is not sent: that site would remember it as a pick");
        Assert.assertEquals(LegacyPages.langParam(Language.English, offered, Language.Spanish), "",
                "a stale choice this page is not in (a one-language host, a pick it does not offer) is not sent");
        Assert.assertEquals(LegacyPages.langParam(Language.English, List.of(Language.English), Language.English), "",
                "a one-language site needs no parameter");
        Assert.assertEquals(LegacyPages.langParam(Language.Spanish, List.of(Language.English), Language.Spanish), "",
                "a language the other site does not offer is not asked for");
    }

    private static final List<Language> ALL = List.of(Language.English, Language.Spanish, Language.Croatian);

    @Test
    public void aChoiceIsAPickOnThisRequestBeforeTheLangCookie() {
        Assert.assertTrue(RequestLocale.choiceOf(null, ALL).isEmpty(), "no request, no choice");
        Assert.assertTrue(RequestLocale.choiceOf(Mockito.mock(HttpServletRequest.class), ALL).isEmpty());
        final HttpServletRequest cookie = Mockito.mock(HttpServletRequest.class);
        Mockito.when(cookie.getCookies()).thenReturn(new Cookie[] {new Cookie(RequestLocale.CHOICE, "es")});
        Assert.assertEquals(RequestLocale.choiceOf(cookie, ALL).orElseThrow(), Language.Spanish);
        final HttpServletRequest garbage = Mockito.mock(HttpServletRequest.class);
        Mockito.when(garbage.getCookies()).thenReturn(new Cookie[] {new Cookie(RequestLocale.CHOICE, "zz")});
        Assert.assertTrue(RequestLocale.choiceOf(garbage, ALL).isEmpty(), "a language this build does not speak");
        final HttpServletRequest both = Mockito.mock(HttpServletRequest.class);
        Mockito.when(both.getCookies()).thenReturn(new Cookie[] {new Cookie(RequestLocale.CHOICE, "es")});
        Mockito.when(both.getMethod()).thenReturn("GET");
        Mockito.when(both.getQueryString()).thenReturn("x=1&" + RequestLocale.CHOICE + "=hr");
        Assert.assertEquals(RequestLocale.choiceOf(both, ALL).orElseThrow(), Language.Croatian, "a pick now wins");
        Assert.assertEquals(RequestLocale.choiceOf(both, List.of(Language.English, Language.Spanish)).orElseThrow(),
                Language.Spanish, "a pick the site does not offer leaves the cookie's choice, as the page does");
    }
}
