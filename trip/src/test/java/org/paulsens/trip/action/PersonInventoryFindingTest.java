package org.paulsens.trip.action;

import java.util.List;
import org.testng.Assert;
import org.testng.annotations.Test;

/** A merge finding answers the posted choice, else its default, else nothing. */
public class PersonInventoryFindingTest {

    private static final PersonInventory.Choice MOVE =
            new PersonInventory.Choice("move", "Move", null, PersonInventory.Fate.BLOCK);
    private static final PersonInventory.Choice DROP =
            new PersonInventory.Choice("drop", "Drop", "It goes.", PersonInventory.Fate.BLOCK);

    @Test
    public void aPostedCodeIsItsChoiceAndAnyOtherIsTheDefault() {
        final PersonInventory.Finding finding = finding(List.of(MOVE, DROP), "drop");
        Assert.assertSame(finding.choice("move"), MOVE);
        Assert.assertSame(finding.choice("no-such-code"), DROP, "a stale or forged code takes the default");
    }

    @Test
    public void aFindingWithNoDefaultAnswersNothingForAnUnknownCode() {
        Assert.assertNull(finding(List.of(MOVE), null).choice("no-such-code"));
        Assert.assertNull(finding(List.of(), null).choice("move"));
    }

    private static PersonInventory.Finding finding(final List<PersonInventory.Choice> choices,
            final String defaultChoice) {
        return new PersonInventory.Finding("REGISTRATION:t1", PersonInventory.Group.TRIPS, 1, "Registration", null,
                PersonInventory.Fate.BLOCK, null, null, null, null, choices, defaultChoice, false, List.of());
    }
}
