package org.paulsens.trip.action;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The ratchet behind {@link PersonDataStore}: every table a DAO declares must say what removing a person does to
 * it. The admin delete fell behind because tables were added after it was written; a new table now fails here
 * until someone registers it ({@code docs/person-delete.md}).
 */
public class PersonDataRegistryTest {

    private static final Path DYNAMO = Path.of("src", "main", "java", "org", "paulsens", "trip", "dynamo");
    /** A table constant: {@code static final String SOMETHING_TABLE = "name";}. */
    private static final Pattern TABLE = Pattern.compile(
            "static\\s+final\\s+String\\s+[A-Z_]*TABLE\\s*=\\s*\"([a-z_]+)\"");

    @Test
    public void everyTableDeclaresWhatRemovalDoesToIt() throws IOException {
        final Set<String> declared = declaredTables();
        Assert.assertTrue(declared.size() > 30, "the scan found the DAOs' tables: " + declared);
        final Set<String> missing = new TreeSet<>();
        for (final String table : declared) {
            if (PersonDataStore.forTable(table) == null) {
                missing.add(table);
            }
        }
        Assert.assertTrue(missing.isEmpty(), "tables with no PersonDataStore entry (decide what removing a person"
                + " does to their rows, docs/person-delete.md): " + missing);
    }

    @Test
    public void everyEntryNamesATableThatExists() throws IOException {
        final Set<String> declared = declaredTables();
        final Set<String> stale = new TreeSet<>();
        for (final PersonDataStore store : PersonDataStore.values()) {
            if (!declared.contains(store.getTable())) {
                stale.add(store.getTable());
            }
            Assert.assertFalse(store.getReason().isBlank(), store + " needs a reason");
        }
        Assert.assertTrue(stale.isEmpty(), "registry entries for tables no DAO declares: " + stale);
        Assert.assertEquals(PersonDataStore.forTable("people"), PersonDataStore.PEOPLE);
        Assert.assertNull(PersonDataStore.forTable("no_such_table"));
        Assert.assertEquals(PersonDataStore.AIRPORTS.getFate(), PersonDataStore.Fate.NONE);
    }

    private static Set<String> declaredTables() throws IOException {
        final Set<String> out = new TreeSet<>();
        try (Stream<Path> files = Files.list(DYNAMO)) {
            for (final Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                final Matcher matcher = TABLE.matcher(Files.readString(file, StandardCharsets.UTF_8));
                while (matcher.find()) {
                    out.add(matcher.group(1));
                }
            }
        }
        return out;
    }
}
