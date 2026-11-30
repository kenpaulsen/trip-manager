package org.paulsens.trip;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import net.sourceforge.pmd.cpd.CPDConfiguration;
import net.sourceforge.pmd.cpd.CPDReport;
import net.sourceforge.pmd.cpd.CpdAnalysis;
import net.sourceforge.pmd.cpd.Mark;
import net.sourceforge.pmd.cpd.Match;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Copy-paste detection (PMD's CPD) as a ratchet: every duplicate of {@value #MIN_TOKENS} tokens or more in main or
 * test sources must be listed in {@code src/test/resources/policy/cpd-baseline.txt}, and every listed one must still
 * exist. Copy-paste was the largest class of review finding a tool could flag (46 findings in one week), each one
 * found by a reviewer's eye after the commit; this finds a new copy at {@code mvn test}.
 *
 * <p>The threshold is deliberately coarse. At 50 tokens CPD also catches the small private helpers reviewers keep
 * finding, but it flags about 340 places in main alone, which is a refactor, not a gate. At 100 it sees whole
 * copied methods and blocks, and the existing ones fit in a baseline a reader can review.
 *
 * <p>A baseline line is {@code <tokens> <hash> <path> <path>...}: the token count, the first 12 hex digits of the
 * SHA-256 of the first copy's text (whitespace collapsed, so re-indenting does not move it), and the sorted paths of
 * every copy, from {@code src/} with {@code java/org/paulsens/trip/} dropped ({@code main/api/dto/TripDto.java}). Line
 * numbers are left out on purpose: an edit above a copy would otherwise invalidate its line. {@code #} starts a
 * comment.
 */
public class DuplicationTest {

    static final int MIN_TOKENS = 100;

    private static final Path SRC = Path.of("src");
    /** Every source sits under this package, so the baseline leaves it out. */
    private static final String PACKAGE = "org/paulsens/trip/";
    private static final List<Path> ROOTS = List.of(SRC.resolve("main").resolve("java"),
            SRC.resolve("test").resolve("java"));
    private static final Path BASELINE = SRC.resolve("test").resolve("resources").resolve("policy")
            .resolve("cpd-baseline.txt");

    /** One CPD match as the baseline spells it, plus where it is, for the failure message. */
    record Duplicate(String fingerprint, String where) {
    }

    @Test
    public void everyDuplicateIsKnownAndEveryKnownDuplicateStillExists() throws IOException {
        final List<Duplicate> found = duplicates();
        final List<String> unmatched = new ArrayList<>(baseline(Files.readAllLines(BASELINE, StandardCharsets.UTF_8)));
        final List<String> fresh = new ArrayList<>();
        for (final Duplicate duplicate : found) {
            if (!unmatched.remove(duplicate.fingerprint())) {
                fresh.add(duplicate.where() + "\n    baseline line: " + duplicate.fingerprint());
            }
        }
        // assertTrue, not assertEquals: TestNG's size-mismatch message never prints the offenders.
        Assert.assertTrue(fresh.isEmpty(), "New copy-paste duplicates (" + MIN_TOKENS + "+ tokens): extract the "
                + "shared code, or add the line to cpd-baseline.txt with a # reason if the copy is deliberate:\n"
                + String.join("\n", fresh));
        Assert.assertTrue(unmatched.isEmpty(), "These cpd-baseline.txt lines match no duplicate any more (fixed, "
                + "or the copy changed): remove it from the baseline: " + unmatched);
    }

    @Test
    public void theFingerprintIgnoresLayoutAndOrdersItsPaths() {
        Assert.assertEquals(normalized("  int a = 1;\n\t\tint   b = 2;\r\n"), "int a = 1; int b = 2;");
        // The hash is SHA-256 of the normalized text, cut to 12 hex digits.
        Assert.assertEquals(fingerprint(120, "int a = 1;\n    int b = 2;", List.of("test/B.java", "main/A.java")),
                "120 d59ed435d025 main/A.java test/B.java");
        Assert.assertEquals(fingerprint(120, "int a = 1; int b = 2;", List.of("main/A.java", "test/B.java")),
                fingerprint(120, "int a = 1;\n\nint b = 2;", List.of("test/B.java", "main/A.java")));
        Assert.assertEquals(relative(Path.of("src", "main", "java", "org", "paulsens", "trip", "api", "A.java")),
                "main/api/A.java");
        Assert.assertEquals(relative(Path.of("src", "test", "java", "com", "x", "B.java")), "test/com/x/B.java");
    }

    @Test
    public void theBaselineSkipsCommentsAndBlankLines() {
        Assert.assertEquals(baseline(List.of("# a reason", "", "120 abc main/A.java main/A.java   # inline",
                "  101 def test/B.java  ")), List.of("120 abc main/A.java main/A.java", "101 def test/B.java"));
    }

    /** Every match CPD finds, in a stable order; fails on any file CPD could not read, so a scan never shrinks. */
    private static List<Duplicate> duplicates() throws IOException {
        final CPDConfiguration config = new CPDConfiguration();
        config.setMinimumTileSize(MIN_TOKENS);
        config.setSourceEncoding(StandardCharsets.UTF_8);
        config.setOnlyRecognizeLanguage(config.getLanguageRegistry().getLanguageById("java"));
        final List<Duplicate> found = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
        try (CpdAnalysis cpd = CpdAnalysis.create(config)) {
            // Sorted, so macOS and Linux (whose directory order differs) feed CPD the same sequence.
            for (final Path source : sources()) {
                cpd.files().addFile(source);
            }
            cpd.performAnalysis(report -> collect(report, found, errors));
        }
        Assert.assertEquals(config.getReporter().numErrors(), 0, "CPD reported errors; see the log above");
        Assert.assertTrue(errors.isEmpty(), "CPD could not process: " + errors);
        found.sort(Comparator.comparing(Duplicate::fingerprint).thenComparing(Duplicate::where));
        return found;
    }

    private static void collect(final CPDReport report, final List<Duplicate> found, final List<String> errors) {
        report.getProcessingErrors().forEach(error -> errors.add(error.getFileId() + ": " + error.getMsg()));
        for (final Match match : report.getMatches()) {
            found.add(duplicate(report, match));
        }
    }

    private static Duplicate duplicate(final CPDReport report, final Match match) {
        final List<Mark> marks = new ArrayList<>(match.getMarkSet());
        marks.sort(Comparator.comparing(DuplicationTest::pathOf)
                .thenComparingInt(mark -> mark.getLocation().getStartLine()));
        final List<String> paths = marks.stream().map(DuplicationTest::pathOf).toList();
        final String where = String.join(", ", marks.stream().map(DuplicationTest::linesOf).toList())
                + " (" + match.getTokenCount() + " tokens)";
        return new Duplicate(fingerprint(match.getTokenCount(), report.getSourceCodeSlice(marks.get(0)).toString(),
                paths), where);
    }

    private static String pathOf(final Mark mark) {
        return relative(Path.of(mark.getLocation().getFileId().getAbsolutePath()));
    }

    private static String linesOf(final Mark mark) {
        return pathOf(mark) + ":" + mark.getLocation().getStartLine() + "-" + mark.getLocation().getEndLine();
    }

    /** A source path as the baseline writes it: from {@code src/}, without {@code java/org/paulsens/trip/}. */
    static String relative(final Path source) {
        final Path fromSrc = SRC.toAbsolutePath().relativize(source.toAbsolutePath());
        final String inRoot = fromSrc.subpath(2, fromSrc.getNameCount()).toString().replace('\\', '/');
        return fromSrc.getName(0) + "/" + (inRoot.startsWith(PACKAGE) ? inRoot.substring(PACKAGE.length()) : inRoot);
    }

    static String fingerprint(final int tokens, final String firstCopy, final List<String> paths) {
        return tokens + " " + sha256(normalized(firstCopy)).substring(0, 12) + " "
                + String.join(" ", paths.stream().sorted().toList());
    }

    static String normalized(final String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    /** The baseline's fingerprints: comments ({@code #} to the end of the line) and blank lines dropped. */
    static List<String> baseline(final List<String> lines) {
        return lines.stream().map(line -> line.replaceAll("#.*", "").trim()).filter(line -> !line.isEmpty())
                .map(DuplicationTest::normalized).toList();
    }

    private static String sha256(final String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every JDK ships SHA-256", ex);
        }
    }

    private static List<Path> sources() throws IOException {
        final List<Path> sources = new ArrayList<>();
        for (final Path root : ROOTS) {
            try (Stream<Path> walk = Files.walk(root)) {
                sources.addAll(walk.filter(path -> path.toString().endsWith(".java")).sorted().toList());
            }
        }
        return sources;
    }
}
