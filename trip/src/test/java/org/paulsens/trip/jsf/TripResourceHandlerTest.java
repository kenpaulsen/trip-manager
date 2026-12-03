package org.paulsens.trip.jsf;

import jakarta.faces.application.ResourceHandler;
import jakarta.faces.context.FacesContext;
import java.util.HashMap;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * {@link TripResourceHandler}: the Editable Page route serves no resource, so {@code /p/jakarta.faces.resource/...}
 * is not a second address for the site's scripts and stylesheets.
 */
public class TripResourceHandlerTest {

    @Test
    public void nothingUnderTheRouteIsAResourceRequest() {
        final ResourceHandler wrapped = Mockito.mock(ResourceHandler.class);
        Mockito.when(wrapped.isResourceRequest(Mockito.any())).thenReturn(true);
        final TripResourceHandler handler = new TripResourceHandler(wrapped);

        final FacesContext routed = TripViewHandlerTest.context("/p", "/jakarta.faces.resource/css/site.css",
                new HashMap<>());
        Assert.assertFalse(handler.isResourceRequest(routed), "Mojarra would say yes: it reads the path info alone");
        Mockito.verify(wrapped, Mockito.never()).isResourceRequest(routed);

        final FacesContext real = TripViewHandlerTest.context("/jakarta.faces.resource/css/site.css.jsf", null,
                new HashMap<>());
        Assert.assertTrue(handler.isResourceRequest(real), "the site's own resource address is the wrapped one's");
        Mockito.when(wrapped.isResourceRequest(real)).thenReturn(false);
        Assert.assertFalse(handler.isResourceRequest(real));
    }
}
