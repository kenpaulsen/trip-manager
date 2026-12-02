package org.paulsens.trip.action;

import jakarta.faces.component.UIComponent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.media.PendingUploads;
import org.paulsens.trip.media.PhotoFixtures;
import org.paulsens.trip.media.PhotoProcessor;
import org.paulsens.trip.model.Person;
import org.primefaces.event.FileUploadEvent;
import org.primefaces.model.CroppedImage;
import org.primefaces.model.file.UploadedFile;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/** The dialog bean: the auth matrix, the upload→crop token flow, and the slot bookkeeping around it. */
public class ProfilePhotoCommandsTest {

    private final Map<String, String> session = new HashMap<>();
    private final Map<String, Object> viewMap = new HashMap<>();
    private final Map<String, Object> params = new HashMap<>();
    private final java.util.List<Boolean> outcomes = new java.util.ArrayList<>();
    private final Map<String, String> requestParams = new HashMap<>();
    private boolean bgFlagOn;
    private Person subject;
    private Caller caller;
    private PersonCommands people;
    private ProfilePhotos profilePhotos;
    private PendingUploads pendingUploads;
    private ProfilePhotoCommands bean;

    @BeforeMethod
    public void setUp() throws Exception {
        session.clear();
        viewMap.clear();
        params.clear();
        outcomes.clear();
        requestParams.clear();
        bgFlagOn = false;
        subject = new Person();
        caller = callerFor(subject.getId(), false);
        people = Mockito.mock(PersonCommands.class);
        profilePhotos = Mockito.mock(ProfilePhotos.class);
        pendingUploads = new PendingUploads();
        bean = new ProfilePhotoCommands() {
            @Override
            protected Caller caller() {
                return caller;
            }

            @Override
            protected Person subject() {
                return subject;
            }

            @Override
            protected String sessionGet(final String key) {
                return session.get(key);
            }

            @Override
            protected void sessionPut(final String key, final String value) {
                if (value == null) {
                    session.remove(key);
                } else {
                    session.put(key, value);
                }
            }

            @Override
            @SuppressWarnings("unchecked")
            protected <T> T viewMap(final String key) {
                return (T) viewMap.get(key);
            }

            @Override
            protected void publishOutcome(final boolean stored) {
                outcomes.add(stored);
            }

            @Override
            protected void publishParam(final String name, final Object value) {
                params.put(name, value);
            }

            @Override
            protected boolean bgRemovalEnabled() {
                return bgFlagOn;
            }

            @Override
            protected String requestParam(final String name) {
                return requestParams.get(name);
            }
        };
        set("people", people);
        set("profilePhotos", profilePhotos);
        bean.setPendingUploadsForTest(pendingUploads);
    }

    private void set(final String field, final Object value) throws Exception {
        final Field declared = ProfilePhotoCommands.class.getDeclaredField(field);
        declared.setAccessible(true);
        declared.set(bean, value);
    }

    private static Caller callerFor(final Person.Id id, final boolean admin) {
        return new Caller(id, admin, AuditActor.from(null), new PrivilegeCommands());
    }

    private static FileUploadEvent uploadOf(final byte[] bytes) {
        final UploadedFile file = Mockito.mock(UploadedFile.class);
        Mockito.when(file.getContent()).thenReturn(bytes);
        Mockito.when(file.getSize()).thenReturn((long) bytes.length);
        return new FileUploadEvent(Mockito.mock(UIComponent.class), file, 1);
    }

    private void uploadFixture() {
        bean.handleUpload(uploadOf(PhotoFixtures.jpeg(1000, 800)));
    }

    // --- upload ---

    @Test
    public void selfCanUploadAndTheTokenParksForTheCropperImage() throws Exception {
        uploadFixture();
        Assert.assertTrue(bean.isUploadPending());
        // The dialog's image comes from the shared #{pendingPhoto} bean, off the same session token.
        final PendingPhotoView view = new PendingPhotoView() {
            @Override
            protected Caller caller() {
                return caller;
            }

            @Override
            protected String sessionGet(final String key) {
                return session.get(key);
            }
        };
        view.setPendingUploadsForTest(pendingUploads);
        final byte[] streamed = view.getCropperImage().getStream().get().readAllBytes();
        final BufferedImage preview = ImageIO.read(new ByteArrayInputStream(streamed));
        Assert.assertEquals(preview.getWidth(), PhotoProcessor.MAX_SMALL_WIDTH,
                "The cropper must be handed the display-sized preview");

        session.clear();
        Assert.assertEquals(view.getCropperImage().getStream().get().readAllBytes().length, 0,
                "No parked token streams empty, never an error");
        Assert.assertEquals(new PendingPhotoView().getCropperImage().getStream().get()
                .readAllBytes().length, 0, "The real seams fail closed without a FacesContext");
    }

    @Test
    public void aStrangerIsRefused() {
        caller = callerFor(Person.Id.newInstance(), false);
        Mockito.when(people.canAccessUserId(ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(false);
        uploadFixture();
        Assert.assertFalse(bean.isUploadPending());
    }

    @Test
    public void aManagerAndAnAdminAreAllowed() {
        caller = callerFor(Person.Id.newInstance(), false);
        Mockito.when(people.canAccessUserId(ArgumentMatchers.any(), ArgumentMatchers.eq(subject.getId())))
                .thenReturn(true);
        uploadFixture();
        Assert.assertTrue(bean.isUploadPending(), "A family manager may edit a managed profile");

        session.clear();
        caller = callerFor(Person.Id.newInstance(), true);
        Mockito.when(people.canAccessUserId(ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(false);
        uploadFixture();
        Assert.assertTrue(bean.isUploadPending(), "A site admin may edit any profile");
    }

    @Test
    public void anonymousAndMissingSubjectsAreRefused() {
        caller = callerFor(null, false);
        uploadFixture();
        Assert.assertFalse(bean.isUploadPending());

        caller = callerFor(Person.Id.newInstance(), true);
        subject = null;
        uploadFixture();
        Assert.assertFalse(bean.isUploadPending());
    }

    @Test
    public void garbageAndOversizedUploadsAreRefused() {
        bean.handleUpload(uploadOf("not an image".getBytes()));
        Assert.assertFalse(bean.isUploadPending());

        final UploadedFile huge = Mockito.mock(UploadedFile.class);
        Mockito.when(huge.getSize()).thenReturn(ProfilePhotoCommands.MAX_UPLOAD_BYTES + 1);
        bean.handleUpload(new FileUploadEvent(Mockito.mock(UIComponent.class), huge, 1));
        Assert.assertFalse(bean.isUploadPending());

        final UploadedFile empty = Mockito.mock(UploadedFile.class);
        Mockito.when(empty.getSize()).thenReturn(0L);
        bean.handleUpload(new FileUploadEvent(Mockito.mock(UIComponent.class), empty, 1));
        Assert.assertFalse(bean.isUploadPending());
    }

    // --- crop ---

    @Test
    public void applyCropStoresAnExact512IntoTheNextFreeSlot() throws Exception {
        uploadFixture();
        Mockito.when(profilePhotos.nextFreeSlot(subject.getId().getValue())).thenReturn(2);
        Mockito.when(profilePhotos.store(ArgumentMatchers.eq(subject.getId().getValue()),
                ArgumentMatchers.eq(2), ArgumentMatchers.any())).thenReturn(true);

        // Preview space is 800x640 (1000x800 capped); this rect maps to 500x500 at full resolution.
        final boolean stored = bean.applyCrop(subject, crop(0, 0, 400, 400), null);
        Assert.assertTrue(stored);
        final ArgumentCaptor<byte[]> jpeg = ArgumentCaptor.forClass(byte[].class);
        Mockito.verify(profilePhotos).store(ArgumentMatchers.eq(subject.getId().getValue()),
                ArgumentMatchers.eq(2), jpeg.capture());
        final BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(jpeg.getValue()));
        Assert.assertEquals(decoded.getWidth(), PhotoProcessor.PROFILE_SIZE);
        Assert.assertEquals(decoded.getHeight(), PhotoProcessor.PROFILE_SIZE);
        Assert.assertFalse(bean.isUploadPending(), "A stored crop consumes the token");
    }

    @Test
    public void applyCropReplacesTheRequestedSlot() {
        uploadFixture();
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(3),
                ArgumentMatchers.any())).thenReturn(true);
        Assert.assertTrue(bean.applyCrop(subject, crop(0, 0, 100, 100), 3));
        Mockito.verify(profilePhotos, Mockito.never()).nextFreeSlot(ArgumentMatchers.anyString());
    }

    @Test
    public void applyCropRefusesWhenEverySlotIsTaken() {
        uploadFixture();
        Mockito.when(profilePhotos.nextFreeSlot(ArgumentMatchers.anyString())).thenReturn(0);
        Assert.assertFalse(bean.applyCrop(subject, crop(0, 0, 100, 100), null));
        Mockito.verify(profilePhotos, Mockito.never()).store(ArgumentMatchers.anyString(),
                ArgumentMatchers.anyInt(), ArgumentMatchers.any());
        Assert.assertTrue(bean.isUploadPending(), "The upload survives so they can pick another slot");
    }

    @Test
    public void applyCropWithoutAnUploadFails() {
        Assert.assertFalse(bean.applyCrop(subject, crop(0, 0, 100, 100), null));
    }

    @Test
    public void applyCropRefusesATokenStagedForSomeoneElse() {
        uploadFixture();
        // Same caller, different subject (an admin editing B after uploading for A).
        caller = callerFor(caller.personId(), true);
        final Person other = new Person();
        Assert.assertFalse(bean.applyCrop(other, crop(0, 0, 100, 100), null));
    }

    @Test
    public void applyCropSurvivesAFailedStore() {
        uploadFixture();
        Mockito.when(profilePhotos.nextFreeSlot(ArgumentMatchers.anyString())).thenReturn(1);
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt(),
                ArgumentMatchers.any())).thenReturn(false);
        Assert.assertFalse(bean.applyCrop(subject, crop(0, 0, 100, 100), null));
        Assert.assertTrue(bean.isUploadPending(), "A store failure must not eat the upload");
    }

    // --- delete / cancel ---

    @Test
    public void deleteSlotDelegatesAndReportsHonestly() {
        Mockito.when(profilePhotos.deleteSlot(subject.getId().getValue(), 2)).thenReturn(true);
        Assert.assertTrue(bean.deleteSlot(subject, 2, "delete"));
        Assert.assertFalse(bean.deleteSlot(subject, 3, "delete"), "An empty slot deletes nothing");

        caller = callerFor(Person.Id.newInstance(), false);
        Assert.assertFalse(bean.deleteSlot(subject, 2, "delete"), "A stranger may not delete");
        Mockito.verify(profilePhotos, Mockito.times(1)).deleteSlot(subject.getId().getValue(), 2);
    }

    /** A phone capitalizes the first letter it types: "Delete" is a confirmation, not a refusal. */
    @Test
    public void deleteSlotAcceptsTheChallengeInAnyCaseAndSpacing() {
        Mockito.when(profilePhotos.deleteSlot(subject.getId().getValue(), 1)).thenReturn(true);
        for (final String typed : new String[] {"delete", "Delete", "DELETE", " delete ", "Delete\n"}) {
            Assert.assertTrue(bean.deleteSlot(subject, 1, typed), "'" + typed + "' should confirm");
        }
        Mockito.verify(profilePhotos, Mockito.times(5)).deleteSlot(subject.getId().getValue(), 1);
    }

    @Test
    public void deleteSlotRefusesAnythingButTheWordWithoutTouchingTheStore() {
        for (final String typed : new String[] {null, "", "  ", "nope", "deleted", "del ete"}) {
            Assert.assertFalse(bean.deleteSlot(subject, 1, typed), "'" + typed + "' must not confirm");
        }
        Mockito.verify(profilePhotos, Mockito.never()).deleteSlot(ArgumentMatchers.anyString(),
                ArgumentMatchers.anyInt());
    }

    @Test
    public void anEmptySlotExplainsItselfNow() {
        final ProfilePhotoCommands.PhotoResult result = bean.deleteSlotFor(caller, subject, 3);
        Assert.assertEquals(result.code(), ProfilePhotoCommands.PhotoResult.EMPTY_SLOT);
        Assert.assertNotNull(result.message(), "The dialog shows this message; null would be a silent no-op");
    }

    @Test
    public void cancelDropsTheParkedBytesImmediately() {
        uploadFixture();
        Assert.assertTrue(bean.isUploadPending());
        bean.cancelUpload();
        Assert.assertFalse(bean.isUploadPending());
        bean.cancelUpload();   // idempotent
    }

    @Test
    public void theCropperStreamsEmptyWhenNothingIsPending() {
        Assert.assertFalse(bean.isUploadPending());
    }

    /** No cropper value means "use the whole photo": the centered max square, not a failure. */
    @Test
    public void applyCropWithoutARectTakesTheCenteredSquare() throws Exception {
        uploadFixture();
        Mockito.when(profilePhotos.nextFreeSlot(ArgumentMatchers.anyString())).thenReturn(1);
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(1),
                ArgumentMatchers.any())).thenReturn(true);
        Assert.assertTrue(bean.applyCrop(subject, null, null));
        final ArgumentCaptor<byte[]> jpeg = ArgumentCaptor.forClass(byte[].class);
        Mockito.verify(profilePhotos).store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(1),
                jpeg.capture());
        Assert.assertEquals(ImageIO.read(new ByteArrayInputStream(jpeg.getValue())).getWidth(),
                PhotoProcessor.PROFILE_SIZE);
    }

    /** The dialog's confirm actions read viewScope state and publish the outcome for oncomplete JS. */
    @Test
    public void confirmActionsReadDialogStateAndPublish() {
        uploadFixture();
        // Long on purpose: EL number literals (the Add button's value="#{0}") land in viewScope as Long.
        viewMap.put("photoCrop", crop(0, 0, 300, 300));
        viewMap.put("photoTargetSlot", 2L);
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(2),
                ArgumentMatchers.any())).thenReturn(true);
        bean.confirmCrop();
        Assert.assertEquals(outcomes, java.util.List.of(true));

        outcomes.clear();
        bean.confirmCrop();
        Assert.assertEquals(outcomes, java.util.List.of(false), "The consumed token cannot confirm twice");

        outcomes.clear();
        uploadFixture();
        viewMap.remove("photoCrop");
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(2),
                ArgumentMatchers.any())).thenReturn(true);
        bean.confirmFullPhoto();
        Assert.assertEquals(outcomes, java.util.List.of(true), "Use-full-photo confirms with no rect");
    }

    /** The scoped seams' real bodies, driven through a mocked FacesContext/PrimeFaces pair. */
    @Test
    public void theRealScopedSeamsWorkWithAMockedContext() {
        try (org.mockito.MockedStatic<jakarta.faces.context.FacesContext> fc =
                    Mockito.mockStatic(jakarta.faces.context.FacesContext.class);
                org.mockito.MockedStatic<org.primefaces.PrimeFaces> pfs =
                    Mockito.mockStatic(org.primefaces.PrimeFaces.class)) {
            final jakarta.faces.context.FacesContext ctx =
                    Mockito.mock(jakarta.faces.context.FacesContext.class, Mockito.RETURNS_DEEP_STUBS);
            fc.when(jakarta.faces.context.FacesContext::getCurrentInstance).thenReturn(ctx);
            final Map<String, Object> sess = new HashMap<>();
            Mockito.when(ctx.getExternalContext().getSessionMap()).thenReturn(sess);
            Mockito.when(ctx.getExternalContext().getRequestParameterMap()).thenReturn(Map.of("bgResult", "x"));
            final org.primefaces.PrimeFaces pf =
                    Mockito.mock(org.primefaces.PrimeFaces.class, Mockito.RETURNS_DEEP_STUBS);
            pfs.when(org.primefaces.PrimeFaces::current).thenReturn(pf);
            Mockito.when(pf.isAjaxRequest()).thenReturn(true);

            final ProfilePhotoCommands bare = new ProfilePhotoCommands();
            bare.sessionPut("k", "v");
            Assert.assertEquals(sess.get("k"), "v");
            bare.sessionPut("k", null);
            Assert.assertFalse(sess.containsKey("k"));
            Assert.assertEquals(bare.requestParam("bgResult"), "x");

            bare.publishOutcome(true);
            Mockito.verify(pf.ajax()).addCallbackParam("cropStored", true);
            bare.publishParam("bgReady", true);
            Mockito.verify(pf.ajax()).addCallbackParam("bgReady", true);
            Mockito.when(pf.isAjaxRequest()).thenReturn(false);
            bare.publishOutcome(false);
            bare.publishParam("bgReady", false);
        }
    }

    /** The real (un-overridden) seams must answer safely when there is no FacesContext at all. */
    @Test
    public void theRealSeamsFailClosedWithoutAFacesContext() throws Exception {
        final ProfilePhotoCommands bare = new ProfilePhotoCommands();
        bare.handleUpload(uploadOf(PhotoFixtures.jpeg(100, 100)));
        Assert.assertFalse(bare.isUploadPending(), "No context means no subject means refused");
        bare.confirmCrop();
        bare.confirmFullPhoto();
        bare.cancelUpload();
        bare.publishOutcome(true);
        bare.publishParam("bgReady", true);
        Assert.assertFalse(bare.bgRemovalEnabled(), "No injected config means the flag reads off");
        Assert.assertNull(bare.requestParam("bgResult"), "No context means no request parameter");
    }

    private static CroppedImage crop(final int left, final int top, final int width, final int height) {
        return new CroppedImage(null, null, left, top, width, height);
    }

    // --- background replacement (the model runs in the browser; the server parks and stores) ---

    /** The browser's finished picture: blue on the left half, red on the right, as Apply posts it. */
    private static String finishedPicture(final int size) {
        final BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                img.setRGB(x, y, x < size / 2 ? 0xFF3366FF : 0xFFFF0000);
            }
        }
        return ProfilePhotoCommands.PNG_DATA_URL + Base64.getEncoder().encodeToString(png(img));
    }

    private static byte[] png(final BufferedImage img) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "png", out);
        } catch (final IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return out.toByteArray();
    }

    private void slotTwoHoldsAPicture() {
        Mockito.when(profilePhotos.currentBytes(subject.getId().getValue(), 2))
                .thenReturn(java.util.Optional.of(SLOT_PICTURE));
    }

    private static final byte[] SLOT_PICTURE = PhotoFixtures.jpeg(512, 512);

    @Test
    public void bgRemovalIsRefusedWhenTheFlagIsOff() {
        slotTwoHoldsAPicture();
        bean.startBgRemoval(subject, 2);
        Assert.assertEquals(params.get("bgReady"), Boolean.FALSE);
        Assert.assertNull(params.get("bgToken"), "nothing parked");
    }

    @Test
    public void bgRemovalParksTheSlotsPictureAndPublishesItsSameOriginUrl() {
        bgFlagOn = true;
        slotTwoHoldsAPicture();
        bean.startBgRemoval(subject, 2);
        Assert.assertEquals(params.get("bgReady"), Boolean.TRUE);
        final String token = (String) params.get("bgToken");
        Assert.assertNotNull(token);
        Assert.assertEquals(params.get("sourceUrl"), "/profile-photos/preview/" + token);
        // What the dialog's script posts back with Apply.
        requestParams.put("bgToken", token);
        final PendingUploads.Pending parked = pendingUploads.peek(token, subject.getId().getValue()).orElseThrow();
        Assert.assertEquals(parked.purpose(), "profileBg");
        Assert.assertEquals(parked.targetId(), subject.getId().getValue() + "#2");
        // The servlet serves previewJpeg; it must be the slot's own picture, untouched, for the canvas to read.
        Assert.assertEquals(parked.previewJpeg(), SLOT_PICTURE);
    }

    @Test
    public void bgRemovalReportsAnEmptySlotAndAStrangerIsRefused() {
        bgFlagOn = true;
        Mockito.when(profilePhotos.currentBytes(subject.getId().getValue(), 1))
                .thenReturn(java.util.Optional.empty());
        bean.startBgRemoval(subject, 1);
        Assert.assertEquals(params.get("bgReady"), Boolean.FALSE, "Empty slot");

        // The stranger HAS a picture, so only the permission check can refuse: an empty slot would also refuse.
        final Person stranger = new Person();
        Mockito.when(profilePhotos.currentBytes(stranger.getId().getValue(), 2))
                .thenReturn(java.util.Optional.of(SLOT_PICTURE));
        bean.startBgRemoval(stranger, 2);
        Assert.assertEquals(params.get("bgReady"), Boolean.FALSE, "Not someone this caller may edit");
        Assert.assertNull(params.get("bgToken"), "nothing parked for them");
        Mockito.verify(profilePhotos, Mockito.never()).currentBytes(stranger.getId().getValue(), 2);
    }

    @Test
    public void applyBackgroundStoresTheBrowsersPictureAsANewVersion() throws Exception {
        bgRemovalParksTheSlotsPictureAndPublishesItsSameOriginUrl();
        requestParams.put("bgResult", finishedPicture(512));
        Mockito.when(profilePhotos.store(ArgumentMatchers.eq(subject.getId().getValue()),
                ArgumentMatchers.eq(2), ArgumentMatchers.any())).thenReturn(true);

        Assert.assertTrue(bean.applyBackground(subject));
        final ArgumentCaptor<byte[]> jpeg = ArgumentCaptor.forClass(byte[].class);
        Mockito.verify(profilePhotos).store(ArgumentMatchers.eq(subject.getId().getValue()),
                ArgumentMatchers.eq(2), jpeg.capture());
        Assert.assertEquals(org.paulsens.trip.media.ImageFormat.detect(jpeg.getValue()).orElseThrow(),
                org.paulsens.trip.media.ImageFormat.JPEG, "Stored as the ordinary JPEG rendition");
        final BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(jpeg.getValue()));
        Assert.assertEquals(decoded.getWidth(), PhotoProcessor.PROFILE_SIZE);
        Assert.assertEquals(decoded.getHeight(), PhotoProcessor.PROFILE_SIZE);
        final int left = decoded.getRGB(50, 256);
        Assert.assertTrue(((left >> 16) & 0xFF) < 0x80 && (left & 0xFF) > 0xC0, "The browser's blue: " + left);
        Assert.assertEquals(params.get("bgApplied"), Boolean.TRUE);
        Assert.assertTrue(pendingUploads.peek(requestParams.get("bgToken"), subject.getId().getValue()).isEmpty(),
                "Applied consumes the token");
    }

    @Test
    public void applyBackgroundRefusesWithoutAParkedPictureOrForSomeoneElse() {
        bgFlagOn = true;
        requestParams.put("bgResult", finishedPicture(64));
        Assert.assertFalse(bean.applyBackground(subject), "No parked picture");

        bgRemovalParksTheSlotsPictureAndPublishesItsSameOriginUrl();
        // Another subject cannot apply a picture parked for someone else (an admin editing two people).
        caller = callerFor(caller.personId(), true);
        Assert.assertFalse(bean.applyBackground(new Person()), "Foreign target refused");
        Assert.assertEquals(params.get("bgApplied"), Boolean.FALSE);
        Mockito.verify(profilePhotos, Mockito.never()).store(ArgumentMatchers.anyString(),
                ArgumentMatchers.anyInt(), ArgumentMatchers.any());
    }

    /**
     * Two tabs: A opens the dialog on slot 2, then B opens it on slot 3. A's Apply (A's picture, A's token) is
     * stored into slot 2, its own, never into slot 3; B's token is still parked, so B may apply too. An Apply that
     * posts no token stores nothing.
     */
    @Test
    public void eachTabsApplyStoresIntoItsOwnSlot() {
        bgRemovalParksTheSlotsPictureAndPublishesItsSameOriginUrl();
        final String tabA = requestParams.get("bgToken");
        Mockito.when(profilePhotos.currentBytes(subject.getId().getValue(), 3))
                .thenReturn(java.util.Optional.of(SLOT_PICTURE));
        bean.startBgRemoval(subject, 3);
        final String tabB = (String) params.get("bgToken");
        Assert.assertNotEquals(tabB, tabA);
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt(),
                ArgumentMatchers.any())).thenReturn(true);
        requestParams.put("bgResult", finishedPicture(64));

        requestParams.remove("bgToken");
        Assert.assertFalse(bean.applyBackground(subject), "No token posted");
        requestParams.put("bgToken", tabA);
        Assert.assertTrue(bean.applyBackground(subject), "Tab A's picture, cut from slot 2");

        Mockito.verify(profilePhotos).store(ArgumentMatchers.eq(subject.getId().getValue()), ArgumentMatchers.eq(2),
                ArgumentMatchers.any());
        Mockito.verify(profilePhotos, Mockito.never()).store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(3),
                ArgumentMatchers.any());
        Assert.assertTrue(pendingUploads.peek(tabB, subject.getId().getValue()).isPresent(), "Tab B may still apply");
    }

    @Test
    public void applyBackgroundRefusesAnythingButAPngDataUrl() {
        bgRemovalParksTheSlotsPictureAndPublishesItsSameOriginUrl();
        final String jpegB64 = Base64.getEncoder().encodeToString(PhotoFixtures.jpeg(64, 64));
        final String[] refused = {
            null,
            "",
            "data:image/jpeg;base64," + jpegB64,
            "https://example.com/picture.png",
            ProfilePhotoCommands.PNG_DATA_URL + "not*base64!",
            ProfilePhotoCommands.PNG_DATA_URL + jpegB64,
        };
        for (final String value : refused) {
            if (value == null) {
                requestParams.remove("bgResult");
            } else {
                requestParams.put("bgResult", value);
            }
            Assert.assertFalse(bean.applyBackground(subject), "Refused: " + value);
            Assert.assertEquals(params.get("bgApplied"), Boolean.FALSE);
        }
        Mockito.verify(profilePhotos, Mockito.never()).store(ArgumentMatchers.anyString(),
                ArgumentMatchers.anyInt(), ArgumentMatchers.any());
        Assert.assertTrue(pendingUploads.peek(requestParams.get("bgToken"), subject.getId().getValue()).isPresent(),
                "A refusal keeps the token: Apply may retry");
    }

    @Test
    public void theFinishedPictureIsCappedBeforeItIsDecoded() {
        final int cap = ProfilePhotoCommands.MAX_BG_RESULT_BYTES;
        final byte[] atCap = new byte[cap];
        System.arraycopy(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}, 0, atCap, 0, 8);
        final String encoded = Base64.getEncoder().encodeToString(atCap);
        Assert.assertNotNull(ProfilePhotoCommands.decodedResult(ProfilePhotoCommands.PNG_DATA_URL + encoded),
                "Exactly at the cap is accepted (as bytes; decoding them is processProfile's job)");
        Assert.assertNull(ProfilePhotoCommands.decodedResult(ProfilePhotoCommands.PNG_DATA_URL + encoded + "AAAA"),
                "Past the cap is refused unread");
    }

    /** A corrupt parked original is a message, not a 500 -- and a flag-off apply refuses. */
    @Test
    public void rejectionPathsRefuseGracefully() {
        final PendingUploads.Pending garbage = pendingUploads.put("garbage".getBytes(),
                new PhotoProcessor.PreviewImage(new byte[] {1}, 10, 10, 10, 10),
                caller.personId().getValue(), "profile", subject.getId().getValue());
        session.put(ProfilePhotoCommands.TOKEN_KEY, garbage.token());
        Mockito.when(profilePhotos.nextFreeSlot(ArgumentMatchers.anyString())).thenReturn(1);
        Assert.assertFalse(bean.applyCrop(subject, null, null), "Corrupt original is rejected");

        bgFlagOn = false;
        Assert.assertFalse(bean.applyBackground(subject), "Flag off refuses apply");
        Assert.assertEquals(params.get("bgApplied"), Boolean.FALSE);
    }

    @Test
    public void aCorruptPngAndAFailedStoreRefuseGracefully() {
        bgRemovalParksTheSlotsPictureAndPublishesItsSameOriginUrl();
        final byte[] corrupt = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2, 3, 4};
        requestParams.put("bgResult", ProfilePhotoCommands.PNG_DATA_URL
                + Base64.getEncoder().encodeToString(corrupt));
        Assert.assertFalse(bean.applyBackground(subject), "A PNG that will not decode must not store");

        requestParams.put("bgResult", finishedPicture(64));
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(2),
                ArgumentMatchers.any())).thenReturn(false);
        Assert.assertFalse(bean.applyBackground(subject), "A failed store reports honestly");
        Assert.assertTrue(pendingUploads.peek(requestParams.get("bgToken"), subject.getId().getValue()).isPresent(),
                "Nothing stored, so the token survives");
    }

    // --- rotation ---

    private void slotHolds(final int slot, final byte[] bytes) {
        Mockito.when(profilePhotos.currentBytes(subject.getId().getValue(), slot))
                .thenReturn(java.util.Optional.ofNullable(bytes));
    }

    @Test
    public void rotatingASlotStoresTheTurnedPictureAsANewVersion() throws Exception {
        slotHolds(2, PhotoFixtures.jpeg(300, 200));
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(2),
                ArgumentMatchers.any())).thenReturn(true);

        Assert.assertTrue(bean.rotate(subject, 2, "right"));

        final ArgumentCaptor<byte[]> jpeg = ArgumentCaptor.forClass(byte[].class);
        Mockito.verify(profilePhotos).store(ArgumentMatchers.eq(subject.getId().getValue()), ArgumentMatchers.eq(2),
                jpeg.capture());
        final BufferedImage turned = ImageIO.read(new ByteArrayInputStream(jpeg.getValue()));
        Assert.assertEquals(turned.getWidth(), 200);
        Assert.assertEquals(turned.getHeight(), 300);
    }

    @Test
    public void rotateForAnswersEveryRefusalWithItsCode() {
        final Caller stranger = callerFor(new Person().getId(), false);
        Assert.assertEquals(bean.rotateFor(stranger, subject, 1,
                org.paulsens.trip.media.QuarterTurn.LEFT).code(), ProfilePhotoCommands.PhotoResult.NOT_ALLOWED);
        slotHolds(1, null);
        Assert.assertEquals(bean.rotateFor(caller, subject, 1, org.paulsens.trip.media.QuarterTurn.LEFT).code(),
                ProfilePhotoCommands.PhotoResult.EMPTY_SLOT);
        Assert.assertEquals(bean.rotateFor(caller, subject, 9, org.paulsens.trip.media.QuarterTurn.LEFT).code(),
                ProfilePhotoCommands.PhotoResult.EMPTY_SLOT, "an out-of-range slot holds nothing");
        slotHolds(1, new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13});
        Assert.assertEquals(bean.rotateFor(caller, subject, 1, org.paulsens.trip.media.QuarterTurn.LEFT).code(),
                ProfilePhotoCommands.PhotoResult.REJECTED);
        slotHolds(1, PhotoFixtures.jpeg(64, 64));
        Assert.assertEquals(bean.rotateFor(caller, subject, 1, org.paulsens.trip.media.QuarterTurn.LEFT).code(),
                ProfilePhotoCommands.PhotoResult.STORE_FAILED, "the mocked store answers false");
    }

    @Test
    public void aSlotAlreadyBeingRotatedIsBusyUntilReleased() {
        slotHolds(1, PhotoFixtures.jpeg(64, 64));
        Mockito.when(profilePhotos.store(ArgumentMatchers.anyString(), ArgumentMatchers.eq(1),
                ArgumentMatchers.any())).thenReturn(true);
        final String key = "profilePics/" + subject.getId().getValue() + "/1";
        Assert.assertTrue(org.paulsens.trip.media.RotationGuard.begin(key));
        try {
            Assert.assertEquals(bean.rotateFor(caller, subject, 1, org.paulsens.trip.media.QuarterTurn.RIGHT)
                    .code(), ProfilePhotoCommands.PhotoResult.BUSY);
        } finally {
            org.paulsens.trip.media.RotationGuard.end(key);
        }
        Assert.assertTrue(bean.rotateFor(caller, subject, 1, org.paulsens.trip.media.QuarterTurn.RIGHT).isOk());
    }

    @Test
    public void thePageActionRefusesAnUnknownDirectionOrAFailedRotation() {
        Assert.assertFalse(bean.rotate(subject, 1, "sideways"));
        slotHolds(1, null);
        Assert.assertFalse(bean.rotate(subject, 1, "left"));
        Mockito.verify(profilePhotos, Mockito.never()).store(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt(),
                ArgumentMatchers.any());
    }

    @Test
    public void aProfilePictureMayComeFromAnyAlbumThePersonChoosingMayOpen() {
        Assert.assertEquals(bean.getAlbumScope(), AlbumPhotoSource.SCOPE_MINE);
        final Caller own = caller;
        caller = callerFor(Person.Id.newInstance(), false);
        Assert.assertNull(bean.getAlbumScope(), "Someone who may not change this picture lists nothing");
        caller = own;
        subject = null;
        Assert.assertNull(bean.getAlbumScope(), "Nobody's profile, no albums");
    }
}
