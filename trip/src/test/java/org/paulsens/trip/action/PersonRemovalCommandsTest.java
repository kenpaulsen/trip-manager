package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.mockito.Mockito;
import org.paulsens.trip.action.PersonInventory.Check;
import org.paulsens.trip.action.PersonInventory.Fate;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonRemovalCommands.MergePlan;
import org.paulsens.trip.action.PersonRemovalCommands.Outcome;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.CompositeKey;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Passport;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.RemovalFixtures.actor;
import static org.paulsens.trip.action.RemovalFixtures.join;
import static org.paulsens.trip.action.RemovalFixtures.room;
import static org.paulsens.trip.action.RemovalFixtures.saved;
import static org.paulsens.trip.action.RemovalFixtures.savedOrg;
import static org.paulsens.trip.action.RemovalFixtures.savedTrip;
import static org.paulsens.trip.action.RemovalFixtures.sent;
import static org.paulsens.trip.action.RemovalFixtures.setFamily;
import static org.paulsens.trip.action.RemovalFixtures.transaction;

/**
 * An admin's removal and merge against the real fake-persistence DAO: what the inventory finds, what refuses,
 * what goes, what stays, and what a merge carries over ({@code docs/person-delete.md}).
 */
public class PersonRemovalCommandsTest {

    private DAO dao;
    private ChatCommands chat;
    private ProfilePhotoCommands profilePhotos;
    private PersonRemovalCommands removal;

    @BeforeMethod
    public void setUp() {
        dao = DAO.getInstance();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        profilePhotos = Mockito.mock(ProfilePhotoCommands.class);
        removal = commands(TenancyFixtures.asSiteAdmin(), photoChat);
    }

    private PersonRemovalCommands commands(final OrgCommands orgs, final PhotoChatCommands photoChat) {
        return new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat, () -> profilePhotos,
                TokenService::getInstance);
    }

    // ------------------------------------------------------------------ removal

    @Test
    public void aSettledPersonIsRemovedAndWhatTheyWroteStays() throws IOException {
        final Person me = saved("Leaving");
        final Person witness = saved("Witness");
        final Organization org = savedOrg("Removal Org", null, null);
        join(me, org);
        join(witness, org);
        final Trip past = savedTrip("Past trip", -30, -20, org, me, witness);
        Assert.assertTrue(dao.saveRegistration(new Registration(past.getId(), me.getId())
                .withStatus(Registration.Status.CONFIRMED)));
        final Trip other = savedTrip("Not theirs", 10, 20, org, witness);
        Assert.assertTrue(dao.savePrivilege(new Privilege("tripManager" + other.getId(), "Trip Manager",
                new ArrayList<>(List.of(me.getId())))));
        final Reservation room = room(past, me, witness);
        final ChatMessage message = sent(chat, past, me, "see you all");
        Assert.assertTrue(new BlockListCommands().block(witness.getId(), me.getId()).ok());
        Assert.assertTrue(dao.saveMailProblem(new MailProblem(me.getEmail(), MailProblem.Kind.BOUNCE,
                java.time.Instant.now(), "Permanent", null)));

        final PersonInventory inventory = removal.inventory(me.getId());
        Assert.assertFalse(inventory.isBlocked(), "nothing refuses: " + inventory.getBlockers());
        Assert.assertEquals(finding(inventory, "TRIPS_PAST").getFate(), Fate.DELETE);
        Assert.assertEquals(finding(inventory, "ROOMS_PAST").getFate(), Fate.DELETE);
        Assert.assertEquals(finding(inventory, "CHAT").getFate(), Fate.KEEP);
        Assert.assertEquals(finding(inventory, "CHAT").getCount(), 1);
        Assert.assertEquals(inventory.getChatCount(), 1);
        Assert.assertEquals(finding(inventory, "BLOCKED_BY").getCount(), 1);
        Assert.assertEquals(finding(inventory, "PRIVILEGES").getCount(), 1, "a grant on a trip they were not on");
        Assert.assertEquals(finding(inventory, "ORG_MEMBERSHIPS").getFate(), Fate.DELETE);
        Assert.assertEquals(finding(inventory, "PROFILE").getFate(), Fate.SCRUB);
        Assert.assertNotNull(finding(inventory, "MAIL_PROBLEM"));
        Assert.assertTrue(inventory.getFateGroups().stream().noneMatch(group -> group.getFate() == Fate.BLOCK));
        Assert.assertFalse(inventory.isMerge());

        Assert.assertFalse(removal.remove(me.getId(), "nope", actor(witness)).isOk(), "wrong word refused");
        final Outcome outcome = removal.remove(me.getId(), " Delete ", actor(witness));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        Assert.assertTrue(dao.getPerson(me.getId(), Cached.NO).isEmpty(), "the person is gone");
        Assert.assertTrue(dao.getRegistration(past.getId(), me.getId(), Cached.NO).isEmpty());
        Assert.assertTrue(dao.getOrgMember(org.getId(), me.getId(), Cached.NO).isEmpty());
        Assert.assertTrue(dao.getTripPrivileges(other.getId(), Cached.NO).stream()
                .noneMatch(row -> row.getPeople().contains(me.getId())), "every trip's grants are swept");
        Assert.assertFalse(new BlockListCommands().isBlocked(witness.getId(), me.getId()), "off others' lists");
        Assert.assertTrue(dao.getMailProblem(me.getEmail(), Cached.NO).isEmpty(), "the address problem is gone");
        Assert.assertFalse(dao.getReservation(past.getId(), room.getId(), Cached.NO).orElseThrow()
                .getOccupants().contains(me.getId()), "they left the room");
        final ChatMessage kept = dao.getChatMessage(ChatChannel.Id.forTrip(past.getId()), message.getId(),
                Cached.NO).orElseThrow();
        Assert.assertFalse(kept.isDeleted(), "an admin removal keeps the words");
        Assert.assertNull(removal.inventory(me.getId()), "nobody left to inventory");
    }

    @Test
    public void everyCheckRefusesUntilFixed() throws IOException {
        final Person me = saved("Busy");
        final Person kid = saved("Kid");
        final Person noEmail = Person.builder().first("Baby").last(RandomData.genAlpha(6)).build();
        Assert.assertTrue(dao.savePerson(noEmail));
        final Organization org = savedOrg("Sole Org", null, me);
        join(me, org);
        final Trip upcoming = savedTrip("Coming up", 20, 30, org, me);
        Assert.assertTrue(dao.saveRegistration(new Registration(upcoming.getId(), me.getId())
                .withStatus(Registration.Status.PENDING)));
        room(upcoming, me);
        transaction(me, org, Transaction.TransactionType.Bill, -500f, "Trip");
        final Family family = new Family(null, new ArrayList<>(List.of(me.getId(), kid.getId(), noEmail.getId())),
                new ArrayList<>(List.of(me.getId())), me.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(me, family);

        final PersonInventory inventory = removal.inventory(me.getId());
        Assert.assertTrue(inventory.isBlocked());
        final Finding trip = finding(inventory, "TRIP:" + upcoming.getId());
        Assert.assertEquals(trip.getCheck(), Check.REGISTERED);
        Assert.assertTrue(trip.getFixUrl().contains(upcoming.getId()));
        Assert.assertEquals(finding(inventory, "ROOM:" + upcoming.getId()).getCheck(), Check.REGISTERED);
        Assert.assertTrue(inventory.getFindings().stream().anyMatch(each -> each.getCheck() == Check.PAYMENT),
                "a balance owed refuses");
        Assert.assertEquals(finding(inventory, "ORG_ADMIN:" + org.getId().getValue()).getCheck(),
                Check.SOLE_ADMIN);
        final Finding manager = finding(inventory, "FAMILY");
        Assert.assertEquals(manager.getCheck(), Check.SOLE_MANAGER);
        Assert.assertEquals(manager.getMembers().size(), 2);
        Assert.assertTrue(manager.getMembers().stream().anyMatch(m -> !m.isCanManage() && m.getReason() != null),
                "a member without an email cannot manage");
        Assert.assertFalse(removal.remove(me.getId(), "delete", actor(kid)).isOk(), "blocked refuses");
        Assert.assertNotNull(dao.getPerson(me.getId(), Cached.NO).orElse(null), "nothing changed");

        Assert.assertFalse(removal.makeManager(me.getId(), noEmail.getId(), actor(kid)).isOk());
        Assert.assertTrue(removal.makeManager(me.getId(), kid.getId(), actor(kid)).isOk());
        Assert.assertTrue(dao.getPerson(kid.getId(), Cached.NO).orElseThrow().getManagedUsers()
                .contains(noEmail.getId()), "a new manager manages the family's other members");
        Assert.assertNull(removal.inventory(me.getId()).getFindings().stream()
                .filter(each -> each.getCheck() == Check.SOLE_MANAGER).findFirst().orElse(null),
                "the fix clears the check");
        Assert.assertTrue(removal.makeManager(me.getId(), kid.getId(), actor(kid)).isOk(), "idempotent");
    }

    @Test
    public void reachNeedsEveryOrganization() throws IOException {
        final Person subject = saved("Shared");
        final Person admin = saved("Admin");
        final Organization mine = savedOrg("Mine", null, null);
        final Organization theirs = savedOrg("Theirs", null, null);
        join(subject, mine);
        join(subject, theirs);
        join(admin, mine);
        TenancyFixtures.grantPeopleAdmin(mine, admin);
        final PersonRemovalCommands scoped = commands(TenancyFixtures.orgsFor(admin),
                new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient())));

        Assert.assertFalse(scoped.canRemove(subject.getId()), "one organization of two is not enough");
        final PersonInventory partial = scoped.inventory(subject.getId());
        Assert.assertEquals(finding(partial, "REACH").getCheck(), Check.REACH);
        Assert.assertEquals(partial.getFindings().size(), 1, "nothing else is listed: it would name theirs");
        final Person stranger = saved("Stranger");
        join(stranger, theirs);
        Assert.assertNull(scoped.inventory(stranger.getId()), "someone out of reach has no inventory");
        Assert.assertNull(scoped.mergeInventory(subject.getId(), stranger.getId()), "nor a keeper out of reach");
        Assert.assertNull(scoped.mergeInventory(stranger.getId(), admin.getId()), "nor a duplicate");
        Assert.assertFalse(scoped.canRemove(admin.getId()), "never yourself");
        Assert.assertTrue(removal.canRemove(subject.getId()), "a site admin may");
        Assert.assertFalse(removal.canRemove(null));
        join(admin, theirs);
        TenancyFixtures.grantPeopleAdmin(theirs, admin);
        Assert.assertTrue(scoped.canRemove(subject.getId()), "every organization is enough");
    }

    /** What still holds a removal in an organization they have left is listed, and not named. */
    @Test
    public void aRemovalDoesNotNameAnOrganizationOutOfReach() throws IOException {
        final Person subject = saved("Leftone");
        final Person admin = saved("Admin");
        final Organization mine = savedOrg("Mine", null, null);
        final Organization theirs = savedOrg("Unseen org", null, null);
        join(subject, mine);
        join(admin, mine);
        TenancyFixtures.grantPeopleAdmin(mine, admin);
        final Trip trip = savedTrip("Unseen trip", 20, 30, theirs, subject);
        RemovalFixtures.room(trip, subject);
        transaction(subject, theirs, Transaction.TransactionType.Bill, -200f, "Trip");
        transaction(subject, mine, Transaction.TransactionType.Bill, -50f, "Trip");
        final Payment open = new Payment();
        open.setPaymentId(UUID.randomUUID().toString());
        open.setPayerId(subject.getId());
        open.setOrgId(theirs.getId().getValue());
        open.setStatus(Payment.Status.CREATED);
        open.setTotalChargedCents(12500L);
        open.setCreatedAt(LocalDateTime.now());
        Assert.assertTrue(dao.createPayment(open));
        final Person left = dao.getPerson(subject.getId(), Cached.NO).orElseThrow();
        left.setOrgIds(new ArrayList<>(List.of(mine.getId())));
        Assert.assertTrue(dao.savePerson(left));

        final PersonInventory inventory = commands(TenancyFixtures.orgsFor(admin),
                new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()))).inventory(subject.getId());
        for (final Map.Entry<String, String> each : Map.of(
                "TRIP:" + trip.getId(), "Registration: a trip you do not have access to",
                "ROOM:" + trip.getId(), "Room assignment: a trip you do not have access to",
                "BALANCE:" + theirs.getId().getValue(),
                "A balance owed to an organization you do not have access to", "PAYMENT_OPEN:" + open.getPaymentId(),
                "A card payment in progress that you do not have access to").entrySet()) {
            final Finding held = finding(inventory, each.getKey());
            Assert.assertEquals(held.getLabel(), each.getValue(), "no amount and no name");
            Assert.assertEquals(held.getCheck(), Check.REACH, "a site admin can settle it");
            Assert.assertTrue(held.isBlocking());
            Assert.assertTrue(held.getWhy().endsWith("Ask a site admin to do this."), held.getWhy());
            Assert.assertNull(held.getFixUrl(), "no link to a page they cannot use");
        }
        final Payment ours = new Payment();
        ours.setPaymentId(UUID.randomUUID().toString());
        ours.setPayerId(subject.getId());
        ours.setOrgId(mine.getId().getValue());
        ours.setStatus(Payment.Status.CREATED);
        ours.setTotalChargedCents(7500L);
        ours.setCreatedAt(LocalDateTime.now());
        Assert.assertTrue(dao.createPayment(ours));
        final PhotoChatCommands photos = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final Finding inFlight = finding(commands(TenancyFixtures.orgsFor(admin), photos)
                .inventory(subject.getId()), "PAYMENT_OPEN:" + ours.getPaymentId());
        Assert.assertEquals(inFlight.getLabel(),
                "Card payment still in progress (the amount takes Org Finance Viewer)");
        Assert.assertEquals(inFlight.getCheck(), Check.PAYMENT);
        final Finding owed = finding(inventory, "BALANCE:" + mine.getId().getValue());
        Assert.assertEquals(owed.getLabel(), "Balance owed: the amount takes Org Finance Viewer ("
                + mine.getName() + ")", "a People Admin is told there is a balance, and reads no amount");
        Assert.assertEquals(owed.getCheck(), Check.PAYMENT, "the check and its fix are the same");
        Assert.assertNotNull(owed.getFixUrl());
        final Organization books = savedOrg("Other books", null, null);
        join(admin, books);
        TenancyFixtures.grant(books, admin, PrivilegeCommands.VIEW_FINANCES);
        Assert.assertEquals(finding(commands(TenancyFixtures.orgsFor(admin),
                new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()))).inventory(subject.getId()),
                "BALANCE:" + mine.getId().getValue()).getLabel(), owed.getLabel(),
                "another organization's Org Finance Viewer reads no amount here");
        TenancyFixtures.grant(mine, admin, PrivilegeCommands.VIEW_FINANCES);
        Assert.assertEquals(finding(commands(TenancyFixtures.orgsFor(admin),
                new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()))).inventory(subject.getId()),
                "BALANCE:" + mine.getId().getValue()).getLabel(), "Balance owed: $50.00 (" + mine.getName() + ")",
                "Org Finance Viewer shows it");
        Assert.assertEquals(finding(commands(TenancyFixtures.orgsFor(admin), photos).inventory(subject.getId()),
                "PAYMENT_OPEN:" + ours.getPaymentId()).getLabel(), "Card payment still in progress ($75.00)");
        Assert.assertEquals(finding(removal.inventory(subject.getId()), "TRIP:" + trip.getId()).getLabel(),
                "Registration: Unseen trip", "a site admin reads the name");
    }

    // ------------------------------------------------------------------ merge

    @Test
    public void aMergeCarriesTheChosenDataToTheKeeper() throws IOException {
        final Person keeper = saved("Margaret");
        final Person dup = saved("Maggie");
        dup.setCell("408-555-0143");
        Assert.assertTrue(dao.savePerson(dup));
        final Organization org = savedOrg("Merge Org", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip both = savedTrip("Both on it", 20, 30, org, keeper, dup);
        Assert.assertTrue(dao.saveRegistration(new Registration(both.getId(), keeper.getId())
                .withStatus(Registration.Status.CONFIRMED)));
        Assert.assertTrue(dao.saveRegistration(new Registration(both.getId(), dup.getId())
                .withStatus(Registration.Status.PENDING)));
        final Trip theirs = savedTrip("Only the duplicate", 40, 50, org, dup);
        Assert.assertTrue(dao.saveRegistration(new Registration(theirs.getId(), dup.getId())
                .withStatus(Registration.Status.CONFIRMED)));
        final Transaction paid = transaction(dup, org, Transaction.TransactionType.Payment, 500f, "Trip");
        Assert.assertTrue(dao.saveBinding(CompositeKey.join(dup.getId().getValue(), paid.getTxId()),
                BindingType.TRANSACTION, both.getId(), BindingType.TRIP, true));
        transaction(keeper, org, Transaction.TransactionType.Bill, -2400f, "Trip");
        final Organization keepersOther = savedOrg("Keeper elsewhere", null, null);
        join(keeper, keepersOther);
        transaction(keeper, keepersOther, Transaction.TransactionType.Bill, -100f, "Trip");
        final ChatMessage message = sent(chat, theirs, dup, "hello from my other account");
        Assert.assertTrue(dao.savePrivilege(new Privilege("tripManager" + theirs.getId(), "Trip Manager",
                new ArrayList<>(List.of(dup.getId())))));
        final MediaItem picture = new MediaItem(RandomData.genAlpha(12), "library/" + RandomData.genAlpha(6) + ".jpg",
                "Sunset", null, "image/jpeg", 10L, null, 0, LocalDateTime.now(), dup.getId().getValue(), null,
                Boolean.FALSE);
        Assert.assertTrue(dao.saveMedia(picture));

        final PersonInventory inventory = removal.mergeInventory(dup.getId(), keeper.getId());
        Assert.assertTrue(inventory.isMerge());
        Assert.assertFalse(inventory.isBlocked(), "a registration is a choice in a merge: " + inventory.getBlockers());
        final Finding conflict = finding(inventory, "TRIP:" + both.getId());
        Assert.assertTrue(conflict.isConflict());
        Assert.assertEquals(conflict.getDefaultChoice(), PersonRemovalCommands.DROP);
        Assert.assertEquals(finding(inventory, "TRIP:" + theirs.getId()).getDefaultChoice(),
                PersonRemovalCommands.MOVE);
        Assert.assertTrue(inventory.getDiffs().stream().anyMatch(diff -> diff.getField().equals("cell")));
        Assert.assertNotNull(inventory.finding("TRANSACTIONS"));
        Assert.assertFalse(inventory.getGroups().isEmpty());
        Assert.assertFalse(inventory.inGroup(PersonInventory.Group.TRIPS).isEmpty());

        final MergePlan plan = RemovalFixtures.answered(inventory, Map.of(), Set.of("cell"));
        final List<PersonRemovalCommands.BalanceLine> balances = removal.balancesAfter(inventory, plan);
        final PersonRemovalCommands.BalanceLine line = balances.stream()
                .filter(each -> each.getMovedCents() != 0).findFirst().orElseThrow();
        Assert.assertEquals(line.getBeforeCents(), -240000L);
        Assert.assertEquals(line.getAfterCents(), -190000L);
        Assert.assertEquals(line.getState(), "owed");
        Assert.assertEquals(balances.size(), 1, "only the duplicate's organizations: " + balances);
        final PersonInventory.Finding onBoth = finding(inventory, "TRIP:" + both.getId());
        Assert.assertEquals(onBoth.choice(onBoth.getDefaultChoice()).getFate(), Fate.DELETE);

        Assert.assertFalse(removal.merge(dup.getId(), keeper.getId(), plan, "delete", actor(keeper)).isOk());
        Assert.assertFalse(removal.merge(dup.getId(), keeper.getId(), new MergePlan(Map.of("NOPE", "move"), null),
                "merge", actor(keeper)).isOk(), "a choice for a finding that is gone means review again");
        Assert.assertEquals(removal.merge(dup.getId(), keeper.getId(), new MergePlan(Map.of(), Set.of("cell")),
                "merge", actor(keeper)).getMessage(), Text.get("feedback.personRemoval.changed"),
                "a finding with choices the plan does not answer was never seen: review again");
        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(), plan, "merge", actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());

        Assert.assertTrue(dao.getPerson(dup.getId(), Cached.NO).isEmpty(), "the duplicate is gone");
        final Person kept = dao.getPerson(keeper.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(kept.getCell(), "408-555-0143", "the picked value");
        Assert.assertEquals(dao.getRegistration(both.getId(), keeper.getId(), Cached.NO).orElseThrow().getStatus(),
                Registration.Status.CONFIRMED, "the keeper's own registration stays; the duplicate's is dropped");
        Assert.assertEquals(dao.getRegistration(theirs.getId(), keeper.getId(), Cached.NO).orElseThrow()
                .getStatus(), Registration.Status.CONFIRMED, "moved");
        Assert.assertTrue(dao.getTrip(theirs.getId(), Cached.NO).orElseThrow().getPeople().contains(keeper.getId()));
        Assert.assertTrue(dao.getTransaction(keeper.getId(), paid.getTxId(), Cached.NO).isPresent(), "re-filed");
        Assert.assertTrue(dao.getTransactions(dup.getId(), Cached.NO).stream()
                .noneMatch(tx -> tx.getTxId().equals(paid.getTxId()) && tx.getDeleted() == null),
                "the old row is closed, never left live");
        Assert.assertEquals(dao.getBindings(CompositeKey.join(keeper.getId().getValue(), paid.getTxId()),
                BindingType.TRANSACTION, BindingType.TRIP, Cached.NO), List.of(both.getId()), "its trip link moved");
        Assert.assertEquals(dao.getChatMessage(ChatChannel.Id.forTrip(theirs.getId()), message.getId(), Cached.NO)
                .orElseThrow().getAuthorId(), keeper.getId(), "the words are the keeper's now");
        Assert.assertTrue(dao.getTripPrivileges(theirs.getId(), Cached.NO).stream()
                .anyMatch(row -> row.getPeople().contains(keeper.getId())));
        Assert.assertEquals(dao.getMedia(picture.getId(), Cached.NO).orElseThrow().getUploadedBy(),
                keeper.getId().getValue(), "credited");
    }

    @Test
    public void useReplacesTheKeepersRegistrationAndKeepLeavesMoney() throws IOException {
        final Person keeper = saved("Keeper");
        final Person dup = saved("Dupe");
        final Organization org = savedOrg("Use Org", null, null);
        join(keeper, org);
        join(dup, org);
        final Trip both = savedTrip("Both", 20, 30, org, keeper, dup);
        Assert.assertTrue(dao.saveRegistration(new Registration(both.getId(), keeper.getId())
                .withStatus(Registration.Status.PENDING)));
        Assert.assertTrue(dao.saveRegistration(new Registration(both.getId(), dup.getId())
                .withStatus(Registration.Status.CONFIRMED)));
        final Transaction paid = transaction(dup, org, Transaction.TransactionType.Payment, 100f, "Trip");
        final Map<String, String> choices = new HashMap<>();
        choices.put("TRIP:" + both.getId(), PersonRemovalCommands.USE);
        choices.put("TRANSACTIONS", PersonRemovalCommands.KEEP);

        final Outcome outcome = removal.merge(dup.getId(), keeper.getId(), new MergePlan(choices, null), "merge",
                actor(keeper));
        Assert.assertTrue(outcome.isOk(), outcome.getMessage());
        Assert.assertEquals(dao.getRegistration(both.getId(), keeper.getId(), Cached.NO).orElseThrow().getStatus(),
                Registration.Status.CONFIRMED, "the duplicate's registration replaced the keeper's");
        Assert.assertTrue(dao.getTransaction(keeper.getId(), paid.getTxId(), Cached.NO).isEmpty(), "left behind");
        Assert.assertTrue(dao.getTransactions(dup.getId(), Cached.NO).stream()
                .anyMatch(tx -> tx.getTxId().equals(paid.getTxId()) && tx.getDeleted() == null), "still live");
    }

    @Test
    public void mergeInventoryNeedsTwoLivePeople() throws IOException {
        final Person one = saved("One");
        Assert.assertNull(removal.mergeInventory(one.getId(), one.getId()));
        Assert.assertNull(removal.mergeInventory(one.getId(), Person.Id.from(UUID.randomUUID().toString())));
        Assert.assertNull(removal.mergeInventory(null, one.getId()));
        Assert.assertFalse(removal.merge(one.getId(), one.getId(), new MergePlan(null, null), "merge",
                actor(one)).isOk());
        Assert.assertFalse(removal.remove(Person.Id.from(UUID.randomUUID().toString()), "delete", actor(one))
                .isOk());
        Assert.assertTrue(removal.balancesAfter(null, new MergePlan(null, null)).isEmpty());
    }

    @Test
    public void fieldTextAndTakeFieldCoverEveryMergeField() {
        final Person from = Person.builder().first("A").last("B").build();
        final Person to = Person.builder().first("C").last("D").build();
        for (final String field : PersonRemovalCommands.MERGE_FIELDS) {
            PersonRemovalCommands.takeField(to, from, field);
            Assert.assertEquals(PersonRemovalCommands.fieldText(to, field),
                    PersonRemovalCommands.fieldText(from, field), field);
        }
        Assert.assertThrows(IllegalArgumentException.class,
                () -> PersonRemovalCommands.takeField(to, from, "email"));
        Assert.assertEquals(PersonRemovalCommands.fieldText(to, "unknown"), "");
    }

    @Test
    public void theSmallerRowsAreListedToo() throws IOException {
        final Person me = saved("Small");
        final Person other = saved("Other");
        Assert.assertTrue(dao.createCreds(me.getEmail()).isPresent());
        final Organization org = savedOrg("Two Admins", null, me);
        final Organization fresh = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        fresh.getAdminIds().add(other.getId());
        Assert.assertTrue(dao.saveOrganization(fresh));
        join(me, org);
        final Person stored = dao.getPerson(me.getId(), Cached.NO).orElseThrow();
        stored.setProfilePhotoSlot(1);
        stored.setPassport(new Passport("X123", "USA", null, null, null));
        Assert.assertTrue(dao.savePerson(stored));
        final Trip guestTrip = savedTrip("Guest", -40, -30, org, other);
        Assert.assertTrue(dao.addGuestChatChannel(me.getId(), ChatChannel.Id.forTrip(guestTrip.getId())));
        Assert.assertTrue(dao.savePersonDataValue(PersonDataValue.builder()
                .userId(me.getId()).dataId(DataId.from("note-" + RandomData.genAlpha(5)))
                .type("Note").content("x").build()));
        Assert.assertTrue(dao.saveMedia(new MediaItem(RandomData.genAlpha(12), "library/" + RandomData.genAlpha(6)
                + ".jpg", "Mine", null, "image/jpeg", 1L, null, 0, LocalDateTime.now(), me.getEmail(), null,
                Boolean.FALSE)));
        final Payment open = new Payment();
        open.setPaymentId(UUID.randomUUID().toString());
        open.setPayerId(me.getId());
        open.setOrgId(org.getId().getValue());
        open.setStatus(Payment.Status.CREATED);
        open.setTotalChargedCents(125000L);
        open.setCreatedAt(LocalDateTime.now());
        Assert.assertTrue(dao.createPayment(open));
        final StoreOrder order = new StoreOrder();
        order.setOrderId(UUID.randomUUID().toString());
        order.setOrgId(org.getId().getValue());
        order.setBuyerId(me.getId());
        order.setCreatedAt(LocalDateTime.now());
        Assert.assertTrue(dao.createStoreOrder(order));

        final PersonInventory inventory = removal.inventory(me.getId());
        Assert.assertNotNull(finding(inventory, "LOGIN"));
        Assert.assertNotNull(finding(inventory, "PICTURE"));
        Assert.assertEquals(finding(inventory, "ORG_ADMIN:" + org.getId().getValue()).getFate(), Fate.DELETE,
                "not the only admin");
        Assert.assertEquals(finding(inventory, "CHAT_MEMBERSHIPS").getFate(), Fate.DELETE);
        Assert.assertEquals(finding(inventory, "PERSON_DATA").getFate(), Fate.DELETE);
        Assert.assertEquals(finding(inventory, "CREATED").getFate(), Fate.KEEP, "matched by address");
        Assert.assertEquals(finding(inventory, "PAYMENT_OPEN:" + open.getPaymentId()).getCheck(), Check.PAYMENT);
        Assert.assertEquals(finding(inventory, "STORE_ORDERS").getFate(), Fate.KEEP);
        final PersonInventory merge = removal.mergeInventory(me.getId(), other.getId());
        Assert.assertTrue(merge.isBlocked(), "a payment in flight refuses a merge too");
        Assert.assertFalse(removal.merge(me.getId(), other.getId(), new MergePlan(null, null), "merge",
                actor(other)).isOk());
        Assert.assertTrue(merge.getDiffs().stream().anyMatch(diff -> diff.getField().equals("passport")
                && diff.getDuplicateValue().equals("X123, USA")));
        Assert.assertEquals(finding(merge, "STORE_ORDERS").getDefaultChoice(), PersonRemovalCommands.MOVE);
    }

    @Test
    public void aStoreFailureIsReportedAndAlarmed() throws IOException {
        final Person me = saved("Failing");
        final Person keeper = saved("Keeper");
        final DAO failing = Mockito.spy(dao);
        Mockito.doReturn(Boolean.FALSE).when(failing).savePerson(Mockito.argThat(saved -> saved != null
                && saved.getDeleted() != null));
        final PhotoChatCommands photoChat = new PhotoChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        final OrgCommands orgs = TenancyFixtures.asSiteAdmin();
        final PersonRemovalCommands broken = new PersonRemovalCommands(() -> orgs, () -> chat, () -> photoChat,
                () -> profilePhotos, TokenService::getInstance) {
            @Override
            protected DAO dao() {
                return failing;
            }
        };
        Assert.assertFalse(broken.remove(me.getId(), "delete", actor(keeper)).isOk(), "the row did not save");
        Assert.assertFalse(broken.merge(me.getId(), keeper.getId(), new MergePlan(null, null), "merge",
                actor(keeper)).isOk());
        final PersonRemovalCommands unsure = new PersonRemovalCommands(PersonRemovalCommandsTest::noCaller,
                () -> chat, () -> photoChat, () -> profilePhotos, TokenService::getInstance);
        Assert.assertFalse(unsure.canRemove(me.getId()), "a reach that cannot be decided is a no");
        Assert.assertEquals(PersonRemovalCommands.balancesByOrg(List.of()).size(), 0);
    }

    // ------------------------------------------------------------------ helpers

    private static OrgCommands noCaller() {
        throw new IllegalStateException("no caller");
    }

    static Finding finding(final PersonInventory inventory, final String key) {
        final Finding found = inventory.finding(key);
        Assert.assertNotNull(found, key + " in " + inventory.getFindings().stream().map(Finding::getKey).toList());
        return found;
    }
}
