package org.paulsens.trip.action;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.action.StoreOrderFixtures.Shop;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.dynamo.StoreDAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.OrderStatus;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxMode;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * {@link StoreOrderAdminCommands}, the staff side of a store's orders, against the real store and the real gates:
 * the order list (newest first, filtered, searched, paged to its end), the pickup list, and the three steps of
 * handing an order over, which may change the pickup fields of an order and NOTHING else.
 *
 * <p>Every store here is the test's own, most tests a fresh one: an order is never deleted, so a list read from a
 * shared organization would also hold what another class sold there.
 */
public class StoreOrderAdminCommandsTest {

    private static final LocalDateTime NOW = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
    private static final String NOT_ALLOWED =
            "Not allowed: Only a Store Admin of this organization can work with its orders.";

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

    private static Shop shop() {
        return StoreOrderFixtures.shop("Desk", "America/Chicago");
    }

    private StoreOrderAdminCommands deskOf(final Shop shop) {
        return commandsFor(shop::staff);
    }

    private StoreOrderAdminCommands commandsFor(final Supplier<Caller> caller) {
        return new StoreOrderAdminCommands(caller, new StoreAccess(caller), () -> audit);
    }

    /** A saved order placed {@code minutesAgo}, for a buyer named by {@code tag}. */
    private static StoreOrder placed(final Shop shop, final int minutesAgo, final String tag) {
        return StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(shop, NOW.minusMinutes(minutesAgo),
                Person.Id.from("buyer-" + tag), "Buyer " + tag, tag.toLowerCase(Locale.ROOT) + "@example.com"));
    }

    /** A saved order of two taxed lines that was partly refunded: every field a step must leave alone is set. */
    private static StoreOrder richOrder(final Shop shop, final int minutesAgo) {
        final StoreOrder order = StoreOrderFixtures.order(shop.orgId(), shop.zone(), NOW.minusMinutes(minutesAgo),
                Person.Id.from("buyer-rich"), "Rae Rich", "rae@example.com", StoreOrderFixtures.texas(),
                TaxMode.MANUAL,
                StoreOrderFixtures.taxed("PRDHDY0001", "Pilgrim Hoodie", TaxCategory.CLOTHING, 4200L, 1,
                        StoreOrderFixtures.TEXAS_PPM, 347L, "Size", "M"),
                StoreOrderFixtures.taxed("PRDTEE0001", "Trip T-Shirt", TaxCategory.CLOTHING, 2000L, 3,
                        StoreOrderFixtures.TEXAS_PPM, 495L, "Size", "L"));
        return StoreOrderFixtures.create(StoreOrderFixtures.refunded(order, NOW.minusMinutes(minutesAgo - 1), 2165L,
                165L));
    }

    private static List<String> ids(final List<StoreOrder> orders) {
        return orders.stream().map(StoreOrder::getOrderId).toList();
    }

    private static List<String> growls(final Runnable call) {
        return TestFaces.growlsOf(new HashMap<>(), call);
    }

    /** The order's row without the fields a pickup step may write: everything else must be byte-identical. */
    private static String frozenPart(final StoreOrder order) {
        final ObjectNode row = DAO.getInstance().getMapper().valueToTree(StoreOrderFixtures.stored(order));
        row.remove(List.of("status", "readyAt", "pickedUpAt", "pickedUpBy", "version"));
        return row.toString();
    }

    private static <T> T against(final DAO store, final Supplier<T> body) {
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(store);
            return body.get();
        }
    }

    // ------------------------------------------------------------------ the list

    @Test
    public void theListIsNewestFirstOnePageAtATimeToItsEndWithoutGapsOrRepeats() {
        final Shop shop = shop();
        final List<String> newestFirst = new ArrayList<>();
        for (int i = 0; i < 2 * StoreDAO.MAX_PAGE + 50; i++) {
            newestFirst.add(placed(shop, i, "P" + i).getOrderId());
        }
        final StoreOrderAdminCommands desk = deskOf(shop);

        final List<String> walked = new ArrayList<>();
        final List<Integer> pageSizes = new ArrayList<>();
        String cursor = null;
        do {
            final List<StoreOrder> page = desk.orders(shop.orgId(), null, null, cursor);
            pageSizes.add(page.size());
            walked.addAll(ids(page));
            cursor = desk.nextCursor(page);
        } while (cursor != null);

        Assert.assertEquals(pageSizes, List.of(StoreDAO.MAX_PAGE, StoreDAO.MAX_PAGE, 50));
        Assert.assertEquals(walked, newestFirst, "every order once, newest first");
        Assert.assertEquals(new HashSet<>(walked).size(), walked.size());
        Assert.assertEquals(walked, walked.stream().sorted(Comparator.reverseOrder()).toList());
        // A blank cursor is the first page; a cursor past the end is an empty last page.
        Assert.assertEquals(ids(desk.orders(shop.orgId(), "", " ", " ")).get(0), newestFirst.get(0));
        final List<StoreOrder> past = desk.orders(shop.orgId(), null, null, newestFirst.get(newestFirst.size() - 1));
        Assert.assertEquals(past, List.of());
        Assert.assertNull(desk.nextCursor(past));
    }

    @Test
    public void aPageOfExactlyTheLimitOffersOneMoreAndThatOneIsEmpty() {
        final Shop shop = shop();
        for (int i = 0; i < StoreDAO.MAX_PAGE; i++) {
            placed(shop, i, "E" + i);
        }
        final StoreOrderAdminCommands desk = deskOf(shop);

        final List<StoreOrder> page = desk.orders(shop.orgId(), null, null, null);
        Assert.assertEquals(page.size(), StoreDAO.MAX_PAGE);
        final String cursor = desk.nextCursor(page);
        Assert.assertEquals(cursor, page.get(page.size() - 1).getOrderId());
        Assert.assertEquals(desk.orders(shop.orgId(), null, null, cursor), List.of());
        // A page is a list like any other: equal, both ways and by hash, to a plain list of the same orders.
        final List<StoreOrder> copy = new ArrayList<>(page);
        Assert.assertTrue(page.equals(copy) && copy.equals(page));
        Assert.assertEquals(page.hashCode(), copy.hashCode());
        // A list that is not this bean's own answer says what its size can: a copy of a full page has a next.
        Assert.assertEquals(desk.nextCursor(new ArrayList<>(page)), cursor);
        Assert.assertNull(desk.nextCursor(new ArrayList<>(page.subList(0, 3))));
        Assert.assertNull(desk.nextCursor(null));
    }

    @Test
    public void theStatusFilterKeepsOneStatusAndAnUnknownOneFindsNothing() throws IOException {
        final Shop shop = shop();
        final StoreOrder fresh = placed(shop, 50, "New");
        final StoreOrder ready = placed(shop, 40, "Ready");
        ready.setStatus(OrderStatus.READY_FOR_PICKUP);
        Assert.assertTrue(DAO.getInstance().saveStoreOrder(ready));
        final StoreOrder gone = placed(shop, 30, "Gone");
        gone.setStatus(OrderStatus.CANCELLED);
        Assert.assertTrue(DAO.getInstance().saveStoreOrder(gone));
        final StoreOrder partly = richOrder(shop, 20);
        final StoreOrderAdminCommands desk = deskOf(shop);

        Assert.assertEquals(ids(desk.orders(shop.orgId(), "", null, null)),
                ids(List.of(partly, gone, ready, fresh)), "blank: every status");
        Assert.assertEquals(ids(desk.orders(shop.orgId(), "READY_FOR_PICKUP", null, null)), ids(List.of(ready)));
        Assert.assertEquals(ids(desk.orders(shop.orgId(), " CANCELLED ", null, null)), ids(List.of(gone)));
        Assert.assertEquals(ids(desk.orders(shop.orgId(), "PARTIALLY_REFUNDED", null, null)), ids(List.of(partly)));
        Assert.assertEquals(desk.orders(shop.orgId(), "REFUNDED", null, null), List.of());
        for (final String unknown : new String[] {"Ready for pickup", "new", "CANCELED", "ANY", "<script>"}) {
            Assert.assertEquals(desk.orders(shop.orgId(), unknown, null, null), List.of(), unknown);
        }
        Assert.assertEquals(ids(desk.orders(shop.orgId(), "NEW", "buyer", null)), ids(List.of(fresh)),
                "a status and a search together");
    }

    @Test
    public void searchMatchesTheNumberTheNameOrTheEmailWhateverTheCaseInThisOrganizationAlone() {
        final Shop shop = shop();
        final Shop neighbor = shop();
        final StoreOrder ana = placed(shop, 30, "Ana");
        final StoreOrder ben = placed(shop, 20, "Ben");
        final StoreOrder neighbors = placed(neighbor, 10, "Ana");
        final StoreOrderAdminCommands desk = deskOf(shop);

        Assert.assertEquals(ids(desk.orders(shop.orgId(), null, "buyer ANA", null)), ids(List.of(ana)), "the name");
        Assert.assertEquals(ids(desk.orders(shop.orgId(), null, "  Ben@Example.COM ", null)), ids(List.of(ben)));
        Assert.assertEquals(ids(desk.orders(shop.orgId(), null, "@example.com", null)), ids(List.of(ben, ana)));
        final String numberTail = ana.getOrderNumber().substring(5).toLowerCase(Locale.ROOT);
        Assert.assertTrue(ids(desk.orders(shop.orgId(), null, numberTail, null)).contains(ana.getOrderId()),
                "part of a number is scanned for");
        Assert.assertEquals(ids(desk.orders(shop.orgId(), null, ana.getOrderNumber().toLowerCase(Locale.ROOT),
                null)), ids(List.of(ana)), "a whole number, whatever its case");
        Assert.assertEquals(desk.orders(shop.orgId(), null, "nobody-by-this-name", null), List.of());
        // The neighbor's order has the same buyer name and its own number: neither reaches this store's list.
        Assert.assertFalse(ids(desk.orders(shop.orgId(), null, "ana", null)).contains(neighbors.getOrderId()));
        Assert.assertEquals(desk.orders(shop.orgId(), null, neighbors.getOrderNumber(), null), List.of());
        Assert.assertEquals(desk.orders(shop.orgId(), null, neighbors.getOrderId(), null), List.of());
        Assert.assertEquals(desk.orders(shop.orgId(), null, "ana", neighbors.getOrderId()).stream()
                .filter(order -> !shop.orgId().equals(order.getOrgId())).toList(), List.of(),
                "a cursor from another organization is only a place in THIS partition");
    }

    /**
     * A whole order number is read from the key range of its own day (this year and last), never scanned for: an
     * order far older than the scan's bound is found by the number its buyer reads out.
     */
    @Test
    public void aWholeOrderNumberIsLookedUpOnItsOwnDayWithoutAScan() throws IOException {
        final Shop shop = shop();
        final StoreOrder old = StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(shop, NOW.minusDays(40),
                Person.Id.from("buyer-old"), "Olga Old", "olga@example.com"));
        final StoreOrder refunded = StoreOrderFixtures.create(StoreOrderFixtures.simpleOrder(shop, NOW.minusDays(40),
                Person.Id.from("buyer-old"), "Olga Old", "olga@example.com"));
        refunded.setStatus(OrderStatus.REFUNDED);
        Assert.assertTrue(DAO.getInstance().saveStoreOrder(refunded));
        placed(shop, 5, "Recent");
        final DAO watched = Mockito.spy(DAO.getInstance());

        final List<StoreOrder> found = against(watched,
                () -> deskOf(shop).orders(shop.orgId(), null, " " + old.getOrderNumber() + " ", null));

        Assert.assertEquals(ids(found), ids(List.of(old)));
        Assert.assertNull(deskOf(shop).nextCursor(found), "a number names its orders outright");
        Mockito.verify(watched, Mockito.never()).queryStoreOrdersPage(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyInt());
        final StoreOrderAdminCommands desk = deskOf(shop);
        Assert.assertEquals(desk.orders(shop.orgId(), "REFUNDED", refunded.getOrderNumber(), null).size(), 1);
        Assert.assertEquals(desk.orders(shop.orgId(), "NEW", refunded.getOrderNumber(), null), List.of());
        Assert.assertEquals(desk.orders(shop.orgId(), null, old.getOrderNumber(), old.getOrderId()), List.of(),
                "there is no second page of a number");
        // Shaped like a number but no day of any calendar: an ordinary search, which finds nothing.
        Assert.assertEquals(desk.orders(shop.orgId(), null, "1345-7K3Q", null), List.of());
        Assert.assertEquals(desk.orders(shop.orgId(), null, "0230-7K3Q", null), List.of());
    }

    /**
     * A search is a scan with a bound (five pages of 200): the list says when it stopped there by answering a
     * cursor, even under an EMPTY page, and "Look further back" goes on from it.
     */
    @Test
    public void aSearchStopsAtItsBoundAndGoesOnFromTheCursorItAnswers() {
        final Shop shop = shop();
        final int bound = StoreOrderAdminCommands.MAX_SEARCH_PAGES * StoreDAO.MAX_PAGE;
        final StoreOrder needle = placed(shop, bound + 10, "Needle");
        for (int i = 0; i < bound + 5; i++) {
            placed(shop, i, "Hay" + i);
        }
        final StoreOrderAdminCommands desk = deskOf(shop);

        final List<StoreOrder> first = desk.orders(shop.orgId(), null, "buyer needle", null);
        Assert.assertEquals(first, List.of(), "not within the newest thousand");
        final String cursor = desk.nextCursor(first);
        Assert.assertNotNull(cursor, "stopped at the bound, not at the end");
        final List<StoreOrder> further = desk.orders(shop.orgId(), null, "buyer needle", cursor);
        Assert.assertEquals(ids(further), ids(List.of(needle)));
        Assert.assertNull(desk.nextCursor(further), "the end of the partition");

        // A filter that matches everything fills its page mid-scan and resumes after the last order LOOKED at.
        final List<StoreOrder> page = desk.orders(shop.orgId(), "NEW", "buyer hay", null);
        Assert.assertEquals(page.size(), StoreDAO.MAX_PAGE);
        final List<StoreOrder> next = desk.orders(shop.orgId(), "NEW", "buyer hay", desk.nextCursor(page));
        Assert.assertEquals(next.size(), StoreDAO.MAX_PAGE);
        Assert.assertTrue(page.get(page.size() - 1).getOrderId().compareTo(next.get(0).getOrderId()) > 0);
        Assert.assertTrue(ids(page).stream().noneMatch(ids(next)::contains), "no order twice");

        // The pickup list looks through the newest thousand, the hub's count through the newest page.
        Assert.assertEquals(desk.pickupList(shop.orgId()).size(), bound);
        Assert.assertEquals(desk.countToHandOut(shop.orgId()), StoreDAO.MAX_PAGE);
    }

    // ------------------------------------------------------------------ the pickup list

    @Test
    public void thePickupListIsWhatStillWaitsOldestFirst() throws IOException {
        final Shop shop = shop();
        final StoreOrder oldest = placed(shop, 90, "Oldest");
        final StoreOrder ready = placed(shop, 80, "Ready");
        final StoreOrder canceled = placed(shop, 70, "Canceled");
        canceled.setStatus(OrderStatus.CANCELLED);
        Assert.assertTrue(DAO.getInstance().saveStoreOrder(canceled));
        final StoreOrder refunded = placed(shop, 60, "Refunded");
        Assert.assertTrue(DAO.getInstance().saveStoreOrder(StoreOrderFixtures.refunded(refunded, NOW, 1500L, 0L)));
        final StoreOrder partly = richOrder(shop, 50);
        final StoreOrder handedOver = placed(shop, 40, "Handed");
        final StoreOrderAdminCommands desk = deskOf(shop);
        Assert.assertTrue(desk.markReady(shop.orgId(), ready.getOrderId()));
        Assert.assertTrue(desk.markPickedUp(shop.orgId(), handedOver.getOrderId()));

        Assert.assertEquals(ids(desk.pickupList(shop.orgId())), ids(List.of(oldest, ready, partly)),
                "the longest wait on top; a partly refunded order still waits; canceled and refunded do not");
        Assert.assertEquals(desk.countToHandOut(shop.orgId()), 3);
        final Shop quiet = shop();
        Assert.assertEquals(deskOf(quiet).pickupList(quiet.orgId()), List.of(), "a store with no orders yet");
        Assert.assertEquals(deskOf(quiet).countToHandOut(quiet.orgId()), 0);
    }

    /**
     * A page reads its lists, runs the command and draws the lists again in ONE request: what the command changed
     * must be what the page then shows, though the lists are kept for the request.
     */
    @Test
    public void aStepIsSeenByTheListsReadLaterInTheSameRequest() {
        final Shop shop = shop();
        final StoreOrder waiting = placed(shop, 30, "Waiting");
        final StoreOrder other = placed(shop, 20, "Other");
        final StoreOrderAdminCommands desk = deskOf(shop);
        final String orgId = shop.orgId();
        TestFaces.install(new HashMap<>());
        try {
            Assert.assertEquals(ids(desk.pickupList(orgId)), ids(List.of(waiting, other)));
            Assert.assertEquals(desk.countToHandOut(orgId), 2);

            Assert.assertTrue(desk.markReady(orgId, waiting.getOrderId()));
            Assert.assertNotNull(desk.pickupList(orgId).get(0).getReadyAt(), "the row drawn after the click is ready");
            Assert.assertEquals(desk.orders(orgId, "READY_FOR_PICKUP", null, null).size(), 1);

            Assert.assertTrue(desk.markPickedUp(orgId, waiting.getOrderId()));
            Assert.assertEquals(ids(desk.pickupList(orgId)), ids(List.of(other)), "handed over: off the list at once");
            Assert.assertEquals(desk.countToHandOut(orgId), 1);
            Assert.assertEquals(ids(desk.orders(orgId, "PICKED_UP", null, null)), ids(List.of(waiting)));

            Assert.assertTrue(desk.undoPickedUp(orgId, waiting.getOrderId()));
            Assert.assertEquals(ids(desk.pickupList(orgId)), ids(List.of(waiting, other)), "and back on it");
            Assert.assertEquals(desk.countToHandOut(orgId), 2);
        } finally {
            TestFaces.clear();
        }
    }

    // ------------------------------------------------------------------ the three steps

    @Test
    public void theThreeStepsStampTheOrderAndSayWhoHandedItOver() {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Steps");
        final StoreOrderAdminCommands desk = deskOf(shop);
        final String number = order.getOrderNumber();

        Assert.assertEquals(growls(() -> Assert.assertTrue(desk.markReady(shop.orgId(), order.getOrderId()))),
                List.of("Ready for pickup: order " + number + "."));
        final StoreOrder ready = StoreOrderFixtures.stored(order);
        Assert.assertEquals(ready.getStatus(), OrderStatus.READY_FOR_PICKUP);
        Assert.assertFalse(ready.getReadyAt().isBefore(NOW), "stamped now, UTC");
        Assert.assertNull(ready.getPickedUpAt());
        Assert.assertEquals(ready.getVersion(), 2L);

        Assert.assertEquals(growls(() -> Assert.assertTrue(desk.markPickedUp(shop.orgId(), order.getOrderId()))),
                List.of("Picked up: order " + number + "."));
        final StoreOrder handed = StoreOrderFixtures.stored(order);
        Assert.assertEquals(handed.getStatus(), OrderStatus.PICKED_UP);
        Assert.assertTrue(handed.isPickedUp());
        Assert.assertEquals(handed.getPickedUpBy(), shop.admin().getId(), "the caller, not a name typed in");
        Assert.assertEquals(handed.getReadyAt(), ready.getReadyAt());

        Assert.assertEquals(growls(() -> Assert.assertTrue(desk.undoPickedUp(shop.orgId(), order.getOrderId()))),
                List.of("Pickup undone: order " + number + "."));
        final StoreOrder undone = StoreOrderFixtures.stored(order);
        Assert.assertEquals(undone.getStatus(), OrderStatus.READY_FOR_PICKUP, "it had been made ready");
        Assert.assertNull(undone.getPickedUpAt());
        Assert.assertNull(undone.getPickedUpBy());
        Assert.assertEquals(undone.getVersion(), 4L);

        // Handed over without ever being made ready, and taken back: new again.
        final StoreOrder direct = placed(shop, 20, "Direct");
        Assert.assertTrue(desk.markPickedUp(shop.orgId(), direct.getOrderId()));
        Assert.assertEquals(StoreOrderFixtures.stored(direct).getStatus(), OrderStatus.PICKED_UP);
        Assert.assertTrue(desk.undoPickedUp(shop.orgId(), direct.getOrderId()));
        Assert.assertEquals(StoreOrderFixtures.stored(direct).getStatus(), OrderStatus.NEW);
    }

    @Test
    public void everyStepIsAuditedWithWhatItChanged() {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Audit");
        final StoreOrderAdminCommands desk = deskOf(shop);
        final String target = "order:" + order.getOrderId();

        Assert.assertTrue(desk.markReady(shop.orgId(), order.getOrderId()));
        Mockito.verify(audit).store(ArgumentMatchers.eq(shop.orgId()), ArgumentMatchers.eq(target),
                ArgumentMatchers.eq(true), ArgumentMatchers.matches("Order " + order.getOrderNumber()
                        + " marked ready for pickup \\(was NEW, now READY_FOR_PICKUP, ready .* UTC\\)"));
        Assert.assertTrue(desk.markPickedUp(shop.orgId(), order.getOrderId()));
        Mockito.verify(audit).store(ArgumentMatchers.eq(shop.orgId()), ArgumentMatchers.eq(target),
                ArgumentMatchers.eq(true), ArgumentMatchers.matches("Order " + order.getOrderNumber()
                        + " handed over \\(picked up\\) \\(was READY_FOR_PICKUP, ready .*, now PICKED_UP, picked up "
                        + ".* UTC, ready .* UTC\\)"));
        Assert.assertTrue(desk.undoPickedUp(shop.orgId(), order.getOrderId()));
        Mockito.verify(audit).store(ArgumentMatchers.eq(shop.orgId()), ArgumentMatchers.eq(target),
                ArgumentMatchers.eq(true), ArgumentMatchers.startsWith("Order " + order.getOrderNumber()
                        + " pickup undone (was PICKED_UP, picked up "));
        Mockito.verifyNoMoreInteractions(audit);
    }

    @Test
    public void aStepAlreadyDoneAnswersTrueAndWritesNothing() {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Twice");
        final StoreOrderAdminCommands desk = deskOf(shop);

        Assert.assertEquals(growls(() -> Assert.assertTrue(desk.undoPickedUp(shop.orgId(), order.getOrderId()))),
                List.of(), "never picked up: nothing to undo, and nothing to say");
        Assert.assertTrue(desk.markReady(shop.orgId(), order.getOrderId()));
        Assert.assertTrue(desk.markPickedUp(shop.orgId(), order.getOrderId()));
        final StoreOrder once = StoreOrderFixtures.stored(order);
        Mockito.clearInvocations(audit);

        Assert.assertEquals(growls(() -> Assert.assertTrue(desk.markPickedUp(shop.orgId(), order.getOrderId()))),
                List.of(), "a second click");
        Assert.assertEquals(StoreOrderFixtures.stored(order), once, "the first stamp and the first hand stay");
        Mockito.verifyNoInteractions(audit);
    }

    @Test
    public void aCanceledOrFullyRefundedOrderTakesNoStepAndAPickedUpOneIsNotMadeReady() throws IOException {
        final Shop shop = shop();
        final StoreOrder canceled = placed(shop, 30, "Canceled");
        canceled.setStatus(OrderStatus.CANCELLED);
        Assert.assertTrue(DAO.getInstance().saveStoreOrder(canceled));
        final StoreOrder refunded = placed(shop, 20, "Refunded");
        Assert.assertTrue(DAO.getInstance().saveStoreOrder(StoreOrderFixtures.refunded(refunded, NOW, 1500L, 0L)));
        final StoreOrderAdminCommands desk = deskOf(shop);
        final String orgId = shop.orgId();
        final List<BiFunction<String, String, Boolean>> steps =
                List.of(desk::markReady, desk::markPickedUp, desk::undoPickedUp);

        for (final BiFunction<String, String, Boolean> step : steps) {
            Assert.assertEquals(growls(() -> Assert.assertFalse(step.apply(orgId, canceled.getOrderId()))),
                    List.of("Order " + canceled.getOrderNumber() + " was canceled, so its pickup cannot be changed."));
            Assert.assertEquals(growls(() -> Assert.assertFalse(step.apply(orgId, refunded.getOrderId()))),
                    List.of("Order " + refunded.getOrderNumber()
                            + " was refunded in full, so its pickup cannot be changed."));
            Assert.assertEquals(growls(() -> Assert.assertFalse(step.apply(orgId, "20260101000000-nothing"))),
                    List.of("That order was not found."));
        }
        Assert.assertEquals(StoreOrderFixtures.stored(canceled).getVersion(), 2L, "untouched since the fixture's save");
        Assert.assertNull(StoreOrderFixtures.stored(refunded).getReadyAt());

        final StoreOrder handed = placed(shop, 10, "Handed");
        Assert.assertTrue(desk.markPickedUp(orgId, handed.getOrderId()));
        Assert.assertEquals(growls(() -> Assert.assertFalse(desk.markReady(orgId, handed.getOrderId()))),
                List.of("Order " + handed.getOrderNumber() + " was already picked up."));
        Mockito.verify(audit, Mockito.times(1)).store(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.anyBoolean(), ArgumentMatchers.any());
    }

    /**
     * The steps move the pickup fields and nothing else: the lines with their tax snapshot, the pickup location
     * the tax was collected for, the totals, the buyer's assent, the seller snapshot and the refunds are the
     * stored ones, byte for byte, whatever the step.
     */
    @Test
    public void aStepChangesOnlyThePickupFieldsOfAnOrder() {
        final Shop shop = shop();
        final StoreOrder order = richOrder(shop, 30);
        final StoreOrderAdminCommands desk = deskOf(shop);
        final String before = frozenPart(order);
        Assert.assertTrue(before.contains("\"acceptance\"") && before.contains("\"refunds\"")
                && before.contains("\"taxableCents\"") && before.contains("\"levels\"")
                && before.contains("\"sellerAddress\""), "the fixture holds what must not change: " + before);

        Assert.assertTrue(desk.markReady(shop.orgId(), order.getOrderId()));
        Assert.assertEquals(frozenPart(order), before);
        Assert.assertEquals(StoreOrderFixtures.stored(order).getStatus(), OrderStatus.PARTIALLY_REFUNDED,
                "a refund status follows the money, whatever the pickup did");
        Assert.assertNotNull(StoreOrderFixtures.stored(order).getReadyAt());
        Assert.assertTrue(desk.markPickedUp(shop.orgId(), order.getOrderId()));
        Assert.assertEquals(frozenPart(order), before);
        Assert.assertEquals(StoreOrderFixtures.stored(order).getStatus(), OrderStatus.PARTIALLY_REFUNDED);
        Assert.assertTrue(StoreOrderFixtures.stored(order).isPickedUp());
        Assert.assertTrue(desk.undoPickedUp(shop.orgId(), order.getOrderId()));
        Assert.assertEquals(frozenPart(order), before);
        Assert.assertEquals(StoreOrderFixtures.stored(order).getStatus(), OrderStatus.PARTIALLY_REFUNDED);
        Assert.assertFalse(StoreOrderFixtures.stored(order).isPickedUp());
        Assert.assertEquals(StoreOrderFixtures.stored(order).getRefunds().size(), 1);
        Assert.assertEquals(StoreOrderFixtures.stored(order).getRefundedCents(), 2165L);
    }

    // ------------------------------------------------------------------ a lost race

    private final AtomicInteger refundsToArrive = new AtomicInteger();
    private DAO realStore;

    /** A store in which a refund from the processor lands between a step's read and its put, that many times. */
    private DAO storeWhereRefundsArrive(final int times) {
        realStore = DAO.getInstance();
        refundsToArrive.set(times);
        final DAO racing = Mockito.spy(realStore);
        try {
            Mockito.doAnswer(this::behindAnArrivingRefund).when(racing).saveStoreOrder(ArgumentMatchers.any());
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return racing;
    }

    private Object behindAnArrivingRefund(final InvocationOnMock call) throws Throwable {
        if (refundsToArrive.getAndDecrement() > 0) {
            final StoreOrder stepping = call.getArgument(0);
            final StoreOrder fresh = realStore.getStoreOrder(stepping.getOrgId(), stepping.getOrderId()).orElseThrow();
            Assert.assertTrue(realStore.saveStoreOrder(StoreOrderFixtures.refunded(fresh, NOW, 100L, 0L)));
        }
        return call.callRealMethod();
    }

    @Test
    public void anOrderChangedMeanwhileIsReadAgainOnceAndTheStepKeepsTheOtherChange() {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Race");
        final StoreOrderAdminCommands desk = deskOf(shop);

        final boolean done = against(storeWhereRefundsArrive(1),
                () -> desk.markPickedUp(shop.orgId(), order.getOrderId()));

        Assert.assertTrue(done, "decided again on what is stored now");
        final StoreOrder stored = StoreOrderFixtures.stored(order);
        Assert.assertTrue(stored.isPickedUp());
        Assert.assertEquals(stored.getRefundedCents(), 100L, "the refund that arrived in between is kept");
        Assert.assertEquals(stored.getRefunds().size(), 1);
        Assert.assertEquals(stored.getStatus(), OrderStatus.PARTIALLY_REFUNDED);
        Assert.assertEquals(stored.getVersion(), 3L, "created, refunded, handed over");
        Mockito.verify(audit, Mockito.times(1)).store(ArgumentMatchers.eq(shop.orgId()),
                ArgumentMatchers.eq("order:" + order.getOrderId()), ArgumentMatchers.eq(true), ArgumentMatchers.any());
    }

    @Test
    public void anOrderRefundedInFullMeanwhileIsRefusedOnTheSecondLook() throws IOException {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Late");
        final StoreOrderAdminCommands desk = deskOf(shop);
        realStore = DAO.getInstance();
        final DAO racing = Mockito.spy(realStore);
        Mockito.doAnswer(this::behindAFullRefund).when(racing).saveStoreOrder(ArgumentMatchers.any());

        final List<String> said = against(racing,
                () -> growls(() -> Assert.assertFalse(desk.markPickedUp(shop.orgId(), order.getOrderId()))));

        Assert.assertEquals(said, List.of("Order " + order.getOrderNumber()
                + " was refunded in full, so its pickup cannot be changed."));
        Assert.assertFalse(StoreOrderFixtures.stored(order).isPickedUp());
        Assert.assertEquals(StoreOrderFixtures.stored(order).getStatus(), OrderStatus.REFUNDED);
    }

    private Object behindAFullRefund(final InvocationOnMock call) throws Throwable {
        final StoreOrder stepping = call.getArgument(0);
        final StoreOrder fresh = realStore.getStoreOrder(stepping.getOrgId(), stepping.getOrderId()).orElseThrow();
        if (fresh.getStatus() != OrderStatus.REFUNDED) {
            Assert.assertTrue(realStore.saveStoreOrder(StoreOrderFixtures.refunded(fresh, NOW, 1500L, 0L)));
        }
        return call.callRealMethod();
    }

    @Test
    public void aSecondLostRaceIsRefusedAndAuditedAsFailed() {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Contended");
        final StoreOrderAdminCommands desk = deskOf(shop);

        final List<String> said = against(storeWhereRefundsArrive(2),
                () -> growls(() -> Assert.assertFalse(desk.markReady(shop.orgId(), order.getOrderId()))));

        Assert.assertEquals(said,
                List.of("Not saved: someone else changed the order just now. Reload the page and try again."));
        final StoreOrder stored = StoreOrderFixtures.stored(order);
        Assert.assertNull(stored.getReadyAt(), "the step was not half applied");
        Assert.assertEquals(stored.getRefundedCents(), 200L, "both other changes stand");
        Mockito.verify(audit).store(shop.orgId(), "order:" + order.getOrderId(), false,
                "Order step READY not saved: the order changed twice while it was being saved");
        Mockito.verifyNoMoreInteractions(audit);
    }

    // ------------------------------------------------------------------ a store that fails

    @Test
    public void aFailingStoreIsAFixedSentenceAndAFailedAuditNeverTheStoresOwnWords() {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Down");
        final StoreOrderAdminCommands desk = deskOf(shop);
        final String notSaved = "Unable to save: The order could not be saved; the error has been logged. Try again.";

        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveStoreOrder(ArgumentMatchers.any()),
                () -> desk.markReady(shop.orgId(), order.getOrderId())), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doReturn(Boolean.FALSE).when(dao).saveStoreOrder(ArgumentMatchers.any()),
                () -> desk.markPickedUp(shop.orgId(), order.getOrderId())), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(new IllegalStateException(StoreFailures.STORE_WORDS)).when(dao)
                        .getStoreOrder(ArgumentMatchers.any(), ArgumentMatchers.any()),
                () -> desk.markReady(shop.orgId(), order.getOrderId())), notSaved);
        Mockito.verify(audit, Mockito.times(2)).store(shop.orgId(), "order:" + order.getOrderId(), false,
                "Order step READY could not be saved");
        Mockito.verify(audit).store(shop.orgId(), "order:" + order.getOrderId(), false,
                "Order step PICKED_UP could not be saved");
        Assert.assertEquals(StoreOrderFixtures.stored(order).getVersion(), 1L);

        final DAO failing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IllegalStateException(StoreFailures.STORE_WORDS)).when(failing).queryStoreOrdersPage(
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.anyInt());
        final String listFailed = "The orders could not be read; the error has been logged. Try again. "
                + "It did not complete; the error has been logged. Try again.";
        StoreFailures.assertSays(against(failing,
                () -> growls(() -> Assert.assertEquals(desk.orders(shop.orgId(), null, null, null), List.of()))),
                listFailed);
        StoreFailures.assertSays(against(failing,
                () -> growls(() -> Assert.assertEquals(desk.pickupList(shop.orgId()), List.of()))), listFailed);
        StoreFailures.assertSays(against(failing,
                () -> growls(() -> Assert.assertEquals(desk.countToHandOut(shop.orgId()), 0))), listFailed);
    }

    // ------------------------------------------------------------------ what the page offers

    @Test
    public void theButtonsOfARowFollowTheOrder() throws IOException {
        final Shop shop = shop();
        final StoreOrderAdminCommands desk = deskOf(shop);
        final StoreOrder fresh = placed(shop, 30, "Fresh");

        Assert.assertEquals(List.of(desk.canMarkReady(fresh), desk.canMarkPickedUp(fresh),
                desk.canUndoPickedUp(fresh)), List.of(true, true, false));
        Assert.assertTrue(desk.markReady(shop.orgId(), fresh.getOrderId()));
        final StoreOrder ready = StoreOrderFixtures.stored(fresh);
        Assert.assertEquals(List.of(desk.canMarkReady(ready), desk.canMarkPickedUp(ready),
                desk.canUndoPickedUp(ready)), List.of(false, true, false));
        Assert.assertTrue(desk.markPickedUp(shop.orgId(), fresh.getOrderId()));
        final StoreOrder handed = StoreOrderFixtures.stored(fresh);
        Assert.assertEquals(List.of(desk.canMarkReady(handed), desk.canMarkPickedUp(handed),
                desk.canUndoPickedUp(handed)), List.of(false, false, true));
        final StoreOrder partly = richOrder(shop, 20);
        Assert.assertEquals(List.of(desk.canMarkReady(partly), desk.canMarkPickedUp(partly),
                desk.canUndoPickedUp(partly)), List.of(true, true, false));
        for (final OrderStatus closed : List.of(OrderStatus.CANCELLED, OrderStatus.REFUNDED)) {
            handed.setStatus(closed);
            Assert.assertEquals(List.of(desk.canMarkReady(handed), desk.canMarkPickedUp(handed),
                    desk.canUndoPickedUp(handed)), List.of(false, false, false), closed.name());
        }
        Assert.assertEquals(List.of(desk.canMarkReady(null), desk.canMarkPickedUp(null), desk.canUndoPickedUp(null)),
                List.of(false, false, false));
    }

    @Test
    public void theStatusChoicesAreEveryStatusLabeledInTheReadersLanguage() {
        final StoreOrderAdminCommands desk = new StoreOrderAdminCommands();

        Assert.assertEquals(desk.statusChoices(), List.of("NEW", "READY_FOR_PICKUP", "PICKED_UP", "CANCELLED",
                "PARTIALLY_REFUNDED", "REFUNDED"));
        Assert.assertEquals(labels(desk, Locale.ENGLISH), List.of("New", "Ready for pickup", "Picked up", "Canceled",
                "Partially refunded", "Refunded"));
        Assert.assertEquals(labels(desk, Locale.forLanguageTag("es")), List.of("Nuevo", "Listo para recoger",
                "Recogido", "Cancelado", "Reembolsado en parte", "Reembolsado"));
        Assert.assertEquals(labels(desk, Locale.forLanguageTag("hr")), List.of("Novo", "Spremno za preuzimanje",
                "Preuzeto", "Otkazano", "Novac djelomično vraćen", "Novac vraćen"));
        for (final String unknown : new String[] {null, "", "new", "CANCELED", "Ready"}) {
            Assert.assertEquals(desk.statusLabel(unknown), "", String.valueOf(unknown));
        }
        Assert.assertEquals(desk.statusLabel(" PICKED_UP "), "Picked up");
    }

    private static List<String> labels(final StoreOrderAdminCommands desk, final Locale locale) {
        final RequestContext reader = RequestContext.system().withLocale(locale);
        return ScopedValue.where(RequestContext.SCOPE, reader)
                .call(() -> desk.statusChoices().stream().map(desk::statusLabel).toList());
    }

    // ------------------------------------------------------------------ gates and tenancy

    /**
     * Only whoever may manage THIS store works with its orders. Holding the items grant, being the
     * organization's admin, reading its finances or running ANOTHER organization's store opens nothing: the
     * lists are empty and a step writes nothing.
     */
    @Test
    public void nobodyButTheStoresOwnManagersSeesOrMovesAnOrder() {
        final Shop shop = shop();
        final Shop neighbor = shop();
        final StoreOrder order = placed(shop, 30, "Guarded");
        final Map<String, Supplier<Caller>> outsiders = StoreOrderFixtures.outsiders(shop, neighbor);
        outsiders.put("the buyer", () -> TestCallers.person(order.getBuyerId()));

        for (final Map.Entry<String, Supplier<Caller>> outsider : outsiders.entrySet()) {
            final StoreOrderAdminCommands desk = commandsFor(outsider.getValue());
            final String who = outsider.getKey();
            Assert.assertEquals(desk.orders(shop.orgId(), null, null, null), List.of(), who);
            Assert.assertEquals(desk.orders(shop.orgId(), null, order.getOrderNumber(), null), List.of(), who);
            Assert.assertEquals(desk.pickupList(shop.orgId()), List.of(), who);
            Assert.assertEquals(desk.countToHandOut(shop.orgId()), 0, who);
            final List<BiFunction<String, String, Boolean>> steps =
                    List.of(desk::markReady, desk::markPickedUp, desk::undoPickedUp);
            for (final BiFunction<String, String, Boolean> step : steps) {
                Assert.assertEquals(growls(() -> Assert.assertFalse(step.apply(shop.orgId(), order.getOrderId()))),
                        List.of(NOT_ALLOWED), who);
            }
        }
        Assert.assertEquals(StoreOrderFixtures.stored(order).getVersion(), 1L, "nobody wrote the order");
        Mockito.verifyNoInteractions(audit);

        // The store's admin, and a site administrator, do.
        Assert.assertEquals(ids(deskOf(shop).orders(shop.orgId(), null, null, null)), ids(List.of(order)));
        Assert.assertEquals(ids(commandsFor(TenancyFixtures::siteAdminCaller).pickupList(shop.orgId())),
                ids(List.of(order)));
        for (final String noOrg : new String[] {null, "", " ", "no-such-organization"}) {
            Assert.assertEquals(commandsFor(TenancyFixtures::siteAdminCaller).orders(noOrg, null, null, null),
                    List.of());
        }
    }

    @Test
    public void aStoreThatWasSwitchedOffIsNobodysToWorkWith() {
        final Shop shop = shop();
        final StoreOrder order = placed(shop, 30, "Off");
        StoreOrderFixtures.makeAvailable(shop.orgId(), false);
        try {
            for (final StoreOrderAdminCommands desk : List.of(deskOf(shop),
                    commandsFor(TenancyFixtures::siteAdminCaller))) {
                Assert.assertEquals(desk.orders(shop.orgId(), null, null, null), List.of());
                Assert.assertEquals(desk.pickupList(shop.orgId()), List.of());
                Assert.assertEquals(growls(() -> Assert.assertFalse(desk.markReady(shop.orgId(), order.getOrderId()))),
                        List.of(NOT_ALLOWED), "a site administrator's included");
            }
        } finally {
            StoreOrderFixtures.makeAvailable(shop.orgId(), true);
        }
        Assert.assertEquals(ids(deskOf(shop).orders(shop.orgId(), null, null, null)), ids(List.of(order)),
                "the orders stayed");
    }

    /** An order id is a key in ONE organization's partition: under another's it names nothing. */
    @Test
    public void anotherOrganizationsOrderIdFindsNothing() {
        final Shop mine = shop();
        final Shop theirs = shop();
        final StoreOrder foreign = placed(theirs, 30, "Foreign");
        final StoreOrderAdminCommands desk = deskOf(mine);

        Assert.assertEquals(growls(() -> Assert.assertFalse(desk.markReady(mine.orgId(), foreign.getOrderId()))),
                List.of("That order was not found."), "my store has no such order");
        Assert.assertEquals(growls(() -> Assert.assertFalse(desk.markPickedUp(theirs.orgId(), foreign.getOrderId()))),
                List.of(NOT_ALLOWED), "and I do not manage theirs");
        Assert.assertEquals(desk.orders(theirs.orgId(), null, null, null), List.of());
        Assert.assertEquals(desk.orders(mine.orgId(), null, null, null), List.of());
        Assert.assertEquals(desk.pickupList(mine.orgId()), List.of());
        Assert.assertEquals(StoreOrderFixtures.stored(foreign).getVersion(), 1L);
        Assert.assertNull(StoreOrderFixtures.stored(foreign).getPickedUpAt());
    }
}
