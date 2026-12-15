package org.paulsens.trip.schedule;

import java.time.Duration;
import java.time.Instant;

/**
 * A handler whose work comes round again (once a day, every 15 minutes). It keeps ONE job row for good
 * ({@link Scheduler#ensureRecurring}), and when an occurrence ends, however it ends, the scheduler asks the
 * handler when the next one is. The handler owns that answer because the settings behind it (an hour, a time
 * zone) are the handler's, not the scheduler's.
 */
public interface RecurringJobHandler extends JobHandler {
    /** When the first occurrence strictly after {@code after} is due. */
    Instant nextRun(Instant after);

    /** How long after its time an occurrence may still start. Later than that it is skipped, never run late. */
    Duration startWithin();
}
