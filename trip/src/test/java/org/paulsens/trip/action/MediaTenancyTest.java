package org.paulsens.trip.action;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * Media tenancy on the WRITE side (the 2026-09-01 production question): an organization's uploads live in
 * the org's own key namespace so the same file name from two orgs, or from an org and the shared site,
 * never meets at one object; and a row can be written only from the site that owns it -- upload-over,
 * rename, delete, slot move, visibility, metadata -- whoever asks, site admins included. The S3 client is
 * injected the way {@link MediaCommandsS3Test} does it, so no bucket is ever contacted.
 */
public class MediaTenancyTest {

    private static final Organization.Id ACME = Organization.Id.from(FakeData.ACME_ORG_ID);
    private static final Organization.Id BETA = Organization.Id.from(FakeData.BETA_ORG_ID);
    private static final SiteContext ACME_SITE = SiteContext.org(ACME, "acme", "acme.localhost");
    private static final SiteContext BETA_SITE = SiteContext.org(BETA, "beta", "beta.localhost");
    private static final String ACME_PREFIX = MediaCommands.ORG_KEY_PREFIX + FakeData.ACME_ORG_ID + "/";
    private static final String BETA_PREFIX = MediaCommands.ORG_KEY_PREFIX + FakeData.BETA_ORG_ID + "/";

    private MediaCommands media;
    private S3Client s3;
    private S3Presigner presigner;

    @BeforeClass
    public void seedAndInjectClients() throws Exception {
        DAO.getInstance();
        FakeData.addFakeData();
        System.setProperty("trip.media.bucket", "test-bucket");
        media = TestCallers.mediaAsSiteAdmin();
        s3 = Mockito.mock(S3Client.class);
        presigner = Mockito.mock(S3Presigner.class);
        inject("s3", s3);
        inject("presigner", presigner);
    }

    private void inject(final String fieldName, final Object value) throws Exception {
        final Field field = MediaCommands.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(media, value);
    }

    @BeforeMethod
    public void resetClients() {
        Mockito.reset(s3, presigner);
        Mockito.when(s3.headObject(ArgumentMatchers.any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(7L).contentType("image/jpeg").build());
    }

    @AfterClass(alwaysRun = true)
    public void clearBucket() {
        System.clearProperty("trip.media.bucket");
    }

    private boolean upload(final String key) {
        final byte[] bytes = "bytes".getBytes(StandardCharsets.UTF_8);
        return media.upload(key, new ByteArrayInputStream(bytes), bytes.length, "image/jpeg", "Title", null,
                "homepage", 0, "admin@example.com");
    }

    private List<String> putKeys() {
        final ArgumentCaptor<PutObjectRequest> put = ArgumentCaptor.forClass(PutObjectRequest.class);
        Mockito.verify(s3, Mockito.atLeast(0)).putObject(put.capture(), ArgumentMatchers.any(RequestBody.class));
        return put.getAllValues().stream().map(PutObjectRequest::key).toList();
    }

    private static MediaItem seed(final String key, final String orgId) {
        final MediaItem item = new MediaItem("tenancy-" + UUID.randomUUID(), key, "T", null, "image/jpeg", 1L,
                "homepage", 0, LocalDateTime.now(), "seed", null, null, orgId);
        Assert.assertTrue(DAO.getInstance().saveMedia(item));
        return item;
    }

    private static void drop(final MediaItem item) {
        DAO.getInstance().deleteMedia(item.getId());
    }

    /**
     * The row and the library lookups (which ask {@code Util.trimToNull(orgId)}) must read an org id by ONE rule.
     * The row once tested blank before trimming, so an id of only control characters was stored as "" while the
     * lookup asked for null, and the two halves no longer met.
     */
    @Test
    public void anOrgIdWithNothingInItIsASiteLevelRowByTheSameRuleTheLookupsUse() {
        for (final String nothing : new String[] {null, "", "   ", "\u0001\u0002", " \u0001 "}) {
            final MediaItem item = new MediaItem("tenancy-rule", "downloads/rule.jpg", "T", null, "image/jpeg", 1L,
                    nothing, 0, LocalDateTime.now(), "seed", null, null, nothing);
            Assert.assertNull(item.getOrgId(), "org id");
            Assert.assertNull(item.getSlot(), "slot");
        }
        final MediaItem kept = new MediaItem("tenancy-rule", "downloads/rule.jpg", "T", null, "image/jpeg", 1L,
                " homepage ", 0, LocalDateTime.now(), "seed", null, null, " " + FakeData.ACME_ORG_ID + " ");
        Assert.assertEquals(kept.getOrgId(), FakeData.ACME_ORG_ID);
        Assert.assertEquals(kept.getSlot(), "homepage");
    }

    @Test
    public void keysAreNamespacedPerOrgAndLeftAloneOnTheSharedSite() throws Exception {
        Assert.assertEquals(MediaCommands.siteKey("background.jpg"), "background.jpg", "shared: as typed");
        Assert.assertEquals(MediaCommands.siteKey("/downloads/x.pdf"), "downloads/x.pdf");
        Assert.assertNull(MediaCommands.siteKey(null));
        Assert.assertNull(MediaCommands.siteKey("  "));
        Assert.assertEquals(media.getSiteKeyPrefix(), "");

        final String acmes = onSite(ACME_SITE, () -> MediaCommands.siteKey("background.jpg"));
        final String betas = onSite(BETA_SITE, () -> MediaCommands.siteKey("background.jpg"));
        Assert.assertEquals(acmes, ACME_PREFIX + "background.jpg");
        Assert.assertEquals(betas, BETA_PREFIX + "background.jpg");
        Assert.assertNotEquals(acmes, betas, "the same name from two orgs is two keys");
        Assert.assertEquals(onSite(ACME_SITE, () -> MediaCommands.siteKey(acmes)), acmes,
                "already namespaced: unchanged, so the upload-url key can be repeated at confirm");
        Assert.assertEquals(onSite(ACME_SITE, () -> MediaCommands.siteKey("/" + acmes)), acmes);
        Assert.assertEquals(onSite(ACME_SITE, () -> MediaCommands.siteKey(betas)), betas,
                "another org's namespace is not nested: left as is, for the reserved check to refuse");
        Assert.assertEquals(onSite(ACME_SITE, media::getSiteKeyPrefix), ACME_PREFIX);

        Assert.assertEquals(MediaCommands.keyForOwner(null, "a.jpg"), "a.jpg");
        Assert.assertEquals(MediaCommands.keyForOwner(FakeData.ACME_ORG_ID, "a.jpg"), ACME_PREFIX + "a.jpg");
        Assert.assertNull(MediaCommands.keyForOwner(FakeData.ACME_ORG_ID, null));
    }

    @Test
    public void reservedPrefixesAreTheOtherFeaturesAndEveryOtherSitesNamespace() throws Exception {
        for (final String reserved : List.of("profilePics/p/1.jpg", "chat/t/p.jpg", "badgeImages/t/1.jpg")) {
            Assert.assertTrue(MediaCommands.isReservedKey(reserved), reserved);
            Assert.assertTrue(onSite(ACME_SITE, () -> MediaCommands.isReservedKey(reserved)), reserved);
        }
        Assert.assertTrue(MediaCommands.isReservedKey(ACME_PREFIX + "x.jpg"), "shared host: never under org/");
        Assert.assertTrue(MediaCommands.isReservedKey("org/"));
        Assert.assertTrue(onSite(BETA_SITE, () -> MediaCommands.isReservedKey(ACME_PREFIX + "x.jpg")),
                "another tenant's namespace");
        Assert.assertTrue(onSite(ACME_SITE, () -> MediaCommands.isReservedKey(ACME_PREFIX)),
                "the bare prefix names no object");
        Assert.assertFalse(onSite(ACME_SITE, () -> MediaCommands.isReservedKey(ACME_PREFIX + "x.jpg")),
                "an org's own namespace, on its own host");
        Assert.assertFalse(MediaCommands.isReservedKey("downloads/guide.pdf"));
    }

    @Test
    public void theSameFileNameFromTwoOrgsAndTheSharedSiteIsThreeObjectsAndThreeRows() throws Exception {
        final String name = "background-" + System.nanoTime() + ".jpg";
        Assert.assertTrue(onSite(ACME_SITE, () -> upload(name)));
        Assert.assertTrue(onSite(BETA_SITE, () -> upload(name)));
        Assert.assertTrue(upload(name));

        Assert.assertEquals(putKeys(), List.of(ACME_PREFIX + name, BETA_PREFIX + name, name),
                "three distinct objects, the shared site's under the bare key as always");
        final MediaItem acmes = media.getByKey(ACME_PREFIX + name);
        final MediaItem betas = media.getByKey(BETA_PREFIX + name);
        final MediaItem shared = media.getByKey(name);
        Assert.assertEquals(acmes.getOrgId(), FakeData.ACME_ORG_ID);
        Assert.assertEquals(betas.getOrgId(), FakeData.BETA_ORG_ID);
        Assert.assertNull(shared.getOrgId());
        Assert.assertEquals(List.of(acmes.getId(), betas.getId(), shared.getId()).stream().distinct().count(), 3L,
                "row ids are fresh UUIDs, never derived from the key");
        // Each is discoverable and deletable on its own site only.
        Assert.assertTrue(onSite(ACME_SITE, () -> media.getCurated().contains(acmes)));
        Assert.assertFalse(onSite(ACME_SITE, () -> media.getCurated().contains(betas)));
        Assert.assertFalse(media.getCurated().contains(acmes));
        Assert.assertFalse(media.delete(acmes.getId(), "x"), "not from the shared host");
        Assert.assertTrue(onSite(ACME_SITE, () -> media.delete(acmes.getId(), "x")));
        Assert.assertTrue(onSite(BETA_SITE, () -> media.delete(betas.getId(), "x")));
        Assert.assertTrue(media.delete(shared.getId(), "x"));
    }

    /** The overwrite hole the namespace closes, and the belt for the rows that predate it. */
    @Test
    public void anUploadNeverOverwritesAnotherOwnersObject() throws Exception {
        // Acme's fixture document predates the layout: a bare key, owned by orgId. The shared site's admin
        // asking for exactly that path must not replace Acme's bytes.
        final MediaItem acmeLegacy = DAO.getInstance().getMedia("fake-acme-doc", Cached.NO).orElseThrow();
        Assert.assertFalse(acmeLegacy.getS3Key().startsWith(MediaCommands.ORG_KEY_PREFIX), "a bare legacy key");
        Assert.assertFalse(upload(acmeLegacy.getS3Key()), "the shared site cannot overwrite a tenant's file");
        Mockito.verifyNoInteractions(s3);
        // From another org's host, or Acme's own, the same request lands in THAT org's namespace: a new
        // object each time, never an overwrite of the bare-keyed original.
        Assert.assertTrue(onSite(BETA_SITE, () -> upload(acmeLegacy.getS3Key())));
        Assert.assertTrue(onSite(ACME_SITE, () -> upload(acmeLegacy.getS3Key())));
        Assert.assertEquals(putKeys(),
                List.of(BETA_PREFIX + acmeLegacy.getS3Key(), ACME_PREFIX + acmeLegacy.getS3Key()));
        Assert.assertTrue(onSite(BETA_SITE,
                () -> media.delete(media.getByKey(BETA_PREFIX + acmeLegacy.getS3Key()).getId(), "x")));
        Assert.assertTrue(onSite(ACME_SITE,
                () -> media.delete(media.getByKey(ACME_PREFIX + acmeLegacy.getS3Key()).getId(), "x")));
        Assert.assertEquals(DAO.getInstance().getMedia("fake-acme-doc", Cached.NO).orElseThrow(), acmeLegacy,
                "the original row is untouched");

        // Reserved namespaces are refused on the PAGE path too (the API already refused them).
        Mockito.reset(s3);
        Assert.assertFalse(upload("profilePics/p1/1.jpg"));
        Assert.assertFalse(upload(ACME_PREFIX + "sneaky.jpg"), "the shared host never writes under org/");
        Assert.assertFalse(onSite(ACME_SITE, () -> upload(BETA_PREFIX + "sneaky.jpg")));
        Mockito.verifyNoInteractions(s3);
        // A feature prefix typed on an org host is harmless: it lands INSIDE the org's namespace, which no
        // feature indexes, so it is simply namespaced rather than refused.
        Assert.assertTrue(onSite(ACME_SITE, () -> upload("badgeImages/t/1.jpg")));
        Assert.assertEquals(putKeys(), List.of(ACME_PREFIX + "badgeImages/t/1.jpg"));
        Assert.assertTrue(onSite(ACME_SITE,
                () -> media.delete(media.getByKey(ACME_PREFIX + "badgeImages/t/1.jpg").getId(), "x")));

        // Re-uploading over one's OWN file stays the page's replace path.
        Mockito.reset(s3);
        final String own = "downloads/own-" + System.nanoTime() + ".pdf";
        Assert.assertTrue(upload(own));
        Assert.assertTrue(upload(own), "replacing your own file under the same name");
        Assert.assertEquals(putKeys().size(), 2);
        for (final MediaItem row : DAO.getInstance().getAllMedia(Cached.NO)) {
            if (own.equals(row.getS3Key())) {
                drop(row);
            }
        }
    }

    /** The site half of the write rule, for a SITE ADMIN: Acme's rows on Acme's host and nowhere else. */
    @Test
    public void writesAreConfinedToTheOwnersSiteEvenForASiteAdmin() throws Exception {
        final MediaItem acmes = DAO.getInstance().getMedia("fake-acme-doc", Cached.NO).orElseThrow();
        for (final SiteContext elsewhere : List.of(SiteContext.shared("localhost"), BETA_SITE,
                SiteContext.marketing("www.localhost"))) {
            onSite(elsewhere, () -> refuseEveryAcmeWrite(acmes, elsewhere));
        }
        Assert.assertEquals(DAO.getInstance().getMedia("fake-acme-doc", Cached.NO).orElseThrow(), acmes,
                "nothing changed");

        onSite(ACME_SITE, () -> writeAcmesRowOnlyOnAcme(acmes));
        Assert.assertEquals(DAO.getInstance().getMedia("fake-acme-doc", Cached.NO).orElseThrow(), acmes);

        // A chat album is the trip's: moderated wherever the trip's pages are, whichever org owns the rows.
        final MediaItem chat = new MediaItem("chat-x", "chat/t/p.jpg", "p", null, "image/jpeg", 1L,
                "tripChat-t", 0, LocalDateTime.now(), "x", null, null, FakeData.BETA_ORG_ID);
        Assert.assertTrue(MediaCommands.writableHere(chat));
        Assert.assertTrue(media.mayManage(chat));
        Assert.assertTrue(onSite(ACME_SITE, () -> media.mayManage(chat)));

        // An expense receipt is no one's to manage as media, and no listing shows it.
        final MediaItem receipt = new MediaItem("receipt-x", "receipts/t/r.pdf", "r", null, "application/pdf", 1L,
                "receipts-t", 0, LocalDateTime.now(), "x", null, Boolean.TRUE, null);
        Assert.assertTrue(DAO.getInstance().saveMedia(receipt));
        Assert.assertFalse(media.mayManage(receipt));
        Assert.assertTrue(media.getAll().stream().noneMatch(item -> "receipt-x".equals(item.getId())));
        Assert.assertTrue(DAO.getInstance().deleteMedia("receipt-x"));
    }

    /**
     * The caller half of the write rule for an organization's own people: its Org Editors ({@code editor}, and
     * {@code webdev}, which implies it) manage its rows and upload on its own site; another organization's editor
     * manages none of them, and an org role uploads nowhere but on its org's site.
     */
    @Test
    public void anOrgsEditorsManageItsLibraryOnItsSiteAndAnotherOrgsEditorDoesNot() {
        final MediaItem acmes = DAO.getInstance().getMedia("fake-acme-doc", Cached.NO).orElseThrow();
        final Person.Id editor = TestCallers.grant(PrivilegeCommands.EDITOR, FakeData.ACME_ORG_ID);
        final Person.Id webDev = TestCallers.grant(PrivilegeCommands.WEBDEV, FakeData.ACME_ORG_ID);
        final Person.Id betaEditor = TestCallers.grant(PrivilegeCommands.EDITOR, FakeData.BETA_ORG_ID);
        for (final Person.Id acmeRole : List.of(editor, webDev)) {
            final MediaCommands as = mediaAs(acmeRole);
            Assert.assertTrue(onSite(ACME_SITE, () -> as.mayManage(acmes)), acmeRole.getValue());
            Assert.assertTrue(onSite(ACME_SITE, as::mayUploadHere), acmeRole.getValue());
            Assert.assertFalse(as.mayUploadHere(), "the shared site: an org role counts for nothing there");
            Assert.assertFalse(onSite(BETA_SITE, as::mayUploadHere), "nor on another org's site");
        }
        final MediaCommands beta = mediaAs(betaEditor);
        Assert.assertFalse(onSite(ACME_SITE, () -> beta.mayManage(acmes)), "another organization's editor");
        Assert.assertFalse(onSite(ACME_SITE, beta::mayUploadHere));
        Assert.assertTrue(onSite(BETA_SITE, beta::mayUploadHere), "...who uploads on their own org's site");
        Assert.assertFalse(onSite(ACME_SITE, () -> mediaAs(Person.Id.newInstance()).mayManage(acmes)), "nobody");
    }

    /** An org's stylesheet rows are its web devs' alone: an Org Editor picks a sheet, never renames or deletes one. */
    @Test
    public void anOrgsStylesheetRowIsItsWebDevsAndNotItsEditors() {
        final MediaItem sheet = new MediaItem("acme-sheet-x", "org/" + FakeData.ACME_ORG_ID + "/stylesheets/x.css",
                "Sheet", "Page stylesheet", "text/css", 1L, null, 0, LocalDateTime.now(), "x", null, null,
                FakeData.ACME_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveMedia(sheet));
        try {
            final MediaCommands editor = mediaAs(TestCallers.grant(PrivilegeCommands.EDITOR, FakeData.ACME_ORG_ID));
            final MediaCommands webDev = mediaAs(TestCallers.grant(PrivilegeCommands.WEBDEV, FakeData.ACME_ORG_ID));
            Assert.assertFalse(onSite(ACME_SITE, () -> editor.mayManage(sheet)), "an Org Editor");
            Assert.assertFalse(onSite(ACME_SITE, () -> editor.setHidden(sheet.getId(), true, "x")));
            Assert.assertFalse(onSite(ACME_SITE, () -> editor.delete(sheet.getId(), "x")));
            Assert.assertTrue(DAO.getInstance().getMedia(sheet.getId(), Cached.NO).isPresent(), "still there");
            Assert.assertTrue(onSite(ACME_SITE, () -> webDev.mayManage(sheet)), "an Org Web Dev");
        } finally {
            DAO.getInstance().deleteMedia(sheet.getId());
        }
    }

    private static MediaCommands mediaAs(final Person.Id who) {
        final MediaCommands as = new MediaCommands();
        as.setCallerSource(() -> TestCallers.person(who));
        return as;
    }

    /** Void, not void: {@link #onSite} runs a {@code CallableOp}, which must answer a value. */
    private Void refuseEveryAcmeWrite(final MediaItem acmes, final SiteContext elsewhere) {
        Assert.assertFalse(media.mayManage(acmes), elsewhere.toString());
        Assert.assertNull(media.getManageable("fake-acme-doc"), "the edit page: absent");
        Assert.assertFalse(media.setHidden("fake-acme-doc", true, "x"));
        Assert.assertFalse(media.update("fake-acme-doc", null, "Stolen", null, null, null, false, "x"));
        Assert.assertFalse(media.update("fake-acme-doc", "downloads/moved.pdf", "T", null, null, null,
                "x"));
        Assert.assertFalse(media.assignToSlot("fake-acme-doc", "homepage", "x"));
        Assert.assertFalse(media.delete("fake-acme-doc", "x"));
        return null;
    }

    private Void writeAcmesRowOnlyOnAcme(final MediaItem acmes) {
        Assert.assertNotNull(media.getManageable("fake-acme-doc"), "on Acme's host a site admin manages it");
        Assert.assertTrue(media.setHidden("fake-acme-doc", true, "x"));
        Assert.assertTrue(media.setHidden("fake-acme-doc", false, "x"));
        Assert.assertTrue(media.update("fake-acme-doc", null, acmes.getTitle(), acmes.getDescription(),
                acmes.getSlot(), acmes.getPosition(), false, "x"));
        // ...and the shared site's row is not writable from an org host, site admin or not.
        Assert.assertNull(media.getManageable("fake-doc-1"));
        Assert.assertFalse(media.setHidden("fake-doc-1", true, "x"));
        Assert.assertFalse(media.delete("fake-doc-1", "x"));
        return null;
    }

    /**
     * Audit 2026-11-11, F25: no library write puts a row into a trip album, a hotel gallery or a report's
     * receipts. Those slots are listed by their own features with no org filter, so a free-text slot on an
     * upload or an edit was a door into another organization's album. An unchanged slot is not a move.
     */
    @Test
    public void libraryWritesNeverLandInAnotherFeaturesSlot() throws Exception {
        final String album = "tripChat-" + FakeData.ACME_TRIP_ID;
        for (final String slot : List.of(album, "lodging-acc-1", "receipts-" + FakeData.ACME_TRIP_ID)) {
            Assert.assertNotNull(MediaCommands.slotRefusal(slot, null), slot);
            Assert.assertNotNull(MediaCommands.slotRefusal(" " + slot + " ", "home-docs"), "trimmed: " + slot);
            Assert.assertNull(MediaCommands.slotRefusal(slot, slot), "unchanged is not a move: " + slot);
        }
        Assert.assertNull(MediaCommands.slotRefusal("home-docs", null));
        Assert.assertNull(MediaCommands.slotRefusal(null, album), "clearing a slot is not entering one");

        final byte[] bytes = "bytes".getBytes(StandardCharsets.UTF_8);
        Assert.assertFalse(media.upload("downloads/into-album-" + System.nanoTime() + ".jpg",
                new ByteArrayInputStream(bytes), bytes.length, "image/jpeg", "T", null, album, 0, "x"));
        Assert.assertTrue(putKeys().isEmpty(), "refused before any bytes are stored");
        Assert.assertNull(media.confirmUpload("downloads/confirm-album-" + System.nanoTime() + ".jpg", "T", null,
                album, 0, "x", null));

        final MediaItem library = seed("downloads/lib-" + System.nanoTime() + ".jpg", null);
        Assert.assertFalse(media.update(library.getId(), null, "T", null, album, null, false, "x"));
        Assert.assertFalse(media.assignToSlot(library.getId(), album, "x"));
        Assert.assertEquals(DAO.getInstance().getMedia(library.getId(), Cached.NO).orElseThrow().getSlot(),
                "homepage", "still where it was");
        Assert.assertTrue(DAO.getInstance().getMediaInSlot(album, Cached.NO).stream()
                .noneMatch(item -> item.getId().equals(library.getId())));
        drop(library);

        // An album photo keeps its slot through an ordinary edit.
        final MediaItem photo = new MediaItem("tenancy-" + UUID.randomUUID(), "chat/t/p-" + System.nanoTime()
                + ".jpg", "p", null, "image/jpeg", 1L, album, 0, LocalDateTime.now(), "x", null, null,
                FakeData.ACME_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveMedia(photo));
        Assert.assertTrue(media.update(photo.getId(), null, "Retitled", null, album, null, false, "x"));
        drop(photo);
    }

    /**
     * F10: the administrator's slot listing is this SITE's items, hidden ones included; and a trip album is
     * managed by whoever manages THAT album, not by a media editor of some other organization.
     */
    @Test
    public void anAdminsSlotListingIsSiteScopedAndAnAlbumHasItsOwnManagers() throws Exception {
        final String slot = "tenancy-docs-" + System.nanoTime();
        final MediaItem shared = new MediaItem("tenancy-" + UUID.randomUUID(), "downloads/s-" + System.nanoTime()
                + ".pdf", "S", null, "application/pdf", 1L, slot, 0, LocalDateTime.now(), "x", null, Boolean.TRUE,
                null);
        final MediaItem acmes = new MediaItem("tenancy-" + UUID.randomUUID(), ACME_PREFIX + "a-" + System.nanoTime()
                + ".pdf", "A", null, "application/pdf", 1L, slot, 1, LocalDateTime.now(), "x", null, Boolean.TRUE,
                FakeData.ACME_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveMedia(shared));
        Assert.assertTrue(DAO.getInstance().saveMedia(acmes));

        Assert.assertEquals(media.getInSlot(slot).size(), 2, "the raw slot read knows no tenant");
        Assert.assertEquals(media.getDiscoverableInSlot(slot), List.of(shared), "shared site: site-level only");
        Assert.assertEquals(onSite(ACME_SITE, () -> media.getDiscoverableInSlot(slot)), List.of(acmes));
        Assert.assertTrue(onSite(BETA_SITE, () -> media.getDiscoverableInSlot(slot)).isEmpty());
        Assert.assertTrue(media.getVisibleInSlot(slot, 0).isEmpty(), "hidden stays off the public listing");
        drop(shared);
        drop(acmes);

        // A trip of its own rather than the seeded Acme one: other suites delete that from the shared store.
        final Trip acmeTrip = Trip.builder().id(UUID.randomUUID().toString()).title("Album").build();
        acmeTrip.setOrgId(FakeData.ACME_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveTrip(acmeTrip));
        final PrivilegeCommands priv = new PrivilegeCommands();
        final Person.Id acmeEditor = Person.Id.newInstance();
        final Person.Id betaEditor = Person.Id.newInstance();
        final Person.Id tripManager = Person.Id.newInstance();
        Assert.assertTrue(priv.savePrivilege(priv.getOrCreate(PrivilegeCommands.EDITOR, FakeData.ACME_ORG_ID,
                "m").withNewPerson(acmeEditor), null));
        Assert.assertTrue(priv.savePrivilege(priv.getOrCreate(PrivilegeCommands.EDITOR, FakeData.BETA_ORG_ID,
                "m").withNewPerson(betaEditor), null));
        final Person.Id acmeWebDev = TestCallers.grant(PrivilegeCommands.WEBDEV, FakeData.ACME_ORG_ID);
        Assert.assertTrue(priv.savePrivilege(priv.getOrCreate(PrivilegeCommands.TRIP_MGR, acmeTrip.getId(), "m")
                .withNewPerson(tripManager), null));
        Assert.assertTrue(MediaCommands.managesAlbum(TestCallers.siteAdmin(), acmeTrip));
        Assert.assertTrue(MediaCommands.managesAlbum(TestCallers.person(acmeEditor), acmeTrip));
        Assert.assertTrue(MediaCommands.managesAlbum(TestCallers.person(acmeWebDev), acmeTrip),
                "a web dev is an Org Editor too");
        Assert.assertTrue(MediaCommands.managesAlbum(TestCallers.person(tripManager), acmeTrip));
        Assert.assertFalse(MediaCommands.managesAlbum(TestCallers.person(betaEditor), acmeTrip),
                "another organization's editor is nobody on this trip's album");
        Assert.assertFalse(MediaCommands.managesAlbum(TestCallers.person(Person.Id.newInstance()), acmeTrip));
        Assert.assertFalse(MediaCommands.managesAlbum(null, acmeTrip));
        Assert.assertFalse(MediaCommands.managesAlbum(TestCallers.siteAdmin(), null));
    }

    @Test
    public void aRenameStaysInTheOwnersNamespaceAndNeverLandsOnAnotherRow() throws Exception {
        final MediaItem legacy = seed("downloads/legacy-" + System.nanoTime() + ".pdf", FakeData.ACME_ORG_ID);
        final MediaItem other = seed(ACME_PREFIX + "downloads/other-" + System.nanoTime() + ".pdf",
                FakeData.ACME_ORG_ID);
        final MediaItem shared = seed("downloads/shared-" + System.nanoTime() + ".pdf", null);
        try {
            final String wanted = "downloads/renamed-" + System.nanoTime() + ".pdf";
            Assert.assertTrue(onSite(ACME_SITE, () -> media.update(legacy.getId(), wanted, "T", null, null, null,
                    "x")));
            Assert.assertEquals(media.get(legacy.getId()).getS3Key(), ACME_PREFIX + wanted,
                    "a bare legacy key moves INTO the org's namespace on rename, whatever was typed");
            Assert.assertFalse(onSite(ACME_SITE, () -> media.update(legacy.getId(), other.getS3Key(), "T", null,
                    null, null, "x")), "never onto another row's key");
            Assert.assertFalse(onSite(ACME_SITE, () -> media.update(legacy.getId(), "downloads/other-"
                    + other.getS3Key().substring(other.getS3Key().lastIndexOf('-') + 1), "T", null, null, null,
                    "x")), "...even typed bare, since it namespaces to the same key");
            Assert.assertEquals(media.get(legacy.getId()).getS3Key(), ACME_PREFIX + wanted);
            Assert.assertTrue(onSite(ACME_SITE, () -> media.update(legacy.getId(), ACME_PREFIX + wanted, "T2",
                    null, null, null, "x")), "the same key is a metadata edit, not a rename");

            // The shared site's rows: reserved prefixes and every org namespace are off limits.
            Assert.assertFalse(media.update(shared.getId(), "profilePics/p.jpg", "T", null, null, null, "x"));
            Assert.assertFalse(media.update(shared.getId(), ACME_PREFIX + "taken.pdf", "T", null, null, null,
                    "x"), "a shared row cannot be moved into a tenant's namespace");
            final String siteDocKey = DAO.getInstance().getMedia("fake-doc-1", Cached.NO).orElseThrow().getS3Key();
            Assert.assertFalse(media.update(shared.getId(), siteDocKey, "T", null, null, null, "x"),
                    "nor onto a bare key another row holds");
            Assert.assertEquals(media.get(shared.getId()).getS3Key(), shared.getS3Key());
            Assert.assertNull(media.renameRefusal(shared, "downloads/free-" + System.nanoTime() + ".pdf"));
        } finally {
            drop(legacy);
            drop(other);
            drop(shared);
        }
    }

    /** The API's two-step upload signs and records the namespaced key on an org host. */
    @Test
    public void presignAndConfirmUseTheNamespacedKey() throws Exception {
        final PresignedPutObjectRequest signed = Mockito.mock(PresignedPutObjectRequest.class);
        Mockito.when(signed.url()).thenAnswer(call -> URI.create("https://bucket.s3/x?sig").toURL());
        Mockito.when(presigner.presignPutObject(ArgumentMatchers.any(PutObjectPresignRequest.class)))
                .thenReturn(signed);

        Assert.assertNotNull(onSite(ACME_SITE, () -> media.presignUpload("downloads/a.pdf", "application/pdf",
                9L)));
        final ArgumentCaptor<PutObjectPresignRequest> captor =
                ArgumentCaptor.forClass(PutObjectPresignRequest.class);
        Mockito.verify(presigner).presignPutObject(captor.capture());
        Assert.assertEquals(captor.getValue().putObjectRequest().key(), ACME_PREFIX + "downloads/a.pdf",
                "the signature pins the namespaced key");
        Assert.assertNull(media.presignUpload(ACME_PREFIX + "a.pdf", "application/pdf", 9L),
                "the shared host signs nothing under org/");
        Assert.assertNull(onSite(BETA_SITE, () -> media.presignUpload(ACME_PREFIX + "a.pdf", "application/pdf",
                9L)));

        final String name = "downloads/confirm-" + System.nanoTime() + ".pdf";
        final MediaItem saved = onSite(ACME_SITE, () -> media.confirmUpload(name, "T", null, "home-docs", 0,
                "admin@example.com", null));
        Assert.assertNotNull(saved);
        Assert.assertEquals(saved.getS3Key(), ACME_PREFIX + name);
        Assert.assertEquals(saved.getOrgId(), FakeData.ACME_ORG_ID);
        Assert.assertNull(media.confirmUpload(ACME_PREFIX + name, "T", null, null, 0, "a", null),
                "the shared host cannot record a row in a tenant's namespace");
        Assert.assertNull(onSite(ACME_SITE, () -> media.confirmUpload(BETA_PREFIX + "b.pdf", "T", null, null, 0,
                "a", null)));
        Assert.assertTrue(onSite(ACME_SITE, () -> media.delete(saved.getId(), "x")));
    }
}
