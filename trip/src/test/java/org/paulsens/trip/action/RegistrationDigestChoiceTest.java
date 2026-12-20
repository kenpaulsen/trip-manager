package org.paulsens.trip.action;

import java.util.HashMap;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.chat.ChatRateLimiter;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.chat.ChatChannel;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * The daily-digest answer given at registration, from the form to the approved preference.
 *
 * <p>It was being written straight to a chat membership row and silently discarded, for two reasons at once: the
 * trip's channel does not exist until someone first opens the chat, and <b>registering does not put anyone on the
 * trip</b> -- a manager has to approve it -- so the preference write failed its trip-membership check as well.
 * The page ignored the returned {@code false}, so the switch appeared to work and nothing was stored.
 *
 * <p>The answer therefore rides on the registration and becomes a preference at approval. That ordering is the
 * thing these tests pin: registering must NOT put someone in the channel, and approving must.
 */
public class RegistrationDigestChoiceTest {

    private final ChatCommands chat = new ChatCommands(new ChatRateLimiter(new InMemoryCacheClient()));

    @BeforeClass
    void beforeClass() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    /** The second fake trip: it holds only some of the fake people, so a genuine non-member exists. */
    private static Trip trip() {
        return FakeData.getFakeTrips().get(1);
    }

    private static Registration registrationFor(final Person.Id who) {
        return new Registration(trip().getId(), who, null, Registration.Status.PENDING, new HashMap<>());
    }

    /** Someone not yet approved onto the trip. */
    private static Person.Id anOutsider() {
        return FakeData.getFakePeople().stream()
                .map(Person::getId)
                .filter(id -> !trip().getPeople().contains(id))
                .findFirst().orElseThrow();
    }

    @Test
    public void theAnswerRidesOnTheRegistration() {
        final Registration reg = registrationFor(anOutsider());
        Assert.assertFalse(chat.digestChoice(reg), "unanswered reads as no");

        chat.setDigestChoice(reg, true);
        Assert.assertEquals(reg.getOptions().get(ChatCommands.DIGEST_REG_OPTION), "true");
        Assert.assertTrue(chat.digestChoice(reg));

        chat.setDigestChoice(reg, false);
        Assert.assertFalse(chat.digestChoice(reg), "an answer must be changeable before approval");
    }

    @Test
    public void registeringDoesNotPutAnyoneInTheChannel() {
        // The whole reason the answer is parked rather than applied: a membership row IS channel membership.
        final Person.Id outsider = anOutsider();
        final Registration reg = registrationFor(outsider);
        chat.setDigestChoice(reg, true);

        Assert.assertFalse(chat.applyRegistrationDigestChoice(trip(), reg),
                "an unapproved registrant is not on the trip, so no preference may be written for them");
        // The digest is on by default (2026-12-16), so the check is that nothing was stored for them: the sender
        // walks rows and the trip's own travelers, and an unapproved registrant is neither.
        Assert.assertTrue(DAO.getInstance().listChatMembers(ChatChannel.Id.forTrip(trip().getId()), Cached.NO)
                .stream().noneMatch(row -> outsider.equals(row.getPersonId())), "no row is written for them");
    }

    @Test
    public void approvingAppliesTheAnswer() {
        final Person.Id joining = anOutsider();
        final Registration reg = registrationFor(joining);
        chat.setDigestChoice(reg, true);

        // What the Approve button does: roster first, then the preference.
        final Trip trip = trip();
        trip.getPeople().add(joining);
        new TripCommands().saveTrip(trip);

        Assert.assertTrue(chat.applyRegistrationDigestChoice(trip, reg));
        Assert.assertTrue(chat.dailyDigestForTrip(trip.getId(), joining),
                "approval is when the answer given at registration becomes real");
        Assert.assertTrue(DAO.getInstance().getChatMembership(ChatChannel.Id.forTrip(trip.getId()), joining, Cached.NO)
                .orElseThrow().getNotify().isDigestChosen(), "a given answer is stored as chosen");
    }

    @Test
    public void theApprovingPagesOwnRosterIsWhatCounts() {
        // The production-only failure this signature exists to prevent. Approve adds the person, saves, and
        // applies the answer -- but a DAO write invalidates the shared cache asynchronously, so the read the
        // gate used to do could still return the roster from BEFORE the approval, answer "not a trip member"
        // and drop the opt-in silently. Nothing local has that delay, which is why it never reproduced here.
        // Simulated by handing over a trip whose roster is ahead of what storage would return.
        final Person.Id joining = anOutsider();
        final Registration reg = registrationFor(joining);
        chat.setDigestChoice(reg, true);

        final Trip stale = trip();
        final Trip approved = Trip.builder()
                .id(stale.getId())
                .title(stale.getTitle())
                .startDate(stale.getStartDate())
                .endDate(stale.getEndDate())
                .people(stale.getPeople())     // TripBuilder copies the list, so `stale` stays behind
                .build();
        approved.getPeople().add(joining);
        // Deliberately NOT saved: this is the in-flight moment, when storage still says they are not a member.
        Assert.assertFalse(stale.getPeople().contains(joining), "the test must model a roster storage lacks");

        Assert.assertTrue(chat.applyRegistrationDigestChoice(approved, reg),
                "the answer must be applied from the roster the approving page holds, not a re-read of it");
        Assert.assertTrue(chat.dailyDigestForTrip(approved.getId(), joining));
    }

    @Test
    public void anUnansweredRegistrationLeavesTheDefaultsAlone() {
        // A trip with chat off never shows the question, and older registrations predate it. Neither should be
        // treated as "no" -- that would opt someone out of something they never declined.
        final Person.Id joining = anOutsider();
        final Registration reg = registrationFor(joining);
        Assert.assertFalse(chat.applyRegistrationDigestChoice(trip(), reg),
                "no answer means nothing is written");
        Assert.assertFalse(reg.getOptions().containsKey(ChatCommands.DIGEST_REG_OPTION));
    }

    @Test
    public void decliningIsAlsoApplied() {
        final Person.Id joining = anOutsider();
        final Registration reg = registrationFor(joining);
        chat.setDigestChoice(reg, false);

        final Trip trip = trip();
        trip.getPeople().add(joining);
        new TripCommands().saveTrip(trip);

        Assert.assertTrue(chat.applyRegistrationDigestChoice(trip, reg));
        Assert.assertFalse(chat.dailyDigestForTrip(trip.getId(), joining));
    }

    @Test
    public void nullsAreSafe() {
        chat.setDigestChoice(null, true);
        Assert.assertFalse(chat.digestChoice(null));
        Assert.assertFalse(chat.applyRegistrationDigestChoice(trip(), null));
    }
}
