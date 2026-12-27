package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.model.Address;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PrivacySettings;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The People page's own answers: a card never carries an address its viewer is not shown, a panel opens only for
 * somebody on the trip's roster, and "travels with" and "flies from" say no more than the roster and the viewer's
 * own flights already do.
 */
public class TripPeopleCommandsTest {

    private static final String TRIP_ID = "11111111-2222-3333-4444-555555555555";

    private Person viewer;
    private Person peer;
    private Person director;
    private Person coordinator;
    private Person stranger;
    private Trip trip;
    private PersonCommands people;
    private Map<Person.Id, Family> families;
    private Map<String, String> photos;
    private TripPeopleCommands commands;

    @BeforeMethod
    public void setUp() {
        viewer = person("Vera", "Viewer", "vera@example.com");
        peer = person("Pat", "Peer", "pat@example.com");
        director = person("Dom", "Director", "dom@example.com");
        coordinator = person("Cora", "Coordinator", "cora@example.com");
        stranger = person("Sam", "Stranger", "sam@example.com");
        trip = Trip.builder().id(TRIP_ID)
                .people(List.of(viewer.getId(), peer.getId(), director.getId(), coordinator.getId())).build();
        trip.addDirectorId(director.getId());
        trip.addFacilitatorId(coordinator.getId());
        people = Mockito.mock(PersonCommands.class);
        Mockito.when(people.getPerson(Mockito.any())).thenAnswer(call -> new Person());
        for (final Person known : List.of(viewer, peer, director, coordinator, stranger)) {
            Mockito.when(people.getPerson(known.getId())).thenReturn(known);
        }
        Mockito.when(people.getCurrentPerson()).thenReturn(viewer);
        Mockito.when(people.contactEmail(Mockito.any())).thenReturn("");
        families = new HashMap<>();
        photos = new HashMap<>();
        commands = new TripPeopleCommands(() -> people, person -> families.get(person.getId()), photos::get,
                code -> code + ", listed");
    }

    private static Person person(final String first, final String last, final String email) {
        return Person.builder().first(first).last(last).email(email).cell("(503) 555-0100").build();
    }

    private static void hideEmail(final Person person) {
        person.getPrivacy().setEmail(PrivacySettings.Visibility.PRIVATE);
    }

    private Family familyOf(final Person... members) {
        final Family family = new Family(null, List.of(members).stream().map(Person::getId).toList(), List.of(),
                null, null, 0L);
        for (final Person member : members) {
            member.setFamilyId(family.getId());
            families.put(member.getId(), family);
        }
        return family;
    }

    private TripEvent flight(final String id, final String from, final int day, final Person... on) {
        final TripEvent event = new TripEvent(id, TripEvent.Type.FLIGHT, "Flight " + id, "",
                LocalDateTime.of(2027, 5, day, 8, 0), null, null, null);
        if (from != null) {
            event.setDetails(new HashMap<>(Map.of(TripEvent.Detail.FROM.key(), from)));
        }
        for (final Person person : on) {
            event.getParticipants().add(person.getId());
        }
        trip.getTripEvents().add(event);
        return event;
    }

    // ------------------------------------------------------------------ cards

    @Test
    public void aCardNamesThePersonAndTheirRoleAndCarriesNoContactValue() {
        final TripPeopleCommands.Card card = commands.card(trip, director, false);
        Assert.assertEquals(card.id(), director.getId().getValue());
        Assert.assertEquals(card.name(), "Dom Director");
        Assert.assertEquals(card.preferred(), "Dom");
        Assert.assertEquals(card.last(), "Director");
        Assert.assertEquals(card.initials(), "DD");
        Assert.assertEquals(card.roleKey(), TripPeopleCommands.ROLE_DIRECTOR);
        Assert.assertTrue(card.leader());
        Assert.assertNull(card.tagKey());
        Assert.assertFalse(card.mine());
        Assert.assertNull(card.photoUrl());
        Assert.assertFalse(card.toString().contains("555-0100"), "a card holds no cell: " + card);
    }

    @Test
    public void aGravatarIsAskedForOnlyWhereTheAddressIsShownPlainly() {
        Assert.assertEquals(commands.card(trip, peer, false).gravatarEmail(), "pat@example.com");
        hideEmail(peer);
        Assert.assertNull(commands.card(trip, peer, false).gravatarEmail(), "hidden from a fellow traveler");
        Assert.assertNull(commands.card(trip, peer, true).gravatarEmail(),
                "and masked for an admin: the page asks only on SHOW, as it always did");
        Assert.assertFalse(commands.card(trip, peer, true).toString().contains("pat@example.com"));
    }

    @Test
    public void aProfilePictureReplacesTheGravatarAndNoAddressMeansNone() {
        photos.put(peer.getId().getValue(), "/profile-photos/pat.jpg");
        final TripPeopleCommands.Card pictured = commands.card(trip, peer, false);
        Assert.assertEquals(pictured.photoUrl(), "/profile-photos/pat.jpg");
        Assert.assertNull(pictured.gravatarEmail());
        final Person noAddress = person("Lucy", "Child", null);
        Assert.assertNull(commands.card(trip, noAddress, false).gravatarEmail());
    }

    @Test
    public void theViewerAndTheirOwnPeopleAreTagged() {
        final Person child = person("Lucy", "Viewer", null);
        final Person spouse = person("Ken", "Viewer", "ken@example.com");
        viewer.getManagedUsers().add(child.getId());
        familyOf(viewer, spouse);
        final List<TripPeopleCommands.Card> cards = commands.cards(trip, List.of(viewer, child, spouse, peer), false);
        Assert.assertEquals(cards.get(0).tagKey(), TripPeopleCommands.TAG_YOU);
        Assert.assertEquals(cards.get(1).tagKey(), TripPeopleCommands.TAG_FAMILY, "someone the viewer manages");
        Assert.assertEquals(cards.get(2).tagKey(), TripPeopleCommands.TAG_FAMILY, "a member of the same family");
        Assert.assertNull(cards.get(3).tagKey());
        Assert.assertEquals(cards.stream().filter(TripPeopleCommands.Card::mine).count(), 3L);
    }

    @Test
    public void cardsOfNothingAreEmpty() {
        Assert.assertTrue(commands.cards(null, List.of(peer), false).isEmpty());
        Assert.assertTrue(commands.cards(trip, null, false).isEmpty());
        Assert.assertNull(commands.card(null, peer, false));
        Assert.assertNull(commands.card(trip, null, false));
    }

    @Test
    public void initialsTakeTheFirstLetterOfEachNameAndSurviveAMissingOne() {
        Assert.assertEquals(commands.initials(person("ana", "marić", null)), "AM");
        Assert.assertEquals(commands.initials(person("Cher", null, null)), "C");
        Assert.assertEquals(commands.initials(person(" ", " ", null)), "");
        Assert.assertEquals(commands.initials(null), "");
        Assert.assertEquals(commands.initials(person("Mary", "Van Dyke", null)), "MD",
                "the first and the last word, as a person card on the trip's own page reads");
        Assert.assertEquals(commands.initials(person("\uD83D\uDE00ana", "\uD83D\uDE00b", null)),
                "\uD83D\uDE00\uD83D\uDE00", "a letter is a whole code point");
    }

    // ------------------------------------------------------------------ leaders

    @Test
    public void leadersAreThePickedStaffOnTheRosterEachOnce() {
        trip.addFacilitatorId(director.getId());
        trip.addDirectorId(stranger.getId());
        Assert.assertEquals(commands.leaderIds(trip), List.of(director.getId(), coordinator.getId()),
                "directors first; staff with no roster seat are left out");
        Assert.assertEquals(commands.leaderCount(trip), 2);
        Assert.assertEquals(commands.roleKey(trip, director.getId()), TripPeopleCommands.ROLE_DIRECTOR,
                "a director who also coordinates reads as the director");
        Assert.assertEquals(commands.roleKey(trip, coordinator.getId()), TripPeopleCommands.ROLE_COORDINATOR);
        Assert.assertNull(commands.roleKey(trip, peer.getId()));
        Assert.assertNull(commands.roleKey(trip, stranger.getId()), "named as staff, but not on the roster");
        Assert.assertNull(commands.roleKey(null, peer.getId()));
        Assert.assertNull(commands.roleKey(trip, null));
    }

    @Test
    public void aTripWithNoPickedStaffHasNoLeaders() {
        final Trip plain = Trip.builder().id(TRIP_ID).people(List.of(viewer.getId())).build();
        Assert.assertTrue(commands.leaderIds(plain).isEmpty());
        Assert.assertEquals(commands.leaderCount(null), 0);
        Assert.assertNull(commands.roleKey(plain, viewer.getId()));
    }

    @Test
    public void leadersArePinnedOnlyWhenTheListAsksForASearch() {
        final List<TripPeopleCommands.Card> pinned = commands.pinnedLeaders(trip, PeopleResult.NEEDS_QUERY, false);
        Assert.assertEquals(pinned.stream().map(TripPeopleCommands.Card::name).toList(),
                List.of("Cora Coordinator", "Dom Director"), "in name order");
        Assert.assertTrue(commands.pinnedLeaders(trip, PeopleResult.TOO_SHORT, false).isEmpty());
        Assert.assertTrue(commands.pinnedLeaders(trip, PeopleResult.NONE, false).isEmpty());
        Assert.assertTrue(commands.pinnedLeaders(trip, new PeopleResult(List.of(peer), false, false), false)
                .isEmpty(), "a search lists its own matches");
        Assert.assertTrue(commands.pinnedLeaders(trip, null, false).isEmpty());
        Assert.assertTrue(commands.pinnedLeaders(null, PeopleResult.NEEDS_QUERY, false).isEmpty());
    }

    @Test
    public void aPinnedLeaderWhoseRecordIsGoneIsLeftOut() {
        final Person.Id gone = Person.Id.from("gone-leader");
        trip.getPeople().add(gone);
        trip.addDirectorId(gone);
        Assert.assertEquals(commands.pinnedLeaders(trip, PeopleResult.NEEDS_QUERY, false).size(), 2);
    }

    @Test
    public void myPeopleCountsTheViewerAndTheirFamilyOnTheRoster() {
        Assert.assertEquals(commands.mineCount(trip), 1, "the viewer alone");
        familyOf(viewer, peer, stranger);
        Assert.assertEquals(commands.mineCount(trip), 2, "a family member off the roster is not counted");
        Assert.assertEquals(commands.mineCount(null), 0);
    }

    // ------------------------------------------------------------------ the panel

    @Test
    public void aPanelOpensOnlyForSomebodyOnThisTripsRoster() {
        final String peerId = peer.getId().getValue();
        Assert.assertEquals(commands.openableId(trip, " " + peerId + " "), peerId);
        Assert.assertSame(commands.opened(trip, peerId), peer);
        Assert.assertEquals(commands.openableId(trip, stranger.getId().getValue()), "", "not on this trip");
        Assert.assertNull(commands.opened(trip, stranger.getId().getValue()));
        Assert.assertEquals(commands.openableId(trip, ""), "");
        Assert.assertEquals(commands.openableId(trip, null), "");
        Assert.assertEquals(commands.openableId(null, peerId), "");
    }

    @Test
    public void aRosterIdThatNamesNobodyOpensNothing() {
        final Person.Id gone = Person.Id.from("gone-traveler");
        trip.getPeople().add(gone);
        Assert.assertNull(commands.opened(trip, gone.getValue()));
        Assert.assertEquals(commands.openableId(trip, gone.getValue()), "");
    }

    @Test
    public void contactIsOnlyWhatIsBothOnFileAndNotRefused() {
        Assert.assertTrue(commands.hasContact(peer, PrivacyView.of(viewer, peer, false)));
        final Person closed = person("Ellie", "Closed", "ellie@example.com");
        closed.getPrivacy().setEmail(PrivacySettings.Visibility.PRIVATE);
        closed.getPrivacy().setCell(PrivacySettings.Visibility.PRIVATE);
        closed.getPrivacy().setCity(PrivacySettings.Visibility.PRIVATE);
        closed.setAddress(new Address("1 Main St", "Portland", "OR", "97201"));
        // As the real bean answers: a person's own valid address, whatever their privacy says.
        Mockito.when(people.contactEmail(closed)).thenReturn("ellie@example.com");
        Assert.assertFalse(commands.hasContact(closed, PrivacyView.of(viewer, closed, false)),
                "everything withheld from a fellow traveler");
        Assert.assertTrue(commands.hasContact(closed, PrivacyView.of(viewer, closed, true)),
                "an admin has the masked values");
        final Person empty = person("Nora", "Nothing", null);
        empty.setCell(null);
        Assert.assertFalse(commands.hasContact(empty, PrivacyView.of(viewer, empty, true)), "nothing on file");
        Mockito.when(people.contactEmail(empty)).thenReturn("mom@example.com");
        Assert.assertTrue(commands.hasContact(empty, PrivacyView.of(viewer, empty, false)),
                "a family manager's address stands in");
        Assert.assertFalse(commands.hasContact(null, PrivacyView.of(viewer, peer, false)));
        Assert.assertFalse(commands.hasContact(peer, null));
        Assert.assertTrue(commands.shows(PrivacyView.State.MASK, "x"));
        Assert.assertFalse(commands.shows(PrivacyView.State.HIDE, "x"), "withheld");
        Assert.assertFalse(commands.shows(PrivacyView.State.SHOW, " "), "nothing on file");
        Assert.assertFalse(commands.shows(null, "x"));
    }

    @Test
    public void aCityOrAStreetAloneIsContactToo() {
        final Person cityOnly = person("Cy", "City", null);
        cityOnly.setCell(null);
        cityOnly.setAddress(new Address(null, "Bend", null, null));
        Assert.assertTrue(commands.hasContact(cityOnly, PrivacyView.of(viewer, cityOnly, false)));
        final Person stateOnly = person("Stu", "State", null);
        stateOnly.setCell(null);
        stateOnly.setAddress(new Address(null, null, "OR", null));
        Assert.assertTrue(commands.hasContact(stateOnly, PrivacyView.of(viewer, stateOnly, false)));
        final Person streetOnly = person("Sue", "Street", null);
        streetOnly.setCell(null);
        streetOnly.setAddress(new Address("9 Elm St", null, null, null));
        Assert.assertTrue(commands.hasContact(streetOnly, PrivacyView.of(streetOnly, streetOnly, false)));
        final Person zipOnly = person("Zed", "Zip", null);
        zipOnly.setCell(null);
        zipOnly.setAddress(new Address(null, null, null, "97201"));
        Assert.assertTrue(commands.hasContact(zipOnly, PrivacyView.of(zipOnly, zipOnly, false)));
    }

    @Test
    public void travelsWithNamesOnlyFamilyOnThisTrip() {
        Assert.assertEquals(commands.travelsWith(trip, peer), "", "no family");
        familyOf(peer, viewer, director, stranger);
        Assert.assertEquals(commands.travelsWith(trip, peer), "Dom Director, Vera Viewer",
                "the family on the roster, in name order, without the person or the member who stayed home");
        Assert.assertEquals(commands.travelsWith(null, peer), "");
        Assert.assertEquals(commands.travelsWith(trip, null), "");
    }

    @Test
    public void aFamilyRowThatIsGoneOrHoldsAGoneMemberSaysNothingWrong() {
        peer.setFamilyId(Family.Id.newInstance());
        Assert.assertEquals(commands.travelsWith(trip, peer), "", "the family row could not be read");
        final Person.Id gone = Person.Id.from("gone-member");
        trip.getPeople().add(gone);
        final Family family = familyOf(peer, viewer);
        family.getMemberIds().add(gone);
        Assert.assertEquals(commands.travelsWith(trip, peer), "Vera Viewer");
    }

    @Test
    public void aFellowTravelerLearnsOnlyOfAFlightTheyAreOnThemselves() {
        flight("solo", "PDX", 1, peer);
        flight("shared", "SEA", 2, peer, viewer);
        final TripPeopleCommands.Flight seen = commands.flight(trip, peer, null);
        Assert.assertEquals(seen.from(), "SEA, listed", "the leg the viewer is not on stays out");
        Assert.assertTrue(seen.shared());
        Assert.assertNull(commands.flight(trip, director, " "), "no flight in common, nothing said");
    }

    @Test
    public void whoeverMayOpenTheItineraryGetsThePersonsFirstFlight() {
        flight("later", "SEA", 2, peer, viewer);
        flight("first", " PDX ", 1, peer);
        final TripPeopleCommands.Flight seen = commands.flight(trip, peer, "/trip/itinerary.jsf");
        Assert.assertEquals(seen.from(), "PDX, listed");
        Assert.assertFalse(seen.shared(), "the viewer is not on that leg");
        final TripPeopleCommands.Flight own = commands.flight(trip, viewer, "/trip/itinerary.jsf");
        Assert.assertEquals(own.from(), "SEA, listed");
        Assert.assertFalse(own.shared(), "your own flight is not shared with yourself");
    }

    @Test
    public void onlyAFlightThatNamesItsAirportCounts() {
        flight("typed", null, 1, peer, viewer);
        flight("blank", " ", 2, peer, viewer);
        final TripEvent bus = flight("bus", "ZAG", 3, peer, viewer);
        bus.setType(TripEvent.Type.GROUND);
        Assert.assertNull(commands.flight(trip, peer, "/trip/itinerary.jsf"));
        Assert.assertNull(commands.flight(null, peer, "/trip/itinerary.jsf"));
        Assert.assertNull(commands.flight(trip, null, "/trip/itinerary.jsf"));
    }

    // ------------------------------------------------------------------ links

    @Test
    public void phoneLinksKeepTheDigitsAndALeadingPlus() {
        Assert.assertEquals(commands.telHref("(503) 555-0108"), "tel:5035550108");
        Assert.assertEquals(commands.smsHref(" +385 91 555 0108 "), "sms:+385915550108");
        Assert.assertNull(commands.telHref("call me"));
        Assert.assertNull(commands.smsHref(null));
    }

    @Test
    public void aMailLinkTakesOneAddressOrAList() {
        Assert.assertEquals(commands.mailtoHref("pat@example.com"), "mailto:pat@example.com");
        Assert.assertEquals(commands.mailtoHref("mom@example.com, dad@example.com"),
                "mailto:mom@example.com,dad@example.com");
        Assert.assertNull(commands.mailtoHref(" "));
        Assert.assertNull(commands.mailtoHref(null));
    }
}
