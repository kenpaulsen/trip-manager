package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.PersonInventory.Check;
import org.paulsens.trip.action.PersonInventory.Choice;
import org.paulsens.trip.action.PersonInventory.Fate;
import org.paulsens.trip.action.PersonInventory.FieldDiff;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonInventory.Group;
import org.paulsens.trip.action.PersonInventory.MemberOption;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.chat.ChatAttachment;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.pay.LodgingBiller;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.EmailAddresses;
import org.paulsens.trip.util.Util;

/**
 * An admin's removal of a person, and the merge of a duplicate into the person who stays
 * ({@code docs/person-delete.md}; owner decisions 2026-12-19). Both start from the same {@link #inventory}: every
 * kind of data that names the person, what happens to it, and the five checks that refuse until fixed. Both run
 * the cascade self-service deletion runs ({@link PersonCascade}), with the admin's policy: what the person wrote
 * stays, their dependents are never touched, and no email is sent. The audit trail records each one.
 */
@Slf4j
@Named("personRemoval")
@ApplicationScoped
public class PersonRemovalCommands {

    /** The word the admin types to confirm a removal; the server checks it too. */
    public static final String DELETE_WORD = "delete";
    /** The word the admin types to confirm a merge. */
    public static final String MERGE_WORD = "merge";

    /** Merge choice codes, as the page posts them back. */
    public static final String MOVE = "move";
    public static final String DROP = "drop";
    public static final String KEEP = "keep";
    /** A same-trip registration: the duplicate's replaces the keeper's. */
    public static final String USE = "use";
    /**
     * The key prefix of a duplicate's lodging bill that a merge closes rather than re-files (the keeper already
     * sleeps in that stay and is billed for it), followed by the bill's id.
     */
    static final String BILLED_ONCE = "BILLED_ONCE:";

    /** The same for the bill of a bed the merge frees whatever is chosen, since it overlaps one the keeper has. */
    static final String BED_FREED = "BED_FREED:";

    /** Why a decision about another organization's data is not the caller's, and who can make it. */
    static final String WITHHELD_WHY = "feedback.personRemoval.withheldWhy";

    /** The result of a removal or a merge, as the page shows it. */
    @Value
    public static class Outcome {
        boolean ok;
        String message;
    }

    /** One organization's balance for the person who stays, before and after a merge's money moves. */
    @Value
    public static class BalanceLine {
        String orgName;
        long beforeCents;
        long movedCents;

        public long getAfterCents() {
            return beforeCents + movedCents;
        }

        /** "owed", "credit" or "settled", for the page's chip. */
        public String getState() {
            final long after = getAfterCents();
            return after < 0 ? "owed" : after > 0 ? "credit" : "settled";
        }

        public String getAfterText() {
            return money(Math.abs(getAfterCents()));
        }
    }

    /** What the admin chose in a merge: a choice code per finding key, and the fields to take from the duplicate. */
    public record MergePlan(Map<String, String> choices, Set<String> takeFields) {
        public MergePlan {
            choices = choices == null ? Map.of() : Map.copyOf(choices);
            takeFields = takeFields == null ? Set.of() : Set.copyOf(takeFields);
        }

        /** The chosen code for a finding, or its default. */
        String codeFor(final Finding finding) {
            final Choice chosen = finding.choice(choices.get(finding.getKey()));
            return chosen == null ? null : chosen.getCode();
        }
    }

    private final Supplier<OrgCommands> orgSource;
    private final Supplier<ChatCommands> chatSource;
    private final Supplier<PhotoChatCommands> photoChatSource;
    private final Supplier<ProfilePhotoCommands> profilePhotoSource;
    private final Supplier<TokenService> tokenSource;

    public PersonRemovalCommands() {
        this(() -> org.paulsens.trip.api.Beans.get(OrgCommands.class), ChatCommands::getChatCommands,
                PhotoChatCommands::getPhotoChatCommands,
                () -> org.paulsens.trip.api.Beans.get(ProfilePhotoCommands.class), TokenService::getInstance);
    }

    /** Test seam: every collaborator handed in, no container needed. */
    public PersonRemovalCommands(final Supplier<OrgCommands> orgSource, final Supplier<ChatCommands> chatSource,
            final Supplier<PhotoChatCommands> photoChatSource,
            final Supplier<ProfilePhotoCommands> profilePhotoSource, final Supplier<TokenService> tokenSource) {
        this.orgSource = orgSource;
        this.chatSource = chatSource;
        this.photoChatSource = photoChatSource;
        this.profilePhotoSource = profilePhotoSource;
        this.tokenSource = tokenSource;
    }

    /** Seam for tests that swap the store; production is the singleton. */
    protected DAO dao() {
        return DAO.getInstance();
    }

    PersonCascade cascade() {
        return new PersonCascade(chatSource, photoChatSource, profilePhotoSource, tokenSource, this::dao);
    }

    // ------------------------------------------------------------------ reach

    /**
     * Whether the signed-in user may remove this person, or merge them away: a site admin, or someone with
     * {@code peopleAdmin} in EVERY organization the person belongs to (owner decision 2026-12-19), who also passes
     * the sign-in rule when the person signs in. Never yourself: an admin page is not the way to leave.
     */
    public boolean canRemove(final Person.Id subjectId) {
        try {
            return subjectId != null && orgSource.get().canRemovePerson(subjectId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether {} may be removed.", subjectId, ex);
            return false;
        }
    }

    /**
     * Whether the caller may name {@code keeperId} as the person a merge keeps: someone in an organization they
     * manage (plan 3.4). Reach over the keeper's other organizations is not needed, unlike {@link #canRemove}.
     */
    public boolean canKeep(final Person.Id keeperId) {
        try {
            return keeperId != null && orgSource.get().canAdminPerson(keeperId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether {} may be kept by a merge.", keeperId, ex);
            return false;
        }
    }

    /**
     * Whether the keeper sleeps in another stay of the trip that shares a night with THIS one: giving them this bed
     * too would put them in two at once, so a merge frees it. Asked of one stay, never of the trip: a person may have
     * several stays on a trip (docs/lodging.md), and only the one that overlaps is in the way.
     */
    static boolean keeperSleepsElsewhere(final Reservation stay, final List<Reservation> tripStays,
            final Person.Id keeper) {
        return stay.isActive() && !stay.occupies(keeper) && tripStays.stream().anyMatch(other -> other.isActive()
                && other.occupies(keeper) && RoomAvailability.sharesANight(other, stay.getStart(), stay.getEnd()));
    }

    /** Whether this is the caller's own record; no on any doubt. */
    private boolean isCaller(final Person.Id personId) {
        try {
            return orgSource.get().isCaller(personId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether {} is the caller.", personId, ex);
            return false;
        }
    }

    /** Whether the caller is a site admin; no on any doubt. */
    private boolean callerIsSiteAdmin() {
        try {
            return orgSource.get().isSiteAdmin();
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller is a site admin.", ex);
            return false;
        }
    }

    /**
     * Whether the caller manages this trip's organization, and so may give the trip's coordinator seats (the
     * standing the reminder gate grants a facilitator); no on any doubt.
     */
    boolean callerManagesTrip(final Trip trip) {
        return callerIsSiteAdmin()
                || trip.getOrgId() != null && callerManages(Organization.Id.from(trip.getOrgId()));
    }

    /**
     * Whether a merge may name this organization's trips and rows to the caller: one whose people they administer.
     * No organization ("") is a site admin's only; no on any doubt.
     */
    boolean callerReachesOrg(final String orgId) {
        try {
            return callerIsSiteAdmin() || !orgId.isBlank() && orgSource.get().canViewOrgPeople(orgId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller reaches organization {}.", orgId, ex);
            return false;
        }
    }

    /** Whether the caller manages this organization (and so may give its admin seat); no on any doubt. */
    private boolean callerManages(final Organization.Id orgId) {
        try {
            return orgSource.get().canManageOrg(orgId.getValue());
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller manages organization {}.", orgId, ex);
            return false;
        }
    }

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

    // ------------------------------------------------------------------ the inventory

    /**
     * What removing {@code subjectId} would do; null when nobody has that id or the caller cannot reach them. The
     * ids come from request parameters, so the caller's reach is decided here, before anything is read.
     */
    public PersonInventory inventory(final Person.Id subjectId) {
        final Person subject = canKeep(subjectId) ? load(subjectId) : null;
        return subject == null ? null : build(subject, null);
    }

    /**
     * What merging {@code duplicateId} into {@code keeperId} would do; null unless both are live, distinct people the
     * caller can reach.
     */
    public PersonInventory mergeInventory(final Person.Id duplicateId, final Person.Id keeperId) {
        if (duplicateId == null || duplicateId.equals(keeperId) || !canKeep(duplicateId) || !canKeep(keeperId)) {
            return null;
        }
        final Person duplicate = load(duplicateId);
        final Person keeper = load(keeperId);
        return duplicate == null || keeper == null ? null : build(duplicate, keeper);
    }

    private PersonInventory build(final Person subject, final Person keeper) {
        final Scan scan = new Scan(subject, keeper);
        scan.reach();
        if (scan.findings.stream().anyMatch(each -> "REACH".equals(each.getKey()))) {
            // Reach over only some of their organizations: say so and list nothing, because the rest of the scan
            // would name another organization's trips, money and members. Your own record lists everything.
            return new PersonInventory(subject.getId(), keeper == null ? null : keeper.getId(), displayName(subject),
                    keeper == null ? null : displayName(keeper), List.copyOf(scan.findings), List.of(), 0,
                    Map.of());
        }
        scan.trips();
        scan.moneyRows();
        scan.family();
        scan.organizations();
        scan.conversations();
        scan.created();
        scan.account();
        scan.profile();
        return new PersonInventory(subject.getId(), keeper == null ? null : keeper.getId(), displayName(subject),
                keeper == null ? null : displayName(keeper), scan.findings.stream().map(scan.items::attach).toList(),
                keeper == null ? List.of() : diffs(keeper, subject), scan.chatCount, Map.copyOf(scan.bedBills));
    }

    /**
     * One inventory being built. Every trip is walked once (registrations, seats, rooms, waivers, reminder
     * records, chat) and every other store is read by its own index, uncached: this decides a write.
     */
    private final class Scan {
        private final Person subject;
        private final Person keeper;
        private final Person.Id me;
        private final List<Finding> findings = new ArrayList<>();
        /** The caller's own record, which names everything. */
        private final boolean own;
        /** What a merge's counts are made of, recorded as each row is read. */
        private final PersonMergeItems items;
        private final LocalDateTime now = LocalDateTime.now();
        /** Every trip's reservations by id, as {@link #trips} reads them: what a lodging bill was for. */
        private final Map<String, Reservation> stays = new HashMap<>();
        /** {@link PersonInventory#getBedBills()}. */
        private final Map<String, String> bedBills = new HashMap<>();
        /** The duplicate's stays the merge frees whatever is chosen ({@link #keeperSleepsElsewhere}), by id. */
        private final Set<String> freedStays = new HashSet<>();
        private int chatCount;
        /** The person's uploads, read once: a whole-table read that two findings split by slot. */
        private List<MediaItem> uploads;

        Scan(final Person subject, final Person keeper) {
            this.subject = subject;
            this.keeper = keeper;
            this.me = subject.getId();
            this.items = new PersonMergeItems(PersonRemovalCommands.this, subject, keeper);
            this.own = isCaller(me);
        }

        private boolean merging() {
            return keeper != null;
        }

        private List<MediaItem> uploads() {
            if (uploads == null) {
                uploads = uploadsOf(subject);
            }
            return uploads;
        }

        private String k() {
            return keeper == null ? "" : displayName(keeper);
        }

        private void add(final String key, final Group group, final int count, final String label,
                final String detail, final Fate fate, final Check check, final String why) {
            findings.add(new Finding(key, group, count, label, detail, fate, check, why, null, null, List.of(), null,
                    false, List.of()));
        }

        private void addFix(final String key, final Group group, final int count, final String label,
                final Check check, final String why, final String fixUrl, final String fixLabel) {
            findings.add(new Finding(key, group, count, label, null, Fate.BLOCK, check, why, fixUrl, fixLabel,
                    List.of(), null, false, List.of()));
        }

        private void addChoices(final String key, final Group group, final int count, final String label,
                final String detail, final boolean conflict, final List<Choice> choices) {
            addChoices(key, group, count, label, detail, conflict, choices, null);
        }

        /** A merge choice with a note that holds whichever is picked ({@link #chosen} keeps it on Review). */
        private void addChoices(final String key, final Group group, final int count, final String label,
                final String detail, final boolean conflict, final List<Choice> choices, final String why) {
            findings.add(new Finding(key, group, count, label, detail, choices.get(0).getFate(), null, why, null,
                    null, List.copyOf(choices), choices.get(0).getCode(), conflict, List.of()));
        }

        /** A lodging bill the merge closes. */
        private void addClosed(final String key, final String label, final String why) {
            addFixed(key, Group.MONEY, 1, label, Fate.DELETE, why);
        }

        /** A fixed outcome in a merge: no choice, one line saying what happens. */
        private void addFixed(final String key, final Group group, final int count, final String label,
                final Fate fate, final String why) {
            add(key, group, count, label, null, fate, null, why);
        }

        private Choice choice(final String code, final String labelKey, final String noteKey, final Fate fate) {
            return new Choice(code, t(labelKey, k()), noteKey == null ? null : t(noteKey, k()), fate);
        }

        void reach() {
            if (canRemove(me)) {
                return;
            }
            if (isCaller(me)) {
                // No check: the pages key "Ask a site admin" on REACH, and a site admin cannot do this either.
                add("SELF", Group.ORGANIZATIONS, 1, t("feedback.personRemoval.self"), null, Fate.BLOCK, null,
                        t("feedback.personRemoval.selfWhy"));
            } else {
                add("REACH", Group.ORGANIZATIONS, 1, t("feedback.personRemoval.reach"), null, Fate.BLOCK,
                        Check.REACH, t("feedback.personRemoval.reachWhy"));
            }
        }

        void trips() {
            int seatsPast = 0;
            int roomsPast = 0;
            int roomsFreed = 0;
            int waivers = 0;
            int reminders = 0;
            // A set: a guest has a guest row and a membership row for the same chat.
            final Set<ChatChannel.Id> chats = new LinkedHashSet<>();
            int seatsStay = 0;
            for (final Trip trip : cascade().everyTrip()) {
                items.walked(trip);
                final boolean ended = PersonCascade.ended(trip, now);
                final boolean told = told(trip.getOrgId());
                // A title names another organization's trip as an item does, so it follows the items' rule.
                final String title = told
                        ? Util.orDefault(trip.getTitle(), trip.getId()) : t("feedback.personRemoval.tripWithheld");
                final boolean seated = seated(trip, me);
                final Optional<Registration> reg = liveRegistration(trip.getId(), me);
                if (reg.isPresent() || seated) {
                    if (ended || told) {
                        items.place(ended ? "TRIPS_PAST" : "TRIP:" + trip.getId(), trip, reg, ended);
                    }
                    if (!ended) {
                        upcomingTrip(trip, title, reg);
                    } else {
                        seatsPast++;
                        seatsStay += coordinatorStays(trip) ? 1 : 0;
                    }
                }
                final List<Reservation> tripStays = dao().getReservations(trip.getId(), Cached.NO);
                final List<Reservation> beds = new ArrayList<>();
                // Out of the caller's reach a merge gives and frees no bed, on a past trip either: rooms() refuses.
                final boolean refused = merging() && !told;
                for (final Reservation res : tripStays) {
                    stays.put(res.getId().getValue(), res);
                    if (res.isActive() && res.getOccupants() != null && res.getOccupants().contains(me)) {
                        beds.add(res);
                        if (refused) {
                            continue;
                        }
                        final boolean freed = merging() && keeperSleepsElsewhere(res, tripStays, keeper.getId());
                        if (freed) {
                            freedStays.add(res.getId().getValue());
                        }
                        items.bed(!ended ? "ROOM:" + trip.getId() : freed ? "ROOMS_PAST_FREED" : "ROOMS_PAST", trip,
                                res, tripStays);
                        if (ended && freed) {
                            roomsFreed++;
                        } else if (ended) {
                            roomsPast++;
                        }
                    }
                }
                if (!beds.isEmpty() && (!ended || refused)) {
                    rooms(trip, title, beds);
                }
                final List<WaiverAcceptance> signed = dao().getWaiverAcceptances(trip.getId(), me);
                waivers += signed.size();
                items.waivers(trip, signed);
                for (final ReminderSend send : dao().getReminderSends(trip.getId())) {
                    if (me.equals(send.getPersonId())) {
                        reminders++;
                        items.reminder(trip, send);
                    }
                }
                final ChatChannel.Id channel = ChatChannel.Id.forTrip(trip.getId());
                final Optional<ChatMembership> row = dao().getChatMembership(channel, me, Cached.NO);
                if (row.filter(ChatMembership::isJoined).isPresent()) {
                    chats.add(channel);
                }
                // Only a trip whose chat they could have written in is read message by message: walking every
                // trip's whole chat on each render was thousands of reads in a large organization. A row (any
                // state: one who left still wrote), a place or registration, or a read cursor marks one.
                if (row.isPresent() || seated || reg.isPresent()
                        || dao().getChatCursor(channel, me, Cached.NO).isPresent()) {
                    final int wrote = wroteOn(trip, channel);
                    chatCount += wrote;
                    items.wrote(channel, wrote);
                }
            }
            if (seatsPast > 0) {
                if (merging()) {
                    addChoices("TRIPS_PAST", Group.TRIPS, seatsPast, t("feedback.personRemoval.tripsPast"), null,
                            false, List.of(choice(MOVE, "feedback.personRemoval.choice.moveTo", null, Fate.MOVE),
                                    choice(DROP, "feedback.personRemoval.choice.drop", null, Fate.DELETE)),
                            seatsStay > 0 ? t("feedback.personRemoval.coordinatorStays", k()) : null);
                } else {
                    add("TRIPS_PAST", Group.TRIPS, seatsPast, t("feedback.personRemoval.tripsPast"), null,
                            Fate.DELETE, null, null);
                }
            }
            if (roomsPast > 0) {
                add("ROOMS_PAST", Group.TRIPS, roomsPast, t("feedback.personRemoval.roomsPast"), null,
                        merging() ? Fate.MOVE : Fate.DELETE, null, null);
            }
            if (roomsFreed > 0) {
                addFixed("ROOMS_PAST_FREED", Group.TRIPS, roomsFreed, t("feedback.personRemoval.roomsPastFreed"),
                        Fate.DELETE, t("feedback.personRemoval.roomsPastFreedWhy", k()));
            }
            if (waivers > 0) {
                add("WAIVERS", Group.RECORDS, waivers, t("feedback.personRemoval.waivers"), null, Fate.KEEP, null,
                        t("feedback.personRemoval.waiversWhy"));
            }
            if (reminders > 0) {
                add("REMINDER_SENDS", Group.RECORDS, reminders, t("feedback.personRemoval.reminderSends"), null,
                        Fate.SCRUB, null, t("feedback.personRemoval.reminderSendsWhy"));
            }
            chats.addAll(dao().getGuestChatChannelIds(me, Cached.NO));
            final ChatChannel.Id support = ChatChannel.Id.forSupport();
            if (dao().getChatMembership(support, me, Cached.NO).filter(row -> row.isJoined()).isPresent()) {
                chats.add(support);
            }
            final int asked = authored(support);
            chatCount += asked;
            items.wrote(support, asked);
            chats.forEach(items::chat);
            if (!chats.isEmpty()) {
                if (merging()) {
                    addChoices("CHAT_MEMBERSHIPS", Group.CONVERSATIONS, chats.size(),
                            t("feedback.personRemoval.chatMemberships"), null, false,
                            List.of(choice(MOVE, "feedback.personRemoval.choice.addToChats", null, Fate.MOVE),
                                    choice(DROP, "feedback.personRemoval.choice.drop", null, Fate.DELETE)));
                } else {
                    add("CHAT_MEMBERSHIPS", Group.CONVERSATIONS, chats.size(),
                            t("feedback.personRemoval.chatMemberships"), null, Fate.DELETE, null, null);
                }
            }
        }

        /**
         * Whether this organization's trips and money may be named to the caller: their own record lists everything,
         * and otherwise the items' rule holds. A row with no organization is a site admin's only, as in the ledger.
         */
        private boolean told(final String orgId) {
            return own || items.reaches(orgId);
        }

        /**
         * What refuses in an organization out of the caller's reach: that there is something, and that a site admin
         * decides it. No amount, no link and nothing of how the two people stand there: each is the other
         * organization's. A finding that lists several rows refuses the same way ({@link PersonMergeItems#attach}).
         */
        private void addWithheld(final String key, final Group group, final String label) {
            add(key, group, 1, label, null, Fate.BLOCK, Check.REACH, t(WITHHELD_WHY));
        }

        /** A trip that has not ended: a check for a removal, a choice for a merge. */
        private void upcomingTrip(final Trip trip, final String title, final Optional<Registration> reg) {
            final String key = "TRIP:" + trip.getId();
            final String label = t("feedback.personRemoval.trip", title);
            if (!told(trip.getOrgId())) {
                addWithheld(key, Group.TRIPS, label);
                return;
            }
            if (!merging()) {
                addFix(key, Group.TRIPS, 1, label, Check.REGISTERED, t("feedback.personRemoval.tripWhy"),
                        "/admin/tripRegistrations.jsf?trip=" + trip.getId(),
                        t("feedback.personRemoval.fixRegistration"));
                return;
            }
            final Optional<Registration> theirs = liveRegistration(trip.getId(), keeper.getId());
            final boolean keeperToo = theirs.isPresent() || seated(trip, keeper.getId());
            final String seatNote = coordinatorStays(trip) ? t("feedback.personRemoval.coordinatorStays", k()) : null;
            addChoices(key, Group.TRIPS, 1, label, keeperToo
                            ? t("feedback.personRemoval.tripBoth", k(), statusOf(theirs), statusOf(reg)) : null,
                    keeperToo, tripChoices(keeperToo, theirs.isPresent(), reg.isPresent()), seatNote);
        }

        /**
         * What an upcoming trip offers, the default first. The only live registration of the two is never dropped by
         * default, and never replaced: "use this one" is offered only when both are registered. A move into a
         * keeper who is registered brings the roster place and event sign-ups; their registration stays.
         */
        private List<Choice> tripChoices(final boolean keeperToo, final boolean keeperRegistered,
                final boolean registered) {
            final Choice move = choice(MOVE, "feedback.personRemoval.choice.moveTo", null, Fate.MOVE);
            if (!keeperToo || registered && !keeperRegistered) {
                return List.of(move, choice(DROP, "feedback.personRemoval.choice.cancel", null, Fate.DELETE));
            }
            final Choice drop = choice(DROP, "feedback.personRemoval.choice.dropDuplicate",
                    keeperRegistered ? "feedback.personRemoval.choice.dropDuplicateNote" : null, Fate.DELETE);
            return List.of(drop, registered ? choice(USE, "feedback.personRemoval.choice.useDuplicate",
                    "feedback.personRemoval.choice.useDuplicateNote", Fate.MOVE) : move);
        }

        /**
         * Whether the duplicate holds a director or facilitator seat on this trip that the merge will not pass on
         * ({@link PersonMerge}: only for a caller who manages the trip's organization), so Review says so.
         */
        private boolean coordinatorStays(final Trip trip) {
            final boolean coordinator = (trip.getDirectorIds() != null && trip.getDirectorIds().contains(me))
                    || (trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(me));
            return merging() && coordinator && !callerManagesTrip(trip);
        }

        /** The beds on one trip: one line, however many stays, since one choice (or one refusal) covers them. */
        private void rooms(final Trip trip, final String title, final List<Reservation> beds) {
            final String key = "ROOM:" + trip.getId();
            final String label = t("feedback.personRemoval.room", title);
            if (!told(trip.getOrgId())) {
                addWithheld(key, Group.TRIPS, label);
                return;
            }
            if (!merging()) {
                addFix(key, Group.TRIPS, 1, label, Check.REGISTERED, t("feedback.personRemoval.roomWhy"),
                        "/admin/lodging.jsf?trip=" + trip.getId(), t("feedback.personRemoval.fixRoom"));
                return;
            }
            final long freed = beds.stream().filter(bed -> freedStays.contains(bed.getId().getValue())).count();
            final Choice free = choice(DROP, "feedback.personRemoval.choice.freeBed",
                    "feedback.personRemoval.choice.freeBedNote", Fate.DELETE);
            final Choice give = choice(MOVE, "feedback.personRemoval.choice.giveBed", null, Fate.MOVE);
            if (freed == beds.size()) {
                // Two stays at once bill a night twice (LodgingCommands refuses that shape), so freeing the
                // duplicate's bed is the only choice.
                addChoices(key, Group.TRIPS, 1, label, null, true, List.of(free));
            } else {
                addChoices(key, Group.TRIPS, 1, label, null, freed > 0, List.of(give, free),
                        freed > 0 ? t("feedback.personRemoval.roomSome", k()) : null);
            }
        }

        void moneyRows() {
            for (final String paymentId : dao().openPaymentIdsOf(me)) {
                final Payment payment = dao().getPayment(paymentId).orElse(null);
                if (payment == null || payment.getStatus() == null || !payment.getStatus().isOpen()) {
                    continue;
                }
                if (!told(payment.getOrgId())) {
                    addWithheld("PAYMENT_OPEN:" + paymentId, Group.MONEY,
                            t("feedback.personRemoval.paymentOpenWithheld"));
                } else {
                    addFix("PAYMENT_OPEN:" + paymentId, Group.MONEY, 1,
                            t("feedback.personRemoval.paymentOpen", money(payment.getTotalChargedCents())),
                            Check.PAYMENT, t("feedback.personRemoval.paymentOpenWhy"),
                            "/admin/paymentLookup.jsf", t("feedback.personRemoval.fixPayments"));
                }
            }
            final List<Transaction> txs = transactionsOf(me);
            if (!merging()) {
                for (final Map.Entry<String, Long> balance : balancesByOrg(txs).entrySet()) {
                    if (balance.getValue() >= 0) {
                        continue;
                    }
                    if (!told(balance.getKey())) {
                        addWithheld("BALANCE:" + balance.getKey(), Group.MONEY,
                                t("feedback.personRemoval.balanceWithheld"));
                    } else {
                        addFix("BALANCE:" + balance.getKey(), Group.MONEY, 1,
                                t("feedback.personRemoval.balanceOwed", money(-balance.getValue()),
                                        orgName(balance.getKey())),
                                Check.PAYMENT, t("feedback.personRemoval.balanceOwedWhy"),
                                "/admin/payments.jsf", t("feedback.personRemoval.fixPayments"));
                    }
                }
            }
            if (merging()) {
                // Nothing is said of a single row out of the caller's reach: TRANSACTIONS, below, refuses for them all.
                final List<Transaction> seen = txs.stream().filter(tx -> told(tx.getOrgId())).toList();
                freedBeds(seen);
                sharedWithKeeper(seen);
            }
            items.transactions(txs);
            if (!txs.isEmpty()) {
                final String label = t("feedback.personRemoval.transactions");
                if (merging()) {
                    addChoices("TRANSACTIONS", Group.MONEY, txs.size(), label, null, false,
                            List.of(choice(MOVE, "feedback.personRemoval.choice.refile",
                                            "feedback.personRemoval.choice.refileNote", Fate.MOVE),
                                    choice(KEEP, "feedback.personRemoval.choice.leave",
                                            "feedback.personRemoval.choice.leaveNote", Fate.KEEP)));
                } else {
                    add("TRANSACTIONS", Group.MONEY, txs.size(), label, null, Fate.KEEP, null,
                            t("feedback.personRemoval.transactionsWhy"));
                }
            }
            final List<StoreOrder> bought = dao().getStoreOrdersOfBuyer(me);
            final int orders = bought.size();
            items.storeOrders(bought);
            if (orders > 0) {
                final String label = t("feedback.personRemoval.storeOrders");
                if (merging()) {
                    addChoices("STORE_ORDERS", Group.MONEY, orders, label, null, false,
                            List.of(choice(MOVE, "feedback.personRemoval.choice.moveTo", null, Fate.MOVE),
                                    choice(KEEP, "feedback.personRemoval.choice.leave", null, Fate.KEEP)));
                } else {
                    add("STORE_ORDERS", Group.MONEY, orders, label, null, Fate.KEEP, null, null);
                }
            }
        }

        /**
         * The stay a lodging bill is for, or null for any other row (a cancellation credit included): only the
         * biller's bill ids end in its suffix and this person's id, after the reservation's id.
         */
        private Reservation stayBilled(final String txId) {
            final String suffix = LodgingBiller.BILL_SUFFIX + me.getValue();
            return txId.endsWith(suffix) ? stays.get(txId.substring(0, txId.length() - suffix.length())) : null;
        }

        /**
         * The bills for beds the keeper does not get, so they must not owe for them. A stay that overlaps one of
         * theirs is freed whatever is chosen, and Review gets a line for its bill. Any other stay on an upcoming trip
         * goes by the room's choice, so its bill is tied to that; on an ended one the bed and its bill both move.
         */
        private void freedBeds(final List<Transaction> txs) {
            for (final Transaction tx : txs) {
                final Reservation stay = stayBilled(tx.getTxId());
                if (stay == null || !stay.isActive() || !stay.occupies(me) || stay.occupies(keeper.getId())) {
                    continue;
                }
                final String room = "ROOM:" + stay.getTripId();
                if (!freedStays.contains(stay.getId().getValue())) {
                    if (findings.stream().anyMatch(each -> each.getKey().equals(room))) {
                        bedBills.put(tx.getTxId(), room);
                    }
                } else {
                    addClosed(BED_FREED + tx.getTxId(), t("feedback.personRemoval.bedFreed",
                            money(Math.abs(AccountDeletionCommands.shareCents(tx)))),
                            t("feedback.personRemoval.bedFreedWhy", k()));
                }
            }
        }

        /** Whether this is a lodging bill for a stay the keeper sleeps in: the same bed billed twice. */
        private boolean billedForTheKeepersBed(final Transaction tx) {
            final Reservation stay = stayBilled(tx.getTxId());
            return stay != null && stay.isActive() && stay.occupies(keeper.getId());
        }

        /**
         * Both hold their own row of one charge, and the merge cannot close the duplicate's: a stay of the keeper's
         * that they are not in is put right on the lodging page (the duplicate's bill then closes, as
         * {@link #billedForTheKeepersBed}); a credit or a canceled stay, on Payments.
         */
        private void billedBoth(final Transaction tx) {
            final String what = Util.orDefault(tx.getCategory(), tx.getTxId());
            final Reservation stay = stayBilled(tx.getTxId());
            final boolean live = stay != null && stay.isActive();
            addFix("BILLED:" + tx.getTxId(), Group.MONEY, 1, t("feedback.personRemoval.billedBoth", what),
                    Check.PAYMENT, t(live ? "feedback.personRemoval.billedBothRoomWhy"
                            : "feedback.personRemoval.billedBothWhy", k()),
                    live ? "/admin/lodging.jsf?trip=" + stay.getTripId() : "/admin/payments.jsf",
                    t(live ? "feedback.personRemoval.fixRoom" : "feedback.personRemoval.fixPayments"));
        }

        /**
         * A shared or batch charge both people are in: each holds a row of the same group, so re-filing would give
         * the keeper two shares of it. Which share is right is staff's to say, on the charge itself.
         */
        private void sharedWithKeeper(final List<Transaction> txs) {
            final List<Transaction> keepers = transactionsOf(keeper.getId());
            final Set<String> keepersGroups = new HashSet<>();
            final Map<String, Transaction> keepersIds = new HashMap<>();
            for (final Transaction tx : keepers) {
                keepersIds.put(tx.getTxId(), tx);
            }
            for (final Transaction tx : txs) {
                final Transaction copy = keepersIds.get(keeperTxId(tx.getTxId(), me, keeper.getId()));
                if (copy != null && billedForTheKeepersBed(tx)) {
                    // Before the re-run test below: two equal shares of one room can read as a re-filed copy. The
                    // merge closes the duplicate's bill instead of re-filing it, and Review says so.
                    keepersIds.remove(copy.getTxId());
                    addClosed(BILLED_ONCE + tx.getTxId(), t("feedback.personRemoval.billedBoth",
                            Util.orDefault(tx.getCategory(), tx.getTxId())),
                            t("feedback.personRemoval.billedOnceWhy", k()));
                    continue;
                }
                if (copy != null && sameRow(copy, tx)) {
                    // A merge that stopped part way already re-filed this one: not a conflict, just done.
                    keepersIds.remove(copy.getTxId());
                    continue;
                }
                // A row of a group both are in is the SHARED refusal's, below: one problem, one line.
                if (copy != null && (tx.getGroupId() == null || !tx.getGroupId().equals(copy.getGroupId()))) {
                    billedBoth(tx);
                }
            }
            for (final Transaction tx : keepersIds.values()) {
                if (tx.getGroupId() != null) {
                    keepersGroups.add(tx.getGroupId());
                }
            }
            for (final Transaction tx : txs) {
                if (tx.getGroupId() != null && keepersGroups.contains(tx.getGroupId())) {
                    addFix("SHARED:" + tx.getGroupId(), Group.MONEY, 1,
                            t("feedback.personRemoval.sharedBoth",
                                    Util.orDefault(tx.getCategory(), tx.getTxId())),
                            Check.PAYMENT, t("feedback.personRemoval.sharedBothWhy", k()),
                            "/admin/payments.jsf", t("feedback.personRemoval.fixPayments"));
                }
            }
        }

        void family() {
            final Family family = cascade().familyOf(subject);
            if (family == null) {
                return;
            }
            items.family(family);
            final boolean soleManager = family.isManager(me)
                    && family.getManagerIds().stream().allMatch(me::equals)
                    && family.getMemberIds().stream().anyMatch(id -> !id.equals(me));
            final Family keeperFamily = merging() ? cascade().familyOf(keeper) : null;
            if (merging()) {
                final boolean seatFalls = family.isManager(me) && !family.isManager(keeper.getId());
                final boolean seatPasses = seatFalls && seatPasses(keeper);
                if (keeperFamily != null && !keeperFamily.getId().equals(family.getId())) {
                    addFix("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.twoFamilies"), Check.SOLE_MANAGER,
                            t("feedback.personRemoval.twoFamiliesWhy"),
                            "/account/family.jsf?id=" + me.getValue(), t("feedback.personRemoval.fixFamily"));
                } else if (seatFalls && !seatPasses && !otherManagerStays(family)) {
                    // The seat cannot pass (a family manager must be mailable, FamilyCommands' rule) and no other
                    // manager who can be mailed would be left: the family would have nobody to manage it.
                    addFix("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.keeperNoAddress"),
                            Check.SOLE_MANAGER, t("feedback.personRemoval.keeperCannotManage", k()),
                            "/account/family.jsf?id=" + me.getValue(), t("feedback.personRemoval.fixFamily"));
                } else if (seatFalls && !seatPasses) {
                    addFixed("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.familyMember"),
                            keeperFamily == null ? Fate.MOVE : Fate.DELETE,
                            t("feedback.personRemoval.familyNoSeat", k()));
                } else if (keeperFamily != null && seatPasses) {
                    addFixed("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.familyMember"), Fate.MOVE,
                            t("feedback.personRemoval.familyTakesManager", k()));
                } else if (keeperFamily != null) {
                    addFixed("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.familyMember"), Fate.DELETE,
                            t("feedback.personRemoval.familySameWhy", k()));
                } else {
                    addFixed("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.familyMember"), Fate.MOVE,
                            t(seatPasses ? "feedback.personRemoval.familyTakesManager"
                                    : "feedback.personRemoval.familyTakesPlace", k()));
                }
                return;
            }
            if (soleManager) {
                final List<MemberOption> members = new ArrayList<>();
                for (final Person.Id id : family.getMemberIds()) {
                    if (id.equals(me)) {
                        continue;
                    }
                    final Person member = load(id);
                    if (member != null) {
                        final boolean hasEmail = EmailAddresses.isValid(member.getEmail());
                        members.add(new MemberOption(id, displayName(member), hasEmail,
                                hasEmail ? null : t("feedback.personRemoval.noEmailNoManager")));
                    }
                }
                findings.add(new Finding("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.soleManager"), null,
                        Fate.BLOCK, Check.SOLE_MANAGER, t("feedback.personRemoval.soleManagerWhy"),
                        "/account/family.jsf?id=" + me.getValue(), t("feedback.personRemoval.fixFamily"), List.of(),
                        null, false, List.copyOf(members)));
            } else {
                add("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.familyMember"), null, Fate.DELETE, null,
                        null);
            }
        }

        /** Whether a manager besides the two people, with a working address, stays to manage the family. */
        private boolean otherManagerStays(final Family family) {
            for (final Person.Id managerId : family.getManagerIds()) {
                if (!managerId.equals(me) && !managerId.equals(keeper.getId())) {
                    final Person manager = load(managerId);
                    if (manager != null && EmailAddresses.isValid(manager.getEmail())) {
                        return true;
                    }
                }
            }
            return false;
        }

        void organizations() {
            int memberships = 0;
            for (final Organization.Id orgId : subject.getOrgIds()) {
                final Organization org = dao().getOrganization(orgId, Cached.NO).orElse(null);
                if (org == null) {
                    continue;
                }
                memberships++;
                items.organization(org);
                if (!org.isAdmin(me)) {
                    continue;
                }
                final String label = t("feedback.personRemoval.orgAdmin", org.getName());
                // A merge passes the seat on only for a caller who could give it themselves: otherwise a people
                // admin could merge an organization's admin into their own record and take the seat.
                if (merging() && callerManages(orgId)) {
                    addFixed("ORG_ADMIN:" + orgId.getValue(), Group.ORGANIZATIONS, 1, label, Fate.MOVE,
                            t("feedback.personRemoval.orgAdminMoves", k()));
                } else if (org.getAdminIds().size() <= 1) {
                    addFix("ORG_ADMIN:" + orgId.getValue(), Group.ORGANIZATIONS, 1, label, Check.SOLE_ADMIN,
                            t("feedback.personRemoval.soleAdminWhy"), "/admin/organizations.jsf",
                            t("feedback.personRemoval.fixOrgAdmins"));
                } else {
                    add("ORG_ADMIN:" + orgId.getValue(), Group.ORGANIZATIONS, 1, label, null, Fate.DELETE, null,
                            null);
                }
            }
            if (memberships > 0) {
                add("ORG_MEMBERSHIPS", Group.ORGANIZATIONS, memberships, t("feedback.personRemoval.orgMemberships"),
                        null, merging() ? Fate.MOVE : Fate.DELETE, null,
                        merging() ? t("feedback.personRemoval.orgMembershipsMove", k()) : null);
            }
            final List<Privilege> held = cascade().privilegesNaming(me);
            final int privileges = held.size();
            items.privileges(held);
            if (privileges > 0) {
                if (merging() && !callerIsSiteAdmin()) {
                    // Who may grant a privilege differs row by row; only a site admin may grant them all.
                    add("PRIVILEGES", Group.ORGANIZATIONS, privileges, t("common.privileges"), null, Fate.DELETE,
                            null, t("feedback.personRemoval.privilegesStay", k()));
                } else if (merging()) {
                    addChoices("PRIVILEGES", Group.ORGANIZATIONS, privileges, t("common.privileges"),
                            null, false, List.of(choice(MOVE, "feedback.personRemoval.choice.giveTo", null, Fate.MOVE),
                                    choice(DROP, "feedback.personRemoval.choice.drop", null, Fate.DELETE)));
                } else {
                    add("PRIVILEGES", Group.ORGANIZATIONS, privileges, t("common.privileges"), null,
                            Fate.DELETE, null, null);
                }
            }
        }

        void conversations() {
            // Album photos outlive their messages (chat retention), and the CHAT choice decides them.
            final List<MediaItem> album = uploads().stream().filter(item -> ChatPhotos.isChatSlot(item.getSlot()))
                    .toList();
            chatCount += album.size();
            items.albumPhotos(album);
            if (chatCount > 0) {
                if (merging()) {
                    addChoices("CHAT", Group.CONVERSATIONS, chatCount, t("feedback.personRemoval.chat"), null, false,
                            List.of(choice(MOVE, "feedback.personRemoval.choice.moveTo",
                                            "feedback.personRemoval.choice.chatMoveNote", Fate.MOVE),
                                    choice(KEEP, "feedback.personRemoval.choice.keepRecord",
                                            "feedback.personRemoval.choice.keepRecordNote", Fate.KEEP)));
                } else {
                    add("CHAT", Group.CONVERSATIONS, chatCount, t("feedback.personRemoval.chat"), null, Fate.KEEP,
                            null, t("feedback.personRemoval.chatWhy"));
                }
            }
            final int blockedBy = (int) cascade().neighbours(subject).stream()
                    .filter(other -> new BlockListCommands().isBlocked(other, me)).count();
            if (blockedBy > 0) {
                if (merging()) {
                    addChoices("BLOCKED_BY", Group.CONVERSATIONS, blockedBy, t("feedback.personRemoval.blockedBy"),
                            null, false,
                            List.of(choice(MOVE, "feedback.personRemoval.choice.blockKeeper", null, Fate.MOVE),
                                    choice(DROP, "feedback.personRemoval.choice.unblock", null, Fate.DELETE)));
                } else {
                    add("BLOCKED_BY", Group.CONVERSATIONS, blockedBy, t("feedback.personRemoval.blockedBy"), null,
                            Fate.DELETE, null, null);
                }
            }
        }

        void created() {
            // Chat-album photos are the CHAT finding's, so one choice decides them.
            final List<MediaItem> media = uploads().stream().filter(item -> !ChatPhotos.isChatSlot(item.getSlot()))
                    .toList();
            items.pictures(media);
            int rooms = 0;
            for (final Trip trip : cascade().everyTrip()) {
                for (final Reservation res : dao().getReservations(trip.getId(), Cached.NO)) {
                    if (me.equals(res.getCreatedBy())) {
                        rooms++;
                        items.reservation(trip, res);
                    }
                }
            }
            final int total = media.size() + rooms;
            if (total == 0) {
                return;
            }
            final String label = t("feedback.personRemoval.created");
            if (merging()) {
                addChoices("CREATED", Group.CREATED, total, label, null, false,
                        List.of(choice(MOVE, "feedback.personRemoval.choice.creditTo", null, Fate.MOVE),
                                choice(KEEP, "feedback.personRemoval.choice.keepRecord",
                                        "feedback.personRemoval.choice.keepCreatedNote", Fate.KEEP)));
            } else {
                add("CREATED", Group.CREATED, total, label, null, Fate.KEEP, null,
                        t("feedback.personRemoval.createdWhy"));
            }
        }

        void account() {
            final boolean login = subject.getEmail() != null && !subject.getEmail().isBlank()
                    && dao().getCredsForCodeLogin(subject.getEmail(), Cached.NO) != null;
            if (login) {
                add("LOGIN", Group.ACCOUNT, 1, t("feedback.personRemoval.login", subject.getEmail()), null,
                        Fate.DELETE, null, merging() ? t("feedback.personRemoval.loginMergeWhy", k()) : null);
            }
            final List<PasskeyCredential> passkeys = dao().getPasskeysForUser(me, Cached.NO);
            items.passkeys(passkeys);
            add("DEVICES", Group.ACCOUNT, passkeys.size(), t("feedback.personRemoval.devices"), null, Fate.DELETE, null,
                    null);
            if (subject.getProfilePhotoSlot() != null) {
                add("PICTURE", Group.ACCOUNT, 1, t("feedback.personRemoval.picture"), null, Fate.DELETE, null, null);
            }
            if (subject.getEmail() != null && dao().getMailProblem(subject.getEmail(), Cached.NO).isPresent()) {
                add("MAIL_PROBLEM", Group.ACCOUNT, 1, t("feedback.personRemoval.mailProblem"), null, Fate.DELETE,
                        null, null);
            }
        }

        void profile() {
            add("PROFILE", Group.PROFILE, 1, t("feedback.personRemoval.profile"), null, Fate.SCRUB, null,
                    merging() ? t("feedback.personRemoval.profileMergeWhy") : t("feedback.personRemoval.profileWhy"));
            final Map<DataId, PersonDataValue> saved = dao().getPersonDataValues(me, Cached.NO);
            final int data = saved.size();
            items.personData(saved);
            if (data > 0) {
                if (merging()) {
                    addChoices("PERSON_DATA", Group.PROFILE, data, t("feedback.personRemoval.personData"), null,
                            false, List.of(choice(MOVE, "feedback.personRemoval.choice.combine", null, Fate.MOVE),
                                    choice(DROP, "feedback.personRemoval.choice.drop", null, Fate.DELETE)));
                } else {
                    add("PERSON_DATA", Group.PROFILE, data, t("feedback.personRemoval.personData"), null, Fate.DELETE,
                            null, null);
                }
            }
        }

        /**
         * Live messages the person wrote in a trip's chat, and their comments on its photos: every photo a message
         * there carries, and every row of its album, since an album photo outlives its message (chat retention).
         */
        private int wroteOn(final Trip trip, final ChatChannel.Id channel) {
            final Set<String> photoKeys = new LinkedHashSet<>();
            int count = 0;
            for (final ChatMessage message : cascade().rawMessages(channel)) {
                for (final ChatAttachment attachment : message.getAttachments()) {
                    if (attachment.getS3Key() != null) {
                        photoKeys.add(attachment.getS3Key());
                    }
                }
                count += wrote(message) ? 1 : 0;
            }
            for (final MediaItem row : dao().getMediaInSlot(ChatPhotos.slotFor(trip.getId()), Cached.NO)) {
                if (row.getS3Key() != null) {
                    photoKeys.add(row.getS3Key());
                }
            }
            for (final String key : photoKeys) {
                count += authored(ChatChannel.Id.forPhoto(key));
            }
            return count;
        }

        /** Live messages the person wrote in one channel, read as stored. */
        private int authored(final ChatChannel.Id channel) {
            return (int) cascade().rawMessages(channel).stream().filter(this::wrote).count();
        }

        private boolean wrote(final ChatMessage message) {
            return me.equals(message.getAuthorId()) && !message.isDeleted();
        }
    }

    // ------------------------------------------------------------------ remove

    /**
     * Removes {@code subjectId} after re-checking everything: the challenge word, reach, and a fresh inventory with
     * no check still refusing. The cascade runs in the self-service order with the admin's policy: access first
     * (nobody signs in mid-way), presence, trips, family, organizations, and the person row last, so a stop part
     * way leaves a findable person and a second attempt finishes the job.
     */
    public Outcome remove(final Person.Id subjectId, final String challenge, final AuditActor actor) {
        if (!DELETE_WORD.equalsIgnoreCase(challenge == null ? "" : challenge.trim())) {
            return new Outcome(false, t("feedback.accountDeletionCommands.typeToConfirm", DELETE_WORD));
        }
        final Person subject = load(subjectId);
        if (subject == null) {
            return new Outcome(false, Text.get("api.shared.noSuchPerson"));
        }
        final PersonInventory inventory = build(subject, null);
        if (inventory.isBlocked()) {
            return new Outcome(false, t("feedback.personRemoval.blocked"));
        }
        final String identity = identity(subject);
        // Read before the cascade: its last step scrubs this same object's name.
        final String name = displayName(subject);
        try {
            runCascade(subject, actor);
        } catch (final RuntimeException | IOException ex) {
            log.error("Person removal did not complete for {}", identity, ex);
            Audit.builder(AuditAction.ALARM, AuditOutcome.FAILURE).actor(actor)
                    .targetPerson(subject.getEmail(), subject.getId().getValue())
                    .message("person.remove: INCOMPLETE for " + identity + ": " + ex).log();
            return new Outcome(false, t("feedback.personRemoval.failed"));
        }
        Audit.builder(AuditAction.PERSON, AuditOutcome.SUCCESS).actor(actor)
                .targetPerson(subject.getEmail(), subject.getId().getValue())
                .message("PERSON_DELETE (admin): " + identity + "; " + tally(inventory)).log();
        return new Outcome(true, t("feedback.personRemoval.removed", name));
    }

    /** The admin cascade: the person's words stay, nobody else is taken along. */
    void runCascade(final Person subject, final AuditActor actor) throws IOException {
        final PersonCascade cascade = cascade();
        cascade.revokeAccess(subject, actor);
        cascade.erasePresence(subject, actor, PersonCascade.Words.KEEP);
        cascade.leaveTrips(subject);
        cascade.detachFamily(subject, List.of());
        cascade.leaveOrganizations(subject);
        cascade.forgetMailProblem(subject);
        cascade.scrubAndSoftDelete(subject);
    }

    /**
     * The sole-manager fix, from inside the removal drawer: makes {@code newManagerId} a manager of the person's
     * family. Through {@link FamilyCommands}' own rules, so who may do it and who may manage stay one rule.
     */
    public Outcome makeManager(final Person.Id subjectId, final Person.Id newManagerId, final AuditActor actor) {
        final Person subject = load(subjectId);
        final Person member = load(newManagerId);
        if (subject == null || member == null || !canRemove(subjectId)) {
            return new Outcome(false, t("feedback.personRemoval.notAllowed"));
        }
        final Family family = cascade().familyOf(subject);
        if (family == null || !family.isMember(newManagerId) || !EmailAddresses.isValid(member.getEmail())) {
            return new Outcome(false, t("feedback.personRemoval.cannotManage"));
        }
        if (!family.isManager(newManagerId)) {
            family.getManagerIds().add(newManagerId);
            try {
                if (!Boolean.TRUE.equals(dao().saveFamily(family))
                        || !Boolean.TRUE.equals(dao().savePerson(managing(member, family)))) {
                    return new Outcome(false, t("feedback.personRemoval.failed"));
                }
            } catch (final IOException | RuntimeException ex) {
                log.error("Could not make {} a manager of family {}", newManagerId, family.getId(), ex);
                return new Outcome(false, t("feedback.personRemoval.failed"));
            }
            Audit.builder(AuditAction.PERSON, AuditOutcome.SUCCESS).actor(actor)
                    .targetPerson(member.getEmail(), newManagerId.getValue())
                    .message("Made " + identity(member) + " a manager of family " + family.getId().getValue()
                            + " (person removal)").log();
        }
        return new Outcome(true, t("feedback.personRemoval.managerMade", displayName(member)));
    }

    /**
     * Whether the plan answers exactly the inventory's choices: a posted choice for a finding that is gone, or a
     * finding with choices the admin never saw (a payment recorded since the sheet was drawn), sends them back to
     * review rather than taking a default they did not pick.
     */
    private static boolean sameFindings(final PersonInventory inventory, final MergePlan plan) {
        for (final String key : plan.choices().keySet()) {
            if (inventory.finding(key) == null) {
                return false;
            }
        }
        return inventory.getFindings().stream()
                .noneMatch(each -> each.isHasChoices() && !plan.choices().containsKey(each.getKey()));
    }

    /**
     * Whether a family manager seat may pass to the person who stays: a family manager must be mailable, as
     * {@code FamilyCommands} requires of everyone it makes a manager.
     */
    static boolean seatPasses(final Person keeper) {
        return EmailAddresses.isValid(keeper.getEmail());
    }

    /**
     * The person with every other family member on their {@code managedUsers}: what authorization reads, kept in
     * step with the family row as {@code FamilyCommands} keeps it when it grants the manager flag.
     */
    static Person managing(final Person manager, final Family family) {
        for (final Person.Id other : family.getMemberIds()) {
            if (!other.equals(manager.getId()) && !manager.getManagedUsers().contains(other)) {
                manager.getManagedUsers().add(other);
            }
        }
        return manager;
    }

    // ------------------------------------------------------------------ merge

    /**
     * Merges {@code duplicateId} into {@code keeperId}: copies the chosen field values, applies each finding's
     * choice, then removes the duplicate with the admin cascade. Refused when the challenge is wrong, when either
     * person is unknown, when anything still refuses, or when the inventory changed since the admin chose (a
     * choice for a finding that is gone, or a new finding with choices the admin never saw: they review again).
     */
    public Outcome merge(final Person.Id duplicateId, final Person.Id keeperId, final MergePlan plan,
            final String challenge, final AuditActor actor) {
        if (!MERGE_WORD.equalsIgnoreCase(challenge == null ? "" : challenge.trim())) {
            return new Outcome(false, t("feedback.accountDeletionCommands.typeToConfirm", MERGE_WORD));
        }
        final PersonInventory inventory = mergeInventory(duplicateId, keeperId);
        if (inventory == null) {
            return new Outcome(false, Text.get("api.shared.noSuchPerson"));
        }
        if (inventory.isBlocked()) {
            return new Outcome(false, t("feedback.personRemoval.blocked"));
        }
        if (!sameFindings(inventory, plan)) {
            return new Outcome(false, t("feedback.personRemoval.changed"));
        }
        final Person duplicate = load(duplicateId);
        final Person keeper = load(keeperId);
        final String identity = identity(duplicate) + " into " + identity(keeper);
        try {
            new PersonMerge(this, duplicate, keeper, inventory, plan, actor).run();
            runCascade(load(duplicateId), actor);
        } catch (final RuntimeException | IOException ex) {
            log.error("Person merge did not complete for {}", identity, ex);
            Audit.builder(AuditAction.ALARM, AuditOutcome.FAILURE).actor(actor)
                    .targetPerson(duplicate.getEmail(), duplicateId.getValue())
                    .message("person.merge: INCOMPLETE for " + identity + ": " + ex).log();
            return new Outcome(false, t("feedback.personRemoval.failed"));
        }
        Audit.builder(AuditAction.PERSON, AuditOutcome.SUCCESS).actor(actor)
                .targetPerson(keeper.getEmail(), keeperId.getValue())
                .message("PERSON_MERGE: " + identity + "; fields=" + plan.takeFields() + "; choices="
                        + choicesText(inventory, plan) + "; " + tally(inventory)).log();
        return new Outcome(true, t("feedback.personRemoval.merged", displayName(duplicate), displayName(keeper)));
    }

    /**
     * The keeper's balance per organization before and after a merge's money moves, for the Review step. Only
     * when the transactions are re-filed does anything move.
     */
    public List<BalanceLine> balancesAfter(final PersonInventory inventory, final MergePlan plan) {
        if (inventory == null || !inventory.isMerge()) {
            return List.of();
        }
        final Finding txs = inventory.finding("TRANSACTIONS");
        final boolean refile = txs != null && MOVE.equals(plan.codeFor(txs));
        // Only the duplicate's organizations: those are the balances a merge can change; the keeper's others are not
        // this page's to show. Nor is one the duplicate has left and the caller does not administer: they may still
        // have rows there, and the transactions' own items say how many.
        final List<Transaction> theirs = transactionsOf(inventory.getSubjectId());
        // A lodging bill the merge closes is not re-filed, so it moves nothing.
        final Map<String, Long> refiled = balancesByOrg(theirs.stream()
                .filter(tx -> !inventory.closesBill(tx.getTxId(), plan)).toList());
        final Map<String, Long> before = balancesByOrg(transactionsOf(inventory.getKeeperId()));
        final List<BalanceLine> out = new ArrayList<>();
        for (final String orgId : balancesByOrg(theirs).keySet()) {
            if (!callerReachesOrg(orgId)) {
                continue;
            }
            final long moved = refile ? refiled.getOrDefault(orgId, 0L) : 0L;
            out.add(new BalanceLine(orgName(orgId), before.getOrDefault(orgId, 0L), moved));
        }
        return out;
    }

    /** The findings with the plan's choices applied, for the Review step's list. */
    public List<Finding> chosen(final PersonInventory inventory, final MergePlan plan) {
        final List<Finding> out = new ArrayList<>();
        for (final Finding each : inventory.getFindings()) {
            if (!each.isHasChoices()) {
                out.add(each);
                continue;
            }
            final Choice picked = each.choice(plan.choices().get(each.getKey()));
            // The finding's own note (a coordinator seat that stays) holds whichever choice is picked.
            final String why = picked.getNote() == null ? each.getWhy()
                    : each.getWhy() == null ? picked.getNote() : picked.getNote() + " " + each.getWhy();
            out.add(new Finding(each.getKey(), each.getGroup(), each.getCount(), each.getLabel(), picked.getLabel(),
                    picked.getFate(), each.getCheck(), why, each.getFixUrl(), each.getFixLabel(),
                    each.getChoices(), picked.getCode(), each.isConflict(), each.getMembers(), each.getItems()));
        }
        return out;
    }

    // ------------------------------------------------------------------ values

    /** The fields a merge can take from the duplicate. The sign-in email is not one: it changes how they sign in. */
    static final List<String> MERGE_FIELDS = List.of("nickname", "first", "middle", "last", "cell", "address",
            "birthdate", "tsa", "passport", "emergencyName", "emergencyPhone", "notes");
    /** Each merge field's label key: the shared words where the product already has them. */
    private static final Map<String, String> FIELD_LABELS = Map.ofEntries(
            Map.entry("nickname", "feedback.personRemoval.field.nickname"),
            Map.entry("first", "common.firstName"),
            Map.entry("middle", "feedback.personRemoval.field.middle"),
            Map.entry("last", "common.lastName"),
            Map.entry("cell", "feedback.personRemoval.field.cell"),
            Map.entry("address", "common.address"),
            Map.entry("birthdate", "common.birthdate"),
            Map.entry("tsa", "feedback.personRemoval.field.tsa"),
            Map.entry("passport", "feedback.personRemoval.field.passport"),
            Map.entry("emergencyName", "feedback.familyCommands.fieldEmergencyContact"),
            Map.entry("emergencyPhone", "feedback.personRemoval.field.emergencyPhone"),
            Map.entry("notes", "common.notes"));
    private static final Set<String> PRIVATE_FIELDS = Set.of("birthdate", "tsa", "passport", "emergencyName",
            "emergencyPhone", "notes");

    /** The fields whose values differ and where the duplicate has one, in display order. */
    static List<FieldDiff> diffs(final Person keeper, final Person duplicate) {
        final List<FieldDiff> out = new ArrayList<>();
        for (final String field : MERGE_FIELDS) {
            final String kept = fieldText(keeper, field);
            final String other = fieldText(duplicate, field);
            if (!other.isBlank() && !other.equals(kept)) {
                out.add(new FieldDiff(field, Text.get(FIELD_LABELS.get(field)), kept, other,
                        PRIVATE_FIELDS.contains(field)));
            }
        }
        return out;
    }

    static String fieldText(final Person person, final String field) {
        final Object value = switch (field) {
            case "nickname" -> person.getNickname();
            case "first" -> person.getFirst();
            case "middle" -> person.getMiddle();
            case "last" -> person.getLast();
            case "cell" -> person.getCell();
            case "address" -> person.getAddress() == null ? null : person.getAddress().oneLine();
            case "birthdate" -> person.getBirthdate();
            case "tsa" -> person.getTsa();
            case "passport" -> passportText(person);
            case "emergencyName" -> person.getEmergencyContactName();
            case "emergencyPhone" -> person.getEmergencyContactPhone();
            case "notes" -> person.getNotes();
            default -> null;
        };
        return value == null ? "" : value.toString().trim();
    }

    /** A passport as one line: number, country, expiry. */
    private static String passportText(final Person person) {
        if (person.getPassport() == null) {
            return null;
        }
        final List<String> parts = new ArrayList<>();
        for (final Object part : new Object[] {person.getPassport().getNumber(), person.getPassport().getCountry(),
                person.getPassport().getExpires()}) {
            if (part != null && !part.toString().isBlank()) {
                parts.add(part.toString().trim());
            }
        }
        return String.join(", ", parts);
    }

    /** Copies one field's value from the duplicate onto the keeper. */
    static void takeField(final Person keeper, final Person duplicate, final String field) {
        switch (field) {
            case "nickname" -> keeper.setNickname(duplicate.getNickname());
            case "first" -> keeper.setFirst(duplicate.getFirst());
            case "middle" -> keeper.setMiddle(duplicate.getMiddle());
            case "last" -> keeper.setLast(duplicate.getLast());
            case "cell" -> keeper.setCell(duplicate.getCell());
            case "address" -> keeper.setAddress(duplicate.getAddress());
            case "birthdate" -> keeper.setBirthdate(duplicate.getBirthdate());
            case "tsa" -> keeper.setTsa(duplicate.getTsa());
            case "passport" -> keeper.setPassport(duplicate.getPassport());
            case "emergencyName" -> keeper.setEmergencyContactName(duplicate.getEmergencyContactName());
            case "emergencyPhone" -> keeper.setEmergencyContactPhone(duplicate.getEmergencyContactPhone());
            case "notes" -> keeper.setNotes(duplicate.getNotes());
            default -> throw new IllegalArgumentException("Not a merge field: " + field);
        }
    }

    // ------------------------------------------------------------------ lookups

    Person load(final Person.Id personId) {
        return personId == null ? null : dao().getPerson(personId, Cached.NO).orElse(null);
    }

    /** A live registration: one whose status is not NOT_REGISTERED. */
    Optional<Registration> liveRegistration(final String tripId, final Person.Id personId) {
        return dao().getRegistration(tripId, personId, Cached.NO)
                .filter(reg -> reg.getStatus() != Registration.Status.NOT_REGISTERED);
    }

    /** On the roster, on the staff, or signed up for one of the trip's events. */
    static boolean seated(final Trip trip, final Person.Id who) {
        if ((trip.getPeople() != null && trip.getPeople().contains(who))
                || (trip.getDirectorIds() != null && trip.getDirectorIds().contains(who))
                || (trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(who))) {
            return true;
        }
        for (final TripEvent event : trip.getTripEvents()) {
            if (event.getParticipants() != null && event.getParticipants().contains(who)) {
                return true;
            }
        }
        return false;
    }

    static String statusOf(final Optional<Registration> reg) {
        return reg.map(Registration::getStatus).map(Registration.Status::getLabel)
                .orElse(Text.get("feedback.personRemoval.onRoster"));
    }

    List<Transaction> transactionsOf(final Person.Id personId) {
        return dao().getTransactions(personId, Cached.NO).stream()
                .filter(tx -> tx != null && tx.getDeleted() == null)
                .toList();
    }

    /** Signed balance per organization id ("" for org-less rows), in cents: negative means they owe. */
    static Map<String, Long> balancesByOrg(final List<Transaction> txs) {
        final Map<String, Long> balances = new LinkedHashMap<>();
        for (final Transaction tx : txs) {
            balances.merge(Util.orDefault(tx.getOrgId(), ""), AccountDeletionCommands.shareCents(tx), Long::sum);
        }
        return balances;
    }

    /** Media rows this person uploaded: library pictures and chat-album photos, by id or by address. */
    List<MediaItem> uploadsOf(final Person person) {
        final String id = person.getId().getValue();
        final String email = person.getEmail();
        return dao().getAllMedia(Cached.NO).stream()
                .filter(item -> item.getUploadedBy() != null
                        && (item.getUploadedBy().equals(id)
                        || (email != null && !email.isBlank() && item.getUploadedBy().equalsIgnoreCase(email))))
                .toList();
    }

    String orgName(final String orgId) {
        if (orgId == null || orgId.isEmpty()) {
            return t("feedback.ledgerCommands.unassignedOrgName");
        }
        return dao().getOrganization(Organization.Id.from(orgId), Cached.YES)
                .map(Organization::getName).orElse(orgId);
    }

    private static String tally(final PersonInventory inventory) {
        final StringBuilder out = new StringBuilder();
        for (final Finding each : inventory.getFindings()) {
            out.append(each.getKey()).append('=').append(each.getCount()).append(' ');
        }
        return out.toString().trim();
    }

    private static String choicesText(final PersonInventory inventory, final MergePlan plan) {
        final StringBuilder out = new StringBuilder();
        for (final Finding each : inventory.getFindings()) {
            if (each.isHasChoices()) {
                out.append(each.getKey()).append('=').append(plan.codeFor(each)).append(' ');
            }
        }
        return out.toString().trim();
    }

    static String identity(final Person person) {
        return displayName(person) + " <" + Util.orDefault(person.getEmail(), "") + "> ("
                + person.getId().getValue() + ")";
    }

    static String displayName(final Person person) {
        return (Util.orDefault(person.getFirst(), "") + " " + Util.orDefault(person.getLast(), "")).strip();
    }

    static String money(final long cents) {
        return String.format(Locale.US, "$%,.2f", cents / 100d);
    }

    private static String t(final String key, final Object... args) {
        return Text.get(key, args);
    }
}
