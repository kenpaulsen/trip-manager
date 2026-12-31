package org.paulsens.trip.action;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.media.PhotoFixtures;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * An organization's own photos: that an upload is stored whole under the owner's folder and listed, every refusal
 * (who, how big, what kind), that only the site's owner's photos are listed or picked, and that a pick hands back
 * the photo's own address without copying anything. The library underneath is the real one, with its store in
 * memory and its row writes kept in this test's list; one test runs the whole real path on an organization's site
 * with no page behind it, as the upload servlet does.
 */
public class OrgPhotosTest {

    private static final String ORG = "5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1";
    private static final String OTHER_ORG = "9a7d3c1b-2e4f-4b6a-8c0d-1e2f3a4b5c6d";
    private static final String ORIGIN = "http://localhost:8080";

    private final Map<String, Object> params = new HashMap<>();
    private final List<MediaItem> rows = new ArrayList<>();
    private Person.Id personId;
    private PrivilegeCommands priv;
    private Caller caller;
    private String siteOrg;
    private boolean recordResult;
    private AlbumPhotoSource albums;
    private AlbumLibrary library;
    private OrgPhotos photos;

    @BeforeMethod
    public void setUp() {
        params.clear();
        rows.clear();
        personId = Person.Id.newInstance();
        priv = Mockito.mock(PrivilegeCommands.class);
        caller = new Caller(personId, true, new AuditActor("admin@example.com", personId.getValue()), priv);
        siteOrg = ORG;
        recordResult = true;
        final MediaCommands media = SeamedAlbumLibrary.mediaWithoutABucket();
        albums = Mockito.mock(AlbumPhotoSource.class);
        library = new SeamedAlbumLibrary(() -> caller, () -> siteOrg,
                item -> recordResult && rows.add(item), params::put, ORIGIN);
        library.wireForTest(media, albums);
        photos = new OrgPhotos() {
            @Override
            protected Caller caller() {
                return caller;
            }

            @Override
            protected List<MediaItem> slotRows() {
                return rows.stream().filter(row -> SLOT.equals(row.getSlot())).toList();
            }

            @Override
            protected Optional<MediaItem> itemOf(final String mediaId) {
                return rows.stream().filter(row -> row.getId().equals(mediaId)).findFirst();
            }

            @Override
            protected void publish(final String name, final Object value) {
                params.put(name, value);
            }
        };
        photos.wireForTest(library);
    }

    private Caller plain() {
        return new Caller(personId, false, new AuditActor("someone@example.com", personId.getValue()), priv);
    }

    private static Caller anonymous() {
        return new Caller(null, false, AuditActor.from(null), Mockito.mock(PrivilegeCommands.class));
    }

    private MediaItem row(final String id, final String orgId, final String slot, final String contentType,
            final boolean hidden, final int day) {
        final String key = MediaCommands.keyForOwner(orgId, AlbumLibrary.ORG_PHOTOS_FOLDER + day + ".jpg");
        final MediaItem item = new MediaItem(id, key, "Photo " + id, OrgPhotos.DESCRIPTION, contentType, 10L, slot, 0,
                LocalDateTime.of(2026, 11, day, 9, 0), "someone@example.com", null, hidden ? Boolean.TRUE : null,
                orgId);
        rows.add(item);
        return item;
    }

    private List<String> listedOn(final String orgId) {
        siteOrg = orgId;
        return photos.photosFor(caller).stream().map(OrgPhotos.Photo::id).toList();
    }

    // --- an upload ---

    @Test
    public void anUploadIsStoredWholeUnderTheOwnersFolderAndListedNewestFirst() throws Exception {
        final OrgPhotos.Upload first = photos.upload(caller, PhotoFixtures.jpeg(3600, 2400),
                "C:\\Pictures\\Opening_Mass (1).JPG", ORIGIN);
        Assert.assertNull(first.refusal(), first.message());
        final MediaItem item = first.item();
        Assert.assertTrue(item.getS3Key().matches("org/" + ORG + "/org-photos/[0-9]+-[a-z0-9]{8}\\.jpg"),
                item.getS3Key());
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey(item.getS3Key()), "Served like a copy, with or without a bucket");
        Assert.assertEquals(item.getOrgId(), ORG, "The site's organization, which the gate checked");
        Assert.assertEquals(item.getSlot(), OrgPhotos.SLOT);
        Assert.assertEquals(item.getContentType(), "image/jpeg");
        Assert.assertEquals(item.getTitle(), "Opening_Mass 1", "The file's own name, without folder or extension");
        Assert.assertEquals(item.getDescription(), OrgPhotos.DESCRIPTION);
        Assert.assertEquals(item.getUploadedBy(), "admin@example.com");
        Assert.assertFalse(item.getHidden());
        Assert.assertEquals(first.url(), ORIGIN + AlbumLibrary.LOCAL_PATH + item.getS3Key(),
                "A full web address, which is all a picture field takes");

        final BufferedImage stored = ImageIO.read(
                new ByteArrayInputStream(library.localGet(item.getS3Key()).orElseThrow()));
        Assert.assertEquals(stored.getWidth(), AlbumLibrary.MAX_WIDTH, "Scaled down, never cut");
        Assert.assertEquals(stored.getHeight(), AlbumLibrary.MAX_WIDTH * 2 / 3);

        final OrgPhotos.Upload second = photos.upload(caller, PhotoFixtures.png(600, 900, true), null, ORIGIN);
        Assert.assertEquals(second.item().getTitle(), OrgPhotos.DEFAULT_TITLE);
        Assert.assertNotEquals(second.item().getS3Key(), item.getS3Key());
        Assert.assertTrue(photos.upload(caller, PhotoFixtures.gif(40, 30), "a.gif", ORIGIN).refusal() == null,
                "A GIF is a picture too");

        final List<OrgPhotos.Photo> listed = photos.photosFor(caller);
        Assert.assertEquals(listed.size(), 3);
        Assert.assertEquals(listed.get(2).id(), item.getId(), "Newest first");
        Assert.assertEquals(listed.get(2).label(), "Opening_Mass 1");
        Assert.assertEquals(listed.get(2).url(), AlbumLibrary.LOCAL_PATH + item.getS3Key());
        Mockito.verifyNoInteractions(albums);
    }

    @Test
    public void onASharedSiteAnUploadIsSiteLevel() {
        siteOrg = null;
        final MediaItem item = photos.upload(caller, PhotoFixtures.jpeg(300, 200), "hill.jpg", ORIGIN).item();
        Assert.assertTrue(item.getS3Key().matches("org-photos/[0-9]+-[a-z0-9]{8}\\.jpg"), item.getS3Key());
        Assert.assertNull(item.getOrgId());
        Assert.assertEquals(listedOn(null), List.of(item.getId()));
        Assert.assertTrue(listedOn(ORG).isEmpty(), "An organization's site does not list the shared site's photos");
    }

    // --- who, and every other refusal ---

    @Test
    public void onlySomebodyWhoMayAddToThisSitesLibraryMayUploadListOrPick() {
        final MediaItem own = row("own", ORG, OrgPhotos.SLOT, "image/jpeg", false, 3);
        final byte[] picture = PhotoFixtures.jpeg(300, 200);

        // A fresh Caller after every stub: a Caller memoizes its answers for the request it stands for.
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, ORG, personId)).thenReturn(true);
        caller = plain();
        Assert.assertTrue(TenancyFixtures.onSite(TenancyFixtures.siteOf(ORG), () -> photos.isOffered()),
                "An Org Editor, on their organization's own site");
        Assert.assertNull(TenancyFixtures.onSite(TenancyFixtures.siteOf(ORG),
                () -> photos.upload(caller, picture, "a.jpg", ORIGIN)).refusal());
        Assert.assertEquals(rows.size(), 2);

        final List<Caller> refused = new ArrayList<>();
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, ORG, personId)).thenReturn(false);
        refused.add(plain());                       // a member of the organization with no role in it
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, OTHER_ORG, personId)).thenReturn(true);
        refused.add(plain());                       // another organization's editor
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, OTHER_ORG, personId)).thenReturn(false);
        Mockito.when(priv.check(PrivilegeCommands.TRIP_MGR, "t1", personId)).thenReturn(true);
        refused.add(plain());                       // a trip's manager, who may edit a section but not the library
        refused.add(anonymous());
        refused.add(null);
        for (final Caller nobody : refused) {
            caller = nobody;
            final OrgPhotos.Upload upload = TenancyFixtures.onSite(TenancyFixtures.siteOf(ORG),
                    () -> photos.upload(nobody, picture, "a.jpg", ORIGIN));
            Assert.assertEquals(upload.refusal(), OrgPhotos.Refusal.NOT_ALLOWED);
            Assert.assertEquals(upload.message(), "Not allowed: you may not add to this site's media library.");
            Assert.assertNull(upload.item());
            Assert.assertTrue(TenancyFixtures.onSite(TenancyFixtures.siteOf(ORG), () -> photos.photosFor(nobody))
                    .isEmpty(), "Nothing is listed to somebody the gate refuses");
            Assert.assertTrue(TenancyFixtures.onSite(TenancyFixtures.siteOf(ORG),
                    () -> photos.offered(nobody, own.getId())).isEmpty(), "And nothing can be picked");
            Assert.assertFalse(TenancyFixtures.onSite(TenancyFixtures.siteOf(ORG), () -> photos.isOffered()));
        }
        Assert.assertEquals(rows.size(), 2, "No refusal stored anything");

        // An organization's admin holds no library by being one: it takes Org Editor, like any member.
        final Person admin = TenancyFixtures.savedPerson("PhotosAdmin");
        final Organization adminOrg = TenancyFixtures.orgWithAdmin(admin);
        // The site is the seam's: it must be the admin's own organization's for the refusal to be about the admin.
        siteOrg = adminOrg.getId().getValue();
        caller = TenancyFixtures.callerFor(admin);
        Assert.assertFalse(TenancyFixtures.onSite(TenancyFixtures.siteOf(siteOrg), () -> photos.isOffered()),
                "An admin of this site's organization, with no grant");
        TenancyFixtures.grant(adminOrg, admin, PrivilegeCommands.EDITOR);
        caller = TenancyFixtures.callerFor(admin);
        Assert.assertTrue(TenancyFixtures.onSite(TenancyFixtures.siteOf(siteOrg), () -> photos.isOffered()),
                "Org Editor is what opens it");
    }

    @Test
    public void aFileThatIsTooLargeOrNotAPictureIsRefusedAndNothingIsStored() {
        final OrgPhotos.Upload large = photos.upload(caller, new byte[(int) OrgPhotos.MAX_UPLOAD_BYTES + 1],
                "big.jpg", ORIGIN);
        Assert.assertEquals(large.refusal(), OrgPhotos.Refusal.TOO_LARGE);
        Assert.assertEquals(large.message(), "Too large: photos can be at most 16 MB.");

        final OrgPhotos.Upload pdf = photos.upload(caller, "%PDF-1.7 not a picture".getBytes(StandardCharsets.UTF_8),
                "guide.jpg", ORIGIN);
        Assert.assertEquals(pdf.refusal(), OrgPhotos.Refusal.NOT_A_PICTURE,
                "What the bytes are decides, never the name");
        Assert.assertEquals(pdf.message(), "That file is not a supported image. Use JPG, PNG, GIF, or HEIC.");

        Assert.assertEquals(photos.upload(caller, new byte[0], "a.jpg", ORIGIN).refusal(),
                OrgPhotos.Refusal.NOT_A_PICTURE);
        Assert.assertEquals(photos.upload(caller, null, "a.jpg", ORIGIN).refusal(), OrgPhotos.Refusal.NOT_A_PICTURE);

        // A JPEG by its first bytes that no decoder can read.
        final byte[] broken = PhotoFixtures.jpeg(300, 200);
        Arrays.fill(broken, 4, broken.length, (byte) 0);
        final OrgPhotos.Upload unreadable = photos.upload(caller, broken, "broken.jpg", ORIGIN);
        Assert.assertEquals(unreadable.refusal(), OrgPhotos.Refusal.REJECTED);
        Assert.assertTrue(unreadable.message().startsWith("Photo rejected: "), unreadable.message());

        recordResult = false;
        final OrgPhotos.Upload unlisted = photos.upload(caller, PhotoFixtures.jpeg(300, 200), "a.jpg", ORIGIN);
        Assert.assertEquals(unlisted.refusal(), OrgPhotos.Refusal.NOT_STORED);
        Assert.assertTrue(rows.isEmpty());
    }

    // --- which photos ---

    @Test
    public void onlyTheSitesOwnersVisiblePicturesAreListedOrPicked() {
        row("own", ORG, OrgPhotos.SLOT, "image/jpeg", false, 3);
        row("newer", ORG, OrgPhotos.SLOT, "image/jpeg", false, 9);
        row("theirs", OTHER_ORG, OrgPhotos.SLOT, "image/jpeg", false, 4);
        row("site", null, OrgPhotos.SLOT, "image/jpeg", false, 5);
        row("hidden", ORG, OrgPhotos.SLOT, "image/jpeg", true, 6);
        row("document", ORG, OrgPhotos.SLOT, "application/pdf", false, 7);
        row("elsewhere", ORG, null, "image/jpeg", false, 8);
        row("album", ORG, "tripChat-t1", "image/jpeg", false, 10);

        Assert.assertEquals(listedOn(ORG), List.of("newer", "own"));
        Assert.assertEquals(listedOn(OTHER_ORG), List.of("theirs"));
        Assert.assertEquals(listedOn(null), List.of("site"));

        siteOrg = ORG;
        Assert.assertTrue(photos.offered(caller, "own").isPresent());
        for (final String id : List.of("theirs", "site", "hidden", "document", "elsewhere", "album", "nobody", " ")) {
            Assert.assertTrue(photos.offered(caller, id).isEmpty(), "Not offered on this site: " + id);
        }
        Assert.assertTrue(photos.offered(caller, null).isEmpty());
        siteOrg = OTHER_ORG;
        Assert.assertTrue(photos.offered(caller, "own").isEmpty(),
                "The same id from another organization's site is nothing: the site decides the owner");
    }

    @Test
    public void theListIsCappedAtTheNewest() {
        for (int i = 0; i < OrgPhotos.MAX_LISTED + 5; i++) {
            rows.add(new MediaItem("p" + i, "org/" + ORG + "/org-photos/" + i + ".jpg", "P", null, "image/jpeg", 1L,
                    OrgPhotos.SLOT, 0, LocalDateTime.of(2026, 1, 1, 0, 0).plusMinutes(i), "x", null, null, ORG));
        }
        final List<OrgPhotos.Photo> listed = photos.photosFor(caller);
        Assert.assertEquals(listed.size(), OrgPhotos.MAX_LISTED);
        Assert.assertEquals(listed.getFirst().id(), "p" + (OrgPhotos.MAX_LISTED + 4));
    }

    // --- a pick ---

    @Test
    public void aPickHandsBackThePhotosOwnAddressAndCopiesNothing() {
        final MediaItem own = row("own", ORG, OrgPhotos.SLOT, "image/jpeg", false, 3);
        row("theirs", OTHER_ORG, OrgPhotos.SLOT, "image/jpeg", false, 4);

        photos.pick("own");
        Assert.assertEquals(params.get("albumPicked"), true);
        Assert.assertEquals(params.get("albumUrl"), ORIGIN + AlbumLibrary.LOCAL_PATH + own.getS3Key());
        Assert.assertEquals(rows.size(), 2, "The photo is the library's own already: no second row");
        Mockito.verifyNoInteractions(albums);

        params.clear();
        photos.pick("theirs");
        Assert.assertEquals(params.get("albumPicked"), false);
        Assert.assertNull(params.get("albumUrl"), "Another organization's photo has no address to hand back here");
        params.clear();
        photos.pick(null);
        Assert.assertEquals(params.get("albumPicked"), false);

        Assert.assertEquals(photos.getPhotos().size(), 1, "Off a page nothing is remembered, and the list is read");
        photos.sayUploaded();
    }

    @Test
    public void aTitleComesFromTheFilesNameAsPlainWords() {
        Assert.assertEquals(OrgPhotos.titleOf("sr-elena.jpg"), "sr-elena");
        Assert.assertEquals(OrgPhotos.titleOf("/Users/me/Desktop/Group photo.HEIC"), "Group photo");
        Assert.assertEquals(OrgPhotos.titleOf("<b>x<b>&\".png"), "b x b");
        Assert.assertEquals(OrgPhotos.titleOf("Ivan Kova\u010d.jpg"), "Ivan Kova\u010d", "A name keeps its letters");
        Assert.assertEquals(OrgPhotos.titleOf(".jpg"), "jpg");
        Assert.assertEquals(OrgPhotos.titleOf("???.jpg"), OrgPhotos.DEFAULT_TITLE);
        Assert.assertEquals(OrgPhotos.titleOf(""), OrgPhotos.DEFAULT_TITLE);
        Assert.assertEquals(OrgPhotos.titleOf(null), OrgPhotos.DEFAULT_TITLE);
        Assert.assertEquals(OrgPhotos.titleOf("x".repeat(200) + ".jpg").length(), OrgPhotos.MAX_TITLE);
    }

    /**
     * The whole real path as the upload servlet drives it: no page (so no FacesContext), only the site the request
     * came in on, the real privilege store, the real library and the real media rows. The photo is filed under the
     * organization of the SITE, an Org Editor's role counts on that organization's own site alone, and another
     * organization's editor neither adds to nor reads this one's photos.
     */
    @Test
    public void offAPageTheRealPathFilesAPhotoUnderTheSitesOrganization() {
        final String here = UUID.randomUUID().toString();
        final String elsewhere = UUID.randomUUID().toString();
        final Caller editorHere = TestCallers.person(TestCallers.grant(PrivilegeCommands.EDITOR, here));
        final Caller editorElsewhere = TestCallers.person(TestCallers.grant(PrivilegeCommands.EDITOR, elsewhere));
        final AlbumLibrary realLibrary = new AlbumLibrary();
        realLibrary.wireForTest(new MediaCommands(), new AlbumPhotoSource());
        final OrgPhotos real = new OrgPhotos();
        real.wireForTest(realLibrary);
        final byte[] picture = PhotoFixtures.png(600, 400, false);

        final OrgPhotos.Upload stored = TenancyFixtures.onSite(TenancyFixtures.siteOf(here),
                () -> real.upload(editorHere, picture, "hill.png", ORIGIN));
        Assert.assertNull(stored.refusal(), stored.message());
        final MediaItem item = stored.item();
        try {
            Assert.assertEquals(item.getOrgId(), here, "The site's organization owns it");
            Assert.assertTrue(item.getS3Key().startsWith("org/" + here + "/org-photos/"), item.getS3Key());
            Assert.assertEquals(item.getSlot(), OrgPhotos.SLOT);
            Assert.assertEquals(stored.url(), ORIGIN + AlbumLibrary.LOCAL_PATH + item.getS3Key());
            Assert.assertTrue(realLibrary.localGet(item.getS3Key()).isPresent(), "The bytes are stored");

            // Not in the pick lists that ask nobody's leave: a trip page's background menu (a File
            // section's picker has its own test, FileTypeOrgPhotosTest).
            Assert.assertTrue(new MediaCommands().libraryItems(here, "image/").stream()
                    .noneMatch(row -> item.getId().equals(row.getId())), "Not among the library's images");
            // On its own site, to its own editor: listed and pickable.
            Assert.assertTrue(listedOn(real, here, editorHere).contains(item.getId()));
            Assert.assertTrue(offeredOn(real, here, editorHere, item.getId()));
            // Another organization's editor on this site holds no role here.
            Assert.assertEquals(uploadOn(real, here, editorElsewhere, picture), OrgPhotos.Refusal.NOT_ALLOWED);
            Assert.assertTrue(listedOn(real, here, editorElsewhere).isEmpty());
            Assert.assertFalse(offeredOn(real, here, editorElsewhere, item.getId()));
            // This organization's editor on another organization's site holds no role there.
            Assert.assertEquals(uploadOn(real, elsewhere, editorHere, picture), OrgPhotos.Refusal.NOT_ALLOWED);
            Assert.assertTrue(listedOn(real, elsewhere, editorHere).isEmpty());
            // On the other organization's site its own editor never meets this photo, even by its id.
            Assert.assertFalse(listedOn(real, elsewhere, editorElsewhere).contains(item.getId()));
            Assert.assertFalse(offeredOn(real, elsewhere, editorElsewhere, item.getId()));
            // A shared site (no site bound) is nobody's own: an organization's editor is refused there too.
            Assert.assertEquals(real.upload(editorHere, picture, "hill.png", ORIGIN).refusal(),
                    OrgPhotos.Refusal.NOT_ALLOWED);
            Assert.assertTrue(real.photosFor(editorHere).isEmpty());
            Assert.assertTrue(real.offered(editorHere, item.getId()).isEmpty());
        } finally {
            DAO.getInstance().deleteMedia(item.getId());
        }
    }

    private static List<String> listedOn(final OrgPhotos real, final String orgId, final Caller who) {
        return TenancyFixtures.onSite(TenancyFixtures.siteOf(orgId), () -> real.photosFor(who)).stream()
                .map(OrgPhotos.Photo::id)
                .toList();
    }

    private static boolean offeredOn(final OrgPhotos real, final String orgId, final Caller who, final String id) {
        return TenancyFixtures.onSite(TenancyFixtures.siteOf(orgId), () -> real.offered(who, id)).isPresent();
    }

    private static OrgPhotos.Refusal uploadOn(final OrgPhotos real, final String orgId, final Caller who,
            final byte[] picture) {
        return TenancyFixtures.onSite(TenancyFixtures.siteOf(orgId),
                () -> real.upload(who, picture, "hill.png", ORIGIN)).refusal();
    }

    @Test
    public void theSlotIsKnownByItsName() {
        Assert.assertTrue(OrgPhotos.isSlot(OrgPhotos.SLOT));
        Assert.assertFalse(OrgPhotos.isSlot("org-photos-2"));
        Assert.assertFalse(OrgPhotos.isSlot("home-docs"));
        Assert.assertFalse(OrgPhotos.isSlot(""));
        Assert.assertFalse(OrgPhotos.isSlot(null));
    }

    @Test
    public void theRealSeamsReadTheLibrary() {
        final OrgPhotos real = new OrgPhotos();
        real.wireForTest(library);
        Assert.assertTrue(real.photosFor(caller).stream().noneMatch(photo -> photo.id() == null));
        Assert.assertTrue(real.offered(caller, "no-such-photo").isEmpty());
    }

    // --- the endpoint's question, a library that cannot be read, and no page ---

    /** What the upload endpoint asks before it reads the file is the gate's own answer. */
    @Test
    public void whoMayUploadIsWhoMayAddToThisSitesLibrary() {
        Assert.assertTrue(photos.mayUpload(caller), "Somebody the gate admits");
        Assert.assertFalse(photos.mayUpload(plain()), "Somebody with no role here");
        Assert.assertFalse(photos.mayUpload(anonymous()), "Nobody");
    }

    /** When the library cannot be read, no photo is listed and a pick answers nothing: nothing is thrown. */
    @Test
    public void aLibraryThatCannotBeReadListsNothingAndAnswersNoPick() {
        final OrgPhotos real = new OrgPhotos() {
            @Override
            protected Caller caller() {
                return caller;
            }

            @Override
            protected void publish(final String name, final Object value) {
                params.put(name, value);
            }
        };
        real.wireForTest(library);
        final DAO dao = Mockito.mock(DAO.class);
        Mockito.when(dao.getMediaInSlot(OrgPhotos.SLOT, Cached.YES)).thenThrow(new IllegalStateException("down"));
        Mockito.when(dao.getMedia("p1", Cached.YES)).thenThrow(new IllegalStateException("down"));
        try (MockedStatic<DAO> daoStatic = Mockito.mockStatic(DAO.class)) {
            daoStatic.when(DAO::getInstance).thenReturn(dao);
            Assert.assertTrue(real.photosFor(caller).isEmpty(), "Nothing is listed");
            Assert.assertTrue(real.offered(caller, "p1").isEmpty(), "Nothing is offered by its id");
            real.pick("p1");
            Mockito.verify(dao).getMediaInSlot(OrgPhotos.SLOT, Cached.YES);
            Mockito.verify(dao, Mockito.times(2)).getMedia("p1", Cached.YES);
        }
        Assert.assertEquals(params.get("albumPicked"), false);
        Assert.assertFalse(params.containsKey("albumUrl"), "No address is handed back");
    }

    /** With no page and nobody behind the request, nothing is offered or listed and a pick answers nothing. */
    @Test
    public void withNobodyBehindTheRequestNothingIsOfferedListedOrPicked() {
        final OrgPhotos real = new OrgPhotos();
        real.wireForTest(library);
        Assert.assertFalse(real.isOffered());
        Assert.assertTrue(real.getPhotos().isEmpty());
        real.pick("any-photo");
        real.sayUploaded();
        Assert.assertTrue(rows.isEmpty() && params.isEmpty(), "Nothing is stored or reported");
    }
}
