package org.paulsens.trip.web;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.StorePictureCommands;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Local-mode serving of store product pictures: only keys under {@code storePictures/}, GET only, and every
 * refusal a 404 made BEFORE the store is asked, so the answer never says which keys exist.
 */
public class StorePictureServletTest {

    private static final String KEY = "storePictures/org-1/PRD0000001/1765000000000-480.jpg";
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, 1, 2, 3};

    private HttpServletRequest req;
    private HttpServletResponse resp;
    private ByteArrayOutputStream out;
    private AtomicInteger status;
    private StorePictureCommands pictures;
    private StorePictureServlet servlet;

    @BeforeMethod
    public void setUp() throws IOException {
        req = Mockito.mock(HttpServletRequest.class);
        final CapturedResponse captured = CapturedResponse.capture();
        resp = captured.response();
        out = captured.body();
        status = captured.status();
        pictures = Mockito.mock(StorePictureCommands.class);
        Mockito.when(pictures.localGet(KEY)).thenReturn(Optional.of(JPEG));
        servlet = new StorePictureServlet();
        servlet.setStorePictures(pictures);
    }

    @Test
    public void aStoredPictureIsServedAsAPublicJpeg() throws IOException {
        Mockito.when(req.getPathInfo()).thenReturn("/" + KEY);
        servlet.doGet(req, resp);
        Assert.assertEquals(status.get(), 200);
        Assert.assertEquals(out.toByteArray(), JPEG);
        Mockito.verify(resp).setContentType("image/jpeg");
        Mockito.verify(resp).setContentLength(JPEG.length);
        Mockito.verify(resp).setHeader("Cache-Control", "public, max-age=3600");
        Assert.assertEquals(servlet.prefix(), "storePictures/");
    }

    @Test
    public void aKeyNobodyStoredIs404() throws IOException {
        Mockito.when(req.getPathInfo()).thenReturn("/storePictures/org-1/PRD0000001/9-480.jpg");
        Mockito.when(pictures.localGet(ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        servlet.doGet(req, resp);
        Assert.assertEquals(status.get(), 404);
        Assert.assertEquals(out.size(), 0);
    }

    @DataProvider
    public Object[][] refusedPaths() {
        return new Object[][] {
            {null, "no path"},
            {"", "an empty path"},
            {"/", "no key"},
            {"/tripPictures/trip-1/1-480.jpg", "another feature's key"},
            {"/lodging/acc/a.jpg", "another feature's key"},
            {"/org/org-1/branding/logo-1.png", "another feature's key"},
            {"/storePicturesX/org-1/a.jpg", "a prefix that only looks alike"},
            {"/StorePictures/org-1/a.jpg", "the prefix in another case"},
            {"/storePictures/../tripPictures/trip-1/1-480.jpg", "a path that climbs out of the folder"},
            {"/storePictures/org-1/../../secret", "a path that climbs"},
            {"/..", "a bare climb"},
            {"//storePictures/org-1/a.jpg", "an absolute key"},
            {"//etc/passwd", "an absolute key"},
            {"/%2e%2e/storePictures/org-1/a.jpg", "an encoded climb before the prefix"},
            {"/x%2FstorePictures/org-1/a.jpg", "an encoded slash before the prefix"},
            {"/storePictures%2Forg-1%2Fa.jpg", "the prefix's own slash encoded"},
        };
    }

    @Test(dataProvider = "refusedPaths")
    public void anythingButAStorePictureKeyIs404BeforeTheStoreIsAsked(final String path, final String what)
            throws IOException {
        Mockito.when(req.getPathInfo()).thenReturn(path);
        Mockito.when(pictures.localGet(ArgumentMatchers.anyString())).thenReturn(Optional.of(JPEG));
        servlet.doGet(req, resp);
        Assert.assertEquals(status.get(), 404, what);
        Assert.assertEquals(out.size(), 0, what);
        Mockito.verify(pictures, Mockito.never()).localGet(ArgumentMatchers.anyString());
    }

    @Test
    public void anEncodedClimbInsideTheFolderNamesNoStoredKey() throws IOException {
        // The container decodes a path before a servlet sees it; text that still holds %2e%2e or %2F is a key's
        // own characters, and no key is stored under such a name.
        final String literal = "storePictures/org-1/%2e%2e%2Fsecret";
        Mockito.when(req.getPathInfo()).thenReturn("/" + literal);
        Mockito.when(pictures.localGet(literal)).thenReturn(Optional.empty());
        servlet.doGet(req, resp);
        Assert.assertEquals(status.get(), 404);
        Mockito.verify(pictures).localGet(literal);
        Mockito.verify(pictures, Mockito.never()).localGet(KEY);
    }

    @DataProvider
    public Object[][] otherMethods() {
        return new Object[][] {{"POST"}, {"PUT"}, {"DELETE"}};
    }

    @Test(dataProvider = "otherMethods")
    public void nothingButGetIsAnswered(final String method) throws IOException, ServletException {
        Mockito.when(req.getMethod()).thenReturn(method);
        Mockito.when(req.getProtocol()).thenReturn("HTTP/1.1");
        Mockito.when(req.getPathInfo()).thenReturn("/" + KEY);
        servlet.service(req, resp);
        Mockito.verify(resp).sendError(ArgumentMatchers.eq(HttpServletResponse.SC_METHOD_NOT_ALLOWED),
                ArgumentMatchers.anyString());
        Assert.assertEquals(out.size(), 0, "uploads never come through here");
        Mockito.verify(pictures, Mockito.never()).localGet(ArgumentMatchers.anyString());
    }

    @Test
    public void aGetThroughTheContainersDoorIsServed() throws IOException, ServletException {
        Mockito.when(req.getMethod()).thenReturn("GET");
        Mockito.when(req.getProtocol()).thenReturn("HTTP/1.1");
        Mockito.when(req.getPathInfo()).thenReturn("/" + KEY);
        servlet.service(req, resp);
        Assert.assertEquals(out.toByteArray(), JPEG);
    }
}
