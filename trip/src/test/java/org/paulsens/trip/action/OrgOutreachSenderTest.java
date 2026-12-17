package org.paulsens.trip.action;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.OrgOutreach;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Registration;
import org.paulsens.trip.model.ReminderSend;
import org.paulsens.trip.model.Trip;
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
 * The "Can we help you?" email's sender ({@code docs/reminders.md}, "Organization messages"): who is due, the
 * once-only ledger, everything that keeps a person out, and the stop link. Every test has its own organization,
 * so the shared store's other rows never decide an answer.
 */
public class OrgOutreachSenderTest {
    private static final Instant APPROVED = Instant.parse("2027-03-01T12:00:00Z");
    private static final Person.Id APPROVER = Person.Id.from("outreach-approver");
    private static final String FROM = "Acme <office@example.org>";

    /** Each mail as "to|subject|body". */
    private final List<String> mailed = new CopyOnWriteArrayList<>();

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    @BeforeMethod
    public void setUp() {
        mailed.clear();
    }

    private OrgOutreachSender sender() {
        return sender(FROM, true);
    }

    private OrgOutreachSender sender(final String from, final boolean delivers) {
        return new OrgOutreachSender((f, to, replyTo, subject, body, who) -> mailed.add(to + "|" + subject + "|"
                + body) && delivers, org -> from, org -> "https://acme.example.org", () -> APPROVED.plusSeconds(60));
    }

    private static Organization newOrg() {
        return TenancyFixtures.org("Outreach");
    }

    private static OrgOutreach approved(final Organization org, final int days) throws IOException {
        final OrgOutreach outreach = OrgOutreach.builder().orgId(org.getId().getValue()).daysAfterJoining(days)
                .subject("Hello {{firstName}} from {{orgName}}").body("<p>See {{siteLink}}, {{name}}</p>").build()
                .approved(APPROVER, APPROVED);
        assertTrue(DAO.getInstance().saveOrgOutreach(outreach));
        return DAO.getInstance().getOrgOutreach(org.getId().getValue()).orElseThrow();
    }

    /** A person with their own address who joined {@code org} at {@code joined}. */
    private static Person joined(final Organization org, final Instant joined) throws IOException {
        final Person person = TestPeople.savedPerson("Outreach");
        assertTrue(DAO.getInstance().saveOrgMember(new OrgMember(org.getId(), person.getId(),
                LocalDateTime.ofInstant(joined, ZoneOffset.UTC))));
        return person;
    }

    private static Trip tripOf(final Organization org, final Person registered, final Registration.Status status)
            throws IOException {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Outreach trip")
                .startDate(LocalDateTime.of(2027, 6, 1, 8, 0)).endDate(LocalDateTime.of(2027, 6, 9, 8, 0))
                .people(new ArrayList<>()).build();
        trip.setOrgId(org.getId().getValue());
        assertTrue(DAO.getInstance().saveTrip(trip));
        assertTrue(DAO.getInstance().saveRegistration(new Registration(trip.getId(), registered.getId(),
                LocalDateTime.of(2027, 3, 2, 8, 0), status, new HashMap<>())));
        return trip;
    }

    private long mailsTo(final Person person) {
        return mailed.stream().filter(line -> line.startsWith(person.getEmail() + "|")).count();
    }

    // ------------------------------------------------------------------ who is due, and once

    @Test
    public void aMemberWhoJoinedAfterTheApprovalIsMailedOnceOnTheirDay() throws IOException {
        final Organization org = newOrg();
        approved(org, 7);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person ann = joined(org, join);
        final OrgOutreachSender sender = sender();

        assertEquals(sender.sweep(join.plus(Duration.ofDays(6)), List.of()), 0, "Not before their day");
        assertEquals(mailsTo(ann), 0);
        assertEquals(sender.sweep(join.plus(Duration.ofDays(7)), List.of()), 1);
        assertEquals(mailsTo(ann), 1);
        sender.sweep(join.plus(Duration.ofDays(7)).plus(Duration.ofMinutes(15)), List.of());
        sender.sweep(join.plus(Duration.ofDays(8)), List.of());
        assertEquals(mailsTo(ann), 1, "Once, however often the sweep asks");
        final List<ReminderSend> sends = DAO.getInstance().getReminderSends(
                TripReminderPlan.orgKey(org.getId().getValue()));
        assertEquals(sends.size(), 1);
        assertEquals(sends.get(0).getOutcome(), ReminderSend.Outcome.SENT);
        assertEquals(sends.get(0).getReminderId(), OrgOutreach.LEDGER_ID);
    }

    @Test
    public void theWordsAreFilledAndTheStopLineCarriesThePersonsCode() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(2));
        final Person ann = joined(org, join);

        sender().sweep(join.plus(Duration.ofDays(1)), List.of());

        final String mail = mailed.stream().filter(line -> line.startsWith(ann.getEmail())).findFirst()
                .orElseThrow();
        assertTrue(mail.contains("|Hello " + ann.getPreferredName() + " from " + org.getName() + "|"), mail);
        assertTrue(mail.contains("See https://acme.example.org/"), mail);
        final OutreachStop stop = DAO.getInstance().getOutreachStop(org.getId().getValue(), ann.getId())
                .orElseThrow();
        assertFalse(stop.isStopped());
        assertTrue(mail.contains("/account/stopEmails.jsf?org=" + org.getId().getValue() + "&amp;p="
                + ann.getId().getValue() + "&amp;c=" + stop.getCode()), mail);
    }

    @Test
    public void nobodyWhoJoinedBeforeTheApprovalIsMailed() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Person old = joined(org, APPROVED.minus(Duration.ofMinutes(1)));

        sender().sweep(APPROVED.plus(Duration.ofDays(1)), List.of());

        assertEquals(mailsTo(old), 0, "Approving never mails a backlog of old members");
    }

    @Test
    public void aDayPastTheCatchUpIsNeverMailedLate() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person ann = joined(org, join);

        sender().sweep(join.plus(Duration.ofDays(1)).plus(OrgOutreachSender.CATCH_UP), List.of());

        assertEquals(mailsTo(ann), 0);
    }

    @Test
    public void aDraftOrAnEditedEmailSendsNothing() throws IOException {
        final Organization org = newOrg();
        final OrgOutreach stored = approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person ann = joined(org, join);
        // Edited after approval, by any path: the hash no longer matches.
        assertTrue(DAO.getInstance().saveOrgOutreach(stored.withSubject("Changed")));

        sender().sweep(join.plus(Duration.ofDays(1)), List.of());

        assertEquals(mailsTo(ann), 0);
    }

    // ------------------------------------------------------------------ who is kept out

    @Test
    public void someoneRegisteredOnTheOrganizationsTripIsNotMailed() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person ann = joined(org, join);
        final Person bob = joined(org, join);
        final Trip annTrip = tripOf(org, ann, Registration.Status.PENDING);
        final Trip bobTrip = tripOf(org, bob, Registration.Status.NOT_REGISTERED);

        sender().sweep(join.plus(Duration.ofDays(1)), List.of(annTrip, bobTrip));

        assertEquals(mailsTo(ann), 0, "A pending registration counts");
        assertEquals(mailsTo(bob), 1, "A row that holds no place does not");
    }

    @Test
    public void aManagerWhoRegisteredTheirFamilyMemberIsNotMailed() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person manager = joined(org, join);
        final Person child = TestPeople.savedPerson("Child");
        manager.getManagedUsers().add(child.getId());
        assertTrue(DAO.getInstance().savePerson(manager));
        final Trip trip = tripOf(org, child, Registration.Status.CONFIRMED);

        sender().sweep(join.plus(Duration.ofDays(1)), List.of(trip));

        assertEquals(mailsTo(manager), 0);
    }

    @Test
    public void someoneWhoStoppedTheseEmailsIsNotMailed() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person ann = joined(org, join);
        assertTrue(DAO.getInstance().saveOutreachStop(OutreachStop.builder().orgId(org.getId().getValue())
                .personId(ann.getId()).code("c").stopped(true).build()));

        sender().sweep(join.plus(Duration.ofDays(1)), List.of());

        assertEquals(mailsTo(ann), 0);
    }

    @Test
    public void someoneWithNoAddressIsRecordedAndNotMailed() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person nobody = joined(org, join);
        nobody.setEmail(null);
        assertTrue(DAO.getInstance().savePerson(nobody));

        sender().sweep(join.plus(Duration.ofDays(1)), List.of());

        final List<ReminderSend> sends = DAO.getInstance().getReminderSends(
                TripReminderPlan.orgKey(org.getId().getValue()));
        assertEquals(sends.get(0).getOutcome(), ReminderSend.Outcome.NO_ADDRESS);
    }

    @Test
    public void aFailedMailIsRecordedFailedAndNeverRetried() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person ann = joined(org, join);
        final OrgOutreachSender failing = sender(FROM, false);

        failing.sweep(join.plus(Duration.ofDays(1)), List.of());
        failing.sweep(join.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(15)), List.of());

        assertEquals(mailsTo(ann), 1);
        assertEquals(DAO.getInstance().getReminderSends(TripReminderPlan.orgKey(org.getId().getValue())).get(0)
                .getOutcome(), ReminderSend.Outcome.FAILED);
    }

    @Test
    public void anOrganizationWithNoFromSendsNothingAndClaimsNothing() throws IOException {
        final Organization org = newOrg();
        approved(org, 1);
        final Instant join = APPROVED.plus(Duration.ofHours(1));
        final Person ann = joined(org, join);

        sender(null, true).sweep(join.plus(Duration.ofDays(1)), List.of());
        sender(" ", true).sweep(join.plus(Duration.ofDays(1)), List.of());

        assertEquals(mailsTo(ann), 0);
        assertTrue(DAO.getInstance().getReminderSends(TripReminderPlan.orgKey(org.getId().getValue())).isEmpty(),
                "Nothing claimed, so the next sweep can still send once a From is chosen");
    }

    @Test
    public void sendToRefusesAnEmailThatIsNotApproved() {
        final Organization org = newOrg();
        final OrgOutreach draft = OrgOutreach.builder().orgId(org.getId().getValue()).subject("s").body("b").build();
        assertNull(sender().sendTo(org, draft, TestPeople.savedPerson("Draft"), AuditActor.system()));
        assertTrue(mailed.isEmpty());
    }

    // ------------------------------------------------------------------ helpers the sweep leans on

    @Test
    public void joinedAtReadsTheStoredClockAsUtcAndNoneAsNull() {
        final OrgMember member = new OrgMember(Organization.Id.from("o"), Person.Id.from("p"),
                LocalDateTime.of(2027, 1, 2, 3, 4));
        assertEquals(OrgOutreachSender.joinedAt(member), Instant.parse("2027-01-02T03:04:00Z"));
        assertNull(OrgOutreachSender.joinedAt(new OrgMember()));
    }

    @Test
    public void registeredByOrgSkipsATripWithNoOrganization() throws IOException {
        final Trip orgless = Trip.builder().id(UUID.randomUUID().toString()).title("No org").build();
        final Map<String, ?> byOrg = OrgOutreachSender.registeredByOrg(List.of(orgless));
        assertTrue(byOrg.isEmpty());
    }

    @Test
    public void oneOrganizationsBadRowDoesNotStopTheSweep() throws IOException {
        final Organization org = newOrg();
        approved(org, 3);
        final Instant join = APPROVED.plus(Duration.ofMinutes(17));
        joined(org, join);
        final OrgOutreachSender throwing = new OrgOutreachSender((f, t, r, s, b, w) -> true,
                OrgOutreachSenderTest::brokenFrom, org2 -> "https://x", Instant::now);
        // The organization's send throws; the sweep logs it and goes on to the next one.
        assertEquals(throwing.sweep(join.plus(Duration.ofDays(3)), List.of()), 0);
    }

    private static String brokenFrom(final Organization org) {
        throw new IllegalStateException("broken From");
    }

    @Test
    public void unknownWordsAreNamedOnce() {
        assertEquals(OrgOutreachSender.unknownTokens("{{firstName}} {{tripTitle}} {{tripTitle}}"),
                List.of("tripTitle"));
        assertTrue(OrgOutreachSender.unknownTokens("{{name}} {{orgName}} {{siteLink}}").isEmpty());
    }

    @Test
    public void newCodesAreLongAndDifferent() {
        final String one = OrgOutreachSender.newCode();
        assertEquals(one.length(), 32);
        assertFalse(one.equals(OrgOutreachSender.newCode()));
    }

    @Test
    public void forTestSendsFromTheGivenAddress() {
        final OrgOutreachSender sender = OrgOutreachSender.forTest((f, t, r, s, b, w) -> true, FROM);
        assertEquals(sender.fromOf(newOrg()), FROM);
        assertTrue(sender.sendTest(FROM, "x@example.org", "s", "b", AuditActor.system()));
    }

    // ------------------------------------------------------------------ the stop link

    @Test
    public void aStopLinkAsksThenStopsOnlyWithItsOwnCode() throws IOException {
        final Organization org = newOrg();
        final String orgId = org.getId().getValue();
        final Person ann = TestPeople.savedPerson("Stopper");
        assertTrue(DAO.getInstance().createOutreachStop(OutreachStop.builder().orgId(orgId).personId(ann.getId())
                .code("right-code").build()));
        assertFalse(DAO.getInstance().createOutreachStop(OutreachStop.builder().orgId(orgId).personId(ann.getId())
                .code("other").build()), "A code a mail already carries is never replaced");
        final String who = ann.getId().getValue();

        assertEquals(OrgOutreachSender.stopState(orgId, who, "right-code"), OrgOutreachSender.StopState.ASK);
        assertEquals(OrgOutreachSender.stopState(orgId, who, "wrong"), OrgOutreachSender.StopState.UNKNOWN);
        assertEquals(OrgOutreachSender.stopState(null, who, "right-code"), OrgOutreachSender.StopState.UNKNOWN);
        assertEquals(OrgOutreachSender.stopState(orgId, " ", "right-code"), OrgOutreachSender.StopState.UNKNOWN);
        assertEquals(OrgOutreachSender.stopState(orgId, who, ""), OrgOutreachSender.StopState.UNKNOWN);
        assertFalse(OrgOutreachSender.stop(orgId, who, "wrong", APPROVED));

        assertTrue(OrgOutreachSender.stop(orgId, who, "right-code", APPROVED));
        assertEquals(OrgOutreachSender.stopState(orgId, who, "right-code"), OrgOutreachSender.StopState.STOPPED);
        assertTrue(OrgOutreachSender.stop(orgId, who, "right-code", APPROVED), "Pressing twice is still stopped");
        assertTrue(DAO.getInstance().getOutreachStops(orgId).get(0).isStopped());
    }

    @Test
    public void theStopPageNamesOnlyAStoredOrganization() {
        final Organization org = newOrg();
        assertEquals(OrgOutreachSender.orgNameOf(org.getId().getValue()), org.getName());
        assertEquals(OrgOutreachSender.orgNameOf(""), "");
        assertEquals(OrgOutreachSender.orgNameOf("no-such-org"), "");
    }

    @Test
    public void theStopLineNamesTheOrganizationEscaped() {
        final Organization org = Organization.builder().id(Organization.Id.from("o")).name("Smith & <Sons>")
                .build();
        final String line = OrgOutreachSender.stopLine(org, "https://x/stop?a=1&b=2", Locale.ENGLISH);
        assertTrue(line.contains("Smith &amp; &lt;Sons&gt;"), line);
        assertTrue(line.contains("href=\"https://x/stop?a=1&amp;b=2\""), line);
        assertNotNull(sender().stopLink(org, Person.Id.from("p q"), "c"));
        assertTrue(sender().stopLink(org, Person.Id.from("p q"), "c").contains("p=p+q"));
    }

    /** The sweep has no request: the line follows the reader's language, never English by default. */
    @Test
    public void theStopLineIsInTheReadersLanguage() {
        final Organization org = Organization.builder().id(Organization.Id.from("o")).name("Grupo").build();
        final String line = OrgOutreachSender.stopLine(org, "https://x/stop", Locale.forLanguageTag("es"));
        assertTrue(line.contains(Text.forLocale(Locale.forLanguageTag("es"), "feedback.orgOutreach.stopLink")), line);
        assertFalse(line.contains("Stop these emails"), line);
    }
}
