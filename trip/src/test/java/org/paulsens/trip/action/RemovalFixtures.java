package org.paulsens.trip.action;

import jakarta.faces.context.FacesContext;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.pay.LodgingBiller;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;

/**
 * Saved people, organizations, trips, rooms, ledger rows and chat messages for the removal tests (self-service
 * deletion, an admin's removal, a merge), against the real fake-persistence DAO.
 */
final class RemovalFixtures {

    private RemovalFixtures() {
    }

    private static DAO dao() {
        return DAO.getInstance();
    }

    /** A saved person with a unique address. */
    static Person saved(final String first) throws IOException {
        final Person person = Person.builder()
                .first(first).last(RandomData.genAlpha(8))
                .email(first.toLowerCase(Locale.ROOT) + "." + RandomData.genAlpha(10).toLowerCase(Locale.ROOT)
                        + "@example.com")
                .build();
        Assert.assertTrue(dao().savePerson(person));
        return person;
    }

    /** A saved organization; {@code admin} may be null. */
    static Organization savedOrg(final String name, final String contact, final Person admin) throws IOException {
        final Organization org = Organization.builder()
                .name(name + " " + RandomData.genAlpha(4))
                .contactEmail(contact)
                .adminIds(admin == null ? new ArrayList<>() : new ArrayList<>(List.of(admin.getId())))
                .created(LocalDateTime.now())
                .build();
        Assert.assertTrue(dao().saveOrganization(org));
        return org;
    }

    /** Membership row and the person's derived org list, on the stored row and on {@code person}. */
    static void join(final Person person, final Organization org) throws IOException {
        Assert.assertTrue(dao().saveOrgMember(new OrgMember(org.getId(), person.getId(), LocalDateTime.now())));
        final Person fresh = dao().getPerson(person.getId(), Cached.NO).orElseThrow();
        final List<Organization.Id> orgs = new ArrayList<>(fresh.getOrgIds());
        orgs.add(org.getId());
        fresh.setOrgIds(orgs);
        Assert.assertTrue(dao().savePerson(fresh));
        person.setOrgIds(orgs);
    }

    static void setFamily(final Person person, final Family family) throws IOException {
        final Person fresh = dao().getPerson(person.getId(), Cached.NO).orElseThrow();
        fresh.setFamilyId(family.getId());
        Assert.assertTrue(dao().savePerson(fresh));
    }

    /** A saved, unlisted trip of the organization, starting and ending this many days from now. */
    static Trip savedTrip(final String title, final int startInDays, final int endInDays, final Organization org,
            final Person... people) throws IOException {
        final List<Person.Id> ids = new ArrayList<>();
        for (final Person person : people) {
            ids.add(person.getId());
        }
        final Trip trip = Trip.builder()
                .id(UUID.randomUUID().toString())
                .title(title)
                .openToPublic(false)
                .startDate(LocalDateTime.now().plusDays(startInDays))
                .endDate(LocalDateTime.now().plusDays(endInDays))
                .people(ids)
                .build();
        trip.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao().saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    /** An active reservation for the trip's dates with these occupants, as stored. */
    static Reservation room(final Trip trip, final Person... occupants) throws IOException {
        return stay(trip, trip.getStartDate(), trip.getEndDate(), occupants);
    }

    /** An active reservation for these dates of the trip, as stored. */
    static Reservation stay(final Trip trip, final LocalDateTime from, final LocalDateTime to,
            final Person... occupants) throws IOException {
        final List<Person.Id> ids = new ArrayList<>();
        for (final Person person : occupants) {
            ids.add(person.getId());
        }
        final Reservation res = Reservation.builder()
                .tripId(trip.getId())
                .orgId(trip.getOrgId())
                .occupants(ids)
                .start(from)
                .end(to)
                .build();
        Assert.assertTrue(dao().saveReservation(res));
        return dao().getReservation(trip.getId(), res.getId(), Cached.NO).orElseThrow();
    }

    /** A saved registration of the person for the trip. */
    static void register(final Trip trip, final Person person, final Registration.Status status)
            throws IOException {
        Assert.assertTrue(dao().saveRegistration(new Registration(trip.getId(), person.getId(), LocalDateTime.now(),
                status, Map.of())));
    }

    /** A saved ledger row of the organization. */
    static Transaction transaction(final Person person, final Organization org,
            final Transaction.TransactionType type, final float amount, final String category) throws IOException {
        final Transaction tx = new Transaction(UUID.randomUUID().toString(), person.getId(), null,
                Transaction.Type.Tx, type, LocalDateTime.now(), amount, category, null, null);
        tx.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao().saveTransaction(tx));
        return tx;
    }

    /** A saved lodging bill for the person's bed in the reservation, under the biller's own id. */
    static Transaction lodgingBill(final Reservation res, final Person person, final Organization org,
            final float amount) throws IOException {
        final Transaction bill = new Transaction(LodgingBiller.billTxId(res.getId(), person.getId()), person.getId(),
                null, Transaction.Type.Tx, Transaction.TransactionType.Bill, LocalDateTime.now(), amount, "Lodging",
                null, null);
        bill.setOrgId(org.getId().getValue());
        Assert.assertTrue(dao().saveTransaction(bill));
        return bill;
    }

    /** A message the person sent in the trip's chat. */
    static ChatMessage sent(final ChatCommands chat, final Trip trip, final Person person, final String body) {
        final ChatCommands.SendResult result = chat.send(trip.getId(), person.getId(), body, null, null,
                actor(person));
        Assert.assertTrue(result.isOk(), result.getMessage());
        return result.getMessageObj();
    }

    /**
     * A merge plan answering every finding with choices, as the sheet posts every radio: the override where one is
     * given, the finding's default otherwise.
     */
    static PersonRemovalCommands.MergePlan answered(final PersonInventory inventory,
            final Map<String, String> overrides, final Set<String> takeFields) {
        final Map<String, String> choices = new HashMap<>();
        for (final PersonInventory.Finding finding : inventory.getFindings()) {
            if (finding.isHasChoices()) {
                choices.put(finding.getKey(), overrides.getOrDefault(finding.getKey(), finding.getDefaultChoice()));
            }
        }
        return new PersonRemovalCommands.MergePlan(choices, takeFields);
    }

    /** A test body that may fail as the commands under test do. */
    @FunctionalInterface
    interface Body {
        void run() throws IOException;
    }

    /**
     * Runs {@code body} as a request whose SIGNED-IN user is a site admin, by the session role that
     * {@code PersonCommands.hasRole("admin")} reads. Not the {@code Caller} a test hands to {@code OrgCommands}:
     * without a {@code FacesContext} that role is nobody's, so a test that only passes a site-admin caller never
     * shows what {@code ChatCommands.isTripMember} answers for an administrator.
     */
    static void asSignedInAdmin(final Body body) throws IOException {
        final FacesContext ctx = Mockito.mock(FacesContext.class, Mockito.RETURNS_DEEP_STUBS);
        final Map<String, Object> session = new HashMap<>(Map.of(PersonCommands.ACTIVE_USER_ROLE, "admin"));
        Mockito.when(ctx.getExternalContext().getApplicationMap()).thenReturn(new HashMap<>());
        Mockito.when(ctx.getExternalContext().getSessionMap()).thenReturn(session);
        try (MockedStatic<FacesContext> faces = Mockito.mockStatic(FacesContext.class)) {
            faces.when(FacesContext::getCurrentInstance).thenReturn(ctx);
            body.run();
        }
    }

    static AuditActor actor(final Person person) {
        return new AuditActor(person.getEmail(), person.getId().getValue());
    }
}
