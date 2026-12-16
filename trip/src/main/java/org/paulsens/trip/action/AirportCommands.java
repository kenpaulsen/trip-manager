package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Airport;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;

/**
 * The airport list behind a flight's From and To ({@code docs/airports.md}): what the flight editor's pickers
 * offer, how a code reads, and adding an airport that is not in the list yet. One list for every organization,
 * and anyone who can edit a trip's flights may add to it (owner, 2026-12-16).
 */
@Slf4j
@Named("airports")
@ApplicationScoped
public class AirportCommands {
    /** How many airports a picker offers at once: enough for a city with several, short enough to read. */
    static final int MAX_MATCHES = 12;
    /** The longest airport name: "Madrid-Barajas Adolfo Suarez" style names fit with room to spare. */
    static final int MAX_NAME = 80;

    /**
     * The picker's matches for what has been typed, as they read ("SJJ, Sarajevo International"): codes starting
     * with it first, then airports whose name holds it, each group by code. Nothing for a blank query. The picker
     * holds this text, not a bare code, so a flight's From reads the same before and after it is saved; a save
     * takes the code from it ({@link Airport#codeIn}).
     */
    public List<String> complete(final String query) {
        final String typed = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (typed.isEmpty()) {
            return List.of();
        }
        return DAO.getInstance().getAirports(Cached.YES).stream()
                .filter(airport -> matches(airport, typed))
                .sorted(Comparator.comparing((Airport airport) -> !codeStarts(airport, typed))
                        .thenComparing(Airport::code))
                .limit(MAX_MATCHES)
                .map(Airport::label)
                .toList();
    }

    private static boolean matches(final Airport airport, final String typed) {
        return codeStarts(airport, typed)
                || (airport.name() != null && airport.name().toLowerCase(Locale.ROOT).contains(typed));
    }

    private static boolean codeStarts(final Airport airport, final String typed) {
        return airport.code().toLowerCase(Locale.ROOT).startsWith(typed);
    }

    /**
     * How a flight's stored From or To reads in its editor: "SJJ, Sarajevo International" for a listed code, and
     * anything else exactly as it was stored, so a flight entered before the list opens showing what it said.
     */
    public static String labelOf(final String stored) {
        return find(stored).map(Airport::label).orElse(stored);
    }

    /** The listed airport a code, or a picker's text ({@link Airport#codeIn}), names. */
    public static Optional<Airport> find(final String text) {
        return DAO.getInstance().getAirport(Airport.codeIn(text), Cached.YES);
    }

    /** The time zone choices for a new airport, in the reader's language ({@link FlightTimes#zoneChoices}). */
    public List<FlightTimes.ZoneChoice> zoneChoices() {
        return FlightTimes.zoneChoices(RequestContext.currentLocale());
    }

    /**
     * Opens the flight editor's "add an airport" panel for From or To ({@link TripEventForm#FROM},
     * {@link TripEventForm#TO}), starting from what was typed in that field when it looks like a code.
     */
    public void openAdd(final TripEventForm form, final String which) {
        if (form == null || !(TripEventForm.FROM.equals(which) || TripEventForm.TO.equals(which))) {
            return;
        }
        final String typed = Airport.codeIn(TripEventForm.FROM.equals(which) ? form.getFrom() : form.getTo());
        form.setAirportFor(which);
        form.setNewAirportCode(Airport.isCode(typed) ? typed : null);
        form.setNewAirportName(null);
        form.setNewAirportZone(null);
        form.setAirportProblem(null);
    }

    /** Closes the panel without adding anything. */
    public void cancelAdd(final TripEventForm form) {
        if (form != null) {
            form.setAirportFor(null);
            form.setAirportProblem(null);
        }
    }

    /**
     * The panel's Add: adds the airport (or finds it already listed), puts its code into the field the panel was
     * opened for and closes the panel; or leaves it open with what is wrong.
     *
     * @return true when the field now holds a listed airport.
     */
    public boolean addFor(final TripEventForm form) {
        if (form == null || form.getAirportFor() == null) {
            return false;
        }
        final String problem = add(form.getNewAirportCode(), form.getNewAirportName(), form.getNewAirportZone());
        form.setAirportProblem(problem);
        if (problem != null) {
            return false;
        }
        final String label = labelOf(form.getNewAirportCode());
        if (TripEventForm.FROM.equals(form.getAirportFor())) {
            form.setFrom(label);
        } else {
            form.setTo(label);
        }
        form.setAirportFor(null);
        return true;
    }

    /**
     * Adds an airport from the flight editor, as the signed-in person.
     *
     * @return null when the airport is in the list afterwards (added now, or already there with the same zone: then
     *         the stored one is kept and used); otherwise what is wrong, in the reader's language, for the form to
     *         show. An airport already listed with ANOTHER zone is said so: nothing here changes a listed zone, and
     *         a person typing one may be trying to correct it (docs/airports.md).
     */
    public String add(final String code, final String name, final String zone) {
        final String problem = problemWith(code, name, zone);
        if (problem != null) {
            return problem;
        }
        final Optional<Airport> listed = find(code);
        if (listed.isPresent()) {
            return sameZone(listed.get(), zone);
        }
        final AuditActor actor = AuditActor.current();
        final Airport airport = new Airport(code, name, zone, actor.id(), Instant.now());
        try {
            if (DAO.getInstance().addAirport(airport)) {
                Audit.log(Audit.builder(AuditAction.AIRPORT, AuditOutcome.SUCCESS)
                        .actor(actor)
                        .target(AuditEventBuilder.TARGET_AIRPORT, airport.code())
                        .message("added " + airport.label() + " in " + airport.zone())
                        .build());
                return null;
            }
            // Someone added the same code a moment ago: theirs is the listed one.
            return find(code).map(stored -> sameZone(stored, zone)).orElse(null);
        } catch (final IOException ex) {
            log.warn("Could not add airport {}", airport.code(), ex);
            return Text.get("feedback.airports.notSaved");
        }
    }

    /** Null when the listed airport keeps the typed zone; otherwise the notice that it keeps its own. */
    private static String sameZone(final Airport listed, final String typedZone) {
        return listed.zone().equals(typedZone.trim()) ? null : Text.get("feedback.airports.listedOtherZone",
                listed.code(), FlightTimes.labelOf(listed.zone(), RequestContext.currentLocale()));
    }

    /** What is wrong with a new airport's three parts, or null when nothing is. */
    static String problemWith(final String code, final String name, final String zone) {
        if (!Airport.isCode(code)) {
            return Text.get("feedback.airports.badCode");
        }
        if (name == null || name.isBlank()) {
            return Text.get("feedback.airports.noName");
        }
        // The list is global and nothing in the app edits a row: a name is one short line, or it is refused.
        if (name.strip().length() > MAX_NAME || name.chars().anyMatch(Character::isISOControl)) {
            return Text.get("feedback.airports.badName", MAX_NAME);
        }
        if (!FlightTimes.isZone(zone)) {
            return Text.get("feedback.airports.noZone");
        }
        return null;
    }
}
