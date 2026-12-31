package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.StructuredTaskScope;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PrivacySettings;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.reminder.TripTriggers;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobStatus;
import org.paulsens.trip.schedule.Scheduler;
import org.paulsens.trip.security.RememberMeService;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.ParallelReads;
import org.paulsens.trip.util.Util;

/**
 * The steps that take a person out of every store, shared by self-service account deletion
 * ({@link AccountDeletionCommands}) and an admin's removal or merge ({@link PersonRemovalCommands};
 * {@code docs/person-delete.md}). Each step is idempotent, so a cascade that stopped half way finishes on a re-run.
 * The two callers differ only in {@link Words}: self-service erases what the person wrote (decided 2026-09-13), an
 * admin removal keeps it under "Deleted Account" (owner decision 2026-12-19).
 */
@Slf4j
final class PersonCascade {

    /** What happens to the person's chat messages, album photos, comments and reactions. */
    enum Words {
        /** Tombstoned and their photos removed: self-service deletion. */
        ERASE,
        /** Left in place; the author reads "Deleted Account" once the person row is scrubbed. */
        KEEP
    }

    static final String DELETED_FIRST = "Deleted";
    static final String DELETED_LAST = "Account";
    static final String DELETED_NAME = DELETED_FIRST + " " + DELETED_LAST;
    /** A page of chat rows, and how many pages one channel walk reads at most (100,000 rows). */
    private static final int PAGE = 200;
    private static final int MAX_PAGES = 500;
    /** How many photo threads are read at once: the reads share the DynamoDB connection pool with every request. */
    private static final int THREADS_AT_ONCE = 8;
    /** How many trips {@link #tripFacts} reads at once; a trip's own reads follow one another. */
    private static final int TRIPS_AT_ONCE = 8;

    /** One person and the trips their sweeps visit in place of every trip. */
    private record Named(Person.Id person, List<String> tripIds) {
    }

    /**
     * Bound by {@link #onTrips} alone, for a bulk run from an operator's machine, where a sweep that asks every
     * trip one question after another takes minutes for each person. A request never has it bound, so the page's
     * removal and every merge walk every trip.
     */
    private static final ScopedValue<Named> NAMED = ScopedValue.newInstance();
    private static final String NOT_THEIRS = "A sweep narrowed to one person's trips was asked about somebody else.";

    private final Supplier<ChatCommands> chatSource;
    private final Supplier<PhotoChatCommands> photoChatSource;
    private final Supplier<ProfilePhotoCommands> profilePhotoSource;
    private final Supplier<TokenService> tokenSource;
    private final Supplier<DAO> daoSource;

    PersonCascade(final Supplier<ChatCommands> chatSource, final Supplier<PhotoChatCommands> photoChatSource,
            final Supplier<ProfilePhotoCommands> profilePhotoSource, final Supplier<TokenService> tokenSource,
            final Supplier<DAO> daoSource) {
        this.chatSource = chatSource;
        this.photoChatSource = photoChatSource;
        this.profilePhotoSource = profilePhotoSource;
        this.tokenSource = tokenSource;
        this.daoSource = daoSource;
    }

    private DAO dao() {
        return daoSource.get();
    }

    // ------------------------------------------------------------------ access

    /**
     * Password, passkeys, bearer tokens, remember-me: nothing signs in as this person after this. The login
     * row is removed straight through the DAO, owner-checked: {@code PassCommands.deleteCreds} reads the row
     * through a JSF-admin-view gate that no REST call satisfies, and refuses any login that is not a plain user
     * one, so through it the password row outlived the account (2026-09-16). A row that will not go is fatal: an
     * account that is "deleted" but still signs in is the one outcome worse than a failed deletion.
     */
    void revokeAccess(final Person person, final AuditActor who) throws IOException {
        tokenSource.get().revokeAllFor(person.getId());
        for (final PasskeyCredential passkey : dao().getPasskeysForUser(person.getId(), Cached.NO)) {
            dao().deletePasskey(passkey.getCredentialId(), person.getId());
        }
        final String email = person.getEmail();
        if (email == null || email.isBlank()) {
            return;   // a created family member: never had a login
        }
        final Creds login = dao().getCredsForCodeLogin(email, Cached.NO);
        if (login == null || !person.getId().equals(login.getUserId())) {
            return;   // no login, or the address already belongs to somebody else's login: not ours to remove
        }
        final boolean removed = Boolean.TRUE.equals(dao().removeCredsForAccountDeletion(email, person.getId()));
        Audit.builder(AuditAction.DELETE_CREDS, AuditOutcome.of(removed))
                .actor(who)
                .targetPerson(email, person.getId().getValue())
                .message((removed ? "Removed" : "Could not remove") + " credentials for " + email
                        + " (account deletion)")
                .log();
        if (!removed) {
            throw new IOException("The login row for " + email + " was not removed.");
        }
        RememberMeService.getInstance().revokeAllFor(person.getId());
    }

    // ------------------------------------------------------------------ presence

    /**
     * Chat (per {@code words}), drafts, chat memberships and guest rows, profile pictures, person data, other
     * people's block lists, and privileges.
     */
    void erasePresence(final Person person, final AuditActor who, final Words words) {
        final Person.Id me = person.getId();
        final Caller self = Caller.forActor(new AuditActor(Util.orDefault(person.getEmail(), ""), me.getValue()));
        final ChatCommands chat = chatSource.get();
        final PhotoChatCommands photoChat = photoChatSource.get();
        // Every trip's chat as STORED, never the person's own view (myChats): a chat they left, were removed
        // from or that an admin switched off is one they can no longer read, and still holds their words.
        // Erased words are looked for in every chat: one that holds no row of the writer can still hold them.
        for (final Trip trip : words == Words.ERASE ? everyTrip() : tripsToSweep(me)) {
            final ChatChannel channel = dao().getChatChannel(ChatChannel.Id.forTrip(trip.getId()), Cached.NO)
                    .orElse(null);
            if (channel != null) {
                leaveChannel(trip, channel, me, chat, photoChat, who, words);
            }
        }
        leaveSupport(me, who, words);
        for (final ChatChannel.Id guestOf : dao().getGuestChatChannelIds(me, Cached.NO)) {
            dao().removeGuestChatChannel(me, guestOf);
        }
        final ProfilePhotoCommands profilePhotos = profilePhotoSource.get();
        for (int slot = 1; slot <= ProfilePhotos.MAX_SLOTS; slot++) {
            profilePhotos.deleteSlotFor(self, person, slot);
        }
        forgetPersonData(person);
        revokePrivileges(me);
    }

    /** Their person-data rows (to-dos, notes, block list, push devices), and their place on others' block lists. */
    void forgetPersonData(final Person person) {
        final Person.Id me = person.getId();
        for (final DataId dataId : new ArrayList<>(dao().getPersonDataValues(me, Cached.NO).keySet())) {
            dao().deletePersonDataValue(me, dataId);
        }
        leaveBlockLists(person);
    }

    /**
     * One trip chat. Self-service: their messages tombstoned (photos removed everywhere), their album photos,
     * comments and reactions gone. Admin: the words stay. Both: their draft dropped and their membership LEFT.
     * The words are erased, never copied: the moderation path ({@code ChatCommands.deleteMessage}) audits a
     * snippet of each body, so erasure tombstones directly and writes one line per chat that counts what went.
     */
    private void leaveChannel(final Trip trip, final ChatChannel channel, final Person.Id me,
            final ChatCommands chat, final PhotoChatCommands photoChat, final AuditActor who, final Words words) {
        if (words == Words.ERASE) {
            eraseWords(trip, channel, me, photoChat, who);
        }
        dao().deleteChatDraft(channel.getId(), me);
        if (dao().getChatMembership(channel.getId(), me, Cached.NO).isPresent()
                || (trip.getPeople() != null && trip.getPeople().contains(me))) {
            chat.leave(trip.getId(), me, who);
        }
    }

    private void eraseWords(final Trip trip, final ChatChannel channel, final Person.Id me,
            final PhotoChatCommands photoChat, final AuditActor who) {
        // Read as stored, not as the person would see it: a message the channel's retention or join date now
        // hides is still a row, and would come back into view if an admin later lengthened the retention.
        final List<ChatMessage> stored = rawMessages(channel.getId());
        // Before anything goes: a tombstone clears its message's attachments, and the album rows are deleted below.
        final Set<String> photoKeys = photoKeys(trip.getId(), stored);
        int messages = 0;
        for (final ChatMessage message : stored) {
            if (me.equals(message.getAuthorId()) && !message.isDeleted() && erase(channel.getId(), message, me)) {
                messages++;
            }
        }
        ChatPhotos.getChatPhotos().deleteAlbumPhotosBy(trip.getId(), me);
        int comments = 0;
        for (final String key : photoKeys) {
            comments += eraseComments(photoChat, key, me);
            dao().deleteChatReactionsBy(ChatChannel.Id.forPhoto(key), me);
        }
        dao().deleteChatReactionsBy(channel.getId(), me);
        auditErased(channel.getId(), messages, comments, me, who);
    }

    /**
     * Every message in a channel as stored, newest first, up to {@code MAX_PAGES} pages: the one walk the removal
     * inventory counts with, the cascade erases with and the merge re-points with, so all three see the same rows.
     */
    List<ChatMessage> rawMessages(final ChatChannel.Id channel) {
        final List<ChatMessage> out = new ArrayList<>();
        ChatMessage.Id before = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            final List<ChatMessage> batch = dao().getRawChatMessagesBefore(channel, before, PAGE, Cached.NO);
            out.addAll(batch);
            if (batch.size() < PAGE) {
                break;
            }
            before = batch.getLast().getId();
        }
        return out;
    }

    /**
     * Every photo whose comment thread belongs to a trip's chat: each one these messages of it carry, and each row of
     * its album, since an album photo outlives its message (chat retention). The inventory counts, the merge moves and
     * self-service erases the comments of this one list, so none of them can miss a thread another one finds.
     */
    Set<String> photoKeys(final String tripId, final List<ChatMessage> messages) {
        final Set<String> keys = new LinkedHashSet<>();
        for (final ChatMessage message : messages) {
            for (final ChatAttachment attachment : message.getAttachments()) {
                keys.add(attachment.getS3Key());
            }
        }
        for (final MediaItem row : dao().getMediaInSlot(ChatPhotos.slotFor(tripId), Cached.NO)) {
            keys.add(row.getS3Key());
        }
        keys.remove(null);
        return keys;
    }

    /**
     * Each photo's comment thread as stored, read {@link #THREADS_AT_ONCE} at a time: an album holds hundreds of
     * photos, and one after another they held up the page. A photo's channel row says nothing about comments (sending
     * the photo makes it), so every thread is read.
     */
    Map<ChatChannel.Id, List<ChatMessage>> photoThreads(final Set<String> photoKeys) {
        final Semaphore permits = new Semaphore(THREADS_AT_ONCE);
        final Map<ChatChannel.Id, StructuredTaskScope.Subtask<List<ChatMessage>>> reads = new LinkedHashMap<>();
        try (var scope = StructuredTaskScope.open()) {
            for (final String key : photoKeys) {
                final ChatChannel.Id thread = ChatChannel.Id.forPhoto(key);
                reads.put(thread, scope.fork(() -> readThread(thread, permits)));
            }
            scope.join();
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while reading photo comments", ex);
        }
        final Map<ChatChannel.Id, List<ChatMessage>> out = new LinkedHashMap<>();
        reads.forEach((thread, read) -> out.put(thread, read.get()));
        return out;
    }

    private List<ChatMessage> readThread(final ChatChannel.Id thread, final Semaphore permits)
            throws InterruptedException {
        permits.acquire();
        try {
            return rawMessages(thread);
        } finally {
            permits.release();
        }
    }

    /**
     * The site's technical-support channel: no trip, so no roster. Self-service erases their words there too,
     * which the trip walk used to miss; both drop their draft and their admin seat (a JOINED row).
     */
    private void leaveSupport(final Person.Id me, final AuditActor who, final Words words) {
        final ChatChannel.Id support = ChatChannel.Id.forSupport();
        if (words == Words.ERASE) {
            int messages = 0;
            for (final ChatMessage message : rawMessages(support)) {
                if (me.equals(message.getAuthorId()) && !message.isDeleted() && erase(support, message, me)) {
                    messages++;
                }
            }
            dao().deleteChatReactionsBy(support, me);
            auditErased(support, messages, 0, me, who);
        }
        dao().deleteChatDraft(support, me);
        dao().getChatMembership(support, me, Cached.NO)
                .filter(ChatMembership::isJoined)
                .ifPresent(row -> dao().saveChatMembership(row.withLeft(Instant.now(), "account removed")));
    }

    private static void auditErased(final ChatChannel.Id channel, final int messages, final int comments,
            final Person.Id me, final AuditActor who) {
        if (messages + comments > 0) {
            Audit.builder(AuditAction.CHAT_ADMIN, AuditOutcome.SUCCESS)
                    .actor(who)
                    .target(AuditEventBuilder.TARGET_CHAT_CHANNEL, channel.getValue())
                    .message("account deletion: erased " + messages + " message(s) and " + comments
                            + " photo comment(s) by " + me.getValue())
                    .log();
        }
    }

    /** Tombstones one of their messages and removes its photos everywhere; true when it was erased. */
    private boolean erase(final ChatChannel.Id channel, final ChatMessage message, final Person.Id me) {
        // Taken before the write: the tombstone clears the stored message's attachments.
        final List<ChatAttachment> photos = List.copyOf(message.getAttachments());
        if (dao().tombstoneChatMessage(channel, message.getId(), me.getValue()).isEmpty()) {
            return false;
        }
        ChatPhotos.getChatPhotos().deleteEverywhere(photos);
        return true;
    }

    /** Tombstones their comments on one photo's thread; the number erased. */
    private int eraseComments(final PhotoChatCommands photoChat, final String key, final Person.Id me) {
        final ChatChannel.Id thread = ChatChannel.Id.forPhoto(key);
        int erased = 0;
        ChatMessage.Id before = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            final ChatPage comments = photoChat.thread(key, before, PAGE);
            for (final ChatMessage comment : comments.getMessages()) {
                if (me.equals(comment.getAuthorId()) && !comment.isDeleted()
                        && dao().tombstoneChatMessage(thread, comment.getId(), me.getValue()).isPresent()) {
                    erased++;
                }
            }
            if (!comments.isHasMore() || comments.getCursor() == null) {
                break;
            }
            before = comments.getCursor();
        }
        if (erased > 0) {
            dao().invalidatePhotoChatMeta(key);
        }
        return erased;
    }

    /**
     * Takes the person off other people's block lists. The candidates are everyone who shares an organization
     * or a trip with them, the only people a chat could have put them in front of; a block list is one
     * person-data row, so a site-wide scan is never needed.
     */
    private void leaveBlockLists(final Person person) {
        final BlockListCommands blocks = new BlockListCommands();
        for (final Person.Id other : neighbours(person)) {
            if (blocks.isBlocked(other, person.getId())) {
                blocks.unblock(other, person.getId());
            }
        }
    }

    /** Everyone sharing an organization or a trip roster with this person, not the person themself. */
    Set<Person.Id> neighbours(final Person person) {
        final Set<Person.Id> out = new LinkedHashSet<>();
        for (final Organization.Id orgId : person.getOrgIds()) {
            for (final OrgMember member : dao().getOrgMembers(orgId, Cached.NO)) {
                out.add(member.getPersonId());
            }
        }
        for (final Trip trip : dao().listTripsForPerson(everyOrg(), person.getId(), Cached.NO)) {
            if (trip.getPeople() != null) {
                out.addAll(trip.getPeople());
            }
        }
        out.remove(person.getId());
        out.remove(null);
        return out;
    }

    /**
     * Global, per-trip and per-organization grants alike, on EVERY trip and organization: a grant on a trip the
     * person was never rostered for (a trip manager, a finance viewer) is the row the old roster-only sweep missed.
     */
    void revokePrivileges(final Person.Id me) {
        for (final Privilege row : privilegesNaming(me)) {
            dao().savePrivilege(row.withoutPerson(me));
        }
    }

    /** Every privilege row that names this person. */
    List<Privilege> privilegesNaming(final Person.Id me) {
        final List<Privilege> rows = new ArrayList<>(dao().getGlobalPrivileges(Cached.NO));
        for (final Trip trip : tripsToSweep(me)) {
            rows.addAll(dao().getTripPrivileges(trip.getId(), Cached.NO));
        }
        for (final Organization org : dao().getOrganizations(Cached.NO)) {
            rows.addAll(dao().getTripPrivileges(org.getId().getValue(), Cached.NO));
        }
        final List<Privilege> out = new ArrayList<>();
        for (final Privilege row : rows) {
            if (row.getPeople() != null && row.getPeople().contains(me)) {
                out.add(row);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ trips

    /**
     * Registrations, seats, events, rooms and reminder records, on every trip. Every trip is walked rather than
     * the membership index, because a PENDING registration is not membership: that is exactly the row that used
     * to survive.
     */
    void leaveTrips(final Person person) throws IOException {
        final Person.Id me = person.getId();
        final String address = ownAddress(person);
        for (final Trip trip : tripsToSweep(me)) {
            // The record of reminder emails (docs/reminders.md) holds a name and the address mailed. Every trip
            // is checked, not only the person's own: a family manager's address is on their dependents' rows.
            dao().scrubReminderSends(trip.getId(), me, address, DELETED_NAME);
            if (dao().getRegistration(trip.getId(), me, Cached.NO).isPresent()
                    && !Boolean.TRUE.equals(dao().deleteRegistration(trip.getId(), me))) {
                throw new IOException("The registration on trip " + trip.getId() + " was not deleted.");
            }
            for (final TripEvent event : trip.getTripEvents()) {
                leaveEvent(event, me);
            }
            leaveRooms(trip.getId(), me);
            cancelWaitingSends(trip.getId(), me);
            if (leaveRoster(trip, me) && !Boolean.TRUE.equals(dao().saveTrip(trip))) {
                throw new IOException("Trip " + trip.getId() + " was not saved after removing the person.");
            }
        }
        leaveOutreach(person);
    }

    /** Takes them out of every room on the trip; the reservation itself stays (it is the lodging's record). */
    private void leaveRooms(final String tripId, final Person.Id me) throws IOException {
        for (final Reservation res : dao().getReservations(tripId, Cached.NO)) {
            if (res.getOccupants() != null && res.getOccupants().contains(me)) {
                final List<Person.Id> occupants = new ArrayList<>(res.getOccupants());
                occupants.remove(me);
                res.setOccupants(occupants);
                if (!Boolean.TRUE.equals(dao().saveReservation(res))) {
                    throw new IOException("Reservation " + res.getId() + " was not saved after removing the person.");
                }
            }
        }
    }

    /**
     * Trip messages waiting to go to this person ({@code reminder/TriggeredSend}). They would re-check and skip
     * at run time; canceling them now keeps the Communications page from listing a send to nobody.
     */
    private void cancelWaitingSends(final String tripId, final Person.Id me) {
        final Scheduler scheduler = new Scheduler();
        for (final Job job : waitingSends(tripId)) {
            if (waitsFor(job, me)) {
                scheduler.cancel(job.getJobId());
            }
        }
    }

    /** The trip's messages still waiting to go to somebody. */
    private static List<Job> waitingSends(final String tripId) {
        return new Scheduler().listFor(TripTriggers.ownerOf(tripId)).stream()
                .filter(job -> job.getStatus() == JobStatus.PENDING).toList();
    }

    private static boolean waitsFor(final Job job, final Person.Id me) {
        return job.getPayload() != null && me.getValue().equals(job.getPayload().get(TripTriggers.PERSON_ID));
    }

    /**
     * Every organization's "Can we help you?" record (docs/reminders.md, "Organization messages"): their sent
     * rows lose the name and address, as a trip's do, and their stop row goes. EVERY organization, not only the
     * ones they still belong to: one they were removed from still holds the row it mailed them. The rows stay
     * otherwise, so the email still never goes to that person twice.
     */
    private void leaveOutreach(final Person person) throws IOException {
        final String address = ownAddress(person);
        for (final Organization org : dao().getOrganizations(Cached.NO)) {
            final String orgId = org.getId().getValue();
            dao().scrubReminderSends(TripReminderPlan.orgKey(orgId), person.getId(), address, DELETED_NAME);
            dao().deleteOutreachStop(orgId, person.getId());
        }
    }

    /** Roster, directors, facilitators; true when the trip changed and needs saving. */
    private static boolean leaveRoster(final Trip trip, final Person.Id me) {
        final boolean member = trip.getPeople() != null && trip.getPeople().contains(me);
        final boolean staff = (trip.getDirectorIds() != null && trip.getDirectorIds().contains(me))
                || (trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(me));
        if (member) {
            final List<Person.Id> people = new ArrayList<>(trip.getPeople());
            people.remove(me);
            trip.setPeople(people);
        }
        trip.removeDirectorId(me);
        trip.removeFacilitatorId(me);
        return member || staff;
    }

    /** Participation and the person's private note on an event; the event is only saved when it changed. */
    private void leaveEvent(final TripEvent event, final Person.Id me) throws IOException {
        final boolean participant = event.getParticipants() != null && event.getParticipants().contains(me);
        final boolean noted = event.getPrivNotes().containsKey(me);
        if (!participant && !noted) {
            return;
        }
        if (participant) {
            final List<Person.Id> participants = new ArrayList<>(event.getParticipants());
            participants.remove(me);
            event.setParticipants(participants);
        }
        event.getPrivNotes().remove(me);
        if (!Boolean.TRUE.equals(dao().saveTripEvent(event))) {
            throw new IOException("Trip event " + event.getId() + " was not saved after removing the person.");
        }
    }

    // ------------------------------------------------------------------ family, organizations, the row

    /**
     * Leaves the family. {@code alsoLeaving} (self-service's dependents) go with them; everyone else stays,
     * minus whoever leaves. A family left with no members is deleted.
     */
    void detachFamily(final Person person, final List<Person> alsoLeaving) throws IOException {
        final Family family = familyOf(person);
        if (family == null) {
            person.getManagedUsers().clear();
            person.setFamilyId(null);
            return;
        }
        final Set<Person.Id> leaving = new HashSet<>();
        leaving.add(person.getId());
        for (final Person dependent : alsoLeaving) {
            leaving.add(dependent.getId());
        }
        family.getMemberIds().removeAll(leaving);
        family.getManagerIds().removeAll(leaving);
        for (final Person.Id remainingId : family.getMemberIds()) {
            final Person remaining = dao().getPerson(remainingId, Cached.NO).orElse(null);
            if (remaining != null && remaining.getManagedUsers().removeAll(leaving)) {
                dao().savePerson(remaining);
            }
        }
        if (family.getMemberIds().isEmpty()) {
            dao().deleteFamily(family.getId());
        } else {
            dao().saveFamily(family);
        }
        person.getManagedUsers().clear();
        person.setFamilyId(null);
    }

    /** Every membership row and admin seat goes; the last-org rule does not apply to an account that is leaving. */
    void leaveOrganizations(final Person person) throws IOException {
        for (final Organization.Id orgId : person.getOrgIds()) {
            final Organization org = dao().getOrganization(orgId, Cached.NO).orElse(null);
            if (org != null && org.getAdminIds().remove(person.getId())) {
                dao().saveOrganization(org);
            }
            dao().deleteOrgMember(orgId, person.getId());
        }
        person.setOrgIds(new ArrayList<>());
    }

    /**
     * The address's recorded delivery problem ({@code docs/mail-problems.md}): keyed by the address alone, so it
     * would otherwise outlive the person and name them. Not when another live person still uses the address.
     */
    void forgetMailProblem(final Person person) {
        final String address = ownAddress(person);
        if (address != null) {
            dao().removeMailProblem(address);
        }
    }

    /**
     * The person's address while it is still theirs alone to erase; null when they have none, or when another LIVE
     * person holds it now. Only a record the old trash icon deleted can be in that state: a soft delete frees the
     * address, and the usual duplicate is the live record that then took it. Whatever is found by the address (the
     * reminders mailed to it, its delivery problem, uploads stamped with it) is that person's, not the old record's.
     */
    String ownAddress(final Person person) {
        final String email = person.getEmail();
        if (email == null || email.isBlank()) {
            return null;
        }
        final Person holder = dao().getPersonByEmail(email, Cached.NO);
        return holder == null || holder.getId().equals(person.getId()) ? email : null;
    }

    /** The PII scrub, then the soft delete the DAO already honors (lookups, email index, search tokens). */
    void scrubAndSoftDelete(final Person person) throws IOException {
        scrubAndSoftDelete(person, false);
    }

    /**
     * As {@link #scrubAndSoftDelete(Person)}; with {@code oldRecord}, for a row the old trash icon had already
     * soft-deleted, which keeps who it was in its name, as "Deleted (Ana)" "Deleted (Silva)", and keeps the day it
     * was deleted (owner decision 2026-12-26): its id is still on money and audit rows, and eighty rows that all
     * read "Deleted Account" would tell the owner nothing about them.
     *
     * <p>The caller says which it is, and decides before its cascade starts. The row cannot: a family member's
     * delete marks the row deleted first and scrubs it afterwards, and read off the row that looked like an old
     * record, so the member's name stayed on file.
     */
    void scrubAndSoftDelete(final Person person, final boolean oldRecord) throws IOException {
        final boolean deletedBefore = oldRecord && person.getDeleted() != null;
        person.setFirst(deletedBefore ? keptName(person.getFirst(), DELETED_FIRST) : DELETED_FIRST);
        person.setLast(deletedBefore ? keptName(person.getLast(), DELETED_LAST) : DELETED_LAST);
        person.setNickname(null);
        person.setMiddle(null);
        person.setSex(null);
        person.setEmail(null);
        person.setCell(null);
        person.setTsa(null);
        person.setAddress(null);
        person.setPassport(null);
        person.setNotes(null);
        person.setBirthdate(null);
        person.setEmergencyContactName(null);
        person.setEmergencyContactPhone(null);
        person.setProfilePhotoSlot(null);
        person.setPrivacy(new PrivacySettings());
        person.getManagedUsers().clear();
        person.setFamilyId(null);
        person.setOrgIds(new ArrayList<>());
        if (!deletedBefore) {
            person.delete();
        }
        if (!Boolean.TRUE.equals(dao().savePerson(person))) {
            throw new IOException("The person row was not saved.");
        }
    }

    /**
     * Whether the cascade has been through this row: both names read as its scrub leaves them, "Deleted Account"
     * after a removal or "Deleted (Ana)" "Deleted (Silva)" after an old record was finished. Nothing the old trash
     * icon left reads like that, and the scrub is the cascade's last step, so such a row has nothing left to finish.
     */
    static boolean finished(final Person person) {
        return marked(person.getFirst(), DELETED_FIRST) && marked(person.getLast(), DELETED_LAST);
    }

    private static boolean marked(final String name, final String scrubbed) {
        return name != null && (name.equals(scrubbed) || name.startsWith(DELETED_FIRST + " ("));
    }

    /**
     * A name of someone deleted before, marked as such: "Deleted (Ana)". One with nothing in it, already marked,
     * or already scrubbed by a removal takes or keeps the scrubbed word, so running this twice changes nothing.
     */
    static String keptName(final String name, final String scrubbed) {
        if (name == null || name.isBlank()) {
            return scrubbed;
        }
        final String trimmed = name.trim();
        if (marked(trimmed, scrubbed)) {
            return trimmed;
        }
        return DELETED_FIRST + " (" + trimmed + ")";
    }

    // ------------------------------------------------------------------ lookups

    Family familyOf(final Person person) {
        return person.getFamilyId() == null ? null : dao().getFamily(person.getFamilyId(), Cached.NO).orElse(null);
    }

    /**
     * Every organization: removing a person must reach every trip that names them, including one of an
     * organization they have left (the allow-listed exception to "a list names its organizations").
     */
    static OrgSet everyOrg() {
        return OrgSet.all(SystemAuthority.accountDeletion());
    }

    /** Every trip of every organization, uncached: what a sweep walks. */
    List<Trip> everyTrip() {
        return dao().listTrips(everyOrg(), TripWindow.recent(0), Cached.NO);
    }

    /**
     * The trips a removal's sweep of this person walks: every trip, or inside {@link #onTrips} the trips found
     * to hold something of them, each read again by its id (what a sweep changes, it changes on the row as it
     * stands now), in the order they were given. Only the steps that an admin's removal runs ask this. A merge
     * and a self-service deletion walk {@link #everyTrip}: they also read what the other person holds, and words
     * in a chat that holds no row of the writer.
     */
    List<Trip> tripsToSweep(final Person.Id me) {
        if (!NAMED.isBound()) {
            return everyTrip();
        }
        if (!NAMED.get().person().equals(me)) {
            throw new IllegalStateException(NOT_THEIRS);
        }
        final List<Trip> trips = new ArrayList<>();
        for (final String tripId : NAMED.get().tripIds()) {
            dao().getTrip(tripId, Cached.NO).ifPresent(trips::add);
        }
        return trips;
    }

    // ------------------------------------------------------------------ the trips that name a person

    /**
     * Runs {@code work} with every sweep of {@code person} inside it visiting only {@code tripIds}, which must be
     * what {@link #tripsNaming} answered for them. A sweep of anybody else inside it is refused
     * ({@link #requireSweepOf}): the list says nothing about them.
     */
    static <T, X extends Throwable> T onTrips(final Person person, final List<String> tripIds,
            final ScopedValue.CallableOp<T, X> work) throws X {
        return ScopedValue.where(NAMED, new Named(person.getId(), List.copyOf(tripIds))).call(work);
    }

    /** Refuses a sweep of {@code subject}, or any merge, inside another person's {@link #onTrips}. */
    static void requireSweepOf(final Person subject, final Person keeper) {
        if (NAMED.isBound() && (keeper != null || !NAMED.get().person().equals(subject.getId()))) {
            throw new IllegalStateException(NOT_THEIRS);
        }
    }

    /**
     * Everything one trip holds, of anybody, that a sweep reads or changes on a trip: read once for a bulk run,
     * then asked about each person from memory. ONE COMPONENT FOR EACH THING the inventory
     * ({@code PersonScan.trips}) and the cascade ({@link #erasePresence}, {@link #privilegesNaming},
     * {@link #leaveTrips}) look at on a trip: whoever adds a per-trip step to either adds what it reads here and
     * its line to {@link #names}, or a narrowed sweep skips that trip. {@code PersonSweepTripsTest} holds one case
     * for each line, and a ratchet over the store calls a sweep makes about a trip; the ratchet's own Javadoc says
     * which reads it cannot see.
     *
     * <p>All of it comes from reads that fail loudly. That is why the chat rows and registrations are lists: the
     * point reads of one person's row answer "none" when the store fails, which here would read as "holds nothing
     * of them".
     *
     * <p>NOT among the facts: what lives in the cache alone, a chat draft and a read mark of somebody with no chat
     * row. A bulk run works from outside the app, with no cache, and could neither see nor remove either one. A
     * narrowed sweep does not visit a trip for those alone; a draft expires by itself.
     */
    record TripFacts(Trip trip, List<TripEvent> events, List<Registration> registrations, List<Reservation> rooms,
            List<WaiverAcceptance> waivers, List<ReminderSend> sends, List<Job> waiting, List<ChatMembership> chat,
            List<Privilege> privileges) {

        /** Whether the trip holds anything of this person. {@code address} is their own address, or null. */
        boolean names(final Person.Id me, final String address) {
            // Roster, directors, facilitators, event sign-ups; then an event that could not be read to tell.
            return PersonRemovalCommands.seated(trip, me)
                    || events.size() != trip.getTripEventIds().size()
                    || events.stream().anyMatch(event -> event.getPrivNotes().containsKey(me))
                    || registrations.stream().anyMatch(reg -> me.equals(reg.getUserId()))
                    // In a bed, or the one who made the reservation: the inventory lists those too.
                    || rooms.stream().anyMatch(res -> me.equals(res.getCreatedBy()) || has(res.getOccupants(), me))
                    || waivers.stream().anyMatch(row -> me.equals(row.getPersonId()) || me.equals(row.getSignerId()))
                    // Their own reminder rows, and another's that mailed their address: the scrub rewrites both.
                    || sends.stream().anyMatch(send -> me.equals(send.getPersonId()) || send.mailed(address))
                    || waiting.stream().anyMatch(job -> waitsFor(job, me))
                    // A chat row in any state: one who left still wrote.
                    || chat.stream().anyMatch(row -> me.equals(row.getPersonId()))
                    || privileges.stream().anyMatch(row -> has(row.getPeople(), me));
        }

        /**
         * Whether a removal of this person still has something to do here that no count of stored rows shows: a
         * message waiting to go to them, a reminder row of theirs that still holds a name or an address, or
         * another's that still mails theirs. Asked after a narrowed removal, of trips read anew.
         */
        boolean owes(final Person.Id me, final String address) {
            return waiting.stream().anyMatch(job -> waitsFor(job, me))
                    || sends.stream().anyMatch(send -> send.mailed(address)
                            || (me.equals(send.getPersonId()) && !erased(send)));
        }

        private static boolean erased(final ReminderSend send) {
            return DELETED_NAME.equals(send.getPersonName())
                    && (send.getToEmail() == null || send.getToEmail().isBlank());
        }

        private static boolean has(final List<Person.Id> ids, final Person.Id me) {
            return ids != null && ids.contains(me);
        }
    }

    /**
     * Every trip of every organization with what it holds, {@link #TRIPS_AT_ONCE} trips side by side. One read
     * that fails fails the whole answer: a trip that did not answer is never "holds nothing".
     */
    List<TripFacts> tripFacts() {
        final List<Trip> trips = dao().listTrips(everyOrg(), TripWindow.recent(0), Cached.NO);
        return ParallelReads.map(trips, TRIPS_AT_ONCE, this::factsOf);
    }

    private TripFacts factsOf(final Trip trip) {
        final String tripId = trip.getId();
        return new TripFacts(trip, trip.getTripEvents(), dao().getRegistrations(tripId, Cached.NO),
                dao().getReservations(tripId, Cached.NO), dao().getWaiverAcceptances(tripId),
                dao().getReminderSends(tripId), waitingSends(tripId),
                dao().listChatMembers(ChatChannel.Id.forTrip(tripId), Cached.NO),
                dao().getTripPrivileges(tripId, Cached.NO));
    }

    /**
     * Of {@code trips} ({@link #tripFacts}), the ids of those that hold anything of this person, in the given
     * order: asked from memory, with no read of a trip.
     */
    List<String> tripsNaming(final Person person, final List<TripFacts> trips) {
        final Person.Id me = person.getId();
        final String address = ownAddress(person);
        return trips.stream().filter(facts -> facts.names(me, address)).map(facts -> facts.trip().getId()).toList();
    }

    /**
     * Of {@code trips}, read anew after a removal of this person, the ids of those where it left something to do
     * ({@link TripFacts#owes}). {@code before} is the person as stored before the removal: the row holds no
     * address afterward.
     */
    List<String> tripsOwing(final Person before, final List<TripFacts> trips) {
        final Person.Id me = before.getId();
        final String address = ownAddress(before);
        return trips.stream().filter(facts -> facts.owes(me, address)).map(facts -> facts.trip().getId()).toList();
    }

    /** Whether a trip has ended, as the checks read it: a trip with no end date has not. */
    static boolean ended(final Trip trip, final LocalDateTime now) {
        return trip.getEndDate() != null && trip.getEndDate().isBefore(now);
    }
}
