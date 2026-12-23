package org.paulsens.trip.action;

import java.time.LocalDate;
import java.util.Map;
import org.paulsens.trip.action.PersonInventory.FieldDiff;
import org.paulsens.trip.model.Address;
import org.paulsens.trip.model.Passport;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PrivacySettings;
import org.testng.Assert;
import org.testng.annotations.Test;

/** What the merge sheet offers from the duplicate, and what its buttons call a person. */
public class PersonRemovalPageTest {

    private final PersonRemovalPage page = new PersonRemovalPage(() -> null, Map::of);

    @Test
    public void everyMergeFieldTheDuplicateHasIsOffered() {
        Assert.assertEquals(PersonRemovalCommands.diffs(empty(), everythingOnFile()).stream().map(FieldDiff::getField)
                .toList(), PersonRemovalCommands.MERGE_FIELDS);
    }

    /** A merge button names a person by email only when there is a real one. */
    @Test
    public void aButtonNamesAPersonByEmailElseByFullName() {
        final Person person = empty();
        Assert.assertEquals(page.identity(person, "Dana Duplicate"), "Dana Duplicate", "no email");
        person.setEmail("dana");
        Assert.assertEquals(page.identity(person, "Dana Duplicate"), "Dana Duplicate", "not an address");
        person.setEmail("dana@example.com");
        Assert.assertEquals(page.identity(person, "Dana Duplicate"), "dana@example.com");
        person.getPrivacy().setEmail(PrivacySettings.Visibility.PRIVATE);
        Assert.assertEquals(page.identity(person, "Dana Duplicate"), "dana@example.com",
                "a merge hides nothing from the admin doing it");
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
