package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import lombok.Getter;
import org.paulsens.trip.action.ChatCommands;
import org.paulsens.trip.action.ChatPhotos;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.DemoTripPictures;
import org.paulsens.trip.action.TripEventComposer;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.MarketingPageBootstrap;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.SiteMenu;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.metrics.DemoMetrics;
import org.paulsens.trip.model.Address;
import org.paulsens.trip.model.Airport;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.OptionChoice;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Person.Sex;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.WaiverVersion;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.security.ProcessorSecrets;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

public final class FakeData {

    private FakeData() {
    }

    @Getter
    private static List<Person> fakePeople;
    @Getter
    private static List<Trip> fakeTrips;

    /**
     * Whether this JVM is in local mode.
     *
     * <p>Delegates to {@link LocalMode}, which resolves the answer once at context startup. This used to read
     * {@code FacesContext} directly and report local whenever there was none -- so every non-request thread in a
     * real deployment (a startup listener, a JAX-RS resource, a scheduled task) said "local", and whichever of
     * them reached the {@code DAO} singleton first made the whole deployment serve fake data. See
     * {@link LocalMode} for the incident and why the default is now production.
     */
    public static boolean isLocal() {
        return LocalMode.isLocal();
    }

    /**
     * Builds the fake people and trips afresh (new person ids). Under the lock a seed runs under
     * ({@code DAO.class}), so the lists are never replaced beneath a seed that is walking them.
     */
    public static void initFakeData() {
        synchronized (DAO.class) {
            fakePeople = initFakePeople();
            fakeTrips = initFakeTrips();
        }
    }

    /**
     * Seeds the fake data again, from fresh lists: {@link #initFakeData()} and {@link #addFakeData()} as ONE
     * step, for a test class that needs the fixtures back after another class cleared them.
     *
     * <p>It runs alone. {@link DAO#getInstance()} publishes its instance BEFORE it seeds and answers a later
     * caller without waiting, and the first caller in a JVM can be a background thread (an audit sink's
     * writer), so a seed may be running when a test asks for its own. Two seeds at once each find a row
     * missing and each write it, and the second conditional write is refused. This method holds the lock that
     * first seed holds ({@code DAO.class}) across both halves: it starts only after a running seed has
     * finished, and no other seed runs or replaces the lists between its two calls. Asking for the instance
     * first would not wait, and locking the second half alone would still replace the lists beneath the seed
     * that is running.
     *
     * <p>No fork of a seed may ask for this lock (the seeding thread waits for its forks). They never do: the
     * instance is published, on the seeding thread, before the first fork starts.
     */
    public static void reseed() {
        synchronized (DAO.class) {
            initFakeData();
            addFakeData();
        }
    }

    /**
     * The fake datastore for local mode and tests.
     *
     * <p>Every table answers the way {@link Persistence}'s defaults do -- empty reads, successful writes --
     * EXCEPT {@code audit}, which is backed by a real in-memory table.
     *
     * <p>The exception is needed because {@link AuditDAO} is deliberately uncached, so it is the one DAO whose
     * reads go all the way to the datastore. With the plain fake, an audit record written locally could never
     * be read back: the admin page would be permanently empty on a laptop, and any test of it could only ever
     * assert that the page renders -- not that the feature works. Which is exactly the gap that let a
     * reserved-word bug reach production.
     */
    public static Persistence createFakePersistence() {
        return new InMemoryPersistence();
    }

    public static Persistence createFakePersistenceWithQueryMonitor(
            final Consumer<Consumer<QueryRequest.Builder>> whenQueryCalled) {
        return new Persistence() {
            @Override
            public QueryResponse query(final Consumer<QueryRequest.Builder> queryRequest) {
                whenQueryCalled.accept(queryRequest);
                return QueryResponse.builder().items(new ArrayList<>()).build();
            }
        };
    }

    /**
     * Writes the fake rows, skipping what is already there. Under the lock a seed runs under
     * ({@code DAO.class}): a caller that arrives while another thread seeds waits, then finds those rows and
     * adds nothing twice. A class that also wants fresh lists asks {@link #reseed()}.
     */
    public static void addFakeData() {
        synchronized (DAO.class) {
            addFakeDataLocked();
        }
    }

    private static void addFakeDataLocked() {
        if (isLocal()) {
            // Setup some sample data
            FakeData.getFakePeople().forEach(FakeData::seedPerson);
            addFakeAirports();
            addFakeMedia();
            addFakePrivileges();
            addFakeContent();
            // Orgs BEFORE the trips and the family: a trip's roster holds members of its organization only
            // (TripDAO refuses anyone else), and Lucy, created with the family, joins CFPW herself.
            addFakeOrgs();
            repairOrgEdges();
            FakeData.getFakeTrips().forEach(FakeData::seedTrip);
            addFakeFamily();
            seatLucyOnSpringDemo();
            addFakeConferenceRegistrations();
            addPicturedTripRegistrations();
            seedConferencePage();
            addFakeLodging();
            relaxChatLimitsForFakeTrips();
            addEndedAlbumChatGuest();
            addOldDeletedPerson();
            // The metrics dashboard's demo week (two servers, a deploy two days ago); once per JVM, outside t1:.
            DemoMetrics.seedOnce(DAO.getInstance().getCacheClient(), Instant.now());
        }
    }

    /**
     * The airports the seeded flights and the browser tests fly between, each with its real zone, so the flight
     * editor's picker has something to offer locally. Rows a re-seed finds are kept.
     */
    private static void addFakeAirports() {
        final List<Airport> airports = List.of(
                new Airport("SEA", "Seattle-Tacoma International", "America/Los_Angeles", null, null),
                new Airport("PDX", "Portland International", "America/Los_Angeles", null, null),
                new Airport("SFO", "San Francisco International", "America/Los_Angeles", null, null),
                new Airport("PHX", "Phoenix Sky Harbor International", "America/Phoenix", null, null),
                new Airport("EWR", "Newark Liberty International", "America/New_York", null, null),
                new Airport("JFK", "John F. Kennedy International", "America/New_York", null, null),
                new Airport("LHR", "London Heathrow", "Europe/London", null, null),
                new Airport("LGW", "London Gatwick", "Europe/London", null, null),
                new Airport("KEF", "Keflavik International", "Atlantic/Reykjavik", null, null),
                new Airport("FRA", "Frankfurt am Main", "Europe/Berlin", null, null),
                new Airport("FCO", "Rome Fiumicino", "Europe/Rome", null, null),
                new Airport("IST", "Istanbul", "Europe/Istanbul", null, null),
                new Airport("ZAG", "Zagreb Franjo Tudman", "Europe/Zagreb", null, null),
                new Airport("SPU", "Split", "Europe/Zagreb", null, null),
                new Airport("DBV", "Dubrovnik", "Europe/Zagreb", null, null),
                new Airport("SJJ", "Sarajevo International", "Europe/Sarajevo", null, null));
        for (final Airport airport : airports) {
            try {
                DAO.getInstance().addAirport(airport);
            } catch (final IOException ex) {
                throw new IllegalStateException("Fake airport seed: could not save " + airport.code(), ex);
            }
        }
    }

    private static void seedPerson(final Person person) {
        try {
            DAO.getInstance().savePerson(person);
        } catch (final IOException ex) {
            throw new IllegalStateException("Should have worked...");
        }
    }

    private static void seedTrip(final Trip trip) {
        try {
            if (!Boolean.TRUE.equals(DAO.getInstance().saveTrip(trip))) {
                throw new IllegalStateException("Fake trip seed: could not save " + trip.getId());
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Should have worked...");
        }
    }

    /**
     * The lodging demo: "Pansion Dragićević" with the exact inventory the old hard-coded rooms page listed
     * (floors 0, 1, 2; the notes are the pansion's own), one PER_ROOM offer on the Spring Demo trip tracking
     * its existing LODGING event, Dave (user5) alone in room 114 for the whole stay, and Matt (user6)
     * joining him four days later under his OWN reservation -- the late-arriver case the itinerary override
     * exists for. Bills recompute, so the local ledger shows lodging rows. Through the REAL writers, as a site
     * admin, and idempotent (the accommodation's fixed id is the guard). The two people are deliberately the
     * ones no legacy room test writes a free-text room for.
     */
    private static void addFakeLodging() {
        final Person admin = DAO.getInstance().getPersonByEmail(localEmail("admin"), Cached.NO);
        if (admin == null) {
            return;
        }
        final org.paulsens.trip.action.LodgingCommands lodging = new org.paulsens.trip.action.LodgingCommands(
                () -> new org.paulsens.trip.action.Caller(admin.getId(), true,
                        org.paulsens.trip.audit.AuditActor.system(),
                        new org.paulsens.trip.action.PrivilegeCommands()));
        if (DAO.getInstance().getAccommodation(
                org.paulsens.trip.model.Accommodation.Id.from(CFPW_ACCOMMODATION_ID), Cached.NO).isEmpty()) {
            seedPansion(lodging, admin);
        }
        if (DAO.getInstance().getRatePlan(CFPW_ACCOMMODATION_ID,
                org.paulsens.trip.model.RatePlan.Id.from(CFPW_RATE_PLAN_ID), Cached.NO).isEmpty()) {
            seedRatePlan(lodging.findAccommodation(CFPW_ACCOMMODATION_ID), admin);
        }
        // Reservations are guarded separately: every initFakeData mints fresh person ids (the trips are
        // re-saved with them), so the CURRENT Dave and Matt must hold the demo reservations, whoever held
        // them under the previous ids.
        final String offerId = lodging.defaultOfferId(FAKE_TRIP_ID);
        // From the static people list, not the email index: these are the ids the re-saved roster holds.
        final Person dave = fakePersona("user5");
        final Person matt = fakePersona("user6");
        if (offerId.isEmpty() || dave == null || matt == null) {
            throw new IllegalStateException("Fake lodging seed: the offer or the user5/user6 personas are missing");
        }
        // Matt is the Pansion's Hotel Operator (accommodationAdmin on it) as well as a guest: signing in as
        // user6 exercises the cross-org operator view (Admin > Lodging > Trips, the Assignments board, no
        // prices), while Ken (user2) stays the internal lodgingAdmin@CFPW. Idempotent: the row dedups holders.
        if (!lodging.addManager(CFPW_ACCOMMODATION_ID, matt.getId())) {
            throw new IllegalStateException("Fake lodging seed: could not make Matt the Pansion's operator");
        }
        final org.paulsens.trip.model.ReservationOffer offer = lodging.findOffer(FAKE_TRIP_ID, offerId);
        final String room114 = lodging.findAccommodation(CFPW_ACCOMMODATION_ID).getRooms().stream()
                .filter(room -> "114".equals(room.getRoomNumber())).findFirst().orElseThrow().getId();
        if (lodging.activeReservationsFor(FAKE_TRIP_ID, dave.getId()).isEmpty()) {
            seedReservation(lodging, offer, dave, room114, 0, null);
        }
        if (lodging.activeReservationsFor(FAKE_TRIP_ID, matt.getId()).isEmpty()) {
            seedReservation(lodging, offer, matt, room114, 4, "Arrives four days after the group (late flight).");
        }
    }

    private static void seedPansion(final org.paulsens.trip.action.LodgingCommands lodging, final Person admin) {
        final org.paulsens.trip.model.Accommodation pansion = org.paulsens.trip.model.Accommodation.builder()
                .id(org.paulsens.trip.model.Accommodation.Id.from(CFPW_ACCOMMODATION_ID))
                .name("Pansion Dragićević")
                .description("Family-run pansion at the foot of Apparition Hill; 2 singles, 15 doubles, 3 triples.")
                .address(pansionAddress())
                .email("pansion@example.com").phone("+387 36 651 000").website("https://pansion.example")
                .orgIds(List.of(Organization.Id.from(CFPW_ORG_ID)))
                .createdBy(admin.getId()).created(LocalDateTime.now())
                .build();
        seedPansionInventory(pansion);
        final Person.Id contact = lodging.findOrCreateContact("pansion@example.com", "Ivan Dragićević", CFPW_ORG_ID);
        pansion.setContactId(contact);
        try {
            if (!DAO.getInstance().saveAccommodation(pansion)) {
                throw new IllegalStateException("Fake lodging seed: could not save the pansion");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake lodging seed: could not save the pansion", ex);
        }
        if (contact == null || !lodging.addManager(CFPW_ACCOMMODATION_ID, contact)
                || !lodging.addManager(CFPW_ACCOMMODATION_ID, admin.getId())) {
            throw new IllegalStateException("Fake lodging seed: could not grant accommodationAdmin");
        }
        final org.paulsens.trip.action.LodgingViews.OfferForm offer =
                new org.paulsens.trip.action.LodgingViews.OfferForm();
        offer.setName("Double room, shared");
        offer.setAccommodationId(CFPW_ACCOMMODATION_ID);
        offer.setRoomTypeIds(new java.util.ArrayList<>(java.util.List.of(pansion.getRoomTypes().get(1).getId())));
        offer.setTripEventId(FAKE_TRIP_LODGING_EVENT_ID);
        offer.setPricingModel("PER_ROOM");
        offer.setNightlyPrice(60.0);
        // The hotel's cost equals the price (no extras): the demo trip's Room Invoice renders, and the browser
        // tests' $720 (12 nights x $60) holds on either side.
        offer.setCostKnown(true);
        offer.setCostPricingModel("PER_ROOM");
        offer.setCostNightlyPrice(60.0);
        offer.setValidFrom(fakeStayStart().toLocalDate().atStartOfDay());
        offer.setValidUntil(fakeStayEnd().toLocalDate().atTime(23, 59));
        offer.setDefaultStart(fakeStayStart());
        offer.setDefaultEnd(fakeStayEnd());
        offer.setCancelFeeKind("PERCENT");
        offer.setCancelFeeAmount(10.0);
        offer.setPolicyHtml("<p>Cancellations within 30 days of arrival forfeit 10% of the stay.</p>");
        if (!lodging.saveOffer(FAKE_TRIP_ID, offer)) {
            throw new IllegalStateException("Fake lodging seed: could not save the offer");
        }
    }

    /**
     * The Pansion's rate plan, straight through the DAO (the command path mints a random id; the webtests need
     * this one fixed). Cost $50 per room plus a fixed "City tax" over calendar 2027 -- a plan carries the
     * hotel's side only.
     */
    private static void seedRatePlan(final org.paulsens.trip.model.Accommodation pansion, final Person admin) {
        final List<String> typeIds = new ArrayList<>();
        for (final org.paulsens.trip.model.RoomType type : pansion.getRoomTypes()) {
            typeIds.add(type.getId());
        }
        final org.paulsens.trip.model.RatePlan plan = org.paulsens.trip.model.RatePlan.builder()
                .id(org.paulsens.trip.model.RatePlan.Id.from(CFPW_RATE_PLAN_ID))
                .accommodationId(pansion.getId())
                .name("Hotel rate 2027")
                .roomTypeIds(typeIds)
                // Dated, not open: a plan that covers every trip would leave "no plan covers this trip's dates"
                // untestable in the browser suite.
                .validFrom(java.time.LocalDate.of(2027, 1, 1))
                .validUntil(java.time.LocalDate.of(2027, 12, 31))
                .cost(new org.paulsens.trip.model.RateSchedule(org.paulsens.trip.model.PricingModel.PER_ROOM, 5000L,
                        null, 0L))
                .costExtras(List.of(new org.paulsens.trip.model.CostExtra("City tax",
                        org.paulsens.trip.model.CostExtra.Basis.FIXED, 1200L)))
                .notes("Rate the pansion quoted for the 2027 season.")
                .createdBy(admin.getId()).created(LocalDateTime.now())
                .build();
        try {
            if (!Boolean.TRUE.equals(DAO.getInstance().saveRatePlan(plan))) {
                throw new IllegalStateException("Fake lodging seed: could not save the rate plan");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake lodging seed: could not save the rate plan", ex);
        }
    }

    private static void seedReservation(final org.paulsens.trip.action.LodgingCommands lodging,
            final org.paulsens.trip.model.ReservationOffer offer, final Person who, final String roomId,
            final int daysLate, final String notes) {
        final org.paulsens.trip.action.LodgingViews.ReservationForm form =
                new org.paulsens.trip.action.LodgingViews.ReservationForm();
        form.setOfferId(offer.getId().getValue());
        form.setPersonIds(List.of(who.getId().getValue()));
        form.setStart(offer.getDefaultStart().plusDays(daysLate));
        form.setEnd(offer.getDefaultEnd());
        form.setRoomId(roomId);
        form.setNotes(notes);
        if (lodging.createReservations(FAKE_TRIP_ID, form) != 1) {
            throw new IllegalStateException("Fake lodging seed: could not reserve for " + who.getEmail());
        }
    }

    /**
     * The demo trip's hotel stay: check in on day 48 at 3pm, check out on day 60 at 10am. The LODGING event
     * and the lodging option that tracks it MUST agree on these to the minute. When they differ, every
     * occupant's itinerary says "(dates from your reservation)" -- a hint meant to mark the late arriver,
     * not the four people who arrived with the group. The event used to take whatever time of day the seed
     * happened to run at, so it always differed.
     */
    private static LocalDateTime fakeStayStart() {
        return LocalDateTime.now().plusDays(48).withHour(15).withMinute(0).withSecond(0).withNano(0);
    }

    private static LocalDateTime fakeStayEnd() {
        return LocalDateTime.now().plusDays(60).withHour(10).withMinute(0).withSecond(0).withNano(0);
    }

    private static Person fakePersona(final String persona) {
        return getFakePeople().stream().filter(p -> localEmail(persona).equals(p.getEmail())).findFirst()
                .orElse(null);
    }

    private static Address pansionAddress() {
        final Address address = new Address("Podbrdo 25", "Medjugorje", null, "88266");
        address.setCountry("Bosnia and Herzegovina");
        return address;
    }

    /** The rooms page's old hard-coded table, room for room: number, max, note; floor = first digit. */
    private static final String[][] PANSION_ROOMS = {
        {"001", "2", "min 2"}, {"002", "3", "min 2"}, {"003", "2", ""}, {"004", "1", ""},
        {"005", "2", "small - single ok"},
        {"101", "2", "min 2 (big)"}, {"102", "2", "2 (1 bed)"}, {"103", "2", "min 2 (big)"}, {"104", "1", ""},
        {"105", "2", "small"}, {"106", "5", "5 (4 beds)"}, {"107", "2", "very nice"}, {"108", "1", "very nice"},
        {"109", "2", "2 (1 bed)"}, {"110", "2", "small but nice"}, {"111", "1", ""}, {"112", "2", "big"},
        {"114", "3", "garden balcony"}, {"115", "2", "app hill balcony, small bath"}, {"116", "2", "big"},
        {"117", "2", "terrace, hang clothes, big bath"},
        {"201", "2", "min 2"}, {"202", "4", "min 2 people"}, {"203", "2", "ok for single"},
        {"204", "2", "ok for single"}, {"205", "2", "ok for single"}, {"206", "2", "ok for single"},
        {"207", "2", "2 (1 bed)"},
    };

    private static void seedPansionInventory(final org.paulsens.trip.model.Accommodation pansion) {
        final java.util.Map<Integer, org.paulsens.trip.model.RoomType> byMax = new java.util.LinkedHashMap<>();
        byMax.put(1, org.paulsens.trip.model.RoomType.builder().name("Single").minPeople(1).maxPeople(1).build());
        byMax.put(2, org.paulsens.trip.model.RoomType.builder().name("Double").minPeople(1).maxPeople(2).build());
        byMax.put(3, org.paulsens.trip.model.RoomType.builder().name("Triple").minPeople(2).maxPeople(3).build());
        byMax.put(4, org.paulsens.trip.model.RoomType.builder().name("Quad").minPeople(2).maxPeople(4).build());
        byMax.put(5, org.paulsens.trip.model.RoomType.builder().name("Family").minPeople(3).maxPeople(5).build());
        pansion.getRoomTypes().addAll(byMax.values());
        for (final String[] row : PANSION_ROOMS) {
            final org.paulsens.trip.model.RoomType type = byMax.get(Integer.parseInt(row[1]));
            pansion.getRooms().add(org.paulsens.trip.model.Room.builder().roomNumber(row[0])
                    .floor(row[0].substring(0, 1)).roomTypeId(type.getId())
                    .notes(row[2].isEmpty() ? null : row[2]).build());
        }
    }

    /** The ceiling {@code ChatCommands.validate} enforces on a channel's burst/sustained limits. */
    private static final int MAX_CHAT_RATE_LIMIT = 10_000;

    /**
     * Gives the demo trips' chat channels limits no test run can trip.
     *
     * <p>The shipped burst limit is 5 messages per 10 SECONDS per person per channel, which is right for people
     * and wrong for a test suite: half a dozen classes drive the Spring Demo trip's channel as the same
     * admin, some through the REST client and some by clicking Send on the page, and the server counts them all
     * against one bucket. The API client paces itself, but it cannot see the page-driven sends, so whether a
     * class overruns depends purely on how the classes interleave -- which is why this passed locally for
     * months and then failed a deploy's integ stage, where the suite runs slower and lands differently. The
     * limiter's own behaviour is covered by {@code ChatRateLimiterTest} against explicit settings; nothing is
     * lost by keeping it out of the way here.
     *
     * <p>LOCAL MODE ONLY, like every other seed in this class: production channels keep the shipped defaults.
     */
    private static void relaxChatLimitsForFakeTrips() {
        final ChatCommands chat = new ChatCommands();
        for (final String tripId : List.of(FAKE_TRIP_ID, FAKE2_TRIP_ID)) {
            final ChatChannel channel = chat.ensureChannel(tripId, AuditActor.system());
            if (channel == null) {
                continue;   // chat disabled for this trip; nothing to relax
            }
            // Exactly the ceiling ChatCommands.validate allows ("Rate limits cannot exceed 10,000"), not a
            // number past it: the admin chat-settings page re-saves whatever it loaded, so a seeded value the
            // form would reject makes every Save on that page fail validation and go nowhere.
            DAO.getInstance().saveChatChannel(channel.withSettings(channel.getSettings().toBuilder()
                    .burstLimit(MAX_CHAT_RATE_LIMIT)
                    .sustainedLimit(MAX_CHAT_RATE_LIMIT)
                    .build()));
        }
    }

    /** The person local mode seeds as deleted the old way ({@link #addOldDeletedPerson}). */
    public static final String OLD_DELETED_PERSON_ID = "9d2b6f0e-41c7-4a35-b8e2-0f6a7c3d1e54";

    /**
     * One person the old trash icon soft-deleted: only the row was marked, so no lookup finds them, while a note
     * of theirs still names the id. No page or API makes such a row any more, and production has dozens, so local
     * mode and the browser tests need one for a site admin to finish or merge ({@code docs/person-delete.md},
     * "Existing orphans"). On no roster and in no organization, so nothing else here meets them. Written again on
     * every seed, which also puts back the name a finished removal marked.
     */
    private static void addOldDeletedPerson() {
        final Person old = Person.builder()
                .id(Person.Id.from(OLD_DELETED_PERSON_ID))
                .first("Olden")
                .last("Trashed")
                .email("olden.trashed@example.com")
                .build();
        old.delete();
        seedPerson(old);
        try {
            DAO.getInstance().savePersonDataValue(PersonDataValue.builder()
                    .userId(old.getId()).dataId(DataId.from("note-old-deleted"))
                    .type("note").content("left behind").build());
        } catch (final IOException ex) {
            throw new IllegalStateException("The old deleted person's note was not seeded.", ex);
        }
    }

    /**
     * Makes Matt (user6) an invited guest of the ended album trip's chat, off its roster: the guest row an invite
     * redemption writes (guest-marked JOINED) plus the reverse row that lists the chat among his. Rewritten on
     * every seed, since each one mints fresh person ids.
     */
    private static void addEndedAlbumChatGuest() {
        final Person matt = DAO.getInstance().getPersonByEmail(localEmail("user6"), Cached.NO);
        final ChatChannel channel = new ChatCommands().ensureChannel(ENDED_ALBUM_TRIP_ID, AuditActor.system());
        if (matt == null || channel == null) {
            return;
        }
        DAO.getInstance().saveChatMembership(ChatMembership.guestJoining(channel.getId(), matt.getId(),
                Instant.now(), "fake-seed"));
        DAO.getInstance().addGuestChatChannel(matt.getId(), channel.getId());
    }

    /**
     * Seeds Ken's (user2) family through the REAL {@code FamilyCommands} path -- Trinity (user4) linked as a
     * second manager, plus "Lucy", a created member with no email and no login -- so every boot exercises the
     * create/link/sync machinery and the family page has data to show. Guarded like {@link #savePrivilege}:
     * suite tests re-run addFakeData against a shared store, and a re-seed would duplicate members.
     */
    private static void addFakeFamily() {
        final Person ken = DAO.getInstance().getPersonByEmail(localEmail("user2"), Cached.NO);
        final Person trinity = DAO.getInstance().getPersonByEmail(localEmail("user4"), Cached.NO);
        if (ken == null || trinity == null || ken.getFamilyId() != null) {
            return;
        }
        // A site-admin caller acting as Ken: adminLink needs the privilege short-circuit, and there is no
        // FacesContext at seed time, so the command bean's test seam is the honest way in.
        final org.paulsens.trip.action.FamilyCommands commands = new org.paulsens.trip.action.FamilyCommands(
                new org.paulsens.trip.action.ConfigCommands(), new org.paulsens.trip.action.AuditCommands(),
                () -> new org.paulsens.trip.action.Caller(ken.getId(), true,
                        org.paulsens.trip.audit.AuditActor.system(),
                        new org.paulsens.trip.action.PrivilegeCommands()));
        // Same loud failure the other seeds use: silently-missing fake data wastes debugging time later.
        if (!commands.adminLink(ken.getId(), trinity.getId(), true)) {
            throw new IllegalStateException("Fake family seed: could not link Trinity");
        }
        if (commands.createFamilyMember("Lucy", "Paulsen", LocalDate.of(2016, 4, 12),
                Sex.Female, null, false) == null) {
            throw new IllegalStateException("Fake family seed: could not create Lucy");
        }
    }

    /**
     * Lucy travels on the Spring Demo trip (roster seat plus the Hotel stay), so the family switcher has
     * something to show: a manager acting as her sees a trip, an itinerary and a chat she can be spoken for in.
     * Ken (user2) is on that roster too, Trinity (user4) is not -- both manager shapes stay demoable. She is
     * also tenanted into CFPW like every other fake person, so a webtest fixture trip can seat her.
     *
     * <p>NOT inside the family seed's guard: the suite re-runs {@code addFakeData} against a shared store, which
     * re-saves every fake trip from scratch while the (guarded) family seed skips -- so her seat has to be
     * re-taken every run, idempotently, from the family that already exists.
     */
    private static void seatLucyOnSpringDemo() {
        final Person ken = DAO.getInstance().getPersonByEmail(localEmail("user2"), Cached.NO);
        final Person admin = DAO.getInstance().getPersonByEmail(localEmail("admin"), Cached.NO);
        final Person lucy = ken == null || ken.getFamilyId() == null ? null : familyMemberNamed(ken, "Lucy");
        if (lucy == null || admin == null) {
            throw new IllegalStateException("Fake family seed: Lucy or the admin persona is missing");
        }
        final org.paulsens.trip.action.OrgCommands orgs = new org.paulsens.trip.action.OrgCommands(
                () -> new org.paulsens.trip.action.Caller(admin.getId(), true,
                        org.paulsens.trip.audit.AuditActor.system(),
                        new org.paulsens.trip.action.PrivilegeCommands()));
        if (!orgs.isMember(CFPW_ORG_ID, lucy.getId()) && !orgs.addMember(CFPW_ORG_ID, lucy.getId())) {
            throw new IllegalStateException("Fake family seed: could not add Lucy to CFPW");
        }
        final Trip trip = DAO.getInstance().getTrip(FAKE_TRIP_ID, Cached.NO).orElse(null);
        if (trip == null) {
            throw new IllegalStateException("Fake family seed: the Spring Demo trip is missing");
        }
        if (!trip.getPeople().contains(lucy.getId())) {
            trip.getPeople().add(lucy.getId());
        }
        // Through the trip's own memoized event list: that is the list saveTrip writes.
        final TripEvent hotel = trip.getTripEvent(FAKE_TRIP_LODGING_EVENT_ID);
        if (hotel != null && !hotel.getParticipants().contains(lucy.getId())) {
            hotel.getParticipants().add(lucy.getId());
        }
        try {
            DAO.getInstance().saveTrip(trip);
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake family seed: could not put Lucy on the Spring Demo trip", ex);
        }
    }

    /** The member of {@code manager}'s family with this first name, or null. */
    private static Person familyMemberNamed(final Person manager, final String first) {
        final Family family = DAO.getInstance().getFamily(manager.getFamilyId(), Cached.NO).orElse(null);
        if (family == null) {
            return null;
        }
        for (final Person.Id memberId : family.getMemberIds()) {
            final Person member = DAO.getInstance().getPerson(memberId, Cached.NO).orElse(null);
            if (member != null && first.equals(member.getFirst())) {
                return member;
            }
        }
        return null;
    }

    /**
     * The fixed id of the seeded CFPW organization. A CONSTANT (not a minted UUID) so local mode and the
     * production migration script (`medjugorje/scripts/org-migrate.sh`) agree on the same id, and re-seeding
     * converges instead of duplicating. Same idea for the second tenant, "Acme Inc", which exists so the
     * org-isolation rules ("an Acme admin sees only Acme") are demonstrable and webtestable locally.
     */
    public static final String CFPW_ORG_ID = "5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1";
    public static final String ACME_ORG_ID = "a17c3b52-2e84-4d0b-9c66-08d94f2e6b73";
    /**
     * A second HOSTED org ("Beta Corp", site beta.localhost): the tenant-isolation tests need two org sites
     * to prove one never shows the other's content, while CFPW stays a shared-tier org (no site of its own)
     * exactly as in production -- the shared landing page lists CFPW by default and hosted orgs only when
     * curated in.
     */
    public static final String BETA_ORG_ID = "b2e5d7a1-4c39-4f8e-9a60-2d7c1e8f5b34";
    /** The platform's own organization (slug {@code www}): www.localhost is its site, the marketing page. */
    public static final String PLATFORM_ORG_ID = "c4f1e8d2-7a35-4b9c-8e21-5d6f0a3b7c19";
    /**
     * Another provider's organization, with no site of its own (the shared tier, like CFPW), that owns ONLY the
     * External Demo ({@link #PUB_EXT_1_TRIP_ID}). That trip had no organization until every trip had to have one
     * (2026-12-01); it keeps its shape: listed on the shared sites, not CFPW's, no roster.
     */
    public static final String EXTERNAL_ORG_ID = "eb55b648-de81-46b7-ab3e-3e80d6258ed6";
    /** The seeded Pansion (a global accommodation), fixed so re-seeds and webtests agree. */
    public static final String CFPW_ACCOMMODATION_ID = "e7a3c9d1-52b4-4f6e-8a1d-3c5b7e9f0a2d";

    /**
     * The Pansion's one seeded rate plan ("Hotel rate 2027": every room type, dated 2027-01-01..2027-12-31,
     * cost PER_ROOM $50 plus a FIXED "City tax" $12; a plan carries no participant price). NOT linked to the seeded
     * offer: the browser tests assert the offer's own $60 x 12 nights on both sides, and a linked offer would
     * follow the plan's $50 cost instead. Mirrored in the webtests' {@code SeededIds}.
     */
    public static final String CFPW_RATE_PLAN_ID = "a4c7e2f9-1b3d-4e8a-9f06-7d2c5b8e1a43";

    /**
     * Seeds the two demo organizations through the REAL {@code OrgCommands} membership path (so the
     * org_members rows and the derived {@code Person.orgIds} lists stay honest): CFPW holds every fake
     * person, with the admin persona as its org admin; Acme Inc holds Kevin (user3) as its NON-site-admin
     * org admin -- the tenant-isolation demo account. Guarded like every other seed.
     */
    private static void addFakeOrgs() {
        final Person admin = DAO.getInstance().getPersonByEmail(localEmail("admin"), Cached.NO);
        if (admin == null) {
            return;
        }
        if (DAO.getInstance().getOrganization(Organization.Id.from(CFPW_ORG_ID), Cached.NO).isPresent()) {
            // A re-seed after a cache clear: the orgs stand, but the people may be new rows (the fake has no
            // people table), and a trip's roster takes members of its organization only.
            addFakePeopleToCfpw(seedAdmin(admin));
            return;
        }
        // Slugs make the org SITES reachable locally: Chromium resolves {slug}.localhost natively, so
        // http://acme.localhost:8080/ exercises the per-org subdomain path with no hosts-file edit. CFPW
        // deliberately has NO slug -- it is the shared-tier org, as in production.
        seedOrg(CFPW_ORG_ID, "CFPW", "CFPW", null, admin.getId());
        seedOrg(ACME_ORG_ID, "Acme Inc", "Acme", "acme", admin.getId());
        seedOrg(BETA_ORG_ID, "Beta Corp", "Beta", "beta", admin.getId());
        seedOrg(PLATFORM_ORG_ID, "UniteTrip", "UniteTrip", Organization.PLATFORM_SLUG, admin.getId());
        seedOrg(EXTERNAL_ORG_ID, "Queen of Peace Medjugorje Centre", "QPMC", null, admin.getId());
        seedOrg(GAMMA_ORG_ID, "Gamma Guild", "Gamma", GAMMA_SLUG, admin.getId());
        // Conferences are an add-on a site administrator turns on: on for the three organizations the demo
        // conferences and their tests live in, off for the rest (the fixture for "off").
        final org.paulsens.trip.action.OrgFeatures features = new org.paulsens.trip.action.OrgFeatures(
                () -> new org.paulsens.trip.action.Caller(admin.getId(), true,
                        org.paulsens.trip.audit.AuditActor.system(),
                        new org.paulsens.trip.action.PrivilegeCommands()));
        for (final String orgId : List.of(CFPW_ORG_ID, ACME_ORG_ID, BETA_ORG_ID)) {
            if (!features.setConferences(orgId, true)) {
                throw new IllegalStateException("Fake org seed: could not turn conferences on for " + orgId);
            }
        }
        final org.paulsens.trip.action.OrgCommands commands = seedAdmin(admin);
        addFakePeopleToCfpw(commands);
        if (!commands.setOrgAdmin(CFPW_ORG_ID, admin.getId(), true)) {
            throw new IllegalStateException("Fake org seed: could not make admin a CFPW org admin");
        }
        final Person kevin = DAO.getInstance().getPersonByEmail(localEmail("user3"), Cached.NO);
        if (kevin == null || !commands.setOrgAdmin(ACME_ORG_ID, kevin.getId(), true)) {
            throw new IllegalStateException("Fake org seed: could not make Kevin the Acme org admin");
        }
        seedFakeProcessor(CFPW_PROCESSOR_ID, CFPW_ORG_ID, "CFPW Test Processor", admin.getId(), false);
        seedFakeProcessor(CFPW_INLINE_PROCESSOR_ID, CFPW_ORG_ID, "CFPW Inline Test Processor", admin.getId(),
                true);
        seedFakeProcessor(ACME_PROCESSOR_ID, ACME_ORG_ID, "Acme Test Processor", kevin.getId(), false);
        seedFakeWaiver(admin.getId());
        seedCfpwPaymentDefaults();
        seedBetaBranding();
        seedPlatformBranding();
        seedPlatformSitePages();
        seedLocalSiteSettings();
        seedFailedReminderSend(admin.getId());
        seedOrgScopedPrivileges(commands, kevin);
        seedOrgSiteEditor(commands);
        seedOrgFinanceViewer(commands);
        // After the grants above: Acme's allow-list is set by then, and the store's grants must stand in spite of it.
        FakeStore.seed(commands, admin, kevin);
        // Each org SITE gets its default home page and its starter Editable Pages (About Us, Board of Directors)
        // through the same once-only seeding a slug assignment triggers in production, so acme.localhost /
        // beta.localhost show what a new tenant sees. Runs after addFakeContent: the starter rows pin the
        // starter templates' current versions.
        final org.paulsens.trip.action.SitePageCommands pages = new org.paulsens.trip.action.SitePageCommands(
                () -> new org.paulsens.trip.action.Caller(admin.getId(), true,
                        org.paulsens.trip.audit.AuditActor.system(),
                        new org.paulsens.trip.action.PrivilegeCommands()));
        for (final String orgId : List.of(ACME_ORG_ID, BETA_ORG_ID, GAMMA_ORG_ID)) {
            if (!commands.ensureHomePage(orgId) || !pages.ensureStarterPages(orgId)) {
                throw new IllegalStateException("Fake org seed: could not seed the site of " + orgId);
            }
        }
        seedSitePages();
        seedGammaMenu();
        // Beta's page also lists Spanish trips, and there are none: the one place a Spanish section's EMPTY state
        // renders locally (Beta keeps no trip at all; the browser tests rely on that).
        saveContent(new ContentInstance("beta-trips-es",
                OrgPageBootstrap.pageKey(Organization.Id.from(BETA_ORG_ID)),
                "Próximos viajes", StarterTemplates.PILGRIMAGES_ID, 1,
                new HashMap<>(Map.of("language", "Spanish", "cfpwOnly", "false")), null, 3, 0, null, "fake-seed"));
    }

    /** The address of Acme's seeded Editable Page (its About menu), for the webtests. */
    public static final String ACME_SITE_PAGE = "mission";

    /**
     * Acme's own Editable Pages beside its starters: one more PAGE in the About menu (with its starter text) and
     * one LINK in the Help menu, so acme.localhost shows both menus. Written straight onto the org row, in the
     * shape every list had before the menu tree (placements, no built-in rows): Acme and Beta are the local
     * organizations whose menus must read correctly WITHOUT ever having been saved as a tree, and the commands
     * store the tree on their first write.
     */
    private static void seedSitePages() {
        final List<SitePage> added = List.of(new SitePage(ACME_SITE_PAGE, "Our Mission", null, "ABOUT"),
                new SitePage(SitePage.newLinkId(), "Partner Site", "https://example.org/", "HELP"));
        appendSitePages(ACME_ORG_ID, added, false);
    }

    /**
     * A third hosted organization ("Gamma Guild", site gamma.localhost) whose menu is stored as the TREE, with
     * every shape the tree added. It has no member and no admin of its own: the {@code admin} persona manages it
     * as a site admin, so no seeded person gains an organization, an Admin menu or a dashboard by it.
     */
    public static final String GAMMA_ORG_ID = "d3a9f6c4-8b17-4e52-9c0d-6f1e2a7b4d85";
    public static final String GAMMA_SLUG = "gamma";
    /** Gamma's custom top-level menu ("Resources") and the sub-menu inside it ("Guides"). */
    public static final String GAMMA_MENU_ID = "menu.6a3e1c90";
    public static final String GAMMA_SUBMENU_ID = "menu.6a3e1c91";
    /** Gamma's pages: in the sub-menu; hidden at the top level; restricted to a privilege; and redirecting. */
    public static final String GAMMA_SUBMENU_PAGE = "packing";
    public static final String GAMMA_HIDDEN_PAGE = "novena-day-1";
    public static final String GAMMA_PRIVILEGE_PAGE = "staff-notes";
    public static final String GAMMA_REDIRECT_PAGE = "our-story";
    /** The page {@link #GAMMA_REDIRECT_PAGE} sends its readers to: the About Us starter. */
    public static final String GAMMA_REDIRECT_TARGET = "about";
    /** What Gamma calls its Trips menu: a renamed built-in row. */
    public static final String GAMMA_TRIPS_TITLE = "Journeys";

    /**
     * Gamma's menu beside its starters (About Us and the Board in About, the dashboard out of the menu): Trips
     * renamed, a custom menu holding a link, a page only People Admins see (a privilege nobody is seeded with
     * there, so only its admins open it), a redirecting page and a sub-menu with one page, and a page out of
     * the menu. Its Help holds a link added AFTER the tree was stored, so it sits below Donate and Make Payment
     * (on a list from before the tree an organization's Help entries sit above them): the fixture for those two
     * rows showing where the tree has them. Fixed names throughout, so a test can name any row.
     */
    private static void seedGammaMenu() {
        final SitePage staff = new SitePage(GAMMA_PRIVILEGE_PAGE, "Staff Notes", null, null)
                .withAccess(SitePage.Access.PRIVILEGE)
                .withPrivilege(org.paulsens.trip.action.PrivilegeCommands.PEOPLE_ADMIN);
        final List<SitePage> added = List.of(
                SitePage.builtIn(SitePage.BuiltIn.TRIPS).withTitle(GAMMA_TRIPS_TITLE),
                SitePage.menu(GAMMA_MENU_ID, "Resources"),
                new SitePage("link-6a3e1c92", "Partner Site", "https://example.org/", null)
                        .withParent(GAMMA_MENU_ID),
                staff.withParent(GAMMA_MENU_ID),
                new SitePage(GAMMA_REDIRECT_PAGE, "Our Story", null, null).withParent(GAMMA_MENU_ID)
                        .withRedirect(GAMMA_REDIRECT_TARGET),
                SitePage.menu(GAMMA_SUBMENU_ID, "Guides").withParent(GAMMA_MENU_ID),
                new SitePage(GAMMA_SUBMENU_PAGE, "Packing List", null, null).withParent(GAMMA_SUBMENU_ID),
                new SitePage(GAMMA_HIDDEN_PAGE, "Novena Day 1", null, null).withHidden(true),
                new SitePage("link-6a3e1c93", "Contact Us", "https://example.org/contact", null)
                        .withParent(SitePage.BuiltIn.HELP.id()));
        appendSitePages(GAMMA_ORG_ID, added, true);
        seedGammaDonateLink();
    }

    /** Where Gamma's Donate entry leads: the setting that lets its Donate row show at all. */
    public static final String GAMMA_DONATE_URL = "https://example.com/gamma-give";

    /** Gamma's donate link, written straight onto the row like Beta's branding ({@link #seedBetaBranding}). */
    private static void seedGammaDonateLink() {
        try {
            final Organization gamma = DAO.getInstance()
                    .getOrganization(Organization.Id.from(GAMMA_ORG_ID), Cached.NO).orElseThrow();
            gamma.getSettingsOverrides().put("site.donate.url", GAMMA_DONATE_URL);
            if (!DAO.getInstance().saveOrganization(gamma)) {
                throw new IllegalStateException("Fake org seed: could not save Gamma Guild's donate link");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save Gamma Guild's donate link", ex);
        }
    }

    /**
     * Appends {@code added} to an organization's seeded list and gives each new PAGE its starter text; with
     * {@code asTree} the list is read and stored as the menu tree, else left in the shape it has.
     */
    private static void appendSitePages(final String orgId, final List<SitePage> added, final boolean asTree) {
        try {
            final Organization owner = DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.NO)
                    .orElseThrow();
            final List<SitePage> rows = new ArrayList<>(asTree ? SiteMenu.normalize(owner.getSitePages())
                    : owner.getSitePages());
            for (final SitePage row : added) {
                // A built-in row the tree already holds (Trips) is replaced where it stands, never doubled.
                final int held = SiteMenu.indexOf(rows, row.name());
                if (held >= 0) {
                    rows.set(held, row);
                } else {
                    rows.add(row);
                }
            }
            owner.setSitePages(asTree ? SiteMenu.stored(rows) : rows);
            if (!DAO.getInstance().saveOrganization(owner)) {
                throw new IllegalStateException("Fake org seed: could not save the Editable Pages of " + orgId);
            }
            for (final SitePage row : added) {
                if (row.isPage() && !org.paulsens.trip.action.SitePageCommands.seedStarterText(
                        OrgPageBootstrap.pageKey(owner.getId(), row.name()))) {
                    throw new IllegalStateException("Fake org seed: no starter text for " + row.name());
                }
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save the Editable Pages of " + orgId, ex);
        }
    }

    /** Beta Corp's custom domain (the {@code .test} TLD is reserved, so it can never be a real site). */
    public static final String BETA_CUSTOM_DOMAIN = "beta-corp.test";

    /** Fixed id of the seeded Acme trip, so webtests and re-seeds agree (the fixed-UUID convention). */
    public static final String ACME_TRIP_ID = "3f7a9c15-6d28-4e0b-8a54-1c9e7b3d5f82";

    /*
     * The seeded trips, people and events carry FIXED, CANONICAL UUIDs -- the same shape production mints
     * (Trip.builder, Person.Id.newInstance, TripEvent all use UUID.randomUUID). They were readable strings
     * (a trip called "faketrip", an event "t1e2", the person "admin") from before ids became UUIDs, and that
     * drift was not cosmetic: a privilege scoped to a non-UUID trip id reads back as GLOBAL, so
     * Privilege.requireStorableScope refuses it, and every trip-role write on a demo trip threw instead of
     * saving (trip/edit.jsf, seen 2026-09-06).
     * Fixed rather than random so a re-seed, a bookmarked local URL and the webtests' mirrored copies
     * (medjugorje/webtest .../pw/SeededIds.java) all keep agreeing.
     */

    /** "Spring Demo Trip": the CFPW demo trip most local pages and webtests work against. */
    public static final String FAKE_TRIP_ID = "30692184-e927-4398-b8f9-a6e1eda1ea7b";
    /** "Summer Demo Trip": the legacy-shaped seed (pre-migration state the modern API cannot create). */
    public static final String FAKE2_TRIP_ID = "ba492733-ccc1-4be7-b542-d01469285f71";
    /** The public, joinable seeds behind the landing page and the registration flows. */
    public static final String PUB_EN_1_TRIP_ID = "707c4352-3f5e-498c-aac0-39859c729446";
    public static final String PUB_EN_2_TRIP_ID = "81f829e0-d44c-4dd1-9a9c-76e741e15f09";
    public static final String PUB_ES_1_TRIP_ID = "f0a65a39-3bca-4944-bc1b-87b51ffb0048";
    public static final String PUB_EXT_1_TRIP_ID = "85463bdc-e751-4c31-99da-bd682a4d92fd";
    public static final String PUB_PAST_3D_TRIP_ID = "496bfbde-cede-46fe-a533-c301cd9cf8b7";
    public static final String PUB_PAST_30D_TRIP_ID = "3d1e0db4-03b4-465f-9f80-008191693b90";
    public static final String PUB_HIDDEN_TRIP_ID = "d80b4653-b521-4547-8cf3-a0945f40314f";
    /** The seeded site administrator ("admin"/"admin"); the only fake person with a fixed id. */
    public static final String ADMIN_PERSON_ID = "0e24634e-bbd7-4ad7-9598-02e6f552c5fd";
    /** The Spring trip's LODGING event: the lodging seed hangs its offer on this one. */
    public static final String FAKE_TRIP_LODGING_EVENT_ID = "6564bba7-1b59-4431-ad41-377c019963c9";

    private static final String FAKE_TRIP_PDX_EWR_EVENT_ID = "9cded809-0f4b-45c5-88a9-bd011ec40481";
    private static final String FAKE_TRIP_CHARTER_EVENT_ID = "977c6c52-07b1-441e-9d49-4089602b9b60";
    private static final String FAKE_TRIP_SEA_EWR_EVENT_ID = "17e18119-98a5-42ef-8a5e-b2d942426950";
    private static final String FAKE_TRIP_SPU_SEA_EVENT_ID = "f981c3a4-36e4-49c6-99f8-67268ebf0cfb";
    /** The Spring trip's two GROUND legs: the airport transfers, one editor-composed and one legacy. */
    private static final String FAKE_TRIP_TRANSFER_IN_EVENT_ID = "cc6ec973-51ec-4119-988b-d5eb30fae1f8";
    private static final String FAKE_TRIP_TRANSFER_OUT_EVENT_ID = "0d8e69b0-cb64-4c80-a257-62476c9e27d3";
    private static final String FAKE_TRIP_TRANSFER_NIGHT_EVENT_ID = "b7a1c85d-3e40-4fd6-9c21-5e8f0a6b4d73";
    private static final String FAKE2_SEA_LGW_EVENT_ID = "2912a4b2-fb1d-4efa-bc19-788056300960";
    private static final String FAKE2_LODGING_EVENT_ID = "8892f4d8-0bce-47cb-9284-a72d384ddb6e";
    private static final String FAKE2_DBV_KEF_EVENT_ID = "4a09a5b8-18f9-4907-874d-657d7daa63f3";

    /**
     * The org-site roles (docs/org-admin.md, "Org-site roles"), granted through the real org grant path. Matt
     * (user6), a plain Acme member, is Acme's Org Web Dev ({@code webdev}, which implies Org Editor): he edits
     * acme.localhost's page, library, templates and site settings tabs, and nothing on the shared site or on
     * beta.localhost. Trinity (user4) is CFPW's Org Editor and Documents Admin: the non-technical fixture, beside
     * her People Admin grant. Kevin, Acme's org ADMIN, deliberately holds no site role: being an org admin does
     * not edit content.
     */
    private static void seedOrgSiteEditor(final org.paulsens.trip.action.OrgCommands commands) {
        final Person matt = DAO.getInstance().getPersonByEmail(localEmail("user6"), Cached.NO);
        final Person trinity = DAO.getInstance().getPersonByEmail(localEmail("user4"), Cached.NO);
        if (matt == null || trinity == null) {
            throw new IllegalStateException("Fake org seed: Matt (user6) or Trinity (user4) is missing");
        }
        grantOrgRole(commands, ACME_ORG_ID, matt, org.paulsens.trip.action.PrivilegeCommands.WEBDEV);
        grantOrgRole(commands, CFPW_ORG_ID, trinity, org.paulsens.trip.action.PrivilegeCommands.EDITOR);
        grantOrgRole(commands, CFPW_ORG_ID, trinity, org.paulsens.trip.action.PrivilegeCommands.DOC_ADMIN);
    }

    private static void grantOrgRole(final org.paulsens.trip.action.OrgCommands commands, final String orgId,
            final Person person, final String base) {
        if (!commands.grantOrgPrivilege(orgId, person.getId(), base)) {
            throw new IllegalStateException("Fake org seed: could not grant " + base + "@" + orgId);
        }
    }

    /**
     * Matt (user6) is also Acme's FINANCE viewer: {@code viewFinances} scoped to Acme, through the real org grant
     * path (membership and Acme's allow-list both checked). He reads the money pages of Acme's trips and of no
     * other organization's, the org-scoped finance fixture. Matt because nothing else he holds opens a money
     * page: he is a plain member, on no Acme trip, with no trip role there, and his web dev grant is
     * about Acme's site. Kevin, the org's admin, holds no finance grant and reads none of it.
     */
    private static void seedOrgFinanceViewer(final org.paulsens.trip.action.OrgCommands commands) {
        final Person matt = DAO.getInstance().getPersonByEmail(localEmail("user6"), Cached.NO);
        if (matt == null || !commands.grantOrgPrivilege(ACME_ORG_ID, matt.getId(),
                org.paulsens.trip.action.PrivilegeCommands.VIEW_FINANCES)) {
            throw new IllegalStateException("Fake org seed: could not grant viewFinances@Acme to Matt");
        }
    }

    /**
     * The org-scoped privilege fixtures (org migration, 2026-08), granted through the REAL writers so the
     * seeds exercise the same enforcement the pages do:
     * <ul><li>an Acme trip with Kevin on the roster -- the org Trips page has content, and removing Kevin
     *         from Acme demonstrates the on-an-org-trip removal guard;</li>
     *     <li>{@code emailAdmin@CFPW} for user2 and {@code peopleAdmin@CFPW} for user4 -- non-admin members
     *         holding delegated org privileges (menu entries, bounded people/mail pages);</li>
     *     <li>Matt (user6) as a plain Acme member -- the trip editor's Add Manager picker and
     *         {@code setTripRole} are org-membership-bounded, so the manager-roster fixture needs a
     *         non-admin member to appoint (Dave/user5 deliberately stays outside Acme as the negative);</li>
     *     <li>Acme's allow-list restricted to everything EXCEPT {@code paymentsAdmin} -- the site-admin
     *         restriction feature is demoable (Kevin cannot grant what Acme does not have).</li></ul>
     */
    private static void seedOrgScopedPrivileges(final org.paulsens.trip.action.OrgCommands commands,
            final Person kevin) {
        final Trip acmeTrip = Trip.builder()
                .id(ACME_TRIP_ID)
                .title("2027 Jun: Acme Retreat")
                .description("Acme Inc's demo trip (tenant-isolation fixture).")
                .startDate(LocalDateTime.of(2027, 6, 10, 9, 0))
                .endDate(LocalDateTime.of(2027, 6, 20, 17, 0))
                .people(new ArrayList<>(List.of(kevin.getId())))
                .build();
        acmeTrip.setOrgId(ACME_ORG_ID);
        try {
            if (!DAO.getInstance().saveTrip(acmeTrip)) {
                throw new IllegalStateException("Fake org seed: could not save the Acme trip");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save the Acme trip", ex);
        }
        seedKevinsOwnGrants(commands, kevin);
        final Person user2 = DAO.getInstance().getPersonByEmail(localEmail("user2"), Cached.NO);
        final Person user4 = DAO.getInstance().getPersonByEmail(localEmail("user4"), Cached.NO);
        if (user2 == null || user4 == null) {
            throw new IllegalStateException("Fake org seed: user2/user4 personas are missing");
        }
        if (!commands.grantOrgPrivilege(CFPW_ORG_ID, user2.getId(),
                org.paulsens.trip.action.PrivilegeCommands.EMAIL_ADMIN)) {
            throw new IllegalStateException("Fake org seed: could not grant emailAdmin@CFPW to user2");
        }
        if (!commands.grantOrgPrivilege(CFPW_ORG_ID, user4.getId(),
                org.paulsens.trip.action.PrivilegeCommands.PEOPLE_ADMIN)) {
            throw new IllegalStateException("Fake org seed: could not grant peopleAdmin@CFPW to user4");
        }
        // A non-site-admin lodging admin, so the trip Lodging tab and the hotel pages are demoable as Ken.
        if (!commands.grantOrgPrivilege(CFPW_ORG_ID, user2.getId(),
                org.paulsens.trip.action.PrivilegeCommands.LODGING_ADMIN)) {
            throw new IllegalStateException("Fake org seed: could not grant lodgingAdmin@CFPW to user2");
        }
        final Person matt = DAO.getInstance().getPersonByEmail(localEmail("user6"), Cached.NO);
        if (matt == null || !commands.addMember(ACME_ORG_ID, matt.getId())) {
            throw new IllegalStateException("Fake org seed: could not add Matt to Acme");
        }
        final List<String> acmeAllowed = commands.allGrantableBases().stream()
                .filter(base -> !org.paulsens.trip.action.PrivilegeCommands.PAYMENTS_ADMIN.equals(base))
                .toList();
        if (!commands.setGrantablePrivileges(ACME_ORG_ID, acmeAllowed)) {
            throw new IllegalStateException("Fake org seed: could not restrict Acme's allow-list");
        }
    }

    /**
     * What Kevin, Acme's org admin, holds beside being its admin. An org admin holds nothing by being one, so
     * what the demo shows him doing he does through grants an admin makes to himself, and they are made here
     * through the same writers the pages use: Trip Creator ({@code addTrip}) for the New Trip button on Acme's
     * Trips page, and Trip Manager plus Trip Viewer on the Acme trip he travels on, for its editor and its
     * member pages. Beside those and his Store Admin ({@code FakeStore}) he holds no privilege: Acme's site,
     * people records, money, mail, documents, lodging and processors are each somebody's grant, which is what
     * makes him the fixture for an admin without one.
     */
    private static void seedKevinsOwnGrants(final org.paulsens.trip.action.OrgCommands commands,
            final Person kevin) {
        if (!commands.grantOrgPrivilege(ACME_ORG_ID, kevin.getId(),
                org.paulsens.trip.action.PrivilegeCommands.ADD_TRIP)) {
            throw new IllegalStateException("Fake org seed: could not grant addTrip@Acme to Kevin");
        }
        for (final String role : List.of(org.paulsens.trip.action.PrivilegeCommands.TRIP_MGR,
                org.paulsens.trip.action.PrivilegeCommands.TRIP_VIEW)) {
            if (!commands.setTripRole(ACME_TRIP_ID, kevin.getId(), role, true)) {
                throw new IllegalStateException("Fake org seed: could not grant " + role + " on the Acme trip");
            }
        }
    }

    /**
     * Org-level payment defaults so local mode is PAYABLE out of the box: the FAKE processor, payer-pays
     * fees (exercises the gross-up math on screen), donations on, and a from-address (test-send + the
     * confirmation render need one). Every seeded trip with the CFPW org inherits all of it.
     */
    private static void seedCfpwPaymentDefaults() {
        try {
            final Organization cfpw = DAO.getInstance()
                    .getOrganization(Organization.Id.from(CFPW_ORG_ID), Cached.NO).orElseThrow();
            cfpw.getPaymentDefaults().setProcessorConfigId(CFPW_PROCESSOR_ID);
            cfpw.getPaymentDefaults().setFeesPaidBy(org.paulsens.trip.model.FeesPaidBy.PAYER);
            cfpw.getPaymentDefaults().setDonationEnabled(Boolean.TRUE);
            cfpw.getPaymentDefaults().setMailFrom("CFPW <no-reply@example.com>");
            if (!DAO.getInstance().saveOrganization(cfpw)) {
                throw new IllegalStateException("Fake org seed: could not save CFPW payment defaults");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save CFPW payment defaults", ex);
        }
    }

    /** The platform org's footer line; everything else stays the neutral default (full width is host-driven). */
    private static void seedPlatformBranding() {
        try {
            final Organization platform = DAO.getInstance()
                    .getOrganization(Organization.Id.from(PLATFORM_ORG_ID), Cached.NO).orElseThrow();
            platform.getSettingsOverrides().put("site.footer.text", "Trip sites for organizations");
            if (!DAO.getInstance().saveOrganization(platform)) {
                throw new IllegalStateException("Fake org seed: could not save the platform org's branding");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save the platform org's branding", ex);
        }
    }

    /**
     * The platform org's Editable Pages (Pricing, Why UniteTrip; issue medjugorje#41), exactly what the production
     * {@code update-marketing-site} script installs: the menu entries, marked seeded so no About Us or Board starter
     * ever joins them, and their rows, pinned to the band templates' current versions. The site's HOME rows are
     * seeded in {@link #addFakeContent} instead: they live under the fixed marketing key, not under this org.
     */
    private static void seedPlatformSitePages() {
        try {
            final Organization platform = DAO.getInstance()
                    .getOrganization(Organization.Id.from(PLATFORM_ORG_ID), Cached.NO).orElseThrow();
            for (final OrgPageBootstrap.StarterPage page : MarketingPageBootstrap.sitePages()) {
                OrgPageBootstrap.starterRows(platform.getId(), page, FakeData::currentTemplateVersion)
                        .forEach(FakeData::saveContent);
            }
            platform.setSitePages(MarketingPageBootstrap.sitePages().stream()
                    .map(page -> page.entry(Language.English)).toList());
            platform.setSitePagesSeededAt(LocalDateTime.now());
            if (!DAO.getInstance().saveOrganization(platform)) {
                throw new IllegalStateException("Fake org seed: could not save the platform org's Editable Pages");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save the platform org's Editable Pages", ex);
        }
    }

    /** The message id on {@link #seedFailedReminderSend}'s history row (CommunicationsPwIT finds it by name). */
    public static final String FAILED_REMINDER_ID = "cc7fa8c4-0910-4af6-a683-4526b620729c";

    /**
     * One FAILED send in the long-past demo trip's Communications history ({@code docs/reminders.md}). Local mode
     * delivers every mail, so a send never fails by itself, and the history's "Allow resend" shows only on a
     * failed one. The trip ended weeks ago and has no messages of its own, so no other page or list sees the row.
     */
    private static void seedFailedReminderSend(final Person.Id traveler) {
        final ReminderSend failed = ReminderSend.builder().tripId(PUB_PAST_30D_TRIP_ID)
                .reminderId(FAILED_REMINDER_ID).sendDate(LocalDate.now().minusDays(45)).personId(traveler)
                .reminderName("Seeded failed send").personName("Seeded Traveler")
                .toEmail("seeded.traveler@example.com").subject("Seeded").outcome(ReminderSend.Outcome.FAILED)
                .manual(false).at(Instant.now().minusSeconds(86_400)).build();
        try {
            if (!DAO.getInstance().saveReminderSend(failed)) {
                throw new IllegalStateException("Fake seed: could not save the failed reminder send");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake seed: could not save the failed reminder send", ex);
        }
    }

    /** The shared site's analytics id in local mode (the site row of site.analytics.id). */
    public static final String SHARED_ANALYTICS_FIXTURE = "G-SHAREDFIXTURE";

    /**
     * The site-level settings rows local mode needs that production sets by script, in one save:
     * <ul>
     *   <li>API access. Local mode is where the native app is developed against, so bearer tokens are ON here and
     *   the app's PayPal return scheme is allow-listed -- the two rows {@code enable-api-tokens.sh} writes, which
     *   every client workflow used to have to run after each container start. The DECLARED defaults stay
     *   off/absent: they are the production posture (the kill switch, docs/api-tokens.md), and a blank save
     *   still falls back to them, which is why tests that need tokens off restore "true" rather than blanking.</li>
     *   <li>The shared sending domains, with the fixtures' example.com added.</li>
     *   <li>The shared site's analytics id ({@link #SHARED_ANALYTICS_FIXTURE}).</li>
     * </ul>
     */
    private static void seedLocalSiteSettings() {
        final Map<String, String> values = new HashMap<>();
        values.put(KnownSettings.API_TOKEN_ENABLED.getName(), "true");
        values.put(KnownSettings.PAYMENT_RETURN_URL_PREFIXES.getName(),
                KnownSettings.PAYMENT_RETURN_URL_PREFIXES.getDefaultValue() + ",unitetrip://pay/return/");
        // The fake SES list adds example.com, the domain the local fixtures send from (no real mailbox is ever
        // involved); sharing it keeps every From composer usable locally, as the shared domains are in production.
        values.put(KnownSettings.MAIL_SHARED_DOMAINS.getName(),
                "example.com, " + KnownSettings.MAIL_SHARED_DOMAINS.getDefaultValue());
        // The shared hosts read the site's own analytics id; a fixture one keeps their consent banner and the
        // consent-gated tag exercised. Local mode never loads the external gtag.js, so nothing is reported.
        values.put(KnownSettings.SITE_ANALYTICS_ID.getName(), SHARED_ANALYTICS_FIXTURE);
        if (!new ConfigCommands().saveKnown(values, "local-seed")) {
            throw new IllegalStateException("Fake seed: could not save local mode's site settings "
                    + "(API access, shared mail domains, analytics id)");
        }
    }

    /**
     * Beta Corp's org-site BRANDING overrides (the Branding section of {@code KnownSettings}, every def
     * org-only): a palette, a logo, footer, contact card, donate link and its own analytics id, so
     * beta.localhost renders the settings-driven chrome and its consent banner. Acme deliberately gets NONE
     * of these: acme.localhost exercises the neutral defaults (wordmark, {@code data:,} favicon, platform
     * theme, no analytics and so no banner). Written straight onto the row: these are fixture values that
     * the editor's save path would accept unchanged, and the seed must not depend on a signed-in caller.
     */
    private static void seedBetaBranding() {
        try {
            final Organization beta = DAO.getInstance()
                    .getOrganization(Organization.Id.from(BETA_ORG_ID), Cached.NO).orElseThrow();
            final Map<String, String> overrides = beta.getSettingsOverrides();
            overrides.put("site.theme.palette", "green");
            overrides.put("site.logo.url", "https://example.com/beta-logo.png");
            overrides.put("site.footer.title", "Beta Corp Travel");
            overrides.put("site.footer.text", "A fixture organization");
            overrides.put("site.contact.name", "Bea Tester");
            overrides.put("site.contact.phone", "555-0100");
            overrides.put("site.donate.url", "https://example.com/give");
            overrides.put("site.analytics.id", "G-BETAFIXTURE");
            // Beta is the one local site that offers every language (docs/i18n.md): the language switcher,
            // the profile preference and the browser tests all need a site with a choice, and keeping it an
            // ORG override leaves the shared site, and so every other test, English-only.
            overrides.put("site.languages", "en,es,hr");
            if (!DAO.getInstance().saveOrganization(beta)) {
                throw new IllegalStateException("Fake org seed: could not save Beta Corp's branding");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save Beta Corp's branding", ex);
        }
    }

    /** CFPW's seeded document ("Participation Waiver", two versions). Pinned on NO seeded trip on purpose. */
    public static final String CFPW_WAIVER_ID = "b7e3c9a1-4d2f-4e86-9a15-3c8f0d6e2b47";

    /**
     * One document in CFPW's library with two published versions, so the library page, the history and a
     * trip's "Move to v2" all have something to show locally. Deliberately required by no seeded trip: the
     * existing registration tests register on the seeded trips, and a required document would refuse them.
     * Tests that need a requirement pin it on a trip they own.
     */
    private static void seedFakeWaiver(final Person.Id creator) {
        try {
            if (DAO.getInstance().getWaiverDocument(CFPW_ORG_ID, CFPW_WAIVER_ID, Cached.NO).isPresent()) {
                return;
            }
            final LocalDateTime then = LocalDateTime.now().minusDays(30);
            final String v1 = "<p>I understand that travel involves risks, and I accept them.</p>";
            final String v2 = "<h2>Release of liability</h2><p>I understand that travel involves risks, including"
                    + " illness, injury and delays, and I accept them.</p><ul><li>I will follow the group's"
                    + " schedule.</li><li>I carry my own travel insurance.</li></ul>";
            final boolean saved = DAO.getInstance().saveWaiverDocument(WaiverDocument.builder()
                    .id(CFPW_WAIVER_ID)
                    .orgId(CFPW_ORG_ID)
                    .title("Participation Waiver")
                    .createdBy(creator)
                    .created(then)
                    .versions(List.of(
                            fakeWaiverVersion(1, v1, creator, then, null),
                            fakeWaiverVersion(2, v2, creator, then.plusDays(20), "Added the two commitments.")))
                    .build());
            if (!saved) {
                throw new IllegalStateException("Fake waiver seed failed");
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake waiver seed failed", ex);
        }
    }

    private static WaiverVersion fakeWaiverVersion(final int number, final String body, final Person.Id who,
            final LocalDateTime when, final String note) {
        return WaiverVersion.builder().number(number).title("Participation Waiver").bodyHtml(body)
                .sha256(org.paulsens.trip.action.WaiverHtml.sha256(body)).publishedBy(who).publishedAt(when)
                .note(note).build();
    }

    /** Fixed FAKE-processor config ids, so webtests and the payment flow agree across re-seeds. */
    public static final String CFPW_PROCESSOR_ID = "0c41d9b7-6e2a-4f58-9a03-8b1c5d7e2f60";
    public static final String ACME_PROCESSOR_ID = "9d82e4c6-1b5f-4a37-8c09-2e6a4f8b1d73";
    /** The INLINE (Stripe-shaped) fake: the Summer Demo trip pays through it, so the Element page runs locally. */
    public static final String CFPW_INLINE_PROCESSOR_ID = "5e3b8a1c-2d47-4f69-9b0e-7c1a6d4f8e25";

    private static void seedFakeProcessor(final String id, final String orgId, final String label,
            final Person.Id creator, final boolean inline) {
        try {
            final boolean saved = DAO.getInstance().savePaymentProcessorConfig(PaymentProcessorConfig.builder()
                    .id(PaymentProcessorConfig.Id.from(id))
                    .orgId(Organization.Id.from(orgId))
                    .label(label)
                    .type(ProcessorType.FAKE)
                    .mode(PaymentProcessorConfig.ProcessorMode.SANDBOX)
                    .enabled(true)
                    .publicConfig(inline ? Map.of("inline", "true") : Map.of())
                    .createdBy(creator)
                    .created(LocalDateTime.now())
                    .build());
            if (!saved) {
                throw new IllegalStateException("Fake processor seed failed: " + label);
            }
            // A stored (fake) secret so the settings page's badges and the ping have data locally.
            ProcessorSecrets.getInstance().put(id, Map.of("clientSecret", "fake-secret"));
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake processor seed failed: " + label, ex);
        }
    }

    /**
     * Every seeded person's {@code orgIds} edge, re-derived from {@code org_members}: a re-seed saves the fake
     * people again from their in-memory objects, which carry no organizations, and the membership adds are
     * idempotent, so they do not write the edge back. A person's own trips are read from those organizations.
     */
    private static void repairOrgEdges() {
        for (final Organization org : DAO.getInstance().getOrganizations(Cached.NO)) {
            for (final org.paulsens.trip.model.OrgMember member : DAO.getInstance().getOrgMembers(org.getId(),
                    Cached.NO)) {
                repairOrgEdge(org.getId(), member.getPersonId());
            }
        }
    }

    private static void repairOrgEdge(final Organization.Id orgId, final Person.Id personId) {
        final Person person = DAO.getInstance().getPerson(personId, Cached.NO).orElse(null);
        if (person == null || person.getOrgIds().contains(orgId)) {
            return;
        }
        person.getOrgIds().add(orgId);
        seedPerson(person);
    }

    /** The org commands the seed writes through: a site administrator acting as the system. */
    private static org.paulsens.trip.action.OrgCommands seedAdmin(final Person admin) {
        return new org.paulsens.trip.action.OrgCommands(
                () -> new org.paulsens.trip.action.Caller(admin.getId(), true,
                        org.paulsens.trip.audit.AuditActor.system(),
                        new org.paulsens.trip.action.PrivilegeCommands()));
    }

    /** Every fake person is a CFPW member (idempotent): the seeded trips' rosters are CFPW's. */
    private static void addFakePeopleToCfpw(final org.paulsens.trip.action.OrgCommands commands) {
        for (final Person person : getFakePeople()) {
            if (!commands.addMember(CFPW_ORG_ID, person.getId())) {
                throw new IllegalStateException("Fake org seed: could not add " + person.getId() + " to CFPW");
            }
        }
    }

    private static void seedOrg(final String id, final String name, final String abbr, final String slug,
            final Person.Id creator) {
        try {
            final Organization org = Organization.builder()
                    .id(Organization.Id.from(id))
                    .name(name)
                    .abbreviation(abbr)
                    .createdBy(creator)
                    .created(LocalDateTime.now())
                    .build();
            org.setSlug(slug);
            if (BETA_ORG_ID.equals(id)) {
                // Beta also answers on a tier-2 custom domain: the webtests map it to loopback, so the
                // custom-host routing and its canonical links are exercised as well as the subdomain.
                org.setCustomDomain(BETA_CUSTOM_DOMAIN);
                // And it keeps its content off the shared sites, which since medjugorje#155 also keeps it out
                // of Discover: the local organization that must never be listed there. It has no trip of its
                // own (the browser tests rely on that), so a test that proves the absence adds one.
                org.setSharedSitesAllowed(false);
            }
            final boolean saved = DAO.getInstance().saveOrganization(org);
            if (!saved) {
                throw new IllegalStateException("Fake org seed: could not save " + name);
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake org seed: could not save " + name, ex);
        }
    }

    /**
     * The privilege ROWS the landing page's containers reference. Membership stays empty -- the fake
     * admin passes every check by site-admin role -- but the rows must EXIST: the editors chips only
     * autocomplete stored names, and the save path drops names matching no stored row, so without these a
     * local-mode container save would silently strip the seeded editorPrivileges.
     */
    private static void addFakePrivileges() {
        savePrivilege(new Privilege("contentAdmin", "Authors templates + edits every section", List.of()));
        savePrivilege(new Privilege("eventAdmin", "Edits the home-page Events section", List.of()));
        savePrivilege(new Privilege("mediaAdmin", "Edits Documents + the media library", List.of()));
        savePrivilege(new Privilege("jsWebDev", "Saves script in templates (site admins grant this)", List.of()));
    }

    private static void savePrivilege(final Privilege privilege) {
        // Conditional like saveContent: suite tests re-run addFakeData against a shared store, and a
        // re-save would wipe any membership a test granted in the meantime.
        if (DAO.getInstance().getPrivilege(privilege.getId(), Cached.NO).isEmpty()) {
            DAO.getInstance().savePrivilege(privilege);
        }
    }

    /**
     * Media rows exercising every landing-page rule: the Documents section's age window and hidden flag, and
     * the picture-album minimum count and per-photo visibility. Every photo row gets real (tiny) bytes
     * seeded into the local photo store -- see {@link #TINY_JPEG} for why broken images are not benign.
     */
    private static void addFakeMedia() {
        final LocalDateTime now = LocalDateTime.now();
        // Documents slot: one current and visible, one hidden by flag, one aged out of the window.
        saveMedia(new MediaItem("fake-doc-1", "downloads/FakeTravelGuide.pdf", "Fake Travel Guide",
                "Current, visible", "application/pdf", 2_400_000L, "home-docs", 0,
                now.minusDays(10), "fake-seed", null, null));
        saveMedia(new MediaItem("fake-doc-2", "downloads/FakeHiddenDoc.pdf", "Hidden Doc",
                "Hidden by flag", "application/pdf", 1_000_000L, "home-docs", 1,
                now.minusDays(5), "fake-seed", null, Boolean.TRUE));
        saveMedia(new MediaItem("fake-doc-3", "downloads/FakeOldSlides.pdf", "Old Meeting Slides",
                "Aged out", "application/pdf", 9_000_000L, "home-docs", 2,
                now.minusDays(130), "fake-seed", null, null));
        // A curated row in no slot, older than the docs window: the "add an existing document" picker must
        // offer it, and placing it must restart its upload clock or it would never appear on the page.
        saveMedia(new MediaItem("fake-doc-4", "downloads/FakeRegistrationForm.pdf", "Fake Registration Form",
                "Selectable, not yet placed", "application/pdf", 350_000L, null, 0,
                now.minusDays(200), "fake-seed", null, null));
        // An ORG-owned document in the same slot: discoverable on acme.localhost only -- the shared site's
        // Documents section, library and pickers must never surface it.
        saveMedia(new MediaItem("fake-acme-doc", "downloads/FakeAcmeBrochure.pdf", "Acme Brochure",
                "Acme's own document", "application/pdf", 120_000L, "home-docs", 3,
                now.minusDays(2), "fake-seed", null, null, ACME_ORG_ID));
        // A trip page stylesheet of CFPW's (docs/conference.md "Look and feel"): the Trip Page dialog's menu offers
        // it and its Edit opens it; the bytes come from the starter until the editor saves (TripStylesheets.localGet).
        saveMedia(new MediaItem("fake-css-cfpw", "org/" + CFPW_ORG_ID + "/stylesheets/sample.css",
                "Sample trip page stylesheet", "Seeded for local mode", "text/css", 1_200L, null, 0,
                now.minusDays(1), "fake-seed", null, null, CFPW_ORG_ID));
        // Two pictures in CFPW's library, so the pickers that offer library images (the Appearance page's background
        // chooser, the Trip Page dialog's background menu) have something to offer locally, where the library cannot
        // be uploaded to. Their keys are images the webapp itself serves, so they really load.
        saveMedia(new MediaItem("fake-img-cfpw-1", "resources/images/rainbow-bg.jpg", "Rainbow over the hills",
                "Seeded for local mode", "image/jpeg", 300_000L, null, 0, now.minusDays(3), "fake-seed", null, null,
                CFPW_ORG_ID));
        saveMedia(new MediaItem("fake-img-cfpw-2", "resources/images/mary-sm.png", "Our Lady",
                "Seeded for local mode", "image/png", 40_000L, null, 0, now.minusDays(3), "fake-seed", null, null,
                CFPW_ORG_ID));
        // The galleria trip's album: 12 photos, one hidden -> 11 visible, above the min-count of 10.
        for (int i = 1; i <= 12; i++) {
            saveMedia(new MediaItem("fake-photo-past-" + i, chatPhotoKey(PUB_PAST_3D_TRIP_ID, i),
                    "Fake photo " + i, "Seeded album photo", "image/jpeg", 500_000L,
                    "tripChat-" + PUB_PAST_3D_TRIP_ID, 0, now.minusDays(13).plusHours(i), "fake-seed", null,
                    i == 12 ? Boolean.TRUE : null));
            seedPhotoBytes(chatPhotoKey(PUB_PAST_3D_TRIP_ID, i));
        }
        // The ended album trip (Discover's past list): the last photo is hidden, so the public album shows the rest.
        for (int i = 1; i <= ENDED_ALBUM_PHOTOS; i++) {
            saveMedia(new MediaItem("fake-photo-assisi-" + i, chatPhotoKey(ENDED_ALBUM_TRIP_ID, i),
                    "Assisi photo " + i, "Seeded album photo", "image/jpeg", 500_000L,
                    "tripChat-" + ENDED_ALBUM_TRIP_ID, 0, now.minusDays(36).plusHours(i), "fake-seed", null,
                    i == ENDED_ALBUM_PHOTOS ? Boolean.TRUE : null));
            seedPhotoBytes(chatPhotoKey(ENDED_ALBUM_TRIP_ID, i));
        }
        // Below the minimum: no album on the landing page.
        for (int i = 1; i <= 4; i++) {
            saveMedia(new MediaItem("fake-photo-f2-" + i, chatPhotoKey(FAKE2_TRIP_ID, i),
                    "Summer Demo photo " + i, "Seeded album photo", "image/jpeg", 500_000L,
                    "tripChat-" + FAKE2_TRIP_ID, 0, now.minusDays(2).plusHours(i), "fake-seed", null, null));
            seedPhotoBytes(chatPhotoKey(FAKE2_TRIP_ID, i));
        }
    }

    /**
     * An 8x8 JPEG, so every seeded album row has real bytes behind its key. Rows without servable bytes are
     * not merely ugly locally: each broken img 404s into the app's error page, and error-page renders are
     * JSF views -- a dozen of them evict the landing page's own view from Mojarra's logical-view LRU, and
     * its first postback dies ViewExpiredException. See ChatPhotos.seedLocalObject.
     */
    private static final byte[] TINY_JPEG = Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAoHBwgHBgoICAgLCgoLDhgQDg0NDh0VFhEYIx8lJCIfIiEmKzcvJik0KSEiMEExNDk7"
            + "Pj4+JS5ESUM8SDc9Pjv/2wBDAQoLCw4NDhwQEBw7KCIoOzs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7Ozs7"
            + "Ozs7Ozs7Ozv/wAARCAAIAAgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUF"
            + "BAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVW"
            + "V1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi"
            + "4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAEC"
            + "AxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVm"
            + "Z2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq"
            + "8vP09fb3+Pn6/9oADAMBAAIRAxEAPwC1RRRXtHGf/9k=");

    private static void seedPhotoBytes(final String key) {
        ChatPhotos.getChatPhotos().seedLocalObject(key, TINY_JPEG, "image/jpeg");
    }

    /** The v2 landing page: every section under {@link #PAGE_KEY}, containers with children, the works. */
    public static final String PAGE_KEY = "page:trip-index";

    /** The shared site's board page, {@code /board/index.jsf}: the first named content page. */
    public static final String BOARD_PAGE_KEY = "page:shared:board";
    public static final String BOARD_HEADING_ID = "9e3e19da-d361-4a9c-85ca-00950594f501";
    /** The People list container; its id is also the page anchor a webtest scopes the Add button by. */
    public static final String BOARD_LIST_ID = "0a4c05a9-03c0-41f5-8970-f669daa3dfa0";
    public static final String BOARD_PRESIDENT_ID = "fa350a42-4e4e-4a50-8b80-6a8248a82c6b";
    public static final String BOARD_KEVIN_ID = "eea89e38-fc98-485e-9523-1ad54300ffaa";
    public static final String BOARD_NO_ACCOUNT_ID = "64ddd55e-2478-4067-b047-d1075aa2e478";

    /**
     * Seeds the starter templates and a complete v2 page: STANDARD sections (title, intro, reflection),
     * two CONTAINER instances with deliberately guessable ids ({@code events}, {@code docs} -- they double
     * as the page's anchor targets) holding children that prove auto-hide and hidden-media filtering, and
     * PROGRAMMATIC sections for the pilgrimage listings and photo albums.
     */
    private static void addFakeContent() {
        // Idempotent: addFakeData runs once per DAO instance, but tests re-run it against a shared local
        // store, and a re-save of an existing versioned row trips the lost-update guard.
        StarterTemplates.all().stream()
                .filter(t -> DAO.getInstance().getTemplate(t.getId(), Cached.NO).isEmpty())
                .forEach(t -> DAO.getInstance().saveTemplate(t, 5));
        final LocalDateTime now = LocalDateTime.now();
        saveContent(new ContentInstance("fake-title", PAGE_KEY, "Title block",
                StarterTemplates.TEXT_ONLY_ID, 1,
                new HashMap<>(Map.of("body", "<div style=\"text-align:center\">"
                        + "<h1 style=\"margin-bottom:0px;\">Visit Queen of Peace</h1>"
                        + "<span style=\"font-size:1.3em\">by Center for Peace West</span></div>")),
                null, 0, 0, null, "fake-seed"));
        saveContent(new ContentInstance("fake-intro", PAGE_KEY, "Introduction",
                StarterTemplates.TEXT_ONLY_ID, 1,
                new HashMap<>(Map.of("body", "<p>Welcome to Visit Queen of Peace (fake local intro).</p>")),
                null, 1, 0, null, "fake-seed"));
        // The Events container: eventAdmin may manage its CHILDREN; the container row itself lives under
        // the page key, so retitling or deleting the container stays contentAdmin-only.
        saveContent(new ContentInstance("events", PAGE_KEY, "Events",
                StarterTemplates.CONTAINER_ID, 1, new HashMap<>(),
                null, 2, 0, null, "fake-seed", List.of("eventAdmin"), null));
        saveContent(new ContentInstance("fake-event-future", "events", "Monthly Prayer Group Meeting",
                StarterTemplates.TEXT_ONLY_ID, 1,
                new HashMap<>(Map.of("body", "First Saturday of every month at 10am. All are welcome.")),
                now.plusDays(30), 0, 0, null, "fake-seed"));
        saveContent(new ContentInstance("fake-event-past", "events", "Past Peace Mass",
                StarterTemplates.TEXT_ONLY_ID, 1,
                new HashMap<>(Map.of("body", "This event already happened and must not render.")),
                now.minusDays(3), 1, 0, null, "fake-seed"));
        saveContent(new ContentInstance("fake-pilgrimages-en", PAGE_KEY, "English Medjugorje Pilgrimages",
                StarterTemplates.PILGRIMAGES_ID, 1,
                new HashMap<>(Map.of("language", "English", "cfpwOnly", "false")),
                null, 3, 0, null, "fake-seed"));
        saveContent(new ContentInstance("fake-pilgrimages-es", PAGE_KEY,
                "Peregrinaciones españolas a Medjugorje",
                StarterTemplates.PILGRIMAGES_ID, 1,
                new HashMap<>(Map.of("language", "Spanish", "cfpwOnly", "false")),
                null, 4, 0, null, "fake-seed"));
        // Reflection is a titleless container so its CHILD's title renders as the heading (a page-level
        // STANDARD section deliberately shows no title -- the title block and intro would sprout ones).
        saveContent(new ContentInstance("reflection", PAGE_KEY, "",
                StarterTemplates.CONTAINER_ID, 1, new HashMap<>(),
                null, 5, 0, null, "fake-seed"));
        saveContent(new ContentInstance("fake-reflection", "reflection", "Jan 25th, 2026 Reflection",
                StarterTemplates.YOUTUBE_VIDEO_ID, 1,
                new HashMap<>(Map.of("videoUrl", "https://www.youtube.com/watch?v=bW7s8YCJjoI",
                        "caption", "A reflection on Our Lady's monthly message.")),
                null, 0, 0, null, "fake-seed"));
        saveContent(new ContentInstance("fake-albums", PAGE_KEY, "Pilgrimage Pictures",
                StarterTemplates.PHOTO_ALBUMS_ID, 1, new HashMap<>(),
                null, 6, 0, null, "fake-seed"));
        // The Documents container: File children reference media rows; fake-doc-2 is hidden media, so its
        // child must render nothing on the public page (live filtering, not duplicated state). Its
        // per-instance allow-list admits only File items, so its Add button skips the template picker.
        saveContent(new ContentInstance("docs", PAGE_KEY, "Documents",
                StarterTemplates.DOCUMENT_LIST_ID, 1, new HashMap<>(),
                null, 7, 0, null, "fake-seed", List.of("mediaAdmin"), List.of(StarterTemplates.FILE_ID)));
        saveContent(new ContentInstance("fake-file-1", "docs", "Travel Guide",
                StarterTemplates.FILE_ID, 1,
                new HashMap<>(Map.of("mediaId", "fake-doc-1")),
                null, 0, 0, null, "fake-seed"));
        saveContent(new ContentInstance("fake-file-hidden", "docs", "Hidden Doc Link",
                StarterTemplates.FILE_ID, 1,
                new HashMap<>(Map.of("mediaId", "fake-doc-2")),
                null, 1, 0, null, "fake-seed"));
        addFakeBoardPage();
        addFakePayPage();
        // The product's own page (www.localhost): the same rows the production bootstrap script installs,
        // pinned to the band templates' current versions, so the full-width layout renders real content.
        MarketingPageBootstrap.rows(FakeData::currentTemplateVersion).forEach(FakeData::saveContent);
    }

    /**
     * The fake CFPW organization's "How to pay" page ({@code trip/pay.xhtml}), so the page can be demonstrated
     * and tested locally with more than the generic starter: one text row under the organization's pay page key,
     * in the starter row's own id (so the app's first-visit seed finds the page already authored and adopts it).
     * Every detail is made up and says so: this repository is public, and no real payee belongs in it.
     */
    private static void addFakePayPage() {
        final Organization.Id cfpw = Organization.Id.from(CFPW_ORG_ID);
        saveContent(new ContentInstance(OrgPageBootstrap.payRowId(cfpw), OrgPageBootstrap.payPageKey(cfpw),
                "How to pay", StarterTemplates.TEXT_ONLY_ID, currentTemplateVersion(StarterTemplates.TEXT_ONLY_ID),
                new HashMap<>(Map.of("body", FAKE_PAY_BODY)), null, 0, 0, null, "fake-seed"));
    }

    /** Demo instructions only: example.com addresses, a 555 phone number, a post office box that does not exist. */
    static final String FAKE_PAY_BODY = "<h2>How to Make a Payment</h2>"
            + "<p>These are demo instructions for the local CFPW organization. Every detail below is made up.</p>"
            + "<h3>Pay Online (Preferred)</h3>"
            + "<p><strong>Bank transfer</strong></p>"
            + "<p>A bank transfer is fast and <strong>free</strong>. Note the trip and your name(s).</p>"
            + "<ul><li>Send payment to: <strong>pay@example.com</strong></li></ul>"
            + "<h3>Pay by Check</h3>"
            + "<p>Make check out to:</p><p><strong>CFPW Demo Organization</strong></p>"
            + "<p>Mail check to:</p><p><strong>PO Box 000<br>Example City, OR 00000</strong></p>"
            + "<p>Questions? Call (555) 010-0100 or write to <a href=\"mailto:pay@example.com\">pay@example.com</a>."
            + "</p>";

    /**
     * The shared site's board page ({@code /board/index.jsf}), the first NAMED content page: a heading, then
     * a People list holding three Person cards -- the admin as President, Kevin (whose account address is
     * the signed-in-only line), and a name-only row with no account at all (the production page has one of
     * those too). No persona's own fields are changed for this: other suites edit those profiles, and the
     * account-cell rule is unit-tested on people the test owns (ContentPersonTest).
     */
    private static void addFakeBoardPage() {
        final Person kevin = DAO.getInstance().getPersonByEmail(localEmail("user3"), Cached.NO);
        saveContent(new ContentInstance(BOARD_HEADING_ID, BOARD_PAGE_KEY, "Heading",
                StarterTemplates.TEXT_ONLY_ID, currentTemplateVersion(StarterTemplates.TEXT_ONLY_ID),
                new HashMap<>(Map.of("body", "<h2>Board of Directors</h2><div style=\"text-align:center\">"
                        + "To email all Directors: <a href=\"mailto:board@example.com\"><b>board@example.com"
                        + "</b></a></div>")),
                null, 0, 0, null, "fake-seed"));
        saveContent(new ContentInstance(BOARD_LIST_ID, BOARD_PAGE_KEY, "",
                StarterTemplates.PEOPLE_LIST_ID, currentTemplateVersion(StarterTemplates.PEOPLE_LIST_ID),
                new HashMap<>(), null, 1, 0, null, "fake-seed", null, List.of(StarterTemplates.PERSON_ID)));
        saveContent(boardMember(BOARD_PRESIDENT_ID, "admin user", 0, Map.of("personId", ADMIN_PERSON_ID,
                "role", "President", "publicEmail", "president@example.com")));
        saveContent(boardMember(BOARD_KEVIN_ID, "Kevin Paulsen", 1, Map.of("personId", kevin.getId().getValue(),
                "publicEmail", "kevin@example.com")));
        saveContent(boardMember(BOARD_NO_ACCOUNT_ID, "Pat Example", 2, Map.of("name", "Pat Example",
                "publicEmail", "pat@example.com", "phone", "(555) 010-0099")));
    }

    /** A Person card; its title is never shown on the page, only in the editor's dialogs and Arrange list. */
    private static ContentInstance boardMember(final String id, final String title, final int position,
            final Map<String, String> values) {
        return new ContentInstance(id, BOARD_LIST_ID, title, StarterTemplates.PERSON_ID,
                currentTemplateVersion(StarterTemplates.PERSON_ID), new HashMap<>(values), null, position, 0,
                null, "fake-seed");
    }

    /** The version a seeded content row pins: the template's current one (the starters were just saved). */
    private static int currentTemplateVersion(final String templateId) {
        return DAO.getInstance().getTemplate(templateId, Cached.NO).map(ContentTemplate::getVersion).orElse(1);
    }

    private static void saveMedia(final MediaItem item) {
        if (!DAO.getInstance().saveMedia(item)) {
            throw new IllegalStateException("Failed to seed fake media: " + item.getId());
        }
    }

    private static void saveContent(final ContentInstance instance) {
        if (DAO.getInstance().getContent(instance.getId(), Cached.NO).isPresent()) {
            return;     // already seeded (tests re-run addFakeData against a shared local store)
        }
        if (!DAO.getInstance().saveContent(instance, 5)) {
            throw new IllegalStateException("Failed to seed fake content: " + instance.getId());
        }
    }

    static List<Person> initFakePeople() {
        final List<Person> people = new ArrayList<>();
        people.add(new Person(null, "Joe", "Joseph", "Bob", "Smith", Sex.Male,
                LocalDate.of(1947, 2, 11), null, "u1", null, null, null, null, null, null, null, null));
        people.add(Person.builder()
                .id(Person.Id.from(ADMIN_PERSON_ID))
                .first("admin")
                .last("user")
                .email(localEmail("admin"))
                .build());
        // Every LOGIN PERSONA carries a real address, because a lot of behaviour now turns on having a
        // mailable one -- family-manager grants, the unlink email rule, the chat-digest question -- and a
        // bare persona ("user2") is a login name, not an address. Signing in is unchanged: you still type
        // "user2", and PersonDAO resolves it (local mode only). Joe Smith above keeps a bare "u1" ON
        // PURPOSE: production holds both shapes, and he is data rather than a login, so the invalid-address
        // paths stay exercised without breaking anyone's sign-in.
        people.add(new Person(null, "Ken", "Kenneth", "", "Paulsen", Sex.Male,
                LocalDate.of(1977, 12, 11), null, localEmail("user2"), null, null, null, null, null, null,
                null, null));
        people.add(new Person(null, null, "Kevin", "David", "Paulsen", Sex.Male,
                LocalDate.of(1987, 9, 27), null, localEmail("user3"), null, null, null, null, null, null,
                null, null));
        people.add(new Person(null, "Trinity", "Trinity", "Anne", "Paulsen", Sex.Female,
                LocalDate.of(1979, 12, 11), null, localEmail("user4"), null, null, null, null, null, null,
                null, null));
        final Person dave = new Person(null, "Dave", "David", "A", "Robinson", Sex.Male,
                LocalDate.of(1999, 1, 30), null, localEmail("user5"), null, null, null, null, null, null,
                null, null);
        // Dave keeps his itinerary to himself: the opted-out branch of shared itineraries, on a trip that shares
        // them (docs/shared-itineraries.md).
        dave.getPrivacy().setItineraryShared(false);
        people.add(dave);
        people.add(new Person(null, "Matt", "Matthew", null, "Smith", Sex.Male,
                LocalDate.of(2010, 6, 1), null, localEmail("user6"), null, null, null, null, null, null,
                null, null));
        return people;
    }

    /** Where a seeded album photo lives, the same {@code chat/{tripId}/...} shape the upload servlet writes. */
    private static String chatPhotoKey(final String tripId, final int index) {
        return "chat/" + tripId + "/fake-" + index + ".jpg";
    }

    /** The mailable address a persona's seeded Person holds. Signing in still uses the bare persona. */
    static String localEmail(final String persona) {
        return persona.contains("@") ? persona : persona + LOCAL_EMAIL_DOMAIN;
    }

    private static final String LOCAL_EMAIL_DOMAIN = "@example.com";

    static List<Trip> initFakeTrips() {
        // Trip 1
        final List<Trip> trips = new ArrayList<>();
        final List<Person.Id> allPeople = getFakePeople().stream().map(Person::getId).collect(Collectors.toList());
        final List<TripEvent> events = new ArrayList<>();
        events.add(newTripEvent(FAKE_TRIP_LODGING_EVENT_ID, TripEvent.Type.LODGING, "Hotel", "Super Duper Palace",
                fakeStayStart(), fakeStayEnd(), List.of(allPeople.get(2)), null));
        // The flights are dated FROM the stay, at plausible hours: land after check-in, fly home after
        // check-out. They used to carry whatever time of day the seed ran at, which put a "departure" flight
        // hours before check-out and an arrival flight before check-in -- and left the flight-based
        // inference (getLodgingArrivalDate/getLodgingDepartureDate, and the two tests that pin it) resting
        // on the order two now() calls happened to be evaluated in.
        events.add(newTripEvent(FAKE_TRIP_SEA_EWR_EVENT_ID, TripEvent.Type.FLIGHT, "SEA -> EWR", "Alaska flight 94",
                fakeStayStart().plusDays(2).withHour(14), null, List.of(allPeople.get(2)), null));
        events.add(newTripEvent(FAKE_TRIP_PDX_EWR_EVENT_ID, TripEvent.Type.FLIGHT, "PDX -> EWR",
                // Takes off two hours before check-in; an end-less flight lands three hours later, so Kevin
                // reaches the hotel an hour after it opens -- the "arrived with the group" case.
                "Alaska flight 54", fakeStayStart().minusHours(2), null, List.of(allPeople.get(3)), null));
        events.add(newTripEvent(FAKE_TRIP_SPU_SEA_EVENT_ID, TripEvent.Type.FLIGHT, "SPU -> SEA",
                "Direct charter flight", fakeStayStart().plusDays(7).withHour(9), null,
                List.of(allPeople.get(2)), null));
        final TripEvent charter = newTripEvent(FAKE_TRIP_CHARTER_EVENT_ID, TripEvent.Type.FLIGHT, "SPU -> SEA",
                "Direct charter flight", fakeStayEnd().plusHours(3), null, null, null);
        charter.getParticipants().add(allPeople.get(2));
        charter.getParticipants().add(allPeople.get(5));
        charter.getParticipants().add(allPeople.get(3));
        charter.getParticipants().add(allPeople.get(0));
        events.add(charter);
        // Ground legs, appended AFTER the flights on purpose: TripEventParticipationTest picks "the first
        // event without person N", which must stay the lodging event. The inbound transfer is what the Add
        // Ground Transport dialog writes (composed title and notes PLUS the stored parts), so the Ground
        // Transportation report and the editor's Edit round-trip both have a modern row locally; the outbound
        // one is the legacy shape, free text with no details, so the report's fallback renders somewhere too.
        final TripEvent transferIn = newTripEvent(FAKE_TRIP_TRANSFER_IN_EVENT_ID, TripEvent.Type.GROUND,
                TripEventComposer.composeRouteTitle("Split", "Medjugorje", false),
                TripEventComposer.composeGroundNotes("Globtour bus", fakeStayStart().minusHours(3),
                        fakeStayStart().minusMinutes(30)),
                fakeStayStart().minusHours(3), fakeStayStart().minusMinutes(30),
                List.of(allPeople.get(2), allPeople.get(3), allPeople.get(4)), null);
        transferIn.setDetails(groundDetails("Split", "Medjugorje", "Globtour bus"));
        events.add(transferIn);
        events.add(newTripEvent(FAKE_TRIP_TRANSFER_OUT_EVENT_ID, TripEvent.Type.GROUND, "Medjugorje -> Split",
                "Return transfer to the airport", fakeStayEnd(), fakeStayEnd().plusMinutes(90),
                List.of(allPeople.get(2), allPeople.get(5)), null));
        // A leg that is still going after midnight, so the report's two date shapes (one day, and a span of
        // two) both render locally and in the browser tests.
        final TripEvent nightRide = newTripEvent(FAKE_TRIP_TRANSFER_NIGHT_EVENT_ID, TripEvent.Type.GROUND,
                TripEventComposer.composeRouteTitle("SJJ", "Medjugorje", false),
                TripEventComposer.composeGroundNotes("Gogo (bus)", fakeStayStart().minusDays(1).withHour(20),
                        fakeStayStart().withHour(1)),
                fakeStayStart().minusDays(1).withHour(20), fakeStayStart().withHour(1),
                List.of(allPeople.get(0), allPeople.get(6)), null);
        nightRide.setDetails(groundDetails("SJJ", "Medjugorje", "Gogo (bus)"));
        events.add(nightRide);
        // Person-modeled trip staff (2026-08-24): Ken and Trinity carry REAL @example.com addresses, so
        // the registration popup's facilitator contact block has something to show locally.
        final List<Person.Id> tripStaff = getFakePeople().stream()
                .filter(person -> localEmail("user2").equals(person.getEmail())
                        || localEmail("user4").equals(person.getEmail()))
                .map(Person::getId)
                .collect(Collectors.toList());
        trips.add(Trip.builder()
                .id(FAKE_TRIP_ID)
                .title("Spring Demo Trip")
                .orgId(CFPW_ORG_ID)
                .openToPublic(false)
                // Rich HTML like the office writes on the site: the pages render it unescaped and the app
                // must too (images, an embedded video, formatting), so the local fixture carries all three.
                .description("<p>Join us for the <b>Spring Demo Trip</b>: ten days in Medjugorje.</p>"
                        + "<p><img src=\"/resources/images/mary-sm.png\" alt=\"Our Lady of Medjugorje\" /></p>"
                        + "<ul><li>Daily Mass at St. James</li><li>Climb <i>Apparition Hill</i></li></ul>"
                        + "<p><iframe src=\"https://www.youtube.com/embed/jNQXAC9IVRw\" title=\"Video\" "
                        + "allowfullscreen=\"\"></iframe></p>"
                        + "<p>Questions? <a href=\"https://visitqueenofpeace.com/\">Visit our site</a>.</p>")
                .startDate(LocalDateTime.now().plusDays(48))
                .endDate(LocalDateTime.now().plusDays(60))
                .people(allPeople)
                .tripEvents(events)
                .regOptions(getDefaultOptions())
                .facilitatorIds(tripStaff)
                .directorIds(List.of(tripStaff.get(0)))
                .build());
        // The demo trip shares itineraries, so both of the feature's branches run locally; every other seeded
        // trip keeps the pre-existing default (off).
        trips.get(trips.size() - 1).setItinerarySharing(true);

        // Trip 2
        final List<Person.Id> somePeople = getFakePeople().stream()
                .filter(p -> !p.getLast().equals("Paulsen"))
                .map(Person::getId)
                .collect(Collectors.toList());
        final List<TripEvent> events2 = new ArrayList<>();
        events2.add(newTripEvent(FAKE2_LODGING_EVENT_ID, TripEvent.Type.LODGING, "Hotel", "Hilton",
                LocalDateTime.now().minusDays(4), LocalDateTime.now(), null, null));
        events2.add(newTripEvent(FAKE2_SEA_LGW_EVENT_ID, TripEvent.Type.FLIGHT, "SEA -> LGW", "Alaska flight 255",
                LocalDateTime.now().minusDays(5), null, null, null));
        // Notes stored as a row from before notes were cleaned (medjugorje#156) can hold: formatting to keep and an
        // image handler that must never run. Only a seed can hold it -- every write path cleans now -- so the
        // browser test proves the READ paths clean (EventNotesPwIT).
        events2.add(newTripEvent(FAKE2_DBV_KEF_EVENT_ID, TripEvent.Type.FLIGHT, "DBV -> KEF",
                "<p>Trip for 1 to <span style=\"color: rgb(230, 0, 0)\">Iceland</span></p>"
                        + "<img src=x onerror=\"window.pwLegacyNoteRan=1\">",
                LocalDateTime.now(), null, null, null));
        final Trip summer = Trip.builder()
                .id(FAKE2_TRIP_ID)
                .title("Summer Demo Trip")
                .orgId(CFPW_ORG_ID)
                .openToPublic(true)
                // Legacy free-form staff strings, NO id lists: keeps the deprecated fallback branch of
                // getFacilitators()/getDirector() rendering somewhere locally.
                .facilitators("The Legacy Organizer Team")
                .director("Fr. Legacy")
                .description("Trip Description")
                .startDate(LocalDateTime.now().minusDays(4))
                .endDate(LocalDateTime.now().plusDays(7))
                .people(somePeople)
                .tripEvents(events2)
                .regOptions(getDefaultOptions())
                .build();
        // The trip rung of the payment ladder: this trip pays through the INLINE fake (the Payment Element
        // page), while the org default keeps the Spring Demo on the redirect fake (the PayPal-shaped flow).
        summer.getPaymentConfig().setProcessorConfigId(CFPW_INLINE_PROCESSOR_ID);
        trips.add(summer);
        addLandingPageSeeds(trips, allPeople, tripStaff);
        addPicturedTrips(trips);
        trips.add(conferenceSeed(tripStaff));
        return trips;
    }

    // The pictured trips (issue 154; owner 2026-11-16: local test trips use the card prototype's pictures and names).
    public static final String PIC_MEDJUGORJE_TRIP_ID = "45eccf71-19e4-447b-a559-7631df5c8c67";
    public static final String PIC_DAYTRIPS_TRIP_ID = "137417e5-3b50-408b-bccd-a0cfc30e9e39";
    public static final String PIC_FATIMA_TRIP_ID = "ad26d996-2b87-4fbe-94bf-0b37aba8e8ac";
    public static final String PIC_SURFCUP_TRIP_ID = "a137e62c-a4b2-43e1-80f8-e3142e3bef6f";
    public static final String PIC_VEGAS_TRIP_ID = "09f94d8e-847e-476a-be29-a875a41e8619";
    public static final String PIC_PERU_TRIP_ID = "9a04e6da-3d3d-4f93-a35f-54fd99925503";
    public static final String PIC_TREK_TRIP_ID = "747ce2dd-7593-4964-8142-2c480f733ba1";
    /**
     * An ENDED CFPW trip that Discover still lists in its past list ({@code when=past}, 2026-11-19), with a public
     * chat album (six visible photos and a hidden one: fewer than the landing page's ten, so it adds no home album)
     * and an invited chat guest who is NOT on its roster: Matt (user6). Joe Smith (data, not a login) is its whole
     * roster, so signing in as Matt exercises the guest's album (hidden photo included); signed out, the apps see
     * the trip under Past with "View photos".
     */
    public static final String ENDED_ALBUM_TRIP_ID = "c5a0f0b3-6f1e-4d1a-9a57-2f5d1b7e8a41";
    /** How many photos the ended album trip's chat album holds; the last one is hidden. */
    static final int ENDED_ALBUM_PHOTOS = 7;

    /**
     * Seven public trips with real pictures, places and tags, so the listing cards, the trip page's gallery and the
     * apps have something to show locally: a nine-picture trip, a long title, a trip with NO picture (the fallback
     * cover), one that has started (Closed) and one whose two places are taken (Full, with the registrations
     * {@link #addPicturedTripRegistrations} files). Three are CFPW's, owned by the CFPW organization (they were
     * org-less until medjugorje#155): Discover lists only a trip whose organization allows it, so with Acme's four
     * local mode has two organizations to discover (the landing seeds beside them are CFPW's too now, and the
     * External Demo is {@link #EXTERNAL_ORG_ID}'s). The shared
     * site lists them as before: CFPW has no site of its own. Four are Acme's, so an org site lists its own. Beta
     * deliberately gets none: the browser tests rely on Beta's site having no trip at all. Every
     * CFPW one starts well after the seeds above: the countdown cards and the tests that count the next CFPW trip
     * are theirs. The existing Holy Angels Demo gains a cover too, so the next departure the shared site features
     * is a pictured trip.
     */
    private static void addPicturedTrips(final List<Trip> trips) {
        trips.stream().filter(trip -> PUB_EN_1_TRIP_ID.equals(trip.getId())).findFirst()
                .ifPresent(FakeData::pictureHolyAngelsDemo);
        trips.add(pictured(PIC_MEDJUGORJE_TRIP_ID, "Medjugorje Pilgrimage 2026", CFPW_ORG_ID, "CFPW", 150, 159,
                "Medjugorje, Bosnia and Herzegovina", "BA", "$3,290 from Portland", 40, List.of("pilgrimage"),
                "apparition-hill-sunset", "st-james", "valley", "outdoor-altar", "candles", "stone-church",
                "monastery", "sheep", "evening-hill"));
        trips.add(pictured(PIC_DAYTRIPS_TRIP_ID,
                "Tihaljina, Siroki Brijeg and Mostar: Day Trips from Medjugorje for Returning Pilgrims",
                CFPW_ORG_ID, "CFPW", 200, 208, "Medjugorje, Bosnia and Herzegovina", "BA", "$2,650 from Seattle", 30,
                List.of("pilgrimage", "tour"), "monastery", "stone-church"));
        final Trip fatima = pictured(PIC_FATIMA_TRIP_ID, "Fatima and Lourdes Retreat", CFPW_ORG_ID, "CFPW", 230, 240,
                "Fatima, Portugal and Lourdes, France", "PT", null, 40, List.of("retreat"));
        // The local trip that crosses a border (2026-11-17): a listing must find it under either country.
        fatima.setCountries(List.of("PT", "FR"));
        trips.add(fatima);
        trips.add(pictured(PIC_SURFCUP_TRIP_ID, "Surf Cup Showcase - San Diego", ACME_ORG_ID, "Acme Inc", -1, 2,
                "Del Mar, California", "US", "$690 per player", null, List.of("youth"), "surf-cup",
                "soccer-warmup"));
        trips.add(pictured(PIC_VEGAS_TRIP_ID, "Las Vegas Players Showcase", ACME_ORG_ID, "Acme Inc", 95, 98,
                "Las Vegas, Nevada", "US", "$640 per player", null, List.of("youth"), "soccer-match"));
        final Trip peru = pictured(PIC_PERU_TRIP_ID, "Peru Family Adventure", ACME_ORG_ID, "Acme Inc", 45, 56,
                "Paracas, Cusco and the Amazon, Peru", "PE", "$2,140 per person", null, List.of("family", "tour"),
                "cusco-plaza", "ballestas-arch", "huacachina-dunes");
        // Spanish on purpose: Acme's starter section lists every language ("Any"), so its next departure is the one
        // seed where a Spanish trip is featured in a section that is not itself Spanish (OrgSubdomainPwIT).
        peru.setLanguage(Language.Spanish);
        trips.add(peru);
        trips.add(pictured(PIC_TREK_TRIP_ID, "Machu Picchu Trek 2027", ACME_ORG_ID, "Acme Inc", 110, 121,
                "Cusco and the Inca Trail, Peru", "PE", "$3,410 from Portland", 2, List.of("tour"), "andes-train"));
        final Trip assisi = pictured(ENDED_ALBUM_TRIP_ID, "Assisi and Rome Retreat 2026", CFPW_ORG_ID, "CFPW", -40,
                -32, "Assisi and Rome, Italy", "IT", "$2,980 from Portland", null, List.of("retreat"), "stone-church",
                "candles");
        assisi.setPeople(new ArrayList<>(getFakePeople().stream().filter(person -> "u1".equals(person.getEmail()))
                .map(Person::getId).toList()));
        trips.add(assisi);
    }

    private static void pictureHolyAngelsDemo(final Trip trip) {
        trip.setDestination("Medjugorje, Bosnia and Herzegovina");
        trip.setCountry("BA");
        trip.setTags(List.of("pilgrimage"));
        trip.setPictures(demoPictures(trip.getId(), "st-james", "valley", "candles"));
    }

    private static Trip pictured(final String id, final String title, final String orgId, final String provider,
            final int startInDays, final int endInDays, final String destination, final String country,
            final String price, final Integer regLimit, final List<String> tags, final String... pictures) {
        final Trip trip = Trip.builder()
                .id(id)
                .title(title)
                .openToPublic(true)
                .provider(provider)
                .language(Language.English)
                .estimatedPrice(price)
                .startDate(LocalDateTime.now().plusDays(startInDays))
                .endDate(LocalDateTime.now().plusDays(endInDays))
                .regLimit(regLimit)
                .regOptions(getDefaultOptions())
                .tripEvents(seedEvents(id, startInDays))
                .tags(tags)
                .pictures(demoPictures(id, pictures))
                .build();
        if (orgId != null) {
            trip.setOrgId(orgId);
        }
        trip.setDestination(destination);
        trip.setCountry(country);
        return trip;
    }

    private static List<TripPicture> demoPictures(final String tripId,
            final String... names) {
        final List<TripPicture> pictures = new ArrayList<>();
        for (final String name : names) {
            pictures.add(DemoTripPictures.pictureFor(tripId, name));
        }
        return pictures;
    }

    /**
     * The Machu Picchu trek is FULL: its two places are taken by Trinity and Dave, so the listing's Full state and
     * the trip page's "full" block render locally. Guarded on the trip like the conference's registrations.
     *
     * <p>They hold CONFIRMED registrations WITHOUT a roster seat, which no real flow leaves behind, and on purpose:
     * a traveler on an organization's trip is listed among its people, and every seeded persona carries another
     * fixture's invariant (Dave and Trinity stay outside Acme; Matt is on no Acme trip; Kevin's current Acme trip
     * is the Acme Retreat). Seating any of them here fails the browser tests that rely on those (tried 2026-11-16).
     */
    private static void addPicturedTripRegistrations() {
        final Person trinity = DAO.getInstance().getPersonByEmail(localEmail("user4"), Cached.NO);
        final Person dave = DAO.getInstance().getPersonByEmail(localEmail("user5"), Cached.NO);
        if (trinity == null || dave == null) {
            return;
        }
        try {
            if (DAO.getInstance().getRegistrations(PIC_TREK_TRIP_ID, Cached.NO).isEmpty()) {
                for (final Person.Id who : List.of(trinity.getId(), dave.getId())) {
                    DAO.getInstance().saveRegistration(new Registration(PIC_TREK_TRIP_ID, who,
                            LocalDateTime.now().minusDays(5), Registration.Status.CONFIRMED, new HashMap<>()));
                }
            }
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake pictured-trip seed: could not save its registrations", ex);
        }
    }

    /** "2027 Mar: Peace Conference Demo": the CONFERENCE-kind seed (docs/conference.md, docs/checkout.md). */
    public static final String CONF_TRIP_ID = "c0f3a7d1-5b2e-4c88-9a1d-7e4f2b6c8d05";
    /** The conference's typed questions, by option id: the admission choice and the paid add-ons. */
    public static final int CONF_ADMISSION_OPT = 1;
    public static final int CONF_EXTRAS_OPT = 2;
    public static final int CONF_SHIRT_SIZE_OPT = 3;
    public static final int CONF_DIETARY_OPT = 4;
    /** The admission choices' fixed ids (what answers store). */
    public static final String CONF_FULL_WEEKEND = "full-weekend";
    public static final String CONF_FRIDAY = "friday";
    public static final String CONF_SATURDAY = "saturday";
    public static final String CONF_HOTEL_WEEKEND = "hotel-weekend";
    public static final String CONF_TSHIRT = "tshirt";
    /** The seeded agenda event kept off the public schedule. */
    public static final String CONF_HIDDEN_EVENT_TITLE = "Volunteer briefing";

    /**
     * A public CFPW conference 75 days out, three days long: a required priced admission question (with a hotel-guest
     * variant behind an attestation), a priced add-on that age pricing does not touch, two unpriced typed questions,
     * a two-day agenda with presenters, rooms and tracks (one event hidden from the public schedule) and the lodging
     * event every seed carries. Its registrations are seeded after the people exist
     * ({@link #addFakeConferenceRegistrations}).
     */
    private static Trip conferenceSeed(final List<Person.Id> tripStaff) {
        final LocalDate day1 = LocalDate.now().plusDays(75);
        final List<String> allDays = List.of(day1.toString(), day1.plusDays(1).toString(), day1.plusDays(2).toString());
        final List<RegistrationOption> questions = List.of(
                new RegistrationOption(CONF_ADMISSION_OPT, "Admission", "Which days are you attending?", true,
                        RegistrationOption.QuestionType.CHOICE, true, List.of(
                                new OptionChoice(CONF_FULL_WEEKEND, "Full weekend", 15000L, null, null, allDays, null),
                                new OptionChoice(CONF_FRIDAY, "Friday only", 6000L, null, null,
                                        List.of(allDays.get(0)), null),
                                new OptionChoice(CONF_SATURDAY, "Saturday only", 6000L, null, null,
                                        List.of(allDays.get(1)), null),
                                new OptionChoice(CONF_HOTEL_WEEKEND, "Full weekend (conference hotel guest)", 12000L,
                                        null, "I am staying at the conference hotel", allDays, null))),
                new RegistrationOption(CONF_EXTRAS_OPT, "Extras", "Optional add-ons", true,
                        RegistrationOption.QuestionType.MULTI_CHOICE, false, List.of(
                                new OptionChoice(CONF_TSHIRT, "Conference T-shirt", 2000L, null, null, null, null))),
                new RegistrationOption(CONF_SHIRT_SIZE_OPT, "T-shirt size", "Only if you ordered a shirt", true,
                        RegistrationOption.QuestionType.CHOICE, false, List.of(
                                sizeChoice("s", "Small"), sizeChoice("m", "Medium"),
                                sizeChoice("l", "Large"), sizeChoice("xl", "X-Large"))),
                new RegistrationOption(CONF_DIETARY_OPT, "Dietary needs", "Allergies or restrictions", true));
        final List<TripEvent> events = new ArrayList<>();
        events.add(agendaEvent(1, "Opening session", day1.atTime(9, 0), "Fr. Demo Director", "Main Hall", null));
        events.add(agendaEvent(2, "Keynote: Living the Messages", day1.atTime(11, 0), "Sr. Demo Speaker",
                "Main Hall", null));
        events.add(agendaEvent(3, "Youth workshop", day1.plusDays(1).atTime(10, 0), "Demo Youth Team", "Room B",
                "Youth"));
        final TripEvent hidden = agendaEvent(4, CONF_HIDDEN_EVENT_TITLE, day1.plusDays(1).atTime(8, 0), null,
                "Green Room", null);
        hidden.getDetails().put(TripEvent.Detail.AGENDA_HIDDEN.key(), "true");
        events.add(hidden);
        events.add(agendaEvent(5, "Closing Mass", day1.plusDays(2).atTime(11, 0), null, "Main Hall", null));
        events.add(newTripEvent(conferenceEventId(6), TripEvent.Type.LODGING, "Conference hotel", "Seeded lodging",
                day1.minusDays(1).atTime(15, 0), day1.plusDays(2).atTime(11, 0), null, null));
        return Trip.builder()
                .id(CONF_TRIP_ID)
                .title("2027 Mar: Peace Conference Demo")
                .kind(TripKind.CONFERENCE)
                .orgId(CFPW_ORG_ID)
                .openToPublic(true)
                .provider("CFPW")
                .language(Language.English)
                .description("<p>Three days of talks, prayer and music: the <b>Peace Conference Demo</b>.</p>")
                .startDate(day1.atTime(8, 0))
                .endDate(day1.plusDays(2).atTime(17, 0))
                .regLimit(150)
                .regOptions(questions)
                .checkout(conferencePricing())
                .tripEvents(events)
                .facilitatorIds(tripStaff)
                .build();
    }

    /**
     * The conference's priced-checkout policy (docs/checkout.md): ON, paid registrations confirmed outright, infants
     * free and children capped at $50, and two codes: SPEAKER (the full weekend at no cost, five uses) and EARLY10.
     */
    private static org.paulsens.trip.model.CheckoutConfig conferencePricing() {
        final java.util.List<org.paulsens.trip.model.AgeBand> bands = List.of(
                new org.paulsens.trip.model.AgeBand("Infant (0-3)", 0, 3, new org.paulsens.trip.model.Concession(
                        org.paulsens.trip.model.Concession.Kind.COMPLIMENTARY, 0, 0L, null, null, null)),
                new org.paulsens.trip.model.AgeBand("Child (4-10)", 4, 10, new org.paulsens.trip.model.Concession(
                        org.paulsens.trip.model.Concession.Kind.FIXED_PRICE, 0, 5000L, null, null, null)));
        final java.util.List<org.paulsens.trip.model.DiscountCode> codes = List.of(
                new org.paulsens.trip.model.DiscountCode("SPEAKER", "Speakers and their families",
                        new org.paulsens.trip.model.Concession(org.paulsens.trip.model.Concession.Kind.FIXED_PRICE,
                                0, 0L, null, null, null), null, List.of(CONF_FULL_WEEKEND), null, 5),
                new org.paulsens.trip.model.DiscountCode("EARLY10", "Early registration",
                        new org.paulsens.trip.model.Concession(org.paulsens.trip.model.Concession.Kind.PERCENT,
                                1000, 0L, null, null, null), null, null, null, null));
        return new org.paulsens.trip.model.CheckoutConfig(Boolean.TRUE, Boolean.TRUE, null, null, bands, codes);
    }

    /** One EVENT on the conference agenda, its presenter, room and track stored as the event dialog stores them. */
    private static TripEvent agendaEvent(final int n, final String title, final LocalDateTime start,
            final String presenter, final String location, final String track) {
        final TripEvent event = newTripEvent(conferenceEventId(n), TripEvent.Type.EVENT, title, "", start,
                start.plusHours(1), null, null);
        final Map<String, String> details = new LinkedHashMap<>();
        putDetail(details, TripEvent.Detail.PRESENTER, presenter);
        putDetail(details, TripEvent.Detail.LOCATION, location);
        putDetail(details, TripEvent.Detail.TRACK, track);
        event.setDetails(details);
        return event;
    }

    private static void putDetail(final Map<String, String> details, final TripEvent.Detail which,
            final String value) {
        if (value != null) {
            details.put(which.key(), value);
        }
    }

    private static OptionChoice sizeChoice(final String id, final String label) {
        return new OptionChoice(id, label, 0L, null, null, null, null);
    }

    private static String conferenceEventId(final int n) {
        return UUID.nameUUIDFromBytes(("conf-event:" + n).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * The conference's two registrations, once the people exist: Trinity (user4) CONFIRMED and on the roster for the
     * full weekend, with a ticket; Dave (user5) PENDING for Friday only. Through the DAO (the seed is data, not a
     * flow); guarded so a re-run adds nothing.
     */
    private static void addFakeConferenceRegistrations() {
        final Person trinity = DAO.getInstance().getPersonByEmail(localEmail("user4"), Cached.NO);
        final Person dave = DAO.getInstance().getPersonByEmail(localEmail("user5"), Cached.NO);
        final Trip conference = DAO.getInstance().getTrip(CONF_TRIP_ID, Cached.NO).orElse(null);
        if (trinity == null || dave == null || conference == null) {
            return;
        }
        try {
            // Guarded on the TRIP, not on a person: a re-seed mints new fake people, and a per-person guard
            // filed a second pair of rows (test-caught).
            List<Registration> regs = DAO.getInstance().getRegistrations(CONF_TRIP_ID, Cached.NO);
            if (regs.isEmpty()) {
                DAO.getInstance().saveRegistration(org.paulsens.trip.action.RegistrationCommands.withTicket(
                        conferenceRegistration(trinity.getId(), Registration.Status.CONFIRMED, CONF_FULL_WEEKEND)));
                DAO.getInstance().saveRegistration(
                        conferenceRegistration(dave.getId(), Registration.Status.PENDING, CONF_FRIDAY));
                regs = DAO.getInstance().getRegistrations(CONF_TRIP_ID, Cached.NO);
            }
            // Every re-seed rewrites the trip with an empty roster; the confirmed registrants go back on it.
            regs.stream().filter(reg -> reg.getStatus() == Registration.Status.CONFIRMED)
                    .map(Registration::getUserId)
                    .filter(id -> !conference.getPeople().contains(id))
                    .forEach(conference.getPeople()::add);
            DAO.getInstance().saveTrip(conference);
        } catch (final IOException ex) {
            throw new IllegalStateException("Fake conference seed: could not save its registrations", ex);
        }
    }

    /** The conference's starter page, after addFakeContent installed the templates its rows pin. */
    private static void seedConferencePage() {
        DAO.getInstance().getTrip(CONF_TRIP_ID, Cached.NO)
                .ifPresent(conference -> new org.paulsens.trip.action.TripPageCommands().ensurePage(conference));
    }

    private static Registration conferenceRegistration(final Person.Id who, final Registration.Status status,
            final String admission) {
        final Map<String, String> answers = new HashMap<>();
        answers.put(String.valueOf(CONF_ADMISSION_OPT), admission);
        return new Registration(CONF_TRIP_ID, who, LocalDateTime.now().minusDays(3), status, answers);
    }

    /**
     * Landing-page seeds: one trip per public-listing rule, so the data-driven home page renders every
     * branch locally (language sections, CFPW sidebar filter, countdown rules, 7-day removal, galleria).
     * They are CFPW's (every trip belongs to an organization: {@code TripDAO.saveTrip} refuses one with none), except
     * the External Demo, another provider's ({@link #EXTERNAL_ORG_ID}).
     */
    private static void addLandingPageSeeds(final List<Trip> trips, final List<Person.Id> allPeople,
            final List<Person.Id> tripStaff) {
        trips.add(Trip.builder()
                .id(PUB_EN_1_TRIP_ID)
                .orgId(CFPW_ORG_ID)
                .title("2026 Sep: Holy Angels Demo")     // prefixed title exercises getShortTitle
                .openToPublic(true)
                .provider("CFPW")
                .language(Language.English)
                .estimatedPrice("$3,000")
                .director("Fr. Demo Director")
                .flyerUrl("https://example.com/demo-flyer.pdf")     // a flyer link (the External Demo has the other)
                .startDate(LocalDateTime.now().plusDays(30))
                .endDate(LocalDateTime.now().plusDays(40))
                .people(new ArrayList<>(List.of(allPeople.get(2))))
                .regLimit(40)
                .regOptions(getDefaultOptions())
                .tripEvents(seedEvents(PUB_EN_1_TRIP_ID, 30))
                .build());
        trips.add(Trip.builder()
                .id(PUB_EN_2_TRIP_ID)
                .orgId(CFPW_ORG_ID)
                .title("2027 Jan: Winter Demo")
                .openToPublic(true)
                .provider("CFPW")
                .language(Language.English)
                .startDate(LocalDateTime.now().plusDays(120))     // beyond 60d and not next: no countdown
                .endDate(LocalDateTime.now().plusDays(130))
                .regLimit(40)
                .regOptions(getDefaultOptions())
                .tripEvents(seedEvents(PUB_EN_2_TRIP_ID, 120))
                .build());
        trips.add(Trip.builder()
                .id(PUB_ES_1_TRIP_ID)
                .orgId(CFPW_ORG_ID)
                .title("2026 dic: Bajo el Manto Demo")
                .openToPublic(true)
                .provider("CFPW")
                .language(Language.Spanish)
                .startDate(LocalDateTime.now().plusDays(100))     // countdown ONLY as next-of-its-language
                .endDate(LocalDateTime.now().plusDays(110))
                .regLimit(40)
                .regOptions(getDefaultOptions())
                .tripEvents(seedEvents(PUB_ES_1_TRIP_ID, 100))
                // The registration webtests submit against THIS trip (joinable: future start, no seeded
                // roster), so it needs facilitators for the confirmation popup's contact block.
                .facilitatorIds(tripStaff)
                .build());
        trips.add(Trip.builder()
                // Another provider's trip (EXTERNAL_ORG_ID): not CFPW's, so the CFPW sidebar leaves it out.
                .id(PUB_EXT_1_TRIP_ID)
                .orgId(EXTERNAL_ORG_ID)
                .title("2026 Oct: External Demo")
                .openToPublic(true)
                .provider("Queen of Peace Medjugorje Centre, Toronto, Canada")
                .language(Language.English)
                .nonHostedTripUrl("https://example.com/external-pilgrimage")
                // Staff and a flyer too: its listing card skips its page here, but the page shows both.
                .director("Fr. External Director")
                .flyerUrl("https://example.com/external-flyer.pdf")
                .nonHostedRegNumber(35)
                .startDate(LocalDateTime.now().plusDays(70))
                .endDate(LocalDateTime.now().plusDays(80))
                .regLimit(45)
                .tripEvents(seedEvents(PUB_EXT_1_TRIP_ID, 70))
                .build());
        trips.add(Trip.builder()
                .id(PUB_PAST_3D_TRIP_ID)
                .orgId(CFPW_ORG_ID)
                .title("2026 Aug: Just Ended Demo")     // within the 7-day window; the galleria album trip
                .openToPublic(true)
                .provider("CFPW")
                .language(Language.English)
                .startDate(LocalDateTime.now().minusDays(13))
                .endDate(LocalDateTime.now().minusDays(3))
                .people(allPeople)
                .regOptions(getDefaultOptions())
                .tripEvents(seedEvents(PUB_PAST_3D_TRIP_ID, -13))
                .build());
        trips.add(Trip.builder()
                .id(PUB_PAST_30D_TRIP_ID)
                .orgId(CFPW_ORG_ID)
                .title("2026 Jul: Long Gone Demo")     // past the 7-day window: must NOT be listed
                .openToPublic(true)
                .provider("CFPW")
                .language(Language.English)
                .startDate(LocalDateTime.now().minusDays(40))
                .endDate(LocalDateTime.now().minusDays(30))
                .tripEvents(seedEvents(PUB_PAST_30D_TRIP_ID, -40))
                .build());
        trips.add(Trip.builder()
                .id(PUB_HIDDEN_TRIP_ID)
                .orgId(CFPW_ORG_ID)
                .title("2026 Nov: Unlisted Demo")     // openToPublic=false: must NOT be listed
                .openToPublic(false)
                .provider("CFPW")
                .language(Language.English)
                .startDate(LocalDateTime.now().plusDays(90))
                .endDate(LocalDateTime.now().plusDays(97))
                .tripEvents(seedEvents(PUB_HIDDEN_TRIP_ID, 90))
                .build());
    }

    /** One minimal event per seed trip (a FakeData invariant: every fake trip has at least one). */
    private static List<TripEvent> seedEvents(final String tripId, final int startOffsetDays) {
        return List.of(newTripEvent(seedEventId(tripId), TripEvent.Type.LODGING, "Hotel", "Seeded lodging",
                LocalDateTime.now().plusDays(startOffsetDays), null, null, null));
    }

    /**
     * A canonical UUID derived from the trip's, so each public seed's event id is stable across re-seeds
     * without another hand-written constant. {@code tripId + "-e1"} was neither a UUID nor able to become
     * one once the trip ids did.
     */
    private static String seedEventId(final String tripId) {
        return UUID.nameUUIDFromBytes(("trip-event:" + tripId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** The parts a ground leg's bespoke editor stores, keyed as {@link TripEvent.Detail} spells them. */
    private static Map<String, String> groundDetails(final String from, final String to, final String carrier) {
        final Map<String, String> details = new LinkedHashMap<>();
        details.put(TripEvent.Detail.FROM.key(), from);
        details.put(TripEvent.Detail.TO.key(), to);
        details.put(TripEvent.Detail.CARRIER.key(), carrier);
        return details;
    }

    private static TripEvent newTripEvent(
            final String id,
            final TripEvent.Type type,
            final String title,
            final String notes,
            final LocalDateTime start,
            final LocalDateTime end,
            final List<Person.Id> participants,
            final Map<Person.Id, String> privNotes) {
        return new TripEvent(id, type, title, notes, start, end, participants, privNotes);
    }

    public static List<RegistrationOption> getDefaultOptions() {
        final List<RegistrationOption> result = new ArrayList<>();
        result.add(new RegistrationOption(1, "Room Preference:",
                "Private room ($15 more per night) or shared?", true));
        result.add(new RegistrationOption(2, "Roommate request?",
                "If you are sharing a room, do you have someone in mind?", true));
        result.add(new RegistrationOption(3, "Preferred Departure Airport?",
                "What airport would you like to leave from?", true));
        result.add(new RegistrationOption(4, "Trip Insurance?",
                "Price is will be paid directly to insurance company, typically $100+.", true));
        result.add(new RegistrationOption(6, "Portugal excursion?",
                "Those interested will visit Fatima before the main trip.", true));
        result.add(new RegistrationOption(5, "Check luggage?",
                "Will you need to check luggage?", true));
        result.add(new RegistrationOption(7, "Special Requests?",
                "Do you have any special requests for this trip?", true));
        result.add(new RegistrationOption(8, "Agree to Terms?",
                "Type your full name to agree.", true));
        return result;
    }

    static Map<String, AttributeValue> getTestUserCreds(final GetItemRequest giReq) {
        final AttributeValue email = giReq.key().get(CredentialsDAO.EMAIL);
        final AttributeValue lowEmail = email.toBuilder().s(email.s().toLowerCase(Locale.ROOT)).build();
        final AttributeValue priv;
        if (lowEmail.s().startsWith("admin")) {
            priv = AttributeValue.builder().s("admin").build();
        } else if (lowEmail.s().startsWith("user")) {
            priv = AttributeValue.builder().s("user").build();
        } else {
            // Not authorized
            return null;
        }
        final Map<String, AttributeValue> attrs = new HashMap<>();
        attrs.put(CredentialsDAO.EMAIL, lowEmail);
        // Resolve the persona as typed first, then as the address it maps to: the family managers hold real
        // addresses (see initFakePeople), and both "user2" and "user2@example.com" must reach that person.
        final AttributeValue userId = Optional.ofNullable(DAO.getInstance().getPersonByEmail(lowEmail.s(), Cached.NO))
                .or(() -> Optional.ofNullable(DAO.getInstance().getPersonByEmail(localEmail(lowEmail.s()), Cached.NO)))
                .map(Person::getId).map(id -> AttributeValue.builder().s(id.getValue()).build())
                .orElse(lowEmail);
        attrs.put(CredentialsDAO.USER_ID, userId);
        attrs.put(CredentialsDAO.PRIV, priv);
        attrs.put(CredentialsDAO.PW, priv);
        // Epoch SECONDS, matching CredentialsDAO.updateLastLogin() and Audit.formatEpochSeconds(). Storing millis
        // here made the local audit log report the previous login as the year 58524.
        attrs.put(CredentialsDAO.LAST_LOGIN,
                AttributeValue.builder().n("" + ((System.currentTimeMillis() - 86_400_000L) / 1000L)).build());
        return attrs;
    }
}
