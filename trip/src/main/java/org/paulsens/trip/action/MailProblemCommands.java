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
     * The members of {@code orgId} whose address is not working, newest report first; empty for a viewer who may
     * not browse that organization's people.
     */
    public List<Row> forOrg(final String orgId) {
        if (orgId == null || orgId.isBlank() || !orgs().canViewOrgPeople(orgId)) {
            return List.of();
        }
        final Organization.Id org = Organization.Id.from(orgId);
        final List<Row> rows = new ArrayList<>();
        for (final MailProblem problem : problems().all()) {
            final Person person = DAO.getInstance().getPersonByEmail(problem.address(), Cached.YES);
            if (person != null && person.getOrgIds().contains(org)) {
                rows.add(new Row(person.getId().getValue(), person.getPreferredName() + " " + person.getLast(),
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
     * Whether the signed-in person may press "Try again" for this person: themself, whoever administers them
     * ({@link OrgCommands#canAdminPerson}), or an administrator of an organization they belong to, who sees them on
     * that organization's list. Trying again only lets mail be attempted; it changes nothing about the person.
     */
    public boolean mayTryAgain(final String personId) {
        if (personId == null || personId.isBlank()) {
            return false;
        }
        final Person.Id id = Person.Id.from(personId);
        if (id.equals(callerSource.get().personId())) {
            return true;
        }
        final OrgCommands orgs = orgs();
        if (orgs.canAdminPerson(id)) {
            return true;
        }
        final Person subject = DAO.getInstance().getPerson(id, Cached.YES).orElse(null);
        return subject != null && subject.getOrgIds().stream().anyMatch(org -> orgs.canManageOrg(org.getValue()));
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
