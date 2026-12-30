package org.paulsens.trip.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.OrgPhotos;
import org.paulsens.trip.api.Beans;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.media.UploadRateLimiter;

/**
 * The upload endpoint of the "Choose a Photo" dialog: {@code POST /org-photo-upload} takes ONE picture from a
 * person's device and adds it to the organization's own photos ({@link OrgPhotos}), answering its address for the
 * page to put in a field.
 *
 * <p>A dedicated XHR servlet with its own {@code multipart-config} (declared in the live web.xml, sibling repo)
 * for the same reason as {@link MediaUploadServlet}: the dialog is mounted on every signed-in page, and none of
 * those pages' forms may go multipart (Tomcat's {@code maxPartCount} counts ordinary fields).
 *
 * <p>The request carries the same-origin {@link MediaUploadServlet#CSRF_HEADER} and a signed-in session, and
 * NOTHING that says whose photo it is or where it goes: the owner is the organization whose site the request came
 * to, and who may is {@link OrgPhotos}' one gate, both decided there. A slot, an organization or a key in the
 * request would be ignored, so none is read.
 */
@Slf4j
public class OrgPhotoUploadServlet extends HttpServlet {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int UNPROCESSABLE = 422;
    private static final int TOO_MANY_REQUESTS = 429;
    /** One allowance for every upload here, whichever request brings it; sized as a chat's photo uploads are. */
    private static final UploadRateLimiter LIMITER = new UploadRateLimiter(
            UploadRateLimiter.CHAT_UPLOADS_PER_WINDOW, UploadRateLimiter.CHAT_WINDOW_SECONDS);

    /** Resolved on first use ({@link #photos}); tests replace it. */
    private transient OrgPhotos photos;

    @Override
    protected void doPost(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
        if (req.getHeader(MediaUploadServlet.CSRF_HEADER) == null) {
            error(resp, HttpServletResponse.SC_FORBIDDEN, "csrf",
                    "Missing " + MediaUploadServlet.CSRF_HEADER + " header.");
            return;
        }
        final Caller caller = callerOf(req);
        if (!caller.isAuthenticated()) {
            error(resp, HttpServletResponse.SC_UNAUTHORIZED, "not_authenticated",
                    Text.get("api.shared.signInRequired"));
            return;
        }
        // Who may is asked before the file is: getPart has the container read and keep the whole upload.
        // OrgPhotos.upload asks again, for a caller that reaches it any other way. Answering before the body is
        // read is accepted for what it costs: the container reads only so much of an unread body before it
        // closes the connection, so with a large file this answer's reason may not reach the browser, and the
        // page then shows its general "could not be uploaded" message. The same holds for the allowance below.
        if (!photos().mayUpload(caller)) {
            error(resp, HttpServletResponse.SC_FORBIDDEN, "forbidden", Text.get("feedback.albumLibrary.gate"));
            return;
        }
        // An allowance of its own per person, the size of the one a chat's photo uploads have, and likewise
        // asked before the file is read.
        final String who = caller.personId().getValue();
        if (!limiter().allow(who)) {
            resp.setHeader("Retry-After", Integer.toString(limiter().retryAfterSeconds(who)));
            error(resp, TOO_MANY_REQUESTS, "rate_limited", Text.get("api.chat.tooManyUploads"));
            return;
        }
        final Part part;
        try {
            part = req.getPart("file");
        } catch (final IllegalStateException ex) {
            // The container's multipart limit tripped (a file bigger than max-file-size in web.xml).
            error(resp, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "too_large", OrgPhotos.tooLarge());
            return;
        } catch (final ServletException | RuntimeException ex) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, "bad_request", Text.get("api.shared.uploadUnreadable"));
            return;
        }
        if (part == null || part.getSize() == 0) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, "no_file", Text.get("server.uploads.noFile"));
            return;
        }
        // Before a byte is read into memory: the part's own size, which the container measured.
        if (part.getSize() > OrgPhotos.MAX_UPLOAD_BYTES) {
            error(resp, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "too_large", OrgPhotos.tooLarge());
            return;
        }
        final byte[] bytes;
        try (InputStream in = part.getInputStream()) {
            bytes = in.readNBytes((int) OrgPhotos.MAX_UPLOAD_BYTES + 1);
        }
        final OrgPhotos.Upload upload;
        try {
            upload = photos().upload(caller, bytes, part.getSubmittedFileName(), RequestOrigin.of(req));
        } catch (final RuntimeException ex) {
            log.error("An organization photo upload failed", ex);
            error(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "store", Text.get("server.uploads.notStored"));
            return;
        }
        if (upload.item() == null) {
            error(resp, statusOf(upload.refusal()), codeOf(upload.refusal()), upload.message());
            return;
        }
        json(resp, HttpServletResponse.SC_OK, Map.of("id", upload.item().getId(), "url", upload.url(),
                "title", upload.item().getTitle()));
    }

    private static int statusOf(final OrgPhotos.Refusal refusal) {
        return switch (refusal) {
            case NOT_ALLOWED -> HttpServletResponse.SC_FORBIDDEN;
            case TOO_LARGE -> HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE;
            case NOT_A_PICTURE -> HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE;
            case REJECTED -> UNPROCESSABLE;
            case NOT_STORED -> HttpServletResponse.SC_SERVICE_UNAVAILABLE;
        };
    }

    private static String codeOf(final OrgPhotos.Refusal refusal) {
        return switch (refusal) {
            case NOT_ALLOWED -> "forbidden";
            case TOO_LARGE -> "too_large";
            case NOT_A_PICTURE -> "not_a_picture";
            case REJECTED -> "rejected";
            case NOT_STORED -> "store";
        };
    }

    /** Seam for tests; production resolves the caller from the request's session. */
    protected Caller callerOf(final HttpServletRequest req) {
        return Caller.of(req.getSession(false));
    }

    /** Seam for tests: how many uploads a person may make in a while. */
    protected UploadRateLimiter limiter() {
        return LIMITER;
    }

    /** Seam for tests. */
    void setPhotos(final OrgPhotos orgPhotos) {
        this.photos = orgPhotos;
    }

    private OrgPhotos photos() {
        OrgPhotos found = photos;
        if (found == null) {
            // Resolved lazily so tests can inject; Beans.get selects with Any (the @FacesConfig trap).
            found = Beans.get(OrgPhotos.class);
            photos = found;
        }
        return found;
    }

    private static void error(final HttpServletResponse resp, final int status, final String code,
            final String message) throws IOException {
        json(resp, status, Map.of("error", code, "message", message == null ? "" : message));
    }

    private static void json(final HttpServletResponse resp, final int status, final Map<String, Object> body)
            throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=UTF-8");
        MAPPER.writeValue(resp.getOutputStream(), body);
    }
}
