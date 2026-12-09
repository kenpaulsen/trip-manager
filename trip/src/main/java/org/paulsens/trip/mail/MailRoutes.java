package org.paulsens.trip.mail;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.OrgSendingAddress;
import org.paulsens.trip.action.PageFeedback;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.dynamo.MailRouteDAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.util.TripThreads;

/**
 * Keeps the inbound forwarding table ({@code mail_routes}, {@link MailRouteDAO}) in step with the organizations:
 * every address {@link OrgSendingAddress#inboundRoutes} says should be forwarded has a row, and nothing else does
 * (docs/org-admin.md, "The organization's sending address"). The receiving side (private infrastructure) rebuilds
 * its SES rule from the table and reports back in the table's status row, which this class reads for the site
 * admins' panel and for the account's static forwarding names that no alias may take ({@link #staticLocalParts}).
 *
 * <p>Runs after every organization save ({@code DAO.saveOrganization}) and once at startup, in the background and
 * single-flight ({@link #requestReconcile}); a site admin can also run it on demand ({@link #publishNow}). Local
 * mode runs it inline, so tests and webtests see the table settle before the save returns.
 *
 * <p>Weld's instance and {@link #getInstance()}'s are different objects (the DAO and the startup listener reach
 * this without a CDI container), so everything that must be one per JVM lives in one shared {@code State}.
 *
 * <p>No method here may be named like a setter ({@code put*}, {@code remove*}, {@code set*}, ...): SpotBugs takes
 * such a name to mean the class is mutable, and then flags {@link #getInstance()} handing out its one instance
 * (MS_EXPOSE_REP).
 */
@Slf4j
@Named("mailRoutes")
@ApplicationScoped
public class MailRoutes {
    /** How long the static forwarding names are trusted before the status row is read again. */
    static final Duration STATIC_PARTS_TTL = Duration.ofMinutes(10);
    /** Admin-page times: language-neutral ISO, as docs/i18n.md allows on an admin page. */
    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
            .withZone(ZoneOffset.UTC);

    private static final State SHARED = new State();
    /** After {@link #SHARED}, which the constructor reads. */
    private static final MailRoutes INSTANCE = new MailRoutes();

    private final Store store;
    private final Supplier<List<Organization>> organizations;
    private final Function<List<Organization>, Map<String, OrgSendingAddress.Route>> routesOf;
    private final BooleanSupplier inline;
    private final Consumer<Runnable> spawner;
    private final LongSupplier clock;
    private final Supplier<Caller> caller;
    private final State state;

    public MailRoutes() {
        this(new DaoStore(), MailRoutes::storedOrganizations, MailRoutes::forwardedRoutes, LocalMode::isLocal,
                MailRoutes::spawn, System::currentTimeMillis, Caller::current, SHARED);
    }

    /**
     * Test seam: the table, every organization, the routes a list of organizations wants, whether to run inline
     * (local mode), how a background run starts, the clock, who is asking, and a fresh {@code State}.
     */
    MailRoutes(final Store store, final Supplier<List<Organization>> organizations,
            final Function<List<Organization>, Map<String, OrgSendingAddress.Route>> routesOf,
            final BooleanSupplier inline, final Consumer<Runnable> spawner, final LongSupplier clock,
            final Supplier<Caller> caller, final State state) {
        this.store = store;
        this.organizations = organizations;
        this.routesOf = routesOf;
        this.inline = inline;
        this.spawner = spawner;
        this.clock = clock;
        this.caller = caller;
        this.state = state;
    }

    /**
     * How the DAO, the startup listener and {@code OrgSendingAddress} reach this without CDI: one instance, over
     * the same shared state as Weld's, so there is no second single-flight to keep apart.
     */
    public static MailRoutes getInstance() {
        return INSTANCE;
    }

    // ------------------------------------------------------------------ reconcile

    /**
     * Asks for a reconcile without waiting for it: at most one runs at a time, and any number of requests while
     * one runs make exactly one more run, which sees every change they were made for. Local mode runs it inline.
     * Never throws and never blocks the caller (an organization save).
     */
    public void requestReconcile() {
        if (inline.getAsBoolean()) {
            reconcile();
            return;
        }
        state.dirty.set(true);
        startDrainIfIdle();
    }

    private void startDrainIfIdle() {
        if (!state.running.compareAndSet(false, true)) {
            return;
        }
        try {
            spawner.accept(this::drain);
        } catch (final RuntimeException ex) {
            state.running.set(false);
            log.error("Unable to start the mail route reconcile", ex);
        }
    }

    private void drain() {
        try {
            while (state.dirty.getAndSet(false)) {
                reconcile();
            }
        } finally {
            state.running.set(false);
        }
        // A request that landed after the last check but before the release found the flight still running.
        if (state.dirty.get()) {
            startDrainIfIdle();
        }
    }

    /**
     * Brings the table in step now and answers what it did, which is also remembered for the panel. Puts the
     * routes that are new or whose target or organization changed, and deletes those no longer wanted. Never
     * throws: a failure is logged at ERROR and remembered. One run at a time, so a site admin's Resync and a
     * background run never interleave their diffs.
     */
    public Run reconcile() {
        try {
            // Reach the datastore BEFORE taking the lock: the DAO's first touch seeds local mode, which saves
            // organizations, which reconcile; a thread seeding while another held the lock would deadlock.
            store.open();
        } catch (final RuntimeException ex) {
            return failed(ex);
        }
        synchronized (state) {
            try {
                final Run run = apply();
                state.lastRun = run;
                return run;
            } catch (final RuntimeException ex) {
                return failed(ex);
            }
        }
    }

    private Run failed(final RuntimeException ex) {
        log.error("Unable to bring the mail forwarding routes in step with the organizations", ex);
        final Run run = new Run(clock.getAsLong(), false, 0, 0, List.of());
        state.lastRun = run;
        return run;
    }

    private Run apply() {
        // The status first: the account's static names decide which aliases may exist at all.
        state.memo = new Memo(partsOf(store.status()), clock.getAsLong());
        final List<Organization> orgs = organizations.get();
        final Map<String, OrgSendingAddress.Route> desired = routesOf.apply(orgs);
        final Map<String, MailRouteDAO.RouteRow> stored = store.list().stream()
                .collect(Collectors.toMap(MailRouteDAO.RouteRow::address, Function.identity(), (a, b) -> a));
        if (orgs.isEmpty() && !stored.isEmpty()) {
            // Organizations are never deleted, so no organizations at all is a read that failed quietly (a cache
            // answering an empty hash), and acting on it would delete every route in the table.
            throw new IllegalStateException("No organizations were read; leaving the mail routes as they are");
        }
        final Tally tally = new Tally();
        desired.forEach((address, route) -> syncRoute(address, route, stored.get(address), orgs, tally));
        stored.values().stream()
                .filter(row -> !desired.containsKey(row.address()))
                .forEach(row -> dropRoute(row, tally));
        return new Run(clock.getAsLong(), true, tally.written, tally.removed, List.copyOf(tally.refused));
    }

    private void syncRoute(final String address, final OrgSendingAddress.Route route,
            final MailRouteDAO.RouteRow row, final List<Organization> orgs, final Tally tally) {
        if (row != null && route.orgId().equals(row.orgId()) && route.target().equals(row.target())) {
            return;
        }
        boolean added = row == null;
        if (!added && !route.orgId().equals(row.orgId()) && released(row, orgs)) {
            // Its owner gave the address up (a slug or custom From changed); free it before the new claim, or the
            // one-owner condition would keep the old organization's row, and its mail, forever.
            dropRoute(row, tally);
            added = true;
        }
        if (!store.put(address, route.orgId(), route.target())) {
            tally.refused.add(address);
            return;
        }
        tally.written++;
        if (added) {
            audit("Mail forwarding route added: " + address, route.orgId());
        }
    }

    /** Whether the organization holding {@code row} no longer wants its address (or no longer exists). */
    private boolean released(final MailRouteDAO.RouteRow row, final List<Organization> orgs) {
        return orgs.stream()
                .filter(org -> org.getId() != null && org.getId().getValue().equals(row.orgId()))
                .findFirst()
                .map(owner -> !routesOf.apply(List.of(owner)).containsKey(row.address()))
                .orElse(true);
    }

    private void dropRoute(final MailRouteDAO.RouteRow row, final Tally tally) {
        store.delete(row.address());
        tally.removed++;
        audit("Mail forwarding route removed: " + row.address(), row.orgId());
    }

    /**
     * One audit record per address that appears or disappears (a changed target is not one: the set of
     * forwarded addresses is what an organization's trail should show). Stamped with the organization it
     * belongs to, so it lands in that organization's trail whichever site the request came in on.
     */
    private static void audit(final String message, final String orgId) {
        Audit.builder(AuditAction.ORGANIZATION, AuditOutcome.SUCCESS)
                .actor(actor())
                .target(AuditEventBuilder.TARGET_ORGANIZATION, orgId)
                .org(orgId)
                .message(message)
                .log();
    }

    private static AuditActor actor() {
        final AuditActor current = AuditActor.current();
        return current.isKnown() ? current : AuditActor.system();
    }

    // ------------------------------------------------------------------ status

    /** The sync Lambda's last report, or empty when there is none or it cannot be read (logged). */
    public Optional<MailRouteDAO.SyncStatus> status() {
        try {
            return store.status();
        } catch (final RuntimeException ex) {
            log.warn("Unable to read the mail route status", ex);
            return Optional.empty();
        }
    }

    /**
     * The account's static forwarding names on the base domain, lowercased, from the status row: reserved, so no
     * alias may become one. Read at most once per {@link #STATIC_PARTS_TTL}, an empty or failed read included,
     * because {@code OrgSendingAddress} asks for every alias it computes; empty when there is no status, and the
     * last good answer when a read fails.
     */
    public Set<String> staticLocalParts() {
        final Memo memo = state.memo;
        if (memo != null && clock.getAsLong() - memo.loadedAt() < STATIC_PARTS_TTL.toMillis()) {
            return memo.parts();
        }
        Set<String> parts;
        try {
            parts = partsOf(store.status());
        } catch (final RuntimeException ex) {
            log.warn("Unable to read the static mail forwarding names; keeping the last ones", ex);
            parts = (memo == null) ? Set.of() : memo.parts();
        }
        state.memo = new Memo(parts, clock.getAsLong());
        return parts;
    }

    private static Set<String> partsOf(final Optional<MailRouteDAO.SyncStatus> status) {
        return status.map(MailRouteDAO.SyncStatus::staticLocalParts).orElse(List.of()).stream()
                .filter(part -> !part.isBlank())
                .map(part -> part.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    // ------------------------------------------------------------------ the site admins' panel

    /**
     * The Resync button: reconciles now and growls the outcome. Site admins only (the routes are every
     * organization's). Answers whether the run worked.
     */
    public boolean publishNow() {
        if (!canPublish()) {
            return PageFeedback.refuse(Text.get("feedback.mailRoutes.siteAdminOnly"));
        }
        final Run run = reconcile();
        if (!run.isOk()) {
            return PageFeedback.refuse(Text.get("feedback.mailRoutes.failed"));
        }
        if (!run.getRefused().isEmpty()) {
            PageFeedback.warn(Text.get("feedback.mailRoutes.refused", String.join(", ", run.getRefused())));
            return true;
        }
        PageFeedback.info(Text.get("feedback.mailRoutes.published", run.getWritten(), run.getRemoved()));
        return true;
    }

    /** Whether the caller may see the panel and use Resync: site admins only. */
    public boolean canPublish() {
        return caller.get().isSiteAdmin();
    }

    /** Everything the panel shows, read once per request (one status read); never null. */
    public Panel panel() {
        return new Panel(status().orElse(null), state.lastRun);
    }

    // ------------------------------------------------------------------ defaults

    private static List<Organization> storedOrganizations() {
        return DAO.getInstance().getOrganizations(Cached.NO);
    }

    /**
     * The routes {@code orgs} want. Refused while SES does not list the base domain as verified: every alias then
     * reads as absent, and a reconcile on that answer (a cold SES failure at startup answers an empty list) would
     * delete every route in the table.
     */
    private static Map<String, OrgSendingAddress.Route> forwardedRoutes(final List<Organization> orgs) {
        final OrgSendingAddress orgMail = new OrgSendingAddress();
        if (orgMail.noReplyAddress() == null) {
            throw new IllegalStateException("The base domain is not verified in SES (or SES did not answer); "
                    + "leaving the mail routes as they are");
        }
        return orgMail.inboundRoutes(orgs);
    }

    private static void spawn(final Runnable task) {
        TripThreads.startAs(AuditActor.system(), task);
    }

    // ------------------------------------------------------------------ types

    /** The table, behind a seam so a test can refuse or fail a write; production is the {@code DAO} facade. */
    interface Store {
        /** Makes sure the datastore exists; called outside the reconcile lock. */
        void open();

        List<MailRouteDAO.RouteRow> list();

        boolean put(String address, String orgId, String target);

        void delete(String address);

        Optional<MailRouteDAO.SyncStatus> status();
    }

    private static final class DaoStore implements Store {
        @Override
        public void open() {
            DAO.getInstance();
        }

        @Override
        public List<MailRouteDAO.RouteRow> list() {
            return DAO.getInstance().listMailRoutes();
        }

        @Override
        public boolean put(final String address, final String orgId, final String target) {
            return DAO.getInstance().putMailRoute(address, orgId, target);
        }

        @Override
        public void delete(final String address) {
            DAO.getInstance().deleteMailRoute(address);
        }

        @Override
        public Optional<MailRouteDAO.SyncStatus> status() {
            return DAO.getInstance().readMailRouteStatus();
        }
    }

    /** What must be one per JVM: the single-flight flags, the static names' memo, and the last run. */
    static final class State {
        private final AtomicBoolean running = new AtomicBoolean();
        private final AtomicBoolean dirty = new AtomicBoolean();
        private volatile Memo memo;
        private volatile Run lastRun;
    }

    private record Memo(Set<String> parts, long loadedAt) {
    }

    /** A reconcile's counters as it goes. */
    private static final class Tally {
        private int written;
        private int removed;
        private final List<String> refused = new ArrayList<>();
    }

    /**
     * What one reconcile did: when, whether it worked, how many rows it wrote and removed, and the addresses the
     * one-owner condition refused (another organization holds them). A class, not a record: page EL reads getters.
     */
    @Getter
    public static final class Run {
        private final long at;
        private final boolean ok;
        private final int written;
        private final int removed;
        private final List<String> refused;

        Run(final long at, final boolean ok, final int written, final int removed, final List<String> refused) {
            this.at = at;
            this.ok = ok;
            this.written = written;
            this.removed = removed;
            this.refused = refused;
        }

        /** When it ran, for the panel. */
        public String getShownAt() {
            return SHOWN.format(Instant.ofEpochMilli(at));
        }
    }

    /**
     * The panel's view of the receiving side's last report and of this server's last run. Built per request;
     * holds no domain object. The error text is the sync Lambda's own and reaches site admins only.
     */
    @Getter
    public static final class Panel {
        private final boolean reported;
        private final boolean applied;
        private final String appliedAt;
        private final String error;
        private final int accepted;
        private final List<Refusal> refused;
        private final Run lastRun;

        Panel(final MailRouteDAO.SyncStatus status, final Run lastRun) {
            this.reported = status != null;
            this.applied = status != null && status.ok();
            this.appliedAt = (status == null) ? "" : shown(status.appliedAt());
            this.error = (status == null || status.error() == null) ? "" : status.error();
            this.accepted = (status == null) ? 0 : status.accepted().size();
            this.refused = (status == null) ? List.of() : status.refused().entrySet().stream()
                    .map(entry -> new Refusal(entry.getKey(), entry.getValue()))
                    .toList();
            this.lastRun = lastRun;
        }

        /** Whether this server has run a reconcile since it started. */
        public boolean isRan() {
            return lastRun != null;
        }

        private static String shown(final String iso) {
            try {
                return SHOWN.format(Instant.parse(iso));
            } catch (final RuntimeException ex) {
                return iso == null ? "" : iso;
            }
        }
    }

    /** One address the receiving side would not route, and why. */
    @Getter
    public static final class Refusal {
        private final String address;
        private final String reason;

        Refusal(final String address, final String reason) {
            this.address = address;
            this.reason = reason;
        }
    }
}
