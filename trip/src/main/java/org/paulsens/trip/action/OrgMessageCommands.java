package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.ReminderDefaults;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.security.Digests;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * An organization's Messages page, {@code #{orgMessages}} ({@code docs/reminders.md}, "Organization messages"):
 * its "Can we help you?" email to people who joined and never registered ({@link OrgOutreach}), and the messages
 * "Add suggested messages" puts on its new trips. One gate for all of it, the organization's Email Admins
 * ({@link #canManage}): whoever answers for what the organization mails decides both.
 *
 * <p>The outreach email keeps the trip messages' rule: every save stores a DRAFT, approval covers exactly what
 * the admin was shown ({@link #approveOutreach}), and the sender checks the approval again itself.
 */
@Slf4j
@Named("orgMessages")
@ApplicationScoped
public class OrgMessageCommands {
    static final int MAX_SUBJECT = ReminderCommands.MAX_SUBJECT;
    static final int MAX_NAME = ReminderCommands.MAX_NAME;
    static final int MAX_DAYS = ReminderCommands.MAX_DAYS;
    /** The sends the page lists, newest first: enough to see it working, never a roster. */
    static final int MAX_LISTED = 100;
    /** The two directions of a suggestion's days, as the page's menu posts them. */
    public static final String BEFORE = "before";
    public static final String AFTER = "after";
    /** Where a new suggestion's days start: a week before the trip. */
    static final int NEW_DAYS = 7;

    private final Supplier<Caller> callerSource;
    private final Supplier<OrgOutreachSender> senderSource;
    private final Supplier<Instant> clock;

    public OrgMessageCommands() {
        this(Caller::current);
    }

    /** Test seam: {@code Caller.current()} needs a FacesContext tests lack. */
    public OrgMessageCommands(final Supplier<Caller> callerSource) {
        this(callerSource, OrgOutreachSender::new, Instant::now);
    }

    /** Test seam: the caller, the sender and the clock. */
    OrgMessageCommands(final Supplier<Caller> callerSource, final Supplier<OrgOutreachSender> senderSource,
            final Supplier<Instant> clock) {
        this.callerSource = callerSource;
        this.senderSource = senderSource;
        this.clock = clock;
    }

    /** Whether the signed-in person may see and change this organization's messages: its Email Admins. */
    public boolean canManage(final String orgId) {
        // A blank organization is nobody's: asked of the privilege, it would read the site-wide row.
        return orgId != null && !orgId.isBlank()
                && callerSource.get().has(PrivilegeCommands.EMAIL_ADMIN, orgId.trim());
    }

    // ================================================================== the outreach email

    /** The email as stored, or the starting words when the organization has none yet. Never null. */
    public OrgOutreach outreachOf(final String orgId) {
        if (!canManage(orgId)) {
            return new OrgOutreach();
        }
        return DAO.getInstance().getOrgOutreach(orgId).orElseGet(() -> starting(orgId));
    }

    private static OrgOutreach starting(final String orgId) {
        return OrgOutreach.builder().orgId(orgId).daysAfterJoining(OrgOutreach.DEFAULT_DAYS)
                .subject(Text.get("feedback.orgOutreach.startSubject"))
                .body(Text.get("feedback.orgOutreach.startBody")).build();
    }

    /** Where the email stands, in words: "Draft", "Approved, sending", "Changed, approve again". */
    public String outreachStatus(final OrgOutreach outreach) {
        if (outreach.isApproved()) {
            return Text.get("feedback.orgOutreach.statusApproved");
        }
        return Text.get(outreach.isApprovalStale() ? "feedback.orgOutreach.statusStale"
                : "feedback.orgOutreach.statusDraft");
    }

    /** The words the email may contain, for the page's list. */
    public List<ReminderText.Token> getTokens() {
        return OrgOutreachSender.TOKENS;
    }

    /**
     * Stores the email as a DRAFT: any approval it had is withdrawn, so a changed email never goes out unseen.
     *
     * @return why it was refused, or null when it was saved.
     */
    public String saveOutreach(final String orgId, final int days, final String subject, final String body) {
        return said(saveOutreachUnsaid(orgId, days, subject, body));
    }

    private String saveOutreachUnsaid(final String orgId, final int days, final String subject, final String body) {
        if (!canManage(orgId)) {
            return Text.get("feedback.shared.notAllowed");
        }
        final String problem = outreachProblem(days, subject);
        if (problem != null) {
            return problem;
        }
        final ReminderCommands.Mailable mailable =
                ReminderCommands.mailable(body, "feedback.reminderCommands.tagTooLong");
        if (mailable.problem() != null) {
            return mailable.problem();
        }
        final String unknown = unknownWordsProblem(OrgOutreachSender.unknownTokens(subject + " "
                + mailable.cleaned().body()));
        if (unknown != null) {
            return unknown;
        }
        final OrgOutreach stored = DAO.getInstance().getOrgOutreach(orgId).orElseGet(() -> new OrgOutreach()
                .withOrgId(orgId));
        final OrgOutreach next = stored.withDaysAfterJoining(days).withSubject(subject.trim())
                .withBody(mailable.cleaned().body()).asDraft();
        final String saved = store(next, "saved the \"Can we help you?\" email as a draft");
        if (saved == null && mailable.cleaned().dropped()) {
            PageFeedback.warn(ReminderCommands.formattingRemoved("feedback.reminderCommands.formattingRemoved"));
        }
        return saved;
    }

    private static String outreachProblem(final int days, final String subject) {
        if (days < OrgOutreach.MIN_DAYS || days > OrgOutreach.MAX_DAYS) {
            return Text.get("feedback.orgOutreach.daysRange", OrgOutreach.MIN_DAYS, OrgOutreach.MAX_DAYS);
        }
        if (subject == null || subject.isBlank()) {
            return Text.get("feedback.reminderCommands.subjectMissing");
        }
        return (subject.trim().length() > MAX_SUBJECT)
                ? Text.get("feedback.reminderCommands.subjectTooLong", MAX_SUBJECT) : null;
    }

    /**
     * Why words that cannot be filled are refused, or null. Checked on the CLEANED body, as a trip's message is:
     * cleaning turns a link's {@code %7B%7Bname%7D%7D} back into {@code {{name}}}.
     */
    private static String unknownWordsProblem(final List<String> unknown) {
        return unknown.isEmpty() ? null
                : Text.get("feedback.orgOutreach.unknownWords", "{{" + String.join("}}, {{", unknown) + "}}");
    }

    /**
     * Approves the email as the admin was SHOWN it: {@code shownHash} is the {@link OrgOutreach#approvalHash} the
     * page rendered, so an email edited by someone else while the page was open is refused, not approved unseen.
     * From then on it reaches people who join AFTER this moment.
     */
    public String approveOutreach(final String orgId, final String shownHash) {
        return said(approveOutreachUnsaid(orgId, shownHash));
    }

    private String approveOutreachUnsaid(final String orgId, final String shownHash) {
        if (!canManage(orgId)) {
            return Text.get("feedback.shared.notAllowed");
        }
        final OrgOutreach stored = DAO.getInstance().getOrgOutreach(orgId).orElse(null);
        if (stored == null) {
            return Text.get("feedback.orgOutreach.saveFirst");
        }
        if (!Digests.matches(stored.approvalHash(), shownHash)) {
            return Text.get("feedback.reminderCommands.changedSinceShown");
        }
        final String from = senderSource.get().fromOf(organization(orgId));
        if (from == null || from.isBlank()) {
            return Text.get("feedback.orgOutreach.noFrom");
        }
        if (stored.isApproved()) {
            // Already approved as shown: approving again must not move the moment, or everyone who joined since
            // the first approval and is still waiting for their day would silently never be mailed.
            return null;
        }
        return store(stored.approved(caller().personId(), clock.get()), "APPROVED the \"Can we help you?\" email ("
                + stored.getDaysAfterJoining() + " days after joining)");
    }

    /** Withdraws the approval: nothing more goes out until it is approved again. */
    public String withdrawOutreach(final String orgId) {
        return said(withdrawOutreachUnsaid(orgId));
    }

    private String withdrawOutreachUnsaid(final String orgId) {
        if (!canManage(orgId)) {
            return Text.get("feedback.shared.notAllowed");
        }
        final OrgOutreach stored = DAO.getInstance().getOrgOutreach(orgId).orElse(null);
        if (stored == null || stored.getStatus() != TripReminder.Status.APPROVED) {
            return null;
        }
        return store(stored.asDraft(), "withdrew the approval of the \"Can we help you?\" email");
    }

    private String store(final OrgOutreach outreach, final String what) {
        try {
            if (!DAO.getInstance().saveOrgOutreach(outreach)) {
                return Text.get("feedback.shared.savedBySomeoneElse");
            }
        } catch (final IOException ex) {
            log.error("Unable to save the outreach email of organization {}", outreach.getOrgId(), ex);
            return Text.get("feedback.reminderCommands.notSaved");
        }
        audit(outreach.getOrgId(), what);
        return null;
    }

    /** The email's subject as the signed-in admin would read it. */
    public String previewSubject(final String orgId) {
        final Person me = me();
        return (me == null || !canManage(orgId)) ? ""
                : senderSource.get().subjectFor(outreachOf(orgId), organization(orgId), me);
    }

    /** The email's body as the signed-in admin would read it, stop line included; safe to write out unescaped. */
    public String previewBody(final String orgId) {
        final Person me = me();
        return (me == null || !canManage(orgId)) ? ""
                : senderSource.get().bodyFor(outreachOf(orgId), organization(orgId), me, "#");
    }

    /**
     * Mails the stored email, as the admin would read it, to the admin's OWN address: never to a typed one, so the
     * button cannot mail strangers from the organization's address. A test writes nothing to the ledger.
     */
    public String sendTestOutreach(final String orgId) {
        return said(sendTestOutreachUnsaid(orgId));
    }

    private String sendTestOutreachUnsaid(final String orgId) {
        if (!canManage(orgId)) {
            return Text.get("feedback.shared.notAllowed");
        }
        final Person me = me();
        if (me == null || me.getEmail() == null || me.getEmail().isBlank()) {
            return Text.get("feedback.orgOutreach.noOwnAddress");
        }
        final Organization org = organization(orgId);
        final OrgOutreachSender sender = senderSource.get();
        final String from = sender.fromOf(org);
        if (from == null || from.isBlank()) {
            return Text.get("feedback.orgOutreach.noFrom");
        }
        final OrgOutreach outreach = outreachOf(orgId);
        if (!sender.sendTest(from, me.getEmail(), "[TEST] " + sender.subjectFor(outreach, org, me),
                sender.bodyFor(outreach, org, me, "#"), caller().auditActor())) {
            return Text.get("feedback.reminderCommands.testNotSent");
        }
        PageFeedback.info(Text.get("feedback.orgOutreach.testSent", me.getEmail()));
        return null;
    }

    /** Who the email went to, newest first, at most {@link #MAX_LISTED}. */
    public List<ReminderSend> outreachSends(final String orgId) {
        if (!canManage(orgId)) {
            return List.of();
        }
        final List<ReminderSend> out = new ArrayList<>();
        for (final ReminderSend send : DAO.getInstance().getReminderSends(TripReminderPlan.orgKey(orgId))) {
            if (OrgOutreach.LEDGER_ID.equals(send.getReminderId()) && out.size() < MAX_LISTED) {
                out.add(send);
            }
        }
        return out;
    }

    /** How many people asked the organization to stop these emails. */
    public int stoppedCount(final String orgId) {
        return !canManage(orgId) ? 0
                : (int) DAO.getInstance().getOutreachStops(orgId).stream().filter(OutreachStop::isStopped).count();
    }

    // ================================================================== the stop page (anonymous)

    /**
     * What the stop page shows for its link: {@code UNKNOWN}, {@code ASK} or {@code STOPPED}. Not gated: the
     * reader holds the link from their own email and is usually not signed in. It reads only.
     */
    public String stopState(final String orgId, final String personId, final String code) {
        return OrgOutreachSender.stopState(orgId, personId, code).name();
    }

    /** The organization a stop link names, for the stop page's sentence; "" when there is none. */
    public String stopOrgName(final String orgId) {
        return OrgOutreachSender.orgNameOf(orgId);
    }

    // ================================================================== suggested messages for new trips

    /** The organization's own suggested messages; empty means new trips get the built-in ones. */
    public List<TripReminder> suggested(final String orgId) {
        if (!canManage(orgId)) {
            return List.of();
        }
        return DAO.getInstance().getReminderPlan(TripReminderPlan.orgKey(orgId))
                .map(TripReminderPlan::getReminders).orElse(List.of());
    }

    /** The built-in suggestions, as the page lists them while the organization has none of its own. */
    public List<TripReminder> builtInSuggested() {
        final List<TripReminder> out = new ArrayList<>();
        for (final ReminderDefaults.Suggestion suggestion : ReminderDefaults.SUGGESTIONS) {
            out.add(fromSuggestion(suggestion));
        }
        return out;
    }

    private static TripReminder fromSuggestion(final ReminderDefaults.Suggestion suggestion) {
        return TripReminder.builder().id(UUID.randomUUID().toString()).kind(suggestion.kind())
                .name(suggestion.name()).anchor(suggestion.anchor()).offsetDays(suggestion.offsetDays()).build();
    }

    /** "Standard wording" for a suggestion with none of its own, else its subject. */
    public String wordingOf(final TripReminder reminder) {
        return usesStandardWording(reminder) ? Text.get("feedback.reminderCommands.wordingStandard")
                : reminder.getSubject();
    }

    /**
     * Whether a suggestion takes the standard words of its kind (the organization's starter template, in each
     * trip's own language) rather than its own: a built-in kind saved with no subject and no body.
     */
    public static boolean usesStandardWording(final TripReminder reminder) {
        return reminder.getKind() != TripReminder.Kind.CUSTOM && reminder.getSubject().isBlank()
                && reminder.getBody().isBlank();
    }

    /** Makes the built-in suggestions the organization's own list, to change from there. */
    public String startFromBuiltIn(final String orgId) {
        return said(startFromBuiltInUnsaid(orgId));
    }

    private String startFromBuiltInUnsaid(final String orgId) {
        if (!canManage(orgId)) {
            return Text.get("feedback.shared.notAllowed");
        }
        final TripReminderPlan plan = planOf(orgId);
        if (!plan.getReminders().isEmpty()) {
            return null;
        }
        for (final TripReminder reminder : builtInSuggested()) {
            plan.put(reminder);
        }
        return persist(orgId, plan, "made the built-in suggested messages its own");
    }

    /**
     * Adds or replaces one suggestion. A suggestion is never sent from here: it is only copied onto a trip, as a
     * draft, by that trip's "Add suggested messages".
     *
     * @param id        the suggestion to replace; blank adds one.
     * @param days      how many days from the anchor.
     * @param direction {@link #BEFORE} or {@link #AFTER} the anchor.
     * @param audience  who a CUSTOM suggestion goes to; ignored for a built-in kind, whose audience is its own.
     * @return why it was refused, or null when it was saved.
     */
    public String saveSuggested(final String orgId, final String id, final String name, final String kind,
            final String anchor, final int days, final String direction, final String audience, final String subject,
            final String body) {
        final String problem = said(saveSuggestedUnsaid(orgId, id, name, kind, anchor, days, direction, audience,
                subject, body));
        if (problem == null) {
            PageFeedback.callbackParam("smSaved", true);
        }
        return problem;
    }

    private String saveSuggestedUnsaid(final String orgId, final String id, final String name, final String kind,
            final String anchor, final int days, final String direction, final String audience, final String subject,
            final String body) {
        if (!canManage(orgId)) {
            return Text.get("feedback.shared.notAllowed");
        }
        final int offset = BEFORE.equals(direction) ? -Math.abs(days) : Math.abs(days);
        final TripReminder.Kind theKind = MoneyForms.parse(TripReminder.Kind.class, kind);
        final TripReminder.Anchor theAnchor = MoneyForms.parse(TripReminder.Anchor.class, anchor);
        final String problem = suggestedProblem(name, theKind, theAnchor, offset, subject, body);
        if (problem != null) {
            return problem;
        }
        // No words at all: a built-in kind takes the standard ones (suggestedProblem refused a custom one). Words
        // given are held to a trip message's rules: a subject needs a body, checked once cleaned.
        final boolean noWords = (subject == null || subject.isBlank()) && (body == null || body.isBlank());
        final String cleaned;
        if (noWords) {
            cleaned = "";
        } else {
            final ReminderCommands.Mailable mailable =
                    ReminderCommands.mailable(body, "feedback.reminderCommands.tagTooLong");
            if (mailable.problem() != null) {
                return mailable.problem();
            }
            cleaned = mailable.cleaned().body();
            final String unknown = unknownWordsProblem(ReminderText.unknownTokens(subject + " " + cleaned));
            if (unknown != null) {
                return unknown;
            }
        }
        final TripReminderPlan plan = planOf(orgId);
        if (plan.getReminders().size() >= ReminderCommands.MAX_REMINDERS && (id == null || id.isBlank())) {
            return Text.get("feedback.orgOutreach.tooMany", ReminderCommands.MAX_REMINDERS);
        }
        final String rowId = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id;
        plan.put(TripReminder.builder().id(rowId).kind(theKind).name(name.trim()).anchor(theAnchor)
                .offsetDays(offset).audience(MoneyForms.parse(TripReminder.Audience.class, audience))
                .subject((subject == null) ? "" : subject.trim()).body(cleaned).build());
        return persist(orgId, plan, "saved the suggested message '" + name.trim() + "'");
    }

    private static String suggestedProblem(final String name, final TripReminder.Kind kind,
            final TripReminder.Anchor anchor, final int offset, final String subject, final String body) {
        if (name == null || name.isBlank()) {
            return Text.get("feedback.reminderCommands.nameMissing");
        }
        if (name.trim().length() > MAX_NAME) {
            return Text.get("feedback.reminderCommands.nameTooLong", MAX_NAME);
        }
        if (kind == null || anchor == null || !anchor.isDated() || anchor == TripReminder.Anchor.FIXED_DATE) {
            return Text.get("feedback.orgOutreach.chooseWhen");
        }
        if (Math.abs(offset) > MAX_DAYS) {
            return Text.get("feedback.orgOutreach.daysRange", -MAX_DAYS, MAX_DAYS);
        }
        final boolean noWords = (subject == null || subject.isBlank()) && (body == null || body.isBlank());
        if (noWords) {
            // A built-in kind with no words takes the standard ones; a custom message has none to take.
            return (kind == TripReminder.Kind.CUSTOM) ? Text.get("feedback.reminderCommands.subjectMissing") : null;
        }
        if (subject == null || subject.isBlank()) {
            return Text.get("feedback.reminderCommands.subjectMissing");
        }
        return (subject.trim().length() > MAX_SUBJECT)
                ? Text.get("feedback.reminderCommands.subjectTooLong", MAX_SUBJECT) : null;
    }

    /** Removes one suggestion; when the last one goes, new trips get the built-in ones again. */
    public String removeSuggested(final String orgId, final String id) {
        return said(removeSuggestedUnsaid(orgId, id));
    }

    private String removeSuggestedUnsaid(final String orgId, final String id) {
        if (!canManage(orgId)) {
            return Text.get("feedback.shared.notAllowed");
        }
        final TripReminderPlan plan = planOf(orgId);
        final TripReminder gone = plan.reminder(id);
        if (gone == null || !plan.remove(id)) {
            return null;
        }
        return persist(orgId, plan, "removed the suggested message '" + gone.getName() + "'");
    }

    /** What a suggestion can be, for the dialog's menu: the built-in kinds, then "Custom". */
    public List<ReminderViews.Choice> kindChoices() {
        final List<ReminderViews.Choice> out = new ArrayList<>();
        for (final TripReminder.Kind kind : TripReminder.Kind.values()) {
            out.add(new ReminderViews.Choice(kind.name(), kind.getLabel()));
        }
        return out;
    }

    /** The trip dates a suggestion can count from: a suggestion has no date of its own and no flight. */
    public List<ReminderViews.Choice> anchorChoices() {
        final List<ReminderViews.Choice> out = new ArrayList<>();
        for (final TripReminder.Anchor anchor : List.of(TripReminder.Anchor.TRIP_START, TripReminder.Anchor.TRIP_END,
                TripReminder.Anchor.BALANCE_DUE_DATE)) {
            out.add(new ReminderViews.Choice(anchor.name(), anchor.getLabel()));
        }
        return out;
    }

    /** Who a custom suggestion can go to, for the dialog's menu. */
    public List<ReminderViews.Choice> audienceChoices() {
        final List<ReminderViews.Choice> out = new ArrayList<>();
        for (final TripReminder.Audience audience : TripReminder.Audience.values()) {
            out.add(new ReminderViews.Choice(audience.name(), audience.getLabel()));
        }
        return out;
    }

    /** How many days from its anchor a suggestion goes, for the dialog's number box. */
    public int daysOf(final TripReminder reminder) {
        return (reminder == null) ? NEW_DAYS : Math.abs(reminder.getOffsetDays());
    }

    /** {@link #BEFORE} or {@link #AFTER}, for the dialog's menu. */
    public String directionOf(final TripReminder reminder) {
        return (reminder == null || reminder.getOffsetDays() < 0) ? BEFORE : AFTER;
    }

    /**
     * The suggestion a row's Edit opens: found, it tells the page to open the dialog ({@code smPicked}); gone (removed
     * in another tab), it says so and answers null, so the dialog never opens on the last Edit's words.
     */
    public TripReminder pickSuggestion(final String orgId, final String id) {
        final TripReminder picked = suggestion(orgId, id);
        if (picked == null) {
            said(Text.get("feedback.orgOutreach.suggestionGone"));
        } else {
            PageFeedback.callbackParam("smPicked", true);
        }
        return picked;
    }

    /** One suggestion by id; null when there is none. */
    public TripReminder suggestion(final String orgId, final String id) {
        for (final TripReminder reminder : suggested(orgId)) {
            if (reminder.getId().equals(id)) {
                return reminder;
            }
        }
        return null;
    }

    /**
     * The messages "Add suggested messages" copies onto a trip of this organization: its own list, else the
     * built-in one. Never gated: a trip's facilitator, not an organization admin, is the one asking.
     */
    static List<TripReminder> suggestionsFor(final String orgId) {
        final List<TripReminder> own = (orgId == null || orgId.isBlank()) ? List.of()
                : DAO.getInstance().getReminderPlan(TripReminderPlan.orgKey(orgId))
                        .map(TripReminderPlan::getReminders).orElse(List.of());
        if (!own.isEmpty()) {
            return own;
        }
        final List<TripReminder> out = new ArrayList<>();
        for (final ReminderDefaults.Suggestion suggestion : ReminderDefaults.SUGGESTIONS) {
            out.add(fromSuggestion(suggestion));
        }
        return out;
    }

    /** The starter template whose words a built-in kind takes; null for a custom message. */
    static String starterTemplateOf(final TripReminder.Kind kind) {
        return Map.of(TripReminder.Kind.BALANCE_DUE, ReminderDefaults.BALANCE_DUE_ID,
                TripReminder.Kind.WAIVER_UNSIGNED, ReminderDefaults.WAIVER_ID,
                TripReminder.Kind.PASSPORT, ReminderDefaults.PASSPORT_ID,
                TripReminder.Kind.COUNTDOWN, ReminderDefaults.COUNTDOWN_ID).get(kind);
    }

    private static TripReminderPlan planOf(final String orgId) {
        return DAO.getInstance().getReminderPlan(TripReminderPlan.orgKey(orgId)).orElseGet(TripReminderPlan::new);
    }

    private String persist(final String orgId, final TripReminderPlan plan, final String what) {
        if (plan.getVersion() == 0L) {
            plan.setTripId(TripReminderPlan.orgKey(orgId));
            plan.setOrgId(orgId);
        }
        try {
            if (!DAO.getInstance().saveReminderPlan(plan)) {
                return Text.get("feedback.reminderCommands.notSaved");
            }
        } catch (final ConditionalCheckFailedException ex) {
            return Text.get("feedback.shared.savedBySomeoneElse");
        } catch (final IllegalArgumentException ex) {
            return Text.get("feedback.reminderCommands.tooLargeToSave");
        } catch (final IOException ex) {
            log.error("Unable to save the suggested messages of organization {}", orgId, ex);
            return Text.get("feedback.reminderCommands.notSaved");
        }
        audit(orgId, what);
        return null;
    }

    // ================================================================== plumbing

    /** Whether scheduled sending is on for the site ({@code reminders.enabled}): off, nothing is mailed yet. */
    public boolean isSendingOn() {
        return new ConfigCommands().getBoolean(KnownSettings.REMINDERS_ENABLED);
    }

    /** A moment in full, labeled as UTC, for the page's lists. Blank for none. */
    public String momentText(final Instant at) {
        return (at == null) ? ""
                : Formats.utcDateTime(LocalDateTime.ofInstant(at, ZoneOffset.UTC), RequestContext.currentLocale());
    }

    /** A refusal as the page shows it: in the growl, and returned for a dialog to show inside itself. */
    private static String said(final String problem) {
        if (problem != null) {
            PageFeedback.error(problem);
        }
        return problem;
    }

    private Caller caller() {
        return callerSource.get();
    }

    private Person me() {
        final Person.Id id = caller().personId();
        return (id == null) ? null : DAO.getInstance().getPerson(id, Cached.YES).orElse(null);
    }

    private static Organization organization(final String orgId) {
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES)
                .orElseGet(() -> Organization.builder().id(Organization.Id.from(orgId)).name("").build());
    }

    private void audit(final String orgId, final String what) {
        new AuditCommands().reminder(TripReminderPlan.orgKey(orgId), orgId, "Organization messages: " + what,
                caller().auditActor());
    }
}
