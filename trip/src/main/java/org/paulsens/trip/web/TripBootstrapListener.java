package org.paulsens.trip.web;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import org.paulsens.trip.dynamo.LocalMode;

/**
 * Resolves which datastore this deployment uses, before anything can ask.
 *
 * <p><b>This listener must stay first in {@code web.xml}.</b> Listeners run in declaration order and all of them
 * run before any servlet initialises or any request arrives, so being first is what guarantees
 * {@link LocalMode#isLocal()} has a real answer by the time the {@code DAO} singleton is constructed. The
 * ordering is load-bearing, not stylistic: {@code ChatLifecycleListener} touches the DAO in
 * {@code contextInitialized}, so if it ran first the mode would still be unresolved at the moment the decision
 * was made.
 *
 * <p>Declared by hand rather than annotated, like every other component here, because
 * {@code metadata-complete="true"} makes {@code @WebListener} a silent no-op.
 *
 * <p>It deliberately does nothing else ON ITS OWN THREAD. A bootstrap step that resolves one value cannot fail in a way
 * that needs handling, and keeping it to that means there is never a reason to move it later in the order. The one
 * addition (2026-12-17) is that, once the mode is known, it STARTS the cache warm-up ({@link CacheWarmUp}) on a
 * background thread and returns at once: a spawn cannot fail startup, and the warm-up itself never throws. It is
 * here rather than in a listener of its own because the mode must be resolved first, and a new listener would be a
 * change to the live {@code web.xml}.
 *
 * @see LocalMode for why the fallback direction is production and why nothing here sniffs the environment
 */
public class TripBootstrapListener implements ServletContextListener {

    @Override
    public void contextInitialized(final ServletContextEvent event) {
        LocalMode.resolveFrom(event.getServletContext());
        CacheWarmUp.startUnlessLocal(LocalMode.isLocal(), CacheWarmUp.reads());
    }
}
