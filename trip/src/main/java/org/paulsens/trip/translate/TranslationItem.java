package org.paulsens.trip.translate;

/**
 * One piece of a page to translate: a section's title or one prompt's value.
 *
 * @param key  the caller's name for it, echoed in the answer ({@code rowId/title}, {@code rowId/v/body})
 * @param text what to translate, exactly as stored
 * @param kind whether {@code text} is plain words or an HTML fragment
 */
public record TranslationItem(String key, String text, TextKind kind) {
}
