package org.paulsens.trip.api;

import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.action.StorePictureCommands;
import org.paulsens.trip.action.TestMail;
import org.paulsens.trip.model.TripPicture;

/**
 * What a test of either store resource needs around its request, written once: the request as an app makes it
 * (https to the API host, from an address of the test's choosing), and the beans the resources fetch through
 * {@code Beans} instead of building.
 */
abstract class StoreApiSupport extends ResourceTestSupport {

    /** Every URL a store answer carries starts with this. */
    protected static final String HOST = "https://api.example.test";

    /**
     * A request to {@link #HOST} from {@code address}, with the picture bean answering a readable address per
     * width (no bucket in a unit test) so a picture URL can be asserted whole.
     */
    protected void aStoreRequestFrom(final String address) {
        final StorePictureCommands pictures = bindMock(StorePictureCommands.class);
        Mockito.when(pictures.url(ArgumentMatchers.any(TripPicture.class), ArgumentMatchers.anyInt()))
                .thenAnswer(call -> "/store-pictures/" + call.<TripPicture>getArgument(0).keyAt(call.getArgument(1)));
        Mockito.when(request.getRemoteAddr()).thenReturn(address);
        Mockito.when(request.getContextPath()).thenReturn("");
        Mockito.when(request.getScheme()).thenReturn("https");
        Mockito.when(request.getServerName()).thenReturn("api.example.test");
        Mockito.when(request.getServerPort()).thenReturn(443);
    }

    /**
     * The two beans a checkout reaches for: the settings its return-URL rule reads (the real, seeded ones), and
     * the mailer of the order confirmation (a mock: nothing here reaches SES).
     */
    protected void bindWhatACheckoutFetches() {
        bind(ConfigCommands.class, new ConfigCommands());
        bind(MailCommands.class, TestMail.accepting());
    }
}
