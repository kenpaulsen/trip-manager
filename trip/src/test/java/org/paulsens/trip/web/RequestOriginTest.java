package org.paulsens.trip.web;

import jakarta.servlet.http.HttpServletRequest;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

/** The one spelling of a request's origin: the scheme's own port and a missing port are left out. */
public class RequestOriginTest {

    @Test
    public void thePortIsWrittenOnlyWhenItIsNotTheSchemesOwn() {
        Assert.assertEquals(RequestOrigin.of("https", "acme.example.org", 443, "/app"), "https://acme.example.org/app");
        Assert.assertEquals(RequestOrigin.of("https", "acme.example.org", 8443, "/app"),
                "https://acme.example.org:8443/app");
        Assert.assertEquals(RequestOrigin.of("http", "acme.example.org", 80, ""), "http://acme.example.org");
        Assert.assertEquals(RequestOrigin.of("http", "localhost", 8080, ""), "http://localhost:8080");
        Assert.assertEquals(RequestOrigin.of("http", "localhost", 443, ""), "http://localhost:443");
    }

    @Test
    public void aPortTheContainerDoesNotReportAndAMissingContextAreLeftOut() {
        Assert.assertEquals(RequestOrigin.of("https", "acme.example.org", 0, null), "https://acme.example.org");
        Assert.assertEquals(RequestOrigin.of("https", "acme.example.org", -1, "/app"), "https://acme.example.org/app");
    }

    @Test
    public void aRequestIsReadByItsFourParts() {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getScheme()).thenReturn("http");
        Mockito.when(request.getServerName()).thenReturn("localhost");
        Mockito.when(request.getServerPort()).thenReturn(8080);
        Mockito.when(request.getContextPath()).thenReturn("/trip");
        Assert.assertEquals(RequestOrigin.of(request), "http://localhost:8080/trip");
    }
}
