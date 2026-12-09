package org.paulsens.trip.pay;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import org.paulsens.trip.action.TransactionsCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Transaction;

/**
 * The one writer of DETERMINISTIC Bill rows (docs/payments.md, "The money rules"): a row whose id is derived from
 * what it bills, so a recompute or a re-record rewrites the same row in place and never duplicates it. Shared by
 * lodging ({@code LodgingBiller}), priced checkout ({@code CheckoutCommands}, docs/checkout.md) and the store
 * ({@code StoreOrders}, docs/store.md), whose rows are on no trip ({@link #applyForOrg}).
 *
 * <p>Compare-then-write: an unchanged amount and note writes nothing; zero soft-deletes an existing row; every
 * written row is org-stamped through {@code saveTransaction(tx, tripId)} and bound to its trip (and event). A failed
 * write throws, because the caller (a recorded payment, a reservation save) must not report success over a gap.
 */
public final class Bills {

    /** What one {@link #apply} did. */
    public enum Outcome {
        WRITTEN, UNCHANGED, REMOVED, NONE
    }

    /** Where a Bill row belongs: on a trip's books (and an event's), or with an organization as a store order's. */
    private record Home(String tripId, String eventId, String orgId, String storeOrderId) {

        /** A store order's row is a sales record: it is rewritten, at zero when need be, and never removed. */
        boolean keepsZeroRow() {
            return storeOrderId != null;
        }
    }

    private Bills() {
    }

    /**
     * Writes, rewrites or removes the Bill row {@code txId} for {@code person}. {@code signedCents} is the row's
     * stored sign: a charge is NEGATIVE (a balance is the plain sum of a person's rows), a credit positive.
     */
    public static Outcome apply(final TransactionsCommands txCmds, final String txId, final Person.Id person,
            final long signedCents, final String category, final String description, final String tripId,
            final String eventId) {
        return write(txCmds, txId, person, signedCents, category, description, new Home(tripId, eventId, null, null));
    }

    /**
     * {@link #apply} for a row that is on NO trip: a store order's Bill, or the credit that reverses it on a refund
     * (docs/store.md). A row with no trip gets no organization from {@code saveTransaction(tx, tripId)}, so the
     * organization is stamped here, with the order the row belongs to ({@code Transaction.storeOrderId}), which is
     * what puts it in the statement's "Store purchases" group and keeps hand edits off it. Unlike a trip's Bill,
     * the row is never removed: a figure that comes back to zero (a refund the processor reversed) rewrites it at
     * $0.00, and a zero for a row that was never written writes nothing.
     */
    public static Outcome applyForOrg(final TransactionsCommands txCmds, final String txId, final Person.Id person,
            final long signedCents, final String category, final String description, final String orgId,
            final String storeOrderId) {
        if (orgId == null || orgId.isBlank() || storeOrderId == null || storeOrderId.isBlank()) {
            // Refused here, not written unstamped: such a row would be in no organization's statement.
            throw new IllegalStateException("Bill " + txId + " needs an organization and a store order");
        }
        return write(txCmds, txId, person, signedCents, category, description,
                new Home(null, null, orgId, storeOrderId));
    }

    private static Outcome write(final TransactionsCommands txCmds, final String txId, final Person.Id person,
            final long signedCents, final String category, final String description, final Home home) {
        final Transaction existing = DAO.getInstance().getTransaction(person, txId, Cached.NO).orElse(null);
        if (signedCents == 0L && existing == null) {
            return Outcome.NONE;
        }
        if (signedCents == 0L && !home.keepsZeroRow()) {
            existing.delete();
            save(txCmds, existing, home.tripId(), txId);
            return Outcome.REMOVED;
        }
        if (existing != null && existing.getAmount() != null && cents(existing.getAmount()) == signedCents
                && description.equals(existing.getNote())) {
            return Outcome.UNCHANGED;
        }
        final Transaction tx = new Transaction(txId, person, null, Transaction.Type.Tx,
                Transaction.TransactionType.Bill, existing == null ? LocalDateTime.now() : existing.getTxDate(),
                MoneyMath.toFloatDollars(signedCents), category, description);
        if (existing != null) {
            tx.setOrgId(existing.getOrgId());
        }
        if (home.storeOrderId() != null) {
            // Both through the setters (the constructor takes neither), and the organization is the order's own
            // whatever an older copy of the row carried.
            tx.setOrgId(home.orgId());
            tx.setStoreOrderId(home.storeOrderId());
        }
        save(txCmds, tx, home.tripId(), txId);
        bind(txCmds, person, txId, home);
        return Outcome.WRITTEN;
    }

    private static void bind(final TransactionsCommands txCmds, final Person.Id person, final String txId,
            final Home home) {
        if (home.tripId() == null || home.tripId().isBlank()) {
            return;
        }
        final String key = txCmds.getBind().key(person.getValue(), txId);
        txCmds.getBind().setBindings(key, BindingType.TRANSACTION, BindingType.TRIP, List.of(home.tripId()), true);
        if (home.eventId() != null && !home.eventId().isBlank()) {
            txCmds.getBind().setBindings(key, BindingType.TRANSACTION, BindingType.TRIP_EVENT,
                    List.of(home.eventId()), true);
        }
    }

    /** Signed cents from a row's Float (bills are negative, so {@code MoneyMath.toCents}'s guard does not fit). */
    public static long cents(final Float dollars) {
        return BigDecimal.valueOf(dollars.doubleValue()).movePointRight(2)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static void save(final TransactionsCommands txCmds, final Transaction tx, final String tripId,
            final String txId) {
        if (!txCmds.saveTransaction(tx, tripId)) {
            throw new IllegalStateException("Ledger write failed for bill " + txId);
        }
    }
}
