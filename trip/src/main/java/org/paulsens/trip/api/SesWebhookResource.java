package org.paulsens.trip.api;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.paulsens.trip.mail.MailEvents;
import org.paulsens.trip.mail.MailProblems;

/**
 * The mail service's bounce and complaint reports: {@code POST /api/webhooks/ses}, delivered by SNS
 * ({@code docs/mail-problems.md}).
 *
 * <p><b>Deliberately NOT {@code @TripApi}</b>, like the Stripe webhook: SNS holds no session and sends no CSRF
 * header. The authority is SNS's signature and the pinned topic, both checked by {@link MailEvents} before anything
 * in the body is used. SNS posts its JSON as {@code text/plain}, so any content type is accepted.
 *
 * <p>Answers: 404 where the deployment names no topic (the endpoint does not exist there); 413 for an oversize
 * body; 403 for a delivery that fails the signature or the topic; 200 for a confirmed subscription, a recorded
 * report or one with nothing to record; 503 when a confirmation or a record could not be completed, so that SNS
 * delivers it again.
 */
@Path("webhooks/ses")
public class SesWebhookResource extends BaseResource {
    /** An SES report is a few KB; anything bigger is not one. */
    static final long MAX_BYTES = 256 * 1024;

    private final MailEvents events;

    public SesWebhookResource() {
        this(MailEvents.getInstance());
    }

    /** Test seam: the deliveries' gate, with a topic and reader of the test's choosing. */
    SesWebhookResource(final MailEvents events) {
        this.events = events;
    }

    @Override
    protected String versionedType() {
        return MediaType.APPLICATION_JSON;
    }

    @POST
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.APPLICATION_JSON)
    public Response receive(@HeaderParam("Content-Length") final Long contentLength, final InputStream body)
            throws IOException {
        final Optional<byte[]> bytes = readUpload(body, contentLength, MAX_BYTES);
        if (bytes.isEmpty()) {
            return error(413, ApiErrors.PAYLOAD_TOO_LARGE, "Body too large.");
        }
        final MailEvents.Outcome outcome = events.receive(new String(bytes.get(), StandardCharsets.UTF_8),
                MailProblems.getInstance());
        return switch (outcome) {
            case NOT_CONFIGURED -> error(404, ApiErrors.NOT_FOUND, "Not found.");
            case REFUSED -> error(403, ApiErrors.FORBIDDEN, "Delivery refused.");
            case CONFIRM_FAILED, RECORD_FAILED -> Response.status(503).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("status", outcome.name(), "retry", true)).build();
            case CONFIRMED, RECORDED, IGNORED -> ok(Map.of("status", outcome.name()));
        };
    }
}
