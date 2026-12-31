package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.ProgrammaticTypes;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentRecord;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Placeholder;
import org.paulsens.trip.model.TemplateKind;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.siteOf;

/**
 * The content bean's contracts: visibility filtering, version pinning, the undo path, and -- the part a page
 * gate cannot provide -- the server-side privilege re-check on every mutating call.
 */
public class ContentCommandsTest {

    private static final Person.Id ADMIN = Person.Id.from("content-admin-person");
    private static final Person.Id EVENTS_ONLY = Person.Id.from("event-admin-person");
    /** The site-wide privilege this class names as the Events container's Editors: any known one would do. */
    static final String EVENTS_EDITORS = PrivilegeCommands.CONFIG_ADMIN;
    private static final Person.Id NOBODY = Person.Id.from("no-priv-person");

    private final PrivilegeCommands priv = new PrivilegeCommands();

    @BeforeClass
    public void seedPrivileges() {
        DAO.getInstance();
        // Other suite tests clear caches, and locally a cleared partition never rebuilds -- while the fake
        // ROWS survive in the store, so re-running addFakeData skips them and the cache stays empty. The
        // documented remedy (see TemplateCommandsTest.warmUp): re-save every stored current, a
        // version-matching save that puts each row back into its partition.
        FakeData.addFakeData();
        DAO.getInstance().getAllContentRecords(Cached.NO).stream()
                .map(ContentRecord::getCurrent)
                .filter(current -> current != null)
                .forEach(current -> DAO.getInstance().saveContent(current, 5));
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.CONTENT_ADMIN, "content admins", null,
                List.of(ADMIN)));
        nameEventsEditor(EVENTS_ONLY);
        // A template to author against.
        final ContentTemplate tpl = new ContentTemplate("cc-test-tpl", 0, "CC Test", null, "<p>{{msg}}</p>",
                List.of(new Placeholder("msg", Placeholder.Type.TEXT, "Msg", null, true)), null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(tpl, 5));
    }

    /**
     * Makes {@code who} an editor of the seeded Events container: the container names {@link #EVENTS_EDITORS}
     * as its Editors (the seed names none) and {@code who} joins that privilege's row. Added to the row, never
     * replacing it, so the classes that call this do not undo each other.
     */
    static void nameEventsEditor(final Person.Id who) {
        final PrivilegeCommands rows = new PrivilegeCommands();
        Assert.assertTrue(rows.savePrivilege(rows.getOrCreate(EVENTS_EDITORS, null, "events editors")
                .withNewPerson(who)));
        final ContentInstance events = DAO.getInstance().getContent("events", Cached.NO).orElseThrow();
        events.setEditorPrivileges(List.of(EVENTS_EDITORS));
        Assert.assertTrue(DAO.getInstance().saveContent(events, 5));
    }

    private static ContentCommands as(final Person.Id who, final boolean siteAdmin) {
        return acting(new ContentCommands(), who, siteAdmin);
    }

    private static ContentCommands acting(final ContentCommands content, final Person.Id who,
            final boolean siteAdmin) {
        content.setCallerSource(() -> new Caller(who, siteAdmin,
                new AuditActor(who == null ? null : who.getValue() + "@example.com",
                        who == null ? null : who.getValue()),
                new PrivilegeCommands()));
        return content;
    }

    private static final String DIRTY = "<p class=\"k\">kept</p><script>x()</script><p onclick=\"y()\">also</p>";

    private static ContentInstance richItem(final ContentCommands content, final String section) {
        final ContentTemplate tpl = new ContentTemplate("cc-clean-tpl", 0, "CC Rich", null,
                "<div>{{body}}</div>",
                List.of(new Placeholder("body", Placeholder.Type.RICH_TEXT, "Body", null, false)), null, null);
        DAO.getInstance().saveTemplate(tpl, 5);
        final ContentInstance item = content.createContent(section, "cc-clean-tpl");
        item.setTitle("<b onmouseover=\"z()\">Rich</b>");
        item.getValues().put("body", DIRTY);
        return item;
    }

    /** medjugorje#158: what is typed goes through the allowlist on its way to storage, title and values alike. */
    @Test
    public void aSaveStoresWhatIsTypedCleaned() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance item = richItem(content, "cc.section-clean");
        Assert.assertEquals(content.wouldRemove(item), List.of(
                "Title: the onmouseover attribute on <b>: an event handler runs script, which cannot be saved here.",
                "Body: the <script> tag and everything inside it: script cannot be saved here.",
                "Body: the onclick attribute on <p>: an event handler runs script, which cannot be saved here."));
        Assert.assertEquals(item.getValues().get("body"), DIRTY, "asking what would go changes nothing typed");
        Assert.assertTrue(content.saveContent(item));
        final ContentInstance stored = DAO.getInstance().getContentRecord(item.getId(), Cached.NO).orElseThrow()
                .getCurrent();
        Assert.assertEquals(stored.getValues().get("body"), "<p class=\"k\">kept</p><p>also</p>");
        Assert.assertEquals(stored.getTitle(), "<b>Rich</b>");
        Assert.assertEquals(content.wouldRemove(stored), List.of(), "a stored row has nothing left to remove");
        Assert.assertEquals(content.wouldRemove(null), List.of());
    }

    /** An email body's tokens are screened for mail, not for a page: no page content is made from one. */
    @Test
    public void noPageContentIsMadeFromAnEmailTemplate() {
        final ContentTemplate mail = new ContentTemplate("cc-mail-tpl", 0, "CC Mail", null,
                "<a href=\"{{u}}\">More</a>", List.of(new Placeholder("u", Placeholder.Type.TEXT, "U", null, false)),
                null, null);
        mail.setKind(TemplateKind.MAIL);
        Assert.assertTrue(DAO.getInstance().saveTemplate(mail, 5));
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance item = content.createContent("cc.section-mail", "cc-mail-tpl");
        Assert.assertTrue(item.getValues().isEmpty(), "the email's prompts are not offered");
        item.setTemplateId("cc-mail-tpl");
        item.getValues().put("u", "javascript:alert(1)");
        Assert.assertFalse(content.saveContent(item));
        Assert.assertTrue(DAO.getInstance().getContentRecord(item.getId(), Cached.NO).isEmpty(), "nothing saved");
    }

    /** The drawer's Apply never removes anything without the author's OK to that exact list. */
    @Test
    public void theDrawersApplyAsksBeforeItRemovesAnything() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance item = richItem(content, "cc.section-ask");
        Assert.assertFalse(content.applyFromDrawer(item, null, null), "the first Apply only asks");
        Assert.assertFalse(content.applyFromDrawer(item, null, "not-the-key"), "an OK to another list is no OK");
        Assert.assertTrue(DAO.getInstance().getContentRecord(item.getId(), Cached.NO).isEmpty(), "nothing saved");
        final String key = content.removalsKey(item);
        item.getValues().put("body", DIRTY + "<form>more</form>");
        Assert.assertFalse(content.applyFromDrawer(item, null, key), "typing more that would go is asked again");
        Assert.assertTrue(content.applyFromDrawer(item, null, content.removalsKey(item)));
        Assert.assertEquals(DAO.getInstance().getContentRecord(item.getId(), Cached.NO).orElseThrow().getCurrent()
                .getValues().get("body"), "<p class=\"k\">kept</p><p>also</p>more");

        final ContentInstance clean = richItem(content, "cc.section-ask");
        clean.setTitle("Plain");
        clean.getValues().put("body", "<p>fine</p>");
        Assert.assertEquals(content.removalsKey(clean), "");
        Assert.assertTrue(content.applyFromDrawer(clean, null, null), "nothing to remove, nothing to ask");
    }

    /**
     * A value too large to compare within what one request may spend (here words inside twenty wrappers, each of
     * which an edit touches) is not checked for lost formatting; the drawer says so, and Apply asks before saving.
     */
    @Test
    public void aValueTooLargeToCheckForLostFormattingSaysSoAndApplyAsks() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance item = richItem(content, "cc.section-too-large");
        item.setTitle("Plain");
        final StringBuilder words = new StringBuilder();
        for (int i = 0; i < 12_000; i++) {
            words.append("word").append(i).append(' ');
        }
        final String body = "<div class=\"w\">".repeat(20) + words + "</div>".repeat(20);
        item.getValues().put("body", body);
        Assert.assertTrue(content.saveContent(item));
        final ContentInstance working = content.getContent(item.getId());
        Assert.assertEquals(content.wouldRemove(working), List.of(), "untouched: nothing to check");
        working.getValues().put("body", working.getValues().get("body").replace("word77 ", "word77 here "));
        Assert.assertEquals(content.wouldRemove(working), List.of("Body: this text is too large to check for"
                + " formatting that went missing while it was edited. Look it over before you save."));
        Assert.assertFalse(content.applyFromDrawer(working, null, null), "the first Apply only asks");
        Assert.assertTrue(content.applyFromDrawer(working, null, content.removalsKey(working)));
        Assert.assertTrue(content.getContent(item.getId()).getValues().get("body").contains("word77 here"));
    }

    /**
     * A row stored before saves were tidied may still hold Quill's alignment class; the typed side's tidy turns it
     * into the inline style. Both sides are tidied alike before the loss check, so opening such a row and changing
     * nothing asks nothing.
     */
    @Test
    public void aStoredQuillAlignmentClassIsNotReadAsLost() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance item = richItem(content, "cc.section-ql-align");
        item.setTitle("Plain");
        item.getValues().put("body", "<p class=\"ql-align-center\">Welcome to our parish</p><p>More text here</p>");
        Assert.assertTrue(DAO.getInstance().saveContent(item, 5), "stored as an old row was, untidied");
        Assert.assertEquals(content.wouldRemove(content.getContent(item.getId())), List.of());
    }

    /**
     * One redraw asks several times what a save would remove, and each answer reads the stored row and every
     * rich-text value: within a request the answer is worked out once per working copy, again when the copy changes,
     * and again after a save (which changes what the copy is compared with).
     */
    @Test
    public void whatASaveWouldRemoveIsWorkedOutOncePerRequestAndWorkingCopy() {
        final Map<String, Object> request = new HashMap<>();
        final ContentCommands content = acting(new ContentCommands() {
            @Override
            protected Map<String, Object> requestMemo() {
                return request;
            }
        }, ADMIN, false);
        final ContentInstance item = richItem(content, "cc.section-memo");
        item.setTitle("Plain");
        item.getValues().put("body", "<p><span style=\"color:red\">Pay by Friday please</span></p>");
        Assert.assertTrue(content.saveContent(item));
        final ContentInstance working = content.getContent(item.getId());
        working.getValues().put("body", "<p>Pay by Friday please</p>");
        final List<String> asked = content.wouldRemove(working);
        Assert.assertEquals(asked.size(), 1, "the color went: " + asked);
        Assert.assertSame(content.wouldRemove(working), asked, "the same copy, the same request: not worked out again");
        Assert.assertEquals(content.removalsKey(working), content.removalsKey(working));

        working.getValues().put("body", "<p>Pay by Friday please</p><script>x()</script>");
        Assert.assertEquals(content.wouldRemove(working).size(), 2, "what was typed since is seen");

        working.getValues().put("body", "<p>Pay by Friday please</p>");
        Assert.assertEquals(content.wouldRemove(working).size(), 1);
        Assert.assertTrue(content.applyFromDrawer(working, null, content.removalsKey(working)));
        Assert.assertEquals(content.wouldRemove(content.getContent(item.getId())), List.of(),
                "after the save, in the same request, the stored row is the new one");
        final ContentInstance again = content.getContent(item.getId());
        again.setTitle("Plain");
        Assert.assertEquals(content.wouldRemove(again), List.of());
    }

    /**
     * 2026-11-23: a stored image's float went while the author typed (Quill dropped it; "Clear formatting" does the
     * same). Apply names it and asks, exactly like a removal by the allowlist, and saves only on the author's OK.
     */
    @Test
    public void theDrawersApplyAsksBeforeSavingLostFormatting() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance item = richItem(content, "cc.section-editor-loss");
        item.setTitle("Plain");
        final String img = "https://media.example.com/a.jpg";
        item.getValues().put("body", "<p><img style=\"float:left\" src=\"" + img + "\" />Hello</p>");
        Assert.assertTrue(content.saveContent(item));
        final ContentInstance working = content.getContent(item.getId());
        working.getValues().put("body", "<p><img src=\"" + img + "\" />Hello there</p>");
        Assert.assertEquals(content.wouldRemove(working), List.of("Body: <img style=\"float:left\">: this formatting"
                + " is gone while its text stayed. Use Undo, or add it again in the HTML view."));
        Assert.assertFalse(content.applyFromDrawer(working, null, null), "the first Apply only asks");
        Assert.assertTrue(content.applyFromDrawer(working, null, content.removalsKey(working)));
        // RichTextRules unwraps the single attribute-free paragraph on save.
        Assert.assertEquals(content.getContent(item.getId()).getValues().get("body"),
                "<img src=\"" + img + "\" />Hello there");
    }

    /** A language version starts as a deep copy: new rows, new ids, children under the NEW container. */
    @Test
    public void aPageCopiesIntoAnEmptyVersionOfItselfAndNowhereElse() {
        final ContentCommands content = as(ADMIN, false);
        final String page = "page:shared:cc-copy";
        final String spanish = page + "@es";
        final ContentInstance top = content.createContent(page, "cc-test-tpl");
        top.setTitle("Welcome");
        top.getValues().put("msg", "hello");
        Assert.assertTrue(content.saveContent(top));
        final ContentInstance child = content.createContent(top.getId(), "cc-test-tpl");
        child.setTitle("Inside");
        child.getValues().put("msg", "nested");
        Assert.assertTrue(DAO.getInstance().saveContent(child, 5));

        Assert.assertFalse(as(NOBODY, false).copyPage(page, spanish), "no edit rights on the target");
        Assert.assertFalse(content.copyPage(page, page), "onto itself");
        Assert.assertFalse(content.copyPage(page, "page:shared:cc-other@es"), "another page's version");
        Assert.assertFalse(content.copyPage(null, spanish));
        Assert.assertTrue(content.getAllForSection(spanish).isEmpty(), "every refusal copied nothing");

        Assert.assertTrue(content.copyPage(page, spanish));
        final List<ContentInstance> copied = content.getAllForSection(spanish);
        Assert.assertEquals(copied.size(), 1);
        final ContentInstance copy = copied.get(0);
        Assert.assertNotEquals(copy.getId(), top.getId(), "a new row, not a second reference to the old one");
        Assert.assertEquals(copy.getTitle(), "Welcome");
        Assert.assertEquals(copy.getValues().get("msg"), "hello");
        Assert.assertEquals(copy.getVersion(), 1, "its own history, from the start");
        final List<ContentInstance> copiedChildren = content.getAllForSection(copy.getId());
        Assert.assertEquals(copiedChildren.size(), 1, "the container's child came along, under the new container");
        Assert.assertEquals(copiedChildren.get(0).getValues().get("msg"), "nested");
        Assert.assertEquals(content.getAllForSection(top.getId()).size(), 1, "the original keeps its own child");

        Assert.assertFalse(content.copyPage(page, spanish), "a version that has content is never copied over");
        Assert.assertEquals(content.getAllForSection(spanish).size(), 1);

        Assert.assertFalse(content.deleteVersion(page), "a page's own key is not a version");
        Assert.assertFalse(as(NOBODY, false).deleteVersion(spanish));
        Assert.assertEquals(content.getAllForSection(spanish).size(), 1);
        Assert.assertTrue(content.deleteVersion(spanish));
        Assert.assertTrue(content.getAllForSection(spanish).isEmpty());
        Assert.assertTrue(content.getAllForSection(copy.getId()).isEmpty(), "its children went with it");
        Assert.assertEquals(content.getAllForSection(page).size(), 1, "the page itself is untouched");
    }

    @Test
    public void createSeedsValuesAndPinsTheTemplateVersion() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance created = content.createContent("cc.section-create", "cc-test-tpl");
        Assert.assertEquals(created.getTemplateId(), "cc-test-tpl");
        Assert.assertEquals(created.getTemplateVersion(), 1, "pinned to the template's current version");
        Assert.assertTrue(created.getValues().containsKey("msg"), "one empty value per placeholder");
        Assert.assertNotNull(created.getId());

        final ContentInstance unknownTpl = content.createContent("cc.section-create", "no-such-template");
        Assert.assertEquals(unknownTpl.getTemplateId(), "no-such-template");
        Assert.assertEquals(unknownTpl.getTemplateVersion(), 0);
    }

    /**
     * Production's pilgrimage and photo-album starters were installed before their types declared
     * {@code includeOrgs}, and the content dialog iterated the STORED row's placeholders, so the
     * "Organizations shown" menu never appeared on visitqueenofpeace.com (2026-09-01). Whatever a
     * programmatic row carries, the prompts the dialog reads -- and the values a new instance seeds --
     * come from the registry.
     */
    @Test
    public void programmaticPromptsComeFromTheRegistryNotTheStoredRow() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentTemplate stale = new ContentTemplate("cc-stale-pilgrimages", 0, "Stale Pilgrimages",
                null, "", List.of(new Placeholder("language", Placeholder.Type.CHOICE, "Language", null, true)),
                null, null, TemplateKind.PROGRAMMATIC, null, null, "pilgrimages");
        Assert.assertTrue(DAO.getInstance().saveTemplate(stale, 5), "the DAO stores the row as given");

        final ContentInstance section = admin.createContent("cc.section-stale", "cc-stale-pilgrimages");
        Assert.assertTrue(section.getValues().containsKey("includeOrgs"),
                "a new instance seeds a value for the live property");
        final List<String> names = admin.placeholdersOf(section).stream().map(Placeholder::getName).toList();
        Assert.assertEquals(names, ProgrammaticTypes.byId("pilgrimages").orElseThrow().getProperties().stream()
                .map(Placeholder::getName).toList(), "the dialog's prompts are the type's live list");
        Assert.assertTrue(names.contains("includeOrgs") && names.contains("cfpwOnly"),
                "the org curation list AND the CFPW-only provider menu are both offered: " + names);
        Assert.assertTrue(admin.placeholdersOf(admin.getContent("fake-albums")).stream()
                        .anyMatch(ph -> ph.getName().equals("includeOrgs")
                                && ph.getType() == Placeholder.Type.MULTI_CHOICE),
                "the photo-albums section offers the same checkbox menu");

        // Everything else is unchanged: STANDARD prompts are the stored list; nothing resolves to nothing.
        Assert.assertEquals(admin.placeholdersOf(admin.createContent("cc.section-stale", "cc-test-tpl"))
                .stream().map(Placeholder::getName).toList(), List.of("msg"));
        Assert.assertTrue(admin.placeholdersOf(null).isEmpty());
        Assert.assertTrue(admin.placeholdersOf(admin.createContent("cc.section-stale", "no-such-template"))
                .isEmpty());
        Assert.assertTrue(DAO.getInstance().deleteTemplate("cc-stale-pilgrimages"));
    }

    @Test
    public void aNewContainerStartsWithItsTemplatesAllowList() {
        final ContentCommands content = as(ADMIN, false);
        final ContentTemplate restricted = new ContentTemplate("cc-restricted-holder", 0, "Holder", null, "",
                List.of(), null, null, TemplateKind.CONTAINER, List.of("text-only", "image"), null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(restricted, 5));
        final ContentInstance created = content.createContent("cc.section-holder", "cc-restricted-holder");
        Assert.assertEquals(created.getAllowedChildTemplateIds(), List.of("text-only", "image"),
                "the dialog shows what the template decided, ready to override");
        Assert.assertEquals(content.createContent("cc.section-holder", StarterTemplates.CONTAINER_ID)
                .getAllowedChildTemplateIds(), null, "an unrestricted container template starts empty");
        Assert.assertNull(content.createContent("cc.section-holder", "cc-test-tpl").getAllowedChildTemplateIds(),
                "not a container: nothing to inherit");
    }

    @Test
    public void expiredEventsDropFromThePublicViewOnly() {
        final ContentCommands content = as(ADMIN, false);
        final String section = "cc.section-expiry";
        final ContentInstance past = content.createContent(section, "cc-test-tpl");
        past.setTitle("past");
        past.getValues().put("msg", "past");
        past.setEventDate(LocalDateTime.now().minusMinutes(1));
        final ContentInstance future = content.createContent(section, "cc-test-tpl");
        future.setTitle("future");
        future.getValues().put("msg", "future");
        future.setEventDate(LocalDateTime.now().plusDays(1));
        final ContentInstance undated = content.createContent(section, "cc-test-tpl");
        undated.setTitle("undated");
        undated.getValues().put("msg", "undated");
        Assert.assertTrue(content.saveContent(past));
        Assert.assertTrue(content.saveContent(future));
        Assert.assertTrue(content.saveContent(undated));

        final List<String> visible = content.getForSection(section).stream()
                .map(ContentInstance::getTitle).toList();
        Assert.assertEqualsNoOrder(visible.toArray(), new String[] {"future", "undated"});
        Assert.assertEquals(content.getAllForSection(section).size(), 3, "editors still see expired rows");
    }

    @Test
    public void privilegeChecksGateEveryMutation() {
        // 'events' is the seeded CONTAINER instance this class named an Editors privilege on: its id is the
        // section key of its children, and holding the privilege grants exactly that scope.
        final ContentCommands nobody = as(NOBODY, false);
        final ContentInstance denied = nobody.createContent("events", "cc-test-tpl");
        denied.setTitle("denied");
        Assert.assertFalse(nobody.saveContent(denied), "no privilege, no save");

        final ContentCommands eventsOnly = as(EVENTS_ONLY, false);
        final ContentInstance event = eventsOnly.createContent("events", "cc-test-tpl");
        event.setTitle("cc-event-admin-save");
        event.getValues().put("msg", "an event");
        Assert.assertTrue(eventsOnly.saveContent(event), "its Editors may edit the events container");
        final ContentInstance pageRow = eventsOnly.createContent(FakeData.PAGE_KEY, "cc-test-tpl");
        Assert.assertFalse(eventsOnly.saveContent(pageRow), "but NOT page-level sections");
        Assert.assertFalse(eventsOnly.deleteContent("fake-intro"), "nor delete them");

        final ContentCommands admin = as(ADMIN, false);
        Assert.assertTrue(admin.deleteContent(event.getId()), "contentAdmin edits everything");
        Assert.assertFalse(admin.saveContent(null));
        final ContentInstance sectionless = admin.createContent(" ", "cc-test-tpl");
        Assert.assertFalse(admin.saveContent(sectionless));
        Assert.assertFalse(admin.deleteContent("no-such-content"));
    }

    @Test
    public void canEditAnswersThePageGate() {
        final ContentCommands content = as(ADMIN, false);
        Assert.assertTrue(content.canEdit("events", ADMIN));
        Assert.assertTrue(content.canEdit(FakeData.PAGE_KEY, ADMIN));
        Assert.assertTrue(content.canEdit("events", EVENTS_ONLY), "container editorPrivilege grants edit");
        Assert.assertFalse(content.canEdit(FakeData.PAGE_KEY, EVENTS_ONLY));
        Assert.assertFalse(content.canEdit("docs", EVENTS_ONLY), "another container's privilege differs");
        Assert.assertFalse(content.canEdit("events", NOBODY));
        Assert.assertFalse(content.canEdit(null, ADMIN));
        Assert.assertFalse(content.canEdit("events", null));
        // A site administrator passes without any privilege row, matching the save path's short-circuit.
        Assert.assertTrue(as(NOBODY, true).canEdit(FakeData.PAGE_KEY, NOBODY));
    }

    @Test
    public void editModeNeedsBothTheRequestAndTheRightToEditThePage() {
        final ContentCommands content = as(ADMIN, false);
        // Asked for by someone who may edit the page (an admin, a container's editor): edit mode.
        Assert.assertTrue(content.editModeFor("true", FakeData.PAGE_KEY, ADMIN, false));
        Assert.assertTrue(content.editModeFor("true", FakeData.PAGE_KEY, EVENTS_ONLY, false));
        // Asked for by anyone else: NOT edit mode, so the page lists only what is visible now. This used to be
        // the bare request parameter, and ?edit=true showed any signed-in visitor the hidden sections.
        Assert.assertFalse(content.editModeFor("true", FakeData.PAGE_KEY, NOBODY, false));
        Assert.assertFalse(content.editModeFor("true", FakeData.PAGE_KEY, null, true), "never for a visitor");
        Assert.assertTrue(content.editModeFor("true", FakeData.PAGE_KEY, NOBODY, true),
                "the host's own extra admission (showAll, the landing page's media admin)");
        // Not asked for: never, whoever it is.
        for (final String requested : new String[] {null, "", "false", "TRUE", "1"}) {
            Assert.assertFalse(content.editModeFor(requested, FakeData.PAGE_KEY, ADMIN, true), "'" + requested + "'");
        }
    }

    @Test
    public void canEditPageIncludesContainerEditors() {
        final ContentCommands content = as(ADMIN, false);
        Assert.assertTrue(content.canEditPage(FakeData.PAGE_KEY, ADMIN));
        Assert.assertTrue(content.canEditPage(FakeData.PAGE_KEY, EVENTS_ONLY),
                "a container editor gets the Edit-page button even without contentAdmin");
        Assert.assertFalse(content.canEditPage(FakeData.PAGE_KEY, NOBODY));
        Assert.assertFalse(content.canEditPage(FakeData.PAGE_KEY, null));
        Assert.assertFalse(content.canEditPage(null, EVENTS_ONLY));
    }

    /**
     * A container's Editors chips are a SITE admin's (owner, 2026-12-02), and its Allowed items a site admin's or
     * the section's org's Org Editor's: neither an event admin nor even the global contentAdmin may set them on
     * the shared page, and what they post keeps the stored value.
     */
    @Test
    public void containerConfigFieldsAreSiteAdminOnlyOnTheSharedPage() {
        final ContentCommands eventsOnly = as(EVENTS_ONLY, false);
        final ContentInstance sneak = eventsOnly.createContent("events", "cc-test-tpl");
        sneak.setTitle("sneaky");
        sneak.getValues().put("msg", "x");
        sneak.setEditorPrivileges(List.of(EVENTS_EDITORS));   // an editor may not mint privileges
        sneak.setAllowedChildTemplateIds(List.of("cc-test-tpl"));
        Assert.assertTrue(eventsOnly.saveContent(sneak));
        final ContentInstance stored = as(ADMIN, false).getContent(sneak.getId());
        Assert.assertNull(stored.getEditorPrivileges(),
                "an event admin's save must not establish editor privileges");
        Assert.assertNull(stored.getAllowedChildTemplateIds(),
                "nor a child allow-list");

        final ContentCommands contentAdmin = as(ADMIN, false);
        stored.setEditorPrivileges(List.of(EVENTS_EDITORS));
        stored.setAllowedChildTemplateIds(List.of("cc-test-tpl"));
        Assert.assertTrue(contentAdmin.saveContent(stored), "a contentAdmin edits the section itself");
        final ContentInstance afterContentAdmin = contentAdmin.getContent(sneak.getId());
        Assert.assertNull(afterContentAdmin.getEditorPrivileges(), "the Editors chips are a site admin's alone");
        Assert.assertNull(afterContentAdmin.getAllowedChildTemplateIds(), "and so are a shared page's Allowed items");
        Assert.assertFalse(contentAdmin.canSetAllowedItems("events"));
        Assert.assertFalse(contentAdmin.canSetAllowedItems(FakeData.PAGE_KEY));

        final ContentCommands siteAdmin = as(ADMIN, true);
        Assert.assertTrue(siteAdmin.canSetAllowedItems("events"));
        final ContentInstance latest = siteAdmin.getContent(sneak.getId());
        latest.setEditorPrivileges(List.of(EVENTS_EDITORS));
        latest.setAllowedChildTemplateIds(List.of("cc-test-tpl"));
        Assert.assertTrue(siteAdmin.saveContent(latest));
        final ContentInstance afterSiteAdmin = siteAdmin.getContent(sneak.getId());
        Assert.assertEquals(afterSiteAdmin.getEditorPrivileges(), List.of(EVENTS_EDITORS));
        Assert.assertEquals(afterSiteAdmin.getAllowedChildTemplateIds(), List.of("cc-test-tpl"));
        Assert.assertTrue(as(ADMIN, false).deleteContent(sneak.getId()));
    }

    /** On an organization's page its Org Editor sets a container's Allowed items, but never its Editors chips. */
    @Test
    public void anOrgEditorSetsAllowedItemsOnTheirOrgsPageButNoEditors() {
        final String acmePage = OrgPageBootstrap.pageKey(Organization.Id.from(FakeData.ACME_ORG_ID));
        final Person.Id orgEditor = TestCallers.grant(PrivilegeCommands.EDITOR, FakeData.ACME_ORG_ID);
        final ContentCommands editor = as(orgEditor, false);
        Assert.assertTrue(editor.canSetAllowedItems(acmePage));
        Assert.assertFalse(editor.canSetAllowedItems(FakeData.PAGE_KEY), "the shared page is not their org's");
        Assert.assertFalse(editor.canSetAllowedItems(" "));
        final ContentInstance holder = editor.createContent(acmePage, StarterTemplates.CONTAINER_ID);
        holder.setTitle("Org holder");
        holder.setEditorPrivileges(List.of(EVENTS_EDITORS));
        holder.setAllowedChildTemplateIds(List.of(StarterTemplates.TEXT_ONLY_ID));
        Assert.assertTrue(editor.saveContent(holder));
        final ContentInstance stored = editor.getContent(holder.getId());
        Assert.assertEquals(stored.getAllowedChildTemplateIds(), List.of(StarterTemplates.TEXT_ONLY_ID));
        Assert.assertNull(stored.getEditorPrivileges(), "the Editors chips are a site admin's");
        Assert.assertTrue(editor.canSetAllowedItems(holder.getId()), "inside the container too");
        Assert.assertTrue(editor.deleteContent(holder.getId()));
    }

    @Test
    public void invalidEditorPrivilegeChipsAreDroppedOnSave() {
        final ContentCommands admin = as(ADMIN, true);
        final ContentInstance holder = admin.createContent("cc.section-chips",
                StarterTemplates.CONTAINER_ID);
        holder.setTitle("Chips holder");
        // Chips are free-typed: names with no stored privilege row (and blanks/dupes) are IGNORED.
        holder.setEditorPrivileges(List.of(EVENTS_EDITORS, "noSuchPrivilege", " ", EVENTS_EDITORS));
        Assert.assertTrue(admin.saveContent(holder));
        Assert.assertEquals(admin.getContent(holder.getId()).getEditorPrivileges(),
                List.of(EVENTS_EDITORS), "unknown, blank, and duplicate names are dropped");

        final ContentInstance cleared = admin.getContent(holder.getId());
        cleared.setEditorPrivileges(List.of("noSuchPrivilege"));
        Assert.assertTrue(admin.saveContent(cleared));
        Assert.assertNull(admin.getContent(holder.getId()).getEditorPrivileges(),
                "only-invalid chips collapse to none, not to a junk list");
        Assert.assertTrue(admin.deleteContent(holder.getId()));
    }

    @Test
    public void instanceAllowListTightensTheContainer() {
        final ContentCommands admin = as(ADMIN, false);
        // The seeded docs container allows ONLY File children via its per-instance list, even though its
        // template (the generic container starter) declares no restriction.
        Assert.assertEquals(admin.getTemplateChoicesFor("docs").stream()
                        .map(ContentTemplate::getId).toList(),
                List.of(StarterTemplates.FILE_ID), "the instance allow-list filters the Add choices");
        final ContentInstance wrong = admin.createContent("docs", "cc-test-tpl");
        wrong.setTitle("not a file");
        wrong.getValues().put("msg", "x");
        Assert.assertFalse(admin.saveContent(wrong), "the instance allow-list gates the save path too");

        // Exactly one effective choice: the Add flow skips the picker and starts the instance directly.
        final ContentInstance started = admin.autoStartContent("docs");
        Assert.assertNotNull(started, "a single-choice section starts without the picker");
        Assert.assertEquals(started.getTemplateId(), StarterTemplates.FILE_ID);
        Assert.assertNull(admin.autoStartContent(FakeData.PAGE_KEY),
                "many choices keep the picker");
    }

    @Test
    public void editorChipHelpersAnswerPrivilegeNames() {
        final ContentCommands admin = as(ADMIN, false);
        Assert.assertTrue(admin.completeEditorPriv("config").contains(EVENTS_EDITORS));
        Assert.assertTrue(admin.completeEditorPriv("CONFIG").contains(EVENTS_EDITORS), "match ignores case");
        Assert.assertTrue(admin.completeEditorPriv(null).contains("contentAdmin"), "empty query lists all");
        Assert.assertTrue(admin.completeEditorPriv("zzz-no-such").isEmpty());
        final String json = admin.getEditorPrivNamesJson();
        Assert.assertTrue(json.startsWith("[") && json.endsWith("]"), json);
        Assert.assertTrue(json.contains("\"" + EVENTS_EDITORS + "\""), json);
    }

    /**
     * A name that is not a site-wide privilege names NOBODY, even while a row of that name still has holders: the
     * retired Events Editor's row stays in the store until it is cleaned up, and a container may still carry
     * its name. The section then answers only to those who may edit its page.
     */
    @Test
    public void aStoredEditorsNameThatIsNoPrivilegeNamesNobody() {
        final String retired = "eventAdmin";
        final Person.Id leftover = TestCallers.grant(retired, null);
        final Person.Id tripView = TestCallers.grant(PrivilegeCommands.TRIP_VIEW, null);
        final ContentCommands siteAdmin = as(ADMIN, true);
        final ContentInstance holder = siteAdmin.createContent(FakeData.PAGE_KEY, StarterTemplates.CONTAINER_ID);
        holder.setTitle("Retired editors");
        Assert.assertTrue(siteAdmin.saveContent(holder));
        final ContentInstance stored = DAO.getInstance().getContent(holder.getId(), Cached.NO).orElseThrow();
        // Written past the save path, as a row saved while the name was a privilege would be.
        stored.setEditorPrivileges(List.of(retired, PrivilegeCommands.TRIP_VIEW));
        Assert.assertTrue(DAO.getInstance().saveContent(stored, 5));

        for (final Person.Id who : List.of(leftover, tripView)) {
            final ContentCommands content = as(who, false);
            Assert.assertFalse(content.canEdit(holder.getId(), who), "the page gate");
            Assert.assertFalse(content.canEditPage(FakeData.PAGE_KEY, who), "no Edit-page button either");
            final ContentInstance child = content.createContent(holder.getId(), "cc-test-tpl");
            child.setTitle("refused");
            child.getValues().put("msg", "x");
            Assert.assertFalse(content.saveContent(child), "and the save re-checks");
        }
        Assert.assertTrue(siteAdmin.canEdit(holder.getId(), ADMIN), "whoever edits the page still edits it");
        Assert.assertTrue(as(ADMIN, false).canEdit(holder.getId(), ADMIN), "the global contentAdmin too");
        Assert.assertFalse(siteAdmin.completeEditorPriv(null).contains(retired), "never offered");
        Assert.assertFalse(siteAdmin.getEditorPrivNamesJson().contains(retired), "and flagged red if typed");
        Assert.assertFalse(siteAdmin.completeEditorPriv(null).contains(PrivilegeCommands.TRIP_VIEW));

        final ContentInstance resaved = siteAdmin.getContent(holder.getId());
        Assert.assertTrue(siteAdmin.saveContent(resaved));
        Assert.assertNull(siteAdmin.getContent(holder.getId()).getEditorPrivileges(),
                "a site admin's next save drops the names that name nobody");
        Assert.assertTrue(siteAdmin.deleteContent(holder.getId()));
    }

    @Test
    public void frameClassRotatesThePalette() {
        final ContentCommands content = as(ADMIN, false);
        Assert.assertEquals(content.frameClass(0), "tripEditFrame tripEditFrame0");
        Assert.assertEquals(content.frameClass(7), "tripEditFrame tripEditFrame2");
        Assert.assertEquals(content.frameClass(-1), "tripEditFrame tripEditFrame4",
                "defensive: never a negative suffix");
    }

    @Test
    public void containerRulesGateChildren() {
        final ContentCommands admin = as(ADMIN, false);
        // A dedicated restrictive container: only text-only children, at most one.
        final ContentTemplate strict = new ContentTemplate("cc-strict-container", 0, "Strict", null, "",
                List.of(), null, null, TemplateKind.CONTAINER,
                List.of(StarterTemplates.TEXT_ONLY_ID), 1, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(strict, 5));
        final ContentInstance holder = admin.createContent("cc.section-container", "cc-strict-container");
        holder.setTitle("Strict holder");
        Assert.assertTrue(admin.saveContent(holder));

        final ContentInstance wrongKind = admin.createContent(holder.getId(), "cc-test-tpl");
        wrongKind.setTitle("not allowed");
        wrongKind.getValues().put("msg", "x");
        Assert.assertFalse(admin.saveContent(wrongKind), "outside the allow-list");

        final ContentInstance first = admin.createContent(holder.getId(), StarterTemplates.TEXT_ONLY_ID);
        first.setTitle("first child");
        first.getValues().put("body", "<p>one</p>");
        Assert.assertTrue(admin.saveContent(first), "an allowed child under the limit saves");
        Assert.assertTrue(admin.saveContent(admin.getContent(first.getId())),
                "re-saving an existing child never counts against the limit");

        final ContentInstance second = admin.createContent(holder.getId(), StarterTemplates.TEXT_ONLY_ID);
        second.setTitle("second child");
        second.getValues().put("body", "<p>two</p>");
        Assert.assertFalse(admin.saveContent(second), "the container is full");

        final ContentInstance nested = admin.createContent(holder.getId(), StarterTemplates.CONTAINER_ID);
        nested.setTitle("nested container");
        Assert.assertFalse(admin.saveContent(nested), "containers cannot nest");

        final ContentInstance selfHosting = admin.getContent(holder.getId());
        selfHosting.setSection(holder.getId());
        Assert.assertFalse(admin.saveContent(selfHosting), "an item cannot live inside itself");

        Assert.assertTrue(admin.deleteContent(holder.getId()));
    }

    @Test
    public void deletingAContainerCascadesToItsChildren() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance holder = admin.createContent("cc.section-cascade",
                StarterTemplates.CONTAINER_ID);
        holder.setTitle("Doomed");
        Assert.assertTrue(admin.saveContent(holder));
        final ContentInstance child = admin.createContent(holder.getId(), StarterTemplates.TEXT_ONLY_ID);
        child.setTitle("child");
        child.getValues().put("body", "<p>going too</p>");
        Assert.assertTrue(admin.saveContent(child));

        Assert.assertTrue(admin.deleteContent(holder.getId()));
        Assert.assertNull(admin.getContent(child.getId()).getSection(),
                "the child row is gone (a blank answers unknown ids)");
        Assert.assertTrue(admin.getAllForSection(holder.getId()).isEmpty());
    }

    @Test
    public void applyOrderRewritesPositionsWithoutVersions() {
        final ContentCommands admin = as(ADMIN, false);
        final String section = "cc.section-order";
        final ContentInstance a = admin.createContent(section, "cc-test-tpl");
        a.setTitle("a");
        a.getValues().put("msg", "a");
        final ContentInstance b = admin.createContent(section, "cc-test-tpl");
        b.setTitle("b");
        b.getValues().put("msg", "b");
        Assert.assertTrue(admin.saveContent(a));
        Assert.assertTrue(admin.saveContent(b));

        Assert.assertTrue(admin.applyOrder(section, List.of(b.getId(), a.getId(), "no-such-id")));
        final List<String> ordered = admin.getAllForSection(section).stream()
                .map(ContentInstance::getTitle).toList();
        Assert.assertEquals(ordered, List.of("b", "a"));
        Assert.assertEquals(admin.getContent(a.getId()).getVersion(), 1,
                "reordering is version-silent: no history churn");
        Assert.assertTrue(admin.getHistory(a.getId()).size() <= 1, "no snapshot was pushed");

        Assert.assertFalse(as(NOBODY, false).applyOrder(section, List.of(a.getId())), "privilege-gated");
        Assert.assertFalse(admin.applyOrder(" ", List.of(a.getId())));
        Assert.assertFalse(admin.applyOrder(section, List.of()));
    }

    @Test
    public void brokenAuthoredHtmlIsRejected() {
        final ContentCommands admin = as(ADMIN, false);
        // cc-test-tpl's 'msg' is TEXT (escaped -- broken markup there is harmless and allowed); rich text
        // and markup titles are the injection points that must parse.
        final ContentTemplate richTpl = new ContentTemplate("cc-rich-tpl", 0, "Rich", null, "{{body}}",
                List.of(new Placeholder("body", Placeholder.Type.RICH_TEXT, "Body", null, true)),
                null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(richTpl, 5));

        final ContentInstance broken = admin.createContent("cc.section-html", "cc-rich-tpl");
        broken.setTitle("ok title");
        // A <span>, not a <p>: HTML lets a <p> close itself at its parent's end tag, as a browser does.
        broken.getValues().put("body", "<div><span>never closed</div>");
        Assert.assertFalse(admin.saveContent(broken), "misnested rich text must not reach the page");

        broken.getValues().put("body", "<div><p>fine</p></div>");
        Assert.assertTrue(admin.saveContent(broken), "well-formed rich text saves");

        final ContentInstance badTitle = admin.createContent("cc.section-html", "cc-rich-tpl");
        badTitle.setTitle("<b>never closed");
        badTitle.getValues().put("body", "<p>fine</p>");
        Assert.assertFalse(admin.saveContent(badTitle), "a markup title must parse too");
    }

    /**
     * The container writes the row around each child, so a layout change is a template edit rather than an
     * XHTML edit. The seeded default must reproduce what the page markup used to hardcode.
     */
    @Test
    public void aContainerWritesTheRowAroundEachChild() {
        final ContentCommands admin = as(ADMIN, false);
        // The seeded 'events' container carries no body of its own, so it renders the built-in row.
        final ContentInstance events = admin.getContent("events");
        final ContentInstance child = admin.createContent("events", StarterTemplates.TEXT_ONLY_ID);
        child.setTitle("Opening Mass");
        child.getValues().put("body", "<p>Details</p>");
        Assert.assertTrue(admin.saveContent(child));
        Assert.assertEquals(admin.childRowBefore(events, child, 0),
                "<div class=\"contentTitle\">Opening Mass</div>", "the default row is today's markup");
        Assert.assertEquals(admin.childRowAfter(events, child, 0), "");

        // Its own container template, so the layout choice belongs to the template and not to the page.
        final ContentTemplate listy = new ContentTemplate("cc-row-container", 0, "Listy", null,
                "<li id=\"{{child:id}}\"><b>{{child:index}}. {{child:title}}</b>{{child}}</li>",
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(listy, 5));
        final ContentInstance holder = admin.createContent("cc.section-row", "cc-row-container");
        holder.setTitle("Listy holder");
        Assert.assertTrue(admin.saveContent(holder));

        Assert.assertEquals(admin.childRowBefore(holder, child, 2),
                "<li id=\"" + child.getId() + "\"><b>3. Opening Mass</b>", "1-based index for the reader");
        Assert.assertEquals(admin.childRowAfter(holder, child, 2), "</li>");

        Assert.assertTrue(admin.deleteContent(holder.getId()));
        Assert.assertTrue(admin.deleteContent(child.getId()));
    }

    /**
     * The Documents group draws each File on a bullet row (2026-11-26), and leaves the row out around a File whose
     * document is hidden: that File draws nothing, so its bullet would be an empty one.
     */
    @Test
    public void theDocumentsRowBulletsEachVisibleDocumentAndNoHiddenOne() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance docs = admin.getContent("docs");
        Assert.assertEquals(docs.getTemplateId(), StarterTemplates.DOCUMENT_LIST_ID);
        Assert.assertEquals(admin.childrenBefore(docs), "<div class=\"band-prose\">\n<h3 class=\"contentTitle\">"
                + "Documents</h3>\n<ul class=\"qopBullets\" style=\"font-size:1.15em;\">");
        Assert.assertEquals(admin.childRowBefore(docs, admin.getContent("fake-file-1"), 0).strip(), "<li>");
        Assert.assertEquals(admin.childRowAfter(docs, admin.getContent("fake-file-1"), 0), "</li>");
        Assert.assertEquals(admin.childRowBefore(docs, admin.getContent("fake-file-hidden"), 1), "",
                "a hidden document's File draws nothing, row included");
        Assert.assertEquals(admin.childRowAfter(docs, admin.getContent("fake-file-hidden"), 1), "");
        Assert.assertEquals(admin.childrenAfter(docs).strip(), "</ul></div>");
        Assert.assertTrue(admin.drawsNothing(admin.getContent("fake-file-hidden")), "so the page drops its wrapper");
        Assert.assertFalse(admin.drawsNothing(admin.getContent("fake-file-1")));
        Assert.assertFalse(admin.drawsNothing(docs), "a group always draws");
        Assert.assertFalse(admin.drawsNothing(null));
    }

    /** The wrapper a row cannot express -- emitted once around the list, not once per child. */
    @Test
    public void aContainerWrapsTheWholeChildListOnce() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentTemplate listed = new ContentTemplate("cc-wrap-container", 0, "Wrapped", null,
                "<ul class=\"evList\">{{children:start}}<li>{{child:title}}{{child}}</li>"
                        + "{{children:end}}</ul>",
                List.of(), null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(listed, 5));
        final ContentInstance holder = admin.createContent("cc.section-wrap", "cc-wrap-container");
        holder.setTitle("Wrapped holder");
        Assert.assertTrue(admin.saveContent(holder));
        final ContentInstance child = admin.createContent(holder.getId(), StarterTemplates.TEXT_ONLY_ID);
        child.setTitle("Rome");
        child.getValues().put("body", "<p>x</p>");
        Assert.assertTrue(admin.saveContent(child));

        Assert.assertEquals(admin.childrenBefore(holder), "<ul class=\"evList\">");
        Assert.assertEquals(admin.childrenAfter(holder), "</ul>");
        Assert.assertEquals(admin.childRowBefore(holder, child, 0), "<li>Rome", "the row alone repeats");
        Assert.assertEquals(admin.childRowAfter(holder, child, 0), "</li>");

        // The seeded container has no region, so it wraps nothing -- the page emits only the rows.
        final ContentInstance events = admin.getContent("events");
        Assert.assertEquals(admin.childrenBefore(events), "");
        Assert.assertEquals(admin.childrenAfter(events), "");
        Assert.assertEquals(admin.childrenBefore(null), "", "defensive: no wrapper without a container");

        Assert.assertTrue(admin.deleteContent(holder.getId()));
    }

    /** A programmatic child builds its heading from live data; the container must not repeat it. */
    @Test
    public void aProgrammaticChildGetsNoContainerWrittenTitle() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance events = admin.getContent("events");
        final ContentInstance albums = admin.getContent("fake-albums");
        Assert.assertEquals(admin.getKind(albums), "PROGRAMMATIC", "fixture guard");
        Assert.assertEquals(admin.childRowBefore(events, albums, 0), "<div class=\"contentTitle\"></div>",
                "the heading box stays empty (trip.css collapses it) rather than duplicating the title");
    }

    /**
     * A band places its own heading with {@code {{container:title}}}: the wrapper carries the title and the
     * page's separate heading is suppressed, so the title is written exactly once. The seeded Events
     * container has no such slot and keeps its heading above the rows.
     */
    @Test
    public void aBandContainerPlacesItsOwnTitleOnce() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance band = admin.createContent("cc.section-band", StarterTemplates.BAND_FEATURES_ID);
        band.setTitle("What & why");
        Assert.assertTrue(admin.saveContent(band));
        final ContentInstance card = admin.createContent(band.getId(), StarterTemplates.FEATURE_CARD_ID);
        card.setTitle("Fast");
        card.getValues().put("text", "<p>quick</p>");
        Assert.assertTrue(admin.saveContent(card));

        Assert.assertEquals(admin.renderTitle(band), "", "the band writes its own heading");
        Assert.assertTrue(admin.childrenBefore(band)
                        .contains("<h2 class=\"band-heading band-center\">What &amp; why</h2>"),
                "escaped into the band's own heading element: " + admin.childrenBefore(band));
        Assert.assertFalse(admin.childrenBefore(band).contains("{{container"), "no token may leak");
        Assert.assertTrue(admin.childRowBefore(band, card, 0).contains("<h3 class=\"feature-title\">Fast</h3>"));
        Assert.assertFalse(admin.childrenAfter(band).contains("{{"));

        final ContentInstance events = admin.getContent("events");
        Assert.assertEquals(admin.renderTitle(events), "<h3 class=\"contentTitle\">Events</h3>",
                "a container without the slot keeps the page-written heading");
        Assert.assertTrue(admin.deleteContent(band.getId()));
    }

    /** Defensive: an unresolvable container still lists its children with the built-in row. */
    @Test
    public void aMissingContainerTemplateStillRendersTheRow() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance orphan = admin.createContent("cc.section-orphan", "cc-no-such-template");
        orphan.setTitle("Orphan");
        Assert.assertEquals(admin.childRowBefore(orphan, orphan, 0),
                "<div class=\"contentTitle\">Orphan</div>");
        Assert.assertEquals(admin.childRowBefore(null, null, 0), "<div class=\"contentTitle\"></div>");
    }

    @Test
    public void includeHelpersDescribeInstances() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance events = admin.getContent("events");
        Assert.assertEquals(admin.getKind(events), "CONTAINER");
        Assert.assertEquals(admin.typeId(events), "");
        Assert.assertEquals(admin.renderTitle(events), "<h3 class=\"contentTitle\">Events</h3>");

        final ContentInstance albums = admin.getContent("fake-albums");
        Assert.assertEquals(admin.getKind(albums), "PROGRAMMATIC");
        Assert.assertEquals(admin.typeId(albums), "photo-albums");

        final ContentInstance intro = admin.getContent("fake-intro");
        Assert.assertEquals(admin.getKind(intro), "STANDARD");
        Assert.assertTrue(admin.isVisibleNow(intro));
        Assert.assertFalse(admin.isVisibleNow(admin.getContent("fake-event-past")));
        Assert.assertEquals(admin.getKind(null), "STANDARD");
        Assert.assertEquals(admin.typeId(null), "");
        Assert.assertEquals(admin.renderTitle(null), "");

        // getForView: the editor sees expired children, the public does not.
        Assert.assertTrue(admin.getForView("events", true).stream()
                .anyMatch(c -> c.getId().equals("fake-event-past")));
        Assert.assertTrue(admin.getForView("events", false).stream()
                .noneMatch(c -> c.getId().equals("fake-event-past")));

        final var children = admin.childrenFor(admin.getForView(FakeData.PAGE_KEY, false), false);
        Assert.assertTrue(children.containsKey("events"));
        Assert.assertTrue(children.containsKey("docs"));
        Assert.assertFalse(children.containsKey("fake-intro"), "only containers get child lists");
        Assert.assertTrue(admin.childrenFor(null, false).isEmpty());

        // Template choices: page level offers everything; a container excludes containers.
        Assert.assertTrue(admin.getTemplateChoicesFor(FakeData.PAGE_KEY).stream()
                .anyMatch(t -> t.getId().equals(StarterTemplates.CONTAINER_ID)));
        Assert.assertTrue(admin.getTemplateChoicesFor("events").stream()
                .noneMatch(t -> t.getId().equals(StarterTemplates.CONTAINER_ID)));

        // Choices: the pilgrimage language dropdown comes from the registry; STANDARD instances have none.
        Assert.assertFalse(admin.getChoices(admin.getContent("fake-pilgrimages-en"), "language").isEmpty());
        Assert.assertTrue(admin.getChoices(intro, "language").isEmpty());

        // The arrange dialog's inputs: a mutable id list in display order, and per-row title labels.
        final List<String> ids = admin.idsFor("events", true);
        Assert.assertTrue(ids.contains("fake-event-future"));
        Assert.assertEquals(admin.titleOf("events"), "Events");
        Assert.assertEquals(admin.titleOf("never-heard-of-it"), "never-heard-of-it",
                "an unknown id labels as itself rather than blank");
    }

    @Test
    public void historyAndRestoreKeepVersionsLinear() {
        final ContentCommands content = as(ADMIN, false);
        final String section = "cc.section-restore";
        final ContentInstance first = content.createContent(section, "cc-test-tpl");
        first.setTitle("v1 title");
        first.getValues().put("msg", "first");
        Assert.assertTrue(content.saveContent(first));
        final String id = first.getId();

        final ContentInstance edited = content.getContent(id);
        edited.setTitle("v2 title");
        edited.getValues().put("msg", "second");
        Assert.assertTrue(content.saveContent(edited));

        Assert.assertEquals(content.getHistory(id).stream().map(ContentInstance::getVersion).toList(),
                List.of(2, 1));
        Assert.assertTrue(content.restoreContent(id, 1));
        final ContentInstance restored = content.getContent(id);
        Assert.assertEquals(restored.getVersion(), 3, "a restore is a new version, not a rewind");
        Assert.assertEquals(restored.getValues().get("msg"), "first");
        Assert.assertFalse(content.restoreContent(id, 99));
        Assert.assertFalse(content.restoreContent("no-such-id", 1));
        Assert.assertFalse(as(NOBODY, false).restoreContent(id, 1), "restore is privilege-gated too");
        Assert.assertTrue(content.getHistory("no-such-id").isEmpty());
    }

    @Test
    public void historyAnswersOnlyToACallerWhoMayEditTheSection() {
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance item = admin.createContent("events", "cc-test-tpl");
        item.setTitle("history gate");
        item.getValues().put("msg", "a draft nobody outside the editors has seen");
        Assert.assertTrue(admin.saveContent(item));
        final String id = item.getId();

        Assert.assertTrue(as(NOBODY, false).getHistory(id).isEmpty(),
                "the id rides a postback: old versions must not answer to a caller who could not open the editor");
        Assert.assertTrue(as(null, false).getHistory(id).isEmpty(), "nor to an anonymous one");
        Assert.assertEquals(admin.getHistory(id).size(), 1);
        Assert.assertEquals(as(EVENTS_ONLY, false).getHistory(id).size(), 1,
                "a section's own editors read its history, as they may restore from it");
        Assert.assertEquals(as(NOBODY, true).getHistory(id).size(), 1, "a site administrator edits everything");
    }

    @Test
    public void renderUsesThePinnedVersionWithFallback() {
        final ContentCommands content = as(ADMIN, false);
        final String section = "cc.section-render";
        final ContentInstance pinned = content.createContent(section, "cc-test-tpl");
        pinned.getValues().put("msg", "hello");
        Assert.assertTrue(content.saveContent(pinned));
        Assert.assertEquals(content.render(pinned), "<p>hello</p>");

        // Advance the template; the pinned instance must keep rendering its own version's body.
        final ContentTemplate tpl = DAO.getInstance().getTemplate("cc-test-tpl", Cached.NO).orElseThrow();
        tpl.setBody("<h1>{{msg}}</h1>");
        Assert.assertTrue(DAO.getInstance().saveTemplate(tpl, 5));
        Assert.assertEquals(content.render(content.getContent(pinned.getId())), "<p>hello</p>");

        // An instance pointing at a vanished template renders nothing rather than erroring the page.
        final ContentInstance orphan = content.createContent(section, "gone-template");
        Assert.assertEquals(content.render(orphan), "");
        Assert.assertEquals(content.render(null), "");
    }

    @Test
    public void getContentAnswersBlankForUnknownIds() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance blank = content.getContent("never-saved");
        Assert.assertNotNull(blank);
        Assert.assertNotNull(blank.getId());
        Assert.assertNull(blank.getSection(), "a blank has no section, so it can never be saved by accident");
    }

    @Test
    public void getForSectionToleratesBlankSections() {
        final ContentCommands content = as(ADMIN, false);
        Assert.assertTrue(content.getForSection(" ").isEmpty());
        Assert.assertTrue(content.getAllForSection(null).isEmpty());
    }

    @Test
    public void wysiwygWrappersAreCleanedOffRichTextOnSave() {
        final ContentCommands content = as(ADMIN, false);
        final ContentTemplate rich = new ContentTemplate("cc-caption-tpl", 0, "Rich", null,
                "<div>{{caption}}</div>",
                List.of(new Placeholder("caption", Placeholder.Type.RICH_TEXT, "Caption", null, false)),
                null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(rich, 5));

        final ContentInstance item = content.createContent("cc.section-rich", "cc-caption-tpl");
        item.setTitle("Rich");
        item.getValues().put("caption", "<p class=\"ql-align-center\">Thurs, <strong>Aug 27</strong></p>"
                + "<p><br></p>");
        Assert.assertTrue(content.saveContent(item));

        Assert.assertEquals(DAO.getInstance().getContent(item.getId(), Cached.NO).orElseThrow()
                        .getValues().get("caption"),
                "<p style=\"text-align:center\">Thurs, <strong>Aug 27</strong></p>",
                "the editor's trailing paragraph goes, and alignment stops depending on Quill's stylesheet");
    }

    @Test
    public void aTemplateVersionChangeCarriesValuesAcross() {
        final ContentCommands content = as(ADMIN, false);
        final ContentTemplate v1 = new ContentTemplate("cc-versioned", 0, "Versioned", null, "<p>{{cap}}</p>",
                List.of(new Placeholder("cap", Placeholder.Type.TEXT, "Caption", null, false)), null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(v1, 5));
        final ContentInstance item = content.createContent("cc.section-versions", "cc-versioned");
        item.setTitle("Versioned");
        item.getValues().put("cap", "kept");
        Assert.assertTrue(content.saveContent(item));
        Assert.assertEquals(item.getTemplateVersion(), 1);

        // v2 renames the placeholder but keeps its label, and adds a second hole.
        final ContentTemplate v2 = new ContentTemplate("cc-versioned", 1, "Versioned", null,
                "<div>{{caption}}{{extra}}</div>",
                List.of(new Placeholder("caption", Placeholder.Type.TEXT, "Caption", null, false),
                        new Placeholder("extra", Placeholder.Type.TEXT, "Extra", null, false)), null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(v2, 5));

        Assert.assertEquals(content.getTemplateVersions(item), List.of(2, 1), "newest first");
        Assert.assertTrue(content.isTemplateOutdated(item));
        Assert.assertEquals(content.pinnedVersion(item), "1");
        Assert.assertEquals(content.versionLabel(item, 2), "v2 (latest)");
        Assert.assertEquals(content.versionLabel(item, 1), "v1 (in use)");

        Assert.assertTrue(content.retargetTemplateVersion(item, "2"));
        Assert.assertEquals(item.getTemplateVersion(), 2);
        Assert.assertEquals(item.getValues().get("caption"), "kept", "matched by its unchanged label");
        Assert.assertEquals(item.getValues().get("extra"), "", "the new hole is declared but empty");
        Assert.assertFalse(item.getValues().containsKey("cap"), "the old name is gone");
        Assert.assertFalse(content.isTemplateOutdated(item));

        Assert.assertTrue(content.saveContent(item), "the new pin survives the save");
        Assert.assertEquals(DAO.getInstance().getContent(item.getId(),
                Cached.NO).orElseThrow().getTemplateVersion(), 2);
    }

    /**
     * A live section draws its template's CURRENT layout whatever version the row was saved against, so a layout
     * edit reaches every trip page with no row touched (docs/content-templates.md, "Live sections with a layout").
     */
    @Test
    public void aLayoutFollowsTheTemplatesNewestVersion() {
        final ContentCommands content = as(ADMIN, false);
        final String id = "cc-facts-layout";
        Assert.assertTrue(DAO.getInstance().saveTemplate(new ContentTemplate(id, 0, "Facts", null, "", List.of(),
                null, null, TemplateKind.PROGRAMMATIC, null, null, StarterTemplates.TRIP_DETAILS_ID), 5));
        final ContentInstance row = new ContentInstance("cc-facts-row", "cc.section-layout", "", id, 1,
                new HashMap<>(), null, 0, 0, null, "me");
        Assert.assertEquals(content.layoutBody(row), "", "a blank body is the built-in layout");

        Assert.assertTrue(DAO.getInstance().saveTemplate(new ContentTemplate(id, 1, "Facts", null,
                "<p>{{trip:dates}}</p>", List.of(), null, null, TemplateKind.PROGRAMMATIC, null, null,
                StarterTemplates.TRIP_DETAILS_ID), 5));
        Assert.assertEquals(content.layoutBody(row), "<p>{{trip:dates}}</p>", "the row is pinned to v1, yet");
        Assert.assertFalse(row.isStayOnLatest(), "the row itself is left as it was");
        Assert.assertEquals(row.getTemplateVersion(), 1);

        Assert.assertEquals(content.layoutBody(null), "");
        Assert.assertEquals(content.layoutBody(new ContentInstance("cc-no-tpl", "s", "", null, 1, new HashMap<>(),
                null, 0, 0, null, "me")), "");
        Assert.assertEquals(content.layoutBody(new ContentInstance("cc-gone", "s", "", "cc-no-such-template", 1,
                new HashMap<>(), null, 0, 0, null, "me")), "", "a template that is gone draws the built-in look");
        Assert.assertEquals(content.layoutBody(new ContentInstance("cc-plain", "s", "", "cc-test-tpl", 1,
                new HashMap<>(), null, 0, 0, null, "me")), "", "a hand-written template's body is not a layout");
    }

    @Test
    public void aVersionChangeIsIgnoredWhenThereIsNothingToDo() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance item = content.createContent("cc.section-noop", "cc-test-tpl");
        Assert.assertFalse(content.retargetTemplateVersion(null, "2"));
        Assert.assertFalse(content.retargetTemplateVersion(item, null));
        Assert.assertFalse(content.retargetTemplateVersion(item, "  "));
        Assert.assertFalse(content.retargetTemplateVersion(item, "not-a-number"));
        Assert.assertFalse(content.retargetTemplateVersion(item, "1"), "already pinned there");
        Assert.assertFalse(content.retargetTemplateVersion(item, "99"), "no such retained version");
        Assert.assertEquals(item.getTemplateVersion(), 1, "a refused retarget changes nothing");

        Assert.assertTrue(content.getTemplateVersions(null).isEmpty());
        Assert.assertEquals(content.pinnedVersion(null), "");
        Assert.assertFalse(content.isTemplateOutdated(null));
        Assert.assertEquals(content.versionLabel(null, 3), "v3");
    }

    /**
     * The frozen-id round trip behind the landing page's session-scope conversion: the view keeps only
     * ids, and the resolver must honor the FROZEN order (row identity for decode), drop rows deleted
     * since the freeze, and never blow up on ids that no longer resolve.
     */
    @Test
    public void frozenIdsResolveCurrentCopiesInFrozenOrder() {
        final ContentCommands content = as(ADMIN, false);
        final String section = "cc.section-frozen";
        final ContentInstance first = content.createContent(section, "cc-test-tpl");
        first.setTitle("first");
        first.getValues().put("msg", "first");
        final ContentInstance second = content.createContent(section, "cc-test-tpl");
        second.setTitle("second");
        second.getValues().put("msg", "second");
        Assert.assertTrue(content.saveContent(first));
        Assert.assertTrue(content.saveContent(second));

        final java.util.List<String> frozen = content.idsOf(content.getForView(section, true));
        Assert.assertEquals(frozen.size(), 2, "both rows freeze");

        final java.util.List<String> reversed = new java.util.ArrayList<>(frozen);
        java.util.Collections.reverse(reversed);
        Assert.assertEquals(content.idsOf(content.forFrozenIds(section, true, reversed)), reversed,
                "the FROZEN order wins over the cache's natural order");

        reversed.add("no-such-row");
        Assert.assertEquals(content.forFrozenIds(section, true, reversed).size(), 2,
                "an id deleted since the freeze drops out rather than erroring");
        Assert.assertTrue(content.forFrozenIds(section, true, null).isEmpty());
        Assert.assertTrue(content.idsOf(null).isEmpty());
    }

    /** The child-id map round trip, against the seeded 'events' CONTAINER. */
    @Test
    public void frozenChildIdsRoundTripThroughTheResolvers() {
        final ContentCommands content = as(ADMIN, false);
        final java.util.List<ContentInstance> sections = content.getForView("page:trip-index", true);
        final java.util.HashMap<String, java.util.List<String>> childIds =
                content.childIdsFor(sections, true);
        Assert.assertTrue(childIds.containsKey("events"),
                "the seeded events CONTAINER should appear in the frozen child map");

        final java.util.HashMap<String, java.util.List<ContentInstance>> resolved =
                content.childrenForFrozen(childIds, true);
        Assert.assertEquals(content.idsOf(resolved.get("events")), childIds.get("events"),
                "children resolve in their frozen order");
        Assert.assertTrue(content.childrenForFrozen(null, true).isEmpty());
        Assert.assertTrue(content.childIdsFor(null, true).isEmpty());
    }

    // ------------------------------------------------------------------ the content dialog's prompts and picker

    @Test
    public void richTextPromptsReadContentAndWidgetsAreNamedByType() {
        final ContentCommands content = new ContentCommands();
        Assert.assertEquals(content.promptLabel(new Placeholder("b", Placeholder.Type.RICH_TEXT, "Text", null, true)),
                "Content", "the old starter label");
        Assert.assertEquals(content.promptLabel(new Placeholder("b", Placeholder.Type.RICH_TEXT, "Body", null, true)),
                "Content");
        Assert.assertEquals(content.promptLabel(new Placeholder("q", Placeholder.Type.RICH_TEXT, "Quotation", null,
                true)), "Quotation", "a specific label stays");
        Assert.assertEquals(content.promptLabel(new Placeholder("t", Placeholder.Type.TEXT, "Text", null, false)),
                "Text", "a plain TEXT prompt labeled Text is not a rich-text body");
        Assert.assertEquals(content.promptLabel(null), "");
        Assert.assertEquals(content.widgetIdFor(new Placeholder("b", Placeholder.Type.RICH_TEXT, "x", null, false)),
                "phRich");
        Assert.assertEquals(content.widgetIdFor(new Placeholder("p", Placeholder.Type.PERSON, "x", null, false)),
                "phPerson");
        Assert.assertEquals(content.widgetIdFor(new Placeholder("m", Placeholder.Type.MULTI_CHOICE, "x", null,
                false)), "phMulti");
        Assert.assertEquals(content.widgetIdFor(new Placeholder("c", Placeholder.Type.CHOICE, "x", null, false)),
                "phChoice");
        Assert.assertEquals(content.widgetIdFor(new Placeholder("u", Placeholder.Type.URL, "x", null, false)),
                "phText");
        Assert.assertEquals(content.widgetIdFor(null), "phText");
    }

    @Test
    public void thePickerCardsRenderEveryStarterAsAFilledInSection() {
        final ContentCommands content = new ContentCommands();
        final List<ContentCommands.TemplateCard> cards = content.templateCards(FakeData.PAGE_KEY);
        Assert.assertFalse(cards.isEmpty());
        for (final ContentCommands.TemplateCard card : cards) {
            Assert.assertFalse(card.name().isBlank(), card.id());
            Assert.assertTrue(card.icon().startsWith("pi-"), card.id() + " " + card.icon());
            Assert.assertTrue(card.searchText().contains(card.name().toLowerCase()), card.id());
            Assert.assertEquals(card.searchText(), card.searchText().toLowerCase(), card.id());
            if (StarterTemplates.IDS.contains(card.id())) {
                Assert.assertFalse(card.html().isBlank(), card.id() + " renders a sample, whatever its kind");
                Assert.assertFalse(card.html().contains("{{"), card.id() + " leaves a token unfilled");
                Assert.assertFalse(card.tags().isEmpty(), card.id() + " is findable by a tag");
                Assert.assertTrue(card.searchText().contains(card.tags().get(0)), card.id());
            }
            Assert.assertEquals(card.kindLabel(), switch (card.kind()) {
                case "CONTAINER" -> "Group";
                case "PROGRAMMATIC" -> "Live";
                default -> "";
            }, card.id());
            Assert.assertEquals(card.holds().isEmpty(), !"CONTAINER".equals(card.kind()), card.id());
        }
        final ContentCommands.TemplateCard hero = card(cards, StarterTemplates.BAND_HERO_ID);
        Assert.assertTrue(hero.html().contains("A weekend that changes"), "the hero's headline sample");
        Assert.assertEquals(hero.name(), "Opening banner");
        Assert.assertEquals(hero.kindLabel(), "", "a plain section template carries no kind badge");
        Assert.assertTrue(hero.fullWidth());
        Assert.assertTrue(hero.searchText().contains("hero"), "the old jargon stays findable: " + hero.searchText());
        Assert.assertTrue(hero.fields().contains("Headline *"), "a required prompt is marked: " + hero.fields());
        Assert.assertTrue(hero.fields().contains("Eyebrow"), hero.fields().toString());
        Assert.assertTrue(hero.html().contains("src=\"" + StarterTemplates.SAMPLE_PICTURE + "\""),
                "a picture prompt with no sample shows the bundled picture: " + hero.html());
        final ContentCommands.TemplateCard albums = card(cards, StarterTemplates.PHOTO_ALBUMS_ID);
        Assert.assertEquals(albums.icon(), "pi-images");
        Assert.assertEquals(albums.kindLabel(), "Live");
        Assert.assertTrue(albums.html().contains("homeAlbum"), "a live type shows its static sample");
        Assert.assertFalse(card(cards, StarterTemplates.TEXT_ONLY_ID).fullWidth());
        final ContentCommands.TemplateCard stats = card(cards, StarterTemplates.BAND_STATS_ID);
        Assert.assertEquals(stats.holds(), "Stat item (up to 4)");
        Assert.assertEquals(card(cards, StarterTemplates.CONTAINER_ID).holds(), "Any item");
        Assert.assertEquals(card(cards, StarterTemplates.BAND_FAQ_ID).holds(), "Text Only");
        // A template with no samples renders its labels, so a hand-authored template still gets a picture.
        final ContentTemplate bare = new ContentTemplate("bare-" + UUID.randomUUID(), 1, "Bare", "d",
                "<div class=\"contentItem\"><b>{{heading}}</b>{{body}}<a href=\"{{more}}\">x</a></div>",
                List.of(new Placeholder("heading", Placeholder.Type.TEXT, "Heading", null, true),
                        new Placeholder("body", Placeholder.Type.RICH_TEXT, "Content", null, true),
                        new Placeholder("more", Placeholder.Type.URL, "Link", null, false)), null, null);
        Assert.assertTrue(content.sampleRender(bare).contains("<b>Heading</b>"));
        Assert.assertTrue(content.sampleRender(bare).contains("href=\"\""), "a link has no sample");
        Assert.assertEquals(content.sampleRender(null), "");
        final ContentTemplate mail = new ContentTemplate("mail-" + UUID.randomUUID(), 1, "Subject", "d", "<p>x</p>",
                List.of(), null, null, TemplateKind.MAIL, null, null, null);
        Assert.assertEquals(content.sampleRender(mail), "", "an email body is never a page section");
    }

    private static ContentCommands.TemplateCard card(final List<ContentCommands.TemplateCard> cards,
            final String id) {
        return cards.stream().filter(c -> id.equals(c.id())).findFirst().orElseThrow();
    }

    /** A stored picture value must be an absolute URL; only the SAMPLE render lets the bundled picture through. */
    @Test
    public void theSamplePictureNeverReachesARealRender() {
        final ContentCommands content = as(ADMIN, false);
        final ContentTemplate image = DAO.getInstance().getTemplate(StarterTemplates.IMAGE_ID, Cached.NO).orElseThrow();
        Assert.assertTrue(content.sampleRender(image).contains("src=\"" + StarterTemplates.SAMPLE_PICTURE + "\""));
        final ContentInstance real = content.createContent("cc.sample-picture", StarterTemplates.IMAGE_ID);
        real.getValues().put("imageUrl", StarterTemplates.SAMPLE_PICTURE);
        real.getValues().put("altText", "x");
        Assert.assertTrue(content.render(real).contains("src=\"\""), "a site-relative picture renders nothing");
    }

    @Test
    public void aGroupsSampleIsItsWrapperAndRowAroundSampleItems() {
        final ContentCommands content = new ContentCommands();
        final String features = content.sampleRender(starter(StarterTemplates.BAND_FEATURES_ID));
        Assert.assertEquals(count(features, "class=\"feature-cell\""), 3, features);
        Assert.assertTrue(features.contains("<h3 class=\"feature-title\">Group chat</h3>"), "the items' own titles");
        Assert.assertTrue(features.contains("band-center\">Feature cards</h2>"), "the group's title in its slot");
        Assert.assertTrue(features.contains("<div class=\"contentItem\"><div>"), "the page's wrappers around a child");
        Assert.assertTrue(features.contains("class=\"feature-card\""), "built on the admitted template");
        Assert.assertTrue(features.trim().endsWith("</section>"), "the once-around wrapper closes: " + features);
        Assert.assertFalse(features.contains("{{"), features);

        final String faq = content.sampleRender(starter(StarterTemplates.BAND_FAQ_ID));
        Assert.assertTrue(faq.contains("<summary class=\"faqQuestion\">When does registration open?</summary>"), faq);
        final String logos = content.sampleRender(starter(StarterTemplates.BAND_LOGOS_ID));
        Assert.assertEquals(count(logos, StarterTemplates.SAMPLE_PICTURE), 3, "three logo pictures: " + logos);

        // No title slot: the title goes above, as the page writes it; no allow-list: plain text items.
        final String plain = content.sampleRender(starter(StarterTemplates.CONTAINER_ID));
        Assert.assertTrue(plain.startsWith("<h3 class=\"contentTitle\">Container</h3>"), plain);
        Assert.assertTrue(plain.contains("<div class=\"contentTitle\">Welcome evening</div>"), plain);
        Assert.assertEquals(count(plain, "contentText"), 3, plain);

        // Only live items admitted: their static sample, and no title (a live item titles itself).
        final String people = content.sampleRender(starter(StarterTemplates.PEOPLE_LIST_ID));
        Assert.assertEquals(count(people, "class=\"personCard\""), 3, people);
        Assert.assertEquals(count(people, "class=\"peopleRow\""), 3, people);

        // Fewer items when the group holds fewer; an empty group when nothing it admits exists.
        final Map<String, ContentTemplate> known = new HashMap<>();
        known.put(StarterTemplates.TEXT_ONLY_ID, starter(StarterTemplates.TEXT_ONLY_ID));
        final ContentTemplate two = new ContentTemplate("cc-two", 1, "Two", null, "<li>{{child}}</li>", List.of(), null,
                null, TemplateKind.CONTAINER, null, 2, null);
        Assert.assertEquals(count(content.sampleRenderContainer(two, known), "<li>"), 2);
        final ContentTemplate orphan = new ContentTemplate("cc-orphan", 1, "Orphan", null, "<li>{{child}}</li>",
                List.of(), null, null, TemplateKind.CONTAINER, List.of("no-such-template"), null, null);
        Assert.assertEquals(content.sampleRenderContainer(orphan, known), "<h3 class=\"contentTitle\">Orphan</h3>");
        final ContentTemplate untyped = new ContentTemplate("cc-untyped", 1, "Untyped", null, "", List.of(), null, null,
                TemplateKind.PROGRAMMATIC, null, null, "no-such-type");
        Assert.assertEquals(content.sampleRender(untyped), "", "an unregistered type has no sample");
    }

    private static ContentTemplate starter(final String id) {
        return DAO.getInstance().getTemplate(id, Cached.NO).orElseThrow();
    }

    private static int count(final String haystack, final String needle) {
        return haystack.split(Pattern.quote(needle), -1).length - 1;
    }

    /** The metrics graph is a site admins' type: an editor's Add dialog never offers it, at a page or in a grid. */
    @Test
    public void onlyASiteAdminIsOfferedTheMetricGraph() {
        final ContentCommands editor = as(ADMIN, false);
        final ContentCommands siteAdmin = as(ADMIN, true);
        Assert.assertFalse(ids(editor.getTemplateChoicesFor("cc.page-metrics")).contains(
                StarterTemplates.METRIC_GRAPH_ID), "not at a page");
        Assert.assertTrue(ids(siteAdmin.getTemplateChoicesFor("cc.page-metrics")).contains(
                StarterTemplates.METRIC_GRAPH_ID));

        final ContentInstance grid = siteAdmin.createContent("cc.page-metrics", StarterTemplates.GRAPH_GRID_ID);
        grid.setTitle("Graphs");
        Assert.assertTrue(siteAdmin.saveContent(grid));
        Assert.assertEquals(ids(editor.getTemplateChoicesFor(grid.getId())), List.of(),
                "not in the graph grid either, whose only child type it is");
        Assert.assertEquals(ids(siteAdmin.getTemplateChoicesFor(grid.getId())),
                List.of(StarterTemplates.METRIC_GRAPH_ID));
    }

    private static List<String> ids(final List<ContentTemplate> templates) {
        return templates.stream().map(ContentTemplate::getId).toList();
    }

    @Test
    public void aChildOnlyTemplateIsOfferedInsideItsGroupAndNeverAtPageLevel() {
        final ContentCommands content = as(ADMIN, false);
        final List<String> atPage = content.getTemplateChoicesFor("cc.page-childonly").stream()
                .map(ContentTemplate::getId).toList();
        Assert.assertFalse(atPage.contains(StarterTemplates.FEATURE_CARD_ID), "a feature card needs its grid");
        Assert.assertFalse(atPage.contains(StarterTemplates.STAT_ITEM_ID));
        Assert.assertTrue(atPage.contains(StarterTemplates.BAND_FEATURES_ID), "its group is offered");
        Assert.assertTrue(atPage.contains(StarterTemplates.BAND_HERO_ID),
                "a full-width template is flagged on a classic page, never hidden");
        Assert.assertTrue(atPage.contains(StarterTemplates.TEXT_ONLY_ID));

        final ContentInstance band = content.createContent("cc.page-childonly", StarterTemplates.BAND_FEATURES_ID);
        band.setTitle("Why us");
        Assert.assertTrue(content.saveContent(band));
        Assert.assertEquals(content.getTemplateChoicesFor(band.getId()).stream().map(ContentTemplate::getId).toList(),
                List.of(StarterTemplates.FEATURE_CARD_ID), "inside its group nothing changed");
        Assert.assertNotNull(content.autoStartContent(band.getId()), "and the single choice still skips the picker");

        // A group with no allow-list takes any item that is not itself a group, child-only ones included.
        final ContentInstance open = content.createContent("cc.page-childonly", StarterTemplates.CONTAINER_ID);
        open.setAllowedChildTemplateIds(null);
        Assert.assertTrue(content.saveContent(open));
        Assert.assertTrue(content.getTemplateChoicesFor(open.getId()).stream()
                .anyMatch(t -> StarterTemplates.STAT_ITEM_ID.equals(t.getId())));
    }

    @Test
    public void onAClassicPageTheFullWidthTemplatesTrailTheOffer() {
        final ContentCommands content = new ContentCommands();
        final List<ContentCommands.TemplateCard> asOffered = content.templateCards(FakeData.PAGE_KEY);
        Assert.assertEquals(content.templateCards(FakeData.PAGE_KEY, true), asOffered,
                "a full-width page lists the offer as it is");
        final List<ContentCommands.TemplateCard> classic = content.templateCards(FakeData.PAGE_KEY, false);
        Assert.assertEquals(classic.size(), asOffered.size(), "nothing is hidden");
        final int firstBand = firstFullWidth(classic);
        Assert.assertTrue(firstBand > 0, "the page's own templates come first");
        Assert.assertTrue(classic.subList(firstBand, classic.size()).stream()
                .allMatch(ContentCommands.TemplateCard::fullWidth), "then one trailing group of bands");
        Assert.assertEquals(classic.subList(0, firstBand),
                asOffered.stream().filter(c -> !c.fullWidth()).toList(), "each group keeps its own order");
    }

    private static int firstFullWidth(final List<ContentCommands.TemplateCard> cards) {
        for (int i = 0; i < cards.size(); i++) {
            if (cards.get(i).fullWidth()) {
                return i;
            }
        }
        return -1;
    }

    @Test
    public void aNewSectionIsSavedInFrontOfTheOneChosen() {
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-insert-" + UUID.randomUUID();
        final List<String> ids = new ArrayList<>();
        for (final String title : List.of("A", "B", "C")) {
            ids.add(added(content, page, title, null).getId());
        }
        Assert.assertEquals(content.idsFor(page, true), ids);

        final ContentInstance fresh = content.createContent(page, "cc-test-tpl");
        fresh.setTitle("New");
        fresh.getValues().put("msg", "new");
        Assert.assertEquals(content.landingAnchor(fresh, page), fresh.getId(), "a new section lands on itself");
        Assert.assertTrue(content.saveNewContentAt(fresh, ids.get(1)));
        Assert.assertEquals(content.idsFor(page, true),
                List.of(ids.get(0), fresh.getId(), ids.get(1), ids.get(2)), "in front of B");
        Assert.assertEquals(content.getAllForSection(page).stream().map(ContentInstance::getPosition).toList(),
                List.of(0, 1, 2, 3), "and the rest renumbered");
        Assert.assertEquals(content.landingAnchor(fresh, page), "", "once stored it is an edit: reload in place");

        // An edit carrying a stale place keeps its position.
        fresh.setTitle("Renamed");
        Assert.assertTrue(content.saveNewContentAt(fresh, ids.get(2)));
        Assert.assertEquals(content.idsFor(page, true).indexOf(fresh.getId()), 1);

        // No place, or one that is not in the section, saves at the end like any Add.
        final ContentInstance last = added(content, page, "Last", " ");
        final ContentInstance stray = added(content, page, "Stray", "no-such-section");
        final List<String> order = content.idsFor(page, true);
        Assert.assertEquals(order.subList(order.size() - 2, order.size()), List.of(last.getId(), stray.getId()));
        Assert.assertFalse(content.saveNewContentAt(null, ids.get(0)));

        // First place: in front of the first section.
        final ContentInstance first = added(content, page, "First", order.get(0));
        Assert.assertEquals(content.idsFor(page, true).get(0), first.getId());

        // A refused save moves nothing, and the item keeps the position it was created with.
        final List<String> before = content.idsFor(page, true);
        final ContentCommands stranger = as(NOBODY, false);
        final ContentInstance refused = stranger.createContent(page, "cc-test-tpl");
        refused.setTitle("Refused");
        refused.getValues().put("msg", "x");
        final int atEnd = refused.getPosition();
        Assert.assertFalse(stranger.saveNewContentAt(refused, before.get(0)));
        Assert.assertEquals(refused.getPosition(), atEnd);
        Assert.assertEquals(content.idsFor(page, true), before);
    }

    @Test
    public void theFillInPreviewShowsAnExampleUntilAPromptIsTouched() {
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-live-" + UUID.randomUUID();
        final ContentInstance fresh = content.createContent(page, "cc-test-tpl");
        Assert.assertTrue(content.isNewContent(fresh));
        Assert.assertFalse(content.isNewContent(null));
        Assert.assertTrue(content.liveHtml(fresh, null, null).contains(">Msg<"), "untouched: the prompt's example");
        Assert.assertFalse(content.liveHtml(fresh, "other, msg", "").contains("Msg"), "touched and blank: blank");
        fresh.getValues().put("msg", "typed");
        Assert.assertTrue(content.liveHtml(fresh, "", null).contains(">typed<"), "a value that is there shows");
        Assert.assertEquals(fresh.getValues().get("msg"), "typed", "and the working copy is never changed");
        Assert.assertEquals(content.liveHtml(fresh, "", "1"), "", "examples hidden: the page's own render instead");
        Assert.assertEquals(content.liveHtml(null, "", null), "");
        Assert.assertSame(content.liveInstance(fresh, "", null), fresh, "a plain section is its own preview");
        Assert.assertNull(content.liveInstance(null, "", null));

        // A picture prompt shows the bundled sample until it is typed in; then the page's own rule decides.
        final ContentInstance image = content.createContent(page, StarterTemplates.IMAGE_ID);
        Assert.assertTrue(content.liveHtml(image, "", null)
                .contains("src=\"" + StarterTemplates.SAMPLE_PICTURE + "\""));
        image.getValues().put("imageUrl", StarterTemplates.SAMPLE_PICTURE);
        Assert.assertTrue(content.liveHtml(image, "imageUrl", null).contains("src=\"\""),
                "a typed site-relative picture renders nothing, as on the page");

        // An item that already exists never shows an example.
        fresh.setTitle("Stored");
        Assert.assertTrue(content.saveContent(fresh));
        final ContentInstance stored = content.getContent(fresh.getId());
        Assert.assertFalse(content.isNewContent(stored));
        stored.getValues().put("msg", "");
        Assert.assertEquals(content.liveHtml(stored, "", null), "");
        Assert.assertSame(content.liveInstance(stored, "", null), stored);

        // A group being added has no items the page could draw, so it is drawn here around example items.
        final ContentInstance group = content.createContent(page, StarterTemplates.CONTAINER_ID);
        Assert.assertTrue(content.liveHtml(group, "", null).contains("class=\"contentItem\""), "example items");
        Assert.assertSame(content.liveInstance(group, "", null), group);
    }

    private static final String FIELDED_BAND = "cc-fielded-band";

    /** A group with settings of its own, read in its wrapper, in its row and after its items. */
    private static ContentTemplate fieldedBand() {
        final ContentTemplate stored = DAO.getInstance().getTemplate(FIELDED_BAND, Cached.NO).orElse(null);
        if (stored != null) {
            return stored;
        }
        final ContentTemplate band = new ContentTemplate(FIELDED_BAND, 0, "Fielded band", null,
                "<section class=\"band band-{{tone}}\"><p class=\"eyebrow\">{{eyebrow}}</p>"
                        + "<h2>{{container:title}}</h2><div class=\"note\">{{note}}</div>"
                        + "{{children:start}}<div class=\"cell cell-{{tone}}\">{{child}}</div>{{children:end}}"
                        + "<img src=\"{{picture}}\"><a href=\"{{buttonUrl}}\" style=\"margin:{{gap}}\">"
                        + "{{buttonText}}</a></section>",
                List.of(new Placeholder("tone", Placeholder.Type.CHOICE, "Tone", null, false, "dark",
                                List.of("plain", "dark"), null),
                        new Placeholder("eyebrow", Placeholder.Type.TEXT, "Eyebrow", null, true, "An eyebrow"),
                        new Placeholder("note", Placeholder.Type.RICH_TEXT, "Note", null, false),
                        new Placeholder("picture", Placeholder.Type.IMAGE_URL, "Picture", null, false),
                        new Placeholder("buttonUrl", Placeholder.Type.URL, "Button link", null, false),
                        new Placeholder("buttonText", Placeholder.Type.TEXT, "Button", null, false),
                        new Placeholder("gap", Placeholder.Type.TEXT, "Gap", null, false, null, null,
                                Placeholder.FORMAT_CSS_LENGTH)),
                null, null, TemplateKind.CONTAINER, null, null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(band, 5));
        return DAO.getInstance().getTemplate(FIELDED_BAND, Cached.NO).orElseThrow();
    }

    /** A group's own settings: asked for, checked, cleaned, stored and drawn exactly as a section's are. */
    @Test
    public void aGroupsOwnSettingsAreCheckedStoredAndDrawnLikeASections() {
        fieldedBand();
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-fielded-" + UUID.randomUUID();
        final ContentInstance band = content.createContent(page, FIELDED_BAND);
        Assert.assertEquals(content.placeholdersOf(band).stream().map(Placeholder::getName).toList(),
                List.of("tone", "eyebrow", "note", "picture", "buttonUrl", "buttonText", "gap"),
                "the drawer's form is built from these");
        band.setTitle("What & why");
        Assert.assertFalse(content.saveContent(band), "a required setting is required of a group too");
        band.getValues().put("eyebrow", "Join <us>");
        band.getValues().put("tone", "Loud");
        Assert.assertFalse(content.saveContent(band), "not one of the menu's choices");
        band.getValues().put("tone", "dark");
        band.getValues().put("gap", "1px;position:fixed");
        Assert.assertFalse(content.saveContent(band), "not a length");
        band.getValues().put("gap", "");
        band.getValues().put("note", DIRTY);
        band.getValues().put("buttonUrl", "#tickets");
        band.getValues().put("buttonText", "Go");
        Assert.assertFalse(content.wouldRemove(band).isEmpty(), "the drawer says what a save will remove");
        Assert.assertTrue(content.saveContent(band));
        final ContentInstance stored = content.getContent(band.getId());
        Assert.assertFalse(stored.getValues().get("note").contains("script"), "rich text is cleaned on its way in");

        final ContentInstance item = content.createContent(band.getId(), StarterTemplates.TEXT_ONLY_ID);
        item.setTitle("Item");
        item.getValues().put("body", "<p>x</p>");
        Assert.assertTrue(content.saveContent(item));
        final String before = content.childrenBefore(stored);
        Assert.assertTrue(before.startsWith("<section class=\"band band-dark\"><p class=\"eyebrow\">"
                + "Join &lt;us&gt;</p><h2>What &amp; why</h2><div class=\"note\"><p class=\"k\">kept</p>"), before);
        Assert.assertFalse(before.contains("script") || before.contains("onclick"), before);
        Assert.assertEquals(content.childRowBefore(stored, item, 0), "<div class=\"cell cell-dark\">");
        Assert.assertEquals(content.childRowAfter(stored, item, 0), "</div>");
        Assert.assertEquals(content.childrenAfter(stored),
                "<img src=\"\"><a href=\"#tickets\" style=\"margin:\">Go</a></section>",
                "a blank picture and a blank length draw nothing");

        // A copy and an earlier version keep the settings: they are the instance's values, as a section's are.
        final String copyId = content.cloneContent(stored.getId());
        Assert.assertTrue(content.wasCloned(copyId));
        Assert.assertTrue(content.childrenBefore(content.getContent(copyId)).contains("Join &lt;us&gt;"));
        stored.getValues().put("eyebrow", "Changed");
        Assert.assertTrue(content.saveContent(stored));
        Assert.assertTrue(content.childrenBefore(content.getContent(stored.getId())).contains(">Changed<"));
        Assert.assertTrue(content.restoreContent(stored.getId(), 1));
        Assert.assertTrue(content.childrenBefore(content.getContent(stored.getId())).contains("Join &lt;us&gt;"));

        Assert.assertTrue(content.deleteContent(copyId));
        Assert.assertTrue(content.deleteContent(stored.getId()));
    }

    /**
     * Every group stored before groups had settings carries no values, and a row a script wrote may carry no
     * {@code values} at all: both draw with every setting blank, wrapper and row alike, and nothing throws.
     */
    @Test
    public void aGroupStoredWithoutValuesDrawsWithEverySettingBlank() throws Exception {
        fieldedBand();
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance bare = new ContentInstance("cc-bare-band", "cc.page-bare", "Bare", FIELDED_BAND, 1,
                null, null, 0, 1, null, null);
        Assert.assertTrue(content.childrenBefore(bare).startsWith("<section class=\"band band-\">"
                + "<p class=\"eyebrow\"></p><h2>Bare</h2><div class=\"note\"></div>"), content.childrenBefore(bare));
        final ContentInstance read = DAO.getInstance().getMapper().readValue("{\"id\":\"cc-bare-json\","
                + "\"section\":\"cc.page-bare\",\"title\":\"Read\",\"templateId\":\"" + FIELDED_BAND
                + "\",\"templateVersion\":1,\"version\":1}", ContentInstance.class);
        Assert.assertEquals(content.childRowBefore(read, bare, 0), "<div class=\"cell cell-\">");
        Assert.assertEquals(content.childRowAfter(read, bare, 0), "</div>");
        Assert.assertEquals(content.childrenAfter(read),
                "<img src=\"\"><a href=\"\" style=\"margin:\"></a></section>");
    }

    /** The picker's card and the drawer's preview of a group being added: its settings filled like a section's. */
    @Test
    public void aGroupBeingAddedIsPreviewedAroundExampleItemsWithItsSettings() {
        final ContentTemplate template = fieldedBand();
        final ContentCommands content = as(ADMIN, false);
        final String card = content.sampleRender(template);
        Assert.assertTrue(card.startsWith("<section class=\"band band-dark\"><p class=\"eyebrow\">An eyebrow</p>"
                + "<h2>Fielded band</h2><div class=\"note\">Note</div><div class=\"cell cell-dark\">"), card);
        Assert.assertTrue(card.contains("<img src=\"" + StarterTemplates.SAMPLE_PICTURE + "\">"),
                "a picture setting with no sample shows the bundled one: " + card);
        Assert.assertFalse(card.contains("{{"), "no token may leak: " + card);

        final ContentInstance fresh = content.createContent("cc.page-fielded-live-" + UUID.randomUUID(),
                FIELDED_BAND);
        final String untouched = content.liveHtml(fresh, null, null);
        Assert.assertTrue(untouched.contains(">An eyebrow<") && untouched.contains("<h2>Fielded band</h2>"),
                "untouched: each setting's example, and the template's name for a title: " + untouched);
        Assert.assertTrue(untouched.contains("class=\"contentItem\""), "around example items: " + untouched);
        fresh.setTitle("Typed title");
        fresh.getValues().put("buttonText", "Typed");
        final String typed = content.liveHtml(fresh, "eyebrow,buttonText", "");
        Assert.assertTrue(typed.contains("<p class=\"eyebrow\"></p><h2>Typed title</h2>"),
                "touched and blank is blank: " + typed);
        Assert.assertTrue(typed.contains(">Typed</a>"), typed);
        final String plain = content.liveHtml(fresh, "", "1");
        Assert.assertTrue(plain.contains("<section class=\"band band-\"><p class=\"eyebrow\"></p>"),
                "examples hidden: exactly what a save would publish: " + plain);
        Assert.assertTrue(plain.contains("<img src=\"\">") && plain.contains("class=\"contentItem\""),
                "no sample picture, and the example items stay so there is a group to look at: " + plain);
        Assert.assertEquals(fresh.getValues().get("eyebrow"), "", "the working copy is never changed");

        // A group already on the page keeps its own block: its items are components no string can redraw.
        fresh.getValues().put("eyebrow", "Saved");
        Assert.assertTrue(content.saveContent(fresh));
        Assert.assertEquals(content.liveHtml(content.getContent(fresh.getId()), "", null), "");
        Assert.assertTrue(content.deleteContent(fresh.getId()));
    }

    /**
     * A shared group may name an item template that belongs to ONE organization: site staff are offered every
     * template for an allow-list, and an allowed template can be re-scoped later. Its body is that organization's
     * own markup, so neither the picker's card nor the drawer's preview may draw it on any other site, where the
     * Add dialog would never offer it.
     */
    @Test
    public void aGroupsExampleItemsComeOnlyFromTemplatesTheSiteMayUse() {
        final ContentCommands content = as(ADMIN, false);
        final ContentTemplate theirs = new ContentTemplate("cc-acme-card", 0, "Acme card", null,
                "<p class=\"acme-only-card\">{{msg}}</p>",
                List.of(new Placeholder("msg", Placeholder.Type.TEXT, "Msg", null, false)), null, null);
        theirs.setOrgId(FakeData.ACME_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveTemplate(theirs, 5));
        final String body = "<ul class=\"cc-mixed\">{{children:start}}<li>{{child}}</li>{{children:end}}</ul>";
        Assert.assertTrue(DAO.getInstance().saveTemplate(new ContentTemplate("cc-mixed-group", 0, "Mixed group",
                null, body, List.of(), null, null, TemplateKind.CONTAINER,
                List.of(theirs.getId(), "cc-test-tpl"), null, null), 5));
        final ContentTemplate group = starter("cc-mixed-group");
        final ContentInstance fresh = content.createContent("cc.page-mixed-" + UUID.randomUUID(), group.getId());

        // Another organization's site, and the shared site (no request bound): the next template they may use.
        final String marker = "class=\"acme-only-card\"";
        for (final String html : List.of(onSite(siteOf(FakeData.CFPW_ORG_ID), () -> content.sampleRender(group)),
                onSite(siteOf(FakeData.CFPW_ORG_ID), () -> content.liveHtml(fresh, "", null)),
                content.sampleRender(group), content.liveHtml(fresh, "", null))) {
            Assert.assertFalse(html.contains(marker), "another organization's body: " + html);
            Assert.assertEquals(count(html, "<li><div class=\"contentItem\"><div><p>Msg</p>"), 3,
                    "drawn, and around the allowed template instead: " + html);
        }
        // The owning organization's own site is offered the template, so its samples are built on it.
        for (final String html : List.of(onSite(siteOf(FakeData.ACME_ORG_ID), () -> content.sampleRender(group)),
                onSite(siteOf(FakeData.ACME_ORG_ID), () -> content.liveHtml(fresh, "", null)))) {
            Assert.assertEquals(count(html, marker), 3, "its own site still shows its own: " + html);
        }

        // Nothing else admitted: the empty group, never the organization's body for want of another.
        final ContentTemplate only = new ContentTemplate("cc-only-theirs", 1, "Only theirs", null, body, List.of(),
                null, null, TemplateKind.CONTAINER, List.of(theirs.getId()), null, null);
        final Map<String, ContentTemplate> known = Map.of(theirs.getId(), starter(theirs.getId()));
        Assert.assertEquals(content.sampleRenderContainer(only, known),
                "<h3 class=\"contentTitle\">Only theirs</h3><ul class=\"cc-mixed\"></ul>");
        final String onTheirOwnSite = onSite(siteOf(FakeData.ACME_ORG_ID),
                () -> content.sampleRenderContainer(only, known));
        Assert.assertEquals(count(onTheirOwnSite, marker), 3);
    }

    @Test
    public void aNewLiveSectionBorrowsTheSitesRealValuesForChoicesNotMadeYet() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance person = content.createContent(FakeData.PAGE_KEY, StarterTemplates.PERSON_ID);
        Assert.assertEquals(content.liveHtml(person, "", null), "", "a live section renders through its fragment");

        final ContentInstance live = content.liveInstance(person, "", null);
        Assert.assertNotSame(live, person, "a transient copy");
        Assert.assertEquals(live.getValues().get("personId"), ADMIN.getValue(), "the signed-in person's own card");
        Assert.assertFalse(live.getTitle().isBlank(), "and a title to show");
        Assert.assertTrue(person.getValues().get("personId").isBlank(), "the working copy keeps what was typed");

        Assert.assertTrue(content.liveInstance(person, "personId", null).getValues().get("personId").isBlank(),
                "a choice the author touched, even cleared, is theirs");
        Assert.assertSame(content.liveInstance(person, "", "1"), person, "examples hidden");
        person.setTitle("Our director");
        Assert.assertEquals(content.liveInstance(person, "", null).getTitle(), "Our director");

        // Nobody signed in has no card of their own, so there is nothing real to borrow.
        final ContentCommands anonymous = as(null, true);
        final ContentInstance theirs = anonymous.createContent(FakeData.PAGE_KEY, StarterTemplates.PERSON_ID);
        Assert.assertSame(anonymous.liveInstance(theirs, "", null), theirs);
    }

    @Test
    public void theTitleOfAPlainSectionOnAPageShowsNowhere() {
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-title-" + UUID.randomUUID();
        Assert.assertTrue(content.isTitleUnseen(content.createContent(page, "cc-test-tpl"), page));
        Assert.assertFalse(content.isTitleUnseen(content.createContent(page, StarterTemplates.CONTAINER_ID), page),
                "a group shows its title");
        Assert.assertFalse(content.isTitleUnseen(content.createContent(page, StarterTemplates.PERSON_ID), page),
                "a live type titles itself");
        Assert.assertFalse(content.isTitleUnseen(content.createContent("some-group", "cc-test-tpl"), page),
                "a group's row shows its item's title");
        Assert.assertFalse(content.isTitleUnseen(null, page));

        // A trip page lists its titled sections in its strip of section links, so there the title is seen, unless the
        // section is left out of those links; only a trip page's own sections are offered that choice.
        final String tripPage = OrgPageBootstrap.tripPageKey(UUID.randomUUID().toString());
        final ContentInstance listed = content.createContent(tripPage, "cc-test-tpl");
        Assert.assertFalse(content.isTitleUnseen(listed, tripPage));
        Assert.assertTrue(content.offersLinksChoice(listed, tripPage));
        listed.setShownInLinks(false);
        Assert.assertTrue(content.isTitleUnseen(listed, tripPage), "left out of the links, the title shows nowhere");
        Assert.assertFalse(content.offersLinksChoice(content.createContent(page, "cc-test-tpl"), page),
                "a page with no section links");
        Assert.assertFalse(content.offersLinksChoice(content.createContent("some-group", "cc-test-tpl"), tripPage),
                "a group's item has no link of its own");
        Assert.assertFalse(content.offersLinksChoice(null, tripPage));
        Assert.assertFalse(content.offersLinksChoice(listed, null));

        // The drawer's heading says what is happening: adding or editing, a section or a group's item.
        final ContentInstance stored = added(content, page, "Kept", null);
        Assert.assertEquals(content.drawerTitle(null, page, page), "Add a section", "the picker step");
        Assert.assertEquals(content.drawerTitle(content.createContent(page, "cc-test-tpl"), page, page),
                "Add a section");
        Assert.assertEquals(content.drawerTitle(content.getContent(stored.getId()), page, page), "Edit section");
        Assert.assertEquals(content.drawerTitle(null, "some-group", page), "Add an item");
        Assert.assertEquals(content.drawerTitle(content.getContent(stored.getId()), "some-group", page), "Edit item");
        Assert.assertEquals(content.drawerTitle(null, null, page), "Add a section");
        Assert.assertFalse(content.isTitleUnseen(content.createContent(page, "cc-test-tpl"), null));
    }

    @Test
    public void theInsertPointIsNamedAndMovesOneSectionAtATime() {
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-where-" + UUID.randomUUID();
        final String first = added(content, page, "First <b>one</b>", null).getId();
        final String second = added(content, page, "Second", null).getId();

        Assert.assertEquals(content.insertLabel(page, page, second), "Adding above \u201cSecond\u201d");
        Assert.assertEquals(content.insertLabel(page, page, first), "Adding above \u201cFirst one\u201d",
                "a title's markup is not part of its name");
        Assert.assertEquals(content.insertLabel(page, page, ""), "Adding at the end of the page");
        Assert.assertEquals(content.insertLabel(page, page, null), "Adding at the end of the page");
        Assert.assertEquals(content.insertLabel(page, page, "no-such-section"), "Adding at the end of the page");
        Assert.assertEquals(content.insertLabel(second, page, null), "Adding to \u201cSecond\u201d", "inside a group");
        Assert.assertEquals(content.insertLabel("no-such-group", page, null), "Adding to this group");
        Assert.assertEquals(content.insertLabel(null, page, null), "");
        Assert.assertEquals(content.insertLabel(" ", page, null), "");

        final ContentInstance untitled = content.createContent(page, StarterTemplates.CONTAINER_ID);
        Assert.assertTrue(content.saveContent(untitled));
        Assert.assertEquals(content.insertLabel(page, page, untitled.getId()), "Adding above \u201cContainer\u201d",
                "an untitled section is named by its template");

        Assert.assertEquals(content.moveInsertPoint(page, "", true), untitled.getId(), "up from the end");
        Assert.assertEquals(content.moveInsertPoint(page, untitled.getId(), true), second);
        Assert.assertEquals(content.moveInsertPoint(page, second, true), first);
        Assert.assertEquals(content.moveInsertPoint(page, first, true), first, "the top is the top");
        Assert.assertEquals(content.moveInsertPoint(page, first, false), second);
        Assert.assertEquals(content.moveInsertPoint(page, untitled.getId(), false), "", "down from the last: the end");
        Assert.assertEquals(content.moveInsertPoint(page, null, false), "", "the end is the end");
        Assert.assertEquals(content.moveInsertPoint(page, "no-such-section", true), untitled.getId());
    }

    private static ContentInstance added(final ContentCommands content, final String page, final String title,
            final String beforeId) {
        final ContentInstance instance = content.createContent(page, "cc-test-tpl");
        instance.setTitle(title);
        instance.getValues().put("msg", title);
        Assert.assertTrue(content.saveNewContentAt(instance, beforeId), title);
        return instance;
    }

    @Test
    public void anItemAddedInsideAGroupLandsOnTheGroup() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance child = content.createContent("events", StarterTemplates.TEXT_ONLY_ID);
        Assert.assertEquals(content.landingAnchor(child, FakeData.PAGE_KEY), "events");
        Assert.assertEquals(content.landingAnchor(null, FakeData.PAGE_KEY), "");
        Assert.assertEquals(content.landingAnchor(child, null), "");
        child.setSection(null);
        Assert.assertEquals(content.landingAnchor(child, FakeData.PAGE_KEY), "");
    }

    @Test
    public void aLivePreviewShowsTheSitesOwnDataOrNothing() {
        final ContentCommands content = as(ADMIN, false);
        final ContentInstance file = content.previewInstance(FakeData.PAGE_KEY, StarterTemplates.FILE_ID);
        Assert.assertNotNull(file, "the seeded library has a visible document");
        Assert.assertFalse(file.getValues().get("mediaId").isBlank());
        Assert.assertEquals(file.getSection(), FakeData.PAGE_KEY);
        Assert.assertEquals(file.getVersion(), 0, "transient: never saved");
        Assert.assertTrue(DAO.getInstance().getContent(file.getId(), Cached.NO).isEmpty());

        final ContentInstance person = content.previewInstance(FakeData.PAGE_KEY, StarterTemplates.PERSON_ID);
        Assert.assertEquals(person.getValues().get("personId"), ADMIN.getValue(), "the signed-in person's own card");
        Assert.assertNotNull(content.previewInstance(FakeData.PAGE_KEY, StarterTemplates.PILGRIMAGES_ID)
                .getValues().get("language"), "the seeded site lists public trips");

        Assert.assertNull(content.previewInstance(FakeData.PAGE_KEY, StarterTemplates.TEXT_ONLY_ID),
                "a section template's preview is its sample render");
        Assert.assertNull(content.previewInstance(FakeData.PAGE_KEY, "no-such-template"));
        Assert.assertNull(content.previewInstance(" ", StarterTemplates.FILE_ID));
        Assert.assertNull(content.previewInstance(FakeData.PAGE_KEY, null));
        Assert.assertNull(as(NOBODY, false).previewInstance(FakeData.PAGE_KEY, StarterTemplates.FILE_ID),
                "only someone who may edit the section previews into it");
        Assert.assertNull(as(null, true).previewInstance(FakeData.PAGE_KEY, StarterTemplates.PERSON_ID),
                "nobody is signed in, so there is no card of their own to show");

        // Another organization's template is not this site's to preview; an unregistered type has no values.
        final ContentTemplate foreign = new ContentTemplate("cc-foreign-file", 0, "Foreign file", null, "", List.of(),
                null, null, TemplateKind.PROGRAMMATIC, null, null, StarterTemplates.FILE_ID);
        foreign.setOrgId(FakeData.ACME_ORG_ID);
        Assert.assertTrue(DAO.getInstance().saveTemplate(foreign, 5));
        Assert.assertNull(content.previewInstance(FakeData.PAGE_KEY, foreign.getId()));
        final ContentTemplate retired = new ContentTemplate("cc-retired-type", 0, "Retired", null, "", List.of(),
                null, null, TemplateKind.PROGRAMMATIC, null, null, "no-such-type");
        Assert.assertTrue(DAO.getInstance().saveTemplate(retired, 5));
        Assert.assertNull(content.previewInstance(FakeData.PAGE_KEY, retired.getId()));
    }

    @Test
    public void aBlankRequiredPromptIsRefusedOnSave() {
        final ContentCommands content = as(Person.Id.newInstance(), true);
        final ContentInstance blank = content.createContent(FakeData.PAGE_KEY, "cc-test-tpl");
        blank.getValues().put("msg", " ");
        Assert.assertFalse(content.saveContent(blank), "a required plain-text prompt left blank");
        blank.getValues().put("msg", "Something");
        Assert.assertTrue(content.saveContent(blank), "a filled prompt saves, with no title at all");
    }

    /** Owner, 2026-11-25: a rich-text prompt is never required, whatever its template says. */
    @Test
    public void aRichTextPromptIsNeverRequired() {
        final ContentCommands content = as(Person.Id.newInstance(), true);
        final ContentTemplate strict = new ContentTemplate("cc-strict-rich", 0, "Strict rich", null,
                "<div>{{body}}</div>",
                List.of(new Placeholder("body", Placeholder.Type.RICH_TEXT, "Content", null, true)), null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(strict, 5));
        final ContentInstance blank = content.createContent(FakeData.PAGE_KEY, "cc-strict-rich");
        blank.getValues().put("body", "<p><br></p>");
        Assert.assertTrue(content.saveContent(blank), "an empty Content saves");
        Assert.assertTrue(content.saveContent(withBody(content, "")), "nothing typed");
        Assert.assertFalse(content.isRequired(strict.getPlaceholders().get(0)));
        Assert.assertTrue(content.isRequired(new Placeholder("u", Placeholder.Type.VIDEO_URL, "U", null, true)));
        Assert.assertFalse(content.isRequired(new Placeholder("t", Placeholder.Type.TEXT, "T", null, false)));
        Assert.assertFalse(content.isRequired(null));
    }

    private static final String SHAPES_TPL = "cc-shapes-tpl";

    /**
     * A template with a menu (tone) and a length (height), the two value shapes of 2026-11-25. Saved once per suite:
     * a second version-0 save of the same id is refused.
     */
    private static void shapesTemplate() {
        if (DAO.getInstance().getTemplate(SHAPES_TPL, Cached.NO).isPresent()) {
            return;
        }
        final ContentTemplate tpl = new ContentTemplate(SHAPES_TPL, 0, "Shapes", null,
                "<div class=\"band-{{tone}}\" style=\"height:{{height}}\">{{text}}</div>",
                List.of(new Placeholder("tone", Placeholder.Type.CHOICE, "Tone", null, false, null,
                                List.of("plain", "dark"), null),
                        new Placeholder("height", Placeholder.Type.TEXT, "Height", null, false, null, null,
                                Placeholder.FORMAT_CSS_LENGTH),
                        new Placeholder("text", Placeholder.Type.TEXT, "Text", null, false)), null, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(tpl, 5));
    }

    @Test
    public void aMenuValueMustBeAChoiceAndALengthALengthButOnlyWhenChanged() {
        shapesTemplate();
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-shapes-" + UUID.randomUUID();
        final ContentInstance item = content.createContent(page, SHAPES_TPL);
        item.getValues().put("tone", "Dark");
        Assert.assertFalse(content.saveContent(item), "not one of the choices");
        item.getValues().put("tone", "dark");
        item.getValues().put("height", "1px;position:fixed");
        Assert.assertFalse(content.saveContent(item), "not a length");
        item.getValues().put("height", "2.5em");
        Assert.assertTrue(content.saveContent(item));
        Assert.assertEquals(content.getChoices(item, "tone").stream()
                .map(choice -> choice.value()).toList(), List.of("plain", "dark"));
        Assert.assertEquals(content.unlistedChoices(item), List.of());

        // A value typed by hand before the prompt became a menu: stored as it is, it keeps saving and is offered.
        final ContentInstance stored = DAO.getInstance().getContentRecord(item.getId(), Cached.NO).orElseThrow()
                .getCurrent();
        stored.getValues().put("tone", "Dark");
        Assert.assertTrue(DAO.getInstance().saveContent(stored, 5), "as an older row would hold it");
        final ContentInstance reopened = content.getContent(item.getId());
        reopened.getValues().put("text", "edited");
        Assert.assertTrue(content.saveContent(reopened), "an unchanged unlisted value saves");
        Assert.assertEquals(content.getChoices(reopened, "tone").get(2).value(), "Dark");
        Assert.assertEquals(content.getChoices(reopened, "tone").get(2).label(), "Dark (not one of the choices)");
        Assert.assertEquals(content.unlistedChoices(reopened), List.of("Tone: Dark"));
        reopened.getValues().put("tone", "Darker");
        Assert.assertFalse(content.saveContent(reopened), "changing it to another unlisted value is refused");

        Assert.assertEquals(content.getChoices(reopened, "text"), List.of(), "a plain prompt has no menu");
        Assert.assertEquals(content.getChoices(null, "tone"), List.of());
        Assert.assertEquals(content.unlistedChoices(null), List.of());
    }

    @Test
    public void theDrawerNamesTheTemplateAndAnUntitledSectionIsNamedByIt() {
        shapesTemplate();
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-named-" + UUID.randomUUID();
        final ContentInstance item = content.createContent(page, SHAPES_TPL);
        Assert.assertEquals(content.templateName(item), "Shapes");
        Assert.assertEquals(content.templateIdOf(item), SHAPES_TPL);
        Assert.assertEquals(content.templateName(null), "");
        Assert.assertEquals(content.templateIdOf(null), "");
        item.getValues().put("text", "<b>one</b> two three four five six seven eight");
        Assert.assertTrue(content.saveContent(item));
        Assert.assertEquals(content.titleOf(item.getId()), "Shapes: \"one two three four five six...\"");
        final ContentInstance shortOne = content.createContent(page, SHAPES_TPL);
        shortOne.getValues().put("text", "Hello   world");
        Assert.assertTrue(content.saveContent(shortOne));
        Assert.assertEquals(content.titleOf(shortOne.getId()), "Shapes: \"Hello world\"");
        Assert.assertEquals(content.insertLabel(page, page, shortOne.getId()),
                "Adding above \u201cShapes: \"Hello world\"\u201d");
        final ContentInstance wordless = content.createContent(page, SHAPES_TPL);
        Assert.assertTrue(content.saveContent(wordless));
        Assert.assertEquals(content.titleOf(wordless.getId()), "Shapes", "no words: the template's name");

        // A trip page lists its sections by title, so a title there is never "unseen".
        final String tripPage = "page:trip:" + UUID.randomUUID() + ":home";
        Assert.assertFalse(content.isTitleUnseen(content.createContent(tripPage, "cc-test-tpl"), tripPage));
    }

    @Test
    public void aCloneIsSavedRightAfterItsOriginalWithItsItems() {
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-clone-" + UUID.randomUUID();
        final String a = added(content, page, "A", null).getId();
        final String b = added(content, page, "B", null).getId();
        final ContentInstance group = content.createContent(page, StarterTemplates.CONTAINER_ID);
        group.setTitle("Group");
        Assert.assertTrue(content.saveContent(group));
        final ContentInstance item = content.createContent(group.getId(), "cc-test-tpl");
        item.setTitle("Inside");
        item.getValues().put("msg", "inside");
        Assert.assertTrue(content.saveContent(item));

        final String copyOfA = content.cloneContent(a);
        Assert.assertTrue(content.wasCloned(copyOfA));
        Assert.assertEquals(content.idsFor(page, true), List.of(a, copyOfA, b, group.getId()), "right after A");
        Assert.assertEquals(content.getContent(copyOfA).getValues().get("msg"), "A");
        Assert.assertEquals(content.getContent(copyOfA).getTitle(), "A");
        Assert.assertEquals(content.cloneLanding(copyOfA, a, page), copyOfA);

        final String copyOfGroup = content.cloneContent(group.getId());
        Assert.assertEquals(content.idsFor(page, true).get(4), copyOfGroup, "the last section's copy is last");
        final List<String> copiedItems = content.idsFor(copyOfGroup, true);
        Assert.assertEquals(copiedItems.size(), 1, "the group's item came along");
        Assert.assertNotEquals(copiedItems.get(0), item.getId());
        Assert.assertEquals(content.getContent(copiedItems.get(0)).getTitle(), "Inside");

        final String copyOfItem = content.cloneContent(item.getId());
        Assert.assertEquals(content.idsFor(group.getId(), true), List.of(item.getId(), copyOfItem));
        Assert.assertEquals(content.cloneLanding(copyOfItem, item.getId(), page), group.getId(),
                "an item lands on its group");

        Assert.assertFalse(content.wasCloned(content.cloneContent("no-such-item")));
        Assert.assertFalse(content.wasCloned(content.cloneContent(null)));
        Assert.assertFalse(content.wasCloned(as(NOBODY, false).cloneContent(a)), "no edit rights");
        Assert.assertEquals(content.cloneLanding("", a, page), "");
        Assert.assertEquals(content.cloneLanding(copyOfA, "no-such-item", page), "");
        Assert.assertEquals(content.cloneLanding(copyOfA, a, null), "");
        Assert.assertEquals(content.cloneLanding(copyOfA, null, page), "");

        // The buttons' one call: a section lands on its copy, an item on its group, a refusal nowhere.
        final String landedA = content.cloneAndLand(a, page);
        Assert.assertTrue(content.wasCloned(landedA));
        Assert.assertNotEquals(landedA, a, "the copy, not the original");
        Assert.assertEquals(content.cloneAndLand(item.getId(), page), group.getId());
        Assert.assertNotEquals(content.cloneAndLand(a, null), "", "copied, though its landing cannot be told");
        Assert.assertEquals(content.cloneAndLand("no-such-item", page), "");
    }

    /** A trip's pictures and facts read the trip a page is about: offered on a trip's own page and nowhere else. */
    @Test
    public void theTripPagesOwnTypesAreOfferedOnATripPageOnly() {
        for (final String typeId : List.of("trip-pictures", "trip-details")) {
            if (DAO.getInstance().getTemplate(typeId, Cached.NO).isEmpty()) {
                Assert.assertTrue(DAO.getInstance().saveTemplate(new ContentTemplate(typeId, 0, typeId, null, "",
                        ProgrammaticTypes.byId(typeId).orElseThrow().getProperties(), null, null,
                        TemplateKind.PROGRAMMATIC, null, null, typeId), 5));
            }
        }
        final ContentCommands content = as(ADMIN, true);
        final String tripPage = "page:trip:" + UUID.randomUUID() + ":home";
        Assert.assertTrue(ids(content.getTemplateChoicesFor(tripPage)).containsAll(
                List.of("trip-pictures", "trip-details")), "on a trip's page");
        Assert.assertFalse(ids(content.getTemplateChoicesFor("cc.page-not-a-trip")).contains("trip-pictures"),
                "not on any other page");
        final ContentInstance group = content.createContent(tripPage, StarterTemplates.CONTAINER_ID);
        Assert.assertTrue(content.saveContent(group));
        Assert.assertTrue(ids(content.getTemplateChoicesFor(group.getId())).contains("trip-details"),
                "inside a group on a trip's page");
        final ContentInstance elsewhere = content.createContent("cc.page-not-a-trip", StarterTemplates.CONTAINER_ID);
        Assert.assertTrue(content.saveContent(elsewhere));
        Assert.assertFalse(ids(content.getTemplateChoicesFor(elsewhere.getId())).contains("trip-details"),
                "and not inside a group anywhere else");
    }

    @Test
    public void aFullGroupRefusesACloneAndASeededPlaceholderCopyStaysHidden() {
        final ContentCommands content = as(ADMIN, false);
        final String page = "cc.page-clone-full-" + UUID.randomUUID();
        final ContentTemplate pair = new ContentTemplate("cc-pair", 0, "Pair", null, "<li>{{child}}</li>",
                List.of(), null, null, TemplateKind.CONTAINER, null, 2, null);
        Assert.assertTrue(DAO.getInstance().saveTemplate(pair, 5));
        final ContentInstance group = content.createContent(page, "cc-pair");
        Assert.assertTrue(content.saveContent(group));
        final String first = added(content, group.getId(), "One", null).getId();
        added(content, group.getId(), "Two", null);
        Assert.assertFalse(content.wasCloned(content.cloneContent(first)), "the group holds two at most");
        Assert.assertEquals(content.idsFor(group.getId(), true).size(), 2);

        // A seeded placeholder (blank required prompt, the seed's passed date): copied as it is, still hidden.
        final LocalDateTime seeded = LocalDateTime.now().minusDays(1).withNano(0);
        final ContentInstance seed = new ContentInstance(UUID.randomUUID().toString(), page, "Video",
                StarterTemplates.YOUTUBE_VIDEO_ID, starter(StarterTemplates.YOUTUBE_VIDEO_ID).getVersion(),
                new HashMap<>(Map.of("videoUrl", "", "caption", "")), seeded, 5, 0, null,
                OrgPageBootstrap.SEED_AUTHOR);
        Assert.assertTrue(DAO.getInstance().saveContent(seed, 5));
        final String copy = content.cloneContent(seed.getId());
        Assert.assertTrue(content.wasCloned(copy), "required prompts are not asked again");
        final ContentInstance stored = DAO.getInstance().getContentRecord(copy, Cached.NO).orElseThrow().getCurrent();
        Assert.assertEquals(stored.getModifiedBy(), OrgPageBootstrap.SEED_AUTHOR);
        Assert.assertEquals(stored.getEventDate(), seeded);
        Assert.assertTrue(OrgPageBootstrap.isSeededPlaceholder(stored));
    }

    /**
     * A group's editor privileges are a site admin's grant (guardContainerConfig): a trip manager, or the global
     * contentAdmin, may clone the group, but the copy carries no editors; a site admin's clone keeps them.
     */
    @Test
    public void aClonedGroupKeepsItsEditorsOnlyWhenASiteAdminClonesIt() {
        final String tripId = UUID.randomUUID().toString();
        final Person.Id manager = Person.Id.from("clone-grant-manager");
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.TRIP_MGR, "clone grant mgr", tripId,
                List.of(manager)));
        final String page = OrgPageBootstrap.tripPageKey(tripId);
        final ContentCommands admin = as(ADMIN, true);
        final ContentInstance group = admin.createContent(page, StarterTemplates.CONTAINER_ID);
        group.setTitle("Speakers");
        group.setEditorPrivileges(new ArrayList<>(List.of(EVENTS_EDITORS)));
        Assert.assertTrue(admin.saveContent(group));
        Assert.assertEquals(admin.getContent(group.getId()).getEditorPrivileges(),
                List.of(EVENTS_EDITORS), "a site admin sets them");

        final String byContentAdmin = as(ADMIN, false).cloneContent(group.getId());
        Assert.assertTrue(admin.wasCloned(byContentAdmin), "the global contentAdmin may clone the section");
        final List<String> dropped = admin.getContent(byContentAdmin).getEditorPrivileges();
        Assert.assertTrue(dropped == null || dropped.isEmpty(), "but not keep its editors: " + dropped);

        final String byManager = as(manager, false).cloneContent(group.getId());
        Assert.assertTrue(admin.wasCloned(byManager), "a trip manager may clone the section");
        final List<String> carried = admin.getContent(byManager).getEditorPrivileges();
        Assert.assertTrue(carried == null || carried.isEmpty(), "but its editors are not theirs to grant: " + carried);

        final String byAdmin = admin.cloneContent(group.getId());
        Assert.assertEquals(admin.getContent(byAdmin).getEditorPrivileges(), List.of(EVENTS_EDITORS),
                "a site admin's clone keeps them");
    }

    /**
     * A language version of the SAME page keeps a group's editors whoever starts it (copyPage, keepGrants): they
     * already edit that page, so a trip manager's Spanish version must not lose the volunteers' grant.
     */
    @Test
    public void aLanguageVersionKeepsItsGroupsEditorsForATripManager() {
        final String tripId = UUID.randomUUID().toString();
        final Person.Id manager = Person.Id.from("version-grant-manager");
        priv.savePrivilege(priv.createPrivilege(PrivilegeCommands.TRIP_MGR, "version grant mgr", tripId,
                List.of(manager)));
        final String page = OrgPageBootstrap.tripPageKey(tripId);
        final ContentCommands admin = as(ADMIN, true);
        final ContentInstance group = admin.createContent(page, StarterTemplates.CONTAINER_ID);
        group.setTitle("Speakers");
        group.setEditorPrivileges(new ArrayList<>(List.of(EVENTS_EDITORS)));
        Assert.assertTrue(admin.saveContent(group));

        final String spanish = page + "@es";
        Assert.assertTrue(as(manager, false).copyPage(page, spanish), "a trip manager starts the Spanish version");
        final List<ContentInstance> copied = admin.getAllForSection(spanish);
        Assert.assertEquals(copied.size(), 1);
        Assert.assertEquals(copied.get(0).getEditorPrivileges(), List.of(EVENTS_EDITORS),
                "the version keeps the group's editors");
    }

    /** A section left out of a trip page's links stays out in its Clone and in a language version of the page. */
    @Test
    public void aCloneAndALanguageVersionKeepTheSectionLinksChoice() {
        final String page = OrgPageBootstrap.tripPageKey(UUID.randomUUID().toString());
        final ContentCommands admin = as(ADMIN, false);
        final ContentInstance left = admin.createContent(page, StarterTemplates.TEXT_ONLY_ID);
        left.setTitle("Left out");
        left.getValues().put("body", "<p>left out</p>");
        left.setShownInLinks(false);
        Assert.assertTrue(admin.saveContent(left));

        final String copy = admin.cloneContent(left.getId());
        Assert.assertEquals(admin.getContent(copy).getInLinks(), Boolean.FALSE, "the Clone keeps the choice");
        final String spanish = page + "@es";
        Assert.assertTrue(admin.copyPage(page, spanish));
        Assert.assertTrue(admin.getAllForSection(spanish).stream()
                .allMatch(row -> Boolean.FALSE.equals(row.getInLinks())), "the version keeps it too");
    }

    private static ContentInstance withBody(final ContentCommands content, final String body) {
        final ContentInstance instance = content.createContent(FakeData.PAGE_KEY, StarterTemplates.TEXT_ONLY_ID);
        instance.setTitle("Body " + body.length());
        instance.getValues().put("body", body);
        return instance;
    }
}
