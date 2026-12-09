package org.paulsens.trip.action;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.store.Viewer;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.reread;
import static org.paulsens.trip.action.TenancyFixtures.siteOf;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * {@link StoreAccess}: who has a store, whether it is open, who may run it, and which organization a store page
 * is for ({@code docs/store.md}, "Access"). Four facts kept apart, and one rule over all of them: an
 * organization is the boundary, so every answer is about ONE organization and a grant in one says nothing about
 * another. Each test makes its own organizations; the two seeded stores are never switched or closed.
 */
public class StoreAccessTest {

    /** A host no organization owns, with a made-up name: the shared tier. */
    private static final SiteContext SHARED = SiteContext.shared("store-access.example.org");

    // ------------------------------------------------------------------ available

    @Test
    public void aStoreIsNotAvailableUntilASiteAdministratorTurnsItOnAndNobodyBypassesThat() {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final StoreAccess siteAdmin = StoreTestOrgs.asSiteAdmin();

        assertFalse(siteAdmin.isAvailable(orgId), "off for every organization by default, a site admin's view too");
        assertFalse(siteAdmin.isOpen(orgId));
        assertFalse(siteAdmin.canManageStore(orgId), "a site administrator manages any AVAILABLE store, no other");
        assertFalse(siteAdmin.canManageItems(orgId));
        assertNull(siteAdmin.processorConfig(orgId), "nothing is set up yet");

        StoreTestOrgs.turnOn(org);

        assertTrue(siteAdmin.isAvailable(orgId));
        assertTrue(siteAdmin.isAvailable(" " + orgId + " "), "an id is read trimmed");
        assertTrue(anonymous().isAvailable(orgId), "a fact about the organization, whoever asks");
        assertFalse(siteAdmin.isOpen(orgId), "available is not open: its own admin has not switched it on");
        assertTrue(siteAdmin.canManageStore(orgId));
    }

    @Test
    public void everyAnswerForNoOrganizationOrAnUnknownOneIsNo() {
        final StoreAccess siteAdmin = StoreTestOrgs.asSiteAdmin();
        final String unknown = Organization.Id.newInstance().getValue();
        for (final String orgId : Arrays.asList(null, "", "  ", unknown)) {
            assertFalse(siteAdmin.isAvailable(orgId), "available: '" + orgId + "'");
            assertFalse(siteAdmin.isOpen(orgId), "open: '" + orgId + "'");
            assertFalse(siteAdmin.canManageStore(orgId), "manage: '" + orgId + "'");
            assertFalse(siteAdmin.canManageItems(orgId), "items: '" + orgId + "'");
            assertNull(siteAdmin.processorConfig(orgId), "processor: '" + orgId + "'");
            assertFalse(siteAdmin.settingsOf(orgId).isEnabled(), "settings: '" + orgId + "'");
            assertEquals(siteAdmin.viewer(orgId).tripIds(), Set.of());
        }
        assertEquals(siteAdmin.settingsOf(null), StoreSettings.blank(null), "never null: the blank settings");
        assertEquals(siteAdmin.settingsOf(unknown), StoreSettings.blank(unknown));
        assertFalse(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(siteAdmin.setStoreAvailable(unknown, true)))
                .isEmpty(), "and nothing turns on a store for an organization that is not there");
    }

    // ------------------------------------------------------------------ open

    @Test
    public void aStoreIsOpenOnlyWhileItIsAvailableSwitchedOnAndPayable() throws IOException {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final StoreAccess access = anonymous();
        StoreTestOrgs.turnOn(org);
        assertEquals(access.settingsOf(orgId), StoreSettings.blank(orgId), "no settings saved: the blank ones");

        StoreTestOrgs.enable(org, true);
        assertFalse(access.isOpen(orgId), "switched on, but with no processor nothing can be paid");
        assertNull(access.processorConfig(orgId));

        final PaymentProcessorConfig config = StoreTestOrgs.processor(org, true);
        payDefault(org, config.getId().getValue());
        assertEquals(access.processorConfig(orgId).getId(), config.getId(),
                "the organization's payment default, when the store names none");
        assertTrue(access.isOpen(orgId), "available, enabled, payable: open");

        StoreTestOrgs.enable(org, false);
        assertFalse(access.isOpen(orgId), "its own admin closed it");
        StoreTestOrgs.enable(org, true);
        assertTrue(access.isOpen(orgId));

        final PaymentProcessorConfig off = StoreTestOrgs.processor(org, false);
        override(orgId, off.getId().getValue());
        assertNull(access.processorConfig(orgId), "the store's own override wins, and a disabled config pays nothing");
        assertFalse(access.isOpen(orgId), "it does NOT fall back to the default behind a named, disabled config");
        override(orgId, PaymentProcessorConfig.Id.newInstance().getValue());
        assertFalse(access.isOpen(orgId), "a config that is not there");
        override(orgId, StoreTestOrgs.processor(orgWithAdmin(savedPerson()), true).getId().getValue());
        assertFalse(access.isOpen(orgId), "another organization's config is read by THIS organization and misses");
        override(orgId, null);
        assertTrue(access.isOpen(orgId), "back on the default");
        payDefault(org, " ");
        assertFalse(access.isOpen(orgId), "a blank default is none");
        payDefault(org, config.getId().getValue());

        StoreTestOrgs.turnOff(org);
        assertFalse(access.isOpen(orgId), "the site administrator's switch closes it at once");
        assertTrue(access.settingsOf(orgId).isEnabled(), "though nothing of the store's own was changed");
        assertNotNull(access.processorConfig(orgId));
    }

    /** The menu asks on every row of every page: one answer per request, forgotten by whoever changes it. */
    @Test
    public void whetherAStoreIsOpenIsKeptForTheRequestUntilItsWriterSaysItChanged() {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        StoreTestOrgs.open(org);
        final StoreAccess access = anonymous();
        final Map<String, Object> request = new HashMap<>();
        TestFaces.install(request);
        try {
            assertTrue(access.isOpen(orgId));
            assertEquals(onSite(siteOf(orgId), access::soleOpenOrgId), orgId);

            StoreTestOrgs.enable(org, false);

            assertTrue(access.isOpen(orgId), "the answer this request already gave is the answer it keeps");
            assertEquals(onSite(siteOf(orgId), access::soleOpenOrgId), orgId);
            access.settingsChanged(orgId);
            assertFalse(access.isOpen(orgId), "until the writer says it changed");
            assertNull(onSite(siteOf(orgId), access::soleOpenOrgId), "which forgets the one open store too");
        } finally {
            TestFaces.clear();
        }
        StoreTestOrgs.enable(org, true);
        assertTrue(access.isOpen(orgId), "off a request nothing is kept");
        access.settingsChanged(orgId);
    }

    // ------------------------------------------------------------------ who may run it

    @Test
    public void aStoreIsRunByItsStoreAdminItsItemsByAnItemsHolderAndByNobodyElse() {
        final Person orgAdmin = savedPerson();
        final Person storeAdmin = savedPerson();
        final Person items = savedPerson();
        final Person member = savedPerson();
        final Person elsewhere = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final Organization other = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        for (final Person person : List.of(storeAdmin, items, member)) {
            TenancyFixtures.addMember(org, person);
        }
        TenancyFixtures.addMember(other, elsewhere);
        StoreTestOrgs.turnOn(org);
        StoreTestOrgs.turnOn(other);
        grant(org, storeAdmin, PrivilegeCommands.STORE_ADMIN);
        grant(org, items, PrivilegeCommands.STORE_ITEMS);
        grant(other, elsewhere, PrivilegeCommands.STORE_ADMIN);

        assertEquals(mayRun(StoreTestOrgs.asSiteAdmin(), orgId), List.of(true, true), "a site administrator");
        assertEquals(mayRun(StoreTestOrgs.accessFor(storeAdmin), orgId), List.of(true, true),
                "Store Admin runs the store, its items included");
        assertEquals(mayRun(StoreTestOrgs.accessFor(items), orgId), List.of(false, true),
                "Store Items: the products and their pictures, and nothing else of the store");
        assertEquals(mayRun(StoreTestOrgs.accessFor(orgAdmin), orgId), List.of(false, false),
                "the organization's own admin is NOT implied: they grant themselves the privilege");
        assertEquals(mayRun(StoreTestOrgs.accessFor(member), orgId), List.of(false, false), "a member");
        assertEquals(mayRun(StoreTestOrgs.accessFor(elsewhere), orgId), List.of(false, false),
                "another organization's Store Admin: a grant there is nothing here");
        assertEquals(mayRun(StoreTestOrgs.accessFor(elsewhere), other.getId().getValue()), List.of(true, true));
        assertEquals(mayRun(StoreTestOrgs.accessFor(storeAdmin), other.getId().getValue()), List.of(false, false));
        assertEquals(mayRun(anonymous(), orgId), List.of(false, false), "nobody signed in");
        assertEquals(mayRun(unsignedSiteAdmin(), orgId), List.of(false, false),
                "a site-admin flag with nobody behind it holds no store");

        grant(org, orgAdmin, PrivilegeCommands.STORE_ADMIN);
        assertEquals(mayRun(StoreTestOrgs.accessFor(orgAdmin), orgId), List.of(true, true),
                "once the org admin holds it, they run it like anyone who does");
    }

    // ------------------------------------------------------------------ the switch

    @Test
    public void turningAStoreOnOrOffWritesThatOneFieldAndIsAuditedInTheOrganizationsTrail() throws IOException {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final StoreAccess siteAdmin = StoreTestOrgs.asSiteAdmin();
        final Organization before = reread(org);

        final String on = TestWaits.captureStdout(() -> assertTrue(siteAdmin.setStoreAvailable(orgId, true)));

        final Organization stored = reread(org);
        assertEquals(stored.getOptInFeatures(), Set.of(Organization.FEATURE_STORE));
        assertEquals(stored.getVersion(), before.getVersion() + 1, "one versioned put");
        stored.setOptInFeatures(Set.of());
        stored.setVersion(before.getVersion());
        assertEquals(stored, before, "and not another field of the row moved");
        assertTrue(on.contains("| ORGANIZATION | Store turned ON for organization '" + before.getName()
                + "' | outcome=SUCCESS | target=organization:" + orgId + " | org=" + orgId), on);

        final String again = TestWaits.captureStdout(() -> assertTrue(siteAdmin.setStoreAvailable(orgId, true)));
        assertFalse(again.contains("Store turned"), "on when it is on: true, nothing written, nothing audited");
        assertEquals(reread(org).getVersion(), before.getVersion() + 1);

        final String off = TestWaits.captureStdout(
                () -> assertTrue(siteAdmin.setStoreAvailable(" " + orgId + " ", false)));
        assertTrue(off.contains("| ORGANIZATION | Store turned OFF for organization '" + before.getName() + "'"), off);
        assertEquals(reread(org).getOptInFeatures(), Set.of());
        assertFalse(DAO.getInstance().getOrganization(org.getId(), Cached.NO).orElseThrow()
                .hasFeature(Organization.FEATURE_STORE));
        assertTrue(siteAdmin.setStoreAvailable(orgId, false), "off when it is off");
    }

    @Test
    public void onlyASignedInSiteAdministratorTurnsAStoreOnAndARefusalSaysWhy() {
        final Person orgAdmin = savedPerson();
        final Person storeAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        TenancyFixtures.addMember(org, storeAdmin);
        final String notAllowed = "Not allowed: Only a site administrator can turn an organization's store on or off.";

        for (final StoreAccess refused : List.of(StoreTestOrgs.accessFor(orgAdmin), anonymous(),
                unsignedSiteAdmin())) {
            assertEquals(TestFaces.growlsOf(new HashMap<>(), () -> assertFalse(refused.setStoreAvailable(orgId, true))),
                    List.of(notAllowed));
        }
        assertFalse(StoreTestOrgs.storedAsOn(org));

        StoreTestOrgs.turnOn(org);
        grant(org, storeAdmin, PrivilegeCommands.STORE_ADMIN);
        assertEquals(TestFaces.growlsOf(new HashMap<>(),
                        () -> assertFalse(StoreTestOrgs.accessFor(storeAdmin).setStoreAvailable(orgId, false))),
                List.of(notAllowed), "running the store is not owning its switch");
        assertTrue(StoreTestOrgs.storedAsOn(org));

        for (final String noOrg : Arrays.asList(null, " ", Organization.Id.newInstance().getValue())) {
            assertEquals(TestFaces.growlsOf(new HashMap<>(),
                            () -> assertFalse(StoreTestOrgs.asSiteAdmin().setStoreAvailable(noOrg, true))),
                    List.of("Unable to save: Unknown organization."), "organization '" + noOrg + "'");
        }
    }

    /** The row is versioned: a lost race and a store that is down each refuse in their own words, and write nothing. */
    @Test
    public void aSwitchThatCannotBeSavedIsRefusedInTheBundlesWordsAndChangesNothing() {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final StoreAccess siteAdmin = StoreTestOrgs.asSiteAdmin();

        final List<String> raced = StoreFailures.growlsOfFailed(dao -> Mockito.doThrow(
                        ConditionalCheckFailedException.builder().message(StoreFailures.STORE_WORDS).build())
                .when(dao).saveOrganization(ArgumentMatchers.any()), () -> siteAdmin.setStoreAvailable(orgId, true));
        final List<String> down = StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveOrganization(ArgumentMatchers.any()),
                () -> siteAdmin.setStoreAvailable(orgId, true));
        final List<String> broken = StoreFailures.growlsOfFailed(dao -> Mockito.doThrow(
                        new IllegalStateException(StoreFailures.STORE_WORDS))
                .when(dao).saveOrganization(ArgumentMatchers.any()), () -> siteAdmin.setStoreAvailable(orgId, true));
        final List<String> declined = StoreFailures.growlsOfFailed(
                dao -> Mockito.doReturn(false).when(dao).saveOrganization(ArgumentMatchers.any()),
                () -> siteAdmin.setStoreAvailable(orgId, true));

        assertEquals(raced, List.of("Organization changed: Someone else changed this organization at the same time."
                + " Please reload the page and try again."), "a lost race: reload and try again");
        final String notSaved = "Unable to save: The store could not be turned on or off; the error has been logged."
                + " Try again.";
        StoreFailures.assertSays(down, notSaved);
        StoreFailures.assertSays(broken, notSaved);
        assertEquals(declined, List.of(), "a put the store did not take: false, and nothing claimed");
        assertTrue(raced.stream().noneMatch(growl -> growl.contains("RequestId")), raced.toString());
        assertFalse(StoreTestOrgs.storedAsOn(org), "nothing was written by any of them");
    }

    // ------------------------------------------------------------------ which organization a page is for

    @Test
    public void onAnOrganizationsOwnSiteAStorePageIsThatOrganizationsWhateverTheAddressNames() {
        final Organization own = orgWithAdmin(savedPerson());
        final Organization other = orgWithAdmin(savedPerson());
        final String ownId = own.getId().getValue();
        StoreTestOrgs.turnOn(other);
        final StoreAccess access = anonymous();

        assertNull(onSite(siteOf(ownId), () -> access.orgIdFor(null)), "its store is not available: a 404");
        assertNull(onSite(siteOf(ownId), () -> access.orgIdFor(other.getId().getValue())),
                "and naming an organization that has one changes nothing: the site is its own organization's");

        StoreTestOrgs.turnOn(own);

        for (final String named : Arrays.asList(null, "", ownId, other.getId().getValue(), "nonsense")) {
            assertEquals(onSite(siteOf(ownId), () -> access.orgIdFor(named)), ownId, "?org=" + named);
        }
        assertEquals(onSite(siteOf(ownId), () -> StoreTestOrgs.asSiteAdmin().orgIdFor(other.getId().getValue())),
                ownId, "for a site administrator too");
    }

    @Test
    public void onASharedHostAStorePageIsTheNamedOrganizationsWhenTheHostReachesIt() throws IOException {
        final Person admin = savedPerson();
        final Organization shop = orgWithAdmin(admin);
        final Organization noStore = orgWithAdmin(admin);
        final Organization optedOut = orgWithAdmin(admin);
        final Organization hosted = SitePageCommandsTest.host(orgWithAdmin(admin));
        final String shopId = shop.getId().getValue();
        for (final Organization org : List.of(shop, optedOut, hosted)) {
            StoreTestOrgs.turnOn(org);
        }
        assertEquals(OrgSharedSites.save(TenancyFixtures.asSiteAdmin(), optedOut.getId().getValue(), false),
                OrgSharedSites.Outcome.SAVED);
        final StoreAccess access = anonymous();

        assertEquals(onSite(SHARED, () -> access.orgIdFor(shopId)), shopId,
                "an organization with no site of its own is reached by the shared host");
        assertEquals(onSite(SHARED, () -> access.orgIdFor("  " + shopId + " ")), shopId, "the parameter is trimmed");
        assertNull(onSite(SHARED, () -> access.orgIdFor(noStore.getId().getValue())), "no store: a 404");
        assertNull(onSite(SHARED, () -> access.orgIdFor(optedOut.getId().getValue())),
                "an organization that left the shared sites is not reached, store or no store");
        assertNull(onSite(SHARED, () -> access.orgIdFor(hosted.getId().getValue())),
                "nor one with a site of its own that this host does not curate");
        assertNull(onSite(SHARED, () -> access.orgIdFor(Organization.Id.newInstance().getValue())), "unknown");
        assertNull(onSite(SHARED, () -> access.orgIdFor("not-an-organization")));
        assertEquals(onSite(siteOf(hosted.getId().getValue()), () -> access.orgIdFor(null)),
                hosted.getId().getValue(), "its own site reaches it");
        assertEquals(access.orgIdFor(shopId), shopId, "off a request there is no host to draw a boundary from");
    }

    /** With no organization named, a shared host's store address is the one open store it reaches, or nothing. */
    @Test
    public void withNoOrganizationNamedAStorePageIsTheOneOpenStoreTheHostReaches() {
        final StoreAccess access = Mockito.spy(anonymous());
        Mockito.doReturn("the-one-open-store").when(access).soleOpenOrgId();
        for (final String none : Arrays.asList(null, "", "   ")) {
            assertEquals(onSite(SHARED, () -> access.orgIdFor(none)), "the-one-open-store", "?org='" + none + "'");
        }
        Mockito.doReturn(null).when(access).soleOpenOrgId();
        assertNull(onSite(SHARED, () -> access.orgIdFor(null)), "none or several: no store page without a name");
    }

    @Test
    public void theOneOpenStoreIsAnsweredOnlyWhenExactlyOneReachableStoreIsOpen() {
        final Organization first = orgWithAdmin(savedPerson());
        final Organization second = orgWithAdmin(savedPerson());
        final String firstId = first.getId().getValue();
        final StoreAccess access = anonymous();

        assertNull(onSite(siteOf(firstId), access::soleOpenOrgId), "none: the site's organization has no store");
        StoreTestOrgs.turnOn(first);
        assertNull(onSite(siteOf(firstId), access::soleOpenOrgId), "available is not open");

        StoreTestOrgs.open(first);
        StoreTestOrgs.open(second);

        assertEquals(onSite(siteOf(firstId), access::soleOpenOrgId), firstId,
                "exactly one: an organization's site reaches its own store and no other, however many are open");
        assertEquals(onSite(siteOf(second.getId().getValue()), access::soleOpenOrgId), second.getId().getValue());
        assertNull(access.soleOpenOrgId(),
                "several: off a request every organization is reached, and two open stores never share an address");
        assertNull(onSite(SHARED, access::soleOpenOrgId),
                "nor on a shared host that reaches both (and the seeded CFPW store beside them)");

        StoreTestOrgs.enable(first, false);
        assertNull(onSite(siteOf(firstId), access::soleOpenOrgId), "closed again: none");
    }

    // ------------------------------------------------------------------ the viewer

    @Test
    public void theViewerIsTheCallerAndTheTripsOfThisOrganizationTheyTravelOn() {
        final Person traveler = savedPerson();
        final Person member = savedPerson();
        final Person stranger = savedPerson();
        final Organization org = TenancyFixtures.org("Viewer", traveler, member);
        final Organization other = TenancyFixtures.org("Viewer other", traveler);
        final String orgId = org.getId().getValue();
        final Trip trip = TenancyFixtures.tripOwnedBy(org, traveler);
        final Trip second = TenancyFixtures.tripOwnedBy(org, traveler);
        final Trip theirs = TenancyFixtures.tripOwnedBy(other, traveler);
        TenancyFixtures.tripOwnedBy(org, member);

        assertEquals(anonymous().viewer(orgId), Viewer.anonymous(), "nobody signed in");
        assertEquals(StoreTestOrgs.accessFor(traveler).viewer(null), Viewer.anonymous());
        assertEquals(StoreTestOrgs.accessFor(traveler).viewer(" "), Viewer.anonymous());

        final Viewer viewer = StoreTestOrgs.accessFor(traveler).viewer(orgId);
        assertEquals(viewer.personId(), traveler.getId());
        assertEquals(viewer.tripIds(), Set.of(trip.getId(), second.getId()),
                "the trips of THIS organization whose roster holds them, and not another organization's");
        assertFalse(viewer.tripIds().contains(theirs.getId()));
        assertEquals(StoreTestOrgs.accessFor(traveler).viewer(other.getId().getValue()).tripIds(),
                Set.of(theirs.getId()), "asked of the other organization, that one's");
        assertTrue(viewer.signedIn());

        final Viewer strangersView = StoreTestOrgs.accessFor(stranger).viewer(orgId);
        assertEquals(strangersView, new Viewer(stranger.getId(), Set.of()),
                "signed in and no member here: a person with no trips, never an error");
        assertEquals(StoreTestOrgs.accessFor(member).viewer(orgId).tripIds().size(), 1);

        final Map<String, Object> request = new HashMap<>();
        TestFaces.install(request);
        try {
            final StoreAccess access = StoreTestOrgs.accessFor(traveler);
            final Viewer kept = access.viewer(orgId);
            assertSame(access.viewer(orgId), kept, "worked out once for the request");
            assertEquals(access.viewer(other.getId().getValue()).tripIds(), Set.of(theirs.getId()),
                    "and kept per organization: one organization's answer is never another's");
        } finally {
            TestFaces.clear();
        }
    }

    // ------------------------------------------------------------------ the menu row

    /** {@code SitePageCommands.storeInMenu} is this class's answer and nothing else: the row follows the store. */
    @Test
    public void theMenusStoreRowIsListedExactlyWhileTheStoreIsOpen() {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final SitePageCommands pages = new SitePageCommands(() -> Caller.of(null));

        assertFalse(pages.storeInMenu(orgId), "no store");
        StoreTestOrgs.turnOn(org);
        assertFalse(pages.storeInMenu(orgId), "available, not open");
        StoreTestOrgs.open(org);
        assertTrue(pages.storeInMenu(orgId), "open");
        StoreTestOrgs.enable(org, false);
        assertFalse(pages.storeInMenu(orgId), "closed by its admin: gone at once");
        StoreTestOrgs.enable(org, true);
        StoreTestOrgs.turnOff(org);
        assertFalse(pages.storeInMenu(orgId), "turned off by a site administrator: gone at once");
        assertFalse(pages.storeInMenu(null));
        assertFalse(pages.storeInMenu(" "));
    }

    // ------------------------------------------------------------------ helpers

    private static StoreAccess anonymous() {
        return new StoreAccess(() -> Caller.of(null));
    }

    /** The site-admin flag with nobody signed in behind it: what a half-built session could present. */
    private static StoreAccess unsignedSiteAdmin() {
        return new StoreAccess(() -> new Caller(null, true, AuditActor.system(), new PrivilegeCommands()));
    }

    /** {@code [canManageStore, canManageItems]}. */
    private static List<Boolean> mayRun(final StoreAccess access, final String orgId) {
        return List.of(access.canManageStore(orgId), access.canManageItems(orgId));
    }

    private static void grant(final Organization org, final Person person, final String base) {
        assertTrue(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(org.getId().getValue(), person.getId(), base));
    }

    /** The organization's payment default, written to the stored row as its payment settings page does. */
    private static void payDefault(final Organization org, final String configId) throws IOException {
        final Organization stored = reread(org);
        stored.getPaymentDefaults().setProcessorConfigId(configId);
        assertTrue(DAO.getInstance().saveOrganization(stored));
    }

    /** The store's own processor, or with null none: the settings row saved with that override. */
    private static void override(final String orgId, final String configId) {
        final StoreSettings settings = DAO.getInstance().getStoreSettings(orgId, Cached.NO).orElseThrow();
        settings.setProcessorConfigId(configId);
        StoreTestOrgs.saved(settings);
    }
}
