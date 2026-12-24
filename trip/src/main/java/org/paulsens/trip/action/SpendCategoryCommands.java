package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.paulsens.trip.action.BudgetViews.Choice;
import org.paulsens.trip.action.BudgetViews.LineForm;
import org.paulsens.trip.action.ExpenseViews.ExpenseForm;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.SpendCategories;
import org.paulsens.trip.model.SpendCategory;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.Util;

import static org.paulsens.trip.action.MoneyForms.choice;

/**
 * An organization's spending categories, exposed to pages as {@code #{spendCategories}}: the list its trips'
 * budget and expense lines are filed under ({@link SpendCategories}), read for a trip, and edited in the dialog
 * that "Edit categories" under the Category menu of either page opens over the line dialog (owner, 2026-12-23:
 * "edit the list ... while selecting a value"; 2026-12-24: a dialog of its own, where a rename is deliberate and
 * the order can be changed).
 *
 * <p>The list is the ORGANIZATION's, so one edit changes it for every trip of the organization. Who may edit it is
 * who may record payments on the trip whose page they are on (a site admin or that trip's finance admins), or an
 * admin of the organization that owns the trip (owner, 2026-12-23). The organization is always the trip's own,
 * never one the page names. A save starts from an uncached read of the row and sets the list alone on it, so no
 * other field of the organization can ride along, and it refuses a list whose categories someone else changed
 * since it was opened.
 */
@Named("spendCategories")
@ApplicationScoped
public class SpendCategoryCommands {
    static final int MAX_CATEGORIES = 100;
    static final int MAX_NAME = 60;
    static final int MAX_CODE = 30;

    private final Supplier<Caller> callerSource;
    private final TripFinanceGate gate;

    public SpendCategoryCommands() {
        this(Caller::current);
    }

    /** Test seam (the BudgetCommands pattern): {@code Caller.current()} needs a FacesContext tests lack. */
    public SpendCategoryCommands(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
        this.gate = new TripFinanceGate(callerSource, () -> new TripCommands(() -> new OrgCommands(callerSource)));
    }

    /**
     * The editor: every category as a row, in menu order, the one whose details show, and the list as it was when
     * the editor opened. Nothing is saved until Save, so every change here is a draft ({@link #pending}). A save is
     * refused only when the organization's list changed since it opened, never for an unrelated save of the row
     * (brand colors, site pages): that would refuse a treasurer's typing for nothing.
     */
    @Data
    @NoArgsConstructor
    public static final class ListForm implements Serializable {
        @Serial
        // Bumped to 2 (2026-12-24): a form parked by the earlier editor names no selected row, which this one needs.
        private static final long serialVersionUID = 2L;
        /** The organization the list was read from: a trip moved meanwhile must not overwrite another's list. */
        private String orgId;
        /** Its name, for the warning a rename shows ("on every trip of ..."). */
        private String orgName;
        private long version;
        /** The organization's list when the editor opened. */
        private List<SpendCategory> opened = new ArrayList<>();
        private List<Row> rows = new ArrayList<>();
        /** The id of the row whose details show; rows are always found by id, never by position. */
        private String selectedId;
        /** Whether the selected row's name is being typed ({@link #nameTry}), which only Rename or Add applies. */
        private boolean renaming;
        private String nameTry;
        /** Why the last save or rename was refused, shown inside the editor. */
        private String problem;

        /** The row whose details show; null for an empty list. */
        public Row getSelected() {
            return row(selectedId);
        }

        /** The row with this id, or null. */
        public Row row(final String id) {
            for (final Row row : rows) {
                if (row.getId().equals(id)) {
                    return row;
                }
            }
            return null;
        }
    }

    /** One category in the editor. A row added in the editor already has its id, so it can be picked at once. */
    @Data
    @NoArgsConstructor
    public static final class Row implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String name;
        private String code;
        /** Whether the category is Split (the stored name, from when the pages said "two parts"). */
        private boolean twoPart;
        /** The sub-category a new line of a Split category starts on; blank for none. */
        private String ownPartId;
        private boolean hidden;
        /** Added in this editor and never saved: dropped again when left without a name. */
        private boolean added;

        /** The catch-all: renamed and moved freely, never hidden or Split, since unknown categories are filed here. */
        public boolean isCatchAll() {
            return SpendCategories.GENERAL.equals(id);
        }
    }

    // ================================================================== reads

    /** The list of the organization that owns the trip; the old list for an unknown trip or one with no org. */
    public static SpendCategories of(final Trip trip) {
        return SpendCategories.of(orgOf(trip, Cached.YES));
    }

    /** {@link #of(Trip)} by id. */
    public static SpendCategories forTripId(final String tripId) {
        final Trip trip = (tripId == null || tripId.isBlank()) ? null
                : DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        return of(trip);
    }

    private static Organization orgOf(final Trip trip, final Cached cached) {
        if (trip == null || trip.getOrgId() == null || trip.getOrgId().isBlank()) {
            return null;
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(trip.getOrgId()), cached).orElse(null);
    }

    /**
     * May edit the list from this trip's pages: a caller who may read the trip's budget and also may record its
     * payments or administers its organization. False for a trip with no organization (its list is not stored
     * anywhere an edit could go).
     */
    public boolean canEdit(final String tripId) {
        final Trip trip = gate.viewableTrip(tripId);
        if (trip == null || trip.getOrgId() == null || trip.getOrgId().isBlank()) {
            return false;
        }
        return gate.canSettle(tripId) || orgs().canManageOrg(trip.getOrgId());
    }

    // ================================================================== what the line dialogs ask

    /** What a line stores as one typed value: the id, or {@code id:subId} with a sub-category (the REST form). */
    static String joined(final String category, final String part) {
        return (part == null || category == null) ? category : category + SpendCategories.PART_SEPARATOR + part;
    }

    /**
     * What a menu value or a typed REST value names: an id or a name ("LEADER", "Leader expenses"), or one of each
     * joined by a colon for a sub-category ("LEADER:AIRFARE", "Leader : Airfare"). Null when either half names
     * nothing.
     */
    static FiledUnder filedAs(final SpendCategories categories, final String value) {
        final String text = Util.trimToNull(value);
        if (text == null) {
            return null;
        }
        final String whole = categories.idOf(text);
        final int at = text.indexOf(SpendCategories.PART_SEPARATOR);
        if (whole != null || at < 0) {
            return (whole == null) ? null : new FiledUnder(whole, null);
        }
        final String category = categories.idOf(text.substring(0, at));
        final String part = categories.idOf(text.substring(at + 1));
        return (category == null || part == null) ? null : new FiledUnder(category, part);
    }

    /**
     * What a form's two fields name: its Category (an id or a name, or the joined REST value) and, when the
     * Sub-category field holds one, that sub-category in its place. Null when either names nothing in the list.
     */
    static FiledUnder filedAs(final SpendCategories categories, final String category, final String part) {
        final FiledUnder filed = filedAs(categories, category);
        final String typedPart = Util.trimToNull(part);
        if (filed == null || typedPart == null) {
            return filed;
        }
        final String partId = categories.idOf(typedPart);
        return (partId == null) ? null : new FiledUnder(filed.category(), partId);
    }

    /**
     * Whether a line may be saved with this sub-category: none; any category that is not Split, under a category
     * that is; or the very pair the line already stores ({@code storedCategory}, {@code storedPart}), whose
     * categories were changed since: an edit of something else must never re-file a line.
     */
    static boolean partAllowed(final SpendCategories categories, final FiledUnder filed, final String storedCategory,
            final String storedPart) {
        if (filed.part() == null) {
            return true;
        }
        final boolean kept = filed.category().equals(storedCategory) && filed.part().equals(storedPart);
        return kept || (categories.twoPart(filed.category()) && categories.canBeSub(filed.part()));
    }

    /**
     * Whether a per-person budget line may be saved under this category: any that is not Split, or the very
     * category the line already stores ({@code storedCategory}), made Split since. The one writing of the rule,
     * for the line's own save and for putting an open form right after the list was saved under it.
     */
    static boolean extraAllowed(final SpendCategories categories, final FiledUnder filed,
            final String storedCategory) {
        return !categories.twoPart(filed.category()) || filed.category().equals(storedCategory);
    }

    /**
     * A Category menu, in menu order: every category the menus offer (a Split one only when {@code withSplit}),
     * value = the id. A hidden one, a Split one the menu leaves out, or an id the list does not know is offered
     * only when it is {@code current}, the form's own value, since a menu without its value posts its first option.
     */
    static List<Choice> topChoices(final SpendCategories categories, final String current, final boolean withSplit) {
        final List<Choice> choices = new ArrayList<>();
        final String own = Util.trimToNull(current);
        boolean offered = own == null;
        for (final SpendCategory category : categories.all()) {
            final boolean mine = category.id().equals(own);
            if (mine || (!category.hidden() && (withSplit || !category.twoPart()))) {
                choices.add(choice(category.id(), categories.label(category.id())));
                offered |= mine;
            }
        }
        if (!offered) {
            choices.add(choice(own, categories.label(own)));
        }
        return choices;
    }

    /**
     * The Sub-category menu of both line dialogs, after the page's own "None": every category that is neither
     * Split nor hidden, and the form's own value when it is neither (it was chosen before the list changed).
     */
    public List<Choice> subChoices(final String tripId, final String current) {
        final SpendCategories categories = forTripId(tripId);
        final List<Choice> choices = new ArrayList<>();
        final String own = Util.trimToNull(current);
        boolean offered = own == null;
        for (final SpendCategory category : categories.subs()) {
            choices.add(choice(category.id(), categories.label(category.id())));
            offered |= category.id().equals(own);
        }
        if (!offered) {
            choices.add(choice(own, categories.label(own)));
        }
        return choices;
    }

    /**
     * Whether a line dialog shows its Sub-category menu: its category is Split, or the form still holds a
     * sub-category (a line filed before its category stopped being Split keeps it until the category is changed).
     */
    public boolean subShown(final String tripId, final String category, final String part) {
        final SpendCategories categories = forTripId(tripId);
        final FiledUnder filed = filedAs(categories, category);
        return Util.trimToNull(part) != null || (filed != null && categories.twoPart(filed.category()));
    }

    /**
     * The sentence under a line dialog's Sub-category menu: that the chosen category usually goes under its
     * default ("Leader" usually goes under "Airfare"), or that it has none; empty for a value naming no category.
     */
    public String subHint(final String tripId, final String category) {
        final SpendCategories categories = forTripId(tripId);
        final FiledUnder filed = filedAs(categories, category);
        if (filed == null) {
            return "";
        }
        final String name = categories.label(filed.category());
        final String sub = categories.defaultSub(filed.category());
        return (sub == null) ? Text.get("feedback.spendCategories.subNoUsual", name)
                : Text.get("feedback.spendCategories.subUsual", name, categories.label(sub));
    }

    /**
     * The category the open line dialog holds, which the editor then shows first: the expense dialog's on the
     * expense report, the line dialog's on the budget (each page parks only its own form, so one is null).
     */
    public String heldCategory(final ExpenseForm expense, final LineForm line) {
        if (expense != null) {
            return expense.getCategory();
        }
        return (line == null) ? null : line.getCategory();
    }

    // ================================================================== the editor

    /**
     * The editor's form for this trip's organization, read uncached, showing the category {@code selectId} names
     * (the one the line dialog holds) or else the first; null for a caller who may not edit the list.
     */
    public ListForm editForm(final String tripId, final String selectId) {
        if (!canEdit(tripId)) {
            return null;
        }
        final Organization org = orgOf(gate.viewableTrip(tripId), Cached.NO);
        if (org == null) {
            return null;
        }
        final ListForm form = new ListForm();
        form.setOrgId(org.getId().getValue());
        form.setOrgName(org.getName());
        form.setVersion(org.getVersion());
        form.setOpened(new ArrayList<>(SpendCategories.of(org).all()));
        for (final SpendCategory category : SpendCategories.of(org).all()) {
            form.getRows().add(rowOf(category));
        }
        final String wanted = SpendCategories.of(org).idOf(selectId);
        form.setSelectedId((form.row(wanted) != null) ? wanted : form.getRows().get(0).getId());
        return form;
    }

    private static Row rowOf(final SpendCategory category) {
        final Row row = new Row();
        row.setId(category.id());
        row.setName(category.name());
        row.setCode(category.code());
        row.setTwoPart(category.twoPart());
        row.setOwnPartId(category.ownPartId());
        row.setHidden(category.hidden());
        return row;
    }

    /** Shows another category's details. A category being added and still unnamed is dropped, as Cancel would. */
    public void select(final ListForm form, final String rowId) {
        if (form == null || form.row(rowId) == null) {
            return;
        }
        endRename(form);
        form.setSelectedId((form.row(rowId) == null) ? form.getSelectedId() : rowId);
        form.setProblem(null);
    }

    /** Adds a category at the end and asks for its name; nothing is saved until Save. */
    public void add(final ListForm form) {
        if (form == null) {
            return;
        }
        endRename(form);
        if (form.getRows().size() >= MAX_CATEGORIES) {
            form.setProblem(Text.get("feedback.spendCategories.tooMany", MAX_CATEGORIES));
            return;
        }
        final Row row = new Row();
        row.setId(UUID.randomUUID().toString());
        row.setAdded(true);
        form.getRows().add(row);
        form.setSelectedId(row.getId());
        form.setRenaming(true);
        form.setNameTry(null);
        form.setProblem(null);
    }

    /** Opens the selected category's name for typing. */
    public void startRename(final ListForm form) {
        final Row row = (form == null) ? null : form.getSelected();
        if (row != null) {
            form.setRenaming(true);
            form.setNameTry(row.getName());
            form.setProblem(null);
        }
    }

    /**
     * Takes the typed name as the selected category's (Rename, or Add for a new one). Refused, with the reason on
     * {@code form.problem} and the name still open, when it is blank, too long, or another category's: two names
     * cannot be swapped to reorder the menus, which would mislabel every line already filed (owner, 2026-12-24).
     */
    public boolean applyRename(final ListForm form) {
        final Row row = (form == null) ? null : form.getSelected();
        if (row == null) {
            return false;
        }
        final String name = Util.trimToNull(form.getNameTry());
        final String problem = nameProblem(form, row, name);
        if (problem != null) {
            form.setProblem(problem);
            return false;
        }
        row.setName(name);
        form.setRenaming(false);
        form.setNameTry(null);
        form.setProblem(null);
        return true;
    }

    private static String nameProblem(final ListForm form, final Row row, final String name) {
        if (name == null) {
            return Text.get("feedback.spendCategories.nameRequired");
        }
        if (name.length() > MAX_NAME) {
            return Text.get("feedback.spendCategories.tooLong", MAX_NAME, MAX_CODE);
        }
        for (final Row other : form.getRows()) {
            if (other != row && other.getName() != null && other.getName().trim().equalsIgnoreCase(name)) {
                return Text.get("feedback.spendCategories.duplicate", other.getName().trim());
            }
        }
        return null;
    }

    /** Leaves the name as it was; a category being added and never named is dropped. */
    public void cancelRename(final ListForm form) {
        if (form != null) {
            endRename(form);
            form.setProblem(null);
        }
    }

    private static void endRename(final ListForm form) {
        final Row row = form.getSelected();
        if (form.isRenaming() && row != null && row.isAdded() && Util.trimToNull(row.getName()) == null) {
            final int at = form.getRows().indexOf(row);
            form.getRows().remove(row);
            form.setSelectedId(form.getRows().get(Math.max(0, at - 1)).getId());
        }
        form.setRenaming(false);
        form.setNameTry(null);
    }

    /** The selected category's name when the editor opened, when it differs from its name now; null otherwise. */
    public String renamedFrom(final ListForm form) {
        final Row row = (form == null) ? null : form.getSelected();
        final SpendCategory was = (row == null) ? null : openedAs(form, row.getId());
        return (was == null || was.name() == null || was.name().equals(Util.trimToNull(row.getName()))) ? null
                : was.name();
    }

    /** Gives the selected category back the name it had when the editor opened. */
    public void undoRename(final ListForm form) {
        final String was = renamedFrom(form);
        if (was != null) {
            form.getSelected().setName(was);
            form.setProblem(null);
        }
    }

    private static SpendCategory openedAs(final ListForm form, final String id) {
        for (final SpendCategory category : form.getOpened()) {
            if (category.id().equals(id)) {
                return category;
            }
        }
        return null;
    }

    /** Moves the selected category one place up ({@code -1}) or down ({@code 1}) in the menus. */
    public void move(final ListForm form, final int delta) {
        final Row row = (form == null) ? null : form.getSelected();
        if (row != null) {
            moveTo(form, row.getId(), form.getRows().indexOf(row) + delta);
        }
    }

    /**
     * Puts a category at a place in the list (0 = first), as a drag does. The category is named by id and the
     * place is clamped, so a list that another click changed meanwhile moves the right row or none.
     */
    public void moveTo(final ListForm form, final String rowId, final int index) {
        final Row row = (form == null) ? null : form.row(rowId);
        if (row == null) {
            return;
        }
        final List<Row> rows = form.getRows();
        rows.remove(row);
        rows.add(Math.max(0, Math.min(rows.size(), index)), row);
        form.setProblem(null);
    }

    /** Move up in the editor: the selected category goes one place earlier in the menus. */
    public void moveUp(final ListForm form) {
        move(form, -1);
    }

    /** Move down in the editor: the selected category goes one place later in the menus. */
    public void moveDown(final ListForm form) {
        move(form, 1);
    }

    /**
     * A drag's drop, as the page's script sends it: the dragged category's id and the place it lands at among the
     * OTHER categories (0 = first), a number in text. Text that is no number moves nothing.
     */
    public void dragTo(final ListForm form, final String rowId, final String index) {
        final String place = Util.trimToNull(index);
        if (place != null && place.chars().allMatch(Character::isDigit) && place.length() < 6) {
            moveTo(form, rowId, Integer.parseInt(place));
        }
    }

    /** The selected category's place in the menus, counted from 1. */
    public int position(final ListForm form) {
        return (form == null) ? 0 : form.getRows().indexOf(form.getSelected()) + 1;
    }

    /** Tidies the selected row after its Split box was ticked or cleared: only a Split category has a default. */
    public void splitChanged(final ListForm form) {
        final Row row = (form == null) ? null : form.getSelected();
        if (row != null && !row.isTwoPart()) {
            row.setOwnPartId(null);
        }
    }

    /**
     * What the "Default sub-category" menu of the selected Split category offers after the page's own "None": every
     * other named category that is neither Split nor hidden, as the editor currently holds them (one added a moment
     * ago included), and its current default whatever that has become, since a menu without its value posts its
     * first option.
     */
    public List<Choice> defaultChoices(final ListForm form) {
        final List<Choice> choices = new ArrayList<>();
        final Row selected = (form == null) ? null : form.getSelected();
        if (selected == null) {
            return choices;
        }
        final String own = Util.trimToNull(selected.getOwnPartId());
        for (final Row row : form.getRows()) {
            final boolean mine = row.getId().equals(own);
            final boolean offered = !row.isTwoPart() && !row.isHidden();
            if (row != selected && Util.trimToNull(row.getName()) != null && (mine || offered)) {
                choices.add(choice(row.getId(), row.getName().trim()));
            }
        }
        return choices;
    }

    /**
     * What ticking Split on the selected category will cost, said before the save: the Split categories whose
     * default it is lose that default, since a Split category is never a sub-category. Null when there is none.
     */
    public String splitNote(final ListForm form) {
        final Row selected = (form == null) ? null : form.getSelected();
        if (selected == null || !selected.isTwoPart()) {
            return null;
        }
        final List<String> users = new ArrayList<>();
        for (final Row row : form.getRows()) {
            if (row != selected && row.isTwoPart() && selected.getId().equals(row.getOwnPartId())) {
                users.add(nameOr(row));
            }
        }
        return users.isEmpty() ? null : Text.get("feedback.spendCategories.splitStripsDefault", users.size(),
                nameOr(selected), String.join(", ", users));
    }

    private static String nameOr(final Row row) {
        final String name = Util.trimToNull(row.getName());
        return (name == null) ? "" : name;
    }

    /**
     * What Save would change, for the editor's footer ("Not saved yet: 1 rename, a new order."), or that nothing
     * has changed yet.
     */
    public String pending(final ListForm form) {
        if (form == null) {
            return "";
        }
        int renames = 0;
        int added = 0;
        int other = 0;
        final List<String> keptOrder = new ArrayList<>();
        for (final Row row : form.getRows()) {
            final SpendCategory was = openedAs(form, row.getId());
            if (was == null) {
                added += (Util.trimToNull(row.getName()) == null) ? 0 : 1;
                continue;
            }
            keptOrder.add(row.getId());
            renames += Objects.equals(was.name(), Util.trimToNull(row.getName())) ? 0 : 1;
            other += sameDetails(was, row) ? 0 : 1;
        }
        final List<String> parts = new ArrayList<>();
        addPart(parts, "feedback.spendCategories.pendingRenames", renames);
        addPart(parts, "feedback.spendCategories.pendingAdded", added);
        if (!keptOrder.equals(form.getOpened().stream().map(SpendCategory::id).toList())) {
            parts.add(Text.get("feedback.spendCategories.pendingOrder"));
        }
        addPart(parts, "feedback.spendCategories.pendingOther", other);
        return parts.isEmpty() ? Text.get("feedback.spendCategories.pendingNone")
                : Text.get("feedback.spendCategories.pending", String.join(", ", parts));
    }

    private static void addPart(final List<String> parts, final String key, final int count) {
        if (count > 0) {
            parts.add(Text.get(key, count));
        }
    }

    private static boolean sameDetails(final SpendCategory was, final Row row) {
        final String own = row.isTwoPart() ? Util.trimToNull(row.getOwnPartId()) : null;
        return Objects.equals(was.code(), Util.trimToNull(row.getCode())) && was.twoPart() == row.isTwoPart()
                && Objects.equals(was.ownPartId(), own) && was.hidden() == row.isHidden();
    }

    /**
     * Saves the editor's list onto the trip's organization; a refusal lands on {@code form.problem} and nothing is
     * saved. On success the form is read again, so it shows the saved list at its new version.
     */
    public boolean save(final String tripId, final ListForm form) {
        if (form == null) {
            return false;
        }
        if (!canEdit(tripId)) {
            form.setProblem(Text.get("feedback.spendCategories.notAllowed"));
            return false;
        }
        if (!nameSettled(form)) {
            return false;
        }
        final List<SpendCategory> categories = new ArrayList<>();
        final String problem = problemOf(form, categories);
        if (problem != null) {
            form.setProblem(problem);
            return false;
        }
        final OrgCommands orgs = orgs();
        final Organization fresh = orgOf(gate.viewableTrip(tripId), Cached.NO);
        if (fresh == null || !fresh.getId().getValue().equals(form.getOrgId())
                || !SpendCategories.of(fresh).all().equals(form.getOpened())) {
            form.setProblem(Text.get("feedback.spendCategories.changed"));
            return false;
        }
        fresh.setSpendCategories(categories);
        if (!orgs.saveAuthorized(fresh)) {
            form.setProblem(Text.get("feedback.spendCategories.notSaved"));
            return false;
        }
        final ListForm saved = editForm(tripId, form.getSelectedId());
        form.setVersion((saved == null) ? fresh.getVersion() : saved.getVersion());
        form.setRows((saved == null) ? form.getRows() : saved.getRows());
        form.setOpened((saved == null) ? form.getOpened() : saved.getOpened());
        form.setProblem(null);
        return true;
    }

    /**
     * Settles a name still open when Save is pressed. A new category takes the typed name (or is dropped when it
     * has none). An existing one whose typed name differs is REFUSED: a rename goes through its own button, whose
     * warning says what it does to the lines already filed, and Save must not apply one nobody confirmed.
     */
    private boolean nameSettled(final ListForm form) {
        final Row row = form.getSelected();
        if (!form.isRenaming() || row == null) {
            return true;
        }
        final String typed = Util.trimToNull(form.getNameTry());
        if (row.isAdded()) {
            if (typed == null) {
                endRename(form);
                return true;
            }
            return applyRename(form);
        }
        if (typed != null && !typed.equals(Util.trimToNull(row.getName()))) {
            form.setProblem(Text.get("feedback.spendCategories.finishRename"));
            return false;
        }
        endRename(form);
        return true;
    }

    /** Why the editor's list cannot be saved, else null with the list to save in {@code out}. */
    static String problemOf(final ListForm form, final List<SpendCategory> out) {
        final List<Row> rows = new ArrayList<>();
        for (final Row row : form.getRows()) {
            if (!(row.isAdded() && Util.trimToNull(row.getName()) == null && Util.trimToNull(row.getCode()) == null)) {
                rows.add(row);
            }
        }
        if (rows.size() > MAX_CATEGORIES) {
            return Text.get("feedback.spendCategories.tooMany", MAX_CATEGORIES);
        }
        final Set<String> ids = new HashSet<>();
        final Set<String> subs = new HashSet<>();
        final Set<String> names = new HashSet<>();
        for (final Row row : rows) {
            final String name = Util.trimToNull(row.getName());
            if (name == null) {
                return Text.get("feedback.spendCategories.nameRequired");
            }
            if (name.length() > MAX_NAME || (row.getCode() != null && row.getCode().trim().length() > MAX_CODE)) {
                return Text.get("feedback.spendCategories.tooLong", MAX_NAME, MAX_CODE);
            }
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                return Text.get("feedback.spendCategories.duplicate", name);
            }
            if (row.isCatchAll() && (row.isHidden() || row.isTwoPart())) {
                return Text.get("feedback.spendCategories.catchAll", name);
            }
            ids.add(row.getId());
            if (!row.isTwoPart()) {
                subs.add(row.getId());
            }
        }
        for (final Row row : rows) {
            // A default that is no longer a category a line may name (it was made Split, which the editor warned
            // of before this save) is dropped, never refused: the tick is the newer decision.
            final String own = Util.trimToNull(row.getOwnPartId());
            out.add(new SpendCategory(row.getId(), row.getName(), row.getCode(), row.isTwoPart(),
                    subs.contains(own) ? own : null, row.isHidden()));
        }
        return ids.contains(SpendCategories.GENERAL) ? null : Text.get("feedback.spendCategories.changed");
    }

    private OrgCommands orgs() {
        return new OrgCommands(callerSource);
    }
}
