package org.paulsens.trip.action;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import org.paulsens.trip.media.LocalObjectStore;
import org.paulsens.trip.media.PhotoProcessor;
import org.paulsens.trip.model.TripPicture;

/**
 * Where a {@link TripPicture}'s three renditions are kept, for every feature that stores one: a trip's pictures
 * ({@link TripPictureCommands}) and a store product's ({@code StorePictureCommands}). The managed-media bucket
 * when one is configured, else the feature's own capped in-memory store behind its local-mode servlet. Stateless:
 * each feature hands in its own {@link MediaCommands} and {@link LocalObjectStore}, so each keeps its own prefix,
 * budget and test seams, and what is stored, deleted and invalidated is decided in ONE place.
 *
 * <p>The order every caller keeps: objects are stored BEFORE the row that names them and removed AFTER it stops
 * naming them, so a failure leaves at most an unreferenced object and never a picture whose bytes are missing.
 */
final class PictureStore {

    /** The last key-stem number handed out ({@link #nextStamp}), shared by every feature: stems never collide. */
    private static final AtomicLong STAMP = new AtomicLong();

    private PictureStore() {
    }

    /**
     * The number a new picture's key stem ends in: the clock's milliseconds, pushed forward by one whenever two
     * uploads would otherwise share a millisecond. Uploads to one owner run in parallel, and two pictures with one
     * stem would overwrite each other's objects and be listed twice.
     */
    static long nextStamp() {
        return STAMP.updateAndGet(prev -> Math.max(prev + 1, System.currentTimeMillis()));
    }

    /** The picture a set of renditions becomes under {@code stem}; nothing is stored yet. */
    static TripPicture pictureOf(final String stem, final String alt,
            final PhotoProcessor.PictureRenditions renditions) {
        return new TripPicture(stem, alt, renditions.width(), renditions.height(),
                String.format("#%06x", renditions.averageRgb()));
    }

    /** The alt text to store: trimmed, at most {@code max} characters, blank as null. */
    static String cleanAlt(final String alt, final int max) {
        if (alt == null || alt.isBlank()) {
            return null;
        }
        final String trimmed = alt.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    /** Stores every rendition; false on the first one the bucket refuses (the caller then removes them all). */
    static boolean storeAll(final MediaCommands media, final LocalObjectStore local, final TripPicture picture,
            final List<byte[]> jpegs, final long cacheSeconds) {
        for (int i = 0; i < TripPicture.WIDTHS.size(); i++) {
            final String key = picture.keyAt(TripPicture.WIDTHS.get(i));
            if (media.isUploadEnabled()) {
                if (!media.putObject(key, jpegs.get(i), "image/jpeg", cacheSeconds, false)) {
                    return false;
                }
            } else {
                local.put(key, jpegs.get(i));
            }
        }
        return true;
    }

    /** Deletes every rendition and (privacy, not correctness) invalidates their CDN paths. */
    static void removeAll(final MediaCommands media, final LocalObjectStore local, final TripPicture picture) {
        if (media.isUploadEnabled()) {
            picture.getKeys().forEach(media::deleteObject);
            media.invalidateCdn(picture.getKeys().stream().map(key -> "/" + key).toList());
        } else {
            picture.getKeys().forEach(local::remove);
        }
    }

    /**
     * Deletes whatever is still stored under {@code prefix} (an owner's whole folder: an upload whose row save
     * failed is still there after its row's pictures are gone).
     *
     * @return how many stored objects were removed.
     */
    static int removeByPrefix(final MediaCommands media, final LocalObjectStore local, final String prefix) {
        if (!media.isUploadEnabled()) {
            return local.removeByPrefix(prefix);
        }
        final List<String> keys = media.listKeys(prefix);
        keys.forEach(media::deleteObject);
        if (!keys.isEmpty()) {
            media.invalidateCdn(List.of("/" + prefix + "*"));
        }
        return keys.size();
    }

    /**
     * The URL a browser loads one rendition from: the CDN when a bucket is configured, else {@code localBase}
     * (the context path and the feature's local-mode servlet mount, ending in a slash; asked only then) plus the
     * key.
     */
    static String url(final MediaCommands media, final Supplier<String> localBase, final TripPicture picture,
            final int width) {
        if (picture == null) {
            return null;
        }
        final String key = picture.keyAt(width);
        return media.isUploadEnabled() ? media.publicUrl(key) : localBase.get() + key;
    }

    /**
     * The {@code srcset} of a picture up to {@code maxWidth}: each stored rendition with its REAL width, so a
     * picture smaller than the widest rendition (stored at its own width, never enlarged) is not offered as wider
     * than it is, and equal widths appear once. {@code urlAt} answers a rendition's URL by its nominal width.
     */
    static String srcsetUpTo(final TripPicture picture, final int maxWidth, final IntFunction<String> urlAt) {
        if (picture == null) {
            return "";
        }
        final StringBuilder set = new StringBuilder();
        int last = 0;
        for (final int width : TripPicture.WIDTHS) {
            if (width > maxWidth) {
                break;
            }
            final int real = Math.min(width, picture.getWidth());
            if (real > last) {
                set.append(set.isEmpty() ? "" : ", ").append(urlAt.apply(width)).append(' ').append(real).append('w');
                last = real;
            }
        }
        return set.toString();
    }
}
