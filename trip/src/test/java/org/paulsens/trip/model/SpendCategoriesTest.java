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
 * two-part answer the pages, the PDF and the REST API ask of it.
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
        assertEquals(legacy.partsOf(SpendCategories.SCHOLARSHIP).stream().map(SpendCategory::id).toList(),
                List.of(SpendCategories.AIRFARE, SpendCategories.LODGING), "own part first");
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
        assertEquals(categories.label(SpendCategories.LEADER, SpendCategories.LODGING), "Leader : Lodging");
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
        assertTrue(categories.partsOf("TRANSPORTATION").isEmpty());
        assertTrue(categories.partsOf(SpendCategories.AIRFARE).isEmpty(), "a one-part category has no parts");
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
    public void theCodeIsThePartsElseTheCategorys() {
        final SpendCategories categories = SpendCategories.of(List.of(
                new SpendCategory("LEADER", "Leader", "LDR", true, "LODGING", "AIRFARE", false),
                new SpendCategory("AIRFARE", "Airfare", "AIR-1", false, null, null, false),
                SpendCategory.of("LODGING", "Lodging"),
                SpendCategory.of(SpendCategories.GENERAL, "Misc")));
        assertEquals(categories.code("LEADER", "AIRFARE"), "AIR-1", "the part's own code");
        assertEquals(categories.code("LEADER", "LODGING"), "LDR", "a part with none: the category's");
        assertEquals(categories.code("LEADER", null), "LDR");
        assertEquals(categories.code("LEADER", "NOPE"), "LDR");
        assertNull(categories.code("LODGING", null), "no code at all");
        assertNull(categories.code("UNKNOWN", null), "the catch-all has none");
    }

    @Test
    public void aNameShowsAsTypedAndANamelessCategoryShowsItsId() {
        final SpendCategories categories = SpendCategories.of(List.of(
                SpendCategory.of("X1", null), SpendCategory.twoPart("BASE", "Base", "X1", null)));
        assertEquals(categories.label("X1"), "X1");
        assertEquals(categories.label("BASE", "X1"), "Base : X1");
        assertEquals(categories.partsOf("BASE").stream().map(SpendCategory::id).toList(), List.of("X1"),
                "a missing part is skipped");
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
    public void bothPartsMayBeTheSameCategoryAndListOnce() {
        final SpendCategories categories = SpendCategories.of(List.of(
                SpendCategory.twoPart("BASE", "Base", "AIR", "AIR"), SpendCategory.of("AIR", "Air")));
        assertEquals(categories.partsOf("BASE").size(), 1);
    }

    @Test
    public void aHiddenCategoryIsNeverOfferedAsAPart() {
        final SpendCategories categories = SpendCategories.of(List.of(
                SpendCategory.twoPart("BASE", "Base", "STAY", "AIR"), SpendCategory.of("STAY", "Stay"),
                new SpendCategory("AIR", "Air", null, false, null, null, true)));
        assertEquals(categories.partsOf("BASE"), List.of(categories.get("STAY")));
        assertEquals(categories.label("BASE", "AIR"), "Base : Air", "an expense filed under it keeps its label");
    }

    @Test
    public void aHiddenCategoryStillLabelsAndResolves() {
        final SpendCategories categories = SpendCategories.of(List.of(
                new SpendCategory("OLD", "Old stuff", "OLD-1", false, null, null, true),
                SpendCategory.of(SpendCategories.GENERAL, "Misc")));
        assertTrue(categories.get("OLD").hidden());
        assertEquals(categories.label("OLD"), "Old stuff");
        assertEquals(categories.code("OLD", null), "OLD-1");
        assertEquals(categories.known("OLD"), "OLD", "a hidden category is still known: its lines keep it");
        assertEquals(categories.idOf("old stuff"), "OLD");
    }

    @Test
    public void theRecordNormalizesWhatItIsGiven() {
        final SpendCategory typed = new SpendCategory(" ID ", "  Name ", " ", false, "A", "B", false);
        assertEquals(typed.id(), "ID");
        assertEquals(typed.name(), "Name");
        assertNull(typed.code(), "blank is no code");
        assertNull(typed.sharedPartId(), "a one-part category keeps no parts");
        assertNull(typed.ownPartId());
        final SpendCategory two = new SpendCategory("L", "Leader", null, true, " A ", " ", false);
        assertEquals(two.sharedPartId(), "A");
        assertNull(two.ownPartId());
        assertEquals(SpendCategory.twoPart("L", "Leader", "A", "B"),
                new SpendCategory("L", "Leader", null, true, "A", "B", false));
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
