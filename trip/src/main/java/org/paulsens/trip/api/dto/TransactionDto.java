package org.paulsens.trip.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDateTime;
import java.util.List;

/**
 * A financial transaction against somebody's trip account.
 *
 * <p>{@code userAmount} is this person's share of a shared or batch transaction, which is NOT the same as
 * {@code amount}: a $600 hotel bill split three ways is one transaction of 600 in which each member owes 200.
 * A client that showed {@code amount} on a traveller's ledger would tell them they owe triple.
 *
 * <p>{@code groupPeople} names everyone sharing the transaction. It is withheld from a caller who is merely one
 * of them -- who else is on a bill is trip-staff information, not something every co-payer gets a roster of.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TransactionDto(
        String txId,
        String userId,
        String groupId,
        String type,
        String txType,
        LocalDateTime txDate,
        Float amount,
        Float userAmount,
        String category,
        String note,
        boolean deleted,
        List<String> groupPeople,
        // The trips this transaction is bound to (TRANSACTION->TRIP bindings): normally one, may be empty.
        List<String> tripIds,
        // The organization the money is with (the row's trip's organization) and its name: a balance names ONE
        // organization, so a client groups a person's rows by this. Absent on a row that has none.
        String orgId,
        String orgName,
        // The trip the row is shown under (its first bound trip, when that trip is the row's organization's) by
        // title and dates. A client cannot look these up itself: a charge may be on a trip the person is not on
        // the roster of, which neither their trip list nor the trip endpoint will name. Absent when there is none.
        // For a store order's row (below) it is the title of the statement's "Store purchases" group instead, with
        // no dates and no tripIds, so a client that titles a group from this names the store rows as the website does.
        String tripTitle,
        LocalDateTime tripStartDate,
        LocalDateTime tripEndDate,
        // The store order this row belongs to (docs/store.md): its payment, its Bill or a refund of it. Absent on
        // every other row. Such a row is on no trip and cannot be changed or deleted through this API (409).
        String storeOrderId,
        // The payment that wrote this row (2026-12), and whether it is a registration checkout's: present only when
        // the CALLER is that payment's payer (PaymentCommands.paymentRefsOf, the website's "View payment" rule). The
        // app opens its result through POST payments/{paymentId}/complete. Boxed, so an unlinked row omits both.
        String paymentId,
        Boolean paymentCheckout) {

    /** This transaction without the list of who else shares it. */
    public TransactionDto withoutGroupPeople() {
        return new TransactionDto(txId, userId, groupId, type, txType, txDate, amount, userAmount, category,
                note, deleted, null, tripIds, orgId, orgName, tripTitle, tripStartDate, tripEndDate, storeOrderId,
                paymentId, paymentCheckout);
    }
}
