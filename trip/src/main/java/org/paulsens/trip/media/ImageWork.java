package org.paulsens.trip.media;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Text;

/**
 * Where image decoding and encoding run: {@link #THREADS} platform threads of their own, never a request's virtual
 * thread ({@code threading.md}: native or long CPU-bound work never runs there).
 *
 * <p>Why. A virtual thread keeps its carrier until it blocks, and the HEIC decode is libheif under JNI, which
 * pins it outright; the JPEG and PNG codecs are long CPU runs that never block. The production container has one
 * vCPU, so it may have ONE carrier: a group posting photos at once froze every other request, chat polls
 * included, for the length of the whole batch (measured 2026-12-17 with one carrier: a 5 ms probe waited 1.6 s
 * while ten phone photos processed). On platform threads the operating system time-slices the work against the
 * carriers, so the rest of the site keeps answering while photos process.
 *
 * <p>The request still waits for its own result ({@link Future#get} with a bound, never a
 * {@code CompletableFuture}, which {@code ArchitectureTest} bans), so callers see no change: the same answer, the
 * same {@link PhotoRejectedException}. Memory stays bounded by {@link DecodeBudget}, whose permits the REQUEST
 * thread waits for before it hands the work over, so a queue of large photos waits on virtual threads, not on
 * these two. Work submitted from a worker (a nested entry point, {@code processProfile} calling
 * {@code processSquare}) runs inline: resubmitting it would wait on its own pool.
 */
final class ImageWork {
    /** Two: one large photo cannot hold up every other upload, and on one vCPU more would only share one core. */
    static final int THREADS = 2;
    /** The most a request waits for a worker and its result together before it is told the server is busy. */
    static final long WAIT_SECONDS = 60;

    /** Bound inside every task, so a nested entry point knows it is already on a worker. */
    private static final ScopedValue<Boolean> ON_WORKER = ScopedValue.newInstance();
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(THREADS,
            Thread.ofPlatform().name("trip-image-", 1).daemon(true).factory());

    private ImageWork() {
    }

    /** Whether this thread is one of the workers. */
    static boolean onWorker() {
        return ON_WORKER.isBound();
    }

    /**
     * Runs {@code work} on a worker and waits for it; inline when already on one. The caller's request context
     * (its language, for the rejection messages) goes along.
     *
     * @throws PhotoRejectedException what the work threw, or "busy" when the wait ran out or was interrupted.
     */
    static <T> T call(final Supplier<T> work) {
        return call(work, Duration.ofSeconds(WAIT_SECONDS));
    }

    /** {@link #call(Supplier)} with the wait given: a test's, short. */
    static <T> T call(final Supplier<T> work, final Duration wait) {
        if (onWorker()) {
            return work.get();
        }
        final RequestContext context = RequestContext.SCOPE.isBound() ? RequestContext.SCOPE.get() : null;
        final Future<T> result = WORKERS.submit(() -> runOnWorker(context, work));
        try {
            return result.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final ExecutionException ex) {
            throw unwrapped(ex.getCause());
        } catch (final TimeoutException ex) {
            result.cancel(true);
            throw busy(ex);
        } catch (final InterruptedException ex) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw busy(ex);
        }
    }

    private static <T> T runOnWorker(final RequestContext context, final Supplier<T> work) {
        final ScopedValue.Carrier carrier = (context == null) ? ScopedValue.where(ON_WORKER, Boolean.TRUE)
                : ScopedValue.where(ON_WORKER, Boolean.TRUE).where(RequestContext.SCOPE, context);
        return carrier.call(work::get);
    }

    /** What the work threw, as it threw it: a rejection stays a rejection, an error stays an error. */
    private static RuntimeException unwrapped(final Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException("Image work failed", cause);
    }

    private static PhotoRejectedException busy(final Exception cause) {
        return new PhotoRejectedException(Text.get("server.photos.busy"), cause);
    }
}
