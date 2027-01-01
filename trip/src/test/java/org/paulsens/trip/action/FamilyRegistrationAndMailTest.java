package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.mockito.ArgumentMatchers;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.TemplateKind;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.reminder.TriggerProbe;
import org.paulsens.trip.util.RandomData;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Phase-4 behaviors: the family party registration (ordinary rows + reserved keys), the approval-email
 * recipient ladder, and the runtime-editable MAIL template machinery.
 */
public class FamilyRegistrationAndMailTest {
    private DAO dao;

    @BeforeClass
    public void init() {
        dao = DAO.getInstance();
        // The same installer the admin button and the bootstrap script use; conditional, so re-runs no-op.
        new TemplateCommands().installStarterTemplates();
    }

    // ------------------------------------------------------------------ registerParty

    @Test
    public void someoneAlreadyOnTheRosterIsFiledConfirmedNotPending() throws IOException {
        final Person member = savedPerson("mem");
        final Person newcomer = savedPerson("new");
        final Trip trip = savedTrip();
        trip.getPeople().add(member.getId());
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));

        assertEquals(RegistrationCommands.initialStatus(trip, member.getId()), Registration.Status.CONFIRMED);
        assertEquals(RegistrationCommands.initialStatus(trip, newcomer.getId()), Registration.Status.PENDING);
        assertEquals(RegistrationCommands.initialStatus(null, member.getId()), Registration.Status.PENDING);

        final Map<String, Registration> regs = new HashMap<>();
        regs.put(member.getId().getValue(), new Registration(trip.getId(), member.getId()));
        final Map<String, Object> selected = Map.of(member.getId().getValue(), Boolean.TRUE);
        final RegistrationCommands.PartyOutcome outcome =
                regCommandsFor(member).registerPartyOutcome(trip, selected, regs, null);
        assertEquals(outcome.registered().size(), 1);
        assertTrue(outcome.refused().isEmpty(), "a roster member bypasses canJoin: " + outcome.refused());

        final Registration row = dao.getRegistration(trip.getId(), member.getId(), Cached.NO).orElseThrow();
        assertEquals(row.getStatus(), Registration.Status.CONFIRMED,
                "completing the form must not demote a member of the trip to Pending");
        assertEquals(row.getRegisteredBy(), member.getId().getValue());
        assertTrue(dao.getTrip(trip.getId(), Cached.NO).orElseThrow().getPeople().contains(member.getId()),
                "the roster is untouched");
    }

    /**
     * Only a given digest answer is parked on the filed row: an unanswered traveler (the app may omit it) parks
     * nothing, so approval writes no choice and a member with no address is never summarized to their managers on
     * a box nobody ticked.
     */
    @Test
    public void onlyAGivenDigestAnswerIsParked() throws IOException {
        final Person member = savedPerson("dig");
        final Person other = savedPerson("dig2");
        final Trip trip = savedTrip();
        trip.setChatEnabled(true);
        trip.getPeople().add(member.getId());
        trip.getPeople().add(other.getId());
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        // Each registers themself: one with no answer in the map, one with an answer.
        assertEquals(registerSelf(trip, member, Map.of()), 1);
        assertEquals(registerSelf(trip, other, Map.of(other.getId().getValue(), Boolean.TRUE)), 1);

        assertFalse(dao.getRegistration(trip.getId(), member.getId(), Cached.NO).orElseThrow().getOptions()
                .containsKey(ChatCommands.DIGEST_REG_OPTION), "no answer, nothing parked");
        assertEquals(dao.getRegistration(trip.getId(), other.getId(), Cached.NO).orElseThrow().getOptions()
                .get(ChatCommands.DIGEST_REG_OPTION), "true", "a given answer is parked");
    }

    /** Files {@code who}'s own registration with the given digest answers; the number registered. */
    private int registerSelf(final Trip trip, final Person who, final Map<String, Object> digests) {
        final String key = who.getId().getValue();
        final Map<String, Registration> regs = new HashMap<>();
        regs.put(key, new Registration(trip.getId(), who.getId()));
        return regCommandsFor(who).registerPartyOutcome(trip, Map.of(key, Boolean.TRUE), regs, digests)
                .registered().size();
    }

    @Test
    public void registerPartyWritesOrdinaryRowsWithThePartyStamps() throws IOException {
        final Person owner = savedPerson("own");
        final FamilyCommands family = familyFor(owner);
        final Person kid = family.createFamilyMember("Kid",
                "Party", LocalDate.of(2000, 1, 1), Person.Sex.Female, null, false);
        final Person other = family.createFamilyMember("Other",
                "Party", LocalDate.of(2000, 1, 1), Person.Sex.Female, null, false);
        assertNotNull(kid);
        assertNotNull(other);
        final Trip trip = savedTrip();

        final Map<String, Registration> regs = new HashMap<>();
        final Map<String, Object> selected = new HashMap<>();
        for (final Person traveler : List.of(owner, kid)) {
            regs.put(traveler.getId().getValue(), new Registration(trip.getId(), traveler.getId()));
            selected.put(traveler.getId().getValue(), Boolean.TRUE);
        }
        // A third family member with a form but NOT selected must be left alone.
        regs.put(other.getId().getValue(), new Registration(trip.getId(), other.getId()));
        selected.put(other.getId().getValue(), Boolean.FALSE);

        final List<Person> registered = regCommandsFor(owner).registerParty(trip, selected, regs);
        assertEquals(registered.size(), 2);

        final Registration kidRow = dao.getRegistration(trip.getId(), kid.getId(), Cached.NO).orElseThrow();
        final Registration ownerRow = dao.getRegistration(trip.getId(), owner.getId(), Cached.NO).orElseThrow();
        assertEquals(kidRow.getStatus(), Registration.Status.PENDING);
        assertEquals(kidRow.getRegisteredBy(), owner.getId().getValue());
        assertNotNull(kidRow.getParty());
        assertEquals(kidRow.getParty(), ownerRow.getParty(), "One shared party id per submit");
        assertTrue(dao.getRegistration(trip.getId(), other.getId(), Cached.NO).isEmpty()
                        || dao.getRegistration(trip.getId(), other.getId(), Cached.NO).orElseThrow().getStatus()
                                == Registration.Status.NOT_REGISTERED,
                "The unselected traveler is untouched");
    }

    @Test
    public void registerPartyRefusesStrangersAndRespectsCanJoin() throws IOException {
        final Person owner = savedPerson("own2");
        final FamilyCommands family = familyFor(owner);
        final Person kid = family.createFamilyMember("Kid2",
                "Party", LocalDate.of(2000, 1, 1), Person.Sex.Female, null, false);
        assertNotNull(kid);
        final Person stranger = savedPerson("str");
        final Trip trip = savedTrip();

        final Map<String, Registration> regs = new HashMap<>();
        final Map<String, Object> selected = new HashMap<>();
        regs.put(stranger.getId().getValue(), new Registration(trip.getId(), stranger.getId()));
        selected.put(stranger.getId().getValue(), Boolean.TRUE);
        assertTrue(regCommandsFor(owner).registerParty(trip, selected, regs).isEmpty(),
                "A traveler outside the caller's reach is refused");

        // A trip that already started cannot be joined.
        final Trip started = Trip.builder().id(UUID.randomUUID().toString()).title("Started")
                .startDate(LocalDateTime.now().minusDays(1)).endDate(LocalDateTime.now().plusDays(5))
                .build();
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(started)));
        final Map<String, Registration> regs2 = new HashMap<>();
        final Map<String, Object> selected2 = new HashMap<>();
        regs2.put(kid.getId().getValue(), new Registration(started.getId(), kid.getId()));
        selected2.put(kid.getId().getValue(), Boolean.TRUE);
        assertTrue(regCommandsFor(owner).registerParty(started, selected2, regs2).isEmpty());
    }

    @Test
    public void siteAdminsMayRegisterAnyoneAndTheUiGateAgrees() throws IOException {
        final Person admin = savedPerson("adm");
        final Person stranger = savedPerson("str2");
        final Trip trip = savedTrip();
        final RegistrationCommands asAdmin = new RegistrationCommands(() -> adminCallerFor(admin));

        assertTrue(asAdmin.canRegister(stranger), "the page's checkbox gate must match the write gate");
        final Map<String, Registration> regs = new HashMap<>();
        final Map<String, Object> selected = new HashMap<>();
        regs.put(stranger.getId().getValue(), new Registration(trip.getId(), stranger.getId()));
        selected.put(stranger.getId().getValue(), Boolean.TRUE);
        assertEquals(asAdmin.registerParty(trip, selected, regs).size(), 1,
                "a site admin registers someone outside their own managedUsers");

        final Person plain = savedPerson("pl");
        assertFalse(regCommandsFor(plain).canRegister(stranger), "plain users keep the old reach");
        assertTrue(regCommandsFor(plain).canRegister(plain), "self is always registrable");
        assertFalse(regCommandsFor(plain).canRegister(null));
    }

    // ------------------------------------------------------------------ recipients + mail values

    @Test
    public void approvalRecipientLadder() throws IOException {
        final RegistrationCommands reg = new RegistrationCommands();
        final Person withEmail = savedPerson("mail");
        assertEquals(reg.approvalRecipients(withEmail), withEmail.getEmail(),
                "A person with a usable address gets their own mail");
        assertTrue(reg.canEmailApproval(withEmail), "...so the dialog checkbox is enabled");

        // No address and no family: nobody reachable, no mail, no error -- and the registered-by stamp is
        // deliberately NOT consulted any more (the family row replaced it as the fallback authority).
        final Person noEmail = Person.builder().first("No").last("Email").build();
        assertTrue(dao.savePerson(noEmail));
        assertNull(reg.approvalRecipients(noEmail), "Nobody reachable: no mail, no error");
        assertFalse(reg.canEmailApproval(noEmail), "...so the dialog checkbox is disabled");

        // No address but a family: EVERY mailable manager receives it, comma-joined for send().
        final Person kid = familyWithTwoManagers();
        final String recipients = reg.approvalRecipients(kid);
        assertNotNull(recipients);
        final List<String> addresses = List.of(recipients.split(","));
        assertEquals(addresses.size(), 2, "Both mailable managers, nobody else: " + recipients);
        assertTrue(addresses.get(0).endsWith("@example.com") && addresses.get(1).endsWith("@example.com"));
        assertTrue(reg.canEmailApproval(kid));
    }

    @Test
    public void approvalEmailLabelStatesTheRecipientPerScenario() throws IOException {
        final RegistrationCommands reg = new RegistrationCommands();
        assertEquals(reg.approvalEmailLabel(null), "");

        final Person withEmail = savedPerson("lbl");
        assertEquals(reg.approvalEmailLabel(withEmail), "Send approval email to "
                        + withEmail.getPreferredName() + " " + withEmail.getLast()
                        + " (" + withEmail.getEmail() + ")",
                "Own address: the label names the traveler and their address");

        final Person noEmail = Person.builder().first("No").last("Mailbox").build();
        assertTrue(dao.savePerson(noEmail));
        assertEquals(reg.approvalEmailLabel(noEmail),
                "No Mailbox will not receive an email because they do not have a valid email address.",
                "No address anywhere: the label says the email cannot be sent");

        final Person kid = familyWithTwoManagers();
        final String label = reg.approvalEmailLabel(kid);
        assertTrue(label.startsWith("Send approval email for Kid Mail to family managers "),
                "Family fallback: the label says whose mail this is and who stands in: " + label);
        for (final String address : reg.approvalRecipients(kid).split(",")) {
            assertTrue(label.contains("(" + address + ")"),
                    "Every manager address is spelled out: " + label);
        }
    }

    @Test
    public void approvalPreviewRendersTheManagedTemplate() throws IOException {
        final MailCommands mail = new MailCommands();
        final Trip trip = savedTrip();
        final Person traveler = savedPerson("prev");
        final Map<String, Object> values = new RegistrationCommands().approvedMailValues(trip, traveler);
        final String subject = mail.renderManagedSubject(StarterTemplates.REGISTRATION_APPROVED_ID, values);
        final String body = mail.renderManagedBody(StarterTemplates.REGISTRATION_APPROVED_ID, values);
        assertTrue(subject.contains(trip.getTitle()), "The subject is the template name, tokens filled");
        assertTrue(body.contains(traveler.getPreferredName()), "The body greets the traveler");
        assertEquals(mail.renderManagedSubject("no-such-template", values), "",
                "A missing template previews as empty rather than erroring");
        assertEquals(mail.renderManagedBody("no-such-template", values), "");
    }

    /** A family whose creator AND one created co-manager are mailable; returns the created no-email kid. */
    private Person familyWithTwoManagers() throws IOException {
        final Person owner = savedPerson("fam");
        final FamilyCommands family = familyFor(owner);
        final Person coManager = family.createFamilyMember("Co", "Manager", LocalDate.of(1980, 1, 1),
                Person.Sex.Female, "co." + RandomData.genAlpha(8) + "@example.com", true);
        assertNotNull(coManager);
        final Person kid = family.createFamilyMember("Kid", "Mail", LocalDate.of(2010, 1, 1),
                Person.Sex.Male, null, false);
        assertNotNull(kid);
        return kid;
    }

    @Test
    public void mailValueHelpersProduceTheDeclaredTokens() throws IOException {
        final RegistrationCommands reg = new RegistrationCommands();
        final Trip trip = savedTrip();
        final Person traveler = savedPerson("tok");

        final Map<String, Object> received = reg.receivedMailValues(trip, List.of(traveler), Locale.ENGLISH);
        assertEquals(received.get("tripTitle"), trip.getTitle());
        assertEquals(received.get("tripLinkLabel"), "See the trip details");
        assertTrue(received.get("tripUrl").toString().endsWith("/trip/tripDetails.jsf?trip=" + trip.getId()));
        assertTrue(received.get("travelersBlock").toString().contains(traveler.getPreferredName()));

        final Map<String, Object> approved = reg.approvedMailValues(trip, traveler);
        assertEquals(approved.get("itineraryLinkLabel"), "See your trip");
        assertEquals(approved.get("firstName"), traveler.getPreferredName());
        assertTrue(approved.get("profileUrl").toString().contains(traveler.getId().getValue()));
    }

    // ------------------------------------------------------------------ managed MAIL templates

    @Test
    public void managedTemplatesRenderWithEscapingAndSubjectFromTheName() {
        final MailCommands mail = new MailCommands();
        final MailCommands.ManagedMail rendered = mail.renderManagedTemplate(
                StarterTemplates.REGISTRATION_RECEIVED_ID,
                Map.of("tripTitle", "Fall <Pilgrimage>",
                        "tripUrl", "http://x/trip",
                        "travelersBlock", new MailTemplates.Raw("<ul><li>Kid</li></ul>")));
        assertNotNull(rendered);
        assertEquals(rendered.subject(), "Registration received - Fall &lt;Pilgrimage&gt;",
                "The template NAME is the subject line, same tokens, same escaping");
        assertTrue(rendered.body().contains("Fall &lt;Pilgrimage&gt;"), "Strings are escaped");
        assertTrue(rendered.body().contains("<ul><li>Kid</li></ul>"), "Raw blocks are verbatim");
    }

    @Test
    public void aMissingOrWrongKindTemplateAnswersNullAndSendSkips() {
        final MailCommands mail = new MailCommands();
        assertNull(mail.renderManagedTemplate("no-such-template", Map.of()));
        assertNull(mail.renderManagedTemplate(StarterTemplates.CONTAINER_ID, Map.of()),
                "A non-MAIL template must be refused, whatever its id");
        assertFalse(mail.sendManagedTemplate("no-such-template", Map.of(), "a@b.example",
                "x <no@x>", "no@x", org.paulsens.trip.audit.AuditActor.system()));
        assertFalse(mail.sendManagedTemplate(StarterTemplates.REGISTRATION_RECEIVED_ID, Map.of(),
                null, "x <no@x>", "no@x", org.paulsens.trip.audit.AuditActor.system()),
                "No recipient: quietly skipped");
    }

    @Test
    public void aDomainObjectTokenValueIsALoudProgrammingError() {
        final MailCommands mail = new MailCommands();
        try {
            mail.renderManagedTemplate(StarterTemplates.REGISTRATION_RECEIVED_ID,
                    Map.of("tripTitle", savedPerson("bad")));
            throw new AssertionError("Binding a Person must throw");
        } catch (final IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Person"));
        }
    }

    @Test
    public void registrationOptionKeyMatchesTheOptionsMapConvention() {
        // The family page binds inputs with opt.key; the stored map keys are stringified ids.
        assertEquals(new org.paulsens.trip.model.RegistrationOption(7, "s", "l", true).getKey(), "7");
    }

    @Test
    public void mailStartersAreDeclaredAndExcludedFromContentPickers() {
        assertTrue(StarterTemplates.IDS.containsAll(List.of(
                StarterTemplates.REGISTRATION_RECEIVED_ID, StarterTemplates.REGISTRATION_APPROVED_ID,
                StarterTemplates.SUPPORT_REQUEST_ID)));
        final List<ContentTemplate> choices = new ContentCommands().getTemplateChoicesFor("page:trip-index");
        assertTrue(choices.stream().noneMatch(t -> t.getKind() == TemplateKind.MAIL),
                "No Add dialog may ever offer a MAIL template");
    }

    // ------------------------------------------------------------------ outcome + mail (the REST edge's view)

    @Test
    public void registerPartyOutcomeNamesEveryRefusal() throws IOException {
        final Person owner = savedPerson("own");
        final Person kid = familyFor(owner).createFamilyMember("Kid",
                "Party", LocalDate.of(2000, 1, 1), Person.Sex.Female, null, false);
        assertNotNull(kid);
        final Person stranger = savedPerson("str");
        final Trip trip = savedTrip();
        final Trip started = Trip.builder().id(UUID.randomUUID().toString()).title("Started")
                .startDate(LocalDateTime.now().minusDays(1)).endDate(LocalDateTime.now().plusDays(4)).build();
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(started)));

        final Map<String, Registration> regs = new HashMap<>();
        final Map<String, Object> selected = new HashMap<>();
        for (final Person traveler : List.of(owner, kid, stranger)) {
            regs.put(traveler.getId().getValue(), new Registration(trip.getId(), traveler.getId()));
            selected.put(traveler.getId().getValue(), Boolean.TRUE);
        }
        final RegistrationCommands commands = regCommandsFor(owner);
        final RegistrationCommands.PartyOutcome first = commands.registerPartyOutcome(trip, selected, regs, null);
        // `selected` is a HashMap: the party is filed in whatever order it iterates, so compare as sets.
        assertEquals(new java.util.HashSet<>(first.registered().stream().map(Person::getId).toList()),
                java.util.Set.of(owner.getId(), kid.getId()));
        assertTrue(first.updated().isEmpty());
        assertEquals(first.refused(), Map.of(stranger.getId().getValue(),
                RegistrationCommands.PartyOutcome.NOT_ALLOWED));

        // The same party again: everyone the store now has is ALREADY_REGISTERED, the stranger still refused.
        final Map<String, Registration> again = new HashMap<>();
        for (final Person traveler : List.of(owner, kid, stranger)) {
            again.put(traveler.getId().getValue(), commands.getRegistration(trip.getId(), traveler.getId()));
        }
        final RegistrationCommands.PartyOutcome second = commands.registerPartyOutcome(trip, selected, again, null);
        assertTrue(second.registered().isEmpty());
        assertEquals(second.refused().get(owner.getId().getValue()),
                RegistrationCommands.PartyOutcome.ALREADY_REGISTERED);
        assertEquals(second.refused().get(kid.getId().getValue()),
                RegistrationCommands.PartyOutcome.ALREADY_REGISTERED);
        assertEquals(second.refused().get(stranger.getId().getValue()),
                RegistrationCommands.PartyOutcome.NOT_ALLOWED);

        final Map<String, Registration> late = new HashMap<>();
        late.put(kid.getId().getValue(), new Registration(started.getId(), kid.getId()));
        final RegistrationCommands.PartyOutcome third = commands.registerPartyOutcome(started,
                Map.of(kid.getId().getValue(), Boolean.TRUE), late, null);
        assertEquals(third.refused(), Map.of(kid.getId().getValue(), RegistrationCommands.PartyOutcome.CANNOT_JOIN));

        assertTrue(commands.registerPartyOutcome(null, selected, regs, null).refused().isEmpty(),
                "a missing trip is an empty outcome, not an exception");
    }

    @Test
    public void registrationMailIsOneNoteAndOneReceiptForTheWholeParty() throws IOException {
        final Person owner = savedPerson("own");
        final Person kid = familyFor(owner).createFamilyMember("Kid",
                "Party", LocalDate.of(2000, 1, 1), Person.Sex.Female, null, false);
        final Trip trip = savedTrip();
        final MailCommands mail = org.mockito.Mockito.mock(MailCommands.class);
        final MailAddressCommands addresses = org.mockito.Mockito.mock(MailAddressCommands.class);
        org.mockito.Mockito.when(addresses.tripFromFor(ArgumentMatchers.eq("reg.notify.from"), ArgumentMatchers.any()))
                .thenReturn("notify@example.com");
        org.mockito.Mockito.when(addresses.recipientFor("reg.notify.email", trip)).thenReturn("office@example.com");
        org.mockito.Mockito.when(addresses.tripFromFor(ArgumentMatchers.eq("reg.mail.from"), ArgumentMatchers.any()))
                .thenReturn("from@example.com");
        org.mockito.Mockito.when(addresses.replyToFor("reg.mail.replyTo", trip)).thenReturn("reply@example.com");
        final RegistrationCommands commands = new RegistrationCommands(() -> callerFor(owner), TripCommands::new,
                AuditCommands::new, () -> mail, () -> addresses);

        commands.sendRegistrationMail(trip, List.of(owner, kid));

        org.mockito.Mockito.verify(mail).sendLater(ArgumentMatchers.eq("notify@example.com"),
                ArgumentMatchers.eq("office@example.com"), ArgumentMatchers.isNull(),
                ArgumentMatchers.isNull(), ArgumentMatchers.eq("New Registration - Party Trip"),
                ArgumentMatchers.contains(kid.getPreferredName()), ArgumentMatchers.any());
        org.mockito.Mockito.verify(mail).sendManagedTemplateForOrgLater(
                ArgumentMatchers.eq("registration-received"),
                ArgumentMatchers.eq(trip.getOrgId()), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.eq(owner.getEmail()), ArgumentMatchers.eq("from@example.com"),
                ArgumentMatchers.eq("reply@example.com"), ArgumentMatchers.isNull(),
                ArgumentMatchers.any());
        // The link's words are asked for in the language the receipt is written in, not simply the reader's.
        org.mockito.Mockito.verify(mail).writtenLocale(ArgumentMatchers.eq("registration-received"),
                ArgumentMatchers.eq(trip.getOrgId()), ArgumentMatchers.any());

        // Nothing registered, nothing sent; and a mail failure never reaches the caller -- the rows are saved.
        commands.sendRegistrationMail(trip, List.of());
        org.mockito.Mockito.verifyNoMoreInteractions(mail);
        org.mockito.Mockito.doThrow(new IllegalStateException("SES down")).when(mail).sendLater(
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        commands.sendRegistrationMail(trip, List.of(owner));
    }

    /** A registration answers the trip's "when someone registers" messages, for each traveler of the party. */
    @Test
    public void aRegistrationFiresTheTripsRegisteredMessages() throws Exception {
        final Person owner = savedPerson("hook");
        final Trip trip = savedTrip();
        TriggerProbe.answers(trip, TripReminder.Action.REGISTERED);
        final RegistrationCommands commands = new RegistrationCommands(() -> callerFor(owner), TripCommands::new,
                AuditCommands::new, () -> org.mockito.Mockito.mock(MailCommands.class),
                () -> org.mockito.Mockito.mock(MailAddressCommands.class));
        commands.sendRegistrationMail(trip, List.of(owner));
        TriggerProbe.awaitAnswered(trip, owner.getId(), TripReminder.Action.REGISTERED);
    }

    /** An approval answers the trip's "when a registration is approved" messages. */
    @Test
    public void anApprovalFiresTheTripsApprovedMessages() throws Exception {
        final Person owner = savedPerson("ok");
        final Trip trip = savedTrip();
        TriggerProbe.answers(trip, TripReminder.Action.APPROVED);
        final Registration confirmed = new Registration(trip.getId(), owner.getId())
                .withStatus(Registration.Status.CONFIRMED);
        assertTrue(dao.saveRegistration(confirmed));
        final RegistrationCommands commands = new RegistrationCommands(() -> callerFor(owner), TripCommands::new,
                AuditCommands::new, () -> org.mockito.Mockito.mock(MailCommands.class),
                () -> org.mockito.Mockito.mock(MailAddressCommands.class));
        commands.afterConfirmed(trip, confirmed);
        TriggerProbe.awaitAnswered(trip, owner.getId(), TripReminder.Action.APPROVED);
    }

    // ------------------------------------------------------------------ helpers

    private Person savedPerson(final String tag) {
        // The hyphen keeps the random letters from completing a sign-in persona's prefix ("adm" + "INnD" read as
        // "admin..." and TestPeople refused it, about one run in 700).
        return TestPeople.savedPerson(tag + "-" + RandomData.genAlpha(4));
    }

    private Trip savedTrip() throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Party Trip")
                .startDate(LocalDateTime.now().plusDays(30)).endDate(LocalDateTime.now().plusDays(40))
                .build();
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    private FamilyCommands familyFor(final Person person) {
        return new FamilyCommands(new ConfigCommands(), new AuditCommands(), () -> callerFor(person));
    }

    private RegistrationCommands regCommandsFor(final Person person) {
        return new RegistrationCommands(() -> callerFor(person));
    }

    private Caller adminCallerFor(final Person person) {
        return new Caller(person.getId(), true,
                new org.paulsens.trip.audit.AuditActor(person.getEmail(), person.getId().getValue()),
                new PrivilegeCommands());
    }

    private Caller callerFor(final Person person) {
        final PrivilegeCommands none = org.mockito.Mockito.mock(PrivilegeCommands.class);
        org.mockito.Mockito.when(none.check(org.mockito.Mockito.any(), org.mockito.Mockito.any(),
                org.mockito.Mockito.any())).thenReturn(false);
        return new Caller(person.getId(), false,
                new org.paulsens.trip.audit.AuditActor(person.getEmail(), person.getId().getValue()), none);
    }
}
