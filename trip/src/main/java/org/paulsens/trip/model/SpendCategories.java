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
 * {@link Organization} row and asked for every label, code and two-part rule. Nothing here is stored.
 *
 * <p>An organization whose row holds no list reads {@link #legacy()}: every category that was fixed before
 * organizations had their own, plus Airfare, with Scholarships and Leader expenses filed in two parts as Lodging
 * and Airfare (owner, 2026-12-23). Nothing is written until an admin first saves the list, so existing reports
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
    /** Between a two-part category and its part, in a menu value ({@code LEADER:AIRFARE}) and its label. */
    public static final String PART_SEPARATOR = ":";

    private static final List<SpendCategory> LEGACY = List.of(
            SpendCategory.of("TRANSPORTATION", "Transportation"),
            SpendCategory.of("GUIDE", "Guide"),
            SpendCategory.of("SUPPLIES", "Supplies"),
            SpendCategory.of("TIPS", "Tips"),
            SpendCategory.twoPart(SCHOLARSHIP, "Scholarships", LODGING, AIRFARE),
            SpendCategory.twoPart(LEADER, "Leader expenses", LODGING, AIRFARE),
            SpendCategory.of(AIRFARE, "Airfare"),
            SpendCategory.of(LODGING, "Lodging"),
            SpendCategory.of("POSTAGE", "Postage"),
            SpendCategory.of("MEALS", "Meals"),
            SpendCategory.of(GENERAL, "Other"));

    private static final List<SpendCategory> NEW_ORGANIZATION = List.of(
            SpendCategory.of(AIRFARE, "Airfare"),
            SpendCategory.of(LODGING, "Lodging"),
            SpendCategory.twoPart(LEADER, "Leader", LODGING, AIRFARE),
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

    /** The list an explicit set of categories makes (an edit being checked before it is saved). */
    public static SpendCategories of(final List<SpendCategory> categories) {
        return new SpendCategories((categories == null || categories.isEmpty()) ? LEGACY : categories);
    }

    /** What an organization that never saved a list reads. */
    public static SpendCategories legacy() {
        // A new snapshot each time, never a shared one: a snapshot is Serializable, and a shared instance would be
        // a serializable singleton (SpotBugs SING_SINGLETON_IMPLEMENTS_SERIALIZABLE). It is a few small objects.
        return new SpendCategories(LEGACY);
    }

    /** What a new organization starts with: Airfare, Lodging, Leader (in two parts) and Misc. */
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

    /** "Leader : Airfare" for an expense filed under one part of a two-part category; the base alone without one. */
    public String label(final String id, final String partId) {
        final SpendCategory part = get(partId);
        return (part == null) ? label(id) : label(id) + " " + PART_SEPARATOR + " " + nameOf(part);
    }

    /** The accounting code an expense shows: its part's, else its category's (owner, 2026-12-23); null = none. */
    public String code(final String id, final String partId) {
        final SpendCategory part = get(partId);
        return (part != null && part.code() != null) ? part.code() : resolve(id).code();
    }

    /** Whether a budget line of this category may be typed as two parts. */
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
     * The parts an expense of this category may be filed under, own part first; empty for a one-part category. A
     * hidden part is left out, as a hidden category is from every menu.
     */
    public List<SpendCategory> partsOf(final String id) {
        final SpendCategory base = get(id);
        final List<SpendCategory> parts = new ArrayList<>();
        if (base != null && base.twoPart()) {
            addPart(parts, base.ownPartId());
            addPart(parts, base.sharedPartId());
        }
        return parts;
    }

    private void addPart(final List<SpendCategory> parts, final String partId) {
        final SpendCategory part = get(partId);
        if (part != null && !part.hidden() && !parts.contains(part)) {
            parts.add(part);
        }
    }

    private static String nameOf(final SpendCategory category) {
        return (category.name() == null) ? category.id() : category.name();
    }
}
