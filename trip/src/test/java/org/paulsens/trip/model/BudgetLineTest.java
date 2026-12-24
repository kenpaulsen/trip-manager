package org.paulsens.trip.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.paulsens.trip.dynamo.DAO;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class BudgetLineTest {

    @Test
    public void builderMatchesTheNoArgConstructorOnceTheIdIsShared() {
        final BudgetLine built = BudgetLine.builder().build();
        final BudgetLine plain = new BudgetLine();
        assertNotNull(built.getId(), "An id is minted");
        plain.setId(built.getId());
        assertEquals(built, plain);
        assertEquals(built.getKind(), BudgetLineKind.SHARED);
        assertEquals(built.getCategory(), SpendCategories.GENERAL);
    }

    @Test
    public void sharedLinesHaveACategoryAndAreNeverPerNight() {
        final BudgetLine line = BudgetLine.builder().kind(BudgetLineKind.SHARED).perNight(true).amountCents(-5)
                .name("  Guide  ").note(" ").payee("  ").build();
        assertEquals(line.getCategory(), SpendCategories.GENERAL);
        assertFalse(line.isPerNight());
        assertEquals(line.getAmountCents(), 0L, "Never negative");
        assertEquals(line.getName(), "Guide");
        assertNull(line.getNote(), "Blank is null");
        assertNull(line.getPayee());
        assertTrue(line.isShared());
        assertEquals(line.totalCents(10), 0L);
    }

    /** The stored money models share Util.trimToNull: a note of nothing but spaces is no note, however spelled. */
    @Test
    public void textOfOnlyUnicodeSpacesOrControlCharactersIsNull() {
        final BudgetLine line = BudgetLine.builder().name("\u2003Guide\u0001").note("\u2003\u3000").payee("\u0001")
                .build();
        assertNull(line.getNote());
        assertNull(line.getPayee());
        assertEquals(line.getName(), "\u2003Guide", "text is kept as trim() leaves it");
    }

    @Test
    public void individualLinesMayNameACategoryButNoSubCategoryAndMayBePerNight() {
        final BudgetLine line = BudgetLine.builder().id("l1").kind(BudgetLineKind.INDIVIDUAL)
                .category(" MEALS ").categoryPart(SpendCategories.AIRFARE).perNight(true).amountCents(1000).build();
        assertEquals(line.getCategory(), "MEALS", "optional on a per-person line");
        assertNull(line.getCategoryPart(), "a sub-category belongs to a shared line");
        assertNull(BudgetLine.builder().kind(BudgetLineKind.INDIVIDUAL).category(" ").build().getCategory(),
                "none stays none: never the catch-all");
        assertFalse(line.isShared());
        assertEquals(line.totalCents(10), 10_000L);
        assertEquals(line.totalCents(-3), 0L);
        line.setPerNight(false);
        assertEquals(line.totalCents(10), 1000L);
    }

    @Test
    public void percentLinesClampAndAPlainLineIsOnSite() {
        final BudgetLine plain = new BudgetLine();
        assertFalse(plain.isPercent());
        assertTrue(plain.isOnSite(), "on site unless marked otherwise");
        assertEquals(BudgetLine.builder().percentBps(500).build().getPercentBps(), 0, "no base, no percentage");
        final BudgetLine tips = BudgetLine.builder().percentOf(" guide ").percentBps(250_000).offSite(true).build();
        assertTrue(tips.isPercent());
        assertEquals(tips.getPercentOf(), "guide");
        assertEquals(tips.getPercentBps(), BudgetLine.MAX_PERCENT_BPS);
        assertEquals(BudgetLine.builder().percentOf("g").percentBps(-5).build().getPercentBps(), 0);
        assertFalse(tips.isOnSite());
    }

    @Test
    public void aRowWrittenBeforeTheFlagsReadsAsATypedOnSiteLine() throws Exception {
        final BudgetLine old = DAO.getInstance().getMapper().readValue(
                "{\"id\":\"l\",\"kind\":\"SHARED\",\"category\":\"GENERAL\",\"name\":\"Van\",\"amountCents\":5}",
                BudgetLine.class);
        assertTrue(old.isOnSite());
        assertFalse(old.isPercent());
        assertEquals(old.getCategory(), SpendCategories.GENERAL);
        assertNull(old.getCategoryPart(), "a row written before sub-categories has none");
        assertEquals(SpendCategories.legacy().label(old.getCategory()), "Other");
    }

    @Test
    public void jsonRoundTrip() throws Exception {
        final ObjectMapper mapper = DAO.getInstance().getMapper();
        final BudgetLine line = BudgetLine.builder().id("l1").kind(BudgetLineKind.SHARED)
                .category(SpendCategories.SCHOLARSHIP).categoryPart(" AIRFARE ").name("Sr. Dorothy")
                .amountCents(184_853).note("air")
                .payee("Airline").percentOf("base").percentBps(1_250).offSite(true).build();
        final BudgetLine back = mapper.readValue(mapper.writeValueAsString(line), BudgetLine.class);
        assertEquals(back, line);
        assertEquals(back.getCategoryPart(), SpendCategories.AIRFARE);
        assertFalse(mapper.writeValueAsString(line).contains("shared"), "Derived flags are not stored");
    }

    @Test
    public void aLineSplitsOnlyWhereItsTwoPartsMeanSomething() {
        final BudgetLine plain = BudgetLine.builder().category(SpendCategories.SCHOLARSHIP).amountCents(1_850_00)
                .build();
        assertFalse(plain.isSplit(), "a line written before the field existed is not split");
        assertNull(plain.getSharedTripCents());
        assertEquals(plain.payableCents(), 1_850_00L, "and counts in full");

        final BudgetLine split = BudgetLine.builder().category(SpendCategories.SCHOLARSHIP).amountCents(1_850_00)
                .sharedTripCents(1_000_00L).build();
        assertTrue(split.isSplit());
        assertEquals(split.payableCents(), 850_00L);
        assertEquals(split.getAmountCents(), 1_850_00L, "the amount stays whole");

        final BudgetLine tripOnly = BudgetLine.builder().category(SpendCategories.LEADER).amountCents(500_00)
                .sharedTripCents(900_00L).build();
        assertEquals(tripOnly.getSharedTripCents(), Long.valueOf(500_00L), "never more than the amount");
        assertEquals(tripOnly.payableCents(), 0L);
        assertEquals(BudgetLine.builder().category(SpendCategories.LEADER).amountCents(500_00).sharedTripCents(-1L)
                .build().getSharedTripCents(), Long.valueOf(0L), "never negative");
        assertTrue(BudgetLine.builder().category(SpendCategories.LEADER).sharedTripCents(0L).build().isSplit(),
                "split with nothing shared is still split: it was entered as two parts");

        assertTrue(BudgetLine.builder().category("GUIDE").amountCents(500_00).sharedTripCents(100_00L)
                .build().isSplit(), "the line keeps its parts: whether its category offers them is the org's call");
        assertFalse(BudgetLine.builder().kind(BudgetLineKind.INDIVIDUAL).amountCents(500_00)
                .sharedTripCents(100_00L).build().isSplit(), "never a per-person line");
        assertFalse(BudgetLine.builder().category(SpendCategories.SCHOLARSHIP).percentOf("guide").percentBps(1000)
                .sharedTripCents(100_00L).build().isSplit(), "never a percent line: its amount is derived");
        assertTrue(BudgetLine.canSplit(BudgetLineKind.SHARED, false));
        assertFalse(BudgetLine.canSplit(BudgetLineKind.SHARED, true), "never a percent line");
        assertFalse(BudgetLine.canSplit(BudgetLineKind.INDIVIDUAL, false), "never a per-person line");
        assertFalse(BudgetLine.canSplit(null, false), "a form with no kind yet");
        assertTrue(SpendCategories.legacy().twoPart(SpendCategories.SCHOLARSHIP)
                && SpendCategories.legacy().twoPart(SpendCategories.LEADER));
        assertFalse(SpendCategories.legacy().twoPart(SpendCategories.GENERAL));
    }
}
