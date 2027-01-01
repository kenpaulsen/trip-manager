package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.faces.event.PhaseId;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.ContentRenderer;
import org.paulsens.trip.content.PageHtml;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Airport;
import org.paulsens.trip.model.BindingType;
import org.paulsens.trip.model.CompositeKey;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.OptionChoice;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.SharedSiteRegisterTarget;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.model.TripPageOptions;
import org.paulsens.trip.site.ListingScope;
import org.paulsens.trip.site.PartnerPicks;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.PersonNames;
import org.paulsens.trip.util.RichText;
import org.paulsens.trip.util.Util;

import static java.time.temporal.ChronoUnit.DAYS;

@Slf4j
@Named("trip")
@ApplicationScoped
public class TripCommands {
    private static final long TIMEOUT = 5_000L;
    /** Cap for the admin/joinable trip-resolution fallbacks (a user's own trips come from the reverse index). */
    private static final int RECENT_TRIP_LIMIT = 100;
    /**
     * Shown (as a growl) on the profile page when a trip asked for by id could not be opened; see noTripUrl. The
     * English of feedback.tripCommands.noTripAccess: the link carries the bundle's text, and this stays as the
     * name a test compares its English against.
     */
    public static final String NO_TRIP_ACCESS_MESSAGE = "That trip is not available to you.";
    /**
     * A "Trip Listings" section's language value meaning "every language". Deliberately not a {@link Language}
     * constant: that enum is what a TRIP is conducted in, and no trip is conducted in "any".
     */
    public static final String ANY_LANGUAGE = "Any";

    /**
     * A Trip Listings section's "Conferences" property: {@code true} lists the site's public conferences beside
     * its other trips. Blank (every section before 2026-12) leaves them out, as the listing always has. A trip
     * partner's conference is never listed, whatever this says ({@code docs/org-admin.md}, "Trip partners").
     */
    public static final String LISTING_CONFERENCES = "conferences";
    /** How long a finished pilgrimage stays on the public landing page (user-set product rule). */
    private static final int PUBLIC_PAST_DAYS = 7;

    /**
     * Trips newest first, one with no start date LAST (as {@code TripDAO.TRIP_ORDER} puts it): a stored trip
     * may lack a start date, and a bare {@code comparing(Trip::getStartDate)} threw on the first such row.
     */
    static final Comparator<Trip> NEWEST_FIRST = Comparator
            .comparing(Trip::getStartDate, Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder()))
            .reversed();

    /** How a refused event's start is spelled back to the manager; English keeps "Oct 13, 2026 6:55 PM". */
    private static final String EVENT_WHEN = "yMMMdjm";
    private static final String EVENT_WHEN_ENGLISH = "MMM d, yyyy h:mm a";

    @Inject
    private BindingCommands bind;

    private final Supplier<OrgCommands> orgSource;
    /** Who is asking, for the trip pickers' tenancy rule ({@link #getRecentTripsFor}). */
    private final Supplier<Caller> callerSource;
    /** Writes a moved trip's ledger rows ({@link #restampLedger}). */
    private final LedgerRowWriter ledgerRows;
    /** Reads a moved trip's ledger rows; a save that moves nothing never asks it. */
    private final LedgerRowReader ledgerReads;
    /** Where a page's public trip list is memoized ({@link #renderingRequestMap}); null memoizes nothing. */
    private final Supplier<Map<String, Object>> requestMap;
    /** The per-request memo key of {@link #publicTripsAnywhere()}. */
    static final String PUBLIC_TRIPS_MEMO = "trip:publicTrips";

    public TripCommands() {
        this(() -> org.paulsens.trip.api.Beans.get(OrgCommands.class));
    }

    /** Test seam (the {@link TripDeleteCommands} pattern): {@code Beans.get} needs a CDI container. */
    TripCommands(final Supplier<OrgCommands> orgSource) {
        this(orgSource, Caller::current);
    }

    /** Test seam: the caller too ({@code Caller.current()} needs a FacesContext). */
    TripCommands(final Supplier<OrgCommands> orgSource, final Supplier<Caller> callerSource) {
        this(orgSource, callerSource, row -> DAO.getInstance().saveTransaction(row));
    }

    /** Test seam: the ledger row write too, so a test can fail ONE row of an organization move. */
    TripCommands(final Supplier<OrgCommands> orgSource, final Supplier<Caller> callerSource,
            final LedgerRowWriter ledgerRows) {
        this(orgSource, callerSource, ledgerRows, DAO_LEDGER_READS);
    }

    /** Test seam: the ledger reads too, so a test can count them on a save that moves nothing. */
    TripCommands(final Supplier<OrgCommands> orgSource, final Supplier<Caller> callerSource,
            final LedgerRowWriter ledgerRows, final LedgerRowReader ledgerReads) {
        this(orgSource, callerSource, ledgerRows, ledgerReads, TripCommands::renderingRequestMap);
    }

    /** Test seam: the request map the public trip list is memoized in, which a unit test has no Faces for. */
    TripCommands(final Supplier<OrgCommands> orgSource, final Supplier<Caller> callerSource,
            final LedgerRowWriter ledgerRows, final LedgerRowReader ledgerReads,
            final Supplier<Map<String, Object>> requestMap) {
        this.orgSource = orgSource;
        this.callerSource = callerSource;
        this.ledgerRows = ledgerRows;
        this.ledgerReads = ledgerReads;
        this.requestMap = requestMap;
    }

    /**
     * The Faces request map while the page RENDERS, else null. Only then: a postback evaluates the sidebar's lists
     * while it decodes too, before its action runs, and a list memoized there would hide that request's own trip
     * save (a registration's roster) from the page it renders.
     */
    private static Map<String, Object> renderingRequestMap() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        return (ctx == null || ctx.getCurrentPhaseId() != PhaseId.RENDER_RESPONSE) ? null
                : RequestMemo.facesRequestMap();
    }

    /** How {@link #saveTrip} reads the rows on a trip's books: the DAO, uncached, which a test wraps to count. */
    interface LedgerRowReader {
        /** The "{userId},{txId}" keys of the rows bound to the trip. */
        List<String> rowKeys(String tripId);

        /** One of those rows, or empty when its binding outlived it. */
        Optional<Transaction> row(String rowKey);
    }

    /** The production {@link LedgerRowReader}. */
    static final LedgerRowReader DAO_LEDGER_READS = new LedgerRowReader() {
        @Override
        public List<String> rowKeys(final String tripId) {
            return DAO.getInstance().getBindings(tripId, BindingType.TRIP, BindingType.TRANSACTION, Cached.NO);
        }

        @Override
        public Optional<Transaction> row(final String rowKey) {
            final CompositeKey key = CompositeKey.from(rowKey);
            return DAO.getInstance().getTransaction(Person.Id.from(key.getPartitionKey()), key.getSortKey(),
                    Cached.NO);
        }
    };

    /** How {@link #restampLedger} writes one row back: the DAO's save, which a test replaces. */
    @FunctionalInterface
    interface LedgerRowWriter {
        Boolean save(Transaction row) throws IOException;
    }

    public Trip createTrip() {
        return Trip.builder().build();
    }

    /**
     * A new (unsaved) trip belonging to the given org, or null when the caller may not create one there
     * ({@code OrgCommands.canCreateTripFor}: {@code addTrip@org}). This is the page-side gate for
     * trip creation -- the draft registry only ever receives a trip minted here, and draft tokens are
     * owner-bound, so Save cannot persist a trip an unauthorized user conjured. REST enforces separately.
     */
    public Trip createTripFor(final String orgId) {
        return createTripFor(orgId, null);
    }

    /**
     * {@link #createTripFor(String)} for a kind: {@code CONFERENCE} is gated by
     * {@code OrgCommands.canCreateConferenceFor} (docs/conference.md, "Access"), anything else by the trip gate.
     */
    public Trip createTripFor(final String orgId, final String kind) {
        if (!canCreate(orgId, kind)) {
            return null;
        }
        final Trip trip = Trip.builder().build();
        trip.setOrgId(orgId.trim());
        if (isConferenceKind(kind)) {
            trip.setKind(TripKind.CONFERENCE);
        }
        // "Show on homepage?" starts OFF: a half-written trip must never appear on the public landing
        // page because its creator missed a toggle (user decision 2026-08-24).
        trip.setOpenToPublic(false);
        stampCreationDefaults(trip);
        return trip;
    }

    /**
     * Defaults a NEW trip gets from its kind, on every create path (this page path and {@code POST /api/trips}).
     * Itinerary sharing starts on for a trip and off for a conference, whose attendees are mostly strangers
     * (docs/shared-itineraries.md). Stamped once at creation: a later kind change leaves the choice alone.
     */
    public static void stampCreationDefaults(final Trip trip) {
        trip.setItinerarySharing(!trip.isConference());
    }

    /**
     * The org's {@code limit} latest-ending trips, in display order (by start), for its Trips page. View-gated
     * like the page itself ({@link OrgSet.Need#VIEW_TRIPS}), and exact: read from the org's own index, so another
     * organization's trips can neither crowd it nor appear in it.
     */
    public List<Trip> getTripsForOrg(final String orgId, final int limit) {
        // Deliberately NOT site-gated: the org's own trips page is keyed and gated by the org, and a site
        // admin opens it from the shared host's Organizations page; the page links each trip to the host
        // that reaches it (SiteCommands.hostFor) rather than this list going empty there.
        return listed(() -> OrgSet.one(orgId, orgSource.get(), OrgSet.Need.VIEW_TRIPS),
                TripWindow.recent(limit));
    }

    /** Trip count for the org hub's card. Same gate as {@link #getTripsForOrg}. */
    public int getTripCountForOrg(final String orgId) {
        return getTripsForOrg(orgId, RECENT_TRIP_LIMIT).size();
    }

    /**
     * The trip-event types, for the event editor's Type menu.
     *
     * <p>Exposed here rather than read off a {@code TripEvent} instance because the list is a property of the
     * enum, not of any event. Reaching it through an event forces the menu to be populated from whatever event is
     * being edited, and anything that resolves the event at view-build time gets a null on the first open -- the
     * component tree is built during RESTORE_VIEW, before the action that selects the event has run. Binding the
     * menu straight to this accessor keeps it correct whenever it renders.</p>
     */
    public List<TripEvent.Type> getTripEventTypes() {
        return List.of(TripEvent.Type.values());
    }

    public boolean saveTrip(final Trip trip) {
        return saveTrip(trip, null);   // this bean's own caller, resolved only if the kind gate needs one
    }

    /** Whether any option travelers would see is missing its name (the question text). */
    static boolean hasUnnamedShownOption(final Trip trip) {
        for (final RegistrationOption option : trip.getRegOptions()) {
            if (Boolean.TRUE.equals(option.getShow())
                    && (option.getShortDesc() == null || option.getShortDesc().isBlank())) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@link #saveTrip(Trip)} judged by {@code org}'s caller: the REST edge passes one bound to ITS caller, since
     * this bean's own resolves from the JSF session a bearer request does not have. Null: this bean's own.
     */
    public boolean saveTrip(final Trip trip, final OrgCommands org) {
        RequestMemo.forget(requestMap.get(), PUBLIC_TRIPS_MEMO);
        if (!mayChangeKind(trip, org)) {
            PageFeedback.warn(Text.get("feedback.tripCommands.kindNotAllowed"));
            return false;
        }
        if (trip.getOrgId() == null || trip.getOrgId().isBlank()) {
            // Every trip belongs to an organization: its ledger rows, payments and pages take their tenancy from
            // it, and a row recorded on an org-less trip would belong to nobody (TransactionsCommands.ledgerTrip).
            PageFeedback.warn(Text.forKind(trip.getKind(), "feedback.tripCommands.noOrganization"));
            return false;
        }
        if (hasUnnamedShownOption(trip)) {
            // New options start blank and shown (the editor's hints stand in for the name), so a forgotten one
            // would otherwise reach the registration form as a question with no label.
            PageFeedback.warn(Text.get("feedback.tripCommands.unnamedOption"));
            return false;
        }
        // Typed HTML that pages write unescaped (medjugorje#158): every save path meets the allowlist here.
        trip.setDescription(PageHtml.cleanOrNull(trip.getDescription()));
        final List<String> pricing = trip.checkoutProblems();
        if (!pricing.isEmpty()) {
            // The Pricing fieldset's Done refuses these too, but closing the dialog with its X skips Done.
            PageFeedback.warn(Text.get("feedback.shared.notSaved"), String.join(" ", pricing));
            return false;
        }
        // ONE uncached pre-read of the stored row answers every comparison below: the links, the roster, "is this
        // a new trip" and the stored pictures (a cached row can trail a picture upload). A read that FAILED judges
        // no link and counts as an existing trip that keeps the pictures as sent; the save must survive it.
        final PreRead before = preRead(trip.getId());
        final Trip stored = before.stored();
        final List<String> links = before.readable() ? linkProblems(trip, stored) : List.of();
        if (!links.isEmpty()) {
            PageFeedback.warn(Text.get("feedback.tripCommands.notSavedBecause", String.join(" ", links)));
            return false;
        }
        keepStoredStylesheet(trip, stored);
        final List<String> page = new TripPageCommands().pageProblems(trip);
        if (!page.isEmpty()) {
            // Same for the Trip Page dialog (docs/conference.md, "Look and feel").
            PageFeedback.warn(Text.get("feedback.shared.notSaved"), String.join(" ", page));
            return false;
        }
        final boolean brandNew = before.readable() && stored == null;
        // The move is judged against the stored organization; with the pre-read failed, the cached copy stands in
        // for it. A failed read used to make every save a plain one: the trip saved under its new organization
        // with every ledger row left on the old one, no marker to finish the move, and no site-admin check.
        final Trip judged = before.readable() ? stored : cachedForMove(trip.getId());
        if (!before.readable() && judged == null && mayHaveLedgerRows(trip.getId())) {
            PageFeedback.warn(Text.forKind(trip.getKind(), "feedback.tripCommands.moveUnchecked"));
            return false;
        }
        if (!mayMoveBetweenOrgs(trip, judged, org)) {
            PageFeedback.warn(Text.forKind(trip.getKind(), "feedback.tripCommands.moveNeedsBothAdmins"));
            return false;
        }
        final LedgerMove ledgerMove = ledgerMoveOf(trip, judged, before.readable(), org);
        if (ledgerMove != null && ledgerMove.refused()) {
            PageFeedback.warn(Text.forKind(trip.getKind(), "feedback.tripCommands.ledgerMoveRefused"));
            return false;
        }
        // Last check before the write, so a refusal above never leaves anyone joined to an org the trip is not in;
        // a join or trip write that fails after it takes back the joins it made.
        final OrgCommands joiner = !changesOrg(trip, judged) ? null : (org == null) ? orgSource.get() : org;
        final TripMoveJoins.Result joins = (joiner == null)
                ? TripMoveJoins.Result.NONE : TripMoveJoins.joinRoster(trip, joiner);
        if (joins.failed() != null) {
            TripMoveJoins.undo(joiner, trip, joins.joined());
            PageFeedback.warn(Text.forKind(trip.getKind(), "feedback.tripCommands.moveJoinFailed",
                    displayName(joins.failed())));
            return false;
        }
        // The marker is this method's alone: a moving trip carries it into the trip write (so a re-stamp that
        // then fails, or never runs, is known to the next site administrator's save), every other save keeps
        // what the stored row has.
        trip.setLedgerMoveFrom(ledgerMove != null ? ledgerMove.marker() : pendingMoveOf(trip, stored,
                before.readable()));
        // Read the roster BEFORE the write, so anyone dropped in this edit can be taken off the chat too, and
        // anyone added back put back in. Done here rather than at each button because there are several ways on
        // and off a trip and they must all agree: a chat roster that disagrees with the trip's is wrong everywhere.
        final List<Person.Id> removed = peopleOnlyIn(stored, trip);
        final List<Person.Id> added = peopleOnlyIn(trip, stored);
        syncProviderFromOrg(trip);
        keepStoredPictures(trip, stored);
        normalizePlace(trip, TripTags.current());
        // The trip row is written: what follows it (the chat roster, the trip's page) happens whether or not every
        // ledger row then moves. A failed row used to answer false before them, and they were skipped for good.
        final boolean tripSaved = PageSaves.saveOrGrowl(() -> DAO.getInstance().saveTrip(sortTripPeople(trip)),
                () -> Text.get("feedback.tripCommands.errorSaving", trip.getId(), trip.getTitle()),
                () -> Text.get("feedback.tripCommands.unableToSave", trip.getId(), trip.getTitle()), "trip");
        // A false can come after the row was written (a failed index or event write): the joins then stay, or the
        // trip's new org would hold travelers who are not its members.
        if (TripMoveJoins.undoes(tripSaved, joins, trip)) {
            TripMoveJoins.undo(joiner, trip, joins.joined());
        }
        boolean result = tripSaved;
        if (tripSaved && ledgerMove != null) {
            result = ledgerMove.rowKeys().isEmpty() || restampLedger(trip, ledgerMove);
            if (result) {
                clearLedgerMove(trip);
            }
        }
        if (tripSaved) {
            ChatCommands.getChatCommands().leaveOnTripRemoval(trip.getId(), removed);
            ChatJoin.byTripReAdd(trip.getId(), added, Instant.now(), AuditActor.current());
            if (trip.getPageSeededAt() == null
                    && (brandNew || trip.getDescription() == null || trip.getDescription().isBlank())) {
                // Every save path (the editor, REST create, a kind flip) reaches here; once per trip, any kind. A
                // trip that EXISTED before every trip had a page and still carries a description is the one
                // exception: it stays a legacy page, rendering the description read-only, until "Edit page"
                // converts it (TripPageCommands.convertLegacyPage, docs/conference.md "Legacy trips"). A new
                // trip created with a description seeds at once, the description becoming its About section.
                new TripPageCommands().ensurePage(trip);
            }
        }
        return result;
    }

    /**
     * Whether this save may move the trip to another organization: always when it does not move it, else only for
     * someone who manages BOTH organizations (a site admin does). The trip's organization is the tenancy boundary
     * its roster, pages and books live inside, so a trip manager, or an admin of one side only, may not carry it
     * across. REST asks the same before it gets here; the editor's organization field used to ask nothing. A legacy
     * trip's first organization is a site administrator's to give, as over REST: it joins the whole roster.
     */
    private boolean mayMoveBetweenOrgs(final Trip trip, final Trip stored, final OrgCommands org) {
        final boolean firstOrg = changesOrg(trip, stored) && Util.blankToNull(stored.getOrgId()) == null;
        if (!movesOrg(trip, stored) && !firstOrg) {
            return true;
        }
        final OrgCommands judge = (org == null) ? orgSource.get() : org;
        if (firstOrg) {
            return judge.isSiteAdmin();
        }
        return judge.canManageOrg(stored.getOrgId()) && judge.canManageOrg(trip.getOrgId());
    }

    /** Whether saving {@code trip} over {@code stored} moves it from one organization to another. */
    private static boolean movesOrg(final Trip trip, final Trip stored) {
        return stored != null && stored.getOrgId() != null && !stored.getOrgId().isBlank()
                && !stored.getOrgId().equals(trip.getOrgId());
    }

    /**
     * Whether saving {@code trip} over {@code stored} gives it an organization other than the stored one,
     * including a legacy row's first: the case in which {@code TripDAO} judges the whole roster, not only who
     * the save adds. Unlike {@link #movesOrg}, a stored row with no organization counts.
     */
    static boolean changesOrg(final Trip trip, final Trip stored) {
        return stored != null
                && !Objects.equals(Util.blankToNull(stored.getOrgId()), Util.blankToNull(trip.getOrgId()));
    }

    /** A person's display name for a message, or the bare id when they cannot be read. */
    private static String displayName(final Person.Id id) {
        return DAO.getInstance().getPerson(id, Cached.YES).map(PersonNames::display).orElse(id.getValue());
    }

    /**
     * The stored trip from the cache, when the uncached pre-read failed: what an organization move is judged
     * against then (a cached copy is the organization the trip had at most a moment ago; moves are rare). Null
     * when there is none or it cannot be read either. Package-private so a test can make it fail too.
     */
    Trip cachedForMove(final String tripId) {
        try {
            return tripId == null ? null : DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        } catch (final RuntimeException ex) {
            log.warn("Could not read trip {} from the cache either", tripId, ex);
            return null;
        }
    }

    /** Whether the trip has rows on its books, or the question cannot be answered (then: assume it has). */
    private boolean mayHaveLedgerRows(final String tripId) {
        try {
            return tripId != null && !ledgerReads.rowKeys(tripId).isEmpty();
        } catch (final RuntimeException ex) {
            log.warn("Could not read the ledger rows of trip {}", tripId, ex);
            return true;
        }
    }

    /**
     * A save that moves ledger rows to the trip's organization: where from and the rows' keys. {@code refused}
     * is the same move asked for by someone who may not make it, with nothing read beyond the keys.
     */
    record LedgerMove(String fromOrgId, List<String> rowKeys, boolean refused) {

        /** What the trip row records while the move is under way: never blank, or it would read as "no move". */
        String marker() {
            return fromOrgId == null || fromOrgId.isBlank() ? MOVE_FROM_NO_ORG : fromOrgId;
        }
    }

    /** {@code Trip.ledgerMoveFrom} for a legacy trip that had NO organization before its move. */
    static final String MOVE_FROM_NO_ORG = "(none)";

    /**
     * The ledger half of an organization move, or null when this save is not one, which is every roster change,
     * event edit and badge save: those read NO ledger row and are never refused on the ledger's account (they
     * used to walk every row of the trip's books, and a single row left on another organization refused the
     * save for everyone but a site administrator, silently for the callers that drop this method's result).
     *
     * <p>Two things make a save a move, and both are known from the trip rows alone. It CHANGES the
     * organization (stored against saved) and the trip has rows on its books: a site administrator's alone,
     * because a ledger row's organization is its trip's, so the rows go along. Or an earlier move did not
     * finish: the stored trip still carries {@code ledgerMoveFrom}, written with the trip row before the
     * re-stamp and cleared only after every row moved. A site administrator's save finishes that one; anyone
     * else's save goes through untouched and leaves the marker for them.
     */
    LedgerMove ledgerMoveOf(final Trip trip, final Trip stored, final boolean storedReadable,
            final OrgCommands org) {
        final String pending = pendingMoveOf(trip, stored, storedReadable);
        final boolean changesOrg = stored != null && !Objects.equals(stored.getOrgId(), trip.getOrgId());
        if (!changesOrg && pending == null) {
            return null;
        }
        final boolean siteAdmin = savedBySiteAdmin(org);
        if (!changesOrg && !siteAdmin) {
            log.info("Trip {} still has ledger rows to move from organization {}: left for a site administrator's "
                    + "save", trip.getId(), pending);
            return null;
        }
        final List<String> rowKeys = ledgerReads.rowKeys(trip.getId());
        if (rowKeys.isEmpty() && (pending == null || !siteAdmin)) {
            // No rows, no ledger move: the two organizations' administrators may move such a trip.
            return null;
        }
        // (With a marker and no rows left, a site administrator's save moves nothing and clears the marker.)
        // A second move before the first finished still names where the unmoved rows began.
        final String from = pending != null ? pending : stored.getOrgId();
        return new LedgerMove(MOVE_FROM_NO_ORG.equals(from) ? null : from, rowKeys, !siteAdmin);
    }

    /**
     * Whether a site administrator is saving. A save with nobody to ask (a checkout finishing on the payment
     * webhook's thread adds its travelers to the roster through here) is not one: it must go through like any
     * other save that is not theirs to finish, never fail on the question.
     */
    private boolean savedBySiteAdmin(final OrgCommands org) {
        try {
            return (org == null ? orgSource.get() : org).isSiteAdmin();
        } catch (final RuntimeException ex) {
            log.warn("Could not tell who is saving a trip with a ledger move outstanding; not a site admin", ex);
            return false;
        }
    }

    /**
     * The unfinished move the STORED trip records, or null. The saved object's own marker counts only when the
     * stored row could not be read: a client's copy must not start, or hide, a move.
     */
    private static String pendingMoveOf(final Trip trip, final Trip stored, final boolean storedReadable) {
        final String pending = storedReadable ? (stored == null ? null : stored.getLedgerMoveFrom())
                : trip.getLedgerMoveFrom();
        return pending == null || pending.isBlank() ? null : pending;
    }

    /**
     * Takes the marker off a trip whose rows have all moved. A second trip write, which a move alone pays for;
     * when it fails the marker stays, and the next site administrator's save re-checks the rows and clears it.
     */
    private void clearLedgerMove(final Trip trip) {
        trip.setLedgerMoveFrom(null);
        try {
            if (!DAO.getInstance().saveTrip(trip)) {
                log.warn("Trip {} moved with all its ledger rows, but the move marker was not cleared", trip.getId());
            }
        } catch (final RuntimeException | IOException ex) {
            log.warn("Trip {} moved with all its ledger rows, but the move marker was not cleared", trip.getId(), ex);
        }
    }

    /** Whether the trip has any row on its books: what makes an organization move a site admin's alone. */
    public static boolean hasLedgerRows(final String tripId) {
        return tripId != null && !DAO_LEDGER_READS.rowKeys(tripId).isEmpty();
    }

    /**
     * Re-stamps every row on the moved trip's books with its new organization, then audits the move in both
     * organizations' trails. Runs right after the trip row is written: there is no transaction across the two
     * tables, so a row that fails is logged and reported (the save answers false and says so) rather than
     * leaving a silent mismatch; a site administrator saving the trip again retries the rows that are still on
     * the old org ({@link #ledgerMoveOf} knows from the marker the trip row carries until they have all moved).
     */
    private boolean restampLedger(final Trip trip, final LedgerMove move) {
        int moved = 0;
        int failed = 0;
        for (final String rowKey : move.rowKeys()) {
            final Restamp done = restampRow(rowKey, trip.getOrgId());
            // GONE counts as neither: a binding whose row is deleted has nothing to move.
            if (done == Restamp.MOVED) {
                moved++;
            } else if (done == Restamp.FAILED) {
                failed++;
            }
        }
        new AuditCommands().tripLedgerMoved(trip, move.fromOrgId(), moved, failed, AuditActor.current());
        if (failed > 0) {
            log.error("Trip {} moved to organization {} but {} of its ledger rows were NOT re-stamped", trip.getId(),
                    trip.getOrgId(), failed);
            PageFeedback.failure(Text.forKind(trip.getKind(), "feedback.tripCommands.ledgerRowsLeft",
                    String.valueOf(failed)));
        }
        return failed == 0;
    }

    /** What became of one row of a moved trip: it carries the new organization, its write failed, or it is gone. */
    private enum Restamp { MOVED, FAILED, GONE }

    private Restamp restampRow(final String rowKey, final String orgId) {
        try {
            final Transaction row = ledgerReads.row(rowKey).orElse(null);
            if (row == null) {
                return Restamp.GONE;
            }
            if (orgId.equals(row.getOrgId())) {
                return Restamp.MOVED;
            }
            row.setOrgId(orgId);
            return Boolean.TRUE.equals(ledgerRows.save(row)) ? Restamp.MOVED : Restamp.FAILED;
        } catch (final RuntimeException | IOException ex) {
            log.error("Could not re-stamp ledger row {} to organization {}", rowKey, orgId, ex);
            return Restamp.FAILED;
        }
    }

    /**
     * Keeps {@code Trip.provider} -- the display string the public renderers read -- synced from the owning
     * {@link org.paulsens.trip.model.Organization}'s name. Runs on EVERY save path (page and REST) so the two
     * can never drift while both exist; a trip with no org (legacy) keeps whatever provider string it has.
     * NB {@code Trip.isCfpw()} deliberately does NOT read this string: recognition keys on the org's short
     * name, because this sync writes the FULL name and production CFPW is "Center for Peace West".
     */
    private void syncProviderFromOrg(final Trip trip) {
        if (trip.getOrgId() == null || trip.getOrgId().isBlank()) {
            return;
        }
        final Organization owner = DAO.getInstance()
                .getOrganization(Organization.Id.from(trip.getOrgId()), Cached.YES)
                .orElse(null);
        if (owner == null) {
            log.warn("Trip {} points at unknown organization {}; provider left as-is",
                    trip.getId(), trip.getOrgId());
            return;
        }
        trip.setProvider(owner.getName());
    }

    /**
     * A trip's pictures are written ONLY by {@link TripPictureCommands}, straight onto the stored row; every other
     * save keeps what is stored. Without this, the trip editor's working copy (taken when the page opened) or a
     * REST body would put back the list as it was before an upload or a delete made since, silently dropping a
     * picture whose objects still exist or reviving one whose objects are gone. A brand-new trip (or an unreadable
     * row: {@code stored} null) has none to keep, so the caller's list is saved.
     */
    static void keepStoredPictures(final Trip trip, final Trip stored) {
        if (stored != null) {
            trip.setPictures(stored.getPictures());
            // The same for the page's top-block stamp: only the page's own code writes it (seeding, the backfill,
            // a copied page), straight onto the stored row, so a working copy taken before must not clear it.
            trip.setPageTopSectionsAt(stored.getPageTopSectionsAt());
        }
    }

    /**
     * An editor's working copy whose stylesheet the editor never changed saves the STORED one: the page's own Styles
     * editor links a sheet straight onto the stored row ("Use on this page", "Stop using"), and an editor tab opened
     * before that must not put the older value back (or, for a sheet deleted since, be refused for it). A copy the
     * editor did change, and every write that is no editor's copy (the API, a page copy), saves what it carries.
     */
    static void keepStoredStylesheet(final Trip trip, final Trip stored) {
        final TripPageOptions page = trip.pageOrNull();
        if (stored != null && page != null && page.stylesheetUntouchedInDraft()) {
            page.setStylesheetUrl(stored.pageOrNull() == null ? null : stored.pageOrNull().getStylesheetUrl());
            page.markDraftStart();
        }
    }

    /**
     * The place fields as they may be stored: a trimmed destination (blank is none), real ISO country codes only
     * (each once, in the order given), and only the tags the platform list offers ({@link TripTags#sanitize}), so
     * every write path agrees.
     */
    static void normalizePlace(final Trip trip, final List<TripTags.Tag> offered) {
        trip.setDestination(Util.trimToNull(trip.getDestination()));
        trip.setCountries(IsoCountries.normalizeAll(trip.getCountries()));
        trip.setTags(TripTags.sanitize(trip.getTags(), offered));
    }

    /** The countries the editor's Countries menu offers, sorted by name. */
    public List<IsoCountries.Country> getCountries() {
        return IsoCountries.all();
    }

    /** The Countries filter's extra search names, as JSON keyed by shown name ({@link IsoCountries#aliasesOf}). */
    public String getCountryAliasesJson() {
        return IsoCountries.aliasesByNameJson();
    }

    /** The tags the editor's Tags menu offers, in the platform list's order. */
    public List<TripTags.Tag> getTagChoices() {
        return TripTags.current();
    }

    /**
     * Who is on {@code in}'s roster but not on {@code notIn}'s: with the stored trip first, who a save drops; with
     * it second, who the save adds.
     *
     * <p>Best effort by design: if the previous version cannot be read (or there is none, a brand-new trip),
     * nobody is reported and the chat roster is left alone. Failing to tidy the chat must never fail the trip
     * save that prompted it.
     */
    private static List<Person.Id> peopleOnlyIn(final Trip in, final Trip notIn) {
        if (in == null || notIn == null) {
            return List.of();
        }
        final List<Person.Id> keeping = notIn.getPeople();
        return in.getPeople().stream().filter(id -> id != null && !keeping.contains(id)).toList();
    }

    /**
     * Adds an event to the WORKING COPY of a trip (nothing is persisted; the edit page's Save writes it), and
     * reports a duplicate as a message on the page instead of an exception.
     *
     * <p>{@link Trip#addTripEvent} throws {@code IllegalStateException} on a duplicate title+start, which is a
     * real invariant worth keeping -- {@code LodgingCommands} leans on it too. What was wrong was letting it
     * escape. The add dialogs called {@code theTrip.addTripEvent(...)} straight from a JSFT command, so the
     * throw unwound into Mojarra's ajax exception handler, which routes to the {@code web.xml} catch-all error
     * page ({@code /index.jsf}) and answers with a redirect. The manager was dumped on the home page, and
     * because a fresh GET of the edit page starts a NEW draft from saved state, every unsaved edit since their
     * last Save went with it. On 2026-09-08 one trip manager hit this four times in eleven minutes re-adding
     * flights she had already added, losing work each time.
     *
     * <p>Duplicate detection is title+start only, so the same flight at a different time is allowed on purpose
     * (a rescheduled segment), and two genuinely different events may share a start.
     *
     * @param trip   the working copy to add to; nothing happens when null.
     * @param type   the event type; EL coerces the enum NAME the dialogs hold in viewScope.
     * @param title  the event title, half of the duplicate key.
     * @param notes  free-form notes, may be null.
     * @param start  the start, the other half of the duplicate key.
     * @param end    the end, may be null.
     * @return true when the event was added; false when it was refused, with the reason already growled.
     */
    public boolean addTripEvent(final Trip trip, final TripEvent.Type type, final String title,
            final String notes, final LocalDateTime start, final LocalDateTime end) {
        return addEvent(trip, type, title, notes, start, end) != null;
    }

    /** {@link #addTripEvent}, answering the new event's id -- null when refused (the reason already growled). */
    private static String addEvent(final Trip trip, final TripEvent.Type type, final String title,
            final String notes, final LocalDateTime start, final LocalDateTime end) {
        if (trip == null || type == null || title == null || title.isBlank() || start == null) {
            PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.eventIncompleteToAdd"));
            return null;
        }
        final String problem = eventNotesProblem(notes);
        if (problem != null) {
            PageFeedback.refuseKeepingOpen(problem);
            return null;
        }
        final RichTextHtml.Cleaned cleaned = RichTextHtml.cleanEventNoteNoting(notes);
        try {
            final String id = trip.addTripEvent(type, title, cleaned.body(), start, end);
            warnIfNotesLostFormatting(true, cleaned);
            return id;
        } catch (final IllegalStateException ex) {
            PageFeedback.refuseKeepingOpen(
                    Text.forKind(trip.getKind(), "feedback.tripCommands.duplicateNotAdded", title, eventWhen(start)));
            return null;
        }
    }

    /**
     * Why an event's notes cannot be stored, or null when they can: a tag the cleaner cannot read (no {@code >}
     * within {@link RichTextHtml#MAX_TAG}) would be written out as its own text. In practice that is a pasted
     * picture, which Quill inlines as a data address thousands of characters long, and every itinerary, the
     * public schedule and the apps would show those characters. Refused, as a reminder's save refuses it
     * ({@code ReminderCommands.TAG_TOO_LONG}), rather than stored as a wall of text.
     */
    public static String eventNotesProblem(final String notes) {
        if (RichTextHtml.hasUnreadableLink(notes)) {
            return Text.get("feedback.tripCommands.eventNoteLinkTooLong");
        }
        return RichTextHtml.hasUnreadableTag(notes) ? Text.get("feedback.tripCommands.eventNotePasteTooLarge") : null;
    }

    /**
     * Says so when cleaning an event's notes removed something its writer could see, rather than report plain
     * success over notes that lost it. The notes are written out unescaped on every itinerary, the shared
     * itinerary and the public trip page, so they are cleaned as they are stored (medjugorje#156). Worded from
     * what the event-note list drops, and the same way as the private note's warning (saveEventNoteById).
     * {@code added} says what happened ("Event added" or "Event updated"), so the warning never misnames it.
     */
    private static void warnIfNotesLostFormatting(final boolean added, final RichTextHtml.Cleaned cleaned) {
        if (cleaned.dropped()) {
            PageFeedback.warn(added ? Text.get("feedback.tripCommands.eventAddedFormattingLost")
                    : Text.get("feedback.tripCommands.eventUpdatedFormattingLost"));
        }
    }

    /**
     * Changes one of the working copy's events in place, with the same contract as {@link #addTripEvent}:
     * every failure is a growl plus {@code keepOpen}, never a throw out of the command. The duplicate rule is
     * title+start against the OTHER events, so re-saving an event unchanged (or with only its notes or people
     * changed) is never a collision with itself.
     *
     * @return true when applied; false when refused, with the reason growled. A vanished event (deleted in a
     *         parallel tab) refuses WITHOUT keepOpen: the dialog closes on the table as it really is.
     */
    public boolean editTripEvent(final Trip trip, final String eventId, final TripEvent.Type type,
            final String title, final String notes, final LocalDateTime start, final LocalDateTime end,
            final List<Person.Id> participants, final Map<String, String> details) {
        if (trip == null || type == null || title == null || title.isBlank() || start == null) {
            return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.eventIncompleteToSave"));
        }
        final TripEvent owned = eventId == null ? null : trip.getTripEvent(eventId);
        if (owned == null) {
            return PageFeedback.refuse(Text.forKind(trip.getKind(), "feedback.tripCommands.eventGone"));
        }
        if (hasOtherEventAt(trip, eventId, title, start)) {
            return PageFeedback.refuseKeepingOpen(
                    Text.forKind(trip.getKind(), "feedback.tripCommands.duplicateOnChange", title, eventWhen(start)));
        }
        final String problem = eventNotesProblem(notes);
        if (problem != null) {
            return PageFeedback.refuseKeepingOpen(problem);
        }
        final RichTextHtml.Cleaned cleaned = RichTextHtml.cleanEventNoteNoting(notes);
        owned.setType(type);
        owned.setTitle(title);
        owned.setNotes(cleaned.body());
        owned.setStart(start);
        owned.setEnd(end);
        owned.setParticipants(participants == null ? new ArrayList<>() : new ArrayList<>(participants));
        owned.setDetails(details);
        try {
            trip.editTripEvent(owned);
        } catch (final IllegalArgumentException | IllegalStateException ex) {
            return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.eventNotUpdated", ex.getMessage()));
        }
        warnIfNotesLostFormatting(false, cleaned);
        return true;
    }

    /** Whether an event OTHER than {@code eventId} already occupies this title+start. */
    private static boolean hasOtherEventAt(final Trip trip, final String eventId, final String title,
            final LocalDateTime start) {
        for (final TripEvent other : trip.getTripEvents()) {
            if (!eventId.equals(other.getId()) && title.equals(other.getTitle())
                    && start.equals(other.getStart())) {
                return true;
            }
        }
        return false;
    }

    private static String eventWhen(final LocalDateTime start) {
        return Formats.format(start, EVENT_WHEN, EVENT_WHEN_ENGLISH, RequestContext.currentLocale());
    }

    // ------------------------------------------------------------------ the trip's own dates

    /**
     * The trip editors' date row: the trip's start and end as the range-and-times buffer the pickers bind to
     * ({@code viewScope.tripDates}, seeded once by the page's initPage). A range picker cannot bind to two
     * date-times, and the working copy must not be in the view.
     */
    public DateSpanForm dateSpanOf(final Trip trip) {
        final DateSpanForm span = new DateSpanForm();
        if (trip != null) {
            span.setStart(trip.getStartDate());
            span.setEnd(trip.getEndDate());
        }
        return span;
    }

    /**
     * Folds the date row back into the working copy. Called by the pickers' ajax as each one changes and again
     * by every Save before it writes, so the copy never depends on which of the two ran last. A span with no
     * start (the range picker is required, so only a never-written one) changes nothing.
     */
    public void applyDateSpan(final Trip trip, final DateSpanForm span) {
        if (trip == null || span == null || span.getStart() == null) {
            return;
        }
        trip.setStartDate(span.getStart());
        trip.setEndDate(span.getEnd());
    }

    // ------------------------------------------------------------------ the event dialog's form

    /**
     * The event dialog's state for one open: a fresh form of {@code typeName} to ADD, or the trip's event
     * {@code eventId} copied out to EDIT. Every opener on the editor is this one call; the form is what
     * viewScope holds (a small Serializable buffer, never the event itself).
     *
     * @return the form, or null when {@code eventId} names an event the working copy no longer has -- the
     *         reason is growled and {@code openFailed} published so the page does not show an empty dialog.
     */
    public TripEventForm eventFormFor(final Trip trip, final String typeName, final String eventId) {
        final TripEventForm form = new TripEventForm();
        if (eventId == null || eventId.isBlank()) {
            form.setMode(TripEventForm.ADD);
            form.setType(typeName == null || typeName.isBlank() ? TripEvent.Type.EVENT.name() : typeName.trim());
            form.setStart(LocalDateTime.now());
            form.setEnd(LocalDateTime.now());
            return form;
        }
        final TripEvent event = trip == null ? null : trip.getTripEvent(eventId);
        if (event == null) {
            PageFeedback.callbackParam("openFailed", true);
            PageFeedback.error(Text.forKind(trip == null ? null : trip.getKind(),
                    "feedback.tripCommands.eventGone"));
            return null;
        }
        form.setMode(TripEventForm.EDIT);
        form.setEventId(event.getId());
        form.setType(event.getType() == null ? TripEvent.Type.EVENT.name() : event.getType().name());
        form.setGeneric(!event.hasDetails());
        form.setTitle(event.getTitle());
        // Cleaned: the editor puts the notes into the page as markup, and a row stored before notes were cleaned
        // may hold anything. It also makes the editor's HTML source show exactly what a save will keep.
        form.setNotes(RichTextHtml.cleanEventNote(event.getNotes()));
        form.setStart(event.getStart());
        form.setEnd(event.getEnd());
        // A flight's airports open as the picker reads them ("SJJ, Sarajevo International"); a ground leg's places
        // and an airport the list does not have open as stored.
        final boolean flight = event.getType() == TripEvent.Type.FLIGHT;
        form.setFrom(flight ? AirportCommands.labelOf(event.detail(TripEvent.Detail.FROM))
                : event.detail(TripEvent.Detail.FROM));
        form.setTo(flight ? AirportCommands.labelOf(event.detail(TripEvent.Detail.TO))
                : event.detail(TripEvent.Detail.TO));
        form.setFlightNumber(event.detail(TripEvent.Detail.FLIGHT_NUMBER));
        form.setDuration(event.detail(TripEvent.Detail.DURATION));
        form.setCarrier(event.detail(TripEvent.Detail.CARRIER));
        form.setPresenter(event.detail(TripEvent.Detail.PRESENTER));
        form.setLocation(event.detail(TripEvent.Detail.LOCATION));
        form.setTrack(event.detail(TripEvent.Detail.TRACK));
        form.setAgendaHidden(event.isAgendaHidden());
        form.setParticipants(new ArrayList<>(event.getParticipants()));
        return form;
    }

    /**
     * The Type menu changed mid-entry: a legacy event opts INTO the bespoke editor for its new type. The typed
     * values stay on the form; the sections simply re-render for the new type. Leaving a flight turns a picked
     * airport ("PDX, Portland International") back into its code, so a ground leg keeps the short route it always had.
     */
    public void retypeEventForm(final TripEventForm form) {
        if (form != null) {
            form.setGeneric(false);
            if (!form.isFlight()) {
                form.setFrom(codeIfListed(form.getFrom()));
                form.setTo(codeIfListed(form.getTo()));
            }
        }
    }

    /** The code of the listed airport the text names, or the text as typed. */
    private static String codeIfListed(final String text) {
        return AirportCommands.find(text).map(Airport::code).orElse(text);
    }

    /**
     * The departure calendar's convenience: an end three hours after the start, filled only when the end is
     * empty or no longer after the start -- an edit's real end is never clobbered by picking a new start.
     */
    public void defaultEventEnd(final TripEventForm form) {
        if (form == null || form.getStart() == null) {
            return;
        }
        if (form.getEnd() == null || !form.getEnd().isAfter(form.getStart())) {
            // The model's own filler, so a page can tell this end from one somebody chose (TripEvent.isFillerEnd).
            form.setEnd(form.getStart().plusHours(TripEvent.FILLER_END_HOURS));
        }
    }

    /**
     * The dialog's Add/Apply: composes title, notes and the stored components for the form's section, then
     * adds to or edits the working copy through the refusing commands above. Nothing is persisted here; the
     * page's Save writes the trip.
     *
     * @return true when the event is on the working copy; false when refused, with the reason growled and
     *         (except for a vanished event) {@code keepOpen} published.
     */
    public boolean saveEventForm(final Trip trip, final TripEventForm form) {
        if (trip == null || form == null) {
            return PageFeedback.refuseKeepingOpen(Text.get("feedback.shared.nothingToSave"));
        }
        final TripEvent.Type type = typeOf(form.getType());
        if (type == null) {
            return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.chooseEventKind"));
        }
        if (form.getStart() == null) {
            return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.eventNeedsStart"));
        }
        if (form.isLodgingCreate()) {
            return PageFeedback.refuseKeepingOpen(
                    Text.forKind(trip.getKind(), "feedback.tripCommands.lodgingIsAnOption"));
        }
        final String title;
        final String notes;
        final Map<String, String> details;
        if (form.isFlight()) {
            if (blank(form.getFrom()) || blank(form.getTo()) || blank(form.getFlightNumber())) {
                return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.flightIncomplete"));
            }
            // From the airport list only (owner, 2026-12-16): the airport is what gives the flight its time zone.
            // A flight entered before the list keeps its typed text until someone picks the airport. The form is
            // left as typed, so a refusal further on shows the person what they entered.
            final Airport from = airportOf(form.getFrom());
            final Airport to = airportOf(form.getTo());
            if (from == null || to == null) {
                return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.flightAirportsUnlisted"));
            }
            title = TripEventComposer.composeRouteTitle(from.code(), to.code(), true);
            notes = TripEventComposer.composeFlightNotes(form.getFlightNumber(), form.getStart(), form.getEnd(),
                    form.getDuration());
            details = flightDetails(form, from, to);
        } else if (form.isGround()) {
            if (blank(form.getFrom()) || blank(form.getTo())) {
                return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.groundIncomplete"));
            }
            title = TripEventComposer.composeRouteTitle(form.getFrom(), form.getTo(), false);
            notes = TripEventComposer.composeGroundNotes(form.getCarrier(), form.getStart(), form.getEnd());
            details = groundDetails(form);
        } else {
            if (blank(form.getTitle())) {
                return PageFeedback.refuseKeepingOpen(Text.get("feedback.tripCommands.eventNeedsTitle"));
            }
            title = form.getTitle().trim();
            notes = form.getNotes();
            details = (type == TripEvent.Type.EVENT) ? agendaDetails(form) : null;
        }
        if (form.isEditing()) {
            return editTripEvent(trip, form.getEventId(), type, title, notes, form.getStart(), form.getEnd(),
                    form.getParticipants(), details);
        }
        final String id = addEvent(trip, type, title, notes, form.getStart(), form.getEnd());
        if (id == null) {
            return false;
        }
        trip.getTripEvent(id).setDetails(details);
        return true;
    }

    private static Map<String, String> flightDetails(final TripEventForm form, final Airport from,
            final Airport to) {
        final Map<String, String> details = new LinkedHashMap<>();
        details.put(TripEvent.Detail.FROM.key(), from.code());
        details.put(TripEvent.Detail.TO.key(), to.code());
        details.put(TripEvent.Detail.FLIGHT_NUMBER.key(), form.getFlightNumber().trim());
        if (!blank(form.getDuration())) {
            details.put(TripEvent.Detail.DURATION.key(), form.getDuration().trim());
        }
        // A copy of the departure airport's zone, for readers of the event's details (the native apps); the
        // sweep reads the airport list itself (FlightTimes.leavesAt), so a corrected airport counts at once.
        if (FlightTimes.isZone(from.zone())) {
            details.put(TripEvent.Detail.FROM_ZONE.key(), from.zone());
        }
        return details;
    }

    /** The listed airport a flight's From or To names (a code, or the picker's "SJJ, Sarajevo ..."), or null. */
    private static Airport airportOf(final String text) {
        return AirportCommands.find(text).orElse(null);
    }

    private static Map<String, String> groundDetails(final TripEventForm form) {
        final Map<String, String> details = new LinkedHashMap<>();
        details.put(TripEvent.Detail.FROM.key(), form.getFrom().trim());
        details.put(TripEvent.Detail.TO.key(), form.getTo().trim());
        if (!blank(form.getCarrier())) {
            details.put(TripEvent.Detail.CARRIER.key(), form.getCarrier().trim());
        }
        return details;
    }

    /**
     * An EVENT's agenda fields for the public schedule, or null when none are set (a plain event stays
     * detail-free, exactly as before agendas existed).
     */
    private static Map<String, String> agendaDetails(final TripEventForm form) {
        final Map<String, String> details = new LinkedHashMap<>();
        putIfSet(details, TripEvent.Detail.PRESENTER, form.getPresenter());
        putIfSet(details, TripEvent.Detail.LOCATION, form.getLocation());
        putIfSet(details, TripEvent.Detail.TRACK, form.getTrack());
        if (form.isAgendaHidden()) {
            details.put(TripEvent.Detail.AGENDA_HIDDEN.key(), "true");
        }
        return details.isEmpty() ? null : details;
    }

    private static void putIfSet(final Map<String, String> details, final TripEvent.Detail which,
            final String value) {
        if (!blank(value)) {
            details.put(which.key(), value.trim());
        }
    }

    /** The enum for a menu's NAME string; null for a blank or unknown one (a forged submit, not a user). */
    private static TripEvent.Type typeOf(final String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return TripEvent.Type.valueOf(name.trim());
        } catch (final IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean blank(final String value) {
        return value == null || value.isBlank();
    }

    /**
     * Sets exactly which of a trip's events a person takes part in, and saves the trip once.
     *
     * <p>Exists because the page could not safely do this itself. The itinerary's event picker passes its values
     * through {@code TripEventConverter}, which loads from the DAO -- and since the persistence redesign a DAO
     * read deserializes a <b>new</b> object rather than handing back a shared one. The page mutated that detached
     * copy and then saved the trip, which serializes the instances the trip holds, so the edit was written
     * nowhere. It looked like it worked, because the table it updated was bound to the selection rather than to
     * anything stored. Resolving each event by id inside the trip is what makes the change part of the save.
     *
     * <p>Equality is no defence here: {@code TripEvent} is a {@code @Data} class, so the detached copy is
     * {@code equals} to the trip's own instance and every {@code contains} check still behaved. Only identity
     * differs, and only identity matters at save time.
     *
     * @param trip      the trip to modify and save.
     * @param selected  the events the person should be in; any not listed they are removed from.
     * @param personId  whose participation this is.
     * @return true when saved, or when there was nothing to change.
     */
    public boolean setEventParticipation(
            final Trip trip, final Collection<TripEvent> selected, final Person.Id personId) {
        if (trip == null || personId == null) {
            return false;
        }
        final Set<String> wanted = (selected == null) ? Set.of() : selected.stream()
                .filter(Objects::nonNull)
                .map(TripEvent::getId)
                .collect(Collectors.toSet());
        boolean changed = false;
        // Iterate the TRIP's events, never the submitted ones -- these are the objects saveTrip will serialize.
        for (final TripEvent event : trip.getTripEvents()) {
            changed |= setParticipation(event, personId, wanted.contains(event.getId()));
        }
        // Saving unconditionally would write every event on the trip on any stray ajax event, which is both
        // wasteful and a needless way to lose a concurrent edit.
        return !changed || saveTrip(trip);
    }

    /**
     * Joins and/or leaves several people on ONE of the trip's events and saves the trip once -- the lodging
     * reservation path (a reservation adds its occupants to the offer's LODGING event; a cancellation removes
     * them). Resolves the event INSIDE the trip by id (the {@link #setEventParticipation} trap: only the trip's
     * own instances are what {@code saveTrip} serializes).
     *
     * @return true when saved or when nothing changed; false when the event is not on this trip.
     */
    public boolean updateEventParticipants(final Trip trip, final String eventId,
            final Collection<Person.Id> join, final Collection<Person.Id> leave) {
        if (trip == null || eventId == null) {
            return false;
        }
        final TripEvent owned = trip.getTripEvent(eventId);
        if (owned == null) {
            log.warn("Refusing to update participants of event {}: not part of trip {}", eventId, trip.getId());
            return false;
        }
        boolean changed = false;
        for (final Person.Id personId : (join == null) ? List.<Person.Id>of() : join) {
            changed |= setParticipation(owned, personId, true);
        }
        for (final Person.Id personId : (leave == null) ? List.<Person.Id>of() : leave) {
            changed |= setParticipation(owned, personId, false);
        }
        return !changed || saveTrip(trip);
    }

    /**
     * Sets one person's private note on a trip event and saves the trip.
     *
     * <p>Same trap as {@link #setEventParticipation}, reached a different way. The itinerary's event table is
     * bound to {@code viewScope.userEvents}, which is <b>also</b> the event picker's value -- so the moment
     * someone uses the picker, JSF replaces that list with converter output, and every row in the table is then a
     * detached copy. A note typed after that was written onto an object the following {@code saveTrip} does not
     * serialize. On a freshly loaded page the same edit works, because the list still holds the trip's own
     * instances, which is what makes it look intermittent rather than broken.
     *
     * <p>Resolving by id inside the trip makes the note land on the object that gets written, whatever the row
     * happened to be bound to.
     *
     * <p>The note is stored as line-per-{@code <br />} HTML ({@link RichText#paragraphsToBreaks}): it is typed in
     * the site's WYSIWYG editor, whose paragraph-per-Enter output reads as double spacing in the itinerary table.
     *
     * <p>A note longer than {@link NoteLimit} allows is refused whole, never cut, and the stored one stays.
     */
    public NoteOutcome saveEventNoteById(
            final Trip trip, final String eventId, final Person.Id personId, final String note) {
        if (trip == null || eventId == null || personId == null) {
            return NoteOutcome.NO_EVENT;
        }
        final TripEvent owned = trip.getTripEvent(eventId);
        if (owned == null) {
            log.warn("Refusing to note event {}: not part of trip {}", eventId, trip.getId());
            return NoteOutcome.NO_EVENT;
        }
        final String rawProblem = NoteLimit.rawProblem(note);
        if (rawProblem != null) {
            return NoteOutcome.tooLong(rawProblem);
        }
        // Cleaned on the way in (and again on the way out, cleanNote): a note is written out unescaped to the
        // traveler, their family managers and every admin, and any trip member may write their own over REST.
        final RichTextHtml.Cleaned cleaned = RichTextHtml.cleanNoteNoting(RichText.paragraphsToBreaks(note));
        final String problem = NoteLimit.cleanedProblem(cleaned.body());
        if (problem != null) {
            return NoteOutcome.tooLong(problem);
        }
        final String roomProblem = NoteLimit.roomProblem(owned.getPrivNotes(), personId, cleaned.body(),
                trip.getKind());
        if (roomProblem != null) {
            log.warn("No room left for a private note on event {} of trip {}", eventId, trip.getId());
            return NoteOutcome.tooLong(roomProblem);
        }
        owned.getPrivNotes().put(personId, cleaned.body());
        if (!saveTrip(trip)) {
            return new NoteOutcome(false, false, Text.forKind(trip.getKind(), "feedback.tripCommands.noteNotSaved"));
        }
        if (cleaned.dropped()) {
            PageFeedback.warn(Text.get("feedback.tripCommands.noteFormattingLost"));
        }
        return NoteOutcome.SAVED;
    }

    /**
     * What came of saving a private note. {@code problem} says why the text a person typed is not stored, for the
     * caller to show beside that text; null when it was saved, and when the trip has no such event to put it on.
     * {@code tooLong} tells a note its writer must shorten from one that may save as it is on another try.
     */
    public record NoteOutcome(boolean saved, boolean tooLong, String problem) {
        static final NoteOutcome SAVED = new NoteOutcome(true, false, null);
        static final NoteOutcome NO_EVENT = new NoteOutcome(false, false, null);

        static NoteOutcome tooLong(final String problem) {
            return new NoteOutcome(false, true, problem);
        }
    }

    /**
     * One person's private note on a trip event, for seeding the note dialog's editor: cleaned, because the
     * editor puts it into the page as markup, and a note stored before notes were cleaned may hold anything.
     *
     * @return the note, or "" when there is none (or the event is not on this trip); never {@code null}.
     */
    public String getEventNote(final Trip trip, final String eventId, final Person.Id personId) {
        final TripEvent owned = (trip == null || eventId == null) ? null : trip.getTripEvent(eventId);
        if (owned == null || personId == null) {
            return "";
        }
        return RichTextHtml.cleanNote(owned.getPrivNotes().get(personId));
    }

    /**
     * One person's private note on an event as HTML that is safe to write out unescaped: the ONE way a page shows
     * a note it reads from the event itself ({@code admin/tripEvents.xhtml}); the itinerary rows go through
     * {@link RichTextHtml#cleanNote} too. Never evaluated: notes were EL until 2026-11 (medjugorje#116), and the stored
     * room expressions were flattened to text before that ended ({@code docs/migrations/note-el-flatten.md}).
     *
     * @return the note, or "" when there is none; never {@code null}.
     */
    public String noteHtml(final TripEvent event, final Person.Id personId) {
        return (event == null || personId == null) ? "" : RichTextHtml.cleanNote(event.getPrivNotes().get(personId));
    }

    /**
     * An event's shared notes as HTML that is safe to write out unescaped ({@link RichTextHtml#cleanEventNote}):
     * the ONE way a page shows notes it reads from the event itself ({@code trip/edit.xhtml},
     * {@code admin/tripEvents.xhtml}). Every other reader cleans them too: the itinerary rows, the shared itinerary,
     * the trip page's schedule and the REST DTOs. Stored rows are never rewritten for this (medjugorje#156): the
     * 2026-11-16 scan showed every stored note survives the clean as it renders today.
     *
     * @return the notes, or "" when there are none; never {@code null}.
     */
    public String eventNotesHtml(final TripEvent event) {
        return (event == null) ? "" : RichTextHtml.cleanEventNote(event.getNotes());
    }

    /**
     * A stored note cleaned for writing out ({@link RichTextHtml#cleanNote}), keeping "no note" as null: for the
     * REST DTO, where an absent note is an absent field. Everything that prints a note wants "" instead, so it
     * calls {@link RichTextHtml#cleanNote}, which never answers null.
     */
    public static String cleanNoteOrNull(final String stored) {
        return (stored == null) ? null : RichTextHtml.cleanNote(stored);
    }

    /** @return whether this event's participant list actually changed. */
    private boolean setParticipation(final TripEvent event, final Person.Id personId, final boolean participating) {
        final List<Person.Id> current = event.getParticipants();
        if (current.contains(personId) == participating) {
            return false;
        }
        final List<Person.Id> updated = new ArrayList<>(current);
        if (participating) {
            updated.add(personId);
        } else {
            updated.remove(personId);
        }
        event.setParticipants(updated);
        return true;
    }

    public Trip sortTripPeople(final Trip trip) {
        final List<Person.Id> sortedIdList = trip.getPeople().stream()
                        .map(id -> DAO.getInstance().getPerson(id, Cached.NO))
                        .map(opt -> opt.orElse(null))
                        .filter(Objects::nonNull)
                        .sorted()
                        .map(Person::getId)
                        .toList();
        trip.setPeople(new ArrayList<>(sortedIdList));
        return trip;
    }

    /**
     * The health page's probe ({@code health.xhtml}): whether the trip lists are loaded in the shared cache, or one
     * rebuild of them from the table succeeds. Never swallowed: a failure must fail the probe. It lists no trip, so
     * it does not depend on which organizations the probe's host reaches.
     */
    public boolean tripListsReady() {
        return DAO.getInstance().tripListsReady();
    }

    /** The active trips of the organizations this site reaches ({@link OrgSet#reachableHere}). */
    public List<Trip> getActiveTrips(final int pastDaysToCountAsActive) {
        return listed(OrgSet::reachableHere,
                TripWindow.active(LocalDateTime.now().minus(pastDaysToCountAsActive, DAYS)));
    }

    /**
     * {@code window}'s trips of {@code orgs}, cached; empty (logged) when the read fails, so a page that lists
     * trips still renders.
     */
    private static List<Trip> listed(final Supplier<OrgSet> orgs, final TripWindow window) {
        try {
            return DAO.getInstance().listTrips(orgs.get(), window, Cached.YES);
        } catch (final RuntimeException ex) {
            log.error("Failed to list trips", ex);
            return Collections.emptyList();
        }
    }

    /**
     * {@code person}'s trips among {@code orgs}, cached; empty (logged) when the read fails. The set is built
     * inside the guard: building it reads the organization registry, which can fail too.
     */
    private static List<Trip> listedFor(final Supplier<OrgSet> orgs, final Person.Id person) {
        try {
            return DAO.getInstance().listTripsForPerson(orgs.get(), person, Cached.YES);
        } catch (final RuntimeException ex) {
            log.error("Failed to list the trips of a person", ex);
            return Collections.emptyList();
        }
    }

    /**
     * The active trips the site's Trips MENU may list for this viewer -- {@link #getActiveTrips(int)} narrowed
     * by {@link #listsInMenu}. The menu still asks, per trip, whether THIS reader sees it
     * ({@code TripNavCommands.showsInMenu}); this is the tenant boundary underneath it, so an org host's menu
     * never names another tenant's trip. Not filtered by reader here: pages ask whether this list holds a trip.
     */
    public List<Trip> getMenuTrips(final int pastDaysToCountAsActive, final Person.Id userId,
            final boolean showAll) {
        final ListingScope scope = ListingScope.forSite();
        return getActiveTrips(pastDaysToCountAsActive).stream()
                .filter(trip -> listsInMenu(trip, scope))
                .toList();
    }

    /** The past trips the Trips menu may list for this viewer -- the whole-system list, site-narrowed. */
    public List<Trip> getMenuOldTrips(final Person.Id userId, final boolean showAll,
            final int pastDaysStillActive, final int limit) {
        final ListingScope scope = ListingScope.forSite();
        return getInactiveTrips(userId, true, pastDaysStillActive, limit).stream()
                .filter(trip -> listsInMenu(trip, scope))
                .toList();
    }

    /**
     * Whether a trip may appear in this site's menu. An organization's site lists only its own trips,
     * whoever is looking. A SHARED site's menus list the organizations that share it plus any hosted org its
     * page curates ({@link ListingScope#listsSiteWide}); an uncurated org with a site of its own (or one that
     * opted out of shared sites) never appears here -- not for its members, not for a site admin; they see
     * that content on the org's own site. The reader's own rule ({@code TripNavCommands.showsInMenu}: public,
     * or a trip they have a part in) still applies on top. A
     * property of the site, never a permission -- which is why the viewer is not an argument. (A site admin's
     * topbar org selector used to narrow this further; it was removed on the owner's say, 2026-11-29.)
     */
    boolean listsInMenu(final Trip trip) {
        return listsInMenu(trip, ListingScope.forSite());
    }

    /**
     * {@link #listsInMenu(Trip)} with the site's scope built by the caller: a menu list builds it ONCE, so the
     * shared page's curation is read once per list rather than once per trip.
     */
    private static boolean listsInMenu(final Trip trip, final ListingScope scope) {
        final SiteContext site = SiteContext.current();
        return site.isOrg() ? site.admits(trip.getOrgId()) : scope.listsSiteWide(trip.getOrgId());
    }

    /** A trip's detail page, site-relative: where a trip link goes unless something below says otherwise. */
    static final String DETAIL_URL = "/trip/tripDetails.jsf?trip=";

    /**
     * Where a listed trip links for this viewer: the landing page's card and the Trips menu's
     * public entries both ask here, so the two can never send the same visitor to different places.
     * <ul>
     *   <li>An EXTERNAL trip, for anyone not registered on it, goes to its own site (registration happens
     *       there).</li>
     *   <li>A viewer registered on the trip always gets this site's detail page -- the card shows their
     *       status, and the status lives here.</li>
     *   <li>On a SHARED site, the owning organization's {@link SharedSiteRegisterTarget} decides: its own site's
     *       copy of the trip page, its own site's home page, or (the default) this site's detail page. An org
     *       with no subdomain has no site to send anyone to, so it always gets the detail page.</li>
     *   <li>Everywhere else (an org's own site, the marketing host) it is the detail page.</li>
     * </ul>
     * Anonymous-safe: a null viewer looks up no registration and touches no session.
     */
    public String publicTripUrl(final Trip trip, final Person.Id viewer) {
        if (trip == null || trip.getId() == null) {
            return "/";
        }
        final boolean registered = viewer != null && org.paulsens.trip.api.Beans.get(RegistrationCommands.class)
                .isChipRegistered(trip.getId(), viewer);
        return publicTripUrlFor(trip, registered);
    }

    /**
     * {@link #publicTripUrl(Trip, Person.Id)} for a caller that already knows whether the viewer is registered.
     * Deliberately NOT a second public two-argument {@code publicTripUrl}: the pages call that name with a null
     * viewer for an anonymous visitor, and EL cannot choose between two overloads for a null argument, so every
     * page with the Trips menu failed ({@code PublicTripUrlTest} keeps the name single).
     */
    public String publicTripUrlFor(final Trip trip, final boolean registered) {
        if (trip == null || trip.getId() == null) {
            return "/";
        }
        final SiteCommands site = new SiteCommands();
        return publicTripUrl(trip, registered, SiteContext.current(), TripCommands::ownerOf, site::orgSiteUrl);
    }

    /**
     * {@link #publicTripUrlFor} for a Trip Listings section that sends every visitor to the trip's page on its
     * organization's OWN site (the section's "Trip links" property, owner 2026-12-26), whatever that organization
     * chose as its {@link SharedSiteRegisterTarget}. The section asks; the Trips menu and every other listing keep
     * the organization's own choice.
     */
    public String ownSiteTripUrlFor(final Trip trip, final boolean registered) {
        if (trip == null || trip.getId() == null) {
            return "/";
        }
        final SiteCommands site = new SiteCommands();
        return ownSiteTripUrl(trip, registered, SiteContext.current(), TripCommands::ownerOf, site::orgSiteUrl);
    }

    /**
     * {@link #ownSiteTripUrlFor} on explicit facts: the testable half. Only a SHARED site's answer differs from
     * {@link #publicTripUrl(Trip, boolean, SiteContext, java.util.function.Function,
     * java.util.function.UnaryOperator)}, and only for a hosted trip the viewer is not registered on: an external
     * trip still leaves for its own website, a registered viewer still gets this site's page (their status lives
     * here), and an organization with no site of its own has nowhere else to send anyone.
     */
    static String ownSiteTripUrl(final Trip trip, final boolean registered, final SiteContext site,
            final java.util.function.Function<String, Optional<Organization>> ownerLookup,
            final java.util.function.UnaryOperator<String> orgSiteUrl) {
        if (registered || !site.isShared() || !externalUrl(trip).isEmpty()) {
            return publicTripUrl(trip, registered, site, ownerLookup, orgSiteUrl);
        }
        return onOwnSite(trip, ownerLookup, orgSiteUrl);
    }

    /**
     * The trip's page on its organization's own site, or this site's when the organization has none. The one
     * writing of that address: a trip partner's card and an own-site listing row must open the same page.
     */
    private static String onOwnSite(final Trip trip,
            final java.util.function.Function<String, Optional<Organization>> ownerLookup,
            final java.util.function.UnaryOperator<String> orgSiteUrl) {
        return ownerLookup.apply(trip.getOrgId())
                .filter(Organization::hasOwnSite)
                .map(owner -> withSlash(orgSiteUrl.apply(owner.getSlug())) + DETAIL_URL.substring(1) + trip.getId())
                .orElse(DETAIL_URL + trip.getId());
    }

    /**
     * An external trip's own website, screened for a link: the stored URL when it is absolute http(s), else "".
     * EVERY page reads it here, and every bean through {@link #externalUrl}. The stored value is typed by a trip
     * manager, and a {@code javascript:} URL in an href would run as whoever clicks it, on a listing other
     * organizations share.
     */
    public String externalUrlOf(final Trip trip) {
        return externalUrl(trip);
    }

    /** {@link #externalUrlOf} for Java callers: the ONE screen of an external trip's stored URL. */
    public static String externalUrl(final Trip trip) {
        return trip == null || !trip.isExternal() ? "" : webAddress(trip.getNonHostedTripUrl());
    }

    /**
     * A typed link as it may reach an href: trimmed, when it starts with {@code http://} or {@code https://} and
     * holds no control character; else "". By SCHEME, not by {@code java.net.URI}'s grammar: a browser opens an
     * address with a space or a {@code |} in it, such addresses are already stored (both fields were free text),
     * and a stricter parse made them vanish. The scheme is the whole danger ({@code javascript:}); the page
     * escapes the value into its attribute.
     */
    static String webAddress(final String raw) {
        if (raw == null) {
            return "";
        }
        final String url = raw.trim();
        final int scheme = url.regionMatches(true, 0, "https://", 0, 8) ? 8
                : url.regionMatches(true, 0, "http://", 0, 7) ? 7 : -1;
        final boolean usable = scheme > 0 && url.length() > scheme && url.chars().noneMatch(Character::isISOControl);
        return usable ? url : "";
    }

    /** A flyer link as it may reach an href: a {@link #webAddress}, or a path on this site; else "". */
    static String flyerLink(final String raw) {
        final String url = raw == null ? "" : raw.trim();
        return url.startsWith("/") ? ContentRenderer.requireLinkUrl(url) : webAddress(url);
    }

    /** A trip's flyer link, screened the same way: absolute http(s) or a path on this site, else "". */
    public String flyerUrlOf(final Trip trip) {
        return trip == null ? "" : flyerLink(trip.getFlyerUrl());
    }

    /** {@link #linkProblems(Trip, String, String)} against the stored row; a null row is a trip not yet stored. */
    static List<String> linkProblems(final Trip trip, final Trip stored) {
        return linkProblems(trip, stored == null ? null : stored.getNonHostedTripUrl(),
                stored == null ? null : stored.getFlyerUrl());
    }

    /**
     * What a save refuses about a trip's two typed links; empty when both are fine, blank, or UNCHANGED from what
     * is stored. Only a changed link is judged: both fields were free text before this rule, every save of a trip
     * passes here (a paid checkout's roster write, an approval, an itinerary note), and a value saved under the
     * older rule must not make those fail. Reading is already safe for such a value ({@link #externalUrl},
     * {@link #flyerUrlOf}). The same shape as the payment From check in {@code TripsResource}.
     */
    public static List<String> linkProblems(final Trip trip, final String storedExternal,
            final String storedFlyer) {
        final List<String> problems = new ArrayList<>();
        final boolean externalChanged = trip.isExternal() && !trip.getNonHostedTripUrl().equals(storedExternal);
        if (externalChanged && externalUrl(trip).isEmpty()) {
            problems.add(Text.forKind(trip.getKind(), "feedback.tripCommands.externalUrlShape"));
        }
        final String flyer = trip.getFlyerUrl();
        if (flyer != null && !flyer.isBlank() && !flyer.equals(storedFlyer) && flyerLink(flyer).isEmpty()) {
            problems.add(Text.get("feedback.tripCommands.flyerUrlShape"));
        }
        return problems;
    }

    /**
     * Whether a trip has not started by a calendar day: the ONE "still to come" rule of the sidebar countdown and
     * the listing's featured card. Calendar days, never {@code isAfter(now)}: start dates are zone-naive and the
     * server's clock is UTC, so an instant cut ends a trip's "upcoming" the afternoon before for the Americas
     * (2026-09-19). The browser decides the viewer's own day (countdown.js).
     */
    static boolean notStartedBy(final Trip trip, final LocalDate today) {
        return trip.getStartDate() != null && !trip.getStartDate().toLocalDate().isBefore(today);
    }

    /** {@link #publicTripUrl(Trip, Person.Id)} on explicit facts: the testable half. */
    static String publicTripUrl(final Trip trip, final boolean registered, final SiteContext site,
            final java.util.function.Function<String, Optional<Organization>> ownerLookup,
            final java.util.function.UnaryOperator<String> orgSiteUrl) {
        // Screened: a stored value that is no web address falls through to the detail page.
        final String external = externalUrl(trip);
        if (!registered && !external.isEmpty()) {
            return external;
        }
        final String detail = DETAIL_URL + trip.getId();
        if (isPartnerTrip(trip, site)) {
            // A trip partner's trip on this org's own site: nothing about it is served here (ListingScope.reaches),
            // so registered or not, the visitor goes to its page on its own organization's site.
            return onOwnSite(trip, ownerLookup, orgSiteUrl);
        }
        if (registered || !site.isShared()) {
            return detail;
        }
        final Organization owner = ownerLookup.apply(trip.getOrgId()).orElse(null);
        if (owner == null || owner.getSlug() == null || owner.getSlug().isBlank()) {
            return detail;
        }
        final String home = withSlash(orgSiteUrl.apply(owner.getSlug()));
        return switch (owner.registerTarget()) {
            case ORG_HOME -> home;
            case ORG_TRIP_PAGE -> home + DETAIL_URL.substring(1) + trip.getId();
            case DETAIL_PAGE -> detail;
        };
    }

    /**
     * Whether {@code trip} is a trip partner's on {@code site}: the site is an organization's own (one that may list
     * partners, {@link ListingScope#partnerReceiver}) and the trip belongs to another organization. Only a Trip
     * Listings section ever lists such a trip there, and only a Trip Photo Albums section shows its public album.
     */
    static boolean isPartnerTrip(final Trip trip, final SiteContext site) {
        return ListingScope.partnerReceiver(site) != null && trip.getOrgId() != null && !trip.getOrgId().isBlank()
                && !site.isSiteOf(trip.getOrgId());
    }

    /** The organization that owns a trip, by its stored org id; empty for none (a legacy trip) or an unknown one. */
    static Optional<Organization> ownerOf(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return Optional.empty();
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES);
    }

    private static String withSlash(final String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    /**
     * The landing-page listing: publicly-listed trips ({@code openToPublic}), kept for
     * {@link #PUBLIC_PAST_DAYS} days after they end, oldest start date first, on the SITE the request is for
     * ({@link ListingScope}: an organization's site lists only its own trips; a shared site the orgs it
     * curates). Everything the public page, menu and sidebar show derives from this one index-cached read.
     */
    public List<Trip> getPublicTrips() {
        final ListingScope scope = ListingScope.forSite();
        return publicTripsAnywhere().stream().filter(trip -> scope.listsSiteWide(trip.getOrgId())).toList();
    }

    /**
     * Every publicly-listed trip of the orgs this site reaches: what the site-scoped views narrow further. Read
     * once per page render: the sidebar asks for it once for its languages, twice per language and once for the
     * countdown cards, each a trip-index read and a resolve of every listed trip.
     */
    private List<Trip> publicTripsAnywhere() {
        return RequestMemo.get(requestMap.get(), PUBLIC_TRIPS_MEMO,
                () -> publicTripsOf(getActiveTrips(PUBLIC_PAST_DAYS)));
    }

    /**
     * {@link #publicTripsAnywhere()} plus the public trips of the trip partners a Trip Listings section picked
     * ({@link OrgSet#tripPartnersHere}, empty off an organization's own site), read the same way: active, public,
     * soonest first. Only {@link #getPublicTripsFor} reads it, and its scope still decides each trip.
     */
    private List<Trip> publicTripsWithPartners(final PartnerPicks picks) {
        final List<Trip> partners = picks.isEmpty() ? List.of() : partnerTrips(picks);
        if (partners.isEmpty()) {
            return publicTripsAnywhere();
        }
        final Map<String, Trip> byId = new LinkedHashMap<>();
        getActiveTrips(PUBLIC_PAST_DAYS).forEach(trip -> byId.put(trip.getId(), trip));
        partners.forEach(trip -> byId.putIfAbsent(trip.getId(), trip));
        return publicTripsOf(byId.values());
    }

    /**
     * The public, active trips (soonest first) of the trip partners {@code picks} names that still grant this
     * organization's own site their trips ({@link OrgSet#tripPartnersHere}); empty on every other site. Whole
     * organizations' trips, whatever the picks narrow them to: the Trip Listings prompt offers them all, and
     * {@link ListingScope#listsInTripListing} decides each one a section shows.
     */
    public List<Trip> partnerTrips(final PartnerPicks picks) {
        return partnerTrips(picks, PUBLIC_PAST_DAYS);
    }

    /**
     * {@link #partnerTrips(PartnerPicks)} kept for {@code pastDays} after a trip ends: the read a Photo Albums
     * section shares, whose window is its own. Empty (logged) when the read fails, the partner set included
     * (building it reads organizations and picked trips), so a page that shows a partner's trips or albums still
     * draws its own.
     */
    public List<Trip> partnerTrips(final PartnerPicks picks, final int pastDays) {
        return publicTripsOf(listedOfPartners(picks, TripWindow.active(LocalDateTime.now().minusDays(pastDays))));
    }

    private static List<Trip> listedOfPartners(final PartnerPicks picks, final TripWindow window) {
        try {
            final OrgSet partners = OrgSet.tripPartnersHere(picks);
            return partners.isEmpty() ? List.of() : DAO.getInstance().listTrips(partners, window, Cached.YES);
        } catch (final RuntimeException ex) {
            log.error("Failed to list the trip partners' trips", ex);
            return List.of();
        }
    }

    private static List<Trip> publicTripsOf(final Collection<Trip> trips) {
        return trips.stream()
                .filter(trip -> Boolean.TRUE.equals(trip.getOpenToPublic()))
                .sorted(Comparator.comparing(Trip::getStartDate,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /**
     * {@link #getPublicTrips()} for one language. Takes the enum constant's name as a string so EL can pass
     * {@code lang.name()}; a trip with no stored language folds into English (the site default) rather than
     * vanishing from every section.
     */
    public List<Trip> getPublicTrips(final String language) {
        final Language wanted = parseLanguage(language);
        return publicPilgrimages().stream()
                .filter(trip -> trip.getLanguageOrDefault() == wanted)
                .toList();
    }

    /**
     * {@link #getPublicTrips()} without conferences: the pilgrimage-shaped views (the per-language sidebar lists,
     * their language sections, the countdown cards) are about travel. A conference is listed by its own page and
     * the Trips menu; the REST "open" listing keeps everything.
     */
    private List<Trip> publicPilgrimages() {
        return getPublicTrips().stream().filter(trip -> !trip.isConference()).toList();
    }

    /** The distinct languages present in {@link #getPublicTrips()}, in declaration (display) order --
     *  drives which language sections the landing page renders, so a new language appears automatically. */
    public List<Language> getPublicTripLanguages() {
        final Set<Language> present = publicPilgrimages().stream()
                .map(Trip::getLanguageOrDefault)
                .collect(Collectors.toSet());
        return Arrays.stream(Language.values()).filter(present::contains).toList();
    }

    /**
     * The sidebar's link list: {@link #getPublicTrips(String)} restricted to CFPW-hosted trips on the shared
     * site. An organization's own site links its own trips -- there is no other provider there, and the
     * CFPW badge is a shared-site notion.
     */
    public List<Trip> getPublicCfpwTrips(final String language) {
        final List<Trip> listed = getPublicTrips(language);
        return SiteContext.current().isOrg() ? listed : listed.stream().filter(Trip::isCfpw).toList();
    }

    /**
     * The pilgrimages a "Trip Listings" programmatic content instance shows: its admin-provided
     * properties (language, CFPW-only, max count, and on a shared site the curated {@code includeOrgs} list)
     * applied to the raw public listing through {@link ListingScope}. The language is the exception to the
     * permissive fallback: a blank or unknown language means English (the site default), and only
     * {@link #ANY_LANGUAGE} lists every language. Every other blank or unparsable property falls back to
     * everything the site may show -- a public page renders permissively, never errors. On an
     * ORGANIZATION's site the listing is that org's own trips, whatever the instance's {@code includeOrgs} says:
     * tenant isolation is a property of the site, not an option an editor could forget to tick. The one addition
     * there is the trip partners the section picked ({@link PartnerPicks}), each only while its organization still
     * grants this one ({@link ListingScope#listsInTripListing}, {@code docs/org-admin.md} "Trip partners").
     * Conferences are listed only when the section asks ({@link #LISTING_CONFERENCES}), and a trip partner's never:
     * the terms of a grant leave conferences out, and this filter is the one place that holds them to it.
     */
    public List<Trip> getPublicTripsFor(final ContentInstance instance) {
        if (instance == null) {
            return List.of();
        }
        final Map<String, String> values = instance.getValues();
        final ListingScope scope = ListingScope.forTripListing(values);
        final String language = values.get("language");
        final boolean anyLanguage = language != null && ANY_LANGUAGE.equals(language.trim());
        final Language wanted = parseLanguage(language);
        final SiteContext site = SiteContext.current();
        final boolean cfpwOnly = Boolean.parseBoolean(values.get("cfpwOnly")) && !site.isOrg();
        final boolean conferences = Boolean.parseBoolean(values.get(LISTING_CONFERENCES));
        final int max = parsePositive(values.get("maxCount"), Integer.MAX_VALUE);
        return publicTripsWithPartners(scope.partnerPicks()).stream()
                .filter(scope::listsInTripListing)
                .filter(trip -> anyLanguage || trip.getLanguageOrDefault() == wanted)
                .filter(trip -> !cfpwOnly || trip.isCfpw())
                .filter(trip -> !trip.isConference() || conferences && !isPartnerTrip(trip, site))
                .limit(max)
                .toList();
    }

    static int parsePositive(final String raw, final int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            final int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (final NumberFormatException ignored) {
            return fallback;
        }
    }

    /**
     * The sidebar's countdown cards: for each language, the next CFPW trip that has not started, PLUS any
     * public CFPW trip starting within {@code soonDays} -- deduped, soonest first. CFPW-only on purpose:
     * countdown cards link to the hosted trip-details page, which external pilgrimages do not have.
     */
    public List<Trip> getCountdownTrips(final int soonDays) {
        final LocalDate today = LocalDate.now();
        final LocalDateTime soon = LocalDateTime.now().plusDays(soonDays);
        // The CFPW-only cut is a shared-site notion; an organization's site counts down to its own trips.
        final boolean orgSite = SiteContext.current().isOrg();
        // The day OF the trip still counts down ("0 days until" -- the day the card matters most), and the
        // container's clock is UTC while most viewers are hours behind it: an isAfter(now) cut dropped the
        // Holy Angels card at 5 PM Pacific the day BEFORE it started (2026-09-19). So a trip stays a
        // candidate through the server day after its start date, and the browser script (mainTemplate)
        // hides a card once the VIEWER's local count goes negative.
        final List<Trip> upcoming = publicPilgrimages().stream()
                .filter(trip -> orgSite || trip.isCfpw())
                .filter(trip -> trip.getStartDate() != null
                        && !trip.getStartDate().toLocalDate().isBefore(today.minusDays(1)))
                .toList();
        final Map<Language, Trip> nextPerLanguage = new LinkedHashMap<>();
        for (final Trip trip : upcoming) {
            // "Next" of a language is one that has not started by the server's calendar; the start-day
            // trip is carried by the soon-window below, so it never hides the language's real next card.
            if (notStartedBy(trip, today)) {
                nextPerLanguage.putIfAbsent(trip.getLanguageOrDefault(), trip);
            }
        }
        return upcoming.stream()
                .filter(trip -> nextPerLanguage.containsValue(trip) || !trip.getStartDate().isAfter(soon))
                .toList();
    }

    // No server-side daysUntil: "days until" is CALENDAR-day math in the VIEWER's timezone, which only the
    // browser knows. The sidebar renders each trip's zone-naive start date (Trip.getStartDateIso) into a
    // data- attribute and a small script computes the number client-side. A server-computed count was tried
    // and read one day low for most of each day (elapsed-period truncation + the container's UTC clock).

    /** Every language the product knows, in registry order. */
    public List<Language> getLanguages() {
        return List.of(Language.values());
    }

    /**
     * The languages the trip editor offers for {@code theTrip}: English and Spanish, which every build has
     * always read, plus a language its organization's site offers, plus the trip's own. A language newer than
     * that (Croatian, added 2026-11-21) is stored only where a site has switched it on, so a rollback to a build
     * that cannot read it never meets a row it cannot parse (an unparseable trip vanishes from every list).
     */
    public List<Language> languagesFor(final Trip theTrip) {
        final List<Language> offered = new ConfigCommands().siteLanguages(theTrip == null ? null
                : theTrip.getOrganization());
        final Language own = theTrip == null ? null : theTrip.getLanguage();
        return getLanguages().stream()
                .filter(language -> language == Language.English || language == Language.Spanish
                        || offered.contains(language) || language == own)
                .toList();
    }

    /** The question types for the registration-options editor's Type menu. */
    public List<RegistrationOption.QuestionType> getQuestionTypes() {
        return List.of(RegistrationOption.QuestionType.values());
    }

    /**
     * The trip's question with this key ({@code RegistrationOption.getKey()}), or null: the choices dialog's row,
     * named by the key its opener carried in an {@code f:param}, never by a row position.
     */
    public RegistrationOption regOption(final Trip trip, final String key) {
        if (trip == null || key == null) {
            return null;
        }
        return trip.getRegOptions().stream().filter(opt -> key.equals(opt.getKey())).findFirst().orElse(null);
    }

    /** The choices dialog's "Add choice", on the edit draft; nothing persists until the page's Save. */
    public void addRegChoice(final Trip trip, final String key) {
        final RegistrationOption option = regOption(trip, key);
        if (option != null) {
            option.addChoice();
        }
    }

    /** The choices dialog's per-row "Remove", on the edit draft; answers naming the choice keep its id. */
    public void removeRegChoice(final Trip trip, final String key, final String choiceId) {
        final RegistrationOption option = regOption(trip, key);
        if (option != null && choiceId != null) {
            option.removeChoice(choiceId);
        }
    }

    // ------------------------------------------------------------------ copying another trip's questions

    /** One trip the Registration Options' "Copy from another trip" menu offers. Render-time only, never in a view. */
    public record RegOptionSource(String id, String label) {
    }

    /**
     * How many recent trips the copy menu looks through, and the most it lists: the Trip Page copy's numbers
     * ({@code TripPageCommands}), for the same reason (last year's trip, a filter box, read only once opened).
     */
    private static final int OPTION_CLONE_WINDOW = 1000;
    private static final int OPTION_CLONE_MAX = 200;

    /**
     * Whether the Registration Options' "Copy from another trip" is offered for this editor's trip: always while
     * it is being created, else unless the STORED trip has both a question and a registration (owner, 2026-12-01:
     * changing the questions after people answered them confuses them). The stored trip, not the draft, so a copy
     * that put questions into the draft can be redone with another pick.
     */
    public boolean mayCopyRegOptions(final Trip draft) {
        return draft != null && optionsReplaceable(draft.getId(), Cached.YES);
    }

    private static boolean optionsReplaceable(final String tripId, final Cached cached) {
        return optionsReplaceable(DAO.getInstance().getTrip(tripId, cached).orElse(null), tripId, cached);
    }

    /** {@link #optionsReplaceable(String, Cached)} over a stored trip already read (null: not stored). */
    private static boolean optionsReplaceable(final Trip stored, final String tripId, final Cached cached) {
        return stored == null || stored.getRegOptions().isEmpty()
                || DAO.getInstance().getRegistrations(tripId, cached).isEmpty();
    }

    /**
     * The trips whose questions {@code target}'s may be copied from: the SAME organization only (the tenancy
     * boundary: a trip with no organization offers nothing), never the trip itself, a trip with at least one
     * question, and one whose questions the caller may edit (a site admin, or its Registration Admin). Newest
     * first. Read only once the dialog has been opened ({@code viewScope.cloneOptsOpened}), and memoized per
     * request: the dialog asks four times (two panels, the menu, the Copy button), in more than one phase.
     */
    public List<RegOptionSource> regOptionSources(final Trip target) {
        if (target == null) {
            return List.of();
        }
        return RequestMemo.get("tripCommands.regOptionSources:" + target.getId(), () -> findRegOptionSources(target));
    }

    private List<RegOptionSource> findRegOptionSources(final Trip target) {
        final Caller caller = callerSource.get();
        final List<RegOptionSource> found = new ArrayList<>();
        try {
            for (final Trip trip : DAO.getInstance().listTrips(OrgSet.ofTrip(target, caller),
                    TripWindow.recent(OPTION_CLONE_WINDOW), Cached.YES)) {
                if (found.size() >= OPTION_CLONE_MAX) {
                    break;
                }
                if (mayCopyOptionsFrom(trip, target, caller)) {
                    found.add(new RegOptionSource(trip.getId(), trip.getTitle()));
                }
            }
        } catch (final RuntimeException ex) {
            log.error("Unable to list the trips whose questions trip " + target.getId() + " may copy", ex);
        }
        return List.copyOf(found);
    }

    /** {@link #regOptionSources}' rule for one trip, and the copy's own re-check of the trip it was handed. */
    private static boolean mayCopyOptionsFrom(final Trip source, final Trip target, final Caller caller) {
        return source != null && target.getOrgId() != null && target.getOrgId().equals(source.getOrgId())
                && !source.getId().equals(target.getId()) && !source.getRegOptions().isEmpty()
                && caller.has(PrivilegeCommands.REGISTRATION_ADMIN, source.getId());
    }

    /**
     * The Registration Options' "Copy from another trip": {@code draft}'s questions become a copy of
     * {@code sourceId}'s, replacing every question it had ({@link RegistrationOption#copyAs}: fresh choice ids,
     * no days). Only the editor's working copy changes, so the editor's Save keeps it and its Cancel drops it.
     * Everything the menu offered is re-checked here: the same organization, the source's questions the caller's
     * to edit, this trip's too once it is stored, and the stored trip not holding both a question and a
     * registration. The Registration Pricing policy and discount codes are not copied; a code limited to a choice
     * the copy removed is named in the message, so it can be reviewed.
     *
     * @return whether the questions are now the copy
     */
    public boolean copyRegOptions(final Trip draft, final String sourceId) {
        // Read once and handed to the check: a second read could find the source gone and throw.
        final Trip source = (draft == null || sourceId == null || sourceId.isBlank()) ? null
                : DAO.getInstance().getTrip(sourceId.trim(), Cached.NO).orElse(null);
        final Optional<String> refusal = copyOptionsRefusal(draft, sourceId, source);
        if (refusal.isPresent()) {
            PageFeedback.warn(refusal.get());
            PageFeedback.callbackParam("cloneOptsOk", false);
            return false;
        }
        final List<RegistrationOption> from = source.getRegOptions();
        final List<RegistrationOption> copies = new ArrayList<>();
        for (int i = 0; i < from.size(); i++) {
            copies.add(from.get(i).copyAs(i));
        }
        final boolean codesNameRemoved = codesNameMissingChoices(draft, copies);
        draft.setRegOptions(copies);
        log.info("Trip {} given the {} questions of trip {}", draft.getId(), copies.size(), source.getId());
        // Worded for the trip being edited ("Save the conference"); the source is named by its title only.
        PageFeedback.info(Text.forKind(draft.getKind(), codesNameRemoved
                ? "feedback.tripCommands.optionsCopiedReviewCodes" : "feedback.tripCommands.optionsCopied",
                source.getTitle()));
        PageFeedback.callbackParam("cloneOptsOk", true);
        return true;
    }

    /** Why {@link #copyRegOptions} refuses, in the editor's words; empty when the copy may go ahead. */
    private Optional<String> copyOptionsRefusal(final Trip draft, final String sourceId, final Trip source) {
        if (draft == null || sourceId == null || sourceId.isBlank()) {
            return Optional.of(Text.get("feedback.tripCommands.optionsPickTrip"));
        }
        if (source == null) {
            return Optional.of(Text.get("feedback.shared.unknownTrip"));
        }
        final Caller caller = callerSource.get();
        final Trip stored = DAO.getInstance().getTrip(draft.getId(), Cached.NO).orElse(null);
        if (!mayCopyOptionsFrom(source, draft, caller)
                || (stored != null && !caller.has(PrivilegeCommands.REGISTRATION_ADMIN, draft.getId()))) {
            return Optional.of(Text.get("feedback.tripCommands.optionsCopyRefused"));
        }
        if (!optionsReplaceable(stored, draft.getId(), Cached.NO)) {
            return Optional.of(Text.forKind(draft.getKind(), "feedback.tripCommands.optionsHaveRegistrations"));
        }
        return Optional.empty();
    }

    /** Whether one of the trip's discount codes is limited to a choice none of {@code questions} offers. */
    static boolean codesNameMissingChoices(final Trip trip, final List<RegistrationOption> questions) {
        final Set<String> kept = questions.stream().flatMap(q -> q.getChoices().stream())
                .map(OptionChoice::getId).collect(Collectors.toSet());
        return trip.getCheckout().getCodes().stream().flatMap(code -> code.getValidChoiceIds().stream())
                .anyMatch(id -> !kept.contains(id));
    }

    /** The trip editor's "Registrations managed" choice: on this site. */
    public static final String REG_HERE = "SITE";
    /** The trip editor's "Registrations managed" choice: on another website ({@link Trip#isExternal()}). */
    public static final String REG_EXTERNAL = "EXTERNAL";

    /**
     * The editor's radio value for this trip: {@link #REG_EXTERNAL} when {@link Trip#isExternal()}, else
     * {@link #REG_HERE}. Derived from the URL and never stored: "external" IS "has an external URL".
     */
    public String regHostingOf(final Trip trip) {
        return trip != null && trip.isExternal() ? REG_EXTERNAL : REG_HERE;
    }

    /**
     * Applies the editor's radio to the working copy: {@link #REG_HERE} clears the external URL and the external
     * registration count (a count only means something with a URL, and keeping it around was what let a stale
     * number linger on a trip brought back in-house); {@link #REG_EXTERNAL} leaves both for the person to fill in.
     */
    public void applyRegHosting(final Trip trip, final String choice) {
        if (trip == null || !REG_HERE.equals(choice)) {
            return;
        }
        trip.setNonHostedTripUrl(null);
        trip.setNonHostedRegNumber(null);
    }

    /**
     * Whether the editor may save: false, with a warning growl, when the radio says {@link #REG_EXTERNAL} but no
     * URL was entered. Saving that silently as a hosted trip would publish a Register button pointing here against
     * the stated choice, so the save waits for the URL or for the radio to change.
     */
    public boolean regHostingReady(final Trip trip, final String choice) {
        if (trip == null || !REG_EXTERNAL.equals(choice) || trip.isExternal()) {
            return true;
        }
        PageFeedback.warn(Text.get("feedback.tripCommands.registrationSiteNeeded"));
        return false;
    }

    /**
     * The trip editor's save of its working copy, the one sequence behind its Save buttons and every dialog that
     * saves before leaving the editor ({@code trip/edit.xhtml}): the date row folded in ({@link #applyDateSpan}),
     * the hosting choice checked ({@link #regHostingReady}), then {@link #saveTrip(Trip)}. Each exit keeps only its
     * own step after a save (where it goes), so a new check here reaches all of them.
     *
     * @return whether the trip was saved; a refusal has said why on the page
     */
    public boolean saveWorkingCopy(final Trip draft, final DateSpanForm dates, final String regHosting) {
        // The page's door, asked again of the STORED trip: the working copy's organization is whatever its editor
        // chose, and a Save is POSTable by anyone holding the view. A trip not stored yet is a create, which
        // canCreate gated when the draft was started.
        // Read ONCE, past the cache, for the door, the create branch and the merge alike: a cached copy of a
        // trip just deleted would have this Save write it back.
        final Trip stored;
        try {
            stored = draft == null || draft.getId() == null ? null
                    : DAO.getInstance().getTrip(draft.getId(), Cached.NO).orElse(null);
        } catch (final RuntimeException ex) {
            log.error("Could not read trip {} before saving its editor's copy", draft.getId(), ex);
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"));
        }
        if (stored != null && !TripEditorDoor.mayOpen(callerSource.get(), stored)) {
            PageFeedback.warn(Text.get("feedback.shared.notAllowed"));
            return false;
        }
        if (stored == null) {
            // Nothing stored under this id: a new trip, or one deleted while its editor was open. Either way
            // this Save CREATES a trip, so it takes what creating one takes, for the copy's organization and
            // kind. A row owner whose trip was deleted meanwhile must not write it back whole.
            applyDateSpan(draft, dates);
            if (!regHostingReady(draft, regHosting)) {
                return false;
            }
            if (draft == null || !canCreate(draft.getOrgId(), String.valueOf(draft.getKind()))) {
                PageFeedback.warn(Text.get("feedback.shared.notAllowed"));
                return false;
            }
            return saveTrip(draft);
        }
        // Each editor saves the rows that are theirs onto the trip as it is stored NOW. The working copy is a
        // whole trip taken when the page opened, and saving all of it would put back whatever somebody else
        // saved since: a row owner would undo the trip's editor, and the trip's editor would put back a
        // processor, a price or the chat switch its owner had just changed.
        if (!TripEditorDoor.mayEditTrip(callerSource.get(), stored)) {
            final String fromOrg = stored.getOrgId();
            final Trip own = TripEditorDoor.ownRowsOnto(callerSource.get(), draft, stored);
            final String strays = TripEditorDoor.carriedPaymentProblem(own, fromOrg);
            return strays != null ? PageFeedback.refuse(strays) : saveTrip(own);
        }
        applyDateSpan(draft, dates);
        if (!regHostingReady(draft, regHosting)) {
            return false;
        }
        final Trip merged = TripEditorDoor.othersRowsKept(callerSource.get(), draft, stored);
        final String carried = TripEditorDoor.carriedPaymentProblem(merged, stored);
        return carried != null ? PageFeedback.refuse(carried) : saveTrip(merged);
    }

    /** The staff dialog's role key for the trip's spiritual director(s) ({@link Trip#getDirectorIds()}). */
    public static final String STAFF_DIRECTOR = "director";
    /** The staff dialog's role key for the trip's coordinators ({@link Trip#getFacilitatorIds()}). */
    public static final String STAFF_COORDINATOR = "coordinator";

    /**
     * Adds a person to the working copy's staff list named by {@code role}: {@link #STAFF_DIRECTOR} or
     * {@link #STAFF_COORDINATOR}. One shared dialog serves both roles, and a jsft command script cannot read a
     * Facelets parameter, so the role rides an {@code f:param} and is dispatched here. Anything else is ignored.
     */
    public void addStaff(final Trip trip, final String role, final Person.Id personId) {
        if (trip == null || personId == null) {
            return;
        }
        if (STAFF_DIRECTOR.equals(role)) {
            trip.addDirectorId(personId);
        } else if (STAFF_COORDINATOR.equals(role)) {
            trip.addFacilitatorId(personId);
        }
    }

    /** The inverse of {@link #addStaff}. */
    public void removeStaff(final Trip trip, final String role, final Person.Id personId) {
        if (trip == null || personId == null) {
            return;
        }
        if (STAFF_DIRECTOR.equals(role)) {
            trip.removeDirectorId(personId);
        } else if (STAFF_COORDINATOR.equals(role)) {
            trip.removeFacilitatorId(personId);
        }
    }

    /** The kinds a trip can be, for the trip editors' Kind menu (pilgrimage first, the default). */
    public List<TripKind> getTripKinds() {
        return List.of(TripKind.values());
    }

    /** Whether the signed-in user may start a new trip of this kind ({@code CONFERENCE}, else a trip) for the org. */
    public boolean canCreate(final String orgId, final String kind) {
        return isConferenceKind(kind) ? orgSource.get().canCreateConferenceFor(orgId)
                : orgSource.get().canCreateTripFor(orgId);
    }

    /**
     * The Kind menu's choices for THIS trip: every kind to whoever may create a conference for its org, else only
     * the kind it has -- a trip editor neither makes nor unmakes a conference (docs/conference.md, "Access").
     */
    public List<TripKind> tripKindsFor(final Trip trip) {
        if (trip == null || canChooseKind(trip)) {
            return getTripKinds();
        }
        return List.of(trip.getKind());
    }

    /**
     * Whether the trip editor shows its Kind row at all: only to whoever may create a conference for the trip's org,
     * the one person the menu offers a choice. To anyone else it would be a one-item menu, so it is left out.
     */
    public boolean canChooseKind(final Trip trip) {
        return trip != null && orgSource.get().canCreateConferenceFor(trip.getOrgId());
    }

    /**
     * Whether saving {@code trip} may change whether it is a conference: always when it does not (the stored kind
     * and the new one agree, or neither is a conference), else only for {@code canCreateConferenceFor}. The stored
     * row is read fresh: the caller's copy is the edited one.
     */
    boolean mayChangeKind(final Trip trip, final OrgCommands org) {
        final TripKind stored = storedKind(trip);
        if (stored == trip.getKind() || stored != TripKind.CONFERENCE && !trip.isConference()) {
            return true;
        }
        return (org == null ? orgSource.get() : org).canCreateConferenceFor(trip.getOrgId());
    }

    /**
     * The trip's kind as stored (a new trip: PILGRIMAGE). An unreadable store tells nothing: a conference save then
     * needs the grant (null), and any other save goes on to fail, or not, through saveTrip's own guards.
     */
    private static TripKind storedKind(final Trip trip) {
        try {
            return DAO.getInstance().getTrip(trip.getId(), Cached.NO).map(Trip::getKind).orElse(TripKind.PILGRIMAGE);
        } catch (final RuntimeException ex) {
            log.warn("Could not read trip {} to compare its kind", trip.getId(), ex);
            return trip.isConference() ? null : trip.getKind();
        }
    }

    private static boolean isConferenceKind(final String kind) {
        return kind != null && TripKind.CONFERENCE.name().equalsIgnoreCase(kind.trim());
    }

    /** A stored or requested language name, English for none or one this build does not know. */
    private static Language parseLanguage(final String language) {
        return Language.named(language == null ? null : language.trim()).orElse(Language.English);
    }

    /**
     * Inactive (past) trips. Admins get every past trip capped at {@code limit} (most recent first); non-admins get
     * only their own past trips. {@code limit} is supplied by the caller (e.g. the menu page) so it is configurable
     * without a code change; non-positive means no cap.
     */
    public List<Trip> getInactiveTrips(
            final Person.Id userId, final boolean isAdmin, final int pastDaysStillActive, final int limit) {
        final LocalDateTime cutoff = LocalDateTime.now().minus(pastDaysStillActive, DAYS);
        if (isAdmin) {
            return listed(OrgSet::reachableHere, TripWindow.inactive(cutoff, limit));
        }
        return getTripsForUser(userId).stream()
                .filter(trip -> trip.getEndDate() != null && trip.getEndDate().isBefore(cutoff))
                .sorted(NEWEST_FIRST)
                .limit(limit > 0 ? limit : Long.MAX_VALUE)
                .toList();
    }

    /**
     * The {@code limit} most-recently-ending trips (admin pickers), served from the trip index -- not a full-table
     * scan. Callers (e.g. XHTML dropdowns) pass the cap so it is configurable without a code change.
     */
    public List<Trip> getRecentTrips(final int limit) {
        return listed(OrgSet::reachableHere, TripWindow.recent(limit));
    }

    /**
     * The trips a trip PICKER on a page gated by {@code privilege} may offer the signed-in caller, newest first.
     * A site admin gets {@link #getRecentTrips} (the privilege editors are a site admin's); anyone else gets
     * only the recent trips on which they hold the trip-scoped {@code privilege} themselves (the group
     * transaction editor's {@code tripFinAdmin}). No site-wide privilege lists every trip.
     * Organization is the tenancy boundary and a picker is a read path: listing the whole site let one org's
     * trip Finance Admin read every sharing tenant's trip titles, and through a picked trip, its roster (review
     * 2026-11-14). Like {@code OrgCommands.mailableTrips} the filter runs over the recent {@code limit}, so a
     * non-admin's trip older than that is not listed (the group editor still offers the trip it was opened for:
     * {@link #getRecentTripsWith}). A null or unknown privilege offers a non-admin nothing.
     */
    public List<Trip> getRecentTripsFor(final String privilege, final int limit) {
        final List<Trip> recent = getRecentTrips(limit);
        final Caller caller = callerSource.get();
        if (caller.isSiteAdmin()) {
            return recent;
        }
        return recent.stream().filter(trip -> holdsOnTrip(caller, privilege, trip.getId())).toList();
    }

    /**
     * {@link #getRecentTripsFor} plus, first, the trip the picker was OPENED for when that list does not reach
     * it. A {@code p:selectOneMenu} whose value is not among its items renders with its FIRST option selected
     * and posts that option back, so the group transaction editor, opened for a trip older than the recent
     * {@code limit}, saved the group with no trip and (on an edit) unbound it from the trip it was on.
     *
     * <p>Callers pass the id their page PINNED when it opened (a view scalar set once, {@code
     * viewScope.openedTripId}), never the menu's own live value: JSF rebuilds the items at decode to validate the
     * submitted value, and items keyed on the live value lost the opened trip as soon as the menu moved off it,
     * so picking it again failed validation ("Value is not valid"), and so did every Save after. A null or blank
     * id and the pages' {@code "none"} row add nothing without a lookup; an unknown or out-of-site id, or a trip
     * the caller may not pick ({@link #getPickableTrip}), adds nothing either.
     */
    public List<Trip> getRecentTripsWith(final String privilege, final int limit, final String pinnedId) {
        return withPinned(getRecentTripsFor(privilege, limit), privilege, pinnedId);
    }

    /**
     * The trips a person is on ({@link #getTripsForUser}) plus, first, the trip their transaction was OPENED on
     * when they are no longer on it (a withdrawn traveler's row stays on its trip's books): the single-person
     * transaction editor's Trip menu, pinned exactly as {@link #getRecentTripsWith} pins the group editor's.
     * The page used to build this list in its script and test membership with an EL stream, whose
     * {@code anyMatch} answers EL's own Optional and cannot be coerced to a boolean attribute (every render of
     * the editor was an HTTP 500).
     */
    public List<Trip> getTripsForUserWith(final Person.Id userId, final String privilege, final String pinnedId) {
        return withPinned(userId == null ? List.of() : getTripsForUser(userId), privilege, pinnedId);
    }

    /**
     * Whether a Trip menu whose items are {@code options} lists {@code tripId}: what decides if the menu still
     * needs its "Choose a trip" row. False for no trip at all and for a trip the items omit, so such a menu
     * posts NO trip (which Save refuses) rather than its first real one.
     */
    public boolean listsTrip(final Collection<Trip> options, final String tripId) {
        return options != null && !TransactionsCommands.isNoTrip(tripId)
                && options.stream().anyMatch(trip -> tripId.equals(trip.getId()));
    }

    /** {@code listed}, with the pinned trip first when the list lacks it and the caller may pick it. */
    private List<Trip> withPinned(final List<Trip> listed, final String privilege, final String pinnedId) {
        if (TransactionsCommands.isNoTrip(pinnedId) || listsTrip(listed, pinnedId)) {
            return listed;
        }
        final Trip pinned = getPickableTrip(privilege, pinnedId);
        if (!pinnedId.equals(pinned.getId())) {
            return listed;
        }
        final List<Trip> choices = new ArrayList<>(listed.size() + 1);
        choices.add(pinned);
        choices.addAll(listed);
        return choices;
    }

    /**
     * The trip a picker gated by {@code privilege} picked, or the blank trip (no people, no events) when the
     * caller may not pick it under {@link #getRecentTripsFor}'s rule, or it is unknown or out of site. A picked
     * trip's roster and events load through this: the menu's validation already refuses an id it did not list,
     * and this refuses it again for whatever reaches a trip id another way.
     */
    public Trip getPickableTrip(final String privilege, final String tripId) {
        final Caller caller = callerSource.get();
        if (TransactionsCommands.isNoTrip(tripId)
                || !(caller.isSiteAdmin() || holdsOnTrip(caller, privilege, tripId))) {
            return Trip.builder().build();
        }
        return getTrip(tripId);
    }

    /**
     * The recent trips of the organizations whose people data the signed-in viewer may see ({@link PeopleReach}:
     * those they hold {@code peopleAdmin} in), in display order; a site admin gets {@link
     * #getRecentTrips}. For the admin person page's Registrations list, whose gate is per subject: an org's people
     * admin opening a member who also belongs to another organization read the titles of that organization's trips
     * (owner decision 2026-11-14). Read from those organizations' own indexes, exact like {@link #getTripsForOrg},
     * and site-gated like every list here. Nobody signed in, or a viewer with no such organization, gets nothing.
     */
    public List<Trip> getRecentTripsInPeopleReach(final int limit) {
        final PeopleReach reach = PeopleReach.of(orgSource.get());
        if (reach.isEverything()) {
            return getRecentTrips(limit);
        }
        if (reach.isNone()) {
            return List.of();
        }
        return listed(() -> OrgSet.peopleReach(orgSource.get()).intersect(OrgSet.reachableHere()),
                TripWindow.recent(limit));
    }

    /**
     * {@link #getTripsForUser} narrowed by {@link PeopleReach}, the rule of {@link #getRecentTripsInPeopleReach};
     * a site admin gets them all. THE list of "this person's trips the viewer may see" on the admin people pages:
     * the admin person page's Trips list and the People page's Trips column (Manage People's merge comparison
     * lists {@link #getTripsForUserInPeopleReachOnAnySite}, of which this is the site-gated part). The subject's
     * rosters may include another organization's trips, which are not an org people admin's to read (owner
     * decision 2026-11-14), and like every trip list here it is site-gated, so a hosted organization's trip,
     * whose link would open blank on this host, is not listed either. A null id (an empty page row) gets nothing.
     */
    public List<Trip> getTripsForUserInPeopleReach(final Person.Id userId) {
        return userId == null ? List.of()
                : listedFor(() -> OrgSet.peopleReach(orgSource.get()).intersect(OrgSet.reachableHere()),
                        userId);
    }

    /**
     * {@link #getTripsForUserInPeopleReach} WITHOUT the site gate: the same people reach, whatever site each trip
     * lists on. For Manage People's merge comparison only, where a person's trips are the evidence for which of two
     * records to keep: site-gated, a record whose only trips belong to an organization hosted on its own domain
     * looked unused on the shared host, and a site admin could discard it (review 2026-11-15). The page links
     * only the trips {@link #reachesThisSite} and names the others as plain text, since their links would open
     * blank here. Every other admin people page lists the site-gated set.
     */
    public List<Trip> getTripsForUserInPeopleReachOnAnySite(final Person.Id userId) {
        if (userId == null) {
            return List.of();
        }
        return listedFor(() -> OrgSet.peopleReach(orgSource.get()), userId);
    }

    /** Whether this request's site serves pages about {@code trip} ({@link #reachesHere}), for a page's links. */
    public boolean reachesThisSite(final Trip trip) {
        return trip != null && reachesHere(trip);
    }

    /** Whether the caller holds the trip-scoped {@code privilege} on this trip. */
    private static boolean holdsOnTrip(final Caller caller, final String privilege, final String tripId) {
        return privilege != null && PrivilegeCommands.TRIP_SCOPED_BASES.contains(privilege)
                && caller.has(privilege, tripId);
    }

    /**
     * The trip by id, or a blank trip (fresh id, null title) when there is no such trip -- OR when the site
     * this request is for does not reach it ({@link #reachesHere}): a hosted organization's trip on the
     * shared site, another org's trip on an org site. Pages prove existence with {@code id.equals(...)} /
     * {@code title == null} and REST with {@code BaseResource.findTrip}, so one gate here makes an
     * out-of-site trip behave exactly like an unknown one everywhere those read through.
     */
    public Trip getTrip(final String id) {
        try {
            return hereOrBlank(DAO.getInstance().getTrip(id, Cached.YES).orElse(null));
        } catch (final RuntimeException ex) {
            log.error("Failed to get trip '" + id + "'!", ex);
            return Trip.builder().build();
        }
    }

    /**
     * The trip an EDIT page seeds its working draft from ({@code TripEditDrafts}), always read fresh: the
     * draft becomes the save payload wholesale, so seeding it from the near-cache would let a stale copy
     * overwrite fields somebody else just changed. Display resolution stays on {@link #getTrip}; the site
     * gate is the same.
     */
    public Trip getTripForEdit(final String id) {
        try {
            return hereOrBlank(DAO.getInstance().getTrip(id, Cached.NO).orElse(null));
        } catch (final RuntimeException ex) {
            log.error("Failed to get trip '" + id + "' for editing!", ex);
            return Trip.builder().build();
        }
    }

    /**
     * Whether the site this request is for serves pages about this trip -- {@code ListingScope.reaches}
     * on the trip's org: an org site reaches only its own trips, a shared site the orgs it lists (its
     * sharing tenants, org-less legacy trips, and a hosted org only while the shared page curates it).
     * Everything is reachable off a bound request (mail, digests, schedulers). Every trip READ on this
     * bean applies it, so lists never offer what {@link #getTrip} would then answer blank -- with ONE named
     * exception: {@link #getTripsForUserInPeopleReachOnAnySite}, the merge comparison, which must see a person's
     * trips on every site and links only what {@link #reachesThisSite} allows.
     */
    static boolean reachesHere(final Trip trip) {
        return ListingScope.reachable(trip.getOrgId());
    }

    private static Trip hereOrBlank(final Trip trip) {
        return trip == null || !reachesHere(trip) ? Trip.builder().build() : trip;
    }

    public Trip getBoundTrip(final String id, final String bindingType) {
        return getBind().getBoundThing(id, bindingType, BindingType.TRIP, this::getTrip);
    }

    public TripEvent getBoundTripEvent(final String id, final String bindingType) {
        return getBind().getBoundThing(id, bindingType, BindingType.TRIP_EVENT, this::getTripEvent);
    }

    /**
     * This is used to help determine the correct trip to show for the particular user. The chosen trip depends on the
     * user's permissions, what trips they are part of, and whether they already have the trip they need.
     *
     * <p>An explicit {@code tripId} names ONE trip: the answer is that trip or {@code null}, never a substitute.
     * Until 2026-09-20 a refused id fell through to the "anything you can see" ladder below, so a person asking
     * for a trip they could not open was silently shown a different one -- a moderator testing a member's
     * access could not tell "refused" from "allowed", a stale bookmark opened a random trip, and a chat URL
     * could land someone in the wrong conversation. The ladder is for the pages that ask with NO id (a menu
     * link, the "last trip visited" landing, the profile's current-trip card); see {@link #noTripUrl}.
     *
     * <p>The ladder's last rung, "a trip they could join", offers only trips that are shown on the homepage
     * ({@code openToPublic}). An unlisted trip is private by not being advertised, and choosing it for someone
     * who named no trip advertises it.
     *
     * @param currTrip  The resolved trip, which may already be calculated, if supplied this will be returned.
     * @param userId    The userId.
     * @param tripId    The desired tripId -- returned if it exists on this site and the user may see it, else null.
     * @param showAll   True if the user is an admin (can see all).
     *
     * @return  The trip to display, or null if the user should not see any trips.
     */
    public Trip getTripForUser(final Trip currTrip, final Person.Id userId, final Boolean showAll,
            final String tripId) {
        Trip result;
        if (canSeeTrip(currTrip, userId, showAll) && !isBlankAnswer(currTrip)) {
            result = currTrip;                          // Use current trip
        } else if ((tripId != null) && !tripId.isBlank()) {
            // Requested trip, or nothing: findTrip is null for an unknown id and for a trip this host does not
            // reach, and canSeeTrip is false for a stranger -- all three are a refusal, not a reason to guess.
            final Trip requested = findTrip(tripId);
            result = canSeeTrip(requested, userId, showAll) ? requested : null;
        } else {
            // Anything the user can see... or null. The user's own trips come from the reverse index (unbounded
            // per user); the admin "see any trip" and joinable fallbacks only need recent trips (joinable trips
            // start in the future, so they are always among the most recent).
            result = findTrip(getTripsForUser(userId), userId, false); // Try w/o considering admin privs
            if (result == null && showAll) {
                result = findTrip(getRecentTrips(RECENT_TRIP_LIMIT), userId, showAll);
            }
            if (result == null) {
                // See if there's anything they can join -- among the LISTED trips only. An unlisted trip stays
                // reachable by its own link (the explicit-id branch above, and the public trip page), but the
                // site must never volunteer one: a family manager who switched to a member with no trip was
                // sent straight to the registration form of an unlisted trip, and registered her for it
                // (2026-11-29). canJoin itself still ignores the flag: Approve asks it for invite-only trips.
                result = getRecentTrips(RECENT_TRIP_LIMIT).stream()
                        .filter(trip -> Boolean.TRUE.equals(trip.getOpenToPublic()) && trip.canJoin(userId))
                        .findFirst().orElse(null);
            }
        }
        return result;
    }

    /**
     * Where a page sends someone {@link #getTripForUser} answered {@code null} for: their own profile page, with
     * the refusal SAID when they had asked for a trip by id. A page that asked with no id (nothing to show yet)
     * lands there quietly, as before. The message is the same for an unknown id, a stranger's request and a trip
     * another host serves: the page cannot tell them apart without a second lookup, and a person who cannot
     * open a trip has no business learning which of the three it was.
     *
     * @param personId          The signed-in person (the profile to land on).
     * @param requestedTripId   The {@code ?trip=} that was refused, or null when none was given.
     */
    public String noTripUrl(final Person.Id personId, final String requestedTripId) {
        final String base = "/account/person.jsf?id=" + (personId == null ? "" : personId.getValue());
        if (requestedTripId == null || requestedTripId.isBlank()) {
            return base;
        }
        return base + "&error=" + URLEncoder.encode(
                Text.get("feedback.tripCommands.noTripAccess"), StandardCharsets.UTF_8);
    }

    /**
     * Whether this is the bean convention's "no such trip" answer ({@link #getTrip} on a miss or an
     * out-of-site trip): a page passes it straight back in as {@code currTrip} after reading
     * {@code sessionScope.lastTripId}, and an admin "can see" any trip -- so without this the site's
     * "current trip" would be the blank one instead of the next trip the site actually lists. Recognized by
     * its minted id, which nothing ever stored (a title can legitimately be missing; an unstored id cannot).
     */
    private boolean isBlankAnswer(final Trip trip) {
        return findTrip(trip.getId()) == null;
    }

    /** The ids of these events, in order -- the view-held SCALAR anchor for frozen-order row resolution. */
    public List<String> eventIdsOf(final List<TripEvent> events) {
        final List<String> ids = new ArrayList<>();
        if (events != null) {
            for (final TripEvent event : events) {
                ids.add(event.getId());
            }
        }
        return ids;
    }

    /**
     * The trip's CURRENT copies of the given events, in the FROZEN order (vanished ids are skipped): a
     * cell-editing table binds straight into its row objects, so decode must see the same row at the same
     * position the render produced -- which a per-request derive alone cannot promise once the trip's
     * event list changes underneath the open view.
     */
    public List<TripEvent> eventsForFrozenIds(final Trip trip, final List<String> ids) {
        final List<TripEvent> events = new ArrayList<>();
        if (trip == null || ids == null) {
            return events;
        }
        for (final String id : ids) {
            for (final TripEvent event : trip.getTripEvents()) {
                if (event.getId().equals(id)) {
                    events.add(event);
                    break;
                }
            }
        }
        return events;
    }

    /** The stored row as a save finds it: there, absent (a trip not yet stored), or UNREADABLE just now. */
    record PreRead(Trip stored, boolean readable) {
    }

    /**
     * The read of the stored row before a save, uncached because a cached row can trail a picture upload. "No such
     * row" and "the read failed" are different answers: the first is a new trip, whose links are all judged; the
     * second judges no link and counts as an existing trip that keeps the pictures as sent. Package-private so a
     * test can make the read fail.
     */
    PreRead preRead(final String tripId) {
        if (tripId == null) {
            return new PreRead(null, true);
        }
        try {
            return new PreRead(DAO.getInstance().getTrip(tripId, Cached.NO).orElse(null), true);
        } catch (final RuntimeException ex) {
            log.warn("Could not read trip {} before saving it; its links are not judged and it keeps the pictures"
                    + " as sent", tripId, ex);
            return new PreRead(null, false);
        }
    }

    /**
     * This person's {@code limit} most recent trips (by start date, newest first) -- the profile page's
     * family section shows each member's recent travel at a glance. Roster membership only; upcoming trips
     * sort first because they have the latest start dates, which is the order a "recent trips" list reads
     * naturally in.
     */
    public List<Trip> recentTripsFor(final Person.Id userId, final int limit) {
        return getTripsForUser(userId).stream()
                .filter(trip -> trip.getStartDate() != null)
                .sorted(NEWEST_FIRST)
                .limit(limit > 0 ? limit : 5)
                .toList();
    }

    /**
     * The trips whose roster holds this person, among the organizations this site reaches and that the signed-in
     * caller may read this person's trips in ({@link OrgSet#ofPerson}: all of the person's own for themselves,
     * their household and a site admin; an org's staff only that org's).
     */
    public List<Trip> getTripsForUser(final Person.Id userId) {
        return userId == null ? List.of()
                : listedFor(() -> OrgSet.ofPerson(userId, listCaller()).intersect(OrgSet.reachableHere()),
                        userId);
    }

    /**
     * Who is reading a person's trips: this bean's caller, or off a Faces request (a REST call, session or bearer,
     * where {@code Caller.current()} finds nobody) the caller the request itself is bound to. Never a CDI lookup,
     * so a list read works wherever this bean is constructed.
     */
    private Caller listCaller() {
        final Caller own = callerSource.get();
        return (own != null && own.isAuthenticated()) ? own : Caller.bound();
    }

    public TripEvent getTripEvent(final String eventId) {
        try {
            return DAO.getInstance().getTripEvent(eventId, Cached.YES);
        } catch (final RuntimeException ex) {
            return logAndReturn(ex, null);
        }
    }

    // This only works for flights
    public LocalDateTime getLodgingArrivalDate(final Collection<TripEvent> events, final TripEvent lodgingEvent) {
        if (events == null || lodgingEvent == null) {
            return null;
        }
        final List<TripEvent> sorted = new ArrayList<>(
                events.stream().filter(e -> e.getType() == TripEvent.Type.FLIGHT).toList());
        sorted.sort(Comparator.comparing(TripEvent::getEnd));
        if (sorted.isEmpty()) {
            return null;
        }
        LocalDateTime result = sorted.get(0).getEnd();
        for (final TripEvent te : sorted) {
            if (te.getType() != TripEvent.Type.FLIGHT) {
                continue;
            }
            final LocalDateTime teEnd = te.getEnd();
            if (teEnd.isBefore(lodgingEvent.getEnd()) && teEnd.isAfter(result)
                    // This tries to guess arrival based on layovers < 36 hours (not perfect)
                    && Duration.between(result, te.getStart()).toHours() < 36) {
                result = teEnd;
            }
        }
        return result;
    }

    // This only works for flights
    public LocalDateTime getLodgingDepartureDate(final Collection<TripEvent> events, final TripEvent lodgingEvent) {
        if (events == null || events.isEmpty() || lodgingEvent == null) {
            return null;
        }
        // Backup 4 hours in case we're slightly past midnight
        final LocalDateTime lodgingStart = getLodgingArrivalDate(events, lodgingEvent);
        // Default to staying the whole time
        LocalDateTime result = lodgingEvent.getEnd();
        for (final TripEvent te : events) {
            if (te.getType() != TripEvent.Type.FLIGHT) {
                continue;
            }
            final LocalDateTime flight = te.getStart();
            if (flight.isBefore(result) && flight.isAfter(lodgingStart)) {
                // Soonest flight we've seen after we've arrived
                result = flight;
            }
        }
        return result;
    }

    public long getLodgingDays(final LocalDateTime start, final LocalDateTime end) {
        if (start == null || end == null) {
            return -1L;
        }
        final LocalDateTime adjustedStart = ((start.getHour() < 4) ? start.minusHours(4) : start).truncatedTo(DAYS);
        final LocalDateTime adjustedEnd = end.truncatedTo(DAYS);
        return Duration.between(adjustedStart, adjustedEnd).toDays();
    }

    /**
     * This findTrip method looks for any trip the user can see. It's the last resort way to resolve the trip to show
     * the user.
     * @param trips     All the possible trips.
     * @param userId    The userId.
     * @param showAll   True if an admin (admins can see everything).
     * @return  The trip to show the user, if any. {@code null} if none.
     */
    private Trip findTrip(final List<Trip> trips, final Person.Id userId, final Boolean showAll) {
        if (trips == null) {
            return null;
        }
        final List<Trip> ans = trips.stream().filter(t -> canSeeTrip(t, userId, showAll)).collect(Collectors.toList());
        return ans.isEmpty() ? null : getFirstActiveOrLastTrip(ans);
    }

    /**
     *  This method requires a non-null, non-empty List of trips. It will return the first active trip. If none
     *  exist, it will return the last trip in the list (typically the last trip that started).
     */
    private Trip getFirstActiveOrLastTrip(final List<Trip> trips) {
        final List<Trip> active = filterActiveTrips(trips, 0);
        return active.isEmpty() ? trips.get(trips.size() - 1) : active.get(0);
    }

    private List<Trip> filterActiveTrips(final List<Trip> trips, final int pastDaysToCountAsActive) {
        final LocalDateTime cutoff = LocalDateTime.now().minusDays(pastDaysToCountAsActive);
        return trips.stream()
                .filter(trip -> trip.getEndDate().isAfter(cutoff))
                .collect(Collectors.toList());
    }

    /**
     * This findTrip method looks for a specific Trip by id. Only used for the
     * {@link #getTripForUser(Trip, Person.Id, Boolean, String)} method.
     *
     * @param tripId    The trip id.
     * @return The trip or null if not found.
     */
    private Trip findTrip(final String tripId) {
        final Trip trip = DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        return trip == null || !reachesHere(trip) ? null : trip;
    }

    /**
     * Ensures the trip either contains the person, or the person is an admin.
     * @param trip      The trip to check.
     * @param userId    The userId to check.
     * @param priv      The user's privileges.
     * @return  True if the user is allowed to see this Trip.
     */
    private boolean canSeeTrip(final Trip trip, final Person.Id userId, final Boolean priv) {
        if ((trip == null) || (userId == null)) {
            return false;
        }
        return trip.getPeople().contains(userId) || ((priv != null) && priv)
                || managesSomeoneOn(trip, userId);
    }

    /**
     * Whether this person may open the trip's member pages (the Overview, To-dos): on the roster, or managing
     * someone who is. The SAME rule those pages refuse by ({@link #getTripForUser}), exposed so the trip
     * navigation ({@code TripNavCommands}) offers exactly the pages that will open. The old tab strip once asked
     * the chat's wider question ({@code ChatCommands.isTripMember}: anyone in a family with someone on the trip),
     * so a family member whose own registration was cancelled still saw Contacts and To do's, and both answered
     * "That trip is not available to you" (2026-10-28). Privilege holders are the caller's to add, as the pages
     * do.
     */
    public boolean seesMemberPages(final Trip trip, final Person.Id userId) {
        return canSeeTrip(trip, userId, false);
    }

    /**
     * The family case the old FIXME declined: a parent whose kid is on the trip -- but not themselves -- may
     * see the trip. Resolved through {@code managedUsers} (kept in sync from the family row), so admin-granted
     * visibility rides along identically. Public because the REST trip reads apply the same rule
     * ({@code TripsResource.canRead}); the app's "acting as" would otherwise 403 a manager without a seat.
     */
    public boolean managesSomeoneOn(final Trip trip, final Person.Id userId) {
        final Person person = PersonCommands.getPersonCommands().getPerson(userId);
        if (trip == null || person == null) {
            return false;
        }
        for (final Person.Id managedId : person.getManagedUsers()) {
            if (trip.getPeople().contains(managedId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a trip-scoped privilege on {@code trip} reaches this person: they are on its roster, or hold a
     * registration there that is not NOT_REGISTERED (a Pending traveler is not on the roster yet, and they
     * are exactly whom the trip's staff work on). Without this bound a role on ONE trip read as a role over
     * everybody: any trip id the caller managed raised their view of a stranger's record, and their finance
     * role wrote charges on people who had nothing to do with the trip (audit 2026-11-11). The registration
     * is read fresh because the answer authorizes.
     */
    public boolean personIsOnTrip(final String tripId, final Person.Id personId) {
        if (tripId == null || tripId.isBlank() || personId == null) {
            return false;
        }
        return isOnTrip(DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null), personId);
    }

    /** {@link #personIsOnTrip} over a trip already in hand. */
    public static boolean isOnTrip(final Trip trip, final Person.Id personId) {
        if (trip == null || trip.getId() == null || personId == null) {
            return false;
        }
        if (trip.getPeople().contains(personId)) {
            return true;
        }
        return DAO.getInstance().getRegistration(trip.getId(), personId, Cached.NO)
                .map(reg -> reg.getStatus() != Registration.Status.NOT_REGISTERED)
                .orElse(false);
    }

    public BindingCommands getBind() {
        if (bind == null) {
            log.warn("Did not getting BindingCommands injected!");
            bind = new BindingCommands();
        }
        return bind;
    }

    private <T> T logAndReturn(final Throwable ex, final T result) {
        log.warn("Exception!", ex);
        return result;
    }
}
