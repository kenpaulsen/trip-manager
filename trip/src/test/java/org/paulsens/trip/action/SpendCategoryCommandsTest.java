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

    /** A trip of a new organization, which starts with Airfare, Lodging, Leader (Lodging / Airfare) and Misc. */
    private static Trip newOrgTrip() {
        return TenancyFixtures.tripOwnedBy(TenancyFixtures.org("Categories"));
    }

    private static Row rowOf(final ListForm form, final String id) {
        return form.getRows().stream().filter(row -> row.getId().equals(id)).findFirst().orElseThrow();
    }

    /** Opens the editor as a site admin, changes it, and saves it. */
    private void edit(final String tripId, final Consumer<ListForm> change) {
        final ListForm form = admin.editForm(tripId);
        change.accept(form);
        assertTrue(admin.save(tripId, form), form.getProblem());
    }

    /** Adds a one-part category and answers its id. */
    private String addCategory(final String tripId, final String name, final String code) {
        final ListForm form = admin.editForm(tripId);
        admin.addRow(form);
        final Row row = form.getRows().get(form.getRows().size() - 1);
        row.setName(name);
        row.setCode(code);
        assertTrue(admin.save(tripId, form), form.getProblem());
        return row.getId();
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

    private static Row twoPartRow(final String id, final String name, final String shared, final String own) {
        final Row row = cat(id, name);
        row.setTwoPart(true);
        row.setSharedPartId(shared);
        row.setOwnPartId(own);
        return row;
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
        assertNull(manager.editForm(id));
        final ListForm form = admin.editForm(id);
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
        assertNotNull(orgAdmins.editForm(id));
        assertFalse(as(grant(PrivilegeCommands.VIEW_FINANCES, org.getId().getValue())).canEdit(id),
                "reading the org's finances alone is not enough");
        final Person otherAdmin = TenancyFixtures.savedPerson("CatOther");
        TenancyFixtures.makeOrgAdmin(TenancyFixtures.org("Elsewhere"), otherAdmin);
        assertFalse(new SpendCategoryCommands(() -> TenancyFixtures.callerFor(otherAdmin)).canEdit(id),
                "another organization's admin");

        assertFalse(admin.canEdit(UUID.randomUUID().toString()), "an unknown trip");
        assertFalse(admin.canEdit(null));
        assertNull(admin.editForm(null));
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
        assertNull(orgAdmins.editForm(id));
    }

    // ------------------------------------------------------------------ reading the list

    @Test
    public void anOrgThatNeverSavedAListEditsTheOldOne() throws IOException {
        final Organization org = TenancyFixtures.org("Legacy");
        TenancyFixtures.legacyCategories(org.getId().getValue());
        final Trip trip = TenancyFixtures.tripOwnedBy(org);
        final ListForm form = admin.editForm(trip.getId());
        assertEquals(form.getRows().stream().map(Row::getId).toList(),
                SpendCategories.legacy().all().stream().map(SpendCategory::id).toList());
        assertEquals(form.getVersion(), TenancyFixtures.reread(org).getVersion());
        final Row leader = rowOf(form, SpendCategories.LEADER);
        assertEquals(leader.getName(), "Leader expenses");
        assertTrue(leader.isTwoPart());
        assertEquals(leader.getSharedPartId(), SpendCategories.LODGING);
        assertEquals(leader.getOwnPartId(), SpendCategories.AIRFARE);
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
        final ListForm form = admin.editForm(id);
        assertEquals(form.getRows().stream().map(Row::getId).toList(), List.of(SpendCategories.AIRFARE,
                SpendCategories.LODGING, SpendCategories.LEADER, SpendCategories.GENERAL), "the new org's list");
        final ListForm stale = admin.editForm(id);

        form.setProblem("an earlier refusal");
        admin.addRow(form);
        assertNull(form.getProblem(), "adding a row clears the last refusal");
        final Row added = form.getRows().get(form.getRows().size() - 1);
        assertTrue(added.isAdded());
        assertNotNull(added.getId(), "an id at once, so it can be chosen as a part before Save");
        added.setName("  Transportation ");
        added.setCode(" TR-1 ");
        admin.addRow(form);
        final Row blank = form.getRows().get(form.getRows().size() - 1);
        admin.addRow(null);
        rowOf(form, SpendCategories.LEADER).setCode("LDR");

        assertEquals(ids(admin.partChoices(form, SpendCategories.LEADER)), List.of(SpendCategories.AIRFARE,
                SpendCategories.LODGING, SpendCategories.GENERAL, added.getId()),
                "every other named row; the blank one and the row itself are not offered");
        assertEquals(choice(admin.partChoices(form, SpendCategories.LEADER), added.getId()).getLabel(),
                "Transportation");
        assertTrue(ids(admin.partChoices(form, SpendCategories.AIRFARE)).contains(SpendCategories.LEADER),
                "a two-part row is offered too: Save is what refuses it");
        assertTrue(admin.partChoices(null, "x").isEmpty());

        assertTrue(admin.save(id, form), form.getProblem());
        assertNull(form.getProblem());
        assertTrue(form.getVersion() > stale.getVersion(), "the form is read again at its new version");
        assertEquals(form.getRows().size(), 5, "the blank added row is dropped");
        assertTrue(form.getRows().stream().noneMatch(r -> r.getId().equals(blank.getId())));
        final List<SpendCategory> stored = TenancyFixtures.reread(org).getSpendCategories();
        assertEquals(stored.size(), 5);
        assertEquals(stored.get(4), new SpendCategory(added.getId(), "Transportation", "TR-1", false, null, null,
                false), "saved as typed, trimmed");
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
        final ListForm form = admin.editForm(id);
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
        final ListForm form = admin.editForm(id);
        final Organization org = DAO.getInstance().getOrganization(Organization.Id.from(
                DAO.getInstance().getTrip(id, Cached.NO).orElseThrow().getOrgId()), Cached.NO).orElseThrow();
        org.setAbbreviation("Changed " + System.nanoTime());
        assertTrue(DAO.getInstance().saveOrganization(org), "a save of the row that leaves the categories alone");
        rowOf(form, SpendCategories.AIRFARE).setCode("A-9");
        assertTrue(admin.save(id, form), form.getProblem());
        assertEquals(SpendCategoryCommands.forTripId(id).code(SpendCategories.AIRFARE, null), "A-9");

        final ListForm invalid = admin.editForm(id);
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
        final Row hiddenCatchAll = cat(general, "Misc");
        hiddenCatchAll.setHidden(true);
        assertEquals(problemOf(formOf(hiddenCatchAll)), Text.get("feedback.spendCategories.catchAll", "Misc"));
        assertEquals(problemOf(formOf(twoPartRow(general, "Misc", null, null))),
                Text.get("feedback.spendCategories.catchAll", "Misc"));
        assertEquals(problemOf(formOf(cat(general, "Misc"), twoPartRow("L", "Leader", "F", null),
                twoPartRow("F", "Fund", null, null))), Text.get("feedback.spendCategories.badPart", "Leader"),
                "a part is never itself two-part");
        assertEquals(problemOf(formOf(cat(general, "Misc"), twoPartRow("L", "Leader", null, "GONE"))),
                Text.get("feedback.spendCategories.badPart", "Leader"), "a part is a category of the same list");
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
        assertNull(SpendCategoryCommands.problemOf(formOf(cat("A", "Air"), twoPartRow("L", "Leader", " ", "A"),
                hidden, cat(general, "Misc")), out));
        assertEquals(out, List.of(SpendCategory.of("A", "Air"), SpendCategory.twoPart("L", "Leader", null, "A"),
                new SpendCategory("H", "Old", null, false, null, null, true), SpendCategory.of(general, "Misc")),
                "parts are optional; a hidden category is kept, never deleted");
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

        assertEquals(choice(expenses.categoryChoices(id, "GONE"), "GONE").getLabel(), "GONE",
                "a value naming nothing is still offered, so the menu does not post its first option");
        assertEquals(choice(budget.categoryChoices(id, "GONE"), "GONE").getLabel(), "Misc");
        assertEquals(budget.categoryChoices(id, null).size(), 4, "Airfare, Lodging, Leader, Misc");
    }

    @Test
    public void aTwoPartCategoryOffersItsPartsAndAnExpenseIsFiledUnderOne() {
        final String id = newOrgTrip().getId();
        edit(id, SpendCategoryCommandsTest::codeLeaderAndAirfare);
        final List<Choice> menu = expenses.categoryChoices(id, null);
        assertEquals(ids(menu), List.of(SpendCategories.AIRFARE, SpendCategories.LODGING, SpendCategories.LEADER,
                "LEADER:AIRFARE", "LEADER:LODGING", SpendCategories.GENERAL), "each part right after its category");
        assertEquals(choice(menu, "LEADER:AIRFARE").getLabel(), "Leader : Airfare");
        assertEquals(choice(menu, "LEADER:LODGING").getLabel(), "Leader : Lodging");

        final ExpenseForm air = line(null, "LEADER:AIRFARE", "Luka flight", "USD", 900.0);
        assertTrue(expenses.saveLine(id, air), air.getProblem());
        assertEquals(air.getCategory(), "LEADER:AIRFARE");
        assertEquals(storedLine(id, "Luka flight").getCategory(), SpendCategories.LEADER);
        assertEquals(storedLine(id, "Luka flight").getCategoryPart(), SpendCategories.AIRFARE);
        final ExpenseForm room = line(null, "LEADER:LODGING", "Luka room", "USD", 300.0);
        assertTrue(expenses.saveLine(id, room), room.getProblem());
        assertTrue(expenses.saveLine(id, line(null, SpendCategories.LEADER, "Luka meals", "USD", 50.0)));
        assertTrue(expenses.saveLine(id, line(null, SpendCategories.AIRFARE, "Group flights", "USD", 9_000.0)));
        final ExpenseForm typed = line(null, "leader : airfare", "Typed by name", "USD", 10.0);
        assertTrue(expenses.saveLine(id, typed), "a REST-style value names the category and part by name");
        assertEquals(storedLine(id, "Typed by name").getCategoryPart(), SpendCategories.AIRFARE);

        assertEquals(row(id, "Luka flight").getCategory(), "Leader : Airfare");
        assertEquals(row(id, "Luka flight").getCategoryCode(), "AIR", "the part's code");
        assertEquals(row(id, "Luka room").getCategoryCode(), "LDR", "a part with no code: the category's");
        assertEquals(row(id, "Luka meals").getCategory(), "Leader");
        assertEquals(row(id, "Luka meals").getCategoryCode(), "LDR");
        assertEquals(row(id, "Group flights").getCategoryCode(), "AIR");
        assertEquals(expenses.lineFormFor(id, air.getId()).getCategory(), "LEADER:AIRFARE");

        final String refused = Text.get("feedback.expenseCommands.chooseCategory");
        for (final String value : List.of("LEADER:GENERAL", "NOPE", "LEADER:NOPE", "NOPE:AIRFARE")) {
            final ExpenseForm bad = line(null, value, "Refused " + value, "USD", 1.0);
            assertFalse(expenses.saveLine(id, bad), value);
            assertEquals(bad.getProblem(), refused, value);
        }

        // Leader's own part becomes Misc: what was filed under Airfare stays there, and nothing new is.
        edit(id, form -> rowOf(form, SpendCategories.LEADER).setOwnPartId(SpendCategories.GENERAL));
        assertEquals(row(id, "Luka flight").getCategory(), "Leader : Airfare");
        assertFalse(ids(expenses.categoryChoices(id, null)).contains("LEADER:AIRFARE"));
        assertEquals(choice(expenses.categoryChoices(id, "LEADER:AIRFARE"), "LEADER:AIRFARE").getLabel(),
                "Leader : Airfare", "offered only as the expense's own value");
        final ExpenseForm kept = expenses.lineFormFor(id, air.getId());
        assertTrue(expenses.saveLine(id, kept), "an edit keeps the part it was filed under: " + kept.getProblem());
        assertEquals(storedLine(id, "Luka flight").getCategoryPart(), SpendCategories.AIRFARE);
        final ExpenseForm fresh = line(null, "LEADER:AIRFARE", "New flight", "USD", 1.0);
        assertFalse(expenses.saveLine(id, fresh));
        assertEquals(fresh.getProblem(), refused);
        final ExpenseForm moved = expenses.lineFormFor(id, room.getId());
        moved.setCategory("LEADER:AIRFARE");
        assertFalse(expenses.saveLine(id, moved), "only the part it already has is kept");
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
    public void aBudgetLineKeepsItsTwoPartsWhenItsCategoryBecomesOnePart() {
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
