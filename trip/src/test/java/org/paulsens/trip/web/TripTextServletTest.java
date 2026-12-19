package org.paulsens.trip.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Locale;
import org.mockito.Mockito;
import org.paulsens.trip.action.TextCommands;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * {@link TripTextServlet}: the scripts' words as a script file, cached for a year only at the current address,
 * from the address alone.
 */
public class TripTextServletTest {

    private static HttpServletRequest request(final String language, final String version) {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getParameter("l")).thenReturn(language);
        Mockito.when(request.getParameter("v")).thenReturn(version);
        return request;
    }

    private static HttpServletResponse response(final StringWriter body) throws IOException {
        final HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
        Mockito.when(response.getWriter()).thenReturn(new PrintWriter(body));
        return response;
    }

    @Test
    public void theCurrentAddressIsAScriptCachedForAYear() throws IOException {
        final TextCommands.Script expected = TextCommands.scriptFor(Locale.forLanguageTag("es"));
        final StringWriter body = new StringWriter();
        final HttpServletResponse response = response(body);
        new TripTextServlet().doGet(request("es", expected.hash()), response);
        Assert.assertEquals(body.toString(), expected.text());
        Assert.assertTrue(body.toString().startsWith("window.TripText = (function (messages) {"));
        Assert.assertTrue(body.toString().contains("\"common.cancel\":\"Cancelar\""), body.toString());
        Mockito.verify(response).setContentType("text/javascript");
        Mockito.verify(response).setHeader("Cache-Control", ContentAddress.IMMUTABLE);
        Mockito.verify(response).setStatus(HttpServletResponse.SC_OK);
    }

    @Test
    public void anotherHashGetsTheWordsButNotForAYear() throws IOException {
        final StringWriter body = new StringWriter();
        final HttpServletResponse response = response(body);
        new TripTextServlet().doGet(request("hr-HR", "0123456789ab"), response);
        Assert.assertEquals(body.toString(), TextCommands.scriptFor(Locale.forLanguageTag("hr")).text());
        Mockito.verify(response).setHeader("Cache-Control", TripTextServlet.SHORT);
    }

    @Test
    public void aLanguageWeDoNotSpeakIsNotFound() throws IOException {
        final HttpServletResponse unknown = response(new StringWriter());
        new TripTextServlet().doGet(request("fr", null), unknown);
        Mockito.verify(unknown).sendError(HttpServletResponse.SC_NOT_FOUND);
        final HttpServletResponse missing = response(new StringWriter());
        new TripTextServlet().doGet(request(null, null), missing);
        Mockito.verify(missing).sendError(HttpServletResponse.SC_NOT_FOUND);
    }
}
