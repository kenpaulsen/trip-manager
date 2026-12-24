package org.paulsens.trip.model;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * {@link SpendCategories} and {@link SpendCategory}: which list an organization reads, and every label, code and
 * Split answer the pages, the PDF and the REST API ask of it.
 */
public class SpendCategoriesTest {

    private static List<String> ids(final SpendCategories categories) {
        return categories.all().stream().map(SpendCategory::id).toList();
    }

    @Test
    public void anOrganizationThatNeverSavedAListReadsTheOldOne() {
        assertEquals(ids(SpendCategories.legacy()), List.of("TRANSPORTATION", "GUIDE", "SUPPLIES", "TIPS",
                SpendCategories.SCHOLARSHIP, SpendCategories.LEADER, SpendCategories.AIRFARE, SpendCategories.LODGING,
                "POSTAGE", "MEALS", SpendCategories.GENERAL));
        assertEquals(SpendCategories.of((Organization) null).all(), SpendCategories.legacy().all());
        final Organization org = Organization.builder().name("Old org").build();
        assertEquals(SpendCategories.of(org).all(), SpendCategories.legacy().all(), "no list stored");
        org.setSpendCategories(new ArrayList<>());
        assertEquals(SpendCategories.of(org).all(), SpendCategories.legacy().all(), "an empty list is no list");
        assertEquals(SpendCategories.of((List<SpendCategory>) null).all(), SpendCategories.legacy().all());
        assertEquals(SpendCategories.of(List.of()).all(), SpendCategories.legacy().all());
        final SpendCategories legacy = SpendCategories.legacy();
        assertEquals(legacy.label(SpendCategories.GENERAL), "Other");
        assertEquals(legacy.label(SpendCategories.LEADER), "Leader expenses");
        assertTrue(legacy.twoPart(SpendCategories.SCHOLARSHIP));
        assertTrue(legacy.twoPart(SpendCategories.LEADER));
        assertFalse(legacy.twoPart("GUIDE"));
        assertEquals(legacy.defaultSub(SpendCategories.SCHOLARSHIP), SpendCategories.AIRFARE);
        assertEquals(legacy.defaultSub(SpendCategories.LEADER), SpendCategories.AIRFARE);
        assertNull(legacy.defaultSub("GUIDE"), "only a Split category has a default");
        assertEquals(legacy.subs().stream().map(SpendCategory::id).toList(), List.of("TRANSPORTATION", "GUIDE",
                "SUPPLIES", "TIPS", SpendCategories.AIRFARE, SpendCategories.LODGING, "POSTAGE", "MEALS",
                SpendCategories.GENERAL), "every category that is not Split, in menu order");
        assertThrowsOnWrite(legacy.all());
    }

    @Test
    public void aNewOrganizationStartsWithItsOwnShortList() {
        final List<SpendCategory> fresh = SpendCategories.newOrganization();
        assertEquals(fresh.stream().map(SpendCategory::id).toList(), List.of(SpendCategories.AIRFARE,
                SpendCategories.LODGING, SpendCategories.LEADER, SpendCategories.GENERAL));
        assertNotSame(SpendCategories.newOrganization(), fresh, "a copy each time: the caller may store it");
        fresh.clear();
        assertEquals(SpendCategories.newOrganization().size(), 4, "and changing a copy changes nothing");
        final Organization org = Organization.builder().name("New org").build();
        org.setSpendCategories(SpendCategories.newOrganization());
        final SpendCategories categories = SpendCategories.of(org);
        assertEquals(categories.label(SpendCategories.LEADER), "Leader");
        assertEquals(categories.label(SpendCategories.GENERAL), "Misc");
        assertEquals(categories.label(SpendCategories.LEADER, SpendCategories.AIRFARE), "Leader : Airfare");
        assertEquals(categories.label(SpendCategories.LEADER, SpendCategories.LODGING), "Leader : Lodging",
                "any category that is not Split may be the sub-category, not only the default");
        assertEquals(categories.defaultSub(SpendCategories.LEADER), SpendCategories.AIRFARE);
    }

    @Test
    public void anUnknownIdReadsAsTheCatchAll() {
        final SpendCategories categories = SpendCategories.of(SpendCategories.newOrganization());
        assertNull(categories.get("TRANSPORTATION"), "another list's category");
        assertNull(categories.get(null));
        assertEquals(categories.resolve("TRANSPORTATION").id(), SpendCategories.GENERAL);
        assertEquals(categories.resolve(null).id(), SpendCategories.GENERAL);
        assertEquals(categories.known("TRANSPORTATION"), SpendCategories.GENERAL);
        assertEquals(categories.known(SpendCategories.AIRFARE), SpendCategories.AIRFARE);
        assertEquals(categories.label("TRANSPORTATION"), "Misc", "never a blank cell");
        assertEquals(categories.label("TRANSPORTATION", "NOPE"), "Misc", "an unknown part is no part");
        assertFalse(categories.twoPart("TRANSPORTATION"));
        assertFalse(categories.canBeSub("TRANSPORTATION"), "an unknown id is no sub-category");
        assertFalse(categories.canBeSub(null));
        assertTrue(categories.canBeSub(SpendCategories.AIRFARE));
        assertFalse(categories.canBeSub(SpendCategories.LEADER), "a Split category is never a sub-category");
        assertNull(categories.defaultSub("TRANSPORTATION"));
        assertNull(categories.defaultSub(null));
    }

    @Test
    public void aStoredListWithoutTheCatchAllGetsOneAndDuplicatesAreDropped() {
        final SpendCategories categories = SpendCategories.of(Arrays.asList(
                SpendCategory.of("FOOD", "Food"), null, SpendCategory.of(null, "No id"),
                SpendCategory.of("FOOD", "Food again")));
        assertEquals(ids(categories), List.of("FOOD", SpendCategories.GENERAL));
        assertEquals(categories.label("FOOD"), "Food", "the first of a repeated id wins");
        assertEquals(categories.label("MISSING"), "Other", "the added catch-all");
        assertEquals(categories.resolve(SpendCategories.GENERAL), SpendCategory.of(SpendCategories.GENERAL, "Other"));
    }

    @Test
    public void theCodeIsTheSubCategorysElseTheCategorys() {
        final SpendCategories categories = SpendCategories.of(List.of(
                new SpendCategory("LEADER", "Leader", "LDR", true, "AIRFARE", false),
                new SpendCategory("AIRFARE", "Airfare", "AIR-1", false, null, false),
                SpendCategory.of("LODGING", "Lodging"),
                SpendCategory.of(SpendCategories.GENERAL, "Misc")));
        assertEquals(categories.code("LEADER", "AIRFARE"), "AIR-1", "the sub-category's own code");
        assertEquals(categories.code("LEADER", "LODGING"), "LDR", "a sub-category with none: the category's");
        assertEquals(categories.code("LEADER", null), "LDR");
        assertEquals(categories.code("LEADER", "NOPE"), "LDR");
        assertNull(categories.code("LODGING", null), "no code at all");
        assertNull(categories.code("UNKNOWN", null), "the catch-all has none");
    }

    @Test
    public void aNameShowsAsTypedAndANamelessCategoryShowsItsId() {
        final SpendCategories categories = SpendCategories.of(List.of(
                SpendCategory.of("X1", null), SpendCategory.split("BASE", "Base", "X1")));
        assertEquals(categories.label("X1"), "X1");
        assertEquals(categories.label("BASE", "X1"), "Base : X1");
        assertEquals(categories.defaultSub("BASE"), "X1");
    }

    @Test
    public void aTypedValueNamesAnIdOrAName() {
        final SpendCategories categories = SpendCategories.legacy();
        assertEquals(categories.idOf("LEADER"), SpendCategories.LEADER);
        assertEquals(categories.idOf(" leader "), SpendCategories.LEADER, "an id, case ignored");
        assertEquals(categories.idOf("Leader expenses"), SpendCategories.LEADER, "a name");
        assertEquals(categories.idOf("  OTHER "), SpendCategories.GENERAL, "a name, case ignored");
        assertNull(categories.idOf("Leader : Airfare"), "a part is the caller's to split");
        assertNull(categories.idOf("nope"));
        assertNull(categories.idOf(" "));
        assertNull(categories.idOf(null));
        final SpendCategories nameless = SpendCategories.of(List.of(SpendCategory.of("X1", null)));
        assertNull(nameless.idOf("Something"), "a nameless category matches by id only");
    }

    @Test
    public void aDefaultThatCannotBeChosenIsNoDefault() {
        final SpendCategories categories = SpendCategories.of(List.of(
                SpendCategory.split("BASE", "Base", "AIR"), SpendCategory.split("FUND", "Fund", "BASE"),
                SpendCategory.split("LOST", "Lost", "GONE"), SpendCategory.split("NONE", "None", null),
                SpendCategory.of("STAY", "Stay"), new SpendCategory("AIR", "Air", null, false, null, true)));
        assertNull(categories.defaultSub("BASE"), "a hidden default is not offered, so no new line starts on it");
        assertNull(categories.defaultSub("FUND"), "a default that was made Split");
        assertNull(categories.defaultSub("LOST"), "a default the list no longer has");
        assertNull(categories.defaultSub("NONE"));
        assertEquals(categories.subs().stream().map(SpendCategory::id).toList(),
                List.of("STAY", SpendCategories.GENERAL), "neither Split nor hidden");
        assertTrue(categories.canBeSub("AIR"), "a hidden one is still allowed on the line that already names it");
        assertEquals(categories.label("BASE", "AIR"), "Base : Air", "a line filed under it keeps its label");
    }

    @Test
    public void aHiddenCategoryStillLabelsAndResolves() {
        final SpendCategories categories = SpendCategories.of(List.of(
                new SpendCategory("OLD", "Old stuff", "OLD-1", false, null, true),
                SpendCategory.of(SpendCategories.GENERAL, "Misc")));
        assertTrue(categories.get("OLD").hidden());
        assertEquals(categories.label("OLD"), "Old stuff");
        assertEquals(categories.code("OLD", null), "OLD-1");
        assertEquals(categories.known("OLD"), "OLD", "a hidden category is still known: its lines keep it");
        assertEquals(categories.idOf("old stuff"), "OLD");
    }

    @Test
    public void theRecordNormalizesWhatItIsGiven() {
        final SpendCategory typed = new SpendCategory(" ID ", "  Name ", " ", false, "B", false);
        assertEquals(typed.id(), "ID");
        assertEquals(typed.name(), "Name");
        assertNull(typed.code(), "blank is no code");
        assertNull(typed.ownPartId(), "only a Split category keeps a default");
        assertNull(new SpendCategory("L", "Leader", null, true, " ", false).ownPartId());
        assertEquals(new SpendCategory("L", "Leader", null, true, " A ", false).ownPartId(), "A");
        assertEquals(SpendCategory.split("L", "Leader", "B"), new SpendCategory("L", "Leader", null, true, "B", false));
        assertFalse(SpendCategory.of("L", "Leader").hidden());
    }

    private static void assertThrowsOnWrite(final List<SpendCategory> list) {
        try {
            list.add(SpendCategory.of("X", "X"));
        } catch (final UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError("the snapshot's list must be read-only");
    }
}
