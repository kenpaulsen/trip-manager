package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.mail.MailProblems;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.PersonNames;

/**
 * Delivery problems on the pages ({@code docs/mail-problems.md}): whether a person's address is working, an
 * organization's list of its members whose address is not, and "Try again".
 *
 * <p>A problem is a fact about an ADDRESS, so it is only ever shown on a person the viewer may already see: the
 * person themself, or the members of an organization whose people the viewer may browse. It is never listed on
 * its own.
 */
@Named("mailProblems")
@ApplicationScoped
public class MailProblemCommands {

    /** One member whose address is not working, as the organization's list shows it. Built per request. */
    public record Row(String personId, String name, String address, String kind, Instant at) {
    }

    private final Supplier<Caller> callerSource;

    public MailProblemCommands() {
        this(Caller::current);
    }

    /** Test seam: who is asking. */
    MailProblemCommands(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
    }

    private static MailProblems problems() {
        return MailProblems.getInstance();
    }

    private OrgCommands orgs() {
        return new OrgCommands(callerSource);
    }

    /** The problem recorded for this person's own address, or null when it is working (or they have none). */
    public MailProblem problemOf(final Person person) {
        return problems().problemFor(person).orElse(null);
    }

    /**
     * The members of {@code orgId} whose address is not working, newest report first; empty for anyone but its
     * Email Admins and People Admins ({@link #mayList}).
     *
     * <p>Walks the recorded problems, not the organization's members: a problem is removed by "Try again" and the
     * table holds a handful of rows, while an organization can have thousands of members. Both reads are cache
     * reads (the problems' one hash, then the email index).
     */
    public List<Row> forOrg(final String orgId) {
        if (!mayList(orgId)) {
            return List.of();
        }
        final Organization.Id org = Organization.Id.from(orgId);
        final List<Row> rows = new ArrayList<>();
        for (final MailProblem problem : problems().all()) {
            final Person person = DAO.getInstance().getPersonByEmail(problem.address(), Cached.YES);
            if (person != null && person.getOrgIds().contains(org)) {
                rows.add(new Row(person.getId().getValue(), PersonNames.display(person),
                        problem.address(), problem.kind().name(), problem.at()));
            }
        }
        rows.sort(Comparator.comparing(Row::at, Comparator.nullsLast(Comparator.reverseOrder())));
        return rows;
    }

    /**
     * The day a problem was reported, in the site's zone (the one its messages are timed in,
     * {@link ReminderClock#zone}): what "We stopped sending on" shows. Null for null.
     */
    public LocalDate reportedOn(final Instant at) {
        return at == null ? null : LocalDate.ofInstant(at, ReminderClock.zone(new ConfigCommands()));
    }

    /**
     * Whether the signed-in person may press "Try again" for this person.
     *
     * <ul>
     *   <li>The person themself, always.</li>
     *   <li>A spam complaint: only the person, and a site admin acting on their request (the one way back in for
     *       a person whose sign-in code the mail service now drops). They told their mail service they do not
     *       want our mail, and a second complaint counts against the one sending account every organization
     *       depends on; an organization's staff can call them and ask them to press it.</li>
     *   <li>A bounce: also whoever administers them ({@link OrgCommands#canAdminPerson}) and an Email Admin of an
     *       organization they belong to, who sees them on that organization's list. Trying again only lets mail be
     *       attempted; it changes nothing about the person.</li>
     * </ul>
     */
    public boolean mayTryAgain(final String personId) {
        if (personId == null || personId.isBlank()) {
            return false;
        }
        final Person.Id id = Person.Id.from(personId);
        final Caller caller = callerSource.get();
        if (id.equals(caller.personId()) || caller.isSiteAdmin()) {
            return true;
        }
        final Person subject = DAO.getInstance().getPerson(id, Cached.YES).orElse(null);
        if (subject == null || problems().problemFor(subject)
                .filter(problem -> problem.kind() == MailProblem.Kind.COMPLAINT).isPresent()) {
            return false;
        }
        return orgs().canAdminPerson(id) || subject.getOrgIds().stream()
                .anyMatch(org -> caller.has(PrivilegeCommands.EMAIL_ADMIN, org.getValue()));
    }

    /**
     * Whether the caller sees {@code orgId}'s delivery problems: its Email Admins, whose mail it is, and its
     * People Admins, whose records the addresses are on. Being the organization's admin is not enough.
     */
    public boolean mayList(final String orgId) {
        final Caller caller = callerSource.get();
        return orgId != null && !orgId.isBlank() && (caller.has(PrivilegeCommands.EMAIL_ADMIN, orgId)
                || caller.has(PrivilegeCommands.PEOPLE_ADMIN, orgId));
    }

    /**
     * Whether the Email tab of Organization Settings draws the list: for the organization's Email Admins. A People
     * Admin is shown it on the People page, beside the records, and not a second time here.
     */
    public boolean mayListWithMail(final String orgId) {
        return orgId != null && !orgId.isBlank() && callerSource.get().has(PrivilegeCommands.EMAIL_ADMIN, orgId);
    }

    /**
     * "Try again" for this person's address: forget the problem and take the address off the mail service's own
     * list, so the next email is sent. Growls the outcome; true when the address may now receive mail.
     */
    public boolean tryAgain(final String personId) {
        if (!mayTryAgain(personId)) {
            return PageFeedback.refuse(Text.get("feedback.mailProblems.notAllowed"));
        }
        final Person person = DAO.getInstance().getPerson(Person.Id.from(personId), Cached.NO).orElse(null);
        if (person == null || problems().problemFor(person).isEmpty()) {
            PageFeedback.info(Text.get("feedback.mailProblems.nothingToTry"));
            return true;
        }
        if (problems().tryAgain(person.getEmail(), callerSource.get().auditActor())) {
            PageFeedback.info(Text.get("feedback.mailProblems.tryingAgain"));
            return true;
        }
        PageFeedback.warn(Text.get("feedback.mailProblems.tryAgainFailed"));
        return false;
    }
}
