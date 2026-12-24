package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.paulsens.trip.action.BudgetViews.Choice;
import org.paulsens.trip.action.BudgetViews.LineForm;
import org.paulsens.trip.action.ExpenseViews.ExpenseForm;
import org.paulsens.trip.action.ExpenseViews.ExpenseRow;
import org.paulsens.trip.action.SpendCategoryCommands.ListForm;
import org.paulsens.trip.action.SpendCategoryCommands.Row;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.BudgetLine;
import org.paulsens.trip.model.ExpenseLine;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.SpendCategories;
import org.paulsens.trip.model.SpendCategory;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripBudget;
import org.paulsens.trip.model.TripExpenseReport;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.ExpenseCommandsTest.line;
import static org.paulsens.trip.action.TestCallers.grant;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * {@link SpendCategoryCommands}: who may edit an organization's spending categories, the editor's form and its
 * refusals, and what an edited list does to the budget's and the expense report's menus, rows and saves. Each
 * test works on its own organization, since the list is the organization's.
 */
public class SpendCategoryCommandsTest {

    private final SpendCategoryCommands admin = new SpendCategoryCommands(TestCallers::siteAdmin);
    private final ExpenseCommands expenses = new ExpenseCommands(TestCallers::siteAdmin);
    private final BudgetCommands budget = new BudgetCommands(TestCallers::siteAdmin);

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ fixtures

    private static SpendCategoryCommands as(final Person.Id who) {
        return new SpendCategoryCommands(() -> TestCallers.person(who));
    }

    /** A trip of a new organization, which starts with Airfare, Lodging, Leader (Split, on Airfare) and Misc. */
    private static Trip newOrgTrip() {
        return TenancyFixtures.tripOwnedBy(TenancyFixtures.org("Categories"));
    }

    private static Row rowOf(final ListForm form, final String id) {
        return form.getRows().stream().filter(row -> row.getId().equals(id)).findFirst().orElseThrow();
    }

    /** Opens the editor as a site admin, changes it, and saves it. */
    private void edit(final String tripId, final Consumer<ListForm> change) {
        final ListForm form = admin.editForm(tripId, null);
        change.accept(form);
        assertTrue(admin.save(tripId, form), form.getProblem());
    }

    /** Adds a category that is not Split and answers its id. */
    private String addCategory(final String tripId, final String name, final String code) {
        final ListForm form = admin.editForm(tripId, null);
        final Row row = added(form, name);
        row.setCode(code);
        assertTrue(admin.save(tripId, form), form.getProblem());
        return row.getId();
    }

    /** Adds a category in the editor and names it, as Add category, typing and Add do. */
    private Row added(final ListForm form, final String name) {
        admin.add(form);
        form.setNameTry(name);
        assertTrue(admin.applyRename(form), form.getProblem());
        return form.getSelected();
    }

    /** Renames a category in the editor, as clicking its name, typing and Rename do. */
    private boolean rename(final ListForm form, final String id, final String name) {
        admin.select(form, id);
        admin.startRename(form);
        form.setNameTry(name);
        return admin.applyRename(form);
    }

    private static void codeLeaderAndAirfare(final ListForm form) {
        rowOf(form, SpendCategories.LEADER).setCode("LDR");
        rowOf(form, SpendCategories.AIRFARE).setCode("AIR");
    }

    private static List<String> ids(final List<Choice> choices) {
        return choices.stream().map(Choice::getId).toList();
    }

    private static Choice choice(final List<Choice> choices, final String id) {
        return choices.stream().filter(c -> c.getId().equals(id)).findFirst().orElseThrow();
    }

    private ExpenseLine storedLine(final String tripId, final String description) {
        return DAO.getInstance().getTripExpenseReport(tripId, Cached.NO).orElseThrow().getLines().stream()
                .filter(l -> description.equals(l.getDescription())).findFirst().orElseThrow();
    }

    private ExpenseRow row(final String tripId, final String description) {
        return expenses.reportPage(tripId).getLineRows().stream()
                .filter(r -> description.equals(r.getDescription())).findFirst().orElseThrow();
    }

    private static ListForm formOf(final Row... rows) {
        final ListForm form = new ListForm();
        form.setRows(new ArrayList<>(List.of(rows)));
        return form;
    }

    private static Row cat(final String id, final String name) {
        final Row row = new Row();
        row.setId(id);
        row.setName(name);
        return row;
    }

    private static Row splitRow(final String id, final String name, final String own) {
        final Row row = cat(id, name);
        row.setTwoPart(true);
        row.setOwnPartId(own);
        return row;
    }

    private static LineForm budgetLine(final String kind, final String category, final String name,
            final Double amount) {
        final LineForm form = new LineForm();
        form.setKind(kind);
        form.setCategory(category);
        form.setName(name);
        form.setAmount(amount);
        return form;
    }

    private BudgetLine storedBudgetLine(final String tripId, final String lineId) {
        return DAO.getInstance().getTripBudget(tripId, Cached.NO).orElseThrow().line(lineId);
    }

    private static String problemOf(final ListForm form) {
        return SpendCategoryCommands.problemOf(form, new ArrayList<>());
    }

    // ------------------------------------------------------------------ who may edit

    @Test
    public void financeAdminsAndOrgAdminsEditTheListAndNobodyElse() {
        final Organization org = TenancyFixtures.org("Gate");
        final String id = TenancyFixtures.tripOwnedBy(org).getId();
        assertTrue(admin.canEdit(id), "a site admin");
        assertTrue(as(grant(PrivilegeCommands.TRIP_FIN_ADMIN, id)).canEdit(id), "who records the trip's payments");
        final SpendCategoryCommands manager = as(grant(PrivilegeCommands.TRIP_MGR, id));
        assertFalse(manager.canEdit(id), "a trip manager, who may edit the budget, records no payment");
        assertNull(manager.editForm(id, null));
        final ListForm form = admin.editForm(id, null);
        assertFalse(manager.save(id, form));
        assertEquals(form.getProblem(), Text.get("feedback.spendCategories.notAllowed"));
        assertFalse(as(grant(PrivilegeCommands.TRIP_FIN_VIEW, id)).canEdit(id), "a viewer edits nothing");
        assertFalse(as(grant(PrivilegeCommands.TRIP_FIN_ADMIN, UUID.randomUUID().toString())).canEdit(id),
                "another trip's finance admin");
        assertFalse(as(Person.Id.newInstance()).canEdit(id), "a stranger");

        // An org admin who also reads the org's finances (one who does not: anOrgAdminWithNoFinanceGrantSeesNoEditor).
        final Person orgAdmin = TenancyFixtures.savedPerson("CatAdmin");
        TenancyFixtures.makeOrgAdmin(org, orgAdmin);
        final PrivilegeCommands privileges = new PrivilegeCommands();
        assertTrue(privileges.savePrivilege(privileges.getOrCreate(PrivilegeCommands.VIEW_FINANCES,
                org.getId().getValue(), PrivilegeCommands.VIEW_FINANCES).withNewPerson(orgAdmin.getId())));
        final SpendCategoryCommands orgAdmins = new SpendCategoryCommands(() -> TenancyFixtures.callerFor(orgAdmin));
        assertTrue(orgAdmins.canEdit(id), "an admin of the trip's organization");
        assertNotNull(orgAdmins.editForm(id, null));
        assertFalse(as(grant(PrivilegeCommands.VIEW_FINANCES, org.getId().getValue())).canEdit(id),
                "reading the org's finances alone is not enough");
        final Person otherAdmin = TenancyFixtures.savedPerson("CatOther");
        TenancyFixtures.makeOrgAdmin(TenancyFixtures.org("Elsewhere"), otherAdmin);
        assertFalse(new SpendCategoryCommands(() -> TenancyFixtures.callerFor(otherAdmin)).canEdit(id),
                "another organization's admin");

        assertFalse(admin.canEdit(UUID.randomUUID().toString()), "an unknown trip");
        assertFalse(admin.canEdit(null));
        assertNull(admin.editForm(null, null));
        assertFalse(admin.save(id, null), "nothing to save");
    }

    /**
     * The editor opens from the trip's money pages, so an org admin reaches it only when they may read the trip's
     * money: one with no finance grant sees no editor (the org-admin branch is the case above).
     */
    @Test
    public void anOrgAdminWithNoFinanceGrantSeesNoEditor() {
        final Organization org = TenancyFixtures.org("Bare");
        final String id = TenancyFixtures.tripOwnedBy(org).getId();
        final Person orgAdmin = TenancyFixtures.savedPerson("BareAdmin");
        TenancyFixtures.makeOrgAdmin(org, orgAdmin);
        assertTrue(new OrgCommands(() -> TenancyFixtures.callerFor(orgAdmin)).canManageOrg(org.getId().getValue()));
        final SpendCategoryCommands orgAdmins = new SpendCategoryCommands(() -> TenancyFixtures.callerFor(orgAdmin));
        assertFalse(orgAdmins.canEdit(id), "the trip's money is not theirs to read");
        assertNull(orgAdmins.editForm(id, null));
    }

    // ------------------------------------------------------------------ reading the list

    @Test
    public void anOrgThatNeverSavedAListEditsTheOldOne() throws IOException {
        final Organization org = TenancyFixtures.org("Legacy");
        TenancyFixtures.legacyCategories(org.getId().getValue());
        final Trip trip = TenancyFixtures.tripOwnedBy(org);
        final ListForm form = admin.editForm(trip.getId(), null);
        assertEquals(form.getRows().stream().map(Row::getId).toList(),
                SpendCategories.legacy().all().stream().map(SpendCategory::id).toList());
        assertEquals(form.getVersion(), TenancyFixtures.reread(org).getVersion());
        final Row leader = rowOf(form, SpendCategories.LEADER);
        assertEquals(leader.getName(), "Leader expenses");
        assertTrue(leader.isTwoPart());
        assertEquals(leader.getOwnPartId(), SpendCategories.AIRFARE);
        assertEquals(form.getSelectedId(), "TRANSPORTATION", "the first category shows when none is named");
        assertEquals(admin.editForm(trip.getId(), "leader expenses").getSelectedId(), SpendCategories.LEADER,
                "the category the line dialog holds, by id or by name");
        assertEquals(admin.editForm(trip.getId(), "NOPE").getSelectedId(), "TRANSPORTATION");
        assertEquals(form.getOrgName(), org.getName());
        assertTrue(rowOf(form, SpendCategories.GENERAL).isCatchAll());
        assertFalse(leader.isCatchAll());
        assertFalse(leader.isAdded());
        assertNull(form.getProblem());

        assertEquals(SpendCategoryCommands.of(trip).all(), SpendCategories.legacy().all());
        assertEquals(SpendCategoryCommands.forTripId(trip.getId()).all(), SpendCategories.legacy().all());
        assertEquals(SpendCategoryCommands.forTripId(null).all(), SpendCategories.legacy().all());
        assertEquals(SpendCategoryCommands.forTripId(" ").all(), SpendCategories.legacy().all());
        assertEquals(SpendCategoryCommands.forTripId(UUID.randomUUID().toString()).all(),
                SpendCategories.legacy().all());
        assertEquals(SpendCategoryCommands.of(null).all(), SpendCategories.legacy().all());
        assertEquals(SpendCategoryCommands.of(Trip.builder().id(UUID.randomUUID().toString()).build()).all(),
                SpendCategories.legacy().all(), "a trip with no organization");
    }

    // ------------------------------------------------------------------ editing and saving

    @Test
    public void anAddedRowIsSavedOntoTheOrganizationAndAStaleEditorIsRefused() {
        final Organization org = TenancyFixtures.org("Save");
        final String id = TenancyFixtures.tripOwnedBy(org).getId();
        final ListForm form = admin.editForm(id, null);
        assertEquals(form.getRows().stream().map(Row::getId).toList(), List.of(SpendCategories.AIRFARE,
                SpendCategories.LODGING, SpendCategories.LEADER, SpendCategories.GENERAL), "the new org's list");
        final ListForm stale = admin.editForm(id, null);

        form.setProblem("an earlier refusal");
        admin.add(form);
        assertNull(form.getProblem(), "adding a category clears the last refusal");
        final Row added = form.getSelected();
        assertTrue(added.isAdded());
        assertTrue(form.isRenaming(), "its name is asked for at once");
        assertNotNull(added.getId(), "an id at once, so it can be chosen as a default before Save");
        form.setNameTry("  Transportation ");
        assertTrue(admin.applyRename(form), form.getProblem());
        assertEquals(added.getName(), "Transportation");
        added.setCode(" TR-1 ");
        admin.add(form);
        final Row blank = form.getSelected();
        admin.add(null);
        rowOf(form, SpendCategories.LEADER).setCode("LDR");

        admin.select(form, SpendCategories.LEADER);
        assertTrue(form.getRows().stream().noneMatch(r -> r.getId().equals(blank.getId())),
                "a category never named is dropped when another is shown");
        assertEquals(ids(admin.defaultChoices(form)), List.of(SpendCategories.AIRFARE, SpendCategories.LODGING,
                SpendCategories.GENERAL, added.getId()), "every other named category that is not Split");
        assertEquals(choice(admin.defaultChoices(form), added.getId()).getLabel(), "Transportation");
        assertTrue(admin.defaultChoices(null).isEmpty());
        admin.add(form);

        assertTrue(admin.save(id, form), form.getProblem());
        assertNull(form.getProblem());
        assertTrue(form.getVersion() > stale.getVersion(), "the form is read again at its new version");
        assertEquals(form.getRows().size(), 5, "the category still unnamed at Save is dropped");
        assertFalse(form.isRenaming());
        final List<SpendCategory> stored = TenancyFixtures.reread(org).getSpendCategories();
        assertEquals(stored.size(), 5);
        assertEquals(stored.get(4), new SpendCategory(added.getId(), "Transportation", "TR-1", false, null, false),
                "saved as typed, trimmed");
        assertEquals(stored.get(2).code(), "LDR");
        assertEquals(SpendCategoryCommands.forTripId(id).label(added.getId()), "Transportation");

        rowOf(stale, SpendCategories.AIRFARE).setName("Flights");
        assertFalse(admin.save(id, stale), "opened before the save above");
        assertEquals(stale.getProblem(), Text.get("feedback.spendCategories.changed"));
        assertEquals(TenancyFixtures.reread(org).getSpendCategories().get(0).name(), "Airfare", "nothing saved");
    }

    @Test
    public void aListOpenedForOneOrganizationIsNeverSavedOverAnother() throws IOException {
        final String id = newOrgTrip().getId();
        final ListForm form = admin.editForm(id, null);
        // The other organization's list is the very same new-organization list, so only the pin tells them apart.
        final Organization other = TenancyFixtures.org("Categories elsewhere");
        final Trip moved = DAO.getInstance().getTrip(id, Cached.NO).orElseThrow();
        moved.setOrgId(other.getId().getValue());
        assertTrue(DAO.getInstance().saveTrip(moved));
        rowOf(form, SpendCategories.AIRFARE).setCode("A-1");
        assertFalse(admin.save(id, form), "opened while the trip belonged to its earlier organization");
        assertEquals(form.getProblem(), Text.get("feedback.spendCategories.changed"));
        assertEquals(TenancyFixtures.reread(other).getSpendCategories(),
                SpendCategories.newOrganization(), "the other organization's list is unchanged");
    }

    @Test
    public void anUnrelatedSaveOfTheOrganizationDoesNotRefuseTheEditor() throws IOException {
        final String id = newOrgTrip().getId();
        final ListForm form = admin.editForm(id, null);
        final Organization org = DAO.getInstance().getOrganization(Organization.Id.from(
                DAO.getInstance().getTrip(id, Cached.NO).orElseThrow().getOrgId()), Cached.NO).orElseThrow();
        org.setAbbreviation("Changed " + System.nanoTime());
        assertTrue(DAO.getInstance().saveOrganization(org), "a save of the row that leaves the categories alone");
        rowOf(form, SpendCategories.AIRFARE).setCode("A-9");
        assertTrue(admin.save(id, form), form.getProblem());
        assertEquals(SpendCategoryCommands.forTripId(id).code(SpendCategories.AIRFARE, null), "A-9");

        final ListForm invalid = admin.editForm(id, null);
        rowOf(invalid, SpendCategories.AIRFARE).setName(" ");
        assertFalse(admin.save(id, invalid));
        assertEquals(invalid.getProblem(), Text.get("feedback.spendCategories.nameRequired"));
    }

    @Test
    public void everyRefusalOfTheEditorSaysWhy() {
        final String general = SpendCategories.GENERAL;
        assertEquals(problemOf(formOf(cat(general, "Misc"), cat("A", " "))),
                Text.get("feedback.spendCategories.nameRequired"));
        final Row addedWithCode = cat("B", null);
        addedWithCode.setAdded(true);
        addedWithCode.setCode("X-1");
        assertEquals(problemOf(formOf(cat(general, "Misc"), addedWithCode)),
                Text.get("feedback.spendCategories.nameRequired"), "an added row with a code is not left blank");
        final String tooLong = Text.get("feedback.spendCategories.tooLong", SpendCategoryCommands.MAX_NAME,
                SpendCategoryCommands.MAX_CODE);
        assertEquals(problemOf(formOf(cat(general, "x".repeat(SpendCategoryCommands.MAX_NAME + 1)))), tooLong);
        final Row longCode = cat("C", "Code");
        longCode.setCode("y".repeat(SpendCategoryCommands.MAX_CODE + 1));
        assertEquals(problemOf(formOf(cat(general, "Misc"), longCode)), tooLong);
        assertEquals(problemOf(formOf(cat(general, "Misc"), cat("D", "Food"), cat("E", " FOOD "))),
                Text.get("feedback.spendCategories.duplicate", "FOOD"), "names are unique, case ignored");
        assertTrue(Text.get("feedback.spendCategories.duplicate", "FOOD").contains("move the category"),
                "and the refusal says how the order IS changed");
        final Row hiddenCatchAll = cat(general, "Misc");
        hiddenCatchAll.setHidden(true);
        assertEquals(problemOf(formOf(hiddenCatchAll)), Text.get("feedback.spendCategories.catchAll", "Misc"));
        assertEquals(problemOf(formOf(splitRow(general, "Misc", null))),
                Text.get("feedback.spendCategories.catchAll", "Misc"));
        assertEquals(problemOf(formOf(cat("A", "Airfare"))), Text.get("feedback.spendCategories.changed"),
                "the catch-all cannot be removed: the form was not the editor's");
        final List<Row> many = new ArrayList<>();
        for (int i = 0; i <= SpendCategoryCommands.MAX_CATEGORIES; i++) {
            many.add(cat("R" + i, "Category " + i));
        }
        assertEquals(problemOf(formOf(many.toArray(new Row[0]))),
                Text.get("feedback.spendCategories.tooMany", SpendCategoryCommands.MAX_CATEGORIES));

        final List<SpendCategory> out = new ArrayList<>();
        final Row hidden = cat("H", "Old");
        hidden.setHidden(true);
        assertNull(SpendCategoryCommands.problemOf(formOf(cat("A", "Air"), splitRow("L", "Leader", "A"),
                splitRow("F", "Fund", "L"), splitRow("G", "Gift", "GONE"), splitRow("N", "None", " "),
                hidden, cat(general, "Misc")), out));
        assertEquals(out, List.of(SpendCategory.of("A", "Air"), SpendCategory.split("L", "Leader", "A"),
                SpendCategory.split("F", "Fund", null), SpendCategory.split("G", "Gift", null),
                SpendCategory.split("N", "None", null), new SpendCategory("H", "Old", null, false, null, true),
                SpendCategory.of(general, "Misc")), "a default is optional, and one that is Split or gone is "
                + "dropped, never refused; a hidden category is kept, never deleted");
    }

    // ------------------------------------------------------------------ the editor's steps

    @Test
    public void aRenameIsItsOwnStepAndTwoNamesCannotBeSwapped() {
        final String id = newOrgTrip().getId();
        final ListForm form = admin.editForm(id, SpendCategories.LEADER);
        assertEquals(form.getSelected().getId(), SpendCategories.LEADER);
        assertNull(admin.renamedFrom(form));
        assertEquals(admin.pending(form), Text.get("feedback.spendCategories.pendingNone"));

        admin.startRename(form);
        assertTrue(form.isRenaming());
        assertEquals(form.getNameTry(), "Leader", "the name opens as it is");
        form.setNameTry(" lodging ");
        assertFalse(admin.applyRename(form), "another category's name, case ignored");
        assertEquals(form.getProblem(), Text.get("feedback.spendCategories.duplicate", "Lodging"));
        assertTrue(form.isRenaming(), "the name stays open");
        assertEquals(form.getSelected().getName(), "Leader", "and nothing changed");
        form.setNameTry(" ");
        assertFalse(admin.applyRename(form));
        assertEquals(form.getProblem(), Text.get("feedback.spendCategories.nameRequired"));
        form.setNameTry("x".repeat(SpendCategoryCommands.MAX_NAME + 1));
        assertFalse(admin.applyRename(form));
        admin.cancelRename(form);
        assertFalse(form.isRenaming());
        assertNull(form.getProblem());
        assertEquals(form.getSelected().getName(), "Leader");

        assertTrue(rename(form, SpendCategories.LEADER, " Group leader "));
        assertEquals(form.getSelected().getName(), "Group leader");
        assertEquals(admin.renamedFrom(form), "Leader", "what the warning names");
        assertEquals(admin.pending(form), Text.get("feedback.spendCategories.pending",
                Text.get("feedback.spendCategories.pendingRenames", 1)));
        assertTrue(rename(form, SpendCategories.LEADER, "leader"), "its own name in another case is no duplicate");
        admin.undoRename(form);
        assertEquals(form.getSelected().getName(), "Leader");
        assertNull(admin.renamedFrom(form));
        admin.undoRename(form);
        assertEquals(form.getSelected().getName(), "Leader", "nothing to undo");

        // A swap of two names is refused at its first step, so existing lines are never mislabeled by a reorder.
        assertFalse(rename(form, SpendCategories.AIRFARE, "Lodging"));
        admin.cancelRename(form);
        assertTrue(rename(form, SpendCategories.AIRFARE, "Flights"));
        assertTrue(admin.save(id, form), form.getProblem());
        assertEquals(SpendCategoryCommands.forTripId(id).label(SpendCategories.AIRFARE), "Flights");

        admin.startRename(null);
        admin.cancelRename(null);
        admin.undoRename(null);
        admin.select(null, "x");
        assertFalse(admin.applyRename(null));
        assertNull(admin.renamedFrom(null));
        assertEquals(admin.pending(null), "");
    }

    @Test
    public void saveNeverAppliesANameNobodyConfirmed() {
        final String id = newOrgTrip().getId();
        final ListForm form = admin.editForm(id, SpendCategories.AIRFARE);
        admin.startRename(form);
        form.setNameTry("Flights");
        assertFalse(admin.save(id, form), "a rename goes through Rename, whose warning says what it does");
        assertEquals(form.getProblem(), Text.get("feedback.spendCategories.finishRename"));
        assertEquals(SpendCategoryCommands.forTripId(id).label(SpendCategories.AIRFARE), "Airfare");
        form.setNameTry(" Airfare ");
        assertTrue(admin.save(id, form), "a name opened and left as it was is no rename");

        final ListForm adding = admin.editForm(id, null);
        admin.add(adding);
        adding.setNameTry("Visas");
        assertTrue(admin.save(id, adding), "a new category takes the name typed for it: " + adding.getProblem());
        assertNotNull(SpendCategoryCommands.forTripId(id).idOf("Visas"));
        final ListForm clash = admin.editForm(id, null);
        admin.add(clash);
        clash.setNameTry("visas");
        assertFalse(admin.save(id, clash));
        assertEquals(clash.getProblem(), Text.get("feedback.spendCategories.duplicate", "Visas"));
    }

    @Test
    public void theOrderIsChangedByMovingACategoryAndSavedAsShown() {
        final Organization org = TenancyFixtures.org("Order");
        final String id = TenancyFixtures.tripOwnedBy(org).getId();
        final ListForm form = admin.editForm(id, SpendCategories.LEADER);
        assertEquals(admin.position(form), 3);
        admin.move(form, -1);
        assertEquals(admin.position(form), 2);
        admin.move(form, -1);
        admin.move(form, -1);
        assertEquals(admin.position(form), 1, "the first place is the end of the way up");
        admin.moveTo(form, SpendCategories.GENERAL, 0);
        admin.moveTo(form, SpendCategories.AIRFARE, 99);
        admin.moveTo(form, "NOPE", 0);
        admin.moveTo(null, SpendCategories.AIRFARE, 0);
        admin.move(null, 1);
        final List<String> order = List.of(SpendCategories.GENERAL, SpendCategories.LEADER, SpendCategories.LODGING,
                SpendCategories.AIRFARE);
        assertEquals(form.getRows().stream().map(Row::getId).toList(), order);
        assertEquals(form.getSelectedId(), SpendCategories.LEADER, "a drag leaves the shown category shown");
        assertEquals(admin.pending(form), Text.get("feedback.spendCategories.pending",
                Text.get("feedback.spendCategories.pendingOrder")));
        assertEquals(admin.position(null), 0);
        admin.moveDown(form);
        admin.moveUp(form);
        admin.dragTo(form, SpendCategories.LEADER, "x1");
        admin.dragTo(form, SpendCategories.LEADER, " ");
        admin.dragTo(form, SpendCategories.LEADER, "1234567");
        assertEquals(form.getRows().stream().map(Row::getId).toList(), order, "no number: nothing moves");
        admin.dragTo(form, SpendCategories.LEADER, "0");
        assertEquals(admin.position(form), 1);
        admin.dragTo(form, SpendCategories.LEADER, " 1 ");
        assertEquals(form.getRows().stream().map(Row::getId).toList(), order);

        rowOf(form, SpendCategories.LODGING).setCode("LDG");
        rowOf(form, SpendCategories.AIRFARE).setHidden(true);
        added(form, "Visas");
        assertEquals(admin.pending(form), Text.get("feedback.spendCategories.pending", String.join(", ",
                Text.get("feedback.spendCategories.pendingAdded", 1), Text.get("feedback.spendCategories.pendingOrder"),
                Text.get("feedback.spendCategories.pendingOther", 2))));
        assertTrue(admin.save(id, form), form.getProblem());
        assertEquals(TenancyFixtures.reread(org).getSpendCategories().stream().map(SpendCategory::id).limit(4)
                .toList(), order, "saved in the order shown");
        assertEquals(ids(expenses.categoryChoices(id, null)).subList(0, 3), order.subList(0, 3),
                "which is the order of the menus");
        assertEquals(admin.pending(form), Text.get("feedback.spendCategories.pendingNone"),
                "the saved form starts again from what is stored");
    }

    @Test
    public void tickingSplitWarnsBeforeItStripsAnotherCategorysDefault() {
        final String id = newOrgTrip().getId();
        final String fund = addCategory(id, "Scholarships", null);
        edit(id, form -> rowOf(form, fund).setTwoPart(true));
        edit(id, form -> rowOf(form, fund).setOwnPartId(SpendCategories.AIRFARE));
        final ListForm form = admin.editForm(id, SpendCategories.AIRFARE);
        assertNull(admin.splitNote(form), "not Split");
        form.getSelected().setTwoPart(true);
        admin.splitChanged(form);
        assertEquals(admin.splitNote(form), Text.get("feedback.spendCategories.splitStripsDefault", 2, "Airfare",
                "Leader, Scholarships"));
        assertTrue(ids(admin.defaultChoices(form)).stream().noneMatch(SpendCategories.LEADER::equals),
                "a Split category is never offered as a default");
        admin.select(form, SpendCategories.LEADER);
        assertTrue(ids(admin.defaultChoices(form)).contains(SpendCategories.AIRFARE),
                "its own default stays in its menu, whatever that has become: a menu without its value posts another");

        // Unticked again before the save: nothing was lost.
        admin.select(form, SpendCategories.AIRFARE);
        form.getSelected().setOwnPartId(SpendCategories.LODGING);
        form.getSelected().setTwoPart(false);
        admin.splitChanged(form);
        assertNull(form.getSelected().getOwnPartId(), "only a Split category has a default");
        assertNull(admin.splitNote(form));
        assertEquals(rowOf(form, SpendCategories.LEADER).getOwnPartId(), SpendCategories.AIRFARE);
        assertTrue(admin.save(id, form), form.getProblem());
        assertEquals(SpendCategoryCommands.forTripId(id).defaultSub(SpendCategories.LEADER), SpendCategories.AIRFARE);

        // Ticked and saved: the defaults that pointed at it are dropped.
        edit(id, list -> rowOf(list, SpendCategories.AIRFARE).setTwoPart(true));
        final SpendCategories saved = SpendCategoryCommands.forTripId(id);
        assertNull(saved.get(SpendCategories.LEADER).ownPartId());
        assertNull(saved.get(fund).ownPartId());
        assertNull(admin.splitNote(null));
        admin.splitChanged(null);
    }

    // ------------------------------------------------------------------ the menus and rows

    @Test
    public void aHiddenCategoryKeepsItsRowsButLeavesTheMenus() {
        final String id = newOrgTrip().getId();
        final String postage = addCategory(id, "Postage", "PST-7");
        final ExpenseForm stamps = line(LocalDate.of(2026, 9, 20), postage, "Stamps", "USD", 12.0);
        assertTrue(expenses.saveLine(id, stamps), stamps.getProblem());
        assertTrue(ids(expenses.categoryChoices(id, null)).contains(postage));

        edit(id, form -> rowOf(form, postage).setHidden(true));
        assertEquals(row(id, "Stamps").getCategory(), "Postage", "a hidden category still labels its expenses");
        assertEquals(row(id, "Stamps").getCategoryCode(), "PST-7");
        assertFalse(ids(expenses.categoryChoices(id, null)).contains(postage), "the menu no longer offers it");
        assertFalse(ids(budget.categoryChoices(id, null)).contains(postage));
        final ExpenseForm reopened = expenses.lineFormFor(id, stamps.getId());
        assertEquals(reopened.getCategory(), postage);
        assertEquals(ids(expenses.categoryChoices(id, postage)).stream().filter(postage::equals).count(), 1L,
                "only as the form's own value");
        assertEquals(choice(budget.categoryChoices(id, postage), postage).getLabel(), "Postage");
        reopened.setDescription("Stamps");
        assertTrue(expenses.saveLine(id, reopened), "an expense filed under it is still saved under it");
        assertEquals(storedLine(id, "Stamps").getCategory(), postage);

        assertEquals(choice(expenses.categoryChoices(id, "GONE"), "GONE").getLabel(), "Misc",
                "a value naming nothing is still offered, so the menu does not post its first option");
        assertEquals(choice(budget.categoryChoices(id, "GONE"), "GONE").getLabel(), "Misc");
        assertEquals(budget.categoryChoices(id, null).size(), 4, "Airfare, Lodging, Leader, Misc");
    }

    @Test
    public void aSplitCategoryTakesAnySubCategoryAndAnExpenseIsFiledUnderOne() {
        final String id = newOrgTrip().getId();
        edit(id, SpendCategoryCommandsTest::codeLeaderAndAirfare);
        assertEquals(ids(expenses.categoryChoices(id, null)), List.of(SpendCategories.AIRFARE,
                SpendCategories.LODGING, SpendCategories.LEADER, SpendCategories.GENERAL),
                "top-level names only: a sub-category has a menu of its own");
        assertEquals(ids(admin.subChoices(id, null)), List.of(SpendCategories.AIRFARE, SpendCategories.LODGING,
                SpendCategories.GENERAL), "every category that is not Split");
        assertTrue(admin.subShown(id, SpendCategories.LEADER, null));
        assertFalse(admin.subShown(id, SpendCategories.AIRFARE, " "));
        assertFalse(admin.subShown(id, "NOPE", null));
        assertTrue(admin.subShown(id, SpendCategories.AIRFARE, SpendCategories.LODGING),
                "a sub-category the form still holds is shown, so it is never dropped unseen");
        assertEquals(admin.subHint(id, "leader"), Text.get("feedback.spendCategories.subUsual", "Leader", "Airfare"));
        assertEquals(admin.subHint(id, SpendCategories.LODGING),
                Text.get("feedback.spendCategories.subNoUsual", "Lodging"));
        assertEquals(admin.subHint(id, "NOPE"), "");
        assertEquals(admin.heldCategory(line(null, "A", "x", "USD", 1.0), budgetLine("SHARED", "B", "y", 1.0)), "A");
        assertEquals(admin.heldCategory(null, budgetLine("SHARED", "B", "y", 1.0)), "B");
        assertNull(admin.heldCategory(null, null));

        // The dialog: choosing Leader starts on its default, and any other category may be picked in its place.
        final ExpenseForm air = line(null, SpendCategories.LEADER, "Luka flight", "USD", 900.0);
        expenses.pickCategory(id, air);
        assertEquals(air.getCategoryPart(), SpendCategories.AIRFARE);
        assertTrue(expenses.saveLine(id, air), air.getProblem());
        assertEquals(air.getCategory(), SpendCategories.LEADER);
        assertEquals(air.getCategoryPart(), SpendCategories.AIRFARE);
        assertEquals(storedLine(id, "Luka flight").getCategory(), SpendCategories.LEADER);
        assertEquals(storedLine(id, "Luka flight").getCategoryPart(), SpendCategories.AIRFARE);
        final ExpenseForm room = line(null, SpendCategories.LEADER, "Luka room", "USD", 300.0);
        expenses.pickCategory(id, room);
        room.setCategoryPart(SpendCategories.LODGING);
        assertTrue(expenses.saveLine(id, room), room.getProblem());
        assertEquals(storedLine(id, "Luka room").getCategoryPart(), SpendCategories.LODGING);
        final ExpenseForm tips = line(null, SpendCategories.LEADER, "Luka tips", "USD", 20.0);
        tips.setCategoryPart(SpendCategories.GENERAL);
        assertTrue(expenses.saveLine(id, tips), "any category that is not Split: " + tips.getProblem());
        expenses.pickCategory(id, tips);
        assertEquals(tips.getCategoryPart(), SpendCategories.AIRFARE, "choosing the category again starts over");
        tips.setCategory(SpendCategories.LODGING);
        expenses.pickCategory(id, tips);
        assertNull(tips.getCategoryPart(), "a category that is not Split has no sub-category");
        expenses.pickCategory(id, null);

        // The REST form: one value, by id or by name, and a category alone means no sub-category.
        assertTrue(expenses.saveLine(id, line(null, SpendCategories.LEADER, "Luka meals", "USD", 50.0)));
        assertNull(storedLine(id, "Luka meals").getCategoryPart(), "the default is never applied by a save");
        assertTrue(expenses.saveLine(id, line(null, SpendCategories.AIRFARE, "Group flights", "USD", 9_000.0)));
        final ExpenseForm typed = line(null, "leader : airfare", "Typed by name", "USD", 10.0);
        assertTrue(expenses.saveLine(id, typed), "a REST-style value names the category and sub-category by name");
        assertEquals(storedLine(id, "Typed by name").getCategoryPart(), SpendCategories.AIRFARE);
        final ExpenseForm both = line(null, "LEADER:AIRFARE", "Both given", "USD", 10.0);
        both.setCategoryPart("lodging");
        assertTrue(expenses.saveLine(id, both), both.getProblem());
        assertEquals(storedLine(id, "Both given").getCategoryPart(), SpendCategories.LODGING,
                "the Sub-category field, when it holds one, is the sub-category");
        assertEquals(expenses.lineFormsFor(id).stream().filter(f -> "Luka flight".equals(f.getDescription()))
                .findFirst().orElseThrow().getCategory(), "LEADER:AIRFARE", "and the GET answers the same one value");
        assertNull(expenses.lineFormsFor(id).get(0).getCategoryPart());

        assertEquals(row(id, "Luka flight").getCategory(), "Leader : Airfare");
        assertEquals(row(id, "Luka flight").getCategoryCode(), "AIR", "the sub-category's code");
        assertEquals(row(id, "Luka room").getCategoryCode(), "LDR", "a sub-category with no code: the category's");
        assertEquals(row(id, "Luka meals").getCategory(), "Leader");
        assertEquals(row(id, "Luka meals").getCategoryCode(), "LDR");
        assertEquals(row(id, "Group flights").getCategoryCode(), "AIR");
        final ExpenseForm reopenedAir = expenses.lineFormFor(id, air.getId());
        assertEquals(reopenedAir.getCategory(), SpendCategories.LEADER);
        assertEquals(reopenedAir.getCategoryPart(), SpendCategories.AIRFARE);
        assertNull(expenses.lineFormFor(id, expenses.lineFormsFor(id).stream()
                .filter(f -> "Luka meals".equals(f.getDescription())).findFirst().orElseThrow().getId())
                .getCategoryPart(), "an expense filed under Leader alone opens on None, never on the default");

        final String refused = Text.get("feedback.expenseCommands.chooseCategory");
        for (final String value : List.of("LEADER:LEADER", "NOPE", "LEADER:NOPE", "NOPE:AIRFARE",
                "AIRFARE:LODGING")) {
            final ExpenseForm bad = line(null, value, "Refused " + value, "USD", 1.0);
            assertFalse(expenses.saveLine(id, bad), value);
            assertEquals(bad.getProblem(), refused, value);
        }
        final ExpenseForm badPart = line(null, SpendCategories.LEADER, "Refused part", "USD", 1.0);
        badPart.setCategoryPart("NOPE");
        assertFalse(expenses.saveLine(id, badPart));

        // Leader's default becomes Misc: what was filed under Airfare stays there, and Airfare can still be picked.
        edit(id, form -> rowOf(form, SpendCategories.LEADER).setOwnPartId(SpendCategories.GENERAL));
        assertEquals(row(id, "Luka flight").getCategory(), "Leader : Airfare");
        final ExpenseForm next = line(null, SpendCategories.LEADER, "Next flight", "USD", 1.0);
        expenses.pickCategory(id, next);
        assertEquals(next.getCategoryPart(), SpendCategories.GENERAL, "a new line starts on the new default");

        // Leader stops being Split: its expenses keep what they are filed under, and nothing new is filed so.
        edit(id, form -> rowOf(form, SpendCategories.LEADER).setTwoPart(false));
        assertEquals(row(id, "Luka flight").getCategory(), "Leader : Airfare");
        final ExpenseForm kept = expenses.lineFormFor(id, air.getId());
        assertEquals(kept.getCategoryPart(), SpendCategories.AIRFARE);
        assertTrue(admin.subShown(id, kept.getCategory(), kept.getCategoryPart()));
        expenses.afterCategories(id, kept);
        assertEquals(kept.getCategoryPart(), SpendCategories.AIRFARE, "what it stores is left alone");
        assertTrue(expenses.saveLine(id, kept), "an edit keeps what it was filed under: " + kept.getProblem());
        assertEquals(storedLine(id, "Luka flight").getCategoryPart(), SpendCategories.AIRFARE);
        final ExpenseForm fresh = line(null, "LEADER:AIRFARE", "New flight", "USD", 1.0);
        assertFalse(expenses.saveLine(id, fresh));
        assertEquals(fresh.getProblem(), refused);
        final ExpenseForm moved = expenses.lineFormFor(id, room.getId());
        moved.setCategoryPart(SpendCategories.AIRFARE);
        assertFalse(expenses.saveLine(id, moved), "only the sub-category it already has is kept");
        expenses.afterCategories(id, moved);
        assertNull(moved.getCategoryPart(), "the open dialog drops a choice the list no longer allows");
        final ExpenseForm lost = line(null, "NOPE", "Lost", "USD", 1.0);
        lost.setCategoryPart(SpendCategories.AIRFARE);
        expenses.afterCategories(id, lost);
        assertEquals(lost.getCategory(), SpendCategories.GENERAL);
        assertNull(lost.getCategoryPart());
        expenses.afterCategories(id, null);
        expenses.afterCategories(UUID.randomUUID().toString(), lost);
    }

    @Test
    public void aSharedBudgetLineNamesASubCategoryAndAnExpenseMatchedToItFollows() {
        final String id = newOrgTrip().getId();
        assertEquals(ids(budget.categoryChoices(id, null)), List.of(SpendCategories.AIRFARE,
                SpendCategories.LODGING, SpendCategories.LEADER, SpendCategories.GENERAL));
        final LineForm luka = budgetLine("SHARED", SpendCategories.LEADER, "Leader: Luka", 950.0);
        budget.pickCategory(id, luka);
        assertEquals(luka.getCategoryPart(), SpendCategories.AIRFARE, "the Split category's default");
        luka.setCategoryPart(SpendCategories.LODGING);
        assertTrue(budget.saveLine(id, luka), luka.getProblem());
        assertEquals(storedBudgetLine(id, luka.getId()).getCategory(), SpendCategories.LEADER);
        assertEquals(storedBudgetLine(id, luka.getId()).getCategoryPart(), SpendCategories.LODGING);
        assertEquals(budget.budgetPage(id).getSharedRows().get(0).getCategory(), "Leader : Lodging");
        final LineForm reopened = budget.lineFormFor(id, luka.getId());
        assertEquals(reopened.getCategory(), SpendCategories.LEADER);
        assertEquals(reopened.getCategoryPart(), SpendCategories.LODGING);
        assertEquals(budget.lineFormsFor(id).get(0).getCategory(), "LEADER:LODGING", "the REST GET: one value");
        assertNull(budget.lineFormsFor(id).get(0).getCategoryPart());

        final LineForm ana = budgetLine("SHARED", "leader : airfare", "Leader: Ana", 900.0);
        assertTrue(budget.saveLine(id, ana), "the REST write takes the same one value: " + ana.getProblem());
        assertEquals(storedBudgetLine(id, ana.getId()).getCategoryPart(), SpendCategories.AIRFARE);
        final LineForm ivo = budgetLine("SHARED", SpendCategories.LEADER, "Leader: Ivo", 100.0);
        assertTrue(budget.saveLine(id, ivo), ivo.getProblem());
        assertNull(storedBudgetLine(id, ivo.getId()).getCategoryPart(), "the default is never applied by a save");
        assertNull(budget.lineFormFor(id, ivo.getId()).getCategoryPart(), "nor by opening the line");
        final String refused = Text.get("feedback.expenseCommands.chooseCategory");
        for (final String value : List.of("LEADER:LEADER", "AIRFARE:LODGING", "LEADER:NOPE", "NOPE")) {
            final LineForm bad = budgetLine("SHARED", value, "Refused " + value, 1.0);
            assertFalse(budget.saveLine(id, bad), value);
            assertEquals(bad.getProblem(), refused, value);
        }
        budget.pickCategory(id, null);

        // An expense matched to a budget line takes its category and sub-category, or the category's default.
        final ExpenseForm room = line(null, SpendCategories.GENERAL, "Luka room", "USD", 300.0);
        room.setBudgetLineId(luka.getId());
        expenses.pickBudgetLine(id, room);
        assertEquals(room.getCategory(), SpendCategories.LEADER);
        assertEquals(room.getCategoryPart(), SpendCategories.LODGING);
        room.setBudgetLineId(ivo.getId());
        expenses.pickBudgetLine(id, room);
        assertEquals(room.getCategoryPart(), SpendCategories.AIRFARE, "a line with none gives the default");
        room.setBudgetLineId("NOPE");
        expenses.pickBudgetLine(id, room);
        assertEquals(room.getCategory(), SpendCategories.LEADER, "a line that is gone changes nothing");
        expenses.pickBudgetLine(id, null);
        // A REST write that names no category takes the matched line's whole, and never the category's default.
        final ExpenseForm restRoom = line(null, " ", "Luka room, REST", "USD", 310.0);
        restRoom.setBudgetLineId(luka.getId());
        assertTrue(expenses.saveLine(id, restRoom), restRoom.getProblem());
        assertEquals(storedLine(id, "Luka room, REST").getCategory(), SpendCategories.LEADER);
        assertEquals(storedLine(id, "Luka room, REST").getCategoryPart(), SpendCategories.LODGING);
        final ExpenseForm restTaxi = line(null, null, "Ivo taxi, REST", "USD", 20.0);
        restTaxi.setBudgetLineId(ivo.getId());
        assertTrue(expenses.saveLine(id, restTaxi), restTaxi.getProblem());
        assertEquals(storedLine(id, "Ivo taxi, REST").getCategory(), SpendCategories.LEADER);
        assertNull(storedLine(id, "Ivo taxi, REST").getCategoryPart(), "the default is not applied by a save");

        // The list changes under an open dialog: a choice it no longer allows is dropped, a stored one is kept.
        edit(id, form -> rowOf(form, SpendCategories.LEADER).setTwoPart(false));
        final LineForm open = budgetLine("SHARED", SpendCategories.LEADER, "Leader: New", 1.0);
        open.setCategoryPart(SpendCategories.AIRFARE);
        budget.afterCategories(id, open);
        assertNull(open.getCategoryPart());
        final LineForm stored = budget.lineFormFor(id, luka.getId());
        budget.afterCategories(id, stored);
        assertEquals(stored.getCategoryPart(), SpendCategories.LODGING);
        assertTrue(budget.saveLine(id, stored), "an edit keeps what the line is filed under: " + stored.getProblem());
        assertEquals(budget.budgetPage(id).getSharedRows().get(0).getCategory(), "Leader : Lodging");
        // The budget line keeps its pair, but a NEW expense matched to it now is not handed a sub-category its own
        // save would refuse: Leader is no longer Split.
        final ExpenseForm later = line(null, SpendCategories.GENERAL, "Luka dinner", "USD", 40.0);
        later.setBudgetLineId(luka.getId());
        expenses.pickBudgetLine(id, later);
        assertEquals(later.getCategory(), SpendCategories.LEADER);
        assertNull(later.getCategoryPart());
        assertTrue(expenses.saveLine(id, later), later.getProblem());
        assertNull(storedLine(id, "Luka dinner").getCategoryPart());
        final ExpenseForm restLater = line(null, "", "Luka lunch, REST", "USD", 15.0);
        restLater.setBudgetLineId(luka.getId());
        assertTrue(expenses.saveLine(id, restLater), restLater.getProblem());
        assertNull(storedLine(id, "Luka lunch, REST").getCategoryPart());
        final LineForm lost = budgetLine("SHARED", "NOPE", "Lost", 1.0);
        budget.afterCategories(id, lost);
        assertEquals(lost.getCategory(), SpendCategories.GENERAL);
        budget.afterCategories(id, null);
        budget.afterCategories(UUID.randomUUID().toString(), lost);
    }

    @Test
    public void aPerPersonExtraMayNameACategoryThatIsNotSplit() {
        final String id = newOrgTrip().getId();
        assertEquals(budget.newLineForm("INDIVIDUAL", null).getCategory(), "", "an extra starts on None");
        assertEquals(budget.newLineForm("INDIVIDUAL", " ").getCategory(), "");
        assertEquals(budget.newLineForm("SHARED", null).getCategory(), SpendCategories.GENERAL);
        assertEquals(ids(budget.extraCategoryChoices(id, null)), List.of(SpendCategories.AIRFARE,
                SpendCategories.LODGING, SpendCategories.GENERAL), "no Split category");

        final LineForm candles = budgetLine("INDIVIDUAL", "", "Candles", 5.0);
        assertTrue(budget.saveLine(id, candles), candles.getProblem());
        assertNull(storedBudgetLine(id, candles.getId()).getCategory(), "None is stored as none");
        assertEquals(budget.lineFormFor(id, candles.getId()).getCategory(), "");
        final LineForm meals = budgetLine("INDIVIDUAL", "lodging", "City tax", 2.0);
        meals.setPerNight(true);
        assertTrue(budget.saveLine(id, meals), meals.getProblem());
        assertEquals(storedBudgetLine(id, meals.getId()).getCategory(), SpendCategories.LODGING);
        assertEquals(budget.lineFormFor(id, meals.getId()).getCategory(), SpendCategories.LODGING);
        final List<BudgetViews.LineRow> rows = budget.budgetPage(id).getIndividualRows();
        assertEquals(rows.get(0).getCategory(), "", "the page says None");
        assertEquals(rows.get(1).getCategory(), "Lodging");

        final LineForm split = budgetLine("INDIVIDUAL", SpendCategories.LEADER, "Refused", 1.0);
        assertFalse(budget.saveLine(id, split));
        assertEquals(split.getProblem(), Text.get("feedback.budgetCommands.extraCategorySplit"));
        final LineForm part = budgetLine("INDIVIDUAL", "LEADER:AIRFARE", "Refused too", 1.0);
        assertFalse(budget.saveLine(id, part));
        final LineForm unknown = budgetLine("INDIVIDUAL", "NOPE", "Refused three", 1.0);
        assertFalse(budget.saveLine(id, unknown));
        assertEquals(unknown.getProblem(), Text.get("feedback.expenseCommands.chooseCategory"));

        // An expense matched to an extra takes its category, or the catch-all when it has none.
        final ExpenseForm tax = line(null, SpendCategories.AIRFARE, "City tax paid", "USD", 20.0);
        tax.setBudgetLineId(meals.getId());
        expenses.pickBudgetLine(id, tax);
        assertEquals(tax.getCategory(), SpendCategories.LODGING);
        assertNull(tax.getCategoryPart());
        tax.setBudgetLineId(candles.getId());
        expenses.pickBudgetLine(id, tax);
        assertEquals(tax.getCategory(), SpendCategories.GENERAL);

        // Lodging is made Split: the extra filed under it keeps it, and an open new extra goes back to None.
        edit(id, form -> rowOf(form, SpendCategories.LODGING).setTwoPart(true));
        final LineForm keptForm = budget.lineFormFor(id, meals.getId());
        assertEquals(choice(budget.extraCategoryChoices(id, keptForm.getCategory()), SpendCategories.LODGING)
                .getLabel(), "Lodging", "offered as the form's own value");
        budget.afterCategories(id, keptForm);
        assertEquals(keptForm.getCategory(), SpendCategories.LODGING);
        assertTrue(budget.saveLine(id, keptForm), keptForm.getProblem());
        final LineForm open = budgetLine("INDIVIDUAL", SpendCategories.LODGING, "Open", 1.0);
        budget.afterCategories(id, open);
        assertEquals(open.getCategory(), "");
        final LineForm none = budgetLine("INDIVIDUAL", "", "None", 1.0);
        budget.afterCategories(id, none);
        assertEquals(none.getCategory(), "");
    }

    @Test
    public void anExpenseOfAnotherListsCategoryReadsAsTheCatchAll() throws IOException {
        final Trip trip = newOrgTrip();
        final ExpenseLine copied = ExpenseLine.builder().category("TRANSPORTATION").description("Copied van")
                .amountMinor(100_00L).build();
        assertTrue(DAO.getInstance().saveTripExpenseReport(TripExpenseReport.builder().tripId(trip.getId())
                .orgId(trip.getOrgId()).lines(new ArrayList<>(List.of(copied))).build()));
        assertEquals(row(trip.getId(), "Copied van").getCategory(), "Misc");
        assertNull(row(trip.getId(), "Copied van").getCategoryCode());
        assertEquals(expenses.lineFormFor(trip.getId(), copied.getId()).getCategory(), SpendCategories.GENERAL,
                "the dialog opens it under a category the menu has");
    }

    @Test
    public void aBudgetLineOfAnotherListsCategoryOpensAsTheCatchAll() throws IOException {
        final Trip trip = newOrgTrip();
        final BudgetLine copied = BudgetLine.builder().category("TRANSPORTATION").name("Copied coach")
                .amountCents(500_00L).build();
        assertTrue(DAO.getInstance().saveTripBudget(TripBudget.builder().tripId(trip.getId()).orgId(trip.getOrgId())
                .lines(new ArrayList<>(List.of(copied))).build()));
        final LineForm form = budget.lineFormFor(trip.getId(), copied.getId());
        assertEquals(form.getCategory(), SpendCategories.GENERAL, "the dialog opens it under a category the menu has");
        assertEquals(budget.lineFormsFor(trip.getId()).get(0).getCategory(), SpendCategories.GENERAL);
        assertTrue(budget.saveLine(trip.getId(), form), form.getProblem());
    }

    @Test
    public void aBudgetLineKeepsItsTwoPartsWhenItsCategoryIsNoLongerSplit() {
        final String id = newOrgTrip().getId();
        final LineForm luka = new LineForm();
        luka.setKind("SHARED");
        luka.setCategory(SpendCategories.LEADER);
        luka.setName("Leader: Luka");
        luka.setSplit(true);
        luka.setSharedTrip(1200.0);
        luka.setIndividual(950.0);
        assertTrue(budget.splittable(id, luka));
        assertTrue(budget.saveLine(id, luka), luka.getProblem());
        final LineForm misc = new LineForm();
        misc.setKind("SHARED");
        misc.setCategory(SpendCategories.GENERAL);
        misc.setName("Badges");
        misc.setAmount(30.0);
        assertFalse(budget.splittable(id, misc), "Misc is one part");
        assertTrue(budget.saveLine(id, misc), misc.getProblem());

        edit(id, form -> rowOf(form, SpendCategories.LEADER).setTwoPart(false));
        final LineForm reopened = budget.lineFormFor(id, luka.getId());
        assertTrue(reopened.isSplit());
        assertTrue(budget.splittable(id, reopened), "an already-split line keeps its parts");
        assertTrue(budget.saveLine(id, reopened), reopened.getProblem());
        final TripBudget stored = DAO.getInstance().getTripBudget(id, Cached.NO).orElseThrow();
        final BudgetLine line = stored.line(luka.getId());
        assertTrue(line.isSplit(), "unticking a category never rewrites a saved line");
        assertEquals(line.payableCents(), 950_00L);
        final SpendCategories categories = SpendCategoryCommands.forTripId(id);
        assertFalse(BudgetCommands.couldBeSplit(stored.line(misc.getId()), categories));
        assertFalse(budget.budgetPage(id).isUnsplitLines(), "nothing left to split");

        final LineForm another = new LineForm();
        another.setKind("SHARED");
        another.setCategory(SpendCategories.LEADER);
        another.setName("Leader: Ana");
        assertFalse(budget.splittable(id, another), "a new line of a one-part category is one amount");
        reopened.setCategory(SpendCategories.GENERAL);
        assertFalse(budget.splittable(id, reopened), "moved to another category: its own rule");
    }
}
