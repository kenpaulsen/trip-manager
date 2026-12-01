package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.OptionChoice;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.TemplateKind;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.site.SiteContext;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * The conference page (docs/conference.md): the trip-keyed page key, who may edit it (the trip's managers and its
 * org's content admins), which section types it offers, which site shows it, the schedule and registration views,
 * and seeding its starter sections exactly once.
 */
public class TripPageTest {
    private static final Person.Id MANAGER = Person.Id.from("conf-page-manager");
    private static final Person.Id CFPW_EDITOR = Person.Id.from("conf-page-cfpw-editor");
    private static final Person.Id NOBODY = Person.Id.from("conf-page-nobody");
    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 10, 12, 0);
    private static final SiteContext ACME_SITE = SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID),
            "acme", "acme.localhost");
    private static final SiteContext CFPW_SITE = SiteContext.org(Organization.Id.from(FakeData.CFPW_ORG_ID),
            "cfpw", "cfpw.localhost");

    private final PrivilegeCommands priv = new PrivilegeCommands();
    private DAO dao;
    private Trip conference;
    private Trip other;

    @BeforeClass
    public void seed() throws IOException {
        FakeData.initFakeData();
        FakeData.addFakeData();
        dao = DAO.getInstance();
        conference = conferenceTrip("Page Conference");
        other = conferenceTrip("Other Conference");
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.TRIP_MGR, "conference mgr", conference.getId(),
                List.of(MANAGER)));
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.CONTENT_ADMIN, "cfpw content",
                FakeData.CFPW_ORG_ID, List.of(CFPW_EDITOR)));
    }

    // ------------------------------------------------------------------ the page key

    /** A host trip id of nothing (blank, or only control characters) names no trip, as an absent one does. */
    @Test
    public void aHostTripIdOfNothingNamesNoTrip() {
        assertEquals(TripPageCommands.tripIdFor(null, " trip-1 "), "trip-1");
        assertNull(TripPageCommands.tripIdFor(null, "  "));
        assertNull(TripPageCommands.tripIdFor(null, "\u0001"));
        assertNull(TripPageCommands.tripIdFor(null, null));
    }

    @Test
    public void aTripPageKeyNamesItsTripAndNothingElse() {
        final String id = UUID.randomUUID().toString();
        assertEquals(OrgPageBootstrap.tripPageKey(id), "page:trip:" + id + ":home");
        assertEquals(OrgPageBootstrap.tripOf(OrgPageBootstrap.tripPageKey(id)), id);
        assertEquals(OrgPageBootstrap.tripOf(OrgPageBootstrap.tripPageKey(id, "faq")), id, "sub-pages are reserved");
        assertNull(OrgPageBootstrap.tripOf("page:trip:not-a-uuid:home"));
        assertNull(OrgPageBootstrap.tripOf("page:trip:" + id + ":Bad Name"));
        assertNull(OrgPageBootstrap.tripOf("page:trip:" + id));
        assertNull(OrgPageBootstrap.tripOf(FakeData.PAGE_KEY));
        assertNull(OrgPageBootstrap.tripOf(null));
        assertNull(OrgPageBootstrap.orgOf(OrgPageBootstrap.tripPageKey(id)), "a trip page is no org page");
        assertThrows(IllegalArgumentException.class, () -> OrgPageBootstrap.tripPageKey("trip-1"));
        assertThrows(IllegalArgumentException.class, () -> OrgPageBootstrap.tripPageKey(null));
    }

    @Test
    public void everyReachableTripHasAPageKeyHere() throws Exception {
        final SiteCommands site = new SiteCommands();
        assertEquals(site.tripPageKey(conference.getId()), OrgPageBootstrap.tripPageKey(conference.getId()),
                "a CFPW conference on the shared site");
        assertEquals(site.tripPageKey(FakeData.FAKE_TRIP_ID), OrgPageBootstrap.tripPageKey(FakeData.FAKE_TRIP_ID),
                "every trip has a page, whatever its kind (2026-11)");
        assertNull(site.tripPageKey(UUID.randomUUID().toString()), "no such trip");
        assertNull(site.tripPageKey(" "));
        assertNull(site.tripPageKey(null));
        assertNull(onSite(ACME_SITE, () -> site.tripPageKey(conference.getId())),
                "another tenant's site never shows it");
    }

    // ------------------------------------------------------------------ who edits it

    @Test
    public void theTripsManagersAndItsOrgsContentAdminsEditItsPage() {
        final String page = OrgPageBootstrap.tripPageKey(conference.getId());
        final ContentCommands manager = contentAs(MANAGER);
        assertTrue(manager.canEdit(page, MANAGER), "the trip's Editor Admin edits its page");
        assertTrue(manager.canEditPage(page, MANAGER));
        assertFalse(manager.canEdit(OrgPageBootstrap.tripPageKey(other.getId()), MANAGER), "never another trip's");
        assertFalse(manager.canEdit(FakeData.PAGE_KEY, MANAGER), "never the shared home page");
        assertTrue(manager.saveContent(section(page)), "saves into its own trip's page");
        assertFalse(manager.saveContent(section(OrgPageBootstrap.tripPageKey(other.getId()))));

        // A container on the page: its children (section = the container id) belong to the page too.
        final ContentInstance holder = new ContentInstance(UUID.randomUUID().toString(), page, "Speakers",
                StarterTemplates.PEOPLE_LIST_ID, 1, new HashMap<>(), null, 9, 0, null, "test");
        assertTrue(manager.saveContent(holder));
        assertTrue(manager.canEdit(holder.getId(), MANAGER), "the container's children are the manager's too");

        assertTrue(contentAs(CFPW_EDITOR).canEdit(page, CFPW_EDITOR), "the trip's org's content admin");
        assertFalse(contentAs(NOBODY).canEdit(page, NOBODY));
        assertFalse(contentAs(NOBODY).saveContent(section(page)));
    }

    @Test
    public void theSpeakerPickerOffersOnlyTheTripsOrgMembers() {
        final String page = OrgPageBootstrap.tripPageKey(conference.getId());
        final List<Person> offered = contentAs(MANAGER).completeForContent(page, "");
        assertFalse(offered.isEmpty(), "the CFPW members are offered");
        // org_members is the source of truth (Person.orgIds is only its derived edge).
        final List<Person.Id> members = dao.getOrgMembers(Organization.Id.from(FakeData.CFPW_ORG_ID), Cached.NO)
                .stream().map(org.paulsens.trip.model.OrgMember::getPersonId).toList();
        for (final Person person : offered) {
            assertTrue(members.contains(person.getId()), person.getId() + " is not a CFPW member");
        }
        assertTrue(contentAs(NOBODY).completeForContent(page, "").isEmpty(), "nothing for a non-editor");
    }

    @Test
    public void aTripPageNeverOffersTheTypesThatListOtherTrips() {
        final ContentCommands content = contentAs(MANAGER);
        final List<String> offered = content.getTemplateChoicesFor(OrgPageBootstrap.tripPageKey(conference.getId()))
                .stream().map(ContentTemplate::getId).toList();
        assertTrue(offered.contains(StarterTemplates.TRIP_SCHEDULE_ID));
        assertTrue(offered.contains(StarterTemplates.TRIP_REGISTRATION_ID));
        assertTrue(offered.contains(StarterTemplates.BAND_HERO_ID));
        assertFalse(offered.contains(StarterTemplates.PILGRIMAGES_ID), "a trip listing is about other trips");
        assertTrue(offered.contains(StarterTemplates.PHOTO_ALBUMS_ID), "an event's own album belongs on its page");
        assertTrue(content.getTemplateChoicesFor(FakeData.PAGE_KEY).stream()
                        .anyMatch(t -> t.getKind() == TemplateKind.PROGRAMMATIC
                                && StarterTemplates.PILGRIMAGES_ID.equals(t.getId())),
                "the home page still offers it");
    }

    // ------------------------------------------------------------------ which trip a section shows

    @Test
    public void aSectionShowsItsPickedTripElseItsPagesElseTheHosts() throws Exception {
        final TripPageCommands views = new TripPageCommands(() -> null, () -> NOW);
        final ContentInstance onPage = section(OrgPageBootstrap.tripPageKey(conference.getId()));
        assertEquals(views.tripFor(onPage, null).getId(), conference.getId(), "from the page key");
        final ContentInstance picked = section(FakeData.PAGE_KEY);
        picked.getValues().put(TripPageCommands.PROP_TRIP_ID, other.getId());
        assertEquals(views.tripFor(picked, conference.getId()).getId(), other.getId(), "an explicit pick wins");
        final ContentInstance child = section("some-container-id");
        assertEquals(views.tripFor(child, conference.getId()).getId(), conference.getId(), "else the host's trip");
        assertNull(views.tripFor(child, " "));
        assertNull(views.tripFor(null, null));
        assertNull(onSite(ACME_SITE, () -> views.tripFor(onPage, null)), "never a trip this site does not reach");
    }

    // ------------------------------------------------------------------ the public agenda

    @Test
    public void theAgendaIsTheEventsByDayWithoutLogisticsOrHiddenSessions() {
        final LocalDateTime day1 = LocalDateTime.of(2027, 3, 5, 0, 0);
        final TripEvent hidden = event("Volunteer briefing", day1.withHour(7), null);
        hidden.getDetails().put(TripEvent.Detail.AGENDA_HIDDEN.key(), "true");
        final TripEvent flight = new TripEvent(UUID.randomUUID().toString(), TripEvent.Type.FLIGHT, "SEA -> MCO",
                "", day1.withHour(6), null, null, null);
        final Trip trip = Trip.builder().title("Agenda").tripEvents(List.of(
                event("Keynote", day1.withHour(11), "Main Hall"), event("Opening", day1.withHour(9), "Main Hall"),
                hidden, flight, event("Closing", day1.plusDays(1).withHour(10), null))).build();

        final List<TripPageCommands.AgendaDay> days = new TripPageCommands(() -> null, () -> NOW)
                .publicAgenda(trip);
        assertEquals(days.size(), 2);
        assertEquals(days.get(0).label(), "Friday, March 5");
        assertEquals(days.get(0).items().stream().map(TripPageCommands.AgendaItem::title).toList(),
                List.of("Opening", "Keynote"), "in start order; the flight and the hidden session are not program");
        final TripPageCommands.AgendaItem opening = days.get(0).items().get(0);
        assertTrue(opening.time().contains("9:00") && opening.time().contains("10:00"), opening.time());
        assertEquals(opening.presenter(), "Presenter of Opening");
        assertEquals(opening.location(), "Main Hall");
        assertNull(opening.notes(), "blank notes show nothing");
        assertNull(days.get(1).items().get(0).location());
        assertEquals(new TripPageCommands(() -> null, () -> NOW).publicAgenda(null), List.of());
    }

    @Test
    public void theAgendaIsInTheUnmarkedPagesLanguageNotATripLanguageTheSiteDoesNotOffer() {
        final LocalDateTime day1 = LocalDateTime.of(2027, 3, 5, 0, 0);
        final Trip trip = Trip.builder().title("Agenda").language(Language.Spanish)
                .tripEvents(List.of(event("Opening", day1.withHour(9), null))).build();
        assertEquals(OrgPageBootstrap.pageLanguageOf(trip), Language.English, "the test site offers English only");
        assertEquals(new TripPageCommands(() -> null, () -> NOW).publicAgenda(trip).get(0).label(),
                "Friday, March 5", "the day label matches the English page it sits on");
    }

    @Test
    public void viewsAreComputedOncePerRequest() {
        final Map<String, Object> request = new HashMap<>();
        final TripPageCommands views = new TripPageCommands(() -> request, () -> NOW);
        final Trip trip = Trip.builder().title("Memo").build();
        final List<TripPageCommands.AgendaDay> first = views.publicAgenda(trip);
        assertSame(views.publicAgenda(trip), first, "the request map holds it");
        assertTrue(request.containsKey("conferenceAgenda:" + trip.getId()));
    }

    // ------------------------------------------------------------------ the registration block

    @Test
    public void theRegistrationBlockCountsPlacesAndListsPrices() throws IOException {
        final Trip trip = conferenceTrip("Block Conference");
        trip.setRegLimit(3);
        trip.setRegOptions(List.of(new RegistrationOption(1, "Admission", "", true,
                RegistrationOption.QuestionType.CHOICE, true, List.of(
                        new OptionChoice("full", "Full weekend", 15000L, null, null, null, null),
                        new OptionChoice("kids", "Children", 0L, null, null, null, null),
                        new OptionChoice("gone", "Withdrawn", 999L, null, null, null, Boolean.FALSE))),
                new RegistrationOption(2, "Hidden", "", false, RegistrationOption.QuestionType.CHOICE, false,
                        List.of(new OptionChoice("x", "Secret", 100L, null, null, null, null)))));
        assertTrue(dao.saveTrip(trip));
        register(trip, Registration.Status.CONFIRMED);
        register(trip, Registration.Status.PENDING);
        register(trip, Registration.Status.NOT_REGISTERED);

        final TripPageCommands views = new TripPageCommands(() -> null, () -> NOW);
        final TripPageCommands.RegistrationInfo info = views.registrationInfo(trip);
        assertEquals(info.phase(), TripPageCommands.Phase.OPEN);
        assertEquals(info.taken(), 2, "confirmed and pending hold places; not-registered rows do not");
        assertEquals(info.seatsLeft(), Integer.valueOf(1));
        assertEquals(info.prices().size(), 1, "a hidden question is not advertised");
        assertEquals(info.prices().get(0).choices(), List.of("Full weekend: $150.00", "Children: free"));
        assertEquals(info.registerUrl(), "/trip/joinTrip.jsf?trip=" + trip.getId());
        assertEquals(info.registerLabel(), "Register");
        assertEquals(info.startDateIso(), trip.getStartDateIso());

        trip.setRegLimit(2);
        assertEquals(views.registrationInfo(trip).phase(), TripPageCommands.Phase.FULL);
        trip.setRegLimit(null);
        assertNull(views.registrationInfo(trip).seatsLeft(), "no limit, no count");
        assertEquals(new TripPageCommands(() -> null, () -> trip.getStartDate().plusHours(1))
                .registrationInfo(trip).phase(), TripPageCommands.Phase.CLOSED, "under way");
        assertNull(views.registrationInfo(null));
    }

    /**
     * Priced checkout's registration window shapes the phase on both sides, at the edges CheckoutValidator uses:
     * NOT_OPEN (with its day) until the opening instant, open from it, closed from the closing instant itself.
     * Discover's {@code registration} and the trip cards read this one phase, so they say what the form will do.
     */
    @Test
    public void theCheckoutWindowClosesThePhaseOutsideIt() {
        final LocalDateTime opens = NOW.plusDays(10);
        final LocalDateTime closes = NOW.plusDays(20);
        final Trip trip = Trip.builder().title("Windowed").startDate(NOW.plusDays(40)).endDate(NOW.plusDays(45))
                .build();
        trip.getCheckout().setOn(true);
        trip.getCheckout().setOpensAt(opens);
        trip.getCheckout().setClosesAt(closes);

        assertEquals(phaseAt(trip, opens.minusMinutes(1)), TripPageCommands.Phase.NOT_OPEN, "not open yet");
        assertEquals(phaseAt(trip, NOW), TripPageCommands.Phase.NOT_OPEN);
        final TripPageCommands.RegistrationInfo notOpen = infoAt(trip, opens.minusMinutes(1));
        assertEquals(notOpen.opensOn(), opens.toLocalDate(), "the opening DAY, as stored");
        assertEquals(notOpen.opensDay(), "Wednesday, January 20", "the block's words: weekday, month, day");
        assertEquals(notOpen.opensDate(), "Jan 20", "the card chip's words");
        assertEquals(phaseAt(trip, opens), TripPageCommands.Phase.OPEN, "open at the opening instant");
        assertNull(infoAt(trip, opens).opensOn(), "no opening day once it is open");
        assertNull(infoAt(trip, opens).opensDay());
        assertEquals(phaseAt(trip, closes.minusMinutes(1)), TripPageCommands.Phase.OPEN, "still open");
        assertEquals(phaseAt(trip, closes), TripPageCommands.Phase.CLOSED, "closed at the closing instant");
        assertEquals(phaseAt(trip, closes.plusDays(1)), TripPageCommands.Phase.CLOSED, "closed after it");
        assertNull(infoAt(trip, closes).opensOn(), "a closed window has no opening day");

        trip.setRegLimit(0);
        assertEquals(phaseAt(trip, opens.minusMinutes(1)), TripPageCommands.Phase.NOT_OPEN,
                "before the window it is not open, not full: nobody may register yet");
        assertEquals(phaseAt(trip, closes), TripPageCommands.Phase.CLOSED, "after it, closed, not full");
        assertEquals(phaseAt(trip, opens), TripPageCommands.Phase.FULL);
        trip.setRegLimit(null);

        trip.getCheckout().setOpensAt(null);
        assertEquals(phaseAt(trip, NOW), TripPageCommands.Phase.OPEN, "no opening time: open now");
        trip.getCheckout().setClosesAt(null);
        trip.getCheckout().setOpensAt(opens);
        assertEquals(phaseAt(trip, trip.getStartDate().minusMinutes(1)), TripPageCommands.Phase.OPEN,
                "no closing time: open until the trip starts");
        assertEquals(phaseAt(trip, trip.getStartDate()), TripPageCommands.Phase.CLOSED, "the start still closes");

        // A window opening only after the trip starts: not open until the start, then closed, as checkout says.
        trip.getCheckout().setOpensAt(trip.getStartDate().plusDays(1));
        assertEquals(phaseAt(trip, trip.getStartDate().minusMinutes(1)), TripPageCommands.Phase.NOT_OPEN);
        assertEquals(phaseAt(trip, trip.getStartDate()), TripPageCommands.Phase.CLOSED, "started wins");
    }

    /**
     * The block's countdown follows the trip's START, never the phase: a trip whose checkout window has not opened,
     * or has closed, still counts down to its first day. "Started" is the calendar-day rule of every countdown
     * ({@code TripCommands.notStartedBy}), not the phase's instant: the whole first day still counts down.
     */
    @Test
    public void aWindowedTripThatHasNotStartedStillCountsDown() {
        final Trip trip = Trip.builder().title("Counting").startDate(NOW.plusDays(40)).endDate(NOW.plusDays(45))
                .build();
        trip.getCheckout().setOn(true);
        trip.getCheckout().setOpensAt(NOW.plusDays(10));
        trip.getCheckout().setClosesAt(NOW.plusDays(20));

        final TripPageCommands.RegistrationInfo notOpen = infoAt(trip, NOW);
        assertEquals(notOpen.phase(), TripPageCommands.Phase.NOT_OPEN);
        assertFalse(notOpen.started(), "not open yet, not started: the countdown stays");
        final TripPageCommands.RegistrationInfo open = infoAt(trip, NOW.plusDays(15));
        assertEquals(open.phase(), TripPageCommands.Phase.OPEN);
        assertFalse(open.started());
        final TripPageCommands.RegistrationInfo shut = infoAt(trip, NOW.plusDays(30));
        assertEquals(shut.phase(), TripPageCommands.Phase.CLOSED);
        assertFalse(shut.started(), "the window closed; the trip is still ahead");
        assertFalse(infoAt(trip, trip.getStartDate().minusMinutes(1)).started());
        final TripPageCommands.RegistrationInfo firstDay = infoAt(trip, trip.getStartDate());
        assertEquals(firstDay.phase(), TripPageCommands.Phase.CLOSED, "the phase closes at the start instant");
        assertFalse(firstDay.started(), "but the first day is still a countdown day (calendar-day rule)");
        assertFalse(infoAt(trip, trip.getStartDate().toLocalDate().atTime(23, 59)).started());
        final TripPageCommands.RegistrationInfo dayAfter = infoAt(trip, trip.getStartDate().toLocalDate().plusDays(1)
                .atStartOfDay());
        assertTrue(dayAfter.started(), "started from the day after its first day");
        assertEquals(dayAfter.phase(), TripPageCommands.Phase.CLOSED);
        final Trip undated = Trip.builder().title("Undated").build();
        undated.setStartDate(null);
        assertFalse(infoAt(undated, NOW).started(), "no start date: never started");
    }

    private static TripPageCommands.RegistrationInfo infoAt(final Trip trip, final LocalDateTime now) {
        return new TripPageCommands(() -> null, () -> now).registrationInfo(trip);
    }

    /** The window is checkout's policy: with checkout off, or for an external trip, nothing enforces it. */
    @Test
    public void aWindowNothingEnforcesLeavesThePhaseAlone() {
        final Trip trip = Trip.builder().title("Off").startDate(NOW.plusDays(40)).endDate(NOW.plusDays(45)).build();
        trip.getCheckout().setOpensAt(NOW.plusDays(10));
        trip.getCheckout().setClosesAt(NOW.plusDays(20));
        assertEquals(phaseAt(trip, NOW), TripPageCommands.Phase.OPEN, "checkout off: the free form ignores it");
        assertEquals(phaseAt(trip, NOW.plusDays(30)), TripPageCommands.Phase.OPEN);

        final Trip external = Trip.builder().title("Elsewhere").nonHostedTripUrl("https://example.com/reg")
                .startDate(NOW.plusDays(40)).endDate(NOW.plusDays(45)).build();
        external.getCheckout().setOn(true);
        external.getCheckout().setClosesAt(NOW.minusDays(1));
        assertEquals(phaseAt(external, NOW), TripPageCommands.Phase.OPEN, "registers on another site");
    }

    private static TripPageCommands.Phase phaseAt(final Trip trip, final LocalDateTime now) {
        return infoAt(trip, now).phase();
    }

    @Test
    public void anUnpricedTripFallsBackToItsEstimatedPrice() {
        final Trip trip = Trip.builder().title("Plain").estimatedPrice("$95").build();
        final TripPageCommands.RegistrationInfo info =
                new TripPageCommands(() -> null, () -> NOW).registrationInfo(trip);
        assertTrue(info.prices().isEmpty());
        assertEquals(info.fallbackPrice(), "$95");
        assertEquals(info.registerLabel(), "Join Pilgrimage");
        final Trip external = Trip.builder().nonHostedTripUrl("https://example.com/reg").build();
        assertEquals(new TripPageCommands().registerUrl(external), "https://example.com/reg");
        // An external trip's places are taken on another site: the typed count is its "taken", in the one phase rule.
        final Trip elsewhere = Trip.builder().nonHostedTripUrl("https://example.com/reg").build();
        elsewhere.setRegLimit(45);
        elsewhere.setNonHostedRegNumber(45);
        final TripPageCommands.RegistrationInfo full = new TripPageCommands(() -> null,
                () -> elsewhere.getStartDate().minusDays(1)).registrationInfo(elsewhere);
        assertEquals(full.phase(), TripPageCommands.Phase.FULL, "full by the count its editor typed");
        assertEquals(full.taken(), 45);
        elsewhere.setNonHostedRegNumber(12);
        assertEquals(new TripPageCommands(() -> null, () -> elsewhere.getStartDate().minusDays(1))
                .registrationInfo(elsewhere).phase(), TripPageCommands.Phase.OPEN);
        final Trip unsafe = Trip.builder().nonHostedTripUrl("javascript:alert(1)").build();
        assertEquals(new TripPageCommands().registerUrl(unsafe), "/trip/tripDetails.jsf?trip=" + unsafe.getId(),
                "a stored value that is no web address never becomes the Register link");
        assertEquals(new TripPageCommands().registerUrl(null), "");
    }

    @Test
    public void aStoredRegisterLinkRendersAsWhereItsTripRegistersNow() {
        final Trip hosted = Trip.builder().title("Hosted").build();
        final Trip external = Trip.builder().nonHostedTripUrl(" https://example.com/reg ").build();
        final Trip unsafe = Trip.builder().nonHostedTripUrl("javascript:alert(1)").build();
        final Map<String, Trip> known = Map.of(hosted.getId(), hosted, external.getId(), external,
                unsafe.getId(), unsafe);
        final Function<String, Optional<Trip>> trips = id -> Optional.ofNullable(known.get(id));

        assertEquals(TripPageCommands.contentLink("/trip/joinTrip.jsf?trip=" + external.getId(), trips),
                "https://example.com/reg", "an external trip's Register link leaves for its provider");
        assertEquals(TripPageCommands.contentLink(" /trip/joinTrip.jsf?trip=" + external.getId() + " ", trips),
                "https://example.com/reg", "as typed, with the spaces a field keeps");
        assertEquals(TripPageCommands.contentLink("/trip/joinTrip.jsf?trip=" + unsafe.getId(), trips),
                "/trip/tripDetails.jsf?trip=" + unsafe.getId(), "screened: never the raw stored value");
        final String own = "/trip/joinTrip.jsf?trip=" + hosted.getId();
        assertEquals(TripPageCommands.contentLink(own, trips), own, "a hosted trip registers with us");

        // Everything that is not exactly one trip's registration page is the editor's own link, kept as stored.
        final String unknown = "/trip/joinTrip.jsf?trip=" + UUID.randomUUID();
        final String staff = "/trip/joinTrip.jsf?trip=" + external.getId() + "&id=someone";
        for (final String link : new String[] {unknown, staff, "/trip/tripDetails.jsf?trip=" + external.getId(),
                "#schedule", "https://example.org/elsewhere", "", null}) {
            assertEquals(TripPageCommands.contentLink(link, trips), link, String.valueOf(link));
        }
    }

    @Test
    public void aRegisterLinkResolvesOnlyForATripThisSiteReachesAndSurvivesAFailedLookup() throws Exception {
        final Trip external = pilgrimageTrip("Reachable External Trip", null);
        external.setNonHostedTripUrl("https://example.com/cfpw-reg");
        assertTrue(dao.saveTrip(external));
        final String link = TripPageCommands.JOIN_URL + external.getId();
        assertEquals(onSite(CFPW_SITE, () -> TripPageCommands.contentLink(link)), "https://example.com/cfpw-reg",
                "its own organization's site resolves it");
        assertEquals(onSite(ACME_SITE, () -> TripPageCommands.contentLink(link)), link,
                "another organization's site never puts this trip's registration on its pages");

        assertEquals(TripPageCommands.contentLink(link, TripPageTest::failingLookup), link,
                "a failed lookup keeps the stored link rather than blanking the section");
    }

    /** A group's own link is a section's link: a Register button in its body leaves for the provider too. */
    @Test
    public void aGroupsOwnRegisterLinkResolvesAsASectionsDoes() throws Exception {
        final Trip external = pilgrimageTrip("External Trip Behind A Group", null);
        external.setNonHostedTripUrl("https://example.com/group-reg");
        assertTrue(dao.saveTrip(external));
        assertTrue(dao.saveTemplate(new ContentTemplate("tp-link-band", 0, "Link band", null,
                "{{children:start}}<li class=\"{{buttonUrl}}\">{{child}}</li>{{children:end}}"
                        + "<a href=\"{{buttonUrl}}\">Go</a>",
                List.of(new Placeholder("buttonUrl", Placeholder.Type.URL, "Link", null, false)), null, null,
                TemplateKind.CONTAINER, null, null, null), 5));
        final ContentInstance band = new ContentInstance("tp-link-band-1", "tp.link-page", "Band", "tp-link-band",
                1, new HashMap<>(Map.of("buttonUrl", TripPageCommands.JOIN_URL + external.getId())), null, 0, 1,
                null, null);
        final ContentCommands content = new ContentCommands();
        assertEquals(onSite(CFPW_SITE, () -> content.childrenAfter(band)),
                "<a href=\"https://example.com/group-reg\">Go</a>");
        assertEquals(onSite(CFPW_SITE, () -> content.childRowBefore(band, band, 0)),
                "<li class=\"https://example.com/group-reg\">", "the row reads the same resolved link");
    }

    private static Optional<Trip> failingLookup(final String tripId) {
        throw new IllegalStateException("cache down: " + tripId);
    }

    @Test
    public void aSeededExternalTripsButtonsFollowItsUrlAfterSeeding() throws IOException {
        // Seeded while still hosted: the URL arrives later, as an editor flipping "Registrations managed" does.
        final Trip trip = pilgrimageTrip("Seeded External Trip", null);
        assertTrue(new TripPageCommands(() -> null, () -> NOW).ensurePage(trip));
        final ContentInstance hero = dao.getContentForSection(OrgPageBootstrap.tripPageKey(trip.getId()), Cached.NO)
                .stream().filter(s -> StarterTemplates.BAND_HERO_ID.equals(s.getTemplateId())).findFirst()
                .orElseThrow();
        final ContentCommands content = new ContentCommands();
        final String join = "href=\"/trip/joinTrip.jsf?trip=" + trip.getId() + "\"";
        assertTrue(content.render(hero).contains(join), "hosted: the hero registers with us");

        trip.setNonHostedTripUrl("https://example.com/later");
        assertTrue(dao.saveTrip(trip));
        assertTrue(content.render(hero).contains("href=\"https://example.com/later\""),
                "the URL set after seeding is where the hero's button goes");
        assertFalse(content.render(hero).contains(join));

        trip.setNonHostedTripUrl(null);
        assertTrue(dao.saveTrip(trip));
        assertTrue(content.render(hero).contains(join), "the URL removed: back to our own registration");
    }

    // ------------------------------------------------------------------ seeding

    @Test
    public void savingAConferenceSeedsItsPageOnceAndNeverAgain() throws IOException {
        final Trip trip = Trip.builder().title("2027 Jul: Seeded Conference").kind(TripKind.CONFERENCE)
                .orgId(FakeData.CFPW_ORG_ID).startDate(LocalDateTime.now().plusDays(60))
                .endDate(LocalDateTime.now().plusDays(62)).build();
        // Making a conference takes Create Conferences (docs/conference.md, "Access"): a site admin here.
        final OrgCommands siteAdmin = new OrgCommands(() -> new Caller(Person.Id.newInstance(), true,
                org.paulsens.trip.audit.AuditActor.system(), new PrivilegeCommands()));
        assertTrue(new TripCommands().saveTrip(trip, siteAdmin), "every save path seeds through saveTrip");
        assertNotNull(trip.getPageSeededAt(), "stamped on the caller's own object");
        final String page = OrgPageBootstrap.tripPageKey(trip.getId());
        final List<ContentInstance> sections = dao.getContentForSection(page, Cached.NO);
        assertEquals(sections.size(), 10,
                "pictures, details, hero, about, speakers, schedule, registration, venue, questions, cta");
        assertEquals(sections.subList(0, 2).stream().map(ContentInstance::getTemplateId).toList(),
                OrgPageBootstrap.tripTopTemplateIds(), "the trip's top block comes first, as two sections");
        assertNotNull(trip.getPageTopSectionsAt(), "so the page stops drawing the fixed block");
        final List<String> templates = sections.stream().map(ContentInstance::getTemplateId).toList();
        assertTrue(templates.containsAll(List.of(StarterTemplates.BAND_HERO_ID, StarterTemplates.TRIP_SCHEDULE_ID,
                StarterTemplates.TRIP_REGISTRATION_ID, StarterTemplates.PEOPLE_LIST_ID)));
        final ContentInstance speakers = sections.stream()
                .filter(s -> StarterTemplates.PEOPLE_LIST_ID.equals(s.getTemplateId())).findFirst().orElseThrow();
        assertEquals(dao.getContentForSection(speakers.getId(), Cached.NO).size(), 1, "one placeholder speaker");

        // Emptied by its editors and saved again: stays empty, because the trip remembers it was seeded.
        for (final ContentInstance section : sections) {
            dao.deleteContent(section.getId());
        }
        assertTrue(new TripPageCommands().ensurePage(trip));
        assertTrue(dao.getContentForSection(page, Cached.NO).isEmpty());
    }

    @Test
    public void aPageAuthoredFirstIsLeftAloneAndEveryKindSeeds() throws IOException {
        final Trip trip = conferenceTrip("Authored Conference");
        final String page = OrgPageBootstrap.tripPageKey(trip.getId());
        final ContentInstance own = section(page);
        assertTrue(dao.saveContent(own, 3));
        assertTrue(new TripPageCommands(() -> null, () -> NOW).ensurePage(trip));
        assertEquals(trip.getPageSeededAt(), NOW);
        assertEquals(dao.getContentForSection(page, Cached.NO).stream().map(ContentInstance::getId).toList(),
                List.of(own.getId()), "only the authored section");

        // Any other kind seeds too (2026-11): a hero, About and a video, the trip's own starters.
        final Trip plain = pilgrimageTrip("Seeded Trip", null);
        assertTrue(new TripPageCommands(() -> null, () -> NOW).ensurePage(plain));
        assertEquals(plain.getPageSeededAt(), NOW);
        final List<ContentInstance> rows = dao.getContentForSection(OrgPageBootstrap.tripPageKey(plain.getId()),
                Cached.NO);
        assertEquals(rows.stream().map(ContentInstance::getTemplateId).toList(),
                withTop(StarterTemplates.BAND_HERO_ID, StarterTemplates.BAND_TEXT_ID,
                        StarterTemplates.YOUTUBE_VIDEO_ID));
        assertEquals(plain.getPageTopSectionsAt(), NOW);
        assertNull(trip.getPageTopSectionsAt(), "an authored page gets no top rows, so it keeps the fixed block");
        assertFalse(new TripPageCommands().ensurePage(null));
    }

    // ------------------------------------------------------------------ legacy description pages

    @Test
    public void savingATripSeedsItsPageUnlessItStillCarriesADescription() throws IOException {
        final OrgCommands siteAdmin = new OrgCommands(() -> new Caller(Person.Id.newInstance(), true,
                org.paulsens.trip.audit.AuditActor.system(), new PrivilegeCommands()));
        final Trip fresh = Trip.builder().title("2027 Sep: Fresh Trip").orgId(FakeData.CFPW_ORG_ID)
                .startDate(LocalDateTime.now().plusDays(60)).endDate(LocalDateTime.now().plusDays(70)).build();
        assertTrue(new TripCommands().saveTrip(fresh, siteAdmin));
        assertNotNull(fresh.getPageSeededAt(), "a new trip gets its page at creation");
        assertEquals(dao.getContentForSection(OrgPageBootstrap.tripPageKey(fresh.getId()), Cached.NO).size(), 5);

        // A NEW trip created with a description seeds too: the description becomes its About section.
        final Trip described = Trip.builder().title("2027 Sep: Described Trip").orgId(FakeData.CFPW_ORG_ID)
                .startDate(LocalDateTime.now().plusDays(60)).endDate(LocalDateTime.now().plusDays(70)).build();
        described.setDescription("<p>Nine days in Rome.</p>");
        assertTrue(new TripCommands().saveTrip(described, siteAdmin));
        assertNotNull(described.getPageSeededAt());
        final ContentInstance about = dao.getContentForSection(OrgPageBootstrap.tripPageKey(described.getId()),
                Cached.NO).stream().filter(r -> StarterTemplates.BAND_TEXT_ID.equals(r.getTemplateId())).findFirst()
                .orElseThrow();
        assertEquals(about.getValues().get("body"), "<p>Nine days in Rome.</p>");
        assertNull(about.getEventDate(), "shown at once");

        // A trip that EXISTED before every trip had a page, still carrying its description: legacy, not seeded.
        final Trip legacy = pilgrimageTrip("2027 Sep: Legacy Trip", "<p>The old way.</p>");
        legacy.setTitle("2027 Sep: Legacy Trip (edited)");
        assertTrue(new TripCommands().saveTrip(legacy, siteAdmin));
        assertNull(legacy.getPageSeededAt(), "an existing trip with a description stays a legacy page");
        assertTrue(dao.getContentForSection(OrgPageBootstrap.tripPageKey(legacy.getId()), Cached.NO).isEmpty());
    }

    @Test
    public void aLegacyPageRendersTheDescriptionUntilAnEditorConvertsIt() throws IOException {
        final TripPageCommands views = new TripPageCommands(() -> null, () -> NOW);
        final Trip legacy = pilgrimageTrip("Legacy Page", "<p>Come <b>along</b>.</p>");
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.TRIP_MGR, "legacy mgr", legacy.getId(),
                List.of(MANAGER)));
        assertTrue(views.hasLegacyDescription(legacy));
        assertTrue(views.isLegacyPage(legacy.getId()));
        assertFalse(views.hasLegacyDescription(conference), "no description, nothing legacy about it");
        // Seeded HERE: FakeData's conference is legacy-shaped, and whether some other test seeded its page first
        // depends on the suite's class order.
        final Trip seeded = conferenceTrip("Seeded Page");
        assertTrue(views.ensurePage(seeded));
        assertFalse(views.isLegacyPage(seeded.getId()), "a trip with its page seeded is never legacy");
        assertFalse(views.isLegacyPage(UUID.randomUUID().toString()));
        assertFalse(views.isLegacyPage(" "));
        assertFalse(views.hasLegacyDescription(null));
        assertTrue(views.isLegacyPage(FakeData.PUB_EN_1_TRIP_ID),
                "a seeded trip with no description and no page still renders the old page");
        assertFalse(views.hasLegacyDescription(dao.getTrip(FakeData.PUB_EN_1_TRIP_ID, Cached.NO).orElseThrow()));

        // A stranger may not convert it; the trip is untouched.
        assertFalse(views.convertLegacyPage(legacy.getId(), NOBODY));
        assertNull(dao.getTrip(legacy.getId(), Cached.NO).orElseThrow().getPageSeededAt());
        assertFalse(views.convertLegacyPage(null, MANAGER));
        assertFalse(views.convertLegacyPage(legacy.getId(), null));
        assertFalse(views.convertLegacyPage(UUID.randomUUID().toString(), MANAGER), "no such trip");

        // The trip's manager converts: ONE text-only section, the description verbatim, no title, not a placeholder.
        assertTrue(views.convertLegacyPage(legacy.getId(), MANAGER));
        final Trip stamped = dao.getTrip(legacy.getId(), Cached.NO).orElseThrow();
        assertEquals(stamped.getPageSeededAt(), NOW);
        assertEquals(stamped.getDescription(), "<p>Come <b>along</b>.</p>", "the field itself is kept, read-only");
        final List<ContentInstance> all = dao.getContentForSection(OrgPageBootstrap.tripPageKey(legacy.getId()),
                Cached.NO);
        assertEquals(all.stream().map(ContentInstance::getTemplateId).toList(), withTop(StarterTemplates.TEXT_ONLY_ID),
                "the old page's pictures and facts, then its description");
        assertEquals(stamped.getPageTopSectionsAt(), NOW);
        final List<ContentInstance> rows = all.subList(2, 3);
        assertEquals(rows.get(0).getTitle(), "");
        assertEquals(rows.get(0).getValues().get("body"), "<p>Come <b>along</b>.</p>");
        assertNull(rows.get(0).getEventDate());
        assertFalse(OrgPageBootstrap.isSeededPlaceholder(rows.get(0)));
        assertFalse(new TripPageCommands(() -> null, () -> NOW).isLegacyPage(legacy.getId()),
                "the page is sections from now on");

        // Idempotent: a second click (or a stamped trip) is simply true, and nothing doubles.
        assertTrue(views.convertLegacyPage(legacy.getId(), MANAGER));
        assertEquals(dao.getContentForSection(OrgPageBootstrap.tripPageKey(legacy.getId()), Cached.NO).size(), 3);

        // A page authored by hand before any conversion wins over the description: not legacy, nothing seeded.
        final Trip authored = pilgrimageTrip("Authored Legacy", "<p>ignored</p>");
        assertTrue(dao.saveContent(section(OrgPageBootstrap.tripPageKey(authored.getId())), 3));
        assertFalse(views.isLegacyPage(authored.getId()));
        final TripPageCommands fresh = new TripPageCommands(() -> null, () -> NOW);
        assertTrue(fresh.hasLegacyDescription(authored), "still unstamped");
        // Converting a trip whose id is no UUID is refused, never thrown.
        assertFalse(fresh.convertLegacyPage("legacy-trip", MANAGER));

        // A legacy trip WITHOUT a description gets its kind's starters instead of a description section.
        final Trip blank = pilgrimageTrip("Blank Legacy", null);
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.TRIP_MGR, "blank mgr", blank.getId(),
                List.of(MANAGER)));
        final TripPageCommands later = new TripPageCommands(() -> null, () -> NOW);
        assertTrue(later.isLegacyPage(blank.getId()), "unstamped and empty: the old page");
        assertTrue(later.convertLegacyPage(blank.getId(), MANAGER));
        assertEquals(dao.getContentForSection(OrgPageBootstrap.tripPageKey(blank.getId()), Cached.NO).stream()
                .map(ContentInstance::getTemplateId).toList(),
                withTop(StarterTemplates.BAND_HERO_ID, StarterTemplates.BAND_TEXT_ID,
                        StarterTemplates.YOUTUBE_VIDEO_ID));
        assertEquals(dao.getTrip(blank.getId(), Cached.NO).orElseThrow().getPageSeededAt(), NOW);
    }

    @Test
    public void theLegacyRowIsTheDescriptionAndNothingElse() {
        final Trip trip = Trip.builder().title("Legacy Rows").build();
        trip.setDescription("<h2>Hi</h2><p>There</p>");
        final List<ContentInstance> rows = OrgPageBootstrap.legacyRows(trip, id -> 4);
        assertEquals(rows.size(), 1);
        assertEquals(rows.get(0).getId(), OrgPageBootstrap.legacyRows(trip, id -> 4).get(0).getId(),
                "deterministic");
        assertEquals(rows.get(0).getSection(), OrgPageBootstrap.tripPageKey(trip.getId()));
        assertEquals(rows.get(0).getValues(), Map.of("body", "<h2>Hi</h2><p>There</p>"));
        assertEquals(rows.get(0).getTemplateVersion(), 4);
        assertEquals(rows.get(0).getPosition(), 0);
        assertEquals(OrgPageBootstrap.legacyRowTemplateIds(), List.of(StarterTemplates.TEXT_ONLY_ID));
        assertTrue(OrgPageBootstrap.tripRowTemplateIds().contains(StarterTemplates.YOUTUBE_VIDEO_ID),
                "the union of every kind's starters");
    }

    @Test
    public void aTripsStarterRowsAreAHeroAboutAndAVideo() {
        final Trip trip = Trip.builder().title("2027 May: Rome").startDate(LocalDateTime.of(2027, 5, 1, 8, 0))
                .endDate(LocalDateTime.of(2027, 5, 9, 17, 0)).build();
        final List<ContentInstance> rows = OrgPageBootstrap.tripRows(trip, "CFPW", id -> 2, NOW);
        assertEquals(rows.stream().map(ContentInstance::getTemplateId).toList(),
                List.of(StarterTemplates.BAND_HERO_ID, StarterTemplates.BAND_TEXT_ID,
                        StarterTemplates.YOUTUBE_VIDEO_ID));
        assertEquals(rows, OrgPageBootstrap.pilgrimageRows(trip, "CFPW", id -> 2, NOW), "the kind dispatches");
        final ContentInstance hero = rows.get(0);
        assertEquals(hero.getValues().get("headline"), "Rome");
        assertEquals(hero.getValues().get("subheadline"), "May 1 - 9, 2027");
        assertEquals(hero.getValues().get("eyebrow"), "CFPW");
        assertEquals(hero.getValues().get("primaryText"), TripKind.PILGRIMAGE.getRegisterLabel());
        assertEquals(hero.getValues().get("primaryUrl"), "/trip/joinTrip.jsf?trip=" + trip.getId());
        assertEquals(hero.getValues().get("secondaryUrl"), "#" + rows.get(1).getId(), "About jumps to the section");
        assertNull(hero.getEventDate(), "the hero shows at once");
        assertEquals(rows.get(1).getEventDate(), NOW, "About is a hidden placeholder without a description");
        assertEquals(rows.get(2).getEventDate(), NOW, "so is the video until a URL is set");
        assertEquals(rows.get(2).getValues(), Map.of("videoUrl", "", "caption", ""));
        trip.setDescription("<p>Nine days.</p>");
        final ContentInstance about = OrgPageBootstrap.tripRows(trip, "CFPW", id -> 2, NOW).get(1);
        assertNull(about.getEventDate(), "a described trip's About shows");
        assertEquals(about.getValues().get("body"), "<p>Nine days.</p>");
    }

    @Test
    public void theEventPickerOffersTripsOfEveryKind() throws IOException {
        final Trip plain = pilgrimageTrip("2027 Mar: Picker Trip", null);
        final List<String> picks = org.paulsens.trip.content.ProgrammaticTypes
                .byId(StarterTemplates.TRIP_REGISTRATION_ID).orElseThrow()
                .choicesFor(TripPageCommands.PROP_TRIP_ID).stream()
                .map(org.paulsens.trip.content.ProgrammaticContentTemplate.Choice::value)
                .filter(value -> !value.isEmpty())
                .toList();
        // Exactly the public listing, whatever each trip's kind (the old list kept conferences only).
        final List<String> expected = new TripCommands().getPublicTrips().stream().map(Trip::getId).toList();
        assertEquals(picks, expected);
        // The listing itself depends on the request's site and the suite's other fixtures; what this proves is
        // that the picker no longer filters it by kind (the plain public trip above is in it whenever it is listed).
        assertEquals(picks.contains(plain.getId()), expected.contains(plain.getId()));
        assertFalse(picks.contains(FakeData.FAKE_TRIP_ID), "never a trip that is not public");
    }

    @Test
    public void seedingWaitsForEveryStarterAndNeverThrows() {
        assertEquals(TripPageCommands.missingStarter(id -> !StarterTemplates.TRIP_SCHEDULE_ID.equals(id)),
                StarterTemplates.TRIP_SCHEDULE_ID, "a missing starter is named, and nothing is seeded");
        assertNull(TripPageCommands.missingStarter(id -> true));
        // A conference whose id is no UUID cannot have a page key: refused, logged, never thrown.
        final Trip legacy = Trip.builder().id("legacy-conference").title("Legacy").kind(TripKind.CONFERENCE).build();
        assertFalse(new TripPageCommands().ensurePage(legacy));
        assertNull(legacy.getPageSeededAt(), "not stamped, so a later save retries");
        // Off-request (no FacesContext) the views still compute, just without the per-request memo.
        assertTrue(new TripPageCommands().publicAgenda(Trip.builder().title("x").build()).isEmpty());
    }

    @Test
    public void theStarterRowsAreDeterministicAndAnchorTheSchedule() {
        final Trip trip = Trip.builder().title("2027 Mar: Rows").kind(TripKind.CONFERENCE)
                .startDate(LocalDateTime.of(2027, 3, 5, 8, 0)).endDate(LocalDateTime.of(2027, 3, 7, 17, 0)).build();
        final List<ContentInstance> rows = OrgPageBootstrap.tripRows(trip, "CFPW", id -> 2, NOW);
        assertEquals(rows.stream().map(ContentInstance::getId).toList(),
                OrgPageBootstrap.tripRows(trip, "CFPW", id -> 2, NOW).stream().map(ContentInstance::getId).toList(),
                "the same trip always seeds the same row ids");
        final ContentInstance hero = rows.get(0);
        final ContentInstance schedule = rows.stream()
                .filter(r -> StarterTemplates.TRIP_SCHEDULE_ID.equals(r.getTemplateId())).findFirst().orElseThrow();
        assertEquals(hero.getValues().get("secondaryUrl"), "#" + schedule.getId(), "Schedule jumps to the section");
        assertEquals(hero.getValues().get("headline"), "Rows");
        assertEquals(hero.getValues().get("subheadline"), "March 5 - 7, 2027");
        assertEquals(hero.getValues().get("primaryUrl"), "/trip/joinTrip.jsf?trip=" + trip.getId());
        assertTrue(rows.stream().allMatch(r -> r.getTemplateVersion() == 2), "pinned to the current version");
        assertTrue(OrgPageBootstrap.tripRowTemplateIds().containsAll(
                rows.stream().map(ContentInstance::getTemplateId).toList()));
    }

    @Test
    public void onlyThePlaceholderRowsAreSeededHiddenFromVisitors() {
        final Trip trip = Trip.builder().title("2027 Mar: Hidden").kind(TripKind.CONFERENCE).build();
        final Map<String, LocalDateTime> showUntil = new HashMap<>();
        for (final ContentInstance row : OrgPageBootstrap.tripRows(trip, "CFPW", id -> 2, NOW)) {
            showUntil.put(row.getTitle() + "/" + row.getTemplateId(), row.getEventDate());
            assertEquals(row.isVisibleAt(NOW.plusSeconds(1)), row.getEventDate() == null, row.getTitle());
        }
        // The sample speaker, the venue, the sample question and both containers: past "Show until", so hidden.
        for (final String placeholder : List.of("Speakers/" + StarterTemplates.PEOPLE_LIST_ID,
                "/" + StarterTemplates.PERSON_ID, "Venue/" + StarterTemplates.BAND_SPLIT_ID,
                "Questions/" + StarterTemplates.BAND_FAQ_ID, "How do I register?/" + StarterTemplates.TEXT_ONLY_ID,
                "About/" + StarterTemplates.BAND_TEXT_ID)) {
            assertEquals(showUntil.get(placeholder), NOW, placeholder);
        }
        // The trip's own data shows at once.
        for (final String real : List.of("/" + StarterTemplates.BAND_HERO_ID,
                "Schedule/" + StarterTemplates.TRIP_SCHEDULE_ID,
                "Registration/" + StarterTemplates.TRIP_REGISTRATION_ID, "/" + StarterTemplates.BAND_CTA_ID)) {
            assertTrue(showUntil.containsKey(real) && showUntil.get(real) == null, real);
        }
        // About is a placeholder only while the trip has no description; a described trip's About shows.
        trip.setDescription("<p>Our third conference.</p>");
        final ContentInstance about = OrgPageBootstrap.tripRows(trip, "CFPW", id -> 2, NOW).stream()
                .filter(r -> "About".equals(r.getTitle())).findFirst().orElseThrow();
        assertNull(about.getEventDate());
        assertEquals(about.getValues().get("body"), "<p>Our third conference.</p>");
    }

    // ------------------------------------------------------------------ helpers

    /** The trip's two top sections' template ids, then {@code rest}: a seeded page's order. */
    private static List<String> withTop(final String... rest) {
        final List<String> all = new ArrayList<>(OrgPageBootstrap.tripTopTemplateIds());
        all.addAll(List.of(rest));
        return all;
    }

    private Trip pilgrimageTrip(final String title, final String description) throws IOException {
        final Trip trip = Trip.builder().title(title).orgId(FakeData.CFPW_ORG_ID).openToPublic(true)
                .startDate(NOW.plusDays(50)).endDate(NOW.plusDays(58)).build();
        trip.setDescription(description);
        assertTrue(dao.saveTrip(trip));
        return trip;
    }

    private Trip conferenceTrip(final String title) throws IOException {
        final Trip trip = Trip.builder().title(title).kind(TripKind.CONFERENCE).orgId(FakeData.CFPW_ORG_ID)
                .openToPublic(true).startDate(NOW.plusDays(50)).endDate(NOW.plusDays(52)).build();
        assertTrue(dao.saveTrip(trip));
        return trip;
    }

    private void register(final Trip trip, final Registration.Status status) throws IOException {
        assertTrue(dao.saveRegistration(new Registration(trip.getId(), Person.Id.newInstance()).withStatus(status)));
    }

    private static TripEvent event(final String title, final LocalDateTime start, final String location) {
        final TripEvent event = new TripEvent(UUID.randomUUID().toString(), TripEvent.Type.EVENT, title, " ", start,
                start.plusHours(1), null, null);
        final Map<String, String> details = new HashMap<>();
        details.put(TripEvent.Detail.PRESENTER.key(), "Presenter of " + title);
        if (location != null) {
            details.put(TripEvent.Detail.LOCATION.key(), location);
        }
        event.setDetails(details);
        return event;
    }

    private static ContentInstance section(final String key) {
        return new ContentInstance(UUID.randomUUID().toString(), key, "t", StarterTemplates.TEXT_ONLY_ID, 1,
                new HashMap<>(Map.of("body", "<p>x</p>")), null, 0, 0, null, "test");
    }

    private static ContentCommands contentAs(final Person.Id who) {
        final ContentCommands content = new ContentCommands();
        content.setCallerSource(() -> TestCallers.person(who));
        return content;
    }

    private static <T> T onSite(final SiteContext site, final ScopedValue.CallableOp<T, Exception> body)
            throws Exception {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site)).call(body);
    }
}
