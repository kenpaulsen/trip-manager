package org.paulsens.trip.action;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.action.PersonInventory.Item;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Accommodation;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.WaiverAcceptance;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.push.PushDevices;
import org.paulsens.trip.util.Util;

/**
 * What each count in a merge's inventory is made of, item by item, and what the person who stays already has of it
 * ({@code docs/person-delete.md}, "The items behind a count"). The inventory's scan hands each row over as it reads
 * it, under the finding's key, so an item costs no second read of the duplicate's data. A plain removal records
 * nothing.
 *
 * <p>An item names its trip or organization, so one outside the caller's reach is only counted ({@link #record}).
 * What is private stays private: a chat is a number of messages, never their text; saved data is its kind, never its
 * content; and who blocks the duplicate is never listed.
 */
final class PersonMergeItems {

    private static final String KEY = "feedback.personRemoval.item.";
    private static final String BETWEEN = " · ";

    private final PersonRemovalCommands removal;
    private final Person duplicate;
    /** The person who stays, or null for a removal: nothing is recorded then. */
    private final Person keeper;
    private final Locale locale = RequestContext.currentLocale();
    private final Map<String, List<Item>> items = new HashMap<>();
    /** How many of a finding's items the caller may not see, by finding key. */
    private final Map<String, Integer> withheld = new HashMap<>();
    /** The findings that count something of an organization out of the caller's reach. */
    private final Set<String> outOfReach = new HashSet<>();
    private final Map<String, Boolean> reach = new HashMap<>();
    /** Whether the caller reads an organization's amounts, by organization id. */
    private final Map<String, Boolean> money = new HashMap<>();
    /** Every trip the scan walked: a chat, a picture and a privilege name theirs by id. */
    private final Map<String, Trip> trips = new HashMap<>();

    PersonMergeItems(final PersonRemovalCommands removal, final Person duplicate, final Person keeper) {
        this.removal = removal;
        this.duplicate = duplicate;
        this.keeper = keeper;
    }

    private DAO dao() {
        return removal.dao();
    }

    // ------------------------------------------------------------------ the record

    /**
     * The finding with its items, the ones out of the caller's reach as one line saying how many. A choice that would
     * decide such an item refuses instead (owner decision 2026-12-22): the caller cannot see what they would be
     * choosing, and the organization is not theirs to choose for.
     */
    Finding attach(final Finding finding) {
        final List<Item> out = new ArrayList<>(items.getOrDefault(finding.getKey(), List.of()));
        final int hidden = withheld.getOrDefault(finding.getKey(), 0);
        if (hidden > 0) {
            out.add(new Item(text("withheld", hidden), null, null, null, false));
        }
        final Finding full = finding.withItems(List.copyOf(out));
        return finding.isHasChoices() && outOfReach.contains(finding.getKey())
                ? full.refusedForReach(Text.get(PersonRemovalCommands.WITHHELD_WHY)) : full;
    }

    /** One item of an organization's; only counted when the caller has no reach over that organization. */
    private void record(final String key, final String orgId, final Supplier<Item> item) {
        if (keeper != null) {
            if (!reaches(orgId)) {
                outOfReach.add(key);
            }
            record(key, reaches(orgId), item);
        }
    }

    /**
     * {@link #record(String, String, Supplier)} for what may be the site's own (a library picture, the support chat):
     * with no organization it is only counted for anyone but a site admin, and refuses nothing.
     */
    private void recordSiteOrOrg(final String key, final String orgId, final Supplier<Item> item) {
        if (Util.orDefault(orgId, "").isBlank()) {
            record(key, reaches(""), item);
        } else {
            record(key, orgId, item);
        }
    }

    /** {@link PersonRemovalCommands#callerReachesOrg}, asked once per organization of an inventory. */
    boolean reaches(final String orgId) {
        return reach.computeIfAbsent(Util.orDefault(orgId, ""), removal::callerReachesOrg);
    }

    /** {@link PersonRemovalCommands#callerReadsMoney}, asked once per organization of an inventory. */
    private boolean readsMoney(final String orgId) {
        return money.computeIfAbsent(Util.orDefault(orgId, ""), removal::callerReadsMoney);
    }

    private void record(final String key, final boolean visible, final Supplier<Item> item) {
        if (keeper == null) {
            return;
        }
        if (visible) {
            items.computeIfAbsent(key, any -> new ArrayList<>()).add(item.get());
        } else {
            withheld.merge(key, 1, Integer::sum);
        }
    }

    // ------------------------------------------------------------------ trips

    /** A trip the scan walked, whether or not the duplicate is on it. */
    void walked(final Trip trip) {
        trips.put(trip.getId(), trip);
    }

    /** The duplicate's place on a trip: registration, roster and staff seats, event sign-ups. */
    void place(final String key, final Trip trip, final Optional<Registration> registration, final boolean ended) {
        record(key, trip.getOrgId(), () -> placeItem(trip, registration, ended));
    }

    private Item placeItem(final Trip trip, final Optional<Registration> registration, final boolean ended) {
        final Optional<Registration> theirs = removal.liveRegistration(trip.getId(), keeper.getId());
        final boolean keeperOn = theirs.isPresent() || PersonRemovalCommands.seated(trip, keeper.getId());
        // One with only event notes there is not on the trip: the row is not one both have.
        final boolean both = keeperOn
                && (registration.isPresent() || PersonRemovalCommands.seated(trip, duplicate.getId()));
        // On an ended trip the keeper's own registration stays whatever is chosen; on an upcoming one the choice says.
        // And there the duplicate's is never moved, so each side of the row says its own registration's end.
        final boolean extra = ended && theirs.isPresent();
        return compared(titleOf(trip), Formats.dateSpan(trip.getStartDate(), trip.getEndDate(), locale),
                keeperOn ? standing(trip, keeper.getId(), theirs, ended ? "registrationStays" : null)
                        : text("tripNot"),
                standing(trip, duplicate.getId(), registration, extra ? "registrationExtra" : null), both);
    }

    /**
     * A person's place on a trip in one line: registration, roster and staff seats, event sign-ups. {@code mark}
     * is the text that says what becomes of the registration, where that is already decided; null for none.
     */
    private String standing(final Trip trip, final Person.Id who, final Optional<Registration> registration,
            final String mark) {
        final List<String> parts = new ArrayList<>();
        registration.map(reg -> reg.getStatus().getLabel())
                .ifPresent(status -> parts.add(mark == null ? status : text(mark, status)));
        if (PersonRemovalCommands.names(trip.getPeople(), who)) {
            parts.add(Text.get("feedback.personRemoval.onRoster"));
        }
        if (PersonRemovalCommands.names(trip.getDirectorIds(), who)) {
            parts.add(Text.get("common.spiritualDirector"));
        }
        if (PersonRemovalCommands.names(trip.getFacilitatorIds(), who)) {
            parts.add(text("coordinator"));
        }
        final int events = (int) trip.getTripEvents().stream().map(TripEvent::getParticipants)
                .filter(people -> PersonRemovalCommands.names(people, who)).count();
        if (events > 0) {
            parts.add(text("events", events));
        }
        // How many, never what they say: a note the keeper lacks is deleted unless the place moves.
        final int notes = (int) trip.getTripEvents().stream()
                .filter(event -> PersonRemovalCommands.eventNote(event, who) != null).count();
        if (notes > 0) {
            parts.add(text("eventNotes", notes));
        }
        return joined(parts);
    }

    /** The duplicate's bed in one stay, given every reservation of the trip. */
    void bed(final String key, final Trip trip, final Reservation stay, final List<Reservation> stays) {
        record(key, trip.getOrgId(), () -> bedItem(trip, stay, stays));
    }

    private Item bedItem(final Trip trip, final Reservation stay, final List<Reservation> stays) {
        final String where = joined(List.of(Util.orDefault(lodgingName(stay), ""),
                Formats.dateSpan(stay.getStart(), stay.getEnd(), locale)));
        if (stay.occupies(keeper.getId())) {
            return compared(titleOf(trip), where, text("roomIn"), text("roomIn"), true);
        }
        final boolean elsewhere = PersonRemovalCommands.keeperSleepsElsewhere(stay, stays, keeper.getId());
        return compared(titleOf(trip), where, text(elsewhere ? "roomElsewhere" : "roomNot"),
                text(elsewhere ? "roomFreed" : "roomIn"), elsewhere);
    }

    private String lodgingName(final Reservation stay) {
        return stay.getAccommodationId() == null ? null : dao().getAccommodation(stay.getAccommodationId(),
                Cached.YES).map(Accommodation::getName).orElse(null);
    }

    /** The documents the duplicate signed for a trip. The keeper's signatures are read only where there are some. */
    void waivers(final Trip trip, final List<WaiverAcceptance> signed) {
        if (keeper == null || signed.isEmpty()) {
            return;
        }
        final List<WaiverAcceptance> theirs = dao().getWaiverAcceptances(trip.getId(), keeper.getId());
        for (final WaiverAcceptance each : signed) {
            final Optional<WaiverAcceptance> same = theirs.stream()
                    .filter(other -> other.getWaiverId().equals(each.getWaiverId())).findFirst();
            record("WAIVERS", trip.getOrgId(), () -> compared(Util.orDefault(each.getTitle(), titleOf(trip)),
                    titleOf(trip),
                    same.map(this::signedOn).orElseGet(() -> Text.get("feedback.waiverCommands.notSigned")),
                    signedOn(each), same.isPresent()));
        }
    }

    private String signedOn(final WaiverAcceptance signature) {
        return text("waiverSigned", day(signature.getAcceptedAt())).strip();
    }

    /** A scheduled message sent to the duplicate. */
    void reminder(final Trip trip, final ReminderSend send) {
        record("REMINDER_SENDS", trip.getOrgId(), () -> item(
                Util.orDefault(send.getSubject(), Util.orDefault(send.getReminderName(), titleOf(trip))),
                List.of(titleOf(trip), day(send.getAt()))));
    }

    // ------------------------------------------------------------------ conversations

    /**
     * A chat the duplicate is in. The keeper is added only where they have no row (one they left stands), and to a
     * trip's chat only by the rule of {@code PersonMerge.keepersRow}; what is already certain of that rule is said
     * here ({@link #neverAdded}).
     */
    void chat(final ChatChannel.Id channel) {
        recordSiteOrOrg("CHAT_MEMBERSHIPS", orgOf(channel), () -> chatItem(channel));
    }

    private Item chatItem(final ChatChannel.Id channel) {
        final ChatMembership theirs = dao().getChatMembership(channel, keeper.getId(), Cached.NO).orElse(null);
        final boolean joined = theirs != null && theirs.isJoined();
        // A guest's chat is counted by its guest row, which outlives leaving it: the merge adds nobody there.
        final ChatMembership dups = dao().getChatMembership(channel, duplicate.getId(), Cached.NO)
                .filter(ChatMembership::isJoined).orElse(null);
        final boolean gone = dups == null;
        final String which = joined ? "chatIn" : theirs != null ? "chatLeft"
                : gone || neverAdded(channel, dups) ? "chatNotAdded" : "chatNot";
        return compared(nameOf(channel), null, text(which), text(gone ? "chatGone" : "chatIn"), joined);
    }

    /**
     * Whether no choice on the sheet can add the keeper to this chat: a trip's chat, the duplicate's row not a
     * guest's, the keeper without standing on the trip now ({@link ChatStanding#own}), and the duplicate with none
     * the merge could pass on. A place and a family can pass, by the trip's and the family's own choices, and the
     * chats' choice says so in its note. A privilege passes only in a site admin's merge: for anyone else the
     * Privileges line is fixed, they stay behind, and a chat only {@code tripView} would have opened is already
     * known not to be added.
     */
    private boolean neverAdded(final ChatChannel.Id channel, final ChatMembership dups) {
        final Trip trip = trips.get(channel.tripIdOrNull());
        if (trip == null || trip.getPeople() == null || dups.isGuest()
                || ChatStanding.own(trip.getId(), trip.getPeople(), keeper.getId(), keeper)) {
            return false;
        }
        return removal.callerIsSiteAdmin()
                ? !ChatStanding.own(trip.getId(), trip.getPeople(), duplicate.getId(), duplicate)
                : !ChatStanding.throughPeople(trip.getPeople(), duplicate.getId(), duplicate);
    }

    /** How many messages and photo comments the duplicate wrote in one chat. */
    void wrote(final ChatChannel.Id channel, final int count) {
        if (count > 0) {
            recordSiteOrOrg("CHAT", orgOf(channel),
                    () -> item(nameOf(channel), List.of(text("wrote", count))));
        }
    }

    /** The duplicate's chat-album photos, one item for each trip's album. */
    void albumPhotos(final List<MediaItem> photos) {
        final Map<String, Integer> byTrip = new HashMap<>();
        for (final MediaItem photo : photos) {
            byTrip.merge(ChatPhotos.tripOfSlot(photo.getSlot()), 1, Integer::sum);
        }
        for (final Map.Entry<String, Integer> album : byTrip.entrySet()) {
            final ChatChannel.Id channel = ChatChannel.Id.forTrip(album.getKey());
            recordSiteOrOrg("CHAT", orgOf(channel), () -> item(nameOf(channel),
                    List.of(text("albumPhotos", album.getValue()))));
        }
    }

    private String nameOf(final ChatChannel.Id channel) {
        if (channel.isSupport()) {
            return Text.get("common.support");
        }
        final Trip trip = trips.get(channel.tripIdOrNull());
        return trip == null ? Text.get("common.unknownTrip") : titleOf(trip);
    }

    private String orgOf(final ChatChannel.Id channel) {
        final Trip trip = trips.get(channel.tripIdOrNull());
        return trip == null ? null : trip.getOrgId();
    }

    // ------------------------------------------------------------------ money

    void transactions(final List<Transaction> rows) {
        for (final Transaction tx : rows) {
            record("TRANSACTIONS", tx.getOrgId(), () -> transactionItem(tx));
        }
    }

    private Item transactionItem(final Transaction tx) {
        final long cents = AccountDeletionCommands.shareCents(tx);
        final String kind = switch (tx.getTxType()) {
            case Bill -> cents > 0 ? "credit" : "charge";
            case Donation -> "donation";
            case null, default -> cents < 0 ? "refund" : "payment";
        };
        // The kind is the row's own word; its amount is an Org Finance Viewer's to read.
        final String what = readsMoney(tx.getOrgId()) ? text(kind, PersonRemovalCommands.money(Math.abs(cents)))
                : text(kind + "Hidden", PersonRemovalCommands.amountHidden());
        final String category = Util.trimToNull(tx.getCategory());
        final List<String> parts = new ArrayList<>();
        parts.add(category == null ? "" : what);
        parts.add(Formats.date(tx.getTxDate(), locale));
        parts.add(removal.orgName(tx.getOrgId()));
        return item(category == null ? what : category, parts);
    }

    void storeOrders(final List<StoreOrder> orders) {
        for (final StoreOrder order : orders) {
            record("STORE_ORDERS", order.getOrgId(), () -> item(
                    Text.get("feedback.paymentCommands.storeOrderLabel",
                            Util.orDefault(order.getOrderNumber(), order.getOrderId())),
                    List.of(readsMoney(order.getOrgId()) ? PersonRemovalCommands.money(order.getTotalCents())
                                    : PersonRemovalCommands.amountHidden(),
                            Formats.date(order.getCreatedAt(), locale), removal.orgName(order.getOrgId()))));
        }
    }

    // ------------------------------------------------------------------ family, organizations, privileges

    /** The other members of the duplicate's family; one the caller cannot reach is only counted. */
    void family(final Family family) {
        if (keeper == null) {
            return;
        }
        for (final Person.Id id : family.getMemberIds()) {
            final Person member = id.equals(duplicate.getId()) ? null : removal.load(id);
            if (member != null) {
                final boolean same = id.equals(keeper.getId());
                record("FAMILY", same || removal.canKeep(id), () -> item(PersonRemovalCommands.displayName(member),
                        List.of(family.isManager(id) ? text("familyManager") : "",
                                same ? text("familySame") : "")));
            }
        }
    }

    /** An organization the keeper joins. */
    void organization(final Organization org) {
        record("ORG_MEMBERSHIPS", org.getId().getValue(), () -> item(org.getName(), List.of()));
    }

    void privileges(final List<Privilege> rows) {
        for (final Privilege row : rows) {
            final Trip trip = trips.get(row.getScopeId());
            record("PRIVILEGES", trip == null ? row.getScopeId() : trip.getOrgId(), () -> privilegeItem(row, trip));
        }
    }

    private Item privilegeItem(final Privilege row, final Trip trip) {
        final boolean both = row.getPeople().contains(keeper.getId());
        final String name = row.isGlobal() ? PrivilegeSummaries.siteName(row.getName())
                : trip == null ? OrgPrivNames.orgPrivName(row.getName()) : OrgPrivNames.roleLabel(row.getName());
        final String scope = row.isGlobal() ? text("siteWide")
                : trip == null ? removal.orgName(row.getScopeId()) : titleOf(trip);
        return compared(name, scope, text(both ? "privilegeHas" : "privilegeNot"), text("privilegeHas"), both);
    }

    // ------------------------------------------------------------------ created, account, saved data

    /** Library pictures the duplicate uploaded. */
    void pictures(final List<MediaItem> pictures) {
        for (final MediaItem picture : pictures) {
            recordSiteOrOrg("CREATED", picture.getOrgId(), () -> item(
                    Util.orDefault(Util.trimToNull(picture.getTitle()), text("pictureUntitled")),
                    List.of(text("pictureAdded", Formats.date(picture.getUploaded(), locale)))));
        }
    }

    /** A lodging reservation the duplicate made, for whoever sleeps in it. */
    void reservation(final Trip trip, final Reservation stay) {
        record("CREATED", trip.getOrgId(), () -> item(titleOf(trip), List.of(
                text("reservation", Formats.dateSpan(stay.getStart(), stay.getEnd(), locale)),
                Util.orDefault(lodgingName(stay), ""))));
    }

    void passkeys(final List<PasskeyCredential> passkeys) {
        for (final PasskeyCredential passkey : passkeys) {
            record("DEVICES", true, () -> item(
                    Util.orDefault(Util.trimToNull(passkey.getLabel()), text("passkeyUnnamed")),
                    List.of(text("passkeyAdded", day(Instant.ofEpochSecond(passkey.getCreated()))))));
        }
    }

    /** Saved data by kind, never its content: how much there is, and how much of it the keeper has too. */
    void personData(final Map<DataId, PersonDataValue> rows) {
        if (keeper == null || rows.isEmpty()) {
            return;
        }
        final Map<DataId, PersonDataValue> theirs = dao().getPersonDataValues(keeper.getId(), Cached.NO);
        final List<PersonDataValue> todos = new ArrayList<>();
        final List<PersonDataValue> others = new ArrayList<>();
        for (final PersonDataValue row : rows.values()) {
            if (BlockListCommands.BLOCK_LIST_ID.equals(row.getDataId())) {
                record("PERSON_DATA", true, () -> compared(text("blockList"), null, text("blockListKept"),
                        Text.get("common.saved"), false));
            } else if (PushDevices.PUSH_DEVICES_ID.equals(row.getDataId())) {
                record("PERSON_DATA", true, () -> compared(text("phones"), null, text("phonesStay"),
                        text("phonesGone"), false));
            } else {
                (TodoStatus.TODO_PERSON_DATA_VALUE_TYPE.equals(row.getType()) ? todos : others).add(row);
            }
        }
        savedData("todos", todos, theirs);
        savedData("savedOther", others, theirs);
    }

    private void savedData(final String label, final Collection<PersonDataValue> rows,
            final Map<DataId, PersonDataValue> theirs) {
        if (rows.isEmpty()) {
            return;
        }
        final int both = (int) rows.stream().filter(row -> theirs.containsKey(row.getDataId())).count();
        record("PERSON_DATA", true, () -> compared(text(label), null,
                both == 0 ? text("savedNone") : text("savedToo", both), text("savedCount", rows.size()), both > 0));
    }

    // ------------------------------------------------------------------ words

    /** An item with nothing to compare: its note is the parts that say something, in one line. */
    private static Item item(final String label, final List<String> parts) {
        return compared(label, joined(parts), null, null, false);
    }

    /** An item the page sets out in two columns, what the keeper has beside what the duplicate has. */
    private static Item compared(final String label, final String note, final String keeperHas,
            final String duplicateHas, final boolean both) {
        return new Item(label, Util.trimToNull(note), keeperHas, duplicateHas, both);
    }

    private static String joined(final List<String> parts) {
        return String.join(BETWEEN, parts.stream().filter(part -> !part.isBlank()).toList());
    }

    private static String titleOf(final Trip trip) {
        return Util.orDefault(trip.getTitle(), trip.getId());
    }

    private String day(final Instant when) {
        final TemporalAccessor date = when == null ? null : LocalDateTime.ofInstant(when, ZoneOffset.UTC);
        return Formats.date(date, locale);
    }

    private static String text(final String key, final Object... args) {
        return Text.get(KEY + key, args);
    }
}
