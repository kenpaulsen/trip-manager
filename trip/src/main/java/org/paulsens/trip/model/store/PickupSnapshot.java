package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Data;

/**
 * The pickup location an order chose, as it was when the buyer paid: what the confirmation and the pickup list
 * print, and the jurisdiction and rate the order's tax was collected for. A copy on purpose: the settings'
 * {@link PickupLocation} may be edited or retired afterwards, and a tax record must not change with it.
 */
@Data
public final class PickupSnapshot implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private String locationId;
    private String name;
    private String address;
    private String instructions;
    private String jurisdictionLabel;
    /** Parts per million of the taxable amount, as {@link PickupLocation#getRatePpm()} was. */
    private int ratePpm;
    private List<TaxLevel> levels;

    @Builder
    @JsonCreator
    public PickupSnapshot(
            @JsonProperty("locationId") final String locationId,
            @JsonProperty("name") final String name,
            @JsonProperty("address") final String address,
            @JsonProperty("instructions") final String instructions,
            @JsonProperty("jurisdictionLabel") final String jurisdictionLabel,
            @JsonProperty("ratePpm") final int ratePpm,
            @JsonProperty("levels") final List<TaxLevel> levels) {
        this.locationId = locationId;
        this.name = name;
        this.address = address;
        this.instructions = instructions;
        this.jurisdictionLabel = jurisdictionLabel;
        this.ratePpm = Math.max(0, ratePpm);
        this.levels = (levels == null) ? new ArrayList<>() : new ArrayList<>(levels);
    }

    public PickupSnapshot() {
        this(null, null, null, null, null, 0, null);
    }

    /** The snapshot of a settings location as it stands now; null for null. */
    public static PickupSnapshot of(final PickupLocation location) {
        if (location == null) {
            return null;
        }
        return new PickupSnapshot(location.getId(), location.getName(), location.getAddress(),
                location.getInstructions(), location.getJurisdictionLabel(), location.getRatePpm(),
                location.getLevels());
    }
}
