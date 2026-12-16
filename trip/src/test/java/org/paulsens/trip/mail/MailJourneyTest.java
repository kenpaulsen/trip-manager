package org.paulsens.trip.mail;

import java.util.List;
import java.util.UUID;
import org.paulsens.trip.action.TemplateCommands;
import org.paulsens.trip.action.TestCallers;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.TemplateKind;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/** The templates page's email journey ({@code docs/content-templates.md}, "The email journey"). */
public class MailJourneyTest {

    private static final String ACME = FakeData.ACME_ORG_ID;

    private final TemplateCommands templates = siteStaff();
    private final MailJourney journey = new MailJourney(templates);

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
        templates.installStarterTemplates();
    }

    private static TemplateCommands siteStaff() {
        final TemplateCommands commands = new TemplateCommands();
        commands.setCallerSource(TestCallers::siteAdmin);
        return commands;
    }

    @Test
    public void theStopsRunInTripOrderWithEveryEmailInItsLane() {
        final List<MailJourney.Stop> stops = journey.stops("");
        assertEquals(stops.stream().map(MailJourney.Stop::stage).toList(), List.of("INVITE", "REGISTER", "PAY",
                "READY", "CHAT", "STORE", "HELP"));
        final MailJourney.Stop register = stops.get(1);
        assertEquals(register.traveler().stream().map(MailJourney.Card::entry).toList(), List.of(
                MailCatalog.REGISTRATION_RECEIVED, MailCatalog.REGISTRATION_APPROVED,
                MailCatalog.CHECKOUT_CONFIRMATION));
        assertEquals(register.officeCount(), 2, "the new-registration and removal notices");
        assertEquals(stops.get(0).support().stream().map(MailJourney.Card::entry).toList(),
                List.of(MailCatalog.ACCOUNT_CREATED_NOTICE), "a new account has no organization yet");
        final int cards = stops.stream()
                .mapToInt(stop -> stop.travelerCount() + stop.officeCount() + stop.supportCount()).sum();
        assertEquals(cards, MailCatalog.values().length, "every email the catalog names, once");
    }

    @Test
    public void anEditableCardCarriesItsRowAndABuiltInOneNone() {
        final MailJourney.Card received = card("", MailCatalog.REGISTRATION_RECEIVED);
        assertNotNull(received.template(), "the starter is installed");
        assertEquals(received.template().getId(), StarterTemplates.REGISTRATION_RECEIVED_ID);
        assertFalse(received.isBuiltIn());
        assertFalse(received.isMissing());
        assertEquals(received.name(), "Registration received");

        final MailJourney.Card code = card("", MailCatalog.SIGN_IN_CODE);
        assertTrue(code.isBuiltIn(), "the sign-in code is the code's own");
        assertNull(code.template());
        assertFalse(code.isMissing(), "built in is not missing");
    }

    /** In an organization's scope a customized email's card is the organization's own row, not the shared one. */
    @Test
    public void aCustomizedEmailShowsTheOrganizationsCopy() {
        final String copyId = templates.customize(StarterTemplates.ORG_INVITE_ID, ACME);
        try {
            final MailJourney.Card invite = card(ACME, MailCatalog.ORG_INVITE);
            assertEquals(invite.template().getId(), copyId);
            assertTrue(templates.isCustomization(invite.template()));
            assertEquals(card("", MailCatalog.ORG_INVITE).template().getId(), StarterTemplates.ORG_INVITE_ID,
                    "the site-wide page still shows the site default");
            assertTrue(journey.others(ACME).stream().noneMatch(other -> copyId.equals(other.key())),
                    "a customization is its email's card, never an extra");
        } finally {
            templates.revertToSiteDefault(copyId, ACME);
        }
        assertEquals(card(ACME, MailCatalog.ORG_INVITE).template().getId(), StarterTemplates.ORG_INVITE_ID);
    }

    /** An email an organization wrote itself is sent by no step: it is listed apart, so it stays reachable. */
    @Test
    public void anOrganizationsOwnEmailIsListedApart() {
        final String id = "journey-own-" + UUID.randomUUID();
        final ContentTemplate own = new ContentTemplate(id, 0, "Acme newsletter", "Our own", "<p>hi</p>",
                List.of(), null, null, TemplateKind.MAIL, null, null, null);
        own.setOrgId(ACME);
        assertTrue(DAO.getInstance().saveTemplate(own, 5));
        try {
            final List<MailJourney.Card> others = journey.others(ACME);
            final MailJourney.Card mine = others.stream().filter(other -> id.equals(other.key())).findFirst()
                    .orElseThrow();
            assertNull(mine.entry());
            assertEquals(mine.name(), "Acme newsletter");
            assertFalse(mine.isBuiltIn());
            assertFalse(mine.isMissing());
            assertTrue(journey.others("").stream().noneMatch(other -> id.equals(other.key())),
                    "the site-wide page never lists an organization's own row");
        } finally {
            templates.deleteTemplate(id);
        }
    }

    @Test
    public void theOfficeLaneIsTheOrganizationsShortName() {
        assertEquals(journey.officeLabel(ACME), "Acme", "its abbreviation");
        assertEquals(journey.officeLabel(""), Text.get("feedback.mailJourney.everyOffice"));
        assertEquals(journey.officeLabel(null), Text.get("feedback.mailJourney.everyOffice"));
        assertEquals(new MailJourney().officeLabel(ACME), "Acme", "the page's bean reads the same");
    }

    private static List<MailJourney.Card> lane(final MailJourney.Stop stop, final MailCatalog.Lane lane) {
        return switch (lane) {
            case TRAVELER -> stop.traveler();
            case OFFICE -> stop.office();
            case SUPPORT -> stop.support();
        };
    }

    private MailJourney.Card card(final String scope, final MailCatalog entry) {
        return journey.stops(scope).stream().filter(stop -> stop.stage().equals(entry.stage().name()))
                .flatMap(stop -> lane(stop, entry.lane()).stream())
                .filter(card -> card.entry() == entry).findFirst().orElseThrow();
    }
}
