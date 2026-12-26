package org.paulsens.trip.action;

import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.web.FakeSessions;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.runOnSite;

/**
 * The {@code site.layout} setting and {@code BrandCommands.isFullWidth}: the marketing host is always
 * full-width, an organization opts in from its Appearance page, and every other host keeps the classic
 * card-and-sidebar page byte for byte. Owns its fixture (a throwaway organization).
 */
public class SiteLayoutTest {

    private static final String LAYOUT = KnownSettings.SITE_LAYOUT.getName();
    private static final SiteContext SHARED = SiteContext.shared("www.visitqueenofpeace.com");

    private Organization org;
    private SiteContext orgSite;
    private BrandCommands brand;

    @BeforeClass
    public void ownAnOrganization() throws IOException {
        org = new Organization();
        org.setName("Layout " + RandomData.genAlpha(6));
        org.setSlug("layout" + RandomData.genAlpha(6).toLowerCase(Locale.ROOT));
        Assert.assertTrue(DAO.getInstance().saveOrganization(org));
        orgSite = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
    }

    @BeforeMethod
    public void freshBean() {
        brand = new BrandCommands();
    }

    @Test
    public void theMarketingHostIsAlwaysFullWidthAndTheSharedHostsOnlyWhenTheSiteSaysSo() {
        runOnSite(SiteContext.marketing("unitetrip.com"), () -> Assert.assertTrue(brand.isFullWidth()));
        runOnSite(SiteContext.marketing("www.localhost"), () -> Assert.assertTrue(brand.isFullWidth()));
        runOnSite(SHARED, () -> Assert.assertFalse(brand.isFullWidth(),
                "the shared site keeps its card and sidebar until its own setting says otherwise"));
        runOnSite(SiteContext.shared(null), () -> Assert.assertFalse(brand.isFullWidth()));
        Assert.assertFalse(brand.isFullWidth(), "off a bound request: classic, and no session consulted");
    }

    /**
     * The shared site has a layout and a palette of its own (owner, 2026-12-26), in settings no organization's
     * site reads: blank is the page and the theme it always had.
     */
    @Test
    public void theSharedSiteChoosesItsOwnLayoutAndPalette() throws IOException {
        final String defaultTheme = brand.getTheme();
        final String defaultLayoutCss = brand.getLayoutCss();
        stored(Map.of());
        try {
            sharedLook(KnownSettings.LAYOUT_FULL_WIDTH, "blue");
            runOnSite(SHARED, () -> Assert.assertTrue(brand.isFullWidth(), "the site's own choice"));
            runOnSite(SHARED, () -> Assert.assertEquals(brand.getTheme(), "freya-blue-light"));
            runOnSite(SHARED, () -> Assert.assertEquals(brand.getLayoutCss(), "layout-blue-light"));
            runOnSite(SHARED, () -> Assert.assertFalse(brand.isOrgFullWidth(),
                    "a trip's page follows an ORGANIZATION's layout, never the shared site's"));
            runOnSite(orgSite, () -> Assert.assertFalse(brand.isFullWidth(), "an organization never inherits it"));
            runOnSite(orgSite, () -> Assert.assertEquals(brand.getTheme(), defaultTheme));
            runOnSite(SiteContext.marketing("unitetrip.com"),
                    () -> Assert.assertEquals(brand.getTheme(), defaultTheme, "nor does the marketing host"));

            stored(Map.of(LAYOUT, KnownSettings.LAYOUT_FULL_WIDTH,
                    KnownSettings.SITE_THEME_PALETTE.getName(), "green"));
            runOnSite(orgSite, () -> Assert.assertTrue(brand.isOrgFullWidth()));
            runOnSite(orgSite, () -> Assert.assertEquals(brand.getTheme(), "freya-green-light"));
            sharedLook("", "");
            runOnSite(SHARED, () -> Assert.assertFalse(brand.isFullWidth(), "nor the shared site an organization's"));
            runOnSite(SHARED, () -> Assert.assertEquals(brand.getTheme(), defaultTheme));
            runOnSite(SHARED, () -> Assert.assertEquals(brand.getLayoutCss(), defaultLayoutCss));

            Assert.assertFalse(new ConfigCommands().saveKnown(
                    Map.of(KnownSettings.SITE_SHARED_THEME_PALETTE.getName(), "mauve"), "test"),
                    "a palette that is not shipped is refused: it would be a stylesheet 404 on every page");
            Assert.assertFalse(new ConfigCommands().saveKnown(
                    Map.of(KnownSettings.SITE_SHARED_LAYOUT.getName(), "wide"), "test"));
            // A row written by hand bypasses the save path; the page still falls back.
            Assert.assertTrue(DAO.getInstance().saveConfig(new Config(
                    KnownSettings.SITE_SHARED_THEME_PALETTE.getName(), "mauve", Config.Type.STRING, null, null,
                    "test")));
            Assert.assertTrue(DAO.getInstance().saveConfig(new Config(
                    KnownSettings.SITE_SHARED_LAYOUT.getName(), "wide", Config.Type.STRING, null, null, "test")));
            runOnSite(SHARED, () -> Assert.assertEquals(brand.getTheme(), defaultTheme));
            runOnSite(SHARED, () -> Assert.assertFalse(brand.isFullWidth()));
        } finally {
            sharedLook("", "");
            stored(Map.of());
        }
        Assert.assertFalse(KnownSettings.SITE_SHARED_LAYOUT.isOrgOverridable(), "no organization has a say in it");
        Assert.assertFalse(KnownSettings.SITE_SHARED_THEME_PALETTE.isOrgOverridable());
        Assert.assertFalse(KnownSettings.isBranding(KnownSettings.SITE_SHARED_LAYOUT.getName()),
                "edited on the site's Settings page, not on an Appearance page");
    }

    /**
     * A trip's page with no layout of its own takes its ORGANIZATION's, through the bean's own wiring: with the
     * shared site full-width, a trip page there must keep its card and sidebar.
     */
    @Test
    public void aTripPageFollowsItsOrganizationsLayoutNeverTheSharedSites() throws IOException {
        final Trip hosted = TenancyFixtures.tripOwnedBy(TenancyFixtures.org("layouthosted"));
        final Trip own = TenancyFixtures.tripOwnedBy(org);
        stored(Map.of(LAYOUT, KnownSettings.LAYOUT_FULL_WIDTH));
        try {
            sharedLook(KnownSettings.LAYOUT_FULL_WIDTH, "");
            runOnSite(SHARED, () -> Assert.assertFalse(lookOf(new TripPageCommands(), hosted).fullWidth(),
                    "the page the site serves: the shared site's layout is its home page's alone"));
            runOnSite(SHARED, () -> Assert.assertFalse(
                    lookOf(new TripPageCommands(() -> null, LocalDateTime::now), hosted).fullWidth()));
            runOnSite(orgSite, () -> Assert.assertTrue(lookOf(new TripPageCommands(), own).fullWidth(),
                    "an organization's choice still reaches its trips' pages"));
        } finally {
            sharedLook("", "");
            stored(Map.of());
        }
    }

    private static TripPageCommands.PageLook lookOf(final TripPageCommands pages, final Trip trip) {
        final TripPageCommands.PageLook look = pages.lookFor(trip.getId());
        Assert.assertNotNull(look, "the site serves this trip's page");
        return look;
    }

    /** The Appearance page shows the ORGANIZATION's look even when an admin opens it on the shared host. */
    @Test
    public void anAppearancePageOnTheSharedHostStillShowsTheOrganizationsLook() throws IOException {
        stored(Map.of(LAYOUT, KnownSettings.LAYOUT_CLASSIC));
        try {
            sharedLook(KnownSettings.LAYOUT_FULL_WIDTH, "blue");
            brand.setAppearanceViewSource(() -> org.getId().getValue());
            runOnSite(SHARED, () -> Assert.assertFalse(brand.isFullWidth(), "the organization's own layout"));
            runOnSite(SHARED, () -> Assert.assertNotEquals(brand.getTheme(), "freya-blue-light"));
        } finally {
            sharedLook("", "");
            stored(Map.of());
        }
    }

    private static void sharedLook(final String layout, final String palette) {
        Assert.assertTrue(new ConfigCommands().saveKnown(Map.of(
                KnownSettings.SITE_SHARED_LAYOUT.getName(), layout,
                KnownSettings.SITE_SHARED_THEME_PALETTE.getName(), palette), "test"));
    }

    @Test
    public void anOrganizationOptsInAndAnyOtherValueIsClassic() throws IOException {
        stored(Map.of());
        runOnSite(orgSite, () -> Assert.assertFalse(brand.isFullWidth(), "blank is classic"));
        stored(Map.of(LAYOUT, KnownSettings.LAYOUT_FULL_WIDTH));
        runOnSite(orgSite, () -> Assert.assertTrue(brand.isFullWidth(), "the org's own choice, on its own host"));
        runOnSite(SHARED, () -> Assert.assertFalse(brand.isFullWidth(), "an org's choice never reaches another host"));
        stored(Map.of(LAYOUT, KnownSettings.LAYOUT_CLASSIC));
        runOnSite(orgSite, () -> Assert.assertFalse(brand.isFullWidth()));
        stored(Map.of(LAYOUT, "wide"));
        runOnSite(orgSite, () -> Assert.assertFalse(brand.isFullWidth(), "a hand-written bogus value is classic"));
    }

    /** The one judge both save paths ask: the two spellings, blank, and nothing else. */
    @Test
    public void onlyTheTwoLayoutsAreAccepted() {
        Assert.assertNull(rejection(KnownSettings.LAYOUT_CLASSIC));
        Assert.assertNull(rejection(KnownSettings.LAYOUT_FULL_WIDTH));
        Assert.assertNull(rejection(""), "blank is always 'unset'");
        Assert.assertNull(rejection(null));
        Assert.assertTrue(rejection("wide").contains("not one of the choices"));
        Assert.assertTrue(rejection("Full-Width").contains("not one of the choices"), "matched exactly");
        Assert.assertTrue(KnownSettings.SITE_LAYOUT.isOrgOnly(), "the shared site's row never applies");
        Assert.assertEquals(KnownSettings.SITE_LAYOUT.getDefaultValue(), "");
        Assert.assertTrue(KnownSettings.isBranding(LAYOUT), "it is edited on the Appearance page");
    }

    /** The Appearance page's preview applies to the setting like any other, for that one admin only. */
    @Test
    public void thePreviewIsHonoredAndTheFieldHasItsOwnControl() throws IOException {
        stored(Map.of());
        final HttpSession session = FakeSessions.fresh();
        brand.setSessionSource(() -> session);
        brand.setAppearanceViewSource(() -> org.getId().getValue());
        brand.preview(org.getId().getValue(), Map.of(LAYOUT, KnownSettings.LAYOUT_FULL_WIDTH), null);
        Assert.assertTrue(brand.isFullWidth(), "the unsaved choice, previewed");
        Assert.assertEquals(brand.appearanceEdit(org.getId().getValue()).get(LAYOUT),
                KnownSettings.LAYOUT_FULL_WIDTH);
        brand.clearPreview();
        Assert.assertFalse(brand.isFullWidth());
        Assert.assertEquals(brand.appearanceEdit(org.getId().getValue()).get(LAYOUT), "", "stored: blank");
        Assert.assertEquals(brand.forSave(Map.of(LAYOUT, " full-width "), null).get(LAYOUT),
                KnownSettings.LAYOUT_FULL_WIDTH, "trimmed into the save map");

        Assert.assertTrue(BrandCommands.DEDICATED_FIELDS.contains(LAYOUT), "a radio of its own on the page");
        Assert.assertTrue(brand.getDetailFields().stream().noneMatch(def -> def.getName().equals(LAYOUT)),
                "and therefore not a text box in Site details");
    }

    private static String rejection(final String value) {
        return new ConfigCommands().rejection(new Config(LAYOUT, value, Config.Type.STRING, null, null, null));
    }

    private void stored(final Map<String, String> overrides) throws IOException {
        final Organization fresh = DAO.getInstance().getOrganization(org.getId(), Cached.NO).orElseThrow();
        fresh.getSettingsOverrides().clear();
        fresh.getSettingsOverrides().putAll(overrides);
        Assert.assertTrue(DAO.getInstance().saveOrganization(fresh));
    }

}
