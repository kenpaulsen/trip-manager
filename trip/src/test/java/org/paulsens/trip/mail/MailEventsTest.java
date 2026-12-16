package org.paulsens.trip.mail;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.MailProblem;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.messagemanager.sns.model.SnsMessage;
import software.amazon.awssdk.messagemanager.sns.model.SnsNotification;
import software.amazon.awssdk.messagemanager.sns.model.SnsSubscriptionConfirmation;
import software.amazon.awssdk.messagemanager.sns.model.SnsUnsubscribeConfirmation;

/** The bounce and complaint reports and their gate ({@code docs/mail-problems.md}). */
public class MailEventsTest {
    private static final String TOPIC = "arn:aws:sns:us-west-2:123456789012:trip-mail-events";

    static String bounce(final String type, final String... to) {
        return "{\"eventType\":\"Bounce\",\"mail\":{\"messageId\":\"m-1\"},\"bounce\":{\"bounceType\":\"" + type
                + "\",\"bounceSubType\":\"General\",\"timestamp\":\"2026-12-12T10:00:00.000Z\","
                + "\"bouncedRecipients\":[" + recipients(to) + "]}}";
    }

    static String complaint(final String... to) {
        return "{\"notificationType\":\"Complaint\",\"mail\":{\"messageId\":\"m-2\"},\"complaint\":{"
                + "\"complaintFeedbackType\":\"abuse\",\"timestamp\":\"2026-12-13T08:30:00Z\","
                + "\"complainedRecipients\":[" + recipients(to) + "]}}";
    }

    private static String recipients(final String... to) {
        final List<String> out = new ArrayList<>();
        for (final String address : to) {
            out.add("{\"emailAddress\":\"" + address + "\"}");
        }
        return String.join(",", out);
    }

    @Test
    public void aPermanentBounceNamesEachRecipient() {
        final List<MailProblem> found = MailEvents.problemsIn(bounce("Permanent", "A@Example.com", "b@example.com"));
        Assert.assertEquals(found.size(), 2);
        Assert.assertEquals(found.getFirst().address(), "a@example.com", "stored lower case");
        Assert.assertEquals(found.getFirst().kind(), MailProblem.Kind.BOUNCE);
        Assert.assertEquals(found.getFirst().detail(), "General");
        Assert.assertEquals(found.getFirst().messageId(), "m-1");
        Assert.assertEquals(found.getFirst().at(), Instant.parse("2026-12-12T10:00:00Z"));
    }

    @Test
    public void aTemporaryBounceADeliveryAndJunkNameNobody() {
        Assert.assertTrue(MailEvents.problemsIn(bounce("Transient", "a@example.com")).isEmpty(),
                "a full mailbox works again tomorrow");
        Assert.assertTrue(MailEvents.problemsIn(bounce("Undetermined", "a@example.com")).isEmpty());
        Assert.assertTrue(MailEvents.problemsIn("{\"eventType\":\"Delivery\"}").isEmpty());
        Assert.assertTrue(MailEvents.problemsIn("not json").isEmpty());
        Assert.assertTrue(MailEvents.problemsIn(null).isEmpty());
        Assert.assertTrue(MailEvents.problemsIn("").isEmpty());
        Assert.assertTrue(MailEvents.problemsIn(bounce("Permanent", " ")).isEmpty(), "a blank recipient is no one");
    }

    @Test
    public void aComplaintNamesItsRecipientsInEitherShape() {
        final List<MailProblem> found = MailEvents.problemsIn(complaint("c@example.com"));
        Assert.assertEquals(found.size(), 1);
        Assert.assertEquals(found.getFirst().kind(), MailProblem.Kind.COMPLAINT);
        Assert.assertEquals(found.getFirst().detail(), "abuse");
        final MailProblem undated = MailEvents.problemsIn("{\"eventType\":\"Complaint\",\"complaint\":{"
                + "\"timestamp\":\"yesterday\",\"complainedRecipients\":[{\"emailAddress\":\"d@example.com\"}]}}")
                .getFirst();
        Assert.assertNotNull(undated.at(), "an unreadable time is now");
        Assert.assertNull(undated.detail());
        Assert.assertNull(undated.messageId());
    }

    @Test
    public void onlySnsHostsAreFetched() {
        Assert.assertTrue(MailEvents.isSnsUrl(URI.create("https://sns.us-west-2.amazonaws.com/?Action=Confirm")));
        Assert.assertTrue(MailEvents.isSnsUrl(URI.create("https://sns.ap-southeast-1.amazonaws.com/x")));
        Assert.assertFalse(MailEvents.isSnsUrl(URI.create("http://sns.us-west-2.amazonaws.com/")), "https only");
        Assert.assertFalse(MailEvents.isSnsUrl(URI.create("https://sns.us-west-2.amazonaws.com.evil.example/")));
        Assert.assertFalse(MailEvents.isSnsUrl(URI.create("https://evil.example/sns.us-west-2.amazonaws.com")));
        Assert.assertFalse(MailEvents.isSnsUrl(URI.create("https://s3.us-west-2.amazonaws.com/")));
        Assert.assertFalse(MailEvents.isSnsUrl(URI.create("https://sns.evil.amazonaws.com/")));
        Assert.assertFalse(MailEvents.isSnsUrl(URI.create("mailto:a@example.com")));
        Assert.assertFalse(MailEvents.isSnsUrl(null));
    }

    @Test
    public void noTopicMeansNoEndpoint() {
        final MailEvents events = new MailEvents(null, MailEventsTest::neverRead, MailEventsTest::neverFetch);
        Assert.assertFalse(events.configured());
        Assert.assertEquals(events.receive("{}", MailProblems.getInstance()), MailEvents.Outcome.NOT_CONFIGURED);
        Assert.assertFalse(new MailEvents(" ", null, null).configured());
    }

    @Test
    public void aDeliveryThatFailsItsSignatureOrNamesAnotherTopicIsRefused() {
        final MailEvents unsigned = new MailEvents(TOPIC, MailEventsTest::badSignature, MailEventsTest::neverFetch);
        Assert.assertEquals(unsigned.receive("{}", MailProblems.getInstance()), MailEvents.Outcome.REFUSED);

        final String report = bounce("Permanent", "other.topic@example.com");
        final MailEvents other = new MailEvents(TOPIC, body -> notification(
                "arn:aws:sns:us-west-2:999999999999:someone-else", report), MailEventsTest::neverFetch);
        Assert.assertEquals(other.receive("{}", MailProblems.getInstance()), MailEvents.Outcome.REFUSED);
        Assert.assertTrue(DAO.getInstance().getMailProblem("other.topic@example.com", Cached.NO).isEmpty(),
                "nothing from a refused delivery is used");
        Assert.assertEquals(new MailEvents(TOPIC, body -> null, null).receive("{}", MailProblems.getInstance()),
                MailEvents.Outcome.REFUSED);
    }

    @Test
    public void aSubscriptionIsConfirmedOnlyOnAnSnsLink() {
        final List<URI> fetched = new ArrayList<>();
        final URI sns = URI.create("https://sns.us-west-2.amazonaws.com/?Action=ConfirmSubscription&Token=t");
        final MailEvents ok = new MailEvents(TOPIC, body -> confirmation(sns), url -> fetched.add(url));
        Assert.assertEquals(ok.receive("{}", MailProblems.getInstance()), MailEvents.Outcome.CONFIRMED);
        Assert.assertEquals(fetched, List.of(sns));

        final MailEvents failing = new MailEvents(TOPIC, body -> confirmation(sns), url -> false);
        Assert.assertEquals(failing.receive("{}", MailProblems.getInstance()), MailEvents.Outcome.CONFIRM_FAILED);

        final MailEvents offHost = new MailEvents(TOPIC, body -> confirmation(URI.create("https://evil.example/")),
                MailEventsTest::neverFetch);
        Assert.assertEquals(offHost.receive("{}", MailProblems.getInstance()), MailEvents.Outcome.REFUSED);

        final MailEvents unsubscribed = new MailEvents(TOPIC,
                body -> SnsUnsubscribeConfirmation.builder().topicArn(TOPIC).build(), url -> false);
        Assert.assertEquals(unsubscribed.receive("{}", MailProblems.getInstance()), MailEvents.Outcome.IGNORED);
    }

    @Test
    public void aVerifiedReportIsRecordedAndAFailedRecordAsksForRedelivery() {
        final String address = "recorded.report@example.com";
        final MailEvents events = new MailEvents(TOPIC, body -> notification(TOPIC, body), null);
        try {
            Assert.assertEquals(events.receive(bounce("Permanent", address), MailProblems.getInstance()),
                    MailEvents.Outcome.RECORDED);
            Assert.assertEquals(DAO.getInstance().getMailProblem(address, Cached.NO).orElseThrow().kind(),
                    MailProblem.Kind.BOUNCE);
            Assert.assertEquals(events.receive(bounce("Transient", "nobody@example.com"),
                    MailProblems.getInstance()), MailEvents.Outcome.RECORDED, "nothing to record is still done");

            final MailProblems refusing = new MailProblems(a -> true) {
                @Override
                public boolean record(final MailProblem problem) {
                    return false;
                }
            };
            Assert.assertEquals(events.receive(complaint(address), refusing), MailEvents.Outcome.RECORD_FAILED);
        } finally {
            MailProblems.getInstance().tryAgain(address, AuditActor.system());
        }
    }

    @Test
    public void theLocalReaderReadsTheDeliveryUnsigned() {
        final SnsMessage note = MailEvents.readUnsigned("{\"Type\":\"Notification\",\"TopicArn\":\""
                + MailEvents.LOCAL_TOPIC + "\",\"MessageId\":\"n-1\",\"Message\":\"hello\"}");
        Assert.assertTrue(note instanceof SnsNotification);
        Assert.assertEquals(note.topicArn(), MailEvents.LOCAL_TOPIC);
        Assert.assertEquals(note.message(), "hello");
        final SnsMessage confirm = MailEvents.readUnsigned("{\"Type\":\"SubscriptionConfirmation\",\"TopicArn\":\"t\","
                + "\"SubscribeURL\":\"https://sns.us-west-2.amazonaws.com/x\"}");
        Assert.assertEquals(((SnsSubscriptionConfirmation) confirm).subscribeUrl().getHost(),
                "sns.us-west-2.amazonaws.com");
        Assert.assertThrows(IllegalArgumentException.class, () -> MailEvents.readUnsigned("{nope"));
    }

    @Test
    public void localRunsAcceptTheLocalTopicOnly() {
        Assert.assertTrue(MailEvents.getInstance().configured(), "the suite runs local");
        Assert.assertEquals(MailEvents.getInstance().receive("{\"Type\":\"Notification\",\"TopicArn\":\""
                + TOPIC + "\",\"Message\":\"{}\"}", MailProblems.getInstance()), MailEvents.Outcome.REFUSED);
    }

    /** The deployment's reader refuses what is not a signed SNS delivery, before fetching any certificate. */
    @Test
    public void theVerifyingReaderRefusesAnUnsignedBody() {
        final MailEvents.Verified verified = new MailEvents.Verified();
        Assert.assertThrows(RuntimeException.class, () -> verified.parse("{\"Type\":\"Notification\"}"));
        Assert.assertThrows(RuntimeException.class, () -> verified.parse("not json"));
    }

    @Test
    public void anUnreachableConfirmationLinkIsNotConfirmed() {
        Assert.assertFalse(MailEvents.confirmOverHttp(URI.create("http://127.0.0.1:9/confirm")));
    }

    private static SnsMessage neverRead(final String body) {
        throw new AssertionError("an unconfigured endpoint read a body");
    }

    private static boolean neverFetch(final URI url) {
        throw new AssertionError("fetched " + url);
    }

    private static SnsMessage badSignature(final String body) {
        throw new IllegalStateException("signature mismatch");
    }

    private static SnsNotification notification(final String topic, final String message) {
        return SnsNotification.builder().topicArn(topic).messageId("n-1").message(message).build();
    }

    private static SnsSubscriptionConfirmation confirmation(final URI url) {
        return SnsSubscriptionConfirmation.builder().topicArn(TOPIC).subscribeUrl(url).token("t").build();
    }
}
