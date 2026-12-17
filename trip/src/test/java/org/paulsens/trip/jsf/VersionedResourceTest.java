package org.paulsens.trip.jsf;

import jakarta.faces.application.Resource;
import jakarta.faces.application.ResourceHandler;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.faces.context.FacesContextWrapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.web.ContentAddress;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * {@link VersionedResource} through {@link TripResourceHandler}: our own resources are addressed by a hash of their
 * bytes, and only a request naming the CURRENT hash may be cached for a year.
 */
public class VersionedResourceTest {

    @BeforeMethod
    public void freshHashes() {
        VersionedResource.forgetHashes();
    }

    @AfterMethod
    public void noCurrentContext() {
        Current.clear();
    }

    private static Resource resource(final String library, final String name, final String body) throws IOException {
        final Resource resource = Mockito.mock(Resource.class);
        Mockito.when(resource.getLibraryName()).thenReturn(library);
        Mockito.when(resource.getResourceName()).thenReturn(name);
        Mockito.when(resource.getRequestPath()).thenReturn("/jakarta.faces.resource/" + name + ".jsf?ln=" + library);
        Mockito.when(resource.getResponseHeaders()).thenReturn(Map.of("Cache-Control", "max-age=300", "ETag", "W/1"));
        Mockito.when(resource.getInputStream()).thenAnswer(
                call -> body == null ? null : new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return resource;
    }

    private static TripResourceHandler handlerOver(final Resource resource) {
        final ResourceHandler wrapped = Mockito.mock(ResourceHandler.class);
        Mockito.when(wrapped.createResource(Mockito.anyString())).thenReturn(resource);
        Mockito.when(wrapped.createResource(Mockito.anyString(), Mockito.anyString())).thenReturn(resource);
        Mockito.when(wrapped.createResource(Mockito.anyString(), Mockito.anyString(), Mockito.anyString()))
                .thenReturn(resource);
        return new TripResourceHandler(wrapped);
    }

    @Test
    public void ourScriptCarriesTheHashOfItsBytes() throws IOException {
        final TripResourceHandler handler = handlerOver(resource("trip-js", "chat.js", "alert(1);"));
        final Resource versioned = handler.createResource("chat.js", "trip-js");
        final String hash = ((VersionedResource) versioned).hash();
        Assert.assertEquals(hash.length(), 12);
        Assert.assertEquals(versioned.getRequestPath(), "/jakarta.faces.resource/chat.js.jsf?ln=trip-js&v=" + hash);
        Assert.assertEquals(handler.createResource("chat.js").getRequestPath(), versioned.getRequestPath());
        Assert.assertEquals(handler.createResource("chat.js", "trip-js", "text/javascript").getRequestPath(),
                versioned.getRequestPath());

        VersionedResource.forgetHashes();
        final Resource changed = handlerOver(resource("trip-js", "chat.js", "alert(2);"))
                .createResource("chat.js", "trip-js");
        Assert.assertNotEquals(changed.getRequestPath(), versioned.getRequestPath(), "new bytes, new address");
    }

    @Test
    public void aPathWithoutAQueryGetsOne() throws IOException {
        final Resource plain = resource("css", "site.css", "body{}");
        Mockito.when(plain.getRequestPath()).thenReturn("/x/site.css");
        Assert.assertTrue(VersionedResource.of(plain).getRequestPath().startsWith("/x/site.css?v="));
    }

    @Test
    public void primeFacesAndUnreadableResourcesKeepTheirAddress() throws IOException {
        final Resource pf = resource("primefaces", "core.js", "x");
        Assert.assertSame(VersionedResource.of(pf), pf, "PrimeFaces versions its own");
        final Resource none = resource(null, "x.js", "x");
        Assert.assertSame(VersionedResource.of(none), none);
        final Resource missing = resource("trip-js", "gone.js", null);
        Assert.assertSame(VersionedResource.of(missing), missing);
        final Resource broken = resource("trip-js", "broken.js", "x");
        Mockito.when(broken.getInputStream()).thenThrow(new IOException("unreadable"));
        Assert.assertSame(VersionedResource.of(broken), broken, "never a broken page over a hash");
        Assert.assertNull(VersionedResource.of(null));
    }

    @Test
    public void onlyTheCurrentHashIsImmutable() throws IOException {
        final VersionedResource versioned = (VersionedResource) VersionedResource.of(
                resource("css", "site.css", "body{color:red}"));

        Assert.assertEquals(versioned.getResponseHeaders().get("Cache-Control"), "max-age=300",
                "outside a request nothing changes");

        Current.request(Map.of("ln", "css", "v", versioned.hash()));
        Assert.assertEquals(versioned.getResponseHeaders().get("Cache-Control"), ContentAddress.IMMUTABLE);
        Assert.assertEquals(versioned.getResponseHeaders().get("ETag"), "W/1", "the other headers stay");

        Current.request(Map.of("ln", "css", "v", "0123456789ab"));
        Assert.assertEquals(versioned.getResponseHeaders().get("Cache-Control"), "max-age=300",
                "a page from the previous deploy asks with ITS hash: never pin the new bytes to that address");

        Current.request(Map.of("ln", "css"));
        Assert.assertEquals(versioned.getResponseHeaders().get("Cache-Control"), "max-age=300");
    }

    @Test
    public void theHashIsReadOnce() throws IOException {
        final Resource resource = resource("images", "mary.png", "png");
        VersionedResource.of(resource);
        VersionedResource.of(resource);
        Mockito.verify(resource, Mockito.times(1)).getInputStream();
    }

    /** Makes a mocked request the current one: {@code setCurrentInstance} is protected, so a wrapper calls it. */
    private static final class Current extends FacesContextWrapper {

        private Current(final FacesContext wrapped) {
            super(wrapped);
        }

        static void request(final Map<String, String> parameters) {
            final ExternalContext external = Mockito.mock(ExternalContext.class);
            Mockito.when(external.getRequestParameterMap()).thenReturn(parameters);
            final FacesContext context = Mockito.mock(FacesContext.class);
            Mockito.when(context.getExternalContext()).thenReturn(external);
            setCurrentInstance(new Current(context));
        }

        static void clear() {
            setCurrentInstance(null);
        }
    }
}
