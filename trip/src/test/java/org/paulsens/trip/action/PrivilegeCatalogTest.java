package org.paulsens.trip.action;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Every privilege is one of the known ones, and every known one can be read about ({@code docs/privileges.md}):
 *
 * <ul>
 *   <li>each id in {@link PrivilegeCommands}' known sets has a display name and a description in English,
 *       Spanish and Croatian;</li>
 *   <li>each id constant on {@link PrivilegeCommands} is in a known set, so a constant cannot name a privilege
 *       no page lists;</li>
 *   <li>no main source hands a gate an id as a string literal, or as a constant of its own that holds one: a
 *       gate names a {@link PrivilegeCommands} constant, so the id it asks about is one of the above.</li>
 * </ul>
 *
 * <p>Why: nothing else fails. A gate that asks about an id nobody listed answers no for everybody but a site
 * administrator, and a privilege spelled as a bare string in a few classes works with no constant, no name and
 * no description. The pages are held to the same rule by the pages repo's {@code PrivilegeIdPolicyIT}, which
 * reads the ids from {@link PrivilegeCommands}' source.
 *
 * <p>What reads which language: a name or a description missing from the Spanish or Croatian bundle is read in
 * English, so the first test would pass on it. Each description key is therefore also looked for in every
 * language's own file; the name keys are private to the classes that hold them, and their presence in every
 * language is {@code i18n.BundlePolicyTest}'s rule for every key.
 */
public class PrivilegeCatalogTest {

    private static final Path MAIN = Path.of("src", "main", "java");
    private static final List<Locale> LANGUAGES = List.of(Locale.ENGLISH, Locale.of("es"), Locale.of("hr"));
    private static final SiteContext SHARED = SiteContext.shared("localhost");
    /** Constants on {@link PrivilegeCommands} that hold a string and are not an id. */
    private static final Set<String> NOT_AN_ID = Set.of("ACCOMMODATION_ROLE_NAME");
    /**
     * The methods that take a privilege id first ({@code Caller}, {@code PrivilegeCommands}, {@code OrgCommands}),
     * whatever the receiver is called (a {@code Caller} is as often {@code current}) and with none at all
     * ({@code orgsWithPriv} is called inside its own class).
     */
    private static final String GATE_CALL = "(?<![\\w])(?:check|checkHere|has|hasHere|holds|holdsAnywhere|hasPriv"
            + "|isInert|isEditorHere|orgsWithPriv)\\(\\s*";
    /** A gate handed a string literal. */
    private static final Pattern LITERAL_GATE = Pattern.compile(GATE_CALL + "\"[^\"]*\"");
    /** A gate handed a constant by its bare name, which is how a class names one of its own. */
    private static final Pattern CONSTANT_GATE = Pattern.compile(GATE_CALL + "([A-Z][A-Z0-9_]*)\\s*[,)]");
    /** A String constant holding a literal: {@code String CHAT_ADMIN_PRIV = "chatAdmin";}. */
    private static final Pattern LITERAL_CONSTANT =
            Pattern.compile("\\bString\\s+([A-Z][A-Z0-9_]*)\\s*=\\s*\"[^\"]*\"\\s*;");
    /** Where the id constants are declared as literals, and may be handed to a gate by their bare names. */
    private static final String ID_HOME = "org/paulsens/trip/action/PrivilegeCommands.java";
    /** {@code has} is also a JSON node's: the files where a literal handed to it is a field name, with the count. */
    private static final Map<String, Integer> NOT_A_GATE = Map.of(
            "org/paulsens/trip/migrate/LedgerData.java", 1,
            "org/paulsens/trip/migrate/ConferenceImportPlanner.java", 2);
    private static final Path BUNDLES = Path.of("src", "main", "resources", "i18n");

    private static final PrivilegeCommands PRIV = new PrivilegeCommands();

    /** The known ids by the kind of scope they are used with ({@link PrivilegeCommands#knownBases}). */
    private static Map<String, List<String>> known() {
        final Map<String, List<String>> byKind = new LinkedHashMap<>();
        for (final String kind : List.of("GLOBAL", "ORG", "TRIP", "ACCOMMODATION")) {
            byKind.put(kind, PRIV.knownBases(kind));
        }
        return byKind;
    }

    @Test
    public void everyKnownIdHasANameAndADescriptionInEveryLanguage() throws Exception {
        final List<String> missing = new ArrayList<>();
        for (final Locale language : LANGUAGES) {
            TenancyFixtures.onSite(SHARED, language, () -> missing.addAll(unnamedOrUndescribed(language)));
        }
        Assert.assertTrue(missing.isEmpty(), "Each privilege id needs a display name (OrgPrivNames, or "
                + "PrivilegeSummaries.GLOBAL_NAMES for a site-wide one) and a description "
                + "(feedback.privDesc.<id>) in en, es and hr: " + missing);
    }

    private static List<String> unnamedOrUndescribed(final Locale language) {
        final List<String> missing = new ArrayList<>();
        for (final Map.Entry<String, List<String>> kind : known().entrySet()) {
            for (final String base : kind.getValue()) {
                if (!says(PRIV.displayName(base, kind.getKey()), base)) {
                    missing.add(language + " name of " + kind.getKey() + " " + base);
                }
                if (!says(PRIV.baseDescription(base), base)) {
                    missing.add(language + " description of " + kind.getKey() + " " + base);
                }
            }
        }
        return missing;
    }

    /** Each language's OWN file holds every description: a key missing from one is otherwise read in English. */
    @Test
    public void everyDescriptionIsInEveryLanguagesOwnBundle() throws IOException {
        final List<String> missing = new ArrayList<>();
        for (final String file : List.of("feedback.properties", "feedback_es.properties", "feedback_hr.properties")) {
            final Properties bundle = new Properties();
            try (Reader reader = Files.newBufferedReader(BUNDLES.resolve(file), StandardCharsets.UTF_8)) {
                bundle.load(reader);
            }
            for (final List<String> bases : known().values()) {
                for (final String base : bases) {
                    if (bundle.getProperty("feedback.privDesc." + base, "").isBlank()) {
                        missing.add(file + ": feedback.privDesc." + base);
                    }
                }
            }
        }
        Assert.assertTrue(missing.isEmpty(), "A privilege's description is missing from a language: " + missing);
    }

    /** Whether {@code text} is words: not blank, not the id itself, and not the marker of a missing key. */
    private static boolean says(final String text, final String base) {
        return text != null && !text.isBlank() && !text.equals(base) && !text.contains("???");
    }

    /** The check must be able to fail: a name that is the id, a blank and a missing key all count as nothing. */
    @Test
    public void anIdShownAsItselfIsNotAName() {
        Assert.assertFalse(says("chatAdmin", "chatAdmin"));
        Assert.assertFalse(says(" ", "chatAdmin"));
        Assert.assertFalse(says(null, "chatAdmin"));
        Assert.assertFalse(says("???feedback.privDesc.chatAdmin???", "chatAdmin"));
        Assert.assertTrue(says("Chat Admin", "chatAdmin"));
        Assert.assertEquals(PRIV.displayName("neverAPrivilege", "GLOBAL"), "neverAPrivilege");
        Assert.assertEquals(PRIV.baseDescription("neverAPrivilege"), "");
    }

    @Test
    public void everyIdConstantIsInAKnownSet() throws IllegalAccessException {
        final Set<String> listed = new TreeSet<>();
        known().values().forEach(listed::addAll);
        final List<String> unlisted = new ArrayList<>();
        int constants = 0;
        for (final Field field : PrivilegeCommands.class.getDeclaredFields()) {
            final int modifiers = field.getModifiers();
            if (field.getType() != String.class || !Modifier.isPublic(modifiers) || !Modifier.isStatic(modifiers)
                    || !Modifier.isFinal(modifiers) || NOT_AN_ID.contains(field.getName())) {
                continue;
            }
            constants++;
            if (!listed.contains((String) field.get(null))) {
                unlisted.add(field.getName());
            }
        }
        Assert.assertEquals(constants, listed.size(), "one constant per known id, and one id per constant");
        Assert.assertTrue(unlisted.isEmpty(), "An id constant in no known set (GLOBAL_BASES, ORG_SCOPED_BASES, "
                + "TRIP_SCOPED_BASES, ACCOMMODATION_SCOPED_BASES) is a privilege no page offers: " + unlisted);
        for (final String retired : List.of("privilegeAdmin", "eventAdmin", "lodgingManager")) {
            Assert.assertFalse(listed.contains(retired), retired + " is retired (docs/privileges.md)");
        }
        Assert.assertTrue(PrivilegeCommands.GLOBAL_BASES.contains(PrivilegeCommands.CHAT_ADMIN));
    }

    @Test
    public void noGateIsHandedAnIdAsAStringLiteral() throws IOException {
        final List<String> offenders = new ArrayList<>();
        int sources = 0;
        try (Stream<Path> walk = Files.walk(MAIN)) {
            for (final Path source : walk.filter(path -> path.toString().endsWith(".java")).toList()) {
                sources++;
                final String file = MAIN.relativize(source).toString().replace('\\', '/');
                final List<String> found = literalGates(Files.readString(source, StandardCharsets.UTF_8),
                        ID_HOME.equals(file)).stream().map(gate -> file + ": " + gate).toList();
                if (found.size() != NOT_A_GATE.getOrDefault(file, 0)) {
                    offenders.addAll(found);
                }
            }
        }
        Assert.assertTrue(sources > 500, "the scan found only " + sources + " sources; is MAIN right?");
        Assert.assertTrue(offenders.isEmpty(), "Name the privilege by its PrivilegeCommands constant, never by a "
                + "string literal or a constant of the class's own that holds one (a misspelled or unlisted id "
                + "answers no for everybody, silently): " + offenders);
    }

    /**
     * Each gate call in {@code source} that is handed an id as a string: the literal itself, or a constant the
     * same file declares with a literal. A private {@code CHAT_ADMIN_PRIV = "chatAdmin"} handed to {@code has} is
     * the literal one step removed, and it is how an id stayed out of every list. A constant that is set from
     * {@code PrivilegeCommands.X} holds no literal and passes.
     *
     * @param idHome whether the source is where the id constants themselves are declared
     */
    private static List<String> literalGates(final String source, final boolean idHome) {
        final List<String> found = new ArrayList<>(LITERAL_GATE.matcher(source).results()
                .map(gate -> gate.group()).toList());
        if (!idHome) {
            final Set<String> literals = LITERAL_CONSTANT.matcher(source).results()
                    .map(constant -> constant.group(1)).collect(Collectors.toSet());
            CONSTANT_GATE.matcher(source).results().filter(gate -> literals.contains(gate.group(1)))
                    .forEach(gate -> found.add(gate.group()));
        }
        return found;
    }

    /** The pattern finds each shape it is for, whatever the receiver is called, and leaves a constant alone. */
    @Test
    public void theLiteralGatePatternFindsWhatItIsFor() {
        for (final String literal : List.of("priv.check(\"tripMgr\", tripId, me)", "caller.has(\"chatAdmin\")",
                "privileges().has(\"configAdmin\")", "commands.holds( \"tripView\", id, who)",
                "priv.checkHere(\"mediaAdmin\", me)", "org.holdsAnywhere(\"peopleAdmin\")",
                "current.has(\"chatAdmin\")", "caller().hasHere(\"emailAdmin\")",
                "caller.isEditorHere(\"mediaAdmin\")", "return !orgsWithPriv(\"peopleAdmin\").isEmpty();")) {
            Assert.assertEquals(literalGates(literal, false).size(), 1, literal);
        }
        for (final String fine : List.of("caller.has(PrivilegeCommands.TRIP_MGR, tripId)",
                "priv.check(name, null, userId)", "current.has(base, orgId)", "recheck(\"tripMgr\")")) {
            Assert.assertTrue(literalGates(fine, false).isEmpty(), fine);
        }
    }

    /** The shape the literal scan alone cannot see: the id in a constant of the class's own, handed to a gate. */
    @Test
    public void aLiteralBehindAConstantOfTheSameFileIsFound() {
        final String declared = "    private static final String CHAT_ADMIN_PRIV = \"chatAdmin\";\n"
                + "    private static final String CHAT_MGR_PRIV = PrivilegeCommands.CHAT_MGR;\n";
        final String asked = "        return caller.has(CHAT_ADMIN_PRIV) || caller.has(CHAT_MGR_PRIV, tripId);\n";
        Assert.assertEquals(literalGates(declared + asked, false), List.of("has(CHAT_ADMIN_PRIV)"),
                "the constant that holds a literal is found; the one set from PrivilegeCommands is not");
        Assert.assertEquals(literalGates(declared + "        return orgsWithPriv(CHAT_ADMIN_PRIV);\n", false),
                List.of("orgsWithPriv(CHAT_ADMIN_PRIV)"));
        Assert.assertEquals(literalGates(declared + "        return who.isEditorHere(CHAT_ADMIN_PRIV, site);\n",
                false), List.of("isEditorHere(CHAT_ADMIN_PRIV,"));
        Assert.assertTrue(literalGates(asked, false).isEmpty(), "a constant declared elsewhere is not judged");
        Assert.assertTrue(literalGates(declared + asked, true).isEmpty(),
                "PrivilegeCommands names its own id constants bare");
    }
}
