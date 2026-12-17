package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import lombok.Builder;
import lombok.Value;
import lombok.With;

/**
 * One person's "Stop these emails" for one organization's outreach: a row of the organization's partition in
 * {@code trip_reminders}, SK {@link #sortKey}. Written (not stopped) with a random {@link #code} just before the
 * first outreach mail goes out, so the mail's link can carry the code; the stop page sets {@link #stopped} when the
 * code matches. A random code needs no signing key, and a row holds nothing but an id, so it outlives nothing
 * private. Trip messages and account mail never read it: it stops the organization's outreach only.
 */
@Value
@With
public class OutreachStop implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** Every stop row's sort key starts with this. */
    public static final String SORT_PREFIX = "STOP#";

    String orgId;
    Person.Id personId;
    String code;
    boolean stopped;
    Instant at;

    @Builder(toBuilder = true)
    @JsonCreator
    public OutreachStop(
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("personId") final Person.Id personId,
            @JsonProperty("code") final String code,
            @JsonProperty("stopped") final boolean stopped,
            @JsonProperty("at") final Instant at) {
        this.orgId = orgId;
        this.personId = personId;
        this.code = code;
        this.stopped = stopped;
        this.at = at;
    }

    public OutreachStop() {
        this(null, null, null, false, null);
    }

    /** The row's sort key: one per person in the organization's partition. */
    public static String sortKey(final Person.Id personId) {
        return SORT_PREFIX + personId.getValue();
    }
}
