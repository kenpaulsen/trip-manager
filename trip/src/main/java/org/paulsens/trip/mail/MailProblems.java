package org.paulsens.trip.mail;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Person;

/**
 * The addresses our mail cannot reach ({@code docs/mail-problems.md}): recorded from the mail service's bounce and
 * complaint reports, looked up before every send, and cleared by "Try again".
 *
 * <p><b>A lookup never stops mail by failing.</b> Every send asks here first, so a store that cannot be read (a
 * deployment that runs before its table exists, a cache outage) answers "no problem" and the mail goes out as it
 * did before this class existed. The cost of that direction is one more bounce; the cost of the other would be no
 * mail at all.
 */
@Slf4j
public class MailProblems {

    private final SesSuppression suppression;
    private final Supplier<DAO> store;

    /** Package-visible for tests: a fake suppression list, or a subclass that refuses to record. */
    MailProblems(final SesSuppression suppression) {
        this(suppression, DAO::getInstance);
    }

    /** Test seam: a store that fails, to prove a failure never stops mail. */
    MailProblems(final SesSuppression suppression, final Supplier<DAO> store) {
        this.suppression = suppression;
        this.store = store;
    }

    public static MailProblems getInstance() {
        return Shared.INSTANCE;
    }

    /** The one instance, built on first use (and held apart so the class's own constructors stay test seams). */
    private static final class Shared {
        private static final MailProblems INSTANCE = new MailProblems(SesSuppression.forMode());
    }

    /** The problem recorded for the address of {@code recipient} (a bare address or "Name &lt;addr&gt;"), if any. */
    public Optional<MailProblem> problemFor(final String recipient) {
        final String address = MailProblem.addressOf(recipient);
        if (address == null) {
            return Optional.empty();
        }
        try {
            return store.get().getMailProblem(address, Cached.YES);
        } catch (final RuntimeException ex) {
            log.warn("Could not look up mail problems for {}; sending as if there were none", address, ex);
            return Optional.empty();
        }
    }

    /** The problem recorded for this person's own address, if any; empty for a person with no address. */
    public Optional<MailProblem> problemFor(final Person person) {
        return (person == null) ? Optional.empty() : problemFor(person.getEmail());
    }

    /** Every recorded problem; empty when the store cannot be read (the lists that show them are advisory). */
    public List<MailProblem> all() {
        try {
            return store.get().getMailProblems(Cached.YES);
        } catch (final RuntimeException ex) {
            log.warn("Could not list mail problems", ex);
            return List.of();
        }
    }

    /**
     * Records what the mail service reported, as the system: nobody here asked for it. A failed write is logged and
     * answered false, so the webhook can ask the mail service to deliver the report again.
     */
    public boolean record(final MailProblem problem) {
        if (problem == null || problem.address() == null || problem.kind() == null) {
            return false;
        }
        try {
            final boolean saved = store.get().saveMailProblem(problem);
            Audit.builder(AuditAction.MAIL_PROBLEM, saved ? AuditOutcome.SUCCESS : AuditOutcome.FAILURE)
                    .actor(AuditActor.system())
                    .targetPerson(problem.address(), null)
                    .message("Mail problem recorded: " + problem.kind() + " (" + problem.detail() + ")")
                    .log();
            return saved;
        } catch (final IOException | RuntimeException ex) {
            log.warn("Could not record the mail problem for {}", problem.address(), ex);
            return false;
        }
    }

    /**
     * "Try again": takes the address off the mail service's own suppression list, which would otherwise keep
     * dropping mail to it however many times we forgot, and then forgets our record. The caller has already decided
     * that {@code who} may do this. Answers whether the address is now free to receive mail.
     *
     * <p>The two stores must not disagree: when the mail service cannot be reached, our record is KEPT, so the
     * flag and its button stay until a later press succeeds. Every outcome is audited, a partial one included.
     */
    public boolean tryAgain(final String recipient, final AuditActor who) {
        final String address = MailProblem.addressOf(recipient);
        if (address == null) {
            return false;
        }
        if (!suppression.remove(address)) {
            audit(who, address, false, "Try again failed: the mail service could not be reached; nothing changed");
            return false;
        }
        try {
            store.get().removeMailProblem(address);
        } catch (final RuntimeException ex) {
            log.warn("Could not forget the mail problem for {}", address, ex);
            audit(who, address, false,
                    "Try again: taken off the mail service's list, but our record could not be cleared");
            return false;
        }
        audit(who, address, true, "Mail problem cleared: try again");
        return true;
    }

    private static void audit(final AuditActor who, final String address, final boolean ok, final String message) {
        Audit.builder(AuditAction.MAIL_PROBLEM, ok ? AuditOutcome.SUCCESS : AuditOutcome.FAILURE)
                .actor(who)
                .targetPerson(address, null)
                .message(message)
                .log();
    }
}
