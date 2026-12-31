package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.paulsens.trip.action.PersonInventory.Check;
import org.paulsens.trip.action.PersonInventory.Choice;
import org.paulsens.trip.action.PersonInventory.Fate;
import org.paulsens.trip.action.PersonInventory.FieldDiff;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonInventory.Group;
import org.paulsens.trip.action.PersonInventory.MemberOption;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Creds;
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
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.pay.LodgingBiller;
import org.paulsens.trip.util.EmailAddresses;
import org.paulsens.trip.util.Util;

import static org.paulsens.trip.action.PersonRemovalCommands.BED_FREED;
import static org.paulsens.trip.action.PersonRemovalCommands.BILLED_ONCE;
import static org.paulsens.trip.action.PersonRemovalCommands.DROP;
import static org.paulsens.trip.action.PersonRemovalCommands.KEEP;
import static org.paulsens.trip.action.PersonRemovalCommands.MOVE;
import static org.paulsens.trip.action.PersonRemovalCommands.USE;
import static org.paulsens.trip.action.PersonRemovalCommands.WITHHELD_WHY;
import static org.paulsens.trip.action.PersonRemovalCommands.amountHidden;
import static org.paulsens.trip.action.PersonRemovalCommands.balancesByOrg;
import static org.paulsens.trip.action.PersonRemovalCommands.displayName;
import static org.paulsens.trip.action.PersonRemovalCommands.keeperSleepsElsewhere;
import static org.paulsens.trip.action.PersonRemovalCommands.money;
import static org.paulsens.trip.action.PersonRemovalCommands.seated;

/**
 * One inventory being built ({@code docs/person-delete.md}): what {@link PersonRemovalCommands} shows before a removal
 * or a merge, and checks again when it runs one. Every trip is walked once (registrations, seats, rooms, waivers,
 * reminder records, chat) and every other store is read by its own index, uncached: this decides a write.
 */
final class PersonScan {
    private final PersonRemovalCommands removal;
    private final Person subject;
    private final Person keeper;
    private final Person.Id me;
    /** Trips on which the keeper takes a coordinator role from the duplicate ({@link PersonInventory}). */
    private final Set<String> roleTrips = new LinkedHashSet<>();
    private final List<Finding> findings = new ArrayList<>();
    /** The caller's own record, which names everything. */
    private final boolean own;
    /** What a merge's counts are made of, recorded as each row is read. */
    private final PersonMergeItems items;
    private final LocalDateTime now = LocalDateTime.now();
    /** Every trip's reservations by id, as {@link #trips} reads them: what a lodging bill was for. */
    private final Map<String, Reservation> stays = new HashMap<>();
    /** The reservations the person made, as {@link #trips} meets them, so {@link #created} reads no trip again. */
    private final List<Made> made = new ArrayList<>();
    /** {@link PersonInventory#getBedBills()}. */
    private final Map<String, String> bedBills = new HashMap<>();
    /**
     * The duplicate's stays the merge frees whatever is chosen
     * ({@link PersonRemovalCommands#keeperSleepsElsewhere}), by id.
     */
    private final Set<String> freedStays = new HashSet<>();
    private int chatCount;
    /** The person's uploads, read once: a whole-table read that two findings split by slot. */
    private List<MediaItem> uploads;

    PersonScan(final PersonRemovalCommands removal, final Person subject, final Person keeper) {
        this.removal = removal;
        this.subject = subject;
        this.keeper = keeper;
        this.me = subject.getId();
        this.items = new PersonMergeItems(removal, subject, keeper);
        this.own = removal.isCaller(me);
    }

    /** What removing the person, or merging them into the keeper, would do. */
    PersonInventory inventory() {
        reach();
        if (findings.stream().anyMatch(each -> "REACH".equals(each.getKey()))) {
            // Reach over only some of their organizations: say so and list nothing, because the rest of the scan
            // would name another organization's trips, money and members. Your own record lists everything.
            return answer(List.copyOf(findings), List.of(), Map.of());
        }
        trips();
        moneyRows();
        family();
        organizations();
        conversations();
        created();
        account();
        profile();
        return answer(findings.stream().map(items::attach).toList(),
                merging() ? PersonRemovalCommands.diffs(keeper, subject) : List.of(), Map.copyOf(bedBills));
    }

    private PersonInventory answer(final List<Finding> listed, final List<FieldDiff> diffs,
            final Map<String, String> bills) {
        return new PersonInventory(subject.getId(), merging() ? keeper.getId() : null,
                displayName(subject), merging() ? displayName(keeper) : null, listed, diffs, chatCount, bills,
                oldRecord(), Set.copyOf(roleTrips));
    }

    /** Whether the one leaving is a record the old trash icon deleted: its names are kept, marked. */
    private boolean oldRecord() {
        return subject.getDeleted() != null;
    }

    private DAO dao() {
        return removal.dao();
    }

    private PersonCascade cascade() {
        return removal.cascade();
    }

    private static String t(final String key, final Object... args) {
        return Text.get(key, args);
    }

    private boolean merging() {
        return keeper != null;
    }

    private List<MediaItem> uploads() {
        if (uploads == null) {
            uploads = removal.uploadsOf(subject);
        }
        return uploads;
    }

    /** What a button or a note calls the person who stays ({@link PersonRemovalCommands#sheetName}). */
    private String k() {
        return keeper == null ? "" : PersonRemovalCommands.sheetName(keeper, subject);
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

    /** A merge choice with a note that holds whichever is picked. */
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

    private void reach() {
        if (removal.canRemove(me)) {
            return;
        }
        if (removal.isCaller(me)) {
            // No check: the pages key "Ask a site admin" on REACH, and a site admin cannot do this either.
            add("SELF", Group.ORGANIZATIONS, 1, t("feedback.personRemoval.self"), null, Fate.BLOCK, null,
                    t("feedback.personRemoval.selfWhy"));
        } else {
            add("REACH", Group.ORGANIZATIONS, 1, t("feedback.personRemoval.reach"), null, Fate.BLOCK,
                    Check.REACH, t("feedback.personRemoval.reachWhy"));
        }
    }

    private void trips() {
        int seatsPast = 0;
        boolean movablePast = false;
        int roomsPast = 0;
        int roomsFreed = 0;
        int waivers = 0;
        int reminders = 0;
        // A set: a guest has a guest row and a membership row for the same chat.
        final Set<ChatChannel.Id> chats = new LinkedHashSet<>();
        int seatsStay = 0;
        boolean seatPasses = false;
        for (final Trip trip : cascade().tripsToSweep(me)) {
            items.walked(trip);
            final boolean ended = PersonCascade.ended(trip, now);
            final boolean told = told(trip.getOrgId());
            // One ended trip the keeper would gain something on is enough to ask, so the rest are not read.
            movablePast = movablePast || (ended && merging() && removal.keeperGains(trip, me, keeper.getId()));
            seatPasses |= ended && coordinatorPasses(trip);
            // A title names another organization's trip as an item does, so it follows the items' rule.
            final String title = told
                    ? Util.orDefault(trip.getTitle(), trip.getId()) : t("feedback.personRemoval.tripWithheld");
            final boolean seated = seated(trip, me);
            final Optional<Registration> reg = removal.liveRegistration(trip.getId(), me);
            // In a merge a private event note the keeper lacks counts as a place on the trip, though the person is
            // otherwise not on it: the note is deleted unless it moves, so a line must be there to say so.
            final boolean notesOnly = !seated && reg.isEmpty() && merging() && notesToGain(trip);
            if (reg.isPresent() || seated || notesOnly) {
                if (ended || told) {
                    items.place(ended ? "TRIPS_PAST" : "TRIP:" + trip.getId(), trip, reg, ended);
                }
                if (!ended && notesOnly) {
                    upcomingNotes(trip, title);
                } else if (!ended) {
                    upcomingTrip(trip, title, reg);
                } else {
                    seatsPast++;
                    seatsStay += coordinatorStays(trip) ? 1 : 0;
                    // Out of the caller's reach the line stays a question, so it refuses as every such decision
                    // does, and reads the same whether or not the keeper is on that trip too.
                    movablePast |= !told;
                }
            }
            final List<Reservation> tripStays = dao().getReservations(trip.getId(), Cached.NO);
            final List<Reservation> beds = new ArrayList<>();
            // Out of the caller's reach a merge gives and frees no bed, on a past trip either: rooms() refuses.
            final boolean refused = merging() && !told;
            for (final Reservation res : tripStays) {
                stays.put(res.getId().getValue(), res);
                if (me.equals(res.getCreatedBy())) {
                    made.add(new Made(trip, res));
                }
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
            pastTrips(seatsPast, seatNotes(seatsStay > 0, seatPasses, movablePast), movablePast);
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
                        List.of(choice(MOVE, "feedback.personRemoval.choice.addToChats",
                                        "feedback.personRemoval.choice.addToChatsNote", Fate.MOVE),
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
     * Whether an amount of this organization's may be shown to the caller: on their own record, and otherwise to an
     * Org Finance Viewer there. A caller who reaches the organization and reads no money gets the same line, check
     * and choice with the amount left out.
     */
    private boolean readsMoney(final String orgId) {
        return own || removal.callerReadsMoney(orgId);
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
        final Optional<Registration> theirs = removal.liveRegistration(trip.getId(), keeper.getId());
        final boolean keeperToo = theirs.isPresent() || seated(trip, keeper.getId());
        // The role passes whatever is picked here, "Cancel it" included, so the line says so (the past trips' too),
        // of this trip: "a trip whose organization you manage" would read as some other one.
        final String passes = coordinatorPasses(trip) ? t("feedback.personRemoval.coordinatorPassesHere", k()) : null;
        final String seatNote = coordinatorStays(trip) ? t("feedback.personRemoval.coordinatorStays", k()) : passes;
        // A keeper with a registration of their own is left out: on the roster while still Pending they could no
        // longer be approved (Trip.canJoin refuses anyone already on it).
        final boolean moveFirst = theirs.isEmpty() && !PersonRemovalCommands.names(trip.getPeople(), keeper.getId())
                && removal.keeperGains(trip, me, keeper.getId());
        addChoices(key, Group.TRIPS, 1, label, null, keeperToo,
                tripChoices(keeperToo, theirs.isPresent(), reg.isPresent(), moveFirst), seatNote);
    }

    /**
     * The past trips' line. A merge asks only when a move would give the keeper something on an ended trip (owner,
     * 2026-12-28): where the keeper already has all of it, both answers ended the same way, and a question about a
     * trip "both" are registered for read as if the keeper's own registration were at stake. Each answer says what
     * it does to each person, for the same reason. {@code seatNote} says what becomes of a coordinator seat, which
     * no answer here decides.
     */
    private void pastTrips(final int seats, final String seatNote, final boolean movable) {
        final String label = t("feedback.personRemoval.tripsPast");
        if (!merging()) {
            add("TRIPS_PAST", Group.TRIPS, seats, label, null, Fate.DELETE, null, null);
        } else if (movable) {
            addChoices("TRIPS_PAST", Group.TRIPS, seats, label, null, false,
                    List.of(choice(MOVE, "feedback.personRemoval.choice.moveTo",
                                    "feedback.personRemoval.choice.pastMoveNote", Fate.MOVE),
                            choice(DROP, "feedback.personRemoval.choice.dontMove",
                                    "feedback.personRemoval.choice.pastDropNote", Fate.DELETE)), seatNote);
        } else {
            final String nothing = t("feedback.personRemoval.tripsPastNothing", k());
            addFixed("TRIPS_PAST", Group.TRIPS, seats, label, Fate.DELETE,
                    seatNote == null ? nothing : nothing + " " + seatNote);
        }
    }

    /**
     * An upcoming trip where the duplicate has private event notes and nothing else. It is no registration, so the
     * registration line's words would mislead ("Cancel it" with nothing to cancel), and it is never a line both
     * have: with the keeper on the trip that line's default is to drop the duplicate's side, here the only copy of
     * the note. Moving it writes the note and nothing else ({@code PersonMerge.moveEvent}).
     */
    private void upcomingNotes(final Trip trip, final String title) {
        final String key = "TRIP:" + trip.getId();
        final String label = t("feedback.personRemoval.tripNotes", title);
        if (!told(trip.getOrgId())) {
            addWithheld(key, Group.TRIPS, label);
            return;
        }
        addChoices(key, Group.TRIPS, 1, label, null, false, List.of(
                choice(MOVE, "feedback.personRemoval.choice.moveTo", "feedback.personRemoval.choice.notesMoveNote",
                        Fate.MOVE),
                choice(DROP, "feedback.personRemoval.choice.dontMove", "feedback.personRemoval.choice.notesDropNote",
                        Fate.DELETE)));
    }

    /**
     * What an upcoming trip offers, the default first. The only live registration of the two is never dropped by
     * default, and never replaced: "use this one" is offered only when both are registered. A move into a
     * keeper who is registered brings the roster place and event sign-ups; their registration stays.
     */
    private List<Choice> tripChoices(final boolean keeperToo, final boolean keeperRegistered,
            final boolean registered, final boolean moveFirst) {
        // Every answer says what it does to each person (owner, 2026-12-28, as on the past trips' line).
        final Choice move = choice(MOVE, "feedback.personRemoval.choice.moveTo",
                "feedback.personRemoval.choice.upcomingMoveNote", Fate.MOVE);
        if (!keeperToo || registered && !keeperRegistered) {
            return List.of(move, choice(DROP, "feedback.personRemoval.choice.cancel",
                    "feedback.personRemoval.choice.cancelNote", Fate.DELETE));
        }
        final Choice drop = choice(DROP, "feedback.personRemoval.choice.dropDuplicate", keeperRegistered
                ? "feedback.personRemoval.choice.dropDuplicateNote"
                : "feedback.personRemoval.choice.dropDuplicatePlaceNote", Fate.DELETE);
        if (registered) {
            return List.of(drop, choice(USE, "feedback.personRemoval.choice.useDuplicate",
                    "feedback.personRemoval.choice.useDuplicateNote", Fate.MOVE));
        }
        // A keeper with no roster place and no registration is "on the trip" through an event sign-up or a role
        // alone. That is also the state a move leaves when one of its saves lands and a later one fails, so where
        // the move would still give them something the run again must default to it, or what is left is dropped.
        return moveFirst ? List.of(move, drop) : List.of(drop, move);
    }

    /**
     * Whether the duplicate holds a director or facilitator seat on this trip that the merge will not pass on
     * ({@link PersonMerge}: only for a caller who manages the trip's organization), so its line says so.
     */
    private boolean coordinatorStays(final Trip trip) {
        final boolean coordinator = (trip.getDirectorIds() != null && trip.getDirectorIds().contains(me))
                || (trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(me));
        return merging() && coordinator && !removal.callerManagesTrip(trip);
    }

    /**
     * Whether the keeper takes a director or facilitator role on this trip that they do not hold: the merge passes
     * it on whatever is chosen for the trip ({@code PersonMerge.takeSeats}), so a line that says nothing of the
     * keeper's changes would be wrong about it. A trip where it does is noted for the merge, which stops if the role
     * can no longer pass by then.
     */
    private boolean coordinatorPasses(final Trip trip) {
        final Person.Id keep = keeper == null ? null : keeper.getId();
        final boolean director = trip.getDirectorIds() != null && trip.getDirectorIds().contains(me)
                && !trip.getDirectorIds().contains(keep);
        final boolean facilitator = trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(me)
                && !trip.getFacilitatorIds().contains(keep);
        final boolean passes = merging() && (director || facilitator) && removal.callerManagesTrip(trip);
        if (passes) {
            roleTrips.add(trip.getId());
        }
        return passes;
    }

    /** Whether the duplicate wrote a private note on one of the trip's events that the keeper's does not carry. */
    private boolean notesToGain(final Trip trip) {
        return trip.getTripEvents().stream().anyMatch(this::noteToGain);
    }

    private boolean noteToGain(final TripEvent event) {
        final String note = PersonRemovalCommands.eventNote(event, me);
        return note != null
                && !PersonRemovalCommands.carriesNote(PersonRemovalCommands.eventNote(event, keeper.getId()), note);
    }

    /**
     * What the past trips' line says of coordinator seats: one that goes with the duplicate, one that passes. On a
     * line that {@code asks}, the second says it holds whatever is chosen: an admin who picked "Do not move" to keep
     * a seat from passing would otherwise give it away unawares.
     */
    private String seatNotes(final boolean stays, final boolean passes, final boolean asks) {
        if (stays && passes) {
            // One sentence: side by side, "goes with this person" and "takes this person's seat" read as a
            // contradiction, though each is true of a different trip.
            return t("feedback.personRemoval.coordinatorMixed", k());
        }
        if (stays) {
            return t("feedback.personRemoval.coordinatorStays", k());
        }
        return passes ? t(asks ? "feedback.personRemoval.coordinatorPassesEither"
                : "feedback.personRemoval.coordinatorPasses", k()) : null;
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

    private void moneyRows() {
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
                        t("feedback.personRemoval.paymentOpen", readsMoney(payment.getOrgId())
                                ? money(payment.getTotalChargedCents()) : amountHidden()),
                        Check.PAYMENT, t("feedback.personRemoval.paymentOpenWhy"),
                        "/admin/paymentLookup.jsf", t("feedback.personRemoval.fixPayments"));
            }
        }
        final List<Transaction> txs = removal.transactionsOf(me);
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
                            t("feedback.personRemoval.balanceOwed", readsMoney(balance.getKey())
                                    ? money(-balance.getValue()) : amountHidden(), removal.orgName(balance.getKey())),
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
     * theirs is freed whatever is chosen, and its bill gets a line of its own. Any other stay on an upcoming trip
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
                addClosed(BED_FREED + tx.getTxId(), readsMoney(tx.getOrgId())
                        ? t("feedback.personRemoval.bedFreed", money(Math.abs(AccountDeletionCommands.shareCents(tx))))
                        : t("feedback.personRemoval.bedFreedHidden", amountHidden()),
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
        final List<Transaction> keepers = removal.transactionsOf(keeper.getId());
        final Set<String> keepersGroups = new HashSet<>();
        final Map<String, Transaction> keepersIds = new HashMap<>();
        for (final Transaction tx : keepers) {
            keepersIds.put(tx.getTxId(), tx);
        }
        for (final Transaction tx : txs) {
            final Transaction copy = keepersIds.get(PersonMerge.keeperTxId(tx.getTxId(), me, keeper.getId()));
            if (copy != null && billedForTheKeepersBed(tx)) {
                // Before the re-run test below: two equal shares of one room can read as a re-filed copy. The
                // merge closes the duplicate's bill instead of re-filing it, and the Activity step says so.
                keepersIds.remove(copy.getTxId());
                addClosed(BILLED_ONCE + tx.getTxId(), t("feedback.personRemoval.billedBoth",
                        Util.orDefault(tx.getCategory(), tx.getTxId())),
                        t("feedback.personRemoval.billedOnceWhy", k()));
                continue;
            }
            if (copy != null && PersonMerge.sameRow(copy, tx)) {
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

    private void family() {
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
            // Also for a keeper who is a manager already and would still be handed somebody (rolePasses).
            final boolean seatPasses = PersonRemovalCommands.rolePasses(keeper, family, subject);
            if (keeperFamily != null && !keeperFamily.getId().equals(family.getId())) {
                addFix("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.twoFamilies"), Check.SOLE_MANAGER,
                        t("feedback.personRemoval.twoFamiliesWhy"),
                        "/account/family.jsf?id=" + me.getValue(), t("feedback.personRemoval.fixFamily"));
            } else if (seatPasses && !removal.callerMayHand(
                    PersonRemovalCommands.mergeHands(keeper, family, subject))) {
                // The role would pass, and with it everyone it manages: only for a caller who may change how each
                // of them signs in (PersonRemovalCommands.callerMayHand). The merge asks again as it runs.
                add("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.managerRoleReach"), null, Fate.BLOCK,
                        Check.REACH, t("feedback.personRemoval.managerRoleReachWhy", k()));
            } else if (!removal.gainingManagers(family, keeper, me).isEmpty()
                    && !removal.callerMayHand(List.of(keeper.getId()))) {
                // The keeper would join, and the family's managers would act for them and could decide how they
                // sign in: the sign-in rule over the keeper, as for any link an admin makes (FamilyCommands).
                add("FAMILY", Group.FAMILY, 1, t("feedback.personRemoval.familyJoinReach"), null, Fate.BLOCK,
                        Check.REACH, t("feedback.personRemoval.familyJoinReachWhy", k()));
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
                final Person member = removal.load(id);
                if (member != null) {
                    members.add(managerOption(member, family));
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

    /**
     * A member offered as the family's next manager: one with a working address, whom this caller may hand the
     * other members to ({@link PersonRemovalCommands#callerMayHand}); otherwise the reason beside the name.
     */
    private MemberOption managerOption(final Person member, final Family family) {
        final String reason;
        if (!EmailAddresses.isValid(member.getEmail())) {
            reason = t("feedback.personRemoval.noEmailNoManager");
        } else if (!removal.callerMayHand(PersonRemovalCommands.handedTo(member.getId(), family, null))) {
            reason = t("feedback.personRemoval.managerNeedsSiteAdmin", displayName(member));
        } else {
            reason = null;
        }
        return new MemberOption(member.getId(), displayName(member), reason == null, reason);
    }

    /** Whether a manager besides the two people, with a working address, stays to manage the family. */
    private boolean otherManagerStays(final Family family) {
        for (final Person.Id managerId : family.getManagerIds()) {
            if (!managerId.equals(me) && !managerId.equals(keeper.getId())) {
                final Person manager = removal.load(managerId);
                if (manager != null && EmailAddresses.isValid(manager.getEmail())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void organizations() {
        int memberships = 0;
        for (final Organization.Id orgId : subject.getOrgIds()) {
            final Organization org = dao().getOrganization(orgId, Cached.NO).orElse(null);
            if (org == null) {
                continue;
            }
            // A merge changes nothing where both are members, so it says nothing (owner, 2026-12-23). One out of
            // the caller's reach counts whether or not the keeper is in it: which it is, is not theirs to know.
            if (!merging() || !keeper.getOrgIds().contains(orgId) || !items.reaches(orgId.getValue())) {
                memberships++;
                items.organization(org);
            }
            if (!org.isAdmin(me)) {
                continue;
            }
            final String label = t("feedback.personRemoval.orgAdmin", org.getName());
            // A merge passes the seat on only for a caller who could give it themselves: otherwise a people
            // admin could merge an organization's admin into their own record and take the seat.
            if (merging() && removal.callerManages(orgId)) {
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
            if (merging() && !removal.callerIsSiteAdmin()) {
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

    private void conversations() {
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

    /** A reservation the person made, and its trip. */
    private record Made(Trip trip, Reservation stay) {
    }

    private void created() {
        // Chat-album photos are the CHAT finding's, so one choice decides them.
        final List<MediaItem> media = uploads().stream().filter(item -> !ChatPhotos.isChatSlot(item.getSlot()))
                .toList();
        items.pictures(media);
        for (final Made each : made) {
            items.reservation(each.trip(), each.stay());
        }
        final int total = media.size() + made.size();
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

    private void account() {
        // What the cascade does, said the same way: a login for the address that belongs to somebody else, and a
        // delivery problem on an address a live person holds now, are theirs and stay (an old record's duplicate).
        final Creds creds = subject.getEmail() == null || subject.getEmail().isBlank() ? null
                : dao().getCredsForCodeLogin(subject.getEmail(), Cached.NO);
        if (creds != null && me.equals(creds.getUserId())) {
            add("LOGIN", Group.ACCOUNT, 1, t(merging() ? "feedback.personRemoval.loginMerge"
                            : "feedback.personRemoval.login", subject.getEmail()), null,
                    Fate.DELETE, null, merging() ? t("feedback.personRemoval.loginMergeWhy", k()) : null);
        }
        final List<PasskeyCredential> passkeys = dao().getPasskeysForUser(me, Cached.NO);
        items.passkeys(passkeys);
        add("DEVICES", Group.ACCOUNT, passkeys.size(), t("feedback.personRemoval.devices"), null, Fate.DELETE, null,
                null);
        if (subject.getProfilePhotoSlot() != null) {
            add("PICTURE", Group.ACCOUNT, 1, t("feedback.personRemoval.picture"), null, Fate.DELETE, null, null);
        }
        final String address = cascade().ownAddress(subject);
        if (address != null && dao().getMailProblem(address, Cached.NO).isPresent()) {
            add("MAIL_PROBLEM", Group.ACCOUNT, 1, t("feedback.personRemoval.mailProblem"), null, Fate.DELETE,
                    null, null);
        }
    }

    private void profile() {
        // In a merge the Values step has shown every value that differs, so there is nothing to add.
        if (!merging()) {
            add("PROFILE", Group.PROFILE, 1, t("feedback.personRemoval.profile"), null, Fate.SCRUB, null,
                    t(oldRecord() ? "feedback.personRemoval.profileWhyOld" : "feedback.personRemoval.profileWhy"));
        }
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

    /** Live messages the person wrote in a trip's chat, and their comments on its photos. */
    private int wroteOn(final Trip trip, final ChatChannel.Id channel) {
        final PersonCascade cascade = cascade();
        final List<ChatMessage> messages = cascade.rawMessages(channel);
        int count = written(messages);
        for (final List<ChatMessage> comments
                : cascade.photoThreads(cascade.photoKeys(trip.getId(), messages)).values()) {
            count += written(comments);
        }
        return count;
    }

    private int written(final List<ChatMessage> messages) {
        return (int) messages.stream().filter(this::wrote).count();
    }

    /** Live messages the person wrote in one channel, read as stored. */
    private int authored(final ChatChannel.Id channel) {
        return written(cascade().rawMessages(channel));
    }

    private boolean wrote(final ChatMessage message) {
        return me.equals(message.getAuthorId()) && !message.isDeleted();
    }
}
