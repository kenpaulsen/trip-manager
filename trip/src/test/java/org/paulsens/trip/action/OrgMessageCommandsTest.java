package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.TripReminderPlan;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * An organization's Messages page ({@code docs/reminders.md}, "Organization messages"): the one gate, the outreach
 * email's draft, approve-what-was-shown and withdraw, its preview and test, and the suggested messages a trip's
 * "Add suggested messages" copies.
 */
public class OrgMessageCommandsTest {
    private static final Instant NOW = Instant.parse("2027-03-01T12:00:00Z");
    private static final String FROM = "Acme <office@example.org>";

    /** Each test mail as "to|subject". */
    private final List<String> tests = new CopyOnWriteArrayList<>();
    private Person admin;
    private String orgId;

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void setUp() {
        tests.clear();
        admin = TestPeople.savedPerson("Messages");
        orgId = TenancyFixtures.orgWithAdmin(admin).getId().getValue();
    }

    private OrgOutreachSender sender(final String from) {
        return new OrgOutreachSender((f, to, replyTo, subject, body, who) -> tests.add(to + "|" + subject),
                org -> from, org -> "https://acme.example.org", () -> NOW);
    }

    private OrgMessageCommands bean(final Caller caller, final String from) {
        return new OrgMessageCommands(() -> caller, () -> sender(from), () -> NOW);
    }

    private OrgMessageCommands asAdmin() {
        return bean(TestCallers.holdingNothing(admin), FROM);
    }

    private OrgMessageCommands asStranger() {
        return bean(TestCallers.holdingNothing(TestPeople.savedPerson("Stranger")), FROM);
    }

    // ------------------------------------------------------------------ the gate

    @Test
    public void onlyTheOrganizationsAdminsGetIn() {
        final OrgMessageCommands stranger = asStranger();
        assertTrue(asAdmin().canManage(orgId));
        assertFalse(stranger.canManage(orgId));
        final String notAllowed = "Not allowed";
        assertTrue(stranger.saveOutreach(orgId, 7, "s", "<p>b</p>").startsWith(notAllowed));
        assertTrue(stranger.approveOutreach(orgId, "h").startsWith(notAllowed));
        assertTrue(stranger.withdrawOutreach(orgId).startsWith(notAllowed));
        assertTrue(stranger.sendTestOutreach(orgId).startsWith(notAllowed));
        assertTrue(stranger.startFromBuiltIn(orgId).startsWith(notAllowed));
        assertTrue(stranger.saveSuggested(orgId, null, "n", "CUSTOM", "TRIP_START", 1, "before", "ALL_CONFIRMED",
                "s", "<p>b</p>").startsWith(notAllowed));
        assertTrue(stranger.removeSuggested(orgId, "x").startsWith(notAllowed));
        assertNull(stranger.outreachOf(orgId).getOrgId(), "A stranger gets a blank email, never the stored one");
        assertTrue(stranger.outreachSends(orgId).isEmpty());
        assertEquals(stranger.stoppedCount(orgId), 0);
        assertTrue(stranger.suggested(orgId).isEmpty());
        assertEquals(stranger.previewSubject(orgId), "");
        assertEquals(stranger.previewBody(orgId), "");
    }

    // ------------------------------------------------------------------ the outreach email

    @Test
    public void anOrganizationStartsFromTheStartingWordsAsADraft() {
        final OrgOutreach starting = asAdmin().outreachOf(orgId);
        assertEquals(starting.getDaysAfterJoining(), OrgOutreach.DEFAULT_DAYS);
        assertFalse(starting.getSubject().isBlank());
        assertTrue(OrgOutreachSender.unknownTokens(starting.getSubject() + starting.getBody()).isEmpty(),
                starting.getBody());
        assertEquals(asAdmin().outreachStatus(starting), "Draft: not sending");
        assertFalse(asAdmin().getTokens().isEmpty());
    }

    @Test
    public void saveRefusesWhatCannotGoOut() {
        final OrgMessageCommands bean = asAdmin();
        assertNotNull(bean.saveOutreach(orgId, 0, "s", "<p>b</p>"));
        assertNotNull(bean.saveOutreach(orgId, 91, "s", "<p>b</p>"));
        assertNotNull(bean.saveOutreach(orgId, 7, " ", "<p>b</p>"));
        assertNotNull(bean.saveOutreach(orgId, 7, "x".repeat(201), "<p>b</p>"));
        assertTrue(bean.saveOutreach(orgId, 7, "Hi {{tripTitle}}", "<p>b</p>").contains("{{tripTitle}}"));
        assertNotNull(bean.saveOutreach(orgId, 7, "s", "<p></p>"), "An empty body says nothing");
        assertTrue(DAO.getInstance().getOrgOutreach(orgId).isEmpty(), "Nothing refused was stored");
    }

    @Test
    public void approveCoversWhatWasShownAndAnEditReturnsItToDraft() {
        final OrgMessageCommands bean = asAdmin();
        assertEquals(bean.approveOutreach(orgId, "h"), "Save the email first.");
        assertNull(bean.saveOutreach(orgId, 5, "Hello {{firstName}}", "<p>Welcome to {{orgName}}</p>"));
        final OrgOutreach saved = bean.outreachOf(orgId);
        assertEquals(saved.getStatus(), TripReminder.Status.DRAFT);

        assertNotNull(bean.approveOutreach(orgId, "not-what-was-shown"));
        assertNotNull(bean(TestCallers.holdingNothing(admin), null).approveOutreach(orgId, saved.approvalHash()),
                "No From, no approval");
        assertNull(bean.approveOutreach(orgId, saved.approvalHash()));
        final OrgOutreach approved = bean.outreachOf(orgId);
        assertTrue(approved.isApproved());
        assertEquals(approved.getApprovedAt(), NOW);
        assertEquals(bean.outreachStatus(approved), "Approved: sending");
        final OrgMessageCommands aDayLater = new OrgMessageCommands(() -> TestCallers.holdingNothing(admin),
                () -> sender(FROM), () -> NOW.plusSeconds(86_400));
        assertNull(aDayLater.approveOutreach(orgId, approved.approvalHash()));
        assertEquals(bean.outreachOf(orgId).getApprovedAt(), NOW,
                "Approving it again as it stands keeps the moment, or the people waiting since would be skipped");

        assertNull(bean.saveOutreach(orgId, 6, "Hello {{firstName}}", "<p>Welcome to {{orgName}}</p>"));
        assertFalse(bean.outreachOf(orgId).isApproved(), "Saving always stores a draft");
        assertEquals(bean.outreachStatus(bean.outreachOf(orgId).withStatus(TripReminder.Status.APPROVED)),
                "Changed: approve it again");
    }

    @Test
    public void withdrawStopsAnApprovedEmailAndLeavesADraftAlone() {
        final OrgMessageCommands bean = asAdmin();
        assertNull(bean.withdrawOutreach(orgId), "Nothing stored: nothing to withdraw");
        assertNull(bean.saveOutreach(orgId, 5, "Hello", "<p>Welcome</p>"));
        assertNull(bean.withdrawOutreach(orgId), "A draft is left alone");
        assertNull(bean.approveOutreach(orgId, bean.outreachOf(orgId).approvalHash()));
        assertNull(bean.withdrawOutreach(orgId));
        assertEquals(bean.outreachOf(orgId).getStatus(), TripReminder.Status.DRAFT);
    }

    @Test
    public void aStaleSaveIsRefusedAsSavedBySomeoneElse() throws IOException {
        final OrgMessageCommands bean = asAdmin();
        assertNull(bean.saveOutreach(orgId, 5, "Hello", "<p>Welcome</p>"));
        final OrgOutreach stale = bean.outreachOf(orgId);
        assertNull(bean.saveOutreach(orgId, 6, "Hello", "<p>Welcome</p>"));
        assertFalse(DAO.getInstance().saveOrgOutreach(stale), "A version read before a save loses the race");
    }

    @Test
    public void thePreviewAndTheTestReadAsTheAdminWouldGetIt() {
        final OrgMessageCommands bean = asAdmin();
        assertNull(bean.saveOutreach(orgId, 5, "Hello {{firstName}}", "<p>Welcome to {{orgName}}</p>"));
        assertEquals(bean.previewSubject(orgId), "Hello " + admin.getPreferredName());
        assertTrue(bean.previewBody(orgId).contains("Stop these emails"), bean.previewBody(orgId));

        assertNull(bean.sendTestOutreach(orgId));
        assertEquals(tests, List.of(admin.getEmail() + "|[TEST] Hello " + admin.getPreferredName()));
        assertTrue(DAO.getInstance().getReminderSends(TripReminderPlan.orgKey(orgId)).isEmpty(),
                "A test is not part of the sent history");
        assertNotNull(bean(TestCallers.holdingNothing(admin), " ").sendTestOutreach(orgId), "No From, no test");
        final OrgOutreachSender failing = new OrgOutreachSender((f, to, r, s, b, w) -> false, org -> FROM,
                org -> "https://x", () -> NOW);
        assertNotNull(new OrgMessageCommands(() -> TestCallers.holdingNothing(admin), () -> failing, () -> NOW)
                .sendTestOutreach(orgId));
    }

    @Test
    public void aTestNeedsTheAdminsOwnAddress() throws IOException {
        final Person noMail = TestPeople.savedPerson("NoMail");
        noMail.setEmail(null);
        assertTrue(DAO.getInstance().savePerson(noMail));
        assertTrue(TenancyFixtures.asSiteAdmin().setOrgAdmin(orgId, noMail.getId(), true));
        assertNotNull(bean(TestCallers.holdingNothing(noMail), FROM).sendTestOutreach(orgId));
        assertTrue(tests.isEmpty());
    }

    @Test
    public void theSentListAndTheStoppedCountReadTheOrganizationsPartition() throws IOException {
        final Person ann = TestPeople.savedPerson("Sent");
        assertTrue(DAO.getInstance().claimReminderSend(ReminderSend.builder().tripId(TripReminderPlan.orgKey(orgId))
                .reminderId(OrgOutreach.LEDGER_ID).slot(ReminderSend.EACH).personId(ann.getId())
                .personName("Ann Sent").outcome(ReminderSend.Outcome.SENT).at(NOW).build()));
        assertTrue(DAO.getInstance().saveOutreachStop(OutreachStop.builder().orgId(orgId).personId(ann.getId())
                .code("c").stopped(true).at(NOW).build()));
        assertTrue(DAO.getInstance().saveOutreachStop(OutreachStop.builder().orgId(orgId)
                .personId(Person.Id.from("not-stopped")).code("c").build()));

        final List<ReminderSend> sends = asAdmin().outreachSends(orgId);
        assertEquals(sends.size(), 1);
        assertEquals(sends.get(0).getPersonName(), "Ann Sent");
        assertEquals(asAdmin().stoppedCount(orgId), 1);
    }

    @Test
    public void theAnonymousStopPageReadsThroughTheBean() {
        final OrgMessageCommands anyone = new OrgMessageCommands(() -> null);
        assertEquals(anyone.stopState(orgId, "nobody", "code"), "UNKNOWN");
        assertEquals(asAdmin().stopOrgName(orgId),
                DAO.getInstance().getOrganization(Organization.Id.from(orgId),
                        org.paulsens.trip.cache.Cached.NO).orElseThrow().getName());
    }

    @Test
    public void momentsAreWrittenInUtcAndNoneAsBlank() {
        assertEquals(asAdmin().momentText(null), "");
        assertTrue(asAdmin().momentText(NOW).endsWith("UTC"), asAdmin().momentText(NOW));
        asAdmin().isSendingOn();
    }

    // ------------------------------------------------------------------ suggested messages

    @Test
    public void anOrganizationWithNoListOfItsOwnShowsTheBuiltInOne() {
        final OrgMessageCommands bean = asAdmin();
        assertTrue(bean.suggested(orgId).isEmpty());
        final List<TripReminder> builtIn = bean.builtInSuggested();
        assertEquals(builtIn.size(), 6);
        assertEquals(bean.wordingOf(builtIn.get(0)), "Standard wording");
        assertEquals(OrgMessageCommands.suggestionsFor(orgId).size(), 6);
        assertEquals(OrgMessageCommands.suggestionsFor(null).size(), 6);

        assertNull(bean.startFromBuiltIn(orgId));
        assertEquals(bean.suggested(orgId).size(), 6);
        assertNull(bean.startFromBuiltIn(orgId), "A second press adds nothing");
        assertEquals(bean.suggested(orgId).size(), 6);
    }

    @Test
    public void aSuggestionIsSavedEditedAndRemoved() {
        final OrgMessageCommands bean = asAdmin();
        assertNull(bean.saveSuggested(orgId, "", "Welcome", "CUSTOM", "TRIP_START", 21, OrgMessageCommands.BEFORE,
                "PENDING", "Hi {{firstName}}", "<p>See {{tripTitle}}</p>"));
        final TripReminder saved = bean.suggested(orgId).get(0);
        assertEquals(saved.getOffsetDays(), -21);
        assertEquals(saved.getAudience(), TripReminder.Audience.PENDING);
        assertEquals(bean.wordingOf(saved), "Hi {{firstName}}");
        assertEquals(bean.daysOf(saved), 21);
        assertEquals(bean.directionOf(saved), OrgMessageCommands.BEFORE);
        assertEquals(bean.suggestion(orgId, saved.getId()), saved);
        assertNull(bean.suggestion(orgId, "nope"));
        assertEquals(bean.pickSuggestion(orgId, saved.getId()), saved);
        assertNull(bean.pickSuggestion(orgId, "nope"), "A removed one opens nothing");

        assertNull(bean.saveSuggested(orgId, saved.getId(), "Welcome back", "PASSPORT", "TRIP_END", 3,
                OrgMessageCommands.AFTER, null, "", ""));
        final TripReminder edited = bean.suggested(orgId).get(0);
        assertEquals(bean.suggested(orgId).size(), 1, "The same row, replaced");
        assertEquals(edited.getOffsetDays(), 3);
        assertEquals(bean.directionOf(edited), OrgMessageCommands.AFTER);
        assertTrue(OrgMessageCommands.usesStandardWording(edited));

        assertNull(bean.removeSuggested(orgId, "nope"), "Nothing to remove is not an error");
        assertNull(bean.removeSuggested(orgId, saved.getId()));
        assertTrue(bean.suggested(orgId).isEmpty());
    }

    @Test
    public void aSuggestionThatCannotWorkIsRefused() {
        final OrgMessageCommands bean = asAdmin();
        assertNotNull(bean.saveSuggested(orgId, null, " ", "CUSTOM", "TRIP_START", 1, "before", null, "s", "b"));
        assertNotNull(bean.saveSuggested(orgId, null, "x".repeat(81), "CUSTOM", "TRIP_START", 1, "before", null,
                "s", "b"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "NOPE", "TRIP_START", 1, "before", null, "s", "b"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "CUSTOM", "FIRST_FLIGHT", 1, "before", null, "s", "b"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "CUSTOM", "FIXED_DATE", 1, "before", null, "s", "b"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "CUSTOM", "TRIP_START", 366, "before", null, "s", "b"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "CUSTOM", "TRIP_START", 1, "before", null, "", ""),
                "A custom message has no standard words to take");
        assertNotNull(bean.saveSuggested(orgId, null, "n", "COUNTDOWN", "TRIP_START", 1, "before", null, "",
                "<p>b</p>"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "COUNTDOWN", "TRIP_START", 1, "before", null,
                "x".repeat(201), "<p>b</p>"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "COUNTDOWN", "TRIP_START", 1, "before", null,
                "{{nope}}", "<p>b</p>"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "COUNTDOWN", "TRIP_START", 1, "before", null, "s",
                "<p></p>"));
        assertNotNull(bean.saveSuggested(orgId, null, "n", "COUNTDOWN", "TRIP_START", 1, "before", null, "s", ""),
                "A subject needs a body, as a trip's message does");
        assertNotNull(bean.saveSuggested(orgId, null, "n", "COUNTDOWN", "TRIP_START", 1, "before", null, "s",
                "<p>Hello {{nope}}</p>"), "Unknown words in the body are refused");
        assertTrue(bean.suggested(orgId).isEmpty());
    }

    @Test
    public void anOrganizationSuggestsAtMostTheTripMaximum() {
        final OrgMessageCommands bean = asAdmin();
        for (int i = 0; i < ReminderCommands.MAX_REMINDERS; i++) {
            assertNull(bean.saveSuggested(orgId, null, "n" + i, "COUNTDOWN", "TRIP_START", i, "before", null, "",
                    ""));
        }
        assertNotNull(bean.saveSuggested(orgId, null, "one more", "COUNTDOWN", "TRIP_START", 1, "before", null, "",
                ""));
    }

    @Test
    public void theDialogsMenusOfferWhatASuggestionCanBe() {
        final OrgMessageCommands bean = asAdmin();
        assertEquals(bean.kindChoices().size(), TripReminder.Kind.values().length);
        assertEquals(bean.anchorChoices().size(), 3);
        assertEquals(bean.audienceChoices().size(), TripReminder.Audience.values().length);
        assertEquals(bean.daysOf(null), OrgMessageCommands.NEW_DAYS);
        assertEquals(bean.directionOf(null), OrgMessageCommands.BEFORE);
        assertNull(OrgMessageCommands.starterTemplateOf(TripReminder.Kind.CUSTOM));
    }

    @Test
    public void aTripsAddSuggestedCopiesTheOrganizationsOwnList() throws IOException {
        final OrgMessageCommands bean = asAdmin();
        assertNull(bean.saveSuggested(orgId, null, "Welcome", "CUSTOM", "TRIP_START", 21, "before",
                "ALL_CONFIRMED", "Hi {{firstName}}", "<p>See {{tripTitle}}</p>"));
        assertNull(bean.saveSuggested(orgId, null, "One week", "COUNTDOWN", "TRIP_START", 7, "before", null, "", ""));
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Suggested")
                .startDate(LocalDateTime.of(2027, 6, 1, 8, 0)).endDate(LocalDateTime.of(2027, 6, 9, 8, 0))
                .people(new ArrayList<>()).build();
        trip.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(trip));

        assertTrue(new ReminderCommands(TestCallers::siteAdmin).addSuggested(trip.getId()));

        final List<TripReminder> onTrip = DAO.getInstance().getReminderPlan(trip.getId()).orElseThrow()
                .getReminders();
        assertEquals(onTrip.size(), 2);
        final TripReminder welcome = onTrip.stream().filter(r -> "Welcome".equals(r.getName())).findFirst()
                .orElseThrow();
        assertEquals(welcome.getSubject(), "Hi {{firstName}}");
        assertEquals(welcome.getStatus(), TripReminder.Status.DRAFT);
        final TripReminder week = onTrip.stream().filter(r -> "One week".equals(r.getName())).findFirst()
                .orElseThrow();
        assertFalse(week.getSubject().isBlank(), "Standard words are filled in from the starter text");
        assertFalse(bean.suggested(orgId).get(0).getId().equals(welcome.getId()), "A trip's copy has its own id");
    }

    @Test
    public void twoCustomSuggestionsOnOneDayAreBothCopied() throws IOException {
        final OrgMessageCommands bean = asAdmin();
        assertNull(bean.saveSuggested(orgId, null, "Packing list", "CUSTOM", "TRIP_START", 14, "before", null,
                "Pack", "<p>Pack light</p>"));
        assertNull(bean.saveSuggested(orgId, null, "Prayer intentions", "CUSTOM", "TRIP_START", 14, "before", null,
                "Pray", "<p>Send yours</p>"));
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Two on one day")
                .startDate(LocalDateTime.of(2027, 6, 1, 8, 0)).endDate(LocalDateTime.of(2027, 6, 9, 8, 0))
                .people(new ArrayList<>()).build();
        trip.setOrgId(orgId);
        assertTrue(DAO.getInstance().saveTrip(trip));
        final ReminderCommands commands = new ReminderCommands(TestCallers::siteAdmin);

        assertTrue(commands.addSuggested(trip.getId()));
        assertTrue(commands.addSuggested(trip.getId()), "Pressing again adds nothing more");

        assertEquals(DAO.getInstance().getReminderPlan(trip.getId()).orElseThrow().getReminders().size(), 2);
    }
}
