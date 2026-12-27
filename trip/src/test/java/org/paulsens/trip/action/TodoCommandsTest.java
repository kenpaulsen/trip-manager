package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.util.List;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Status;
import org.paulsens.trip.model.TodoItem;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.util.RandomData;
import org.primefaces.model.dashboard.DashboardModel;
import org.primefaces.model.dashboard.DashboardWidget;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

public class TodoCommandsTest {
    private final TodoCommands todoCommands = new TodoCommands();

    /**
     * getTrip answers a miss with a blank trip carrying a freshly minted id -- never null -- so the miss must be
     * detected by comparing the answered id to the one asked for. Before that check, a todo pointing at a trip
     * nobody ever created sailed past the "trip not found" guard on the blank object instead of being refused.
     */
    @Test
    public void statusesForATodoOnANonexistentTripAreEmpty() {
        final TodoItem orphan = todoCommands.createTodo("no-such-trip-" + RandomData.genAlpha(8));
        assertEquals(todoCommands.getTodoStatusesForTodo(orphan), List.of());
    }

    @Test
    public void testCreateTodo() {
        final String tripId = RandomData.genAlpha(15);
        final TodoItem todo = todoCommands.createTodo(tripId);
        assertEquals(todo.getTripId(), tripId);
        assertNotNull(todo.getDataId());
        assertTrue(todo.getCreated().isEqual(LocalDateTime.now()) || todo.getCreated().isBefore(LocalDateTime.now()));
        assertNotNull(todo.getDescription());
        assertNull(todo.getMoreDetails());
    }

    /** The frozen "dataId|userId" anchors behind the todo page's per-request rows. */
    @Test
    public void frozenKeysResolveCurrentRowsInFrozenOrder() {
        final String tripId = RandomData.genAlpha(12);
        final TodoItem first = todoCommands.createTodo(tripId);
        final TodoItem second = todoCommands.createTodo(tripId);
        assertTrue(todoCommands.saveTodo(first));
        assertTrue(todoCommands.saveTodo(second));
        final Person.Id user = Person.Id.newInstance();
        assertTrue(todoCommands.saveTodoStatus(todoCommands.getOrCreateTodoStatus(first, user)));
        assertTrue(todoCommands.saveTodoStatus(todoCommands.getOrCreateTodoStatus(second, user)));

        final List<String> keys = todoCommands.todoKeysOf(List.of(
                todoCommands.getTodoStatus(second, user), todoCommands.getTodoStatus(first, user)));
        final List<TodoStatus> resolved = todoCommands.todosForFrozenKeys(tripId, keys);
        assertEquals(resolved.size(), 2);
        assertEquals(resolved.get(0).getDataId(), second.getDataId(), "Frozen order wins");
        assertEquals(resolved.get(1).getDataId(), first.getDataId());

        keys.add("no-such-todo|" + user.getValue());
        assertEquals(todoCommands.todosForFrozenKeys(tripId, keys).size(), 2, "Vanished keys are skipped");
        assertEquals(todoCommands.todosForFrozenKeys(null, keys), List.of());
        assertEquals(todoCommands.todosForFrozenKeys(tripId, null), List.of());
        assertEquals(todoCommands.todoKeysOf(null), List.of());
    }

    @Test
    public void testSaveTodo() {
        final TodoItem todo = todoCommands.createTodo(RandomData.genAlpha(12));
        assertTrue(todoCommands.saveTodo(todo));
        final TodoItem retrieved = todoCommands.getTodo(todo.getTripId(), todo.getDataId());
        assertEquals(retrieved, todo);
    }

    @Test
    public void testGetTodos() {
        final String tripId = RandomData.genAlpha(12);
        final TodoItem todo = todoCommands.createTodo(tripId);
        assertTrue(todoCommands.saveTodo(todo));
        assertTrue(todoCommands.saveTodo(todo)); // Make sure saving twice does not create 2 entries
        final TodoItem todo2 = todoCommands.createTodo(tripId);
        final DataId dataId = todo2.getDataId();
        final String description = RandomData.genAlpha(8);
        todo2.setDescription(description);
        final String details = RandomData.genAlpha(18);
        todo2.setMoreDetails(details);
        assertTrue(todoCommands.saveTodo(todo2));
        final List<TodoItem> todos = todoCommands.getTodos(tripId);
        assertEquals(todos.size(), 2);
        assertTrue(todos.contains(todo));
        assertTrue(todos.contains(todo2));
        final TodoItem todoFromGet = todos.get(todos.indexOf(todo2));
        assertEquals(todoFromGet.getCreated(), todo2.getCreated());
        assertEquals(todoFromGet.getDataId(), dataId);
        assertEquals(todoFromGet.getDescription(), description);
        assertEquals(todoFromGet.getMoreDetails(), details);
        assertEquals(todoFromGet.getTripId(), tripId);
    }

    @Test
    public void creatingSavingGettingTodoStatusWorks() {
        // Create...
        final String tripId = RandomData.genAlpha(22);
        final TodoItem todo = todoCommands.createTodo(tripId);
        final Person.Id pid = Person.Id.newInstance();
        final TodoStatus todoStatus = todoCommands.getOrCreateTodoStatus(todo, pid);
        assertEquals(todoStatus.getStatus().getValue(), Status.StatusValue.TODO);
        assertNull(todoStatus.getStatus().getNotes());
        assertEquals(todoStatus.getPersonDataValue().getType(), TodoStatus.TODO_PERSON_DATA_VALUE_TYPE);
        assertEquals(todoStatus.getPersonDataValue().getDataId(), todo.getDataId());
        assertEquals(todoStatus.getPersonDataValue().getUserId(), pid);
        assertEquals(todoStatus.getPersonDataValue().getContent(), todoStatus.getStatus());
        assertEquals(todoStatus.getTodoItem(), todo);
        // Modify...
        final String notes = RandomData.genAlpha(32);
        todoStatus.getStatus().setNotes(notes);
        todoStatus.getStatus().setValue(Status.StatusValue.IN_PROGRESS);
        assertTrue(todoCommands.saveTodoStatus(todoStatus));
        // Get Again...
        final TodoStatus todoStatusFromGet = todoCommands.getOrCreateTodoStatus(todo, pid);
        assertEquals(todoStatusFromGet.getStatus().getNotes(), notes);
        assertEquals(todoStatusFromGet.getStatus().getValue(), Status.StatusValue.IN_PROGRESS);
        // The shared cache returns value snapshots (not the same instance), so compare by content
        assertEquals(todoStatusFromGet.getTodoItem(), todoStatus.getTodoItem());
        assertEquals(todoStatusFromGet.getPersonDataValue().getDataId(),
                todoStatus.getPersonDataValue().getDataId());
        assertEquals(todoStatusFromGet.getPersonDataValue().getUserId(),
                todoStatus.getPersonDataValue().getUserId());
        assertEquals(todoStatusFromGet.getStatus(), todoStatus.getStatus());
    }

    @Test
    public void emptyDashWorks() {
        final String tripId = RandomData.genAlpha(22);
        final Person.Id pid = Person.Id.newInstance();

        final DashboardModel model = todoCommands.getTodoDashboard(
                todoCommands.getTodosForUser(tripId, pid, true), false);
        assertEquals(model.getWidgetCount(), 2);
        assertEquals(model.getWidget(0).getWidgetCount(), 0);
        assertEquals(model.getWidget(1).getWidgetCount(), 0);
    }

    @Test
    public void canGetDashboardModel() {
        final String tripId = RandomData.genAlpha(22);
        final Person.Id pid = Person.Id.newInstance();
        final TodoItem todo = todoCommands.createTodo(tripId);
        final String dataId = todo.getDataId().getValue();
        assertTrue(todoCommands.saveTodo(todo));                                // Create the Todo
        setTodoStatusForUser(tripId, todo, pid, Status.StatusValue.IN_PROGRESS); // Assign to user w/ in-progress
        setTodoStatusForUser(tripId, null, pid, Status.StatusValue.TODO);       // Add some more...
        setTodoStatusForUser(tripId, null, pid, Status.StatusValue.TODO);       // Add some more...
        setTodoStatusForUser(tripId, null, pid, Status.StatusValue.TODO);       // Add some more...
        setTodoStatusForUser(tripId, null, pid, Status.StatusValue.DONE);       // Add some more...
        setTodoStatusForUser(tripId, null, pid, Status.StatusValue.DONE);       // Add some more...

        final List<TodoStatus> todosToShow = todoCommands.getTodosForUser(tripId, pid, false);
        final DashboardModel model = todoCommands.getTodoDashboard(todosToShow, true);
        assertEquals(model.getWidgetCount(), 3);
        assertEquals(model.getWidget(0).getWidgetCount(), 3);
        assertEquals(model.getWidget(1).getWidgetCount(), 1);
        assertEquals(model.getWidget(2).getWidgetCount(), 2);
        assertEquals(model.getWidget(1).getWidget(0), TodoCommands.WIDGET_PREFIX + dataId + '-' + pid.getValue());

        // Modify and SAVE the status, then rebuild the DashboardModel from a fresh read. The shared cache returns
        // value snapshots, so unsaved mutations are no longer visible to other readers (the old per-JVM cache
        // aliased the same instance everywhere).
        final TodoStatus doneStatus = todoCommands.getOrCreateTodoStatus(todo, pid);
        doneStatus.getStatus().setValue("DONE");
        assertTrue(todoCommands.saveTodoStatus(doneStatus));
        final DashboardModel updatedModel = todoCommands.getTodoDashboard(
                todoCommands.getTodosForUser(tripId, pid, false), true);
        assertEquals(updatedModel.getWidget(0).getWidgetCount(), 3);
        assertEquals(updatedModel.getWidget(1).getWidgetCount(), 0);
        final DashboardWidget col2 = updatedModel.getWidget(2);
        assertEquals(col2.getWidgetCount(), 3);
        assertEquals(col2.getWidgets().get(col2.getWidgets().indexOf(todoCommands.getWidgetId(todo.getDataId(), pid))),
                TodoCommands.WIDGET_PREFIX + todo.getDataId().getValue() + '-' + pid.getValue());
    }

    /** A card moves by its id, and what the page draws from is the row that moved. */
    @Test
    public void aCardMovesTheRowThePageDrawsFrom() {
        final String tripId = RandomData.genAlpha(14);
        final Person.Id pid = Person.Id.newInstance();
        final TodoItem todo = ownedTodo(tripId, pid, pid);
        final TodoItem other = ownedTodo(tripId, pid, pid);
        final List<TodoStatus> rows = todoCommands.getTodosForUser(tripId, pid, false);
        final String card = todoCommands.getWidgetId(todo.getDataId(), pid);

        final TodoCommands.CardMove move = todoCommands.moveCard(rows, card, "DONE", pid, false);
        assertTrue(move.isMoved());
        assertFalse(move.isRefused());
        assertFalse(move.isGone());
        assertSame(move.getRow(), todoCommands.cardRow(rows, card), "the page's own row, not a second copy");
        assertEquals(move.getRow().getStatusValue(), Status.StatusValue.DONE);
        assertEquals(todoCommands.getTodoStatus(todo, pid).getStatusValue(), Status.StatusValue.DONE, "stored");
        assertEquals(todoCommands.getTodoStatus(other, pid).getStatusValue(), Status.StatusValue.TODO,
                "the other card stays where it was");
        assertEquals(todoCommands.countWithStatus(rows, "DONE"), 1);
        assertEquals(todoCommands.countWithStatus(rows, "TODO"), 1);
        assertEquals(todoCommands.countWithStatus(rows, "IN_PROGRESS"), 0);

        final TodoCommands.CardMove again = todoCommands.moveCard(rows, card, "DONE", pid, false);
        assertEquals(again.getOutcome(), TodoCommands.CardMove.Outcome.UNCHANGED, "already there: nothing to save");
        assertFalse(again.isMoved());
    }

    /**
     * A move changes the page's own row first. When the save is refused the row goes back, so the board, which
     * is redrawn from that same row, never shows a card moved that was not stored, and the page is told so
     * (it audits and says "saved" only for a move).
     */
    @Test
    public void aCardWhoseSaveFailsGoesBackToItsOldStatus() {
        final String tripId = RandomData.genAlpha(14);
        final Person.Id pid = Person.Id.newInstance();
        final TodoItem todo = ownedTodo(tripId, pid, pid);
        final List<TodoStatus> rows = todoCommands.getTodosForUser(tripId, pid, false);
        final String card = todoCommands.getWidgetId(todo.getDataId(), pid);

        final TodoCommands.CardMove failed = new UnsavedTodoCommands().moveCard(rows, card, "DONE", pid, false);
        assertEquals(failed.getOutcome(), TodoCommands.CardMove.Outcome.FAILED);
        assertFalse(failed.isMoved());
        assertFalse(failed.isRefused());
        assertFalse(failed.isGone());
        assertSame(failed.getRow(), todoCommands.cardRow(rows, card));
        assertEquals(failed.getRow().getStatusValue(), Status.StatusValue.TODO, "the page's row is put back");
        assertEquals(todoCommands.countWithStatus(rows, "DONE"), 0);
        assertEquals(todoCommands.getTodoStatus(todo, pid).getStatusValue(), Status.StatusValue.TODO, "not stored");
    }

    /** A board whose saves the store refuses. */
    private static final class UnsavedTodoCommands extends TodoCommands {
        @Override
        public boolean saveTodoStatus(final TodoStatus todoStatus) {
            return false;
        }
    }

    /** A to-do the office owns is the office's to move: the traveler is refused and nothing is stored. */
    @Test
    public void anOfficeCardIsRefusedToTheTravelerAndMovesForAnAdmin() {
        final String tripId = RandomData.genAlpha(14);
        final Person.Id pid = Person.Id.newInstance();
        final TodoItem todo = ownedTodo(tripId, pid, null);
        final List<TodoStatus> rows = todoCommands.getTodosForUser(tripId, pid, false);
        final String card = todoCommands.getWidgetId(todo.getDataId(), pid);

        final TodoCommands.CardMove refused = todoCommands.moveCard(rows, card, "IN_PROGRESS", pid, false);
        assertTrue(refused.isRefused());
        assertFalse(refused.isMoved());
        assertEquals(refused.getRow().getStatusValue(), Status.StatusValue.TODO, "the page's row is untouched");
        assertEquals(todoCommands.getTodoStatus(todo, pid).getStatusValue(), Status.StatusValue.TODO);

        assertTrue(todoCommands.moveCard(rows, card, "IN_PROGRESS", pid, true).isMoved());
        assertEquals(todoCommands.getTodoStatus(todo, pid).getStatusValue(), Status.StatusValue.IN_PROGRESS);
    }

    /** A card the page did not draw, and a status that does not exist, move nothing. */
    @Test
    public void aCardOffTheBoardOrAnUnknownStatusIsGone() {
        final String tripId = RandomData.genAlpha(14);
        final Person.Id pid = Person.Id.newInstance();
        final Person.Id stranger = Person.Id.newInstance();
        final TodoItem todo = ownedTodo(tripId, pid, pid);
        ownedTodo(tripId, stranger, stranger);
        final List<TodoStatus> rows = todoCommands.getTodosForUser(tripId, pid, false);
        final String card = todoCommands.getWidgetId(todo.getDataId(), pid);
        final String notDrawn = todoCommands.getWidgetId(todo.getDataId(), stranger);

        assertTrue(todoCommands.moveCard(rows, notDrawn, "DONE", pid, true).isGone());
        assertNull(todoCommands.moveCard(rows, notDrawn, "DONE", pid, true).getRow());
        assertTrue(todoCommands.moveCard(rows, card, "BLOCKED", pid, false).isGone());
        assertTrue(todoCommands.moveCard(rows, card, null, pid, false).isGone());
        assertTrue(todoCommands.moveCard(rows, null, "DONE", pid, false).isGone());
        assertTrue(todoCommands.moveCard(null, card, "DONE", pid, false).isGone());
        assertEquals(todoCommands.getTodoStatus(todo, pid).getStatusValue(), Status.StatusValue.TODO);
        assertEquals(todoCommands.countWithStatus(null, "TODO"), 0);
        assertEquals(todoCommands.countWithStatus(rows, "BLOCKED"), 0);
    }

    /** The board's columns, left to right, and nothing for a column it does not have. */
    @Test
    public void aColumnStandsForItsStatus() {
        assertEquals(todoCommands.statusOfColumn(0), "TODO");
        assertEquals(todoCommands.statusOfColumn(1), "IN_PROGRESS");
        assertEquals(todoCommands.statusOfColumn(2), "DONE");
        assertNull(todoCommands.statusOfColumn(3));
        assertNull(todoCommands.statusOfColumn(-1));
        assertNull(todoCommands.statusOfColumn(null));
        assertEquals(todoCommands.getBoardStatuses(),
                List.of(Status.StatusValue.TODO, Status.StatusValue.IN_PROGRESS, Status.StatusValue.DONE));
    }

    /** A saved to-do given to one person; a null owner is a to-do the office moves. */
    private TodoItem ownedTodo(final String tripId, final Person.Id pid, final Person.Id owner) {
        final TodoItem todo = todoCommands.createTodo(tripId);
        assertTrue(todoCommands.saveTodo(todo));
        final TodoStatus status = todoCommands.getOrCreateTodoStatus(todo, pid);
        status.setOwner(owner);
        assertTrue(todoCommands.saveTodoStatus(status));
        return todo;
    }

    private void setTodoStatusForUser(
            final String tripId, final TodoItem todo, final Person.Id pid, final Status.StatusValue status) {
        final TodoItem notNullTodo;
        if (todo == null) {
            notNullTodo = todoCommands.createTodo(tripId);
            assertTrue(todoCommands.saveTodo(notNullTodo));                     // Create the Todo
        } else {
            notNullTodo = todo;
        }
        final TodoStatus todoStatus = todoCommands.getOrCreateTodoStatus(notNullTodo, pid);
        todoStatus.getStatus().setValue(status);
        assertTrue(todoCommands.saveTodoStatus(todoStatus));                    // Save it
    }
}
