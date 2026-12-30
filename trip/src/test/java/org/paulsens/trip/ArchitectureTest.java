package org.paulsens.trip;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The virtual-threads migration's end-state invariants, as greps that fail the build instead of a code-review
 * checklist that goes stale.
 *
 * <p>The architecture is blocking-first: every DAO, cache and client call blocks its (virtual) caller, and the
 * ONLY {@code CompletableFuture} in the main tree is Lettuce's, consumed inside {@code ValkeyCacheClient}'s
 * single await point. A new {@code join()} or CF import anywhere else is how the old world -- nested joins, an
 * unbounded rescue pool, actor loss across completion threads -- starts growing back.
 */
public class ArchitectureTest {

    private static final Path MAIN = Path.of("src", "main", "java");

    /** The one file allowed to touch CompletableFuture: the Lettuce await utility. */
    private static final String AWAIT_POINT = "cache/ValkeyCacheClient.java";

    private static List<Path> mainSources() throws IOException {
        try (Stream<Path> walk = Files.walk(MAIN)) {
            return walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }

    @Test
    public void theOnlyCompletableFutureIsTheLettuceAwaitPoint() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            if (source.toString().replace('\\', '/').endsWith(AWAIT_POINT)) {
                continue;
            }
            offenders.addAll(linesMatching(source, "import java.util.concurrent.CompletableFuture"));
        }
        Assert.assertEquals(offenders, List.of(),
                "CompletableFuture belongs ONLY in ValkeyCacheClient's await point; block on the caller instead");
    }

    /** {@code scope.join()} (StructuredTaskScope) and {@code thread.join(} are fine; future joins are not. */
    @Test
    public void noFutureIsEverJoined() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            for (final String hit : linesMatching(source, ".join()")) {
                if (!hit.contains("scope.join()")) {
                    offenders.add(hit);
                }
            }
        }
        Assert.assertEquals(offenders, List.of(),
                "join() is uninterruptible and belongs to the CF era; interruption must propagate");
    }

    @Test
    public void theRescuePoolStaysDead() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            offenders.addAll(linesMatching(source, "PersistenceExecutors"));
            offenders.addAll(linesMatching(source, "newCachedThreadPool"));
        }
        Assert.assertEquals(offenders, List.of(),
                "the unbounded platform pool (and its class of OOM) must not come back; spawn via TripThreads");
    }

    /**
     * Stripe keys travel per request ({@code RequestOptions.setApiKey}): one organization's key set on the
     * SDK's process-global {@code Stripe.apiKey} would bill or refund another organization's payers.
     */
    @Test
    public void stripeKeysAreNeverProcessGlobal() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            offenders.addAll(linesMatching(source, "Stripe.apiKey"));
            offenders.addAll(linesMatching(source, "Stripe.overrideApiBase"));
        }
        Assert.assertEquals(offenders, List.of(),
                "every Stripe call passes its organization's key in RequestOptions; never the global one");
    }

    /**
     * The EL evaluator ({@code com.sun.jsft.util.ELUtil}) runs whatever it is given with the full EL context:
     * static calls on {@code java.lang} included. Stored private notes (medjugorje#116) and the mail merge's text
     * (medjugorje#79) reached it, which was code execution for any trip member and any org {@code emailAdmin}.
     * Only these may use it, each on text that ships with the application, never text a person typed:
     * classpath mail templates with escaped scalar values, and one constant expression. The list is FILES, so it
     * stays this short: a whole bean on it would let a new evaluating method in that bean pass unseen (two
     * unused ones, {@code tripUtil.mapList} and {@code people.toSortedList}, were deleted for that reason). A new
     * user of the evaluator needs the same proof, and an entry here.
     */
    private static final List<String> EL_EVALUATOR_USERS =
            List.of("chat/MailTemplates.java", "action/TodoCommands.java");

    @Test
    public void storedOrTypedTextNeverReachesTheElEvaluator() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            final String path = source.toString().replace('\\', '/');
            if (EL_EVALUATOR_USERS.stream().noneMatch(path::endsWith)) {
                offenders.addAll(linesMatching(source, "ELUtil"));
                offenders.addAll(linesMatching(source, "createValueExpression"));
            }
        }
        Assert.assertEquals(offenders, List.of(),
                "personalize with {{token}} substitution (TokenText) instead of evaluating text as EL");
    }

    /**
     * {@code DAO.scanTable} is a strongly consistent scan of a WHOLE table, there for the one-time ledger
     * migration alone. Local mode answers it small, so a page or report that called it would pass every suite
     * and then scan the ledger on every production render; only its declaration and {@code migrate/} may name
     * it.
     */
    @Test
    public void theWholeTableScanStaysInTheMigration() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            final String path = source.toString().replace('\\', '/');
            if (!path.contains("/migrate/") && !path.endsWith("dynamo/DAO.java")) {
                offenders.addAll(linesMatching(source, "scanTable("));
            }
        }
        Assert.assertEquals(offenders, List.of(), "DAO.scanTable is for migrate/ only: never on a request path");
        Assert.assertEquals(linesMatching(MAIN.resolve("org/paulsens/trip/dynamo/DAO.java"), "scanTable(").size(), 1,
                "its declaration, and no caller inside the DAO facade either");
    }

    /**
     * "No trip" has ONE definition ({@code TransactionsCommands.isNoTrip}). A second, private one on the trip
     * pickers once disagreed with it about {@code "None"} and {@code " none"}, so the transaction editor's Trip
     * menu and its save rule answered differently for the same posted value.
     */
    @Test
    public void noTripHasOneDefinition() throws IOException {
        final List<String> definitions = new ArrayList<>();
        for (final Path source : mainSources()) {
            definitions.addAll(linesMatching(source, "boolean isNoTrip("));
            definitions.addAll(linesMatching(source, "String NO_TRIP ="));
        }
        Assert.assertEquals(definitions.size(), 2, "one isNoTrip and one NO_TRIP, both on TransactionsCommands: "
                + definitions);
        Assert.assertTrue(definitions.stream().allMatch(line -> line.contains("TransactionsCommands.java")),
                definitions.toString());
    }

    /** What the generic scheduler may not know about: the features it runs work for. */
    private static final List<String> NOT_THE_SCHEDULERS_BUSINESS = List.of(
            "import org.paulsens.trip.mail.", "import org.paulsens.trip.reminder.",
            "import org.paulsens.trip.chat.", "import org.paulsens.trip.action.",
            "import static org.paulsens.trip.mail.", "import static org.paulsens.trip.reminder.",
            "import static org.paulsens.trip.chat.", "import static org.paulsens.trip.action.");

    /**
     * {@code schedule/} runs jobs by a type key and a payload of ids, and nothing else ({@code docs/scheduler.md}).
     * The day it imports a mail, reminder, chat or action class it has become that feature's scheduler, and the
     * next thing that needs a timer (closing a registration, recomputing a bill, a purge) writes its own loop
     * again. Handlers depend on the scheduler, never the other way round.
     */
    @Test
    public void theSchedulerKnowsNothingAboutWhatItRuns() throws IOException {
        final List<String> offenders = new ArrayList<>();
        int scanned = 0;
        for (final Path source : mainSources()) {
            if (!source.toString().replace('\\', '/').contains("/org/paulsens/trip/schedule/")) {
                continue;
            }
            scanned++;
            for (final String needle : NOT_THE_SCHEDULERS_BUSINESS) {
                offenders.addAll(linesMatching(source, needle));
            }
        }
        Assert.assertTrue(scanned > 0, "the schedule package moved; this rule is scanning nothing");
        Assert.assertEquals(offenders, List.of(), "schedule/ imports nothing from mail, reminder, chat or action: "
                + "put the feature's logic in its JobHandler, in the feature's own package");
    }

    /**
     * The files allowed to read EVERY organization's trips at once ({@code OrgSet.all} under a
     * {@code SystemAuthority}; owner, 2026-12-01): the schedulers, Discover, account deletion and the migration
     * CLIs, plus the two classes that define the rule. A new cross-org reader needs a deliberate entry here.
     */
    private static final List<String> CROSS_ORG_READERS = List.of(
            "action/OrgSet.java",
            "action/SystemAuthority.java",
            "action/AccountDeletionCommands.java",
            // Removing a person, by themself or by an admin (docs/person-delete.md), must reach every trip.
            "action/PersonCascade.java",
            // A manager's delete of a family member is account deletion too: its guard must see every trip.
            "action/FamilyCommands.java",
            "chat/ChatDigestSender.java",
            "reminder/ReminderSweep.java",
            "site/DiscoverIndex.java",
            "migrate/HtmlCleanCli.java",
            "migrate/NoteElFlattenCli.java",
            "migrate/PersonFinishMigration.java",
            "migrate/PersonOrphanReport.java");

    /** Every spelling that reaches every organization: the set itself and each way to the authority it needs. */
    private static final List<String> CROSS_ORG_NEEDLES = List.of("OrgSet.all(", "SystemAuthority.background(",
            "SystemAuthority.discover(", "SystemAuthority.accountDeletion(", "SystemAuthority.siteAdmin(",
            "OrgSet::all", "OrgSet.background(");

    @Test
    public void everyReadAcrossEveryOrganizationIsAllowListed() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            final String path = source.toString().replace('\\', '/');
            if (CROSS_ORG_READERS.stream().anyMatch(path::endsWith)) {
                continue;
            }
            for (final String needle : CROSS_ORG_NEEDLES) {
                offenders.addAll(linesMatching(source, needle));
            }
        }
        Assert.assertEquals(offenders, List.of(), "a read of every organization's trips is the allow-listed "
                + "exception (CROSS_ORG_READERS); list by OrgSet.one, ofTrip, ofPerson or reachableHere instead");
    }

    /** A stream filter keeping one organization's trips: {@code .filter(t -> o.equals(t.getOrgId()))}. */
    private static final Pattern TRIP_LIST_ORG_FILTER = Pattern.compile(
            "\\.filter\\(\\s*\\(?\\s*(?:final\\s+Trip\\s+)?(\\w+)\\s*\\)?\\s*->[^;]*"
            + "(?:\\.equals\\(\\s*\\1\\.getOrgId\\(\\)\\s*\\)|\\b\\1\\.getOrgId\\(\\)\\.equals\\()");

    /**
     * A trip list filtered by its organization after the fact is the pattern this replaced (a site-wide window
     * filtered in memory, which dropped an org's older trips and leaked whenever a reader forgot the filter). A
     * list names its organizations ({@code DAO.listTrips} over an {@code OrgSet}); a per-trip check of one trip
     * against another (the copy menus' "same organization") is not a list filter and is not matched.
     */
    @Test
    public void noTripListIsFilteredByOrganizationInMemory() throws IOException {
        final Pattern looped = Pattern.compile("for \\(final Trip (\\w+) : [^)]*\\)\\s*\\{\\s*if \\([^{]*"
                + "(?:\\.equals\\(\\s*\\1\\.getOrgId\\(\\)\\s*\\)|\\b\\1\\.getOrgId\\(\\)\\.equals\\()");
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            final String code = codeOf(source);
            for (final Pattern pattern : List.of(TRIP_LIST_ORG_FILTER, looped)) {
                final Matcher hit = pattern.matcher(code);
                while (hit.find()) {
                    offenders.add(source + ": " + hit.group());
                }
            }
        }
        Assert.assertEquals(offenders, List.of(), "list trips through DAO.listTrips over an OrgSet, never a wider "
                + "list filtered by getOrgId()");
    }

    @Test
    public void theFilterPatternSeesTheOldShapes() {
        Assert.assertTrue(TRIP_LIST_ORG_FILTER.matcher(".filter(trip -> orgId.equals(trip.getOrgId()))").find());
        Assert.assertTrue(TRIP_LIST_ORG_FILTER.matcher(".filter(t -> t.getOrgId().equals(org))").find());
        Assert.assertFalse(TRIP_LIST_ORG_FILTER.matcher(".filter(item -> Objects.equals(item.getOrgId(), o))").find(),
                "a media item is not a trip list, and Objects.equals is not the shape");
    }

    /**
     * {@code OrgSet} has no public constructor: the only way to name organizations to a trip list is a factory
     * that checks the caller's authority first. {@code SystemAuthority} likewise.
     */
    @Test
    public void anOrgSetIsOnlyEverBuiltByAPermissionCheckedFactory() throws Exception {
        for (final Class<?> type : List.of(Class.forName("org.paulsens.trip.action.OrgSet"),
                Class.forName("org.paulsens.trip.action.SystemAuthority"))) {
            Assert.assertEquals(type.getConstructors().length, 0, type.getSimpleName() + ": no public constructor");
            for (final java.lang.reflect.Constructor<?> ctor : type.getDeclaredConstructors()) {
                Assert.assertTrue(java.lang.reflect.Modifier.isPrivate(ctor.getModifiers()),
                        type.getSimpleName() + " constructors are private: " + ctor);
            }
        }
    }

    /** There is no site-wide trip list left: every DAO method that answers trips takes an OrgSet. */
    @Test
    public void everyDaoTripListTakesAnOrgSet() throws Exception {
        final Class<?> orgSet = Class.forName("org.paulsens.trip.action.OrgSet");
        int lists = 0;
        for (final java.lang.reflect.Method method : Class.forName("org.paulsens.trip.dynamo.DAO").getMethods()) {
            if (method.getReturnType() == List.class && method.getGenericReturnType().getTypeName()
                    .equals("java.util.List<org.paulsens.trip.model.Trip>")) {
                lists++;
                Assert.assertTrue(List.of(method.getParameterTypes()).contains(orgSet),
                        method.getName() + " lists trips without naming its organizations");
            }
        }
        Assert.assertEquals(lists, 2, "listTrips and listTripsForPerson");
    }

    /** The one file that may spell "trim, then null when blank": the rule's own home. */
    private static final String TRIM_TO_NULL_HOME = "util/Util.java";

    /** A receiver with nothing done to it, up to its dot: {@code x.}, {@code node.asText().}, {@code a.b().}. */
    private static final String RECEIVER = "(?:\\w+(?:\\(\\))?\\.)+";

    /**
     * A null-safe blank test called as a HELPER on one argument: {@code isBlank(x)}, {@code Util.isEmpty(x)}, and
     * the bare {@code blank(x)} two classes define privately.
     */
    private static final String BLANK_HELPER = "\\b(?:is(?:Blank|Empty)|blank|empty)\\(([\\w.]+(?:\\(\\))?)\\)";

    /**
     * The spellings {@code Util.trimToNull} replaces, over code with its whitespace collapsed (so a wrapped
     * ternary is still one match). Each answers the receiver's own {@code trim()} and nothing more: a parse of
     * the trimmed text ({@code Person.Id.from(x.trim())}), a further call on it ({@code x.trim().toLowerCase()})
     * and a non-null fallback are other rules and stay legal.
     */
    private static final List<Pattern> INLINE_TRIM_TO_NULL = List.of(
            // (x == null || x.isBlank()) ? null : x.trim()
            Pattern.compile("is(?:Blank|Empty)\\(\\)\\)? \\? null : " + RECEIVER + "trim\\(\\)(?! ?\\.)"),
            // !x.isBlank() ? x.trim() : null
            Pattern.compile("! ?" + RECEIVER + "is(?:Blank|Empty)\\(\\)\\)? \\? " + RECEIVER
                    + "trim\\(\\) : null"),
            // if (x == null || x.isBlank()) { return null; } return x.trim();
            Pattern.compile("is(?:Blank|Empty)\\(\\)\\) \\{ return null; \\} return " + RECEIVER
                    + "trim\\(\\);"),
            // t = x.trim(); return t.isEmpty() ? null : t;
            Pattern.compile("(\\w+) = [^;]*\\.trim\\(\\); return \\1\\.is(?:Blank|Empty)\\(\\) \\? null : \\1;"),
            // t = x.trim(); if (t.isEmpty()) { return null; } return t;
            Pattern.compile("(\\w+) = [^;]*\\.trim\\(\\); if \\(\\1\\.is(?:Blank|Empty)\\(\\)\\) \\{ return null; \\} "
                    + "return \\1;"),
            // The same three through a private or shared helper, which the receiver forms above cannot see
            // (FamilyCommands kept one through four reviews): isBlank(x) ? null : x.trim()
            Pattern.compile(BLANK_HELPER + " \\? null : \\1\\.trim\\(\\)(?! ?\\.)"),
            // !isBlank(x) ? x.trim() : null
            Pattern.compile("! ?" + BLANK_HELPER + "\\)? \\? \\1\\.trim\\(\\) : null"),
            // if (isBlank(x)) { return null; } return x.trim();
            Pattern.compile(BLANK_HELPER + "\\) \\{ return null; \\} return \\1\\.trim\\(\\);"),
            // t = x == null ? null : x.trim(); return t == null || t.isEmpty() ? null : t;
            Pattern.compile("(\\w+) = [^;]*\\.trim\\(\\); return \\(?\\1 == null \\|\\| "
                    + "\\1\\.is(?:Blank|Empty)\\(\\)\\)? \\? null : \\1;"),
            // Optional.ofNullable(x).map(String::trim).filter(t -> !t.isEmpty()).orElse(null)
            Pattern.compile("\\.map\\(String::trim\\)\\.filter\\((\\w+) -> !\\1\\.is(?:Blank|Empty)\\(\\)\\)"
                    + "\\.orElse\\(null\\)"));

    /**
     * "Trimmed, or null when nothing is left" has ONE definition ({@code Util.trimToNull}). Inline copies test
     * blank BEFORE trimming, which answers {@code ""} for text of only control characters, and three reviews in
     * a row found more of them: a sweep by helper name misses a rule spelled as an expression. One such copy
     * normalized {@code MediaItem}'s org id while the library lookup it is compared with had moved to the helper.
     */
    @Test
    public void trimToNullHasOneDefinition() throws IOException {
        final List<String> offenders = new ArrayList<>();
        for (final Path source : mainSources()) {
            if (!source.toString().replace('\\', '/').endsWith(TRIM_TO_NULL_HOME)) {
                offenders.addAll(inlineTrimToNulls(source));
            }
        }
        // The offenders are in the message: TestNG reports two lists of different size by their sizes alone.
        Assert.assertEquals(offenders, List.of(),
                "call Util.trimToNull instead of spelling its rule inline: " + offenders);
    }

    /**
     * The ratchet's own patterns, on samples: the helper forms have no site left in the sources to prove them
     * on, and a pattern that matches nothing passes {@link #trimToNullHasOneDefinition} forever.
     */
    @Test
    public void theTrimToNullPatternsSeeTheHelperFormsAndLeaveOtherRulesAlone() {
        for (final String copy : List.of(
                "final String a = isBlank(email) ? null : email.trim();",
                "return Util.isEmpty(node.asText()) ? null : node.asText().trim();",
                "final String a = !isBlank(email) ? email.trim() : null;",
                "return (!isBlank(email)) ? email.trim() : null;",
                "if (isBlank(email)) { return null; } return email.trim();",
                "final String a = blank(email) ? null : email.trim();",
                "final String t = x == null ? null : x.trim(); return t == null || t.isEmpty() ? null : t;",
                "return Optional.ofNullable(x).map(String::trim).filter(t -> !t.isEmpty()).orElse(null);")) {
            Assert.assertEquals(trimToNullSpellings(copy).size(), 1, copy);
        }
        for (final String legal : List.of(
                "final String a = isBlank(email) ? null : email.trim().toLowerCase();",
                "return isBlank(id) ? null : Person.Id.from(id.trim());",
                "final Person.Sex parsed = isBlank(sex) ? null : Person.Sex.valueOf(sex);",
                "final String a = isBlank(email) ? null : other.trim();",
                "final String a = !isBlank(email) ? email.trim() : fallback;",
                "if (isBlank(email)) { return null; } return email.trim().toLowerCase();",
                "final String a = notblank(email) ? null : email.trim();",
                "return EmailAddresses.isValid(value) ? value.trim() : null;",
                "final String t = x == null ? null : x.trim(); return t == null || t.isEmpty() ? \"\" : t;",
                "return Optional.ofNullable(x).map(String::trim).filter(t -> !t.isEmpty()).orElse(\"\");")) {
            Assert.assertEquals(trimToNullSpellings(legal), List.of(), legal);
        }
    }

    private static List<String> inlineTrimToNulls(final Path source) throws IOException {
        return trimToNullSpellings(codeOf(source)).stream().map(hit -> source + " " + hit).toList();
    }

    private static List<String> trimToNullSpellings(final String code) {
        final List<String> hits = new ArrayList<>();
        for (final Pattern spelling : INLINE_TRIM_TO_NULL) {
            final Matcher matcher = spelling.matcher(code);
            while (matcher.find()) {
                hits.add(matcher.group());
            }
        }
        return hits;
    }

    /** A file's code as ONE line, comment lines dropped and whitespace runs collapsed. */
    private static String codeOf(final Path source) throws IOException {
        final StringBuilder code = new StringBuilder();
        for (final String raw : Files.readAllLines(source)) {
            final String line = raw.strip();
            if (!line.startsWith("*") && !line.startsWith("//") && !line.startsWith("/*")) {
                code.append(line.replaceAll("\\s+", " ")).append(' ');
            }
        }
        return code.toString();
    }

    /** The type of an injected field (or the class of an injected constructor), and a type looked up by hand. */
    private static final Pattern INJECTED = Pattern.compile("@Inject\\s+(?:@\\w+(?:\\([^)]*\\))?\\s+)*"
            + "(?:(?:private|protected|public|final)\\s+)*(\\w+)|\\bBeans\\.get\\((\\w+)\\.class\\)");
    private static final Pattern NAMED_SUBCLASS = Pattern.compile(
            "\\b(abstract\\s+)?class\\s+(\\w+)(?:<[^>]*>)?\\s+extends\\s+(\\w+)");

    /**
     * {@code beans.xml} discovers every class, so a named concrete class that extends a class somebody injects is
     * a second bean of that type: Weld then finds two candidates and the site does not start at all (WELD-001409),
     * which no unit test sees. It happened with a stand-in for {@code ProfilePhotoCommands} in a migration
     * (2026-12-30). A stand-in is an anonymous class (no bean), or the code takes an interface instead.
     */
    @Test
    public void noNamedClassExtendsAnInjectedBeanClass() throws IOException {
        final Map<Path, String> sources = new LinkedHashMap<>();
        for (final Path source : mainSources()) {
            sources.put(source, Files.readString(source));
        }
        final Set<String> injected = new HashSet<>();
        for (final String text : sources.values()) {
            final Matcher found = INJECTED.matcher(text);
            while (found.find()) {
                injected.add(found.group(1) != null ? found.group(1) : found.group(2));
            }
        }
        Assert.assertTrue(injected.contains("ProfilePhotoCommands"), "the scan no longer finds injected types");
        final List<String> offenders = new ArrayList<>();
        for (final Map.Entry<Path, String> source : sources.entrySet()) {
            final Matcher found = NAMED_SUBCLASS.matcher(source.getValue());
            while (found.find()) {
                if (found.group(1) == null && injected.contains(found.group(3))) {
                    offenders.add(source.getKey() + ": " + found.group(2) + " extends " + found.group(3));
                }
            }
        }
        Assert.assertEquals(offenders, List.of(), "a named concrete subclass of an injected bean class is a second "
                + "bean of that type and stops the site from starting (WELD-001409); use an anonymous class");
    }

    /** Matches CODE lines only: comments may (and do) name the banned things while explaining their absence. */
    private static List<String> linesMatching(final Path source, final String needle) throws IOException {
        final List<String> hits = new ArrayList<>();
        final List<String> lines = Files.readAllLines(source);
        for (int i = 0; i < lines.size(); i++) {
            final String line = lines.get(i).strip();
            if (line.startsWith("*") || line.startsWith("//") || line.startsWith("/*")) {
                continue;
            }
            if (line.contains(needle)) {
                hits.add(source + ":" + (i + 1) + " " + line);
            }
        }
        return hits;
    }
}
