package org.paulsens.trip.web;

/**
 * Local-mode serving of stored pictures whose keys all sit under ONE reserved prefix and are always JPEGs: a
 * trip's pictures ({@link TripPictureServlet}) and a store product's ({@link StorePictureServlet}). Public by URL
 * on purpose: the production CDN serves these keys to anyone holding the URL (a cover is shown to anonymous
 * visitors) and caches them shared, which local mode mirrors. Uploads never come through here.
 */
abstract class PictureKeyServlet extends LocalKeyServlet {

    /** The key prefix this servlet serves; any other key is a 404 that never reaches the store. */
    protected abstract String prefix();

    @Override
    protected String contentTypeOf(final String key) {
        return key.startsWith(prefix()) ? "image/jpeg" : null;
    }

    // public, unlike the badge and lodging servlets' private: these pictures are covers anonymous visitors see
    // (Discover, the listing, a storefront), and the production CDN caches them shared, which local mode mirrors.
    @Override
    protected String cacheControl() {
        return PUBLIC_HOUR;
    }
}
