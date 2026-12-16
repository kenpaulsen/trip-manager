package org.paulsens.trip.dynamo;

import java.time.Instant;
import org.paulsens.trip.cache.InMemoryCacheClient;
import org.paulsens.trip.model.MailProblem;
import org.testng.Assert;
import org.testng.annotations.Test;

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
}
