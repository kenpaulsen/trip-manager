package org.paulsens.trip.action;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.imageio.ImageIO;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.media.PhotoFixtures;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * Album photos copied into the media library: who may, that a copy is the whole photo re-encoded under the owner's
 * own folder, what the library row says, every refusal, and the two ways a page asks (several for the library
 * page, one for a field that takes an image by URL). The album rules themselves are {@code AlbumPhotoSourceTest}'s:
 * here the source is a mock that offers exactly what a test says.
 */
public class AlbumLibraryTest {

    private static final String ORG = "5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1";
    private static final String OTHER_ORG = "9a7d3c1b-2e4f-4b6a-8c0d-1e2f3a4b5c6d";

    private final Map<String, Object> params = new HashMap<>();
    private final List<MediaItem> rows = new ArrayList<>();
    private Person.Id personId;
    private PrivilegeCommands priv;
    private Caller caller;
    private String siteOrg;
    private boolean recordResult;
    private MediaCommands media;
    private AlbumPhotoSource albums;
    private AlbumLibrary library;

    @BeforeMethod
    public void setUp() {
        params.clear();
        rows.clear();
        personId = Person.Id.newInstance();
        priv = Mockito.mock(PrivilegeCommands.class);
        caller = new Caller(personId, true, new AuditActor("admin@example.com", personId.getValue()), priv);
        siteOrg = ORG;
        recordResult = true;
        media = SeamedAlbumLibrary.mediaWithoutABucket();
        albums = Mockito.mock(AlbumPhotoSource.class);
        // A row is kept even when the write is then said to have failed: what a test reads is what was tried.
        library = new SeamedAlbumLibrary(() -> caller, () -> siteOrg,
                item -> rows.add(item) && recordResult, params::put, "http://localhost:8080");
        library.wireForTest(media, albums);
    }

    /** The tail every stored picture goes through asks the gate itself, whoever calls it. */
    @Test
    public void storingAPictureAsksTheGateItselfAndARefusedCallerStoresNothing() {
        final Caller refused = new Caller(personId, false, new AuditActor("someone@example.com", personId.getValue()),
                priv);
        final AlbumLibrary.Copied copied = library.storeImage(refused, PhotoFixtures.png(40, 30, false),
                new AlbumLibrary.Shelf(AlbumLibrary.ORG_PHOTOS_FOLDER, OrgPhotos.SLOT, "Hill", "A hill", "Stored "));
        Assert.assertNull(copied.item());
        Assert.assertNotNull(copied.refusal());
        Assert.assertFalse(copied.rejected(), "Refused for who asks, not for what the picture is");
        Assert.assertTrue(rows.isEmpty(), "No row");
    }

    private MediaItem offer(final String mediaId, final String title, final byte[] bytes) {
        final MediaItem photo = new MediaItem(mediaId, "chat/t/" + mediaId + ".jpg", title, "Uploaded by Trinity",
                "image/jpeg", 1L, "tripChat-t", 0, null, "someone");
        Mockito.when(albums.offered(caller, AlbumPhotoSource.SCOPE_SITE, mediaId)).thenReturn(Optional.of(photo));
        Mockito.when(albums.bytesOf(photo)).thenReturn(Optional.ofNullable(bytes));
        return photo;
    }

    private BufferedImage stored(final MediaItem item) throws Exception {
        return ImageIO.read(new ByteArrayInputStream(library.localGet(item.getS3Key()).orElseThrow()));
    }

    private Caller plain() {
        return new Caller(personId, false, new AuditActor("someone@example.com", personId.getValue()), priv);
    }

    /** {@code mayAdd()} asked on this test's organization's own site. */
    private boolean onOwnSite() {
        return TenancyFixtures.onSite(TenancyFixtures.siteOf(ORG), () -> library.mayAdd());
    }

    // --- who ---

    @Test
    public void siteEditorsAndOrgEditorsMayCopyAndNobodyElse() {
        Assert.assertTrue(library.mayAdd(), "A site admin holds every privilege");
        Assert.assertEquals(library.getAlbumScope(), AlbumPhotoSource.SCOPE_SITE);

        caller = plain();
        Assert.assertFalse(library.mayAdd(), "A plain member may not");
        Assert.assertNull(library.getAlbumScope(), "And lists no albums: the library answers its scope only to them");
        Assert.assertFalse(library.mayAdd(null));
        Assert.assertFalse(library.mayAdd(new Caller(null, false, AuditActor.from(null), priv)), "Anonymous may not");

        // A fresh Caller after every stub (plain()): a Caller memoizes its answers for the request it stands for.
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, ORG, personId)).thenReturn(true);
        caller = plain();
        Assert.assertTrue(onOwnSite(), "An Org Editor, on their organization's own site");
        Assert.assertFalse(library.mayAdd(), "...but not on the shared site, where an org role counts for nothing");
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, ORG, personId)).thenReturn(false);
        Mockito.when(priv.check(PrivilegeCommands.WEBDEV, ORG, personId)).thenReturn(true);
        caller = plain();
        Assert.assertTrue(onOwnSite(), "A web dev is an Org Editor too");
        Mockito.when(priv.check(PrivilegeCommands.WEBDEV, ORG, personId)).thenReturn(false);
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, OTHER_ORG, personId)).thenReturn(true);
        caller = plain();
        Assert.assertFalse(onOwnSite(), "Another organization's editor may not");
        Mockito.when(priv.check(PrivilegeCommands.EDITOR, OTHER_ORG, personId)).thenReturn(false);
        Mockito.when(priv.check(PrivilegeCommands.CONTENT_ADMIN, null, personId)).thenReturn(true);
        caller = plain();
        Assert.assertTrue(library.mayAdd(), "The shared site's content editor (the global grant)");
        Mockito.when(priv.check(PrivilegeCommands.CONTENT_ADMIN, null, personId)).thenReturn(false);
        caller = plain();
        Assert.assertFalse(onOwnSite());

        final Person admin = TenancyFixtures.savedPerson("LibraryAdmin");
        final Organization adminOrg = TenancyFixtures.orgWithAdmin(admin);
        // Asked on the admin's own organization's site, the request's and the seam's alike, so the refusal is
        // about the admin; the grant that follows proves nothing else stood in the way.
        siteOrg = adminOrg.getId().getValue();
        Assert.assertFalse(TenancyFixtures.onSite(TenancyFixtures.siteOf(siteOrg),
                () -> library.mayAdd(TenancyFixtures.callerFor(admin))),
                "An admin of this site's organization holds no library by being one");
        TenancyFixtures.grant(adminOrg, admin, PrivilegeCommands.EDITOR);
        Assert.assertTrue(TenancyFixtures.onSite(TenancyFixtures.siteOf(siteOrg),
                () -> library.mayAdd(TenancyFixtures.callerFor(admin))), "Org Editor is what opens it");
        siteOrg = null;

        offer("m1", "Sunrise", PhotoFixtures.jpeg(1200, 800));
        final AlbumLibrary.CopyResult refused = library.copy(caller, List.of("m1"));
        Assert.assertTrue(refused.items().isEmpty());
        Assert.assertEquals(refused.refusal(), "Not allowed: you may not add to this site's media library.");
        Assert.assertTrue(rows.isEmpty());
    }

    // --- the copy ---

    @Test
    public void aCopyIsTheWholePhotoReEncodedUnderTheOwnersAlbumFolder() throws Exception {
        offer("m1", "Sunrise at the hill", PhotoFixtures.jpeg(3600, 2400));
        offer("m2", "m2.jpg", PhotoFixtures.png(600, 900, true));

        final AlbumLibrary.CopyResult result = library.copy(caller, List.of("m1", "m2"));
        Assert.assertNull(result.refusal());
        Assert.assertEquals(result.items().size(), 2);

        final MediaItem first = result.items().getFirst();
        Assert.assertTrue(first.getS3Key().matches("org/" + ORG + "/album-photos/[0-9]+-[a-z0-9]{8}\\.jpg"),
                first.getS3Key());
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey(first.getS3Key()));
        Assert.assertEquals(first.getOrgId(), ORG);
        Assert.assertEquals(first.getContentType(), "image/jpeg");
        Assert.assertEquals(first.getTitle(), AlbumLibrary.COPY_TITLE,
                "Never the sender's caption (\"Sunrise at the hill\"): a library row is public");
        Assert.assertEquals(first.getDescription(), AlbumLibrary.COPY_DESCRIPTION,
                "Not the album row's, which names who shared it: a library row is public");
        Assert.assertNull(first.getSlot(), "A library item, in no slot");
        Assert.assertFalse(first.getHidden());
        Assert.assertEquals(first.getUploadedBy(), "admin@example.com");

        final BufferedImage wide = stored(first);
        Assert.assertEquals(wide.getWidth(), AlbumLibrary.MAX_WIDTH, "Scaled down to the widest a copy is stored");
        Assert.assertEquals(wide.getHeight(), AlbumLibrary.MAX_WIDTH * 2 / 3, "Whole: the photo's own shape");

        final MediaItem second = result.items().get(1);
        Assert.assertEquals(second.getTitle(), AlbumLibrary.COPY_TITLE);
        Assert.assertNotEquals(second.getS3Key(), first.getS3Key(), "Two copies in one millisecond never share a key");
        final BufferedImage tall = stored(second);
        Assert.assertEquals(tall.getWidth(), 600, "Never enlarged");
        Assert.assertEquals(tall.getHeight(), 900);
        Assert.assertEquals(rows.size(), 2);
    }

    @Test
    public void aSharedSitesCopyIsSiteLevelAndGoesToTheBucketWhenThereIsOne() {
        siteOrg = null;
        Mockito.when(media.isUploadEnabled()).thenReturn(true);
        Mockito.when(media.putObject(Mockito.anyString(), Mockito.any(), Mockito.eq("image/jpeg"),
                Mockito.eq(AlbumLibrary.CACHE_SECONDS), Mockito.eq(false))).thenReturn(true);
        offer("m1", null, PhotoFixtures.jpeg(1200, 800));

        final MediaItem item = library.copy(caller, List.of("m1")).items().getFirst();
        Assert.assertTrue(item.getS3Key().matches("album-photos/[0-9]+-[a-z0-9]{8}\\.jpg"), item.getS3Key());
        Assert.assertNull(item.getOrgId());
        Assert.assertEquals(item.getTitle(), "Album photo");
        Assert.assertTrue(library.localGet(item.getS3Key()).isEmpty(), "Stored in the bucket, not here");

        Mockito.when(media.putObject(Mockito.anyString(), Mockito.any(), Mockito.anyString(), Mockito.anyLong(),
                Mockito.anyBoolean())).thenReturn(false);
        final AlbumLibrary.CopyResult failed = library.copy(caller, List.of("m1"));
        Assert.assertTrue(failed.items().isEmpty());
        Assert.assertEquals(failed.refusal(), "Not stored: the photo could not be stored. Try again.");
    }

    @Test
    public void everyRefusalIsNamedAndTheOthersStillGoIn() {
        offer("good", "Good", PhotoFixtures.jpeg(1200, 800));
        offer("unreadable", "Gone", null);
        offer("garbage", "Not a picture", new byte[] {1, 2, 3});

        AlbumLibrary.CopyResult result = library.copy(caller, List.of("someone-elses", "good"));
        Assert.assertEquals(result.items().size(), 1);
        Assert.assertEquals(result.refusal(), "Not available: that album photo cannot be used here.");

        result = library.copy(caller, List.of("unreadable"));
        Assert.assertEquals(result.refusal(), "Not read: an album photo could not be read. Try again.");
        result = library.copy(caller, List.of("garbage", "unreadable"));
        Assert.assertTrue(result.refusal().startsWith("Photo rejected: "), "The FIRST reason: " + result.refusal());

        recordResult = false;
        result = library.copy(caller, List.of("good"));
        Assert.assertTrue(result.items().isEmpty());
        Assert.assertEquals(result.refusal(),
                "Not listed: the photo was stored but could not be added to the library.");
    }

    @Test
    public void oneAddCopiesAtMostTheBatchSize() {
        final List<String> ids = new ArrayList<>();
        for (int i = 0; i <= AlbumLibrary.MAX_PER_ADD; i++) {
            ids.add("p" + i);
            offer("p" + i, "Photo " + i, PhotoFixtures.jpeg(300, 200));
        }
        final AlbumLibrary.CopyResult result = library.copy(caller, ids);
        Assert.assertEquals(result.items().size(), AlbumLibrary.MAX_PER_ADD);
        Assert.assertEquals(result.refusal(), "Too many: at most 20 photos can be added at once.");
    }

    // --- the two ways a page asks ---

    @Test
    public void theLibraryPagesAddReportsWhatWentInAndWhatDidNot() {
        offer("a", "A", PhotoFixtures.jpeg(600, 400));
        offer("b", "B", PhotoFixtures.jpeg(600, 400));

        library.addFromAlbumUi(" ");
        Assert.assertEquals(params.get("albumAdded"), false, "Nothing chosen");

        library.addFromAlbumUi("a@0.5,0.5");
        Assert.assertEquals(params.get("albumAdded"), true);
        Assert.assertEquals(params.get("albumDone"), "Photo added to the library.");
        Assert.assertNull(params.get("albumNote"));

        params.clear();
        library.addFromAlbumUi("a@0.1,0.9;b@0.5,0.5");
        Assert.assertEquals(params.get("albumDone"), "2 photos added to the library.");

        params.clear();
        library.addFromAlbumUi("a@0.5,0.5;missing@0.5,0.5");
        Assert.assertEquals(params.get("albumAdded"), true);
        Assert.assertEquals(params.get("albumNote"),
                "1 of 2 added. Not available: that album photo cannot be used here.");

        params.clear();
        library.addFromAlbumUi("missing@0.5,0.5");
        Assert.assertEquals(params.get("albumAdded"), false);
        Assert.assertEquals(params.get("albumNote"), "Not available: that album photo cannot be used here.");
    }

    @Test
    public void theLibraryPagesAddTakesMorePicksThanATripHasPicturesAndNamesAnOverfullOne() {
        final StringBuilder picks = new StringBuilder();
        for (int i = 0; i < AlbumLibrary.MAX_PER_ADD + 1; i++) {
            offer("p" + i, "P" + i, PhotoFixtures.jpeg(300, 200));
            if (i == Trip.MAX_PICTURES + 3) {
                library.addFromAlbumUi(picks.toString());
                Assert.assertEquals(params.get("albumDone"), (Trip.MAX_PICTURES + 3) + " photos added to the library.",
                        "Past a trip's limit: the library's batch is its own");
                params.clear();
            }
            picks.append('p').append(i).append("@0.5,0.5;");
        }
        library.addFromAlbumUi(picks.toString());
        Assert.assertEquals(params.get("albumNote"), AlbumLibrary.MAX_PER_ADD + " of " + (AlbumLibrary.MAX_PER_ADD + 1)
                + " added. Too many: at most " + AlbumLibrary.MAX_PER_ADD + " photos can be added at once.");
    }

    @Test
    public void aFieldThatTakesAnImageByUrlGetsTheCopysFullAddress() {
        offer("a", "A", PhotoFixtures.jpeg(600, 400));
        library.pickFromAlbum("a");
        Assert.assertEquals(params.get("albumPicked"), true);
        final String url = (String) params.get("albumUrl");
        Assert.assertTrue(url.matches("http://localhost:8080/album-library/org/" + ORG
                        + "/album-photos/[0-9]+-[a-z0-9]{8}\\.jpg"),
                "Locally the path is made a full address, which is all a picture field takes: " + url);

        Mockito.doReturn("https://files.example.org/org/x/album-photos/1.jpg").when(media).getUrl(Mockito.any());
        library.pickFromAlbum("a");
        Assert.assertEquals(params.get("albumUrl"), "https://files.example.org/org/x/album-photos/1.jpg",
                "With a media host the address is already whole");

        params.clear();
        library.pickFromAlbum("missing");
        Assert.assertEquals(params.get("albumPicked"), false);
        Assert.assertNull(params.get("albumUrl"));
        library.pickFromAlbum(null);
        Assert.assertEquals(params.get("albumPicked"), false);
    }

    // --- keys ---

    @Test
    public void onlyThisClassesKeysAreItsKeysAndTheLibraryServesThemLocally() {
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey("album-photos/1763340000000.jpg"));
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey("org/" + ORG + "/album-photos/1.jpg"));
        for (final String key : new String[] {null, "", "album-photos/x.jpg", "album-photos/1.png",
                "org/" + ORG + "/album-photos/../branding/logo-1.jpg", "org/a/b/album-photos/1.jpg",
                "chat/t/album-photos/1.jpg", "album-photos/1.jpg/extra"}) {
            Assert.assertFalse(AlbumLibrary.isAlbumCopyKey(key), "key '" + key + "'");
        }
        // The sibling folder of the organization's own photos (OrgPhotos) is stored and served the same way.
        // A key as it is written today ends in letters and digits after its number; a number alone stays valid.
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey("album-photos/1763340000000-ab2cd3ef.jpg"));
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey("org/" + ORG + "/org-photos/1763340000000-ab2cd3ef.jpg"));
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey("album-photos/1-" + AlbumLibrary.randomSuffix() + ".jpg"));
        for (final String key : new String[] {"album-photos/1-AB2CD3EF.jpg", "album-photos/1-abc.jpg",
                "album-photos/1-ab2cd3ef9.jpg", "album-photos/-ab2cd3ef.jpg", "org-photos/1-ab2cd3ef-ab2cd3ef.jpg"}) {
            Assert.assertFalse(AlbumLibrary.isAlbumCopyKey(key), String.valueOf(key));
        }
        Assert.assertNotEquals(AlbumLibrary.randomSuffix(), AlbumLibrary.randomSuffix());
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey("org-photos/1763340000000.jpg"));
        Assert.assertTrue(AlbumLibrary.isAlbumCopyKey("org/" + ORG + "/org-photos/1.jpg"));
        for (final String key : new String[] {"org-photos/x.jpg", "org-photos/1.png", "org/a/b/org-photos/1.jpg",
                "org/" + ORG + "/org-photos/../album-photos/1.jpg", "photos/1.jpg", "org-photos/1.jpg/extra"}) {
            Assert.assertFalse(AlbumLibrary.isAlbumCopyKey(key), "key '" + key + "'");
        }
        Assert.assertEquals(MediaCommands.localServedPath("org/" + ORG + "/org-photos/1.jpg"),
                "/album-library/org/" + ORG + "/org-photos/1.jpg");
        Assert.assertTrue(library.localGet("album-photos/1.jpg").isEmpty(), "A well-formed key nothing was stored at");
        Assert.assertTrue(library.localGet("chat/t/x.jpg").isEmpty());
        Assert.assertEquals(MediaCommands.localServedPath("album-photos/1.jpg"), "/album-library/album-photos/1.jpg");
        Assert.assertTrue(AlbumLibrary.nextStamp() < AlbumLibrary.nextStamp());
    }

    @Test
    public void theRealSeamsAnswerOffAPage() {
        final AlbumLibrary real = new AlbumLibrary();
        real.wireForTest(media, albums);
        Assert.assertFalse(real.mayAdd(), "Off a request there is nobody signed in");
        Assert.assertEquals(real.requestOrigin(), "");
        Assert.assertNull(real.siteOrgId(), "Off a request the site is the shared default");
        real.publish("anything", true);
    }
}
