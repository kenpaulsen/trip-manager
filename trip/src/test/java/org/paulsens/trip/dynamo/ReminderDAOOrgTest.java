package org.paulsens.trip.dynamo;

import java.io.IOException;
import java.util.UUID;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripReminderPlan;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/** An organization's partition of {@code trip_reminders}: its outreach email and its stop rows. */
public class ReminderDAOOrgTest {
    private final DAO dao = DAO.getInstance();

    @Test
    public void theOutreachEmailIsAVersionedRow() throws IOException {
        final String orgId = UUID.randomUUID().toString();
        assertTrue(dao.getOrgOutreach(orgId).isEmpty());
        assertTrue(dao.getOrgOutreach(null).isEmpty());
        assertTrue(dao.getOrgOutreach(" ").isEmpty());
        final OrgOutreach first = OrgOutreach.builder().orgId(orgId).subject("s").body("b").build();
        assertTrue(dao.saveOrgOutreach(first));
        final OrgOutreach stored = dao.getOrgOutreach(orgId).orElseThrow();
        assertEquals(stored.getVersion(), 1L);
        assertFalse(dao.saveOrgOutreach(first), "The version it was read with is gone");
        assertTrue(dao.saveOrgOutreach(stored.withSubject("t")));
        assertEquals(dao.getOrgOutreach(orgId).orElseThrow().getSubject(), "t");
        assertTrue(dao.getReminderSends(TripReminderPlan.orgKey(orgId)).isEmpty(), "Its row is not a send");
        assertTrue(dao.getOutreachStops(orgId).isEmpty(), "Nor a stop row");
    }

    @Test
    public void stopRowsAreWrittenOnceReadAndDeleted() throws IOException {
        final String orgId = UUID.randomUUID().toString();
        final Person.Id who = Person.Id.newInstance();
        assertTrue(dao.getOutreachStop(orgId, null).isEmpty());
        assertTrue(dao.getOutreachStop(null, who).isEmpty());
        assertTrue(dao.getOutreachStop("", who).isEmpty());
        assertTrue(dao.getOutreachStops(null).isEmpty());
        assertTrue(dao.getOutreachStops(" ").isEmpty());
        assertTrue(dao.createOutreachStop(OutreachStop.builder().orgId(orgId).personId(who).code("a").build()));
        assertFalse(dao.createOutreachStop(OutreachStop.builder().orgId(orgId).personId(who).code("b").build()));
        assertEquals(dao.getOutreachStop(orgId, who).orElseThrow().getCode(), "a");
        assertEquals(dao.getOutreachStops(orgId).size(), 1);
        assertTrue(dao.deleteOutreachStop(orgId, who));
        assertTrue(dao.getOutreachStop(orgId, who).isEmpty());
    }
}
