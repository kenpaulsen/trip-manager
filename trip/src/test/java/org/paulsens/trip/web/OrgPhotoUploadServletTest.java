package org.paulsens.trip.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.OrgPhotos;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.media.UploadRateLimiter;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The wire contract of the "Choose a Photo" dialog's upload endpoint: every refusal it makes itself (no header, no
 * session, no file, too large), each of {@link OrgPhotos}' own as its status and code, and what a stored photo
 * answers. Who may and whose photo it becomes are {@code OrgPhotosTest}'s: here the bean is a mock, and the test
 * holds that the endpoint hands it nothing from the request but the bytes and the file's name.
 */
public class OrgPhotoUploadServletTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] BYTES = {1, 2, 3};

    private HttpServletRequest req;
    private HttpServletResponse resp;
    private ByteArrayOutputStream out;
    private AtomicInteger status;
    private Caller caller;
    private OrgPhotos photos;
    private OrgPhotoUploadServlet servlet;

    @BeforeMethod
    public void setUp() throws IOException, ServletException {
        req = Mockito.mock(HttpServletRequest.class);
        resp = Mockito.mock(HttpServletResponse.class);
        out = new ByteArrayOutputStream();
        status = new AtomicInteger(200);
        photos = Mockito.mock(OrgPhotos.class);
        caller = new Caller(Person.Id.from("uploader"), false, new AuditActor("uploader@example.com", "uploader"),
                new PrivilegeCommands());
        servlet = new OrgPhotoUploadServlet() {
            @Override
            protected Caller callerOf(final HttpServletRequest request) {
                return caller;
            }
        };
        servlet.setPhotos(photos);
        Mockito.when(photos.mayUpload(ArgumentMatchers.any())).thenReturn(true);
        Mockito.when(resp.getOutputStream()).thenReturn(CapturedResponse.streamInto(out));
        Mockito.doAnswer(call -> status.getAndSet(call.getArgument(0)))
                .when(resp).setStatus(ArgumentMatchers.anyInt());
        Mockito.when(req.getHeader(MediaUploadServlet.CSRF_HEADER)).thenReturn("1");
        Mockito.when(req.getScheme()).thenReturn("http");
        Mockito.when(req.getServerName()).thenReturn("localhost");
        Mockito.when(req.getServerPort()).thenReturn(8080);
        Mockito.when(req.getContextPath()).thenReturn("");
        // Whatever else a request carries: none of it may reach the bean.
        Mockito.when(req.getParameter(ArgumentMatchers.anyString())).thenReturn("another-organization");
        final Part part = part("hill.jpg", BYTES.length);
        Mockito.when(req.getPart("file")).thenReturn(part);
    }

    private JsonNode post() throws IOException {
        out.reset();
        servlet.doPost(req, resp);
        return MAPPER.readTree(out.toByteArray());
    }

    private static Part part(final String name, final long size) throws IOException {
        final Part part = Mockito.mock(Part.class);
        Mockito.when(part.getSize()).thenReturn(size);
        Mockito.when(part.getSubmittedFileName()).thenReturn(name);
        Mockito.when(part.getInputStream()).thenReturn(new ByteArrayInputStream(BYTES));
        return part;
    }

    private void refuses(final OrgPhotos.Refusal refusal, final int expectedStatus, final String code)
            throws IOException {
        Mockito.when(photos.upload(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenReturn(new OrgPhotos.Upload(null, null, refusal, "Why not."));
        final JsonNode body = post();
        Assert.assertEquals(body.get("error").asText(), code);
        Assert.assertEquals(body.get("message").asText(), "Why not.");
        Assert.assertEquals(status.get(), expectedStatus);
    }

    @Test
    public void aStoredPhotoAnswersItsAddressAndTheBeanGetsOnlyTheBytesAndTheName() throws Exception {
        final MediaItem item = new MediaItem("m1", "org-photos/1.jpg", "hill", "d", "image/jpeg", 3L,
                OrgPhotos.SLOT, 0, LocalDateTime.now(), "uploader@example.com", null, null, null);
        Mockito.when(photos.upload(caller, BYTES, "hill.jpg", "http://localhost:8080"))
                .thenReturn(new OrgPhotos.Upload(item, "http://localhost:8080/album-library/org-photos/1.jpg",
                        null, null));
        final JsonNode body = post();
        Assert.assertEquals(status.get(), 200);
        Assert.assertEquals(body.get("id").asText(), "m1");
        Assert.assertEquals(body.get("url").asText(), "http://localhost:8080/album-library/org-photos/1.jpg");
        Assert.assertEquals(body.get("title").asText(), "hill");
        Mockito.verify(req, Mockito.never()).getParameter(ArgumentMatchers.anyString());
        Mockito.verify(resp).setContentType("application/json;charset=UTF-8");
    }

    /** Who may is settled before the file is asked for: the container reads the whole upload to answer getPart. */
    @Test
    public void somebodyWhoMayNotAddIsAnswered403AndTheFileIsNeverAskedFor() throws Exception {
        Mockito.when(photos.mayUpload(caller)).thenReturn(false);
        Assert.assertEquals(post().get("error").asText(), "forbidden");
        Assert.assertEquals(status.get(), 403);
        Mockito.verify(req, Mockito.never()).getPart(ArgumentMatchers.anyString());
        Mockito.verify(req, Mockito.never()).getParts();
        Mockito.verify(req, Mockito.never()).getInputStream();
        Mockito.verify(photos, Mockito.never()).upload(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    /** One person's uploads have an allowance, and one past it is answered before its file is asked for. */
    @Test
    public void anUploadPastTheAllowanceIsAnswered429AndItsFileIsNeverAskedFor() throws Exception {
        final UploadRateLimiter one = new UploadRateLimiter(1, 600);
        servlet = new OrgPhotoUploadServlet() {
            @Override
            protected Caller callerOf(final HttpServletRequest request) {
                return caller;
            }

            @Override
            protected UploadRateLimiter limiter() {
                return one;
            }
        };
        servlet.setPhotos(photos);
        refuses(OrgPhotos.Refusal.NOT_A_PICTURE, 415, "not_a_picture");
        Assert.assertEquals(post().get("error").asText(), "rate_limited");
        Assert.assertEquals(status.get(), 429);
        Mockito.verify(resp).setHeader(ArgumentMatchers.eq("Retry-After"), ArgumentMatchers.anyString());
        Mockito.verify(req, Mockito.times(1)).getPart("file");
    }

    @Test
    public void missingCsrfHeaderIs403AndNothingIsRead() throws Exception {
        Mockito.when(req.getHeader(MediaUploadServlet.CSRF_HEADER)).thenReturn(null);
        Assert.assertEquals(post().get("error").asText(), "csrf");
        Assert.assertEquals(status.get(), 403);
        Mockito.verify(req, Mockito.never()).getPart(ArgumentMatchers.anyString());
        Mockito.verifyNoInteractions(photos);
    }

    @Test
    public void anonymousIs401() throws Exception {
        caller = new Caller(null, false, new AuditActor(null, null), new PrivilegeCommands());
        Assert.assertEquals(post().get("error").asText(), "not_authenticated");
        Assert.assertEquals(status.get(), 401);
        Mockito.verifyNoInteractions(photos);
    }

    @Test
    public void noFileAnUnreadableUploadAndAFileOverTheLimitAreRefusedBeforeTheBean() throws Exception {
        Mockito.when(req.getPart("file")).thenReturn(null);
        Assert.assertEquals(post().get("error").asText(), "no_file");
        Assert.assertEquals(status.get(), 400);

        final Part empty = part("a.jpg", 0);
        Mockito.when(req.getPart("file")).thenReturn(empty);
        Assert.assertEquals(post().get("error").asText(), "no_file");

        Mockito.when(req.getPart("file")).thenThrow(new ServletException("not multipart"));
        Assert.assertEquals(post().get("error").asText(), "bad_request");
        Assert.assertEquals(status.get(), 400);

        // The container's own limit (max-file-size in the live web.xml) surfaces as IllegalStateException.
        Mockito.reset(req);
        Mockito.when(req.getHeader(MediaUploadServlet.CSRF_HEADER)).thenReturn("1");
        Mockito.when(req.getPart("file")).thenThrow(new IllegalStateException("too big"));
        JsonNode body = post();
        Assert.assertEquals(body.get("error").asText(), "too_large");
        Assert.assertEquals(body.get("message").asText(), "Too large: photos can be at most 16 MB.");
        Assert.assertEquals(status.get(), 413);

        // A part the container let through but over this endpoint's own figure: its size is asked, not its bytes.
        Mockito.reset(req);
        Mockito.when(req.getHeader(MediaUploadServlet.CSRF_HEADER)).thenReturn("1");
        final Part large = part("big.jpg", OrgPhotos.MAX_UPLOAD_BYTES + 1);
        Mockito.when(req.getPart("file")).thenReturn(large);
        body = post();
        Assert.assertEquals(body.get("error").asText(), "too_large");
        Assert.assertEquals(status.get(), 413);
        Mockito.verify(large, Mockito.never()).getInputStream();
        Mockito.verify(photos, Mockito.never()).upload(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    public void eachOfTheBeansRefusalsHasItsOwnStatusAndCode() throws Exception {
        refuses(OrgPhotos.Refusal.NOT_ALLOWED, 403, "forbidden");
        refuses(OrgPhotos.Refusal.TOO_LARGE, 413, "too_large");
        refuses(OrgPhotos.Refusal.NOT_A_PICTURE, 415, "not_a_picture");
        refuses(OrgPhotos.Refusal.REJECTED, 422, "rejected");
        refuses(OrgPhotos.Refusal.NOT_STORED, 503, "store");
    }

    @Test
    public void aBeanThatThrowsIsAnswered503() throws Exception {
        Mockito.when(photos.upload(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any())).thenThrow(new IllegalStateException("store down"));
        Assert.assertEquals(post().get("error").asText(), "store");
        Assert.assertEquals(status.get(), 503);
    }
}
