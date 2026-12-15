package org.paulsens.trip.schedule;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.dynamo.DAO;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/** The job row's own rules, and the small types around it. */
public class JobTest {
    private static final Instant T0 = Instant.parse("2030-03-01T09:00:00Z");

    private static Job job() {
        return Job.builder().jobId("j1").type("test.type").owner(Job.SITE_OWNER).runAt(T0).dueAt(T0)
                .notAfter(T0.plus(Duration.ofHours(2))).build();
    }

    @Test
    public void aNewJobWaitsWithAnEmptyPayload() {
        final Job job = job();
        assertEquals(job.getStatus(), JobStatus.PENDING);
        assertEquals(job.getPayload(), Map.of());
        assertEquals(job.startWindow(), Duration.ofHours(2));
    }

    @Test
    public void thePayloadIsCopiedSoALaterChangeCannotReachTheJob() {
        final Map<String, String> payload = new HashMap<>(Map.of("tripId", "t1"));
        final Job job = job().toBuilder().payload(payload).build();
        payload.put("tripId", "t2");
        assertEquals(job.getPayload(), Map.of("tripId", "t1"));
        assertThrows(UnsupportedOperationException.class, () -> job.getPayload().put("a", "b"));
    }

    @Test
    public void aRetryMovesOnlyWhenToLookAgain() {
        final Job claimed = job().claimed(T0.plusSeconds(900));
        assertEquals(claimed.getStatus(), JobStatus.RUNNING);
        assertEquals(claimed.getAttempts(), 1);
        assertEquals(claimed.getDueAt(), T0.plusSeconds(900), "While it runs, dueAt is the end of the lease");

        final Job waiting = claimed.retryAt(T0.plusSeconds(300), "x".repeat(Job.MAX_ERROR_LENGTH + 50));
        assertEquals(waiting.getStatus(), JobStatus.PENDING);
        assertEquals(waiting.getRunAt(), T0);
        assertEquals(waiting.getNotAfter(), T0.plus(Duration.ofHours(2)));
        assertEquals(waiting.getAttempts(), 1);
        assertEquals(waiting.getLastError().length(), Job.MAX_ERROR_LENGTH, "A long reason is cut, not stored whole");
    }

    @Test
    public void aRearmedJobIsANewOccurrenceAndAFinishedOneLeavesTheIndex() {
        final Instant next = T0.plus(Duration.ofDays(1));
        final Job rearmed = job().claimed(T0.plusSeconds(900)).rearmed(next, Duration.ofHours(1), null);
        assertEquals(rearmed.getRunAt(), next);
        assertEquals(rearmed.getDueAt(), next);
        assertEquals(rearmed.getNotAfter(), next.plus(Duration.ofHours(1)));
        assertEquals(rearmed.getAttempts(), 0);
        assertNull(rearmed.getLastError());

        final Job finished = job().finished(JobStatus.SKIPPED, "too late", T0.plusSeconds(60));
        assertNull(finished.getDueAt());
        assertEquals(finished.getExpires(), Long.valueOf(T0.plusSeconds(60).getEpochSecond()));
        assertEquals(finished.getLastError(), "too late");
    }

    @Test
    public void aJobRoundTripsThroughTheStoresJson() throws IOException {
        final ObjectMapper mapper = DAO.getInstance().getMapper();
        final Job job = job().toBuilder().payload(Map.of("a", "b")).orgId("org-1").recurring(true).attempts(2)
                .lastError("why").expires(123L).version(4L).build();
        assertEquals(mapper.readValue(mapper.writeValueAsString(job), Job.class), job);
        // A row written before a field existed still reads.
        final Job sparse = mapper.readValue("{\"jobId\":\"j\",\"type\":\"t\"}", Job.class);
        assertEquals(sparse.getStatus(), JobStatus.PENDING);
        assertEquals(sparse.getPayload(), Map.of());
    }

    @Test
    public void onlyWaitingAndRunningJobsCanBeTaken() {
        assertTrue(JobStatus.PENDING.isClaimable());
        assertTrue(JobStatus.RUNNING.isClaimable());
        assertEquals(List.of(JobStatus.values()).stream().filter(JobStatus::isClaimable).count(), 2L);
    }

    @Test
    public void theFourResults() {
        assertEquals(JobResult.done().kind(), JobResult.Kind.DONE);
        assertEquals(JobResult.retry("r").reason(), "r");
        assertEquals(JobResult.retry("r").kind(), JobResult.Kind.RETRY);
        assertEquals(JobResult.failed("f").kind(), JobResult.Kind.FAILED);
        assertEquals(JobResult.againAt(T0).at(), T0);
        assertThrows(NullPointerException.class, () -> JobResult.againAt(null));
    }
}
