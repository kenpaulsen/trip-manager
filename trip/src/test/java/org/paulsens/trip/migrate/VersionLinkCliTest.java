package org.paulsens.trip.migrate;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.PageTranslateCommands;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.ContentInstance;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/** The backfill's command line: plan, a dry and a real apply, a dry and a real rollback, each file mode 600. */
public class VersionLinkCliTest {

    private final ObjectMapper mapper = DAO.getInstance().getMapper();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    @BeforeClass
    public void templates() {
        VersionLinkMigrationTest.seedTemplates();
    }

    private int run(final HtmlCleanMigration.Rows rows, final String... args) {
        printed.reset();
        return new VersionLinkCli(mapper, rows, PageTranslateCommands::fieldsOf,
                new PrintStream(printed, true, StandardCharsets.UTF_8)).run(args);
    }

    private String printed() {
        return printed.toString(StandardCharsets.UTF_8);
    }

    private static String mode(final Path file) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
    }

    @Test
    public void planApplyAndRollBackThroughTheCommandLine() throws IOException {
        final Path dir = Files.createTempDirectory("vl-cli").resolve("run");
        final VersionLinkMigrationTest.Page page = new VersionLinkMigrationTest.Page(mapper, "page:shared:vl-cli");
        final ContentInstance[] pair = page.pair(page.key, page.es(), "ES Hero", 0, Map.of("body", "<p>ES Hi</p>"));
        final HtmlCleanCli.MemoryRows rows = new HtmlCleanCli.MemoryRows(Map.of(VersionLinkMigration.TABLE,
                page.stored));
        final Path map = Files.createTempFile("vl-map", ".json");
        mapper.writeValue(map.toFile(), page.mapping());

        Assert.assertEquals(run(rows, "plan", "--map", map.toString(), "--out", dir.toString()), 0, printed());
        Assert.assertTrue(printed().contains("LINK_CURRENT: 1"), printed());
        Assert.assertEquals(mode(dir), "rwx------");
        Assert.assertEquals(mode(dir.resolve(VersionLinkCli.PLAN_JSON)), "rw-------");
        Assert.assertTrue(Files.readString(dir.resolve(VersionLinkCli.PLAN_TXT)).contains(pair[1].getId()));
        final String plan = dir.resolve(VersionLinkCli.PLAN_JSON).toString();

        Assert.assertEquals(run(rows, "apply", "--plan", plan), 0, printed());
        Assert.assertTrue(printed().startsWith("DRY RUN"), printed());
        Assert.assertFalse(Files.exists(dir.resolve("applied.json")), "a dry run writes no report");
        Assert.assertEquals(rows.read(VersionLinkMigration.TABLE).get(pair[1].getId()),
                page.stored.get(pair[1].getId()));

        Assert.assertEquals(run(rows, "apply", "--plan", plan, "--yes"), 0, printed());
        final Path applied = dir.resolve("applied.json");
        Assert.assertEquals(mode(applied), "rw-------");
        final List<?> report = mapper.readValue(applied.toFile(), List.class);
        Assert.assertEquals(report.size(), 1);
        Assert.assertNotEquals(rows.read(VersionLinkMigration.TABLE).get(pair[1].getId()),
                page.stored.get(pair[1].getId()));

        Assert.assertEquals(run(rows, "apply", "--plan", plan, "--yes"), 2, "the row moved since the plan");
        Assert.assertTrue(printed().contains("REFUSED"), printed());
        Assert.assertTrue(Files.exists(dir.resolve("applied-2.json")), "an earlier report is never overwritten");

        Assert.assertEquals(run(rows, "rollback", "--report", applied.toString()), 0, printed());
        Assert.assertTrue(printed().startsWith("DRY RUN"), printed());
        Assert.assertEquals(run(rows, "rollback", "--report", applied.toString(), "--yes"), 0, printed());
        Assert.assertEquals(mode(dir.resolve("rolled-back.json")), "rw-------");
        Assert.assertEquals(rows.read(VersionLinkMigration.TABLE).get(pair[1].getId()),
                page.stored.get(pair[1].getId()));
        Assert.assertEquals(run(rows, "rollback", "--report", applied.toString(), "--yes"), 0, printed());
        Assert.assertTrue(printed().startsWith("Put back: 0 row(s)"), "a row back as it was is passed over");
        Assert.assertEquals(run(rows, "apply", "--plan", plan, "--yes"), 0, printed());
        final String linkedAgain = rows.read(VersionLinkMigration.TABLE).get(pair[1].getId());
        rows.replace(VersionLinkMigration.TABLE, pair[1].getId(),
                rows.read(VersionLinkMigration.TABLE).get(pair[1].getId()), linkedAgain.replace("ES Hero", "ES Hero!"));
        Assert.assertEquals(run(rows, "rollback", "--report", dir.resolve("applied-3.json").toString(), "--yes"), 2,
                "a row saved since the apply is refused");
        Assert.assertEquals(run(rows, "rollback", "--report", applied + "," + dir.resolve("applied-3.json")), 2,
                "several reports, comma separated");
        Assert.assertTrue(printed().contains("is linked, and not as these reports wrote it"), printed());
    }

    @Test
    public void usageAndMistakesExitOne() {
        final HtmlCleanCli.MemoryRows rows = new HtmlCleanCli.MemoryRows(Map.of());
        Assert.assertEquals(run(rows), 1);
        Assert.assertTrue(printed().startsWith("usage:"));
        Assert.assertEquals(run(rows, "verify"), 1);
        Assert.assertTrue(printed().contains("Unknown command"));
        Assert.assertEquals(run(rows, "plan", "--out", "/tmp/x"), 1);
        Assert.assertTrue(printed().contains("--map is required"), printed());
        Assert.assertEquals(run(rows, "apply", "--plan", "/no/such/plan.json"), 1);
        Assert.assertTrue(printed().startsWith("ERROR"), printed());
    }

    @Test
    public void aFreeNameSkipsTakenOnes() throws IOException {
        final Path dir = Files.createTempDirectory("vl-names");
        Assert.assertEquals(VersionLinkCli.freeName(dir, "applied"), dir.resolve("applied.json"));
        Files.writeString(dir.resolve("applied.json"), "[]");
        Files.writeString(dir.resolve("applied-2.json"), "[]");
        Assert.assertEquals(VersionLinkCli.freeName(dir, "applied"), dir.resolve("applied-3.json"));
    }
}
