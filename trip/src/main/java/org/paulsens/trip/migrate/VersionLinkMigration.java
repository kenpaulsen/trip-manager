package org.paulsens.trip.migrate;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.paulsens.trip.content.PageVersions;
import org.paulsens.trip.dynamo.RawRows;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentRecord;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.translate.PageTranslation;

/**
 * The one-time backfill that links the language-version rows written before automatic translation linked them
 * ({@code docs/migrations/version-links.md}): each such row gets the three fields a translation would have given it
 * ({@code sourceId}, {@code sourceHash}, {@code machineHash}), so the page offers its per-section updates.
 *
 * <p>Which row was made from which is not decided here: the owner's mapping file says, built by the account's own
 * script from the ids its translation scripts gave each row. This class only checks each pair against the rows as
 * they are, and refuses any pair the app would not honor or that a link would harm:
 * <ul>
 *   <li>a row already linked, a source that is gone, or one not under the same page's own key
 *       ({@link PageVersions#baseOf}): the app follows no other;</li>
 *   <li>a row whose template is not its source's (a row on a translated template): an update copies the source's
 *       template onto the row, which would put the original's template on the version;</li>
 *   <li>a source another row of the same version claims already, or a version that already follows another one
 *       of its page's versions;</li>
 *   <li>a source whose stored text moved since the mapping was made, and a row the mapping cannot say the words
 *       of.</li>
 * </ul>
 *
 * <p>The source hash is the source's as it is now when the mapping says the source is still the text that was
 * translated (so the row reads up to date), else {@link #SOURCE_CHANGED}, which no real hash equals (so the row
 * reads "the original changed"). Never null: a linked row with no source hash means a translation kept a field. The
 * machine hash is over the row as the script wrote it, with the fields the app itself hashes the row with
 * ({@code PageTranslateCommands.fieldsOf}), so an untouched row reads as the machine's words and an edited one as
 * corrected by hand.
 *
 * <p>A row is written as text ({@code dynamo.RawRows}): only the three fields are added to its {@code current}, no
 * version, date or history changes, and only while it is still the text that was planned ({@link #apply}).
 */
public final class VersionLinkMigration {

    /** The source hash of a row whose source changed since it was translated: never a real hash (16 hex). */
    public static final String SOURCE_CHANGED = "backfill-source-changed";
    /** The one table this migration reads and writes. */
    static final String TABLE = RawRows.CONTENT_ROWS;
    /** The advice after an apply that did not finish a version: it converges, rows already linked are LINKED_BEFORE. */
    static final String PLAN_AGAIN = "run plan again, then apply (its rows already linked read LINKED_BEFORE and the"
            + " rest are linked; plan.txt names any row that holds the version back)";
    /** The advice after a rollback that did not finish a version: rows already unlinked are passed over. */
    static final String ROLL_BACK_AGAIN = "run the rollback again with the same report(s), or plan and apply again"
            + " to link it whole";

    private static final String CURRENT = "current";

    private final ObjectMapper mapper;
    private final Function<ContentInstance, List<Placeholder>> fields;

    /**
     * @param fields the translatable fields of a row as the app resolves them ({@code PageTranslateCommands::fieldsOf})
     */
    public VersionLinkMigration(final ObjectMapper mapper, final Function<ContentInstance, List<Placeholder>> fields) {
        this.mapper = mapper;
        this.fields = fields;
    }

    /** What a plan says of one row. Only the first two write. */
    public enum Verdict {
        LINK_CURRENT, LINK_CHANGED, SKIP_NO_MAPPING, SKIP_VERSION_MISSING, SKIP_UNREADABLE, SKIP_ALREADY_LINKED,
        SKIP_VERSION_NOT_ON_PAGE, SKIP_SOURCE_MISSING, SKIP_SOURCE_MOVED, SKIP_SOURCE_NOT_ON_PAGE,
        SKIP_TEMPLATE_DIFFERS, SKIP_FOLLOWS_OTHER_VERSION, SKIP_SOURCE_CLAIMED, SKIP_WRITTEN_UNKNOWN,
        /** A row that could be linked, in a version where another row cannot: every row of a version or none. */
        SKIP_VERSION_PARTLY_UNLINKABLE,
        /** The row holds a link to its mapped source already (an earlier apply): nothing to write, nothing held. */
        LINKED_BEFORE;

        /** Whether a row with this verdict is written. */
        public boolean links() {
            return this == LINK_CURRENT || this == LINK_CHANGED;
        }

        /** Whether a row with this verdict is part of a version linked whole (written now, or before). */
        public boolean whole() {
            return links() || this == LINKED_BEFORE;
        }
    }

    /** The title and values a script wrote into a version row. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Written(String title, Map<String, String> values) {
    }

    /** One version row of the mapping file and the source it was made from. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Entry(String versionId, String sourceId, String lang, String versionKey, String sourceKey,
            boolean sourceUnchanged, String sourceSha, Written written, String writtenFrom, boolean stampMismatch) {
    }

    /** A row under a version of a mapped page that the mapping names no source for. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Unmapped(String versionId, String versionKey, String section) {
    }

    /** The owner's mapping file. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Mapping(List<Entry> entries, List<Unmapped> unmapped) {
        public Mapping {
            entries = entries == null ? List.of() : entries;
            unmapped = unmapped == null ? List.of() : unmapped;
        }
    }

    /**
     * One row of a plan.
     *
     * @param versionSha the SHA-256 of the row's stored text as planned; apply writes it only while it still is
     * @param sourceSha  the same of its source
     * @param respelled  the row's stored JSON comes back spelled differently (the same data) once rewritten
     * @param noFields   the row's template resolves to no translatable field, so its machine hash is its title's
     * @param corrected  once linked, the row reads as corrected by hand: its words now are not the script's
     * @param reason     for {@link Verdict#SKIP_VERSION_PARTLY_UNLINKABLE}, the row of the version that cannot be
     *                   linked and why; null otherwise
     */
    public record Planned(String versionId, String versionKey, String sourceId, Verdict verdict, String templateId,
            String versionSha, String sourceSha, String sourceHash, String machineHash, String writtenFrom,
            boolean stampMismatch, boolean respelled, boolean noFields, boolean corrected, String reason) {
    }

    /** Every row of the mapping and the mapping's unmapped ones, each with its verdict, and the counts. */
    public record Plan(Map<Verdict, Integer> counts, List<Planned> rows) {
    }

    /** One row written (or that would be): its version, and its stored text before and after. */
    public record Applied(String versionId, String versionKey, String before, String after) {
    }

    /**
     * How an apply or a rollback went.
     *
     * @param done    the rows written, or in a dry run the rows that would be
     * @param refused each row left alone, with why (changed since it was planned or applied, or refused by the store)
     */
    public record Outcome(List<Applied> done, List<String> refused) {
    }

    /**
     * Called with each row just BEFORE it is written, so the caller's report names a row whose write lands but whose
     * answer is lost, or a run killed mid-write: a rollback reads that report and nothing else.
     */
    public interface Progress {
        void beforeWrite(Applied applied);
    }

    // ------------------------------------------------------------------ plan

    /** The plan for {@code mapping} over the content table's stored rows ({@code stored}: row id to its text). */
    public Plan plan(final Mapping mapping, final Map<String, String> stored) {
        final Map<String, ContentInstance> rows = parsed(stored);
        final Map<String, List<ContentInstance>> bySection = bySection(rows);
        final Map<String, List<Entry>> byVersion = new LinkedHashMap<>();
        mapping.entries().forEach(entry -> byVersion.computeIfAbsent(entry.versionKey(), key -> new ArrayList<>())
                .add(entry));
        final Set<String> unmapped = new HashSet<>();
        mapping.unmapped().forEach(row -> unmapped.add(row.versionId()));
        final List<Planned> planned = new ArrayList<>();
        for (final Map.Entry<String, List<Entry>> version : byVersion.entrySet()) {
            planned.addAll(wholeOrNothing(version.getKey(), version.getValue(),
                    planVersion(version.getKey(), version.getValue(), stored, rows, bySection), unmapped,
                    tree(version.getKey(), bySection)));
        }
        mapping.unmapped().forEach(row -> planned.add(skipped(row.versionId(), row.versionKey(), null,
                Verdict.SKIP_NO_MAPPING)));
        final Map<Verdict, Integer> counts = new EnumMap<>(Verdict.class);
        planned.forEach(row -> counts.merge(row.verdict(), 1, Integer::sum));
        return new Plan(counts, planned);
    }

    /** One version's entries, in its page order: a source goes to the first row that claims it. */
    private List<Planned> planVersion(final String versionKey, final List<Entry> entries,
            final Map<String, String> stored, final Map<String, ContentInstance> rows,
            final Map<String, List<ContentInstance>> bySection) {
        final List<ContentInstance> tree = tree(versionKey, bySection);
        final Map<String, Integer> order = new HashMap<>();
        tree.forEach(row -> order.put(row.getId(), order.size()));
        final Set<String> claimed = new HashSet<>();
        boolean followsOther = false;
        for (final ContentInstance row : tree) {
            if (row.getSourceId() != null) {
                claimed.add(row.getSourceId());
                final ContentInstance source = rows.get(row.getSourceId());
                followsOther |= source != null
                        && !PageVersions.baseOf(versionKey).equals(pageKeyOf(source, rows));
            }
        }
        final List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparingInt(entry -> order.getOrDefault(entry.versionId(), Integer.MAX_VALUE)));
        final List<Planned> planned = new ArrayList<>();
        for (final Entry entry : sorted) {
            final Planned row = judge(entry, stored, rows, claimed, followsOther);
            if (row.verdict().links()) {
                claimed.add(entry.sourceId());
            }
            planned.add(row);
        }
        return planned;
    }

    /**
     * Every row of a version is linked or none is (owner, 2026-12-26). A version linked in part follows its page, and
     * the original's section whose copy stays unlinked then reads as missing there and offers "Add and translate",
     * which would add a second copy of it (on a translated template, the original's template). So one row that
     * cannot be linked, for any reason, holds back the whole version, as does a row the mapping does not name or one
     * already linked.
     */
    private static List<Planned> wholeOrNothing(final String versionKey, final List<Entry> entries,
            final List<Planned> planned, final Set<String> unmapped, final List<ContentInstance> tree) {
        final String cause = holdBack(entries, planned, unmapped, tree);
        if (cause == null) {
            return planned;
        }
        return planned.stream().map(row -> row.verdict().whole()
                ? skipped(row.versionId(), versionKey, row.sourceId(), Verdict.SKIP_VERSION_PARTLY_UNLINKABLE, cause)
                : row).toList();
    }

    /** The first row of a version that keeps it from being linked whole, and why; null when there is none. */
    private static String holdBack(final List<Entry> entries, final List<Planned> planned, final Set<String> unmapped,
            final List<ContentInstance> tree) {
        final Planned skippedRow = planned.stream().filter(row -> !row.verdict().whole()).findFirst().orElse(null);
        if (skippedRow != null) {
            return "row " + skippedRow.versionId() + ": " + skippedRow.verdict();
        }
        final Set<String> mapped = new HashSet<>();
        entries.forEach(entry -> mapped.add(entry.versionId()));
        for (final ContentInstance row : tree) {
            if (unmapped.contains(row.getId()) || !mapped.contains(row.getId())) {
                return "row " + row.getId() + ": " + Verdict.SKIP_NO_MAPPING;
            }
        }
        return null;
    }

    private Planned judge(final Entry entry, final Map<String, String> stored, final Map<String, ContentInstance> rows,
            final Set<String> claimed, final boolean followsOther) {
        final Verdict refusal = refusal(entry, stored, rows, claimed, followsOther);
        if (refusal == Verdict.LINKED_BEFORE) {
            return new Planned(entry.versionId(), entry.versionKey(), entry.sourceId(), refusal,
                    rows.get(entry.versionId()).getTemplateId(), LedgerData.sha256(stored.get(entry.versionId())),
                    null, null, null, null, false, false, false, false, null);
        }
        if (refusal != null) {
            return skipped(entry.versionId(), entry.versionKey(), entry.sourceId(), refusal);
        }
        final ContentInstance version = rows.get(entry.versionId());
        final ContentInstance source = rows.get(entry.sourceId());
        final List<Placeholder> hashed = fields.apply(version);
        final ContentInstance asWritten = version.copy();
        asWritten.setTitle(entry.written().title());
        asWritten.setValues(entry.written().values() == null ? new HashMap<>()
                : new HashMap<>(entry.written().values()));
        final String text = stored.get(entry.versionId());
        final String machineHash = PageTranslation.wordsHash(asWritten, hashed);
        // The app's own test, on the row as it is now with the hash it would carry.
        final ContentInstance linked = version.copy();
        linked.setMachineHash(machineHash);
        return new Planned(entry.versionId(), entry.versionKey(), entry.sourceId(),
                entry.sourceUnchanged() ? Verdict.LINK_CURRENT : Verdict.LINK_CHANGED, version.getTemplateId(),
                LedgerData.sha256(text), entry.sourceSha(),
                entry.sourceUnchanged() ? PageTranslation.sourceHash(source) : SOURCE_CHANGED, machineHash,
                entry.writtenFrom(), entry.stampMismatch(), respelled(text), hashed.isEmpty(),
                PageTranslation.correctedByHand(linked, hashed), null);
    }

    /** Why this pair must not be linked; null when it may. In the order the doc's verdict table gives. */
    private static Verdict refusal(final Entry entry, final Map<String, String> stored,
            final Map<String, ContentInstance> rows, final Set<String> claimed, final boolean followsOther) {
        final ContentInstance version = rows.get(entry.versionId());
        final ContentInstance source = rows.get(entry.sourceId());
        final String base = PageVersions.baseOf(entry.versionKey());
        final Verdict verdict;
        if (!stored.containsKey(entry.versionId())) {
            verdict = Verdict.SKIP_VERSION_MISSING;
        } else if (version == null || stored.containsKey(entry.sourceId()) && source == null) {
            verdict = Verdict.SKIP_UNREADABLE;
        } else if (isLinked(version)) {
            // A row an earlier apply linked to this very source counts as done, so a version an interrupted apply
            // left linked in part is finished by planning again; any other link holds the version back.
            verdict = entry.sourceId().equals(version.getSourceId()) ? Verdict.LINKED_BEFORE
                    : Verdict.SKIP_ALREADY_LINKED;
        } else if (!PageVersions.isPageKey(entry.versionKey())
                || !entry.versionKey().equals(pageKeyOf(version, rows))) {
            verdict = Verdict.SKIP_VERSION_NOT_ON_PAGE;
        } else if (source == null) {
            verdict = Verdict.SKIP_SOURCE_MISSING;
        } else if (!LedgerData.sha256(stored.get(entry.sourceId())).equals(entry.sourceSha())) {
            verdict = Verdict.SKIP_SOURCE_MOVED;
        } else if (base.equals(entry.versionKey()) || !base.equals(pageKeyOf(source, rows))) {
            verdict = Verdict.SKIP_SOURCE_NOT_ON_PAGE;
        } else if (!Objects.equals(version.getTemplateId(), source.getTemplateId())) {
            verdict = Verdict.SKIP_TEMPLATE_DIFFERS;
        } else if (followsOther) {
            verdict = Verdict.SKIP_FOLLOWS_OTHER_VERSION;
        } else if (claimed.contains(entry.sourceId())) {
            verdict = Verdict.SKIP_SOURCE_CLAIMED;
        } else if (entry.written() == null) {
            verdict = Verdict.SKIP_WRITTEN_UNKNOWN;
        } else {
            verdict = null;
        }
        return verdict;
    }

    private static boolean isLinked(final ContentInstance row) {
        return row.getSourceId() != null || row.getSourceHash() != null || row.getMachineHash() != null;
    }

    private static Planned skipped(final String versionId, final String versionKey, final String sourceId,
            final Verdict verdict) {
        return skipped(versionId, versionKey, sourceId, verdict, null);
    }

    private static Planned skipped(final String versionId, final String versionKey, final String sourceId,
            final Verdict verdict, final String reason) {
        return new Planned(versionId, versionKey, sourceId, verdict, null, null, null, null, null, null, false, false,
                false, false, reason);
    }

    /** A key's rows in page order, each section followed by its group's items (as the app's states read them). */
    private static List<ContentInstance> tree(final String key, final Map<String, List<ContentInstance>> bySection) {
        final List<ContentInstance> rows = new ArrayList<>();
        for (final ContentInstance row : sortedIn(key, bySection)) {
            rows.add(row);
            rows.addAll(sortedIn(row.getId(), bySection));
        }
        return rows;
    }

    private static List<ContentInstance> sortedIn(final String section,
            final Map<String, List<ContentInstance>> bySection) {
        return bySection.getOrDefault(section, List.of()).stream().sorted(ContentInstance.PAGE_ORDER).toList();
    }

    /** The page key a row belongs to: its section, or its group's; null for neither. */
    private static String pageKeyOf(final ContentInstance row, final Map<String, ContentInstance> rows) {
        if (PageVersions.isPageKey(row.getSection())) {
            return row.getSection();
        }
        final ContentInstance group = rows.get(row.getSection());
        return group != null && PageVersions.isPageKey(group.getSection()) ? group.getSection() : null;
    }

    private static Map<String, List<ContentInstance>> bySection(final Map<String, ContentInstance> rows) {
        final Map<String, List<ContentInstance>> bySection = new HashMap<>();
        rows.values().forEach(row -> bySection.computeIfAbsent(row.getSection(), key -> new ArrayList<>()).add(row));
        return bySection;
    }

    /** Each stored row's current version as the app reads it; a row that does not read is left out. */
    private Map<String, ContentInstance> parsed(final Map<String, String> stored) {
        final Map<String, ContentInstance> rows = new HashMap<>();
        for (final Map.Entry<String, String> row : stored.entrySet()) {
            final ContentInstance current = current(row.getValue());
            if (current != null) {
                rows.put(row.getKey(), current);
            }
        }
        return rows;
    }

    private ContentInstance current(final String text) {
        try {
            final ContentRecord record = mapper.readValue(text, ContentRecord.class);
            return record.getCurrent();
        } catch (final JsonProcessingException | IllegalArgumentException ex) {
            return null;
        }
    }

    private boolean respelled(final String text) {
        try {
            return !mapper.writeValueAsString(mapper.readTree(text)).equals(text);
        } catch (final JsonProcessingException ex) {
            return true;
        }
    }

    // ------------------------------------------------------------------ apply and rollback

    /**
     * Writes each planned version whole, or none of it: with {@code write} false, only says what it would write. The
     * rows are read fresh here, never taken from the plan. Before any row of a version is written, every row of it is
     * checked: still the text that was planned, its source too, and no row in the version that the plan did not
     * judge. A version that fails a check is refused whole. A row refused by the store part way puts back the rows of
     * its version already written, so a version is never left linked in part (a version linked in part offers "Add
     * and translate" for the sections it already has).
     */
    public Outcome apply(final Plan plan, final HtmlCleanMigration.Rows rows, final boolean write,
            final Progress progress) {
        final Map<String, String> stored = rows.read(TABLE);
        final Map<String, List<ContentInstance>> bySection = bySection(parsed(stored));
        final List<Applied> done = new ArrayList<>();
        final List<String> refused = new ArrayList<>();
        for (final Map.Entry<String, List<Planned>> version : byVersion(plan.rows()).entrySet()) {
            final String problem = applyProblem(version.getKey(), version.getValue(), stored, bySection);
            if (problem != null) {
                refused.add("version " + version.getKey() + ": " + problem + "; nothing of it written");
                continue;
            }
            final List<Applied> changes = version.getValue().stream().filter(row -> row.verdict().links())
                    .map(row -> new Applied(row.versionId(), version.getKey(), stored.get(row.versionId()),
                            linked(stored.get(row.versionId()), row))).toList();
            writeWhole(version.getKey(), changes, rows, write, progress, done, refused, PLAN_AGAIN);
        }
        return new Outcome(done, refused);
    }

    /** The rows of a plan that belong to a version linked whole, by version, in plan order. */
    private static Map<String, List<Planned>> byVersion(final List<Planned> planned) {
        final Map<String, List<Planned>> byVersion = new LinkedHashMap<>();
        planned.stream().filter(row -> row.verdict().whole())
                .forEach(row -> byVersion.computeIfAbsent(row.versionKey(), key -> new ArrayList<>()).add(row));
        return byVersion;
    }

    /** Why a planned version may not be written now; null when every row of it is as planned. */
    private static String applyProblem(final String versionKey, final List<Planned> planned,
            final Map<String, String> stored, final Map<String, List<ContentInstance>> bySection) {
        final Set<String> judged = new HashSet<>();
        for (final Planned row : planned) {
            judged.add(row.versionId());
            final String text = stored.get(row.versionId());
            if (text == null || !LedgerData.sha256(text).equals(row.versionSha())) {
                return "row " + row.versionId() + " changed or went since the plan";
            }
            final String source = stored.get(row.sourceId());
            if (row.verdict().links() && (source == null || !LedgerData.sha256(source).equals(row.sourceSha()))) {
                return "the source " + row.sourceId() + " of row " + row.versionId()
                        + " changed or went since the plan";
            }
        }
        return tree(versionKey, bySection).stream().map(ContentInstance::getId).filter(id -> !judged.contains(id))
                .findFirst().map(id -> "row " + id + " was added since the plan").orElse(null);
    }

    /**
     * Takes the three fields out again, version by version, from one or more reports (an interrupted apply finished
     * by a second one leaves two: pass both). A version is unlinked only when every linked row of it (its whole tree,
     * not only the rows the reports name) is still exactly what a report wrote; a row the reports name that is
     * already as it was before (recorded, then refused or put back) is passed over. Otherwise the version is left as
     * it is and listed, saying whether it is linked whole or in part. With {@code write} false, only says what it
     * would do.
     */
    public Outcome rollback(final List<Applied> applied, final HtmlCleanMigration.Rows rows, final boolean write,
            final Progress progress) {
        final Map<String, String> stored = rows.read(TABLE);
        final Map<String, ContentInstance> parsed = parsed(stored);
        final Map<String, List<ContentInstance>> bySection = bySection(parsed);
        final Map<String, Map<String, List<Applied>>> byVersion = new LinkedHashMap<>();
        applied.forEach(row -> byVersion.computeIfAbsent(row.versionKey(), key -> new LinkedHashMap<>())
                .computeIfAbsent(row.versionId(), key -> new ArrayList<>()).add(row));
        final List<Applied> done = new ArrayList<>();
        final List<String> refused = new ArrayList<>();
        for (final Map.Entry<String, Map<String, List<Applied>>> version : byVersion.entrySet()) {
            final List<ContentInstance> tree = tree(version.getKey(), bySection);
            final List<Applied> changes = new ArrayList<>();
            String held = null;
            for (final ContentInstance row : tree) {
                final String text = stored.get(row.getId());
                final Applied ours = version.getValue().getOrDefault(row.getId(), List.of()).stream()
                        .filter(pair -> pair.after().equals(text)).findFirst().orElse(null);
                if (ours != null) {
                    changes.add(new Applied(ours.versionId(), ours.versionKey(), ours.after(), ours.before()));
                } else if (isLinked(row) && held == null) {
                    held = "row " + row.getId() + " is linked, and not as these reports wrote it";
                }
            }
            if (held != null) {
                refused.add("version " + version.getKey() + ": " + held + "; nothing of it rolled back, the version"
                        + " is " + (tree.stream().allMatch(VersionLinkMigration::isLinked) ? "linked whole"
                        : "linked in part: " + PLAN_AGAIN));
                continue;
            }
            writeWhole(version.getKey(), changes, rows, write, progress, done, refused, ROLL_BACK_AGAIN);
        }
        return new Outcome(done, refused);
    }

    /**
     * Writes one version's changes ({@code before} to {@code after} each), recording each before its write, and
     * leaves the version whole: all of the changes in place, or none of them. Every way a write can end is handled
     * (the outcome table of {@code docs/migrations/version-links.md}): a refusal or a failure puts back the rows
     * written before it, and tries the failing row's own put-back too (conditional, so harmless when it did not land,
     * and it undoes a write that landed but whose answer was lost). Each put-back is attempted whatever the others
     * do. Then the table is read again and the version's real state reported, naming the version with the advice that
     * finishes it whenever any change is still in place or the state cannot be read. A failure (not a refusal) is
     * thrown on with that report: the run stops.
     */
    private static void writeWhole(final String versionKey, final List<Applied> changes,
            final HtmlCleanMigration.Rows rows, final boolean write, final Progress progress, final List<Applied> done,
            final List<String> refused, final String advice) {
        if (!write) {
            done.addAll(changes);
            return;
        }
        final List<Applied> written = new ArrayList<>();
        for (final Applied change : changes) {
            RuntimeException failure = null;
            boolean recorded = false;
            boolean replaced = false;
            try {
                progress.beforeWrite(change);
                recorded = true;
                replaced = rows.replace(TABLE, change.versionId(), change.before(), change.after());
            } catch (final RuntimeException ex) {
                failure = ex;
            }
            if (failure == null && replaced) {
                written.add(change);
                continue;
            }
            // Refused or failed: undo the failing row too (it may have landed with its answer lost), then the rest.
            final List<Applied> undo = new ArrayList<>(written);
            if (recorded) {
                undo.add(change);
            }
            final List<String> putBackErrors = putBack(undo, rows);
            final String why = failure == null
                    ? "row " + change.versionId() + " was refused by the store (saved by someone meanwhile, or this"
                            + " run's own write landed and its answer was lost)"
                    : "the " + (recorded ? "write" : "report entry") + " of row " + change.versionId() + " failed ("
                            + failure.getMessage() + ")";
            final String report = "version " + versionKey + ": " + why + "; " + stateAfter(changes, rows, advice)
                    + (putBackErrors.isEmpty() ? "" : " [" + String.join("; ", putBackErrors) + "]");
            if (failure != null) {
                throw new IllegalStateException(report, failure);
            }
            refused.add(report);
            return;
        }
        done.addAll(written);
    }

    /**
     * Puts back each change ({@code after} to {@code before}), newest first; every one is tried, whatever the others
     * do. Whether a put-back landed is then read from the table ({@link #stateAfter}), not taken from its answer;
     * what is returned is only each one that threw, for the report.
     */
    private static List<String> putBack(final List<Applied> written, final HtmlCleanMigration.Rows rows) {
        final List<String> errors = new ArrayList<>();
        for (int i = written.size() - 1; i >= 0; i--) {
            final Applied row = written.get(i);
            try {
                rows.replace(TABLE, row.versionId(), row.after(), row.before());
            } catch (final RuntimeException ex) {
                errors.add("the put-back of row " + row.versionId() + " failed: " + ex.getMessage());
            }
        }
        return errors;
    }

    /**
     * The version's state after a put-back, as the table holds it: whole (none of the changes in place), or the rows
     * still changed and the advice that finishes it. A put-back's answer can be lost like any write's, so the state
     * is read, never inferred from the answers.
     */
    private static String stateAfter(final List<Applied> changes, final HtmlCleanMigration.Rows rows,
            final String advice) {
        final Map<String, String> now;
        try {
            now = rows.read(TABLE);
        } catch (final RuntimeException ex) {
            return "its state could not be read back (" + ex.getMessage() + "), so it may be in part: " + advice;
        }
        final List<String> inPlace = changes.stream().filter(change -> !change.before().equals(
                now.get(change.versionId()))).map(Applied::versionId).toList();
        return inPlace.isEmpty() ? "nothing of it was left changed (" + advice + ")"
                : "the version is in part, row(s) " + String.join(", ", inPlace) + " not as before: " + advice;
    }

    /** The row's stored text with the three link fields added to its current version, and nothing else changed. */
    String linked(final String before, final Planned row) {
        try {
            final JsonNode root = mapper.readTree(before);
            final ObjectNode current = (ObjectNode) root.get(CURRENT);
            current.put("sourceId", row.sourceId());
            current.put("sourceHash", row.sourceHash());
            current.put("machineHash", row.machineHash());
            return mapper.writeValueAsString(root);
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException("Row " + row.versionId() + " no longer reads as JSON", ex);
        }
    }
}
