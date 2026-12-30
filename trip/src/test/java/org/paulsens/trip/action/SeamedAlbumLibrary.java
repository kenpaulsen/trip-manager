package org.paulsens.trip.action;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.mockito.Mockito;
import org.paulsens.trip.model.MediaItem;

/**
 * The real library for a test, with the seams that reach a request or the store answered by the test that makes
 * it: who is asking, whose site it is, whether they administer its organization, what happens to a row, where an
 * ajax answer goes, and the request's origin. Shared by the tests of the album copy and of an organization's own
 * photos, which run the same library.
 */
final class SeamedAlbumLibrary extends AlbumLibrary {

    private final Supplier<Caller> who;
    private final Supplier<String> siteOrg;
    private final BooleanSupplier orgAdmin;
    private final Predicate<MediaItem> recorder;
    private final BiConsumer<String, Object> params;
    private final String origin;

    @SuppressWarnings("checkstyle:ParameterNumber")
    SeamedAlbumLibrary(final Supplier<Caller> who, final Supplier<String> siteOrg, final BooleanSupplier orgAdmin,
            final Predicate<MediaItem> recorder, final BiConsumer<String, Object> params, final String origin) {
        this.who = who;
        this.siteOrg = siteOrg;
        this.orgAdmin = orgAdmin;
        this.recorder = recorder;
        this.params = params;
        this.origin = origin;
    }

    /** A media bean with no bucket behind it, whose addresses are the local-mode paths. */
    static MediaCommands mediaWithoutABucket() {
        final MediaCommands media = Mockito.mock(MediaCommands.class);
        Mockito.when(media.isUploadEnabled()).thenReturn(false);
        Mockito.when(media.getUrl(Mockito.any())).thenAnswer(call ->
                AlbumLibrary.LOCAL_PATH + ((MediaItem) call.getArgument(0)).getS3Key());
        return media;
    }

    @Override
    protected Caller caller() {
        return who.get();
    }

    @Override
    protected String siteOrgId() {
        return siteOrg.get();
    }

    @Override
    protected boolean isOrgAdmin(final Caller caller, final String orgId) {
        return orgAdmin.getAsBoolean() && orgId != null;
    }

    @Override
    protected boolean record(final MediaItem item) {
        return recorder.test(item);
    }

    @Override
    protected void publish(final String name, final Object value) {
        params.accept(name, value);
    }

    @Override
    protected String requestOrigin() {
        return origin;
    }
}
