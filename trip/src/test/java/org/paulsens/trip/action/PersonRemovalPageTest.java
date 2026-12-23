package org.paulsens.trip.action;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.PersonInventory.FieldDiff;
import org.paulsens.trip.action.PrivacyView.State;
import org.paulsens.trip.model.Address;
import org.paulsens.trip.model.Passport;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The merge sheet's per-field privacy verdict ({@link PersonRemovalPage#verdict}): every field a merge can take
 * maps to the knob that guards it, so the Values step masks the keeper's and the duplicate's columns alike.
 */
public class PersonRemovalPageTest {

    private static final List<String> NAMES = List.of("nickname", "first", "middle", "last");

    private final PersonRemovalPage page = new PersonRemovalPage(() -> null, Map::of);

    @Test
    public void everyMergeFieldFollowsTheKnobThatGuardsIt() {
        final List<FieldDiff> diffs = PersonRemovalCommands.diffs(empty(), everythingOnFile());
        Assert.assertEquals(diffs.stream().map(FieldDiff::getField).toList(), PersonRemovalCommands.MERGE_FIELDS,
                "the fixture differs in every field a merge can take");

        // Cell masked, street hidden, notes shown, the fixed fields hidden: each field's answer names its knob.
        final PrivacyView first = new PrivacyView(State.SHOW, State.MASK, State.SHOW, State.HIDE, State.HIDE,
                State.SHOW);
        // Street masked and cell shown, so the address is told apart from the fixed fields and from the cell.
        final PrivacyView second = new PrivacyView(State.SHOW, State.SHOW, State.SHOW, State.MASK, State.HIDE,
                State.HIDE);
        for (final FieldDiff diff : diffs) {
            final String field = diff.getField();
            Assert.assertEquals(page.verdict(first, diff), expected(first, field), field);
            Assert.assertEquals(page.verdict(second, diff), expected(second, field), field);
        }
    }

    @Test
    public void namesAreNeverWithheldAndTheRestAreForAnAdminOfAPrivatePerson() {
        final PrivacyView allWithheld = new PrivacyView(State.MASK, State.MASK, State.MASK, State.MASK, State.MASK,
                State.MASK);
        for (final FieldDiff diff : PersonRemovalCommands.diffs(empty(), everythingOnFile())) {
            Assert.assertEquals(page.verdict(allWithheld, diff),
                    NAMES.contains(diff.getField()) ? State.SHOW : State.MASK, diff.getField());
        }
    }

    /** What the merge's own field list says each field answers to. */
    private static State expected(final PrivacyView view, final String field) {
        if (NAMES.contains(field)) {
            return State.SHOW;
        }
        return switch (field) {
            case "cell" -> view.getCell();
            case "address" -> view.getStreet();
            case "notes" -> view.getNotes();
            default -> view.getFixed();
        };
    }

    private static Person empty() {
        final Person person = new Person();
        person.setId(Person.Id.newInstance());
        person.setAddress(new Address());
        return person;
    }

    private static Person everythingOnFile() {
        final Person person = new Person();
        person.setId(Person.Id.newInstance());
        person.setNickname("Dee");
        person.setFirst("Dana");
        person.setMiddle("Q");
        person.setLast("Duplicate");
        person.setCell("555-0143");
        final Address address = new Address();
        address.setStreet("1 Main St");
        address.setCity("Springfield");
        person.setAddress(address);
        person.setBirthdate(LocalDate.of(1980, 2, 3));
        person.setTsa("TT1234");
        final Passport passport = new Passport();
        passport.setNumber("X1234567");
        person.setPassport(passport);
        person.setEmergencyContactName("Ella");
        person.setEmergencyContactPhone("555-0199");
        person.setNotes("Prefers aisle");
        return person;
    }
}
