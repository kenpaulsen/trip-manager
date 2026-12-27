package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.RemovalFixtures.join;
import static org.paulsens.trip.action.RemovalFixtures.saved;
import static org.paulsens.trip.action.RemovalFixtures.savedOrg;
import static org.paulsens.trip.action.RemovalFixtures.savedTrip;
import static org.paulsens.trip.action.RemovalFixtures.setFamily;

/**
 * A person's own standing in a trip's chat, the part of {@code ChatCommands.isTripMember} that was split out so a
 * person merge can ask it about someone who is not the caller. Every case is asked both ways: the split must not
 * have changed what {@code isTripMember} answers for anybody.
 */
public class ChatStandingTest {

    private DAO dao;
    private ChatCommands chat;
    private Organization org;
    private Person traveler;
    private Trip trip;

    @BeforeMethod
    public void setUp() throws IOException {
        dao = DAO.getInstance();
        chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));
        org = savedOrg("Standing", null, null);
        traveler = member("Traveler");
        trip = savedTrip("Standing trip", 30, 40, org, traveler);
    }

    private Person member(final String first) throws IOException {
        final Person person = saved(first);
        join(person, org);
        return person;
    }

    /** Someone in the traveler's family, which the traveler manages: neither on the trip nor managing anyone. */
    private Person relativeOfTheTraveler() throws IOException {
        final Person relative = member("Relative");
        final Family family = new Family(null, new ArrayList<>(List.of(relative.getId(), traveler.getId())),
                new ArrayList<>(List.of(traveler.getId())), traveler.getId(), LocalDateTime.now(), 0L);
        Assert.assertTrue(dao.saveFamily(family));
        setFamily(relative, family);
        setFamily(traveler, family);
        return relative;
    }

    private boolean own(final Person person) {
        return ChatStanding.own(trip.getId(), trip.getPeople(), person.getId(),
                dao.getPerson(person.getId(), Cached.NO).orElseThrow());
    }

    private void grantTripView(final Person.Id holder) throws IOException {
        Assert.assertTrue(dao.savePrivilege(new Privilege(Privilege.idFor(PrivilegeCommands.TRIP_VIEW, trip.getId()),
                "test", new ArrayList<>(List.of(holder)))));
    }

    @Test
    public void aPlaceOnTheRosterIsStanding() {
        Assert.assertTrue(own(traveler));
        Assert.assertTrue(chat.isTripMember(trip.getId(), traveler.getId()));
    }

    @Test
    public void theTripsViewPrivilegeIsStanding() throws IOException {
        final Person viewer = member("Viewer");
        Assert.assertFalse(own(viewer), "test setup: nothing yet");
        grantTripView(viewer.getId());

        Assert.assertTrue(own(viewer));
        Assert.assertTrue(chat.isTripMember(trip.getId(), viewer.getId()));
    }

    @Test
    public void familyOnTheRosterIsStanding() throws IOException {
        final Person relative = relativeOfTheTraveler();

        Assert.assertTrue(own(relative));
        Assert.assertTrue(chat.isTripMember(trip.getId(), relative.getId()));
        Assert.assertFalse(ChatStanding.own(trip.getId(), List.of(), relative.getId(),
                dao.getPerson(relative.getId(), Cached.NO).orElseThrow()),
                "judged on the roster GIVEN: with the traveler taken off it, the family has nobody on the trip");
    }

    /**
     * Standing in the chat is wider than the member pages: a relative who neither travels nor manages a traveler
     * chats, and the Overview refuses them. The chat's back arrow must not send them there (it did, when it was
     * the only way off that page, and they landed on "That trip is not available to you").
     */
    @Test
    public void theBackArrowSendsARelativeWithNoMemberPagesToTheDetailsPage() throws IOException {
        final Person relative = relativeOfTheTraveler();
        Assert.assertTrue(chat.isTripMember(trip.getId(), relative.getId()), "test setup: the chat admits them");
        Assert.assertFalse(new TripCommands().seesMemberPages(trip, relative.getId()),
                "test setup: the member pages do not");

        Assert.assertEquals(chat.exitUrlForTrip(trip.getId(), relative.getId()),
                "/trip/tripDetails.jsf?trip=" + trip.getId());
        Assert.assertEquals(chat.exitUrlForTrip(trip.getId(), traveler.getId()),
                "/trip/overview.jsf?trip=" + trip.getId(), "the traveler, a month before the trip");
        Assert.assertEquals(chat.exitUrlForTrip(trip.getId(), null), "/trip/tripDetails.jsf?trip=" + trip.getId());
    }

    /** Someone not yet moved into a family: the people they manage still count. */
    @Test
    public void managingSomeoneOnTheRosterIsStanding() throws IOException {
        final Person manager = member("Manager");
        final Person stored = dao.getPerson(manager.getId(), Cached.NO).orElseThrow();
        stored.getManagedUsers().add(traveler.getId());
        Assert.assertTrue(dao.savePerson(stored));

        Assert.assertTrue(own(manager));
        Assert.assertTrue(chat.isTripMember(trip.getId(), manager.getId()));
    }

    @Test
    public void nothingOfTheirOwnIsNoStanding() throws IOException {
        final Person stranger = member("Stranger");

        Assert.assertFalse(own(stranger));
        Assert.assertFalse(chat.isTripMember(trip.getId(), stranger.getId()));
    }

    /**
     * What the split is for. A signed-in site admin takes part in every chat, which is about the CALLER, so only
     * {@code isTripMember} says it; a person's own standing does not change with who is asking.
     */
    @Test
    public void aSignedInSiteAdminIsATripMemberAndTheStrangerStillHasNoStanding() throws IOException {
        final Person stranger = member("Stranger");
        Assert.assertFalse(chat.isTripMember(trip.getId(), stranger.getId()), "test setup: nobody is signed in");

        RemovalFixtures.asSignedInAdmin(() -> askedByAnAdmin(stranger));
    }

    private void askedByAnAdmin(final Person stranger) {
        Assert.assertTrue(PersonCommands.getPersonCommands().hasRole("admin"), "test setup: the session role");
        Assert.assertTrue(chat.isTripMember(trip.getId(), stranger.getId()),
                "an administrator's request opens the chat of a trip they are not on");
        Assert.assertFalse(own(stranger), "and the person asked ABOUT has no more standing than before");
    }

    /**
     * The people bean answers an id it cannot find with a blank person under a NEW id. The roster and the
     * privilege name the id that was asked about, so that is what they are checked against, as before the split.
     */
    @Test
    public void anIdThePeopleBeanCannotResolveKeepsItsPrivilege() throws IOException {
        final Person.Id unknown = Person.Id.from(UUID.randomUUID().toString());
        Assert.assertFalse(chat.isTripMember(trip.getId(), unknown));
        grantTripView(unknown);

        Assert.assertTrue(chat.isTripMember(trip.getId(), unknown));
        Assert.assertTrue(ChatStanding.own(trip.getId(), trip.getPeople(), unknown, null), "with no person at all");
    }

    @Test
    public void nothingToAskAboutIsNoStanding() {
        Assert.assertFalse(ChatStanding.own(null, trip.getPeople(), traveler.getId(), traveler));
        Assert.assertFalse(ChatStanding.own(trip.getId(), null, traveler.getId(), traveler));
        Assert.assertFalse(ChatStanding.own(trip.getId(), trip.getPeople(), null, traveler));
        Assert.assertFalse(chat.isTripMember(null, traveler.getId()));
        Assert.assertFalse(chat.isTripMember(trip.getId(), null));
        Assert.assertFalse(chat.isTripMember(UUID.randomUUID().toString(), traveler.getId()), "no such trip");
    }
}
