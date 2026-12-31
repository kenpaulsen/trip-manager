package org.paulsens.trip.action;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.CheckoutConfig;
import org.paulsens.trip.model.CompositeKey;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripWaiver;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/** Who opens the trip editor and who may change the trip itself there, with real grants. */
public class TripEditorDoorTest {

    @Test
    public void whoeverOwnsARowOpensTheEditorAndOnlyATripManagerChangesTheTrip() {
        final Person orgAdmin = TenancyFixtures.savedPerson("door-admin");
        final Organization ours = TenancyFixtures.orgWithAdmin(orgAdmin);
        final Organization theirs = TenancyFixtures.org("Door theirs");
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final Trip theirTrip = TenancyFixtures.tripOwnedBy(theirs);
        final String orgId = ours.getId().getValue();

        final Caller manager = holding(PrivilegeCommands.TRIP_MGR, trip.getId());
        assertTrue(TripEditorDoor.mayOpen(manager, trip));
        assertTrue(TripEditorDoor.mayEditTrip(manager, trip));
        for (final String role : new String[] {PrivilegeCommands.REGISTRATION_ADMIN, PrivilegeCommands.CHAT_MGR}) {
            final Caller holder = holding(role, trip.getId());
            assertTrue(TripEditorDoor.mayOpen(holder, trip), role + " owns a row of the editor");
            assertFalse(TripEditorDoor.mayEditTrip(holder, trip), role + " changes nothing else of the trip");
            assertFalse(TripEditorDoor.mayOpen(holder, theirTrip), role + " on our trip opens no other");
        }
        final Caller payments = holding(PrivilegeCommands.PAYMENTS_ADMIN, orgId);
        assertTrue(TripEditorDoor.mayOpen(payments, trip), "Payment Settings is a row of the editor");
        assertFalse(TripEditorDoor.mayEditTrip(payments, trip));
        assertFalse(TripEditorDoor.mayOpen(payments, theirTrip), "another organization's trip stays shut");
        assertFalse(TripEditorDoor.mayOpen(holding(PrivilegeCommands.PAYMENTS_ADMIN, theirs.getId().getValue()),
                trip), "and another organization's Payments Admin opens none of ours");
        assertFalse(TripEditorDoor.mayOpen(manager, theirTrip));

        for (final String role : new String[] {PrivilegeCommands.TRIP_VIEW, PrivilegeCommands.TRIP_FIN_VIEW,
            PrivilegeCommands.TRIP_FIN_ADMIN, PrivilegeCommands.CHECKIN_STAFF}) {
            assertFalse(TripEditorDoor.mayOpen(holding(role, trip.getId()), trip), role + " owns no row here");
        }
        assertFalse(TripEditorDoor.mayOpen(holding(PrivilegeCommands.PEOPLE_ADMIN, orgId), trip));
        assertTrue(TripEditorDoor.mayEditTrip(TestCallers.siteAdmin(), trip));
        assertTrue(TripEditorDoor.mayOpen(TenancyFixtures.callerFor(orgAdmin), trip));
        assertFalse(TripEditorDoor.mayOpen(TenancyFixtures.callerFor(orgAdmin), theirTrip));
        assertFalse(TripEditorDoor.mayOpen(Caller.of(null), trip), "nobody signed in");
        assertFalse(TripEditorDoor.mayOpen(manager, null));
        assertFalse(TripEditorDoor.mayEditTrip(null, trip));
        final TripEditorDoor bean = new TripEditorDoor(() -> manager);
        assertTrue(bean.mayOpen(trip) && bean.mayEditTrip(trip), "the page's two questions");
    }

    /**
     * The role commands' question after they save: whether the caller's trip roles, as they are STORED now, draw
     * the Trip Info box differently from how the request drew it. Real grants, changed after the caller was made,
     * as a command changes them in the middle of a request.
     */
    @Test
    public void theBoxChangesOnlyWhenTheCallersOwnRowRolesComeOrGo() {
        final Person admin = TenancyFixtures.savedPerson("box-admin");
        final Person other = TenancyFixtures.savedPerson("box-other");
        final Organization ours = TenancyFixtures.orgWithAdmin(admin);
        TenancyFixtures.addMember(ours, admin);
        TenancyFixtures.addMember(ours, other);
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final Caller caller = TenancyFixtures.callerFor(admin);
        final TripEditorDoor door = new TripEditorDoor(() -> caller);
        assertFalse(caller.has(PrivilegeCommands.CHAT_MGR, trip.getId()), "test setup: the caller holds no row");

        assertFalse(door.boxChanged(trip.getId(), false, false), "nothing changed: no box, and none is due");
        TenancyFixtures.tripRole(trip, other, PrivilegeCommands.TRIP_MGR);
        assertFalse(door.boxChanged(trip.getId(), false, false), "somebody else's role draws nothing for the caller");
        TenancyFixtures.tripRole(trip, admin, PrivilegeCommands.TRIP_VIEW);
        assertFalse(door.boxChanged(trip.getId(), false, false), "a role that owns no row draws no box");
        TenancyFixtures.tripRole(trip, admin, PrivilegeCommands.CHAT_MGR);
        assertFalse(caller.has(PrivilegeCommands.CHAT_MGR, trip.getId()),
                "the request's caller still answers as it did when the request began, so the door asks the store");
        assertTrue(door.boxChanged(trip.getId(), false, false), "a row role came: the box is due and was not drawn");
        assertFalse(door.boxChanged(trip.getId(), true, false), "drawn, and still due");
        assertFalse(door.boxChanged(trip.getId(), false, true), "a row that is theirs whatever the role: no change");

        final PrivilegeCommands privs = new PrivilegeCommands();
        assertTrue(privs.remove(PrivilegeCommands.CHAT_MGR, trip.getId(), admin.getId()));
        assertTrue(door.boxChanged(trip.getId(), true, false), "the last row role went: the box must go");
        assertFalse(door.boxChanged(trip.getId(), true, true), "unless a row is theirs whatever the role");
        assertFalse(door.boxChanged(" ", true, false));
        assertFalse(new TripEditorDoor(() -> Caller.of(null)).boxChanged(trip.getId(), true, false), "signed out");
    }

    /** A posted Save is asked the door's question again, of the stored trip, and a refusal writes nothing. */
    @Test
    public void theEditorsSaveRefusesWhoeverTheDoorRefusesAndWritesNothing() {
        final Organization ours = TenancyFixtures.org("Save ours");
        final Organization theirs = TenancyFixtures.org("Save theirs");
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final Trip theirTrip = TenancyFixtures.tripOwnedBy(theirs);
        final String title = trip.getTitle();
        final Caller theirManager = holding(PrivilegeCommands.TRIP_MGR, theirTrip.getId());
        final Caller viewer = holding(PrivilegeCommands.TRIP_VIEW, trip.getId());
        final Caller manager = holding(PrivilegeCommands.TRIP_MGR, trip.getId());

        for (final Caller refused : List.of(theirManager, viewer, Caller.of(null))) {
            final Trip copy = stored(trip);
            copy.setTitle("Renamed by somebody the door refuses");
            assertFalse(trips(refused).saveWorkingCopy(copy, null, null));
            assertEquals(stored(trip).getTitle(), title, "nothing was written");
        }
        final Trip copy = stored(trip);
        copy.setTitle("Renamed by its manager");
        assertTrue(trips(manager).saveWorkingCopy(copy, null, null));
        assertEquals(stored(trip).getTitle(), "Renamed by its manager");
    }

    /** Somebody who owns rows and not the trip saves those rows only, onto the trip as it is stored now. */
    @Test
    public void aSaveByARowOwnerWritesOnlyTheirRows() {
        final Organization ours = TenancyFixtures.org("Rows ours");
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final String title = trip.getTitle();
        final Caller registrar = holding(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId());
        final Caller moderator = holding(PrivilegeCommands.CHAT_MGR, trip.getId());
        final Caller payments = holding(PrivilegeCommands.PAYMENTS_ADMIN, ours.getId().getValue());

        final Trip regCopy = stored(trip);
        regCopy.setTitle("A title the registrar's copy carries");
        regCopy.setChatEnabled(Boolean.FALSE);
        regCopy.setCheckout(new CheckoutConfig(Boolean.TRUE, null, null, null, List.of(),
                List.of()));
        assertTrue(trips(registrar).saveWorkingCopy(regCopy, null, null));
        assertTrue(stored(trip).getCheckout().isOn(), "the registrar's own row is saved");
        assertEquals(stored(trip).getTitle(), title, "the title is not theirs");
        assertTrue(stored(trip).getChatEnabled(), "nor is the chat switch");

        final Trip chatCopy = stored(trip);
        chatCopy.setChatEnabled(Boolean.FALSE);
        chatCopy.setCheckout(new CheckoutConfig());
        chatCopy.setTitle("A title the moderator's copy carries");
        assertTrue(trips(moderator).saveWorkingCopy(chatCopy, null, null));
        assertFalse(stored(trip).getChatEnabled(), "the moderator's own row is saved");
        assertTrue(stored(trip).getCheckout().isOn(), "pricing is not theirs");
        assertEquals(stored(trip).getTitle(), title);

        final Trip payCopy = stored(trip);
        payCopy.getPaymentConfig().setDonationLabel("Gift");
        payCopy.setChatEnabled(Boolean.TRUE);
        assertTrue(trips(payments).saveWorkingCopy(payCopy, null, null));
        assertEquals(stored(trip).getPaymentConfig().getDonationLabel(), "Gift", "Payment Settings are theirs");
        assertFalse(stored(trip).getChatEnabled(), "the chat switch is not");
    }

    /**
     * The other direction: the trip's editor saves the trip, and the rows that are somebody else's are the ones
     * stored NOW, not the ones in the copy taken when the editor's page opened.
     */
    @Test
    public void aSaveByTheTripsEditorKeepsWhatARowOwnerSavedMeanwhile() throws java.io.IOException {
        final Organization ours = TenancyFixtures.org("Stale ours");
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final Caller manager = holding(PrivilegeCommands.TRIP_MGR, trip.getId());
        final Caller registrar = holding(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId());
        final Caller moderator = holding(PrivilegeCommands.CHAT_MGR, trip.getId());
        final Caller payments = holding(PrivilegeCommands.PAYMENTS_ADMIN, ours.getId().getValue());

        final Trip managersCopy = stored(trip);          // the manager opens the editor
        final RegistrationOption question = new RegistrationOption(1, "Shirt", "Which size?", true);

        final Trip regCopy = stored(trip);               // and meanwhile each row owner saves theirs
        regCopy.setRegOptions(List.of(question));
        regCopy.setCheckout(new CheckoutConfig(Boolean.TRUE, null, null, null, List.of(), List.of()));
        assertTrue(trips(registrar).saveWorkingCopy(regCopy, null, null));
        final Trip chatCopy = stored(trip);
        chatCopy.setChatEnabled(Boolean.FALSE);
        assertTrue(trips(moderator).saveWorkingCopy(chatCopy, null, null));
        final Trip payCopy = stored(trip);
        payCopy.getPaymentConfig().setDonationLabel("Gift");
        assertTrue(trips(payments).saveWorkingCopy(payCopy, null, null));
        // The roster and the required documents are never the editor's to write: a traveler approved and a
        // document added while the page was open must not be undone by its Save.
        final Person traveler = TenancyFixtures.savedPerson("door-traveler");
        TenancyFixtures.addMember(ours, traveler);
        final Person.Id approved = traveler.getId();
        final Trip elsewhere = stored(trip);
        elsewhere.setPeople(List.of(approved));
        elsewhere.setWaivers(List.of(TripWaiver.builder().waiverId("doc-1").version(1).build()));
        assertTrue(DAO.getInstance().saveTrip(elsewhere));

        managersCopy.setTitle("Renamed by its manager, from a stale copy");
        assertTrue(trips(manager).saveWorkingCopy(managersCopy, null, null));
        final Trip after = stored(trip);
        assertEquals(after.getTitle(), "Renamed by its manager, from a stale copy", "the manager's own row");
        assertEquals(after.getRegOptions().size(), 1, "the registrar's question is not put back to none");
        assertTrue(after.getCheckout().isOn(), "nor the pricing");
        assertFalse(after.getChatEnabled(), "nor the chat switch");
        assertEquals(after.getPaymentConfig().getDonationLabel(), "Gift", "nor Payment Settings");
        assertEquals(after.getPeople(), List.of(approved), "the traveler approved meanwhile stays");
        assertEquals(after.getWaivers().size(), 1, "and so does the document");

        // A row owner's stale copy does not undo the registrar either, in both directions of regOptions.
        final Trip staleChat = stored(trip);
        staleChat.setRegOptions(List.of());
        staleChat.setChatEnabled(Boolean.TRUE);
        assertTrue(trips(moderator).saveWorkingCopy(staleChat, null, null));
        assertEquals(stored(trip).getRegOptions().size(), 1, "the questions are the registrar's");
        final Trip regAgain = stored(trip);
        regAgain.setRegOptions(List.of());
        assertTrue(trips(registrar).saveWorkingCopy(regAgain, null, null));
        assertEquals(stored(trip).getRegOptions().size(), 0, "who removes them");

        // Somebody who owns both sides saves their copy of those rows: a site administrator here.
        final Trip adminCopy = stored(trip);
        adminCopy.setChatEnabled(Boolean.FALSE);
        assertTrue(trips(TestCallers.siteAdmin()).saveWorkingCopy(adminCopy, null, null));
        assertFalse(stored(trip).getChatEnabled());
    }

    /** A trip deleted while its editor was open is not written back by somebody who could not create it. */
    @Test
    public void aSaveOnATripThatIsGoneTakesWhatCreatingOneTakes() throws java.io.IOException {
        final Person orgAdmin = TenancyFixtures.savedPerson("gone-admin");
        final Organization ours = TenancyFixtures.orgWithAdmin(orgAdmin);
        final Person creator = TenancyFixtures.savedPerson("gone-creator");
        TenancyFixtures.addMember(ours, creator);
        TenancyFixtures.grant(ours, creator, PrivilegeCommands.ADD_TRIP);
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final Caller registrar = holding(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId());
        final Caller manager = holding(PrivilegeCommands.TRIP_MGR, trip.getId());
        final Trip registrarsCopy = stored(trip);
        final Trip managersCopy = stored(trip);
        final Trip adminsCopy = stored(trip);
        assertTrue(DAO.getInstance().deleteTrip(stored(trip)));
        assertTrue(DAO.getInstance().getTrip(trip.getId(), Cached.NO).isEmpty(), "test setup: the trip is gone");

        assertFalse(trips(registrar).saveWorkingCopy(registrarsCopy, null, null), "a row owner creates no trip");
        assertFalse(trips(manager).saveWorkingCopy(managersCopy, null, null), "nor does its manager");
        assertTrue(DAO.getInstance().getTrip(trip.getId(), Cached.NO).isEmpty(), "nothing was written back");
        assertFalse(trips(TenancyFixtures.callerFor(orgAdmin)).saveWorkingCopy(adminsCopy, null, null),
                "nor does the organization's admin, who creates none by being one");
        assertTrue(DAO.getInstance().getTrip(trip.getId(), Cached.NO).isEmpty(), "still nothing written back");
        assertTrue(trips(TenancyFixtures.callerFor(creator)).saveWorkingCopy(adminsCopy, null, null),
                "whoever may create a trip for the organization may");
    }

    /**
     * An admin of both organizations who holds no role on the trip moves it, and that is all their Save writes;
     * a trip with rows on its books stays a site administrator's to move, for them as for its manager.
     */
    @Test
    public void anAdminOfBothMovesTheTripAndWritesNothingElse() throws java.io.IOException {
        final Person admin = TenancyFixtures.savedPerson("bare-mover");
        final Organization from = TenancyFixtures.orgWithAdmin(admin);
        final Organization to = TenancyFixtures.orgWithAdmin(admin);
        final Trip trip = TenancyFixtures.tripOwnedBy(from);
        final String title = stored(trip).getTitle();
        final Boolean chat = stored(trip).getChatEnabled();
        final Caller caller = TenancyFixtures.callerFor(admin);
        assertFalse(TripEditorDoor.mayEditTrip(caller, stored(trip)), "test setup: no role on the trip");

        final Person elsewhere = TenancyFixtures.savedPerson("other-mover");
        final Organization theirs = TenancyFixtures.orgWithAdmin(elsewhere);
        final Trip seized = stored(trip);
        seized.setOrgId(theirs.getId().getValue());
        assertFalse(trips(TenancyFixtures.callerFor(elsewhere)).saveWorkingCopy(seized, null, null),
                "another organization's admin does not open the editor, so moves nothing to theirs");
        final Trip half = stored(trip);
        half.setOrgId(theirs.getId().getValue());
        trips(caller).saveWorkingCopy(half, null, null);
        assertEquals(stored(trip).getOrgId(), from.getId().getValue(), "nor to one the admin does not administer");

        final Transaction row = new Transaction(admin.getId(), null, null);
        row.setOrgId(from.getId().getValue());
        row.setAmount(-10f);
        row.setTxType(Transaction.TransactionType.Bill);
        assertTrue(DAO.getInstance().saveTransaction(row));
        final String rowKey = CompositeKey.builder().partitionKey(admin.getId().getValue()).sortKey(row.getTxId())
                .build().getValue();
        assertTrue(DAO.getInstance().saveBinding(rowKey, BindingType.TRANSACTION, trip.getId(), BindingType.TRIP,
                true));
        final Trip withBooks = stored(trip);
        withBooks.setOrgId(to.getId().getValue());
        assertFalse(trips(caller).saveWorkingCopy(withBooks, null, null), "its books make the move a site admin's");
        assertEquals(stored(trip).getOrgId(), from.getId().getValue());
        assertTrue(DAO.getInstance().removeBinding(rowKey, BindingType.TRANSACTION, trip.getId(), BindingType.TRIP,
                true));

        final Trip copy = stored(trip);
        copy.setOrgId(to.getId().getValue());
        copy.setTitle("Renamed by an admin who is no manager");
        copy.setChatEnabled(Boolean.FALSE.equals(chat) ? Boolean.TRUE : Boolean.FALSE);
        assertTrue(trips(caller).saveWorkingCopy(copy, null, null));
        final Trip after = stored(trip);
        assertEquals(after.getOrgId(), to.getId().getValue(), "the move is theirs");
        assertEquals(after.getTitle(), title, "the title is the trip manager's");
        assertEquals(after.getChatEnabled(), chat, "and the chat switch its moderator's");
    }

    /** The Trips page's link for each kind of person, and the page's own three questions, asked of one bean. */
    @Test
    public void theTripsPageSendsEachPersonWhereTheyWork() {
        final Person admin = TenancyFixtures.savedPerson("link-admin");
        final Organization ours = TenancyFixtures.orgWithAdmin(admin);
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final String edit = "/trip/edit.jsf?id=" + trip.getId();
        final String details = TripCommands.DETAIL_URL + trip.getId();
        final Caller bare = TenancyFixtures.callerFor(admin);

        final TripEditorDoor asAdmin = new TripEditorDoor(() -> bare);
        assertEquals(asAdmin.manageUrl(trip), edit, "the organization's admin: the Trip roles panel is there");
        assertTrue(asAdmin.mayOpen(trip));
        assertTrue(asAdmin.mayMove(trip));
        assertFalse(asAdmin.mayEditTrip(trip), "but the trip's own rows take its manager");
        assertEquals(asAdmin.manageUrl(null), "/");

        final Caller registrar = holding(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId());
        final TripEditorDoor asRegistrar = new TripEditorDoor(() -> registrar);
        assertEquals(asRegistrar.manageUrl(trip), edit, "a row owner");
        assertFalse(asRegistrar.mayMove(trip), "a role on the trip moves it nowhere");
        final Caller viewer = holding(PrivilegeCommands.TRIP_VIEW, trip.getId());
        assertEquals(new TripEditorDoor(() -> viewer).manageUrl(trip), details, "a role that owns no row");
        final Caller money = holding(PrivilegeCommands.VIEW_FINANCES, ours.getId().getValue());
        final String ledger = new TripEditorDoor(() -> money).manageUrl(trip);
        assertFalse(ledger.equals(edit) || ledger.equals(details), "an Org Finance Viewer goes to the money");
        assertEquals(new TripEditorDoor(TestCallers::siteAdmin).manageUrl(trip), edit);

        final Person elsewhere = TenancyFixtures.savedPerson("link-elsewhere");
        TenancyFixtures.orgWithAdmin(elsewhere);
        final Caller other = TenancyFixtures.callerFor(elsewhere);
        final TripEditorDoor asOther = new TripEditorDoor(() -> other);
        assertEquals(asOther.manageUrl(trip), details, "another organization's admin");
        assertFalse(asOther.mayOpen(trip));
        assertFalse(asOther.mayMove(trip));
    }

    /** Payment Settings are written by the Payments Admin of the STORED trip's organization, and nobody else's. */
    @Test
    public void paymentSettingsFollowTheStoredTripsOrganization() {
        final Organization ours = TenancyFixtures.org("Pay ours");
        final Organization theirs = TenancyFixtures.org("Pay theirs");
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        // Payments Admin of ANOTHER organization, and this trip's manager: may edit the trip, not its payments.
        final Person.Id both = TestCallers.grant(PrivilegeCommands.PAYMENTS_ADMIN, theirs.getId().getValue());
        final PrivilegeCommands privileges = new PrivilegeCommands();
        assertTrue(privileges.savePrivilege(privileges.getOrCreate(PrivilegeCommands.TRIP_MGR, trip.getId(),
                "manager").withNewPerson(both)));
        final Trip copy = stored(trip);
        copy.getPaymentConfig().setDonationLabel("Set from another organization");
        copy.setOrgId(theirs.getId().getValue());      // the working copy names the organization they DO hold
        copy.setTitle("Renamed");
        trips(TestCallers.person(both)).saveWorkingCopy(copy, null, null);
        assertEquals(stored(trip).getPaymentConfig().getDonationLabel(), null, "the stored settings stand");
        assertEquals(stored(trip).getOrgId(), ours.getId().getValue(), "and so does the organization");
    }

    /**
     * A Save that also MOVES the trip: its payment settings are the editor's to write only with Payments Admin
     * of both organizations, and a processor of the old organization does not go along to the new one.
     */
    @Test
    public void aMoveDoesNotCarryPaymentSettingsTheNewOrganizationCannotHold() throws java.io.IOException {
        final Person admin = TenancyFixtures.savedPerson("move-admin");
        final Organization from = TenancyFixtures.orgWithAdmin(admin);
        final Organization to = TenancyFixtures.orgWithAdmin(admin);
        final Trip trip = TenancyFixtures.tripOwnedBy(from);
        final PrivilegeCommands privileges = new PrivilegeCommands();
        assertTrue(privileges.savePrivilege(privileges.getOrCreate(PrivilegeCommands.PAYMENTS_ADMIN,
                from.getId().getValue(), "payments").withNewPerson(admin.getId())));
        final Caller caller = TenancyFixtures.callerFor(admin);

        // Payments Admin of the OLD organization alone: the copy's payment settings are not written on a move.
        final Trip copy = stored(trip);
        copy.setOrgId(to.getId().getValue());
        copy.getPaymentConfig().setDonationLabel("Carried by the old organization's grant");
        assertTrue(trips(caller).saveWorkingCopy(copy, null, null));
        assertEquals(stored(trip).getOrgId(), to.getId().getValue(), "an admin of both moves the trip");
        assertEquals(stored(trip).getPaymentConfig().getDonationLabel(), null, "without the copy's settings");

        // A stored processor of the organization the trip leaves stops the move: it cannot go along.
        final Trip back = stored(trip);
        back.getPaymentConfig().setProcessorConfigId(PaymentProcessorConfig.Id.newInstance().getValue());
        assertTrue(DAO.getInstance().saveTrip(back));
        final Trip again = stored(trip);
        again.setOrgId(from.getId().getValue());
        assertFalse(trips(caller).saveWorkingCopy(again, null, null), "refused, and the page says why");
        assertEquals(stored(trip).getOrgId(), to.getId().getValue(), "nothing was written");
    }

    /** No organization named is no page: the retired site-wide rows open nothing. */
    @Test
    public void theTripsPageNeedsAnOrganization() {
        final Caller global = holding(PrivilegeCommands.VIEW_FINANCES, null);
        final OrgCommands orgs = new OrgCommands(() -> global);
        assertFalse(orgs.canViewOrgTrips(null));
        assertFalse(orgs.canViewOrgTrips(" "));
        assertEquals(trips(global).getTripsForOrg(null, 100), List.of());
    }

    /** Granting asks for the ROW: a Trip Manager is a Trip Viewer in effect and can still be given the row. */
    @Test
    public void aRoleCarriedByAStrongerOneCanStillBeGranted() {
        final Trip trip = TenancyFixtures.tripOwnedBy(TenancyFixtures.org("Grant ours"));
        final Person.Id manager = TestCallers.grant(PrivilegeCommands.TRIP_MGR, trip.getId());
        final PrivilegeCommands privileges = new PrivilegeCommands();
        assertTrue(privileges.check(PrivilegeCommands.TRIP_VIEW, trip.getId(), manager), "in effect");
        assertFalse(privileges.holds(PrivilegeCommands.TRIP_VIEW, trip.getId(), manager));
        assertTrue(privileges.savePrivilege(privileges.getOrCreate(PrivilegeCommands.TRIP_VIEW, trip.getId(),
                "viewer").withNewPerson(Person.Id.newInstance())), "test setup: the row exists");
        assertTrue(privileges.add(PrivilegeCommands.TRIP_VIEW, trip.getId(), manager), "the grant is stored");
        assertTrue(privileges.holds(PrivilegeCommands.TRIP_VIEW, trip.getId(), manager));
        assertFalse(privileges.add(PrivilegeCommands.TRIP_VIEW, trip.getId(), manager), "already held");

        // A grant the organization may not make is refused, never stored as a row that does nothing.
        final Organization narrow = TenancyFixtures.org("Grant narrow");
        final Trip narrowTrip = TenancyFixtures.tripOwnedBy(narrow);
        assertTrue(privileges.savePrivilege(privileges.getOrCreate(PrivilegeCommands.TRIP_VIEW, narrowTrip.getId(),
                "viewer").withNewPerson(Person.Id.newInstance())), "test setup: the row exists");
        assertTrue(TenancyFixtures.asSiteAdmin().setGrantablePrivileges(narrow.getId().getValue(),
                List.of(PrivilegeCommands.TRIP_MGR)));
        final Person.Id refused = Person.Id.newInstance();
        assertFalse(privileges.add(PrivilegeCommands.TRIP_VIEW, narrowTrip.getId(), refused));
        assertFalse(privileges.holds(PrivilegeCommands.TRIP_VIEW, narrowTrip.getId(), refused), "nothing stored");
    }

    /** The organization's Trips page lists its trips for the two org-wide grants whose work is on each of them. */
    @Test
    public void aPaymentsAdminAndAFinanceViewerAreListedTheirOwnOrganizationsTripsOnly() {
        final Organization ours = TenancyFixtures.org("List ours");
        final Organization theirs = TenancyFixtures.org("List theirs");
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        TenancyFixtures.tripOwnedBy(theirs);
        final String ourId = ours.getId().getValue();
        final String theirId = theirs.getId().getValue();
        for (final String base : List.of(PrivilegeCommands.PAYMENTS_ADMIN, PrivilegeCommands.VIEW_FINANCES)) {
            final Caller holder = holding(base, ourId);
            final OrgCommands orgs = new OrgCommands(() -> holder);
            assertTrue(orgs.canViewOrgTrips(ourId), base);
            assertTrue(orgs.canViewOrgHub(ourId), base);
            assertFalse(orgs.canViewOrgTrips(theirId), base + " in our organization lists none of theirs");
            assertEquals(trips(holder).getTripsForOrg(ourId, 100).stream().map(Trip::getId).toList(),
                    List.of(trip.getId()), base);
            assertEquals(trips(holder).getTripsForOrg(theirId, 100), List.of(), base);
        }
        final Caller payments = holding(PrivilegeCommands.PAYMENTS_ADMIN, ourId);
        assertEquals(new TripEditorDoor(() -> payments).manageUrl(trip), "/trip/edit.jsf?id=" + trip.getId());
        final Caller nobody = TestCallers.person(Person.Id.newInstance());
        assertEquals(new TripEditorDoor(() -> nobody).manageUrl(trip), TripCommands.DETAIL_URL + trip.getId());
        assertEquals(new TripEditorDoor(() -> nobody).manageUrl(null), "/");
    }

    /** The Trips page's link for each kind of reader: the editor for a row owner, the ledger for a money reader. */
    @Test
    public void theTripsPageSendsEachReaderWhereTheirGrantLeads() {
        final Organization ours = TenancyFixtures.org("Link ours");
        final Trip trip = TenancyFixtures.tripOwnedBy(ours);
        final String editUrl = "/trip/edit.jsf?id=" + trip.getId();
        final String ledgerUrl = "/trip/tripTransactions.jsf?trip=" + trip.getId();
        final String detailUrl = TripCommands.DETAIL_URL + trip.getId();

        for (final String role : List.of(PrivilegeCommands.TRIP_MGR, PrivilegeCommands.REGISTRATION_ADMIN,
                PrivilegeCommands.CHAT_MGR)) {
            assertEquals(manageUrlFor(holding(role, trip.getId()), trip), editUrl, role + " owns a row");
        }
        assertEquals(manageUrlFor(holding(PrivilegeCommands.TRIP_FIN_VIEW, trip.getId()), trip), ledgerUrl,
                "the trip's own money reader");
        assertEquals(manageUrlFor(holding(PrivilegeCommands.VIEW_FINANCES, ours.getId().getValue()), trip),
                ledgerUrl, "the organization's money reader");
        assertEquals(manageUrlFor(holding(PrivilegeCommands.TRIP_VIEW, trip.getId()), trip), detailUrl,
                "a Trip Viewer owns no row and reads no money");
        assertEquals(manageUrlFor(TestCallers.siteAdmin(), trip), editUrl);
        assertEquals(manageUrlFor(Caller.of(null), trip), detailUrl, "nobody signed in: the page that refuses nobody");
    }

    /**
     * A move also checks the payment From: an address on a domain the new organization does not send from stops
     * it, a shared-domain address goes along, and a Save that moves nothing is never asked.
     */
    @Test
    public void aMoveDoesNotCarryAFromTheNewOrganizationMayNotSendFrom() {
        final Organization from = TenancyFixtures.org("From home");
        final Organization to = TenancyFixtures.org("From away");
        final Trip fresh = stored(TenancyFixtures.tripOwnedBy(from));
        final Trip draft = stored(fresh);
        draft.getPaymentConfig().setMailFrom("Home <billing@not-a-sending-domain.example>");
        assertNull(TripEditorDoor.carriedPaymentProblem(draft, fresh), "no move: the From is not this rule's");

        draft.setOrgId(to.getId().getValue());
        assertEquals(TripEditorDoor.carriedPaymentProblem(draft, fresh), Text.get("api.trips.mailFromNotSendable"));
        draft.getPaymentConfig().setMailFrom("Away <no-reply@unitetrip.com>");
        assertNull(TripEditorDoor.carriedPaymentProblem(draft, fresh), "a shared-domain From goes along");
        draft.getPaymentConfig().setMailFrom(" ");
        assertNull(TripEditorDoor.carriedPaymentProblem(draft, fresh), "no From override, nothing to carry");
        draft.getPaymentConfig().setProcessorConfigId(PaymentProcessorConfig.Id.newInstance().getValue());
        assertEquals(TripEditorDoor.carriedPaymentProblem(draft, fresh), Text.get("api.trips.processorNotOfOrg"),
                "a processor the new organization does not have is named first");
    }

    /** Somebody sent away from a trip that is gone lands on the home page with the reason in the URL. */
    @Test
    public void aTripThatIsGoneSendsItsEditorHomeSayingSo() {
        final String url = new TripEditorDoor().goneUrl();
        assertTrue(url.startsWith("/?error="), url);
        assertEquals(URLDecoder.decode(url.substring("/?error=".length()), StandardCharsets.UTF_8),
                Text.get("feedback.tripEditorDoor.gone"));
        assertFalse(url.contains(" "), "the message is encoded for a query string");
    }

    private static String manageUrlFor(final Caller caller, final Trip trip) {
        return new TripEditorDoor(() -> caller).manageUrl(trip);
    }

    private static Trip stored(final Trip trip) {
        return DAO.getInstance().getTrip(trip.getId(), Cached.NO).orElseThrow();
    }

    private static TripCommands trips(final Caller caller) {
        return new TripCommands(() -> new OrgCommands(() -> caller), () -> caller);
    }

    private static Caller holding(final String base, final String scope) {
        final Person.Id holder = TestCallers.grant(base, scope);
        return TestCallers.person(holder);
    }
}
