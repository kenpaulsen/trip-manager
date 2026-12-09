package org.paulsens.trip.store;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.paulsens.trip.action.StoreOrderFixtures;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.StoreAccounts;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.StoreReports.JournalLine;
import org.paulsens.trip.store.StoreReports.LevelRow;
import org.paulsens.trip.store.StoreReports.OrderSheet;
import org.paulsens.trip.store.StoreReports.PaymentRef;
import org.paulsens.trip.store.StoreReports.Period;
import org.paulsens.trip.store.StoreReports.ProductRow;
import org.paulsens.trip.store.StoreReports.RosterRow;
import org.paulsens.trip.store.StoreReports.Summary;
import org.paulsens.trip.store.StoreReports.TaxRow;
import org.paulsens.trip.store.StoreReports.TripRow;
import org.paulsens.trip.util.CsvText;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.StoreOrderFixtures.PENNSYLVANIA_LABEL;
import static org.paulsens.trip.action.StoreOrderFixtures.PENNSYLVANIA_PPM;
import static org.paulsens.trip.action.StoreOrderFixtures.TEXAS_LABEL;
import static org.paulsens.trip.action.StoreOrderFixtures.TEXAS_PPM;
import static org.paulsens.trip.action.StoreOrderFixtures.exempt;
import static org.paulsens.trip.action.StoreOrderFixtures.order;
import static org.paulsens.trip.action.StoreOrderFixtures.refunded;
import static org.paulsens.trip.action.StoreOrderFixtures.taxed;

/**
 * {@link StoreReports} against orders written out here, every expected figure worked out BY HAND from them (the
 * arithmetic is beside each fixture), never copied from what the code printed. The reports are what a seller files
 * a sales tax return and keeps its books from, so the figures are pinned to the cent.
 *
 * <p>The fixture: a store on Chicago time (UTC-6 in January) sells on three days at two pickup locations. Texas
 * taxes at 8.25% in two levels; Pennsylvania at 6% and exempts clothing by the location's own override.
 * <pre>
 *  OLD   Dec 20  Texas         journal 14.95 (tax 1.23)                       total  16.18, refunded in full Jan 11
 *  ANA   Jan 10  Texas         2 hoodies 84.00 (6.93), journal 14.95 (1.23),
 *                              donation card 10.00 (never taxable)            total 117.11
 *  CALC  Jan 10  Pennsylvania  hoodie 42.00 (exempt), 2 journals 29.90 (1.79) total  73.69   placed 23:59 store time
 *  PAT   Jan 11  Texas         hoodie 42.00 (3.47), 3 shirts 60.00 (4.95)     total 110.42, 45.47 refunded Jan 12
 *  BEN   Jan 12  Pennsylvania  rosary 18.00 (1.08), hoodie 42.00 (exempt)     total  61.08, refunded in full Jan 12
 * </pre>
 * Tax per order is the taxable amount times the rate, rounded half up once: 98.95 x 8.25% = 8.163 so 8.16;
 * 29.90 x 6% = 1.794 so 1.79; 102.00 x 8.25% = 8.415 so 8.42; 18.00 x 6% = 1.08.
 */
public class StoreReportsTest {

    private static final ZoneId CHICAGO = ZoneId.of("America/Chicago");
    private static final String ORG = "org-golden";
    private static final LocalDate DAY1 = LocalDate.of(2026, 1, 10);
    private static final LocalDate DAY2 = LocalDate.of(2026, 1, 11);
    private static final LocalDate DAY3 = LocalDate.of(2026, 1, 12);
    private static final Period THREE_DAYS = new Period(DAY1, DAY3, CHICAGO);

    private static final String HOODIE = "PRDHDY0001";
    private static final String JOURNAL = "PRDJRN0001";
    private static final String ROSARY = "PRDRSY0001";
    private static final String SHIRT = "PRDTEE0001";
    private static final String CARD = "PRDDON0001";
    private static final String SPRING_TRIP = "trip-spring";
    private static final String AUTUMN_TRIP = "trip-autumn";

    /** A name a spreadsheet would run as a formula, and one that needs every kind of quoting. */
    private static final String FORMULA_NAME = "=cmd|' /C calc'!A0";
    private static final String QUOTED_NAME = "O'Brien, \"Pat\"";

    private final StoreOrder old = oldOrder();
    private final StoreOrder ana = anaOrder();
    private final StoreOrder calc = calcOrder();
    private final StoreOrder pat = patOrder();
    private final StoreOrder ben = benOrder();
    /** Deliberately not in time order: every report sorts for itself. */
    private final List<StoreOrder> orders = List.of(ben, ana, old, pat, calc);

    // ------------------------------------------------------------------ the fixture

    private static LocalDateTime utc(final int month, final int day, final int hour, final int minute) {
        return LocalDateTime.of(month == 12 ? 2025 : 2026, month, day, hour, minute);
    }

    private static StoreOrder oldOrder() {
        final StoreOrder order = order(ORG, CHICAGO, utc(12, 20, 18, 0), Person.Id.from("buyer-old"), "Dana Old",
                "dana@example.com", StoreOrderFixtures.texas(), TaxMode.MANUAL,
                taxed(JOURNAL, "Trip Journal", TaxCategory.BOOK, 1495L, 1, TEXAS_PPM, 123L));
        // Given back on Jan 11 at noon, store time: three weeks after its sale, in the middle of the period.
        return refunded(order, utc(1, 11, 18, 0), 1618L, 123L);
    }

    private static StoreOrder anaOrder() {
        final OrderLine hoodies = taxed(HOODIE, "Pilgrim Hoodie", TaxCategory.CLOTHING, 4200L, 2, TEXAS_PPM, 693L,
                "Size", "M", "Color", "Navy");
        hoodies.setTripIds(List.of(AUTUMN_TRIP));
        // 10:00 store time on Jan 10.
        return order(ORG, CHICAGO, utc(1, 10, 16, 0), Person.Id.from("buyer-ana"), "Ana Kovac", "ana@example.com",
                StoreOrderFixtures.texas(), TaxMode.MANUAL, hoodies,
                taxed(JOURNAL, "Trip Journal", TaxCategory.BOOK, 1495L, 1, TEXAS_PPM, 123L),
                exempt(CARD, "Donation Card", TaxCategory.NON_TAXABLE, 1000L, 1, TaxResult.NON_TAXABLE));
    }

    private static StoreOrder calcOrder() {
        // 23:59 store time on Jan 10, which is already Jan 11 in UTC.
        return order(ORG, CHICAGO, utc(1, 11, 5, 59), Person.Id.from("buyer-calc"), FORMULA_NAME,
                "calc@example.com", StoreOrderFixtures.pennsylvania(), TaxMode.MANUAL,
                exempt(HOODIE, "Pilgrim Hoodie", TaxCategory.CLOTHING, 4200L, 1, TaxResult.CATEGORY_EXEMPT, "Size",
                        "L", "Color", "Navy"),
                taxed(JOURNAL, "Trip Journal", TaxCategory.BOOK, 1495L, 2, PENNSYLVANIA_PPM, 179L));
    }

    private static StoreOrder patOrder() {
        final OrderLine shirts = taxed(SHIRT, "Spring Demo Trip T-Shirt", TaxCategory.CLOTHING, 2000L, 3, TEXAS_PPM,
                495L, "Size", "L");
        shirts.setTripIds(List.of(SPRING_TRIP, AUTUMN_TRIP));
        // 09:30 store time on Jan 11.
        final StoreOrder order = order(ORG, CHICAGO, utc(1, 11, 15, 30), Person.Id.from("buyer-pat"), QUOTED_NAME,
                "pat@example.com", StoreOrderFixtures.texas(), TaxMode.MANUAL,
                taxed(HOODIE, "Pilgrim Hoodie", TaxCategory.CLOTHING, 4200L, 1, TEXAS_PPM, 347L, "Size", "M",
                        "Color", "Heather Gray"),
                shirts);
        // The hoodie went back the NEXT day at 14:00 store time (42.00 + 3.47), then the rest was handed over.
        refunded(order, utc(1, 12, 20, 0), 4547L, 347L);
        order.setReadyAt(utc(1, 12, 20, 30));
        order.setPickedUpAt(utc(1, 12, 21, 0));
        order.setPickedUpBy(Person.Id.from("staff-1"));
        return order;
    }

    private static StoreOrder benOrder() {
        // 08:00 store time on Jan 12, refunded in full the same afternoon.
        final StoreOrder order = order(ORG, CHICAGO, utc(1, 12, 14, 0), Person.Id.from("buyer-ben"), "Ben Carter",
                "ben@example.com", StoreOrderFixtures.pennsylvania(), TaxMode.MANUAL,
                taxed(ROSARY, "Olive Wood Rosary", TaxCategory.GENERAL, 1800L, 1, PENNSYLVANIA_PPM, 108L),
                exempt(HOODIE, "Pilgrim Hoodie", TaxCategory.CLOTHING, 4200L, 1, TaxResult.CATEGORY_EXEMPT, "Size",
                        "S", "Color", "Navy"));
        return refunded(order, utc(1, 12, 22, 0), 6108L, 108L);
    }

    private static Period day(final LocalDate day) {
        return new Period(day, day, CHICAGO);
    }

    // ------------------------------------------------------------------ the fixture is what its comment says

    @Test
    public void theFixturesOrdersTotalWhatTheClassCommentSays() {
        Assert.assertEquals(List.of(old.getTotalCents(), ana.getTotalCents(), calc.getTotalCents(),
                pat.getTotalCents(), ben.getTotalCents()), List.of(1618L, 11711L, 7369L, 11042L, 6108L));
        Assert.assertEquals(List.of(ana.getTaxCents(), calc.getTaxCents(), pat.getTaxCents(), ben.getTaxCents()),
                List.of(816L, 179L, 842L, 108L));
        Assert.assertEquals(pat.getStatus(), OrderStatus.PARTIALLY_REFUNDED);
        Assert.assertEquals(ben.getStatus(), OrderStatus.REFUNDED);
    }

    // ------------------------------------------------------------------ summary

    @Test
    public void theSummaryCountsASaleOnItsDayAndARefundOnTheDayItWasMade() {
        // Sales 108.95 + 71.90 + 102.00 + 60.00 = 342.85; tax 8.16 + 1.79 + 8.42 + 1.08 = 19.45.
        // Refunds made in the period: 16.18 (old order) + 45.47 + 61.08 = 122.73, of which tax 1.23 + 3.47 + 1.08.
        final Summary whole = StoreReports.summary(orders, THREE_DAYS);

        Assert.assertEquals(whole, new Summary(4, 13, 34285L, 1945L, 12273L, 23957L, 578L));
        Assert.assertEquals(whole.receivedCents(), 36230L);
        Assert.assertEquals(whole.netSalesCents(), 22590L, "342.85 less the 116.95 of refunded sales");
        Assert.assertEquals(whole.netTaxCents(), 1367L);
    }

    @Test
    public void anOrderPlacedAtOneMinuteToMidnightStoreTimeBelongsToItsOwnStoreDay() {
        // Ana and the 23:59 order (Jan 11 in UTC): 4 + 3 items, 108.95 + 71.90 sales, 8.16 + 1.79 tax.
        Assert.assertEquals(StoreReports.summary(orders, day(DAY1)),
                new Summary(2, 7, 18085L, 995L, 0L, 19080L, 0L));
        Assert.assertEquals(StoreReports.placedIn(orders, day(DAY1)), List.of(ana, calc), "oldest first");
    }

    @Test
    public void aRefundOfAnOlderOrderCountsInThePeriodItWasMadeInAndNotWithItsSale() {
        // Jan 11: one sale (102.00 + 8.42), and the December order's 16.18 came back that day.
        Assert.assertEquals(StoreReports.summary(orders, day(DAY2)),
                new Summary(1, 4, 10200L, 842L, 1618L, 9424L, 123L));
        // December, where that order was SOLD: its sale and no refund.
        Assert.assertEquals(StoreReports.summary(orders, new Period(LocalDate.of(2025, 12, 1),
                LocalDate.of(2025, 12, 31), CHICAGO)), new Summary(1, 1, 1495L, 123L, 0L, 1618L, 0L));
    }

    @Test
    public void aPeriodHoldingARefundButNotItsSaleShowsOnlyTheRefund() {
        // Jan 12: Ben's order (60.00 + 1.08) placed and refunded, and Pat's partial refund of the day before's order.
        final Summary third = StoreReports.summary(orders, day(DAY3));

        Assert.assertEquals(third, new Summary(1, 2, 6000L, 108L, 10655L, -4547L, 455L));
        Assert.assertEquals(third.netSalesCents(), -4200L, "Pat's hoodie went back in a period that never sold it");
        // And the refund alone, with no sale at all, in a period after every order.
        final List<StoreOrder> onlyPat = List.of(pat);
        Assert.assertEquals(StoreReports.summary(onlyPat, day(DAY3)), new Summary(0, 0, 0L, 0L, 4547L, -4547L, 347L));
        Assert.assertEquals(StoreReports.summary(orders, day(LocalDate.of(2026, 1, 13))),
                new Summary(0, 0, 0L, 0L, 0L, 0L, 0L));
    }

    @Test
    public void aRefundNoEntryDatesCountsOnTheDayOfItsSaleAndAReversalIsANegativeRefund() {
        final StoreOrder undated = anaOrder();
        undated.setRefundedCents(500L);
        undated.setRefundedTaxCents(38L);
        Assert.assertEquals(StoreReports.summary(List.of(undated), day(DAY1)),
                new Summary(1, 4, 10895L, 816L, 500L, 11211L, 38L));
        Assert.assertEquals(StoreReports.summary(List.of(undated), day(DAY2)).refundedCents(), 0L);

        // 20.00 given back on Jan 11, taken back by the processor on Jan 12: the entries add up to nothing.
        final StoreOrder reversed = anaOrder();
        reversed.addRefund(utc(1, 11, 18, 0), 2000L, 150L);
        reversed.addRefund(utc(1, 12, 18, 0), -2000L, -150L);
        Assert.assertEquals(StoreReports.summary(List.of(reversed), day(DAY2)).refundedCents(), 2000L);
        final Summary takenBack = StoreReports.summary(List.of(reversed), day(DAY3));
        Assert.assertEquals(takenBack.refundedCents(), -2000L);
        Assert.assertEquals(takenBack.refundedTaxCents(), -150L);
        Assert.assertEquals(takenBack.netCents(), 2000L);
        Assert.assertEquals(StoreReports.summary(List.of(reversed), THREE_DAYS).refundedCents(), 0L);

        // An entry with no date of its own falls back on the sale's day, like an undated amount.
        final StoreOrder noStamp = anaOrder();
        refunded(noStamp, null, 700L, 50L);
        Assert.assertEquals(StoreReports.summary(List.of(noStamp), day(DAY1)).refundedCents(), 700L);
    }

    @Test
    public void anOrderWithNoStampIsDatedByItsIdAndOneWithNeitherIsInNoPeriod() {
        final StoreOrder byId = anaOrder();
        byId.setCreatedAt(null);
        Assert.assertEquals(StoreReports.placedAt(byId), utc(1, 10, 16, 0), "the second its id starts with");
        Assert.assertEquals(StoreReports.summary(List.of(byId), day(DAY1)).orders(), 1);

        for (final String id : new String[] {null, "short", "not-a-stamp-at-all-" + ana.getPaymentId()}) {
            final StoreOrder undatable = anaOrder();
            undatable.setCreatedAt(null);
            undatable.setOrderId(id);
            Assert.assertNull(StoreReports.placedAt(undatable), String.valueOf(id));
            Assert.assertEquals(StoreReports.summary(List.of(undatable), THREE_DAYS).orders(), 0);
        }
        Assert.assertEquals(StoreReports.summary(null, THREE_DAYS), new Summary(0, 0, 0L, 0L, 0L, 0L, 0L));
    }

    // ------------------------------------------------------------------ by product, the order sheet, the roster

    @Test
    public void salesByProductAreOneRowPerChoiceOfOptionsByTitle() {
        final List<ProductRow> rows = StoreReports.byProduct(orders, THREE_DAYS);

        Assert.assertEquals(rows, List.of(
                new ProductRow(CARD, "Donation Card", "", 1, 1000L),
                new ProductRow(ROSARY, "Olive Wood Rosary", "", 1, 1800L),
                new ProductRow(HOODIE, "Pilgrim Hoodie", "M / Navy", 2, 8400L),
                new ProductRow(HOODIE, "Pilgrim Hoodie", "L / Navy", 1, 4200L),
                new ProductRow(HOODIE, "Pilgrim Hoodie", "M / Heather Gray", 1, 4200L),
                new ProductRow(HOODIE, "Pilgrim Hoodie", "S / Navy", 1, 4200L),
                new ProductRow(SHIRT, "Spring Demo Trip T-Shirt", "L", 3, 6000L),
                // Ana's one and the two bought at 23:59: one row, 3 x 14.95.
                new ProductRow(JOURNAL, "Trip Journal", "", 3, 4485L)));
        Assert.assertEquals(rows.stream().mapToLong(ProductRow::salesCents).sum(), 34285L, "ties to the summary");
        Assert.assertEquals(StoreReports.byProduct(orders, day(DAY2)).stream().map(ProductRow::title).toList(),
                List.of("Pilgrim Hoodie", "Spring Demo Trip T-Shirt"));
    }

    @Test
    public void theOrderSheetOfATwoOptionProductIsItsSizeByColorMatrix() {
        final OrderSheet sheet = StoreReports.orderSheet(orders, THREE_DAYS, HOODIE,
                List.of("S", "M", "L", "XL", "2XL"), List.of("Navy", "Heather Gray"));

        Assert.assertEquals(sheet.productId(), HOODIE);
        Assert.assertEquals(sheet.title(), "Pilgrim Hoodie");
        Assert.assertEquals(sheet.rowName(), "Size");
        Assert.assertEquals(sheet.columnName(), "Color");
        Assert.assertTrue(sheet.hasColumns());
        Assert.assertEquals(sheet.rows(), List.of("S", "M", "L", "XL", "2XL"), "every size, bought or not");
        Assert.assertEquals(sheet.columns(), List.of("Navy", "Heather Gray"));
        Assert.assertEquals(sheet.quantity("M", "Navy"), 2);
        Assert.assertEquals(sheet.quantity("L", "Navy"), 1);
        Assert.assertEquals(sheet.quantity("M", "Heather Gray"), 1, "a partly refunded order counts whole");
        Assert.assertEquals(sheet.quantity("S", "Navy"), 0, "the fully refunded order's hoodie is not ordered");
        Assert.assertEquals(sheet.quantity("XL", "Heather Gray"), 0);
        Assert.assertEquals(sheet.rowTotal("M"), 3);
        Assert.assertEquals(sheet.rowTotal("S"), 0);
        Assert.assertEquals(sheet.columnTotal("Navy"), 3);
        Assert.assertEquals(sheet.columnTotal("Heather Gray"), 1);
        Assert.assertEquals(sheet.total(), 4);
    }

    @Test
    public void theOrderSheetOfAOneOptionProductHasOneColumnAndOfNoOptionsOneCell() {
        final OrderSheet shirts = StoreReports.orderSheet(orders, THREE_DAYS, SHIRT, List.of("S", "M", "L", "XL"),
                List.of());
        Assert.assertEquals(shirts.rows(), List.of("S", "M", "L", "XL"));
        Assert.assertEquals(shirts.columns(), List.of(""));
        Assert.assertFalse(shirts.hasColumns());
        Assert.assertEquals(shirts.rowName(), "Size");
        Assert.assertEquals(shirts.columnName(), "");
        Assert.assertEquals(shirts.quantity("L", ""), 3);
        Assert.assertEquals(shirts.total(), 3);

        final OrderSheet journals = StoreReports.orderSheet(orders, THREE_DAYS, JOURNAL, null, null);
        Assert.assertEquals(journals.rows(), List.of(""));
        Assert.assertEquals(journals.quantity("", ""), 3);
        Assert.assertEquals(journals.rowTotal(""), 3);

        // A size sold that the product no longer offers follows the offered ones; a canceled order is left out.
        final StoreOrder canceled = patOrder();
        canceled.setStatus(OrderStatus.CANCELLED);
        final OrderSheet narrowed = StoreReports.orderSheet(List.of(pat, canceled), THREE_DAYS, SHIRT, List.of("S"),
                List.of());
        Assert.assertEquals(narrowed.rows(), List.of("S", "L"));
        Assert.assertEquals(narrowed.total(), 3);

        final OrderSheet nothing = StoreReports.orderSheet(orders, THREE_DAYS, "PRDNONE001", List.of(), List.of());
        Assert.assertEquals(nothing.total(), 0);
        Assert.assertEquals(nothing.title(), "");
        Assert.assertEquals(StoreReports.orderSheet(orders, THREE_DAYS, null, null, null).productId(), "");
    }

    @Test
    public void theRosterSaysWhoOrderedWhatAndWhetherItWasPickedUp() {
        final List<RosterRow> hoodies = StoreReports.roster(orders, THREE_DAYS, HOODIE);

        // By buyer, whatever the case: "=cmd..." sorts before the letters.
        Assert.assertEquals(hoodies.stream().map(RosterRow::buyerName).toList(),
                List.of(FORMULA_NAME, "Ana Kovac", "Ben Carter", QUOTED_NAME));
        Assert.assertEquals(hoodies.get(1), new RosterRow(ana.getOrderId(), ana.getOrderNumber(), "Ana Kovac",
                "ana@example.com", HOODIE, "Pilgrim Hoodie", "M / Navy", 2, OrderStatus.NEW, false, null));
        Assert.assertEquals(hoodies.get(2).status(), OrderStatus.REFUNDED, "kept, so nobody hands it out");
        final RosterRow handedOver = hoodies.get(3);
        Assert.assertTrue(handedOver.pickedUp());
        Assert.assertEquals(handedOver.pickedUpAt(), LocalDateTime.of(2026, 1, 12, 15, 0), "on the store's clock");
        Assert.assertEquals(handedOver.status(), OrderStatus.PARTIALLY_REFUNDED);

        Assert.assertEquals(StoreReports.roster(orders, THREE_DAYS, " ").size(), 9, "blank: every line");
        Assert.assertEquals(StoreReports.roster(orders, THREE_DAYS, null).size(), 9);
        Assert.assertEquals(StoreReports.roster(orders, day(DAY3), null).stream().map(RosterRow::title).toList(),
                List.of("Olive Wood Rosary", "Pilgrim Hoodie"), "only what was ORDERED that day");
    }

    // ------------------------------------------------------------------ tax

    @Test
    public void taxIsGroupedByJurisdictionAndRateWithItsExemptSalesAndLevels() {
        final List<TaxRow> rows = StoreReports.taxByJurisdiction(orders, THREE_DAYS);

        Assert.assertEquals(rows.size(), 2);
        // Pennsylvania: 29.90 + 18.00 taxable, two exempt hoodies, tax 1.79 + 1.08; Ben's 60.00 + 1.08 refunded.
        Assert.assertEquals(rows.get(0), new TaxRow(PENNSYLVANIA_LABEL, PENNSYLVANIA_PPM, 4790L, 8400L, 287L, 6000L,
                108L, List.of(new StoreReports.ExemptRow(TaxResult.CATEGORY_EXEMPT, 8400L)), List.of()));
        // Texas: 98.95 + 102.00 taxable, the donation card exempt, tax 8.16 + 8.42; refunds 14.95 + 42.00 sales
        // and 1.23 + 3.47 tax. Levels in proportion 62500 : 20000 with the odd cent to the larger remainder:
        // 16.58 is 12.5606 + 4.0194, floors 12.56 + 4.01, the cent goes to Local; 4.70 is 3.5606 + 1.1394, to Local.
        final TaxRow texas = rows.get(1);
        Assert.assertEquals(texas, new TaxRow(TEXAS_LABEL, TEXAS_PPM, 20095L, 1000L, 1658L, 5695L, 470L,
                List.of(new StoreReports.ExemptRow(TaxResult.NON_TAXABLE, 1000L)),
                List.of(new LevelRow("State", 62_500, 1256L, 356L), new LevelRow("Local", 20_000, 402L, 114L))));
        Assert.assertEquals(texas.grossCents(), 21095L);
        Assert.assertEquals(texas.netTaxCents(), 1188L);
        Assert.assertEquals(texas.ratePercent(), "8.25");
        Assert.assertEquals(texas.levels().get(0).ratePercent(), "6.25");
        Assert.assertEquals(texas.levels().stream().mapToLong(LevelRow::netTaxCents).sum(), texas.netTaxCents(),
                "the levels add up to the row exactly");
        Assert.assertEquals(rows.get(0).ratePercent(), "6");

        final Summary summary = StoreReports.summary(orders, THREE_DAYS);
        Assert.assertEquals(rows.stream().mapToLong(TaxRow::grossCents).sum(), summary.grossCents());
        Assert.assertEquals(rows.stream().mapToLong(TaxRow::taxCents).sum(), summary.taxCents());
        Assert.assertEquals(rows.stream().mapToLong(TaxRow::refundedTaxCents).sum(), summary.refundedTaxCents());
    }

    @Test
    public void theTaxReportSumsWhatEachOrderStoredAndNeverWorksATaxOutAgain() {
        // 100.00 taxable at a snapshot of 8.25% would be 8.25 today; the order was charged 8.00 (an older rate
        // rule, a hand correction): the report says what was collected.
        final StoreOrder charged = order(ORG, CHICAGO, utc(1, 10, 16, 0), Person.Id.from("buyer-x"), "Eve Stone",
                "eve@example.com", StoreOrderFixtures.texas(), TaxMode.MANUAL,
                taxed(ROSARY, "Olive Wood Rosary", TaxCategory.GENERAL, 10000L, 1, TEXAS_PPM, 800L));

        final TaxRow row = StoreReports.taxByJurisdiction(List.of(charged), THREE_DAYS).get(0);
        Assert.assertEquals(row.taxableCents(), 10000L);
        Assert.assertEquals(row.taxCents(), 800L);
        Assert.assertEquals(StoreReports.summary(List.of(charged), THREE_DAYS).taxCents(), 800L);
    }

    @Test
    public void aJurisdictionShowsOncePerRateAndPerBreakdownAndAStoreThatCollectedNothingAtRateZero() {
        final PickupSnapshot raised = StoreOrderFixtures.texas();
        raised.setRatePpm(83_750);
        raised.setLevels(List.of(new TaxLevel("State", 62_500)));
        // 100.00 at 8.375% is 8.375, so 8.38. One level names 6.25 of it: 8.38 x 62500 / 83750 = 6.2537, the rest
        // 2.1263; floors 6.25 + 2.12, and the odd cent goes to the larger remainder, the unnamed rest.
        final StoreOrder later = order(ORG, CHICAGO, utc(1, 12, 16, 0), Person.Id.from("buyer-y"), "Finn Hale",
                "finn@example.com", raised, TaxMode.MANUAL,
                taxed(ROSARY, "Olive Wood Rosary", TaxCategory.GENERAL, 10000L, 1, 83_750, 838L));
        final StoreOrder untaxed = order(ORG, CHICAGO, utc(1, 12, 17, 0), Person.Id.from("buyer-z"), "Gus Lane",
                "gus@example.com", StoreOrderFixtures.texas(), TaxMode.NONE,
                exempt(ROSARY, "Olive Wood Rosary", TaxCategory.GENERAL, 1800L, 1, TaxResult.NOT_COLLECTED));
        final StoreOrder nowhere = order(ORG, CHICAGO, utc(1, 12, 18, 0), Person.Id.from("buyer-w"), "Hal Moss",
                "hal@example.com", null, TaxMode.MANUAL,
                taxed(ROSARY, "Olive Wood Rosary", TaxCategory.GENERAL, 1000L, 1, 50_000, 50L),
                exempt(CARD, "Donation Card", TaxCategory.NON_TAXABLE, 500L, 1, null));

        final List<TaxRow> rows = StoreReports.taxByJurisdiction(List.of(ana, later, untaxed, nowhere), THREE_DAYS);

        Assert.assertEquals(rows.stream().map(row -> row.jurisdictionLabel() + "@" + row.ratePpm()).toList(),
                List.of("@50000", TEXAS_LABEL + "@0", TEXAS_LABEL + "@82500", TEXAS_LABEL + "@83750"));
        final TaxRow noPickup = rows.get(0);
        Assert.assertEquals(noPickup.taxCents(), 50L, "no snapshot: the highest rate among the lines names the row");
        Assert.assertEquals(noPickup.exempt(), List.of(new StoreReports.ExemptRow("", 500L)));
        Assert.assertEquals(noPickup.levels(), List.of());
        Assert.assertEquals(rows.get(1), new TaxRow(TEXAS_LABEL, 0, 0L, 1800L, 0L, 0L, 0L,
                List.of(new StoreReports.ExemptRow(TaxResult.NOT_COLLECTED, 1800L)), List.of()));
        Assert.assertEquals(rows.get(3).levels(),
                List.of(new LevelRow("State", 62_500, 625L, 0L), new LevelRow("", 21_250, 213L, 0L)));
    }

    @Test
    public void allocateDividesToTheCentWithTheOddCentsToTheLargestRemainders() {
        Assert.assertEquals(StoreReports.allocate(8L, List.of(1, 1, 1)), new long[] {3L, 3L, 2L}, "ties: earlier");
        Assert.assertEquals(StoreReports.allocate(1658L, List.of(62_500, 20_000)), new long[] {1256L, 402L});
        Assert.assertEquals(StoreReports.allocate(-347L, List.of(62_500, 20_000)), new long[] {-263L, -84L},
                "a negative total divides like its size");
        Assert.assertEquals(StoreReports.allocate(500L, List.of(0, 0)), new long[] {500L, 0L});
        Assert.assertEquals(StoreReports.allocate(500L, List.of()), new long[0]);
        Assert.assertEquals(StoreReports.allocate(0L, List.of(3, 4)), new long[] {0L, 0L});
    }

    // ------------------------------------------------------------------ by trip

    @Test
    public void salesByTripCountAProductUnderEveryTripItNames() {
        final Map<String, String> titles = new LinkedHashMap<>();
        titles.put(SPRING_TRIP, "Spring Demo Trip");
        titles.put(AUTUMN_TRIP, "Autumn Demo Trip");

        // Autumn: Ana's 2 hoodies (84.00) and Pat's 3 shirts (60.00). Spring: the shirts alone.
        Assert.assertEquals(StoreReports.byTrip(orders, THREE_DAYS, titles::get), List.of(
                new TripRow(AUTUMN_TRIP, "Autumn Demo Trip", 5, 14400L),
                new TripRow(SPRING_TRIP, "Spring Demo Trip", 3, 6000L)));
        // A trip whose title cannot be read still has its row, by id.
        Assert.assertEquals(StoreReports.byTrip(orders, day(DAY2), tripId -> null), List.of(
                new TripRow(AUTUMN_TRIP, "", 3, 6000L), new TripRow(SPRING_TRIP, "", 3, 6000L)));
        Assert.assertEquals(StoreReports.byTrip(orders, day(DAY3), titles::get), List.of());
    }

    // ------------------------------------------------------------------ the period

    @Test
    public void aPeriodIsWholeStoreDaysAsAUtcRangeAndADaylightSavingDayIsShorter() {
        Assert.assertEquals(THREE_DAYS.fromUtc(), LocalDateTime.of(2026, 1, 10, 6, 0));
        Assert.assertEquals(THREE_DAYS.toUtcExclusive(), LocalDateTime.of(2026, 1, 13, 6, 0));
        Assert.assertEquals(THREE_DAYS.lookbackUtc(), LocalDateTime.of(2025, 1, 9, 6, 0), "366 days before");
        Assert.assertTrue(THREE_DAYS.holds(LocalDateTime.of(2026, 1, 10, 6, 0)));
        Assert.assertFalse(THREE_DAYS.holds(LocalDateTime.of(2026, 1, 10, 5, 59, 59)));
        Assert.assertTrue(THREE_DAYS.holds(LocalDateTime.of(2026, 1, 13, 5, 59, 59)));
        Assert.assertFalse(THREE_DAYS.holds(LocalDateTime.of(2026, 1, 13, 6, 0)));
        Assert.assertFalse(THREE_DAYS.holds(null));
        Assert.assertEquals(THREE_DAYS.dayOf(LocalDateTime.of(2026, 1, 11, 5, 59)), DAY1);

        // Clocks go forward on March 8, 2026: that store day is 23 hours long.
        final Period spring = new Period(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 3, 8), CHICAGO);
        Assert.assertEquals(spring.fromUtc(), LocalDateTime.of(2026, 3, 8, 6, 0));
        Assert.assertEquals(spring.toUtcExclusive(), LocalDateTime.of(2026, 3, 9, 5, 0));
        // East of UTC the store's day starts on the UTC day before.
        final Period tokyo = new Period(DAY1, DAY1, ZoneId.of("Asia/Tokyo"));
        Assert.assertEquals(tokyo.fromUtc(), LocalDateTime.of(2026, 1, 9, 15, 0));
        Assert.assertEquals(tokyo.toUtcExclusive(), LocalDateTime.of(2026, 1, 10, 15, 0));
    }

    @Test
    public void aBlankDateIsFilledFromTheOtherOnesMonthAndBothBlankIsTheCurrentMonth() {
        final LocalDate today = LocalDate.of(2026, 2, 14);

        Assert.assertEquals(Period.of("2026-01-10", "2026-01-12", CHICAGO, today), THREE_DAYS);
        Assert.assertEquals(Period.of(null, " ", CHICAGO, today),
                new Period(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28), CHICAGO));
        Assert.assertEquals(Period.of(" 2026-01-10 ", null, CHICAGO, today),
                new Period(DAY1, LocalDate.of(2026, 1, 31), CHICAGO), "a lone from runs to the end of its month");
        Assert.assertEquals(Period.of("", "2024-02-10", CHICAGO, today),
                new Period(LocalDate.of(2024, 2, 1), LocalDate.of(2024, 2, 10), CHICAGO));
        Assert.assertEquals(Period.of("2026-01-12", "2026-01-10", CHICAGO, today), THREE_DAYS, "swapped");
        Assert.assertEquals(Period.of("01/10/2026", "2026-13-45", CHICAGO, today),
                new Period(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28), CHICAGO), "unreadable is blank");
    }

    // ------------------------------------------------------------------ the files

    private static PaymentRef paid(final StoreOrder order) {
        // One order's payment cannot be read: its row then shows the payment id alone.
        return "Ben Carter".equals(order.getBuyerName()) ? null : new PaymentRef("STRIPE card", "pi_demo_"
                + order.getBuyerEmail());
    }

    @Test
    public void theOrdersFileHasOneRowPerOrderInTheStoresOwnDays() {
        final String csv = StoreReports.ordersCsv(orders, THREE_DAYS, StoreReportsTest::paid);
        final List<List<String>> rows = CsvText.records(csv);

        Assert.assertEquals(rows.get(0), List.of("Order Number", "Order ID", "Order Date", "Order Time", "Buyer",
                "Email", "Status", "Items", "Subtotal", "Tax", "Total", "Refunded To Date", "Tax Refunded To Date",
                "Payment Method", "Payment Reference", "Pickup Location", "Picked Up At"));
        Assert.assertEquals(rows.size(), 5, "the header and the four orders PLACED in the period");
        Assert.assertEquals(rows.stream().skip(1).map(row -> row.get(1)).toList(),
                List.of(ana.getOrderId(), calc.getOrderId(), pat.getOrderId(), ben.getOrderId()));
        // 23:59 on Jan 10 for its buyer, though its id starts with Jan 11 (UTC).
        Assert.assertTrue(calc.getOrderId().startsWith("20260111055900-"), calc.getOrderId());
        Assert.assertTrue(calc.getOrderNumber().startsWith("0110-"), calc.getOrderNumber());
        Assert.assertEquals(rows.get(2), List.of(calc.getOrderNumber(), calc.getOrderId(), "2026-01-10", "23:59:00",
                "'" + FORMULA_NAME, "calc@example.com", "NEW", "3", "71.90", "1.79", "73.69", "0.00", "0.00",
                "STRIPE card", "pi_demo_calc@example.com", "Riverside Chapel Office", ""));
        Assert.assertEquals(rows.get(3), List.of(pat.getOrderNumber(), pat.getOrderId(), "2026-01-11", "09:30:00",
                QUOTED_NAME, "pat@example.com", "PARTIALLY_REFUNDED", "4", "102.00", "8.42", "110.42", "45.47",
                "3.47", "STRIPE card", "pi_demo_pat@example.com", "Parish Hall Welcome Desk",
                "2026-01-12T15:00:00"));
        Assert.assertEquals(rows.get(4).subList(13, 15), List.of("", ben.getPaymentId()));
    }

    @Test
    public void aFormulaNameIsDefusedAndANameWithACommaAndQuotesIsQuotedOnTheWire() {
        final String csv = StoreReports.ordersCsv(orders, THREE_DAYS, StoreReportsTest::paid);

        // The raw text, not the parsed cells: this is what a spreadsheet is handed.
        Assert.assertTrue(csv.contains(",'=cmd|' /C calc'!A0,calc@example.com,"), csv);
        Assert.assertFalse(csv.contains(",=cmd"), "no cell may START with the formula");
        Assert.assertTrue(csv.contains(",\"O'Brien, \"\"Pat\"\"\",pat@example.com,"), csv);
        for (final String sign : new String[] {"+1+1", "-2+3", "@SUM(A1)", "\tcmd"}) {
            final StoreOrder risky = anaOrder();
            risky.setBuyerName(sign);
            final List<String> row = CsvText.records(StoreReports.rosterCsv(List.of(risky), THREE_DAYS, CARD)).get(1);
            Assert.assertEquals(row.get(0), "'" + sign);
        }
        // A computed negative amount stays a number: only typed text is prefixed.
        final StoreOrder reversed = anaOrder();
        reversed.setRefundedCents(-5L);
        final String negative = StoreReports.ordersCsv(List.of(reversed), THREE_DAYS, order -> null);
        Assert.assertEquals(CsvText.records(negative).get(1).get(11), "-0.05");
    }

    @Test
    public void everyFileHasAHeaderRowAndCrlfLineEndsAndMoneyAsPlainDecimals() {
        final Map<String, String> files = new LinkedHashMap<>();
        files.put("Order Number", StoreReports.ordersCsv(orders, THREE_DAYS, StoreReportsTest::paid));
        files.put("Order Number,Order ID,Order Date,Buyer", StoreReports.linesCsv(orders, THREE_DAYS));
        files.put("Row Type", StoreReports.taxCsv(orders, THREE_DAYS));
        files.put("Buyer", StoreReports.rosterCsv(orders, THREE_DAYS, null));
        files.put("JournalNo", StoreReports.quickBooksCsv(orders, THREE_DAYS, new StoreAccounts()));

        for (final Map.Entry<String, String> file : files.entrySet()) {
            final String csv = file.getValue();
            Assert.assertTrue(csv.startsWith(file.getKey() + ","), csv);
            Assert.assertTrue(csv.endsWith("\r\n"));
            Assert.assertFalse(csv.replace("\r\n", "").contains("\n"), "every line end is CRLF");
            final List<List<String>> rows = CsvText.records(csv);
            Assert.assertTrue(rows.size() > 1);
            Assert.assertTrue(rows.stream().allMatch(row -> row.size() == rows.get(0).size()),
                    "every row has the header's number of cells: " + file.getKey());
            Assert.assertFalse(csv.contains("$"), "no currency sign");
        }
        Assert.assertEquals(StoreReports.money(123456L), "1234.56", "no grouping");
        Assert.assertEquals(StoreReports.money(5L), "0.05");
        Assert.assertEquals(StoreReports.money(-5L), "-0.05");
        Assert.assertEquals(StoreReports.money(-1234500L), "-12345.00");
        Assert.assertEquals(StoreReports.money(0L), "0.00");
    }

    @Test
    public void theLinesFileCarriesEveryTaxFieldALineSnapshotted() {
        final List<List<String>> rows = CsvText.records(StoreReports.linesCsv(orders, THREE_DAYS));

        Assert.assertEquals(rows.get(0), List.of("Order Number", "Order ID", "Order Date", "Buyer", "Email",
                "Status", "Product", "Options", "SKU", "Product ID", "Variant ID", "Category", "Unit Price",
                "Quantity", "Line Total", "Tax Category", "Taxable", "Exempt", "Exempt Reason", "Tax Rate %", "Tax",
                "Jurisdiction", "Final Sale", "Trip IDs", "Pickup Location"));
        Assert.assertEquals(rows.size(), 10, "nine lines on the four orders placed in the period");
        // Rows 1 to 3 are Ana's, 4 and 5 the 23:59 order's: its exempt hoodie first.
        Assert.assertEquals(rows.get(4), List.of(calc.getOrderNumber(), calc.getOrderId(), "2026-01-10",
                "'" + FORMULA_NAME, "calc@example.com", "NEW", "Pilgrim Hoodie", "L / Navy", "SKU-" + HOODIE, HOODIE,
                "V" + HOODIE, "Store", "42.00", "1", "42.00", "CLOTHING", "0.00", "42.00", "CATEGORY_EXEMPT", "0",
                "0.00", PENNSYLVANIA_LABEL, "false", "", "Riverside Chapel Office"));
        Assert.assertEquals(rows.get(7), List.of(pat.getOrderNumber(), pat.getOrderId(), "2026-01-11", QUOTED_NAME,
                "pat@example.com", "PARTIALLY_REFUNDED", "Spring Demo Trip T-Shirt", "L", "SKU-" + SHIRT, SHIRT,
                "V" + SHIRT, "Store", "20.00", "3", "60.00", "CLOTHING", "60.00", "0.00", "", "8.25", "4.95",
                TEXAS_LABEL, "false", SPRING_TRIP + " " + AUTUMN_TRIP, "Parish Hall Welcome Desk"));
        // The lines' own tax adds up to the orders' tax: 19.45.
        Assert.assertEquals(rows.stream().skip(1).mapToLong(row -> Math.round(Double.parseDouble(row.get(20)) * 100))
                .sum(), 1945L);
    }

    @Test
    public void theTaxFileIsTheWholeReportRowForRow() {
        final String period = ",2026-01-10,2026-01-12\r\n";

        Assert.assertEquals(StoreReports.taxCsv(orders, THREE_DAYS), ""
                + "Row Type,Jurisdiction,Detail,Tax Rate %,Gross Sales,Exempt Sales,Taxable Sales,Tax Collected,"
                + "Refunded Sales,Tax Refunded,Net Tax,Period From,Period To\r\n"
                + "JURISDICTION,Pennsylvania sales tax,,6,131.90,84.00,47.90,2.87,60.00,1.08,1.79" + period
                + "EXEMPT,Pennsylvania sales tax,CATEGORY_EXEMPT,,,84.00,,,,," + period
                + "JURISDICTION,Texas state and local sales tax,,8.25,210.95,10.00,200.95,16.58,56.95,4.70,11.88"
                + period
                + "LEVEL,Texas state and local sales tax,State,6.25,,,,12.56,,3.56,9.00" + period
                + "LEVEL,Texas state and local sales tax,Local,2,,,,4.02,,1.14,2.88" + period
                + "EXEMPT,Texas state and local sales tax,NON_TAXABLE,,,10.00,,,,," + period);
    }

    @Test
    public void theRosterFileListsBuyersWithTheStoreDayOfTheirOrder() {
        final List<List<String>> rows = CsvText.records(StoreReports.rosterCsv(orders, THREE_DAYS, HOODIE));

        Assert.assertEquals(rows.get(0), List.of("Buyer", "Email", "Order Number", "Order Date", "Product",
                "Options", "Quantity", "Status", "Picked Up", "Picked Up At"));
        Assert.assertEquals(rows.get(1), List.of("'" + FORMULA_NAME, "calc@example.com", calc.getOrderNumber(),
                "2026-01-10", "Pilgrim Hoodie", "L / Navy", "1", "NEW", "false", ""));
        Assert.assertEquals(rows.get(4), List.of(QUOTED_NAME, "pat@example.com", pat.getOrderNumber(), "2026-01-11",
                "Pilgrim Hoodie", "M / Heather Gray", "1", "PARTIALLY_REFUNDED", "true", "2026-01-12T15:00:00"));
        Assert.assertEquals(rows.size(), 5);
    }

    @Test
    public void theHeadersStayEnglishAndTheFilesTheSameInEveryLanguage() {
        final String english = allFiles();

        for (final Language language : List.of(Language.Spanish, Language.Croatian)) {
            final RequestContext reader = RequestContext.system().withLocale(language.getLocale());
            Assert.assertEquals(ScopedValue.where(RequestContext.SCOPE, reader).call(this::allFiles), english,
                    "an accountant's import keys on the column names: " + language);
        }
    }

    private String allFiles() {
        return StoreReports.ordersCsv(orders, THREE_DAYS, StoreReportsTest::paid)
                + StoreReports.linesCsv(orders, THREE_DAYS) + StoreReports.taxCsv(orders, THREE_DAYS)
                + StoreReports.rosterCsv(orders, THREE_DAYS, "")
                + StoreReports.quickBooksCsv(orders, THREE_DAYS, null);
    }

    // ------------------------------------------------------------------ the QuickBooks journal

    /**
     * The owner's pinned case. Day 1: two orders, 116.95 sales + 9.65 tax and 20.00 + 1.65. Day 2: 42.00 + 3.47
     * of the first comes back. So day 1 debits clearing 148.25 and credits sales 136.95 and tax payable 11.30;
     * day 2 debits refunds 42.00 and tax payable 3.47 and credits clearing 45.47.
     */
    private static List<StoreOrder> pinnedCase() {
        final StoreOrder first = order(ORG, CHICAGO, utc(1, 10, 16, 0), Person.Id.from("buyer-p1"), "Ida Park",
                "ida@example.com", StoreOrderFixtures.texas(), TaxMode.MANUAL,
                // 84.00 + 18.00 + 14.95 = 116.95; at 8.25% that is 9.648, so 9.65: 6.93 + 1.49 + 1.23.
                taxed(HOODIE, "Pilgrim Hoodie", TaxCategory.CLOTHING, 4200L, 2, TEXAS_PPM, 693L, "Size", "M"),
                taxed(ROSARY, "Olive Wood Rosary", TaxCategory.GENERAL, 1800L, 1, TEXAS_PPM, 149L),
                taxed(JOURNAL, "Trip Journal", TaxCategory.BOOK, 1495L, 1, TEXAS_PPM, 123L));
        final StoreOrder second = order(ORG, CHICAGO, utc(1, 10, 20, 0), Person.Id.from("buyer-p2"), "Jon Reed",
                "jon@example.com", StoreOrderFixtures.texas(), TaxMode.MANUAL,
                taxed(SHIRT, "Spring Demo Trip T-Shirt", TaxCategory.CLOTHING, 2000L, 1, TEXAS_PPM, 165L, "Size",
                        "L"));
        refunded(first, utc(1, 11, 17, 0), 4547L, 347L);
        return List.of(first, second);
    }

    @Test
    public void thePinnedJournalDebitsClearingAndCreditsSalesAndTaxThenReversesTheRefundNextDay() {
        final List<StoreOrder> pinned = pinnedCase();
        Assert.assertEquals(pinned.get(0).getTotalCents(), 12660L);
        Assert.assertEquals(pinned.get(1).getTotalCents(), 2165L);

        Assert.assertEquals(StoreReports.quickBooksCsv(pinned, THREE_DAYS, new StoreAccounts()), ""
                + "JournalNo,JournalDate,AccountName,Debits,Credits,Description,Name\r\n"
                + "STORE-S-20260110,2026-01-10,Payment Processor Clearing,148.25,,"
                + "\"Store orders received, 2026-01-10, orders: 2\",\r\n"
                + "STORE-S-20260110,2026-01-10,Merchandise Sales,,136.95,\"Store sales before tax, 2026-01-10\",\r\n"
                + "STORE-S-20260110,2026-01-10,Sales Tax Payable,,11.30,"
                + "Sales tax collected: Texas state and local sales tax,\r\n"
                + "STORE-R-20260111,2026-01-11,Sales Refunds,42.00,,"
                + "\"Store refunds before tax, 2026-01-11, refunds: 1\",\r\n"
                + "STORE-R-20260111,2026-01-11,Sales Tax Payable,3.47,,"
                + "Sales tax refunded: Texas state and local sales tax,\r\n"
                + "STORE-R-20260111,2026-01-11,Payment Processor Clearing,,45.47,"
                + "\"Store refunds paid out, 2026-01-11\",\r\n");
    }

    @Test
    public void theJournalNamesTheStoresOwnAccountsAndOneTaxLinePerJurisdiction() {
        final StoreAccounts accounts = StoreAccounts.builder().clearing("Stripe Clearing").sales("Gift Shop Sales")
                .salesTaxPayable("Tax Owed").refunds("=Returns").build();

        final List<JournalLine> journal = StoreReports.journal(orders, THREE_DAYS, accounts);

        // Jan 10: 117.11 + 73.69 received; 108.95 + 71.90 sales; tax by jurisdiction, by label.
        Assert.assertEquals(journal.subList(0, 4), List.of(
                new JournalLine("STORE-S-20260110", DAY1, "Stripe Clearing", 19080L, 0L,
                        "Store orders received, 2026-01-10, orders: 2"),
                new JournalLine("STORE-S-20260110", DAY1, "Gift Shop Sales", 0L, 18085L,
                        "Store sales before tax, 2026-01-10"),
                new JournalLine("STORE-S-20260110", DAY1, "Tax Owed", 0L, 179L,
                        "Sales tax collected: " + PENNSYLVANIA_LABEL),
                new JournalLine("STORE-S-20260110", DAY1, "Tax Owed", 0L, 816L,
                        "Sales tax collected: " + TEXAS_LABEL)));
        // Jan 11: Pat's sale, then the December order's refund in an entry of its own.
        Assert.assertEquals(journal.subList(4, 10), List.of(
                new JournalLine("STORE-S-20260111", DAY2, "Stripe Clearing", 11042L, 0L,
                        "Store orders received, 2026-01-11, orders: 1"),
                new JournalLine("STORE-S-20260111", DAY2, "Gift Shop Sales", 0L, 10200L,
                        "Store sales before tax, 2026-01-11"),
                new JournalLine("STORE-S-20260111", DAY2, "Tax Owed", 0L, 842L, "Sales tax collected: " + TEXAS_LABEL),
                new JournalLine("STORE-R-20260111", DAY2, "=Returns", 1495L, 0L,
                        "Store refunds before tax, 2026-01-11, refunds: 1"),
                new JournalLine("STORE-R-20260111", DAY2, "Tax Owed", 123L, 0L, "Sales tax refunded: " + TEXAS_LABEL),
                new JournalLine("STORE-R-20260111", DAY2, "Stripe Clearing", 0L, 1618L,
                        "Store refunds paid out, 2026-01-11")));
        // Jan 12: Ben's sale; then both refunds of the day in ONE entry, 42.00 + 60.00 sales.
        Assert.assertEquals(journal.subList(10, 17), List.of(
                new JournalLine("STORE-S-20260112", DAY3, "Stripe Clearing", 6108L, 0L,
                        "Store orders received, 2026-01-12, orders: 1"),
                new JournalLine("STORE-S-20260112", DAY3, "Gift Shop Sales", 0L, 6000L,
                        "Store sales before tax, 2026-01-12"),
                new JournalLine("STORE-S-20260112", DAY3, "Tax Owed", 0L, 108L,
                        "Sales tax collected: " + PENNSYLVANIA_LABEL),
                new JournalLine("STORE-R-20260112", DAY3, "=Returns", 10200L, 0L,
                        "Store refunds before tax, 2026-01-12, refunds: 2"),
                new JournalLine("STORE-R-20260112", DAY3, "Tax Owed", 108L, 0L,
                        "Sales tax refunded: " + PENNSYLVANIA_LABEL),
                new JournalLine("STORE-R-20260112", DAY3, "Tax Owed", 347L, 0L, "Sales tax refunded: " + TEXAS_LABEL),
                new JournalLine("STORE-R-20260112", DAY3, "Stripe Clearing", 0L, 10655L,
                        "Store refunds paid out, 2026-01-12")));
        Assert.assertEquals(journal.size(), 17);
        // An account name is typed text too: a formula there is defused in the file.
        Assert.assertTrue(StoreReports.quickBooksCsv(orders, THREE_DAYS, accounts).contains(",'=Returns,102.00,,"));
    }

    @Test
    public void aDayWithNothingHasNoEntryAndAZeroLineIsLeftOutAndAReversalSwapsSides() {
        final StoreOrder untaxed = order(ORG, CHICAGO, utc(1, 10, 16, 0), Person.Id.from("buyer-u"), "Kai Dunn",
                "kai@example.com", null, TaxMode.NONE,
                exempt(ROSARY, "Olive Wood Rosary", TaxCategory.GENERAL, 1800L, 1, TaxResult.NOT_COLLECTED));
        // 5.00 given back the afternoon of the sale, and taken back by the processor two days later.
        untaxed.addRefund(utc(1, 10, 21, 0), 500L, 0L);
        untaxed.addRefund(utc(1, 12, 18, 0), -500L, 0L);

        final List<JournalLine> journal = StoreReports.journal(List.of(untaxed), THREE_DAYS, null);

        Assert.assertEquals(journal, List.of(
                // No tax was collected, so the sales entry has no tax line at all.
                new JournalLine("STORE-S-20260110", DAY1, StoreAccounts.DEFAULT_CLEARING, 1800L, 0L,
                        "Store orders received, 2026-01-10, orders: 1"),
                new JournalLine("STORE-S-20260110", DAY1, StoreAccounts.DEFAULT_SALES, 0L, 1800L,
                        "Store sales before tax, 2026-01-10"),
                new JournalLine("STORE-R-20260110", DAY1, StoreAccounts.DEFAULT_REFUNDS, 500L, 0L,
                        "Store refunds before tax, 2026-01-10, refunds: 1"),
                new JournalLine("STORE-R-20260110", DAY1, StoreAccounts.DEFAULT_CLEARING, 0L, 500L,
                        "Store refunds paid out, 2026-01-10"),
                // Jan 11 saw nothing. A refund taken back is the same money on the other side of each account.
                new JournalLine("STORE-R-20260112", DAY3, StoreAccounts.DEFAULT_REFUNDS, 0L, 500L,
                        "Store refunds before tax, 2026-01-12, refunds: 1"),
                new JournalLine("STORE-R-20260112", DAY3, StoreAccounts.DEFAULT_CLEARING, 500L, 0L,
                        "Store refunds paid out, 2026-01-12")));
        Assert.assertEquals(StoreReports.journal(List.of(), THREE_DAYS, new StoreAccounts()), List.of());
    }

    @Test
    public void anEntryThatDoesNotBalanceThrowsInsteadOfBeingWritten() {
        final List<JournalLine> offByACent = List.of(
                JournalLine.debit("STORE-S-20260110", DAY1, "Clearing", 14825L, "received"),
                JournalLine.credit("STORE-S-20260110", DAY1, "Sales", 13695L, "sales"),
                JournalLine.credit("STORE-S-20260110", DAY1, "Tax", 1129L, "tax"));

        final IllegalStateException refused = Assert.expectThrows(IllegalStateException.class,
                () -> StoreReports.balanced(offByACent));
        Assert.assertEquals(refused.getMessage(),
                "Journal entry STORE-S-20260110 does not balance: debits 148.25, credits 148.24");

        final List<JournalLine> even = List.of(
                JournalLine.debit("STORE-S-20260110", DAY1, "Clearing", 14825L, "received"),
                JournalLine.credit("STORE-S-20260110", DAY1, "Sales", 13695L, "sales"),
                JournalLine.credit("STORE-S-20260110", DAY1, "Tax", 0L, "no tax collected"),
                JournalLine.credit("STORE-S-20260110", DAY1, "Tax", 1130L, "tax"));
        Assert.assertEquals(StoreReports.balanced(even).size(), 3, "balanced, and its zero line is dropped");
    }

    /**
     * The property behind the pinned cases: for ANY set of orders and refunds (dated, undated, reversed, in any
     * zone) every entry's debits equal its credits to the cent, every line sits on exactly one side, and the
     * clearing account ends where the summary says the money did.
     */
    @Test
    public void everyJournalEntryOfRandomOrderSetsBalancesToTheCent() {
        final List<ZoneId> zones = List.of(CHICAGO, ZoneId.of("Asia/Tokyo"), ZoneId.of("Pacific/Honolulu"),
                ZoneId.of("UTC"));
        for (int seed = 1; seed <= 60; seed++) {
            final Random random = new Random(seed);
            final ZoneId zone = zones.get(seed % zones.size());
            final List<StoreOrder> made = randomOrders(random, zone);
            final Period period = new Period(DAY1.minusDays(1), DAY3.plusDays(2), zone);

            final List<JournalLine> journal = StoreReports.journal(made, period, new StoreAccounts());

            final Map<String, Long> balance = new LinkedHashMap<>();
            long clearing = 0L;
            for (final JournalLine line : journal) {
                Assert.assertTrue(line.debitCents() >= 0L && line.creditCents() >= 0L, "seed " + seed);
                Assert.assertTrue((line.debitCents() == 0L) != (line.creditCents() == 0L),
                        "exactly one side is set, seed " + seed + ": " + line);
                balance.merge(line.journalNo(), line.debitCents() - line.creditCents(), Long::sum);
                if (StoreAccounts.DEFAULT_CLEARING.equals(line.account())) {
                    clearing += line.debitCents() - line.creditCents();
                }
            }
            for (final Map.Entry<String, Long> entry : balance.entrySet()) {
                Assert.assertEquals(entry.getValue().longValue(), 0L, entry.getKey() + " of seed " + seed);
            }
            Assert.assertEquals(clearing, StoreReports.summary(made, period).netCents(),
                    "the clearing account holds what was received and kept, seed " + seed);
        }
    }

    private static List<StoreOrder> randomOrders(final Random random, final ZoneId zone) {
        final List<PickupSnapshot> pickups = new ArrayList<>(List.of(StoreOrderFixtures.texas(),
                StoreOrderFixtures.pennsylvania()));
        pickups.add(null);
        final List<StoreOrder> made = new ArrayList<>();
        final int count = 1 + random.nextInt(12);
        for (int i = 0; i < count; i++) {
            final LocalDateTime placed = DAY1.atStartOfDay().plusMinutes(random.nextInt(3 * 24 * 60));
            final List<OrderLine> lines = new ArrayList<>();
            for (int line = 1 + random.nextInt(4); line > 0; line--) {
                lines.add(taxed("PRD" + line, "Item " + line, TaxCategory.GENERAL, 1L + random.nextInt(9_999),
                        1 + random.nextInt(5), TEXAS_PPM, random.nextInt(900)));
            }
            final StoreOrder order = order(ORG, zone, placed, Person.Id.from("buyer-" + i), "Buyer " + i,
                    "buyer" + i + "@example.com", pickups.get(random.nextInt(pickups.size())), TaxMode.MANUAL,
                    lines.toArray(new OrderLine[0]));
            addRandomRefunds(random, order, placed);
            made.add(order);
        }
        return made;
    }

    private static void addRandomRefunds(final Random random, final StoreOrder order, final LocalDateTime placed) {
        for (int refund = random.nextInt(4); refund > 0; refund--) {
            final long cents = random.nextLong(order.getTotalCents() + 1L) * (random.nextInt(5) == 0 ? -1L : 1L);
            final long tax = cents * order.getTaxCents() / Math.max(1L, order.getTotalCents());
            refunded(order, placed.plusMinutes(random.nextInt(2 * 24 * 60)), cents, tax);
        }
        if (random.nextInt(4) == 0) {
            // A part of the cumulative figure that no entry dates.
            order.setRefundedCents(order.getRefundedCents() + 250L);
            order.setRefundedTaxCents(order.getRefundedTaxCents() + 19L);
        }
    }
}
