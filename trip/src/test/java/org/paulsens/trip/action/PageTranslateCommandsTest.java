package org.paulsens.trip.action;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.NoopCacheClient;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.SitePage;
import org.paulsens.trip.translate.FakeTranslator;
import org.paulsens.trip.translate.PageTranslation;
import org.paulsens.trip.translate.PageTranslator;
import org.paulsens.trip.translate.TextKind;
import org.paulsens.trip.translate.TranslationException;
import org.paulsens.trip.translate.TranslationItem;
import org.paulsens.trip.translate.TranslationRequest;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * A page's automatic translation end to end on the local engine: the structure and every setting copied, the
 * words translated, each row linked to its source, and the per-section updates after the original changes.
 */
public class PageTranslateCommandsTest {

    private static final Person.Id EDITOR = Person.Id.from("pt-content-admin");
    private static final Person.Id NOBODY = Person.Id.from("pt-nobody");
    private static final String SECTION_TPL = "pt-section-tpl";
    private static final String GROUP_TPL = "pt-group-tpl";
    private static final String PICTURE = "https://media.example.test/group.jpg";

    private final InMemoryCacheClient cache = new InMemoryCacheClient();
    private final List<String> started = new ArrayList<>();
    private ConfigCommands config;
    private int page;

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
        final PrivilegeCommands priv = new PrivilegeCommands();
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.CONTENT_ADMIN, "pt content admins", null,
                List.of(EDITOR)));
        Assert.assertTrue(DAO.getInstance().saveTemplate(new ContentTemplate(SECTION_TPL, 0, "PT Section", null,
                "<section class=\"band-{{tone}}\"><img src=\"{{picture}}\" alt=\"{{alt}}\">{{body}}</section>",
                List.of(new Placeholder("tone", Placeholder.Type.TEXT, "Tone", null, false),
                        new Placeholder("picture", Placeholder.Type.IMAGE_URL, "Picture", null, false),
                        new Placeholder("alt", Placeholder.Type.TEXT, "Description", null, false),
                        new Placeholder("body", Placeholder.Type.RICH_TEXT, "Content", null, false)),
                null, null), 5));
        Assert.assertTrue(DAO.getInstance().saveTemplate(new ContentTemplate(GROUP_TPL, 0, "PT Group", null,
                "<ul>{{child}}</ul>", List.of(), null, null), 5));
    }

    @BeforeMethod
    public void freshPage() {
        page++;
        started.clear();
        config = Mockito.mock(ConfigCommands.class);
        Mockito.when(config.getBoolean(KnownSettings.TRANSLATE_ENABLED)).thenReturn(true);
        Mockito.when(config.getInt(KnownSettings.TRANSLATE_ORG_MONTHLY_CHARS)).thenReturn(300_000);
        Mockito.when(config.getInt(KnownSettings.TRANSLATE_SITE_MONTHLY_CHARS)).thenReturn(2_000_000);
    }

    private String pageKey() {
        return "page:shared:pt-page-" + page;
    }

    private String spanish() {
        return pageKey() + "@es";
    }

    private static Caller caller(final Person.Id who) {
        return new Caller(who, false, new AuditActor(who.getValue() + "@example.com", who.getValue()),
                new PrivilegeCommands());
    }

    private PageTranslateCommands as(final Person.Id who, final PageTranslator engine) {
        final PageTranslateCommands commands = new PageTranslateCommands();
        commands.setCallerSource(() -> caller(who));
        commands.setEngines(() -> engine);
        commands.setCaches(() -> cache);
        commands.setConfig(config);
        commands.setSpawner(this::runInline);
        commands.setClock(Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC));
        return commands;
    }

    private void runInline(final AuditActor actor, final Runnable job) {
        started.add(actor.email());
        job.run();
    }

    private PageTranslateCommands editor() {
        return as(EDITOR, new FakeTranslator());
    }

    private static ContentInstance saved(final String section, final String templateId, final String title,
            final int position, final Map<String, String> values) {
        final ContentInstance row = new ContentInstance(java.util.UUID.randomUUID().toString(), section, title,
                templateId, 0, new java.util.HashMap<>(values), null, position, 0, null, "seed");
        Assert.assertTrue(DAO.getInstance().saveContent(row, 5));
        return row;
    }

    /** A hero section and a group with two items: the shapes an About Us page has. */
    private ContentInstance[] aboutPage() {
        final ContentInstance hero = saved(pageKey(), SECTION_TPL, "About us", 0, Map.of("tone", "dark",
                "picture", PICTURE, "alt", "Our group in Medjugorje", "body", "<p>We <b>travel</b> together.</p>"));
        final ContentInstance group = saved(pageKey(), GROUP_TPL, "Our team", 1, Map.of());
        final ContentInstance first = saved(group.getId(), SECTION_TPL, "Leader", 0, Map.of("body", "<p>Ann</p>"));
        final ContentInstance second = saved(group.getId(), SECTION_TPL, "", 1, Map.of("tone", "light"));
        return new ContentInstance[] {hero, group, first, second};
    }

    private static List<ContentInstance> rows(final String section) {
        return DAO.getInstance().getContentForSection(section, Cached.NO);
    }

    @Test
    public void anEmptyVersionGetsThePageTranslatedWithEverySettingCopied() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.isOffered(spanish()));
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertEquals(started, List.of(EDITOR.getValue() + "@example.com"), "the job runs as the editor");

        final List<ContentInstance> top = rows(spanish());
        Assert.assertEquals(top.size(), 2);
        final ContentInstance hero = top.get(0);
        Assert.assertEquals(hero.getTitle(), "[es] About us");
        Assert.assertEquals(hero.getValues().get("tone"), "dark", "written into a class: never sent");
        Assert.assertEquals(hero.getValues().get("picture"), PICTURE);
        Assert.assertEquals(hero.getValues().get("alt"), "[es] Our group in Medjugorje");
        Assert.assertEquals(hero.getValues().get("body"), "[es] We <b>[es] travel</b>[es]  together.");
        Assert.assertEquals(hero.getSourceId(), source[0].getId());
        Assert.assertEquals(hero.getTemplateId(), SECTION_TPL);
        Assert.assertNotEquals(hero.getId(), source[0].getId());

        final ContentInstance group = top.get(1);
        Assert.assertEquals(group.getTitle(), "[es] Our team");
        final List<ContentInstance> items = rows(group.getId());
        Assert.assertEquals(items.size(), 2, "the group's items came along, under the new group");
        Assert.assertEquals(items.get(0).getValues().get("body"), "[es] Ann");
        Assert.assertEquals(items.get(1).getValues().get("tone"), "light");
        Assert.assertEquals(items.get(1).getTitle(), "", "nothing with no words is sent or changed");
        Assert.assertEquals(rows(source[1].getId()).size(), 2, "the original keeps its own items");

        final PageTranslateCommands.Job job = commands.job(spanish());
        Assert.assertEquals(job.state(), PageTranslateCommands.JobState.DONE);
        Assert.assertEquals(job.done(), 2);
        Assert.assertEquals(job.kept(), List.of());
        Assert.assertFalse(job.isRunning());
        for (final ContentInstance row : rows(spanish())) {
            Assert.assertEquals(commands.stateOf(spanish(), row.getId()), PageTranslateCommands.State.CURRENT);
        }
        Assert.assertEquals(commands.missing(spanish()), List.of());
        Assert.assertFalse(commands.start(spanish()), "a written version is never translated over");
    }

    @Test
    public void onlyAnEditorOfTheVersionIsOfferedIt() {
        aboutPage();
        Assert.assertFalse(as(NOBODY, new FakeTranslator()).isOffered(spanish()));
        Assert.assertFalse(as(NOBODY, new FakeTranslator()).start(spanish()));
        Assert.assertTrue(editor().isOffered(pageKey()), "the page's own version can be written from another");
        Assert.assertFalse(editor().isOffered("pt-not-a-page-key"));
        Mockito.when(config.getBoolean(KnownSettings.TRANSLATE_ENABLED)).thenReturn(false);
        Assert.assertFalse(editor().isOffered(spanish()), "switched off");
        Mockito.when(config.getBoolean(KnownSettings.TRANSLATE_ENABLED)).thenReturn(true);
        Assert.assertFalse(as(EDITOR, org.paulsens.trip.translate.TranslatorRuntime.UNCONFIGURED)
                .isOffered(spanish()), "no federation configured");
        Assert.assertTrue(rows(spanish()).isEmpty(), "every refusal wrote nothing");
        Assert.assertTrue(started.isEmpty());
    }

    @Test
    public void anEmptyOriginalHasNothingToTranslate() {
        Assert.assertFalse(editor().start(spanish()));
        Assert.assertNull(editor().job(spanish()));
    }

    @Test
    public void anEngineOutageWritesNoPageAndGivesTheAllowanceBack() {
        aboutPage();
        final String month = CacheKeys.translateCharsKey("2026-12", PageTranslateCommands.SHARED_BUCKET);
        final String before = cache.getValue(month).orElse("0");
        final PageTranslateCommands commands = as(EDITOR, PageTranslateCommandsTest::unreachable);
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertTrue(rows(spanish()).isEmpty(), "the original's words are never published as the translation");
        final PageTranslateCommands.Job job = commands.job(spanish());
        Assert.assertEquals(job.state(), PageTranslateCommands.JobState.FAILED);
        Assert.assertTrue(job.kept().contains(new PageTranslateCommands.Kept("About us",
                PageTranslateCommands.WHOLE_SECTION)), job.kept().toString());
        Assert.assertEquals(cache.getValue(month).orElse("0"), before, "the month's allowance is given back");
        Assert.assertTrue(editor().start(spanish()), "and the claim is released for a retry");
    }

    private static Map<String, String> unreachable(final TranslationRequest request) {
        throw new TranslationException("the engine is down");
    }

    @Test
    public void aFieldWithNoUsableAnswerKeepsItsWordsAndStaysOffered() {
        final ContentInstance[] source = aboutPage();
        Assert.assertTrue(as(EDITOR, PageTranslateCommandsTest::noBodies).start(spanish()));
        final PageTranslateCommands commands = editor();
        final ContentInstance hero = rows(spanish()).get(0);
        Assert.assertEquals(hero.getTitle(), "[es] About us");
        Assert.assertEquals(hero.getValues().get("body"), source[0].getValues().get("body"),
                "a new section has no earlier words: it shows the original's until it is updated");
        Assert.assertTrue(commands.job(spanish()).kept().contains(new PageTranslateCommands.Kept("About us",
                "Content")), commands.job(spanish()).kept().toString());
        Assert.assertEquals(commands.stateOf(spanish(), hero.getId()), PageTranslateCommands.State.ORIGINAL_CHANGED,
                "offered for an update");
        Assert.assertFalse(commands.correctedByHand(hero.getId()));
        Assert.assertTrue(commands.updateSection(hero.getId(), false));
        Assert.assertEquals(DAO.getInstance().getContent(hero.getId(), Cached.NO).orElseThrow().getValues()
                .get("body"), "[es] We <b>[es] travel</b>[es]  together.");
        Assert.assertEquals(commands.stateOf(spanish(), hero.getId()), PageTranslateCommands.State.CURRENT);

        final ContentInstance edited = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        edited.setTitle("About the group");
        edited.getValues().put("body", "<p>New words.</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(edited, 5));
        Assert.assertTrue(as(EDITOR, PageTranslateCommandsTest::noBodies).updateSection(hero.getId(), false));
        final ContentInstance updated = DAO.getInstance().getContent(hero.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(updated.getTitle(), "[es] About the group");
        Assert.assertEquals(updated.getValues().get("body"), "[es] We <b>[es] travel</b>[es]  together.",
                "an update keeps the version's own words where it got no answer, never the original's");
        Assert.assertFalse(commands.correctedByHand(hero.getId()), "kept words are not a hand correction");

        Assert.assertTrue(as(EDITOR, PageTranslateCommandsTest::unreachable).updateSection(hero.getId(), true));
        Assert.assertEquals(DAO.getInstance().getContent(hero.getId(), Cached.NO).orElseThrow(), updated,
                "an update whose call failed leaves the row as it was");
        Assert.assertEquals(commands.job(spanish()).state(), PageTranslateCommands.JobState.FAILED);
    }

    /** An engine that answers every text except the sections' bodies. */
    private static Map<String, String> noBodies(final TranslationRequest request) {
        final Map<String, String> answers = new java.util.HashMap<>(new FakeTranslator().translate(request));
        answers.keySet().removeIf(key -> key.endsWith("|body"));
        return answers;
    }

    @Test
    public void aVersionFilledWhileTheJobRanIsNotWrittenOver() {
        aboutPage();
        final PageTranslateCommands commands = as(EDITOR, this::fillsTheVersion);
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertEquals(rows(spanish()).stream().map(ContentInstance::getTitle).toList(), List.of("Mine"));
        Assert.assertEquals(commands.job(spanish()).state(), PageTranslateCommands.JobState.FAILED);
    }

    private synchronized Map<String, String> fillsTheVersion(final TranslationRequest request) {
        if (rows(spanish()).isEmpty()) {
            saved(spanish(), SECTION_TPL, "Mine", 0, Map.of());
        }
        return new FakeTranslator().translate(request);
    }

    @Test
    public void aRowChangedWhileTheJobRanIsNamedNotOverwritten() {
        final ContentInstance[] source = aboutPage();
        Assert.assertTrue(editor().start(spanish()));
        final ContentInstance hero = rows(spanish()).get(0);
        final ContentInstance edited = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        edited.getValues().put("body", "<p>Changed.</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(edited, 5));
        racingRow = hero.getId();
        final PageTranslateCommands commands = as(EDITOR, this::editsTheRow);
        Assert.assertTrue(commands.updateSection(hero.getId(), true));
        Assert.assertEquals(DAO.getInstance().getContent(hero.getId(), Cached.NO).orElseThrow().getTitle(),
                "Typed meanwhile", "the hand edit made during the job stands");
        Assert.assertEquals(commands.job(spanish()).notSaved(), List.of("[es] About us"));
    }

    private String racingRow;

    private Map<String, String> editsTheRow(final TranslationRequest request) {
        final ContentInstance row = DAO.getInstance().getContent(racingRow, Cached.NO).orElseThrow();
        row.setTitle("Typed meanwhile");
        Assert.assertTrue(DAO.getInstance().saveContent(row, 5));
        return new FakeTranslator().translate(request);
    }

    @Test
    public void aLongGroupGoesInSeveralCalls() {
        final String text = "x".repeat(PageTranslateCommands.BATCH_CHARS / 2 + 1);
        final List<TranslationItem> items = List.of(new TranslationItem("a", text, TextKind.PLAIN),
                new TranslationItem("b", text, TextKind.PLAIN), new TranslationItem("c", "y", TextKind.PLAIN),
                new TranslationItem("d", "z".repeat(PageTranslateCommands.BATCH_CHARS * 2), TextKind.PLAIN));
        Assert.assertEquals(PageTranslateCommands.batches(items).stream().map(List::size).toList(), List.of(1, 2, 1));
        Assert.assertEquals(PageTranslateCommands.batches(List.of()), List.of());
    }

    @Test
    public void aChangeToTheOriginalIsOfferedAndUpdated() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        final ContentInstance hero = rows(spanish()).get(0);

        final ContentInstance edited = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        edited.getValues().put("body", "<p>We travel every year.</p>");
        edited.getValues().put("picture", "https://media.example.test/new.jpg");
        Assert.assertTrue(DAO.getInstance().saveContent(edited, 5));
        Assert.assertEquals(commands.stateOf(spanish(), hero.getId()), PageTranslateCommands.State.ORIGINAL_CHANGED);

        Assert.assertTrue(commands.updateSection(hero.getId(), false));
        final ContentInstance updated = DAO.getInstance().getContent(hero.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(updated.getValues().get("body"), "[es] We travel every year.");
        Assert.assertEquals(updated.getValues().get("picture"), "https://media.example.test/new.jpg");
        Assert.assertEquals(updated.getPosition(), hero.getPosition(), "it keeps its place");
        Assert.assertEquals(updated.getVersion(), hero.getVersion() + 1, "and its history");
        Assert.assertEquals(commands.stateOf(spanish(), hero.getId()), PageTranslateCommands.State.CURRENT);
        Assert.assertFalse(commands.updateAll(spanish()), "nothing left that changed");
    }

    @Test
    public void aHandCorrectionIsNeverReplacedWithoutAConfirm() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        final ContentInstance hero = DAO.getInstance().getContent(rows(spanish()).get(0).getId(), Cached.NO)
                .orElseThrow();
        hero.getValues().put("alt", "Nuestro grupo en Medjugorje");
        Assert.assertTrue(DAO.getInstance().saveContent(hero, 5));
        Assert.assertTrue(commands.correctedByHand(hero.getId()));

        final ContentInstance edited = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        edited.setTitle("About our parish");
        Assert.assertTrue(DAO.getInstance().saveContent(edited, 5));
        Assert.assertFalse(commands.updateAll(spanish()), "update-everything skips a corrected section");
        Assert.assertFalse(commands.updateSection(hero.getId(), false), "one section asks first");
        Assert.assertEquals(DAO.getInstance().getContent(hero.getId(), Cached.NO).orElseThrow().getValues()
                .get("alt"), "Nuestro grupo en Medjugorje");
        Assert.assertTrue(commands.updateSection(hero.getId(), true), "and goes ahead once confirmed");
        Assert.assertEquals(DAO.getInstance().getContent(hero.getId(), Cached.NO).orElseThrow().getTitle(),
                "[es] About our parish");
    }

    @Test
    public void aNewSectionOrItemInTheOriginalIsAddedTranslated() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertFalse(commands.addMissing(spanish()), "nothing missing yet");
        final ContentInstance faq = saved(pageKey(), SECTION_TPL, "Questions", 2, Map.of("body", "<p>Ask</p>"));
        final ContentInstance third = saved(source[1].getId(), SECTION_TPL, "Treasurer", 2, Map.of());
        Assert.assertEquals(commands.missing(spanish()).stream().map(ContentInstance::getId).toList(),
                List.of(third.getId(), faq.getId()));

        Assert.assertTrue(commands.addMissing(spanish()));
        final List<ContentInstance> top = rows(spanish());
        Assert.assertEquals(top.size(), 3);
        Assert.assertEquals(top.get(2).getTitle(), "[es] Questions");
        final List<ContentInstance> items = rows(top.get(1).getId());
        Assert.assertEquals(items.size(), 3, "the new item went into the version's own group");
        Assert.assertEquals(items.get(2).getTitle(), "[es] Treasurer");
        Assert.assertEquals(commands.missing(spanish()), List.of());
    }

    @Test
    public void aRemovedOriginalIsOnlyFlagged() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        final ContentInstance hero = rows(spanish()).get(0);
        Assert.assertTrue(DAO.getInstance().deleteContent(source[0].getId()));
        Assert.assertEquals(commands.stateOf(spanish(), hero.getId()), PageTranslateCommands.State.ORIGINAL_REMOVED);
        Assert.assertFalse(commands.updateSection(hero.getId(), true));
        Assert.assertTrue(DAO.getInstance().getContent(hero.getId(), Cached.NO).isPresent(), "never deleted for you");
    }

    @Test
    public void aStartFromACopyLinksToo() {
        final ContentInstance[] source = aboutPage();
        final ContentCommands content = new ContentCommands();
        content.setCallerSource(() -> caller(EDITOR));
        Assert.assertTrue(content.copyPage(pageKey(), spanish()));
        final ContentInstance copy = rows(spanish()).get(0);
        Assert.assertEquals(copy.getSourceId(), source[0].getId());
        Assert.assertEquals(copy.getSourceHash(), PageTranslation.sourceHash(source[0]));
        Assert.assertFalse(editor().correctedByHand(copy.getId()), "the words as copied");
        Assert.assertEquals(editor().stateOf(spanish(), copy.getId()), PageTranslateCommands.State.CURRENT);
        final ContentInstance typed = DAO.getInstance().getContent(copy.getId(), Cached.NO).orElseThrow();
        typed.getValues().put("body", "<p>Viajamos juntos.</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(typed, 5));
        Assert.assertTrue(editor().correctedByHand(copy.getId()), "a version translated by hand is protected");
        final ContentInstance changed = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        changed.setTitle("About the group");
        Assert.assertTrue(DAO.getInstance().saveContent(changed, 5));
        Assert.assertFalse(editor().updateSection(copy.getId(), false), "asks before replacing their words");
        Assert.assertFalse(editor().updateAll(spanish()), "and update everything leaves it");

        Assert.assertFalse(content.cloneContent(copy.getId()).isEmpty());
        final List<ContentInstance> after = rows(spanish());
        Assert.assertEquals(after.size(), 3);
        Assert.assertNull(after.get(1).getSourceId(), "a Clone inside a version starts unlinked");
        Assert.assertNull(editor().stateOf(spanish(), after.get(1).getId()));
    }

    @Test
    public void aVersionMadeBeforeLinksOffersNothingPerSection() {
        aboutPage();
        saved(spanish(), SECTION_TPL, "Hecho a mano", 0, Map.of());
        Assert.assertEquals(editor().missing(spanish()), List.of());
        Assert.assertFalse(editor().updateAll(spanish()));
        Assert.assertFalse(editor().updateSection(rows(spanish()).get(0).getId(), true));
    }

    @Test
    public void theMonthsAllowanceRefusesAndCountsNothing() {
        aboutPage();
        Mockito.when(config.getInt(KnownSettings.TRANSLATE_ORG_MONTHLY_CHARS)).thenReturn(10);
        Assert.assertFalse(editor().start(spanish()));
        Assert.assertTrue(rows(spanish()).isEmpty());
        Assert.assertNull(editor().job(spanish()), "a refused job leaves no state behind");
        Mockito.when(config.getInt(KnownSettings.TRANSLATE_ORG_MONTHLY_CHARS)).thenReturn(300_000);
        Mockito.when(config.getInt(KnownSettings.TRANSLATE_SITE_MONTHLY_CHARS)).thenReturn(10);
        Assert.assertFalse(editor().reserve("2026-12", PageTranslateCommands.SHARED_BUCKET, 50));
        Assert.assertTrue(editor().reserve("2026-12", PageTranslateCommands.SHARED_BUCKET, 0));
        Mockito.when(config.getInt(KnownSettings.TRANSLATE_SITE_MONTHLY_CHARS)).thenReturn(2_000_000);
        Assert.assertTrue(editor().start(spanish()), "the refusals counted nothing against the month");
    }

    @Test
    public void aClaimedVersionRefusesASecondJob() {
        aboutPage();
        final PageTranslateCommands commands = editor();
        cache.putValue(CacheKeys.translateLockKey(spanish()), "another job", PageTranslateCommands.LOCK_TTL);
        Assert.assertFalse(commands.start(spanish()));
        Assert.assertTrue(cache.removeKey(CacheKeys.translateLockKey(spanish())));
        commands.setCaches(NoopCacheClient::new);
        Assert.assertFalse(commands.start(spanish()), "a cache that remembers nothing never grants the claim");
        commands.setCaches(() -> cache);
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertTrue(cache.getValue(CacheKeys.translateLockKey(spanish())).isEmpty(), "released when done");
        Assert.assertNull(PageTranslateCommands.readJob("not json"));
    }

    @Test
    public void aPagesAllowanceIsItsOrganizations() {
        Assert.assertEquals(PageTranslateCommands.bucketOf("page:shared:x@es"), PageTranslateCommands.SHARED_BUCKET);
        Assert.assertEquals(PageTranslateCommands.bucketOf("page:org:" + FakeData.ACME_ORG_ID + ":about@es"),
                FakeData.ACME_ORG_ID);
    }

    @Test
    public void aChangedGroupItemIsUpdatedAndUpdateEverythingTakesEveryChange() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        final ContentInstance versionGroup = rows(spanish()).get(1);
        final ContentInstance versionItem = rows(versionGroup.getId()).get(0);

        final ContentInstance item = DAO.getInstance().getContent(source[2].getId(), Cached.NO).orElseThrow();
        item.getValues().put("body", "<p>Ann and Bob</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(item, 5));
        Assert.assertTrue(commands.updateSection(versionItem.getId(), false), "a group item updates like a section");
        Assert.assertEquals(DAO.getInstance().getContent(versionItem.getId(), Cached.NO).orElseThrow().getValues()
                .get("body"), "[es] Ann and Bob");

        final ContentInstance hero = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        hero.setTitle("About the group");
        Assert.assertTrue(DAO.getInstance().saveContent(hero, 5));
        final ContentInstance group = DAO.getInstance().getContent(source[1].getId(), Cached.NO).orElseThrow();
        group.setTitle("Our people");
        Assert.assertTrue(DAO.getInstance().saveContent(group, 5));
        Assert.assertTrue(commands.updateAll(spanish()));
        Assert.assertEquals(rows(spanish()).stream().map(ContentInstance::getTitle).toList(),
                List.of("[es] About the group", "[es] Our people"));
        Assert.assertEquals(commands.job(spanish()).total(), 2, "one unit per changed row");
    }

    @Test
    public void aSecondRowClaimingOneSourceHasNoState() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        final ContentInstance twin = saved(spanish(), SECTION_TPL, "Twin", 5, Map.of());
        final ContentInstance claimed = DAO.getInstance().getContent(twin.getId(), Cached.NO).orElseThrow();
        claimed.setSourceId(source[0].getId());
        claimed.setSourceHash("0000000000000000");
        Assert.assertTrue(DAO.getInstance().saveContent(claimed, 5));
        Assert.assertNull(commands.stateOf(spanish(), twin.getId()), "the first row in page order keeps the claim");
        Assert.assertNull(commands.stateOf(pageKey(), source[0].getId()), "the page's own key has no states");
        Assert.assertEquals(commands.missing(pageKey()), List.of());
        Assert.assertNull(commands.job(null));
    }

    @Test
    public void aSectionWithNoWordsIsCopiedWithoutAskingTheEngine() {
        saved(pageKey(), SECTION_TPL, "", 0, Map.of("tone", "light", "picture", PICTURE));
        final PageTranslateCommands commands = as(EDITOR, PageTranslateCommandsTest::neverCalled);
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertEquals(rows(spanish()).get(0).getValues().get("picture"), PICTURE);
        Assert.assertEquals(commands.job(spanish()).state(), PageTranslateCommands.JobState.DONE);
    }

    private static Map<String, String> neverCalled(final TranslationRequest request) {
        throw new AssertionError("no words, no call");
    }

    @Test
    public void aJobThatBreaksWritesNothingAndSaysSo() {
        aboutPage();
        final PageTranslateCommands commands = as(EDITOR, PageTranslateCommandsTest::broken);
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertTrue(rows(spanish()).isEmpty(), "nothing half written");
        Assert.assertEquals(commands.job(spanish()).state(), PageTranslateCommands.JobState.FAILED);
    }

    private static Map<String, String> broken(final TranslationRequest request) {
        throw new IllegalStateException("a bug, not an engine failure");
    }

    @Test
    public void aCallerWhoMayNotEditIsRefusedEveryCommand() {
        final ContentInstance[] source = aboutPage();
        Assert.assertTrue(editor().start(spanish()));
        final PageTranslateCommands nobody = as(NOBODY, new FakeTranslator());
        Assert.assertFalse(nobody.updateSection(rows(spanish()).get(0).getId(), true));
        Assert.assertFalse(nobody.updateAll(spanish()));
        Assert.assertFalse(nobody.addMissing(spanish()));
        Assert.assertFalse(editor().updateSection(source[0].getId(), true), "a row of the page itself");
        Assert.assertFalse(editor().updateSection("no-such-row", true));
    }

    @Test
    public void anOrganizationsPageGetsItsMenuTitleInTheLanguage() throws java.io.IOException {
        final String org = FakeData.BETA_ORG_ID;
        final SitePageCommands pages = new SitePageCommands(PageTranslateCommandsTest::siteAdmin);
        // Beta's menu must stay in the shape the seed wrote (SitePageTreeCommandsTest): any command stores the tree,
        // so the whole list is put back afterwards, not just the title.
        final List<SitePage> seeded = new ArrayList<>(beta().getSitePages());
        final String about = "page:org:" + org + ":about";
        final ContentInstance row = saved(about, SECTION_TPL, "Who we are", 90, Map.of("body", "<p>Hi</p>"));
        try {
            Assert.assertTrue(pages.setTitleIn(org, "about", "hr", " "));
            final PageTranslateCommands commands = as(EDITOR, new FakeTranslator());
            commands.setCallerSource(PageTranslateCommandsTest::siteAdmin);
            Assert.assertTrue(commands.start(about + "@hr"));
            Assert.assertEquals(pages.pageOf(org, "about").titles().get("hr"),
                    "[hr] " + pages.pageOf(org, "about").title());
            Assert.assertEquals(PageTranslateCommands.bucketOf(about + "@hr"), org);
        } finally {
            final Organization restored = beta();
            restored.setSitePages(seeded);
            Assert.assertTrue(DAO.getInstance().saveOrganization(restored));
            for (final ContentInstance written : rows(about + "@hr")) {
                DAO.getInstance().deleteContent(written.getId());
            }
            DAO.getInstance().deleteContent(row.getId());
        }
    }

    private static Organization beta() {
        return DAO.getInstance().getOrganization(Organization.Id.from(FakeData.BETA_ORG_ID), Cached.NO)
                .orElseThrow();
    }

    private static Caller siteAdmin() {
        return new Caller(EDITOR, true, new AuditActor("pt-site-admin@example.com", EDITOR.getValue()),
                new PrivilegeCommands());
    }

    @Test
    public void aJobThatCannotStartGivesTheClaimAndTheAllowanceBack() {
        aboutPage();
        final String month = CacheKeys.translateCharsKey("2026-12", PageTranslateCommands.SHARED_BUCKET);
        final String before = cache.getValue(month).orElse("0");
        final PageTranslateCommands commands = editor();
        commands.setSpawner(PageTranslateCommandsTest::noThreads);
        Assert.assertThrows(IllegalStateException.class, () -> commands.start(spanish()));
        Assert.assertTrue(cache.getValue(CacheKeys.translateLockKey(spanish())).isEmpty(), "no phantom running job");
        Assert.assertNull(commands.job(spanish()), "no progress bar left for a job that never ran");
        Assert.assertEquals(cache.getValue(month).orElse("0"), before);
        Assert.assertTrue(editor().start(spanish()));
    }

    private static void noThreads(final AuditActor actor, final Runnable job) {
        throw new IllegalStateException("no thread to run on");
    }

    @Test
    public void aSourceNoAnswerCouldMatchIsCopiedAndNeverOffered() {
        final ContentInstance source = saved(pageKey(), SECTION_TPL, "Hi", 0,
                Map.of("body", "<p onclick=\"go()\">Click</p>"));
        try {
            final PageTranslateCommands commands = editor();
            Assert.assertTrue(commands.start(spanish()));
            final ContentInstance row = rows(spanish()).get(0);
            Assert.assertEquals(row.getValues().get("body"), "<p onclick=\"go()\">Click</p>", "copied as it is");
            Assert.assertEquals(commands.job(spanish()).kept(), List.of(), "not reported: it was never sent");
            Assert.assertEquals(commands.stateOf(spanish(), row.getId()), PageTranslateCommands.State.CURRENT);
            Assert.assertFalse(commands.updateAll(spanish()), "nothing to update, so nothing re-sent");
        } finally {
            // The shared store must hold nothing the cleaner removes: HtmlCleanTest scans every row in it.
            rows(spanish()).forEach(row -> DAO.getInstance().deleteContent(row.getId()));
            DAO.getInstance().deleteContent(source.getId());
        }
    }

    @Test
    public void aRowWhoseTemplateIsGoneStillCopies() {
        final ContentInstance source =
                saved(pageKey(), "pt-no-such-template", "Orphan", 0, Map.of("body", "<p>Hi</p>"));
        try {
            final ContentCommands content = new ContentCommands();
            content.setCallerSource(() -> caller(EDITOR));
            Assert.assertTrue(content.copyPage(pageKey(), spanish()));
            final ContentInstance copy = rows(spanish()).get(0);
            Assert.assertEquals(copy.getTitle(), "Orphan");
            Assert.assertFalse(editor().correctedByHand(copy.getId()));
        } finally {
            // The shared store must hold no row on a missing template for the classes that follow.
            rows(spanish()).forEach(row -> DAO.getInstance().deleteContent(row.getId()));
            DAO.getInstance().deleteContent(source.getId());
        }
    }

    // ------------------------------------------------------------------ any direction (owner, 2026-12-15)

    private String croatian() {
        return pageKey() + "@hr";
    }

    /** A page written first in Spanish: a section and a group with one item, nothing in the page's own version. */
    private ContentInstance[] spanishFirst(final String key) {
        final ContentInstance hero = saved(key, SECTION_TPL, "Sobre nosotros", 0,
                Map.of("tone", "dark", "body", "<p>Viajamos juntos.</p>"));
        final ContentInstance group = saved(key, GROUP_TPL, "Nuestro equipo", 1, Map.of());
        final ContentInstance item = saved(group.getId(), SECTION_TPL, "Líder", 0, Map.of("body", "<p>Ana</p>"));
        return new ContentInstance[] {hero, group, item};
    }

    @Test
    public void aPageWrittenFirstInSpanishGetsItsOwnVersionFromTheSpanish() {
        final ContentInstance[] source = spanishFirst(spanish());
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.isOffered(pageKey()));
        Assert.assertFalse(commands.start(pageKey()), "this site offers no Spanish tab, so nothing to default to");
        Assert.assertTrue(commands.start(pageKey(), spanish()));
        final List<ContentInstance> own = rows(pageKey());
        Assert.assertEquals(own.stream().map(ContentInstance::getTitle).toList(),
                List.of("[en] Sobre nosotros", "[en] Nuestro equipo"));
        Assert.assertEquals(own.get(0).getValues().get("tone"), "dark");
        Assert.assertEquals(own.get(0).getSourceId(), source[0].getId());
        Assert.assertEquals(rows(own.get(1).getId()).get(0).getValues().get("body"), "[en] Ana");
        Assert.assertEquals(commands.sourceOf(pageKey()), spanish());
        Assert.assertEquals(commands.stateOf(pageKey(), own.get(0).getId()), PageTranslateCommands.State.CURRENT);
        Assert.assertFalse(commands.madeBeforeLinks(spanish()), "the Spanish is the English's source, never a copy");

        final ContentInstance edited = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        edited.getValues().put("body", "<p>Viajamos juntos cada año.</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(edited, 5));
        saved(spanish(), SECTION_TPL, "Próximos viajes", 2, Map.of("body", "<p>Mayo</p>"));
        Assert.assertEquals(commands.stateOf(pageKey(), own.get(0).getId()),
                PageTranslateCommands.State.ORIGINAL_CHANGED, "the English follows the Spanish it was made from");
        Assert.assertEquals(commands.missing(pageKey()).stream().map(ContentInstance::getTitle).toList(),
                List.of("Próximos viajes"));
        Assert.assertTrue(commands.updateSection(own.get(0).getId(), false));
        Assert.assertEquals(DAO.getInstance().getContent(own.get(0).getId(), Cached.NO).orElseThrow().getValues()
                .get("body"), "[en] Viajamos juntos cada año.");
        Assert.assertTrue(commands.addMissing(pageKey()));
        Assert.assertEquals(rows(pageKey()).size(), 3);

        final ContentInstance english = DAO.getInstance().getContent(own.get(0).getId(), Cached.NO).orElseThrow();
        english.setTitle("About us");
        Assert.assertTrue(DAO.getInstance().saveContent(english, 5));
        Assert.assertNull(commands.sourceOf(spanish()), "one way: the Spanish follows nothing");
        Assert.assertNull(commands.stateOf(spanish(), source[0].getId()));
    }

    @Test
    public void aSourceIsAlwaysAnotherWrittenVersionOfTheSamePage() {
        spanishFirst(spanish());
        final PageTranslateCommands commands = editor();
        Assert.assertFalse(commands.start(croatian(), "page:shared:pt-some-other-page"), "never another page");
        saved("page:shared:pt-some-other-page-" + page, SECTION_TPL, "Elsewhere", 0, Map.of());
        Assert.assertFalse(commands.start(croatian(), "page:shared:pt-some-other-page-" + page + "@es"));
        Assert.assertFalse(commands.start(croatian(), croatian()), "never itself");
        Assert.assertFalse(commands.start(croatian(), pageKey()), "never an empty version");
        Assert.assertFalse(commands.start(croatian(), "pt-a-row-id"));
        Assert.assertTrue(rows(croatian()).isEmpty());
        Assert.assertTrue(commands.start(croatian(), spanish()), "Spanish into Croatian");
        Assert.assertEquals(rows(croatian()).get(0).getTitle(), "[hr] Sobre nosotros");
        Assert.assertEquals(commands.sourceOf(croatian()), spanish());
    }

    @Test
    public void theDefaultSourceIsThePagesOwnElseTheOnlyWrittenOne() {
        final String key = "page:org:" + FakeData.BETA_ORG_ID + ":pt-dir-" + page;
        try {
            TenancyFixtures.runOnSite(TenancyFixtures.siteOf(FakeData.BETA_ORG_ID), () -> defaultSourceOn(key));
        } finally {
            deleteVersions(key);
        }
    }

    /** Deletes every row of a page's own, Spanish and Croatian versions, group items included. */
    private static void deleteVersions(final String key) {
        for (final String section : List.of(key, key + "@es", key + "@hr")) {
            for (final ContentInstance row : rows(section)) {
                rows(row.getId()).forEach(child -> DAO.getInstance().deleteContent(child.getId()));
                DAO.getInstance().deleteContent(row.getId());
            }
        }
    }

    /** The default-source case, on a site that offers English, Spanish and Croatian. */
    private void defaultSourceOn(final String key) {
        final PageTranslateCommands commands = editor();
        commands.setCallerSource(PageTranslateCommandsTest::siteAdmin);
        spanishFirst(key + "@es");
        Assert.assertEquals(commands.sources(key + "@hr").stream().map(PageVersionCommands.Tab::key)
                .toList(), List.of(key + "@es"));
        Assert.assertEquals(commands.defaultSource(key + "@hr"), key + "@es", "the only written one");
        Assert.assertTrue(commands.start(key + "@hr"));
        Assert.assertEquals(rows(key + "@hr").get(0).getTitle(), "[hr] Sobre nosotros");
        Assert.assertNull(commands.defaultSource(key), "two written, the own empty: the editor chooses");
        Assert.assertFalse(commands.start(key));
        Assert.assertTrue(commands.start(key, key + "@hr"), "any written version will do");
        Assert.assertEquals(commands.defaultSource(key + "@es"), key, "the own, once it is written");
    }

    @Test
    public void aRunningJobPreviewsTheSourceItWasStartedFromNotTheDefault() {
        final String key = "page:org:" + FakeData.BETA_ORG_ID + ":pt-run-" + page;
        try {
            TenancyFixtures.runOnSite(TenancyFixtures.siteOf(FakeData.BETA_ORG_ID), () -> chosenSourceOn(key));
        } finally {
            deleteVersions(key);
        }
    }

    /**
     * Two written versions and an empty own one, so the editor chose the source: after the command the page reloads
     * into a fresh view that no longer holds the choice, and the job's own record of it is what the preview reads.
     */
    private void chosenSourceOn(final String key) {
        final PageTranslateCommands commands = editor();
        commands.setCallerSource(PageTranslateCommandsTest::siteAdmin);
        spanishFirst(key + "@es");
        Assert.assertTrue(commands.start(key + "@hr"));
        final List<Runnable> held = new ArrayList<>();
        commands.setSpawner((actor, job) -> held.add(job));
        Assert.assertNull(commands.defaultSource(key), "a choice to make");
        Assert.assertTrue(commands.start(key, key + "@hr"));

        final PageTranslateCommands.Job running = commands.job(key);
        Assert.assertTrue(running.isRunning());
        Assert.assertEquals(running.source(), key + "@hr");
        Assert.assertEquals(commands.sourceSections(key, null), List.of(), "the fresh view's empty choice");
        Assert.assertEquals(commands.sourceSections(key, running.source()).stream().map(ContentInstance::getId)
                .toList(), rows(key + "@hr").stream().map(ContentInstance::getId).toList());

        held.forEach(Runnable::run);
        Assert.assertEquals(commands.job(key).state(), PageTranslateCommands.JobState.DONE);
        Assert.assertEquals(commands.job(key).source(), key + "@hr", "kept once the job is over");
    }

    @Test
    public void aVersionWhoseSourceWasDeletedAndRemadeFromItIsUnlinkedNotEmptied() {
        aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        for (final ContentInstance row : rows(pageKey())) {
            rows(row.getId()).forEach(child -> DAO.getInstance().deleteContent(child.getId()));
            DAO.getInstance().deleteContent(row.getId());
        }
        Assert.assertTrue(commands.start(pageKey(), spanish()), "the English remade from the Spanish");
        Assert.assertNull(commands.sourceOf(spanish()), "the Spanish's source is gone: it follows nothing now");
        for (final ContentInstance row : rows(spanish())) {
            Assert.assertNull(commands.stateOf(spanish(), row.getId()), "not every section flagged as removed");
        }
        Assert.assertEquals(commands.missing(spanish()), List.of());
        Assert.assertFalse(commands.updateAll(spanish()));
        Assert.assertEquals(commands.sourceOf(pageKey()), spanish());
        Assert.assertEquals(commands.stateOf(pageKey(), rows(pageKey()).get(0).getId()),
                PageTranslateCommands.State.CURRENT);
    }

    // ------------------------------------------------------------------ what the Inline page reads

    @Test
    public void thePageIsToldWhatChangedWhereNewSectionsGoAndHowManyPlacesNeedALook() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertEquals(new java.util.HashSet<>(commands.job(spanish()).finished()),
                java.util.Set.of(source[0].getId(), source[1].getId()), "each section marked as it finished");
        final ContentInstance hero = rows(spanish()).get(0);
        final ContentInstance group = rows(spanish()).get(1);
        Assert.assertEquals(commands.placesToLook(spanish()), 0);
        Assert.assertEquals(commands.earlierWords(hero.getId()), List.of(), "nothing changed yet");

        final ContentInstance edited = DAO.getInstance().getContent(source[0].getId(), Cached.NO).orElseThrow();
        edited.getValues().put("body", "<p>We <b>travel</b> together often.</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(edited, 5));
        Assert.assertEquals(commands.earlierWords(hero.getId()), List.of(new PageTranslateCommands.Change("Content",
                "We travel together.", "We travel together often.")), "the words as translated, from its history");
        Assert.assertEquals(as(NOBODY, new FakeTranslator()).earlierWords(hero.getId()), List.of());

        final ContentInstance first = saved(pageKey(), SECTION_TPL, "Welcome", -1, Map.of("body", "<p>Hi</p>"));
        final ContentInstance last = saved(pageKey(), SECTION_TPL, "Upcoming trips", 9, Map.of("body", "<p>May</p>"));
        final ContentInstance coach = saved(source[1].getId(), SECTION_TPL, "Coach", 5, Map.of("body", "<p>Bo</p>"));
        Assert.assertEquals(commands.newBefore(spanish(), hero.getId()), List.of(first));
        Assert.assertEquals(commands.newBefore(spanish(), group.getId()), List.of());
        Assert.assertEquals(commands.newAtEnd(spanish()), List.of(last));
        Assert.assertEquals(commands.newIn(spanish(), group), List.of(coach));
        Assert.assertEquals(commands.newIn(spanish(), null), List.of());
        Assert.assertEquals(commands.placesToLook(spanish()), 4, "one changed, three new");
        Assert.assertEquals(commands.versionName(spanish(), pageKey()), "English");
        Assert.assertEquals(commands.versionName(spanish(), null), "");

        Assert.assertTrue(commands.addSection(spanish(), last.getId()));
        Assert.assertEquals(rows(spanish()).get(2).getTitle(), "[es] Upcoming trips");
        Assert.assertEquals(commands.placesToLook(spanish()), 3);
        Assert.assertFalse(commands.addSection(spanish(), last.getId()), "already there");
        Assert.assertFalse(commands.addSection(spanish(), null));

        Assert.assertTrue(commands.updateAll(spanish()), "every change and every new section, in one job");
        Assert.assertEquals(commands.placesToLook(spanish()), 0);
        Assert.assertEquals(rows(group.getId()).size(), 3);
        Assert.assertEquals(commands.job(spanish()).total(), 3);
        Assert.assertTrue(commands.dismiss(spanish()));
        Assert.assertNull(commands.job(spanish()));
        Assert.assertFalse(commands.dismiss(spanish()), "nothing left to clear");
    }

    @Test
    public void aRunningJobsMessageCannotBeCleared() {
        aboutPage();
        cache.putValue(CacheKeys.translateJobKey(spanish()), PageTranslateCommands.writeJob(
                new PageTranslateCommands.Job(PageTranslateCommands.JobState.RUNNING, 0, 2, null, null, null, null)),
                PageTranslateCommands.RUNNING_TTL);
        Assert.assertFalse(editor().dismiss(spanish()));
        Assert.assertTrue(editor().job(spanish()).isRunning());
        Assert.assertEquals(editor().job(spanish()).finished(), List.of());
    }

    @Test
    public void anEmptyVersionKnowsItsSourceAndAStartFromACopyLinksToIt() {
        final ContentInstance[] source = aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.isEmpty(spanish()));
        Assert.assertTrue(commands.isEmpty(null));
        Assert.assertEquals(commands.sourceFor(spanish(), null), pageKey());
        Assert.assertEquals(commands.sourceFor(spanish(), ""), pageKey(), "a blank choice is the default");
        Assert.assertEquals(commands.sourceFor(spanish(), "page:shared:pt-elsewhere"), pageKey(), "never a stranger");
        Assert.assertEquals(commands.sourceName(spanish(), null), "English");
        Assert.assertEquals(commands.sourceSections(spanish(), null).stream().map(ContentInstance::getId).toList(),
                List.of(source[0].getId(), source[1].getId()));
        Assert.assertEquals(as(NOBODY, new FakeTranslator()).sourceSections(spanish(), null), List.of());
        Assert.assertEquals(as(NOBODY, new FakeTranslator()).newAtEnd(spanish()), List.of());
        Assert.assertEquals(as(NOBODY, new FakeTranslator()).placesToLook(spanish()), 0);
        Assert.assertFalse(as(NOBODY, new FakeTranslator()).copyFrom(spanish(), null));

        Assert.assertTrue(commands.copyFrom(spanish(), null));
        Assert.assertFalse(commands.isEmpty(spanish()));
        Assert.assertEquals(rows(spanish()).get(0).getSourceId(), source[0].getId(), "a copy is linked too");
        Assert.assertFalse(commands.madeBeforeLinks(spanish()), "linked, so it shows its notes");
        Assert.assertEquals(commands.sourceName(spanish(), null), "English");
        Assert.assertFalse(commands.copyFrom(spanish(), null), "no longer empty");
    }

    @Test
    public void aStartFromACopyWithNothingToCopyFromSaysSo() {
        Assert.assertFalse(editor().copyFrom(spanish(), null));
        Assert.assertEquals(editor().sourceName(spanish(), null), "");
    }

    @Test
    public void onlyAnUnlinkedCopyOfAWrittenPageIsCalledOneThatShowsNothing() {
        aboutPage();
        final PageTranslateCommands commands = editor();
        Assert.assertFalse(commands.madeBeforeLinks(spanish()), "empty");
        Assert.assertFalse(commands.madeBeforeLinks(pageKey()), "the page's own is never a copy");
        saved(spanish(), SECTION_TPL, "Sobre nosotros", 0, Map.of("body", "<p>Hola</p>"));
        Assert.assertTrue(commands.madeBeforeLinks(spanish()), "written by hand, linked to nothing");
        Assert.assertFalse(as(NOBODY, new FakeTranslator()).madeBeforeLinks(spanish()));
    }

    @Test
    public void aVersionAnotherWasTranslatedFromIsNeverCalledAnUnlinkedCopy() {
        spanishFirst(croatian());
        final ContentInstance own = saved(pageKey(), SECTION_TPL, "About", 0, Map.of("body", "<p>Hi</p>"));
        final PageTranslateCommands commands = editor();
        Assert.assertTrue(commands.madeBeforeLinks(croatian()), "hand-written, and nothing follows it yet");
        DAO.getInstance().deleteContent(own.getId());
        Assert.assertFalse(commands.madeBeforeLinks(croatian()), "the page's own is empty: it is the original");
    }

    @Test
    public void aJobsProgressIsAWholePercent() {
        final PageTranslateCommands commands = editor();
        Assert.assertEquals(commands.percent(null), 0);
        Assert.assertEquals(commands.percent(new PageTranslateCommands.Job(PageTranslateCommands.JobState.RUNNING, 0,
                0, null, null, null, null)), 0);
        Assert.assertEquals(commands.percent(new PageTranslateCommands.Job(PageTranslateCommands.JobState.RUNNING, 1,
                3, null, null, null, null)), 33);
        Assert.assertEquals(commands.percent(new PageTranslateCommands.Job(PageTranslateCommands.JobState.DONE, 4,
                3, null, null, null, null)), 100);
    }

    @Test
    public void whatChangedIsReadOnlyFromASourceInTheVersionFollowed() {
        aboutPage();
        Assert.assertTrue(editor().start(spanish()));
        final ContentInstance mine = rows(spanish()).get(0);
        final ContentInstance stranger = saved("page:shared:pt-elsewhere", SECTION_TPL, "Elsewhere", 0,
                Map.of("body", "<p>Secret words.</p>"));
        final ContentInstance edited = DAO.getInstance().getContent(stranger.getId(), Cached.NO).orElseThrow();
        edited.getValues().put("body", "<p>Other secret words.</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(edited, 5));
        mine.setSourceId(stranger.getId());
        mine.setSourceHash(PageTranslation.sourceHash(stranger));
        Assert.assertTrue(DAO.getInstance().saveContent(mine, 5));
        Assert.assertEquals(editor().earlierWords(mine.getId()), List.of(), "another page's history is never read");
        DAO.getInstance().deleteContent(stranger.getId());
    }

    // ------------------------------------------------------------------ where new rows land, and failed writes

    @Test
    public void aSectionInsertedInTheOriginalLandsWhereThePageShowedIt() {
        final ContentInstance[] source = aboutPage();
        final ContentInstance closing = saved(pageKey(), SECTION_TPL, "Contact", 2, Map.of("body", "<p>Call</p>"));
        Assert.assertTrue(editor().start(spanish()));
        final List<ContentInstance> before = rows(spanish());
        final ContentInstance only = saved(spanish(), SECTION_TPL, "Solo aqui", 0, Map.of());
        Assert.assertTrue(DAO.getInstance().reorderContent(spanish(), List.of(only.getId(), before.get(0).getId(),
                before.get(1).getId(), before.get(2).getId())));

        // An insert renumbers the whole original: the new section's number ties with the version's group, and the
        // new item's with the group's second item.
        final ContentInstance inserted = saved(pageKey(), SECTION_TPL, "Our story", 1, Map.of("body", "<p>1990</p>"));
        Assert.assertTrue(DAO.getInstance().reorderContent(pageKey(), List.of(source[0].getId(), inserted.getId(),
                source[1].getId(), closing.getId())));
        final ContentInstance item = saved(source[1].getId(), SECTION_TPL, "Treasurer", 1, Map.of());
        Assert.assertTrue(DAO.getInstance().reorderContent(source[1].getId(), List.of(source[2].getId(),
                item.getId(), source[3].getId())));

        Assert.assertTrue(editor().updateAll(spanish()));
        final List<ContentInstance> top = rows(spanish());
        Assert.assertEquals(top.stream().map(ContentInstance::getTitle).toList(), List.of("Solo aqui",
                "[es] About us", "[es] Our story", "[es] Our team", "[es] Contact"));
        Assert.assertEquals(top.stream().map(ContentInstance::getPosition).toList(), List.of(0, 1, 2, 3, 4),
                "renumbered, so no two rows tie");
        final List<ContentInstance> items = rows(top.get(3).getId());
        Assert.assertEquals(items.stream().map(ContentInstance::getTitle).toList(), List.of("[es] Leader",
                "[es] Treasurer", ""));
        Assert.assertEquals(items.stream().map(ContentInstance::getPosition).toList(), List.of(0, 1, 2));
        Assert.assertEquals(editor().missing(spanish()), List.of());
    }

    @Test
    public void aWriteThatFailsMidJobNamesTheRowAndKeepsWhatWasWritten() {
        aboutPage();
        final String month = CacheKeys.translateCharsKey("2026-12", PageTranslateCommands.SHARED_BUCKET);
        final long before = Long.parseLong(cache.getValue(month).orElse("0"));
        final PageTranslateCommands commands = editor();
        commands.setContents(who -> failingWrites(who, row -> "[es] Our team".equals(row.getTitle())));
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertEquals(rows(spanish()).stream().map(ContentInstance::getTitle).toList(),
                List.of("[es] About us"), "the section written before the failure stays");
        final PageTranslateCommands.Job job = commands.job(spanish());
        Assert.assertEquals(job.state(), PageTranslateCommands.JobState.DONE, "never \"wrote nothing\"");
        Assert.assertEquals(job.notSaved(), List.of("[es] Our team", "[es] Leader", ""),
                "the group, and its items, which had no group to go under");
        Assert.assertTrue(Long.parseLong(cache.getValue(month).orElse("0")) > before, "spent, so not given back");
        Assert.assertTrue(cache.getValue(CacheKeys.translateLockKey(spanish())).isEmpty());
    }

    @Test
    public void aJobWhoseEveryWriteFailsWroteNothingAndGivesTheAllowanceBack() {
        aboutPage();
        final String month = CacheKeys.translateCharsKey("2026-12", PageTranslateCommands.SHARED_BUCKET);
        final String before = cache.getValue(month).orElse("0");
        final PageTranslateCommands commands = editor();
        commands.setContents(who -> failingWrites(who, row -> true));
        Assert.assertTrue(commands.start(spanish()));
        Assert.assertTrue(rows(spanish()).isEmpty());
        final PageTranslateCommands.Job job = commands.job(spanish());
        Assert.assertEquals(job.state(), PageTranslateCommands.JobState.FAILED);
        Assert.assertEquals(job.notSaved(), List.of("[es] About us", "[es] Our team", "[es] Leader", ""));
        Assert.assertEquals(cache.getValue(month).orElse("0"), before);
        Assert.assertTrue(editor().start(spanish()), "and a retry may write it");
    }

    /** Content commands whose store throws, as a DynamoDB error does, for each row {@code fails} picks. */
    private static ContentCommands failingWrites(final Caller who, final Predicate<ContentInstance> fails) {
        final ContentCommands content = new ContentCommands() {
            @Override
            boolean storeContent(final ContentInstance instance, final int retain) {
                if (fails.test(instance)) {
                    throw new IllegalStateException("the table is unreachable");
                }
                return super.storeContent(instance, retain);
            }
        };
        content.setCallerSource(() -> who);
        return content;
    }
}
