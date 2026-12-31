package org.paulsens.trip.migrate;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.ChatCommands;
import org.paulsens.trip.action.OrgCommands;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.PersonInventory;
import org.paulsens.trip.action.PersonRemovalCommands;
import org.paulsens.trip.action.PhotoChatCommands;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.action.ProfilePhotoCommands;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.migrate.PersonOrphanReport.Store;
import org.paulsens.trip.migrate.PersonOrphanReport.Tally;
import org.paulsens.trip.migrate.PersonOrphanReport.TripRows;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PasskeyCredential;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.push.PushDevices;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.ParallelReads;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * Finishes, in one run, the removal of every person the old trash icon soft-deleted (person removal, "Existing
 * orphans"): the owner looked through what those records still held and decided none of it is kept (2026-12-30).
 * Each record goes through the SAME removal a site admin runs from its page ("Finish the removal",
 * {@link PersonRemovalCommands#remove}), one audited {@code PERSON_DELETE} each under the operator's own name, so
 * what a removal takes, keeps and refuses stays one rule. It CANNOT BE UNDONE: the rows are deleted and the person
 * row blanked, and a finished record opens for nobody again. So what each record holds is first saved to a file.
 *
 * <p>This process is not the running app, and three things follow from that:
 * <ul>
 * <li>Its writes never reach the app's shared cache. Until that cache is cleared the app still shows the deleted
 * rows, and worse, a save of a trip writes every event of that trip back from the cached copies, a deleted
 * private note or sign-up included. The launcher therefore runs one record at a time in a quiet window, clears the
 * app's caches after each, and then asks {@link #verify} whether anything came back. A cache clear does not reach
 * a trip that is open in an editor ({@code TripEditDrafts} keeps it in the app's memory for two hours after its
 * last use), so one more verify is owed after every editor is closed, and {@link #repair} removes what did come
 * back.</li>
 * <li>A profile picture lives in the media bucket and in the app's own index of it, so a record with one is left for
 * its page. The launcher lists the bucket's picture keys and hands them in; without that list nothing runs.</li>
 * <li>The removal's page reads that answer "nothing" when the store fails (a payment in flight, a chat seat) are not
 * trusted here: what a record holds is counted by {@link PersonOrphanReport}'s loud whole-list reads before the
 * removal, and again after it, and a record with a chat seat or any payment record is left for its page. So is a
 * record that a family or an organization names in a way the cascade would not reach (it follows the person's own
 * family id and organization list): finished, it would hold that row for good.</li>
 * </ul>
 * <p>Every command runs with the platform's own authority ({@link #ACTOR}, the system actor), because its scans
 * list the trips of every organization and such a list is empty on a person's request ({@code OrgSet.background}).
 * Only the removal itself is run as the operator, so that its audit rows name them. A run that sees no trip or no
 * organization stops before it does anything: blind, it would call every record clean.
 *
 * <p>From an operator's machine every read is a round trip of tens to hundreds of milliseconds, and a walk of
 * every trip asks a handful of questions a trip. So the scans read the trips side by side ({@link ParallelReads}),
 * and a plan looks at a few records at once, each through the removal's own walk of every trip (the page's code,
 * written for a server beside the tables): that walk is most of a plan's time. An apply stays one record after
 * another, reads every trip once for the run and takes each removal only to the trips that hold something of
 * that record ({@link #apply}).
 *
 * <p>A record one of the removal's own checks refuses (a live registration on a trip to come, a balance owed, a family
 * or an organization that would be left with nobody) is left too.
 */
@Slf4j
public final class PersonFinishMigration {

    /**
     * Who every command runs as, the system actor: without it the scans see no trip. Only the removal inside an
     * apply is run as the operator.
     */
    static final AuditActor ACTOR = new AuditActor("old-record finish migration", AuditActor.SYSTEM_ID);
    /** Where the media bucket keeps profile pictures: {@code profilePics/<person id>/<slot>-<version>.jpg}. */
    static final String PICTURE_PREFIX = "profilePics/";
    static final String PAYMENTS_TABLE = "payments";
    /** Every planned record is finished or was finished before. */
    static final int DONE = 0;
    /** Nothing failed, and some records were left on purpose. */
    static final int LEFT_SOME = 2;
    /** Stopped on a record that did not finish cleanly, or on what the look after the removals found. */
    static final int STOPPED = 3;
    /** Stopped at the limit with planned records still to look at: run again. */
    static final int MORE = 4;

    /**
     * Said with every failure: a removal that stopped part way has changed what the record holds, so the record no
     * longer reads as its plan line and the same plan leaves it.
     */
    static final String HALF_DONE = "It will no longer match this plan: once the cause is fixed, make a new plan"
            + " (it lists what is left) or finish the record on its page.";
    /** What a saved copy leaves out on purpose; written into every copy. */
    static final String NOT_SAVED = "Not saved: the login (a password hash), the keys of passkeys (their ids are"
            + " listed), the push-device row (tokens), sign-in tokens, and the mail-problem row (the count says"
            + " whether there was one; its address is the person's).";
    /** Said by a run that is handed no trips: every guard here walks them, so it stops instead. */
    static final String BLIND = "This run sees no organization or no trip, so it cannot tell what a record holds: it"
            + " must run with the platform's own authority. Nothing was changed by this step.";
    /** Said when a verify finds something under a finished record, which no page opens any more. */
    static final String BACK_HELP = "A finished record cannot be opened again. Close every trip editor, clear the"
            + " app's caches, then run repair: it removes event notes and sign-ups that were written back. Anything"
            + " else that came back is the owner's to decide on, by hand.";
    /**
     * Said when an apply's own look after its removals finds something under a record it removed: that record is
     * in no new plan and opens on no page, so {@link #HALF_DONE}'s advice cannot work for it.
     */
    static final String REMOVED_HELP = "The record is removed: it is in no new plan and cannot be opened again."
            + " Clear the app's caches and run verify; repair removes event notes and sign-ups, and anything else"
            + " that is left is the owner's to decide on, by hand.";
    /** What {@link #repair} removes: the two things a save of a trip from a stale copy writes back. */
    private static final List<Store> WRITTEN_BACK = List.of(Store.EVENT_NOTES, Store.EVENT_PARTICIPANTS);

    private static final String PICTURE_SUFFIX = ".jpg";
    private static final String NOTE_MARK = "#";
    private static final String SEPARATOR = " | ";
    private static final String SITE_ADMIN_ROLE = "admin";
    /**
     * How many records a plan looks at together. Each one walks every trip and reads a trip's events side by side,
     * which nothing here bounds, so this stays small: the store client's connection pool is shared by all of
     * them, and a read that waits too long for a connection fails the plan loudly.
     */
    private static final int RECORDS_AT_ONCE = 6;
    /** Reads a number as it is written, so that an event's other fields go back exactly as they were stored. */
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    /** A chat seat is given up through the chat's own code, which this process does not run as the app does. */
    private static final List<Store> APP_ONLY = List.of(Store.TRIP_CHATS, Store.SUPPORT_CHAT, Store.CHAT_GUEST);

    /** What a run does with one old record. */
    enum State {
        /** Nothing refuses: the removal is finished by {@code apply}. */
        READY("ready"),
        /** Has a profile picture, which only the running app can remove. */
        PICTURES("has a profile picture: finish it on its page"),
        /** Holds what this process must not judge or change, or what the cascade would not reach. */
        NEEDS_APP("has a chat seat, a payment record, or a family or organization row the removal would not reach:"
                + " open its page"),
        /** One of the removal's own checks refuses: fix what it names on the record's page first. */
        BLOCKED("a check refuses: open its page");

        private final String label;

        State(final String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    /**
     * One old record: its id, the day the trash icon marked it, what a run does with it, and what still names it,
     * store by store, as the orphan report counts it (so without what {@code PersonOrphanReport.NOT_CHECKED}
     * lists, which the plan's header repeats). Never a name, an address or any other value.
     * The whole line is also the record's fingerprint: an apply leaves a record whose line no longer reads as the
     * plan the owner saw.
     */
    record Row(String personId, String deleted, State state, List<String> holds) {
        Row {
            holds = List.copyOf(holds);
        }

        String line() {
            return personId + SEPARATOR + "deleted " + deleted + SEPARATOR + state.label() + SEPARATOR
                    + String.join(", ", holds);
        }
    }

    /** The media bucket's picture list: who has one, how many keys were read, and the launcher's own notes on it. */
    record Pictures(Set<String> owners, int keys, List<String> notes) {
        Pictures {
            owners = Set.copyOf(owners);
            notes = List.copyOf(notes);
        }
    }

    /** What this tool reads beside the removal's own reads; every one fails loudly. */
    interface Reads extends PersonOrphanReport.Source {
        /** Everyone a payment record names as its payer, whatever its state. */
        Set<String> payers();

        /** Every trip event's stored JSON by event id, as text ({@code RawRows}). */
        Map<String, String> eventContents();

        /** Writes an event's JSON only while the row still holds {@code expected}; false when it does not. */
        boolean replaceEvent(String eventId, String expected, String replacement);
    }

    /** The live tables. */
    static final class DaoReads implements Reads {
        private final DAO dao;
        private final PersonOrphanReport.DaoSource rows;

        DaoReads(final DAO dao) {
            this.dao = dao;
            this.rows = new PersonOrphanReport.DaoSource(dao);
        }

        @Override
        public List<Person> people() {
            return rows.people();
        }

        @Override
        public List<Family> families() {
            return rows.families();
        }

        /**
         * A whole-table read: the page's query by payer answers "none" when the store or its index fails, and a
         * record wrongly read as having no payment in flight would be closed for good.
         */
        @Override
        public Set<String> payers() {
            return payerIds(dao.scanTable(PAYMENTS_TABLE));
        }

        @Override
        public Map<String, String> eventContents() {
            return dao.rawTripEventContents();
        }

        @Override
        public boolean replaceEvent(final String eventId, final String expected, final String replacement) {
            return dao.replaceTripEventContent(eventId, expected, replacement);
        }

        static Set<String> payerIds(final List<Map<String, AttributeValue>> items) {
            final Set<String> payers = new LinkedHashSet<>();
            for (final Map<String, AttributeValue> item : items) {
                final AttributeValue payer = item.get("payerId");
                if (payer != null && payer.s() != null) {
                    payers.add(payer.s());
                }
            }
            return payers;
        }
    }

    /** People and families as one moment read them, for a scan of one record among everyone live. */
    private record Fixed(List<Person> people, List<Family> families) implements PersonOrphanReport.Source {
    }

    private enum Step { REMOVED, LEFT, PASSED, FAILED }

    private final Reads reads;
    private final DAO dao;
    private final PersonRemovalCommands removal;
    private final AuditActor actor;
    private List<Person> live;
    /** Events a repair has written so far: once it is above zero, a failure is a stop and never "nothing ran". */
    private int eventsSaved;

    PersonFinishMigration(final Reads reads, final DAO dao, final PersonRemovalCommands removal,
            final AuditActor actor) {
        this.reads = reads;
        this.dao = dao;
        this.removal = removal;
        this.actor = actor;
    }

    /** A run that only reads (plan, verify): the removal as a site admin sees it, under the migration's name. */
    static PersonFinishMigration reading(final Reads reads, final DAO dao) {
        return new PersonFinishMigration(reads, dao, removalAs(Person.Id.from(ACTOR.id()), ACTOR), ACTOR);
    }

    /** A run that removes: every audit row names the operator, who must be a site admin of the target. */
    static PersonFinishMigration operatedBy(final String email, final Reads reads, final DAO dao) {
        final AuditActor operator = operator(email, dao);
        return new PersonFinishMigration(reads, dao, removalAs(Person.Id.from(operator.id()), operator), operator);
    }

    static AuditActor operator(final String email, final DAO dao) {
        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException("--actor EMAIL is required (the operator, a site admin).");
        }
        final Person person = dao.getPersonByEmail(email.strip(), Cached.NO);
        final Creds login = person == null ? null : dao.getCredsForCodeLogin(person.getEmail(), Cached.NO);
        if (login == null || !person.getId().equals(login.getUserId())
                || !SITE_ADMIN_ROLE.equalsIgnoreCase(login.getPriv())) {
            throw new IllegalArgumentException("--actor must be the address of a site admin of the target.");
        }
        return new AuditActor(person.getEmail(), person.getId().getValue());
    }

    /** An old record opens for a site admin only ({@code PersonRemovalCommands.oldRecord}). */
    private static PersonRemovalCommands removalAs(final Person.Id who, final AuditActor actor) {
        final ProfilePhotoCommands noPictures = noPictures();
        final OrgCommands orgs = new OrgCommands(() -> new Caller(who, true, actor, new PrivilegeCommands()));
        return new PersonRemovalCommands(() -> orgs, ChatCommands::getChatCommands,
                PhotoChatCommands::getPhotoChatCommands, () -> noPictures, TokenService::getInstance);
    }

    /**
     * No picture is ever removed here: a record that has one is refused before its removal starts.
     *
     * <p>An anonymous class on purpose, and never a named one. The app's {@code beans.xml} discovers every class,
     * so a top-level or static nested subclass of {@code ProfilePhotoCommands} would be a second bean of that
     * type, and the site would not start (WELD-001409, ambiguous dependencies). An anonymous class is no bean.
     */
    private static ProfilePhotoCommands noPictures() {
        return new ProfilePhotoCommands() {
            @Override
            public PhotoResult deleteSlotFor(final Caller who, final Person subject, final int slot) {
                return new PhotoResult(PhotoResult.EMPTY_SLOT, "", slot);
            }
        };
    }

    AuditActor actor() {
        return actor;
    }

    // ------------------------------------------------------------------ the picture list and the plan file

    /**
     * The media bucket's keys under {@link #PICTURE_PREFIX}, one a line; a line that starts with {@code #} is the
     * launcher's note on the list (the bucket, the time), repeated in the plan. A line that is neither refuses the
     * whole list, and so does a list with no key: a wrong bucket or prefix must never read as "nobody has a
     * picture".
     */
    static Pictures pictures(final List<String> lines) {
        final Set<String> owners = new LinkedHashSet<>();
        final List<String> notes = new ArrayList<>();
        int keys = 0;
        for (final String raw : lines) {
            final String line = raw.strip();
            if (line.startsWith(NOTE_MARK)) {
                notes.add(line.substring(NOTE_MARK.length()).strip());
            } else if (!line.isEmpty()) {
                owners.add(pictureOwner(line));
                keys++;
            }
        }
        if (keys == 0) {
            throw new IllegalArgumentException("The picture list holds no key: a listing that found none is not"
                    + " trusted (the wrong bucket, or the wrong prefix).");
        }
        return new Pictures(owners, keys, notes);
    }

    private static String pictureOwner(final String key) {
        final String rest = key.startsWith(PICTURE_PREFIX) ? key.substring(PICTURE_PREFIX.length()) : "";
        final int slash = rest.indexOf('/');
        // The form before slots was profilePics/<person id>.jpg.
        final String owner = slash >= 0 ? rest.substring(0, slash)
                : rest.endsWith(PICTURE_SUFFIX) ? rest.substring(0, rest.length() - PICTURE_SUFFIX.length()) : "";
        if (owner.isEmpty()) {
            throw new IllegalArgumentException("Not a profile picture key: " + key);
        }
        return owner;
    }

    /**
     * The records a saved plan lists as ready, each with its whole line, in the plan's order: an apply finishes
     * those and no other, and only while each still reads as that line. So what runs is what the owner read. Any
     * other line of the file (the header, the counts, a record that is left) names nobody.
     */
    static Map<String, String> readyLines(final List<String> planLines) {
        final Map<String, String> ready = new LinkedHashMap<>();
        for (final String line : planLines) {
            final String[] parts = line.split(Pattern.quote(SEPARATOR));
            if (parts.length >= 4 && parts[2].equals(State.READY.label())) {
                ready.put(parts[0].strip(), line);
            }
        }
        return ready;
    }

    // ------------------------------------------------------------------ plan

    /**
     * Every old record whose removal is not finished, oldest first, each with what a run would do. READ ONLY. A
     * record the cascade has been through is not listed: it is no old record any more.
     */
    List<Row> plan(final Pictures pictures) {
        requireSight();
        final Set<String> payers = reads.payers();
        // Read before the records are looked at side by side, so that they share one list.
        live();
        // One scan for everyone: the trips and organizations are walked once, as for the orphan report.
        final List<Tally> tallies = sighted(new PersonOrphanReport(dao, reads).scan()).tallies();
        // The removal's own checks walk every trip for each record, one question after another. A plan only reads,
        // so a few records are asked side by side; an apply never is.
        final List<Row> rows = new ArrayList<>(
                ParallelReads.map(tallies, RECORDS_AT_ONCE, tally -> planRow(tally, pictures, payers)));
        rows.removeIf(Objects::isNull);
        return rows;
    }

    /** The plan's line for one soft-deleted person, or null when they are no old record. */
    private Row planRow(final Tally tally, final Pictures pictures, final Set<String> payers) {
        final Person record = removal.oldRecord(tally.id());
        return record == null ? null : row(record, tally, pictures, payers);
    }

    private Row row(final Person record, final Tally tally, final Pictures pictures, final Set<String> payers) {
        return row(record, tally, pictures, payers, removal.inventory(record.getId()));
    }

    /** The same over an inventory already taken: an apply takes it narrowed to the record's own trips. */
    private Row row(final Person record, final Tally tally, final Pictures pictures, final Set<String> payers,
            final PersonInventory inventory) {
        final String id = record.getId().getValue();
        final String deleted = record.getDeleted().toLocalDate().toString();
        final List<String> holds = holds(tally);
        if (inventory == null || inventory.isBlocked()) {
            holds.add("refused by " + (inventory == null ? "an unreadable record" : refusing(inventory)));
            return new Row(id, deleted, State.BLOCKED, holds);
        }
        if (record.getProfilePhotoSlot() != null || pictures.owners().contains(id)) {
            return new Row(id, deleted, State.PICTURES, holds);
        }
        final boolean appOnly = payers.contains(id) || APP_ONLY.stream().anyMatch(store -> tally.count(store) > 0)
                || familyOutOfReach(record, tally) || organizationOutOfReach(record, tally);
        return new Row(id, deleted, appOnly ? State.NEEDS_APP : State.READY, holds);
    }

    /**
     * The cascade finds the family through the person's own family id, and other people's managed lists through
     * that family's members. Any other family row that names the person, and any live person who manages them
     * without being a member of that family, would keep naming them.
     */
    private boolean familyOutOfReach(final Person record, final Tally tally) {
        if (tally.count(Store.FAMILY) + tally.count(Store.MANAGED_BY) == 0) {
            return false;
        }
        final Person.Id me = record.getId();
        Family own = null;
        for (final Family family : reads.families()) {
            if (family.getId().equals(record.getFamilyId())) {
                own = family;
            } else if (names(family.getMemberIds(), me) || names(family.getManagerIds(), me)) {
                return true;
            }
        }
        if (own == null) {
            return true;
        }
        final Set<Person.Id> members = new HashSet<>(own.getMemberIds());
        return live().stream()
                .anyMatch(person -> names(person.getManagedUsers(), me) && !members.contains(person.getId()));
    }

    /** The cascade leaves the organizations the person's own list names, and no other. */
    private boolean organizationOutOfReach(final Person record, final Tally tally) {
        if (tally.count(Store.ORG_MEMBERS) + tally.count(Store.ORG_ADMINS) == 0) {
            return false;
        }
        final Person.Id me = record.getId();
        for (final Organization org : dao.getOrganizations(Cached.NO)) {
            final boolean named = names(org.getAdminIds(), me) || dao.getOrgMembers(org.getId(), Cached.NO).stream()
                    .anyMatch(row -> me.equals(row.getPersonId()));
            if (named && !record.getOrgIds().contains(org.getId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Everything that still names the person, as the orphan report counts it: a registration of any state and a
     * private event note among it, which the removal's own inventory does not list for a plain removal and the
     * cascade deletes all the same. The money a removal keeps is shown with its sum, so a credit is seen.
     */
    private static List<String> holds(final Tally tally) {
        final List<String> holds = new ArrayList<>();
        for (final Store store : Store.values()) {
            final int count = tally.count(store);
            if (count > 0) {
                holds.add(store.name() + "=" + count + detail(store, tally));
            }
        }
        if (holds.isEmpty()) {
            holds.add("nothing");
        }
        return holds;
    }

    private static String detail(final Store store, final Tally tally) {
        if (store == Store.ROW) {
            return " (" + String.join(" ", tally.rowFields()) + ")";
        }
        if (store == Store.TRANSACTIONS) {
            return " (kept; sum " + PersonOrphanReport.money(tally.transactionCents()) + ")";
        }
        return store.kept() ? " (kept)" : "";
    }

    private static String refusing(final PersonInventory inventory) {
        final List<String> keys = new ArrayList<>();
        for (final PersonInventory.Finding finding : inventory.getFindings()) {
            if (finding.isBlocking()) {
                keys.add(finding.getKey());
            }
        }
        return String.join(" ", keys);
    }

    /** The plan as the owner reads it and as {@link #readyLines} reads it back. */
    List<String> planned(final Pictures pictures, final Instant now) {
        final List<Row> rows = plan(pictures);
        final List<String> lines = new ArrayList<>();
        lines.add("Old-record finish plan, made " + now + ". An apply CANNOT BE UNDONE.");
        lines.add("Picture list: " + pictures.keys() + " key(s), " + pictures.owners().size() + " person(s)."
                + (pictures.notes().isEmpty() ? "" : " " + String.join("; ", pictures.notes())));
        lines.add("Each line lists what the orphan report counts. " + PersonOrphanReport.NOT_CHECKED);
        lines.add("Old records whose removal is not finished: " + rows.size());
        for (final State state : State.values()) {
            lines.add("  " + state.label() + ": " + rows.stream().filter(row -> row.state() == state).count());
        }
        rows.forEach(row -> lines.add(row.line()));
        lines.add("Nothing was changed.");
        return lines;
    }

    // ------------------------------------------------------------------ apply

    /**
     * Finishes the records {@code planned} names (a saved plan's ready lines), in the plan's order, and no other.
     * Every trip is read ONCE, at the start, with all it holds; each record's trips are then found in that, and
     * the removal visits those trips and no other ({@code PersonRemovalCommands.onTrips}). From an operator's
     * machine a walk of every trip, one question after another, takes minutes a record, and the removal makes
     * several. The owner's word stands behind the one read: nothing puts an old deleted record on another trip
     * while the run goes. Right before its removal a record's own trips ARE read again: it is counted over them,
     * its line must read exactly as the plan the owner saw, or it is left, and what it holds is saved under
     * {@code saved}.
     *
     * <p>Two checks stand under that, and neither sees everything. Before each removal the scan's own reading of
     * every trip, made by other code, must name no trip the removal's search missed, or nothing of the record is
     * removed; the scan reads the stores it counts ({@code PersonOrphanReport.Store}), so a trip that holds only
     * a reminder row, a waiting message, a signed document or a reservation the person made for others is the
     * search's word alone. And at the end ({@link #confirmed}) every record whose removal was started is looked
     * at again over EVERY trip, read anew: the scan counts what its stores still hold, and the removal's own
     * reading says whether a reminder row or a waiting message is left. Only then is a record FINISHED. Every line
     * goes to {@code out} as it happens, so an interrupted run still says what it removed.
     *
     * <p>The first record that does not go cleanly stops the run, an error while reading included: a cause that
     * is not the record's own (credentials that ran out) would only repeat on every one after it. A run again
     * with the same plan passes over what is finished and goes on with the rest; the record that failed, though,
     * may be half done and then no longer reads as its plan line ({@link #HALF_DONE}).
     *
     * @return {@link #DONE}, {@link #LEFT_SOME}, {@link #STOPPED}, or {@link #MORE} when {@code limit} records
     *         were finished and planned ones are still to look at.
     */
    int apply(final Pictures pictures, final Map<String, String> planned, final int limit, final Path saved,
            final Consumer<String> out) {
        requireSight();
        // Before the first record, where a failure still means "nothing ran": a read that fails here throws.
        final PersonRemovalCommands.TripsRead sweep = removal.readEveryTrip();
        if (sweep.ids().isEmpty()) {
            throw new IllegalStateException(BLIND);
        }
        // The same trips by the scan's own reads: a second opinion, from other code, on which trips name a
        // record. Asked before each removal, while a miss can still be fixed: a finished record opens for nobody.
        final Run run = new Run(sweep, new PersonOrphanReport(dao, reads).tripRows(sweep.ids()),
                new LinkedHashMap<>(), new LinkedHashSet<>());
        final Set<String> payers = reads.payers();
        int left = 0;
        boolean failed = false;
        boolean more = false;
        for (final Map.Entry<String, String> entry : planned.entrySet()) {
            more = run.saidDone().size() >= limit;
            if (more) {
                break;
            }
            final Step step = guarded(entry.getKey(), entry.getValue(), pictures, payers, run, saved, out);
            failed = step == Step.FAILED;
            if (failed) {
                break;
            }
            left += step == Step.LEFT ? 1 : 0;
        }
        final int finished = confirmed(run, out);
        if (failed || finished < run.saidDone().size()) {
            out.accept(summary(finished, left) + " STOPPED on the failure above.");
            return STOPPED;
        }
        if (more) {
            out.accept(summary(finished, left) + " Stopped at the limit: planned records are still to look at.");
            return MORE;
        }
        out.accept(summary(finished, left));
        return left == 0 ? DONE : LEFT_SOME;
    }

    /**
     * One apply as it goes. Every trip as read once at its start: by the removal for its search ({@code sweep}),
     * and by the scan as a second opinion ({@code scanned}). Then every record whose removal was STARTED, with
     * the row as stored before it and its plan line, and of those the ones whose removal said done.
     */
    private record Run(PersonRemovalCommands.TripsRead sweep, List<TripRows> scanned, Map<String, Started> started,
            Set<String> saidDone) {
    }

    /** A record as it stood right before its removal started. */
    private record Started(Person before, String line) {
    }

    /** One record; whatever is thrown while it is handled is a failure of that record, said and logged. */
    private Step guarded(final String id, final String plannedLine, final Pictures pictures,
            final Set<String> payers, final Run run, final Path saved, final Consumer<String> out) {
        try {
            return one(id, plannedLine, pictures, payers, run, saved, out);
        } catch (final IOException | RuntimeException ex) {
            log.error("The old-record finish stopped on {}", id, ex);
            out.accept("FAILED   " + id + SEPARATOR + "stopped on an error (" + ex.getClass().getSimpleName()
                    + "); the record may be half done. " + HALF_DONE);
            return Step.FAILED;
        }
    }

    private Step one(final String id, final String plannedLine, final Pictures pictures, final Set<String> payers,
            final Run run, final Path saved, final Consumer<String> out) throws IOException {
        final Person.Id personId = Person.Id.from(id);
        // Asked of the stored row, right before the irreversible step: a live person never comes back from here.
        final Person record = removal.oldRecord(personId);
        if (record == null) {
            out.accept("PASSED   " + id + SEPARATOR + "not waiting: finished already, or not an old record");
            return Step.PASSED;
        }
        // The removal's own checks, the count, the fingerprint, the saved copy and the removal itself all go to
        // the trips found to hold something of this person, and each of those is read again there.
        final List<String> named = removal.tripsNaming(record, run.sweep());
        final long missed = run.scanned().stream().filter(rows -> PersonOrphanReport.names(rows, personId))
                .filter(rows -> !named.contains(rows.trip().getId())).count();
        if (missed > 0) {
            out.accept("FAILED   " + id + SEPARATOR + "the removal's search found " + named.size() + " trip(s) and"
                    + " misses " + missed + " that the scan reads as naming this record. Nothing of it was removed.");
            return Step.FAILED;
        }
        return removal.onTrips(record, named, () -> onNamedTrips(record, named, plannedLine, pictures, payers,
                run, saved, out));
    }

    private Step onNamedTrips(final Person record, final List<String> named, final String plannedLine,
            final Pictures pictures, final Set<String> payers, final Run run, final Path saved,
            final Consumer<String> out) throws IOException {
        final Person.Id personId = record.getId();
        final String id = personId.getValue();
        final PersonInventory inventory = removal.inventory(personId);
        final List<TripRows> trips = new PersonOrphanReport(dao, reads).tripRows(named);
        final Tally before = talliesOver(record, trips);
        final Row now = row(record, before, pictures, payers, inventory);
        if (now.state() != State.READY || !now.line().equals(plannedLine)) {
            out.accept("LEFT     " + id + SEPARATOR + (now.state() == State.READY
                    ? "changed since the plan; it reads now: " + now.line() : now.state().label()));
            return Step.LEFT;
        }
        save(record, before, trips, saved);
        // From here on the record is looked at again when the run ends, whatever happens next: a removal that
        // throws after its last write has still finished the record.
        run.started().put(id, new Started(record, plannedLine));
        final PersonRemovalCommands.Outcome outcome = removeAsOperator(personId);
        if (!outcome.isOk()) {
            // The removal's own words for a refusal or a failure; only its success text holds a name.
            out.accept("FAILED   " + id + SEPARATOR + "the removal answered: " + outcome.getMessage() + " "
                    + HALF_DONE);
            return Step.FAILED;
        }
        // Believed only as far as the row shows it: the next record is not started after one that still waits.
        if (removal.oldRecord(personId) != null) {
            out.accept("FAILED   " + id + SEPARATOR + "the removal said done, but the record still waits. "
                    + HALF_DONE);
            return Step.FAILED;
        }
        run.saidDone().add(id);
        out.accept("REMOVED  " + id + SEPARATOR + "on " + named.size() + " trip(s); looked at again below");
        return Step.REMOVED;
    }

    /**
     * The net under the narrowed removals: every record whose removal was started in this run, looked at again
     * over EVERY trip, read anew. One that holds nothing gets its FINISHED line; anything else is a failure, said
     * with what is left. Also a failure: the look itself not running, since then nothing is known.
     *
     * @return how many of them are finished and clean.
     */
    private int confirmed(final Run run, final Consumer<String> out) {
        if (run.started().isEmpty()) {
            return 0;
        }
        try {
            return lookedAtAgain(run, out);
        } catch (final RuntimeException ex) {
            log.error("The count after the removals did not run", ex);
            out.accept("FAILED   the count after " + run.started().size() + " removal(s) did not run ("
                    + ex.getClass().getSimpleName() + "): nothing is known about what they still hold. Clear the"
                    + " app's caches and run verify.");
            return 0;
        }
    }

    private int lookedAtAgain(final Run run, final Consumer<String> out) {
        // One that still waits is still an old record: its step said so, and a new plan lists it.
        final List<Person> finished = new ArrayList<>();
        for (final String id : run.started().keySet()) {
            final Person.Id personId = Person.Id.from(id);
            if (removal.oldRecord(personId) == null) {
                finished.add(dao.getStoredPerson(personId).orElseThrow());
            }
        }
        if (finished.isEmpty()) {
            return 0;
        }
        // Read again: a removal changes other people's rows too (a family manager's list of who they manage).
        live = null;
        final Map<Person.Id, Tally> after = tallies(finished);
        final PersonRemovalCommands.TripsRead fresh = removal.readEveryTrip();
        int clean = 0;
        for (final Person stored : finished) {
            final String id = stored.getId().getValue();
            final Started was = run.started().get(id);
            final String left = left(after.get(stored.getId()), removal.tripsOwing(was.before(), fresh).size());
            out.accept(left == null ? "FINISHED " + was.line()
                    : "FAILED   " + id + SEPARATOR + "removed, but " + left + ". " + REMOVED_HELP);
            clean += left == null ? 1 : 0;
        }
        return clean;
    }

    /** What a removed record still holds, in words; null when it is clean. */
    private static String left(final Tally after, final int tripsOwing) {
        if (after.leftovers() > 0) {
            return "the record still holds: " + String.join(", ", holds(after));
        }
        return tripsOwing == 0 ? null
                : "a reminder row or a waiting message of theirs is left on " + tripsOwing + " trip(s)";
    }

    /**
     * The removal alone runs as the operator, so that every audit row it writes names them. The reads around it
     * keep the platform's authority: bound to a person, a scan of every organization's trips sees none.
     */
    private PersonRemovalCommands.Outcome removeAsOperator(final Person.Id id) {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(actor))
                .call(() -> removal.remove(id, PersonRemovalCommands.DELETE_WORD, actor));
    }

    /**
     * Stops a run that cannot see what records hold. Every guard here walks the trips of every organization; a run
     * bound to a person is handed none, without an error, and would then call every record clean.
     */
    private void requireSight() {
        // Asked of the authority itself, not by listing the trips: that walk costs a read a trip, and every scan
        // after this refuses a walk that found none (sighted).
        if (dao.getOrganizations(Cached.NO).isEmpty() || OrgSet.background().isEmpty()) {
            throw new IllegalStateException(BLIND);
        }
    }

    /** The same, asked of a scan that found soft-deleted people: it must have walked trips and organizations. */
    private static PersonOrphanReport.Result sighted(final PersonOrphanReport.Result result) {
        final PersonOrphanReport.Walked walked = result.walked();
        if (!result.tallies().isEmpty() && (walked.organizations() == 0 || walked.trips() == 0)) {
            throw new IllegalStateException(BLIND);
        }
        return result;
    }

    /**
     * What still names these stored rows, counted among everyone live as last read. One scan for all of them: the
     * trips and organizations are walked once, however many rows are asked for.
     */
    private Map<Person.Id, Tally> tallies(final List<Person> records) {
        final Map<Person.Id, Tally> tallies = new LinkedHashMap<>();
        if (!records.isEmpty()) {
            sighted(scanOf(records, null)).tallies().forEach(tally -> tallies.put(tally.id(), tally));
        }
        return tallies;
    }

    /** A scan of these rows among everyone live, over trips already read or, with null, a walk of every trip. */
    private PersonOrphanReport.Result scanOf(final List<Person> records, final List<TripRows> trips) {
        final List<Person> people = new ArrayList<>(live());
        people.addAll(records);
        return new PersonOrphanReport(dao, new Fixed(people, reads.families())).scan(trips);
    }

    /**
     * One record counted over the trips found to hold something of it, which may be none: a count of every trip
     * would give the same, and the check after the run's removals makes one. So only the organizations must
     * have been walked.
     */
    private Tally talliesOver(final Person record, final List<TripRows> named) {
        final PersonOrphanReport.Result result = scanOf(List.of(record), named);
        if (result.walked().organizations() == 0) {
            throw new IllegalStateException(BLIND);
        }
        return result.tallies().get(0);
    }

    private List<Person> live() {
        if (live == null) {
            live = reads.people().stream().filter(person -> person != null && person.getDeleted() == null).toList();
        }
        return live;
    }

    /**
     * What the record holds, written before its removal: the person row as stored, its person data (the push-device
     * row aside: it holds tokens), its registrations and what it holds on events in full, and for everything else
     * the tally counts (rosters, roles, rooms, privileges, memberships, families, passkeys, other people's managed
     * lists) the ids behind the count. {@link #NOT_SAVED} names what is left out. Never over an earlier copy:
     * after a run that stopped half way the first copy is the fuller one.
     */
    private void save(final Person record, final Tally tally, final List<TripRows> trips, final Path dir)
            throws IOException {
        final Path file = LedgerFiles.dir(dir).resolve(record.getId().getValue() + ".json");
        if (Files.exists(file)) {
            return;
        }
        final Person.Id me = record.getId();
        final Map<String, Object> kept = new LinkedHashMap<>();
        kept.put("savedAt", Instant.now().toString());
        kept.put("notSaved", NOT_SAVED);
        kept.put("holds", holds(tally));
        kept.put("person", record);
        kept.put("personData", dao.getPersonDataValues(me, Cached.NO).values().stream()
                .filter(row -> !PushDevices.PUSH_DEVICES_ID.equals(row.getDataId())).toList());
        kept.put("passkeyIds", dao.getPasskeysForUser(me, Cached.NO).stream()
                .map(PasskeyCredential::getCredentialId).toList());
        kept.put("families", reads.families().stream()
                .filter(family -> names(family.getMemberIds(), me) || names(family.getManagerIds(), me))
                .map(family -> family.getId().getValue()).toList());
        kept.put("managedBy", live().stream().filter(person -> names(person.getManagedUsers(), me))
                .map(person -> person.getId().getValue()).toList());
        kept.put("globalPrivileges", privilegeIds(dao.getGlobalPrivileges(Cached.NO), me));
        organizations(me, kept);
        trips(me, trips, kept);
        LedgerFiles.write(file, dao.getMapper().writerWithDefaultPrettyPrinter().writeValueAsString(kept) + "\n");
    }

    private void organizations(final Person.Id me, final Map<String, Object> kept) {
        final List<String> member = new ArrayList<>();
        final List<String> admin = new ArrayList<>();
        final List<String> privileges = new ArrayList<>();
        for (final Organization org : dao.getOrganizations(Cached.NO)) {
            final String orgId = org.getId().getValue();
            if (dao.getOrgMembers(org.getId(), Cached.NO).stream().anyMatch(row -> me.equals(row.getPersonId()))) {
                member.add(orgId);
            }
            if (names(org.getAdminIds(), me)) {
                admin.add(orgId);
            }
            privileges.addAll(privilegeIds(dao.getTripPrivileges(orgId, Cached.NO), me));
        }
        kept.put("memberOfOrganizations", member);
        kept.put("adminOfOrganizations", admin);
        kept.put("organizationPrivileges", privileges);
    }

    private static void trips(final Person.Id me, final List<TripRows> walked, final Map<String, Object> kept) {
        final List<Registration> registrations = new ArrayList<>();
        final List<Map<String, Object>> events = new ArrayList<>();
        final List<String> rosters = new ArrayList<>();
        final List<String> staff = new ArrayList<>();
        final List<String> rooms = new ArrayList<>();
        final List<String> privileges = new ArrayList<>();
        // The trips that hold something of the record, as the count just read them: the copy holds what the
        // removal takes.
        for (final TripRows rows : walked) {
            final Trip trip = rows.trip();
            rows.registrations().stream().filter(row -> me.equals(row.getUserId())).forEach(registrations::add);
            rows.events().forEach(event -> held(trip, event, me, events));
            if (names(trip.getPeople(), me)) {
                rosters.add(trip.getId());
            }
            if (names(trip.getDirectorIds(), me) || names(trip.getFacilitatorIds(), me)) {
                staff.add(trip.getId());
            }
            rows.rooms().stream().filter(res -> names(res.getOccupants(), me))
                    .forEach(res -> rooms.add(res.getId().getValue()));
            privileges.addAll(privilegeIds(rows.privileges(), me));
        }
        kept.put("registrations", registrations);
        kept.put("events", events);
        kept.put("rosterOfTrips", rosters);
        kept.put("directorOrFacilitatorOfTrips", staff);
        kept.put("roomReservations", rooms);
        kept.put("tripPrivileges", privileges);
    }

    private static List<String> privilegeIds(final List<Privilege> rows, final Person.Id me) {
        return rows.stream().filter(row -> names(row.getPeople(), me)).map(Privilege::getId).toList();
    }

    private static boolean names(final Collection<Person.Id> ids, final Person.Id me) {
        return ids != null && ids.contains(me);
    }

    private static void held(final Trip trip, final TripEvent event, final Person.Id me,
            final List<Map<String, Object>> events) {
        final boolean signedUp = names(event.getParticipants(), me);
        if (signedUp || event.getPrivNotes().containsKey(me)) {
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("tripId", trip.getId());
            row.put("eventId", event.getId());
            row.put("signedUp", signedUp);
            row.put("privateNote", event.getPrivNotes().get(me));
            events.add(row);
        }
    }

    private static String summary(final int finished, final int left) {
        return "Finished: " + finished + ". Left: " + left + ".";
    }

    // ------------------------------------------------------------------ repair

    /**
     * Removes, under the FINISHED records a plan names, the event notes and sign-ups that the running app wrote
     * back from a stale copy: the only thing a finished record can hold again that no page reaches any more. A
     * record that still waits is not touched, nor is anything else a finished one holds (that is said, and the
     * owner's to decide). Each record is counted before, the rows removed must be exactly that count, and it is
     * counted again after.
     *
     * <p>An event is changed as the text it is stored as, and written only while the row still holds what was
     * read ({@code RawRows}): an edit somebody saved in between is never lost, and no other field is respelled.
     *
     * @return {@link #DONE} when nothing is left under any of them, {@link #STOPPED} otherwise, also for an error
     *         after the first event was written.
     */
    int repair(final Set<String> planned, final Consumer<String> out) throws IOException {
        eventsSaved = 0;
        try {
            return repaired(planned, out);
        } catch (final IOException | RuntimeException ex) {
            if (eventsSaved == 0) {
                throw ex;
            }
            log.error("The repair stopped after saving {} event(s)", eventsSaved, ex);
            out.accept("FAILED   the repair stopped on an error (" + ex.getClass().getSimpleName() + ") after saving "
                    + eventsSaved + " event(s). Clear the app's caches, run verify, then repair again.");
            return STOPPED;
        }
    }

    private int repaired(final Set<String> planned, final Consumer<String> out) throws IOException {
        requireSight();
        final List<String> waiting = new ArrayList<>();
        final Map<Person.Id, Tally> before = tallies(finished(planned, waiting::add));
        final Map<Person.Id, Integer> owed = new LinkedHashMap<>();
        for (final Tally tally : before.values()) {
            final int writtenBack = WRITTEN_BACK.stream().mapToInt(tally::count).sum();
            if (writtenBack > 0) {
                owed.put(tally.id(), writtenBack);
            }
        }
        final Map<Person.Id, Integer> removed = owed.isEmpty() ? Map.of() : takeOffEvents(owed.keySet(), out);
        boolean clean = true;
        final List<Person> again = new ArrayList<>();
        for (final Tally tally : before.values()) {
            again.add(dao.getStoredPerson(tally.id()).orElseThrow());
        }
        for (final Tally after : tallies(again).values()) {
            final String id = after.id().getValue();
            final int took = removed.getOrDefault(after.id(), 0);
            if (after.leftovers() > 0 || took != owed.getOrDefault(after.id(), 0)) {
                out.accept("BACK     " + id + SEPARATOR + "removed " + took + " of "
                        + owed.getOrDefault(after.id(), 0) + "; it holds: " + String.join(", ", holds(after)));
                clean = false;
            } else if (took > 0) {
                out.accept("REPAIRED " + id + SEPARATOR + "removed " + took + " event note(s) or sign-up(s)");
            }
        }
        out.accept("Repaired: " + removed.size() + " record(s). Not finished, so not looked at: " + waiting.size()
                + ". " + (clean ? "Nothing is left under a finished"
                + " record." : "Something is still held: see the BACK lines; that is the owner's to decide on."));
        return clean ? DONE : STOPPED;
    }

    /**
     * Every event a trip lists, read once as stored text; an event row no trip lists is left alone, as the count
     * leaves it out.
     */
    private Map<Person.Id, Integer> takeOffEvents(final Set<Person.Id> people, final Consumer<String> out)
            throws IOException {
        final Set<String> ids = new HashSet<>();
        people.forEach(person -> ids.add(person.getValue()));
        final Set<String> onTrips = new HashSet<>();
        // Every organization: a removal reaches every trip that names the person, whoever owns it.
        for (final Trip trip : dao.listTrips(OrgSet.background(), TripWindow.recent(0), Cached.NO)) {
            onTrips.addAll(trip.getTripEventIds());
        }
        final Map<Person.Id, Integer> removed = new LinkedHashMap<>();
        for (final Map.Entry<String, String> row : reads.eventContents().entrySet()) {
            if (onTrips.contains(row.getKey())) {
                takeOff(row.getKey(), row.getValue(), ids, removed, out);
            }
        }
        return removed;
    }

    private void takeOff(final String eventId, final String content, final Set<String> ids,
            final Map<Person.Id, Integer> removed, final Consumer<String> out) throws IOException {
        final Map<String, Integer> took = new LinkedHashMap<>();
        final String replacement = without(content, ids, took);
        if (took.isEmpty()) {
            return;
        }
        if (!reads.replaceEvent(eventId, content, replacement)) {
            // Somebody saved the event since it was read: take them off what it holds now, once.
            final String current = reads.eventContents().get(eventId);
            took.clear();
            final String again = current == null ? null : without(current, ids, took);
            if (took.isEmpty()) {
                return;
            }
            if (!reads.replaceEvent(eventId, current, again)) {
                throw new IOException("Trip event " + eventId + " was saved twice while it was repaired.");
            }
        }
        eventsSaved++;
        final int count = took.values().stream().mapToInt(Integer::intValue).sum();
        took.forEach((id, n) -> removed.merge(Person.Id.from(id), n, Integer::sum));
        out.accept("SAVED    event " + eventId + SEPARATOR + "removed " + count + " note(s) or sign-up(s)");
        Audit.builder(AuditAction.PERSON, AuditOutcome.SUCCESS).actor(actor)
                .message("PERSON_DELETE (repair): removed " + count + " note(s) or sign-up(s) of finished records"
                        + " from event " + eventId).log();
    }

    /**
     * The event's JSON with those people off its participants (every occurrence) and its private notes; what was
     * taken goes into {@code took}. Every other field is carried over as the tree read it.
     */
    static String without(final String content, final Set<String> ids, final Map<String, Integer> took)
            throws IOException {
        if (!(JSON.readTree(content) instanceof ObjectNode event)) {
            return content;
        }
        if (event.get("participants") instanceof ArrayNode participants) {
            for (int i = participants.size() - 1; i >= 0; i--) {
                final String id = participants.get(i).asText();
                if (ids.contains(id)) {
                    participants.remove(i);
                    took.merge(id, 1, Integer::sum);
                }
            }
        }
        if (event.get("privNotes") instanceof ObjectNode notes) {
            for (final String id : ids) {
                if (notes.remove(id) != null) {
                    took.merge(id, 1, Integer::sum);
                }
            }
        }
        return JSON.writeValueAsString(event);
    }

    /** The stored rows of the planned records whose removal is finished; {@code waiting} hears of every other. */
    private List<Person> finished(final Set<String> planned, final Consumer<String> waiting) {
        final List<Person> finished = new ArrayList<>();
        for (final String id : planned) {
            final Person.Id personId = Person.Id.from(id);
            final Person stored = dao.getStoredPerson(personId).orElse(null);
            if (stored == null || stored.getDeleted() == null || removal.oldRecord(personId) != null) {
                waiting.accept(id);
            } else {
                finished.add(stored);
            }
        }
        return finished;
    }

    // ------------------------------------------------------------------ verify

    /**
     * Whether the records a plan names are gone for good, asked AFTER the running app's caches were cleared: a
     * trip saved from a cached copy in between writes a deleted private note or sign-up back, and the finished
     * record no longer opens to remove it again. READ ONLY.
     *
     * @return {@link #DONE} when every one is finished and holds nothing, {@link #LEFT_SOME} when some still wait,
     *         {@link #STOPPED} when something came back under a finished record.
     */
    int verify(final Set<String> planned, final Consumer<String> out) {
        requireSight();
        final List<String> waits = new ArrayList<>();
        final List<Person> finished = finished(planned, waits::add);
        waits.forEach(id -> out.accept("WAITING  " + id + SEPARATOR + "not finished"));
        final int waiting = waits.size();
        int back = 0;
        for (final Tally tally : tallies(finished).values()) {
            if (tally.leftovers() > 0) {
                out.accept("BACK     " + tally.id().getValue() + SEPARATOR + "finished, yet it holds again: "
                        + String.join(", ", holds(tally)));
                back++;
            }
        }
        out.accept("Finished and clean: " + (finished.size() - back) + ". Not finished: " + waiting
                + ". Came back: " + back + ".");
        if (back > 0) {
            out.accept(BACK_HELP);
        }
        return back > 0 ? STOPPED : waiting > 0 ? LEFT_SOME : DONE;
    }
}
