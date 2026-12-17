package org.paulsens.trip.media;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.paulsens.trip.i18n.Text;

/**
 * Bounds the memory that decoded images hold AT ONCE across the whole process.
 *
 * <p>The upload byte cap does not bound decoded size: deflate shrinks a single-color 10000x10000 16-bit RGBA
 * PNG to under a megabyte, and it decodes to 800 MB. One such image is refused by {@link #MAX_DECODED_BYTES};
 * but several ordinary large photos at once (three phone panoramas, each a few hundred megabytes of raster plus
 * the oriented and scaled working copies) add up the same way, on the deliberately single task whose whole heap
 * is about 3 GB. So every image operation reserves its estimated working memory from one shared budget before
 * it decodes and returns it when its result is encoded. Small photos run side by side; a huge one runs alone;
 * work that cannot get its share within {@link #WAIT_SECONDS} is refused with "busy" instead of pushing the
 * heap over, which would fail unrelated requests on every other thread.
 */
final class DecodeBudget {
    /** What all concurrent image work may hold, in megabytes: about a third of the production heap. */
    static final int TOTAL_MB = 1024;

    /**
     * The most one decoded image may occupy. 100 megapixels of 8-bit RGB (300 MB) still fits; 100 megapixels
     * of 16-bit RGBA (800 MB) does not. With {@link #WORKING_COPIES} a single image at this cap takes nearly
     * the whole budget, which is the point: it runs by itself.
     */
    static final long MAX_DECODED_BYTES = 320L * 1024 * 1024;

    /** The decoded raster, its oriented or cropped copy, and the scaled copy being encoded. */
    static final int WORKING_COPIES = 3;

    static final long WAIT_SECONDS = 20;

    private static final long MB = 1024L * 1024L;
    private static final DecodeBudget SHARED = new DecodeBudget(TOTAL_MB, WAIT_SECONDS);
    /** Bound while this thread holds a reservation: a nested entry point shares it instead of asking twice. */
    private static final ScopedValue<Boolean> HOLDING = ScopedValue.newInstance();

    private final int totalMb;
    private final long waitSeconds;
    private final Duration workWait;
    private final Semaphore permits;

    DecodeBudget(final int totalMb, final long waitSeconds) {
        this(totalMb, waitSeconds, Duration.ofSeconds(ImageWork.WAIT_SECONDS));
    }

    /** With how long a caller waits for its work to finish ({@link ImageWork}'s wait): a test's, short. */
    DecodeBudget(final int totalMb, final long waitSeconds, final Duration workWait) {
        this.totalMb = totalMb;
        this.waitSeconds = waitSeconds;
        this.workWait = workWait;
        // Fair: a large image waiting for most of the budget is not starved by a stream of small ones.
        this.permits = new Semaphore(totalMb, true);
    }

    static DecodeBudget shared() {
        return SHARED;
    }

    /**
     * Runs {@code work} on an {@link ImageWork} thread, holding a reservation for an image that decodes to
     * {@code decodedBytes}. The reservation is waited for HERE, on the caller's (virtual) thread, and only then is
     * the work handed over, so a queue of large photos never parks the two image threads. A nested call (already
     * holding, so already on an image thread) shares the reservation and runs inline.
     *
     * <p>The reservation is returned when the work STOPS, not when the caller stops waiting. A caller told "busy"
     * by {@link ImageWork} leaves behind a codec that an interrupt cannot stop (libheif under JNI, ImageIO), and
     * that codec still holds its rasters: returning the permits then would let the next large photo decode beside
     * it, over the budget. So the task returns them in its own {@code finally}; the caller returns them only when
     * the task never started, and then the task, if a worker reaches it later, does nothing.
     *
     * @throws PhotoRejectedException when the budget stays taken for {@link #WAIT_SECONDS}.
     */
    <T> T run(final long decodedBytes, final Supplier<T> work) {
        if (HOLDING.isBound()) {
            return work.get();
        }
        final Reservation reservation = reserve(costMb(decodedBytes));
        try {
            return ImageWork.call(() -> reservation.holding(work), workWait);
        } finally {
            reservation.returnIfNeverStarted();
        }
    }

    /** Waits for {@code cost} megabytes, refusing as busy, and answers who returns them. */
    Reservation reserve(final int cost) {
        acquire(cost);
        return new Reservation(cost);
    }

    /**
     * One acquired reservation and who returns it. Exactly one of the task and its caller claims it: the task
     * when it starts (and returns it when it ends), the caller when it gave up before the task started.
     */
    final class Reservation {
        private final int cost;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Reservation(final int cost) {
            this.cost = cost;
        }

        /** {@code work} with the reservation marked held, on the thread that runs it; skipped if abandoned. */
        <T> T holding(final Supplier<T> work) {
            if (!claimed.compareAndSet(false, true)) {
                throw new IllegalStateException("Image work abandoned before it started");
            }
            try {
                return ScopedValue.where(HOLDING, Boolean.TRUE).call(work::get);
            } finally {
                permits.release(cost);
            }
        }

        void returnIfNeverStarted() {
            if (claimed.compareAndSet(false, true)) {
                permits.release(cost);
            }
        }
    }

    /** The megabytes to reserve: every working copy, at least one, never more than the whole budget. */
    int costMb(final long decodedBytes) {
        final long mb = (Math.max(0L, decodedBytes) * WORKING_COPIES + MB - 1) / MB;
        return (int) Math.max(1L, Math.min(totalMb, mb));
    }

    int availableMb() {
        return permits.availablePermits();
    }

    private void acquire(final int cost) {
        try {
            if (permits.tryAcquire(cost, waitSeconds, TimeUnit.SECONDS)) {
                return;
            }
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        throw new PhotoRejectedException(Text.get("server.photos.busy"));
    }
}
