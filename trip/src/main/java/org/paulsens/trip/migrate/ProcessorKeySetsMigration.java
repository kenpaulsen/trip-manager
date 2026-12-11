package org.paulsens.trip.migrate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.security.ProcessorSecrets;
import org.paulsens.trip.security.SecretHints;
import org.paulsens.trip.util.Util;

/**
 * The one-time move to the processor key sets' new meaning ({@code docs/migrations/processor-key-sets.md}). Until
 * 2026-12 a SANDBOX-mode config's PRIMARY set took test credentials for travelers' payments, beside a sandbox set
 * for payments admins; now the sandbox set is THE test set (both uses) and the primary set holds live credentials
 * only ({@link KeySet}). So for each SANDBOX-mode config whose primary set holds credentials:
 *
 * <ol>
 *   <li>{@code apply}, BEFORE the deploy, copies them into the test set where it is empty or equal. It only adds,
 *       so the old build (which reads the primary set for travelers) keeps working. A field where the two sets
 *       hold DIFFERENT values is a conflict: nothing is written anywhere until each such config is named with
 *       {@code --prefer <id>=live} (the primary's value wins, the keys travelers pay with today) or
 *       {@code =test} (the test set is kept).</li>
 *   <li>{@code cleanup}, AFTER the deploy, clears the primary fields it settled: a field is cleared only when its
 *       value is still the one the plan fingerprinted, and the test set holds the same value or (the config
 *       named {@code =test}) a value of its own. A live Stripe key is never touched (an admin may have pasted one
 *       since).</li>
 * </ol>
 *
 * <p>LIVE-mode configs are never touched, and neither is a Stripe config whose primary set already holds live keys.
 * Every secret write goes through {@link ProcessorSecrets#put}, which merges into a fresh read of the whole secret
 * and touches only the config it names, so no other organization's credentials can be lost. Nothing here prints a
 * secret: the plan records a {@link SecretHints} mask and a SHA-256 fingerprint of each value.
 */
public final class ProcessorKeySetsMigration {
    /** The public id field of both sets. */
    static final String CLIENT_ID = "clientId";
    /** The six fields, by their snapshot names: what the plan fingerprints and verify compares. */
    static final List<String> FIELDS = List.of("live.clientId", "test.clientId", KeySet.LIVE.secretField(),
            KeySet.TEST.secretField(), KeySet.LIVE.webhookField(), KeySet.TEST.webhookField());

    private final Supplier<List<PaymentProcessorConfig>> configs;
    private final ProcessorSecrets secrets;
    private final Predicate<PaymentProcessorConfig> saver;

    /**
     * @param configs every organization's configs, read fresh (no cache).
     * @param secrets the payment secret store.
     * @param saver   saves a config row (the DAO's versioned save); false when it was refused.
     */
    public ProcessorKeySetsMigration(final Supplier<List<PaymentProcessorConfig>> configs,
            final ProcessorSecrets secrets, final Predicate<PaymentProcessorConfig> saver) {
        this.configs = configs;
        this.secrets = secrets;
        this.saver = saver;
    }

    /** Which side wins a conflicting field of one config. */
    public enum Prefer { LIVE, TEST }

    /** What happens to one config. */
    enum Verdict {
        /** Mode LIVE: its primary set is already live credentials. */
        LIVE_MODE,
        /** Nothing in its primary set (or a type with no credentials): nothing to move. */
        NOTHING,
        /** A Stripe primary set that already holds a live key: the new meaning already, left alone. */
        LIVE_KEYS,
        /** Its primary set's credentials belong in the test set. */
        MOVE
    }

    /** One command's printed lines and exit status (0 done, 2 refused with nothing written, 3 a write failed). */
    public record Outcome(List<String> lines, int status) {
    }

    /** The plan: the snapshot to write, and what it says in words. */
    public record Plan(Map<String, Object> snapshot, List<String> lines, int conflicts) {
    }

    // ------------------------------------------------------------------ plan

    /** Reads only: every config, its fields as masks and fingerprints, and what apply would do. */
    public Plan plan() {
        final Map<String, Object> entries = new LinkedHashMap<>();
        final List<String> lines = new ArrayList<>();
        int conflicts = 0;
        for (final PaymentProcessorConfig config : configs.get()) {
            final Map<String, String> values = values(config);
            final Verdict verdict = verdict(config, values);
            final List<String> conflicting = verdict == Verdict.MOVE ? conflicts(values) : List.of();
            conflicts += conflicting.isEmpty() ? 0 : 1;
            entries.put(config.getId().getValue(), entry(config, values, verdict, conflicting));
            lines.add(describe(config, values, verdict, conflicting));
        }
        lines.add(entries.size() + " config(s); " + conflicts + " with conflicting values (name each with --prefer "
                + "<configId>=live or =test before apply).");
        final Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("configs", entries);
        return new Plan(snapshot, lines, conflicts);
    }

    private Map<String, Object> entry(final PaymentProcessorConfig config, final Map<String, String> values,
            final Verdict verdict, final List<String> conflicting) {
        final Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("orgId", config.getOrgId() == null ? null : config.getOrgId().getValue());
        entry.put("label", config.getLabel());
        entry.put("type", config.getType() == null ? null : config.getType().name());
        entry.put("mode", config.getMode().name());
        entry.put("verdict", verdict.name());
        entry.put("conflicts", conflicting);
        final Map<String, String> prints = new LinkedHashMap<>();
        FIELDS.forEach(field -> prints.put(field, fingerprint(values.get(field))));
        entry.put("fingerprints", prints);
        // The public ids themselves (not secrets): cleanup empties the primary one in the config row, and a rollback
        // to a build that still reads it for Sandbox-mode travelers needs it put back from here.
        final Map<String, String> publicIds = new LinkedHashMap<>();
        publicIds.put("live.clientId", values.get("live.clientId"));
        publicIds.put("test.clientId", values.get("test.clientId"));
        entry.put("publicIds", publicIds);
        return entry;
    }

    private static String describe(final PaymentProcessorConfig config, final Map<String, String> values,
            final Verdict verdict, final List<String> conflicting) {
        final StringBuilder line = new StringBuilder(config.getId().getValue()).append(" (")
                .append(config.getLabel()).append(", ").append(config.getType()).append(", ")
                .append(config.getMode()).append("): ").append(verdict);
        for (final String field : FIELDS) {
            final String hint = field.endsWith(CLIENT_ID) ? values.get(field) : SecretHints.mask(values.get(field));
            line.append("\n    ").append(field).append(" = ").append(hint == null ? "-" : hint);
        }
        if (!conflicting.isEmpty()) {
            line.append("\n    CONFLICT in ").append(String.join(", ", conflicting));
        }
        return line.toString();
    }

    // ------------------------------------------------------------------ apply

    /**
     * Copies each MOVE config's primary values into its test set. Refused, with nothing written, while any MOVE
     * config has a conflicting field that {@code prefer} does not settle.
     */
    public Outcome apply(final Map<String, Prefer> prefer, final boolean dryRun) {
        final List<String> lines = new ArrayList<>();
        final List<PaymentProcessorConfig> moving = moving(prefer, lines);
        if (moving == null) {
            return new Outcome(lines, 2);
        }
        int failures = 0;
        for (final PaymentProcessorConfig config : moving) {
            failures += copyIntoTest(config, prefer.get(config.getId().getValue()), dryRun, lines) ? 0 : 1;
        }
        lines.add((dryRun ? "Dry run: nothing written. " : "") + moving.size() + " config(s) to move; "
                + failures + " write(s) failed.");
        return new Outcome(lines, failures == 0 ? 0 : 3);
    }

    /** The MOVE configs, or null (with each unsettled one listed) when a conflict is not settled by prefer. */
    private List<PaymentProcessorConfig> moving(final Map<String, Prefer> prefer, final List<String> lines) {
        final List<PaymentProcessorConfig> moving = new ArrayList<>();
        boolean refused = false;
        for (final PaymentProcessorConfig config : configs.get()) {
            final Map<String, String> values = values(config);
            if (verdict(config, values) != Verdict.MOVE) {
                continue;
            }
            final List<String> conflicting = conflicts(values);
            if (!conflicting.isEmpty() && !prefer.containsKey(config.getId().getValue())) {
                lines.add("REFUSED " + config.getId().getValue() + " (" + config.getLabel() + "): "
                        + String.join(", ", conflicting) + " differ between the sets; name it with --prefer");
                refused = true;
            }
            moving.add(config);
        }
        if (refused) {
            lines.add("Nothing written.");
            return null;
        }
        return moving;
    }

    private boolean copyIntoTest(final PaymentProcessorConfig config, final Prefer prefer, final boolean dryRun,
            final List<String> lines) {
        final String id = config.getId().getValue();
        final Map<String, String> values = values(config);
        final boolean primaryWins = prefer != Prefer.TEST;
        final String pub = values.get("live.clientId");
        final boolean copyPub = !blank(pub) && (blank(values.get("test.clientId")) || primaryWins);
        final Map<String, String> secretCopies = new LinkedHashMap<>();
        for (final KeySetPair pair : KeySetPair.SECRETS) {
            final String live = values.get(pair.live());
            if (!blank(live) && (blank(values.get(pair.test())) || primaryWins)) {
                secretCopies.put(pair.test(), live);
            }
        }
        if (copyPub && !pub.equals(values.get("test.clientId"))) {
            lines.add(id + ": test.clientId <- " + pub);
            if (!dryRun) {
                config.getSandboxPublicConfig().put(CLIENT_ID, pub);
                if (!saver.test(config)) {
                    lines.add(id + ": FAILED to save the config row; its secrets were not touched");
                    return false;
                }
            }
        }
        secretCopies.entrySet().removeIf(copy -> copy.getValue().equals(values.get(copy.getKey())));
        if (secretCopies.isEmpty()) {
            lines.add(id + ": secrets already in place");
            return true;
        }
        secretCopies.forEach((field, value) -> lines.add(copyLine(id, field, value, values.get(field))));
        if (!dryRun && !secrets.put(id, secretCopies)) {
            lines.add(id + ": FAILED to write the secrets (the store could not be read or written; nothing lost)");
            return false;
        }
        return true;
    }

    /**
     * One copied secret, in words. A webhook secret that REPLACES another names the one it replaced: that is a
     * second endpoint on the same URL in Stripe's test dashboard, which must then be deleted there (its events will
     * fail their signature check).
     */
    private static String copyLine(final String id, final String field, final String value, final String replaced) {
        final String line = id + ": " + field + " <- " + SecretHints.mask(value);
        if (blank(replaced)) {
            return line;
        }
        return line + " (replaces " + SecretHints.mask(replaced) + (field.equals(KeySet.TEST.webhookField())
                ? ": delete the Stripe test-mode webhook endpoint whose signing secret ends like that)" : ")");
    }

    // ------------------------------------------------------------------ cleanup

    /**
     * Clears the primary fields apply settled, on SANDBOX-mode configs: each field only when its value is still the
     * one the plan fingerprinted and the test set holds the same value, or any value when the config is named
     * {@code =test}. A field whose test slot is empty is never cleared.
     */
    public Outcome cleanup(final Map<String, Object> snapshot, final Map<String, Prefer> prefer,
            final boolean dryRun) {
        final Map<String, Map<String, Object>> planned = planned(snapshot);
        final List<String> lines = new ArrayList<>();
        int failures = 0;
        int cleaned = 0;
        for (final PaymentProcessorConfig config : configs.get()) {
            final Map<String, Object> entry = planned.get(config.getId().getValue());
            if (entry == null || config.getMode() != PaymentProcessorConfig.ProcessorMode.SANDBOX
                    || !Verdict.MOVE.name().equals(entry.get("verdict"))) {
                continue;
            }
            final List<String> clear = toClear(config, entry, prefer.get(config.getId().getValue()));
            if (clear.isEmpty()) {
                continue;
            }
            cleaned++;
            failures += clearPrimary(config, clear, dryRun, lines) ? 0 : 1;
        }
        lines.add((dryRun ? "Dry run: nothing written. " : "") + cleaned + " config(s) cleaned; " + failures
                + " write(s) failed.");
        return new Outcome(lines, failures == 0 ? 0 : 3);
    }

    @SuppressWarnings("unchecked")
    private List<String> toClear(final PaymentProcessorConfig config, final Map<String, Object> entry,
            final Prefer prefer) {
        final Map<String, String> before = (Map<String, String>) entry.get("fingerprints");
        final Map<String, String> values = values(config);
        final List<String> clear = new ArrayList<>();
        for (final KeySetPair pair : KeySetPair.ALL) {
            final String live = values.get(pair.live());
            final boolean unchanged = !blank(live) && fingerprint(live).equals(before.get(pair.live()));
            final String test = values.get(pair.test());
            // Even under =test, a field is settled only when the test slot holds something: after a failed apply
            // write the primary is the ONLY copy, and clearing it would leave the config with neither.
            final boolean settled = live != null && !blank(test) && (live.equals(test) || prefer == Prefer.TEST);
            if (unchanged && settled && !isLiveStripeKey(config, live)) {
                clear.add(pair.live());
            }
        }
        return clear;
    }

    private boolean clearPrimary(final PaymentProcessorConfig config, final List<String> clear,
            final boolean dryRun, final List<String> lines) {
        final String id = config.getId().getValue();
        clear.forEach(field -> lines.add(id + ": clear " + field));
        if (dryRun) {
            return true;
        }
        if (clear.contains("live.clientId")) {
            config.getPublicConfig().put(CLIENT_ID, "");
            if (!saver.test(config)) {
                lines.add(id + ": FAILED to save the config row; its secrets were not touched");
                return false;
            }
        }
        final Map<String, String> blanks = new LinkedHashMap<>();
        clear.stream().filter(field -> !field.endsWith(CLIENT_ID)).forEach(field -> blanks.put(field, ""));
        if (!blanks.isEmpty() && !secrets.put(id, blanks)) {
            lines.add(id + ": FAILED to clear the secrets (nothing lost)");
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ verify

    /**
     * Compares every config with the plan's fingerprints. The only changes allowed are the migration's own, on the
     * configs the plan said to move: a test field now holding the primary's planned value, a primary field cleared
     * while the test set holds a value. Anything else is reported, and the status is 3.
     */
    @SuppressWarnings("unchecked")
    public Outcome verify(final Map<String, Object> snapshot) {
        final Map<String, Map<String, Object>> planned = planned(snapshot);
        final List<String> lines = new ArrayList<>();
        int unexpected = 0;
        for (final PaymentProcessorConfig config : configs.get()) {
            final Map<String, Object> entry = planned.get(config.getId().getValue());
            if (entry == null) {
                lines.add(config.getId().getValue() + ": new since the plan (not checked)");
                continue;
            }
            final boolean moved = Verdict.MOVE.name().equals(entry.get("verdict"));
            final List<String> problems = changes(values(config), (Map<String, String>) entry.get("fingerprints"),
                    moved);
            unexpected += problems.size();
            problems.forEach(problem -> lines.add(config.getId().getValue() + ": UNEXPECTED " + problem));
        }
        lines.add(unexpected == 0 ? "Verified: only the migration's own changes." : unexpected + " unexpected "
                + "change(s).");
        return new Outcome(lines, unexpected == 0 ? 0 : 3);
    }

    private static List<String> changes(final Map<String, String> now, final Map<String, String> before,
            final boolean moved) {
        final List<String> problems = new ArrayList<>();
        for (final KeySetPair pair : KeySetPair.ALL) {
            final String liveNow = fingerprint(now.get(pair.live()));
            final String testNow = fingerprint(now.get(pair.test()));
            final String liveBefore = before.get(pair.live());
            final String testBefore = before.get(pair.test());
            final boolean testOk = testNow.equals(testBefore) || (moved && testNow.equals(liveBefore));
            final boolean liveOk = liveNow.equals(liveBefore) || (moved && liveNow.isEmpty() && !testNow.isEmpty());
            if (!testOk) {
                problems.add(pair.test() + " changed");
            }
            if (!liveOk) {
                problems.add(pair.live() + " changed");
            }
        }
        return problems;
    }

    // ------------------------------------------------------------------ shared

    /** The pairs of fields that move: each primary (live) field and its test counterpart. */
    record KeySetPair(String live, String test) {
        static final List<KeySetPair> SECRETS = List.of(
                new KeySetPair(KeySet.LIVE.secretField(), KeySet.TEST.secretField()),
                new KeySetPair(KeySet.LIVE.webhookField(), KeySet.TEST.webhookField()));
        static final List<KeySetPair> ALL = List.of(new KeySetPair("live.clientId", "test.clientId"),
                SECRETS.get(0), SECRETS.get(1));
    }

    /** The six fields' values (null when absent): the public ids from the row, the rest from the secret. */
    private Map<String, String> values(final PaymentProcessorConfig config) {
        final Map<String, String> stored = secrets.get(config.getId().getValue());
        final Map<String, String> values = new LinkedHashMap<>();
        values.put("live.clientId", Util.trimToNull(KeySet.LIVE.publicId(config)));
        values.put("test.clientId", Util.trimToNull(KeySet.TEST.publicId(config)));
        FIELDS.stream().filter(field -> !field.endsWith(CLIENT_ID))
                .forEach(field -> values.put(field, Util.trimToNull(stored.get(field))));
        return values;
    }

    static Verdict verdict(final PaymentProcessorConfig config, final Map<String, String> values) {
        if (config.getMode() == PaymentProcessorConfig.ProcessorMode.LIVE) {
            return Verdict.LIVE_MODE;
        }
        final boolean primaryEmpty = blank(values.get("live.clientId"))
                && blank(values.get(KeySet.LIVE.secretField())) && blank(values.get(KeySet.LIVE.webhookField()));
        if (primaryEmpty || config.getType() == null || config.getType() == ProcessorType.FAKE) {
            return Verdict.NOTHING;
        }
        if (isLiveStripeKey(config, values.get("live.clientId"))
                || isLiveStripeKey(config, values.get(KeySet.LIVE.secretField()))) {
            return Verdict.LIVE_KEYS;
        }
        return Verdict.MOVE;
    }

    /** The fields where both sets hold a value and the values differ. */
    private static List<String> conflicts(final Map<String, String> values) {
        return KeySetPair.ALL.stream()
                .filter(pair -> !blank(values.get(pair.live())) && !blank(values.get(pair.test()))
                        && !values.get(pair.live()).equals(values.get(pair.test())))
                .map(KeySetPair::live).toList();
    }

    private static boolean isLiveStripeKey(final PaymentProcessorConfig config, final String value) {
        return config.getType() == ProcessorType.STRIPE && value != null && value.contains("_live_");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> planned(final Map<String, Object> snapshot) {
        final Object entries = snapshot.get("configs");
        if (!(entries instanceof Map)) {
            throw new IllegalArgumentException("The snapshot holds no 'configs': give the file plan wrote.");
        }
        return (Map<String, Map<String, Object>>) entries;
    }

    /** SHA-256 of a value, hex; "" for none. Never the value: the snapshot may be read by anyone with the file. */
    static String fingerprint(final String value) {
        if (blank(value)) {
            return "";
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.trim().getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is missing from this JVM", ex);
        }
    }

    private static boolean blank(final String value) {
        return value == null || value.isBlank();
    }
}
