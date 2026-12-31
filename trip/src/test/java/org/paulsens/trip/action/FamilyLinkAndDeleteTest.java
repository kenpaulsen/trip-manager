package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDate;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Two family rules that guard somebody ELSE's account: an admin link needs reach over every member of the
 * family it grows (a new manager gets all of them), and a manager's delete is only for a member who was created
 * by mistake -- never a co-manager, never someone who signs in for themselves.
 */
public class FamilyLinkAndDeleteTest {

    private static FamilyCommands familyAs(final Caller caller) {
        return new FamilyCommands(new ConfigCommands(), new AuditCommands(), () -> caller);
    }

    private static FamilyCommands familyFor(final Person person) {
        return familyAs(TenancyFixtures.callerFor(person));
    }

    /** The child is in another organization only, so that org's people are not this people admin's to manage. */
    @Test
    public void anAdminLinkNeedsAuthorityOverEveryMemberOfTheAnchorsFamily() {
        final Person parent = TenancyFixtures.savedPerson("Parent");
        final Person child = TenancyFixtures.savedPerson("Child");
        final Person deputy = TenancyFixtures.savedPerson("Deputy");
        final Organization orgA = TenancyFixtures.org("LinkA", parent, deputy);
        TenancyFixtures.org("LinkB", child);
        TenancyFixtures.grantPeopleAdmin(orgA, deputy);
        assertTrue(familyAs(TenancyFixtures.siteAdminCaller()).adminLink(parent.getId(), child.getId(), false));

        final FamilyCommands asDeputy = familyFor(deputy);
        assertFalse(asDeputy.adminLink(parent.getId(), deputy.getId(), true),
                "both ends are in the deputy's org, but the family holds someone who is not");
        assertFalse(TenancyFixtures.reload(deputy).getManagedUsers().contains(child.getId()),
                "the refused link must not have made the deputy the child's manager");
        assertNull(TenancyFixtures.reload(deputy).getFamilyId(), "...nor a member of the family");

        // Membership the organization can impose (an address added by its admin, a registration for one of its
        // trips) gives reach over the PROFILE. A manager decides who signs in as a member, so it is not enough.
        TenancyFixtures.addMember(orgA, child);
        assertFalse(asDeputy.adminLink(parent.getId(), deputy.getId(), true),
                "the child still belongs to an organization the deputy is not the people admin of");
        assertFalse(TenancyFixtures.reload(deputy).getManagedUsers().contains(child.getId()));
        assertNull(TenancyFixtures.reload(deputy).getFamilyId());
    }

    /**
     * The ordinary case stays the organization's own: a household that is wholly its people, linked by an admin
     * who is also its People Admin. People Admin alone is not enough, since its holder can add any account.
     */
    @Test
    public void anAdminWhoIsPeopleAdminLinksAFamilyThatIsWhollyTheirOrganizations() {
        final Person parent = TenancyFixtures.savedPerson("Parent");
        final Person child = TenancyFixtures.savedPerson("Child");
        final Person spouse = TenancyFixtures.savedPerson("Spouse");
        final Person deputy = TenancyFixtures.savedPerson("Deputy");
        final Organization orgA = TenancyFixtures.org("LinkOwn", parent, child, spouse, deputy);
        TenancyFixtures.grantPeopleAdmin(orgA, deputy);

        assertFalse(familyFor(deputy).adminLink(parent.getId(), child.getId(), false), "People Admin alone");
        TenancyFixtures.makeOrgAdmin(orgA, deputy);
        final FamilyCommands asDeputy = familyFor(deputy);
        assertTrue(asDeputy.adminLink(parent.getId(), child.getId(), false));
        assertTrue(asDeputy.adminLink(parent.getId(), spouse.getId(), true));
        assertTrue(TenancyFixtures.reload(spouse).getManagedUsers().contains(child.getId()));
    }

    /**
     * The other direction of the same takeover: the newcomer is not made a manager, they are put UNDER one. A
     * people admin anchoring their own family must not be able to pull in somebody another organization shares.
     */
    @Test
    public void anAdminLinkCannotPutAnotherOrganizationsPersonUnderAManager() {
        final Person deputy = TenancyFixtures.savedPerson("Deputy");
        final Person shared = TenancyFixtures.savedPerson("Shared");
        final Organization orgA = TenancyFixtures.org("LinkPullA", deputy, shared);
        TenancyFixtures.org("LinkPullB", shared);
        TenancyFixtures.grantPeopleAdmin(orgA, deputy);

        assertFalse(familyFor(deputy).adminLink(deputy.getId(), shared.getId(), false),
                "a family's managers act for its members, so this would hand the deputy the shared person");
        assertFalse(TenancyFixtures.reload(deputy).getManagedUsers().contains(shared.getId()));
        assertNull(TenancyFixtures.reload(shared).getFamilyId());
    }

    /**
     * The household is asked member by member, after both ends pass: an admin who is the People Admin of the
     * organization both ends belong to is still refused while the family holds a member of a second organization.
     */
    @Test
    public void anAdminAndPeopleAdminIsRefusedWhileTheFamilyHoldsAMemberOfAnotherOrganization() {
        final Person parent = TenancyFixtures.savedPerson("Parent");
        final Person child = TenancyFixtures.savedPerson("Child");
        final Person spouse = TenancyFixtures.savedPerson("Spouse");
        final Person deputy = TenancyFixtures.savedPerson("Deputy");
        final Organization orgA = TenancyFixtures.org("LinkHouseA", parent, child, spouse, deputy);
        TenancyFixtures.org("LinkHouseB", child);
        TenancyFixtures.makeOrgAdmin(orgA, deputy);
        TenancyFixtures.grantPeopleAdmin(orgA, deputy);
        assertTrue(familyAs(TenancyFixtures.siteAdminCaller()).adminLink(parent.getId(), child.getId(), false));
        final OrgCommands asDeputy = TenancyFixtures.orgsFor(deputy);
        assertTrue(asDeputy.canChangeSignInOf(parent.getId()) && asDeputy.canChangeSignInOf(spouse.getId()),
                "test setup: both ends of the link are the deputy's");

        assertFalse(familyFor(deputy).adminLink(parent.getId(), spouse.getId(), true),
                "a new manager gets every member, and one of them belongs to another organization too");
        assertNull(TenancyFixtures.reload(spouse).getFamilyId());
        assertFalse(TenancyFixtures.reload(spouse).getManagedUsers().contains(child.getId()));
    }

    /** What a link refuses whoever asks: a second family, a manager who cannot be mailed, a family at its limit. */
    @Test
    public void aLinkRefusesASecondFamilyAManagerWithoutAnAddressAndAFullFamily() throws IOException {
        final FamilyCommands asAdmin = familyAs(TenancyFixtures.siteAdminCaller());
        final Person parent = TenancyFixtures.savedPerson("Parent");
        final Person child = TenancyFixtures.savedPerson("Child");
        final Person other = TenancyFixtures.savedPerson("Other");
        final Person theirs = TenancyFixtures.savedPerson("Theirs");
        assertTrue(asAdmin.adminLink(parent.getId(), child.getId(), false));
        assertTrue(asAdmin.adminLink(other.getId(), theirs.getId(), false));
        assertFalse(asAdmin.adminLink(parent.getId(), theirs.getId(), false), "one person, one family");
        assertTrue(asAdmin.adminLink(parent.getId(), child.getId(), false), "already in this family: nothing to do");

        final Person noAddress = TenancyFixtures.saved(Person.builder().first("Nomail")
                .last("T" + TenancyFixtures.unique()).build());
        assertFalse(asAdmin.adminLink(parent.getId(), noAddress.getId(), true), "a manager signs in themselves");
        assertNull(TenancyFixtures.reload(noAddress).getFamilyId());

        final Family full = DAO.getInstance().getFamily(TenancyFixtures.reload(parent).getFamilyId(), Cached.NO)
                .orElseThrow();
        while (full.getSize() < asAdmin.getMaxMembers()) {
            full.getMemberIds().add(TenancyFixtures.savedPerson("Filler").getId());
        }
        assertTrue(DAO.getInstance().saveFamily(full));
        assertFalse(asAdmin.adminLink(parent.getId(), noAddress.getId(), false), "the family is at its limit");
        assertNull(TenancyFixtures.reload(noAddress).getFamilyId());
    }

    /**
     * Unlinking and resyncing take profile reach over the member (People Admin of an organization of theirs), and
     * an unlink never leaves two or more members with no manager.
     */
    @Test
    public void unlinkAndResyncTakePeopleAdminAndAFamilyKeepsAManager() {
        final Person parent = TenancyFixtures.savedPerson("Parent");
        final Person child = TenancyFixtures.savedPerson("Child");
        final Person teen = TenancyFixtures.savedPerson("Teen");
        final Person clerk = TenancyFixtures.savedPerson("Clerk");
        final Person bystander = TenancyFixtures.savedPerson("Bystander");
        final Organization orgA = TenancyFixtures.org("UnlinkA", parent, child, teen, clerk, bystander);
        TenancyFixtures.grantPeopleAdmin(orgA, clerk);
        final FamilyCommands asAdmin = familyAs(TenancyFixtures.siteAdminCaller());
        assertTrue(asAdmin.adminLink(parent.getId(), child.getId(), false));
        assertTrue(asAdmin.adminLink(parent.getId(), teen.getId(), false));
        final String familyId = TenancyFixtures.reload(parent).getFamilyId().getValue();

        assertFalse(familyFor(bystander).adminUnlink(child.getId()), "a member of the organization holds no reach");
        assertFalse(familyFor(bystander).resyncFamily(familyId), "nor repairs a family");
        assertNotNull(TenancyFixtures.reload(child).getFamilyId(), "the refused unlink changed nothing");

        final FamilyCommands asClerk = familyFor(clerk);
        assertNotNull(asClerk.unlinkBlockReason(parent.getId()), "two members would be left with no manager");
        assertFalse(asClerk.adminUnlink(parent.getId()));
        assertTrue(asClerk.resyncFamily(familyId), "People Admin of every member's organization repairs it");
        assertTrue(asClerk.adminUnlink(child.getId()), "and unlinks a plain member");
        assertNull(TenancyFixtures.reload(child).getFamilyId());
    }

    /** The family page's writes are its managers': a signed-in stranger deletes nobody and adds to no family. */
    @Test
    public void someoneOutsideTheFamilyNeitherDeletesAMemberNorAddsOne() {
        final Person owner = TenancyFixtures.savedPerson("Owner");
        final Person kid = familyFor(owner).createFamilyMember("Kit", "Kid", LocalDate.of(2015, 1, 1),
                Person.Sex.Male, null, false);
        assertNotNull(kid);
        final FamilyCommands asStranger = familyFor(TenancyFixtures.savedPerson("Stranger"));
        final FamilyCommands.FamilyResult refused = asStranger.deleteFamilyMemberOutcome(kid.getId());
        assertEquals(refused.code(), FamilyCommands.FamilyResult.NOT_MANAGER);
        assertNotNull(TenancyFixtures.reload(kid).getFamilyId(), "the member is still in the family");

        assertFalse(asStranger.addFamilyMemberForOutcome(owner.getId().getValue(), "New", "Member",
                LocalDate.of(2015, 1, 1), Person.Sex.Male, null, false).isOk(), "not their family to grow");
        assertFalse(familyFor(owner).addFamilyMemberForOutcome(Person.Id.newInstance().getValue(), "New",
                "Member", LocalDate.of(2015, 1, 1), Person.Sex.Male, null, false).isOk(), "nobody has that id");
        final FamilyCommands signedOut = familyAs(new Caller(null, false, null, new PrivilegeCommands()));
        assertEquals(signedOut.addFamilyMemberForOutcome(owner.getId().getValue(), "New", "Member",
                LocalDate.of(2015, 1, 1), Person.Sex.Male, null, false).code(),
                FamilyCommands.FamilyResult.NOT_SIGNED_IN);
    }

    /** The audit's case: a co-manager with an account of their own is not the other manager's to delete. */
    @Test
    public void aManagerCannotDeleteACoManagerWhoSignsIn() {
        final Person owner = TenancyFixtures.savedPerson("Owner");
        final FamilyCommands asOwner = familyFor(owner);
        final Person spouse = asOwner.createFamilyMember("Pat", "Spouse", LocalDate.of(1980, 1, 1),
                Person.Sex.Female, "spouse." + TenancyFixtures.unique() + "@example.com", true);
        assertNotNull(spouse);
        TenancyFixtures.giveLogin(spouse, "user");

        assertNotNull(asOwner.deleteBlockReason(spouse.getId()), "the page hides Delete on this answer");
        final FamilyCommands.FamilyResult result = asOwner.deleteFamilyMemberOutcome(spouse.getId());
        assertFalse(result.isOk(), "a co-manager with an account is not somebody a manager created by mistake");
        assertEquals(result.code(), FamilyCommands.FamilyResult.HAS_OWN_ACCOUNT);
        assertTrue(TenancyFixtures.reload(spouse).getFamilyId() != null, "the co-manager is untouched");
    }

    /** The login is the test, not the manager flag: a co-manager added by mistake has no account to lose. */
    @Test
    public void aCoManagerWhoNeverSignedInCanStillBeTakenBack() {
        final Person owner = TenancyFixtures.savedPerson("Owner");
        final FamilyCommands asOwner = familyFor(owner);
        final Person typo = asOwner.createFamilyMember("Pat", "Typo", LocalDate.of(1980, 1, 1),
                Person.Sex.Female, "typo." + TenancyFixtures.unique() + "@example.com", true);
        assertNotNull(typo);

        assertNull(asOwner.deleteBlockReason(typo.getId()));
        assertTrue(asOwner.deleteFamilyMemberOutcome(typo.getId()).isOk());
    }

    /**
     * The trip guard reads every organization, not the member's derived orgIds edge: a member on a trip of an org
     * the edge lacks (a failed edge write) is still on a trip.
     */
    @Test
    public void aMemberOnATripIsKeptEvenWhenTheirOrgEdgeIsMissing() throws Exception {
        final Person owner = TenancyFixtures.savedPerson("Owner");
        final FamilyCommands asOwner = familyFor(owner);
        final Person rider = asOwner.createFamilyMember("Rae", "Rider", LocalDate.of(2012, 1, 1),
                Person.Sex.Female, null, false);
        assertNotNull(rider);
        final Organization org = TenancyFixtures.orgWithAdmin(TenancyFixtures.savedPerson("Admin"));
        TenancyFixtures.addMember(org, rider);
        TenancyFixtures.tripOwnedBy(org, rider);
        final Person drifted = TenancyFixtures.reload(rider);
        drifted.getOrgIds().remove(org.getId());
        assertTrue(DAO.getInstance().savePerson(drifted));

        assertNotNull(asOwner.deleteBlockReason(rider.getId()), "still on the trip");
    }

    @Test
    public void aManagerCannotDeleteAMemberWhoSignsInForThemselves() {
        final Person owner = TenancyFixtures.savedPerson("Owner");
        final FamilyCommands asOwner = familyFor(owner);
        final Person teen = asOwner.createFamilyMember("Tee", "Teen", LocalDate.of(2009, 1, 1),
                Person.Sex.Male, "teen." + TenancyFixtures.unique() + "@example.com", false);
        assertNotNull(teen);
        TenancyFixtures.giveLogin(teen, "user");

        assertNotNull(asOwner.deleteBlockReason(teen.getId()));
        assertFalse(asOwner.deleteFamilyMemberOutcome(teen.getId()).isOk(),
                "deleting the profile would end an account its owner signs in to");
        assertNotNull(TenancyFixtures.reload(teen).getFamilyId());
        final Caller root = TenancyFixtures.siteAdminAs(TenancyFixtures.savedPerson("Root"));
        assertFalse(familyAs(root).deleteFamilyMemberOutcome(teen.getId()).isOk(),
                "a site admin uses the unlink path for them too");
        assertNotNull(TenancyFixtures.reload(teen).getFamilyId());
    }

    /** The case the delete exists for: an address was typed, but nobody ever signed in with it. */
    @Test
    public void aMemberWithAnAddressButNoLoginIsStillDeletable() {
        final Person owner = TenancyFixtures.savedPerson("Owner");
        final FamilyCommands asOwner = familyFor(owner);
        final Person typo = asOwner.createFamilyMember("Ty", "Po", LocalDate.of(2012, 1, 1),
                Person.Sex.Male, "typo." + TenancyFixtures.unique() + "@example.com", false);
        assertNotNull(typo);

        assertNull(asOwner.deleteBlockReason(typo.getId()));
        assertTrue(asOwner.deleteFamilyMemberOutcome(typo.getId()).isOk());
        assertNull(asOwner.deleteBlockReason(Person.Id.from("nobody-" + TenancyFixtures.unique())),
                "an id that names nobody has no account to protect");
    }
}
