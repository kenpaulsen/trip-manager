package org.paulsens.trip.action;

import java.util.Optional;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;

/**
 * The right to read EVERY organization's trips at once ({@link OrgSet#all}): the one deliberate exception to
 * "a list names its organizations" (owner, 2026-12-01). Obtainable only by whoever genuinely acts for the whole
 * platform, each through its own factory so that {@code ArchitectureTest} can hold every caller to an allow-list:
 * a new cross-org reader needs a deliberate entry there, never just a call.
 * <ul>
 *   <li>{@link #siteAdmin}: a signed-in site administrator.</li>
 *   <li>{@link #background}: work the application starts on its own behalf, with no person's request behind it
 *       (the schedulers, the migration CLIs). On a request it is refused.</li>
 *   <li>{@link #discover}: Discover, the documented listing across organizations
 *       ({@code docs/discover-tenancy-review.md}), whose own rule ({@code ListingScope.discoverable}) decides per
 *       trip what crosses.</li>
 *   <li>{@link #accountDeletion}: deleting an account (or a manager's delete of a family member) must reach
 *       every trip that names the person, including an organization's trip they no longer belong to.</li>
 * </ul>
 */
public final class SystemAuthority {

    private static final SystemAuthority INSTANCE = new SystemAuthority();

    private SystemAuthority() {
    }

    /** A site administrator's authority, or empty for anyone else. */
    public static Optional<SystemAuthority> siteAdmin(final Caller caller) {
        return caller != null && caller.isSiteAdmin() ? Optional.of(INSTANCE) : Optional.empty();
    }

    /**
     * The application's own authority, for work no person asked for just now: empty on a person's request. A
     * thread with no request bound (a test, a CLI) or one bound to the system context (the schedulers bind
     * {@code RequestContext.system()}) qualifies.
     */
    public static Optional<SystemAuthority> background() {
        return isBackground() ? Optional.of(INSTANCE) : Optional.empty();
    }

    /** Discover's authority: its per-trip rule, not the caller, decides what is listed. */
    public static SystemAuthority discover() {
        return INSTANCE;
    }

    /** Account deletion's: it must reach every trip naming the person, in whatever organization. */
    static SystemAuthority accountDeletion() {
        return INSTANCE;
    }

    /** Whether this thread has no person's request behind it (see {@link #background}). */
    static boolean isBackground() {
        if (!RequestContext.SCOPE.isBound()) {
            return true;
        }
        final AuditActor actor = RequestContext.SCOPE.get().actor();
        return actor != null && AuditActor.SYSTEM_ID.equals(actor.id());
    }
}
