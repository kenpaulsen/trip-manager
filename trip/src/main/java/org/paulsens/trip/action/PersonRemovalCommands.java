package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.PersonInventory.Choice;
import org.paulsens.trip.action.PersonInventory.FieldDiff;
import org.paulsens.trip.action.PersonInventory.Finding;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.Reservation;
import org.paulsens.trip.model.Transaction;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.security.TokenService;
import org.paulsens.trip.util.EmailAddresses;
import org.paulsens.trip.util.Util;

/**
 * An admin's removal of a person, and the merge of a duplicate into the person who stays
 * ({@code docs/person-delete.md}; owner decisions 2026-12-19). Both start from the same {@link #inventory}: every
 * kind of data that names the person, what happens to it, and the five checks that refuse until fixed. Both run
 * the cascade self-service deletion runs ({@link PersonCascade}), with the admin's policy: what the person wrote
 * stays, their dependents are never touched, and no email is sent. The audit trail records each one.
 */
@Slf4j
@Named("personRemoval")
@ApplicationScoped
public class PersonRemovalCommands {

    /** The word the admin types to confirm a removal; the server checks it too. */
    public static final String DELETE_WORD = "delete";
    /** The word the admin types to confirm a merge. */
    public static final String MERGE_WORD = "merge";

    /** Merge choice codes, as the page posts them back. */
    public static final String MOVE = "move";
    public static final String DROP = "drop";
    public static final String KEEP = "keep";
    /** A same-trip registration: the duplicate's replaces the keeper's. */
    public static final String USE = "use";
    /**
     * The key prefix of a duplicate's lodging bill that a merge closes rather than re-files (the keeper already
     * sleeps in that stay and is billed for it), followed by the bill's id.
     */
    static final String BILLED_ONCE = "BILLED_ONCE:";

    /** The same for the bill of a bed the merge frees whatever is chosen, since it overlaps one the keeper has. */
    static final String BED_FREED = "BED_FREED:";

    /** Why a decision about another organization's data is not the caller's, and who can make it. */
    static final String WITHHELD_WHY = "feedback.personRemoval.withheldWhy";

    /** The result of a removal or a merge, as the page shows it. */
    @Value
    public static class Outcome {
        boolean ok;
        String message;
    }

    /** One organization's balance for the person who stays, before and after a merge's money moves. */
    @Value
    public static class BalanceLine {
        String orgName;
        long beforeCents;
        long movedCents;
        /** Whether the caller reads this organization's amounts ({@link #callerReadsMoney}). */
        boolean readable;

        public long getAfterCents() {
            return beforeCents + movedCents;
        }

        /**
         * "owed", "credit" or "settled", for the page's chip; "hidden" for a caller who reads no amount there,
         * since owed or credit is itself the balance's sign.
         */
        public String getState() {
            final long after = getAfterCents();
            return !readable ? "hidden" : after < 0 ? "owed" : after > 0 ? "credit" : "settled";
        }

        /** The amount, or for a caller who reads none the sentence saying which privilege shows it. */
        public String getAfterText() {
            return readable ? money(Math.abs(getAfterCents())) : amountHidden();
        }
    }

    /** What the admin chose in a merge: a choice code per finding key, and the fields to take from the duplicate. */
    public record MergePlan(Map<String, String> choices, Set<String> takeFields) {
        public MergePlan {
            choices = choices == null ? Map.of() : Map.copyOf(choices);
            takeFields = takeFields == null ? Set.of() : Set.copyOf(takeFields);
        }

        /** The chosen code for a finding, or its default. */
        String codeFor(final Finding finding) {
            final Choice chosen = finding.choice(choices.get(finding.getKey()));
            return chosen == null ? null : chosen.getCode();
        }
    }

    private final Supplier<OrgCommands> orgSource;
    private final Supplier<ChatCommands> chatSource;
    private final Supplier<PhotoChatCommands> photoChatSource;
    private final Supplier<ProfilePhotoCommands> profilePhotoSource;
    private final Supplier<TokenService> tokenSource;

    public PersonRemovalCommands() {
        this(() -> org.paulsens.trip.api.Beans.get(OrgCommands.class), ChatCommands::getChatCommands,
                PhotoChatCommands::getPhotoChatCommands,
                () -> org.paulsens.trip.api.Beans.get(ProfilePhotoCommands.class), TokenService::getInstance);
    }

    /** Test seam: every collaborator handed in, no container needed. */
    public PersonRemovalCommands(final Supplier<OrgCommands> orgSource, final Supplier<ChatCommands> chatSource,
            final Supplier<PhotoChatCommands> photoChatSource,
            final Supplier<ProfilePhotoCommands> profilePhotoSource, final Supplier<TokenService> tokenSource) {
        this.orgSource = orgSource;
        this.chatSource = chatSource;
        this.photoChatSource = photoChatSource;
        this.profilePhotoSource = profilePhotoSource;
        this.tokenSource = tokenSource;
    }

    /** Seam for tests that swap the store; production is the singleton. */
    protected DAO dao() {
        return DAO.getInstance();
    }

    PersonCascade cascade() {
        return new PersonCascade(chatSource, photoChatSource, profilePhotoSource, tokenSource, this::dao);
    }

    // ------------------------------------------------------------------ a bulk run's narrowed sweep

    /** Every trip with what it holds, as {@link #readEveryTrip} read it once for a bulk run. */
    public static final class TripsRead {
        private final List<PersonCascade.TripFacts> facts;

        TripsRead(final List<PersonCascade.TripFacts> facts) {
            this.facts = List.copyOf(facts);
        }

        List<PersonCascade.TripFacts> facts() {
            return facts;
        }

        /** The ids of the trips that were read, in the order they were listed. */
        public List<String> ids() {
            return facts.stream().map(each -> each.trip().getId()).toList();
        }
    }

    /**
     * Every trip of every organization with what it holds of anybody, read once and side by side. For the bulk
     * finish of old records ({@code migrate/PersonFinishMigration}), which runs from an operator's machine, where
     * the removal's walk of every trip, one question after another, takes minutes for each person. A read that
     * fails throws. For a site admin only, as an old record is: an empty answer here would read as "no trip".
     */
    public TripsRead readEveryTrip() {
        requireSiteAdmin();
        return new TripsRead(cascade().tripFacts());
    }

    /**
     * Of the trips read, the ids of those that hold anything of {@code person} that a removal reads or changes.
     * As true as {@code trips} is fresh: the caller answers for nothing having put the person on another trip
     * since, and checks what the removal left over every trip afterward ({@link #tripsOwing}, and its own count
     * of the stored rows). Not looked for: a chat draft and a read mark with no chat row, which live in the
     * app's cache alone. For a site admin only.
     */
    public List<String> tripsNaming(final Person person, final TripsRead trips) {
        requireSiteAdmin();
        return cascade().tripsNaming(person, trips.facts());
    }

    /**
     * Of {@code trips}, read anew AFTER a removal, the ids of those where it left something no count of stored
     * rows shows: a message still waiting to go to the person, a reminder row of theirs that still holds a name
     * or an address, another's that still mails their address. {@code before} is the person as stored before the
     * removal. For a site admin only.
     */
    public List<String> tripsOwing(final Person before, final TripsRead trips) {
        requireSiteAdmin();
        return cascade().tripsOwing(before, trips.facts());
    }

    /**
     * Runs {@code work} with the inventory and the removal of {@code person} inside it visiting only
     * {@code tripIds}, which must be what {@link #tripsNaming} just answered for them. Asking about anybody else
     * inside it, or any merge, throws. The pages never use this: a removal from a page walks every trip.
     */
    public <T, X extends Throwable> T onTrips(final Person person, final List<String> tripIds,
            final ScopedValue.CallableOp<T, X> work) throws X {
        requireSiteAdmin();
        return PersonCascade.onTrips(person, tripIds, work);
    }

    private void requireSiteAdmin() {
        if (!callerIsSiteAdmin()) {
            throw new IllegalStateException("Only a site admin narrows a removal to the trips that name a person.");
        }
    }

    // ------------------------------------------------------------------ reach

    /**
     * Whether the signed-in user may remove this person, or merge them away: a site admin, or someone with
     * {@code peopleAdmin} in EVERY organization the person belongs to (owner decision 2026-12-19), who also passes
     * the sign-in rule when the person signs in. Never yourself: an admin page is not the way to leave.
     */
    public boolean canRemove(final Person.Id subjectId) {
        try {
            return subjectId != null && orgSource.get().canRemovePerson(subjectId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether {} may be removed.", subjectId, ex);
            return false;
        }
    }

    /**
     * Whether the caller may name {@code keeperId} as the person a merge keeps: someone in an organization they
     * manage (plan 3.4). Reach over the keeper's other organizations is not needed, unlike {@link #canRemove}.
     */
    public boolean canKeep(final Person.Id keeperId) {
        try {
            return keeperId != null && orgSource.get().canAdminPerson(keeperId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether {} may be kept by a merge.", keeperId, ex);
            return false;
        }
    }

    /**
     * Whether the keeper sleeps in another stay of the trip that shares a night with THIS one: giving them this bed
     * too would put them in two at once, so a merge frees it. Asked of one stay, never of the trip: a person may have
     * several stays on a trip (docs/lodging.md), and only the one that overlaps is in the way.
     */
    static boolean keeperSleepsElsewhere(final Reservation stay, final List<Reservation> tripStays,
            final Person.Id keeper) {
        return stay.isActive() && !stay.occupies(keeper) && tripStays.stream().anyMatch(other -> other.isActive()
                && other.occupies(keeper) && RoomAvailability.sharesANight(other, stay.getStart(), stay.getEnd()));
    }

    /** Whether this is the caller's own record; no on any doubt. */
    boolean isCaller(final Person.Id personId) {
        try {
            return orgSource.get().isCaller(personId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether {} is the caller.", personId, ex);
            return false;
        }
    }

    /** Whether the caller is a site admin; no on any doubt. */
    boolean callerIsSiteAdmin() {
        try {
            return orgSource.get().isSiteAdmin();
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller is a site admin.", ex);
            return false;
        }
    }

    /**
     * Whether the caller is an admin of this trip's organization, who assigns its trip roles, and so may pass on
     * the trip's coordinator roles (the standing the reminder gate grants a facilitator); no on any doubt.
     */
    boolean callerManagesTrip(final Trip trip) {
        return callerIsSiteAdmin()
                || trip.getOrgId() != null && callerManages(Organization.Id.from(trip.getOrgId()));
    }

    /**
     * Whether a merge may name this organization's trips and rows to the caller: one whose people they administer.
     * No organization ("") is a site admin's only; no on any doubt.
     */
    boolean callerReachesOrg(final String orgId) {
        try {
            return callerIsSiteAdmin() || !orgId.isBlank() && PeopleReach.of(orgSource.get()).admits(orgId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller reaches organization {}.", orgId, ex);
            return false;
        }
    }

    /**
     * Whether the caller reads this organization's AMOUNTS (a balance, a charge, an order's total): Org Finance
     * Viewer there, since administering its people shows no money. It only picks the words: the row, its check
     * and its choice stand for anyone who reaches the organization ({@link #callerReachesOrg}), so a People Admin
     * still merges and removes. No on any doubt.
     */
    boolean callerReadsMoney(final String orgId) {
        try {
            return callerIsSiteAdmin()
                    || orgId != null && !orgId.isBlank() && PeopleReach.ofMoney(orgSource.get()).admits(orgId);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller reads the amounts of organization {}.", orgId, ex);
            return false;
        }
    }

    /** What stands where an amount would, for a caller who reads none: the privilege that shows it. */
    static String amountHidden() {
        return t("feedback.personRemoval.amountHidden", t("feedback.orgCommands.privOrgFinanceViewer"));
    }

    /** Whether the caller manages this organization (and so may give its admin seat); no on any doubt. */
    boolean callerManages(final Organization.Id orgId) {
        try {
            return orgSource.get().canManageOrg(orgId.getValue());
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller manages organization {}.", orgId, ex);
            return false;
        }
    }

    /**
     * Whether the caller may make someone the manager of {@code handed}: a site admin, or someone who may change
     * the sign-in of every one of them ({@code OrgCommands.canChangeSignInOf}: an admin who is also the People
     * Admin of every organization each belongs to). A family manager acts for each member everywhere and may give
     * a member their first email address, which decides who signs in as that member, so handing people to a
     * manager is the sign-in rule over each of them, as {@code FamilyCommands.adminLink} asks it
     * ({@code docs/family-accounts.md}). Reach over the manager who leaves is not enough. No on any doubt.
     */
    boolean callerMayHand(final Collection<Person.Id> handed) {
        try {
            final OrgCommands orgs = orgSource.get();
            return orgs.isSiteAdmin() || handed.stream().allMatch(orgs::canChangeSignInOf);
        } catch (final RuntimeException ex) {
            log.error("Could not decide whether the caller may hand {} to a family manager.", handed, ex);
            return false;
        }
    }

    /**
     * Everyone {@code manager} comes to manage by taking the manager role of {@code family} from {@code leaving}:
     * the family's other members, and whoever else is on the leaving manager's own list, which a merge copies
     * whole. Never the two people themselves. With no one leaving, the family's other members.
     */
    static Set<Person.Id> handedTo(final Person.Id manager, final Family family, final Person leaving) {
        final Set<Person.Id> handed = new LinkedHashSet<>(family.getMemberIds());
        if (leaving != null) {
            handed.addAll(leaving.getManagedUsers());
            handed.remove(leaving.getId());
        }
        handed.remove(manager);
        return handed;
    }

    /**
     * Everyone a merge of {@code leaving} into {@code keeper} would put on the keeper's own list: {@link #handedTo},
     * and for a keeper who is a manager of the family already, only those they do not manage yet. Two managers of
     * one family whose lists agree hand nobody over; a keeper who is on the family row as a manager and manages
     * nobody (a merge that stopped after the family was saved, run again) is handed everyone, as on the first run.
     */
    static Set<Person.Id> mergeHands(final Person keeper, final Family family, final Person leaving) {
        final Set<Person.Id> handed = handedTo(keeper.getId(), family, leaving);
        if (family.isManager(keeper.getId())) {
            handed.removeAll(keeper.getManagedUsers());
        }
        return handed;
    }

    /**
     * Whether a merge passes the manager role {@code leaving} holds in {@code family} to {@code keeper}: the keeper
     * can be mailed ({@link #seatPasses}), and either is not a manager yet or would still be handed somebody
     * ({@link #mergeHands}). The sheet and the merge both ask here.
     */
    static boolean rolePasses(final Person keeper, final Family family, final Person leaving) {
        return family.isManager(leaving.getId()) && seatPasses(keeper)
                && (!family.isManager(keeper.getId()) || !mergeHands(keeper, family, leaving).isEmpty());
    }

    /**
     * The managers a merge that puts {@code keeper} in {@code family} in place of {@code leaving} hands the keeper
     * to: those who stay and do not manage the keeper yet, read fresh. Only for a keeper whose own row names no
     * family: one who joins, or whose join a stopped merge left half written (on the family row, which is saved
     * first, and on nobody's list). A keeper already in the family is nobody's gain. The sheet and the merge both
     * ask here, so they cannot differ; with anyone listed the caller needs {@link #callerMayHand} over the keeper.
     */
    List<Person> gainingManagers(final Family family, final Person keeper, final Person.Id leaving) {
        final List<Person> gaining = new ArrayList<>();
        if (keeper.getFamilyId() != null) {
            return gaining;
        }
        for (final Person.Id managerId : family.getManagerIds()) {
            final Person manager = managerId.equals(keeper.getId()) || managerId.equals(leaving) ? null
                    : dao().getPerson(managerId, Cached.NO).orElse(null);
            if (manager != null && !manager.getManagedUsers().contains(keeper.getId())) {
                gaining.add(manager);
            }
        }
        return gaining;
    }

    // ------------------------------------------------------------------ the inventory

    /**
     * What removing {@code subjectId} would do; null when nobody has that id or the caller cannot reach them. The
     * ids come from request parameters, so the caller's reach is decided here, before anything is read.
     */
    public PersonInventory inventory(final Person.Id subjectId) {
        final Person subject = canKeep(subjectId) ? leaving(subjectId) : null;
        return subject == null ? null : build(subject, null);
    }

    /**
     * What merging {@code duplicateId} into {@code keeperId} would do; null unless both are distinct people the
     * caller can reach. The keeper is live; the duplicate is too, except for a site admin ({@link #leaving}).
     */
    public PersonInventory mergeInventory(final Person.Id duplicateId, final Person.Id keeperId) {
        if (duplicateId == null || duplicateId.equals(keeperId) || !canKeep(duplicateId) || !canKeep(keeperId)) {
            return null;
        }
        final Person duplicate = leaving(duplicateId);
        final Person keeper = load(keeperId);
        return duplicate == null || keeper == null ? null : build(duplicate, keeper);
    }

    private PersonInventory build(final Person subject, final Person keeper) {
        PersonCascade.requireSweepOf(subject, keeper);
        return new PersonScan(this, subject, keeper).inventory();
    }

    // ------------------------------------------------------------------ remove

    /**
     * Removes {@code subjectId} after re-checking everything: the challenge word, reach, and a fresh inventory with
     * no check still refusing. The cascade runs in the self-service order with the admin's policy: access first
     * (nobody signs in mid-way), presence, trips, family, organizations, and the person row last, so a stop part
     * way leaves a findable person and a second attempt finishes the job.
     */
    public Outcome remove(final Person.Id subjectId, final String challenge, final AuditActor actor) {
        if (!DELETE_WORD.equalsIgnoreCase(challenge == null ? "" : challenge.trim())) {
            return new Outcome(false, t("feedback.accountDeletionCommands.typeToConfirm", DELETE_WORD));
        }
        final Person subject = leaving(subjectId);
        if (subject == null) {
            return new Outcome(false, Text.get("api.shared.noSuchPerson"));
        }
        final PersonInventory inventory = build(subject, null);
        if (inventory.isBlocked()) {
            return new Outcome(false, t("feedback.personRemoval.blocked"));
        }
        final String identity = identity(subject);
        // Read before the cascade: its last step scrubs this same object's name.
        final String name = displayName(subject);
        try {
            runCascade(subject, actor);
        } catch (final RuntimeException | IOException ex) {
            log.error("Person removal did not complete for {}", identity, ex);
            Audit.builder(AuditAction.ALARM, AuditOutcome.FAILURE).actor(actor)
                    .targetPerson(subject.getEmail(), subject.getId().getValue())
                    .message("person.remove: INCOMPLETE for " + identity + ": " + ex).log();
            return new Outcome(false, t("feedback.personRemoval.failed"));
        }
        Audit.builder(AuditAction.PERSON, AuditOutcome.SUCCESS).actor(actor)
                .targetPerson(subject.getEmail(), subject.getId().getValue())
                .message("PERSON_DELETE (admin): " + identity + "; " + tally(inventory)).log();
        return new Outcome(true, t("feedback.personRemoval.removed", name));
    }

    /** The admin cascade: the person's words stay, nobody else is taken along. */
    void runCascade(final Person subject, final AuditActor actor) throws IOException {
        PersonCascade.requireSweepOf(subject, null);
        final PersonCascade cascade = cascade();
        // Read before any step touches the row: only one opened through leaving() arrives already deleted.
        final boolean oldRecord = subject.getDeleted() != null;
        cascade.revokeAccess(subject, actor);
        cascade.erasePresence(subject, actor, PersonCascade.Words.KEEP);
        cascade.leaveTrips(subject);
        cascade.detachFamily(subject, List.of());
        cascade.leaveOrganizations(subject);
        cascade.forgetMailProblem(subject);
        cascade.scrubAndSoftDelete(subject, oldRecord);
    }

    /**
     * The sole-manager fix, from inside the removal drawer: makes {@code newManagerId} a manager of the person's
     * family. Through {@link FamilyCommands}' own rules, so who may do it and who may manage stay one rule: a
     * manager needs a working address, and whoever makes one may change the sign-in of everyone that manager comes
     * to manage ({@link #callerMayHand}).
     */
    public Outcome makeManager(final Person.Id subjectId, final Person.Id newManagerId, final AuditActor actor) {
        // As the inventory that offers this fix: the one leaving may be a record deleted the old way.
        final Person subject = leaving(subjectId);
        final Person member = load(newManagerId);
        if (subject == null || member == null || !canRemove(subjectId)) {
            return new Outcome(false, t("feedback.personRemoval.notAllowed"));
        }
        final Family family = cascade().familyOf(subject);
        if (family == null || !family.isMember(newManagerId) || !EmailAddresses.isValid(member.getEmail())) {
            return new Outcome(false, t("feedback.personRemoval.cannotManage"));
        }
        // Everyone but the new manager, the one leaving included: the removal this prepares may never follow.
        if (!family.isManager(newManagerId) && !callerMayHand(handedTo(newManagerId, family, null))) {
            return new Outcome(false, t("feedback.personRemoval.managerNeedsSiteAdmin", displayName(member)));
        }
        if (!family.isManager(newManagerId)) {
            family.getManagerIds().add(newManagerId);
            try {
                if (!Boolean.TRUE.equals(dao().saveFamily(family))
                        || !Boolean.TRUE.equals(dao().savePerson(managing(member, family)))) {
                    return new Outcome(false, t("feedback.personRemoval.failed"));
                }
            } catch (final IOException | RuntimeException ex) {
                log.error("Could not make {} a manager of family {}", newManagerId, family.getId(), ex);
                return new Outcome(false, t("feedback.personRemoval.failed"));
            }
            Audit.builder(AuditAction.PERSON, AuditOutcome.SUCCESS).actor(actor)
                    .targetPerson(member.getEmail(), newManagerId.getValue())
                    .message("Made " + identity(member) + " a manager of family " + family.getId().getValue()
                            + " (person removal)").log();
        }
        return new Outcome(true, t("feedback.personRemoval.managerMade", displayName(member)));
    }

    /**
     * Whether the plan answers exactly the inventory's choices: a posted choice for a finding that is gone, or a
     * finding with choices the admin never saw (a payment recorded since the sheet was drawn), sends them back to
     * review rather than taking a default they did not pick.
     */
    private static boolean sameFindings(final PersonInventory inventory, final MergePlan plan) {
        for (final String key : plan.choices().keySet()) {
            if (inventory.finding(key) == null) {
                return false;
            }
        }
        return inventory.getFindings().stream()
                .noneMatch(each -> each.isHasChoices() && !plan.choices().containsKey(each.getKey()));
    }

    /**
     * Whether a family manager seat may pass to the person who stays: a family manager must be mailable, as
     * {@code FamilyCommands} requires of everyone it makes a manager.
     */
    static boolean seatPasses(final Person keeper) {
        return EmailAddresses.isValid(keeper.getEmail());
    }

    /**
     * The person with every other family member on their {@code managedUsers}: what authorization reads, kept in
     * step with the family row as {@code FamilyCommands} keeps it when it grants the manager flag.
     */
    static Person managing(final Person manager, final Family family) {
        for (final Person.Id other : family.getMemberIds()) {
            if (!other.equals(manager.getId()) && !manager.getManagedUsers().contains(other)) {
                manager.getManagedUsers().add(other);
            }
        }
        return manager;
    }

    // ------------------------------------------------------------------ merge

    /**
     * Merges {@code duplicateId} into {@code keeperId}: copies the chosen field values, applies each finding's
     * choice, then removes the duplicate with the admin cascade. Refused when the challenge is wrong, when either
     * person is unknown, when anything still refuses, or when the inventory changed since the admin chose (a
     * choice for a finding that is gone, or a new finding with choices the admin never saw: they review again).
     */
    public Outcome merge(final Person.Id duplicateId, final Person.Id keeperId, final MergePlan plan,
            final String challenge, final AuditActor actor) {
        if (!MERGE_WORD.equalsIgnoreCase(challenge == null ? "" : challenge.trim())) {
            return new Outcome(false, t("feedback.accountDeletionCommands.typeToConfirm", MERGE_WORD));
        }
        final PersonInventory inventory = mergeInventory(duplicateId, keeperId);
        if (inventory == null) {
            return new Outcome(false, Text.get("api.shared.noSuchPerson"));
        }
        if (inventory.isBlocked()) {
            return new Outcome(false, t("feedback.personRemoval.blocked"));
        }
        if (!sameFindings(inventory, plan)) {
            return new Outcome(false, t("feedback.personRemoval.changed"));
        }
        final Person duplicate = leaving(duplicateId);
        final Person keeper = load(keeperId);
        final String identity = identity(duplicate) + " into " + identity(keeper);
        try {
            new PersonMerge(this, duplicate, keeper, inventory, plan, actor).run();
            runCascade(leaving(duplicateId), actor);
        } catch (final RuntimeException | IOException ex) {
            log.error("Person merge did not complete for {}", identity, ex);
            Audit.builder(AuditAction.ALARM, AuditOutcome.FAILURE).actor(actor)
                    .targetPerson(duplicate.getEmail(), duplicateId.getValue())
                    .message("person.merge: INCOMPLETE for " + identity + ": " + ex).log();
            return new Outcome(false, t("feedback.personRemoval.failed"));
        }
        Audit.builder(AuditAction.PERSON, AuditOutcome.SUCCESS).actor(actor)
                .targetPerson(keeper.getEmail(), keeperId.getValue())
                .message("PERSON_MERGE: " + identity + "; fields=" + plan.takeFields() + "; choices="
                        + choicesText(inventory, plan) + "; " + tally(inventory)).log();
        return new Outcome(true, t("feedback.personRemoval.merged", displayName(duplicate), displayName(keeper)));
    }

    /**
     * The keeper's balance per organization before and after a merge's money moves, for the Activity step. Only
     * when the transactions are re-filed does anything move.
     */
    public List<BalanceLine> balancesAfter(final PersonInventory inventory, final MergePlan plan) {
        if (inventory == null || !inventory.isMerge()) {
            return List.of();
        }
        final Finding txs = inventory.finding("TRANSACTIONS");
        final boolean refile = txs != null && MOVE.equals(plan.codeFor(txs));
        // Only the duplicate's organizations: those are the balances a merge can change; the keeper's others are not
        // this page's to show. Nor is one the duplicate has left and the caller does not administer: they may still
        // have rows there, and the transactions' own items say how many.
        final List<Transaction> theirs = transactionsOf(inventory.getSubjectId());
        // A lodging bill the merge closes is not re-filed, so it moves nothing.
        final Map<String, Long> refiled = balancesByOrg(theirs.stream()
                .filter(tx -> !inventory.closesBill(tx.getTxId(), plan)).toList());
        final Map<String, Long> before = balancesByOrg(transactionsOf(inventory.getKeeperId()));
        final List<BalanceLine> out = new ArrayList<>();
        for (final String orgId : balancesByOrg(theirs).keySet()) {
            if (!callerReachesOrg(orgId)) {
                continue;
            }
            final long moved = refile ? refiled.getOrDefault(orgId, 0L) : 0L;
            // No figure travels with a line whose reader may not see one: the page asks its state and its text.
            out.add(callerReadsMoney(orgId) ? new BalanceLine(orgName(orgId), before.getOrDefault(orgId, 0L), moved,
                    true) : new BalanceLine(orgName(orgId), 0L, 0L, false));
        }
        return out;
    }

    // ------------------------------------------------------------------ values

    /** The fields a merge can take from the duplicate. The sign-in email is not one: it changes how they sign in. */
    static final List<String> MERGE_FIELDS = List.of("nickname", "first", "middle", "last", "cell", "address",
            "birthdate", "tsa", "passport", "emergencyName", "emergencyPhone", "notes");
    /** Each merge field's label key: the shared words where the product already has them. */
    private static final Map<String, String> FIELD_LABELS = Map.ofEntries(
            Map.entry("nickname", "feedback.personRemoval.field.nickname"),
            Map.entry("first", "common.firstName"),
            Map.entry("middle", "feedback.personRemoval.field.middle"),
            Map.entry("last", "common.lastName"),
            Map.entry("cell", "feedback.personRemoval.field.cell"),
            Map.entry("address", "common.address"),
            Map.entry("birthdate", "common.birthdate"),
            Map.entry("tsa", "feedback.personRemoval.field.tsa"),
            Map.entry("passport", "feedback.personRemoval.field.passport"),
            Map.entry("emergencyName", "feedback.familyCommands.fieldEmergencyContact"),
            Map.entry("emergencyPhone", "feedback.personRemoval.field.emergencyPhone"),
            Map.entry("notes", "common.notes"));

    /** The fields whose values differ and where the duplicate has one, in display order. */
    static List<FieldDiff> diffs(final Person keeper, final Person duplicate) {
        final List<FieldDiff> out = new ArrayList<>();
        for (final String field : MERGE_FIELDS) {
            final String kept = fieldText(keeper, field);
            final String other = fieldText(duplicate, field);
            if (!other.isBlank() && !other.equals(kept)) {
                out.add(new FieldDiff(field, Text.get(FIELD_LABELS.get(field)), kept, other));
            }
        }
        return out;
    }

    static String fieldText(final Person person, final String field) {
        final Object value = switch (field) {
            case "nickname" -> person.getNickname();
            case "first" -> person.getFirst();
            case "middle" -> person.getMiddle();
            case "last" -> person.getLast();
            case "cell" -> person.getCell();
            case "address" -> person.getAddress() == null ? null : person.getAddress().oneLine();
            case "birthdate" -> person.getBirthdate();
            case "tsa" -> person.getTsa();
            case "passport" -> passportText(person);
            case "emergencyName" -> person.getEmergencyContactName();
            case "emergencyPhone" -> person.getEmergencyContactPhone();
            case "notes" -> person.getNotes();
            default -> null;
        };
        return value == null ? "" : value.toString().trim();
    }

    /** A passport as one line: number, country, expiry. */
    private static String passportText(final Person person) {
        if (person.getPassport() == null) {
            return null;
        }
        final List<String> parts = new ArrayList<>();
        for (final Object part : new Object[] {person.getPassport().getNumber(), person.getPassport().getCountry(),
                person.getPassport().getExpires()}) {
            if (part != null && !part.toString().isBlank()) {
                parts.add(part.toString().trim());
            }
        }
        return String.join(", ", parts);
    }

    /** Copies one field's value from the duplicate onto the keeper. */
    static void takeField(final Person keeper, final Person duplicate, final String field) {
        switch (field) {
            case "nickname" -> keeper.setNickname(duplicate.getNickname());
            case "first" -> keeper.setFirst(duplicate.getFirst());
            case "middle" -> keeper.setMiddle(duplicate.getMiddle());
            case "last" -> keeper.setLast(duplicate.getLast());
            case "cell" -> keeper.setCell(duplicate.getCell());
            case "address" -> keeper.setAddress(duplicate.getAddress());
            case "birthdate" -> keeper.setBirthdate(duplicate.getBirthdate());
            case "tsa" -> keeper.setTsa(duplicate.getTsa());
            case "passport" -> keeper.setPassport(duplicate.getPassport());
            case "emergencyName" -> keeper.setEmergencyContactName(duplicate.getEmergencyContactName());
            case "emergencyPhone" -> keeper.setEmergencyContactPhone(duplicate.getEmergencyContactPhone());
            case "notes" -> keeper.setNotes(duplicate.getNotes());
            default -> throw new IllegalArgumentException("Not a merge field: " + field);
        }
    }

    // ------------------------------------------------------------------ lookups

    Person load(final Person.Id personId) {
        return personId == null ? null : dao().getPerson(personId, Cached.NO).orElse(null);
    }

    /**
     * The person a removal or a merge takes away: a live one, or for a site admin one the old trash icon
     * soft-deleted. That icon marked the row and left every other table alone, and no lookup finds such a row any
     * more, so without this their rosters, registrations and privileges could never be moved or cleared (owner
     * decision 2026-12-26). A site admin only: the row's organizations may be gone from it, so nobody else's reach
     * over it can be judged.
     */
    Person leaving(final Person.Id personId) {
        final Person live = load(personId);
        return live != null ? live : oldRecord(personId);
    }

    /**
     * The row the old trash icon soft-deleted, as it is stored, for the page that opens one by its id; null for a
     * live person, for an id nobody has, and for anyone but a site admin. Null too once the cascade has been through
     * the row ({@link PersonCascade#finished}), whether a removal took the person away ("Deleted Account") or this
     * very path finished an old record ("Deleted (Ana)"): they are simply gone, a merge posted twice finds nobody
     * the second time, and what was kept under them on purpose (their words, their money) is not something a later
     * merge should hand to anyone.
     */
    public Person oldRecord(final Person.Id personId) {
        if (personId == null || !callerIsSiteAdmin()) {
            return null;
        }
        return dao().getStoredPerson(personId)
                .filter(stored -> stored.getDeleted() != null && !PersonCascade.finished(stored))
                .orElse(null);
    }

    /** A live registration: one whose status is not NOT_REGISTERED. */
    Optional<Registration> liveRegistration(final String tripId, final Person.Id personId) {
        return dao().getRegistration(tripId, personId, Cached.NO)
                .filter(reg -> reg.getStatus() != Registration.Status.NOT_REGISTERED);
    }

    /**
     * Whether the keeper takes the duplicate's registration on this trip when its place moves: when they have none,
     * or when theirs is a canceled or never finished one (a stored row with no registration in it) and the
     * duplicate's is live.
     */
    boolean keeperTakesRegistration(final String tripId, final Person.Id dup, final Person.Id keep) {
        return liveRegistration(tripId, dup).isPresent()
                ? liveRegistration(tripId, keep).isEmpty()
                : dao().getRegistration(tripId, keep, Cached.NO).isEmpty();
    }

    /**
     * Whether moving the duplicate's place on a trip would give the keeper anything worth asking about: a roster
     * place, an event sign-up, a private event note, or a live registration where they have none. The sheet asks
     * about past trips only when this is true of one of them: where the keeper already has all of it, moving and
     * not moving end the same way. A canceled or never finished registration (a stored row with no registration in
     * it) is not counted, though a move carries it along: it is on no line of the sheet, and a question it alone
     * raised would be about nothing the admin can see.
     */
    boolean keeperGains(final Trip trip, final Person.Id dup, final Person.Id keep) {
        if (names(trip.getPeople(), dup) && !names(trip.getPeople(), keep)) {
            return true;
        }
        for (final TripEvent event : trip.getTripEvents()) {
            final String note = eventNote(event, dup);
            if ((names(event.getParticipants(), dup) && !names(event.getParticipants(), keep))
                    || (note != null && !carriesNote(eventNote(event, keep), note))) {
                return true;
            }
        }
        return liveRegistration(trip.getId(), dup).isPresent() && liveRegistration(trip.getId(), keep).isEmpty();
    }

    /**
     * A person's private note on an event, null for none. The page stores a note that was cleared as an empty text,
     * and that is none: counted, it showed "1 event note" and raised a question over nothing.
     */
    static String eventNote(final TripEvent event, final Person.Id who) {
        return Util.blankToNull(event.getPrivNotes().get(who));
    }

    /** Whether the keeper's note on an event already holds the duplicate's: the same text, or ending with it. */
    static boolean carriesNote(final String mine, final String theirs) {
        return mine != null && (mine.equals(theirs) || mine.endsWith("\n" + theirs));
    }

    static boolean names(final List<Person.Id> people, final Person.Id who) {
        return people != null && people.contains(who);
    }

    /** On the roster, on the staff, or signed up for one of the trip's events. */
    static boolean seated(final Trip trip, final Person.Id who) {
        if ((trip.getPeople() != null && trip.getPeople().contains(who))
                || (trip.getDirectorIds() != null && trip.getDirectorIds().contains(who))
                || (trip.getFacilitatorIds() != null && trip.getFacilitatorIds().contains(who))) {
            return true;
        }
        for (final TripEvent event : trip.getTripEvents()) {
            if (event.getParticipants() != null && event.getParticipants().contains(who)) {
                return true;
            }
        }
        return false;
    }

    static String statusOf(final Optional<Registration> reg) {
        return reg.map(Registration::getStatus).map(Registration.Status::getLabel)
                .orElse(Text.get("feedback.personRemoval.onRoster"));
    }

    List<Transaction> transactionsOf(final Person.Id personId) {
        return dao().getTransactions(personId, Cached.NO).stream()
                .filter(tx -> tx != null && tx.getDeleted() == null)
                .toList();
    }

    /** Signed balance per organization id ("" for org-less rows), in cents: negative means they owe. */
    static Map<String, Long> balancesByOrg(final List<Transaction> txs) {
        final Map<String, Long> balances = new LinkedHashMap<>();
        for (final Transaction tx : txs) {
            balances.merge(Util.orDefault(tx.getOrgId(), ""), AccountDeletionCommands.shareCents(tx), Long::sum);
        }
        return balances;
    }

    /**
     * Media rows this person uploaded: library pictures and chat-album photos, by id or by address. By the address
     * only while it is theirs ({@link PersonCascade#ownAddress}): an old record's may be a live person's now.
     */
    List<MediaItem> uploadsOf(final Person person) {
        final String id = person.getId().getValue();
        final String email = cascade().ownAddress(person);
        return dao().getAllMedia(Cached.NO).stream()
                .filter(item -> item.getUploadedBy() != null
                        && (item.getUploadedBy().equals(id)
                        || (email != null && !email.isBlank() && item.getUploadedBy().equalsIgnoreCase(email))))
                .toList();
    }

    String orgName(final String orgId) {
        if (orgId == null || orgId.isEmpty()) {
            return t("feedback.ledgerCommands.unassignedOrgName");
        }
        return dao().getOrganization(Organization.Id.from(orgId), Cached.YES)
                .map(Organization::getName).orElse(orgId);
    }

    private static String tally(final PersonInventory inventory) {
        final StringBuilder out = new StringBuilder();
        for (final Finding each : inventory.getFindings()) {
            out.append(each.getKey()).append('=').append(each.getCount()).append(' ');
        }
        return out.toString().trim();
    }

    private static String choicesText(final PersonInventory inventory, final MergePlan plan) {
        final StringBuilder out = new StringBuilder();
        for (final Finding each : inventory.getFindings()) {
            if (each.isHasChoices()) {
                out.append(each.getKey()).append('=').append(plan.codeFor(each)).append(' ');
            }
        }
        return out.toString().trim();
    }

    static String identity(final Person person) {
        return displayName(person) + " <" + Util.orDefault(person.getEmail(), "") + "> ("
                + person.getId().getValue() + ")";
    }

    static String displayName(final Person person) {
        return (Util.orDefault(person.getFirst(), "") + " " + Util.orDefault(person.getLast(), "")).strip();
    }

    /**
     * What the merge sheet calls one of its two people in a button, a column heading or a note: their email, since
     * two records of one person often carry the same name, or names one letter apart (owner, 2026-12-28). An address
     * says which of the two is meant only when it is theirs alone: a blank one, a placeholder that is no address
     * ("joe.smith"), and one {@code other} holds too (a record the old trash icon deleted keeps its address, and
     * the same person may have signed up with it again since) fall back to the full name.
     */
    static String sheetName(final Person person, final Person other) {
        return namedByEmail(person, other) ? person.getEmail().strip() : displayName(person);
    }

    /** Whether {@code person}'s email is an address and theirs alone of the two. */
    static boolean namedByEmail(final Person person, final Person other) {
        final String email = Util.orDefault(person.getEmail(), "").strip();
        return EmailAddresses.isValid(email)
                && (other == null || !email.equalsIgnoreCase(Util.orDefault(other.getEmail(), "").strip()));
    }

    static String money(final long cents) {
        return String.format(Locale.US, "$%,.2f", cents / 100d);
    }

    private static String t(final String key, final Object... args) {
        return Text.get(key, args);
    }
}
