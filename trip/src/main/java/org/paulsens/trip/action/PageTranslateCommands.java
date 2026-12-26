package org.paulsens.trip.action;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.Clock;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.PageVersions;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentRecord;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.translate.PageTranslation;
import org.paulsens.trip.translate.PageTranslator;
import org.paulsens.trip.translate.TextKind;
import org.paulsens.trip.translate.TranslatableFields;
import org.paulsens.trip.translate.TranslationException;
import org.paulsens.trip.translate.TranslationItem;
import org.paulsens.trip.translate.TranslationRequest;
import org.paulsens.trip.translate.TranslatorRuntime;
import org.paulsens.trip.util.TripThreads;

/**
 * A page's automatic translation, exposed to pages as {@code #{pageTranslate}} (owner decisions of 2026-12-15,
 * {@code docs/i18n.md}, "Automatic translation"): one click on an empty language version copies the page's own
 * version, sections, groups, settings and all, with every human-readable text translated; afterwards each section
 * the original has changed since offers an update, and each one new in the original offers "Add and translate".
 *
 * <p>Every command checks in the REQUEST (the content gate {@code ContentCommands.mayEdit} on the version, the
 * {@code translate.enabled} switch, a configured engine, the version's claim, the month's allowance), then runs as
 * one background job ({@link TripThreads#startAs}, so its audit lines name the editor). The job translates the
 * top-level sections in parallel, keeps everything in memory, and writes the rows in one short pass at the end, so
 * readers never see half a translation. Its progress lives in the shared cache, where the page's poll reads it
 * ({@link #job}).
 *
 * <p>A failed engine call never passes for a translation: a whole-page translation then writes nothing (and gives
 * the month's allowance back), an update leaves its row as it was, and a field that got no usable answer keeps
 * what it held and leaves its row offered for an update. Everything a command writes from is read uncached. A row
 * whose write fails is named, not hidden behind "failed": the rows written before it stay, the job is done with that
 * row not saved, and a job whose writes failed before any row was stored fails and gives the allowance back. A
 * new section goes where the page previewed it ({@link #placeMissing}), and the section around it is renumbered.
 *
 * <p>Any direction (owner, 2026-12-15): the target is any empty version whose language is known, the page's own
 * included, and the source any other written version of the SAME page ({@link #defaultSource}: the page's own when
 * written, else the only written one, else the editor chooses). The source is checked in the request, never trusted
 * from the page, so nothing crosses a page or an organization. Updates flow one way: a version follows the one it
 * was made from ({@link #sourceOf}), never the reverse.
 */
@Slf4j
@Named("pageTranslate")
@ApplicationScoped
public class PageTranslateCommands {

    /** How long a running job's progress lives without a step: a job on a server that died stops showing. */
    static final Duration RUNNING_TTL = Duration.ofMinutes(10);
    /** How long a version's claim holds at most: past any real job, so a server that died frees it. */
    static final Duration LOCK_TTL = Duration.ofMinutes(30);
    /** How long a finished job's state stays for the page to show. */
    static final Duration DONE_TTL = Duration.ofMinutes(15);
    /** How long a month's allowance counter is kept: past the month, so its last day still counts. */
    static final Duration COUNTER_TTL = Duration.ofDays(40);
    /** How many engine calls are out at once. */
    static final int PARALLEL = 4;
    /** About how many characters one engine call carries: a long group goes in several. */
    static final int BATCH_CHARS = 8_000;
    /** The allowance bucket of a page no organization owns (the shared and marketing pages). */
    static final String SHARED_BUCKET = "shared";
    /** The allowance bucket every page counts against too. */
    static final String SITE_BUCKET = "site";
    /** {@link Kept#field} for a section the engine could not translate at all. */
    public static final String WHOLE_SECTION = "*";
    private static final String MENU_TITLE_KEY = "menu|title";
    private static final String STATES_MEMO = "pageTranslate.states:";
    private static final String SOURCE_MEMO = "pageTranslate.source:";
    private static final String PLACED_MEMO = "pageTranslate.placed:";
    private static final String JOB_MEMO = "pageTranslate.job:";
    private static final String WORDS_MEMO = "pageTranslate.words:";
    private static final String OFFERED_MEMO = "pageTranslate.offered:";
    /** {@link #placedMissing}'s key for the sections that go after the version's last one. */
    private static final String AT_END = "";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** How a version's section stands against its source. */
    public enum State {
        CURRENT, ORIGINAL_CHANGED, ORIGINAL_REMOVED
    }

    /** A job's stage. */
    public enum JobState {
        RUNNING, DONE, FAILED
    }

    /**
     * One field a job could not translate: where (the section's title in the original) and which (the prompt's label,
     * {@code ""} for the title, {@link #WHOLE_SECTION} for all of it). The page words the sentence.
     */
    public record Kept(String where, String field) {
    }

    /**
     * What the page shows of a job: its stage, units done of all, each field left untranslated, the title of each
     * row that could not be saved (someone changed it while the job ran, or its write failed), and the version it
     * translates from. The page previews a running whole-page job from {@code source}: the editor's choice lives
     * only in the view, and every command reloads the page into a fresh one.
     */
    public record Job(JobState state, int done, int total, List<Kept> kept, List<String> notSaved,
            List<String> finished, String source) {
        public Job {
            kept = kept == null ? List.of() : List.copyOf(kept);
            notSaved = notSaved == null ? List.of() : List.copyOf(notSaved);
            finished = finished == null ? List.of() : List.copyOf(finished);
        }

        @JsonIgnore
        public boolean isRunning() {
            return state == JobState.RUNNING;
        }
    }

    /**
     * A running job's tallies, shared by its parallel units: units done, fields kept, and the source row of each
     * unit done (the page marks those sections finished while the rest are still with the engine).
     */
    record Progress(AtomicInteger done, List<Kept> kept, List<String> finished) {
        Progress() {
            this(new AtomicInteger(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
        }
    }

    /** One field whose words changed in the source since a row was translated ({@code ""} names the title). */
    public record Change(String field, String before, String after) {
    }

    /** One source row to translate, with its translatable fields. */
    record RowWork(ContentInstance source, List<Placeholder> fields) {
    }

    /**
     * What a job's write pass came to: how many rows it stored, the title (and id) of each it could not, and whether
     * a write threw rather than being refused. Read by {@link #run}'s catch too, so a job cut short after writing
     * never claims it wrote nothing.
     */
    private static final class Writes {
        private final List<String> notSaved = new ArrayList<>();
        private final Set<String> lostIds = new HashSet<>();
        private int stored;
        private boolean threw;

        /** Notes a row not written; always false, for {@link #store}'s answer. */
        private boolean lost(final ContentInstance row) {
            notSaved.add(row.getTitle());
            lostIds.add(row.getId());
            return false;
        }
    }

    /**
     * One top-level section (with its group items when it is new), or one row to update.
     *
     * @param target  the version's row to update (as read uncached), or null to make a new one
     * @param section where a new row goes (the version's key, or the version's group)
     * @param rows    the unit's own row first, then (for a new group) its items
     */
    record Unit(ContentInstance target, String section, List<RowWork> rows) {
        List<TranslationItem> items() {
            return rows.stream().flatMap(work -> PageTranslation.itemsFor(work.source(), work.fields()).stream())
                    .toList();
        }
    }

    /** What one unit came to: the rows to write, or none because an engine call failed. */
    record UnitResult(List<ContentInstance> rows, boolean failed) {
    }

    /**
     * Everything a job needs, decided in the request: what to translate, whether it is a whole page (written whole or
     * not at all), and the allowance it reserved, given back if it writes nothing.
     */
    record Plan(String versionKey, String sourceKey, String claim, Language source, Language target,
            List<Unit> units, boolean wholePage, boolean menuTitle, String month, String bucket, int chars) {
    }

    /** Test seam: where settings are read. */
    @Setter
    private ConfigCommands config = new ConfigCommands();
    /** Test seam: the caller behind the current request. */
    @Setter
    private Supplier<Caller> callerSource = Caller::current;
    /** Test seam: the engine. */
    @Setter
    private Supplier<PageTranslator> engines = TranslatorRuntime::current;
    /** Test seam: how a job is started (a test runs it inline). */
    @Setter
    private BiConsumer<AuditActor, Runnable> spawner = PageTranslateCommands::spawn;
    /** Test seam: the content commands a job writes its rows through. */
    @Setter
    private Function<Caller, ContentCommands> contents = PageTranslateCommands::content;
    /** Test seam: the shared cache. */
    @Setter
    private Supplier<CacheClient> caches = PageTranslateCommands::sharedCache;
    /** Test seam: the clock that names the allowance's month. */
    @Setter
    private Clock clock = Clock.systemUTC();

    // ------------------------------------------------------------------ what the page asks

    /**
     * Whether this version of a page offers automatic translation to the current caller: any version whose language
     * is known, the page's own included (a page written first in another language gets its own version made).
     */
    public boolean isOffered(final String versionKey) {
        // Memoized: the page asks for every section and group item, and again on each poll while a job runs.
        return RequestMemo.get(RequestMemo.facesRequestMap(), OFFERED_MEMO + versionKey,
                () -> offered(versionKey));
    }

    private boolean offered(final String versionKey) {
        return config.getBoolean(KnownSettings.TRANSLATE_ENABLED) && engines.get().isAvailable()
                && targetLanguageOf(versionKey) != null && content().mayEdit(callerSource.get(), versionKey);
    }

    /** The written versions of the same page this one can be translated from, in the bar's order. */
    public List<PageVersionCommands.Tab> sources(final String versionKey) {
        if (!PageVersions.isPageKey(versionKey)) {
            return List.of();
        }
        return new PageVersionCommands().tabs(versionKey).stream()
                .filter(tab -> !tab.key().equals(versionKey) && !read(tab.key(), Cached.YES).isEmpty()).toList();
    }

    /**
     * The version a translation of this one starts from when the editor names none (owner, 2026-12-15): the page's
     * own when it is written, else the only written one; null when there is a choice to make.
     */
    public String defaultSource(final String versionKey) {
        final List<PageVersionCommands.Tab> written = sources(versionKey);
        final String base = PageVersions.baseOf(versionKey);
        if (written.stream().anyMatch(tab -> tab.key().equals(base))) {
            return base;
        }
        return written.size() == 1 ? written.get(0).key() : null;
    }

    /** The version this one follows for updates (the one it was made from); null when it follows none. */
    public String sourceOf(final String versionKey) {
        return RequestMemo.get(RequestMemo.facesRequestMap(), SOURCE_MEMO + versionKey,
                () -> sourceKeyOf(versionKey, Cached.YES));
    }

    /** The job of this version, while there is one to show; null when none. */
    public Job job(final String versionKey) {
        if (versionKey == null) {
            return null;
        }
        // Memoized: the page reads it for every section of the preview, on every poll.
        return RequestMemo.get(RequestMemo.facesRequestMap(), JOB_MEMO + versionKey,
                () -> caches.get().getValue(CacheKeys.translateJobKey(versionKey))
                        .map(PageTranslateCommands::readJob).orElse(null));
    }

    /** How one of the version's rows stands against its source; null for a row not made from the page. */
    public State stateOf(final String versionKey, final String rowId) {
        return RequestMemo.get(RequestMemo.facesRequestMap(), STATES_MEMO + versionKey,
                () -> computeStates(versionKey, Cached.YES)).get(rowId);
    }

    /** Whether someone has corrected this row's words by hand (an update then asks first). */
    public boolean correctedByHand(final String rowId) {
        final ContentInstance row = DAO.getInstance().getContent(rowId, Cached.YES).orElse(null);
        return row != null && PageTranslation.correctedByHand(row, fieldsOf(row));
    }

    /**
     * The original's rows this version has no counterpart for, in page order: top-level sections, and items of a
     * group the version has. Empty for a version made before sections were linked: it offers nothing per section.
     */
    public List<ContentInstance> missing(final String versionKey) {
        return missing(versionKey, Cached.YES);
    }

    /**
     * What changed in the source since {@code rowId} was translated from it: each field whose words differ, as plain
     * text, before and after. Found in the source row's history, as the version whose fingerprint the row recorded;
     * empty when the history no longer holds it (the page then simply offers the update).
     */
    public List<Change> earlierWords(final String rowId) {
        return RequestMemo.get(RequestMemo.facesRequestMap(), WORDS_MEMO + rowId, () -> findEarlierWords(rowId));
    }

    private List<Change> findEarlierWords(final String rowId) {
        final ContentInstance row = rowId == null ? null : DAO.getInstance().getContent(rowId, Cached.YES).orElse(null);
        final String versionKey = row == null ? null : pageKeyOf(row, Cached.YES);
        if (versionKey == null || row.getSourceId() == null || row.getSourceHash() == null
                || !content().mayEdit(callerSource.get(), versionKey)) {
            return List.of();
        }
        final ContentRecord record = DAO.getInstance().getContentRecord(row.getSourceId(), Cached.YES).orElse(null);
        final ContentInstance current = record == null ? null : record.getCurrent();
        // Only a source in the version this one follows, which is always another version of the SAME page: a source
        // id naming a row anywhere else (another page, another organization) never has its history read.
        final String sourceKey = sourceOf(versionKey);
        final ContentInstance now = current == null || sourceKey == null
                || !sourceKey.equals(pageKeyOf(current, Cached.YES)) ? null : current;
        final ContentInstance then = now == null ? null : record.getAllVersions().stream()
                .filter(version -> row.getSourceHash().equals(PageTranslation.sourceHash(version)))
                .findFirst().orElse(null);
        return then == null ? List.of() : changesBetween(then, now, fieldsOf(now));
    }

    /** The words that differ between two versions of one source row, the title first. */
    static List<Change> changesBetween(final ContentInstance then, final ContentInstance now,
            final List<Placeholder> fields) {
        final List<Change> changes = new ArrayList<>();
        addChange(changes, PageTranslation.TITLE_FIELD, plain(then.getTitle()), plain(now.getTitle()));
        for (final Placeholder field : fields) {
            addChange(changes, field.getLabel(), plain(then.getValues().get(field.getName())),
                    plain(now.getValues().get(field.getName())));
        }
        return changes;
    }

    private static void addChange(final List<Change> changes, final String field, final String before,
            final String after) {
        if (!before.equals(after)) {
            changes.add(new Change(field, before, after));
        }
    }

    /** A value as a reader sees its words: markup dropped, white space folded. */
    private static String plain(final String value) {
        return value == null ? "" : Jsoup.parse(value).text().strip();
    }

    /** The sections new in the source that belong just before {@code rowId} (a top-level section of the version). */
    public List<ContentInstance> newBefore(final String versionKey, final String rowId) {
        return mayRead(versionKey) ? placedMissing(versionKey).getOrDefault(rowId, List.of()) : List.of();
    }

    /** The sections new in the source that belong after the version's last section. */
    public List<ContentInstance> newAtEnd(final String versionKey) {
        return mayRead(versionKey) ? placedMissing(versionKey).getOrDefault(AT_END, List.of()) : List.of();
    }

    /** The items new in the source of the group the version's {@code group} was made from. */
    public List<ContentInstance> newIn(final String versionKey, final ContentInstance group) {
        if (group == null || group.getSourceId() == null || !mayRead(versionKey)) {
            return List.of();
        }
        return missing(versionKey).stream().filter(source -> group.getSourceId().equals(source.getSection()))
                .toList();
    }

    /**
     * Where each top-level section new in the source goes in the version: in front of the first of the version's
     * sections whose source comes after it, else at the end. Keyed by that section's id ({@link #AT_END} for the
     * end); memoized for the request, since every section of the page asks.
     */
    private Map<String, List<ContentInstance>> placedMissing(final String versionKey) {
        return RequestMemo.get(RequestMemo.facesRequestMap(), PLACED_MEMO + versionKey,
                () -> placeMissing(versionKey));
    }

    private Map<String, List<ContentInstance>> placeMissing(final String versionKey) {
        final String sourceKey = sourceOf(versionKey);
        final Map<String, List<ContentInstance>> placed = new HashMap<>();
        if (sourceKey == null) {
            return placed;
        }
        final Map<String, Integer> order = orderOf(read(sourceKey, Cached.YES));
        final List<ContentInstance> rows = read(versionKey, Cached.YES);
        for (final ContentInstance added : missing(versionKey)) {
            final Integer at = order.get(added.getId());
            if (at == null) {
                continue;
            }
            final int anchor = anchorIndex(rows, order, at);
            final String anchorId = anchor < rows.size() ? rows.get(anchor).getId() : AT_END;
            placed.computeIfAbsent(anchorId, key -> new ArrayList<>()).add(added);
        }
        return placed;
    }

    /** Each source row's place in its section, by id. */
    private static Map<String, Integer> orderOf(final List<ContentInstance> sources) {
        final Map<String, Integer> order = new HashMap<>();
        for (int i = 0; i < sources.size(); i++) {
            order.put(sources.get(i).getId(), i);
        }
        return order;
    }

    /**
     * Where a row new in the source, at {@code at} in the source's {@code order}, goes among a version's
     * {@code rows}: in front of the first whose source comes after it, else at the end ({@code rows.size()}). A row
     * linked to nothing in the source (written only in the version) never anchors one. The page's preview and the
     * job both place by this, so a section lands where "Add and translate" showed it.
     */
    private static int anchorIndex(final List<ContentInstance> rows, final Map<String, Integer> order, final int at) {
        for (int i = 0; i < rows.size(); i++) {
            if (order.getOrDefault(rows.get(i).getSourceId(), -1) > at) {
                return i;
            }
        }
        return rows.size();
    }

    /** How many places on the version need a look: sections not current, and sections new in the source. */
    public int placesToLook(final String versionKey) {
        return RequestMemo.get(RequestMemo.facesRequestMap(), PLACED_MEMO + "count:" + versionKey,
                () -> countPlaces(versionKey));
    }

    private int countPlaces(final String versionKey) {
        if (sourceOf(versionKey) == null || !mayRead(versionKey)) {
            return 0;
        }
        final int changed = (int) RequestMemo.get(RequestMemo.facesRequestMap(), STATES_MEMO + versionKey,
                () -> computeStates(versionKey, Cached.YES)).values().stream().filter(state -> state != State.CURRENT)
                .count();
        return changed + missing(versionKey).size();
    }

    /** The name a page shows for one of the page's versions (its language's own name, or the original page's). */
    public String versionName(final String versionKey, final String key) {
        if (key == null) {
            return "";
        }
        return new PageVersionCommands().tabs(versionKey).stream().filter(tab -> tab.key().equals(key))
                .map(PageVersionCommands.Tab::name).findFirst()
                .orElseGet(() -> PageVersions.languageOf(key).map(Language::getDisplayName)
                        .orElseGet(() -> Text.get("labels.pageVersion.original")));
    }

    /**
     * The source a translation or a copy of this version would use: the editor's choice when it is one of
     * {@link #sources}, else {@link #defaultSource}; null when there is still a choice to make.
     */
    public String sourceFor(final String versionKey, final String chosen) {
        if (chosen != null && sources(versionKey).stream().anyMatch(tab -> tab.key().equals(chosen))) {
            return chosen;
        }
        return defaultSource(versionKey);
    }

    /**
     * The name of the version this one follows ({@link #sourceOf}), or for an empty one the version it would be
     * made from; blank when neither is known.
     */
    public String sourceName(final String versionKey, final String chosen) {
        final String linked = sourceOf(versionKey);
        return versionName(versionKey, linked != null ? linked : sourceFor(versionKey, chosen));
    }

    /** Whether this version has no sections yet (a translation can then make the whole page). */
    public boolean isEmpty(final String versionKey) {
        return versionKey == null || read(versionKey, Cached.YES).isEmpty();
    }

    /** The top-level sections of the version an empty one would be made from: what the page previews. */
    public List<ContentInstance> sourceSections(final String versionKey, final String chosen) {
        final String source = mayRead(versionKey) ? sourceFor(versionKey, chosen) : null;
        return source == null ? List.of() : read(source, Cached.YES);
    }

    /**
     * Whether this language version was written before sections were linked to their source (by hand, or by the
     * old copy): it has sections and none is linked, so it can show nothing per section.
     */
    public boolean madeBeforeLinks(final String versionKey) {
        if (PageVersions.languageOf(versionKey).isEmpty() || !mayRead(versionKey)
                || read(PageVersions.baseOf(versionKey), Cached.YES).isEmpty()) {
            return false;
        }
        final List<ContentInstance> rows = tree(versionKey, Cached.YES);
        return !rows.isEmpty() && rows.stream().allMatch(row -> row.getSourceId() == null)
                && !isFollowed(versionKey);
    }

    /** Whether another version of the page was translated from this one (it is then a source, never a copy). */
    private boolean isFollowed(final String versionKey) {
        return new PageVersionCommands().tabs(versionKey).stream().map(PageVersionCommands.Tab::key)
                .filter(key -> !key.equals(versionKey)).anyMatch(key -> versionKey.equals(sourceOf(key)));
    }

    /** The editor's own check, for the readers that hand the page rows of another version. */
    private boolean mayRead(final String versionKey) {
        return versionKey != null && content().mayEdit(callerSource.get(), versionKey);
    }

    /**
     * "Start from a copy" on an empty version: the whole page copied, untranslated, from the same source a
     * translation would use, and linked to it. Refused with a reason when there is still a source to choose.
     */
    public boolean copyFrom(final String versionKey, final String chosen) {
        if (!mayRead(versionKey)) {
            return refuse("feedback.pageTranslate.notOffered");
        }
        final String source = sourceFor(versionKey, chosen);
        if (source == null) {
            return refuse("feedback.pageTranslate.chooseSource");
        }
        return content().copyPage(source, versionKey);
    }

    /** How far a job is, in whole percent, for the page's progress bar (an instance method: the page calls it). */
    public int percent(final Job job) {
        return job == null || job.total() <= 0 ? 0 : Math.min(100, job.done() * 100 / job.total());
    }

    /** Clears a finished job's message from the page (a running job's stays). */
    public boolean dismiss(final String versionKey) {
        final Job job = job(versionKey);
        if (job == null || job.isRunning() || !content().mayEdit(callerSource.get(), versionKey)) {
            return false;
        }
        return forgetJob(versionKey);
    }

    private boolean forgetJob(final String versionKey) {
        RequestMemo.forget(RequestMemo.facesRequestMap(), JOB_MEMO + versionKey);
        return caches.get().removeKey(CacheKeys.translateJobKey(versionKey));
    }

    // ------------------------------------------------------------------ commands

    /** Translates the whole page into this empty version from {@link #defaultSource}. */
    public boolean start(final String versionKey) {
        return start(versionKey, null);
    }

    /**
     * Translates the whole page into this empty version from {@code sourceKey}, another written version of the SAME
     * page (null: {@link #defaultSource}). The source is checked here, never trusted from the page: a key of another
     * page would carry its words, and its organization's, into this one.
     */
    public boolean start(final String versionKey, final String sourceKey) {
        if (!isOffered(versionKey)) {
            return refuse("feedback.pageTranslate.notOffered");
        }
        if (!read(versionKey, Cached.NO).isEmpty()) {
            return refuse("feedback.pageTranslate.notEmpty");
        }
        final String source = sourceKey == null || sourceKey.isBlank() ? defaultSource(versionKey) : sourceKey;
        if (source == null) {
            return refuse("feedback.pageTranslate.chooseSource");
        }
        if (!isSourceFor(versionKey, source)) {
            return refuse("feedback.pageTranslate.notOffered");
        }
        return launch(versionKey, source, true, () -> wholePageUnits(versionKey, source),
                "feedback.pageTranslate.nothingToTranslate");
    }

    /** Whether {@code sourceKey} is another version of the same page, with something written in it. */
    private static boolean isSourceFor(final String versionKey, final String sourceKey) {
        return PageVersions.isPageKey(sourceKey) && !sourceKey.equals(versionKey)
                && PageVersions.baseOf(sourceKey).equals(PageVersions.baseOf(versionKey))
                && !read(sourceKey, Cached.NO).isEmpty();
    }

    private List<Unit> wholePageUnits(final String versionKey, final String sourceKey) {
        final List<Unit> units = new ArrayList<>();
        for (final ContentInstance source : read(sourceKey, Cached.NO)) {
            units.add(new Unit(null, versionKey, withItems(source)));
        }
        return units;
    }

    /** Re-translates one of the version's sections or group items from its source. */
    public boolean updateSection(final String rowId, final boolean confirmed) {
        final ContentInstance row = rowId == null ? null : DAO.getInstance().getContent(rowId, Cached.NO).orElse(null);
        final String versionKey = row == null ? null : pageKeyOf(row, Cached.NO);
        if (versionKey == null || !isOffered(versionKey)) {
            return refuse("feedback.pageTranslate.notOffered");
        }
        final String sourceKey = sourceKeyOf(versionKey, Cached.NO);
        final ContentInstance source = linkedSource(sourceKey, row);
        if (source == null) {
            return refuse(row.getSourceId() == null || sourceKey == null ? "feedback.pageTranslate.unlinked"
                    : "feedback.pageTranslate.originalGone");
        }
        if (!confirmed && PageTranslation.correctedByHand(row, fieldsOf(row))) {
            return refuse("feedback.pageTranslate.handEdited");
        }
        return launch(versionKey, sourceKey, false, () -> sectionUnit(sourceKey, row.getId()),
                "feedback.pageTranslate.unlinked");
    }

    /** The one row's update, read again under the claim: another job may have changed it meanwhile. */
    private List<Unit> sectionUnit(final String sourceKey, final String rowId) {
        final ContentInstance row = DAO.getInstance().getContent(rowId, Cached.NO).orElse(null);
        final ContentInstance source = row == null ? null : linkedSource(sourceKey, row);
        return source == null ? List.of() : List.of(new Unit(row, row.getSection(), List.of(work(source))));
    }

    /**
     * Re-translates every section its source has changed and adds every one new there, leaving any corrected by
     * hand.
     */
    public boolean updateAll(final String versionKey) {
        if (!isOffered(versionKey)) {
            return refuse("feedback.pageTranslate.notOffered");
        }
        final String sourceKey = sourceKeyOf(versionKey, Cached.NO);
        return launch(versionKey, sourceKey, false, () -> everyUnit(versionKey, sourceKey),
                "feedback.pageTranslate.nothingChanged");
    }

    /** "Update all": every changed section updated and every new one added, in one job. */
    private List<Unit> everyUnit(final String versionKey, final String sourceKey) {
        final List<Unit> units = new ArrayList<>(changedUnits(versionKey, sourceKey));
        units.addAll(missingUnits(versionKey, sourceKey, null));
        return units;
    }

    private List<Unit> changedUnits(final String versionKey, final String sourceKey) {
        final List<Unit> units = new ArrayList<>();
        final Map<String, State> states = computeStates(versionKey, Cached.NO);
        for (final ContentInstance row : tree(versionKey, Cached.NO)) {
            final ContentInstance source = states.get(row.getId()) == State.ORIGINAL_CHANGED
                    ? linkedSource(sourceKey, row) : null;
            if (source != null && !PageTranslation.correctedByHand(row, fieldsOf(row))) {
                units.add(new Unit(row, row.getSection(), List.of(work(source))));
            }
        }
        return units;
    }

    /** Adds, translated, every section and group item the original has and this version lacks. */
    public boolean addMissing(final String versionKey) {
        if (!isOffered(versionKey)) {
            return refuse("feedback.pageTranslate.notOffered");
        }
        final String sourceKey = sourceKeyOf(versionKey, Cached.NO);
        return launch(versionKey, sourceKey, false, () -> missingUnits(versionKey, sourceKey, null),
                "feedback.pageTranslate.nothingMissing");
    }

    /** Adds, translated, the one section or group item {@code sourceRowId} of the source that this version lacks. */
    public boolean addSection(final String versionKey, final String sourceRowId) {
        if (!isOffered(versionKey) || sourceRowId == null) {
            return refuse("feedback.pageTranslate.notOffered");
        }
        final String sourceKey = sourceKeyOf(versionKey, Cached.NO);
        return launch(versionKey, sourceKey, false, () -> missingUnits(versionKey, sourceKey, sourceRowId),
                "feedback.pageTranslate.nothingMissing");
    }

    /** The units that add what the version lacks: every one, or only {@code onlyId} (when it is lacking). */
    private List<Unit> missingUnits(final String versionKey, final String sourceKey, final String onlyId) {
        final Map<String, String> counterpart = counterparts(tree(versionKey, Cached.NO));
        final List<Unit> units = new ArrayList<>();
        for (final ContentInstance source : missing(versionKey, Cached.NO)) {
            if (onlyId != null && !onlyId.equals(source.getId())) {
                continue;
            }
            final boolean topLevel = source.getSection().equals(sourceKey);
            final String section = topLevel ? versionKey : counterpart.get(source.getSection());
            units.add(new Unit(null, section, topLevel ? withItems(source) : List.of(work(source))));
        }
        return units;
    }

    // ------------------------------------------------------------------ the job

    /**
     * Claims the version, THEN plans the work ({@code planner}, which reads the page uncached), reserves its
     * characters and starts the job. Planning under the claim is what keeps two requests from both adding the same
     * missing sections: the second plans only after the first job has written its rows. Anything that fails before
     * the job starts gives the claim and the characters back, so the editor is never told "already running" about a
     * job that does not exist.
     */
    private boolean launch(final String versionKey, final String sourceKey, final boolean wholePage,
            final Supplier<List<Unit>> planner, final String nothingKey) {
        final Caller caller = callerSource.get();
        final String claim = claim(versionKey);
        if (claim == null) {
            return refuse("feedback.pageTranslate.running");
        }
        final String month = month();
        final String bucket = bucketOf(versionKey);
        int reserved = 0;
        boolean shown = false;
        try {
            final List<Unit> units = planner.get();
            if (units.isEmpty()) {
                release(versionKey, claim);
                return refuse(nothingKey);
            }
            final int chars = units.stream().mapToInt(unit -> new TranslationRequest(null, Language.English,
                    unit.items()).characters()).sum();
            if (!reserve(month, bucket, chars)) {
                release(versionKey, claim);
                return refuse("feedback.pageTranslate.allowance",
                        YearMonth.parse(month).plusMonths(1).atDay(1).toString());
            }
            reserved = chars;
            progress(versionKey, new Job(JobState.RUNNING, 0, units.size(), null, null, null, sourceKey));
            shown = true;
            final boolean menuTitle = wholePage && OrgPageBootstrap.orgOf(versionKey) != null
                    && !versionKey.equals(PageVersions.baseOf(versionKey));
            final Plan plan = new Plan(versionKey, sourceKey, claim, languageOfKey(sourceKey),
                    targetLanguageOf(versionKey), units, wholePage, menuTitle, month, bucket, chars);
            spawner.accept(caller.auditActor(), () -> run(caller, plan));
            return true;
        } catch (final RuntimeException ex) {
            refund(month, bucket, reserved);
            if (shown) {
                // The RUNNING state would show a progress bar nobody can dismiss until RUNNING_TTL. Only this
                // launch's own: a refusal before it wrote one leaves an earlier job's finished message alone.
                forgetJob(versionKey);
            }
            release(versionKey, claim);
            throw ex;
        }
    }

    /** The job: every unit translated (in parallel), then every row written, then the menu title. */
    void run(final Caller caller, final Plan plan) {
        final Progress tally = new Progress();
        final Writes writes = new Writes();
        try {
            final List<UnitResult> results = translateAll(caller, plan, tally);
            final boolean anyFailed = results.stream().anyMatch(UnitResult::failed);
            if (plan.wholePage() && (anyFailed || !read(plan.versionKey(), Cached.NO).isEmpty())
                    || results.stream().allMatch(UnitResult::failed)) {
                // A whole page is written whole or not at all: an engine outage must not publish the original's
                // words as the translation, and a version someone filled meanwhile is never written over. An update
                // that got no answer at all changed nothing either.
                failed(plan, tally, null);
                return;
            }
            final Map<String, List<String>> orders = placeAdded(plan, results);
            final ContentCommands content = contents.apply(caller);
            for (final UnitResult result : results) {
                storeUnit(content, caller, plan.versionKey(), result.rows(), writes);
            }
            if (writes.stored == 0 && writes.threw) {
                // The store itself failed (a DynamoDB error) before anything was written: nothing is live, so the
                // job failed and the month's allowance is given back.
                failed(plan, tally, writes.notSaved);
                return;
            }
            orders.forEach((section, ids) -> renumber(content, section, ids, writes));
            if (plan.menuTitle()) {
                translateMenuTitle(caller, plan);
            }
            done(plan, tally, writes);
        } catch (final RuntimeException ex) {
            log.error("Translation of " + plan.versionKey() + " failed", ex);
            ended(plan, tally, writes);
        } finally {
            release(plan.versionKey(), plan.claim());
        }
    }

    /**
     * Claims a version for one job: a token written only where none is, then read back. A cache that remembers nothing
     * (switched off) never reads it back, so it never grants the claim: two jobs on one version would double its
     * sections. Null when the version is taken.
     */
    private String claim(final String versionKey) {
        final String token = UUID.randomUUID().toString();
        final String key = CacheKeys.translateLockKey(versionKey);
        if (!caches.get().putValueIfAbsent(key, token, LOCK_TTL)) {
            return null;
        }
        if (caches.get().getValue(key).filter(token::equals).isEmpty()) {
            // Written but not read back: leave nothing behind that could pass for a running job.
            caches.get().removeKey(key);
            return null;
        }
        return token;
    }

    /** Gives a claim up, only while it is still this job's (one that outlived its time may be another's now). */
    private void release(final String versionKey, final String claim) {
        final String key = CacheKeys.translateLockKey(versionKey);
        if (caches.get().getValue(key).filter(claim::equals).isPresent()) {
            caches.get().removeKey(key);
        }
    }

    /**
     * A job that wrote nothing: shown as failed, naming any row whose write was refused, and its characters given
     * back to the month's allowance.
     */
    private void failed(final Plan plan, final Progress tally, final List<String> notSaved) {
        refund(plan.month(), plan.bucket(), plan.chars());
        finish(plan.versionKey(), new Job(JobState.FAILED, tally.done().get(), plan.units().size(), tally.kept(),
                notSaved, null, plan.sourceKey()));
    }

    /** A job that wrote what it could: done, naming each row it could not save. */
    private void done(final Plan plan, final Progress tally, final Writes writes) {
        finish(plan.versionKey(), new Job(JobState.DONE, plan.units().size(), plan.units().size(), tally.kept(),
                writes.notSaved, tally.finished(), plan.sourceKey()));
    }

    /**
     * A job cut short by something unexpected: failed (and refunded) while nothing is written, else done with what
     * it wrote, since those rows are live and telling the editor "nothing was written" would be false.
     */
    private void ended(final Plan plan, final Progress tally, final Writes writes) {
        if (writes.stored == 0) {
            failed(plan, tally, writes.notSaved);
        } else {
            done(plan, tally, writes);
        }
    }

    private List<UnitResult> translateAll(final Caller caller, final Plan plan, final Progress tally) {
        final Semaphore permits = new Semaphore(PARALLEL);
        try (var scope = StructuredTaskScope.open()) {
            final List<StructuredTaskScope.Subtask<UnitResult>> tasks = new ArrayList<>();
            for (final Unit unit : plan.units()) {
                tasks.add(scope.fork(() -> translateUnit(caller, plan, unit, permits, tally)));
            }
            scope.join();
            return tasks.stream().map(StructuredTaskScope.Subtask::get).toList();
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while translating " + plan.versionKey(), ex);
        }
    }

    /** One unit: its engine calls, then the rows it makes or changes, in memory only. */
    private UnitResult translateUnit(final Caller caller, final Plan plan, final Unit unit, final Semaphore permits,
            final Progress tally) throws InterruptedException {
        final Optional<Map<String, String>> answered = answersFor(plan, unit.items(), permits);
        final RowWork own = unit.rows().get(0);
        final List<Kept> kept = tally.kept();
        if (answered.isEmpty()) {
            kept.add(new Kept(where(own.source()), WHOLE_SECTION));
            stepped(plan, tally, null);
            return new UnitResult(List.of(), true);
        }
        final Map<String, String> answers = answered.get();
        final List<ContentInstance> rows = new ArrayList<>();
        if (unit.target() == null) {
            // The unit's own row is placed when the job writes (placeAdded); a new group's items are numbered here,
            // in their source order: the source's own numbers may tie, and nothing else is in the new group.
            final ContentInstance first = copyOf(caller, own.source(), unit.section(), own.source().getPosition());
            noteKept(kept, own, PageTranslation.apply(own.source(), first, own.fields(), answers));
            rows.add(first);
            for (final RowWork item : unit.rows().subList(1, unit.rows().size())) {
                final ContentInstance copy = copyOf(caller, item.source(), first.getId(), rows.size() - 1);
                noteKept(kept, item, PageTranslation.apply(item.source(), copy, item.fields(), answers));
                rows.add(copy);
            }
        } else {
            final ContentInstance row = refreshed(unit.target(), own.source());
            final List<String> missed = PageTranslation.apply(own.source(), row, own.fields(), answers);
            keepEarlierWords(row, unit.target(), missed, own.fields());
            noteKept(kept, own, missed);
            rows.add(row);
        }
        stepped(plan, tally, own.source().getId());
        return new UnitResult(rows, false);
    }

    /**
     * The engine's answers for {@code items}, in calls of about {@link #BATCH_CHARS} each (a long group's items would
     * not fit one), or empty when any call failed: no part of a unit is taken from a failed call.
     */
    private Optional<Map<String, String>> answersFor(final Plan plan, final List<TranslationItem> items,
            final Semaphore permits) throws InterruptedException {
        final Map<String, String> answers = new HashMap<>();
        for (final List<TranslationItem> batch : batches(items)) {
            permits.acquire();
            try {
                answers.putAll(engines.get().translate(new TranslationRequest(plan.source(), plan.target(), batch)));
            } catch (final TranslationException ex) {
                log.warn("A section of {} could not be translated: {}", plan.versionKey(), ex.getMessage());
                return Optional.empty();
            } finally {
                permits.release();
            }
        }
        return Optional.of(answers);
    }

    /** {@code items} in order, cut into runs of about {@link #BATCH_CHARS} characters; a longer item goes alone. */
    static List<List<TranslationItem>> batches(final List<TranslationItem> items) {
        final List<List<TranslationItem>> batches = new ArrayList<>();
        List<TranslationItem> batch = new ArrayList<>();
        int size = 0;
        for (final TranslationItem item : items) {
            if (!batch.isEmpty() && size + item.text().length() > BATCH_CHARS) {
                batches.add(batch);
                batch = new ArrayList<>();
                size = 0;
            }
            batch.add(item);
            size += item.text().length();
        }
        if (!batch.isEmpty()) {
            batches.add(batch);
        }
        return batches;
    }

    private static ContentInstance copyOf(final Caller caller, final ContentInstance source, final String section,
            final int position) {
        return ContentCommands.copyOf(caller, source, UUID.randomUUID().toString(), section, position,
                new HashMap<>(source.getValues()), true);
    }

    /**
     * The version's row brought up to its source: the source's template, settings and "Show until", the row's
     * own id, place, history and group grants kept. The words are then translated over it.
     */
    private static ContentInstance refreshed(final ContentInstance target, final ContentInstance source) {
        final ContentInstance row = target.copy();
        row.setTemplateId(source.getTemplateId());
        row.setTemplateVersion(source.getTemplateVersion());
        row.setStayOnLatest(source.isStayOnLatest());
        row.setEventDate(source.getEventDate());
        row.setValues(source.getValues());
        return row;
    }

    /**
     * An updated row keeps its earlier words in every field the engine gave no usable answer for: the version's
     * own language, never the original's, stays on the page. The row stays offered for an update
     * ({@code PageTranslation.apply} left it without a source hash).
     */
    private static void keepEarlierWords(final ContentInstance row, final ContentInstance before,
            final List<String> missed, final List<Placeholder> fields) {
        if (missed.isEmpty()) {
            return;
        }
        for (final String field : missed) {
            if (PageTranslation.TITLE_FIELD.equals(field)) {
                row.setTitle(before.getTitle());
            } else if (before.getValues().containsKey(field)) {
                row.getValues().put(field, before.getValues().get(field));
            } else {
                row.getValues().remove(field);
            }
        }
        row.setMachineHash(PageTranslation.wordsHash(row, fields));
    }

    /**
     * Writes one unit's rows: its own row, then (for a new group) its items. Items whose group row was not stored are
     * not written at all: they would sit under a group id that does not exist.
     */
    private void storeUnit(final ContentCommands content, final Caller caller, final String versionKey,
            final List<ContentInstance> rows, final Writes writes) {
        if (rows.isEmpty()) {
            return;
        }
        if (!store(content, caller, rows.get(0), versionKey, writes)) {
            rows.subList(1, rows.size()).forEach(writes::lost);
            return;
        }
        for (final ContentInstance item : rows.subList(1, rows.size())) {
            store(content, caller, item, versionKey, writes);
        }
    }

    private boolean store(final ContentCommands content, final Caller caller, final ContentInstance row,
            final String versionKey, final Writes writes) {
        final boolean saved;
        try {
            saved = content.storeContent(row, content.retainCount());
        } catch (final RuntimeException ex) {
            // Caught per row, as restoreContent does: the rows written before this one are live, and a throw that
            // ended the job here would report "wrote nothing" and refund characters that were spent.
            log.error("Could not store translated row " + row.getId() + " of " + versionKey, ex);
            writes.threw = true;
            return writes.lost(row);
        }
        if (!saved) {
            log.warn("Could not store translated row {} of {}", row.getId(), versionKey);
            return writes.lost(row);
        }
        writes.stored++;
        ContentCommands.audit(caller, row.getId(), "Translated '" + row.getTitle() + "' into " + versionKey
                + " from " + row.getSourceId());
        return true;
    }

    /**
     * Places each unit's new row where the page previewed it ({@link #placeMissing}: in front of the first of the
     * section's rows whose source comes after it, else at the end) and gives it that place as its position, before
     * anything is written. A source's position number says nothing about the version's: an insert renumbers the whole
     * source, so the number alone would tie with a row already there. Answers, for each section that already had
     * rows, the section's whole new order, which {@link #renumber} applies once the rows are stored; spliced here by
     * hand, because a read right after the write may not list the new rows yet.
     */
    private static Map<String, List<String>> placeAdded(final Plan plan, final List<UnitResult> results) {
        final Map<String, List<ContentInstance>> added = new LinkedHashMap<>();
        final Map<String, ContentInstance> made = new HashMap<>();
        for (int i = 0; i < results.size(); i++) {
            final Unit unit = plan.units().get(i);
            if (unit.target() == null && !results.get(i).rows().isEmpty()) {
                final ContentInstance source = unit.rows().get(0).source();
                added.computeIfAbsent(unit.section(), key -> new ArrayList<>()).add(source);
                made.put(source.getId(), results.get(i).rows().get(0));
            }
        }
        final Map<String, List<String>> orders = new LinkedHashMap<>();
        for (final Map.Entry<String, List<ContentInstance>> entry : added.entrySet()) {
            final List<ContentInstance> rows = new ArrayList<>(read(entry.getKey(), Cached.NO));
            final boolean renumber = !rows.isEmpty();
            final Map<String, Integer> order = orderOf(read(entry.getValue().get(0).getSection(), Cached.NO));
            // In source order, so each lands after the new rows before it in the source, as the preview lists them.
            final List<ContentInstance> sources = entry.getValue().stream()
                    .sorted(Comparator.comparingInt(source -> order.getOrDefault(source.getId(), Integer.MAX_VALUE)))
                    .toList();
            for (final ContentInstance source : sources) {
                rows.add(anchorIndex(rows, order, order.getOrDefault(source.getId(), Integer.MAX_VALUE)),
                        made.get(source.getId()));
            }
            for (int i = 0; i < rows.size(); i++) {
                rows.get(i).setPosition(i);
            }
            if (renumber) {
                orders.put(entry.getKey(), rows.stream().map(ContentInstance::getId).toList());
            }
        }
        return orders;
    }

    /**
     * Gives a section that got new rows its order (the rows already there move up behind them), through the arrange
     * dialog's version-silent path. A new row that was not stored is left out. Its failure is logged only: the rows
     * are written, and only their neighbors' numbers are off.
     */
    private static void renumber(final ContentCommands content, final String section, final List<String> ids,
            final Writes writes) {
        if (!content.applyOrder(section, ids.stream().filter(id -> !writes.lostIds.contains(id)).toList())) {
            log.warn("Could not renumber {} after adding translated sections", section);
        }
    }

    /**
     * An organization's Editable Page also gets its menu title in the language, when it has none there, translated
     * from the title in the source's language: the page's own title, or the source version's own menu title. A
     * translation INTO the page's own version leaves the menu alone (its own title always exists).
     */
    private void translateMenuTitle(final Caller caller, final Plan plan) {
        final Organization.Id org = OrgPageBootstrap.orgOf(plan.versionKey());
        final String base = PageVersions.baseOf(plan.versionKey());
        final String name = base.substring(base.lastIndexOf(':') + 1);
        final String tag = plan.target().getTag();
        try {
            final SitePageCommands orgPages = new SitePageCommands(() -> caller);
            final SitePage page = orgPages.pageOf(org.getValue(), name);
            final String from = page == null ? null : sourceTitle(page, plan);
            if (from == null || from.isBlank() || page.titles() != null && page.titles().containsKey(tag)) {
                return;
            }
            final String title = answersFor(plan, List.of(new TranslationItem(MENU_TITLE_KEY, from,
                    TextKind.PLAIN)), new Semaphore(1)).map(answers -> PageTranslation.checked(from,
                    answers.get(MENU_TITLE_KEY), TextKind.PLAIN, true)).orElse(null);
            if (title != null) {
                orgPages.setTitleIn(org.getValue(), name, tag, title);
            }
        } catch (final RuntimeException ex) {
            // The page itself is translated; a menu title that could not be set is the editor's to type.
            log.warn("Could not set the {} menu title of {}", tag, base, ex);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** The menu title in the source's language: the page's own for its own version, else that language's. */
    private static String sourceTitle(final SitePage page, final Plan plan) {
        if (plan.sourceKey().equals(PageVersions.baseOf(plan.versionKey()))) {
            return page.title();
        }
        return plan.source() == null || page.titles() == null ? null : page.titles().get(plan.source().getTag());
    }

    // ------------------------------------------------------------------ allowance

    private String month() {
        return YearMonth.now(clock.withZone(ZoneOffset.UTC)).toString();
    }

    /** Counts {@code chars} against the month's allowances, or refuses (and counts nothing) when either is used up. */
    boolean reserve(final String month, final String bucket, final int chars) {
        if (chars <= 0) {
            return true;
        }
        final String orgKey = CacheKeys.translateCharsKey(month, bucket);
        if (!within(orgKey, chars, config.getInt(KnownSettings.TRANSLATE_ORG_MONTHLY_CHARS))) {
            return false;
        }
        if (!within(CacheKeys.translateCharsKey(month, SITE_BUCKET), chars,
                config.getInt(KnownSettings.TRANSLATE_SITE_MONTHLY_CHARS))) {
            caches.get().increment(orgKey, -chars, COUNTER_TTL);
            return false;
        }
        return true;
    }

    /** Gives a job's characters back to the month's allowances (it wrote nothing). */
    private void refund(final String month, final String bucket, final int chars) {
        if (chars > 0) {
            caches.get().increment(CacheKeys.translateCharsKey(month, bucket), -chars, COUNTER_TTL);
            caches.get().increment(CacheKeys.translateCharsKey(month, SITE_BUCKET), -chars, COUNTER_TTL);
        }
    }

    /**
     * Adds {@code chars} to a counter, taking them back when that passes {@code cap}. A cache that answers nothing
     * lets the work through: the hard stop is the spending limit on the engine's account, not this count.
     */
    private boolean within(final String key, final int chars, final int cap) {
        final Optional<Long> total = caches.get().increment(key, chars, COUNTER_TTL);
        if (total.isPresent() && total.get() > cap) {
            caches.get().increment(key, -chars, COUNTER_TTL);
            return false;
        }
        return true;
    }

    /** Whose allowance a page's translation counts against: its organization's, a trip page's trip's, else shared. */
    static String bucketOf(final String versionKey) {
        final Organization.Id org = OrgPageBootstrap.orgOf(versionKey);
        if (org != null) {
            return org.getValue();
        }
        final String tripId = OrgPageBootstrap.tripOf(versionKey);
        final String orgId = tripId == null ? null
                : DAO.getInstance().getTrip(tripId, Cached.YES).map(Trip::getOrgId).orElse(null);
        return orgId == null ? SHARED_BUCKET : orgId;
    }

    // ------------------------------------------------------------------ reading the page

    /** Every row under a key (its sections, then each group's items). */
    private static List<ContentInstance> tree(final String key, final Cached cached) {
        final List<ContentInstance> rows = new ArrayList<>();
        for (final ContentInstance row : read(key, cached)) {
            rows.add(row);
            rows.addAll(read(row.getId(), cached));
        }
        return rows;
    }

    private static List<ContentInstance> read(final String section, final Cached cached) {
        return DAO.getInstance().getContentForSection(section, cached);
    }

    /**
     * The version {@code versionKey} follows for updates: the one its linked rows were made from (owner,
     * 2026-12-15: updates flow one way, from the source to the version made from it). Null when no link resolves
     * to another version of the same page: made before links, or its source was deleted or remade from it; such a
     * version is unlinked, not "everything removed".
     */
    private static String sourceKeyOf(final String versionKey, final Cached cached) {
        if (!PageVersions.isPageKey(versionKey)) {
            return null;
        }
        for (final ContentInstance row : tree(versionKey, cached)) {
            final String key = row.getSourceId() == null ? null : DAO.getInstance().getContent(row.getSourceId(),
                    cached).map(source -> pageKeyOf(source, cached)).orElse(null);
            if (key != null && !key.equals(versionKey)
                    && PageVersions.baseOf(key).equals(PageVersions.baseOf(versionKey))) {
                return key;
            }
        }
        return null;
    }

    /**
     * Each linked row's state against the version's source ({@link #sourceKeyOf}). A source row claimed twice (a
     * version row copied by hand) belongs to the first in page order; the others are unlinked, as is a row linked
     * to a row that still exists in some other version.
     */
    private static Map<String, State> computeStates(final String versionKey, final Cached cached) {
        final Map<String, State> states = new HashMap<>();
        final String sourceKey = sourceKeyOf(versionKey, cached);
        if (sourceKey == null) {
            return states;
        }
        final Map<String, ContentInstance> sources = byId(tree(sourceKey, cached));
        final Map<String, String> claimed = new HashMap<>();
        for (final ContentInstance row : tree(versionKey, cached)) {
            if (row.getSourceId() == null || claimed.putIfAbsent(row.getSourceId(), row.getId()) != null) {
                continue;
            }
            final ContentInstance source = sources.get(row.getSourceId());
            if (source != null) {
                states.put(row.getId(), PageTranslation.sourceHash(source).equals(row.getSourceHash())
                        ? State.CURRENT : State.ORIGINAL_CHANGED);
            } else if (DAO.getInstance().getContent(row.getSourceId(), cached).isEmpty()) {
                states.put(row.getId(), State.ORIGINAL_REMOVED);
            }
        }
        return states;
    }

    private static List<ContentInstance> missing(final String versionKey, final Cached cached) {
        final String sourceKey = sourceKeyOf(versionKey, cached);
        if (sourceKey == null) {
            return List.of();
        }
        final Map<String, String> counterpart = counterparts(tree(versionKey, cached));
        final List<ContentInstance> missing = new ArrayList<>();
        for (final ContentInstance source : read(sourceKey, cached)) {
            if (!counterpart.containsKey(source.getId())) {
                missing.add(source);
                continue;
            }
            read(source.getId(), cached).stream().filter(child -> !counterpart.containsKey(child.getId()))
                    .forEach(missing::add);
        }
        return missing;
    }

    /** Source row id to the version's row made from it (first claim wins). */
    private static Map<String, String> counterparts(final List<ContentInstance> versionRows) {
        final Map<String, String> counterpart = new LinkedHashMap<>();
        versionRows.stream().filter(row -> row.getSourceId() != null)
                .forEach(row -> counterpart.putIfAbsent(row.getSourceId(), row.getId()));
        return counterpart;
    }

    private static Map<String, ContentInstance> byId(final List<ContentInstance> rows) {
        final Map<String, ContentInstance> byId = new HashMap<>();
        rows.forEach(row -> byId.put(row.getId(), row));
        return byId;
    }

    /** The source a version row is linked to, when it is in the version's source ({@code sourceKey}); else null. */
    private static ContentInstance linkedSource(final String sourceKey, final ContentInstance row) {
        if (sourceKey == null || row.getSourceId() == null) {
            return null;
        }
        return DAO.getInstance().getContent(row.getSourceId(), Cached.NO)
                .filter(source -> sourceKey.equals(pageKeyOf(source, Cached.NO))).orElse(null);
    }

    /** The page key (a page's own or a version) a row belongs to: its section, or its group's; null for neither. */
    private static String pageKeyOf(final ContentInstance row, final Cached cached) {
        if (PageVersions.isPageKey(row.getSection())) {
            return row.getSection();
        }
        return DAO.getInstance().getContent(row.getSection(), cached).map(ContentInstance::getSection)
                .filter(PageVersions::isPageKey).orElse(null);
    }

    /**
     * The language a translation INTO this key writes: a version's own, or for the page's own key the page's own
     * language. Null when it is not known (an "original page", written before the site's default changed) or the key
     * is not a page's.
     */
    private static Language targetLanguageOf(final String key) {
        if (!PageVersions.isPageKey(key)) {
            return null;
        }
        final Optional<Language> marked = PageVersions.languageOf(key);
        return marked.isPresent() ? marked.get() : languageOfKey(key);
    }

    /** The language a page key is written in; null when the site no longer knows (an "original page"). */
    private static Language languageOfKey(final String key) {
        final String tag = new PageVersionCommands().languageTagOf(key);
        return tag == null || tag.isBlank() ? null : Language.forTag(tag).orElse(null);
    }

    private List<RowWork> withItems(final ContentInstance source) {
        final List<RowWork> rows = new ArrayList<>();
        rows.add(work(source));
        read(source.getId(), Cached.NO).forEach(child -> rows.add(work(child)));
        return rows;
    }

    private RowWork work(final ContentInstance source) {
        return new RowWork(source, fieldsOf(source));
    }

    /**
     * The fields of a row a translation sends and its machine hash covers: its template's translatable prompts, as
     * this class resolves the template. Public, and free of the caller (resolving a template needs none), so the
     * one-time version-link backfill ({@code migrate.VersionLinkMigration}) hashes a row exactly as the states and
     * {@link #correctedByHand} read it.
     */
    public static List<Placeholder> fieldsOf(final ContentInstance row) {
        return TranslatableFields.of(new ContentCommands().resolveTemplate(row));
    }

    private static String where(final ContentInstance source) {
        return source.getTitle() == null || source.getTitle().isBlank() ? source.getTemplateId() : source.getTitle();
    }

    /** Each field of a row left untranslated, by the label its template gives it ("" for the title). */
    private static void noteKept(final List<Kept> kept, final RowWork work, final List<String> missed) {
        for (final String field : missed) {
            final String label = work.fields().stream().filter(ph -> ph.getName().equals(field))
                    .map(Placeholder::getLabel).findFirst().orElse(PageTranslation.TITLE_FIELD);
            kept.add(new Kept(where(work.source()), label));
        }
    }

    // ------------------------------------------------------------------ job state

    /** One unit over; {@code sourceId} names its section when it was translated (null when it got no answer). */
    private void stepped(final Plan plan, final Progress tally, final String sourceId) {
        if (sourceId != null) {
            tally.finished().add(sourceId);
        }
        progress(plan.versionKey(), new Job(JobState.RUNNING, tally.done().incrementAndGet(), plan.units().size(),
                tally.kept(), null, tally.finished(), plan.sourceKey()));
    }

    private void progress(final String versionKey, final Job job) {
        caches.get().putValue(CacheKeys.translateJobKey(versionKey), writeJob(job), RUNNING_TTL);
    }

    private void finish(final String versionKey, final Job job) {
        caches.get().putValue(CacheKeys.translateJobKey(versionKey), writeJob(job), DONE_TTL);
    }

    static String writeJob(final Job job) {
        try {
            return MAPPER.writeValueAsString(job);
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException("A job always writes", ex);
        }
    }

    static Job readJob(final String json) {
        try {
            return MAPPER.readValue(json, Job.class);
        } catch (final JsonProcessingException ex) {
            log.warn("Unreadable translation job state: {}", ex.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ plumbing

    private ContentCommands content() {
        return content(callerSource.get());
    }

    private static ContentCommands content(final Caller caller) {
        final ContentCommands content = new ContentCommands();
        content.setCallerSource(() -> caller);
        return content;
    }

    private static boolean refuse(final String key, final Object... args) {
        return PageFeedback.refuse(Text.get("feedback.pageTranslate.title"), Text.get(key, args));
    }

    private static void spawn(final AuditActor actor, final Runnable job) {
        TripThreads.startAs(actor, job);
    }

    private static CacheClient sharedCache() {
        return DAO.getInstance().getCacheClient();
    }
}
