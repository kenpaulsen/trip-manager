package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.PersonInventory.Fate;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.CompositeKey;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.push.PushDevices;

/**
 * Carries a duplicate's data over to the person who stays, one finding at a time, as the admin chose
 * ({@code docs/person-delete.md}, "Merge"). It only ever ADDS to the keeper or re-points rows at them; whatever is
 * left on the duplicate afterwards goes with the duplicate's removal ({@link PersonRemovalCommands#runCascade}).
 * Every step can run twice: a re-point that already happened finds nothing left to move.
 */
@Slf4j
final class PersonMerge {

    private final PersonRemovalCommands removal;
    private final Person duplicate;
    private final Person keeper;
    private final PersonInventory inventory;
    private final PersonRemovalCommands.MergePlan plan;
    private final AuditActor actor;
    private final Person.Id dup;
    private final Person.Id keep;

    PersonMerge(final PersonRemovalCommands removal, final Person duplicate, final Person keeper,
            final PersonInventory inventory, final PersonRemovalCommands.MergePlan plan, final AuditActor actor) {
        this.removal = removal;
        this.duplicate = duplicate;
        this.keeper = keeper;
        this.inventory = inventory;
        this.plan = plan;
        this.actor = actor;
        this.dup = duplicate.getId();
        this.keep = keeper.getId();
    }

    /** Each merge write must land before the cascade removes the duplicate: a failed one stops the merge. */
    private static void require(final Boolean saved, final String what) throws IOException {
        if (!Boolean.TRUE.equals(saved)) {
            throw new IOException("The merge did not save " + what + ".");
        }
    }

    /**
     * A block-list write must land too: a block that did not move would leave the same human unblocked once the
     * cascade takes the duplicate off the list. Only a person who no longer exists is let go: there is nobody to
     * block, and refusing would leave the merge unfinishable.
     */
    private static void require(final BlockListCommands.BlockOutcome outcome, final String what) throws IOException {
        if (!outcome.ok() && !BlockListCommands.REFUSED_NOT_FOUND.equals(outcome.code())) {
            throw new IOException("The merge did not save " + what + " (" + outcome.code() + ").");
        }
    }

    private DAO dao() {
        return removal.dao();
    }

    /** The chosen code for a key, or null when the inventory has no such finding. */
    private String code(final String key) {
        final Finding finding = inventory.finding(key);
        if (finding == null) {
            return null;
        }
        return finding.isHasChoices() ? plan.codeFor(finding) : finding.getFate() == Fate.MOVE
                ? PersonRemovalCommands.MOVE : null;
    }

    private boolean moves(final String key) {
        return PersonRemovalCommands.MOVE.equals(code(key));
    }

    void run() throws IOException {
        requireFamilyRole();
        // The family first, straight behind its own question: what it asks again where it writes is then asked
        // before anything else has moved, so a refusal there leaves no chat, organization or money half moved.
        // Nothing below reads the family row, and the chats' standing reads the keeper as this merge holds them.
        family();
        for (final String field : plan.takeFields()) {
            if (PersonRemovalCommands.MERGE_FIELDS.contains(field)) {
                PersonRemovalCommands.takeField(keeper, duplicate, field);
            }
        }
        // Chat first: the inventory counts a trip's chat only where the duplicate has a place there, and trips()
        // takes the roster place, so a merge stopped after it would find nothing to move on its re-run.
        // Unless the plan keeps the chat as a record: the inventory counts a trip's chat only where the person had
        // a place, so a duplicate who only commented on album photos has no CHAT finding, and their words move too.
        if (!PersonRemovalCommands.KEEP.equals(code("CHAT"))) {
            moveChat();
        }
        // Organizations before trips: a trip's roster refuses anyone who is not a member of its organization.
        organizations();
        trips();
        // Before the ledger's own choice, and whatever it is: the Activity step says these bills are closed.
        closeBills();
        if (moves("TRANSACTIONS")) {
            refileTransactions();
        }
        if (moves("STORE_ORDERS")) {
            moveStoreOrders();
        }
        if (moves("PRIVILEGES")) {
            for (final Privilege row : removal.cascade().privilegesNaming(dup)) {
                if (!row.getPeople().contains(keep)) {
                    require(dao().savePrivilege(row.withNewPerson(keep)), "privilege " + row.getId());
                }
            }
        }
        // Whatever the chats' choice is, and when there is none: a moderator's removal is not a membership to pass
        // on or to drop, and a duplicate removed from their only chat has no CHAT_MEMBERSHIPS finding at all.
        moveMemberships(moves("CHAT_MEMBERSHIPS"));
        if (moves("BLOCKED_BY")) {
            final BlockListCommands blocks = new BlockListCommands();
            for (final Person.Id other : removal.cascade().neighbours(duplicate)) {
                if (!other.equals(keep) && blocks.isBlocked(other, dup)) {
                    // Never whose: the message reaches the log and the audit trail, and who blocks them is not told.
                    require(blocks.block(other, keep), "another person's block list");
                }
            }
        }
        if (moves("CREATED")) {
            creditCreated();
        }
        if (moves("PERSON_DATA")) {
            combinePersonData();
        }
        ownTodos();
        if (!Boolean.TRUE.equals(dao().savePerson(keeper))) {
            throw new IOException("The person who stays was not saved.");
        }
    }

    // ------------------------------------------------------------------ trips

    private void trips() throws IOException {
        final boolean movePast = moves("TRIPS_PAST");
        final LocalDateTime now = LocalDateTime.now();
        for (final Trip trip : removal.cascade().everyTrip()) {
            final boolean ended = PersonCascade.ended(trip, now);
            final boolean passesRoles = passesRoles(trip);
            // An ended trip of an organization out of the caller's reach is left as it is. The line refuses when a
            // move would bring the keeper anything there (PersonScan), so what can be left is a canceled
            // registration, which no line shows: carrying it over would write a row in that organization. A trip
            // that would bring something after all stops the merge (movesEnded).
            final String tripCode = ended ? (movePast && movesEnded(trip) ? PersonRemovalCommands.MOVE : null)
                    : code("TRIP:" + trip.getId());
            if (PersonRemovalCommands.USE.equals(tripCode)) {
                // The duplicate's registration replaces the keeper's: the keeper's goes first.
                if (dao().getRegistration(trip.getId(), keep, Cached.NO).isPresent()
                        && !Boolean.TRUE.equals(dao().deleteRegistration(trip.getId(), keep))) {
                    throw new IOException("The registration of the person who stays was not removed.");
                }
                moveTrip(trip, passesRoles);
            } else if (PersonRemovalCommands.MOVE.equals(tripCode)) {
                moveTrip(trip, passesRoles);
            } else if (takeSeats(trip, passesRoles) && !Boolean.TRUE.equals(dao().saveTrip(trip))) {
                throw new IOException("Trip " + trip.getId() + " was not saved after the merge.");
            }
            final String roomCode = ended
                    ? (inventory.finding("ROOMS_PAST") == null ? null : PersonRemovalCommands.MOVE)
                    : code("ROOM:" + trip.getId());
            if (PersonRemovalCommands.MOVE.equals(roomCode)) {
                moveRooms(trip.getId());
            }
        }
    }

    /**
     * Whether the caller may pass the duplicate's coordinator roles on this trip on: asked once, before the first
     * write for the trip. The answer is no on any doubt (a lookup that failed once). Where the sheet said a role
     * passes ({@code roleTrips}), going on would drop it and still report success, so the merge stops instead, before
     * the duplicate is removed and with nothing of this trip half moved. Stopped after the registration had moved, a
     * re-run would find both people registered, no longer offer the move, and leave the keeper registered with no
     * roster place.
     */
    private boolean passesRoles(final Trip trip) throws IOException {
        final boolean manages = removal.callerManagesTrip(trip);
        if (!manages && inventory.getRoleTrips().contains(trip.getId())) {
            throw new IOException("Trip " + trip.getId() + ": the coordinator role could not be passed on.");
        }
        return manages;
    }

    /** Whether the caller reaches the trip's organization; one with none, or that is gone, is a site admin's only. */
    private boolean reached(final Trip trip) {
        return removal.callerReachesOrg(trip == null || trip.getOrgId() == null ? "" : trip.getOrgId());
    }

    /**
     * Whether a move takes this ended trip: only one within the caller's reach. Reach is asked again here, and it
     * answers no on any doubt (a lookup that failed once), so a trip left out is checked. If the keeper was to get
     * something there, the sheet would have refused had reach been missing when it was drawn: the merge stops, before
     * the duplicate is removed, and can be run again. Going on would let the cascade delete what was to move.
     */
    private boolean movesEnded(final Trip trip) throws IOException {
        if (reached(trip)) {
            return true;
        }
        if (removal.keeperGains(trip, dup, keep)) {
            throw new IOException("Trip " + trip.getId() + " is out of reach now: its place was not moved.");
        }
        return false;
    }

    /**
     * The duplicate's director and facilitator seats, given to the keeper on the trip object (the caller saves it).
     * A seat carries standing (a facilitator manages the trip's reminders), so it passes only for a caller who
     * manages the trip's organization; otherwise it goes with the duplicate and the Activity step says so. Whether it
     * moved; whatever the trip's registration choice, so dropping the duplicate's registration on a trip both are on
     * does not leave the trip without its director.
     */
    private boolean takeSeats(final Trip trip, final boolean passesRoles) {
        if (!passesRoles) {
            return false;
        }
        boolean changed = false;
        if (trip.getDirectorIds() != null && trip.getDirectorIds().contains(dup)
                && !trip.getDirectorIds().contains(keep)) {
            trip.addDirectorId(keep);
            changed = true;
        }
        if (trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(dup)
                && !trip.getFacilitatorIds().contains(keep)) {
            trip.addFacilitatorId(keep);
            changed = true;
        }
        return changed;
    }

    /** Registration (unless the keeper has a live one), roster and staff seats, and event sign-ups and notes. */
    private void moveTrip(final Trip trip, final boolean passesRoles) throws IOException {
        boolean changed = false;
        if (trip.getPeople() != null && trip.getPeople().contains(dup)) {
            joinOrganization(Organization.Id.from(trip.getOrgId()));
            final List<Person.Id> people = new ArrayList<>(trip.getPeople());
            people.remove(dup);
            if (!people.contains(keep)) {
                people.add(keep);
            }
            trip.setPeople(people);
            changed = true;
        }
        changed |= takeSeats(trip, passesRoles);
        for (final TripEvent event : trip.getTripEvents()) {
            moveEvent(event);
        }
        if (changed && !Boolean.TRUE.equals(dao().saveTrip(trip))) {
            throw new IOException("Trip " + trip.getId() + " was not saved after the merge.");
        }
        moveRegistration(trip);
    }

    /**
     * The registration moves last. While the keeper has none, a run again after a stop part way still offers the
     * move; once they have one the line's default is to drop the duplicate's side, so a registration moved before a
     * roster or event save that then failed left the keeper registered with no roster place.
     */
    private void moveRegistration(final Trip trip) throws IOException {
        final Registration reg = dao().getRegistration(trip.getId(), dup, Cached.NO).orElse(null);
        if (reg != null && removal.keeperTakesRegistration(trip.getId(), dup, keep)) {
            final Registration moved = new Registration(reg.getTripId(), keep, reg.getCreated(), reg.getStatus(),
                    reg.getOptions(), reg.getPaymentId(), reg.getTicketCode(), reg.getRegistrationType(),
                    reg.getPriceBreakdown(), reg.getAttestations(), reg.getCheckedInAt(), reg.getCheckedInBy(),
                    reg.getBadgePrintedAt());
            if (!Boolean.TRUE.equals(dao().saveRegistration(moved))) {
                throw new IOException("The registration on trip " + trip.getId() + " was not moved.");
            }
        }
    }

    private void moveEvent(final TripEvent event) throws IOException {
        final boolean participant = event.getParticipants() != null && event.getParticipants().contains(dup);
        final String note = PersonRemovalCommands.eventNote(event, dup);
        if (!participant && note == null) {
            return;
        }
        if (participant && !event.getParticipants().contains(keep)) {
            final List<Person.Id> participants = new ArrayList<>(event.getParticipants());
            participants.add(keep);
            event.setParticipants(participants);
        }
        // A note the keeper cleared is stored empty and is none: the duplicate's takes its place, with no line break
        // before it. A merge run again after a stop part way must not append the same note twice.
        final String mine = PersonRemovalCommands.eventNote(event, keep);
        if (note != null && mine == null) {
            event.getPrivNotes().put(keep, note);
        } else if (note != null && !PersonRemovalCommands.carriesNote(mine, note)) {
            event.getPrivNotes().put(keep, mine + "\n" + note);
        }
        if (!Boolean.TRUE.equals(dao().saveTripEvent(event))) {
            throw new IOException("Trip event " + event.getId() + " was not saved after the merge.");
        }
    }

    /** The keeper takes each of the duplicate's beds except one on nights they already have a bed. */
    private void moveRooms(final String tripId) throws IOException {
        final List<Reservation> stays = dao().getReservations(tripId, Cached.NO);
        // Decided before the first one changes: a bed the keeper is given here is not one they had.
        final List<Reservation> freed = stays.stream()
                .filter(res -> PersonRemovalCommands.keeperSleepsElsewhere(res, stays, keep)).toList();
        for (final Reservation res : stays) {
            if (res.getOccupants() != null && res.getOccupants().contains(dup) && !freed.contains(res)) {
                final List<Person.Id> occupants = new ArrayList<>(res.getOccupants());
                final int at = occupants.indexOf(dup);
                if (occupants.contains(keep)) {
                    occupants.remove(at);
                } else {
                    occupants.set(at, keep);
                }
                res.setOccupants(occupants);
                if (!Boolean.TRUE.equals(dao().saveReservation(res))) {
                    throw new IOException("Reservation " + res.getId() + " was not saved after the merge.");
                }
            }
        }
    }

    // ------------------------------------------------------------------ money

    /**
     * The id a duplicate's ledger row takes under the keeper. A per-person row's id ends in its person's id (a
     * lodging bill or credit, a checkout bill, a shared charge's share): the billers find a person's row by that
     * id, so under the keeper it must end in the keeper's, or the next recompute bills them again.
     */
    static String keeperTxId(final String txId, final Person.Id duplicate, final Person.Id keeper) {
        final String dup = duplicate.getValue();
        return txId.endsWith(dup) && txId.length() > dup.length()
                ? txId.substring(0, txId.length() - dup.length()) + keeper.getValue() : txId;
    }

    /** Whether two ledger rows say the same thing: what a re-filed copy says of the row it came from. */
    static boolean sameRow(final Transaction a, final Transaction b) {
        return Objects.equals(a.getTxDate(), b.getTxDate()) && Float.compare(a.getAmount(), b.getAmount()) == 0
                && a.getTxType() == b.getTxType() && Objects.equals(a.getGroupId(), b.getGroupId());
    }

    /**
     * Re-files every live transaction under the keeper (owner decision 2026-12-19, option b): a NEW row with the
     * same id (a per-person id re-pointed at the keeper, {@link #keeperTxId}), amount, date and organization under the
     * keeper, then the old row soft-deleted. Nothing is destroyed; the old row stays, hidden, and its note names where
     * it went. A shared row's other members have their copy's group re-pointed too, so its split is unchanged.
     */
    private void refileTransactions() throws IOException {
        final LocalDateTime now = LocalDateTime.now();
        for (final Transaction tx : removal.transactionsOf(dup)) {
            if (inventory.closesBill(tx.getTxId(), plan)) {
                // Closed just above. A read right after that write can still answer the live row.
                continue;
            }
            final String keepersId = keeperTxId(tx.getTxId(), dup, keep);
            final List<Person.Id> group = repoint(tx.getGroupPeople());
            // The inventory refused any keeper row with this id that is not this row's own re-filed copy.
            if (dao().getTransaction(keep, keepersId, Cached.NO).isEmpty()) {
                final Transaction copy = new Transaction(keepersId, keep, tx.getGroupId(), tx.getType(),
                        tx.getTxType(), tx.getTxDate(), tx.getAmount(), tx.getCategory(), tx.getNote(), group);
                copy.setOrgId(tx.getOrgId());
                copy.setStoreOrderId(tx.getStoreOrderId());
                if (!Boolean.TRUE.equals(dao().saveTransaction(copy))) {
                    throw new IOException("Transaction " + tx.getTxId() + " was not re-filed.");
                }
            }
            moveBindings(tx.getTxId(), keepersId);
            if (tx.getGroupId() != null && tx.getGroupPeople() != null) {
                for (final Person.Id member : tx.getGroupPeople()) {
                    if (!member.equals(dup) && !member.equals(keep)) {
                        repointMemberCopy(member, tx.getGroupId());
                    }
                }
            }
            close(tx, now, "[re-filed to " + keep.getValue() + " by merge]");
        }
    }

    /**
     * The duplicate's lodging bills the keeper must not take on, closed with a note. The keeper sleeps in the stay and
     * is billed for it already: the same bed charged twice, so the keeper's row is the bill, and the bindings go to
     * it as a re-file's do (which also finishes a re-file that stopped). Or the merge frees the bed, so nobody sleeps
     * in it: that row keeps its bindings, as a bill the lodging recompute removes does.
     */
    private void closeBills() throws IOException {
        final LocalDateTime now = LocalDateTime.now();
        for (final Transaction tx : removal.transactionsOf(dup)) {
            if (inventory.finding(PersonRemovalCommands.BILLED_ONCE + tx.getTxId()) != null) {
                moveBindings(tx.getTxId(), keeperTxId(tx.getTxId(), dup, keep));
                close(tx, now, "[closed by merge: " + keep.getValue() + " is billed for this stay]");
            } else if (inventory.closesBill(tx.getTxId(), plan)) {
                close(tx, now, "[closed by merge: the bed was freed]");
            }
        }
    }

    /** Soft-deletes one of the duplicate's rows with a note saying why: nothing is destroyed. */
    private void close(final Transaction tx, final LocalDateTime now, final String why) throws IOException {
        tx.setDeleted(now);
        tx.setNote(tx.getNote() == null || tx.getNote().isBlank() ? why : tx.getNote() + " " + why);
        if (!Boolean.TRUE.equals(dao().saveTransaction(tx))) {
            throw new IOException("Transaction " + tx.getTxId() + " was not closed by the merge.");
        }
    }

    /**
     * A ledger row reaches its trip and event through bindings keyed by person and row id
     * ({@code LedgerStatements.keyOf}): the re-filed row gets the same bindings under its new key, and the old
     * key's go, so the trip's finance pages count the money once, under the keeper.
     */
    private void moveBindings(final String txId, final String keepersId) throws IOException {
        final String from = CompositeKey.join(dup.getValue(), txId);
        final String to = CompositeKey.join(keep.getValue(), keepersId);
        for (final BindingType destType : List.of(BindingType.TRIP, BindingType.TRIP_EVENT)) {
            for (final String dest : dao().getBindings(from, BindingType.TRANSACTION, destType, Cached.NO)) {
                require(dao().saveBinding(to, BindingType.TRANSACTION, dest, destType, true), "binding " + to);
                require(dao().removeBinding(from, BindingType.TRANSACTION, dest, destType, true), "binding " + from);
            }
        }
    }

    /**
     * Another member's row of the same shared or batch charge: each member's row has its own id and they are tied
     * by the group id, so the copy is found by group. The keeper takes the duplicate's place in its member list;
     * the inventory refuses a merge where the keeper is already in the group, so the split is unchanged.
     */
    private void repointMemberCopy(final Person.Id member, final String groupId) throws IOException {
        for (final Transaction copy : dao().getTransactions(member, Cached.NO)) {
            if (groupId.equals(copy.getGroupId()) && copy.getGroupPeople() != null
                    && copy.getGroupPeople().contains(dup)) {
                copy.setGroupPeople(repoint(copy.getGroupPeople()));
                if (!Boolean.TRUE.equals(dao().saveTransaction(copy))) {
                    throw new IOException("A shared charge's row for " + member.getValue() + " was not updated.");
                }
            }
        }
    }

    private List<Person.Id> repoint(final List<Person.Id> people) {
        if (people == null) {
            return null;
        }
        final Set<Person.Id> out = new LinkedHashSet<>();
        for (final Person.Id each : people) {
            out.add(dup.equals(each) ? keep : each);
        }
        return new ArrayList<>(out);
    }

    private void moveStoreOrders() throws IOException {
        for (final StoreOrder order : dao().getStoreOrdersOfBuyer(dup)) {
            order.setBuyerId(keep);
            if (!Boolean.TRUE.equals(dao().saveStoreOrder(order))) {
                throw new IOException("Store order " + order.getOrderId() + " was not moved.");
            }
        }
    }

    // ------------------------------------------------------------------ family and organizations

    /** The keeper takes the duplicate's place in their family, as a manager when the duplicate was one. */
    private void family() throws IOException {
        if (!moves("FAMILY")) {
            return;
        }
        final Family family = removal.cascade().familyOf(duplicate);
        if (family == null || inAnotherFamily(family)) {
            return;
        }
        // Where the membership is written, of the family and its managers as they are read now. Also for a keeper
        // a stopped merge left on the row: the managers who stay may not have been given the keeper yet.
        final List<Person> gaining = requireMayJoin(family);
        if (!family.getMemberIds().contains(keep)) {
            family.getMemberIds().add(keep);
        }
        // The duplicate's manager seat passes to the keeper, in their family or the one the keeper just joined:
        // the removal that follows takes the duplicate's seat, and a family must keep a manager. A keeper with no
        // working address joins without it; the inventory let that through only with another manager staying.
        if (passesManagerRole(family)) {
            // Where the role is written, of the family as it is read now.
            requireMayHand(family);
            // A merge that stopped after this row was saved left the keeper on it, managing nobody yet: run
            // again, the role is theirs already and the people it manages are still to come.
            if (!family.isManager(keep)) {
                family.getManagerIds().add(keep);
            }
            for (final Person.Id managed : duplicate.getManagedUsers()) {
                if (!managed.equals(keep) && !keeper.getManagedUsers().contains(managed)) {
                    keeper.getManagedUsers().add(managed);
                }
            }
            PersonRemovalCommands.managing(keeper, family);
        }
        keeper.setFamilyId(family.getId());
        if (!Boolean.TRUE.equals(dao().saveFamily(family))) {
            throw new IOException("The family was not saved after the merge.");
        }
        managersGain(gaining);
    }

    /**
     * Whether this merge passes the duplicate's manager role in {@code family} to the keeper
     * ({@link PersonRemovalCommands#rolePasses}): the duplicate holds it, the keeper can be mailed, and the keeper
     * does not hold it yet or does not yet manage everyone it manages.
     */
    private boolean passesManagerRole(final Family family) {
        return PersonRemovalCommands.rolePasses(keeper, family, duplicate);
    }

    /**
     * The manager role passes only for a caller who may change the sign-in of everyone the keeper comes to manage
     * ({@link PersonRemovalCommands#callerMayHand}). The sheet asked when it was drawn; this asks again as the
     * merge runs, since the sheet's answer is as old as the sheet. Joining the keeper without the role would
     * report a success the sheet never showed, so the merge stops instead, before the duplicate is removed.
     */
    private void requireMayHand(final Family family) throws IOException {
        if (!removal.callerMayHand(PersonRemovalCommands.mergeHands(keeper, family, duplicate))) {
            throw new IOException("The family manager role could not be passed on.");
        }
    }

    /**
     * The keeper joins a family whose managers then manage them only for a caller who may change the keeper's own
     * sign-in ({@link PersonRemovalCommands#gainingManagers}, {@link PersonRemovalCommands#callerMayHand}): a family
     * manager acts for each member and may decide how a member signs in. Asked again as the merge runs, like
     * {@link #requireMayHand}, and it stops the merge the same way. Answers the managers who gain the keeper.
     */
    private List<Person> requireMayJoin(final Family family) throws IOException {
        final List<Person> gaining = removal.gainingManagers(family, keeper, dup);
        if (!gaining.isEmpty() && !removal.callerMayHand(List.of(keep))) {
            throw new IOException("The person who stays could not join the family.");
        }
        return gaining;
    }

    /**
     * {@link #requireMayJoin} and {@link #requireMayHand} before the merge's first write, so a refusal leaves
     * nothing half moved. Only where {@link #family} would write: never with the keeper in another family.
     */
    private void requireFamilyRole() throws IOException {
        final Family family = moves("FAMILY") ? removal.cascade().familyOf(duplicate) : null;
        if (family == null || inAnotherFamily(family)) {
            return;
        }
        requireMayJoin(family);
        if (passesManagerRole(family)) {
            requireMayHand(family);
        }
    }

    private boolean inAnotherFamily(final Family family) {
        return keeper.getFamilyId() != null && !keeper.getFamilyId().equals(family.getId());
    }

    /** Each of these managers now manages the keeper, as {@code FamilyCommands} does for a new member. */
    private void managersGain(final List<Person> gaining) throws IOException {
        for (final Person manager : gaining) {
            manager.getManagedUsers().add(keep);
            if (!Boolean.TRUE.equals(dao().savePerson(manager))) {
                throw new IOException("Family manager " + manager.getId().getValue() + " was not saved.");
            }
        }
    }

    /** The keeper's membership of one organization, when they lack it (on the row and in {@code org_members}). */
    private void joinOrganization(final Organization.Id orgId) throws IOException {
        if (orgId != null && !keeper.getOrgIds().contains(orgId)) {
            if (!Boolean.TRUE.equals(dao().saveOrgMember(new OrgMember(orgId, keep, LocalDateTime.now())))) {
                throw new IOException("The keeper did not join organization " + orgId.getValue() + ".");
            }
            keeper.getOrgIds().add(orgId);
        }
    }

    /** Memberships the keeper lacks, and the duplicate's admin seats. */
    private void organizations() throws IOException {
        // The seats do not wait on the memberships' line, which is there only when the keeper has one to join.
        final boolean joins = moves("ORG_MEMBERSHIPS");
        for (final Organization.Id orgId : duplicate.getOrgIds()) {
            if (joins) {
                joinOrganization(orgId);
            }
            if (moves("ORG_ADMIN:" + orgId.getValue())) {
                final Organization org = dao().getOrganization(orgId, Cached.NO).orElse(null);
                if (org != null && !org.getAdminIds().contains(keep)) {
                    org.getAdminIds().add(keep);
                    require(dao().saveOrganization(org), "organization " + org.getId().getValue());
                }
            }
        }
    }

    // ------------------------------------------------------------------ conversations

    /**
     * The duplicate's messages, photo comments and album photos become the keeper's, everywhere the duplicate
     * wrote: every trip chat, the comment thread of every photo in it or in its album (an album row outlives its
     * message, so a thread is found from the row as well), and the support channel.
     */
    private void moveChat() throws IOException {
        final PersonCascade cascade = removal.cascade();
        final Set<String> photoKeys = new LinkedHashSet<>();
        for (final Trip trip : cascade.everyTrip()) {
            final ChatChannel.Id channel = ChatChannel.Id.forTrip(trip.getId());
            final List<ChatMessage> messages = cascade.rawMessages(channel);
            photoKeys.addAll(cascade.photoKeys(trip.getId(), messages));
            reassign(channel, messages);
        }
        final ChatChannel.Id support = ChatChannel.Id.forSupport();
        reassign(support, cascade.rawMessages(support));
        for (final MediaItem item : removal.uploadsOf(duplicate)) {
            if (ChatPhotos.isChatSlot(item.getSlot())) {
                require(dao().saveMedia(item.withUploadedBy(keep.getValue())), "picture " + item.getId());
                if (item.getS3Key() != null) {
                    photoKeys.add(item.getS3Key());
                }
            }
        }
        for (final Map.Entry<ChatChannel.Id, List<ChatMessage>> thread
                : cascade.photoThreads(photoKeys).entrySet()) {
            reassign(thread.getKey(), thread.getValue());
        }
    }

    /** Re-points the duplicate's live messages among these of one channel. */
    private void reassign(final ChatChannel.Id channel, final List<ChatMessage> messages) throws IOException {
        for (final ChatMessage message : messages) {
            // Empty when the message is gone (expired or removed since the page: nothing to move) and also when
            // the write failed; a fresh read tells the two apart.
            if (dup.equals(message.getAuthorId()) && !message.isDeleted()
                    && dao().reassignChatMessageAuthor(channel, message.getId(), keep).isEmpty()
                    && stillTheirs(channel, message.getId())) {
                throw new IOException("Message " + message.getId().getValue() + " in " + channel.getValue()
                        + " was not moved.");
            }
        }
    }

    private boolean stillTheirs(final ChatChannel.Id channel, final ChatMessage.Id messageId) {
        return dao().getChatMessage(channel, messageId, Cached.NO)
                .filter(stored -> dup.equals(stored.getAuthorId()) && !stored.isDeleted()).isPresent();
    }

    /**
     * Joins the keeper to the chats the duplicate had joined that the keeper has no membership row in, where
     * {@link #keepersRow} gives them one ({@code join}; false when the chats' choice is to drop them), and in
     * either case passes on a moderator's REMOVAL of the duplicate ({@link #removedRow}).
     *
     * <p>Guest or plain is read off the duplicate's row, never off the {@code person:} reverse index: posting from
     * off the roster and redeeming an invite as a participant both write that index row beside a PLAIN row, and a
     * merge that took the index for "guest" handed the keeper a guest-marked row, which is a grant, in its place.
     */
    private void moveMemberships(final boolean join) throws IOException {
        final Instant now = Instant.now();
        final List<ChatChannel.Id> channels = new ArrayList<>();
        final Map<ChatChannel.Id, Trip> listed = new HashMap<>();
        for (final Trip trip : removal.cascade().everyTrip()) {
            channels.add(ChatChannel.Id.forTrip(trip.getId()));
            listed.put(ChatChannel.Id.forTrip(trip.getId()), trip);
        }
        channels.add(ChatChannel.Id.forSupport());
        final Set<ChatChannel.Id> indexed = new LinkedHashSet<>(dao().getGuestChatChannelIds(dup, Cached.NO));
        channels.addAll(indexed);
        for (final ChatChannel.Id channel : new LinkedHashSet<>(channels)) {
            final ChatMembership theirs = dao().getChatMembership(channel, dup, Cached.NO).orElse(null);
            // Only a chat the keeper has no row in: a row they left, or one a moderator removed them from, stands.
            if (theirs == null || dao().getChatMembership(channel, keep, Cached.NO).isPresent()) {
                continue;
            }
            final Trip trip = listed.computeIfAbsent(channel, this::tripOf);
            final ChatMembership row = rowFor(theirs, channel, trip, join, now);
            if (row == null) {
                continue;
            }
            if (row.isGuest() || indexed.contains(channel)) {
                // The reverse row is how a chat reached through no trip of theirs gets into their own chat list.
                require(dao().addGuestChatChannel(keep, channel), "guest channel " + channel);
            }
            require(dao().saveChatMembership(row), "chat membership " + channel);
        }
    }

    /** The keeper's row for the duplicate's, by its state: a removal always, a membership where chosen, else none. */
    private ChatMembership rowFor(final ChatMembership theirs, final ChatChannel.Id channel, final Trip trip,
            final boolean join, final Instant now) {
        if (theirs.getState() == ChatMembership.MemberState.REMOVED) {
            return removedRow(theirs, channel, trip, now);
        }
        return join && theirs.isJoined() ? keepersRow(theirs, channel, trip, now) : null;
    }

    /**
     * A moderator's removal of the duplicate, as the keeper's row. No row means JOINED for anyone with standing on
     * the trip, so a removal that stayed behind with the duplicate ended with the merge: the keeper took the place
     * on the roster and the person who had been removed read and posted again. Written whether or not the keeper
     * has that standing today, since a REMOVED row gets no mail and opens nothing, and it is what keeps the
     * removal true if they are put on the trip later.
     *
     * <p>It is the row {@link #keepersRow} would have given them, removed: an administrator's add-back only
     * flips the state ({@code ChatMembership.withRejoined}), so whatever is not on the row now is lost for good.
     * A guest added back without the guest mark would hold a JOINED row that mails them a chat they cannot open,
     * and a mute that was running when they were removed would be over. Where keepersRow gives none (no standing
     * came to the keeper, and no guest's row to keep), a plain row carries the rest.
     */
    private ChatMembership removedRow(final ChatMembership theirs, final ChatChannel.Id channel, final Trip trip,
            final Instant now) {
        final ChatMembership asJoined = keepersRow(theirs, channel, trip, now);
        final ChatMembership row = asJoined != null ? asJoined
                : carried(theirs, channel, false, theirs.getJoinedAt() == null ? now : theirs.getJoinedAt());
        return row.withRemoved(theirs.getLeftAt() == null ? now : theirs.getLeftAt(), theirs.getLeftReason(),
                theirs.getRemovedBy());
    }

    /** The trip of a chat the sweep's own list did not hold (a guest's chat on a trip outside it); null for none. */
    private Trip tripOf(final ChatChannel.Id channel) {
        return channel.tripIdOrNull() == null ? null : dao().getTrip(channel.tripIdOrNull(), Cached.NO).orElse(null);
    }

    /**
     * The keeper's row for one the duplicate holds, or null for none. A JOINED row gets the digest, {@code @all}
     * and push whether or not its holder may open the chat, and a guest-marked one is what admits someone who has
     * no standing on the trip, so for a trip's chat the row follows the keeper's OWN standing there as the merge
     * leaves it ({@link #belongs}):
     *
     * <ul>
     *   <li>with standing: a PLAIN row. From the duplicate's plain row, as it was; from a guest's, floored at the
     *       channel's creation and no longer guest-marked, as an invite redeemed by a participant writes it
     *       ({@code ChatJoin.admission}): a link must not become a grant that outlives the standing. Without the
     *       row such a keeper would open a chat whose history is limited to an empty thread, since no row means
     *       nothing is visible there, and a moderator's mute of the duplicate would end with the merge;
     *   <li>without, and the duplicate was a guest with no place on the trip either: the guest row, as it was,
     *       for a caller who reaches the trip's organization ({@link #reached}), and none for anyone else;
     *   <li>without otherwise: none. That is a place the merge left with the duplicate, and a plain row whose
     *       holder's standing (family, {@code tripView}) did not come to the keeper: a row there would mail a
     *       chat to someone who cannot open it.
     * </ul>
     *
     * <p>A chat that is no trip's passes as it was. Since a read receipt writes a roster member's row
     * ({@code ChatJoin.byReading}) nearly every traveler has one, where only someone who had set a preference or
     * posted from off the roster did (review of the durable cursor, 2026-12-26).
     */
    private ChatMembership keepersRow(final ChatMembership theirs, final ChatChannel.Id channel, final Trip trip,
            final Instant now) {
        final Instant first = theirs.getJoinedAt() == null ? now : theirs.getJoinedAt();
        if (channel.tripIdOrNull() == null) {
            return carried(theirs, channel, theirs.isGuest(), first);
        }
        final List<Person.Id> roster = trip == null || trip.getPeople() == null ? List.of() : trip.getPeople();
        if (belongs(channel.tripIdOrNull(), roster)) {
            return carried(theirs, channel, false, theirs.isGuest()
                    ? ChatJoin.floor(dao().getChatChannel(channel, Cached.NO).orElse(null), now) : first);
        }
        // A guest's row is a grant in the trip's organization, so it passes only for a caller who reaches it. The
        // sheet refuses a merge that names a chat of an organization out of reach, but only counts a chat that
        // has no organization (a trip older than the rule, or one that is gone): that one is asked here.
        return theirs.isGuest() && !roster.contains(dup) && reached(trip) ? carried(theirs, channel, true, first)
                : null;
    }

    /**
     * The keeper's own standing on a trip once the duplicate is gone ({@link ChatStanding#own}): judged on the
     * roster as {@link #trips} left it WITHOUT the duplicate, who is still on it where the place was dropped and
     * is about to be removed, so a keeper who joined the duplicate's family does not stand on the duplicate's own
     * place; and on {@link #keeper} as this merge holds it, whose new family is not saved until the end. Never
     * {@code ChatCommands.isTripMember}: the caller is an administrator, and it would say yes for anybody.
     */
    private boolean belongs(final String tripId, final List<Person.Id> roster) {
        return ChatStanding.own(tripId, roster.stream().filter(id -> !dup.equals(id)).toList(), keep, keeper);
    }

    /**
     * The duplicate's row as the keeper's, the keeper being the same person: role, mute (the person a moderator
     * muted is the person who stays), preferences, look, the invite that let them in, and how far they had read.
     * The cursor comes through the DAO's own read, not off the row: the cached one outranks the row's and may be
     * newer. A row floored at the merge instead of {@code since} would hide everything earlier from them the day
     * the chat's history is limited, because the roster backfill skips anyone who has a row.
     */
    private ChatMembership carried(final ChatMembership theirs, final ChatChannel.Id channel, final boolean guest,
            final Instant since) {
        return ChatMembership.joining(channel, keep, since)
                .withProvenance(guest, theirs.getInvitedVia())
                .withRole(theirs.getRole())
                .withMute(theirs.getMutedUntil(), theirs.getMutedBy(), theirs.getMuteReason())
                .withNotify(theirs.getNotify())
                .withAppearance(theirs.getAppearance())
                .withLastRead(dao().getChatCursor(channel, dup, Cached.NO).orElse(null));
    }

    // ------------------------------------------------------------------ created and person data

    /**
     * Library pictures and lodging reservations the duplicate created now name the keeper. Chat-album photos are
     * not these: the CHAT choice decides them ({@link #moveChat}).
     */
    private void creditCreated() throws IOException {
        for (final MediaItem item : removal.uploadsOf(duplicate)) {
            if (!ChatPhotos.isChatSlot(item.getSlot())) {
                require(dao().saveMedia(item.withUploadedBy(keep.getValue())), "picture " + item.getId());
            }
        }
        for (final Trip trip : removal.cascade().everyTrip()) {
            for (final Reservation res : dao().getReservations(trip.getId(), Cached.NO)) {
                if (dup.equals(res.getCreatedBy())) {
                    res.setCreatedBy(keep);
                    if (!Boolean.TRUE.equals(dao().saveReservation(res))) {
                        throw new IOException("Reservation " + res.getId() + " was not credited.");
                    }
                }
            }
        }
    }

    /**
     * To-do progress, notes and the block list: each row the keeper does not have is copied; the two block lists
     * are combined.
     */
    private void combinePersonData() throws IOException {
        final Map<DataId, PersonDataValue> mine = dao().getPersonDataValues(keep, Cached.NO);
        for (final PersonDataValue theirs : dao().getPersonDataValues(dup, Cached.NO).values()) {
            if (BlockListCommands.BLOCK_LIST_ID.equals(theirs.getDataId())) {
                final BlockListCommands blocks = new BlockListCommands();
                for (final Person.Id blocked : blocks.blockedBy(dup)) {
                    if (!blocked.equals(keep)) {
                        require(blocks.block(keep, blocked), "the block list of the person who stays");
                    }
                }
            } else if (PushDevices.PUSH_DEVICES_ID.equals(theirs.getDataId())) {
                // The duplicate's phones: their sign-in is revoked, so pushes to them would reach nobody signed in.
                continue;
            } else if (!mine.containsKey(theirs.getDataId())) {
                require(dao().savePersonDataValue(PersonDataValue.builder().userId(keep).dataId(theirs.getDataId())
                        .type(theirs.getType()).content(keepersContent(theirs)).build()),
                        "person data " + theirs.getDataId());
            }
        }
    }

    /**
     * A to-do the keeper already holds can name the duplicate as its owner too: one an earlier run of this merge
     * copied before the owner followed (every step runs twice), or one staff assigned. The copy above skips a row
     * the keeper has, so those are put right here, whatever was chosen for the duplicate's own rows.
     */
    private void ownTodos() throws IOException {
        for (final PersonDataValue own : dao().getPersonDataValues(keep, Cached.NO).values()) {
            if (TodoStatus.TODO_PERSON_DATA_VALUE_TYPE.equals(own.getType())
                    && dup.equals(TodoStatus.ownerIn(own.getContent()))) {
                require(dao().savePersonDataValue(PersonDataValue.builder().userId(keep).dataId(own.getDataId())
                        .type(own.getType()).content(TodoStatus.contentWithOwner(own.getContent(), dup, keep))
                        .build()), "person data " + own.getDataId());
            }
        }
    }

    /**
     * What a copied row holds: a to-do the duplicate owned is the keeper's to change, since a to-do's status
     * answers only to its owner or an admin. Everything else is copied as it is.
     */
    private Object keepersContent(final PersonDataValue theirs) {
        return TodoStatus.TODO_PERSON_DATA_VALUE_TYPE.equals(theirs.getType())
                ? TodoStatus.contentWithOwner(theirs.getContent(), dup, keep) : theirs.getContent();
    }
}
