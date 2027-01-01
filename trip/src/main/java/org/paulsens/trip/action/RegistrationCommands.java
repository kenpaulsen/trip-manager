package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.mail.EditableMail;
import org.paulsens.trip.model.DataId;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.PersonDataValue;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.security.TicketCodes;
import org.paulsens.trip.util.PersonNames;

@Slf4j
@Named("reg")
@ApplicationScoped
public class RegistrationCommands {
    private static final String ROOM = "room";

    private final java.util.function.Supplier<Caller> callerSource;
    private final java.util.function.Supplier<TripCommands> tripSource;
    private final java.util.function.Supplier<AuditCommands> auditSource;
    private final java.util.function.Supplier<MailCommands> mailSource;
    private final java.util.function.Supplier<MailAddressCommands> mailAddrSource;
    private final java.util.function.Supplier<OrgCommands> orgSource;
    /** The lodging reservations, consulted before the legacy free-text room (see {@link #getRoomPDV}). */
    private final java.util.function.Supplier<LodgingCommands> lodgingSource;
    /** The required-documents gate ({@code WAIVERS_REQUIRED}), bound to this bean's caller. */
    private final java.util.function.Supplier<WaiverCommands> waiverSource;

    public RegistrationCommands() {
        this(Caller::current);
    }

    /** Test seam (the FamilyCommands pattern): {@code Caller.current()} needs a FacesContext tests lack. */
    public RegistrationCommands(final java.util.function.Supplier<Caller> callerSource) {
        this(callerSource, TripCommands::new, AuditCommands::new, MailCommands::new, MailAddressCommands::new);
    }

    /** Full-collaborator seam for {@link #applyStatusChange}'s trip/audit/mail side effects. */
    RegistrationCommands(final java.util.function.Supplier<Caller> callerSource,
            final java.util.function.Supplier<TripCommands> tripSource,
            final java.util.function.Supplier<AuditCommands> auditSource,
            final java.util.function.Supplier<MailCommands> mailSource,
            final java.util.function.Supplier<MailAddressCommands> mailAddrSource) {
        // The org commands run as THIS bean's caller, so a join-on-registration audits as the person (or
        // family manager) who registered, never as an anonymous or system actor.
        this(callerSource, tripSource, auditSource, mailSource, mailAddrSource,
                () -> new OrgCommands(callerSource));
    }

    /** The full seam plus the org membership writer ({@link #registerParty}'s join-on-registration). */
    RegistrationCommands(final java.util.function.Supplier<Caller> callerSource,
            final java.util.function.Supplier<TripCommands> tripSource,
            final java.util.function.Supplier<AuditCommands> auditSource,
            final java.util.function.Supplier<MailCommands> mailSource,
            final java.util.function.Supplier<MailAddressCommands> mailAddrSource,
            final java.util.function.Supplier<OrgCommands> orgSource) {
        this.callerSource = callerSource;
        this.tripSource = tripSource;
        this.auditSource = auditSource;
        this.mailSource = mailSource;
        this.mailAddrSource = mailAddrSource;
        this.orgSource = orgSource;
        this.lodgingSource = () -> new LodgingCommands(callerSource);
        this.waiverSource = () -> new WaiverCommands(callerSource);
    }

    /**
     * Whether the Registrations page may MOVE this traveler's registration from one trip to another: a site
     * admin, or someone who administers the registrations of BOTH trips, and the traveler is within the
     * destination trip's staff reach ({@link #withinStaffReach}). A move files a Pending registration on the
     * destination, which makes the traveler "on" that trip for its staff, so without this the destination came
     * from a hidden field and a registration admin of one trip could file anybody onto any other organization's
     * trip. Growls the refusal; true when the move may go ahead.
     */
    public boolean mayMoveRegistration(final String fromTripId, final Person.Id userId, final String toTripId) {
        final Caller caller = callerSource.get();
        final org.paulsens.trip.model.Trip from = existingTrip(fromTripId);
        final org.paulsens.trip.model.Trip to = existingTrip(toTripId);
        if (from == null || to == null || userId == null || from.getId().equals(to.getId())) {
            return PageFeedback.refuse(Text.get("feedback.registrationCommands.notMovedChooseTrip"));
        }
        final boolean administersBoth = caller.isSiteAdmin()
                || caller.has(PrivilegeCommands.REGISTRATION_ADMIN, from.getId())
                        && caller.has(PrivilegeCommands.REGISTRATION_ADMIN, to.getId());
        if (!administersBoth) {
            return PageFeedback.refuse(Text.get("feedback.registrationCommands.notMovedNotAdmin"));
        }
        if (!withinStaffReach(to, userId)) {
            // The sentence's "this trip" is the destination, so it takes the destination's kind.
            return PageFeedback.refuse(
                    Text.forKind(to.getKind(), "feedback.registrationCommands.notMovedOutOfReach"));
        }
        return true;
    }

    /**
     * The Registrations page's Move menu: the active trips of this site, other than {@code fromTripId}, whose
     * registrations the caller administers (every one for a site admin). It offers exactly the destinations
     * {@link #mayMoveRegistration} can allow, so a registration admin of one trip is not shown a dozen trips that
     * all answer "Not moved"; that check still runs on Yes, and it alone also asks for the traveler's reach.
     */
    public List<org.paulsens.trip.model.Trip> moveDestinations(final String fromTripId) {
        final Caller caller = callerSource.get();
        if (!caller.isAuthenticated()) {
            return List.of();
        }
        return moveDestinationsOf(caller, fromTripId, tripSource.get().getActiveTrips(1));
    }

    /** The candidates other than {@code fromTripId} whose registrations {@code caller} administers. */
    static List<org.paulsens.trip.model.Trip> moveDestinationsOf(final Caller caller, final String fromTripId,
            final List<org.paulsens.trip.model.Trip> candidates) {
        return candidates.stream()
                .filter(trip -> !trip.getId().equals(fromTripId))
                .filter(trip -> caller.has(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId()))
                .toList();
    }

    private static org.paulsens.trip.model.Trip existingTrip(final String tripId) {
        if (tripId == null || tripId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
    }

    public Registration createRegistration(final String tripId, final Person.Id userId) {
        return new Registration(tripId, userId);
    }

    public boolean saveRegistration(final Registration reg) {
        final String who = String.valueOf(reg.getUserId());
        // The backstop for the CONFIRMED => ticket invariant: whatever path confirmed it, the stored row has one.
        return PageSaves.saveOrGrowl(() -> DAO.getInstance().saveRegistration(withTicket(reg)),
                () -> Text.get("feedback.registrationCommands.errorSaving", who, reg.getTripId()),
                () -> Text.get("feedback.registrationCommands.unableToSave", who, reg.getTripId()), "registration");
    }

    /**
     * A MULTI_CHOICE answer as the list a {@code selectManyCheckbox} binds to. The answer is stored comma-joined
     * in the registration's String-valued options map; binding a selectMany straight to that map would put a
     * {@code String[]} into it, which then fails to serialize. Usage:
     * {@code value="#{reg.multiAnswer(answers, opt.key).values}"}.
     */
    public MultiAnswer multiAnswer(final java.util.Map<String, String> answers, final String key) {
        return new MultiAnswer(answers, key);
    }

    /** See {@link #multiAnswer}: reads and writes one comma-joined answer, created per EL evaluation. */
    public static final class MultiAnswer {
        private final java.util.Map<String, String> answers;
        private final String key;

        MultiAnswer(final java.util.Map<String, String> answers, final String key) {
            this.answers = answers;
            this.key = key;
        }

        public List<String> getValues() {
            final String stored = (answers == null || key == null) ? null : answers.get(key);
            final List<String> values = new java.util.ArrayList<>();
            if (stored != null) {
                for (final String part : stored.split(",")) {
                    if (!part.isBlank()) {
                        values.add(part.trim());
                    }
                }
            }
            return values;
        }

        public void setValues(final List<String> values) {
            if (answers == null || key == null) {
                return;
            }
            if (values == null || values.isEmpty()) {
                answers.remove(key);
            } else {
                answers.put(key, String.join(",", values));
            }
        }
    }

    /**
     * The shown, required questions this registration leaves unanswered, by label (empty when complete). A question
     * hidden from registrants is never required of them.
     */
    public static List<String> missingAnswers(final org.paulsens.trip.model.Trip trip, final Registration reg) {
        if (trip == null) {
            return List.of();
        }
        final java.util.Map<String, String> answers = (reg == null) ? java.util.Map.of() : reg.getOptions();
        return trip.getRegOptions().stream()
                .filter(opt -> Boolean.TRUE.equals(opt.getShow()) && opt.isRequiredFlag())
                .filter(opt -> !opt.isAnswered(answers.get(opt.getKey())))
                .map(RegistrationOption::getShortDesc)
                .toList();
    }

    /**
     * The registration with a ticket code when it is CONFIRMED and has none, else the registration itself. Every
     * CONFIRMED registration carries a ticket (the check-in QR and the ticket page key on it, see
     * {@code docs/checkin.md}); {@link #saveRegistration} applies this to everything it stores, and a path that
     * needs the code on the object it holds (the approval mail) applies it first.
     */
    public static Registration withTicket(final Registration reg) {
        if (reg == null || reg.getStatus() != Registration.Status.CONFIRMED || reg.getTicketCode() != null) {
            return reg;
        }
        return reg.withTicketCode(TicketCodes.mint());
    }

    /**
     * Registers every SELECTED traveler in one family submit: one ordinary row per traveler, PENDING unless
     * they are already on the roster ({@link #initialStatus}) (the admin approve flow, rosters, and exports
     * see nothing new), stamped with who registered them and a
     * shared party id so the admin page can group the family. Validation is per traveler and all-or-nothing
     * per traveler (a refused traveler is reported and skipped; the others still register).
     *
     * @param trip     the page's in-hand Trip -- never re-read here (the stale-cache rule)
     * @param selected personId value -> Boolean, the "Who's going?" checkboxes
     * @param regs     personId value -> that traveler's transient Registration carrying the page's answers
     * @return the travelers actually registered (empty, with faces messages, when none were)
     */
    public List<Person> registerParty(final org.paulsens.trip.model.Trip trip,
            final java.util.Map<String, Object> selected,
            final java.util.Map<String, Registration> regs) {
        return registerParty(trip, selected, regs, null);
    }

    /**
     * How a party submit went, traveler by traveler: who was newly registered, whose already-filed answers
     * were updated, and who was refused with why. The refusal codes are the REST edge's vocabulary; the page
     * turns them into its growls in {@link #registerParty}.
     */
    public record PartyOutcome(List<Person> registered, List<Person> updated,
            java.util.Map<String, String> refused) {

        /** The caller may not act for this traveler (not themselves, not managed, not a site admin). */
        public static final String NOT_ALLOWED = "NOT_ALLOWED";
        /** Already pending or confirmed: nothing to file, the page shows their status instead of a form. */
        public static final String ALREADY_REGISTERED = "ALREADY_REGISTERED";
        /** The trip has started (or the traveler is otherwise unjoinable) and they are not on the roster. */
        public static final String CANNOT_JOIN = "CANNOT_JOIN";
        /** The trip requires documents this traveler has not agreed to (both boxes, each document). */
        public static final String WAIVERS_REQUIRED = "WAIVERS_REQUIRED";
        /** A question the trip marks required is unanswered for this traveler. */
        public static final String ANSWERS_REQUIRED = "ANSWERS_REQUIRED";
        /** The trip registers new people only through priced checkout, which takes payment first. */
        public static final String CHECKOUT_REQUIRED = "CHECKOUT_REQUIRED";

        static PartyOutcome empty() {
            return new PartyOutcome(new java.util.ArrayList<>(), new java.util.ArrayList<>(),
                    new java.util.LinkedHashMap<>());
        }
    }

    /**
     * @param digests personId value -> Boolean daily-digest answers, parked on each registration BEFORE its
     *                save (approval is what turns the answer into a real chat preference); null skips.
     */
    public List<Person> registerParty(final org.paulsens.trip.model.Trip trip,
            final java.util.Map<String, Object> selected,
            final java.util.Map<String, Registration> regs,
            final java.util.Map<String, Object> digests) {
        return registerParty(trip, selected, regs, digests, null);
    }

    /**
     * @param waiverChecks the page's document checkboxes (the draft's flat map, keyed by
     *                     {@code WaiverCommands.checkKey}); null when the trip requires none.
     */
    public List<Person> registerParty(final org.paulsens.trip.model.Trip trip,
            final java.util.Map<String, Object> selected,
            final java.util.Map<String, Registration> regs,
            final java.util.Map<String, Object> digests,
            final java.util.Map<String, Object> waiverChecks) {
        if (trip == null || currentPerson() == null || selected == null || regs == null) {
            PageFeedback.error(Text.get("feedback.registrationCommands.nothingRegistered"),
                    Text.forKind(trip == null ? null : trip.getKind(),
                            "feedback.registrationCommands.selectTraveler"));
            return new java.util.ArrayList<>();
        }
        final PartyOutcome outcome = registerPartyOutcome(trip, selected, regs, digests,
                WaiverCommands.agreementsFromChecks(waiverChecks), WaiverCommands.ClientInfo.web());
        final PersonCommands people = PersonCommands.getPersonCommands();
        for (final java.util.Map.Entry<String, String> refusal : outcome.refused().entrySet()) {
            final String name = people.getPerson(Person.Id.from(refusal.getKey())).getPreferredName();
            if (PartyOutcome.NOT_ALLOWED.equals(refusal.getValue())) {
                PageFeedback.error(Text.get("feedback.registrationCommands.notRegistered"),
                        Text.get("api.registrations.cannotRegister", name));
            } else if (PartyOutcome.CANNOT_JOIN.equals(refusal.getValue())) {
                PageFeedback.warn(Text.get("feedback.registrationCommands.notRegistered"),
                        Text.forKind(trip.getKind(), "feedback.registrationCommands.cannotJoin", name));
            } else if (PartyOutcome.WAIVERS_REQUIRED.equals(refusal.getValue())) {
                PageFeedback.warn(Text.get("feedback.registrationCommands.notRegistered"),
                        Text.get("feedback.registrationCommands.waiversRequired", name));
            } else if (PartyOutcome.CHECKOUT_REQUIRED.equals(refusal.getValue())) {
                PageFeedback.warn(Text.get("feedback.registrationCommands.notRegistered"),
                        Text.get("feedback.registrationCommands.checkoutRequired", name));
            } else if (PartyOutcome.ANSWERS_REQUIRED.equals(refusal.getValue())) {
                PageFeedback.warn(Text.get("feedback.registrationCommands.answersRequired", name,
                        String.join(", ", missingAnswers(trip, regs.get(refusal.getKey())))));
            }
        }
        if (outcome.registered().isEmpty() && outcome.updated().isEmpty()) {
            PageFeedback.warn(Text.get("feedback.registrationCommands.nothingRegistered"),
                    Text.forKind(trip.getKind(), "feedback.registrationCommands.noTravelersRegistered"));
        } else if (!outcome.updated().isEmpty()) {
            final List<String> names = outcome.updated().stream().map(Person::getPreferredName).toList();
            PageFeedback.info(Text.get("feedback.registrationCommands.changesSaved"),
                    Text.get("feedback.registrationCommands.updatedResponses", String.join(", ", names)));
        }
        return outcome.registered();
    }

    /**
     * The status a freshly filed registration is saved with. Someone already ON the roster -- added by hand
     * by the office, or seeded -- is travelling whatever the registration table says, so completing their
     * form must not file them as Pending: Pending is "awaiting a place", and un-approving a member that
     * way took people off a trip they were already part of (reported 2026-09-14). Everyone else starts
     * Pending and waits for approval. The page and the REST edge echo the same answer, so all three
     * clients agree on what they just filed.
     */
    public static Registration.Status initialStatus(final org.paulsens.trip.model.Trip trip,
            final Person.Id traveler) {
        return (trip != null && trip.getPeople().contains(traveler))
                ? Registration.Status.CONFIRMED : Registration.Status.PENDING;
    }

    /**
     * {@link #registerParty} with the outcome returned instead of growled: the same saves, in the same
     * order, with the same authorization per traveler; the REST party endpoint reports it per traveler and
     * the page turns it into its messages. Nobody signed in, or a missing argument, is an empty outcome.
     */
    public PartyOutcome registerPartyOutcome(final org.paulsens.trip.model.Trip trip,
            final java.util.Map<String, Object> selected,
            final java.util.Map<String, Registration> regs,
            final java.util.Map<String, Object> digests) {
        return registerPartyOutcome(trip, selected, regs, digests, null, null);
    }

    /**
     * The party submit with each traveler's document answers. A traveler's agreements are recorded as soon as
     * they are allowed to be acted for -- an agreement stands even when the registration is refused for
     * another reason, and an already-registered traveler re-signs a moved document this way -- and a NEW
     * registration is then refused {@code WAIVERS_REQUIRED} while any required document is unsigned. Nobody
     * already registered is ever un-registered by a document (owner decision 2026-10-27).
     *
     * @param agreements personId value -> that traveler's agreements; null or absent means none were given
     * @param client     where the agreements came from, for the record
     */
    public PartyOutcome registerPartyOutcome(final org.paulsens.trip.model.Trip trip,
            final java.util.Map<String, Object> selected,
            final java.util.Map<String, Registration> regs,
            final java.util.Map<String, Object> digests,
            final java.util.Map<String, List<WaiverCommands.Agreement>> agreements,
            final WaiverCommands.ClientInfo client) {
        final PartyOutcome outcome = PartyOutcome.empty();
        final Person me = currentPerson();
        if (trip == null || me == null || selected == null || regs == null) {
            return outcome;
        }
        final String party = java.util.UUID.randomUUID().toString();
        final PersonCommands people = PersonCommands.getPersonCommands();
        for (final java.util.Map.Entry<String, Object> entry : selected.entrySet()) {
            if (!Boolean.TRUE.equals(entry.getValue())) {
                continue;
            }
            final Person.Id travelerId = Person.Id.from(entry.getKey());
            if (!canRegisterFor(me, travelerId)) {
                outcome.refused().put(entry.getKey(), PartyOutcome.NOT_ALLOWED);
                continue;
            }
            final WaiverCommands waivers = waiverSource.get();
            if (agreements != null && agreements.containsKey(entry.getKey())) {
                waivers.applyAgreements(trip, travelerId, agreements.get(entry.getKey()), client);
            }
            final Registration reg = regs.get(entry.getKey());
            if (reg == null || reg.getStatus() != Registration.Status.NOT_REGISTERED) {
                // Already pending/confirmed: nothing to file (their answers may still be edited below).
                outcome.refused().put(entry.getKey(), PartyOutcome.ALREADY_REGISTERED);
                continue;
            }
            if (trip.getCheckout().isOn()) {
                // Pay-first (docs/checkout.md): a free filing here would skip the payment checkout requires.
                outcome.refused().put(entry.getKey(), PartyOutcome.CHECKOUT_REQUIRED);
                continue;
            }
            // A traveler already ON the roster bypasses canJoin (which is false for them by definition):
            // people get added to trips by hand, and filing/maintaining their registration row afterwards
            // must keep working -- the pre-merge single-traveler page allowed exactly that.
            if (!trip.canJoin(travelerId) && !trip.getPeople().contains(travelerId)) {
                outcome.refused().put(entry.getKey(), PartyOutcome.CANNOT_JOIN);
                continue;
            }
            if (!waivers.isSatisfied(trip, travelerId)) {
                outcome.refused().put(entry.getKey(), PartyOutcome.WAIVERS_REQUIRED);
                continue;
            }
            if (!missingAnswers(trip, reg).isEmpty()) {
                outcome.refused().put(entry.getKey(), PartyOutcome.ANSWERS_REQUIRED);
                continue;
            }
            reg.getOptions().put(Registration.OPT_REGISTERED_BY, me.getId().getValue());
            reg.getOptions().put(Registration.OPT_PARTY, party);
            // A traveler the caller gave no answer for (the app may omit it) parks nothing: approval then
            // writes no choice, and the defaults hold without one (ChatNotifyPref.digestChosen).
            if (digests != null && digests.containsKey(entry.getKey()) && trip.getChatEnabled()) {
                new ChatCommands().setDigestChoice(reg, Boolean.TRUE.equals(digests.get(entry.getKey())));
            }
            final Registration.Status status = initialStatus(trip, travelerId);
            final Registration filed = reg.withStatus(status);
            if (saveRegistration(filed)) {
                outcome.registered().add(people.getPerson(travelerId));
                // Join-on-registration (user-locked 2026-09-01): an accepted registration is what makes an
                // existing account a member of the trip's organization -- browsing its site never does.
                // After the save, so a refused registration joins nobody; a failed join never undoes it.
                orgSource.get().joinOnRegistration(trip, travelerId);
                if (status == Registration.Status.CONFIRMED) {
                    // No approval step lies ahead to turn the digest answer into a chat preference.
                    new ChatCommands().applyRegistrationDigestChoice(trip, filed);
                }
            }
        }
        outcome.updated().addAll(saveResponseEdits(trip, regs, digests, me, people));
        return outcome;
    }

    /**
     * The two mails a party submit sends, once, for the whole party: the office's "New Registration" note and
     * the registrant's "registration received" copy (the TRIP's org picks the template; blank for a legacy
     * org-less trip is the site default). One method so the page and the REST edge cannot drift; a mail
     * failure is logged, never thrown -- the registrations are already saved and must not look otherwise. Both
     * are composed here and SENT in the background ({@code MailCommands.sendLater}), as the registrant: the
     * Register button used to wait on two SES round trips in a row.
     */
    public void sendRegistrationMail(final org.paulsens.trip.model.Trip trip, final List<Person> registered) {
        if (trip == null || registered == null || registered.isEmpty()) {
            return;
        }
        final Person me = currentPerson();
        final MailCommands mail = mailSource.get();
        final MailAddressCommands addresses = mailAddrSource.get();
        final org.paulsens.trip.audit.AuditActor actor = callerSource.get().auditActor();
        try {
            final String office = addresses.recipientFor("reg.notify.email", trip);
            final Locale officeLanguage = ReaderLanguage.ofStaffAddress(office, trip);
            final EditableMail.Words notice = newRegistrationNotice(registered, trip, officeLanguage);
            mail.sendLater(addresses.tripFromFor("reg.notify.from", trip), office, null, null, notice.subject(),
                    notice.body(), actor);
            // In the registrant's own language (the email's version in it, when one is written).
            final Locale registrantLanguage = ReaderLanguage.of(me, trip);
            final String orgId = trip.getOrgId() == null ? "" : trip.getOrgId();
            mail.sendManagedTemplateForOrgLater("registration-received", orgId, registrantLanguage,
                    receivedMailValues(trip, registered,
                            mail.writtenLocale("registration-received", orgId, registrantLanguage)),
                    me == null ? null : me.getEmail(),
                    addresses.tripFromFor("reg.mail.from", trip), addresses.replyToFor("reg.mail.replyTo", trip), null,
                    actor);
        } catch (final RuntimeException ex) {
            log.error("Registration mail for trip {} failed after the rows were saved", trip.getId(), ex);
        }
        // The trip's own "when someone registers" messages (docs/reminders.md). Off-thread and never thrown.
        org.paulsens.trip.reminder.TripTriggers.fire(org.paulsens.trip.model.TripReminder.Action.REGISTERED, trip,
                registered);
    }

    /**
     * The re-edit path for travelers who are ALREADY registered (pending or confirmed): gated on the
     * {@code reg.allowEdits} setting, and applied onto the freshly-read STORED row rather than saving the
     * page's draft object -- the draft's status can be behind the store (an admin may have approved
     * meanwhile), and saving the draft wholesale would silently revert that. Only the form's own fields
     * move: the visible option answers and (while chat is enabled) the parked digest choice; status and
     * reserved keys are untouched. No-op rows are detected and skipped, so an untouched submit writes
     * nothing and says nothing.
     *
     * @return the travelers whose registrations were actually updated
     */
    private List<Person> saveResponseEdits(final org.paulsens.trip.model.Trip trip,
            final java.util.Map<String, Registration> regs,
            final java.util.Map<String, Object> digests,
            final Person me, final PersonCommands people) {
        final List<Person> updated = new java.util.ArrayList<>();
        if (!new ConfigCommands().getBoolean(org.paulsens.trip.config.KnownSettings.REG_ALLOW_EDITS)) {
            return updated;
        }
        final ChatCommands chat = new ChatCommands();
        for (final java.util.Map.Entry<String, Registration> entry : regs.entrySet()) {
            final Registration draftReg = entry.getValue();
            if (draftReg == null || draftReg.getStatus() == Registration.Status.NOT_REGISTERED) {
                continue;
            }
            final Person.Id who = Person.Id.from(entry.getKey());
            if (!canRegisterFor(me, who)) {
                continue;
            }
            final Registration stored = DAO.getInstance().getRegistration(trip.getId(), who, Cached.NO).orElse(null);
            if (stored == null || stored.getStatus() == Registration.Status.NOT_REGISTERED) {
                continue;   // the store no longer agrees they are registered; nothing to edit
            }
            boolean changed = applyOptionEdits(trip, stored, draftReg);
            if (digests != null && trip.getChatEnabled() && digests.containsKey(entry.getKey())) {
                final boolean wanted = Boolean.TRUE.equals(digests.get(entry.getKey()));
                if (chat.digestChoice(stored) != wanted) {
                    chat.setDigestChoice(stored, wanted);
                    changed = true;
                }
            }
            if (changed && saveRegistration(stored)) {
                updated.add(people.getPerson(who));
                regs.put(entry.getKey(), stored);   // the page's (session-draft) copy follows the saved row
            }
        }
        return updated;
    }

    /** Copies the form's visible option answers onto the stored row; everything else is untouched. */
    private static boolean applyOptionEdits(final org.paulsens.trip.model.Trip trip, final Registration stored,
            final Registration draftReg) {
        boolean changed = false;
        for (final org.paulsens.trip.model.RegistrationOption opt : trip.getRegOptions()) {
            if (CheckoutCommands.isPaidQuestion(trip, opt)) {
                continue;   // what they paid for; staff change it on the admin pages
            }
            final String key = opt.getKey();
            final String value = draftReg.getOptions().get(key);
            if (!java.util.Objects.equals(value, stored.getOptions().get(key))) {
                if (value == null) {
                    stored.getOptions().remove(key);
                } else {
                    stored.getOptions().put(key, value);
                }
                changed = true;
            }
        }
        return changed;
    }

    /** Session key prefix for {@link #loadDraft}: one draft per trip. */
    public static final String DRAFT_KEY_PREFIX = "regDraft:";

    /** {@link #loadDraft} for the single-traveler page: the same drafting, a party of one. */
    public org.paulsens.trip.model.RegistrationDraft loadSingleDraft(final org.paulsens.trip.model.Trip trip,
            final Person person) {
        return loadDraft(trip, person == null ? List.of() : List.of(person));
    }

    /**
     * Loads (or starts) the SESSION-held draft of this trip's registration form and reconciles it with the
     * store. A member whose saved registration is still NOT_REGISTERED keeps their drafted answers, selection,
     * and digest choice from the prior visit; anyone the store says has moved on gets the stored row -- a
     * draft must never resurrect or overwrite real state. Members with no draft entry (the whole point: they
     * were just added on the add-a-family-member detour) get defaults: selected only when they are the caller,
     * daily digest ON. Draft entries for people outside {@code members} are carried, not dropped, so a
     * single-traveler visit (an {@code ?id=} link) cannot wipe the rest of the family's typed answers.
     */
    public org.paulsens.trip.model.RegistrationDraft loadDraft(final org.paulsens.trip.model.Trip trip,
            final List<Person> members) {
        final org.paulsens.trip.model.RegistrationDraft draft = new org.paulsens.trip.model.RegistrationDraft();
        if (trip == null || members == null) {
            return draft;
        }
        final Object prior = org.paulsens.trip.util.ScopeUtil.getInstance()
                .getSessionMap(DRAFT_KEY_PREFIX + trip.getId());
        final org.paulsens.trip.model.RegistrationDraft old =
                (prior instanceof org.paulsens.trip.model.RegistrationDraft d) ? d : null;
        final Caller caller = callerSource.get();
        final ChatCommands chat = new ChatCommands();
        for (final Person member : members) {
            if (member == null || member.getId() == null) {
                continue;
            }
            final String key = member.getId().getValue();
            // The page asks the digest question only of a member with an address of their own: anyone else holds
            // no answer at all, never a default nobody saw, or approval would store it as their choice and mail
            // their family managers a daily summary none of them ticked (ChatNotifyPref.digestChosen).
            final boolean asked = org.paulsens.trip.util.EmailAddresses.isValid(member.getEmail());
            final Registration fresh = getRegistration(trip.getId(), member.getId());
            final Registration oldReg = (old == null) ? null : old.getRegs().get(key);
            if (oldReg != null && fresh != null && oldReg.getStatus() == fresh.getStatus()) {
                // Same status in the draft and the store: keep the drafted answers (typed options,
                // selection, digest) -- this is what lets a detour, or an in-progress EDIT of an
                // already-registered row, survive navigation. On ANY status change the store wins
                // outright: a draft must never resurrect or overwrite a registration that moved on.
                draft.getRegs().put(key, oldReg);
                draft.getSel().put(key, Boolean.TRUE.equals(old.getSel().get(key)));
                if (asked && old.getDigest().containsKey(key)) {
                    draft.getDigest().put(key, Boolean.TRUE.equals(old.getDigest().get(key)));
                }
                draft.carryCheckoutFrom(old, key);
            } else {
                draft.getRegs().put(key, fresh);
                draft.getSel().put(key, caller.isAuthenticated() && member.getId().equals(caller.personId()));
                if (asked) {
                    draft.getDigest().put(key, chat.digestChoiceOrDefault(fresh));
                }
            }
        }
        if (old != null) {
            for (final java.util.Map.Entry<String, Registration> entry : old.getRegs().entrySet()) {
                if (!draft.getRegs().containsKey(entry.getKey()) && stillDraftable(entry.getValue())) {
                    draft.getRegs().put(entry.getKey(), entry.getValue());
                    draft.getSel().put(entry.getKey(), Boolean.TRUE.equals(old.getSel().get(entry.getKey())));
                    if (old.getDigest().containsKey(entry.getKey())) {
                        draft.getDigest().put(entry.getKey(),
                                Boolean.TRUE.equals(old.getDigest().get(entry.getKey())));
                    }
                    draft.carryCheckoutFrom(old, entry.getKey());
                }
            }
        }
        final jakarta.faces.context.FacesContext ctx = jakarta.faces.context.FacesContext.getCurrentInstance();
        if (ctx != null) {
            ctx.getExternalContext().getSessionMap().put(DRAFT_KEY_PREFIX + trip.getId(), draft);
        }
        return draft;
    }

    private static boolean stillDraftable(final Registration reg) {
        return reg != null && reg.getStatus() == Registration.Status.NOT_REGISTERED;
    }

    /** Whether any page-held registration is still NOT_REGISTERED -- arms the continue-reminder banner. */
    public boolean anyUnregistered(final java.util.Map<String, Registration> regs) {
        if (regs != null) {
            for (final Registration reg : regs.values()) {
                if (reg != null && reg.getStatus() == Registration.Status.NOT_REGISTERED) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Plain-text summary of a party submit, for the ONE internal notification email, in its reader's language. */
    String partySummary(final List<Person> travelers, final org.paulsens.trip.model.Trip trip, final Locale locale) {
        return Text.forLocale(locale, "mail.reg.notify.summary", trip == null ? "?" : trip.getTitle()) + '\n'
                + travelerLines(travelers);
    }

    /**
     * The office's "New Registration" note: the trip organization's words when it reworded it
     * ({@code docs/content-templates.md}, "Notices and chat mail"), else the built-in ones.
     */
    EditableMail.Words newRegistrationNotice(final List<Person> travelers, final org.paulsens.trip.model.Trip trip,
            final Locale locale) {
        final java.util.Map<String, Object> values = java.util.Map.of("tripTitle",
                trip.getTitle() == null ? "?" : trip.getTitle(), "travelerLines", travelerLines(travelers));
        return EditableMail.of(NoticeStarters.NEW_REGISTRATION_NOTICE_ID, trip.getOrgId(), locale, values,
                () -> new EditableMail.Words(Text.forLocale(locale, "mail.reg.notify.subject", trip.getTitle()),
                        partySummary(travelers, trip, locale)));
    }

    /** One line per traveler, as the office notice has always listed them. */
    private static String travelerLines(final List<Person> travelers) {
        final StringBuilder text = new StringBuilder();
        for (final Person traveler : travelers) {
            text.append(" - ").append(AuditCommands.describe(traveler)).append('\n');
        }
        return text.toString();
    }

    /**
     * Tokens for the registration-received MAIL template: one email to the submitting owner, written in
     * {@code locale} ({@code MailCommands.writtenLocale}: the owner's language when that version exists, else
     * English, so the link never reads in another language than the email around it). {@code tripLinkLabel} is the
     * link's words, for the kind of trip: the template holds the link and the code its words, so one stored
     * template serves a trip and a conference.
     */
    public java.util.Map<String, Object> receivedMailValues(final org.paulsens.trip.model.Trip trip,
            final List<Person> travelers, final Locale locale) {
        final StringBuilder block = new StringBuilder("<ul>");
        for (final Person traveler : travelers) {
            block.append("<li>").append(org.paulsens.trip.chat.MailTemplates.escape(PersonNames.display(traveler)))
                    .append("</li>");
        }
        block.append("</ul>");
        return java.util.Map.of(
                "tripTitle", trip.getTitle() == null ? "" : trip.getTitle(),
                "tripUrl", regBaseUrl(trip) + "/trip/tripDetails.jsf?trip=" + trip.getId(),
                "tripLinkLabel", Text.forKindIn(locale, trip.getKind(), "mail.reg.received.linkLabel"),
                "travelersBlock", new org.paulsens.trip.chat.MailTemplates.Raw(block.toString()));
    }

    /** Tokens for the registration-approved MAIL template, without a ticket. */
    public java.util.Map<String, Object> approvedMailValues(final org.paulsens.trip.model.Trip trip,
            final Person person) {
        return approvedMailValues(trip, person, null);
    }

    /**
     * Tokens for the registration-approved MAIL template. {@code ticketBlock} links the approved row's ticket
     * (docs/checkin.md); it is empty on a trip that is not a conference, so a pilgrim's approval reads as before.
     */
    public java.util.Map<String, Object> approvedMailValues(final org.paulsens.trip.model.Trip trip,
            final Person person, final Registration approved) {
        final String code = approved == null || !trip.isConference() ? null : approved.getTicketCode();
        final ConfigCommands config = new ConfigCommands();
        final String url = org.paulsens.trip.site.SiteUrls.ticketUrl(trip, code, config);
        // The approval mail's reader: the person, or for a child without a mailbox the managers it goes to.
        final Locale locale = ReaderLanguage.of(person, trip);
        // The QR image under the link (PaymentMailer.qrImage, the checkout confirmation's shape): mail clients
        // render no inline SVG, so the email embeds the PNG the ticket-qr servlet serves for this code.
        final String ticket = url.isEmpty() ? "" : "<p>" + org.paulsens.trip.chat.MailTemplates.html(locale,
                "mail.reg.approved.ticketLine", url, org.paulsens.trip.security.TicketCodes.grouped(code)).html()
                + "<br/>" + org.paulsens.trip.pay.PaymentMailer.qrImage(
                        org.paulsens.trip.site.SiteUrls.ticketQrUrl(trip, code, config), locale) + "</p>";
        return java.util.Map.of(
                "ticketBlock", new org.paulsens.trip.chat.MailTemplates.Raw(ticket),
                "tripTitle", trip.getTitle() == null ? "" : trip.getTitle(),
                "firstName", person.getPreferredName() == null ? "" : person.getPreferredName(),
                "itineraryUrl", regBaseUrl(trip) + "/trip/itinerary.jsf?trip=" + trip.getId()
                        + "&id=" + person.getId().getValue(),
                // In the language the email is WRITTEN in, which is English when the reader's version is not
                // installed: a Spanish link in an organization's English-only copy would be the one foreign line.
                "itineraryLinkLabel", Text.forKindIn(approvalWrittenIn(trip, locale), trip.getKind(),
                        "mail.reg.approved.linkLabel"),
                "profileUrl", regBaseUrl(trip) + "/account/person.jsf?id=" + person.getId().getValue());
    }

    /**
     * The language the approval email about {@code person} is sent in (the person's, also when their family's
     * managers are the ones mailed): the page's preview asks for the same version the send picks.
     */
    public Locale approvalLanguage(final org.paulsens.trip.model.Trip trip, final Person person) {
        return ReaderLanguage.of(person, trip);
    }

    /**
     * The approval email's subject as it would be sent about {@code person}, for the page's preview: the version
     * and the values the send uses, so a Spanish reader's preview is the Spanish email.
     */
    public String approvalPreviewSubject(final org.paulsens.trip.model.Trip trip, final Person person) {
        return mailSource.get().renderManagedSubjectForOrg(
                org.paulsens.trip.content.StarterTemplates.REGISTRATION_APPROVED_ID,
                trip.getOrgId() == null ? "" : trip.getOrgId(), approvalLanguage(trip, person),
                approvedMailValues(trip, person));
    }

    /** The body half of {@link #approvalPreviewSubject}, cleaned as every previewed mail body is. */
    public String approvalPreviewBody(final org.paulsens.trip.model.Trip trip, final Person person) {
        return mailSource.get().renderManagedBodyForOrg(
                org.paulsens.trip.content.StarterTemplates.REGISTRATION_APPROVED_ID,
                trip.getOrgId() == null ? "" : trip.getOrgId(), approvalLanguage(trip, person),
                approvedMailValues(trip, person));
    }

    private Locale approvalWrittenIn(final org.paulsens.trip.model.Trip trip, final Locale reader) {
        return mailSource.get().writtenLocale(org.paulsens.trip.content.StarterTemplates.REGISTRATION_APPROVED_ID,
                trip.getOrgId(), reader);
    }

    /**
     * Where the approval email goes: the approved person when they have a usable address, else ALL of their
     * family's managers with usable addresses (comma-joined, ready for {@code MailCommands.send}), else
     * nobody -- and "nobody" must never block the approval itself.
     *
     * <p>This replaced the registered-by fallback (2026-08-12): the family row, not the registration stamp,
     * is the source of truth for who answers for a traveler without a mailbox, and every mailable manager is
     * included rather than guessing which one reads mail.
     */
    public String approvalRecipients(final Person person) {
        if (person != null && org.paulsens.trip.util.EmailAddresses.isValid(person.getEmail())) {
            return person.getEmail();
        }
        final List<Person> managers = mailableManagers(person);
        if (managers.isEmpty()) {
            return null;
        }
        return managers.stream().map(Person::getEmail).collect(java.util.stream.Collectors.joining(","));
    }

    /**
     * Who is told about this person's approval by PUSH: the person themselves plus every manager of their
     * family (a manager's phone is how a child's approval reaches a household), deduplicated. Unlike
     * {@link #approvalRecipients} this needs no email address -- a device is the reachability test, and the
     * sender applies it.
     */
    public List<Person.Id> approvalRecipientIds(final Person person) {
        if (person == null || person.getId() == null) {
            return List.of();
        }
        final List<Person.Id> ids = new java.util.ArrayList<>();
        ids.add(person.getId());
        for (final Person manager : PersonCommands.getPersonCommands().managersOf(person)) {
            if (manager.getId() != null && !ids.contains(manager.getId())) {
                ids.add(manager.getId());
            }
        }
        return ids;
    }

    /** Whether approving this person can send an email at all -- drives the dialog checkbox's enablement. */
    public boolean canEmailApproval(final Person person) {
        return approvalRecipients(person) != null;
    }

    /**
     * The text beside the approval dialog's send-email checkbox. Three shapes, one per recipient outcome:
     * the person's own address, the family managers standing in for them, or a statement that no email can
     * go out (the disabled-checkbox case). Built here rather than in EL so the browser test, the unit test,
     * and the page render the exact same words.
     */
    public String approvalEmailLabel(final Person person) {
        if (person == null) {
            return "";
        }
        final String name = PersonNames.display(person);
        if (org.paulsens.trip.util.EmailAddresses.isValid(person.getEmail())) {
            return Text.get("feedback.registrationCommands.approvalEmailTo", name, person.getEmail());
        }
        final List<Person> managers = mailableManagers(person);
        if (managers.isEmpty()) {
            return Text.get("feedback.registrationCommands.approvalEmailNone", name);
        }
        final String managerList = managers.stream()
                .map(this::nameAndAddress)
                .collect(java.util.stream.Collectors.joining(", "));
        return Text.get("feedback.registrationCommands.approvalEmailToManagers", name, managerList, managers.size());
    }

    private String nameAndAddress(final Person manager) {
        return PersonNames.display(manager) + " (" + manager.getEmail() + ")";
    }

    /** One source with the display fallback ({@code PersonCommands.contactEmail}) -- they must not drift. */
    private List<Person> mailableManagers(final Person person) {
        return PersonCommands.getPersonCommands().mailableManagers(person);
    }

    /** "Registered by" label for the admin table: the submitting owner's name, or empty pre-family rows. */
    public String registeredByLabel(final Registration reg) {
        final String ownerId = (reg == null) ? null : reg.getRegisteredBy();
        if (ownerId == null || ownerId.equals(reg.getUserId().getValue())) {
            return "";
        }
        return PersonCommands.getPersonCommands().getPerson(Person.Id.from(ownerId)).getPreferredName();
    }

    /** The trip's org's own site when it has one, else the site-wide setting -- never the session's host. */
    private String regBaseUrl(final org.paulsens.trip.model.Trip trip) {
        return org.paulsens.trip.site.SiteUrls.baseUrlForTrip(trip,
                org.paulsens.trip.config.KnownSettings.REG_MAIL_BASE_URL, new ConfigCommands());
    }

    /**
     * Whether the signed-in user may register (or edit answers for) this traveler on the party view: self,
     * a managed user, or a site admin. The page's checkbox gating and the write path share this method so
     * the UI can never enable what the save refuses.
     */
    public boolean canRegister(final Person traveler) {
        return traveler != null && canRegisterFor(currentPerson(), traveler.getId());
    }

    /**
     * Whether a trip's registration staff may file a registration for this person at all: someone already on
     * the trip (its roster, or a registration that is not Not Registered) or one of the trip's organization's
     * people. A site admin is unbounded. The role is the caller's to check; this is only the REACH, the same
     * bound the roster editor and the trip-role picker apply.
     *
     * <p>Without it "on the trip" was the staff's to assert: registering a stranger made them a traveler, and
     * a traveler's profile and ledger open to the trip's staff (the 2026-11-12 review of the audit fixes).
     */
    public boolean withinStaffReach(final org.paulsens.trip.model.Trip trip, final Person.Id personId) {
        if (trip == null || personId == null) {
            return false;
        }
        return callerSource.get().isSiteAdmin()
                || TripCommands.isOnTrip(trip, personId)
                || orgSource.get().isMember(trip.getOrgId(), personId);
    }

    private boolean canRegisterFor(final Person me, final Person.Id travelerId) {
        if (me == null || travelerId == null) {
            return false;
        }
        return PersonCommands.getPersonCommands().canAccessUserId(me, travelerId)
                || callerSource.get().isSiteAdmin();
    }

    private Person currentPerson() {
        return callerSource.get().person(Cached.NO);
    }

    public List<Registration> getRegistrations(final String tripId) {
        try {
            return DAO.getInstance().getRegistrations(tripId, Cached.NO);
        } catch (final RuntimeException ex) {
            log.error("Failed to get registrations for trip '" + tripId + "'!", ex);
            return Collections.emptyList();
        }
    }

    /**
     * The scalar row model the admin trip-registrations table keeps in the VIEW. PrimeFaces sorts the
     * value list IN PLACE and row buttons decode by row position against that same list, so the list
     * must live across postbacks in the exact order the admin last saw -- but the session-scope policy
     * bans domain objects from view/session scope (viewScope rides into the serialized session, where
     * the next change to Registration's shape would invalidate every live session). Strings and a date
     * only; the real {@link Registration} and Person resolve per request from {@link #getUserId()}.
     * Plain mutable POJO with a no-arg constructor on purpose: Kryo session serialization restores
     * fields directly and runs no constructor (see BadgeImage for the precedent).
     *
     * <p>The check-in page's rows ({@code CheckinCommands.lookup}, {@code docs/checkin.md}) are the same row with
     * three more scalars: the display name, the registration type and the check-in stamp. Added fields only, so a
     * session written before them reads them as null under the pinned UID. Never the ticket code: that is a
     * bearer secret, and a row may sit in the session.
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RegRow implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private String userId;
        private LocalDateTime created;
        private String status;
        private String party;
        private String name;
        private String registrationType;
        private LocalDateTime checkedInAt;

        /** The registrations table's row: no check-in columns. */
        public RegRow(final String userId, final LocalDateTime created, final String status, final String party) {
            this(userId, created, status, party, null, null, null);
        }

        /**
         * The status as people read it. {@link #getStatus()} stays the stored English description because the
         * status menu submits it and the pages and the API compare it.
         */
        public String getStatusLabel() {
            return labelOf(status);
        }
    }

    /** {@link #labelOf} for a page: the status menu's labels and the status dialog's question. */
    public String statusLabel(final String description) {
        return labelOf(description);
    }

    /**
     * A status description ("Pending", the stored and submitted value) as people read it, in the language of the
     * request; text that names no status is shown as it is.
     */
    public static String labelOf(final String description) {
        final Registration.Status status = description == null ? null
                : Registration.Status.fromDescription(description);
        return status == null ? (description == null ? "" : description) : status.getLabel();
    }

    /** The view-held rows for the admin registrations table -- scalars only, see {@link RegRow}. */
    public List<RegRow> rowsForTrip(final String tripId) {
        final List<RegRow> rows = new ArrayList<>();
        for (final Registration reg : getRegistrations(tripId)) {
            rows.add(new RegRow(reg.getUserId().getValue(), reg.getCreated(),
                    reg.getStatus().getDescription(), reg.getParty()));
        }
        return rows;
    }

    /**
     * The statuses the admin table's status menu offers for a row currently showing {@code current} --
     * the current status first (so the menu renders it selected), then every state it may move to.
     * Direct Not Registered -> Confirmed is deliberately absent: approval must pass through Pending so
     * the canJoin check and the approval email always ride the same transition.
     */
    public List<String> allowedStatuses(final String current) {
        final Registration.Status status =
                (current == null) ? null : Registration.Status.fromDescription(current);
        if (status == null) {
            return List.of(current == null ? "" : current);
        }
        return switch (status) {
            case PENDING -> List.of(Registration.Status.PENDING.getDescription(),
                    Registration.Status.CONFIRMED.getDescription(),
                    Registration.Status.NOT_REGISTERED.getDescription());
            case CONFIRMED -> List.of(Registration.Status.CONFIRMED.getDescription(),
                    Registration.Status.PENDING.getDescription(),
                    Registration.Status.NOT_REGISTERED.getDescription());
            case NOT_REGISTERED -> List.of(Registration.Status.NOT_REGISTERED.getDescription(),
                    Registration.Status.PENDING.getDescription());
        };
    }

    /**
     * Applies one admin status change from the trip-registrations page, re-reading the stored row FRESH
     * (the row the admin clicked may have been approved or removed from another tab) and running the same
     * checks the old per-status buttons ran: {@code canJoin} gates every approval, roster membership
     * follows CONFIRMED (added on approve, removed on leaving it), the digest answer becomes a chat
     * preference at approval, every change is audited, and a cancellation sends the internal notice.
     * The registrant-facing approval email is sent only when the admin left the dialog's box checked.
     *
     * @return true when the store changed; false for a no-op (the row already moved on), a disallowed
     *         transition, or a refused approval -- each with its faces message where the admin needs one.
     */
    public boolean applyStatusChange(final String tripId, final Person.Id userId, final String newStatus,
            final boolean sendApprovalEmail) {
        final Registration current = getRegistration(tripId, userId);
        final Registration.Status to = Registration.Status.fromDescription(newStatus);
        if (current == null || to == null || current.getStatus() == to) {
            return false;   // the row already moved on (or a bad status name): nothing to do
        }
        if (!allowedStatuses(current.getStatus().getDescription()).contains(newStatus)) {
            PageFeedback.warn(Text.get("feedback.registrationCommands.cannotChangeStatus",
                    current.getStatus().getLabel(), labelOf(newStatus)));
            return false;
        }
        final org.paulsens.trip.model.Trip trip = current.getStatus() != Registration.Status.NOT_REGISTERED ? null
                : DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
        if (current.getStatus() == Registration.Status.NOT_REGISTERED && !withinStaffReach(trip, userId)) {
            // A crafted row id must not turn a stranger into a traveler (withinStaffReach).
            PageFeedback.warn(Text.forKind(trip == null ? null : trip.getKind(),
                    "feedback.registrationCommands.outOfReach"));
            return false;
        }
        return switch (to) {
            case CONFIRMED -> approvePending(current, sendApprovalEmail);
            case PENDING -> returnToPending(current);
            case NOT_REGISTERED -> cancelRegistration(current);
        };
    }

    /** Pending -> Confirmed: the old Approve button's flow, checks and side effects unchanged. */
    private boolean approvePending(final Registration reg, final boolean sendApprovalEmail) {
        final TripCommands trips = tripSource.get();
        final org.paulsens.trip.model.Trip trip = trips.getTripForEdit(reg.getTripId());
        if (!trip.canJoin(reg.getUserId())) {
            PageFeedback.warn(Text.get("feedback.registrationCommands.lacksPermission", reg.getUserId().getValue()));
            return false;
        }
        // On a roster means a member of the trip's organization (owner, 2026-12-01; TripDAO refuses anyone else):
        // the same join filing the registration made, made again here, since an admin may confirm a row nobody
        // filed through the join page, or one filed before the trip moved to its organization.
        if (!orgSource.get().joinOnRegistration(trip, reg.getUserId())) {
            PageFeedback.warn(Text.forKind(trip.getKind(), "feedback.registrationCommands.notMadeMember"));
            return false;
        }
        final Registration confirmed = withTicket(reg.withStatus(Registration.Status.CONFIRMED));
        trip.getPeople().add(reg.getUserId());
        if (!saveRegistration(confirmed)) {
            return false;
        }
        if (!trips.saveTrip(trip)) {
            log.error("Registration of {} on trip {} was approved, but the trip's roster was not saved",
                    reg.getUserId().getValue(), trip.getId());
        }
        final Person person = afterConfirmed(trip, confirmed);
        // The email goes to the person, or to their family's mailable managers, and a missing
        // template/address never blocks the approval itself.
        if (sendApprovalEmail && canEmailApproval(person)) {
            final MailAddressCommands addresses = mailAddrSource.get();
            // The TRIP's organization picks the copy: an org that customized its approval email sends its
            // own wording whichever site the admin happens to be approving from.
            // The traveler's language picks the version, also when their family's managers are the ones mailed.
            mailSource.get().sendManagedTemplateForOrg(
                    org.paulsens.trip.content.StarterTemplates.REGISTRATION_APPROVED_ID, trip.getOrgId(),
                    org.paulsens.trip.i18n.ReaderLanguage.of(person, trip),
                    approvedMailValues(trip, person, confirmed), approvalRecipients(person),
                    addresses.tripFromFor(org.paulsens.trip.config.KnownSettings.REG_MAIL_FROM.getName(), trip),
                    addresses.replyToFor(
                            org.paulsens.trip.config.KnownSettings.REG_MAIL_REPLY_TO.getName(), trip),
                    null, org.paulsens.trip.audit.AuditActor.current());
        }
        return true;
    }

    /**
     * What becoming CONFIRMED does beyond the row and the roster, shared by the admin's Approve and a paid priced
     * checkout (docs/checkout.md): the parked chat digest answer becomes a real preference, the approval is
     * audited, and the person and their family managers get a push. {@code trip} is the caller's own copy with
     * the roster already updated (a re-read can still see the old one while the cache invalidation is in
     * flight). Answers the person, for the caller's mail.
     */
    public Person afterConfirmed(final org.paulsens.trip.model.Trip trip, final Registration confirmed) {
        new ChatCommands().applyRegistrationDigestChoice(trip, confirmed);
        final Person person = PersonCommands.getPersonCommands().getPerson(confirmed.getUserId());
        auditSource.get().registrationApproved(person, trip);
        // Off-thread, never blocking; a phone needs no address, so the family managers hear too.
        org.paulsens.trip.push.PushNotifications.getInstance()
                .registrationApproved(person, trip, approvalRecipientIds(person));
        // The trip's own "when a registration is approved" messages (docs/reminders.md). Off-thread, never thrown.
        org.paulsens.trip.reminder.TripTriggers.fire(org.paulsens.trip.model.TripReminder.Action.APPROVED, trip,
                List.of(person));
        return person;
    }

    /** Confirmed -> Pending (un-approve, leaving the roster) or Not Registered -> Pending (revive). */
    private boolean returnToPending(final Registration reg) {
        final TripCommands trips = tripSource.get();
        final org.paulsens.trip.model.Trip trip = trips.getTripForEdit(reg.getTripId());
        if (reg.getStatus() == Registration.Status.CONFIRMED && trip.getPeople().remove(reg.getUserId())
                && !trips.saveTrip(trip)) {
            log.error("{} returned to Pending on trip {}, but the trip's roster was not saved",
                    reg.getUserId().getValue(), trip.getId());
        }
        if (!saveRegistration(reg.withStatus(Registration.Status.PENDING))) {
            return false;
        }
        final Person person = PersonCommands.getPersonCommands().getPerson(reg.getUserId());
        auditSource.get().registrationStatusChanged(person, trip, reg.getStatus().getDescription(),
                Registration.Status.PENDING.getDescription());
        return true;
    }

    /**
     * Pending/Confirmed -> Not Registered: the old Remove button's flow, now reachable from Pending too.
     * The roster only changes when leaving CONFIRMED -- a Pending row was never on it, and a hand-managed
     * roster entry must not be cascaded away by cancelling a mere filing.
     */
    private boolean cancelRegistration(final Registration reg) {
        final TripCommands trips = tripSource.get();
        final org.paulsens.trip.model.Trip trip = trips.getTripForEdit(reg.getTripId());
        if (reg.getStatus() == Registration.Status.CONFIRMED && trip.getPeople().remove(reg.getUserId())
                && !trips.saveTrip(trip)) {
            log.error("{} was taken off trip {} (Not Registered), but the trip's roster was not saved",
                    reg.getUserId().getValue(), trip.getId());
        }
        if (!saveRegistration(reg.withStatus(Registration.Status.NOT_REGISTERED))) {
            return false;
        }
        final Person person = PersonCommands.getPersonCommands().getPerson(reg.getUserId());
        auditSource.get().registrationRemoved(person, trip);
        final MailAddressCommands addresses = mailAddrSource.get();
        // Internal notice only (there is no registrant-facing removal template, by decision 2026-08-30):
        // addresses resolve through the Email addresses settings section (org/site/custom). The body says what
        // the audit line says, in the office's language; the audit line itself stays English.
        final String office = addresses.recipientFor(
                org.paulsens.trip.config.KnownSettings.REG_NOTIFY_EMAIL.getName(), trip);
        final Locale locale = ReaderLanguage.ofStaffAddress(office, trip);
        final EditableMail.Words notice = removedNotice(person, trip, locale);
        mailSource.get().send(
                addresses.tripFromFor(org.paulsens.trip.config.KnownSettings.REG_NOTIFY_FROM.getName(), trip), office,
                null, null, notice.subject(), notice.body(), org.paulsens.trip.audit.AuditActor.current());
        return true;
    }

    /** The office's "Registration Canceled" note: the organization's words when it reworded it, else built in. */
    static EditableMail.Words removedNotice(final Person person, final org.paulsens.trip.model.Trip trip,
            final Locale locale) {
        final String title = trip.getTitle() == null ? Text.forLocale(locale, "common.unknownTrip") : trip.getTitle();
        final java.util.Map<String, Object> values = java.util.Map.of("travelerName", AuditCommands.describe(person),
                "tripTitle", title);
        return EditableMail.of(NoticeStarters.REGISTRATION_REMOVED_NOTICE_ID, trip.getOrgId(), locale, values,
                () -> builtInRemovedNotice(person, trip, title, locale));
    }

    /**
     * The note's own words, sent where no stored wording is written for the reader. They follow the trip's kind
     * ({@code docs/i18n.md}, "A trip's kind"); a stored wording is the organization's and says what it says.
     */
    static EditableMail.Words builtInRemovedNotice(final Person person, final org.paulsens.trip.model.Trip trip,
            final String title, final Locale locale) {
        return new EditableMail.Words(Text.forLocale(locale, "mail.reg.cancelled.subject", trip.getTitle()),
                Text.forKindIn(locale, trip.getKind(), "mail.reg.cancelled.body", AuditCommands.describe(person),
                        title));
    }

    /**
     * One row's registration out of the request's SINGLE {@link #getRegistrations} read -- registrations
     * are deliberately uncached, so per-row lookups must not each go back to the store. Null when the
     * row's user no longer has a registration (deleted between render and this request).
     */
    public Registration rowRegistration(final List<Registration> regs, final String userId) {
        if (regs == null || userId == null) {
            return null;
        }
        for (final Registration reg : regs) {
            if (userId.equals(reg.getUserId().getValue())) {
                return reg;
            }
        }
        return null;
    }

    /** Row-model variant of {@link #registeredByLabel(Registration)} for the converted admin table. */
    public String registeredByLabel(final List<Registration> regs, final String userId) {
        return registeredByLabel(rowRegistration(regs, userId));
    }

    /** One option's submitted value for a row, or null when unanswered (drives the rendered flags). */
    public String regOptionValue(final List<Registration> regs, final String userId, final Object optId) {
        final Registration reg = rowRegistration(regs, userId);
        return (reg == null || optId == null) ? null : reg.getOptions().get(String.valueOf(optId));
    }

    /** {@link #answerText} for the row registration of {@code userId}: the admin table's Options column. */
    public String regAnswerText(final List<Registration> regs, final String userId, final RegistrationOption opt) {
        return answerText(rowRegistration(regs, userId), opt);
    }

    /**
     * How one registration's answer to one question reads to a person: choice LABELS for a pick-one or pick-any
     * question (the stored answer is choice ids), the text otherwise; null when unanswered. Every page that shows
     * answers goes through this so none prints a choice id.
     */
    public String answerText(final Registration registration, final RegistrationOption opt) {
        if (registration == null || opt == null) {
            return null;
        }
        return opt.displayOf(registration.getOptions().get(opt.getKey()));
    }

    public int getNumPending(final String tripId) {
        int result = 0;
        for (final Registration reg : getRegistrations(tripId)) {
            if (reg.getStatus() == Registration.Status.PENDING) {
                result++;
            }
        }
        return result;
    }

    /**
     * Whether the viewer has any registration on this trip, pending or confirmed: the LINK rule the Trips menu
     * ({@code TripCommands.publicTripUrl}) and the trip cards both follow, so one visitor's card and menu entry
     * always go to the same place. What a card SAYS (Pending or Registered) is {@code TripCardCommands.stateOf}.
     */
    public boolean isChipRegistered(final String tripId, final Person.Id userId) {
        if (userId == null || tripId == null) {
            return false;
        }
        return statusOf(getRegistration(tripId, userId)) != Registration.Status.NOT_REGISTERED;
    }

    /**
     * A looked-up registration's status, NOT_REGISTERED for none or a row with no status: the one fold every
     * reader of "the viewer's standing on a trip" uses ({@link #isChipRegistered}, the trip cards).
     */
    public static Registration.Status statusOf(final Registration registration) {
        return registration == null || registration.getStatus() == null ? Registration.Status.NOT_REGISTERED
                : registration.getStatus();
    }

    public Registration getRegistration(final String tripId, final Person.Id userId) {
        if (tripId == null) {
            log.error("getRegistration() called with null tripId");
            return null;
        }
        if (userId == null) {
            log.error("getRegistration() called with null userId");
            return null;
        }
        try {
            return DAO.getInstance().getRegistration(tripId, userId, Cached.NO)
                    .orElse(createRegistration(tripId, userId));
        } catch (final RuntimeException ex) {
            log.error("Failed to get registration for user '" + userId.getValue()
                    + "' on trip '" + tripId + "'!", ex);
            return createRegistration(tripId, userId);
        }
    }

    /**
     * One person's room on a trip, as the pages have always read it ({@code #{reg.getRoomPDV(...).content}},
     * pasted into itinerary notes for years). Since the lodging feature (2026-09) the answer comes from an
     * ACTIVE {@code Reservation} with a room FIRST ({@code LodgingCommands.roomLabelFor}: "114", or
     * "114 / 201" across two stays), returned as a TRANSIENT value that is never stored; only when no
     * reservation names a room does the legacy free-text {@code person_data} row answer. A miss on both is
     * a transient empty value -- a mere page READ no longer creates rows (the trip-delete sweep used to have
     * to hunt for rows nobody predicted). {@link #saveRoom} still persists on write.
     */
    public PersonDataValue getRoomPDV(final String tripId, final Person.Id userId) {
        if (tripId == null) {
            log.error("getRoom() called with null tripId");
            return null;
        }
        if (userId == null) {
            log.error("getRoom() called with null userId");
            return null;
        }
        final String reserved = reservedRoomLabel(tripId, userId);
        if (reserved != null) {
            return transientRoom(tripId, userId, reserved);
        }
        final PersonDataValue pdv = PersonDataValueCommands.getPersonDataValue(userId, getTripRoomDataId(tripId));
        return (pdv == null) ? transientRoom(tripId, userId, "") : pdv;
    }

    /**
     * {@link #getRoomPDV}'s answer as text, never null: "" when there is none. The ONE conversion, shared by the
     * mail merge's {@code {{room}}} and the note repair ({@code migrate/NoteElFlatten}), so both say exactly what
     * the itinerary showed.
     */
    public String roomLabel(final String tripId, final Person.Id userId) {
        final PersonDataValue room = getRoomPDV(tripId, userId);
        return (room == null || room.getContent() == null) ? "" : room.getContent().toString();
    }

    private String reservedRoomLabel(final String tripId, final Person.Id userId) {
        try {
            return lodgingSource.get().roomLabelFor(tripId, userId);
        } catch (final RuntimeException ex) {
            log.error("Unable to read lodging reservations for {} on {}", userId, tripId, ex);
            return null;
        }
    }

    private PersonDataValue transientRoom(final String tripId, final Person.Id userId, final String label) {
        final PersonDataValue pdv = PersonDataValueCommands.createPersonDataValue(userId, getTripRoomDataId(tripId),
                ROOM);
        pdv.setContent(label);
        return pdv;
    }

    /**
     * Stores one person's room for a trip.
     *
     * <p>The room value is passed in rather than read back out of a previously-returned object, and that is the
     * whole point of the signature. The page used to bind an input straight to
     * {@code getRoomPDV(...).content} and then call a no-value {@code saveRoom}, which looked up the record
     * <em>again</em> and saved that. Two lookups return two objects: since the persistence redesign a read
     * deserializes a fresh one rather than handing back a shared instance, so the typed value was set on an
     * object nobody stored. The save reported success and the room reverted on reload.
     *
     * <p>The page comment at the time -- "must bind this way for the save button to work, needs to bind to the
     * real value" -- records exactly the assumption that stopped holding.
     */
    public boolean saveRoom(final String tripId, final Person.Id userId, final String room) {
        if (tripId == null || userId == null) {
            log.error("saveRoom() requires both a tripId and a userId");
            return false;
        }
        if (reservedRoomLabel(tripId, userId) != null) {
            PageFeedback.error(Text.get("feedback.registrationCommands.roomSetByReservation"));
            return false;
        }
        final PersonDataValue pdv = getRoomPDV(tripId, userId);
        if (pdv == null) {
            return false;
        }
        pdv.setContent((room == null) ? "" : room);
        return PersonDataValueCommands.savePersonDataValue(pdv);
    }

    private DataId getTripRoomDataId(final String tripId) {
        return tripRoomDataId(tripId);
    }

    /** The person-data key for one person's room on this trip -- shared with the trip delete sweep. */
    static DataId tripRoomDataId(final String tripId) {
        return DataId.from(ROOM + tripId);
    }
}
