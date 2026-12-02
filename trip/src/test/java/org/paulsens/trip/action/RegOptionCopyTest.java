package org.paulsens.trip.action;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.DiscountCode;
import org.paulsens.trip.model.OptionChoice;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.Trip;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

/** The Registration Options' "Copy from another trip" (docs/conference.md, "Copying another trip's questions"). */
public class RegOptionCopyTest {
    private DAO dao;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
        dao = DAO.getInstance();
    }

    // ------------------------------------------------------------------ the model's copies

    @Test
    public void aQuestionCopyIsDeepWithFreshChoiceIdsAndNoDays() {
        final OptionChoice weekend = new OptionChoice("abc12345", "Full weekend", 15000L, 40, "I agree", List.of(
                "2027-07-16"), Boolean.FALSE);
        final RegistrationOption original = new RegistrationOption(7, "Admission", "Pick one", Boolean.FALSE,
                RegistrationOption.QuestionType.CHOICE, Boolean.TRUE, List.of(weekend));
        final RegistrationOption copy = original.copyAs(0);
        assertEquals(copy.getId(), 0);
        assertEquals(copy.getShortDesc(), "Admission");
        assertEquals(copy.getLongDesc(), "Pick one");
        assertEquals(copy.getShow(), Boolean.FALSE);
        assertEquals(copy.getType(), RegistrationOption.QuestionType.CHOICE);
        assertTrue(copy.isRequiredFlag());
        final OptionChoice copied = copy.getChoices().get(0);
        assertNotEquals(copied.getId(), "abc12345", "a fresh id: no answer on either trip can name the copy");
        assertEquals(copied.getLabel(), "Full weekend");
        assertEquals(copied.getPriceCents(), 15000L);
        assertEquals(copied.getCapacity(), Integer.valueOf(40));
        assertEquals(copied.getAttestationText(), "I agree");
        assertFalse(copied.isOffered());
        assertTrue(copied.getDays().isEmpty(), "the days are the other trip's dates");
        copy.getChoices().get(0).setLabel("Changed");
        copy.addChoice();
        assertEquals(original.getChoices().size(), 1, "the copy shares no list with the original");
        assertEquals(weekend.getLabel(), "Full weekend", "nor a choice");
    }

    // ------------------------------------------------------------------ which trips are offered

    @Test
    public void theSourcesAreTheSameOrganizationsTripsWithQuestionsTheCallerMayEdit() throws IOException {
        final String org = UUID.randomUUID().toString();
        final Trip target = saved("Target", org, 0);
        final Trip withQuestions = saved("With questions", org, 2);
        final Trip noQuestions = saved("No questions", org, 0);
        final Trip otherOrg = saved("Other org", UUID.randomUUID().toString(), 2);
        final List<String> asAdmin = ids(asSiteAdmin().regOptionSources(target));
        assertTrue(asAdmin.contains(withQuestions.getId()));
        assertFalse(asAdmin.contains(noQuestions.getId()), "nothing to copy");
        assertFalse(asAdmin.contains(otherOrg.getId()), "never another organization's trip");
        assertFalse(asAdmin.contains(target.getId()), "never the trip itself");

        final Trip alsoWithQuestions = saved("Also with questions", org, 1);
        final Person.Id regAdmin = TestCallers.grant(PrivilegeCommands.REGISTRATION_ADMIN, alsoWithQuestions.getId());
        assertEquals(ids(as(TestCallers.person(regAdmin)).regOptionSources(target)),
                List.of(alsoWithQuestions.getId()), "only the trips whose questions the caller may edit");

        final Trip orgless = Trip.builder().title("No org").build();
        assertTrue(asSiteAdmin().regOptionSources(orgless).isEmpty(), "a trip with no organization: nothing");
        assertTrue(asSiteAdmin().regOptionSources(null).isEmpty());
    }

    // ------------------------------------------------------------------ when it is offered

    @Test
    public void itIsHiddenOnlyWhenTheStoredTripHasBothAQuestionAndARegistration() throws IOException {
        final String org = UUID.randomUUID().toString();
        final TripCommands trips = asSiteAdmin();
        assertTrue(trips.mayCopyRegOptions(Trip.builder().title("Being created").build()), "a trip being created");
        assertFalse(trips.mayCopyRegOptions(null));
        final Trip noQuestions = saved("No questions yet", org, 0);
        register(noQuestions);
        assertTrue(trips.mayCopyRegOptions(noQuestions), "registrations, but 0 questions originally");
        final Trip noRegistrations = saved("No registrations yet", org, 2);
        assertTrue(trips.mayCopyRegOptions(noRegistrations), "questions, but nobody registered");
        final Trip both = saved("Both", org, 2);
        register(both);
        assertFalse(trips.mayCopyRegOptions(both));
        assertFalse(trips.copyRegOptions(both, saved("Source", org, 1).getId()), "and the copy refuses it too");
    }

    @Test
    public void theStoredTripDecidesNotTheDraft() throws IOException {
        final String org = UUID.randomUUID().toString();
        final Trip stored = saved("Registrations, no questions", org, 0);
        register(stored);
        final Trip draft = dao.getTrip(stored.getId(), Cached.NO).orElseThrow();
        assertTrue(asSiteAdmin().copyRegOptions(draft, saved("First pick", org, 1).getId()));
        assertTrue(asSiteAdmin().mayCopyRegOptions(draft), "a copy in the draft can be redone with another pick");
        assertTrue(asSiteAdmin().copyRegOptions(draft, saved("Second pick", org, 3).getId()));
        assertEquals(draft.getRegOptions().size(), 3);
    }

    // ------------------------------------------------------------------ the copy

    @Test
    public void theCopyReplacesTheDraftsQuestionsOnly() throws IOException {
        final String org = UUID.randomUUID().toString();
        final Trip source = saved("Source", org, 3);
        final Trip stored = saved("Target", org, 1);
        final Trip draft = dao.getTrip(stored.getId(), Cached.NO).orElseThrow();
        assertTrue(asSiteAdmin().copyRegOptions(draft, " " + source.getId() + " "));
        assertEquals(draft.getRegOptions().stream().map(RegistrationOption::getId).toList(), List.of(0, 1, 2));
        assertEquals(draft.getRegOptions().stream().map(RegistrationOption::getShortDesc).toList(),
                source.getRegOptions().stream().map(RegistrationOption::getShortDesc).toList());
        final OptionChoice sourceChoice = source.getRegOptions().get(0).getChoices().get(0);
        final OptionChoice copiedChoice = draft.getRegOptions().get(0).getChoices().get(0);
        assertNotEquals(copiedChoice.getId(), sourceChoice.getId());
        assertEquals(copiedChoice.getPriceCents(), sourceChoice.getPriceCents());
        assertEquals(dao.getTrip(stored.getId(), Cached.NO).orElseThrow().getRegOptions().size(), 1,
                "nothing is stored until the editor's Save");
        assertEquals(dao.getTrip(source.getId(), Cached.NO).orElseThrow().getRegOptions().get(0).getChoices()
                .get(0).getId(), sourceChoice.getId(), "the source is untouched");
    }

    @Test
    public void aTripBeingCreatedMayCopy() throws IOException {
        final String org = UUID.randomUUID().toString();
        final Trip draft = Trip.builder().title("New trip").build();
        draft.setOrgId(org);
        assertTrue(asSiteAdmin().copyRegOptions(draft, saved("Source", org, 2).getId()));
        assertEquals(draft.getRegOptions().size(), 2);
    }

    @Test
    public void theCopyRefusesWhatTheMenuWouldNotOffer() throws IOException {
        final String org = UUID.randomUUID().toString();
        final Trip target = saved("Target", org, 0);
        final TripCommands admin = asSiteAdmin();
        assertFalse(admin.copyRegOptions(target, null), "no pick");
        assertFalse(admin.copyRegOptions(target, " "));
        assertFalse(admin.copyRegOptions(null, target.getId()));
        assertFalse(admin.copyRegOptions(target, "no-such-trip-" + UUID.randomUUID()));
        assertFalse(admin.copyRegOptions(target, saved("Elsewhere", UUID.randomUUID().toString(), 2).getId()),
                "a forged id from another organization");
        assertFalse(admin.copyRegOptions(target, saved("Empty", org, 0).getId()), "nothing to copy");
        assertFalse(admin.copyRegOptions(target, target.getId()), "itself");

        final Trip source = saved("Source", org, 2);
        final Person.Id onSourceOnly = TestCallers.grant(PrivilegeCommands.REGISTRATION_ADMIN, source.getId());
        assertFalse(as(TestCallers.person(onSourceOnly)).copyRegOptions(target, source.getId()),
                "the target's questions must be the caller's to edit too");
        final Person.Id onTargetOnly = TestCallers.grant(PrivilegeCommands.REGISTRATION_ADMIN, target.getId());
        assertFalse(as(TestCallers.person(onTargetOnly)).copyRegOptions(target, source.getId()),
                "and the source's");
        assertTrue(target.getRegOptions().isEmpty(), "every refusal leaves the draft as it was");
        final Person.Id onBoth = TestCallers.grant(PrivilegeCommands.REGISTRATION_ADMIN, target.getId());
        assertTrue(new PrivilegeCommands().savePrivilege(new PrivilegeCommands().getOrCreate(
                PrivilegeCommands.REGISTRATION_ADMIN, source.getId(), PrivilegeCommands.REGISTRATION_ADMIN)
                .withNewPerson(onBoth)));
        assertTrue(as(TestCallers.person(onBoth)).copyRegOptions(target, source.getId()));
    }

    @Test
    public void aDiscountCodeNamingARemovedChoiceIsLeftAlone() throws IOException {
        final String org = UUID.randomUUID().toString();
        final Trip target = saved("Target with a code", org, 1);
        final String oldChoice = target.getRegOptions().get(0).getChoices().get(0).getId();
        target.getCheckout().getCodes().add(new DiscountCode("EARLY", null, null, null, List.of(oldChoice), null,
                null));
        assertTrue(asSiteAdmin().copyRegOptions(target, saved("Source", org, 1).getId()));
        assertEquals(target.getCheckout().getCodes().get(0).getValidChoiceIds(), List.of(oldChoice),
                "codes are not copied or changed; the message asks for a review");
    }

    /**
     * The review message is chosen by codesNameMissingChoices: true for a code limited to a choice the copied
     * questions do not offer, false once one does, and false for a code limited to nothing (it applies to all).
     */
    @Test
    public void aCodeNamingAChoiceTheCopyLacksAsksForAReview() throws IOException {
        final Trip trip = saved("Coded", UUID.randomUUID().toString(), 1);
        final RegistrationOption question = trip.getRegOptions().get(0);
        final String kept = question.getChoices().get(0).getId();
        trip.getCheckout().getCodes().add(new DiscountCode("ANY", null, null, null, List.of(), null, null));
        assertFalse(TripCommands.codesNameMissingChoices(trip, List.of(question)), "a code for every choice");

        trip.getCheckout().getCodes().add(new DiscountCode("ONE", null, null, null, List.of(kept), null, null));
        assertFalse(TripCommands.codesNameMissingChoices(trip, List.of(question)), "its choice is still offered");
        assertTrue(TripCommands.codesNameMissingChoices(trip, List.of()), "its choice is gone");
    }

    // ------------------------------------------------------------------ helpers

    private Trip saved(final String title, final String orgId, final int questions) throws IOException {
        final Trip trip = Trip.builder().title(title + " " + UUID.randomUUID()).build();
        trip.setOrgId(orgId);
        for (int i = 0; i < questions; i++) {
            trip.getRegOptions().add(new RegistrationOption(i, "Question " + i, "Help " + i, Boolean.TRUE,
                    RegistrationOption.QuestionType.CHOICE, Boolean.TRUE,
                    List.of(new OptionChoice(null, "Choice " + i, 1000L * (i + 1), null, null, null, null))));
        }
        assertTrue(dao.saveTrip(trip));
        return trip;
    }

    private void register(final Trip trip) throws IOException {
        assertTrue(dao.saveRegistration(new Registration(trip.getId(), Person.Id.newInstance())));
    }

    private static List<String> ids(final List<TripCommands.RegOptionSource> sources) {
        return sources.stream().map(TripCommands.RegOptionSource::id).toList();
    }

    private static TripCommands asSiteAdmin() {
        return as(TestCallers.siteAdmin());
    }

    private static TripCommands as(final Caller caller) {
        return new TripCommands(() -> null, () -> caller);
    }
}
