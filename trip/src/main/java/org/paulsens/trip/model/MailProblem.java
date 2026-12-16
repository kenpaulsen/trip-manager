package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import java.util.Locale;

/**
 * An email address our mail could not reach: the mail service said it does not exist (a permanent bounce) or its
 * owner marked one of our emails as spam (a complaint). A fact about an ADDRESS, not about a person, so it is keyed
 * by the address and never listed on its own: it only marks a person the viewer may already see
 * ({@code docs/mail-problems.md}).
 *
 * <p>Only permanent problems are ever stored. A full mailbox or a slow server is temporary, and recording one would
 * stop mail to an address that works again tomorrow.
 *
 * @param address   the address, as {@link #addressOf} spells it; the row's key.
 * @param kind      what went wrong.
 * @param at        when the mail service reported it.
 * @param detail    the mail service's own short word for it ("General", "NoEmail", "abuse"), or null.
 * @param messageId the mail service's id of the message that failed, for tracing; or null.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MailProblem(String address, Kind kind, Instant at, String detail, String messageId)
        implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** What went wrong with an address. */
    public enum Kind {
        /** The receiving mail service said the address does not exist or will never accept our mail. */
        BOUNCE,
        /** The owner marked one of our emails as spam. */
        COMPLAINT
    }

    @JsonCreator
    public MailProblem(
            @JsonProperty("address") final String address,
            @JsonProperty("kind") final Kind kind,
            @JsonProperty("at") final Instant at,
            @JsonProperty("detail") final String detail,
            @JsonProperty("messageId") final String messageId) {
        this.address = addressOf(address);
        this.kind = kind;
        this.at = at;
        this.detail = detail;
        this.messageId = messageId;
    }

    /**
     * An address as it is stored and looked up: the bare address of a {@code "Name <addr>"} form, trimmed, lower
     * case; null for null or blank. Mail services treat the part before the {@code @} as case-sensitive in theory
     * and never in practice, and a lookup that missed on case would mail a dead address forever.
     */
    public static String addressOf(final String recipient) {
        if (recipient == null) {
            return null;
        }
        final int lt = recipient.indexOf('<');
        final int gt = recipient.lastIndexOf('>');
        final String bare = (lt >= 0 && gt > lt) ? recipient.substring(lt + 1, gt) : recipient;
        final String trimmed = bare.trim().toLowerCase(Locale.ROOT);
        return trimmed.isEmpty() ? null : trimmed;
    }
}
