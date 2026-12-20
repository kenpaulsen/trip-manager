package org.paulsens.trip.translate;

import java.io.Serial;

/**
 * A whole call failed (no federation configured, the engine unreachable, a refusal, an answer that does not
 * parse). The caller keeps the original text for every item of that call and says so; a single item missing from an
 * otherwise good answer is not this, it is simply absent from the map.
 */
public class TranslationException extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    public TranslationException(final String message) {
        super(message);
    }

    public TranslationException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
