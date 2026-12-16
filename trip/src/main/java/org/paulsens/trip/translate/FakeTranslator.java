package org.paulsens.trip.translate;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.TextNode;

/**
 * Local mode's engine: no network, fully predictable. Each run of words gets the target's tag in brackets in front
 * ({@code [es] About us}), and markup is left exactly where it was, so a test can assert both that every field was
 * translated and that nothing else moved. Never reorders words, so it cannot exercise {@code MarkupShape}'s
 * tolerance of a moved inline tag: only a real engine's answers do (the plan's quality check).
 *
 * <p>It answers at once, so a page never shows a job running. To look at that state by hand, start a local
 * container with {@code JAVA_TOOL_OPTIONS=-Dtrip.translate.fakeDelayMs=1500}: each call then takes that long.
 */
public final class FakeTranslator implements PageTranslator {

    /** The system property that slows each call down, in milliseconds (local mode only: this class is the fake). */
    static final String DELAY_PROPERTY = "trip.translate.fakeDelayMs";

    @Override
    public Map<String, String> translate(final TranslationRequest request) {
        pause();
        final String mark = "[" + request.target().getTag() + "] ";
        final Map<String, String> answer = new LinkedHashMap<>();
        for (final TranslationItem item : request.items()) {
            answer.put(item.key(), item.kind() == TextKind.HTML ? markHtml(item.text(), mark) : mark + item.text());
        }
        return answer;
    }

    /** Waits the configured delay, if any; an interrupt ends the wait and is passed on. */
    private static void pause() {
        final long delay = Long.getLong(DELAY_PROPERTY, 0L);
        if (delay <= 0) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String markHtml(final String html, final String mark) {
        final Document doc = Jsoup.parseBodyFragment(html);
        doc.outputSettings().prettyPrint(false);
        // select("*") includes the body itself, so text directly under it is marked too.
        doc.body().select("*").forEach(element -> element.textNodes().forEach(node -> prefix(node, mark)));
        return doc.body().html();
    }

    private static void prefix(final TextNode node, final String mark) {
        if (!node.isBlank()) {
            node.text(mark + node.getWholeText());
        }
    }
}
