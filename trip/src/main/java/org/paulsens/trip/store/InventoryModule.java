package org.paulsens.trip.store;

import java.time.Instant;
import java.util.List;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;

/**
 * The stock seam ({@code docs/store.md}, "Plug-in seams"). v1 tracks no stock ({@link NoInventory}); this is
 * the contract a module that does must keep, written down now because the four call sites exist now:
 *
 * <ul>
 *   <li>{@link #availability}: asked by {@link StoreQuotes#quote} for every cart line. Advisory: it shapes the
 *       page ("only 2 left", "sold out") and promises nothing.</li>
 *   <li>{@link #reserve}: called by checkout start, BEFORE the processor order is created, for the whole
 *       order. All or nothing. This is the promise.</li>
 *   <li>{@link #commit}: called when the paid order is finalized. Turns the reservation into a sale.</li>
 *   <li>{@link #release}: called when the payment is given up (canceled, failed, abandoned by an admin) and
 *       on a full refund. Gives the stock back.</li>
 * </ul>
 *
 * <p><b>Idempotent by order id.</b> Every call names the order ({@code StoreIds.orderId}, decided before the
 * payment starts). The return page, the processor's webhook and an admin's Finish may each finalize the same
 * order, on different servers at the same moment, so a second {@code reserve}, {@code commit} or
 * {@code release} of one order id must change nothing and answer as the first did. Correctness comes from
 * conditional writes on the module's own rows, never from a lock in this JVM: two tasks run during a deploy.
 *
 * <p><b>Reservations expire.</b> A buyer who closes the tab leaves a payment that never changes state, so
 * nothing would ever call {@code release} for it: {@code reserve} takes the instant after which the module may
 * treat the reservation as released by itself. {@code commit} must therefore tolerate an expired reservation:
 * a payment that was given up can still be completed (the processor confirms the money later), and a paid order
 * is never refused for stock. It commits what it can and reports the shortfall for staff.
 */
public interface InventoryModule {

    /**
     * How much of a variant could be bought right now.
     *
     * @param available whether {@code qty} of it may be added to an order.
     * @param remaining how many are left, or null when the module does not track this variant (unlimited).
     */
    record Availability(boolean available, Integer remaining) {

        private static final Availability UNTRACKED = new Availability(true, null);

        /** Not tracked: always available. */
        public static Availability untracked() {
            return UNTRACKED;
        }
    }

    /** Whether {@code qty} of {@code variant} could be bought now. Never null; advisory only. */
    Availability availability(String orgId, StoreProduct product, StoreVariant variant, int qty);

    /**
     * Holds every line of the order until {@code expiresAt}, or holds nothing.
     *
     * @return true when the whole order is held (also when this order id already holds it); false when any line
     *         is short, in which case nothing is held and checkout refuses before any money moves.
     */
    boolean reserve(String orgId, String orderId, List<CartLine> lines, Instant expiresAt);

    /**
     * Turns the order's reservation into a sale. Tolerates a reservation that expired or was released.
     *
     * @return true when every line was committed from stock; false when some stock was no longer there (the
     *         order stands regardless, and the caller flags it for staff).
     */
    boolean commit(String orgId, String orderId);

    /** Gives back whatever the order holds or sold; a no-op for an order that holds nothing. */
    void release(String orgId, String orderId);
}
