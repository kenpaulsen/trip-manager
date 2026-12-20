package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.Comparator;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Value;
import org.paulsens.trip.util.Util;

/**
 * One managed media file: a travel guide, a flyer, a rotating home-page image. The bytes live in S3 and are
 * served by CloudFront; this row is the metadata that makes the file <em>managed</em> rather than merely
 * uploaded -- it is what lets a page render "the current home-page images" from data instead of from hardcoded
 * markup, and what gives an admin something to list, describe and retire.
 *
 * <p>Theme assets (icons, backgrounds) deliberately have no row here: they stay in the container image, where
 * they version with the code that references them.
 *
 * <p>{@link #s3Key} is the object key and the file's identity in the URL; {@link #id} is the row key. They are
 * separate so a file can be renamed or replaced without invalidating references held elsewhere.
 */
@Value
public class MediaItem implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /**
     * The order of a slot's items, and so of a trip's album: position, then upload time (none last). One
     * definition for every reader (the media DAO, the Choose from Albums dialog), so they cannot drift apart.
     */
    public static final Comparator<MediaItem> SLOT_ORDER = Comparator.comparingInt(MediaItem::getPosition)
            .thenComparing(MediaItem::getUploaded, Comparator.nullsLast(Comparator.naturalOrder()));

    /** Row identity (a UUID). Stable across renames of the underlying object. */
    String id;
    /** The S3 object key, e.g. {@code downloads/MedjugorjeTravelGuide2026Apr.pdf}. */
    String s3Key;
    String title;
    String description;
    String contentType;
    long size;
    /**
     * Where the site should use this file, e.g. {@code homepage} for rotating images, or {@code downloads} for
     * the documents list. Null means stored but not placed -- uploaded and available by URL, on no page.
     */
    String slot;
    /** Orders items within a slot; lower first. Ties fall back to upload time. */
    int position;
    LocalDateTime uploaded;
    String uploadedBy;
    /**
     * Object key of a reduced display rendition, when one exists (chat photos store an 800px-wide copy
     * beside the original). Null -- every pre-existing row and most uploads -- means there is only the one
     * object; use {@link #getDisplayKey()} to render without caring which.
     */
    String smallKey;
    /**
     * True when this item must not appear on public pages (the landing-page galleria and any future public
     * listing). Stored inverted -- "hidden", not "public" -- so every pre-existing row (null) reads as
     * visible, which is the required default; a primitive named the other way would have read every old row
     * as hidden. Members-only pages (the trip album) still show hidden items. Read via {@link #getHidden()}.
     */
    @Getter(AccessLevel.NONE)
    Boolean hidden;
    /**
     * The organization this item belongs to, or null for a SITE-level item (every pre-existing row, and
     * anything uploaded on a shared site). Stamped at creation: from the trip for chat photos, from the
     * request's site for library uploads. Decides where the item is DISCOVERABLE -- listings, pickers and
     * the admin library show an org's items only on that org's site and site-level items only on shared
     * sites; the object's URL itself is not restricted. Chat albums are scoped through their TRIP, so an old
     * null-org chat photo still shows in its trip's album.
     */
    String orgId;
    /**
     * How many times this picture was rotated in place (a chat photo or a receipt keeps its key, which is its
     * identity elsewhere). Pages and clients append {@link #getCacheBuster()} to its URLs so a browser drops
     * the cached unrotated copy. STORED rather than derived from the chat message: deriving would walk the
     * channel for every album row on every listing, while the row is rewritten per photo change anyway. Null
     * when never rotated, like {@link #hidden}. Read via {@link #getRev()}.
     */
    @Getter(AccessLevel.NONE)
    Integer rev;

    @JsonCreator
    public MediaItem(
            @JsonProperty("id") final String id,
            @JsonProperty("s3Key") final String s3Key,
            @JsonProperty("title") final String title,
            @JsonProperty("description") final String description,
            @JsonProperty("contentType") final String contentType,
            @JsonProperty("size") final long size,
            @JsonProperty("slot") final String slot,
            @JsonProperty("position") final int position,
            @JsonProperty("uploaded") final LocalDateTime uploaded,
            @JsonProperty("uploadedBy") final String uploadedBy,
            @JsonProperty("smallKey") final String smallKey,
            @JsonProperty("hidden") final Boolean hidden,
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("rev") final Integer rev) {
        this.orgId = Util.trimToNull(orgId);
        this.id = id;
        this.s3Key = s3Key;
        this.title = title;
        this.description = description;
        this.contentType = contentType;
        this.size = size;
        this.slot = Util.trimToNull(slot);
        this.position = position;
        this.uploaded = uploaded;
        this.uploadedBy = uploadedBy;
        this.smallKey = (smallKey == null || smallKey.isBlank() || smallKey.equals(s3Key)) ? null : smallKey;
        // FALSE normalizes to null so visible rows stay compact in JSON and equality is stable across a
        // serialization round trip.
        this.hidden = Boolean.TRUE.equals(hidden) ? Boolean.TRUE : null;
        this.rev = (rev == null || rev <= 0) ? null : rev;
    }

    /** Compatibility constructor predating {@link #rev}. */
    public MediaItem(final String id, final String s3Key, final String title, final String description,
            final String contentType, final long size, final String slot, final int position,
            final LocalDateTime uploaded, final String uploadedBy, final String smallKey, final Boolean hidden,
            final String orgId) {
        this(id, s3Key, title, description, contentType, size, slot, position, uploaded, uploadedBy, smallKey,
                hidden, orgId, null);
    }

    /** Compatibility constructor predating {@link #orgId}: a site-level item. */
    public MediaItem(final String id, final String s3Key, final String title, final String description,
            final String contentType, final long size, final String slot, final int position,
            final LocalDateTime uploaded, final String uploadedBy, final String smallKey, final Boolean hidden) {
        this(id, s3Key, title, description, contentType, size, slot, position, uploaded, uploadedBy, smallKey,
                hidden, null);
    }

    /** Compatibility constructor predating the {@link #hidden} flag. */
    public MediaItem(final String id, final String s3Key, final String title, final String description,
            final String contentType, final long size, final String slot, final int position,
            final LocalDateTime uploaded, final String uploadedBy, final String smallKey) {
        this(id, s3Key, title, description, contentType, size, slot, position, uploaded, uploadedBy, smallKey,
                null, null);
    }

    /** Compatibility constructor for the common single-rendition case. */
    public MediaItem(final String id, final String s3Key, final String title, final String description,
            final String contentType, final long size, final String slot, final int position,
            final LocalDateTime uploaded, final String uploadedBy) {
        this(id, s3Key, title, description, contentType, size, slot, position, uploaded, uploadedBy, null,
                null, null);
    }

    /** Whether this item belongs to an organization (else it is site-level). */
    @JsonIgnore
    public boolean isOrgOwned() {
        return orgId != null;
    }

    /**
     * Whether this item is excluded from public pages. Hand-written so the bean property is a plain
     * {@code boolean}: a {@code Boolean} getter would hand EL a null for every pre-existing row, and null
     * reads as false only by accident of the call site.
     */
    public boolean getHidden() {
        return Boolean.TRUE.equals(hidden);
    }

    /** @return a copy of this item with {@link #hidden} set as given; all other fields unchanged. */
    @JsonIgnore
    public MediaItem withHidden(final boolean nowHidden) {
        return new MediaItem(id, s3Key, title, description, contentType, size, slot, position, uploaded,
                uploadedBy, smallKey, nowHidden, orgId, rev);
    }

    /** The same item credited to another uploader (a person merge, {@code docs/person-delete.md}). */
    public MediaItem withUploadedBy(final String newUploadedBy) {
        return new MediaItem(id, s3Key, title, description, contentType, size, slot, position, uploaded,
                newUploadedBy, smallKey, hidden, orgId, rev);
    }

    /** @return a copy of this item owned by {@code newOrgId} (null = site-level); all other fields unchanged. */
    @JsonIgnore
    public MediaItem withOrg(final String newOrgId) {
        return new MediaItem(id, s3Key, title, description, contentType, size, slot, position, uploaded,
                uploadedBy, smallKey, hidden, newOrgId, rev);
    }

    /**
     * @return this item after its picture was turned a quarter in place: the new full-size {@code size}, the
     *     small rendition's key ({@code null} = none), and {@link #rev} one higher; everything else unchanged.
     */
    @JsonIgnore
    public MediaItem withRotated(final long newSize, final String newSmallKey) {
        return new MediaItem(id, s3Key, title, description, contentType, newSize, slot, position, uploaded,
                uploadedBy, newSmallKey, hidden, orgId, getRev() + 1);
    }

    /**
     * @return this item after its bytes were rewritten in place (a trip page stylesheet saved by the editor): the
     *     same key, the new size, {@code rev} bumped so {@link #getCacheBuster()} makes browsers refetch it.
     */
    public MediaItem withRewritten(final long newSize) {
        return new MediaItem(id, s3Key, title, description, contentType, newSize, slot, position, uploaded,
                uploadedBy, smallKey, hidden, orgId, getRev() + 1);
    }

    /**
     * @return this item placed in {@code newSlot} at {@code newPosition}, stamped {@code newUploaded} (the library's
     *     "place it here" move); everything else unchanged, its {@link #rev} above all (a chat reference follows it).
     */
    @JsonIgnore
    public MediaItem withPlacement(final String newSlot, final int newPosition, final LocalDateTime newUploaded) {
        return new MediaItem(id, s3Key, title, description, contentType, size, newSlot, newPosition, newUploaded,
                uploadedBy, smallKey, hidden, orgId, rev);
    }

    /**
     * @return this item after the admin editor's save: its key (a rename), title, description, slot, position and
     *     public flag as given; everything else unchanged, its {@link #rev} above all.
     */
    @JsonIgnore
    public MediaItem withEdits(final String newS3Key, final String newTitle, final String newDescription,
            final String newSlot, final int newPosition, final boolean nowHidden) {
        return new MediaItem(id, newS3Key, newTitle, newDescription, contentType, size, newSlot, newPosition,
                uploaded, uploadedBy, smallKey, nowHidden, orgId, rev);
    }

    /** @return this item under another title; everything else, the key above all, unchanged. */
    public MediaItem withTitle(final String newTitle) {
        return new MediaItem(id, s3Key, newTitle, description, contentType, size, slot, position, uploaded,
                uploadedBy, smallKey, hidden, orgId, rev);
    }

    /**
     * @return this item pointing at different objects (a re-keyed rotation, where the URL itself must change
     *     because the object is cached for a year); the row id, and so every reference to it, is kept.
     */
    @JsonIgnore
    public MediaItem withKeys(final String newS3Key, final String newSmallKey, final long newSize) {
        return new MediaItem(id, newS3Key, title, description, contentType, newSize, slot, position, uploaded,
                uploadedBy, newSmallKey, hidden, orgId, rev);
    }

    /** How many times the picture was rotated in place; 0 when never. Absent from JSON at 0. */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public int getRev() {
        return rev == null ? 0 : rev;
    }

    /**
     * What to append to this item's URLs so a browser cannot show a cached copy from before a rotation:
     * empty when never rotated, else {@code ?r=N}. A property (not a function) so EL reaches it as
     * {@code item.cacheBuster}.
     */
    @JsonIgnore
    public String getCacheBuster() {
        return rev == null ? "" : "?r=" + rev;
    }

    /** @return the key a page should display: the reduced rendition when there is one, else the object. */
    @JsonIgnore
    public String getDisplayKey() {
        return smallKey == null ? s3Key : smallKey;
    }

    /** @return a human-friendly size, for the admin list. */
    @JsonIgnore
    public String getDisplaySize() {
        if (size < 1024) {
            return size + " B";
        }
        if (size < 1024 * 1024) {
            return String.format("%.0f KB", size / 1024.0);
        }
        return String.format("%.1f MB", size / (1024.0 * 1024.0));
    }
}
