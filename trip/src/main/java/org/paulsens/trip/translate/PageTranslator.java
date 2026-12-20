package org.paulsens.trip.translate;

import java.util.Map;

/**
 * The one seam between a page's automatic translation and whatever engine does it ({@code PushGateway}'s pattern):
 * {@link ClaudeTranslator} in production, {@link FakeTranslator} in local mode and tests, and
 * {@link TranslatorRuntime#UNCONFIGURED} when production has no federation configured.
 * {@link TranslatorRuntime#current} picks.
 *
 * <p>Implementations block their calling thread (the app's threading model) and never write anything: what to do
 * with the answer (checking its markup, cleaning it, storing it) is the caller's.
 */
public interface PageTranslator {

    /**
     * Translates every item of one request.
     *
     * @return the translation of each item, by {@link TranslationItem#key}; an item the engine left out is absent
     * @throws TranslationException when the whole call failed
     */
    Map<String, String> translate(TranslationRequest request);

    /** Whether this engine can translate at all; false hides the feature rather than offering a button that fails. */
    default boolean isAvailable() {
        return true;
    }
}
