package org.paulsens.trip.migrate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.PageTranslateCommands;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentRecord;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.translate.PageTranslation;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * The version-link backfill: every rule of {@code docs/migrations/version-links.md} on rows held in memory, and a
 * rehearsal on the local store that asks the app's own translation commands what the linked rows now say.
 */
public class VersionLinkMigrationTest {

    static final String TPL = "vl-section-tpl";
    static final String TPL_ES = "vl-section-tpl-es";
    static final String SCRIPT = "a-translation-script";
    private static final String TABLE = VersionLinkMigration.TABLE;

    private final ObjectMapper mapper = DAO.getInstance().getMapper();
    private final VersionLinkMigration migration = new VersionLinkMigration(mapper, PageTranslateCommands::fieldsOf);
    private int page;

    @BeforeClass
    public void templates() {
        seedTemplates();
    }

    /**
     * A section whose words are its body and its picture's description; its tone is a class, never words. Seeded
     * once per JVM: both test classes ask, and a second save of the same template is refused as stale.
     */
    static void seedTemplates() {
        for (final String id : List.of(TPL, TPL_ES)) {
            if (DAO.getInstance().getTemplate(id, Cached.NO).isPresent()) {
                continue;
            }
            DAO.getInstance().saveTemplate(new ContentTemplate(id, 0, "VL Section", null,
                    "<section class=\"band-{{tone}}\"><img alt=\"{{alt}}\">{{body}}</section>",
                    List.of(new Placeholder("tone", Placeholder.Type.TEXT, "Tone", null, false),
                            new Placeholder("alt", Placeholder.Type.TEXT, "Description", null, false),
                            new Placeholder("body", Placeholder.Type.RICH_TEXT, "Content", null, false)),
                    null, null), 5);
            Assert.assertTrue(DAO.getInstance().getTemplate(id, Cached.NO).isPresent(), id);
        }
    }

    // ------------------------------------------------------------------ fixtures

    /** One page's rows as text, by id, the way the content table stores them. */
    static final class Page {
        final String key;
        final Map<String, String> stored = new LinkedHashMap<>();
        final List<VersionLinkMigration.Entry> entries = new ArrayList<>();
        private final ObjectMapper mapper;

        Page(final ObjectMapper mapper, final String key) {
            this.mapper = mapper;
            this.key = key;
        }

        String es() {
            return key + "@es";
        }

        ContentInstance row(final String section, final String templateId, final String title, final int position,
                final Map<String, String> values) {
            final ContentInstance row = new ContentInstance(UUID.randomUUID().toString(), section, title, templateId,
                    0, new HashMap<>(values), null, position, 1, null, SCRIPT);
            put(row);
            return row;
        }

        void put(final ContentInstance row) {
            stored.put(row.getId(), text(mapper, row));
        }

        /** A source row and the version row a script made of it, with the mapping entry for the pair. */
        ContentInstance[] pair(final String sourceSection, final String versionSection, final String title,
                final int position, final Map<String, String> words) {
            final Map<String, String> english = new HashMap<>(words);
            english.replaceAll((field, value) -> "tone".equals(field) ? value : value.replace("ES ", ""));
            final ContentInstance source = row(sourceSection, TPL, title.replace("ES ", ""), position, english);
            final ContentInstance version = row(versionSection, TPL, title, position, words);
            entries.add(entry(version, source, true));
            return new ContentInstance[] {source, version};
        }

        VersionLinkMigration.Entry entry(final ContentInstance version, final ContentInstance source,
                final boolean unchanged) {
            return new VersionLinkMigration.Entry(version.getId(), source.getId(), "es", es(), key, unchanged,
                    LedgerData.sha256(stored.get(source.getId())),
                    new VersionLinkMigration.Written(version.getTitle(), new HashMap<>(version.getValues())),
                    "stamp", false);
        }

        VersionLinkMigration.Mapping mapping() {
            return new VersionLinkMigration.Mapping(entries, List.of());
        }
    }

    static String text(final ObjectMapper mapper, final ContentInstance row) {
        try {
            return mapper.writeValueAsString(new ContentRecord(row.getId(), row, List.of()));
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Page page() {
        page++;
        return new Page(mapper, "page:shared:vl-page-" + page);
    }

    private static VersionLinkMigration.Planned planned(final VersionLinkMigration.Plan plan, final String id) {
        return plan.rows().stream().filter(row -> row.versionId().equals(id)).findFirst().orElseThrow();
    }

    private static VersionLinkMigration.Entry with(final VersionLinkMigration.Entry entry, final String versionKey,
            final boolean unchanged, final String sourceSha, final VersionLinkMigration.Written written) {
        return new VersionLinkMigration.Entry(entry.versionId(), entry.sourceId(), entry.lang(), versionKey,
                entry.sourceKey(), unchanged, sourceSha, written, entry.writtenFrom(), entry.stampMismatch());
    }

    private static Map<String, String> words(final String body) {
        return Map.of("tone", "dark", "alt", "ES Our group", "body", "<p>ES " + body + "</p>");
    }

    // ------------------------------------------------------------------ the plan

    @Test
    public void anUnchangedSourceLinksCurrentAndAChangedOneLinksChanged() {
        final Page p = page();
        final ContentInstance[] hero = p.pair(p.key, p.es(), "ES About us", 0, words("We travel"));
        final ContentInstance[] other = p.pair(p.key, p.es(), "ES More", 1, words("Later"));
        p.entries.set(1, with(p.entries.get(1), p.es(), false, p.entries.get(1).sourceSha(),
                p.entries.get(1).written()));
        final VersionLinkMigration.Plan plan = migration.plan(p.mapping(), p.stored);

        final VersionLinkMigration.Planned current = planned(plan, hero[1].getId());
        Assert.assertEquals(current.verdict(), VersionLinkMigration.Verdict.LINK_CURRENT);
        Assert.assertEquals(current.sourceHash(), PageTranslation.sourceHash(hero[0]));
        final List<Placeholder> fields = PageTranslateCommands.fieldsOf(hero[1]);
        Assert.assertEquals(fields.stream().map(Placeholder::getName).toList(), List.of("alt", "body"),
                "the app's own field list: the tone is written into a class");
        Assert.assertEquals(current.machineHash(), PageTranslation.wordsHash(hero[1], fields));
        Assert.assertFalse(current.noFields());
        Assert.assertFalse(current.corrected());
        Assert.assertEquals(current.versionSha(), LedgerData.sha256(p.stored.get(hero[1].getId())));

        final VersionLinkMigration.Planned changed = planned(plan, other[1].getId());
        Assert.assertEquals(changed.verdict(), VersionLinkMigration.Verdict.LINK_CHANGED);
        Assert.assertEquals(changed.sourceHash(), VersionLinkMigration.SOURCE_CHANGED, "never null, never real");
        Assert.assertNotEquals(changed.sourceHash().length(), PageTranslation.sourceHash(other[0]).length());
        Assert.assertEquals(plan.counts(), Map.of(VersionLinkMigration.Verdict.LINK_CURRENT, 1,
                VersionLinkMigration.Verdict.LINK_CHANGED, 1));
    }

    @Test
    public void theMachineHashIsOverTheWordsAsTheScriptWroteThem() {
        final Page p = page();
        final ContentInstance[] hero = p.pair(p.key, p.es(), "ES About us", 0, words("We travel"));
        final ContentInstance edited = hero[1].copy();
        edited.getValues().put("body", "<p>Viajamos juntos</p>");
        p.put(edited);
        final VersionLinkMigration.Planned row = planned(migration.plan(p.mapping(), p.stored), hero[1].getId());
        Assert.assertEquals(row.machineHash(), PageTranslation.wordsHash(hero[1], PageTranslateCommands.fieldsOf(
                hero[1])), "the script's words, not the row's words now");
        Assert.assertNotEquals(row.machineHash(), PageTranslation.wordsHash(edited,
                PageTranslateCommands.fieldsOf(edited)));
        Assert.assertTrue(row.corrected(), "the plan says it will read as corrected by hand");
        Assert.assertEquals(row.templateId(), TPL);
    }

    @Test
    public void groupItemsAreLinkedToo() {
        final Page p = page();
        final ContentInstance[] group = p.pair(p.key, p.es(), "ES Team", 0, Map.of());
        final ContentInstance[] item = p.pair(group[0].getId(), group[1].getId(), "ES Leader", 0, words("Ann"));
        final VersionLinkMigration.Plan plan = migration.plan(p.mapping(), p.stored);
        Assert.assertEquals(planned(plan, group[1].getId()).verdict(), VersionLinkMigration.Verdict.LINK_CURRENT);
        Assert.assertEquals(planned(plan, item[1].getId()).verdict(), VersionLinkMigration.Verdict.LINK_CURRENT);
        Assert.assertEquals(planned(plan, group[1].getId()).machineHash(),
                PageTranslation.wordsHash(group[1], List.of()));
    }

    @Test
    public void everyRowThatMustNotBeLinkedIsSkippedWithItsReason() {
        final Page p = page();
        final ContentInstance[] linked = p.pair(p.key, p.es(), "ES Linked", 0, words("a"));
        final ContentInstance done = linked[1].copy();
        done.setSourceId("someone-else");
        p.put(done);
        final ContentInstance[] gone = p.pair(p.key, p.es(), "ES Gone", 1, words("b"));
        p.stored.remove(gone[1].getId());
        final ContentInstance[] broken = p.pair(p.key, p.es(), "ES Broken", 2, words("c"));
        p.stored.put(broken[1].getId(), "{not json");
        final ContentInstance[] elsewhere = p.pair(p.key, "page:shared:another@es", "ES Elsewhere", 3, words("d"));
        final ContentInstance[] noSource = p.pair(p.key, p.es(), "ES No source", 4, words("e"));
        p.stored.remove(noSource[0].getId());
        final ContentInstance[] moved = p.pair(p.key, p.es(), "ES Moved", 5, words("f"));
        final ContentInstance movedSource = moved[0].copy();
        movedSource.setTitle("Moved, edited after the mapping");
        p.put(movedSource);
        final ContentInstance[] offPage = p.pair("page:shared:another", p.es(), "ES Off", 6, words("g"));
        final ContentInstance[] template = p.pair(p.key, p.es(), "ES Prayer", 7, words("h"));
        final ContentInstance onCopy = template[1].copy();
        onCopy.setTemplateId(TPL_ES);
        p.put(onCopy);
        final ContentInstance[] unknown = p.pair(p.key, p.es(), "ES Unknown", 8, words("i"));
        final int last = p.entries.size() - 1;
        p.entries.set(last, with(p.entries.get(last), p.es(), true, p.entries.get(last).sourceSha(), null));
        final ContentInstance[] ownKey = p.pair(p.key, p.key, "ES Own", 9, words("j"));
        p.entries.set(last + 1, with(p.entries.get(last + 1), p.key, true, p.entries.get(last + 1).sourceSha(),
                p.entries.get(last + 1).written()));
        final VersionLinkMigration.Plan plan = migration.plan(new VersionLinkMigration.Mapping(p.entries,
                List.of(new VersionLinkMigration.Unmapped("by-hand", p.es(), p.es()))), p.stored);

        Assert.assertEquals(planned(plan, linked[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_ALREADY_LINKED);
        Assert.assertEquals(planned(plan, gone[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_VERSION_MISSING);
        Assert.assertEquals(planned(plan, broken[1].getId()).verdict(), VersionLinkMigration.Verdict.SKIP_UNREADABLE);
        Assert.assertEquals(planned(plan, elsewhere[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_VERSION_NOT_ON_PAGE);
        Assert.assertEquals(planned(plan, noSource[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_SOURCE_MISSING);
        Assert.assertEquals(planned(plan, moved[1].getId()).verdict(), VersionLinkMigration.Verdict.SKIP_SOURCE_MOVED);
        Assert.assertEquals(planned(plan, offPage[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_SOURCE_NOT_ON_PAGE);
        Assert.assertEquals(planned(plan, template[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_TEMPLATE_DIFFERS, "a row on a translated template stays unlinked");
        Assert.assertEquals(planned(plan, unknown[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_WRITTEN_UNKNOWN);
        Assert.assertEquals(planned(plan, ownKey[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_SOURCE_NOT_ON_PAGE, "the page's own key is no version");
        Assert.assertEquals(planned(plan, "by-hand").verdict(), VersionLinkMigration.Verdict.SKIP_NO_MAPPING);
        Assert.assertTrue(plan.rows().stream().noneMatch(row -> row.verdict().links()));
        Assert.assertTrue(plan.rows().stream().allMatch(row -> row.sourceHash() == null && row.machineHash() == null),
                "a skipped row carries nothing to write");
    }

    /**
     * Every row of a version or none (owner, 2026-12-26): a version with one row that cannot be linked (here a row
     * on a translated template) is held back whole, and so is one holding a row the mapping
     * does not name or a row already linked; each held-back row names the row that caused it.
     */
    @Test
    public void aVersionIsLinkedWholeOrNotAtAll() {
        final Page p = page();
        final ContentInstance[] heading = p.pair(p.key, p.es(), "ES Heading", 0, words("a"));
        final ContentInstance[] text = p.pair(p.key, p.es(), "ES Text", 1, words("b"));
        final ContentInstance[] prayer = p.pair(p.key, p.es(), "ES Prayer", 2, words("c"));
        final ContentInstance onCopy = prayer[1].copy();
        onCopy.setTemplateId(TPL_ES);
        p.put(onCopy);
        final VersionLinkMigration.Plan plan = migration.plan(p.mapping(), p.stored);
        final String cause = "row " + prayer[1].getId() + ": SKIP_TEMPLATE_DIFFERS";
        for (final ContentInstance row : List.of(heading[1], text[1])) {
            Assert.assertEquals(planned(plan, row.getId()).verdict(),
                    VersionLinkMigration.Verdict.SKIP_VERSION_PARTLY_UNLINKABLE);
            Assert.assertEquals(planned(plan, row.getId()).reason(), cause);
            Assert.assertNull(planned(plan, row.getId()).machineHash(), "nothing to write");
        }
        Assert.assertEquals(planned(plan, prayer[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_TEMPLATE_DIFFERS);
        Assert.assertNull(planned(plan, prayer[1].getId()).reason());
        Assert.assertEquals(plan.counts(), Map.of(VersionLinkMigration.Verdict.SKIP_VERSION_PARTLY_UNLINKABLE, 2,
                VersionLinkMigration.Verdict.SKIP_TEMPLATE_DIFFERS, 1));

        final Page byHand = page();
        final ContentInstance[] mapped = byHand.pair(byHand.key, byHand.es(), "ES A", 0, words("a"));
        final ContentInstance added = byHand.row(byHand.es(), TPL, "ES Added by hand", 1, words("x"));
        Assert.assertEquals(planned(migration.plan(byHand.mapping(), byHand.stored), mapped[1].getId()).reason(),
                "row " + added.getId() + ": SKIP_NO_MAPPING", "a row the mapping does not name holds it back");
        Assert.assertEquals(planned(migration.plan(new VersionLinkMigration.Mapping(byHand.entries,
                List.of(new VersionLinkMigration.Unmapped(added.getId(), byHand.es(), byHand.es()))), byHand.stored),
                mapped[1].getId()).verdict(), VersionLinkMigration.Verdict.SKIP_VERSION_PARTLY_UNLINKABLE,
                "and so does one it lists as mapping to nothing");

        final Page linked = page();
        final ContentInstance[] fresh = linked.pair(linked.key, linked.es(), "ES A", 0, words("a"));
        final ContentInstance[] other = linked.pair(linked.key, linked.es(), "ES B", 1, words("b"));
        final ContentInstance done = linked.row(linked.es(), TPL, "ES Linked by the app", 2, words("b"));
        done.setSourceId(other[0].getId());
        linked.put(done);
        linked.entries.remove(1);
        Assert.assertEquals(planned(migration.plan(linked.mapping(), linked.stored), fresh[1].getId()).reason(),
                "row " + other[1].getId() + ": SKIP_NO_MAPPING", "any row not named holds the version back");
    }

    @Test
    public void aBrokenSourceIsUnreadable() {
        final Page p = page();
        final ContentInstance[] pair = p.pair(p.key, p.es(), "ES A", 0, words("a"));
        p.stored.put(pair[0].getId(), "[]");
        Assert.assertEquals(planned(migration.plan(p.mapping(), p.stored), pair[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_UNREADABLE);
    }

    @Test
    public void aSourceGoesToTheFirstRowInPageOrderAndAnExistingLinkKeepsItsOwn() {
        final Page p = page();
        final ContentInstance[] first = p.pair(p.key, p.es(), "ES First", 0, words("a"));
        final ContentInstance twin = p.row(p.es(), TPL, "ES Twin", 1, words("a"));
        // The twin comes first in the mapping file, but after the first row on the page.
        p.entries.add(0, p.entry(twin, first[0], true));
        final ContentInstance[] taken = p.pair(p.key, p.es(), "ES Taken", 2, words("b"));
        final ContentInstance linkedByHand = p.row(p.es(), TPL, "ES By hand", 3, words("b"));
        linkedByHand.setSourceId(taken[0].getId());
        p.put(linkedByHand);
        final VersionLinkMigration.Plan plan = migration.plan(p.mapping(), p.stored);
        final VersionLinkMigration.Planned kept = planned(plan, first[1].getId());
        Assert.assertEquals(kept.verdict(), VersionLinkMigration.Verdict.SKIP_VERSION_PARTLY_UNLINKABLE,
                "the first row would keep the claim, but its version is held back whole");
        Assert.assertEquals(kept.reason(), "row " + twin.getId() + ": SKIP_SOURCE_CLAIMED");
        Assert.assertEquals(planned(plan, twin.getId()).verdict(), VersionLinkMigration.Verdict.SKIP_SOURCE_CLAIMED);
        Assert.assertEquals(planned(plan, taken[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_SOURCE_CLAIMED, "a link already on the page keeps its source");
    }

    @Test
    public void claimsArePerVersionSoEachLanguageLinksTheSameSource() {
        final Page p = page();
        final ContentInstance[] es = p.pair(p.key, p.es(), "ES Hero", 0, words("a"));
        final ContentInstance hr = p.row(p.key + "@hr", TPL, "HR Hero", 0, words("a"));
        final VersionLinkMigration.Entry entry = p.entry(hr, es[0], true);
        p.entries.add(with(entry, p.key + "@hr", true, entry.sourceSha(), entry.written()));
        final VersionLinkMigration.Plan plan = migration.plan(p.mapping(), p.stored);
        Assert.assertEquals(planned(plan, es[1].getId()).verdict(), VersionLinkMigration.Verdict.LINK_CURRENT);
        Assert.assertEquals(planned(plan, hr.getId()).verdict(), VersionLinkMigration.Verdict.LINK_CURRENT);
    }

    @Test
    public void aVersionThatFollowsAnotherVersionIsLeftAlone() {
        final Page p = page();
        final ContentInstance[] pair = p.pair(p.key, p.es(), "ES A", 0, words("a"));
        final ContentInstance croatian = p.row(p.key + "@hr", TPL, "HR B", 0, words("b"));
        final ContentInstance followed = p.row(p.es(), TPL, "ES B", 1, words("b"));
        followed.setSourceId(croatian.getId());
        p.put(followed);
        Assert.assertEquals(planned(migration.plan(p.mapping(), p.stored), pair[1].getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_FOLLOWS_OTHER_VERSION);
    }

    @Test
    public void aRowTheAppWouldSpellDifferentlyIsCounted() {
        final Page p = page();
        final ContentInstance[] pair = p.pair(p.key, p.es(), "ES Ni\u00f1o", 0, words("a"));
        p.stored.put(pair[1].getId(), p.stored.get(pair[1].getId()).replace("\u00f1", "\\u00f1"));
        Assert.assertTrue(planned(migration.plan(p.mapping(), p.stored), pair[1].getId()).respelled());
        Assert.assertFalse(planned(migration.plan(p.mapping(), Map.of(pair[0].getId(), p.stored.get(pair[0].getId()),
                pair[1].getId(), text(mapper, pair[1]))), pair[1].getId()).respelled());
    }

    // ------------------------------------------------------------------ apply and rollback

    @Test
    public void applyAddsOnlyTheThreeFieldsAndRollbackTakesThemOut() throws JsonProcessingException {
        final Page p = page();
        final ContentInstance[] pair = p.pair(p.key, p.es(), "ES A", 0, words("a"));
        final VersionLinkMigration.Plan plan = migration.plan(p.mapping(), p.stored);
        final HtmlCleanCli.MemoryRows rows = new HtmlCleanCli.MemoryRows(Map.of(TABLE, p.stored));
        final List<VersionLinkMigration.Applied> seen = new ArrayList<>();

        final VersionLinkMigration.Outcome dry = migration.apply(plan, rows, false, seen::add);
        Assert.assertEquals(dry.done().size(), 1);
        Assert.assertEquals(rows.read(TABLE).get(pair[1].getId()), p.stored.get(pair[1].getId()), "a dry run");
        Assert.assertTrue(seen.isEmpty());

        final VersionLinkMigration.Outcome outcome = migration.apply(plan, rows, true, seen::add);
        Assert.assertEquals(outcome.refused(), List.of());
        Assert.assertEquals(seen, outcome.done());
        final String after = rows.read(TABLE).get(pair[1].getId());
        final JsonNode tree = mapper.readTree(after);
        final ObjectNode current = (ObjectNode) tree.get("current");
        Assert.assertEquals(current.get("sourceId").asText(), pair[0].getId());
        Assert.assertEquals(current.get("sourceHash").asText(), planned(plan, pair[1].getId()).sourceHash());
        Assert.assertEquals(current.get("machineHash").asText(), planned(plan, pair[1].getId()).machineHash());
        current.remove(List.of("sourceId", "sourceHash", "machineHash"));
        Assert.assertEquals(tree, mapper.readTree(p.stored.get(pair[1].getId())),
                "nothing else changes: no version, date or history");
        Assert.assertEquals(migration.apply(plan, rows, true, seen::add).refused().size(), 1,
                "a second apply finds the row changed since the plan");

        final List<VersionLinkMigration.Applied> back = new ArrayList<>();
        Assert.assertEquals(migration.rollback(outcome.done(), rows, false, back::add).done().size(), 1);
        Assert.assertEquals(rows.read(TABLE).get(pair[1].getId()), after, "a dry rollback writes nothing");
        final VersionLinkMigration.Outcome undone = migration.rollback(outcome.done(), rows, true, back::add);
        Assert.assertEquals(undone.refused(), List.of());
        Assert.assertEquals(rows.read(TABLE).get(pair[1].getId()), p.stored.get(pair[1].getId()),
                "the row's own bytes come back");
        final VersionLinkMigration.Outcome again = migration.rollback(outcome.done(), rows, true, back::add);
        Assert.assertEquals(again.done(), List.of(), "a row back as it was is passed over");
        Assert.assertEquals(again.refused(), List.of());
    }

    /** Rows that answer from {@code now} and write through {@code write}, for the failures a store can give. */
    private static HtmlCleanMigration.Rows rowsOver(final Map<String, String> now,
            final Predicate<String> write) {
        return new HtmlCleanMigration.Rows() {
            @Override
            public Map<String, String> read(final String table) {
                return new HashMap<>(now);
            }

            @Override
            public boolean replace(final String table, final String rowId, final String expected,
                    final String replacement) {
                if (!expected.equals(now.get(rowId)) || !write.test(rowId)) {
                    return false;
                }
                now.put(rowId, replacement);
                return true;
            }
        };
    }

    /** Two versions of one page, three rows in Spanish and one in Croatian, planned whole. */
    private record TwoVersions(Page page, ContentInstance[][] es, ContentInstance[] hr,
            VersionLinkMigration.Plan plan) {
    }

    private TwoVersions twoVersions() {
        final Page p = page();
        final ContentInstance[][] es = {p.pair(p.key, p.es(), "ES A", 0, words("a")),
            p.pair(p.key, p.es(), "ES B", 1, words("b")), p.pair(p.key, p.es(), "ES C", 2, words("c"))};
        final ContentInstance hr = p.row(p.key + "@hr", TPL, "HR A", 0, words("a"));
        final VersionLinkMigration.Entry entry = p.entry(hr, es[0][0], true);
        p.entries.add(with(entry, p.key + "@hr", true, entry.sourceSha(), entry.written()));
        final VersionLinkMigration.Plan plan = migration.plan(p.mapping(), p.stored);
        Assert.assertEquals(plan.counts(), Map.of(VersionLinkMigration.Verdict.LINK_CURRENT, 4));
        return new TwoVersions(p, es, new ContentInstance[] {hr}, plan);
    }

    /** One row of a version moved since the plan: nothing of that version is written, the other version is. */
    @Test
    public void applyRefusesAWholeVersionWhenOneRowOrSourceMovedOrARowWasAdded() {
        for (int scenario = 0; scenario < 3; scenario++) {
            final TwoVersions two = twoVersions();
            final Map<String, String> now = new HashMap<>(two.page().stored);
            final String expected;
            if (scenario == 0) {
                final String id = two.es()[1][1].getId();
                now.put(id, now.get(id).replace("ES B", "ES B, edited"));
                expected = "row " + id + " changed or went since the plan";
            } else if (scenario == 1) {
                final String id = two.es()[2][0].getId();
                now.put(id, now.get(id).replace("\"C\"", "\"C, edited\""));
                expected = "the source " + id + " of row " + two.es()[2][1].getId() + " changed";
            } else {
                final ContentInstance added = two.page().row(two.page().es(), TPL, "ES Added", 3, Map.of());
                now.put(added.getId(), two.page().stored.get(added.getId()));
                expected = "row " + added.getId() + " was added since the plan";
            }
            final Map<String, String> before = new HashMap<>(now);
            final List<VersionLinkMigration.Applied> recorded = new ArrayList<>();
            final VersionLinkMigration.Outcome outcome = migration.apply(two.plan(), rowsOver(now, id -> true), true,
                    recorded::add);
            Assert.assertEquals(outcome.refused().size(), 1, outcome.refused().toString());
            Assert.assertTrue(outcome.refused().get(0).startsWith("version " + two.page().es() + ": " + expected),
                    outcome.refused().get(0));
            for (final ContentInstance[] pair : two.es()) {
                Assert.assertEquals(now.get(pair[1].getId()), before.get(pair[1].getId()), "nothing of it written");
            }
            Assert.assertEquals(outcome.done().stream().map(VersionLinkMigration.Applied::versionId).toList(),
                    List.of(two.hr()[0].getId()), "the other version is written");
            Assert.assertEquals(recorded, outcome.done());
        }
    }

    // ------------------------------------------------------------------ every way a write can end
    // One test per row of the outcome table in docs/migrations/version-links.md. Each ends with the version whole
    // (all of it linked, or none), or with the version named and the advice followed until it is whole.

    /** How a scripted store answers one conditional write. */
    private enum Answer {
        /** Writes when the row holds what is expected, and says so. */
        WRITE,
        /** Writes nothing and says false: someone saved the row. */
        REFUSE,
        /** Someone saves the row (a typo fixed), then the write is refused. */
        EDITED_THEN_REFUSE,
        /** Writes, then says false: the answer was lost and the SDK's retry failed its condition. */
        LOST,
        /** Writes nothing and throws. */
        THROW,
        /** Writes, then throws: the answer was lost. */
        LAND_THROW,
        /** Throws, and from now on every call does, reads included: the store is gone for good. */
        FAIL_FOR_GOOD
    }

    /** A store whose answer to each conditional write is scripted by call number (from 0) and row. */
    private static final class Scripted implements HtmlCleanMigration.Rows {
        private final Map<String, String> now;
        private final BiFunction<Integer, String, Answer> script;
        private int calls;
        private boolean readFails;

        Scripted(final Map<String, String> now, final BiFunction<Integer, String, Answer> script) {
            this.now = now;
            this.script = script;
        }

        @Override
        public Map<String, String> read(final String table) {
            if (readFails) {
                throw new IllegalStateException("the table is unreachable");
            }
            return new HashMap<>(now);
        }

        @Override
        public boolean replace(final String table, final String rowId, final String expected,
                final String replacement) {
            final Answer answer = script.apply(calls++, rowId);
            final boolean matches = expected.equals(now.get(rowId));
            if (matches && (answer == Answer.WRITE || answer == Answer.LOST || answer == Answer.LAND_THROW)) {
                now.put(rowId, replacement);
            }
            if (answer == Answer.EDITED_THEN_REFUSE) {
                now.put(rowId, now.get(rowId).replace("ES ", "ES (edited) "));
            }
            readFails |= answer == Answer.FAIL_FOR_GOOD;
            if (answer == Answer.THROW || answer == Answer.LAND_THROW || answer == Answer.FAIL_FOR_GOOD) {
                throw new IllegalStateException("the answer was lost");
            }
            return answer == Answer.WRITE && matches;
        }
    }

    private static List<String> ids(final ContentInstance[][] pairs) {
        return Arrays.stream(pairs).map(pair -> pair[1].getId()).toList();
    }

    /** A report write that fails at one row, as a full disk makes it. */
    private static void diskFullAt(final String id, final VersionLinkMigration.Applied row) {
        if (row.versionId().equals(id)) {
            throw new UncheckedIOException(new IOException("disk full"));
        }
    }

    /** Records each row until the run is killed at one: an Error no recovery code catches. */
    private static void recordUntilKilledAt(final String id, final VersionLinkMigration.Applied row,
            final List<VersionLinkMigration.Applied> report) {
        if (row.versionId().equals(id)) {
            throw new OutOfMemoryError("killed");
        }
        report.add(row);
    }

    /** Every Spanish row as the plan found it: the version is whole, none of it linked. */
    private static void assertNoneLinked(final TwoVersions two, final Map<String, String> now) {
        for (final String id : ids(two.es())) {
            Assert.assertEquals(now.get(id), two.page().stored.get(id), "row " + id + " as before");
        }
    }

    /** Every Spanish row holds a link to its own source: the version is whole, all of it linked. */
    private void assertAllLinked(final TwoVersions two, final Map<String, String> now) {
        final Map<String, ContentInstance> parsed = new HashMap<>();
        for (final ContentInstance[] pair : two.es()) {
            final ContentRecord record;
            try {
                record = mapper.readValue(now.get(pair[1].getId()), ContentRecord.class);
            } catch (final JsonProcessingException ex) {
                throw new IllegalStateException(ex);
            }
            parsed.put(pair[1].getId(), record.getCurrent());
            Assert.assertEquals(record.getCurrent().getSourceId(), pair[0].getId(), "row " + pair[1].getId());
        }
        Assert.assertEquals(parsed.size(), 3);
    }

    /** The advice that finishes a version an apply left in part: plan again, then apply. */
    private void planAndApplyAgain(final TwoVersions two, final Map<String, String> now,
            final List<VersionLinkMigration.Applied> report) {
        final VersionLinkMigration.Plan again = migration.plan(two.page().mapping(), now);
        final VersionLinkMigration.Outcome outcome = migration.apply(again, rowsOver(now, id -> true), true,
                report::add);
        Assert.assertEquals(outcome.refused(), List.of(), "the advice converges");
        assertAllLinked(two, now);
    }

    /** Outcome 3: a write is refused (someone saved it): the rows written before it are put back. */
    @Test
    public void aRefusedWritePutsBackTheRowsOfItsVersion() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String third = two.es()[2][1].getId();
        final VersionLinkMigration.Outcome outcome = migration.apply(two.plan(),
                new Scripted(now, (call, id) -> id.equals(third) && call == 2 ? Answer.REFUSE : Answer.WRITE), true,
                applied -> { });
        assertNoneLinked(two, now);
        Assert.assertEquals(outcome.refused().size(), 1, outcome.refused().toString());
        Assert.assertTrue(outcome.refused().get(0).startsWith("version " + two.page().es() + ": row " + third
                + " was refused by the store"), outcome.refused().get(0));
        Assert.assertTrue(outcome.refused().get(0).contains("nothing of it was left changed ("
                + VersionLinkMigration.PLAN_AGAIN + ")"), outcome.refused().get(0));
        Assert.assertEquals(outcome.done().stream().map(VersionLinkMigration.Applied::versionId).toList(),
                List.of(two.hr()[0].getId()), "the Croatian version is written on its own");
    }

    /** Outcome 4: a write lands but answers false (its answer lost, the retry refused): it is put back too. */
    @Test
    public void aWriteThatLandedButAnsweredFalseIsPutBackToo() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String third = two.es()[2][1].getId();
        final VersionLinkMigration.Outcome outcome = migration.apply(two.plan(),
                new Scripted(now, (call, id) -> id.equals(third) && call == 2 ? Answer.LOST : Answer.WRITE), true,
                applied -> { });
        assertNoneLinked(two, now);
        Assert.assertTrue(outcome.refused().get(0).contains("its answer was lost"), outcome.refused().get(0));
        Assert.assertTrue(outcome.refused().get(0).contains("nothing of it was left changed"));
    }

    /**
     * Outcome 5: a write throws, having landed: the report names the row because it is recorded BEFORE the write,
     * the row and the version's earlier rows are put back, and the run stops.
     */
    @Test
    public void aWriteThatThrowsIsRecordedFirstAndPutBack() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String second = two.es()[1][1].getId();
        final List<VersionLinkMigration.Applied> recorded = new ArrayList<>();
        final IllegalStateException failure = Assert.expectThrows(IllegalStateException.class,
                () -> migration.apply(two.plan(), new Scripted(now, (call, id) -> call == 1 ? Answer.LAND_THROW
                        : Answer.WRITE), true, recorded::add));
        Assert.assertTrue(failure.getMessage().startsWith("version " + two.page().es() + ": the write of row "
                + second + " failed (the answer was lost); nothing of it was left changed"), failure.getMessage());
        Assert.assertTrue(recorded.stream().anyMatch(row -> row.versionId().equals(second)),
                "the report names the row whose write threw");
        assertNoneLinked(two, now);
        Assert.assertTrue(migration.rollback(recorded, rowsOver(now, id -> true), true, applied -> { }).done()
                .isEmpty(), "a rollback of that report finds every row as it was, and passes over them");
    }

    /** Outcome 6: the report entry cannot be written (a full disk): that row is never written, the rest go back. */
    @Test
    public void aReportThatCannotBeWrittenStopsTheRowAndPutsBackTheVersion() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String second = two.es()[1][1].getId();
        final IllegalStateException failure = Assert.expectThrows(IllegalStateException.class,
                () -> migration.apply(two.plan(), rowsOver(now, id -> true), true, row -> diskFullAt(second, row)));
        Assert.assertTrue(failure.getMessage().contains("the report entry of row " + second + " failed"),
                failure.getMessage());
        assertNoneLinked(two, now);
    }

    /**
     * Outcome 7: a put-back is refused (someone saved that row meanwhile): the version is named as in part, and
     * following the advice (plan again, then apply) makes it whole. A rollback, by contrast, refuses it and says so.
     */
    @Test
    public void aRefusedPutBackNamesTheVersionAndTheAdviceFinishesIt() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String first = two.es()[0][1].getId();
        final String third = two.es()[2][1].getId();
        final List<VersionLinkMigration.Applied> report = new ArrayList<>();
        final VersionLinkMigration.Outcome outcome = migration.apply(two.plan(), new Scripted(now, (call, id) ->
                id.equals(third) ? Answer.REFUSE : id.equals(first) && call > 2 ? Answer.EDITED_THEN_REFUSE
                        : Answer.WRITE), true, report::add);
        Assert.assertTrue(outcome.refused().get(0).endsWith("the version is in part, row(s) " + first
                + " not as before: " + VersionLinkMigration.PLAN_AGAIN), outcome.refused().get(0));
        final VersionLinkMigration.Outcome rollback = migration.rollback(report, rowsOver(now, id -> true), true,
                row -> { });
        Assert.assertEquals(rollback.refused(), List.of("version " + two.page().es() + ": row " + first
                + " is linked, and not as these reports wrote it; nothing of it rolled back, the version is linked"
                + " in part: " + VersionLinkMigration.PLAN_AGAIN), "the rollback refuses, and says so truly");
        planAndApplyAgain(two, now, report);
    }

    /** Outcome 8: a put-back lands but answers false: the table is read back, and the version is whole. */
    @Test
    public void aPutBackWhoseAnswerWasLostIsReadBackAsDone() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String second = two.es()[1][1].getId();
        final String third = two.es()[2][1].getId();
        final VersionLinkMigration.Outcome outcome = migration.apply(two.plan(), new Scripted(now, (call, id) ->
                id.equals(third) ? Answer.REFUSE : id.equals(second) && call > 2 ? Answer.LOST : Answer.WRITE), true,
                applied -> { });
        assertNoneLinked(two, now);
        Assert.assertTrue(outcome.refused().get(0).contains("nothing of it was left changed"),
                outcome.refused().get(0));
    }

    /**
     * Outcome 9: the store fails for good after the first write (credentials expired): every put-back is tried and
     * fails, the state cannot be read back, the version is named with the advice; once the store answers again the
     * advice makes it whole.
     */
    @Test
    public void aStoreThatFailsForGoodNamesTheVersionAndTheAdviceFinishesIt() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final List<VersionLinkMigration.Applied> report = new ArrayList<>();
        final Scripted store = new Scripted(now, (call, id) -> call == 0 ? Answer.WRITE : Answer.FAIL_FOR_GOOD);
        final IllegalStateException failure = Assert.expectThrows(IllegalStateException.class,
                () -> migration.apply(two.plan(), store, true, report::add));
        Assert.assertTrue(failure.getMessage().contains("its state could not be read back (the table is"
                + " unreachable), so it may be in part: " + VersionLinkMigration.PLAN_AGAIN), failure.getMessage());
        Assert.assertTrue(failure.getMessage().contains("the put-back of row " + two.es()[0][1].getId()
                + " failed"), failure.getMessage());
        planAndApplyAgain(two, now, report);
    }

    /**
     * Outcome 10: the run dies between two steps (killed, out of memory): no message at all, but the report names
     * every row it may have written. Planning and applying again finishes the version (F1); rolling back with BOTH
     * reports unlinks it whole, and with only the first it refuses, because the version holds links the first does
     * not name.
     */
    @Test
    public void aRunThatDiesPartWayIsFinishedByTheAdviceOrRolledBackWithEveryReport() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String third = two.es()[2][1].getId();
        final List<VersionLinkMigration.Applied> first = new ArrayList<>();
        Assert.expectThrows(OutOfMemoryError.class, () -> migration.apply(two.plan(), rowsOver(now, id -> true),
                true, row -> recordUntilKilledAt(third, row, first)));
        Assert.assertEquals(first.size(), 2, "the two rows written before it died are in the report");
        final List<VersionLinkMigration.Applied> second = new ArrayList<>();
        planAndApplyAgain(two, now, second);
        final VersionLinkMigration.Outcome partial = migration.rollback(first, rowsOver(now, id -> true), true,
                row -> { });
        Assert.assertTrue(partial.refused().get(0).contains("row " + third + " is linked, and not as these reports"
                + " wrote it; nothing of it rolled back, the version is linked whole"), partial.refused().toString());
        final List<VersionLinkMigration.Applied> both = new ArrayList<>(first);
        both.addAll(second);
        Assert.assertEquals(migration.rollback(both, rowsOver(now, id -> true), true, row -> { }).refused(),
                List.of());
        assertNoneLinked(two, now);
    }

    /** Rollback: a row saved since the apply leaves its whole version linked, never unlinked in part. */
    @Test
    public void rollbackLeavesAWholeVersionLinkedWhenOneOfItsRowsWasSavedSince() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final VersionLinkMigration.Outcome applied = migration.apply(two.plan(), rowsOver(now, id -> true), true,
                row -> { });
        Assert.assertEquals(applied.done().size(), 4);
        final String edited = two.es()[1][1].getId();
        now.put(edited, now.get(edited).replace("ES B", "ES B, updated"));
        final Map<String, String> linked = new HashMap<>(now);
        final VersionLinkMigration.Outcome outcome = migration.rollback(applied.done(), rowsOver(now, id -> true),
                true, row -> { });
        Assert.assertEquals(outcome.refused(), List.of("version " + two.page().es() + ": row " + edited
                + " is linked, and not as these reports wrote it; nothing of it rolled back, the version is linked"
                + " whole"));
        for (final String id : ids(two.es())) {
            Assert.assertEquals(now.get(id), linked.get(id), "left linked");
        }
        Assert.assertEquals(now.get(two.hr()[0].getId()), two.page().stored.get(two.hr()[0].getId()),
                "the other version is rolled back");
    }

    /** Rollback: a linked row the app added to the version since (Add and translate) holds the version back. */
    @Test
    public void rollbackLeavesAVersionLinkedWhenTheAppAddedALinkedRowSince() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final VersionLinkMigration.Outcome applied = migration.apply(two.plan(), rowsOver(now, id -> true), true,
                row -> { });
        final ContentInstance added = two.page().row(two.page().es(), TPL, "ES Added and translated", 3, Map.of());
        added.setSourceId(two.es()[0][0].getId());
        two.page().put(added);
        now.put(added.getId(), two.page().stored.get(added.getId()));
        final VersionLinkMigration.Outcome outcome = migration.rollback(applied.done(), rowsOver(now, id -> true),
                true, row -> { });
        Assert.assertEquals(outcome.refused(), List.of("version " + two.page().es() + ": row " + added.getId()
                + " is linked, and not as these reports wrote it; nothing of it rolled back, the version is linked"
                + " whole"));
        assertAllLinked(two, now);
    }

    /** Rollback: a restore refused part way re-links the rows already unlinked, so the version stays linked whole. */
    @Test
    public void aRollbackRefusedPartWayLeavesTheVersionLinkedWhole() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final VersionLinkMigration.Outcome applied = migration.apply(two.plan(), rowsOver(now, id -> true), true,
                row -> { });
        final String third = two.es()[2][1].getId();
        final VersionLinkMigration.Outcome outcome = migration.rollback(applied.done(), new Scripted(now,
                (call, id) -> id.equals(third) && call == 2 ? Answer.REFUSE : Answer.WRITE), true, row -> { });
        Assert.assertTrue(outcome.refused().get(0).contains("nothing of it was left changed ("
                + VersionLinkMigration.ROLL_BACK_AGAIN + ")"), outcome.refused().toString());
        assertAllLinked(two, now);
        Assert.assertEquals(migration.rollback(applied.done(), rowsOver(now, id -> true), true, row -> { })
                .refused(), List.of(), "the advice: run the rollback again");
        assertNoneLinked(two, now);
    }

    /**
     * A version an interrupted run left linked in part is finished by planning again: a row that holds the link to
     * its own mapped source counts as done and holds nothing back; a link to another source still does.
     */
    @Test
    public void aRowLinkedBeforeToItsOwnSourceCountsAsDone() {
        final TwoVersions two = twoVersions();
        final Map<String, String> now = new HashMap<>(two.page().stored);
        final String first = two.es()[0][1].getId();
        final VersionLinkMigration.Planned planned = planned(two.plan(), first);
        now.put(first, migration.linked(now.get(first), planned));
        final VersionLinkMigration.Plan again = migration.plan(two.page().mapping(), now);
        Assert.assertEquals(planned(again, first).verdict(), VersionLinkMigration.Verdict.LINKED_BEFORE);
        Assert.assertEquals(planned(again, two.es()[1][1].getId()).verdict(),
                VersionLinkMigration.Verdict.LINK_CURRENT);
        final VersionLinkMigration.Outcome outcome = migration.apply(again, rowsOver(now, id -> true), true,
                row -> { });
        Assert.assertEquals(outcome.refused(), List.of());
        Assert.assertEquals(outcome.done().size(), 3, "the two other Spanish rows and the Croatian one");

        final String moved = two.es()[1][1].getId();
        final Map<String, String> elsewhere = new HashMap<>(two.page().stored);
        final VersionLinkMigration.Planned other = planned(two.plan(), moved);
        elsewhere.put(moved, migration.linked(elsewhere.get(moved), new VersionLinkMigration.Planned(moved,
                other.versionKey(), "another-source", other.verdict(), null, null, null, "h", "m", null, false,
                false, false, false, null)));
        Assert.assertEquals(planned(migration.plan(two.page().mapping(), elsewhere), moved).verdict(),
                VersionLinkMigration.Verdict.SKIP_ALREADY_LINKED);
    }

    @Test
    public void aRowThatNoLongerReadsCannotBeLinked() {
        final VersionLinkMigration.Planned row = new VersionLinkMigration.Planned("x", "page:a@es", "y",
                VersionLinkMigration.Verdict.LINK_CURRENT, TPL, null, null, "h", "m", "stamp", false, false, false,
                false, null);
        Assert.assertThrows(IllegalStateException.class, () -> migration.linked("{oops", row));
    }

    // ------------------------------------------------------------------ the rehearsal

    /**
     * The whole backfill on the local store, then the app's own answers: a section whose original is unchanged is
     * up to date, one whose original changed offers its update, only the section someone corrected since the
     * script wrote it reads as corrected by hand; and a version holding a section on a translated template (the
     * translated-template shape) stays unlinked WHOLE, so it offers nothing, never "Add and translate" for that
     * section.
     */
    @Test
    public void aRehearsalOnTheLocalStoreGivesTheStatesTheOwnerExpects() {
        final String key = "page:shared:vl-rehearsal-" + UUID.randomUUID();
        final ContentInstance hero = saved(key, TPL, "About us", 0, english("We travel"));
        final ContentInstance news = saved(key, TPL, "News", 1, english("Soon"));
        final ContentInstance team = saved(key, TPL, "Team", 2, Map.of());
        final ContentInstance leader = saved(team.getId(), TPL, "Leader", 0, english("Ann"));
        final String dm = "page:shared:vl-rehearsal-dm-" + UUID.randomUUID();
        final ContentInstance intro = saved(dm, TPL, "Intro", 0, english("Pray"));
        final ContentInstance prayer = saved(dm, TPL, "Prayer", 1, english("Amen"));

        final ContentInstance heroEs = saved(key + "@es", TPL, "ES About us", 0, words("We travel"));
        final ContentInstance newsEs = saved(key + "@es", TPL, "ES News", 1, words("Soon"));
        final ContentInstance teamEs = saved(key + "@es", TPL, "ES Team", 2, Map.of());
        final ContentInstance leaderEs = saved(teamEs.getId(), TPL, "ES Leader", 0, words("Ann"));
        final ContentInstance introEs = saved(dm + "@es", TPL, "ES Intro", 0, words("Pray"));
        final ContentInstance prayerEs = saved(dm + "@es", TPL_ES, "ES Prayer", 1, words("Amen"));

        // Since the script ran: the English news was edited, and someone corrected the Spanish leader.
        final ContentInstance newsNow = news.copy();
        newsNow.getValues().put("body", "<p>Next month</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(newsNow, 5));
        final ContentInstance leaderNow = leaderEs.copy();
        leaderNow.getValues().put("body", "<p>Ana, nuestra gu\u00eda</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(leaderNow, 5));

        final PageTranslateCommands app = new PageTranslateCommands();
        app.setCallerSource(VersionLinkMigrationTest::siteAdmin);
        final String es = key + "@es";
        Assert.assertTrue(app.madeBeforeLinks(es), "before: the version offers nothing per section");
        Assert.assertNull(app.stateOf(es, heroEs.getId()));
        final String dmEs = dm + "@es";
        Assert.assertTrue(app.madeBeforeLinks(dmEs));

        final HtmlCleanCli.DaoRows live = new HtmlCleanCli.DaoRows();
        final Map<String, String> stored = live.read(TABLE);
        final List<VersionLinkMigration.Entry> entries = new ArrayList<>();
        entries.add(mapped(key, heroEs, hero, true, stored));
        entries.add(mapped(key, newsEs, news, false, stored));
        entries.add(mapped(key, teamEs, team, true, stored));
        entries.add(mapped(key, leaderEs, leader, true, stored));
        entries.add(mapped(dm, introEs, intro, true, stored));
        entries.add(mapped(dm, prayerEs, prayer, true, stored));
        final VersionLinkMigration.Plan plan = migration.plan(new VersionLinkMigration.Mapping(entries, List.of()),
                stored);
        Assert.assertEquals(planned(plan, prayerEs.getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_TEMPLATE_DIFFERS);
        Assert.assertEquals(planned(plan, introEs.getId()).verdict(),
                VersionLinkMigration.Verdict.SKIP_VERSION_PARTLY_UNLINKABLE);
        final VersionLinkMigration.Outcome outcome = migration.apply(plan, live, true, applied -> { });
        Assert.assertEquals(outcome.refused(), List.of());
        Assert.assertEquals(outcome.done().size(), 4);
        // The app reads the rows through the content cache. In production the wrapper drops it after a write and
        // the next read rebuilds it; the local store has no rebuild after a clear (it would empty every page for
        // the rest of the suite), so the test puts each written row back into the section's cache entry itself.
        outcome.done().forEach(row -> recache(row.versionId()));

        Assert.assertEquals(app.sourceOf(es), key, "the version now follows its page");
        Assert.assertEquals(app.stateOf(es, heroEs.getId()), PageTranslateCommands.State.CURRENT);
        Assert.assertEquals(app.stateOf(es, newsEs.getId()), PageTranslateCommands.State.ORIGINAL_CHANGED);
        Assert.assertEquals(app.stateOf(es, teamEs.getId()), PageTranslateCommands.State.CURRENT);
        Assert.assertEquals(app.stateOf(es, leaderEs.getId()), PageTranslateCommands.State.CURRENT);
        Assert.assertFalse(app.correctedByHand(heroEs.getId()));
        Assert.assertFalse(app.correctedByHand(newsEs.getId()));
        Assert.assertFalse(app.correctedByHand(teamEs.getId()));
        Assert.assertTrue(app.correctedByHand(leaderEs.getId()), "edited since the script wrote it");
        Assert.assertEquals(app.missing(es), List.of(), "every section of the original has its counterpart");
        Assert.assertFalse(app.madeBeforeLinks(es));
        // The translated-template shape: nothing of it was written, so it follows nothing and offers no new section.
        Assert.assertNull(app.sourceOf(dmEs));
        Assert.assertNull(app.stateOf(dmEs, introEs.getId()));
        Assert.assertNull(app.stateOf(dmEs, prayerEs.getId()));
        Assert.assertEquals(app.missing(dmEs), List.of(), "no \"Add and translate\" for the translated template's row");
        Assert.assertTrue(app.madeBeforeLinks(dmEs), "still a version made before links, as a whole");
        Assert.assertFalse(app.correctedByHand(introEs.getId()));
        final ContentInstance stillV1 = DAO.getInstance().getContent(heroEs.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(stillV1.getVersion(), 1, "no version bump");
        Assert.assertEquals(DAO.getInstance().getContentRecord(leaderEs.getId(), Cached.NO).orElseThrow()
                .getPrevious().size(), 1, "no history entry");

        Assert.assertEquals(migration.rollback(outcome.done(), live, true, applied -> { }).refused(), List.of());
        outcome.done().forEach(row -> recache(row.versionId()));
        Assert.assertNull(new PageTranslateCommands().stateOf(es, heroEs.getId()), "rolled back: unlinked again");
    }

    /** The content cache's entry for one row, rewritten from the table, as a rebuild would write it. */
    private void recache(final String id) {
        final ContentInstance row = DAO.getInstance().getContentRecord(id, Cached.NO).orElseThrow().getCurrent();
        try {
            Assert.assertTrue(DAO.getInstance().getCacheClient().putHashField(CacheKeys.CONTENT_PREFIX
                    + row.getSection(), id, mapper.writeValueAsString(row)));
        } catch (final JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static Caller siteAdmin() {
        final Person.Id who = Person.Id.from("vl-site-admin");
        return new Caller(who, true, new AuditActor("vl-site-admin@example.com", who.getValue()),
                new PrivilegeCommands());
    }

    private static Map<String, String> english(final String body) {
        return Map.of("tone", "dark", "alt", "Our group", "body", "<p>" + body + "</p>");
    }

    private static ContentInstance saved(final String section, final String templateId, final String title,
            final int position, final Map<String, String> values) {
        final ContentInstance row = new ContentInstance(UUID.randomUUID().toString(), section, title, templateId, 0,
                new HashMap<>(values), null, position, 0, null, SCRIPT);
        Assert.assertTrue(DAO.getInstance().saveContent(row, 5));
        return DAO.getInstance().getContent(row.getId(), Cached.NO).orElseThrow();
    }

    /** The entry the account's mapper gives for a pair: the version row as the script wrote it. */
    private static VersionLinkMigration.Entry mapped(final String key, final ContentInstance version,
            final ContentInstance source, final boolean unchanged, final Map<String, String> stored) {
        return new VersionLinkMigration.Entry(version.getId(), source.getId(), "es", key + "@es", key, unchanged,
                LedgerData.sha256(stored.get(source.getId())),
                new VersionLinkMigration.Written(version.getTitle(), new HashMap<>(version.getValues())), "stamp",
                false);
    }
}
