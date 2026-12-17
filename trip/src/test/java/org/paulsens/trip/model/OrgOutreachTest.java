package org.paulsens.trip.model;

import java.time.Instant;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/** The outreach email's own rule: approval covers the wait and the wording, so any edit stops the send. */
public class OrgOutreachTest {
    private static final Instant AT = Instant.parse("2027-03-01T12:00:00Z");
    private static final Person.Id BY = Person.Id.from("approver");

    private static OrgOutreach email() {
        return OrgOutreach.builder().orgId("o").daysAfterJoining(7).subject("Hi").body("<p>Hello</p>").build();
    }

    @Test
    public void aNewEmailIsADraftWithTheDefaultWait() {
        final OrgOutreach blank = new OrgOutreach();
        assertEquals(blank.getDaysAfterJoining(), OrgOutreach.DEFAULT_DAYS);
        assertEquals(blank.getStatus(), TripReminder.Status.DRAFT);
        assertEquals(blank.getSubject(), "");
        assertEquals(blank.getBody(), "");
        assertFalse(blank.isApproved());
        assertFalse(blank.isApprovalStale());
    }

    @Test
    public void theWaitIsKeptInsideItsRange() {
        assertEquals(OrgOutreach.builder().daysAfterJoining(0).build().getDaysAfterJoining(), OrgOutreach.MIN_DAYS);
        assertEquals(OrgOutreach.builder().daysAfterJoining(500).build().getDaysAfterJoining(),
                OrgOutreach.MAX_DAYS);
    }

    @Test
    public void approvalHoldsUntilAnythingItCoversChanges() {
        final OrgOutreach approved = email().approved(BY, AT);
        assertTrue(approved.isApproved());
        assertEquals(approved.getApprovedBy(), BY);
        assertFalse(approved.withSubject("Hi!").isApproved());
        assertTrue(approved.withSubject("Hi!").isApprovalStale());
        assertFalse(approved.withBody("<p>Hello!</p>").isApproved());
        assertFalse(approved.toBuilder().daysAfterJoining(8).build().isApproved());
        assertTrue(approved.withVersion(9).isApproved(), "The version is not part of what was approved");
        assertFalse(approved.withApprovedAt(null).isApproved());
        final OrgOutreach draft = approved.asDraft();
        assertEquals(draft.getStatus(), TripReminder.Status.DRAFT);
        assertNull(draft.getApprovedHash());
        assertFalse(draft.isApprovalStale());
    }

    @Test
    public void noTwoSplitsOfTheSameCharactersHashAlike() {
        final OrgOutreach one = email().withSubject("ab").withBody("c");
        final OrgOutreach two = email().withSubject("a").withBody("bc");
        assertFalse(one.approvalHash().equals(two.approvalHash()));
    }

    @Test
    public void aStopRowIsKeyedByItsPerson() {
        assertEquals(OutreachStop.sortKey(Person.Id.from("p1")), "STOP#p1");
        final OutreachStop blank = new OutreachStop();
        assertFalse(blank.isStopped());
        assertNull(blank.getCode());
        assertEquals(TripReminderPlan.orgKey("o1"), "org:o1");
    }
}
