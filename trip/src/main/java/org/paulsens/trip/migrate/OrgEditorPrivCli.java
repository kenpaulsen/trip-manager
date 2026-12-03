package org.paulsens.trip.migrate;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;

/**
 * The org editor privilege migration's command line ({@code docs/migrations/org-editor-privs.md}); the account's
 * script ({@code ../medjugorje/scripts/migrate-org-editor-privs.sh}) supplies the classpath, the profile and the
 * region.
 *
 * <pre>
 * plan    --out MAP.csv                           reads only: MAP.csv (one row per old org holder) and
 *                                                 MAP-allowlists.csv (the allow-lists that offer an old base)
 * apply   --mapping MAP.csv [--allowlists L.csv]  grants what the edited mapping says, stores the lists
 *         [--dry-run]
 * cleanup --mapping MAP.csv [--dry-run]           deletes the old org-scoped rows once nobody loses access
 * </pre>
 * Exit status: 0 done, 1 usage or failure, 2 refused (nothing written), 3 some writes failed (others were made).
 */
public final class OrgEditorPrivCli {
    private final OrgEditorPrivMigration migration;
    private final PrintStream out;

    OrgEditorPrivCli(final OrgEditorPrivMigration migration, final PrintStream out) {
        this.migration = migration;
        this.out = out;
    }

    public static void main(final String[] args) {
        System.exit(new OrgEditorPrivCli(new OrgEditorPrivMigration(
                () -> DAO.getInstance().getOrganizations(Cached.NO)), System.out).run(args));
    }

    /**
     * Runs one command as {@link OrgEditorPrivMigration#ACTOR}: bound here so that every audited write, the
     * privilege delete (which reads the bound actor) included, names the migration instead of nobody.
     */
    int run(final String[] args) {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(OrgEditorPrivMigration.ACTOR))
                .call(() -> dispatch(args));
    }

    private int dispatch(final String[] args) {
        if (args.length == 0) {
            out.println("usage: plan --out MAP.csv | apply --mapping MAP.csv [--allowlists L.csv] [--dry-run]"
                    + " | cleanup --mapping MAP.csv [--dry-run]");
            return 1;
        }
        final Map<String, String> opts = CliArgs.options(args);
        final boolean dryRun = opts.containsKey("dry-run");
        try {
            return switch (args[0]) {
                case "plan" -> plan(CliArgs.path(opts, "out"));
                case "apply" -> print(migration.apply(read(CliArgs.path(opts, "mapping")),
                        opts.containsKey("allowlists") ? read(CliArgs.path(opts, "allowlists")) : null, dryRun));
                case "cleanup" -> print(migration.cleanup(read(CliArgs.path(opts, "mapping")), dryRun));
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

    private static String read(final Path file) throws IOException {
        return Files.readString(file);
    }

    /**
     * Writes the two CSVs, each the owner's alone. Never over an existing file: the mapping is edited by hand
     * between plan and apply, and a second plan run by mistake would silently throw those edits away.
     */
    private int plan(final Path mapping) throws IOException {
        final Path lists = allowListsBeside(mapping);
        for (final Path file : List.of(mapping, lists)) {
            if (Files.exists(file)) {
                throw new IllegalArgumentException(file + " exists; plan never overwrites (it may hold your edits).");
            }
        }
        final OrgEditorPrivMigration.Plan plan = migration.plan();
        final Path dir = mapping.toAbsolutePath().getParent();
        if (dir != null) {
            LedgerFiles.dir(dir);
        }
        LedgerFiles.write(mapping, plan.mappingCsv());
        LedgerFiles.write(lists, plan.allowListCsv());
        out.println("Old org-scoped holders: " + plan.holders() + " -> " + mapping);
        out.println("Allow-lists to rewrite: " + plan.allowLists() + " -> " + lists);
        out.println("Holders who are not members of the organization (proposed none: they lose the grant at cleanup): "
                + plan.notMembers().size());
        plan.notMembers().forEach(line -> out.println("  " + line));
        out.println("Edit 'proposed' (webdev, editor or none) and 'jsWebDev' (blank or yes); add rows for anyone else."
                + " The files hold person ids: keep them outside the repositories.");
        return 0;
    }

    /** {@code MAP.csv} gives {@code MAP-allowlists.csv}, in the same directory. */
    static Path allowListsBeside(final Path mapping) {
        // A root path has no file name; callers always pass a file, so "" just keeps SpotBugs honest.
        final Path file = mapping.getFileName();
        final String name = file == null ? "" : file.toString();
        final String stem = name.toLowerCase(Locale.ROOT).endsWith(".csv")
                ? name.substring(0, name.length() - ".csv".length()) : name;
        return mapping.resolveSibling(stem + "-allowlists.csv");
    }

    private int print(final OrgEditorPrivMigration.Outcome outcome) {
        outcome.lines().forEach(out::println);
        return outcome.status();
    }
}
