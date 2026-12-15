package org.paulsens.trip.schedule;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertThrows;

/** The handler registry, and the one spelling of "every day at this hour". */
public class JobHandlersTest {

    private record Plain(String type) implements JobHandler {
        @Override
        public JobResult run(final Job job) {
            return JobResult.done();
        }
    }

    private record Daily(String type) implements RecurringJobHandler {
        @Override
        public JobResult run(final Job job) {
            return JobResult.done();
        }

        @Override
        public Instant nextRun(final Instant after) {
            return after.plus(Duration.ofDays(1));
        }

        @Override
        public Duration startWithin() {
            return Duration.ofHours(1);
        }
    }

    @Test
    public void aHandlerIsFoundByItsTypeAndAnUnknownTypeIsNotAnError() {
        final Plain plain = new Plain("b.plain");
        final Daily daily = new Daily("a.daily");
        final JobHandlers handlers = new JobHandlers().register(plain).register(daily);

        assertSame(handlers.find("b.plain").orElseThrow(), plain);
        assertEquals(handlers.find("c.newer"), Optional.empty(), "A newer release's job, during a rolling deploy");
        assertEquals(handlers.find(null), Optional.empty());
        assertEquals(handlers.recurring(), List.of(daily));
        assertEquals(handlers.types(), List.of("a.daily", "b.plain"));
    }

    @Test
    public void twoHandlersCannotShareAType() {
        final JobHandlers handlers = new JobHandlers().register(new Plain("same"));
        assertThrows(IllegalStateException.class, () -> handlers.register(new Daily("same")));
    }

    @Test
    public void theNextDailyTimeIsAlwaysStrictlyAhead() {
        final ZoneId pacific = ZoneId.of("America/Los_Angeles");
        final Instant eight = Instant.parse("2027-03-03T16:00:00Z");
        final Instant nine = Instant.parse("2027-03-03T17:00:00Z");
        assertEquals(DailyTime.nextAfter(eight, pacific, 9), nine);
        // Exactly on the hour: tomorrow, not now and again a millisecond later.
        assertEquals(DailyTime.nextAfter(nine, pacific, 9), nine.plus(Duration.ofDays(1)));
        assertEquals(DailyTime.nextAfter(nine.plusSeconds(30), pacific, 9), nine.plus(Duration.ofDays(1)));
        // Across the spring clock change the wall time holds, so the gap is 23 hours.
        final Instant beforeChange = Instant.parse("2027-03-13T17:00:00Z");
        assertEquals(DailyTime.nextAfter(beforeChange, pacific, 9), beforeChange.plus(Duration.ofHours(23)));
    }
}
