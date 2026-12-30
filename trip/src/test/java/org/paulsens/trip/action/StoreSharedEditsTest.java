package org.paulsens.trip.action;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.mockito.Mockito;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.content.StarterTranslations;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.SettingSection;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.TestWaits;
import org.paulsens.trip.web.SessionlessPaths;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * What the store added to classes that were there before it ({@code docs/store.md}, "Shared edits made by S0"):
 * two document kinds, an audit action, a reserved picture prefix, a second sessionless path, two rate settings,
 * a mail starter in three languages, a reserved page name, and the two privileges' display names. Each is one
 * line in somebody else's class, which is exactly what a later edit of that class removes without noticing.
 */
public class StoreSharedEditsTest {

    private static final Pattern TOKEN = Pattern.compile("\\{\\{([^}]+)}}");

    // ------------------------------------------------------------------ the two policies

    @Test
    public void theStoresTwoPoliciesAreDocumentKindsOfTheirOwn() {
        assertEquals(Arrays.stream(AdminDocKind.values()).filter(AdminDocKind::isStorePolicy).toList(),
                List.of(AdminDocKind.STORE_TERMS, AdminDocKind.STORE_REFUND));
        assertEquals(Arrays.stream(AdminDocKind.values()).map(AdminDocKind::name).toList(),
                List.of("TRIP", "PRIVACY", "TERMS", "SUPPORT", "STORE_TERMS", "STORE_REFUND"),
                "the stored names, the new two after the old four");
        for (final AdminDocKind kind : List.of(AdminDocKind.STORE_TERMS, AdminDocKind.STORE_REFUND)) {
            assertTrue(kind.isPolicy(), kind + " is a policy: one live document, a fixed title");
            assertEquals(AdminDocKind.named(kind.name()), kind);
            assertEquals(AdminDocKind.named(" " + kind.name().toLowerCase(Locale.ROOT) + " "), kind,
                    "named as a client spells it");
        }
        assertFalse(AdminDocKind.TERMS.isStorePolicy(), "the site's Terms page is not the store's Terms of Sale");
        assertFalse(AdminDocKind.TRIP.isStorePolicy() || AdminDocKind.PRIVACY.isStorePolicy()
                || AdminDocKind.SUPPORT.isStorePolicy());
        assertEquals(AdminDocKind.named(null), AdminDocKind.TRIP);
        assertEquals(AdminDocKind.named(" "), AdminDocKind.TRIP);
        assertNull(AdminDocKind.named("STORE"), "a name that is no kind is refused by the caller");
        assertNull(AdminDocKind.named("STORE_SHIPPING"));
    }

    // ------------------------------------------------------------------ audit

    @Test
    public void aStoreChangeIsAuditedInTheOrganizationsTrailWithItsTargetAndOutcome() {
        final String orgId = FakeData.CFPW_ORG_ID;
        final AuditCommands audit = new AuditCommands();

        final String saved = TestWaits.captureStdout(() -> assertEquals(
                audit.store(orgId, "product:PRD0000001", true, "Price of 'Hoodie' changed"),
                "Price of 'Hoodie' changed", "the message is handed back for the page"));
        final String refused = TestWaits.captureStdout(
                () -> audit.store(orgId, "order:20260902120000-pay-1", false, "Refund refused"));

        assertTrue(saved.contains("| STORE | Price of 'Hoodie' changed | outcome=SUCCESS | "
                + "target=store:product:PRD0000001"), saved);
        assertTrue(saved.contains("org=" + orgId), "in the organization's own trail: " + saved);
        assertTrue(refused.contains("| STORE | Refund refused | outcome=FAILURE | target=store:order:"), refused);
        assertEquals(AuditAction.valueOf("STORE"), AuditAction.STORE, "payments stay PAYMENT; the store has its own");
    }

    // ------------------------------------------------------------------ pictures

    @Test
    public void aStorePictureKeyIsReservedOnEveryHost() throws Exception {
        assertEquals(MediaCommands.STORE_PICTURES_PREFIX, "storePictures/");
        final SiteContext acme = TenancyFixtures.siteOf(FakeData.ACME_ORG_ID);
        for (final String key : List.of("storePictures/" + FakeData.ACME_ORG_ID + "/PRD0000001/1-960.webp",
                "storePictures/x.jpg", "/storePictures/x.jpg", "storePictures/")) {
            assertTrue(MediaCommands.isReservedKey(key), key + ": the media library never writes there");
            assertTrue(TenancyFixtures.onSite(acme, () -> MediaCommands.isReservedKey(key)),
                    key + ": not on the organization's own site either");
        }
        assertFalse(MediaCommands.isReservedKey("storepictures-guide.pdf"), "a file that merely starts like it");
        assertFalse(MediaCommands.isReservedKey("downloads/storePictures/x.jpg"), "only at the start of the key");
    }

    // ------------------------------------------------------------------ the anonymous API's path

    /** The anonymous storefront is served with no session; the signed-in store API is an ordinary API path. */
    @Test
    public void theStorefrontApiIsSessionlessAndTheSignedInStoreApiIsNot() {
        for (final String path : List.of("/api/storefront", "/api/storefront/" + FakeData.CFPW_ORG_ID,
                "/api/storefront/org-1/products/PRD0000001", "/api/storefront/org-1/quote",
                "/api/storefront;x=1/org-1", "/api/storefront/org-1;jsessionid=abc")) {
            assertTrue(SessionlessPaths.matches(at(path, "")), path);
        }
        assertTrue(SessionlessPaths.matches(at("/app/api/storefront/org-1", "/app")), "under a context path");
        for (final String path : List.of("/api/store", "/api/store/org-1/quote", "/api/store/orders",
                "/api/store/org-1/checkout", "/api/storefronts", "/api/storefrontier/org-1", "/api/store-front",
                "/store/index.jsf", "/api/trips/api/storefront/x")) {
            assertFalse(SessionlessPaths.matches(at(path, "")), path + " keeps its session");
        }
        assertTrue(SessionlessPaths.matches(at("/api/discover/trips", "")), "Discover is still sessionless too");
    }

    private static HttpServletRequest at(final String uri, final String contextPath) {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getRequestURI()).thenReturn(uri);
        Mockito.when(request.getContextPath()).thenReturn(contextPath);
        return request;
    }

    // ------------------------------------------------------------------ settings

    @Test
    public void theStorefrontsRateLimitIsTwoDeclaredSettingsInTheirOwnSection() {
        final SettingDef limit = KnownSettings.STORE_RATE_LIMIT;
        final SettingDef window = KnownSettings.STORE_RATE_WINDOW_SECONDS;
        assertEquals(List.of(limit.getName(), limit.getDefaultValue(), window.getName(), window.getDefaultValue()),
                List.of("store.rate.limit", "120", "store.rate.windowSeconds", "60"));
        assertEquals(limit.getType(), Config.Type.INT);
        assertEquals(window.getType(), Config.Type.INT);
        assertEquals(limit.intDefault(), 120, "requests");
        assertEquals(window.intDefault(), 60, "per this many seconds");
        final SettingSection section = KnownSettings.sections().stream()
                .filter(one -> "Store".equals(one.getTitle())).findFirst().orElseThrow();
        assertEquals(section.getSettings(), List.of(limit, window));
        assertTrue(KnownSettings.isKnown("store.rate.limit") && KnownSettings.isKnown("store.rate.windowSeconds"));
        assertFalse(KnownSettings.orgOverridable().contains(limit) || KnownSettings.orgOverridable().contains(window),
                "a site's own guard: no organization sets how hard its storefront may be asked");
        assertFalse(limit.getLabel().isBlank() || limit.getDescription().isBlank() || window.getLabel().isBlank()
                || window.getDescription().isBlank(), "both are worded on the Settings page");
    }

    // ------------------------------------------------------------------ the mail starter

    /**
     * The order confirmation's tokens are the mailer's contract: one it does not fill prints as text, and one a
     * language's version drops loses a line of the buyer's receipt (the seller's identity above all).
     */
    @Test
    public void theOrderConfirmationStarterCarriesItsTokensInEveryLanguage() {
        final Set<String> expected = new TreeSet<>(List.of("buyerName", "orgName", "orderNumber", "itemsBlock",
                "subtotal", "taxLine", "totalPaid", "paymentMethod", "pickupBlock", "orderUrl", "policyUrl",
                "sellerBlock", "captureId", "paymentDate"));
        assertEquals(StarterTemplates.STORE_ORDER_CONFIRMATION_ID, "store-order-confirmation");
        final ContentTemplate english = StarterTemplates.all().stream()
                .filter(template -> StarterTemplates.STORE_ORDER_CONFIRMATION_ID.equals(template.getId()))
                .findFirst().orElseThrow();

        assertEquals(tokens(english.getName() + english.getBody()), expected, "English");
        assertTrue(english.getBody().contains("Sold by {{orgName}}{{sellerBlock}}"),
                "the seller's address and email follow the seller's name: " + english.getBody());
        for (final Language language : List.of(Language.Spanish, Language.Croatian)) {
            final StarterTranslations.Version version =
                    StarterTranslations.of(StarterTemplates.STORE_ORDER_CONFIRMATION_ID, language);
            assertEquals(tokens(version.subject() + version.body()), expected, language.name());
            assertTrue(version.body().contains("{{orgName}}{{sellerBlock}}"), language + ": the seller line");
            assertTrue(tokens(version.subject()).containsAll(List.of("orderNumber", "orgName")),
                    language + ": the subject names the order and the seller");
            assertFalse(version.body().equals(english.getBody()), language + " is translated");
        }
        assertNull(StarterTranslations.of(StarterTemplates.STORE_ORDER_CONFIRMATION_ID, Language.English),
                "English is the starter itself");
    }

    private static Set<String> tokens(final String text) {
        final Set<String> found = new TreeSet<>();
        TOKEN.matcher(text).results().forEach(match -> found.add(match.group(1)));
        return found;
    }

    // ------------------------------------------------------------------ the page name and the display names

    @Test
    public void noEditablePageMayTakeTheStoresAddress() {
        assertEquals(OrgPageBootstrap.STORE_PAGE, "store");
        assertTrue(OrgPageBootstrap.isPageName("store"), "a well-formed name: it is just not free");
        assertTrue(OrgPageBootstrap.isReservedPageName("store"));
        assertTrue(OrgPageBootstrap.isReservedPageName(OrgPageBootstrap.PAY_PAGE), "the pay page's still is");
        assertFalse(OrgPageBootstrap.isReservedPageName("storefront") || OrgPageBootstrap.isReservedPageName("shop"));
        assertEquals(SitePageCommands.STORE_URL, "/store/index.jsf", "the menu row names no organization");
    }

    @Test
    public void theTwoPrivilegesAreNamedInEveryLanguage() {
        assertEquals(OrgPrivNames.orgPrivName(PrivilegeCommands.STORE_ADMIN), "Store Admin");
        assertEquals(OrgPrivNames.orgPrivName(PrivilegeCommands.STORE_ITEMS), "Store Catalog Editor");
        assertEquals(namesIn("es"), List.of("Administrador de la tienda", "Editor del catálogo de la tienda"));
        assertEquals(namesIn("hr"), List.of("Administrator trgovine", "Urednik kataloga trgovine"));
        assertEquals(namesIn("en"), List.of("Store Admin", "Store Catalog Editor"));
        for (final String base : PrivilegeCommands.ORG_SCOPED_BASES) {
            assertFalse(OrgPrivNames.orgPrivName(base).equals(base), base + " has a display name of its own");
        }
        assertEquals(OrgPrivNames.orgPrivName("somethingCustom"), "somethingCustom", "an unnamed base shows raw");
        assertEquals(new SitePageCommands(TestCallers::siteAdmin).privilegeLabel(" storeAdmin "), "Store Admin",
                "a page's 'who can see it' uses the same words");
        // The trip roles moved here with the org names: the trip editor's labels, and none for an org base.
        assertEquals(OrgPrivNames.tripRoleName(PrivilegeCommands.TRIP_MGR), "Trip Manager");
        assertEquals(OrgPrivNames.roleLabel(PrivilegeCommands.CHECKIN_STAFF),
                OrgPrivNames.englishRoleName(PrivilegeCommands.CHECKIN_STAFF));
        assertNull(OrgPrivNames.tripRoleName(PrivilegeCommands.STORE_ADMIN), "a store privilege is no trip role");
        assertNull(OrgPrivNames.tripRoleName(null));
        assertEquals(OrgPrivNames.roleLabel("somethingCustom"), "somethingCustom");
        for (final String role : PrivilegeCommands.TRIP_SCOPED_BASES) {
            assertFalse(OrgPrivNames.englishRoleName(role).isBlank() || OrgPrivNames.tripRoleName(role).equals(role),
                    role + " is named");
        }
    }

    private static List<String> namesIn(final String tag) {
        return TenancyFixtures.onSite(SiteContext.shared("names.example.org"), Locale.forLanguageTag(tag),
                () -> List.of(OrgPrivNames.orgPrivName(PrivilegeCommands.STORE_ADMIN),
                        OrgPrivNames.orgPrivName(PrivilegeCommands.STORE_ITEMS)));
    }
}
