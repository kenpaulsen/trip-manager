package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import lombok.Data;
import org.paulsens.trip.util.Util;

/**
 * One level of a pickup location's sales tax rate ("State" 6.25%, "City" 2%): an optional breakdown of
 * {@link PickupLocation#getRatePpm()} for the tax report. The location's own rate is what is charged; the levels
 * only say how it divides, and a store that enters none still collects correctly.
 */
@Data
public final class TaxLevel implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private String label;
    /** The level's rate in parts per million of the taxable amount (62500 = 6.25%); never negative. */
    private int ppm;

    @JsonCreator
    public TaxLevel(@JsonProperty("label") final String label, @JsonProperty("ppm") final int ppm) {
        this.label = Util.trimToNull(label);
        this.ppm = Math.max(0, ppm);
    }

    public TaxLevel() {
        this(null, 0);
    }
}
