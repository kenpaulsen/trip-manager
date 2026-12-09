package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import lombok.Builder;
import lombok.Data;

/**
 * The buyer's assent at checkout: which published version of the store's Terms of Sale and Refund policy the
 * required checkbox linked to, by document id, version number and the text's sha256, with when and from where
 * it was ticked. The documents are the organization's versioned administrative documents
 * ({@code AdminDocKind.STORE_TERMS}, {@code STORE_REFUND}), whose versions are never pruned, so the hash always
 * finds its words. A store with no published policy of a kind leaves that kind's three fields null.
 */
@Data
public final class OrderAcceptance implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private String termsDocId;
    private int termsVersion;
    private String termsSha256;
    private String refundDocId;
    private int refundVersion;
    private String refundSha256;
    /** UTC, like every stored instant of an order. */
    private LocalDateTime acceptedAt;
    private String ip;
    private String userAgent;

    @Builder
    @JsonCreator
    public OrderAcceptance(
            @JsonProperty("termsDocId") final String termsDocId,
            @JsonProperty("termsVersion") final int termsVersion,
            @JsonProperty("termsSha256") final String termsSha256,
            @JsonProperty("refundDocId") final String refundDocId,
            @JsonProperty("refundVersion") final int refundVersion,
            @JsonProperty("refundSha256") final String refundSha256,
            @JsonProperty("acceptedAt") final LocalDateTime acceptedAt,
            @JsonProperty("ip") final String ip,
            @JsonProperty("userAgent") final String userAgent) {
        this.termsDocId = termsDocId;
        this.termsVersion = termsVersion;
        this.termsSha256 = termsSha256;
        this.refundDocId = refundDocId;
        this.refundVersion = refundVersion;
        this.refundSha256 = refundSha256;
        this.acceptedAt = acceptedAt;
        this.ip = ip;
        this.userAgent = userAgent;
    }

    public OrderAcceptance() {
        this(null, 0, null, null, 0, null, null, null, null);
    }
}
