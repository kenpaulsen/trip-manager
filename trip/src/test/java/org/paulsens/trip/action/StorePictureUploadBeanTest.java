package org.paulsens.trip.action;

import jakarta.faces.component.UIComponent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.PendingUploads;
import org.paulsens.trip.media.PhotoFixtures;
import org.paulsens.trip.media.PhotoProcessor;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreProduct;
import org.primefaces.event.FileUploadEvent;
import org.primefaces.model.CroppedImage;
import org.primefaces.model.file.UploadedFile;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.StoreStaffFixtures.assertSaid;
import static org.paulsens.trip.action.StoreStaffFixtures.callerOf;
import static org.paulsens.trip.action.StoreStaffFixtures.growls;
import static org.paulsens.trip.action.StoreStaffFixtures.product;
import static org.paulsens.trip.action.StoreStaffFixtures.saved;
import static org.paulsens.trip.action.StoreStaffFixtures.stored;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The product editor's "Add picture" dialog ({@code docs/store.md}, "The upload dialog's page contract"): what a
 * parked upload is marked as and for, that the target and the authorization read the same two view scalars, and
 * that a confirmed crop becomes a picture of exactly the product the upload was parked for.
 */
public class StorePictureUploadBeanTest {

    private final Map<String, Object> view = new HashMap<>();
    private final Map<String, String> session = new HashMap<>();
    private final Map<String, Object> params = new HashMap<>();
    private final List<Boolean> outcomes = new ArrayList<>();

    private Organization org;
    private String orgId;
    private Person staff;
    /** Whose request the dialog is answering. */
    private Person who;
    private PendingUploads parked;
    private StorePictureCommands pictures;
    private Dialog dialog;
    private String productId;

    /** The bean with the request's caller, view, session and ajax response answered by this test's own maps. */
    private final class Dialog extends StorePictureUploadBean {

        @Override
        protected Caller caller() {
            return callerOf(who);
        }

        @Override
        protected void publishParam(final String name, final Object value) {
            params.put(name, value);
        }

        @Override
        protected void publishOutcome(final boolean stored) {
            outcomes.add(stored);
        }

        @Override
        @SuppressWarnings("unchecked")
        protected <T> T viewMap(final String key) {
            return (T) view.get(key);
        }

        @Override
        protected void viewRemove(final String key) {
            view.remove(key);
        }

        @Override
        protected String sessionGet(final String key) {
            return session.get(key);
        }

        // A null value is "no token": the map holds it as one, and sessionGet reads it back as none.
        @Override
        protected void sessionPut(final String key, final String value) {
            session.put(key, value);
        }
    }

    @BeforeClass
    public void seed() {
        StoreStaffFixtures.reseed();
        org = StoreStaffFixtures.orgWithStore("Dialog");
        orgId = org.getId().getValue();
        staff = StoreStaffFixtures.memberHolding(org, "Ivy", PrivilegeCommands.STORE_ITEMS);
    }

    @BeforeMethod
    public void openDialog() {
        view.clear();
        session.clear();
        params.clear();
        outcomes.clear();
        who = staff;
        productId = saved(product(orgId, "Pilgrim Mug", ProductStatus.DRAFT, 1200L)).getProductId();
        view.put(StorePictureUploadBean.ORG_VIEW_KEY, orgId);
        view.put(StorePictureUploadBean.PRODUCT_VIEW_KEY, productId);
        final MediaCommands media = Mockito.mock(MediaCommands.class);
        Mockito.when(media.isUploadEnabled()).thenReturn(false);
        pictures = new StorePictureCommands(() -> callerOf(who));
        pictures.setMediaForTest(media);
        parked = new PendingUploads();
        dialog = new Dialog();
        dialog.setCollaboratorsForTest(new StoreAccess(() -> callerOf(who)), pictures);
        dialog.setPendingUploadsForTest(parked);
    }

    private static FileUploadEvent uploadOf(final byte[] bytes) {
        final UploadedFile file = Mockito.mock(UploadedFile.class);
        Mockito.when(file.getSize()).thenReturn((long) bytes.length);
        Mockito.when(file.getContent()).thenReturn(bytes);
        return new FileUploadEvent(Mockito.mock(UIComponent.class), file, 1);
    }

    private PendingUploads.Pending pending() {
        return parked.peek(session.get(PhotoUploadBean.TOKEN_KEY), who.getId().getValue()).orElseThrow();
    }

    private List<TripPicture> storedPictures(final String product) {
        return stored(orgId, product).getPictures();
    }

    // ------------------------------------------------------------------ the dialog's contract

    @Test
    public void aParkedUploadIsMarkedAsAStorePictureForTheOrganizationAndProductOfTheView() {
        assertEquals(dialog.purpose(), "storePicture");
        assertEquals(dialog.noun(), "picture");
        assertEquals(dialog.targetId(), orgId + "/" + productId);
        assertEquals(dialog.getDialogHeader(), "Add Product Picture");
        assertNull(dialog.getAlbumScope(), "Choose from Albums is not offered for product pictures");
        assertFalse(dialog.isUploadPending());

        assertTrue(growls(() -> dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(1600, 1200)))).isEmpty());
        assertTrue(dialog.isUploadPending());
        assertEquals(pending().purpose(), StorePictureUploadBean.PURPOSE);
        assertEquals(pending().targetId(), orgId + "/" + productId);

        view.put(StorePictureUploadBean.ORG_VIEW_KEY, "  " + orgId + " ");
        assertEquals(dialog.targetId(), orgId + "/" + productId, "the view's scalars are read trimmed");
        dialog.cancelUpload();
        assertFalse(dialog.isUploadPending(), "Cancel drops the parked bytes at once");
        assertNull(session.get(PhotoUploadBean.TOKEN_KEY));
        assertTrue(storedPictures(productId).isEmpty());
    }

    @Test
    public void theFullPhotoBecomesASquarePictureWithTheDescriptionTypedForIt() {
        view.put(StorePictureUploadBean.ALT_VIEW_KEY, "  The mug from above  ");
        dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(1800, 1400)));
        final List<String> said = growls(dialog::confirmFullPhoto);

        assertEquals(outcomes, List.of(true), "the dialog closes on success");
        assertEquals(said, List.of(Text.get("feedback.tripPictureCommands.added", 1)), "it says so itself");
        assertEquals(said, List.of("Picture added."));
        final TripPicture picture = storedPictures(productId).get(0);
        assertEquals(picture.getAlt(), "The mug from above");
        assertEquals(picture.getWidth(), 1400);
        assertEquals(picture.getHeight(), 1400, "every product picture is square");
        assertTrue(picture.getKey().startsWith("storePictures/" + orgId + "/" + productId + "/"));
        assertFalse(view.containsKey(StorePictureUploadBean.ALT_VIEW_KEY),
                "the description is cleared once a picture took it");
        assertFalse(dialog.isUploadPending(), "the parked bytes are consumed");
        assertNull(params.get("picWarn"));
    }

    @Test
    public void aConfirmedRectangleIsScaledFromThePreviewToTheOriginal() {
        dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(3000, 2000)));
        final PendingUploads.Pending waiting = pending();
        view.put("photoCrop", new CroppedImage("x", new byte[0], 0, 0, 100, 100));
        final PhotoProcessor.CropRect full = waiting.scaleToFull(0, 0, 100, 100);

        dialog.confirmCrop();
        assertEquals(outcomes, List.of(true));
        final TripPicture picture = storedPictures(productId).get(0);
        assertEquals(picture.getWidth(), picture.getHeight());
        assertEquals(picture.getWidth(), Math.min(1920, Math.min(full.width(), full.height())),
                "cut from the ORIGINAL at the rectangle the cropper showed on the small preview");
    }

    @Test
    public void aSmallPictureIsAddedWithAWarningThePageShows() {
        dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)));
        final List<String> said = growls(dialog::confirmFullPhoto);
        final String warning = Text.get("feedback.storePictures.lowResolution", "800", "800", "1200");
        assertEquals(said, List.of("Picture added.", warning));
        assertEquals(params.get("picWarn"), warning, "published for the page to show once the dialog has closed");
        assertEquals(outcomes, List.of(true));
        assertEquals(storedPictures(productId).size(), 1);
    }

    // ------------------------------------------------------------------ who, and for which product

    @Test
    public void anUploadNeedsASavedProductAndAStaffMemberOfItsStore() {
        final String refusal = Text.get("feedback.storeProducts.notAllowed");
        view.remove(StorePictureUploadBean.PRODUCT_VIEW_KEY);
        assertNull(dialog.targetId(), "a product that was never saved has no id to add a picture to");
        assertSaid(growls(() -> dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)))), refusal);
        assertFalse(dialog.isUploadPending());
        view.put(StorePictureUploadBean.PRODUCT_VIEW_KEY, " ");
        assertNull(dialog.targetId());
        view.put(StorePictureUploadBean.PRODUCT_VIEW_KEY, productId);
        view.remove(StorePictureUploadBean.ORG_VIEW_KEY);
        assertNull(dialog.targetId());
        assertSaid(growls(() -> dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)))), refusal);

        view.put(StorePictureUploadBean.ORG_VIEW_KEY, orgId);
        who = StoreStaffFixtures.member(org, "Pat");
        assertSaid(growls(() -> dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)))), refusal);
        assertFalse(dialog.isUploadPending(), "a member who manages nothing parks nothing");

        final Organization elsewhere = StoreStaffFixtures.orgWithStore("Elsewhere");
        who = StoreStaffFixtures.memberHolding(elsewhere, "Eve", PrivilegeCommands.STORE_ITEMS);
        assertSaid(growls(() -> dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)))), refusal);
        assertFalse(dialog.isUploadPending(), "the gate is asked of the organization the view names, not the caller's");
        view.put(StorePictureUploadBean.ORG_VIEW_KEY, elsewhere.getId().getValue());
        assertTrue(growls(() -> dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)))).isEmpty(),
                "their own store's dialog admits them");
        assertSaid(growls(dialog::confirmFullPhoto), Text.get("feedback.storeProducts.productGone"));
        assertEquals(outcomes, List.of(false), "but this product is not their organization's: it finds nothing");
        assertTrue(storedPictures(productId).isEmpty());
    }

    @Test
    public void theRightIsAskedAgainWhenTheCropIsConfirmed() {
        final Person temp = StoreStaffFixtures.memberHolding(org, "Tom", PrivilegeCommands.STORE_ITEMS);
        who = temp;
        dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)));
        assertTrue(dialog.isUploadPending());
        assertTrue(TenancyFixtures.asSiteAdmin().revokeOrgPrivilege(orgId, temp.getId(),
                PrivilegeCommands.STORE_ITEMS));

        assertSaid(growls(dialog::confirmFullPhoto), Text.get("feedback.storeProducts.notAllowed"));
        assertEquals(outcomes, List.of(false), "a right lost between the upload and the crop is not inherited");
        assertTrue(storedPictures(productId).isEmpty());
    }

    @Test
    public void aTokenParkedForOneProductCannotBecomeAnothersPicture() {
        final String other = saved(product(orgId, "Other product", ProductStatus.DRAFT, 500L)).getProductId();
        dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)));
        view.put(StorePictureUploadBean.PRODUCT_VIEW_KEY, other);

        final String mismatch = Text.get("feedback.photoUploadBean.mismatch.picture");
        assertEquals(growls(dialog::confirmFullPhoto), List.of(mismatch));
        assertEquals(outcomes, List.of(false));
        assertTrue(storedPictures(other).isEmpty());
        assertTrue(storedPictures(productId).isEmpty());

        view.put(StorePictureUploadBean.PRODUCT_VIEW_KEY, productId);
        dialog.confirmFullPhoto();
        assertEquals(outcomes, List.of(false, true), "back on its own product the same upload is taken");
        assertEquals(storedPictures(productId).size(), 1);
    }

    @Test
    public void aTokenMintedByAnotherDialogOrNoneAtAllIsRefused() {
        final byte[] bytes = PhotoFixtures.jpeg(800, 800);
        final PendingUploads.Pending foreign = parked.put(bytes, new PhotoProcessor().preview(bytes),
                staff.getId().getValue(), "badgeImage", orgId + "/" + productId);
        session.put(PhotoUploadBean.TOKEN_KEY, foreign.token());
        assertEquals(growls(dialog::confirmFullPhoto), List.of(Text.get("feedback.photoUploadBean.mismatch.picture")),
                "an upload parked for another feature is not a product picture");

        session.clear();
        assertEquals(growls(dialog::confirmCrop), List.of(Text.get("feedback.photoUploadBean.expired.picture")));
        assertEquals(outcomes, List.of(false, false));
        assertTrue(storedPictures(productId).isEmpty());
    }

    // ------------------------------------------------------------------ what is refused before anything is parked

    @Test
    public void aFullProductTakesNoUploadAndAFileThatIsNoPictureIsRejected() {
        assertSaid(growls(() -> dialog.handleUpload(uploadOf("not an image".getBytes(StandardCharsets.UTF_8)))),
                "Picture rejected: ");
        assertFalse(dialog.isUploadPending());
        final UploadedFile empty = Mockito.mock(UploadedFile.class);
        Mockito.when(empty.getSize()).thenReturn(0L);
        assertEquals(growls(() -> dialog.handleUpload(new FileUploadEvent(Mockito.mock(UIComponent.class), empty,
                1))), List.of(Text.get("feedback.photoUploadBean.noFile.picture")));

        final StoreProduct full = stored(orgId, productId);
        for (int i = 0; i < StoreProduct.MAX_PICTURES; i++) {
            full.getPictures().add(new TripPicture("storePictures/" + orgId + "/" + productId + "/" + i, null, 1920,
                    1920, "#000000"));
        }
        saved(full);
        assertEquals(growls(() -> dialog.handleUpload(uploadOf(PhotoFixtures.jpeg(800, 800)))),
                List.of(StorePictureCommands.limitReached()), "the limit is said before any bytes are read");
        assertFalse(dialog.isUploadPending());
    }
}
