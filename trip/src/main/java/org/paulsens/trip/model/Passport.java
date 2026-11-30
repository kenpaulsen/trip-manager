package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDate;
import lombok.Data;

@Data
public final class Passport implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private String number;
    private String country;
    private LocalDate expires;
    private LocalDate issued;
    private String placeOfBirth;

    public Passport(
            @JsonProperty("number") final String number,
            @JsonProperty("country") final String country,
            @JsonProperty("expires") final LocalDate expires,
            @JsonProperty("issued") final LocalDate issued,
            @JsonProperty("placeOfBirth") final String placeOfBirth) {
        this.number = number;
        this.country = country;
        this.expires = expires;
        this.issued = issued;
        this.placeOfBirth = placeOfBirth;
    }

    public Passport() {
        this.number = null;
        this.country = null;
        this.expires = null;
        this.issued = null;
        this.placeOfBirth = null;
    }
}
