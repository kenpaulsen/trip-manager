package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.util.PersonNames;
import org.paulsens.trip.util.Util;

/**
 * The trip People page ({@code #{tripPeople}}, {@code trip/tripContacts.xhtml}): the face cards of its grid, the
 * trip's leaders, and the few facts of a person's panel that no other bean answers (who they travel with, where
 * they fly from).
 *
 * <p>What a viewer may SEE of a person is not decided here. The roster and its search stay
 * {@link PersonCommands#contactsSearch}, each contact field stays {@link PrivacyView} through
 * {@code WEB-INF/privacyMask.xhtml}, money stays {@code LedgerCommands.tripAndOrgBalances} and the itinerary link
 * stays {@link SharedItineraryCommands}. A {@link Card} has no field for a contact value at all, apart from the
 * address a gravatar is asked for with, which is set only where {@link PrivacyView} shows that address plainly,
 * so a grid of cards cannot carry what a forgotten {@code rendered=} would have hidden.
 *
 * <p>A separate class because {@code PersonCommands} and {@code TripCommands} sit near the checkstyle size cap.
 */
@Named("tripPeople")
@ApplicationScoped
public class TripPeopleCommands {

    /** A director's chip: the words the trip's own page names the role with. */
    static final String ROLE_DIRECTOR = "common.spiritualDirector";
    /** A coordinator's chip. */
    static final String ROLE_COORDINATOR = "trip.people.coordinator";
    /** The viewer's own card. */
    static final String TAG_YOU = "trip.people.you";
    /** Someone the viewer manages, or who is in the viewer's family. */
    static final String TAG_FAMILY = "trip.people.yourFamily";

    private final Supplier<PersonCommands> peopleSource;
    private final Function<Person, Family> familyOf;
    private final UnaryOperator<String> photoUrlOf;
    private final UnaryOperator<String> airportLabel;

    public TripPeopleCommands() {
        this(PersonCommands::getPersonCommands, TripPeopleCommands::storedFamilyOf,
                TripPeopleCommands::storedPhotoUrlOf, AirportCommands::labelOf);
    }

    /**
     * Test seam: the bean lookups need a CDI container, and the photo store and the airport list need their
     * stores.
     *
     * @param peopleSource the people bean
     * @param familyOf     a person's family, or null for someone in none
     * @param photoUrlOf   a person id's profile picture, or null for someone with none
     * @param airportLabel how a flight's stored From reads
     */
    TripPeopleCommands(final Supplier<PersonCommands> peopleSource, final Function<Person, Family> familyOf,
            final UnaryOperator<String> photoUrlOf, final UnaryOperator<String> airportLabel) {
        this.peopleSource = peopleSource;
        this.familyOf = familyOf;
        this.photoUrlOf = photoUrlOf;
        this.airportLabel = airportLabel;
    }

    private static Family storedFamilyOf(final Person person) {
        return org.paulsens.trip.api.Beans.get(FamilyCommands.class).familyOf(person);
    }

    private static String storedPhotoUrlOf(final String personId) {
        final ProfilePhotos photos = org.paulsens.trip.api.Beans.get(ProfilePhotos.class);
        return photos.hasPhoto(personId) ? photos.getUrl(personId) : null;
    }

    /**
     * One face of the grid: a name, a picture and what the person is on this trip.
     *
     * @param id            the person's id, which opens their panel
     * @param name          "Preferred Last"
     * @param preferred     the name people call them by ("" when none)
     * @param last          the last name ("" when none)
     * @param initials      one or two letters, drawn under the picture and shown when there is none
     * @param photoUrl      the profile picture, or null
     * @param gravatarEmail the address to ask a gravatar for: null when the person has a profile picture, has no
     *                      address, or this viewer is not shown the address plainly
     * @param roleKey       the bundle key of the person's role on the trip's staff, or null
     * @param tagKey        the bundle key of what the person is to the viewer ("You", "Your family"), or null
     * @param leader        whether the person is on the trip's staff
     * @param mine          whether the person is the viewer or one of the viewer's own people
     */
    public record Card(String id, String name, String preferred, String last, String initials, String photoUrl,
            String gravatarEmail, String roleKey, String tagKey, boolean leader, boolean mine) {
    }

    /**
     * Where a person flies from.
     *
     * @param from   the departure airport, as the flight editor shows it
     * @param shared whether the viewer is on that flight too
     */
    public record Flight(String from, boolean shared) {
    }

    // ------------------------------------------------------------------ the grid

    /** The cards of the people a list holds, in its order. */
    public List<Card> cards(final Trip trip, final List<Person> rows, final boolean adminView) {
        if (trip == null || rows == null) {
            return List.of();
        }
        final Person viewer = peopleSource.get().getCurrentPerson();
        return rows.stream().map(person -> cardOf(trip, viewer, person, adminView)).toList();
    }

    /** One person's card, for the head of their panel; null for nobody. */
    public Card card(final Trip trip, final Person person, final boolean adminView) {
        if (trip == null || person == null) {
            return null;
        }
        return cardOf(trip, peopleSource.get().getCurrentPerson(), person, adminView);
    }

    private Card cardOf(final Trip trip, final Person viewer, final Person person, final boolean adminView) {
        final String photoUrl = photoUrlOf.apply(person.getId().getValue());
        final String roleKey = roleKey(trip, person.getId());
        final String tagKey = tagKey(viewer, person);
        return new Card(person.getId().getValue(), PersonNames.display(person), part(person.getPreferredName()),
                part(person.getLast()), initials(person), photoUrl,
                photoUrl == null ? gravatarEmail(viewer, person, adminView) : null, roleKey, tagKey,
                roleKey != null, tagKey != null);
    }

    /**
     * A gravatar's address is fetched from gravatar.com as a hash OF the address by every reader's browser, so it
     * is asked for only where this viewer is shown the address plainly: a hidden one would leak through its hash.
     */
    private static String gravatarEmail(final Person viewer, final Person person, final boolean adminView) {
        final String email = Util.trimToNull(person.getEmail());
        return PrivacyView.of(viewer, person, adminView).getEmail() == PrivacyView.State.SHOW ? email : null;
    }

    /** One or two letters for a face with no picture: the preferred and the last name's first letters. */
    public String initials(final Person person) {
        if (person == null) {
            return "";
        }
        return (firstLetter(person.getPreferredName()) + firstLetter(person.getLast())).toUpperCase(Locale.ROOT);
    }

    private static String firstLetter(final String name) {
        final String trimmed = part(name);
        return trimmed.isEmpty() ? "" : trimmed.substring(0, trimmed.offsetByCodePoints(0, 1));
    }

    private static String part(final String value) {
        return Util.orDefault(Util.trimToNull(value), "");
    }

    // ------------------------------------------------------------------ the trip's leaders

    /**
     * The trip's staff who are on its roster: its directors, then its coordinators, each once. Only PICKED staff
     * are people; a director or a guide the trip names in typed text has no roster seat to show.
     */
    List<Person.Id> leaderIds(final Trip trip) {
        final List<Person.Id> ids = new ArrayList<>();
        if (trip != null) {
            addOnRoster(ids, trip, trip.getDirectorIds());
            addOnRoster(ids, trip, trip.getFacilitatorIds());
        }
        return ids;
    }

    private static void addOnRoster(final List<Person.Id> into, final Trip trip, final List<Person.Id> staff) {
        if (staff == null) {
            return;
        }
        for (final Person.Id id : staff) {
            if (id != null && trip.getPeople().contains(id) && !into.contains(id)) {
                into.add(id);
            }
        }
    }

    /** How many of the trip's staff are on its roster: the "Trip leaders" filter's count. */
    public int leaderCount(final Trip trip) {
        return leaderIds(trip).size();
    }

    /** The bundle key of a person's role on the trip's staff, or null for a traveler. */
    public String roleKey(final Trip trip, final Person.Id personId) {
        if (trip == null || personId == null || !trip.getPeople().contains(personId)) {
            return null;
        }
        if (holds(trip.getDirectorIds(), personId)) {
            return ROLE_DIRECTOR;
        }
        return holds(trip.getFacilitatorIds(), personId) ? ROLE_COORDINATOR : null;
    }

    private static boolean holds(final List<Person.Id> staff, final Person.Id personId) {
        return staff != null && staff.contains(personId);
    }

    /**
     * The leaders to list without a search, on a roster too big to list: the trip's staff are a small fixed set
     * whose names its public page already shows, and they are who a traveler most needs to find. Empty unless
     * the list asked for a search ({@link PeopleResult#needsQuery}); a search answers with its own matches, the
     * leaders among them or not, as for anyone.
     */
    public List<Card> pinnedLeaders(final Trip trip, final PeopleResult result, final boolean adminView) {
        if (trip == null || result == null || !result.needsQuery()) {
            return List.of();
        }
        final PersonCommands people = peopleSource.get();
        return cards(trip, leaderIds(trip).stream()
                .map(people::getPerson)
                .filter(person -> trip.getPeople().contains(person.getId()))
                .sorted(Person.PEOPLE_SORTER)
                .toList(), adminView);
    }

    // ------------------------------------------------------------------ the viewer's own people

    /** What a person is to the viewer: themself, someone they manage or a member of their family; else null. */
    private static String tagKey(final Person viewer, final Person person) {
        if (viewer == null || person == null) {
            return null;
        }
        if (viewer.getId().equals(person.getId())) {
            return TAG_YOU;
        }
        final boolean family = viewer.getFamilyId() != null && viewer.getFamilyId().equals(person.getFamilyId());
        return family || viewer.getManagedUsers().contains(person.getId()) ? TAG_FAMILY : null;
    }

    /** How many people on the roster are the viewer's own, the viewer included: the "My people" filter's count. */
    public int mineCount(final Trip trip) {
        if (trip == null) {
            return 0;
        }
        final PersonCommands people = peopleSource.get();
        final Person viewer = people.getCurrentPerson();
        return (int) trip.getPeople().stream()
                .filter(id -> tagKey(viewer, people.getPerson(id)) != null)
                .count();
    }

    // ------------------------------------------------------------------ a person's panel

    /**
     * The id a panel may open for, as text: {@code idParam} when it names somebody on this trip's roster, else
     * "". The id arrives from the browser, and the panel draws masked values for a trip's admins, so it is
     * checked against the roster here before anything is drawn: an id from another trip opens nothing.
     */
    public String openableId(final Trip trip, final String idParam) {
        final Person person = opened(trip, idParam);
        return person == null ? "" : person.getId().getValue();
    }

    /** The person a panel is open for, or null: {@link #openableId}'s check, answered as the person. */
    public Person opened(final Trip trip, final String idParam) {
        final String wanted = Util.trimToNull(idParam);
        if (trip == null || wanted == null) {
            return null;
        }
        final Person.Id id = Person.Id.from(wanted);
        if (!trip.getPeople().contains(id)) {
            return null;
        }
        // getPerson answers a miss with a blank person under a FRESH id; that is nobody to open.
        final Person person = peopleSource.get().getPerson(id);
        return id.equals(person.getId()) ? person : null;
    }

    /**
     * Whether the page has any way to reach the person to show: a contact value the viewer is not refused
     * ({@link PrivacyView.State#HIDE}) that is also on file, or a family manager's address standing in. False
     * reads the same whether a value is withheld or missing, so nobody learns which.
     */
    public boolean hasContact(final Person person, final PrivacyView view) {
        if (person == null || view == null) {
            return false;
        }
        return shown(view.getEmail(), person.getEmail()) || shown(view.getCell(), person.getCell())
                || shown(view.getStreet(), person.getAddress().getStreet())
                || shown(view.getStreet(), person.getAddress().getZip())
                || shown(view.getCity(), person.getAddress().getCity())
                || shown(view.getCity(), person.getAddress().getState())
                || managerStandsIn(person);
    }

    /**
     * Whether a family manager's address is shown for someone with none of their own, as the page's email row
     * decides it. {@code contactEmail} answers the person's OWN address whatever their privacy says, so asking it
     * alone counted a withheld address as contact: the panel then drew a bare heading for somebody who hid their
     * email and "no contact" for somebody with none, which told the two apart.
     */
    private boolean managerStandsIn(final Person person) {
        return Util.trimToNull(person.getEmail()) == null
                && !Util.orDefault(peopleSource.get().contactEmail(person), "").isBlank();
    }

    /**
     * Whether a panel has a row for one value: the viewer is not refused it and something is on file. The row's
     * label follows this, so a withheld field leaves no empty heading behind to say that it exists; the value
     * itself still goes through {@code WEB-INF/privacyMask.xhtml} with the same verdict.
     */
    public boolean shows(final PrivacyView.State state, final String value) {
        return shown(state, value);
    }

    private static boolean shown(final PrivacyView.State state, final String value) {
        return state != null && state != PrivacyView.State.HIDE && Util.trimToNull(value) != null;
    }

    /**
     * The other members of the person's family who are on this trip too, as "Preferred Last" names in list order,
     * comma separated; "" for someone traveling without family. Never the whole family: a member who is not on
     * the roster is not on this page.
     */
    public String travelsWith(final Trip trip, final Person person) {
        if (trip == null || person == null || person.getFamilyId() == null) {
            return "";
        }
        final Family family = familyOf.apply(person);
        if (family == null) {
            return "";
        }
        final PersonCommands people = peopleSource.get();
        return family.getMemberIds().stream()
                .filter(id -> !id.equals(person.getId()) && trip.getPeople().contains(id))
                .map(people::getPerson)
                .filter(member -> trip.getPeople().contains(member.getId()))
                .sorted(Person.PEOPLE_SORTER)
                .map(PersonNames::display)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.joining(", "));
    }

    /**
     * Where the person flies from: the first flight they are on that names its departure airport. A viewer who
     * may open the person's itinerary gets the person's first such flight. Anyone else gets only a flight they
     * are on THEMSELVES, which tells them nothing their own itinerary does not. Null when there is none: a flight
     * typed as free text names no airport, and its notes are never read apart.
     *
     * @param itineraryUrl the itinerary page this viewer may open for the person, the page's own answer from
     *                     {@link SharedItineraryCommands#itineraryUrl}; null or blank when there is none
     */
    public Flight flight(final Trip trip, final Person person, final String itineraryUrl) {
        if (trip == null || person == null) {
            return null;
        }
        final boolean itineraryVisible = Util.trimToNull(itineraryUrl) != null;
        final Person.Id viewerId = peopleSource.get().getCurrentPerson().getId();
        return trip.getTripEventsForUser(person.getId()).stream()
                .filter(TripPeopleCommands::namesDeparture)
                .filter(event -> itineraryVisible || event.getParticipants().contains(viewerId))
                .min(Comparator.comparing(TripEvent::getStart))
                .map(event -> flightOf(event, person, viewerId))
                .orElse(null);
    }

    private static boolean namesDeparture(final TripEvent event) {
        return event.getType() == TripEvent.Type.FLIGHT
                && Util.trimToNull(event.detail(TripEvent.Detail.FROM)) != null;
    }

    private Flight flightOf(final TripEvent event, final Person person, final Person.Id viewerId) {
        return new Flight(airportLabel.apply(event.detail(TripEvent.Detail.FROM).trim()),
                !person.getId().equals(viewerId) && event.getParticipants().contains(viewerId));
    }

    // ------------------------------------------------------------------ links built from a value on the page

    /** A {@code tel:} link for a cell number as typed, or null when it holds no digit. */
    public String telHref(final String cell) {
        return phoneHref("tel:", cell);
    }

    /** An {@code sms:} link for a cell number as typed, or null when it holds no digit. */
    public String smsHref(final String cell) {
        return phoneHref("sms:", cell);
    }

    // The digits as typed, with a leading plus kept: no country code is guessed for a number typed without one.
    private static String phoneHref(final String scheme, final String cell) {
        final String typed = part(cell);
        final String digits = typed.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            return null;
        }
        return scheme + (typed.startsWith("+") ? "+" : "") + digits;
    }

    /** A {@code mailto:} link for one address or a comma-separated list of them; null for none. */
    public String mailtoHref(final String addresses) {
        final String list = part(addresses).replaceAll("\\s*,\\s*", ",");
        return list.isEmpty() ? null : "mailto:" + list;
    }
}
