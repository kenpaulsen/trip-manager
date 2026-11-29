package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.ImageFormat;
import org.paulsens.trip.media.PendingUploads;
import org.paulsens.trip.media.PhotoProcessor;
import org.paulsens.trip.media.PhotoRejectedException;
import org.paulsens.trip.media.QuarterTurn;
import org.paulsens.trip.media.RotationGuard;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.ScopeUtil;
import org.primefaces.model.CroppedImage;

/**
 * The profile-picture editor's backing bean, exposed as {@code #{profilePhotoEdit}}: the profile side of the
 * shared upload+crop dialog ({@link PhotoUploadBean} carries the dialog contract and the token flow), plus
 * the crop/delete actions and the background-replacement flow behind the dialog on
 * {@code account/person.xhtml}.
 *
 * <p>Authorization is per-call, the same rule as the page itself: yourself, someone whose profile you manage
 * ({@code managedUsers}), or a site admin. The upload listener cannot receive extra EL arguments, so the
 * SUBJECT (whose profile is being edited) is read from the page's {@code viewScope.person} -- the value the
 * page already resolved through {@code people.getSubject}.
 */
@Slf4j
@Named("profilePhotoEdit")
@ApplicationScoped
public class ProfilePhotoCommands extends PhotoUploadBean {

    /** What a pending profile upload is marked as, so a chat token cannot be finalized as a profile photo. */
    static final String PURPOSE = "profile";

    /** The background-removal dialog's own token key + purpose (its pending entry is the slot's picture). */
    static final String BG_TOKEN_KEY = "profileBgCutoutToken";
    public static final String BG_PURPOSE = "profileBg";

    /** The request parameter Apply posts the finished picture in, and its one accepted shape. */
    static final String BG_RESULT_PARAM = "bgResult";
    /** The request parameter naming the token of the picture the browser cut out (see applyBackground). */
    static final String BG_TOKEN_PARAM = "bgToken";
    static final String PNG_DATA_URL = "data:image/png;base64,";

    /**
     * The largest finished picture accepted. A 512-square RGBA raster is 1 MiB and a PNG of a photo is usually
     * well under that; the cap keeps the base64 post under Tomcat's 2 MB {@code maxPostSize} with room for the
     * rest of the page's form.
     */
    static final int MAX_BG_RESULT_BYTES = 1_200_000;

    @Inject
    private PersonCommands people;

    @Inject
    private ProfilePhotos profilePhotos;

    @Inject
    private ConfigCommands config;

    @Override
    protected String purpose() {
        return PURPOSE;
    }

    @Override
    protected String targetId() {
        final Person subject = subject();
        return (subject == null || subject.getId() == null) ? null : subject.getId().getValue();
    }

    @Override
    protected String noun() {
        return "photo";
    }

    @Override
    protected UploadGate authorization() {
        return mayEdit(caller(), subject()) ? UploadGate.allow()
                : UploadGate.deny(Text.get("feedback.profilePhotoCommands.notAllowed"));
    }

    /**
     * A profile picture may be picked from any album the person choosing may open: a person belongs to no one
     * organization, and the photo of them is as likely in one trip's album as another's.
     */
    @Override
    protected String albumScope() {
        return targetId() == null ? null : AlbumPhotoSource.SCOPE_MINE;
    }

    /**
     * The shared dialog's Crop action: reads the dialog-local state -- the page's
     * {@code viewScope.photoTargetSlot} beside the cropper's rectangle -- and reports the outcome to the
     * dialog's {@code oncomplete} JS via the {@code cropStored} callback param, which is what closes the
     * dialog only on success.
     */
    @Override
    protected void confirm(final CroppedImage crop) {
        publishOutcome(applyCrop(subject(), crop, targetSlot()));
    }

    /**
     * Why a store or delete was refused, in a vocabulary the REST edge maps onto statuses. {@code null} when
     * the operation succeeded; the message is the same text the page growls.
     */
    public record PhotoResult(String code, String message, int slot) {

        public static final String NOT_ALLOWED = "not_allowed";
        public static final String NO_FREE_SLOT = "no_free_slot";
        public static final String REJECTED = "rejected";
        public static final String STORE_FAILED = "store";
        public static final String EMPTY_SLOT = "empty_slot";
        public static final String BAD_DIRECTION = "bad_direction";
        public static final String BUSY = "busy";

        static PhotoResult ok(final int slot) {
            return new PhotoResult(null, null, slot);
        }

        static PhotoResult refused(final String code, final String message) {
            return new PhotoResult(code, message, 0);
        }

        public boolean isOk() {
            return code == null;
        }
    }

    /**
     * Applies the confirmed crop: coordinates arrive in preview-pixel space (the image the cropper showed),
     * are scaled to the full-resolution space, forced square, and re-cropped from the ORIGINAL bytes.
     *
     * @param subject    whose profile (the page's {@code viewScope.person})
     * @param crop       the cropper's submitted value
     * @param targetSlot the slot to replace, or null/0 to take the next free slot
     * @return true when stored; false leaves the dialog open with a message explaining why.
     */
    public boolean applyCrop(final Person subject, final CroppedImage crop, final Integer targetSlot) {
        if (!mayEdit(caller(), subject)) {
            error(Text.get("feedback.profilePhotoCommands.notAllowed"));
            return false;
        }
        final Optional<PendingUploads.Pending> claimed = claim(subject.getId().getValue());
        if (claimed.isEmpty()) {
            return false;
        }
        final PendingUploads.Pending pending = claimed.get();
        final PhotoResult result =
                storeFor(caller(), subject, pending.original(), scaledRect(crop, pending), targetSlot);
        if (!result.isOk()) {
            error(result.message());
            return false;
        }
        finish(pending);
        info(Text.get("feedback.profilePhotoCommands.saved", result.slot()));
        return true;
    }

    /**
     * The store step on its own, for a caller that already holds the bytes (the REST upload endpoint; the
     * page reaches it through {@link #applyCrop} after claiming its parked upload): authorization, slot
     * choice, the square profile rendition, the store, the audit record. Reports through the returned
     * {@link PhotoResult} only -- no growl, so an edge without a page is not talking to nobody.
     *
     * @param who        the caller, explicit because the REST edge resolves its own
     * @param subject    whose profile
     * @param original   the uploaded bytes, untouched
     * @param rect       the crop in source-pixel space, or null for the whole image (forced square either way)
     * @param targetSlot the slot to replace, or null/0 to take the next free slot
     */
    public PhotoResult storeFor(final Caller who, final Person subject, final byte[] original,
            final PhotoProcessor.CropRect rect, final Integer targetSlot) {
        if (!mayEdit(who, subject)) {
            return PhotoResult.refused(PhotoResult.NOT_ALLOWED,
                    Text.get("feedback.profilePhotoCommands.notAllowed"));
        }
        final int slot = (targetSlot == null || targetSlot < 1)
                ? profilePhotos.nextFreeSlot(subject.getId().getValue()) : targetSlot;
        if (slot < 1 || slot > ProfilePhotos.MAX_SLOTS) {
            return PhotoResult.refused(PhotoResult.NO_FREE_SLOT,
                    Text.get("feedback.profilePhotoCommands.noFreeSlot", ProfilePhotos.MAX_SLOTS));
        }
        final byte[] jpeg;
        try {
            jpeg = processor.processProfile(original, rect);
        } catch (final PhotoRejectedException ex) {
            return PhotoResult.refused(PhotoResult.REJECTED,
                    Text.get("feedback.photoUploadBean.rejected.photo", ex.getMessage()));
        }
        if (!profilePhotos.store(subject.getId().getValue(), slot, jpeg)) {
            return PhotoResult.refused(PhotoResult.STORE_FAILED,
                    Text.get("feedback.albumLibrary.notStored"));
        }
        audit(who, "Profile picture stored", subject, slot);
        return PhotoResult.ok(slot);
    }

    /** The word the delete dialog asks for; see {@link #isDeleteConfirmed}. */
    static final String DELETE_CHALLENGE = "delete";

    /**
     * The typed-"delete" dialog's action. The challenge is checked HERE, server-side, so a re-enabled button
     * cannot bypass it. The outcome goes to the dialog as the {@code photoDeleted} callback param: only a
     * delete closes it, and a refusal stays open with its reason showing IN the dialog (a growl renders
     * under a modal dialog's overlay, where nobody can see it).
     *
     * @return true when the picture was deleted.
     */
    public boolean deleteSlot(final Person subject, final int slot, final String challenge) {
        final boolean deleted = deleteConfirmed(subject, slot, challenge);
        publishParam("photoDeleted", deleted);
        return deleted;
    }

    private boolean deleteConfirmed(final Person subject, final int slot, final String challenge) {
        if (!isDeleteConfirmed(challenge)) {
            error(Text.get("feedback.profilePhotoCommands.typeDelete"));
            return false;
        }
        final PhotoResult result = deleteSlotFor(caller(), subject, slot);
        if (!result.isOk()) {
            error(result.message());
            return false;
        }
        info(Text.get("feedback.profilePhotoCommands.deleted", slot));
        return true;
    }

    /**
     * Case and surrounding space do not matter, as on the trip-delete dialog: a phone's keyboard capitalizes
     * the first letter of a text box, so an exact match refused "Delete" (and the refusal was never shown,
     * so the dialog just closed and nothing happened -- reported from production 2026-09-26).
     */
    static boolean isDeleteConfirmed(final String challenge) {
        return challenge != null && DELETE_CHALLENGE.equalsIgnoreCase(challenge.trim());
    }

    /** {@link #deleteSlot} with the caller explicit and the outcome returned rather than growled. */
    public PhotoResult deleteSlotFor(final Caller who, final Person subject, final int slot) {
        if (!mayEdit(who, subject)) {
            return PhotoResult.refused(PhotoResult.NOT_ALLOWED,
                    Text.get("feedback.profilePhotoCommands.notAllowed"));
        }
        if (!profilePhotos.deleteSlot(subject.getId().getValue(), slot)) {
            // The dialog offers only occupied slots, but a page can be stale (another tab, a family manager).
            return PhotoResult.refused(PhotoResult.EMPTY_SLOT,
                    Text.get("feedback.profilePhotoCommands.alreadyRemoved"));
        }
        audit(who, "Profile picture deleted", subject, slot);
        return PhotoResult.ok(slot);
    }

    /**
     * The slot menu's "Rotate left" / "Rotate right": turns the slot's picture a quarter and growls the
     * outcome. {@code direction} is {@code "left"} or {@code "right"}.
     *
     * @return true when rotated.
     */
    public boolean rotate(final Person subject, final int slot, final String direction) {
        final PhotoResult result = QuarterTurn.parse(direction)
                .map(turn -> rotateFor(caller(), subject, slot, turn))
                .orElseGet(ProfilePhotoCommands::badDirection);
        if (!result.isOk()) {
            error(result.message());
            return false;
        }
        info(Text.get("feedback.profilePhotoCommands.rotated", slot));
        return true;
    }

    private static PhotoResult badDirection() {
        return PhotoResult.refused(PhotoResult.BAD_DIRECTION, Text.get("feedback.photo.badRotation"));
    }

    /**
     * Turns one slot's picture a quarter, with the caller explicit and the outcome returned (the REST edge).
     * The turned picture is stored like any replacement -- a NEW versioned key in the same slot, the old one
     * deleted and invalidated -- so every cache sees a new URL and the selection is untouched. A second
     * rotation of the same slot while one is running is refused as BUSY rather than racing it.
     */
    public PhotoResult rotateFor(final Caller who, final Person subject, final int slot, final QuarterTurn turn) {
        if (!mayEdit(who, subject)) {
            return PhotoResult.refused(PhotoResult.NOT_ALLOWED,
                    Text.get("feedback.profilePhotoCommands.notAllowed"));
        }
        final String personId = subject.getId().getValue();
        final String guardKey = ProfilePhotos.PREFIX + personId + "/" + slot;
        if (!RotationGuard.begin(guardKey)) {
            return PhotoResult.refused(PhotoResult.BUSY,
                    Text.get("feedback.profilePhotoCommands.rotationBusy"));
        }
        try {
            return rotateGuarded(who, subject, slot, turn);
        } finally {
            RotationGuard.end(guardKey);
        }
    }

    private PhotoResult rotateGuarded(final Caller who, final Person subject, final int slot,
            final QuarterTurn turn) {
        final String personId = subject.getId().getValue();
        final Optional<byte[]> current = (slot < 1 || slot > ProfilePhotos.MAX_SLOTS)
                ? Optional.empty() : profilePhotos.currentBytes(personId, slot);
        if (current.isEmpty()) {
            return PhotoResult.refused(PhotoResult.EMPTY_SLOT,
                    Text.get("feedback.profilePhotoCommands.rotationGone"));
        }
        final byte[] jpeg;
        try {
            jpeg = processor.rotate(current.get(), turn).bytes();
        } catch (final PhotoRejectedException ex) {
            return PhotoResult.refused(PhotoResult.REJECTED,
                    Text.get("feedback.photoUploadBean.rejected.photo", ex.getMessage()));
        }
        if (!profilePhotos.store(personId, slot, jpeg)) {
            return PhotoResult.refused(PhotoResult.STORE_FAILED,
                    Text.get("feedback.albumLibrary.notStored"));
        }
        audit(who, "Profile picture rotated " + turn.name().toLowerCase(Locale.ROOT), subject, slot);
        return PhotoResult.ok(slot);
    }

    /** EL number literals land in viewScope as Long, setPropertyActionListener values as Integer -- accept both. */
    private Integer targetSlot() {
        final Number slot = viewMap("photoTargetSlot");
        return slot == null ? null : slot.intValue();
    }

    /**
     * Background removal, step 1 (flag-gated by {@code profile.bgRemoval.enabled}): parks the slot's CURRENT
     * picture behind a token and publishes {@code sourceUrl}, where the dialog's script reads it. The model runs
     * in the visitor's browser ({@code resources/trip-js/bgRemove.js} in the pages repo), never here. The
     * picture is re-served from this site, not from the media CDN, because the script draws it into a canvas
     * and reads it back: a cross-origin image taints the canvas, and a tainted canvas cannot be read.
     *
     * <p>Until 2026-11-29 this step ran U^2-Net under the onnxruntime Java jar here: 93 MB in the WAR, ~283 MiB
     * of native memory per session, and the headroom guard, idle reaper and dedicated thread that memory
     * needed on a single task with an OOM history (medjugorje#186).
     */
    public void startBgRemoval(final Person subject, final int slot) {
        if (!mayEdit(caller(), subject) || !bgRemovalEnabled()) {
            error(Text.get("feedback.profilePhotoCommands.backgroundUnavailable"));
            publishParam("bgReady", false);
            return;
        }
        final Optional<byte[]> current = profilePhotos.currentBytes(subject.getId().getValue(), slot);
        if (current.isEmpty()) {
            error(Text.get("feedback.profilePhotoCommands.noPicture"));
            publishParam("bgReady", false);
            return;
        }
        final PhotoProcessor.PreviewImage preview = new PhotoProcessor.PreviewImage(current.get(),
                PhotoProcessor.PROFILE_SIZE, PhotoProcessor.PROFILE_SIZE,
                PhotoProcessor.PROFILE_SIZE, PhotoProcessor.PROFILE_SIZE);
        final PendingUploads.Pending pending = pendingUploads().put(current.get(), preview,
                callerId(), BG_PURPOSE, subject.getId().getValue() + "#" + slot);
        sessionPut(BG_TOKEN_KEY, pending.token());
        publishParam("bgReady", true);
        publishParam("bgToken", pending.token());
        publishParam("sourceUrl", contextPath() + "/profile-photos/preview/" + pending.token());
    }

    /**
     * Background removal, step 2: the browser's finished picture (the cutout already painted over the chosen
     * color) arrives as a PNG data URL in the request parameter {@value #BG_RESULT_PARAM}, and is stored as a NEW
     * versioned key in the slot the token was minted for -- the original object is replaced only here, on
     * explicit confirm. It is read from the request, never bound into the view: half a megabyte in viewScope
     * would ride the session.
     *
     * <p>Nothing new is trusted. The bytes are a picture this caller could have uploaded to this slot anyway,
     * and they take the ordinary profile path ({@link PhotoProcessor#processProfile}, under the decode budget),
     * which re-squares, re-scales and re-encodes them. PNG rather than JPEG from the browser, so the stored
     * picture is encoded once, as before.
     *
     * <p>Apply also posts the token its picture was cut from ({@value #BG_TOKEN_PARAM}), and anything but the
     * session's latest token is refused. The session holds ONE token, so after a second tab opened the dialog on
     * another slot, the first tab's picture would otherwise be stored into that other slot, deleting its
     * previous version.
     */
    public boolean applyBackground(final Person subject) {
        if (!mayEdit(caller(), subject) || !bgRemovalEnabled()) {
            error(Text.get("feedback.profilePhotoCommands.backgroundUnavailable"));
            publishParam("bgApplied", false);
            return false;
        }
        final String token = sessionGet(BG_TOKEN_KEY);
        final Optional<PendingUploads.Pending> found = (token == null || !token.equals(requestParam(BG_TOKEN_PARAM)))
                ? Optional.empty() : pendingUploads().peek(token, callerId());
        final String targetPrefix = subject.getId().getValue() + "#";
        if (found.isEmpty() || !BG_PURPOSE.equals(found.get().purpose())
                || !found.get().targetId().startsWith(targetPrefix)) {
            error(Text.get("feedback.profilePhotoCommands.previewExpired"));
            publishParam("bgApplied", false);
            return false;
        }
        final PendingUploads.Pending pending = found.get();
        final byte[] png = decodedResult(requestParam(BG_RESULT_PARAM));
        if (png == null) {
            error(Text.get("feedback.profilePhotoCommands.backgroundResultInvalid"));
            publishParam("bgApplied", false);
            return false;
        }
        final int slot = Integer.parseInt(pending.targetId().substring(targetPrefix.length()));
        final byte[] jpeg;
        try {
            jpeg = processor.processProfile(png, null);
        } catch (final PhotoRejectedException ex) {
            error(Text.get("feedback.photoUploadBean.rejected.photo", ex.getMessage()));
            publishParam("bgApplied", false);
            return false;
        }
        if (!profilePhotos.store(subject.getId().getValue(), slot, jpeg)) {
            error(Text.get("feedback.tripPictureCommands.notStored"));
            publishParam("bgApplied", false);
            return false;
        }
        pendingUploads().consume(pending.token());
        sessionPut(BG_TOKEN_KEY, null);
        audit(caller(), "Profile picture background replaced", subject, slot);
        info(Text.get("feedback.profilePhotoCommands.backgroundReplaced", slot));
        publishParam("bgApplied", true);
        return true;
    }

    /**
     * The PNG inside a {@code data:image/png;base64,} URL, or null for anything else: another scheme or type,
     * broken base64, bytes that are not a PNG, or more than {@link #MAX_BG_RESULT_BYTES}. The length is checked
     * BEFORE decoding, so an oversized post costs no second copy.
     */
    static byte[] decodedResult(final String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith(PNG_DATA_URL)) {
            return null;
        }
        final String body = dataUrl.substring(PNG_DATA_URL.length());
        if (body.length() > (MAX_BG_RESULT_BYTES + 2) / 3 * 4) {
            return null;
        }
        final byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(body);
        } catch (final IllegalArgumentException ex) {
            return null;
        }
        return ImageFormat.detect(bytes).filter(ImageFormat.PNG::equals).isPresent() ? bytes : null;
    }

    /**
     * Yourself, someone you manage, or a site admin -- the same rule the page enforces for its fields.
     * Public with the caller explicit so the REST edge asks the one rule rather than restating it.
     */
    public boolean mayEdit(final Caller who, final Person subject) {
        if (subject == null || subject.getId() == null || who == null || !who.isAuthenticated()) {
            return false;
        }
        if (who.isSiteAdmin() || subject.getId().equals(who.personId())) {
            return true;
        }
        return people.canAccessUserId(people.getPerson(who.personId()), subject.getId());
    }

    /** Seam: the page's subject ({@code viewScope.person}); tests override. */
    protected Person subject() {
        return ScopeUtil.getInstance().getViewMap("person");
    }

    /** Seam: one request parameter (the dialog's plain {@code bgResult} and {@code bgToken} inputs); tests override. */
    protected String requestParam(final String name) {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        return ctx == null ? null : ctx.getExternalContext().getRequestParameterMap().get(name);
    }

    /** Seam: the feature flag ({@code KnownSettings.PROFILE_BG_REMOVAL_ENABLED}); tests override. */
    protected boolean bgRemovalEnabled() {
        return config != null && config.getBoolean(KnownSettings.PROFILE_BG_REMOVAL_ENABLED);
    }

    private void audit(final Caller who, final String what, final Person subject, final int slot) {
        // No owning organization: a Person is global, so the record stays with the site it was made on.
        AuditCommands.media("profilePics/" + subject.getId().getValue(), null,
                what + " (slot " + slot + ") for " + subject.getPreferredName(), who.auditActor());
    }
}
