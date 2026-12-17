package org.paulsens.trip.action;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.security.Digests;
import org.paulsens.trip.site.SiteUrls;
import org.paulsens.trip.util.Html;

/**
 * Sends an organization's "Can we help you?" email ({@link OrgOutreach}, medjugorje#125,
 * {@code docs/reminders.md} "Organization messages"): once to each person who joined the organization after the
 * message was approved and, its days later, holds no registration on any of the organization's trips, has an
 * address of their own and has not asked it to stop. Asked by the trip-message sweep every quarter of an hour
 * (so {@code reminders.enabled} switches it off too), and by the organization's page for a preview and a test.
 *
 * <p>"Once" is the trip messages' own ledger: a write-once {@link ReminderSend} claim in the organization's
 * partition, under the fixed id {@link OrgOutreach#LEDGER_ID}, before the mail goes out. Every condition is asked
 * again at the send, never remembered from an earlier sweep.
 */
@Slf4j
public class OrgOutreachSender {
    /** The shared mail bean, made on first use: {@link #mail()}. */
    private static MailCommands liveMail;

    /**
     * How long after a person's day the email may still go: a sweep that did not run (the ticker was down, a
     * deploy) is caught up, and an older day is never mailed late.
     */
    public static final Duration CATCH_UP = Duration.ofDays(2);

    public static final String FIRST_NAME = ReminderText.FIRST_NAME;
    public static final String NAME = "name";
    public static final String ORG_NAME = ReminderText.ORG_NAME;
    public static final String SITE_LINK = "siteLink";

    /** The words the email may contain, in the order the page lists them. */
    public static final List<ReminderText.Token> TOKENS = List.of(
            new ReminderText.Token(FIRST_NAME, "feedback.reminderText.helpFirstName"),
            new ReminderText.Token(NAME, "feedback.orgOutreach.helpName"),
            new ReminderText.Token(ORG_NAME, "feedback.reminderText.helpOrgName"),
            new ReminderText.Token(SITE_LINK, "feedback.orgOutreach.helpSiteLink"));

    private static final Set<String> NAMES = namesOf();
    private static final String STOP_PAGE = "/account/stopEmails.jsf";
    private static final int CODE_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ReminderSender.Mailer mailer;
    private final Function<Organization, String> fromSource;
    private final Function<Organization, String> baseUrl;
    private final Supplier<Instant> clock;

    /** The live wiring: the reminders' mail seam, the organization's own From and site. */
    public OrgOutreachSender() {
        this(OrgOutreachSender::sesSend, org -> new OrgSendingAddress().sendingAddress(org),
                OrgOutreachSender::siteOf, Instant::now);
    }

    /** Test seam. */
    OrgOutreachSender(final ReminderSender.Mailer mailer, final Function<Organization, String> fromSource,
            final Function<Organization, String> baseUrl, final Supplier<Instant> clock) {
        this.mailer = mailer;
        this.fromSource = fromSource;
        this.baseUrl = baseUrl;
        this.clock = clock;
    }

    /** For tests outside this package (the sweep's): mail handed to {@code mailer}, a fixed From and site. */
    public static OrgOutreachSender forTest(final ReminderSender.Mailer mailer, final String from) {
        return new OrgOutreachSender(mailer, org -> from, org -> "https://example.org", Instant::now);
    }

    private static Set<String> namesOf() {
        final Set<String> names = new LinkedHashSet<>();
        for (final ReminderText.Token token : TOKENS) {
            names.add(token.getName());
        }
        return names;
    }

    private static boolean sesSend(final String from, final String to, final String replyTo, final String subject,
            final String body, final AuditActor who) {
        // send() maps every failure to null and sends nothing in local mode (it answers an empty response).
        return !MailCommands.notSent(mail().send(from, to, null, replyTo, subject, body, who));
    }

    /** One mail bean for every send (each {@code MailCommands} builds its own SES client), made on first use. */
    private static synchronized MailCommands mail() {
        if (liveMail == null) {
            liveMail = new MailCommands();
        }
        return liveMail;
    }

    private static String siteOf(final Organization org) {
        return SiteUrls.baseUrl(org, KnownSettings.REG_MAIL_BASE_URL, new ConfigCommands());
    }

    /** The {@code {{...}}} names in {@code text} this email cannot fill, in order, each once. */
    public static List<String> unknownTokens(final String text) {
        return TokenText.unknown(text, NAMES);
    }

    /**
     * Mails ONE test rendering through the same mail seam as a real send. It claims nothing and records nothing:
     * a test is not part of the sent history.
     */
    public boolean sendTest(final String from, final String to, final String subject, final String body,
            final AuditActor who) {
        return mailer.send(from, to, null, subject, body, who);
    }

    /** The From the email goes out with: the organization's own; null (nothing is sent) when it has none. */
    public String fromOf(final Organization org) {
        return fromSource.apply(org);
    }

    // ================================================================== the sweep

    /**
     * Sends every organization's approved email to the people whose day has come.
     *
     * @param at    the sweep's own moment (the occurrence's scheduled time).
     * @param trips the trips the sweep read, every organization's: whose registrations count.
     * @return the emails sent.
     */
    public int sweep(final Instant at, final List<Trip> trips) {
        int sent = 0;
        Map<String, Set<Person.Id>> registered = null;
        for (final Organization org : DAO.getInstance().getOrganizations(Cached.YES)) {
            try {
                final OrgOutreach outreach = DAO.getInstance().getOrgOutreach(org.getId().getValue()).orElse(null);
                final List<OrgMember> due = (outreach == null || !outreach.isApproved()) ? List.of()
                        : due(org, outreach, at);
                if (!due.isEmpty()) {
                    // Read once per sweep, and only when someone is due somewhere.
                    registered = (registered == null) ? registeredByOrg(trips) : registered;
                    sent += sendDue(org, outreach, due, registered.getOrDefault(org.getId().getValue(), Set.of()));
                }
            } catch (final RuntimeException ex) {
                // One organization's bad row must not cost every other one its email.
                log.error("Outreach of organization {} failed at {}", org.getId(), at, ex);
            }
        }
        return sent;
    }

    /** The members whose day falls in the catch-up window ending at {@code at}, joined after the approval. */
    static List<OrgMember> due(final Organization org, final OrgOutreach outreach, final Instant at) {
        final List<OrgMember> out = new ArrayList<>();
        for (final OrgMember member : DAO.getInstance().getOrgMembers(org.getId(), Cached.NO)) {
            final Instant joined = joinedAt(member);
            if (joined != null && !joined.isBefore(outreach.getApprovedAt())) {
                final Instant day = joined.plus(Duration.ofDays(outreach.getDaysAfterJoining()));
                if (!day.isAfter(at) && at.isBefore(day.plus(CATCH_UP))) {
                    out.add(member);
                }
            }
        }
        return out;
    }

    /** When a member joined, read as UTC: the membership row stores the server's clock, which runs in UTC. */
    static Instant joinedAt(final OrgMember member) {
        final LocalDateTime joined = member.getJoined();
        return (joined == null) ? null : joined.toInstant(ZoneOffset.UTC);
    }

    /**
     * Who holds a registration (pending or confirmed) on each organization's trips, keyed by the trip's own
     * organization. A family manager whose member holds one counts too: they did register, for someone else.
     */
    static Map<String, Set<Person.Id>> registeredByOrg(final List<Trip> trips) {
        final Map<String, Set<Person.Id>> out = new HashMap<>();
        for (final Trip trip : trips) {
            final String orgId = trip.getOrgId();
            if (orgId != null && !orgId.isBlank()) {
                final Set<Person.Id> ids = out.computeIfAbsent(orgId, id -> new HashSet<>());
                for (final Registration reg : DAO.getInstance().getRegistrations(trip.getId(), Cached.YES)) {
                    if (holds(reg)) {
                        ids.add(reg.getUserId());
                    }
                }
            }
        }
        return out;
    }

    private static boolean holds(final Registration reg) {
        return reg.getUserId() != null && (reg.getStatus() == Registration.Status.PENDING
                || reg.getStatus() == Registration.Status.CONFIRMED);
    }

    private int sendDue(final Organization org, final OrgOutreach outreach, final List<OrgMember> due,
            final Set<Person.Id> registered) {
        final String orgId = org.getId().getValue();
        final Set<String> claimed = new HashSet<>();
        for (final ReminderSend send : DAO.getInstance().getReminderSends(TripReminderPlan.orgKey(orgId))) {
            claimed.add(send.getSortKey());
        }
        final Set<Person.Id> stopped = new HashSet<>();
        for (final OutreachStop stop : DAO.getInstance().getOutreachStops(orgId)) {
            if (stop.isStopped()) {
                stopped.add(stop.getPersonId());
            }
        }
        int sent = 0;
        for (final OrgMember member : due) {
            final Person person = DAO.getInstance().getPerson(member.getPersonId(), Cached.NO).orElse(null);
            if (person != null && !stopped.contains(person.getId()) && !engaged(person, registered)
                    && !claimed.contains(ledgerKey(person.getId()))
                    && sendTo(org, outreach, person, AuditActor.system()) == ReminderSend.Outcome.SENT) {
                sent++;
            }
        }
        if (sent > 0) {
            new AuditCommands().reminder(TripReminderPlan.orgKey(orgId), orgId, "Organization '" + org.getName()
                    + "': sent the \"Can we help you?\" email to " + sent + " person(s)", AuditActor.system());
        }
        return sent;
    }

    private static boolean engaged(final Person person, final Set<Person.Id> registered) {
        if (registered.contains(person.getId())) {
            return true;
        }
        for (final Person.Id managed : person.getManagedUsers()) {
            if (registered.contains(managed)) {
                return true;
            }
        }
        return false;
    }

    static String ledgerKey(final Person.Id personId) {
        return ReminderSend.sortKey(OrgOutreach.LEDGER_ID, ReminderSend.EACH, personId);
    }

    /**
     * Sends the email to ONE person, once: claim, then mail, then record. Asks the approval and the From again
     * itself, so no caller can skip them.
     *
     * @return the recorded outcome; null when nothing was done (not approved, no From, or already claimed).
     */
    ReminderSend.Outcome sendTo(final Organization org, final OrgOutreach outreach, final Person person,
            final AuditActor who) {
        final String from = fromOf(org);
        if (!outreach.isApproved() || from == null || from.isBlank()) {
            return null;
        }
        final String orgId = org.getId().getValue();
        final String address = (person.getEmail() == null) ? "" : person.getEmail().trim();
        final ReminderSend claim = ReminderSend.builder().tripId(TripReminderPlan.orgKey(orgId))
                .reminderId(OrgOutreach.LEDGER_ID).slot(ReminderSend.EACH).personId(person.getId())
                .reminderName(Text.forLocale(ReaderLanguage.ofInvitee(org), "feedback.orgOutreach.ledgerName"))
                .personName(CheckinCommands.displayName(person)).toEmail(address).subject(outreach.getSubject())
                .outcome(ReminderSend.Outcome.CLAIMED).at(clock.get()).build();
        try {
            if (!DAO.getInstance().claimReminderSend(claim)) {
                return null;
            }
        } catch (final IOException ex) {
            // No claim, no mail: an unrecorded send could be repeated by the next sweep.
            log.error("Unable to claim the outreach email of {} for {}", orgId, person.getId(), ex);
            return null;
        }
        if (address.isEmpty()) {
            return record(claim.withOutcome(ReminderSend.Outcome.NO_ADDRESS));
        }
        final String code = stopCode(orgId, person.getId());
        final boolean mailed = code != null && mailer.send(from, address, null, subjectFor(outreach, org, person),
                bodyFor(outreach, org, person, stopLink(org, person.getId(), code)), who);
        return record(claim.withOutcome(mailed ? ReminderSend.Outcome.SENT : ReminderSend.Outcome.FAILED));
    }

    private static ReminderSend.Outcome record(final ReminderSend send) {
        try {
            DAO.getInstance().saveReminderSend(send);
        } catch (final IOException ex) {
            // The claim row stays "Sending", which the page shows; the mail itself already went (or failed).
            log.error("Unable to record outreach send {} of {}", send.getSortKey(), send.getTripId(), ex);
        }
        return send.getOutcome();
    }

    /** The person's stop code: written once, before their first email, and read back so a race keeps one. */
    private static String stopCode(final String orgId, final Person.Id personId) {
        try {
            DAO.getInstance().createOutreachStop(OutreachStop.builder().orgId(orgId).personId(personId)
                    .code(newCode()).stopped(false).build());
        } catch (final IOException ex) {
            log.error("Unable to write the stop row of {} in {}", personId, orgId, ex);
        }
        return DAO.getInstance().getOutreachStop(orgId, personId).map(OutreachStop::getCode).orElse(null);
    }

    static String newCode() {
        final byte[] bytes = new byte[CODE_BYTES];
        RANDOM.nextBytes(bytes);
        return java.util.HexFormat.of().formatHex(bytes);
    }

    // ================================================================== stopping

    /** What a stop link names, as the stop page shows it. */
    public enum StopState {
        /** A link that matches nobody's code: changed, cut short, or never sent. */
        UNKNOWN,
        /** A good link: the page asks before stopping. */
        ASK,
        /** This person already stopped these emails. */
        STOPPED
    }

    /** Where a stop link stands. Reads only: a link fetched by a mail scanner stops nothing. */
    public static StopState stopState(final String orgId, final String personId, final String code) {
        final OutreachStop stop = stopFor(orgId, personId, code);
        return (stop == null) ? StopState.UNKNOWN : stop.isStopped() ? StopState.STOPPED : StopState.ASK;
    }

    /**
     * Stops one person's outreach from one organization, when the code matches the one their email carried.
     * Pressed on the stop page (a POST), never on opening the link.
     *
     * @return true when the person is stopped (now, or already).
     */
    public static boolean stop(final String orgId, final String personId, final String code, final Instant at) {
        final OutreachStop stop = stopFor(orgId, personId, code);
        if (stop == null) {
            return false;
        }
        if (stop.isStopped()) {
            return true;
        }
        try {
            if (!DAO.getInstance().saveOutreachStop(stop.withStopped(true).withAt(at))) {
                return false;
            }
        } catch (final IOException ex) {
            log.error("Unable to stop the outreach of {} in {}", personId, orgId, ex);
            return false;
        }
        new AuditCommands().reminder(TripReminderPlan.orgKey(orgId), orgId,
                "A person stopped the organization's \"Can we help you?\" emails", new AuditActor(null, personId));
        return true;
    }

    /** The name of the organization a stop link names, for the stop page; "" when there is none. */
    public static String orgNameOf(final String orgId) {
        return (orgId == null || orgId.isBlank()) ? ""
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                        .map(Organization::getName).orElse("");
    }

    /** The stop row a link names, when its code matches; null otherwise. */
    private static OutreachStop stopFor(final String orgId, final String personId, final String code) {
        if (orgId == null || orgId.isBlank() || personId == null || personId.isBlank() || code == null
                || code.isBlank()) {
            return null;
        }
        final OutreachStop stop = DAO.getInstance().getOutreachStop(orgId, Person.Id.from(personId)).orElse(null);
        return (stop == null || !Digests.matches(stop.getCode(), code)) ? null : stop;
    }

    // ================================================================== the words

    /** The values the email's words are filled with for one person. */
    public Map<String, String> valuesFor(final Organization org, final Person person) {
        final Map<String, String> values = new LinkedHashMap<>();
        values.put(FIRST_NAME, (person.getPreferredName() == null) ? "" : person.getPreferredName());
        values.put(NAME, CheckinCommands.displayName(person));
        values.put(ORG_NAME, org.getName());
        values.put(SITE_LINK, baseUrl.apply(org) + "/");
        return values;
    }

    /** The subject as one person reads it. */
    public String subjectFor(final OrgOutreach outreach, final Organization org, final Person person) {
        return TokenText.substitute(outreach.getSubject(), valuesFor(org, person), NAMES, false);
    }

    /**
     * The body as one person reads it: the stored body cleaned and filled, then the stop line, which is not part
     * of the editable words so it can never be left out.
     */
    public String bodyFor(final OrgOutreach outreach, final Organization org, final Person person,
            final String stopLink) {
        return TokenText.substitute(RichTextHtml.clean(outreach.getBody()), valuesFor(org, person), NAMES, true)
                + stopLine(org, stopLink, ReaderLanguage.ofCustomer(person, org));
    }

    /**
     * The line under every outreach email: how to stop them, naming the organization, in the READER's language
     * (the sweep has no request whose language {@code Text.get} could read).
     */
    static String stopLine(final Organization org, final String stopLink, final Locale locale) {
        return "<p style=\"font-size:smaller\">"
                + Html.escape(Text.forLocale(locale, "feedback.orgOutreach.stopLine", org.getName()))
                + " <a href=\"" + Html.escape(stopLink) + "\">"
                + Html.escape(Text.forLocale(locale, "feedback.orgOutreach.stopLink")) + "</a></p>";
    }

    /** Where a person's stop link points: the stop page on the organization's own site. */
    public String stopLink(final Organization org, final Person.Id personId, final String code) {
        return baseUrl.apply(org) + STOP_PAGE + "?org=" + encode(org.getId().getValue()) + "&p="
                + encode(personId.getValue()) + "&c=" + encode(code);
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
