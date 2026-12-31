package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.site.SiteContext;

/**
 * Where a person's record sends its reader back to: the People LIST this reader may open. The people search over
 * every organization ({@code admin/people}) is a site administrator's alone ({@link SiteWidePages}), so for
 * anybody else the list is an organization's own People page ({@code admin/orgPeople}): the one of an organization
 * in which they have people reach for that person, else the one of the organization whose site this is, else (on a
 * host that is no organization's) the first organization whose people they may view. Somebody with none of those
 * gets the refusal a page gives a signed-in reader it turns away ({@code TripUtilCommands.notAllowedUrl}).
 *
 * <p>Only an organization this site admits is ever named: an organization's own site serves one tenant.
 *
 * <p>Here rather than on {@code OrgCommands}, which sits at the checkstyle line cap.
 */
@Named("peoplePages")
@ApplicationScoped
public class PeoplePages {

    static final String SITE_WIDE_LIST = "/admin/people.jsf";
    static final String ORG_LIST = "/admin/orgPeople.jsf?orgId=";
    /** Home as a navigation outcome: an outcome names a VIEW, and "/" with a query string is none. */
    static final String HOME_OUTCOME = "/index.jsf?faces-redirect=true";

    private final Supplier<Caller> callerSource;
    private final Supplier<List<Organization>> organizations;

    public PeoplePages() {
        this(Caller::bound, PeoplePages::storedOrganizations);
    }

    /** Test seam: who asks, and every organization. */
    PeoplePages(final Supplier<Caller> callerSource, final Supplier<List<Organization>> organizations) {
        this.callerSource = callerSource;
        this.organizations = organizations;
    }

    /** The People list for the reader of {@code personId}'s record (blank for no person), with no message. */
    public String listUrl(final String personId) {
        return listUrl(personId, null);
    }

    /**
     * {@link #listUrl(String)} for a reader turned away from {@code personId}'s record because that person is
     * out of their reach: the list, saying so.
     */
    public String outOfReachUrl(final String personId) {
        return listUrl(personId, Text.get("feedback.peoplePages.outOfReach"));
    }

    /**
     * {@link #listUrl(String)} as a navigation outcome: where a command goes once the person it acted on is gone.
     * Asked BEFORE the command runs, while the person's organizations can still be read. A reader with no People
     * list to open here (they removed the person from another organization's site) goes home, and with no error:
     * the command they ran succeeded, and the refusal {@link #listUrl(String)} answers is no view to navigate to,
     * so the page stayed on the record of a person who was gone.
     */
    public String listOutcome(final String personId) {
        final String list = openList(personId);
        return list == null ? HOME_OUTCOME : list + (list.contains("?") ? "&" : "?") + "faces-redirect=true";
    }

    private String listUrl(final String personId, final String reason) {
        final String list = openList(personId);
        return list == null ? new TripUtilCommands().notAllowedUrl(PrivilegeCommands.PEOPLE_ADMIN)
                : withError(list, reason);
    }

    /** The People list this reader may open for {@code personId}'s record, or null when they may open none here. */
    private String openList(final String personId) {
        final Caller caller = callerSource.get();
        if (SiteWidePages.admits(caller)) {
            return SITE_WIDE_LIST;
        }
        final String orgId = peopleOrgFor(caller, SiteContext.current(), subject(personId));
        return orgId == null ? null : ORG_LIST + orgId;
    }

    /**
     * The organization whose People page {@code caller} is sent to, or null when they may open none here: one
     * of {@code subject}'s in which they hold People Admin, else the site's own, else the first they may view.
     */
    String peopleOrgFor(final Caller caller, final SiteContext site, final Person subject) {
        if (caller == null || !caller.isAuthenticated()) {
            return null;
        }
        final Optional<String> reach = (subject == null ? List.<Organization.Id>of() : subject.getOrgIds()).stream()
                .map(Organization.Id::getValue)
                .filter(orgId -> site.admits(orgId) && caller.has(PrivilegeCommands.PEOPLE_ADMIN, orgId))
                .findFirst();
        return reach.orElseGet(() -> organizations.get().stream()
                .filter(org -> site.admits(org.getId().getValue()) && mayViewPeople(caller, org))
                .map(org -> org.getId().getValue())
                .findFirst().orElse(null));
    }

    /** The org People page's own door ({@code OrgCommands.canViewOrgPeople}) for a caller who is no site admin. */
    private static boolean mayViewPeople(final Caller caller, final Organization org) {
        return org.isAdmin(caller.personId()) || caller.has(PrivilegeCommands.PEOPLE_ADMIN, org.getId().getValue());
    }

    private static Person subject(final String personId) {
        if (personId == null || personId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getPerson(Person.Id.from(personId), Cached.YES).orElse(null);
    }

    private static String withError(final String url, final String reason) {
        return reason == null ? url
                : url + (url.contains("?") ? "&" : "?") + "error=" + URLEncoder.encode(reason, StandardCharsets.UTF_8);
    }

    private static List<Organization> storedOrganizations() {
        return DAO.getInstance().getOrganizations(Cached.YES);
    }
}
