package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Value;
import org.paulsens.trip.action.LedgerCommands.Statement;
import org.paulsens.trip.action.LedgerCommands.TripBalances;
import org.paulsens.trip.action.LedgerCommands.TripGroup;
import org.paulsens.trip.action.LedgerCommands.TripOrgBalance;
import org.paulsens.trip.action.LodgingViews.ItineraryRow;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Status;
import org.paulsens.trip.model.TodoStatus;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;

/**
 * The trip Overview page ({@code #{tripOverview}}, {@code trip/overview.xhtml}): one screen of small tiles
 * about a trip for one person, each tile a summary of a page the trip already has.
 *
 * <p>Nothing here decides who may see what, and nothing here reads a fact a second way. Every tile is assembled
 * from what the bean behind its own page answers for this viewer: the itinerary's rows
 * ({@code lodging.itineraryRowsFor}, behind {@link ItineraryAccess}), the to-do page's statuses
 * ({@code todo.getTodosForUser}), the Balance page's card for the trip ({@code ledger.balanceCards}), the
 * album the photos page shows ({@code media.getInSlot}, or {@code chatAlbum.albumFor} for somebody the album
 * admits only through the chat) and the People page's balances ({@code ledger.tripAndOrgBalances}). The page
 * passes most of them in; the ones asked from here are named in the constructor.
 *
 * <p>"Now" and "next" on the schedule are NOT decided here. An event's times are local to where it happens and
 * the travelers are there, while this server's clock is UTC, so the page's script picks them against the
 * browser's clock ({@code resources/trip-js/tripOverview.js}). {@link #agenda} only drops what is long over and
 * marks the few events a browser without scripts lists.
 */
@Named("tripOverview")
@ApplicationScoped
public class TripOverviewCommands {

    /** The events a browser without scripts lists: the next few by this server's clock. */
    static final int LISTED_EVENTS = 4;
    /** The most events the page carries for its script to choose from: today's and the ones that follow. */
    static final int MAX_EVENTS = 60;
    /** The open to-dos the tile names; the rest are a count that links to the To-dos page. */
    static final int MAX_TODOS = 5;
    /**
     * How long after its end an event is still handed to the page. A traveler's clock is up to 14 hours ahead
     * of this server's and 12 behind, and the tile shows what already happened earlier in THEIR day, so
     * anything that ended within two days may still be part of it. The script hides what is not.
     */
    static final Duration CLOCK_SLACK = Duration.ofDays(2);

    private static final DateTimeFormatter LOCAL_MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private static final Agenda NO_AGENDA = new Agenda(List.of(), null);
    private static final Todos NO_TODOS = new Todos(List.of(), 0, 0);

    private final Supplier<LocalDateTime> clock;
    private final BiFunction<Person.Id, Trip, Statement> balanceCards;
    private final BiFunction<String, Person.Id, List<TodoStatus>> todoRows;
    private final Function<String, List<MediaItem>> album;
    private final BiFunction<String, Person.Id, List<MediaItem>> chatAlbum;

    public TripOverviewCommands() {
        this(LocalDateTime::now, TripOverviewCommands::liveBalanceCards, TripOverviewCommands::liveTodoRows,
                TripOverviewCommands::liveAlbum, TripOverviewCommands::liveChatAlbum);
    }

    /** Test seam: this server's clock, and the four reads this bean asks for itself (the page passes the rest). */
    TripOverviewCommands(final Supplier<LocalDateTime> clock,
            final BiFunction<Person.Id, Trip, Statement> balanceCards,
            final BiFunction<String, Person.Id, List<TodoStatus>> todoRows,
            final Function<String, List<MediaItem>> album,
            final BiFunction<String, Person.Id, List<MediaItem>> chatAlbum) {
        this.clock = clock;
        this.balanceCards = balanceCards;
        this.todoRows = todoRows;
        this.album = album;
        this.chatAlbum = chatAlbum;
    }

    // ------------------------------------------------------------------ the live reads

    /** The Balance page's cards for the trip's organization, with this trip's card even when it has no rows. */
    private static Statement liveBalanceCards(final Person.Id subject, final Trip trip) {
        return new LedgerCommands().balanceCards(List.of(subject), trip.getOrgId(), trip.getId());
    }

    /** The to-do page's rows for a traveler: never the administrators' view, which lists removed ones too. */
    private static List<TodoStatus> liveTodoRows(final String tripId, final Person.Id person) {
        return new TodoCommands().getTodosForUser(tripId, person, false);
    }

    private static List<MediaItem> liveAlbum(final String tripId) {
        return new MediaCommands().getInSlot(ChatPhotos.slotFor(tripId));
    }

    private static List<MediaItem> liveChatAlbum(final String tripId, final Person.Id reader) {
        return new ChatAlbumAccess().albumFor(tripId, reader);
    }

    // ------------------------------------------------------------------ the schedule

    /**
     * What the schedule and room tiles draw from one person's itinerary rows: the events that are not long
     * over, in date order, and the stay they are in or go to next ({@link #stayOf}). Empty unless the viewer has
     * the person's FULL itinerary ({@code sharedItinerary.access}): the rows carry the private notes and the room.
     *
     * @param access {@code sharedItinerary.access(trip, person)}: {@code FULL}, {@code SHARED} or {@code NONE}
     * @param rows   {@code lodging.itineraryRowsFor(trip, person)}, already in the order the itinerary shows
     */
    public Agenda agenda(final String access, final List<ItineraryRow> rows) {
        if (rows == null || !ItineraryAccess.Level.FULL.name().equals(access)) {
            return NO_AGENDA;
        }
        final LocalDateTime now = clock.get();
        final LocalDateTime floor = now.minus(CLOCK_SLACK);
        final List<Event> events = new ArrayList<>();
        int listed = 0;
        for (final ItineraryRow row : rows) {
            if (row.getEffectiveStart() == null || row.isLodging() || endOf(row).isBefore(floor)
                    || events.size() >= MAX_EVENTS) {
                continue;
            }
            final boolean ahead = !endOf(row).isBefore(now) && listed < LISTED_EVENTS;
            events.add(eventOf(row, ahead, ahead && listed == 0));
            listed += ahead ? 1 : 0;
        }
        return new Agenda(List.copyOf(events), stayOf(rows, now, floor));
    }

    /**
     * The stay the room tile shows: the first one not yet checked out of, so the hotel they are in or go to
     * next. Only when there is none, the last one left within {@link #CLOCK_SLACK}: on the trip's last morning
     * this server's clock may already be past a check-out the traveler has not reached. No script judges the
     * stay as one judges the events, so the slack alone must never keep a hotel already left ahead of the next
     * (it showed Hotel A for two days into Hotel B).
     */
    private static ItineraryRow stayOf(final List<ItineraryRow> rows, final LocalDateTime now,
            final LocalDateTime floor) {
        ItineraryRow justLeft = null;
        for (final ItineraryRow row : rows) {
            if (!row.isLodging() || row.getEffectiveStart() == null || endOf(row).isBefore(floor)) {
                continue;
            }
            if (!endOf(row).isBefore(now)) {
                return row;
            }
            justLeft = row;
        }
        return justLeft;
    }

    /**
     * A row's end as the itinerary shows it. An event nobody gave an end ({@link TripEvent#isFillerEnd}: it is
     * stored with a filler) is a moment, over as it starts: the tile never calls it "now" on an hour nobody chose.
     * A stay's end is its check-out and always counts.
     */
    private static LocalDateTime endOf(final ItineraryRow row) {
        final LocalDateTime end = row.getEffectiveEnd();
        final boolean none = end == null
                || !"LODGING".equals(row.getType()) && TripEvent.isFillerEnd(row.getEffectiveStart(), end);
        return none ? row.getEffectiveStart() : end;
    }

    private static Event eventOf(final ItineraryRow row, final boolean listed, final boolean lead) {
        return new Event(row.getId(), row.getType(), row.getTitle(), row.getNotes(), row.getPrivNote(),
                row.getEffectiveStart(), endOf(row), listed, lead);
    }

    /** A date and time as the script reads it: local to the event, with no zone, to the minute. */
    static String localMinute(final LocalDateTime when) {
        return when == null ? "" : LOCAL_MINUTE.format(when);
    }

    /** A trip's day as the countdown script reads it ({@code YYYY-MM-DD}); blank for none. */
    public String isoDay(final LocalDateTime when) {
        return when == null ? "" : when.toLocalDate().toString();
    }

    // ------------------------------------------------------------------ to-dos

    /**
     * The to-dos tile: what is still open, most pressing first, and how many are done. Only what the traveler
     * is shown on the To-dos page counts, whatever list is passed: a removed to-do and one kept for the
     * administrators are in neither number.
     */
    public Todos todos(final List<TodoStatus> statuses) {
        if (statuses == null) {
            return NO_TODOS;
        }
        final List<TodoStatus> shown = statuses.stream()
                .filter(status -> status.getVisibility() == Status.Visibility.USER)
                .toList();
        final List<TodoRow> open = shown.stream()
                .filter(status -> status.getStatusValue() != Status.StatusValue.DONE)
                .sorted(Comparator.comparing(TodoStatus::getPriority).reversed())
                .map(TripOverviewCommands::todoRowOf)
                .toList();
        return new Todos(open, shown.size(), shown.size() - open.size());
    }

    private static TodoRow todoRowOf(final TodoStatus status) {
        return new TodoRow(status.getDescription(), status.getPriority(),
                status.getStatusValue() == Status.StatusValue.IN_PROGRESS, status.getOwner() == null);
    }

    // ------------------------------------------------------------------ the balance

    /**
     * The Balance page's card for this trip, for one person: the same group, so the same figures, the same
     * "covered by a credit" and the same answer to whether a payment is offered. Null when the ledger shows
     * this viewer no card for the trip (nobody signed in, a person out of their reach, a trip with no
     * organization, which has no ledger).
     */
    public TripGroup balance(final Trip trip, final Person.Id subject) {
        if (trip == null || subject == null || trip.getOrgId() == null || trip.getOrgId().isBlank()) {
            return null;
        }
        final Statement statement = balanceCards.apply(subject, trip);
        return statement == null ? null : statement.trips().stream()
                .filter(group -> group.assigned() && trip.getId().equals(group.tripId()))
                .findFirst().orElse(null);
    }

    /**
     * How many travelers owe on this trip's books and how much, from the People page's figures
     * ({@code ledger.tripAndOrgBalances}): only the rows that read lets this viewer see are counted.
     */
    public Owing owing(final TripBalances balances) {
        if (balances == null) {
            return new Owing(0, 0L);
        }
        final List<TripOrgBalance> due = balances.byPerson().values().stream()
                .filter(row -> row.visible() && row.tripCents() < 0L)
                .toList();
        return new Owing(due.size(), -due.stream().mapToLong(TripOrgBalance::tripCents).sum());
    }

    // ------------------------------------------------------------------ photos

    /**
     * The newest photos of the trip's album, as the photos page would show them to this person.
     *
     * @param fullAlbum the photos page's own test for the whole album (on the roster, or a trip viewer); anyone
     *                  else is admitted only through the chat and gets the rows the chat shows them
     */
    public List<MediaItem> recentPhotos(final Trip trip, final Person.Id viewer, final boolean fullAlbum,
            final int max) {
        if (trip == null || viewer == null) {
            return List.of();
        }
        final List<MediaItem> rows = fullAlbum ? album.apply(trip.getId()) : chatAlbum.apply(trip.getId(), viewer);
        return (rows == null ? List.<MediaItem>of() : rows).stream()
                .sorted(Comparator.comparing(MediaItem::getUploaded,
                        Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder())).reversed())
                .limit(Math.max(0, max))
                .toList();
    }

    // ------------------------------------------------------------------ the trip's staff

    /**
     * The trip's staff as people, the spiritual directors and then the coordinators, for the people tile. A trip
     * that names its staff only in words (a row older than the id lists) has none here; the page writes those
     * words instead.
     */
    public List<Staff> staff(final Trip trip) {
        final List<Staff> staff = new ArrayList<>();
        if (trip != null) {
            addStaff(staff, trip, trip.getDirectorIds(), "common.spiritualDirector");
            addStaff(staff, trip, trip.getFacilitatorIds(), "common.coordinators");
        }
        return staff;
    }

    private static void addStaff(final List<Staff> staff, final Trip trip, final List<Person.Id> ids,
            final String roleKey) {
        boolean first = true;
        for (final Person.Id id : ids == null ? List.<Person.Id>of() : ids) {
            if (id != null) {
                staff.add(new Staff(id, roleKey, first, trip.getPeople().contains(id)));
                first = false;
            }
        }
    }

    // ------------------------------------------------------------------ a family on the trip

    /**
     * The people of the viewer's own circle who travel on this trip (the viewer, then whoever they manage), each
     * with their open to-dos and their balance, for a family manager's switch between them. Empty when there
     * is nobody to switch to: a circle of one who is already the person shown.
     *
     * @param viewer the signed-in person
     * @param shown  the person the page is showing
     */
    public List<FamilyRow> family(final Trip trip, final Person viewer, final Person.Id shown) {
        if (trip == null || viewer == null) {
            return List.of();
        }
        final Set<Person.Id> circle = new LinkedHashSet<>();
        circle.add(viewer.getId());
        circle.addAll(viewer.getManagedUsers());
        final List<Person.Id> traveling = circle.stream().filter(trip.getPeople()::contains).toList();
        if (traveling.isEmpty() || (traveling.size() == 1 && traveling.get(0).equals(shown))) {
            return List.of();
        }
        return traveling.stream().map(member -> familyRowOf(trip, member, shown)).toList();
    }

    private FamilyRow familyRowOf(final Trip trip, final Person.Id member, final Person.Id shown) {
        return new FamilyRow(member, member.equals(shown), todos(todoRows.apply(trip.getId(), member)),
                balance(trip, member));
    }

    // ------------------------------------------------------------------ what the page reads

    /** The schedule tile's events and the room tile's stay (null for none). */
    @Value
    public static class Agenda {
        List<Event> events;
        ItineraryRow stay;
    }

    /** One event of the schedule tile. {@code notes} and {@code privNote} are the itinerary's cleaned HTML. */
    @Value
    public static class Event {
        String id;
        String type;
        String title;
        String notes;
        String privNote;
        LocalDateTime start;
        LocalDateTime end;
        /** Listed for a browser without scripts: one of the next few by the server's clock. */
        boolean listed;
        /** The first of the listed ones: the row that shows its notes until the script picks its own. */
        boolean lead;

        public String getStartIso() {
            return localMinute(start);
        }

        public String getEndIso() {
            return localMinute(end);
        }

        /** The icon for the kind of event, as the trip pages draw them. */
        public String getIcon() {
            return switch (type == null ? "" : type) {
                case "FLIGHT" -> "pi-send";
                case "GROUND" -> "pi-car";
                default -> "pi-calendar";
            };
        }
    }

    /** The to-dos tile: the open ones in order, and the two counts. */
    @Value
    public static class Todos {
        List<TodoRow> open;
        int total;
        int done;

        /** The open to-dos the tile names. */
        public List<TodoRow> getTop() {
            return open.subList(0, Math.min(MAX_TODOS, open.size()));
        }

        /** How many open to-dos the tile does not name. */
        public int getMore() {
            return open.size() - getTop().size();
        }

        public int getOpenCount() {
            return open.size();
        }

        /** The share done, 0 to 100, rounded down so the bar is full only when everything is done. */
        public int getPercentDone() {
            return total == 0 ? 100 : done * 100 / total;
        }
    }

    /** One open to-do. {@code office} marks one only the trip's staff can move. */
    @Value
    public static class TodoRow {
        String description;
        Status.Priority priority;
        boolean inProgress;
        boolean office;

        /**
         * The priority chip's severity, the To-dos page's own for each priority (TodoCommands
         * priorityToTagSeverity), so a to-do wears the same color on both pages; blank for a normal one, which
         * gets no chip here.
         */
        public String getTone() {
            return switch (priority == null ? Status.Priority.NORMAL : priority) {
                case CRITICAL -> "danger";
                case HIGH -> "warning";
                case LOW -> "info";
                case OPTIONAL -> "success";
                default -> "";
            };
        }
    }

    /** The travelers who owe on a trip's books, and the amount in cents. */
    @Value
    public static class Owing {
        int travelers;
        long cents;

        public double getAmount() {
            return cents / 100d;
        }
    }

    /**
     * One of the trip's staff. {@code first} marks the first of a role, where the page writes the role's name;
     * {@code onRoster} says whether the People page lists them, so whether their contact details are shown.
     */
    @Value
    public static class Staff {
        Person.Id id;
        String roleKey;
        boolean first;
        boolean onRoster;
    }

    /** One traveler of the viewer's circle. {@code balance} is null when the ledger shows no card for them. */
    @Value
    public static class FamilyRow {
        Person.Id id;
        boolean shown;
        Todos todos;
        TripGroup balance;
    }
}
