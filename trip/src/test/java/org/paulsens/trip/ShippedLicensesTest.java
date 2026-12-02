package org.paulsens.trip;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * What the WAR ships obeys the owner's license rule (2026-11-29). The product is sold, so: no strong or network
 * copyleft (GPL without the Classpath Exception, AGPL, SSPL, EUPL, OSL) ever; weak copyleft (LGPL, EPL, MPL, CDDL,
 * CPL, GPL with the Classpath Exception) only for an unmodified library the owner approved, listed with its reason
 * in {@code war-weak-copyleft.txt}; and a license nobody has classified fails until someone does, so a new one is
 * a decision, never a default. Build and test tools are free to be copyleft: they never reach the WAR, and test
 * scope is not listed.
 *
 * <p>A POM's list of licenses is often the licenses of code it BUNDLES, not a choice (Jersey's names Apache, MIT
 * and BSD beside its own EPL). So a copyleft entry counts whatever else is listed, unless
 * {@code war-dual-licensed.txt} records, with its reason, that the library really is offered under a choice and
 * the permissive option is the one taken.
 *
 * <p>The list it reads is the license plugin's (the pom says why it is there): every runtime dependency with the
 * licenses its POM declares. The native apps hold the same rule with their own checks.
 */
public class ShippedLicensesTest {

    private static final Path THIRD_PARTY = Path.of("target", "generated-sources", "license", "THIRD-PARTY.txt");
    private static final Path APPROVED = Path.of("src", "test", "resources", "policy", "war-weak-copyleft.txt");
    private static final Path DUAL = Path.of("src", "test", "resources", "policy", "war-dual-licensed.txt");
    private static final Pattern HEADER = Pattern.compile("^Lists of (\\d+) third-party dependencies\\.$");
    /** One dependency line: its licenses in parentheses (which may nest), its name, then (group:artifact:...). */
    private static final Pattern LINE = Pattern.compile(
            "^\\s*((?:\\((?:[^()]|\\([^()]*\\))*\\)\\s*)+)(.*)\\(([^\\s:()]+):([^\\s:()]+):[^()]*\\)\\s*$");
    private static final Pattern ONE_LICENSE = Pattern.compile("\\(((?:[^()]|\\([^()]*\\))*)\\)");

    /** How a license is held to the rule. */
    enum Kind { PERMISSIVE, WEAK_COPYLEFT, STRONG_COPYLEFT, UNKNOWN }

    /** First match wins: a GPL with the Classpath Exception is weak, so it is tested before plain GPL. */
    private static final Map<Pattern, Kind> KINDS = kinds();

    @Test
    public void everyShippedLicenseIsAllowed() throws IOException {
        Assert.assertTrue(Files.exists(THIRD_PARTY), THIRD_PARTY + " is missing: the license plugin writes it at"
                + " generate-resources, so run the build (mvn test), not this class alone");
        final Map<String, String> approved = listed(APPROVED);
        final Map<String, String> dual = listed(DUAL);
        final List<String> problems = new ArrayList<>();
        final List<String> shipped = new ArrayList<>();
        int declared = -1;
        for (final String line : Files.readAllLines(THIRD_PARTY, StandardCharsets.UTF_8)) {
            final Matcher header = HEADER.matcher(line.strip());
            final Matcher dependency = LINE.matcher(line);
            if (header.matches()) {
                declared = Integer.parseInt(header.group(1));
            } else if (dependency.matches()) {
                final String coordinates = dependency.group(3) + ":" + dependency.group(4);
                shipped.add(coordinates);
                final String problem = problem(coordinates, licenses(dependency.group(1)), approved, dual);
                if (problem != null) {
                    problems.add(problem);
                }
            } else if (!line.isBlank()) {
                // A line the pattern cannot read is a dependency nobody checked: never let it pass unread.
                problems.add("a line this test cannot read (fix LINE): " + line.strip());
            }
        }
        final List<String> stale = new ArrayList<>();
        approved.keySet().stream().filter(key -> !shipped.contains(key)).map(key -> APPROVED + ": " + key)
                .forEach(stale::add);
        dual.keySet().stream().filter(key -> !shipped.contains(key)).map(key -> DUAL + ": " + key)
                .forEach(stale::add);
        Assert.assertTrue(problems.isEmpty(), "licenses the WAR may not ship (owner's rule, see this class):\n  "
                + String.join("\n  ", problems));
        // After the problems: a line LINE cannot read also makes the count fall short, and the line is the news.
        Assert.assertEquals(shipped.size(), declared, "the list declares " + declared + " dependencies");
        Assert.assertTrue(stale.isEmpty(), "no longer shipped; delete them: " + stale);
    }

    @Test
    public void theClassifierReadsTheNamesPomsUse() {
        Assert.assertEquals(kind("The Apache Software License, Version 2.0"), Kind.PERMISSIVE);
        Assert.assertEquals(kind("Eclipse Distribution License - v 1.0"), Kind.PERMISSIVE);
        Assert.assertEquals(kind("GPL2 w/ CPE"), Kind.WEAK_COPYLEFT);
        Assert.assertEquals(kind("CDDL/GPLv2+CE"), Kind.WEAK_COPYLEFT);
        Assert.assertEquals(kind("GPL-2.0-with-classpath-exception"), Kind.WEAK_COPYLEFT);
        Assert.assertEquals(kind("EPL 2.0"), Kind.WEAK_COPYLEFT);
        Assert.assertEquals(kind("GNU Lesser General Public License, Version 2.1"), Kind.WEAK_COPYLEFT);
        Assert.assertEquals(kind("GNU General Public License, version 2"), Kind.STRONG_COPYLEFT);
        Assert.assertEquals(kind("GNU Affero General Public License v3"), Kind.STRONG_COPYLEFT);
        Assert.assertEquals(kind("Server Side Public License"), Kind.STRONG_COPYLEFT);
        Assert.assertEquals(kind("Some Brand New License"), Kind.UNKNOWN);
        final Map<String, String> none = Map.of();
        final List<String> bundled = List.of("LGPL 2.1", "Apache 2.0");
        Assert.assertNull(problem("a:ok", List.of("MIT", "Apache 2.0"), none, none), "permissive only passes");
        Assert.assertNotNull(problem("a:mix", bundled, none, none), "a copyleft entry counts beside a permissive one");
        Assert.assertNull(problem("a:mix", bundled, none, Map.of("a:mix", "a real choice")), "a recorded choice");
        Assert.assertNull(problem("a:mix", bundled, Map.of("a:mix", "why"), none), "or approved as weak copyleft");
        Assert.assertNotNull(problem("a:weak", List.of("EPL 2.0"), none, none), "weak copyleft needs approval");
        Assert.assertNull(problem("a:weak", List.of("EPL 2.0"), Map.of("a:weak", "why"), none), "approved");
        Assert.assertNotNull(problem("a:gpl", List.of("GPL v3"), Map.of("a:gpl", "why"), none), "never, even listed");
        Assert.assertNotNull(problem("a:gplmix", List.of("GPL v3", "MIT"), Map.of("a:gplmix", "why"), none),
                "strong copyleft beside MIT is still strong copyleft");
        Assert.assertNotNull(problem("a:lgplgpl", List.of("LGPL 2.1", "GPL v3"), Map.of("a:lgplgpl", "why"), none),
                "strong copyleft beside weak copyleft is still strong copyleft, whatever was approved");
        Assert.assertNull(problem("a:gplmix", List.of("GPL v3", "MIT"), none, Map.of("a:gplmix", "MIT taken")),
                "unless the choice is real and recorded");
        Assert.assertNotNull(problem("a:new", List.of("MIT", "Brand New"), none, none), "an unread license fails");
        Assert.assertNotNull(problem("a:weak", List.of("EPL 2.0", "Brand New"), Map.of("a:weak", "why"), none),
                "even on an approved library");
        Assert.assertNotNull(problem("a:mix", List.of("MIT", "Brand New"), none, Map.of("a:mix", "MIT taken")),
                "and on a dual-licensed one");
        final Matcher line = LINE.matcher("     (EPL 2.0) (The GNU General Public License (GPL), Version 2, With"
                + " Classpath Exception) Jersey (org.glassfish.jersey.core:jersey-common:3.1.10 - https://x.org)");
        Assert.assertTrue(line.matches());
        Assert.assertEquals(licenses(line.group(1)).size(), 2);
        Assert.assertEquals(line.group(3) + ":" + line.group(4), "org.glassfish.jersey.core:jersey-common");
    }

    /** Why this dependency may not ship, or null when it may. */
    private static String problem(final String coordinates, final List<String> licenses,
            final Map<String, String> approved, final Map<String, String> dual) {
        final List<Kind> kinds = licenses.stream().map(ShippedLicensesTest::kind).toList();
        if (kinds.stream().allMatch(Kind.PERMISSIVE::equals)) {
            return null;
        }
        // Before either list: a license nobody has classified is a decision whatever the library's standing.
        if (kinds.contains(Kind.UNKNOWN)) {
            return coordinates + " " + licenses
                    + ": a license nobody has classified; read it, then add it to KINDS (or replace the library)";
        }
        if (kinds.contains(Kind.PERMISSIVE) && dual.containsKey(coordinates)) {
            return null;
        }
        if (kinds.contains(Kind.STRONG_COPYLEFT)) {
            return coordinates + " " + licenses + ": strong copyleft, never shipped (no approval can list it; if"
                    + " the library is really offered under a permissive choice, record that in " + DUAL + ")";
        }
        if (approved.containsKey(coordinates)) {
            return null;
        }
        return coordinates + " " + licenses
                + ": weak copyleft; only an unmodified library the owner approves, listed in " + APPROVED;
    }

    private static Kind kind(final String license) {
        final String name = license.toLowerCase(Locale.ROOT);
        return KINDS.entrySet().stream().filter(entry -> entry.getKey().matcher(name).find())
                .map(Map.Entry::getValue).findFirst().orElse(Kind.UNKNOWN);
    }

    private static List<String> licenses(final String group) {
        return ONE_LICENSE.matcher(group).results().map(match -> match.group(1).strip()).toList();
    }

    /** A list file: {@code group:artifact  # reason} per line; a line without a reason does not count. */
    private static Map<String, String> listed(final Path file) throws IOException {
        final Map<String, String> found = new TreeMap<>();
        for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            final int hash = line.indexOf('#');
            if (hash > 0 && !line.substring(hash + 1).isBlank()) {
                found.put(line.substring(0, hash).strip(), line.substring(hash + 1).strip());
            }
        }
        return found;
    }

    private static Map<Pattern, Kind> kinds() {
        final Map<Pattern, Kind> kinds = new LinkedHashMap<>();
        kinds.put(Pattern.compile("classpath[- ]exception|w/ ?cpe|\\+ ?ce\\b"), Kind.WEAK_COPYLEFT);
        kinds.put(Pattern.compile("lesser|lgpl|library general"), Kind.WEAK_COPYLEFT);
        kinds.put(Pattern.compile("affero|agpl|server side public|sspl|european union public|eupl|open software"
                + " license|\\bosl\\b"), Kind.STRONG_COPYLEFT);
        kinds.put(Pattern.compile("\\bgpl|general public license"), Kind.STRONG_COPYLEFT);
        kinds.put(Pattern.compile("eclipse distribution|\\bedl\\b"), Kind.PERMISSIVE);
        kinds.put(Pattern.compile("eclipse public|\\bepl|mozilla|\\bmpl\\b|cddl|common development|common public"),
                Kind.WEAK_COPYLEFT);
        kinds.put(Pattern.compile("apache|\\bmit\\b|bsd|\\bisc\\b|unicode|unlicense|public domain|cc0|w3c|jquery"
                + "|zlib|bouncy castle"), Kind.PERMISSIVE);
        return kinds;
    }
}
