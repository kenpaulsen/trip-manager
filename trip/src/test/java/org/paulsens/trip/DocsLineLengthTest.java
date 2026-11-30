package org.paulsens.trip;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Prose in {@code docs/} stays within 120 columns, the width the Java sources keep (checkstyle). Reviews raised an
 * over-long doc line again and again (trip-pictures.md three times), each time fixed by hand and brought back by
 * the next edit; a reviewer's eye was the only check. Table rows and code fences are not prose and are not
 * scanned: a table row cannot wrap, and a command in a fence is copied as written.
 *
 * <p>The repo's {@code CLAUDE.md} and {@code .claude/rules/*.md} are held to the same width: they are prose read
 * in the same editors, and a rule file had grown a 173-column line that no check saw.
 */
public class DocsLineLengthTest {

    static final int WIDTH = 120;
    /** The repo root, from the module directory surefire runs in. */
    private static final Path REPO = Path.of("..");
    /** The repo's docs. */
    private static final Path DOCS = REPO.resolve("docs");
    /** The path-scoped guidance files. */
    private static final Path RULES = REPO.resolve(".claude").resolve("rules");

    @Test
    public void everyProseLineFitsTheWidth() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path doc : proseFiles()) {
            final List<Integer> lines = overLong(Files.readAllLines(doc, StandardCharsets.UTF_8));
            lines.forEach(line -> offenders.add(REPO.relativize(doc) + ":" + line));
        }
        // assertTrue, not assertEquals: TestNG's size-mismatch message never prints the offenders.
        Assert.assertTrue(offenders.isEmpty(), "Doc prose over " + WIDTH + " columns (re-flow the paragraph): "
                + offenders);
    }

    @Test
    public void theScanSkipsTablesAndFencesButNotListsOrParagraphs() {
        final String wide = "x".repeat(WIDTH + 1);
        Assert.assertEquals(overLong(List.of(
                "| " + wide + " |",
                "```",
                wide,
                "```",
                "- " + wide,
                "  " + wide,
                "x".repeat(WIDTH))), List.of(5, 6));
    }

    /** Every Markdown file the width and em dash rules cover, sorted: docs, the rule files and CLAUDE.md. */
    static List<Path> proseFiles() throws IOException {
        final List<Path> files = new ArrayList<>(markdownUnder(DOCS));
        files.addAll(markdownUnder(RULES));
        files.add(REPO.resolve("CLAUDE.md"));
        return files;
    }

    private static List<Path> markdownUnder(final Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(path -> path.toString().endsWith(".md")).sorted().toList();
        }
    }

    /** The 1-based numbers of the prose lines over {@link #WIDTH}. */
    static List<Integer> overLong(final List<String> lines) {
        final List<Integer> found = new ArrayList<>();
        boolean fence = false;
        for (int i = 0; i < lines.size(); i++) {
            final String trimmed = lines.get(i).trim();
            if (trimmed.startsWith("```")) {
                fence = !fence;
            } else if (!fence && !trimmed.startsWith("|") && lines.get(i).length() > WIDTH) {
                found.add(i + 1);
            }
        }
        return found;
    }
}
