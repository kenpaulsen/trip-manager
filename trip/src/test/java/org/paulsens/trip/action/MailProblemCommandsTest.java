package org.paulsens.trip.action;

import java.time.Instant;
import java.util.List;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.mail.MailProblems;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.TestPeople;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/** Delivery problems on the pages: who sees them, and who may try again ({@code docs/mail-problems.md}). */
public class MailProblemCommandsTest {

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    private static Person withProblem(final String tag, final MailProblem.Kind kind, final Instant at)
            throws Exception {
        final Person person = TestPeople.savedPerson(tag);
        Assert.assertTrue(DAO.getInstance().saveMailProblem(new MailProblem(person.getEmail(), kind, at, null, null)));
        TestPeople.awaitEmailIndex(person.getEmail());
        return person;
    }

    @Test
    public void anOrganizationListsItsOwnMembersOnlyAndOnlyToItsPeopleBrowsers() throws Exception {
        final Person admin = TenancyFixtures.savedPerson("mpadmin");
        final Organization org = TenancyFixtures.orgWithAdmin(admin);
        final Person older = withProblem("mpolder", MailProblem.Kind.BOUNCE, Instant.parse("2026-12-01T00:00:00Z"));
        final Person newer = withProblem("mpnewer", MailProblem.Kind.COMPLAINT,
                Instant.parse("2026-12-10T00:00:00Z"));
        final Person outsider = withProblem("mpoutside", MailProblem.Kind.BOUNCE, Instant.now());
        final Person fine = TestPeople.savedPerson("mpfine");
        TenancyFixtures.addMember(org, older);
        TenancyFixtures.addMember(org, newer);
        TenancyFixtures.addMember(org, fine);
        final String orgId = org.getId().getValue();

        final List<MailProblemCommands.Row> rows =
                new MailProblemCommands(() -> TenancyFixtures.callerFor(admin)).forOrg(orgId);
        Assert.assertEquals(rows.stream().map(MailProblemCommands.Row::personId).toList(),
                List.of(newer.getId().getValue(), older.getId().getValue()), "members only, newest first");
        Assert.assertEquals(rows.getFirst().kind(), "COMPLAINT");
        Assert.assertEquals(rows.getFirst().address(), newer.getEmail().toLowerCase(java.util.Locale.ROOT));

        Assert.assertTrue(new MailProblemCommands(() -> TenancyFixtures.callerFor(outsider)).forOrg(orgId).isEmpty(),
                "a stranger to the organization sees no one");
        Assert.assertTrue(new MailProblemCommands(() -> TenancyFixtures.callerFor(admin)).forOrg(" ").isEmpty());
        Assert.assertTrue(new MailProblemCommands(() -> TenancyFixtures.callerFor(admin)).forOrg(null).isEmpty());
    }

    @Test
    public void tryAgainIsForThePersonAndWhoeverAdministersThem() throws Exception {
        final Person admin = TenancyFixtures.savedPerson("mptadmin");
        final Organization org = TenancyFixtures.orgWithAdmin(admin);
        TenancyFixtures.grantPeopleAdmin(org, admin);
        final Person member = withProblem("mptmember", MailProblem.Kind.BOUNCE, Instant.now());
        TenancyFixtures.addMember(org, member);
        final Person stranger = TestPeople.savedPerson("mptstranger");
        final String id = member.getId().getValue();

        final MailProblemCommands asStranger = new MailProblemCommands(() -> TenancyFixtures.callerFor(stranger));
        Assert.assertFalse(asStranger.mayTryAgain(id));
        Assert.assertFalse(asStranger.tryAgain(id), "refused");
        Assert.assertTrue(DAO.getInstance().getMailProblem(member.getEmail(), Cached.NO).isPresent(), "untouched");
        Assert.assertFalse(asStranger.mayTryAgain(null));
        Assert.assertFalse(asStranger.mayTryAgain(""));

        final MailProblemCommands asSelf = new MailProblemCommands(() -> TenancyFixtures.callerFor(member));
        Assert.assertTrue(asSelf.mayTryAgain(id));
        Assert.assertNotNull(asSelf.problemOf(member));

        final MailProblemCommands asAdmin = new MailProblemCommands(() -> TenancyFixtures.callerFor(admin));
        Assert.assertTrue(asAdmin.mayTryAgain(id));
        Assert.assertTrue(asAdmin.tryAgain(id));
        Assert.assertTrue(DAO.getInstance().getMailProblem(member.getEmail(), Cached.NO).isEmpty(), "forgotten");
        Assert.assertNull(asSelf.problemOf(member));
        Assert.assertTrue(asSelf.tryAgain(id), "nothing left to try is not a failure");
        Assert.assertNull(asSelf.problemOf(null));
    }

    /** An organization's own admin, holding no people-admin privilege, may try again for a member it lists. */
    @Test
    public void anOrganizationsAdminMayTryAgainForItsMembers() throws Exception {
        final Person admin = TenancyFixtures.savedPerson("mpoadmin");
        final Organization org = TenancyFixtures.orgWithAdmin(admin);
        final Person member = withProblem("mpomember", MailProblem.Kind.BOUNCE, Instant.now());
        TenancyFixtures.addMember(org, member);
        final Person elsewhere = withProblem("mpoelsewhere", MailProblem.Kind.BOUNCE, Instant.now());
        final MailProblemCommands asAdmin = new MailProblemCommands(() -> TenancyFixtures.callerFor(admin));
        Assert.assertEquals(asAdmin.forOrg(org.getId().getValue()).size(), 1);
        Assert.assertTrue(asAdmin.mayTryAgain(member.getId().getValue()));
        Assert.assertFalse(asAdmin.mayTryAgain(elsewhere.getId().getValue()), "not one of the organization's");
        Assert.assertFalse(asAdmin.mayTryAgain("no-such-person"));
    }

    /** A spam complaint is the person's to undo (or a site admin's on their behalf), never their organization's. */
    @Test
    public void onlyThePersonMayUndoASpamComplaint() throws Exception {
        final Person admin = TenancyFixtures.savedPerson("mpcadmin");
        final Organization org = TenancyFixtures.orgWithAdmin(admin);
        TenancyFixtures.grantPeopleAdmin(org, admin);
        final Person member = withProblem("mpcmember", MailProblem.Kind.COMPLAINT, Instant.now());
        TenancyFixtures.addMember(org, member);
        final String id = member.getId().getValue();
        try {
            Assert.assertFalse(new MailProblemCommands(() -> TenancyFixtures.callerFor(admin)).mayTryAgain(id));
            Assert.assertTrue(new MailProblemCommands(TenancyFixtures::siteAdminCaller).mayTryAgain(id));
            Assert.assertTrue(new MailProblemCommands(() -> TenancyFixtures.callerFor(member)).mayTryAgain(id));
        } finally {
            MailProblems.getInstance().tryAgain(member.getEmail(), AuditActor.system());
        }
    }

    @Test
    public void aReportIsDatedInTheSitesZone() {
        final MailProblemCommands commands = new MailProblemCommands();
        Assert.assertEquals(commands.reportedOn(Instant.parse("2026-12-12T05:00:00Z")),
                java.time.LocalDate.of(2026, 12, 11), "9 pm the evening before in Los Angeles");
        Assert.assertNull(commands.reportedOn(null));
    }
}
