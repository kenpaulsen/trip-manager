package org.paulsens.trip.web;

import java.util.Optional;
import org.paulsens.trip.action.MediaCommands;
import org.paulsens.trip.action.StorePictureCommands;
import org.paulsens.trip.api.Beans;

/**
 * GET-only local-mode serving for store product pictures ({@code /store-pictures/storePictures/...}); in
 * production the CDN serves these keys and this path 404s, exactly like the trip-picture servlet
 * ({@link PictureKeyServlet} holds what the two share). Uploads ride the shared JSF dialog's multipart form into
 * {@code StorePictureUploadBean}, so there is no POST and no multipart-config. See {@code docs/store.md}.
 */
public class StorePictureServlet extends PictureKeyServlet {

    private transient StorePictureCommands storePictures;

    void setStorePictures(final StorePictureCommands storePictures) {
        this.storePictures = storePictures;
    }

    @Override
    protected String prefix() {
        return MediaCommands.STORE_PICTURES_PREFIX;
    }

    @Override
    protected Optional<byte[]> localGet(final String key) {
        StorePictureCommands pictures = storePictures;
        if (pictures == null) {
            // Resolved lazily so tests can inject; Beans.get selects with Any (the @FacesConfig trap).
            pictures = Beans.get(StorePictureCommands.class);
            storePictures = pictures;
        }
        return pictures.localGet(key);
    }
}
