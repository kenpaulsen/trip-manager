package org.paulsens.trip.media;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

/**
 * Image work never runs on a request's virtual thread ({@code threading.md}): on a one-carrier container a decode
 * there froze every other request for the whole batch. The request waits for the result, so it must see exactly
 * what the work answered or threw, in its own language.
 */
public class ImageWorkTest {

    @Test
    public void workCalledFromAVirtualThreadRunsOnAnImagePlatformThread() throws Exception {
        final AtomicReference<Thread> ranOn = new AtomicReference<>();
        Thread.ofVirtual().start(() -> ranOn.set(ImageWork.call(Thread::currentThread))).join();

        assertFalse(ranOn.get().isVirtual(), "the codec must not hold a carrier");
        assertTrue(ranOn.get().getName().startsWith("trip-image-"), ranOn.get().getName());
        assertTrue(ranOn.get().isDaemon(), "never keeps the JVM up");
    }

    @Test
    public void everyPhotoProcessorEntryPointRunsThere() throws Exception {
        final byte[] jpeg = jpeg(64, 48);
        final AtomicReference<ProcessedPhoto> photo = new AtomicReference<>();
        final AtomicReference<Thread> worker = new AtomicReference<>();
        Thread.ofVirtual().start(() -> photo.set(new PhotoProcessor().process(jpeg))).join();
        // The budget is the one door every entry point goes through; what it runs is what the decode runs on.
        Thread.ofVirtual().start(() -> worker.set(DecodeBudget.shared().run(1L, Thread::currentThread))).join();

        assertEquals(photo.get().width(), 64, "the request still gets the work's answer");
        assertFalse(worker.get().isVirtual());
    }

    /** The header read comes first, outside the budget: for HEIC it is libheif under JNI, so it hops too. */
    @Test
    public void theHeaderReadRunsThereBeforeTheBudget() throws Exception {
        final byte[] jpeg = jpeg(64, 48);
        final AtomicReference<Thread> readOn = new AtomicReference<>();
        final AtomicReference<String> answer = new AtomicReference<>();
        Thread.ofVirtual().start(() -> answer.set(
                PhotoProcessor.budgeted(jpeg, bytes -> recordingHeader(readOn, bytes), () -> "processed"))).join();

        assertEquals(answer.get(), "processed");
        assertFalse(readOn.get().isVirtual(), "libheif must not pin the request's carrier");
        assertTrue(readOn.get().getName().startsWith("trip-image-"), readOn.get().getName());
    }

    @Test
    public void aNestedCallRunsInlineRatherThanWaitingOnItsOwnPool() {
        final Thread[] threads = ImageWork.call(ImageWorkTest::outerAndInner);

        assertSame(threads[1], threads[0], "a worker resubmitting to two threads could wait on itself");
        assertTrue(ImageWork.call(ImageWork::onWorker));
        assertFalse(ImageWork.onWorker());
    }

    @Test
    public void aRejectionReachesTheCallerAsItWasThrown() {
        final PhotoRejectedException thrown = expectThrows(PhotoRejectedException.class,
                () -> ImageWork.call(ImageWorkTest::reject));
        assertEquals(thrown.getMessage(), "not a photo");
        assertThrows(OutOfMemoryError.class, () -> ImageWork.call(ImageWorkTest::exhaust));
    }

    @Test
    public void theCallersRequestContextGoesAlongForItsLanguage() throws Exception {
        final RequestContext request = RequestContext.of(new AuditActor("uploader@example.org", "u-1"));

        final RequestContext seen = ScopedValue.where(RequestContext.SCOPE, request)
                .call(() -> ImageWork.call(RequestContext.SCOPE::get));

        assertSame(seen, request);
        assertFalse(ImageWork.call(RequestContext.SCOPE::isBound), "an unbound caller binds nothing");
    }

    @Test
    public void aWaitThatRunsOutIsBusyAndAnInterruptedOneKeepsItsInterrupt() throws Exception {
        final PhotoRejectedException late = expectThrows(PhotoRejectedException.class,
                () -> ImageWork.call(ImageWorkTest::slow, Duration.ofMillis(20)));
        assertTrue(late.getMessage() != null && !late.getMessage().isBlank(), "the user-facing busy message");

        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final AtomicReference<Boolean> interrupted = new AtomicReference<>();
        final Thread caller = Thread.ofVirtual().unstarted(() -> callInterrupted(thrown, interrupted));
        caller.start();
        caller.join();
        assertTrue(thrown.get() instanceof PhotoRejectedException, String.valueOf(thrown.get()));
        assertTrue(interrupted.get(), "the caller's interrupt survives");
    }

    @Test
    public void aCheckedFailureIsWrapped() {
        final IllegalStateException wrapped = expectThrows(IllegalStateException.class,
                () -> ImageWork.call(ImageWorkTest::sneakyChecked));
        assertTrue(wrapped.getCause() instanceof IOException);
    }

    private static void callInterrupted(final AtomicReference<Throwable> thrown,
            final AtomicReference<Boolean> interrupted) {
        Thread.currentThread().interrupt();
        try {
            ImageWork.call(ImageWorkTest::slow);
        } catch (final RuntimeException ex) {
            thrown.set(ex);
        }
        interrupted.set(Thread.currentThread().isInterrupted());
    }

    private static Object slow() {
        try {
            Thread.sleep(500);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return "late";
    }

    private static Object sneakyChecked() {
        return ImageWorkTest.<RuntimeException>sneaky(new IOException("checked"));
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> Object sneaky(final Throwable failure) throws E {
        throw (E) failure;
    }

    private static PhotoProcessor.Header recordingHeader(final AtomicReference<Thread> readOn, final byte[] bytes) {
        readOn.set(Thread.currentThread());
        return PhotoProcessor.headerOf(bytes);
    }

    private static Thread[] outerAndInner() {
        return new Thread[] {Thread.currentThread(), ImageWork.call(Thread::currentThread)};
    }

    private static Object reject() {
        throw new PhotoRejectedException("not a photo");
    }

    private static Object exhaust() {
        throw new OutOfMemoryError("test");
    }

    private static byte[] jpeg(final int width, final int height) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpg", out);
        return out.toByteArray();
    }
}
