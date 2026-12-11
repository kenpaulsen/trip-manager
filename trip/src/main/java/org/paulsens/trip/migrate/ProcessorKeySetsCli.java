package org.paulsens.trip.migrate;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.security.ProcessorSecrets;

/**
 * The processor key-set migration's command line ({@code docs/migrations/processor-key-sets.md}); the account's script
 * ({@code ../medjugorje/scripts/migrate-processor-keysets.sh}) supplies the classpath, the profile, the region and
 * the payment secret's name.
 *
 * <pre>
 * plan    --out PLAN.json                               reads only: the snapshot (fingerprints and the public ids,
 *                                                       never a secret) and what apply would do, printed
 * apply   [--prefer ID=live|test,...] [--dry-run]       BEFORE the deploy: copies into the test sets (adds only)
 * cleanup --snapshot PLAN.json [--prefer ...] [--dry-run]  AFTER the deploy: clears the primary fields apply settled
 * verify  --snapshot PLAN.json                          only the migration's own changes since the plan
 * </pre>
 * Exit status: 0 done, 1 usage or failure, 2 refused (nothing written), 3 a write failed or verify found a change.
 */
public final class ProcessorKeySetsCli {
    /** Who the audit trail names for this migration's config saves. */
    static final AuditActor ACTOR = new AuditActor("processor-key-sets migration", AuditActor.SYSTEM_ID);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ProcessorKeySetsMigration migration;
    private final BooleanSupplier secretsReadable;
    private final PrintStream out;

    /**
     * @param secretsReadable reads the payment secret afresh; false stops every command before it reads a config,
     *                        because an unreadable secret would otherwise look like one with nothing stored.
     */
    ProcessorKeySetsCli(final ProcessorKeySetsMigration migration, final BooleanSupplier secretsReadable,
            final PrintStream out) {
        this.migration = migration;
        this.secretsReadable = secretsReadable;
        this.out = out;
    }

    public static void main(final String[] args) {
        final ProcessorSecrets secrets = ProcessorSecrets.getInstance();
        System.exit(new ProcessorKeySetsCli(new ProcessorKeySetsMigration(ProcessorKeySetsCli::allConfigs,
                secrets, ProcessorKeySetsCli::save), secrets::readNow, System.out).run(args));
    }

    int run(final String[] args) {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(ACTOR)).call(() -> dispatch(args));
    }

    private int dispatch(final String[] args) {
        if (args.length == 0) {
            out.println("usage: plan --out PLAN.json | apply [--prefer ID=live|test,...] [--dry-run]"
                    + " | cleanup --snapshot PLAN.json [--prefer ...] [--dry-run] | verify --snapshot PLAN.json");
            return 1;
        }
        if (!secretsReadable.getAsBoolean()) {
            out.println("ERROR: the payment secret could not be read (TRIP_PAYMENT_SECRET, the region, the "
                    + "credentials); nothing was read or written.");
            return 1;
        }
        final Map<String, String> opts = CliArgs.options(args);
        final boolean dryRun = opts.containsKey("dry-run");
        try {
            return switch (args[0]) {
                case "plan" -> plan(CliArgs.path(opts, "out"));
                case "apply" -> print(migration.apply(prefer(opts.get("prefer")), dryRun));
                case "cleanup" -> print(migration.cleanup(snapshot(CliArgs.path(opts, "snapshot")),
                        prefer(opts.get("prefer")), dryRun));
                case "verify" -> print(migration.verify(snapshot(CliArgs.path(opts, "snapshot"))));
                default -> unknown(args[0]);
            };
        } catch (final IOException | RuntimeException ex) {
            out.println("ERROR: " + ex.getMessage());
            return 1;
        }
    }

    /** Writes the snapshot, never over an existing file: verify and cleanup compare against the FIRST plan. */
    private int plan(final Path file) throws IOException {
        if (Files.exists(file)) {
            throw new IllegalArgumentException(file + " exists; plan never overwrites the snapshot cleanup and "
                    + "verify compare against.");
        }
        final ProcessorKeySetsMigration.Plan plan = migration.plan();
        final Path dir = file.toAbsolutePath().getParent();
        if (dir != null) {
            LedgerFiles.dir(dir);
        }
        LedgerFiles.writeJson(file, plan.snapshot());
        plan.lines().forEach(out::println);
        out.println("Snapshot -> " + file);
        return 0;
    }

    /** {@code ID=live,ID2=test} into a map; refuses anything else. */
    static Map<String, ProcessorKeySetsMigration.Prefer> prefer(final String spec) {
        final Map<String, ProcessorKeySetsMigration.Prefer> prefer = new LinkedHashMap<>();
        if (spec == null || spec.isBlank()) {
            return prefer;
        }
        for (final String item : spec.split(",")) {
            final String[] parts = item.trim().split("=", 2);
            if (parts.length != 2 || parts[0].isBlank()) {
                throw new IllegalArgumentException("--prefer takes ID=live or ID=test, comma-separated: " + item);
            }
            prefer.put(parts[0].trim(),
                    ProcessorKeySetsMigration.Prefer.valueOf(parts[1].trim().toUpperCase(Locale.ROOT)));
        }
        return prefer;
    }

    private static Map<String, Object> snapshot(final Path file) throws IOException {
        return JSON.readValue(Files.readString(file), new TypeReference<Map<String, Object>>() { });
    }

    private int print(final ProcessorKeySetsMigration.Outcome outcome) {
        outcome.lines().forEach(out::println);
        return outcome.status();
    }

    private int unknown(final String command) {
        out.println("Unknown command: " + command);
        return 1;
    }

    /** Every organization's configs, read past every cache. */
    static List<PaymentProcessorConfig> allConfigs() {
        return DAO.getInstance().getOrganizations(Cached.NO).stream()
                .map(Organization::getId)
                .flatMap(orgId -> DAO.getInstance().getPaymentProcessorConfigs(orgId, Cached.NO).stream())
                .toList();
    }

    /** The DAO's versioned save; false when refused (a concurrent edit) or failed. */
    static boolean save(final PaymentProcessorConfig config) {
        try {
            return Boolean.TRUE.equals(DAO.getInstance().savePaymentProcessorConfig(config));
        } catch (final IOException | RuntimeException ex) {
            return false;
        }
    }
}
