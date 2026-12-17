package org.paulsens.trip.web;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The startup warm-up ({@link CacheWarmUp}): a deployment fills its whole-table caches in the background, as the
 * system, and nothing it does can fail startup.
 */
public class CacheWarmUpTest {

    @Test
    public void aFailingReadIsLoggedAndTheRestStillWarm() {
        final int warmed = CacheWarmUp.warm(List.of(
                new CacheWarmUp.Read("broken", CacheWarmUpTest::fail),
                new CacheWarmUp.Read("fine", () -> "ok")));

        Assert.assertEquals(warmed, 1, "a failure costs only its own cache, and never throws");
    }

    @Test
    public void everyProductionReadRuns() {
        DAO.getInstance();
        FakeData.addFakeData();

        Assert.assertEquals(CacheWarmUp.warm(CacheWarmUp.reads()), CacheWarmUp.reads().size());
    }

    @Test
    public void aDeploymentWarmsInTheBackgroundAsTheSystem() throws InterruptedException {
        final AtomicReference<AuditActor> actor = new AtomicReference<>();
        final Thread warming = CacheWarmUp.startUnlessLocal(false,
                List.of(new CacheWarmUp.Read("who", () -> remember(actor))));

        Assert.assertNotNull(warming);
        Assert.assertTrue(warming.join(Duration.ofSeconds(10)));
        Assert.assertNotSame(warming, Thread.currentThread());
        Assert.assertEquals(actor.get().id(), AuditActor.system().id());
    }

    @Test
    public void localModeWarmsNothing() {
        Assert.assertNull(CacheWarmUp.startUnlessLocal(true,
                List.of(new CacheWarmUp.Read("x", CacheWarmUpTest::fail))));
    }

    private static Object fail() {
        throw new IllegalStateException("cache down");
    }

    private static AuditActor remember(final AtomicReference<AuditActor> actor) {
        actor.set(RequestContext.SCOPE.get().actor());
        return actor.get();
    }
}
