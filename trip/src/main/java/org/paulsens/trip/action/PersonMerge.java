package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatAttachment;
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
        for (final String field : plan.takeFields()) {
            if (PersonRemovalCommands.MERGE_FIELDS.contains(field)) {
                PersonRemovalCommands.takeField(keeper, duplicate, field);
            }
        }
        // Organizations first: a trip's roster refuses anyone who is not a member of its organization.
        organizations();
        trips();
        if (moves("TRANSACTIONS")) {
            refileTransactions();
        }
        if (moves("STORE_ORDERS")) {
            moveStoreOrders();
        }
        family();
        if (moves("PRIVILEGES")) {
            for (final Privilege row : removal.cascade().privilegesNaming(dup)) {
                if (!row.getPeople().contains(keep)) {
                    require(dao().savePrivilege(row.withNewPerson(keep)), "privilege " + row.getId());
                }
            }
        }
        if (moves("CHAT")) {
            moveChat();
        }
        if (moves("CHAT_MEMBERSHIPS")) {
            moveMemberships();
        }
        if (moves("BLOCKED_BY")) {
            final BlockListCommands blocks = new BlockListCommands();
            for (final Person.Id other : removal.cascade().neighbours(duplicate)) {
                if (!other.equals(keep) && blocks.isBlocked(other, dup)) {
                    blocks.block(other, keep);
                }
            }
        }
        if (moves("CREATED")) {
            creditCreated();
        }
        if (moves("PERSON_DATA")) {
            combinePersonData();
        }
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
            final String tripCode = ended ? (movePast ? PersonRemovalCommands.MOVE : null)
                    : code("TRIP:" + trip.getId());
            if (PersonRemovalCommands.USE.equals(tripCode)) {
                // The duplicate's registration replaces the keeper's: the keeper's goes first.
                if (dao().getRegistration(trip.getId(), keep, Cached.NO).isPresent()
                        && !Boolean.TRUE.equals(dao().deleteRegistration(trip.getId(), keep))) {
                    throw new IOException("The registration of the person who stays was not removed.");
                }
                moveTrip(trip);
            } else if (PersonRemovalCommands.MOVE.equals(tripCode)) {
                moveTrip(trip);
            }
            final String roomCode = ended
                    ? (inventory.finding("ROOMS_PAST") == null ? null : PersonRemovalCommands.MOVE)
                    : code("ROOM:" + trip.getId());
            if (PersonRemovalCommands.MOVE.equals(roomCode)) {
                moveRooms(trip.getId());
            }
        }
    }

    /** Registration (unless the keeper has one), roster and staff seats, and event sign-ups and notes. */
    private void moveTrip(final Trip trip) throws IOException {
        final Registration reg = dao().getRegistration(trip.getId(), dup, Cached.NO).orElse(null);
        if (reg != null && dao().getRegistration(trip.getId(), keep, Cached.NO).isEmpty()) {
            final Registration moved = new Registration(reg.getTripId(), keep, reg.getCreated(), reg.getStatus(),
                    reg.getOptions(), reg.getPaymentId(), reg.getTicketCode(), reg.getRegistrationType(),
                    reg.getPriceBreakdown(), reg.getAttestations(), reg.getCheckedInAt(), reg.getCheckedInBy(),
                    reg.getBadgePrintedAt());
            if (!Boolean.TRUE.equals(dao().saveRegistration(moved))) {
                throw new IOException("The registration on trip " + trip.getId() + " was not moved.");
            }
        }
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
        // A coordinator seat carries standing (a facilitator manages the trip's reminders), so it passes on only
        // for a caller who manages the trip's organization; otherwise it goes with the duplicate.
        final boolean seats = removal.callerManagesTrip(trip);
        if (seats && trip.getDirectorIds() != null && trip.getDirectorIds().contains(dup)) {
            trip.addDirectorId(keep);
            changed = true;
        }
        if (seats && trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(dup)) {
            trip.addFacilitatorId(keep);
            changed = true;
        }
        for (final TripEvent event : trip.getTripEvents()) {
            moveEvent(event);
        }
        if (changed && !Boolean.TRUE.equals(dao().saveTrip(trip))) {
            throw new IOException("Trip " + trip.getId() + " was not saved after the merge.");
        }
    }

    private void moveEvent(final TripEvent event) throws IOException {
        final boolean participant = event.getParticipants() != null && event.getParticipants().contains(dup);
        final String note = event.getPrivNotes().get(dup);
        if (!participant && note == null) {
            return;
        }
        if (participant && !event.getParticipants().contains(keep)) {
            final List<Person.Id> participants = new ArrayList<>(event.getParticipants());
            participants.add(keep);
            event.setParticipants(participants);
        }
        if (note != null) {
            // A merge run again after a stop part way must not append the same note twice.
            event.getPrivNotes().merge(keep, note,
                    (mine, theirs) -> mine.equals(theirs) || mine.endsWith("\n" + theirs) ? mine
                            : mine + "\n" + theirs);
        }
        if (!Boolean.TRUE.equals(dao().saveTripEvent(event))) {
            throw new IOException("Trip event " + event.getId() + " was not saved after the merge.");
        }
    }

    private void moveRooms(final String tripId) throws IOException {
        if (PersonRemovalCommands.keeperSleepsElsewhere(tripId, dup, keep)) {
            return;
        }
        for (final Reservation res : dao().getReservations(tripId, Cached.NO)) {
            if (res.getOccupants() != null && res.getOccupants().contains(dup)) {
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
     * Re-files every live transaction under the keeper (owner decision 2026-12-19, option b): a NEW row with the
     * same id (a per-person id re-pointed at the keeper, {@link PersonRemovalCommands#keeperTxId}), amount, date and
     * organization under the keeper, then the old row soft-deleted. Nothing is
     * destroyed; the old row stays, hidden, and its note names where it went. A shared row's other members have
     * their copy's group re-pointed too, so its split is unchanged.
     */
    private void refileTransactions() throws IOException {
        final LocalDateTime now = LocalDateTime.now();
        for (final Transaction tx : removal.transactionsOf(dup)) {
            final List<Person.Id> group = repoint(tx.getGroupPeople());
            final String keepersId = PersonRemovalCommands.keeperTxId(tx.getTxId(), dup, keep);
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
            tx.setDeleted(now);
            tx.setNote(noteWithMove(tx.getNote()));
            if (!Boolean.TRUE.equals(dao().saveTransaction(tx))) {
                throw new IOException("Transaction " + tx.getTxId() + " was not closed after re-filing.");
            }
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
                dao().removeBinding(from, BindingType.TRANSACTION, dest, destType, true);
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

    private String noteWithMove(final String note) {
        final String moved = "[re-filed to " + keep.getValue() + " by merge]";
        return note == null || note.isBlank() ? moved : note + " " + moved;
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
        if (family == null || (keeper.getFamilyId() != null && !keeper.getFamilyId().equals(family.getId()))) {
            return;
        }
        final boolean joining = !family.getMemberIds().contains(keep);
        if (joining) {
            family.getMemberIds().add(keep);
        }
        // The duplicate's manager seat passes to the keeper, in their family or the one the keeper just joined:
        // the removal that follows takes the duplicate's seat, and a family must keep a manager.
        if (family.isManager(dup) && !family.isManager(keep)) {
            family.getManagerIds().add(keep);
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
        if (joining) {
            managersGain(family);
        }
    }

    /** Every other manager of the family now manages the keeper, as {@code FamilyCommands} does for a new member. */
    private void managersGain(final Family family) throws IOException {
        for (final Person.Id managerId : family.getManagerIds()) {
            if (managerId.equals(keep) || managerId.equals(dup)) {
                continue;
            }
            final Person manager = dao().getPerson(managerId, Cached.NO).orElse(null);
            if (manager != null && !manager.getManagedUsers().contains(keep)) {
                manager.getManagedUsers().add(keep);
                if (!Boolean.TRUE.equals(dao().savePerson(manager))) {
                    throw new IOException("Family manager " + managerId.getValue() + " was not saved.");
                }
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
        if (!moves("ORG_MEMBERSHIPS")) {
            return;
        }
        for (final Organization.Id orgId : duplicate.getOrgIds()) {
            joinOrganization(orgId);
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
     * wrote: every trip chat, the photo threads of its photos, and the support channel.
     */
    private void moveChat() throws IOException {
        for (final Trip trip : removal.cascade().everyTrip()) {
            final Set<String> photoKeys = new LinkedHashSet<>();
            reassign(ChatChannel.Id.forTrip(trip.getId()), photoKeys);
            for (final String key : photoKeys) {
                reassign(ChatChannel.Id.forPhoto(key), null);
            }
        }
        reassign(ChatChannel.Id.forSupport(), null);
        for (final MediaItem item : removal.uploadsOf(duplicate)) {
            if (ChatPhotos.isChatSlot(item.getSlot())) {
                require(dao().saveMedia(item.withUploadedBy(keep.getValue())), "picture " + item.getId());
                if (item.getS3Key() != null) {
                    // The album row outlives its message, so its comment thread is found from the row as well.
                    reassign(ChatChannel.Id.forPhoto(item.getS3Key()), null);
                }
            }
        }
    }

    /** Re-points the duplicate's live messages in one channel; collects every photo key seen there. */
    private void reassign(final ChatChannel.Id channel, final Set<String> photoKeys) throws IOException {
        for (final ChatMessage message : removal.cascade().rawMessages(channel)) {
            if (photoKeys != null) {
                for (final ChatAttachment attachment : message.getAttachments()) {
                    if (attachment.getS3Key() != null) {
                        photoKeys.add(attachment.getS3Key());
                    }
                }
            }
            if (dup.equals(message.getAuthorId()) && !message.isDeleted()) {
                // Empty only when the message is gone (expired or removed since the page): nothing to move.
                dao().reassignChatMessageAuthor(channel, message.getId(), keep);
            }
        }
    }

    /** Joins the keeper to every chat the duplicate had joined that the keeper has no membership row in. */
    private void moveMemberships() throws IOException {
        final Instant now = Instant.now();
        final List<ChatChannel.Id> channels = new ArrayList<>();
        for (final Trip trip : removal.cascade().everyTrip()) {
            channels.add(ChatChannel.Id.forTrip(trip.getId()));
        }
        channels.add(ChatChannel.Id.forSupport());
        final Set<ChatChannel.Id> guestOf = new LinkedHashSet<>(dao().getGuestChatChannelIds(dup, Cached.NO));
        channels.addAll(guestOf);
        for (final ChatChannel.Id channel : new LinkedHashSet<>(channels)) {
            final ChatMembership theirs = dao().getChatMembership(channel, dup, Cached.NO)
                    .filter(ChatMembership::isJoined).orElse(null);
            // Only a chat the keeper has no row in: a row they left, or one a moderator removed them from, stands.
            if (theirs == null || dao().getChatMembership(channel, keep, Cached.NO).isPresent()) {
                continue;
            }
            if (guestOf.contains(channel)) {
                require(dao().addGuestChatChannel(keep, channel), "guest channel " + channel);
                require(dao().saveChatMembership(ChatMembership.guestJoining(channel, keep, now,
                        theirs.getInvitedVia())), "chat membership " + channel);
            } else {
                require(dao().saveChatMembership(ChatMembership.joining(channel, keep, now)
                        .withRole(theirs.getRole())), "chat membership " + channel);
            }
        }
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
                        blocks.block(keep, blocked);
                    }
                }
            } else if (PushDevices.PUSH_DEVICES_ID.equals(theirs.getDataId())) {
                // The duplicate's phones: their sign-in is revoked, so pushes to them would reach nobody signed in.
                continue;
            } else if (!mine.containsKey(theirs.getDataId())) {
                require(dao().savePersonDataValue(PersonDataValue.builder().userId(keep).dataId(theirs.getDataId())
                        .type(theirs.getType()).content(theirs.getContent()).build()),
                        "person data " + theirs.getDataId());
            }
        }
    }
}
