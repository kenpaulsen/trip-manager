package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * An airport a flight can leave from or land at: its three-letter code, its name and the time zone its clocks
 * keep. One list for every organization (an airport's zone is a fact about the airport, not about whoever flies
 * from it), the same deliberate exception to organization tenancy that hotels and people are
 * ({@code docs/airports.md}).
 *
 * <p>The zone is the reason the list exists: a flight's departure time is a clock time at its airport, and it is
 * the airport's zone that turns it into a moment for the messages timed around a traveler's first flight
 * ({@code action/FlightTimes}). Entering the airport is the one place it is chosen, so a flight never asks again.
 *
 * @param code    the IATA code, upper case ("SJJ"); the row's key.
 * @param name    what people call it ("Sarajevo International").
 * @param zone    the IANA time zone of its clocks ("Europe/Sarajevo").
 * @param addedBy the person who added it, or null for a row loaded by script.
 * @param addedAt when it was added, or null for a row loaded by script.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Airport(String code, String name, String zone, String addedBy, Instant addedAt)
        implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private static final Pattern CODE = Pattern.compile("[A-Z]{3}");

    @JsonCreator
    public Airport(
            @JsonProperty("code") final String code,
            @JsonProperty("name") final String name,
            @JsonProperty("zone") final String zone,
            @JsonProperty("addedBy") final String addedBy,
            @JsonProperty("addedAt") final Instant addedAt) {
        this.code = codeOf(code);
        this.name = name == null ? null : name.trim();
        this.zone = zone == null ? null : zone.trim();
        this.addedBy = addedBy;
        this.addedAt = addedAt;
    }

    /** A typed code as it is stored: trimmed and upper case; null for null. Says nothing about validity. */
    public static String codeOf(final String typed) {
        return typed == null ? null : typed.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * The code a picker's text names: what comes before the first comma, as {@link #codeOf} spells it, so both a
     * picked "SJJ, Sarajevo International" and a typed "sjj" name SJJ. Says nothing about validity.
     */
    public static String codeIn(final String text) {
        return text == null ? null : codeOf(text.split(",", 2)[0]);
    }

    /** Whether a typed code has the shape of one: three letters A to Z, after {@link #codeOf}. */
    public static boolean isCode(final String typed) {
        final String code = codeOf(typed);
        return code != null && CODE.matcher(code).matches();
    }

    /** "SJJ, Sarajevo International": how a picker and a flight's editor show it. */
    public String label() {
        return code + ", " + name;
    }
}
