package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.LocalObjectStore;
import org.paulsens.trip.media.PhotoProcessor;
import org.paulsens.trip.media.PhotoRejectedException;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.MediaItem;

/**
 * Album photos COPIED into the media library, exposed as {@code #{albumLibrary}}: the "Choose from Albums" source
 * of the library page itself (several photos at once) and of every place that takes an image by URL (a content
 * section's picture, the rich-text editor's image button), which get one photo copied in and its URL handed back.
 * A library item is what those places can already use, and what the Trip Page and Appearance backgrounds already
 * pick from, so one copy path serves all of them.
 *
 * <p><b>A copy, kept whole.</b> The photo keeps its own shape (nothing here knows the shape its user wants), is
 * re-encoded as a JPEG no wider than {@value #MAX_WIDTH} pixels (a fresh encode, so the camera's and the phone's
 * metadata, GPS included, do not ride along) and stored under the owner's {@code album-photos/} folder, which only
 * this class writes. The library keeps its own copy: hiding or removing the photo in its album later changes
 * nothing here, which is what a page that shows it needs.
 *
 * <p><b>Which photos</b> is {@link AlbumPhotoSource}'s question, asked in {@link AlbumPhotoSource#SCOPE_SITE}: the
 * albums of the trips the site this request came to serves, that this person may open, minus anything kept out
 * of public view. <b>Who may copy</b> ({@link #mayAdd}): whoever may add to this site's library (its media
 * admins), an editor of its content, or an admin of its organization.
 *
 * <p><b>A picture from a device</b> takes the same path from the re-encode on ({@link #storeImage}): the
 * organization's own photos ({@link OrgPhotos}) are stored, listed and served exactly as a copy is, under the
 * sibling folder {@value #ORG_PHOTOS_FOLDER}, so the one gate ({@link #mayAdd}) and the one owner (the site's
 * organization) decide both.
 *
 * <p>Local mode has no bucket, so the bytes sit in a capped in-memory store behind
 * {@code web/AlbumLibraryServlet} ({@link MediaCommands#localServedPath}), the trip stylesheets' arrangement.
 */
@Slf4j
@Named("albumLibrary")
@ApplicationScoped
public class AlbumLibrary {

    /** The folder, under the owner's namespace, that only this class writes: copies of album photos. */
    public static final String FOLDER = "album-photos/";

    /** Its sibling, also written only here: pictures uploaded as the organization's own ({@link OrgPhotos}). */
    public static final String ORG_PHOTOS_FOLDER = "org-photos/";

    /** Where {@code web/AlbumLibraryServlet} serves a copy in local mode. */
    public static final String LOCAL_PATH = "/album-library/";

    /** The widest a copy is stored: enough for a full-width band on a large screen. */
    static final int MAX_WIDTH = 2400;

    /** The most a copy may weigh; the encoder steps quality down, then size, to fit. */
    static final long MAX_BYTES = 2L * 1024 * 1024;

    /** How many photos one Add may copy: each is a decode and an encode on the request's thread. */
    static final int MAX_PER_ADD = 20;

    /** A copy's library title: neutral, never the sender's caption (an admin may rename it). */
    static final String COPY_TITLE = "Album photo";

    /** What a copy's library row says about it: where it came from, and nothing about who shared it. */
    static final String COPY_DESCRIPTION = "Copied from a trip album";

    /** How many random characters end a key's name, after its number. */
    static final int SUFFIX_LENGTH = 8;

    static final long CACHE_SECONDS = 86_400L;
    static final long LOCAL_STORE_MAX_BYTES = 64L * 1024 * 1024;

    /** A key's file name as it is written today: a number, then eight random letters and digits. */
    private static final String NAME = "[0-9]+-[a-z0-9]{" + SUFFIX_LENGTH + "}";
    /** A key's file name as it was written before 2026-12-30, a number alone: those keys stay ours. */
    private static final String OLD_NAME = "[0-9]+";

    /**
     * The shapes a key of ours has, per folder and per name: in an organization's namespace, or bare on a shared
     * site. Plain patterns rather than one with optional groups, which the security scan reads as open to
     * backtracking.
     */
    private static final List<Pattern> OWN_KEYS = Stream.of(FOLDER, ORG_PHOTOS_FOLDER)
            .flatMap(folder -> Stream.of(NAME, OLD_NAME)
                    .flatMap(name -> Stream.of(orgKey(folder, name), siteKey(folder, name))))
            .toList();

    private static Pattern orgKey(final String folder, final String name) {
        return Pattern.compile(MediaCommands.ORG_KEY_PREFIX + "[A-Za-z0-9-]+/" + folder + name + "\\.jpg");
    }

    private static Pattern siteKey(final String folder, final String name) {
        return Pattern.compile(folder + name + "\\.jpg");
    }

    private static final String SUFFIX_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The last key number handed out: the clock's milliseconds, pushed forward when two copies share one. */
    private static final AtomicLong STAMP = new AtomicLong();

    private final PhotoProcessor processor = new PhotoProcessor();
    private final LocalObjectStore localStore = new LocalObjectStore(LOCAL_STORE_MAX_BYTES);

    @Inject
    private MediaCommands media;

    @Inject
    private AlbumPhotoSource albums;

    void wireForTest(final MediaCommands mediaCommands, final AlbumPhotoSource source) {
        this.media = mediaCommands;
        this.albums = source;
    }

    /** How a copy went: the library items made, and the first reason any pick made none (null when all did). */
    public record CopyResult(List<MediaItem> items, String refusal) {
    }

    /**
     * Whether {@code key} is one of ours: an owner's {@code album-photos/} or {@code org-photos/} folder, a number,
     * {@code .jpg}. (The name is older than the second folder.)
     */
    public static boolean isAlbumCopyKey(final String key) {
        return key != null && !key.contains("..")
                && OWN_KEYS.stream().anyMatch(shape -> shape.matcher(key).matches());
    }

    // ------------------------------------------------------------------ who, and from where

    /**
     * Whether the caller may copy album photos into this site's library: the shared site's media or content
     * editor (the global grants), an Org Editor of the organization whose site this is, or an admin of that
     * organization. Pages gate their "Choose from Albums" button on it, and every copy asks again.
     */
    public boolean mayAdd() {
        return mayAdd(caller());
    }

    boolean mayAdd(final Caller caller) {
        if (caller == null || !caller.isAuthenticated()) {
            return false;
        }
        // The content half is the global grant alone: isEditorHere(CONTENT_ADMIN) would only repeat the media
        // half's Org Editor test for this site's org.
        return caller.isEditorHere(PrivilegeCommands.MEDIA_ADMIN) || caller.has(PrivilegeCommands.CONTENT_ADMIN)
                || isOrgAdmin(caller, siteOrgId());
    }

    /**
     * The scope the dialog lists and every pick is checked in: the trips this site serves, and only for someone who
     * may copy into this library ({@link #mayAdd}), as every host answers its scope only to a caller it admits.
     */
    public String getAlbumScope() {
        return mayAdd() ? AlbumPhotoSource.SCOPE_SITE : null;
    }

    // ------------------------------------------------------------------ the copy

    /**
     * Copies album photos into this site's library, in the order given. Each id is a bare media id from a
     * browser: {@link AlbumPhotoSource#offered} decides, per photo, whether this caller may use it here.
     */
    public CopyResult copy(final Caller caller, final List<String> mediaIds) {
        if (!mayAdd(caller)) {
            return new CopyResult(List.of(), Text.get("feedback.albumLibrary.gate"));
        }
        final List<MediaItem> made = new ArrayList<>();
        String refusal = mediaIds.size() > MAX_PER_ADD
                ? Text.get("feedback.albumLibrary.tooMany", MAX_PER_ADD) : null;
        for (final String mediaId : mediaIds.subList(0, Math.min(MAX_PER_ADD, mediaIds.size()))) {
            final Copied one = copyOne(caller, mediaId);
            if (one.item() != null) {
                made.add(one.item());
            } else if (refusal == null) {
                refusal = one.refusal();
            }
        }
        return new CopyResult(List.copyOf(made), refusal);
    }

    /**
     * One picture's outcome: the library item made, or why there is none. {@code rejected} tells a picture this
     * site cannot take (unreadable, too big to fit) from a store that failed, for a caller that answers the two
     * differently (the upload endpoint's status).
     */
    record Copied(MediaItem item, String refusal, boolean rejected) {

        Copied(final MediaItem item, final String refusal) {
            this(item, refusal, false);
        }
    }

    /**
     * What a stored picture's library row says and where its bytes go: the folder under the owner's namespace, the
     * slot (none for a plain library item), the title and description, and the audit line's words before the key.
     */
    record Shelf(String folder, String slot, String title, String description, String auditNote) {
    }

    private Copied copyOne(final Caller caller, final String mediaId) {
        final Optional<MediaItem> photo = albums.offered(caller, AlbumPhotoSource.SCOPE_SITE, mediaId);
        if (photo.isEmpty()) {
            return new Copied(null, Text.get("feedback.photoUploadBean.albumPhotoNotAvailable"));
        }
        final Optional<byte[]> original = albums.bytesOf(photo.get());
        if (original.isEmpty()) {
            return new Copied(null, Text.get("feedback.albumLibrary.notRead"));
        }
        // Neither the album row's title nor its description: the title is the caption the sender typed for the
        // trip's members, the description names who shared it and the trip's chat, and a library row is public
        // (the media API returns both to anyone). An admin may rename the copy; the audit line keeps its source.
        return storeImage(caller, original.get(), new Shelf(FOLDER, null, COPY_TITLE, COPY_DESCRIPTION,
                "Copied album photo " + photo.get().getS3Key() + " into the library as "));
    }

    /**
     * Stores a picture as a library item of THIS site's owner: re-encoded whole as a JPEG no wider than
     * {@value #MAX_WIDTH} pixels (a fresh encode, so no camera or location metadata rides along), under the
     * shelf's folder in the owner's namespace, with its row and audit line. The owner is the organization whose
     * site the request came to, never one a caller names. The gate ({@link #mayAdd}) is asked again here, so no
     * caller of this method can forget it.
     */
    Copied storeImage(final Caller caller, final byte[] original, final Shelf shelf) {
        if (!mayAdd(caller)) {
            return new Copied(null, Text.get("feedback.albumLibrary.gate"));
        }
        final byte[] jpeg;
        try {
            jpeg = processor.cropToBoundedJpeg(original, null, 0d, MAX_WIDTH, MAX_BYTES);
        } catch (final PhotoRejectedException ex) {
            return new Copied(null, Text.get("feedback.photoUploadBean.rejected.photo", ex.getMessage()), true);
        }
        final String orgId = siteOrgId();
        final String key = MediaCommands.keyForOwner(orgId,
                shelf.folder() + nextStamp() + "-" + randomSuffix() + ".jpg");
        if (!store(key, jpeg)) {
            return new Copied(null, Text.get("feedback.albumLibrary.notStored"));
        }
        final MediaItem item = new MediaItem(UUID.randomUUID().toString(), key, shelf.title(),
                shelf.description(), "image/jpeg", jpeg.length, shelf.slot(), 0, LocalDateTime.now(),
                caller.auditActor().email(), null, null, orgId);
        if (!record(item)) {
            return new Copied(null, Text.get("feedback.albumLibrary.notListed"));
        }
        MediaEvents.fire(MediaEvents.Change.ADDED, key);
        Audit.builder(AuditAction.MEDIA, AuditOutcome.SUCCESS)
                .actor(caller.auditActor())
                .target(AuditEventBuilder.TARGET_MEDIA, key)
                .message(shelf.auditNote() + key)
                .log();
        return new Copied(item, null);
    }

    /** The end of a new key's name: letters and digits from a secure source, as a chat photo's key has. */
    static String randomSuffix() {
        final StringBuilder suffix = new StringBuilder(SUFFIX_LENGTH);
        for (int i = 0; i < SUFFIX_LENGTH; i++) {
            suffix.append(SUFFIX_ALPHABET.charAt(RANDOM.nextInt(SUFFIX_ALPHABET.length())));
        }
        return suffix.toString();
    }

    static long nextStamp() {
        return STAMP.updateAndGet(prev -> Math.max(prev + 1, System.currentTimeMillis()));
    }

    // ------------------------------------------------------------------ the dialog

    /**
     * The library page's Add: the dialog's picks ({@code id@x,y;id@x,y}; the positions are ignored, a copy is
     * whole) are copied in and ONE message says how it went. Reports {@code albumAdded}.
     */
    public void addFromAlbumUi(final String picks) {
        // One more than the batch size is read, so an over-full Add reaches copy() and is named there, not cut.
        final List<String> ids = AlbumPicks.parse(picks, MAX_PER_ADD + 1).stream()
                .map(AlbumPicks.Pick::mediaId).toList();
        if (ids.isEmpty()) {
            PageFeedback.error(Text.get("feedback.albumLibrary.chooseSome"));
            publish("albumAdded", false);
            return;
        }
        final CopyResult result = copy(caller(), ids);
        final int added = result.items().size();
        final String done = Text.get("feedback.albumLibrary.added", added);
        if (result.refusal() == null) {
            PageFeedback.info(done);
            publish("albumDone", done);
        } else {
            final String note = added == 0 ? result.refusal()
                    : Text.get("feedback.tripPictureCommands.someAdded", added, ids.size(), result.refusal());
            PageFeedback.error(note);
            // The library page reloads after a copy, and a growl does not survive that: the page carries this on.
            publish("albumNote", note);
        }
        publish("albumAdded", added > 0);
    }

    /**
     * The one-photo pick of a place that takes an image by URL: the photo is copied into the library and its
     * public URL reported as {@code albumUrl}, beside {@code albumPicked}, for the page to put in its field.
     */
    public void pickFromAlbum(final String mediaId) {
        final CopyResult result = copy(caller(), mediaId == null ? List.of() : List.of(mediaId));
        if (result.items().isEmpty()) {
            PageFeedback.error(result.refusal() == null ? Text.get("feedback.albumLibrary.chooseOne")
                    : result.refusal());
            publish("albumPicked", false);
            return;
        }
        publish("albumUrl", addressOf(result.items().getFirst()));
        publish("albumPicked", true);
    }

    /**
     * A library item's URL as a field can store it. With a media host it already is absolute. Locally it is a path
     * this webapp serves, and a picture field takes only a full web address, so {@code origin} goes in front by the
     * branding uploads' own rule ({@link BrandingPhotos#absoluteAgainst}).
     */
    String addressOf(final MediaItem item, final String origin) {
        return BrandingPhotos.absoluteAgainst(origin, media.getUrl(item));
    }

    /** {@link #addressOf(MediaItem, String)} against the page request in progress. */
    String addressOf(final MediaItem item) {
        return addressOf(item, requestOrigin());
    }

    /** A library item's address for a page to DRAW it with (a tile): as the media commands give it. */
    String drawUrlOf(final MediaItem item) {
        return media.getUrl(item);
    }

    /** Local-mode read-back, for the servlet's GET. Empty when remote, unknown, or not one of our keys. */
    public Optional<byte[]> localGet(final String key) {
        return isAlbumCopyKey(key) ? localStore.get(key) : Optional.empty();
    }

    // ------------------------------------------------------------------ storage and seams

    private boolean store(final String key, final byte[] jpeg) {
        if (media.isUploadEnabled()) {
            return media.putObject(key, jpeg, "image/jpeg", CACHE_SECONDS, false);
        }
        localStore.put(key, jpeg, "image/jpeg");
        return true;
    }

    /** Seam: saves the library row. */
    protected boolean record(final MediaItem item) {
        try {
            return DAO.getInstance().saveMedia(item);
        } catch (final RuntimeException ex) {
            log.error("Unable to save the media row of " + item.getS3Key(), ex);
            return false;
        }
    }

    /** Seam: who is asking (pages and servlets alike: the request-bound caller). */
    protected Caller caller() {
        return Caller.bound();
    }

    /** Seam: the organization this site's library belongs to; null on a shared site. */
    protected String siteOrgId() {
        return MediaCommands.siteOrgId();
    }

    /** Seam: whether the caller administers this organization; a shared site's library has none. */
    protected boolean isOrgAdmin(final Caller caller, final String orgId) {
        return orgId != null && albums.isOrgAdmin(caller, orgId);
    }

    /** Seam: the origin of the request in progress ({@link BrandingPhotos#localBaseUrl}); empty off a page. */
    protected String requestOrigin() {
        return BrandingPhotos.localBaseUrl();
    }

    /** Seam: one ajax callback param for the page. */
    protected void publish(final String name, final Object value) {
        PageFeedback.callbackParam(name, value);
    }
}
