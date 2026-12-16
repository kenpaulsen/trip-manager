package org.paulsens.trip.action;

import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripEvent;

/**
 * The trip-event dialog's edit buffer: what {@code viewScope.evtForm} holds from the moment an opener runs until
 * Add/Apply or Cancel clears it. One form serves every kind of event in both modes -- the section the dialog
 * shows follows {@link #getSection()}, and the values of every section ride along so switching the Type menu
 * mid-entry loses nothing typed.
 *
 * <p>A form, not the event: the rule for these pages is that viewScope holds scalars or small Serializable
 * buffers, never a domain object (a {@code TripEvent} in a view is a {@code TripEvent} in the session, and the
 * next change to its shape is then a site-wide 500 for every returning visitor -- the 2026-08-14 outage). The
 * event is named by {@link #eventId} and resolved from the working copy on every Apply. Same shape as
 * {@code viewScope.offerForm} on the Lodging tab. No state is established in a constructor: the session's
 * serializer runs none, so every field must be safe at its Java default.
 *
 * <p>The start and end live on {@link DateSpanForm}, which is what the dialog's range picker and its two time
 * pickers bind to; the commands keep reading {@code getStart()} and {@code getEnd()} as before.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@NoArgsConstructor
public class TripEventForm extends DateSpanForm implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    public static final String ADD = "ADD";
    public static final String EDIT = "EDIT";
    /** {@link #airportFor} values: the field a new airport goes into. */
    public static final String FROM = "from";
    public static final String TO = "to";

    /** {@link #ADD} or {@link #EDIT}. */
    private String mode;
    /** The working copy's event being edited; null while adding. */
    private String eventId;
    /** The {@link TripEvent.Type} NAME the Type menu holds. */
    private String type;
    /**
     * An existing event with no stored components: it opens in the generic editor whatever its type, and picking
     * a type in the menu opts it into the bespoke one ({@code TripCommands.retypeEventForm}).
     */
    private boolean generic;
    private String title;
    private String notes;
    private String from;
    private String to;
    private String flightNumber;
    /**
     * The flight editor's "add an airport" panel (docs/airports.md): which of From and To it fills ({@link #FROM}
     * or {@link #TO}; null while it is closed), the new airport's three parts, and what is wrong with them.
     */
    private String airportFor;
    private String newAirportCode;
    private String newAirportName;
    private String newAirportZone;
    private String airportProblem;
    private String carrier;
    private String duration;
    private List<Person.Id> participants;
    /** Agenda fields of an EVENT (the conference page's public schedule); blank is "not set". */
    private String presenter;
    private String location;
    private String track;
    /** Agenda: keep this event off the public schedule. */
    private boolean agendaHidden;

    public List<Person.Id> getParticipants() {
        if (participants == null) {
            participants = new ArrayList<>();
        }
        return participants;
    }

    public boolean isEditing() {
        return EDIT.equals(mode);
    }

    /**
     * Which of the dialog's sections applies: the type's own for a flight or ground leg with components, the
     * generic form for an event, a legacy event, or an existing lodging event, and the lodging hand-off only
     * when ADDING lodging -- a lodging event's data lives on its offer, so it is never created here.
     */
    public String getSection() {
        if (generic || type == null) {
            return TripEvent.Type.EVENT.name();
        }
        if (TripEvent.Type.LODGING.name().equals(type)) {
            return isEditing() ? TripEvent.Type.EVENT.name() : TripEvent.Type.LODGING.name();
        }
        return type;
    }

    public boolean isFlight() {
        return TripEvent.Type.FLIGHT.name().equals(getSection());
    }

    public boolean isGround() {
        return TripEvent.Type.GROUND.name().equals(getSection());
    }

    public boolean isRoute() {
        return isFlight() || isGround();
    }

    public boolean isGenericSection() {
        return TripEvent.Type.EVENT.name().equals(getSection());
    }

    /** Whether the agenda fields show: EVENT-type events only (a flight shown generically has no presenter). */
    public boolean isAgendaSection() {
        return TripEvent.Type.EVENT.name().equals(type);
    }

    public boolean isLodgingCreate() {
        return TripEvent.Type.LODGING.name().equals(getSection());
    }

    /** Whether the event is (or is becoming) a lodging event, for the hint that points at the Lodging tab. */
    public boolean isLodging() {
        return TripEvent.Type.LODGING.name().equals(type);
    }

    /** The dialog's heading: "Add Flight", "Edit Ground Transport", "Add Lodging", "Edit Event". */
    public String getHeading() {
        return isEditing() ? Text.get("common.editNamed", kindLabel())
                : Text.get("feedback.tripEventForm.addHeading", kindLabel());
    }

    private String kindLabel() {
        if (type == null) {
            return Text.get("labels.enum.TripEvent.Type.EVENT");
        }
        if (TripEvent.Type.GROUND.name().equals(type)) {
            return Text.get("feedback.tripEventForm.kindGroundTransport");
        }
        try {
            return TripEvent.Type.valueOf(type).getDisplayValue();
        } catch (final IllegalArgumentException ex) {
            return Text.get("labels.enum.TripEvent.Type.EVENT");
        }
    }
}
