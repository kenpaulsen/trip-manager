package org.paulsens.trip.action;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.api.Beans;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The Trip Listings cards (issue 154, Phase 2): which trip is featured, each card's one registration state, its
 * cover or what stands in for one, and when the organization is named.
 */
public class TripCardCommandsTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 1, 12, 0);
    private static final Person.Id VIEWER = Person.Id.from("card-viewer");
    /** A URL only its organization chose: typed into an Appearance field, on a host that is not this platform's. */
    private static final String TYPED = "https://tracker.example/p.gif";
    /** Acme's own Appearance upload (a page background), as local mode serves it. */
    private static final String ACME_UPLOAD = "http://acme.localhost:8080/branding-photos/"
            + BrandingPhotos.keyFor(FakeData.ACME_ORG_ID, "background", 5L, "jpg");

    private final Map<String, Object> requestMap = new HashMap<>();
    private TripCommands trips;
    private RegistrationCommands registrations;
    private TripPageCommands pages;
    private TripPictureCommands pictures;
    private SiteContext site;
    private String orgImage;
    private ContentInstance instance;
    private TripCardCommands cards;

    @BeforeClass
    public void seedOrgs() {
        FakeData.reseed();
    }

    @BeforeMethod
    public void setUp() {
        requestMap.clear();
        trips = Mockito.mock(TripCommands.class);
        registrations = Mockito.mock(RegistrationCommands.class);
        pages = Mockito.mock(TripPageCommands.class);
        pictures = Mockito.mock(TripPictureCommands.class);
        site = SiteContext.shared("visitqueenofpeace.com");
        orgImage = null;
        instance = Mockito.mock(ContentInstance.class);
        Mockito.when(instance.getId()).thenReturn("listing-1");
        Mockito.when(trips.publicTripUrlFor(ArgumentMatchers.any(Trip.class), ArgumentMatchers.anyBoolean()))
                .thenAnswer(call -> "/trip/tripDetails.jsf?trip=" + call.<Trip>getArgument(0).getId());
        Mockito.when(pictures.url(ArgumentMatchers.any(TripPicture.class), ArgumentMatchers.anyInt()))
                .thenAnswer(call -> "/pics/" + call.<TripPicture>getArgument(0).keyAt(call.getArgument(1)));
        // A card asks for the renditions up to 960 only; any other cap answers null and fails the srcset check.
        Mockito.when(pictures.srcsetUpTo(ArgumentMatchers.any(), ArgumentMatchers.eq(960)))
                .thenReturn("a 480w, b 960w");
        cards = new TripCardCommands(() -> trips, () -> registrations, () -> pages, () -> pictures,
                org -> orgImage, () -> site, () -> NOW, () -> requestMap);
    }

    private static Trip trip(final String id, final int startInDays) {
        final Trip trip = Trip.builder().id(id).title("2026 Oct: Trip " + id)
                .startDate(NOW.plusDays(startInDays)).endDate(NOW.plusDays(startInDays + 9)).build();
        trip.setProvider("CFPW");
        return trip;
    }

    private void listed(final Trip... listing) {
        Mockito.when(trips.getPublicTripsFor(instance)).thenReturn(List.of(listing));
    }

    private void phase(final Trip trip, final TripPageCommands.Phase phase) {
        Mockito.when(pages.registrationInfo(trip)).thenReturn(new TripPageCommands.RegistrationInfo(
                phase, false, phase == TripPageCommands.Phase.NOT_OPEN ? LocalDate.of(2027, 12, 1) : null, 0, null,
                null, List.of(), null, trip.getStartDateIso(), "/join", "Register"));
    }

    @Test
    public void theFirstTripStillToStartIsFeaturedAndTheRestKeepTheirOrder() {
        final Trip started = trip("started", -2);
        final Trip next = trip("next", 30);
        final Trip later = trip("later", 90);
        listed(started, next, later);
        phase(started, TripPageCommands.Phase.CLOSED);

        final TripCardCommands.Card featured = cards.featured(instance, null);
        Assert.assertSame(featured.getTrip(), next, "The next departure, not the one under way");
        Assert.assertEquals(cards.rest(instance, null).stream().map(card -> card.getTrip().getId()).toList(),
                List.of("started", "later"));
        Assert.assertEquals(cards.cards(instance, null).size(), 3);
        Assert.assertEquals(cards.rest(instance, null).getFirst().getState(), TripCardCommands.State.CLOSED);
        Assert.assertEquals(featured.getUrl(), "/trip/tripDetails.jsf?trip=next");

        Mockito.verify(trips, Mockito.times(1)).getPublicTripsFor(instance);
        Mockito.verifyNoInteractions(registrations);
    }

    @Test
    public void aSectionWithNothingStillToStartFeaturesNothing() {
        listed(trip("started", -2));
        Assert.assertNull(cards.featured(instance, null));
        Assert.assertEquals(cards.rest(instance, null).size(), 1);

        requestMap.clear();
        listed();
        Assert.assertNull(cards.featured(instance, null));
        Assert.assertTrue(cards.cards(instance, null).isEmpty());
        Assert.assertTrue(cards.cards(null, null).isEmpty(), "No section, no cards");
    }

    @Test
    public void eachCardShowsOneRegistrationState() {
        final Trip open = trip("open", 10);
        final Trip full = trip("full", 20);
        final Trip mine = trip("mine", 30);
        final Trip external = trip("external", 40);
        final Trip waiting = trip("waiting", 50);
        external.setNonHostedTripUrl("https://example.com/elsewhere");
        external.setNonHostedRegNumber(45);
        external.setRegLimit(45);
        listed(open, full, mine, external, waiting);
        phase(open, TripPageCommands.Phase.OPEN);
        phase(full, TripPageCommands.Phase.FULL);
        phase(mine, TripPageCommands.Phase.FULL);
        // An external trip's fullness is part of the trip page's ONE phase rule (TripPageTest), not the card's.
        phase(external, TripPageCommands.Phase.FULL);
        phase(waiting, TripPageCommands.Phase.OPEN);
        // Neither stubbed trip is read through the real lookup, which answers a NOT_REGISTERED row when none exists.
        Mockito.when(registrations.getRegistration(ArgumentMatchers.anyString(), ArgumentMatchers.eq(VIEWER)))
                .thenAnswer(ask -> new Registration(ask.getArgument(0), VIEWER));
        Mockito.when(registrations.getRegistration("mine", VIEWER)).thenReturn(
                new Registration("mine", VIEWER).withStatus(Registration.Status.CONFIRMED));
        Mockito.when(registrations.getRegistration("waiting", VIEWER)).thenReturn(
                new Registration("waiting", VIEWER).withStatus(Registration.Status.PENDING));

        final List<TripCardCommands.Card> all = cards.cards(instance, VIEWER);
        Assert.assertEquals(all.stream().map(TripCardCommands.Card::getState).toList(), List.of(
                TripCardCommands.State.REGISTER, TripCardCommands.State.FULL, TripCardCommands.State.REGISTERED,
                TripCardCommands.State.FULL, TripCardCommands.State.PENDING),
                "the viewer's own registration outranks Full, and one waiting for approval reads Pending, never "
                + "Registered; every other card is the page's phase");
        Mockito.verify(registrations, Mockito.times(1)).getRegistration("mine", VIEWER);
        Mockito.verify(trips).publicTripUrlFor(mine, true);
        Mockito.verify(trips).publicTripUrlFor(waiting, true);
        Mockito.verify(trips).publicTripUrlFor(open, false);
        Assert.assertEquals(TripCardCommands.State.REGISTERED.getLabel(), "Registered");
        Assert.assertEquals(TripCardCommands.State.PENDING.getLabel(), "Pending");
        Assert.assertEquals(TripCardCommands.State.FULL.getStyle(), "full");
        // A check only once confirmed, a clock while it waits: a check reads as accepted.
        Assert.assertEquals(TripCardCommands.State.REGISTERED.getIcon(), "pi pi-check");
        Assert.assertEquals(TripCardCommands.State.PENDING.getIcon(), "pi pi-clock");
        Assert.assertEquals(TripCardCommands.State.REGISTER.getIcon(), "");
        Assert.assertEquals(TripCardCommands.State.FULL.getIcon(), "");
        Assert.assertEquals(TripCardCommands.State.CLOSED.getIcon(), "");

        Assert.assertEquals(TripCardCommands.stateOf(TripPageCommands.Phase.OPEN), TripCardCommands.State.REGISTER);
        Assert.assertEquals(TripCardCommands.stateOf(TripPageCommands.Phase.CLOSED), TripCardCommands.State.CLOSED);
    }

    /** A window not open yet is its own chip, "Opens Dec 1" with a calendar, never Closed (owner, 2026-11-17). */
    @Test
    public void aWindowNotOpenYetReadsOpensAndItsDay() {
        final Trip soon = trip("soon", 40);
        final Trip open = trip("open", 50);
        listed(soon, open);
        phase(soon, TripPageCommands.Phase.NOT_OPEN);
        phase(open, TripPageCommands.Phase.OPEN);

        final TripCardCommands.Card card = cards.featured(instance, null);
        Assert.assertSame(card.getTrip(), soon);
        Assert.assertEquals(card.getState(), TripCardCommands.State.NOT_OPEN);
        Assert.assertEquals(card.getStateLabel(), "Opens Dec 1");
        Assert.assertEquals(card.getState().getStyle(), "notopen", "a style class with no underscore");
        Assert.assertEquals(card.getState().getIcon(), "pi pi-calendar");
        Assert.assertEquals(cards.rest(instance, null).getFirst().getStateLabel(), "Register",
                "every other state says its own label");
        Assert.assertEquals(TripCardCommands.stateOf(TripPageCommands.Phase.NOT_OPEN),
                TripCardCommands.State.NOT_OPEN);
        Assert.assertEquals(TripCardCommands.stateOf(TripPageCommands.Phase.FULL), TripCardCommands.State.FULL);
    }

    /** The staff-only pending chip asks twice per card (draw it? what does it say?): one uncached read answers both. */
    @Test
    public void thePendingCountIsReadOncePerTripAndRequest() {
        final Trip open = trip("open", 10);
        Mockito.when(registrations.getNumPending("open")).thenReturn(2);
        Assert.assertEquals(cards.pending(open), 2);
        Assert.assertEquals(cards.pending(open), 2);
        Mockito.verify(registrations, Mockito.times(1)).getNumPending("open");
    }

    @Test
    public void aTripWithoutARegistrationBlockReadsAsOpen() {
        final Trip open = trip("open", 10);
        listed(open);
        Assert.assertEquals(cards.featured(instance, VIEWER).getState(), TripCardCommands.State.REGISTER);
    }

    @Test
    public void theCoverCarriesItsUrlsAndAMissingOneFallsBackToTheOrganizationsImage() {
        final Trip pictured = trip("pictured", 10);
        pictured.getPictures().add(new TripPicture("tripPictures/pictured/1", "The hill at sunset", 1920, 1280,
                "#5a564f"));
        final Trip undescribed = trip("undescribed", 20);
        undescribed.getPictures().add(new TripPicture("tripPictures/undescribed/1", " ", 960, 640, "#000000"));
        final Trip bare = trip("bare", 30);
        bare.setOrgId(FakeData.ACME_ORG_ID);
        bare.setDestination("Fatima, Portugal");
        final Trip orgless = trip("orgless", 40);
        listed(pictured, undescribed, bare, orgless);
        orgImage = ACME_UPLOAD;

        final List<TripCardCommands.Card> all = cards.cards(instance, null);
        final TripCardCommands.Card first = all.get(0);
        Assert.assertEquals(first.getCoverUrl(), "/pics/tripPictures/pictured/1-960.jpg", "The middle rendition");
        Assert.assertEquals(first.getCoverSrcset(), "a 480w, b 960w");
        Assert.assertEquals(first.getAlt(), "The hill at sunset");
        Assert.assertEquals(first.getCover().getPlaceholder(), "#5a564f");
        Assert.assertNull(first.getFallbackUrl(), "A trip with a cover needs no stand-in");
        Assert.assertEquals(all.get(1).getAlt(), "Trip undescribed", "No description: the title without its prefix");

        final TripCardCommands.Card third = all.get(2);
        Assert.assertNull(third.getCover());
        Assert.assertNull(third.getCoverUrl());
        Assert.assertNull(third.getCoverSrcset());
        Assert.assertEquals(third.getFallbackUrl(), ACME_UPLOAD, "The TRIP's organization's own upload");
        Assert.assertEquals(third.getAlt(), "Trip bare");

        final TripCardCommands.Card fourth = all.get(3);
        Assert.assertNull(fourth.getFallbackUrl(), "No organization, nothing to borrow: the generated cover");

        requestMap.clear();
        orgImage = null;
        Assert.assertNull(cards.cards(instance, null).get(2).getFallbackUrl(), "An org with no image of its own");
        bare.setOrgId("no-such-org");
        requestMap.clear();
        Assert.assertNull(cards.cards(instance, null).get(2).getFallbackUrl());
        Mockito.verify(pictures, Mockito.atLeastOnce())
                .srcsetUpTo(ArgumentMatchers.any(), ArgumentMatchers.eq(TripCardCommands.CARD_MAX_WIDTH));
    }

    /** The branding store as local mode runs it: no media host, so an upload is served by this app. */
    private static BrandingPhotos localPhotos() throws ReflectiveOperationException {
        final MediaCommands media = Mockito.mock(MediaCommands.class);
        final BrandingPhotos photos = new BrandingPhotos();
        final Field field = BrandingPhotos.class.getDeclaredField("media");
        field.setAccessible(true);
        field.set(photos, media);
        return photos;
    }

    private static Organization acmeWith(final Map<String, String> settings) {
        final Organization org = new Organization();
        org.setId(Organization.Id.from(FakeData.ACME_ORG_ID));
        org.setName("Acme Inc");
        org.getSettingsOverrides().putAll(settings);
        return org;
    }

    /**
     * The rule where it is applied: both Appearance settings also take a typed URL, and a card on a shared listing
     * must never make another organization's visitors call a host only this organization chose.
     */
    @Test
    public void onlyAnImageTheOrganizationUploadedStandsInForACover() throws Exception {
        final BrandCommands brand = new BrandCommands();
        final BrandingPhotos photos = localPhotos();
        final String preview = "http://acme.localhost:8080/branding-photos/"
                + BrandingPhotos.keyFor(FakeData.ACME_ORG_ID, "ogImage", 7L, "jpg");

        Assert.assertEquals(TripCardCommands.brandImageOf(acmeWith(Map.of(
                KnownSettings.SITE_OG_IMAGE_URL.getName(), TYPED,
                KnownSettings.SITE_BACKGROUND_URL.getName(), ACME_UPLOAD)), brand, photos), ACME_UPLOAD,
                "A typed link-preview URL is passed over for the uploaded background");
        Assert.assertNull(TripCardCommands.brandImageOf(acmeWith(Map.of(
                KnownSettings.SITE_OG_IMAGE_URL.getName(), TYPED)), brand, photos),
                "Only a typed URL: nothing to borrow, so the generated cover");
        Assert.assertNull(TripCardCommands.brandImageOf(acmeWith(Map.of(
                KnownSettings.SITE_OG_IMAGE_URL.getName(), TYPED,
                KnownSettings.SITE_BACKGROUND_URL.getName(), TYPED)), brand, photos));
        Assert.assertEquals(TripCardCommands.brandImageOf(acmeWith(Map.of(
                KnownSettings.SITE_OG_IMAGE_URL.getName(), preview,
                KnownSettings.SITE_BACKGROUND_URL.getName(), ACME_UPLOAD)), brand, photos), preview,
                "With both uploaded, the link preview outranks the background");
        Assert.assertNull(TripCardCommands.brandImageOf(acmeWith(Map.of()), brand, photos), "Nothing chosen");

        final String foreign = "http://acme.localhost:8080/branding-photos/"
                + BrandingPhotos.keyFor(FakeData.BETA_ORG_ID, "background", 5L, "jpg");
        Assert.assertNull(TripCardCommands.brandImageOf(acmeWith(Map.of(
                KnownSettings.SITE_BACKGROUND_URL.getName(), foreign)), brand, photos),
                "Another organization's upload, typed into this one's field, is not this one's image");
    }

    /** The bean as CDI builds it asks the real rule, with the TRIP's organization, for a trip with no picture. */
    @Test
    public void theDefaultWiringBorrowsTheTripsOwnOrganizationsUpload() throws Exception {
        final Trip bare = trip("bare", 30);
        bare.setOrgId(FakeData.ACME_ORG_ID);
        listed(bare);
        final BrandCommands brand = Mockito.mock(BrandCommands.class);
        Mockito.when(brand.lookOf(ArgumentMatchers.any())).thenReturn(new BrandCommands.OrgLook(null, false, null,
                null, null, TYPED, ACME_UPLOAD, null, null, null, null, null, null, null));
        final BrandingPhotos photos = localPhotos();

        final TripCardCommands.Card card = withDefaultWiring(brand, photos,
                () -> new TripCardCommands().cards(instance, null).getFirst());
        Assert.assertEquals(card.getFallbackUrl(), ACME_UPLOAD, "The upload, never the typed link preview");
        Assert.assertEquals(card.getState(), TripCardCommands.State.REGISTER);
        final ArgumentCaptor<Organization> asked = ArgumentCaptor.forClass(Organization.class);
        Mockito.verify(brand).lookOf(asked.capture());
        Assert.assertEquals(asked.getValue().getId().getValue(), FakeData.ACME_ORG_ID);
    }

    @Test
    public void theOrganizationIsNamedOnASharedSiteOnly() {
        final Trip named = trip("named", 10);
        final Trip unnamed = trip("unnamed", 20);
        unnamed.setProvider(" ");
        listed(named, unnamed);
        Assert.assertEquals(cards.cards(instance, null).get(0).getOrgName(), "CFPW");
        Assert.assertNull(cards.cards(instance, null).get(1).getOrgName(), "Nothing to name");

        requestMap.clear();
        site = SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID), "acme", "acme.unitetrip.com");
        Assert.assertNull(cards.cards(instance, null).get(0).getOrgName(), "On its own site every trip is the org's");
    }

    @Test
    public void helpersAndTheDefaultWiring() {
        Assert.assertTrue(new TripCardCommands().cards(null, null).isEmpty(), "The CDI constructor builds");
    }

    /**
     * The featured card is chosen by CALENDAR day, like the sidebar countdown: the server's clock is UTC, so at
     * noon there a trip starting at 00:00 today has "started" by the instant while it is still the eve of the
     * departure, or its morning, for a viewer in the Americas.
     */
    @Test
    public void aTripStartingTodayIsStillTheNextDeparture() {
        final Trip today = Trip.builder().id("today").title("2026 Sep: Today")
                .startDate(NOW.toLocalDate().atStartOfDay()).endDate(NOW.plusDays(9)).build();
        final Trip later = trip("later", 30);
        listed(today, later);
        Assert.assertSame(cards.featured(instance, null).getTrip(), today, "Midnight today has not left the day");

        requestMap.clear();
        final Trip yesterday = Trip.builder().id("yesterday").title("2026 Aug: Yesterday")
                .startDate(NOW.toLocalDate().atStartOfDay().minusMinutes(1)).endDate(NOW.plusDays(9)).build();
        listed(yesterday, later);
        Assert.assertSame(cards.featured(instance, null).getTrip(), later, "Yesterday's departure has gone");

        requestMap.clear();
        final Trip undated = Trip.builder().id("undated").title("Undated").build();
        undated.setStartDate(null);   // the builder defaults one
        listed(undated, later);
        Assert.assertSame(cards.featured(instance, null).getTrip(), later, "A trip with no start date is never next");
    }

    // --- By organization (the section's Layout property, owner 2026-12-26) ---

    private static final String ACME_SITE = "https://acme.unitetrip.com/";
    private static final String ACME_LOGO = "http://acme.localhost:8080/branding-photos/"
            + BrandingPhotos.keyFor(FakeData.ACME_ORG_ID, "logo", 9L, "png");

    /** The bean with the two facts only a By organization listing reads made explicit. */
    private TripCardCommands grouping() {
        return new TripCardCommands(() -> trips, () -> registrations, () -> pages, () -> pictures,
                org -> orgImage, () -> site, () -> NOW, () -> requestMap,
                org -> FakeData.ACME_ORG_ID.equals(org.getId().getValue()) ? ACME_LOGO : null,
                org -> "https://" + org.getSlug() + ".unitetrip.com/");
    }

    private static Trip tripOf(final String id, final int startInDays, final String orgId) {
        final Trip trip = trip(id, startInDays);
        trip.setOrgId(orgId);
        return trip;
    }

    private void values(final Map<String, String> values) {
        Mockito.when(instance.getValues()).thenReturn(values);
    }

    @Test
    public void aSectionDrawsByOrganizationOnlyWhenItsLayoutSaysSo() {
        Assert.assertFalse(cards.byOrganization(null));
        Assert.assertFalse(cards.byOrganization(instance), "no values at all: the picture cards");
        values(Map.of(TripCardCommands.PROP_LAYOUT, TripCardCommands.LAYOUT_CARDS));
        Assert.assertFalse(cards.byOrganization(instance));
        values(Map.of(TripCardCommands.PROP_LAYOUT, " " + TripCardCommands.LAYOUT_ORGANIZATIONS + " "));
        Assert.assertTrue(cards.byOrganization(instance), "a stray space is forgiven, like every listing property");
    }

    @Test
    public void tripsAreGroupedByTheirOrganizationInListingOrder() {
        final Trip acme1 = tripOf("acme1", 10, FakeData.ACME_ORG_ID);
        final Trip cfpw1 = tripOf("cfpw1", 20, FakeData.CFPW_ORG_ID);
        final Trip acme2 = tripOf("acme2", 30, FakeData.ACME_ORG_ID);
        final Trip acme3 = tripOf("acme3", 40, FakeData.ACME_ORG_ID);
        final Trip acme4 = tripOf("acme4", 50, FakeData.ACME_ORG_ID);
        listed(acme1, cfpw1, acme2, acme3, acme4);
        final TripCardCommands grouped = grouping();

        final List<TripCardCommands.OrgGroup> groups = grouped.organizations(instance, null);
        Assert.assertEquals(groups.size(), 2, "one block per organization");
        final TripCardCommands.OrgGroup acme = groups.get(0);
        Assert.assertEquals(acme.getName(), "Acme Inc", "the organization with the soonest trip leads");
        Assert.assertEquals(acme.getSiteUrl(), ACME_SITE);
        Assert.assertEquals(acme.getSiteHost(), "acme.unitetrip.com");
        Assert.assertEquals(acme.getLogoUrl(), ACME_LOGO);
        Assert.assertSame(acme.getLead().getTrip(), acme1, "its first listed trip leads the block");
        Assert.assertEquals(acme.getCards().stream().map(card -> card.getTrip().getId()).toList(),
                List.of("acme1", "acme2", "acme3"), "three by default, in listing order");
        Assert.assertEquals(acme.getMore(), 1, "the fourth is left to the organization's own site");

        final TripCardCommands.OrgGroup cfpw = groups.get(1);
        Assert.assertEquals(cfpw.getCards().size(), 1);
        Assert.assertEquals(cfpw.getMore(), 0);
        Assert.assertNull(cfpw.getLogoUrl(), "no uploaded logo: the block shows the name alone");
        Assert.assertSame(grouped.organizations(instance, null), groups, "memoized for the request");
        Mockito.verify(trips, Mockito.times(1)).getPublicTripsFor(instance);
        Assert.assertTrue(grouped.organizations(null, null).isEmpty(), "No section, no blocks");
    }

    /**
     * A public trip stays listed until a week after it ends, oldest start first. One already under way must not
     * lead its organization's block, take a row of the cap from a trip still to come, or put its organization
     * ahead of one whose trip leaves sooner.
     */
    @Test
    public void aTripAlreadyUnderWayNeverLeadsABlockNorCostsAnUpcomingTripItsRow() {
        final Trip acmeGone = tripOf("acmeGone", -3, FakeData.ACME_ORG_ID);
        final Trip cfpwNext = tripOf("cfpwNext", 5, FakeData.CFPW_ORG_ID);
        final Trip acme1 = tripOf("acme1", 10, FakeData.ACME_ORG_ID);
        final Trip acme2 = tripOf("acme2", 20, FakeData.ACME_ORG_ID);
        final Trip acme3 = tripOf("acme3", 30, FakeData.ACME_ORG_ID);
        listed(acmeGone, cfpwNext, acme1, acme2, acme3);

        final List<TripCardCommands.OrgGroup> groups = grouping().organizations(instance, null);
        Assert.assertEquals(groups.stream().map(TripCardCommands.OrgGroup::getName).toList(),
                List.of("CFPW", "Acme Inc"), "the organization whose next departure is soonest leads");
        final TripCardCommands.OrgGroup acme = groups.get(1);
        Assert.assertSame(acme.getLead().getTrip(), acme1, "the block leads with its next departure");
        Assert.assertEquals(acme.getCards().stream().map(card -> card.getTrip().getId()).toList(),
                List.of("acme1", "acme2", "acme3"), "the cap goes to the trips still to start");
        Assert.assertEquals(acme.getMore(), 1, "the trip under way is the one left to the organization's site");

        requestMap.clear();
        listed(acmeGone);
        final TripCardCommands.OrgGroup only = grouping().organizations(instance, null).getFirst();
        Assert.assertSame(only.getLead().getTrip(), acmeGone, "with nothing still to start, what is listed leads");
    }

    /** The lead trip of each block, in the order the blocks are drawn. */
    private List<String> leads() {
        requestMap.clear();
        return grouping().organizations(instance, null).stream()
                .map(group -> group.getLead().getTrip().getId()).toList();
    }

    /**
     * The section's author may put the organizations in order: the ones the order names come first, as named, and
     * the rest follow as before, soonest departure first. The order is kept whatever the section says to go by,
     * and is used only when it says so.
     */
    @Test
    public void anAuthorsOrderPutsTheOrganizationsItNamesFirst() {
        final Trip legacy = trip("legacy1", 5);
        legacy.setProvider("Old Tours");
        listed(legacy, tripOf("acme1", 10, FakeData.ACME_ORG_ID), tripOf("cfpw1", 20, FakeData.CFPW_ORG_ID),
                tripOf("beta1", 30, FakeData.BETA_ORG_ID));
        final String betaThenCfpw = " " + FakeData.BETA_ORG_ID + ", " + FakeData.CFPW_ORG_ID;

        Assert.assertEquals(leads(), List.of("legacy1", "acme1", "cfpw1", "beta1"), "soonest departure first");
        values(Map.of(TripCardCommands.PROP_ORG_ORDER_LIST, betaThenCfpw));
        Assert.assertEquals(leads(), List.of("legacy1", "acme1", "cfpw1", "beta1"),
                "an order is kept with every save, and does nothing until the section says to use it");
        values(Map.of(TripCardCommands.PROP_ORG_ORDER, TripCardCommands.ORDER_DEPARTURE,
                TripCardCommands.PROP_ORG_ORDER_LIST, betaThenCfpw));
        Assert.assertEquals(leads(), List.of("legacy1", "acme1", "cfpw1", "beta1"));

        values(Map.of(TripCardCommands.PROP_ORG_ORDER, TripCardCommands.ORDER_CHOSEN,
                TripCardCommands.PROP_ORG_ORDER_LIST, betaThenCfpw));
        Assert.assertEquals(leads(), List.of("beta1", "cfpw1", "legacy1", "acme1"),
                "the named organizations in their order, then the rest, soonest first");
        values(Map.of(TripCardCommands.PROP_ORG_ORDER, TripCardCommands.ORDER_CHOSEN,
                TripCardCommands.PROP_ORG_ORDER_LIST, "no-such-org," + FakeData.CFPW_ORG_ID));
        Assert.assertEquals(leads(), List.of("cfpw1", "legacy1", "acme1", "beta1"),
                "an organization with nothing listed takes no place");
        values(Map.of(TripCardCommands.PROP_ORG_ORDER, TripCardCommands.ORDER_CHOSEN));
        Assert.assertEquals(leads(), List.of("legacy1", "acme1", "cfpw1", "beta1"), "no order set yet");
    }

    @Test
    public void theSectionSaysHowManyTripsEachBlockLists() {
        listed(tripOf("a1", 10, FakeData.ACME_ORG_ID), tripOf("a2", 20, FakeData.ACME_ORG_ID));
        values(Map.of(TripCardCommands.PROP_PER_ORG, "1"));
        final TripCardCommands.OrgGroup one = grouping().organizations(instance, null).getFirst();
        Assert.assertEquals(one.getCards().size(), 1);
        Assert.assertEquals(one.getMore(), 1);

        for (final String nonsense : new String[] {"", "0", "-2", "many"}) {
            requestMap.clear();
            values(Map.of(TripCardCommands.PROP_PER_ORG, nonsense));
            Assert.assertEquals(grouping().organizations(instance, null).getFirst().getCards().size(), 2,
                    "'" + nonsense + "' falls back to " + TripCardCommands.DEFAULT_PER_ORG);
        }
    }

    /** Legacy trips with no organization share a block per provider name, which has no site and no logo. */
    @Test
    public void tripsWithNoOrganizationGroupByTheirProvider() {
        final Trip tours = tripOf("tours", 10, null);
        tours.setProvider(" Old Tours ");
        final Trip same = tripOf("same", 20, " ");
        same.setProvider("Old Tours");
        final Trip nobody = tripOf("nobody", 30, null);
        nobody.setProvider(null);
        final Trip gone = tripOf("gone", 40, "no-such-organization");
        listed(tours, same, nobody, gone);

        final List<TripCardCommands.OrgGroup> groups = grouping().organizations(instance, null);
        Assert.assertEquals(groups.stream().map(TripCardCommands.OrgGroup::getName).toList(),
                List.of("Old Tours", "", "CFPW"), "an organization that cannot be read is named by its provider");
        Assert.assertEquals(groups.getFirst().getCards().size(), 2);
        for (final TripCardCommands.OrgGroup group : groups) {
            Assert.assertNull(group.getSiteUrl());
            Assert.assertNull(group.getSiteHost());
            Assert.assertNull(group.getLogoUrl());
        }
    }

    @Test
    public void aBlockLinksToAnOrganizationsSiteUnlessTheRequestIsAlreadyThere() {
        listed(tripOf("a1", 10, FakeData.ACME_ORG_ID), tripOf("x1", 20, FakeData.EXTERNAL_ORG_ID));
        site = SiteContext.org(Organization.Id.from(FakeData.ACME_ORG_ID), "acme", "acme.unitetrip.com");
        final List<TripCardCommands.OrgGroup> groups = grouping().organizations(instance, null);
        Assert.assertNull(groups.get(0).getSiteUrl(), "this IS Acme's site");

        // With no site to send a reader on to, the block is the only place its trips are listed: all of them.
        requestMap.clear();
        listed(tripOf("a1", 10, FakeData.ACME_ORG_ID), tripOf("a2", 20, FakeData.ACME_ORG_ID));
        values(Map.of(TripCardCommands.PROP_PER_ORG, "1"));
        final TripCardCommands.OrgGroup own = grouping().organizations(instance, null).getFirst();
        Assert.assertEquals(own.getCards().size(), 2, "the cap is for a block that links onward");
        Assert.assertEquals(own.getMore(), 0);
        final Organization external = TripCommands.ownerOf(FakeData.EXTERNAL_ORG_ID).orElseThrow();
        Assert.assertEquals(groups.get(1).getSiteUrl() != null, external.hasOwnSite(),
                "another organization links to its site exactly when it has one");

        Assert.assertNull(TripCardCommands.hostOf(null));
        Assert.assertEquals(TripCardCommands.hostOf("http://acme.localhost:8080/"), "acme.localhost:8080");
        Assert.assertEquals(TripCardCommands.hostOf("https://centerforpeacewest.com"), "centerforpeacewest.com");
        Assert.assertEquals(TripCardCommands.hostOf("acme.example/home"), "acme.example");
    }

    @Test
    public void theSectionsTripLinksPropertyChoosesTheLinkRule() {
        final Trip only = trip("only", 10);
        listed(only);
        Mockito.when(trips.ownSiteTripUrlFor(ArgumentMatchers.any(Trip.class), ArgumentMatchers.anyBoolean()))
                .thenReturn("https://acme.unitetrip.com/trip/tripDetails.jsf?trip=only");

        values(Map.of(TripCardCommands.PROP_TRIP_LINKS, TripCardCommands.LINKS_ORG_CHOICE));
        Assert.assertEquals(cards.cards(instance, null).getFirst().getUrl(), "/trip/tripDetails.jsf?trip=only");
        requestMap.clear();
        values(Map.of(TripCardCommands.PROP_TRIP_LINKS, TripCardCommands.LINKS_OWN_SITE));
        Assert.assertEquals(cards.cards(instance, null).getFirst().getUrl(),
                "https://acme.unitetrip.com/trip/tripDetails.jsf?trip=only");
        Mockito.verify(trips).ownSiteTripUrlFor(only, false);
    }

    @Test
    public void aTripsLanguageIsNamedOnlyWhenItIsNotTheReaders() {
        final Trip english = trip("english", 10);
        english.setLanguage(org.paulsens.trip.model.Language.English);
        final Trip spanish = trip("spanish", 20);
        spanish.setLanguage(org.paulsens.trip.model.Language.Spanish);
        Assert.assertNull(cards.otherLanguage(null));
        Assert.assertNull(cards.otherLanguage(english), "the reader's own language needs no mark");
        Assert.assertEquals(cards.otherLanguage(spanish), org.paulsens.trip.model.Language.Spanish.getDisplayName());
    }

    /** A logo follows the cards' rule for a cover's stand-in: only an image the organization uploaded here. */
    @Test
    public void onlyAnUploadedLogoIsShown() throws Exception {
        final BrandCommands brand = new BrandCommands();
        final BrandingPhotos photos = localPhotos();
        Assert.assertEquals(TripCardCommands.brandLogoOf(acmeWith(Map.of(
                KnownSettings.SITE_LOGO_URL.getName(), ACME_LOGO)), brand, photos), ACME_LOGO);
        Assert.assertNull(TripCardCommands.brandLogoOf(acmeWith(Map.of(
                KnownSettings.SITE_LOGO_URL.getName(), TYPED)), brand, photos), "a typed address on another host");
        Assert.assertNull(TripCardCommands.brandLogoOf(acmeWith(Map.of()), brand, photos), "no logo chosen");
    }

    /** The bean as CDI builds it reads the logo by that rule and the site's address from the organization. */
    @Test
    public void theDefaultWiringReadsTheOrganizationsLogoAndSite() throws Exception {
        listed(tripOf("a1", 30, FakeData.ACME_ORG_ID));
        final BrandCommands brand = Mockito.mock(BrandCommands.class);
        Mockito.when(brand.lookOf(ArgumentMatchers.any())).thenReturn(new BrandCommands.OrgLook(null, false, null,
                ACME_LOGO, null, null, null, null, null, null, null, null, null, null));
        final BrandingPhotos photos = localPhotos();

        final TripCardCommands.OrgGroup acme = withDefaultWiring(brand, photos,
                () -> new TripCardCommands().organizations(instance, null).getFirst());
        Assert.assertEquals(acme.getLogoUrl(), ACME_LOGO);
        Assert.assertTrue(acme.getSiteUrl().endsWith("/"), acme.getSiteUrl());
        Assert.assertTrue(acme.getSiteUrl().contains("acme"), acme.getSiteUrl());
        Assert.assertNotNull(acme.getSiteHost());
    }

    /** {@code body}'s answer with the beans the CDI constructor looks up answering this test's mocks. */
    private <T> T withDefaultWiring(final BrandCommands brand, final BrandingPhotos photos,
            final java.util.function.Supplier<T> body) {
        try (MockedStatic<Beans> beans = Mockito.mockStatic(Beans.class)) {
            beans.when(() -> Beans.get(TripCommands.class)).thenReturn(trips);
            beans.when(() -> Beans.get(TripPageCommands.class)).thenReturn(pages);
            beans.when(() -> Beans.get(BrandCommands.class)).thenReturn(brand);
            beans.when(() -> Beans.get(BrandingPhotos.class)).thenReturn(photos);
            return body.get();
        }
    }
}
