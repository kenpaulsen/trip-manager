package org.paulsens.trip.model;

import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An organization's spending categories as one read-only snapshot: built once per page, PDF or API call from the
 * {@link Organization} row and asked for every label, code and Split rule. Nothing here is stored.
 *
 * <p>An organization whose row holds no list reads {@link #legacy()}: every category that was fixed before
 * organizations had their own, plus Airfare, with Scholarships and Leader expenses Split and starting on Airfare
 * (owner, 2026-12-23). Nothing is written until an admin first saves the list, so existing reports
 * read exactly as before. A NEW organization is created with {@link #newOrganization()} stored on its row.
 *
 * <p>An id that is not in the list (a line copied from another organization's trip, a trip moved between
 * organizations) reads as the catch-all {@link #GENERAL}: never a blank cell and never an exception.
 */
public final class SpendCategories implements Serializable {
    // Built per request and never meant for a scope, but Serializable like every model type, so a page that parks
    // one by mistake cannot break the session save.
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** The catch-all ("Other", "Misc"): what a line with no category, or an unknown one, is filed under. */
    public static final String GENERAL = "GENERAL";
    /** What an expense matched to a budget lodging line is filed under. */
    public static final String LODGING = "LODGING";
    public static final String AIRFARE = "AIRFARE";
    public static final String LEADER = "LEADER";
    public static final String SCHOLARSHIP = "SCHOLARSHIP";
    /** Between a Split category and its sub-category, in a typed value ({@code LEADER:AIRFARE}) and its label. */
    public static final String PART_SEPARATOR = ":";

    private static final List<SpendCategory> LEGACY = List.of(
            SpendCategory.of("TRANSPORTATION", "Transportation"),
            SpendCategory.of("GUIDE", "Guide"),
            SpendCategory.of("SUPPLIES", "Supplies"),
            SpendCategory.of("TIPS", "Tips"),
            SpendCategory.split(SCHOLARSHIP, "Scholarships", AIRFARE),
            SpendCategory.split(LEADER, "Leader expenses", AIRFARE),
            SpendCategory.of(AIRFARE, "Airfare"),
            SpendCategory.of(LODGING, "Lodging"),
            SpendCategory.of("POSTAGE", "Postage"),
            SpendCategory.of("MEALS", "Meals"),
            SpendCategory.of(GENERAL, "Other"));

    private static final List<SpendCategory> NEW_ORGANIZATION = List.of(
            SpendCategory.of(AIRFARE, "Airfare"),
            SpendCategory.of(LODGING, "Lodging"),
            SpendCategory.split(LEADER, "Leader", AIRFARE),
            SpendCategory.of(GENERAL, "Misc"));

    private final List<SpendCategory> all;
    private final Map<String, SpendCategory> byId = new LinkedHashMap<>();

    private SpendCategories(final List<SpendCategory> categories) {
        final List<SpendCategory> kept = new ArrayList<>();
        for (final SpendCategory category : categories) {
            if (category != null && category.id() != null && !byId.containsKey(category.id())) {
                byId.put(category.id(), category);
                kept.add(category);
            }
        }
        if (!byId.containsKey(GENERAL)) {
            // A hand-edited row without the catch-all must still file an unknown id somewhere.
            final SpendCategory other = SpendCategory.of(GENERAL, "Other");
            byId.put(GENERAL, other);
            kept.add(other);
        }
        this.all = Collections.unmodifiableList(kept);
    }

    /** The organization's list; {@link #legacy()} for a null organization or one that never saved a list. */
    public static SpendCategories of(final Organization org) {
        final List<SpendCategory> stored = (org == null) ? null : org.getSpendCategories();
        return new SpendCategories((stored == null || stored.isEmpty()) ? LEGACY : stored);
    }

    /**
     * The list an explicit set of categories makes. For this package's tests only: the application reads a list
     * through {@link #of(Organization)}, and the editor checks an edit row by row before it saves.
     */
    static SpendCategories of(final List<SpendCategory> categories) {
        return new SpendCategories((categories == null || categories.isEmpty()) ? LEGACY : categories);
    }

    /** What an organization that never saved a list reads. */
    public static SpendCategories legacy() {
        // A new snapshot each time, never a shared one: a snapshot is Serializable, and a shared instance would be
        // a serializable singleton (SpotBugs SING_SINGLETON_IMPLEMENTS_SERIALIZABLE). It is a few small objects.
        return new SpendCategories(LEGACY);
    }

    /** What a new organization starts with: Airfare, Lodging, Leader (Split, starting on Airfare) and Misc. */
    public static List<SpendCategory> newOrganization() {
        return new ArrayList<>(NEW_ORGANIZATION);
    }

    /** Every category in menu order, hidden ones included. */
    public List<SpendCategory> all() {
        return all;
    }

    /** The category with this id, or null when the list has none. */
    public SpendCategory get(final String id) {
        return (id == null) ? null : byId.get(id);
    }

    /** The category with this id, or the catch-all for an unknown or missing id. */
    public SpendCategory resolve(final String id) {
        final SpendCategory found = get(id);
        return (found == null) ? byId.get(GENERAL) : found;
    }

    /** The id a line stores for this id: itself when the list knows it, else the catch-all. */
    public String known(final String id) {
        return resolve(id).id();
    }

    /** The category's name, as typed. */
    public String label(final String id) {
        return nameOf(resolve(id));
    }

    /** "Leader : Airfare" for a line that names a sub-category; the category alone without one. */
    public String label(final String id, final String partId) {
        final SpendCategory part = get(partId);
        return (part == null) ? label(id) : label(id) + " " + PART_SEPARATOR + " " + nameOf(part);
    }

    /** The accounting code a line shows: its sub-category's, else its category's (owner, 2026-12-23); null = none. */
    public String code(final String id, final String partId) {
        final SpendCategory part = get(partId);
        return (part != null && part.code() != null) ? part.code() : resolve(id).code();
    }

    /** Whether the category is Split: its lines name a sub-category, and its budget line may be typed as two parts. */
    public boolean twoPart(final String id) {
        return resolve(id).twoPart();
    }

    /**
     * The id a typed value names, for the REST API and the forms: an id (case ignored, so the old enum names keep
     * working) or a category's name (case ignored); null when it names none.
     */
    public String idOf(final String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        final String wanted = text.trim();
        for (final SpendCategory category : all) {
            if (category.id().equalsIgnoreCase(wanted)) {
                return category.id();
            }
        }
        final String lower = wanted.toLowerCase(Locale.ROOT);
        for (final SpendCategory category : all) {
            if (category.name() != null && category.name().toLowerCase(Locale.ROOT).equals(lower)) {
                return category.id();
            }
        }
        return null;
    }

    /**
     * Whether a line may name this id as its sub-category: a category of the list that is not itself Split, so a
     * sub-category never has one of its own (owner, 2026-12-24).
     */
    public boolean canBeSub(final String id) {
        final SpendCategory category = get(id);
        return category != null && !category.twoPart();
    }

    /**
     * The sub-category a NEW line of this category starts on: a Split category's default, when it is still one a
     * line may name and the menus still offer it; null otherwise. Never applied to a line already saved.
     */
    public String defaultSub(final String id) {
        final SpendCategory base = get(id);
        final SpendCategory sub = (base == null || !base.twoPart()) ? null : get(base.ownPartId());
        return (sub == null || sub.twoPart() || sub.hidden()) ? null : sub.id();
    }

    /** What a Sub-category menu offers, in menu order: every category that is neither Split nor hidden. */
    public List<SpendCategory> subs() {
        final List<SpendCategory> subs = new ArrayList<>();
        for (final SpendCategory category : all) {
            if (!category.twoPart() && !category.hidden()) {
                subs.add(category);
            }
        }
        return subs;
    }

    private static String nameOf(final SpendCategory category) {
        return (category.name() == null) ? category.id() : category.name();
    }
}
