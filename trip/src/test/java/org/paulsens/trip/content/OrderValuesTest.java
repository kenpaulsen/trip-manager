package org.paulsens.trip.content;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.ContentInstance;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The editor's view of an ORDER prompt ({@link OrderValues}): a read is every choice offered, the stored order
 * first; a write stores the order it is given, less anything nobody offered.
 */
public class OrderValuesTest {

    private static final String ORDER = "order";

    private static ContentInstance section(final String stored) {
        final Map<String, String> values = new HashMap<>();
        if (stored != null) {
            values.put(ORDER, stored);
        }
        return new ContentInstance("order-values", null, "", "pilgrimages", 0, values, null, 0, 0, null, null);
    }

    private static List<ProgrammaticContentTemplate.Choice> offered(final String property) {
        if (!ORDER.equals(property)) {
            return List.of();
        }
        return List.of(new ProgrammaticContentTemplate.Choice("a", "Alpha"),
                new ProgrammaticContentTemplate.Choice("b", "Beta"),
                new ProgrammaticContentTemplate.Choice("c", "Gamma"));
    }

    @Test
    public void aReadIsEveryChoiceWithTheStoredOrderFirst() {
        Assert.assertEquals(new OrderValues(section(null), OrderValuesTest::offered).get(ORDER),
                List.of("a", "b", "c"), "nothing stored yet: as offered");
        Assert.assertEquals(new OrderValues(section("c,a"), OrderValuesTest::offered).get(ORDER),
                List.of("c", "a", "b"), "one the order does not name comes after, as offered");
        Assert.assertEquals(new OrderValues(section("gone, b ,b,a"), OrderValuesTest::offered).get(ORDER),
                List.of("b", "a", "c"), "one no longer offered is left out, and a value is listed once");
        Assert.assertEquals(new OrderValues(section("c,a"), OrderValuesTest::offered).get("other"), List.of());
        Assert.assertEquals(new OrderValues(section("c,a"), OrderValuesTest::offered).get(null), List.of());
    }

    @Test
    public void aWriteStoresTheOrderGivenLessWhatNobodyOffered() {
        final ContentInstance section = section("a,b,c");
        final OrderValues order = new OrderValues(section, OrderValuesTest::offered);

        Assert.assertEquals(order.put(ORDER, new ArrayList<>(List.of("c", "b", "a"))), List.of("a", "b", "c"),
                "a put answers what was there");
        Assert.assertEquals(section.getValues().get(ORDER), "c,b,a", "what the order list posts: a collection");

        order.put(ORDER, new String[] {"b", "<script>", "a"});
        Assert.assertEquals(section.getValues().get(ORDER), "b,a,c",
                "a value nobody offered is dropped, and a choice the post left out is kept, last");

        order.put(ORDER, "a , c");
        Assert.assertEquals(section.getValues().get(ORDER), "a,c,b", "a stored-form string splits");
        order.put(ORDER, 42);
        Assert.assertEquals(section.getValues().get(ORDER), "a,b,c", "anything else is no order: as offered");
        order.put(null, List.of("c"));
        Assert.assertEquals(section.getValues().get(ORDER), "a,b,c", "no prompt named, nothing written");
    }

    /** A choice that is no longer offered cannot be seen or moved, and keeps its place for when it is back. */
    @Test
    public void aStoredChoiceNoLongerOfferedKeepsItsPlaceThroughAWrite() {
        final ContentInstance section = section("gone,a,away,b,c");
        final OrderValues order = new OrderValues(section, OrderValuesTest::offered);
        Assert.assertEquals(order.get(ORDER), List.of("a", "b", "c"), "the list shows what is offered");

        Assert.assertEquals(order.put(ORDER, List.of("c", "a", "b")), List.of("a", "b", "c"));
        Assert.assertEquals(section.getValues().get(ORDER), "gone,c,away,a,b",
                "the offered ones take the new order in the places offered ones held");
        order.put(ORDER, List.of("a", "b", "c"));
        Assert.assertEquals(section.getValues().get(ORDER), "gone,a,away,b,c", "an unrelated save changes nothing");

        Assert.assertEquals(OrderValues.keepingHeld(List.of("x", "a", "x", "a"), List.of("a", "b"),
                List.of("a", "b")), List.of("x", "a", "b"), "a held value once, and no place filled twice");
        Assert.assertEquals(OrderValues.keepingHeld(List.of(), List.of("b", "a"), List.of("a", "b")),
                List.of("b", "a"), "nothing stored: the order given");
    }

    @Test
    public void aRowIsLabeledByItsChoice() {
        final OrderValues order = new OrderValues(section(null), OrderValuesTest::offered);
        Assert.assertEquals(order.labelOf(ORDER, "b"), "Beta");
        Assert.assertEquals(order.labelOf(ORDER, "gone"), "gone", "an unknown value shows as itself");
    }

    @Test
    public void noSectionReadsEmptyAndIgnoresAWrite() {
        final OrderValues none = new OrderValues(null, OrderValuesTest::offered);
        Assert.assertEquals(none.get(ORDER), List.of());
        Assert.assertEquals(none.put(ORDER, List.of("a")), List.of());
        Assert.assertTrue(none.entrySet().isEmpty(), "read and written by name only");
    }
}
