package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import lombok.Builder;
import lombok.Value;
import lombok.With;
import org.paulsens.trip.security.Digests;

/**
 * An organization's "Can we help you?" email (medjugorje#125): mailed once to a person who joined the organization
 * and, a number of days later, still holds no registration on any of its trips. ONE per organization, in the
 * organization's partition of {@code trip_reminders} (PK {@link TripReminderPlan#orgKey}, SK {@link #SORT_KEY}),
 * saved by a versioned conditional put. See {@code docs/reminders.md}, "Organization messages".
 *
 * <p>It keeps the trip messages' rule: nothing goes out that an organization admin did not approve as it stands.
 * The approval hash covers the wait and the wording, so any edit stops the send by itself. It reaches only people
 * who join AFTER the approval (owner, 2026-12-16): approving never mails a backlog of old members.
 */
@Value
@With
public class OrgOutreach implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** The item's sort key in the organization's partition. */
    public static final String SORT_KEY = "OUTREACH";
    /**
     * The reminder id its ledger rows carry. Fixed, not per message, so "once per person per organization" holds
     * even after the message is deleted and written again.
     */
    public static final String LEDGER_ID = "outreach";
    public static final int DEFAULT_DAYS = 7;
    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 90;

    String orgId;
    int daysAfterJoining;
    String subject;
    String body;
    TripReminder.Status status;
    Person.Id approvedBy;
    Instant approvedAt;
    String approvedHash;
    long version;

    @Builder(toBuilder = true)
    @JsonCreator
    public OrgOutreach(
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("daysAfterJoining") final int daysAfterJoining,
            @JsonProperty("subject") final String subject,
            @JsonProperty("body") final String body,
            @JsonProperty("status") final TripReminder.Status status,
            @JsonProperty("approvedBy") final Person.Id approvedBy,
            @JsonProperty("approvedAt") final Instant approvedAt,
            @JsonProperty("approvedHash") final String approvedHash,
            @JsonProperty("version") final long version) {
        this.orgId = orgId;
        this.daysAfterJoining = Math.clamp(daysAfterJoining, MIN_DAYS, MAX_DAYS);
        this.subject = (subject == null) ? "" : subject;
        this.body = (body == null) ? "" : body;
        this.status = (status == null) ? TripReminder.Status.DRAFT : status;
        this.approvedBy = approvedBy;
        this.approvedAt = approvedAt;
        this.approvedHash = approvedHash;
        this.version = version;
    }

    public OrgOutreach() {
        this(null, DEFAULT_DAYS, null, null, null, null, null, null, 0L);
    }

    /** The hash an approval of this exact message carries: the wait and the wording, never the name of who saw it. */
    public String approvalHash() {
        // Lengths are hashed with the text so no two field splits of the same characters collide.
        final StringBuilder all = new StringBuilder();
        for (final String part : new String[] {Integer.toString(daysAfterJoining), subject, body}) {
            all.append(part.length()).append(':').append(part).append('|');
        }
        return Digests.sha256Base64(all.toString());
    }

    /** Whether an admin approved exactly what would go out now. THE send gate. */
    @JsonIgnore
    public boolean isApproved() {
        return status == TripReminder.Status.APPROVED && approvedAt != null
                && Digests.matches(approvedHash, approvalHash());
    }

    /** Approved once, but the wait or the wording is no longer what was approved. */
    @JsonIgnore
    public boolean isApprovalStale() {
        return status == TripReminder.Status.APPROVED && !isApproved();
    }

    /** This message approved as it stands. */
    public OrgOutreach approved(final Person.Id by, final Instant at) {
        return toBuilder().status(TripReminder.Status.APPROVED).approvedBy(by).approvedAt(at)
                .approvedHash(approvalHash()).build();
    }

    /** This message with any approval withdrawn. */
    public OrgOutreach asDraft() {
        return toBuilder().status(TripReminder.Status.DRAFT).approvedBy(null).approvedAt(null).approvedHash(null)
                .build();
    }
}
