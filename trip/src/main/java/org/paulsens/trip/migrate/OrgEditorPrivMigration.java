package org.paulsens.trip.migrate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.OrgCommands;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;

/**
 * Moves the org-scoped {@code contentAdmin} and {@code mediaAdmin} grants to the org bases that replaced them,
 * {@code editor} and {@code webdev} ({@code docs/migrations/org-editor-privs.md}). Three steps, each one call:
 * {@link #plan} proposes a mapping CSV and the allow-list rewrites, the owner edits them, {@link #apply} grants what
 * the edited CSV says, and {@link #cleanup} deletes the old org rows once nobody would lose access by it.
 *
 * <p>The organizations come from a supplier, never from a table scan here: the CLI hands it every organization,
 * a test only its own, because the suite shares one store. Every write goes through the audited commands
 * ({@code PrivilegeCommands}, {@code OrgCommands.setGrantablePrivileges}). The GLOBAL rows of the old names are
 * the shared site's and are never read or touched: every old row this reads is built from an organization's id.
 */
final class OrgEditorPrivMigration {
    static final String NONE = "none";
    static final String YES = "yes";
    /** Who the trail says made the migration's writes. */
    static final AuditActor ACTOR = new AuditActor("org-editor-privs migration", AuditActor.SYSTEM_ID);
    static final List<String> OLD_BASES = List.of(PrivilegeCommands.CONTENT_ADMIN, PrivilegeCommands.MEDIA_ADMIN);
    /** What an allow-list that offered either old base offers instead, in this order. */
    static final List<String> NEW_BASES =
            List.of(PrivilegeCommands.EDITOR, PrivilegeCommands.WEBDEV, PrivilegeCommands.DOC_ADMIN);
    static final List<String> MAPPING_HEADER = List.of("orgId", "orgName", "personId", "personName", "oldGrants",
            "proposed", "jsWebDev", "changes");
    static final List<String> ALLOW_LIST_HEADER = List.of("orgId", "orgName", "currentList", "proposedList");
    private static final List<String> PROPOSALS = List.of(PrivilegeCommands.WEBDEV, PrivilegeCommands.EDITOR, NONE);
    /** A list cell's separators: the plan writes spaces; a semicolon or comma typed by hand reads the same. */
    private static final String LIST_SEPARATORS = "[\\s;,]+";

    private final Supplier<List<Organization>> orgs;
    private final PrivilegeCommands privileges = new PrivilegeCommands();
    private final OrgCommands orgCommands;

    OrgEditorPrivMigration(final Supplier<List<Organization>> orgs) {
        this.orgs = orgs;
        // A site administrator's authority: setGrantablePrivileges is site-admin only, and audits as ACTOR.
        this.orgCommands = new OrgCommands(() -> new Caller(null, true, ACTOR, privileges));
    }

    /** One person's old grants in one organization, in {@link #OLD_BASES} order. */
    record Holder(Organization org, Person.Id personId, List<String> oldBases) {
        String orgId() {
            return org.getId().getValue();
        }

        boolean holdsContent() {
            return oldBases.contains(PrivilegeCommands.CONTENT_ADMIN);
        }

        boolean holdsMedia() {
            return oldBases.contains(PrivilegeCommands.MEDIA_ADMIN);
        }
    }

    /** One row of the mapping CSV as the owner left it ({@code line} is the CSV's own, header = 1). */
    record Mapping(int line, String orgId, String personId, String proposed, boolean jsWebDev) {
        String key() {
            return orgId + " " + personId;
        }

        boolean grants() {
            return !NONE.equals(proposed);
        }
    }

    /** One row of the allow-list CSV: the list the plan read, and the list to store. */
    record AllowList(int line, String orgId, List<String> current, List<String> proposed) {
    }

    /** What a command did or would do; {@code status} 0 done, 2 refused (nothing written), 3 a write failed. */
    record Outcome(List<String> lines, int status) {
    }

    /** One privilege row a grant lands in: an org's {@code editor}/{@code webdev}, or the global jsWebDev. */
    private record Target(String base, String scopeId) {
        String label() {
            return scopeId == null ? base + " (global)" : base + " in " + scopeId;
        }
    }

    // ------------------------------------------------------------------ plan

    /**
     * The plan's two CSV texts (header first), its counts, and one line per holder who is not a member of the
     * organization: proposed {@code none}, so cleanup would drop their grant without anyone being named again.
     */
    record Plan(String mappingCsv, String allowListCsv, int holders, int allowLists, List<String> notMembers) {
    }

    /** Reads only. Every old org-scoped holder, with a proposal, and every allow-list that offers an old base. */
    Plan plan() {
        final List<Organization> all = orgs.get();
        final List<Holder> holders = holders(all);
        final List<List<String>> mapping = new ArrayList<>();
        mapping.add(MAPPING_HEADER);
        holders.forEach(holder -> mapping.add(mappingRow(holder)));
        final List<List<String>> lists = new ArrayList<>();
        lists.add(ALLOW_LIST_HEADER);
        all.stream().filter(org -> needsRewrite(org.getGrantablePrivileges())).forEach(org -> lists.add(List.of(
                org.getId().getValue(), LedgerCsv.typed(org.getName()),
                String.join(" ", org.getGrantablePrivileges()),
                String.join(" ", rewrite(org.getGrantablePrivileges())))));
        // Plan proposes none only for a holder who is not a member, so the rows say who they are.
        final List<String> notMembers = mapping.stream().skip(1).filter(row -> NONE.equals(row.get(5)))
                .map(row -> row.get(1) + " (" + row.get(0) + "): " + row.get(2) + " (" + row.get(3) + ") holds "
                        + row.get(4))
                .toList();
        return new Plan(csv(mapping), csv(lists), holders.size(), lists.size() - 1, notMembers);
    }

    private static String csv(final List<List<String>> records) {
        return String.join("\n", records.stream().map(LedgerCsv::line).toList()) + "\n";
    }

    private List<String> mappingRow(final Holder holder) {
        final boolean member = isMember(holder.orgId(), holder.personId());
        return List.of(holder.orgId(), LedgerCsv.typed(holder.org().getName()), holder.personId().getValue(),
                LedgerCsv.typed(personName(holder.personId())), String.join("+", holder.oldBases()),
                proposedFor(holder, member), "", changes(holder, member));
    }

    /**
     * The default proposal: a template author ({@code contentAdmin}) keeps templates as {@code webdev}, a media
     * manager becomes an {@code editor}. Someone who has left the organization gets nothing, because apply grants
     * to members only (the rule {@code OrgCommands.grantOrgPrivilege} enforces), so the plan never proposes a row
     * apply would refuse.
     */
    static String proposedFor(final Holder holder, final boolean member) {
        if (!member) {
            return NONE;
        }
        return holder.holdsContent() ? PrivilegeCommands.WEBDEV : PrivilegeCommands.EDITOR;
    }

    /** What the default proposal changes for this person, in plain words, and what the other choice would. */
    static String changes(final Holder holder, final boolean member) {
        if (!member) {
            return "not a member of this organization: nothing granted; cleanup drops the old grant";
        }
        if (!holder.holdsContent()) {
            return "editor: gains page text + Editable Pages; loses stylesheets";
        }
        final String gains = holder.holdsMedia() ? "the site settings tabs" : "media + the site settings tabs";
        final String loses = holder.holdsMedia() ? "templates + stylesheets" : "templates";
        return "webdev: gains " + gains + "; as editor instead: loses " + loses;
    }

    /** True for an explicit allow-list (null offers everything) that offers either old base. */
    static boolean needsRewrite(final List<String> list) {
        return list != null && list.stream().anyMatch(OLD_BASES::contains);
    }

    /** The list without the old bases, plus each new one it lacks; order otherwise kept, no duplicates. */
    static List<String> rewrite(final List<String> list) {
        final List<String> result = new ArrayList<>();
        for (final String base : list) {
            if (!OLD_BASES.contains(base) && !result.contains(base)) {
                result.add(base);
            }
        }
        for (final String base : NEW_BASES) {
            if (!result.contains(base)) {
                result.add(base);
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ reads

    /** Every person on an old org-scoped row of these organizations: two point reads per organization. */
    List<Holder> holders(final List<Organization> organizations) {
        final List<Holder> holders = new ArrayList<>();
        for (final Organization org : organizations) {
            final Map<Person.Id, List<String>> grants = new LinkedHashMap<>();
            for (final String base : OLD_BASES) {
                oldRow(org, base).map(Privilege::getPeople).orElse(List.of())
                        .forEach(id -> grants.computeIfAbsent(id, key -> new ArrayList<>()).add(base));
            }
            grants.forEach((id, bases) -> holders.add(new Holder(org, id, List.copyOf(bases))));
        }
        return holders;
    }

    private static Optional<Privilege> oldRow(final Organization org, final String base) {
        return DAO.getInstance().getPrivilege(Privilege.idFor(base, scopeOf(org)), Cached.NO);
    }

    /**
     * The organization's id as a privilege scope. Refuses a blank one outright: with no scope the same calls name
     * the GLOBAL row of the old base, which this migration must never read as an org's or delete.
     */
    private static String scopeOf(final Organization org) {
        final String scope = org.getId() == null ? null : org.getId().getValue();
        if (scope == null || scope.isBlank()) {
            throw new IllegalStateException("An organization without an id: refusing to touch a global row.");
        }
        Privilege.requireStorableScope(scope);
        return scope;
    }

    private static boolean isMember(final String orgId, final Person.Id personId) {
        return DAO.getInstance().getOrgMember(Organization.Id.from(orgId), personId, Cached.NO).isPresent();
    }

    private static Optional<Person> person(final Person.Id id) {
        return DAO.getInstance().getPerson(id, Cached.NO);
    }

    private static String personName(final Person.Id id) {
        return person(id).map(found -> found.getFirst() + " " + found.getLast()).orElse("(no such person)");
    }

    private Map<String, Organization> orgsById() {
        final Map<String, Organization> byId = new HashMap<>();
        orgs.get().forEach(org -> byId.put(org.getId().getValue(), org));
        return byId;
    }

    // ------------------------------------------------------------------ apply

    /**
     * Grants what the owner's mapping says and stores the allow-lists' new lists ({@code allowListCsv} may be
     * null). Everything is validated first and one error refuses the whole run, so a refused run wrote nothing.
     * Re-running is safe: a person already on a row is not added again, and a row nobody joins is not saved.
     */
    Outcome apply(final String mappingCsv, final String allowListCsv, final boolean dryRun) {
        final Map<String, Organization> byId = orgsById();
        final List<String> errors = new ArrayList<>();
        final List<Mapping> mappings = parseMappings(mappingCsv, errors);
        mappings.forEach(mapping -> validate(mapping, byId, errors));
        final List<AllowList> lists = allowListCsv == null ? List.of() : parseAllowLists(allowListCsv, byId, errors);
        if (!errors.isEmpty()) {
            return refused(errors);
        }
        final List<String> lines = new ArrayList<>();
        int failed = 0;
        for (final Map.Entry<Target, List<Person.Id>> grant : grants(mappings).entrySet()) {
            failed += grant(grant.getKey(), grant.getValue(), dryRun, lines);
        }
        for (final AllowList list : lists) {
            failed += setAllowList(list, byId.get(list.orgId()), dryRun, lines);
        }
        lines.add((dryRun ? "Dry run: nothing written. " : "") + mappings.size() + " mapping row(s), "
                + lists.size() + " allow-list row(s); " + failed + " write(s) failed.");
        return new Outcome(lines, failed > 0 ? 3 : 0);
    }

    private static Outcome refused(final List<String> errors) {
        final List<String> lines = new ArrayList<>();
        errors.forEach(error -> lines.add("ERROR " + error));
        lines.add("Refused: " + errors.size() + " error(s); nothing written.");
        return new Outcome(lines, 2);
    }

    /** The rows each grant lands in, with everyone who joins it, in CSV order: one save per row. */
    private static Map<Target, List<Person.Id>> grants(final List<Mapping> mappings) {
        final Map<Target, List<Person.Id>> grants = new LinkedHashMap<>();
        for (final Mapping mapping : mappings) {
            final Person.Id id = Person.Id.from(mapping.personId());
            if (mapping.grants()) {
                grants.computeIfAbsent(new Target(mapping.proposed(), mapping.orgId()), key -> new ArrayList<>())
                        .add(id);
            }
            if (mapping.jsWebDev()) {
                grants.computeIfAbsent(new Target(PrivilegeCommands.JS_WEB_DEV, null), key -> new ArrayList<>())
                        .add(id);
            }
        }
        return grants;
    }

    /** Adds the people a row lacks and saves it once (created with its canonical description); 1 on failure. */
    private int grant(final Target target, final List<Person.Id> people, final boolean dryRun,
            final List<String> lines) {
        Privilege row = privileges.getOrCreate(target.base(), target.scopeId(),
                privileges.stampedDescription(target.base()));
        final List<String> added = new ArrayList<>();
        for (final Person.Id id : people) {
            if (!row.getPeople().contains(id)) {
                row = row.withNewPerson(id);
                added.add(id.getValue());
            }
        }
        if (added.isEmpty()) {
            lines.add("unchanged " + target.label() + ": everyone already holds it");
            return 0;
        }
        final String what = target.label() + " to " + String.join(", ", added);
        if (dryRun) {
            lines.add("would grant " + what);
            return 0;
        }
        final boolean saved = privileges.savePrivilege(row, ACTOR);
        lines.add((saved ? "granted " : "FAILED to grant ") + what);
        return saved ? 0 : 1;
    }

    private int setAllowList(final AllowList list, final Organization org, final boolean dryRun,
            final List<String> lines) {
        final String what = org.getName() + " (" + list.orgId() + ") to " + String.join(" ", list.proposed());
        if (list.proposed().equals(org.getGrantablePrivileges())) {
            lines.add("unchanged allow-list of " + what);
            return 0;
        }
        if (dryRun) {
            lines.add("would set the allow-list of " + what);
            return 0;
        }
        final boolean saved = orgCommands.setGrantablePrivileges(list.orgId(), list.proposed());
        lines.add((saved ? "set the allow-list of " : "FAILED to set the allow-list of ") + what);
        return saved ? 0 : 1;
    }

    /** The checks that need the store: the org exists; a granted-to person exists and is one of its members. */
    private void validate(final Mapping mapping, final Map<String, Organization> byId, final List<String> errors) {
        final String where = "line " + mapping.line() + ": ";
        if (!byId.containsKey(mapping.orgId())) {
            errors.add(where + "no organization " + mapping.orgId());
            return;
        }
        // A blank person id was refused by the parse already; a store read keyed on "" proves nothing.
        if (mapping.personId().isEmpty() || (!mapping.grants() && !mapping.jsWebDev())) {
            return;
        }
        final Person.Id id = Person.Id.from(mapping.personId());
        if (person(id).isEmpty()) {
            errors.add(where + "no person " + mapping.personId());
        } else if (!isMember(mapping.orgId(), id)) {
            errors.add(where + mapping.personId() + " is not a member of " + byId.get(mapping.orgId()).getName());
        }
    }

    // ------------------------------------------------------------------ cleanup

    /**
     * Deletes every old org-scoped row of these organizations. Refused, with every blocker named, while any holder
     * of an old row holds neither {@code editor} nor {@code webdev} there and the mapping does not mark them
     * {@code none}: deleting the row would take their access away with nothing in its place.
     */
    Outcome cleanup(final String mappingCsv, final boolean dryRun) {
        final List<String> errors = new ArrayList<>();
        final Set<String> none = new HashSet<>();
        parseMappings(mappingCsv, errors).stream().filter(mapping -> !mapping.grants())
                .forEach(mapping -> none.add(mapping.key()));
        final List<Organization> all = orgs.get();
        for (final Holder holder : holders(all)) {
            if (!migrated(holder) && !none.contains(holder.orgId() + " " + holder.personId().getValue())) {
                errors.add(holder.org().getName() + " (" + holder.orgId() + "): " + holder.personId().getValue()
                        + " (" + personName(holder.personId()) + ") holds " + String.join("+", holder.oldBases())
                        + " but neither editor nor webdev, and the mapping does not mark them none");
            }
        }
        if (!errors.isEmpty()) {
            return refused(errors);
        }
        final List<String> lines = new ArrayList<>();
        int failed = 0;
        int rows = 0;
        for (final Organization org : all) {
            for (final String base : OLD_BASES) {
                if (oldRow(org, base).isPresent()) {
                    rows++;
                    failed += delete(org, base, dryRun, lines);
                }
            }
        }
        lines.add((dryRun ? "Dry run: nothing deleted. " : "") + rows + " old org row(s); " + failed
                + " delete(s) failed.");
        return new Outcome(lines, failed > 0 ? 3 : 0);
    }

    private boolean migrated(final Holder holder) {
        return privileges.check(PrivilegeCommands.EDITOR, holder.orgId(), holder.personId())
                || privileges.check(PrivilegeCommands.WEBDEV, holder.orgId(), holder.personId());
    }

    private int delete(final Organization org, final String base, final boolean dryRun, final List<String> lines) {
        final String what = base + " in " + org.getName() + " (" + org.getId().getValue() + ")";
        if (dryRun) {
            lines.add("would delete " + what);
            return 0;
        }
        // scopeOf again, right at the delete: a blank scope here would delete the GLOBAL row.
        final boolean deleted = privileges.deletePrivilege(base, scopeOf(org));
        lines.add((deleted ? "deleted " : "FAILED to delete ") + what);
        return deleted ? 0 : 1;
    }

    // ------------------------------------------------------------------ CSV

    /**
     * The mapping rows, with every problem the text alone shows added to {@code errors}: a missing column, a blank
     * id, an unknown {@code proposed} or {@code jsWebDev} value, the same person twice in one organization. Blank
     * lines are skipped; columns are found by header name, so the owner may reorder or add columns.
     */
    static List<Mapping> parseMappings(final String csv, final List<String> errors) {
        final List<List<String>> records = LedgerCsv.parse(csv);
        final Map<String, Integer> columns = columns(records, List.of("orgId", "personId", "proposed", "jsWebDev"),
                "mapping", errors);
        final List<Mapping> mappings = new ArrayList<>();
        if (columns == null) {
            return mappings;
        }
        final Set<String> seen = new HashSet<>();
        for (int i = 1; i < records.size(); i++) {
            final List<String> record = records.get(i);
            if (blank(record)) {
                continue;
            }
            final Mapping mapping = new Mapping(i + 1, cell(record, columns, "orgId"),
                    cell(record, columns, "personId"),
                    cell(record, columns, "proposed").toLowerCase(Locale.ROOT),
                    YES.equalsIgnoreCase(cell(record, columns, "jsWebDev")));
            final String where = "mapping line " + mapping.line() + ": ";
            if (mapping.orgId().isEmpty() || mapping.personId().isEmpty()) {
                errors.add(where + "orgId and personId are required");
            } else if (!seen.add(mapping.key())) {
                errors.add(where + "the same person in the same organization again");
            }
            if (!PROPOSALS.contains(mapping.proposed())) {
                errors.add(where + "proposed must be one of " + PROPOSALS + ", not '" + mapping.proposed() + "'");
            }
            final String js = cell(record, columns, "jsWebDev");
            if (!js.isEmpty() && !YES.equalsIgnoreCase(js)) {
                errors.add(where + "jsWebDev must be blank or yes, not '" + js + "'");
            }
            mappings.add(mapping);
        }
        return mappings;
    }

    /**
     * The allow-list rows. Each list may name only bases an allow-list can hold today (so a leftover old base is
     * refused), and the stored list must still be the one the plan read, or already the proposed one: a list a
     * site administrator changed since the plan is refused rather than overwritten.
     */
    private List<AllowList> parseAllowLists(final String csv, final Map<String, Organization> byId,
            final List<String> errors) {
        final List<List<String>> records = LedgerCsv.parse(csv);
        final Map<String, Integer> columns = columns(records, List.of("orgId", "currentList", "proposedList"),
                "allow-list", errors);
        final List<AllowList> lists = new ArrayList<>();
        if (columns == null) {
            return lists;
        }
        final List<String> known = orgCommands.allGrantableBases();
        for (int i = 1; i < records.size(); i++) {
            final List<String> record = records.get(i);
            if (blank(record)) {
                continue;
            }
            final AllowList list = new AllowList(i + 1, cell(record, columns, "orgId"),
                    bases(cell(record, columns, "currentList")), bases(cell(record, columns, "proposedList")));
            final String where = "allow-list line " + list.line() + ": ";
            final Organization org = byId.get(list.orgId());
            final List<String> unknown = list.proposed().stream().filter(base -> !known.contains(base)).toList();
            if (org == null) {
                errors.add(where + "no organization " + list.orgId());
            } else if (!unknown.isEmpty()) {
                errors.add(where + "not a grantable privilege: " + String.join(", ", unknown));
            } else if (!list.current().equals(org.getGrantablePrivileges())
                    && !list.proposed().equals(org.getGrantablePrivileges())) {
                errors.add(where + org.getName() + "'s allow-list changed since the plan: it is now "
                        + org.getGrantablePrivileges());
            } else {
                lists.add(list);
            }
        }
        return lists;
    }

    /** Header name to column index; null (with an error) when a required column is missing or the file is empty. */
    private static Map<String, Integer> columns(final List<List<String>> records, final List<String> required,
            final String file, final List<String> errors) {
        if (records.isEmpty()) {
            errors.add("The " + file + " CSV is empty.");
            return null;
        }
        final Map<String, Integer> columns = new HashMap<>();
        final List<String> header = records.get(0);
        for (int i = 0; i < header.size(); i++) {
            columns.put(header.get(i).strip(), i);
        }
        final List<String> missing = required.stream().filter(name -> !columns.containsKey(name)).toList();
        if (!missing.isEmpty()) {
            errors.add("The " + file + " CSV has no column " + String.join(", ", missing) + ".");
            return null;
        }
        return columns;
    }

    private static String cell(final List<String> record, final Map<String, Integer> columns, final String name) {
        final int index = columns.get(name);
        return index < record.size() ? record.get(index).strip() : "";
    }

    private static boolean blank(final List<String> record) {
        return record.stream().allMatch(String::isBlank);
    }

    private static List<String> bases(final String cell) {
        return Arrays.stream(cell.split(LIST_SEPARATORS)).filter(base -> !base.isBlank()).toList();
    }
}
