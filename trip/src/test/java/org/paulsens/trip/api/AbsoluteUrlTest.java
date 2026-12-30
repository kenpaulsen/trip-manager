package org.paulsens.trip.api;

import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

/** {@link BaseResource#absoluteUrl}: a site-relative path becomes a full address on the request's own origin. */
public class AbsoluteUrlTest extends ResourceTestSupport {

    @Test
    public void aPathIsPutOnTheRequestsOriginWithThePortOnlyWhenItIsNotTheSchemesOwn() {
        Assert.assertEquals(on("http", "localhost", 8080, "").absoluteUrl("/media/a.jpg"),
                "http://localhost:8080/media/a.jpg");
        Assert.assertEquals(on("https", "site.example", 443, "").absoluteUrl("/media/a.jpg"),
                "https://site.example/media/a.jpg");
        Assert.assertEquals(on("http", "site.example", 80, null).absoluteUrl("media/a.jpg"),
                "http://site.example/media/a.jpg");
        Assert.assertEquals(on("https", "site.example", 0, "").absoluteUrl("/media/a.jpg"),
                "https://site.example/media/a.jpg");
        Assert.assertEquals(on("https", "site.example", 80, "").absoluteUrl("/media/a.jpg"),
                "https://site.example:80/media/a.jpg");
    }

    @Test
    public void theContextPathIsWrittenOnceWhetherOrNotThePathAlreadyHasIt() {
        final BaseResource resource = on("https", "site.example", 8443, "/app");
        Assert.assertEquals(resource.absoluteUrl("/media/a.jpg"), "https://site.example:8443/app/media/a.jpg");
        Assert.assertEquals(resource.absoluteUrl("/app/media/a.jpg"), "https://site.example:8443/app/media/a.jpg");
    }

    @Test
    public void anAbsoluteAddressAndAPathOffARequestPassThrough() {
        final BaseResource resource = resource(new MediaResource());
        Assert.assertEquals(resource.absoluteUrl("/media/a.jpg"), "/media/a.jpg");
        Assert.assertEquals(resource.absoluteUrl("https://cdn.example/a.jpg"), "https://cdn.example/a.jpg");
        Assert.assertNull(resource.absoluteUrl(null));
        Assert.assertEquals(new MediaResource().absoluteUrl("/media/a.jpg"), "/media/a.jpg");
    }

    private BaseResource on(final String scheme, final String host, final int port, final String context) {
        Mockito.when(request.getScheme()).thenReturn(scheme);
        Mockito.when(request.getServerName()).thenReturn(host);
        Mockito.when(request.getServerPort()).thenReturn(port);
        Mockito.when(request.getContextPath()).thenReturn(context);
        return resource(new MediaResource());
    }
}
