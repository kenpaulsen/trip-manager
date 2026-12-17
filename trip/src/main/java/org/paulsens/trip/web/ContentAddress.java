package org.paulsens.trip.web;

/**
 * An address that names its bytes: a {@code v=} of {@link #HASH_CHARS} hex characters of the content's hash
 * ({@code Digests.shortHash}), and the year-long, {@code immutable} cache age a request naming the CURRENT hash may
 * get. The site's own resources ({@code jsf/VersionedResource}) and the scripts' words ({@link TripTextServlet})
 * follow this one scheme, so their addresses and ages cannot drift apart.
 */
public final class ContentAddress {

    /** A year, unchanged: long enough that a browser never asks again while the address is current. */
    public static final String IMMUTABLE = "public, max-age=31536000, immutable";
    /** The hash's length in the address. */
    public static final int HASH_CHARS = 12;

    private ContentAddress() {
    }
}
