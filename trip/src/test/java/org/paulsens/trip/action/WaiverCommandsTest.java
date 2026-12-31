package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.PageHtml;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripWaiver;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TestCallers.grant;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The waiver bean end to end against the in-memory store ({@code docs/waivers.md}): the org library and its
 * append-only versions, the trip pins and the re-sign decision, the standing matrix, signing for yourself and
 * on someone's behalf, the registration gate, and the signed copy. Each test owns its trip; the org and its
 * people are shared.
 */
public class WaiverCommandsTest {
    private static final String BODY = "<p>I accept the <b>risks</b> of travel.</p>";

    private String orgId;
    private String otherOrgId;
    private Person orgAdmin;
    private Person docAdmin;
    private Person manager;
    private Person child;
    private Person stranger;

    @BeforeClass
    public void seed() throws IOException {
        FakeData.reseed();
        final OrgCommands orgs = new OrgCommands(TestCallers::siteAdmin);
        final Organization org = orgs.createOrganization("Waivers " + RandomData.genAlpha(8), "WVR", null);
        orgId = org.getId().getValue();
        otherOrgId = orgs.createOrganization("Other " + RandomData.genAlpha(8), "OTH", null).getId().getValue();
        orgAdmin = savedPerson("Olga", "Admin");
        assertTrue(orgs.addMember(orgId, orgAdmin.getId()));
        assertTrue(orgs.setOrgAdmin(orgId, orgAdmin.getId(), true));
        // An admin holds nothing by being one: this one is the organization's Documents Admin as well.
        assertTrue(orgs.grantOrgPrivilege(orgId, orgAdmin.getId(), PrivilegeCommands.DOC_ADMIN));
        // A plain member holding Documents Admin, through the real org grant path (the local fixture is Trinity).
        docAdmin = savedPerson("Dora", "Documents");
        assertTrue(orgs.addMember(orgId, docAdmin.getId()));
        assertTrue(orgs.grantOrgPrivilege(orgId, docAdmin.getId(), PrivilegeCommands.DOC_ADMIN));
        manager = savedPerson("Ken", "Parent");
        child = savedPerson("Lucy", "Parent");
        stranger = savedPerson("Sam", "Stranger");
        manager.getManagedUsers().add(child.getId());
        assertTrue(DAO.getInstance().savePerson(manager));
    }

    // ------------------------------------------------------------------ fixtures

    private Trip newTrip(final String org) throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Waiver trip")
                .startDate(LocalDateTime.now().plusDays(40)).endDate(LocalDateTime.now().plusDays(50)).build();
        trip.setOrgId(org);
        assertTrue(DAO.getInstance().saveTrip(trip));
        return trip;
    }

    private static WaiverCommands as(final Person person) {
        return new WaiverCommands(() -> TestCallers.person(person.getId()));
    }

    private static WaiverCommands siteAdmin() {
        return new WaiverCommands(TestCallers::siteAdmin);
    }

    private WaiverDocument newDocument(final String title) {
        final WaiverCommands.Result result = as(orgAdmin).createDocument(orgId, title, BODY, null);
        assertTrue(result.ok(), result.message());
        return result.document();
    }

    private static Trip reread(final Trip trip) {
        return DAO.getInstance().getTrip(trip.getId(), Cached.NO).orElseThrow();
    }

    /** A caller source for a read that must consult no caller at all (the public policy pages). */
    private static Caller noCaller() {
        throw new AssertionError("the public read asked who is calling");
    }

    // ------------------------------------------------------------------ the org library

    @Test
    public void anOrgAdminAuthorsAndEveryEditIsANewVersion() {
        final WaiverCommands admin = as(orgAdmin);
        final WaiverDocument doc = newDocument("Liability " + RandomData.genAlpha(5));
        assertEquals(doc.getCurrentNumber(), 1);
        assertEquals(doc.getCurrent().getSha256(), WaiverHtml.sha256(BODY));
        assertTrue(admin.documents(orgId).stream().anyMatch(d -> d.getId().equals(doc.getId())));

        final WaiverCommands.Result same = admin.publishVersion(orgId, doc.getId(), doc.getTitle(), BODY, null);
        assertEquals(same.code(), WaiverCommands.Result.VALIDATION_FAILED, "an unchanged publish is refused");

        // What a published document may not hold is refused and named, never dropped silently (the owner's rule,
        // 2026-11-23): the author decides what is saved.
        final WaiverCommands.Result withScript = admin.publishVersion(orgId, doc.getId(), doc.getTitle(),
                "<p>New words.</p><script>alert(1)</script><p onclick=\"x()\">a</p>", "Reworded");
        assertEquals(withScript.code(), WaiverCommands.Result.VALIDATION_FAILED);
        assertTrue(withScript.message().startsWith("This text cannot be published as written."), withScript.message());
        assertTrue(withScript.message().contains("The <script> tag"), withScript.message());
        assertTrue(withScript.message().contains("The onclick attribute on <p>"), withScript.message());
        final WaiverCommands.Result v2 = admin.publishVersion(orgId, doc.getId(), doc.getTitle(),
                "<p>New words.</p>", "Reworded");
        assertTrue(v2.ok(), v2.message());
        final WaiverDocument stored = admin.document(orgId, doc.getId());
        assertEquals(stored.getVersions().size(), 2);
        assertEquals(stored.version(1).getBodyHtml(), BODY, "version 1 is never rewritten");
        assertEquals(stored.version(2).getBodyHtml(), "<p>New words.</p>");
        final String prose = "<p>Option one = $40 each, and online = free.</p>";
        assertTrue(admin.publishVersion(orgId, doc.getId(), doc.getTitle(), prose, null).ok(), "prose is not refused");
        assertEquals(admin.document(orgId, doc.getId()).version(3).getBodyHtml(), prose, "and is stored as written");
        assertEquals(stored.version(2).getNote(), "Reworded");
        assertEquals(admin.documentVersion(orgId, doc.getId(), 0).getNumber(), 3, "0 asks for the newest");
        assertEquals(admin.documentVersion(orgId, doc.getId(), 1).getNumber(), 1);
        assertNull(admin.documentVersion(orgId, "nope", 1));
        assertEquals(admin.tripsUsing(orgId, doc.getId()), 0);
    }

    @Test
    public void theLibraryRefusesOutsidersAndBadInput() {
        final WaiverCommands outsider = as(stranger);
        assertFalse(outsider.canManage(orgId));
        assertTrue(outsider.documents(orgId).isEmpty());
        assertNull(outsider.document(orgId, FakeData.CFPW_WAIVER_ID));
        assertEquals(outsider.tripsUsing(orgId, "x"), 0);
        assertEquals(outsider.createDocument(orgId, "T", BODY, null).code(), WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(outsider.publishVersion(orgId, "x", "T", BODY, null).code(), WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(outsider.setRetired(orgId, "x", true).code(), WaiverCommands.Result.NOT_ALLOWED);

        final WaiverCommands admin = as(orgAdmin);
        assertEquals(admin.createDocument(orgId, " ", BODY, null).message(), "Give the document a title.");
        assertEquals(admin.createDocument(orgId, "x".repeat(WaiverCommands.MAX_TITLE + 1), BODY, null).code(),
                WaiverCommands.Result.VALIDATION_FAILED);
        assertEquals(admin.createDocument(orgId, "T", "<p><br></p>", null).message(), "The document has no text.");
        assertEquals(admin.createDocument(orgId, "T", null, null).code(), WaiverCommands.Result.VALIDATION_FAILED);
        // A body over the cap is refused before anything reads it, so a crafted one costs nothing (review, F2).
        final String huge = "<p>Terms</p>" + "<scr".repeat(50_000) + "<script>" + "ipt>".repeat(50_000);
        final long started = System.nanoTime();
        assertEquals(admin.createDocument(orgId, "T", huge, null).message(),
                String.format("The document is too long to publish (%,d characters; at most %,d).", huge.length(),
                        WaiverHtml.MAX_BODY));
        assertTrue(System.nanoTime() - started < 1_000_000_000L, "refused at once");
        assertTrue(admin.createDocument(orgId, "T", "<p>Terms</p><img src=x onerror=\"alert(1)\"", null).message()
                .contains("The text ends inside an unfinished tag"), "an unfinished tag is named (review blocker F1)");
        assertEquals(admin.createDocument(orgId, "T", BODY, "n".repeat(WaiverCommands.MAX_NOTE + 1)).code(),
                WaiverCommands.Result.VALIDATION_FAILED);
        assertEquals(admin.publishVersion(orgId, "missing", "T", BODY, null).code(), WaiverCommands.Result.NOT_FOUND);
        assertEquals(admin.setRetired(orgId, "missing", true).code(), WaiverCommands.Result.NOT_FOUND);
        assertFalse(admin.canManage(otherOrgId), "an org admin manages their own org only");
    }

    @Test
    public void aRetiredDocumentLeavesThePickersButNotTheTripsThatRequireIt() throws IOException {
        final WaiverDocument doc = newDocument("Retire me " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        final WaiverCommands admin = siteAdmin();
        assertNull(admin.addToTrip(trip, doc.getId()));
        assertTrue(as(orgAdmin).setRetired(orgId, doc.getId(), true).ok());
        assertTrue(as(orgAdmin).setRetired(orgId, doc.getId(), true).ok(), "retiring twice is a no-op");
        assertTrue(admin.choicesForTrip(trip).stream().noneMatch(d -> d.getId().equals(doc.getId())));
        assertEquals(admin.requirements(trip, child.getId()).size(), 1, "the trip still requires it");
        assertTrue(admin.pinRows(trip).get(0).retired());
        assertEquals(admin.addToTrip(newTrip(orgId), doc.getId()), "That document is not available for this trip.");
        assertTrue(as(orgAdmin).setRetired(orgId, doc.getId(), false).ok());
        assertTrue(as(orgAdmin).tripsUsing(orgId, doc.getId()) <= 1,
                "counts at most the one trip that pins it (among the org's recent trips)");
    }

    @Test
    public void aLostRaceIsAConflictNotAMerge() throws IOException {
        final WaiverDocument doc = newDocument("Race " + RandomData.genAlpha(5));
        final WaiverDocument stale = DAO.getInstance().getWaiverDocument(orgId, doc.getId(), Cached.NO).orElseThrow();
        assertTrue(as(orgAdmin).publishVersion(orgId, doc.getId(), doc.getTitle(), "<p>v2</p>", null).ok());
        stale.setTitle("Stale");
        try {
            DAO.getInstance().saveWaiverDocument(stale);
            throw new AssertionError("a stale version must not save");
        } catch (final software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException expected) {
            assertEquals(stale.getVersion(), 1L, "the version is restored after a lost race");
        }
    }

    /** The row guard's refusal names byte counts in English: the caller reads the bundle's sentence instead. */
    @Test
    public void anOversizedDocumentSaysItsOwnSentenceNotTheStores() throws IOException {
        final WaiverDocument doc = newDocument("Large " + RandomData.genAlpha(5));
        final DAO oversized = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IllegalArgumentException("The document 'Large' is too large to store (351204 bytes"
                + " with every version; max 350000).")).when(oversized).saveWaiverDocument(Mockito.any());
        final WaiverCommands.Result refused;
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(oversized);
            refused = as(orgAdmin).publishVersion(orgId, doc.getId(), doc.getTitle(), "<p>v2</p>", null);
        }
        assertEquals(refused.code(), WaiverCommands.Result.VALIDATION_FAILED, "the code the REST answer maps to 400");
        assertEquals(refused.message(), "The document is too large to save: shorten its text, or start a new"
                + " document for the next version.");
    }

    // ------------------------------------------------------------------ Documents Admins and policy pages

    @Test
    public void aDocumentsAdminManagesTheirOwnOrgOnly() throws IOException {
        final WaiverCommands docs = as(docAdmin);
        assertFalse(new OrgCommands(() -> TestCallers.person(docAdmin.getId())).canManageOrg(orgId),
                "the fixture is not an org admin");
        assertTrue(docs.canManage(orgId));
        assertFalse(docs.canManage(otherOrgId), "a Documents Admin of one org manages no other");
        // The trip read behind the library's Trips count: open to the Documents Admin, the Trips page's still shut.
        final Caller dora = TestCallers.person(docAdmin.getId());
        assertEquals(OrgSet.one(orgId, dora, OrgSet.Need.DOCUMENTS).ids(), Set.of(orgId));
        assertTrue(OrgSet.one(orgId, dora, OrgSet.Need.VIEW_TRIPS).isEmpty(), "not the Trips page's gate");
        assertTrue(OrgSet.one(otherOrgId, dora, OrgSet.Need.DOCUMENTS).isEmpty());
        assertTrue(OrgSet.one(orgId, TestCallers.person(stranger.getId()), OrgSet.Need.DOCUMENTS).isEmpty());
        assertEquals(OrgSet.one(orgId, TestCallers.person(orgAdmin.getId()), OrgSet.Need.DOCUMENTS).ids(),
                Set.of(orgId), "an org admin passes too");
        final WaiverCommands.Result created = docs.createDocument(orgId, "Doc admin " + RandomData.genAlpha(5),
                BODY, null);
        assertTrue(created.ok(), created.message());
        final WaiverDocument doc = created.document();
        assertTrue(docs.documents(orgId).stream().anyMatch(d -> d.getId().equals(doc.getId())));
        assertTrue(docs.publishVersion(orgId, doc.getId(), doc.getTitle(), "<p>v2</p>", null).ok());
        assertTrue(docs.setRetired(orgId, doc.getId(), true).ok());
        assertTrue(docs.setRetired(orgId, doc.getId(), false).ok());

        final Trip trip = newTrip(orgId);
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        assertEquals(docs.tripsUsing(orgId, doc.getId()), 1, "counted without the Trips page's gate");

        assertTrue(docs.documents(otherOrgId).isEmpty());
        assertEquals(docs.tripsUsing(otherOrgId, doc.getId()), 0);
        assertEquals(docs.createDocument(otherOrgId, "T", BODY, null).code(), WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(docs.createDocument(otherOrgId, AdminDocKind.PRIVACY, null, BODY, null).code(),
                WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(docs.createDocument(otherOrgId, "T", BODY, null).message(),
                "Documents Admin required.");
        assertNull(docs.policyDocument(otherOrgId, AdminDocKind.PRIVACY));
    }

    @Test
    public void onePolicyDocumentPerKindAndNeverOnATrip() throws IOException {
        final String org = new OrgCommands(TestCallers::siteAdmin)
                .createOrganization("Policies " + RandomData.genAlpha(8), "POL", null).getId().getValue();
        final WaiverCommands site = siteAdmin();
        assertTrue(site.publishedPolicy(org, AdminDocKind.PRIVACY).isEmpty(), "none yet: the platform text only");
        assertNull(site.policyHtml(org, AdminDocKind.PRIVACY));
        assertNull(site.policyPublishedAt(org, AdminDocKind.PRIVACY));

        final WaiverCommands.Result first = site.createDocument(org, AdminDocKind.PRIVACY, "Typed", BODY, null);
        assertTrue(first.ok(), first.message());
        final WaiverDocument privacy = first.document();
        assertEquals(privacy.getKind(), AdminDocKind.PRIVACY);
        assertEquals(privacy.getTitle(), "Privacy Policy", "the fixed title, whatever was typed");
        final WaiverCommands.Result second = site.createDocument(org, AdminDocKind.PRIVACY, null, "<p>B</p>", null);
        assertEquals(second.code(), WaiverCommands.Result.VALIDATION_FAILED, "one live document per policy kind");
        assertEquals(second.message(),
                "Your site already has its own text for this page (Privacy Policy): edit that one, or remove it"
                        + " first.");
        assertTrue(site.createDocument(org, AdminDocKind.TERMS, null, "<p>Terms</p>", null).ok(), "another kind");
        final WaiverCommands.Result waiver = site.createDocument(org, "Waiver", BODY, null);
        assertTrue(waiver.ok(), waiver.message());

        assertTrue(site.publishVersion(org, privacy.getId(), "Renamed", "<p>v2</p>", null).ok());
        final WaiverDocument v2 = site.document(org, privacy.getId());
        assertEquals(v2.getTitle(), "Privacy Policy", "a policy document's title never changes");
        assertEquals(v2.getCurrent().getTitle(), "Privacy Policy");
        assertEquals(site.publishVersion(org, privacy.getId(), "Renamed", "<p>v2</p>", null).code(),
                WaiverCommands.Result.VALIDATION_FAILED, "a new title alone is no change for a policy document");

        // The library page's two groups and its policy rows.
        assertEquals(site.tripDocuments(org).stream().map(WaiverDocument::getId).toList(),
                List.of(waiver.document().getId()));
        assertEquals(site.documents(org).size(), 3, "the REST list holds every kind");
        assertEquals(site.policyDocument(org, AdminDocKind.PRIVACY).getId(), privacy.getId());
        assertNull(site.policyDocument(org, AdminDocKind.SUPPORT));
        assertNull(site.policyDocument(org, AdminDocKind.TRIP));
        assertNull(as(stranger).policyDocument(org, AdminDocKind.PRIVACY), "gated like the library");
        assertEquals(site.getPolicyKinds(), List.of(AdminDocKind.PRIVACY, AdminDocKind.TERMS, AdminDocKind.SUPPORT));
        assertEquals(site.policyTitle(AdminDocKind.TERMS), "Terms of Use");
        assertEquals(site.policyTitle(AdminDocKind.SUPPORT), "Support");
        assertNull(site.policyTitle(AdminDocKind.TRIP));
        assertNull(site.policyTitle(null));

        // The public read: the newest version, through no caller at all.
        final WaiverCommands anonymous = new WaiverCommands(WaiverCommandsTest::noCaller);
        assertEquals(anonymous.publishedPolicy(org, AdminDocKind.PRIVACY).orElseThrow().getNumber(), 2);
        assertEquals(anonymous.policyHtml(org, AdminDocKind.PRIVACY), PageHtml.clean("<p>v2</p>"));
        assertEquals(anonymous.policyPublishedAt(org, AdminDocKind.PRIVACY), v2.getCurrent().getPublishedAt());
        assertTrue(anonymous.publishedPolicy(org, AdminDocKind.SUPPORT).isEmpty());
        assertTrue(anonymous.publishedPolicy(org, AdminDocKind.TRIP).isEmpty(), "a trip document is no page text");
        assertTrue(anonymous.publishedPolicy(org, null).isEmpty());
        assertTrue(anonymous.publishedPolicy(null, AdminDocKind.PRIVACY).isEmpty());
        assertTrue(anonymous.publishedPolicy(otherOrgId, AdminDocKind.PRIVACY).isEmpty(), "never another org's");

        // Only TRIP documents reach a trip, by every path.
        final Trip trip = newTrip(org);
        assertEquals(site.choicesForTrip(trip).stream().map(WaiverDocument::getId).toList(),
                List.of(waiver.document().getId()));
        assertEquals(site.addToTrip(trip, privacy.getId()), "That document is not available for this trip.");
        assertEquals(site.replacePins(trip, List.of(TripWaiver.builder().waiverId(privacy.getId()).version(1)
                .build())), "Unknown document or version: " + privacy.getId() + " v1.");
        assertEquals(site.moveVersion(trip, privacy.getId(), 1, true), "That version is not available.");
        assertTrue(reread(trip).getWaivers().isEmpty());

        // Removing it is a retire: the page shows the platform text again, and a new one may be added; the old
        // one cannot then be restored beside it.
        assertTrue(site.setRetired(org, privacy.getId(), true).ok());
        assertTrue(anonymous.publishedPolicy(org, AdminDocKind.PRIVACY).isEmpty());
        assertTrue(site.createDocument(org, AdminDocKind.PRIVACY, null, "<p>New</p>", null).ok());
        assertEquals(site.setRetired(org, privacy.getId(), false).code(), WaiverCommands.Result.VALIDATION_FAILED);
        assertEquals(anonymous.publishedPolicy(org, AdminDocKind.PRIVACY).orElseThrow().getBodyHtml(), "<p>New</p>");
    }

    // ------------------------------------------------------------------ the store's two policies

    /** An organization whose store is available, with its Store Admin, a Documents Admin and an org admin. */
    private record StoreOrg(String id, Person storeAdmin, Person docAdmin, Person orgAdmin) {
    }

    private static StoreOrg storeOrg() {
        final Organization org = StoreStaffFixtures.orgWithStore("Policies");
        final Person orgAdmin = StoreStaffFixtures.member(org, "Olga");
        TenancyFixtures.makeOrgAdmin(org, orgAdmin);
        return new StoreOrg(org.getId().getValue(),
                StoreStaffFixtures.memberHolding(org, "Sasha", PrivilegeCommands.STORE_ADMIN),
                StoreStaffFixtures.memberHolding(org, "Dora", PrivilegeCommands.DOC_ADMIN), orgAdmin);
    }

    private static List<AdminDocKind> kindsOf(final List<WaiverDocument> documents) {
        return documents.stream().map(WaiverDocument::getKind).sorted().toList();
    }

    @Test
    public void aStoreAdminAuthorsTheTwoStorePoliciesAndGainsNothingOverAnyOtherDocument() {
        final StoreOrg shop = storeOrg();
        final String org = shop.id();
        final WaiverCommands store = as(shop.storeAdmin());
        assertTrue(store.canManage(org, AdminDocKind.STORE_TERMS));
        assertTrue(store.canManage(org, AdminDocKind.STORE_REFUND));
        assertTrue(store.canManageSome(org));
        assertFalse(store.canManage(org), "a Store Admin is no Documents Admin");
        for (final AdminDocKind other : List.of(AdminDocKind.TRIP, AdminDocKind.PRIVACY, AdminDocKind.TERMS,
                AdminDocKind.SUPPORT)) {
            assertFalse(store.canManage(org, other), other.name());
            assertEquals(store.createDocument(org, other, "Typed", BODY, null).code(),
                    WaiverCommands.Result.NOT_ALLOWED, other.name());
        }
        assertFalse(store.canManage(org, null), "no kind is the library's own gate");

        final WaiverCommands.Result terms = store.createDocument(org, AdminDocKind.STORE_TERMS, "Typed", BODY, null);
        assertTrue(terms.ok(), terms.message());
        assertEquals(terms.document().getTitle(), "Terms of Sale", "a policy kind's title is fixed");
        assertEquals(terms.document().getCreatedBy(), shop.storeAdmin().getId());
        final WaiverCommands.Result next = store.publishVersion(org, terms.document().getId(), "Renamed",
                "<p>Second text.</p>", "v2");
        assertTrue(next.ok(), next.message());
        assertEquals(next.document().getCurrentNumber(), 2);
        assertEquals(next.document().getTitle(), "Terms of Sale");
        assertEquals(store.createDocument(org, AdminDocKind.STORE_TERMS, null, BODY, null).code(),
                WaiverCommands.Result.VALIDATION_FAILED, "one live document per kind");
        assertNotNull(store.saveFromPage(org, "", "STORE_REFUND", "", "<p>Thirty days.</p>", null),
                "the settings tab's own save");
        assertNull(store.saveFromPage(org, "", "TRIP", "A release", BODY, null), "and nothing else through it");
        assertNull(store.saveFromPage(org, "", "PRIVACY", "", BODY, null));

        // The library's own documents, written by those who may: the Store Admin reads and changes none of them.
        final WaiverCommands library = as(shop.docAdmin());
        final WaiverDocument release = library.createDocument(org, "Release " + RandomData.genAlpha(5), BODY, null)
                .document();
        final WaiverDocument privacy = library.createDocument(org, AdminDocKind.PRIVACY, null, BODY, null).document();
        assertEquals(kindsOf(store.documents(org)), List.of(AdminDocKind.STORE_TERMS, AdminDocKind.STORE_REFUND));
        assertTrue(store.tripDocuments(org).isEmpty());
        assertNull(store.document(org, release.getId()));
        assertNull(store.documentVersion(org, release.getId(), 1));
        assertNull(store.policyDocument(org, AdminDocKind.PRIVACY));
        assertEquals(store.publishVersion(org, release.getId(), "Mine now", "<p>Changed.</p>", null).code(),
                WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(store.publishVersion(org, privacy.getId(), null, "<p>Changed.</p>", null).code(),
                WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(store.setRetired(org, release.getId(), true).code(), WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(store.setRetired(org, privacy.getId(), true).code(), WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(store.tripsUsing(org, release.getId()), 0);
        assertEquals(library.document(org, release.getId()).getCurrentNumber(), 1, "untouched");
        assertFalse(library.document(org, privacy.getId()).isRetired());

        assertNotNull(store.document(org, terms.document().getId()));
        assertEquals(store.documentVersion(org, terms.document().getId(), 1).getBodyHtml(), BODY);
        assertEquals(store.policyDocument(org, AdminDocKind.STORE_TERMS).getId(), terms.document().getId());
        assertTrue(store.setRetired(org, terms.document().getId(), true).ok(), "its own policy it may retire");
        assertTrue(store.setRetired(org, terms.document().getId(), false).ok());

        assertEquals(store.createDocument(otherOrgId, AdminDocKind.STORE_TERMS, null, BODY, null).code(),
                WaiverCommands.Result.NOT_ALLOWED, "and never another organization's");
        final StoreOrg elsewhere = storeOrg();
        final WaiverCommands foreign = as(elsewhere.storeAdmin());
        assertFalse(foreign.canManage(org, AdminDocKind.STORE_TERMS));
        assertFalse(foreign.canManageSome(org));
        assertTrue(foreign.documents(org).isEmpty());
        assertNull(foreign.document(org, terms.document().getId()));
        assertEquals(foreign.publishVersion(org, terms.document().getId(), null, "<p>Theirs.</p>", null).code(),
                WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(foreign.setRetired(org, terms.document().getId(), true).code(),
                WaiverCommands.Result.NOT_ALLOWED);
    }

    @Test
    public void aDocumentsManagerAuthorsTheStorePoliciesWhileTheStoreIsAvailable() {
        final StoreOrg shop = storeOrg();
        final String org = shop.id();
        final WaiverCommands docs = as(shop.docAdmin());
        assertTrue(docs.canManage(org, AdminDocKind.STORE_TERMS));
        assertTrue(docs.canManage(org, AdminDocKind.STORE_REFUND));
        final WaiverCommands.Result refund = docs.createDocument(org, AdminDocKind.STORE_REFUND, null, BODY, null);
        assertTrue(refund.ok(), refund.message());
        assertEquals(refund.document().getTitle(), "Refund Policy");
        assertEquals(as(shop.orgAdmin()).publishVersion(org, refund.document().getId(), null, "<p>no</p>", null)
                .code(), WaiverCommands.Result.NOT_ALLOWED, "an org admin is no documents manager by being one");
        assertTrue(docs.publishVersion(org, refund.document().getId(), null, "<p>v2</p>", null).ok());
        assertTrue(siteAdmin().publishVersion(org, refund.document().getId(), null, "<p>v3</p>", null).ok());
        assertTrue(docs.createDocument(org, "Release " + RandomData.genAlpha(5), BODY, null).ok());
        assertEquals(kindsOf(docs.documents(org)), List.of(AdminDocKind.TRIP, AdminDocKind.STORE_REFUND),
                "the library lists every kind its managers may author");
        assertEquals(as(shop.storeAdmin()).documentVersion(org, refund.document().getId(), 0).getNumber(), 3,
                "and the Store Admin reads the same policy");

        final WaiverCommands anonymous = new WaiverCommands(WaiverCommandsTest::noCaller);
        assertEquals(anonymous.publishedPolicy(org, AdminDocKind.STORE_REFUND).orElseThrow().getNumber(), 3,
                "public text: no caller is asked");
        assertEquals(anonymous.policyHtml(org, AdminDocKind.STORE_REFUND), PageHtml.clean("<p>v3</p>"));
        assertNotNull(anonymous.policyPublishedAt(org, AdminDocKind.STORE_REFUND));
        assertTrue(anonymous.publishedPolicy(org, AdminDocKind.STORE_TERMS).isEmpty(), "none published yet");

        for (final WaiverCommands outsider : List.of(as(stranger), as(manager),
                new WaiverCommands(StoreStaffFixtures::anonymous))) {
            assertFalse(outsider.canManage(org, AdminDocKind.STORE_TERMS));
            assertFalse(outsider.canManageSome(org));
            assertTrue(outsider.documents(org).isEmpty());
            assertEquals(outsider.createDocument(org, AdminDocKind.STORE_TERMS, null, BODY, null).code(),
                    WaiverCommands.Result.NOT_ALLOWED);
            assertEquals(outsider.publishVersion(org, refund.document().getId(), null, "<p>x</p>", null).code(),
                    WaiverCommands.Result.NOT_ALLOWED);
        }
    }

    @Test
    public void bothStoreKindsAreRefusedForEveryoneWhileTheStoreIsNotAvailable() {
        final StoreOrg shop = storeOrg();
        final String org = shop.id();
        final WaiverDocument terms = as(shop.storeAdmin()).createDocument(org, AdminDocKind.STORE_TERMS, null, BODY,
                null).document();
        final WaiverDocument refund = as(shop.docAdmin()).createDocument(org, AdminDocKind.STORE_REFUND, null, BODY,
                null).document();
        final WaiverDocument privacy = as(shop.docAdmin()).createDocument(org, AdminDocKind.PRIVACY, null, BODY,
                null).document();
        final WaiverDocument release = as(shop.docAdmin()).createDocument(org, "Release " + RandomData.genAlpha(5),
                BODY, null).document();
        final WaiverCommands anonymous = new WaiverCommands(WaiverCommandsTest::noCaller);
        assertTrue(anonymous.publishedPolicy(org, AdminDocKind.STORE_TERMS).isPresent());

        StoreStaffFixtures.available(org, false);
        final Map<String, WaiverCommands> everyone = Map.of("the Store Admin", as(shop.storeAdmin()),
                "a Documents Admin", as(shop.docAdmin()), "the org admin", as(shop.orgAdmin()),
                "a site administrator", siteAdmin());
        for (final Map.Entry<String, WaiverCommands> who : everyone.entrySet()) {
            final WaiverCommands bean = who.getValue();
            for (final WaiverDocument policy : List.of(terms, refund)) {
                assertFalse(bean.canManage(org, policy.getKind()), who.getKey());
                assertNull(bean.document(org, policy.getId()), who.getKey());
                assertNull(bean.documentVersion(org, policy.getId(), 1), who.getKey());
                assertNull(bean.policyDocument(org, policy.getKind()), who.getKey());
                assertEquals(bean.publishVersion(org, policy.getId(), null, "<p>While off.</p>", null).code(),
                        WaiverCommands.Result.NOT_ALLOWED, who.getKey());
                assertEquals(bean.setRetired(org, policy.getId(), true).code(), WaiverCommands.Result.NOT_ALLOWED,
                        who.getKey());
                assertEquals(bean.createDocument(org, policy.getKind(), null, BODY, null).code(),
                        WaiverCommands.Result.NOT_ALLOWED, who.getKey());
                assertNull(bean.saveFromPage(org, policy.getId(), policy.getKind().name(), "", "<p>Page.</p>", null),
                        who.getKey());
                assertNull(bean.saveFromPage(org, "", policy.getKind().name(), "", "<p>Page.</p>", null),
                        who.getKey());
            }
            assertTrue(bean.documents(org).stream().noneMatch(doc -> doc.getKind().isStorePolicy()), who.getKey());
        }
        assertFalse(as(shop.storeAdmin()).canManageSome(org), "the Store Admin's grant is inert");
        assertTrue(as(shop.storeAdmin()).documents(org).isEmpty());
        for (final AdminDocKind kind : List.of(AdminDocKind.STORE_TERMS, AdminDocKind.STORE_REFUND)) {
            assertTrue(anonymous.publishedPolicy(org, kind).isEmpty(), "with the store off it has no terms to show");
            assertNull(anonymous.policyHtml(org, kind));
            assertNull(anonymous.policyPublishedAt(org, kind));
        }

        // Everything that is not the store's is exactly as it was.
        final WaiverCommands docs = as(shop.docAdmin());
        assertTrue(docs.canManage(org));
        assertEquals(kindsOf(docs.documents(org)), List.of(AdminDocKind.TRIP, AdminDocKind.PRIVACY));
        assertTrue(docs.publishVersion(org, release.getId(), "Release", "<p>Still editable.</p>", null).ok());
        assertTrue(docs.publishVersion(org, privacy.getId(), null, "<p>Still ours.</p>", null).ok());
        assertTrue(docs.createDocument(org, AdminDocKind.SUPPORT, null, BODY, null).ok());
        assertEquals(anonymous.publishedPolicy(org, AdminDocKind.PRIVACY).orElseThrow().getNumber(), 2);
        assertEquals(DAO.getInstance().getWaiverDocument(org, terms.getId(), Cached.NO).orElseThrow()
                .getCurrentNumber(), 1, "the stored policy is untouched, only out of reach");

        // An organization whose store was never turned on: the same, for its admin and a site administrator.
        assertFalse(as(orgAdmin).canManage(orgId, AdminDocKind.STORE_TERMS));
        assertEquals(as(orgAdmin).createDocument(orgId, AdminDocKind.STORE_TERMS, null, BODY, null).code(),
                WaiverCommands.Result.NOT_ALLOWED);
        assertEquals(siteAdmin().createDocument(orgId, AdminDocKind.STORE_REFUND, null, BODY, null).code(),
                WaiverCommands.Result.NOT_ALLOWED);
        assertTrue(anonymous.publishedPolicy(orgId, AdminDocKind.STORE_TERMS).isEmpty());

        StoreStaffFixtures.available(org, true);
        assertEquals(anonymous.publishedPolicy(org, AdminDocKind.STORE_TERMS).orElseThrow().getNumber(), 1,
                "turned on again, what it published is back");
        assertTrue(as(shop.storeAdmin()).publishVersion(org, terms.getId(), null, "<p>Back.</p>", null).ok());
    }

    // ------------------------------------------------------------------ trip pins

    @Test
    public void pinsAreOrgScopedAndGatedOnTheTripsRoles() throws IOException {
        final WaiverDocument doc = newDocument("Pins " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        final Trip foreign = newTrip(otherOrgId);
        assertEquals(as(stranger).addToTrip(trip, doc.getId()), "Registration admin or trip manager required.");
        assertFalse(as(stranger).canConfigure(trip));
        assertFalse(as(stranger).canConfigure(null));
        assertTrue(as(stranger).choicesForTrip(trip).isEmpty());

        final Person.Id regAdmin = grant(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId());
        final WaiverCommands configurer = new WaiverCommands(() -> TestCallers.person(regAdmin));
        assertTrue(configurer.canConfigure(trip));
        assertTrue(configurer.choicesForTrip(trip).stream().anyMatch(d -> d.getId().equals(doc.getId())));
        assertNull(configurer.addToTrip(trip, doc.getId()));
        assertEquals(configurer.addToTrip(trip, doc.getId()), "The trip already requires '" + doc.getTitle() + "'.");
        assertTrue(configurer.choicesForTrip(trip).stream().noneMatch(d -> d.getId().equals(doc.getId())));
        final TripWaiver pin = reread(trip).waiver(doc.getId());
        assertNotNull(pin, "the dialog's change is saved onto the stored trip at once");
        assertEquals(pin.getVersion(), 1);
        assertTrue(pin.isAcceptOlder());
        assertEquals(pin.getAddedBy(), regAdmin);

        final Person.Id tripMgr = grant(PrivilegeCommands.TRIP_MGR, foreign.getId());
        assertEquals(new WaiverCommands(() -> TestCallers.person(tripMgr)).addToTrip(foreign, doc.getId()),
                "That document is not available for this trip.", "another org's document never reaches a trip");

        assertNull(configurer.removeFromTrip(trip, doc.getId()));
        assertNull(configurer.removeFromTrip(trip, doc.getId()), "removing an absent pin is a no-op");
        assertTrue(reread(trip).getWaivers().isEmpty());
        assertEquals(as(stranger).removeFromTrip(trip, doc.getId()), "Registration admin or trip manager required.");
    }

    @Test
    public void movingAPinRecordsTheResignDecision() throws IOException {
        final WaiverDocument doc = newDocument("Move " + RandomData.genAlpha(5));
        assertTrue(as(orgAdmin).publishVersion(orgId, doc.getId(), doc.getTitle(), "<p>v2</p>", null).ok());
        final Trip trip = newTrip(orgId);
        final WaiverCommands admin = siteAdmin();
        assertTrue(admin.replacePins(trip, List.of(TripWaiver.builder().waiverId(doc.getId()).version(1).build()))
                == null);
        assertTrue(admin.pinRows(trip).get(0).newerAvailable());
        assertNull(admin.moveVersion(trip, doc.getId(), 2, false));
        final TripWaiver moved = reread(trip).waiver(doc.getId());
        assertEquals(moved.getVersion(), 2);
        assertFalse(moved.isAcceptOlder());
        assertFalse(admin.pinRows(trip).get(0).newerAvailable());
        assertEquals(admin.moveVersion(trip, doc.getId(), 9, true), "That version is not available.");
        assertEquals(admin.moveVersion(trip, "unknown", 1, true), "That version is not available.");
        assertEquals(as(stranger).moveVersion(trip, doc.getId(), 1, true),
                "Registration admin or trip manager required.");
    }

    @Test
    public void replacingPinsValidatesEveryEntry() throws IOException {
        final WaiverDocument doc = newDocument("Replace " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        final WaiverCommands admin = siteAdmin();
        final TripWaiver good = TripWaiver.builder().waiverId(doc.getId()).version(1).acceptOlder(false).build();
        assertEquals(admin.replacePins(trip, List.of(good, good)), "A document is listed twice: " + doc.getTitle()
                + ".");
        assertEquals(admin.replacePins(trip, List.of(TripWaiver.builder().waiverId(doc.getId()).version(4).build())),
                "Unknown document or version: " + doc.getId() + " v4.");
        assertNull(admin.replacePins(trip, List.of(good)));
        assertFalse(reread(trip).waiver(doc.getId()).isAcceptOlder());
        assertNull(admin.replacePins(trip, null), "null clears every pin");
        assertTrue(reread(trip).getWaivers().isEmpty());
        assertEquals(as(stranger).replacePins(trip, List.of(good)), "Registration admin or trip manager required.");
        assertTrue(admin.pinRows(null).isEmpty());
    }

    @Test
    public void anUnsavedTripKeepsItsPinsOnTheDraftOnly() {
        final WaiverDocument doc = newDocument("Draft " + RandomData.genAlpha(5));
        final Trip draft = Trip.builder().id(UUID.randomUUID().toString()).title("Unsaved").build();
        draft.setOrgId(orgId);
        assertNull(siteAdmin().addToTrip(draft, doc.getId()));
        assertNotNull(draft.waiver(doc.getId()));
        assertTrue(DAO.getInstance().getTrip(draft.getId(), Cached.NO).isEmpty());
    }

    // ------------------------------------------------------------------ standing and signing

    @Test
    public void theStandingMatrix() {
        final TripWaiver pin = TripWaiver.builder().waiverId("w").version(2).acceptOlder(true).build();
        final TripWaiver strict = TripWaiver.builder().waiverId("w").version(2).acceptOlder(false).build();
        final WaiverAcceptance v1 = WaiverAcceptance.builder().waiverId("w").version(1).build();
        final WaiverAcceptance v2 = WaiverAcceptance.builder().waiverId("w").version(2).build();
        final WaiverAcceptance v3 = WaiverAcceptance.builder().waiverId("w").version(3).build();
        assertEquals(WaiverCommands.standingOf(pin, List.of()), WaiverCommands.Standing.MISSING);
        assertEquals(WaiverCommands.standingOf(pin, List.of(v1)), WaiverCommands.Standing.SIGNED_OLDER);
        assertEquals(WaiverCommands.standingOf(strict, List.of(v1)), WaiverCommands.Standing.OUTDATED);
        assertEquals(WaiverCommands.standingOf(strict, List.of(v1, v2)), WaiverCommands.Standing.SIGNED);
        assertEquals(WaiverCommands.standingOf(strict, List.of(v3)), WaiverCommands.Standing.SIGNED,
                "a newer text than the pin counts (the pin was moved back)");
        assertTrue(WaiverCommands.Standing.SIGNED_OLDER.isSatisfied());
        assertFalse(WaiverCommands.Standing.OUTDATED.isSatisfied());
    }

    @Test
    public void aManagerSignsForTheirChildAndTheRecordSaysSo() throws IOException {
        final WaiverDocument doc = newDocument("Sign " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        final WaiverCommands admin = siteAdmin();
        assertNull(admin.addToTrip(trip, doc.getId()));
        final Trip stored = reread(trip);
        final WaiverCommands ken = as(manager);
        assertFalse(ken.isSatisfied(stored, child.getId()));
        assertEquals(ken.statusText(stored, child.getId()), "Missing 1");
        assertEquals(ken.pendingFor(stored, child.getId()).get(0).getStandingKey(), "MISSING");

        final WaiverCommands.ClientInfo client = new WaiverCommands.ClientInfo(WaiverAcceptance.Client.IOS,
                "203.0.113.9", "UniteTrip/1.0.7");
        assertEquals(ken.accept(stored, child.getId(), doc.getId(), 1, true, false, client).code(),
                WaiverCommands.AcceptResult.MISSING_ATTESTATION);
        assertEquals(ken.accept(stored, child.getId(), doc.getId(), 2, true, true, client).code(),
                WaiverCommands.AcceptResult.NOT_PINNED);
        assertEquals(ken.accept(stored, stranger.getId(), doc.getId(), 1, true, true, client).code(),
                WaiverCommands.AcceptResult.NOT_ALLOWED);
        assertEquals(ken.accept(stored, Person.Id.newInstance(), doc.getId(), 1, true, true, client).code(),
                WaiverCommands.AcceptResult.NOT_ALLOWED, "an unknown traveler is nobody Ken manages");
        assertEquals(ken.accept(null, child.getId(), doc.getId(), 1, true, true, client).code(),
                WaiverCommands.AcceptResult.NOT_FOUND);
        assertEquals(siteAdmin().accept(stored, child.getId(), doc.getId(), 1, true, true, client).code(),
                WaiverCommands.AcceptResult.NOT_ALLOWED, "a login with no person row cannot sign");

        final WaiverCommands.AcceptResult signed = ken.accept(stored, child.getId(), doc.getId(), 1, true, true,
                client);
        assertTrue(signed.ok(), signed.message());
        final WaiverAcceptance row = signed.acceptance();
        assertEquals(row.getSignerId(), manager.getId());
        assertEquals(row.getPersonId(), child.getId());
        assertTrue(row.isOnBehalf());
        assertEquals(row.getSignerName(), "Ken Parent");
        assertEquals(row.getSubjectName(), "Lucy Parent");
        assertEquals(row.getClient(), WaiverAcceptance.Client.IOS);
        assertEquals(row.getIp(), "203.0.113.9");
        assertEquals(row.getSha256(), WaiverHtml.sha256(BODY));
        assertEquals(row.getOrgId(), orgId);
        assertTrue(ken.isSatisfied(stored, child.getId()));
        assertEquals(ken.statusText(stored, child.getId()), "Signed");

        final WaiverCommands.AcceptResult again = ken.accept(stored, child.getId(), doc.getId(), 1, true, true, null);
        assertTrue(again.ok());
        assertEquals(again.acceptance().getAcceptedAt(), row.getAcceptedAt(), "a second signature answers the first");
        assertEquals(DAO.getInstance().getWaiverAcceptances(trip.getId(), child.getId()).size(), 1);

        assertEquals(ken.acceptancesFor(stored, child.getId()).size(), 1);
        assertTrue(as(stranger).acceptancesFor(stored, child.getId()).isEmpty());
        assertTrue(ken.canReadRecords(stored, child.getId()));
        assertFalse(as(stranger).canReadRecords(stored, child.getId()));
        assertFalse(ken.canReadRecords(null, child.getId()));
        final Person.Id staff = grant(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId());
        assertTrue(new WaiverCommands(() -> TestCallers.person(staff)).canReadRecords(stored, child.getId()));
    }

    @Test
    public void movingWithoutAcceptingOlderMakesEveryoneSignAgain() throws IOException {
        final WaiverDocument doc = newDocument("Resign " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        final WaiverCommands lucy = as(child);
        assertTrue(lucy.accept(reread(trip), child.getId(), doc.getId(), 1, true, true, null).ok());
        assertFalse(lucy.accept(reread(trip), child.getId(), doc.getId(), 1, true, true, null).acceptance()
                .isOnBehalf(), "signing for yourself is not on anyone's behalf");
        assertTrue(as(orgAdmin).publishVersion(orgId, doc.getId(), doc.getTitle(), "<p>v2</p>", null).ok());

        final Trip kept = reread(trip);
        assertNull(siteAdmin().moveVersion(kept, doc.getId(), 2, true));
        assertEquals(lucy.requirements(reread(trip), child.getId()).get(0).getStanding(),
                WaiverCommands.Standing.SIGNED_OLDER);
        assertEquals(lucy.statusText(reread(trip), child.getId()), "Signed (earlier version)");
        assertEquals(lucy.requirements(reread(trip), child.getId()).get(0).getAcceptance().getVersion(), 1);

        final Trip strict = reread(trip);
        assertNull(siteAdmin().moveVersion(strict, doc.getId(), 2, false));
        assertEquals(lucy.statusText(reread(trip), child.getId()), "Must re-sign 1");
        assertFalse(lucy.isSatisfied(reread(trip), child.getId()));
        assertEquals(lucy.statusText(reread(trip), stranger.getId()), "Missing 1");
        assertEquals(lucy.statusText(newTrip(orgId), child.getId()), "", "no documents, no status");
    }

    @Test
    public void theWebsiteChecksBecomeAgreementsOnlyWhenBothBoxesAreTicked() throws IOException {
        final WaiverDocument doc = newDocument("Checks " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        final String lucy = child.getId().getValue();
        final Map<String, Object> checks = new HashMap<>();
        checks.put(WaiverCommands.checkKey(lucy, doc.getId(), 1, "agree"), Boolean.TRUE);
        assertTrue(WaiverCommands.agreementsFromChecks(checks).isEmpty(), "agree alone is not an agreement");
        checks.put(new WaiverCommands().key(lucy, doc.getId(), 1, "attest"), Boolean.TRUE);
        checks.put("malformed", Boolean.TRUE);
        checks.put(lucy + "|w|notanumber|agree", Boolean.TRUE);
        checks.put(lucy + "|w|notanumber|attest", Boolean.TRUE);
        final Map<String, List<WaiverCommands.Agreement>> agreements = WaiverCommands.agreementsFromChecks(checks);
        assertEquals(agreements.get(lucy), List.of(new WaiverCommands.Agreement(doc.getId(), 1, true, true)));
        assertTrue(WaiverCommands.agreementsFromChecks(null).isEmpty());

        final WaiverCommands ken = as(manager);
        ken.signFromPage(reread(trip), lucy, Map.of());
        assertFalse(ken.isSatisfied(reread(trip), child.getId()), "nothing ticked signs nothing");
        ken.signFromPage(null, lucy, checks);
        ken.signFromPage(reread(trip), lucy, checks);
        assertTrue(ken.isSatisfied(reread(trip), child.getId()));
        assertTrue(ken.applyAgreements(null, child.getId(), List.of(), null).isEmpty());
    }

    @Test
    public void aRefusedAgreementIsReported() throws IOException {
        final WaiverDocument doc = newDocument("Refused " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        final List<String> problems = as(stranger).applyAgreements(reread(trip), child.getId(),
                List.of(new WaiverCommands.Agreement(doc.getId(), 1, true, true)), null);
        assertEquals(problems, List.of(doc.getTitle() + ": You cannot sign for this traveler."));
        as(stranger).signFromPage(reread(trip), child.getId().getValue(),
                Map.of(WaiverCommands.checkKey(child.getId().getValue(), doc.getId(), 1, "agree"), Boolean.TRUE,
                        WaiverCommands.checkKey(child.getId().getValue(), doc.getId(), 1, "attest"), Boolean.TRUE));
        assertFalse(as(stranger).isSatisfied(reread(trip), child.getId()));
    }

    // ------------------------------------------------------------------ the registration gate

    @Test
    public void registrationIsRefusedUntilEveryDocumentIsAgreed() throws IOException {
        final WaiverDocument doc = newDocument("Gate " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        final Trip stored = reread(trip);
        final RegistrationCommands reg = new RegistrationCommands(() -> TestCallers.person(manager.getId()));
        final Map<String, Object> selected = new HashMap<>(Map.of(child.getId().getValue(), Boolean.TRUE,
                manager.getId().getValue(), Boolean.TRUE));
        final Map<String, Registration> regs = new HashMap<>();
        regs.put(child.getId().getValue(), new Registration(stored.getId(), child.getId()));
        regs.put(manager.getId().getValue(), new Registration(stored.getId(), manager.getId()));

        final RegistrationCommands.PartyOutcome refused = reg.registerPartyOutcome(stored, selected, regs, null);
        assertTrue(refused.registered().isEmpty());
        assertEquals(refused.refused().get(child.getId().getValue()),
                RegistrationCommands.PartyOutcome.WAIVERS_REQUIRED);

        final Map<String, List<WaiverCommands.Agreement>> agreements = new HashMap<>();
        agreements.put(child.getId().getValue(), List.of(new WaiverCommands.Agreement(doc.getId(), 1, true, true)));
        agreements.put(manager.getId().getValue(), List.of(new WaiverCommands.Agreement(doc.getId(), 1, true, false)));
        final RegistrationCommands.PartyOutcome mixed = reg.registerPartyOutcome(stored, selected, regs, null,
                agreements, new WaiverCommands.ClientInfo(WaiverAcceptance.Client.WEB, null, null));
        assertEquals(mixed.registered().stream().map(Person::getId).toList(), List.of(child.getId()));
        assertEquals(mixed.refused(), Map.of(manager.getId().getValue(),
                RegistrationCommands.PartyOutcome.WAIVERS_REQUIRED), "one unticked box refuses only that traveler");

        // The page path: the draft's flat check map, growling the refusal (no FacesContext here, so silently).
        final Map<String, Object> checks = new HashMap<>();
        final String me = manager.getId().getValue();
        checks.put(WaiverCommands.checkKey(me, doc.getId(), 1, "agree"), Boolean.TRUE);
        checks.put(WaiverCommands.checkKey(me, doc.getId(), 1, "attest"), Boolean.TRUE);
        final Map<String, Registration> mine = new HashMap<>();
        mine.put(me, new Registration(stored.getId(), manager.getId()));
        final List<Person> registered = reg.registerParty(stored, Map.of(me, Boolean.TRUE), mine, null, checks);
        assertEquals(registered.stream().map(Person::getId).toList(), List.of(manager.getId()));
        assertEquals(reg.registerParty(stored, Map.of(me, Boolean.TRUE),
                Map.of(me, new Registration(stored.getId(), manager.getId())), null, null).size(), 1,
                "a signature already on record satisfies the gate with no boxes ticked");
    }

    @Test
    public void theRefusalGrowlNamesTheDocumentsRule() throws IOException {
        final WaiverDocument doc = newDocument("Growl " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        final RegistrationCommands reg = new RegistrationCommands(() -> TestCallers.person(stranger.getId()));
        final String id = stranger.getId().getValue();
        assertTrue(reg.registerParty(reread(trip), Map.of(id, Boolean.TRUE),
                Map.of(id, new Registration(trip.getId(), stranger.getId())), null).isEmpty());
    }

    // ------------------------------------------------------------------ the pages' wrappers

    @Test
    public void thePageWrappersSaveAndRefuse() throws IOException {
        final WaiverCommands admin = as(orgAdmin);
        final String title = "Page " + RandomData.genAlpha(5);
        final String id = admin.saveFromPage(orgId, null, null, title, BODY, null);
        assertNotNull(id, "a blank id creates");
        assertEquals(admin.document(orgId, id).getKind(), AdminDocKind.TRIP, "a blank kind is a trip document");
        assertNotNull(admin.saveFromPage(orgId, id, "TRIP", title, "<p>v2</p>", "edit"),
                "an id publishes the next version");
        assertEquals(admin.document(orgId, id).getCurrentNumber(), 2);
        assertNull(admin.saveFromPage(orgId, id, null, " ", BODY, null), "a refusal answers null");
        assertNull(admin.saveFromPage(orgId, null, "BOGUS", title, BODY, null), "an unknown kind is refused");
        final String support = admin.saveFromPage(orgId, null, "SUPPORT", null, BODY, null);
        assertNotNull(support, "a policy kind needs no typed title");
        assertEquals(admin.document(orgId, support).getKind(), AdminDocKind.SUPPORT);
        assertNotNull(admin.saveFromPage(orgId, support, "SUPPORT", null, "<p>More help</p>", null));
        admin.retireFromPage(orgId, support, true);
        assertTrue(admin.document(orgId, support).isRetired(), "a policy row's Remove retires it");
        admin.retireFromPage(orgId, support, false);
        assertFalse(admin.document(orgId, support).isRetired());
        admin.retireFromPage(orgId, support, true);
        admin.retireFromPage(orgId, id, true);
        assertTrue(admin.document(orgId, id).isRetired());
        admin.retireFromPage(orgId, id, false);
        admin.retireFromPage(orgId, "missing", true);
        assertFalse(admin.document(orgId, id).isRetired());

        final Trip trip = newTrip(orgId);
        final WaiverCommands site = siteAdmin();
        assertTrue(site.changeFromPage(trip, "add", id, 0, true));
        assertTrue(site.changeFromPage(trip, "move", id, 1, false));
        assertEquals(reread(trip).waiver(id).getVersion(), 1);
        assertFalse(site.changeFromPage(trip, "move", id, 5, true));
        assertFalse(site.changeFromPage(trip, "bogus", id, 0, true));
        assertFalse(site.changeFromPage(trip, null, id, 0, true));
        assertTrue(site.changeFromPage(trip, "remove", id, 0, true));
        assertTrue(reread(trip).getWaivers().isEmpty());
    }

    // ------------------------------------------------------------------ the signed copy

    @Test
    public void theSignedCopyIsAPdfForThoseWhoMayReadIt() throws IOException {
        final WaiverDocument doc = newDocument("Copy " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        final WaiverAcceptance row = as(manager).accept(reread(trip), child.getId(), doc.getId(), 1, true, true,
                new WaiverCommands.ClientInfo(WaiverAcceptance.Client.WEB, "198.51.100.1", "Safari")).acceptance();
        final byte[] pdf = as(manager).signedPdf(trip.getId(), child.getId(), doc.getId(), 1);
        assertNotNull(pdf);
        assertEquals(new String(pdf, 0, 4, java.nio.charset.StandardCharsets.ISO_8859_1), "%PDF");
        assertNull(as(stranger).signedPdf(trip.getId(), child.getId(), doc.getId(), 1));
        assertNull(as(manager).signedPdf(trip.getId(), child.getId(), doc.getId(), 2), "no such signature");
        assertNull(as(manager).signedPdf(null, child.getId(), doc.getId(), 1));
        assertNull(as(manager).signedPdf(trip.getId(), child.getId(), null, 1));
        assertEquals(WaiverCommands.pdfPath(row), "/waivers/signed?trip=" + trip.getId() + "&person="
                + child.getId().getValue() + "&waiver=" + doc.getId() + "&version=1");
        assertEquals(new WaiverCommands().pdfLink(row), WaiverCommands.pdfPath(row));
        assertNull(new WaiverCommands().pdfLink(null));
    }

    /**
     * The signed copy is a record, so it is kept in the TRIP's language whoever downloads it: the frame and the
     * two attestations drawn with it. The sign page and the apps show the attestations in the signer's own.
     */
    @Test
    public void theSignedCopyIsKeptInTheTripsLanguage() throws IOException {
        final WaiverDocument doc = newDocument("Copia " + RandomData.genAlpha(5));
        final Trip trip = newTrip(orgId);
        trip.setLanguage(Language.Spanish);
        assertTrue(DAO.getInstance().saveTrip(trip));
        assertNull(siteAdmin().addToTrip(trip, doc.getId()));
        as(manager).accept(reread(trip), child.getId(), doc.getId(), 1, true, true,
                new WaiverCommands.ClientInfo(WaiverAcceptance.Client.WEB, "198.51.100.1", "Safari"));
        final String text = String.join("\n", PdfText.pages(
                as(manager).signedPdf(trip.getId(), child.getId(), doc.getId(), 1)));
        assertTrue(text.contains("Firmado por"), text);
        assertTrue(text.contains(WaiverCommands.agreeText(doc.getTitle(), Language.Spanish.getLocale())), text);
        assertFalse(text.contains("Signed by"), text);
        assertEquals(WaiverCommands.agreeText("Normas", Language.Spanish.getLocale()), "He leído y acepto: Normas.");
    }

    @Test
    public void theTwoSentencesAreTheRecordsWords() {
        assertEquals(WaiverCommands.agreeText("Code of Conduct", Locale.ENGLISH),
                "I have read and agree to Code of Conduct.");
        assertEquals(WaiverCommands.agreeText(null, Locale.ENGLISH), "I have read and agree to this document.");
        assertEquals(WaiverCommands.authorityText("Lucy Parent", Locale.ENGLISH),
                "I attest that I am Lucy Parent, or that I am authorized to sign on Lucy Parent's behalf.");
        assertEquals(WaiverCommands.authorityText(" ", Locale.ENGLISH),
                "I attest that I am this traveler, or that I am authorized to sign on this traveler's behalf.");
        final WaiverCommands bean = new WaiverCommands();
        assertEquals(bean.agree("X"), WaiverCommands.agreeText("X", Locale.ENGLISH));
        assertEquals(bean.authority("Y"), WaiverCommands.authorityText("Y", Locale.ENGLISH));
        assertEquals(bean.authorityFor(Person.builder().first("Ann").last("Lee").build()),
                WaiverCommands.authorityText("Ann Lee", Locale.ENGLISH));
        assertEquals(bean.authorityFor(null), WaiverCommands.authorityText(null, Locale.ENGLISH));
        assertEquals(bean.signedLine(null), "");
        assertEquals(bean.signedLine(WaiverAcceptance.builder().version(2).signerName("Ken Parent")
                .acceptedAt(java.time.Instant.parse("2026-10-27T23:00:00Z")).build()),
                "Signed v2 on Oct 27, 2026 by Ken Parent");
        assertEquals(bean.signedLine(WaiverAcceptance.builder().version(1).build()), "Signed v1");
        assertEquals(WaiverCommands.ClientInfo.web().client(), WaiverAcceptance.Client.WEB);
        assertNull(WaiverCommands.ClientInfo.of(WaiverAcceptance.Client.API, null).ip());
        assertTrue(new WaiverCommands.Result(WaiverCommands.Result.OK, null, null).ok());
        final List<String> ids = new ArrayList<>();
        ids.add("x");
        assertTrue(new WaiverCommands.PinRow("w", "T", 1, true, 0, false, true).missing());
        assertFalse(new WaiverCommands.PinRow("w", "T", 1, true, 3, false, true).newerAvailable(), ids.get(0));
        assertNotNull(new AuditCommands().waiver(org.paulsens.trip.audit.AuditEventBuilder.TARGET_WAIVER, "w", orgId,
                "msg", AuditActor.from(null)));
    }
}
