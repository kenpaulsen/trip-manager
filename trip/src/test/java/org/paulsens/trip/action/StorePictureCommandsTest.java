package org.paulsens.trip.action;

import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.FakeStore;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.PhotoFixtures;
import org.paulsens.trip.media.PhotoProcessor;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.StoreStaffFixtures.assertSaid;
import static org.paulsens.trip.action.StoreStaffFixtures.callerOf;
import static org.paulsens.trip.action.StoreStaffFixtures.growls;
import static org.paulsens.trip.action.StoreStaffFixtures.product;
import static org.paulsens.trip.action.StoreStaffFixtures.saved;
import static org.paulsens.trip.action.StoreStaffFixtures.stored;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * A store product's pictures ({@code docs/store.md}, "StorePictureCommands"): the square cut into three widths,
 * the limit, order, descriptions, which variant shows which, that every write goes to the STORED row and into
 * the open editor drafts, the retry on a lost race with no rendition left behind, who may, and the URLs.
 */
public class StorePictureCommandsTest {

    private static final String NOT_ALLOWED = "feedback.storeProducts.notAllowed";
    private static final String PICTURE_GONE = "feedback.storePictures.pictureGone";

    private Organization org;
    private String orgId;
    private Person staff;
    private MediaCommands media;
    private StorePictureCommands pictures;
    /** A saved DRAFT product with two variants, new for every test. */
    private String productId;
    private String firstVariant;
    private String secondVariant;
    /** Runs once, while the next upload's renditions are being stored: a write landing beside this one. */
    private Runnable duringStore;

    @BeforeClass
    public void seed() {
        StoreStaffFixtures.reseed();
        org = StoreStaffFixtures.orgWithStore("Gallery");
        orgId = org.getId().getValue();
        staff = StoreStaffFixtures.memberHolding(org, "Ivy", PrivilegeCommands.STORE_ITEMS);
    }

    @BeforeMethod
    public void newProduct() {
        duringStore = null;
        media = Mockito.mock(MediaCommands.class);
        Mockito.when(media.isUploadEnabled()).thenAnswer(this::localStoreAfterTheHook);
        pictures = picturesAs(staff, media);
        final StoreProduct row = product(orgId, "Pilgrim Mug", ProductStatus.DRAFT, 1200L);
        row.getVariants().add(StoreVariant.builder().variantId(StoreIds.newId()).priceCents(1400L).build());
        saved(row);
        productId = row.getProductId();
        firstVariant = row.getVariants().get(0).getVariantId();
        secondVariant = row.getVariants().get(1).getVariantId();
    }

    private Object localStoreAfterTheHook(final InvocationOnMock call) {
        final Runnable hook = duringStore;
        duringStore = null;
        if (hook != null) {
            hook.run();
        }
        return false;
    }

    private static StorePictureCommands picturesAs(final Person person, final MediaCommands mediaCommands) {
        final StorePictureCommands bean = new StorePictureCommands(() -> callerOf(person));
        bean.setMediaForTest(mediaCommands);
        return bean;
    }

    private StoreProduct row() {
        return stored(orgId, productId);
    }

    private TripPicture added(final String alt) {
        final StorePictureCommands.Added result = pictures.add(orgId, productId, PhotoFixtures.jpeg(600, 600), null,
                alt);
        assertTrue(result.isOk(), result.refusal());
        return result.picture();
    }

    private List<String> keysInOrder() {
        return row().getPictures().stream().map(TripPicture::getKey).toList();
    }

    private static void assertRefused(final BooleanSupplier command, final String sentence) {
        assertSaid(growls(() -> assertFalse(command.getAsBoolean())), sentence);
    }

    private static BufferedImage decode(final byte[] jpeg) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(jpeg));
    }

    private static boolean holdsExif(final byte[] jpeg) {
        return new String(jpeg, StandardCharsets.ISO_8859_1).contains("Exif");
    }

    /** A bucket that takes everything: what is put, deleted and invalidated is read back from the mock. */
    private MediaCommands bucket() {
        final MediaCommands bucket = Mockito.mock(MediaCommands.class);
        Mockito.when(bucket.isUploadEnabled()).thenReturn(true);
        Mockito.when(bucket.putObject(Mockito.anyString(), Mockito.any(), Mockito.anyString(), Mockito.anyLong(),
                Mockito.anyBoolean())).thenReturn(true);
        Mockito.when(bucket.publicUrl(Mockito.anyString())).thenAnswer(StorePictureCommandsTest::cdnUrl);
        return bucket;
    }

    private static Object cdnUrl(final InvocationOnMock call) {
        return "https://cdn.example.org/" + call.getArgument(0);
    }

    private static List<String> putKeys(final MediaCommands bucket) {
        final ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        Mockito.verify(bucket, Mockito.atLeast(0)).putObject(keys.capture(), Mockito.any(), Mockito.eq("image/jpeg"),
                Mockito.eq(StorePictureCommands.CACHE_SECONDS), Mockito.eq(false));
        return keys.getAllValues();
    }

    private static List<String> deletedKeys(final MediaCommands bucket) {
        final ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        Mockito.verify(bucket, Mockito.atLeast(0)).deleteObject(keys.capture());
        return keys.getAllValues();
    }

    // ------------------------------------------------------------------ adding

    @Test
    public void aPictureIsCutSquareAndStoredAtThreeWidthsUnderTheProductsFolder() throws IOException {
        final byte[] original = PhotoFixtures.jpegWithOrientation(2400, 2000, 6);
        assertTrue(holdsExif(original), "the fixture: a photo with EXIF");
        final StorePictureCommands.Added result = pictures.add(orgId, productId, original, null,
                "  A blue mug on a table  ");
        assertTrue(result.isOk(), result.refusal());
        assertNull(result.refusal());
        assertNull(result.warning(), "2000 on its short side is big enough");

        final TripPicture picture = result.picture();
        assertEquals(row().getPictures(), List.of(picture), "the stored row names it");
        assertEquals(row().getCover(), picture, "the first picture is the card's");
        final String folder = "storePictures/" + orgId + "/" + productId + "/";
        assertTrue(picture.getKey().matches(folder + "\\d+"), picture.getKey());
        assertEquals(picture.getAlt(), "A blue mug on a table", "trimmed");
        assertEquals(picture.getWidth(), 1920);
        assertEquals(picture.getHeight(), 1920, "square, whatever the source's shape");
        assertTrue(picture.getPlaceholder().matches("#[0-9a-f]{6}"), picture.getPlaceholder());
        assertEquals(picture.getKeys(), List.of(picture.getKey() + "-480.jpg", picture.getKey() + "-960.jpg",
                picture.getKey() + "-1920.jpg"));
        for (final int width : TripPicture.WIDTHS) {
            final byte[] jpeg = pictures.localGet(picture.keyAt(width)).orElseThrow();
            final BufferedImage image = decode(jpeg);
            assertEquals(image.getWidth(), width);
            assertEquals(image.getHeight(), width);
            assertFalse(holdsExif(jpeg), "a rendition carries nothing of the camera's");
        }
        assertEquals(row().getVersion(), 2L, "one versioned put");

        final TripPicture second = added(null);
        assertEquals(keysInOrder(), List.of(picture.getKey(), second.getKey()), "a new picture goes to the end");
        assertNull(second.getAlt(), "a blank description stays blank");
        assertFalse(second.getKey().equals(picture.getKey()), "two pictures never share a key stem");
    }

    @Test
    public void aChosenRectangleIsCutSquareInsideIt() {
        final StorePictureCommands.Added result = pictures.add(orgId, productId, PhotoFixtures.jpeg(3000, 2000),
                new PhotoProcessor.CropRect(100, 100, 1500, 1300), null);
        assertTrue(result.isOk(), result.refusal());
        assertEquals(result.picture().getWidth(), result.picture().getHeight());
        assertEquals(result.picture().getWidth(), 1300, "the square that fits the selection, never enlarged");
    }

    @Test
    public void aSmallPictureIsStoredWithAWarningAndNeverEnlarged() throws IOException {
        final StorePictureCommands.Added result = pictures.add(orgId, productId, PhotoFixtures.jpeg(900, 700), null,
                null);
        assertTrue(result.isOk(), result.refusal());
        assertEquals(result.warning(), Text.get("feedback.storePictures.lowResolution", "700", "700", "1200"));
        assertTrue(result.warning().contains("700×700"), result.warning());
        assertEquals(result.picture().getWidth(), 700);
        assertEquals(decode(pictures.localGet(result.picture().keyAt(1920)).orElseThrow()).getWidth(), 700);
        assertEquals(decode(pictures.localGet(result.picture().keyAt(480)).orElseThrow()).getWidth(), 480);
    }

    @Test
    public void whatIsNotAnImageIsRefusedWithASentence() {
        final StorePictureCommands.Added result = pictures.add(orgId, productId,
                "not an image at all".getBytes(StandardCharsets.UTF_8), null, "alt");
        assertFalse(result.isOk());
        assertNull(result.picture());
        assertTrue(result.refusal().startsWith("Picture rejected: "), result.refusal());
        assertTrue(row().getPictures().isEmpty());
        assertEquals(row().getVersion(), 1L, "nothing was written");
    }

    @Test
    public void aNinthPictureIsRefusedWithASentence() {
        final StoreProduct full = row();
        for (int i = 0; i < StoreProduct.MAX_PICTURES; i++) {
            full.getPictures().add(new TripPicture("storePictures/" + orgId + "/" + productId + "/" + i, null, 1920,
                    1920, "#000000"));
        }
        saved(full);
        assertTrue(pictures.isFull(orgId, productId));
        final String limit = Text.get("feedback.storePictures.limitReached", StoreProduct.MAX_PICTURES);
        assertTrue(limit.contains("at most 8 pictures"), limit);
        final StorePictureCommands.Added result = pictures.add(orgId, productId, PhotoFixtures.jpeg(600, 600), null,
                null);
        assertEquals(result.refusal(), limit);
        assertEquals(StorePictureCommands.limitReached(), limit);
        assertEquals(row().getPictures().size(), StoreProduct.MAX_PICTURES);
    }

    @Test
    public void theLimitIsAskedAgainOfTheRowThatIsSavedAndTheLostUploadsRenditionsGo() {
        final StoreProduct nearlyFull = row();
        for (int i = 0; i < StoreProduct.MAX_PICTURES - 1; i++) {
            nearlyFull.getPictures().add(new TripPicture("storePictures/" + orgId + "/" + productId + "/" + i, null,
                    1920, 1920, "#000000"));
        }
        saved(nearlyFull);
        assertFalse(pictures.isFull(orgId, productId));
        final MediaCommands bucket = bucket();
        final StorePictureCommands uploading = picturesAs(staff, bucket);
        // Another upload takes the last place while this one's renditions are on their way to the bucket.
        Mockito.when(bucket.isUploadEnabled()).thenAnswer(this::bucketAfterTheHook);
        duringStore = this::takeTheLastPlace;

        final StorePictureCommands.Added result = uploading.add(orgId, productId, PhotoFixtures.jpeg(600, 600), null,
                null);
        assertEquals(result.refusal(), StorePictureCommands.limitReached());
        assertEquals(row().getPictures().size(), StoreProduct.MAX_PICTURES);
        assertEquals(putKeys(bucket).size(), 3, "its renditions were stored before the row was read again");
        assertEquals(deletedKeys(bucket), putKeys(bucket), "and every one is deleted: the row never named them");
    }

    private Object bucketAfterTheHook(final InvocationOnMock call) {
        localStoreAfterTheHook(call);
        return true;
    }

    private void takeTheLastPlace() {
        final StoreProduct fresh = row();
        fresh.getPictures().add(new TripPicture("storePictures/" + orgId + "/" + productId + "/last", null, 1920,
                1920, "#000000"));
        saved(fresh);
    }

    // ------------------------------------------------------------------ removing, moving, describing

    @Test
    public void removingAPictureDeletesItsObjectsAndRePointsTheVariants() {
        final TripPicture first = added("First");
        final TripPicture second = added("Second");
        final TripPicture third = added("Third");
        assertTrue(pictures.setVariantPicture(orgId, productId, firstVariant, second.getKey()));
        assertTrue(pictures.setVariantPicture(orgId, productId, secondVariant, third.getKey()));
        assertEquals(row().variant(firstVariant).getPictureIndex(), Integer.valueOf(1));
        assertEquals(row().variant(secondVariant).getPictureIndex(), Integer.valueOf(2));

        final String out = TestWaits.captureStdout(() -> assertTrue(pictures.remove(orgId, productId,
                second.getKey())));
        assertEquals(keysInOrder(), List.of(first.getKey(), third.getKey()));
        assertTrue(second.getKeys().stream().noneMatch(key -> pictures.localGet(key).isPresent()),
                "every rendition of the removed picture is deleted");
        assertTrue(third.getKeys().stream().allMatch(key -> pictures.localGet(key).isPresent()));
        assertNull(row().variant(firstVariant).getPictureIndex(), "a variant that showed it shows the cover again");
        assertEquals(row().variant(secondVariant).getPictureIndex(), Integer.valueOf(1),
                "a variant showing a later picture follows it to its new place");
        assertTrue(out.contains("| STORE | Picture removed: " + second.getKey() + " (product 'Pilgrim Mug') | "
                + "outcome=SUCCESS | target=store:product:" + productId + " | org=" + orgId), out);

        assertRefused(() -> pictures.remove(orgId, productId, second.getKey()), Text.get(PICTURE_GONE));
        assertRefused(() -> pictures.remove(orgId, productId, null), Text.get(PICTURE_GONE));
        assertEquals(row().getPictures().size(), 2);
    }

    @Test
    public void movingAPictureKeepsEveryVariantOnItsOwnPicture() {
        final TripPicture first = added("First");
        final TripPicture second = added("Second");
        final TripPicture third = added("Third");
        assertTrue(pictures.setVariantPicture(orgId, productId, firstVariant, first.getKey()));
        assertTrue(pictures.setVariantPicture(orgId, productId, secondVariant, third.getKey()));

        assertTrue(pictures.move(orgId, productId, third.getKey(), -2));
        assertEquals(keysInOrder(), List.of(third.getKey(), first.getKey(), second.getKey()));
        assertEquals(row().getCover().getKey(), third.getKey(), "position 0 is the card's");
        assertEquals(row().variant(firstVariant).getPictureIndex(), Integer.valueOf(1));
        assertEquals(row().variant(secondVariant).getPictureIndex(), Integer.valueOf(0));

        assertTrue(pictures.move(orgId, productId, third.getKey(), 1));
        assertEquals(keysInOrder(), List.of(first.getKey(), third.getKey(), second.getKey()));
        assertTrue(pictures.move(orgId, productId, third.getKey(), 99), "a move past the end stops at the end");
        assertEquals(keysInOrder(), List.of(first.getKey(), second.getKey(), third.getKey()));
        assertTrue(pictures.move(orgId, productId, first.getKey(), -99), "and one past the start at the start");
        assertEquals(keysInOrder(), List.of(first.getKey(), second.getKey(), third.getKey()));
        assertEquals(row().variant(secondVariant).getPictureIndex(), Integer.valueOf(2));
        assertRefused(() -> pictures.move(orgId, productId, "storePictures/no/such/key", 1), Text.get(PICTURE_GONE));
    }

    @Test
    public void aDescriptionIsTrimmedCappedAtTwoHundredCharactersAndClearedByBlank() {
        final TripPicture picture = added(null);
        assertTrue(pictures.setAlt(orgId, productId, picture.getKey(), "  A mug, seen from above  "));
        assertEquals(row().getPictures().get(0).getAlt(), "A mug, seen from above");
        assertTrue(pictures.setAlt(orgId, productId, picture.getKey(), "x".repeat(StorePictureCommands.MAX_ALT + 50)));
        assertEquals(row().getPictures().get(0).getAlt(), "x".repeat(200), "a screen reader reads every character");
        assertTrue(pictures.setAlt(orgId, productId, picture.getKey(), "  "));
        assertNull(row().getPictures().get(0).getAlt());
        assertTrue(pictures.setAlt(orgId, productId, picture.getKey(), null));
        assertRefused(() -> pictures.setAlt(orgId, productId, "storePictures/no/such/key", "alt"),
                Text.get(PICTURE_GONE));

        final TripPicture longAlt = added("y".repeat(StorePictureCommands.MAX_ALT + 1));
        assertEquals(longAlt.getAlt().length(), StorePictureCommands.MAX_ALT, "the cap holds for an upload too");

        final StoreProduct titled = row();
        assertEquals(pictures.altOf(longAlt, titled), longAlt.getAlt(), "a picture's own description first");
        assertEquals(pictures.altOf(titled.getPictures().get(0), titled), "Pilgrim Mug", "else the product's title");
        assertEquals(pictures.altOf(null, titled), "Pilgrim Mug");
        assertEquals(pictures.altOf(titled.getPictures().get(0), null), "");
        assertEquals(pictures.altOf(null, new StoreProduct()), "");
    }

    @Test
    public void aVariantPointsAtOneOfTheProductsPicturesOrAtNone() {
        final TripPicture first = added("First");
        final TripPicture second = added("Second");
        assertTrue(pictures.setVariantPicture(orgId, productId, secondVariant, second.getKey()));
        assertEquals(row().variant(secondVariant).getPictureIndex(), Integer.valueOf(1));
        assertNull(row().variant(firstVariant).getPictureIndex());
        assertTrue(pictures.setVariantPicture(orgId, productId, secondVariant, first.getKey()));
        assertEquals(row().variant(secondVariant).getPictureIndex(), Integer.valueOf(0));
        assertTrue(pictures.setVariantPicture(orgId, productId, secondVariant, " "), "a blank key clears it");
        assertNull(row().variant(secondVariant).getPictureIndex());
        assertTrue(pictures.setVariantPicture(orgId, productId, secondVariant, null));

        assertRefused(() -> pictures.setVariantPicture(orgId, productId, "NOSUCHVAR1", first.getKey()),
                Text.get("feedback.storeProducts.variantGone"));
        assertRefused(() -> pictures.setVariantPicture(orgId, productId, secondVariant, "storePictures/no/such/key"),
                Text.get(PICTURE_GONE));
    }

    @Test
    public void aReferencePastTheListIsClearedByTheNextChangeOfTheList() {
        final StoreProduct row = row();
        row.setPictures(new ArrayList<>(List.of(new TripPicture("k/1", null, 100, 100, "#000000"),
                new TripPicture("k/2", null, 100, 100, "#000000"))));
        row.getVariants().get(0).setPictureIndex(7);
        row.getVariants().get(1).setPictureIndex(-1);
        StorePictureCommands.changePictures(row, List.of(row.getPictures().get(1), row.getPictures().get(0)));
        assertNull(row.getVariants().get(0).getPictureIndex());
        assertNull(row.getVariants().get(1).getPictureIndex());
        assertEquals(row.getPictures().get(0).getKey(), "k/2");
    }

    // ------------------------------------------------------------------ the stored row and the open editor

    @Test
    public void aPictureWriteGoesToTheStoredRowAndIntoTheOpenDraftOfThatProduct() {
        final StoreProductCommands products = new StoreProductCommands(() -> callerOf(staff));
        products.setPicturesForTest(pictures);
        final String token = products.openDraft(orgId, productId);
        final StoreProduct draft = products.draft(orgId, token);
        draft.setTitle("Typed in the editor");

        final TripPicture picture = added("Front");
        assertEquals(row().getPictures(), List.of(picture), "the row is written at once, whatever the editor holds");
        assertEquals(row().getTitle(), "Pilgrim Mug", "and only its pictures");
        assertEquals(draft.getPictures(), List.of(picture), "the open draft takes the stored pictures");
        assertEquals(draft.getVersion(), row().getVersion(), "and the row's new version");
        assertEquals(draft.getTitle(), "Typed in the editor");
        assertEquals(products.pictures(orgId, token), List.of(picture));

        assertTrue(pictures.setVariantPicture(orgId, productId, secondVariant, picture.getKey()));
        assertEquals(draft.variant(secondVariant).getPictureIndex(), Integer.valueOf(0));
        assertTrue(pictures.setAlt(orgId, productId, picture.getKey(), "Described later"));
        assertEquals(draft.getPictures().get(0).getAlt(), "Described later");

        assertTrue(products.saveDraft(orgId, token), "so the editor's Save does not conflict with its own upload");
        final StoreProduct saved = row();
        assertEquals(saved.getTitle(), "Typed in the editor");
        assertEquals(saved.getPictures().get(0).getAlt(), "Described later", "nor put an older picture list back");
        assertEquals(saved.variant(secondVariant).getPictureIndex(), Integer.valueOf(0));

        assertTrue(pictures.remove(orgId, productId, picture.getKey()));
        assertTrue(products.draft(orgId, token).getPictures().isEmpty());
        assertNull(products.draft(orgId, token).variant(secondVariant).getPictureIndex());
        assertFalse(products.isDirty(orgId, token), "a picture write is never an unsaved change");
        assertTrue(products.discardDraft(orgId, token));
    }

    // ------------------------------------------------------------------ a lost race, and a store that fails

    @Test
    public void aWriteThatLosesTheVersionedPutIsTriedAgainOnTheNewRow() throws IOException {
        final TripPicture first = added("First");
        final DAO dao = Mockito.spy(DAO.getInstance());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(dao);
            Mockito.doAnswer(StorePictureCommandsTest::afterACompetingRename).doCallRealMethod().when(dao)
                    .saveStoreProduct(Mockito.any());
            assertTrue(growls(() -> assertTrue(pictures.setAlt(orgId, productId, first.getKey(),
                    "Described during a race"))).isEmpty(), "the retry is silent");
        }
        assertEquals(row().getTitle(), "Renamed in the same moment", "the write that won stands");
        assertEquals(row().getPictures().get(0).getAlt(), "Described during a race",
                "and the one that lost was made again on the new row");
    }

    /** The editor's Save landing between a picture write's read and its put; then that put, for real. */
    private static Object afterACompetingRename(final InvocationOnMock call) throws Throwable {
        final StoreProduct losing = call.getArgument(0);
        final StoreProduct winning = stored(losing.getOrgId(), losing.getProductId());
        winning.setTitle("Renamed in the same moment");
        assertTrue(((DAO) call.getMock()).saveStoreProduct(winning));
        return call.callRealMethod();
    }

    @Test
    public void anUploadThatNeverWinsThePutLeavesNoRenditionBehind() throws IOException {
        final MediaCommands bucket = bucket();
        final StorePictureCommands uploading = picturesAs(staff, bucket);
        final DAO dao = Mockito.spy(DAO.getInstance());
        final StorePictureCommands.Added result;
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(dao);
            Mockito.doThrow(ConditionalCheckFailedException.builder().message("lost").build()).when(dao)
                    .saveStoreProduct(Mockito.any());
            result = uploading.add(orgId, productId, PhotoFixtures.jpeg(600, 600), null, "Front");
            Mockito.verify(dao, Mockito.times(StorePictureCommands.ATTEMPTS)).saveStoreProduct(Mockito.any());
        }
        assertFalse(result.isOk());
        assertEquals(result.refusal(), Text.get("feedback.storePictures.busy"));
        assertTrue(row().getPictures().isEmpty());
        final List<String> put = putKeys(bucket);
        assertEquals(put.size(), 3);
        assertTrue(put.stream().allMatch(key -> key.startsWith("storePictures/" + orgId + "/" + productId + "/")));
        assertEquals(deletedKeys(bucket), put, "no orphan: every uploaded rendition is deleted again");
        Mockito.verify(bucket).invalidateCdn(put.stream().map(key -> "/" + key).toList());
    }

    @Test
    public void aStoreThatFailsIsSaidInItsOwnSentence() {
        final TripPicture first = added("First");
        final String notSaved = Text.get("feedback.storeProducts.notSaved");
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveStoreProduct(Mockito.any()),
                () -> pictures.setAlt(orgId, productId, first.getKey(), "x")), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doReturn(Boolean.FALSE).when(dao).saveStoreProduct(Mockito.any()),
                () -> pictures.move(orgId, productId, first.getKey(), 1)), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(new IllegalArgumentException(StoreFailures.STORE_WORDS)).when(dao)
                        .saveStoreProduct(Mockito.any()),
                () -> pictures.setVariantPicture(orgId, productId, firstVariant, first.getKey())),
                Text.get("feedback.storeProducts.tooLarge"));
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveStoreProduct(Mockito.any()),
                () -> pictures.remove(orgId, productId, first.getKey())), notSaved);
        assertTrue(first.getKeys().stream().allMatch(key -> pictures.localGet(key).isPresent()),
                "a remove that was not saved deletes nothing: the row still names the picture");
        assertEquals(row().getPictures(), List.of(first));
    }

    @Test
    public void aBucketThatRefusesARenditionStoresNoPicture() {
        final MediaCommands bucket = bucket();
        Mockito.when(bucket.putObject(Mockito.endsWith("-960.jpg"), Mockito.any(), Mockito.anyString(),
                Mockito.anyLong(), Mockito.anyBoolean())).thenReturn(false);
        final StorePictureCommands.Added result = picturesAs(staff, bucket).add(orgId, productId,
                PhotoFixtures.jpeg(600, 600), null, null);
        assertEquals(result.refusal(), Text.get("feedback.tripPictureCommands.notStored"));
        assertTrue(row().getPictures().isEmpty());
        assertEquals(deletedKeys(bucket).size(), 3, "whatever was stored of it is deleted");
    }

    // ------------------------------------------------------------------ who, and whose

    @Test
    public void onlyTheStoresStaffChangeItsPictures() {
        final TripPicture first = added("First");
        final Person admin = StoreStaffFixtures.memberHolding(org, "Ada", PrivilegeCommands.STORE_ADMIN);
        final Person orgAdmin = StoreStaffFixtures.member(org, "Olga");
        TenancyFixtures.makeOrgAdmin(org, orgAdmin);
        final Organization elsewhere = StoreStaffFixtures.orgWithStore("Elsewhere");
        final Person theirStaff = StoreStaffFixtures.memberHolding(elsewhere, "Eve", PrivilegeCommands.STORE_ITEMS);
        final String refusal = Text.get(NOT_ALLOWED);

        final Map<String, StorePictureCommands> refused = Map.of(
                "an org admin without a grant", picturesAs(orgAdmin, media),
                "another organization's staff", picturesAs(theirStaff, media),
                "nobody signed in", anonymousPictures());
        for (final Map.Entry<String, StorePictureCommands> who : refused.entrySet()) {
            final StorePictureCommands bean = who.getValue();
            assertEquals(bean.add(orgId, productId, PhotoFixtures.jpeg(600, 600), null, null).refusal(), refusal,
                    who.getKey());
            assertRefused(() -> bean.remove(orgId, productId, first.getKey()), refusal);
            assertRefused(() -> bean.move(orgId, productId, first.getKey(), 1), refusal);
            assertRefused(() -> bean.setAlt(orgId, productId, first.getKey(), "Taken over"), refusal);
            assertRefused(() -> bean.setVariantPicture(orgId, productId, firstVariant, first.getKey()), refusal);
            assertTrue(bean.picturesOf(orgId, productId).isEmpty());
            assertFalse(bean.isFull(orgId, productId));
        }
        assertEquals(row().getPictures(), List.of(first), "nothing was changed");
        assertTrue(first.getKeys().stream().allMatch(key -> pictures.localGet(key).isPresent()));

        assertTrue(picturesAs(admin, media).setAlt(orgId, productId, first.getKey(), "The Store Admin may"));
        final StorePictureCommands siteAdmin = new StorePictureCommands(TestCallers::siteAdmin);
        siteAdmin.setMediaForTest(media);
        assertTrue(siteAdmin.setAlt(orgId, productId, first.getKey(), "And a site administrator"));
        assertEquals(pictures.picturesOf(orgId, productId).get(0).getAlt(), "And a site administrator");
    }

    private StorePictureCommands anonymousPictures() {
        final StorePictureCommands bean = new StorePictureCommands(StoreStaffFixtures::anonymous);
        bean.setMediaForTest(media);
        return bean;
    }

    @Test
    public void aProductIdOfAnotherOrganizationFindsNothing() {
        final TripPicture first = added("First");
        final Organization elsewhere = StoreStaffFixtures.orgWithStore("Elsewhere");
        final String theirOrg = elsewhere.getId().getValue();
        final Person theirStaff = StoreStaffFixtures.memberHolding(elsewhere, "Eve", PrivilegeCommands.STORE_ITEMS);
        final StorePictureCommands theirs = picturesAs(theirStaff, media);
        final String gone = Text.get("feedback.storeProducts.productGone");

        assertEquals(theirs.add(theirOrg, productId, PhotoFixtures.jpeg(600, 600), null, null).refusal(), gone,
                "staff of one store name another's product under their own organization: it is not there");
        assertRefused(() -> theirs.remove(theirOrg, productId, first.getKey()), gone);
        assertRefused(() -> theirs.move(theirOrg, productId, first.getKey(), 1), gone);
        assertRefused(() -> theirs.setAlt(theirOrg, productId, first.getKey(), "Taken over"), gone);
        assertRefused(() -> theirs.setVariantPicture(theirOrg, productId, firstVariant, first.getKey()), gone);
        assertTrue(theirs.picturesOf(theirOrg, productId).isEmpty());
        assertEquals(pictures.add(orgId, FakeStore.HOODIE_ID, PhotoFixtures.jpeg(600, 600), null, null).refusal(),
                gone, "and the seeded hoodie is not this organization's");
        assertTrue(DAO.getInstance().getStoreProduct(FakeData.CFPW_ORG_ID, FakeStore.HOODIE_ID,
                Cached.NO).orElseThrow().getPictures().isEmpty());

        assertEquals(pictures.add(orgId, " ", PhotoFixtures.jpeg(600, 600), null, null).refusal(), gone,
                "a product that was never saved has no id to take a picture");
        assertEquals(pictures.add(null, productId, PhotoFixtures.jpeg(600, 600), null, null).refusal(),
                Text.get(NOT_ALLOWED));
        assertRefused(() -> pictures.setAlt(orgId, null, first.getKey(), "x"), gone);
        assertTrue(pictures.picturesOf(orgId, "").isEmpty());
        assertTrue(pictures.picturesOf(orgId, "NOSUCHPROD").isEmpty());
        assertEquals(row().getPictures(), List.of(first));
    }

    // ------------------------------------------------------------------ reads and addresses

    @Test
    public void theStoredPicturesAreKeptForTheRequestAndAWritePutsItsOwnListThere() {
        TestFaces.install(new HashMap<>());
        try {
            assertTrue(pictures.picturesOf(orgId, productId).isEmpty());
            final TripPicture first = added("First");
            assertEquals(pictures.picturesOf(orgId, productId), List.of(first),
                    "the page drawn by the request that added a picture shows it");
            final StoreProduct beside = row();
            beside.getPictures().clear();
            saved(beside);
            assertEquals(pictures.picturesOf(orgId, productId), List.of(first), "one answer per request");
        } finally {
            TestFaces.clear();
        }
        assertTrue(pictures.picturesOf(orgId, productId).isEmpty(), "the next request reads the row");
    }

    @Test
    public void aPictureIsLoadedFromTheLocalServletOrTheCdn() {
        final TripPicture picture = new TripPicture("storePictures/o/p/17", "Mug", 1400, 1400, "#112233");
        assertEquals(pictures.url(picture, 480), "/store-pictures/storePictures/o/p/17-480.jpg",
                "outside a page request there is no context path");
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequestContextPath()).thenReturn("/ctx");
        final FacesContext faces = Mockito.mock(FacesContext.class);
        Mockito.when(faces.getExternalContext()).thenReturn(external);
        TestFaces.install(faces);
        try {
            assertEquals(pictures.url(picture, 960), "/ctx/store-pictures/storePictures/o/p/17-960.jpg");
            assertEquals(pictures.srcset(picture), "/ctx/store-pictures/storePictures/o/p/17-480.jpg 480w, "
                    + "/ctx/store-pictures/storePictures/o/p/17-960.jpg 960w, "
                    + "/ctx/store-pictures/storePictures/o/p/17-1920.jpg 1400w",
                    "each rendition with its REAL width: this one was stored at 1400, never enlarged");
        } finally {
            TestFaces.clear();
        }

        final StorePictureCommands cdn = picturesAs(staff, bucket());
        assertEquals(cdn.url(picture, 1920), "https://cdn.example.org/storePictures/o/p/17-1920.jpg");
        assertEquals(cdn.srcsetUpTo(picture, 960), "https://cdn.example.org/storePictures/o/p/17-480.jpg 480w, "
                + "https://cdn.example.org/storePictures/o/p/17-960.jpg 960w", "a card stops at 960");
        final TripPicture small = new TripPicture("storePictures/o/p/18", null, 800, 800, "#112233");
        assertEquals(cdn.srcset(small), "https://cdn.example.org/storePictures/o/p/18-480.jpg 480w, "
                + "https://cdn.example.org/storePictures/o/p/18-960.jpg 800w", "equal real widths appear once");
        assertEquals(cdn.srcset(null), "");
        assertNull(cdn.url(null, 480));

        final StoreProduct product = product(orgId, "Covered", ProductStatus.DRAFT, 100L);
        assertNull(cdn.coverUrl(product, 480), "a product with no picture is a designed state");
        assertNull(cdn.coverUrl(null, 480));
        product.setPictures(List.of(picture, small));
        assertEquals(cdn.coverUrl(product, 480), "https://cdn.example.org/storePictures/o/p/17-480.jpg");
        assertTrue(new StorePictureCommands().localGet("storePictures/o/p/17-480.jpg").isEmpty(),
                "nothing was stored under a key nobody uploaded");
    }

    // ------------------------------------------------------------------ the product delete

    @Test
    public void deletingAProductsPicturesSweepsItsWholeFolder() {
        final TripPicture first = added("First");
        final TripPicture second = added("Second");
        assertEquals(pictures.deleteAllFor(row()), 6, "three renditions of each picture the row names");
        assertTrue(first.getKeys().stream().noneMatch(key -> pictures.localGet(key).isPresent()));
        assertTrue(second.getKeys().stream().noneMatch(key -> pictures.localGet(key).isPresent()));

        final MediaCommands bucket = bucket();
        final String folder = "storePictures/" + orgId + "/" + productId + "/";
        Mockito.when(bucket.listKeys(folder)).thenReturn(List.of(folder + "99-480.jpg", folder + "99-960.jpg"));
        assertEquals(picturesAs(staff, bucket).deleteAllFor(row()), 8,
                "and whatever an upload whose row save failed left under the folder");
        final List<String> deleted = deletedKeys(bucket);
        assertTrue(deleted.containsAll(first.getKeys()) && deleted.containsAll(second.getKeys()));
        assertTrue(deleted.containsAll(List.of(folder + "99-480.jpg", folder + "99-960.jpg")));
        Mockito.verify(bucket).invalidateCdn(List.of("/" + folder + "*"));

        final MediaCommands empty = bucket();
        Mockito.when(empty.listKeys(Mockito.anyString())).thenReturn(List.of());
        final StoreProduct bare = product(orgId, "Bare", ProductStatus.DRAFT, 100L);
        assertEquals(picturesAs(staff, empty).deleteAllFor(bare), 0);
        Mockito.verify(empty, Mockito.never()).invalidateCdn(Mockito.any());
        assertNotNull(row(), "the row is the product delete's to remove, not this sweep's");
    }
}
