package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.Arrays;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.Util;

/**
 * The audit API for XHTML pages.
 *
 * <p>Pages used to build their own records: a type string and a message assembled from a chain of
 * {@code .concat()} calls. Three problems followed from that, all of them visible in the five years of history
 * this replaces:
 *
 * <ul>
 *   <li>The type drifted -- {@code ADMIN}, {@code REG}, {@code saveTx}, {@code PWReset} -- because nothing
 *       constrained it. Here the page picks a METHOD, and the method picks the action.</li>
 *   <li>The actor was whatever variable was in scope, which was often the person being acted ON. A registration
 *       cancelled by an admin was recorded against the traveller, so the trail said they cancelled it
 *       themselves. Here the actor is always the signed-in session and pages cannot pass one.</li>
 *   <li>A {@code .concat()} on a null field throws and aborts the whole event block, so a person with no cell
 *       number silently lost the audit record AND everything after it. Message building moved here, where a
 *       null is just a null.</li>
 * </ul>
 *
 * <p>Every method RETURNS the message it recorded, because several pages send the same text as a notification
 * email -- that is why they built the string themselves in the first place.
 *
 * <h2>The {@code AuditActor} overloads, and why they are not a loophole</h2>
 *
 * <p>Every method has a sibling taking an explicit {@link AuditActor}. That looks like it reopens the second
 * problem above -- callers choosing an actor, and choosing wrong -- so it is worth being precise about what
 * changed and what did not.
 *
 * <p>The invariant is still "the actor is the signed-in session". What varies is only HOW that session is
 * reached. {@link AuditActor#current()} finds it through {@code FacesContext}, a ThreadLocal that exists only on
 * a JSF request; on a JAX-RS thread it returns an empty actor, silently, and the write still succeeds. So a REST
 * caller that could not pass an actor would not get the safe old behaviour -- it would get NO attribution at
 * all, which is strictly worse than the bug this class was written to fix.
 *
 * <p>The overloads therefore take an actor resolved by {@link AuditActor#from(jakarta.servlet.http.HttpSession)}
 * -- the same session, the same two keys, read without {@code FacesContext}. Pages keep calling the no-arg forms
 * and still cannot pass one. Nothing may pass an actor it did not get from the caller's own session.
 */
@Slf4j
@Named("audit")
@ApplicationScoped
public class AuditCommands {

    /**
     * The signed-in user as an {@link AuditActor}, for pages that must hand one to a bean.
     *
     * <p>Exists so an XHTML page can pass the actor EXPLICITLY -- {@code mail.send(..., audit.currentActor)} --
     * rather than the bean resolving it behind the caller's back. The difference matters because the bean
     * cannot tell whether it is on a request thread, and if it is not, resolving it there yields nobody
     * silently; the page always can, because a page only ever runs on one.
     *
     * <p>JSF only. Anything without a {@code FacesContext} -- a resource, a scheduler -- has its own answer:
     * {@code AuditActor.from(session)} or {@link AuditActor#system()}.
     */
    public AuditActor getCurrentActor() {
        return AuditActor.current();
    }

    /**
     * Records an arbitrary message with a free-text type.
     *
     * @deprecated Prefer a typed method below. This exists for pages not yet converted and for genuinely
     *         one-off events; an unrecognised type is recorded as {@code UNKNOWN} with the original text kept,
     *         so nothing is lost, but such records cannot be filtered on properly.
     * @param userEmail The user (email) this message pertains to.
     * @param auditType The TYPE of message (i.e. LOGIN, CREATE_CREDS, etc).
     * @param msg       The "message" to write to the audit log.
     */
    @Deprecated
    public void log(final String userEmail, final String auditType, final String msg) {
        Audit.log(Util.orDefault(userEmail, ""), Util.orDefault(auditType, ""),
                Util.orDefault(msg, "[no message]"));
    }

    /**
     * An admin created, edited or deleted a person record.
     *
     * @param target what was acted on.
     * @param what   the change, e.g. "EDITED" or "DELETED".
     */
    public String person(final Person target, final String what) {
        return person(target, what, AuditActor.current());
    }

    /** @see #person(Person, String) */
    public String person(final Person target, final String what, final AuditActor who) {
        final String msg = what + " " + describe(target);
        return record(AuditAction.PERSON, AuditOutcome.SUCCESS, target, msg, who);
    }

    /**
     * Payment lifecycle events (start / completion / failure), targeted at the PAYMENT id so a payment's
     * whole story lines up under one target. The message returns to the caller (pages reuse audit text).
     * The actor is passed explicitly everywhere: captures complete on return requests and retries can run
     * from the reconciliation page, so {@code AuditActor.current()} is the wrong default here.
     */
    public String payment(final String paymentId, final boolean succeeded, final String msg,
            final AuditActor who) {
        return payment(paymentId, null, succeeded, msg, who);
    }

    /**
     * {@link #payment(String, boolean, String, AuditActor)} with the payment in hand: the record lands in
     * the payment's organization's trail whichever host it was recorded from (captures complete on return
     * requests, retries run from the shared host's reconciliation page).
     */
    public String payment(final Payment payment, final boolean succeeded, final String msg,
            final AuditActor who) {
        return payment(payment.getPaymentId(), payment.getOrgId(), succeeded, msg, who);
    }

    private static String payment(final String paymentId, final String orgId, final boolean succeeded,
            final String msg, final AuditActor who) {
        Audit.builder(AuditAction.PAYMENT, succeeded ? AuditOutcome.SUCCESS : AuditOutcome.FAILURE)
                .actor((who == null) ? AuditActor.current() : who)
                .target(AuditEventBuilder.TARGET_PAYMENT, paymentId)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /**
     * A family-account membership change. The message is fully formed by the caller ({@code FamilyCommands}
     * builds it from the specific mutation: created/linked/unlinked/manager granted/...), because the verbs
     * vary too much for a prefix helper; the target is the person the change is ABOUT (the member), while the
     * actor identifies who did it.
     */
    public String family(final Person target, final String msg) {
        return family(target, msg, AuditActor.current());
    }

    /** @see #family(Person, String) */
    public String family(final Person target, final String msg, final AuditActor who) {
        return record(AuditAction.FAMILY, AuditOutcome.SUCCESS, target, msg, who);
    }

    /** An account's login address changed, which is the event that makes older records look misattributed. */
    public String loginChanged(final Person target, final String oldEmail) {
        return loginChanged(target, oldEmail, AuditActor.current());
    }

    /** @see #loginChanged(Person, String) */
    public String loginChanged(final Person target, final String oldEmail, final AuditActor who) {
        final String msg = "Login for " + describe(target) + " changed from " + oldEmail
                + " to " + emailOf(target);
        return record(AuditAction.PERSON, AuditOutcome.SUCCESS, target, msg, who);
    }

    /** Credentials were removed, so this person can no longer sign in. */
    public String credentialsRemoved(final Person target) {
        return credentialsRemoved(target, AuditActor.current());
    }

    /** @see #credentialsRemoved(Person) */
    public String credentialsRemoved(final Person target, final AuditActor who) {
        final String msg = "Credentials removed for " + describe(target);
        return record(AuditAction.DELETE_CREDS, AuditOutcome.SUCCESS, target, msg, who);
    }

    /** Someone registered for a trip. */
    public String registered(final Person target, final Trip trip) {
        return registered(target, trip, AuditActor.current());
    }

    /** @see #registered(Person, Trip) */
    public String registered(final Person target, final Trip trip, final AuditActor who) {
        final String msg = describe(target) + " just registered for the '" + titleOf(trip) + "' trip.";
        return record(AuditAction.REGISTRATION, AuditOutcome.SUCCESS, target, msg, who, orgOf(trip));
    }

    /** A registration was approved -- an event that previously left NO record at all. */
    public String registrationApproved(final Person target, final Trip trip) {
        return registrationApproved(target, trip, AuditActor.current());
    }

    /** @see #registrationApproved(Person, Trip) */
    public String registrationApproved(final Person target, final Trip trip, final AuditActor who) {
        final String msg = actorEmail(who) + " approved " + describe(target)
                + " for '" + titleOf(trip) + "'.";
        return record(AuditAction.REGISTRATION, AuditOutcome.SUCCESS, target, msg, who, orgOf(trip));
    }

    /** A registration was moved between trips. */
    public String registrationMoved(final Person target, final Trip from, final Trip to) {
        return registrationMoved(target, from, to, AuditActor.current());
    }

    /** @see #registrationMoved(Person, Trip, Trip) */
    public String registrationMoved(
            final Person target, final Trip from, final Trip to, final AuditActor who) {
        final String msg = actorEmail(who) + " moved " + describe(target)
                + " from '" + titleOf(from) + "' to '" + titleOf(to) + "'.";
        return record(AuditAction.REGISTRATION, AuditOutcome.SUCCESS, target, msg, who, orgOf(to));
    }

    /**
     * A lodging change: accommodation, offer or reservation created/edited/cancelled, or bills recomputed.
     *
     * @param targetType {@code AuditEventBuilder.TARGET_ACCOMMODATION}, {@code TARGET_OFFER} or
     *                   {@code TARGET_RESERVATION}.
     * @param orgId      the trip's org for offers and reservations; null for a (global) accommodation.
     */
    public String lodging(final String targetType, final String targetId, final String orgId, final String msg) {
        return lodging(targetType, targetId, orgId, msg, AuditActor.current());
    }

    /** @see #lodging(String, String, String, String) */
    public String lodging(final String targetType, final String targetId, final String orgId, final String msg,
            final AuditActor who) {
        Audit.builder(AuditAction.LODGING, AuditOutcome.SUCCESS)
                .actor(who == null ? AuditActor.current() : who)
                .target(targetType, targetId)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /**
     * A stored file changed: uploaded, replaced, rotated, described, moved or deleted.
     *
     * @param orgId the organization that OWNS the file (its trip's, the branded organization, a stylesheet's
     *              owner), so the record lands in that organization's trail whichever site the request came
     *              in on; null for a file no organization owns (a person's picture, a global accommodation's
     *              photo), which leaves the site of the request in charge.
     */
    public static String media(final String key, final String orgId, final String msg, final AuditActor who) {
        Audit.builder(AuditAction.MEDIA, AuditOutcome.SUCCESS)
                .actor(who == null ? AuditActor.current() : who)
                .target(AuditEventBuilder.TARGET_MEDIA, key)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /** A trip budget change: its inputs, a line or a lodging line saved, moved or deleted. Targets the trip. */
    public String budget(final String tripId, final String orgId, final String msg) {
        return budget(tripId, orgId, msg, AuditActor.current());
    }

    /** @see #budget(String, String, String) */
    public String budget(final String tripId, final String orgId, final String msg, final AuditActor who) {
        Audit.builder(AuditAction.BUDGET, AuditOutcome.SUCCESS)
                .actor(who == null ? AuditActor.current() : who)
                .target(AuditEventBuilder.TARGET_TRIP, tripId)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /**
     * A trip that has ledger rows was moved to another organization, and its rows re-stamped with it
     * ({@code TripCommands.saveTrip}). One record in EACH organization's trail: the one that lost the rows must
     * be able to find out where they went, and the one that gained them where they came from.
     */
    public String tripLedgerMoved(final Trip trip, final String fromOrgId, final int moved, final int failed,
            final AuditActor who) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        final String msg = describeActor(actor) + " moved trip '" + trip.getTitle() + "' from organization "
                + (fromOrgId == null ? "(none)" : fromOrgId) + " to " + trip.getOrgId() + "; " + moved
                + " of its transactions moved with it" + (failed == 0 ? "" : ", " + failed + " FAILED to move");
        for (final String orgId : Arrays.asList(fromOrgId, trip.getOrgId())) {
            if (orgId != null) {
                Audit.builder(AuditAction.TRANSACTION, AuditOutcome.of(failed == 0))
                        .actor(actor)
                        .target(AuditEventBuilder.TARGET_TRIP, trip.getId())
                        .org(orgId)
                        .message(msg)
                        .log();
            }
        }
        return msg;
    }

    /**
     * An organization's "How to pay" page was given its starter text ({@code PayPageCommands.ensurePage}). The
     * actor is the system: the seed runs on the first render of the page, whoever asked for it, a signed-out
     * visitor included, so no person made this change and the trail must not name one.
     */
    public String payPageSeeded(final Organization org, final String pageKey) {
        final String msg = "How to pay page seeded with its starter text for organization '" + org.getName()
                + "' (" + pageKey + ")";
        Audit.builder(AuditAction.ORGANIZATION, AuditOutcome.SUCCESS)
                .actor(AuditActor.system())
                .target(AuditEventBuilder.TARGET_ORGANIZATION, org.getId().getValue())
                .org(org.getId().getValue())
                .message(msg)
                .log();
        return msg;
    }

    /** A change to a trip's scheduled messages, or a batch of them sent. Targets the trip. */
    public String reminder(final String tripId, final String orgId, final String msg, final AuditActor who) {
        Audit.builder(AuditAction.REMINDER, AuditOutcome.SUCCESS)
                .actor(who == null ? AuditActor.current() : who)
                .target(AuditEventBuilder.TARGET_TRIP, tripId)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /**
     * A waiver change: an organization's document created, published, renamed or retired
     * ({@code targetType} {@code TARGET_WAIVER}), or a trip's required documents changed ({@code TARGET_TRIP}).
     */
    public String waiver(final String targetType, final String targetId, final String orgId, final String msg,
            final AuditActor who) {
        Audit.builder(AuditAction.WAIVER, AuditOutcome.SUCCESS)
                .actor(who == null ? AuditActor.current() : who)
                .target(targetType, targetId)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /**
     * A store change or an order's step, in the organization's trail ({@code docs/store.md}, "Audit").
     *
     * @param targetId  what changed: {@code settings}, {@code product:{productId}} or {@code order:{orderId}}.
     * @param succeeded false for an attempt that was refused or failed, which is recorded too.
     */
    public String store(final String orgId, final String targetId, final boolean succeeded, final String msg) {
        Audit.builder(AuditAction.STORE, AuditOutcome.of(succeeded))
                .actor(AuditActor.current())
                .target(AuditEventBuilder.TARGET_STORE, targetId)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /** A traveler's document was agreed to; targets the traveler, the acceptance row being the record. */
    public String waiverAccepted(final Person traveler, final Trip trip, final String title, final int version,
            final boolean onBehalf, final AuditActor who) {
        final String msg = actorEmail(who) + " agreed to '" + title + "' v" + version
                + (onBehalf ? " on behalf of " + describe(traveler) : "") + " for '" + titleOf(trip) + "'.";
        return record(AuditAction.WAIVER, AuditOutcome.SUCCESS, traveler, msg, who, orgOf(trip));
    }

    /** An expense report change: its details, a currency or an expense saved, moved or deleted, or a submit. */
    public String expenseReport(final String tripId, final String orgId, final String msg, final AuditActor who) {
        Audit.builder(AuditAction.EXPENSE_REPORT, AuditOutcome.SUCCESS)
                .actor(who == null ? AuditActor.current() : who)
                .target(AuditEventBuilder.TARGET_TRIP, tripId)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    /** A registration was cancelled. */
    public String registrationRemoved(final Person target, final Trip trip) {
        return registrationRemoved(target, trip, AuditActor.current());
    }

    /** @see #registrationRemoved(Person, Trip) */
    public String registrationRemoved(final Person target, final Trip trip, final AuditActor who) {
        final String msg = describe(target) + " was removed from '" + titleOf(trip) + "'.";
        return record(AuditAction.REGISTRATION, AuditOutcome.SUCCESS, target, msg, who, orgOf(trip));
    }

    /** A registration status change with no dedicated event: un-approve, or reviving a removed row. */
    public String registrationStatusChanged(final Person target, final Trip trip, final String from,
            final String to) {
        return registrationStatusChanged(target, trip, from, to, AuditActor.current());
    }

    /** @see #registrationStatusChanged(Person, Trip, String, String) */
    public String registrationStatusChanged(final Person target, final Trip trip, final String from,
            final String to, final AuditActor who) {
        final String msg = actorEmail(who) + " changed " + describe(target) + "'s registration on '"
                + titleOf(trip) + "' from " + from + " to " + to + ".";
        return record(AuditAction.REGISTRATION, AuditOutcome.SUCCESS, target, msg, who, orgOf(trip));
    }

    /** Staff checked someone in at the event ({@code docs/checkin.md}): its own action, so arrivals filter apart. */
    public String checkedIn(final Person target, final Trip trip, final AuditActor who) {
        final String msg = actorEmail(who) + " checked in " + describe(target) + " at '" + titleOf(trip) + "'.";
        return record(AuditAction.CHECKIN, AuditOutcome.SUCCESS, target, msg, who, orgOf(trip));
    }

    /** A trip manager undid a check-in (the wrong person was scanned). */
    public String checkInCleared(final Person target, final Trip trip, final AuditActor who) {
        final String msg = actorEmail(who) + " cleared the check-in of " + describe(target) + " at '"
                + titleOf(trip) + "'.";
        return record(AuditAction.CHECKIN, AuditOutcome.SUCCESS, target, msg, who, orgOf(trip));
    }

    /** A todo item's status changed for someone. */
    public String todoStatus(final Person target, final String description, final String status) {
        return todoStatus(target, description, status, AuditActor.current());
    }

    /** @see #todoStatus(Person, String, String) */
    public String todoStatus(
            final Person target, final String description, final String status, final AuditActor who) {
        final String msg = "Set '" + description + "' to " + status + " for " + describe(target);
        return record(AuditAction.TODO, AuditOutcome.SUCCESS, target, msg, who);
    }

    /**
     * A transaction was recorded or edited against someone's account.
     *
     * <p>The message names BOTH people on purpose. It is not only an audit record: {@code transaction.xhtml}
     * sends it verbatim as the body of the notification email, so whatever is left out of it is unavailable
     * to the person reading that mail. Phase 10 moved this text out of the XHTML and, in doing so, dropped the
     * actor -- leaving a notification that said what was recorded and for whom, but not who did it. The record
     * itself still carried actorEmail; the human-readable half is what regressed.
     */
    public String transaction(final Person target, final Transaction tx) {
        return transaction(target, tx, AuditActor.current());
    }

    /** @see #transaction(Person, Transaction) */
    public String transaction(final Person target, final Transaction tx, final AuditActor who) {
        return ledgerEvent(target, tx, who, "recorded");
    }

    /**
     * A transaction was deleted from someone's account.
     *
     * <p>Deleting a money row was the one ledger mutation with no trail at all: the Delete button on
     * {@code transaction.xhtml}, the trash icon on {@code transactions.jsf} and the group editor's member
     * removal each wrote the soft-delete and nothing else. The amount and note are spelled into the message
     * because a deleted row is no longer readable through any DAO, so the record is the only surviving
     * description of what was removed.
     */
    public String transactionDeleted(final Person target, final Transaction tx) {
        return transactionDeleted(target, tx, AuditActor.current());
    }

    /** @see #transactionDeleted(Person, Transaction) */
    public String transactionDeleted(final Person target, final Transaction tx, final AuditActor who) {
        return ledgerEvent(target, tx, who, "deleted");
    }

    /**
     * One ledger row's record, targeted at the PERSON whose account it is. An event holds ONE target, and the
     * trail is searched by person ({@code AuditQuery.matches} looks at the target's email and id), so the person
     * wins; the row is described by the message. Both callers used to set the TRANSACTION target and then
     * overwrite it with the person while their comments claimed both were kept. The transaction id is the
     * target only when there is no person to name.
     */
    private static String ledgerEvent(
            final Person target, final Transaction tx, final AuditActor who, final String verb) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        final String msg = describeActor(actor) + " " + verb + " $" + amountOf(tx) + " (" + noteOf(tx) + ") for "
                + describe(target);
        // The ROW's org, not the site's: a ledger row belongs to its trip's organization, and an admin can
        // record one from the shared host (docs/payments.md, "site reach").
        final AuditEventBuilder builder = Audit.builder(AuditAction.TRANSACTION, AuditOutcome.SUCCESS)
                .actor(actor)
                .org(tx == null ? null : tx.getOrgId())
                .message(msg);
        if (target != null) {
            builder.targetPerson(target);
        } else if (tx != null && tx.getTxId() != null) {
            builder.target(AuditEventBuilder.TARGET_TRANSACTION, tx.getTxId());
        }
        builder.log();
        return msg;
    }

    /**
     * A whole Shared/Batch group was deleted -- its last member removed, which leaves no transaction at all.
     *
     * <p>Targeted at the TRANSACTION rather than a person: unlike every other record here, this event is not
     * about one traveller. The per-row {@link #transactionDeleted} records that accompany it say whose rows
     * went; only this one says the transaction itself is gone.
     */
    public String groupTransactionDeleted(final Transaction tx, final int members) {
        return groupTransactionDeleted(tx, members, AuditActor.current());
    }

    /** @see #groupTransactionDeleted(Transaction, int) */
    public String groupTransactionDeleted(final Transaction tx, final int members, final AuditActor who) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        final String msg = describeActor(actor) + " deleted the $" + amountOf(tx) + " " + typeOf(tx)
                + " transaction (" + noteOf(tx) + "), removing its last of " + members
                + (members == 1 ? " member" : " members");
        final AuditEventBuilder builder = Audit.builder(AuditAction.TRANSACTION, AuditOutcome.SUCCESS)
                .actor(actor)
                .org(tx == null ? null : tx.getOrgId())
                .message(msg);
        if (tx != null && tx.getTxId() != null) {
            builder.target(AuditEventBuilder.TARGET_TRANSACTION, tx.getTxId());
        }
        builder.log();
        return msg;
    }

    /** A password reset was requested through the forgot-password flow. */
    public String passwordReset(final String email, final boolean succeeded, final String detail) {
        final String msg = succeeded ? "Password reset sent" : "Password reset failed: " + detail;
        Audit.builder(AuditAction.PASSWORD_RESET, AuditOutcome.of(succeeded))
                // Nobody is signed in during this flow, so the account holder is the truthful actor.
                .currentActor(email)
                .targetPerson(email, null)
                .message(msg)
                .log();
        return msg;
    }

    /**
     * An admin began acting as another user.
     *
     * <p>Also previously unaudited. Without it, every subsequent action in that session appears to have been
     * performed by the person being impersonated, and nothing anywhere records that a switch happened.
     */
    public String impersonation(final Person target) {
        return impersonation(target, AuditActor.current());
    }

    /** @see #impersonation(Person) */
    public String impersonation(final Person target, final AuditActor who) {
        final String msg = actorEmail(who) + " is now acting as " + describe(target);
        return record(AuditAction.IMPERSONATION, AuditOutcome.SUCCESS, target, msg, who);
    }

    private static String record(final AuditAction action, final AuditOutcome outcome, final Person target,
            final String msg, final AuditActor who) {
        return record(action, outcome, target, msg, who, null);
    }

    /** {@link #record} with the owning organization when the caller has the entity that knows it. */
    private static String record(final AuditAction action, final AuditOutcome outcome, final Person target,
            final String msg, final AuditActor who, final String orgId) {
        Audit.builder(action, outcome)
                .actor(who == null ? AuditActor.current() : who)
                .targetPerson(target)
                .org(orgId)
                .message(msg)
                .log();
        return msg;
    }

    private static String orgOf(final Trip trip) {
        return trip == null ? null : trip.getOrgId();
    }

    /** "First Last [email]", tolerating any of them being null -- the old concat chains did not. */
    static String describe(final Person person) {
        if (person == null) {
            return "(unknown person)";
        }
        final StringBuilder text = new StringBuilder();
        // getPreferredName() already falls back to the first name; it is null only if both are.
        append(text, person.getPreferredName());
        append(text, person.getLast());
        if (person.getEmail() != null) {
            text.append(text.isEmpty() ? "" : " ").append('[').append(person.getEmail()).append(']');
        }
        return text.isEmpty() ? "(unnamed person)" : text.toString();
    }

    private static void append(final StringBuilder text, final String part) {
        if (part != null && !part.isBlank()) {
            text.append(text.isEmpty() ? "" : " ").append(part);
        }
    }

    private static String actorEmail(final AuditActor who) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        return (actor.email() == null) ? "Someone" : actor.email();
    }

    /**
     * The signed-in user as "First Last [email]", for messages a human reads.
     *
     * <p>Resolved by EMAIL rather than by the session's userId, which matters during impersonation: acting as
     * someone else replaces userId with THEIR id but leaves loginEmail as the admin's, so the email is the one
     * that still identifies who is really doing this.
     *
     * <p>Falls back to the bare email, then to "Someone". A missing name must never cost us the record.
     */
    private static String describeActor(final AuditActor who) {
        final AuditActor actor = (who == null) ? AuditActor.current() : who;
        if (actor.email() == null) {
            return "Someone";
        }
        try {
            final Person person = PersonCommands.getPersonCommands().getPersonByEmail(actor.email());
            if (person != null) {
                return describe(person);
            }
        } catch (final RuntimeException ex) {
            log.debug("Could not resolve a name for actor {}; using the email", actor.email(), ex);
        }
        return actor.email();
    }

    private static String emailOf(final Person person) {
        return (person == null || person.getEmail() == null) ? "(no email)" : person.getEmail();
    }

    private static String titleOf(final Trip trip) {
        return (trip == null || trip.getTitle() == null) ? "(unknown trip)" : trip.getTitle();
    }

    private static String amountOf(final Transaction tx) {
        return (tx == null || tx.getAmount() == null) ? "0" : String.valueOf(tx.getAmount());
    }

    private static String noteOf(final Transaction tx) {
        return (tx == null || tx.getNote() == null) ? "" : tx.getNote();
    }

    /** "Shared", "Batch", or "" for a plain row -- a group delete's message turns on which it was. */
    private static String typeOf(final Transaction tx) {
        return (tx == null || tx.getType() == null) ? "" : tx.getType().name();
    }
}
