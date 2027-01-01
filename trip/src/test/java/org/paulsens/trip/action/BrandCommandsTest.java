package org.paulsens.trip.action;

import jakarta.faces.context.FacesContext;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.web.Sessions;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.runOnSite;

/**
 * The {@code #{brand}} bean: an org host draws ONLY on the org's own Branding settings (blank = the neutral
 * platform default, never the shared site's look), every other host gets the neutral / empty answers, and
 * nothing unsafe for an attribute ever leaves it.
 */
public class BrandCommandsTest {

    private static final Organization.Id ACME = Organization.Id.from(FakeData.ACME_ORG_ID);
    private static final SiteContext ACME_SITE = SiteContext.org(ACME, "acme", "acme.unitetrip.com");
    /** What an org that has chosen no background color paints: the palette's own tint, not a fixed grey. */
    private static final String PALETTE_BG =
            "--site-bg:none;--site-bg-color:" + BrandCommands.PALETTE_BACKGROUND;

    /** Fresh per method: the seams a test sets (dark flag, org lookup) must not leak into the next one. */
    private BrandCommands brand;

    @BeforeClass
    public void seed() {
        DAO.getInstance();      // local mode: FakeData seeds Acme
    }

    @BeforeMethod
    public void freshBean() {
        brand = new BrandCommands();
    }

    /** Acme is shared with every other test class: whatever a test set on it is taken off again. */
    @AfterMethod
    public void restoreAcme() throws IOException {
        final Organization fresh = DAO.getInstance().getOrganization(ACME, Cached.NO).orElseThrow();
        if (!fresh.getSettingsOverrides().isEmpty() || fresh.getContactEmail() != null) {
            fresh.getSettingsOverrides().clear();
            fresh.setContactEmail(null);
            Assert.assertTrue(DAO.getInstance().saveOrganization(fresh));
        }
    }

    @Test
    public void offAnOrgHostEverythingIsNeutral() {
        assertNeutral("no bound request");
        runOnSite(SiteContext.shared("www.visitqueenofpeace.com"), () -> assertNeutral("the shared site"));
        runOnSite(SiteContext.marketing("unitetrip.com"), () -> assertNeutral("the marketing host"));
    }

    private void assertNeutral(final String where) {
        Assert.assertEquals(brand.getTheme(), BrandCommands.DEFAULT_THEME_LIGHT, where);
        Assert.assertEquals(brand.getLayoutCss(), "layout-light", where);
        Assert.assertFalse(brand.isDark(), where);
        Assert.assertNull(brand.getLogoUrl(), where);
        Assert.assertNull(brand.getWordmark(), where);
        Assert.assertNull(brand.getFaviconHref(), where + ": the shared page keeps its own favicon link");
        Assert.assertNull(brand.getOgImage(), where);
        Assert.assertNull(brand.getRootStyle(), where + ": the shared stylesheet keeps its own fallback");
        Assert.assertNull(brand.getFooterTitle(), where);
        Assert.assertNull(brand.getFooterText(), where);
        Assert.assertNull(brand.getFooterTitleStyle(), where);
        Assert.assertNull(brand.getFooterTextStyle(), where);
        Assert.assertNull(brand.getFooterLinksStyle(), where);
        Assert.assertNull(brand.getContactName(), where);
        Assert.assertNull(brand.getContactPhone(), where);
        Assert.assertNull(brand.getContactEmail(), where);
        Assert.assertFalse(brand.isShowContact(), where);
        Assert.assertNull(brand.getDonateUrl(), where);
        Assert.assertFalse(brand.isShowDonate(), where);
        Assert.assertNull(brand.getDonateText(), where);
        Assert.assertFalse(brand.isDonatePaypalImage(), where);
        Assert.assertNull(brand.getSiteTitle(), where);
        Assert.assertNull(brand.orgAnalyticsId(), where + ": only an org host has an org's own id");
    }

    @Test
    public void anOrgHostWithNoSettingsGetsThePlatformDefaultsAndItsOwnName() {
        runOnSite(ACME_SITE, this::assertAcmeHasThePlatformDefaults);
    }

    private void assertAcmeHasThePlatformDefaults() {
        Assert.assertEquals(brand.getTheme(), BrandCommands.DEFAULT_THEME_LIGHT, "no palette: medj");
        Assert.assertEquals(brand.getLayoutCss(), "layout-light");
        Assert.assertNull(brand.getLogoUrl());
        Assert.assertEquals(brand.getWordmark(), "Acme Inc", "no logo: the name is the wordmark");
        Assert.assertEquals(brand.getFaviconHref(), BrandCommands.NO_FAVICON,
                "no icon: the browser must not fetch the shared site's /favicon.ico");
        Assert.assertNull(brand.getOgImage(), "no image and no logo: no preview picture");
        Assert.assertEquals(brand.getRootStyle(), PALETTE_BG,
                "no image and no chosen color: a plain dark page, never the shared site's photograph");
        Assert.assertEquals(brand.getFooterTitle(), "Acme Inc");
        Assert.assertNull(brand.getFooterText());
        Assert.assertNull(brand.getFooterTitleStyle(), "no color chosen: the theme's own footer color");
        Assert.assertNull(brand.getFooterTextStyle());
        Assert.assertNull(brand.getContactName());
        Assert.assertNull(brand.getContactPhone());
        Assert.assertNull(brand.getContactEmail(), "Acme's profile has no contact email");
        Assert.assertFalse(brand.isShowContact());
        Assert.assertNull(brand.getDonateUrl());
        Assert.assertFalse(brand.isShowDonate());
        Assert.assertEquals(brand.getDonateTitle(), "Donate");
        Assert.assertNull(brand.getDonateText());
        Assert.assertEquals(brand.getSidebarTitle(), "Trips");
        Assert.assertNull(brand.getSiteTitle(), "blank: the page title falls back to the org name");
        Assert.assertNull(brand.orgAnalyticsId(), "blank means no tag, never the shared site's id");
    }

    @Test
    public void anOrgHostWithSettingsAnswersEachOne() throws IOException {
        setAcme(Map.ofEntries(
                Map.entry(KnownSettings.SITE_THEME_PALETTE.getName(), "green"),
                Map.entry(KnownSettings.SITE_LOGO_URL.getName(), "https://cdn.acme.example/logo.png"),
                Map.entry(KnownSettings.SITE_FAVICON_URL.getName(), "https://cdn.acme.example/favicon.ico"),
                Map.entry(KnownSettings.SITE_OG_IMAGE_URL.getName(), "https://cdn.acme.example/og.png"),
                Map.entry(KnownSettings.SITE_BACKGROUND_URL.getName(), "https://cdn.acme.example/bg.jpg"),
                Map.entry(KnownSettings.SITE_FOOTER_TITLE.getName(), "Acme Pilgrimages"),
                Map.entry(KnownSettings.SITE_FOOTER_TEXT.getName(), "A registered charity"),
                Map.entry(KnownSettings.SITE_CONTACT_NAME.getName(), "Wile E."),
                Map.entry(KnownSettings.SITE_CONTACT_PHONE.getName(), "+1 555 0100"),
                Map.entry(KnownSettings.SITE_DONATE_URL.getName(), "https://donate.acme.example/"),
                Map.entry(KnownSettings.SITE_DONATE_TITLE.getName(), "Make Donation"),
                Map.entry(KnownSettings.SITE_DONATE_TEXT.getName(), "Help priests visit."),
                Map.entry(KnownSettings.SITE_SIDEBAR_TITLE.getName(), "Pilgrimages"),
                Map.entry(KnownSettings.SITE_TITLE.getName(), "Acme Trips")), "info@acme.example");
        runOnSite(ACME_SITE, this::assertAcmeAnswersEverySetting);
        // The same settings are NOT the shared site's: another host still sees nothing of them.
        runOnSite(SiteContext.shared("www.visitqueenofpeace.com"), () -> assertNeutral("the shared site"));
    }

    private void assertAcmeAnswersEverySetting() {
        Assert.assertEquals(brand.getTheme(), "freya-green-light");
        Assert.assertEquals(brand.getLayoutCss(), "layout-green-light");
        Assert.assertEquals(brand.getLogoUrl(), "https://cdn.acme.example/logo.png");
        Assert.assertNull(brand.getWordmark(), "a logo replaces the wordmark");
        Assert.assertEquals(brand.getFaviconHref(), "https://cdn.acme.example/favicon.ico");
        Assert.assertEquals(brand.getOgImage(), "https://cdn.acme.example/og.png");
        Assert.assertEquals(brand.getRootStyle(),
                "--site-bg:url(https://cdn.acme.example/bg.jpg);--layout-full-bg:transparent;--layout-full-veil:80%");
        Assert.assertEquals(brand.getFooterTitle(), "Acme Pilgrimages");
        Assert.assertEquals(brand.getFooterText(), "A registered charity");
        Assert.assertEquals(brand.getContactName(), "Wile E.");
        Assert.assertEquals(brand.getContactPhone(), "+1 555 0100");
        Assert.assertEquals(brand.getContactEmail(), "info@acme.example");
        Assert.assertTrue(brand.isShowContact());
        Assert.assertEquals(brand.getDonateUrl(), "https://donate.acme.example/");
        Assert.assertTrue(brand.isShowDonate());
        Assert.assertEquals(brand.getDonateTitle(), "Make Donation");
        Assert.assertEquals(brand.getDonateText(), "Help priests visit.");
        Assert.assertFalse(brand.isDonatePaypalImage(), "off unless the org asks for it");
        Assert.assertEquals(brand.getSidebarTitle(), "Pilgrimages");
        Assert.assertEquals(brand.getSiteTitle(), "Acme Trips");
    }

    @Test
    public void paypalsDonateImageShowsOnlyForAPaypalLink() throws IOException {
        setAcme(Map.of(KnownSettings.SITE_DONATE_URL.getName(),
                "https://www.paypal.com/donate/?hosted_button_id=TEST123",
                KnownSettings.SITE_DONATE_PAYPAL_IMAGE.getName(), "true"), null);
        runOnSite(ACME_SITE, () -> Assert.assertTrue(brand.isDonatePaypalImage()));
        setAcme(Map.of(KnownSettings.SITE_DONATE_URL.getName(), "https://donate.acme.example/",
                KnownSettings.SITE_DONATE_PAYPAL_IMAGE.getName(), "true"), null);
        runOnSite(ACME_SITE, () -> Assert.assertFalse(brand.isDonatePaypalImage(),
                "PayPal's mark never fronts a link that is not PayPal's"));
        // A PayPal link alone is not the org asking for PayPal's image: off (absent or "false") keeps the button.
        setAcme(Map.of(KnownSettings.SITE_DONATE_URL.getName(),
                "https://www.paypal.com/donate/?hosted_button_id=TEST123"), null);
        runOnSite(ACME_SITE, () -> Assert.assertFalse(brand.isDonatePaypalImage(), "not asked for: the button"));
        setAcme(Map.of(KnownSettings.SITE_DONATE_URL.getName(),
                "https://www.paypal.com/donate/?hosted_button_id=TEST123",
                KnownSettings.SITE_DONATE_PAYPAL_IMAGE.getName(), "false"), null);
        runOnSite(ACME_SITE, () -> Assert.assertFalse(brand.isDonatePaypalImage(), "turned off: the button"));
    }

    @Test
    public void onlyHttpsPagesOnPaypalComArePaypalPages() {
        Assert.assertTrue(BrandCommands.isPaypalPage("https://www.paypal.com/donate/?hosted_button_id=X"));
        Assert.assertTrue(BrandCommands.isPaypalPage("https://paypal.com/donate"));
        Assert.assertTrue(BrandCommands.isPaypalPage("https://WWW.PayPal.com/donate"));
        Assert.assertFalse(BrandCommands.isPaypalPage("http://www.paypal.com/donate"), "https only");
        Assert.assertFalse(BrandCommands.isPaypalPage("https://paypal.com.evil.example/donate"));
        Assert.assertFalse(BrandCommands.isPaypalPage("https://notpaypal.com/donate"));
        Assert.assertFalse(BrandCommands.isPaypalPage("https://x.example/?u=https://www.paypal.com"));
        Assert.assertFalse(BrandCommands.isPaypalPage("https://bad host/"));
        Assert.assertFalse(BrandCommands.isPaypalPage(null));
    }

    /** One rule for the org's background and a conference page's own ({@code TripPageCommands.lookFor}). */
    @Test
    public void theRootStyleRuleIsSharedWithConferencePages() {
        Assert.assertEquals(BrandCommands.rootStyleOf("https://cdn.example/bg(1).jpg", "#fff"),
                "--site-bg:url(https://cdn.example/bg%281%29.jpg);--layout-full-bg:transparent;--layout-full-veil:80%",
                "the image wins, escaped for url(); the full-width ground goes transparent, with its veil");
        Assert.assertEquals(BrandCommands.rootStyleOf("/org/x/bg.jpg", null),
                "--site-bg:url(/org/x/bg.jpg);--layout-full-bg:transparent;--layout-full-veil:80%",
                "a site-relative library URL");
        Assert.assertEquals(BrandCommands.rootStyleOf(null, " #AABBCC "), "--site-bg:none;--site-bg-color:#aabbcc",
                "no image, no veil: the full-width layout paints its own ground");
        Assert.assertEquals(BrandCommands.rootStyleOf(null, "red"),
                "--site-bg:none;--site-bg-color:" + BrandCommands.PALETTE_BACKGROUND, "not a hex value: the palette");
        Assert.assertEquals(BrandCommands.rootStyleOf("//evil.example/bg.jpg", "#fff"),
                "--site-bg:none;--site-bg-color:#fff", "a protocol-relative URL is refused, the color stands");
        Assert.assertNull(BrandCommands.safeLinkUrl("/a b.css"), "whitespace could end the attribute");
        Assert.assertNull(BrandCommands.safeLinkUrl("#top"), "a fragment is no stylesheet");
        Assert.assertNull(BrandCommands.safeLinkUrl(null));
        Assert.assertEquals(BrandCommands.safeLinkUrl("/org/x/page.css"), "/org/x/page.css");
        Assert.assertEquals(BrandCommands.safeLinkUrl("https://cdn.example/page.css"), "https://cdn.example/page.css");
    }

    @Test
    public void theFooterColorsAreInlineStylesAndOnlyEverAHexValue() throws IOException {
        setAcme(Map.of(KnownSettings.SITE_FOOTER_TITLE_COLOR.getName(), " #AABBCC ",
                KnownSettings.SITE_FOOTER_TEXT_COLOR.getName(), "#fff",
                KnownSettings.SITE_FOOTER_LINKS_COLOR.getName(), "#00FF00"), null);
        runOnSite(ACME_SITE, this::assertTheFooterColorsAreStyles);
        // A row written by hand bypasses the save's validation; the style attribute must still be safe.
        setAcme(Map.of(KnownSettings.SITE_FOOTER_TITLE_COLOR.getName(), "red;background:url(x)",
                KnownSettings.SITE_FOOTER_TEXT_COLOR.getName(), "#fff"), null);
        runOnSite(ACME_SITE, this::assertOnlyHexReachesTheFooterStyles);
        runOnSite(SiteContext.shared("www.visitqueenofpeace.com"), () -> assertNeutral("the shared site"));
    }

    private void assertTheFooterColorsAreStyles() {
        Assert.assertEquals(brand.getFooterTitleStyle(), "color:#aabbcc");
        Assert.assertEquals(brand.getFooterTextStyle(), "color:#fff");
        Assert.assertEquals(brand.getFooterLinksStyle(), "color:#00ff00", "one color for all three links");
    }

    private void assertOnlyHexReachesTheFooterStyles() {
        Assert.assertNull(brand.getFooterTitleStyle(), "anything but hex is the theme's own color");
        Assert.assertEquals(brand.getFooterTextStyle(), "color:#fff", "each color stands alone");
        Assert.assertNull(brand.getFooterLinksStyle(), "an unset links color is the theme's own");
    }

    @Test
    public void theFooterLineKeepsItsLinksAndWritesNothingElseThatWasTyped() throws IOException {
        setAcme(Map.of(KnownSettings.SITE_FOOTER_TEXT.getName(),
                "by <a href=\"https://partner.example\" onclick=\"alert(1)\">Partner</a><script>alert(1)</script>",
                KnownSettings.SITE_FOOTER_LINKS_COLOR.getName(), "#00FF00"), null);
        runOnSite(ACME_SITE, () -> Assert.assertEquals(brand.getFooterTextHtml(),
                "by <a style=\"color:#00ff00\" href=\"https://partner.example\">Partner</a>",
                "the link, in the color of the footer's own links, and nothing that runs"));
        setAcme(Map.of(KnownSettings.SITE_FOOTER_TEXT.getName(), "Tours & Travel, est. 1990"), null);
        runOnSite(ACME_SITE, () -> Assert.assertEquals(brand.getFooterTextHtml(), "Tours &amp; Travel, est. 1990",
                "a line with no markup is escaped text, as it was before links were allowed"));
        setAcme(Map.of(), null);
        runOnSite(ACME_SITE, () -> Assert.assertEquals(brand.getFooterTextHtml(), "", "no line"));
        runOnSite(SiteContext.shared("www.visitqueenofpeace.com"),
                () -> Assert.assertEquals(brand.getFooterTextHtml(), "", "a shared host has no organization's line"));
    }

    @Test
    public void theLinkPreviewFallsBackToTheLogoAndTheContactCardNeedsAnyOneField() throws IOException {
        setAcme(Map.of(KnownSettings.SITE_LOGO_URL.getName(), "https://cdn.acme.example/logo.png",
                KnownSettings.SITE_CONTACT_PHONE.getName(), "555"), null);
        runOnSite(ACME_SITE, this::assertTheLogoIsThePreviewAndAPhoneShowsTheCard);
        setAcme(Map.of(KnownSettings.SITE_ANALYTICS_ID.getName(), "G-ACME"), "  ");
        runOnSite(ACME_SITE, this::assertABlankEmailIsNoContact);
    }

    private void assertTheLogoIsThePreviewAndAPhoneShowsTheCard() {
        Assert.assertEquals(brand.getOgImage(), "https://cdn.acme.example/logo.png", "no og image: the logo");
        Assert.assertTrue(brand.isShowContact(), "a phone alone shows the card");
        Assert.assertNull(brand.getContactEmail());
    }

    private void assertABlankEmailIsNoContact() {
        Assert.assertFalse(brand.isShowContact(), "a blank contact email is no email");
        Assert.assertEquals(brand.orgAnalyticsId(), "G-ACME");
    }

    @Test
    public void eachHostReportsToItsOwnAnalyticsProperty() throws IOException {
        final SiteContext shared = SiteContext.shared("www.visitqueenofpeace.com");
        try {
            Assert.assertTrue(new ConfigCommands().saveKnown(
                    Map.of(KnownSettings.SITE_ANALYTICS_ID.getName(), " G-SHARED1 "), "test"));
            setAcme(Map.of(KnownSettings.SITE_ANALYTICS_ID.getName(), "G-ACME"), null);
            runOnSite(shared, () -> Assert.assertEquals(brand.getPageAnalyticsId(), "G-SHARED1",
                    "a shared host reads the site's own row"));
            runOnSite(ACME_SITE, () -> Assert.assertEquals(brand.getPageAnalyticsId(), "G-ACME",
                    "an org host reads only the org's own id"));
            setAcme(Map.of(), null);
            runOnSite(ACME_SITE, () -> Assert.assertNull(brand.getPageAnalyticsId(),
                    "an org without an id never inherits the shared one"));
            runOnSite(SiteContext.marketing("unitetrip.com"), () -> Assert.assertNull(brand.getPageAnalyticsId(),
                    "the placeholder marketing host, which no org holds, reports to no property, "
                            + "not even the shared site's"));
            Assert.assertFalse(new ConfigCommands().saveKnown(
                    Map.of(KnownSettings.SITE_ANALYTICS_ID.getName(), "G-X');alert(1);//"), "test"),
                    "the save refuses an id that is not a plain token");
            Assert.assertFalse(new ConfigCommands().saveKnown(
                    Map.of(KnownSettings.SITE_ANALYTICS_ID.getName(), "G-ABC123, G-DEF456"), "test"),
                    "two ids are not one");
            runOnSite(shared, () -> Assert.assertEquals(brand.getPageAnalyticsId(), "G-SHARED1",
                    "a refused save leaves the stored id as it was"));
            // A row written by hand bypasses the save path; the page still screens it.
            Assert.assertTrue(DAO.getInstance().saveConfig(new Config(KnownSettings.SITE_ANALYTICS_ID.getName(),
                    "G-X');alert(1);//", Config.Type.STRING, null, null, "test")));
            runOnSite(shared, () -> Assert.assertNull(brand.getPageAnalyticsId(),
                    "an id that is not a plain token renders no tag"));
        } finally {
            new ConfigCommands().saveKnown(
                    Map.of(KnownSettings.SITE_ANALYTICS_ID.getName(), FakeData.SHARED_ANALYTICS_FIXTURE), "test");
        }
    }

    @Test
    public void analyticsIdsMustBePlainTokens() {
        Assert.assertEquals(SettingDef.analyticsId(" G-TESTFIXTURE1 "), "G-TESTFIXTURE1");
        Assert.assertNull(SettingDef.analyticsId(""));
        Assert.assertNull(SettingDef.analyticsId(null));
        Assert.assertNull(SettingDef.analyticsId("G-1 G-2"));
        Assert.assertNull(SettingDef.analyticsId("G-<script>"));
    }

    @Test
    public void darkModeFollowsTheSessionFlag() throws IOException {
        brand.setDarkSource(() -> true);
        Assert.assertTrue(brand.isDark());
        Assert.assertEquals(brand.getTheme(), BrandCommands.DEFAULT_THEME_DARK, "no org host: the medj dark theme");
        Assert.assertEquals(brand.getLayoutCss(), "layout-dark");
        runOnSite(ACME_SITE, this::assertNoPaletteIsMedjDark);
        setAcme(Map.of(KnownSettings.SITE_THEME_PALETTE.getName(), "green"), null);
        runOnSite(ACME_SITE, this::assertGreenDark);
        brand.setDarkSource(() -> null);
        Assert.assertFalse(brand.isDark(), "an unreadable flag is light");
    }

    private void assertNoPaletteIsMedjDark() {
        Assert.assertEquals(brand.getTheme(), BrandCommands.DEFAULT_THEME_DARK, "no palette: medj dark");
        Assert.assertEquals(brand.getLayoutCss(), "layout-dark");
    }

    private void assertGreenDark() {
        Assert.assertEquals(brand.getTheme(), "freya-green-dark");
        Assert.assertEquals(brand.getLayoutCss(), "layout-green-dark");
    }

    /**
     * The precedence the org-level Dark mode setting introduced: a visitor's OWN choice first (the topbar
     * toggle keeps working, in both directions), then the organization's setting on its own site, then
     * light. Everything derived from it -- theme, layout sheet, and so the topbar/menu classes the page
     * builds from {@code brand.dark} -- follows the same answer.
     */
    @Test
    public void anOrganizationCanChooseADarkSiteAndAVisitorStillOverridesIt() throws IOException {
        setAcme(Map.of(KnownSettings.SITE_THEME_PALETTE.getName(), "green",
                KnownSettings.SITE_THEME_DARK.getName(), "true"), null);
        brand.setDarkSource(() -> null);        // nobody has touched the personal toggle
        runOnSite(ACME_SITE, this::assertTheOrgChoseDark);
        runOnSite(SiteContext.shared("www.visitqueenofpeace.com"), () -> Assert.assertFalse(brand.isDark(),
                "an org's choice reaches its own site and no other host"));

        brand.setDarkSource(() -> false);
        runOnSite(ACME_SITE, this::assertTheVisitorChoseLight);
        brand.setDarkSource(() -> true);
        setAcme(Map.of(KnownSettings.SITE_THEME_PALETTE.getName(), "green"), null);
        runOnSite(ACME_SITE, () -> Assert.assertTrue(brand.isDark(),
                "and one who chose dark keeps dark on a light org site"));

        // A value the setting cannot mean is not dark: the same "blank is unset" rule as everywhere else.
        brand.setDarkSource(() -> null);
        setAcme(Map.of(KnownSettings.SITE_THEME_DARK.getName(), "  "), null);
        runOnSite(ACME_SITE, () -> Assert.assertFalse(brand.isDark()));
    }

    private void assertTheOrgChoseDark() {
        Assert.assertTrue(brand.isDark(), "the organization chose a dark site");
        Assert.assertEquals(brand.getTheme(), "freya-green-dark");
        Assert.assertEquals(brand.getLayoutCss(), "layout-green-dark");
    }

    private void assertTheVisitorChoseLight() {
        Assert.assertFalse(brand.isDark(), "a visitor who chose light keeps light on a dark org site");
        Assert.assertEquals(brand.getTheme(), "freya-green-light");
    }

    @Test
    public void theSessionFlagIsReadWithoutCreatingASession() {
        Assert.assertFalse(new BrandCommands().isDark(), "no FacesContext: light");
        Assert.assertNull(BrandCommands.darkOf(null), "no session: no personal choice to honor");
        Assert.assertNull(BrandCommands.darkOf("not a session"));

        final HttpSession session = Mockito.mock(HttpSession.class);
        Assert.assertNull(BrandCommands.darkOf(session), "no flag: the org's setting decides");
        Mockito.when(session.getAttribute(Sessions.DARK)).thenReturn(Boolean.TRUE);
        Assert.assertEquals(BrandCommands.darkOf(session), Boolean.TRUE, "the topbar stores a Boolean");
        Mockito.when(session.getAttribute(Sessions.DARK)).thenReturn("true");
        Assert.assertEquals(BrandCommands.darkOf(session), Boolean.TRUE, "a string spelling counts too");
        Mockito.when(session.getAttribute(Sessions.DARK)).thenReturn(Boolean.FALSE);
        Assert.assertEquals(BrandCommands.darkOf(session), Boolean.FALSE,
                "toggling back to light is a choice too, not an absence of one");

        final FacesContext ctx = Mockito.mock(FacesContext.class, Mockito.RETURNS_DEEP_STUBS);
        try (MockedStatic<FacesContext> faces = Mockito.mockStatic(FacesContext.class)) {
            faces.when(FacesContext::getCurrentInstance).thenReturn(ctx);
            Mockito.when(ctx.getExternalContext().getSession(false)).thenReturn(null);
            Assert.assertFalse(new BrandCommands().isDark(), "a visitor without a session is light");
            Mockito.when(session.getAttribute(Sessions.DARK)).thenReturn(Boolean.TRUE);
            Mockito.when(ctx.getExternalContext().getSession(false)).thenReturn(session);
            Assert.assertTrue(new BrandCommands().isDark());
            Mockito.verify(ctx.getExternalContext(), Mockito.never()).getSession(true);
        }
    }

    @Test
    public void anUnreadableOrgRendersTheNeutralLookInsteadOfFailing() throws IOException {
        setAcme(Map.of(KnownSettings.SITE_THEME_PALETTE.getName(), "green",
                KnownSettings.SITE_CONTACT_NAME.getName(), "Wile E."), "info@acme.example");
        final SiteContext ghost = SiteContext.org(Organization.Id.newInstance(), "ghost", "ghost.unitetrip.com");
        runOnSite(ghost, this::assertAnUnknownOrgIsNeutral);
        brand.setOrgSource(id -> {
            throw new IllegalStateException("cache down");
        });
        runOnSite(ACME_SITE, this::assertAFailedReadIsNeutral);
        brand.setOrgSource(id -> Optional.empty());
        runOnSite(ACME_SITE, () -> Assert.assertEquals(brand.getFooterTitle(), "acme"));
    }

    private void assertAnUnknownOrgIsNeutral() {
        Assert.assertEquals(brand.getTheme(), BrandCommands.DEFAULT_THEME_LIGHT);
        Assert.assertEquals(brand.getLayoutCss(), "layout-light");
        Assert.assertEquals(brand.getWordmark(), "ghost", "no row: the slug, as SiteCommands does");
        Assert.assertEquals(brand.getFooterTitle(), "ghost");
        Assert.assertEquals(brand.getFaviconHref(), BrandCommands.NO_FAVICON);
        Assert.assertEquals(brand.getRootStyle(), PALETTE_BG);
        Assert.assertFalse(brand.isShowContact());
        Assert.assertNull(brand.getContactEmail());
    }

    private void assertAFailedReadIsNeutral() {
        Assert.assertEquals(brand.getTheme(), BrandCommands.DEFAULT_THEME_LIGHT, "a failed read: neutral");
        Assert.assertEquals(brand.getWordmark(), "acme");
        Assert.assertNull(brand.getContactName());
        Assert.assertNull(brand.getContactEmail());
    }

    @Test
    public void aHostileUrlInARowNeverReachesAnAttribute() throws IOException {
        // Written straight onto the row (the save path would refuse these): the bean is the last line.
        setAcme(Map.of(
                KnownSettings.SITE_LOGO_URL.getName(), "https://x.example/a\"onload=alert(1)",
                KnownSettings.SITE_FAVICON_URL.getName(), "javascript:alert(1)",
                KnownSettings.SITE_OG_IMAGE_URL.getName(), "https://x.example/<img>",
                KnownSettings.SITE_BACKGROUND_URL.getName(), "https://x.example/a b.jpg",
                KnownSettings.SITE_BACKGROUND_COLOR.getName(), "red;background:url(//evil)",
                KnownSettings.SITE_DONATE_URL.getName(), "ftp://x.example/",
                KnownSettings.SITE_THEME_PALETTE.getName(), "../../etc"), null);
        runOnSite(ACME_SITE, this::assertNoHostileUrlReachesAnAttribute);
    }

    private void assertNoHostileUrlReachesAnAttribute() {
        Assert.assertNull(brand.getLogoUrl());
        Assert.assertEquals(brand.getWordmark(), "Acme Inc", "a refused logo means the wordmark shows");
        Assert.assertEquals(brand.getFaviconHref(), BrandCommands.NO_FAVICON);
        Assert.assertNull(brand.getOgImage());
        Assert.assertEquals(brand.getRootStyle(), PALETTE_BG,
                "a color that is not a hex value cannot reach the style attribute");
        Assert.assertNull(brand.getDonateUrl());
        Assert.assertFalse(brand.isShowDonate());
        Assert.assertEquals(brand.getTheme(), BrandCommands.DEFAULT_THEME_LIGHT,
                "an unshipped palette is a stylesheet 404, so it is the default look");
        Assert.assertEquals(brand.getLayoutCss(), "layout-light");
    }

    @Test
    public void urlsAreScreenedAndCssEncoded() {
        Assert.assertEquals(BrandCommands.safeUrl("https://x.example/p?q=1&r=2"), "https://x.example/p?q=1&r=2");
        Assert.assertEquals(BrandCommands.safeUrl("http://x.example/a(b).png"), "http://x.example/a(b).png",
                "legal in a URL; the CSS context encodes it");
        Assert.assertNull(BrandCommands.safeUrl(null));
        Assert.assertNull(BrandCommands.safeUrl(""));
        Assert.assertNull(BrandCommands.safeUrl("x.example/no-scheme"));
        Assert.assertNull(BrandCommands.safeUrl("https://x.example/a'b"));
        Assert.assertNull(BrandCommands.safeUrl("https://x.example/a\\b"));
        Assert.assertNull(BrandCommands.safeUrl("https://x.example/a>b"));
        Assert.assertNull(BrandCommands.safeUrl("https://x.example/a\tb"));
        Assert.assertEquals(BrandCommands.cssUrl("https://x.example/a(b);c'd{e}\"f\\g.png"),
                "https://x.example/a%28b%29%3Bc%27d%7Be%7D%22f%5Cg.png");
        Assert.assertEquals(BrandCommands.cssUrl("https://x.example/plain.png"), "https://x.example/plain.png");
    }

    /** Writes overrides (and a contact email) straight onto Acme's row, as the org editor would. */
    private static void setAcme(final Map<String, String> overrides, final String contactEmail)
            throws IOException {
        final Organization fresh = DAO.getInstance().getOrganization(ACME, Cached.NO).orElseThrow();
        fresh.getSettingsOverrides().clear();
        fresh.getSettingsOverrides().putAll(overrides);
        fresh.setContactEmail(contactEmail);
        Assert.assertTrue(DAO.getInstance().saveOrganization(fresh));
    }

    @Test
    public void aPaletteCardPutsItsPaletteAndNoneMeansThePlatformDefault() {
        final BrandCommands brand = new BrandCommands();
        final Map<String, String> values = new java.util.HashMap<>();
        brand.pickPalette(values, "purple");
        Assert.assertEquals(values.get(KnownSettings.SITE_THEME_PALETTE.getName()), "purple");
        brand.pickPalette(values, BrandCommands.PALETTE_CARD_NONE);
        Assert.assertEquals(values.get(KnownSettings.SITE_THEME_PALETTE.getName()), "",
                "blank is the platform default");
        brand.pickPalette(values, null);
        Assert.assertEquals(values.get(KnownSettings.SITE_THEME_PALETTE.getName()), "");
        brand.pickPalette(null, "red");
    }
}
