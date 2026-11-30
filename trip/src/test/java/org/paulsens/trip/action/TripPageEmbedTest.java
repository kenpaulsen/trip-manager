package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.BrandColor;
import org.paulsens.trip.model.CustomPalette;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SiteContext;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The embed render's inline stylesheet (docs/conference.md "The embed"): the overrides always, the trip's own
 * stylesheet inlined when its bytes can be read and linked live when they cannot, and the version suffix the page's
 * link carries once the stylesheet was rewritten in place.
 */
public class TripPageEmbedTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 10, 12, 0);

    @BeforeClass
    public void seed() throws IOException {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    /**
     * An org site in one of the org's OWN palettes: the embed the apps cache carries that palette's colors, AFTER the
     * custom theme's own root block, whose defaults (Blue) would otherwise win and draw every such page in Blue.
     */
    @Test
    public void theEmbedCarriesTheOrgsOwnPaletteAfterTheThemesDefaults() throws IOException {
        final Organization org = Organization.builder().id(Organization.Id.newInstance()).name("Embed palette")
                .build();
        org.setSlug("embedpal" + System.nanoTime() % 100000);
        org.setCustomPalettes(List.of(new CustomPalette("p1", "Ours", "blue",
                Map.of("primary-color", "#8a2be2", "shade000", "#fefefe"), Map.of())));
        org.getSettingsOverrides().put("site.theme.palette", "custom:p1");
        assertTrue(DAO.getInstance().saveOrganization(org));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");
        final String css = ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site))
                .call(() -> new TripPageCommands(() -> null, () -> NOW).embedCss("no-such-trip"));
        final int defaults = css.indexOf(":root{--ct-primary-color:#5297ff");
        final int own = css.indexOf(":root{--ct-primary-color:#8a2be2;");
        assertTrue(defaults >= 0, "the custom theme's own root block comes first: "
                + css.substring(0, Math.min(200, css.length())));
        assertTrue(own > defaults, "the org's palette follows it, so its colors win");
    }

    /**
     * The trip's org's brand colors, which event notes colored in an editor read: in the embed's root block once each,
     * in the light or the dark value as the org's site draws, and none for a trip the host does not reach.
     */
    @Test
    public void theEmbedCarriesTheTripsOrgsBrandColorsOnce() throws IOException {
        final Organization org = Organization.builder().id(Organization.Id.newInstance()).name("Embed brand")
                .build();
        org.setSlug("embedbrand" + System.nanoTime() % 100000);
        org.setBrandColors(List.of(new BrandColor("gold1", "Parish gold", "#a07a2c", "#e0b85c")));
        assertTrue(DAO.getInstance().saveOrganization(org));
        final Trip trip = Trip.builder().title("Brand Trip").orgId(org.getId().getValue()).openToPublic(true)
                .startDate(NOW.plusDays(20)).endDate(NOW.plusDays(22)).build();
        assertTrue(DAO.getInstance().saveTrip(trip));
        final SiteContext site = SiteContext.org(org.getId(), org.getSlug(), org.getSlug() + ".unitetrip.com");

        final String light = embedOn(site, trip.getId());
        assertTrue(light.contains("--brand-gold1:#a07a2c;"), light.substring(0, Math.min(300, light.length())));
        assertEquals(light.split("--brand-gold1:", -1).length, 2, "written once, though the host is the trip's org");
        assertFalse(embedOn(site, "no-such-trip").contains("--brand-gold1:#a07a2c"),
                "no reachable trip, no brand colors");

        org.getSettingsOverrides().put("site.theme.dark", "true");
        assertTrue(DAO.getInstance().saveOrganization(org));
        final Organization dark = DAO.getInstance().getOrganization(org.getId(), Cached.NO).orElseThrow();
        assertEquals(dark.getSettingsOverrides().get("site.theme.dark"), "true");
        assertTrue(embedOn(site, trip.getId()).contains("--brand-gold1:#e0b85c;"), "the dark value in dark mode");
    }

    private static String embedOn(final SiteContext site, final String tripId) {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site))
                .call(() -> new TripPageCommands(() -> null, () -> NOW).embedCss(tripId));
    }

    @Test
    public void theEmbedCarriesTheOverridesAndLinksAStylesheetItCannotInline() throws IOException {
        final TripPageCommands views = new TripPageCommands(() -> null, () -> NOW);
        final String css = views.embedCss(FakeData.CONF_TRIP_ID);
        assertTrue(css.contains(".tripEmbed .cta-row"), "the overrides close the stylesheet: " + css);
        assertTrue(css.contains("--layout-full-bg"));
        assertNull(views.embedStylesheetLink(FakeData.CONF_TRIP_ID), "no stylesheet of its own: nothing to link");
        assertNull(views.embedStylesheetLink(" "));
        assertTrue(views.embedCss("no-such-trip").contains(".tripEmbed"), "an unknown trip still gets the overrides");

        // A trip linking the seeded sample stylesheet: no bucket to read it from, so the embed links it live.
        final Trip trip = Trip.builder().title("Embed Trip").orgId(FakeData.CFPW_ORG_ID).openToPublic(true)
                .startDate(NOW.plusDays(20)).endDate(NOW.plusDays(22)).build();
        final MediaItem sample = DAO.getInstance().getMedia("fake-css-cfpw", Cached.NO).orElseThrow();
        final String url = new MediaCommands().getUrl(sample);
        trip.getPage().setStylesheetUrl(url);
        assertTrue(DAO.getInstance().saveTrip(trip));
        final TripPageCommands fresh = new TripPageCommands(() -> null, () -> NOW);
        assertEquals(fresh.embedStylesheetLink(trip.getId()), url, "linked live when the bytes are unreadable");
        assertEquals(fresh.lookFor(trip.getId()).stylesheetUrl(), url, "rev 0: no version suffix");

        // Rewritten in place: the page's link carries the row's version so browsers refetch it.
        assertTrue(DAO.getInstance().saveMedia(sample.withRewritten(10)));
        assertEquals(new TripPageCommands(() -> null, () -> NOW).lookFor(trip.getId()).stylesheetUrl(),
                url + "?r=1");
        assertEquals(new MediaCommands().libraryItemFor(FakeData.CFPW_ORG_ID, url + "?r=1").getId(), sample.getId(),
                "a pasted suffix still resolves to the item");
        assertTrue(DAO.getInstance().saveMedia(sample), "restored for the other tests");

        // With a store that can read the bytes, the stylesheet is INLINED (once per version) and nothing is linked.
        final MediaCommands readable = org.mockito.Mockito.mock(MediaCommands.class);
        org.mockito.Mockito.when(readable.cachedLibraryItemFor(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(sample);
        org.mockito.Mockito.when(readable.getObject(sample.getS3Key()))
                .thenReturn(java.util.Optional.of(".contentItem .x { color: red }".getBytes()));
        final TripPageCommands inlining = new TripPageCommands(() -> null, () -> NOW) {
            @Override
            protected MediaCommands media() {
                return readable;
            }
        };
        assertTrue(inlining.embedCss(trip.getId()).contains(".contentItem .x { color: red }"), "inlined");
        assertNull(inlining.embedStylesheetLink(trip.getId()), "inlined, so not linked");
        assertTrue(inlining.embedCss(trip.getId()).contains(".contentItem .x"), "the second read is the cache's");
        org.mockito.Mockito.verify(readable, org.mockito.Mockito.times(1)).getObject(sample.getS3Key());

        // A sheet holding "</style" would close the inline style block: it is linked, never inlined.
        final MediaItem other = sample.withRewritten(11).withRewritten(12);
        final MediaCommands hostile = org.mockito.Mockito.mock(MediaCommands.class);
        org.mockito.Mockito.when(hostile.cachedLibraryItemFor(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(other);
        org.mockito.Mockito.when(hostile.getObject(other.getS3Key()))
                .thenReturn(java.util.Optional.of(".y{}</STYLE><script>bad()</script>".getBytes()));
        final TripPageCommands guarded = new TripPageCommands(() -> null, () -> NOW) {
            @Override
            protected MediaCommands media() {
                return hostile;
            }
        };
        assertFalse(guarded.embedCss(trip.getId()).contains("<script>"), "never inlined");
        assertNotNull(guarded.embedStylesheetLink(trip.getId()), "linked instead");
    }

    @Test
    public void convertingWaitsForTheStarterItNeeds() throws IOException {
        final Trip legacy = Trip.builder().title("Starterless").orgId(FakeData.CFPW_ORG_ID).openToPublic(true)
                .startDate(NOW.plusDays(20)).endDate(NOW.plusDays(22)).build();
        legacy.setDescription("<p>old</p>");
        assertTrue(DAO.getInstance().saveTrip(legacy));
        final TripPageCommands starterless = new TripPageCommands(() -> null, () -> NOW) {
            @Override
            protected boolean starterInstalled(final String templateId) {
                return false;
            }
        };
        final org.paulsens.trip.model.Person.Id manager = org.paulsens.trip.model.Person.Id.newInstance();
        final PrivilegeCommands priv = new PrivilegeCommands();
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.TRIP_MGR, "starterless mgr", legacy.getId(),
                java.util.List.of(manager)));
        assertTrue(!starterless.convertLegacyPage(legacy.getId(), manager), "refused while the starter is missing");
        assertNull(DAO.getInstance().getTrip(legacy.getId(), Cached.NO).orElseThrow().getPageSeededAt());
        final Trip blank = Trip.builder().title("Starterless Blank").orgId(FakeData.CFPW_ORG_ID).build();
        assertTrue(!starterless.ensurePage(blank), "seeding waits for the starters too");
        assertNull(blank.getPageSeededAt());
    }

    @Test
    public void onlyACssItemIsInlined() {
        final MediaItem picture = new MediaItem("not-css", "org/x/pic.png", "Pic", null, "image/png", 1L, null, 0,
                NOW, "seed", null, null, FakeData.CFPW_ORG_ID);
        final MediaCommands odd = org.mockito.Mockito.mock(MediaCommands.class);
        org.mockito.Mockito.when(odd.cachedLibraryItemFor(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(picture);
        final Trip trip = Trip.builder().title("Odd Link").orgId(FakeData.CFPW_ORG_ID).openToPublic(true)
                .startDate(NOW.plusDays(20)).endDate(NOW.plusDays(22)).build();
        trip.getPage().setStylesheetUrl("https://cdn.example/not-really.css");
        try {
            assertTrue(DAO.getInstance().saveTrip(trip));
        } catch (final IOException ex) {
            throw new AssertionError(ex);
        }
        final TripPageCommands views = new TripPageCommands(() -> null, () -> NOW) {
            @Override
            protected MediaCommands media() {
                return odd;
            }
        };
        assertEquals(views.embedStylesheetLink(trip.getId()), "https://cdn.example/not-really.css",
                "a link that is not a CSS item is left to the browser");
    }
}
