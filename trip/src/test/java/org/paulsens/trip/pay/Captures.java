package org.paulsens.trip.pay;

import org.mockito.ArgumentMatchers;

/**
 * A mocked processor's capture, for {@code Mockito.when} and {@code Mockito.verify}: the order it is asked about,
 * whether or not the payment waits for its fee ({@link PaymentProcessor#capture(String, boolean)}, the call the
 * payment commands make). A mock never runs the one-argument default, so a stub of it would answer null.
 */
public final class Captures {
    private Captures() {
    }

    /** The capture of {@code orderRef}. */
    public static PaymentProcessor.CaptureResult of(final PaymentProcessor processor, final String orderRef) {
        return processor.capture(ArgumentMatchers.eq(orderRef), ArgumentMatchers.anyBoolean());
    }

    /** The capture of {@code orderRef}, asked to wait for its fee exactly when {@code waitForFee}. */
    public static PaymentProcessor.CaptureResult of(final PaymentProcessor processor, final String orderRef,
            final boolean waitForFee) {
        return processor.capture(ArgumentMatchers.eq(orderRef), ArgumentMatchers.eq(waitForFee));
    }

    /** The capture of any order. */
    public static PaymentProcessor.CaptureResult any(final PaymentProcessor processor) {
        return processor.capture(ArgumentMatchers.any(), ArgumentMatchers.anyBoolean());
    }
}
