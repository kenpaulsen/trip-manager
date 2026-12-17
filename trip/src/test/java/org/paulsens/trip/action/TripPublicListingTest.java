package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.dynamo.FakeData.FAKE2_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.FAKE_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.PUB_EN_1_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.PUB_EN_2_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.PUB_ES_1_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.PUB_EXT_1_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.PUB_HIDDEN_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.PUB_PAST_30D_TRIP_ID;
import static org.paulsens.trip.dynamo.FakeData.PUB_PAST_3D_TRIP_ID;

/**
 * The landing-page listing rules, against the FakeData seeds. Assertions are by membership, not exact
 * counts: the suite shares one local store and other tests seed trips of their own.
 */
public class TripPublicListingTest {

    private final TripCommands trip = new TripCommands();

    @BeforeClass
    public void warmUp() {
        DAO.getInstance();
        // Other tests in the shared suite clear caches (which, locally, IS the store) -- re-seed.
        FakeData.addFakeData();
    }

    private static List<String> ids(final List<Trip> trips) {
        return trips.stream().map(Trip::getId).toList();
    }

    @Test
    public void publicTripsFollowTheListingRules() {
        final List<Trip> listed = trip.getPublicTrips();
        final List<String> ids = ids(listed);
        Assert.assertTrue(ids.containsAll(List.of(PUB_EN_1_TRIP_ID, PUB_EN_2_TRIP_ID, PUB_ES_1_TRIP_ID,
                PUB_EXT_1_TRIP_ID, PUB_PAST_3D_TRIP_ID, FAKE2_TRIP_ID)),
                "all public in-window seeds should list: " + ids);
        Assert.assertFalse(ids.contains(FAKE_TRIP_ID), "not open to the public");
        Assert.assertFalse(ids.contains(PUB_HIDDEN_TRIP_ID), "not open to the public");
        Assert.assertFalse(ids.contains(PUB_PAST_30D_TRIP_ID), "ended past the 7-day window");
        for (final Trip listedTrip : listed) {
            Assert.assertTrue(Boolean.TRUE.equals(listedTrip.getOpenToPublic()));
        }
        // Sorted by start date.
        Assert.assertTrue(ids.indexOf(PUB_PAST_3D_TRIP_ID) < ids.indexOf(PUB_EN_1_TRIP_ID));
        Assert.assertTrue(ids.indexOf(PUB_EN_1_TRIP_ID) < ids.indexOf(PUB_EN_2_TRIP_ID));
    }

    /**
     * A page render reads the public list ONCE: the sidebar asks for it for its languages, twice per language and
     * for its countdown cards, and each ask was a trip-index read plus a resolve of every listed trip. A trip save
     * forgets it, so a save made while the page renders is still seen.
     */
    @Test
    public void aRenderReadsThePublicListOnceAndASaveForgetsIt() {
        final Map<String, Object> request = new HashMap<>();
        final TripCommands rendering = new TripCommands(() -> null, TestCallers::siteAdmin, row -> true,
                TripCommands.DAO_LEDGER_READS, () -> request);

        Assert.assertTrue(ids(rendering.getPublicTrips()).contains(PUB_EN_1_TRIP_ID));
        Assert.assertTrue(request.containsKey(TripCommands.PUBLIC_TRIPS_MEMO));
        request.put(TripCommands.PUBLIC_TRIPS_MEMO, List.of());
        Assert.assertTrue(rendering.getPublicTripLanguages().isEmpty(), "the languages read the memo");
        Assert.assertTrue(rendering.getPublicCfpwTrips("English").isEmpty(), "the sidebar lists read the memo");
        Assert.assertTrue(rendering.getCountdownTrips(30).isEmpty(), "the countdown cards read the memo");

        rendering.saveTrip(Trip.builder().id("memo-" + System.nanoTime()).title("Unsaved").build());
        Assert.assertFalse(request.containsKey(TripCommands.PUBLIC_TRIPS_MEMO), "a save forgets it");
        Assert.assertTrue(ids(rendering.getPublicTrips()).contains(PUB_EN_1_TRIP_ID));
        // Outside a render (and outside Faces altogether) nothing is memoized: every ask reads.
        Assert.assertTrue(ids(trip.getPublicTrips()).contains(PUB_EN_1_TRIP_ID));
    }

    @Test
    public void languageGroupingFoldsNullIntoEnglish() {
        final List<String> english = ids(trip.getPublicTrips("English"));
        Assert.assertTrue(
                english.containsAll(List.of(PUB_EN_1_TRIP_ID, PUB_EN_2_TRIP_ID, PUB_EXT_1_TRIP_ID, FAKE2_TRIP_ID)),
                "the Summer Demo seed has no language and must fold into English: " + english);
        Assert.assertFalse(english.contains(PUB_ES_1_TRIP_ID));

        final List<String> spanish = ids(trip.getPublicTrips("Spanish"));
        Assert.assertTrue(spanish.contains(PUB_ES_1_TRIP_ID));
        Assert.assertFalse(spanish.contains(PUB_EN_1_TRIP_ID));

        // Garbage input folds to English rather than erroring a public page.
        Assert.assertEquals(ids(trip.getPublicTrips("Klingon")), english);
        Assert.assertEquals(ids(trip.getPublicTrips(null)), english);
    }

    @Test
    public void languagesPresentDriveTheSections() {
        final List<Language> languages = trip.getPublicTripLanguages();
        Assert.assertTrue(languages.containsAll(List.of(Language.English, Language.Spanish)));
        Assert.assertEquals(languages.get(0), Language.English, "declaration order is display order");
    }

    @Test
    public void sidebarListsOnlyCfpwTrips() {
        final List<String> english = ids(trip.getPublicCfpwTrips("English"));
        Assert.assertTrue(english.containsAll(List.of(PUB_EN_1_TRIP_ID, PUB_EN_2_TRIP_ID, PUB_PAST_3D_TRIP_ID)),
                "" + english);
        Assert.assertFalse(english.contains(PUB_EXT_1_TRIP_ID), "external provider");
        // Fake2 has the CFPW orgId and NO provider string -- the shape of every legacy production row.
        // Recognition keys on the org, so it lists; only org-less rows fall back to the provider compare.
        Assert.assertTrue(english.contains(FAKE2_TRIP_ID), "org-owned trip lists regardless of provider");
    }

    @Test
    public void theCountdownKeepsATripThroughItsStartDayAndOneDayOfClockSlack() {
        // 2026-09-20: the Holy Angels card vanished at 5 PM Pacific the day BEFORE the trip -- isAfter(now)
        // on a UTC clock. The rule now: a start-day trip stays (the browser shows "0 days until"), so does
        // one that started yesterday by the server's calendar (a viewer west of UTC is still on the start
        // day; the browser hides the card once its local count is negative), and two days ago is gone.
        final String today = countdownTrip("today", LocalDateTime.now().toLocalDate().atStartOfDay());
        final String yesterday = countdownTrip("yesterday",
                LocalDateTime.now().minusDays(1).toLocalDate().atStartOfDay());
        final String twoDaysAgo = countdownTrip("2d",
                LocalDateTime.now().minusDays(2).toLocalDate().atStartOfDay());
        final List<String> countdown = ids(trip.getCountdownTrips(60));
        Assert.assertTrue(countdown.contains(today), "the day of the trip counts down (0): " + countdown);
        Assert.assertTrue(countdown.contains(yesterday),
                "one server day of slack for viewers behind UTC: " + countdown);
        Assert.assertFalse(countdown.contains(twoDaysAgo), "well underway: " + countdown);
        // The slack trip is carried by the soon-window, not as its language's "next": the real next English
        // trip keeps its card.
        Assert.assertTrue(countdown.contains(PUB_EN_1_TRIP_ID),
                "the next English trip still counts down: " + countdown);
    }

    private String countdownTrip(final String tag, final LocalDateTime start) {
        final Trip made = Trip.builder()
                .id("countdown-" + tag + "-" + System.nanoTime())
                .title("Countdown " + tag)
                .openToPublic(true)
                .provider("CFPW")
                .orgId(FakeData.CFPW_ORG_ID)
                .language(Language.English)
                .startDate(start)
                .endDate(start.plusDays(10))
                .people(new java.util.ArrayList<>())
                .build();
        Assert.assertTrue(trip.saveTrip(made));
        return made.getId();
    }

    @Test
    public void countdownsAreNextPerLanguagePlusSoon() {
        final List<String> countdown = ids(trip.getCountdownTrips(60));
        Assert.assertTrue(countdown.contains(PUB_EN_1_TRIP_ID), "next English AND within 60 days: " + countdown);
        Assert.assertTrue(countdown.contains(PUB_ES_1_TRIP_ID),
                "next Spanish even though it starts beyond 60 days: " + countdown);
        Assert.assertFalse(countdown.contains(PUB_EN_2_TRIP_ID),
                "neither next-of-language nor within 60 days: " + countdown);
        Assert.assertFalse(countdown.contains(PUB_PAST_3D_TRIP_ID), "already started");
    }

    @Test
    public void languagesForTheEditorMenu() {
        Assert.assertEquals(trip.getLanguages(), List.of(Language.values()));
    }

    @Test
    public void theEditorOffersANewerLanguageOnlyWhereItsSiteDoesOrTheTripHasIt() {
        final Trip english = Trip.builder().id("lang-en").title("English").language(Language.English).build();
        Assert.assertEquals(trip.languagesFor(english), List.of(Language.English, Language.Spanish),
                "a site offering English alone: the two languages every build reads");
        final Trip croatian = Trip.builder().id("lang-hr").title("Croatian").language(Language.Croatian).build();
        Assert.assertEquals(trip.languagesFor(croatian), List.of(Language.values()), "the trip's own is kept");
        Assert.assertEquals(trip.languagesFor(null), List.of(Language.English, Language.Spanish));
    }

    @Test
    public void registrationChipHelpers() {
        final RegistrationCommands reg = new RegistrationCommands();
        // Anonymous and unregistered viewers see the call to action; nulls never throw on a public page.
        Assert.assertFalse(reg.isChipRegistered(PUB_EN_1_TRIP_ID, null));
        Assert.assertFalse(reg.isChipRegistered(null, Person.Id.from("u1")));
        final Person.Id visitor = Person.Id.from("chip-test");
        Assert.assertFalse(reg.isChipRegistered(PUB_EN_1_TRIP_ID, visitor));

        // A confirmed registration shows its own status and flips the styling flag.
        final Registration confirmed =
                reg.createRegistration(PUB_EN_1_TRIP_ID, visitor).withStatus(Registration.Status.CONFIRMED);
        Assert.assertTrue(reg.saveRegistration(confirmed));
        Assert.assertTrue(reg.isChipRegistered(PUB_EN_1_TRIP_ID, visitor));
    }
}
