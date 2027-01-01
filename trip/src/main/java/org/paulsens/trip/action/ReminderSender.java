package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.StructuredTaskScope;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.push.PushNotifications;

/**
 * Sends ONE reminder of ONE trip: the single path a trip message takes to a mailbox, whether the sweep, an action
 * a traveler just took, or a facilitator's "Send now" started it. See {@code docs/reminders.md}. Three entry
 * points, one per shape of message, over one claim-then-mail path: {@link #sendAll} (everyone, for one send
 * date), {@link #sendEach} (the travelers whose own moment has come) and {@link #sendToOne} (one person, by
 * hand or for an action).
 *
 * <p>Two rules live here and nowhere else:
 * <ol>
 *   <li><b>Approved or nothing.</b> {@link #sendAll} re-checks {@link TripReminder#isApprovedFor} against the
 *       trip it is handed and sends nothing otherwise; no caller can forget to.</li>
 *   <li><b>At most once.</b> Each traveler's send is claimed in the ledger ({@code DAO.claimReminderSend}, a
 *       write-once put) BEFORE the mail goes out, and the outcome is recorded after. A claim that already
 *       exists is skipped, so two servers, a restart mid-run, or a "Send now" racing the scheduler deliver one
 *       message. A send that fails stays recorded as failed: it is shown to the facilitator, never retried
 *       silently, because missing a reminder beats sending it twice.</li>
 * </ol>
 */
@Slf4j
public class ReminderSender {
    private static MailCommands liveMail;

    /** One mail out; false when it could not be handed to the mail service. */
    @FunctionalInterface
    public interface Mailer {
        boolean send(String from, String to, String replyTo, String subject, String body, AuditActor who);
    }

    /** One push out, for a reminder that has push text. Never throws. */
    @FunctionalInterface
    public interface Pusher {
        void push(Trip trip, TripReminder reminder, Person.Id recipient, String title, String text);
    }

    /** What one {@link #sendAll} did. {@code refused} is non-null when nothing was attempted, and says why. */
    public record Summary(int sent, int failed, int noAddress, int alreadySent, String refused) {
        static Summary refusedBecause(final String why) {
            return new Summary(0, 0, 0, 0, why);
        }

        public boolean isRefused() {
            return refused != null;
        }

        /** "Sent to 12. 1 failed. 2 have no email address." */
        public String text() {
            if (refused != null) {
                return refused;
            }
            final StringBuilder out = new StringBuilder("Sent to " + sent + ".");
            if (failed > 0) {
                out.append(' ').append(failed).append(" failed.");
            }
            if (noAddress > 0) {
                out.append(' ').append(noAddress).append((noAddress == 1) ? " has" : " have")
                        .append(" no email address.");
            }
            if (alreadySent > 0) {
                out.append(' ').append(alreadySent).append(" already sent earlier.");
            }
            return out.toString();
        }
    }

    private final ReminderRecipients recipients;
    private final Mailer mailer;
    private final Pusher pusher;
    private final BiFunction<Trip, TripReminderPlan, String> fromSource;
    private final BiFunction<Trip, TripReminderPlan, String> replyToSource;
    private final Supplier<Instant> clock;

    /** The live wiring. */
    public ReminderSender() {
        this(new ReminderRecipients(), ReminderSender::sesSend, ReminderSender::appPush,
                ReminderSender::effectiveFrom, ReminderSender::effectiveReplyTo, Instant::now);
    }

    /** Test seam. */
    ReminderSender(final ReminderRecipients recipients, final Mailer mailer, final Pusher pusher,
            final BiFunction<Trip, TripReminderPlan, String> fromSource,
            final BiFunction<Trip, TripReminderPlan, String> replyToSource, final Supplier<Instant> clock) {
        this.recipients = recipients;
        this.mailer = mailer;
        this.pusher = pusher;
        this.fromSource = fromSource;
        this.replyToSource = replyToSource;
        this.clock = clock;
    }

    /**
     * A sender for tests outside this package (the scheduler's): the real audience and ledger, mail handed to
     * {@code mailer}, no push, a fixed From.
     */
    public static ReminderSender forTest(final Mailer mailer, final Supplier<Instant> clock) {
        return forTest(mailer, clock, "Trip Team <trips@example.com>");
    }

    /** As {@link #forTest(Mailer, Supplier)}, sending from {@code from} (blank: a trip with no sender). */
    public static ReminderSender forTest(final Mailer mailer, final Supplier<Instant> clock, final String from) {
        return new ReminderSender(new ReminderRecipients(), mailer, (trip, reminder, to, title, text) -> { },
                (trip, plan) -> from, (trip, plan) -> null, clock);
    }

    private static boolean sesSend(final String from, final String to, final String replyTo, final String subject,
            final String body, final AuditActor who) {
        // send() maps every failure to null and sends nothing in local mode (it answers an empty response).
        return mail().send(from, to, null, replyTo, subject, body, who) != null;
    }

    /**
     * One mail bean for every send (each {@code MailCommands} builds its own SES client), made on first use; the
     * organizations' outreach email ({@link OrgOutreachSender}) sends through this one too.
     */
    static synchronized MailCommands mail() {
        if (liveMail == null) {
            liveMail = new MailCommands();
        }
        return liveMail;
    }

    private static void appPush(final Trip trip, final TripReminder reminder, final Person.Id recipient,
            final String title, final String text) {
        PushNotifications.getInstance().tripReminder(trip, reminder, recipient, title, text);
    }

    /**
     * The From a trip's reminders go out from: the plan's own while the trip's organization may still send from
     * it, else what the trip's payment mail inherits (the org's default, then the site's). Null means no mail.
     */
    static String effectiveFrom(final Trip trip, final TripReminderPlan plan) {
        final OrgCommands orgs = new OrgCommands(() -> Caller.forActor(AuditActor.system()));
        final String own = (plan == null) ? null : plan.getMailFrom();
        if (own != null && !own.isBlank() && orgs.isOrgFromSendable(trip.getOrgId(), own)) {
            return own;
        }
        return orgs.inheritedPaymentFrom(trip);
    }

    /** The Reply-To: the plan's own, else the trip's facilitators, else none (replies go to the From). */
    static String effectiveReplyTo(final Trip trip, final TripReminderPlan plan) {
        final String own = (plan == null) ? null : plan.getReplyTo();
        return (own != null && !own.isBlank()) ? own : new MailAddressCommands().facilitatorEmails(trip);
    }

    /**
     * Mails ONE test rendering to one address, through the same mail seam as a real send. It claims nothing and
     * records nothing: a test is not part of the sent history.
     */
    public boolean sendTest(final String from, final String to, final String replyTo, final String subject,
            final String body, final AuditActor who) {
        return mailer.send(from, to, replyTo, subject, body, who);
    }

    /** Who {@code reminder} is about today: the sender's own answer, for a caller that must pick who is due. */
    public List<ReminderRecipients.Target> audience(final Trip trip, final TripReminder reminder,
            final LocalDate today) {
        return recipients.targets(trip, reminder, today);
    }

    /** One person as a target whatever their registration says ({@link ReminderRecipients#targetOf}). */
    public ReminderRecipients.Target targetOf(final Trip trip, final Person person, final LocalDate today) {
        return recipients.targetOf(trip, person, today);
    }

    /** One traveler as a target of this reminder today, or null ({@link ReminderRecipients#targetIn}). */
    public ReminderRecipients.Target targetIn(final Trip trip, final TripReminder reminder,
            final Person.Id personId, final LocalDate today) {
        return recipients.targetIn(trip, reminder, personId, today);
    }

    /**
     * Which ledger row a send claims, and how it was started: everything about one send that is not the traveler.
     *
     * @param sendDate the send date of a dated message, else null.
     * @param slot     null for a dated message (its slot is the date), else {@code ReminderSend.EACH} or the
     *                 event's id.
     * @param manual   true for a facilitator's send by hand (recorded on the row).
     * @param retake   the stored outcomes this send may take an EXISTING row over from; null for a send that
     *                 needs the row not to exist (every scheduled send).
     * @param again    true for a second copy to someone who already had the message.
     */
    private record Claim(LocalDate sendDate, String slot, boolean manual,
            Predicate<ReminderSend.Outcome> retake, boolean again, AuditActor who) {
    }

    /** What every send needs before the first traveler: why it may not go, or the From, Reply-To and clean body. */
    private record Ready(String refused, String from, String replyTo, TripReminder cleaned) {
    }

    private Ready ready(final Trip trip, final TripReminderPlan plan, final TripReminder reminder) {
        if (trip == null || plan == null || reminder == null) {
            return new Ready(Text.get("feedback.reminderCommands.nothingToSend"), null, null, null);
        }
        if (!reminder.isApprovedFor(trip)) {
            return new Ready(Text.get("feedback.reminderCommands.notApprovedNotSent"), null, null, null);
        }
        final String from = fromSource.apply(trip, plan);
        if (from == null || from.isBlank()) {
            return new Ready(Text.forKind(trip.getKind(), "feedback.reminderCommands.noFromNotSent"), null, null,
                    null);
        }
        // Cleaned ONCE here, on the way out, and merged per traveler in sendOne with ReminderText.render: the
        // same body for every one of them. Only the fan-out gets the cleaned copy; it is the one that mails.
        final RichTextHtml.Cleaned body = RichTextHtml.cleanNoting(reminder.getBody());
        if (body.dropped()) {
            // A row saved before the cleaner changed (a field inside a link address, refused in mail since
            // 2026-11-23): mailed as cleaned, and logged, so the drop is never silent.
            log.warn("Reminder '{}' of trip {} lost formatting the mail cleaner no longer keeps", reminder.getName(),
                    trip.getId());
        }
        return new Ready(null, from, replyToSource.apply(trip, plan), reminder.withBody(body.body()));
    }

    /**
     * Sends a DATED {@code reminder} to everyone it is about today, once each.
     *
     * @param sendDate the reminder's send date on this trip: the ledger key, so a late or repeated run of the
     *                 same date never mails anyone twice.
     * @param manual   true for a facilitator's "Send now" (recorded on each history row). A send by hand also
     *                 reaches a traveler whose earlier send was released ("Allow resend").
     */
    public Summary sendAll(final Trip trip, final TripReminderPlan plan, final TripReminder reminder,
            final LocalDate sendDate, final LocalDate today, final boolean manual, final AuditActor who) {
        if (reminder == null || sendDate == null || !sendDate.equals(reminder.sendDate(trip))) {
            return Summary.refusedBecause(Text.get((reminder == null || sendDate == null)
                    ? "feedback.reminderCommands.nothingToSend" : "feedback.reminderCommands.notApprovedNotSent"));
        }
        final Ready ready = ready(trip, plan, reminder);
        if (ready.refused() != null) {
            return Summary.refusedBecause(ready.refused());
        }
        final List<ReminderRecipients.Target> targets = recipients.targets(trip, reminder, today);
        final Claim claim = new Claim(sendDate, null, manual, manual ? ReminderSend.Outcome::isOpen : null, false,
                who);
        final List<ReminderSend.Outcome> outcomes = fanOut(trip, ready, claim, targets);
        if (targets.isEmpty()) {
            recordNobody(trip, reminder, sendDate, manual);
        }
        return summarize(outcomes);
    }

    /**
     * Sends a PER-TRAVELER {@code reminder} to the travelers whose own moment has come, once each for good: the
     * slot is {@code ReminderSend.EACH}, so a flight that moves after the send never mails again. The caller
     * decides who is due; who they are is still {@link ReminderRecipients}' answer.
     */
    public Summary sendEach(final Trip trip, final TripReminderPlan plan, final TripReminder reminder,
            final List<ReminderRecipients.Target> due, final AuditActor who) {
        final Ready ready = (reminder != null && reminder.isPerTraveler()) ? ready(trip, plan, reminder)
                : new Ready(Text.get("feedback.reminderCommands.nothingToSend"), null, null, null);
        if (ready.refused() != null) {
            return Summary.refusedBecause(ready.refused());
        }
        return summarize(fanOut(trip, ready, new Claim(null, ReminderSend.EACH, false, null, false, who), due));
    }

    /**
     * Sends {@code reminder} to ONE person: a triggered message answering what they just did, or a facilitator's
     * send to one traveler from the page.
     *
     * @param slot   the ledger slot: the send date's for a dated message (pass null and {@code sendDate}),
     *               {@code ReminderSend.EACH}, or the event's own id.
     * @param retake the stored outcomes an existing row may be taken over from (a missed, released or, for a
     *               deliberate second copy, sent one); null when the row must not exist yet.
     */
    public Summary sendToOne(final Trip trip, final TripReminderPlan plan, final TripReminder reminder,
            final ReminderRecipients.Target target, final LocalDate sendDate, final String slot,
            final boolean manual, final Predicate<ReminderSend.Outcome> retake, final AuditActor who) {
        final Ready ready = (target == null)
                ? new Ready(Text.get("feedback.reminderCommands.nothingToSend"), null, null, null)
                : ready(trip, plan, reminder);
        if (ready.refused() != null) {
            return Summary.refusedBecause(ready.refused());
        }
        final boolean again = retake != null && retake.test(ReminderSend.Outcome.SENT);
        return summarize(fanOut(trip, ready, new Claim(sendDate, slot, manual, retake, again, who),
                List.of(target)));
    }

    /**
     * Records that one person's moment came and the message did NOT go, and why it could not (the row's outcome
     * is {@code MISSED}). Written with the same write-once claim as a send, so it can never replace a send that
     * did happen. For a waiting triggered message whose time came while sending was off or it was not approved.
     */
    public void recordMissed(final Trip trip, final TripReminder reminder, final Person person, final String slot) {
        claim(ReminderSend.builder().tripId(trip.getId()).reminderId(reminder.getId()).slot(slot)
                .personId(person.getId()).reminderName(reminder.getName())
                .personName(CheckinCommands.displayName(person)).subject(reminder.getSubject())
                .outcome(ReminderSend.Outcome.MISSED).at(clock.get()).build(), null, false);
    }

    private List<ReminderSend.Outcome> fanOut(final Trip trip, final Ready ready, final Claim how,
            final List<ReminderRecipients.Target> targets) {
        // The mail merge's shape and its bound: one fork per traveler, a semaphore capping the SES calls in
        // flight, and the scope guaranteeing every send has finished (and is recorded) before the summary is built.
        final Semaphore permits = new Semaphore(MailCommands.MERGE_PARALLELISM);
        try (var scope = StructuredTaskScope.open()) {
            final List<StructuredTaskScope.Subtask<ReminderSend.Outcome>> sends = new ArrayList<>();
            for (final ReminderRecipients.Target target : targets) {
                sends.add(scope.fork(() -> sendUnderPermit(permits, trip, ready, how, target)));
            }
            scope.join();
            final List<ReminderSend.Outcome> outcomes = new ArrayList<>();
            for (final StructuredTaskScope.Subtask<ReminderSend.Outcome> sent : sends) {
                outcomes.add(sent.get());
            }
            return outcomes;
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending trip reminders", ex);
        }
    }

    /** One traveler's send under a permit. Never throws: null means "already claimed, nothing done". */
    private ReminderSend.Outcome sendUnderPermit(final Semaphore permits, final Trip trip, final Ready ready,
            final Claim how, final ReminderRecipients.Target target) {
        try {
            permits.acquire();
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
        try {
            return sendOne(trip, ready, how, target);
        } catch (final RuntimeException ex) {
            log.error("Reminder '{}' of trip {} failed for {}", ready.cleaned().getName(), trip.getId(),
                    target.getPersonId(), ex);
            return ReminderSend.Outcome.FAILED;
        } finally {
            permits.release();
        }
    }

    private ReminderSend.Outcome sendOne(final Trip trip, final Ready ready, final Claim how,
            final ReminderRecipients.Target target) {
        final TripReminder reminder = ready.cleaned();
        final String from = ready.from();
        final String replyTo = ready.replyTo();
        final AuditActor who = how.who();
        final List<String> addresses = target.mailTo().stream().map(Person::getEmail).toList();
        final ReminderSend claim = ReminderSend.builder().tripId(trip.getId()).reminderId(reminder.getId())
                .sendDate(how.sendDate()).slot(how.slot()).personId(target.traveler().getId())
                .reminderName(reminder.getName()).personName(target.getName())
                .toEmail(String.join(", ", addresses)).subject(reminder.getSubject())
                .outcome(ReminderSend.Outcome.CLAIMED).manual(how.manual()).again(how.again())
                .at(clock.get()).build();
        if (!claim(claim, how.retake(), how.again())) {
            return null;
        }
        if (target.mailTo().isEmpty()) {
            return record(claim.withOutcome(ReminderSend.Outcome.NO_ADDRESS));
        }
        boolean allSent = true;
        for (final Person addressee : target.mailTo()) {
            final Map<String, String> values = ReminderRecipients.valuesFor(target, addressee);
            allSent &= mailer.send(from, addressee.getEmail(), replyTo,
                    ReminderText.renderPlain(reminder.getSubject(), values),
                    ReminderText.render(reminder.getBody(), values), who); // body cleaned in sendAll
            if (reminder.isPush()) {
                pusher.push(trip, reminder, addressee.getId(),
                        ReminderText.renderPlain(reminder.getSubject(), values),
                        ReminderText.renderPlain(reminder.getPushText(), values));
            }
        }
        return record(claim.withPushed(reminder.isPush())
                .withOutcome(allSent ? ReminderSend.Outcome.SENT : ReminderSend.Outcome.FAILED));
    }

    /**
     * The claim: a row that did not exist, or (only for a send that says which outcomes it may take over) one
     * that did and still has one of those outcomes.
     */
    private static boolean claim(final ReminderSend claim, final Predicate<ReminderSend.Outcome> retake,
            final boolean again) {
        try {
            // A second copy is only ever a take-over of the row the page showed as sent: with no row, there is
            // nothing to send "again", and a fresh row would be counted as a first copy it never was.
            return (!again && DAO.getInstance().claimReminderSend(claim))
                    || (retake != null && DAO.getInstance().takeOverReminderSend(claim, retake));
        } catch (final IOException ex) {
            // No claim, no mail: an unrecorded send could be repeated by the next run.
            log.error("Unable to claim reminder send {} of trip {}", claim.getSortKey(), claim.getTripId(), ex);
            return false;
        }
    }

    private static ReminderSend.Outcome record(final ReminderSend send) {
        try {
            DAO.getInstance().saveReminderSend(send);
        } catch (final IOException ex) {
            // The claim row stays "Sending", which the history shows; the mail itself already went (or failed).
            log.error("Unable to record reminder send {} of trip {}", send.getSortKey(), send.getTripId(), ex);
        }
        return send.getOutcome();
    }

    /**
     * A run that matched nobody still leaves one row (no traveler), so the page can say "sent, nobody needed
     * it" instead of calling an on-time run with an empty audience "missed".
     */
    private void recordNobody(final Trip trip, final TripReminder reminder, final LocalDate sendDate,
            final boolean manual) {
        claim(ReminderSend.builder().tripId(trip.getId()).reminderId(reminder.getId()).sendDate(sendDate)
                .reminderName(reminder.getName()).personName("(nobody needed this message)")
                .subject(reminder.getSubject()).outcome(ReminderSend.Outcome.NOBODY).manual(manual)
                .at(clock.get()).build(), null, false);
    }

    private static Summary summarize(final List<ReminderSend.Outcome> outcomes) {
        int sent = 0;
        int failed = 0;
        int noAddress = 0;
        int already = 0;
        for (final ReminderSend.Outcome outcome : outcomes) {
            if (outcome == null) {
                already++;
            } else if (outcome == ReminderSend.Outcome.SENT) {
                sent++;
            } else if (outcome == ReminderSend.Outcome.NO_ADDRESS) {
                noAddress++;
            } else {
                failed++;
            }
        }
        return new Summary(sent, failed, noAddress, already, null);
    }
}
