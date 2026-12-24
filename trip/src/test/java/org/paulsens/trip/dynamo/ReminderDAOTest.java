package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.ForwardingCacheClient;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.cache.NoopCacheClient;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/** The {@code trip_reminders} table through the DAO facade against the in-memory fake. */
public class ReminderDAOTest {
    private static final LocalDate DAY = LocalDate.of(2027, 3, 3);

    private static TripReminderPlan plan() {
        return TripReminderPlan.builder().tripId("trip-" + RandomData.genAlpha(10)).orgId("org")
                .reminders(List.of(TripReminder.builder().id("r1").name("One").subject("s").body("b").build()))
                .build();
    }

    private static ReminderSend send(final String tripId, final String personId) {
        return ReminderSend.builder().tripId(tripId).reminderId("r1").sendDate(DAY).personId(Person.Id.from(personId))
                .reminderName("One").personName(personId).toEmail(personId + "@example.com").subject("s")
                .at(Instant.parse("2027-03-03T17:00:00Z")).build();
    }

    /** A cache that also notes how long each value written through it is to live. */
    private static final class TtlNotingCache extends ForwardingCacheClient {
        private final List<Duration> ttls = new ArrayList<>();

        TtlNotingCache() {
            super(new InMemoryCacheClient());
        }

        @Override
        public boolean putValue(final String key, final String value, final Duration ttl) {
            ttls.add(ttl);
            return super.putValue(key, value, ttl);
        }

        @Override
        public boolean putValueIfAbsent(final String key, final String value, final Duration ttl) {
            ttls.add(ttl);
            return super.putValueIfAbsent(key, value, ttl);
        }
    }

    private static ReminderDAO daoOn(final Persistence store, final CacheClient cache) {
        return new ReminderDAO(DAO.getInstance().getMapper(), store, cache);
    }

    /**
     * The sweep's read remembers ONE answer, "nothing to send", and a save replaces it at once. A save that could
     * not tell the cache is the case the time limit bounds: the trip is skipped until the answer is gone.
     */
    @Test
    public void theSweepsReadRemembersOnlyThatATripHasNothingToSend() throws IOException {
        final Persistence store = new InMemoryPersistence();
        final TtlNotingCache cache = new TtlNotingCache();
        final ReminderDAO dao = daoOn(store, cache);
        final TripReminderPlan plan = plan();
        final String key = CacheKeys.reminderNoPlanKey(plan.getTripId());

        assertTrue(dao.getPlanToSend(plan.getTripId()).isEmpty());
        assertEquals(cache.getValue(key).orElse(null), ReminderDAO.NOTHING_TO_SEND);
        assertTrue(dao.savePlan(plan));
        assertEquals(cache.getValue(key).orElse(null), ReminderDAO.SAVED_SINCE, "a save replaces the answer");
        assertEquals(dao.getPlanToSend(plan.getTripId()).orElseThrow(), plan, "and the next sweep reads the plan");
        assertEquals(cache.getValue(key).orElse(null), ReminderDAO.SAVED_SINCE, "a plan itself is never remembered");
        assertEquals(cache.ttls, List.of(ReminderDAO.NOTHING_TO_SEND_TTL, ReminderDAO.NOTHING_TO_SEND_TTL),
                "both values expire");

        // A save whose word never reached the cache (another cache stands in for the refused write).
        final TripReminderPlan unseen = plan();
        final String unseenKey = CacheKeys.reminderNoPlanKey(unseen.getTripId());
        assertTrue(dao.getPlanToSend(unseen.getTripId()).isEmpty());
        assertTrue(daoOn(store, new InMemoryCacheClient()).savePlan(unseen));
        assertTrue(dao.getPlanToSend(unseen.getTripId()).isEmpty(), "believed until the answer expires");
        assertEquals(dao.getPlan(unseen.getTripId()).orElseThrow(), unseen, "every other reader reads the row");
        cache.removeKey(unseenKey);
        assertEquals(dao.getPlanToSend(unseen.getTripId()).orElseThrow(), unseen, "then the sweep reads it too");

        assertTrue(dao.getPlanToSend(null).isEmpty());
        assertTrue(dao.getPlanToSend(" ").isEmpty());
    }

    /** An answer read before a save is never written after it: the save's own value is in the way. */
    @Test
    public void nothingToSendNeverReplacesWhatASaveWrote() throws IOException {
        final Persistence store = new InMemoryPersistence();
        final InMemoryCacheClient cache = new InMemoryCacheClient();
        final ReminderDAO dao = daoOn(store, cache);
        final TripReminderPlan empty = TripReminderPlan.builder().tripId("trip-" + RandomData.genAlpha(10)).build();
        final String key = CacheKeys.reminderNoPlanKey(empty.getTripId());
        assertTrue(dao.savePlan(empty));
        assertTrue(dao.getPlanToSend(empty.getTripId()).orElseThrow().getReminders().isEmpty());
        assertEquals(cache.getValue(key).orElse(null), ReminderDAO.SAVED_SINCE,
                "a plan with no messages is nothing to send, but the save's value stays");
        cache.removeKey(key);
        assertTrue(dao.getPlanToSend(empty.getTripId()).isPresent());
        assertEquals(cache.getValue(key).orElse(null), ReminderDAO.NOTHING_TO_SEND, "remembered once it is gone");
        assertTrue(dao.getPlanToSend(empty.getTripId()).isEmpty());
    }

    /** With no cache, or one that remembers nothing, the row is read every time. */
    @Test
    public void withoutACacheTheSweepReadsTheRowEveryTime() throws IOException {
        final ReminderDAO dao = daoOn(new InMemoryPersistence(), new NoopCacheClient());
        final TripReminderPlan plan = plan();
        assertTrue(dao.getPlanToSend(plan.getTripId()).isEmpty());
        assertTrue(dao.savePlan(plan));
        assertEquals(dao.getPlanToSend(plan.getTripId()).orElseThrow(), plan);
    }

    @Test
    public void planSaveGetAndVersioning() throws IOException {
        final TripReminderPlan plan = plan();
        assertTrue(DAO.getInstance().saveReminderPlan(plan));
        assertEquals(plan.getVersion(), 1L);
        final TripReminderPlan read = DAO.getInstance().getReminderPlan(plan.getTripId()).orElseThrow();
        assertEquals(read, plan);

        read.setMailFrom("a@example.com");
        assertTrue(DAO.getInstance().saveReminderPlan(read));
        plan.setMailFrom("b@example.com");
        assertThrows(ConditionalCheckFailedException.class, () -> DAO.getInstance().saveReminderPlan(plan));
        assertEquals(plan.getVersion(), 1L, "A rejected save restores the caller's version");
        assertEquals(DAO.getInstance().getReminderPlan(plan.getTripId()).orElseThrow().getMailFrom(),
                "a@example.com");
    }

    @Test
    public void aSecondCreateForTheSameTripIsRejected() throws IOException {
        final TripReminderPlan first = plan();
        assertTrue(DAO.getInstance().saveReminderPlan(first));
        final TripReminderPlan again = TripReminderPlan.builder().tripId(first.getTripId()).build();
        assertThrows(ConditionalCheckFailedException.class, () -> DAO.getInstance().saveReminderPlan(again));
        assertEquals(again.getVersion(), 0L);
    }

    /**
     * The cap is DynamoDB's, and DynamoDB counts UTF-8 BYTES. 200,000 two-byte letters are under the limit as
     * characters and over it as bytes; counted as characters the row passed this guard and the store refused it
     * with a raw error.
     */
    @Test
    public void aPlanOversizedOnlyInBytesIsRefusedBeforeTheStore() {
        final TripReminderPlan huge = plan();
        huge.getReminders().add(TripReminder.builder().id("big").body("\u010d".repeat(200_000)).build());
        assertThrows(IllegalArgumentException.class, () -> DAO.getInstance().saveReminderPlan(huge));
        assertEquals(huge.getVersion(), 0L);
        assertTrue(DAO.getInstance().getReminderPlan(huge.getTripId()).isEmpty());
    }

    @Test
    public void anOversizedPlanIsRefusedBeforeTheStore() {
        final TripReminderPlan huge = plan();
        huge.getReminders().add(TripReminder.builder().id("big").body("x".repeat(400_000)).build());
        assertThrows(IllegalArgumentException.class, () -> DAO.getInstance().saveReminderPlan(huge));
        assertEquals(huge.getVersion(), 0L);
        assertTrue(DAO.getInstance().getReminderPlan(huge.getTripId()).isEmpty());
    }

    @Test
    public void blankTripIdsReadNothing() {
        assertTrue(DAO.getInstance().getReminderPlan(null).isEmpty());
        assertTrue(DAO.getInstance().getReminderPlan(" ").isEmpty());
        assertTrue(DAO.getInstance().getReminderSends(null).isEmpty());
        assertTrue(DAO.getInstance().getReminderSends("no-such-trip").isEmpty());
    }

    @Test
    public void aSendIsClaimedOnceThenRecordedAndListedBesideThePlan() throws IOException {
        final TripReminderPlan plan = plan();
        assertTrue(DAO.getInstance().saveReminderPlan(plan));
        final ReminderSend ann = send(plan.getTripId(), "ann");
        assertTrue(DAO.getInstance().claimReminderSend(ann));
        assertFalse(DAO.getInstance().claimReminderSend(ann), "The same traveler, reminder and date: once");
        assertTrue(DAO.getInstance().claimReminderSend(send(plan.getTripId(), "bob")));
        assertTrue(DAO.getInstance().claimReminderSend(ann.withSendDate(DAY.plusDays(1))),
                "Another day is another send");

        assertTrue(DAO.getInstance().saveReminderSend(ann.withOutcome(ReminderSend.Outcome.SENT)));
        final List<ReminderSend> sends = DAO.getInstance().getReminderSends(plan.getTripId());
        assertEquals(sends.size(), 3, "The plan row is not a send");
        assertEquals(sends.stream().filter(s -> s.getOutcome() == ReminderSend.Outcome.SENT).count(), 1);
        assertTrue(DAO.getInstance().getReminderPlan(plan.getTripId()).isPresent());
    }

    @Test
    public void aClearedSendCanBeClaimedAgain() throws IOException {
        final ReminderSend ann = send("trip-" + RandomData.genAlpha(10), "ann");
        assertTrue(DAO.getInstance().claimReminderSend(ann));
        assertTrue(DAO.getInstance().deleteReminderSend(ann));
        assertTrue(DAO.getInstance().claimReminderSend(ann));
    }

    @Test
    public void aDeletedAccountLeavesTheHistoryWithoutItsNameOrAddress() throws IOException {
        final String tripId = "trip-" + RandomData.genAlpha(10);
        final ReminderSend ann = send(tripId, "ann");
        // Bob is Ann's dependent: his row mailed HER address and his other manager's.
        final ReminderSend bob = send(tripId, "bob").withToEmail("ann@example.com, dad@example.com");
        final ReminderSend cat = send(tripId, "cat");
        // Joann's address merely ENDS with Ann's.
        final ReminderSend joann = send(tripId, "joann");
        for (final ReminderSend send : List.of(ann, bob, cat, joann)) {
            assertTrue(DAO.getInstance().claimReminderSend(send));
        }
        assertEquals(DAO.getInstance().scrubReminderSends(tripId, Person.Id.from("ann"), "Ann@Example.com",
                "Deleted Account"), 2);
        final ReminderSend hers = row(tripId, "ann");
        assertEquals(hers.getPersonName(), "Deleted Account");
        assertEquals(hers.getToEmail(), "");
        final ReminderSend his = row(tripId, "bob");
        assertEquals(his.getPersonName(), "bob", "Bob is still Bob");
        assertEquals(his.getToEmail(), "dad@example.com", "Her address is gone; his other manager's stays");
        assertEquals(row(tripId, "cat").getToEmail(), "cat@example.com");
        assertEquals(row(tripId, "joann").getToEmail(), "joann@example.com", "A whole address, never a substring");
        assertFalse(DAO.getInstance().claimReminderSend(ann), "The row still stands: the reminder is not resent");
        assertEquals(DAO.getInstance().scrubReminderSends(tripId, null, null, "Deleted Account"), 0);
        assertEquals(DAO.getInstance().scrubReminderSends(tripId, null, " ", "Deleted Account"), 0);
    }

    private static ReminderSend row(final String tripId, final String personId) {
        return DAO.getInstance().getReminderSends(tripId).stream()
                .filter(s -> s.getPersonId().getValue().equals(personId)).findFirst().orElseThrow();
    }

    @Test
    public void deletingATripRemovesItsPlanAndItsSends() throws IOException {
        final TripReminderPlan plan = plan();
        assertTrue(DAO.getInstance().saveReminderPlan(plan));
        assertTrue(DAO.getInstance().claimReminderSend(send(plan.getTripId(), "ann")));
        assertTrue(DAO.getInstance().deleteRemindersForTrip(plan.getTripId()));
        assertTrue(DAO.getInstance().getReminderPlan(plan.getTripId()).isEmpty());
        assertTrue(DAO.getInstance().getReminderSends(plan.getTripId()).isEmpty());
        assertTrue(DAO.getInstance().deleteRemindersForTrip(plan.getTripId()), "Deleting twice is idempotent");
    }
}
