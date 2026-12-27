package org.paulsens.trip.action;

import com.sun.jsft.util.ELUtil;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.PageHtml;
import org.paulsens.trip.content.StripNotes;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Status;
import org.paulsens.trip.model.TodoItem;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.model.Trip;
import org.primefaces.model.dashboard.DashboardModel;
import org.primefaces.model.dashboard.DefaultDashboardModel;
import org.primefaces.model.dashboard.DefaultDashboardWidget;

@Slf4j
@Named("todo")
@ApplicationScoped
public class TodoCommands {
    static final String WIDGET_PREFIX = "status-";
    /** The board's columns, left to right: a column's index is its status's place in this list. */
    private static final List<Status.StatusValue> COLUMNS =
            List.of(Status.StatusValue.TODO, Status.StatusValue.IN_PROGRESS, Status.StatusValue.DONE);

    /**
     * What a move on the board did, for the page to say: the outcome, and the row when the board has it. A class
     * with getters, not a record: the page reads {@code moved}, {@code refused} and {@code gone}, and the
     * expression language's record resolver answers only a record's own components (it refuses {@code isMoved()}
     * with "property not found" on some servers instead of leaving it to the bean resolver).
     */
    public static final class CardMove {
        public enum Outcome {
            MOVED,
            UNCHANGED,
            REFUSED,
            GONE,
            FAILED
        }

        private final Outcome outcome;
        private final TodoStatus row;

        CardMove(final Outcome outcome, final TodoStatus row) {
            this.outcome = outcome;
            this.row = row;
        }

        public Outcome getOutcome() {
            return outcome;
        }

        public TodoStatus getRow() {
            return row;
        }

        public boolean isMoved() {
            return outcome == Outcome.MOVED;
        }

        public boolean isRefused() {
            return outcome == Outcome.REFUSED;
        }

        public boolean isGone() {
            return outcome == Outcome.GONE;
        }
    }

    @Getter(lazy = true, value = AccessLevel.PRIVATE)
    private final TripCommands tripCommands = findTripCommands();

    public TodoItem createTodo(final String tripId) {
        return TodoItem.builder()
                .tripId(tripId)
                .dataId(DataId.newInstance())
                .description("")
                .build();
    }

// FIXME: Create an admin feature that lists todo's by:
//          - All todo's for a trip (filter by person?) (maybe page loops through todoItem's lists description
//            w/ 3 columns for people by status)
// FIXME: Create a person page that lists all their todo's regardless of trip
// FIXME: Add "public" tasks where I can show my tasks so others know what I'm doing
// FIXME: Add deadlines

    public boolean saveTodo(final TodoItem todo) {
        // Typed HTML that the to-do page writes unescaped (medjugorje#158): every save path meets the allowlist.
        todo.setMoreDetails(PageHtml.cleanOrNull(todo.getMoreDetails()));
        return PageSaves.saveOrGrowl(() -> DAO.getInstance().saveTodo(todo),
                () -> Text.get("feedback.todoCommands.saveError", todo.getDescription(), todo.getTripId()),
                () -> Text.get("feedback.todoCommands.saveFailed", todo.getDescription(), todo.getTripId()), "todo");
    }

    public List<TodoItem> getTodos(final String tripId) {
        try {
            return DAO.getInstance().getTodoItems(tripId, Cached.NO);
        } catch (final RuntimeException ex) {
            log.error("Failed to get todos for trip '" + tripId + "'!", ex);
            return Collections.emptyList();
        }
    }

    public List<TodoStatus> getTodosForUser(final String tripId, final Person.Id userId, final boolean isAdmin) {
        return getTodos(tripId).stream()
                .map(todo -> getTodoStatus(todo, userId))
                .filter(Objects::nonNull)
                .filter(status -> isAdmin || (status.getVisibility() == Status.Visibility.USER))
                .toList();
    }

    public DataId dataIdFrom(final String id) {
        return DataId.from(id);
    }

    /** The frozen row anchors for the todo page's dialogs: "dataId|userId" SCALARS the view may keep. */
    public List<String> todoKeysOf(final List<TodoStatus> statuses) {
        final List<String> keys = new ArrayList<>();
        if (statuses != null) {
            for (final TodoStatus status : statuses) {
                keys.add(status.getDataId().getValue() + "|" + status.getUserId().getValue());
            }
        }
        return keys;
    }

    /**
     * The CURRENT status rows for the frozen keys, in the frozen order (vanished todos are skipped): the
     * page's per-row dialogs bind straight into their row object, so decode must see the same row at the
     * same position the render produced. Every todo mutation on the page redirects, which is what re-runs
     * the freeze.
     */
    public List<TodoStatus> todosForFrozenKeys(final String tripId, final List<String> keys) {
        final List<TodoStatus> statuses = new ArrayList<>();
        if (tripId == null || keys == null) {
            return statuses;
        }
        for (final String key : keys) {
            final int split = key.indexOf('|');
            final TodoItem todo = getTodo(tripId, DataId.from(key.substring(0, split)));
            final TodoStatus status = (todo == null) ? null
                    : getTodoStatus(todo, Person.Id.from(key.substring(split + 1)));
            if (status != null) {
                statuses.add(status);
            }
        }
        return statuses;
    }

    public TodoItem getTodo(final String tripId, final DataId dataId) {
        if (tripId == null) {
            log.error("getTodo() called with null tripId.");
            return null;
        }
        if (dataId == null) {
            log.error("getTodo() called with null PersonDataValue ID.");
            return null;
        }
        try {
            return DAO.getInstance().getTodoItem(tripId, dataId, Cached.NO).orElse(null);
        } catch (final RuntimeException ex) {
            log.error("Failed to get trip '" + tripId + "' todo for '" + dataId.getValue() + "'!", ex);
            return null;
        }
    }

    public TodoStatus getOrCreateTodoStatus(final TodoItem todo, final Person.Id userId) {
        final TodoStatus result = getTodoStatus(todo, userId);
        return (result == null) ? new TodoStatus(todo, userId) : result;
    }

    public TodoStatus getTodoStatus(final TodoItem todo, final Person.Id userId) {
        final PersonDataValue pdv = PersonDataValueCommands.getPersonDataValue(userId, todo.getDataId());
        return (pdv == null) ? null : new TodoStatus(todo, pdv);
    }

    public String getWidgetId(final DataId dataId, final Person.Id pid) {
        if (dataId == null) {
            log.warn("DataId is null, cannot create widget id!");
            return null;
        }
        if (pid == null) {
            log.warn("Person id is null, cannot create widget id!");
            return null;
        }
        return WIDGET_PREFIX + dataId.getValue() + '-' + pid.getValue();
    }

    public TodoStatus getTodoStatusUsingWidgetId(final String trip, final String widgetId) {
        final TodoItem todo = getTodo(trip, dataIdFromWidgetId(widgetId));
        return getTodoStatus(todo, personIdFromWidgetId(widgetId));
    }

    private DataId dataIdFromWidgetId(final String widgetId) {
        final String dataIdAndUserId = widgetId.substring(WIDGET_PREFIX.length());
        return DataId.from(dataIdAndUserId.substring(0, dataIdAndUserId.indexOf('-')));
    }

    private Person.Id personIdFromWidgetId(final String widgetId) {
        return Person.Id.from(widgetId.substring(widgetId.indexOf('-', WIDGET_PREFIX.length() + 1) + 1));
    }

    public boolean saveTodoStatus(final TodoStatus todoStatus) {
        return PersonDataValueCommands.savePersonDataValue(todoStatus.getPersonDataValue());
    }

    /**
     * This method will create or update todo metadata and apply common attributes to a list of users. If any of the
     * users have custom values already set, those values may be overwritten because we don't know any better.
     */
    public void saveTodoAndStatuses(
            final Person.Id[] people,
            final DataId dataId,
            final Trip theTrip,
            final String todoOwner,
            final String desc,
            final String moreDetails,
            final Status.Visibility todoVis,
            final Status.Priority todoPriority) {
        if (!checkRequiredInputs(people, desc)) {
            // Abort
            return;
        }
        // Todo info
        final TodoItem theTodo;
        if (dataId == null) {
            theTodo = createTodo(theTrip.getId());
        } else {
            theTodo = getTodo(theTrip.getId(), dataId);
        }
        theTodo.setDescription(desc);
        final PageHtml.Cleaned details = PageHtml.cleanNoting(moreDetails);
        theTodo.setMoreDetails(moreDetails == null ? null : details.body());
        if (saveTodo(theTodo)) {
            warnOfRemovals(StripNotes.lines("More details", details));
        }

        // Set Status info for all the people now assigned this task...
        final HashSet<Person.Id> assignedPeople = new HashSet<>();
        for (Person.Id pid : people) {
            final TodoStatus userTodoStatus = getOrCreateTodoStatus(theTodo, pid);
            userTodoStatus.setOwner(getTodoOwner(todoOwner, userTodoStatus, pid));
            userTodoStatus.setVisibility(todoVis);
            userTodoStatus.setPriority(todoPriority);
            saveTodoStatus(userTodoStatus);
            assignedPeople.add(pid);
        }
        // Now remove anyone that was prev assigned, but is no longer assigned...
        for (final Person.Id pid : theTrip.getPeople()) {
            if (assignedPeople.contains(pid)) {
                continue;
            }
            // Make sure they don't have this assigned anymore..
            final TodoStatus userTodoStatus = getTodoStatus(theTodo, pid);
            if ((userTodoStatus != null) && (userTodoStatus.getVisibility() != Status.Visibility.DELETED)) {
                // We will *ONLY* update to visibility == deleted
                userTodoStatus.setVisibility(Status.Visibility.DELETED);
                saveTodoStatus(userTodoStatus);
            }
        }
        setRunScript("newTodoError = false;");
        final String msg = Text.get("feedback.todoCommands.created", desc);
        PageFeedback.info(msg);
    }

    private boolean checkRequiredInputs(final Person.Id[] people, final String desc) {
        boolean goodRequest = true;
        if (people == null || people.length == 0) {
            final String selPeopleId = (String) getRequestAttribute("selPeopleId").orElse(null);
            final String msg = Text.get("feedback.todoCommands.selectPerson");
            TripUtilCommands.addMessage(selPeopleId, new FacesMessage(FacesMessage.SEVERITY_ERROR, msg, msg));
            setRunScript("newTodoError = true;");
            goodRequest = false;
        }
        if (desc == null || desc.isBlank()) {
            final String descClientId = (String) getRequestAttribute("newTodoDescClientId").orElse(null);
            final String msg = Text.get("feedback.todoCommands.needsDescription");
            TripUtilCommands.addMessage(descClientId, new FacesMessage(FacesMessage.SEVERITY_ERROR, msg, msg));
            setRunScript("newTodoError = true;");
            goodRequest = false;
        }
        return goodRequest;
    }

    public boolean userCanEdit(final TodoStatus todoStatus, final Person.Id pid, final boolean isAdmin) {
        final Person.Id owner = todoStatus.getOwner();
        return isAdmin || ((owner != null) && owner.equals(pid));
    }

    /**
     * The row a card stands for, looked up among the rows the page resolved from its frozen keys. A card id the
     * page did not draw finds nothing, so a move can never reach a row that is not on this board.
     */
    public TodoStatus cardRow(final List<TodoStatus> rows, final String widgetId) {
        if (rows == null || widgetId == null) {
            return null;
        }
        for (final TodoStatus row : rows) {
            if (widgetId.equals(getWidgetId(row.getDataId(), row.getUserId()))) {
                return row;
            }
        }
        return null;
    }

    /** The board's statuses in column order, for the page to draw a heading, a count and a menu entry for each. */
    public List<Status.StatusValue> getBoardStatuses() {
        return COLUMNS;
    }

    /** The status a board column stands for (the enum's name), or null for a column the board does not have. */
    public String statusOfColumn(final Integer column) {
        return (column == null || column < 0 || column >= COLUMNS.size()) ? null : COLUMNS.get(column).name();
    }

    /** How many of the rows are in the named status: the count beside a column's heading. */
    public int countWithStatus(final List<TodoStatus> rows, final String status) {
        final Status.StatusValue wanted = statusNamed(status);
        if (rows == null || wanted == null) {
            return 0;
        }
        return (int) rows.stream().filter(row -> row.getStatusValue() == wanted).count();
    }

    /**
     * Moves a card of the board to another status, for a drag and for the card's status menu alike. Who may move
     * it is {@link #userCanEdit}, asked again here: the page hides the menu and holds the card still for anyone
     * else, but the request names the card, and a request can be written by hand.
     *
     * <p>The row changed is the one in {@code rows}, the list the page draws from, never a second copy: the page
     * redraws after a move, and a read made right after the write may still answer the old status.
     */
    public CardMove moveCard(final List<TodoStatus> rows, final String widgetId, final String status,
            final Person.Id subject, final boolean isAdmin) {
        final TodoStatus row = cardRow(rows, widgetId);
        final Status.StatusValue target = statusNamed(status);
        if (row == null || target == null) {
            return new CardMove(CardMove.Outcome.GONE, null);
        }
        if (!userCanEdit(row, subject, isAdmin)) {
            return new CardMove(CardMove.Outcome.REFUSED, row);
        }
        final Status.StatusValue before = row.getStatusValue();
        if (before == target) {
            return new CardMove(CardMove.Outcome.UNCHANGED, row);
        }
        row.setStatusValue(target);
        if (!saveTodoStatus(row)) {
            // Not stored, so the board must not draw it moved.
            row.setStatusValue(before);
            return new CardMove(CardMove.Outcome.FAILED, row);
        }
        return new CardMove(CardMove.Outcome.MOVED, row);
    }

    private static Status.StatusValue statusNamed(final String status) {
        for (final Status.StatusValue value : Status.StatusValue.values()) {
            if (value.name().equals(status)) {
                return value;
            }
        }
        return null;
    }

    public DashboardModel getTodoDashboard(final List<TodoStatus> todos, final boolean showDone) {
        final DashboardModel model = new DefaultDashboardModel();
        model.addWidget(new DefaultDashboardWidget()); // To do
        model.addWidget(new DefaultDashboardWidget()); // In progress
        if (showDone) {
            model.addWidget(new DefaultDashboardWidget()); // Done
        }
        todos.forEach(todoStatus -> addTodoToDash(model, todoStatus, showDone));
        return model;
    }

    public boolean isAssignedTodo(final TodoItem todo, final Person.Id userId) {
        return PersonDataValueCommands.getPersonDataValue(userId, todo.getDataId()) != null;
    }

    public String statusToTagSeverity(final TodoStatus status) {
        return switch (status.getStatusValue()) {
            case TODO -> "warning";
            case IN_PROGRESS -> "info";
            case DONE -> "success";
        };
    }

    public String priorityToTagSeverity(final TodoStatus status) {
        return switch (status.getPriority()) {
            case OPTIONAL -> "success";
            case LOW -> "info";
            case NORMAL -> "primary";
            case HIGH -> "warning";
            case CRITICAL -> "danger";
        };
    }

    /**
     * This effectively gets all the people assigned to a {@link TodoItem} plus the status.
     * @param todo      The {@link TodoItem} to search.
     * @return  All the {@link TodoStatus}es for the given {@link TodoItem}.
     */
    public List<TodoStatus> getTodoStatusesForTodo(final TodoItem todo) {
        if (todo == null) {
            log.warn("getTodoStatusesForTodo invoked with null todo!");
            return List.of();
        }
        // getTrip answers a miss with a blank trip carrying a freshly minted id, never null, so the miss is
        // detected the way BaseResource.findTrip does it: a real trip's id equals the one that was asked for.
        final Trip trip = getTripCommands().getTrip(todo.getTripId());
        if (trip == null || !todo.getTripId().equals(trip.getId())) {
            log.warn("Trip not found in getTodoStatusesForTodo!");
            return List.of();
        }
        return trip.getPeople().stream()
                .map(pid -> getTodoStatus(todo, pid))
                .filter(Objects::nonNull)
                .filter(status -> status.getVisibility() != Status.Visibility.DELETED)
                .toList();
    }

    public List<Person.Id> getPeopleForTodoItem(final TodoItem todo) {
        return getTodoStatusesForTodo(todo).stream().map(status -> status.getPersonDataValue().getUserId()).toList();
    }

    // Adds the dashboard model assuming 2 or 3 columns: "to do", "in progress", and optional "done". It adds these
    // under the name defined by the "dataId"
    private void addTodoToDash(final DashboardModel dashModel, final TodoStatus status, final boolean showDone) {
        final int column;
        final Status.StatusValue statusValue = status.getStatusValue();
        if (statusValue == Status.StatusValue.TODO) {
            column = 0;
        } else if (statusValue == Status.StatusValue.IN_PROGRESS) {
            column = 1;
        } else if (statusValue == Status.StatusValue.DONE) {
            column = showDone ? 2 : -1;
        } else {
            log.warn("Unknown Todo Status: " + statusValue);
            column = -1;
        }
        if (column != -1) {
            dashModel.getWidget(column).addWidget(getWidgetId(status.getDataId(), status.getUserId()));
        }
    }

    private TripCommands findTripCommands() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx != null) {
            return (TripCommands) ELUtil.getInstance().eval("#{trip}");
        }
        return new TripCommands();
    }

    /**
     * This method sets a request attribute that contains a JS script to be executed on page rendering.
     * @param script    The script to execute.
     */
    public void setRunScript(final String script) {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx != null) {
            ctx.getExternalContext().getRequestMap().put("runScript", script);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> Optional<T> getRequestAttribute(final String attName) {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        final T result = (ctx == null) ? null : (T) ctx.getExternalContext().getRequestMap().get(attName);
        return Optional.ofNullable(result);
    }

    private Person.Id getTodoOwner(final String todoOwner, final TodoStatus status, final Person.Id currUser) {
        final Person.Id result;
        if (todoOwner == null || "ADMIN".equals(todoOwner.trim())) {
            result = null;
        } else if ("USER".equals(todoOwner.trim())) {
            // If the owner is already set, leave it set
            result = (status.getOwner() != null) ? status.getOwner() : currUser;
        } else {
            result = Person.Id.from(todoOwner.trim());
        }
        return result;
    }

    /**
     * Says exactly what the allowlist took out of a to-do's details (the owner's rule: never silently). The page
     * redirects after this save, so the message is kept for the page that follows.
     */
    private static void warnOfRemovals(final List<String> removed) {
        if (!removed.isEmpty()) {
            PageFeedback.keepForNextPage();
            PageFeedback.warn(StripNotes.savedNotice(removed));
        }
    }

    /** A to-do's details as the page writes them: through the allowlist ({@link PageHtml}). "" for none. */
    public String detailsHtml(final TodoStatus status) {
        return status == null ? "" : PageHtml.clean(status.getMoreDetails());
    }
}
