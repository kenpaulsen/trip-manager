package org.paulsens.trip.mail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.util.Env;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.messagemanager.sns.SnsMessageManager;
import software.amazon.awssdk.messagemanager.sns.model.SnsMessage;
import software.amazon.awssdk.messagemanager.sns.model.SnsNotification;
import software.amazon.awssdk.messagemanager.sns.model.SnsSubscriptionConfirmation;
import software.amazon.awssdk.regions.Region;

/**
 * The mail service's bounce and complaint reports, as they reach {@code POST /api/webhooks/ses}
 * ({@code docs/mail-problems.md}): SES publishes them to one SNS topic, and SNS delivers each to the app.
 *
 * <p>The endpoint answers without a sign-in, so its authority is the delivery itself, checked in this order and
 * before anything in it is believed: the SNS signature (the certificate is fetched only from the region's own SNS
 * host, by the SDK's message manager), then the topic, which must be the ONE topic this deployment names
 * ({@link #TOPIC_VAR}). Nothing else is read from a delivery that fails either check. What a verified report may do
 * is narrow: record that an address bounced permanently or complained. It never sends, never reads a person, and
 * never removes a record.
 *
 * <p>Locally there is no SNS: the topic is {@link #LOCAL_TOPIC} and a delivery is read without a signature, so the
 * browser tests can report a bounce. That reader is chosen by {@link LocalMode} alone, which defaults to production
 * and is never inferred, so a deployment cannot reach it.
 */
@Slf4j
public final class MailEvents {
    /** The environment variable naming the deployment's topic; unset, the endpoint answers 404. */
    public static final String TOPIC_VAR = "TRIP_MAIL_EVENTS_TOPIC_ARN";
    /** The topic a local run accepts, unsigned. */
    public static final String LOCAL_TOPIC = "arn:aws:sns:local:000000000000:trip-mail-events";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration CONFIRM_TIMEOUT = Duration.ofSeconds(10);
    /** Built once and shared, on virtual threads (threading.md: a per-call client leaks a selector thread). */
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(CONFIRM_TIMEOUT)
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    private static final MailEvents INSTANCE = LocalMode.isLocal()
            ? new MailEvents(LOCAL_TOPIC, MailEvents::readUnsigned, uri -> true)
            : new MailEvents(Env.setting(TOPIC_VAR), new Verified()::parse, MailEvents::confirmOverHttp);

    /** What a delivery came to, for the endpoint's answer. */
    public enum Outcome {
        /** No topic is configured: the endpoint does not exist here. */
        NOT_CONFIGURED,
        /** The signature or the topic did not check out: nothing in the delivery was used. */
        REFUSED,
        /** The subscription was confirmed. */
        CONFIRMED,
        /** A confirmation that could not be completed; SNS sends it again. */
        CONFIRM_FAILED,
        /** Every permanent problem in the report was recorded (possibly none: a soft bounce, a delivery). */
        RECORDED,
        /** A problem could not be stored; answering with an error makes SNS deliver the report again. */
        RECORD_FAILED,
        /** A verified delivery that is neither (an unsubscribe confirmation). */
        IGNORED
    }

    /** Reads a delivery's body: the SDK's verifying parser, or the local unsigned one. Public as a test seam. */
    @FunctionalInterface
    public interface Reader {
        SnsMessage read(String body);
    }

    /** Visits a subscription's confirmation link; true when SNS accepted it. Public as a test seam. */
    @FunctionalInterface
    public interface Confirmer {
        boolean confirm(URI subscribeUrl);
    }

    private final String topic;
    private final Reader reader;
    private final Confirmer confirmer;

    /** Test seam: the topic, the reader and the confirmer to use. Production uses {@link #getInstance}. */
    public MailEvents(final String topic, final Reader reader, final Confirmer confirmer) {
        this.topic = topic;
        this.reader = reader;
        this.confirmer = confirmer;
    }

    public static MailEvents getInstance() {
        return INSTANCE;
    }

    /** Whether this deployment names a topic, i.e. whether the endpoint exists. */
    public boolean configured() {
        return topic != null && !topic.isBlank();
    }

    /** Handles one delivery, recording through {@code problems}. Never throws. */
    public Outcome receive(final String body, final MailProblems problems) {
        if (!configured()) {
            return Outcome.NOT_CONFIGURED;
        }
        final SnsMessage message;
        try {
            message = reader.read(body);
        } catch (final RuntimeException ex) {
            log.warn("Refused a mail-events delivery: {}", ex.getMessage());
            return Outcome.REFUSED;
        }
        if (message == null || !topic.equals(message.topicArn())) {
            log.warn("Refused a mail-events delivery for topic {}", message == null ? null : message.topicArn());
            return Outcome.REFUSED;
        }
        if (message instanceof SnsSubscriptionConfirmation confirmation) {
            return confirm(confirmation);
        }
        if (message instanceof SnsNotification notification) {
            return record(notification, problems);
        }
        return Outcome.IGNORED;
    }

    private Outcome confirm(final SnsSubscriptionConfirmation confirmation) {
        final URI url = confirmation.subscribeUrl();
        if (!isSnsUrl(url)) {
            log.warn("Refused a mail-events subscription link off the SNS host: {}", url);
            return Outcome.REFUSED;
        }
        final boolean confirmed = confirmer.confirm(url);
        log.info("Mail-events subscription to {} {}", topic, confirmed ? "confirmed" : "NOT confirmed");
        return confirmed ? Outcome.CONFIRMED : Outcome.CONFIRM_FAILED;
    }

    private static Outcome record(final SnsNotification notification, final MailProblems problems) {
        boolean all = true;
        for (final MailProblem problem : problemsIn(notification.message())) {
            all &= problems.record(problem);
        }
        return all ? Outcome.RECORDED : Outcome.RECORD_FAILED;
    }

    /**
     * The PERMANENT problems one SES report names: each recipient of a permanent bounce, each recipient of a
     * complaint. A temporary bounce (a full mailbox), a delivery and anything unreadable name none. Both of SES's
     * report shapes are read: a configuration set's event ({@code eventType}) and an identity's notification
     * ({@code notificationType}).
     */
    static List<MailProblem> problemsIn(final String report) {
        final JsonNode event;
        try {
            event = JSON.readTree(report == null ? "" : report);
        } catch (final IOException ex) {
            log.warn("Unreadable mail-events report");
            return List.of();
        }
        if (event == null) {
            return List.of();
        }
        final String type = event.path("eventType").asText(event.path("notificationType").asText(""));
        final String messageId = text(event.path("mail").path("messageId"));
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "bounce" -> bounces(event.path("bounce"), messageId);
            case "complaint" -> complaints(event.path("complaint"), messageId);
            default -> List.of();
        };
    }

    private static List<MailProblem> bounces(final JsonNode bounce, final String messageId) {
        if (!"Permanent".equalsIgnoreCase(bounce.path("bounceType").asText(""))) {
            return List.of();
        }
        return recipients(bounce.path("bouncedRecipients"), MailProblem.Kind.BOUNCE, when(bounce),
                text(bounce.path("bounceSubType")), messageId);
    }

    private static List<MailProblem> complaints(final JsonNode complaint, final String messageId) {
        return recipients(complaint.path("complainedRecipients"), MailProblem.Kind.COMPLAINT, when(complaint),
                text(complaint.path("complaintFeedbackType")), messageId);
    }

    private static List<MailProblem> recipients(final JsonNode list, final MailProblem.Kind kind, final Instant at,
            final String detail, final String messageId) {
        final List<MailProblem> found = new ArrayList<>();
        for (final JsonNode recipient : list) {
            final String address = MailProblem.addressOf(text(recipient.path("emailAddress")));
            if (address != null) {
                found.add(new MailProblem(address, kind, at, detail, messageId));
            }
        }
        return found;
    }

    /** When the report says it happened; now when it does not say, or says it unreadably. */
    private static Instant when(final JsonNode report) {
        final String stamp = text(report.path("timestamp"));
        try {
            return stamp == null ? Instant.now() : Instant.parse(stamp);
        } catch (final DateTimeParseException ex) {
            return Instant.now();
        }
    }

    private static String text(final JsonNode node) {
        final String value = node.isTextual() ? node.asText().trim() : null;
        return (value == null || value.isEmpty()) ? null : value;
    }

    /**
     * Whether a subscription link points at SNS itself: https, on an {@code sns.<region>.amazonaws.com} host. The
     * link sits inside the signed text, so this is a second lock, not the first: the app must never fetch a URL a
     * delivery merely names.
     */
    static boolean isSnsUrl(final URI url) {
        if (url == null || !"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null) {
            return false;
        }
        final String host = url.getHost().toLowerCase(Locale.ROOT);
        return Region.regions().stream().anyMatch(region -> host.equals("sns." + region.id() + ".amazonaws.com"));
    }

    static boolean confirmOverHttp(final URI url) {
        try {
            final HttpResponse<Void> response = HTTP.send(HttpRequest.newBuilder(url).timeout(CONFIRM_TIMEOUT)
                    .GET().build(), HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (final IOException ex) {
            log.warn("Could not confirm the mail-events subscription", ex);
            return false;
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * The local reader: the delivery's own fields, unsigned. Only {@link LocalMode} picks it ({@link #INSTANCE}).
     */
    static SnsMessage readUnsigned(final String body) {
        final JsonNode node;
        try {
            node = JSON.readTree(body);
        } catch (final IOException ex) {
            throw new IllegalArgumentException("not JSON", ex);
        }
        final String type = node.path("Type").asText("");
        final String topicArn = node.path("TopicArn").asText(null);
        if ("SubscriptionConfirmation".equals(type)) {
            return SnsSubscriptionConfirmation.builder().topicArn(topicArn)
                    .subscribeUrl(URI.create(node.path("SubscribeURL").asText("")))
                    .message(node.path("Message").asText(null)).build();
        }
        return SnsNotification.builder().topicArn(topicArn).messageId(node.path("MessageId").asText(null))
                .message(node.path("Message").asText(null)).build();
    }

    /** The deployment's reader: the SDK verifies the signature against the region's SNS certificate. */
    static final class Verified {
        private volatile SnsMessageManager manager;

        SnsMessage parse(final String body) {
            return manager().parseMessage(body);
        }

        private SnsMessageManager manager() {
            SnsMessageManager current = manager;
            if (current == null) {
                synchronized (this) {
                    current = manager;
                    if (current == null) {
                        current = SnsMessageManager.builder().region(Env.awsRegion())
                                .httpClient(ApacheHttpClient.builder().build()).build();
                        manager = current;
                    }
                }
            }
            return current;
        }
    }
}
