package org.paulsens.trip.translate;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.util.Html;
import org.testng.SkipException;
import org.testng.annotations.Test;

/**
 * The plan's quality check (2026-12-15, step 2), run by hand with a real sign-in and SKIPPED otherwise: the shared
 * site's pages, whose Spanish and Croatian the owner already reviewed, translated again by the production engine,
 * and every answer put through the same checks a real translation is ({@link MarkupShape}, the page checker, the
 * cleaner). Writes {@code target/translation-quality.html}: English, the reviewed text and the new one side by side,
 * with each field's verdict, and prints how many fields each check would have kept in English. The local engine
 * never reorders tags, so only this run shows whether those checks are too strict for real answers.
 *
 * <pre>
 * medjugorje/scripts/shared-site/translate.sh --extract /tmp/english.json     # read-only, production
 * ant auth login                     # once: the SDK reads that sign-in, or ANTHROPIC_API_KEY when one is set
 * mvn test -pl trip -Dtest=TranslationQualityCheckTest \
 *     -Dtranslate.check.extract=/tmp/english.json \
 *     -Dtranslate.check.reviewed=../medjugorje/scripts/shared-site/translations.json
 * </pre>
 * Costs a few cents ({@code -Dtranslate.check.model=} to try another model; price it first).
 */
public class TranslationQualityCheckTest {

    private static final Pattern TAG = Pattern.compile("<[a-zA-Z][^>]*>");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** One field's outcome. */
    record Row(String page, String field, String english, String reviewed, String answer, String verdict) {
    }

    @Test
    public void reviewedPagesTranslatedAgain() throws IOException {
        final String extract = System.getProperty("translate.check.extract");
        if (extract == null) {
            throw new SkipException("A by-hand check: needs -Dtranslate.check.extract and a Claude sign-in");
        }
        final JsonNode english = MAPPER.readTree(Path.of(extract).toFile());
        final String reviewedPath = System.getProperty("translate.check.reviewed");
        final JsonNode reviewed = reviewedPath == null ? MAPPER.createObjectNode()
                : MAPPER.readTree(Path.of(reviewedPath).toFile()).path("pages");
        final PageTranslator engine = new ClaudeTranslator(System.getProperty("translate.check.model",
                "claude-haiku-5-5"), AnthropicOkHttpClient.builder().fromEnv().build().messages()::create);
        final List<Row> rows = new ArrayList<>();
        for (final Language target : List.of(Language.Spanish, Language.Croatian)) {
            final Iterator<Map.Entry<String, JsonNode>> pages = english.path("pages").fields();
            while (pages.hasNext()) {
                final Map.Entry<String, JsonNode> page = pages.next();
                rows.addAll(checkPage(engine, target, page.getKey(), page.getValue(), reviewed.path(page.getKey())));
            }
        }
        final Path report = Path.of("target", "translation-quality.html");
        Files.writeString(report, html(rows), StandardCharsets.UTF_8);
        final long kept = rows.stream().filter(row -> !row.verdict().equals("ok")).count();
        System.out.printf("Translation quality check: %d fields, %d would keep their English. Report: %s%n",
                rows.size(), kept, report.toAbsolutePath());
    }

    private static List<Row> checkPage(final PageTranslator engine, final Language target, final String pageKey,
            final JsonNode rows, final JsonNode reviewed) {
        final List<TranslationItem> items = new ArrayList<>();
        for (final JsonNode row : rows) {
            final String id = row.path("id").asText();
            addItem(items, PageTranslation.titleKey(id), row.path("title").asText(""));
            row.path("translate").fields().forEachRemaining(
                    field -> addItem(items, PageTranslation.valueKey(id, field.getKey()), field.getValue().asText()));
        }
        final Map<String, String> answers = engine.translate(new TranslationRequest(Language.English, target, items));
        final List<Row> out = new ArrayList<>();
        for (final TranslationItem item : items) {
            final String answer = answers.get(item.key());
            out.add(new Row(pageKey + "@" + target.getTag(), item.key(), item.text(),
                    reviewedText(reviewed, item.key(), target), answer, verdict(item, answer)));
        }
        return out;
    }

    private static void addItem(final List<TranslationItem> items, final String key, final String text) {
        final TextKind kind = TAG.matcher(text).find() ? TextKind.HTML : TextKind.PLAIN;
        if (TranslatableFields.worthSending(text, kind)) {
            items.add(new TranslationItem(key, text, kind));
        }
    }

    private static String verdict(final TranslationItem item, final String answer) {
        if (answer == null) {
            return "no answer";
        }
        if (item.kind() == TextKind.HTML && !MarkupShape.matches(item.text(), answer)) {
            return "markup differs";
        }
        final boolean title = item.key().endsWith("|title");
        return PageTranslation.checked(item.text(), answer, item.kind(), title) == null ? "refused by the cleaner"
                : "ok";
    }

    private static String reviewedText(final JsonNode reviewed, final String key, final Language target) {
        final String[] parts = key.split("\\|");
        final JsonNode lang = reviewed.path(parts[0]).path(target.getTag());
        return "title".equals(parts[1]) ? lang.path("title").asText("") : lang.path("translate").path(parts[2])
                .asText("");
    }

    private static String html(final List<Row> rows) {
        final StringBuilder out = new StringBuilder("<!DOCTYPE html><meta charset=\"utf-8\"><title>Translation "
                + "quality</title><style>body{font:14px system-ui;margin:24px}td,th{border:1px solid #ccc;padding:6px;"
                + "vertical-align:top;max-width:34em}table{border-collapse:collapse}.bad{background:#fde2e1}</style>"
                + "<table><tr><th>Page</th><th>Field</th><th>English</th><th>Reviewed</th><th>New</th>"
                + "<th>Verdict</th></tr>");
        for (final Row row : rows) {
            out.append(row.verdict().equals("ok") ? "<tr>" : "<tr class=\"bad\">");
            for (final String cell : List.of(row.page(), row.field(), row.english(), row.reviewed(),
                    row.answer() == null ? "" : row.answer(), row.verdict())) {
                out.append("<td>").append(Html.escape(cell)).append("</td>");
            }
            out.append("</tr>");
        }
        return out.append("</table>").toString();
    }
}
