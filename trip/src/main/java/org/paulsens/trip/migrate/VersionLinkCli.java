package org.paulsens.trip.migrate;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import org.paulsens.trip.action.PageTranslateCommands;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Placeholder;

/**
 * The command line of the version-link backfill ({@link VersionLinkMigration},
 * {@code docs/migrations/version-links.md}); the account's script supplies the classpath, the profile, the region
 * and the mapping file.
 *
 * <pre>
 * plan     --map FILE --out DIR        reads only: DIR/plan.json (every row with its verdict and the three values
 *                                      a link would write) and DIR/plan.txt (the counts and one line per row)
 * apply    --plan FILE [--yes]         without --yes, says what it would write; with it, writes each planned link
 *                                      to a row still exactly as planned. The report (before and after text of
 *                                      every row, recorded BEFORE its write) is DIR/applied.json, beside the plan;
 *                                      a name already used gets -2, -3, ... A version is written whole or not at
 *                                      all: every row of it is checked first, and a refusal part way puts back the
 *                                      rows of it already written
 * rollback --report FILE[,FILE...] [--yes]
 *                                      without --yes, says what it would put back; with it, puts back each row's
 *                                      text from before the apply, version by version, only while every linked
 *                                      row of the version is exactly as a report wrote it (pass every applied*.json
 *                                      of the run; rolled-back.json beside the first, each row recorded before
 *                                      its write)
 * </pre>
 * Exit status: 0 done, 1 usage or failure, 2 a row was refused (changed since it was planned or applied, or saved
 * by someone while the run wrote).
 *
 * <p>Every file holds production content: it is written mode 600, in a directory only its operator can read
 * (the wrapper script makes it), never in a repository.
 */
public final class VersionLinkCli {
    static final String PLAN_JSON = "plan.json";
    static final String PLAN_TXT = "plan.txt";
    static final String APPLIED = "applied";
    static final String ROLLED_BACK = "rolled-back";
    private static final String JSON = ".json";
    private static final TypeReference<List<VersionLinkMigration.Applied>> APPLIED_LIST = new TypeReference<>() { };

    private final ObjectMapper mapper;
    private final HtmlCleanMigration.Rows rows;
    private final VersionLinkMigration migration;
    private final PrintStream out;

    VersionLinkCli(final ObjectMapper mapper, final HtmlCleanMigration.Rows rows,
            final Function<ContentInstance, List<Placeholder>> fields, final PrintStream out) {
        this.mapper = mapper;
        this.rows = rows;
        this.migration = new VersionLinkMigration(mapper, fields);
        this.out = out;
    }

    public static void main(final String[] args) {
        System.exit(new VersionLinkCli(DAO.getInstance().getMapper(), new HtmlCleanCli.DaoRows(),
                PageTranslateCommands::fieldsOf, System.out).run(args));
    }

    int run(final String[] args) {
        if (args.length == 0) {
            out.println("usage: plan --map FILE --out DIR | apply --plan FILE [--yes] | rollback --report"
                    + " FILE[,FILE...] [--yes]");
            return 1;
        }
        final Map<String, String> opts = CliArgs.options(args);
        try {
            return switch (args[0]) {
                case "plan" -> plan(CliArgs.path(opts, "map"), CliArgs.path(opts, "out"));
                case "apply" -> apply(CliArgs.path(opts, "plan"), opts.containsKey("yes"));
                case "rollback" -> rollback(reports(CliArgs.path(opts, "report").toString()),
                        opts.containsKey("yes"));
                default -> unknown(args[0]);
            };
        } catch (final IOException | RuntimeException ex) {
            out.println("ERROR: " + ex.getMessage());
            return 1;
        }
    }

    private int unknown(final String command) {
        out.println("Unknown command: " + command);
        return 1;
    }

    private int plan(final Path map, final Path dir) throws IOException {
        final VersionLinkMigration.Mapping mapping = mapper.readValue(map.toFile(),
                VersionLinkMigration.Mapping.class);
        final VersionLinkMigration.Plan plan = migration.plan(mapping, rows.read(VersionLinkMigration.TABLE));
        LedgerFiles.dir(dir);
        LedgerFiles.writeJson(dir.resolve(PLAN_JSON), plan);
        final List<String> lines = new ArrayList<>(summary(plan));
        plan.rows().forEach(row -> lines.add(line(row)));
        LedgerFiles.writeLines(dir.resolve(PLAN_TXT), lines);
        summary(plan).forEach(out::println);
        out.println("Plan written to " + dir.resolve(PLAN_JSON) + " and " + PLAN_TXT + ". Nothing was written in"
                + " the table.");
        return 0;
    }

    private static List<String> summary(final VersionLinkMigration.Plan plan) {
        final List<String> lines = new ArrayList<>();
        lines.add("Rows: " + plan.rows().size());
        plan.counts().forEach((verdict, count) -> lines.add("  " + verdict + ": " + count));
        lines.add("  of the links: reconstructed (no script stamp) "
                + count(plan, row -> "reconstructed".equals(row.writtenFrom()))
                + ", stamp and reconstruction disagree " + count(plan, VersionLinkMigration.Planned::stampMismatch)
                + ", respelled " + count(plan, VersionLinkMigration.Planned::respelled)
                + ", no translatable field " + count(plan, VersionLinkMigration.Planned::noFields)
                + ", would read corrected by hand " + count(plan, VersionLinkMigration.Planned::corrected));
        return lines;
    }

    private static long count(final VersionLinkMigration.Plan plan,
            final Predicate<VersionLinkMigration.Planned> test) {
        return plan.rows().stream().filter(row -> row.verdict().links()).filter(test).count();
    }

    private static String line(final VersionLinkMigration.Planned row) {
        return String.join("  ", row.verdict().name(), String.valueOf(row.versionKey()), row.versionId(),
                "from " + row.sourceId(), row.verdict().links() ? "template:" + row.templateId() : "",
                row.corrected() ? "CORRECTED-BY-HAND" : "", row.stampMismatch() ? "STAMP-MISMATCH" : "",
                row.reason() == null ? "" : "held back by " + row.reason());
    }

    private int apply(final Path planFile, final boolean write) throws IOException {
        final VersionLinkMigration.Plan plan = mapper.readValue(planFile.toFile(), VersionLinkMigration.Plan.class);
        final Path report = write ? freeName(dirOf(planFile), APPLIED) : null;
        final List<VersionLinkMigration.Applied> written = new ArrayList<>();
        if (write) {
            LedgerFiles.writeJson(report, written);
        }
        final VersionLinkMigration.Outcome outcome = migration.apply(plan, rows, write,
                applied -> record(report, written, applied));
        return finish(outcome, write ? "Written" : "DRY RUN, nothing written. Would write", report);
    }

    /** The reports a rollback reads: one, or several separated by commas (an apply finished by a second one). */
    private static List<Path> reports(final String value) {
        return Arrays.stream(value.split(",")).map(String::strip).filter(name -> !name.isEmpty()).map(Path::of)
                .toList();
    }

    private int rollback(final List<Path> reportFiles, final boolean write) throws IOException {
        final List<VersionLinkMigration.Applied> applied = new ArrayList<>();
        for (final Path file : reportFiles) {
            applied.addAll(mapper.readValue(file.toFile(), APPLIED_LIST));
        }
        final Path report = write ? freeName(dirOf(reportFiles.get(0)), ROLLED_BACK) : null;
        final List<VersionLinkMigration.Applied> restored = new ArrayList<>();
        if (write) {
            LedgerFiles.writeJson(report, restored);
        }
        final VersionLinkMigration.Outcome outcome = migration.rollback(applied, rows, write,
                row -> record(report, restored, row));
        return finish(outcome, write ? "Put back" : "DRY RUN, nothing written. Would put back", report);
    }

    private int finish(final VersionLinkMigration.Outcome outcome, final String verb, final Path report) {
        out.println(verb + ": " + outcome.done().size() + " row(s)");
        outcome.done().forEach(row -> out.println("  " + row.versionId()));
        outcome.refused().forEach(why -> out.println("REFUSED " + why));
        if (report != null) {
            out.println("Report: " + report);
        }
        return outcome.refused().isEmpty() ? 0 : 2;
    }

    /** Adds one row to the report on disk BEFORE it is written: a write whose answer is lost is still named. */
    private void record(final Path report, final List<VersionLinkMigration.Applied> written,
            final VersionLinkMigration.Applied applied) {
        written.add(applied);
        try {
            LedgerFiles.writeJson(report, written);
        } catch (final IOException ex) {
            throw new UncheckedIOException("Cannot update the report " + report, ex);
        }
    }

    private static Path dirOf(final Path file) {
        final Path parent = file.toAbsolutePath().getParent();
        return parent == null ? Path.of(".") : parent;
    }

    /** {@code base.json} in {@code dir}, or the first of {@code base-2.json}, {@code base-3.json}, ... not taken. */
    static Path freeName(final Path dir, final String base) {
        Path candidate = dir.resolve(base + JSON);
        for (int n = 2; Files.exists(candidate); n++) {
            candidate = dir.resolve(base + "-" + n + JSON);
        }
        return candidate;
    }
}
