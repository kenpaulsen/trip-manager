package org.paulsens.trip.api;

import jakarta.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.mail.MailEvents;
import org.paulsens.trip.mail.MailProblems;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.messagemanager.sns.model.SnsSubscriptionConfirmation;

/** {@code POST /api/webhooks/ses} in a local run: the local topic, unsigned ({@code docs/mail-problems.md}). */
public class SesWebhookResourceTest extends ResourceTestSupport {
    private static final String TOPIC = "arn:aws:sns:us-west-2:123456789012:trip-mail-events";

    private Response post(final String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return resource(new SesWebhookResource()).receive((long) bytes.length, new ByteArrayInputStream(bytes));
    }

    private static String delivery(final String topic, final String report) {
        return "{\"Type\":\"Notification\",\"TopicArn\":\"" + topic + "\",\"MessageId\":\"n-1\",\"Message\":"
                + quoted(report) + "}";
    }

    private static String quoted(final String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String bounce(final String type, final String to) {
        return "{\"eventType\":\"Bounce\",\"bounce\":{\"bounceType\":\"" + type + "\",\"bouncedRecipients\":"
                + "[{\"emailAddress\":\"" + to + "\"}]},\"mail\":{\"messageId\":\"m-1\"}}";
    }

    @Test
    public void aPermanentBounceOnTheLocalTopicIsRecorded() throws IOException {
        final String address = "webhook.bounce@example.com";
        try {
            assertOk(post(delivery(MailEvents.LOCAL_TOPIC, bounce("Permanent", address))));
            Assert.assertTrue(DAO.getInstance().getMailProblem(address, Cached.NO).isPresent());
        } finally {
            MailProblems.getInstance().tryAgain(address, AuditActor.system());
        }
    }

    @Test
    public void anotherTopicIsForbiddenAndRecordsNothing() throws IOException {
        final String address = "webhook.other@example.com";
        assertError(post(delivery("arn:aws:sns:us-west-2:1:x", bounce("Permanent", address))), 403,
                ApiErrors.FORBIDDEN);
        assertError(post("not json"), 403, ApiErrors.FORBIDDEN);
        Assert.assertTrue(DAO.getInstance().getMailProblem(address, Cached.NO).isEmpty());
    }

    @Test
    public void withNoTopicTheEndpointDoesNotExist() throws IOException {
        final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertError(resource(new SesWebhookResource(new MailEvents(null, null, null)))
                .receive((long) body.length, new ByteArrayInputStream(body)), 404, ApiErrors.NOT_FOUND);
    }

    @Test
    public void aSubscriptionIsConfirmedOrAskedForAgain() throws IOException {
        final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        final URI sns = URI.create("https://sns.us-west-2.amazonaws.com/?Action=ConfirmSubscription");
        assertOk(resource(new SesWebhookResource(new MailEvents(TOPIC, text -> confirmation(sns), url -> true)))
                .receive((long) body.length, new ByteArrayInputStream(body)));
        final Response again = resource(new SesWebhookResource(new MailEvents(TOPIC, text -> confirmation(sns),
                url -> false))).receive((long) body.length, new ByteArrayInputStream(body));
        Assert.assertEquals(again.getStatus(), 503, "SNS sends the confirmation again");
    }

    private static SnsSubscriptionConfirmation confirmation(final URI url) {
        return SnsSubscriptionConfirmation.builder().topicArn(TOPIC).subscribeUrl(url).build();
    }

    @Test
    public void anOversizeBodyIsRefusedUnread() throws IOException {
        final byte[] big = new byte[(int) SesWebhookResource.MAX_BYTES + 1];
        assertError(resource(new SesWebhookResource()).receive((long) big.length, new ByteArrayInputStream(big)),
                413, ApiErrors.PAYLOAD_TOO_LARGE);
    }
}
