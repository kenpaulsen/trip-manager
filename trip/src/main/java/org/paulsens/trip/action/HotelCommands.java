package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import java.io.IOException;
import java.io.Serial;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.HotelViews.HotelOptionRow;
import org.paulsens.trip.action.HotelViews.HotelStayRow;
import org.paulsens.trip.action.HotelViews.HotelTripChoice;
import org.paulsens.trip.action.HotelViews.HotelTripRow;
import org.paulsens.trip.action.HotelViews.HotelTripsTab;
import org.paulsens.trip.action.LodgingViews.BlockForm;
import org.paulsens.trip.action.LodgingViews.BlockRow;
import org.paulsens.trip.action.LodgingViews.DayCell;
import org.paulsens.trip.action.LodgingViews.DayDetail;
import org.paulsens.trip.action.LodgingViews.DayRoom;
import org.paulsens.trip.action.LodgingViews.DayStay;
import org.paulsens.trip.action.LodgingViews.HotelCalendar;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Accommodation;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.ReservationOffer;
import org.paulsens.trip.model.Room;
import org.paulsens.trip.model.RoomBlock;
import org.paulsens.trip.model.RoomType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.pay.LodgingPricing;
import org.paulsens.trip.pay.MoneyMath;
import org.primefaces.event.SelectEvent;
import org.primefaces.model.DefaultScheduleEvent;
import org.primefaces.model.DefaultScheduleModel;
import org.primefaces.model.LazyScheduleModel;
import org.primefaces.model.ScheduleEvent;
import org.primefaces.model.ScheduleModel;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.PageFeedback.info;
import static org.paulsens.trip.action.PageFeedback.refuse;

/**
 * The HOTEL's own view of itself, exposed to pages as {@code #{hotel}}: which nights its rooms are not
 * available to us ({@link RoomBlock}), and how full it is on any day across EVERY trip staying there.
 * Feature doc: {@code docs/lodging.md}, "The hotel's inventory".
 *
 * <p>Separate from {@link LodgingCommands} because the question is different. That bean answers "where do I
 * put this person on my trip"; this one answers "what does my hotel look like in September", which crosses
 * trips and organizations. Accommodations are the one GLOBAL entity, so this is the one place a read spans
 * the tenancy boundary. The calendar and its day detail carry counts and dates and never a guest's NAME; a trip
 * is named there to someone internal on it or to this hotel's operator ({@link LodgingAccessCommands#mayNameTrip}).
 * The Trips tab ({@link #tripRows}) goes further for the hotel's OPERATORS alone -- see {@link HotelViews}.
 *
 * <p>Gates come from {@link LodgingCommands}: {@code canEditAccommodation} to change a block or open the Trips
 * tab, {@code canOpenLodgingAdmin} to read the calendar at all.
 */
@Slf4j
@Named("hotel")
@ApplicationScoped
public class HotelCommands {
    /** A block may not take out more rooms than the hotel has; a runaway multi-select is a mistake. */
    static final int MAX_BLOCK_ROOMS = LodgingCommands.MAX_ROOMS;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MMM d", Locale.ROOT);
    private static final DateTimeFormatter MONTH_DAY_YEAR = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ROOT);
    /** Above this share of the rooms the day reads as "most"; at or above full it reads as full. */
    private static final double MOST = 0.8;
    /** How far back the Trips tab looks: a stay that ended over a year ago is history, not an operation. */
    static final int TRIPS_LOOKBACK_DAYS = 400;

    private final Supplier<Caller> callerSource;
    private final Supplier<LodgingCommands> lodgingSource;
    private final Supplier<AuditCommands> auditSource;
    private final LodgingAccessCommands access;

    public HotelCommands() {
        this(Caller::current);
    }

    /** Test seam (the {@link LodgingCommands} pattern): {@code Caller.current()} needs a FacesContext. */
    public HotelCommands(final Supplier<Caller> callerSource) {
        this(callerSource, () -> new LodgingCommands(callerSource), AuditCommands::new);
    }

    HotelCommands(final Supplier<Caller> callerSource, final Supplier<LodgingCommands> lodgingSource,
            final Supplier<AuditCommands> auditSource) {
        this.callerSource = callerSource;
        this.lodgingSource = lodgingSource;
        this.auditSource = auditSource;
        this.access = new LodgingAccessCommands(callerSource);
    }

    // ================================================================== blocks

    /** The hotel's blocks, soonest first; past ones stay, faded, so a mistake remains findable. */
    public List<BlockRow> blockRows(final String accId) {
        final List<BlockRow> rows = new ArrayList<>();
        final Accommodation acc = accommodation(accId);
        if (acc == null || !canRead(accId)) {
            return rows;
        }
        final LodgingCommands lodging = lodgingSource.get();
        for (final RoomBlock block : sortedBlocks(acc)) {
            rows.add(lodging.blockRow(acc, block));
        }
        return rows;
    }

    /** The dialog's form for an existing block, or a blank one for a new block. Never null. */
    public BlockForm blockFormFor(final String accId, final String blockId) {
        final BlockForm form = new BlockForm();
        final RoomBlock block = findBlock(accId, blockId);
        if (block != null) {
            form.setId(block.getId().getValue());
            form.setRoomIds(block.getRoomIds());
            form.setRange(datesOf(block.getStart(), block.getEnd()));
            form.setReason(block.getReason());
        }
        return form;
    }

    /** A new block already aimed at one room -- the board's room dialog, where the room is the context. */
    public BlockForm quickBlockFormFor(final String accId, final String roomId) {
        final BlockForm form = new BlockForm();
        if (roomId != null && !roomId.isBlank()) {
            form.setRoomIds(List.of(roomId));
        }
        return form;
    }

    /** A new block already aimed at one night -- the calendar, where the day is the context. */
    public BlockForm blockFormOn(final String accId, final LocalDate date) {
        final BlockForm form = new BlockForm();
        if (date != null) {
            form.setRange(List.of(date, date.plusDays(1)));
        }
        return form;
    }

    /**
     * Creates or edits a block. Refuses a block with no rooms or no nights: an empty one would look applied
     * and hold nothing.
     */
    public boolean saveBlock(final String accId, final BlockForm form) {
        if (!canEdit(accId)) {
            return refuse(Text.get("feedback.hotelCommands.notAllowed"));
        }
        final Accommodation acc = accommodation(accId);
        if (acc == null || form == null) {
            return refuse(Text.get("feedback.hotelCommands.accommodationGone"));
        }
        final String problem = blockProblem(acc, form);
        if (problem != null) {
            return refuse(problem);
        }
        final RoomBlock block = findBlock(accId, form.getId());
        final RoomBlock saving = (block == null)
                ? RoomBlock.builder().accommodationId(acc.getId()).createdBy(caller().personId())
                        .created(LocalDateTime.now()).build()
                : block;
        saving.setRoomIds(form.getRoomIds());
        saving.setStart(form.start());
        saving.setEnd(form.end());
        saving.setReason(form.getReason());
        if (!store(saving)) {
            return false;
        }
        final String what = (block == null ? "Blocked rooms " : "Changed the block on rooms ")
                + roomLabels(acc, saving) + ": " + RoomAvailability.describe(saving);
        audit(acc, what);
        final String nights = RoomAvailability.nights(saving);
        info(block == null ? Text.get("feedback.hotelCommands.blocked", roomLabels(acc, saving), nights)
                : Text.get("feedback.hotelCommands.blockUpdated", roomLabels(acc, saving), nights));
        return true;
    }

    /** Frees the rooms a block was holding. The rooms themselves are untouched. */
    public boolean deleteBlock(final String accId, final String blockId) {
        if (!canEdit(accId)) {
            return refuse(Text.get("feedback.hotelCommands.notAllowed"));
        }
        final Accommodation acc = accommodation(accId);
        final RoomBlock block = findBlock(accId, blockId);
        if (acc == null || block == null) {
            return refuse(Text.get("feedback.hotelCommands.blockGone"));
        }
        if (!Boolean.TRUE.equals(DAO.getInstance().deleteRoomBlock(acc.getId(), block.getId()))) {
            return refuse(Text.get("feedback.hotelCommands.blockNotRemoved"));
        }
        audit(acc, "Removed the block on rooms " + roomLabels(acc, block) + ": "
                + RoomAvailability.describe(block));
        info(Text.get("feedback.hotelCommands.roomsAvailableAgain", roomLabels(acc, block),
                RoomAvailability.nights(block)));
        return true;
    }

    private String blockProblem(final Accommodation acc, final BlockForm form) {
        if (form.getRoomIds().isEmpty()) {
            return Text.get("feedback.hotelCommands.chooseRoom");
        }
        if (form.getRoomIds().size() > MAX_BLOCK_ROOMS) {
            return Text.get("feedback.hotelCommands.tooManyRooms", MAX_BLOCK_ROOMS);
        }
        for (final String roomId : form.getRoomIds()) {
            if (acc.room(roomId) == null) {
                return Text.get("feedback.hotelCommands.roomNotThere", acc.getName());
            }
        }
        if (form.start() == null || form.end() == null || !form.end().isAfter(form.start())) {
            return Text.get("feedback.hotelCommands.pickNights");
        }
        return null;
    }

    private boolean store(final RoomBlock block) {
        try {
            return Boolean.TRUE.equals(DAO.getInstance().saveRoomBlock(block))
                    || refuse(Text.get("feedback.hotelCommands.blockNotSaved"));
        } catch (final ConditionalCheckFailedException ex) {
            return refuse(Text.get("feedback.shared.savedBySomeoneElse"));
        } catch (final IOException ex) {
            log.error("Unable to save room block {}", block.getId(), ex);
            return refuse(Text.get("feedback.hotelCommands.blockNotSaved"));
        }
    }

    // ================================================================== the availability calendar

    /**
     * How full the hotel is on every day of {@code month}, over every trip staying there. One index query
     * plus the hotel's blocks; nothing is stored, so the page may build it per render.
     *
     * @param month ISO {@code yyyy-MM}; blank or unparseable reads as the current month.
     */
    public HotelCalendar calendar(final String accId, final String month) {
        final HotelCalendar calendar = new HotelCalendar();
        final YearMonth when = monthOf(month);
        calendar.setMonth(when.format(MONTH));
        final Accommodation acc = accommodation(accId);
        if (acc == null || !canRead(accId)) {
            return calendar;
        }
        calendar.setAccommodationId(acc.getId().getValue());
        calendar.setAccommodationName(acc.getName());
        calendar.setRoomsTotal(acc.getRooms().size());
        final LocalDate first = when.atDay(1);
        final LocalDate afterLast = when.plusMonths(1).atDay(1);
        final List<Reservation> stays = staysOver(acc, first.atStartOfDay());
        final List<RoomBlock> blocks = blocks(acc);
        for (LocalDate night = first; night.isBefore(afterLast); night = night.plusDays(1)) {
            calendar.getDays().add(cellFor(acc, night, stays, blocks));
        }
        return calendar;
    }

    /** One day of the hotel: who holds each room, and what is booked into it. */
    public DayDetail dayDetail(final String accId, final LocalDate date) {
        final DayDetail detail = new DayDetail();
        final Accommodation acc = accommodation(accId);
        if (acc == null || date == null || !canRead(accId)) {
            return detail;
        }
        detail.setDate(date);
        final List<Reservation> stays = staysOver(acc, date.atStartOfDay());
        final List<RoomBlock> blocks = blocks(acc);
        detail.setCell(cellFor(acc, date, stays, blocks));
        for (final Room room : LodgingCommands.sortedRooms(acc)) {
            detail.getRooms().add(dayRoom(acc, room, date, stays, blocks));
        }
        return detail;
    }

    private DayRoom dayRoom(final Accommodation acc, final Room room, final LocalDate night,
            final List<Reservation> stays, final List<RoomBlock> blocks) {
        final DayRoom row = new DayRoom();
        row.setRoomId(room.getId());
        row.setRoomNumber(room.getRoomNumber());
        row.setFloor(room.getFloor());
        final RoomType type = acc.roomType(room.getRoomTypeId());
        row.setTypeName(type == null ? "" : type.getName());
        for (final RoomBlock block : blocks) {
            if (block.covers(room.getId(), night)) {
                row.setBlocked(true);
                row.setBlockReason(block.getReason());
            }
        }
        for (final Reservation res : stays) {
            if (res.isActive() && room.getId().equals(res.getRoomId()) && sleepsOn(res, night)) {
                row.getStays().add(stayOf(res));
            }
        }
        return row;
    }

    /**
     * What the calendar may be told about one trip's stay: whose trip, how many, when. Never who. The trip is
     * named to someone internal on it or to this hotel's operator; anyone else reads "another organization's
     * trip" (the Trips tab, operators only, is where the guests are named).
     */
    private DayStay stayOf(final Reservation res) {
        final Trip trip = DAO.getInstance().getTrip(res.getTripId(), Cached.YES).orElse(null);
        final boolean mine = trip != null && access.mayNameTrip(trip.getId(), LodgingCommands.idValue(res
                .getAccommodationId()));
        return new DayStay(label(trip, mine), orgName(trip, mine), res.getOccupants().size(), res.getStart(),
                res.getEnd());
    }

    private static String label(final Trip trip, final boolean mine) {
        if (trip == null) {
            return Text.get("feedback.hotelCommands.tripGone");
        }
        return mine ? trip.getTitle() : Text.get("feedback.hotelCommands.otherOrgTrip");
    }

    private String orgName(final Trip trip, final boolean mine) {
        if (trip == null || !mine || trip.getOrgId() == null) {
            return null;
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(trip.getOrgId()), Cached.YES)
                .map(Organization::getName).orElse(null);
    }

    private DayCell cellFor(final Accommodation acc, final LocalDate night, final List<Reservation> stays,
            final List<RoomBlock> blocks) {
        final Set<String> occupiedRooms = new LinkedHashSet<>();
        final Set<Person.Id> people = new LinkedHashSet<>();
        int unplaced = 0;
        for (final Reservation res : stays) {
            if (!res.isActive() || !sleepsOn(res, night)) {
                continue;
            }
            people.addAll(res.getOccupants());
            if (res.getRoomId() == null) {
                unplaced += res.getOccupants().size();
            } else {
                occupiedRooms.add(res.getRoomId());
            }
        }
        final Set<String> blockedRooms = new LinkedHashSet<>();
        for (final RoomBlock block : blocks) {
            for (final String roomId : block.getRoomIds()) {
                if (block.covers(roomId, night) && acc.room(roomId) != null) {
                    blockedRooms.add(roomId);
                }
            }
        }
        int conflicts = 0;
        for (final String roomId : blockedRooms) {
            if (occupiedRooms.contains(roomId)) {
                conflicts++;
            }
        }
        final int total = acc.getRooms().size();
        return new DayCell(night, occupiedRooms.size(), total, blockedRooms.size(), people.size(), unplaced,
                conflicts, load(occupiedRooms.size() + blockedRooms.size(), total));
    }

    /** The CSS band; the pill always carries the numbers too, so the colour never stands alone. */
    static String load(final int taken, final int total) {
        if (total <= 0 || taken == 0) {
            return "cal-free";
        }
        if (taken >= total) {
            return "cal-full";
        }
        return (taken >= total * MOST) ? "cal-most" : "cal-some";
    }

    /**
     * The calendar as PrimeFaces renders it: an all-day summary pill per day that has anybody or anything on
     * it, plus one pill per block spanning its nights.
     *
     * <p>LAZY, and the laziness is the point rather than an optimization. The schedule fetches its events in
     * its own request, carrying the range it is about to draw, and paging the view is a client-side move the
     * server is never told about in a way it can trust: the {@code viewChange} event hands over the VIEW's
     * name, not a date. Loading what the calendar asks for is therefore the only way the month a user pages
     * to has anything in it, and it drops the stored month from the data path entirely.
     */
    public ScheduleModel schedule(final String accId) {
        return new HotelSchedule(this, accId);
    }

    /** Fills {@link #schedule}'s model with whatever range the calendar is about to draw. */
    private static final class HotelSchedule extends LazyScheduleModel {
        @Serial
        private static final long serialVersionUID = 1L;
        private final transient HotelCommands hotel;
        private final String accId;

        private HotelSchedule(final HotelCommands hotel, final String accId) {
            this.hotel = hotel;
            this.accId = accId;
        }

        @Override
        public void loadEvents(final LocalDateTime start, final LocalDateTime end) {
            hotel.fill(this, accId, start.toLocalDate(), end.toLocalDate());
        }
    }

    /**
     * The pills for every night in {@code [from, to)}: one summary per day anybody is here, one per block.
     * The grid a month view draws spills into the months either side, which is why this works in days.
     */
    void fill(final DefaultScheduleModel model, final String accId, final LocalDate from, final LocalDate to) {
        final Accommodation acc = accommodation(accId);
        if (acc == null || !canRead(accId)) {
            return;
        }
        final List<Reservation> stays = staysOver(acc, from.atStartOfDay());
        final List<RoomBlock> blocks = blocks(acc);
        for (LocalDate night = from; night.isBefore(to); night = night.plusDays(1)) {
            final DayCell day = cellFor(acc, night, stays, blocks);
            if (day.getPeople() > 0 || day.getRoomsOccupied() > 0) {
                model.addEvent(summaryEvent(day));
            }
        }
        for (final RoomBlock block : sortedBlocks(acc)) {
            // A block reaching past the drawn range still gets ONE pill, spanning its own nights.
            if (block.overlapsNights(from, to) && model.getEvent("block-" + block.getId().getValue()) == null) {
                model.addEvent(blockEvent(acc, block));
            }
        }
    }

    private static ScheduleEvent<String> summaryEvent(final DayCell day) {
        return DefaultScheduleEvent.<String>builder()
                .id("day-" + day.getDate())
                .title(day.getSummary())
                .startDate(day.getDate().atStartOfDay())
                .endDate(day.getDate().plusDays(1).atStartOfDay())
                .allDay(true)
                .editable(false)
                .draggable(false)
                .resizable(false)
                .styleClass("cal-day " + day.getLoad() + (day.getConflicts() > 0 ? " cal-conflict" : ""))
                .data(day.getDate().toString())
                .build();
    }

    private ScheduleEvent<String> blockEvent(final Accommodation acc, final RoomBlock block) {
        final String reason = (block.getReason() == null || block.getReason().isBlank())
                ? Text.get("feedback.hotelCommands.blockNotAvailable") : block.getReason();
        return DefaultScheduleEvent.<String>builder()
                .id("block-" + block.getId().getValue())
                .title("⊘ " + roomLabels(acc, block) + ": " + reason)
                .startDate(block.getStart().atStartOfDay())
                .endDate(block.getEnd().atStartOfDay())
                .allDay(true)
                .editable(false)
                .draggable(false)
                .resizable(false)
                .styleClass("cal-block")
                .data(block.getId().getValue())
                .build();
    }

    // ================================================================== the Trips tab (operators)

    /**
     * Every trip with an ACTIVE stay at this hotel over the last {@link #TRIPS_LOOKBACK_DAYS} days, newest
     * first, each with its stays -- dates, room, the GUESTS' names and what the hotel is paid -- and, for the
     * trip's own lodging admins only, its lodging options here. For the hotel's operators
     * ({@code canEditAccommodation}) alone; everyone else gets an empty list.
     *
     * <p>This is the deliberate tenancy extension the owner decided on 2026-10-25: an operator may see trip
     * titles, dates and guest names at THEIR hotel across organizations, never a price or a bill. The trips
     * are discovered two ways: through the by-accommodation index of reservations (the stays), and through the
     * hotel's own {@code tripIds} (every trip that saved an OPTION here, {@link HotelUsage}), so a trip nobody
     * has booked yet is listed with an empty stays table. A recorded trip whose options here are gone is
     * skipped. The page reads {@link #tripsTab} instead, which builds ONE trip's row.
     */
    public List<HotelTripRow> tripRows(final String accId) {
        final List<HotelTripRow> rows = new ArrayList<>();
        final Accommodation acc = accommodation(accId);
        if (acc == null || !canEdit(accId)) {
            return rows;
        }
        for (final TripStays found : tripsAt(acc)) {
            rows.add(tripRow(acc, found.trip(), found.stays()));
        }
        return rows;
    }

    /**
     * The Trips tab: every trip of {@link #tripRows} as a picker entry, newest first, and the row of ONE of
     * them -- {@code requestedTripId} when it is among them, else the newest (owner decision 2026-10-26: a
     * hotel with many trips listed them all on one page). Only the shown trip's row is built.
     */
    public HotelTripsTab tripsTab(final String accId, final String requestedTripId) {
        final HotelTripsTab tab = new HotelTripsTab();
        final Accommodation acc = accommodation(accId);
        if (acc == null || !canEdit(accId)) {
            return tab;
        }
        final List<TripStays> trips = tripsAt(acc);
        TripStays shown = trips.isEmpty() ? null : trips.get(0);
        for (final TripStays found : trips) {
            final Trip trip = found.trip();
            tab.getChoices().add(new HotelTripChoice(trip.getId(), trip.getTitle() + " -- "
                    + dateSpan(dateOf(trip.getStartDate()), dateOf(trip.getEndDate()))));
            if (trip.getId().equals(requestedTripId)) {
                shown = found;
            }
        }
        if (shown != null) {
            tab.setSelectedTripId(shown.trip().getId());
            tab.setRow(tripRow(acc, shown.trip(), shown.stays()));
        }
        return tab;
    }

    /** One trip at the hotel and its active stays there. */
    private record TripStays(Trip trip, List<Reservation> stays) {
    }

    /** The trips at the hotel (see {@link #tripRows}), newest start first, a trip with no dates last. */
    private List<TripStays> tripsAt(final Accommodation acc) {
        final LocalDateTime since = LocalDate.now().minusDays(TRIPS_LOOKBACK_DAYS).atStartOfDay();
        final Map<String, List<Reservation>> byTrip = new LinkedHashMap<>();
        for (final Reservation res : staysOver(acc, since)) {
            if (res.isActive() && res.getTripId() != null) {
                byTrip.computeIfAbsent(res.getTripId(), k -> new ArrayList<>()).add(res);
            }
        }
        for (final String tripId : acc.getTripIds()) {
            if (!byTrip.containsKey(tripId) && hasOptionAt(acc, tripId)) {
                byTrip.put(tripId, new ArrayList<>());
            }
        }
        final List<TripStays> trips = new ArrayList<>();
        for (final Map.Entry<String, List<Reservation>> entry : byTrip.entrySet()) {
            final Trip trip = DAO.getInstance().getTrip(entry.getKey(), Cached.YES).orElse(null);
            if (trip != null) {
                trips.add(new TripStays(trip, entry.getValue()));
            }
        }
        trips.sort(Comparator.comparing((TripStays found) -> found.trip().getStartDate(),
                Comparator.nullsLast(Comparator.reverseOrder())));
        return trips;
    }

    private static boolean hasOptionAt(final Accommodation acc, final String tripId) {
        for (final ReservationOffer offer : DAO.getInstance().getReservationOffers(tripId, Cached.YES)) {
            if (acc.getId().equals(offer.getAccommodationId())) {
                return true;
            }
        }
        return false;
    }

    private HotelTripRow tripRow(final Accommodation acc, final Trip trip, final List<Reservation> stays) {
        final HotelTripRow row = new HotelTripRow();
        final LodgingCommands lodging = lodgingSource.get();
        row.setTripId(trip.getId());
        row.setTitle(trip.getTitle());
        row.setOrgName(orgName(trip, true));
        row.setStart(dateOf(trip.getStartDate()));
        row.setEnd(dateOf(trip.getEndDate()));
        row.setDates(dateSpan(row.getStart(), row.getEnd()));
        row.setBoardUrl("/trip/lodging.jsf?trip=" + trip.getId() + "&acc=" + acc.getId().getValue());
        // The acc rides along so the invoice's back button returns to THIS hotel's Trips tab.
        row.setInvoiceUrl("/admin/reports/roomInvoice.jsf?trip=" + trip.getId() + "&acc=" + acc.getId().getValue());
        // The operator's view of the invoice: this hotel alone, whoever is reading the tab.
        row.setInvoiceReady(reports().invoiceReady(trip.getId(),
                new LodgingAccess(trip.getId(), false, Set.of(acc.getId().getValue()), Set.of())));
        row.setInternal(lodging.canManageTripLodging(trip.getId()));
        final Map<ReservationOffer.Id, ReservationOffer> offers = new LinkedHashMap<>();
        for (final ReservationOffer offer : DAO.getInstance().getReservationOffers(trip.getId(), Cached.YES)) {
            offers.put(offer.getId(), offer);
            if (row.isInternal() && acc.getId().equals(offer.getAccommodationId())) {
                row.getOptions().add(optionRow(acc, offer));
            }
        }
        // Read once for the whole trip: each stay's PER_ROOM share depends on who else is in its room.
        final List<Reservation> tripStays = DAO.getInstance().getReservations(trip.getId(), Cached.YES);
        stays.sort(Comparator.comparing(Reservation::getStart, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing((Reservation res) -> guestsOf(lodging, res)));
        for (final Reservation res : stays) {
            row.getStays().add(stayRow(lodging, acc, res, offers.get(res.getOfferId()), tripStays));
        }
        return row;
    }

    /** The option as the operator reads it: its COST ("not set" when unstated), never its participant price. */
    private static HotelOptionRow optionRow(final Accommodation acc, final ReservationOffer offer) {
        final LocalDateTime from = (offer.getValidFrom() != null) ? offer.getValidFrom() : offer.getDefaultStart();
        final LocalDateTime to = (offer.getValidUntil() != null) ? offer.getValidUntil() : offer.getDefaultEnd();
        return new HotelOptionRow(offer.getId().getValue(), offer.getName(),
                LodgingCommands.roomTypeNames(acc, offer), dateSpan(dateOf(from), dateOf(to)),
                OfferSchedules.operatorCostLabel(offer), OfferSchedules.extraLines(offer.getCostExtras()));
    }

    private static HotelStayRow stayRow(final LodgingCommands lodging, final Accommodation acc,
            final Reservation res, final ReservationOffer offer, final List<Reservation> tripStays) {
        final String label = (res.getRoomId() == null) ? null : acc.roomLabel(res.getRoomId());
        final HotelStayRow row = new HotelStayRow(res.getId().getValue(), guestsOf(lodging, res),
                dateSpan(dateOf(res.getStart()), dateOf(res.getEnd())), res.nights(),
                label == null ? Text.get("feedback.hotelCommands.roomNotAssigned")
                        : Text.get("common.roomNumbered", label),
                        LodgingConcessions.label(res.getCostConcession()),
                offer == null ? "?" : offer.getName(), OfferSchedules.COST_NOT_SET, null);
        if (offer == null || offer.getCost() == null) {
            return row;
        }
        final List<Reservation> onRoom = new ArrayList<>();
        for (final Reservation other : tripStays) {
            if (other.isActive() && res.getRoomId() != null && res.getRoomId().equals(other.getRoomId())) {
                onRoom.add(other);
            }
        }
        long net = 0L;
        long gross = 0L;
        for (final LodgingPricing.Line line : LodgingPricing.cost(res, offer, acc, onRoom, lodging.nameResolver())) {
            net += line.amountCents();
            gross += line.grossCents();
        }
        row.setRoomPrice(MoneyMath.formatCents(net));
        if (res.getCostConcession() != null) {
            row.setRoomPriceBefore(MoneyMath.formatCents(gross));
        }
        return row;
    }

    private ReportCommands reports() {
        return new ReportCommands(() -> new TripCommands(() -> new OrgCommands(callerSource)), lodgingSource);
    }

    private static String guestsOf(final LodgingCommands lodging, final Reservation res) {
        final List<String> names = new ArrayList<>();
        for (final Person.Id person : res.getOccupants()) {
            names.add(lodging.displayName(person));
        }
        return String.join(", ", names);
    }

    private static LocalDate dateOf(final LocalDateTime when) {
        return (when == null) ? null : when.toLocalDate();
    }

    /**
     * "Sep 21 - Oct 1, 2026", or "Dec 30, 2026 - Jan 2, 2027" across a year end; one date when only one is set.
     * Another language gets its own range shape ("21 sept – 1 oct 2026").
     */
    static String dateSpan(final LocalDate from, final LocalDate to) {
        if (from == null && to == null) {
            return "";
        }
        final Locale reader = RequestContext.currentLocale();
        if (from == null || to == null) {
            return Formats.format(from == null ? to : from, "yMMMd", reader);
        }
        if (!Formats.isEnglish(reader)) {
            return Formats.dateRange(from, to, "yMMMd", reader);
        }
        final String first = (from.getYear() == to.getYear()) ? from.format(MONTH_DAY) : from.format(MONTH_DAY_YEAR);
        return first + " - " + to.format(MONTH_DAY_YEAR);
    }

    // ---------------------------------------------------------------- the calendar's ajax events
    // A SelectEvent carries its payload as an object, which a JSFT command script cannot read, so these
    // three listeners put the scalar the dialogs need into the view (the ChatCommands precedent).

    /** Clicking an empty day: open that day's breakdown. */
    public void onDateSelect(final SelectEvent<LocalDateTime> event) {
        onDateSelect(event, HotelCommands::putInView);
    }

    // The sink is a seam: a test has no FacesContext to hold a view map, and what this promises is WHICH
    // scalar lands under which key, not how the view stores it.

    void onDateSelect(final SelectEvent<LocalDateTime> event, final BiConsumer<String, Object> view) {
        final LocalDateTime when = event.getObject();
        view.accept("calDay", when == null ? null : when.toLocalDate());
        view.accept("calBlockId", null);
    }

    /** The month the calendar OPENS on, as the scalar the view holds; blank or unparseable reads as now. */
    public String monthOrNow(final String month) {
        return monthOf(month).format(MONTH);
    }

    /**
     * The first day of the month shown, for the calendar's {@code initialDate}. A {@code LocalDate}, not the
     * {@code yyyy-MM} scalar the view holds: the schedule renderer casts that attribute to a LocalDate, and
     * a String there throws MID-RENDER, which arrives as a page that never finishes loading.
     */
    public LocalDate monthStart(final String month) {
        return monthOf(month).atDay(1);
    }

    // ================================================================== plumbing

    private static YearMonth monthOf(final String month) {
        if (month == null || month.isBlank()) {
            return YearMonth.now();
        }
        try {
            return YearMonth.parse(month.trim(), MONTH);
        } catch (final DateTimeParseException ex) {
            return YearMonth.now();
        }
    }

    /** Whether the reservation covers the night of {@code night} ({@code [start, end)} on dates). */
    private static boolean sleepsOn(final Reservation res, final LocalDate night) {
        return !LodgingPricing.nightsOf(res.getStart(), res.getEnd()).isEmpty()
                && !night.isBefore(res.getStart().toLocalDate()) && night.isBefore(res.getEnd().toLocalDate());
    }

    private List<Reservation> staysOver(final Accommodation acc, final LocalDateTime from) {
        return lodgingSource.get().atHotel(acc.getId(), from);
    }

    private List<RoomBlock> blocks(final Accommodation acc) {
        return DAO.getInstance().getRoomBlocks(acc.getId(), Cached.NO);
    }

    private List<RoomBlock> sortedBlocks(final Accommodation acc) {
        final List<RoomBlock> blocks = new ArrayList<>(blocks(acc));
        blocks.sort(HotelCommands::byStartUndatedLast);
        return blocks;
    }

    private static int byStartUndatedLast(final RoomBlock a, final RoomBlock b) {
        if (a.getStart() == null || b.getStart() == null) {
            return (a.getStart() == null) ? 1 : -1;
        }
        return a.getStart().compareTo(b.getStart());
    }

    private RoomBlock findBlock(final String accId, final String blockId) {
        final Accommodation acc = accommodation(accId);
        if (acc == null || blockId == null || blockId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getRoomBlock(acc.getId(), RoomBlock.Id.from(blockId), Cached.NO).orElse(null);
    }

    private String roomLabels(final Accommodation acc, final RoomBlock block) {
        final List<String> labels = new ArrayList<>();
        for (final String roomId : block.getRoomIds()) {
            final String label = acc.roomLabel(roomId);
            labels.add(label == null ? roomId : label);
        }
        return String.join(", ", labels);
    }

    /** The room picker for the block dialog: every room, number first. */
    public Map<String, String> roomChoices(final String accId) {
        final Map<String, String> choices = new LinkedHashMap<>();
        final Accommodation acc = accommodation(accId);
        if (acc == null) {
            return choices;
        }
        for (final Room room : LodgingCommands.sortedRooms(acc)) {
            final RoomType type = acc.roomType(room.getRoomTypeId());
            choices.put(room.getId(), room.getRoomNumber() + (type == null ? "" : " (" + type.getName() + ")"));
        }
        return choices;
    }

    private static List<LocalDate> datesOf(final LocalDate start, final LocalDate end) {
        return (start == null || end == null) ? List.of() : List.of(start, end);
    }

    private Accommodation accommodation(final String accId) {
        if (accId == null || accId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getAccommodation(Accommodation.Id.from(accId.trim()), Cached.NO).orElse(null);
    }

    /** May change this hotel's availability: the same people who may edit its rooms. */
    public boolean canEdit(final String accId) {
        return lodgingSource.get().canEditAccommodation(accId);
    }

    /** May see the hotel's occupancy: its own managers, and the lodging admins who book into it. */
    public boolean canRead(final String accId) {
        return canEdit(accId) || lodgingSource.get().canOpenLodgingAdmin();
    }

    private void audit(final Accommodation acc, final String what) {
        auditSource.get().lodging(AuditEventBuilder.TARGET_ACCOMMODATION, acc.getId().getValue(), null,
                what + " at '" + acc.getName() + "'", caller().auditActor());
    }

    private Caller caller() {
        return callerSource.get();
    }

    private static void putInView(final String key, final Object value) {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx != null && ctx.getViewRoot() != null) {
            ctx.getViewRoot().getViewMap().put(key, value);
        }
    }

    private static String nullSafe(final String value) {
        return (value == null) ? "" : value;
    }
}
