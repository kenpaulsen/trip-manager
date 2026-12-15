package org.paulsens.trip.dynamo;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.schedule.Job;
import org.paulsens.trip.schedule.JobStatus;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The {@code scheduled_jobs} table against a store of this test's own, so "everything that is due" is exactly
 * what the test wrote: the versioned put that is the claim, the sparse due index, and the owner index.
 */
public class JobDAOTest {
    private static final Instant T0 = Instant.parse("2030-04-01T09:00:00Z");

    private InMemoryPersistence store;
    private JobDAO dao;

    @BeforeMethod
    public void setUp() {
        store = new InMemoryPersistence();
        dao = new JobDAO(DAO.getInstance().getMapper(), store);
    }

    private static Job job(final String id, final Instant dueAt) {
        return Job.builder().jobId(id).type("test.type").owner("trip:t1").runAt(dueAt).dueAt(dueAt)
                .notAfter(dueAt.plus(Duration.ofHours(2))).payload(Map.of("k", "v")).build();
    }

    private Map<String, AttributeValue> row(final String id) {
        return store.getItem(b -> b.tableName(JobDAO.JOBS_TABLE)
                .key(Map.of(JobDAO.JOB_ID, AttributeValue.builder().s(id).build()))).item();
    }

    private List<String> dueIds(final Instant before) {
        return dao.due(before).stream().map(Job::getJobId).toList();
    }

    @Test
    public void aJobIsCreatedOnceAndReadBackWhole() {
        final Job saved = dao.save(job("a", T0)).orElseThrow();
        assertEquals(saved.getVersion(), 1L);
        assertEquals(dao.get("a").orElseThrow(), saved);

        assertTrue(dao.save(job("a", T0.plusSeconds(60))).isEmpty(), "The id is taken");
        assertEquals(dao.get("a").orElseThrow(), saved, "And the first job stands");
        assertEquals(store.getRejectionCount(), 1);
        assertTrue(dao.get("nope").isEmpty());
        assertTrue(dao.get(" ").isEmpty());
        assertTrue(dao.get(null).isEmpty());
    }

    @Test
    public void onlyTheHolderOfTheCurrentVersionMayChangeAJob() {
        final Job read = dao.save(job("a", T0)).orElseThrow();

        // Two tasks read the same due row and both try to take it.
        final Job winner = dao.save(read.claimed(T0.plusSeconds(900))).orElseThrow();
        assertTrue(dao.save(read.claimed(T0.plusSeconds(901))).isEmpty(), "The claim is the versioned put");

        assertEquals(winner.getVersion(), 2L);
        assertEquals(dao.get("a").orElseThrow(), winner);
    }

    @Test
    public void dueMeansWaitingWithItsTimeComeOrRunningOnALeaseThatEnded() {
        dao.save(job("early", T0.minusSeconds(60)));
        dao.save(job("now", T0));
        dao.save(job("later", T0.plusSeconds(60)));
        final Job leased = dao.save(job("leased", T0.minusSeconds(120))).orElseThrow();
        dao.save(leased.claimed(T0.plusSeconds(600)));
        final Job dead = dao.save(job("dead", T0.minusSeconds(3600))).orElseThrow();
        dao.save(dead.claimed(T0.minusSeconds(30)));
        final Job over = dao.save(job("over", T0.minusSeconds(90))).orElseThrow();
        dao.save(over.finished(JobStatus.DONE, null, T0.plus(Duration.ofDays(30))));

        assertEquals(dueIds(T0.plusMillis(1)), List.of("early", "dead", "now"),
                "By when each is due, earliest first: a leased job is out, a dead runner's is back, a finished "
                        + "one is gone");
        assertEquals(dueIds(T0), List.of("early", "dead"), "Strictly before");
    }

    @Test
    public void theIndexAttributesFollowTheJobsState() {
        final Job waiting = dao.save(job("a", T0)).orElseThrow();
        assertEquals(row("a").get(JobDAO.DUE).s(), "1");
        assertEquals(row("a").get(JobDAO.DUE_AT).s(), "2030-04-01T09:00:00.000Z");
        assertEquals(row("a").get(JobDAO.RUN_AT).s(), "2030-04-01T09:00:00.000Z");
        assertEquals(row("a").get(JobDAO.OWNER).s(), "trip:t1");
        assertNull(row("a").get(JobDAO.EXPIRES));

        final Instant keepUntil = T0.plus(Duration.ofDays(30));
        dao.save(waiting.finished(JobStatus.CANCELED, null, keepUntil));
        assertFalse(row("a").containsKey(JobDAO.DUE), "A sparse index: no attribute, no index entry");
        assertFalse(row("a").containsKey(JobDAO.DUE_AT));
        assertEquals(row("a").get(JobDAO.EXPIRES).n(), Long.toString(keepUntil.getEpochSecond()),
                "The TTL attribute is a NUMBER of epoch seconds, or DynamoDB ignores it");
    }

    @Test
    public void timesSortAsStringsSoTheirWidthIsFixed() {
        // Instant.toString would write "...09:00:00Z" and "...09:00:00.500Z", and 'Z' sorts after '.'.
        final Instant half = T0.plusMillis(500);
        assertEquals(JobDAO.sortable(T0).length(), JobDAO.sortable(half).length());
        assertTrue(JobDAO.sortable(T0).compareTo(JobDAO.sortable(half)) < 0);

        dao.save(job("whole", T0));
        dao.save(job("half", half));
        assertEquals(dueIds(T0.plusMillis(1)), List.of("whole"));
        assertEquals(dueIds(T0.plusSeconds(1)), List.of("whole", "half"));
    }

    @Test
    public void notDeployedMeansAMissingTableOrIndexOrGrantAndNothingElse() {
        assertTrue(JobDAO.isNotDeployed(ResourceNotFoundException.builder().message("no table").build()));
        assertTrue(JobDAO.isNotDeployed(DynamoDbException.builder()
                .message("The table does not have the specified index: due").build()));
        assertTrue(JobDAO.isNotDeployed(DynamoDbException.builder().message("not authorized")
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException").build()).build()));
        assertFalse(JobDAO.isNotDeployed(DynamoDbException.builder().message("slow down")
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("ThrottlingException").build()).build()));
        assertFalse(JobDAO.isNotDeployed(DynamoDbException.builder().message("no details").build()));
        assertFalse(JobDAO.isNotDeployed(new IllegalStateException("something else")));
    }

    @Test
    public void anOwnersJobsAreReadThroughItsIndex() {
        dao.save(job("mine", T0));
        final Job done = dao.save(job("mine-done", T0.plusSeconds(60))).orElseThrow();
        dao.save(done.finished(JobStatus.DONE, null, T0));
        dao.save(job("theirs", T0).toBuilder().owner("trip:t2").build());

        assertEquals(dao.ownedBy("trip:t1").stream().map(Job::getJobId).toList(), List.of("mine", "mine-done"),
                "Every status, by runAt");
        assertEquals(dao.ownedBy("trip:none"), List.of());
        assertEquals(dao.ownedBy(""), List.of());
        assertEquals(dao.ownedBy(null), List.of());
    }
}
