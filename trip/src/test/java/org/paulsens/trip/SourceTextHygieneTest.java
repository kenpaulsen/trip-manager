package org.paulsens.trip;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Two text rules for the Java sources, main and test, that reviews kept enforcing by hand.
 *
 * <ul>
 *   <li>No code-review report is cited from the code. A review cites its report; code that names one points at a
 *       file outside the repo (the reports live in the workspace, never committed), which no reader can open and
 *       which says nothing once the finding is fixed. Write the reason itself instead.</li>
 *   <li>No raw invisible or look-alike space: narrow no-break, no-break, zero-width and thin spaces. In source they
 *       read as an ordinary space or as nothing, so a literal holding one cannot be told from one that does not,
 *       and a reviewer found one only by its effect. Write the {@code \}{@code u} escape.</li>
 * </ul>
 */
public class SourceTextHygieneTest {

    private static final List<Path> SOURCES = List.of(Path.of("src", "main", "java"), Path.of("src", "test", "java"));

    /** A review report's file name: the first 12 hex digits of the reviewed head. */
    private static final Pattern REVIEW_REPORT = Pattern.compile("[0-9a-f]{12}\\.md");

    /** U+202F narrow no-break, U+00A0 no-break, U+200B zero-width, U+2009 thin. */
    private static final List<Integer> INVISIBLE = List.of(0x202F, 0x00A0, 0x200B, 0x2009);

    @Test
    public void noSourceCitesAReviewReport() throws IOException {
        final List<String> offenders = scan(SourceTextHygieneTest::citesAReport);
        // assertTrue, not assertEquals: TestNG's size-mismatch message never prints the offenders.
        Assert.assertTrue(offenders.isEmpty(), "Code must not cite a review report; say the reason itself: "
                + offenders);
    }

    @Test
    public void noSourceHoldsARawInvisibleSpace() throws IOException {
        final List<String> offenders = scan(SourceTextHygieneTest::invisibleIn);
        Assert.assertTrue(offenders.isEmpty(), "Write invisible spaces as their \\u escape: " + offenders);
    }

    @Test
    public void theRulesSeeWhatTheyBanAndNothingElse() {
        // Built, not written: a literal sample would trip this very scan.
        final String report = "0123456789ab" + ".md";
        Assert.assertTrue(citesAReport("// as in " + report + " F5"));
        Assert.assertFalse(citesAReport("// see docs/checkout.md"));
        Assert.assertFalse(citesAReport("// commit 0123456789ab fixed it"));
        Assert.assertTrue(invisibleIn("a" + Character.toString(0x202F) + "b"));
        Assert.assertTrue(invisibleIn("a" + Character.toString(0x00A0) + "b"));
        Assert.assertFalse(invisibleIn("String s = \"a\\u202Fb\";"));
        Assert.assertFalse(invisibleIn("a b"));
    }

    private static boolean citesAReport(final String line) {
        return REVIEW_REPORT.matcher(line).find();
    }

    private static boolean invisibleIn(final String line) {
        return line.codePoints().anyMatch(INVISIBLE::contains);
    }

    /** "path:line" for every source line the rule flags, in a stable order. */
    private static List<String> scan(final Predicate<String> rule) throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path root : SOURCES) {
            for (final Path source : javaUnder(root)) {
                final List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (rule.test(lines.get(i))) {
                        offenders.add(source + ":" + (i + 1));
                    }
                }
            }
        }
        return offenders;
    }

    private static List<Path> javaUnder(final Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        }
    }
}
