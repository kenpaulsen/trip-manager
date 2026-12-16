package org.paulsens.trip.reminder;

import java.util.Map;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobHandler;
import org.paulsens.trip.schedule.JobResult;

/**
 * One person's copy of a "when someone does something" message whose wait is over: a job of the generic
 * scheduler ({@code docs/scheduler.md}), scheduled by {@link TripTriggers} when the action happened. Delivery is
 * at-least-once, so "once" is the send ledger's (a second run of the same job finds the claim and sends nothing),
 * and everything is re-checked when it runs: the message may have been edited, the person may have left.
 */
public final class TriggeredSend implements JobHandler {
    /** Stored in the job row, so never renamed. */
    public static final String TYPE = "reminder.triggered";

    private final TripTriggers triggers;

    private TriggeredSend(final TripTriggers triggers) {
        this.triggers = triggers;
    }

    /** The handler the application registers. */
    public static TriggeredSend create() {
        return new TriggeredSend(TripTriggers.live());
    }

    /** Test seam. */
    static TriggeredSend forTest(final TripTriggers triggers) {
        return new TriggeredSend(triggers);
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** A send that cannot be made is recorded by the ledger; only an exception (a read that failed) retries. */
    @Override
    public JobResult run(final Job job) {
        final Map<String, String> payload = job.getPayload();
        triggers.sendWaiting(payload.get(TripTriggers.TRIP_ID), payload.get(TripTriggers.REMINDER_ID),
                payload.get(TripTriggers.PERSON_ID), payload.get(TripTriggers.ACTION));
        return JobResult.done();
    }
}
