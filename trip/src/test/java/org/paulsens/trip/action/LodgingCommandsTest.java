package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.paulsens.trip.action.LodgingFixtures.RecordingAudit;
import org.paulsens.trip.action.LodgingViews.AccommodationForm;
import org.paulsens.trip.action.LodgingViews.AssignOutcome;
import org.paulsens.trip.action.LodgingViews.BlockForm;
import org.paulsens.trip.action.LodgingViews.CancelPreview;
import org.paulsens.trip.action.LodgingViews.ConcessionForm;
import org.paulsens.trip.action.LodgingViews.ItineraryRow;
import org.paulsens.trip.action.LodgingViews.OfferForm;
import org.paulsens.trip.action.LodgingViews.PersonCard;
import org.paulsens.trip.action.LodgingViews.PlacementForm;
import org.paulsens.trip.action.LodgingViews.ReservationForm;
import org.paulsens.trip.action.LodgingViews.RoomBoard;
import org.paulsens.trip.action.LodgingViews.RoomCell;
import org.paulsens.trip.action.LodgingViews.RoomDetail;
import org.paulsens.trip.action.LodgingViews.RoomForm;
import org.paulsens.trip.action.LodgingViews.RoomRow;
import org.paulsens.trip.action.LodgingViews.RoomTypeForm;
import org.paulsens.trip.action.LodgingViews.RoomingRow;
import org.paulsens.trip.action.LodgingViews.SplitForm;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Accommodation;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.ReservationOffer;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.pay.LodgingBiller;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.LodgingFixtures.savedGuest;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The lodging bean end to end against the in-memory store: the authorization matrix, hotel editing, offers
 * (and the LODGING event they create), reservations with their automatic bills, the assignment board, the
 * rooming list, the legacy room label, and the itinerary override.
 */
public class LodgingCommandsTest {
    private static final LocalDateTime CHECK_IN = LocalDateTime.of(2027, 9, 21, 15, 0);
    private static final LocalDateTime CHECK_OUT = LocalDateTime.of(2027, 9, 24, 10, 0);

    private final LodgingCommands admin = new LodgingCommands(TestCallers::siteAdmin);
    private String orgId;
    private Trip trip;
    private Person ada;
    private Person bob;
    private Person cy;

    @BeforeClass
    public void seed() throws IOException {
        FakeData.initFakeData();
        FakeData.addFakeData();
        final OrgCommands orgs = new OrgCommands(TestCallers::siteAdmin);
        final Organization org = orgs.createOrganization("Lodging " + RandomData.genAlpha(8), "LDG", null);
        assertNotNull(org);
        orgId = org.getId().getValue();
        ada = savedGuest("Ada");
        bob = savedGuest("Bob");
        cy = savedGuest("Cy");
        // A canonical UUID: trip-scoped privilege rows refuse any other shape of scope id.
        trip = Trip.builder().id(java.util.UUID.randomUUID().toString()).title("Lodging trip")
                .startDate(CHECK_IN).endDate(CHECK_OUT.plusDays(2))
                .people(new ArrayList<>(List.of(ada.getId(), bob.getId(), cy.getId()))).build();
        trip.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(trip)));
    }

    // ------------------------------------------------------------------ gates

    @Test
    public void gatesFollowTheThreePrivilegesAndTheRoster() throws IOException {
        final LodgingCommands nobody = new LodgingCommands(
                () -> new Caller(null, false, org.paulsens.trip.audit.AuditActor.system(), new PrivilegeCommands()));
        assertFalse(nobody.canCreateAccommodation());
        assertFalse(nobody.canManageTripLodging(trip.getId()));
        assertFalse(nobody.canEditAccommodation("x"));
        assertFalse(nobody.canOpenLodgingAdmin());
        assertTrue(nobody.managedAccommodations().isEmpty());
        assertFalse(admin.canManageTripLodging(null));
        assertFalse(admin.canEditAccommodation(""));
        assertTrue(admin.isGlobalLodgingAdmin());
        assertTrue(admin.canOpenLodgingAdmin());

        final Person orgAdmin = savedGuest("Org");
        final OrgCommands orgs = new OrgCommands(TestCallers::siteAdmin);
        assertTrue(orgs.addMember(orgId, orgAdmin.getId()));
        assertTrue(orgs.grantOrgPrivilege(orgId, orgAdmin.getId(), PrivilegeCommands.LODGING_ADMIN));
        final LodgingCommands scoped = new LodgingCommands(() -> TestCallers.person(orgAdmin.getId()));
        assertTrue(scoped.canCreateAccommodation(), "A lodging admin of ANY org may create hotels");
        assertTrue(scoped.canManageTripLodging(trip.getId()), "...and manage lodging on that org's trips");
        assertFalse(scoped.isGlobalLodgingAdmin());
        final Trip elsewhere = Trip.builder().title("Elsewhere").build();
        elsewhere.setOrgId(Organization.Id.newInstance().getValue());
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(elsewhere)));
        assertFalse(scoped.canManageTripLodging(elsewhere.getId()), "...but not another org's trip");

        final Person manager = savedGuest("Mgr");
        final PrivilegeCommands priv = new PrivilegeCommands();
        assertTrue(priv.savePrivilege(priv.getOrCreate(PrivilegeCommands.TRIP_MGR, trip.getId(), "mgr")
                .withNewPerson(manager.getId())));
        final LodgingCommands tripMgr = new LodgingCommands(() -> TestCallers.person(manager.getId()));
        assertTrue(tripMgr.canManageTripLodging(trip.getId()), "A trip manager manages its lodging");
        assertFalse(tripMgr.canCreateAccommodation(), "...but creates no hotels");
        assertFalse(tripMgr.canOpenLodgingAdmin());
    }

    // ------------------------------------------------------------------ accommodations

    @Test
    public void createFindDuplicatesContactGrantsAndEditRights() throws IOException {
        final AccommodationForm form = accommodationForm("Pansion " + RandomData.genAlpha(6));
        form.setContactEmail("ivan." + RandomData.genAlpha(6).toLowerCase() + "@example.com");
        form.setContactFirst("Ivan");
        form.setContactLast("Dragićević");
        final String accId = admin.saveAccommodation(form, orgId);
        assertFalse(accId.isEmpty(), "Created");
        final Accommodation acc = admin.findAccommodation(accId);
        assertEquals(acc.getName(), form.getName());
        assertEquals(acc.getAddress().getCountry(), "Bosnia and Herzegovina");
        assertEquals(acc.getEmail(), form.getEmail().toLowerCase());
        assertTrue(acc.usedBy(Organization.Id.from(orgId)), "The creating org uses it");
        assertNotNull(acc.getContactId());
        final Person contact = DAO.getInstance().getPerson(acc.getContactId(), Cached.NO).orElseThrow();
        assertEquals(contact.getFirst(), "Ivan");
        assertEquals(contact.getEmail(), form.getContactEmail());
        assertTrue(new OrgCommands(TestCallers::siteAdmin).isMember(orgId, contact.getId()),
                "The contact joined the creating org");
        final LodgingCommands asContact = new LodgingCommands(() -> TestCallers.person(contact.getId()));
        assertTrue(asContact.canEditAccommodation(accId), "The contact got accommodationAdmin for the hotel");
        assertTrue(asContact.canOpenLodgingAdmin());
        assertEquals(asContact.managedAccommodationRows().size(), 1);
        assertTrue(asContact.managedAccommodationRows().get(0).isEditable());
        assertFalse(asContact.canCreateAccommodation(), "...and nothing more");
        assertTrue(admin.managers(accId).stream().anyMatch(p -> p.getId().equals(contact.getId())));

        final ContactHitCheck check = new ContactHitCheck(admin.findContact(contact.getEmail()));
        assertTrue(check.hit.isFound());
        assertEquals(check.hit.getPersonId(), contact.getId().getValue());
        assertFalse(admin.findContact("nobody@nowhere.example").isFound());
        assertFalse(admin.findContact("garbage").isFound());

        final AccommodationForm again = accommodationForm("Different name");
        again.setEmail(form.getEmail());
        assertEquals(admin.findDuplicates(again).get(0).getId(), accId, "Same email: a likely duplicate");
        assertEquals(admin.saveAccommodation(again, orgId), "", "...so the create is held");
        again.setForce(true);
        assertFalse(admin.saveAccommodation(again, orgId).isEmpty(), "...until the admin says create anyway");
        assertTrue(admin.findDuplicates(null).isEmpty());

        final LodgingCommands stranger = new LodgingCommands(() -> TestCallers.person(ada.getId()));
        final AccommodationForm edit = admin.accommodationFormFor(accId);
        edit.setDescription("Edited");
        assertEquals(stranger.saveAccommodation(edit, orgId), "", "No accommodationAdmin, no edit");
        assertFalse(admin.saveAccommodation(edit, orgId).isEmpty());
        assertEquals(admin.findAccommodation(accId).getDescription(), "Edited");
        assertEquals(admin.saveAccommodation(new AccommodationForm(), orgId), "", "A name is required");
        final AccommodationForm badMail = accommodationForm("Bad mail");
        badMail.setEmail("not-an-email");
        assertEquals(admin.saveAccommodation(badMail, orgId), "");
        assertEquals(admin.getAccommodation("no-such").getName(), null, "Never-null bean convention");
        assertNull(admin.findAccommodation(" "));

        assertTrue(admin.addManager(accId, bob.getId()));
        assertTrue(new LodgingCommands(() -> TestCallers.person(bob.getId())).canEditAccommodation(accId));
        assertTrue(admin.removeManager(accId, bob.getId()));
        assertFalse(new LodgingCommands(() -> TestCallers.person(bob.getId())).canEditAccommodation(accId));
        assertFalse(stranger.addManager(accId, cy.getId()));
        assertFalse(admin.addManager("nope", cy.getId()));

        assertTrue(admin.retireAccommodation(accId, true));
        assertTrue(admin.findAccommodation(accId).isRetired());
        assertTrue(admin.getAccommodations().stream().noneMatch(a -> a.getId().getValue().equals(accId)));
        assertTrue(admin.retireAccommodation(accId, false));
        assertFalse(stranger.retireAccommodation(accId, true));
        assertFalse(admin.retireAccommodation("nope", true));
    }

    /** Small holder so the assertion lines above stay readable. */
    private record ContactHitCheck(LodgingViews.ContactHit hit) {
    }

    @Test
    public void contactCreationRefusesBadInputAndTheUnprivileged() {
        final LodgingCommands stranger = new LodgingCommands(() -> TestCallers.person(ada.getId()));
        assertNull(stranger.findOrCreateContact("x@example.com", "X Y", orgId));
        assertNull(admin.findOrCreateContact("garbage", "X Y", orgId));
        assertNull(admin.findOrCreateContact("new." + RandomData.genAlpha(5) + "@example.com", " ", orgId),
                "A new person needs a name");
        assertEquals(LodgingCommands.firstOf("Ivan"), "Ivan");
        assertEquals(LodgingCommands.lastOf("Ivan"), "");
        assertEquals(LodgingCommands.firstOf("Ivan Van Dyke"), "Ivan Van");
        assertEquals(LodgingCommands.lastOf("Ivan Van Dyke"), "Dyke");
        final Person.Id found = admin.findOrCreateContact(ada.getEmail(), null, orgId);
        assertEquals(found, ada.getId(), "An existing person is found, never modified");
        assertNull(admin.findOrCreateContact("no.org." + RandomData.genAlpha(5) + "@example.com", "No Org", ""),
                "The site-admin caller is no real person, so with no context there is no org to join");
        assertEquals(DAO.getInstance().getPerson(ada.getId(), Cached.NO).orElseThrow().getFirst(), "Ada");
    }

    @Test
    public void roomTypesRoomsBulkAddFloorsAndRegions() throws IOException {
        final String accId = admin.saveAccommodation(accommodationForm("Rooms " + RandomData.genAlpha(6)), orgId);
        final LodgingCommands stranger = new LodgingCommands(() -> TestCallers.person(ada.getId()));

        final RoomTypeForm dbl = new RoomTypeForm();
        dbl.setName(" Double ");
        dbl.setMinPeople(1);
        dbl.setMaxPeople(2);
        assertFalse(stranger.saveRoomType(accId, dbl));
        assertTrue(admin.saveRoomType(accId, dbl));
        assertFalse(admin.saveRoomType(accId, new RoomTypeForm()), "A name is required");
        final RoomTypeForm inverted = new RoomTypeForm();
        inverted.setName("Bad");
        inverted.setMinPeople(3);
        inverted.setMaxPeople(2);
        assertFalse(admin.saveRoomType(accId, inverted));
        final String typeId = admin.roomTypeRows(accId).get(0).getId();
        assertEquals(admin.roomTypeRows(accId).get(0).getName(), "Double");
        assertEquals(admin.roomTypeFormFor(accId, typeId).getMaxPeople(), 2);
        assertEquals(admin.roomTypeChoices(accId).get(typeId), "Double (1-2)");

        final RoomForm r114 = new RoomForm();
        r114.setRoomNumber(" 114 ");
        r114.setFloor("1");
        r114.setRoomTypeId(typeId);
        r114.setNotes("Mountain view");
        assertTrue(admin.saveRoom(accId, r114));
        assertFalse(admin.saveRoom(accId, r114), "Duplicate number (a NEW room with the same number)");
        assertFalse(admin.saveRoom(accId, new RoomForm()), "A number is required");
        final RoomForm noType = new RoomForm();
        noType.setRoomNumber("9");
        assertFalse(admin.saveRoom(accId, noType), "A type is required");
        assertEquals(admin.bulkAddRooms(accId, "", 101, 103, "1", typeId), 3);
        assertEquals(admin.bulkAddRooms(accId, "", 103, 104, "1", typeId), 1, "103 already existed");
        assertEquals(admin.bulkAddRooms(accId, "", 104, 104, "1", typeId), 0);
        assertEquals(admin.bulkAddRooms(accId, "", 5, 1, "1", typeId), 0, "Inverted range");
        assertEquals(admin.bulkAddRooms(accId, "", 1, 1, "1", "no-type"), 0);
        assertEquals(stranger.bulkAddRooms(accId, "", 1, 1, "1", typeId), 0);
        assertEquals(admin.bulkAddRooms(accId, "B", 1, 2, "2", typeId), 2);
        final List<RoomRow> rows = admin.roomRows(accId);
        assertEquals(rows.stream().map(RoomRow::getRoomNumber).toList(),
                List.of("101", "102", "103", "104", "114", "B1", "B2"), "Floor, then natural number order");
        assertEquals(rows.get(4).getTypeName(), "Double");
        assertEquals(admin.floorsOf(accId), List.of("1", "2"));
        assertEquals(admin.roomsOnFloor(accId, "2").size(), 2);
        assertEquals(LodgingCommands.naturalCompare("9", "114") < 0, true);
        assertEquals(LodgingCommands.naturalCompare(null, "1") > 0, true);
        assertEquals(LodgingCommands.naturalCompare("1", " ") < 0, true);
        assertEquals(LodgingCommands.naturalCompare(null, null), 0);
        assertEquals(LodgingCommands.naturalCompare("1A", "1B") < 0, true);

        final String roomId = rows.get(4).getId();
        final RoomForm edit = admin.roomFormFor(accId, roomId);
        assertEquals(edit.getNotes(), "Mountain view");
        edit.setAdminNotes("Creaky");
        assertTrue(admin.saveRoom(accId, edit));
        assertEquals(admin.roomFormFor(accId, roomId).getAdminNotes(), "Creaky");
        assertNull(admin.roomFormFor(accId, "nope").getId());

        assertFalse(admin.deleteRoomType(accId, typeId), "Rooms still use it");
        assertFalse(admin.deleteRoomType(accId, "nope"));
        assertFalse(stranger.deleteRoom(accId, roomId));
        assertTrue(admin.deleteRoom(accId, admin.roomRows(accId).get(6).getId()));
        assertFalse(admin.deleteRoom(accId, "nope"));

        // Regions: two mapped, one deleted by omission, an invalid box refused, a room off the floor refused.
        final String r101 = rows.get(0).getId();
        final String r102 = rows.get(1).getId();
        final String json = "[{\"roomId\":\"" + r101 + "\",\"kind\":\"rect\",\"x\":10,\"y\":10,\"w\":5,\"h\":5},"
                + "{\"roomId\":\"" + r102 + "\",\"x\":20.123,\"y\":10,\"w\":5,\"h\":5},{\"roomId\":\"\"}]";
        assertFalse(stranger.saveFloorRegions(accId, "1", json));
        assertTrue(admin.saveFloorRegions(accId, "1", json));
        assertEquals(admin.mappedRoomsOnFloor(accId, "1").size(), 2);
        assertEquals(admin.mappedRoomsOnFloor(accId, "1").get(1).getX(), 20.12, "Two decimals");
        final String only101 = "[{\"roomId\":\"" + r101 + "\",\"x\":1,\"y\":1,\"w\":2,\"h\":2}]";
        assertTrue(admin.saveFloorRegions(accId, "1", only101));
        assertEquals(admin.mappedRoomsOnFloor(accId, "1").size(), 1, "102's box was deleted by omission");
        final String outside = "[{\"roomId\":\"" + r101 + "\",\"x\":99,\"y\":1,\"w\":5,\"h\":2}]";
        assertFalse(admin.saveFloorRegions(accId, "1", outside), "Outside the image");
        assertFalse(admin.saveFloorRegions(accId, "2", only101), "101 is not on floor 2");
        assertFalse(admin.saveFloorRegions(accId, "1", "not json"));
        assertFalse(admin.saveFloorRegions(accId, "1", "[{\"roomId\":\"" + r101 + "\",\"x\":\"a\"}]"));
        assertFalse(admin.saveFloorRegions(accId, "1", "[{\"roomId\":\"" + r101 + "\",\"x\":1,\"y\":1,\"w\":2,\"h\":2},"
                + "{\"roomId\":\"" + r101 + "\",\"x\":5,\"y\":5,\"w\":2,\"h\":2}]"), "Mapped twice");
        assertTrue(admin.saveFloorRegions(accId, "1", ""), "Nothing mapped is a valid floor");
        assertTrue(admin.mappedRoomsOnFloor(accId, "1").isEmpty());
        assertEquals(admin.floorMapMediaId(accId, "1"), "");
        assertTrue(admin.setFloorMap(accId, "1", "media-1"));
        assertTrue(admin.setFloorMap(accId, "1", "media-2"), "Replacing keeps one entry per floor");
        assertEquals(admin.floorMapMediaId(accId, "1"), "media-2");
        assertFalse(admin.setFloorMap(accId, " ", "media-2"));
        assertTrue(admin.setFloorMap(accId, "9", "media-9"), "A plan may land on a floor with no rooms yet");
        assertTrue(admin.floorsOf(accId).contains("9"), "...but it then shows up as a floor of its own");

        // The repair for a plan that ended up on a floor its rooms are not on: move it, keeping the image.
        assertFalse(admin.moveTargets(accId, "9").contains("9"), "Not to the floor it is already on");
        assertFalse(admin.moveTargets(accId, "9").contains("1"), "Floor 1 has a plan of its own");
        assertFalse(admin.moveFloorMap(accId, "9", "1"), "That would silently replace floor 1's plan");
        assertTrue(admin.saveFloorRegions(accId, "1", "[{\"roomId\":\"" + r101 + "\",\"x\":1,\"y\":1,"
                + "\"w\":2,\"h\":2}]"));
        assertTrue(admin.removeFloorMap(accId, "1"));
        assertTrue(admin.moveTargets(accId, "9").contains("1"), "Now floor 1 is free to receive it");
        assertFalse(admin.moveFloorMap(accId, "9", "9"), "Already there");
        assertFalse(admin.moveFloorMap(accId, "8", "1"), "Floor 8 has no plan to move");
        assertFalse(admin.moveFloorMap(accId, "9", " "));
        assertTrue(admin.moveFloorMap(accId, "9", "1"));
        assertEquals(admin.floorMapMediaId(accId, "1"), "media-9", "The image moved with the floor");
        assertFalse(admin.floorsOf(accId).contains("9"), "...and the floor that only the plan named is gone");
        assertTrue(admin.mappedRoomsOnFloor(accId, "1").isEmpty(), "Boxes were drawn on the OTHER plan");

        assertFalse(admin.removeFloorMap(accId, "8"), "Floor 8 never had a plan");
        assertFalse(admin.removeFloorMap(accId, " "));
        assertTrue(admin.removeFloorMap(accId, "1"));
        assertEquals(admin.floorMapMediaId(accId, "1"), "");
        assertEquals(admin.mediaUrl("no-such-media"), "");
        assertTrue(admin.countrySuggestions("bosn").contains("Bosnia and Herzegovina"));
        assertEquals(admin.countrySuggestions(null).size(), Countries.ALL.size());

        assertTrue(admin.addPhoto(accId, null, "m-1"));
        assertTrue(admin.addPhoto(accId, typeId, "m-2"));
        assertFalse(admin.addPhoto(accId, "no-type", "m-3"));
        assertFalse(admin.addPhoto(accId, null, " "));
        assertTrue(admin.galleryOf(accId).isEmpty(), "The ids do not resolve in the media table, so nothing shows");
        assertFalse(admin.removePhoto(accId, typeId, "m-2"), "A dangling id was pruned by the save itself");
        assertTrue(admin.findAccommodation(accId).getPhotoIds().isEmpty());
        assertFalse(admin.movePhoto(accId, null, "m-1", -1));
    }

    // ------------------------------------------------------------------ offers

    /** A hotel with one Double type and rooms 101/102, plus (optionally) a PER_ROOM offer on the trip. */
    private record Stay(String accId, String typeId, String r101, String r102, ReservationOffer offer,
            String eventId) {
    }

    /** Saves a registration, turning the DAO's checked IOException into a test failure. */
    private boolean saveRegistration(final Registration reg) {
        try {
            return DAO.getInstance().saveRegistration(reg);
        } catch (final IOException e) {
            throw new IllegalStateException("Could not seed a registration", e);
        }
    }

    private Stay stay(final boolean withOffer) {
        return stay(withOffer, trip);
    }

    private Stay stay(final boolean withOffer, final Trip onTrip) {
        final String accId = admin.saveAccommodation(accommodationForm("Stay " + RandomData.genAlpha(6)), orgId);
        LodgingFixtures.roomType(admin, accId, "Double", 1, 2);
        final String typeId = admin.roomTypeRows(accId).get(0).getId();
        assertEquals(admin.bulkAddRooms(accId, "", 101, 102, "1", typeId), 2);
        final String r101 = admin.roomRows(accId).get(0).getId();
        final String r102 = admin.roomRows(accId).get(1).getId();
        if (!withOffer) {
            return new Stay(accId, typeId, r101, r102, null, null);
        }
        final OfferForm offerForm = LodgingFixtures.offerForm(admin, accId, "Double room " + RandomData.genAlpha(4),
                CHECK_IN, CHECK_OUT);
        offerForm.setNightlyPrice(120.0);
        offerForm.setCancelFeeKind("PERCENT");
        offerForm.setCancelFeeAmount(10.0);
        offerForm.setPolicyHtml("<p>No refunds after Sep 1</p>");
        final ReservationOffer offer = LodgingFixtures.saveOffer(admin, onTrip.getId(), offerForm);
        return new Stay(accId, typeId, r101, r102, offer, offer.getTripEventId());
    }

    @Test
    public void offersCreateTheirLodgingEventAndValidate() {
        final Stay stay = stay(false);
        final OfferForm blank = admin.offerFormFor(trip.getId(), null);
        assertEquals(blank.getDefaultStart(), trip.getStartDate(), "Defaults from the trip");
        final OfferForm offerForm = new OfferForm();
        offerForm.setName("Double room");
        offerForm.setAccommodationId(stay.accId());
        offerForm.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        offerForm.setTripEventId(OfferForm.NEW_EVENT);
        offerForm.setNightlyPrice(120.0);
        offerForm.setDefaultStart(CHECK_IN);
        offerForm.setDefaultEnd(CHECK_OUT);
        offerForm.setCancelFeeKind("PERCENT");
        offerForm.setCancelFeeAmount(10.0);
        assertFalse(new LodgingCommands(() -> TestCallers.person(ada.getId())).saveOffer(trip.getId(), offerForm));
        assertTrue(admin.saveOffer(trip.getId(), offerForm));
        final ReservationOffer offer = admin.getOffers(trip.getId()).stream()
                .filter(o -> stay.accId().equals(o.getAccommodationId().getValue())).findFirst().orElseThrow();
        assertEquals(offer.getCancelFeeBps(), Integer.valueOf(1000));
        // A cancellation percent rounds HALF_UP like the budget's and a concession's: 12.345% is 1235, where
        // Math.round on the double said 1234.
        final OfferForm odd = admin.offerFormFor(trip.getId(), offer.getId().getValue());
        odd.setCancelFeeAmount(12.345);
        assertTrue(admin.saveOffer(trip.getId(), odd), odd.getProblem());
        assertEquals(admin.findOffer(trip.getId(), offer.getId().getValue()).getCancelFeeBps(),
                Integer.valueOf(1235));
        odd.setCancelFeeAmount(10.0);
        assertTrue(admin.saveOffer(trip.getId(), odd), odd.getProblem());
        assertEquals(offer.getNightlyPriceCents(), 12000L);
        final Trip fresh = DAO.getInstance().getTrip(trip.getId(), Cached.NO).orElseThrow();
        final TripEvent event = fresh.getTripEvent(offer.getTripEventId());
        assertNotNull(event, "The offer created a LODGING event on the trip");
        assertEquals(event.getType(), TripEvent.Type.LODGING);
        assertEquals(event.getTitle(), admin.findAccommodation(stay.accId()).getName());
        assertEquals(admin.lodgingEventChoices(trip.getId()).get(event.getId()), event.getTitle());
        assertTrue(admin.offerRows(trip.getId()).stream()
                .anyMatch(row -> row.getPricing().equals("$120.00/night per room")));
        assertFalse(admin.defaultOfferId(trip.getId()).isEmpty());
        assertEquals(admin.roomChoices(stay.accId()).get(stay.r101()), "101 (Double, floor 1)");

        final OfferForm edit = admin.offerFormFor(trip.getId(), offer.getId().getValue());
        assertEquals(edit.getCancelFeeKind(), "PERCENT");
        assertEquals(edit.getCancelFeeAmount(), 10.0);
        edit.setTripEventId(event.getId());
        edit.setPerNightPricing(true);
        edit.getPerNight().put("2027-09-22", "$150.00");
        assertEquals(admin.perNightDates(edit), List.of("2027-09-21", "2027-09-22", "2027-09-23"));
        assertTrue(admin.saveOffer(trip.getId(), edit));
        assertEquals(admin.findOffer(trip.getId(), offer.getId().getValue()).nightlyPriceCents(
                java.time.LocalDate.of(2027, 9, 22)), 15000L);
        assertTrue(admin.offerRows(trip.getId()).stream()
                .anyMatch(row -> row.getPricing().equals("varies by night per room")));
        edit.setPerNightPricing(false);
        edit.setCancelFeeKind("FLAT");
        edit.setCancelFeeAmount(15.0);
        assertTrue(admin.saveOffer(trip.getId(), edit));
        final ReservationOffer flat = admin.findOffer(trip.getId(), offer.getId().getValue());
        assertEquals(flat.getNightlyPriceOverrides().size(), 0);
        assertEquals(flat.getCancelFeeFixedCents(), Long.valueOf(1500L));
        assertEquals(LodgingCommands.feeRule(flat), "$15.00");
        assertEquals(admin.offerFormFor(trip.getId(), offer.getId().getValue()).getCancelFeeAmount(), 15.0);

        final OfferForm bad = admin.offerFormFor(trip.getId(), offer.getId().getValue());
        bad.setDefaultEnd(bad.getDefaultStart());
        assertFalse(admin.saveOffer(trip.getId(), bad), "Check-out before check-in");
        bad.setDefaultEnd(CHECK_OUT);
        bad.setNightlyPrice(-1.0);
        assertFalse(admin.saveOffer(trip.getId(), bad));
        bad.setNightlyPrice(1.0);
        bad.setTripEventId("no-such-event");
        assertFalse(admin.saveOffer(trip.getId(), bad));
        bad.setTripEventId(event.getId());
        bad.setAccommodationId("nope");
        assertFalse(admin.saveOffer(trip.getId(), bad));
        assertFalse(admin.saveOffer(trip.getId(), new OfferForm()), "A name is required");
        assertFalse(admin.saveOffer("no-such-trip", offerForm));
        assertFalse(admin.deleteOffer(trip.getId(), "nope"));
        assertTrue(admin.deleteOffer(trip.getId(), offer.getId().getValue()), "No reservations: it may go");

        final OfferForm single = admin.offerFormFor(trip.getId(), null);
        single.setName("Single room");
        single.setAccommodationId(stay.accId());
        single.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        single.setTripEventId(event.getId());
        single.setPricingModel("PER_PERSON");
        single.setNightlyPrice(55.0);
        single.setSingleSupplement(20.0);
        single.setDefaultStart(CHECK_IN);
        single.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(trip.getId(), single));
        final ReservationOffer perPerson = admin.getOffers(trip.getId()).stream()
                .filter(o -> o.getName().equals("Single room")).findFirst().orElseThrow();
        assertEquals(OfferSchedules.pricingLabel(perPerson), "$55.00/night per person, +$20.00 single");
        assertEquals(LodgingCommands.feeRule(perPerson), "no cancellation fee");
        assertTrue(admin.deleteOffer(trip.getId(), perPerson.getId().getValue()));
        assertTrue(admin.autoRecompute(orgId), "The setting defaults on");
    }

    // ------------------------------------------------------------------ reservations and the board

    @Test
    public void reservationsJoinTheEventBillAndTheBoardAssignsWithACapacityWarning() throws IOException {
        final Person one = savedGuest("Amara");
        final Person two = savedGuest("Bruno");
        final Person three = savedGuest("Cleo");
        final Trip own = ownTrip("Reservations trip", one, two, three);
        final Stay stay = stay(true, own);
        final String offerId = stay.offer().getId().getValue();
        final ReservationForm create = admin.reservationFormFor(own.getId(), null);
        create.setOfferId(offerId);
        assertEquals(create.getStart(), CHECK_IN, "Dates default from the offer");
        create.setPersonIds(new ArrayList<>(List.of(one.getId().getValue(), two.getId().getValue())));
        assertEquals(admin.createReservations(own.getId(), create), 2);
        final Trip joined = DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow();
        assertTrue(joined.getTripEvent(stay.eventId()).getParticipants()
                .containsAll(List.of(one.getId(), two.getId())), "Occupants joined the offer's event");
        final Reservation oneRes = reservationOf(own, one, offerId);
        final Reservation twoRes = reservationOf(own, two, offerId);
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        assertEquals(biller.billedByPerson(oneRes), Map.of(one.getId(), 3 * 12000L), "Alone: the whole room");
        final Transaction bill = DAO.getInstance().getTransaction(one.getId(),
                LodgingBiller.billTxId(oneRes.getId(), one.getId()), Cached.NO).orElseThrow();
        assertEquals(bill.getAmount(), -360.0f, "Bills are negative");

        final ReservationForm outsider = admin.reservationFormFor(own.getId(), null);
        outsider.setOfferId(offerId);
        outsider.setPersonIds(List.of(Person.Id.newInstance().getValue()));
        assertEquals(admin.createReservations(own.getId(), outsider), 0, "Not on the roster");
        final ReservationForm tooShort = admin.reservationFormFor(own.getId(), null);
        tooShort.setOfferId(offerId);
        tooShort.setPersonIds(List.of(three.getId().getValue()));
        tooShort.setEnd(tooShort.getStart().plusHours(2));
        assertEquals(admin.createReservations(own.getId(), tooShort), 0, "Under the minimum stay");
        assertEquals(admin.createReservations(own.getId(), new ReservationForm()), 0);
        assertEquals(new LodgingCommands(() -> TestCallers.person(one.getId()))
                .createReservations(own.getId(), create), 0);

        AssignOutcome outcome = admin.assignRoom(own.getId(), oneRes.getId().getValue(), stay.r101(), false,
                null, null);
        assertTrue(outcome.isAssigned(), outcome.getMessage());
        outcome = admin.assignRoom(own.getId(), twoRes.getId().getValue(), stay.r101(), false, null, null);
        assertTrue(outcome.isAssigned());
        assertEquals(biller.billedByPerson(admin.findReservation(own.getId(), oneRes.getId().getValue())),
                Map.of(one.getId(), 3 * 6000L), "Two in the room: Ada's bill halved by the recompute");
        // Cy holds no reservation: placing him asks which lodging option pays, and for the stay.
        final PlacementForm place = admin.placementFormFor(own.getId(), stay.accId(), three.getId().getValue(),
                stay.r101());
        assertEquals(place.getOfferId(), offerId, "one option at this hotel: preselected");
        assertEquals(place.getPersonName(), "Cleo " + three.getLast());
        assertTrue(place.getRoomLabel().contains("101"));
        assertEquals(place.getRange(), List.of(CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate()),
                "the stay defaults to the option's");
        outcome = admin.place(own.getId(), place);
        assertFalse(outcome.isAssigned());
        assertTrue(outcome.isOverCapacity(), "101 sleeps 2");
        assertTrue(outcome.getMessage().contains("sleeps 2"), outcome.getMessage());
        assertEquals(place.getProblem(), outcome.getMessage(), "the dialog shows why, in place");
        assertTrue(place.isCanForce(), "...and may offer Place anyway: capacity is a warning");
        assertTrue(admin.activeReservationsFor(own.getId(), three.getId()).stream()
                .noneMatch(res -> res.getOfferId().getValue().equals(offerId)), "Nothing minted on a refusal");
        place.setForce(true);
        outcome = admin.place(own.getId(), place);
        assertTrue(outcome.isAssigned());
        assertTrue(outcome.isOverCapacity());
        final Reservation threeRes = reservationOf(own, three, offerId);
        assertEquals(threeRes.getRoomId(), stay.r101());
        RoomBoard board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        final RoomCell cell101 = board.getRooms().get(0);
        assertEquals(cell101.getCount(), 3);
        assertEquals(cell101.getState(), "rs-over");
        assertEquals(cell101.getOccupants().size(), 3);
        assertEquals(board.getRooms().get(1).getState(), "rs-empty");
        assertTrue(board.getUnassigned().isEmpty());
        assertTrue(board.getNoReservation().isEmpty());
        assertEquals(LodgingCommands.stateOf(1, 2), "rs-partial");
        assertEquals(LodgingCommands.stateOf(2, 2), "rs-full");
        assertEquals(LodgingCommands.stateOf(1, 0), "rs-partial");
        assertEquals(LodgingCommands.ageAt(java.time.LocalDate.of(2000, 1, 1), CHECK_IN), "27");
        assertEquals(LodgingCommands.ageAt(null, CHECK_IN), "");
        assertTrue(admin.roomBoard(own.getId(), "nope", null, null).getRooms().isEmpty(), "unknown hotel");
        assertTrue(new LodgingCommands(() -> TestCallers.person(one.getId()))
                .roomBoard(own.getId(), stay.accId(), null, null).getRooms().isEmpty());

        assertTrue(admin.unassignRoom(own.getId(), threeRes.getId().getValue()));
        board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        assertEquals(board.getRooms().get(0).getState(), "rs-full");
        assertEquals(board.getUnassigned().size(), 1, "Cy waits for a room again");
        assertEquals(board.getUnassigned().get(0).getName(), "Cleo " + three.getLast());
        assertEquals(board.getUnassigned().get(0).getAge(), "37");
        assertFalse(admin.unassignRoom(own.getId(), "nope"));
        assertFalse(admin.assignRoom(own.getId(), threeRes.getId().getValue(), "no-room", false, null, null)
                .isAssigned());
        assertFalse(admin.assignRoom(own.getId(), "nope", stay.r102(), false, null, null).isAssigned(),
                "No such reservation");
        assertFalse(new LodgingCommands(() -> TestCallers.person(one.getId()))
                .assignRoom(own.getId(), threeRes.getId().getValue(), stay.r102(), false, null, null).isAssigned(),
                "Not a manager");
        final PlacementForm nobody = admin.placementFormFor(own.getId(), stay.accId(), "", stay.r102());
        assertFalse(admin.place(own.getId(), nobody).isAssigned(), "Nobody named");
        final PlacementForm noOption = admin.placementFormFor(own.getId(), stay.accId(), three.getId().getValue(),
                stay.r102());
        noOption.setOfferId("");
        assertFalse(admin.place(own.getId(), noOption).isAssigned(), "No option chosen");
        assertEquals(noOption.getProblem(), "Choose a lodging option.");
        assertFalse(new LodgingCommands(() -> TestCallers.person(one.getId()))
                .place(own.getId(), admin.placementFormFor(own.getId(), stay.accId(), three.getId().getValue(),
                        stay.r102())).isAssigned(), "Not a manager");
    }

    /** A put that fails tells the page a fixed sentence: never the store's own words, never a row id. */
    @Test
    public void aFailedPutSaysItsOwnSentenceAndNothingOfTheStores() throws IOException {
        final Person guest = savedGuest("Gus");
        final Trip own = ownTrip("Failed puts trip", guest);
        final Stay stay = stay(true, own);
        final String offerId = stay.offer().getId().getValue();
        final ReservationForm create = admin.reservationFormFor(own.getId(), null);
        create.setOfferId(offerId);
        create.setPersonIds(new ArrayList<>(List.of(guest.getId().getValue())));
        assertEquals(admin.createReservations(own.getId(), create), 1);
        final String resId = reservationOf(own, guest, offerId).getId().getValue();

        final Accommodation acc = admin.findAccommodation(stay.accId());
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveAccommodation(Mockito.any()),
                () -> admin.store(acc)), "The accommodation could not be saved.");
        final List<String> tooLarge = StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(new IllegalArgumentException("Accommodation " + stay.accId() + " is too "
                        + "large to store (400000 bytes; max 350000).")).when(dao).saveAccommodation(Mockito.any()),
                () -> admin.store(acc));
        assertEquals(tooLarge, List.of("The accommodation is too large to save: split the property or shorten its "
                + "room notes."));

        final OfferForm offerForm = admin.offerFormFor(own.getId(), offerId);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveReservationOffer(Mockito.any()),
                () -> admin.saveOffer(own.getId(), offerForm)), "The lodging option could not be saved.");

        final ReservationForm edit = admin.reservationFormFor(own.getId(), resId);
        edit.setNotes("Late flight");
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveReservation(Mockito.any()),
                () -> admin.updateReservation(own.getId(), edit)), "The reservation could not be saved.");
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveReservation(Mockito.any()),
                () -> admin.cancelReservationWithFee(own.getId(), resId, false, null, "test")),
                "The cancellation could not be saved.");
        assertTrue(admin.findReservation(own.getId(), resId).isActive(), "nothing was canceled");
    }

    @Test
    public void editRoomingListItineraryAndCancelWithCredit() {
        final Stay stay = stay(true);
        final String offerId = stay.offer().getId().getValue();
        final ReservationForm create = admin.reservationFormFor(trip.getId(), null);
        create.setOfferId(offerId);
        create.setPersonIds(new ArrayList<>(List.of(ada.getId().getValue(), bob.getId().getValue(),
                cy.getId().getValue())));
        assertEquals(admin.createReservations(trip.getId(), create), 3);
        final Reservation adaRes = reservationOf(ada, offerId);
        final Reservation bobRes = reservationOf(bob, offerId);
        final Reservation cyRes = reservationOf(cy, offerId);
        for (final Reservation res : List.of(adaRes, bobRes)) {
            assertTrue(admin.assignRoom(trip.getId(), res.getId().getValue(), stay.r101(), false, null, null)
                    .isAssigned());
        }
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());

        final ReservationForm cyEdit = admin.reservationFormFor(trip.getId(), cyRes.getId().getValue());
        assertEquals(cyEdit.getPersonIds(), List.of(cy.getId().getValue()));
        cyEdit.setRoomId(stay.r102());
        cyEdit.setNotes("Late flight");
        cyEdit.setStart(CHECK_IN.plusDays(1));
        assertTrue(admin.updateReservation(trip.getId(), cyEdit));
        assertEquals(admin.roomLabelFor(trip.getId(), cy.getId()), "102");
        assertEquals(admin.roomLabel(trip.getId(), Person.Id.newInstance()), "");
        assertNull(admin.roomLabelFor(null, cy.getId()));
        final List<RoomingRow> rooming = admin.roomingList(trip.getId());
        assertEquals(rooming.size(), 3);
        assertEquals(rooming.get(0).getRoom(), "101");
        assertEquals(rooming.get(2).getRoom(), "102");
        assertEquals(rooming.get(2).getNotes(), "Late flight");
        assertTrue(rooming.get(2).isReserved());
        assertTrue(admin.roomingList("no-such-trip").isEmpty());
        final List<ItineraryRow> rows = admin.itineraryRowsFor(
                DAO.getInstance().getTrip(trip.getId(), Cached.NO).orElseThrow(), cy.getId());
        final ItineraryRow row = rows.stream().filter(r -> r.getId().equals(stay.eventId())).findFirst()
                .orElseThrow();
        assertTrue(row.isLodging());
        assertTrue(row.isOverridden(), "Cy's reservation dates replace the event's");
        assertEquals(row.getEffectiveStart(), CHECK_IN.plusDays(1));
        assertEquals(row.getStart(), CHECK_IN, "The event's own dates are kept beside them");
        assertEquals(row.getRoomLabel(), "102");
        assertEquals(row.getRoomTypeName(), "Double");
        assertEquals(row.getReservationNotes(), "Late flight");
        assertEquals(row.getNights(), 2);
        assertTrue(admin.itineraryRows(null, List.of(), cy.getId()).isEmpty());
        assertTrue(admin.reservationRows(trip.getId(), false).size() >= 3);
        assertTrue(new LodgingCommands(() -> TestCallers.person(ada.getId())).reservationRows(trip.getId(), true)
                .isEmpty());
        final ReservationForm badEdit = admin.reservationFormFor(trip.getId(), cyRes.getId().getValue());
        badEdit.setPersonIds(new ArrayList<>());
        assertFalse(admin.updateReservation(trip.getId(), badEdit));
        badEdit.setPersonIds(List.of(cy.getId().getValue()));
        badEdit.setRoomId("nope");
        assertFalse(admin.updateReservation(trip.getId(), badEdit));
        assertFalse(admin.updateReservation(trip.getId(), new ReservationForm()));

        final CancelPreview preview = admin.cancelPreview(trip.getId(), bobRes.getId().getValue());
        assertEquals(preview.getBilledCents(), 3 * 6000L, "Half of three nights at $120");
        assertEquals(preview.getFeeCents(), 1800L);
        assertEquals(preview.getCreditCents(), 16200L);
        assertEquals(preview.getFeeRule(), "10.0% of the bill");
        assertNull(admin.cancelPreview(trip.getId(), "nope").getReservationId());
        assertFalse(new LodgingCommands(() -> TestCallers.person(ada.getId())).cancelReservation(trip.getId(),
                bobRes.getId().getValue(), true, null, null));
        assertTrue(admin.cancelReservation(trip.getId(), bobRes.getId().getValue(), true, null, "Changed plans"));
        final Reservation cancelled = admin.findReservation(trip.getId(), bobRes.getId().getValue());
        assertEquals(cancelled.getStatus(), Reservation.Status.CANCELLED);
        assertEquals(cancelled.getCancelFeeCents(), Long.valueOf(1800L));
        assertEquals(cancelled.getCancelReason(), "Changed plans");
        final Transaction credit = DAO.getInstance().getTransaction(bob.getId(),
                LodgingBiller.cancelTxId(bobRes.getId(), bob.getId()), Cached.NO).orElseThrow();
        assertEquals(credit.getAmount(), 162.0f, "Credited: billed minus the fee, positive");
        assertNotNull(DAO.getInstance().getTransaction(bob.getId(),
                LodgingBiller.billTxId(bobRes.getId(), bob.getId()), Cached.NO).orElse(null), "Original kept");
        final Trip after = DAO.getInstance().getTrip(trip.getId(), Cached.NO).orElseThrow();
        assertFalse(after.getTripEvent(stay.eventId()).getParticipants().contains(bob.getId()),
                "Bob left the event (no other reservation of his tracks it)");
        assertTrue(after.getTripEvent(stay.eventId()).getParticipants().contains(ada.getId()));
        assertEquals(biller.billedByPerson(admin.findReservation(trip.getId(), adaRes.getId().getValue())),
                Map.of(ada.getId(), 3 * 12000L), "Ada is alone in 101 again: the whole room");
        assertFalse(admin.cancelReservation(trip.getId(), bobRes.getId().getValue(), true, null, null),
                "Already cancelled");
        assertTrue(admin.recomputeBills(trip.getId(), null));
        assertTrue(admin.recomputeBills(trip.getId(), stay.r101()));
        assertTrue(admin.accommodationExists(stay.accId()));
        assertFalse(admin.accommodationExists("nope"));
        assertTrue(admin.cancelReservationWithFee(trip.getId(), adaRes.getId().getValue(), true, 1.0, null));
        assertEquals(admin.findReservation(trip.getId(), adaRes.getId().getValue()).getCancelFeeCents(),
                Long.valueOf(100L), "The dialog's dollar fee, in cents");
        assertFalse(new LodgingCommands(() -> TestCallers.person(ada.getId())).recomputeBills(trip.getId(), null));
        assertFalse(admin.deleteOffer(trip.getId(), offerId), "Reservations reference it");
    }

    /** Regions that do not parse say a fixed sentence: Jackson's own English never reaches the page. */
    @Test
    public void unreadableFloorRegionsNeverShowTheParsersWords() {
        final String accId = LodgingFixtures.hotel(admin, orgId, "Regions");
        final String damaged = "The floor plan could not be read: the boxes arrived damaged; reload the page and"
                + " try again";
        for (final String json : List.of("not json", "{\"roomId\":\"r\"}", "[1, 2]")) {
            assertEquals(TestFaces.growlsOf(new HashMap<>(),
                    () -> assertFalse(admin.saveFloorRegions(accId, "1", json))), List.of(damaged), json);
        }
        assertEquals(TestFaces.growlsOf(new HashMap<>(),
                () -> assertFalse(admin.saveFloorRegions(accId, "1", "[{\"roomId\":\"r\",\"x\":\"a\"}]"))),
                List.of("The floor plan could not be read: a coordinate is missing"),
                "our own reasons are bundle text and still name what is wrong");
    }

    // ------------------------------------------------------------------ refusals and edges

    @Test
    public void everyEditRefusesStrangersAndVanishedHotels() throws IOException {
        final Stay stay = stay(false);
        final LodgingCommands stranger = new LodgingCommands(() -> TestCallers.person(ada.getId()));
        final String gone = Accommodation.Id.newInstance().getValue();
        assertFalse(stranger.saveRoom(stay.accId(), new RoomForm()));
        assertFalse(stranger.deleteRoomType(stay.accId(), stay.typeId()));
        assertFalse(stranger.setFloorMap(stay.accId(), "1", "m"));
        assertFalse(stranger.removeFloorMap(stay.accId(), "1"));
        assertFalse(stranger.moveFloorMap(stay.accId(), "1", "2"));
        assertFalse(stranger.saveFloorRegions(stay.accId(), "1", ""));
        assertFalse(stranger.addPhoto(stay.accId(), null, "m"));
        assertFalse(stranger.movePhoto(stay.accId(), null, "m", 1));
        assertFalse(stranger.removePhoto(stay.accId(), null, "m"));
        assertFalse(stranger.removeManager(stay.accId(), ada.getId()));
        assertTrue(stranger.managers(null).isEmpty());
        assertTrue(stranger.roomTypeRows(gone).isEmpty());
        assertTrue(stranger.roomRows(gone).isEmpty());
        assertTrue(stranger.floorsOf(gone).isEmpty());
        assertTrue(stranger.galleryOf(gone).isEmpty());
        assertTrue(stranger.roomTypeGallery(stay.accId(), "nope").isEmpty());
        assertTrue(stranger.roomTypeChoices(gone).isEmpty());
        assertTrue(stranger.roomChoices(gone).isEmpty());
        assertEquals(stranger.floorMapMediaId(gone, "1"), "");
        assertNull(stranger.roomTypeFormFor(gone, "x").getId());
        assertNull(stranger.accommodationFormFor(gone).getId());
        assertTrue(admin.perNightDates(null).isEmpty());
        assertTrue(admin.accommodationRows().stream().anyMatch(row -> row.getId().equals(stay.accId())));
        final RoomTypeForm type = new RoomTypeForm();
        type.setName("Ghost");
        assertFalse(admin.saveRoomType(gone, type));
        assertFalse(admin.deleteRoomType(gone, "x"));
        final RoomForm room = new RoomForm();
        room.setRoomNumber("1");
        room.setRoomTypeId(stay.typeId());
        assertFalse(admin.saveRoom(gone, room));
        assertFalse(admin.deleteRoom(gone, "x"));
        assertEquals(admin.bulkAddRooms(gone, "", 1, 2, "1", stay.typeId()), 0);
        assertFalse(admin.setFloorMap(gone, "1", "m"));
        assertFalse(admin.removeFloorMap(gone, "1"));
        assertFalse(admin.moveFloorMap(gone, "1", "2"));
        assertTrue(admin.moveTargets(gone, "1").isEmpty());
        assertFalse(admin.saveFloorRegions(gone, "1", ""));
        assertFalse(admin.addPhoto(gone, null, "m"));
        assertFalse(admin.movePhoto(gone, null, "m", 1));
        assertFalse(admin.removePhoto(gone, null, "m"));
        final AccommodationForm badContact = accommodationForm("Contact " + RandomData.genAlpha(5));
        badContact.setContactEmail("not-an-email");
        assertEquals(admin.saveAccommodation(badContact, orgId), "");
        final AccommodationForm badSite = accommodationForm("Site " + RandomData.genAlpha(5));
        badSite.setWebsite("has a space");
        assertEquals(admin.saveAccommodation(badSite, orgId), "");
        final AccommodationForm ghostEdit = accommodationForm("Ghost " + RandomData.genAlpha(5));
        ghostEdit.setId(gone);
        assertEquals(admin.saveAccommodation(ghostEdit, orgId), "", "No such hotel to edit (and no rights)");
        final LodgingCommands nobody = new LodgingCommands(
                () -> new Caller(null, false, org.paulsens.trip.audit.AuditActor.system(), new PrivilegeCommands()));
        assertEquals(nobody.saveAccommodation(accommodationForm("Anon " + RandomData.genAlpha(5)), orgId), "");

        // A room type with no rooms can go; a room with an active reservation cannot.
        final RoomTypeForm spare = new RoomTypeForm();
        spare.setName("Spare");
        assertTrue(admin.saveRoomType(stay.accId(), spare));
        final String spareId = admin.roomTypeRows(stay.accId()).stream()
                .filter(row -> row.getName().equals("Spare")).findFirst().orElseThrow().getId();
        assertTrue(admin.deleteRoomType(stay.accId(), spareId));

        // Real media rows: the gallery order is editable.
        final org.paulsens.trip.model.MediaItem m1 = mediaRow(stay.accId());
        final org.paulsens.trip.model.MediaItem m2 = mediaRow(stay.accId());
        assertTrue(admin.addPhoto(stay.accId(), null, m1.getId()));
        assertTrue(admin.addPhoto(stay.accId(), null, m2.getId()));
        assertTrue(admin.addPhoto(stay.accId(), null, m2.getId()), "Adding twice is a no-op");
        assertEquals(admin.galleryOf(stay.accId()).size(), 2);
        assertTrue(admin.movePhoto(stay.accId(), null, m2.getId(), -1));
        assertEquals(admin.galleryOf(stay.accId()).get(0).getId(), m2.getId());
        assertFalse(admin.movePhoto(stay.accId(), null, m2.getId(), -1), "Already first");
        assertFalse(admin.mediaUrl(m1.getId()).isEmpty());
        assertTrue(admin.removePhoto(stay.accId(), null, m1.getId()));
        assertEquals(admin.galleryOf(stay.accId()).size(), 1);
    }

    @Test
    public void offerValidationBranchesAndASecondOrgUsingTheHotelGetsTheContact() throws IOException {
        final Stay stay = stay(true);
        final OfferForm form = admin.offerFormFor(trip.getId(), stay.offer().getId().getValue());
        form.setSingleSupplement(-1.0);
        assertFalse(admin.saveOffer(trip.getId(), form));
        form.setSingleSupplement(0.0);
        form.setCancelFeeAmount(-1.0);
        assertFalse(admin.saveOffer(trip.getId(), form));
        form.setCancelFeeKind("PERCENT");
        form.setCancelFeeAmount(150.0);
        assertFalse(admin.saveOffer(trip.getId(), form), "Over 100%");
        form.setCancelFeeAmount(10.0);
        form.setPerNightPricing(true);
        form.getPerNight().put("2027-09-21", "-5");
        assertFalse(admin.saveOffer(trip.getId(), form));
        form.getPerNight().put("2027-09-21", "abc");
        assertFalse(admin.saveOffer(trip.getId(), form), "Not a price");
        form.getPerNight().put("2027-09-21", "5");
        form.setRoomTypeIds(new ArrayList<>(List.of("nope")));
        assertFalse(admin.saveOffer(trip.getId(), form), "Unknown room type");
        form.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        form.setId(ReservationOffer.Id.newInstance().getValue());
        assertFalse(admin.saveOffer(trip.getId(), form), "Editing an offer that no longer exists");

        // An offer may point at a non-LODGING event (warned, allowed).
        final Trip edit = DAO.getInstance().getTrip(trip.getId(), Cached.NO).orElseThrow();
        final String busId = edit.addTripEvent(TripEvent.Type.GROUND, "Bus", "", CHECK_IN, CHECK_IN.plusHours(2));
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(edit)));
        final OfferForm onBus = admin.offerFormFor(trip.getId(), null);
        onBus.setName("On the bus");
        onBus.setAccommodationId(stay.accId());
        onBus.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        onBus.setTripEventId(busId);
        onBus.setDefaultStart(CHECK_IN);
        onBus.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(trip.getId(), onBus));

        // A second org's trip uses the hotel: the org is recorded on it and the contact joins that org.
        final AccommodationForm withContact = accommodationForm("Shared " + RandomData.genAlpha(5));
        withContact.setContactEmail("shared." + RandomData.genAlpha(6).toLowerCase() + "@example.com");
        withContact.setContactFirst("Marija");
        final String sharedId = admin.saveAccommodation(withContact, orgId);
        final RoomTypeForm type = new RoomTypeForm();
        type.setName("Double");
        assertTrue(admin.saveRoomType(sharedId, type));
        final OrgCommands orgs = new OrgCommands(TestCallers::siteAdmin);
        final Organization other = orgs.createOrganization("Other " + RandomData.genAlpha(6), "OTH", null);
        final Trip theirs = Trip.builder().id(java.util.UUID.randomUUID().toString()).title("Theirs")
                .startDate(CHECK_IN).endDate(CHECK_OUT).people(new ArrayList<>(List.of(bob.getId()))).build();
        theirs.setOrgId(other.getId().getValue());
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(theirs)));
        final OfferForm theirOffer = admin.offerFormFor(theirs.getId(), null);
        theirOffer.setName("Their double");
        theirOffer.setAccommodationId(sharedId);
        theirOffer.setRoomTypeIds(new ArrayList<>(List.of(admin.roomTypeRows(sharedId).get(0).getId())));
        theirOffer.setDefaultStart(CHECK_IN);
        theirOffer.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(theirs.getId(), theirOffer));
        final Accommodation shared = admin.findAccommodation(sharedId);
        assertTrue(shared.usedBy(other.getId()), "The second org is recorded on the hotel");
        assertTrue(orgs.isMember(other.getId().getValue(), shared.getContactId()), "...and its contact joined");
        assertTrue(admin.saveOffer(theirs.getId(), theirOffer), "Saving again records nothing new");
        assertEquals(admin.findAccommodation(sharedId).getOrgIds().size(), 2);

        // Deleting a room someone actively occupies is refused (the scan spans every trip using the hotel).
        final ReservationForm res = admin.reservationFormFor(theirs.getId(), null);
        res.setPersonIds(List.of(bob.getId().getValue()));
        assertEquals(admin.bulkAddRooms(sharedId, "", 1, 1, "1", theirOffer.getRoomTypeIds().get(0)), 1);
        final String room1 = admin.roomRows(sharedId).get(0).getId();
        res.setRoomId(room1);
        assertEquals(admin.createReservations(theirs.getId(), res), 1);
        assertFalse(admin.deleteRoom(sharedId, room1), "Occupied");
        assertTrue(admin.deleteRoom(stay.accId(), stay.r102()), "An empty room goes");
    }

    private static org.paulsens.trip.model.MediaItem mediaRow(final String accId) {
        final org.paulsens.trip.model.MediaItem item = new org.paulsens.trip.model.MediaItem(
                java.util.UUID.randomUUID().toString(), "lodging/" + accId + "/" + RandomData.genAlpha(6) + ".jpg",
                "Photo", null, "image/jpeg", 10L, LodgingUploadCommands.slotFor(accId), 1, LocalDateTime.now(),
                "test");
        assertTrue(DAO.getInstance().saveMedia(item));
        return item;
    }

    private Reservation reservationOf(final Person person, final String offerId) {
        return reservationOf(trip, person, offerId);
    }

    private Reservation reservationOf(final Trip onTrip, final Person person, final String offerId) {
        return admin.activeReservationsFor(onTrip.getId(), person.getId()).stream()
                .filter(res -> res.getOfferId().getValue().equals(offerId)).findFirst().orElseThrow();
    }

    /**
     * A trip of this test's own, with people of its own. Stays of one person may not share a night, so a
     * test that books somebody on the fixture dates has to book somebody nobody else is booking.
     */
    private Trip ownTrip(final String title, final Person... people) throws IOException {
        return LodgingFixtures.rosterTrip(orgId, title, CHECK_IN, CHECK_OUT, people);
    }

    // ------------------------------------------------------------------ helpers

    private static AccommodationForm accommodationForm(final String name) {
        final AccommodationForm form = new AccommodationForm();
        final int seq = LodgingFixtures.next();
        form.setName(name);
        form.setEmail(name.replace(' ', '.').toLowerCase() + "@example.com");
        // Unique phone, street and website per hotel: discovery would otherwise flag a fixture as a
        // duplicate of an earlier one and refuse the create, failing whichever test happened to collide.
        form.setPhone(LodgingFixtures.phone());
        form.setWebsite("https://" + name.replace(' ', '-').toLowerCase() + "-" + seq + ".example");
        form.setStreet("Podbrdo " + seq + " " + RandomData.genAlpha(5));
        form.setCity("Medjugorje");
        form.setZip("88266");
        form.setCountry("Bosnia and Herzegovina");
        return form;
    }

    // ------------------------------------------------------------------ 2026-09-07 round: options and the board

    /** An option sells several room types, names itself after them, and keeps its default stay inside its dates. */
    @Test
    public void optionsSellSeveralRoomTypesNameThemselvesAndKeepTheDefaultStayInsideTheirDates() {
        final Stay stay = stay(false);
        final RoomTypeForm triple = new RoomTypeForm();
        triple.setName("Triple");
        triple.setMinPeople(1);
        triple.setMaxPeople(3);
        assertTrue(admin.saveRoomType(stay.accId(), triple));
        final String tripleId = admin.roomTypeRows(stay.accId()).get(1).getId();

        final OfferForm form = admin.offerFormFor(trip.getId(), null);
        assertEquals(form.getValidFrom(), trip.getStartDate().toLocalDate().atStartOfDay(),
                "a new option covers the trip's dates");
        assertEquals(form.getDefaultRange().size(), 2, "and the pickers are pre-filled");
        form.setAccommodationId(stay.accId());
        form.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId(), tripleId)));
        admin.suggestOfferName(form);
        assertEquals(form.getName(), "Double / Triple room", "the name follows the room types while blank");
        form.setName("Keep me");
        admin.suggestOfferName(form);
        assertEquals(form.getName(), "Keep me", "a typed name is never overwritten");
        form.setName("");
        form.setNightlyPrice(80.0);
        // The default stay outside the option's dates is the bug of 2026-09-07: refused now.
        form.setDefaultStart(trip.getStartDate().minusDays(3));
        form.setDefaultEnd(trip.getStartDate().plusDays(1));
        assertFalse(admin.saveOffer(trip.getId(), form), "a default stay outside the option's dates is refused");
        form.setDefaultStart(CHECK_IN);
        form.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(trip.getId(), form));
        final ReservationOffer offer = admin.getOffers(trip.getId()).stream()
                .filter(o -> o.getName().equals("Double / Triple room")).findFirst().orElseThrow();
        assertEquals(offer.getRoomTypeIds(), List.of(stay.typeId(), tripleId));
        assertTrue(offer.covers(tripleId));
        assertEquals(offer.firstRoomTypeId(), stay.typeId());
        assertEquals(admin.offerRows(trip.getId()).stream().filter(r -> r.getId().equals(offer.getId().getValue()))
                .findFirst().orElseThrow().getRoomTypeName(), "Double / Triple");
        // The pickers read back what the date-times say, and the dialog's shape writes the date-times.
        final OfferForm edit = admin.offerFormFor(trip.getId(), offer.getId().getValue());
        assertEquals(edit.getDefaultRange(), List.of(CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate()));
        assertEquals(edit.getArrivalTime(), CHECK_IN.toLocalTime());
        edit.setDefaultRange(List.of(CHECK_IN.toLocalDate().plusDays(1), CHECK_OUT.toLocalDate()));
        edit.setArrivalTime(java.time.LocalTime.of(16, 30));
        assertEquals(edit.getDefaultStart(), CHECK_IN.toLocalDate().plusDays(1).atTime(16, 30));
        assertTrue(admin.saveOffer(trip.getId(), edit));
        assertEquals(admin.findOffer(trip.getId(), offer.getId().getValue()).getDefaultStart(),
                CHECK_IN.toLocalDate().plusDays(1).atTime(16, 30));
        // Back to the shared fixture's dates: the trip's first option is what other tests' forms default from.
        edit.setDefaultStart(CHECK_IN);
        edit.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(trip.getId(), edit));

        // A stay outside the option's dates is refused too, with the dates in the message.
        final ReservationForm res = admin.reservationFormFor(trip.getId(), null);
        res.setOfferId(offer.getId().getValue());
        res.setPersonIds(List.of(ada.getId().getValue()));
        res.setStart(trip.getStartDate().minusDays(2));
        res.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(trip.getId(), res), 0, "outside the option's dates");
        res.setRange(List.of(CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate()));
        res.setArrivalTime(java.time.LocalTime.of(14, 0));
        assertEquals(res.getStart(), CHECK_IN.toLocalDate().atTime(14, 0), "the range picker sets the dates");
        assertEquals(admin.createReservations(trip.getId(), res), 1);
    }

    /** Editing an option's price recomputes the bills of its reservations (no Recompute press needed). */
    @Test
    public void editingAnOptionRecomputesItsReservationsBills() throws IOException {
        final Person guest = savedGuest("Dara");
        final Trip own = ownTrip("Option recompute trip", guest);
        final Stay stay = stay(true, own);
        final ReservationForm res = admin.reservationFormFor(own.getId(), null);
        res.setOfferId(stay.offer().getId().getValue());
        res.setPersonIds(List.of(guest.getId().getValue()));
        res.setStart(CHECK_IN);
        res.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(own.getId(), res), 1);
        final Reservation guestRes = admin.activeReservationsFor(own.getId(), guest.getId()).stream()
                .filter(r -> r.getOfferId().equals(stay.offer().getId())).findFirst().orElseThrow();
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        assertEquals(biller.billedByPerson(guestRes), Map.of(guest.getId(), 3 * 12000L));

        final OfferForm edit = admin.offerFormFor(own.getId(), stay.offer().getId().getValue());
        edit.setNightlyPrice(100.0);
        assertTrue(admin.saveOffer(own.getId(), edit));
        assertEquals(biller.billedByPerson(guestRes), Map.of(guest.getId(), 3 * 10000L),
                "the bill follows the option's new price without an explicit recompute");
    }

    /**
     * One person, two reservations on disjoint dates (a valid shape): both stand on the board as their own
     * card, each is placed on its own, and the board counts both rooms because its window is the option's
     * whole date range, not the default stay.
     */
    @Test
    public void twoStaysForOnePersonAreTwoCardsPlacedSeparately() throws IOException {
        final Person guest = savedGuest("Esme");
        final Trip own = ownTrip("Two stays trip", guest);
        final Stay stay = stay(true, own);
        final OfferForm widen = admin.offerFormFor(own.getId(), stay.offer().getId().getValue());
        widen.setValidFrom(CHECK_IN.minusDays(10));
        widen.setValidUntil(CHECK_OUT.plusDays(10));
        widen.setMinNights(1);
        assertTrue(admin.saveOffer(own.getId(), widen));
        final ReservationForm first = admin.reservationFormFor(own.getId(), null);
        first.setOfferId(stay.offer().getId().getValue());
        first.setPersonIds(List.of(guest.getId().getValue()));
        first.setStart(CHECK_IN);
        first.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(own.getId(), first), 1);
        final ReservationForm second = admin.reservationFormFor(own.getId(), null);
        second.setOfferId(stay.offer().getId().getValue());
        second.setPersonIds(List.of(guest.getId().getValue()));
        second.setStart(CHECK_OUT.plusDays(3));
        second.setEnd(CHECK_OUT.plusDays(5));
        assertEquals(admin.createReservations(own.getId(), second), 1);

        RoomBoard board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        final List<String> bobCards = board.getUnassigned().stream()
                .filter(c -> c.getPersonId().equals(guest.getId().getValue())).map(c -> c.getReservationId()).toList();
        assertEquals(bobCards.size(), 2, "two stays, two cards");
        assertNotEquals(bobCards.get(0), bobCards.get(1), "each card carries its own reservation");

        assertTrue(admin.assignRoom(own.getId(), bobCards.get(0), stay.r101(), false, null, null).isAssigned());
        assertTrue(admin.assignRoom(own.getId(), bobCards.get(1), stay.r102(), false, null, null).isAssigned());
        board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        assertEquals(board.getUnassigned().stream().filter(c -> c.getPersonId().equals(guest.getId().getValue()))
                .count(), 0L, "both placed");
        final RoomCell r101 = board.getRooms().stream().filter(c -> c.getRoomId().equals(stay.r101())).findFirst()
                .orElseThrow();
        final RoomCell r102 = board.getRooms().stream().filter(c -> c.getRoomId().equals(stay.r102())).findFirst()
                .orElseThrow();
        assertEquals(r101.getCount(), 1, "the first stay shows in 101");
        assertEquals(r102.getCount(), 1, "the second stay, on later dates, shows in 102 as well");
        assertEquals(admin.findReservation(own.getId(), bobCards.get(1)).getRoomId(), stay.r102());
    }

    /** Toggling the single-supplement waiver on a solo reservation changes the bill, placed or not. */
    @Test
    public void waivingTheSupplementChangesTheBillEitherWay() throws IOException {
        final Person guest = savedGuest("Faye");
        final Trip own = ownTrip("Supplement trip", guest);
        final Stay stay = stay(false);
        final OfferForm single = admin.offerFormFor(own.getId(), null);
        single.setName("Solo " + RandomData.genAlpha(4));
        single.setAccommodationId(stay.accId());
        single.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        single.setPricingModel("PER_PERSON");
        single.setNightlyPrice(70.0);
        single.setSingleSupplement(20.0);
        single.setDefaultStart(CHECK_IN);
        single.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(own.getId(), single));
        final ReservationOffer offer = admin.getOffers(own.getId()).stream()
                .filter(o -> o.getName().equals(single.getName())).findFirst().orElseThrow();
        final ReservationForm res = admin.reservationFormFor(own.getId(), null);
        res.setOfferId(offer.getId().getValue());
        res.setPersonIds(List.of(guest.getId().getValue()));
        res.setStart(CHECK_IN);
        res.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(own.getId(), res), 1);
        final Reservation guestRes = admin.activeReservationsFor(own.getId(), guest.getId()).stream()
                .filter(r -> r.getOfferId().equals(offer.getId())).findFirst().orElseThrow();
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        assertEquals(biller.billedByPerson(guestRes), Map.of(guest.getId(), 3 * 9000L), "alone, unplaced: $70 + $20");

        final ReservationForm edit = admin.reservationFormFor(own.getId(), guestRes.getId().getValue());
        edit.setWaiveSingleSupplement(true);
        assertTrue(admin.updateReservation(own.getId(), edit));
        assertEquals(biller.billedByPerson(guestRes), Map.of(guest.getId(), 3 * 7000L), "waived: $70");
        final ReservationForm back = admin.reservationFormFor(own.getId(), guestRes.getId().getValue());
        assertTrue(back.isWaiveSingleSupplement(), "the waiver is stored");
        back.setWaiveSingleSupplement(false);
        assertTrue(admin.updateReservation(own.getId(), back));
        assertEquals(biller.billedByPerson(guestRes), Map.of(guest.getId(), 3 * 9000L), "reinstated: $90 again");
        // Placed alone in a room: still alone, still the supplement; placed with someone: gone.
        assertTrue(admin.assignRoom(own.getId(), guestRes.getId().getValue(), stay.r101(), false, null, null)
                .isAssigned());
        assertEquals(biller.billedByPerson(guestRes), Map.of(guest.getId(), 3 * 9000L));
    }

    /**
     * A Hotel Operator ({@code accommodationAdmin} on a hotel in play on the trip) is the hotel's own staff:
     * they room the trip's people at THEIR hotel and nothing else. The board and both of its assignment
     * commands answer to them; every command that touches an option, a reservation or money refuses, the
     * price-carrying forms come back empty, and so does the board on any trip their hotel is not part of.
     */
    @Test
    public void aHotelOperatorRoomsPeopleAtTheirHotelAndNothingElse() throws IOException {
        // Its own trip: this test houses somebody, and the shared trip's rooming list is asserted elsewhere.
        final Person guest = savedGuest("Guest");
        final Person mate = savedGuest("Mate");
        final Trip hotelTrip = Trip.builder().id(java.util.UUID.randomUUID().toString()).title("Hotel mgr trip")
                .startDate(CHECK_IN).endDate(CHECK_OUT.plusDays(2))
                .people(new ArrayList<>(List.of(guest.getId(), mate.getId()))).build();
        hotelTrip.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(hotelTrip)));
        final Stay stay = stay(true, hotelTrip);
        final Person hotelier = savedGuest("Hotelier");
        LodgingFixtures.makeOperator(hotelier, stay.accId());
        final LodgingCommands hotel = new LodgingCommands(() -> TestCallers.person(hotelier.getId()));

        assertTrue(hotel.canAssignRooms(hotelTrip.getId()), "their hotel has a lodging option on the trip");
        assertTrue(hotel.canAssignAt(hotelTrip.getId(), stay.accId()));
        assertFalse(hotel.canManageTripLodging(hotelTrip.getId()), "rooming is not managing");
        assertFalse(hotel.canAssignRooms(null));
        assertFalse(hotel.canAssignRooms(" "));
        final Trip other = Trip.builder().id(java.util.UUID.randomUUID().toString()).title("Not theirs")
                .startDate(CHECK_IN).endDate(CHECK_OUT).build();
        other.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(other)));
        assertFalse(hotel.canAssignRooms(other.getId()), "their hotel is not in play on that trip");
        assertFalse(hotel.canAssignAt(other.getId(), stay.accId()));

        // The board is theirs, minus the column whose clicks would all be refused.
        final RoomBoard board = hotel.roomBoard(hotelTrip.getId(), stay.accId(), null, null);
        assertEquals(board.getAccommodationId(), stay.accId());
        assertFalse(board.getRooms().isEmpty());
        assertTrue(board.getNoReservation().isEmpty(),
                "placing somebody with no reservation picks the option that prices their stay");
        assertFalse(admin.roomBoard(hotelTrip.getId(), stay.accId(), null, null).getNoReservation().isEmpty(),
                "...which the trip's own managers still do");

        // Rooming: a reservation the trip made can be placed, moved and taken out again.
        final ReservationForm form = admin.reservationFormFor(hotelTrip.getId(), null);
        form.setOfferId(stay.offer().getId().getValue());
        form.setPersonIds(List.of(guest.getId().getValue()));
        form.setStart(CHECK_IN);
        form.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(hotelTrip.getId(), form), 1);
        final Reservation res = admin.activeReservationsFor(hotelTrip.getId(), guest.getId()).stream()
                .filter(r -> r.getRoomId() == null).findFirst().orElseThrow();
        final String resId = res.getId().getValue();
        assertTrue(hotel.assignRoom(hotelTrip.getId(), resId, stay.r101(), false, null, null).isAssigned());
        assertEquals(hotel.roomDetail(hotelTrip.getId(), stay.accId(), stay.r101(), null, null).getOccupants()
                .size(), 1, "and they can see who they just put in there");
        assertTrue(hotel.unassignRoom(hotelTrip.getId(), resId));

        // Everything with a price on it refuses, and the forms that would carry one come back empty.
        final PlacementForm placement = admin.placementFormFor(hotelTrip.getId(), stay.accId(),
                mate.getId().getValue(), stay.r102());
        placement.setOfferId(stay.offer().getId().getValue());
        assertFalse(hotel.place(hotelTrip.getId(), placement).isAssigned(), "creating a reservation is a price");
        assertNull(hotel.placementFormFor(hotelTrip.getId(), stay.accId(), mate.getId().getValue(), stay.r102())
                .getPersonId(), "the placement form labels its options with prices");
        assertTrue(hotel.optionChoices(hotelTrip.getId(), stay.accId()).isEmpty(), "so do the option choices");
        assertFalse(admin.optionChoices(hotelTrip.getId(), stay.accId()).isEmpty());
        assertFalse(hotel.setRoomNumbersShown(hotelTrip.getId(), false), "a trip presentation setting");
        assertTrue(admin.roomNumbersShown(hotelTrip.getId()), "...left as it was");
        assertFalse(hotel.updateReservation(hotelTrip.getId(), admin.reservationFormFor(hotelTrip.getId(), resId)));
        assertFalse(hotel.saveOffer(hotelTrip.getId(), admin.offerFormFor(hotelTrip.getId(),
                stay.offer().getId().getValue())));
        assertTrue(hotel.reservationRows(hotelTrip.getId(), false).isEmpty(), "no reservation list");
        assertNull(hotel.cancelPreview(hotelTrip.getId(), resId).getReservationId());
        assertFalse(hotel.cancelReservation(hotelTrip.getId(), resId, true, null, "no"));
        assertTrue(hotel.roomBoard(other.getId(), stay.accId(), null, null).getRooms().isEmpty());
        assertNull(hotel.roomDetail(other.getId(), stay.accId(), stay.r101(), null, null).getRoomId());
    }

    /**
     * Two hotels on one trip: the operator of A reaches A's board and nothing of B's, whatever {@code ?acc=}
     * says, and the hotel picker offers them A alone.
     */
    @Test
    public void aHotelOperatorIsRefusedAtTheTripsOtherHotel() throws IOException {
        final Person guest = savedGuest("Gia");
        final Person other = savedGuest("Hal");
        final Trip twoHotels = ownTrip("Two hotels", guest, other);
        final Stay a = stay(true, twoHotels);
        final Stay b = stay(true, twoHotels);
        assertEquals(admin.createReservations(twoHotels.getId(), form(twoHotels, a, guest, CHECK_IN, CHECK_OUT)), 1);
        assertEquals(admin.createReservations(twoHotels.getId(), form(twoHotels, b, other, CHECK_IN, CHECK_OUT)), 1);
        final String atA = admin.activeReservationsFor(twoHotels.getId(), guest.getId()).get(0).getId().getValue();
        final String atB = admin.activeReservationsFor(twoHotels.getId(), other.getId()).get(0).getId().getValue();
        final Person keeper = savedGuest("Ines");
        LodgingFixtures.makeOperator(keeper, a.accId());
        final LodgingCommands operator = new LodgingCommands(() -> TestCallers.person(keeper.getId()));

        assertTrue(operator.canAssignAt(twoHotels.getId(), a.accId()));
        assertFalse(operator.canAssignAt(twoHotels.getId(), b.accId()));
        assertTrue(operator.assignRoom(twoHotels.getId(), atA, a.r101(), false, null, null).isAssigned());
        assertFalse(operator.assignRoom(twoHotels.getId(), atB, b.r101(), false, null, null).isAssigned(),
                "B is somebody else's hotel");
        assertNull(admin.findReservation(twoHotels.getId(), atB).getRoomId(), "...and nothing moved");
        assertFalse(operator.unassignRoom(twoHotels.getId(), atB));
        assertNull(operator.splitFormFor(twoHotels.getId(), atB).getReservationId());
        final SplitForm split = admin.splitFormFor(twoHotels.getId(), atB);
        split.setDate(CHECK_IN.toLocalDate().plusDays(1));
        assertFalse(operator.splitStay(twoHotels.getId(), split).isAssigned());
        assertTrue(operator.roomBoard(twoHotels.getId(), b.accId(), null, null).getRooms().isEmpty(),
                "the board does not trust ?acc=");
        assertFalse(operator.roomBoard(twoHotels.getId(), a.accId(), null, null).getRooms().isEmpty());
        assertNull(operator.roomDetail(twoHotels.getId(), b.accId(), b.r101(), null, null).getRoomId());
        assertEquals(operator.accommodationChoices(twoHotels.getId()).keySet(), java.util.Set.of(a.accId()),
                "the picker offers their hotel alone");
        assertEquals(operator.defaultAccommodationId(twoHotels.getId()), a.accId());
        assertEquals(admin.accommodationChoices(twoHotels.getId()).size(), 2, "internal callers pick among all");
    }

    /**
     * The naming rule for ANOTHER trip's stay in the room: the trip is named to someone internal on it and to
     * the hotel's operator; a manager of THIS trip alone reads "another organization's trip". Nobody but the
     * other trip's own board ever gets the guest's name.
     */
    @Test
    public void anotherTripInTheRoomIsNamedToInternalsAndOperatorsOnly() throws IOException {
        final Person mine = savedGuest("Yara");
        final Person theirs = savedGuest("Zed");
        final Trip ours = ownTrip("Ours as well", mine);
        final Trip other = ownTrip("Their named trip", theirs);
        final Stay stay = stay(true, ours);
        reserveIntoRoom(other, stay, theirs, stay.r101());
        final Person manager = savedGuest("Mgr");
        final PrivilegeCommands priv = new PrivilegeCommands();
        assertTrue(priv.savePrivilege(priv.getOrCreate(PrivilegeCommands.TRIP_MGR, ours.getId(), "mgr")
                .withNewPerson(manager.getId())));
        final Person keeper = savedGuest("Kai");
        LodgingFixtures.makeOperator(keeper, stay.accId());
        final LodgingCommands tripMgr = new LodgingCommands(() -> TestCallers.person(manager.getId()));
        final LodgingCommands operator = new LodgingCommands(() -> TestCallers.person(keeper.getId()));

        assertEquals(labelOfOtherTrip(admin, ours, stay), "Their named trip", "a site admin is internal everywhere");
        assertEquals(labelOfOtherTrip(operator, ours, stay), "Their named trip", "the hotel's operator too");
        assertEquals(labelOfOtherTrip(tripMgr, ours, stay), "another organization's trip",
                "internal on OUR trip only");
        assertFalse(operator.roomDetail(ours.getId(), stay.accId(), stay.r101(), null, null).toString()
                .contains("Zed"), "a count and dates, never a name");
    }

    private static String labelOfOtherTrip(final LodgingCommands as, final Trip ours, final Stay stay) {
        final RoomDetail detail = as.roomDetail(ours.getId(), stay.accId(), stay.r101(), null, null);
        assertEquals(detail.getOtherTrips().size(), 1);
        return detail.getOtherTrips().get(0).getTripLabel();
    }

    /** A lodging option on {@code onTrip} at the stay's hotel, and {@code who} reserved on it into the room. */
    private void reserveIntoRoom(final Trip onTrip, final Stay stay, final Person who, final String roomId) {
        final OfferForm offerForm = LodgingFixtures.offerForm(admin, stay.accId(),
                "Their room " + RandomData.genAlpha(4), CHECK_IN, CHECK_OUT);
        offerForm.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        offerForm.setNightlyPrice(90.0);
        final ReservationOffer offer = LodgingFixtures.saveOffer(admin, onTrip.getId(), offerForm);
        final ReservationForm res = admin.reservationFormFor(onTrip.getId(), null);
        res.setOfferId(offer.getId().getValue());
        res.setPersonIds(List.of(who.getId().getValue()));
        res.setStart(CHECK_IN);
        res.setEnd(CHECK_OUT);
        res.setRoomId(roomId);
        assertEquals(admin.createReservations(onTrip.getId(), res), 1);
    }

    /**
     * The itinerary is ordered by the date each row SHOWS. A late arriver's hotel row carries her own
     * check-in, days after the group's, so ordering by the event put the hotel above the flight that brought
     * her to it -- the dates read right and the sequence read wrong (reported 2026-09-07).
     */
    @Test
    public void aLateArriversItineraryIsOrderedByTheDatesItShows() throws IOException {
        final Person rey = savedGuest("Rey");
        final Trip own = Trip.builder().id(java.util.UUID.randomUUID().toString()).title("Late arriver trip")
                .startDate(CHECK_IN).endDate(CHECK_OUT.plusDays(2))
                .people(new ArrayList<>(List.of(rey.getId()))).build();
        own.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(own)));
        final Stay stay = stay(true, own);

        // Her flight lands the day after the group checks in, so it falls INSIDE the hotel event.
        final Trip saved = DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow();
        final String flightId = saved.addTripEvent(TripEvent.Type.FLIGHT, "Late flight", "",
                CHECK_IN.plusDays(1).minusHours(3), CHECK_IN.plusDays(1).minusHours(1));
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(saved)));
        final TripCommands trips = new TripCommands();
        assertTrue(trips.updateEventParticipants(DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow(),
                flightId, List.of(rey.getId()), List.of()));

        final ReservationForm late = admin.reservationFormFor(own.getId(), null);
        late.setOfferId(stay.offer().getId().getValue());
        late.setPersonIds(List.of(rey.getId().getValue()));
        late.setStart(CHECK_IN.plusDays(1));
        late.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(own.getId(), late), 1);

        final List<ItineraryRow> rows = admin.itineraryRowsFor(
                DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow(), rey.getId());
        assertEquals(rows.stream().map(ItineraryRow::getTitle).toList().indexOf("Late flight"), 0,
                "the flight that brought her comes first");
        final int hotel = rows.stream().map(ItineraryRow::getId).toList().indexOf(stay.eventId());
        assertEquals(hotel, 1, "the hotel follows, on HER check-in date rather than the group's");
        assertEquals(rows.get(hotel).getEffectiveStart(), CHECK_IN.plusDays(1));
        for (int i = 1; i < rows.size(); i++) {
            assertTrue(!rows.get(i).getEffectiveStart().isBefore(rows.get(i - 1).getEffectiveStart()),
                    "every row is on or after the one above it");
        }
    }

    @Test
    public void theRoomingListEscapesTheQuestionLabelAsWellAsTheAnswer() throws IOException {
        // The rooming list page renders this cell unescaped (for the <b> and <br /> built here), so the
        // label a trip editor typed must not be able to carry markup of its own.
        final Person pat = savedGuest("Pat");
        final Trip own = Trip.builder().id(java.util.UUID.randomUUID().toString()).title("Escaping trip")
                .startDate(CHECK_IN).endDate(CHECK_OUT.plusDays(2))
                .people(new ArrayList<>(List.of(pat.getId())))
                .regOptions(List.of(new RegistrationOption(1, "Diet & <img src=x onerror=alert(1)>", "", true)))
                .build();
        own.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(own)));
        final Registration reg = new Registration(own.getId(), pat.getId());
        reg.getOptions().put("1", "<i>None</i>");
        assertTrue(saveRegistration(reg));

        final List<RoomingRow> rows = admin.roomingList(own.getId());

        assertEquals(rows.size(), 1);
        assertEquals(rows.get(0).getAnswers(),
                "Diet &amp; &lt;img src=x onerror=alert(1)&gt; <b>&lt;i&gt;None&lt;/i&gt;</b><br />");
        assertEquals(rows.get(0).getAnswersText(), "Diet & <img src=x onerror=alert(1)> <i>None</i>\n",
                "the export file gets plain text: no entity, no tag added");
    }

    /**
     * Clicking a room with nobody selected asks who is in it. The answer has to carry the registration
     * answers and both kinds of room note, because that is the whole reason to ask mid-assignment.
     */
    @Test
    public void aRoomTellsYouWhoIsInItAndWhatTheyAskedFor() throws IOException {
        // Its OWN trip and people: this test houses somebody, and the shared trip's rooming list and bills
        // are asserted elsewhere (fixture side effects here are load-bearing).
        final Person pat = savedGuest("Pat");
        final Person quinn = savedGuest("Quinn");
        final Trip own = Trip.builder().id(java.util.UUID.randomUUID().toString()).title("Room dialog trip")
                .startDate(CHECK_IN).endDate(CHECK_OUT.plusDays(2))
                .people(new ArrayList<>(List.of(pat.getId(), quinn.getId())))
                .regOptions(List.of(new RegistrationOption(1, "Dietary needs", "", true),
                        new RegistrationOption(2, "Roommate request", "", true),
                        new RegistrationOption(3, "Join the trip?", "", true),
                        new RegistrationOption(4, "Shirt size", "", true)))
                .build();
        own.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(own)));
        final Stay stay = stay(true, own);
        final Registration reg = new Registration(own.getId(), pat.getId());
        reg.getOptions().put("1", "Vegetarian");
        reg.getOptions().put("2", "With Cy please");
        reg.getOptions().put("3", "Yes");
        assertTrue(saveRegistration(reg));

        final RoomForm room = admin.roomFormFor(stay.accId(), stay.r101());
        room.setNotes("Mountain view");
        room.setAdminNotes("Radiator bangs");
        assertTrue(admin.saveRoom(stay.accId(), room));

        final ReservationForm shared = admin.reservationFormFor(own.getId(), null);
        shared.setOfferId(stay.offer().getId().getValue());
        shared.setPersonIds(List.of(pat.getId().getValue(), quinn.getId().getValue()));
        shared.setShareOneRoom(true);
        shared.setStart(CHECK_IN);
        shared.setEnd(CHECK_OUT);
        shared.setRoomId(stay.r101());
        assertEquals(admin.createReservations(own.getId(), shared), 1);

        final RoomDetail detail = admin.roomDetail(own.getId(), stay.accId(), stay.r101(), null, null);
        assertEquals(detail.getRoomNumber(), "101");
        assertEquals(detail.getTypeName(), "Double");
        assertEquals(detail.getFloor(), "1");
        assertEquals(detail.getCount(), 2);
        assertEquals(detail.getMaxPeople(), 2);
        assertEquals(detail.getState(), "rs-full");
        assertEquals(detail.getNotes(), "Mountain view");
        assertEquals(detail.getAdminNotes(), "Radiator bangs", "the private note is for the person assigning");
        assertEquals(detail.getOccupants().size(), 2, "both people on the shared reservation");
        final PersonCard card = detail.getOccupants().stream()
                .filter(c -> c.getPersonId().equals(pat.getId().getValue())).findFirst().orElseThrow();
        assertEquals(List.copyOf(card.getAnswers().keySet()), List.of("Roommate request", "Dietary needs"),
                "the roommate request leads; a 'Join' question and an unanswered one never show");
        assertEquals(card.getAnswers().get("Roommate request"), "With Cy please");
        assertEquals(card.getStart(), CHECK_IN, "the card carries the stay, not the option's default");

        final RoomDetail empty = admin.roomDetail(own.getId(), stay.accId(), stay.r102(), null, null);
        assertEquals(empty.getState(), "rs-empty");
        assertTrue(empty.getOccupants().isEmpty());
        assertEquals(admin.roomDetail(own.getId(), stay.accId(), "nope", null, null).getRoomId(), null);
        assertEquals(admin.roomDetail(own.getId(), stay.accId(), " ", null, null).getRoomId(), null);
        assertEquals(admin.roomDetail(own.getId(), "nope", stay.r101(), null, null).getRoomId(), null);
        final LodgingCommands outsider = new LodgingCommands(() -> TestCallers.person(ada.getId()));
        assertEquals(outsider.roomDetail(own.getId(), stay.accId(), stay.r101(), null, null).getRoomId(), null,
                "a room is only visible to somebody who manages this trip's lodging");
    }

    /**
     * The board belongs to the HOTEL, not to one lodging option. Somebody waiting for a room shows up
     * whichever option pays for their stay -- scoping the column to the selected option hid them (a person
     * on "Double room" vanished when the toolbar was switched to "Single room") while the room grid went on
     * showing the whole hotel.
     */
    @Test
    public void theBoardIsTheHotelsNotOneOptions() throws IOException {
        final Person guest = savedGuest("Gita");
        final Trip own = ownTrip("Board trip", guest);
        final Stay stay = stay(true, own);
        final OfferForm second = admin.offerFormFor(own.getId(), null);
        second.setName("Single " + RandomData.genAlpha(4));
        second.setAccommodationId(stay.accId());
        second.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        second.setPricingModel("PER_PERSON");
        second.setNightlyPrice(70.0);
        second.setDefaultStart(CHECK_IN);
        second.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(own.getId(), second));
        final ReservationOffer single = admin.getOffers(own.getId()).stream()
                .filter(o -> o.getName().equals(second.getName())).findFirst().orElseThrow();

        final ReservationForm onDouble = admin.reservationFormFor(own.getId(), null);
        onDouble.setOfferId(stay.offer().getId().getValue());
        onDouble.setPersonIds(List.of(guest.getId().getValue()));
        onDouble.setStart(CHECK_IN);
        onDouble.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(own.getId(), onDouble), 1);

        final RoomBoard board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        assertTrue(board.getUnassigned().stream().anyMatch(c -> c.getPersonId().equals(guest.getId().getValue())),
                "a person waiting for a room is on the board whatever option pays for them");
        assertEquals(board.getAccommodationId(), stay.accId());
        // Both options are offered for a placement at this hotel, and the hotel is one board.
        assertEquals(admin.optionChoices(own.getId(), stay.accId()).size(), 2);
        assertTrue(admin.accommodationChoices(own.getId()).containsKey(stay.accId()));
        assertEquals(admin.defaultAccommodationId(own.getId()), admin.accommodationChoices(own.getId())
                .keySet().iterator().next());
        assertEquals(admin.optionChoices(own.getId(), "nope").size(), 0);

        // A placement names the option explicitly, and its stay follows that option. Somebody with no
        // stay yet, because an EXTRA stay deliberately starts with a blank range (the dates they already
        // hold are the ones it cannot have).
        final Person newcomer = savedGuest("Hana");
        final Trip roster = DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow();
        roster.getPeople().add(newcomer.getId());
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(roster)));
        final PlacementForm form = admin.placementFormFor(own.getId(), stay.accId(), newcomer.getId().getValue(),
                stay.r102());
        assertNull(form.getOfferId(), "two options: the dialog makes you choose");
        assertFalse(form.isAnotherStay(), "their first stay here");
        form.setOfferId(single.getId().getValue());
        admin.applyPlacementOption(own.getId(), form);
        assertEquals(form.getRange(), List.of(CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate()));
        assertTrue(admin.place(own.getId(), form).isAssigned());
        assertEquals(admin.activeReservationsFor(own.getId(), newcomer.getId()).stream()
                .filter(r -> r.getOfferId().equals(single.getId())).count(), 1L, "billed on the option chosen");
    }

    /** Switching hotels keeps the floor you were on when the new one has it, rather than dropping to the first. */
    @Test
    public void theFloorSurvivesAHotelSwitchWhenItExistsThere() {
        final Stay stay = stay(false);
        assertEquals(admin.bulkAddRooms(stay.accId(), "", 201, 202, "2", stay.typeId()), 2);
        assertEquals(admin.floorFor(stay.accId(), "2"), "2", "the floor you are on is kept");
        assertEquals(admin.floorFor(stay.accId(), "9"), "1", "a floor this hotel lacks falls back to its first");
        assertEquals(admin.floorFor(stay.accId(), ""), "1");
        assertEquals(admin.floorFor("nope", "1"), "", "no hotel, no floor");
    }

    /**
     * The board's Assigned list (2026-09-11): everyone in a room, with the room; a selected assigned card
     * dropped on another room is a MOVE and says so; the same room again is a no-op; and the placement
     * dialog can waive the single supplement the way the reservation dialog can.
     */
    @Test
    public void theAssignedListMovesPeopleAndAPlacementCanWaiveTheSupplement() {
        final Stay stay = stay(true);
        final PlacementForm form = admin.placementFormFor(trip.getId(), stay.accId(), bob.getId().getValue(),
                stay.r101());
        form.setWaiveSingleSupplement(true);
        assertTrue(admin.place(trip.getId(), form).isAssigned());
        // The class shares one trip, so bob may hold stays from other scenarios: this one is on THIS offer.
        final Reservation res = admin.activeReservationsFor(trip.getId(), bob.getId()).stream()
                .filter(r -> stay.offer().getId().equals(r.getOfferId())).findFirst().orElseThrow();
        assertTrue(res.isSupplementWaived(), "the placement dialog's concession lands on the reservation");

        RoomBoard board = admin.roomBoard(trip.getId(), stay.accId(), null, null);
        assertEquals(board.getAssigned().size(), 1, "one card per placed stay");
        assertEquals(board.getAssigned().get(0).getRoomLabel(), "101", "and the card names the room");
        assertEquals(board.getAssigned().get(0).getReservationId(), res.getId().getValue());
        assertTrue(board.getUnassigned().isEmpty(), "a placed person is not also waiting");

        final AssignOutcome same = admin.assignRoom(trip.getId(), res.getId().getValue(), stay.r101(), false,
                null, null);
        assertTrue(same.isAssigned(), "the room they are in is not a refusal");
        final AssignOutcome moved = admin.assignRoom(trip.getId(), res.getId().getValue(), stay.r102(), false,
                null, null);
        assertTrue(moved.isAssigned());
        assertTrue(moved.getMessage().contains("moved from room 101 to room 102"), moved.getMessage());
        board = admin.roomBoard(trip.getId(), stay.accId(), null, null);
        assertEquals(board.getAssigned().get(0).getRoomLabel(), "102", "the move shows on the list");
        assertEquals(admin.findReservation(trip.getId(), res.getId().getValue()).getRoomId(), stay.r102());
    }

    // ------------------------------------------------------------------ several stays for one person

    /**
     * Several stays are the point (leave and come back, change rooms part-way), but two at ONCE would bill
     * the same night twice. Nights, not instants: a stay ending on the 24th and one starting on the 24th
     * share a date and no night, which is exactly the room-switch shape.
     */
    @Test
    public void twoStaysOfOnePersonMayNotShareANight() throws IOException {
        final Person guest = savedGuest("Ilse");
        final Trip own = ownTrip("Overlap trip", guest);
        final Stay stay = stay(true, own);
        final OfferForm widen = admin.offerFormFor(own.getId(), stay.offer().getId().getValue());
        widen.setValidFrom(CHECK_IN.minusDays(10));
        widen.setValidUntil(CHECK_OUT.plusDays(10));
        widen.setMinNights(1);
        assertTrue(admin.saveOffer(own.getId(), widen));

        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        assertEquals(admin.createReservations(own.getId(),
                form(own, stay, guest, CHECK_IN.plusDays(1), CHECK_OUT.plusDays(1))), 0, "overlapping nights");
        assertEquals(admin.createReservations(own.getId(),
                form(own, stay, guest, CHECK_OUT, CHECK_OUT.plusDays(2))), 1,
                "the changeover day is shared, the night is not");
        assertEquals(admin.createReservations(own.getId(),
                form(own, stay, guest, CHECK_IN.minusDays(2), CHECK_IN)), 1, "arriving the night they check in");
        assertEquals(admin.activeReservationsFor(own.getId(), guest.getId()).size(), 3);

        // An EDIT may keep its own nights; it only collides with somebody ELSE's stay.
        final Reservation first = admin.activeReservationsFor(own.getId(), guest.getId()).stream()
                .filter(r -> CHECK_IN.equals(r.getStart())).findFirst().orElseThrow();
        final ReservationForm edit = admin.reservationFormFor(own.getId(), first.getId().getValue());
        edit.setNotes("unchanged dates");
        assertTrue(admin.updateReservation(own.getId(), edit), "a stay does not overlap itself");
        edit.setStart(CHECK_OUT);
        edit.setEnd(CHECK_OUT.plusDays(2));
        assertFalse(admin.updateReservation(own.getId(), edit), "moved onto their own other stay");
    }

    /** The placement dialog for a second stay: it says what they hold and offers no dates of its own. */
    @Test
    public void placingASecondStayStartsWithBlankDatesAndSaysWhy() throws IOException {
        final Person guest = savedGuest("Jules");
        final Trip own = ownTrip("Second stay trip", guest);
        final Stay stay = stay(true, own);
        final PlacementForm first = admin.placementFormFor(own.getId(), stay.accId(), guest.getId().getValue(),
                stay.r101());
        assertFalse(first.isAnotherStay());
        assertEquals(first.getRange(), List.of(CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate()));
        assertTrue(admin.place(own.getId(), first).isAssigned());

        final PlacementForm second = admin.placementFormFor(own.getId(), stay.accId(), guest.getId().getValue(),
                stay.r102());
        assertTrue(second.isAnotherStay(), "they already stay here");
        assertTrue(second.getRange().isEmpty(), "the dates they hold are the ones it cannot have");
        assertTrue(second.getExistingStays().contains("room 101"), second.getExistingStays());
        assertEquals(second.getArrivalTime(), CHECK_IN.toLocalTime(), "the option's times still apply");
    }

    /** The board numbers a person's cards, so two cards for one name never read as a duplicate. */
    @Test
    public void theBoardSaysWhichStayEachCardIs() throws IOException {
        final Person guest = savedGuest("Kirra");
        final Trip own = ownTrip("Stay count trip", guest);
        final Stay stay = stay(true, own);
        final OfferForm widen = admin.offerFormFor(own.getId(), stay.offer().getId().getValue());
        widen.setValidUntil(CHECK_OUT.plusDays(10));
        widen.setMinNights(1);
        assertTrue(admin.saveOffer(own.getId(), widen));
        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        assertEquals(admin.createReservations(own.getId(),
                form(own, stay, guest, CHECK_OUT.plusDays(2), CHECK_OUT.plusDays(4))), 1);

        final RoomBoard board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        assertEquals(board.getUnassigned().size(), 2);
        assertEquals(board.getUnassigned().get(0).getStayIndex(), 1);
        assertEquals(board.getUnassigned().get(0).getStayCount(), 2);
        assertEquals(board.getUnassigned().get(1).getStayIndex(), 2);
        assertNotEquals(board.getUnassigned().get(0).getReservationId(),
                board.getUnassigned().get(1).getReservationId(), "each card is its own stay");
        assertTrue(board.getNoReservation().isEmpty(), "a second stay is armed from their card, not this column");
    }

    /** A shared reservation is two people to move, so it is two cards, not one named after whoever sorts first. */
    @Test
    public void aSharedReservationPutsBothOccupantsOnTheBoard() throws IOException {
        final Person one = savedGuest("Lior");
        final Person two = savedGuest("Maya");
        final Trip own = ownTrip("Shared trip", one, two);
        final Stay stay = stay(true, own);
        final ReservationForm shared = admin.reservationFormFor(own.getId(), null);
        shared.setOfferId(stay.offer().getId().getValue());
        shared.setPersonIds(new ArrayList<>(List.of(one.getId().getValue(), two.getId().getValue())));
        shared.setShareOneRoom(true);
        assertEquals(admin.createReservations(own.getId(), shared), 1, "one reservation");
        final RoomBoard board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        assertEquals(board.getUnassigned().size(), 2, "two people to place");
        assertEquals(board.getUnassigned().get(0).getReservationId(),
                board.getUnassigned().get(1).getReservationId(), "on one reservation");
        assertEquals(board.getUnassigned().get(0).getStayCount(), 1, "one stay each, not two");
    }

    // ------------------------------------------------------------------ switching rooms part-way

    /** Rooming, not pricing: same option, same people, same nights, two rooms. */
    @Test
    public void switchingRoomsMidStayMakesTwoStaysOfOne() throws IOException {
        final Person guest = savedGuest("Nadia");
        final Trip own = ownTrip("Split trip", guest);
        final Stay stay = stay(true, own);
        final Reservation res = placed(own, stay, guest);

        final SplitForm form = admin.splitFormFor(own.getId(), res.getId().getValue());
        assertEquals(form.getRoomLabel(), "101");
        assertEquals(form.getMinDate(), CHECK_IN.toLocalDate().plusDays(1));
        assertEquals(form.getMaxDate(), CHECK_OUT.toLocalDate().minusDays(1));
        assertEquals(form.getDate(), form.getMinDate(), "defaults to the first night it could be");
        form.setDate(CHECK_IN.toLocalDate().plusDays(1));
        form.setRoomId(stay.r102());
        assertTrue(admin.splitStay(own.getId(), form).isAssigned());

        final List<Reservation> after = admin.activeReservationsFor(own.getId(), guest.getId());
        assertEquals(after.size(), 2);
        after.sort((a, b) -> a.getStart().compareTo(b.getStart()));
        assertEquals(after.get(0).getRoomId(), stay.r101());
        assertEquals(after.get(0).nights(), 1);
        assertEquals(after.get(1).getRoomId(), stay.r102());
        assertEquals(after.get(1).nights(), 2);
        assertEquals(after.get(0).nights() + after.get(1).nights(), 3, "no night lost or doubled");
        assertEquals(after.get(0).getOfferId(), after.get(1).getOfferId(), "the same option still pays");
        assertEquals(after.get(0).getEnd().toLocalTime(), CHECK_OUT.toLocalTime());
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        assertEquals(biller.billedByPerson(after.get(0)).get(guest.getId())
                + biller.billedByPerson(after.get(1)).get(guest.getId()), 3 * 12000L,
                "three nights at the room price, however they are split");
    }

    @Test
    public void aSplitRefusesADateOutsideTheStayOrASecondRoomThatIsBlocked() throws IOException {
        final Person guest = savedGuest("Omar");
        final Trip own = ownTrip("Split refusal trip", guest);
        final Stay stay = stay(true, own);
        final Reservation res = placed(own, stay, guest);

        final SplitForm edge = admin.splitFormFor(own.getId(), res.getId().getValue());
        edge.setDate(CHECK_IN.toLocalDate());
        assertFalse(admin.splitStay(own.getId(), edge).isAssigned(), "both halves need a night");
        edge.setDate(CHECK_OUT.toLocalDate());
        assertFalse(admin.splitStay(own.getId(), edge).isAssigned());
        edge.setDate(CHECK_IN.toLocalDate().plusDays(1));
        edge.setRoomId(stay.r101());
        assertFalse(admin.splitStay(own.getId(), edge).isAssigned(), "that is the room they are in");
        edge.setRoomId("not-a-room");
        assertFalse(admin.splitStay(own.getId(), edge).isAssigned());
        assertEquals(admin.activeReservationsFor(own.getId(), guest.getId()).size(), 1, "nothing was split");

        blockRoom(stay.accId(), stay.r102(), CHECK_IN.toLocalDate().plusDays(1), CHECK_OUT.toLocalDate());
        edge.setRoomId(stay.r102());
        final AssignOutcome blocked = admin.splitStay(own.getId(), edge);
        assertFalse(blocked.isAssigned());
        assertTrue(blocked.getMessage().contains("not available"), blocked.getMessage());
        assertEquals(admin.activeReservationsFor(own.getId(), guest.getId()).size(), 1);
        assertFalse(admin.splitStay(own.getId(), new SplitForm()).isAssigned());
        assertTrue(admin.splitFormFor(own.getId(), "nope").getReservationId() == null);
    }

    /** The hotel's own operator may move somebody between rooms: it changes where they sleep, not what they pay. */
    @Test
    public void aHotelOperatorMaySwitchRoomsButNotMintAStay() throws IOException {
        final Person guest = savedGuest("Pia");
        final Person keeper = savedGuest("Quinn");
        final Trip own = ownTrip("Manager split trip", guest);
        final Stay stay = stay(true, own);
        final Reservation res = placed(own, stay, guest);
        LodgingFixtures.makeOperator(keeper, stay.accId());

        final LodgingCommands staff = new LodgingCommands(() -> TestCallers.person(keeper.getId()));
        final SplitForm form = staff.splitFormFor(own.getId(), res.getId().getValue());
        assertEquals(form.getReservationId(), res.getId().getValue());
        form.setDate(CHECK_IN.toLocalDate().plusDays(1));
        form.setRoomId(stay.r102());
        assertTrue(staff.splitStay(own.getId(), form).isAssigned());
        assertEquals(staff.activeReservationsFor(own.getId(), guest.getId()).size(), 2);

        final PlacementForm place = new PlacementForm();
        place.setPersonId(guest.getId().getValue());
        place.setRoomId(stay.r101());
        place.setOfferId(stay.offer().getId().getValue());
        assertFalse(staff.place(own.getId(), place).isAssigned(), "minting a stay is choosing a price");
        final LodgingCommands stranger = new LodgingCommands(() -> TestCallers.person(Person.Id.newInstance()));
        assertFalse(stranger.splitStay(own.getId(), form).isAssigned());
        assertNull(stranger.splitFormFor(own.getId(), res.getId().getValue()).getReservationId());
    }

    // ------------------------------------------------------------------ the hotel's blocks on the board

    @Test
    public void aBlockedRoomRefusesEveryWayOfPuttingSomebodyInIt() throws IOException {
        final Person guest = savedGuest("Rhea");
        final Trip own = ownTrip("Blocked trip", guest);
        final Stay stay = stay(true, own);
        blockRoom(stay.accId(), stay.r101(), CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate());

        final ReservationForm withRoom = form(own, stay, guest, CHECK_IN, CHECK_OUT);
        withRoom.setRoomId(stay.r101());
        assertEquals(admin.createReservations(own.getId(), withRoom), 0, "refused, not warned");

        final PlacementForm place = admin.placementFormFor(own.getId(), stay.accId(), guest.getId().getValue(),
                stay.r101());
        place.setOfferId(stay.offer().getId().getValue());
        place.setForce(true);
        final AssignOutcome placed = admin.place(own.getId(), place);
        assertFalse(placed.isAssigned(), "force overrides capacity, never the hotel's own block");
        assertTrue(place.getProblem().contains("not available"), place.getProblem());

        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        final Reservation res = admin.activeReservationsFor(own.getId(), guest.getId()).get(0);
        final AssignOutcome assigned = admin.assignRoom(own.getId(), res.getId().getValue(), stay.r101(), true,
                null, null);
        assertFalse(assigned.isAssigned());
        assertFalse(assigned.isOverCapacity(), "a block is a refusal, so there is nothing to confirm");
        assertTrue(assigned.getMessage().contains("Room 101"), assigned.getMessage());

        final ReservationForm moveOnto = admin.reservationFormFor(own.getId(), res.getId().getValue());
        moveOnto.setRoomId(stay.r101());
        assertFalse(admin.updateReservation(own.getId(), moveOnto));
        assertTrue(admin.assignRoom(own.getId(), res.getId().getValue(), stay.r102(), false, null, null)
                .isAssigned(), "the room beside it is free");
    }

    @Test
    public void theBoardShowsABlockedRoomAndTheDialogLetsItBeLifted() throws IOException {
        final Person guest = savedGuest("Silas");
        final Trip own = ownTrip("Block board trip", guest);
        final Stay stay = stay(true, own);
        blockRoom(stay.accId(), stay.r101(), CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate());

        final RoomBoard board = admin.roomBoard(own.getId(), stay.accId(), null, null);
        final RoomCell cell = board.getRooms().get(0);
        assertTrue(cell.isBlocked());
        assertEquals(cell.getState(), "rs-blocked", "not empty: it is not ours to fill");
        assertEquals(cell.getBlockedNights(), 3);
        assertTrue(cell.getBlockLabel().contains("another group"), cell.getBlockLabel());
        assertEquals(board.getRooms().get(1).getState(), "rs-empty");

        final RoomDetail detail = admin.roomDetail(own.getId(), stay.accId(), stay.r101(), null, null);
        assertEquals(detail.getBlocks().size(), 1);
        assertEquals(detail.getBlocks().get(0).getNights(), 3);
        assertEquals(detail.getState(), "rs-blocked");

        final HotelCommands hotel = new HotelCommands(TestCallers::siteAdmin);
        assertTrue(hotel.deleteBlock(stay.accId(), detail.getBlocks().get(0).getId()));
        assertEquals(admin.roomBoard(own.getId(), stay.accId(), null, null).getRooms().get(0).getState(),
                "rs-empty");
        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        final Reservation res = admin.activeReservationsFor(own.getId(), guest.getId()).get(0);
        assertTrue(admin.assignRoom(own.getId(), res.getId().getValue(), stay.r101(), false, null, null)
                .isAssigned(), "the room is ours again");
    }

    /** A room both blocked and slept in reads as over: somebody has to move, which is the same urgency. */
    @Test
    public void aRoomBothBlockedAndSleptInReadsAsAClash() throws IOException {
        final Person guest = savedGuest("Tova");
        final Trip own = ownTrip("Clash board trip", guest);
        final Stay stay = stay(true, own);
        final Reservation res = placed(own, stay, guest);
        blockRoom(stay.accId(), stay.r101(), CHECK_IN.toLocalDate(), CHECK_OUT.toLocalDate());
        assertEquals(admin.roomBoard(own.getId(), stay.accId(), null, null).getRooms().get(0).getState(),
                "rs-over", "the block landed on somebody who is already in it");
    }

    /**
     * Two trips share one hotel. The other trip's people fill the room and count against its capacity, but
     * this board never learns their names -- their guest list belongs to their trip.
     */
    @Test
    public void anotherTripsGuestsFillTheRoomWithoutBeingNamed() throws IOException {
        final Person mine = savedGuest("Uma");
        final Person theirs = savedGuest("Viktor");
        final Trip ours = ownTrip("Ours", mine);
        final Trip other = ownTrip("Theirs", theirs);
        final Stay stay = stay(true, ours);
        final OfferForm otherOffer = new OfferForm();
        otherOffer.setName("Their room");
        otherOffer.setAccommodationId(stay.accId());
        otherOffer.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        otherOffer.setTripEventId(OfferForm.NEW_EVENT);
        otherOffer.setPricingModel("PER_ROOM");
        otherOffer.setNightlyPrice(90.0);
        otherOffer.setDefaultStart(CHECK_IN);
        otherOffer.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(other.getId(), otherOffer));
        final ReservationOffer theirOffer = admin.getOffers(other.getId()).stream()
                .filter(o -> o.getName().equals("Their room")).findFirst().orElseThrow();
        final ReservationForm theirRes = admin.reservationFormFor(other.getId(), null);
        theirRes.setOfferId(theirOffer.getId().getValue());
        theirRes.setPersonIds(List.of(theirs.getId().getValue()));
        theirRes.setStart(CHECK_IN);
        theirRes.setEnd(CHECK_OUT);
        theirRes.setRoomId(stay.r101());
        assertEquals(admin.createReservations(other.getId(), theirRes), 1);

        final RoomCell cell = admin.roomBoard(ours.getId(), stay.accId(), null, null).getRooms().get(0);
        assertEquals(cell.getCount(), 1, "their guest occupies the room");
        assertEquals(cell.getOtherTripPeople(), 1);
        assertTrue(cell.getOccupants().isEmpty(), "no chip: they are not ours to move");
        assertEquals(cell.getState(), "rs-partial");

        final RoomDetail detail = admin.roomDetail(ours.getId(), stay.accId(), stay.r101(), null, null);
        assertEquals(detail.getOtherTrips().size(), 1);
        assertEquals(detail.getOtherTrips().get(0).getPeople(), 1);
        assertTrue(detail.getOccupants().isEmpty());
        assertFalse(detail.toString().contains("Viktor"), "a count and dates, never a name");

        // 101 sleeps 2 and one bed is theirs, so a second of ours is fine and a third is over.
        assertEquals(admin.createReservations(ours.getId(), form(ours, stay, mine, CHECK_IN, CHECK_OUT)), 1);
        final Reservation res = admin.activeReservationsFor(ours.getId(), mine.getId()).get(0);
        assertTrue(admin.assignRoom(ours.getId(), res.getId().getValue(), stay.r101(), false, null, null)
                .isAssigned());
        assertEquals(admin.roomBoard(ours.getId(), stay.accId(), null, null).getRooms().get(0).getCount(), 2);
        final Person third = savedGuest("Wren");
        final Trip roster = DAO.getInstance().getTrip(ours.getId(), Cached.NO).orElseThrow();
        roster.getPeople().add(third.getId());
        assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(roster)));
        assertEquals(admin.createReservations(ours.getId(), form(ours, stay, third, CHECK_IN, CHECK_OUT)), 1);
        final Reservation thirdRes = admin.activeReservationsFor(ours.getId(), third.getId()).get(0);
        final AssignOutcome over = admin.assignRoom(ours.getId(), thirdRes.getId().getValue(), stay.r101(),
                false, null, null);
        assertFalse(over.isAssigned());
        assertTrue(over.isOverCapacity(), "the other trip's guest counts toward the room's maximum");
    }

    // ------------------------------------------------------------------ the itinerary, one row per stay

    /**
     * Leave and come back: two rows in date order, not one row spanning the gap. What the EVENT says (its
     * notes, the per-person note the manager edits) belongs to the first row only.
     */
    @Test
    public void aLeaveAndReturnIsTwoItineraryRowsInDateOrder() throws IOException {
        final Person guest = savedGuest("Xan");
        final Trip own = ownTrip("Return trip", guest);
        final Stay stay = stay(true, own);
        final OfferForm widen = admin.offerFormFor(own.getId(), stay.offer().getId().getValue());
        widen.setValidUntil(CHECK_OUT.plusDays(10));
        widen.setMinNights(1);
        assertTrue(admin.saveOffer(own.getId(), widen));
        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        assertEquals(admin.createReservations(own.getId(),
                form(own, stay, guest, CHECK_OUT.plusDays(2), CHECK_OUT.plusDays(3))), 1);
        for (final Reservation res : admin.activeReservationsFor(own.getId(), guest.getId())) {
            final String room = CHECK_IN.equals(res.getStart()) ? stay.r101() : stay.r102();
            assertTrue(admin.assignRoom(own.getId(), res.getId().getValue(), room, false, null, null)
                    .isAssigned());
        }
        final Trip saved = DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow();
        final List<ItineraryRow> rows = admin.itineraryRowsFor(saved, guest.getId());
        final List<ItineraryRow> stays = rows.stream().filter(ItineraryRow::isLodging).toList();
        assertEquals(stays.size(), 2, "one row per stay");
        assertEquals(stays.get(0).getEffectiveStart(), CHECK_IN);
        assertEquals(stays.get(0).getNights(), 3);
        assertEquals(stays.get(0).getRoomLabel(), "101");
        assertEquals(stays.get(0).getStayIndex(), 1);
        assertEquals(stays.get(0).getStayCount(), 2);
        assertTrue(stays.get(0).isFirstStay());
        assertEquals(stays.get(1).getEffectiveStart(), CHECK_OUT.plusDays(2));
        assertEquals(stays.get(1).getNights(), 1, "the nights away are not counted");
        assertEquals(stays.get(1).getRoomLabel(), "102");
        assertEquals(stays.get(1).getStayIndex(), 2);
        assertFalse(stays.get(1).isFirstStay(), "the event's own notes render once");
        assertNotEquals(stays.get(0).getReservationId(), stays.get(1).getReservationId());
        assertEquals(stays.get(0).getId(), stays.get(1).getId(), "the same event, so the note editor agrees");
        assertTrue(rows.stream().allMatch(r -> r.isLodging() || r.isFirstStay()), "plain rows are first rows");
    }

    // ------------------------------------------------------------------ 2026-10-25 round: price vs cost, concessions

    /**
     * An option saved with {@code priceKnown} off "needs participant pricing": the Offers tab says so, the stay
     * menus leave it out, and a reservation on it is refused with the reason on the form. Once priced it takes
     * stays, and from then on it cannot be un-priced while any of them is active.
     */
    @Test
    public void anUnpricedOptionTakesNoStaysUntilItIsPricedAndKeepsItsPriceWhileTheyStand() throws IOException {
        final Person guest = savedGuest("Uma");
        final Trip own = ownTrip("Unpriced trip", guest);
        final Stay hotel = stay(false);
        final OfferForm form = admin.offerFormFor(own.getId(), null);
        form.setName("Hotel goes first");
        form.setAccommodationId(hotel.accId());
        form.setRoomTypeIds(new ArrayList<>(List.of(hotel.typeId())));
        form.setTripEventId(OfferForm.NEW_EVENT);
        form.setPriceKnown(false);
        form.setDefaultStart(CHECK_IN);
        form.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(own.getId(), form));
        final ReservationOffer offer = admin.getOffers(own.getId()).get(0);
        assertFalse(offer.isPriced());
        final LodgingViews.OfferRow row = admin.offerRows(own.getId()).get(0);
        assertTrue(row.isNeedsPricing());
        assertEquals(row.getPricing(), "needs participant pricing");
        assertEquals(row.getCost(), "not set");
        assertTrue(admin.pricedOffers(own.getId()).isEmpty(), "the stay menus leave it out");
        assertEquals(admin.getOffers(own.getId()).size(), 1, "...while the Offers tab lists it");
        assertTrue(admin.optionChoices(own.getId(), hotel.accId()).isEmpty());
        assertEquals(admin.defaultOfferId(own.getId()), "");

        final ReservationForm res = admin.reservationFormFor(own.getId(), null);
        res.setOfferId(offer.getId().getValue());
        res.setPersonIds(List.of(guest.getId().getValue()));
        res.setStart(CHECK_IN);
        res.setEnd(CHECK_OUT);
        assertEquals(admin.createReservations(own.getId(), res), 0, "no participant price, no stay");
        assertTrue(res.getProblem().contains("has no participant price yet"), res.getProblem());

        final OfferForm price = admin.offerFormFor(own.getId(), offer.getId().getValue());
        assertFalse(price.isPriceKnown(), "the form reads the flag back");
        price.setPriceKnown(true);
        price.setNightlyPrice(80.0);
        assertTrue(admin.saveOffer(own.getId(), price));
        assertEquals(admin.findOffer(own.getId(), offer.getId().getValue()).getNightlyPriceCents(), 8000L);
        assertEquals(admin.pricedOffers(own.getId()).size(), 1);
        assertEquals(admin.defaultOfferId(own.getId()), offer.getId().getValue());
        assertEquals(admin.createReservations(own.getId(), res), 1);

        final OfferForm unprice = admin.offerFormFor(own.getId(), offer.getId().getValue());
        unprice.setPriceKnown(false);
        assertFalse(admin.saveOffer(own.getId(), unprice), "an active stay keeps the price");
        assertTrue(unprice.getProblem().contains("cannot lose its participant price"), unprice.getProblem());
        assertTrue(admin.findOffer(own.getId(), offer.getId().getValue()).isPriced());
        assertTrue(admin.cancelReservation(own.getId(), reservationOf(own, guest, offer.getId().getValue()).getId()
                .getValue(), false, null, null));
        assertTrue(admin.saveOffer(own.getId(), unprice), "...and lets go of it once no stay is active");
        assertFalse(admin.findOffer(own.getId(), offer.getId().getValue()).isPriced());
    }

    /**
     * The hotel row records the trips with an option there (so its operator finds a trip before anyone is
     * booked): the first save writes the trip id, a second option adds nothing, and the trip leaves the record
     * only when its LAST option at that hotel is deleted. A hotel of another trip is untouched.
     */
    @Test
    public void savingAnOptionRecordsTheTripOnTheHotelAndDeletingTheLastOneForgetsIt() throws IOException {
        final Trip own = ownTrip("Hotel record trip", savedGuest("Rec"));
        final Stay stay = stay(true, own);
        assertEquals(admin.findAccommodation(stay.accId()).getTripIds(), List.of(own.getId()));

        final OfferForm second = new OfferForm();
        second.setName("Second option");
        second.setAccommodationId(stay.accId());
        second.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        second.setTripEventId(stay.eventId());
        second.setNightlyPrice(90.0);
        second.setDefaultStart(CHECK_IN);
        second.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(own.getId(), second));
        assertEquals(admin.findAccommodation(stay.accId()).getTripIds(), List.of(own.getId()), "recorded once");
        final ReservationOffer secondOffer = admin.getOffers(own.getId()).stream()
                .filter(o -> "Second option".equals(o.getName())).findFirst().orElseThrow();

        assertTrue(admin.deleteOffer(own.getId(), secondOffer.getId().getValue()));
        assertTrue(admin.findAccommodation(stay.accId()).usedByTrip(own.getId()), "one option still names it");
        assertTrue(admin.deleteOffer(own.getId(), stay.offer().getId().getValue()));
        assertFalse(admin.findAccommodation(stay.accId()).usedByTrip(own.getId()), "the last one is gone");
        assertTrue(admin.findAccommodation(stay.accId()).usedBy(Organization.Id.from(orgId)),
                "the organization's use is history and stays");
    }

    /**
     * The hotel's cost is not the participant's price: stating or changing it leaves the ledger alone and runs
     * no recompute, where a price change recomputes every stay on the option.
     */
    @Test
    public void aCostEditLeavesTheBillsAloneWhereAPriceEditRecomputesThem() throws IOException {
        final Person guest = savedGuest("Vero");
        final Trip own = ownTrip("Cost edit trip", guest);
        final Stay stay = stay(true, own);
        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        final Reservation res = reservationOf(own, guest, stay.offer().getId().getValue());
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 3 * 12000L));
        final Transaction before = DAO.getInstance()
                .getTransaction(guest.getId(), LodgingBiller.billTxId(res.getId(), guest.getId()), Cached.NO)
                .orElseThrow();
        final RecordingAudit audit = new RecordingAudit();
        final LodgingCommands audited = LodgingFixtures.auditedLodging(audit);

        final OfferForm cost = audited.offerFormFor(own.getId(), stay.offer().getId().getValue());
        assertFalse(cost.isCostKnown(), "a fresh option has no stated cost");
        cost.setCostKnown(true);
        cost.setCostPricingModel("PER_PERSON");
        cost.setCostNightlyPrice(50.0);
        cost.setCostSupplement(5.0);
        cost.setCostPerNight(true);
        cost.getCostPerNightRates().put("2027-09-22", "60");
        cost.getCostExtras().add(new LodgingViews.CostExtraForm("City tax", "PER_PERSON_NIGHT", 1.5));
        cost.getCostExtras().add(new LodgingViews.CostExtraForm("Coupon", "FIXED", -20.0));
        cost.getCostExtras().add(new LodgingViews.CostExtraForm(null, "FIXED", null));
        assertTrue(audited.saveOffer(own.getId(), cost));
        final ReservationOffer costed = admin.findOffer(own.getId(), stay.offer().getId().getValue());
        assertTrue(costed.getCost().isPerPerson());
        assertEquals(costed.getCost().getNightlyCents(), 5000L);
        assertEquals(costed.getCost().nightlyCents(java.time.LocalDate.of(2027, 9, 22)), 6000L);
        assertEquals(costed.getCost().getSingleSupplementCents(), 500L);
        assertEquals(costed.getCostExtras().size(), 2, "the blank spare row is dropped");
        assertEquals(costed.getCostExtras().get(1).getAmountCents(), -2000L, "a coupon keeps its sign");
        assertEquals(costed.getNightlyPriceCents(), 12000L, "the price did not move");
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 3 * 12000L), "the ledger did not move");
        final Transaction after = DAO.getInstance()
                .getTransaction(guest.getId(), LodgingBiller.billTxId(res.getId(), guest.getId()), Cached.NO)
                .orElseThrow();
        assertEquals(after.getNote(), before.getNote());
        assertFalse(audit.recomputed(), "no recompute ran: " + audit.lines());
        assertTrue(audit.lines().stream().anyMatch(line -> line.startsWith("Saved lodging option")));
        final OfferForm back = admin.offerFormFor(own.getId(), stay.offer().getId().getValue());
        assertTrue(back.isCostKnown());
        assertEquals(back.getCostNightlyPrice(), 50.0);
        assertEquals(back.getCostPerNightRates().get("2027-09-22"), "60.00");
        assertEquals(back.getCostExtras().get(0).getLabel(), "City tax");
        assertEquals(back.getCostExtras().get(1).getAmount(), -20.0);
        assertEquals(admin.offerRows(own.getId()).get(0).getCost(), "varies by night per person, +$5.00 single");
        assertEquals(admin.offerRows(own.getId()).get(0).getCostExtras(),
                List.of("+$1.50/night per person (City tax)", "Coupon: -$20.00 once"), "the extras sit under the rate");

        audit.lines().clear();
        back.setNightlyPrice(100.0);
        assertTrue(audited.saveOffer(own.getId(), back));
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 3 * 10000L), "a price edit recomputes");
        assertTrue(audit.recomputed(), audit.lines().toString());

        // Garbage on either side is refused with the reason on the form.
        back.setCostNightlyPrice(-1.0);
        assertFalse(admin.saveOffer(own.getId(), back));
        assertEquals(back.getProblem(), "The nightly cost cannot be negative.");
        back.setCostNightlyPrice(50.0);
        back.getCostPerNightRates().put("2027-09-23", "lots");
        assertFalse(admin.saveOffer(own.getId(), back));
        assertEquals(back.getProblem(), "'lots' is not a cost (for 2027-09-23).");
        back.getCostPerNightRates().remove("2027-09-23");
        back.getCostExtras().add(new LodgingViews.CostExtraForm("Fee", "PER_STAY", null));
        assertFalse(admin.saveOffer(own.getId(), back));
        assertEquals(back.getProblem(), "'Fee' needs an amount.");
        back.getCostExtras().get(2).setAmount(3.0);
        back.getCostExtras().get(2).setBasis("PER_WHATEVER");
        assertFalse(admin.saveOffer(own.getId(), back));
        assertEquals(back.getProblem(), "'Fee' has an unknown basis.");
        back.getCostExtras().remove(2);
        back.setCostKnown(false);
        assertTrue(admin.saveOffer(own.getId(), back));
        assertNull(admin.findOffer(own.getId(), stay.offer().getId().getValue()).getCost(), "costKnown off clears it");
    }

    /**
     * An option's hotel cost is the trip's own lodging admins' alone (owner decision 2026-10-26, reversing 10-25):
     * a Hotel Operator states the hotel's cost in its rate plans, so the cost dialog comes back blank for them
     * and a save is refused, even at their own hotel. They may still discount a stay there ({@code canSetCost}).
     * The trip's admin sets the cost through the same dialog, which has no price field and recomputes nothing.
     */
    @Test
    public void onlyTheTripSetsAnOptionsCostNeverTheOperator() throws IOException {
        final Person guest = savedGuest("Wes");
        final Trip own = ownTrip("Operator cost trip", guest);
        final Stay a = stay(true, own);
        final Stay b = stay(true, own);
        assertEquals(admin.createReservations(own.getId(), form(own, a, guest, CHECK_IN, CHECK_OUT)), 1);
        final Reservation res = reservationOf(own, guest, a.offer().getId().getValue());
        final Person keeper = savedGuest("Xin");
        LodgingFixtures.makeOperator(keeper, a.accId());
        final LodgingCommands operator = new LodgingCommands(() -> TestCallers.person(keeper.getId()));
        assertTrue(operator.canSetCost(own.getId(), a.accId()), "a stay's cost discount at their hotel");
        assertFalse(operator.canSetCost(own.getId(), b.accId()));
        assertNull(operator.offerCostFormFor(own.getId(), a.offer().getId().getValue()).getOfferId(),
                "the option's cost dialog comes back blank, even at their own hotel");

        final LodgingViews.OfferCostForm form = admin.offerCostFormFor(own.getId(), a.offer().getId().getValue());
        assertEquals(form.getOfferId(), a.offer().getId().getValue());
        assertEquals(form.getOfferName(), a.offer().getName());
        assertFalse(form.isCostKnown());
        form.setCostKnown(true);
        form.setCostNightlyPrice(70.0);
        assertFalse(operator.setOfferCost(form), "an operator's save is refused");
        assertTrue(form.getProblem().startsWith("Not allowed"), form.getProblem());
        assertTrue(form.getProblem().contains("rate plans"), "and says where the hotel's cost goes instead");
        assertNull(admin.findOffer(own.getId(), a.offer().getId().getValue()).getCost());

        admin.addCostExtra(form);
        form.getCostExtras().get(0).setLabel("City tax");
        form.getCostExtras().get(0).setAmount(12.0);
        admin.addCostExtra(form);
        admin.removeCostExtra(form, 1);
        admin.removeCostExtra(form, 7);
        assertEquals(form.getCostExtras().size(), 1);
        assertTrue(admin.setOfferCost(form));
        final ReservationOffer costed = admin.findOffer(own.getId(), a.offer().getId().getValue());
        assertEquals(costed.getCost().getNightlyCents(), 7000L);
        assertEquals(costed.getCostExtras().get(0).getLabel(), "City tax");
        assertEquals(costed.getNightlyPriceCents(), 12000L, "no price field exists on the cost form");
        assertEquals(new LodgingBiller(new TransactionsCommands()).billedByPerson(res),
                Map.of(guest.getId(), 3 * 12000L), "a cost is not a bill");
        assertEquals(admin.offerRows(own.getId()).stream().filter(r -> r.getId().equals(costed.getId().getValue()))
                .findFirst().orElseThrow().getCost(), "$70.00/night per room");
        form.setCostNightlyPrice(-5.0);
        assertFalse(admin.setOfferCost(form));
        assertEquals(form.getProblem(), "The nightly cost cannot be negative.");
        form.setCostNightlyPrice(70.0);
        form.setCostKnown(false);
        assertTrue(admin.setOfferCost(form));
        assertNull(admin.findOffer(own.getId(), a.offer().getId().getValue()).getCost(), "costKnown off clears it");
    }

    /**
     * Concessions per side: a PRICE concession rewrites the stay's bill row in place with its label (and
     * "complimentary" removes the row), a COST concession leaves the bills alone, the preview says what the
     * new total would be, and each side has its own gate -- the operator records the hotel's, never the trip's.
     */
    @Test
    public void concessionsShrinkTheBillOnThePriceSideAndNothingOnTheCostSide() throws IOException {
        final Person guest = savedGuest("Yul");
        final Trip own = ownTrip("Concession trip", guest);
        final Stay stay = stay(true, own);
        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        final Reservation res = reservationOf(own, guest, stay.offer().getId().getValue());
        final String resId = res.getId().getValue();
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        final String txId = LodgingBiller.billTxId(res.getId(), guest.getId());
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 36000L));
        final String plainNote = noteOf(guest, txId);

        // The cost side: the hotel forgave us $30; the participant still owes the whole stay.
        final ConcessionForm cost = admin.concessionFormFor(own.getId(), resId, "cost");
        assertEquals(cost.getSide(), "COST");
        assertEquals(cost.getKind(), "");
        assertEquals(cost.getCurrent(), "");
        assertEquals(cost.getPreview(), "Hotel cost is not set for this option.", "nothing to discount from yet");
        assertTrue(cost.getOccupants().startsWith("Yul"), cost.getOccupants());
        cost.setKind("TOTAL");
        cost.setAmount(30.0);
        cost.setReason("comped by the manager");
        assertEquals(admin.concessionPreview(cost), "Hotel cost is not set for this option.");
        final LodgingViews.OfferCostForm hotelCost = admin.offerCostFormFor(own.getId(),
                stay.offer().getId().getValue());
        hotelCost.setCostKnown(true);
        hotelCost.setCostNightlyPrice(100.0);
        assertTrue(admin.setOfferCost(hotelCost));
        assertEquals(admin.concessionPreview(cost), "Hotel cost for this stay: $300.00 -> $270.00",
                "before and after, on the hotel's side");
        assertEquals(cost.getPreview(), "Hotel cost for this stay: $300.00 -> $270.00");
        assertTrue(admin.setConcession(cost));
        assertEquals(cost.getCurrent(), "$30.00 discount");
        assertEquals(cost.getPreview(), "Hotel cost for this stay: $270.00 -> $270.00", "granted: before = after");
        assertEquals(admin.concessionFormFor(own.getId(), resId, "COST").getPreview(),
                "Hotel cost for this stay: $270.00 -> $270.00");
        assertEquals(admin.findReservation(own.getId(), resId).getCostConcession().getAmountCents(), 3000L);
        assertEquals(admin.findReservation(own.getId(), resId).getCostConcession().getBy(), TestCallers.SITE_ADMIN_ID);
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 36000L), "a cost concession is not a bill");
        assertEquals(noteOf(guest, txId), plainNote);
        assertEquals(admin.reservationRows(own.getId(), false).get(0).getCostConcession(), "$30.00 discount");
        assertNull(admin.reservationRows(own.getId(), false).get(0).getPriceConcession());
        assertEquals(admin.reservationRows(own.getId(), false).get(0).getOccupantNames(),
                guest.getPreferredName() + " " + guest.getLast(), "the Reservations tab's names column");

        // The price side: 10% off is previewed, then written into the bill row with its label.
        final ConcessionForm price = admin.concessionFormFor(own.getId(), resId, "PRICE");
        assertEquals(price.getPreview(), "$360.00", "the current total before anything is granted");
        price.setKind("PERCENT");
        price.setAmount(10.0);
        assertEquals(admin.concessionPreview(price), "$324.00");
        assertEquals(price.getPreview(), "$324.00", "the ajax command writes the form's preview");
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 36000L), "a preview writes nothing");
        price.setReason("early bird");
        assertTrue(admin.setConcession(price));
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 32400L));
        assertEquals(noteOf(guest, txId), plainNote + ", 10% discount", "the label, never the reason");
        assertEquals(admin.reservationRows(own.getId(), false).get(0).getPriceConcession(), "10% discount");
        final ConcessionForm again = admin.concessionFormFor(own.getId(), resId, "PRICE");
        assertEquals(again.getKind(), "PERCENT");
        assertEquals(again.getAmount(), 10.0);
        assertEquals(again.getReason(), "early bird");
        assertEquals(again.getCurrent(), "10% discount");
        assertEquals(again.getPreview(), "$324.00");

        price.setKind("COMPLIMENTARY");
        assertEquals(admin.concessionPreview(price), "$0.00");
        assertTrue(admin.setConcession(price));
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 0L), "complimentary = no row");
        assertTrue(DAO.getInstance().getTransaction(guest.getId(), txId, Cached.NO).isEmpty());
        final ConcessionForm free = admin.concessionFormFor(own.getId(), resId, "PRICE");
        assertEquals(free.getCurrent(), "complimentary");
        assertNull(free.getAmount(), "a free stay has no amount to edit");
        assertEquals(free.getPreview(), "$0.00");
        price.setKind("");
        assertTrue(admin.setConcession(price), "kind \"\" clears");
        assertNull(admin.findReservation(own.getId(), resId).getPriceConcession());
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 36000L), "...and the plain bill is back");
        assertEquals(noteOf(guest, txId), plainNote);

        // Validation, with the reason on the form.
        price.setKind("PERCENT");
        price.setAmount(150.0);
        assertFalse(admin.setConcession(price));
        assertEquals(price.getProblem(), "A percentage must be between 0 and 100.");
        assertEquals(admin.concessionPreview(price), "", "a refused form previews nothing");
        price.setKind("PER_NIGHT");
        price.setAmount(null);
        assertFalse(admin.setConcession(price));
        assertEquals(price.getProblem(), "A per-night discount needs an amount.");
        price.setAmount(-1.0);
        assertFalse(admin.setConcession(price));
        assertEquals(price.getProblem(), "The amount cannot be negative.");
        price.setKind("BOGUS");
        assertFalse(admin.setConcession(price));
        assertEquals(price.getProblem(), "Choose a concession kind.");
        price.setKind("PER_NIGHT");
        price.setAmount(5.0);
        assertEquals(admin.concessionPreview(price), "$345.00", "$5 x 3 nights");
        assertFalse(admin.setConcession(null));
        price.setReservationId("gone");
        assertFalse(admin.setConcession(price));
        assertEquals(admin.concessionPreview(price), "");
        assertNotNull(admin.concessionFormFor(own.getId(), "gone", "PRICE").getProblem());

        // Gates per side: the hotel's operator records the cost side alone; a stranger neither.
        final Person keeper = savedGuest("Zoe");
        LodgingFixtures.makeOperator(keeper, stay.accId());
        final LodgingCommands operator = new LodgingCommands(() -> TestCallers.person(keeper.getId()));
        final ConcessionForm theirs = operator.concessionFormFor(own.getId(), resId, "COST");
        assertNull(theirs.getProblem());
        theirs.setKind("PER_NIGHT");
        theirs.setAmount(5.0);
        assertTrue(operator.setConcession(theirs));
        assertEquals(admin.findReservation(own.getId(), resId).getCostConcession().label(), "$5.00/night discount");
        assertEquals(operator.concessionFormFor(own.getId(), resId, "COST").getAmount(), 5.0, "read back in dollars");
        final ConcessionForm notTheirs = operator.concessionFormFor(own.getId(), resId, "PRICE");
        assertTrue(notTheirs.getProblem().startsWith("Not allowed"), notTheirs.getProblem());
        assertNull(notTheirs.getOccupants(), "nothing of the price side is filled in for them");
        notTheirs.setKind("COMPLIMENTARY");
        assertFalse(operator.setConcession(notTheirs));
        assertNull(admin.findReservation(own.getId(), resId).getPriceConcession());
        final LodgingCommands stranger = new LodgingCommands(() -> TestCallers.person(ada.getId()));
        final ConcessionForm nobody = stranger.concessionFormFor(own.getId(), resId, "COST");
        assertTrue(nobody.getProblem().startsWith("Not allowed"), nobody.getProblem());
        nobody.setKind("COMPLIMENTARY");
        assertFalse(stranger.setConcession(nobody));
    }

    // ------------------------------------------------------------------ 2026-10-26 round: one option per room

    /**
     * Owner decision 2026-10-26: a room's nights are priced under ONE lodging option. A stay under another option
     * is refused from every path that puts somebody in a room, with no override -- unlike capacity -- and the
     * board's outcome says so ({@code refused}) so the page can open a dialog rather than growl under one.
     */
    @Test
    public void aRoomPricedUnderOneOptionRefusesASecondOptionEveryWay() throws IOException {
        final Person first = savedGuest("Ines");
        final Person second = savedGuest("Jon");
        final Person third = savedGuest("Kai");
        final Person fourth = savedGuest("Lea");
        final Trip own = ownTrip("One option per room", first, second, third, fourth);
        final Stay stay = stay(true, own);
        final ReservationOffer other = otherOption(own, stay, "PER_PERSON", 70.0);
        final ReservationForm anchor = form(own, stay, first, CHECK_IN, CHECK_OUT);
        anchor.setRoomId(stay.r101());
        assertEquals(admin.createReservations(own.getId(), anchor), 1);
        final String expected = "Room 101 already holds " + admin.displayName(first.getId()) + " under '"
                + stay.offer().getName() + "' for Sep 21 - Sep 24, 2027; a room's nights are priced under one lodging "
                + "option. Pick another room, or move them first.";

        final ReservationForm create = form(own, stay, second, CHECK_IN, CHECK_OUT);
        create.setOfferId(other.getId().getValue());
        create.setRoomId(stay.r101());
        assertEquals(admin.createReservations(own.getId(), create), 0, "create with a room");
        assertEquals(create.getProblem(), expected);

        final PlacementForm place = admin.placementFormFor(own.getId(), stay.accId(), second.getId().getValue(),
                stay.r101());
        place.setOfferId(other.getId().getValue());
        // The dialog re-defaults the stay when the option changes; the test does what the dialog does.
        admin.applyPlacementOption(own.getId(), place);
        place.setForce(true);
        final AssignOutcome placed = admin.place(own.getId(), place);
        assertFalse(placed.isAssigned(), "force overrides capacity, never the one-option rule");
        assertTrue(placed.isRefused());
        assertFalse(placed.isOverCapacity());
        assertEquals(place.getProblem(), expected);
        assertEquals(placed.getMessage(), expected);
        assertFalse(place.isCanForce(), "no Place anyway for a refusal");

        create.setRoomId(null);
        assertEquals(admin.createReservations(own.getId(), create), 1, "the same stay with no room is fine");
        final Reservation res = reservationOf(own, second, other.getId().getValue());
        final AssignOutcome assigned = admin.assignRoom(own.getId(), res.getId().getValue(), stay.r101(), true,
                null, null);
        assertFalse(assigned.isAssigned(), "the board's one click");
        assertTrue(assigned.isRefused());
        assertFalse(assigned.isOverCapacity());
        assertEquals(assigned.getMessage(), expected);
        assertNull(admin.findReservation(own.getId(), res.getId().getValue()).getRoomId());

        final ReservationForm edit = admin.reservationFormFor(own.getId(), res.getId().getValue());
        edit.setRoomId(stay.r101());
        assertFalse(admin.updateReservation(own.getId(), edit), "the edit dialog");
        assertEquals(edit.getProblem(), expected);

        assertTrue(admin.assignRoom(own.getId(), res.getId().getValue(), stay.r102(), false, null, null)
                .isAssigned(), "an empty room takes them");
        final SplitForm split = admin.splitFormFor(own.getId(), res.getId().getValue());
        split.setDate(CHECK_IN.toLocalDate().plusDays(1));
        split.setRoomId(stay.r101());
        final AssignOutcome halves = admin.splitStay(own.getId(), split);
        assertFalse(halves.isAssigned(), "the room switch's second half");
        assertTrue(halves.isRefused());
        assertEquals(split.getProblem(), expected);
        assertFalse(split.isCanForce(), "no Move anyway for a refusal");
        assertEquals(admin.activeReservationsFor(own.getId(), second.getId()).size(), 1, "nothing was split");

        assertEquals(admin.createReservations(own.getId(), form(own, stay, third, CHECK_IN, CHECK_OUT)), 1);
        final Reservation mate = reservationOf(own, third, stay.offer().getId().getValue());
        final AssignOutcome shared = admin.assignRoom(own.getId(), mate.getId().getValue(), stay.r101(), false,
                null, null);
        assertTrue(shared.isAssigned(), "two stays under the SAME option share a room: " + shared.getMessage());
        assertFalse(shared.isRefused());
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        assertEquals(biller.billedByPerson(admin.findReservation(own.getId(), mate.getId().getValue())),
                Map.of(third.getId(), 3 * 6000L), "...and split its room rate");
        assertEquals(admin.createReservations(own.getId(), form(own, stay, fourth, CHECK_IN, CHECK_OUT)), 1);
        final Reservation extra = reservationOf(own, fourth, stay.offer().getId().getValue());
        final AssignOutcome over = admin.assignRoom(own.getId(), extra.getId().getValue(), stay.r101(), false,
                null, null);
        assertTrue(over.isOverCapacity(), "a third in a double is the capacity WARNING...");
        assertFalse(over.isRefused(), "...which is not a refusal: the page asks, it does not refuse");

        // The same warning on a split: Move anyway is offered, and takes them in.
        assertEquals(admin.bulkAddRooms(stay.accId(), "", 103, 103, "1", stay.typeId()), 1);
        final String r103 = admin.roomRows(stay.accId()).get(2).getId();
        assertTrue(admin.assignRoom(own.getId(), extra.getId().getValue(), r103, false, null, null).isAssigned());
        final SplitForm crowded = admin.splitFormFor(own.getId(), extra.getId().getValue());
        crowded.setDate(CHECK_IN.toLocalDate().plusDays(1));
        crowded.setRoomId(stay.r101());
        final AssignOutcome asked = admin.splitStay(own.getId(), crowded);
        assertFalse(asked.isAssigned());
        assertTrue(asked.isOverCapacity());
        assertFalse(asked.isRefused());
        assertTrue(crowded.isCanForce(), "Move anyway may answer a capacity warning");
        crowded.setForce(true);
        assertTrue(admin.splitStay(own.getId(), crowded).isAssigned(), crowded.getProblem());
        assertFalse(crowded.isCanForce(), "cleared with the problem on success");
        assertEquals(admin.activeReservationsFor(own.getId(), fourth.getId()).size(), 2, "split into two stays");
    }

    /** Editing a reservation may move it to another option: validated like a new stay; bills and the event follow. */
    @Test
    public void editingAReservationMayChangeItsLodgingOption() throws IOException {
        final Person guest = savedGuest("Mira");
        final Trip own = ownTrip("Option switch", guest);
        final Stay stay = stay(true, own);
        final ReservationOffer single = otherOption(own, stay, "PER_PERSON", 70.0);
        assertNotEquals(single.getTripEventId(), stay.eventId(), "the fixture's two options track two events");
        final RecordingAudit audit = new RecordingAudit();
        final LodgingCommands audited = LodgingFixtures.auditedLodging(audit);
        final ReservationForm create = form(own, stay, guest, CHECK_IN, CHECK_OUT);
        create.setRoomId(stay.r101());
        assertEquals(admin.createReservations(own.getId(), create), 1);
        final Reservation res = reservationOf(own, guest, stay.offer().getId().getValue());
        final LodgingBiller biller = new LodgingBiller(new TransactionsCommands());
        assertEquals(biller.billedByPerson(res), Map.of(guest.getId(), 3 * 12000L), "alone on a per-room option");

        final ReservationForm edit = admin.reservationFormFor(own.getId(), res.getId().getValue());
        assertEquals(edit.getOfferId(), stay.offer().getId().getValue(), "the form carries the stored option");
        edit.setOfferId(single.getId().getValue());
        assertTrue(audited.updateReservation(own.getId(), edit), edit.getProblem());
        final Reservation switched = admin.findReservation(own.getId(), res.getId().getValue());
        assertEquals(switched.getOfferId(), single.getId());
        assertEquals(switched.getRoomId(), stay.r101(), "same hotel: the room stays");
        assertEquals(biller.billedByPerson(switched), Map.of(guest.getId(), 3 * 7000L), "billed under the new option");
        final Trip after = DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow();
        assertTrue(after.getTripEvent(single.getTripEventId()).getParticipants().contains(guest.getId()),
                "joined the new option's event");
        assertFalse(after.getTripEvent(stay.eventId()).getParticipants().contains(guest.getId()),
                "and left the old one's, which no other stay of hers keeps her on");
        assertTrue(audit.lines().stream().anyMatch(line -> line.startsWith("Changed option from '"
                + stay.offer().getName() + "' to '" + single.getName() + "'")), String.join("\n", audit.lines()));

        final ReservationOffer narrow = otherOption(own, stay, "PER_ROOM", 50.0);
        final OfferForm shrink = admin.offerFormFor(own.getId(), narrow.getId().getValue());
        shrink.setValidFrom(CHECK_OUT.plusDays(1));
        shrink.setValidUntil(CHECK_OUT.plusDays(5));
        shrink.setDefaultStart(CHECK_OUT.plusDays(1));
        shrink.setDefaultEnd(CHECK_OUT.plusDays(3));
        assertTrue(admin.saveOffer(own.getId(), shrink), shrink.getProblem());
        final ReservationForm outside = admin.reservationFormFor(own.getId(), res.getId().getValue());
        outside.setOfferId(narrow.getId().getValue());
        assertFalse(admin.updateReservation(own.getId(), outside), "the new option must cover the stay's dates");
        assertTrue(outside.getProblem().contains("must fall within the dates of '" + narrow.getName() + "'"),
                outside.getProblem());
        outside.setOfferId("no-such-option");
        assertFalse(admin.updateReservation(own.getId(), outside));
        assertEquals(outside.getProblem(), "Choose a lodging option.");
        assertEquals(admin.findReservation(own.getId(), res.getId().getValue()).getOfferId(), single.getId(),
                "a refused edit changes nothing");

        final Stay elsewhere = stay(true, own);
        final ReservationForm away = admin.reservationFormFor(own.getId(), res.getId().getValue());
        away.setOfferId(elsewhere.offer().getId().getValue());
        assertFalse(admin.updateReservation(own.getId(), away), "roomed at one hotel, priced at another: no");
        assertEquals(away.getProblem(), "Room 101 is at " + admin.findAccommodation(stay.accId()).getName()
                + "; pick an option at that hotel, or take them out of the room first.");
        away.setRoomId(null);
        assertTrue(admin.updateReservation(own.getId(), away), away.getProblem());
        final Reservation moved = admin.findReservation(own.getId(), res.getId().getValue());
        assertEquals(moved.getAccommodationId().getValue(), elsewhere.accId(), "the stay follows its option's hotel");
        assertNull(moved.getRoomId());
        assertEquals(biller.billedByPerson(moved), Map.of(guest.getId(), 3 * 12000L), "re-billed at the new hotel");
        final Trip later = DAO.getInstance().getTrip(own.getId(), Cached.NO).orElseThrow();
        assertTrue(later.getTripEvent(elsewhere.eventId()).getParticipants().contains(guest.getId()));
        assertFalse(later.getTripEvent(single.getTripEventId()).getParticipants().contains(guest.getId()));
    }

    /** A second lodging option at the stay's hotel, on a LODGING event of its own: a room can be asked to hold two. */
    private ReservationOffer otherOption(final Trip onTrip, final Stay stay, final String model, final double price) {
        final OfferForm form = admin.offerFormFor(onTrip.getId(), null);
        form.setName("Other " + RandomData.genAlpha(4));
        form.setAccommodationId(stay.accId());
        form.setRoomTypeIds(new ArrayList<>(List.of(stay.typeId())));
        form.setTripEventId(OfferForm.NEW_EVENT);
        form.setNewEventTitle("Event for " + form.getName());
        form.setPricingModel(model);
        form.setNightlyPrice(price);
        form.setDefaultStart(CHECK_IN);
        form.setDefaultEnd(CHECK_OUT);
        assertTrue(admin.saveOffer(onTrip.getId(), form), form.getProblem());
        return admin.getOffers(onTrip.getId()).stream().filter(o -> o.getName().equals(form.getName())).findFirst()
                .orElseThrow();
    }

    /** The live bill row's note for one person. */
    private static String noteOf(final Person person, final String txId) {
        return DAO.getInstance().getTransaction(person.getId(), txId, Cached.NO).orElseThrow().getNote();
    }

    /** The guest reserved on the stay's option for the fixture dates, then placed in room 101; the stay as booked. */
    private Reservation placed(final Trip own, final Stay stay, final Person guest) {
        assertEquals(admin.createReservations(own.getId(), form(own, stay, guest, CHECK_IN, CHECK_OUT)), 1);
        final Reservation res = admin.activeReservationsFor(own.getId(), guest.getId()).get(0);
        assertTrue(admin.assignRoom(own.getId(), res.getId().getValue(), stay.r101(), false, null, null)
                .isAssigned());
        return res;
    }

    private ReservationForm form(final Trip onTrip, final Stay stay, final Person person,
            final LocalDateTime start, final LocalDateTime end) {
        final ReservationForm form = admin.reservationFormFor(onTrip.getId(), null);
        form.setOfferId(stay.offer().getId().getValue());
        form.setPersonIds(new ArrayList<>(List.of(person.getId().getValue())));
        form.setStart(start);
        form.setEnd(end);
        return form;
    }

    private void blockRoom(final String accId, final String roomId, final java.time.LocalDate from,
            final java.time.LocalDate to) {
        final BlockForm block = new BlockForm();
        block.setRoomIds(List.of(roomId));
        block.setRange(List.of(from, to));
        block.setReason("another group");
        assertTrue(new HotelCommands(TestCallers::siteAdmin).saveBlock(accId, block));
    }

}
