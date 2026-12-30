package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.ImageFormat;
import org.paulsens.trip.model.MediaItem;

/**
 * An organization's own photos, exposed as {@code #{orgPhotos}}: pictures a person uploads from their device where a
 * page takes an image by its address (a content section's picture, the rich-text editor's image button), kept so
 * they can be used again. They are the second source of the "Choose a Photo" dialog, beside the trip albums, and
 * the only one that is not a trip's.
 *
 * <p><b>Where they live.</b> Each is an ordinary media-library row in slot {@value #SLOT}, owned by the
 * organization whose site the upload came to (site-level on a shared site), with its bytes under that owner's
 * {@code org-photos/} folder. Storing is {@link AlbumLibrary#storeImage}, the tail of an album copy: re-encoded
 * whole as a JPEG, so no camera or location metadata rides along, and served like a copy with or without a bucket.
 *
 * <p><b>Who.</b> ONE predicate, {@link AlbumLibrary#mayAdd}: whoever may already copy album photos into this
 * site's library. It is asked to list, to pick and to upload, so this class widens nobody's reach. Somebody who
 * may edit a section but not add to the library keeps what they had: a typed web address.
 *
 * <p><b>Which.</b> Only the photos of the organization the gate just checked (the site's), never one named by a
 * request; only images; never one kept out of public view. A pick arrives from the browser as a bare media id and
 * every one of those rules is asked again ({@link #offered}).
 *
 * <p><b>A pick is not a copy.</b> The photo is already a library item, so a pick hands back its own address;
 * choosing one photo for ten pages stores it once. (An album photo is copied because its album may hide or remove
 * it later; an organization photo is the library's own.)
 *
 * <p>Not offered to a chat message and not listed to the apps: {@link AlbumChooser} asks this class for the
 * {@code url} use alone, and {@link AlbumPhotoSource}, which the chat and the apps read, knows only trip albums.
 */
@Slf4j
@Named("orgPhotos")
@ApplicationScoped
public class OrgPhotos {

    /** The library slot that holds every organization's own photos; whose each one is, its row's owner says. */
    public static final String SLOT = "org-photos";

    /** The largest file an upload may be; the endpoint's own multipart limit is the same figure. */
    public static final long MAX_UPLOAD_BYTES = 16L * 1024 * 1024;

    /** How many photos the dialog lists, newest first: each tile is a whole picture. */
    static final int MAX_LISTED = 120;

    /** A photo's library title when its file name gives none. */
    static final String DEFAULT_TITLE = "Organization photo";

    /** What a photo's library row says about it: where it came from, and nothing about who uploaded it. */
    static final String DESCRIPTION = "Uploaded to Organization Photos";

    /** The longest title taken from a file name. */
    static final int MAX_TITLE = 80;

    private static final int MEGABYTE = 1024 * 1024;
    private static final String MEMO_KEY = "orgPhotos.photos";

    /** Why an upload made no photo, for a caller that answers each differently (the endpoint's status). */
    public enum Refusal {
        /** The caller may not add to this site's library. */
        NOT_ALLOWED,
        /** The file is over {@link #MAX_UPLOAD_BYTES}. */
        TOO_LARGE,
        /** No file, or one that is not a picture this site takes. */
        NOT_A_PICTURE,
        /** A picture, but one that cannot be read or made to fit. */
        REJECTED,
        /** The store or the library row failed. */
        NOT_STORED
    }

    /** One listed photo: the media row's id (what a pick sends back), its address for a tile, and its title. */
    public record Photo(String id, String url, String label) {
    }

    /**
     * How an upload went: the library item and its address as a field can store it, or why there is neither
     * ({@code refusal} and the sentence to show).
     */
    public record Upload(MediaItem item, String url, Refusal refusal, String message) {

        static Upload refused(final Refusal refusal, final String message) {
            return new Upload(null, null, refusal, message);
        }
    }

    @Inject
    private AlbumLibrary library;

    void wireForTest(final AlbumLibrary albumLibrary) {
        this.library = albumLibrary;
    }

    // ------------------------------------------------------------------ what a page asks

    /** Whether the signed-in person is offered organization photos here, to choose and to add: the one gate. */
    public boolean isOffered() {
        return library.mayAdd(caller());
    }

    /** Whether {@code caller} may add a photo here: the upload servlet asks before it reads a byte of the file. */
    public boolean mayUpload(final Caller caller) {
        return library.mayAdd(caller);
    }

    /** Whether a slot name is this slot's ({@link MediaCommands#slotName}): its photos are never listed by slot. */
    public static boolean isSlot(final String slot) {
        return SLOT.equalsIgnoreCase(MediaCommands.slotName(slot));
    }

    /** The photos the dialog lists for the signed-in person; empty for anybody the gate refuses. */
    public List<Photo> getPhotos() {
        return RequestMemo.get(MEMO_KEY, () -> photosFor(caller()));
    }

    // ------------------------------------------------------------------ the rules, caller explicit

    /** {@link #getPhotos} for an explicit caller: this site's owner's photos, newest first. */
    public List<Photo> photosFor(final Caller caller) {
        if (!library.mayAdd(caller)) {
            return List.of();
        }
        final String owner = library.siteOrgId();
        return slotRows().stream()
                .filter(item -> isOfferable(item, owner))
                .sorted(Comparator.comparing(MediaItem::getUploaded, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(MAX_LISTED)
                .map(item -> new Photo(item.getId(), library.drawUrlOf(item), labelOf(item)))
                .toList();
    }

    /**
     * The row behind a pick, when {@code caller} may use it here: an organization photo of THIS site's owner, an
     * image, not kept out of public view, asked by somebody the gate admits. Empty for anything else, without
     * saying which rule refused: the id came from a browser.
     */
    public Optional<MediaItem> offered(final Caller caller, final String mediaId) {
        if (mediaId == null || mediaId.isBlank() || !library.mayAdd(caller)) {
            return Optional.empty();
        }
        final String owner = library.siteOrgId();
        return itemOf(mediaId).filter(item -> isOfferable(item, owner));
    }

    /**
     * Adds a picture from a person's device to this site's owner's photos. {@code origin} is the origin of the
     * request in hand, which makes the answer's address absolute where this webapp serves the picture itself.
     */
    public Upload upload(final Caller caller, final byte[] bytes, final String fileName, final String origin) {
        if (!library.mayAdd(caller)) {
            return Upload.refused(Refusal.NOT_ALLOWED, Text.get("feedback.albumLibrary.gate"));
        }
        if (bytes == null || bytes.length == 0) {
            return Upload.refused(Refusal.NOT_A_PICTURE, Text.get("server.uploads.noFile"));
        }
        if (bytes.length > MAX_UPLOAD_BYTES) {
            return Upload.refused(Refusal.TOO_LARGE, tooLarge());
        }
        if (ImageFormat.detect(bytes).isEmpty()) {
            return Upload.refused(Refusal.NOT_A_PICTURE, Text.get("server.photos.notAnImage"));
        }
        final AlbumLibrary.Copied stored = library.storeImage(caller, bytes, new AlbumLibrary.Shelf(
                AlbumLibrary.ORG_PHOTOS_FOLDER, SLOT, titleOf(fileName), DESCRIPTION,
                "Uploaded an organization photo as "));
        if (stored.item() == null) {
            return Upload.refused(stored.rejected() ? Refusal.REJECTED : Refusal.NOT_STORED, stored.refusal());
        }
        return new Upload(stored.item(), library.addressOf(stored.item(), origin), null, null);
    }

    /** The sentence for a file over the limit, which the endpoint also says when the container refused it. */
    public static String tooLarge() {
        return Text.get("feedback.photoUploadBean.tooLarge.photo", MAX_UPLOAD_BYTES / MEGABYTE);
    }

    // ------------------------------------------------------------------ the dialog

    /**
     * The dialog's pick of an organization photo: its own address is reported as {@code albumUrl}, beside
     * {@code albumPicked}, for the page to put in its field. Nothing is copied.
     */
    public void pick(final String mediaId) {
        final Optional<MediaItem> photo = offered(caller(), mediaId);
        if (photo.isEmpty()) {
            PageFeedback.error(Text.get("feedback.orgPhotos.notAvailable"));
            publish("albumPicked", false);
            return;
        }
        publish("albumUrl", library.addressOf(photo.get()));
        publish("albumPicked", true);
    }

    /** What the page says once a photo uploaded from the dialog's Upload tab is in its field. */
    public void sayUploaded() {
        if (isOffered()) {
            PageFeedback.info(Text.get("feedback.orgPhotos.uploaded"));
        }
    }

    // ------------------------------------------------------------------ helpers and seams

    private static boolean isOfferable(final MediaItem item, final String owner) {
        return SLOT.equals(item.getSlot()) && Objects.equals(item.getOrgId(), owner) && !item.getHidden()
                && item.getContentType() != null && item.getContentType().startsWith("image/");
    }

    private static String labelOf(final MediaItem item) {
        return item.getTitle() == null || item.getTitle().isBlank() ? Text.get("common.photo") : item.getTitle();
    }

    /**
     * A library title from the name of the file a person chose: its base name without the folder or the
     * extension, as plain words, cut to {@value #MAX_TITLE} characters. An admin may rename it.
     */
    static String titleOf(final String fileName) {
        if (fileName == null) {
            return DEFAULT_TITLE;
        }
        final String base = fileName.substring(Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\')) + 1);
        final int dot = base.lastIndexOf('.');
        final String words = (dot > 0 ? base.substring(0, dot) : base)
                .replaceAll("[^\\p{L}\\p{N} ._'-]", " ").replaceAll("\\s+", " ")
                .replaceAll("^[ ._'-]+", "").replaceAll("[ ._'-]+$", "");
        if (words.isEmpty()) {
            return DEFAULT_TITLE;
        }
        return words.length() <= MAX_TITLE ? words : words.substring(0, MAX_TITLE).trim();
    }

    /** Seam: who is asking, on a page. */
    protected Caller caller() {
        return Caller.bound();
    }

    /** Seam: every organization's rows in the slot, from the cache (a listing; each is filtered by its owner). */
    protected List<MediaItem> slotRows() {
        try {
            return DAO.getInstance().getMediaInSlot(SLOT, Cached.YES);
        } catch (final RuntimeException ex) {
            // The dialog must still open, with its other sources, when the library cannot be read.
            log.error("Unable to list the organization photos", ex);
            return List.of();
        }
    }

    /** Seam: one media row by id. */
    protected Optional<MediaItem> itemOf(final String mediaId) {
        try {
            return DAO.getInstance().getMedia(mediaId, Cached.YES);
        } catch (final RuntimeException ex) {
            log.error("Unable to look up organization photo " + mediaId, ex);
            return Optional.empty();
        }
    }

    /** Seam: one ajax callback param for the page. */
    protected void publish(final String name, final Object value) {
        PageFeedback.callbackParam(name, value);
    }
}
