package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.config.OrgSettingsTabs;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.PersonMatch;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.ContentInstance;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.CustomPalette;
import org.paulsens.trip.model.FeesPaidBy;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.SharedSiteRegisterTarget;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.pay.ProcessorPing;
import org.paulsens.trip.pay.StripeDomains;
import org.paulsens.trip.security.ProcessorSecrets;
import org.paulsens.trip.site.CustomDomains;
import org.paulsens.trip.site.DomainProbe;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.site.SiteUrls;
import org.paulsens.trip.util.EmailAddresses;
import org.paulsens.trip.util.PersonNames;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * Organizations: the tenancy boundary of the platform (see the workspace design principle -- trips,
 * transactions, and org-owned configuration must never cross it). This bean is the ONLY writer of org
 * structure, the same security-boundary stance {@link FamilyCommands} takes for families.
 *
 * <p>The {@code org_members} row is the source of truth for membership; every member's
 * {@link Person#getOrgIds()} list is derived from it by SURGICAL deltas (add/remove the specific id, never
 * wholesale replacement). Admins live on the org row itself ({@link Organization#getAdminIds()}), guarded by
 * its optimistic version. Write order everywhere: the membership row first, then the derived person write
 * computed from the in-memory object just saved (a re-read can be stale in production), then audit.
 *
 * <p>Authorization: site admins (role {@code admin}) reach everything; org admins reach exactly their own
 * org's structure and (later phases) its payment-processor configuration. CREATING an organization is
 * site-admin only (a tenancy root is not something a tenant mints); everything on an existing org's profile,
 * its NAME included, belongs to that org's own admins.
 */
@Slf4j
@Named("org")
@ApplicationScoped
public class OrgCommands {
    /** How many of an org's latest trips bound an emailAdmin's recipients beside its members. */
    private static final int MAIL_TRIP_WINDOW = 400;

    private final Supplier<Caller> callerSource;
    private final Supplier<MailCommands> mailSource;
    private final Supplier<SupportChatCommands> supportSource;
    /** Lazily built (never in a constructor: {@link MailAddressCommands} reads settings). */
    private volatile MailAddressCommands mailAddrCache;

    public OrgCommands() {
        this(Caller::current);
    }

    /** Test seam (the {@link FamilyCommands} pattern): {@code Caller.current()} needs a FacesContext. */
    public OrgCommands(final Supplier<Caller> callerSource) {
        this(callerSource, () -> org.paulsens.trip.api.Beans.get(MailCommands.class));
    }

    /**
     * Test seam: mail too ({@code Beans.get} needs a CDI container unit tests do not have). The default
     * support-channel commands are built over THIS caller source, so a notice filed from here is authored
     * by the same caller the command ran as.
     */
    public OrgCommands(final Supplier<Caller> callerSource, final Supplier<MailCommands> mailSource) {
        this(callerSource, mailSource, () -> new SupportChatCommands(
                new org.paulsens.trip.chat.ChatRateLimiter(DAO.getInstance().getCacheClient()),
                new ConfigCommands(), new MailCommands(), callerSource));
    }

    /** Full test seam: the support channel too ({@link #grantCreatorTripRoles}' missing-roles notice). */
    public OrgCommands(final Supplier<Caller> callerSource, final Supplier<MailCommands> mailSource,
            final Supplier<SupportChatCommands> supportSource) {
        this.callerSource = callerSource;
        this.mailSource = mailSource;
        this.supportSource = supportSource;
    }

    // ------------------------------------------------------------------ reads

    /** Every organization, sorted by name for display. */
    public List<Organization> getOrganizations() {
        return DAO.getInstance().getOrganizations(Cached.YES).stream()
                .sorted(Comparator.comparing(Organization::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /**
     * The organization, or a BLANK unsaved one when the id is unknown -- the bean-layer never-null contract
     * (EL null checks don't fire). Code that must distinguish a miss uses {@link #findOrganization}.
     */
    public Organization getOrganization(final String orgId) {
        final Organization found = findOrganization(orgId);
        return (found == null) ? new Organization() : found;
    }

    /** The organization, or null when the id is blank or unknown. */
    public Organization findOrganization(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.YES).orElse(null);
    }

    /** Whether the signed-in user may manage this org's structure and configuration. */
    public boolean canManageOrg(final String orgId) {
        // A null/blank org is manageable by NOBODY -- the site-admin shortcut must not bless a missing id
        // (a no-param orgSettings visit NPE'd through exactly that hole).
        if (orgId == null || orgId.isBlank()) {
            return false;
        }
        final Caller current = caller();
        if (!current.isAuthenticated()) {
            return false;
        }
        if (current.isSiteAdmin()) {
            return true;
        }
        final Organization org = findOrganization(orgId);
        return org != null && org.isAdmin(current.personId());
    }

    /** Orgs the signed-in user administers: all of them for a site admin, their own for an org admin. */
    public List<Organization> getManageableOrgs() {
        final Caller current = caller();
        if (!current.isAuthenticated()) {
            return List.of();
        }
        return current.isSiteAdmin()
                ? getOrganizations()
                : getOrganizations().stream().filter(org -> org.isAdmin(current.personId())).toList();
    }

    /**
     * Autocomplete over the manageable orgs: contains-match, case-insensitive. Every org picker uses this
     * (a plain dropdown stops scaling around 100+ orgs -- a stated design constraint).
     */
    public List<Organization> completeOrgs(final String query) {
        return matching(getManageableOrgs(), query);
    }

    /**
     * Whether {@link #completeOrgs} can offer the signed-in user a CHOICE: more than one manageable org. Most people
     * manage one org or none, so the trip editor hides its Organization row unless there is something to pick.
     */
    public boolean canChooseOrg() {
        return getManageableOrgs().size() > 1;
    }

    /**
     * The Org People page's members table: {@link PersonCommands#listOrSearch} over this org's members (every
     * member when they fit the limit and there is no query, else those matching it, last-name order). Empty
     * for anyone who may not view this org's people.
     */
    public PeopleResult searchMembers(final String orgId, final String query) {
        if (!canViewOrgPeople(orgId)) {
            return PeopleResult.NONE;
        }
        // Every field: whoever may view an org's people sees its members' withheld fields masked.
        return PersonCommands.getPersonCommands().listOrSearch(
                getMembers(findOrganization(orgId)), query, PersonMatch.EVERY_FIELD);
    }

    /**
     * The admin People page's read-only Privileges column for these rows, keyed by person id value: site-wide
     * privileges (site admins only) and, for each organization the caller may view people in, org admin and
     * the org privileges held there. See {@link PrivilegeSummaries} for the batching and the tenancy rule.
     */
    public Map<String, PrivilegeSummaries.PrivSummary> privilegeSummaries(final PeopleResult result) {
        return PrivilegeSummaries.of(result == null ? List.of() : result.rows(), caller().isSiteAdmin(),
                this::canViewOrgPeople);
    }

    /** Membership rows resolved to people, org-roster order (by person id -- stable, not name-sorted). */
    public List<Person> getMembers(final Organization org) {
        if (org == null || org.getId() == null) {
            return new ArrayList<>();
        }
        return membersOfOrganizations(DAO.getInstance(), List.of(org.getId()));
    }

    /** The organizations this person belongs to, resolved from the derived back-pointer list. */
    public List<Organization> membershipsOf(final Person person) {
        if (person == null) {
            return List.of();
        }
        return person.getOrgIds().stream()
                .map(orgId -> DAO.getInstance().getOrganization(orgId, Cached.YES).orElse(null))
                .filter(org -> org != null)
                .toList();
    }

    /** Membership row count, without resolving people (the admin table shows one number per org). */
    public int getMemberCount(final Organization organization) {
        if (organization == null || organization.getId() == null) {
            return 0;
        }
        return DAO.getInstance().getOrgMembers(organization.getId(), Cached.YES).size();
    }

    public boolean isMember(final String orgId, final Person.Id personId) {
        if (orgId == null || orgId.isBlank() || personId == null) {
            return false;
        }
        return DAO.getInstance()
                .getOrgMember(Organization.Id.from(orgId.trim()), personId, Cached.NO)
                .isPresent();
    }

    // ------------------------------------------------------------------ writes

    /**
     * Creates an organization. Site-admin only: an org is a tenancy root, not something an org admin mints.
     * Returns the saved org, or null (with a growl) on refusal or failure.
     */
    public Organization createOrganization(final String name, final String abbreviation,
            final String contactEmail) {
        final Caller current = caller();
        if (!current.isSiteAdmin()) {
            return failOrg(Text.get("feedback.shared.notAllowed"), Text.get("api.orgs.createNeedsSiteAdmin"));
        }
        if (name == null || name.isBlank()) {
            return failOrg(Text.get("feedback.orgCommands.nameRequired"), Text.get("feedback.orgCommands.needsName"));
        }
        final String wanted = name.trim();
        final boolean taken = getOrganizations().stream()
                .anyMatch(existing -> wanted.equalsIgnoreCase(existing.getName()));
        if (taken) {
            return failOrg(Text.get("feedback.orgCommands.duplicateName"),
                    Text.get("feedback.orgCommands.nameTaken", wanted));
        }
        final Organization org = Organization.builder()
                .name(wanted)
                .abbreviation(abbreviation)
                .contactEmail(contactEmail)
                .createdBy(current.personId())
                .created(LocalDateTime.now())
                .build();
        if (!saveOrgOrWarn(org)) {
            return null;
        }
        audit(current, org, "Organization '" + wanted + "' created");
        return org;
    }

    /**
     * Saves edits to an existing organization. Every field on the profile, the NAME included, belongs to the
     * org's own admins (user decision 2026-09-02): an organization that cannot correct its own name on the
     * pages its members read has to file a support request for a typo. {@link #canManageOrg} is the whole
     * authorization; a blank name is still refused, and the rename is audited like any other edit.
     */
    public boolean saveOrganization(final Organization org) {
        if (org == null || org.getId() == null || org.getVersion() == 0L) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (!canManageOrg(org.getId().getValue())) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.editNeedsAdmin"));
        }
        return saveAuthorized(org);
    }

    /** {@link #saveOrganization} once the caller is known to be allowed this edit (see {@link OrgSaveScope}). */
    boolean saveAuthorized(final Organization org) {
        final Caller current = caller();
        final Organization stored = findOrganization(org.getId().getValue());
        if (stored == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (org.getName() == null || org.getName().isBlank()) {
            return fail(Text.get("feedback.orgCommands.nameRequired"), Text.get("feedback.orgCommands.needsName"));
        }
        if (!saveOrgOrWarn(org)) {
            return false;
        }
        audit(current, org, OrgEditAudit.message(stored, org));
        return true;
    }

    /**
     * Page-facing edit: applies the given field values onto a FRESH read of the org (never a stale page
     * snapshot) and saves through {@link #saveOrganization}'s authorization rules.
     */
    public boolean saveOrgEdits(final String orgId, final String name, final String abbreviation,
            final String contactEmail) {
        final Organization fresh = freshOrg(orgId);
        if (fresh == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        fresh.setName(name);
        fresh.setAbbreviation(abbreviation);
        fresh.setContactEmail(contactEmail);
        return saveOrganization(fresh);
    }

    /** An uncached read of the org to edit -- an edit seed must never come from the shared cache. */
    Organization freshOrg(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return null;
        }
        return DAO.getInstance()
                .getOrganization(Organization.Id.from(orgId.trim()), Cached.NO).orElse(null);
    }

    /**
     * Adds a person to an organization (idempotent). Membership row first, then the derived
     * {@code Person.orgIds} delta. Returns false (with a growl) on refusal or failure.
     */
    public boolean addMember(final String orgId, final Person.Id personId) {
        if (findOrganization(orgId) == null || personId == null) {
            return fail(Text.get("feedback.orgCommands.addFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("api.orgs.addMembersNeedsOrgAdmin"));
        }
        return writeMembership(orgId, personId);
    }

    /**
     * Membership write for a person a people admin just CREATED. Unlike {@link #addMember} (org-admin only,
     * because pulling an EXISTING person into an org is an access change), creation tenants a brand-new
     * person into an org the creator holds {@code peopleAdmin} in -- nobody's existing access moves.
     */
    public boolean addCreatedPerson(final String orgId, final Person.Id personId) {
        if (findOrganization(orgId) == null || personId == null) {
            return fail(Text.get("feedback.orgCommands.addFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!canViewOrgPeople(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.needsPeopleAdmin"));
        }
        return writeMembership(orgId, personId);
    }

    /**
     * Membership write for a person a family manager just CREATED ({@code FamilyCommands.createFamilyMember}):
     * the new member joins every organization the family's anchor already belongs to. No admin role is
     * involved and nobody's existing access moves -- a brand-new person is tenanted where their family lives,
     * which is what rosters, pickers and the family switcher need: a person in NO org is invisible to every
     * org-scoped read, and {@code TripsResource.applyPeople} silently drops them from a roster (found
     * 2026-10-10). Gate: the anchor is a member of the org; the family-level check already happened upstream.
     */
    public boolean addCreatedFamilyMember(final String orgId, final Person.Id memberId, final Person anchor) {
        if (findOrganization(orgId) == null || memberId == null || anchor == null) {
            return fail(Text.get("feedback.orgCommands.addFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!isMember(orgId, anchor.getId())) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.familyOrgsOnly"));
        }
        return writeMembership(orgId, memberId, "family member of " + describe(anchor));
    }

    /**
     * The org-people page's add-by-email path: an exact-address lookup, so an org admin can add a person
     * they already know without a directory typeahead (the name autocomplete is site-admin-only -- search
     * across every account leaked other tenants' people to org admins). Returns {@code null} when the
     * request was fully handled here (person found and added, or refused with a growl); returns the
     * trimmed address when it belongs to NO account, publishing the {@code showInvite} ajax callback
     * param so the page can open its "invite by email?" dialog ({@link #sendOrgInvite}).
     */
    public String addMemberByEmail(final String orgId, final String email) {
        if (findOrganization(orgId) == null) {
            fail(Text.get("feedback.orgCommands.addFailed"), Text.get("feedback.orgCommands.unknownOrg"));
            return null;
        }
        if (!canManageOrg(orgId)) {
            fail(Text.get("feedback.shared.notAllowed"), Text.get("api.orgs.addMembersNeedsOrgAdmin"));
            return null;
        }
        final String addr = normalizeEmail(email);
        if (addr == null) {
            fail(Text.get("feedback.orgCommands.emailRequired"), Text.get("feedback.orgCommands.enterEmail"));
            return null;
        }
        final Person match = DAO.getInstance().getPersonByEmail(addr, Cached.NO);
        if (match == null) {
            PageFeedback.callbackParam("showInvite", true);
            return addr;
        }
        if (writeMembership(orgId, match.getId())) {
            PageFeedback.info(Text.get("feedback.orgCommands.added", match.getPreferredName(), match.getLast()));
        }
        return null;
    }

    /**
     * Emails an account invitation ({@code org-invite} MAIL template) to an address
     * {@link #addMemberByEmail} found no account for. Stateless by design: nothing is recorded and no
     * membership is pre-granted -- the admin adds the address again once the account exists. An account
     * that appears between the check and the send folds into a plain add, which is what the admin wanted.
     */
    public boolean sendOrgInvite(final String orgId, final String email) {
        final Caller current = caller();
        final Organization org = findOrganization(orgId);
        if (org == null) {
            return fail(Text.get("feedback.orgCommands.inviteFailed"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (!canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.inviteNeedsAdmin"));
        }
        final String addr = normalizeEmail(email);
        if (addr == null) {
            return fail(Text.get("feedback.orgCommands.emailRequired"), Text.get("feedback.orgCommands.enterEmail"));
        }
        final Person match = DAO.getInstance().getPersonByEmail(addr, Cached.NO);
        if (match != null) {
            return writeMembership(orgId, match.getId());
        }
        final ConfigCommands config = new ConfigCommands();
        // The invitee lands on the ORG's site when it has one (its own name, its own host), else on the
        // shared site the org is listed on -- derived from the org, never from the host the admin is on.
        final String siteUrl = SiteUrls.baseUrl(org, KnownSettings.REG_MAIL_BASE_URL, config);
        final boolean ownSite = org.hasOwnSite();
        final Map<String, Object> values = Map.of(
                "orgName", org.getName(),
                "siteName", ownSite ? org.getName() : config.siteString(KnownSettings.SITE_ORG_NAME),
                "siteHost", SiteUrls.hostOf(siteUrl),
                "createAccountUrl", inviteLoginUrl(siteUrl, addr));
        // The invite already has its org in hand, so org-first directly; the site email is the fallback
        // (REG_MAIL_REPLY_TO may hold the 'org' sentinel now, so it is resolved, never read raw).
        final MailAddressCommands addresses = new MailAddressCommands(config);
        final String replyTo = (org.getContactEmail() == null || org.getContactEmail().isBlank())
                ? addresses.orgReplyTo(KnownSettings.REG_MAIL_REPLY_TO, org) : org.getContactEmail();
        // Sent on THIS org's behalf, so it renders the org's own copy of the template when it has
        // customized one -- resolved from the org in hand, never from the host the admin happens to be on.
        final boolean sent = mailSource.get().sendManagedTemplateForOrg(StarterTemplates.ORG_INVITE_ID, orgId,
                ReaderLanguage.ofInvitee(org), values, addr,
                addresses.orgFrom(KnownSettings.REG_MAIL_FROM, org), replyTo, null, current.auditActor());
        if (!sent) {
            return fail(Text.get("feedback.shared.notSent"), Text.get("feedback.orgCommands.inviteNotSent"));
        }
        audit(current, org, "Invited " + addr + " to organization '" + org.getName() + "'");
        PageFeedback.info(Text.get("feedback.orgCommands.invitationSent", addr));
        return true;
    }

    /**
     * The invitation's link: the site's LOGIN page with the invitee's address pre-filled ({@code ?email=},
     * read into requestScope by the page -- no session for the click). Deliberately not the create-account
     * page (the pre-2026-09-01 link): an account may have appeared since the invite was sent, and the
     * login page's Next is what checks -- an existing account signs in (password, code or passkey), an
     * unknown address continues to Create Account with the email carried over. Either way the visitor
     * is on the org's site, so the existing sign-up join ({@link #joinSiteOrgOnSignup}) still applies. The
     * template token keeps its {@code createAccountUrl} name so installed rows need no re-install.
     */
    static String inviteLoginUrl(final String siteUrl, final String email) {
        return siteUrl + "/account/login.jsf?email="
                + java.net.URLEncoder.encode(email, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Trimmed address, or null unless it has at least one char on each side of an {@code @}. */
    private static String normalizeEmail(final String email) {
        final String addr = (email == null) ? "" : email.trim();
        final int at = addr.indexOf('@');
        return (at < 1 || at == addr.length() - 1) ? null : addr;
    }

    /**
     * A migration script's membership write (docs/migrations/conference-import.md): site admins only, and reached
     * from no page. The one membership writer, so the derived {@code Person.orgIds} and the audit follow as for
     * every other path; {@code how} says which import wrote it.
     */
    public boolean importMembership(final String orgId, final Person.Id personId, final String how) {
        if (!caller().isSiteAdmin()) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.importByAdmin"));
        }
        return writeMembership(orgId, personId, how);
    }

    private boolean writeMembership(final String orgId, final Person.Id personId) {
        return writeMembership(orgId, personId, null);
    }

    /**
     * @param how the audit trail's account of WHY this membership was written (null = an admin added them);
     *            the self-join paths pass the event that granted it, so a roster reviewer can tell a
     *            sign-up or a trip registration from an admin's add.
     */
    boolean writeMembership(final String orgId, final Person.Id personId, final String how) {
        final Caller current = caller();
        final Organization org = findOrganization(orgId);
        final Person person = DAO.getInstance().getPerson(personId, Cached.NO).orElse(null);
        if (person == null) {
            return fail(Text.get("feedback.orgCommands.addFailed"), Text.get("feedback.orgCommands.unknownPerson"));
        }
        if (DAO.getInstance().getOrgMember(org.getId(), personId, Cached.NO).isPresent()) {
            // Already a member: still make sure the person's own edge says so, since a person's trips are read
            // from their orgIds (OrgSet.ofPerson) and a row with no edge would hide them.
            ensureOrgEdge(person, org);
            return true;
        }
        try {
            if (!DAO.getInstance().saveOrgMember(
                    new OrgMember(org.getId(), personId, LocalDateTime.now()))) {
                return fail(Text.get("feedback.orgCommands.addFailed"), Text.get("feedback.orgCommands.joinNotSaved"));
            }
        } catch (final IOException ex) {
            log.error("Unable to save org membership {} -> {}", personId, org.getId(), ex);
            return fail(Text.get("feedback.orgCommands.addFailed"),
                    Text.get("feedback.orgCommands.membershipFailed", ex.getMessage()));
        }
        ensureOrgEdge(person, org);
        audit(current, org, "Added " + describe(person) + " to organization '" + org.getName() + "'"
                + (how == null ? "" : " (" + how + ")"));
        return true;
    }

    /** The derived {@code Person.orgIds} edge of a membership, written when it is missing. */
    private void ensureOrgEdge(final Person person, final Organization org) {
        if (!person.getOrgIds().contains(org.getId())) {
            person.getOrgIds().add(org.getId());
            savePersonOrWarn(person);
        }
    }

    /**
     * Membership write for an accommodation's CONTACT person: a hotel is global, so its contact joins the org
     * of whoever created it and, later, each org whose trip first uses the hotel. Gate: the org's admins, or a
     * lodging admin of that org, or a global lodging admin -- the people who create and use accommodations.
     * Idempotent; audited as a membership write with the reason.
     */
    public boolean addLodgingContact(final String orgId, final Person.Id personId) {
        if (findOrganization(orgId) == null || personId == null) {
            return fail(Text.get("feedback.orgCommands.addFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!canAddLodgingContact(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.contactAdminOnly"));
        }
        return writeMembership(orgId, personId, "lodging contact");
    }

    /**
     * {@link #addLodgingContact}'s gate on its own, so a caller can tell a refusal apart from a failure before
     * writing anything: a hotel operator naming an EXISTING person as the hotel's contact skips the write.
     */
    public boolean canAddLodgingContact(final String orgId) {
        final Caller current = caller();
        return canManageOrg(orgId) || current.has(PrivilegeCommands.LODGING_ADMIN, orgId)
                || current.has(PrivilegeCommands.LODGING_ADMIN);
    }

    /**
     * Removes a person from an organization. Refused for an org admin (revoke admin first -- keeps
     * {@code adminIds} inside the roster) and for the person's LAST org (every person must belong to at
     * least one organization; move them by adding the new org first).
     */
    public boolean removeMember(final String orgId, final Person.Id personId) {
        final Caller current = caller();
        final Organization org = findOrganization(orgId);
        if (org == null || personId == null) {
            return fail(Text.get("feedback.orgCommands.removeFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("api.orgs.removeMembersNeedsOrgAdmin"));
        }
        if (org.isAdmin(personId)) {
            return fail(Text.get("feedback.orgCommands.adminFirst"), Text.get("feedback.orgCommands.revokeFirst"));
        }
        if (isOnAnyOrgTrip(orgId, personId)) {
            return fail(Text.get("feedback.orgCommands.onATrip"), Text.get("feedback.orgCommands.leaveTripFirst"));
        }
        if (DAO.getInstance().getOrgMember(org.getId(), personId, Cached.NO).isEmpty()) {
            return fail(Text.get("feedback.orgCommands.notAMember"), Text.get("feedback.orgCommands.notMember"));
        }
        final Person person = DAO.getInstance().getPerson(personId, Cached.NO).orElse(null);
        if (person != null && person.getOrgIds().contains(org.getId()) && person.getOrgIds().size() <= 1) {
            return fail(Text.get("feedback.orgCommands.lastOrganization"), Text.get("feedback.orgCommands.lastOrg"));
        }
        if (!DAO.getInstance().deleteOrgMember(org.getId(), personId)) {
            return fail(Text.get("feedback.orgCommands.removeFailed"), Text.get("feedback.orgCommands.notRemoved"));
        }
        if (person != null && person.getOrgIds().remove(org.getId())) {
            savePersonOrWarn(person);
        }
        revokeOrgPrivilegesOf(org, personId);
        revokeTripRolesOf(org, personId);
        audit(current, org, "Removed " + (person == null ? personId.getValue() : describe(person))
                + " from organization '" + org.getName() + "'");
        return true;
    }

    /**
     * Strips every org-scoped privilege a departing member held here -- a grant must not outlive the
     * membership it was bounded by (grants require membership, so leaving revokes). Each revocation audits
     * its own delta through the privilege save.
     */
    private void revokeOrgPrivilegesOf(final Organization org, final Person.Id personId) {
        final PrivilegeCommands priv = privCommands();
        for (final String base : PrivilegeCommands.ORG_SCOPED_BASES) {
            final Privilege row = priv.getPrivilege(base, org.getId().getValue());
            if (row.getPeople().contains(personId)) {
                priv.savePrivilege(row.withoutPerson(personId), caller().auditActor());
            }
        }
    }

    /**
     * Strips every trip role the departing member held on this org's trips, for the same reason as
     * {@link #revokeOrgPrivilegesOf}: {@link #setTripRole} grants to the org's members only, so the role was
     * bounded by the membership that just ended. Staff who are not travelers are on no roster, so the "on a
     * trip" refusal above never sees them, and before this their Editor, Finance and Registration access
     * outlived the removal until someone took each role away by hand. EVERY trip the org owns, old ones
     * included: an old trip's roster and ledger are exactly what a removed person should stop reading.
     */
    private void revokeTripRolesOf(final Organization org, final Person.Id personId) {
        final PrivilegeCommands priv = privCommands();
        final String orgId = org.getId().getValue();
        // Fresh, like every sweep that takes a person's standing away (AccountDeletionCommands.leaveTrips): a trip
        // this JVM's near cache has not heard of yet would otherwise keep the role this exists to strip.
        for (final Trip trip : DAO.getInstance().listTrips(OrgSet.one(orgId, this, OrgSet.Need.MANAGE),
                TripWindow.recent(0), Cached.NO)) {
            revokeTripRolesOn(priv, trip, personId);
        }
    }

    /** One partition read per trip, then a save per role actually held (each save audits its own delta). */
    private void revokeTripRolesOn(final PrivilegeCommands priv, final Trip trip, final Person.Id personId) {
        for (final Privilege row : priv.getTripPrivileges(trip.getId())) {
            if (PrivilegeCommands.TRIP_SCOPED_BASES.contains(row.getName()) && row.getPeople().contains(personId)) {
                priv.savePrivilege(row.withoutPerson(personId), caller().auditActor());
            }
        }
    }

    /**
     * Grants or revokes org-admin. Granting auto-adds membership (admins are members); the org row's
     * optimistic version serializes concurrent admin edits.
     */
    public boolean setOrgAdmin(final String orgId, final Person.Id personId, final boolean admin) {
        final Caller current = caller();
        final Organization org = findOrganization(orgId);
        if (org == null || personId == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("api.orgs.adminsNeedOrgAdmin"));
        }
        if (admin == org.isAdmin(personId)) {
            return true;
        }
        if (admin && !addMember(orgId, personId)) {
            return false;
        }
        // addMember may have raced another writer on the org row; recompute the delta against a fresh read.
        final Organization fresh = DAO.getInstance()
                .getOrganization(org.getId(), Cached.NO).orElse(null);
        if (fresh == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        // Checked on the fresh row (the one being saved): revoking the ONLY admin would lock every
        // non-site-admin out of managing the org (user decision 2026-08-25).
        if (!admin && fresh.isAdmin(personId) && fresh.getAdminIds().size() <= 1) {
            return fail(Text.get("feedback.orgCommands.lastAdmin"), Text.get("feedback.orgCommands.onlyAdmin"));
        }
        if (admin) {
            fresh.getAdminIds().add(personId);
        } else {
            fresh.getAdminIds().remove(personId);
        }
        if (!saveOrgOrWarn(fresh)) {
            return false;
        }
        audit(current, fresh, (admin ? "Granted" : "Revoked") + " org admin for " + personId.getValue()
                + " on organization '" + fresh.getName() + "'");
        return true;
    }

    // ------------------------------------------------------------------ self-join (org sites)

    /**
     * The one membership write a person earns for THEMSELVES, and the only two events that earn it
     * (user-locked, 2026-09-01): creating an account on an organization's own site, and registering for
     * one of the organization's trips. Browsing an org site never joins -- an existing account reads
     * {@code acme.unitetrip.com} exactly as an outsider until it registers there or accepts an invite --
     * which is why this takes no org id from the caller: the org comes from the request's host or the
     * trip's owner, never from a parameter a page could be talked into passing.
     *
     * <p>Authorization is the event itself: the account exists (so the caller IS the person), or the
     * registration was accepted by {@code RegistrationCommands.registerParty}'s own checks. A person
     * already in the org is a no-op; an org the site or trip does not name is a no-op too, never a
     * refusal growl -- both callers are mid-flow on a page whose real work already succeeded.
     */
    private boolean selfJoin(final String orgId, final Person.Id personId, final String how) {
        if (orgId == null || orgId.isBlank() || personId == null || findOrganization(orgId) == null) {
            return false;
        }
        return writeMembership(orgId, personId, how);
    }

    /**
     * Auto-join for a brand-new account created on an ORG host: the signed-in caller (the account the
     * create page just established a session for) joins the site's organization. On a shared or marketing
     * host there is no organization to join and this answers false without a message.
     */
    public boolean joinSiteOrgOnSignup() {
        final SiteContext site = SiteContext.current();
        final Caller current = caller();
        // The platform's own site is an org site, but an account created there is a PROSPECT's, not a
        // member of the organization that runs the product.
        if (!site.isOrg() || site.isPlatformOrg() || !current.isAuthenticated()) {
            return false;
        }
        return selfJoin(site.orgId().getValue(), current.personId(), "signed up on the organization's site");
    }

    /**
     * {@link #joinSiteOrgOnSignup()} for the REST sign-up, which establishes no session: the new person is
     * named explicitly instead of read from the caller. Same rule -- an org host joins its org, the platform
     * and shared hosts join nothing.
     */
    public boolean joinSiteOrgOnSignup(final Person.Id personId) {
        final SiteContext site = SiteContext.current();
        if (!site.isOrg() || site.isPlatformOrg() || personId == null) {
            return false;
        }
        return selfJoin(site.orgId().getValue(), personId, "signed up on the organization's site");
    }

    /**
     * The native app's "choose your organization" step: picking a default organization also makes the
     * person a member of it, the way signing up on that organization's site would. Audited as a self-join
     * so a roster reviewer can tell it from an admin's add.
     */
    public boolean joinAsDefault(final String orgId, final Person.Id personId) {
        return selfJoin(orgId, personId, "chose the organization as their default in the app");
    }

    /**
     * Join-on-registration: a traveler whose registration for {@code trip} was just accepted becomes a
     * member of the trip's owning organization (a roster member who is not in the org would otherwise be
     * unremovable from a People page that never lists them). Org-less trips are a no-op.
     */
    public boolean joinOnRegistration(final Trip trip, final Person.Id travelerId) {
        if (trip == null || trip.getOrgId() == null) {
            return false;
        }
        return selfJoin(trip.getOrgId(), travelerId, "registered for trip '" + trip.getTitle() + "'");
    }

    // ------------------------------------------------------------------ org-scoped privileges

    /**
     * Whether the signed-in user holds the given base privilege in ANY of their orgs (site admin: always).
     * The menu and the shared people/mail pages gate on this -- "does an org-scoped door exist for this
     * person at all" -- while each page then enforces its own per-subject or per-org check.
     */
    public boolean holdsAnywhere(final String base) {
        return !orgsWithPriv(base).isEmpty();
    }

    /**
     * The orgs in which the signed-in user holds the given base privilege (site admin: all of them). Scans
     * every org rather than just the caller's memberships so the answer matches {@link #canViewOrgHub} --
     * the org list is small and cached, and {@link Caller#has} memoizes per request.
     */
    public List<Organization> orgsWithPriv(final String base) {
        final Caller current = caller();
        if (base == null || !current.isAuthenticated()) {
            return List.of();
        }
        if (current.isSiteAdmin()) {
            return getOrganizations();
        }
        return getOrganizations().stream()
                .filter(org -> current.has(base, org.getId().getValue()))
                .toList();
    }

    /**
     * The organizations the Admin menu names, one "Manage {name}" entry each, ahead of the site-wide items.
     *
     * <p>{@link #visibleOrgs()} minus the one case where a per-org entry is the wrong offer: a SITE admin on
     * a shared host, who reaches every tenant and would get an entry per organization. They use the
     * Organizations page there instead. On an organization's OWN site the list is that org alone (see
     * {@code visibleOrgs}), so a site admin managing Acme from {@code acme.unitetrip.com} does get
     * "Manage Acme, Inc." as their first Admin item, which is the whole point of being on that host.
     */
    public List<Organization> menuOrgs() {
        if (caller().isSiteAdmin() && !SiteContext.current().isOrg()) {
            return List.of();
        }
        return visibleOrgs();
    }

    /**
     * The orgs whose hub the signed-in user can open: the ones they administer plus the ones where they hold
     * any org-scoped privilege. Drives the menu's org entries, so reachability and the hub gate agree.
     */
    public List<Organization> visibleOrgs() {
        final Caller current = caller();
        if (!current.isAuthenticated()) {
            return List.of();
        }
        // On an organization's own site the menu names that org alone -- even for a site admin, another
        // tenant's name is not that site's business (the shared site keeps the full list).
        final SiteContext site = SiteContext.current();
        final List<Organization> onThisSite = getOrganizations().stream()
                .filter(org -> site.admits(org.getId().getValue()))
                .toList();
        if (current.isSiteAdmin()) {
            return onThisSite;
        }
        return onThisSite.stream()
                .filter(org -> canViewOrgHub(org.getId().getValue()))
                .toList();
    }

    /** Whether the signed-in user may create a trip belonging to this org. */
    public boolean canCreateTripFor(final String orgId) {
        return canManageOrg(orgId)
                || (orgId != null && !orgId.isBlank() && caller().has(PrivilegeCommands.ADD_TRIP, orgId));
    }

    /**
     * Whether the signed-in user may create a CONFERENCE for this org, or make a trip one or turn one back
     * (docs/conference.md, "Access"). Unlike trips, being an org admin is not enough: it takes
     * {@code addConference@org}, AND the org's allow-list must still offer it at the moment of use, so a site
     * admin withdrawing the feature takes effect at once rather than when each grant is revoked. Site admins may.
     */
    public boolean canCreateConferenceFor(final String orgId) {
        final Caller current = caller();
        if (current.isSiteAdmin()) {
            return true;
        }
        final Organization org = findOrganization(orgId);
        return org != null && org.mayGrant(PrivilegeCommands.ADD_CONFERENCE)
                && current.has(PrivilegeCommands.ADD_CONFERENCE, org.getId().getValue());
    }

    /** The org hub (dashboard): admins plus anyone holding an org-scoped privilege there. */
    public boolean canViewOrgHub(final String orgId) {
        if (canManageOrg(orgId)) {
            return true;
        }
        if (orgId == null || orgId.isBlank()) {
            return false;
        }
        final Caller current = caller();
        // The operational grants open the dashboard; an org's content/media editors work on its SITE.
        return PrivilegeCommands.ORG_HUB_BASES.stream().anyMatch(base -> current.has(base, orgId));
    }

    /** The org Trips page: admins, plus addTrip and addConference holders (their buttons live on it). */
    public boolean canViewOrgTrips(final String orgId) {
        return canCreateTripFor(orgId) || canCreateConferenceFor(orgId);
    }

    /**
     * The org's media library (the dashboard's Media card): site admins, global {@code mediaAdmin}, and the
     * org's own {@code mediaAdmin@org} holders -- NOT its admins as such (media editing is privilege-only,
     * like content). The library itself lives on the org's own site ({@code admin/media.jsf} is
     * host-scoped), which is where the card sends them.
     */
    public boolean canViewOrgMedia(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return false;
        }
        final Caller current = caller();
        return current.has(PrivilegeCommands.MEDIA_ADMIN) || current.isOrgEditor(orgId);
    }

    /** The org People page: admins get the controls, peopleAdmin holders a read-only browse. */
    public boolean canViewOrgPeople(final String orgId) {
        return canManageOrg(orgId)
                || (orgId != null && !orgId.isBlank() && caller().has(PrivilegeCommands.PEOPLE_ADMIN, orgId));
    }

    /**
     * Whether the signed-in user may administer this person's record: site admin, or holder of
     * {@code peopleAdmin} in an org the subject belongs to. Both org lists are tiny and
     * {@link Caller#has} memoizes per request, so this is safe inside a search-result filter.
     */
    public boolean canAdminPerson(final Person.Id subjectId) {
        final Caller current = caller();
        if (subjectId == null || !current.isAuthenticated()) {
            return false;
        }
        if (current.isSiteAdmin()) {
            return true;
        }
        final Person subject = DAO.getInstance().getPerson(subjectId, Cached.YES).orElse(null);
        if (subject == null) {
            return false;
        }
        return subject.getOrgIds().stream()
                .anyMatch(orgId -> current.has(PrivilegeCommands.PEOPLE_ADMIN, orgId.getValue()));
    }

    /**
     * Whether the signed-in user may change how this person SIGNS IN: the address their login and their sign-in
     * codes are tied to, their login row, the account itself. THE one rule for it; every path that changes
     * somebody else's sign-in asks here ({@code docs/org-admin.md}, "Changing how someone signs in").
     *
     * <p>Yourself, always, and a site admin. Anyone else needs more than {@link #canAdminPerson}, because that
     * reach follows membership and membership can be imposed: an org admin adds any account by its address and
     * may grant themselves {@code peopleAdmin}. Editing a profile on that footing is accepted (owner decision,
     * 2026-11); deciding where the person's sign-in codes are mailed is taking the account. So, all of: reach
     * over the person; the person is not a site admin and holds no site-wide privilege; {@code peopleAdmin} in
     * EVERY organization they belong to, so another tenant's member is never one org's to re-key; and for each
     * organization they administer, the caller may manage that organization, so a people admin cannot take over
     * their own org's admin.
     */
    public boolean canChangeSignInOf(final Person.Id subjectId) {
        final Caller current = caller();
        if (subjectId == null || !current.isAuthenticated()) {
            return false;
        }
        if (current.isSiteAdmin() || subjectId.equals(current.personId())) {
            return true;
        }
        // Fresh, not cached: this gates a write, and a membership added a moment ago must count.
        final Person subject = DAO.getInstance().getPerson(subjectId, Cached.NO).orElse(null);
        return subject != null
                && canAdminPerson(subjectId)
                && subject.getOrgIds().stream()
                        .allMatch(orgId -> current.has(PrivilegeCommands.PEOPLE_ADMIN, orgId.getValue()))
                && !PassCommands.isSiteAdminLogin(subject)
                && !holdsSiteWidePrivilege(subjectId)
                && managesEveryOrgAdministeredBy(subjectId);
    }

    /**
     * Whether this person holds a privilege that is not tied to one organization or trip ({@code privilegeAdmin},
     * {@code configAdmin}, the site deployer, ...). Such a login is an ordinary "user" row, so the site-admin
     * check does not see it, yet {@code privilegeAdmin} alone can grant anything on the platform. Read fresh,
     * and a read that fails counts as "yes": this decides whether an account may be re-keyed.
     */
    private boolean holdsSiteWidePrivilege(final Person.Id subjectId) {
        try {
            return privCommands().getGlobalPrivileges().stream()
                    .filter(Privilege::isGlobal)
                    .anyMatch(privilege -> privilege.getPeople().contains(subjectId));
        } catch (final RuntimeException ex) {
            log.error("Could not read the site-wide privileges while deciding a sign-in change for {}",
                    subjectId, ex);
            return true;
        }
    }

    /**
     * Whether the signed-in user may give this person their FIRST email address. Whoever may change their
     * sign-in may; so may their own family manager, which is how a member created without an address gets one
     * ({@code docs/family-accounts.md}, "Adding a missing address"). Nobody else: the first address on a
     * profile decides who can sign in as that person, since a sign-in code mailed there creates the login.
     */
    public boolean canAddEmailFor(final Person.Id subjectId) {
        if (canChangeSignInOf(subjectId)) {
            return true;
        }
        final Caller current = caller();
        if (subjectId == null || !current.isAuthenticated()) {
            return false;
        }
        return DAO.getInstance().getPerson(current.personId(), Cached.NO)
                .map(me -> me.getManagedUsers().contains(subjectId))
                .orElse(false);
    }

    /**
     * Whether the signed-in user may change the email field of this person, whose address is {@code currentEmail}
     * today: a FIRST address is {@link #canAddEmailFor}, replacing or clearing one is {@link #canChangeSignInOf}.
     * One call for a page to make once per request (each rule reads fresh), instead of spelling the choice out
     * in every attribute that depends on it.
     */
    public boolean mayChangeEmailOf(final Person.Id subjectId, final String currentEmail) {
        return currentEmail == null || currentEmail.isBlank()
                ? canAddEmailFor(subjectId) : canChangeSignInOf(subjectId);
    }

    /** Every org row, not just the person's derived {@code orgIds}: an admin missing from that list is still one. */
    private boolean managesEveryOrgAdministeredBy(final Person.Id subjectId) {
        return getOrganizations().stream()
                .filter(org -> org.isAdmin(subjectId))
                .allMatch(org -> canManageOrg(org.getId().getValue()));
    }

    /**
     * Everyone who shares an organization with {@code me}, once each: the members of every organization that
     * person belongs to. THE one "shares an organization with the caller" set, for a picker, typeahead or search
     * whose user has no people-admin standing (their own organizations' members, never another tenant's). The
     * person's organizations are read once and fresh, because the answer is a tenancy decision; the member rows
     * and the people come from the caches. Nobody for nobody, and for somebody in no organization.
     *
     * <p>It is a SET to search in memory, deliberately not a filter over the site-wide people index: that index
     * is read as a window in token order, so other tenants' matches can fill it and the caller's own colleague
     * is never handed to the filter (review finding, 2026-11-12; {@code PersonCommands.adminSearch}).
     */
    public static List<Person> fellowMembersOf(final DAO dao, final Person.Id me) {
        if (me == null) {
            return List.of();
        }
        return membersOfOrganizations(dao,
                dao.getPerson(me, Cached.NO).map(Person::getOrgIds).orElse(List.of()));
    }

    /**
     * THE way a set of organizations becomes their member people: membership rows (the source of truth, not the
     * people's derived orgIds) resolved through the caches, once each, in roster order. Every member list and
     * every people scope in this class is built here, so a rule about whom to leave out lives in one place.
     */
    private static List<Person> membersOfOrganizations(final DAO dao, final Collection<Organization.Id> orgIds) {
        final Map<Person.Id, Person> byId = new LinkedHashMap<>();
        for (final Organization.Id orgId : orgIds) {
            for (final OrgMember member : dao.getOrgMembers(orgId, Cached.YES)) {
                if (!byId.containsKey(member.getPersonId())) {
                    dao.getPerson(member.getPersonId(), Cached.YES)
                            .ifPresent(person -> byId.put(person.getId(), person));
                }
            }
        }
        return new ArrayList<>(byId.values());
    }

    /**
     * The people a picker on a page may search, for a signed-in user who is not a site admin. On a page that
     * belongs to ONE trip where the caller holds a role, that is the trip's organization's members: the
     * organization that owns the page's data, as the trip-manager picker has always been bounded. A Finance Admin
     * of an org A trip who also traveled with org B is not offered B's people there. Anywhere else, and for a
     * trip the caller has no role on, it is {@link #fellowMembersOf}.
     */
    public List<Person> pickerScope(final String tripId) {
        final Caller current = caller();
        if (!current.isAuthenticated()) {
            return List.of();
        }
        final Trip trip = tripId == null || tripId.isBlank() ? null
                : DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        if (trip != null && trip.getOrgId() != null && holdsARoleOn(current, trip)) {
            return membersOfOrganizations(DAO.getInstance(), List.of(Organization.Id.from(trip.getOrgId())));
        }
        return fellowMembersOf(DAO.getInstance(), current.personId());
    }

    private static boolean holdsARoleOn(final Caller current, final Trip trip) {
        return PrivilegeCommands.TRIP_SCOPED_BASES.stream().anyMatch(base -> current.has(base, trip.getId()));
    }

    /**
     * The org-scoped privilege bases this org may grant, allow-list-filtered -- the ONE source for both the
     * People page's toggles/chips and {@link #grantOrgPrivilege}'s enforcement, so UI and server cannot
     * drift. Empty unless the viewer can at least see the People page.
     */
    public List<String> grantableOrgPrivileges(final String orgId) {
        final Organization org = findOrganization(orgId);
        if (org == null || !canViewOrgPeople(orgId)) {
            return List.of();
        }
        return PrivilegeCommands.ORG_SCOPED_BASES.stream().filter(org::mayGrant).toList();
    }

    /** Message keys of the trip-scoped role bases' display names, as the trip editor labels them. */
    private static final Map<String, String> TRIP_ROLE_NAMES = Map.of(
            PrivilegeCommands.TRIP_MGR, "feedback.orgCommands.roleEditorAdmin",
            PrivilegeCommands.TRIP_FIN_ADMIN, "feedback.orgCommands.roleFinanceAdmin",
            PrivilegeCommands.TRIP_FIN_VIEW, "feedback.orgCommands.roleFinanceViewer",
            PrivilegeCommands.TRIP_VIEW, "feedback.orgCommands.roleViewer",
            PrivilegeCommands.CHAT_MGR, "feedback.orgCommands.roleChatAdmin",
            PrivilegeCommands.REGISTRATION_ADMIN, "feedback.orgCommands.roleRegistrationAdmin",
            PrivilegeCommands.CHECKIN_STAFF, "feedback.orgCommands.roleCheckinStaff");

    /** The trip editor's display name for a trip-scoped role base, or null when the base is not one. */
    static String tripRoleName(final String base) {
        return (base == null || !TRIP_ROLE_NAMES.containsKey(base)) ? null : roleLabel(base);
    }

    /** The role's display name in the reader's language, or the base itself when it has none. */
    private static String roleLabel(final String base) {
        return TRIP_ROLE_NAMES.containsKey(base) ? Text.get(TRIP_ROLE_NAMES.get(base)) : base;
    }

    /**
     * The trip editor's manager-role definitions ({@code name} / {@code desc} / {@code base} maps), built
     * from {@link #grantableTripBases} so the rendered role list and the {@link #setTripRole} enforcement
     * are the same filter. Replaces the list the page used to assemble inline (which could not be
     * allow-list-aware).
     */
    public List<Map<String, String>> tripRoleDefs(final Trip trip) {
        return grantableTripBases(trip).stream()
                .filter(base -> offeredOn(trip, base))
                .map(base -> roleDef(trip, base))
                .toList();
    }

    /**
     * Whether the trip editor offers this role for a NEW grant on this trip. Check-in Staff only on a
     * conference: a pilgrimage has no Check-in tab, ticket mail or check-in cards, so the role would grant
     * nothing a pilgrimage uses (owner decision 2026-11-07). Only the GRANT is withheld: a holder (left over
     * from a kind flip) still shows and can still be revoked, and a flip back to conference loses nothing.
     */
    static boolean offeredOn(final Trip trip, final String base) {
        return !PrivilegeCommands.CHECKIN_STAFF.equals(base) || trip.isConference();
    }

    private Map<String, String> roleDef(final Trip trip, final String base) {
        final String name = roleLabel(base);
        return Map.of("name", name, "desc", trip.getTitle() + " - " + name, "base", base);
    }

    /** ALL trip-scoped role bases, unfiltered -- the display list for who-holds-what (never a grant list). */
    public List<String> allTripRoleBases() {
        return PrivilegeCommands.TRIP_SCOPED_BASES;
    }

    /**
     * The roles this person holds on the trip, spanning ALL bases (a role outside the org's allow-list must
     * still show on its holder), each as a role-def map plus a {@code grantable} flag ("true"/"false") --
     * the flag drives whether the manager roster renders the chip's remove control, mirroring
     * {@link #setTripRole}'s enforcement so a rendered X can never be a refused click.
     */
    public List<Map<String, String>> heldTripRoles(final Trip trip, final Person.Id personId) {
        if (trip == null || personId == null) {
            return List.of();
        }
        final PrivilegeCommands priv = privCommands();
        final List<String> grantable = grantableTripBases(trip);
        return allTripRoleBases().stream()
                .filter(base -> priv.check(base, trip.getId(), personId))
                .map(base -> heldRoleDef(trip, base, grantable.contains(base)))
                .toList();
    }

    private Map<String, String> heldRoleDef(final Trip trip, final String base,
            final boolean grantable) {
        final String name = roleLabel(base);
        return Map.of("name", name, "desc", trip.getTitle() + " - " + name, "base", base,
                "grantable", Boolean.toString(grantable));
    }

    /**
     * The roles the viewer may still grant this person on the trip: the allow-list-filtered grant list minus
     * what they already hold -- the manager roster's per-row "Add role" menu items.
     */
    public List<Map<String, String>> addableTripRoles(final Trip trip, final Person.Id personId) {
        if (trip == null || personId == null) {
            return List.of();
        }
        final PrivilegeCommands priv = privCommands();
        return grantableTripBases(trip).stream()
                .filter(base -> offeredOn(trip, base))
                .filter(base -> !priv.check(base, trip.getId(), personId))
                .map(base -> roleDef(trip, base))
                .toList();
    }

    /** The standard roles a creator receives on their just-created trip. */
    private static final List<String> CREATOR_TRIP_BASES = List.of(PrivilegeCommands.TRIP_MGR,
            PrivilegeCommands.TRIP_VIEW, PrivilegeCommands.REGISTRATION_ADMIN);

    /**
     * Grants the caller their standard roles on a trip they JUST created -- call only from the create
     * paths (page save, REST POST), never as a general grant API: it deliberately skips the org-admin
     * gate ({@link #setTripRole}) because an {@code addTrip@org} creator is usually not an org admin,
     * and creation without the ability to edit would be useless.
     *
     * <p>The org's allow-list still bounds it (user decision 2026-08-24: no bypass). Withheld roles come
     * back as DISPLAY names for the page's warning dialog, a notice is filed to the support channel so a
     * site admin can follow up, and the {@code showRoleWarning} ajax callback param is published for the
     * page's oncomplete. An empty result means every role landed.
     */
    public List<String> grantCreatorTripRoles(final Trip trip) {
        final Caller current = caller();
        if (trip == null || trip.getOrgId() == null || !current.isAuthenticated()) {
            return List.of();
        }
        final Organization owner = findOrganization(trip.getOrgId());
        if (owner == null) {
            return List.of();
        }
        final PrivilegeCommands priv = privCommands();
        final List<String> missing = new ArrayList<>();
        // The names here are STORED (a row's description, the support notice): English for any requester.
        for (final String base : CREATOR_TRIP_BASES) {
            if (current.isSiteAdmin() || owner.mayGrant(base)) {
                final Privilege row = priv.getOrCreate(base, trip.getId(),
                        trip.getTitle() + " - " + Text.forLocale(Locale.ENGLISH, TRIP_ROLE_NAMES.get(base)));
                priv.savePrivilege(row.withNewPerson(current.personId()), current.auditActor());
            } else {
                missing.add(Text.forLocale(Locale.ENGLISH, TRIP_ROLE_NAMES.get(base)));
            }
        }
        if (!missing.isEmpty()) {
            supportSource.get().fileMissingTripRolesNotice(trip.getId(), trip.getTitle(),
                    owner.getName(), missing);
            PageFeedback.callbackParam("showRoleWarning", true);
        }
        return missing;
    }

    /**
     * {@link #addableTripRoles} for the role-picker overlay, whose subject arrives as the raw id string the
     * opening click stashed in the view (null before any row has been clicked). A distinct name, not an
     * overload: EL resolves overloads by runtime argument type and a null string would match either.
     */
    public List<Map<String, String>> addableRolesFor(final Trip trip, final String personId) {
        if (personId == null || personId.isBlank()) {
            return List.of();
        }
        return addableTripRoles(trip, Person.Id.from(personId));
    }

    /**
     * Autocomplete for the trip editor's Add Manager picker: members of the trip's owning org ONLY --
     * tenancy: an org admin must never see (or be able to search) people outside their org, so the global
     * people search is off limits here. The subject trip resolves from the page's pinned id
     * ({@code viewScope.theTripId}, the {@link BadgePhotoCommands} pattern) because an autocomplete query
     * request carries nothing else. Answers empty when the viewer may not manage the trip's roles: the
     * completion endpoint is POSTable without ever opening the dialog, so the authorization lives on the
     * data source, not the button. An org-less trip is site-admin-only territory (see
     * {@link #grantableTripBases}), and only there does the global search still back the picker.
     */
    public List<Person> completeTripManagerCandidates(final String query) {
        final Trip trip = tripFromView();
        if (trip == null || grantableTripBases(trip).isEmpty()) {
            return List.of();
        }
        // The scoping, shared with the staff picker: the owning organization's members and nobody else.
        return TripMemberSearch.complete(trip, query, this, caller().isSiteAdmin());
    }

    /**
     * The trip the editor page pins in the view, or null off-page. Seam: tests hand the trip back directly
     * ({@code ScopeUtil} needs a FacesContext).
     */
    protected Trip tripFromView() {
        final Object id = org.paulsens.trip.util.ScopeUtil.getInstance().getViewMap("theTripId");
        return (id == null) ? null : DAO.getInstance().getTrip(id.toString(), Cached.YES).orElse(null);
    }

    /** The trip-scoped role bases the given trip's org may grant (site admin: unfiltered). */
    public List<String> grantableTripBases(final Trip trip) {
        if (trip == null) {
            return List.of();
        }
        if (caller().isSiteAdmin()) {
            return PrivilegeCommands.TRIP_SCOPED_BASES;
        }
        final Organization owner = (trip.getOrgId() == null) ? null : findOrganization(trip.getOrgId());
        if (owner == null || !canManageOrg(owner.getId().getValue())) {
            return List.of();
        }
        return PrivilegeCommands.TRIP_SCOPED_BASES.stream().filter(owner::mayGrant).toList();
    }

    /**
     * Grants an org-scoped privilege to an org member. Org-admin only; the base must be one the org's
     * allow-list permits (site admins bypass the allow-list); the grantee must be a member but need NOT be
     * an org admin. The privilege save itself audits the grant delta.
     */
    public boolean grantOrgPrivilege(final String orgId, final Person.Id personId, final String base) {
        final Organization org = findOrganization(orgId);
        if (org == null || personId == null) {
            return fail(Text.get("feedback.orgCommands.grantFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.grantNeedsAdmin"));
        }
        if (!PrivilegeCommands.ORG_SCOPED_BASES.contains(base)) {
            return fail(Text.get("feedback.orgCommands.grantFailed"), Text.get("feedback.orgCommands.notScoped", base));
        }
        if (!caller().isSiteAdmin() && !org.mayGrant(base)) {
            return fail(Text.get("feedback.orgCommands.unavailable"), Text.get("feedback.orgCommands.noAccess", base));
        }
        if (!isMember(orgId, personId)) {
            return fail(Text.get("feedback.orgCommands.notAMember"), Text.get("feedback.orgCommands.grantMembersOnly"));
        }
        final PrivilegeCommands priv = privCommands();
        // Canonical description (org bases always have one): what the row MEANS beats "Acme peopleAdmin"
        // in the editor's Description column, and matches what the privilege editors themselves stamp.
        final Privilege row = priv.getOrCreate(base, org.getId().getValue(), priv.baseDescription(base));
        return priv.savePrivilege(row.withNewPerson(personId), caller().auditActor());
    }

    /**
     * Revokes an org-scoped privilege. Org-admin only, but deliberately NOT allow-list-checked: revocation
     * must keep working after a site admin restricts the org, or stale grants become unremovable.
     */
    public boolean revokeOrgPrivilege(final String orgId, final Person.Id personId, final String base) {
        if (findOrganization(orgId) == null || personId == null) {
            return fail(Text.get("feedback.orgCommands.revokeFailed"), Text.get("api.orgs.unknownOrgOrPerson"));
        }
        if (!canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.revokeNeedsAdmin"));
        }
        final PrivilegeCommands priv = privCommands();
        final Privilege row = priv.getPrivilege(base, orgId);
        if (!row.getPeople().contains(personId)) {
            return true;
        }
        return priv.savePrivilege(row.withoutPerson(personId), caller().auditActor());
    }

    /** Message keys of the org-scoped privilege bases' display names (the trip roster's labels). */
    private static final Map<String, String> ORG_PRIV_NAMES = Map.ofEntries(
            Map.entry(PrivilegeCommands.PEOPLE_ADMIN, "feedback.orgCommands.privPeopleAdmin"),
            Map.entry(PrivilegeCommands.ADD_TRIP, "feedback.orgCommands.privCreateTrips"),
            Map.entry(PrivilegeCommands.ADD_CONFERENCE, "feedback.orgCommands.privCreateConferences"),
            Map.entry(PrivilegeCommands.EMAIL_ADMIN, "feedback.orgCommands.privEmailAdmin"),
            Map.entry(PrivilegeCommands.PAYMENTS_ADMIN, "feedback.orgCommands.privPaymentsAdmin"),
            Map.entry(PrivilegeCommands.EDITOR, "feedback.orgCommands.privOrgEditor"),
            Map.entry(PrivilegeCommands.WEBDEV, "feedback.orgCommands.privOrgWebDev"),
            Map.entry(PrivilegeCommands.DOC_ADMIN, "feedback.orgCommands.privDocAdmin"),
            Map.entry(PrivilegeCommands.AUDIT_ADMIN, "feedback.orgCommands.privAuditViewer"),
            Map.entry(PrivilegeCommands.LODGING_ADMIN, "feedback.orgCommands.privLodgingAdmin"),
            Map.entry(PrivilegeCommands.VIEW_FINANCES, "feedback.orgCommands.roleFinanceViewer"));

    /** The display name of an org-scoped privilege base ("People Admin"), or the base itself when unnamed. */
    static String orgPrivName(final String base) {
        return ORG_PRIV_NAMES.containsKey(base) ? Text.get(ORG_PRIV_NAMES.get(base)) : base;
    }

    /** One org-scoped privilege and who holds it here: a row of the settings page's Privileges tab. */
    public record OrgPrivilegeRow(String base, String name, String description, List<String> holders) {
    }

    /**
     * Every org-scoped privilege with the people holding it in this org, in {@code ORG_SCOPED_BASES} order --
     * the read-only "who holds what" table on the settings page's Privileges tab. Grants and revokes stay on
     * the People page, where the allow-list and membership are enforced; this only reports. Spans ALL org
     * bases, like {@link #heldOrgPrivs}, so a grant outside the current allow-list still shows. Org admins
     * and site admins only (the page's own gate), empty for everyone else.
     */
    public List<OrgPrivilegeRow> orgPrivilegeRows(final String orgId) {
        if (orgId == null || orgId.isBlank() || !canManageOrg(orgId)) {
            return List.of();
        }
        return PrivilegeCommands.ORG_SCOPED_BASES.stream()
                .map(base -> orgPrivilegeRow(base, orgId))
                .toList();
    }

    private OrgPrivilegeRow orgPrivilegeRow(final String base, final String orgId) {
        final PersonCommands people = PersonCommands.getPersonCommands();
        final List<String> holders = privCommands().getPeopleWithPriv(List.of(base), orgId).stream()
                .map(people::getPerson)
                .map(PersonNames::display)
                .toList();
        return new OrgPrivilegeRow(base, orgPrivName(base),
                PrivilegeCommands.canonicalDescription(base), holders);
    }

    /**
     * The org-scoped privileges this person holds here, each as a {@code name}/{@code desc}/{@code base}
     * map -- the People page's chip row. Spans ALL org bases (a grant outside the current allow-list must
     * still show on its holder) and carries no grantable flag, because {@link #revokeOrgPrivilege} is
     * deliberately not allow-list-checked: every rendered chip is removable by an org admin.
     */
    public List<Map<String, String>> heldOrgPrivs(final String orgId, final Person.Id personId) {
        if (personId == null || !canViewOrgPeople(orgId)) {
            return List.of();
        }
        final PrivilegeCommands priv = privCommands();
        return PrivilegeCommands.ORG_SCOPED_BASES.stream()
                .filter(base -> priv.check(base, orgId, personId))
                .map(this::orgPrivDef)
                .toList();
    }

    /**
     * The org-scoped privileges an admin may still grant this person: {@link #grantableOrgPrivileges}
     * (the allow-list filter) minus what they already hold -- the chip row's "+ Add privilege" menu.
     */
    public List<Map<String, String>> addableOrgPrivs(final String orgId,
            final Person.Id personId) {
        if (personId == null) {
            return List.of();
        }
        final PrivilegeCommands priv = privCommands();
        return grantableOrgPrivileges(orgId).stream()
                .filter(base -> !priv.check(base, orgId, personId))
                .map(this::orgPrivDef)
                .toList();
    }

    /**
     * {@link #addableOrgPrivs} for the privilege-picker overlay, whose subject arrives as the raw id
     * string the opening click stashed in the view (null before any row has been clicked). A distinct
     * name, not an overload: EL resolves overloads by runtime argument type and a null string would
     * match either.
     */
    public List<Map<String, String>> addableOrgPrivsFor(final String orgId,
            final String personId) {
        if (personId == null || personId.isBlank()) {
            return List.of();
        }
        return addableOrgPrivs(orgId, Person.Id.from(personId));
    }

    private Map<String, String> orgPrivDef(final String base) {
        return Map.of("name", orgPrivName(base),
                "desc", privCommands().baseDescription(base), "base", base);
    }

    /**
     * Grants or revokes a trip-scoped role -- the server-side enforcement behind the trip editor's manager
     * checkboxes. Site admin, or an admin of the trip's org whose allow-list permits the base.
     */
    public boolean setTripRole(final String tripId, final Person.Id personId, final String base,
            final boolean granted) {
        final Trip trip = (tripId == null || tripId.isBlank()) ? null
                : DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        if (trip == null || personId == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.noTripOrPerson"));
        }
        if (!caller().isSiteAdmin() && !canManageOrg(trip.getOrgId())) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.rolesNeedAdmin"));
        }
        if (!grantableTripBases(trip).contains(base)) {
            return fail(Text.get("feedback.orgCommands.unavailable"), Text.get("feedback.orgCommands.notARole", base));
        }
        if (granted && !offeredOn(trip, base)) {
            return fail(Text.get("feedback.orgCommands.unavailable"), Text.get("feedback.orgCommands.conferenceOnly"));
        }
        // Tenancy: an org's trip roles go to that org's members, period (the same stance as
        // grantOrgPrivilege, site admins included). Revokes stay unchecked so a departed member's
        // stale role is still removable. Org-less trips have no boundary to enforce.
        if (granted && trip.getOrgId() != null && !trip.getOrgId().isBlank()
                && !isMember(trip.getOrgId(), personId)) {
            return fail(Text.get("feedback.orgCommands.notAMember"), Text.get("feedback.orgCommands.rolesMembersOnly"));
        }
        final PrivilegeCommands priv = privCommands();
        final Privilege row;
        try {
            row = priv.getOrCreate(base, trip.getId(), base + " for trip '" + trip.getTitle() + "'");
        } catch (final IllegalArgumentException notStorable) {
            // A trip whose id is not a canonical UUID cannot carry a scoped row (it would read back as
            // GLOBAL): say so instead of 500-ing the page. The demo seeds carry UUIDs now, so this guards
            // imported or hand-made rows -- it fired on the readable seed ids until 2026-09-07.
            return fail(Text.get("feedback.orgCommands.notStored"), notStorable.getMessage());
        }
        final Privilege changed = granted ? row.withNewPerson(personId) : row.withoutPerson(personId);
        // Same-object means no membership change; skip the no-op save (and its "unchanged" audit row).
        return changed == row || priv.savePrivilege(changed, caller().auditActor());
    }

    // ------------------------------------------------------------------ org-bounded mail merge

    /** Whether the signed-in user may use the mail-merge surface at all. */
    public boolean canMail() {
        return caller().isSiteAdmin() || holdsAnywhere(PrivilegeCommands.EMAIL_ADMIN);
    }

    /**
     * Every address the signed-in user may mail, lower-cased -- or {@code null} for a site admin
     * (unrestricted). For an {@code emailAdmin@org} holder: the members of each such org plus the rosters of
     * those orgs' trips. Computed on demand only (send/search time) -- never per row at render.
     */
    public java.util.Set<String> allowedRecipientEmails() {
        if (caller().isSiteAdmin()) {
            return null;
        }
        final java.util.Set<String> allowed = new java.util.HashSet<>();
        for (final Organization org : orgsWithPriv(PrivilegeCommands.EMAIL_ADMIN)) {
            getMembers(org).forEach(member -> addEmail(allowed, member.getEmail()));
            for (final Trip trip : orgTrips(org.getId().getValue())) {
                for (final Person.Id personId : trip.getPeople()) {
                    DAO.getInstance().getPerson(personId, Cached.YES)
                            .ifPresent(person -> addEmail(allowed, person.getEmail()));
                }
            }
        }
        return allowed;
    }

    /** Whether the signed-in user may mail this trip's roster (bounds the mail page's trip picker AND its
     *  roster listing, so a forged trip id cannot enumerate another tenant's addresses). */
    public boolean canMailTrip(final String tripId) {
        final Trip trip = (tripId == null || tripId.isBlank()) ? null
                : DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        if (trip == null || !canMail()) {
            return false;
        }
        if (caller().isSiteAdmin()) {
            return true;
        }
        return trip.getOrgId() != null
                && caller().has(PrivilegeCommands.EMAIL_ADMIN, trip.getOrgId());
    }

    /** The trips whose rosters the signed-in user may mail, newest first. */
    public List<Trip> mailableTrips(final int limit) {
        if (!canMail()) {
            return List.of();
        }
        // Site-gated like every trip picker: the merge page resolves its pick through TripCommands.getTrip,
        // which answers blank for a trip this host does not reach (a hosted org's roster is mailed from
        // the org's own host). Read from the orgs the caller may mail only, so each one's window is exact.
        final Caller current = caller();
        final OrgSet mailable = current.isSiteAdmin() ? OrgSet.reachableHere()
                : OrgSet.reachableHere().filter(orgId -> OrgSet.Need.MAIL.allows(this, current, orgId));
        final List<Trip> recent = DAO.getInstance().listTrips(mailable, TripWindow.recent(limit), Cached.YES);
        if (current.isSiteAdmin()) {
            return recent;
        }
        return recent.stream().filter(trip -> canMailTrip(trip.getId())).toList();
    }

    /** People search bounded to the addresses the signed-in user may mail (site admin: unbounded). */
    public List<Person> searchMailablePeople(final String query, final int limit) {
        if (!canMail()) {
            return List.of();
        }
        final java.util.Set<String> allowed = allowedRecipientEmails();
        return PersonCommands.getPersonCommands().searchPeople(query, limit * 4).stream()
                .filter(person -> allowed == null || isAllowedEmail(allowed, person.getEmail()))
                .limit(limit)
                .toList();
    }

    // ------------------------------------------------------------------ sending domains
    //
    // SES only accepts a From on a domain it has verified, so every From box in the app is a domain
    // DROPDOWN plus a typed mailbox (/WEB-INF/mailFromComposer.xhtml). What an org may EVER use is its
    // candidates: the shared sending domains (KnownSettings.MAIL_SHARED_DOMAINS) plus its own custom domain,
    // both narrowed to what SES verifies. Another tenant's domain is never a candidate, whatever any list
    // says. Within the candidates a site admin may narrow an org further (Organization.mailDomains); an org
    // never narrowed (null or empty list) may use all of its candidates. Site-level mail (no org) gets the
    // shared domains only: it goes out for every organization.

    /** The address composer/splitter, over every domain SES verifies (the candidates narrow it per org). */
    private MailAddressCommands mailAddr() {
        MailAddressCommands addr = mailAddrCache;
        if (addr == null) {
            addr = new MailAddressCommands(MailCommands::siteVerifiedDomains);
            mailAddrCache = addr;
        }
        return addr;
    }

    /** The organizations' own sending addresses and the base-domain tenancy rule (docs/org-admin.md). */
    private static OrgSendingAddress orgMail() {
        return new OrgSendingAddress();
    }

    /** The shared sending domains (every org may use them), as configured; never null. */
    public List<String> sharedSendingDomains() {
        return MailAddressCommands.sharedDomains(new ConfigCommands());
    }

    /**
     * Every domain this organization could be allowed to send from: the shared sending domains plus its own
     * custom domain, narrowed to what SES verifies right now, in SES's sorted order. What the site admin's
     * allow-list (Email tab) chooses among; an unknown org gets the shared domains.
     */
    public List<String> candidateDomains(final String orgId) {
        return candidates(findOrganization(orgId));
    }

    /** Whether {@code domain} is a shared sending domain (the Email tab's label: "shared" vs "this org's"). */
    public boolean isSharedDomain(final String domain) {
        return domain != null && sharedSendingDomains().contains(domain.trim().toLowerCase(Locale.ROOT));
    }

    /** The domains this organization's From addresses may use -- its allow-list within its {@link
     *  #candidateDomains candidates} (a domain dropped in SES stops being offered even if still listed). */
    public List<String> mailDomains(final String orgId) {
        return allowedDomains(findOrganization(orgId));
    }

    /** {@link #mailDomains} for the org that owns a trip; an org-less trip gets the site-wide list. */
    public List<String> mailDomainsForTrip(final Trip trip) {
        return allowedDomains(ownerOf(trip));
    }

    /**
     * Whether this organization may send as {@code from} ({@link #orgMaySendAs}; blank org id = the site rung, the
     * shared domains). For edges that take a From as text, such as the trips API's payment settings, so they
     * enforce what the page's composer offers.
     */
    public boolean isOrgFromSendable(final String orgId, final String from) {
        return orgMaySendAs(findOrganization(orgId), from);
    }

    /** THE "may this org send as this From" rule: one of its own addresses ({@link OrgSendingAddress#isOwnAddress}),
     *  or a well-formed mailbox on one of its allowed domains that is not another tenant's on the base domain. */
    private boolean orgMaySendAs(final Organization org, final String from) {
        return orgMail().isOwnAddress(org, from)
                || mailAddr().isSendable(from, allowedDomains(org)) && orgMail().fromProblem(org, from) == null;
    }

    /** The org's preferred domain when it is still allowed, else "" (the composer picks the first). */
    public String defaultMailDomain(final String orgId) {
        return preferredDomain(findOrganization(orgId));
    }

    /** {@link #defaultMailDomain} for the org that owns a trip. */
    public String defaultMailDomainForTrip(final Trip trip) {
        return preferredDomain(ownerOf(trip));
    }

    /** The allow-list as one display string for the Organizations table -- "any verified" when unset. */
    public String mailDomainsLabel(final Organization org) {
        final List<String> stored = (org == null) ? null : org.getMailDomains();
        return (stored == null || stored.isEmpty()) ? Text.get("feedback.orgCommands.anyVerified")
                : String.join(", ", stored);
    }

    /** The raw allow-list for the site-admin editor: what IS checked, empty meaning "not restricted". */
    public List<String> storedMailDomains(final String orgId) {
        final Organization org = findOrganization(orgId);
        final List<String> stored = (org == null) ? null : org.getMailDomains();
        return (stored == null) ? List.of() : List.copyOf(stored);
    }

    /**
     * A page's multi-select value normalized to a string list, whatever shape the request left behind.
     *
     * <p>A rendered {@code selectManyCheckbox} decodes to an {@code Object[]}, but a DISABLED one never
     * decodes at all, so its binding keeps the {@code List} that {@code initPage} seeded -- exactly what an
     * ORG admin's Save Profile posts, since the sending-domain allow-list is a site-admin-only row. The
     * pages used to call {@code util.asList}, whose only parameter is {@code Object[]}: handed a List it
     * threw an EL {@code MethodNotFoundException} that aborted the whole command handler mid-ajax, so the
     * save neither happened nor said anything (the 2026-09-02 "the abbreviation edit does nothing" report).
     * Accepting both shapes here, in Java, is what keeps one shared include safe for both audiences.
     */
    public List<String> asStringList(final Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof Object[] array) {
            return textOf(Arrays.stream(array));
        }
        if (value instanceof Collection<?> items) {
            return textOf(items.stream());
        }
        return textOf(Stream.of(value));
    }

    private static List<String> textOf(final Stream<?> values) {
        return values.filter(value -> value != null)
                .map(Object::toString)
                .filter(text -> !text.isBlank())
                .toList();
    }

    /** The org's stored subdomain slug for the site-admin editor ("" when the org has no subdomain site). */
    public String storedSlug(final String orgId) {
        final Organization org = findOrganization(orgId);
        return (org == null || org.getSlug() == null) ? "" : org.getSlug();
    }

    private Organization ownerOf(final Trip trip) {
        return (trip == null) ? null : findOrganization(trip.getOrgId());
    }

    private List<String> allowedDomains(final Organization org) {
        final List<String> candidates = candidates(org);
        final List<String> restricted = (org == null) ? null : org.getMailDomains();
        if (restricted == null || restricted.isEmpty()) {
            return orgMail().withAliasDomain(org, candidates);
        }
        final java.util.Set<String> wanted = restricted.stream()
                .filter(domain -> domain != null && !domain.isBlank())
                .map(domain -> domain.trim().toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
        return orgMail().withAliasDomain(org, candidates.stream().filter(wanted::contains).toList());
    }

    /** The shared domains plus the org's custom domain (none for a null org), as SES verifies them. */
    private List<String> candidates(final Organization org) {
        final java.util.Set<String> owned = new java.util.HashSet<>(sharedSendingDomains());
        final String custom = (org == null) ? null : CustomDomains.normalize(org.getCustomDomain());
        if (custom != null) {
            owned.add(custom);
        }
        return MailCommands.siteVerifiedDomains().stream().filter(owned::contains).toList();
    }

    private String preferredDomain(final Organization org) {
        final String wanted = (org == null || org.getDefaultMailDomain() == null) ? ""
                : org.getDefaultMailDomain().trim().toLowerCase(Locale.ROOT);
        return allowedDomains(org).contains(wanted) ? wanted : "";
    }

    /** {@link #saveOrgEdits(String, String, String, String, List, String, String)} leaving the slug alone. */
    public boolean saveOrgEdits(final String orgId, final String name, final String abbreviation,
            final String contactEmail, final List<String> domains, final String defaultDomain) {
        return saveOrgEdits(orgId, name, abbreviation, contactEmail, domains, defaultDomain, null);
    }

    /** The 7-arg save leaving the org's shared-sites choice alone. */
    public boolean saveOrgEdits(final String orgId, final String name, final String abbreviation,
            final String contactEmail, final List<String> domains, final String defaultDomain, final String slug) {
        return saveOrgEdits(orgId, name, abbreviation, contactEmail, domains, defaultDomain, slug, null);
    }

    /** The 8-arg save leaving the org's shared-site Register target and custom domain alone. */
    public boolean saveOrgEdits(final String orgId, final String name, final String abbreviation,
            final String contactEmail, final List<String> domains, final String defaultDomain,
            final String slug, final Boolean allowShared) {
        return saveOrgEdits(orgId, name, abbreviation, contactEmail, domains, defaultDomain, slug, allowShared,
                null, null);
    }

    /** The org profile pages' ONE save: {@link #saveOrgEdits} taking the form as typed. Faces decodes an emptied
     *  field as null, read there as "leave it alone", so an emptied Subdomain or Custom Domain posts blank: clear. */
    public boolean saveOrgProfile(final String orgId, final String name, final String abbreviation,
            final String contactEmail, final List<String> domains, final String defaultDomain,
            final String slug, final Boolean allowShared, final String registerTarget, final String customDomain) {
        return saveOrgEdits(orgId, name, abbreviation, contactEmail, domains, defaultDomain,
                slug == null ? "" : slug, allowShared, registerTarget, customDomain == null ? "" : customDomain);
    }

    /**
     * The settings page's Email tab save: the sending-domain allow-list (site admins only, as on the profile)
     * and the default domain, and nothing else. A tab of its own must not re-post the Profile tab's fields --
     * after a refused profile save those are typed values that were never stored, and the Email Save would
     * quietly store them.
     */
    public boolean saveOrgMailDomains(final String orgId, final List<String> domains, final String defaultDomain) {
        final Organization fresh = freshOrg(orgId);
        if (fresh == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (caller().isSiteAdmin()) {
            fresh.setMailDomains(cleanDomains(domains));
        }
        fresh.setDefaultMailDomain(chosenDefault(fresh, defaultDomain));
        return OrgSaveScope.SITE_CONFIG.save(this, fresh);
    }

    /** Whether the org currently allows shared sites to show its content (the profile checkbox's seed). */
    public boolean storedAllowSharedSites(final String orgId) {
        final Organization org = findOrganization(orgId);
        return org == null || org.allowsSharedSites();
    }

    /** The org's shared-site Register target as its name (the profile radio's seed); the default when unset. */
    public String storedRegisterTarget(final String orgId) {
        final Organization org = findOrganization(orgId);
        return (org == null ? SharedSiteRegisterTarget.DETAIL_PAGE : org.registerTarget()).name();
    }

    /**
     * The full profile save with the mail-domain and subdomain rows: {@code domains} (the site-admin allow-list) and
     * {@code slug} (the org's subdomain) are applied ONLY for a site admin -- an org admin's post carries the same
     * fields, and silently ignoring them is what keeps the shared include safe to render for both. {@code
     * defaultDomain} is an org-admin choice, kept only while the allow-list still permits it, and so is {@code
     * allowShared} -- the org side of the shared-site gate ({@link Organization#getAllowSharedSites()}; null = leave it
     * alone) -- and {@code registerTarget}, where a shared site's Register link sends a visitor ({@link
     * SharedSiteRegisterTarget} name; null = leave it alone, an unknown name = the default). The default is stored as
     * null, like {@code allowShared}, so every existing row already holds it. {@code customDomain} (site admins only,
     * like the slug; null = leave it alone, blank = clear; the pages post through {@link #saveOrgProfile}) is the org's
     * tier-2 domain ({@link #applyCustomDomain}). Ten positions is the limit: a new profile field gets its own save
     * like {@link #saveOrgMailDomains}, or a record, never an eleventh String a caller can swap unnoticed.
     */
    public boolean saveOrgEdits(final String orgId, final String name, final String abbreviation,
            final String contactEmail, final List<String> domains, final String defaultDomain,
            final String slug, final Boolean allowShared, final String registerTarget, final String customDomain) {
        final Organization fresh = freshOrg(orgId);
        if (fresh == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        fresh.setName(name);
        fresh.setAbbreviation(abbreviation);
        fresh.setContactEmail(contactEmail);
        if (caller().isSiteAdmin()) {
            fresh.setMailDomains(cleanDomains(domains));
            if (!applySlug(fresh, slug) || !applyCustomDomain(fresh, customDomain)) {
                return false;
            }
        }
        if (allowShared != null) {
            fresh.setSharedSitesAllowed(allowShared);
        }
        if (registerTarget != null) {
            final SharedSiteRegisterTarget target = SharedSiteRegisterTarget.from(registerTarget);
            fresh.setSharedSiteRegisterTarget(target == SharedSiteRegisterTarget.DETAIL_PAGE ? null : target.name());
        }
        fresh.setDefaultMailDomain(chosenDefault(fresh, defaultDomain));
        if (!OrgSaveScope.SITE_CONFIG.save(this, fresh)) {
            return false;
        }
        if (fresh.getSlug() != null) {
            // A subdomain's first assignment seeds the home page and starter Editable Pages, each once (growls on
            // failure).
            ensureHomePage(orgId);
            new SitePageCommands(callerSource).ensureStarterPages(orgId);
        }
        return true;
    }

    /**
     * Seeds the organization's default home page (see {@code OrgPageBootstrap}) the first time it is asked
     * for -- on the subdomain's assignment, and lazily from the org dashboard for an org whose slug predates
     * seeding. Exactly once per org: the org row records the seeding, so an org that later empties its page
     * keeps it empty. Site admins and the org's own admins may trigger it; everyone else is a no-op.
     *
     * @return whether the org now has (or already had) its seeded page; false when it has no subdomain, the
     *         caller may not manage it, or the seed failed (with a growl)
     */
    public boolean ensureHomePage(final String orgId) {
        final Organization org = freshOrg(orgId);
        if (org == null || org.getSlug() == null || org.getSlug().isBlank()) {
            return false;
        }
        if (org.getHomePageSeededAt() != null) {
            return true;
        }
        if (!canManageOrg(orgId)) {
            return false;
        }
        return seedHomePage(org);
    }

    private boolean seedHomePage(final Organization org) {
        if (org.isPlatform()) {
            // The platform org's page is the marketing page, seeded by bootstrap-marketing-page.sh under
            // its own key: starter rows here would land on that page beside them.
            org.setHomePageSeededAt(LocalDateTime.now());
            return saveOrgOrWarn(org);
        }
        final String pageKey = OrgPageBootstrap.pageKey(org.getId());
        try {
            if (!seedIfEmpty(pageKey, OrgPageBootstrap.rows(org, OrgCommands::currentTemplateVersion))) {
                return fail(Text.get("feedback.orgCommands.homeNotCreated"),
                        Text.get("feedback.orgCommands.starterNotSavedFor", org.getName()));
            }
        } catch (final RuntimeException ex) {
            log.error("Unable to seed the home page of organization {}", org.getId(), ex);
            return fail(Text.get("feedback.orgCommands.homeNotCreated"),
                    Text.get("feedback.orgCommands.starterNotSaved", ex.getMessage()));
        }
        org.setHomePageSeededAt(LocalDateTime.now());
        if (!saveOrgOrWarn(org)) {
            return false;
        }
        audit(caller(), org, "Default home page seeded for the site '" + org.getSlug() + "'");
        return true;
    }

    /**
     * Saves a page's starter rows when the page has no sections yet; a page someone already authored by hand is
     * theirs, so seeding only ever fills an EMPTY page. Shared by an organization's home page and a conference's
     * page (TripPageCommands). Throws on a read failure; false when a row could not be saved.
     */
    static boolean seedIfEmpty(final String pageKey, final List<ContentInstance> rows) {
        if (!DAO.getInstance().getContentForSection(pageKey, Cached.NO).isEmpty()) {
            return true;
        }
        final int retain = ContentCommands.retainCount(new ConfigCommands());
        for (final ContentInstance row : rows) {
            if (!DAO.getInstance().saveContent(row, retain)) {
                return false;
            }
        }
        return true;
    }

    /** The version a starter row pins: the template's CURRENT one, or 1 when it cannot be read. */
    static int currentTemplateVersion(final String templateId) {
        try {
            return DAO.getInstance().getTemplate(templateId, Cached.NO)
                    .map(ContentTemplate::getVersion)
                    .filter(version -> version > 0)
                    .orElse(1);
        } catch (final RuntimeException ex) {
            log.warn("Unable to read template {} while seeding a home page; pinning v1", templateId, ex);
            return 1;
        }
    }

    /**
     * The subdomain labels no org may claim: platform names (present and plausible future), mail
     * plumbing, and anything an attacker could pass off as the product itself. Checked at ASSIGNMENT --
     * retrofitting a reservation would evict a live tenant, so err on the side of reserving now.
     * {@code www} is deliberately NOT here: it names the platform's own organization
     * ({@link Organization#PLATFORM_SLUG}), assigned once by a site admin like any slug; uniqueness
     * keeps a second claim out.
     */
    static final java.util.Set<String> RESERVED_SLUGS = java.util.Set.of(
            "mail", "smtp", "imap", "pop", "bounce", "mx", "ns1", "ns2", "api", "app", "admin",
            "static", "cdn", "assets", "files", "my", "status", "support", "help", "blog", "docs", "dev",
            "test", "staging", "demo", "login", "auth", "sso", "account", "accounts", "secure", "billing",
            "pay", "payments", "unitetrip", "autodiscover", "autoconfig", "mta-sts", "unsubscribe",
            "partner", "socio");

    /**
     * The platform organization's id (the org holding {@link Organization#PLATFORM_SLUG}), or null while
     * none does. A cached read: it sits on the marketing page's edit gate.
     */
    static Organization.Id platformOrgId() {
        try {
            return DAO.getInstance().getOrganizations(Cached.YES).stream()
                    .filter(Organization::isPlatform)
                    .map(Organization::getId)
                    .findFirst()
                    .orElse(null);
        } catch (final RuntimeException ex) {
            log.error("Unable to read the organizations looking for the platform org", ex);
            return null;
        }
    }

    /** Lowercase DNS-label grammar: no leading/trailing hyphen, 63 chars max. */
    private static final java.util.regex.Pattern SLUG_SHAPE =
            java.util.regex.Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");

    /**
     * Applies the site-admin's slug edit onto the org being saved, or refuses (growl + false) when the
     * value is malformed, reserved, or already another org's. {@code null} means "leave it alone" (callers
     * without a slug field in hand); an explicit BLANK clears it -- the ONLINE downgrade to the shared-site
     * tier, with the org's data and content kept for a later re-assignment.
     */
    private boolean applySlug(final Organization org, final String slug) {
        if (slug == null) {
            return true;
        }
        if (slug.isBlank()) {
            org.setSlug(null);
            return true;
        }
        final String wanted = slug.trim().toLowerCase(Locale.ROOT);
        if (!SLUG_SHAPE.matcher(wanted).matches()) {
            return fail(Text.get("feedback.orgCommands.badSlug"), Text.get("feedback.orgCommands.subdomainRule"));
        }
        if (RESERVED_SLUGS.contains(wanted)) {
            return fail(Text.get("feedback.orgCommands.slugReserved"),
                    Text.get("feedback.orgCommands.slugIsReserved", wanted));
        }
        // An unchanged slug skips the mailbox rule, which may have grown since: aliasOf just gives it no alias.
        final String mailbox = wanted.equals(org.getSlug()) ? null : orgMail().slugProblem(org, wanted);
        if (mailbox != null) {
            return fail(Text.get("feedback.orgCommands.slugReserved"), mailbox);
        }
        final boolean taken = DAO.getInstance().getOrganizations(Cached.NO).stream()
                .anyMatch(other -> !other.getId().equals(org.getId()) && wanted.equals(other.getSlug()));
        if (taken) {
            return fail(Text.get("feedback.orgCommands.slugTaken"), Text.get("feedback.orgCommands.slugInUse", wanted));
        }
        org.setSlug(wanted);
        return true;
    }

    /**
     * Applies the site-admin's custom-domain edit onto the org being saved (AFTER its slug, which it needs), or
     * refuses (growl + false); null leaves it alone, blank clears it (online, like a slug). The rules are
     * {@link CustomDomains#claimProblem}, then a new claim's live HTTPS proof ({@link DomainProbe}). Clearing the
     * slug clears the domain: an org without a site has no address.
     */
    private boolean applyCustomDomain(final Organization org, final String customDomain) {
        final boolean hasSite = org.hasOwnSite();
        final String wanted = CustomDomains.normalize(customDomain);
        if (!hasSite || (customDomain != null && wanted == null)) {
            // The form re-posts the stored domain beside a cleared slug: that is the clear, not a new claim.
            final boolean asked = wanted != null && !wanted.equals(CustomDomains.normalize(org.getCustomDomain()));
            org.setCustomDomain(null);
            return hasSite || !asked || fail(Text.get("feedback.orgCommands.slugFirst"), CustomDomains.needsSlug());
        }
        if (customDomain == null) {
            return true;
        }
        final String problem = CustomDomains.claimProblem(wanted, org.getId(), DAO.getInstance().getOrganizations(
                Cached.NO), new ConfigCommands().getString(KnownSettings.SITE_ORGSITES_BASE_DOMAIN),
                sharedSendingDomains());
        if (problem != null) {
            return fail(Text.get("feedback.orgCommands.invalidDomain"), problem);
        }
        final String unreachable = DomainProbe.newClaimProblem(wanted, org.getCustomDomain());
        if (unreachable != null) {
            return fail(Text.get("feedback.orgCommands.domainNotSaved"), unreachable);
        }
        org.setCustomDomain(wanted);
        return true;
    }

    /** The org's stored custom domain for the site-admin editor ("" when it has none). */
    public String storedCustomDomain(final String orgId) {
        final Organization org = findOrganization(orgId);
        final String domain = (org == null) ? null : CustomDomains.normalize(org.getCustomDomain());
        return domain == null ? "" : domain;
    }

    /** Null (never restricted) for an empty pick, else the lower-cased, de-duplicated list. */
    private static List<String> cleanDomains(final List<String> domains) {
        if (domains == null) {
            return null;
        }
        final List<String> clean = domains.stream()
                .filter(domain -> domain != null && !domain.isBlank())
                .map(domain -> domain.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .sorted()
                .toList();
        return clean.isEmpty() ? null : clean;
    }

    /** The submitted default domain, kept only when the org's (just-updated) allow-list permits it. */
    private String chosenDefault(final Organization org, final String defaultDomain) {
        if (defaultDomain == null || defaultDomain.isBlank()) {
            return null;
        }
        final String wanted = defaultDomain.trim().toLowerCase(Locale.ROOT);
        return allowedDomains(org).contains(wanted) ? wanted : null;
    }

    /**
     * The organization whose mail settings drive the merge page for this caller, or null. For a SITE admin
     * it is the org whose own site this request is on, and null on a shared host: they hold emailAdmin
     * everywhere, so "the first org alphabetically" would be an arbitrary tenant's contact address and
     * allow-list standing in for the whole site.
     */
    public Organization mailingOrg() {
        if (caller().isSiteAdmin()) {
            // On an org's own site the site admin is mailing as THAT org (its domains, its contact); on a
            // shared host there is no single org to stand in, so the site rung (shared domains) applies.
            final SiteContext here = SiteContext.current();
            return here.isOrg() ? findOrganization(here.orgId().getValue()) : null;
        }
        return orgsWithPriv(PrivilegeCommands.EMAIL_ADMIN).stream().findFirst().orElse(null);
    }

    /** The domains the mail-merge From composer offers: the caller's org allow-list, or the shared domains. */
    public List<String> mergeMailDomains() {
        return allowedDomains(mailingOrg());
    }

    /**
     * Whether the caller may send a merge as this From: {@link #orgMaySendAs} for the {@link #mailingOrg}, the
     * rule {@link #isOrgFromSendable} also asks. Every domain is SES-verified in the ONE account, so SES accepts
     * any tenant's domain from anybody; this is the only thing keeping one organization from mailing as another.
     * Public because each edge that assembles its own send (the page through {@code MailMerge.send}, the REST
     * mail resource) must ask the same question.
     */
    public boolean isMergeFromSendable(final String from) {
        return orgMaySendAs(mailingOrg(), from);
    }

    /** The org's preferred domain for the merge composer, or "" when none applies. */
    public String mergeDefaultDomain() {
        return preferredDomain(mailingOrg());
    }

    /** The mail-merge From seed: the mailing org's sending address ({@link OrgSendingAddress}), else the Site email. */
    public String mergeFromSeed() {
        final String own = orgMail().sendingAddress(mailingOrg());
        return own != null ? own : mailAddr().siteFrom();
    }

    /** The merge Reply-To seed: the org's contact address (replies reach a person whatever the From), else From. */
    public String mergeReplyToSeed() {
        final String contact = mailAddr().contactEmailOf(mailingOrg());
        return contact != null ? contact : MailAddressCommands.addressOf(mergeFromSeed());
    }

    /**
     * Composes the merge page's From from its composer fields, growling and answering null when the
     * mailbox is malformed or the domain is not one this caller may send from.
     */
    public String composeMergeFrom(final String name, final String local, final String domain) {
        return orgMail().checked(mailingOrg(), mailAddr().composeFromAddress(name, local, domain, mergeMailDomains()));
    }

    /** The org's {@link #MAIL_TRIP_WINDOW} latest-ending trips, whose rosters an emailAdmin there may mail. */
    private List<Trip> orgTrips(final String orgId) {
        return DAO.getInstance().listTrips(OrgSet.one(orgId, this, OrgSet.Need.MAIL),
                TripWindow.recent(MAIL_TRIP_WINDOW), Cached.YES);
    }

    private static void addEmail(final java.util.Set<String> allowed, final String email) {
        if (email != null && !email.isBlank()) {
            allowed.add(email.trim().toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Whether an address is in the allowed set. The merge page's recipients are "Pref Last &lt;email&gt;"
     * ({@code MailCommands.formatEmail}), so the bare address is compared: the whole string never matched, and an
     * org-scoped {@code emailAdmin} had every recipient picked on the page dropped. The predicate behind
     * {@link #boundRecipients} and the previews' first-recipient check. A SEND never filters with this: it bounds
     * its recipients with {@link #boundRecipients}, which mails the address it checked, not the entry it came in.
     */
    public static boolean isAllowedEmail(final java.util.Set<String> allowed, final String email) {
        final String one = singleAddress(email);
        return one != null && allowed.contains(one.toLowerCase(Locale.ROOT));
    }

    /**
     * The address an entry is mailed at, or null: the part from its first '&lt;' to its last '&gt;' ("Pref Last
     * &lt;a@x.org&gt;"), else the whole entry ("a@x.org"), reduced ONCE, then refused if it still holds a separator,
     * a bracket, a quote or a space, or is not an address. Text before the brackets is a display name and is
     * ignored, so "b@x.org,&lt;a@x.org&gt;" is a@x.org: only this one checked address is mailed, never the entry.
     * The check and the send both use exactly this string; reducing again before checking let
     * "&lt;outsider,&lt;member&gt;&gt;" be approved as the member and mailed as the list.
     */
    static String singleAddress(final String entry) {
        final String bare = (entry == null) ? "" : MailCommands.bareEmail(entry);
        return (NOT_ONE_ADDRESS.matcher(bare).find() || !EmailAddresses.isValid(bare)) ? null : bare;
    }

    private static final java.util.regex.Pattern NOT_ONE_ADDRESS = java.util.regex.Pattern.compile("[,;<>\"\\s]");

    /** The caller-bounded form of {@link #boundBcc} for edges that assemble their own sends (REST). */
    public String boundedBcc(final String bcc) {
        return boundBcc(bcc, allowedRecipientEmails());
    }

    /** BCC entries ride every message, so they are bounded exactly like recipients (comma-separated). */
    static String boundBcc(final String bcc, final java.util.Set<String> allowed) {
        if (bcc == null || bcc.isBlank()) {
            return bcc;
        }
        final List<String> kept = boundRecipients(allowed, java.util.Arrays.stream(bcc.split(",")).toList());
        return kept.isEmpty() ? null : String.join(",", kept);
    }

    /**
     * The recipients a sender may mail, as the bare addresses that were CHECKED: the one step every send takes
     * (the page, the REST door, the BCC bound). The address checked must be the address mailed: checking an
     * entry's bare address and then mailing the whole entry let "outsider,&lt;member&gt;" reach the outsider,
     * since the mailer splits on commas. {@code allowed} null (a site admin) keeps every entry, still reduced.
     */
    public static List<String> boundRecipients(final java.util.Set<String> allowed, final List<String> entries) {
        final List<String> bounded = new ArrayList<>();
        for (final String entry : entries) {
            final String one = singleAddress(entry);
            if (one != null && (allowed == null || allowed.contains(one.toLowerCase(Locale.ROOT)))) {
                bounded.add(one);
            }
        }
        return bounded;
    }

    /** Whether this person is on the roster of any trip belonging to this org (blocks member removal). */
    public boolean isOnAnyOrgTrip(final String orgId, final Person.Id personId) {
        if (orgId == null || orgId.isBlank() || personId == null) {
            return false;
        }
        // The org's own person index: one range read. Asked by an org manager (removeMember), the Need here.
        return !DAO.getInstance().listTripsForPerson(OrgSet.one(orgId, this, OrgSet.Need.MANAGE), personId,
                Cached.YES).isEmpty();
    }

    /**
     * Site-admin edit of the org's allow-list. {@code null} resets to "never restricted" (everything);
     * non-null lists are validated against the known grantable bases so a typo cannot silently disable a
     * feature.
     */
    public boolean setGrantablePrivileges(final String orgId, final List<String> bases) {
        final Caller current = caller();
        if (!current.isSiteAdmin()) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.restrictByAdmin"));
        }
        final Organization fresh = (orgId == null || orgId.isBlank()) ? null
                : DAO.getInstance().getOrganization(Organization.Id.from(orgId.trim()), Cached.NO).orElse(null);
        if (fresh == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        final List<String> cleaned;
        if (bases == null) {
            cleaned = null;
        } else {
            cleaned = bases.stream().distinct().toList();
            final List<String> unknown = cleaned.stream().filter(base -> !isGrantableBase(base)).toList();
            if (!unknown.isEmpty()) {
                return fail(Text.get("feedback.shared.unableToSave"),
                        Text.get("feedback.orgCommands.unknownPrivs", unknown.size(), String.join(", ", unknown)));
            }
        }
        fresh.setGrantablePrivileges(cleaned);
        if (!saveOrgOrWarn(fresh)) {
            return false;
        }
        audit(current, fresh, "Allow-list set to " + (cleaned == null ? "ALL (never restricted)" : cleaned)
                + " for organization '" + fresh.getName() + "'");
        return true;
    }

    /**
     * The org's allow-list as the site-admin editor's checkboxes should render it: the stored list, or every
     * grantable base when the org was never restricted (null). Read-only display sugar -- enforcement stays
     * in {@link Organization#mayGrant}.
     */
    public List<String> effectiveGrantable(final String orgId) {
        final Organization org = findOrganization(orgId);
        if (org == null) {
            return List.of();
        }
        return (org.getGrantablePrivileges() == null) ? allGrantableBases() : org.getGrantablePrivileges();
    }

    /** Every base name an allow-list may contain, for the site-admin editor's checkboxes. */
    public List<String> allGrantableBases() {
        final List<String> all = new ArrayList<>(PrivilegeCommands.TRIP_SCOPED_BASES);
        all.addAll(PrivilegeCommands.ORG_SCOPED_BASES);
        return all;
    }

    /**
     * The hover text for one Grantable Privileges checkbox: the display name the org's admins will see, whether
     * it is granted per trip or organization-wide, and what it lets the holder do -- so a site admin can decide
     * what an org may hand out without knowing the base names. The description is the canonical one the
     * privilege editors stamp on new rows, so the two never disagree. Blank for a name no allow-list may hold.
     */
    public String grantableDescription(final String base) {
        if (base == null || !isGrantableBase(base)) {
            return "";
        }
        final boolean perTrip = PrivilegeCommands.TRIP_SCOPED_BASES.contains(base);
        final String name = perTrip ? roleLabel(base) : orgPrivName(base);
        return Text.get(perTrip ? "feedback.orgCommands.grantablePerTrip" : "feedback.orgCommands.grantableOrgWide",
                name, PrivilegeCommands.canonicalDescription(base));
    }

    private static boolean isGrantableBase(final String base) {
        return PrivilegeCommands.TRIP_SCOPED_BASES.contains(base)
                || PrivilegeCommands.ORG_SCOPED_BASES.contains(base);
    }

    private PrivilegeCommands privCommands() {
        return new PrivilegeCommands();
    }

    // ------------------------------------------------------------------ payment processor configs

    /** Secret-store field names for a Stripe config's webhook signing secrets (live endpoint / test endpoint). */
    public static final String WEBHOOK_SECRET = "webhookSecret";
    public static final String WEBHOOK_SECRET_SANDBOX = "webhookSecretSandbox";

    /** Processor type names for the settings page's picker. */
    public List<String> getProcessorTypes() {
        return ProcessorType.configurableTypes().stream().map(Enum::name).toList();
    }

    /** This org's processor configs, label-sorted, for its settings page. Admin-gated like the page. */
    public List<PaymentProcessorConfig> getProcessorConfigs(final String orgId) {
        if (!canManageOrg(orgId)) {
            return List.of();
        }
        return DAO.getInstance()
                .getPaymentProcessorConfigs(Organization.Id.from(orgId.trim()), Cached.YES).stream()
                .sorted(Comparator.comparing(PaymentProcessorConfig::getLabel,
                        Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    /** One config, or null. The (orgId, configId) composite get IS the tenancy check. */
    public PaymentProcessorConfig findProcessorConfig(final String orgId, final String configId) {
        if (orgId == null || orgId.isBlank() || configId == null || configId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(orgId.trim()),
                PaymentProcessorConfig.Id.from(configId.trim()), Cached.NO).orElse(null);
    }

    /**
     * Page-facing create/edit (blank configId = create). Field values are applied onto a FRESH read; the
     * optimistic version surfaces lost admin races. Secrets never travel through here -- see
     * {@link #setProcessorSecret}.
     */
    public boolean saveProcessorConfig(final String orgId, final String configId, final String label,
            final String typeName, final String modeName, final boolean enabled,
            final String clientId, final String sandboxClientId, final int feeBps, final int feeFixedCents) {
        return saveProcessorConfigId(orgId, configId, label, typeName, modeName, enabled, clientId,
                sandboxClientId, feeBps, feeFixedCents) != null;
    }

    /**
     * {@link #saveProcessorConfig} answering the saved config's id (null = refused, growled). The page needs
     * the id of a config it has just CREATED: the secrets it pastes in the same Save go to the secret store
     * under that id, and the Stripe webhook URL it then shows contains it.
     */
    public String saveProcessorConfigId(final String orgId, final String configId, final String label,
            final String typeName, final String modeName, final boolean enabled,
            final String clientId, final String sandboxClientId, final int feeBps, final int feeFixedCents) {
        final Caller current = caller();
        if (!canManageOrg(orgId)) {
            return failNull(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.payAdminOnly"));
        }
        if (label == null || label.isBlank()) {
            return failNull(Text.get("feedback.orgCommands.labelRequired"), Text.get("feedback.orgCommands.giveLabel"));
        }
        final ProcessorType type = parseType(typeName);
        if (type == null) {
            return failNull(Text.get("feedback.orgCommands.typeRequired"), Text.get("feedback.orgCommands.pickType"));
        }
        final PaymentProcessorConfig config;
        if (configId == null || configId.isBlank()) {
            config = PaymentProcessorConfig.builder()
                    .orgId(Organization.Id.from(orgId.trim()))
                    .createdBy(current.personId())
                    .created(LocalDateTime.now())
                    .build();
        } else {
            config = findProcessorConfig(orgId, configId);
            if (config == null) {
                return failNull(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.noConfig"));
            }
        }
        config.setLabel(label);
        config.setType(type);
        config.setMode("LIVE".equalsIgnoreCase(modeName)
                ? PaymentProcessorConfig.ProcessorMode.LIVE
                : PaymentProcessorConfig.ProcessorMode.SANDBOX);
        config.setEnabled(enabled);
        if (type == ProcessorType.STRIPE && (clientId == null || clientId.isBlank())
                && (sandboxClientId == null || sandboxClientId.isBlank())) {
            // The Payment Element and PaymentSheet cannot mount without one; PayPal's redirect never needed one.
            // Either set may be the only one: a new Stripe account shows its live keys only after Stripe has
            // verified it, so the org rehearses with the sandbox key alone (the live set then fails "not
            // configured" until its keys are pasted).
            return failNull(Text.get("feedback.orgCommands.pubKeyRequired"),
                    Text.get("feedback.orgCommands.stripeNeedsKey"));
        }
        config.getPublicConfig().put("clientId", (clientId == null) ? "" : clientId.trim());
        config.getSandboxPublicConfig().put("clientId",
                (sandboxClientId == null) ? "" : sandboxClientId.trim());
        config.setFeeBps(Math.max(0, feeBps));
        config.setFeeFixedCents(Math.max(0, feeFixedCents));
        if (!saveProcessorOrWarn(config)) {
            return null;
        }
        audit(current, findOrganization(orgId),
                "Processor config '" + label + "' (" + type + ") saved; enabled=" + enabled);
        return config.getId().getValue();
    }

    private String failNull(final String summary, final String detail) {
        fail(summary, detail);
        return null;
    }

    /**
     * Stores pasted secrets for a config (write-only from the UI; blank means "leave unchanged"). Values go
     * to the payment secret, never to DynamoDB.
     */
    public boolean setProcessorSecret(final String orgId, final String configId,
            final String liveSecret, final String sandboxSecret) {
        return setProcessorSecrets(orgId, configId, liveSecret, sandboxSecret, null, null);
    }

    /**
     * {@link #setProcessorSecret} plus the two webhook signing secrets a Stripe config carries ({@code
     * whsec_...}, one per Stripe endpoint: the live dashboard's and the test dashboard's). Same field
     * contract: blank leaves the stored value alone.
     */
    public boolean setProcessorSecrets(final String orgId, final String configId,
            final String liveSecret, final String sandboxSecret,
            final String liveWebhookSecret, final String sandboxWebhookSecret) {
        final Caller current = caller();
        final PaymentProcessorConfig config = findProcessorConfig(orgId, configId);
        if (config == null || !canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.payAdminOnly"));
        }
        final Map<String, String> fields = new java.util.HashMap<>();
        putIfGiven(fields, "clientSecret", liveSecret);
        putIfGiven(fields, "clientSecretSandbox", sandboxSecret);
        putIfGiven(fields, WEBHOOK_SECRET, liveWebhookSecret);
        putIfGiven(fields, WEBHOOK_SECRET_SANDBOX, sandboxWebhookSecret);
        if (fields.isEmpty()) {
            return true;
        }
        if (!ProcessorSecrets.getInstance().put(configId.trim(), fields)) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.secretsRejected"));
        }
        audit(current, findOrganization(orgId), "Secrets updated for processor config '"
                + config.getLabel() + "' (" + String.join(", ", fields.keySet()) + ")");
        return true;
    }

    private static void putIfGiven(final Map<String, String> fields, final String key,
            final String value) {
        if (value != null && !value.isBlank()) {
            fields.put(key, value.trim());
        }
    }

    /** Whether a (live/sandbox) secret is stored, for the settings page's badges. */
    public boolean hasProcessorSecret(final String configId, final boolean sandbox) {
        return configId != null && ProcessorSecrets.getInstance()
                .hasSecret(configId.trim(), sandbox ? "clientSecretSandbox" : "clientSecret");
    }

    /** Whether a (live/sandbox) Stripe webhook signing secret is stored, for the settings page's badges. */
    public boolean hasWebhookSecret(final String configId, final boolean sandbox) {
        return configId != null && ProcessorSecrets.getInstance()
                .hasSecret(configId.trim(), sandbox ? WEBHOOK_SECRET_SANDBOX : WEBHOOK_SECRET);
    }

    /**
     * The URL an organization pastes into its Stripe dashboard as the webhook endpoint for this config,
     * built on the host the admin is looking at (any host this app answers on works; the webhook resource
     * verifies Stripe's signature with THIS config's secret, so the config id in the path is what routes it).
     * Null until the config has been saved once.
     */
    public String webhookUrl(final String configId) {
        return webhookUrl(currentBaseUrl(), configId);
    }

    static String webhookUrl(final String baseUrl, final String configId) {
        if (baseUrl == null || configId == null || configId.isBlank()) {
            return null;
        }
        return baseUrl + "/api/webhooks/stripe/" + configId.trim();
    }

    /** scheme://host[:port]/context of the request being rendered, or null off-request (tests, schedulers). */
    private static String currentBaseUrl() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        final Object raw = (ctx == null) ? null : ctx.getExternalContext().getRequest();
        if (!(raw instanceof HttpServletRequest request)) {
            return null;
        }
        final boolean defaultPort = ("https".equals(request.getScheme()) && request.getServerPort() == 443)
                || ("http".equals(request.getScheme()) && request.getServerPort() == 80)
                || request.getServerPort() <= 0;
        return request.getScheme() + "://" + request.getServerName()
                + (defaultPort ? "" : ":" + request.getServerPort()) + request.getContextPath();
    }

    /**
     * Registers the host the admin is on with the config's Stripe account so Apple Pay, Google Pay and Link
     * can render in the Payment Element there. Once per host per Stripe account; an organization whose
     * payers use both the shared site and its own subdomain registers both. The outcome lands in a growl.
     */
    public boolean registerPaymentDomain(final String orgId, final String configId, final boolean sandbox) {
        final Caller current = caller();
        final PaymentProcessorConfig config = findProcessorConfig(orgId, configId);
        if (config == null || !canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.noConfig"));
        }
        if (config.getType() != ProcessorType.STRIPE) {
            return fail(Text.get("feedback.orgCommands.notStripe"), Text.get("feedback.orgCommands.walletStripeOnly"));
        }
        final String host = currentHost();
        if (host == null) {
            return fail(Text.get("feedback.orgCommands.noHost"), Text.get("feedback.orgCommands.hostUnknown"));
        }
        final String secret = ProcessorSecrets.getInstance().get(configId.trim())
                .get(sandbox ? "clientSecretSandbox" : "clientSecret");
        if (secret == null || secret.isBlank()) {
            return fail(Text.get("feedback.orgCommands.noSecretKey"), sandbox
                    ? Text.get("feedback.orgCommands.storeSandboxKey") : Text.get("feedback.orgCommands.storeKey"));
        }
        final boolean testMode = sandbox || config.getMode() == PaymentProcessorConfig.ProcessorMode.SANDBOX;
        final String outcome = StripeDomains.register(secret, testMode, host);
        if (outcome.startsWith("Stripe refused")) {
            return fail(Text.get("feedback.orgCommands.domainRegFailed"), outcome);
        }
        audit(current, findOrganization(orgId), "Wallet domain " + host + " registered for processor config '"
                + config.getLabel() + "'" + (sandbox ? " (sandbox)" : "") + ": " + outcome);
        PageFeedback.info(outcome);
        return true;
    }

    private static String currentHost() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        final Object raw = (ctx == null) ? null : ctx.getExternalContext().getRequest();
        return (raw instanceof HttpServletRequest request) ? request.getServerName() : null;
    }

    /** The Test-connection button: null-success message contract turned into a growl by the page. */
    public boolean testProcessorConnection(final String orgId, final String configId, final boolean sandbox) {
        final PaymentProcessorConfig config = findProcessorConfig(orgId, configId);
        if (config == null || !canManageOrg(orgId)) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.noConfig"));
        }
        final String secret = ProcessorSecrets.getInstance().get(configId.trim())
                .get(sandbox ? "clientSecretSandbox" : "clientSecret");
        final String failure = new ProcessorPing().ping(config, sandbox, secret);
        if (failure != null) {
            return fail(Text.get("feedback.orgCommands.connectionFailed"), failure);
        }
        PageFeedback.info(sandbox ? Text.get("feedback.orgCommands.connectionOkSandbox", config.getLabel())
                : Text.get("feedback.orgCommands.connectionOk", config.getLabel()));
        return true;
    }

    /** Removal is SITE-admin only; the normal retirement path is disabling (history references configs). */
    public boolean deleteProcessorConfig(final String orgId, final String configId) {
        final Caller current = caller();
        final PaymentProcessorConfig config = findProcessorConfig(orgId, configId);
        if (config == null) {
            return fail(Text.get("feedback.orgCommands.deleteFailed"), Text.get("feedback.orgCommands.noConfig"));
        }
        if (!current.isSiteAdmin()) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.deleteByAdmin"));
        }
        if (!DAO.getInstance().deletePaymentProcessorConfig(config.getOrgId(), config.getId())) {
            return fail(Text.get("feedback.orgCommands.deleteFailed"), Text.get("feedback.orgCommands.notDeleted"));
        }
        ProcessorSecrets.getInstance().put(configId.trim(), Map.of("clientSecret", "",
                "clientSecretSandbox", "", WEBHOOK_SECRET, "", WEBHOOK_SECRET_SANDBOX, ""));
        audit(current, findOrganization(orgId), "Processor config '" + config.getLabel() + "' DELETED");
        return true;
    }

    // ------------------------------------------------------------------ payment config ladder

    /**
     * The fully-resolved payment configuration for this trip: trip overrides &rarr; org defaults &rarr; site
     * settings. Never null; {@code isPayable()} on the result answers "can this trip take payments".
     */
    public TripPaymentConfig effectivePaymentConfig(final Trip trip) {
        final TripPaymentConfig orgRung = inheritedPaymentConfig(trip);
        return (trip == null) ? orgRung : trip.getPaymentConfig().overlayOn(orgRung);
    }

    /** The ladder minus the trip's own overlay (org &rarr; site): what each payment-dialog Inherit choice gives. Its
     *  org From is {@link #orgPaymentFrom}, so the Inherit label, the composer seed and receipts name one address. */
    public TripPaymentConfig inheritedPaymentConfig(final Trip trip) {
        final Organization owner = ownerOf(trip);
        final String orgFrom = orgPaymentFrom(owner);
        final TripPaymentConfig rung = (owner == null) ? new TripPaymentConfig() : owner.getPaymentDefaults();
        return (orgFrom == null) ? rung.overlayOn(siteDefaults())
                : TripPaymentConfig.builder().mailFrom(orgFrom).build().overlayOn(rung).overlayOn(siteDefaults());
    }

    /** The payment From a trip inherits (the ladder minus its own override): {@link #orgPaymentFrom}, else the site's
     *  {@code payment.mail.from}, else the Site email. Also PaymentMailer's fallback. */
    public String inheritedPaymentFrom(final Trip trip) {
        final String own = orgPaymentFrom(ownerOf(trip));
        if (own != null) {
            return own;
        }
        final String site = new ConfigCommands().getString(KnownSettings.PAYMENT_MAIL_FROM);
        return (site == null || site.isBlank()) ? mailAddr().siteFrom() : site;
    }

    /** The org rung's payment From: its default while the org may send from it, else its sending address, else null. */
    private String orgPaymentFrom(final Organization owner) {
        final String orgFrom = (owner == null) ? null : owner.getPaymentDefaults().getMailFrom();
        if (orgFrom != null && !orgFrom.isBlank() && orgMaySendAs(owner, orgFrom)) {
            return orgFrom;
        }
        return orgMail().sendingAddress(owner);
    }

    /** The From payment mail goes out from: the given config's while the trip's org may send from it, else {@link
     *  #inheritedPaymentFrom}; null stays null (no From, no mail). Receipts and the test mail pass the effective
     *  config; the dialog's Inherit label passes {@link #inheritedPaymentConfig}, what choosing Inherit sends. */
    public String sendablePaymentFrom(final Trip trip, final TripPaymentConfig config) {
        final String from = config.getMailFrom();
        return (from == null || isOrgFromSendable(trip == null ? null : trip.getOrgId(), from)) ? from
                : inheritedPaymentFrom(trip);
    }

    // ------------------------------------------------------------------ the payment dialog's From composer

    /** "custom" when the trip overrides the From, "" when it inherits -- the dialog's mode menu value. */
    public String paymentFromMode(final Trip trip) {
        final String own = (trip == null) ? null : trip.getPaymentConfig().getMailFrom();
        return (own == null || own.isBlank()) ? "" : "custom";
    }

    /** What the dialog's From composer seeds from: the trip's own override, else the inherited value. */
    public String paymentFromSeed(final Trip trip) {
        final String own = (trip == null) ? null : trip.getPaymentConfig().getMailFrom();
        return (own == null || own.isBlank()) ? inheritedPaymentFrom(trip) : own;
    }

    /**
     * Writes the dialog's From composer back onto the working payment config: blank mode clears the
     * override (inherit from the org, then the site), "custom" composes and VALIDATES against the owning
     * org's allowed domains. Returns false -- with a growl and the config untouched -- on an invalid
     * entry, so the dialog's Done/Send-Test can abort instead of storing an address SES will refuse.
     */
    public boolean applyPaymentFrom(final Trip trip, final String mode, final String name,
            final String local, final String domain) {
        if (trip == null) {
            return false;
        }
        if (mode == null || mode.isBlank()) {
            trip.getPaymentConfig().setMailFrom(null);
            return publishFromOk(true);
        }
        final String composed = orgMail().checked(ownerOf(trip),
                mailAddr().composeFromAddress(name, local, domain, mailDomainsForTrip(trip)));
        if (composed == null) {
            return publishFromOk(false);
        }
        trip.getPaymentConfig().setMailFrom(composed);
        return publishFromOk(true);
    }

    /** Mirrors the outcome to the client so the dialog stays OPEN on a bad address (the growl alone,
     *  with the dialog closing, reads as "saved anyway"). */
    private boolean publishFromOk(final boolean ok) {
        PageFeedback.callbackParam("payFromOk", ok);
        return ok;
    }

    /**
     * Enabled processor configs a TRIP EDITOR may pick from: the trip's org's, only. Deliberately not
     * org-admin-gated -- trip managers pick from configs, they do not manage them, and rows carry no secret
     * material. An org-less (legacy) trip has no choices.
     */
    public List<PaymentProcessorConfig> getConfigChoicesForTrip(final Trip trip) {
        if (trip == null || trip.getOrgId() == null || trip.getOrgId().isBlank()
                || !caller().isAuthenticated()) {
            return List.of();
        }
        return DAO.getInstance()
                .getPaymentProcessorConfigs(Organization.Id.from(trip.getOrgId()), Cached.YES).stream()
                .filter(PaymentProcessorConfig::isEnabled)
                .sorted(Comparator.comparing(PaymentProcessorConfig::getLabel,
                        Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    /**
     * The trip-editor dialog's "Send test email": renders the trip's EFFECTIVE confirmation template with
     * sample values and mails it to the given address (the dialog's To field, prefilled with the signed-in
     * admin's own address -- user request 2026-08-24: prompt, never assume). The trip passed in is the edit
     * DRAFT, so unsaved dialog choices are what get tested.
     */
    public boolean sendPaymentTestMail(final Trip trip, final String to) {
        final Caller current = caller();
        final Person me = current.person(Cached.NO);
        if (me == null) {
            return fail(Text.get("feedback.shared.notSignedIn"), Text.get("feedback.orgCommands.signInToTest"));
        }
        final String addr = normalizeEmail(to);
        if (addr == null) {
            return fail(Text.get("feedback.orgCommands.noAddress"), Text.get("feedback.orgCommands.enterTestAddress"));
        }
        final TripPaymentConfig effective = effectivePaymentConfig(trip);
        if (effective.getConfirmationTemplateId() == null) {
            return fail(Text.get("feedback.orgCommands.noTemplate"), Text.get("feedback.orgCommands.pickTemplate"));
        }
        final String from = sendablePaymentFrom(trip, effective);
        if (from == null) {
            return fail(Text.get("feedback.orgCommands.noFrom"), Text.get("feedback.orgCommands.setFrom"));
        }
        // The test must be the real thing: the trip's org picks the copy, and the From, exactly as the live send does.
        final boolean sent = mailSource.get().sendManagedTemplateForOrg(
                effective.getConfirmationTemplateId(), trip == null ? null : trip.getOrgId(),
                ReaderLanguage.of(me, trip), samplePaymentValues(trip, me, effective),
                addr, from, effective.getReplyTo(), null, current.auditActor());
        if (!sent) {
            return fail(Text.get("feedback.shared.notSent"), Text.get("feedback.orgCommands.testNotSent"));
        }
        PageFeedback.info(Text.get("feedback.orgCommands.testSent", addr));
        return true;
    }

    /**
     * The payment dialog's template PREVIEW: subject and body of the trip's effective confirmation mail
     * rendered with the same sample values the test send uses. "" when no template resolves anywhere or
     * the render fails -- a preview must show its empty state, never error. Two EL faces rather than the
     * {@code ManagedMail} record (viewScope/EL should not depend on record-accessor resolution).
     */
    public String previewPaymentMailSubject(final Trip trip) {
        final MailCommands.ManagedMail rendered = renderSamplePaymentMail(trip);
        return (rendered == null) ? "" : rendered.subject();
    }

    /** The body for the preview pane, which shows it unescaped: through mail's allowlist, as the approval's is. */
    public String previewPaymentMailBody(final Trip trip) {
        final MailCommands.ManagedMail rendered = renderSamplePaymentMail(trip);
        return (rendered == null) ? "" : RichTextHtml.clean(rendered.body());
    }

    private MailCommands.ManagedMail renderSamplePaymentMail(final Trip trip) {
        final Caller current = caller();
        final Person me = current.person(Cached.NO);
        if (trip == null || me == null) {
            return null;
        }
        final TripPaymentConfig effective = effectivePaymentConfig(trip);
        if (effective.getConfirmationTemplateId() == null) {
            return null;
        }
        // The preview shows what THIS trip's payers get: the org's customized copy when it has one.
        return mailSource.get().renderManagedTemplateForOrg(effective.getConfirmationTemplateId(), trip.getOrgId(),
                ReaderLanguage.of(me, trip), samplePaymentValues(trip, me, effective));
    }

    /** Sample token values for the test send (the real flow's PaymentMailer fills these from a Payment). */
    private Map<String, Object> samplePaymentValues(final Trip trip, final Person me,
            final TripPaymentConfig effective) {
        final Organization owner = ownerOf(trip);
        final Map<String, Object> values = new java.util.HashMap<>();
        effective.getExtraTokens().forEach(values::put);
        values.put("payerName", PersonNames.display(me));
        values.put("tripTitle", (trip == null || trip.getTitle() == null) ? "Sample Trip" : trip.getTitle());
        values.put("totalPaid", "$2,500.00 (SAMPLE)");
        values.put("feeNote", "Includes a $75.00 processor fee for the trip portion (sample).");
        values.put("donationAmount", "$1,000.00");
        values.put("donationNote", "Thank you for your donation of $1,000.00! (sample)");
        values.put("captureId", "TEST-000000");
        values.put("processorName", "Test Processor");
        values.put("paymentDate", java.time.LocalDate.now().toString());
        values.put("orgName", (owner == null) ? "the organization" : owner.getName());
        values.put("amountsBlock", new org.paulsens.trip.chat.MailTemplates.Raw(
                "<ul><li>" + org.paulsens.trip.chat.MailTemplates.escape(PersonNames.display(me))
                        + ": $475.00 (sample)</li></ul>"));
        return values;
    }

    /** Extra-token map &rarr; the dialog textarea's one-per-line {@code token=value} text. */
    public String tokensToText(final Map<String, String> tokens) {
        return (tokens == null) ? "" : tokens.entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    /** The reverse: parses the textarea back onto the draft's map (lines without '=' are ignored). */
    public void applyTokensText(final TripPaymentConfig config, final String text) {
        if (config == null) {
            return;
        }
        config.getExtraTokens().clear();
        if (text == null || text.isBlank()) {
            return;
        }
        for (final String line : text.split("\\R")) {
            final int eq = line.indexOf('=');
            if (eq > 0) {
                config.getExtraTokens().put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
    }

    /** The site-settings rung of the ladder, built from {@link KnownSettings}. */
    private TripPaymentConfig siteDefaults() {
        final ConfigCommands config = new ConfigCommands();
        final String feesRaw = config.getString(KnownSettings.PAYMENT_FEES_PAID_BY);
        return TripPaymentConfig.builder()
                .feesPaidBy("PAYER".equalsIgnoreCase(feesRaw) ? FeesPaidBy.PAYER : FeesPaidBy.ORGANIZATION)
                .donationEnabled(Boolean.FALSE)
                .confirmationTemplateId(config.getString(KnownSettings.PAYMENT_CONFIRM_TEMPLATE))
                .mailFrom(config.getString(KnownSettings.PAYMENT_MAIL_FROM))
                .build();
    }

    // ------------------------------------------------------------------ per-org settings ladder
    //
    // The payment-config ladder above, generalized: any setting KnownSettings marks org-overridable can be
    // set per organization, and ConfigCommands resolves org override -> site row -> compiled default on the
    // org's own host automatically. This region is the org rung's editor surface and its explicit-org
    // resolution for code that has no request (docs/org-admin.md, "Per-org settings").

    /** The settings an organization may override, in page order -- the org settings editor's rows. */
    public List<org.paulsens.trip.model.SettingDef> orgSettingDefs() {
        return KnownSettings.orgOverridable();
    }

    /**
     * The editor's map: setting name &rarr; the org's stored override, "" when it inherits, for every
     * org-overridable setting. Blank means inherit -- the Settings page's own convention, and what makes
     * "clear the box" the way to give a value back to the site. A translatable setting adds its text in each
     * other language the org's site offers ({@code ConfigCommands.overridesEdit}).
     */
    public Map<String, String> orgSettingsEdit(final String orgId) {
        return new ConfigCommands().overridesEdit(findOrganization(orgId));
    }

    /**
     * What the organization gets when it leaves a setting blank -- the editor's placeholder: the SITE's
     * value (stored or default), or for an org-only setting the compiled default, since an org host never
     * inherits the site's row for those. Read through {@code siteString}, so the answer is the same whether
     * the admin is browsing the shared host or the org's own.
     */
    public String inheritedSetting(final org.paulsens.trip.model.SettingDef def) {
        if (KnownSettings.PAYMENT_NOTIFY_EMAIL.getName().equals(def.getName())) {
            // An organization never inherits the site's payment notify address (owner decision 2026-11-24: none
            // set means no copy), so the placeholder must not show it: that would both promise an inheritance
            // that does not happen and show the site's mailbox to every organization.
            return "";
        }
        return def.isOrgOnly() ? def.getDefaultValue() : new ConfigCommands().siteString(def);
    }

    /**
     * Whether a yes/no setting the organization leaves blank comes out as yes: {@link #inheritedSetting} read the way
     * the server reads it ({@link ConfigCommands#booleanOf}), so the editor's "Inherit (Yes)" never contradicts a
     * site value stored as {@code TRUE}, {@code on} or {@code 1}.
     */
    public boolean inheritsYes(final org.paulsens.trip.model.SettingDef def) {
        return ConfigCommands.booleanOf(def.getName(), inheritedSetting(def), def.booleanDefault());
    }

    /**
     * A setting as it applies to ONE organization, named explicitly -- for background code (digest and
     * notification senders, schedulers) that runs with no request bound and must derive the org from the
     * entity in hand rather than from a site context. Pages and request-bound beans need nothing: the
     * {@code SettingDef} overloads on {@code ConfigCommands} already resolve the ladder on an org host.
     */
    public String effectiveSetting(final org.paulsens.trip.model.SettingDef def, final String orgId) {
        return new ConfigCommands().getString(def, findOrganization(orgId));
    }

    /**
     * Saves an organization's setting overrides from the editor's map ({@link #orgSettingsEdit}): each entry
     * is a setting name and its new override, blank meaning inherit. Refuses (growl, nothing written) a key
     * that is not org-overridable -- the map is posted from a browser, so the server decides what an org may
     * touch -- and a value that does not parse as the setting's declared type. Applied onto a FRESH read
     * and written only when something actually changed; site admins, the org's own admins, and (its site's
     * settings only) its Org Web Devs may save.
     */
    public boolean saveOrgSettings(final String orgId, final Map<String, String> values) {
        final Caller current = caller();
        // An Org Web Dev may write only the settings on the tabs they see (OrgSettingsTabs.webDevMayWrite).
        if (!canManageOrg(orgId) && !(current.isOrgWebDev(orgId) && (values == null
                || values.keySet().stream().allMatch(OrgSettingsTabs::webDevMayWrite)))) {
            return fail(Text.get("feedback.shared.notAllowed"), Text.get("feedback.orgCommands.settingsAdmins"));
        }
        final Organization fresh = freshOrg(orgId);
        if (fresh == null) {
            return fail(Text.get("feedback.shared.unableToSave"), Text.get("feedback.orgCommands.unknownOrg"));
        }
        if (values == null) {
            return true;
        }
        final List<String> changed = new ArrayList<>();
        for (final java.util.Map.Entry<String, String> entry : values.entrySet()) {
            final String change = applyOverride(fresh, entry.getKey(), entry.getValue());
            if (change == null) {
                return false;
            }
            if (!change.isEmpty()) {
                changed.add(change);
            }
        }
        if (changed.isEmpty()) {
            return true;
        }
        if (!saveOrgOrWarn(fresh)) {
            return false;
        }
        audit(current, fresh, "Settings changed: " + String.join("; ", changed));
        PageFeedback.info(Text.get("feedback.orgCommands.settingsSaved"));
        return true;
    }

    /**
     * One override onto the org being saved: "" when nothing changed, a description of the change when it
     * did, or null (growled) when the key or value is refused.
     */
    private String applyOverride(final Organization org, final String key, final String rawValue) {
        final org.paulsens.trip.model.SettingDef def = KnownSettings.findOrgOverrideKey(key).orElse(null);
        if (def == null) {
            return failNull(Text.get("feedback.shared.notSaved"), Text.get("feedback.orgCommands.noOverride", key));
        }
        final String value = (rawValue == null) ? "" : rawValue.trim();
        // The same judge as the site Settings page: type, then the declaration's choices / URL rule. One value
        // lies outside every declared menu: the palette may name one of THIS org's own palettes ("custom:<id>"),
        // which only the org row can answer, so it is judged here and nowhere else.
        final String rejection = isOwnPaletteRef(org, def, value) ? null
                : new ConfigCommands().rejection(new org.paulsens.trip.model.Config(
                        def.getName(), value, def.getType(), null, null, null));
        if (rejection != null) {
            return failNull(Text.get("feedback.shared.notSaved"), rejection);
        }
        final Map<String, String> overrides = org.getSettingsOverrides();
        final String before = overrides.get(key);
        if (value.isEmpty()) {
            return (overrides.remove(key) == null) ? "" : key + " = (inherit)";
        }
        if (value.equals(before)) {
            return "";
        }
        overrides.put(key, value);
        return key + " = " + value;
    }

    /** Whether {@code value} selects one of {@code org}'s own palettes for the palette setting. */
    private static boolean isOwnPaletteRef(final Organization owner, final org.paulsens.trip.model.SettingDef def,
            final String value) {
        return KnownSettings.SITE_THEME_PALETTE.getName().equals(def.getName())
                && CustomPalettes.paletteOf(owner, CustomPalette.idOf(value)) != null;
    }

    private boolean saveProcessorOrWarn(final PaymentProcessorConfig config) {
        try {
            return DAO.getInstance().savePaymentProcessorConfig(config);
        } catch (final ConditionalCheckFailedException ex) {
            return fail(Text.get("feedback.orgCommands.configChanged"), Text.get("feedback.orgCommands.reloadConfig"));
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to save processor config {}", config.getId(), ex);
            return fail(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgCommands.processorSaveFailed", ex.getMessage()));
        }
    }

    private static ProcessorType parseType(final String typeName) {
        try {
            // A non-configurable type (OFFLINE) is not a processor an org can set up: refused like garbage.
            return (typeName == null || typeName.isBlank()) ? null
                    : java.util.Optional.of(ProcessorType.valueOf(typeName.trim().toUpperCase(Locale.ROOT)))
                            .filter(ProcessorType::isConfigurable).orElse(null);
        } catch (final IllegalArgumentException ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Package-private for {@link PeopleReach}, which keys its per-request memo by this caller. */
    Caller caller() {
        return callerSource.get();
    }

    /** Whether the signed-in user is a site admin; the people searches' scope and reach turn on it. */
    public boolean isSiteAdmin() {
        return caller().isSiteAdmin();
    }

    /**
     * Everyone the signed-in user may administer as a {@code peopleAdmin} holder, once each: the members of every
     * org in which they hold it -- the people {@link #canAdminPerson} admits, which the admin People search scans
     * in memory for a caller who is not a site admin.
     */
    public List<Person> peopleAdminScope() {
        return membersOfOrganizations(DAO.getInstance(),
                orgsWithPriv(PrivilegeCommands.PEOPLE_ADMIN).stream().map(Organization::getId).toList());
    }

    private boolean saveOrgOrWarn(final Organization org) {
        try {
            return DAO.getInstance().saveOrganization(org);
        } catch (final ConditionalCheckFailedException ex) {
            return fail(Text.get("feedback.orgCommands.orgChanged"), Text.get("feedback.orgCommands.orgConflict"));
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to save organization {}", org.getId(), ex);
            return fail(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgCommands.orgSaveFailed", ex.getMessage()));
        }
    }

    void savePersonOrWarn(final Person person) {
        if (!PersonCommands.getPersonCommands().savePerson(person)) {
            // The membership row (source of truth) is already written; resync heals the derived list later.
            log.warn("Org membership saved but Person.orgIds sync failed for {}", person.getId());
        }
    }

    void audit(final Caller current, final Organization org, final String message) {
        Audit.builder(AuditAction.ORGANIZATION, AuditOutcome.SUCCESS)
                .actor(current.auditActor())
                .target(AuditEventBuilder.TARGET_ORGANIZATION, org.getId().getValue())
                .org(org.getId().getValue())
                .message(message)
                .log();
    }

    private static List<Organization> matching(final List<Organization> orgs, final String query) {
        final String needle = (query == null) ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return orgs;
        }
        return orgs.stream()
                .filter(org -> containsIgnoreCase(org.getName(), needle)
                        || containsIgnoreCase(org.getAbbreviation(), needle))
                .toList();
    }

    private static boolean containsIgnoreCase(final String haystack, final String lowerNeedle) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    static String describe(final Person person) {
        return PersonNames.display(person) + " (" + person.getId().getValue() + ")";
    }

    boolean fail(final String summary, final String detail) {
        return PageFeedback.refuse(summary, detail);
    }

    private Organization failOrg(final String summary, final String detail) {
        fail(summary, detail);
        return null;
    }
}
