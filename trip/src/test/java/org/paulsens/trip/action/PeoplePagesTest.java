package org.paulsens.trip.action;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * {@link PeoplePages}: a person's record sends its reader back to a People list that reader may open. The search
 * over every organization is a site administrator's, so a People Admin goes to an organization's own People page,
 * and never to one the site does not serve. Every caller holds REAL grants.
 */
public class PeoplePagesTest {

    private static final SiteContext SHARED = SiteContext.shared("localhost");

    private Person peopleAdmin;
    private Person orgAdmin;
    private Person member;
    private Person stranger;
    private Organization first;
    private Organization second;

    @BeforeClass
    public void seed() {
        peopleAdmin = TenancyFixtures.savedPerson("pp-people-admin");
        orgAdmin = TenancyFixtures.savedPerson("pp-org-admin");
        member = TenancyFixtures.savedPerson("pp-member");
        stranger = TenancyFixtures.savedPerson("pp-stranger");
        first = TenancyFixtures.org("PP First", peopleAdmin);
        second = TenancyFixtures.orgWithAdmin(orgAdmin);
        TenancyFixtures.org("PP Elsewhere", stranger);
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().addMember(second.getId().getValue(), peopleAdmin.getId()));
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().addMember(second.getId().getValue(), member.getId()));
        TenancyFixtures.grantPeopleAdmin(second, peopleAdmin);
    }

    private static PeoplePages pagesFor(final Caller caller) {
        return new PeoplePages(() -> caller, () -> DAO.getInstance().getOrganizations(Cached.NO));
    }

    private static String orgList(final Organization org) {
        return "/admin/orgPeople.jsf?orgId=" + org.getId().getValue();
    }

    private static String withReason(final String url) {
        return url + (url.contains("?") ? "&" : "?") + "error="
                + URLEncoder.encode(Text.get("feedback.peoplePages.outOfReach"), StandardCharsets.UTF_8);
    }

    private static String id(final Person person) {
        return TenancyFixtures.reload(person).getId().getValue();
    }

    @Test
    public void aSiteAdministratorGoesToTheSearchOverEveryOrganization() {
        final PeoplePages pages = pagesFor(TestCallers.siteAdmin());
        Assert.assertEquals(onSite(SHARED, () -> pages.listUrl(id(member))), "/admin/people.jsf");
        Assert.assertEquals(onSite(TenancyFixtures.siteOf(first.getId().getValue()), () -> pages.listUrl(null)),
                "/admin/people.jsf", "from any host");
        Assert.assertEquals(onSite(SHARED, () -> pages.outOfReachUrl("no-such-person")),
                withReason("/admin/people.jsf"));
        Assert.assertEquals(onSite(SHARED, () -> pages.listOutcome(id(member))),
                "/admin/people.jsf?faces-redirect=true");
    }

    /** The organization named is the one the People Admin's reach for THAT person comes from. */
    @Test
    public void aPeopleAdminGoesToThePeoplePageOfTheOrganizationTheirReachIsIn() {
        final PeoplePages pages = pagesFor(TenancyFixtures.callerFor(peopleAdmin));
        Assert.assertEquals(onSite(SHARED, () -> pages.listUrl(id(member))), orgList(second));
        Assert.assertEquals(onSite(SHARED, () -> pages.listOutcome(id(member))),
                orgList(second) + "&faces-redirect=true");
        Assert.assertEquals(onSite(TenancyFixtures.siteOf(second.getId().getValue()), () -> pages.listUrl(id(member))),
                orgList(second), "on that organization's own site too");
    }

    /**
     * A person out of reach, or no person at all: the People page of an organization whose people this reader may
     * view, with the reason when they were turned away.
     */
    @Test
    public void aPersonOutOfReachSendsAPeopleAdminToTheirOwnOrganizationsPeoplePageSayingSo() {
        final PeoplePages pages = pagesFor(TenancyFixtures.callerFor(peopleAdmin));
        Assert.assertEquals(onSite(SHARED, () -> pages.outOfReachUrl(id(stranger))), withReason(orgList(second)));
        Assert.assertEquals(onSite(SHARED, () -> pages.listUrl(" ")), orgList(second));
        Assert.assertEquals(onSite(SHARED, () -> pages.listUrl("no-such-person")), orgList(second));
        Assert.assertTrue(Text.get("feedback.peoplePages.outOfReach").length() > 10, "the text exists");
    }

    /** An organization's admin views its people with no grant, so its People page is theirs to go back to. */
    @Test
    public void anOrganizationsAdminGoesToItsPeoplePage() {
        final PeoplePages pages = pagesFor(TenancyFixtures.callerFor(orgAdmin));
        Assert.assertEquals(onSite(SHARED, () -> pages.listUrl(id(stranger))), orgList(second));
    }

    /** An organization's own site serves one tenant: another organization's People page is never named there. */
    @Test
    public void onAnotherOrganizationsSiteNoPeoplePageIsNamed() {
        final PeoplePages pages = pagesFor(TenancyFixtures.callerFor(peopleAdmin));
        final SiteContext firstsSite = TenancyFixtures.siteOf(first.getId().getValue());
        final String refused = onSite(firstsSite, () -> pages.listUrl(id(member)));
        Assert.assertTrue(refused.startsWith("/?error="), refused);
        Assert.assertFalse(refused.contains("orgPeople"), refused);
    }

    /**
     * After a removal made on such a site the page goes home, as a view a navigation outcome can name and with no
     * error to show: "/?error=..." is no view, so nothing navigated and the removed person's record stayed up.
     */
    @Test
    public void aRemovalOnAnotherOrganizationsSiteGoesHomeWithNoError() {
        final PeoplePages pages = pagesFor(TenancyFixtures.callerFor(peopleAdmin));
        final SiteContext firstsSite = TenancyFixtures.siteOf(first.getId().getValue());
        final String outcome = onSite(firstsSite, () -> pages.listOutcome(id(member)));
        Assert.assertEquals(outcome, "/index.jsf?faces-redirect=true");
        Assert.assertTrue(onSite(firstsSite, () -> pages.listUrl(id(member))).startsWith("/?error="),
                "the list's own address still refuses there, saying why");
    }

    /**
     * The door and the reach of Manage People, for a person in two organizations when the reader is People Admin of
     * one: both answer yes, so the page opens and never asks this class where to send them. (A browser test
     * landed on the home page here once, 2026-12: another test's grant had replaced the People Admin's own.)
     */
    @Test
    public void aPeopleAdminOfOneOfAPersonsTwoOrganizationsStillOpensManagePeople() {
        final Person inTwo = TenancyFixtures.savedPerson("pp-in-two");
        final Organization other = TenancyFixtures.orgWithAdmin(inTwo);
        TenancyFixtures.addMember(second, inTwo);
        final OrgCommands orgs = TenancyFixtures.orgsFor(peopleAdmin);
        Assert.assertEquals(TenancyFixtures.reload(inTwo).getOrgIds().size(), 2, "premise: two organizations");
        Assert.assertFalse(TenancyFixtures.callerFor(peopleAdmin)
                .has(PrivilegeCommands.PEOPLE_ADMIN, other.getId().getValue()), "premise: no reach in the other");
        Assert.assertTrue(orgs.holdsAnywhere(PrivilegeCommands.PEOPLE_ADMIN), "the page's door");
        Assert.assertTrue(orgs.canAdminPerson(inTwo.getId()), "the page's reach check for its subject");
        Assert.assertFalse(TenancyFixtures.orgsFor(member).holdsAnywhere(PrivilegeCommands.PEOPLE_ADMIN),
                "and somebody whose grant is gone is turned away at the door");
    }

    @Test
    public void whoeverMayViewNobodysPeopleIsTurnedAway() {
        for (final Caller caller : new Caller[] {TenancyFixtures.callerFor(stranger), Caller.bound()}) {
            final PeoplePages pages = pagesFor(caller);
            Assert.assertTrue(onSite(SHARED, () -> pages.outOfReachUrl(id(member))).startsWith("/?error="));
            Assert.assertNull(pages.peopleOrgFor(caller, SHARED, TenancyFixtures.reload(member)));
        }
        Assert.assertNull(pagesFor(null).peopleOrgFor(null, SHARED, null));
    }

    /**
     * The removal page reads where to go BEFORE it removes: a removed person has no organizations left to say
     * which People page that is.
     */
    @Test
    public void aRemovalGoesBackToThePeoplePageTheReaderMayOpen() {
        final Person doomed = TenancyFixtures.savedPerson("pp-doomed");
        Assert.assertTrue(TenancyFixtures.asSiteAdmin().addMember(second.getId().getValue(), doomed.getId()));
        final PersonRemovalCommands removal = Mockito.mock(PersonRemovalCommands.class);
        Mockito.when(removal.remove(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(new PersonRemovalCommands.Outcome(true, "Removed."));
        final PeoplePages pages = Mockito.spy(pagesFor(TenancyFixtures.callerFor(peopleAdmin)));
        final PersonRemovalPage page = new PersonRemovalPage(() -> removal,
                () -> Map.of("removeId", doomed.getId().getValue(), "removeChallenge", "x"));
        page.setPeoplePages(pages);
        Assert.assertEquals(onSite(SHARED, page::remove), orgList(second) + "&faces-redirect=true");
        final org.mockito.InOrder order = Mockito.inOrder(pages, removal);
        order.verify(pages).listOutcome(doomed.getId().getValue());
        order.verify(removal).remove(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }
}
