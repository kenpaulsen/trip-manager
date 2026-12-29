package org.paulsens.trip.model;

import java.io.IOException;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.EqualsAndHashCode;
import lombok.NonNull;
import org.paulsens.trip.dynamo.DAO;

@EqualsAndHashCode
public final class TodoStatus implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    public static final String TODO_PERSON_DATA_VALUE_TYPE = "todo";

    // The todoItem is stored for convenience, it is not altered
    private final TodoItem todoItem;
    // The PersonDataValue is managed by this class and this class provides manipulation methods
    private final PersonDataValue pdv;

    public TodoStatus(final TodoItem todoItem, final PersonDataValue pdv) {
        if (!pdv.getType().equals(TODO_PERSON_DATA_VALUE_TYPE)) {
            throw new IllegalArgumentException("PersonDataValue must be of type TODO_PERSON_DATA_VALUE_TYPE!");
        }
        if (!todoItem.getDataId().equals(pdv.getDataId())) {
            throw new IllegalStateException("TodoItem and PersonDataValue given do not have matching Id!");
        }
        this.todoItem = todoItem;
        this.pdv = pdv;
        final Object content = pdv.getContent();
        if (!(content instanceof Status)) {
            // Need to convert content for easier use
            if (content instanceof String) {
                pdv.setContent(extractSerializedStatus(pdv.castContent()));
            } else if (content instanceof Map) {
                pdv.setContent(extractMapStatus(pdv.castContent()));
            } else {
                throw new IllegalStateException("Unknown type of content for todo: " + content.getClass().getName());
            }
        }
    }

    public TodoStatus(@NonNull final TodoItem todoItem, @NonNull final Person.Id pid) {
        this(todoItem, createNewTodoPDV(todoItem, pid));
    }

    public String getTripId() {
        return getTodoItem().getTripId();
    }

    public DataId getDataId() {
        return getTodoItem().getDataId();
    }

    /**
     * The user is the person this {@link TodoItem} applies to. This is different from the owner, which is responsible
     * for managing the {@code TodoItem}. For example, an admin might be the owner, but a normal user might be the
     * user.
     *
     * @return The person this {@link TodoItem} applies to.
     */
    public Person.Id getUserId() {
        return getPersonDataValue().getUserId();
    }

    public LocalDateTime getCreated() {
        return getTodoItem().getCreated();
    }

    public String getDescription() {
        return getTodoItem().getDescription();
    }

    public void setDescription(final String desc) {
        getTodoItem().setDescription(desc);
    }

    public String getMoreDetails() {
        return getTodoItem().getMoreDetails();
    }

    public void setMoreDetails(final String details) {
        getTodoItem().setMoreDetails(details);
    }

    public Status.StatusValue getStatusValue() {
        return getStatus().getValue();
    }

    public void setStatusValue(final Object statusValue) {
        getStatus().setValue(statusValue);
    }

    public LocalDateTime getLastUpdate() {
        return getStatus().getLastUpdate();
    }

    public String getNotes() {
        return getStatus().getNotes();
    }

    public void setNotes(final String notes) {
        getStatus().setNotes(notes);
    }

    /**
     * This returns the person that can update this {@link TodoItem}. This is not necessarily the same as the user
     * this that this item is about.
     *
     * @return The id of the person responsible for updating this {@link TodoItem}.
     */
    public Person.Id getOwner() {
        return getStatus().getOwner();
    }

    public void setOwner(final Person.Id pid) {
        getStatus().setOwner(pid);
    }

    public Status.Priority getPriority() {
        return getStatus().getPriority();
    }

    public void setPriority(final Status.Priority priority) {
        getStatus().setPriority(priority);
    }

    public Status.Visibility getVisibility() {
        return getStatus().getVisibility();
    }

    public void setVisibility(final Status.Visibility visibility) {
        getStatus().setVisibility(visibility);
    }

    public TodoItem getTodoItem() {
        return todoItem;
    }

    public Status getStatus() {
        return getPersonDataValue().castContent();
    }

    public PersonDataValue getPersonDataValue() {
        return pdv;
    }

    /**
     * A to-do row's content with its owner changed from one person to another, in whichever of the three shapes a
     * row is stored in (the constructor reads the same three). Content that names another owner, or none, or that
     * reads as no status at all comes back as it was; a {@link Status} is changed in place, and a map or a text
     * keeps every other property exactly as it was written.
     *
     * <p>For a merge, which copies the duplicate's rows without the {@link TodoItem} a {@code TodoStatus} needs.
     * Copied as they were, a to-do the duplicate owned still named the duplicate, and only a status's owner or an
     * admin may change it, so the person who stays could not edit a to-do that had become their own.
     */
    public static Object contentWithOwner(final Object content, final Person.Id from, final Person.Id to) {
        if (content instanceof Status status) {
            ownerMoved(status, from, to);
            return content;
        }
        if (content instanceof Map<?, ?> map) {
            return mapWithOwner(map, from, to);
        }
        if (content instanceof String json) {
            return jsonWithOwner(json, from, to);
        }
        return content;
    }

    /** The owner a to-do row's content names, in any of its stored shapes; null for none, or for no status. */
    public static Person.Id ownerIn(final Object content) {
        if (content instanceof Status status) {
            return status.getOwner();
        }
        final Map<?, ?> map = content instanceof String json ? jsonMap(json) : asMap(content);
        final Object owner = map == null ? null : map.get("owner");
        if (owner instanceof Person.Id id) {
            return id;
        }
        return owner == null ? null : Person.Id.from(String.valueOf(owner));
    }

    private static Map<?, ?> asMap(final Object content) {
        return content instanceof Map<?, ?> map ? map : null;
    }

    private static boolean ownerMoved(final Status status, final Person.Id from, final Person.Id to) {
        if (!from.equals(status.getOwner())) {
            return false;
        }
        status.setOwner(to);
        return true;
    }

    /** The owner is put back in the form it was read in: an id as stored JSON gives it (text), or a typed one. */
    private static Map<?, ?> mapWithOwner(final Map<?, ?> map, final Person.Id from, final Person.Id to) {
        final Object owner = map.get("owner");
        if (owner == null || !from.getValue().equals(owner instanceof Person.Id id ? id.getValue() : owner)) {
            return map;
        }
        final Map<Object, Object> moved = new LinkedHashMap<>(map);
        moved.put("owner", owner instanceof Person.Id ? to : to.getValue());
        return moved;
    }

    /**
     * The text shape goes by the map's rule, so every property is carried as it was written, one this class does
     * not know included. Text that is no JSON object (not JSON at all, or the text "null") comes back untouched.
     */
    private static Object jsonWithOwner(final String json, final Person.Id from, final Person.Id to) {
        final Map<?, ?> map = jsonMap(json);
        final Map<?, ?> moved = map == null ? null : mapWithOwner(map, from, to);
        try {
            return moved == map ? json : DAO.getInstance().getMapper().writeValueAsString(moved);
        } catch (final IOException ex) {
            // A map just read from JSON writes back as JSON; if it ever does not, the row is copied as it was.
            return json;
        }
    }

    /** The JSON object a text holds; null when it holds none. */
    private static Map<?, ?> jsonMap(final String json) {
        try {
            return DAO.getInstance().getMapper().readValue(json, Object.class) instanceof Map<?, ?> map ? map : null;
        } catch (final IOException ex) {
            return null;
        }
    }

    private static PersonDataValue createNewTodoPDV(final TodoItem todo, final Person.Id userId) {
        return PersonDataValue.builder()
                .type(TODO_PERSON_DATA_VALUE_TYPE)
                .dataId(todo.getDataId())
                .userId(userId)
                .content(Status.builder().build())
                .build();
    }

    private Status extractSerializedStatus(final String statusJson) {
        try {
            return DAO.getInstance().getMapper().readValue(statusJson, Status.class);
        } catch (final IOException ex) {
            throw new IllegalStateException("Invalid JSON: " + statusJson);
        }
    }

    private Status extractMapStatus(final Map<String, Object> statusMap) {
        final Object value = statusMap.get("value");
        if (value == null) {
            throw new IllegalStateException("Status value cannot be null!");
        }
        final String notes = (String) statusMap.get("notes");
        final Object priority = statusMap.get("priority");
        final Object visibility = statusMap.get("visibility");
        final Object owner = statusMap.get("owner");
        final Object lastUpdate = statusMap.get("lastUpdate");
        return Status.builder()
                .value((value instanceof Status.StatusValue)
                        ? (Status.StatusValue) value : Status.StatusValue.valueOf(String.valueOf(value)))
                .priority((priority instanceof Status.Priority)
                        ? (Status.Priority) priority : Status.Priority.valueOf(String.valueOf(priority)))
                .visibility((visibility instanceof Status.Visibility)
                        ? (Status.Visibility) visibility : Status.Visibility.valueOf(String.valueOf(visibility)))
                .owner((owner instanceof Person.Id) ? (Person.Id) owner
                        : (owner == null) ? null : Person.Id.from(String.valueOf(owner)))
                .lastUpdate((lastUpdate instanceof LocalDateTime)
                        ? (LocalDateTime) lastUpdate : LocalDateTime.parse(String.valueOf(lastUpdate)))
                .notes(notes)
                .build();
    }
}
