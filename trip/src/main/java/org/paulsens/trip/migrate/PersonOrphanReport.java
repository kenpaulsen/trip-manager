package org.paulsens.trip.migrate;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.TransactionsCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MailProblem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Passport;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.util.ParallelReads;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * READ ONLY: every soft-deleted person ({@code Person.deleted} set) and what still names them, store by store
 * (person removal, "Existing orphans"). Before the removal cascade existed an admin's "Remove person" only stamped
 * the row, so personal details stayed on it and the id stayed in many other tables. The owner reads the report and
 * decides per finding whether to fix it, file an issue or ignore it; this class writes to no table, and on purpose
 * has no apply: a fix is a later, separate decision. The account's script
 * ({@code ../medjugorje/scripts/person-orphan-report.sh}) supplies the classpath, the profile and the region.
 *
 * <pre>
 * [--out FILE]   prints the report (markdown) and, with --out, also writes it to FILE
 * </pre>
 * Exit status: 0 done, 1 usage or failure.
 *
 * <p>Every store is enumerated from its own side (every organization, every trip, the whole family table), never
 * from the deleted row's own {@code orgIds} or {@code familyId}: those edges are exactly what an old soft delete may
 * have left pointing nowhere, or a scrub already cleared. Trips and organizations are walked ONCE for all the deleted
 * people, because the run reads production uncached. The report names fields and counts, never a value.
 */
public final class PersonOrphanReport {

    /**
     * The scrubbed name ({@code action.PersonCascade.DELETED_FIRST}/{@code DELETED_LAST}, not visible from here).
     * Restated rather than widened; the tests that remove a person through the real cascade catch a drift. A
     * record the old trash icon deleted is scrubbed to "Deleted (Ana)" "Deleted (Silva)" when it is finished.
     */
    static final String SCRUBBED_FIRST = "Deleted";
    static final String SCRUBBED_LAST = "Account";
    static final String PEOPLE_TABLE = "people";
    static final String FAMILY_TABLE = "family";
    /**
     * The stores that can name a person ({@code action/PersonDataStore}) that this report does NOT read, said in
     * every report so that "nothing found" is never read as "nothing anywhere".
     */
    static final String NOT_CHECKED = "Not checked: login tokens (auth_tokens, remember_me), chat drafts, other "
            + "people's block lists, trip_reminders send rows and outreach stops, waiting scheduled_jobs sends; and "
            + "the records a removal keeps on purpose (chat messages and reactions, media, payments, bindings, "
            + "waiver acceptances, audit).";

    /** Each place a removed person can still be named; declaration order is report order. */
    enum Store {
        ROW("people row: personal details", false),
        LOGIN("pass: their login row", false),
        PASSKEYS("passkeys", false),
        ORG_MEMBERS("org_members rows", false),
        ORG_ADMINS("organizations: admin seats", false),
        ROSTERS("trips: rosters", false),
        DIRECTORS("trips: directors", false),
        FACILITATORS("trips: facilitators", false),
        REGISTRATIONS("registrations", false),
        EVENT_PARTICIPANTS("trip_events: participants", false),
        EVENT_NOTES("trip_events: private notes", false),
        ROOMS("lodging reservations: occupants", false),
        PRIVILEGES_GLOBAL("privileges: global", false),
        PRIVILEGES_TRIP("privileges: per trip", false),
        PRIVILEGES_ORG("privileges: per organization", false),
        PERSON_DATA("person_data rows", false),
        TRIP_CHATS("chat_members: trip chats still joined", false),
        SUPPORT_CHAT("chat_members: support channel still joined", false),
        CHAT_GUEST("chat guest rows", false),
        MAIL_PROBLEM("mail_problems: their address", false),
        FAMILY("family rows listing them", false),
        MANAGED_BY("other people's managedUsers", false),
        TRANSACTIONS("transactions (kept by design)", true),
        STORE_ORDERS("store orders (kept by design)", true);

        private final String label;
        /** Money records a removal keeps on purpose: reported for information, never counted as a leftover. */
        private final boolean kept;

        Store(final String label, final boolean kept) {
            this.label = label;
            this.kept = kept;
        }

        String label() {
            return label;
        }

        boolean kept() {
            return kept;
        }
    }

    /** Where the raw rows come from: the live tables, or what a local-mode test hands in. */
    interface Source {
        /** Every row of the people table, soft-deleted rows included. */
        List<Person> people();

        /** Every family row. */
        List<Family> families();
    }

    /** What still names one soft-deleted person. */
    static final class Tally {
        private final Person person;
        private final List<String> rowFields;
        private final Map<Store, Integer> counts = new EnumMap<>(Store.class);
        private long transactionCents;

        Tally(final Person person) {
            this.person = person;
            this.rowFields = PersonOrphanReport.rowFields(person);
            add(Store.ROW, rowFields.size());
        }

        void add(final Store store, final int n) {
            if (n > 0) {
                counts.merge(store, n, Integer::sum);
            }
        }

        int count(final Store store) {
            return counts.getOrDefault(store, 0);
        }

        Person.Id id() {
            return person.getId();
        }

        List<String> rowFields() {
            return rowFields;
        }

        long transactionCents() {
            return transactionCents;
        }

        /** Rows that still name them, the kept money records left out. */
        int leftovers() {
            return counts.entrySet().stream().filter(e -> !e.getKey().kept()).mapToInt(Map.Entry::getValue).sum();
        }
    }

    /**
     * How much the scan walked, printed beside the findings: a zero that comes from an empty walk (a profile that
     * read nothing, an index that answered no trips) must not read as "clean".
     */
    static final class Walked {
        private int organizations;
        private int trips;
        private int events;
        /** Event ids on a trip that resolved to no row: their participants and notes could not be checked. */
        private int unresolvedEvents;
        private int families;

        int organizations() {
            return organizations;
        }

        int trips() {
            return trips;
        }
    }

    /**
     * Everything one trip holds that can name a person, read in one go so that many trips can be read side by
     * side ({@link ParallelReads}); the tallying afterwards is plain arithmetic over these.
     */
    record TripRows(Trip trip, List<Registration> registrations, List<TripEvent> events, List<Reservation> rooms,
            List<ChatMembership> chat, List<Privilege> privileges) {
    }

    /** The scan's answer: how many people rows were read, what was walked, and each soft-deleted person's tally. */
    record Result(int scanned, Walked walked, List<Tally> tallies) {
    }

    private static final TransactionsCommands SHARES = new TransactionsCommands();
    /**
     * How many trips are read together. Kept small: each trip also reads its events side by side, and nothing here
     * bounds those ({@code Trip.getTripEvents}). When the store client's connection pool runs out, a read waits
     * for a connection and then fails the scan loudly; it never answers "nothing".
     */
    private static final int TRIPS_AT_ONCE = 6;
    private static final int PEOPLE_AT_ONCE = 8;

    private final DAO dao;
    private final Source source;

    PersonOrphanReport(final DAO dao, final Source source) {
        this.dao = dao;
        this.source = source;
    }

    public static void main(final String[] args) {
        System.exit(new PersonOrphanReport(DAO.getInstance(), new DaoSource(DAO.getInstance())).run(args,
                System.out, Instant.now()));
    }

    int run(final String[] args, final PrintStream out, final Instant now) {
        final Path file;
        try {
            file = outFile(args);
        } catch (final IllegalArgumentException ex) {
            out.println(ex.getMessage());
            out.println("usage: [--out FILE]   (read only: there is no apply)");
            return 1;
        }
        try {
            final String report = render(scan(), now);
            out.print(report);
            if (file != null) {
                final Path parent = file.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(file, report);
                out.println("Wrote " + file);
            }
            return 0;
        } catch (final IOException | RuntimeException ex) {
            out.println("ERROR: " + ex);
            return 1;
        }
    }

    /** The one option, {@code --out FILE}; anything else is refused, a write flag above all. */
    static Path outFile(final String[] args) {
        if (args.length == 0) {
            return null;
        }
        if (args.length == 2 && "--out".equals(args[0]) && !args[1].isBlank() && !args[1].startsWith("--")) {
            return Path.of(args[1]);
        }
        throw new IllegalArgumentException("Unknown arguments: " + String.join(" ", args));
    }

    // ------------------------------------------------------------------ the scan

    Result scan() {
        return scan(null);
    }

    /**
     * Every trip of every organization with what it holds, the trips read {@link #TRIPS_AT_ONCE} at a time. One
     * failed read fails the whole walk.
     */
    List<TripRows> tripRows() {
        return ParallelReads.map(dao.listTrips(OrgSet.background(), TripWindow.recent(0), Cached.NO), TRIPS_AT_ONCE,
                this::rowsOf);
    }

    /** The same for the trips with these ids, each read again; an id with no trip any more is passed over. */
    List<TripRows> tripRows(final List<String> tripIds) {
        return ParallelReads.map(tripIds, TRIPS_AT_ONCE, this::rowsOfTrip).stream().filter(Objects::nonNull).toList();
    }

    private TripRows rowsOfTrip(final String tripId) {
        return dao.getTrip(tripId, Cached.NO).map(this::rowsOf).orElse(null);
    }

    private TripRows rowsOf(final Trip trip) {
        return new TripRows(trip, dao.getRegistrations(trip.getId(), Cached.NO), trip.getTripEvents(),
                dao.getReservations(trip.getId(), Cached.NO),
                dao.listChatMembers(ChatChannel.Id.forTrip(trip.getId()), Cached.NO),
                dao.getTripPrivileges(trip.getId(), Cached.NO));
    }

    /**
     * The scan over trips somebody already read ({@link #tripRows}), or with {@code null} over a walk of its own:
     * a caller that needs the same rows for something else (the finish migration's saved copy) reads them once.
     */
    Result scan(final List<TripRows> walkedTrips) {
        final List<Person> people = source.people();
        final Map<Person.Id, Tally> tallies = new LinkedHashMap<>();
        people.stream()
                .filter(person -> person != null && person.getDeleted() != null)
                .sorted(Comparator.comparing(Person::getDeleted).thenComparing(p -> p.getId().getValue()))
                .forEach(person -> tallies.put(person.getId(), new Tally(person)));
        final Walked walked = new Walked();
        if (tallies.isEmpty()) {
            return new Result(people.size(), walked, List.of());
        }
        final Set<String> liveAddresses = new HashSet<>();
        for (final Person person : people) {
            if (person != null && person.getDeleted() == null) {
                count(tallies, person.getManagedUsers(), Store.MANAGED_BY);
                if (hasText(person.getEmail())) {
                    liveAddresses.add(MailProblem.addressOf(person.getEmail()));
                }
            }
        }
        for (final Family family : source.families()) {
            final Set<Person.Id> named = new HashSet<>(family.getMemberIds());
            named.addAll(family.getManagerIds());
            count(tallies, named, Store.FAMILY);
            walked.families++;
        }
        privileges(tallies, dao.getGlobalPrivileges(Cached.NO), Store.PRIVILEGES_GLOBAL);
        for (final Organization org : dao.getOrganizations(Cached.NO)) {
            organization(tallies, org);
            walked.organizations++;
        }
        for (final TripRows rows : walkedTrips == null ? tripRows() : walkedTrips) {
            trip(tallies, rows, walked);
        }
        // Whole lists, read once and failing loudly: the per-person point reads of these two answer EMPTY when the
        // store fails (they serve pages), which here would read as "nothing left".
        count(tallies, joined(dao.listChatMembers(ChatChannel.Id.forSupport(), Cached.NO)), Store.SUPPORT_CHAT);
        final Set<String> problems = new HashSet<>();
        dao.getMailProblems(Cached.NO).forEach(problem -> problems.add(problem.address()));
        // Each person's own rows touch that person's tally alone, so the people are read side by side.
        ParallelReads.map(List.copyOf(tallies.values()), PEOPLE_AT_ONCE,
                tally -> ownRows(tally, liveAddresses, problems));
        return new Result(people.size(), walked, List.copyOf(tallies.values()));
    }

    private void organization(final Map<Person.Id, Tally> tallies, final Organization org) {
        count(tallies, org.getAdminIds(), Store.ORG_ADMINS);
        count(tallies, dao.getOrgMembers(org.getId(), Cached.NO).stream().map(m -> m.getPersonId()).toList(),
                Store.ORG_MEMBERS);
        privileges(tallies, dao.getTripPrivileges(org.getId().getValue(), Cached.NO), Store.PRIVILEGES_ORG);
    }

    /**
     * Whether one trip's rows name this person in any store {@link #trip} counts. Kept beside the counting: the
     * finish migration holds the removal's own search for a person's trips against this before it removes anything.
     */
    static boolean names(final TripRows rows, final Person.Id me) {
        final Trip trip = rows.trip();
        return has(trip.getPeople(), me) || has(trip.getDirectorIds(), me) || has(trip.getFacilitatorIds(), me)
                || rows.registrations().stream().anyMatch(reg -> me.equals(reg.getUserId()))
                || rows.events().stream()
                        .anyMatch(event -> has(event.getParticipants(), me) || event.getPrivNotes().containsKey(me))
                || rows.rooms().stream().anyMatch(res -> has(res.getOccupants(), me))
                || has(joined(rows.chat()), me)
                || rows.privileges().stream().anyMatch(row -> has(row.getPeople(), me));
    }

    private static boolean has(final Collection<Person.Id> ids, final Person.Id me) {
        return ids != null && ids.contains(me);
    }

    private static void trip(final Map<Person.Id, Tally> tallies, final TripRows rows, final Walked walked) {
        final Trip trip = rows.trip();
        walked.trips++;
        count(tallies, trip.getPeople(), Store.ROSTERS);
        count(tallies, trip.getDirectorIds(), Store.DIRECTORS);
        count(tallies, trip.getFacilitatorIds(), Store.FACILITATORS);
        count(tallies, rows.registrations().stream().map(r -> r.getUserId()).toList(), Store.REGISTRATIONS);
        final List<TripEvent> events = rows.events();
        for (final TripEvent event : events) {
            count(tallies, event.getParticipants(), Store.EVENT_PARTICIPANTS);
            count(tallies, event.getPrivNotes().keySet(), Store.EVENT_NOTES);
        }
        walked.events += events.size();
        walked.unresolvedEvents += trip.getTripEventIds().size() - events.size();
        for (final Reservation res : rows.rooms()) {
            count(tallies, res.getOccupants(), Store.ROOMS);
        }
        // A removal LEAVES the chat (the row stays, marked left), so only a row still joined is a leftover.
        count(tallies, joined(rows.chat()), Store.TRIP_CHATS);
        privileges(tallies, rows.privileges(), Store.PRIVILEGES_TRIP);
    }

    /** The rows read by the person's own key (login, passkeys, person data, guest rows, money), and the address. */
    private Tally ownRows(final Tally tally, final Set<String> liveAddresses, final Set<String> problems) {
        final Person.Id me = tally.id();
        final String email = tally.person.getEmail();
        if (hasText(email)) {
            final Creds login = dao.getCredsForCodeLogin(email, Cached.NO);
            // A login for the address that belongs to someone else is theirs now, not a leftover of this person.
            tally.add(Store.LOGIN, login != null && me.equals(login.getUserId()) ? 1 : 0);
            // The same rule as the cascade's forgetMailProblem: kept while a live person still uses the address.
            final String address = MailProblem.addressOf(email);
            final boolean problem = problems.contains(address) && !liveAddresses.contains(address);
            tally.add(Store.MAIL_PROBLEM, problem ? 1 : 0);
        }
        tally.add(Store.PASSKEYS, dao.getPasskeysForUser(me, Cached.NO).size());
        tally.add(Store.PERSON_DATA, dao.getPersonDataValues(me, Cached.NO).size());
        tally.add(Store.CHAT_GUEST, dao.getGuestChatChannelIds(me, Cached.NO).size());
        final List<Transaction> txs = dao.getTransactions(me, Cached.NO).stream()
                .filter(tx -> tx != null && tx.getDeleted() == null)
                .toList();
        tally.add(Store.TRANSACTIONS, txs.size());
        tally.transactionCents = txs.stream().mapToLong(PersonOrphanReport::shareCents).sum();
        tally.add(Store.STORE_ORDERS, dao.getStoreOrdersOfBuyer(me).size());
        return tally;
    }

    private static long shareCents(final Transaction tx) {
        final Float amount = SHARES.getUserAmount(tx);
        return amount == null ? 0L : Math.round(amount * 100d);
    }

    private static List<Person.Id> joined(final List<ChatMembership> rows) {
        return rows.stream().filter(ChatMembership::isJoined).map(ChatMembership::getPersonId).toList();
    }

    private static void privileges(final Map<Person.Id, Tally> tallies, final List<Privilege> rows,
            final Store store) {
        for (final Privilege row : rows) {
            count(tallies, row.getPeople(), store);
        }
    }

    /** One row for each deleted person among {@code ids}. */
    private static void count(final Map<Person.Id, Tally> tallies, final Collection<Person.Id> ids,
            final Store store) {
        if (ids == null) {
            return;
        }
        for (final Person.Id id : ids) {
            final Tally tally = id == null ? null : tallies.get(id);
            if (tally != null) {
                tally.add(store, 1);
            }
        }
    }

    /**
     * The personal details still on the row, by field name: everything the cascade's scrub clears. Language and
     * the default organization are not personal details the scrub clears, so they are not listed.
     */
    static List<String> rowFields(final Person person) {
        final List<String> fields = new ArrayList<>();
        if (!scrubbedName(person.getFirst(), SCRUBBED_FIRST) || !scrubbedName(person.getLast(), SCRUBBED_LAST)) {
            fields.add("name");
        }
        field(fields, "nickname", hasText(person.getNickname()));
        field(fields, "middle", hasText(person.getMiddle()));
        field(fields, "sex", person.getSex() != null);
        field(fields, "email", hasText(person.getEmail()));
        field(fields, "cell", hasText(person.getCell()));
        field(fields, "tsa", hasText(person.getTsa()));
        field(fields, "address", person.getAddress() != null && !person.getAddress().oneLine().isEmpty());
        field(fields, "passport", person.getPassport() != null && !person.getPassport().equals(new Passport()));
        field(fields, "birthdate", person.getBirthdate() != null);
        field(fields, "emergencyContact", hasText(person.getEmergencyContactName())
                || hasText(person.getEmergencyContactPhone()));
        field(fields, "notes", hasText(person.getNotes()));
        field(fields, "profilePhoto", person.getProfilePhotoSlot() != null);
        field(fields, "familyId", person.getFamilyId() != null);
        field(fields, "managedUsers", person.getManagedUsers() != null && !person.getManagedUsers().isEmpty());
        field(fields, "orgIds", person.getOrgIds() != null && !person.getOrgIds().isEmpty());
        return fields;
    }

    /** A name as the scrub leaves it: the scrubbed word, or a finished old record's "Deleted (...)". */
    private static boolean scrubbedName(final String name, final String word) {
        return name != null && (name.equals(word) || name.startsWith(SCRUBBED_FIRST + " ("));
    }

    private static void field(final List<String> fields, final String name, final boolean present) {
        if (present) {
            fields.add(name);
        }
    }

    private static boolean hasText(final String value) {
        return value != null && !value.isBlank();
    }

    // ------------------------------------------------------------------ the report

    static String render(final Result result, final Instant now) {
        final List<Tally> tallies = result.tallies();
        final StringBuilder out = new StringBuilder();
        out.append("# Soft-deleted people: what still names them\n\n");
        out.append("Generated ").append(now).append(". READ ONLY: this report changed nothing.\n\n");
        final long withLeftovers = tallies.stream().filter(t -> t.leftovers() > 0).count();
        out.append("People rows scanned: ").append(result.scanned()).append(". Soft-deleted: ")
                .append(tallies.size()).append(". With leftovers (the kept money records aside): ")
                .append(withLeftovers).append(".\n\n");
        final Walked walked = result.walked();
        if (tallies.isEmpty()) {
            out.append("Walked: nothing (no soft-deleted person to look for).\n\n");
        } else {
            walked(out, walked);
        }
        out.append(NOT_CHECKED).append("\n\n");
        out.append("## Totals by store\n\n| Store | People | Rows |\n|-------|-------:|-----:|\n");
        for (final Store store : Store.values()) {
            final long people = tallies.stream().filter(t -> t.count(store) > 0).count();
            final int rows = tallies.stream().mapToInt(t -> t.count(store)).sum();
            out.append("| ").append(store.label()).append(" | ").append(people).append(" | ").append(rows)
                    .append(" |\n");
        }
        out.append("\nTransactions sum (their share, kept by design): ")
                .append(money(tallies.stream().mapToLong(Tally::transactionCents).sum())).append("\n");
        out.append("\n## Each soft-deleted person\n");
        for (final Tally tally : tallies) {
            person(out, tally);
        }
        return out.toString();
    }

    private static void walked(final StringBuilder out, final Walked walked) {
        out.append("Walked: ").append(walked.organizations).append(" organization(s), ").append(walked.trips)
                .append(" trip(s), ").append(walked.events).append(" trip event(s) (")
                .append(walked.unresolvedEvents).append(" event id(s) with no row, not checked), ")
                .append(walked.families).append(" family row(s).\n\n");
    }

    private static void person(final StringBuilder out, final Tally tally) {
        final LocalDateTime deleted = tally.person.getDeleted();
        out.append("\n### ").append(tally.id().getValue()).append("\n\nDeleted: ").append(deleted).append(". ");
        out.append(tally.leftovers() == 0 ? "Nothing found in the stores checked, beyond the scrubbed row and the kept "
                + "money records.\n"
                : "Leftovers: " + tally.leftovers() + " row(s) or field(s).\n");
        if (tally.counts.isEmpty()) {
            return;
        }
        out.append('\n');
        for (final Store store : Store.values()) {
            final int count = tally.count(store);
            if (count == 0) {
                continue;
            }
            out.append("- ").append(store.label()).append(": ").append(count);
            if (store == Store.ROW) {
                out.append(" (").append(String.join(", ", tally.rowFields())).append(')');
            } else if (store == Store.TRANSACTIONS) {
                out.append(", sum ").append(money(tally.transactionCents()));
            }
            out.append('\n');
        }
    }

    static String money(final long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    // ------------------------------------------------------------------ the live tables

    /**
     * The two whole-table reads, strongly consistent and past every cache ({@code DAO.scanTable}): the people
     * DAO hands out no soft-deleted row and the family DAO no list, and both are what this report is about. In
     * local mode the people scan answers only the seeded people, which is why a test hands in its own
     * {@link Source}.
     */
    static final class DaoSource implements Source {
        private final DAO dao;

        DaoSource(final DAO dao) {
            this.dao = dao;
        }

        @Override
        public List<Person> people() {
            return parse(dao.getMapper(), dao.scanTable(PEOPLE_TABLE), Person.class);
        }

        @Override
        public List<Family> families() {
            return parse(dao.getMapper(), dao.scanTable(FAMILY_TABLE), Family.class);
        }

        /** Each item's JSON {@code content}; an item without one, or one that does not parse, stops the run. */
        static <T> List<T> parse(final ObjectMapper mapper, final List<Map<String, AttributeValue>> items,
                final Class<T> type) {
            final List<T> out = new ArrayList<>(items.size());
            for (final Map<String, AttributeValue> item : items) {
                out.add(parseItem(mapper, item, type));
            }
            return out;
        }

        private static <T> T parseItem(final ObjectMapper mapper, final Map<String, AttributeValue> item,
                final Class<T> type) {
            final AttributeValue id = item.get("id");
            final AttributeValue content = item.get("content");
            final String which = type.getSimpleName() + " row " + (id == null ? "?" : id.s());
            if (content == null || content.s() == null) {
                throw new IllegalStateException(which + " has no content");
            }
            try {
                return mapper.readValue(content.s(), type);
            } catch (final IOException ex) {
                throw new IllegalStateException(which + " does not parse: " + ex.getMessage(), ex);
            }
        }
    }
}
