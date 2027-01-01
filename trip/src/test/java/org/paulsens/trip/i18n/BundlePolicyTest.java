package org.paulsens.trip.i18n;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.paulsens.trip.model.TripKind;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The code's own words ({@code docs/i18n.md}): every key the code asks {@link Text} for exists, every key exists
 * in every language with the same arguments, and a Croatian count has its three forms.
 *
 * <p>Nothing else would notice. A missing key renders {@code ???key???} instead of failing, and a missing
 * translation silently reads English, so a suite that runs in English passes either way. (The pages repo runs
 * the same checks over both repos' bundles, and adds the ones about pages.)
 */
public class BundlePolicyTest {

    private static final Path BUNDLES = Path.of("src", "main", "resources", "i18n");
    private static final Path MAIN = Path.of("src", "main", "java");
    private static final List<String> TRANSLATIONS = List.of("es", "hr");
    /** One argument that comes before the key: a name, or one call ({@code trip.getKind()}). */
    private static final String ARG = "\\s*[^,()]+(?:\\([^()]*\\))?\\s*,";
    /**
     * A literal key handed straight to Text: {@code Text.get("a.b"}, {@code Text.forLocale(locale, "a.b"}, and the
     * sentence worded for a kind of trip, {@code Text.forKind(kind, "a.b"},
     * {@code Text.forKindIn(locale, kind, "a.b"} or, where a formatter of its own takes the key,
     * {@code Text.keyForKind(kind, "a.b"}.
     */
    private static final Pattern ASKED = Pattern.compile("Text\\s*\\.\\s*(?:get\\(|forLocale\\(" + ARG
            + "|forKind\\(" + ARG + "|keyForKind\\(" + ARG + "|forKindIn\\(" + ARG + ARG + ")\\s*\"([^\"]+)\"");
    /**
     * Plain reads of a worded key that are allowed, each named by its file and its exact key, so that a new one
     * is looked at and a fixed one cannot stay listed: the check fails on an entry that is no longer read that
     * way. Two reasons a read belongs here. ON PURPOSE: the sentence is about trips of any kind (the
     * account-deletion notice's table of one person's trips). NOT YET: the PDFs ({@code docs/i18n.md}, "A trip's
     * kind", "Still to do"), which leave when they are worded; the report PAGES that show the same labels
     * already read them for the trip's kind.
     */
    private static final Map<String, Set<String>> STILL_PLAIN = Map.of(
            "org/paulsens/trip/action/AccountDeletionCommands.java", Set.of("common.trip"),
            "org/paulsens/trip/action/BudgetPdf.java", Set.of("common.trip", "pdf.budget.tripNights",
                    "pdf.budget.paymentsDuringTrip", "pdf.budget.estimatedTripTotal"),
            "org/paulsens/trip/action/ExpenseReportPdf.java", Set.of("common.trip", "pdf.expenseReport.tripCost"),
            "org/paulsens/trip/action/RoomInvoicePdf.java",
            Set.of("pdf.roomInvoice.invoiceTo", "pdf.roomInvoice.noRooms"),
            "org/paulsens/trip/action/WaiverPdf.java", Set.of("common.traveler"));
    /**
     * The ways of asking that never look for a kind's wording: {@link #ASKED} without its kind forms, and the
     * helpers that take a locale and a key and format it themselves ({@code MailTemplates.html(locale, "k"},
     * a class's own {@code html(locale, "k"} or {@code word(locale, "k"}, a table's
     * {@code row(html, locale, "k"}). A key handed to one of those through {@code Text.keyForKind} is not a
     * literal in that place, so it is not a plain read.
     */
    private static final Pattern ASKED_PLAIN = Pattern.compile("(?:Text\\s*\\.\\s*(?:get\\(|forLocale\\(" + ARG
            + ")|\\b(?:html|word)\\(" + ARG + "|\\brow\\(" + ARG + ARG + ")\\s*\"([^\"]+)\"");
    /**
     * A sentence's wording for a kind of trip ({@code docs/i18n.md}, "A trip's kind"): the key, then what the
     * resolver appends for a {@link TripKind} other than the default, whose wording is the key itself. Spelled by
     * {@link Text#kindSuffix}, the resolver's own rule, so the two cannot differ for a kind with an underscore.
     */
    private static final Pattern KIND_WORDING = Pattern.compile("(.+)\\.(" + Arrays.stream(TripKind.values())
            .filter(kind -> kind != TripKind.PILGRIMAGE).map(Text::kindSuffix).collect(Collectors.joining("|")) + ")");
    /**
     * Keys BUILT from a prefix and an enum constant ({@code EnumLabels}), which end in a kind's name without being
     * a second wording of anything: {@code labels.enum.TripKind.CONFERENCE},
     * {@code labels.tripKind.people.CONFERENCE}.
     */
    private static final List<String> BUILT_PREFIXES = List.of("labels.enum.", "labels.tripKind.");
    private static final Pattern ARGUMENT = Pattern.compile("\\{\\s*([A-Za-z0-9_]+)");
    private static final Pattern PLURAL = Pattern.compile("\\{\\s*[A-Za-z0-9_]+\\s*,\\s*plural\\s*,");
    private static final Pattern KEY_SHAPE = Pattern.compile("[a-z][A-Za-z0-9]*(\\.[A-Za-z0-9]+)+");

    @Test
    public void everyKeyTheCodeAsksForExists() throws IOException {
        final Set<String> known = all("").keySet();
        final Map<String, Set<String>> missing = askedInMain(ASKED, key -> !known.contains(key));
        Assert.assertTrue(missing.isEmpty(), "the code asks for keys no English bundle has: " + missing);
    }

    /** {@link #ASKED} reads the key of each way the code asks {@link Text} for a literal key. */
    @Test
    public void theAskedPatternSeesEveryWayOfAsking() {
        Assert.assertEquals(askedIn("Text.get(\"a.b\", x)"), List.of("a.b"));
        Assert.assertEquals(askedIn("Text.forLocale(reader.locale(), \"a.b\")"), List.of("a.b"));
        Assert.assertEquals(askedIn("Text.forKind(trip.getKind(), \"a.b\", left)"), List.of("a.b"));
        Assert.assertEquals(askedIn("Text.forKindIn(locale, kind,\n        \"a.b\")"), List.of("a.b"));
        Assert.assertEquals(askedIn("html(locale, Text.keyForKind(kind, \"a.b\"), who)"), List.of("a.b"));
        Assert.assertEquals(askedIn("Text.get(key)"), List.of(), "a key in a variable is not a literal");
    }

    /**
     * A sentence that has a wording for a kind of trip is never read the plain way in the code: {@code Text.get}
     * and {@code Text.forLocale} cannot find the wording, so a conference's mail or push would say "trip" with the
     * conference's words sitting unread in the bundle. The caller passes the trip's kind ({@code Text.forKind},
     * {@code forKindIn}, {@code keyForKind}); a caller with no trip passes a null kind, which reads the key.
     */
    @Test
    public void aSentenceWithAKindsWordingIsNeverReadThePlainWay() throws IOException {
        final Set<String> worded = new TreeSet<>();
        for (final String key : all("").keySet()) {
            final Matcher wording = KIND_WORDING.matcher(key);
            if (wording.matches() && BUILT_PREFIXES.stream().noneMatch(key::startsWith)) {
                worded.add(wording.group(1));
            }
        }
        final Map<String, Set<String>> plain = askedInMain(ASKED_PLAIN, worded::contains);
        Assert.assertEquals(plain, new TreeMap<>(STILL_PLAIN), "a key that has a wording for a kind of trip is"
                + " read with the trip's kind (Text.forKind, forKindIn, keyForKind), or a conference reads a"
                + " trip's words; the only plain reads are STILL_PLAIN's, none missing and none left over");
    }

    /** {@link #ASKED_PLAIN} sees each plain way of asking, and not a key that goes through the kind. */
    @Test
    public void thePlainPatternSeesEveryPlainWayOfAsking() {
        Assert.assertEquals(plainIn("Text.get(\"a.b\") + Text.forLocale(locale, \"c.d\", x)"), List.of("a.b", "c.d"));
        Assert.assertEquals(plainIn("MailTemplates.html(locale, \"a.b\", who)"), List.of("a.b"));
        Assert.assertEquals(plainIn("\"<p>\" + html(locale, \"a.b\") + word(locale, \"c.d\", n)"),
                List.of("a.b", "c.d"));
        Assert.assertEquals(plainIn("row(html, locale, \"a.b\", value)"), List.of("a.b"));
        Assert.assertEquals(plainIn("html(locale, Text.keyForKind(kind, \"a.b\"), who)"), List.of());
        Assert.assertEquals(plainIn("Text.forKindIn(locale, kind, \"a.b\") + Text.forKind(kind, \"c.d\")"),
                List.of());
    }

    private static List<String> plainIn(final String source) {
        return ASKED_PLAIN.matcher(source).results().map(asked -> asked.group(1)).toList();
    }

    /** Per source file of the main tree, the literal keys {@code asking} finds there that {@code wanted} picks. */
    private static Map<String, Set<String>> askedInMain(final Pattern asking, final Predicate<String> wanted)
            throws IOException {
        final Map<String, Set<String>> found = new TreeMap<>();
        try (Stream<Path> sources = Files.walk(MAIN)) {
            for (final Path source : sources.filter(file -> file.toString().endsWith(".java")).toList()) {
                final Matcher asked = asking.matcher(Files.readString(source, StandardCharsets.UTF_8));
                while (asked.find()) {
                    if (wanted.test(asked.group(1))) {
                        found.computeIfAbsent(MAIN.relativize(source).toString(), name -> new TreeSet<>())
                                .add(asked.group(1));
                    }
                }
            }
        }
        return found;
    }

    private static List<String> askedIn(final String source) {
        return ASKED.matcher(source).results().map(asked -> asked.group(1)).toList();
    }

    /**
     * A sentence worded for a kind of trip ({@code server.checkout.closedThisTrip.CONFERENCE}) is the same
     * sentence as its key: the key exists and takes the same arguments, or {@link Text#forKind} would hand the
     * conference's wording arguments it does not name. That each language has the wording is the next test's: it
     * is a key like any other.
     */
    @Test
    public void aKindsWordingHasItsKeyWithTheSameArguments() throws IOException {
        final Map<String, String> english = all("");
        final List<String> problems = new ArrayList<>();
        int wordings = 0;
        for (final Map.Entry<String, String> entry : english.entrySet()) {
            final Matcher wording = KIND_WORDING.matcher(entry.getKey());
            if (!wording.matches() || BUILT_PREFIXES.stream().anyMatch(entry.getKey()::startsWith)) {
                continue;
            }
            wordings++;
            final String plain = english.get(wording.group(1));
            if (plain == null) {
                problems.add(entry.getKey() + " has no key " + wording.group(1) + " to be a wording of");
            } else if (!argumentsOf(plain).equals(argumentsOf(entry.getValue()))) {
                problems.add(entry.getKey() + " takes " + argumentsOf(entry.getValue()) + ", its key takes "
                        + argumentsOf(plain));
            }
        }
        Assert.assertTrue(wordings > 0, "found no wording for a kind of trip at all; is KIND_WORDING right?");
        Assert.assertTrue(problems.isEmpty(), "wordings for a kind of trip that do not fit their key: " + problems);
    }

    /**
     * {@link Text#keyForKind} finds every wording the bundles hold, and only for the kind it is written for: the
     * check that the resolver and the bundles agree on how a wording is named.
     */
    @Test
    public void theResolverFindsEveryWordingTheBundlesHold() throws IOException {
        for (final String key : all("").keySet()) {
            final Matcher wording = KIND_WORDING.matcher(key);
            if (wording.matches() && BUILT_PREFIXES.stream().noneMatch(key::startsWith)) {
                final TripKind kind = kindSpelled(wording.group(2));
                Assert.assertEquals(Text.keyForKind(kind, wording.group(1)), key);
                Assert.assertEquals(Text.keyForKind(TripKind.PILGRIMAGE, wording.group(1)), wording.group(1));
                Assert.assertEquals(Text.keyForKind(null, wording.group(1)), wording.group(1));
            }
        }
    }

    /** The kind whose wordings end in {@code suffix}, by the resolver's own spelling ({@link Text#kindSuffix}). */
    private static TripKind kindSpelled(final String suffix) {
        return Arrays.stream(TripKind.values()).filter(kind -> Text.kindSuffix(kind).equals(suffix)).findFirst()
                .orElseThrow();
    }

    /**
     * A wording's key ends in ONE segment for the kind, letters and digits only (the key shape every bundle is
     * held to), and no two kinds share it: a kind added later, underscore or not, is spelled the same way by the
     * resolver and by the checks above because both ask {@link Text#kindSuffix}.
     */
    @Test
    public void everyKindIsSpelledAsOneKeySegmentOfItsOwn() {
        final List<String> suffixes = Arrays.stream(TripKind.values()).map(Text::kindSuffix).toList();
        Assert.assertTrue(suffixes.stream().allMatch(suffix -> suffix.matches("[A-Za-z0-9]+")), suffixes.toString());
        Assert.assertEquals(suffixes.stream().distinct().count(), suffixes.size(), suffixes.toString());
        Assert.assertEquals(Text.kindSuffix(TripKind.CONFERENCE), "CONFERENCE");
    }

    @Test
    public void everyKeyIsInItsOwnBundleAndEveryLanguageHasItWithTheSameArguments() throws IOException {
        final Map<String, String> english = all("");
        final List<String> problems = new ArrayList<>();
        english.keySet().stream().filter(key -> !KEY_SHAPE.matcher(key).matches())
                .forEach(key -> problems.add(key + " is not a dotted lowerCamel key"));
        for (final String tag : TRANSLATIONS) {
            final Map<String, String> translated = all(tag);
            for (final Map.Entry<String, String> source : english.entrySet()) {
                final String value = translated.get(source.getKey());
                if (value == null || value.isBlank()) {
                    problems.add(tag + " lacks " + source.getKey());
                } else if (!argumentsOf(source.getValue()).equals(argumentsOf(value))) {
                    problems.add(tag + " " + source.getKey() + " takes " + argumentsOf(value)
                            + ", English takes " + argumentsOf(source.getValue()));
                }
            }
            translated.keySet().stream().filter(key -> !english.containsKey(key))
                    .forEach(key -> problems.add(tag + " has " + key + ", which English does not"));
        }
        Assert.assertTrue(problems.isEmpty(), problems.size() + " bundle problems: " + problems);
    }

    @Test
    public void aCroatianCountHasItsThreeForms() throws IOException {
        final List<String> problems = all("hr").entrySet().stream()
                .filter(entry -> PLURAL.matcher(entry.getValue()).find())
                .filter(entry -> !List.of("one {", "few {", "other {").stream().allMatch(entry.getValue()::contains))
                .map(Map.Entry::getKey)
                .toList();
        Assert.assertTrue(problems.isEmpty(), "Croatian counts need one, few and other (1 dan, 2 dana, 5 dana): "
                + problems);
    }

    @Test
    public void everyMessageFormatsInEveryLanguage() throws IOException {
        // A pattern ICU cannot parse (an unbalanced brace, a stray quote before one) throws when it is USED,
        // on the one page that shows it. Format each once here instead, with a number for every argument.
        final List<String> problems = new ArrayList<>();
        for (final String tag : List.of("", "es", "hr")) {
            for (final Map.Entry<String, String> entry : all(tag).entrySet()) {
                try {
                    MessageText.format(entry.getValue(), java.util.Locale.forLanguageTag(tag.isEmpty() ? "en" : tag),
                            3, 3, 3, 3, 3, 3, 3, 3);
                } catch (final RuntimeException ex) {
                    problems.add(tag + " " + entry.getKey() + ": " + ex.getMessage());
                }
            }
        }
        Assert.assertTrue(problems.isEmpty(), "messages that do not format: " + problems);
    }

    /** Every key of one language ({@code tag} empty for English); a key outside its file's bundle fails here. */
    private static Map<String, String> all(final String tag) throws IOException {
        final Map<String, String> values = new TreeMap<>();
        if (!Files.isDirectory(BUNDLES)) {
            return values;
        }
        try (Stream<Path> files = Files.list(BUNDLES)) {
            for (final Path file : files.filter(path -> languageOf(path).equals(tag)).sorted().toList()) {
                final String bundle = file.getFileName().toString().replaceAll("(_[a-z]+)?\\.properties$", "");
                final Properties properties = new Properties();
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    properties.load(reader);
                }
                for (final String key : properties.stringPropertyNames()) {
                    Assert.assertTrue(key.startsWith(bundle + "."), file.getFileName() + ": " + key
                            + " does not start with its bundle's name");
                    values.put(key, properties.getProperty(key));
                }
            }
        }
        return values;
    }

    private static String languageOf(final Path file) {
        final String name = file.getFileName().toString();
        if (!name.endsWith(".properties")) {
            return "not-a-bundle";
        }
        final String base = name.substring(0, name.length() - ".properties".length());
        final int underscore = base.lastIndexOf('_');
        return underscore < 0 ? "" : base.substring(underscore + 1);
    }

    /** The names of a message's TOP-LEVEL arguments; a plural's branches are braces too, and differ by language. */
    private static Set<String> argumentsOf(final String pattern) {
        final Set<String> names = new TreeSet<>();
        int depth = 0;
        for (int at = 0; at < pattern.length(); at++) {
            final char c = pattern.charAt(at);
            if (c == '{') {
                final Matcher argument = ARGUMENT.matcher(pattern).region(at, pattern.length());
                if (depth == 0 && argument.lookingAt()) {
                    names.add(argument.group(1));
                }
                depth++;
            } else if (c == '}') {
                depth--;
            }
        }
        return names;
    }
}
