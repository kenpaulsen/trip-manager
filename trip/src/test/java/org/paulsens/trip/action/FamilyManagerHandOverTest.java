package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.Mockito;
import org.paulsens.trip.action.PersonInventory.Check;
import org.paulsens.trip.action.PersonInventory.Fate;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonInventory.MemberOption;
import org.paulsens.trip.action.PersonRemovalCommands.Outcome;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.security.TokenService;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.RemovalFixtures.actor;
import static org.paulsens.trip.action.RemovalFixtures.setFamily;

/**
 * Who may pass a family's manager role on ({@link PersonRemovalCommands#callerMayHand}; docs/person-delete.md,
 * "Merge"; docs/family-accounts.md): a site admin, or someone who may change the sign-in of everyone the new
 * manager comes to manage. Asked by the merge sheet, by the merge as it runs, and by Make manager. A keeper who
 * joins a family that keeps a manager is handed to that manager, so the same rule is asked over the keeper. Every
 * grant here is a real row, made through the real grant paths.
 */
public class FamilyManagerHandOverTest {

    private final DAO dao = DAO.getInstance();

    /**
     * Organization A with its admin who is also its People Admin (the deputy) and a People Admin who is no admin
     * (the clerk); a family of A's members: a manager with no login, who is the duplicate, and a child; and the
     * person who stays, a member of A with a working address who is in no family.
     */
    private final class Scene {
        private final Person deputy = TenancyFixtures.savedPerson("Deputy");
        private final Person clerk = TenancyFixtures.savedPerson("Clerk");
        private final Organization orgA = TenancyFixtures.org("HandA", deputy, clerk);
        private final Person duplicate = memberOfA("Parent");
        private final Person child = memberOfA("Child");
        private final Person keeper = memberOfA("Stays");
        private final Family family;

        Scene() throws IOException {
            TenancyFixtures.makeOrgAdmin(orgA, deputy);
            TenancyFixtures.grantPeopleAdmin(orgA, deputy);
            TenancyFixtures.grantPeopleAdmin(orgA, clerk);
            family = new Family(null, new ArrayList<>(List.of(duplicate.getId(), child.getId())),
                    new ArrayList<>(List.of(duplicate.getId())), duplicate.getId(), LocalDateTime.now(), 0L);
            Assert.assertTrue(dao.saveFamily(family));
            setFamily(duplicate, family);
            setFamily(child, family);
            final Person manager = TenancyFixtures.reload(duplicate);
            manager.getManagedUsers().add(child.getId());
            Assert.assertTrue(dao.savePerson(manager));
        }

        Person memberOfA(final String tag) {
            final Person member = TenancyFixtures.savedPerson(tag);
            TenancyFixtures.addMember(orgA, member);
            return member;
        }

        Family stored() {
            return dao.getFamily(family.getId(), Cached.NO).orElseThrow();
        }

        /**
         * A second organization the deputy runs as well, which {@code member} belongs to and the keeper does not:
         * a merge of the member joins the keeper to it, in a step that comes after the family's.
         */
        Organization alsoIn(final Person member) {
            final Organization other = TenancyFixtures.org("HandE", deputy, member);
            TenancyFixtures.makeOrgAdmin(other, deputy);
            TenancyFixtures.grantPeopleAdmin(other, deputy);
            return other;
        }

        /** Nothing else of the merge was written: the keeper joined no organization of the one who leaves. */
        void assertTheKeeperJoinedNo(final Organization other) {
            Assert.assertFalse(TenancyFixtures.reload(keeper).getOrgIds().contains(other.getId()),
                    "the keeper's own row names no new organization");
            Assert.assertTrue(dao.getOrgMember(other.getId(), keeper.getId(), Cached.NO).isEmpty(),
                    "and no membership row was written: the refusal came before the merge's first write");
        }

        /** The merge of the manager into the person who stays, with every default, as {@code removal}'s caller. */
        Outcome merge(final PersonRemovalCommands removal) {
            return merge(removal, duplicate);
        }

        /** The merge of {@code leaving} into the person who stays, with every default. */
        Outcome merge(final PersonRemovalCommands removal, final Person leaving) {
            return removal.merge(leaving.getId(), keeper.getId(), RemovalFixtures.answered(
                    removal.mergeInventory(leaving.getId(), keeper.getId()), Map.of(), null), "merge",
                    actor(keeper));
        }

        /**
         * The CHILD merged into the person who stays: the manager stays and would come to manage the keeper. The
         * sheet refuses on the FAMILY line and on nothing else, and the merge changes nothing.
         */
        void assertTheJoinRefuses(final PersonRemovalCommands removal, final String why) {
            final PersonInventory inventory = removal.mergeInventory(child.getId(), keeper.getId());
            Assert.assertNotNull(inventory, why);
            Assert.assertEquals(inventory.getBlockers().stream().map(Finding::getKey).toList(), List.of("FAMILY"),
                    why + ": the family line alone refuses");
            final Finding line = inventory.finding("FAMILY");
            Assert.assertEquals(line.getFate(), Fate.BLOCK, why);
            Assert.assertEquals(line.getCheck(), Check.REACH, "the pages draw 'Ask a site admin' on this check");
            Assert.assertEquals(line.getLabel(), Text.get("feedback.personRemoval.familyJoinReach"));
            Assert.assertEquals(line.getWhy(), Text.get("feedback.personRemoval.familyJoinReachWhy",
                    PersonRemovalCommands.sheetName(keeper, child)));
            Assert.assertFalse(merge(removal, child).isOk(), why);
            assertNobodyJoined();
        }

        void assertNobodyJoined() {
            Assert.assertFalse(stored().isMember(keeper.getId()), "nobody joined the family");
            Assert.assertTrue(stored().isMember(child.getId()), "the stored family is as it was");
            Assert.assertNull(TenancyFixtures.reload(keeper).getFamilyId(), "the keeper is in no family");
            Assert.assertFalse(TenancyFixtures.reload(duplicate).getManagedUsers().contains(keeper.getId()),
                    "the manager was handed nobody");
            Assert.assertTrue(dao.getPerson(child.getId(), Cached.NO).isPresent(), "the child is still there");
        }

        /** The child's place in the family becomes the keeper's, and the manager who stays manages the keeper. */
        void assertTheKeeperJoins(final PersonRemovalCommands removal) {
            final PersonInventory inventory = removal.mergeInventory(child.getId(), keeper.getId());
            Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
            Assert.assertEquals(inventory.finding("FAMILY").getFate(), Fate.MOVE);
            final Outcome outcome = merge(removal, child);
            Assert.assertTrue(outcome.isOk(), outcome.getMessage());
            Assert.assertTrue(stored().isMember(keeper.getId()), "the keeper joined");
            Assert.assertEquals(stored().getManagerIds(), List.of(duplicate.getId()), "the manager is who it was");
            Assert.assertTrue(TenancyFixtures.reload(duplicate).getManagedUsers().contains(keeper.getId()),
                    "and manages the keeper");
        }

        /** The sheet refuses on the FAMILY line and on nothing else, and the merge changes nothing. */
        void assertTheFamilyLineRefuses(final PersonRemovalCommands removal, final String why) {
            final PersonInventory inventory = removal.mergeInventory(duplicate.getId(), keeper.getId());
            Assert.assertNotNull(inventory, why);
            Assert.assertEquals(inventory.getBlockers().stream().map(Finding::getKey).toList(), List.of("FAMILY"),
                    why + ": the family line alone refuses, so reach over the two people is not what said no");
            final Finding line = inventory.finding("FAMILY");
            Assert.assertEquals(line.getFate(), Fate.BLOCK, why);
            Assert.assertEquals(line.getCheck(), Check.REACH, "the pages draw 'Ask a site admin' on this check");
            Assert.assertEquals(line.getLabel(), Text.get("feedback.personRemoval.managerRoleReach"));
            Assert.assertEquals(line.getWhy(), Text.get("feedback.personRemoval.managerRoleReachWhy",
                    PersonRemovalCommands.sheetName(keeper, duplicate)));
            Assert.assertFalse(merge(removal).isOk(), why);
            assertNothingPassed();
        }

        void assertNothingPassed() {
            Assert.assertEquals(stored().getManagerIds(), List.of(duplicate.getId()), "the role stayed");
            Assert.assertFalse(stored().isMember(keeper.getId()), "nobody joined the family");
            Assert.assertTrue(TenancyFixtures.reload(keeper).getManagedUsers().isEmpty(), "nobody was handed over");
            Assert.assertTrue(dao.getPerson(duplicate.getId(), Cached.NO).isPresent(), "the manager is still there");
        }

        void assertTheKeeperManages(final PersonRemovalCommands removal) {
            final PersonInventory inventory = removal.mergeInventory(duplicate.getId(), keeper.getId());
            Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
            Assert.assertEquals(inventory.finding("FAMILY").getFate(), Fate.MOVE);
            final Outcome outcome = merge(removal);
            Assert.assertTrue(outcome.isOk(), outcome.getMessage());
            Assert.assertEquals(stored().getManagerIds(), List.of(keeper.getId()), "the keeper is the manager");
            Assert.assertTrue(TenancyFixtures.reload(keeper).getManagedUsers().contains(child.getId()),
                    "and manages the family's member");
        }
    }

    private static PersonRemovalCommands commands(final OrgCommands orgs) {
        final ChatCommands chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        return new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance);
    }

    private static PersonRemovalCommands as(final Person caller) {
        return commands(TenancyFixtures.orgsFor(caller));
    }

    /** The caller's commands, whose rule counts its questions and answers no to every one after {@code yeses}. */
    private static PersonRemovalCommands changingItsAnswer(final Person caller, final AtomicInteger asked,
            final int yeses) {
        final OrgCommands orgs = TenancyFixtures.orgsFor(caller);
        final ChatCommands chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        return new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> Mockito.mock(ProfilePhotoCommands.class), TokenService::getInstance) {
            @Override
            boolean callerMayHand(final Collection<Person.Id> handed) {
                return asked.incrementAndGet() <= yeses && super.callerMayHand(handed);
            }
        };
    }

    // ------------------------------------------------------------------ the merge sheet and the merge

    @Test
    public void aPeopleAdminAlonePassesNoManagerRole() throws IOException {
        final Scene scene = new Scene();
        Assert.assertTrue(as(scene.clerk).canRemove(scene.duplicate.getId()),
                "test setup: a People Admin removes someone who has no login");
        scene.assertTheFamilyLineRefuses(as(scene.clerk), "People Admin with no admin role");
    }

    @Test
    public void anAdminAndPeopleAdminPassesNoRoleOverAMemberOfAnOrganizationTheyHaveNoPartIn() throws IOException {
        final Scene scene = new Scene();
        final Organization orgB = TenancyFixtures.org("HandB", scene.child);
        Assert.assertTrue(TenancyFixtures.reload(scene.child).getOrgIds().contains(orgB.getId()), "test setup");
        scene.assertTheFamilyLineRefuses(as(scene.deputy), "a family member also belongs to another organization");
    }

    @Test
    public void aSiteAdminPassesTheRoleAndThePeopleItManages() throws IOException {
        final Scene scene = new Scene();
        scene.assertTheKeeperManages(commands(TenancyFixtures.asSiteAdmin()));
    }

    @Test
    public void anAdminAndPeopleAdminOfEveryMembersOrganizationsPassesTheRole() throws IOException {
        final Scene scene = new Scene();
        scene.assertTheKeeperManages(as(scene.deputy));
    }

    /** The manager's own list is copied whole, so whoever is on it counts, in the family or not. */
    @Test
    public void someoneOnTheManagersListOutsideTheFamilyCountsToo() throws IOException {
        final Scene scene = new Scene();
        final Person outsider = TenancyFixtures.savedPerson("Outsider");
        TenancyFixtures.org("HandC", outsider);
        final Person manager = TenancyFixtures.reload(scene.duplicate);
        manager.getManagedUsers().add(outsider.getId());
        Assert.assertTrue(dao.savePerson(manager));
        scene.assertTheFamilyLineRefuses(as(scene.deputy), "the manager's list names someone of another organization");
        Assert.assertEquals(PersonRemovalCommands.handedTo(scene.keeper.getId(), scene.stored(),
                TenancyFixtures.reload(scene.duplicate)), Set.of(scene.child.getId(), outsider.getId()),
                "everyone the keeper would manage, never the two people themselves");
    }

    /** A family of the manager alone hands nobody to anybody, so the role is anyone's to pass who may merge. */
    @Test
    public void aRoleThatManagesNobodyPasses() throws IOException {
        final Scene scene = new Scene();
        final Person alone = scene.memberOfA("Alone");
        final Family single = new Family(null, new ArrayList<>(List.of(alone.getId())),
                new ArrayList<>(List.of(alone.getId())), alone.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(single));
        setFamily(alone, single);
        final PersonRemovalCommands clerk = as(scene.clerk);
        Assert.assertEquals(clerk.mergeInventory(alone.getId(), scene.keeper.getId()).finding("FAMILY").getFate(),
                Fate.MOVE);
    }

    /**
     * The sheet's answer is not the merge's: the rule is asked again as the merge runs, before its first write,
     * and once more where the role is written. It is asked four times in all (the sheet the test draws, the one
     * the merge checks, the merge's start, the family step), and a no at either of the last two stops the merge.
     */
    @Test
    public void theMergeAsksAgainBeforeItsFirstWriteAndWhereTheRoleIsWritten() throws IOException {
        for (final int yeses : new int[] {2, 3}) {
            final Scene scene = new Scene();
            final Organization other = scene.alsoIn(scene.duplicate);
            final AtomicInteger asked = new AtomicInteger();
            final Outcome outcome = scene.merge(changingItsAnswer(scene.deputy, asked, yeses));
            Assert.assertEquals(asked.get(), yeses + 1, "the question that answered no was the last one asked");
            Assert.assertFalse(outcome.isOk());
            Assert.assertEquals(outcome.getMessage(), Text.get("feedback.personRemoval.failed"));
            scene.assertTheKeeperJoinedNo(other);
            Assert.assertEquals(scene.stored().getManagerIds(), List.of(scene.duplicate.getId()), "the role stayed");
            Assert.assertFalse(scene.stored().isMember(scene.keeper.getId()), "the stored family is as it was");
            Assert.assertTrue(dao.getPerson(scene.duplicate.getId(), Cached.NO).isPresent(), "nobody was removed");
            Assert.assertFalse(TenancyFixtures.reload(scene.keeper).getManagedUsers().contains(scene.child.getId()),
                    "and nobody was handed over");
        }
    }

    @Test
    public void aReachThatCannotBeDecidedPassesNothing() {
        final PersonRemovalCommands unsure = commands(Mockito.mock(OrgCommands.class, invocation -> {
            throw new IllegalStateException("no caller");
        }));
        Assert.assertFalse(unsure.callerMayHand(List.of(Person.Id.newInstance())));
    }

    /**
     * A merge that stopped after the family row was saved left the keeper on it as a manager who manages nobody.
     * Run again, the people are still to be handed over, so the rule is still asked: the role being the keeper's
     * already on the row passes nobody to them.
     */
    @Test
    public void aKeeperWhoIsAManagerOnTheRowAndManagesNobodyIsStillAskedFor() throws IOException {
        final Scene scene = new Scene();
        final Family stopped = scene.stored();
        stopped.getMemberIds().add(scene.keeper.getId());
        stopped.getManagerIds().add(scene.keeper.getId());
        Assert.assertTrue(dao.saveFamily(stopped));
        Assert.assertEquals(PersonRemovalCommands.mergeHands(TenancyFixtures.reload(scene.keeper), scene.stored(),
                TenancyFixtures.reload(scene.duplicate)), Set.of(scene.child.getId()));

        final PersonRemovalCommands clerk = as(scene.clerk);
        final Finding line = clerk.mergeInventory(scene.duplicate.getId(), scene.keeper.getId()).finding("FAMILY");
        Assert.assertEquals(line.getFate(), Fate.BLOCK);
        Assert.assertEquals(line.getLabel(), Text.get("feedback.personRemoval.managerRoleReach"));
        Assert.assertFalse(scene.merge(clerk).isOk());
        Assert.assertTrue(TenancyFixtures.reload(scene.keeper).getManagedUsers().isEmpty(), "nobody was handed over");

        final PersonRemovalCommands deputy = as(scene.deputy);
        Assert.assertEquals(deputy.mergeInventory(scene.duplicate.getId(), scene.keeper.getId()).finding("FAMILY")
                .getFate(), Fate.MOVE, "the line still says the role passes");
        scene.assertTheKeeperManages(deputy);
    }

    /** Two managers of one family whose lists agree hand nobody to anybody: anyone's who may merge, as before. */
    @Test
    public void twoManagersWhoManageTheSamePeopleMergeForAnyoneWhoMay() throws IOException {
        final Scene scene = new Scene();
        final Family both = scene.stored();
        both.getMemberIds().add(scene.keeper.getId());
        both.getManagerIds().add(scene.keeper.getId());
        Assert.assertTrue(dao.saveFamily(both));
        setFamily(scene.keeper, both);
        final Person second = TenancyFixtures.reload(scene.keeper);
        second.getManagedUsers().addAll(List.of(scene.duplicate.getId(), scene.child.getId()));
        Assert.assertTrue(dao.savePerson(second));

        final PersonRemovalCommands clerk = as(scene.clerk);
        final PersonInventory inventory = clerk.mergeInventory(scene.duplicate.getId(), scene.keeper.getId());
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        Assert.assertEquals(inventory.finding("FAMILY").getFate(), Fate.DELETE, "nothing of the family moves");
        final Outcome outcome = scene.merge(clerk);
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertEquals(scene.stored().getManagerIds(), List.of(scene.keeper.getId()));
    }

    // ------------------------------------------------------------------ the keeper who joins a family

    @Test
    public void aPeopleAdminAloneJoinsNobodyToAFamilyThatKeepsAManager() throws IOException {
        final Scene scene = new Scene();
        Assert.assertTrue(as(scene.clerk).canRemove(scene.child.getId()),
                "test setup: a People Admin removes someone who has no login");
        scene.assertTheJoinRefuses(as(scene.clerk), "People Admin with no admin role");
    }

    @Test
    public void anAdminAndPeopleAdminJoinsNobodyWhoAlsoBelongsToAnOrganizationTheyHaveNoPartIn() throws IOException {
        final Scene scene = new Scene();
        TenancyFixtures.org("HandD", scene.keeper);
        scene.assertTheJoinRefuses(as(scene.deputy), "the keeper also belongs to another organization");
    }

    @Test
    public void anAdminAndPeopleAdminOfEveryOrganizationOfTheKeeperJoinsThem() throws IOException {
        final Scene scene = new Scene();
        scene.assertTheKeeperJoins(as(scene.deputy));
    }

    @Test
    public void aSiteAdminJoinsTheKeeper() throws IOException {
        final Scene scene = new Scene();
        scene.assertTheKeeperJoins(commands(TenancyFixtures.asSiteAdmin()));
    }

    /** Nobody is handed to anybody: the family's manager manages the keeper already. */
    @Test
    public void aKeeperAlreadyInTheFamilyIsAnyonesWhoMayMerge() throws IOException {
        final Scene scene = new Scene();
        final Family family = scene.stored();
        family.getMemberIds().add(scene.keeper.getId());
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(scene.keeper, family);
        final PersonRemovalCommands clerk = as(scene.clerk);
        Assert.assertTrue(clerk.gainingManagers(scene.stored(), TenancyFixtures.reload(scene.keeper),
                scene.child.getId()).isEmpty(), "the keeper's own row names the family: nobody gains them");
        final PersonInventory inventory = clerk.mergeInventory(scene.child.getId(), scene.keeper.getId());
        Assert.assertFalse(inventory.isBlocked(), "" + inventory.getBlockers());
        final Outcome outcome = scene.merge(clerk, scene.child);
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertTrue(scene.stored().isMember(scene.keeper.getId()));
        Assert.assertFalse(scene.stored().isMember(scene.child.getId()), "the duplicate left the family");
    }

    /**
     * A merge that stopped after the family row was saved left the keeper on it, with their own row naming no
     * family and the manager who stays not managing them yet. Run again it is still a join: the rule is asked,
     * and the manager gains the keeper.
     */
    @Test
    public void aJoinAStoppedMergeLeftOnTheRowIsStillAskedForAndFinished() throws IOException {
        final Scene scene = new Scene();
        final Family stopped = scene.stored();
        stopped.getMemberIds().add(scene.keeper.getId());
        Assert.assertTrue(dao.saveFamily(stopped));
        Assert.assertNull(TenancyFixtures.reload(scene.keeper).getFamilyId(), "test setup");

        final PersonRemovalCommands clerk = as(scene.clerk);
        final Finding line = clerk.mergeInventory(scene.child.getId(), scene.keeper.getId()).finding("FAMILY");
        Assert.assertEquals(line.getFate(), Fate.BLOCK);
        Assert.assertEquals(line.getLabel(), Text.get("feedback.personRemoval.familyJoinReach"));
        Assert.assertFalse(scene.merge(clerk, scene.child).isOk());
        Assert.assertFalse(TenancyFixtures.reload(scene.duplicate).getManagedUsers().contains(scene.keeper.getId()),
                "the manager was handed nobody");

        scene.assertTheKeeperJoins(as(scene.deputy));
        Assert.assertEquals(TenancyFixtures.reload(scene.keeper).getFamilyId(), scene.family.getId());
        Assert.assertEquals(scene.stored().getMemberIds().stream().filter(scene.keeper.getId()::equals).count(), 1L,
                "named once on the row");
    }

    /** As for the role: asked at the merge's start and where the membership is written, and a no stops it. */
    @Test
    public void theMergeAsksAboutTheJoinAgainBeforeItsFirstWriteAndWhereTheMembershipIsWritten() throws IOException {
        for (final int yeses : new int[] {2, 3}) {
            final Scene scene = new Scene();
            final Organization other = scene.alsoIn(scene.child);
            final AtomicInteger asked = new AtomicInteger();
            final Outcome outcome = scene.merge(changingItsAnswer(scene.deputy, asked, yeses), scene.child);
            Assert.assertEquals(asked.get(), yeses + 1, "the question that answered no was the last one asked");
            Assert.assertFalse(outcome.isOk());
            Assert.assertEquals(outcome.getMessage(), Text.get("feedback.personRemoval.failed"));
            scene.assertNobodyJoined();
            scene.assertTheKeeperJoinedNo(other);
        }
    }

    // ------------------------------------------------------------------ Make manager

    @Test
    public void makeManagerFollowsTheSameRule() throws IOException {
        final Scene scene = new Scene();
        final Person adult = scene.memberOfA("Adult");
        final Family family = scene.stored();
        family.getMemberIds().add(adult.getId());
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(adult, family);
        final String refusal = Text.get("feedback.personRemoval.managerNeedsSiteAdmin",
                PersonRemovalCommands.displayName(adult));
        Assert.assertTrue(refusal.contains(adult.getLast()), "the sentence names who would manage: " + refusal);

        final PersonRemovalCommands clerk = as(scene.clerk);
        final MemberOption offered = option(clerk, scene.duplicate, adult);
        Assert.assertFalse(offered.isCanManage(), "the drawer does not offer what the command refuses");
        Assert.assertEquals(offered.getReason(), refusal);
        final Outcome refused = clerk.makeManager(scene.duplicate.getId(), adult.getId(), actor(scene.clerk));
        Assert.assertFalse(refused.isOk());
        Assert.assertEquals(refused.getMessage(), refusal);
        Assert.assertEquals(scene.stored().getManagerIds(), List.of(scene.duplicate.getId()), "nobody was made one");
        Assert.assertTrue(TenancyFixtures.reload(adult).getManagedUsers().isEmpty());

        final PersonRemovalCommands deputy = as(scene.deputy);
        Assert.assertTrue(option(deputy, scene.duplicate, adult).isCanManage());
        Assert.assertNull(option(deputy, scene.duplicate, adult).getReason());
        final Outcome made = deputy.makeManager(scene.duplicate.getId(), adult.getId(), actor(scene.deputy));
        Assert.assertTrue(made.isOk(), made.getMessage());
        Assert.assertTrue(scene.stored().isManager(adult.getId()));
        Assert.assertTrue(TenancyFixtures.reload(adult).getManagedUsers().containsAll(
                List.of(scene.duplicate.getId(), scene.child.getId())), "the new manager manages the family");
    }

    /** The member as the removal drawer's sole-manager line offers them. */
    private static MemberOption option(final PersonRemovalCommands removal, final Person leaving,
            final Person member) {
        final Finding line = removal.inventory(leaving.getId()).finding("FAMILY");
        Assert.assertEquals(line.getCheck(), Check.SOLE_MANAGER);
        return line.getMembers().stream().filter(each -> each.getId().equals(member.getId())).findFirst()
                .orElseThrow();
    }
}
