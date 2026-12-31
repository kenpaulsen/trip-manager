package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.util.Util;

/**
 * Who may open the trip editor ({@code trip/edit.xhtml}), and who may change the trip itself there
 * ({@code docs/org-admin.md}, "The trip editor's door").
 *
 * <p>The editor holds rows that answer to different grants: Registration Options and Pricing to the trip's
 * Registration Admin, Required Documents to its Registration Admin or Trip Manager, Payment Settings to the
 * organization's Payments Admin, the chat switch to the trip's Chat Moderator, and everything else (dates, staff,
 * flyer, language, destination, events, pictures)
 * to its Trip Manager. The door admits whoever holds a row ({@link #mayOpen}), since a row on a page its
 * owner cannot open is no grant at all; the rows with no role of their own answer to {@link #mayEditTrip}.
 *
 * <p>An admin of the trip's organization opens the editor too, for the two things there that are an admin's and
 * nobody else's: the Trip roles panel ({@code OrgCommands.setTripRole}) and, for an admin of both organizations,
 * the Organization row that moves the trip ({@link #mayMove}). Being an admin edits no other row: the trip's own
 * rows take Trip Manager, like anybody's.
 *
 * <p>Always asked of the STORED trip: a working copy carries whatever organization its editor chose.
 */
@Named("tripDoor")
@ApplicationScoped
public class TripEditorDoor {

    /** The request memo of the caller {@link #manageUrl} asks about, once for a table of trips. */
    private static final String CALLER_MEMO = "tripDoor.caller";

    /** The trip roles that own a row of the editor. */
    private static final List<String> ROW_ROLES = List.of(PrivilegeCommands.TRIP_MGR,
            PrivilegeCommands.REGISTRATION_ADMIN, PrivilegeCommands.CHAT_MGR);

    private final Supplier<Caller> callerSource;

    public TripEditorDoor() {
        this(Caller::current);
    }

    /** Test seam: {@code Caller.current()} needs a FacesContext. */
    TripEditorDoor(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
    }

    /** Whether the signed-in user may open the editor of this stored trip. */
    public boolean mayOpen(final Trip stored) {
        return mayOpen(callerSource.get(), stored);
    }

    /** Whether the signed-in user may change the trip itself: the rows no narrower role owns. */
    public boolean mayEditTrip(final Trip stored) {
        return mayEditTrip(callerSource.get(), stored);
    }

    /**
     * Whether the trip roles the signed-in user holds NOW would draw the editor's Trip Info box differently from
     * how this request drew it: asked by the editor's role commands after they save, to decide whether the page
     * must be loaded again. {@code drawn} is the box as the request drew it; {@code drawnWhatever} is true when a
     * row is theirs whatever role they hold on the trip (a site admin, the organization's Payments Admin, an admin
     * with an organization to move the trip to), so no role change takes the box away or brings it.
     *
     * <p>Read from the privilege store, never through the request's {@link Caller}: its answers were worked out
     * before the command ran and are kept for the request.
     */
    public boolean boxChanged(final String tripId, final boolean drawn, final boolean drawnWhatever) {
        final Caller caller = callerSource.get();
        if (drawnWhatever || caller == null || !caller.isAuthenticated() || Util.isBlank(tripId)) {
            return false;
        }
        final PrivilegeCommands stored = new PrivilegeCommands();
        return drawn != ROW_ROLES.stream().anyMatch(base -> stored.check(base, tripId, caller.personId()));
    }

    /**
     * Where the organization's Trips page sends this person for one of its trips: the editor when it opens for
     * them, the trip's ledger for somebody who only reads its money (an Org Finance Viewer), else its Details
     * page, which refuses nobody.
     */
    public String manageUrl(final Trip stored) {
        if (stored == null || stored.getId() == null) {
            return "/";
        }
        // One caller for the whole table: its answers are kept per instance, so the organization's grants are
        // read once, and each trip costs one read of its role rows (TripNavReach.rolesOn) and not one per role.
        final Caller caller = RequestMemo.get(CALLER_MEMO, callerSource::get);
        final String editUrl = "/trip/edit.jsf?id=" + stored.getId();
        if (!known(caller, stored)) {
            return TripCommands.DETAIL_URL + stored.getId();
        }
        if (caller.isSiteAdmin() || administers(caller, stored)
                || holdsInOrg(caller, PrivilegeCommands.PAYMENTS_ADMIN, stored)) {
            return editUrl;
        }
        final Set<String> roles = TripNavReach.forCaller(() -> caller).rolesOn(stored.getId()).orElse(null);
        if (roles == null) {
            // The role rows could not be read cheaply: ask the rules themselves.
            return mayOpen(caller, stored) ? editUrl
                    : moneyOrDetails(TripFinanceGate.seesMoney(caller, stored), stored);
        }
        if (ROW_ROLES.stream().anyMatch(roles::contains)) {
            return editUrl;
        }
        return moneyOrDetails(roles.contains(PrivilegeCommands.TRIP_FIN_VIEW)
                || holdsInOrg(caller, PrivilegeCommands.VIEW_FINANCES, stored), stored);
    }

    private static String moneyOrDetails(final boolean seesMoney, final Trip stored) {
        return seesMoney ? "/trip/tripTransactions.jsf?trip=" + stored.getId()
                : TripCommands.DETAIL_URL + stored.getId();
    }

    /**
     * {@code fresh} (the trip as stored now) with the rows of {@code draft} this caller owns copied onto it, and
     * nothing else: registration options and pricing for a Registration Admin, the chat switch for a Chat
     * Moderator, Payment Settings for the organization's Payments Admin. For the Save of somebody who may open
     * the editor and may not edit the trip. Required documents are not here: their dialog writes the stored
     * trip itself.
     */
    static Trip ownRowsOnto(final Caller caller, final Trip draft, final Trip fresh) {
        final String tripId = fresh.getId();
        if (caller.has(PrivilegeCommands.REGISTRATION_ADMIN, tripId)) {
            fresh.setRegOptions(draft.getRegOptions());
            fresh.setCheckout(draft.getCheckout());
        }
        if (caller.has(PrivilegeCommands.CHAT_MGR, tripId)) {
            fresh.setChatEnabled(draft.getChatEnabled());
        }
        final boolean moving = mayMove(caller, fresh) && administers(caller, draft);
        // On a move the settings take Payments Admin of both organizations, as for the trip's editor.
        if (moving ? ownsPaymentSettings(caller, draft, fresh)
                : caller.isSiteAdmin() || holdsInOrg(caller, PrivilegeCommands.PAYMENTS_ADMIN, fresh)) {
            fresh.setPaymentConfig(draft.getPaymentConfig());
        }
        // Last: the rows above are judged by the organization the trip is stored in.
        if (moving) {
            fresh.setOrgId(draft.getOrgId());
        }
        return fresh;
    }

    /** Whether the signed-in user may move this stored trip to another organization they administer. */
    public boolean mayMove(final Trip stored) {
        return mayMove(callerSource.get(), stored);
    }

    /**
     * Moving a trip is its organization's admins' (and takes an admin of the organization it goes to as well,
     * which the save asks: {@code TripCommands.saveTrip}). A trip with no organization gets its first from a
     * site administrator.
     */
    public static boolean mayMove(final Caller caller, final Trip stored) {
        return known(caller, stored) && (caller.isSiteAdmin() || administers(caller, stored));
    }

    /**
     * The other direction, for the Save of somebody who MAY edit the trip: the rows they do not own are taken
     * from {@code fresh}, the trip as stored now, so a processor, a price or a chat switch its owner saved while
     * this editor's page was open is not put back from the copy taken when it opened. Somebody who owns both
     * sides (a Trip Manager who is also the Registration Admin, a site administrator) still saves their copy
     * of those rows whole, as any editor of a row does.
     *
     * <p>The roster and the required documents are never the editor page's to write: registration, approval and
     * the documents dialog write the stored trip themselves, so both always come from {@code fresh}. Written
     * back from the copy, a traveler approved meanwhile would read as removed.
     */
    static Trip othersRowsKept(final Caller caller, final Trip draft, final Trip fresh) {
        final String tripId = fresh.getId();
        draft.setPeople(fresh.getPeople());
        draft.setWaivers(fresh.getWaivers());
        if (!caller.has(PrivilegeCommands.REGISTRATION_ADMIN, tripId)) {
            draft.setRegOptions(fresh.getRegOptions());
            draft.setCheckout(fresh.getCheckout());
        }
        if (!caller.has(PrivilegeCommands.CHAT_MGR, tripId)) {
            draft.setChatEnabled(fresh.getChatEnabled());
        }
        if (!ownsPaymentSettings(caller, draft, fresh)) {
            draft.setPaymentConfig(fresh.getPaymentConfig());
        }
        return draft;
    }

    /**
     * Payment Settings are the caller's to write: a site administrator's, or the Payments Admin's of the stored
     * trip's organization, and on a Save that also MOVES the trip, of the organization it moves to as well.
     */
    private static boolean ownsPaymentSettings(final Caller caller, final Trip draft, final Trip fresh) {
        return caller.isSiteAdmin() || holdsInOrg(caller, PrivilegeCommands.PAYMENTS_ADMIN, fresh)
                && (!moves(draft, fresh) || holdsInOrg(caller, PrivilegeCommands.PAYMENTS_ADMIN, draft));
    }

    private static boolean moves(final Trip draft, final Trip fresh) {
        return !Objects.equals(Util.trimToNull(draft.getOrgId()), Util.trimToNull(fresh.getOrgId()));
    }

    /**
     * Why the payment settings {@code draft} would carry into another organization cannot go with it, or null:
     * on a move, a processor override must be one of the new organization's and a From override on one of its
     * sending domains (the rule {@code PUT /api/trips/{id}} applies to a move).
     */
    static String carriedPaymentProblem(final Trip draft, final Trip fresh) {
        return carriedPaymentProblem(draft, fresh.getOrgId());
    }

    /** {@link #carriedPaymentProblem(Trip, Trip)} for a trip that was stored in {@code fromOrgId}. */
    static String carriedPaymentProblem(final Trip draft, final String fromOrgId) {
        if (Objects.equals(Util.trimToNull(draft.getOrgId()), Util.trimToNull(fromOrgId))) {
            return null;
        }
        final String toOrg = draft.getOrgId();
        final String processor = Util.trimToNull(draft.getPaymentConfig().getProcessorConfigId());
        if (processor != null && !processorOf(toOrg, processor)) {
            return Text.get("api.trips.processorNotOfOrg");
        }
        final String from = Util.trimToNull(draft.getPaymentConfig().getMailFrom());
        return from == null || new OrgCommands().isOrgFromSendable(toOrg, from) ? null
                : Text.get("api.trips.mailFromNotSendable");
    }

    private static boolean processorOf(final String orgId, final String processorId) {
        return orgId != null && !orgId.isBlank() && DAO.getInstance().getPaymentProcessorConfig(
                Organization.Id.from(orgId), PaymentProcessorConfig.Id.from(processorId), Cached.NO).isPresent();
    }

    /**
     * Where the editor sends somebody who asked for a trip that is not there (never was, or deleted while the
     * page was open): the home page, saying so. Nothing of theirs was saved.
     */
    public String goneUrl() {
        return "/?error=" + URLEncoder.encode(Text.get("feedback.tripEditorDoor.gone"), StandardCharsets.UTF_8);
    }

    static boolean mayOpen(final Caller caller, final Trip stored) {
        if (!known(caller, stored)) {
            return false;
        }
        return ROW_ROLES.stream().anyMatch(role -> caller.has(role, stored.getId()))
                || holdsInOrg(caller, PrivilegeCommands.PAYMENTS_ADMIN, stored) || administers(caller, stored);
    }

    static boolean mayEditTrip(final Caller caller, final Trip stored) {
        if (!known(caller, stored)) {
            return false;
        }
        return caller.has(PrivilegeCommands.TRIP_MGR, stored.getId());
    }

    private static boolean known(final Caller caller, final Trip stored) {
        return caller != null && caller.isAuthenticated() && stored != null && stored.getId() != null;
    }

    private static boolean holdsInOrg(final Caller caller, final String base, final Trip stored) {
        final String orgId = stored.getOrgId();
        return orgId != null && !orgId.isBlank() && caller.has(base, orgId);
    }

    /** An admin of the trip's organization: who assigns its trip roles and may move it. */
    private static boolean administers(final Caller caller, final Trip stored) {
        final String orgId = stored.getOrgId();
        return orgId != null && !orgId.isBlank() && new OrgCommands(() -> caller).canManageOrg(orgId);
    }
}
