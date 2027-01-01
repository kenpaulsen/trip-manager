package org.paulsens.trip.action;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.ProgrammaticTypes;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.content.TemplateScript;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/** The template manager's contracts: privilege gating, referenced-delete refusal, starters, detection. */
public class TemplateCommandsTest {

    @BeforeClass
    public void warmUp() {
        DAO.getInstance();     // seeds the starters and the fake content that references text-only
        // Other suite tests clear caches; locally a cleared partition never rebuilds, so the starter rows
        // (still in the store) vanish from list reads. Re-saving each stored current -- a version-matching
        // save -- puts them back in the cache.
        for (final String id : StarterTemplates.IDS) {
            DAO.getInstance().getTemplateRecord(id, Cached.NO)
                    .ifPresent(rec -> DAO.getInstance().saveTemplate(rec.getCurrent(), 5));
        }
    }

    @Test
    public void aTemplateIsSharedOrOwnedByOneRealOrganization() {
        final TemplateCommands admin = as(true);
        final ContentTemplate template = new ContentTemplate("scope-" + System.nanoTime(), 0, "Scoped", null,
                "<p>{{msg}}</p>", List.of(new Placeholder("msg", Placeholder.Type.TEXT, "Msg", null, true)),
                null, null);
        template.setOrgId("");
        Assert.assertTrue(admin.saveTemplate(template), "the Scope menu's 'shared' choice submits blank");
        Assert.assertNull(template.getOrgId(), "...stored as null, the pre-org-sites row shape");
        Assert.assertEquals(admin.scopeLabel(template), "Shared");
        Assert.assertEquals(admin.scopeLabel(null), "Shared");

        template.setOrgId("no-such-org");
        Assert.assertFalse(admin.saveTemplate(template), "an owner that is not an organization is refused");

        template.setOrgId(FakeData.ACME_ORG_ID);
        Assert.assertTrue(admin.saveTemplate(template));
        Assert.assertEquals(admin.getTemplate(template.getId()).getOrgId(), FakeData.ACME_ORG_ID);
        Assert.assertEquals(admin.scopeLabel(template), "Acme Inc");
        Assert.assertTrue(admin.getScopeChoices().stream()
                .anyMatch(org -> FakeData.ACME_ORG_ID.equals(org.getId().getValue())));
    }

    /** Templates are sharable by id (owner decision 2026-11-24): history answers by id, the LISTING stays scoped. */
    @Test
    public void historyAnswersByIdEvenForAnotherOrganizationsTemplate() {
        final TemplateCommands admin = as(true);
        final ContentTemplate owned = new ContentTemplate("tc-history-owned", 0, "Owned", null, "acme wording",
                List.of(), null, null);
        owned.setOrgId(FakeData.ACME_ORG_ID);
        Assert.assertTrue(admin.saveTemplate(owned));

        final TemplateCommands outsider = as(false);
        Assert.assertEquals(outsider.getHistory("tc-history-owned").size(), 1);
        Assert.assertTrue(outsider.getTemplates().stream().noneMatch(t -> "tc-history-owned".equals(t.getId())),
                "sharable is not discoverable: the listing never shows another organization's template");
    }

    private static TemplateCommands as(final boolean siteAdmin) {
        final TemplateCommands commands = new TemplateCommands();
        commands.setCallerSource(() -> new Caller(
                Person.Id.from("tpl-tester"), siteAdmin,
                new AuditActor("tpl-tester@example.com", "tpl-tester"), new PrivilegeCommands()));
        return commands;
    }

    @Test
    public void savesRequireContentAdmin() {
        final TemplateCommands denied = as(false);
        final ContentTemplate tpl = new ContentTemplate("tc-denied", 0, "X", null, "{{a}}",
                List.of(new Placeholder("a", Placeholder.Type.TEXT, "A", null, false)), null, null);
        Assert.assertFalse(denied.saveTemplate(tpl));
        Assert.assertFalse(denied.deleteTemplate("anything"));
        Assert.assertEquals(denied.installStarterTemplates(), 0);

        final TemplateCommands admin = as(true);
        Assert.assertTrue(admin.saveTemplate(tpl));
        Assert.assertEquals(tpl.getVersion(), 1);
        Assert.assertFalse(admin.saveTemplate(null));
        final ContentTemplate blankId = new ContentTemplate(" ", 0, "X", null, "b", null, null, null);
        Assert.assertFalse(admin.saveTemplate(blankId));
    }

    @Test
    public void kindFilteredListingNarrowsAndFailsOpen() {
        final TemplateCommands admin = as(true);
        final List<ContentTemplate> mailOnly = admin.getTemplates("MAIL");
        Assert.assertFalse(mailOnly.isEmpty(), "the three MAIL starters exist");
        Assert.assertTrue(mailOnly.stream().allMatch(t -> t.getKind() == TemplateKind.MAIL));
        Assert.assertTrue(mailOnly.size() < admin.getTemplates().size(), "a real narrowing, not the full list");
        // Lower case works (the menu link passes MAIL, but hand-typed URLs happen).
        Assert.assertEquals(admin.getTemplates("mail"), mailOnly);
        // Blank, null, and bogus all fail OPEN to the full list -- an empty ?kind= arrives as "".
        Assert.assertEquals(admin.getTemplates(""), admin.getTemplates());
        Assert.assertEquals(admin.getTemplates(null), admin.getTemplates());
        Assert.assertEquals(admin.getTemplates("NOT_A_KIND"), admin.getTemplates());
    }

    @Test
    public void referencedTemplatesRefuseToDelete() {
        // FakeData's intro/event instances reference text-only -- deleting it would break published pages.
        final TemplateCommands admin = as(true);
        Assert.assertFalse(admin.deleteTemplate(StarterTemplates.TEXT_ONLY_ID));
        Assert.assertTrue(DAO.getInstance().getTemplate(StarterTemplates.TEXT_ONLY_ID, Cached.NO).isPresent());
        Assert.assertFalse(admin.deleteTemplate(" "));
    }

    @Test
    public void unreferencedTemplatesDeleteAndReinstall() {
        final TemplateCommands admin = as(true);
        // Nothing references the image starter; it deletes -- and install restores exactly the missing one.
        Assert.assertEquals(admin.installStarterTemplates(), 0, "all starters present already");
        Assert.assertTrue(admin.deleteTemplate(StarterTemplates.IMAGE_ID));
        Assert.assertTrue(DAO.getInstance().getTemplate(StarterTemplates.IMAGE_ID, Cached.NO).isEmpty());
        Assert.assertEquals(admin.installStarterTemplates(), 1);
        Assert.assertTrue(DAO.getInstance().getTemplate(StarterTemplates.IMAGE_ID, Cached.NO).isPresent());
    }

    @Test
    public void unknownTemplateAnswersBlankUnderThatId() {
        final TemplateCommands admin = as(true);
        final ContentTemplate blank = admin.getTemplate("tc-never-saved");
        Assert.assertEquals(blank.getId(), "tc-never-saved");
        Assert.assertEquals(blank.getVersion(), 0);
        Assert.assertNotNull(admin.getTemplate(null));
        Assert.assertEquals(admin.getTemplate("tc-never-saved", 3).getId(), "tc-never-saved");
    }

    @Test
    public void aSettingItsTypeCannotUseIsNotStored() {
        final TemplateCommands admin = as(true);
        final Placeholder link = new Placeholder("link", Placeholder.Type.URL, "Link", null, false, null,
                List.of("a", "b"), Placeholder.FORMAT_CSS_LENGTH);
        link.setTranslate(Boolean.TRUE);
        final Placeholder words = new Placeholder("words", Placeholder.Type.TEXT, "Words", null, false, null,
                List.of("left", "over"), null);
        words.setTranslate(Boolean.TRUE);
        final Placeholder menu = new Placeholder("tone", Placeholder.Type.CHOICE, "Tone", null, false, "dark",
                List.of("light", "dark"), Placeholder.FORMAT_CSS_LENGTH);
        final Placeholder height = new Placeholder("height", Placeholder.Type.TEXT, "Height", null, false, null,
                null, Placeholder.FORMAT_CSS_LENGTH);
        height.setTranslate(Boolean.FALSE);
        Assert.assertTrue(admin.saveTemplate(new ContentTemplate("tc-type-settings", 0, "T", null,
                "<a href=\"{{link}}\">{{words}}</a> {{tone}} {{height}}",
                new ArrayList<>(List.of(link, words, menu, height)), null, null)));

        final List<Placeholder> stored = admin.getTemplate("tc-type-settings").getPlaceholders();
        Assert.assertNull(stored.get(0).getFormat(), "a link never carries the length check it had as text");
        Assert.assertEquals(stored.get(0).getOptions(), List.of(), "nor a menu's choices");
        Assert.assertNull(stored.get(0).getTranslate(), "nor a Translate choice: a link is never words");
        Assert.assertEquals(stored.get(1).getOptions(), List.of(), "plain text keeps no choices");
        Assert.assertNull(stored.get(1).getTranslate(), "a box left at its default stores nothing");
        Assert.assertEquals(stored.get(2).getOptions(), List.of("light", "dark"), "a menu keeps its choices");
        Assert.assertNull(stored.get(2).getFormat(), "and drops a length check");
        Assert.assertEquals(stored.get(3).getFormat(), Placeholder.FORMAT_CSS_LENGTH, "plain text keeps its length");
        Assert.assertNull(stored.get(3).getTranslate(), "and a length is not translated by default");
    }

    @Test
    public void historyAndRestore() {
        final TemplateCommands admin = as(true);
        final ContentTemplate tpl = new ContentTemplate("tc-history", 0, "H", null, "one {{a}}",
                List.of(new Placeholder("a", Placeholder.Type.TEXT, "A", null, false)), null, null);
        Assert.assertTrue(admin.saveTemplate(tpl));
        final ContentTemplate edit = admin.getTemplate("tc-history");
        edit.setBody("two {{a}}");
        Assert.assertTrue(admin.saveTemplate(edit));

        Assert.assertEquals(admin.getHistory("tc-history").stream().map(ContentTemplate::getVersion).toList(),
                List.of(2, 1));
        Assert.assertTrue(admin.restoreTemplate("tc-history", 1));
        final ContentTemplate restored = admin.getTemplate("tc-history");
        Assert.assertEquals(restored.getVersion(), 3, "restore is a new version");
        Assert.assertEquals(restored.getBody(), "one {{a}}");
        Assert.assertFalse(admin.restoreTemplate("tc-history", 99));
        Assert.assertFalse(admin.restoreTemplate("no-such", 1));
        Assert.assertTrue(admin.getHistory("no-such").isEmpty());
    }

    @Test
    public void getVersionFallsBackToLatest() {
        final TemplateCommands admin = as(true);
        final ContentTemplate current = admin.getTemplate(StarterTemplates.YOUTUBE_VIDEO_ID, 999);
        Assert.assertEquals(current.getId(), StarterTemplates.YOUTUBE_VIDEO_ID,
                "an aged-out pinned version answers the latest rather than nothing");
        Assert.assertTrue(current.getVersion() >= 1);
    }

    private static ContentTemplate fieldedContainer(final String id, final Placeholder... prompts) {
        return new ContentTemplate(id, 0, "Fielded", null,
                "<section class=\"{{tone}}\">{{children:start}}{{child}}{{children:end}}<a>{{label}}</a></section>",
                new ArrayList<>(List.of(prompts)), null, null, TemplateKind.CONTAINER, null, null, null);
    }

    /** A group declares prompts of its own, the settings of each section built on it, under a section's rules. */
    @Test
    public void aContainerKeepsItsOwnPromptsUnderASectionsRules() {
        final TemplateCommands admin = as(true);
        final Placeholder tone = new Placeholder("tone", Placeholder.Type.CHOICE, "Tone", null, false, null,
                List.of("plain", "dark"), null);
        final Placeholder label = new Placeholder(" label ", Placeholder.Type.TEXT, "Label", null, true);
        Assert.assertTrue(admin.saveTemplate(fieldedContainer("tpl-fielded", tone, label)));
        Assert.assertEquals(admin.getTemplate("tpl-fielded").getPlaceholders().stream()
                .map(Placeholder::getName).toList(), List.of("tone", "label"), "kept, and normalized as a section's");

        for (final String reserved : List.of("child", " child ")) {
            Assert.assertFalse(admin.saveTemplate(fieldedContainer("tpl-fielded-child",
                            new Placeholder(reserved, Placeholder.Type.TEXT, "Child", null, false))),
                    "{{child}} is the body's word for where an item goes: '" + reserved + "'");
        }
        Assert.assertFalse(admin.saveTemplate(fieldedContainer("tpl-fielded-menu",
                new Placeholder("tone", Placeholder.Type.CHOICE, "Tone", null, false))), "a menu needs options");
        Assert.assertFalse(admin.saveTemplate(fieldedContainer("tpl-fielded-sample",
                        new Placeholder("tone", Placeholder.Type.CHOICE, "Tone", null, false, "loud",
                                List.of("plain", "dark"), null))),
                "a menu's sample is one of its options");

        final ContentTemplate detecting = fieldedContainer("tpl-fielded-detect", tone);
        admin.detectPlaceholders(detecting);
        Assert.assertEquals(detecting.getPlaceholders().stream().map(Placeholder::getName).toList(),
                List.of("tone", "label"), "its fields are offered; child and the colon words never are");
        Assert.assertTrue(admin.deleteTemplate("tpl-fielded"));
    }

    @Test
    public void detectPlaceholdersAppendsOnlyMissingOnes() {
        final TemplateCommands admin = as(true);
        final ContentTemplate tpl = new ContentTemplate("tc-detect", 0, "D", null,
                "{{known}} and {{fresh}} and {{fresh}}",
                new ArrayList<>(List.of(
                        new Placeholder("known", Placeholder.Type.URL, "Known", null, true))),
                null, null);
        admin.detectPlaceholders(tpl);
        Assert.assertEquals(tpl.getPlaceholders().size(), 2, "one existing + one detected, deduped");
        final Placeholder detected = tpl.getPlaceholders().get(1);
        Assert.assertEquals(detected.getName(), "fresh");
        Assert.assertEquals(detected.getType(), Placeholder.Type.TEXT, "detected placeholders default TEXT");
        final Placeholder known = tpl.getPlaceholders().get(0);
        Assert.assertEquals(known.getType(), Placeholder.Type.URL, "existing declarations untouched");
        admin.detectPlaceholders(null);     // must not throw
    }

    @Test
    public void placeholderTypesForTheMenu() {
        // MULTI_CHOICE, PERSON and ORDER are dialog-meaningless without a programmatic type behind them; CHOICE is
        // a menu of the row's own Options since 2026-11-25.
        final List<Placeholder.Type> types = as(true).getPlaceholderTypes();
        Assert.assertTrue(types.contains(Placeholder.Type.CHOICE));
        Assert.assertFalse(types.contains(Placeholder.Type.MULTI_CHOICE));
        Assert.assertFalse(types.contains(Placeholder.Type.PERSON));
        Assert.assertFalse(types.contains(Placeholder.Type.ORDER));
        Assert.assertEquals(types.size(), Placeholder.Type.values().length - 3);
        Assert.assertEquals(as(true).getPlaceholderFormats(), List.of(Placeholder.FORMAT_CSS_LENGTH));
    }

    /** A hand-written menu needs its choices, its sample is one of them, and a save keeps both new fields. */
    @Test
    public void aMenuPromptNeedsOptionsAndASaveKeepsThem() {
        final TemplateCommands admin = as(true);
        final ContentTemplate bare = new ContentTemplate("tc-menu-" + System.nanoTime(), 0, "Menu", null,
                "<div class=\"x-{{tone}}\" style=\"height:{{h}}\"></div>",
                new ArrayList<>(List.of(new Placeholder("tone", Placeholder.Type.CHOICE, "Tone", null, false),
                        new Placeholder("h", Placeholder.Type.TEXT, "H", null, false))), null, null);
        Assert.assertFalse(admin.saveTemplate(bare), "a menu with nothing to choose");
        final Placeholder tone = bare.getPlaceholders().get(0);
        tone.setOptionsText(" plain, dark,, plain ");
        Assert.assertEquals(tone.getOptions(), List.of("plain", "dark"));
        tone.setSample("tint");
        Assert.assertFalse(admin.saveTemplate(bare), "a sample nobody can choose");
        tone.setSample("dark");
        bare.getPlaceholders().get(1).setFormat(Placeholder.FORMAT_CSS_LENGTH);
        Assert.assertTrue(admin.saveTemplate(bare));
        final ContentTemplate stored = DAO.getInstance().getTemplate(bare.getId(), Cached.NO).orElseThrow();
        Assert.assertEquals(stored.getPlaceholders().get(0).getOptions(), List.of("plain", "dark"));
        Assert.assertEquals(stored.getPlaceholders().get(1).getFormat(), Placeholder.FORMAT_CSS_LENGTH);

        final ContentTemplate edit = stored.copy();
        edit.getPlaceholders().get(1).setFormat("made-up");
        Assert.assertTrue(admin.saveTemplate(edit));
        Assert.assertNull(DAO.getInstance().getTemplate(bare.getId(), Cached.NO).orElseThrow().getPlaceholders()
                .get(1).getFormat(), "an unknown format is not kept as if it were checked");
    }

    @Test
    public void kindIsImmutableAfterCreation() {
        final TemplateCommands admin = as(true);
        final ContentTemplate created = new ContentTemplate("tpl-kind-lock", 0, "Kind Lock", null, "",
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertTrue(admin.saveTemplate(created));

        final ContentTemplate flipped = admin.getTemplate("tpl-kind-lock");
        flipped.setKind(TemplateKind.STANDARD);
        flipped.setBody("<p>now standard?</p>");
        Assert.assertFalse(admin.saveTemplate(flipped), "kind may not change after creation");
        Assert.assertTrue(admin.deleteTemplate("tpl-kind-lock"));
    }

    @Test
    public void containerConfigIsValidated() {
        final TemplateCommands admin = as(true);
        final ContentTemplate zeroMax = new ContentTemplate("tpl-bad-max", 0, "Bad Max", null, "",
                List.of(), null, null, TemplateKind.CONTAINER, null, 0, null);
        Assert.assertFalse(admin.saveTemplate(zeroMax), "a zero child limit is nonsense");

        final ContentTemplate nested = new ContentTemplate("tpl-nested", 0, "Nested", null, "",
                List.of(), null, null, TemplateKind.CONTAINER,
                List.of(StarterTemplates.CONTAINER_ID), null, null);
        Assert.assertFalse(admin.saveTemplate(nested), "containers may not allow containers");

        // A container body is the row wrapped around each child, so it must say where the child renders:
        // without the slot every child would silently vanish from the page.
        final ContentTemplate slotless = new ContentTemplate("tpl-slotless", 0, "Slotless", null,
                "<p>no slot here</p>", List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertFalse(admin.saveTemplate(slotless), "a body must mark where the child goes");

        final ContentTemplate unbalanced = new ContentTemplate("tpl-unbalanced", 0, "Unbalanced", null,
                "<div>{{child}}", List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertFalse(admin.saveTemplate(unbalanced), "a row is validated like any other fragment");

        // The once-around wrapper: an unclosed region would emit a stray <ul> into the page.
        final ContentTemplate halfRegion = new ContentTemplate("tpl-half-region", 0, "Half", null,
                "<ul>{{children:start}}<li>{{child}}</li></ul>",
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertFalse(admin.saveTemplate(halfRegion), "{{children:start}} must be closed");

        final String wrapped = "<ul class=\"ev\">{{children:start}}<li>{{child:title}}{{child}}</li>"
                + "{{children:end}}</ul>";
        final ContentTemplate wrapping = new ContentTemplate("tpl-wrapped", 0, "Wrapped", null, wrapped,
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertTrue(admin.saveTemplate(wrapping), "a paired region carrying a wrapper saves");
        Assert.assertEquals(admin.getTemplate("tpl-wrapped").getBody(), wrapped);
        Assert.assertTrue(admin.deleteTemplate("tpl-wrapped"));

        final String row = "<li class=\"ev\"><h4>{{child:title}}</h4>{{child}}</li>";
        final ContentTemplate sound = new ContentTemplate("tpl-good-container", 0, "Good", null,
                row, List.of(), null, null, TemplateKind.CONTAINER,
                List.of(StarterTemplates.TEXT_ONLY_ID), 3, null);
        Assert.assertTrue(admin.saveTemplate(sound));
        Assert.assertEquals(admin.getTemplate("tpl-good-container").getBody(), row,
                "the container's row is kept verbatim");

        final ContentTemplate blank = new ContentTemplate("tpl-blank-container", 0, "Blank", null, "",
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertTrue(admin.saveTemplate(blank), "blank means the built-in row");
        Assert.assertTrue(admin.deleteTemplate("tpl-blank-container"));
        Assert.assertTrue(admin.getChildTemplateChoices().stream()
                .noneMatch(t -> t.getKind() == TemplateKind.CONTAINER),
                "the allowed-children picker never offers containers");
        Assert.assertTrue(admin.deleteTemplate("tpl-good-container"));
    }

    @Test
    public void programmaticTemplatesCopyTheirTypeProperties() {
        final TemplateCommands admin = as(true);
        final ContentTemplate unknown = new ContentTemplate("tpl-bad-type", 0, "Bad Type", null, "",
                List.of(), null, null, TemplateKind.PROGRAMMATIC, null, null, "no-such-type");
        Assert.assertFalse(admin.saveTemplate(unknown), "the type must be registered");

        final ContentTemplate created = new ContentTemplate("tpl-pilg-copy", 0, "Pilg Copy", null, "",
                List.of(), null, null, TemplateKind.PROGRAMMATIC, null, null, "pilgrimages");
        Assert.assertTrue(admin.saveTemplate(created));
        Assert.assertFalse(admin.getTemplate("tpl-pilg-copy").getPlaceholders().isEmpty(),
                "the type's properties become the placeholders on create");
        Assert.assertTrue(admin.deleteTemplate("tpl-pilg-copy"));
    }

    /**
     * A live section with a layout (docs/content-templates.md, "Live sections with a layout") keeps its body, checked
     * as a template body and for words the section does not know; any other programmatic template still has none.
     */
    @Test
    public void aLiveSectionKeepsItsCheckedLayoutAndNoOtherProgrammaticTemplateHasOne() {
        final TemplateCommands admin = as(true);
        final ContentTemplate facts = new ContentTemplate("tpl-facts-layout", 0, "Facts Layout", null,
                "<p>{{trip:destination}}</p>", List.of(), null, null, TemplateKind.PROGRAMMATIC, null, null,
                StarterTemplates.TRIP_DETAILS_ID);
        Assert.assertTrue(admin.hasLayout(facts));
        Assert.assertTrue(admin.layoutWords(facts).contains("{{trip:destination}}"), admin.layoutWords(facts));
        Assert.assertTrue(admin.saveTemplate(facts));
        final ContentTemplate stored = admin.getTemplate("tpl-facts-layout");
        Assert.assertEquals(stored.getBody(), "<p>{{trip:destination}}</p>", "the layout is kept");
        Assert.assertTrue(stored.getPlaceholders().stream().anyMatch(ph -> "tone".equals(ph.getName())),
                "the type's properties, the Tone among them");
        stored.setBody("<p>{{trip:nope}}</p>");
        Assert.assertFalse(admin.saveTemplate(stored), "a word the section does not know is refused");
        stored.setBody("<div><span>never closed</div>");
        Assert.assertFalse(admin.saveTemplate(stored), "and so is broken markup");
        Assert.assertEquals(admin.getTemplate("tpl-facts-layout").getBody(), "<p>{{trip:destination}}</p>");
        Assert.assertTrue(admin.deleteTemplate("tpl-facts-layout"));

        final ContentTemplate other = new ContentTemplate("tpl-pilg-body", 0, "Pilg Body", null, "<p>x</p>",
                List.of(), null, null, TemplateKind.PROGRAMMATIC, null, null, "pilgrimages");
        Assert.assertFalse(admin.hasLayout(other));
        Assert.assertEquals(admin.layoutWords(other), "");
        Assert.assertTrue(admin.saveTemplate(other));
        Assert.assertEquals(admin.getTemplate("tpl-pilg-body").getBody(), "", "a type with no layout has no body");
        Assert.assertTrue(admin.deleteTemplate("tpl-pilg-body"));
        Assert.assertFalse(admin.hasLayout(null));
        Assert.assertFalse(admin.hasLayout(new ContentTemplate("tpl-plain", 0, "Plain", null, "<p>x</p>",
                List.of(), null, null)), "a hand-written template's body is not a layout");
        Assert.assertEquals(admin.layoutPrefix(facts), "trip");
        Assert.assertEquals(admin.layoutPrefix(other), "", "no layout, no prefix");
    }

    /** A File's layout (2026-11-26) keeps its own words and refuses a trip section's. */
    @Test
    public void aFileKeepsItsLayoutInItsOwnWords() {
        final TemplateCommands admin = as(true);
        final ContentTemplate file = new ContentTemplate("tpl-file-layout", 0, "File Layout", null,
                "<a href=\"{{file:url}}\">{{file:title}}</a>", List.of(), null, null, TemplateKind.PROGRAMMATIC,
                null, null, StarterTemplates.FILE_ID);
        Assert.assertTrue(admin.hasLayout(file));
        Assert.assertEquals(admin.layoutPrefix(file), "file");
        Assert.assertTrue(admin.layoutWords(file).contains("{{#file:description}}"), admin.layoutWords(file));
        Assert.assertTrue(admin.saveTemplate(file));
        final ContentTemplate stored = admin.getTemplate("tpl-file-layout");
        Assert.assertEquals(stored.getBody(), "<a href=\"{{file:url}}\">{{file:title}}</a>", "the layout is kept");
        stored.setBody("<p>{{trip:destination}}</p>");
        Assert.assertFalse(admin.saveTemplate(stored), "a trip word is not a File's");
        Assert.assertTrue(admin.deleteTemplate("tpl-file-layout"));
    }

    /**
     * A programmatic row written against an older registry (production's starters predate
     * {@code includeOrgs}) reads with its type's LIVE properties in the manager, the row itself is left
     * alone by reading, and the next save writes the live list back -- the stored list is advisory.
     */
    @Test
    public void programmaticRowsReadTheirTypesLivePropertiesAndCatchUpOnSave() {
        final TemplateCommands admin = as(true);
        final ContentTemplate stale = new ContentTemplate("tpl-stale-albums", 0, "Stale Albums", null, "",
                List.of(new Placeholder("windowDays", Placeholder.Type.TEXT, "Window", null, false)),
                null, null, TemplateKind.PROGRAMMATIC, null, null, "photo-albums");
        Assert.assertTrue(DAO.getInstance().saveTemplate(stale, 5));
        final List<String> live = ProgrammaticTypes.byId("photo-albums").orElseThrow().getProperties().stream()
                .map(Placeholder::getName).toList();

        final ContentTemplate shown = admin.getTemplate("tpl-stale-albums");
        Assert.assertEquals(shown.getPlaceholders().stream().map(Placeholder::getName).toList(), live,
                "the manager's copy carries the live list");
        Assert.assertEquals(admin.getTemplate("tpl-stale-albums", 1).getPlaceholders().stream()
                .map(Placeholder::getName).toList(), live, "so does a specific retained version");
        Assert.assertEquals(DAO.getInstance().getTemplate("tpl-stale-albums", Cached.NO).orElseThrow()
                .getPlaceholders().size(), 1, "reading rewrites nothing");

        shown.setPlaceholders(List.of());   // whatever the editor submits, the type decides
        Assert.assertTrue(admin.saveTemplate(shown));
        Assert.assertEquals(DAO.getInstance().getTemplate("tpl-stale-albums", Cached.NO).orElseThrow()
                .getPlaceholders().stream().map(Placeholder::getName).toList(), live,
                "a save writes the live list into the row");
        Assert.assertTrue(admin.deleteTemplate("tpl-stale-albums"));
    }

    @Test
    public void brokenTemplateBodiesAreRejected() {
        final TemplateCommands admin = as(true);
        final ContentTemplate broken = new ContentTemplate("tpl-broken-body", 0, "Broken", null,
                "<div><span>never closed</div>", List.of(), null, null);
        Assert.assertFalse(admin.saveTemplate(broken), "a structurally broken body must not save");
        broken.setBody("<div><p>fine</p></div>");
        Assert.assertTrue(admin.saveTemplate(broken));
        Assert.assertTrue(admin.deleteTemplate("tpl-broken-body"));
    }

    /**
     * A body is checked as it is used once filled: a placeholder between table tags, a whole mail document and a
     * container's bare table row all render soundly, and were refused when the raw text was read as a page's body
     * (review, 2026-11-24).
     */
    @Test
    public void templatesShapedAroundTablesAndWholeMailDocumentsSave() {
        final TemplateCommands admin = as(true);
        final String rows = "<table class=\"sched\"><tbody>{{rows}}</tbody></table>";
        final ContentTemplate table = new ContentTemplate("tpl-table-rows", 0, "Rows", null, rows, List.of(),
                null, null);
        Assert.assertTrue(admin.saveTemplate(table), "a placeholder standing for table rows");
        Assert.assertTrue(admin.deleteTemplate("tpl-table-rows"));

        final String mail = "<!DOCTYPE html><html><head><style>p { color: #333; }</style></head>"
                + "<body><p>Dear {{firstName}},</p></body></html>";
        final ContentTemplate whole = new ContentTemplate("tpl-whole-mail", 0, "Whole", null, mail, List.of(),
                null, null, TemplateKind.MAIL, null, null, null);
        Assert.assertTrue(admin.saveTemplate(whole), "a mail template pasted as a whole document");
        Assert.assertTrue(admin.deleteTemplate("tpl-whole-mail"));

        for (final String body : new String[] {
            "<table><tbody>{{children:start}}<tr><td>{{child}}</td></tr>{{children:end}}</tbody></table>",
            "<tr><td>{{child:title}}</td><td>{{child}}</td></tr>",
        }) {
            final ContentTemplate container = new ContentTemplate("tpl-table-container", 0, "Table", null, body,
                    List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
            Assert.assertTrue(admin.saveTemplate(container), body);
            Assert.assertTrue(admin.deleteTemplate("tpl-table-container"));
        }
        final ContentTemplate stray = new ContentTemplate("tpl-table-stray", 0, "Stray", null,
                "<table><tbody>{{rows}}</tbody></table></div>", List.of(), null, null);
        Assert.assertFalse(admin.saveTemplate(stray), "taking the placeholders out hides no real problem");
    }

    @Test
    public void aRichTextTokenInsideAParagraphWarnsButStillSaves() {
        final TemplateCommands admin = as(true);
        final ContentTemplate nested = new ContentTemplate("tc-rich-in-p", 0, "Nested", null,
                "<p><img src=\"{{imageUrl}}\">{{caption}}</p>",
                List.of(new Placeholder("imageUrl", Placeholder.Type.IMAGE_URL, "Image", null, false),
                        new Placeholder("caption", Placeholder.Type.RICH_TEXT, "Caption", null, false)),
                null, null);
        // Advisory only: the body is valid HTML, and an existing template must never become unsaveable.
        // The warning itself needs a FacesContext, so the message text is covered by RichTextRulesTest.
        Assert.assertTrue(admin.saveTemplate(nested));
        Assert.assertEquals(nested.getVersion(), 1);
        Assert.assertTrue(admin.deleteTemplate("tc-rich-in-p"));
    }

    @Test
    public void templatesListIncludesStarters() {
        final List<String> ids = as(true).getTemplates().stream().map(ContentTemplate::getId).toList();
        Assert.assertTrue(ids.contains(StarterTemplates.TEXT_ONLY_ID), "" + ids);
        Assert.assertTrue(ids.contains(StarterTemplates.YOUTUBE_VIDEO_ID), "" + ids);
    }

    @Test
    public void tagsAreNormalizedOnSaveAndOfferedBackForReuse() {
        Assert.assertEquals(TemplateCommands.normalizeTags(null), List.of());
        final List<String> typed = new ArrayList<>(List.of("  Hero ", "HERO", "", "full   width", "x".repeat(45)));
        typed.add(null);
        Assert.assertEquals(TemplateCommands.normalizeTags(typed),
                List.of("hero", "full width", "x".repeat(TemplateCommands.MAX_TAG_LENGTH)),
                "trimmed, lower-cased, collapsed, deduplicated, cut to length");
        final List<String> many = new ArrayList<>();
        for (int i = 0; i < TemplateCommands.MAX_TAGS + 5; i++) {
            many.add("tag" + i);
        }
        Assert.assertEquals(TemplateCommands.normalizeTags(many).size(), TemplateCommands.MAX_TAGS);

        final TemplateCommands admin = as(true);
        final ContentTemplate tpl = new ContentTemplate("tc-tags-" + System.nanoTime(), 0, "Tagged", null, "{{a}}",
                List.of(new Placeholder("a", Placeholder.Type.TEXT, "A", null, false)), null, null);
        tpl.setTags(List.of(" Zebra-Crossing ", "zebra-crossing", "Okapi"));
        tpl.setChildOnly(true);
        tpl.setFullWidth(true);
        Assert.assertTrue(admin.saveTemplate(tpl));
        final ContentTemplate stored = admin.getTemplate(tpl.getId());
        Assert.assertEquals(stored.getTags(), List.of("zebra-crossing", "okapi"));
        Assert.assertTrue(stored.isChildOnly() && stored.isFullWidth(), "a section template keeps both flags");

        Assert.assertEquals(admin.completeTag("ZEBRA"), List.of("zebra", "zebra-crossing"),
                "what was typed, as it would be stored, then the tag in use that holds it");
        Assert.assertEquals(admin.completeTag(" Zebra-Crossing"), List.of("zebra-crossing"), "a tag in use, once");
        final List<String> crossings = admin.completeTag("cross");
        Assert.assertEquals(crossings.get(0), "cross", "the typed word leads, so one Enter takes it");
        Assert.assertTrue(crossings.contains("zebra-crossing"), crossings.toString());
        final List<String> all = admin.completeTag(null);
        Assert.assertTrue(all.containsAll(List.of("okapi", "zebra-crossing", "hero", "full-width")), all.toString());
        Assert.assertEquals(all, all.stream().sorted().distinct().toList(), "each once, in order");
        Assert.assertEquals(admin.completeTag("no-tag-holds-this"), List.of("no-tag-holds-this"),
                "a new tag is offered as itself");
        final List<String> startsFirst = admin.completeTag("o");
        Assert.assertTrue(startsFirst.indexOf("okapi") < startsFirst.indexOf("zebra-crossing"),
                "a tag that starts with what was typed comes before one that only holds it: " + startsFirst);
    }

    @Test
    public void listingFlagsAreClearedWhereTheyCannotApply() {
        final TemplateCommands admin = as(true);
        final ContentTemplate mail = new ContentTemplate("tc-mail-flags-" + System.nanoTime(), 0, "Subject", null,
                "<p>x</p>", List.of(), null, null, TemplateKind.MAIL, null, null, null);
        mail.setTags(List.of("hero"));
        mail.setChildOnly(true);
        mail.setFullWidth(true);
        Assert.assertTrue(admin.saveTemplate(mail));
        final ContentTemplate storedMail = admin.getTemplate(mail.getId());
        Assert.assertTrue(storedMail.getTags().isEmpty(), "no Add dialog offers an email body");
        Assert.assertFalse(storedMail.isChildOnly() || storedMail.isFullWidth());

        final ContentTemplate group = new ContentTemplate("tc-group-flags-" + System.nanoTime(), 0, "Group", null, "",
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        group.setChildOnly(true);
        group.setFullWidth(true);
        Assert.assertTrue(admin.saveTemplate(group));
        final ContentTemplate storedGroup = admin.getTemplate(group.getId());
        Assert.assertFalse(storedGroup.isChildOnly(), "a group can never sit inside a group");
        Assert.assertTrue(storedGroup.isFullWidth(), "but it may be a band");
    }

    @Test
    public void usageCountsCurrentItemsPerTemplateWithinTheScope() {
        final String id = "tc-usage-" + System.nanoTime();
        Assert.assertTrue(DAO.getInstance().saveTemplate(new ContentTemplate(id, 0, "Counted", null, "<p>{{a}}</p>",
                List.of(new Placeholder("a", Placeholder.Type.TEXT, "A", null, false)), null, null), 5));
        // Pages of this test's own, so no other test's page gains a row: one of no organization, one of Acme's.
        final String acmePage = "page:org:" + FakeData.ACME_ORG_ID + ":" + id;
        saveItem(id + "-shared", "page:shared:" + id, id);
        saveItem(id + "-acme", acmePage, id);
        // A group on Acme's page with one item inside: the item's organization comes from its group's row.
        saveItem(id + "-group", acmePage, StarterTemplates.CONTAINER_ID);
        saveItem(id + "-inside", id + "-group", id);

        final TemplateCommands admin = as(true);
        Assert.assertEquals(admin.usageCounts(null).get(id), Integer.valueOf(3), "every page");
        Assert.assertEquals(admin.usageCounts().get(id), Integer.valueOf(3), "the shared site has no scope of its own");
        Assert.assertEquals(admin.usageCounts(FakeData.ACME_ORG_ID).get(id), Integer.valueOf(2),
                "an organization's pages only, its groups' items included");
        Assert.assertNull(admin.usageCounts("no-such-org").get(id));
        Assert.assertNull(admin.usageCounts(null).get("no-such-template"), "an unused template has no entry");
        Assert.assertEquals(admin.usedBy(id), 3, "one template's count, for the Add drawer");
        Assert.assertEquals(admin.usedBy("no-such-template"), 0);
        Assert.assertEquals(admin.usedBy(null), 0);
        Assert.assertTrue(admin.usageCounts(null).get(StarterTemplates.TEXT_ONLY_ID) > 0, "the seeded page uses it");
        Assert.assertTrue(as(false).usageCounts(null).isEmpty(), "site-wide counts are for site staff");
        Assert.assertTrue(as(false).usageCounts(FakeData.ACME_ORG_ID).isEmpty(), "and an org's for its own editors");
    }

    private static void saveItem(final String id, final String section, final String templateId) {
        Assert.assertTrue(DAO.getInstance().saveContent(new ContentInstance(id, section, "Usage " + id, templateId, 1,
                new HashMap<>(), null, 0, 0, null, "tpl-tester"), 5), id);
    }

    @Test
    public void aDeepLinkOpensABlankTemplateOrOneTheCallerMayAuthor() {
        final TemplateCommands admin = as(true);
        final ContentTemplate fresh = admin.deepLinkTemplate("1", null);
        Assert.assertEquals(fresh.getId(), "", "what the New Template button starts from");
        Assert.assertEquals(fresh.getVersion(), 0);
        final ContentTemplate edit = admin.deepLinkTemplate(null, StarterTemplates.TEXT_ONLY_ID);
        Assert.assertEquals(edit.getId(), StarterTemplates.TEXT_ONLY_ID);
        Assert.assertTrue(edit.getVersion() > 0, "the stored row, as an editable copy");
        Assert.assertEquals(admin.deepLinkTemplate("1", StarterTemplates.TEXT_ONLY_ID).getId(), "", "new wins");

        Assert.assertNull(admin.deepLinkTemplate(null, null), "no deep link at all");
        Assert.assertNull(admin.deepLinkTemplate("0", " "));
        Assert.assertNull(admin.deepLinkTemplate("", "no-such-template"), "an unknown id opens nothing");
        Assert.assertNull(as(false).deepLinkTemplate(null, StarterTemplates.TEXT_ONLY_ID),
                "a row the caller may only read opens nothing");
    }

    // ------------------------------------------------------------------ who authors which kind (2026-12)

    /**
     * A caller over a privilege store that answers yes to exactly the named grants (base, scope; a null scope is
     * global): the kind gates are tested without touching the shared store's rows.
     */
    private static Caller holding(final String... baseAndScope) {
        final PrivilegeCommands privs = TestCallers.grantsNothing();
        final Person.Id who = Person.Id.from("tpl-holder-" + System.nanoTime());
        for (int i = 0; i < baseAndScope.length; i += 2) {
            Mockito.when(privs.check(baseAndScope[i], baseAndScope[i + 1], who)).thenReturn(true);
        }
        return new Caller(who, false, new AuditActor(who.getValue() + "@example.com", who.getValue()), privs);
    }

    private static TemplateCommands as(final Caller caller) {
        final TemplateCommands commands = new TemplateCommands();
        commands.setCallerSource(() -> caller);
        return commands;
    }

    private static ContentTemplate kindOf(final String id, final TemplateKind kind, final String orgId,
            final String body) {
        final ContentTemplate template = new ContentTemplate(id, 0, id, null, body,
                List.of(new Placeholder("msg", Placeholder.Type.TEXT, "Msg", null, false)), null, null);
        template.setKind(kind);
        template.setOrgId(orgId);
        return template;
    }

    @Test
    public void mayAuthorInFollowsTheKind() {
        final String acme = FakeData.ACME_ORG_ID;
        final String beta = FakeData.BETA_ORG_ID;
        final Caller webDev = holding(PrivilegeCommands.WEBDEV, acme);
        final Caller editor = holding(PrivilegeCommands.EDITOR, acme);
        final Caller mailer = holding(PrivilegeCommands.EMAIL_ADMIN, acme);
        final Caller content = holding(PrivilegeCommands.CONTENT_ADMIN, null);
        final Caller legacy = holding(PrivilegeCommands.CONTENT_ADMIN, acme);
        final Caller siteAdmin = TestCallers.siteAdminHoldingNothing();

        // Page templates: the global contentAdmin anywhere, the org's web dev in its own org.
        Assert.assertTrue(TemplateCommands.mayAuthorIn(webDev, TemplateKind.STANDARD, acme));
        Assert.assertTrue(TemplateCommands.mayAuthorIn(webDev, TemplateKind.CONTAINER, acme));
        Assert.assertFalse(TemplateCommands.mayAuthorIn(webDev, TemplateKind.STANDARD, beta), "another org");
        Assert.assertFalse(TemplateCommands.mayAuthorIn(webDev, TemplateKind.STANDARD, null), "shared");
        Assert.assertFalse(TemplateCommands.mayAuthorIn(webDev, TemplateKind.MAIL, acme), "email is emailAdmin's");
        Assert.assertFalse(TemplateCommands.mayAuthorIn(editor, TemplateKind.STANDARD, acme), "an editor authors none");
        Assert.assertFalse(TemplateCommands.mayAuthorIn(legacy, TemplateKind.STANDARD, acme),
                "a leftover org-scoped contentAdmin authors nothing");
        Assert.assertTrue(TemplateCommands.mayAuthorIn(content, TemplateKind.STANDARD, null));
        Assert.assertTrue(TemplateCommands.mayAuthorIn(content, TemplateKind.STANDARD, " "), "blank is shared");
        Assert.assertTrue(TemplateCommands.mayAuthorIn(content, TemplateKind.STANDARD, beta));

        // Email templates: the org's emailAdmin in its org; a SHARED one is a site admin's alone.
        Assert.assertTrue(TemplateCommands.mayAuthorIn(mailer, TemplateKind.MAIL, acme));
        Assert.assertFalse(TemplateCommands.mayAuthorIn(mailer, TemplateKind.MAIL, beta));
        Assert.assertFalse(TemplateCommands.mayAuthorIn(mailer, TemplateKind.MAIL, null), "never a shared email");
        Assert.assertFalse(TemplateCommands.mayAuthorIn(mailer, TemplateKind.STANDARD, acme));
        Assert.assertFalse(TemplateCommands.mayAuthorIn(content, TemplateKind.MAIL, null),
                "the global contentAdmin authors no email template");
        Assert.assertFalse(TemplateCommands.mayAuthorIn(content, TemplateKind.MAIL, acme));
        Assert.assertTrue(TemplateCommands.mayAuthorIn(siteAdmin, TemplateKind.MAIL, null));
        Assert.assertTrue(TemplateCommands.mayAuthorIn(siteAdmin, TemplateKind.STANDARD, beta));
    }

    @Test
    public void mayAuthorFollowsTheStoredKindAndNeverReScopes() {
        final String acme = FakeData.ACME_ORG_ID;
        final Caller content = holding(PrivilegeCommands.CONTENT_ADMIN, null);
        final Caller webDev = holding(PrivilegeCommands.WEBDEV, acme);
        final ContentTemplate sharedMail = kindOf("tc-kind-mail", TemplateKind.MAIL, null, "<p>m</p>");
        final ContentTemplate sharedPage = kindOf("tc-kind-page", TemplateKind.STANDARD, null, "<p>p</p>");
        final ContentTemplate acmePage = kindOf("tc-kind-acme", TemplateKind.STANDARD, acme, "<p>a</p>");
        Assert.assertTrue(TemplateCommands.mayAuthor(content, sharedPage, null));
        Assert.assertTrue(TemplateCommands.mayAuthor(content, acmePage, sharedPage), "contentAdmin re-scopes");
        Assert.assertFalse(TemplateCommands.mayAuthor(content, sharedMail, null), "a shared email: site admins");
        Assert.assertFalse(TemplateCommands.mayAuthor(content, sharedPage, sharedMail),
                "the STORED kind decides: an email row is not re-kinded into reach");
        Assert.assertTrue(TemplateCommands.mayAuthor(webDev, acmePage, null));
        Assert.assertTrue(TemplateCommands.mayAuthor(webDev, acmePage, acmePage));
        Assert.assertFalse(TemplateCommands.mayAuthor(webDev, acmePage, sharedPage), "never seizes a shared row");
        Assert.assertFalse(TemplateCommands.mayAuthor(webDev, sharedPage, null));
        Assert.assertTrue(TemplateCommands.mayAuthor(TestCallers.siteAdminHoldingNothing(), sharedMail, null));
    }

    /**
     * Script in a body takes a JS Web Dev (2026-12-02). Anyone else's save of a body with script is refused until
     * they agree to lose exactly the listed constructs (the list's key), and is then saved without them.
     */
    @Test
    public void aWebDevSavesScriptOnlyStrippedAndOnlyOnceTheyAgreed() {
        final String acme = FakeData.ACME_ORG_ID;
        final String id = "tc-script-" + System.nanoTime();
        final String body = "<p>{{msg}}</p><script>steal()</script><a href=\"/x\" onclick=\"go()\">x</a>";
        final TemplateCommands webDev = as(holding(PrivilegeCommands.WEBDEV, acme));
        try {
            final ContentTemplate template = kindOf(id, TemplateKind.STANDARD, acme, body);
            Assert.assertEquals(webDev.scriptNotes(template).size(), 2, "the script block and the handler");
            final String key = webDev.scriptKey(template);
            Assert.assertFalse(key.isEmpty());
            Assert.assertFalse(webDev.saveTemplate(template), "no OK at all: refused with the list");
            Assert.assertFalse(webDev.saveTemplate(template, ""), "before the author was asked");
            Assert.assertFalse(webDev.saveTemplate(template, key + "0"), "an OK for some other list");
            Assert.assertEquals(template.getBody(), body, "a refusal leaves the body alone");
            Assert.assertTrue(DAO.getInstance().getTemplate(id, Cached.NO).isEmpty(), "and writes nothing");

            Assert.assertTrue(webDev.saveTemplate(template, key));
            final String stored = DAO.getInstance().getTemplate(id, Cached.NO).orElseThrow().getBody();
            Assert.assertEquals(stored, TemplateScript.strip(kindOf(id, TemplateKind.STANDARD, acme, body)),
                    "saved without the script");
            Assert.assertTrue(stored.contains("{{msg}}") && stored.contains("href=\"/x\""), stored);
            Assert.assertTrue(TemplateScript.find(webDev.getTemplate(id)).isEmpty());

            final ContentTemplate clean = webDev.getTemplate(id);
            Assert.assertEquals(webDev.scriptKey(clean), "", "a clean body needs no OK");
            Assert.assertTrue(webDev.scriptNotes(clean).isEmpty());
            Assert.assertTrue(webDev.saveTemplate(clean));
            Assert.assertTrue(webDev.scriptNotes(null).isEmpty());
        } finally {
            DAO.getInstance().deleteTemplate(id);
        }
    }

    /** The manager's row commands post a template id: another organization's template and history stay shut. */
    @Test
    public void aPostedIdOpensOnlyATemplateTheCallerMayAuthor() {
        final String ours = "tc-own-" + System.nanoTime();
        final String theirs = "tc-other-" + System.nanoTime();
        final TemplateCommands admin = as(TestCallers.siteAdminHoldingNothing());
        final TemplateCommands acmeDev = as(holding(PrivilegeCommands.WEBDEV, FakeData.ACME_ORG_ID));
        try {
            Assert.assertTrue(admin.saveTemplate(kindOf(ours, TemplateKind.STANDARD, FakeData.ACME_ORG_ID,
                    "<p>a</p>")));
            Assert.assertTrue(admin.saveTemplate(kindOf(theirs, TemplateKind.STANDARD, FakeData.CFPW_ORG_ID,
                    "<p>secret</p>")));
            Assert.assertEquals(acmeDev.editableTemplate(ours).getBody(), "<p>a</p>");
            Assert.assertEquals(acmeDev.editableHistory(ours).size(), 1);
            Assert.assertNull(acmeDev.editableTemplate(theirs), "another organization's body");
            Assert.assertTrue(acmeDev.editableHistory(theirs).isEmpty(), "and its versions");
            Assert.assertNull(acmeDev.editableTemplate("no-such-" + ours));
            Assert.assertNull(acmeDev.editableTemplate(" "));
            Assert.assertTrue(acmeDev.editableHistory(null).isEmpty());
        } finally {
            DAO.getInstance().deleteTemplate(ours);
            DAO.getInstance().deleteTemplate(theirs);
        }
    }

    /** A TEXT placeholder starting a link could be filled with script later: no cut removes it, so even an OK fails. */
    @Test
    public void whatNoCutRemovesIsRefusedEvenWithTheAuthorsOk() {
        final String acme = FakeData.ACME_ORG_ID;
        final String id = "tc-script-token-" + System.nanoTime();
        final TemplateCommands webDev = as(holding(PrivilegeCommands.WEBDEV, acme));
        try {
            final ContentTemplate template = kindOf(id, TemplateKind.STANDARD, acme, "<a href=\"{{u}}\">More</a>");
            template.setPlaceholders(List.of(new Placeholder("u", Placeholder.Type.TEXT, "U", null, false)));
            Assert.assertFalse(webDev.scriptNotes(template).isEmpty());
            Assert.assertFalse(webDev.saveTemplate(template, webDev.scriptKey(template)));
            Assert.assertTrue(DAO.getInstance().getTemplate(id, Cached.NO).isEmpty(), "nothing written");
            template.setPlaceholders(List.of(new Placeholder("u", Placeholder.Type.URL, "U", null, false)));
            Assert.assertTrue(webDev.scriptNotes(template).isEmpty(), "a link placeholder is screened");
        } finally {
            DAO.getInstance().deleteTemplate(id);
        }
    }

    /**
     * The script check trusts a prompt's name, type and format, and the save then changed them: a length check on
     * a menu was dropped after it had vouched for the menu's value, a padded name was trimmed after it had hidden a
     * rich text prompt, and two prompts of one name were judged by the link and filled from the text. The check is
     * given the prompts as they will be stored, and a name is used once (review of 40b99441, 2026-12-27).
     */
    @Test
    public void theScriptCheckJudgesThePromptsAsTheyWillBeStored() {
        final String acme = FakeData.ACME_ORG_ID;
        final String id = "tc-script-prompts-" + System.nanoTime();
        final TemplateCommands webDev = as(holding(PrivilegeCommands.WEBDEV, acme));
        try {
            final ContentTemplate template = kindOf(id, TemplateKind.STANDARD, acme, "<a href=\"{{x}}\">C</a>");
            template.setPlaceholders(List.of(new Placeholder("x", Placeholder.Type.CHOICE, "X", null, false, null,
                    List.of("javascript:alert(1)"), Placeholder.FORMAT_CSS_LENGTH)));
            Assert.assertFalse(webDev.scriptNotes(template).isEmpty(), "a menu keeps no length check");
            Assert.assertFalse(webDev.saveTemplate(template, webDev.scriptKey(template)));

            template.setPlaceholders(List.of(new Placeholder("x", Placeholder.Type.TEXT, "X", null, false),
                    new Placeholder("x", Placeholder.Type.URL, "X again", null, false)));
            Assert.assertFalse(webDev.saveTemplate(template, webDev.scriptKey(template)), "one name, two prompts");
            Assert.assertEquals(template.getPlaceholders().size(), 2, "a refused save changes no row");

            final Placeholder padded = new Placeholder("x", Placeholder.Type.RICH_TEXT, "X", null, false);
            padded.setName(" x");
            template.setBody("<div title=\"{{x}}\">C</div>");
            template.setPlaceholders(List.of(padded));
            Assert.assertFalse(webDev.scriptNotes(template).isEmpty(), "rich text under its stored name");
            Assert.assertFalse(webDev.saveTemplate(template, webDev.scriptKey(template)));
            Assert.assertEquals(template.getPlaceholders().get(0).getName(), " x", "a refused save changes no row");
            Assert.assertTrue(DAO.getInstance().getTemplate(id, Cached.NO).isEmpty(), "nothing written");

            template.setBody("<a href=\"{{x}}\" title=\"{{y}}\">C</a>");
            final Placeholder link = new Placeholder("x", Placeholder.Type.URL, "X", null, false);
            link.setName("x ");
            template.setPlaceholders(List.of(link, new Placeholder("y", Placeholder.Type.TEXT, "Y", null, false)));
            Assert.assertTrue(webDev.saveTemplate(template, webDev.scriptKey(template)), "a clean one still saves");
            Assert.assertEquals(DAO.getInstance().getTemplate(id, Cached.NO).orElseThrow().getPlaceholders().get(0)
                    .getName(), "x");
        } finally {
            DAO.getInstance().deleteTemplate(id);
        }
    }

    /**
     * A prompt's name is a placeholder's name or the save refuses it: one named like a built-in word fills nothing
     * and only misleads the check. A live section and an email are judged by the prompts THEY keep: the rows the
     * dialog still holds from before the Kind was switched are neither read nor stored for a live section, so they
     * vouch for nothing there, and two of them sharing a name stop no save.
     */
    @Test
    public void onlyThePromptsATemplateKeepsAreJudged() {
        final String acme = FakeData.ACME_ORG_ID;
        final String id = "tc-kept-prompts-" + System.nanoTime();
        final TemplateCommands webDev = as(holding(PrivilegeCommands.WEBDEV, acme));
        final TemplateCommands admin = as(true);
        final List<Placeholder> twice = List.of(new Placeholder("x", Placeholder.Type.TEXT, "X", null, false),
                new Placeholder("x", Placeholder.Type.URL, "X again", null, false));
        try {
            final ContentTemplate group = kindOf(id, TemplateKind.CONTAINER, acme,
                    "<a href=\"{{child:title}}\">C</a>{{child}}");
            group.setPlaceholders(List.of(new Placeholder("child:title", Placeholder.Type.URL, "T", null, false)));
            Assert.assertFalse(webDev.saveTemplate(group, webDev.scriptKey(group)), "no placeholder has that name");
            Assert.assertFalse(admin.saveTemplate(group), "for a site admin as well");
            Assert.assertTrue(DAO.getInstance().getTemplate(id, Cached.NO).isEmpty(), "nothing written");

            // A group whose row is not whole alone holds nothing a cut removes: "save without it" with the
            // list's own key must refuse, where it once stored the body unchanged (review of 1e121f85).
            final ContentTemplate rows = kindOf(id, TemplateKind.CONTAINER, acme,
                    "<ul>{{children:start}}<li>{{child}}{{children:end}}</li></ul>");
            Assert.assertFalse(webDev.scriptNotes(rows).isEmpty(), "the row is not whole alone");
            Assert.assertFalse(webDev.saveTemplate(rows, webDev.scriptKey(rows)), "nothing to remove, so no save");
            Assert.assertTrue(DAO.getInstance().getTemplate(id, Cached.NO).isEmpty(), "nothing written");

            final ContentTemplate facts = new ContentTemplate(id, 0, "Facts", null,
                    "<a href=\"{{trip:destination}}\">C</a>",
                    List.of(new Placeholder("trip:destination", Placeholder.Type.URL, "D", null, false)), null, null,
                    TemplateKind.PROGRAMMATIC, null, null, StarterTemplates.TRIP_DETAILS_ID);
            facts.setOrgId(acme);
            Assert.assertFalse(webDev.scriptNotes(facts).isEmpty(), "a leftover link prompt vouches for nothing");
            facts.setBody("<p>{{trip:destination}}</p>");
            facts.setPlaceholders(twice);
            Assert.assertTrue(admin.saveTemplate(facts), "leftover rows of one name stop no live section");
            Assert.assertTrue(admin.deleteTemplate(id));

            final ContentTemplate mail = new ContentTemplate(id, 0, "Mail", null, "<p>Dear {{firstName}},</p>", twice,
                    null, null, TemplateKind.MAIL, null, null, null);
            Assert.assertTrue(admin.saveTemplate(mail), "nor an email");
        } finally {
            DAO.getInstance().deleteTemplate(id);
        }
    }

    @Test
    public void aJsWebDevAndASiteAdminKeepTheirScript() {
        final String acme = FakeData.ACME_ORG_ID;
        final String body = "<p>{{msg}}</p><script>widget()</script><button onclick=\"go()\">b</button>";
        final TemplateCommands jsWebDev = as(holding(PrivilegeCommands.WEBDEV, acme, PrivilegeCommands.JS_WEB_DEV,
                null));
        final String byJs = "tc-js-" + System.nanoTime();
        final String byAdmin = "tc-js-admin-" + System.nanoTime();
        try {
            final ContentTemplate theirs = kindOf(byJs, TemplateKind.STANDARD, acme, body);
            Assert.assertTrue(jsWebDev.scriptNotes(theirs).isEmpty(), "nothing would be removed");
            Assert.assertEquals(jsWebDev.scriptKey(theirs), "");
            Assert.assertTrue(jsWebDev.saveTemplate(theirs));
            Assert.assertEquals(DAO.getInstance().getTemplate(byJs, Cached.NO).orElseThrow().getBody(), body);

            Assert.assertFalse(as(holding(PrivilegeCommands.JS_WEB_DEV, null)).saveTemplate(
                    kindOf("tc-js-alone-" + System.nanoTime(), TemplateKind.STANDARD, acme, body)),
                    "jsWebDev alone authors nothing: it is script on top of a template the caller may author");

            final TemplateCommands admin = as(true);
            Assert.assertTrue(admin.saveTemplate(kindOf(byAdmin, TemplateKind.STANDARD, null, body)));
            Assert.assertEquals(DAO.getInstance().getTemplate(byAdmin, Cached.NO).orElseThrow().getBody(), body);
        } finally {
            DAO.getInstance().deleteTemplate(byJs);
            DAO.getInstance().deleteTemplate(byAdmin);
        }
    }

    @Test
    public void aPlaceholderRowCommandActsOnlyOnTheRowItWasRenderedFor() {
        // The dialog's Remove carries "index:draw" from its render; a double click posts it twice, the second time
        // beside the draw number the first one's redraw advanced to.
        final TemplateCommands bean = new TemplateCommands();
        final ContentTemplate template = new ContentTemplate("tc-rows", 0, "Rows", null, "<p>{{a}}{{b}}{{c}}</p>",
                new ArrayList<>(List.of(new Placeholder("a", Placeholder.Type.TEXT, "A", null, false),
                        new Placeholder("b", Placeholder.Type.TEXT, "B", null, false),
                        new Placeholder("c", Placeholder.Type.TEXT, "C", null, false))), null, null);
        Assert.assertTrue(bean.isPlaceholderRow(template, "1:2", "2"));
        Assert.assertNotNull(bean.removePlaceholder(template, "1:2", "2"));
        final int redrawn = bean.nextPlaceholderDraw("2");
        Assert.assertFalse(bean.isPlaceholderRow(template, "1:2", redrawn), "the page guards its script with this");
        Assert.assertNull(bean.removePlaceholder(template, "1:2", redrawn), "c slid into b's place and is not removed");
        Assert.assertEquals(bean.movePlaceholder(template, "0:2", redrawn, 1, 0), 0, "stale move: nothing moves");
        Assert.assertEquals(template.getPlaceholders().stream().map(Placeholder::getName).toList(), List.of("a", "c"));
    }
}
