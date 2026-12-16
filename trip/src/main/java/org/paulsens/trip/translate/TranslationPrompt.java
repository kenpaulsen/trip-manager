package org.paulsens.trip.translate;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.paulsens.trip.model.Language;

/**
 * The system prompt a {@link ClaudeTranslator} sends: the fixed instructions, glossary and forms of address in
 * {@code translate/instructions.txt} (the one copy; {@code docs/i18n.md}'s Glossary is the reviewed source it is
 * kept in step with), then the one line naming the two languages. The fixed part comes first so it is the same
 * bytes on every call.
 */
public final class TranslationPrompt {

    static final String RESOURCE = "/translate/instructions.txt";
    private static final String INSTRUCTIONS = read(TranslationPrompt.class.getResourceAsStream(RESOURCE));

    private TranslationPrompt() {
    }

    /** The whole system prompt for translating from {@code source} (null: not known) into {@code target}. */
    public static String system(final Language source, final Language target) {
        final String from = source == null ? "Detect the source language and translate it"
                : "Translate from " + nameOf(source);
        return INSTRUCTIONS + "\n" + from + " into " + nameOf(target) + ".\n";
    }

    /** A language as the engine reads it best: its English name, then its own name and tag. */
    static String nameOf(final Language language) {
        return language.name() + " (" + language.getDisplayName() + ", " + language.getTag() + ")";
    }

    /** The instructions from their resource; a build without it fails on first use, never sends a bare prompt. */
    static String read(final InputStream resource) {
        if (resource == null) {
            throw new IllegalStateException("Missing " + RESOURCE);
        }
        try (InputStream in = resource) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
