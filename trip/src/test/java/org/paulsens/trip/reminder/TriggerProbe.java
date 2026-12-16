package org.paulsens.trip.reminder;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.util.TestWaits;

import static org.testng.Assert.assertTrue;

/**
 * For the tests of the code that saves an action: proves that code calls {@link TripTriggers#fire}, with the
 * right people, by giving the trip an approved right-away message answering the action and waiting for its
 * ledger row. A row in the action's slot, whatever its outcome, is the hook having fired (docs/reminders.md: an
 * offered action must have a tested hook).
 */
public final class TriggerProbe {
    private TriggerProbe() {
    }

    /** Gives {@code trip} (which must have no messages yet) an approved message sent right away on {@code action}. */
    public static void answers(final Trip trip, final TripReminder.Action action) throws IOException {
        final TripReminder reminder = TripReminder.builder().id(UUID.randomUUID().toString())
                .name("Answers " + action).anchor(TripReminder.Anchor.ACTION).action(action)
                .subject("About {{tripTitle}}").body("<p>Hi {{firstName}}</p>").build()
                .approved(trip, Person.Id.from("trigger-probe"), Instant.now());
        assertTrue(DAO.getInstance().saveReminderPlan(TripReminderPlan.builder().tripId(trip.getId())
                .orgId(trip.getOrgId()).reminders(List.of(reminder)).build()));
    }

    /** Waits until the answer to {@code action} has a ledger row for {@code person} on {@code trip}. */
    public static void awaitAnswered(final Trip trip, final Person.Id person, final TripReminder.Action action)
            throws InterruptedException {
        final String slot = TripReminder.slotOf(action);
        TestWaits.awaitTrue(() -> DAO.getInstance().getReminderSends(trip.getId()).stream()
                .anyMatch(send -> person.equals(send.getPersonId()) && slot.equals(send.getSlot())),
                "the " + action + " hook never answered " + person.getValue() + " on trip " + trip.getId());
    }
}
