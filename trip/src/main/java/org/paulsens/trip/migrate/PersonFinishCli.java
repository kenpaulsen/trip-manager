package org.paulsens.trip.migrate;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.dynamo.DAO;

/**
 * The old-record finish's command line (person removal, "Existing orphans"); the account's script
 * ({@code ../medjugorje/scripts/finish-old-deleted.sh}) supplies the classpath, the profile, the region, the media
 * bucket's picture keys, and the cache clear between batches that makes an apply safe beside the running app.
 *
 * <pre>
 * plan   --pictures KEYS.txt --out PLAN.txt            reads only: every old record and what a run would do
 * apply  --pictures KEYS.txt --plan PLAN.txt           finishes the records PLAN.txt lists as ready, in its
 *        --saved DIR --actor EMAIL --yes               order, and no other; CANNOT BE UNDONE
 *        [--only ID[,ID...]] [--limit N]
 * verify --plan PLAN.txt                               reads only: did anything come back under a finished one
 * repair --plan PLAN.txt --actor EMAIL --yes           removes event notes and sign-ups written back under the
 *                                                      plan's finished records; nothing else, and no other record
 * </pre>
 * {@code KEYS.txt} holds the bucket's keys under {@code profilePics/}, one a line, and {@code #} lines that say
 * where the list came from. {@code PLAN.txt} is what the owner reads before an apply; it is never written over.
 * {@code DIR} receives each record's rows before its removal: personal data, the owner's alone, to be deleted once
 * the run is checked. {@code EMAIL} is the operator, a site admin of the target, named by every audit row.
 * Exit status: 0 done, 1 usage or a failure before any record was handled, 2 some records were left on purpose
 * (verify: some are not finished yet), 3 stopped on a record that did not finish cleanly (verify: something came
 * back; repair: something is still held), 4 stopped at the limit with planned records still to look at.
 */
public final class PersonFinishCli {
    private static final String USAGE = "usage: plan --pictures KEYS.txt --out PLAN.txt"
            + " | apply --pictures KEYS.txt --plan PLAN.txt --saved DIR --actor EMAIL --yes [--only ID[,ID...]]"
            + " [--limit N] | verify --plan PLAN.txt | repair --plan PLAN.txt --actor EMAIL --yes";

    /** The migration for an operator's address, or with none, for a command that only reads. */
    private final Function<String, PersonFinishMigration> migrations;
    private final PrintStream out;
    private final Supplier<Instant> clock;

    PersonFinishCli(final Function<String, PersonFinishMigration> migrations, final PrintStream out,
            final Supplier<Instant> clock) {
        this.migrations = migrations;
        this.out = out;
        this.clock = clock;
    }

    public static void main(final String[] args) {
        System.exit(new PersonFinishCli(PersonFinishCli::live, System.out, Instant::now).run(args));
    }

    private static PersonFinishMigration live(final String operator) {
        final DAO dao = DAO.getInstance();
        final PersonFinishMigration.Reads reads = new PersonFinishMigration.DaoReads(dao);
        return operator == null ? PersonFinishMigration.reading(reads, dao)
                : PersonFinishMigration.operatedBy(operator, reads, dao);
    }

    int run(final String[] args) {
        if (args.length == 0) {
            out.println(USAGE);
            return 1;
        }
        final Map<String, String> opts = CliArgs.options(args);
        try {
            return switch (args[0]) {
                case "plan" -> plan(opts);
                case "apply" -> apply(opts);
                case "verify" -> verify(opts);
                case "repair" -> repair(opts);
                default -> unknown(args[0]);
            };
        } catch (final IOException | RuntimeException ex) {
            out.println("ERROR: " + ex.getMessage());
            return 1;
        }
    }

    private int unknown(final String command) {
        out.println("Unknown command: " + command);
        out.println(USAGE);
        return 1;
    }

    /**
     * Every command runs as the system actor, never as the operator: the scans list every organization's trips,
     * and bound to a person they would be handed none. The migration binds the operator around each removal.
     */
    private static <T> T asSystem(final Supplier<T> command) {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(PersonFinishMigration.ACTOR))
                .call(command::get);
    }

    private int plan(final Map<String, String> opts) throws IOException {
        final Path file = CliArgs.path(opts, "out");
        if (Files.exists(file)) {
            throw new IllegalArgumentException(file + " exists; a plan is never written over (the owner may have"
                    + " read it). Name a new file.");
        }
        final PersonFinishMigration.Pictures pictures = pictures(opts);
        final PersonFinishMigration migration = migrations.apply(null);
        final List<String> lines = asSystem(() -> migration.planned(pictures, clock.get()));
        final Path dir = file.toAbsolutePath().getParent();
        if (dir != null) {
            LedgerFiles.dir(dir);
        }
        // The plan lists person ids: the file is the owner's alone, as every migration's output is.
        LedgerFiles.writeLines(file, lines);
        lines.forEach(out::println);
        return 0;
    }

    private int apply(final Map<String, String> opts) throws IOException {
        final PersonFinishMigration.Pictures pictures = pictures(opts);
        final Map<String, String> planned = planned(opts);
        final Path saved = CliArgs.path(opts, "saved");
        final String operator = opts.get("actor");
        CliArgs.requireYes(opts);
        final Map<String, String> chosen = only(opts, planned);
        final int limit = limit(opts.get("limit"));
        final PersonFinishMigration migration = migrations.apply(operator == null ? "" : operator);
        out.println("Applying as " + migration.actor().email() + ", started " + clock.get()
                + ". This cannot be undone; each record's rows are saved under " + saved + " first.");
        return asSystem(() -> migration.apply(pictures, chosen, limit, saved, out::println));
    }

    private int verify(final Map<String, String> opts) throws IOException {
        final Set<String> planned = planned(opts).keySet();
        final PersonFinishMigration migration = migrations.apply(null);
        return asSystem(() -> migration.verify(planned, out::println));
    }

    private int repair(final Map<String, String> opts) throws IOException {
        final Set<String> planned = planned(opts).keySet();
        final String operator = opts.get("actor");
        CliArgs.requireYes(opts);
        final PersonFinishMigration migration = migrations.apply(operator == null ? "" : operator);
        out.println("Repairing as " + migration.actor().email() + ", started " + clock.get() + ".");
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(PersonFinishMigration.ACTOR))
                .call(() -> migration.repair(planned, out::println));
    }

    /** Required by plan and apply, so that no run can skip the check it stands for. */
    private static PersonFinishMigration.Pictures pictures(final Map<String, String> opts) throws IOException {
        return PersonFinishMigration.pictures(Files.readAllLines(CliArgs.path(opts, "pictures")));
    }

    private static Map<String, String> planned(final Map<String, String> opts) throws IOException {
        return PersonFinishMigration.readyLines(Files.readAllLines(CliArgs.path(opts, "plan")));
    }

    /**
     * The planned records {@code --only} names, or all of them without it. An {@code --only} that names nobody
     * (a blank value, a shell variable that was empty) is refused: read as "no --only" it would finish every one.
     */
    private static Map<String, String> only(final Map<String, String> opts, final Map<String, String> planned) {
        if (!opts.containsKey("only")) {
            return planned;
        }
        final Set<String> ids = new LinkedHashSet<>();
        for (final String id : opts.get("only").split(",")) {
            if (!id.isBlank()) {
                ids.add(id.strip());
            }
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("--only names nobody; leave it out to finish every planned record.");
        }
        if (!planned.keySet().containsAll(ids)) {
            throw new IllegalArgumentException("--only names an id the plan does not list as ready.");
        }
        final Map<String, String> chosen = new LinkedHashMap<>(planned);
        chosen.keySet().retainAll(ids);
        return chosen;
    }

    private static int limit(final String value) {
        if (value == null) {
            return Integer.MAX_VALUE;
        }
        final int limit;
        try {
            limit = Integer.parseInt(value.strip());
        } catch (final NumberFormatException ex) {
            throw new IllegalArgumentException("--limit takes a number, not '" + value + "'.", ex);
        }
        if (limit < 1) {
            throw new IllegalArgumentException("--limit takes a number above zero.");
        }
        return limit;
    }
}
