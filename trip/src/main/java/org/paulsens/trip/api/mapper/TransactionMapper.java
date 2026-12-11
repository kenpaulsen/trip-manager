package org.paulsens.trip.api.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.factory.Mappers;
import org.paulsens.trip.api.dto.TransactionDto;
import org.paulsens.trip.model.Transaction;

/**
 * {@code Transaction} to its wire shape.
 *
 * <p>{@code userAmount} is left to the resource: it is computed by
 * {@code TransactionsCommands.getUserAmount}, which divides a shared amount across the group, and duplicating
 * that arithmetic in a mapper is how two places end up disagreeing about what somebody owes.
 *
 * <p>{@code storeOrderId} maps by name, out only: nothing reads it back from a body ({@code TransactionsResource}
 * applies the editable fields one by one), so a client cannot mark or unmark a row as a store order's.
 */
@Mapper(uses = ValueMappers.class)
public interface TransactionMapper {

    TransactionMapper INSTANCE = Mappers.getMapper(TransactionMapper.class);

    /** {@code deleted} is a soft-delete timestamp on the model and a boolean on the wire. */
    @Mapping(target = "deleted", expression = "java(tx.getDeleted() != null)")
    @Mapping(target = "userAmount", ignore = true)
    @Mapping(target = "tripIds", ignore = true)
    @Mapping(target = "orgName", ignore = true)
    @Mapping(target = "tripTitle", ignore = true)
    @Mapping(target = "tripStartDate", ignore = true)
    @Mapping(target = "tripEndDate", ignore = true)
    @Mapping(target = "paymentId", ignore = true)
    @Mapping(target = "paymentCheckout", ignore = true)
    TransactionDto toDto(Transaction tx);
}
