package org.paulsens.trip.action;

import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.faces.context.PartialViewContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.action.StoreOrderFixtures.Shop;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.StoreDAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.ProductOption;
import org.paulsens.trip.model.store.ProductStatus;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.store.StoreReports;
import org.paulsens.trip.store.StoreReports.OrderSheet;
import org.paulsens.trip.store.StoreReports.Period;
import org.paulsens.trip.store.StoreReports.Summary;
import org.paulsens.trip.store.TaxResult;
import org.paulsens.trip.util.CsvText;
import org.paulsens.trip.web.ContentDisposition;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * {@link StoreReportCommands}: who may ask for a store's reports, which period two dates mean, which orders are
 * read for it, and the file a download sends. The figures are {@code StoreReports}' and have their own golden
 * test; here they are small enough to add up by hand, and every store is the test's own (an order is never
 * deleted, so a report of a shared organization would also count what another class sold there).
 */
public class StoreReportCommandsTest {

    private static final Summary NOTHING = new Summary(0, 0, 0L, 0L, 0L, 0L, 0L);
    private static final String NOT_ALLOWED =
            "Not allowed: Only a Store Admin of this organization can see its store reports.";
    private static final Locale ES = Locale.forLanguageTag("es");
    private static final Locale HR = Locale.forLanguageTag("hr");

    private AuditCommands audit;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void aFreshAuditTrail() {
        audit = Mockito.mock(AuditCommands.class);
    }

    // ------------------------------------------------------------------ helpers

    private StoreReportCommands reportsOf(final Shop shop) {
        return reportsFor(shop::staff);
    }

    private StoreReportCommands reportsFor(final Supplier<Caller> caller) {
        return new StoreReportCommands(new StoreAccess(caller), () -> audit);
    }

    /** A saved one-mug order ($15.00, no tax) placed at {@code utc}. */
    private static StoreOrder placed(final Shop shop, final LocalDateTime utc, final String tag) {
        return StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(shop, utc, Person.Id.from("buyer-" + tag),
                "Buyer " + tag, tag.toLowerCase(Locale.ROOT) + "@example.com"));
    }

    /** The order ids of an orders file, in the file's order. */
    private static List<String> idsIn(final String ordersCsv) {
        return CsvText.records(ordersCsv).stream().skip(1).map(row -> row.get(1)).toList();
    }

    private static List<String> growls(final Runnable call) {
        return TestFaces.growlsOf(new HashMap<>(), call);
    }

    private static <T> T against(final DAO store, final Supplier<T> body) {
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(store);
            return body.get();
        }
    }

    private static <T> T reading(final Locale locale, final Supplier<T> body) {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.system().withLocale(locale)).call(body::get);
    }

    // ------------------------------------------------------------------ the period

    /**
     * The two days are days of the STORE's calendar, the last one included: an order a second inside either edge
     * counts, one a second outside does not, and the store is asked for exactly that UTC range (with the
     * look-back before it).
     */
    private void assertEdges(final String zone, final String from, final String to, final LocalDateTime firstUtc,
            final LocalDateTime endUtc, final LocalDateTime lookbackUtc) {
        final Shop shop = StoreOrderFixtures.shop("Edge", zone);
        placed(shop, firstUtc.minusSeconds(1), "Before");
        final StoreOrder first = placed(shop, firstUtc, "First");
        final StoreOrder last = placed(shop, endUtc.minusSeconds(1), "Last");
        placed(shop, endUtc, "After");
        final DAO watched = Mockito.spy(DAO.getInstance());
        final StoreReportCommands reports = reportsOf(shop);

        final String file = against(watched, () -> reports.ordersCsv(shop.orgId(), from, to));

        Assert.assertEquals(idsIn(file), List.of(first.getOrderId(), last.getOrderId()), zone);
        Mockito.verify(watched).queryStoreOrders(shop.orgId(), lookbackUtc, endUtc);
        final List<List<String>> rows = CsvText.records(file);
        Assert.assertEquals(rows.get(1).subList(2, 4), List.of(from, "00:00:00"), "the store's own clock");
        Assert.assertEquals(rows.get(2).subList(2, 4), List.of(to, "23:59:59"));
        Assert.assertEquals(reports.summary(shop.orgId(), from, to), new Summary(2, 2, 3000L, 0L, 0L, 3000L, 0L));
        Assert.assertEquals(reports.roster(shop.orgId(), "", from, to).size(), 2);
    }

    @Test
    public void thePeriodIsTheStoresOwnDaysInAZoneWestOfUtc() {
        assertEdges("America/Los_Angeles", "2026-01-10", "2026-01-12", LocalDateTime.of(2026, 1, 10, 8, 0),
                LocalDateTime.of(2026, 1, 13, 8, 0), LocalDateTime.of(2025, 1, 9, 8, 0));
    }

    @Test
    public void thePeriodIsTheStoresOwnDaysInAZoneEastOfUtc() {
        assertEdges("Asia/Tokyo", "2026-01-10", "2026-01-12", LocalDateTime.of(2026, 1, 9, 15, 0),
                LocalDateTime.of(2026, 1, 12, 15, 0), LocalDateTime.of(2025, 1, 8, 15, 0));
    }

    /** The day the clocks go forward is 23 hours long, and the day they go back 25: each still starts at midnight. */
    @Test
    public void aDayOfADaylightSavingChangeIsStillOneDayOfTheStore() {
        assertEdges("America/Chicago", "2026-03-08", "2026-03-08", LocalDateTime.of(2026, 3, 8, 6, 0),
                LocalDateTime.of(2026, 3, 9, 5, 0), LocalDateTime.of(2025, 3, 7, 6, 0));
        assertEdges("America/Chicago", "2026-11-01", "2026-11-01", LocalDateTime.of(2026, 11, 1, 5, 0),
                LocalDateTime.of(2026, 11, 2, 6, 0), LocalDateTime.of(2025, 10, 31, 5, 0));
    }

    /**
     * No dates is the current month WHERE THE STORE IS. At noon UTC on the last day of 2026 it is already
     * January on Kiritimati (fourteen hours ahead) and still December in Pago Pago (eleven behind): each store's
     * blank period is its own month, and the same order is in one store's month and not the other's.
     */
    @Test
    public void noDatesIsTheCurrentMonthWhereTheStoreIs() {
        final ZoneId ahead = ZoneId.of("Pacific/Kiritimati");
        final ZoneId behind = ZoneId.of("Pacific/Pago_Pago");
        final Shop east = StoreOrderFixtures.shop("East", ahead.getId());
        final Shop west = StoreOrderFixtures.shop("West", behind.getId());
        // 09:00 UTC on Dec 31: 23:00 that day on Kiritimati, 22:00 on Dec 30 in Pago Pago.
        final LocalDateTime evening = LocalDateTime.of(2026, 12, 31, 9, 0);
        // 11:00 UTC on Dec 31: 01:00 on Jan 1 on Kiritimati, midnight starting Dec 31 in Pago Pago.
        final LocalDateTime night = LocalDateTime.of(2026, 12, 31, 11, 0);
        final StoreOrder eastOld = placed(east, evening, "EastOld");
        final StoreOrder eastNew = placed(east, night, "EastNew");
        final StoreOrder westOld = placed(west, evening, "WestOld");
        final StoreOrder westNew = placed(west, night, "WestNew");
        final LocalDate newYear = LocalDate.of(2027, 1, 1);
        final LocalDate newYearsEve = LocalDate.of(2026, 12, 31);
        final StoreReportCommands eastReports = reportsOf(east);
        final StoreReportCommands westReports = reportsOf(west);

        try (MockedStatic<LocalDate> clock = Mockito.mockStatic(LocalDate.class, Mockito.CALLS_REAL_METHODS)) {
            clock.when(() -> LocalDate.now(ahead)).thenReturn(newYear);
            clock.when(() -> LocalDate.now(behind)).thenReturn(newYearsEve);

            for (final String blank : new String[] {null, "", "  ", "not-a-date", "2026-13-45"}) {
                Assert.assertEquals(eastReports.periodStart(east.orgId(), blank, blank), "2027-01-01");
                Assert.assertEquals(eastReports.periodEnd(east.orgId(), blank, blank), "2027-01-31");
                Assert.assertEquals(westReports.periodStart(west.orgId(), blank, blank), "2026-12-01");
                Assert.assertEquals(westReports.periodEnd(west.orgId(), blank, blank), "2026-12-31");
            }
            Assert.assertEquals(idsIn(eastReports.ordersCsv(east.orgId(), null, null)),
                    List.of(eastNew.getOrderId()), "an hour into the store's new month");
            Assert.assertEquals(idsIn(westReports.ordersCsv(west.orgId(), "", "")),
                    List.of(westOld.getOrderId(), westNew.getOrderId()), "both on the last days of the store's month");
            Assert.assertFalse(idsIn(eastReports.ordersCsv(east.orgId(), null, null)).contains(eastOld.getOrderId()));
            Assert.assertEquals(eastReports.periodLabel(east.orgId(), null, null), "Jan 1, 2027 to Jan 31, 2027");
        }
    }

    @Test
    public void aLoneDateRunsThroughItsMonthAndDatesTheWrongWayRoundAreSwapped() {
        final Shop shop = StoreOrderFixtures.shop("Dates", "America/Chicago");
        final StoreReportCommands reports = reportsOf(shop);
        final String org = shop.orgId();

        Assert.assertEquals(List.of(reports.periodStart(org, "2026-02-10", null), reports.periodEnd(org, "2026-02-10",
                "")), List.of("2026-02-10", "2026-02-28"), "a lone first day runs to the end of its month");
        Assert.assertEquals(List.of(reports.periodStart(org, " ", "2028-02-10"), reports.periodEnd(org, null,
                "2028-02-10")), List.of("2028-02-01", "2028-02-10"), "a lone last day starts its month");
        Assert.assertEquals(List.of(reports.periodStart(org, "2026-03-09", "2026-03-02"), reports.periodEnd(org,
                "2026-03-09", "2026-03-02")), List.of("2026-03-02", "2026-03-09"));
        Assert.assertEquals(reports.periodStart(org, " 2026-03-02 ", "2026-03-02"), "2026-03-02");
        // The period is the caller's to NAME whoever they are; what it holds is gated.
        Assert.assertEquals(reportsFor(TenancyFixtures::siteAdminCaller).periodEnd("no-such-organization",
                "2026-02-10", null), "2026-02-28");
    }

    @Test
    public void thePeriodIsWrittenInTheReadersLanguage() {
        final Shop shop = StoreOrderFixtures.shop("Label", "America/Chicago");
        final StoreReportCommands reports = reportsOf(shop);

        Assert.assertEquals(reports.periodLabel(shop.orgId(), "2026-12-01", "2026-12-31"),
                "Dec 1, 2026 to Dec 31, 2026");
        final String spanish = reading(ES, () -> reports.periodLabel(shop.orgId(), "2026-12-01", "2026-12-31"));
        Assert.assertTrue(spanish.matches("1 dic\\.? 2026 a 31 dic\\.? 2026"), spanish);
        final String croatian = reading(HR, () -> reports.periodLabel(shop.orgId(), "2026-12-01", "2026-12-31"));
        Assert.assertTrue(croatian.matches("1\\. pro 2026\\. do 31\\. pro 2026\\."), croatian);
        Assert.assertEquals(reports.periodLabel(shop.orgId(), "2026-12-05", "2026-12-05"), "Dec 5, 2026",
                "one day is written once");
    }

    // ------------------------------------------------------------------ which orders are read

    /**
     * A refund counts in the period it was MADE in, so the read reaches back 366 days before the period for the
     * orders it was made on; a refund made later than that after its sale is not found (the documented bound).
     */
    @Test
    public void aRefundMadeInThePeriodIsFoundOnAnOrderFromLongBeforeIt() {
        final Shop shop = StoreOrderFixtures.shop("Back", "America/Chicago");
        final LocalDateTime inPeriod = LocalDateTime.of(2026, 6, 15, 18, 0);
        final StoreOrder old = StoreOrderFixtures.create(StoreOrderFixtures.refunded(StoreOrderFixtures.simpleOrder(
                shop, LocalDateTime.of(2025, 8, 20, 18, 0), Person.Id.from("buyer-old"), "Olga Old",
                "olga@example.com"), inPeriod, 600L, 0L));
        // Sold on the first day the look-back reaches (June 1 2026 less 366 days is May 31 2025).
        StoreOrderFixtures.create(StoreOrderFixtures.refunded(StoreOrderFixtures.simpleOrder(shop,
                LocalDateTime.of(2025, 5, 31, 5, 0), Person.Id.from("buyer-edge"), "Eve Edge", "eve@example.com"),
                inPeriod.plusDays(1), 100L, 0L));
        // A second too old for the look-back, and refunded in the period all the same.
        StoreOrderFixtures.create(StoreOrderFixtures.refunded(StoreOrderFixtures.simpleOrder(shop,
                LocalDateTime.of(2025, 5, 31, 4, 59, 59), Person.Id.from("buyer-lost"), "Lou Lost",
                "lou@example.com"), inPeriod, 7L, 0L));
        // Refunded BEFORE the period, and AFTER it: neither is this period's refund.
        StoreOrderFixtures.create(StoreOrderFixtures.refunded(StoreOrderFixtures.simpleOrder(shop,
                LocalDateTime.of(2026, 5, 20, 18, 0), Person.Id.from("buyer-may"), "May Early", "may@example.com"),
                LocalDateTime.of(2026, 5, 31, 18, 0), 30L, 0L));
        final StoreOrder june = StoreOrderFixtures.create(StoreOrderFixtures.refunded(StoreOrderFixtures.simpleOrder(
                shop, LocalDateTime.of(2026, 6, 20, 18, 0), Person.Id.from("buyer-june"), "June Late",
                "june@example.com"), LocalDateTime.of(2026, 7, 1, 5, 0), 50L, 0L));
        final StoreReportCommands reports = reportsOf(shop);

        final Summary summary = reports.summary(shop.orgId(), "2026-06-01", "2026-06-30");

        Assert.assertEquals(summary, new Summary(1, 1, 1500L, 0L, 700L, 800L, 0L),
                "June's one sale; 6.00 and 1.00 refunded in June on orders of last year");
        Assert.assertEquals(idsIn(reports.ordersCsv(shop.orgId(), "2026-06-01", "2026-06-30")),
                List.of(june.getOrderId()), "an order sold before the period is not one of its sales");
        Assert.assertEquals(reports.summary(shop.orgId(), "2025-08-01", "2025-08-31"),
                new Summary(1, 1, 1500L, 0L, 0L, 1500L, 0L), "sold in August, refunded the next June");
        Assert.assertEquals(StoreOrderFixtures.stored(old).getRefundedCents(), 600L);
    }

    @Test
    public void aPeriodOfMoreOrdersThanOnePageHoldsEveryOneOfThem() {
        final Shop shop = StoreOrderFixtures.shop("Busy", "America/Chicago");
        final int count = 2 * StoreDAO.MAX_PAGE + 50;
        final LocalDateTime start = LocalDateTime.of(2026, 4, 2, 12, 0);
        for (int i = 0; i < count; i++) {
            placed(shop, start.plusMinutes(i), "B" + i);
        }
        final StoreReportCommands reports = reportsOf(shop);

        Assert.assertEquals(reports.summary(shop.orgId(), "2026-04-01", "2026-04-30"),
                new Summary(count, count, 1500L * count, 0L, 0L, 1500L * count, 0L));
        final List<String> ids = idsIn(reports.ordersCsv(shop.orgId(), "2026-04-01", "2026-04-30"));
        Assert.assertEquals(ids.size(), count);
        Assert.assertEquals(ids.stream().distinct().count(), count, "none twice");
        Assert.assertEquals(reports.byProduct(shop.orgId(), "2026-04-01", "2026-04-30").get(0).quantity(), count);
    }

    /** One page asks for several reports of one period: the orders are read once for the request. */
    @Test
    public void thePagesReportsOfOnePeriodShareOneReadOfTheOrders() {
        final Shop shop = StoreOrderFixtures.shop("Memo", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 4, 2, 12, 0), "Memo");
        final StoreReportCommands reports = reportsOf(shop);
        final String org = shop.orgId();
        final DAO watched = Mockito.spy(DAO.getInstance());
        TestFaces.install(new HashMap<>());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(watched);

            Assert.assertEquals(reports.summary(org, "2026-04-01", "2026-04-30").orders(), 1);
            Assert.assertEquals(reports.byProduct(org, "2026-04-01", "2026-04-30").size(), 1);
            Assert.assertEquals(reports.taxByJurisdiction(org, "2026-04-01", "2026-04-30").size(), 1);
            Assert.assertEquals(reports.roster(org, null, "2026-04-01", "2026-04-30").size(), 1);
            Assert.assertFalse(reports.linesCsv(org, "2026-04-01", "2026-04-30").isEmpty());
            Mockito.verify(watched, Mockito.times(1)).queryStoreOrders(ArgumentMatchers.eq(org),
                    ArgumentMatchers.any(), ArgumentMatchers.any());

            Assert.assertEquals(reports.summary(org, "2026-05-01", "2026-05-31").orders(), 0, "another period");
            Mockito.verify(watched, Mockito.times(2)).queryStoreOrders(ArgumentMatchers.eq(org),
                    ArgumentMatchers.any(), ArgumentMatchers.any());
        } finally {
            TestFaces.clear();
        }
    }

    // ------------------------------------------------------------------ the reports themselves

    private static final String FEB_FROM = "2026-02-01";
    private static final String FEB_TO = "2026-02-28";

    /** A product with two options in a deliberate order (not the alphabet's), saved. */
    private static StoreProduct tee(final Shop shop) {
        return StoreOrderFixtures.saved(StoreProduct.builder().orgId(shop.orgId()).productId(StoreIds.newId())
                .title("Trip T-Shirt").status(ProductStatus.ACTIVE)
                .options(List.of(ProductOption.builder().name("Size").values(List.of("S", "M", "L")).build(),
                        ProductOption.builder().name("Color").values(List.of("Navy", "White")).build()))
                .variants(List.of(StoreVariant.builder().variantId(StoreIds.newId())
                        .optionValues(List.of("M", "Navy")).priceCents(2000L).build()))
                .build());
    }

    private static OrderLine teeLine(final StoreProduct tee, final int quantity, final long taxCents,
            final String size, final String color, final String tripId) {
        final OrderLine line = StoreOrderFixtures.taxed(tee.getProductId(), "Trip T-Shirt", TaxCategory.CLOTHING,
                2000L, quantity, StoreOrderFixtures.TEXAS_PPM, taxCents, "Size", size, "Color", color);
        line.setTripIds(List.of(tripId));
        return line;
    }

    /**
     * Two February orders at the Texas desk: Ana's two navy M shirts (40.00 + 3.30 tax) for a trip of this
     * organization, and Ben's white L shirt (20.00 + 1.65) for a trip of ANOTHER organization with a book that
     * is not taxed there (10.00).
     */
    @Test
    public void theReportsOfAPeriodAddUpAndAreTheStoresOwnFigures() {
        final Shop shop = StoreOrderFixtures.openShop("Books", "America/Chicago");
        final Shop neighbor = StoreOrderFixtures.shop("Next", "America/Chicago");
        final StoreProduct tee = tee(shop);
        final Trip ours = TenancyFixtures.tripOwnedBy(organization(shop));
        final Trip theirs = TenancyFixtures.tripOwnedBy(organization(neighbor));
        StoreOrderFixtures.create(StoreOrderFixtures.order(shop.orgId(), shop.zone(),
                LocalDateTime.of(2026, 2, 3, 18, 0), Person.Id.from("buyer-ana"), "Ana Alvarez", "ana@example.com",
                StoreOrderFixtures.texas(), TaxMode.MANUAL, teeLine(tee, 2, 330L, "M", "Navy", ours.getId())));
        StoreOrderFixtures.create(StoreOrderFixtures.order(shop.orgId(), shop.zone(),
                LocalDateTime.of(2026, 2, 10, 18, 0), Person.Id.from("buyer-ben"), "Ben Brown", "ben@example.com",
                StoreOrderFixtures.texas(), TaxMode.MANUAL, teeLine(tee, 1, 165L, "L", "White", theirs.getId()),
                StoreOrderFixtures.exempt("PRDBOOK001", "Prayer Book", TaxCategory.BOOK, 1000L, 1,
                        TaxResult.CATEGORY_EXEMPT)));
        final StoreReportCommands reports = reportsOf(shop);
        final String org = shop.orgId();
        final Period february = new Period(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28), shop.zone());
        final List<StoreOrder> stored = DAO.getInstance().queryStoreOrders(org, february.lookbackUtc(),
                february.toUtcExclusive());

        Assert.assertEquals(reports.summary(org, FEB_FROM, FEB_TO), new Summary(2, 4, 7000L, 495L, 0L, 7495L, 0L));

        Assert.assertEquals(reports.byProduct(org, FEB_FROM, FEB_TO), StoreReports.byProduct(stored, february));
        Assert.assertEquals(reports.byProduct(org, FEB_FROM, FEB_TO).stream()
                .mapToLong(StoreReports.ProductRow::salesCents).sum(), 7000L);

        final List<StoreReports.TaxRow> tax = reports.taxByJurisdiction(org, FEB_FROM, FEB_TO);
        Assert.assertEquals(tax, StoreReports.taxByJurisdiction(stored, february));
        Assert.assertEquals(tax.size(), 1);
        Assert.assertEquals(tax.get(0).jurisdictionLabel(), StoreOrderFixtures.TEXAS_LABEL);
        Assert.assertEquals(List.of(tax.get(0).taxableCents(), tax.get(0).exemptCents(), tax.get(0).taxCents()),
                List.of(6000L, 1000L, 495L));

        // A trip's title is read only for a trip of THIS organization; another's is an id without a name.
        final Map<String, String> titles = new HashMap<>();
        reports.byTrip(org, FEB_FROM, FEB_TO).forEach(row -> titles.put(row.tripId(), row.tripTitle()));
        Assert.assertEquals(titles, Map.of(ours.getId(), ours.getTitle(), theirs.getId(), ""));

        final OrderSheet sheet = reports.orderSheet(org, tee.getProductId(), FEB_FROM, FEB_TO);
        Assert.assertEquals(sheet.title(), "Trip T-Shirt");
        Assert.assertEquals(List.of(sheet.rowName(), sheet.columnName()), List.of("Size", "Color"));
        Assert.assertEquals(sheet.rows(), List.of("S", "M", "L"), "the product's own order, sold or not");
        Assert.assertEquals(sheet.columns(), List.of("Navy", "White"));
        Assert.assertEquals(List.of(sheet.quantity("M", "Navy"), sheet.quantity("L", "White"),
                sheet.quantity("S", "Navy"), sheet.total()), List.of(2, 1, 0, 3));

        Assert.assertEquals(reports.roster(org, "", FEB_FROM, FEB_TO), StoreReports.roster(stored, february, ""));
        Assert.assertEquals(reports.roster(org, tee.getProductId(), FEB_FROM, FEB_TO).stream()
                .map(StoreReports.RosterRow::buyerName).toList(), List.of("Ana Alvarez", "Ben Brown"));
        Assert.assertEquals(reports.roster(org, "PRDBOOK001", FEB_FROM, FEB_TO).size(), 1);

        Assert.assertEquals(reports.linesCsv(org, FEB_FROM, FEB_TO), StoreReports.linesCsv(stored, february));
        Assert.assertEquals(CsvText.records(reports.linesCsv(org, FEB_FROM, FEB_TO)).size(), 4);
        Assert.assertEquals(reports.taxCsv(org, FEB_FROM, FEB_TO), StoreReports.taxCsv(stored, february));
        Assert.assertEquals(reports.rosterCsv(org, " " + tee.getProductId() + " ", FEB_FROM, FEB_TO),
                StoreReports.rosterCsv(stored, february, tee.getProductId()));
        Assert.assertEquals(reports.rosterCsv(org, null, FEB_FROM, FEB_TO),
                StoreReports.rosterCsv(stored, february, ""));
        final String journal = reports.quickBooksCsv(org, FEB_FROM, FEB_TO);
        Assert.assertEquals(journal, StoreReports.quickBooksCsv(stored, february,
                StoreOrderFixtures.settingsOf(org).getAccounts()));
        Assert.assertTrue(journal.contains("SENTINEL Clearing"), "the organization's own account names: " + journal);
        Assert.assertTrue(journal.contains("STORE-S-20260203") && journal.contains("STORE-S-20260210"), journal);
    }

    private static Organization organization(final Shop shop) {
        return DAO.getInstance().getOrganization(Organization.Id.from(shop.orgId()), Cached.NO).orElseThrow();
    }

    @Test
    public void aSheetNobodyOrderedFromYetTakesItsNamesFromTheProduct() {
        final Shop shop = StoreOrderFixtures.shop("Sheet", "America/Chicago");
        final StoreProduct tee = tee(shop);
        final StoreProduct plain = StoreOrderFixtures.saved(StoreProduct.builder().orgId(shop.orgId())
                .productId(StoreIds.newId()).title("Olive Wood Cross").status(ProductStatus.ACTIVE)
                .variants(List.of(StoreVariant.builder().variantId(StoreIds.newId()).priceCents(900L).build()))
                .build());
        final StoreProduct oneOption = StoreOrderFixtures.saved(StoreProduct.builder().orgId(shop.orgId())
                .productId(StoreIds.newId()).status(ProductStatus.DRAFT)
                .options(List.of(ProductOption.builder().values(List.of("One size")).build()))
                .variants(List.of(StoreVariant.builder().variantId(StoreIds.newId())
                        .optionValues(List.of("One size")).priceCents(900L).build()))
                .build());
        final StoreReportCommands reports = reportsOf(shop);
        final String org = shop.orgId();

        final OrderSheet unsold = reports.orderSheet(org, tee.getProductId(), FEB_FROM, FEB_TO);
        Assert.assertEquals(List.of(unsold.title(), unsold.rowName(), unsold.columnName()),
                List.of("Trip T-Shirt", "Size", "Color"));
        Assert.assertEquals(unsold.rows(), List.of("S", "M", "L"));
        Assert.assertEquals(unsold.total(), 0);
        final OrderSheet single = reports.orderSheet(org, plain.getProductId(), FEB_FROM, FEB_TO);
        Assert.assertEquals(List.of(single.title(), single.rowName(), single.columnName()),
                List.of("Olive Wood Cross", "", ""));
        Assert.assertFalse(single.hasColumns());
        final OrderSheet unnamed = reports.orderSheet(org, oneOption.getProductId(), FEB_FROM, FEB_TO);
        Assert.assertEquals(List.of(unnamed.title(), unnamed.rowName(), unnamed.columnName()), List.of("", "", ""));
        Assert.assertEquals(unnamed.rows(), List.of("One size"));
        final OrderSheet unknown = reports.orderSheet(org, "no-such-product", FEB_FROM, FEB_TO);
        Assert.assertEquals(List.of(unknown.title(), unknown.total()), List.of("", 0));
        Assert.assertEquals(unknown.rows(), List.of());
    }

    // ------------------------------------------------------------------ how an order was paid

    private static Payment payment(final String paymentId, final String orgId, final ProcessorType type,
            final String captureId, final String orderRef) {
        final Payment payment = Payment.builder().paymentId(paymentId).orgId(orgId)
                .payerId(Person.Id.from("buyer-paid")).processorType(type).captureId(captureId).orderRef(orderRef)
                .status(Payment.Status.CREATED).createdAt(LocalDateTime.of(2026, 2, 3, 18, 0))
                .allocations(List.of()).totalChargedCents(1500L).build();
        try {
            Assert.assertTrue(DAO.getInstance().createPayment(payment));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return payment;
    }

    /**
     * The orders file reads each order's payment row for the method and the processor's reference, and only a
     * row of THIS organization: an order pointing at another organization's payment shows that payment's id and
     * nothing the row holds.
     */
    @Test
    public void theOrdersFileSaysHowEachOrderWasPaidFromThisOrganizationsPaymentsAlone() throws IOException {
        final Shop shop = StoreOrderFixtures.shop("Paid", "America/Chicago");
        final Shop neighbor = StoreOrderFixtures.shop("Payee", "America/Chicago");
        final LocalDateTime day = LocalDateTime.of(2026, 2, 3, 18, 0);
        final StoreOrder card = placed(shop, day, "Card");
        payment(card.getPaymentId(), shop.orgId(), ProcessorType.STRIPE, "ch_demo_card", "pi_demo_card");
        final StoreOrder bank = placed(shop, day.plusMinutes(1), "Bank");
        final Payment debit = payment(bank.getPaymentId(), shop.orgId(), ProcessorType.STRIPE, null, "pi_demo_bank");
        debit.setPricedForMethod("us_bank_account");
        Assert.assertTrue(DAO.getInstance().transitionPayment(debit, Payment.Status.CREATED));
        final StoreOrder check = placed(shop, day.plusMinutes(2), "Check");
        payment(check.getPaymentId(), shop.orgId(), ProcessorType.OFFLINE, "CHECK 1042", null);
        final StoreOrder untyped = placed(shop, day.plusMinutes(3), "Untyped");
        payment(untyped.getPaymentId(), shop.orgId(), null, null, null);
        final StoreOrder foreign = placed(shop, day.plusMinutes(4), "Foreign");
        payment(foreign.getPaymentId(), neighbor.orgId(), ProcessorType.STRIPE, "SENTINEL-capture", "SENTINEL-ref");
        final StoreOrder unpaid = placed(shop, day.plusMinutes(5), "NoRow");
        final StoreReportCommands reports = reportsOf(shop);

        final String file = reports.ordersCsv(shop.orgId(), FEB_FROM, FEB_TO);

        final Map<String, List<String>> paid = new HashMap<>();
        CsvText.records(file).stream().skip(1).forEach(row -> paid.put(row.get(1), row.subList(13, 15)));
        Assert.assertEquals(CsvText.records(file).get(0).subList(13, 15),
                List.of("Payment Method", "Payment Reference"));
        Assert.assertEquals(paid.get(card.getOrderId()), List.of("STRIPE", "ch_demo_card"), "the capture, when known");
        Assert.assertEquals(paid.get(bank.getOrderId()), List.of("STRIPE us_bank_account", "pi_demo_bank"));
        Assert.assertEquals(paid.get(check.getOrderId()), List.of("OFFLINE CHECK", "CHECK 1042"));
        Assert.assertEquals(paid.get(untyped.getOrderId()), List.of("", untyped.getPaymentId()));
        Assert.assertEquals(paid.get(foreign.getOrderId()), List.of("", foreign.getPaymentId()));
        Assert.assertEquals(paid.get(unpaid.getOrderId()), List.of("", unpaid.getPaymentId()));
        Assert.assertFalse(file.contains(StoreOrderFixtures.SENTINEL), "nothing of another organization's payment");

        // A payment table that cannot be read costs the file its payment columns, not the file.
        final DAO failing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IllegalStateException(StoreFailures.STORE_WORDS)).when(failing)
                .getPayment(ArgumentMatchers.any());
        final String without = against(failing, () -> reports.ordersCsv(shop.orgId(), FEB_FROM, FEB_TO));
        Assert.assertEquals(idsIn(without), idsIn(file));
        Assert.assertFalse(without.contains("ch_demo_card") || without.contains("RequestId"), without);
    }

    // ------------------------------------------------------------------ the download

    /** A full (not ajax) page request whose response body lands in {@code body}. */
    private static FacesContext pageRequest(final OutputStream body, final boolean ajax) throws IOException {
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequestMap()).thenReturn(new HashMap<>());
        Mockito.when(external.getResponseOutputStream()).thenReturn(body);
        final PartialViewContext partial = Mockito.mock(PartialViewContext.class);
        Mockito.when(partial.isAjaxRequest()).thenReturn(ajax);
        final FacesContext faces = Mockito.mock(FacesContext.class);
        Mockito.when(faces.getExternalContext()).thenReturn(external);
        Mockito.when(faces.getPartialViewContext()).thenReturn(partial);
        return TestFaces.install(faces);
    }

    private static List<String> saidOn(final FacesContext faces) {
        final ArgumentCaptor<FacesMessage> messages = ArgumentCaptor.forClass(FacesMessage.class);
        Mockito.verify(faces, Mockito.atLeast(0)).addMessage(ArgumentMatchers.any(), messages.capture());
        return messages.getAllValues().stream().map(FacesMessage::getSummary).toList();
    }

    @Test
    public void aDownloadSendsTheFileAsAnAttachmentNobodyCachesAndAuditsTheExport() throws IOException {
        final Shop shop = StoreOrderFixtures.shop("File", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 2, 3, 18, 0), "Zoë");
        final StoreReportCommands reports = reportsOf(shop);
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final FacesContext faces = pageRequest(body, false);
        try {
            reports.download(shop.orgId(), "orders", FEB_FROM, FEB_TO);
        } finally {
            TestFaces.clear();
        }

        final String fileName = "store-orders-2026-02-01-to-2026-02-28.csv";
        final ExternalContext response = faces.getExternalContext();
        Mockito.verify(response).setResponseContentType("text/csv");
        Mockito.verify(response).setResponseCharacterEncoding("UTF-8");
        Mockito.verify(response).setResponseContentLength(body.size());
        Mockito.verify(response).setResponseHeader("Content-Disposition", ContentDisposition.attachment(fileName));
        Assert.assertTrue(ContentDisposition.attachment(fileName).startsWith("attachment; filename=\"" + fileName));
        Mockito.verify(response).setResponseHeader("Cache-Control", "private, no-store");
        Mockito.verify(response, Mockito.never()).responseReset();
        Mockito.verify(faces).responseComplete();
        final byte[] sent = body.toByteArray();
        Assert.assertEquals(Arrays.copyOf(sent, 3), new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                "the mark Excel needs to read the file as UTF-8");
        final String text = new String(sent, 3, sent.length - 3, StandardCharsets.UTF_8);
        Assert.assertEquals(text, reports.ordersCsv(shop.orgId(), FEB_FROM, FEB_TO));
        Assert.assertTrue(text.contains("Buyer Zoë"), "an accented name arrives whole");
        Assert.assertEquals(saidOn(faces), List.of());
        Mockito.verify(audit).store(shop.orgId(), "report:orders", true,
                "Exported the store's orders report for 2026-02-01 to 2026-02-28 (" + fileName + ")");
        Mockito.verifyNoMoreInteractions(audit);
    }

    @Test
    public void everyReportDownloadsUnderItsOwnNameAndARosterOfOneProductIsARoster() {
        final Shop shop = StoreOrderFixtures.openShop("Names", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 2, 3, 18, 0), "Named");
        final StoreReportCommands reports = reportsOf(shop);
        final String org = shop.orgId();

        Assert.assertEquals(reports.reportNames(), List.of("orders", "lines", "tax", "quickbooks", "roster"));
        for (final String name : reports.reportNames()) {
            final StoreReportCommands.Export export = reports.export(org, " " + name + " ", FEB_FROM, FEB_TO);
            Assert.assertEquals(export.fileName(), "store-" + name + "-2026-02-01-to-2026-02-28.csv");
            Assert.assertFalse(export.csv().isEmpty(), name);
            Assert.assertEquals(new String(export.bytes(), StandardCharsets.UTF_8), '﻿' + export.csv());
            Mockito.verify(audit).store(ArgumentMatchers.eq(org), ArgumentMatchers.eq("report:" + name),
                    ArgumentMatchers.eq(true), ArgumentMatchers.contains("store-" + name + "-2026-02-01"));
        }
        Assert.assertEquals(reports.export(org, "orders", FEB_FROM, FEB_TO).csv(),
                reports.ordersCsv(org, FEB_FROM, FEB_TO));
        final StoreReportCommands.Export one = reports.export(org, "roster:PRDMUG0001", FEB_FROM, FEB_TO);
        Assert.assertEquals(one.fileName(), "store-roster-2026-02-01-to-2026-02-28.csv",
                "a product id never reaches a file name");
        Assert.assertEquals(one.csv(), reports.rosterCsv(org, "PRDMUG0001", FEB_FROM, FEB_TO));
        Assert.assertEquals(CsvText.records(one.csv()).size(), 2);
        Assert.assertEquals(CsvText.records(reports.export(org, "roster:no-such-product", FEB_FROM, FEB_TO).csv())
                .size(), 1, "the header alone");
        // A blank period names the file by the days it was read as.
        final String thisMonth = reports.periodStart(org, null, null);
        Assert.assertTrue(reports.export(org, "tax", null, null).fileName().startsWith("store-tax-" + thisMonth
                + "-to-"));
    }

    @Test
    public void anUnknownReportIsRefusedAndWritesNothing() throws IOException {
        final Shop shop = StoreOrderFixtures.shop("Unknown", "America/Chicago");
        final StoreReportCommands reports = reportsOf(shop);

        for (final String unknown : new String[] {null, "", "ORDERS", "order", "roster-x", "../orders", "payments"}) {
            Assert.assertEquals(growls(() -> Assert.assertNull(reports.export(shop.orgId(), unknown, FEB_FROM,
                    FEB_TO))), List.of("That report does not exist."), String.valueOf(unknown));
            Assert.assertEquals(reports.reportTitle(unknown), "");
            Assert.assertEquals(reports.reportSummary(unknown), "");
        }
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final FacesContext faces = pageRequest(body, false);
        try {
            reports.download(shop.orgId(), "payments", FEB_FROM, FEB_TO);
        } finally {
            TestFaces.clear();
        }
        Assert.assertEquals(saidOn(faces), List.of("That report does not exist."));
        Assert.assertEquals(body.size(), 0);
        Mockito.verify(faces, Mockito.never()).responseComplete();
        Mockito.verifyNoInteractions(audit);
    }

    @Test
    public void aDownloadOutsideAFullPageRequestSendsNothingAndSaysSo() throws IOException {
        final Shop shop = StoreOrderFixtures.shop("Ajax", "America/Chicago");
        final StoreReportCommands reports = reportsOf(shop);
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final FacesContext faces = pageRequest(body, true);
        try {
            reports.download(shop.orgId(), "orders", FEB_FROM, FEB_TO);
        } finally {
            TestFaces.clear();
        }

        Assert.assertEquals(saidOn(faces), List.of("The report could not be sent. Reload the page and try again."));
        Assert.assertEquals(body.size(), 0);
        Mockito.verify(faces, Mockito.never()).responseComplete();
        Mockito.verifyNoInteractions(audit);
        // With no page request at all there is nobody to tell, and still nothing is exported.
        reports.download(shop.orgId(), "orders", FEB_FROM, FEB_TO);
        Mockito.verifyNoInteractions(audit);
    }

    @Test
    public void aReaderWhoWentAwayMidDownloadEndsTheResponseAllTheSame() throws IOException {
        final Shop shop = StoreOrderFixtures.shop("Gone", "America/Chicago");
        final StoreReportCommands reports = reportsOf(shop);
        final OutputStream closed = Mockito.mock(OutputStream.class);
        Mockito.doThrow(new IOException("Broken pipe")).when(closed).write(ArgumentMatchers.any(byte[].class));
        final FacesContext faces = pageRequest(closed, false);
        try {
            reports.download(shop.orgId(), "tax", FEB_FROM, FEB_TO);
        } finally {
            TestFaces.clear();
        }

        Mockito.verify(faces).responseComplete();
        Assert.assertEquals(saidOn(faces), List.of());
    }

    // ------------------------------------------------------------------ failures

    @Test
    public void ordersThatCannotBeReadAreAFixedSentenceAndEmptyReports() {
        final Shop shop = StoreOrderFixtures.shop("Down", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 2, 3, 18, 0), "Down");
        final StoreReportCommands reports = reportsOf(shop);
        final DAO failing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IllegalStateException(StoreFailures.STORE_WORDS)).when(failing)
                .queryStoreOrders(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        final String sentence = "The store orders could not be read for the report; the error has been logged. "
                + "Try again. It did not complete; the error has been logged. Try again.";

        final List<String> said = against(failing, () -> growls(() -> readEverything(reports, shop.orgId())));

        StoreFailures.assertSays(said, sentence);
        Assert.assertEquals(said.size(), 1, "said once for the request, however many reports the page draws");
        Mockito.verifyNoInteractions(audit);
    }

    /** Every read of the page and every file, asserting each is its empty answer. */
    private static void readEverything(final StoreReportCommands reports, final String org) {
        Assert.assertEquals(reports.summary(org, FEB_FROM, FEB_TO), NOTHING);
        Assert.assertEquals(reports.byProduct(org, FEB_FROM, FEB_TO), List.of());
        Assert.assertEquals(reports.taxByJurisdiction(org, FEB_FROM, FEB_TO), List.of());
        Assert.assertEquals(reports.byTrip(org, FEB_FROM, FEB_TO), List.of());
        Assert.assertEquals(reports.roster(org, "", FEB_FROM, FEB_TO), List.of());
        final OrderSheet sheet = reports.orderSheet(org, "PRDMUG0001", FEB_FROM, FEB_TO);
        Assert.assertEquals(List.of(sheet.title(), sheet.total()), List.of("", 0));
        Assert.assertEquals(sheet.rows(), List.of());
        Assert.assertEquals(reports.ordersCsv(org, FEB_FROM, FEB_TO), "");
        Assert.assertEquals(reports.linesCsv(org, FEB_FROM, FEB_TO), "");
        Assert.assertEquals(reports.taxCsv(org, FEB_FROM, FEB_TO), "");
        Assert.assertEquals(reports.quickBooksCsv(org, FEB_FROM, FEB_TO), "");
        Assert.assertEquals(reports.rosterCsv(org, "PRDMUG0001", FEB_FROM, FEB_TO), "");
    }

    /** An accountant is never handed a journal that does not balance: no file, a failed audit, a plain sentence. */
    @Test
    public void aJournalThatDoesNotBalanceIsNoFileAtAll() {
        final Shop shop = StoreOrderFixtures.openShop("Tilt", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 2, 3, 18, 0), "Tilt");
        final StoreReportCommands reports = reportsOf(shop);
        final List<String> said;
        try (MockedStatic<StoreReports> figures = Mockito.mockStatic(StoreReports.class,
                Mockito.CALLS_REAL_METHODS)) {
            figures.when(() -> StoreReports.quickBooksCsv(ArgumentMatchers.any(), ArgumentMatchers.any(),
                    ArgumentMatchers.any())).thenThrow(new IllegalStateException("STORE-S-20260203 is off by 1"));

            said = growls(() -> Assert.assertNull(reports.export(shop.orgId(), "quickbooks", FEB_FROM, FEB_TO)));
            Assert.assertEquals(reports.quickBooksCsv(shop.orgId(), FEB_FROM, FEB_TO), "");
        }

        Assert.assertEquals(said, List.of("No file was made: the QuickBooks journal did not balance. The error has "
                + "been logged; please tell a site administrator."));
        Mockito.verify(audit, Mockito.times(2)).store(shop.orgId(), "report:quickbooks", false,
                "The store's journal for 2026-02-01 to 2026-02-28 did not balance; no file was produced");
        Mockito.verifyNoMoreInteractions(audit);
    }

    // ------------------------------------------------------------------ the page's words

    @Test
    public void theReportsAreNamedAndDescribedInTheReadersLanguage() {
        final StoreReportCommands reports = new StoreReportCommands();

        Assert.assertEquals(titles(reports, Locale.ENGLISH), List.of("Orders file", "Order lines file",
                "Sales tax file", "QuickBooks journal", "Roster file"));
        Assert.assertEquals(titles(reports, ES), List.of("Archivo de pedidos", "Archivo de líneas de pedido",
                "Archivo de impuesto sobre las ventas", "Asientos para QuickBooks",
                "Archivo de la lista de entrega"));
        Assert.assertEquals(titles(reports, HR), List.of("Datoteka narudžbi", "Datoteka stavki narudžbi",
                "Datoteka poreza na promet", "Temeljnice za QuickBooks", "Datoteka popisa za podjelu"));
        Assert.assertEquals(reports.reportTitle("roster:PRDMUG0001"), "Roster file");
        Assert.assertEquals(reports.reportTitle(" tax "), "Sales tax file");
        Assert.assertEquals(reports.reportSummary("roster"), "Who ordered what, by buyer, for handing items out.");
        for (final Locale locale : List.of(Locale.ENGLISH, ES, HR)) {
            final List<String> summaries = reading(locale,
                    () -> reports.reportNames().stream().map(reports::reportSummary).toList());
            Assert.assertEquals(summaries.stream().filter(text -> text.length() > 20).distinct().count(), 5L,
                    locale + ": " + summaries);
        }
        Assert.assertNotEquals(reading(ES, () -> reports.reportSummary("orders")), reports.reportSummary("orders"));
        Assert.assertNotEquals(reading(HR, () -> reports.reportSummary("orders")), reports.reportSummary("orders"));
    }

    private static List<String> titles(final StoreReportCommands reports, final Locale locale) {
        return reading(locale, () -> reports.reportNames().stream().map(reports::reportTitle).toList());
    }

    /** Every reason the tax calculator can give for not taxing a sale has words, in every language. */
    @Test
    public void everyReasonASaleWasNotTaxedHasWordsInEveryLanguage() {
        final StoreReportCommands reports = new StoreReportCommands();
        final List<String> codes = List.of(TaxResult.NOT_COLLECTED, TaxResult.NO_DESTINATION,
                TaxResult.CATEGORY_EXEMPT, TaxResult.NON_TAXABLE);

        Assert.assertEquals(codes.stream().map(reports::exemptReasonLabel).toList(), List.of(
                "The store was not collecting sales tax", "No pickup location was chosen",
                "This kind of item is not taxed at the pickup location", "This kind of item is never taxed"));
        for (final Locale locale : List.of(ES, HR)) {
            final List<String> words = reading(locale,
                    () -> codes.stream().map(reports::exemptReasonLabel).toList());
            for (int i = 0; i < codes.size(); i++) {
                Assert.assertNotEquals(words.get(i), codes.get(i), locale + " has no words for " + codes.get(i));
                Assert.assertNotEquals(words.get(i), reports.exemptReasonLabel(codes.get(i)), locale + " is English");
            }
            Assert.assertEquals(words.stream().distinct().count(), 4L);
        }
        Assert.assertEquals(reports.exemptReasonLabel(null), "No reason recorded");
        Assert.assertEquals(reports.exemptReasonLabel(" "), reports.exemptReasonLabel(null));
        Assert.assertEquals(reports.exemptReasonLabel("A_FUTURE_REASON"), "A_FUTURE_REASON",
                "a code this build has no words for is shown as it is");
    }

    // ------------------------------------------------------------------ gates and tenancy

    /**
     * A store's reports are its managers' alone. The items grant, the organization's admin, a reader of its
     * finances and ANOTHER organization's store admin get nothing: no figure, no file, and not one order read.
     */
    @Test
    public void nobodyButTheStoresOwnManagersSeesAFigureOrAFile() {
        final Shop shop = StoreOrderFixtures.openShop("Guard", "America/Chicago");
        final Shop neighbor = StoreOrderFixtures.shop("Beside", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 2, 3, 18, 0), "Guarded");
        final DAO watched = Mockito.spy(DAO.getInstance());

        for (final Map.Entry<String, Supplier<Caller>> outsider
                : StoreOrderFixtures.outsiders(shop, neighbor).entrySet()) {
            final StoreReportCommands reports = reportsFor(outsider.getValue());
            final String who = outsider.getKey();
            Assert.assertEquals(against(watched, () -> growls(() -> readEverything(reports, shop.orgId()))),
                    List.of(), who + ": a read says nothing, it is simply empty");
            for (final String name : reports.reportNames()) {
                Assert.assertEquals(growls(() -> Assert.assertNull(reports.export(shop.orgId(), name, FEB_FROM,
                        FEB_TO))), List.of(NOT_ALLOWED), who);
            }
            Assert.assertEquals(growls(() -> Assert.assertNull(reports.export(shop.orgId(), "no-such-report",
                    FEB_FROM, FEB_TO))), List.of(NOT_ALLOWED), who + ": refused before the name is looked at");
        }
        Mockito.verify(watched, Mockito.never()).queryStoreOrders(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any());
        Mockito.verifyNoInteractions(audit);

        // The store's admin and a site administrator do; with the store switched off, neither does.
        Assert.assertEquals(reportsOf(shop).summary(shop.orgId(), FEB_FROM, FEB_TO).orders(), 1);
        final StoreReportCommands siteAdmin = reportsFor(TenancyFixtures::siteAdminCaller);
        Assert.assertEquals(siteAdmin.summary(shop.orgId(), FEB_FROM, FEB_TO).orders(), 1);
        StoreOrderFixtures.makeAvailable(shop.orgId(), false);
        try {
            readEverything(reportsOf(shop), shop.orgId());
            readEverything(siteAdmin, shop.orgId());
            Assert.assertEquals(growls(() -> Assert.assertNull(siteAdmin.export(shop.orgId(), "orders", FEB_FROM,
                    FEB_TO))), List.of(NOT_ALLOWED));
        } finally {
            StoreOrderFixtures.makeAvailable(shop.orgId(), true);
        }
        for (final String noOrg : new String[] {null, "", " ", "no-such-organization"}) {
            readEverything(siteAdmin, noOrg);
        }
    }

    @Test
    public void aRefusedDownloadWritesNothingAndSaysWhy() throws IOException {
        final Shop shop = StoreOrderFixtures.shop("Refuse", "America/Chicago");
        final Shop neighbor = StoreOrderFixtures.shop("Refused", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 2, 3, 18, 0), "Refuse");
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final FacesContext faces = pageRequest(body, false);
        try {
            reportsOf(neighbor).download(shop.orgId(), "orders", FEB_FROM, FEB_TO);
        } finally {
            TestFaces.clear();
        }

        Assert.assertEquals(saidOn(faces), List.of(NOT_ALLOWED));
        Assert.assertEquals(body.size(), 0);
        Mockito.verify(faces.getExternalContext(), Mockito.never()).setResponseHeader(ArgumentMatchers.any(),
                ArgumentMatchers.any());
        Mockito.verify(faces, Mockito.never()).responseComplete();
        Mockito.verifyNoInteractions(audit);
    }

    /**
     * Two stores sell the same product to the same buyer in the same month. Each store's reports hold its own
     * orders and not one of the other's, whoever asks: the other's admin gets nothing for this organization and
     * only their own figures for theirs.
     */
    @Test
    public void oneOrganizationsOrdersNeverAppearInAnothersReports() {
        final Shop mine = StoreOrderFixtures.shop("Mine", "America/Chicago");
        final Shop theirs = StoreOrderFixtures.shop("Theirs", "America/Chicago");
        final LocalDateTime day = LocalDateTime.of(2026, 2, 3, 18, 0);
        final StoreOrder own = placed(mine, day, "Shared");
        final StoreOrder foreignOne = placed(theirs, day, "Shared");
        final StoreOrder foreignTwo = placed(theirs, day.plusMinutes(1), "Elsewhere");
        final StoreReportCommands mineReports = reportsOf(mine);
        final StoreReportCommands theirReports = reportsOf(theirs);

        Assert.assertEquals(mineReports.summary(mine.orgId(), FEB_FROM, FEB_TO),
                new Summary(1, 1, 1500L, 0L, 0L, 1500L, 0L));
        Assert.assertEquals(theirReports.summary(theirs.orgId(), FEB_FROM, FEB_TO),
                new Summary(2, 2, 3000L, 0L, 0L, 3000L, 0L));
        Assert.assertEquals(idsIn(mineReports.ordersCsv(mine.orgId(), FEB_FROM, FEB_TO)), List.of(own.getOrderId()));
        Assert.assertEquals(idsIn(theirReports.ordersCsv(theirs.orgId(), FEB_FROM, FEB_TO)),
                List.of(foreignOne.getOrderId(), foreignTwo.getOrderId()));
        for (final String name : mineReports.reportNames()) {
            final String file = mineReports.export(mine.orgId(), name, FEB_FROM, FEB_TO).csv();
            Assert.assertFalse(file.toLowerCase(Locale.ROOT).contains("elsewhere")
                    || file.contains(foreignOne.getOrderId()) || file.contains(foreignTwo.getOrderId()),
                    name + ": " + file);
        }
        Assert.assertEquals(mineReports.roster(mine.orgId(), "PRDMUG0001", FEB_FROM, FEB_TO).size(), 1,
                "the same product id in both stores");
        Assert.assertEquals(mineReports.orderSheet(mine.orgId(), "PRDMUG0001", FEB_FROM, FEB_TO).total(), 1);
        // Asking for the OTHER organization's reports is the gate's refusal, not a filter.
        readEverything(mineReports, theirs.orgId());
        readEverything(theirReports, mine.orgId());
        Assert.assertEquals(growls(() -> Assert.assertNull(mineReports.export(theirs.orgId(), "orders", FEB_FROM,
                FEB_TO))), List.of(NOT_ALLOWED));
    }

    /** The bean the pages use reads the bound caller, and an export through it lands in the real trail. */
    @Test
    public void theBeanAsThePagesBuildItReadsTheCallerOfTheRequest() {
        final Shop shop = StoreOrderFixtures.shop("Bean", "America/Chicago");
        placed(shop, LocalDateTime.of(2026, 2, 3, 18, 0), "Bean");

        readEverything(new StoreReportCommands(), shop.orgId());
        final StoreReportCommands.Export export = new StoreReportCommands(shop::staff).export(shop.orgId(), "lines",
                FEB_FROM, FEB_TO);
        Assert.assertEquals(export.fileName(), "store-lines-2026-02-01-to-2026-02-28.csv");
        Assert.assertEquals(CsvText.records(export.csv()).size(), 2);
    }
}
