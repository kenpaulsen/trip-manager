package org.paulsens.trip.migrate;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.testng.Assert;
import org.testng.annotations.Test;

/** Reads side by side: the answers keep their order, the bound holds, and one failure fails the lot. */
public class ParallelReadsTest {

    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger most = new AtomicInteger();

    @Test
    public void theAnswersKeepTheItemsOrderAndTheBoundHolds() {
        final List<Integer> items = IntStream.range(0, 40).boxed().toList();
        final List<Integer> doubled = ParallelReads.map(items, 4, this::slowlyDoubled);
        Assert.assertEquals(doubled, items.stream().map(i -> i * 2).toList());
        Assert.assertTrue(most.get() > 1, "they ran side by side: " + most.get());
        Assert.assertTrue(most.get() <= 4, "never more than the bound at once: " + most.get());
        Assert.assertEquals(ParallelReads.map(List.<Integer>of(), 4, this::slowlyDoubled), List.of());
    }

    /** A read that answers nothing is an answer; a read that fails must never become one. */
    @Test
    public void oneFailureFailsTheWholeCallWithItsOwnException() {
        Assert.assertEquals(ParallelReads.map(List.of(1, 2), 2, ParallelReadsTest::nothing).size(), 2);
        final IllegalArgumentException thrown = Assert.expectThrows(IllegalArgumentException.class,
                () -> ParallelReads.map(List.of(1, 2, 3, 4, 5), 2, ParallelReadsTest::failsOnThree));
        Assert.assertEquals(thrown.getMessage(), "the store did not answer for 3");
    }

    /** The scans ask for every organization's trips, which only a run bound to the system actor is handed. */
    @Test
    public void theCallersRequestContextIsInherited() {
        final RequestContext system = RequestContext.of(new AuditActor("a migration", AuditActor.SYSTEM_ID));
        final List<String> seen = ScopedValue.where(RequestContext.SCOPE, system)
                .call(() -> ParallelReads.map(List.of(1, 2, 3), 3, ParallelReadsTest::actorId));
        Assert.assertEquals(seen, List.of(AuditActor.SYSTEM_ID, AuditActor.SYSTEM_ID, AuditActor.SYSTEM_ID));
    }

    /**
     * A caller that is interrupted while it waits gets an exception, never half a list, and stays interrupted
     * for whoever interrupted it.
     */
    @Test
    public void anInterruptedCallerFailsAndStaysInterrupted() {
        Thread.currentThread().interrupt();
        try {
            final IllegalStateException thrown = Assert.expectThrows(IllegalStateException.class,
                    () -> ParallelReads.map(List.of(1, 2, 3), 3, ParallelReadsTest::slow));
            Assert.assertEquals(thrown.getMessage(), "Interrupted while reading");
            Assert.assertTrue(thrown.getCause() instanceof InterruptedException, String.valueOf(thrown.getCause()));
            Assert.assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is not swallowed");
        } finally {
            // Cleared whatever happened above: the next test runs on this thread.
            Thread.interrupted();
        }
    }

    /** A failure that is no runtime exception (an error while a class loads) is wrapped, with itself as cause. */
    @Test
    public void aFailureThatIsNoRuntimeExceptionIsWrapped() {
        final IllegalStateException thrown = Assert.expectThrows(IllegalStateException.class,
                () -> ParallelReads.map(List.of(1, 2), 2, ParallelReadsTest::breaks));
        Assert.assertEquals(thrown.getMessage(), "A read failed");
        Assert.assertTrue(thrown.getCause() instanceof LinkageError, String.valueOf(thrown.getCause()));
        Assert.assertEquals(thrown.getCause().getMessage(), "a class did not load");
    }

    private static Integer slow(final Integer item) {
        try {
            Thread.sleep(2_000);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
        return item;
    }

    private static Integer breaks(final Integer item) {
        throw new LinkageError("a class did not load");
    }

    private Integer slowlyDoubled(final Integer item) {
        most.accumulateAndGet(running.incrementAndGet(), Math::max);
        try {
            Thread.sleep(5);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        } finally {
            running.decrementAndGet();
        }
        return item * 2;
    }

    private static Object nothing(final Integer item) {
        return null;
    }

    private static Integer failsOnThree(final Integer item) {
        if (item == 3) {
            throw new IllegalArgumentException("the store did not answer for 3");
        }
        return item;
    }

    private static String actorId(final Integer item) {
        return RequestContext.SCOPE.get().actor().id();
    }
}
