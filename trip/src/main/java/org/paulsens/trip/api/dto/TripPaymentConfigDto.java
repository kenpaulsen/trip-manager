package org.paulsens.trip.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

/**
 * A trip's OWN payment settings (the trip rung of the ladder trip &rarr; organization defaults &rarr; site
 * settings; {@code docs/payments.md}). Every field is nullable and null means "inherit"; on a write, an
 * absent field is left alone and an empty string clears the override. {@code feesPaidBy} is
 * {@code ORGANIZATION} or {@code PAYER}; {@code bankFeeCovered} TRUE has the organization cover a bank debit's
 * fee when the payer covers the others. Read and written only by the organization's payments admins (the
 * trip editor's Payment Settings rule): who pays the fees and where confirmations are copied are the
 * organization's decisions, not a trip manager's.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TripPaymentConfigDto(
        String processorConfigId,
        String feesPaidBy,
        Boolean bankFeeCovered,
        Boolean donationEnabled,
        String donationLabel,
        String confirmationTemplateId,
        String mailFrom,
        String replyTo,
        String bcc,
        Map<String, String> extraTokens) {
}
