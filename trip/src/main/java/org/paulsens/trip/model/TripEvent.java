package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.Data;

@Data
public final class TripEvent implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** Hours after its start that an event is given as its end when nobody set one. */
    public static final int FILLER_END_HOURS = 3;

    private final String id;                    // TripEvent ID
    private Type type;                          // TripEvent.Type
    private String title;                       // Event title
    private String notes;                       // Event notes
    private LocalDateTime start;                // Start of the event
    private LocalDateTime end;                  // End of the event
    private List<Person.Id> participants;          // Who's doing this thing?
    private final Map<Person.Id, String> privNotes; // Mapping of userId to Status

    /**
     * The components a manager typed into a bespoke editor (a flight's airports and number, a bus's route and
     * carrier), keyed by {@link Detail}; {@code title} and {@code notes} are always the composed rendering of
     * them. Absent on every event that predates the editor and on events typed as free text, which is the
     * signal the editor uses to fall back to its generic form -- parsing the composed text back apart was
     * rejected because notes get hand-edited ("CHANGED TO: 15:40", "Cancelled"). Set through the setter, not
     * the creator: the 8-argument constructor is the JSON and API shape and stays as it is, so a row written
     * without this field reads back with it null (the {@code Address.street2} precedent).
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> details;

    public TripEvent(
            @JsonProperty("id") final String id,
            @JsonProperty("type") final Type type,
            @JsonProperty("title") final String title,
            @JsonProperty("notes") final String notes,
            @JsonProperty("start") final LocalDateTime start,
            @JsonProperty("end") final LocalDateTime end,
            @JsonProperty("participants") final List<Person.Id> participants,
            @JsonProperty("privNotes") final Map<Person.Id, String> privNotes) {
        if (id == null) {
            throw new IllegalArgumentException("ID is required!");
        }
        this.id = id;
        this.type = type;
        this.title = (title == null) ? "Title" : title;
        this.notes = (notes == null) ? "" : notes;
        this.start = (start == null) ? LocalDateTime.now().plusDays(30) : start;
        this.end = (end == null) ? this.start.plusHours(FILLER_END_HOURS) : end;
        this.participants = (participants == null) ? new ArrayList<>() : new ArrayList<>(participants);
        this.privNotes = (privNotes == null) ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(privNotes);
    }

    public TripEvent() {
        this(UUID.randomUUID().toString(), null, "", null, null, null, null, null);
    }

    /**
     * Whether {@code end} is only the filler an event gets when nobody gave it an end. An event always stores an
     * end (the constructor above, and the editor's departure calendar, fill one in), so "no end was given" is not
     * recorded anywhere: this is the closest a row can say. A page that shows end times asks it, so a filled-in end
     * is never shown as if somebody had chosen it (owner, 2026-12-26). An event that really runs exactly that long
     * reads as open-ended too.
     */
    public static boolean isFillerEnd(final LocalDateTime start, final LocalDateTime end) {
        return start != null && end != null && end.equals(start.plusHours(FILLER_END_HOURS));
    }

    /*
    public TripEvent(final TripEvent oldTE) {
        this(oldTE.getId(), oldTE.getTitle(), oldTE.getNotes(), oldTE.getStart(), oldTE.getParticipants(),
                getIndividualNotes(oldTE));
    }

    private static Map<String, String> getIndividualNotes(final TripEvent oldTE) {
        // Save copy of the original
        final Map<String, String> orig = oldTE.getPeople();
        final Map<String, String> copyOfOrig = new HashMap<>(orig);
        // Un-hide everything
        copyOfOrig.keySet().stream().filter(oldTE::isHidden).forEach(id -> oldTE.setHidden(id, false));
        // Get the Result...
        final Map<String, String> result = new HashMap<>(orig);
        // Restore the original...
        orig.clear();
        orig.putAll(copyOfOrig);
        return result;
    }
     */

    public boolean joinTripEvent(final Person.Id personId) {
        boolean added = false;
        if (!participants.contains(personId)) {
            added = participants.add(personId);
        }
        return added;
    }

    public boolean leaveTripEvent(final Person.Id personId) {
        return participants.remove(personId);
    }

    /**
     * Whether a bespoke TRANSPORT editor has the components it needs; false for every legacy or free-text event.
     * Only the transport keys count: an agenda event's presenter or location is not a reason to swap the event
     * dialog to the flight or bus form.
     */
    @JsonIgnore
    public boolean hasDetails() {
        return details != null && Arrays.stream(Detail.values())
                .anyMatch(which -> which.isTransport() && details.containsKey(which.key()));
    }

    /** Whether this event is kept off the trip's PUBLIC agenda (the conference page's schedule section). */
    @JsonIgnore
    public boolean isAgendaHidden() {
        return Boolean.parseBoolean(detail(Detail.AGENDA_HIDDEN));
    }

    /** One typed component, or null when it was never recorded. */
    public String detail(final Detail which) {
        return details == null ? null : details.get(which.key());
    }

    public List<Type> tripEventTypes() {
        return Arrays.stream(Type.values()).sorted(Comparator.comparing(Enum::name)).toList();
    }

    /**
     * The keys of {@link #getDetails()}. An enum rather than string constants so a caller cannot misspell one,
     * and so the stored key ({@link #key()}) can stay stable if a constant is ever renamed.
     */
    public enum Detail {
        FROM("from", true),
        TO("to", true),
        FLIGHT_NUMBER("flightNumber", true),
        DURATION("duration", true),
        CARRIER("carrier", true),
        /**
         * A flight: the IANA time zone its departure time ({@code start}) is read in. An event's times are local
         * clock times with no zone of their own, so this is the only thing that turns "06:15" into a moment
         * (a message sent "25 hours before the flight" needs one). Absent on every flight nobody gave one.
         */
        FROM_ZONE("fromZone", true),
        /** Agenda: who presents the session. The keys below feed the public schedule (docs/conference.md). */
        PRESENTER("presenter", false),
        /** Agenda: the room or place. */
        LOCATION("location", false),
        /** Agenda: a track or stream name, shown as a chip. */
        TRACK("track", false),
        /** Agenda: {@code "true"} keeps the event off the public schedule (it stays on itineraries). */
        AGENDA_HIDDEN("agendaHidden", false);

        private final String key;
        private final boolean transport;

        Detail(final String key, final boolean transport) {
            this.key = key;
            this.transport = transport;
        }

        public String key() {
            return key;
        }

        /** Whether the key belongs to the flight and bus editors (see {@link #hasDetails()}). */
        public boolean isTransport() {
            return transport;
        }
    }

    public enum Type {
        EVENT,
        FLIGHT,
        GROUND,
        LODGING;

        public String getDisplayValue() {
            return EnumLabels.of(this);
        }
    }
}
