package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.Optional;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.PendingUploads;
import org.paulsens.trip.util.Util;
import org.primefaces.model.CroppedImage;

/**
 * The store side of the shared upload+crop dialog ({@link PhotoUploadBean} carries the contract and the token
 * flow), exposed as {@code #{storePhotoUpload}}: the product editor's "Add picture". The confirmed crop becomes a
 * product picture through {@link StorePictureCommands#add}, which owns the storage and the row write.
 *
 * <p><b>The page's part.</b> The editor keeps two scalars in its view, {@value #ORG_VIEW_KEY} and
 * {@value #PRODUCT_VIEW_KEY} (the organization and the SAVED product the dialog adds to; a new product is saved
 * once before it takes a picture), and may keep the description typed for the next picture in
 * {@value #ALT_VIEW_KEY}. Both the target of a parked upload and the authorization read those same two keys, so
 * neither can be about a different product than the other, and the gate itself is asked of the organization they
 * name ({@code StoreAccess.canManageItems}), never taken from the dialog being open. The dialog is mounted with
 * {@code cropAspectSquare} true: every product picture is square.
 */
@Named("storePhotoUpload")
@ApplicationScoped
public class StorePictureUploadBean extends PhotoUploadBean {

    /** What a pending upload is marked as, so a token minted by another dialog cannot become a product picture. */
    static final String PURPOSE = "storePicture";

    /** ViewScope keys the product editor sets: whose store, and which saved product. */
    static final String ORG_VIEW_KEY = "storeOrgId";
    static final String PRODUCT_VIEW_KEY = "storeProductId";

    /** ViewScope key of the description typed for the NEXT upload; cleared once a picture takes it. */
    static final String ALT_VIEW_KEY = "storePicAlt";

    @Inject
    private StoreAccess access;

    @Inject
    private StorePictureCommands pictures;

    void setCollaboratorsForTest(final StoreAccess storeAccess, final StorePictureCommands storePictures) {
        this.access = storeAccess;
        this.pictures = storePictures;
    }

    @Override
    protected String purpose() {
        return PURPOSE;
    }

    @Override
    protected String noun() {
        return "picture";
    }

    /** {@code {orgId}/{productId}}; null while the page names no saved product, which {@link #claim} refuses. */
    @Override
    protected String targetId() {
        final String orgId = viewText(ORG_VIEW_KEY);
        final String productId = viewText(PRODUCT_VIEW_KEY);
        return (orgId == null || productId == null) ? null : orgId + "/" + productId;
    }

    @Override
    protected UploadGate authorization() {
        return (targetId() != null && access.canManageItems(viewText(ORG_VIEW_KEY))) ? UploadGate.allow()
                : UploadGate.deny(Text.get("feedback.storeProducts.notAllowed"));
    }

    @Override
    protected String limit() {
        return pictures.isFull(viewText(ORG_VIEW_KEY), viewText(PRODUCT_VIEW_KEY))
                ? StorePictureCommands.limitReached() : null;
    }

    /** The dialog's title. */
    public String getDialogHeader() {
        return Text.get("feedback.storePictures.dialogHeader");
    }

    /**
     * The dialog's Save (or Use Full Photo): the parked ORIGINAL is cut square at the confirmed rectangle and
     * added with the description typed for it. A small picture's warning is published as {@code picWarn} for the
     * page to show once the dialog has closed.
     */
    @Override
    protected void confirm(final CroppedImage crop) {
        final Optional<PendingUploads.Pending> claimed = claim();
        if (claimed.isEmpty()) {
            publishOutcome(false);
            return;
        }
        final PendingUploads.Pending pending = claimed.get();
        final StorePictureCommands.Added added = pictures.add(viewText(ORG_VIEW_KEY), viewText(PRODUCT_VIEW_KEY),
                pending.original(), scaledRect(crop, pending), viewText(ALT_VIEW_KEY));
        if (added.isOk()) {
            finish(pending);
            viewRemove(ALT_VIEW_KEY);
            info(Text.get("feedback.tripPictureCommands.added", 1));
            if (added.warning() != null) {
                warn(added.warning());
                publishParam("picWarn", added.warning());
            }
        } else {
            error(added.refusal());
        }
        publishOutcome(added.isOk());
    }

    /** A view scalar as trimmed text; null for none or blank. */
    private String viewText(final String key) {
        final Object value = viewMap(key);
        return Util.trimToNull(value == null ? null : value.toString());
    }
}
