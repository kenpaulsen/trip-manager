package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.Util;

/**
 * Developer-facing privilege API. Every accessor takes the privilege's base {@code name} plus a {@code scopeId}
 * ({@code null}/blank == a global privilege; otherwise a Trip or Organization id -- the base name decides which
 * kind, see {@link #TRIP_SCOPED_BASES} / {@link #ORG_SCOPED_BASES}). The combined DynamoDB key (base name +
 * scope id) is an implementation detail built internally via {@link Privilege#idFor(String, String)} -- callers
 * never construct or pass it.
 */
@Slf4j
@Named("priv")
@ApplicationScoped
public class PrivilegeCommands {

    /**
     * The privilege names, spelled exactly as the XHTML pages spell them.
     *
     * <p>Here rather than at the REST edge because both edges need them and a typo is a silent open door -- a
     * misspelled name matches no stored row, {@code check} answers false, and the feature simply stops working
     * for everyone who is not a site administrator.
     *
     * <p>These are the replacement for the legacy all-or-nothing {@code showAll} flag, which is being phased
     * out; new code authorizes by name.
     */
    public static final String PEOPLE_ADMIN = "peopleAdmin";
    public static final String CONFIG_ADMIN = "configAdmin";
    public static final String AUDIT_ADMIN = "auditAdmin";
    /** GLOBAL only: the shared site's media library. An organization's library is {@link #EDITOR}'s. */
    public static final String MEDIA_ADMIN = "mediaAdmin";
    /** GLOBAL only: the shared site's content and templates. An organization's own are {@link #EDITOR}'s (the
     *  words) and {@link #WEBDEV}'s (the templates). */
    public static final String CONTENT_ADMIN = "contentAdmin";
    /**
     * Org Editor, org-scoped (2026-12): the non-technical site editor. Writes the words of the organization's
     * pages with the templates it has, manages its media library, its trips' photo albums and its Editable Pages
     * list. Replaced the org-scoped {@code contentAdmin} and {@code mediaAdmin}. {@link #WEBDEV} implies it; the
     * one place that says so is {@link OrgSiteRoles}.
     */
    public static final String EDITOR = "editor";
    /**
     * Org Web Dev, org-scoped (2026-12): everything {@link #EDITOR} has, plus the organization's templates (not
     * its email templates, which are {@link #EMAIL_ADMIN}'s), its stylesheets and the site's own settings tabs.
     * Script in a template takes {@link #JS_WEB_DEV} as well.
     */
    public static final String WEBDEV = "webdev";
    /** Documents Admin, org-scoped (2026-12): the Administrative Documents page (trip documents and the
     *  organization's additions to the Privacy, Terms and Support pages). Its holders alone manage it. */
    public static final String DOC_ADMIN = "docAdmin";
    /**
     * JS Web Dev, GLOBAL only and granted by site admins (2026-12): may save script in a template they may
     * already author. One sign-in cookie covers every *.unitetrip.com site, so a script on one organization's
     * site runs as whoever opens it; that is why no organization can grant this. See
     * {@code content/TemplateScript}.
     */
    public static final String JS_WEB_DEV = "jsWebDev";
    /**
     * Chat Admin, GLOBAL only: moderates any trip's chat ({@code ChatCommands.canAdminister}) and its photo
     * comments, and reads and answers the support channel. It is no standing in a chat ({@code ChatStanding})
     * and does not open a chat's Admin Settings page; both stay with the trip's own roles. Distinct from
     * {@link #CHAT_MGR}, the Chat Moderator of ONE trip.
     */
    public static final String CHAT_ADMIN = "chatAdmin";
    public static final String EMAIL_ADMIN = "emailAdmin";
    public static final String SITE_DEPLOYER = "siteDeployer";
    public static final String TRIP_MGR = "tripMgr";
    public static final String TRIP_VIEW = "tripView";
    public static final String TRIP_FIN_VIEW = "tripFinView";
    public static final String TRIP_FIN_ADMIN = "tripFinAdmin";
    /**
     * Read-only access to the finances of ONE organization's trips (the money reports, the budget, the expense
     * report). ORG-scoped only: it was a global grant until 2026-11, and a holder then opened every tenant's
     * trip finance pages. There is no global form any more, so a leftover global row grants nothing, like the
     * other migrated bases ({@code docs/org-admin.md}). The rule that reads it is {@link TripFinanceGate#seesMoney}.
     */
    public static final String VIEW_FINANCES = "viewFinances";
    /** Moderates a trip's chat (delete messages, manage members). Trip-scoped. */
    public static final String CHAT_MGR = "chatMgr";
    /** Works the trip's registrations page (approve, move, rooms, approval mail). Trip-scoped. */
    public static final String REGISTRATION_ADMIN = "registrationAdmin";
    /**
     * Event check-in staff: looks up registrants, opens tickets, checks people in and sees the check-in
     * counts, and nothing else (no money, no edits). Trip-scoped. Clearing a check-in stays with
     * {@link #TRIP_MGR}. See {@code docs/checkin.md}.
     */
    public static final String CHECKIN_STAFF = "checkinStaff";
    public static final String ADD_TRIP = "addTrip";
    /**
     * Creates CONFERENCES for the organization, and makes a trip one or turns one back (docs/conference.md,
     * "Access"). An add-on: an org has it only while a site admin has Conferences turned on for it (in no
     * allow-list; a grant is inert while it is off), and its admins are NOT implied -- they grant it to members,
     * themselves included. Running a conference is the trip roles' job.
     */
    public static final String ADD_CONFERENCE = "addConference";
    /** Chooses a trip's Payment Settings in the trip editor, and may flip the payment page into SANDBOX mode
     *  (sandbox APIs, no real ledger writes). Org-scoped: both act on the trip's org's processors, so the grant
     *  follows the org. */
    public static final String PAYMENTS_ADMIN = "paymentsAdmin";
    /**
     * Lodging. ORG-scoped: manages offers and reservations on that org's trips and may create accommodations.
     * GLOBAL: also edits EVERY accommodation (hotels are global, the one entity that is not org-owned).
     */
    public static final String LODGING_ADMIN = "lodgingAdmin";
    /**
     * The Hotel Operator ({@link #ACCOMMODATION_ROLE_NAME}): operates ONE accommodation -- its details, room
     * types, rooms, floor plans, photos and blocks, and the Assignments board of every trip with a lodging
     * option or an active stay there -- scoped to the accommodation's UUID. Granted to whoever created the
     * hotel and to its contact, and on the hotel page's operators roster. Sees trip titles, dates and guest
     * names at their hotel; never a price or a bill. Grants nothing on offers or reservations as such.
     */
    public static final String ACCOMMODATION_ADMIN = "accommodationAdmin";
    /**
     * The Store ({@code docs/store.md}), org-scoped and opt-in ({@link #OPT_IN_BASES}). Store Admin: turning the
     * store on and off, its settings, tax, policies, orders and reports; it implies {@link #STORE_ITEMS}. The
     * organization's admins are NOT implied. The one place that asks is {@code StoreAccess}.
     */
    public static final String STORE_ADMIN = "storeAdmin";
    /** Store Items, org-scoped and opt-in: the store's products and their pictures, and nothing else of it. */
    public static final String STORE_ITEMS = "storeItems";
    /** The display name of {@link #ACCOMMODATION_ADMIN}; the stored base name is unchanged. */
    public static final String ACCOMMODATION_ROLE_NAME = "Hotel Operator";

    /**
     * The scope each base name is used with. A privilege row does not record what kind of thing its scope UUID
     * names ({@link Privilege}'s suffix parse is kind-blind), so these lists ARE the authority: org pages offer
     * {@link #ORG_SCOPED_BASES}, the trip-manager panel offers {@link #TRIP_SCOPED_BASES}, and an
     * {@code Organization}'s allow-list draws from both. {@link #GLOBAL_BASES} are the site-wide ones: the
     * privilege editor's name dropdown, and the only names a content section's Editors setting may hold.
     */
    public static final List<String> TRIP_SCOPED_BASES = List.of(TRIP_MGR, TRIP_FIN_ADMIN, TRIP_FIN_VIEW,
            TRIP_VIEW, CHAT_MGR, REGISTRATION_ADMIN, CHECKIN_STAFF);
    /**
     * The org-scoped grants. {@link #AUDIT_ADMIN} and {@link #LODGING_ADMIN} are BOTH here and global. Editing
     * an organization's site is privilege-only ({@link #EDITOR}, {@link #WEBDEV}): its admins do not edit
     * content, or read the trail, by being admins. {@link #VIEW_FINANCES} is here and NOT global: the finances
     * of the org's trips, and of no other org's. The org-scoped {@code contentAdmin} and {@code mediaAdmin}
     * were retired 2026-12 ({@code docs/org-admin.md}); a leftover row grants nothing.
     */
    public static final List<String> ORG_SCOPED_BASES =
            List.of(PEOPLE_ADMIN, ADD_TRIP, ADD_CONFERENCE, EMAIL_ADMIN, PAYMENTS_ADMIN, EDITOR, WEBDEV, DOC_ADMIN,
                    AUDIT_ADMIN, LODGING_ADMIN, VIEW_FINANCES, STORE_ADMIN, STORE_ITEMS);
    /**
     * The org-scoped bases of a feature a site administrator turns on per organization (the Store). They are in
     * NO allow-list: the allow-list editor, its validation and {@code OrgCommands.allGrantableBases} leave them
     * out, and {@link Organization#mayGrant} answers them by the feature alone. Derived from the model's own
     * mapping ({@link Organization#isOptInBase}), which is the one place that names them.
     */
    public static final List<String> OPT_IN_BASES =
            ORG_SCOPED_BASES.stream().filter(Organization::isOptInBase).toList();
    /** The grants that make someone an Org Editor of an organization: {@link #WEBDEV} implies {@link #EDITOR}. The
     *  one list both {@link Caller#isOrgEditor} and {@link #isOrgEditor} read. */
    public static final List<String> ORG_EDITOR_BASES = List.of(EDITOR, WEBDEV);
    /**
     * Bases scoped to ONE accommodation (a global hotel, not a trip or an org): the hotel-level grant behind
     * the lodging admin page. {@link #knownBases} answers it for the kind {@code ACCOMMODATION}.
     */
    public static final List<String> ACCOMMODATION_SCOPED_BASES = List.of(ACCOMMODATION_ADMIN);
    /**
     * The org-scoped bases that open the org DASHBOARD (hub) to their holders: all of them. Opening the hub
     * grants nothing by itself: every card on it is gated separately, so a holder arrives at a page showing only
     * their own. (Org Finance Viewer was left out while no card was theirs; the Trips card now is.)
     */
    public static final List<String> ORG_HUB_BASES = ORG_SCOPED_BASES;
    /**
     * The global grants the privilege editor offers by name. {@link #VIEW_FINANCES} is deliberately absent: it
     * is org-scoped only, and offering it here would mint a row that grants nothing.
     */
    public static final List<String> GLOBAL_BASES = List.of(CONFIG_ADMIN, AUDIT_ADMIN, SITE_DEPLOYER,
            CONTENT_ADMIN, MEDIA_ADMIN, LODGING_ADMIN, JS_WEB_DEV, CHAT_ADMIN);

    /**
     * The canonical description for a base name in the reader's language, or "" for custom names. The words are
     * in the message bundles ({@link PrivilegeText}).
     */
    public String baseDescription(final String baseName) {
        return canonicalDescription(baseName);
    }

    /** {@link #baseDescription} without an instance, for callers that must not resolve a DAO. */
    static String canonicalDescription(final String baseName) {
        return PrivilegeText.description(baseName);
    }

    /**
     * The description a NEW row is stamped with: English, whoever creates it. Stored rows keep whatever they
     * were saved with, so the pages people use never show a stored description: they ask
     * {@link #baseDescription}. Only the site admin's raw privilege editor lists the stored one.
     */
    public String stampedDescription(final String baseName) {
        return PrivilegeText.stamped(baseName);
    }

    /**
     * {@link #stampedDescription(String)} for the privilege editor, which knows the kind of scope it is editing:
     * a GLOBAL row of a base that also exists per organization (audit, lodging) is stamped with what it means
     * site-wide, which is more.
     */
    public String stampedDescription(final String baseName, final String scopeKind) {
        return "GLOBAL".equalsIgnoreCase(scopeKind)
                ? PrivilegeText.stampedSiteWide(baseName) : stampedDescription(baseName);
    }

    /**
     * Every base an organization's allow-list decides, in the order its boxes are drawn: the trip roles, then
     * the org-scoped bases that are not an add-on's. The ONE list: the editor's boxes, what a saved list may
     * name ({@code OrgCommands.setGrantablePrivileges}) and what "everything" means all read it.
     */
    public static final List<String> ALLOW_LIST_BASES = java.util.stream.Stream.concat(TRIP_SCOPED_BASES.stream(),
            ORG_SCOPED_BASES.stream().filter(base -> !Organization.isOptInBase(base))).toList();

    /** The allow-list's per-trip boxes: every trip role. */
    public List<String> getAllowListTripBases() {
        return TRIP_SCOPED_BASES;
    }

    /** The allow-list's organization-wide boxes: every org-scoped base that is not an opt-in feature's. */
    public List<String> getAllowListOrgBases() {
        return ALLOW_LIST_BASES.stream().filter(ORG_SCOPED_BASES::contains).toList();
    }

    /**
     * The allow-list editor's boxes as the page binds them: every box by base name, ticked when the list (or
     * "everything", for an organization never restricted) allows it. Names and booleans only, so a view may
     * hold it.
     */
    public java.util.Map<String, Boolean> ticks(final List<String> allowed) {
        final java.util.Map<String, Boolean> ticks = new java.util.HashMap<>();
        allowListBases().forEach(base -> ticks.put(base, allowed != null && allowed.contains(base)));
        return ticks;
    }

    /** The ticked boxes as the list {@code setGrantablePrivileges} takes, in the allow-list's own order. */
    public List<String> ticked(final java.util.Map<String, Boolean> ticks) {
        return ticks == null ? List.of()
                : allowListBases().filter(base -> Boolean.TRUE.equals(ticks.get(base))).toList();
    }

    private java.util.stream.Stream<String> allowListBases() {
        return ALLOW_LIST_BASES.stream();
    }

    /** The display name of a base an organization grants, per trip or organization-wide. */
    public String grantName(final String base) {
        return TRIP_SCOPED_BASES.contains(base) ? OrgPrivNames.roleLabel(base) : OrgPrivNames.orgPrivName(base);
    }

    private static final long TIMEOUT = 5_000;
    private final DAO dao = DAO.getInstance();

    /**
     * Creates a privilege from an explicit scope. {@code scopeId} null/blank makes it global; otherwise the trip
     * or org id is appended to {@code name} to form the identity. The privilege-editor pages pass the scope
     * chosen in their selector.
     */
    public Privilege createPrivilege(
            final String name, final String description, final String scopeId, final List<Person.Id> people) {
        Privilege.requireStorableScope(scopeId);
        return new Privilege(Privilege.idFor(name, scopeId), description, people);
    }

    /** Global (non-trip) privileges, name-sorted. */
    public List<Privilege> getGlobalPrivileges() {
        return sorted(dao.getGlobalPrivileges(Cached.NO));
    }

    /**
     * Privileges in the given scope's partition (blank/null == the global partition), name-sorted. The name
     * says "trip" for EL-compatibility reasons, but any scope id works -- an org id lists that org's partition.
     */
    public List<Privilege> getTripPrivileges(final String scopeId) {
        final String scope = Util.blankToNull(scopeId);
        return sorted(scope == null ? dao.getGlobalPrivileges(Cached.NO) : dao.getTripPrivileges(scope, Cached.NO));
    }

    /**
     * The named privilege, or {@link Privilege#NONE} if it does not exist. {@code scopeId} null/blank looks up
     * the global privilege; otherwise the trip- or org-scoped one.
     */
    public Privilege getPrivilege(final String name, final String scopeId) {
        if (name == null) {
            return Privilege.NONE;
        }
        return getPrivilegeById(Privilege.idFor(name, Util.blankToNull(scopeId))).orElse(Privilege.NONE);
    }

    /** The named privilege if it exists, otherwise a new (unsaved) one with the given description. */
    public Privilege getOrCreate(final String name, final String scopeId, final String description) {
        Privilege.requireStorableScope(Util.blankToNull(scopeId));
        final String id = Privilege.idFor(name, Util.blankToNull(scopeId));
        return getPrivilegeById(id).orElseGet(() -> new Privilege(id, description, List.of()));
    }

    public boolean savePrivilege(final Privilege privilege) {
        return savePrivilege(privilege, AuditActor.current());
    }

    /**
     * Saves a privilege, recording {@code who} as the actor.
     *
     * <p>The no-arg form resolves the actor with {@link AuditActor#current()}, which reads {@code FacesContext}.
     * On a JAX-RS thread there is no {@code FacesContext} and that returns an empty actor -- silently, with a
     * successful save. A privilege change is exactly the record you go looking for months later, and "somebody
     * granted site-admin to this person" is not an answer, so the REST edge passes the session-derived actor.
     */
    public boolean savePrivilege(final Privilege privilege, final AuditActor who) {
        if ((privilege == null) || (privilege.getId() == null) || privilege.getId().isBlank()) {
            throw new IllegalStateException("Cannot save a privilege without a name!");
        }
        // Compared against the saved state so the record says what actually CHANGED. "Saved a privilege with 12
        // people" does not answer the question anyone asks of an audit trail, which is who just gained access.
        final List<Person.Id> before = getPrivilegeById(privilege.getId())
                .map(Privilege::getPeople)
                .orElse(List.of());
        boolean saved;
        try {
            saved = dao.savePrivilege(privilege);
        } catch (final RuntimeException ex) {
            saved = logAndReturn(ex, false);
        }
        // Audited here rather than at the pages, because there are three call sites and one of them (the trip
        // editor's manager checkboxes) grants privileges without ever mentioning the word.
        Audit.builder(AuditAction.PRIVILEGE, AuditOutcome.of(saved))
                .actor(who == null ? AuditActor.current() : who)
                .target(AuditEventBuilder.TARGET_PRIVILEGE, privilege.getId())
                .org(orgOf(privilege))
                .message(describeChange(privilege, before))
                .log();
        return saved;
    }

    /** "granted to X, revoked from Y" -- or a plain save when the membership did not move. */
    private static String describeChange(final Privilege privilege, final List<Person.Id> before) {
        final List<Person.Id> after = (privilege.getPeople() == null) ? List.of() : privilege.getPeople();
        final List<String> granted = after.stream().filter(id -> !before.contains(id))
                .map(Person.Id::getValue).toList();
        final List<String> revoked = before.stream().filter(id -> !after.contains(id))
                .map(Person.Id::getValue).toList();
        final StringBuilder msg = new StringBuilder("Saved privilege '").append(privilege.getId()).append('\'');
        if (!granted.isEmpty()) {
            msg.append("; granted to ").append(String.join(", ", granted));
        }
        if (!revoked.isEmpty()) {
            msg.append("; revoked from ").append(String.join(", ", revoked));
        }
        if (granted.isEmpty() && revoked.isEmpty()) {
            msg.append("; membership unchanged (").append(after.size()).append(" held)");
        }
        return msg.toString();
    }

    /** The canonical base names for one scope kind -- the privilege editor's name dropdown. */
    public List<String> knownBases(final String scopeKind) {
        if ("TRIP".equalsIgnoreCase(scopeKind)) {
            return TRIP_SCOPED_BASES;
        }
        if ("ORG".equalsIgnoreCase(scopeKind)) {
            return ORG_SCOPED_BASES;
        }
        if ("ACCOMMODATION".equalsIgnoreCase(scopeKind)) {
            return ACCOMMODATION_SCOPED_BASES;
        }
        return GLOBAL_BASES;
    }

    /**
     * Whether {@code name} is a privilege this build knows at that scope ({@code scopeId} null/blank == site-wide;
     * otherwise a trip's, an organization's or a hotel's). A row may only be CREATED under a known name: any other
     * matches no gate, and a scoped base stored site-wide would be read by a page that asks with a blank scope.
     * A stored row of another name can still be listed, emptied and deleted ({@link #saveKeepingKnown}).
     *
     * <p>Kind-blind for a scoped name: a row does not record what its scope id names, so ANY scoped id passes at
     * ANY scope id. A trip role handed an organization's id is "known" here, and so is an organization's
     * privilege handed a trip's. Such a row matches no gate (each asks with the id of its own kind); what keeps
     * one from being made is the page, which offers each scope kind its own names.
     */
    public static boolean isKnown(final String name, final String scopeId) {
        if (name == null) {
            return false;
        }
        if (Util.blankToNull(scopeId) == null) {
            return GLOBAL_BASES.contains(name);
        }
        return TRIP_SCOPED_BASES.contains(name) || ORG_SCOPED_BASES.contains(name)
                || ACCOMMODATION_SCOPED_BASES.contains(name);
    }

    /** {@link #isKnown} for a page, which reaches an instance method only. */
    public boolean knownName(final String name, final String scopeId) {
        return isKnown(name, scopeId);
    }

    /**
     * The privilege editor's Save: stores the row with these holders, for a name known at its scope. A stored
     * row of any OTHER name is saved only to take holders away: the new list must hold nobody the stored row
     * does not, so a name no gate reads (or one a page reads with a blank scope) never gains a holder. A row
     * of an unknown name that is not stored is never created.
     *
     * @return false when it was refused or the save failed ({@link #saveOutcome} tells which); nothing is
     *         written on a refusal
     */
    public boolean saveKeepingKnown(final String name, final String description, final String scopeId,
            final List<Person.Id> people) {
        return saveOutcome(name, description, scopeId, people) == SaveOutcome.SAVED;
    }

    /** How a {@link #saveKeepingKnown} ended. The page tells the two failures apart: each has its own sentence. */
    public enum SaveOutcome {
        /** The row was stored. */
        SAVED,
        /** The rule refused it (an unknown name that is not stored, or would gain a holder); nothing written. */
        REFUSED,
        /** The rule allowed it and the store did not take the write. */
        FAILED
    }

    /** {@link #saveKeepingKnown}, answering which of the three happened. */
    public SaveOutcome saveOutcome(final String name, final String description, final String scopeId,
            final List<Person.Id> people) {
        final List<Person.Id> holders = people == null ? List.of() : people;
        if (!isKnown(name, scopeId)) {
            final Privilege stored = getPrivilege(name, scopeId);
            if (stored == Privilege.NONE || !stored.getPeople().containsAll(holders)) {
                return SaveOutcome.REFUSED;
            }
        }
        return savePrivilege(createPrivilege(name, description, scopeId, holders))
                ? SaveOutcome.SAVED : SaveOutcome.FAILED;
    }

    /** {@link #saveOutcome} as {@code SAVED}, {@code REFUSED} or {@code FAILED}: a string a page can compare. */
    public String saveOutcomeName(final String name, final String description, final String scopeId,
            final List<Person.Id> people) {
        return saveOutcome(name, description, scopeId, people).name();
    }

    /**
     * The display name of a base at one kind of scope ({@link #knownBases}), in the reader's language, or the
     * base itself when it has none: what the privilege editor's name menu shows beside the stored id.
     */
    public String displayName(final String base, final String scopeKind) {
        if ("TRIP".equalsIgnoreCase(scopeKind)) {
            return OrgPrivNames.roleLabel(base);
        }
        if ("ORG".equalsIgnoreCase(scopeKind)) {
            return OrgPrivNames.orgPrivName(base);
        }
        if ("ACCOMMODATION".equalsIgnoreCase(scopeKind)) {
            return ACCOMMODATION_ADMIN.equals(base) ? Text.get("feedback.privilegeSummaries.hotelOperator") : base;
        }
        return PrivilegeSummaries.siteName(base);
    }

    /** {@link #displayName} with the stored id after it, as the privilege editor's name menu labels a choice. */
    public String menuLabel(final String base, final String scopeKind) {
        final String name = displayName(base, scopeKind);
        return name == null || name.equals(base) ? base : name + " (" + base + ")";
    }

    /**
     * Hard-deletes one privilege row, holders and all -- how the editor retires a row whose name no gate reads.
     * The audit record names every holder at deletion time, because "who LOST access" is exactly what the trail
     * gets asked later.
     */
    public boolean deletePrivilege(final String name, final String scopeId) {
        if (name == null || name.isBlank()) {
            return false;
        }
        final String id = Privilege.idFor(name, Util.blankToNull(scopeId));
        final Privilege stored = getPrivilegeById(id).orElse(null);
        if (stored == null) {
            return false;
        }
        boolean deleted;
        try {
            deleted = Boolean.TRUE.equals(dao.deletePrivilege(id));
        } catch (final RuntimeException ex) {
            deleted = logAndReturn(ex, false);
        }
        final List<String> holders = stored.getPeople().stream().map(Person.Id::getValue).toList();
        Audit.builder(AuditAction.PRIVILEGE, AuditOutcome.of(deleted))
                .actor(AuditActor.current())
                .target(AuditEventBuilder.TARGET_PRIVILEGE, id)
                .message("DELETED privilege '" + id + "'"
                        + (holders.isEmpty() ? " (no holders)" : "; held by " + String.join(", ", holders)))
                .log();
        return deleted;
    }

    /** Whether {@code personId} is an Org Editor of this organization ({@link #ORG_EDITOR_BASES}; no site-admin
     *  short-circuit, like {@link #check}). */
    public boolean isOrgEditor(final String orgId, final Person.Id personId) {
        return orgId != null && !orgId.isBlank()
                && ORG_EDITOR_BASES.stream().anyMatch(base -> check(base, orgId, personId));
    }

    /**
     * True if the named privilege is in EFFECT for {@code personId} ({@code scopeId} null/blank == global): they
     * hold its row or the row of a stronger privilege that carries it, and that grant is not inert
     * ({@link PrivilegeRules}). A trip role asked about with no trip is held by nobody, whatever row exists.
     * This is the question every gate asks. To show a grant, or to take it away, ask
     * {@link #holds} instead: an inert grant is still held.
     */
    public boolean check(final String name, final String scopeId, final Person.Id personId) {
        if (name == null || personId == null) {
            return false;
        }
        final String scope = Util.blankToNull(scopeId);
        if (scope == null && TRIP_SCOPED_BASES.contains(name)) {
            // A trip role is ONE trip's. A page that has no trip to name asks with a blank id, and a row of the
            // role's name stored site-wide would answer it for every trip at once.
            return false;
        }
        return PrivilegeRules.carriers(name).stream()
                .anyMatch(base -> holds(base, scope, personId) && !PrivilegeRules.inert(base, scope));
    }

    /**
     * True if the row of exactly this privilege names {@code personId}, in effect or not: what a chip shows,
     * what a grant list leaves out, and what a revoke removes. Never a gate.
     */
    public boolean holds(final String name, final String scopeId, final Person.Id personId) {
        if (name == null || personId == null) {
            return false;
        }
        return getPrivilegeById(Privilege.idFor(name, Util.blankToNull(scopeId)))
                .map(priv -> priv.getPeople().contains(personId))
                .orElse(false);
    }

    /** Whether a grant of this base at this scope is held but does nothing ({@link PrivilegeRules#inert}). */
    public boolean isInert(final String name, final String scopeId) {
        return PrivilegeRules.inert(name, Util.blankToNull(scopeId));
    }

    /**
     * The page-side gate for a site-wide-or-this-org's privilege: {@code #{priv.checkHere('mediaAdmin',
     * userId)}} is true for a site admin, a GLOBAL holder anywhere, and on an organization's own site also
     * for a holder of the base scoped to THAT org. On a shared site the org-scoped grant counts for nothing
     * -- it is a grant on the org's site, not on the org. The site comes from the request's host
     * ({@code SiteContext.current()}), never from the session.
     */
    public boolean checkHere(final String name, final Person.Id personId) {
        if (name == null || personId == null) {
            return false;
        }
        final Caller current = callerSource.get();
        if (current.isSiteAdmin() && personId.equals(current.personId())) {
            return true;
        }
        if (check(name, null, personId)) {
            return true;
        }
        final SiteContext site = SiteContext.current();
        return site.isOrg() && check(name, site.orgId().getValue(), personId);
    }

    /** The organization an org-scoped privilege belongs to (its trail records the grant); null otherwise. */
    private static String orgOf(final Privilege privilege) {
        return ORG_SCOPED_BASES.contains(privilege.getName()) ? privilege.getScopeId() : null;
    }

    /** Test seam: the caller behind the current request (only {@link #checkHere} consults it). */
    @lombok.Setter
    private java.util.function.Supplier<Caller> callerSource = Caller::current;

    /**
     * Grants the named privilege to {@code personId}.
     *
     * @return true when the grant was stored; false when they already held it. A grant against a privilege
     *         nobody ever SAVED cannot succeed ({@code getOrCreate} answers an unsaved object; this resolves
     *         only stored rows) -- that case is a failed grant, so it is logged as an error and audited as a
     *         failure rather than returned as a quiet false a caller would read as "already held".
     */
    public boolean add(final String name, final String scopeId, final Person.Id personId) {
        Privilege.requireStorableScope(Util.blankToNull(scopeId));
        // The ROW, not the effect: a Trip Manager is a Trip Viewer in effect and may still be granted the row.
        if (holds(name, scopeId, personId)) {
            return false;
        }
        final String id = Privilege.idFor(name, Util.blankToNull(scopeId));
        if (isInert(name, scopeId)) {
            // A grant the scope's organization may not make would be a row that does nothing, answered as
            // "granted". Refused like a grant against a privilege nobody saved: logged and audited as a failure.
            log.error("Grant of '{}' to {} refused: its organization may not grant it now.", id, personId);
            Audit.builder(AuditAction.PRIVILEGE, AuditOutcome.FAILURE)
                    .target(AuditEventBuilder.TARGET_PRIVILEGE, id)
                    .message("Grant to " + personId.getValue() + " refused: the organization may not grant it")
                    .log();
            return false;
        }
        final Privilege stored = getPrivilegeById(id).orElse(null);
        if (stored == null) {
            log.error("Grant of '{}' to {} did NOT happen: no privilege named '{}' has been saved.",
                    id, personId, id);
            Audit.builder(AuditAction.PRIVILEGE, AuditOutcome.FAILURE)
                    .target(AuditEventBuilder.TARGET_PRIVILEGE, id)
                    .message("Grant to " + personId.getValue() + " failed: privilege was never created")
                    .log();
            return false;
        }
        return savePrivilege(stored.withNewPerson(personId));
    }

    /**
     * Revokes the named privilege from {@code personId}. Idempotent by design: revoking from someone who never
     * held it re-saves the unchanged row and reports the SAVE -- {@code true} means "they do not hold it now",
     * not "they held it a moment ago". False means the privilege itself does not exist.
     */
    public boolean remove(final String name, final String scopeId, final Person.Id personId) {
        return getPrivilegeById(Privilege.idFor(name, Util.blankToNull(scopeId)))
                .map(priv -> priv.withoutPerson(personId))
                .map(this::savePrivilege)
                .orElse(false);
    }

    /**
     * Rules for supporting role / user / priv according to this method:
     * <ol><li>If role is supplied and the active user has that role, they are authorized.</li>
     *     <li>If user is supplied and the active user is that user, or can access that user, they are authorized.</li>
     *     <li>If priv is supplied and the active user matches, they are authorized.</li>
     *     <li>If role, user, and priv are all null, they are authorized.</li>
     *     <li>Otherwise, they are <em>not</em> authorized.</li>
     * </ol>
     * @param role          The role... this can be a blank string b/c of how EL evaluates, we will treat this as null.
     * @param requiredUser  The user ID.
     * @param privName      The privilege base name... blank (from EL) is treated as null.
     * @param privScopeId   The trip or org the privilege is scoped to, or null/blank for a global privilege.
     * @return  True if the user is authorized.
     */
    public boolean isAuthorized(
            final String role, final Person.Id requiredUser, final String privName, final String privScopeId) {
        final PersonCommands personCommands = PersonCommands.getPersonCommands();
        final Person currUser = personCommands.getCurrentPerson();
        final boolean result;
        final String requiredRole = Util.blankToNull(role);
        final String requiredPriv = Util.blankToNull(privName);
        if (personCommands.hasRole(requiredRole)) {
            result = true;
        } else if (personCommands.canAccessUserId(currUser, requiredUser)) {
            result = true;
        } else if (requiredPriv != null) {
            result = check(requiredPriv, privScopeId, currUser.getId());
        } else {
            result = requiredRole == null && requiredUser == null;
        }
        return result;
    }

    /**
     * All people who hold any of the named privileges within {@code scopeId} (null/blank == global),
     * de-duplicated and sorted by "last, preferred name".
     */
    public List<Person.Id> getPeopleWithPriv(final List<String> names, final String scopeId) {
        final PersonCommands people = PersonCommands.getPersonCommands();
        final String scope = Util.blankToNull(scopeId);
        return names.stream()
                .map(name -> Privilege.idFor(name, scope))
                .map(this::getPrivilegeById)
                .map(op -> op.map(Privilege::getPeople).orElse(List.of()))
                .flatMap(Collection::stream)
                .distinct()
                .sorted((a, b) -> lastCommaPreferredComparator(people, a, b))
                .toList();
    }

    private int lastCommaPreferredComparator(final PersonCommands people, final Person.Id a, final Person.Id b) {
        final Person aPerson = people.getPerson(a);
        final Person bPerson = people.getPerson(b);
        if (aPerson == null) {
            return -1;
        }
        if (bPerson == null) {
            return 1;
        }
        return CharSequence.compare(
                aPerson.getLast() + ',' + aPerson.getPreferredName(),
                bPerson.getLast() + ',' + bPerson.getPreferredName());
    }

    private List<Privilege> sorted(final List<Privilege> privileges) {
        final List<Privilege> result = new ArrayList<>(privileges);
        result.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return result;
    }

    // Internal: lookup by the combined DynamoDB identity. The public API never exposes this id.
    private Optional<Privilege> getPrivilegeById(final String id) {
        Optional<Privilege> priv;
        try {
            priv = dao.getPrivilege(id, Cached.NO);
        } catch (final RuntimeException ex) {
            priv = logAndReturn(ex, Optional.empty());
        }
        if (priv.isEmpty()) {
            log.debug("Unknown privilege '" + id + "'!");
        }
        return priv;
    }

    private <T> T logAndReturn(final Throwable ex, final T result) {
        log.warn("Exception!", ex);
        return result;
    }
}
