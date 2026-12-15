package org.paulsens.trip.schedule;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The handlers a task can run, by {@link JobHandler#type}. Filled explicitly at startup: nothing is discovered,
 * so what a release can run is what its startup code names.
 */
public final class JobHandlers {
    private final Map<String, JobHandler> byType = new ConcurrentHashMap<>();

    /** @throws IllegalStateException when the type is already taken: two handlers would race for the same jobs. */
    public JobHandlers register(final JobHandler handler) {
        if (byType.putIfAbsent(handler.type(), handler) != null) {
            throw new IllegalStateException("A handler for '" + handler.type() + "' is already registered");
        }
        return this;
    }

    /**
     * Empty for a type this task does not know. That is ordinary during a rolling deploy, when a newer task has
     * scheduled something an older one cannot run yet, so the caller leaves such a job alone.
     */
    public Optional<JobHandler> find(final String type) {
        return Optional.ofNullable((type == null) ? null : byType.get(type));
    }

    public List<RecurringJobHandler> recurring() {
        return byType.values().stream()
                .filter(RecurringJobHandler.class::isInstance)
                .map(RecurringJobHandler.class::cast)
                .toList();
    }

    /** Every registered type, sorted, for a log line. */
    public List<String> types() {
        return byType.keySet().stream().sorted().toList();
    }
}
