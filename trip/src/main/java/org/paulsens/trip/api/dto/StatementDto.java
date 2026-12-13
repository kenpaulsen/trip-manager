package org.paulsens.trip.api.dto;

import java.util.List;
import org.paulsens.trip.action.LedgerCommands;

/**
 * One organization's statement ({@code GET /api/transactions/statement}): what the website's Balance page draws
 * from {@code LedgerCommands.balanceCards}, without the rows (the ledger endpoint has those).
 *
 * <p>Balances are in cents and signed as everywhere on the ledger: NEGATIVE means money is owed to the
 * organization. {@code state} is {@code OWES}, {@code CREDIT}, {@code PAID_UP} or {@code NO_ACTIVITY}. The trips
 * come newest first, then the one store group ({@code store}, no {@code tripId}), then the rows on no trip
 * ({@code assigned} false, no {@code tripId}).
 */
public record StatementDto(String orgId, String orgName, String state, long balanceCents, List<Trip> trips) {

    /**
     * One trip card. {@code payOffered} is when the card offers "Make a payment" (the trip is paid in the app, has
     * an amount due or no rows yet, so an early payment is taken before the first charge, and that amount is not
     * covered by a credit elsewhere: {@code TripGroup.payOffered}). Do not read a zero balance as "nothing to pay".
     */
    public record Trip(String tripId, String title, boolean assigned, boolean store, long balanceCents,
            boolean payableInApp, boolean coveredByCredit, boolean payOffered) {

        static Trip of(final LedgerCommands.TripGroup group) {
            return new Trip(group.tripId(), group.title(), group.assigned(), group.store(), group.balanceCents(),
                    group.payableInApp(), group.coveredByCredit(), group.payOffered());
        }
    }

    public static StatementDto of(final LedgerCommands.Statement statement) {
        return new StatementDto(statement.orgId(), statement.orgName(), statement.state().name(),
                statement.balanceCents(), statement.trips().stream().map(Trip::of).toList());
    }
}
