package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.StructuredTaskScope;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.api.Beans;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.PageVersions;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.mail.MailProblems;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.EmailAddresses;
import org.paulsens.trip.util.TripThreads;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.Body;
import software.amazon.awssdk.services.ses.model.Content;
import software.amazon.awssdk.services.ses.model.Destination;
import software.amazon.awssdk.services.ses.model.IdentityType;
import software.amazon.awssdk.services.ses.model.Message;
import software.amazon.awssdk.services.ses.model.RawMessage;
import software.amazon.awssdk.services.ses.model.SendEmailRequest;
import software.amazon.awssdk.services.ses.model.SendEmailResponse;
import software.amazon.awssdk.services.ses.model.SendRawEmailRequest;
import software.amazon.awssdk.services.ses.model.SendRawEmailResponse;

/**
 * This class contains methods that perform mail actions.
 */
@SuppressWarnings("unused")
@Slf4j
@Named("mail")
@ApplicationScoped
public class MailCommands {
    final DAO dao = DAO.getInstance();
    /**
     * The single place a managed template id turns into a template row. Constructed rather than injected:
     * the senders below run on background threads with no CDI request context, and this bean holds no
     * per-request state of its own (its caller seam is only used by the authoring methods).
     */
    private final TemplateCommands templates = new TemplateCommands();
    /** Client-level timeouts replace the per-call orTimeout the CF era needed; a hung send fails, not hangs. */
    private static final Duration ATTEMPT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);
    /**
     * How many SES sends a mail merge keeps in flight at once. Package-private so the fan-out test can read it.
     *
     * <p>Without a cap the merge forks one virtual thread per recipient and every one of them calls
     * {@code sendEmail} at the same instant. The SDK's default Apache pool holds 50 connections with a 10 s
     * acquisition timeout, and SES enforces a per-second send quota, so a merge larger than the pool against a
     * slow SES -- or one that trips the quota -- surfaces as exceptions. {@link #send} maps every exception to
     * null and logs it, which means over-subscription does not fail the merge: it silently drops recipients.
     * Eight keeps well under both limits and still finishes a few-hundred-recipient merge in seconds.
     */
    static final int MERGE_PARALLELISM = 8;

    final SesClient client;

    public MailCommands() {
        this(SesClient.builder()
                .region(Region.US_WEST_2)
                // Default chain: finds the ECS task role / instance role in AWS, and ~/.aws [default] on a laptop.
                .credentialsProvider(DefaultCredentialsProvider.builder().build())
                .overrideConfiguration(o -> o.apiCallAttemptTimeout(ATTEMPT_TIMEOUT).apiCallTimeout(CALL_TIMEOUT))
                .build());
    }

    /** Test seam: the SES path (request shape, audit attribution, error mapping) is untestable without it. */
    MailCommands(final SesClient client) {
        this.client = client;
    }

    /** The SES memos. Instance-level: production reads them only through {@link #siteVerifiedDomains} and {@link
     *  #siteVerifiedAddresses}, i.e. through the ONE CDI instance, so per-instance is one SES call per window. */
    private final VerifiedMemo verifiedDomains = new VerifiedMemo(IdentityType.DOMAIN);
    private final VerifiedMemo verifiedAddresses = new VerifiedMemo(IdentityType.EMAIL_ADDRESS);
    private static final long VERIFIED_DOMAINS_TTL_MS = 10 * 60 * 1000L;
    /** The local-mode stand-in for SES's verified domains ({@link #siteVerifiedDomains}); tests compare to it. */
    public static final List<String> LOCAL_SENDING_DOMAINS =
            List.of("centerforpeacewest.com", "example.com", "unitetrip.com", "visitqueenofpeace.com");
    /** The local-mode stand-in for SES's individually verified addresses ({@link #siteVerifiedAddresses}). */
    public static final List<String> LOCAL_SENDING_ADDRESSES = List.of("office@example.org");

    /**
     * The domain identities SES has VERIFIED for sending, sorted -- what every From-domain dropdown and sending
     * check chooses among. THE place that decides local vs SES: local mode answers {@link #LOCAL_SENDING_DOMAINS}
     * (SES stays untouched off AWS, the same stance as {@link #send}) without resolving this bean, because
     * {@code Beans.get} needs a CDI container the unit-test JVM does not have; production asks the CDI
     * instance's {@link #verifiedSendingDomains()}.
     */
    public static List<String> siteVerifiedDomains() {
        return FakeData.isLocal() ? LOCAL_SENDING_DOMAINS : Beans.get(MailCommands.class).verifiedSendingDomains();
    }

    /**
     * The SES path of {@link #siteVerifiedDomains}, which callers go through (this one asks SES even in local
     * mode): memoized for ten minutes, and an SES failure answers the previous result when there is one rather
     * than emptying a dropdown mid-edit. Needs {@code ses:ListIdentities} + {@code
     * ses:GetIdentityVerificationAttributes} on the task role.
     */
    public List<String> verifiedSendingDomains() {
        return verifiedDomains.get();
    }

    /**
     * The single ADDRESSES SES has verified (identities verified one mailbox at a time rather than by domain),
     * lowercased and sorted: what lets an organization's external Contact Email be its From once a site admin
     * vouches for it (docs/org-admin.md, "The organization's sending address"). Local mode answers {@link
     * #LOCAL_SENDING_ADDRESSES}; the SES path has the domain list's memo and serve-stale behavior.
     */
    public static List<String> siteVerifiedAddresses() {
        return FakeData.isLocal() ? LOCAL_SENDING_ADDRESSES
                : Beans.get(MailCommands.class).verifiedSendingAddresses();
    }

    /** The SES path of {@link #siteVerifiedAddresses}; see {@link #verifiedSendingDomains()}. */
    public List<String> verifiedSendingAddresses() {
        return verifiedAddresses.get();
    }

    /** One identity type's verified list: memoized for {@link #verifiedDomainsTtlMs}, stale on a failure. */
    private final class VerifiedMemo {
        private final IdentityType type;
        private List<String> value;
        private long loadedAt;

        VerifiedMemo(final IdentityType type) {
            this.type = type;
        }

        synchronized List<String> get() {
            final long now = System.currentTimeMillis();
            if (value != null && now - loadedAt < verifiedDomainsTtlMs()) {
                return value;
            }
            try {
                value = fetchVerified(type);
                loadedAt = now;
            } catch (final RuntimeException ex) {
                log.error("Unable to list verified SES identities of type {}{}", type,
                        value != null ? " (serving stale)" : "", ex);
                return value != null ? value : List.of();
            }
            return value;
        }
    }

    /**
     * For the deep health check: lists one identity, which proves the SES endpoint answers and the task role's
     * grant works, and throws when either does not. Unlike {@link #verifiedSendingDomains()} nothing is memoized
     * or swallowed: a stale answer would pass a broken deployment. Sends nothing.
     */
    public void probeSes(final Duration timeout) {
        client.listIdentities(b -> b.maxItems(1).overrideConfiguration(o -> o.apiCallTimeout(timeout)));
    }

    /** Seam: tests shrink the window to force a refresh (and the serve-stale-on-failure branch). */
    long verifiedDomainsTtlMs() {
        return VERIFIED_DOMAINS_TTL_MS;
    }

    private List<String> fetchVerified(final IdentityType type) {
        final List<String> identities = new ArrayList<>();
        String token = null;
        do {
            final String nextToken = token;
            final var page = client.listIdentities(b -> b.identityType(type).nextToken(nextToken));
            identities.addAll(page.identities());
            token = page.nextToken();
        } while (token != null && !token.isBlank());
        final List<String> verified = new ArrayList<>();
        // The verification-attributes call caps at 100 identities per request.
        for (int i = 0; i < identities.size(); i += 100) {
            final List<String> chunk = identities.subList(i, Math.min(i + 100, identities.size()));
            final var attrs = client.getIdentityVerificationAttributes(b -> b.identities(chunk))
                    .verificationAttributes();
            for (final var entry : attrs.entrySet()) {
                if (entry.getValue().verificationStatus()
                        == software.amazon.awssdk.services.ses.model.VerificationStatus.SUCCESS) {
                    verified.add(entry.getKey().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        Collections.sort(verified);
        return verified;
    }

    /**
     * Sends one email -- blocking, on the caller's (virtual) thread -- recording {@code who} asked for it.
     *
     * <p>There is deliberately no form without an actor, and the explicit parameter always wins. A null falls
     * back to {@link AuditActor#current()}, which since the virtual-threads migration reads the bound
     * {@code RequestContext} ScopedValue -- correct on a request thread and inside {@code StructuredTaskScope}
     * forks -- but still finds nobody on a plain spawn or an unbound scheduler thread. That failure mode is why
     * the parameter exists: an anonymous EMAIL record is indistinguishable from a correct one until somebody
     * reads the trail, and exactly that cost this application every EMAIL record between the Phase 10 rework
     * and 2026-07-28.
     *
     * <p>The caller always knows who is asking. When nobody is -- the daily digest, a scheduled job -- the
     * answer is {@link AuditActor#system()}, which says so, rather than an empty actor, which does not.
     *
     * <p>An address the mail service has reported as not working ({@code docs/mail-problems.md}) is left out, with
     * an {@code EMAIL} record saying so; a working Bcc still gets its copy. When no usable, working recipient is
     * left, or no From is configured, nothing is sent and the answer is one {@link #notSent} recognizes: there is
     * nothing to retry. A refused or failed send answers null. Mail that must reach the person whatever was
     * reported goes through {@link #sendEssential}.
     *
     * <p>NOTE: a mail merge (one personalized message per person) goes through {@link #sendMerged}.
     */
    public SendEmailResponse send(
            final String from,
            final String to,
            final String bcc,
            final String replyTo,
            final String subjectStr,
            final String bodyStr,
            final AuditActor who) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        final String reachableTo = reachable(to, subjectStr, actor);
        final String reachableBcc = reachable(bcc, subjectStr, actor);
        // A working Bcc still gets its copy when every To is dead: the organization's payment copy and the
        // platform operator's copy of a report are promised whatever happens to the main recipient.
        if (reachableTo == null && (reachableBcc == null || reachableBcc.isBlank())) {
            return NOT_SENT;
        }
        return sendNow(from, reachableTo, reachableBcc, replyTo, subjectStr, bodyStr, actor);
    }

    /**
     * {@link #send}, OFF the caller's thread: for a notice nobody waits on (a registration's two mails, the
     * new-account note, the store's mails), so the request answers without its SES round trips (about 150 ms
     * each). The actor is resolved HERE, on the caller's thread, and handed to the spawn explicitly: resolving it
     * after the spawn is the bug that anonymized every EMAIL record until 2026-07-28 (a plain spawn is unbound).
     * Everything a caller composes (recipients, words, language) is composed before this call; only the send
     * itself, with its mail-problem check and its EMAIL record, runs later. A send still in flight when the task
     * stops is lost with no record, which is why the sign-in code ({@link #sendEssential}) never comes here: the
     * person waits for it, and the page reports its failure.
     */
    public void sendLater(
            final String from,
            final String to,
            final String bcc,
            final String replyTo,
            final String subjectStr,
            final String bodyStr,
            final AuditActor who) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        later(actor, () -> sendInBackground(from, to, bcc, replyTo, subjectStr, bodyStr, actor));
    }

    /**
     * Starts one background send bound to the caller's request context with {@code actor} as its actor
     * ({@code threading.md}: work that outlives its request re-binds its identity). The whole context, not
     * {@code TripThreads.startAs}'s actor alone: the EMAIL record takes its organization from the request's SITE when
     * nothing else names one ({@code AuditEventBuilder}), so a registration on an organization's site keeps that
     * organization on its record. Package-private so the store's test flow can run it inline and count its sends.
     */
    Thread later(final AuditActor actor, final Runnable task) {
        final RequestContext context = callersContextAs(actor);
        return TripThreads.start(() -> ScopedValue.where(RequestContext.SCOPE, context).run(task));
    }

    /** The caller's request context (site, language, role) acting as {@code actor}; a bare one off a request. */
    private static RequestContext callersContextAs(final AuditActor actor) {
        if (!RequestContext.SCOPE.isBound()) {
            return RequestContext.of(actor);
        }
        final RequestContext caller = RequestContext.SCOPE.get();
        return new RequestContext(actor, caller.userRole(), caller.site(), caller.locale());
    }

    private void sendInBackground(final String from, final String to, final String bcc, final String replyTo,
            final String subjectStr, final String bodyStr, final AuditActor actor) {
        try {
            send(from, to, bcc, replyTo, subjectStr, bodyStr, actor);
        } catch (final RuntimeException ex) {
            // send records an SES failure itself; this is anything before it (the mail-problem read). A blocking
            // caller saw that throw and could say the mail was not sent; nobody is waiting here, so the EMAIL
            // FAILURE record is the only trace of it, where a refusal's is.
            logException(actor, to, ex, "From: " + from + "; Reply-To: " + (replyTo == null ? "none" : replyTo));
        }
    }

    /**
     * What {@link #send} answers when it sent nothing and there is nothing to retry: no usable, working recipient
     * (every address unusable or with a recorded mail problem), or no From configured. Compared by identity
     * ({@link #notSent}). Local mode's deliberate no-send answers a different, fresh response: it is not a failure.
     */
    private static final SendEmailResponse NOT_SENT = SendEmailResponse.builder().build();

    /**
     * Whether {@code response} says {@link #send} sent nothing: null (SES refused it, or failed) or the "nothing
     * to send to" answer. A caller with a fallback for an unsent notice uses it.
     */
    public static boolean notSent(final SendEmailResponse response) {
        return response == null || response == NOT_SENT;
    }

    /**
     * {@link #send}, attempted even to an address with a recorded mail problem: the sign-in code. Sign-in is by
     * emailed code, so skipping it could lock a person out over one report that turned out wrong; a report is
     * advice about mail people can live without, never about the way in.
     *
     * <p>It gets past OUR record only. An address on the mail service's own account suppression list is still
     * dropped there, whatever we send; only "Try again" (which also takes it off that list) lets the code through
     * ({@code docs/mail-problems.md}).
     */
    public SendEmailResponse sendEssential(
            final String from,
            final String to,
            final String bcc,
            final String replyTo,
            final String subjectStr,
            final String bodyStr,
            final AuditActor who) {
        return sendNow(from, to, bcc, replyTo, subjectStr, bodyStr, (who == null) ? AuditActor.current() : who);
    }

    private SendEmailResponse sendNow(
            final String from,
            final String to,
            final String bcc,
            final String replyTo,
            final String subjectStr,
            final String bodyStr,
            final AuditActor actor) {
        final Content subject = Content.builder()
                .data(subjectStr)
                .build();
        final Body body = Body.builder()
                .html(Content.builder().data(bodyStr).build())
                //.text(Content.builder().data(bodyStr).build())
                .build();
        // LOCAL MODE SENDS NOTHING. Every send funnels through here, so this one guard covers mail merges,
        // chat mentions, the digest, registration notifications -- everything.
        //
        // It is here because it was missing: a webtest that registers a fake pilgrim delivered a real
        // "just registered for the 'Spring Demo Trip' trip" email to a real inbox, from the laptop's own AWS
        // credentials. Nothing about SES is faked by local mode on its own -- the DAO and the cache have
        // stand-ins, SES did not, so it was the one dependency that stayed live while everything around it
        // went fake. Test data is fake; the addresses in it need not be.
        //
        // Keyed on LocalMode, which defaults to PRODUCTION and is never inferred, so the failure direction is
        // "a laptop sends mail it should not" rather than "the deployment silently stops sending". Logged at
        // INFO with the recipients so local runs can still show what would have gone out.
        if (FakeData.isLocal()) {
            log.info("LOCAL MODE: not sending '{}' to '{}' (bcc '{}')", subjectStr, to, bcc);
            return SendEmailResponse.builder().build();
        }
        final Collection<String> toAddresses = splitEmail(to);
        final Collection<String> bccAddresses = splitEmail(bcc);
        if (toAddresses.isEmpty() && bccAddresses.isEmpty()) {
            // Every recipient was unusable. Calling SES with an empty destination is an error, and there is
            // nothing to retry -- a missing address is a data problem, not a transient failure. A Bcc alone is a
            // destination SES accepts: what is left when every To has a recorded mail problem.
            log.warn("Not sending '{}': no usable recipient address in '{}'", subjectStr, to);
            return NOT_SENT;
        }
        if (from == null || from.isBlank()) {
            // Same reasoning as the empty destination above: a blank From is a configuration problem, and
            // SES answers it with "Invalid email address ." -- a message that says nothing about which of
            // the addresses was blank. Fail here, where the log can name the slot.
            log.warn("Not sending '{}' to '{}': no From address configured", subjectStr, to);
            return NOT_SENT;
        }
        final Destination dest = Destination.builder()
                .toAddresses(toAddresses)
                .bccAddresses(bccAddresses)
                .build();
        // Reply-To is OPTIONAL, and it must be filtered rather than passed through. replyToAddresses(null)
        // does not mean "no Reply-To": it builds a ONE-element list holding null, which SES rejects as
        // "Invalid email address ." and the whole send fails over a header nobody asked for. Every internal
        // notice (registration moved/cancelled, new registration, transaction, account created) passes null
        // here, because those slots have a From and a recipient setting but no Reply-To setting to read --
        // so this one line is what decides whether those five notices send at all.
        // ReturnPath is deliberately NEVER set. SES verifies it exactly like the From, and it used to be copied
        // from the Reply-To -- an organization's contact email, which is ANY address -- so every traveler mail of
        // an organization whose contact sat off our verified domains failed with "Email address is not verified"
        // (19 lost mails before 2026-12-08). Unset, SES handles bounces on the identity's own MAIL FROM domain and
        // forwards its notice to the From. Reply-To itself is never verified and stays as given.
        final Collection<String> replyTos = splitEmail(replyTo);
        final SendEmailRequest req = SendEmailRequest.builder()
                .source(from.trim())
                .destination(dest)
                .message(Message.builder().body(body).subject(subject).build())
                .replyToAddresses(replyTos)
                .configurationSetName(configurationSet())
                .build();
        final String envelope = envelope(from, replyTos);
        // The explicit parameter wins; current() is only the fallback, resolved by the public entry points. It
        // resolves correctly because the send blocks on the calling thread -- the audit below is written on this
        // same thread, so the capture-before-the-async-boundary dance the CF era needed (and once got wrong,
        // anonymizing every EMAIL record) no longer has a boundary to get wrong.
        // A Bcc-only send (every To had a recorded problem) is recorded against its Bcc: a record naming no
        // recipient cannot be found by the address it went to.
        final String auditTo = toAddresses.isEmpty() ? bcc : to;
        try {
            final SendEmailResponse response = client.sendEmail(req);
            return logAndReturn(actor, response, auditTo, "Email '" + subjectStr + "' sent. Response: "
                    + response.sdkHttpResponse().statusCode() + ". " + envelope);
        } catch (final RuntimeException ex) {
            // Mapped to null, never rethrown: one refused recipient must not cost the rest of a merge theirs.
            // The digest sender relies on the null to know a send is retry-worthy.
            return logException(actor, auditTo, ex, envelope);
        }
    }

    /**
     * One recipient's message of a mail merge, already personalized ({@code MailMerge.send} renders it
     * with {@link MergeText}). Rendering happens before this class sees it: no text here is ever evaluated.
     */
    public record Merged(Person to, String subject, String body) {
    }

    /** {@link #sendMerged(String, String, String, List, AuditActor)} as the bound actor. */
    public List<SendEmailResponse> sendMerged(
            final String from,
            final String bcc,
            final String replyTo,
            final List<Merged> mails) {
        return sendMerged(from, bcc, replyTo, mails, AuditActor.current());
    }

    /**
     * Sends a mail merge: each person their own message, so no recipient sees another's address. A person
     * without a usable address is skipped with a warning.
     *
     * <p>The actor is a parameter for the reason {@link #send} gives: a merge started from an unbound spawn or
     * a scheduler must say who asked for it. The SES calls fan out, one {@code StructuredTaskScope} fork per
     * recipient, with at most {@link #MERGE_PARALLELISM} sends in flight at once; forks inherit the caller's
     * ScopedValues, so the actor also flows into each send.
     *
     * @return The status of every send attempt, in recipient order (null = that send failed).
     */
    public List<SendEmailResponse> sendMerged(
            final String from,
            final String bcc,
            final String replyTo,
            final List<Merged> mails,
            final AuditActor actor) {
        final List<Prepared> prepared = new ArrayList<>();
        for (final Merged mail : mails) {
            final String toEmail = formatEmail(mail.to());
            if (toEmail == null) {
                log.warn("Invalid email address: '" + mail.to().getEmail() + "'");
                continue;
            }
            prepared.add(new Prepared(toEmail, mail.subject(), mail.body()));
        }
        return fanOutSends(from, bcc, replyTo, actor, prepared);
    }

    /** One rendered, ready-to-send email. */
    private record Prepared(String to, String subject, String body) {
    }

    private List<SendEmailResponse> fanOutSends(
            final String from,
            final String bcc,
            final String replyTo,
            final AuditActor actor,
            final List<Prepared> prepared) {
        // One fork per recipient, gated by a semaphore rather than a smaller pool (the PasswordMigration
        // shape): the permit caps how many SES calls are in flight, the scope still guarantees every send has
        // finished before the response list is built. The acquire happens INSIDE the subtask so forking stays
        // instant and the waiting is done by cheap parked virtual threads.
        final Semaphore permits = new Semaphore(MERGE_PARALLELISM);
        try (var scope = StructuredTaskScope.open()) {
            final List<StructuredTaskScope.Subtask<SendEmailResponse>> sends = new ArrayList<>();
            for (final Prepared mail : prepared) {
                sends.add(scope.fork(() -> sendPrepared(from, bcc, replyTo, actor, mail, permits)));
            }
            scope.join();
            // sendPrepared never throws (send() maps its failures to null, and an interrupt becomes null too),
            // so no subtask fails, the scope's fail-fast default stays inert, and get() is always answerable.
            // The nulls are KEPT: the list stays in recipient order and a null marks whose send failed.
            final List<SendEmailResponse> responses = new ArrayList<>();
            for (final StructuredTaskScope.Subtask<SendEmailResponse> sent : sends) {
                responses.add(sent.get());
            }
            return responses;
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending a mail merge", ex);
        }
    }

    /**
     * One recipient's send, under a permit. Never throws: a failed send is a null in the merge's response
     * list, and an interrupt -- the scope shutting down -- is reported the same way after re-asserting the flag,
     * because throwing here would cancel the sibling sends that are still allowed to finish.
     */
    private SendEmailResponse sendPrepared(
            final String from,
            final String bcc,
            final String replyTo,
            final AuditActor actor,
            final Prepared mail,
            final Semaphore permits) {
        try {
            permits.acquire();
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted before sending '{}' to '{}'", mail.subject(), mail.to());
            return null;
        }
        try {
            return send(from, mail.to(), bcc, replyTo, mail.subject(), mail.body(), actor);
        } finally {
            permits.release();
        }
    }

    public Collection<String> addRecipients(final Collection<String> current, final Collection<Person.Id> newPeople) {
        newPeople.forEach(pid -> dao.getPerson(pid, Cached.NO)
                .map(this::formatEmail)
                .map(current::add));
        return current;
    }

    public Collection<String> addRecipientsByPerson(
            final Collection<String> current, final Collection<Person> newPeople) {
        newPeople.forEach(per -> formatEmailMaybe(per).map(current::add));
        return current;
    }

    private Optional<String> formatEmailMaybe(final Person person) {
        return Optional.ofNullable(formatEmail(person));
    }

    /** A rendered managed mail: subject from the template's subject line (its name when it has none), same tokens. */
    public record ManagedMail(String subject, String body) {
    }

    /**
     * Renders a runtime-editable MAIL template ({@link org.paulsens.trip.model.TemplateKind#MAIL}) by
     * {@code {{token}}} substitution, using the SHARED copy of it. Every send made on behalf of an
     * organization should use {@link #renderManagedTemplateForOrg} instead; this org-less form is for the
     * senders that genuinely have no organization in hand (the support-request notice to site staff).
     */
    public ManagedMail renderManagedTemplate(final String templateId, final Map<String, Object> values) {
        return renderManagedTemplateForOrg(templateId, null, values);
    }

    /**
     * The same render, resolved for ONE organization: the org's own customization of {@code templateId}
     * when it has one, else the shared row ({@code TemplateCommands.resolveForOrg} is the single place that
     * decides, so the Templates page and the sender can never disagree about which copy is live).
     *
     * <p>Values follow the {@code MailTemplates} contract: {@code String} (escaped),
     * {@link org.paulsens.trip.chat.MailTemplates.Raw} (verbatim), {@code Number}/{@code Boolean}. No EL and
     * no Faces-thread coupling -- callable from any thread, which matters because background senders run
     * under {@code RequestContext.system()} with no host: the organization must come from the ENTITY being
     * mailed about (the trip, the payment, the org being invited to), never from {@code SiteContext}.
     *
     * <p>Returns null when the template is missing or the wrong kind; callers treat null as "do not send",
     * never as an error that blocks the flow that wanted to send it.
     */
    public ManagedMail renderManagedTemplateForOrg(final String templateId, final String orgId,
            final Map<String, Object> values) {
        return renderManagedTemplateForOrg(templateId, orgId, null, values);
    }

    /**
     * The same render for a reader of one language: the email's version in {@code locale} when one is written
     * ({@code TemplateCommands.resolveForOrg(String, String, Locale)} decides). Senders pass the RECIPIENT's
     * language ({@code i18n/ReaderLanguage}); a null locale is the template's own (English) row.
     */
    public ManagedMail renderManagedTemplateForOrg(final String templateId, final String orgId, final Locale locale,
            final Map<String, Object> values) {
        final org.paulsens.trip.model.ContentTemplate template = templates.resolveForOrg(templateId, orgId, locale);
        if (template == null || template.getKind() != org.paulsens.trip.model.TemplateKind.MAIL) {
            log.error("No MAIL template '{}' (missing, or not MAIL kind); mail skipped. Install the starter "
                    + "templates (the ops scripts catalog names how) or create it on the Templates page.", templateId);
            return null;
        }
        return new ManagedMail(substituteTokens(template.getSubjectLine(), values),
                substituteTokens(template.getBody(), values));
    }

    /**
     * The language a reader of {@code locale} actually gets {@code templateId} in: {@code locale} when that
     * version is written (for the organization's copy or the shared row), else English. Words the SENDER fills
     * in (a date, a sentence from the bundles) follow it, so an email whose translation is not installed yet
     * reads in one language throughout instead of English with one translated sentence.
     */
    public Locale writtenLocale(final String templateId, final String orgId, final Locale locale) {
        final org.paulsens.trip.model.ContentTemplate template =
                (locale == null) ? null : templates.resolveForOrg(templateId, orgId, locale);
        return (template != null && PageVersions.languageOf(template.getId()).isPresent()) ? locale : Locale.ENGLISH;
    }

    /**
     * The rendered subject of a managed MAIL template, for on-page previews. "" when the template is
     * missing -- a preview must render something rather than error. Split from {@link #renderManagedBody}
     * (rather than exposing {@link ManagedMail} to pages) because viewScope demands Serializable and JSFT
     * EL should not depend on record-accessor resolution.
     */
    public String renderManagedSubject(final String templateId, final Map<String, Object> values) {
        return renderManagedSubjectForOrg(templateId, null, values);
    }

    /** The rendered body of a managed MAIL template, for on-page previews; see {@link #renderManagedSubject}. */
    public String renderManagedBody(final String templateId, final Map<String, Object> values) {
        return renderManagedBodyForOrg(templateId, null, values);
    }

    /** A preview of what THIS organization's recipients get -- the customized copy when it has one. */
    public String renderManagedSubjectForOrg(final String templateId, final String orgId,
            final Map<String, Object> values) {
        final ManagedMail rendered = renderManagedTemplateForOrg(templateId, orgId, values);
        return (rendered == null) ? "" : rendered.subject();
    }

    /**
     * {@link #renderManagedSubjectForOrg(String, String, Map)} in the version a reader of {@code locale} is sent:
     * a preview of an email that goes out in its reader's language shows that version, not the English row.
     */
    public String renderManagedSubjectForOrg(final String templateId, final String orgId, final Locale locale,
            final Map<String, Object> values) {
        final ManagedMail rendered = renderManagedTemplateForOrg(templateId, orgId, locale, values);
        return (rendered == null) ? "" : rendered.subject();
    }

    /** The body half of {@link #renderManagedSubjectForOrg(String, String, Locale, Map)}, cleaned the same way. */
    public String renderManagedBodyForOrg(final String templateId, final String orgId, final Locale locale,
            final Map<String, Object> values) {
        final ManagedMail rendered = renderManagedTemplateForOrg(templateId, orgId, locale, values);
        return (rendered == null) ? "" : RichTextHtml.clean(rendered.body());
    }

    /**
     * The body half of {@link #renderManagedSubjectForOrg}, through mail's allowlist: a page shows it unescaped, and an
     * organization's email admin writes the body while a traveler's own words fill some of its tokens.
     */
    public String renderManagedBodyForOrg(final String templateId, final String orgId,
            final Map<String, Object> values) {
        final ManagedMail rendered = renderManagedTemplateForOrg(templateId, orgId, values);
        return (rendered == null) ? "" : RichTextHtml.clean(rendered.body());
    }

    /**
     * Renders and sends a managed MAIL template to one recipient, from the SHARED copy. A missing template
     * or unusable recipient logs and answers false -- registration/approval/support flows must never fail
     * because their mail did. Prefer {@link #sendManagedTemplateForOrg} wherever an organization is in hand.
     */
    public boolean sendManagedTemplate(final String templateId, final Map<String, Object> values,
            final String to, final String from, final String replyTo, final AuditActor actor) {
        return sendManagedTemplateForOrg(templateId, null, values, to, from, replyTo, null, actor);
    }

    /**
     * {@link #sendManagedTemplate(String, Map, String, String, String, AuditActor)} with a bcc (the payment
     * confirmation's org copy). {@code send} always supported bcc; this overload just exposes it.
     */
    public boolean sendManagedTemplate(final String templateId, final Map<String, Object> values,
            final String to, final String from, final String replyTo, final String bcc,
            final AuditActor actor) {
        return sendManagedTemplateForOrg(templateId, null, values, to, from, replyTo, bcc, actor);
    }

    /**
     * The send an organization's copy is FOR: same contract as
     * {@link #sendManagedTemplate(String, Map, String, String, String, String, AuditActor)}, with the
     * template resolved per {@link #renderManagedTemplateForOrg}. A null organization falls back to the
     * shared row, so a legacy (org-less) trip or payment still sends.
     */
    public boolean sendManagedTemplateForOrg(final String templateId, final String orgId,
            final Map<String, Object> values, final String to, final String from, final String replyTo,
            final String bcc, final AuditActor actor) {
        return sendManagedTemplateForOrg(templateId, orgId, null, values, to, from, replyTo, bcc, actor);
    }

    /**
     * {@link #sendManagedTemplateForOrg(String, String, Map, String, String, String, String, AuditActor)} in the
     * RECIPIENT's language: the email's version in {@code locale} when one is written, else the English row.
     */
    public boolean sendManagedTemplateForOrg(final String templateId, final String orgId, final Locale locale,
            final Map<String, Object> values, final String to, final String from, final String replyTo,
            final String bcc, final AuditActor actor) {
        final ManagedMail rendered = sendable(templateId, orgId, locale, values, to);
        if (rendered == null) {
            return false;
        }
        try {
            send(from, to, bcc, replyTo, rendered.subject(), rendered.body(), actor);
            return true;
        } catch (final RuntimeException ex) {
            log.error("Managed mail '{}' to '{}' failed", templateId, to, ex);
            return false;
        }
    }

    /**
     * {@link #sendManagedTemplateForOrg(String, String, Locale, Map, String, String, String, String, AuditActor)}
     * with the send itself on a background thread ({@link #sendLater}). The template is rendered HERE, on the
     * caller's thread, so the answer is the same one the blocking form gives: true when there was a template and
     * a recipient to send it to. Neither form ever said whether SES accepted it. One thing differs: a send that
     * THROWS before SES (the mail-problem read failing) answered false here; now the answer is already given, and
     * the background send records it as an {@code EMAIL} FAILURE, as it does a refusal.
     */
    public boolean sendManagedTemplateForOrgLater(final String templateId, final String orgId, final Locale locale,
            final Map<String, Object> values, final String to, final String from, final String replyTo,
            final String bcc, final AuditActor actor) {
        final ManagedMail rendered = sendable(templateId, orgId, locale, values, to);
        if (rendered == null) {
            return false;
        }
        sendLater(from, to, bcc, replyTo, rendered.subject(), rendered.body(), actor);
        return true;
    }

    /** The rendered template, or null when there is none or no recipient to send it to. */
    private ManagedMail sendable(final String templateId, final String orgId, final Locale locale,
            final Map<String, Object> values, final String to) {
        if (to == null || to.isBlank()) {
            return null;
        }
        return renderManagedTemplateForOrg(templateId, orgId, locale, values);
    }

    /**
     * {@code {{token}}} substitution with the MailTemplates value semantics (escape unless Raw). Public because the
     * template editor's preview ({@code mail/MailPreview}) fills unsaved text with exactly this, so the preview and
     * the send cannot fill a field differently.
     */
    public static String substituteTokens(final String template, final Map<String, Object> values) {
        if (template == null) {
            return "";
        }
        String result = template;
        if (values != null) {
            for (final Map.Entry<String, Object> entry : values.entrySet()) {
                result = result.replace("{{" + entry.getKey() + "}}", renderValue(entry.getValue()));
            }
        }
        return result;
    }

    private static String renderValue(final Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof org.paulsens.trip.chat.MailTemplates.Raw
                || value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        if (value instanceof String text) {
            return org.paulsens.trip.chat.MailTemplates.escape(text);
        }
        // The MailTemplates rule: binding a domain object is a programming error and must be loud.
        throw new IllegalArgumentException("Mail token values must be String/Raw/Number/Boolean, got: "
                + value.getClass().getName());
    }

    public String formatEmail(final Person person) {
        final String email = validateEmail(person.getEmail());
        if (email == null) {
            return null;
        }
        final String name = EmailAddresses.phrase(nameOnly(person.getPreferredName()) + ' '
                + nameOnly(person.getLast()));
        return name.isEmpty() ? "<" + email + ">" : name + " <" + email + ">";
    }

    /**
     * A name without the characters that separate or delimit addresses. The names are the person's own to edit,
     * and {@link #send} splits on commas (even inside quotes), so a nickname of "x@elsewhere.example," would
     * otherwise add a destination to every message addressed to them; an angle bracket would move
     * {@link #bareEmail}'s idea of the address.
     */
    private static String nameOnly(final String name) {
        return (name == null) ? "" : name.replaceAll("[,;<>\\r\\n]", " ");
    }

    public List<Person> emailsToPeople(final List<String> email) {
        return email.stream().map(this::findPersonByEmail).toList();
    }

    public Person findPersonByEmail(final String email) {
        if (email == null) {
            return null;
        }
        // Accepts either a bare address or the "Pref Last <email>" form produced by formatEmail().
        return Optional.ofNullable(dao.getPersonByEmail(bareEmail(email), Cached.NO))
                .orElseGet(() -> Person.builder().email(email).build());
    }

    /**
     * Extracts the address from a "Name &lt;email&gt;" recipient string (returns bare addresses unchanged). A send
     * bounds its recipients with {@code OrgCommands.boundRecipients}, which mails exactly what this returns.
     */
    public static String bareEmail(final String recipient) {
        final int lt = recipient.indexOf('<');
        final int gt = recipient.lastIndexOf('>');
        return (lt >= 0 && gt > lt) ? recipient.substring(lt + 1, gt).trim() : recipient.trim();
    }

    /** @return the trimmed address, or null if it is not a usable email address. */
    public String validateEmail(final String emailToTest) {
        return EmailAddresses.normalize(emailToTest);
    }

    /**
     * Splits a comma-separated recipient list, **dropping anything that is not a usable address**.
     *
     * <p>Some people have no email address and the field holds a bare name ({@code joe.smith}). SES rejects the
     * whole request when any destination is malformed, so one such person in a mail merge would silently cost
     * every recipient after them their mail. Validation runs on the bare address so the
     * {@code "Pref Last <addr>"} form {@link #formatEmail} produces still passes.
     */
    Collection<String> splitEmail(final String emails) {
        if (emails == null) {
            return List.of();
        }
        return Arrays.stream(emails.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .filter(this::isSendable)
                .toList();
    }

    private boolean isSendable(final String recipient) {
        if (EmailAddresses.isValid(bareEmail(recipient))) {
            return true;
        }
        log.warn("Dropping unusable email recipient: '{}'", recipient);
        return false;
    }

    /**
     * Sends one HTML message with ONE file attached (an expense report PDF), as raw MIME through SES
     * {@code SendRawEmail}: the plain {@link #send} path has no way to carry a file. The same guards as
     * {@link #send}: LOCAL MODE SENDS NOTHING (logged, and answered true so a local run behaves like a delivered
     * one), an unusable recipient or a blank From sends nothing, Reply-To is filtered, the result is audited as
     * {@code EMAIL}, and a failure is logged and answered false rather than thrown.
     *
     * <p>SES caps a raw message at 10 MB after encoding, and base64 grows a file by a third: a caller keeps
     * {@code attachment} under {@link #MAX_ATTACHMENT_BYTES}.
     *
     * @return whether the message was handed to SES (or, locally, would have been).
     */
    public boolean sendWithAttachment(final String from, final String to, final String replyTo,
            final String subject, final String htmlBody, final String fileName, final byte[] attachment,
            final String contentType, final AuditActor who) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        final String reachableTo = reachable(to, subject, actor);
        if (reachableTo == null) {
            return false;
        }
        return sendWithAttachmentNow(from, reachableTo, replyTo, subject, htmlBody, fileName, attachment,
                contentType, actor);
    }

    private boolean sendWithAttachmentNow(final String from, final String to, final String replyTo,
            final String subject, final String htmlBody, final String fileName, final byte[] attachment,
            final String contentType, final AuditActor actor) {
        if (FakeData.isLocal()) {
            log.info("LOCAL MODE: not sending '{}' with '{}' ({} bytes) to '{}'", subject, fileName,
                    (attachment == null) ? 0 : attachment.length, to);
            return true;
        }
        final Collection<String> toAddresses = splitEmail(to);
        if (toAddresses.isEmpty() || from == null || from.isBlank()) {
            log.warn("Not sending '{}': no usable recipient in '{}' or no From address", subject, to);
            return false;
        }
        final Collection<String> replyTos = splitEmail(replyTo);
        final String envelope = envelope(from, replyTos);
        try {
            final byte[] mime = RawMime.multipart(from.trim(), toAddresses, replyTos, subject, htmlBody,
                    fileName, attachment, contentType);
            final SendRawEmailResponse response = client.sendRawEmail(SendRawEmailRequest.builder()
                    .rawMessage(RawMessage.builder().data(SdkBytes.fromByteArray(mime)).build())
                    .configurationSetName(configurationSet()).build());
            logAndReturn(actor, response, to, "Email '" + subject + "' sent with '" + fileName + "'. Response: "
                    + response.sdkHttpResponse().statusCode() + ". " + envelope);
            return true;
        } catch (final RuntimeException ex) {
            logException(actor, to, ex, envelope);
            return false;
        }
    }

    /**
     * {@code recipients} (a comma-separated list, as {@link #send} takes it) less every address with a recorded
     * mail problem, each one left out recorded as an {@code EMAIL} failure; null when recipients were named and
     * none is left. A null or blank list comes back as it was: an absent Bcc is not a refused one.
     */
    String reachable(final String recipients, final String subject, final AuditActor actor) {
        if (recipients == null || recipients.isBlank()) {
            return recipients;
        }
        final List<String> kept = new ArrayList<>();
        for (final String recipient : splitEmail(recipients)) {
            final Optional<MailProblem> problem = MailProblems.getInstance().problemFor(recipient);
            if (problem.isPresent()) {
                recordNotSent(actor, problem.get().address(), subject, problem.get());
            } else {
                kept.add(recipient);
            }
        }
        return kept.isEmpty() ? null : String.join(", ", kept);
    }

    private static void recordNotSent(final AuditActor actor, final String to, final String subject,
            final MailProblem problem) {
        Audit.builder(AuditAction.EMAIL, AuditOutcome.FAILURE)
                .actor(actor)
                .targetPerson(to, null)
                .message("Email '" + subject + "' not sent: the address is not working (" + problem.kind()
                        + " reported " + problem.at() + ")")
                .log();
    }

    /**
     * The SES configuration set to name, or null for none ({@code KnownSettings.MAIL_CONFIGURATION_SET}). A setting
     * that cannot be read names none: the send must not fail over the reports that follow it.
     */
    static String configurationSet() {
        try {
            return Util.trimToNull(new ConfigCommands().getString(KnownSettings.MAIL_CONFIGURATION_SET));
        } catch (final RuntimeException ex) {
            log.warn("Could not read the mail configuration set; sending without one", ex);
            return null;
        }
    }

    /**
     * The sender and Reply-To of one send, as SES was handed them, for its {@code EMAIL} record. The record
     * already names the recipient and subject; without these, "which address did that mail come from" could
     * only be answered by reconstructing the settings and code live at the time (2026-12-08).
     */
    static String envelope(final String from, final Collection<String> replyTo) {
        return "From: " + from.trim() + "; Reply-To: "
                + (replyTo == null || replyTo.isEmpty() ? "none" : String.join(", ", replyTo));
    }

    /** The largest file {@link #sendWithAttachment} should carry: 7 MB, which base64 makes about 9.5 MB. */
    public static final int MAX_ATTACHMENT_BYTES = 7_000_000;

    /**
     * @param actor who asked for the mail to be sent -- always passed explicitly, never re-resolved here, so
     *              the attribution cannot depend on which thread happens to run the logging.
     * @param to the RECIPIENT, which is the target of this action -- not the actor. The old record stored the
     *           recipient in the user field, so a mail merge appeared to have been sent by each of the hundreds
     *           of people who received it.
     */
    <T> T logAndReturn(final AuditActor actor, final T response, final String to, final String msg) {
        Audit.builder(AuditAction.EMAIL, AuditOutcome.SUCCESS)
                .actor(actor)
                .targetPerson(to, null)
                .message(msg)
                .log();
        return response;
    }

    /**
     * @param actor as for {@link #logAndReturn} -- passed explicitly, never re-resolved here.
     * @param envelope the From and Reply-To the send used ({@link #envelope}); a failure is where they matter
     *                 most, since SES refuses on an address it will not verify.
     */
    <T> T logException(final AuditActor actor, final String to, final Throwable ex, final String envelope) {
        Audit.builder(AuditAction.EMAIL, AuditOutcome.FAILURE)
                .actor(actor)
                .targetPerson(to, null)
                .message("Unable to send email: " + ex.getMessage() + " (" + envelope + ")")
                .log();
        log.warn("Unable to send email to " + to, ex);
        return null;
    }
}
