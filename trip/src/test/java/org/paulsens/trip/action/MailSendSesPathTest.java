package org.paulsens.trip.action;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.mail.MailProblems;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.SendEmailRequest;
import software.amazon.awssdk.services.ses.model.SendEmailResponse;
import software.amazon.awssdk.services.ses.model.SendRawEmailRequest;
import software.amazon.awssdk.services.ses.model.SendRawEmailResponse;

import static org.paulsens.trip.util.TestWaits.captureStdout;

/**
 * The SES half of {@link MailCommands#send} -- everything past the local-mode guard.
 *
 * <p>The guard exists because a webtest once mailed a real inbox (see the comment in {@code send}), and the
 * whole unit suite runs local, so the request-building, attribution and error-mapping code below the guard was
 * never executed by any test. Local mode is flipped OFF here -- through {@link LocalMode}'s own resolved slot,
 * restored in a finally -- with the SES client mocked, so no mail can leave regardless.
 */
public class MailSendSesPathTest {

    private Object savedResolved;
    private SesClient ses;
    private MailCommands mail;

    @BeforeClass
    public void goProductionWithAMockedClient() throws Exception {
        // Resolve the DAO FIRST, while local mode is still on. This is load-bearing, not tidiness.
        //
        // DAO.inst is a JVM-wide singleton whose Persistence is chosen ONCE, at construction, from
        // FakeData.isLocal(). Flipping local mode below and letting something else touch the DAO afterwards
        // builds a PRODUCTION DAO -- and the audit trail is exactly such a thing: every send() here writes an
        // EMAIL record, DynamoAuditSink drains its queue on a background thread, and that thread calls
        // DAO.getInstance(). Get the order wrong and this test writes its fixtures ("Email 'S' sent") into
        // the real audit table, then leaves the singleton pointing at production for every test that follows
        // in the same JVM. It did exactly that on 2026-08-24; thirteen rows had to be deleted by hand.
        //
        // Touching it here latches the fake Persistence before the flip, so the singleton is already safe no
        // matter what order the classes run in -- which is why this cannot be left to whichever test happens
        // to go first.
        DAO.getInstance();
        assertPersistenceIsFake("before flipping local mode");
        // The same latch for the delivery problems' singleton: it picks its suppression list once, on first
        // use, and every send below asks it. First touched after the flip it would build the live mail client
        // and keep it for every class that follows in this JVM, whose "Try again" would then call the service.
        final Field suppression = MailProblems.class.getDeclaredField("suppression");
        suppression.setAccessible(true);
        Assert.assertFalse(suppression.get(MailProblems.getInstance()).getClass().getName().contains("Live"),
                "the delivery problems hold the live mail client: an earlier class built them outside local mode");

        final Field resolved = LocalMode.class.getDeclaredField("resolved");
        resolved.setAccessible(true);
        savedResolved = resolved.get(null);
        resolved.set(null, Boolean.FALSE);

        // And again after, because the assertion above only proves the ordering was right -- this one proves
        // the flip did not somehow rebuild it. If this ever fails, STOP: the next send writes to production.
        assertPersistenceIsFake("after flipping local mode");

        ses = Mockito.mock(SesClient.class);
        mail = new MailCommands(ses);
    }

    /**
     * Fails when the DAO singleton is holding a real {@code DynamoPersistence} -- the one state in which this
     * class's audit records leave the JVM. Checked by type rather than by asking {@code FakeData.isLocal()},
     * because the whole point here is that local mode is about to say "production" while the persistence
     * underneath must not.
     */
    private static void assertPersistenceIsFake(final String when) throws Exception {
        final Field inst = DAO.class.getDeclaredField("inst");
        inst.setAccessible(true);
        final Object dao = inst.get(null);
        Assert.assertNotNull(dao, "the DAO singleton must already be resolved " + when);
        // Read it off auditDao specifically: that is the exact object this class's records travel through,
        // so it is the one whose Persistence decides whether they leave the JVM. DAO keeps no persistence
        // field of its own -- it hands the one instance to each sub-DAO at construction.
        final Field auditDao = DAO.class.getDeclaredField("auditDao");
        auditDao.setAccessible(true);
        final Object audit = auditDao.get(dao);
        final Field persistence = audit.getClass().getDeclaredField("persistence");
        persistence.setAccessible(true);
        final String type = persistence.get(audit).getClass().getName();
        Assert.assertFalse(type.contains("DynamoPersistence"),
                "DAO persistence is " + type + " " + when + " -- this test would write audit records to the "
                        + "REAL DynamoDB audit table, and leave the singleton pointing there for the rest of "
                        + "the suite. Resolve the DAO before flipping local mode.");
    }

    @AfterClass(alwaysRun = true)
    public void restoreLocalMode() throws Exception {
        final Field resolved = LocalMode.class.getDeclaredField("resolved");
        resolved.setAccessible(true);
        resolved.set(null, savedResolved);
    }

    private static SendEmailResponse okResponse() {
        return (SendEmailResponse) SendEmailResponse.builder().messageId("ses-99")
                .sdkHttpResponse(software.amazon.awssdk.http.SdkHttpResponse.builder().statusCode(200).build())
                .build();
    }

    @Test
    public void aSendBuildsTheRequestAndAnswersTheResponse() {
        Mockito.clearInvocations(ses);
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());

        final SendEmailResponse response = mail.send("  Trips <no-reply@example.org>  ",
                "a@example.org, b@example.org", "bcc@example.org", "reply@example.org",
                "Subject", "<p>Body</p>", AuditActor.system());

        Assert.assertEquals(response.messageId(), "ses-99");
        final ArgumentCaptor<SendEmailRequest> req = ArgumentCaptor.forClass(SendEmailRequest.class);
        Mockito.verify(ses).sendEmail(req.capture());
        Assert.assertEquals(req.getValue().destination().toAddresses(),
                List.of("a@example.org", "b@example.org"), "the comma list splits into individual addresses");
        Assert.assertEquals(req.getValue().destination().bccAddresses(), List.of("bcc@example.org"));
        Assert.assertEquals(req.getValue().source(), "Trips <no-reply@example.org>", "the source is trimmed");
        Assert.assertEquals(req.getValue().replyToAddresses(), List.of("reply@example.org"));
    }

    @Test
    public void anAttachmentGoesOutAsOneRawMessage() {
        Mockito.clearInvocations(ses);
        Mockito.when(ses.sendRawEmail(ArgumentMatchers.any(SendRawEmailRequest.class))).thenReturn(
                (SendRawEmailResponse) SendRawEmailResponse.builder().messageId("raw-1").sdkHttpResponse(
                        software.amazon.awssdk.http.SdkHttpResponse.builder().statusCode(200).build()).build());

        Assert.assertTrue(mail.sendWithAttachment(" Trips <no-reply@example.org> ", "t@example.org, bad address",
                "ken@example.org", "Expense report: Rome", "<p>Hi</p>", "Rome - Expense Report.pdf",
                "%PDF-1.4".getBytes(StandardCharsets.US_ASCII), "application/pdf", AuditActor.system()));

        final ArgumentCaptor<SendRawEmailRequest> req = ArgumentCaptor.forClass(SendRawEmailRequest.class);
        Mockito.verify(ses).sendRawEmail(req.capture());
        final String mime = req.getValue().rawMessage().data().asUtf8String();
        Assert.assertTrue(mime.startsWith("From: Trips <no-reply@example.org>\r\nTo: t@example.org\r\n"),
                "the From is trimmed and the unusable recipient dropped: " + mime);
        Assert.assertTrue(mime.contains("Reply-To: ken@example.org"));
        Assert.assertTrue(mime.contains("filename=\"Rome - Expense Report.pdf\""));
    }

    @Test
    public void anAttachmentSendWithNoRecipientOrFromNeverCallsSes() {
        Mockito.clearInvocations(ses);
        Assert.assertFalse(mail.sendWithAttachment("f@example.org", " ", null, "S", "B", "r.pdf", new byte[0],
                "application/pdf", AuditActor.system()));
        Assert.assertFalse(mail.sendWithAttachment(" ", "t@example.org", null, "S", "B", "r.pdf", new byte[0],
                "application/pdf", AuditActor.system()));
        Mockito.verify(ses, Mockito.never()).sendRawEmail(ArgumentMatchers.any(SendRawEmailRequest.class));
    }

    @Test
    public void aFailedAttachmentSendAnswersFalse() {
        Mockito.when(ses.sendRawEmail(ArgumentMatchers.any(SendRawEmailRequest.class)))
                .thenThrow(new IllegalStateException("SES rejected it"));
        Assert.assertFalse(mail.sendWithAttachment("f@example.org", "t@example.org", null, "S", "B", "r.pdf",
                new byte[0], "application/pdf", AuditActor.system()));
    }

    /** No usable recipient is a data problem, not a retryable failure: SES must not even be called. */
    @Test
    public void anEmptyRecipientListShortCircuitsWithoutCallingSes() {
        Mockito.clearInvocations(ses);

        final SendEmailResponse response = mail.send("f@example.org", "   ", null, "r@example.org",
                "S", "B", AuditActor.system());

        Assert.assertNotNull(response, "an empty (not null, not failed) response keeps callers simple");
        Mockito.verify(ses, Mockito.never()).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
    }

    /**
     * The bug that stopped every internal notice on 2026-08-24: a null Reply-To must OMIT the header, not
     * send an empty one.
     *
     * <p>{@code replyToAddresses((String) null)} does not mean "unset" -- it builds a one-element list
     * holding null, and {@code hasReplyToAddresses()} then answers true, so SES is handed one blank address
     * and rejects the entire request with "Invalid email address .". Nothing about the failure names
     * Reply-To, and the notice it killed had a perfectly valid From and recipient.
     *
     * <p>Every internal-notice caller passes null here (registration moved/cancelled, new registration,
     * transaction, account created) because those setting slots have a From and a recipient but no Reply-To
     * to read. The tests above all passed a real address, which is why this went out.
     */
    @Test
    public void aNullReplyToOmitsTheHeaderRatherThanSendingAnEmptyOne() {
        Mockito.clearInvocations(ses);
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());

        Assert.assertNotNull(mail.send("f@example.org", "to@example.org", null, null,
                "S", "B", AuditActor.system()), "a notice with no Reply-To must still send");

        final ArgumentCaptor<SendEmailRequest> req = ArgumentCaptor.forClass(SendEmailRequest.class);
        Mockito.verify(ses).sendEmail(req.capture());
        Assert.assertTrue(req.getValue().replyToAddresses().isEmpty(),
                "a null Reply-To must produce NO addresses, not one null one");
        Assert.assertNull(req.getValue().returnPath(),
                "and no envelope sender either -- an empty returnPath fails the send the same way, and "
                        + "leaving it unset lets SES use the identity's own MAIL FROM domain");
    }

    /**
     * The bug behind every "Email address is not verified" in the audit trail until 2026-12-08: the Reply-To was
     * copied into ReturnPath, which SES verifies like the From, so an organization contact on an unverified domain
     * failed the whole send. Reply-To is never verified and must survive; ReturnPath must stay unset.
     */
    @Test
    public void anUnverifiedReplyToIsKeptAndNeverBecomesTheReturnPath() {
        Mockito.clearInvocations(ses);
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());

        Assert.assertNotNull(mail.send("f@example.org", "to@example.org", null, "carlos@unverified.example",
                "S", "B", AuditActor.system()));

        final ArgumentCaptor<SendEmailRequest> req = ArgumentCaptor.forClass(SendEmailRequest.class);
        Mockito.verify(ses).sendEmail(req.capture());
        Assert.assertEquals(req.getValue().replyToAddresses(), List.of("carlos@unverified.example"),
                "the Reply-To is where the traveler's answer goes, so it must be kept as given");
        Assert.assertNull(req.getValue().returnPath(),
                "an unverified ReturnPath makes SES refuse the whole message");
    }

    /**
     * The EMAIL record names the From and Reply-To SES was handed, success or failure: on 2026-12-08 the sender
     * of a two-week-old chat mail could only be found by reconstructing the settings and code live that day.
     */
    @Test
    public void theEmailRecordNamesTheFromAndReplyToItWasSentWith() {
        Mockito.doReturn(okResponse()).when(ses).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
        final String sent = org.paulsens.trip.util.TestWaits.captureStdout(() -> mail.send(
                " Trip Chat <no-reply@example.org> ", "to@example.org", null, "a@example.org, not an address",
                "Hello", "B", AuditActor.system()));
        Assert.assertTrue(sent.contains("Email 'Hello' sent. Response: 200. From: Trip Chat <no-reply@example.org>; "
                + "Reply-To: a@example.org"), "only the Reply-To SES actually got is named: " + sent);

        Mockito.doThrow(new IllegalStateException("Email address is not verified"))
                .when(ses).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
        final String failed;
        try {
            failed = org.paulsens.trip.util.TestWaits.captureStdout(() -> mail.send(
                    "f@example.org", "to@example.org", null, null, "S", "B", AuditActor.system()));
        } finally {
            // The mock is shared: a throwing stub left behind would fail the next test's own stubbing call.
            Mockito.reset(ses);
        }
        Assert.assertTrue(failed.contains("Unable to send email: Email address is not verified "
                + "(From: f@example.org; Reply-To: none)"), failed);
    }

    /** An attachment send records the same two addresses. */
    @Test
    public void anAttachmentSendRecordsItsFromAndReplyTo() {
        Mockito.doReturn(SendRawEmailResponse.builder().messageId("raw-1")
                .sdkHttpResponse(software.amazon.awssdk.http.SdkHttpResponse.builder().statusCode(200).build())
                .build()).when(ses).sendRawEmail(ArgumentMatchers.any(SendRawEmailRequest.class));
        final String out = org.paulsens.trip.util.TestWaits.captureStdout(() -> mail.sendWithAttachment(
                "f@example.org", "t@example.org", "ken@example.org", "Report", "B", "r.pdf", new byte[0],
                "application/pdf", AuditActor.system()));
        Assert.assertTrue(out.contains("sent with 'r.pdf'. Response: 200. From: f@example.org; "
                + "Reply-To: ken@example.org"), out);
    }

    /** An unusable Reply-To is dropped like an unusable recipient, rather than failing the whole send. */
    @Test
    public void anUnusableReplyToIsDroppedRatherThanFailingTheSend() {
        Mockito.clearInvocations(ses);
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());

        Assert.assertNotNull(mail.send("f@example.org", "to@example.org", null, "   ",
                "S", "B", AuditActor.system()));

        final ArgumentCaptor<SendEmailRequest> req = ArgumentCaptor.forClass(SendEmailRequest.class);
        Mockito.verify(ses).sendEmail(req.capture());
        Assert.assertTrue(req.getValue().replyToAddresses().isEmpty(), "blank Reply-To is no Reply-To");
    }

    /**
     * A blank From short-circuits like a blank recipient. SES answers a blank source with the SAME opaque
     * "Invalid email address ." as a blank Reply-To, so failing here is what makes the log say which one.
     */
    @Test
    public void aBlankFromShortCircuitsWithoutCallingSes() {
        Mockito.clearInvocations(ses);

        Assert.assertNotNull(mail.send("  ", "to@example.org", null, "r@example.org",
                "S", "B", AuditActor.system()));
        Mockito.verify(ses, Mockito.never()).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
    }

    /** An SES failure maps to a NULL response -- the signal the digest sender treats as retry-worthy. */
    @Test
    public void anSesFailureAnswersNullRatherThanThrowing() {
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class)))
                .thenThrow(new IllegalStateException("SES rejected it"));

        Assert.assertNull(mail.send("f@example.org", "to@example.org", null, "r@example.org",
                "S", "B", AuditActor.system()));
    }

    /**
     * The virtual-threads-era attribution semantics: the explicit parameter always wins, and a null actor
     * resolves through the bound {@code RequestContext} -- the send blocks on the bound thread, so the audit
     * is written where the identity is visible. (Unbound spawns still resolve nobody; that is why the
     * explicit-actor overloads exist and why {@code TripThreads.startAs} does.)
     */
    @Test
    public void aNullActorResolvesFromTheBoundRequestContext() throws Exception {
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
        final RequestContext bound = RequestContext.of(new AuditActor("bound@example.org", "b-1"));

        final String out = captureStdout(
                () -> ScopedValue.where(RequestContext.SCOPE, bound).run(this::sendWithNullActor));

        Assert.assertTrue(out.contains("bound@example.org"),
                "A null actor must resolve from the bound RequestContext, not record nobody: " + out);
    }

    private void sendWithNullActor() {
        mail.send("f@example.org", "to@example.org", null, "r@example.org", "S", "B", null);
    }

    /**
     * {@code sendLater} sends on a spawned thread, which is exactly where the CF-era send lost every EMAIL
     * record's actor. The record must name the actor the CALLER had: one passed explicitly wins over the
     * caller's own binding, and a null one is resolved on the caller's thread, before the spawn, not on the
     * spawned thread (which would find nobody, or whoever it was bound to). The caller's SITE goes along too: the
     * record names the organization of the site the request came in on when nothing else names one.
     */
    @Test
    public void aBackgroundSendRecordsTheCallersActor() {
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
        final MailCommands watched = Mockito.spy(new MailCommands(ses));
        final List<Thread> started = new java.util.concurrent.CopyOnWriteArrayList<>();
        Mockito.doAnswer(call -> keepStarted(started, call)).when(watched)
                .later(ArgumentMatchers.any(), ArgumentMatchers.any());
        final RequestContext caller = new RequestContext(new AuditActor("caller@example.org", "c-1"), null,
                TenancyFixtures.siteOf(org.paulsens.trip.dynamo.FakeData.BETA_ORG_ID));

        final String explicit = captureStdout(() -> ScopedValue.where(RequestContext.SCOPE, caller)
                .run(() -> sendLaterAndWait(watched, new AuditActor("registrant@example.org", "r-1"), started)));
        final String resolved = captureStdout(() -> ScopedValue.where(RequestContext.SCOPE, caller)
                .run(() -> sendLaterAndWait(watched, null, started)));

        Assert.assertEquals(started.size(), 2, "each send ran on a thread of its own");
        Assert.assertTrue(started.stream().noneMatch(Thread.currentThread()::equals));
        Assert.assertTrue(explicit.contains("registrant@example.org") && explicit.contains("Email 'Later' sent"),
                "the explicit actor names the background send's EMAIL record: " + explicit);
        Assert.assertFalse(explicit.contains("caller@example.org"), explicit);
        Assert.assertTrue(explicit.contains("org=" + org.paulsens.trip.dynamo.FakeData.BETA_ORG_ID),
                "the record keeps the organization of the caller's site: " + explicit);
        Assert.assertTrue(resolved.contains("caller@example.org") && resolved.contains("Email 'Later' sent"),
                "a null actor is the CALLER's, resolved before the spawn: " + resolved);
    }

    /**
     * A background send that throws before SES (the mail-problem read failing) has nobody to throw to: the caller
     * already had its answer. It leaves the same EMAIL FAILURE record a refusal does, so a store mail that never
     * went out still shows as unsent.
     */
    @Test
    public void aBackgroundSendThatThrowsLeavesAFailureRecord() {
        final MailCommands watched = Mockito.spy(new MailCommands(ses));
        final List<Thread> started = new java.util.concurrent.CopyOnWriteArrayList<>();
        Mockito.doAnswer(call -> keepStarted(started, call)).when(watched)
                .later(ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.doThrow(new IllegalStateException("mail-problem read failed")).when(watched).send(
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());

        final String logged = captureStdout(
                () -> sendLaterAndWait(watched, new AuditActor("buyer@example.org", "b-1"), started));

        Assert.assertTrue(logged.contains("Unable to send email: mail-problem read failed"), logged);
        Assert.assertTrue(logged.contains("FAILURE") && logged.contains("buyer@example.org"),
                "an EMAIL FAILURE record, by the actor the caller handed in: " + logged);
        Assert.assertTrue(logged.contains("later@example.org"), "against the recipient: " + logged);
    }

    private static Thread keepStarted(final List<Thread> started, final InvocationOnMock call) throws Throwable {
        final Thread thread = (Thread) call.callRealMethod();
        started.add(thread);
        return thread;
    }

    /** Sends in the background and waits for that thread, so the capture holds its EMAIL record. */
    private static void sendLaterAndWait(final MailCommands watched, final AuditActor actor,
            final List<Thread> started) {
        final int before = started.size();
        watched.sendLater("f@example.org", "later@example.org", null, null, "Later", "B", actor);
        try {
            started.get(before).join(Duration.ofSeconds(10));
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    /**
     * The merge itself: each recipient's already-personalized message, the SES sends fanned out one
     * StructuredTaskScope fork per recipient, and the response list in recipient order.
     */
    @Test
    public void sendMergedFansOutTheSends() {
        Mockito.clearInvocations(ses);
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
        final Person one = new Person();
        one.setEmail("one@example.org");
        final Person two = new Person();
        two.setEmail("two@example.org");

        final List<SendEmailResponse> out = new MailCommands(ses).sendMerged("f@example.org", null,
                "r@example.org", List.of(merged(one), merged(two)), AuditActor.system());

        Assert.assertEquals(out.size(), 2, "one response per usable recipient, in recipient order");
        Assert.assertEquals(out.get(0).messageId(), "ses-99");
        Mockito.verify(ses, Mockito.times(2)).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
    }

    /**
     * The fan-out is BOUNDED. One fork per recipient is fine; one in-flight SES call per recipient is not --
     * past the SDK's 50-connection pool (or SES's send quota) the surplus sends fail, and {@code send} maps a
     * failure to null, so an unbounded merge silently skips recipients. The mocked client records how many
     * sends overlap; the ceiling must be {@link MailCommands#MERGE_PARALLELISM} and every recipient must still
     * get a response, in order.
     */
    @Test
    public void aMergeKeepsAtMostMergeParallelismSendsInFlight() {
        Mockito.clearInvocations(ses);
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxSeen = new AtomicInteger();
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class)))
                .thenAnswer(invocation -> recordOverlap(inFlight, maxSeen));
        final List<MailCommands.Merged> recipients = new ArrayList<>();
        for (int i = 0; i < MERGE_RECIPIENTS; i++) {
            final Person person = new Person();
            person.setEmail("r" + i + "@example.org");
            recipients.add(merged(person));
        }

        final List<SendEmailResponse> out = new MailCommands(ses).sendMerged("f@example.org", null,
                "r@example.org", recipients, AuditActor.system());

        Assert.assertTrue(maxSeen.get() <= MailCommands.MERGE_PARALLELISM,
                "sends in flight at once must not exceed MERGE_PARALLELISM (" + MailCommands.MERGE_PARALLELISM
                        + "), saw " + maxSeen.get());
        Assert.assertTrue(maxSeen.get() > 1, "the merge must still run sends concurrently, saw " + maxSeen.get());
        Assert.assertEquals(out.size(), MERGE_RECIPIENTS, "one response per recipient");
        for (int i = 0; i < MERGE_RECIPIENTS; i++) {
            Assert.assertNotNull(out.get(i), "recipient " + i + " was silently skipped");
            Assert.assertEquals(out.get(i).messageId(), "ses-99", "recipient " + i);
        }
        Mockito.verify(ses, Mockito.times(MERGE_RECIPIENTS)).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
    }

    /** Three times the cap, so an unbounded fan-out overshoots it by a margin no scheduling jitter explains. */
    private static final int MERGE_RECIPIENTS = 3 * MailCommands.MERGE_PARALLELISM;

    /** Holds the "connection" for 30 ms so overlapping sends are actually observed overlapping. */
    private static SendEmailResponse recordOverlap(final AtomicInteger inFlight, final AtomicInteger maxSeen)
            throws InterruptedException {
        final int now = inFlight.incrementAndGet();
        maxSeen.accumulateAndGet(now, Math::max);
        try {
            Thread.sleep(30);
        } finally {
            inFlight.decrementAndGet();
        }
        return okResponse();
    }

    @Test
    public void sendMergedSkipsARecipientWithNoUsableAddress() {
        Mockito.clearInvocations(ses);
        final Person noAddress = new Person();
        noAddress.setEmail("not an address");

        Assert.assertTrue(mail.sendMerged("f@example.org", null, "r@example.org", List.of(merged(noAddress)),
                AuditActor.system()).isEmpty());
        Mockito.verify(ses, Mockito.never()).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
    }

    /** The bound-actor form sends the same way. */
    @Test
    public void sendMergedWithoutAnActorStillSends() {
        Mockito.clearInvocations(ses);
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
        final Person one = new Person();
        one.setEmail("one@example.org");

        Assert.assertEquals(mail.sendMerged("f@example.org", null, "r@example.org", List.of(merged(one))).size(), 1);
    }

    private static MailCommands.Merged merged(final Person to) {
        return new MailCommands.Merged(to, "S", "B");
    }

    // ------------------------------------------------------------------ delivery problems (docs/mail-problems.md)

    /**
     * An address with a recorded problem is left out of the request and the rest still go; with none left, SES is
     * never called and the answer is the empty response a missing address gets (nothing to retry).
     */
    @Test
    public void aProblemAddressIsLeftOutAndAloneSendsNothing() throws Exception {
        final String dead = "dead.ses.path@example.org";
        Assert.assertTrue(DAO.getInstance().saveMailProblem(
                new MailProblem(dead, MailProblem.Kind.BOUNCE, Instant.now(), "General", "m-1")));
        try {
            Mockito.clearInvocations(ses);
            Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
            mail.send("f@example.org", "ok@example.org, Dead One <" + dead.toUpperCase(Locale.ROOT) + ">",
                    dead, null, "S", "B", AuditActor.system());
            final ArgumentCaptor<SendEmailRequest> req = ArgumentCaptor.forClass(SendEmailRequest.class);
            Mockito.verify(ses).sendEmail(req.capture());
            Assert.assertEquals(req.getValue().destination().toAddresses(), List.of("ok@example.org"));
            Assert.assertEquals(req.getValue().destination().bccAddresses(), List.of(), "a dead Bcc is left out too");

            Mockito.clearInvocations(ses);
            final String audit = captureStdout(() -> Assert.assertNotNull(
                    mail.send("f@example.org", dead, null, null, "Lonely", "B", AuditActor.system())));
            Mockito.verify(ses, Mockito.never()).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
            Assert.assertTrue(audit.contains("not sent: the address is not working"), audit);
            Assert.assertFalse(mail.sendWithAttachment("f@example.org", dead, null, "S", "<p>B</p>", "a.pdf",
                    new byte[] {1}, "application/pdf", AuditActor.system()), "an attachment to it is not sent");
        } finally {
            DAO.getInstance().removeMailProblem(dead);
        }
    }

    /**
     * A working Bcc still gets its copy when every To is dead (the organization's payment copy, the operator's
     * report copy); with no working recipient at all the answer is the one {@link MailCommands#notSent} names.
     */
    @Test
    public void aWorkingBccStillGetsItsCopy() throws Exception {
        final String dead = "dead.to@example.org";
        Assert.assertTrue(DAO.getInstance().saveMailProblem(
                new MailProblem(dead, MailProblem.Kind.BOUNCE, Instant.now(), null, null)));
        try {
            Mockito.clearInvocations(ses);
            Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
            final String trail = captureStdout(() -> Assert.assertFalse(MailCommands.notSent(mail.send(
                    "f@example.org", dead, "copy@example.org", null, "Copy only", "B", AuditActor.system()))));
            Assert.assertTrue(trail.contains("copy@example.org"), "the record names the Bcc it went to: " + trail);
            final ArgumentCaptor<SendEmailRequest> req = ArgumentCaptor.forClass(SendEmailRequest.class);
            Mockito.verify(ses).sendEmail(req.capture());
            Assert.assertEquals(req.getValue().destination().toAddresses(), List.of());
            Assert.assertEquals(req.getValue().destination().bccAddresses(), List.of("copy@example.org"));

            Mockito.clearInvocations(ses);
            Assert.assertTrue(MailCommands.notSent(mail.send("f@example.org", dead, dead, null, "S", "B",
                    AuditActor.system())));
            Assert.assertTrue(MailCommands.notSent(mail.send("f@example.org", dead, null, null, "S", "B",
                    AuditActor.system())));
            Assert.assertTrue(MailCommands.notSent(mail.send("f@example.org", "no-at-sign", null, null, "S", "B",
                    AuditActor.system())), "an unusable address alone is nothing to send to");
            Assert.assertTrue(MailCommands.notSent(mail.send(" ", "ok@example.org", null, null, "S", "B",
                    AuditActor.system())), "no From");
            Mockito.verify(ses, Mockito.never()).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
            Assert.assertTrue(MailCommands.notSent(null), "a refused or failed send");
            Assert.assertFalse(MailCommands.notSent(okResponse()));
        } finally {
            DAO.getInstance().removeMailProblem(dead);
        }
    }

    /** The sign-in code is attempted whatever was reported: a wrong report must never lock anyone out. */
    @Test
    public void anEssentialSendIgnoresTheProblem() throws Exception {
        final String dead = "dead.essential@example.org";
        Assert.assertTrue(DAO.getInstance().saveMailProblem(
                new MailProblem(dead, MailProblem.Kind.COMPLAINT, Instant.now(), "abuse", null)));
        try {
            Mockito.clearInvocations(ses);
            Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
            Assert.assertEquals(mail.sendEssential("f@example.org", dead, null, null, "Code", "123456", null)
                    .messageId(), "ses-99");
            Mockito.verify(ses).sendEmail(ArgumentMatchers.any(SendEmailRequest.class));
        } finally {
            DAO.getInstance().removeMailProblem(dead);
        }
    }

    /** Every send names the configuration set once one is set, and none while the setting is blank. */
    @Test
    public void theConfigurationSetIsNamedOnlyWhenSet() {
        final String key = KnownSettings.MAIL_CONFIGURATION_SET.getName();
        Mockito.when(ses.sendEmail(ArgumentMatchers.any(SendEmailRequest.class))).thenReturn(okResponse());
        Mockito.when(ses.sendRawEmail(ArgumentMatchers.any(SendRawEmailRequest.class))).thenReturn(
                (SendRawEmailResponse) SendRawEmailResponse.builder().messageId("raw-1").sdkHttpResponse(
                        software.amazon.awssdk.http.SdkHttpResponse.builder().statusCode(200).build()).build());
        try {
            Mockito.clearInvocations(ses);
            mail.send("f@example.org", "a@example.org", null, null, "S", "B", AuditActor.system());
            final ArgumentCaptor<SendEmailRequest> blank = ArgumentCaptor.forClass(SendEmailRequest.class);
            Mockito.verify(ses).sendEmail(blank.capture());
            Assert.assertNull(blank.getValue().configurationSetName());

            Assert.assertTrue(DAO.getInstance().saveConfig(new Config(key, " trip-mail ", null, null, null, null)));
            Mockito.clearInvocations(ses);
            mail.send("f@example.org", "a@example.org", null, null, "S", "B", AuditActor.system());
            mail.sendWithAttachment("f@example.org", "a@example.org", null, "S", "<p>B</p>", "a.pdf",
                    new byte[] {1}, "application/pdf", AuditActor.system());
            final ArgumentCaptor<SendEmailRequest> named = ArgumentCaptor.forClass(SendEmailRequest.class);
            Mockito.verify(ses).sendEmail(named.capture());
            Assert.assertEquals(named.getValue().configurationSetName(), "trip-mail");
            final ArgumentCaptor<SendRawEmailRequest> raw = ArgumentCaptor.forClass(SendRawEmailRequest.class);
            Mockito.verify(ses).sendRawEmail(raw.capture());
            Assert.assertEquals(raw.getValue().configurationSetName(), "trip-mail");
        } finally {
            DAO.getInstance().saveConfig(new Config(key, "", null, null, null, null));
        }
    }
}
