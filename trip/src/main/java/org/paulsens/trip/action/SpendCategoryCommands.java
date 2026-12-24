package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.paulsens.trip.action.BudgetViews.Choice;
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
 * budget and expense lines are filed under ({@link SpendCategories}), read for a trip, and edited from the
 * category menu of either page (owner, 2026-12-23: "edit the list ... while selecting a value").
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
     * The editor: every category as a row, in menu order, and the list as it was when the editor opened. A save is
     * refused only when the organization's list changed since then, never for an unrelated save of the row (brand
     * colors, site pages): that would refuse a treasurer's typing for nothing.
     */
    @Data
    @NoArgsConstructor
    public static final class ListForm implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        /** The organization the list was read from: a trip moved meanwhile must not overwrite another's list. */
        private String orgId;
        private long version;
        /** The organization's list when the editor opened. */
        private List<SpendCategory> opened = new ArrayList<>();
        private List<Row> rows = new ArrayList<>();
        /** Why the last save was refused, shown inside the editor. */
        private String problem;
    }

    /** One category in the editor. A row added in the editor already has its id, so it can be chosen as a part. */
    @Data
    @NoArgsConstructor
    public static final class Row implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String id;
        private String name;
        private String code;
        private boolean twoPart;
        private String sharedPartId;
        private String ownPartId;
        private boolean hidden;
        /** Added in this editor and never saved: dropped again when left blank. */
        private boolean added;

        /** The catch-all: renamed freely, never hidden, since unknown and missing categories are filed under it. */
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

    // ================================================================== the editor

    /** The editor's form for this trip's organization, read uncached; null for a caller who may not edit it. */
    public ListForm editForm(final String tripId) {
        if (!canEdit(tripId)) {
            return null;
        }
        final Organization org = orgOf(gate.viewableTrip(tripId), Cached.NO);
        if (org == null) {
            return null;
        }
        final ListForm form = new ListForm();
        form.setOrgId(org.getId().getValue());
        form.setVersion(org.getVersion());
        form.setOpened(new ArrayList<>(SpendCategories.of(org).all()));
        for (final SpendCategory category : SpendCategories.of(org).all()) {
            form.getRows().add(rowOf(category));
        }
        return form;
    }

    private static Row rowOf(final SpendCategory category) {
        final Row row = new Row();
        row.setId(category.id());
        row.setName(category.name());
        row.setCode(category.code());
        row.setTwoPart(category.twoPart());
        row.setSharedPartId(category.sharedPartId());
        row.setOwnPartId(category.ownPartId());
        row.setHidden(category.hidden());
        return row;
    }

    /** Adds a blank category at the end of the editor; nothing is saved until Save. */
    public void addRow(final ListForm form) {
        if (form != null) {
            final Row row = new Row();
            row.setId(UUID.randomUUID().toString());
            row.setAdded(true);
            form.getRows().add(row);
            form.setProblem(null);
        }
    }

    /**
     * What a two-part row's part menus offer after the page's own "None": every other category with a name, as the
     * editor currently holds them (a category added a moment ago included). A two-part one is offered too, though
     * Save refuses it as a part: leaving it out would make a menu whose part was just made two-part post "None",
     * quietly unlinking the part instead of saying why.
     */
    public List<Choice> partChoices(final ListForm form, final String rowId) {
        final List<Choice> choices = new ArrayList<>();
        if (form != null) {
            for (final Row row : form.getRows()) {
                if (!row.getId().equals(rowId) && Util.trimToNull(row.getName()) != null) {
                    choices.add(choice(row.getId(), row.getName().trim()));
                }
            }
        }
        return choices;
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
        final ListForm saved = editForm(tripId);
        form.setVersion((saved == null) ? fresh.getVersion() : saved.getVersion());
        form.setRows((saved == null) ? form.getRows() : saved.getRows());
        form.setProblem(null);
        return true;
    }

    /**
     * Whether the list is open in the dialog, which then refuses its own Save (the list's problem says why): the
     * dialog's Save would close the list and quietly drop what was typed in it.
     */
    public boolean stillOpen(final ListForm form) {
        if (form == null) {
            return false;
        }
        form.setProblem(Text.get("feedback.spendCategories.closeListFirst"));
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
        final Set<String> oneParts = new HashSet<>();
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
                oneParts.add(row.getId());
            }
        }
        for (final Row row : rows) {
            if (row.isTwoPart() && !(isPart(row.getSharedPartId(), oneParts) && isPart(row.getOwnPartId(), oneParts))) {
                return Text.get("feedback.spendCategories.badPart", row.getName().trim());
            }
            out.add(new SpendCategory(row.getId(), row.getName(), row.getCode(), row.isTwoPart(),
                    row.getSharedPartId(), row.getOwnPartId(), row.isHidden()));
        }
        return ids.contains(SpendCategories.GENERAL) ? null : Text.get("feedback.spendCategories.changed");
    }

    /** A part is optional, and when given it is a one-part category of the same list. */
    private static boolean isPart(final String partId, final Set<String> oneParts) {
        final String id = Util.trimToNull(partId);
        return id == null || oneParts.contains(id);
    }

    private OrgCommands orgs() {
        return new OrgCommands(callerSource);
    }
}
