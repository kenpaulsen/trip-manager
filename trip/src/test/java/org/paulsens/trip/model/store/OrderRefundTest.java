package org.paulsens.trip.model.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.dynamo.DAO;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * {@link OrderRefund}, the dated entries of an order's refunds: a sales tax return counts a refund in the period
 * it was MADE in, so each entry must come back from the stored row exactly as written, in the order written, and
 * the entries of an order must go on adding up to its two cumulative figures.
 */
public class OrderRefundTest {

    private static final LocalDateTime FIRST = LocalDateTime.of(2026, 12, 9, 15, 4, 5);
    private static final LocalDateTime SECOND = LocalDateTime.of(2027, 1, 2, 3, 0);

    private final ObjectMapper mapper = DAO.getInstance().getMapper();

    @Test
    public void aNewRefundIsUndatedAndWorthNothing() {
        final OrderRefund blank = new OrderRefund();

        Assert.assertNull(blank.getAt());
        Assert.assertEquals(blank.getCents(), 0L);
        Assert.assertEquals(blank.getTaxCents(), 0L);
        Assert.assertEquals(blank, new OrderRefund(null, 0L, 0L));
        Assert.assertEquals(blank.hashCode(), new OrderRefund(null, 0L, 0L).hashCode());
    }

    @Test
    public void aRefundIsStoredUnderThreeNamesAndComesBackTheSame() throws IOException {
        final OrderRefund made = new OrderRefund(FIRST, 2165L, 165L);

        final JsonNode stored = mapper.valueToTree(made);

        final List<String> names = new ArrayList<>();
        stored.fieldNames().forEachRemaining(names::add);
        Assert.assertEquals(names, List.of("at", "cents", "taxCents"));
        Assert.assertEquals(stored.get("cents").asLong(), 2165L);
        Assert.assertEquals(stored.get("taxCents").asLong(), 165L);
        final OrderRefund back = mapper.readValue(mapper.writeValueAsString(made), OrderRefund.class);
        Assert.assertEquals(back, made);
        Assert.assertEquals(back.getAt(), FIRST, "to the second");
        // A row written before a field existed reads as nothing given back, never as a failure.
        Assert.assertEquals(mapper.readValue("{}", OrderRefund.class), new OrderRefund());
    }

    @Test
    public void aRefundTakenBackIsAnEntryOfNegativeAmounts() throws IOException {
        final OrderRefund reversed = new OrderRefund(SECOND, -500L, -38L);

        Assert.assertEquals(mapper.readValue(mapper.writeValueAsString(reversed), OrderRefund.class), reversed);
        Assert.assertNotEquals(reversed, new OrderRefund(SECOND, 500L, 38L));
        Assert.assertNotEquals(reversed, new OrderRefund(FIRST, -500L, -38L));
    }

    @Test
    public void anOrdersRefundsAreKeptInTheOrderMadeAndAddUpToWhatWasGivenBack() throws IOException {
        final StoreOrder order = new StoreOrder();
        Assert.assertEquals(order.getRefunds(), List.of(), "none yet, and never null");

        order.addRefund(FIRST, 2165L, 165L);
        order.addRefund(SECOND, -500L, -38L);
        order.setRefundedCents(1665L);
        order.setRefundedTaxCents(127L);

        Assert.assertEquals(order.getRefunds(), List.of(new OrderRefund(FIRST, 2165L, 165L),
                new OrderRefund(SECOND, -500L, -38L)));
        Assert.assertEquals(order.getRefunds().stream().mapToLong(OrderRefund::getCents).sum(),
                order.getRefundedCents());
        Assert.assertEquals(order.getRefunds().stream().mapToLong(OrderRefund::getTaxCents).sum(),
                order.getRefundedTaxCents());
        Assert.expectThrows(UnsupportedOperationException.class,
                () -> order.getRefunds().add(new OrderRefund(FIRST, 1L, 0L)));
        final StoreOrder back = mapper.readValue(mapper.writeValueAsString(order), StoreOrder.class);
        Assert.assertEquals(back.getRefunds(), order.getRefunds());
        Assert.assertEquals(back, order);
    }

    @Test
    public void settingAnOrdersRefundsCopiesTheListAndNoneIsStoredAsAbsent() throws IOException {
        final StoreOrder order = new StoreOrder();
        final List<OrderRefund> mine = new ArrayList<>(List.of(new OrderRefund(FIRST, 100L, 8L)));

        order.setRefunds(mine);
        mine.clear();

        Assert.assertEquals(order.getRefunds(), List.of(new OrderRefund(FIRST, 100L, 8L)), "the row keeps its own");
        order.setRefunds(List.of());
        Assert.assertEquals(order, new StoreOrder(), "an emptied list is the same row as one never refunded");
        Assert.assertFalse(mapper.writeValueAsString(order).contains("\"refunds\":["), "and is not written as []");
        order.setRefunds(null);
        Assert.assertEquals(order.getRefunds(), List.of());
    }
}
