package org.paulsens.trip.dynamo;

import java.time.Instant;
import java.util.function.Consumer;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.MailProblem;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;

/** The mail problems' store and cache ({@code docs/mail-problems.md}). */
public class MailProblemDAOTest {

    @Test
    public void aProblemIsStoredReplacedListedAndRemoved() throws Exception {
        final InMemoryPersistence store = new InMemoryPersistence();
        final MailProblemDAO dao = new MailProblemDAO(DAO.getInstance().getMapper(), store, new InMemoryCacheClient());
        Assert.assertTrue(dao.getMailProblems().isEmpty());
        Assert.assertTrue(dao.saveMailProblem(new MailProblem("a@x.org", MailProblem.Kind.BOUNCE, Instant.now(),
                "General", null)));
        Assert.assertTrue(dao.saveMailProblem(new MailProblem("A@X.org", MailProblem.Kind.COMPLAINT, Instant.now(),
                "abuse", null)));
        Assert.assertEquals(dao.getMailProblem(" A@x.ORG ").orElseThrow().kind(), MailProblem.Kind.COMPLAINT,
                "the latest report wins");
        Assert.assertEquals(dao.getMailProblems().size(), 1);

        final MailProblemDAO fresh = new MailProblemDAO(DAO.getInstance().getMapper(), store,
                new InMemoryCacheClient());
        Assert.assertTrue(fresh.getMailProblem("a@x.org").isPresent(), "read from the table on a cold cache");

        dao.removeMailProblem("a@x.org");
        dao.removeMailProblem(null);
        Assert.assertTrue(dao.getMailProblem("a@x.org").isEmpty());
        Assert.assertTrue(dao.getMailProblem(null).isEmpty());
        dao.clearCache();
        Assert.assertTrue(dao.getMailProblems().isEmpty());
    }

    /**
     * On a shared (rebuilding) cache the first lookup loads the table once, and every later miss is answered by
     * the hash: a send to many working addresses must not read the table once per recipient.
     */
    @Test
    public void aMissOnALoadedHashNeverReadsTheTable() throws Exception {
        final InMemoryPersistence store = Mockito.spy(new InMemoryPersistence());
        final CacheClient shared = Mockito.mock(CacheClient.class,
                AdditionalAnswers.delegatesTo(new InMemoryCacheClient()));
        final MailProblemDAO dao = new MailProblemDAO(DAO.getInstance().getMapper(), store, shared);
        Assert.assertTrue(dao.saveMailProblem(new MailProblem("dead@x.org", MailProblem.Kind.BOUNCE, Instant.now(),
                null, null)));
        Mockito.clearInvocations(store);

        for (int i = 0; i < 25; i++) {
            Assert.assertTrue(dao.getMailProblem("fine" + i + "@x.org").isEmpty());
        }
        Assert.assertTrue(dao.getMailProblem("dead@x.org").isPresent());
        Mockito.verify(store, Mockito.never()).getItem(ArgumentMatchers.<Consumer<GetItemRequest.Builder>>any());
        Mockito.verify(store, Mockito.times(1)).scanAll(ArgumentMatchers.<Consumer<ScanRequest.Builder>>any());
    }
}
